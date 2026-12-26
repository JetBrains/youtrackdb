package com.jetbrains.youtrackdb.internal.core.storage.impl.local;

import static com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileRole.DIRTY_PAGE_BIT_SET;
import static com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileRole.FREE_SPACE_MAP;
import static com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileRole.HISTOGRAM;
import static com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileRole.INDEX_DATA;
import static com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileRole.INDEX_NULL_BUCKET;
import static com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileRole.LINK_BAG_TREE;
import static com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileRole.NULL_KEY_DATA;
import static com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileRole.NULL_KEY_NULL_BUCKET;
import static com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileRole.POSITION_MAP;
import static com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileRole.RECORD_DATA;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeNoException;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.core.config.ContextConfiguration;
import com.jetbrains.youtrackdb.internal.core.config.YouTrackDBConfig;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag;
import com.jetbrains.youtrackdb.internal.core.index.Index;
import com.jetbrains.youtrackdb.internal.core.index.engine.v1.BTreeIndexEngine;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass.INDEX_TYPE;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.doublewritelog.DoubleWriteLogGL;
import com.jetbrains.youtrackdb.internal.core.storage.disk.DiskStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileIdentity;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileKind;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileNames;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileRole;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.WalTestUtils;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.AbstractPageWALRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.AtomicUnitEndRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.AtomicUnitStartRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.FileCreatedWALRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.LogSequenceNumber;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.PageOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.WriteAheadLog;
import com.jetbrains.youtrackdb.internal.core.storage.ridbag.ridbagbtree.EdgeKey;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Exercises configured file ownership and first writes on a cold layout 31 storage. */
public class ConfiguredFileLifecycleTest {

  private static final String SOURCE = "source";
  private static final String RECOVERED = "recovered";
  private static final String ITEM = "Item";
  private static final String INDEX = "Item.value";
  private static final String MULTI_INDEX = "Item.multi";

  @Rule
  public final TemporaryFolder folder = TemporaryFolder.builder().assureDeletion().build();

  @Test
  public void configuredEmptyCollectionDropsBeforeFirstWrite() throws Exception {
    int component;
    try (var manager = manager(); var db = create(manager)) {
      db.getMetadata().getSchema().createClass("Other", 1);
      component =
          component(db, db.getMetadata().getSchema().createClass(ITEM, 1).getCollectionIds()[0]);
      db.getStorage().synch();
      assertCollectionAbsent(SOURCE, component);
      var roles = List.of(RECORD_DATA, POSITION_MAP, LINK_BAG_TREE, FREE_SPACE_MAP,
          DIRTY_PAGE_BIT_SET);
      assertRegistrations(db, component, roles, true);
      db.getMetadata().getSchema().dropClass(ITEM);
      db.getStorage().synch();
      assertCollectionAbsent(SOURCE, component);
      assertRegistrations(db, component, roles, false);
    }
    assertCollectionAbsent(SOURCE, component);
    try (var manager = manager(); var db = open(manager, SOURCE)) {
      assertNull(db.getMetadata().getSchema().getClass(ITEM));
      assertCollectionAbsent(SOURCE, component);
      assertValue(db, insert(db, "Other", "retained"), "retained");
    }
  }

