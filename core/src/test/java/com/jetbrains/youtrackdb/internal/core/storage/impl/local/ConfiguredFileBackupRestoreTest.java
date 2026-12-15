package com.jetbrains.youtrackdb.internal.core.storage.impl.local;

import static com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileRole.LINK_BAG_TREE;
import static com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileRole.POSITION_MAP;
import static com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileRole.RECORD_DATA;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.common.serialization.types.LongSerializer;
import com.jetbrains.youtrackdb.internal.core.config.YouTrackDBConfig;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.storage.cache.CacheEntry;
import com.jetbrains.youtrackdb.internal.core.storage.disk.DiskStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileIdentity;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileNames;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.base.DurablePage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.LogSequenceNumber;
import com.jetbrains.youtrackdb.internal.core.storage.ridbag.ridbagbtree.EdgeKey;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipInputStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Exercises backup of pending configured files and restore to real layout 31 storage. */
public class ConfiguredFileBackupRestoreTest {

  private static final String SOURCE = "source";
  private static final String BASE = "base";
  private static final String RESTORED = "restored";
  private static final String ITEM = "Item";
  private static final String OTHER = "Other";
  private static final int FILE_ID_BYTES = LongSerializer.LONG_SIZE;
  private static final int PAGE_INDEX_BYTES = LongSerializer.LONG_SIZE;

  @Rule
  public final TemporaryFolder folder = TemporaryFolder.builder().assureDeletion().build();

  @Test
  public void restoredPagelessBackupEntryPersistsFirstPageAtOffsetZero() throws Exception {
    var backup = folder.newFolder().toPath();
    RID first;
    PageFileIdentity data;
    try (var manager = manager()) {
      try (var source = create(manager)) {
        int collection = createCollection(source, ITEM);
        int component = component(source, collection);
        data = new PageFileIdentity(RECORD_DATA, component);
        var storage = source.getStorage();
        storage.synch();
        var pageSize = storage.getWriteCache().pageSize();
        var base = fullBackup(storage, backup);
        for (var role : List.of(RECORD_DATA, POSITION_MAP, LINK_BAG_TREE)) {
          var identity = new PageFileIdentity(role, component);
          assertAbsent(path(SOURCE, identity));
          assertEquals(FILE_ID_BYTES, entry(base, identity).length);
        }

        // Restore the full unit alone to see the files before any incremental unit runs.
        restore(manager, BASE, backup);
        for (var file : base.entrySet()) {
          var restored = path(BASE, file.getKey());
          assertTrue(restored.toString(), Files.isRegularFile(restored, NOFOLLOW_LINKS));
          if (file.getValue().length == FILE_ID_BYTES) {
            assertEquals(restored.toString(), 0, Files.size(restored));
          }
        }
        try (var restored = open(manager, BASE)) {
          restored.executeInTx(tx -> assertEquals(0, restored.countClass(ITEM)));
        }
        source.activateOnCurrentThread();

        first = insert(source, ITEM, "first record");
        storage.synch();
        var tail = entry(incrementalBackup(storage, backup), data);
        assertTrue("Incremental unit must carry page zero", tail.length >=
            FILE_ID_BYTES + PAGE_INDEX_BYTES + pageSize);
        assertEquals(0, nativeBuffer(tail).getLong(FILE_ID_BYTES));
        assertTrue(Files.isRegularFile(path(SOURCE, data), NOFOLLOW_LINKS));
        assertTrue(Files.size(path(SOURCE, data)) >= pageSize);
      }
      restore(manager, RESTORED, backup);
      try (var restored = open(manager, RESTORED)) {
        assertValue(restored, first, "first record");
        var dataPath = path(RESTORED, data);
        assertTrue(Files.isRegularFile(dataPath, NOFOLLOW_LINKS));
        assertTrue(Files.size(dataPath) >= restored.getStorage().getWriteCache().pageSize());
      }
    }
  }

  @Test
  public void incrementalRestoreRetainsIntactUnchangedBucket() throws Exception {
    var backup = folder.newFolder().toPath();
    RID one;
    RID two;
    RID changed;
    try (var manager = manager()) {
      try (var source = create(manager)) {
        int collection = createCollection(source, ITEM);
        var data = new PageFileIdentity(RECORD_DATA, component(source, collection));
        createCollection(source, OTHER);
        one = insert(source, ITEM, "one");
        two = insert(source, ITEM, "two");
        changed = insert(source, OTHER, "before");
        var storage = source.getStorage();
        storage.synch();
        var dataPath = path(SOURCE, data);
        assertTrue(Files.isRegularFile(dataPath, NOFOLLOW_LINKS));
        var original = Files.readAllBytes(dataPath);
        assertTrue(original.length > 0);
        assertTrue(entry(fullBackup(storage, backup), data).length > FILE_ID_BYTES);

        source.executeInTx(tx -> tx.loadEntity(changed).setProperty("value", "after"));
        storage.synch();
        var tail = incrementalBackup(storage, backup);
        assertEquals(FILE_ID_BYTES, entry(tail, data).length);
        assertTrue(Files.isRegularFile(dataPath, NOFOLLOW_LINKS));
        assertArrayEquals(original, Files.readAllBytes(dataPath));
        assertValue(source, one, "one");
        assertValue(source, two, "two");
      }
      restore(manager, RESTORED, backup);
      try (var restored = open(manager, RESTORED)) {
        assertValue(restored, one, "one");
        assertValue(restored, two, "two");
        assertValue(restored, changed, "after");
      }
    }
  }

