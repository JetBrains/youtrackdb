package com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.jetbrains.youtrackdb.internal.common.concur.lock.ScalableRWLock;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AtomicOperationIdGen;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsTable.AtomicOperationsSnapshot;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.WriteAheadLog;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.Arrays;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

public class AtomicOperationsSnapshotTest {

  private final AtomicInteger reads = new AtomicInteger();
  private final ThreadLocal<Runnable> afterEntryRead = new ThreadLocal<>();
  private final ThreadLocal<Runnable> beforeRangeRead = new ThreadLocal<>();

  private AtomicOperationsTable table(int capacity) {
    return table(capacity, 0);
  }

  private AtomicOperationsTable table(int capacity, long offset) {
    return new AtomicOperationsTable(Integer.MAX_VALUE, offset, capacity, () -> {
      final var action = beforeRangeRead.get();
      if (action != null) {
        action.run();
      }
    }, () -> {
      reads.incrementAndGet();
      final var action = afterEntryRead.get();
      if (action != null) {
        action.run();
      }
    });
  }

  private final class Fixture {

    final AtomicOperationsTable table;
    final AtomicOperationIdGen idGen = new AtomicOperationIdGen();
    final AtomicOperationsManager manager;

    Fixture(int capacity) {
      this(capacity, 0);
    }

    Fixture(int capacity, long offset) {
      table = table(capacity, offset);
      var wal = mock(WriteAheadLog.class);
      when(wal.activeSegment()).thenReturn(7L);
      manager = manager(table, idGen, wal);
    }

    // These table scenarios model serialized allocation and registration, including burned IDs.
    void register(long id) {
      idGen.advanceToAtLeast(id - 1);
      table.startOperation(idGen.nextId(), 7);
    }

    void assertCapture(long cutoff, int expectedReads, long... active) {
      var previous = reads.get();
      assertSnapshot(capture(manager), cutoff, active);
      assertEquals(expectedReads, reads.get() - previous);
    }

    void assertDirectCapture(long cutoff, int expectedReads, long... active) {
      var previous = reads.get();
      assertSnapshot(table.snapshotAtomicOperationTableState(cutoff), cutoff, active);
      assertEquals(expectedReads, reads.get() - previous);
    }
  }

  @Test
  public void idleCapturesReadNoRetainedEntriesAfterCatchingUp() {
    for (var size : new int[] {0, 1_000, 10_000}) {
      var fixture = new Fixture(16_384);
      var table = fixture.table;
      for (var id = 1; id <= size; id++) {
        fixture.register(id);
        if (id == 1) {
          table.commitOperation(id);
        } else {
          table.rollbackOperation(id);
        }
      }
      assertEquals(size, table.storedEntryCount());
      fixture.assertCapture(size, size);
      fixture.assertCapture(size, 0);
      fixture.assertCapture(size, 0);
    }
  }

  @Test
  public void movingOldestReadsOnlyTheProvedSuffixWithoutGoingIdle() {
    var fixture = new Fixture(16);
    fixture.register(1);
    for (var id = 2; id <= 10; id++) {
      fixture.register(id);
      fixture.table.commitOperation(id - 1);
      fixture.assertCapture(id, 2, id);
      fixture.assertCapture(id, 1, id);
    }
  }

  @Test
  public void orderedCompletionsCostOneCatchUpScanThenOnlyTheRemainingSuffix() {
    var fixture = completedBurstWithOneActive(200);
    // The next reader pays for the burst of completions. Later readers skip it.
    fixture.assertCapture(200, 200, 200);
    fixture.assertCapture(200, 1, 200);
  }

  @Test
  public void overlappingFreshCapturesEachReadTheBurstBeforePublishingProof() throws Exception {
    var size = 200;
    var fixture = completedBurstWithOneActive(size);
    var firstReads = new AtomicInteger();
    var secondReads = new AtomicInteger();
    var bothScanning = new CountDownLatch(2);
    var resume = new CountDownLatch(1);
    try (var executor = Executors.newFixedThreadPool(2)) {
      try {
        var first = executor.submit(
            () -> countBurstReads(fixture.manager, firstReads, bothScanning, resume));
        var second = executor.submit(
            () -> countBurstReads(fixture.manager, secondReads, bothScanning, resume));
        await(bothScanning);
        resume.countDown();
        var firstSnapshot = first.get(10, TimeUnit.SECONDS);
        var secondSnapshot = second.get(10, TimeUnit.SECONDS);
        assertSnapshot(firstSnapshot, size, size);
        assertEquals(firstSnapshot, secondSnapshot);
        assertEquals(size, firstReads.get());
        assertEquals(size, secondReads.get());
      } finally {
        resume.countDown();
      }
    }
    fixture.assertCapture(size, 1, size);
  }