  @Test
  public void configuredEmptyLazyIndexSurvivesCheckpointAndCleanReopenThenAcceptsFirstPut()
      throws Exception {
    int single;
    int multi;
    try (var manager = manager(); var db = create(manager)) {
      single = createIndex(db, INDEX_TYPE.UNIQUE);
      var cls = db.getMetadata().getSchema().getClass(ITEM);
      cls.createProperty("multi", PropertyType.STRING);
      cls.createIndex(MULTI_INDEX, INDEX_TYPE.NOTUNIQUE, "multi");
      multi = indexComponent(db, MULTI_INDEX);
      db.getStorage().synch();
      assertIndexTreesAbsent(single, false);
      assertIndexTreesAbsent(multi, true);
    }
    assertIndexTreesAbsent(single, false);
    assertIndexTreesAbsent(multi, true);
    RID rid;
    try (var manager = manager(); var db = open(manager, SOURCE)) {
      db.executeInTx(tx -> {
        assertEquals(0, index(db, INDEX).size(db));
        assertEquals(0, index(db, MULTI_INDEX).size(db));
      });
      assertIndexTreesAbsent(single, false);
      assertIndexTreesAbsent(multi, true);
      rid = db.computeInTx(tx -> {
        var entity = tx.newEntity(ITEM);
        entity.setProperty("value", "first");
        entity.setProperty("multi", "second");
        return entity.getIdentity();
      });
      db.getStorage().synch();
      assertTrue(Files.isRegularFile(path(SOURCE, INDEX_DATA, single)));
      assertTrue(Files.isRegularFile(path(SOURCE, INDEX_DATA, multi)));
    }
    try (var manager = manager(); var db = open(manager, SOURCE)) {
      assertIndexEntry(db, INDEX, "first", rid);
      assertIndexEntry(db, MULTI_INDEX, "second", rid);
      db.executeInTx(tx -> {
        var entity = tx.loadEntity(rid);
        assertEquals("first", entity.getProperty("value"));
        assertEquals("second", entity.getProperty("multi"));
      });
    }
  }

  @Test
  public void configuredEmptyLazyIndexDropsBeforeFirstPut() throws Exception {
    int component;
    try (var manager = manager(); var db = create(manager)) {
      component = createIndex(db, INDEX_TYPE.NOTUNIQUE);
      db.getStorage().synch();
      assertIndexTreesAbsent(component, true);
      var roles = List.of(INDEX_DATA, INDEX_NULL_BUCKET, NULL_KEY_DATA, NULL_KEY_NULL_BUCKET,
          HISTOGRAM);
      assertRegistrations(db, component, roles, true);
      db.execute("drop index " + INDEX).close();
      db.getStorage().synch();
      assertIndexTreesAbsent(component, true);
      assertRegistrations(db, component, roles, false);
    }
    assertIndexTreesAbsent(component, true);
    try (var manager = manager(); var db = open(manager, SOURCE)) {
      assertNull(index(db, INDEX));
      assertIndexTreesAbsent(component, true);
      assertValue(db, insert(db, ITEM, "unindexed"), "unindexed");
      assertIndexTreesAbsent(component, true);
    }
  }

  @Test
  public void
      configuredEmptyCollectionReopensAfterCrashWithoutCreatingWalUnitThenAcceptsFirstWrite()
          throws Exception {
    int component;
    RID baseline;
    try (var manager = manager(); var db = create(manager)) {
      db.getMetadata().getSchema().createClass("Baseline", 1);
      baseline = insert(db, "Baseline", "before");
      var storage = db.getStorage();
      var wal = storage.getWALInstance();
      component =
          component(db, db.getMetadata().getSchema().createClass(ITEM, 1).getCollectionIds()[0]);
      var creationEnd = wal.end();
      storage.synch();
      assertTrue("The entire creating unit must precede the retained WAL",
          wal.begin().getSegment() > creationEnd.getSegment());
      assertCollectionAbsent(SOURCE, component);

      // Leave a later update in the retained WAL and copy the live, dirty image.
      var cache = storage.getWriteCache();
      cache.pauseBackgroundFlush();
      try {
        db.executeInTx(tx -> tx.loadEntity(baseline).setProperty("value", "after"));
        wal.flush();
        copyCrashImage((DiskStorage) storage);
      } finally {
        cache.resumeBackgroundFlush();
      }
    }
    assertCollectionAbsent(RECOVERED, component);
    RID first;
    try (var manager = manager(); var db = open(manager, RECOVERED)) {
      assertTrue(db.getStorage().wereDataRestoredAfterOpen());
      assertValue(db, baseline, "after");
      assertNotNull(db.getMetadata().getSchema().getClass(ITEM));
      db.executeInTx(tx -> assertEquals(0, db.countClass(ITEM)));
      assertCollectionAbsent(RECOVERED, component);
      first = insert(db, ITEM, "first after recovery");
      db.getStorage().synch();
      assertTrue(Files.isRegularFile(path(RECOVERED, RECORD_DATA, component)));
    }
    try (var manager = manager(); var db = open(manager, RECOVERED)) {
      assertValue(db, first, "first after recovery");
    }
  }

