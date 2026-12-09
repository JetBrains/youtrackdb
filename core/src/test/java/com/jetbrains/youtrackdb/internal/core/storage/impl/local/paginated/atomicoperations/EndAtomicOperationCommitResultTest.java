package com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations;

import static com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation.CommitResult.APPLIED;
import static com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation.CommitResult.IN_DOUBT;
import static com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation.CommitResult.ROLLED_BACK;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.internal.DbTestBase;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation.CommitResult;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.base.StorageComponent;
import java.io.OutputStream;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class EndAtomicOperationCommitResultTest {

  private YouTrackDBImpl databases;
  private DatabaseSessionEmbedded db;
  private AbstractStorage storage;
  private AtomicOperationsManager manager;
  private StorageComponent component;

  @Before
  public void open() {
    var name = "commit-result-" + UUID.randomUUID();
    databases = DbTestBase.createYTDBManagerAndDb(name, DatabaseType.MEMORY, getClass());
    db = databases.open(name, "admin", DbTestBase.ADMIN_PASSWORD);
    storage = (AbstractStorage) db.getStorage();
    manager = storage.getAtomicOperationsManager();
    component = new StorageComponent(storage, "results", ".dat", "results", true) {
    };
  }

  @After
  public void close() {
    db.close();
    databases.close();
  }

  private long qualify(long localId) {
    int id = storage.getId();
    return id == -1 ? localId : ((long) id << 32) | localId;
  }

  private record Delivery(long fileId, CommitResult result, boolean active, boolean locked,
      boolean inProgress) {
  }

  private void watch(AtomicOperation op, long fileId, List<Delivery> deliveries) {
    op.registerCommitResult(fileId, (id, result) -> {
      var reader = manager.startAtomicOperation();
      try {
        // A failed callback assertion is reported and leaves this observer empty.
        assertNull(AtomicOperationTestBridge.commitResultRegistrations(op));
        deliveries.add(new Delivery(id, result, op.isActive(), component.isExclusiveOwner(),
            !reader.getAtomicOperationsSnapshot().isEntryVisible(op.getCommitTsUnsafe())));
      } finally {
        reader.deactivate();
      }
    });
  }

  @Test
  public void standalonePublishesDurableAndNullLsnResultsBeforeSnapshotVisibility()
      throws Exception {
    for (var durable : new boolean[] {true, false}) {
      var firstDeliveries = new ArrayList<Delivery>();
      var secondDeliveries = new ArrayList<Delivery>();
      var files = new long[2];
      var ts = manager.calculateInsideAtomicOperation(op -> {
        manager.acquireExclusiveLockTillOperationComplete(op, component);
        files[0] = op.addFile("first-" + durable + ".dat", !durable);
        files[1] = op.addFile("second-" + durable + ".dat", !durable);
        watch(op, files[0], firstDeliveries);
        watch(op, files[1], secondDeliveries);
        return op.getCommitTs();
      });

      assertEquals(List.of(new Delivery(files[0], APPLIED, false, true, true)), firstDeliveries);
      assertEquals(List.of(new Delivery(files[1], APPLIED, false, true, true)), secondDeliveries);
      var reader = manager.startAtomicOperation();
      try {
        assertTrue(reader.getAtomicOperationsSnapshot().isEntryVisible(ts));
      } finally {
        reader.deactivate();
      }
      assertFalse(component.isExclusiveOwner());
    }
  }

  @Test
  public void transactionPublishesBeforeSnapshotVisibilityAndUnlock() {
    db.begin();
    db.getMetadata().getSchema().createClass("CommitResultEntry");
    db.newEntity("CommitResultEntry");
    var op = db.getActiveTransaction().getAtomicOperation();
    var deliveries = new ArrayList<Delivery>();
    storage.setCommitWindowTestHook(() -> {
      manager.acquireExclusiveLockTillOperationComplete(op, component);
      watch(op, 7, deliveries);
    });
    try {
      db.commit();
    } finally {
      storage.setCommitWindowTestHook(null);
    }
    assertEquals(List.of(new Delivery(qualify(7), APPLIED, false, true, true)), deliveries);
    assertFalse(component.isExclusiveOwner());

    op.publishCommitResult(IN_DOUBT);
    assertEquals(1, deliveries.size());
    assertThrows(IllegalStateException.class, () -> watch(op, 7, deliveries));
  }

  @Test
  public void rejectsRegistrationBeforeAdmissionAndClosesWithoutDelivery() {
    var deliveries = new ArrayList<Delivery>();
    db.begin();
    var rolledBack = db.getActiveTransaction().getAtomicOperation();
    var failure = assertThrows(IllegalStateException.class, () -> watch(rolledBack, 7, deliveries));
    assertTrue(failure.getMessage().contains("admitted write"));
    db.rollback();
    assertFalse(rolledBack.isActive());

    db.begin();
    var readOnly = db.getActiveTransaction().getAtomicOperation();
    assertThrows(IllegalStateException.class, () -> watch(readOnly, 7, deliveries));
    db.commit();
    assertFalse(readOnly.isActive());
    assertTrue(deliveries.isEmpty());
  }

  @Test
  public void qualifiedAndLocalIdsRegisterTheSameFile() {
    var reader = manager.startAtomicOperation();
    try {
      var op = new AtomicOperationBinaryTracking(storage.getReadCache(), storage.getWriteCache(),
          storage.getWALInstance(), 42, reader.getAtomicOperationsSnapshot(),
          storage.getSharedSnapshotIndex(), storage.getVisibilityIndex(),
          storage.getSnapshotIndexSize(), storage.getSharedEdgeSnapshotIndex(),
          storage.getEdgeVisibilityIndex(), storage.getEdgeSnapshotIndexSize());
      op.startToApplyOperations(100);
      long localId = 17;
      long qualifiedId = (42L << 32) | localId;
      var files = new ArrayList<Long>();
      op.registerCommitResult(localId, (id, outcome) -> files.add(id));
      assertThrows(IllegalStateException.class,
          () -> op.registerCommitResult(qualifiedId, (id, outcome) -> files.add(id)));
      op.publishCommitResult(APPLIED);
      assertEquals(List.of(qualifiedId), files);
    } finally {
      reader.deactivate();
    }
  }

  @Test
  public void unregisteredOperationKeepsHolderNullAndDoesNotReusePriorCallbacks()
      throws Exception {
    var deliveries = new ArrayList<Delivery>();
    manager.executeInsideAtomicOperation(op -> watch(op, 1, deliveries));
    var op = manager.calculateInsideAtomicOperation(operation -> {
      assertNull(AtomicOperationTestBridge.commitResultRegistrations(operation));
      return operation;
    });
    assertNull(AtomicOperationTestBridge.commitResultRegistrations(op));
    assertEquals(1, deliveries.size());
  }

  @Test
  public void applyFailurePublishesInDoubtAndLogsThrowingCallbackWithoutReplacingFailure()
      throws Exception {
    var records = new ArrayList<LogRecord>();
    withHandler(records::add, () -> verifyThrowingCallbackDuringApplyFailure(records));
  }

  private void verifyThrowingCallbackDuringApplyFailure(List<LogRecord> records) {
    var deliveries = new ArrayList<Delivery>();
    var failure = new AssertionError("in page apply");
    var callbackFailure = new AssertionError("in callback");
    var inApply = new AtomicBoolean();
    var failedOperation = new AtomicOperation[1];
    var observedFile = new long[1];
    var thrown =
        assertThrows(AssertionError.class, () -> manager.executeInsideAtomicOperation(op -> {
          failedOperation[0] = op;
          manager.acquireExclusiveLockTillOperationComplete(op, component);
          var file = op.addFile("apply-failure.dat", true);
          observedFile[0] = op.addFile("observe-failure.dat", true);
          var page = op.allocatePageForWrite(file, 0);
          page.getChanges().setByteValue(null, (byte) 31, 100);
          op.releasePageFromWrite(page);
          op.registerCommitResult(file, (id, result) -> {
            throw callbackFailure;
          });
          watch(op, observedFile[0], deliveries);
          AtomicOperationTestBridge.installPageApplyHook(op,
              new AtomicOperationTestBridge.TestPageApplyHook() {
                @Override
                public void beforePageApply(long fileId, long pageIndex) {
                  inApply.set(true);
                  throw failure;
                }
              });
        }));
    assertTrue(inApply.get());
    assertSame(failure, thrown);
    assertEquals(List.of(new Delivery(observedFile[0], IN_DOUBT, false, true, true)), deliveries);
    assertFalse(component.isExclusiveOwner());
    var reader = manager.startAtomicOperation();
    try {
      assertTrue(reader.getAtomicOperationsSnapshot().inProgressTxs()
          .contains(failedOperation[0].getCommitTsUnsafe()));
    } finally {
      reader.deactivate();
    }
    if (records != null) {
      assertEquals(1, records.stream().filter(record -> record.getThrown() == callbackFailure
          && record.getLevel() == Level.SEVERE).count());
    }
  }

  private final class EndFixture {
    final long ts = 42;
    final AtomicOperationsTable table = spy(new AtomicOperationsTable(1000, 0));
    final AbstractStorage endStorage =
        EndAtomicOperationHookTestSupport.mockStorage("commit-result", storage.getWALInstance());
    final AtomicOperationsManager end = new AtomicOperationsManager(endStorage, table);
    final AtomicOperation op = spy(manager.startAtomicOperation());
    final ArrayList<Delivery> deliveries = new ArrayList<>();

    EndFixture() {
      op.startToApplyOperations(ts);
      table.startOperation(ts, 1);
      EndAtomicOperationHookTestSupport.primeFreezer(end);
      end.acquireExclusiveLockTillOperationComplete(op, component);
    }

    void watch(long fileId) {
      op.registerCommitResult(fileId, this::record);
    }

    void record(long id, CommitResult result) {
      deliveries.add(new Delivery(id, result, op.isActive(), component.isExclusiveOwner(),
          table.snapshotAtomicOperationTableState(ts).inProgressTxs().contains(ts)));
    }
  }

  @Test
  public void allFourRollbackPathsPublishAfterTableRollbackBeforeUnlock() throws Exception {
    var failure = new IllegalStateException("pre-commit");
    for (var path : List.of("inbound", "flag", "validation", "count persistence")) {
      var f = new EndFixture();
      f.op.registerCommitResult(1, (id, result) -> {
        verify(f.table).rollbackOperation(f.ts);
        verify(f.table, never()).commitOperation(anyLong());
        f.record(id, result);
      });
      switch (path) {
        case "inbound" -> f.end.endAtomicOperation(f.op, failure);
        case "flag" -> {
          f.op.rollbackInProgress();
          f.end.endAtomicOperation(f.op, null);
        }
        case "validation" -> {
          doThrow(failure).when(f.op).validateCommit();
          assertSame(failure, assertThrows(IllegalStateException.class,
              () -> f.end.endAtomicOperation(f.op, null)));
        }
        case "count persistence" -> {
          f.op.getOrCreateIndexCountDeltas();
          doThrow(failure).when(f.endStorage).persistIndexCountDeltas(f.op);
          assertSame(failure, assertThrows(IllegalStateException.class,
              () -> f.end.endAtomicOperation(f.op, null)));
        }
        default -> throw new AssertionError(path);
      }
      verify(f.op, never()).commitChanges(anyLong(), any());
      assertEquals(path, List.of(new Delivery(qualify(1), ROLLED_BACK, false, true, false)),
          f.deliveries);
      assertFalse(component.isExclusiveOwner());
    }
  }

  @Test
  public void failuresAfterApplyDoNotPublishAgain() {
    var failure = new AssertionError("after apply");
    for (var step : List.of("table commit", "table persist", "success hook")) {
      var f = new EndFixture();
      f.watch(1);
      switch (step) {
        case "table commit" -> doThrow(failure).when(f.table).commitOperation(f.ts);
        case "table persist" -> doThrow(failure).when(f.table).persistOperation(f.ts);
        case "success hook" -> {
          f.op.getOrCreateIndexCountDeltas();
          var hookError = new LinkageError(step);
          doThrow(hookError).when(f.endStorage).applyIndexCountDeltas(f.op);
          assertSame(hookError, assertThrows(LinkageError.class,
              () -> f.end.endAtomicOperation(f.op, null)));
        }
        default -> throw new AssertionError(step);
      }
      if (!step.equals("success hook")) {
        assertSame(failure,
            assertThrows(AssertionError.class, () -> f.end.endAtomicOperation(f.op, null)));
      }
      assertEquals(step, List.of(new Delivery(qualify(1), APPLIED, false, true, true)),
          f.deliveries);
      assertFalse(component.isExclusiveOwner());
    }
  }

  @Test
  public void throwingCallbackIsLoggedButCannotSkipOtherCallbacksOrReplaceFailure()
      throws Exception {
    var logger = Logger.getLogger(AtomicOperationBinaryTracking.class.getName());
    var records = new ArrayList<LogRecord>();
    var handler = new Handler() {
      @Override
      public void publish(LogRecord record) {
        records.add(record);
      }

      @Override
      public void flush() {
      }

      @Override
      public void close() {
      }
    };
    logger.addHandler(handler);
    try {
      var callbackFailure = new AssertionError("callback");
      var validationFailure = new IllegalStateException("validation");
      for (var result : List.of(APPLIED, ROLLED_BACK)) {
        var f = new EndFixture();
        f.op.registerCommitResult(1, (id, outcome) -> {
          throw callbackFailure;
        });
        f.watch(2);
        if (result == APPLIED) {
          f.end.endAtomicOperation(f.op, null);
        } else {
          doThrow(validationFailure).when(f.op).validateCommit();
          assertSame(validationFailure, assertThrows(IllegalStateException.class,
              () -> f.end.endAtomicOperation(f.op, null)));
        }
        assertEquals(List.of(new Delivery(qualify(2), result, false, true, result == APPLIED)),
            f.deliveries);
        assertFalse(f.table.snapshotAtomicOperationTableState(f.ts).inProgressTxs().contains(f.ts));
        assertFalse(component.isExclusiveOwner());
      }
      assertEquals(2, records.stream().filter(record -> record.getThrown() == callbackFailure
          && record.getLevel() == Level.SEVERE).count());
    } finally {
      logger.removeHandler(handler);
    }
  }

  @Test
  public void appliedRunsOnlyAfterCommitChangesReturnsWithAndWithoutLsn() throws Exception {
    for (boolean durable : new boolean[] {true, false}) {
      var f = new EndFixture();
      var file = f.op.addFile("apply-return-" + durable + ".dat", !durable);
      var applyReturned = new AtomicBoolean();
      doAnswer(invocation -> {
        var lsn = invocation.callRealMethod();
        assertEquals(durable, lsn != null);
        applyReturned.set(true);
        return lsn;
      }).when(f.op).commitChanges(anyLong(), any());
      f.op.registerCommitResult(file, (id, result) -> {
        if (applyReturned.get()) {
          f.record(id, result);
        }
      });
      f.end.endAtomicOperation(f.op, null);
      assertEquals(List.of(new Delivery(file, APPLIED, false, true, true)), f.deliveries);
    }
  }

  @Test
  public void escapingPreCommitFailuresPublishOnceBeforeUnlockAndPreserveIdentity()
      throws Exception {
    for (boolean countFailure : new boolean[] {true, false}) {
      var f = new EndFixture();
      var failure = new LinkageError("before apply");
      f.watch(1);
      if (countFailure) {
        f.op.getOrCreateIndexCountDeltas();
        doThrow(failure).when(f.endStorage).persistIndexCountDeltas(f.op);
      } else {
        f.op.rollbackInProgress();
        doThrow(failure).when(f.table).rollbackOperation(f.ts);
      }
      assertSame(failure, assertThrows(LinkageError.class,
          () -> f.end.endAtomicOperation(f.op, null)));
      assertEquals(List.of(new Delivery(qualify(1), ROLLED_BACK, false, true, true)), f.deliveries);
      verify(f.op, never()).commitChanges(anyLong(), any());
      verify(f.table, never()).commitOperation(anyLong());
      assertFalse(component.isExclusiveOwner());
    }
  }

  @Test
  public void failedLoggerAndErrorStreamCannotSkipDeliveryOrChangeTableOutcome() throws Exception {
    var originalErr = System.err;
    var failedLogs = new AtomicInteger();
    var failedFallbacks = new AtomicInteger();
    try (var brokenErr = new PrintStream(OutputStream.nullOutputStream()) {
      @Override
      public void println(String message) {
        if (message.startsWith("Commit result callback failed")) {
          failedFallbacks.incrementAndGet();
          throw new IllegalStateException("error stream");
        }
        originalErr.println(message);
      }
    }) {
      System.setErr(brokenErr);
      try {
        withHandler(record -> {
          failedLogs.incrementAndGet();
          throw new AssertionError("logger");
        }, () -> {
          var f = new EndFixture();
          f.op.registerCommitResult(1, (id, result) -> {
            throw new AssertionError("callback");
          });
          f.watch(2);
          f.end.endAtomicOperation(f.op, null);
          assertEquals(List.of(new Delivery(qualify(2), APPLIED, false, true, true)), f.deliveries);
          verify(f.table).commitOperation(f.ts);
          assertTrue(f.table.snapshotAtomicOperationTableState(f.ts).isEntryVisible(f.ts));
          assertFalse(component.isExclusiveOwner());

          verifyThrowingCallbackDuringApplyFailure(null);
        });
      } finally {
        System.setErr(originalErr);
      }
    }
    assertEquals(2, failedLogs.get());
    assertEquals(2, failedFallbacks.get());
  }

  @FunctionalInterface
  private interface CheckedAction {
    void run() throws Exception;
  }

  private static void withHandler(Consumer<LogRecord> consume, CheckedAction action)
      throws Exception {
    var logger = Logger.getLogger(AtomicOperationBinaryTracking.class.getName());
    var handler = new Handler() {
      @Override
      public void publish(LogRecord record) {
        consume.accept(record);
      }

      @Override
      public void flush() {
      }

      @Override
      public void close() {
      }
    };
    logger.addHandler(handler);
    try {
      action.run();
    } finally {
      logger.removeHandler(handler);
    }
  }
}