  @Test
  public void linkBagTreeRestoresFirstLinkFromIncrementalBackup() throws Exception {
    var backup = folder.newFolder().toPath();
    RID owner;
    RID target;
    try (var manager = manager()) {
      try (var source = create(manager)) {
        var tree = backupEmptyTree(source, backup);
        target = insert(source, ITEM, "target");
        owner = insert(source, ITEM, "owner");
        addTreeLink(source, owner, target);
        var storage = source.getStorage();
        storage.synch();
        assertTrue(Files.isRegularFile(path(SOURCE, tree), NOFOLLOW_LINKS));
        assertTrue(entry(incrementalBackup(storage, backup), tree).length > FILE_ID_BYTES);
      }
      restore(manager, RESTORED, backup);
      try (var restored = open(manager, RESTORED)) {
        assertTreeLink(restored, owner, target);
        assertValue(restored, target, "target");
      }
    }
  }

  @Test
  public void linkBagTreeRestoredAtZeroBytesAcceptsFirstLinkAndReopens() throws Exception {
    var backup = folder.newFolder().toPath();
    RID owner;
    RID target;
    try (var manager = manager()) {
      PageFileIdentity identity;
      try (var source = create(manager)) {
        identity = backupEmptyTree(source, backup);
      }
      restore(manager, RESTORED, backup);
      var treePath = path(RESTORED, identity);
      assertZeroByteFile(treePath);
      try (var restored = open(manager, RESTORED)) {
        var storage = restored.getStorage();
        int collection = restored.getMetadata().getSchema().getClass(ITEM).getCollectionIds()[0];
        storage.getAtomicOperationsManager().executeInsideAtomicOperation(op -> {
          var tree = storage.captureCollectionOwner(collection, op).tree();
          assertNotNull(tree);
          assertEquals(0, storage.getWriteCache().getFilledUpTo(tree.getFileId()));
          try (var entries = tree.iterateEntriesMajor(new EdgeKey(0, 0, 0, 0), true, true, op)) {
            assertFalse(entries.iterator().hasNext());
          }
        });
        assertZeroByteFile(treePath);
        target = insert(restored, ITEM, "target");
        owner = insert(restored, ITEM, "owner");
        addTreeLink(restored, owner, target);
        storage.synch();
        assertTrue(Files.isRegularFile(treePath, NOFOLLOW_LINKS));
        assertTrue(Files.size(treePath) > 0);
      }
    }
    try (var manager = manager(); var restored = open(manager, RESTORED)) {
      assertTreeLink(restored, owner, target);
      assertValue(restored, target, "target");
    }
  }

  @Test
  public void layout31ReadPastExtentWithoutStoreLeavesPendingBlank() throws Exception {
    try (var manager = manager(); var source = create(manager)) {
      var identity = emptyDataFile(source);
      var storage = source.getStorage();
      var writeCache = storage.getWriteCache();
      var readCache = storage.getReadCache();
      var file = writeCache.fileIdByName(PageFileNames.layout28(identity));
      assertEquals(0, writeCache.getFilledUpTo(file));
      assertAbsent(path(SOURCE, identity));
      var entry = readCache.loadForRead(file, 2, writeCache, true);
      try {
        assertArrayEquals(blankPage(writeCache.pageSize()),
            pageBytes(entry, writeCache.pageSize()));
      } finally {
        readCache.releaseFromRead(entry);
      }

      assertEquals(3, writeCache.getFilledUpTo(file));
      var cached = readCache.silentLoadForRead(file, 2, writeCache, true);
      assertNotNull(cached);
      try {
        assertSame(entry, cached);
      } finally {
        readCache.releaseFromRead(cached);
      }
      assertNoStoredPage(storage, file, 2);
      writeCache.flush(file);
      assertAbsent(path(SOURCE, identity));
    }
  }