  @Test
  public void configuredEmptyLazyIndexesReopenAfterCrashWithoutCreatingWalUnitThenAcceptFirstPut()
      throws Exception {
    int single;
    int multi;
    RID baseline;
    try (var manager = manager(); var db = create(manager)) {
      db.getMetadata().getSchema().createClass("Baseline", 1);
      baseline = insert(db, "Baseline", "before");
      var storage = db.getStorage();
      var wal = storage.getWALInstance();
      single = createIndex(db, INDEX_TYPE.UNIQUE);
      var cls = db.getMetadata().getSchema().getClass(ITEM);
      cls.createProperty("multi", PropertyType.STRING);
      cls.createIndex(MULTI_INDEX, INDEX_TYPE.NOTUNIQUE, "multi");
      multi = indexComponent(db, MULTI_INDEX);
      var creationEnd = wal.end();
      storage.synch();
      assertTrue("Both creating units must precede the retained WAL",
          wal.begin().getSegment() > creationEnd.getSegment());
      assertIndexTreesAbsent(SOURCE, single, false);
      assertIndexTreesAbsent(SOURCE, multi, true);

      // Copy the dirty image with an unrelated update that only recovery can apply.
      var cache = storage.getWriteCache();
      cache.pauseBackgroundFlush();
      try {
        db.executeInTx(tx -> tx.loadEntity(baseline).setProperty("value", "after"));
        wal.flush();
        copyCrashImage((DiskStorage) storage);
      } finally {
        cache.resumeBackgroundFlush();
      }
    }
    assertIndexTreesAbsent(RECOVERED, single, false);
    assertIndexTreesAbsent(RECOVERED, multi, true);
    RID rid;
    try (var manager = manager(); var db = open(manager, RECOVERED)) {
      assertTrue(db.getStorage().wereDataRestoredAfterOpen());
      assertValue(db, baseline, "after");
      db.executeInTx(tx -> {
        assertEquals(0, index(db, INDEX).size(db));
        assertEquals(0, index(db, MULTI_INDEX).size(db));
      });
      assertIndexTreesAbsent(RECOVERED, single, false);
      assertIndexTreesAbsent(RECOVERED, multi, true);
      rid = db.computeInTx(tx -> {
        var entity = tx.newEntity(ITEM);
        entity.setProperty("value", "first");
        entity.setProperty("multi", "second");
        return entity.getIdentity();
      });
      db.getStorage().synch();
      assertTrue(Files.isRegularFile(path(RECOVERED, INDEX_DATA, single)));
      assertTrue(Files.isRegularFile(path(RECOVERED, INDEX_DATA, multi)));
    }
    try (var manager = manager(); var db = open(manager, RECOVERED)) {
      assertIndexEntry(db, INDEX, "first", rid);
      assertIndexEntry(db, MULTI_INDEX, "second", rid);
    }
  }

  @Test
  public void retainedPagelessCreatingUnitsRecoverOwnersWithoutCreatingFiles() throws Exception {
    PagelessOwners owners;
    try (var manager = manager(); var db = create(manager)) {
      var storage = (DiskStorage) db.getStorage();
      storage.synch();
      var capture = new PagelessOwners[1];
      WalTestUtils.withWalProtection(db, () -> {
        capture[0] = PagelessOwners.create(db);
        // The pause barrier in withWalProtection drains page writes before we copy the log.
        var dwlSegments = doubleWriteLogSegments(directory(SOURCE));
        assertFalse("Expected a live double-write log", dwlSegments.isEmpty());
        copyCrashImage(storage, true);
        assertEquals("Retain all double-write log segments in the crash image", dwlSegments,
            doubleWriteLogSegments(directory(RECOVERED)));
        for (var segment : dwlSegments) {
          assertEquals("Retain the complete double-write log segment " + segment, -1,
              Files.mismatch(directory(SOURCE).resolve(segment), directory(RECOVERED)
                  .resolve(segment)));
        }
        for (var segment : capture[0].walSegments()) {
          assertEquals("Retain the complete creating WAL segment " + segment, -1,
              Files.mismatch(directory(SOURCE).resolve(segment), directory(RECOVERED)
                  .resolve(segment)));
        }
      });
      owners = capture[0];
    }
    owners.assertPathsAbsent(directory(RECOVERED));
    var beforeOpen = owners.observeReplayBoundary(RECOVERED);
    try (var manager = manager(); var db = open(manager, RECOVERED)) {
      assertTrue("Recovery must reach the pre-owner boundary", beforeOpen.get());
      assertTrue(db.getStorage().wereDataRestoredAfterOpen());
      owners.assertOpenAndFirstWrite(db);
    } finally {
      AbstractStorage.BEFORE_COMPONENT_ID_SEEDING.remove();
    }
  }

