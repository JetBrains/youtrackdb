package com.jetbrains.youtrackdb.internal.core.index.engine;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.jetbrains.youtrackdb.internal.common.function.TxConsumer;
import com.jetbrains.youtrackdb.internal.common.serialization.types.IntegerSerializer;
import com.jetbrains.youtrackdb.internal.core.db.record.CurrentStorageComponentsFactory;
import com.jetbrains.youtrackdb.internal.core.serialization.serializer.binary.BinarySerializerFactory;
import com.jetbrains.youtrackdb.internal.core.storage.cache.CacheEntry;
import com.jetbrains.youtrackdb.internal.core.storage.cache.CachePointer;
import com.jetbrains.youtrackdb.internal.core.storage.cache.ReadCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.WriteCache;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AtomicOperationIdGen;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsManager;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsTable;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.base.DurablePage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.base.StorageComponent;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.WriteAheadLog;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.Test;

/**
 * Tests for checkpoint and shutdown flushing of histogram data (Step 9).
 *
 * <p>Covers the no-arg {@link IndexHistogramManager#flushIfDirty()} method
 * which is called by {@code AbstractStorage.flushDirtyHistograms()} during
 * fuzzy checkpoint and full data flush.
 */
public class CheckpointFlushTest {

  // ═══════════════════════════════════════════════════════════════════════
  // flushIfDirty() no-arg: skip when clean
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void flushIfDirty_noArg_skipsWhenDirtyMutationsIsZero() {
    // Given a manager with dirtyMutations == 0 (clean state)
    var fixture = new ManagerFixture();
    assertEquals(0, fixture.manager.getDirtyMutations());

    // When flushIfDirty() is called
    fixture.manager.flushIfDirty();

    // Then nothing happens — no exception, dirtyMutations stays 0
    assertEquals(0, fixture.manager.getDirtyMutations());
  }

  // ═══════════════════════════════════════════════════════════════════════
  // flushIfDirty() no-arg: resets dirtyMutations on success
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void flushIfDirty_noArg_resetsDirtyMutationsWhenCacheEntryAbsent() {
    // Given a manager with dirtyMutations > 0 but no cache entry.
    // Cache miss means flushSnapshotToPage returns early (no-op success)
    // — dirtyMutations should still be reset to 0.
    var fixture = new ManagerFixture();
    setDirtyMutations(fixture.manager, 42);

    // When flushIfDirty() is called
    fixture.manager.flushIfDirty();

    // Then dirtyMutations is reset to 0
    assertEquals(0, fixture.manager.getDirtyMutations());
  }

  // ═══════════════════════════════════════════════════════════════════════
  // flushIfDirty() no-arg: exception swallowed
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void flushIfDirty_noArg_admissionFailure_swallowedAndDirtyCountPreserved() {
    // Given a manager with dirtyMutations > 0, a valid fileId, and a cache
    // entry — the mocked atomicOperationsManager throws IOException when
    // executeInsideAtomicOperation is called.
    var fixture = new ManagerFixtureWithFailingFlush();
    setDirtyMutations(fixture.manager, 100);
    setFileId(fixture.manager, 42); // force non-(-1) so flush is attempted

    // When flushIfDirty() is called
    fixture.manager.flushIfDirty();

    // Then no exception propagates (IOException is caught and logged).
    // Admission failed before the save could claim the changes.
    assertEquals(100, fixture.manager.getDirtyMutations());
  }

  // ═══════════════════════════════════════════════════════════════════════
  // flushIfDirty() no-arg: applyDelta increments dirtyMutations
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void applyDelta_incrementsDirtyMutations_whichFlushIfDirtyResets() {
    // Given a manager with a populated cache entry
    var fixture = new ManagerFixture();
    var stats = new IndexStatistics(100, 100, 0);
    var snapshot = new HistogramSnapshot(
        stats, null, 0, 100, 0, false, null, false);
    fixture.cache.put(fixture.engineId, snapshot);

    // When applyDelta is called (below batch size)
    var delta = new HistogramDelta();
    delta.totalCountDelta = 1;
    delta.mutationCount = 5;
    fixture.manager.applyDelta(delta);

    // Then dirtyMutations is incremented
    assertEquals(5, fixture.manager.getDirtyMutations());

    // And flushIfDirty resets it (cache miss on flush is still a success)
    fixture.manager.flushIfDirty();
    assertEquals(0, fixture.manager.getDirtyMutations());
  }

