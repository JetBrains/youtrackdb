package com.jetbrains.youtrackdb.internal.core.storage.impl.local;

import static com.jetbrains.youtrackdb.api.config.GlobalConfiguration.STORAGE_RECORD_CACHE_ENABLED;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.benmanes.caffeine.cache.Cache;
import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.api.exception.RecordNotFoundException;
import com.jetbrains.youtrackdb.internal.DbTestBase;
import com.jetbrains.youtrackdb.internal.common.function.TxFunction;
import com.jetbrains.youtrackdb.internal.common.log.LogManager;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.id.ChangeableRecordId;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.record.impl.RecordBytes;
import com.jetbrains.youtrackdb.internal.core.storage.RawBuffer;
import com.jetbrains.youtrackdb.internal.core.storage.Storage;
import com.jetbrains.youtrackdb.internal.core.storage.collection.v2.PaginatedCollectionV2;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation.CommitResult;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsTable.AtomicOperationsSnapshot;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.commons.configuration2.BaseConfiguration;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class StorageRecordCacheReaderTest {

  private static final String DB = "readers";
  private static final String LABEL = "CacheReaderProbe";
  private static final byte TYPE = RecordBytes.RECORD_TYPE;
  private static final byte[] ORIGINAL = {1, 2, 3};
  private static final byte[] UPDATE = {4, 5, 6};
  private static final int TIMEOUT_SECONDS = 10;

  @Rule
  public final TemporaryFolder directory = new TemporaryFolder();

  private YouTrackDBImpl databases;
  private DatabaseSessionEmbedded db;
  private AbstractStorage storage;
  private Storage ordinary;
  private int collectionId;
  private final AtomicReference<Throwable> checkpointFailure = new AtomicReference<>();

  private void open(boolean enabled) {
    var configuration = new BaseConfiguration();
    configuration.setProperty(STORAGE_RECORD_CACHE_ENABLED.getKey(), enabled);
    databases = (YouTrackDBImpl) YourTracks.instance(directory.getRoot().getAbsolutePath(),
        configuration);
    databases.create(DB, DatabaseType.DISK, "admin", DbTestBase.ADMIN_PASSWORD, "admin");
    db = databases.open(DB, "admin", DbTestBase.ADMIN_PASSWORD);
    collectionId = db.createClass(LABEL).getCollectionIds()[0];
    storage = db.getStorage();
    ordinary = storage;
  }

  @After
  public void close() {
    try {
      if (storage != null) {
        storage.setRecordCacheReaderTestHooks(null, null);
      }
      if (db != null) {
        db.activateOnCurrentThread();
        db.close();
      }
      if (databases != null) {
        databases.close();
      }
    } finally {
      assertNoCheckpointFailure();
    }
  }

  private record Probe(RecordId id, long version) {
  }

  private Probe create() throws IOException {
    return create(ORIGINAL);
  }

  private Probe create(byte[] bytes) throws IOException {
    var rid = new ChangeableRecordId(collectionId, -1);
    long version = write(operation -> storage.createRecordInsideAtomicOperation(operation, rid,
        bytes, TYPE));
    return new Probe(new RecordId(rid), version);
  }

  private <T> T write(TxFunction<T> action) throws IOException {
    storage.stateLock.readLock().lock();
    try {
      return storage.getAtomicOperationsManager().calculateInsideAtomicOperation(action);
    } finally {
      storage.stateLock.readLock().unlock();
    }
  }

  private long update(AtomicOperation operation, Probe record) throws IOException {
    return storage.updateRecordInsideAtomicOperation(operation, record.id(), UPDATE,
        record.version(), TYPE);
  }

  private <T> T read(TxFunction<T> action) throws Exception {
    var operation = storage.startStorageTx();
    try {
      return action.accept(operation);
    } finally {
      operation.deactivate();
      storage.resetTsMin();
    }
  }

  private RawBuffer readAndCache(Probe record) throws Exception {
    return read(operation -> storage.readRecordAndCache(record.id(), operation).toRawBuffer());
  }

  private StorageRecordCache cache() {
    var cache = storage.getRecordCache();
    assertNotNull(cache);
    return cache;
  }

  private StorageRecordCacheEntry lookup(Probe record) throws Exception {
    return read(operation -> storage.lookupRecordCache(record.id(), operation));
  }

  private void assertVacant(RecordId id) {
    var marker = cache().placeMarker(id);
    assertNotNull("Expected neither an entry nor a marker for " + id, marker);
    cache().removeMarker(id, marker);
  }

  @Test
  public void oldSnapshotReadsHistoryWithoutStoringItAndCannotLookUpTheNewHead()
      throws Exception {
    open(true);
    var record = create();
    read(old -> {
      long newer = write(operation -> update(operation, record));
      assertFalse(old.getAtomicOperationsSnapshot().isEntryVisible(newer));
      var history = storage.readRecordAndCache(record.id(), old).toRawBuffer();
      assertEquals(record.version(), history.recordVersion());
      assertArrayEquals(ORIGINAL, history.buffer());
      assertVacant(record.id());

      assertEquals(newer, readAndCache(record).recordVersion());
      assertEquals(newer, lookup(record).version());
      assertNull(storage.lookupRecordCache(record.id(), old));
      return null;
    });
  }

  @Test
  public void readerCannotStoreIntoAGenerationCreatedAfterTheWriterStep() throws Exception {
    lateStore((record, newer) -> cache().retire());
  }

  @Test
  public void readerCannotStoreAfterACommitRemovedItsMarkerInTheSameGeneration() throws Exception {
    lateStore((record, newer) -> {
    });
  }

  @Test
  public void readerCannotStoreAnOldVersionAfterEvictionOfTheNewHeadInTheSameGeneration()
      throws Exception {
    lateStore((record, newer) -> {
      var backing = caffeineCache();
      assertEquals(newer, readAndCache(record).recordVersion());
      assertEquals(newer, lookup(record).version());
      assertSame(backing, caffeineCache());

      // A zero weight limit evicts every positive-weight entry. Restore the limit before
      // releasing the old reader so eviction cannot hide an incorrect late insertion.
      var eviction = backing.policy().eviction().orElseThrow();
      long maximum = eviction.getMaximum();
      eviction.setMaximum(0);
      backing.cleanUp();
      assertTrue("Caffeine did not evict the new head", backing.asMap().isEmpty());
      eviction.setMaximum(maximum);
      assertSame("Eviction must not swap the generation", backing, caffeineCache());
      assertVacant(record.id());
    });
  }

  @FunctionalInterface
  private interface AfterCommit {

    void run(Probe record, long newer) throws Exception;
  }

  private void lateStore(AfterCommit afterCommit) throws Exception {
    open(true);
    var record = create();
    var beforeReplacement = new Checkpoint();
    storage.setRecordCacheReaderTestHooks(null, id -> beforeReplacement.hit(() -> {
      assertEquals(record.id(), id);
      beforeReplacement.awaitRelease();
    }));
    var threads = executor(1);
    try {
      var reader = threads.submit(() -> read(
          operation -> storage.readRecordAndCache(record.id(), operation).recordVersion()));
      beforeReplacement.awaitArrival();
      // The page read finished and its marker is present. Commit must clear the marker.
      assertNull(cache().placeMarker(record.id()));
      long newer = write(operation -> update(operation, record));
      assertVacant(record.id());
      // Only the paused reader uses this checkpoint. A new reader can finish its own store.
      storage.setRecordCacheReaderTestHooks(null, null);
      afterCommit.run(record, newer);
      beforeReplacement.release();
      assertEquals(record.version(), reader.get(TIMEOUT_SECONDS, TimeUnit.SECONDS).longValue());
      beforeReplacement.assertCompleted();
      assertNull("The late replacement installed stale metadata", lookup(record));
      assertVacant(record.id());
      assertEquals(newer, read(operation -> ordinary.readRecord(record.id(), operation)
          .recordVersion()).longValue());
    } finally {
      beforeReplacement.release();
      stop(threads);
    }
  }

  private Cache<?, ?> caffeineCache() throws ReflectiveOperationException {
    // Inspect the backing generation as the component tests do.
    var current = StorageRecordCache.class.getDeclaredField("current");
    current.setAccessible(true);
    var generation = ((AtomicReference<?>) current.get(cache())).get();
    var backing = generation.getClass().getDeclaredField("cache");
    backing.setAccessible(true);
    return (Cache<?, ?>) backing.get(generation);
  }

  @Test
  public void changingTheCallerIdAfterMarkerPlacementKeepsTheReadAndStoreOnTheFirstRecord()
      throws Exception {
    open(true);
    var first = create();
    var second = create(UPDATE);
    assertTrue(first.version() != second.version());
    var mutable = new ChangeableRecordId(first.id());
    var marker = new Checkpoint();
    storage.setRecordCacheReaderTestHooks(id -> marker.hit(() -> {
      assertEquals(first.id(), id);
      marker.awaitRelease();
    }), null);
    var threads = executor(1);
    try {
      var reader = threads.submit(() -> read(
          operation -> storage.readRecordAndCache(mutable, operation).toRawBuffer()));
      marker.awaitArrival();
      mutable.setCollectionPosition(second.id().collectionPosition());
      marker.release();
      var observed = reader.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
      marker.assertCompleted();

      var expected = read(operation -> ordinary.readRecord(first.id(), operation).toRawBuffer());
      var entry = lookup(first);
      assertNotNull(entry);
      assertEquals("The first key must not hold the second record's version",
          expected.recordVersion(), entry.version());
      assertEquals(expected.recordType(), entry.type());
      assertEquals(expected.recordVersion(), observed.recordVersion());
      assertArrayEquals(expected.buffer(), observed.buffer());
      assertVacant(second.id());
    } finally {
      marker.release();
      stop(threads);
    }
  }

  @Test
  public void admittedWriterNeverPlacesAMarkerAndReadsItsOwnPrivateBytes() throws Exception {
    open(true);
    var record = create();
    var placements = new AtomicInteger();
    storage.setRecordCacheReaderTestHooks(id -> placements.incrementAndGet(), null);
    write(operation -> {
      // Admission, not the first change, starts the bypass.
      assertArrayEquals(ORIGINAL, storage.readRecordAndCache(record.id(), operation)
          .toRawBuffer().buffer());
      long pending = update(operation, record);
      var privateRead = storage.readRecordAndCache(record.id(), operation).toRawBuffer();
      assertArrayEquals(UPDATE, privateRead.buffer());
      assertEquals(pending, privateRead.recordVersion());
      assertNull(storage.lookupRecordCache(record.id(), operation));
      assertEquals("An admitted writer placed a marker", 0, placements.get());
      assertVacant(record.id());
      operation.rollbackInProgress();
      return null;
    });
    assertEquals("An admitted writer placed a marker", 0, placements.get());
    assertVacant(record.id());
    assertArrayEquals(ORIGINAL, read(operation -> ordinary.readRecord(record.id(), operation)
        .toRawBuffer().buffer()));
  }

  @Test
  public void markerPlacedAfterApplyBeforePublicationCannotStoreHistory() throws Exception {
    open(true);
    var record = create();
    long file = storage.getCollectionInstances().stream()
        .filter(candidate -> candidate.getId() == record.id().collectionId())
        .map(candidate -> ((PaginatedCollectionV2) candidate).getFileId()).findFirst()
        .orElseThrow();
    var beforePublish = new Checkpoint();
    var readerPlacedMarker = new Checkpoint();
    storage.setRecordCacheReaderTestHooks(id -> readerPlacedMarker.hit(() -> {
      assertEquals(record.id(), id);
      assertFalse("The writer was released before marker placement", beforePublish.isReleased());
    }), null);
    var threads = executor(2);
    try {
      var writer = threads.submit(() -> write(operation -> {
        long version = update(operation, record);
        operation.registerCommitResult(file, (ignored, result) -> beforePublish.hit(() -> {
          assertEquals(CommitResult.APPLIED, result);
          beforePublish.awaitRelease();
        }));
        return version;
      }));
      beforePublish.awaitArrival();
      var reader = threads.submit(() -> readAndCache(record));
      readerPlacedMarker.awaitArrival();
      readerPlacedMarker.assertCompleted();
      assertNull(cache().placeMarker(record.id()));
      // The independent reader needs the collection shared lock to finish its history read.
      beforePublish.release();
      long newer = writer.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
      beforePublish.assertCompleted();
      var history = reader.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
      assertEquals(record.version(), history.recordVersion());
      assertArrayEquals(ORIGINAL, history.buffer());
      assertVacant(record.id());
      storage.setRecordCacheReaderTestHooks(null, null);
      assertEquals(newer, readAndCache(record).recordVersion());
    } finally {
      beforePublish.release();
      stop(threads);
    }
  }

  @Test
  public void validatedOptimisticAndPinnedHeadsStoreOnlyMetadataWithEmptyValues() throws Exception {
    open(true);
    for (var bytes : new byte[][] {ORIGINAL, new byte[128 * 1024]}) {
      var record = create(bytes);
      assertVacant(record.id());
      var buffer = readAndCache(record);
      var entry = lookup(record);
      assertNotNull(entry);
      assertArrayEquals(bytes, buffer.buffer());
      assertEquals(record.version(), entry.version());
      assertEquals(TYPE, entry.type());
      assertTrue(entry.sharedValues().isEmpty());
      assertEquals(StorageRecordCache.EMPTY_ENTRY_WEIGHT, entry.weight());
    }
  }

  @Test
  public void missingRecordAndUnexpectedReadErrorPropagateAndRemoveTheMarker() throws Exception {
    open(true);
    var record = create();
    var missing = new RecordId(record.id().collectionId(), Long.MAX_VALUE);
    read(operation -> {
      var expected = assertThrows(RecordNotFoundException.class,
          () -> ordinary.readRecord(missing, operation));
      var observed = assertThrows(RecordNotFoundException.class,
          () -> storage.readRecordAndCache(missing, operation));
      assertEquals(expected.getMessage(), observed.getMessage());
      return null;
    });
    assertVacant(missing);

    var operation = mock(AtomicOperation.class);
    when(operation.getCommitTsUnsafe()).thenReturn(-1L);
    var failure = new IllegalStateException("injected storage read failure");
    when(operation.getOptimisticReadScope()).thenThrow(failure);
    var expected = assertThrows(IllegalStateException.class,
        () -> ordinary.readRecord(record.id(), operation));
    assertSame(expected, assertThrows(IllegalStateException.class,
        () -> storage.readRecordAndCache(record.id(), operation)));
    assertVacant(record.id());
  }

  @Test
  public void readersLeaveAnExistingEntryAndAForeignMarkerUntouched() throws Exception {
    open(true);
    var record = create();
    readAndCache(record);
    var present = lookup(record);
    assertNotNull(present);
    assertArrayEquals(ORIGINAL, readAndCache(record).buffer());
    assertSame(present, lookup(record));

    cache().remove(record.id());
    var foreign = cache().placeMarker(record.id());
    assertNotNull(foreign);
    assertArrayEquals(ORIGINAL, readAndCache(record).buffer());
    assertTrue(cache().store(record.id(), foreign, present));
  }

  @Test
  public void disabledCacheHasNoReaderWorkAndReturnsTheSameRecordAsTheOrdinaryRead()
      throws Exception {
    open(false);
    var record = create();
    var calls = new AtomicInteger();
    storage.setRecordCacheReaderTestHooks(id -> calls.incrementAndGet(),
        id -> calls.incrementAndGet());
    assertNull(storage.getRecordCache());
    read(operation -> {
      var expected = ordinary.readRecord(record.id(), operation).toRawBuffer();
      var observed = storage.readRecordAndCache(record.id(), operation).toRawBuffer();
      assertEquals(expected.recordVersion(), observed.recordVersion());
      assertEquals(expected.recordType(), observed.recordType());
      assertArrayEquals(expected.buffer(), observed.buffer());
      assertNull(storage.lookupRecordCache(record.id(), operation));
      return null;
    });
    assertEquals(0, calls.get());
  }

  @Test
  public void ordinaryReadOnEnabledStorageLeavesAMissVacantAndExecutesNoStoreCheckpoint()
      throws Exception {
    open(true);
    var record = create();
    var calls = new AtomicInteger();
    storage.setRecordCacheReaderTestHooks(id -> calls.incrementAndGet(),
        id -> calls.incrementAndGet());
    assertArrayEquals(ORIGINAL, read(operation -> ordinary.readRecord(record.id(), operation)
        .toRawBuffer().buffer()));
    assertVacant(record.id());
    assertEquals(0, calls.get());
  }

  @Test
  public void failureDuringEntryConstructionRetiresAndLogsWithoutFailingTheRead() throws Exception {
    open(true);
    var sentinel = create();
    var record = create();
    readAndCache(sentinel);
    assertNotNull(lookup(sentinel));
    var failure = new LinkageError("cache entry construction failed");
    var constructing = new Checkpoint();
    storage.setRecordCacheReaderTestHooks(null, id -> {
      constructing.hit(() -> assertEquals(record.id(), id));
      throw failure;
    });
    var log = mock(LogManager.class);
    try (var logging = mockStatic(LogManager.class)) {
      logging.when(LogManager::instance).thenReturn(log);
      assertArrayEquals(ORIGINAL, readAndCache(record).buffer());
      verify(log).error(cache(), "Retired storage record cache after failure", failure);
    }
    constructing.assertCompleted();
    assertNull("Failure did not retire the reader's cache generation", lookup(sentinel));
    assertVacant(record.id());
  }

  @Test
  public void markerCheckpointFailureAlsoRetiresWithoutFailingTheRead() throws Exception {
    open(true);
    var record = create();
    var failure = new LinkageError("cache marker preparation failed");
    var placing = new Checkpoint();
    storage.setRecordCacheReaderTestHooks(id -> {
      placing.hit(() -> assertEquals(record.id(), id));
      throw failure;
    }, null);
    var log = mock(LogManager.class);
    try (var logging = mockStatic(LogManager.class)) {
      logging.when(LogManager::instance).thenReturn(log);
      assertArrayEquals(ORIGINAL, readAndCache(record).buffer());
      verify(log).error(cache(), "Retired storage record cache after failure", failure);
    }
    placing.assertCompleted();
    assertVacant(record.id());
  }

  @Test
  public void lookupPreparationFailureRetiresAndLogsInsteadOfEscaping() throws Exception {
    open(true);
    var record = create();
    readAndCache(record);
    assertNotNull(lookup(record));
    var operation = mock(AtomicOperation.class);
    when(operation.getCommitTsUnsafe()).thenReturn(-1L);
    var failure = new LinkageError("cache lookup snapshot unavailable");
    when(operation.getAtomicOperationsSnapshot()).thenThrow(failure);
    var log = mock(LogManager.class);
    try (var logging = mockStatic(LogManager.class)) {
      logging.when(LogManager::instance).thenReturn(log);
      assertNull(storage.lookupRecordCache(record.id(), operation));
      verify(log).error(cache(), "Retired storage record cache after failure", failure);
    }
    assertVacant(record.id());
    assertArrayEquals(ORIGINAL, readAndCache(record).buffer());
  }

  @Test
  public void stateReadOwnershipSurvivesSuccessfulAndMissingReads() throws Exception {
    open(true);
    var record = create();
    var missing = new RecordId(record.id().collectionId(), Long.MAX_VALUE);
    read(operation -> {
      storage.stateLock.readLock().lock();
      try {
        assertEquals(record.version(), storage.readRecordAndCache(record.id(), operation)
            .recordVersion());
        assertTrue(storage.stateLock.isReadLockedByCurrentThread());
        assertThrows(RecordNotFoundException.class,
            () -> storage.readRecordAndCache(missing, operation));
        assertTrue(storage.stateLock.isReadLockedByCurrentThread());
      } finally {
        storage.stateLock.readLock().unlock();
      }
      return null;
    });
  }

  @Test
  public void writerLookupBypassesAnOlderEntryEvenWhenThatEntryIsVisible() throws Exception {
    open(true);
    var record = create();
    readAndCache(record);
    var visible = lookup(record);
    assertNotNull(visible);
    write(operation -> {
      assertTrue(operation.getAtomicOperationsSnapshot().isEntryVisible(visible.version()));
      update(operation, record);
      assertSame(visible, cache().lookup(record.id(), operation.getAtomicOperationsSnapshot()));
      assertNull("The admitted writer could use cached old metadata",
          storage.lookupRecordCache(record.id(), operation));
      assertArrayEquals(UPDATE, storage.readRecordAndCache(record.id(), operation)
          .toRawBuffer().buffer());
      operation.rollbackInProgress();
      return null;
    });
    assertSame(visible, lookup(record));
  }

  @Test
  public void separateReaderOnTheWriterThreadSeesCommittedStateAndTheCommitClearsOldMetadata()
      throws Exception {
    open(true);
    var record = create();
    readAndCache(record);
    assertNotNull(lookup(record));
    long newer = write(writer -> {
      long pending = update(writer, record);
      var reader = storage.getAtomicOperationsManager().startAtomicOperation();
      try {
        // Let the ordinary read own its state lock. It is not reentrant in read mode.
        storage.stateLock.readLock().unlock();
        RawBuffer expected;
        try {
          expected = ordinary.readRecord(record.id(), reader).toRawBuffer();
        } finally {
          storage.stateLock.readLock().lock();
        }
        assertEquals(record.version(), expected.recordVersion());
        assertArrayEquals(ORIGINAL, expected.buffer());
        var entry = storage.lookupRecordCache(record.id(), reader);
        assertNotNull(entry);
        assertEquals(expected.recordVersion(), entry.version());
        assertEquals(expected.recordType(), entry.type());

        // Leave a miss so this separate operation also exercises reader population.
        cache().remove(record.id());
        var observed = storage.readRecordAndCache(record.id(), reader).toRawBuffer();
        assertEquals(expected.recordVersion(), observed.recordVersion());
        assertEquals(expected.recordType(), observed.recordType());
        assertArrayEquals(expected.buffer(), observed.buffer());
        var stored = storage.lookupRecordCache(record.id(), reader);
        assertNotNull(stored);
        assertEquals(expected.recordVersion(), stored.version());
        assertEquals(expected.recordType(), stored.type());
      } finally {
        reader.deactivate();
      }
      return pending;
    });
    read(reader -> {
      var observed = ordinary.readRecord(record.id(), reader).toRawBuffer();
      assertEquals(newer, observed.recordVersion());
      assertArrayEquals(UPDATE, observed.buffer());
      var entry = storage.lookupRecordCache(record.id(), reader);
      if (entry == null) {
        assertVacant(record.id());
      } else {
        assertEquals(observed.recordVersion(), entry.version());
        assertEquals(observed.recordType(), entry.type());
      }
      return null;
    });
  }

  @Test
  public void lookupReturnsVisibleMetadataWhileAnotherThreadHoldsStateWriteMode()
      throws Exception {
    open(true);
    var record = create();
    readAndCache(record);
    var entry = lookup(record);
    assertNotNull(entry);
    var locked = new CountDownLatch(1);
    var unlock = new CountDownLatch(1);
    var threads = executor(2);
    try {
      read(operation -> {
        var holder = threads.submit(() -> {
          storage.stateLock.writeLock().lock();
          try {
            locked.countDown();
            await(unlock, 2 * TIMEOUT_SECONDS);
          } finally {
            storage.stateLock.writeLock().unlock();
          }
        });
        try {
          await(locked, TIMEOUT_SECONDS);
          var lookup = threads.submit(() -> storage.lookupRecordCache(record.id(), operation));
          assertSame(entry, lookup.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        } finally {
          unlock.countDown();
          holder.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }
        return null;
      });
    } finally {
      stop(threads);
    }
  }

  @Test
  public void visibleCurrentHeadAboveTheSnapshotCutoffIsNotStored() throws Exception {
    open(true);
    var record = create();
    var operation = spy(storage.getAtomicOperationsManager().startAtomicOperation());
    try {
      // The table scan can observe a later active operation and accept an earlier head
      // through minActiveOperationTs, even if that head is above its captured cutoff.
      long later = record.version() + 1;
      var snapshot = new AtomicOperationsSnapshot(later, later,
          new LongOpenHashSet(new long[] {later}), record.version() - 1);
      doReturn(snapshot).when(operation).getAtomicOperationsSnapshot();
      assertTrue(record.version() > snapshot.snapshotTs());
      assertTrue(snapshot.isEntryVisible(record.version()));

      var head = storage.readRecordAndCache(record.id(), operation).toRawBuffer();
      assertEquals(record.version(), head.recordVersion());
      assertArrayEquals(ORIGINAL, head.buffer());
      assertVacant(record.id());
    } finally {
      operation.deactivate();
    }
    // A real snapshot that includes the same head can populate the key.
    assertEquals(record.version(), readAndCache(record).recordVersion());
    assertEquals(record.version(), lookup(record).version());
  }

  private final class Checkpoint {

    private final AtomicInteger calls = new AtomicInteger();
    private final CountDownLatch arrived = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);
    private final CountDownLatch completed = new CountDownLatch(1);

    void hit(Runnable action) {
      try {
        assertEquals("Unexpected checkpoint call", 1, calls.incrementAndGet());
        arrived.countDown();
        action.run();
        completed.countDown();
      } catch (RuntimeException | Error failure) {
        checkpointFailure.compareAndSet(null, failure);
        throw failure;
      }
    }

    void awaitArrival() {
      await(arrived, TIMEOUT_SECONDS);
    }

    void awaitRelease() {
      await(released, TIMEOUT_SECONDS);
    }

    boolean isReleased() {
      return released.getCount() == 0;
    }

    void release() {
      released.countDown();
    }

    void assertCompleted() {
      await(completed, TIMEOUT_SECONDS);
      assertNoCheckpointFailure();
    }
  }

  private void assertNoCheckpointFailure() {
    var failure = checkpointFailure.get();
    if (failure != null) {
      throw new AssertionError("A record cache checkpoint failed", failure);
    }
  }

  private static ExecutorService executor(int concurrency) {
    return Executors.newFixedThreadPool(concurrency, Thread.ofPlatform().daemon().factory());
  }

  private void stop(ExecutorService threads) throws InterruptedException {
    threads.shutdownNow();
    if (!threads.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
      // A stuck worker can hold storage state protection. Do not wait on it again in teardown.
      databases = null;
      db = null;
      throw new AssertionError("Record cache reader workers did not terminate");
    }
  }

  private static void await(CountDownLatch latch, int timeoutSeconds) {
    try {
      assertTrue("The cache reader checkpoint was not reached",
          latch.await(timeoutSeconds, TimeUnit.SECONDS));
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new AssertionError(failure);
    }
  }
}
