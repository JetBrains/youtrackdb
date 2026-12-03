package com.jetbrains.youtrackdb.internal.core.storage.impl.local;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.core.config.YouTrackDBConfig;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.index.Indexes;
import com.jetbrains.youtrackdb.internal.core.index.engine.v1.BTreeIndexEngine;
import com.jetbrains.youtrackdb.internal.core.index.engine.v1.BTreeMultiValueIndexEngine;
import com.jetbrains.youtrackdb.internal.core.index.engine.v1.BTreeSingleValueIndexEngine;
import com.jetbrains.youtrackdb.internal.core.storage.cache.ReadCache;
import com.jetbrains.youtrackdb.internal.core.storage.disk.DiskStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.WalTestUtils;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3.BTree;
import java.util.ArrayList;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class PageFreeIndexStorageTest {

  private static final String DATABASE = "pageFree";
  private static final String ADMIN = "admin";
  private static final String SINGLE = "Item.single";
  private static final String MULTI = "Item.multi";
  private static final RID DISCARDED = new RecordId(7, 11);
  private static final RID KEPT = new RecordId(7, 12);

  @Rule
  public final TemporaryFolder directory = new TemporaryFolder();

  private YouTrackDBImpl db;

  @Before
  public void openManager() {
    var configuration = YouTrackDBConfig.builder()
        .addGlobalConfigurationParameter(GlobalConfiguration.WAL_FUZZY_CHECKPOINT_INTERVAL,
            100000000)
        .build();
    db = (YouTrackDBImpl) YourTracks.instance(directory.getRoot().toString(),
        configuration.toApacheConfiguration());
  }

  @After
  public void closeManager() {
    db.close();
  }

  @Test
  public void emptyAndFilledIndexesKeepExtentsAndCountsAfterReopen() throws Exception {
    createDatabase(DatabaseType.DISK);
    RID row;
    List<String> emptyFiles;
    List<String> filledFiles;
    try (var session = open(DATABASE)) {
      createClass(session);
      createSingle(session);
      session.begin();
      createMulti(session);
      row = insert(session, "multi", "value");
      session.commit();
      emptyFiles = assertIndex(session, SINGLE, 5, "value", List.of(), 0, 0, 0, 0);
      filledFiles = assertIndex(session, MULTI, 5, "value", List.of(row), 1, 0, 2, 0, 0, 0);
    }
    closeManager();
    openManager();
    try (var session = open(DATABASE)) {
      assertThat(assertIndex(session, SINGLE, 5, "value", List.of(), 0, 0, 0, 0))
          .isEqualTo(emptyFiles);
      assertThat(assertIndex(session, MULTI, 5, "value", List.of(row), 1, 0, 2, 0, 0, 0))
          .isEqualTo(filledFiles);
      var engine = engine(session, SINGLE);
      session.getStorage().getAtomicOperationsManager()
          .executeInsideAtomicOperation(op -> assertThat(engine.put(op, "value", KEPT)).isTrue());
      assertIndex(session, SINGLE, 5, "value", List.of(KEPT), 1, 0, 2, 0);
    }
  }

  @Test
  public void recoveryTrimReadsOnlyPopulatedDataFiles() throws Exception {
    createDatabase(DatabaseType.DISK);
    try (var session = open(DATABASE)) {
      createClass(session);
      var storage = session.getStorage();
      var original = storage.getReadCache();
      var reads = spy(original);
      // Install before construction so direct tree reads and trim dispatch share the observer.
      storage.readCache = reads;
      try {
        createSingle(session);
        createMulti(session);
        var single = engine(session, SINGLE);
        var multi = engine(session, MULTI);
        assertIndex(session, SINGLE, 5, "value", List.of(), 0, 0, 0, 0);
        assertIndex(session, MULTI, 5, "value", List.of(), 0, 0, 0, 0, 0, 0);
        assertTrimReads(storage, reads, List.of(single, multi), List.of());
        assertIndex(session, SINGLE, 5, "value", List.of(), 0, 0, 0, 0);
        assertIndex(session, MULTI, 5, "value", List.of(), 0, 0, 0, 0, 0, 0);

        storage.getAtomicOperationsManager().executeInsideAtomicOperation(op -> {
          assertThat(single.put(op, "value", KEPT)).isTrue();
          assertThat(multi.put(op, null, KEPT)).isTrue();
        });
        assertTrimReads(storage, reads, List.of(single, multi),
            List.of(trees(single).getFirst().getFileId(), trees(multi).get(1).getFileId()));
        assertIndex(session, SINGLE, 5, "value", List.of(KEPT), 1, 0, 2, 0);
        assertIndex(session, MULTI, 5, null, List.of(KEPT), 0, 1, 0, 0, 2, 0);
      } finally {
        storage.readCache = original;
      }
    }
  }

  @Test
  public void replayRecoversEmptyAndFirstPutCreations() throws Exception {
    createDatabase(DatabaseType.DISK);
    try (var session = open(DATABASE)) {
      createClass(session);
    }
    closeManager();
    openManager();
    RID row;
    try (var session = open(DATABASE)) {
      var storage = (DiskStorage) session.getStorage();
      var rows = new ArrayList<RID>();
      WalTestUtils.withWalProtection(session, () -> {
        createSingle(session);
        session.begin();
        createMulti(session);
        rows.add(insert(session, "multi", "replayed"));
        session.commit();
        storage.getWALInstance().flush();
        WalTestUtils.copyDirtyStorage(storage.getStoragePath(),
            directory.getRoot().toPath().resolve("recovered"));
      });
      row = rows.getFirst();
      assertIndex(session, SINGLE, 5, "replayed", List.of(), 0, 0, 0, 0);
      assertIndex(session, MULTI, 5, "replayed", List.of(row), 1, 0, 2, 0, 0, 0);
    }
    closeManager();
    openManager();
    try (var session = open("recovered")) {
      assertThat(session.getStorage().wereDataRestoredAfterOpen()).isTrue();
      assertIndex(session, SINGLE, 5, "replayed", List.of(), 0, 0, 0, 0);
      assertIndex(session, MULTI, 5, "replayed", List.of(row), 1, 0, 2, 0, 0, 0);
    }
  }

  @Test
  public void backupRestoresPageFreeIndexThenItsFirstEntry() throws Exception {
    createDatabase(DatabaseType.DISK);
    var backup = directory.newFolder().toPath();
    RID row;
    try (var session = open(DATABASE)) {
      createClass(session);
      createSingle(session);
      assertIndex(session, SINGLE, 5, "backed up", List.of(), 0, 0, 0, 0);
      session.getStorage().backup(backup);
    }
    db.restore("restoredEmpty", backup.toString());
    try (var restored = open("restoredEmpty")) {
      assertIndex(restored, SINGLE, 5, "backed up", List.of(), 0, 0, 0, 0);
    }
    try (var session = open(DATABASE)) {
      session.begin();
      row = insert(session, "single", "backed up");
      session.commit();
      assertIndex(session, SINGLE, 5, "backed up", List.of(row), 1, 0, 2, 0);
      session.getStorage().backup(backup);
    }
    db.restore("restoredFilled", backup.toString());
    try (var restored = open("restoredFilled")) {
      assertIndex(restored, SINGLE, 5, "backed up", List.of(row), 1, 0, 2, 0);
    }
  }

  @Test
  public void committedIndexesSupportRangesAndRemovalAfterClearBeforeFirstPut() throws Exception {
    createDatabase(DatabaseType.DISK);
    try (var session = open(DATABASE)) {
      createClass(session);
      createSingle(session);
      createMulti(session);
      for (var name : List.of(SINGLE, MULTI)) {
        var engine = engine(session, name);
        var storage = session.getStorage();
        var operations = storage.getAtomicOperationsManager();
        operations.executeInsideAtomicOperation(op -> {
          engine.clear(storage, op);
          assertRange(engine, op, List.of());
        });
        var multi = name.equals(MULTI);
        assertIndex(session, name, 5, "b", List.of(), 0, 0,
            multi ? new int[] {0, 0, 0, 0} : new int[] {0, 0});
        operations.executeInsideAtomicOperation(op -> {
          assertThat(engine.put(op, "b", KEPT)).isTrue();
          assertThat(engine.put(op, "a", DISCARDED)).isTrue();
        });
        assertIndex(session, name, 5, "b", List.of(KEPT), 2, 0,
            multi ? new int[] {2, 0, 0, 0} : new int[] {2, 0});
        operations.executeInsideAtomicOperation(op -> {
          assertRange(engine, op, List.of(DISCARDED, KEPT));
          if (engine instanceof BTreeSingleValueIndexEngine single) {
            assertThat(single.remove(op, "a")).isTrue();
          } else {
            assertThat(((BTreeMultiValueIndexEngine) engine).remove(op, "a", DISCARDED)).isTrue();
          }
        });
        operations.executeInsideAtomicOperation(op -> assertRange(engine, op, List.of(KEPT)));
        assertIndex(session, name, 5, "a", List.of(), 1, 0,
            multi ? new int[] {2, 0, 0, 0} : new int[] {2, 0});
      }
    }
  }

  @Test
  public void histogramBuildKeepsEmptyTreesEmptyAndCountsNullOnlyMultiIndex() throws Exception {
    createDatabase(DatabaseType.DISK);
    try (var session = open(DATABASE)) {
      createClass(session);
      createSingle(session);
      createMulti(session);
      var single = engine(session, SINGLE);
      var multi = engine(session, MULTI);
      var operations = session.getStorage().getAtomicOperationsManager();
      operations.executeInsideAtomicOperation(single::buildInitialHistogram);
      operations.executeInsideAtomicOperation(multi::buildInitialHistogram);
      assertIndex(session, SINGLE, 5, null, List.of(), 0, 0, 0, 0);
      assertIndex(session, MULTI, 5, null, List.of(), 0, 0, 0, 0, 0, 0);
      assertThat(single.getStatistics().totalCount()).isZero();
      assertThat(multi.getStatistics().totalCount()).isZero();

      operations.executeInsideAtomicOperation(op -> {
        assertThat(multi.put(op, null, KEPT)).isTrue();
        assertThat(multi.put(op, null, DISCARDED)).isTrue();
      });
      // Check Hook A before the histogram can recalibrate the persisted counts.
      assertIndex(session, MULTI, 5, null, List.of(KEPT, DISCARDED), 0, 2, 0, 0, 2, 0);
      operations.executeInsideAtomicOperation(multi::buildInitialHistogram);
      assertIndex(session, MULTI, 5, null, List.of(KEPT, DISCARDED), 0, 2, 0, 0, 2, 0);
      assertThat(multi.getStatistics().totalCount()).isEqualTo(2);
      assertThat(multi.getStatistics().nullCount()).isEqualTo(2);
    }
  }

  @Test
  public void replacementDropsOldFilesEvenWhenTheOldEngineGetsItsFirstPut() throws Exception {
    createDatabase(DatabaseType.DISK);
    try (var session = open(DATABASE)) {
      createClass(session);
      createMulti(session);
      var storage = session.getStorage();
      var old = engine(session, MULTI);
      var oldFiles = assertIndex(session, MULTI, 5, "old", List.of(), 0, 0, 0, 0, 0, 0);
      var oldTree = trees(old).getFirst();
      var firstPutSizes = new ArrayList<Long>();
      var indexes = session.getSharedContext().getIndexManager();
      storage.setCommitWindowTestHook(() -> {
        var op = session.getActiveTransaction().getAtomicOperation();
        assertThat(old.put(op, "old", DISCARDED)).isTrue();
        firstPutSizes.add(oldTree.size(op));
      });
      try {
        session.executeInTx(tx -> {
          indexes.dropIndex(session, MULTI);
          createMulti(session);
        });
      } finally {
        storage.setCommitWindowTestHook(null);
      }
      assertThat(firstPutSizes).containsExactly(1L);
      var newFiles = assertIndex(session, MULTI, 5, "old", List.of(), 0, 0, 0, 0, 0, 0);
      assertThat(newFiles).doesNotContainAnyElementsOf(oldFiles);
      for (var oldFile : oldFiles) {
        assertThat(storage.getWriteCache().exists(oldFile)).as(oldFile).isFalse();
      }
    }
  }

  @Test
  public void oldFormatCreatesEagerFilesAndKeepsNullRowsAfterRebuildAndReopen() throws Exception {
    createDatabase(DatabaseType.DISK);
    RID normal;
    RID nullKey;
    try (var session = open(DATABASE)) {
      createClass(session);
      session.begin();
      createMulti(session);
      IndexEngineFileBaseIdTest.selectDeferredIndexVersion(session, MULTI, 4);
      session.commit();
      assertIndex(session, MULTI, 4, null, List.of(), 0, 0, 2, 1, 2, 1);
      session.begin();
      normal = insert(session, "multi", "old format");
      nullKey = insert(session, "multi", null);
      session.commit();
      assertIndex(session, MULTI, 4, "old format", List.of(normal), 1, 1, 2, 1, 2, 1);
      assertIndex(session, MULTI, 4, null, List.of(nullKey), 1, 1, 2, 1, 2, 1);
      var storage = session.getStorage();
      var engine = engine(session, MULTI);
      storage.getAtomicOperationsManager().executeInsideAtomicOperation(
          op -> engine.clear(storage, op));
      assertIndex(session, MULTI, 4, null, List.of(), 0, 0, 2, 1, 2, 1);
      assertIndex(session, MULTI, 4, "old format", List.of(), 0, 0, 2, 1, 2, 1);
      session.getSharedContext().getIndexManager().getIndex(MULTI).rebuild(session);
      assertIndex(session, MULTI, 4, "old format", List.of(normal), 1, 1, 2, 1, 2, 1);
      assertIndex(session, MULTI, 4, null, List.of(nullKey), 1, 1, 2, 1, 2, 1);
    }
    closeManager();
    openManager();
    try (var session = open(DATABASE)) {
      assertIndex(session, MULTI, 4, "old format", List.of(normal), 1, 1, 2, 1, 2, 1);
      assertIndex(session, MULTI, 4, null, List.of(nullKey), 1, 1, 2, 1, 2, 1);
    }
  }

  @Test
  public void diskFirstWriteRollbackLetsEitherHandleRetry() throws Exception {
    assertRollbackAndRetry(DatabaseType.DISK);
  }

  @Test
  public void memoryFirstWriteRollbackLetsEitherHandleRetry() throws Exception {
    assertRollbackAndRetry(DatabaseType.MEMORY);
  }

  private void assertRollbackAndRetry(DatabaseType type) throws Exception {
    createDatabase(type);
    try (var session = open(DATABASE)) {
      createClass(session);
      createSingle(session);
      createMulti(session);
      for (var name : List.of(SINGLE, MULTI)) {
        var storage = session.getStorage();
        var writer = engine(session, name);
        var writerTree = trees(writer).getFirst();
        var operations = storage.getAtomicOperationsManager();
        var alias = operations.calculateInsideAtomicOperation(op -> {
          var data = storage.configuration.getIndexEngine(name, -1, op);
          assertThat(data.getVersion()).isEqualTo(5);
          var loaded = (BTreeIndexEngine) Indexes.createIndexEngine(storage, data);
          loaded.load(data, op);
          return loaded;
        });
        assertThat(alias).isNotSameAs(writer);
        var disk = type == DatabaseType.DISK;
        var multi = name.equals(MULTI);
        var before = multi ? new int[] {0, 0, 0, 0} : new int[] {0, 0};
        if (disk) {
          assertIndex(session, name, 5, "retry", List.of(), 0, 0, before);
        }
        operations.executeInsideAtomicOperation(op -> {
          assertThat(writer.put(op, "retry", DISCARDED)).isTrue();
          assertThat(writerTree.size(op)).isOne();
          op.rollbackInProgress();
        });
        operations.executeInsideAtomicOperation(op -> {
          assertLookup(writer, op, "retry", List.of());
          assertLookup(alias, op, "retry", List.of());
          assertThat(writerTree.size(op)).isZero();
          assertThat(writerTree.getApproximateEntriesCount(op)).isZero();
        });
        if (disk) {
          assertIndex(session, name, 5, "retry", List.of(), 0, 0, before);
        }
        var retry = multi ? alias : writer;
        operations.executeInsideAtomicOperation(
            op -> assertThat(retry.put(op, "retry", KEPT)).isTrue());
        operations.executeInsideAtomicOperation(op -> {
          assertLookup(writer, op, "retry", List.of(KEPT));
          assertLookup(alias, op, "retry", List.of(KEPT));
          assertThat(writerTree.getApproximateEntriesCount(op)).isOne();
        });
        if (disk) {
          assertIndex(session, name, 5, "retry", List.of(KEPT), 1, 0,
              multi ? new int[] {2, 0, 0, 0} : new int[] {2, 0});
        }
      }
    }
  }

  private static void assertTrimReads(AbstractStorage storage, ReadCache reads,
      List<BTreeIndexEngine> engines, List<Long> populatedFiles) throws Exception {
    clearInvocations(reads);
    var observed = storage.getAtomicOperationsManager().calculateInsideAtomicOperation(op -> {
      var observedOperation = spy(op);
      storage.truncateOrphansAfterRecovery(observedOperation);
      return observedOperation;
    });
    for (var engine : engines) {
      for (var tree : trees(engine)) {
        long data = tree.getFileId();
        if (populatedFiles.contains(data)) {
          verify(observed, atLeastOnce()).loadPageForRead(data, 0);
        } else {
          assertNoReads(observed, reads, data);
        }
        assertNoReads(observed, reads, bucketId(tree));
      }
    }
  }

  private static void assertNoReads(AtomicOperation observed, ReadCache reads, long id)
      throws Exception {
    verify(observed, never()).loadPageForRead(eq(id), anyLong());
    verify(reads, never()).silentLoadForRead(eq(id), anyInt(), any(), anyBoolean());
    verify(reads, never()).loadForRead(eq(id), anyLong(), any(), anyBoolean());
    verify(reads, never()).loadForRead(eq(id), anyLong(), any(), anyBoolean(), any());
  }

  private static List<String> assertIndex(DatabaseSessionEmbedded session, String name, int version,
      Object key, List<RID> expected, long mainCount, long nullCount, int... extents)
      throws Exception {
    var engine = engine(session, name);
    var trees = trees(engine);
    var storage = session.getStorage();
    assertThat(storage).isInstanceOf(DiskStorage.class);
    assertThat(extents).hasSize(2 * trees.size());
    var cache = storage.getWriteCache();
    var files = new ArrayList<String>();
    int nextExtent = 0;
    for (var tree : trees) {
      for (long id : List.of(tree.getFileId(), bucketId(tree))) {
        var file = cache.fileNameById(id);
        assertThat(file).isNotBlank();
        assertThat(cache.exists(file)).as(file).isTrue();
        assertThat(cache.fileIdByName(file)).isEqualTo(id);
        assertThat(cache.getFilledUpTo(id)).as(file).isEqualTo(extents[nextExtent++]);
        files.add(file);
      }
    }
    storage.getAtomicOperationsManager().executeInsideAtomicOperation(op -> {
      var metadata = storage.configuration.getIndexEngine(name, -1, op);
      assertThat(metadata.getVersion()).isEqualTo(version);
      assertLookup(engine, op, key, expected);
      assertThat(trees.getFirst().getApproximateEntriesCount(op)).isEqualTo(mainCount);
      if (trees.size() == 2) {
        assertThat(trees.get(1).getApproximateEntriesCount(op)).isEqualTo(nullCount);
      }
      assertThat(engine.getTotalCount(op)).isEqualTo(mainCount + nullCount);
      assertThat(engine.getNullCount(op)).isEqualTo(nullCount);
    });
    return files;
  }

  private static void assertLookup(BTreeIndexEngine engine, AtomicOperation op, Object key,
      List<RID> expected) {
    try (var entries = engine.get(key, op)) {
      assertThat(entries.toList()).containsExactlyInAnyOrderElementsOf(expected);
    }
  }

  private static void assertRange(BTreeIndexEngine engine, AtomicOperation op, List<RID> expected) {
    try (var entries = engine.iterateEntriesBetween("a", true, "b", true, true, null, op)) {
      assertThat(entries.map(pair -> pair.second()).toList()).containsExactlyElementsOf(expected);
    }
  }

  private static BTreeIndexEngine engine(DatabaseSessionEmbedded session, String name)
      throws Exception {
    var storage = session.getStorage();
    return (BTreeIndexEngine) storage.getIndexEngine(storage.loadIndexEngine(name));
  }

  private static List<BTree<?>> trees(BTreeIndexEngine engine) throws ReflectiveOperationException {
    return engine instanceof BTreeMultiValueIndexEngine
        ? List.of(tree(engine, "svTree"), tree(engine, "nullTree"))
        : List.of(tree(engine, "sbTree"));
  }

  private static BTree<?> tree(BTreeIndexEngine engine, String name)
      throws ReflectiveOperationException {
    var field = engine.getClass().getDeclaredField(name);
    field.setAccessible(true);
    return (BTree<?>) field.get(engine);
  }

  private static long bucketId(BTree<?> tree) throws ReflectiveOperationException {
    var field = BTree.class.getDeclaredField("nullBucketFileId");
    field.setAccessible(true);
    return field.getLong(tree);
  }

  private void createDatabase(DatabaseType type) {
    db.create(DATABASE, type, ADMIN, ADMIN, ADMIN);
  }

  private DatabaseSessionEmbedded open(String name) {
    return db.open(name, ADMIN, ADMIN);
  }

  private static void createClass(DatabaseSessionEmbedded session) {
    session.execute("create class Item").close();
    session.execute("create property Item.single STRING").close();
    session.execute("create property Item.multi STRING").close();
  }

  private static void createSingle(DatabaseSessionEmbedded session) {
    session.execute("create index Item.single on Item (single) UNIQUE "
        + "METADATA {ignoreNullValues:true}").close();
  }

  private static void createMulti(DatabaseSessionEmbedded session) {
    session.execute("create index Item.multi on Item (multi) NOTUNIQUE "
        + "METADATA {ignoreNullValues:false}").close();
  }

  private static RID insert(DatabaseSessionEmbedded session, String property, String value) {
    var entity = session.newEntity("Item");
    entity.setProperty(property, value);
    return entity.getIdentity();
  }
}