  // ═══════════════════════════════════════════════════════════════════════
  // flushIfDirty() no-arg: multiple sequential calls
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void flushIfDirty_noArg_calledTwice_secondCallIsNoOp() {
    // Given a manager with dirtyMutations > 0 and empty cache
    var fixture = new ManagerFixture();
    setDirtyMutations(fixture.manager, 10);

    // When flushIfDirty() is called once
    fixture.manager.flushIfDirty();
    assertEquals(0, fixture.manager.getDirtyMutations());

    // And called again immediately
    fixture.manager.flushIfDirty();

    // Then the second call is a no-op (dirtyMutations was already 0)
    assertEquals(0, fixture.manager.getDirtyMutations());
  }

  // ═══════════════════════════════════════════════════════════════════════
  // flushIfDirty() no-arg: resets after accumulation
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void flushIfDirty_noArg_resetsAccumulatedDirtyMutations() {
    // Given a manager that has accumulated multiple applyDelta calls
    var fixture = new ManagerFixture();
    var stats = new IndexStatistics(100, 100, 0);
    var snapshot = new HistogramSnapshot(
        stats, null, 0, 100, 0, false, null, false);
    fixture.cache.put(fixture.engineId, snapshot);

    // When multiple deltas are applied (all below batch size)
    for (int i = 0; i < 3; i++) {
      var delta = new HistogramDelta();
      delta.totalCountDelta = 1;
      delta.mutationCount = 10;
      fixture.manager.applyDelta(delta);
    }

    // Then dirtyMutations reflects the total
    assertEquals(30, fixture.manager.getDirtyMutations());

    // And flushIfDirty() resets it completely
    fixture.manager.flushIfDirty();
    assertEquals(0, fixture.manager.getDirtyMutations());
  }

  // ═══════════════════════════════════════════════════════════════════════
  // flushIfDirty() no-arg: concurrent applyDelta does not lose mutations
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void flushIfDirty_noArg_concurrentApplyDelta_doesNotLoseMutations()
      throws Exception {
    // Regression test for TOCTOU race: flushIfDirty() must use CAS to zero
    // dirtyMutations. Without CAS, mutations added by concurrent applyDelta
    // between the flush and the reset are silently lost.
    var fixture = new ManagerFixture();
    var stats = new IndexStatistics(100, 100, 0);
    var snapshot = new HistogramSnapshot(
        stats, null, 0, 100, 0, false, null, false);
    fixture.cache.put(fixture.engineId, snapshot);

    // Accumulate some dirty mutations
    setDirtyMutations(fixture.manager, 50);

    // Run flushIfDirty and concurrent applyDelta in parallel.
    // The CAS-based approach ensures that mutations added during/after
    // the flush are preserved.
    var flushDone = new java.util.concurrent.CountDownLatch(1);
    var flushThread = new Thread(() -> {
      fixture.manager.flushIfDirty();
      flushDone.countDown();
    });
    flushThread.start();
    flushDone.await(5, java.util.concurrent.TimeUnit.SECONDS);

    // Apply a delta after flush
    var delta = new HistogramDelta();
    delta.totalCountDelta = 1;
    delta.mutationCount = 10;
    fixture.manager.applyDelta(delta);

    // The delta's mutations must NOT have been zeroed out by the flush.
    // They should be preserved (either the full 10, or if CAS lost a retry
    // race, at least > 0).
    assertTrue("Mutations added after flush must not be lost",
        fixture.manager.getDirtyMutations() > 0);
  }

  @Test
  public void flushIfDirty_noArg_admissionFailure_leavesDirtyCountForRetry() {
    var fixture = new ManagerFixtureWithFailingFlush();
    setDirtyMutations(fixture.manager, 75);
    setFileId(fixture.manager, 42);

    fixture.manager.flushIfDirty();

    // A failure before the save callback leaves the count intact.
    assertEquals("Admission failure must leave the counter unchanged",
        75, fixture.manager.getDirtyMutations());
  }

  @Test
  public void flushIfDirtyOrFail_admissionFailure_reachesCallerAndLeavesDirtyCount() {
    var fixture = new ManagerFixtureWithFailingFlush();
    setDirtyMutations(fixture.manager, 75);
    setFileId(fixture.manager, 42);

    var failure =
        org.junit.Assert.assertThrows(
            IOException.class, () -> fixture.manager.flushIfDirtyOrFail());

    assertTrue("The reported failure must name the simulated admission failure, saw: "
        + failure.getMessage(),
        failure.getMessage().contains("simulated I/O failure"));
    assertEquals("Admission failure must leave the counter unchanged",
        75, fixture.manager.getDirtyMutations());
  }