  private Fixture completedBurstWithOneActive(int size) {
    var fixture = new Fixture(256);
    var active = new long[size];
    for (var index = 0; index < size; index++) {
      active[index] = index + 1;
      fixture.register(active[index]);
    }
    fixture.assertCapture(size, size, active);
    for (var id = 1; id < size; id++) {
      fixture.table.commitOperation(id);
    }
    return fixture;
  }

  private AtomicOperationsSnapshot countBurstReads(AtomicOperationsManager manager,
      AtomicInteger readerReads, CountDownLatch bothScanning, CountDownLatch resume) {
    afterEntryRead.set(() -> {
      if (readerReads.incrementAndGet() == 1) {
        bothScanning.countDown();
        await(resume);
      }
    });
    try {
      return capture(manager);
    } finally {
      afterEntryRead.remove();
    }
  }

  @Test
  public void delayedCutoffIncludesNewerActiveIdsButDoesNotProveNewerFinishedIds()
      throws Exception {
    var fixture = new Fixture(16);
    fixture.register(1);
    fixture.table.commitOperation(1);
    assertDelayedCapture(fixture, 3, () -> {
      fixture.register(2);
      fixture.table.rollbackOperation(2);
      fixture.register(3);
      return null;
    }, 3);
    fixture.assertDirectCapture(1, 2, 3);
    fixture.assertCapture(3, 2, 3);
    fixture.assertDirectCapture(1, 1, 3);
  }

  @Test
  public void emptyDelayedCaptureProvesOnlyThroughItsSampledCutoff() throws Exception {
    var fixture = new Fixture(16);
    fixture.register(1);
    fixture.table.commitOperation(1);
    assertDelayedCapture(fixture, 2, () -> {
      var operation = mock(AtomicOperation.class);
      when(operation.getCommitTs()).thenReturn(2L);
      when(operation.lockedComponents()).thenReturn(java.util.List.of());
      when(operation.isRollbackInProgress()).thenReturn(true);
      fixture.manager.startToApplyOperations(operation);
      fixture.manager.endAtomicOperation(operation, null);
      return null;
    });
    // ID 2 was finished but above the delayed cutoff. The next begin must still read it.
    fixture.assertCapture(2, 1);
    fixture.assertCapture(2, 0);
  }

  private void assertDelayedCapture(Fixture fixture, int expectedReads,
      Callable<Void> afterSampling,
      long... active) throws Exception {
    var rangeRead = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    try (var executor = Executors.newSingleThreadExecutor()) {
      try {
        var reader = executor.submit(() -> {
          beforeRangeRead.set(() -> {
            beforeRangeRead.remove();
            rangeRead.countDown();
            await(resume);
          });
          return capture(fixture.manager);
        });
        // The scan has sampled the cutoff but not read the size of the existing range.
        await(rangeRead);
        afterSampling.call();
        resume.countDown();
        assertSnapshot(reader.get(10, TimeUnit.SECONDS), 1, active);
        assertEquals(expectedReads, reads.get());
      } finally {
        resume.countDown();
      }
    }
  }