  @Test
  public void fullBackupCopiesUnstoredLogicalGapWithoutMaterializingSource() throws Exception {
    var backup = folder.newFolder().toPath();
    try (var manager = manager(); var source = create(manager)) {
      var identity = emptyDataFile(source);
      var storage = source.getStorage();
      var writeCache = storage.getWriteCache();
      var readCache = storage.getReadCache();
      var file = writeCache.fileIdByName(PageFileNames.layout28(identity));
      assertEquals(0, writeCache.getFilledUpTo(file));
      assertAbsent(path(SOURCE, identity));

      // Extend to page two without storing it. Pages zero and one remain silent misses.
      var last = readCache.loadForRead(file, 2, writeCache, true);
      readCache.releaseFromRead(last);
      assertEquals(3, writeCache.physicalSizeForBackupSnapshot(file));
      assertSilentMiss(storage, file, 0);
      assertSilentMiss(storage, file, 1);

      var size = writeCache.pageSize();
      var data = entry(fullBackup(storage, backup), identity);
      assertEquals(FILE_ID_BYTES + 3 * (PAGE_INDEX_BYTES + size), data.length);
      int offset = FILE_ID_BYTES;
      for (int page = 0; page < 3; page++) {
        assertEquals(page, nativeBuffer(data).getLong(offset));
        offset += PAGE_INDEX_BYTES;
        assertArrayEquals(blankPage(size), Arrays.copyOfRange(data, offset, offset + size));
        offset += size;
        assertNoStoredPage(storage, file, page);
      }
      assertSilentMiss(storage, file, 0);
      assertSilentMiss(storage, file, 1);
      assertEquals(3, writeCache.physicalSizeForBackupSnapshot(file));
      writeCache.flush(file);
      assertAbsent(path(SOURCE, identity));
    }
  }

  private YouTrackDBImpl manager() {
    return (YouTrackDBImpl) YourTracks.instance(folder.getRoot().toPath());
  }

  private DatabaseSessionEmbedded create(YouTrackDBImpl manager) throws Exception {
    try (var birth = StorageBirthTestSupport.selectBirthFormat(manager, SOURCE,
        StorageFormat.LAYOUT_31)) {
      manager.create(SOURCE, DatabaseType.DISK, config(), "admin", "admin", "admin");
    }
    return open(manager, SOURCE);
  }

  private static YouTrackDBConfig config() {
    return YouTrackDBConfig.builder()
        .addGlobalConfigurationParameter(GlobalConfiguration.WAL_KEEP_SINGLE_SEGMENT, false)
        .addGlobalConfigurationParameter(GlobalConfiguration.WAL_FUZZY_CHECKPOINT_INTERVAL, 3600)
        .addGlobalConfigurationParameter(GlobalConfiguration.DISK_WRITE_CACHE_PAGE_FLUSH_INTERVAL,
            0)
        .addGlobalConfigurationParameter(
            GlobalConfiguration.STORAGE_BACKUP_MINIMUM_TIMEOUT_INTERVAL,
            0)
        .build();
  }

  private static void restore(YouTrackDBImpl manager, String target, Path backup) {
    manager.internal.restore(target, backup.toString(), null, config());
  }

  private static DatabaseSessionEmbedded open(YouTrackDBImpl manager, String name) {
    var db = (DatabaseSessionEmbedded) manager.open(name, "admin", "admin");
    try {
      var storage = db.getStorage();
      assertTrue(storage instanceof DiskStorage);
      assertEquals(StorageFormat.LAYOUT_31, storage.getStorageFormat());
      assertTrue(storage.getWriteCache().usesLogicalPageFiles());
      return db;
    } catch (AssertionError e) {
      db.close();
      throw e;
    }
  }

  private static Map<PageFileIdentity, byte[]> fullBackup(AbstractStorage storage, Path backup)
      throws IOException {
    var unit = storage.fullBackup(backup);
    assertNotNull(unit);
    return archivePages(backup.resolve(unit));
  }

  private static Map<PageFileIdentity, byte[]> incrementalBackup(AbstractStorage storage,
      Path backup) throws IOException {
    var unit = storage.backup(backup);
    assertNotNull(unit);
    return archivePages(backup.resolve(unit));
  }