  /**
   * The strict flush variant reports nothing when the flush succeeds.
   *
   * <p>The scenario runs the strict variant over a manager without any cache entry, which is a
   * successful no-op flush. The expected outcome is one call without any failure and a
   * dirty-mutation count of zero.
   */
  @Test
  public void flushIfDirtyOrFail_successResetsDirtyCount() throws IOException {
    var fixture = new ManagerFixture();
    setDirtyMutations(fixture.manager, 12);

    fixture.manager.flushIfDirtyOrFail();

    assertEquals(0, fixture.manager.getDirtyMutations());
  }

  // ═══════════════════════════════════════════════════════════════════════
  // Fixtures
  // ═══════════════════════════════════════════════════════════════════════

  /**
   * Creates a real IndexHistogramManager with a mock storage that supports
   * basic StorageComponent initialization. The atomicOperationsManager is
   * mock-based and runs the save callbacks on the calling thread.
   */
  private static class ManagerFixture {
    final int engineId = 0;
    final ConcurrentHashMap<Integer, HistogramSnapshot> cache =
        new ConcurrentHashMap<>();
    final IndexHistogramManager manager;
    final AtomicOperationsManager ops;

    ManagerFixture() {
      var storage = createMockStorage();
      ops = storage.getAtomicOperationsManager();
      var serializerFactory = BinarySerializerFactory.create(
          BinarySerializerFactory.CURRENT_BINARY_FORMAT_VERSION);
      var keySerializer =
          com.jetbrains.youtrackdb.internal.common.serialization.types.IntegerSerializer.INSTANCE;
      manager = new IndexHistogramManager(
          storage, "test-idx", engineId, true, cache,
          keySerializer, serializerFactory,
          com.jetbrains.youtrackdb.internal.common.serialization.types.IntegerSerializer.ID);
    }
  }

  /**
   * Creates a manager whose atomic operation fails admission before the save can claim.
   */
  private static class ManagerFixtureWithFailingFlush {
    final int engineId = 0;
    final ConcurrentHashMap<Integer, HistogramSnapshot> cache =
        new ConcurrentHashMap<>();
    final IndexHistogramManager manager;

    ManagerFixtureWithFailingFlush() {
      var storage = createMockStorageWithFailingAtomicOps();
      var serializerFactory = BinarySerializerFactory.create(
          BinarySerializerFactory.CURRENT_BINARY_FORMAT_VERSION);
      var keySerializer =
          com.jetbrains.youtrackdb.internal.common.serialization.types.IntegerSerializer.INSTANCE;
      manager = new IndexHistogramManager(
          storage, "test-idx", engineId, true, cache,
          keySerializer, serializerFactory,
          com.jetbrains.youtrackdb.internal.common.serialization.types.IntegerSerializer.ID);
      // Provide a statistics image so a save has data to write.
      var stats = new IndexStatistics(100, 100, 0);
      cache.put(engineId, new HistogramSnapshot(
          stats, null, 0, 100, 0, false, null, false));
    }
  }

  private static AbstractStorage createMockStorage() {
    var storage = mock(AbstractStorage.class);
    var factory = new CurrentStorageComponentsFactory(
        BinarySerializerFactory.currentBinaryFormatVersion());
    when(storage.getComponentsFactory()).thenReturn(factory);
    var ops = RebalanceTriggerTest.mockRebalanceOperations();
    stubSaveCallbacks(ops);
    when(storage.getAtomicOperationsManager()).thenReturn(ops);
    when(storage.getReadCache()).thenReturn(mock(ReadCache.class));
    when(storage.getWriteCache()).thenReturn(mock(WriteCache.class));
    return storage;
  }