  /** Shared writer and open assertions for the crash image and the incremental backup. */
  record PagelessOwners(int collection, int indexId, Set<String> walSegments) {

    static PagelessOwners create(DatabaseSessionEmbedded db) throws Exception {
      var storage = db.getStorage();
      var wal = storage.getWALInstance();
      assertTrue(storage.getWriteCache().usesLogicalPageFiles());
      var beforeCollection = wal.end();
      var cls = db.getMetadata().getSchema().createClass(ITEM, 1);
      var afterCollection = wal.end();
      int collection = component(db, cls.getCollectionIds()[0]);
      cls.createProperty("value", PropertyType.STRING);
      var beforeIndex = wal.end();
      cls.createIndex(INDEX, INDEX_TYPE.NOTUNIQUE, "value");
      var afterIndex = wal.end();
      int indexId = indexComponent(db, INDEX);
      wal.flush();
      Set<String> segments = new HashSet<>();
      var owners = new PagelessOwners(collection, indexId, segments);
      owners.assertCreatingUnits(storage, beforeCollection, afterCollection, "collection");
      owners.assertCreatingUnits(storage, beforeIndex, afterIndex, "index");
      return owners;
    }

    private void assertCreatingUnits(AbstractStorage storage, LogSequenceNumber before,
        LogSequenceNumber after, String owner) throws IOException {
      var wal = storage.getWALInstance();
      assertTrue(wal.begin().compareTo(before) <= 0);
      assertTrue(wal.getFlushedLsn().compareTo(after) >= 0);
      var records = wal.next(before, 10_000).stream()
          .filter(record -> record.getLsn().compareTo(after) <= 0).toList();
      assertFalse("Missing WAL for " + owner, records.isEmpty());
      assertEquals("Missing end of WAL interval for " + owner, after, records.getLast().getLsn());
      // The DDL runs alone in this range. Its committed configuration updates carry ownership.
      var configurationUnits = new HashSet<Long>();
      var ids = files().stream().map(PageFileIdentity::internalId).toList();
      var walName = storage.getContextConfiguration().getValueAsString(
          ContextConfiguration.WAL_BASE_NAME, ContextConfiguration.WAL_DEFAULT_NAME);
      for (var record : records) {
        walSegments.add(walName + "." + record.getLsn().getSegment()
            + WriteAheadLog.WAL_SEGMENT_EXTENSION);
        assertFalse("Unexpected creation record for " + owner,
            record instanceof FileCreatedWALRecord);
        if (record instanceof AbstractPageWALRecord page) {
          int fileId = storage.getWriteCache().internalFileId(page.getFileId());
          assertFalse("Unexpected page evidence for " + fileId, ids.contains(fileId));
          if (page instanceof PageOperation && PageFileIdentity.decode(fileId).role()
              .kind() == PageFileKind.CONFIGURATION) {
            configurationUnits.add(page.getOperationUnitId());
          }
        }
      }
      assertFalse("Missing creating configuration mutations for " + owner,
          configurationUnits.isEmpty());
      for (long id : configurationUnits) {
        assertTrue("Missing creating unit start for " + owner, records.stream().anyMatch(
            r -> r instanceof AtomicUnitStartRecord start && start.getOperationUnitId() == id));
        assertTrue("Missing creating unit commit for " + owner, records.stream().anyMatch(
            r -> r instanceof AtomicUnitEndRecord end && end.getOperationUnitId() == id
                && !end.isRollback()));
      }
    }

    List<PageFileIdentity> files() {
      return List.of(new PageFileIdentity(RECORD_DATA, collection),
          new PageFileIdentity(POSITION_MAP, collection),
          new PageFileIdentity(LINK_BAG_TREE, collection),
          new PageFileIdentity(FREE_SPACE_MAP, collection),
          new PageFileIdentity(DIRTY_PAGE_BIT_SET, collection),
          new PageFileIdentity(INDEX_DATA, indexId),
          new PageFileIdentity(INDEX_NULL_BUCKET, indexId),
          new PageFileIdentity(NULL_KEY_DATA, indexId),
          new PageFileIdentity(NULL_KEY_NULL_BUCKET, indexId),
          new PageFileIdentity(HISTOGRAM, indexId));
    }

