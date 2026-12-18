package com.jetbrains.youtrackdb.internal.core.storage.impl.local;

import static com.jetbrains.youtrackdb.api.config.GlobalConfiguration.DISK_CACHE_PAGE_SIZE;
import static com.jetbrains.youtrackdb.api.config.GlobalConfiguration.STORAGE_ENCRYPTION_KEY;
import static com.jetbrains.youtrackdb.api.config.GlobalConfiguration.STORAGE_RECORD_CACHE_ENABLED;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.internal.DbTestBase;
import com.jetbrains.youtrackdb.internal.common.concur.lock.ScalableRWLock;
import com.jetbrains.youtrackdb.internal.common.function.TxFunction;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.exception.CommandInterruptedException;
import com.jetbrains.youtrackdb.internal.core.exception.DatabaseException;
import com.jetbrains.youtrackdb.internal.core.exception.InconsistentStorageMetadataException;
import com.jetbrains.youtrackdb.internal.core.exception.InvalidStorageEncryptionKeyException;
import com.jetbrains.youtrackdb.internal.core.exception.UnsupportedBackupException;
import com.jetbrains.youtrackdb.internal.core.id.ChangeableRecordId;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.record.impl.RecordBytes;
import com.jetbrains.youtrackdb.internal.core.storage.RawBuffer;
import com.jetbrains.youtrackdb.internal.core.storage.collection.PaginatedCollection;
import com.jetbrains.youtrackdb.internal.core.storage.config.CollectionBasedStorageConfiguration;
import com.jetbrains.youtrackdb.internal.core.storage.disk.DiskStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation.CommitResult;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.commons.configuration2.BaseConfiguration;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class StorageRecordCacheStructuralTest {

  private static final byte TYPE = RecordBytes.RECORD_TYPE;
  private static final byte[] BEFORE = {1, 2, 3};
  private static final byte[] AFTER = {4, 5, 6};
  private static final int TIMEOUT_SECONDS = 15;

  @Rule
  public final TemporaryFolder directory = new TemporaryFolder();

  private YouTrackDBImpl databases;
  private DatabaseSessionEmbedded session;
  private AbstractStorage storage;

  private void open(boolean enabled) {
    var configuration = new BaseConfiguration();
    configuration.setProperty(STORAGE_RECORD_CACHE_ENABLED.getKey(), enabled);
    databases = (YouTrackDBImpl) YourTracks.instance(directory.getRoot().getAbsolutePath(),
        configuration);
    databases.create("structural", DatabaseType.DISK, "admin", DbTestBase.ADMIN_PASSWORD, "admin");
    session = databases.open("structural", "admin", DbTestBase.ADMIN_PASSWORD);
    storage = session.getStorage();
  }

  @After
  public void close() {
    try {
      if (session != null) {
        session.activateOnCurrentThread();
        session.close();
      }
    } finally {
      if (databases != null) {
        databases.close();
      }
    }
  }

  @Test
  public void lateStoreAfterDropAndReuseCannotReplaceAnOldMarker() throws Exception {
    open(true);
    int collection = storage.addCollection(session, "original");
    var seeded = create(collection, BEFORE);
    var pending = create(collection, BEFORE);
    long pageVersion = read(operation -> storage.readRecord(pending, operation).recordVersion());
    var original = seed(seeded);
    var arrived = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var completed = new CountDownLatch(1);
    var checkpointFailure = new AtomicReference<Throwable>();
    var worker = Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().factory());
    storage.setRecordCacheReaderTestHooks(null, id -> {
      try {
        assertEquals(pending, id);
        arrived.countDown();
        await(release);
        completed.countDown();
      } catch (RuntimeException | Error failure) {
        checkpointFailure.set(failure);
        throw failure;
      }
    });
    try {
      // The original page can disappear after the drop. Only inspect the result's metadata.
      var late = worker.submit(() -> read(
          operation -> storage.readRecordAndCache(pending, operation).recordVersion()));
      await(arrived);
      assertNull(checkpointFailure.get());
      assertNull("The paused reader must own the marker",
          storage.getRecordCache().placeMarker(pending));
      assertSame(original, lookup(seeded));
      dropAndReuse(collection);
      // No replacement record write has had a chance to remove this marker or entry.
      release.countDown();
      assertEquals(pageVersion, late.get(TIMEOUT_SECONDS, TimeUnit.SECONDS).longValue());
      await(completed);
      assertNull("The checkpoint must not have aborted the store attempt", checkpointFailure.get());
      assertNull("The late store populated the reused collection ID", lookup(pending));
      assertNull("The drop must retire the existing entry too", lookup(seeded));
    } finally {
      release.countDown();
      storage.setRecordCacheReaderTestHooks(null, null);
      worker.shutdownNow();
      if (!worker.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
        session = null;
        databases = null;
        throw new AssertionError("Late reader did not terminate");
      }
    }
  }

  @Test
  public void publicDropRetiresAllEntriesBeforeTheReusedSlotIsWritten() throws Exception {
    open(true);
    int collection = storage.addCollection(session, "original");
    var old = create(collection, BEFORE);
    var unrelated = create(storage.addCollection(session, "unrelated"), BEFORE);
    var original = seed(old);
    var other = seed(unrelated);
    assertSame(original, lookup(old));
    assertSame(other, lookup(unrelated));
    dropAndReuse(collection);
    assertNull("The reused slot still has the dropped record entry", lookup(old));
    assertNull("A drop must retire the whole cache", lookup(unrelated));

    var replacement = create(collection, AFTER);
    assertEquals(old.getCollectionId(), replacement.getCollectionId());
    assertTrue(replacement.getCollectionPosition() > old.getCollectionPosition());
    assertArrayEquals(AFTER, readAndCache(replacement).buffer());
    assertNotNull(lookup(replacement));
  }

  @Test
  public void schemaCommitRetiresEntriesWhenItReusesTheSlotItDrops() throws Exception {
    open(true);
    int collection = session.createClass("OriginalOwner").getCollectionIds()[0];
    var old = create(collection, BEFORE);
    var original = seed(old);
    assertSame(original, lookup(old));
    replaceClass();
    assertEquals(collection, replacementCollection());
    assertNull("The schema commit left an entry at the reused slot", lookup(old));
  }

  @Test
  public void schemaDropRetiresBeforePublishingTheAppliedOperation() throws Exception {
    open(true);
    int collection = session.createClass("OriginalOwner").getCollectionIds()[0];
    var id = create(collection, BEFORE);
    var original = seed(id);
    long fileId = storage.getCollectionInstances().stream()
        .filter(instance -> instance.getId() == collection)
        .mapToLong(instance -> ((PaginatedCollection) instance).getFileId())
        .findFirst().orElseThrow();
    var cache = storage.getRecordCache();
    var manager = storage.getAtomicOperationsManager();
    var snapshot = manager.captureSnapshot();
    assertSame(original, cache.lookup(id, snapshot));
    var resultSeen = new AtomicReference<CommitResult>();
    var entryAtResult = new AtomicReference<StorageRecordCacheEntry>();
    var publicationSeen = new AtomicReference<Boolean>();
    storage.setCommitWindowTestHook(() -> {
      var operation = session.getEffectiveReadAtomicOperation();
      long commitTs = operation.getCommitTs();
      operation.registerCommitResult(fileId, (file, result) -> {
        entryAtResult.set(cache.lookup(id, snapshot));
        publicationSeen.set(manager.captureSnapshot().isEntryVisible(commitTs));
        resultSeen.set(result);
      });
    });
    try {
      replaceClass();
    } finally {
      storage.setCommitWindowTestHook(null);
    }
    assertEquals(CommitResult.APPLIED, resultSeen.get());
    assertEquals("The result callback must run before table publication", false,
        publicationSeen.get());
    assertNull("The applied drop still had a cache entry at the result callback",
        entryAtResult.get());
  }

  @Test
  public void rolledBackSchemaDropRetiresAndTheRestoredRecordCanBeCachedAgain() throws Exception {
    open(true);
    int collection = session.createClass("OriginalOwner").getCollectionIds()[0];
    var old = create(collection, BEFORE);
    var original = seed(old);
    assertSame(original, lookup(old));
    storage.setCommitWindowTestHook(() -> {
      throw new CommandInterruptedException(storage.getName(), "injected rollback");
    });
    try {
      assertThrows(CommandInterruptedException.class, this::replaceClass);
    } finally {
      storage.setCommitWindowTestHook(null);
    }
    assertEquals(collection, session.getMetadata().getSchema().getClass("OriginalOwner")
        .getCollectionIds()[0]);
    assertNull("The rolled-back drop still had the original cache entry", lookup(old));
    assertArrayEquals(BEFORE, readAndCache(old).buffer());
    assertNotNull(lookup(old));
  }

  @Test
  public void failedRetireDisablesCacheWithoutFailingPublicDrop() throws Exception {
    open(true);
    int collection = storage.addCollection(session, "original");
    var old = create(collection, BEFORE);
    var original = seed(old);
    var attempts = new AtomicInteger();
    var cache = storage.getRecordCache();
    cache.setRetireTestHook(() -> {
      attempts.incrementAndGet();
      throw new AssertionError("injected cache retirement fault");
    });
    try {
      assertSame(original, lookup(old));
      dropAndReuse(collection);
      assertEquals("The drop must attempt to retire once", 1, attempts.get());
      assertNull(lookup(old));
      assertNull("A failed generation allocation must leave the cache disabled",
          cache.placeMarker(old));
    } finally {
      cache.setRetireTestHook(null);
    }
  }

  @Test
  public void liveRestoreRetiresCachedEntriesAndReadsTheBackedUpBytes() throws Exception {
    open(true);
    int collection = storage.addCollection(session, "restored");
    var old = create(collection, BEFORE);
    Path backup = directory.newFolder("backup").toPath();
    storage.backup(backup);
    long version = read(operation -> storage.readRecord(old, operation).recordVersion());
    write(operation -> storage.updateRecordInsideAtomicOperation(operation, old, AFTER, version,
        TYPE));
    assertArrayEquals(AFTER, readAndCache(old).buffer());
    assertNotNull(lookup(old));

    storage.restoreFromBackup(backup, null);
    assertSame(storage, session.getStorage());
    assertNull("Live restore left metadata for the replaced record", lookup(old));
    assertArrayEquals(BEFORE, readAndCache(old).buffer());
    assertNotNull(lookup(old));
  }

  @Test
  public void restoreRetiresOldEntryBeforeTheFinalRetirement() throws Exception {
    open(true);
    var id = create(storage.addCollection(session, "original"), BEFORE);
    var backup = directory.newFolder("backup").toPath();
    storage.backup(backup);
    long version = read(operation -> storage.readRecord(id, operation).recordVersion());
    write(operation -> storage.updateRecordInsideAtomicOperation(operation, id, AFTER, version,
        TYPE));
    var cached = seed(id);
    var cache = storage.getRecordCache();
    var snapshot = storage.getAtomicOperationsManager().captureSnapshot();
    var originalLineage = storage.getStorageLineageIdentity();
    var observed = new AtomicInteger();
    var entryAfterReplay = new AtomicReference<StorageRecordCacheEntry>();
    cache.setRetireTestHook(() -> {
      // A live restore changes lineage before replay. The hook at the final retire runs
      // after replay and before that retire detaches the current generation.
      if (!originalLineage.equals(storage.getStorageLineageIdentity())) {
        entryAfterReplay.set(cache.lookup(id, snapshot));
        observed.incrementAndGet();
      }
    });
    try {
      assertSame(cached, cache.lookup(id, snapshot));
      storage.restoreFromBackup(backup, null);
    } finally {
      cache.setRetireTestHook(null);
    }
    assertEquals("The restore must reach the checkpoint after replay", 1, observed.get());
    assertNull("The old entry was still visible after replay", entryAfterReplay.get());
    assertArrayEquals(BEFORE, readAndCache(id).buffer());
  }

  @Test
  public void emptyDirectoryRestoreRetiresEntryAndMarker() throws Exception {
    open(true);
    var empty = directory.newFolder("empty").toPath();
    assertRejectedRestoreRetires(DatabaseException.class,
        () -> storage.restoreFromBackup(empty, null));
  }

  @Test
  public void emptySupplierRestoreRetiresEntryAndMarker() throws Exception {
    open(true);
    assertRejectedRestoreRetires(DatabaseException.class,
        () -> storage.restoreFromBackup(Collections::emptyIterator, name -> null, null));
  }

  @Test
  public void checkedSupplierFailurePreservesTheExceptionAndRetiresEntryAndMarker()
      throws Exception {
    open(true);
    int collection = storage.addCollection(session, "original");
    var id = create(collection, BEFORE);
    var pending = create(collection, BEFORE);
    var cached = seed(id);
    var cache = storage.getRecordCache();
    var failure = new IOException("Backup listing failed");

    assertNotNull(cache.placeMarker(pending));
    assertSame(cached, lookup(id));
    assertNull("The marker should already be present", cache.placeMarker(pending));
    assertSame(failure, assertThrows(IOException.class,
        () -> storage.restoreFromBackup(
            () -> {
              throw throwUnchecked(failure);
            }, name -> null, null)));
    assertNull("The rejected restore left an old entry", lookup(id));
    assertNotNull("The rejected restore left an old marker", cache.placeMarker(pending));
  }

  // A Supplier cannot declare checked exceptions, but its implementation can still throw one.
  @SuppressWarnings("unchecked")
  private static <T extends Throwable> RuntimeException throwUnchecked(Throwable failure) throws T {
    throw (T) failure;
  }

  @Test
  public void failedWriteLockAcquisitionRetiresEntryAndMarkerWithoutUnlocking() throws Exception {
    open(true);
    int collection = storage.addCollection(session, "original");
    var id = create(collection, BEFORE);
    var pending = create(collection, BEFORE);
    var cached = seed(id);
    var cache = storage.getRecordCache();
    var backup = directory.newFolder("backup").toPath();
    storage.backup(backup);

    var failure = new AssertionError("Write lock failed");
    var failingLock = new ScalableRWLock() {
      @Override
      public void exclusiveLock() {
        throw failure;
      }

      @Override
      public void exclusiveUnlock() {
        throw new AssertionError("Restore must not unlock after a failed acquisition");
      }
    };

    // Replace only this storage's lock, after backup and preparation.
    var lockField = AbstractStorage.class.getDeclaredField("stateLock");
    lockField.setAccessible(true);
    var originalLock = lockField.get(storage);
    try (var chain = DiskStorage.prepareBackupChain(storage.getName(), backup, null)) {
      assertNotNull(cache.placeMarker(pending));
      assertSame(cached, lookup(id));
      assertNull("The marker should already be present", cache.placeMarker(pending));
      lockField.set(storage, failingLock);
      try {
        assertSame(failure, assertThrows(AssertionError.class,
            () -> storage.restoreFromPreparedBackupChain(chain)));
        assertNull("The rejected restore left an old entry", lookup(id));
        assertNotNull("The rejected restore left an old marker", cache.placeMarker(pending));
      } finally {
        lockField.set(storage, originalLock);
      }
    }
  }

  @Test
  public void invalidTargetKeyRestoreRetiresEntryAndMarker() throws Exception {
    open(true);
    var backup = directory.newFolder("backup").toPath();
    storage.backup(backup);
    var context = storage.configuration.getContextConfiguration();
    var previous = context.setValue(STORAGE_ENCRYPTION_KEY, "AA==");
    try (var chain = DiskStorage.prepareBackupChain(storage.getName(), backup, null)) {
      assertRejectedRestoreRetires(InvalidStorageEncryptionKeyException.class,
          () -> storage.restoreFromPreparedBackupChain(chain));
    } finally {
      context.setValue(STORAGE_ENCRYPTION_KEY, previous);
    }
  }

  @Test
  public void incompatibleTargetPageSizeRetiresEntryAndMarker() throws Exception {
    open(true);
    var backup = directory.newFolder("backup").toPath();
    storage.backup(backup);
    var context = storage.configuration.getContextConfiguration();
    try (var chain = DiskStorage.prepareBackupChain(storage.getName(), backup, null)) {
      var previous = context.setValue(DISK_CACHE_PAGE_SIZE,
          context.getValueAsInteger(DISK_CACHE_PAGE_SIZE) * 2);
      try {
        assertRejectedRestoreRetires(IllegalArgumentException.class,
            () -> storage.restoreFromPreparedBackupChain(chain));
      } finally {
        context.setValue(DISK_CACHE_PAGE_SIZE, previous);
      }
    }
  }

  @Test
  public void crossLayoutPreparedRestoreRetiresEntryAndMarker() throws Exception {
    open(true);
    var sourceFormat = storage.getStorageFormat() == StorageFormat.LAYOUT_29
        ? StorageFormat.LAYOUT_30 : StorageFormat.LAYOUT_29;
    try (var scope = StorageBirthTestSupport.selectBirthFormat(databases, "source", sourceFormat)) {
      databases.create("source", DatabaseType.DISK, "admin", DbTestBase.ADMIN_PASSWORD, "admin");
    }
    var backup = directory.newFolder("backup").toPath();
    try (var source = databases.open("source", "admin", DbTestBase.ADMIN_PASSWORD)) {
      source.getStorage().fullBackup(backup);
    } finally {
      session.activateOnCurrentThread();
    }
    try (var chain = DiskStorage.prepareBackupChain(storage.getName(), backup, null)) {
      assertEquals(sourceFormat, chain.sourceFormat());
      assertRejectedRestoreRetires(UnsupportedBackupException.class,
          () -> storage.restoreFromPreparedBackupChain(chain));
    }
  }

  private void assertRejectedRestoreRetires(Class<? extends Throwable> expected, Runnable restore)
      throws Exception {
    int collection = storage.addCollection(session, "original");
    var id = create(collection, BEFORE);
    var pending = create(collection, BEFORE);
    var cached = seed(id);
    var cache = storage.getRecordCache();
    assertNotNull(cache.placeMarker(pending));
    assertSame(cached, lookup(id));
    assertThrows(expected, restore::run);
    assertNull("The rejected restore left an old entry", lookup(id));
    assertNotNull("The rejected restore left an old marker", cache.placeMarker(pending));
  }

  @Test
  public void failedLiveRestoreDoesNotKeepAnEntryForTheReplacedImage() throws Exception {
    open(true);
    int collection = storage.addCollection(session, "restored");
    var old = create(collection, BEFORE);
    Path bad = directory.newFolder("bad").toPath();
    // The backup header still admits this layout. The restored configuration rejects it.
    int layout = storage.getStorageFormat().layoutVersion();
    var configuration = (CollectionBasedStorageConfiguration) storage.configuration;
    write(operation -> {
      configuration.updateVersionForTesting(operation, 23);
      return null;
    });
    storage.backup(bad);
    write(operation -> {
      configuration.updateVersionForTesting(operation, layout);
      return null;
    });
    var cached = seed(old);
    assertSame(cached, lookup(old));
    try {
      var failure = assertThrows(InconsistentStorageMetadataException.class,
          () -> storage.restoreFromBackup(bad, null));
      assertTrue(failure.toString(), failure.getMessage().contains("23"));
      assertNull("The failed restore left an entry for the old image", lookup(old));
    } finally {
      // The failed configuration load leaves an interrupted image. Discard it, do not reopen it.
      session.close();
      session = null;
      storage.delete();
    }
  }

  @Test
  public void disabledCacheRemainsAbsentAcrossDropAndLiveRestore() throws Exception {
    open(false);
    int collection = storage.addCollection(session, "original");
    var old = create(collection, BEFORE);
    Path backup = directory.newFolder("backup").toPath();
    storage.backup(backup);
    assertNull(storage.getRecordCache());

    dropAndReuse(collection);
    assertNull(storage.getRecordCache());
    storage.restoreFromBackup(backup, null);
    assertNull(storage.getRecordCache());
    assertArrayEquals(BEFORE, readAndCache(old).buffer());
    assertNull(lookup(old));
  }

  private void dropAndReuse(int collection) {
    // Call the storage directly so no session delete sweep can retire individual keys.
    assertTrue(storage.dropCollection(session, collection));
    assertEquals(collection, storage.addCollection(session, "replacement"));
  }

  private void replaceClass() {
    session.begin();
    var schema = session.getMetadata().getSchema();
    schema.dropClass("OriginalOwner");
    schema.createClass("ReplacementOwner", 1);
    session.commit();
  }

  private int replacementCollection() {
    return session.getMetadata().getSchema().getClass("ReplacementOwner").getCollectionIds()[0];
  }

  private RecordId create(int collection, byte[] bytes) throws IOException {
    var rid = new ChangeableRecordId(collection, -1);
    write(operation -> storage.createRecordInsideAtomicOperation(operation, rid, bytes, TYPE));
    return new RecordId(rid);
  }

  private <T> T write(TxFunction<T> action) throws IOException {
    storage.stateLock.readLock().lock();
    try {
      return storage.getAtomicOperationsManager().calculateInsideAtomicOperation(action);
    } finally {
      storage.stateLock.readLock().unlock();
    }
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

  private RawBuffer readAndCache(RecordId id) throws Exception {
    return read(operation -> storage.readRecordAndCache(id, operation).toRawBuffer());
  }

  private StorageRecordCacheEntry lookup(RecordId id) throws Exception {
    return read(operation -> storage.lookupRecordCache(id, operation));
  }

  private StorageRecordCacheEntry seed(RecordId id) throws Exception {
    var buffer = readAndCache(id);
    var entry = lookup(id);
    assertNotNull("A storage read must populate the cache before the structural change", entry);
    assertEquals(buffer.recordVersion(), entry.version());
    return entry;
  }

  private static void await(CountDownLatch latch) {
    try {
      assertTrue("Cache reader checkpoint timed out",
          latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new AssertionError(failure);
    }
  }
}