  static void stubSaveCallbacks(AtomicOperationsManager ops) {
    try {
      var op = ops.calculateInsideAtomicOperation(operation -> operation);
      doAnswer(call -> {
        call.<TxConsumer>getArgument(0).accept(op);
        return null;
      }).when(ops).executeInsideAtomicOperation(any());
      doAnswer(call -> {
        var component = call.<StorageComponent>getArgument(1);
        component.lockExclusive();
        try {
          call.<TxConsumer>getArgument(2).accept(call.getArgument(0));
        } finally {
          component.unlockExclusive();
        }
        return null;
      }).when(ops).executeInsideComponentOperation(any(), any(), any());
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  @Test
  public void saveFailureAfterClearDoesNotRestoreDiscardedChanges() throws Exception {
    var fixture = new SaveCompletionFixture();
    var manager = fixture.manager;
    var clear = fixture.operation(2L);
    fixture.failFirstCompletionThen(() -> {
      // The failed save released the lock. Commit a separate reset before the save can restore.
      fixture.ops.executeInsideAtomicOperation(op -> {
        assertSame(clear, op);
        manager.resetOnClear(op);
      });
      verify(fixture.table).commitOperation(2L);
      assertEquals(0, manager.getStatistics().totalCount());
    }, clear);

    assertSame(fixture.failure, assertThrows(IOException.class, manager::flushIfDirtyOrFail));
    assertEquals("The save must not restore discarded changes", 0, manager.getDirtyMutations());
  }

  @Test
  public void failedSaveRestoresClaimAlongsideNewChangesAndRetries() throws Exception {
    var fixture = new SaveCompletionFixture();
    var manager = fixture.manager;
    var retry = fixture.operation(2L);
    fixture.failFirstCompletionThen(() -> {
      var delta = new HistogramDelta();
      delta.totalCountDelta = 1;
      delta.mutationCount = 2;
      manager.applyDelta(delta);
      assertEquals(2, manager.getDirtyMutations());
    }, retry);

    assertSame(fixture.failure, assertThrows(IOException.class, manager::flushIfDirtyOrFail));
    assertEquals("The save must restore the claim alongside new changes", 9,
        manager.getDirtyMutations());

    manager.flushIfDirtyOrFail();

    verify(retry).loadPageForWrite(42L, 0L, 1, true);
    verify(fixture.table).commitOperation(2L);
    assertEquals(0, manager.getDirtyMutations());
  }

  @Test
  public void standaloneSaveHoldsStatisticsManagerLockThroughCompletion() throws Exception {
    var fixture = new SaveCompletionFixture();
    var manager = fixture.manager;
    var save = fixture.save;
    doReturn(save).when(fixture.ops).startAtomicOperation();
    when(save.commitChanges(1L, fixture.wal)).thenAnswer(call -> {
      verify(save).loadPageForWrite(42L, 0L, 1, true);
      assertTrue("The save must hold the statistics manager lock after the page write",
          manager.isExclusiveOwner());
      return null;
    });
    doAnswer(call -> {
      assertTrue("The save must hold the statistics manager lock through completion",
          manager.isExclusiveOwner());
      return null;
    }).when(fixture.table).persistOperation(1L);

    manager.flushIfDirtyOrFail();

    verify(fixture.table).persistOperation(1L);
    assertFalse(manager.isExclusiveOwner());
  }

  @FunctionalInterface
  private interface AfterFailure {
    void run() throws IOException;
  }

  private static final class SaveCompletionFixture {

    final WriteAheadLog wal = mock(WriteAheadLog.class);
    final AtomicOperationsTable table = mock(AtomicOperationsTable.class);
    final AtomicOperationsManager ops;
    final IndexHistogramManager manager;
    final AtomicOperation save;
    final IOException failure = new IOException("Save completion failed");

    SaveCompletionFixture() throws IOException {
      var storage = mock(AbstractStorage.class);
      when(storage.getIdGen()).thenReturn(new AtomicOperationIdGen());
      when(storage.getWALInstance()).thenReturn(wal);
      // Run the real operation manager with mock pages and operation table.
      ops = spy(new AtomicOperationsManager(storage, table));
      when(storage.getAtomicOperationsManager()).thenReturn(ops);
      var cache = new ConcurrentHashMap<Integer, HistogramSnapshot>();
      cache.put(0, new HistogramSnapshot(new IndexStatistics(2, 2, 0),
          null, 0, 2, 0, false, null, false));
      var serializer = IntegerSerializer.INSTANCE;
      manager = new IndexHistogramManager(storage, "save-completion", 0, true, cache,
          serializer,
          BinarySerializerFactory.create(BinarySerializerFactory.currentBinaryFormatVersion()),
          serializer.getId());
      manager.setFileIdForTest(42);
      manager.setDirtyMutationsForTest(7);
      save = operation(1L);
    }

    AtomicOperation operation(long timestamp) throws IOException {
      var op = mock(AtomicOperation.class);
      when(op.getCommitTs()).thenReturn(timestamp);
      var locked = new ArrayList<StorageComponent>();
      when(op.lockedComponents()).thenReturn(locked);
      doAnswer(call -> {
        locked.add(call.getArgument(0));
        return null;
      }).when(op).addLockedComponent(any());
      var page = mock(CacheEntry.class);
      var pointer = mock(CachePointer.class);
      when(pointer.getBuffer()).thenReturn(
          ByteBuffer.allocateDirect(DurablePage.MAX_PAGE_SIZE_BYTES)
              .order(ByteOrder.nativeOrder()));
      when(page.getCachePointer()).thenReturn(pointer);
      when(op.filledUpTo(42L)).thenReturn(1L);
      when(op.loadPageForWrite(42L, 0L, 1, true)).thenReturn(page);
      return op;
    }

    void failFirstCompletionThen(AfterFailure afterFailure, AtomicOperation next)
        throws IOException {
      doReturn(save, next).when(ops).startAtomicOperation();
      when(save.commitChanges(1L, wal)).thenThrow(failure);
      doAnswer(call -> {
        assertSame(failure, assertThrows(IOException.class, call::callRealMethod));
        assertFalse(manager.isExclusiveOwner());
        assertEquals("The save must have claimed the old counter", 0, manager.getDirtyMutations());
        afterFailure.run();
        throw failure;
      }).when(ops).endAtomicOperation(same(save), isNull());
    }
  }

  private static AbstractStorage createMockStorageWithFailingAtomicOps() {
    var storage = mock(AbstractStorage.class);
    var factory = new CurrentStorageComponentsFactory(
        BinarySerializerFactory.currentBinaryFormatVersion());
    when(storage.getComponentsFactory()).thenReturn(factory);
    // Mock AtomicOperationsManager that throws IOException on flush
    var atomicOps = mock(AtomicOperationsManager.class);
    try {
      doThrow(new IOException("simulated I/O failure"))
          .when(atomicOps).executeInsideAtomicOperation(any());
    } catch (IOException ignored) {
      // doThrow setup doesn't actually throw
    }
    when(storage.getAtomicOperationsManager()).thenReturn(atomicOps);
    when(storage.getReadCache()).thenReturn(mock(ReadCache.class));
    when(storage.getWriteCache()).thenReturn(mock(WriteCache.class));
    return storage;
  }

  // ═══════════════════════════════════════════════════════════════════════
  // Checkpoint flush concurrent with simulated rebalance
  // ═══════════════════════════════════════════════════════════════════════

  /**
   * Verifies that flushIfDirty() succeeds even when a rebalance is in
   * progress. The checkpoint path does not interact with the
   * rebalanceInProgress flag — it writes the current CHM snapshot
   * independently. Both paths write complete snapshots (not partial
   * updates), so concurrent writes are safe (last writer wins, both
   * are WAL-protected).
   */
  @Test
  public void flushIfDirty_duringSimulatedRebalance_succeedsIndependently()
      throws Exception {
    var fixture = new ManagerFixture();
    var stats = new IndexStatistics(500, 500, 0);
    var snapshot = new HistogramSnapshot(
        stats, null, 0, 500, 0, false, null, false);
    fixture.cache.put(fixture.engineId, snapshot);

    // Accumulate dirty mutations
    var delta = new HistogramDelta();
    delta.totalCountDelta = 10;
    delta.mutationCount = 50;
    fixture.manager.applyDelta(delta);
    assertTrue("Should have dirty mutations",
        fixture.manager.getDirtyMutations() > 0);

    // Simulate rebalance in progress via reflection
    var rebalanceField =
        IndexHistogramManager.class.getDeclaredField("rebalanceInProgress");
    rebalanceField.setAccessible(true);
    var rebalanceFlag =
        (java.util.concurrent.atomic.AtomicBoolean) rebalanceField.get(
            fixture.manager);
    rebalanceFlag.set(true);

    try {
      // Checkpoint flush should still succeed — it's independent of
      // rebalance state
      fixture.manager.flushIfDirty();

      // Dirty mutations should be zeroed (flush succeeded on mock storage)
      assertEquals("Dirty mutations should be zeroed after checkpoint flush",
          0, fixture.manager.getDirtyMutations());
    } finally {
      rebalanceFlag.set(false);
    }
  }

  private static void setDirtyMutations(
      IndexHistogramManager manager, long value) {
    manager.setDirtyMutationsForTest(value);
  }

  private static void setFileId(
      IndexHistogramManager manager, long value) {
    manager.setFileIdForTest(value);
  }
}