    private static boolean rebuildOnOpen(PageFileRole role) {
      return role == FREE_SPACE_MAP || role == DIRTY_PAGE_BIT_SET || role == HISTOGRAM;
    }

    void assertPathsAbsent(Path directory) {
      for (var file : files()) {
        assertAbsent(directory.resolve(PageFileNames.layout28DiskName(file)));
      }
    }

    AtomicBoolean observeReplayBoundary(String target) {
      var reached = new AtomicBoolean();
      AbstractStorage.BEFORE_COMPONENT_ID_SEEDING.set(storage -> {
        if (storage.getName().equals(target)) {
          assertPathsAbsent(((DiskStorage) storage).getStoragePath());
          assertFiles(storage, false);
          reached.set(true);
        }
      });
      return reached;
    }

    private void assertFiles(AbstractStorage storage, boolean opened) {
      var cache = storage.getWriteCache();
      for (var file : files()) {
        var name = PageFileNames.layout28(file);
        if (!opened && rebuildOnOpen(file.role())) {
          assertNull(name, cache.registeredFileId(name));
        } else {
          long id = cache.externalFileId(file.internalId());
          assertEquals(name, Long.valueOf(id), cache.files().get(name));
          assertEquals(name, 0, cache.getFilledUpTo(id));
        }
      }
    }

    void assertEmptyDiskFiles(AbstractStorage storage, String phase) {
      var cache = storage.getWriteCache();
      var registered = cache.files();
      var directory = ((DiskStorage) storage).getStoragePath();
      for (var file : files()) {
        var name = PageFileNames.layout28(file);
        var label = phase + " " + file.role() + " (" + name + ")";
        var diskPath = directory.resolve(PageFileNames.layout28DiskName(file));
        assertTrue(label + ": expected a backing file",
            Files.isRegularFile(diskPath, LinkOption.NOFOLLOW_LINKS));
        long id = cache.externalFileId(file.internalId());
        assertEquals(label + ": expected the configured file ID",
            Long.valueOf(id), registered.get(name));
        assertEquals(label + ": expected zero pages", 0, cache.getFilledUpTo(id));
      }
    }

    void assertOpenAndFirstWrite(DatabaseSessionEmbedded db) throws Exception {
      assertEquals(collection,
          component(db, db.getMetadata().getSchema().getClass(ITEM).getCollectionIds()[0]));
      assertEquals(indexId, indexComponent(db, INDEX));
      assertFiles(db.getStorage(), true);
      db.executeInTx(tx -> {
        assertEquals(0, db.countClass(ITEM));
        assertEquals(0, index(db, INDEX).size(db));
      });
      var engine = (BTreeIndexEngine) db.getStorage().getIndexEngine(index(db, INDEX).getIndexId());
      assertEquals(0, engine.getHistogramManager().getStatistics().totalCount());
      var rid = insert(db, ITEM, "first");
      assertValue(db, rid, "first");
      assertIndexEntry(db, INDEX, "first", rid);
    }
  }