  @Test
  public void scanStopsInsideRangesAtSplitEdgesAndInGapsOnEitherSideOfCompaction() {
    var fixture = new Fixture(2);
    var table = fixture.table;
    var far = 1L << 40;
    for (var id : new long[] {1, 2, 3, 4, far, far + 1}) {
      fixture.register(id);
    }
    assertEquals(3, table.rangeCount());

    table.rollbackOperation(1);
    fixture.assertCapture(far + 1, 6, 2, 3, 4, far, far + 1);
    fixture.assertCapture(far + 1, 5, 2, 3, 4, far, far + 1);
    table.compactTable();
    fixture.assertCapture(far + 1, 5, 2, 3, 4, far, far + 1);

    table.rollbackOperation(2);
    fixture.assertCapture(far + 1, 5, 3, 4, far, far + 1);
    fixture.assertCapture(far + 1, 4, 3, 4, far, far + 1);

    table.rollbackOperation(3);
    table.rollbackOperation(4);
    // The oldest live ID puts the new proof boundary in the gap between ranges.
    fixture.assertCapture(far + 1, 4, far, far + 1);
    fixture.assertCapture(far + 1, 2, far, far + 1);
    table.compactTable();
    assertEquals(1, table.rangeCount());
    fixture.assertCapture(far + 1, 2, far, far + 1);
  }

  @Test
  public void olderCaptureCannotUndoNewerProof() throws Exception {
    assertProofSurvivesBothCaptures(false);
  }

  @Test
  public void newerCaptureAdvancesProofAfterOlderCaptureFinishes() throws Exception {
    assertProofSurvivesBothCaptures(true);
  }

  private void assertProofSurvivesBothCaptures(boolean olderFinishesFirst) throws Exception {
    var fixture = new Fixture(16);
    fixture.register(1);
    fixture.table.commitOperation(1);
    var olderRead = new CountDownLatch(1);
    var newerRead = new CountDownLatch(1);
    var resumeOlder = new CountDownLatch(1);
    var resumeNewer = new CountDownLatch(1);
    try (var executor = Executors.newFixedThreadPool(2)) {
      var older = executor.submit(
          () -> capturePaused(fixture.manager, olderRead, resumeOlder));
      try {
        await(olderRead);
        fixture.register(2);
        fixture.table.rollbackOperation(2);
        var newer = executor.submit(
            () -> capturePaused(fixture.manager, newerRead, resumeNewer));
        await(newerRead);
        if (olderFinishesFirst) {
          resumeOlder.countDown();
          assertSnapshot(older.get(10, TimeUnit.SECONDS), 1);
          resumeNewer.countDown();
        } else {
          resumeNewer.countDown();
          assertSnapshot(newer.get(10, TimeUnit.SECONDS), 2);
          resumeOlder.countDown();
        }
        assertSnapshot(older.get(10, TimeUnit.SECONDS), 1);
        assertSnapshot(newer.get(10, TimeUnit.SECONDS), 2);
      } finally {
        resumeOlder.countDown();
        resumeNewer.countDown();
      }
    }
    assertEquals(3, reads.get());
    fixture.assertCapture(2, 0);
  }

  private AtomicOperationsSnapshot capturePaused(AtomicOperationsManager manager,
      CountDownLatch firstRead, CountDownLatch resume) {
    afterEntryRead.set(() -> {
      afterEntryRead.remove();
      firstRead.countDown();
      await(resume);
    });
    return capture(manager);
  }

  @Test
  public void maximumIdentifierRemainsVisibleToTheScanUntilFinished() {
    var fixture = new Fixture(16);
    fixture.register(Long.MAX_VALUE);
    fixture.assertCapture(Long.MAX_VALUE, 1, Long.MAX_VALUE);
    fixture.assertCapture(Long.MAX_VALUE, 1, Long.MAX_VALUE);
    fixture.table.commitOperation(Long.MAX_VALUE);
    fixture.assertCapture(Long.MAX_VALUE, 1);
    fixture.assertCapture(Long.MAX_VALUE, 0);
    assertEquals(1, fixture.table.storedEntryCount());
  }

  @Test
  public void arbitraryCutoffCannotHideLaterRegistrationsBelowThatCutoff() {
    var table = table(16);
    assertSnapshot(table.snapshotAtomicOperationTableState(200), 200);
    table.startOperation(10, 7);
    table.startOperation(20, 7);
    assertSnapshot(table.snapshotAtomicOperationTableState(200), 200, 10, 20);
    assertEquals(2, reads.get());
  }

  @Test
  public void foreignCutoffCannotPublishOnFreshDestination() throws Exception {
    assertForeignCutoffRejected(false);
  }

  @Test
  public void foreignCutoffCannotPublishOnDestinationWithFinishedPrefix() throws Exception {
    assertForeignCutoffRejected(true);
  }

