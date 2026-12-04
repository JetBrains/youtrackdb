package com.jetbrains.youtrackdb.internal.core.tx;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;
import static org.objectweb.asm.Opcodes.ACONST_NULL;
import static org.objectweb.asm.Opcodes.ANEWARRAY;
import static org.objectweb.asm.Opcodes.ARETURN;
import static org.objectweb.asm.Opcodes.IFEQ;
import static org.objectweb.asm.Opcodes.IFNE;
import static org.objectweb.asm.Opcodes.INVOKEDYNAMIC;
import static org.objectweb.asm.Opcodes.MULTIANEWARRAY;
import static org.objectweb.asm.Opcodes.NEW;
import static org.objectweb.asm.Opcodes.NEWARRAY;

import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.internal.DbTestBase;
import com.jetbrains.youtrackdb.internal.SequentialTest;
import com.jetbrains.youtrackdb.internal.common.profiler.Ticker;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.GlobalMetricsListeners;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.QueryMetricsListener;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.QueryMonitoringMode;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.TransactionMetricsListener;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.TransactionMonitoringSettings;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.YTDBQueryMetricsStep;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.YTDBQueryMetricsStrategy;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.exception.TransactionException;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBTransaction;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Test;
import org.junit.experimental.categories.Category;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.TypeInsnNode;

@Category(SequentialTest.class)
public class GlobalListenerSelectionTest extends DbTestBase {

  private final QueryMetricsListener firstQuery = (details, start, duration) -> {
  };
  private final QueryMetricsListener secondQuery = (details, start, duration) -> {
  };
  private final TransactionMetricsListener firstCommit = new TransactionMetricsListener() {
  };
  private final TransactionMetricsListener secondCommit = new TransactionMetricsListener() {
  };

  @After
  public void removeListeners() {
    YourTracks.removeGlobalQueryListener(firstQuery);
    YourTracks.removeGlobalQueryListener(secondQuery);
    YourTracks.removeGlobalTransactionListener(firstCommit);
    YourTracks.removeGlobalTransactionListener(secondCommit);
  }

  @Test
  public void openTransactionKeepsBothListsAcrossConcurrentChangesAndNestedWork()
      throws Exception {
    assertTrue(YourTracks.registerGlobalQueryListener(firstQuery));
    assertTrue(YourTracks.registerGlobalQueryListener(secondQuery));
    assertTrue(YourTracks.registerGlobalTransactionListener(firstCommit));
    assertTrue(YourTracks.registerGlobalTransactionListener(secondCommit));
    var before = GlobalMetricsListeners.snapshot();

    var transactionOpen = new CountDownLatch(1);
    var changeMembership = new FutureTask<>(() -> {
      assertTrue(transactionOpen.await(10, TimeUnit.SECONDS));
      assertTrue(YourTracks.removeGlobalQueryListener(firstQuery));
      assertTrue(YourTracks.removeGlobalTransactionListener(firstCommit));
      return GlobalMetricsListeners.snapshot();
    });
    var writer = Thread.ofPlatform().daemon().start(changeMembership);
    try {
      var tx = session.begin();
      try {
        assertSame(before, tx.globalListenerSnapshot());
        transactionOpen.countDown();
        var after = changeMembership.get(10, TimeUnit.SECONDS);

        assertSame(tx, session.begin());
        assertEquals(2, tx.amountOfNestedTxs());
        readUsingImplicitBegin();
        assertEquals(2, tx.amountOfNestedTxs());
        assertSame(before, tx.globalListenerSnapshot());
        assertEquals(List.of(firstQuery, secondQuery), before.queryListeners());
        assertEquals(List.of(firstCommit, secondCommit), before.transactionListeners());

        assertNull(tx.commitInternal());
        assertSame(before, tx.globalListenerSnapshot());
        session.rollback();
        assertSame(GlobalMetricsListeners.EMPTY, tx.globalListenerSnapshot());
        var next = session.begin();
        assertSame(after, next.globalListenerSnapshot());
        assertEquals(List.of(secondQuery), after.queryListeners());
        assertEquals(List.of(secondCommit), after.transactionListeners());
      } finally {
        while (session.getTransactionInternal().isActive()) {
          session.rollback();
        }
      }
    } finally {
      writer.interrupt();
      writer.join(TimeUnit.SECONDS.toMillis(10));
    }
  }