  @Test
  public void linkBagTreeOfConfiguredCollectionStaysEmptyUntilFirstTreeBackedLink()
      throws Exception {
    int collection;
    int component;
    RID owner;
    RID target;
    try (var manager = manager(); var db = create(manager)) {
      collection = db.getMetadata().getSchema().createClass(ITEM, 1).getCollectionIds()[0];
      component = component(db, collection);
      owner = insert(db, ITEM, "no links yet");
      target = insert(db, ITEM, "target");
      db.getStorage().synch();
    }
    var treePath = path(SOURCE, LINK_BAG_TREE, component);
    assertAbsent(treePath);
    try (var manager = manager(); var db = open(manager, SOURCE)) {
      var storage = db.getStorage();
      storage.getAtomicOperationsManager().executeInsideAtomicOperation(op -> {
        var tree = storage.captureCollectionOwner(collection, op).tree();
        assertNotNull(tree);
        assertEquals(tree.getFileId(), storage.getWriteCache()
            .fileIdByName(logicalName(LINK_BAG_TREE, component)));
        assertEquals(0, storage.getWriteCache().getFilledUpTo(tree.getFileId()));
        try (var entries = tree.iterateEntriesMajor(new EdgeKey(0, 0, 0, 0), true, true, op)) {
          assertFalse(entries.iterator().hasNext());
        }
      });
      assertAbsent(treePath);
      assertValue(db, owner, "no links yet");
      db.getConfiguration().setValue(
          GlobalConfiguration.LINK_COLLECTION_EMBEDDED_TO_BTREE_THRESHOLD,
          -1);
      db.getConfiguration().setValue(
          GlobalConfiguration.LINK_COLLECTION_BTREE_TO_EMBEDDED_THRESHOLD,
          -1);
      db.executeInTx(tx -> {
        var bag = new LinkBag(db);
        assertFalse(bag.isEmbedded());
        bag.add(target);
        tx.loadEntity(owner).setProperty("bag", bag, PropertyType.LINKBAG);
      });
      storage.synch();
      assertTrue(Files.isRegularFile(treePath));
    }
    try (var manager = manager(); var db = open(manager, SOURCE)) {
      db.executeInTx(tx -> {
        LinkBag bag = tx.loadEntity(owner).getProperty("bag");
        assertFalse(bag.isEmbedded());
        var links = bag.iterator();
        assertTrue(links.hasNext());
        assertEquals(target, links.next().primaryRid());
        assertFalse(links.hasNext());
      });
    }
  }

  @Test
  public void missingHistogramRebuildsFromIndexCounts() throws Exception {
    int component;
    RID first;
    try (var manager = manager(); var db = create(manager)) {
      component = createIndex(db, INDEX_TYPE.NOTUNIQUE);
      first = insert(db, ITEM, "first");
      insert(db, ITEM, "second");
      db.getStorage().synch();
    }
    var histogram = path(SOURCE, HISTOGRAM, component);
    Files.delete(histogram);
    assertAbsent(histogram);
    try (var manager = manager(); var db = open(manager, SOURCE)) {
      var storage = db.getStorage();
      var engine = (BTreeIndexEngine) storage.getIndexEngine(index(db, INDEX).getIndexId());
      assertEquals(2, engine.getHistogramManager().getStatistics().totalCount());
      assertHasPages(storage, HISTOGRAM, component);
      assertIndexEntry(db, INDEX, "first", first);
      storage.synch();
      assertTrue(Files.size(histogram) > 0);
    }
  }

  @Test
  public void missingFreeSpaceMapRebuildsForFilledCollection() throws Exception {
    int component;
    RID first;
    try (var manager = manager(); var db = create(manager)) {
      component =
          component(db, db.getMetadata().getSchema().createClass(ITEM, 1).getCollectionIds()[0]);
      first = insert(db, ITEM, "first");
      db.getStorage().synch();
    }
    var map = path(SOURCE, FREE_SPACE_MAP, component);
    Files.delete(map);
    assertAbsent(map);
    RID second;
    try (var manager = manager(); var db = open(manager, SOURCE)) {
      assertHasPages(db.getStorage(), FREE_SPACE_MAP, component);
      assertValue(db, first, "first");
      second = insert(db, ITEM, "second");
      db.getStorage().synch();
      assertTrue(Files.size(map) > 0);
    }
    try (var manager = manager(); var db = open(manager, SOURCE)) {
      assertValue(db, first, "first");
      assertValue(db, second, "second");
    }
  }

  @Test
  public void singleValueIndexReopensWithoutUnownedNullTree() throws Exception {
    int component;
    try (var manager = manager(); var db = create(manager)) {
      component = createIndex(db, INDEX_TYPE.UNIQUE);
      db.getStorage().synch();
    }
    try (var manager = manager(); var db = open(manager, SOURCE)) {
      var cache = db.getStorage().getWriteCache();
      assertTrue(cache.exists(logicalName(INDEX_DATA, component)));
      for (var role : List.of(NULL_KEY_DATA, NULL_KEY_NULL_BUCKET)) {
        assertNull(cache.registeredFileId(logicalName(role, component)));
        assertAbsent(path(SOURCE, role, component));
      }
      db.executeInTx(tx -> assertEquals(0, index(db, INDEX).size(db)));
    }
  }

