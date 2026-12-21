package com.jetbrains.youtrackdb.internal.core.storage.impl.local;

import static com.jetbrains.youtrackdb.api.config.GlobalConfiguration.STORAGE_RECORD_CACHE_ENABLED;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.github.benmanes.caffeine.cache.AsyncCache;
import com.github.benmanes.caffeine.cache.AsyncLoadingCache;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import com.github.benmanes.caffeine.cache.Scheduler;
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
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl;
import com.jetbrains.youtrackdb.internal.core.record.impl.RecordBytes;
import com.jetbrains.youtrackdb.internal.core.storage.RawBuffer;
import com.jetbrains.youtrackdb.internal.core.storage.Storage;
import com.jetbrains.youtrackdb.internal.core.storage.StorageCollection;
import com.jetbrains.youtrackdb.internal.core.storage.collection.v2.PaginatedCollectionV2;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation.CommitResult;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsTable.AtomicOperationsSnapshot;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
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
import org.mockito.MockedStatic;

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
  private StorageRecordCache observedRecordCache;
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
      if (observedRecordCache != null) {
        observedRecordCache.setGenerationTestHook(null);
      }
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

  @Test
  public void loadHitReturnsTheCachedEntryWithoutReadingTheCollection() throws Exception {
    open(true);
    var record = createEntity();
    var library = observeCacheLibrary();
    var stored = storeEntity(record);
    library.clearCalls();
    withObservedCollection(collection -> read(operation -> {
      var hit = library.load(record.id(), operation);
      library.verifyLoad(false, false);
      assertSame(stored, library.activeContents().values().iterator().next());
      assertSame(stored, hit.entry());
      assertNull(hit.readResult());
      verify(collection, never()).readRecord(anyLong(), any());
      verify(collection, never()).readRecordForCache(anyLong(), any(), any());
      return null;
    }));
  }

  @Test
  public void loadWithOwnMarkerReadsOnceAndReturnsTheEntryByIdentity() throws Exception {
    open(true);
    var record = createEntity();
    var placed = new Checkpoint();
    var library = observeCacheLibrary();
    withObservedCollection(collection -> read(operation -> {
      storage.setRecordCacheReaderTestHooks(id -> placed.hit(() -> {
        assertEquals(record.id(), id);
        assertTrue(
            library.contents().values().iterator().next() instanceof StorageRecordCache.Marker);
        verifyNoInteractions(collection);
      }), null);
      var miss = library.load(record.id(), operation);
      placed.assertCompleted();
      library.verifyLoad(true, false);
      assertRead(record.version(), ORIGINAL, miss);
      assertNotNull(miss.entry());
      assertEquals(EntityImpl.RECORD_TYPE, miss.entry().type());
      assertEquals(record.version(), miss.entry().version());
      assertTrue(miss.entry().sharedValues().isEmpty());
      assertEquals(StorageRecordCache.EMPTY_ENTRY_WEIGHT, miss.entry().weight());
      verify(collection).readRecordForCache(eq(record.id().collectionPosition()),
          same(operation), any());
      verify(collection, never()).readRecord(anyLong(), any());
      assertSame(miss.entry(), library.activeContents().values().iterator().next());
      assertSame(miss.entry(), library.load(record.id(), operation).entry());
      library.verifyLoad(false, false);
      library.activeContents();
      return null;
    }));
  }

  @Test
  public void loadWithForeignMarkerReadsWithoutReplacingOrRemovingIt() throws Exception {
    open(true);
    var record = createEntity();
    var library = observeCacheLibrary();
    var marker = cache().placeMarker(record.id());
    assertNotNull(marker);
    library.clearCalls();
    var miss = read(operation -> library.load(record.id(), operation));
    library.verifyLoad(false, false);
    assertRead(record.version(), ORIGINAL, miss);
    assertNull(miss.entry());
    assertSame(marker, library.activeContents().values().iterator().next());
  }

  @Test
  public void loadReadsNonEntityAndLeavesItsKeyVacant() throws Exception {
    open(true);
    var record = create();
    var library = observeCacheLibrary();
    var miss = read(operation -> library.load(record.id(), operation));
    library.verifyLoad(false, true);
    assertTrue(library.activeContents().isEmpty());
    assertRead(record.version(), ORIGINAL, miss);
    assertEquals(TYPE, miss.readResult().recordType());
    assertNull(miss.entry());
  }

  @Test
  public void loadReadsThroughAnExistingNonEntityEntryWithoutReplacingIt() throws Exception {
    open(true);
    var record = create();
    var library = observeCacheLibrary();
    readAndCache(record);
    var entry = lookup(record);
    assertNotNull(entry);
    assertEquals(TYPE, entry.type());
    library.clearCalls();

    var miss = read(operation -> library.load(record.id(), operation));
    assertRead(record.version(), ORIGINAL, miss);
    assertNull(miss.entry());
    library.verifyLoad(false, false);
    assertSame(entry, library.activeContents().values().iterator().next());
  }

  @Test
  public void loadDoesNotStoreAVisibleCurrentHeadAboveTheCutoff() throws Exception {
    open(true);
    var record = createEntity();
    var library = observeCacheLibrary();
    read(real -> {
      var operation = spy(real);
      long later = record.version() + 1;
      var snapshot = new AtomicOperationsSnapshot(later, later,
          new LongOpenHashSet(new long[] {later}), record.version() - 1);
      doReturn(snapshot).when(operation).getAtomicOperationsSnapshot();
      assertTrue(snapshot.isEntryVisible(record.version()));
      assertTrue(record.version() > snapshot.snapshotTs());
      var miss = library.load(record.id(), operation);
      library.verifyLoad(false, true);
      assertTrue(library.activeContents().isEmpty());
      assertRead(record.version(), ORIGINAL, miss);
      assertNull(miss.entry());
      return null;
    });
  }

  @Test
  public void loadDoesNotStoreAnOldSnapshotVersionEvenAtOrBelowItsCutoff() throws Exception {
    open(true);
    var record = createEntity();
    var library = observeCacheLibrary();
    read(old -> {
      long newer = write(operation -> updateEntity(operation, record));
      assertFalse(old.getAtomicOperationsSnapshot().isEntryVisible(newer));
      assertTrue(record.version() <= old.getAtomicOperationsSnapshot().snapshotTs());
      library.clearCalls();
      var miss = library.load(record.id(), old);
      library.verifyLoad(false, true);
      assertTrue(library.activeContents().isEmpty());
      assertRead(record.version(), ORIGINAL, miss);
      assertNull(miss.entry());
      return null;
    });
  }

  @Test
  public void loadPropagatesTheReadFailureAndRemovesItsMarker() throws Exception {
    open(true);
    var missing = new RecordId(collectionId, Long.MAX_VALUE);
    var library = observeCacheLibrary();
    read(operation -> {
      var expected = assertThrows(RecordNotFoundException.class,
          () -> ordinary.readRecord(missing, operation));
      var failure = assertThrows(RecordNotFoundException.class,
          () -> library.load(missing, operation));
      library.verifyLoad(false, true);
      assertTrue(library.activeContents().isEmpty());
      assertEquals(expected.getMessage(), failure.getMessage());
      return null;
    });
  }

  @Test
  public void loadSurvivesEntryConstructionFailureAndRetiresTheGeneration() throws Exception {
    open(true);
    var record = createEntity();
    var library = observeCacheLibrary();
    storeEntity(createEntity());
    library.clearCalls();
    var failure = new LinkageError("entry construction failed");
    storage.setRecordCacheReaderTestHooks(null, id -> {
      throw failure;
    });
    assertLoadRecovers(record, failure, library, false);
  }

  @Test
  public void loadSurvivesLibraryStoreFailureAndRetiresTheGeneration() throws Exception {
    open(true);
    var record = createEntity();
    var library = observeCacheLibrary();
    storeEntity(createEntity());
    library.clearCalls();
    var failure = new LinkageError("marker replacement failed");
    doThrow(failure).when(library.map()).replace(any(), any(), any());
    assertLoadRecovers(record, failure, library, true);
  }

  private void assertLoadRecovers(Probe record, Throwable failure, LibraryProbe library,
      boolean replacesMarker) throws Exception {
    assertFalse(library.activeContents().isEmpty());
    var log = mock(LogManager.class);
    try (var logging = mockStatic(LogManager.class)) {
      logging.when(LogManager::instance).thenReturn(log);
      var miss = read(operation -> library.load(record.id(), operation));
      library.verifyLoad(replacesMarker, false);
      library.verifyEmptySuccessor();
      assertRead(record.version(), ORIGINAL, miss);
      assertNull(miss.entry());
      verify(log).error(cache(), "Retired storage record cache after failure", failure);
    }
  }

  @Test
  public void loadDoesNotReturnAnEntryWhenACommitTookAwayItsMarker() throws Exception {
    open(true);
    var record = createEntity();
    var library = observeCacheLibrary();
    var beforeStore = new Checkpoint();
    storage.setRecordCacheReaderTestHooks(null, id -> beforeStore.hit(() -> {
      assertEquals(record.id(), id);
      beforeStore.awaitRelease();
    }));
    var threads = executor(2);
    try {
      var reader = threads.submit(() -> read(operation -> library.load(record.id(), operation)));
      beforeStore.awaitWaiting();
      assertTrue(
          library.contents().values().iterator().next() instanceof StorageRecordCache.Marker);
      // Count the old load in two parts to exclude the commit's cache operations.
      library.verifyLoad(false, false);
      long newer = threads.submit(() -> write(operation -> updateEntity(operation, record)))
          .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
      assertTrue(library.activeContents().isEmpty());
      library.clearCalls();
      storage.setRecordCacheReaderTestHooks(null, null);
      beforeStore.release();
      var old = reader.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
      beforeStore.assertCompleted();
      assertRead(record.version(), ORIGINAL, old);
      assertNull(old.entry());
      library.verifyReplacement();
      verify(library.backing()).asMap();
      library.verifyNoMoreCalls();
      assertTrue(library.activeContents().isEmpty());
      library.clearCalls();

      var now = read(operation -> library.load(record.id(), operation));
      assertRead(newer, UPDATE, now);
      assertNotNull(now.entry());
      assertEquals(newer, now.entry().version());
      library.verifyLoad(true, false);
      assertSame(now.entry(), library.activeContents().values().iterator().next());
    } finally {
      beforeStore.release();
      stop(threads);
    }
  }

  @Test
  public void loadDoesNotReturnAnEntryReplacedOnlyInARetiredGeneration() throws Exception {
    open(true);
    var record = createEntity();
    var library = observeCacheLibrary();
    var replacing = new Checkpoint();
    doAnswer(call -> {
      replacing.hit(replacing::awaitRelease);
      return library.contents().replace(call.getArgument(0), call.getArgument(1),
          call.getArgument(2));
    }).when(library.map()).replace(any(), any(), any());
    var threads = executor(2);
    try {
      var reader = threads.submit(() -> read(operation -> library.load(record.id(), operation)));
      replacing.awaitWaiting();
      assertTrue(
          library.contents().values().iterator().next() instanceof StorageRecordCache.Marker);
      var retirement = threads.submit(() -> {
        try (var caffeine = library.observeBuilders()) {
          cache().retire();
        }
      });
      retirement.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
      var successor = caffeineCache();
      assertNotSame(library.backing(), successor);
      replacing.release();
      var result = reader.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
      replacing.assertCompleted();
      assertRead(record.version(), ORIGINAL, result);
      assertNull("A replacement in a retired generation must not be reported", result.entry());
      library.verifyLoad(true, false);
      library.verifyEmptySuccessor();
      assertSame(successor, caffeineCache());
      assertTrue(library.contents().values().iterator().next() instanceof StorageRecordCacheEntry);
    } finally {
      replacing.release();
      stop(threads);
    }
  }

  @Test
  public void disabledLoadDoesNotAllocateACacheKeyOrUseTheCache() throws Exception {
    open(false);
    var record = createEntity();
    assertNull(storage.getRecordCache());
    var library = new LibraryProbe();
    var miss = read(operation -> loadWithoutCacheAllocation(library, record.id(), operation));
    assertTrue(library.caches.isEmpty());
    assertRead(record.version(), ORIGINAL, miss);
    assertNull(miss.entry());
  }

  @Test
  public void writerLoadDoesNotAllocateACacheKeyOrTouchTheLibrary() throws Exception {
    open(true);
    var record = createEntity();
    var library = observeCacheLibrary();
    storeEntity(record);
    var observed = spy(cache());
    setRecordCache(observed);
    write(operation -> {
      long pending = updateEntity(operation, record);
      library.clearCalls();
      clearInvocations(observed);
      var miss = loadWithoutCacheAllocation(library, record.id(), operation);
      verifyNoInteractions(observed);
      library.activeContents();
      assertRead(pending, UPDATE, miss);
      assertNull(miss.entry());
      operation.rollbackInProgress();
      return null;
    });
  }

  @Test
  public void loadUsesOnlyTheRequiredKeyedOperationsAtTheLibraryBoundary() throws Exception {
    open(true);
    var entity = createEntity();
    var bytes = create();
    var foreign = createEntity();
    var missing = new RecordId(collectionId, Long.MAX_VALUE);
    var library = observeCacheLibrary();
    cache().placeMarker(foreign.id());
    clearInvocations(library.backing(), library.map());
    read(operation -> {
      var store = library.load(entity.id(), operation);
      library.verifyLoad(true, false);
      var active = library.activeContents();
      assertSame(store.entry(), active.get(cacheKey(entity.id())));
      var hit = library.load(entity.id(), operation);
      library.verifyLoad(false, false);
      assertSame(hit.entry(), library.activeContents().get(cacheKey(entity.id())));
      var marker = active.get(cacheKey(foreign.id()));
      library.load(foreign.id(), operation);
      library.verifyLoad(false, false);
      assertSame(marker, library.activeContents().get(cacheKey(foreign.id())));
      library.load(bytes.id(), operation);
      library.verifyLoad(false, true);
      assertFalse(library.activeContents().containsKey(cacheKey(bytes.id())));
      assertThrows(RecordNotFoundException.class, () -> library.load(missing, operation));
      library.verifyLoad(false, true);
      assertFalse(library.activeContents().containsKey(cacheKey(missing)));
      return null;
    });
  }

  private static Object cacheKey(RecordId id) throws ReflectiveOperationException {
    var type = Class.forName(StorageRecordCache.class.getName() + "$CacheKey");
    var constructor = type.getDeclaredConstructor(RecordId.class);
    constructor.setAccessible(true);
    return constructor.newInstance(id);
  }

  private AbstractStorage.RecordLoadResult loadWithoutCacheAllocation(LibraryProbe library,
      RecordId id, AtomicOperation operation) throws ClassNotFoundException {
    var keyType = Class.forName(StorageRecordCache.class.getName() + "$CacheKey");
    try (var copies = mockConstruction(RecordId.class);
        var keys = mockConstruction(keyType);
        var markers = mockConstruction(StorageRecordCache.Marker.class);
        var caffeine = library.observeBuilders()) {
      var result = storage.loadRecord(id, operation);
      library.verifyNoMoreCalls();
      caffeine.verifyNoInteractions();
      assertTrue("Bypass must not copy the record ID for the cache",
          copies.constructed().isEmpty());
      assertTrue("Bypass must not allocate a cache key", keys.constructed().isEmpty());
      assertTrue("Bypass must not allocate a marker", markers.constructed().isEmpty());
      return result;
    }
  }

  private Probe createEntity() throws IOException {
    var rid = new ChangeableRecordId(collectionId, -1);
    long version = write(operation -> storage.createRecordInsideAtomicOperation(operation, rid,
        ORIGINAL, EntityImpl.RECORD_TYPE));
    return new Probe(new RecordId(rid), version);
  }

  private long updateEntity(AtomicOperation operation, Probe record) throws IOException {
    return storage.updateRecordInsideAtomicOperation(operation, record.id(), UPDATE,
        record.version(), EntityImpl.RECORD_TYPE);
  }

  private StorageRecordCacheEntry storeEntity(Probe record) {
    var entry = new StorageRecordCacheEntry(record.version(), EntityImpl.RECORD_TYPE,
        SharedRecordValues.empty(), StorageRecordCache.EMPTY_ENTRY_WEIGHT);
    var marker = cache().placeMarker(record.id());
    assertTrue(cache().store(record.id(), marker, entry));
    return entry;
  }

  private static void assertRead(long version, byte[] contents,
      AbstractStorage.RecordLoadResult miss) {
    assertNotNull(miss.readResult());
    assertEquals(version, miss.readResult().recordVersion());
    assertArrayEquals(contents, miss.readResult().toRawBuffer().buffer());
  }

  @FunctionalInterface
  private interface CollectionCheck {

    void run(StorageCollection collection) throws Exception;
  }

  @SuppressWarnings("unchecked")
  private void withObservedCollection(CollectionCheck check) throws Exception {
    // Count reads at the collection boundary while the disk collection still reads the pages.
    var field = AbstractStorage.class.getDeclaredField("collections");
    field.setAccessible(true);
    var collections = (List<StorageCollection>) field.get(storage);
    var original = collections.get(collectionId);
    var observed = mock(StorageCollection.class, delegatesTo(original));
    collections.set(collectionId, observed);
    try {
      check.run(observed);
    } finally {
      collections.set(collectionId, original);
    }
  }

  private record ObservedCache(Cache<?, ?> backing,
      ConcurrentMap<Object, StorageRecordCache.Item> map,
      ConcurrentMap<Object, StorageRecordCache.Item> contents) {
  }

  private final class LibraryProbe {

    private final List<ObservedCache> caches = new CopyOnWriteArrayList<>();
    private final List<Object> asyncViews = new CopyOnWriteArrayList<>();

    MockedStatic<Caffeine> observeBuilders() {
      // Install on each calling thread. Keep the real builder settings and delegate cache work.
      return mockStatic(Caffeine.class, call -> {
        var result = call.callRealMethod();
        if (!(result instanceof Caffeine<?, ?> real) || mockingDetails(real).isMock()) {
          return result;
        }
        var delegate = delegatesTo(real);
        return mock(Caffeine.class, step -> {
          var built = delegate.answer(step);
          if (built == real) {
            return step.getMock();
          }
          if (built instanceof AsyncCache<?, ?> async) {
            return observeAsync(async);
          }
          if (built instanceof Cache<?, ?> backing) {
            return registerOnce(backing);
          }
          return built;
        });
      });
    }

    @SuppressWarnings("unchecked")
    private Object observeAsync(AsyncCache<?, ?> real) {
      var type =
          real instanceof AsyncLoadingCache<?, ?> ? AsyncLoadingCache.class : AsyncCache.class;
      var backing = registerOnce(real.synchronous());
      var delegate = delegatesTo(real);
      var asyncMap = mock(ConcurrentMap.class, delegatesTo(real.asMap()));
      var observed = mock(type, call -> switch (call.getMethod().getName()) {
        case "synchronous" -> backing;
        case "asMap" -> asyncMap;
        default -> delegate.answer(call);
      });
      asyncViews.add(observed);
      asyncViews.add(asyncMap);
      return observed;
    }

    @SuppressWarnings("unchecked")
    private <K, V> Cache<K, V> registerOnce(Cache<K, V> real) {
      // The generation hook can receive a wrapper from the builder observer.
      for (var observed : caches) {
        if (observed.backing() == real) {
          return real;
        }
      }
      var type = real instanceof LoadingCache<?, ?> ? LoadingCache.class : Cache.class;
      var contents = (ConcurrentMap<Object, StorageRecordCache.Item>) real.asMap();
      var map = (ConcurrentMap<Object, StorageRecordCache.Item>) mock(ConcurrentMap.class,
          delegatesTo(contents));
      var delegate = delegatesTo(real);
      var backing = mock(type,
          call -> call.getMethod().getName().equals("asMap") ? map : delegate.answer(call));
      caches.add(new ObservedCache(backing, map, contents));
      return (Cache<K, V>) backing;
    }

    AbstractStorage.RecordLoadResult load(RecordId id, AtomicOperation operation) {
      try (var caffeine = observeBuilders()) {
        return storage.loadRecord(id, operation);
      }
    }

    Cache<?, ?> backing() {
      return caches.getFirst().backing();
    }

    ConcurrentMap<Object, StorageRecordCache.Item> map() {
      return caches.getFirst().map();
    }

    ConcurrentMap<Object, StorageRecordCache.Item> contents() {
      return caches.getFirst().contents();
    }

    ConcurrentMap<Object, StorageRecordCache.Item> activeContents()
        throws ReflectiveOperationException {
      assertEquals("Load must not build another cache", 1, caches.size());
      assertSame(backing(), caffeineCache());
      return contents();
    }

    void verifyEmptySuccessor() throws ReflectiveOperationException {
      assertEquals("Expected exactly one successor", 2, caches.size());
      var successor = caches.get(1);
      assertNotSame(backing(), successor.backing());
      assertSame(successor.backing(), caffeineCache());
      assertTrue(successor.contents().isEmpty());
    }

    void verifyLoad(boolean stores, boolean removes) {
      verify(map()).putIfAbsent(any(), any(StorageRecordCache.Marker.class));
      if (stores) {
        verifyReplacement();
      }
      if (removes) {
        verify(map()).remove(any(), any(StorageRecordCache.Marker.class));
      }
      verify(backing(), times(stores || removes ? 2 : 1)).asMap();
      verifyNoMoreCalls();
      clearCalls();
    }

    void verifyReplacement() {
      verify(map()).replace(any(), any(StorageRecordCache.Marker.class),
          any(StorageRecordCacheEntry.class));
    }

    void verifyNoMoreCalls() {
      caches.forEach(cache -> verifyNoMoreInteractions(cache.backing(), cache.map()));
      asyncViews.forEach(view -> verifyNoMoreInteractions(view));
    }

    void clearCalls() {
      caches.forEach(cache -> clearInvocations(cache.backing(), cache.map()));
      asyncViews.forEach(view -> clearInvocations(view));
    }
  }

  private LibraryProbe observeCacheLibrary() throws ReflectiveOperationException {
    var library = new LibraryProbe();
    try (var caffeine = library.observeBuilders()) {
      var cache = new StorageRecordCache(10000, Duration.ofMinutes(1), () -> 0,
          Runnable::run, Scheduler.disabledScheduler());
      setRecordCache(cache);
      cache.setGenerationTestHook(library::registerOnce);
    }
    library.clearCalls();
    return library;
  }

  private void setRecordCache(StorageRecordCache cache) throws ReflectiveOperationException {
    var field = AbstractStorage.class.getDeclaredField("recordCache");
    field.setAccessible(true);
    field.set(storage, cache);
    if (observedRecordCache != null) {
      observedRecordCache.setGenerationTestHook(null);
    }
    observedRecordCache = cache;
  }

  private final class Checkpoint {

    private final AtomicInteger calls = new AtomicInteger();
    private final CountDownLatch arrived = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);
    private final CountDownLatch completed = new CountDownLatch(1);
    private volatile Thread waiter;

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
      waiter = Thread.currentThread();
      await(released, TIMEOUT_SECONDS);
    }

    void awaitWaiting() {
      awaitArrival();
      long start = System.nanoTime();
      while (System.nanoTime() - start < TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS)) {
        var thread = waiter;
        if (thread != null && thread.getState() == Thread.State.TIMED_WAITING) {
          return;
        }
        assertNoCheckpointFailure();
        Thread.yield();
      }
      throw new AssertionError("The checkpoint worker did not wait for release");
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