  @Test
  public void implicitReadBeginCapturesCurrentSnapshotAndKeepsItOnLaterReads() {
    assertTrue(YourTracks.registerGlobalQueryListener(firstQuery));
    assertTrue(YourTracks.registerGlobalTransactionListener(firstCommit));
    var before = GlobalMetricsListeners.snapshot();

    assertFalse(session.getTransactionInternal().isActive());
    readUsingImplicitBegin();
    var readTx = (FrontendTransactionImpl) session.getTransactionInternal();
    assertSame(before, readTx.globalListenerSnapshot());

    assertTrue(YourTracks.registerGlobalQueryListener(secondQuery));
    readUsingImplicitBegin();
    assertSame(readTx, session.getTransactionInternal());
    assertSame(before, readTx.globalListenerSnapshot());
    assertEquals(List.of(firstQuery), before.queryListeners());
    assertEquals(List.of(firstCommit), before.transactionListeners());
  }

  @Test
  public void nonTransactionalSelectionKeepsOnlyEntryQueryListenersAndNoTrackingId() {
    assertTrue(YourTracks.registerGlobalQueryListener(firstQuery));
    assertTrue(YourTracks.registerGlobalTransactionListener(firstCommit));
    assertFalse(session.getTransactionInternal().isActive());
    var selected = GlobalMetricsListeners.selectWithoutTransaction();

    assertTrue(YourTracks.removeGlobalQueryListener(firstQuery));
    assertTrue(YourTracks.registerGlobalQueryListener(secondQuery));
    var nextSelection = GlobalMetricsListeners.selectWithoutTransaction();
    var tx = session.begin();

    assertEquals(List.of(firstQuery), selected.queryListeners());
    assertEquals(List.of(secondQuery), nextSelection.queryListeners());
    assertEquals(List.of(secondQuery), tx.globalListenerSnapshot().queryListeners());
    assertEquals(List.of(firstCommit), tx.globalListenerSnapshot().transactionListeners());
    assertEquals(List.of(), selected.transactionListeners());
    assertNull(selected.getTransactionTrackingId());
    assertNull(selected.getExplicitTrackingId());
  }

  @Test
  public void listenerFreeBeginReusesSnapshotAndBothEmptyLists() {
    var empty = GlobalMetricsListeners.snapshot();
    assertTrue(empty.queryListeners().isEmpty());
    assertTrue(empty.transactionListeners().isEmpty());

    var firstTx = session.begin();
    var first = firstTx.globalListenerSnapshot();
    assertSame(TransactionMonitoringSettings.EMPTY, firstTx.monitoringSettings());
    session.rollback();
    var secondTx = session.begin();
    var second = secondTx.globalListenerSnapshot();
    assertSame(TransactionMonitoringSettings.EMPTY, secondTx.monitoringSettings());

    assertSame(empty, first);
    assertSame(empty, second);
    assertSame(first.queryListeners(), second.queryListeners());
    assertSame(first.transactionListeners(), second.transactionListeners());
  }

  @Test
  public void beginInsideWriteCommitCallbackIsRejectedWithoutChangingTheOuterCapture() {
    checkRejectedBegin(false);
    checkRejectedBegin(true);
  }