  @Test
  public void configuredEmptyAdmissionRejectsIndeterminatePhysicalAbsence() throws Exception {
    int component;
    try (var manager = manager(); var db = create(manager)) {
      component =
          component(db, db.getMetadata().getSchema().createClass(ITEM, 1).getCollectionIds()[0]);
      db.getStorage().synch();
    }
    var data = path(SOURCE, RECORD_DATA, component);
    var missing = Path.of("missing-target");
    assertAbsent(data);
    assertAbsent(data.resolveSibling(missing));
    try {
      Files.createSymbolicLink(data, missing);
    } catch (UnsupportedOperationException | IOException unsupported) {
      assumeNoException("This test needs symbolic link support", unsupported);
    }
    try (var manager = manager()) {
      var failure = assertThrows(RuntimeException.class, () -> {
        try (var ignored = open(manager, SOURCE)) {
          // An obstructed path must not be admitted as an empty collection.
        }
      });
      Throwable cause = failure;
      while (cause != null && !(cause instanceof FileAlreadyExistsException)) {
        cause = cause.getCause();
      }
      assertNotNull(failure.toString(), cause);
      assertEquals(data.toString(), ((FileAlreadyExistsException) cause).getFile());
      assertEquals(missing, Files.readSymbolicLink(data));
    } finally {
      Files.delete(data);
    }
    try (var manager = manager(); var db = open(manager, SOURCE)) {
      assertNotNull(db.getMetadata().getSchema().getClass(ITEM));
      db.executeInTx(tx -> assertEquals(0, db.countClass(ITEM)));
    }
  }

  private YouTrackDBImpl manager() {
    return (YouTrackDBImpl) YourTracks.instance(folder.getRoot().toPath());
  }

  private DatabaseSessionEmbedded create(YouTrackDBImpl manager) throws Exception {
    var config = YouTrackDBConfig.builder()
        .addGlobalConfigurationParameter(GlobalConfiguration.WAL_FUZZY_CHECKPOINT_INTERVAL, 3600)
        .addGlobalConfigurationParameter(GlobalConfiguration.DISK_WRITE_CACHE_PAGE_FLUSH_INTERVAL,
            0)
        .build();
    try (var birth =
        StorageBirthTestSupport.selectBirthFormat(manager, SOURCE, StorageFormat.LAYOUT_31)) {
      manager.create(SOURCE, DatabaseType.DISK, config, "admin", "admin", "admin");
    }
    return open(manager, SOURCE);
  }

  private DatabaseSessionEmbedded open(YouTrackDBImpl manager, String name) {
    var db = (DatabaseSessionEmbedded) manager.open(name, "admin", "admin");
    assertTrue(db.getStorage() instanceof DiskStorage);
    assertEquals(StorageFormat.LAYOUT_31, db.getStorage().getStorageFormat());
    assertTrue(db.getStorage().getWriteCache().usesLogicalPageFiles());
    assertAbsent(directory(name).resolve("name_id_map_v3.cm"));
    return db;
  }

  private static List<Path> doubleWriteLogSegments(Path directory) throws IOException {
    try (var paths = Files.list(directory)) {
      return paths.filter(Files::isRegularFile).map(Path::getFileName)
          .filter(ConfiguredFileLifecycleTest::isDoubleWriteLogSegment).sorted().toList();
    }
  }

  private static boolean isDoubleWriteLogSegment(Path name) {
    return name.toString().endsWith(DoubleWriteLogGL.EXTENSION);
  }

  private void copyCrashImage(DiskStorage storage) throws IOException {
    copyCrashImage(storage, false);
  }

  // Copy before closing the source so the target keeps the dirty marker and the cut WAL.
  private void copyCrashImage(DiskStorage storage, boolean includeDoubleWriteLog)
      throws IOException {
    var copy = Files.createDirectory(directory(RECOVERED));
    try (var paths = Files.list(directory(SOURCE))) {
      for (var path : paths.filter(Files::isRegularFile).toList()) {
        var name = path.getFileName().toString();
        if (name.equals("dirty.fl")) {
          // Read through the storage because Windows locks this file against a second reader.
          Files.write(copy.resolve(name), storage.readStartupMetadataForTesting());
        } else if (includeDoubleWriteLog || !isDoubleWriteLogSegment(path.getFileName())) {
          Files.copy(path, copy.resolve(name));
        }
      }
    }
  }

