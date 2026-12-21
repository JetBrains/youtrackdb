package com.jetbrains.youtrackdb.internal.core.storage.impl.local;

import static com.jetbrains.youtrackdb.api.config.GlobalConfiguration.LINK_COLLECTION_EMBEDDED_TO_BTREE_THRESHOLD;
import static com.jetbrains.youtrackdb.api.config.GlobalConfiguration.STORAGE_COLLECTION_GC_PAUSE_INTERVAL;
import static com.jetbrains.youtrackdb.api.config.GlobalConfiguration.STORAGE_MERGE_CONCURRENT_EDGE_ADDITIONS;
import static com.jetbrains.youtrackdb.api.config.GlobalConfiguration.STORAGE_RECORD_CACHE_ENABLED;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.internal.DbTestBase;
import com.jetbrains.youtrackdb.internal.common.concur.resource.SharedResourceAbstract;
import com.jetbrains.youtrackdb.internal.common.function.TxFunction;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBInternalEmbedded;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.index.lifecycle.IndexBuildStateStore.CreatedRecord;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal;
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl;
import com.jetbrains.youtrackdb.internal.core.record.impl.RecordBytes;
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl;
import com.jetbrains.youtrackdb.internal.core.storage.StorageCollection;
import com.jetbrains.youtrackdb.internal.core.storage.collection.v2.PaginatedCollectionV2;
import com.jetbrains.youtrackdb.internal.core.storage.config.CollectionBasedStorageConfiguration;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation.CommitResult;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationTestBridge;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsTable.AtomicOperationsSnapshot;
import com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3.BTree;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import org.apache.commons.configuration2.BaseConfiguration;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class StorageRecordCacheWriterTest {

  // Use an unrestricted snapshot only to inspect the exact cache item before publication.
  private static final AtomicOperationsSnapshot ALL_VERSIONS =
      new AtomicOperationsSnapshot(Long.MAX_VALUE, Long.MAX_VALUE, new LongOpenHashSet(),
          Long.MAX_VALUE);
  private static final String DB = "writers";
  private static final String LABEL = "CacheWriterProbe";
  private static final byte BYTES = RecordBytes.RECORD_TYPE;

  @Rule
  public TemporaryFolder directory = new TemporaryFolder();

  private YouTrackDBImpl databases;
  private DatabaseSessionEmbedded db;
  private AbstractStorage storage;
  private IndexBuildStateStorageBackend buildState;
  private boolean pureAdditions;

  @Before
  public void open() {
    databases = newManager();
    databases.create(DB, DatabaseType.DISK, "admin", DbTestBase.ADMIN_PASSWORD, "admin");
    openSession();
  }

  private YouTrackDBImpl newManager() {
    var configuration = new BaseConfiguration();
    if (pureAdditions) {
      configuration.setProperty(STORAGE_MERGE_CONCURRENT_EDGE_ADDITIONS.getKey(), true);
      configuration.setProperty(STORAGE_COLLECTION_GC_PAUSE_INTERVAL.getKey(), Integer.MAX_VALUE);
      configuration.setProperty(LINK_COLLECTION_EMBEDDED_TO_BTREE_THRESHOLD.getKey(), -1);
    }
    return (YouTrackDBImpl) YourTracks.instance(directory.getRoot().getAbsolutePath(),
        configuration);
  }

  private void openSession() {
    db = databases.open(DB, "admin", DbTestBase.ADMIN_PASSWORD);
    storage = db.getStorage();
    buildState = new IndexBuildStateStorageBackend(storage);
  }

  @After
  public void close() {
    if (db != null) {
      db.activateOnCurrentThread();
      db.close();
      db = null;
    }
    if (databases != null) {
      databases.close();
      databases = null;
    }
  }

  private void reopen() {
    close();
    databases = newManager();
    openSession();
  }

  private StorageRecordCache cache() {
    var cache = storage.getRecordCache();
    assertNotNull(cache);
    return cache;
  }

  private StorageRecordCacheEntry seed(RecordId id, long version, byte type) {
    var values = SharedRecordValues.empty();
    var entry = new StorageRecordCacheEntry(version, type, values,
        StorageRecordCache.EMPTY_ENTRY_WEIGHT + 32);
    var marker = cache().placeMarker(id);
    assertNotNull(marker);
    assertTrue(cache().store(id, marker, entry));
    cache().addSharedValue(id, values, new SharedRecordValues.Item(
        "shared", "value", PropertyTypeInternal.STRING));
    return entry;
  }

  private StorageRecordCacheEntry item(RecordId id) {
    return cache().lookup(id, ALL_VERSIONS);
  }

  private <T> T atomicWrite(TxFunction<T> body) throws IOException {
    storage.stateLock.readLock().lock();
    try {
      return storage.getAtomicOperationsManager().calculateInsideAtomicOperation(operation -> {
        var value = body.accept(operation);
        assertTrue(storage.stateLock.isReadLockedByCurrentThread());
        return value;
      });
    } finally {
      storage.stateLock.readLock().unlock();
    }
  }

  private StorageCollection collection(RecordId id) {
    return storage.getCollectionInstances().stream()
        .filter(candidate -> candidate.getId() == id.collectionId()).findFirst().orElseThrow();
  }

  private RecordId createEntity() {
    db.createClass(LABEL);
    db.begin();
    var record = db.newEntity(LABEL);
    record.setProperty("value", 1);
    db.commit();
    return new RecordId(record.getIdentity());
  }

  @Test
  public void versionOnlyCommitKeepsStoredBytesAndSharedValues() {
    var id = createEntity();
    var oldBytes = read(id);
    db.begin();
    var record = (EntityImpl) db.loadEntity(id);
    var original = seed(id, record.getVersion(), record.getRecordType());
    record.setProperty("value", 2);
    record.setContentChanged(false);
    var timestamp = new AtomicReference<Long>();
    storage.setAfterCommitTimestampTestHook(timestamp::set);
    try {
      db.commit();
    } finally {
      storage.setAfterCommitTimestampTestHook(null);
    }

    var versioned = item(id);
    assertEquals(timestamp.get().longValue(), versioned.version());
    assertSame(original.sharedValues(), versioned.sharedValues());
    assertEquals(original.type(), versioned.type());
    assertEquals(original.weight(), versioned.weight());
    assertArrayEquals(oldBytes, read(id));
  }

  @Test
  public void versionOnlyCommitCannotUndoAnEarlierContentWriteInTheSameCommit() {
    var id = createEntity();
    db.begin();
    var record = (EntityImpl) db.loadEntity(id);
    var original = seed(id, record.getVersion(), record.getRecordType());
    record.setProperty("value", 2);
    var firstBytes = db.getSerializer().toStream(db, record);
    record.setProperty("value", 3);
    record.setContentChanged(false);

    var operation = db.getActiveTransaction().getAtomicOperation();
    var timestampSeen = new AtomicReference<Long>();
    var staged = new ArrayList<RecordId>();
    storage.setRecordCacheWriteTestHook(written -> staged.add(new RecordId(written)));
    // Stage the content write once this commit owns a timestamp. Normal commit dispatch then
    // writes only the version, even though it serializes a different value.
    storage.setAfterCommitTimestampTestHook(timestamp -> {
      timestampSeen.set(timestamp);
      try {
        var version = storage.updateRecordInsideAtomicOperation(operation, id, firstBytes,
            original.version(), record.getRecordType());
        record.setVersion(version);
        assertSame(original, item(id));
      } catch (IOException failure) {
        throw new UncheckedIOException(failure);
      }
    });
    try {
      db.commit();
    } finally {
      storage.setAfterCommitTimestampTestHook(null);
      storage.setRecordCacheWriteTestHook(null);
    }

    assertEquals(List.of(id, id), staged);
    var replaced = item(id);
    assertEquals(timestampSeen.get().longValue(), replaced.version());
    assertEquals(original.type(), replaced.type());
    assertTrue(replaced.sharedValues().isEmpty());
    assertEquals(StorageRecordCache.EMPTY_ENTRY_WEIGHT, replaced.weight());
    assertArrayEquals(firstBytes, read(id));
  }

  @Test
  public void contentAndVersionWritesStageOneCacheEffectForTheirRecord() throws Exception {
    var id = createEntity();
    db.begin();
    var record = (EntityImpl) db.loadEntity(id);
    record.setProperty("value", 2);
    var content = db.getSerializer().toStream(db, record);
    record.setProperty("value", 3);
    record.setContentChanged(false);

    var operation = db.getActiveTransaction().getAtomicOperation();
    var writes = operation.getClass().getDeclaredField("recordCacheWrites");
    writes.setAccessible(true);
    var fileId = ((PaginatedCollectionV2) collection(id)).getFileId();
    var effectCount = new AtomicInteger(-1);
    var staged = new ArrayList<RecordId>();
    storage.setRecordCacheWriteTestHook(written -> staged.add(new RecordId(written)));
    // Record page apply sees both writes before the writer step consumes the effects.
    AtomicOperationTestBridge.installPageApplyHook(operation,
        new AtomicOperationTestBridge.TestPageApplyHook() {
          @Override
          public void beforePageApply(long file, long pageIndex) {
            if (file == fileId) {
              try {
                var effects = writes.get(operation);
                effectCount.set(effects instanceof Map<?, ?> keyed
                    ? keyed.size() : ((List<?>) effects).size());
              } catch (IllegalAccessException failure) {
                throw new AssertionError(failure);
              }
            }
          }
        });
    storage.setAfterCommitTimestampTestHook(timestamp -> {
      try {
        record.setVersion(storage.updateRecordInsideAtomicOperation(operation, id, content,
            record.getVersion(), record.getRecordType()));
      } catch (IOException failure) {
        throw new UncheckedIOException(failure);
      }
    });
    try {
      db.commit();
    } finally {
      storage.setAfterCommitTimestampTestHook(null);
      storage.setRecordCacheWriteTestHook(null);
    }

    assertEquals(List.of(id, id), staged);
    assertEquals("The writer must apply one effect for this record", 1, effectCount.get());
  }

  private byte[] read(RecordId id) {
    var reader = storage.getAtomicOperationsManager().startAtomicOperation();
    try {
      return storage.readRecord(id, reader).toRawBuffer().buffer();
    } finally {
      reader.deactivate();
    }
  }

  @Test
  public void rollbackDiscardsRecordEffectsAndAnyPendingRetirement() throws Exception {
    var created = buildState.create(Map.of("value", 1));
    var id = new RecordId(created.identity());
    var original = seed(id, created.record().version(), BYTES);
    var oldBytes = read(id);
    var collection = collection(id);
    var injected = new AtomicInteger();
    for (var failCollection : new boolean[] {false, true}) {
      storage.setRecordCacheWriteTestHook(written -> {
        if (failCollection) {
          injected.incrementAndGet();
          throw new LinkageError("cache collection failed before rollback");
        }
      });
      try {
        atomicWrite(operation -> {
          storage.updateRecordInsideAtomicOperation(operation, id, new byte[] {42},
              original.version(), BYTES);
          assertSame(original, item(id));
          assertArrayEquals(new byte[] {42},
              collection.readRecord(id.collectionPosition(), operation).toRawBuffer().buffer());
          operation.rollbackInProgress();
          return null;
        });
      } finally {
        storage.setRecordCacheWriteTestHook(null);
      }
      assertSame(original, item(id));
      assertArrayEquals(oldBytes, read(id));
    }
    assertEquals(1, injected.get());
  }

  @Test
  public void standaloneBuildStateCreateUpdateAndDeleteClearMarkersAndReplaceOrRemoveEntries() {
    var markerOnCreate = new AtomicReference<StorageRecordCache.Marker>();
    storage.setRecordCacheWriteTestHook(id -> markerOnCreate.set(
        cache().placeMarker(new RecordId(id))));
    CreatedRecord created;
    try {
      created = buildState.create(Map.of("value", 1));
    } finally {
      storage.setRecordCacheWriteTestHook(null);
    }
    var id = new RecordId(created.identity());
    assertNotNull(markerOnCreate.get());
    assertFalse(cache().store(id, markerOnCreate.get(),
        new StorageRecordCacheEntry(created.record().version(), BYTES,
            SharedRecordValues.empty(), 100)));
    var markerOnUpdate = cache().placeMarker(id);
    assertNotNull(markerOnUpdate);
    var updated = buildState.update(id, created.record().version(), Map.of("value", 2));
    var original = seed(id, updated.version(), BYTES);
    assertFalse(cache().store(id, markerOnUpdate, original));

    var updatedAgain = buildState.update(id, updated.version(), Map.of("value", 3));
    assertEquals(updatedAgain.version(), item(id).version());
    assertTrue(item(id).sharedValues().isEmpty());
    buildState.delete(id, updatedAgain.version());
    assertNull(item(id));
    assertTrue(buildState.read(id).isEmpty());
  }

  @Test
  public void embeddedBuildStateWriteLeavesItsMarkerUntilTheOwningOperationPublishes()
      throws Exception {
    var hookMarker = new AtomicReference<StorageRecordCache.Marker>();
    storage
        .setRecordCacheWriteTestHook(id -> hookMarker.set(cache().placeMarker(new RecordId(id))));
    RecordId id;
    try {
      id = atomicWrite(operation -> {
        var created = buildState.createInsideAtomicOperation(operation, Map.of("value", 1));
        var createdId = new RecordId(created.identity());
        assertNotNull(hookMarker.get());
        assertNull("The original marker survives the component boundary",
            cache().placeMarker(createdId));
        return createdId;
      });
    } finally {
      storage.setRecordCacheWriteTestHook(null);
    }
    assertNotNull("The owning operation removes the marker", cache().placeMarker(id));
    assertEquals(Map.of("value", 1), buildState.read(id).orElseThrow().value());
  }

  @Test
  public void updateWithNoEntryOrMarkerDoesNotPopulateTheCache() {
    var created = buildState.create(Map.of("value", 1));
    var id = new RecordId(created.identity());
    assertNull(item(id));
    buildState.update(id, created.record().version(), Map.of("value", 2));
    assertNull(item(id));
    assertNotNull(cache().placeMarker(id));
  }

  @Test
  public void configurationUpdateDoesNotStageOrReplaceAnEntryAtItsPhysicalIdentity()
      throws Exception {
    var key = "writerProbe";
    storage.setProperty(key, "first");
    var config = (CollectionBasedStorageConfiguration) storage.configuration;
    var collectionField = config.getClass().getDeclaredField("collection");
    collectionField.setAccessible(true);
    var collection = (StorageCollection) collectionField.get(config);
    var indexField = config.getClass().getDeclaredField("btree");
    indexField.setAccessible(true);
    @SuppressWarnings("unchecked")
    var index = (BTree<String>) indexField.get(config);
    var reader = storage.getAtomicOperationsManager().startAtomicOperation();
    RecordId id;
    long version;
    try {
      var property = index.get("property_" + key, reader);
      id = new RecordId(collection.getId(), property.getCollectionPosition());
      version =
          collection.readRecord(id.collectionPosition(), reader).toRawBuffer().recordVersion();
    } finally {
      reader.deactivate();
    }

    var original = seed(id, version, (byte) 0);
    var staged = new AtomicInteger();
    storage.setRecordCacheWriteTestHook(rid -> staged.incrementAndGet());
    try {
      storage.setProperty(key, "second");
    } finally {
      storage.setRecordCacheWriteTestHook(null);
    }
    assertEquals("second", storage.getProperty(key));
    assertEquals(0, staged.get());
    assertSame(original, item(id));
  }

  @Test
  public void disabledSwitchNeverRunsTheStagingHookInARecordCommit() {
    storage.setProperty(STORAGE_RECORD_CACHE_ENABLED.getKey(), "false");
    reopen();
    assertNull(storage.getRecordCache());
    db.createClass(LABEL);
    var staged = new AtomicInteger();
    storage.setRecordCacheWriteTestHook(id -> staged.incrementAndGet());
    try {
      db.begin();
      db.newEntity(LABEL).setProperty("value", 1);
      db.commit();
    } finally {
      storage.setRecordCacheWriteTestHook(null);
    }
    assertEquals(0, staged.get());
  }

  @Test
  public void stagingErrorOnFirstRecordDoesNotSkipSecondAndRetiresOnlyAtPublication() {
    db.createClass(LABEL);
    var unrelated = buildState.create(Map.of("value", 1));
    var other = new RecordId(unrelated.identity());
    var original = seed(other, unrelated.record().version(), BYTES);
    var staged = new ArrayList<RecordId>();
    var presentDuringStaging = new ArrayList<StorageRecordCacheEntry>();
    var result = new AtomicReference<CommitResult>();
    var entryBeforePublication = new AtomicReference<>(original);
    var fileId = ((PaginatedCollectionV2) collection(other)).getFileId();
    db.begin();
    var operation = db.getActiveTransaction().getAtomicOperation();
    storage.setRecordCacheWriteTestHook(id -> {
      staged.add(new RecordId(id));
      presentDuringStaging.add(item(other));
      if (staged.size() == 1) {
        operation.registerCommitResult(fileId, (ignored, outcome) -> {
          entryBeforePublication.set(item(other));
          result.set(outcome);
        });
        throw new LinkageError("cache staging failed on the first record");
      }
    });
    var first = db.newEntity(LABEL);
    first.setProperty("value", 1);
    var second = db.newEntity(LABEL);
    second.setProperty("value", 2);
    try {
      db.commit();
    } finally {
      storage.setRecordCacheWriteTestHook(null);
    }
    var firstId = new RecordId(first.getIdentity());
    var secondId = new RecordId(second.getIdentity());
    assertEquals(2, staged.size());
    assertTrue(staged.containsAll(List.of(firstId, secondId)));
    assertEquals(List.of(original, original), presentDuringStaging);
    assertEquals(CommitResult.APPLIED, result.get());
    assertNull(entryBeforePublication.get());
    assertNull(item(other));
    assertNotNull(cache().placeMarker(other));

    reopen();
    db.begin();
    assertEquals(1, ((Number) db.loadEntity(firstId).getProperty("value")).intValue());
    assertEquals(2, ((Number) db.loadEntity(secondId).getProperty("value")).intValue());
    db.commit();
  }

  @Test
  public void writerReplacesEntryAfterRecordPageApplyAndBeforeResultCallback() throws Exception {
    var created = buildState.create(Map.of("value", 1));
    var id = new RecordId(created.identity());
    var original = seed(id, created.record().version(), BYTES);
    var fileId = ((PaginatedCollectionV2) collection(id)).getFileId();
    var duringApply = new ArrayList<StorageRecordCacheEntry>();
    var atResult = new AtomicReference<StorageRecordCacheEntry>();
    long version = atomicWrite(operation -> {
      var updated = storage.updateRecordInsideAtomicOperation(operation, id, new byte[] {42},
          original.version(), BYTES);
      AtomicOperationTestBridge.installPageApplyHook(operation,
          new AtomicOperationTestBridge.TestPageApplyHook() {
            @Override
            public void beforePageApply(long file, long pageIndex) {
              if (file == fileId) {
                duringApply.add(item(id));
              }
            }
          });
      operation.registerCommitResult(fileId, (file, result) -> atResult.set(item(id)));
      return updated;
    });

    assertFalse("The commit must apply a page in the record file", duringApply.isEmpty());
    for (var observed : duringApply) {
      assertSame("The original entry must survive record page apply", original, observed);
    }
    assertNotNull(atResult.get());
    assertEquals(version, atResult.get().version());
    assertTrue(atResult.get().sharedValues().isEmpty());
  }

  @Test
  public void writerIterationFailureRetiresCacheWithoutFailingRecordCommit() throws Exception {
    var created = buildState.create(Map.of("value", 1));
    var id = new RecordId(created.identity());
    var original = seed(id, created.record().version(), BYTES);
    var other = buildState.create(Map.of("value", 2));
    var otherId = new RecordId(other.identity());
    seed(otherId, other.record().version(), BYTES);
    var fileId = ((PaginatedCollectionV2) collection(id)).getFileId();
    var resultSeen = new AtomicReference<CommitResult>();
    var attempts = new AtomicInteger();
    atomicWrite(operation -> {
      storage.updateRecordInsideAtomicOperation(operation, id, new byte[] {42},
          original.version(), BYTES);
      operation.registerCommitResult(fileId, (file, result) -> resultSeen.set(result));
      // Fail during iteration, before any cache primitive runs.
      var writes = operation.getClass().getDeclaredField("recordCacheWrites");
      writes.setAccessible(true);
      assertNotNull(writes.get(operation));
      writes.set(operation, new AbstractMap<RecordId, Object>() {
        @Override
        public Set<Entry<RecordId, Object>> entrySet() {
          return new AbstractSet<>() {
            @Override
            public Iterator<Entry<RecordId, Object>> iterator() {
              attempts.incrementAndGet();
              throw new LinkageError("cache effect iteration failed");
            }

            @Override
            public int size() {
              return 1;
            }
          };
        }
      });
      assertSame(original, item(id));
      return null;
    });

    assertEquals(1, attempts.get());
    assertEquals(CommitResult.APPLIED, resultSeen.get());
    assertNull(item(id));
    assertNull(item(otherId));
    reopen();
    assertArrayEquals(new byte[] {42}, read(id));
  }

  @Test
  public void inDoubtWithoutRecordEffectsDisablesCacheUntilReopen() {
    var created = buildState.create(Map.of("value", 1));
    var id = new RecordId(created.identity());
    seed(id, created.record().version(), BYTES);
    var failure = new LinkageError("before apply of a non-record page");
    var results = new ArrayList<CommitResult>();
    try {
      assertSame(failure, assertThrows(LinkageError.class, () -> atomicWrite(operation -> {
        var file = operation.addFile("writer-in-doubt.dat", true);
        var page = operation.allocatePageForWrite(file, 0);
        page.getChanges().setByteValue(null, (byte) 31, 100);
        operation.releasePageFromWrite(page);
        operation.registerCommitResult(file, (ignored, result) -> results.add(result));
        AtomicOperationTestBridge.installPageApplyHook(operation,
            new AtomicOperationTestBridge.TestPageApplyHook() {
              @Override
              public void beforePageApply(long fileId, long pageIndex) {
                throw failure;
              }
            });
        return null;
      })));
      assertEquals(List.of(CommitResult.IN_DOUBT), results);
      assertNull(item(id));
      assertNull(cache().placeMarker(id));
      var later = buildState.create(Map.of("value", 2));
      assertNull(cache().placeMarker(new RecordId(later.identity())));
    } finally {
      // The raw manager call has no storage exception boundary. Mark the storage for recovery
      // as that boundary would. A clean checkpoint cannot close an in-doubt operation.
      storage.moveToErrorStateIfNeeded(failure);
    }
    reopen();
    assertNotNull(cache().placeMarker(id));
  }

  @Test
  public void overlappingWritesPublishInRecordOrderAndBeforeSnapshotVisibility() throws Exception {
    var created = buildState.create(Map.of("value", 1));
    var id = new RecordId(created.identity());
    var original = seed(id, created.record().version(), BYTES);
    var firstStaged = new CountDownLatch(1);
    var allowFirstToApply = new CountDownLatch(1);
    var firstVersion = new AtomicReference<Long>();
    var beforeVisibility = new AtomicReference<StorageRecordCacheEntry>();
    var beforePublication = new AtomicReference<AtomicOperationsSnapshot>();
    var resultSeen = new AtomicReference<CommitResult>();
    var secondThread = new AtomicReference<Thread>();
    var targetCollection = (PaginatedCollectionV2) collection(id);
    var fileId = targetCollection.getFileId();
    var lockField = SharedResourceAbstract.class.getDeclaredField("rwLock");
    lockField.setAccessible(true);
    var collectionLock = (ReentrantReadWriteLock) lockField.get(targetCollection);
    var executor = Executors.newFixedThreadPool(2, Thread.ofPlatform().daemon().factory());
    try {
      var first = executor.submit(() -> atomicWrite(operation -> {
        var version = storage.updateRecordInsideAtomicOperation(operation, id, new byte[] {21},
            original.version(), BYTES);
        firstVersion.set(version);
        // Reuse the operation result callback as an observation point before table publication.
        operation.registerCommitResult(fileId, (file, result) -> {
          resultSeen.set(result);
          beforeVisibility.set(item(id));
          var reader = storage.getAtomicOperationsManager().startAtomicOperation();
          try {
            beforePublication.set(reader.getAtomicOperationsSnapshot());
          } finally {
            reader.deactivate();
          }
        });
        assertTrue(collectionLock.isWriteLockedByCurrentThread());
        firstStaged.countDown();
        await(allowFirstToApply);
        return version;
      }));
      await(firstStaged);
      var second = executor.submit(() -> atomicWrite(operation -> {
        secondThread.set(Thread.currentThread());
        return storage.updateRecordInsideAtomicOperation(operation, id, new byte[] {22},
            firstVersion.get(), BYTES);
      }));
      awaitCollectionWaiter(collectionLock, secondThread);
      assertTrue(collectionLock.isWriteLocked());
      assertSame(original, item(id));
      allowFirstToApply.countDown();

      assertEquals(firstVersion.get(), first.get(10, TimeUnit.SECONDS));
      long secondVersion = second.get(10, TimeUnit.SECONDS);
      assertEquals(CommitResult.APPLIED, resultSeen.get());
      assertNotNull(beforeVisibility.get());
      assertEquals(firstVersion.get().longValue(), beforeVisibility.get().version());
      assertNotNull(beforePublication.get());
      assertFalse(beforePublication.get().isEntryVisible(firstVersion.get()));
      assertEquals(secondVersion, item(id).version());
      assertArrayEquals(new byte[] {22}, read(id));
    } finally {
      allowFirstToApply.countDown();
      executor.shutdownNow();
      if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
        // A worker with a stuck collection lock can still hold the storage state lock.
        // Do not let fixture teardown wait on that lock.
        databases = null;
        db = null;
        throw new AssertionError("Record writers did not terminate");
      }
    }
  }

  private static void awaitCollectionWaiter(ReentrantReadWriteLock collectionLock,
      AtomicReference<Thread> secondThread) {
    var start = System.nanoTime();
    while (System.nanoTime() - start < Duration.ofSeconds(5).toNanos()) {
      var waiter = secondThread.get();
      if (waiter != null && waiter.getState() == Thread.State.WAITING
          && collectionLock.hasQueuedThread(waiter)) {
        return;
      }
      LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
    }
    throw new AssertionError("Second writer did not wait for the target collection lock");
  }

  private static void await(CountDownLatch latch) throws InterruptedException {
    assertTrue("The ordered commit checkpoint was not reached", latch.await(10, TimeUnit.SECONDS));
  }

  @Test
  public void deferredPureAdditionMergeUpdatesTheEntryToTheActualStoredVersion() {
    pureAdditions = true;
    reopen();
    var engine = (YouTrackDBInternalEmbedded) databases.internal;

    db.begin();
    var source = (VertexEntityImpl) db.newVertex();
    source.addEdge(db.newVertex());
    db.commit();
    var id = new RecordId(source.getIdentity());

    db.begin();
    var stale = (VertexEntityImpl) db.load(id);
    var readVersion = stale.getVersion();
    var staleEdge = stale.addEdge(db.newVertex());
    long winnerVersion;
    try (var winnerSession = engine.openNoAuthorization(DB)) {
      winnerSession.begin();
      var winner = (VertexEntityImpl) winnerSession.load(id);
      winner.addEdge(winnerSession.newVertex());
      winnerSession.commit();
      winnerVersion = winner.getVersion();
    }
    assertTrue(winnerVersion > readVersion);
    var original = seed(id, winnerVersion, stale.getRecordType());
    db.activateOnCurrentThread();
    db.commit();

    db.begin();
    var merged = (VertexEntityImpl) db.load(id);
    var edgeVersion = db.load(staleEdge.getIdentity()).getVersion();
    assertTrue(edgeVersion > winnerVersion);
    assertEquals(readVersion, stale.getVersionNoLoad());
    assertEquals(new PureAdditionRanges.Range(readVersion, edgeVersion),
        storage.getPureAdditionRanges().get(id));
    assertEquals(edgeVersion, merged.getVersion());
    assertEquals(edgeVersion, item(id).version());
    assertTrue(item(id).sharedValues().isEmpty());
    assertFalse(item(id).sharedValues() == original.sharedValues());
    db.commit();
  }
}