  private void assertForeignCutoffRejected(boolean withFinishedPrefix) throws Exception {
    var destination = new Fixture(16);
    if (withFinishedPrefix) {
      destination.register(1);
      destination.table.rollbackOperation(1);
    }
    var sourceIds = spy(new AtomicOperationIdGen());
    sourceIds.advanceToAtLeast(200);
    clearInvocations(sourceIds);
    var forwardingTable = new AtomicOperationsTable(Integer.MAX_VALUE, 0) {
      @Override
      AtomicOperationsSnapshot snapshotWithRegistrationCutoff(
          AtomicOperationsManager.RegistrationCutoffSource source) {
        return destination.table.snapshotWithRegistrationCutoff(source);
      }
    };
    var source = manager(forwardingTable, sourceIds, mock(WriteAheadLog.class));

    var failure = assertThrows(IllegalArgumentException.class, source::startAtomicOperation);
    assertEquals("Cutoff source belongs to a different operation table", failure.getMessage());
    verifyNoInteractions(sourceIds);
    assertEquals(Long.MIN_VALUE, finishedThrough(destination.table));
    assertEquals(0, reads.get());

    destination.register(10);
    destination.assertCapture(10, withFinishedPrefix ? 2 : 1, 10);
    destination.assertCapture(10, 1, 10);
  }

  @Test
  public void advancedFloorCannotHideFirstRegistrationAtInclusiveOffset() throws Exception {
    for (var offset : new long[] {0, 1_000}) {
      var fixture = new Fixture(16, offset);
      fixture.idGen.advanceToAtLeast(2_000);
      fixture.assertCapture(2_000, 0);
      assertEquals(offset - 1, finishedThrough(fixture.table));
      fixture.table.startOperation(offset, 7);
      fixture.assertCapture(2_000, 1, offset);
    }
  }

  @Test
  public void advancedFloorCapsProofAtLastRegistrationEvenAfterCompactionDrainsTable()
      throws Exception {
    var fixture = new Fixture(16);
    fixture.register(1);
    fixture.table.rollbackOperation(1);
    fixture.table.compactTable();
    assertEquals(0, fixture.table.storedEntryCount());

    fixture.idGen.advanceToAtLeast(200);
    fixture.assertCapture(200, 0);
    assertEquals(1, finishedThrough(fixture.table));
    fixture.table.startOperation(2, 7);
    fixture.assertCapture(200, 1, 2);

    fixture.table.rollbackOperation(2);
    fixture.assertCapture(200, 1);
    assertEquals(2, finishedThrough(fixture.table));
    fixture.table.startOperation(3, 7);
    fixture.assertCapture(200, 1, 3);
  }

  @Test
  public void minimumConstructionOffsetHasNoFreshProof() throws Exception {
    var fixture = new Fixture(16, Long.MIN_VALUE);
    fixture.assertCapture(0, 0);
    assertEquals(Long.MIN_VALUE, finishedThrough(fixture.table));
    fixture.table.startOperation(Long.MIN_VALUE, 7);
    fixture.table.startOperation(Long.MIN_VALUE + 1, 7);
    fixture.assertCapture(0, 2, Long.MIN_VALUE, Long.MIN_VALUE + 1);
    fixture.assertCapture(0, 2, Long.MIN_VALUE, Long.MIN_VALUE + 1);
  }

  @Test
  public void registrationMissedByScanStaysAboveTheSampledRegistrationLimit() throws Exception {
    var fixture = new Fixture(16);
    fixture.register(1);
    fixture.table.rollbackOperation(1);
    fixture.idGen.advanceToAtLeast(200);

    var read = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    try (var executor = Executors.newSingleThreadExecutor()) {
      var delayed = executor.submit(() -> capturePaused(fixture.manager, read, resume));
      try {
        await(read);
        // The scan has fixed the entry count. Fill the next admissible ID below its cutoff.
        fixture.table.startOperation(2, 7);
      } finally {
        resume.countDown();
      }
      assertSnapshot(delayed.get(10, TimeUnit.SECONDS), 200);
    }
    assertEquals(1, reads.get());
    fixture.assertCapture(200, 1, 2);
  }