  private Path directory(String name) {
    return folder.getRoot().toPath().resolve(name);
  }

  private Path path(String name, PageFileRole role, int component) {
    return directory(name)
        .resolve(PageFileNames.layout28DiskName(new PageFileIdentity(role, component)));
  }

  private static String logicalName(PageFileRole role, int component) {
    return PageFileNames.layout28(new PageFileIdentity(role, component));
  }

  private static void assertAbsent(Path path) {
    assertTrue("Expected definite absence: " + path,
        Files.notExists(path, LinkOption.NOFOLLOW_LINKS));
  }

  private void assertCollectionAbsent(String name, int component) {
    for (var role : List.of(RECORD_DATA, POSITION_MAP, LINK_BAG_TREE)) {
      assertAbsent(path(name, role, component));
    }
  }

  private void assertIndexTreesAbsent(int component, boolean multi) {
    assertIndexTreesAbsent(SOURCE, component, multi);
  }

  private void assertIndexTreesAbsent(String name, int component, boolean multi) {
    assertAbsent(path(name, INDEX_DATA, component));
    assertAbsent(path(name, INDEX_NULL_BUCKET, component));
    if (multi) {
      assertAbsent(path(name, NULL_KEY_DATA, component));
      assertAbsent(path(name, NULL_KEY_NULL_BUCKET, component));
    }
  }

  private static void assertRegistrations(DatabaseSessionEmbedded db, int component,
      List<PageFileRole> roles, boolean live) {
    var cache = db.getStorage().getWriteCache();
    for (var role : roles) {
      var identity = new PageFileIdentity(role, component);
      var name = PageFileNames.layout28(identity);
      // The live inventory excludes deletion evidence that can remain for id seeding.
      assertEquals(name, live ? Long.valueOf(cache.externalFileId(identity.internalId())) : null,
          cache.files().get(name));
    }
  }

  private static void assertHasPages(AbstractStorage storage, PageFileRole role, int component) {
    var cache = storage.getWriteCache();
    var name = logicalName(role, component);
    assertTrue(name, cache.exists(name));
    assertTrue(name, cache.getFilledUpTo(cache.fileIdByName(name)) > 0);
  }

  private static int component(DatabaseSessionEmbedded db, int collection) throws Exception {
    var storage = db.getStorage();
    return storage.getAtomicOperationsManager().calculateInsideAtomicOperation(
        op -> storage.captureCollectionOwner(collection, op).componentId());
  }

  private static int createIndex(DatabaseSessionEmbedded db, INDEX_TYPE type) throws Exception {
    var cls = db.getMetadata().getSchema().createClass(ITEM, 1);
    cls.createProperty("value", PropertyType.STRING);
    cls.createIndex(INDEX, type, "value");
    return indexComponent(db, INDEX);
  }

  private static int indexComponent(DatabaseSessionEmbedded db, String name) throws Exception {
    var index = index(db, name);
    assertEquals(BTreeIndexEngine.LAZY_PAGES_VERSION, index.getVersion());
    return ((BTreeIndexEngine) db.getStorage().getIndexEngine(index.getIndexId())).getFileBaseId();
  }

  private static Index index(DatabaseSessionEmbedded db, String name) {
    return db.getSharedContext().getIndexManager().getIndex(name);
  }

  private static void assertIndexEntry(DatabaseSessionEmbedded db, String name, String key,
      RID rid) {
    db.executeInTx(tx -> {
      try (var entries = index(db, name).getRids(db, key)) {
        assertEquals(List.of(rid), entries.toList());
      }
    });
  }

  private static RID insert(DatabaseSessionEmbedded db, String className, String value) {
    return db.computeInTx(tx -> {
      var entity = tx.newEntity(className);
      entity.setProperty("value", value);
      return entity.getIdentity();
    });
  }

  private static void assertValue(DatabaseSessionEmbedded db, RID rid, String expected) {
    db.executeInTx(tx -> assertEquals(expected, tx.loadEntity(rid).getProperty("value")));
  }
}