  private void checkRejectedBegin(boolean withGlobalQueryListener) {
    if (withGlobalQueryListener) {
      assertTrue(YourTracks.registerGlobalQueryListener(firstQuery));
    }
    var before = GlobalMetricsListeners.snapshot();
    var callbackSession = spy(session);
    var storage = mock(AbstractStorage.class);
    doReturn(storage).when(callbackSession).getStorage();
    var atomicOperation = mock(AtomicOperation.class);
    when(storage.startStorageTx()).thenReturn(atomicOperation);

    var tx = callbackSession.begin();
    // Model a schema-only write without performing storage work.
    tx.setCustomData(DatabaseSessionEmbedded.TX_SCHEMA_STATE_KEY, new Object());
    doNothing().when(callbackSession).internalCommit(tx);
    record CallbackState(FrontendTransaction.TXSTATUS status, int nesting, boolean removed,
        RuntimeException rejection, GlobalMetricsListeners.Snapshot snapshot) {
    }
    var observed = new AtomicReference<CallbackState>();
    var listener = new TransactionMetricsListener() {
      @Override
      public void writeTransactionCommitted(
          TransactionDetails details, long commitAtMillis, long commitTimeNanos) {
        var status = tx.getStatus();
        var nesting = tx.amountOfNestedTxs();
        var removed = YourTracks.removeGlobalQueryListener(firstQuery);
        RuntimeException rejection = null;
        try {
          callbackSession.begin();
          // Balance an incorrectly admitted begin so the outer commit can finish cleanup.
          tx.txStartCounter--;
        } catch (RuntimeException failure) {
          rejection = failure;
        }
        observed.set(new CallbackState(status, nesting, removed, rejection,
            tx.globalListenerSnapshot()));
      }
    };

    var settings = new TransactionMonitoringSettings();
    settings.addTransactionListener(listener);
    settings.setMode(QueryMonitoringMode.EXACT);
    settings.setExplicitTrackingId("tracked-write");
    tx.setMonitoringSettings(settings);
    tx.commitInternal();

    var state = observed.get();
    assertEquals(FrontendTransaction.TXSTATUS.COMMITTING, state.status());
    assertEquals(0, state.nesting());
    assertEquals(withGlobalQueryListener, state.removed());
    assertTrue("the callback begin must be rejected", state.rejection() != null);
    assertSame(IllegalStateException.class, state.rejection().getClass());
    assertEquals("Cannot use the committing session from a write-commit outcome listener",
        state.rejection().getMessage());
    assertSame(before, state.snapshot());
    assertSame(GlobalMetricsListeners.EMPTY, tx.globalListenerSnapshot());
  }

  @Test
  public void storageStartFailureLeavesNoCapturedListeners() {
    assertTrue(YourTracks.registerGlobalQueryListener(firstQuery));
    var failingSession = spy(session);
    var storage = mock(AbstractStorage.class);
    doReturn(storage).when(failingSession).getStorage();
    var failure = new IllegalStateException("injected storage start failure");
    when(storage.startStorageTx()).thenThrow(failure);

    assertSame(failure, assertThrows(IllegalStateException.class, failingSession::begin));
    assertTrue(YourTracks.removeGlobalQueryListener(firstQuery));
    var failed = (FrontendTransactionImpl) failingSession.getTransactionInternal();
    assertEquals(0, failed.amountOfNestedTxs());
    assertSame(GlobalMetricsListeners.EMPTY, failed.globalListenerSnapshot());
  }