  private static Map<PageFileIdentity, byte[]> archivePages(Path unit) throws IOException {
    var pages = new HashMap<PageFileIdentity, byte[]>();
    try (var zip = new ZipInputStream(Files.newInputStream(unit))) {
      for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
        var identity = PageFileNames.parseLayout28(entry.getName());
        if (identity.isPresent()) {
          var data = zip.readAllBytes();
          assertTrue(entry.getName(), data.length >= FILE_ID_BYTES);
          assertNull("Duplicate file entry " + entry.getName(), pages.put(identity.get(), data));
        }
      }
    }
    assertFalse("Expected page files in " + unit, pages.isEmpty());
    return pages;
  }

  private static byte[] entry(Map<PageFileIdentity, byte[]> archive, PageFileIdentity identity) {
    var data = archive.get(identity);
    assertNotNull("Missing backup entry " + PageFileNames.layout28(identity), data);
    return data;
  }

  private PageFileIdentity backupEmptyTree(DatabaseSessionEmbedded source, Path backup)
      throws Exception {
    int collection = createCollection(source, ITEM);
    var tree = new PageFileIdentity(LINK_BAG_TREE, component(source, collection));
    var storage = source.getStorage();
    storage.synch();
    assertAbsent(path(SOURCE, tree));
    assertEquals(FILE_ID_BYTES, entry(fullBackup(storage, backup), tree).length);
    assertAbsent(path(SOURCE, tree));
    return tree;
  }

  private static PageFileIdentity emptyDataFile(DatabaseSessionEmbedded source) throws Exception {
    int collection = createCollection(source, ITEM);
    source.getStorage().synch();
    return new PageFileIdentity(RECORD_DATA, component(source, collection));
  }

  private Path path(String database, PageFileIdentity identity) {
    return folder.getRoot().toPath().resolve(database)
        .resolve(PageFileNames.layout28DiskName(identity));
  }

  private static void assertAbsent(Path path) {
    assertTrue("Expected definite absence: " + path, Files.notExists(path, NOFOLLOW_LINKS));
  }

  private static void assertZeroByteFile(Path path) throws IOException {
    assertTrue(path.toString(), Files.isRegularFile(path, NOFOLLOW_LINKS));
    assertEquals(path.toString(), 0, Files.size(path));
  }

  private static int createCollection(DatabaseSessionEmbedded db, String name) {
    return db.getMetadata().getSchema().createClass(name, 1).getCollectionIds()[0];
  }

  private static int component(DatabaseSessionEmbedded db, int collection) throws Exception {
    var storage = db.getStorage();
    return storage.getAtomicOperationsManager().calculateInsideAtomicOperation(
        op -> storage.captureCollectionOwner(collection, op).componentId());
  }

  private static RID insert(DatabaseSessionEmbedded db, String className, String value) {
    return db.computeInTx(tx -> {
      var record = tx.newEntity(className);
      record.setProperty("value", value);
      return record.getIdentity();
    });
  }

  private static void assertValue(DatabaseSessionEmbedded db, RID rid, String expected) {
    db.executeInTx(tx -> assertEquals(expected, tx.loadEntity(rid).getProperty("value")));
  }

  private static void addTreeLink(DatabaseSessionEmbedded db, RID owner, RID target) {
    db.getConfiguration().setValue(GlobalConfiguration.LINK_COLLECTION_EMBEDDED_TO_BTREE_THRESHOLD,
        -1);
    db.getConfiguration().setValue(GlobalConfiguration.LINK_COLLECTION_BTREE_TO_EMBEDDED_THRESHOLD,
        -1);
    db.executeInTx(tx -> {
      var bag = new LinkBag(db);
      assertFalse(bag.isEmbedded());
      bag.add(target);
      tx.loadEntity(owner).setProperty("bag", bag, PropertyType.LINKBAG);
    });
  }

  private static void assertTreeLink(DatabaseSessionEmbedded db, RID owner, RID target) {
    db.executeInTx(tx -> {
      LinkBag bag = tx.loadEntity(owner).getProperty("bag");
      assertFalse(bag.isEmbedded());
      var links = bag.iterator();
      assertTrue(links.hasNext());
      assertEquals(target, links.next().primaryRid());
      assertFalse(links.hasNext());
    });
  }

  private static ByteBuffer nativeBuffer(byte[] bytes) {
    return ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder());
  }

  private static byte[] blankPage(int size) {
    var blank = new byte[size];
    DurablePage.setLogSequenceNumberForPage(nativeBuffer(blank), new LogSequenceNumber(-1, -1));
    return blank;
  }

  private static byte[] pageBytes(CacheEntry entry, int size) {
    var bytes = new byte[size];
    long stamp = entry.acquireSharedLock();
    try {
      DurablePage.getPageData(entry.getCachePointer().getBuffer(), bytes, 0, size);
      return bytes;
    } finally {
      entry.releaseSharedLock(stamp);
    }
  }

  private static void assertNoStoredPage(AbstractStorage storage, long file, int page)
      throws IOException {
    var stored = storage.getWriteCache().loadIfPresent(file, page, true);
    try {
      assertNull("Unexpected stored page " + page, stored);
    } finally {
      if (stored != null) {
        stored.decrementReadersReferrer();
      }
    }
  }

  private static void assertSilentMiss(AbstractStorage storage, long file, int page) {
    var readCache = storage.getReadCache();
    var loaded = readCache.silentLoadForRead(file, page, storage.getWriteCache(), true);
    try {
      assertNull("Expected silent miss for page " + page, loaded);
    } finally {
      if (loaded != null) {
        readCache.releaseFromRead(loaded);
      }
    }
  }
}