  @Test
  public void trailingBurnedIdLeavesIdleCapturesEmptyAndNextRegistrationVisible() throws Exception {
    var table = table(16);
    var idGen = new AtomicOperationIdGen();
    var wal = mock(WriteAheadLog.class);
    when(wal.activeSegment()).thenReturn(7L);
    var manager = manager(table, idGen, wal);
    var operation = mock(AtomicOperation.class);

    manager.startToApplyOperations(operation);
    when(operation.getCommitTs()).thenReturn(1L);
    when(operation.lockedComponents()).thenReturn(java.util.List.of());
    when(operation.isRollbackInProgress()).thenReturn(true);
    manager.endAtomicOperation(operation, null);
    when(wal.activeSegment()).thenReturn(-1L);
    assertThrows(IllegalStateException.class, () -> manager.startToApplyOperations(operation));
    assertEquals(2, idGen.getLastId());
    assertEquals(1, table.storedEntryCount());
    assertSnapshot(capture(manager), 2);
    assertEquals(1, reads.get());
    assertEquals(1, finishedThrough(table));
    assertSnapshot(capture(manager), 2);
    assertSnapshot(capture(manager), 2);
    assertEquals(1, reads.get());

    when(wal.activeSegment()).thenReturn(7L);
    manager.startToApplyOperations(operation);
    when(operation.getCommitTs()).thenReturn(3L);
    try {
      assertSnapshot(capture(manager), 3, 3);
      assertEquals(2, reads.get());
    } finally {
      manager.endAtomicOperation(operation, null);
    }
  }

  // Observe the exact proof even when compaction leaves no entry for the scan to count.
  private static long finishedThrough(AtomicOperationsTable table) throws Exception {
    var field = AtomicOperationsTable.class.getDeclaredField("finishedThrough");
    field.setAccessible(true);
    return field.getLong(table);
  }

  @Test
  public void readerWaitsForRegistrationAfterWriterAllocatesItsIdentifier() throws Exception {
    var table = table(16);
    var idGen = spy(new AtomicOperationIdGen());
    var pausedTable = spy(table);
    var wal = mock(WriteAheadLog.class);
    when(wal.activeSegment()).thenReturn(7L);
    var pausedManager = manager(pausedTable, idGen, wal);
    assertBeginReads(pausedManager, 0);
    // Check lock ownership at the sample itself, not just before the writer publishes.
    var lockField = AtomicOperationsManager.class.getDeclaredField("segmentLock");
    lockField.setAccessible(true);
    var segmentLock = (ScalableRWLock) lockField.get(pausedManager);
    doAnswer(invocation -> {
      assertTrue("The cutoff sample must hold the shared segment lock",
          segmentLock.isReadLockedByCurrentThread());
      return invocation.callRealMethod();
    }).when(idGen).getLastId();
    var writerAllocated = new CountDownLatch(1);
    var publish = new CountDownLatch(1);
    doAnswer(invocation -> {
      assertEquals(1L, (long) invocation.getArgument(0));
      writerAllocated.countDown();
      await(publish);
      return invocation.callRealMethod();
    }).when(pausedTable).startOperation(1, 7);

    var operation = mock(AtomicOperation.class);
    when(operation.getCommitTs()).thenReturn(1L);
    when(operation.lockedComponents()).thenReturn(java.util.List.of());
    var commit = new CountDownLatch(1);
    try (var executor = Executors.newFixedThreadPool(2)) {
      var writer = executor.submit(() -> {
        pausedManager.startToApplyOperations(operation);
        await(commit);
        pausedManager.endAtomicOperation(operation, null);
        return null;
      });
      try {
        await(writerAllocated);
        var readerThread = new AtomicReference<Thread>();
        var readerStarted = new CountDownLatch(1);
        var reader = executor.submit(() -> {
          readerThread.set(Thread.currentThread());
          readerStarted.countDown();
          return pausedManager.startAtomicOperation();
        });
        await(readerStarted);
        awaitSegmentLock(readerThread.get(), reader);
        publish.countDown();
        var captured = reader.get(10, TimeUnit.SECONDS);
        assertSnapshot(captured.getAtomicOperationsSnapshot(), 1, 1);
        captured.deactivate();
        assertEquals(1, reads.get());
        assertBeginReads(pausedManager, 1);
        commit.countDown();
        writer.get(10, TimeUnit.SECONDS);
      } finally {
        publish.countDown();
        commit.countDown();
      }
    }
    assertBeginReads(pausedManager, 1);
    assertBeginReads(pausedManager, 0);
  }