  @Test
  public void beginBytecodeAllocatesOnlyExceptionsAndAssertionErrors() throws IOException {
    var txClass = new ClassNode();
    try (var bytes = FrontendTransactionImpl.class.getResourceAsStream(
        "FrontendTransactionImpl.class")) {
      new ClassReader(bytes).accept(txClass, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
    }
    var begin = txClass.methods.stream()
        .filter(method -> method.name.equals("beginInternal") && method.desc.equals("()I"))
        .findFirst().orElseThrow();
    var failureTypes = Set.of(
        TransactionException.class.getName().replace('.', '/'),
        RollbackException.class.getName().replace('.', '/'),
        "java/lang/AssertionError");

    // Snapshot identity alone cannot detect temporary allocations that are discarded.
    for (var instruction : begin.instructions) {
      switch (instruction.getOpcode()) {
        case NEW -> {
          var type = ((TypeInsnNode) instruction).desc;
          assertTrue("beginInternal allocates " + type, failureTypes.contains(type));
        }
        case ANEWARRAY, NEWARRAY, MULTIANEWARRAY ->
            throw new AssertionError("beginInternal allocates an array");
        default -> {
          // Allocation-free instruction.
        }
      }
    }
  }

  @Test
  public void gremlinOpenAndItsSettingsHelpersAllocateNoMonitoringState() throws IOException {
    assertNoAllocationInstructions(YTDBTransaction.class,
        Set.of("doOpen", "detachCompletedMonitoring", "resetMonitoring"));
    assertNoAllocationInstructions(FrontendTransactionImpl.class, Set.of("setMonitoringSettings"));
  }

  @Test
  public void listenerFreeQueryPathsDoNotAllocateReadClocksOrAccessContext() throws IOException {
    // Installation and timing live in helpers behind positive membership gates. Check
    // the dispatchers, selection and accessors without inspecting the timed helpers.
    assertNoAllocationInstructions(YTDBQueryMetricsStrategy.class, Set.of("apply", "hasListeners"));
    assertNoAllocationInstructions(YTDBQueryMetricsStep.class,
        Set.of("hasNext", "next", "bindOnFirstAdvance"));
    assertNoAllocationInstructions(YTDBTransaction.class, Set.of(
        "activeFrontendForQuery", "isQueryMetricsEnabled", "monitoringSettings",
        "followActiveFrontend"));
    assertNoAllocationInstructions(GlobalMetricsListeners.class, Set.of("snapshot"));
    assertNoAllocationInstructions(FrontendTransactionImpl.class,
        Set.of("globalListenerSnapshot", "monitoringSettings"));
    assertNoAllocationInstructions(TransactionMonitoringSettings.class, Set.of("queryListeners"));
  }

  @Test
  public void listenerFreeCommitSelectionDoesNotAllocateOrReadClocks() throws IOException {
    // The selection gate only reads attached lists. Capture, clocks and identity resolution
    // live in captureCommitMonitor, called only after finding write-commit listeners.
    assertNoAllocationInstructions(FrontendTransactionImpl.class, Set.of("startCommitMonitoring"));
    var selector = classNode(FrontendTransactionImpl.class).methods.stream()
        .filter(method -> method.name.equals("startCommitMonitoring")).findFirst().orElseThrow();
    var calls = new ArrayList<String>();
    var branches = new ArrayList<JumpInsnNode>();
    for (var instruction : selector.instructions) {
      if (instruction instanceof MethodInsnNode call) {
        calls.add(call.name);
      } else if (instruction instanceof JumpInsnNode jump) {
        branches.add(jump);
      }
      if (instruction.getOpcode() == ARETURN) {
        // Empty membership must reach the first return without a call to any monitoring helper.
        assertEquals("calls before returning from the listener-free branch",
            List.of("globalListenerSnapshot", "transactionListeners", "monitoringSettings",
                "isEmpty", "hasTransactionListeners"),
            calls);
        assertEquals(ACONST_NULL, instruction.getPrevious().getOpcode());
        assertEquals(List.of(IFEQ, IFNE), branches.stream().map(JumpInsnNode::getOpcode).toList());
        for (var branch : branches) {
          assertTrue("positive membership must branch past the listener-free return",
              selector.instructions.indexOf(branch.label)
                  > selector.instructions.indexOf(instruction));
        }
        break;
      }
    }
    assertEquals("selector must return before monitoring capture", 2, branches.size());
    assertNoAllocationInstructions(TransactionMonitoringSettings.class,
        Set.of("transactionListeners", "hasTransactionListeners"));
  }

  private static void assertNoAllocationInstructions(Class<?> owner, Set<String> names)
      throws IOException {
    var type = classNode(owner);
    for (var name : names) {
      var method = type.methods.stream().filter(m -> m.name.equals(name)).findFirst().orElseThrow();
      for (var instruction : method.instructions) {
        switch (instruction.getOpcode()) {
          case NEW, ANEWARRAY, NEWARRAY, MULTIANEWARRAY, INVOKEDYNAMIC ->
              throw new AssertionError(name + " contains an allocation instruction");
          default -> {
            if (instruction instanceof MethodInsnNode call) {
              assertNoClockOrContextCall(owner.getSimpleName() + "." + name, call);
            }
          }
        }
      }
    }
  }

  private static ClassNode classNode(Class<?> owner) throws IOException {
    var type = new ClassNode();
    try (var bytes = owner.getResourceAsStream(owner.getSimpleName() + ".class")) {
      new ClassReader(bytes).accept(type, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
    }
    return type;
  }

  private static void assertNoClockOrContextCall(String caller, MethodInsnNode call) {
    var systemClock = call.owner.equals("java/lang/System")
        && (call.name.equals("nanoTime") || call.name.equals("currentTimeMillis"));
    var ticker = call.owner.equals(Ticker.class.getName().replace('.', '/'));
    var context = call.owner.startsWith("io/opentelemetry/context/");
    assertFalse(caller + " calls " + call.owner + "." + call.name,
        systemClock || ticker || context);
  }

  private void readUsingImplicitBegin() {
    try (var rows = session.query("select 1 as value")) {
      assertTrue(rows.hasNext());
      rows.next();
    }
  }
}