  @Test
  public void managerProvesBurnedAndRolledBackStartupIdsWithoutSkippingNextOperation()
      throws Exception {
    var table = table(16);
    var idGen = new AtomicOperationIdGen();
    var wal = mock(WriteAheadLog.class);
    when(wal.activeSegment()).thenReturn(-1L);
    var manager = manager(table, idGen, wal);
    var operation = mock(AtomicOperation.class);
    assertThrows(IllegalStateException.class,
        () -> manager.startToApplyOperations(operation));
    assertEquals(1, idGen.getLastId());
    assertEquals(0, table.storedEntryCount());
    assertBeginReads(manager, 0);

    when(wal.activeSegment()).thenReturn(7L);
    doThrow(new IllegalStateException("activation failed"))
        .when(operation).startToApplyOperations(2);
    assertThrows(IllegalStateException.class, () -> manager.startToApplyOperations(operation));
    assertEquals(1, table.storedEntryCount());
    assertEquals(-1, table.getSegmentEarliestOperationInProgress());
    assertBeginReads(manager, 1);
    assertBeginReads(manager, 0);

    manager.startToApplyOperations(operation);
    assertBeginReads(manager, 1);
    when(operation.getCommitTs()).thenReturn(3L);
    when(operation.lockedComponents()).thenReturn(java.util.List.of());
    when(operation.isRollbackInProgress()).thenReturn(true);
    manager.endAtomicOperation(operation, null);
    assertBeginReads(manager, 1);
    assertBeginReads(manager, 0);
  }

  private static AtomicOperationsManager manager(
      AtomicOperationsTable table, AtomicOperationIdGen idGen, WriteAheadLog wal) {
    var storage = mock(AbstractStorage.class);
    when(storage.getWALInstance()).thenReturn(wal);
    when(storage.getIdGen()).thenReturn(idGen);
    return new AtomicOperationsManager(storage, table);
  }

  private static void awaitSegmentLock(Thread thread, Future<?> reader) {
    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!reader.isDone() && System.nanoTime() < deadline) {
      var stack = thread.getStackTrace();
      if (Arrays.stream(stack)
          .anyMatch(frame -> frame.getClassName().equals(ScalableRWLock.class.getName())
              && frame.getMethodName().equals("sharedLock"))
          && Arrays.stream(stack).anyMatch(frame -> frame.getClassName().equals(
              AtomicOperationsManager.RegistrationCutoffSource.class.getName())
              && frame.getMethodName().equals("sampleFor"))) {
        assertFalse(reader.isDone());
        return;
      }
      Thread.yield();
    }
    throw new AssertionError("The reader must wait for the writer to publish its identifier");
  }

  private static void await(CountDownLatch latch) {
    try {
      assertTrue("Timed out waiting for the other thread", latch.await(10, TimeUnit.SECONDS));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  private void assertBeginReads(AtomicOperationsManager manager, int expectedReads) {
    var previous = reads.get();
    manager.startAtomicOperation().deactivate();
    assertEquals(expectedReads, reads.get() - previous);
  }

  private static AtomicOperationsSnapshot capture(AtomicOperationsManager manager) {
    var operation = manager.startAtomicOperation();
    try {
      return operation.getAtomicOperationsSnapshot();
    } finally {
      operation.deactivate();
    }
  }

  private static void assertSnapshot(AtomicOperationsSnapshot snapshot, long cutoff,
      long... active) {
    var emptyBoundary = cutoff == Long.MAX_VALUE ? cutoff : cutoff + 1;
    assertEquals(cutoff, snapshot.snapshotTs());
    assertEquals(new LongOpenHashSet(active), snapshot.inProgressTxs());
    assertEquals(active.length == 0 ? emptyBoundary : active[0], snapshot.minActiveOperationTs());
    assertEquals(active.length == 0 ? emptyBoundary : active[active.length - 1],
        snapshot.maxActiveOperationTs());
  }
}
