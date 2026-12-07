package com.jetbrains.youtrackdb.internal.core.index.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.SequentialTest;
import com.jetbrains.youtrackdb.internal.common.concur.lock.ScalableRWLock;
import com.jetbrains.youtrackdb.internal.core.config.YouTrackDBConfig;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.index.engine.v1.BTreeIndexEngine;
import com.jetbrains.youtrackdb.internal.core.storage.ChecksumMode;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.WOWCache;
import com.jetbrains.youtrackdb.internal.core.storage.disk.DiskStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.WalTestUtils;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.base.DurablePage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.AbstractPageWALRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.AtomicUnitEndRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.LogSequenceNumber;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.PageAllocatedWALRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.PageOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.WALRecord;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.experimental.categories.Category;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

@Category(SequentialTest.class)
@RunWith(Parameterized.class)
public class HistogramFirstPageWriteTest {

  private static final String DB = "statsWrite";
  private static final String INDEX = "Item.value";
  private static final int PAGE_SIZE = DurablePage.MAX_PAGE_SIZE_BYTES;
  private static final IndexStatistics ZERO = new IndexStatistics(0, 0, 0);
  private static final HistogramSnapshot EMPTY = image(ZERO, null, 0, 0, null, false);

  @Parameterized.Parameters(name = "encrypted={0}")
  public static List<Boolean> storageModes() {
    return List.of(false, true);
  }

  @Rule
  public final TemporaryFolder directory = new TemporaryFolder();

  private final boolean encrypted;
  private YouTrackDBImpl db;

  public HistogramFirstPageWriteTest(boolean encrypted) {
    this.encrypted = encrypted;
  }

  @After
  public void closeManager() {
    if (db != null) {
      db.close();
      db = null;
    }
  }

  @Test
  public void equalStatisticsSaveConsumesDirtyClaimWithoutWritingAPage() throws Exception {
    var path = createIndex(true);
    try (var session = open(DB)) {
      var manager = manager(session);
      // The transient properties are not stored, so this still represents a new index on disk.
      install(manager, new HistogramSnapshot(ZERO, null, 0, 0, 12, true, null, false));
      manager.flushIfDirtyOrFail();
      assertThat(manager.getDirtyMutations()).isZero();
    }
    closeManager();
    assertThat(Files.size(path)).isZero();
  }

  @Test
  public void interruptedFirstSaveRecoversAccordingToWalAndAllowsLaterSave() throws Exception {
    var source = createIndex(true);
    var withoutWal = root().resolve("withoutWal");
    var withWal = root().resolve("withWal");
    var expected = image(new IndexStatistics(11, 4, 3), histogram(), 5, 6, sketch(), false);
    try (var session = open(DB)) {
      var disk = (DiskStorage) session.getStorage();
      var manager = manager(session);
      WalTestUtils.withWalProtection(session, () -> {
        var wal = disk.getWALInstance();
        var before = wal.end();
        var unit = disk.getAtomicOperationsManager().calculateInsideAtomicOperation(op -> {
          install(manager, expected);
          manager.flushIfDirty(op);
          // The operation has written its image but has not committed its page allocation.
          WalTestUtils.copyDirtyStorage(disk.getStoragePath(), withoutWal);
          assertThat(Files.size(copiedPage(withoutWal, source))).isZero();
          return op.getCommitTs();
        });
        wal.flush();
        assertAllocations(readWalAfter(disk, before), unit, statsFileId(session), 0L);
        WalTestUtils.copyDirtyStorage(disk.getStoragePath(), withWal);
      });
    }
    closeManager();
    assertThat(Files.size(source)).isEqualTo(PAGE_SIZE);
    assertColdImage(DB, expected);
    try (var session = open("withWal")) {
      assertThat(session.getStorage().wereDataRestoredAfterOpen()).isTrue();
      assertImage(manager(session), expected);
    }
    closeManager();
    assertThat(Files.size(copiedPage(withWal, source))).isEqualTo(PAGE_SIZE);

    var discarded = copiedPage(withoutWal, source);
    var later = image(new IndexStatistics(2, 2, 0), null, 7, 0, null, false);
    try (var session = open("withoutWal")) {
      assertThat(Files.size(discarded)).isZero();
      assertImage(manager(session), EMPTY);
      install(manager(session), later);
      manager(session).flushIfDirtyOrFail();
    }
    closeManager();
    assertThat(Files.size(discarded)).isEqualTo(PAGE_SIZE);
    assertColdImage("withoutWal", later);
    assertEncryption(copiedPage(withWal, source));
  }

  @Test
  public void clearingAnUntouchedIndexKeepsItsStatisticsFileAtZeroBytes() throws Exception {
    startManager();
    db.create(DB, DatabaseType.DISK, "admin", "admin", "admin");
    Path path;
    try (var session = open(DB)) {
      createEmptyIndex(session);
      path = statsPath(session);
      var storage = session.getStorage();
      storage.clearIndex(storage.loadIndexEngine(INDEX));
    }
    closeManager();
    assertThat(Files.size(path)).isZero();
    assertColdImage(DB, EMPTY);
  }

  @Test
  public void committedPageFreeClearResetsAndReplacesDirtyChangesWithoutPageRecords()
      throws Exception {
    checkPageFreeClear(false);
  }

  @Test
  public void rolledBackPageFreeClearKeepsTheFileAtZeroBytes() throws Exception {
    checkPageFreeClear(true);
  }

  private void checkPageFreeClear(boolean rollback) throws Exception {
    var path = createIndex(false);
    assertThat(Files.size(path)).isZero();
    try (var session = open(DB)) {
      var storage = (DiskStorage) session.getStorage();
      var manager = manager(session);
      session.begin();
      session.execute("insert into Item set value = 'first'").close();
      session.commit();
      assertThat(manager.getStatistics().totalCount()).isOne();
      assertThat(manager.getDirtyMutations()).isPositive();
      var dirtyField = IndexHistogramManager.class.getDeclaredField("dirtyMutations");
      dirtyField.setAccessible(true);
      var oldCounter = dirtyField.get(manager);
      long id = statsFileId(session);
      WalTestUtils.withWalProtection(session, () -> {
        var before = storage.getWALInstance().end();
        long unit = storage.getAtomicOperationsManager().calculateInsideAtomicOperation(op -> {
          engine(session).clear(storage, op);
          assertThat(Files.size(path)).isZero();
          if (rollback) {
            op.rollbackInProgress();
          }
          return op.getCommitTs();
        });
        if (!rollback) {
          var records = readWalAfter(storage, before);
          assertAllocations(records, unit, id);
          assertThat(records.stream().filter(AbstractPageWALRecord.class::isInstance)
              .map(AbstractPageWALRecord.class::cast)
              .filter(record -> record.getOperationUnitId() == unit && record.getFileId() == id))
              .isEmpty();
        }
      });
      assertImage(manager, EMPTY);
      assertThat(manager.getDirtyMutations()).isZero();
      assertThat(dirtyField.get(manager)).isNotSameAs(oldCounter);
    }
    closeManager();
    assertThat(Files.size(path)).isZero();
    assertColdImage(DB, EMPTY);
  }

  @Test
  public void clearAndLaterSaveKeepTheFirstPageUntilDrop() throws Exception {
    var path = createIndex(false);
    assertThat(Files.size(path)).isZero();
    try (var session = open(DB)) {
      session.begin();
      session.execute("insert into Item set value = 'first'").close();
      session.commit();
      manager(session).flushIfDirtyOrFail();
    }
    closeManager();
    assertThat(Files.size(path)).isEqualTo(PAGE_SIZE);
    try (var session = open(DB)) {
      assertThat(manager(session).getStatistics().totalCount()).isOne();
      var storage = session.getStorage();
      storage.clearIndex(storage.loadIndexEngine(INDEX));
    }
    closeManager();
    assertThat(Files.size(path)).isEqualTo(PAGE_SIZE);
    assertColdImage(DB, EMPTY);
    try (var session = open(DB)) {
      var manager = manager(session);
      manager.setDirtyMutationsForTest(1);
      manager.flushIfDirtyOrFail();
    }
    closeManager();
    assertThat(Files.size(path)).isEqualTo(PAGE_SIZE);
    try (var session = open(DB)) {
      assertImage(manager(session), EMPTY);
      session.execute("drop index Item.value").close();
    }
    closeManager();
    assertThat(path).doesNotExist();
  }

  @Test
  public void firstWriteRollbackLeavesTheFileAtZeroBytes() throws Exception {
    var path = createIndex(true);
    try (var session = open(DB)) {
      var manager = manager(session);
      session.getStorage().getAtomicOperationsManager().executeInsideAtomicOperation(op -> {
        install(manager, image(new IndexStatistics(1, 1, 0), null, 0, 0, null, false));
        manager.flushIfDirty(op);
        op.rollbackInProgress();
      });
    }
    closeManager();
    assertThat(Files.size(path)).isZero();
    assertColdImage(DB, EMPTY);
  }

  @Test
  public void callerOperationAllocatesPageZeroBeforePageOneAndCanSaveAgain() throws Exception {
    var path = createIndex(true);
    var first = image(new IndexStatistics(11, 4, 3), histogram(), 5, 6, sketch(), true);
    var second = image(new IndexStatistics(12, 5, 3), histogram(), 6, 6, sketch(), true);
    try (var session = open(DB)) {
      var disk = (DiskStorage) session.getStorage();
      var manager = manager(session);
      var fileId = statsFileId(session);
      WalTestUtils.withWalProtection(session, () -> {
        var before = disk.getWALInstance().end();
        var unit = disk.getAtomicOperationsManager().calculateInsideAtomicOperation(op -> {
          // Delegate to the live operation so the WAL bookkeeping remains with the caller.
          var observed = mock(AtomicOperation.class, delegatesTo(op));
          install(manager, first);
          manager.flushIfDirty(observed);
          var order = inOrder(observed);
          order.verify(observed).allocatePageForWrite(fileId, 0);
          order.verify(observed).allocatePageForWrite(fileId, 1);
          // Check release order separately from image write order.
          var releases = inOrder(observed);
          releases.verify(observed)
              .releasePageFromWrite(argThat(entry -> entry.getPageIndex() == 0));
          releases.verify(observed)
              .releasePageFromWrite(argThat(entry -> entry.getPageIndex() == 1));
          // Flush without committing so the WAL does not group both saves by page.
          op.flushPendingOperations();
          install(manager, second);
          manager.flushIfDirty(observed);
          order.verify(observed).loadPageForWrite(fileId, 0, 1, true);
          order.verify(observed).loadPageForWrite(fileId, 1, 1, true);
          releases.verify(observed)
              .releasePageFromWrite(argThat(entry -> entry.getPageIndex() == 0));
          releases.verify(observed)
              .releasePageFromWrite(argThat(entry -> entry.getPageIndex() == 1));
          return observed.getCommitTs();
        });
        disk.getWALInstance().flush();
        var records = readWalAfter(disk, before);
        assertAllocations(records, unit, fileId, 0L, 1L);
        // The image writers register these records when they finish writing.
        assertThat(records.stream()
            .filter(record -> record instanceof HistogramStatsPageWriteSnapshotOp
                || record instanceof HistogramStatsPageWriteHllToPage1Op)
            .map(PageOperation.class::cast)
            .filter(record -> record.getOperationUnitId() == unit && record.getFileId() == fileId)
            .map(PageOperation::getPageIndex))
            .as("image write order for both saves in the caller operation")
            .containsExactly(0L, 1L, 0L, 1L);
      });
    }
    closeManager();
    assertThat(Files.size(path)).isEqualTo(2L * PAGE_SIZE);
    assertColdImage(DB, second);
  }

  @Test
  public void buildOnlyCreatesTheFirstPageForNonDefaultStatistics() throws Exception {
    var path = createIndex(true);
    build(0);
    assertThat(Files.size(path)).isZero();
    build(1);
    assertThat(Files.size(path)).isEqualTo(PAGE_SIZE);
    try (var session = open(DB)) {
      assertThat(manager(session).getStatistics()).isEqualTo(new IndexStatistics(1, 1, 0));
    }
  }

  @Test
  public void scannedBuildPersistsAHistogramOnTheFirstPage() throws Exception {
    int count = GlobalConfiguration.QUERY_STATS_HISTOGRAM_MIN_SIZE.getValueAsInteger();
    var path = populateAndTruncateStats(count);
    HistogramSnapshot expected;
    try (var session = open(DB)) {
      var engine = engine(session);
      var manager = engine.getHistogramManager();
      session.getStorage().getAtomicOperationsManager().executeInsideAtomicOperation(op -> {
        try (var keys = engine.keyStream(op)) {
          manager.buildHistogram(op, keys, count, 0, 1);
        }
      });
      expected = manager.getSnapshot();
    }
    closeManager();
    assertThat(expected.histogram()).isNotNull();
    assertThat(expected.histogram().nonNullCount()).isEqualTo(count);
    assertThat(Files.size(path)).isEqualTo(PAGE_SIZE);
    assertColdImage(DB, expected);
  }

  @Test
  public void analyzeAllocatesAndPersistsTheFirstPage() throws Exception {
    int count = 4;
    var path = populateAndTruncateStats(count);
    HistogramSnapshot expected;
    try (var session = open(DB)) {
      var disk = (DiskStorage) session.getStorage();
      var manager = manager(session);
      var fileId = statsFileId(session);
      // Restore only the live counts to let ANALYZE scan the real index.
      install(manager, image(new IndexStatistics(count, count, 0), null, 0, 0, null, false));
      manager.setDirtyMutationsForTest(0);
      WalTestUtils.withWalProtection(session, () -> {
        var wal = disk.getWALInstance();
        var before = wal.end();
        manager.analyzeIndex();
        wal.flush();
        assertThat(readWalAfter(disk, before).stream()
            .filter(PageAllocatedWALRecord.class::isInstance)
            .map(PageAllocatedWALRecord.class::cast)
            .filter(record -> record.getFileId() == fileId)
            .map(PageAllocatedWALRecord::getPageIndex)).containsExactly(0L);
      });
      expected = manager.getSnapshot();
    }
    closeManager();
    assertThat(expected.histogram()).isNotNull();
    assertThat(expected.histogram().nonNullCount()).isEqualTo(count);
    assertThat(Files.size(path)).isEqualTo(PAGE_SIZE);
    assertColdImage(DB, expected);
  }

  private Path populateAndTruncateStats(int count) throws Exception {
    var path = createIndex(false);
    try (var session = open(DB)) {
      session.begin();
      for (int i = 0; i < count; i++) {
        session.execute("insert into Item set value = ?", "key" + i).close();
      }
      session.commit();
    }
    closeManager();
    Files.write(path, new byte[0]);
    return path;
  }

  @Test
  public void missingFileRebuildWithZeroCountsRegistersTheFileWithoutPages() throws Exception {
    checkMissingFileRebuild(false);
  }

  @Test
  public void missingFileRebuildWithEntriesPersistsTheCounts() throws Exception {
    checkMissingFileRebuild(true);
  }

  @Test
  public void rebuildAfterRemovalInTheSameOperationReplacesOldCounts() throws Exception {
    var path = createIndex(false);
    try (var session = open(DB)) {
      install(manager(session), image(new IndexStatistics(9, 9, 0), null, 0, 0, null, false));
      manager(session).flushIfDirtyOrFail();
      rebuildAfterRemoval(session, true, false);
    }
    closeManager();
    assertThat(Files.size(path)).isEqualTo(PAGE_SIZE);
    assertColdImage(DB, EMPTY);
  }

  @Test
  public void clearUsesTheFirstPageRebuiltAfterSameOperationRemoval() throws Exception {
    var path = createIndex(false);
    try (var session = open(DB)) {
      install(manager(session), image(new IndexStatistics(9, 9, 0), null, 0, 0, null, false));
      manager(session).flushIfDirtyOrFail();
      rebuildAfterRemoval(session, true, true);
    }
    closeManager();
    assertThat(Files.size(path)).isEqualTo(PAGE_SIZE);
    assertColdImage(DB, EMPTY);
  }

  @Test
  public void memoryClearWorksAfterRebuildingMissingEmptyStatistics() throws Exception {
    startManager();
    db.create(DB, DatabaseType.MEMORY, "admin", "admin", "admin");
    try (var session = open(DB)) {
      createEmptyIndex(session);
      var storage = session.getStorage();
      storage.clearIndex(storage.loadIndexEngine(INDEX));
      session.begin();
      for (int i = 0; i < 1000; i++) {
        session.execute("insert into Item set value = ?", "key" + i).close();
      }
      session.commit();
      var manager = manager(session);
      manager.flushIfDirtyOrFail();
      assertThat(manager.analyzeIndex().histogram()).isNotNull();
      storage.clearIndex(storage.loadIndexEngine(INDEX));
      rebuildAfterRemoval(session, false, false);
      storage.clearIndex(storage.loadIndexEngine(INDEX));
      assertImage(manager(session), EMPTY);
    }
  }

  private static void rebuildAfterRemoval(DatabaseSessionEmbedded session, boolean sameOperation,
      boolean clear) throws Exception {
    var storage = session.getStorage();
    var operations = storage.getAtomicOperationsManager();
    var manager = manager(session);
    var field = AbstractStorage.class.getDeclaredField("stateLock");
    field.setAccessible(true);
    var lock = (ScalableRWLock) field.get(storage);
    long id = statsFileId(session);
    lock.exclusiveLock();
    try {
      if (!sameOperation) {
        operations.executeInsideAtomicOperation(op -> op.deleteFile(id));
      }
      operations.executeInsideAtomicOperation(op -> {
        if (sameOperation) {
          op.deleteFile(id);
        }
        assertThat(manager.statsFileExists(op)).isFalse();
        manager.createStatsFileWithCounters(op, clear ? 4 : 0, clear ? 4 : 0, 0);
        if (clear) {
          assertThat(op.filledUpTo(id)).isOne();
          manager.resetOnClear(op);
        }
      });
    } finally {
      lock.exclusiveUnlock();
    }
  }

  @Test
  public void emptySaveOverwritesAnExistingFirstPageWithoutRemovingIt() throws Exception {
    var path = createIndex(false);
    try (var session = open(DB)) {
      var manager = manager(session);
      install(manager, image(new IndexStatistics(1, 1, 0), null, 0, 0, null, false));
      manager.flushIfDirtyOrFail();
    }
    closeManager();
    try (var session = open(DB)) {
      var manager = manager(session);
      assertThat(manager.getStatistics().totalCount()).isOne();
      install(manager, EMPTY);
      manager.flushIfDirtyOrFail();
    }
    closeManager();
    assertThat(Files.size(path)).isEqualTo(PAGE_SIZE);
    assertColdImage(DB, EMPTY);
  }

  @Test
  public void distinctCountAloneRequiresAPage() throws Exception {
    assertSingleFieldRequiresPage(image(new IndexStatistics(0, 1, 0), null, 0, 0, null, false));
  }

  @Test
  public void nullCountAloneRequiresAPage() throws Exception {
    assertSingleFieldRequiresPage(image(new IndexStatistics(0, 0, 1), null, 0, 0, null, false));
  }

  @Test
  public void mutationsAloneRequireAPage() throws Exception {
    assertSingleFieldRequiresPage(image(ZERO, null, 1, 0, null, false));
  }

  @Test
  public void countAtBuildAloneRequiresAPage() throws Exception {
    assertSingleFieldRequiresPage(image(ZERO, null, 0, 1, null, false));
  }

  @Test
  public void histogramAloneRequiresAPage() throws Exception {
    assertSingleFieldRequiresPage(image(ZERO, histogram(), 0, 0, null, false));
  }

  @Test
  public void inlineSketchAloneRequiresAPage() throws Exception {
    assertSingleFieldRequiresPage(image(ZERO, null, 0, 0, sketch(), false));
  }

  @Test
  public void storedSpillFlagAloneRequiresAPage() throws Exception {
    var path = createIndex(true);
    try (var session = open(DB)) {
      // Test the encoded flag independently of the sketch that usually accompanies it.
      var manager = manager(session);
      install(manager, image(ZERO, null, 0, 0, null, true));
      manager.flushIfDirtyOrFail();
    }
    closeManager();
    assertThat(Files.size(path)).isEqualTo(PAGE_SIZE);
    try (var session = open(DB)) {
      assertThat(manager(session).getSnapshot().hllOnPage1()).isTrue();
    }
  }

  private void assertSingleFieldRequiresPage(HistogramSnapshot expected) throws Exception {
    var path = createIndex(true);
    try (var session = open(DB)) {
      var manager = manager(session);
      install(manager, expected);
      manager.flushIfDirtyOrFail();
    }
    closeManager();
    assertThat(Files.size(path)).isEqualTo(PAGE_SIZE);
    assertColdImage(DB, expected);
  }

  private void build(long count) throws Exception {
    try (var session = open(DB); var keys = Stream.<Object>empty()) {
      session.getStorage().getAtomicOperationsManager().executeInsideAtomicOperation(
          op -> manager(session).buildHistogram(op, keys, count, 0, 1));
    }
    closeManager();
  }

  private void checkMissingFileRebuild(boolean haveEntries) throws Exception {
    createIndex(false);
    try (var session = open(DB)) {
      var disk = (DiskStorage) session.getStorage();
      if (haveEntries) {
        session.begin();
        session.execute("insert into Item set value = 'entry'").close();
        session.commit();
        manager(session).flushIfDirtyOrFail();
      }
      var id = statsFileId(session);
      disk.getAtomicOperationsManager().executeInsideAtomicOperation(op -> op.deleteFile(id));
    }
    closeManager();
    Path rebuilt;
    try (var session = open(DB)) {
      long count = haveEntries ? 1 : 0;
      assertThat(manager(session).getStatistics()).isEqualTo(new IndexStatistics(count, count, 0));
      rebuilt = statsPath(session);
    }
    closeManager();
    assertThat(Files.size(rebuilt)).isEqualTo(haveEntries ? PAGE_SIZE : 0);
    long count = haveEntries ? 1 : 0;
    assertColdImage(DB, image(new IndexStatistics(count, count, 0), null, 0, 0, null, false));
  }

  private static List<WALRecord> readWalAfter(DiskStorage disk, LogSequenceNumber before)
      throws Exception {
    var wal = disk.getWALInstance();
    var records = new ArrayList<WALRecord>();
    for (var batch = wal.next(before, 100); !batch.isEmpty();
        batch = wal.next(batch.getLast().getLsn(), 100)) {
      records.addAll(batch);
    }
    return records;
  }

  private static void assertAllocations(List<WALRecord> records, long unit, long fileId,
      Long... pages) {
    assertThat(records.stream().filter(AtomicUnitEndRecord.class::isInstance)
        .map(AtomicUnitEndRecord.class::cast).map(AtomicUnitEndRecord::getOperationUnitId))
        .contains(unit);
    assertThat(records.stream().filter(PageAllocatedWALRecord.class::isInstance)
        .map(PageAllocatedWALRecord.class::cast)
        .filter(record -> record.getOperationUnitId() == unit && record.getFileId() == fileId)
        .map(PageAllocatedWALRecord::getPageIndex)).containsExactly(pages);
  }

  private void assertEncryption(Path recovered) throws Exception {
    var bytes = Files.readAllBytes(recovered);
    var page = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder());
    if (encrypted) {
      assertThat(page.getLong(0) & 0xff).isEqualTo(WOWCache.MAGIC_NUMBER_WITH_CHECKSUM_ENCRYPTED);
      assertThat(page.getInt(DurablePage.NEXT_FREE_POSITION)).isNotEqualTo(1);
    } else {
      assertThat(page.getLong(0)).isEqualTo(WOWCache.MAGIC_NUMBER_WITH_CHECKSUM);
      assertThat(page.getInt(DurablePage.NEXT_FREE_POSITION)).isEqualTo(1);
    }
  }

  private static void assertImage(IndexHistogramManager manager, HistogramSnapshot expected) {
    assertThat(manager.getSnapshot()).usingRecursiveComparison()
        .ignoringFields("version", "hasDriftedBuckets").isEqualTo(expected);
  }

  private void assertColdImage(String name, HistogramSnapshot expected) throws Exception {
    try (var session = open(name)) {
      assertImage(manager(session), expected);
    }
    closeManager();
  }

  private static HistogramSnapshot image(IndexStatistics stats, EquiDepthHistogram histogram,
      long mutations, long atBuild, HyperLogLogSketch sketch, boolean spill) {
    return new HistogramSnapshot(stats, histogram, mutations, atBuild, 0, false, sketch, spill);
  }

  private static EquiDepthHistogram histogram() {
    return new EquiDepthHistogram(1, new Comparable<?>[] {"a", "z"},
        new long[] {8}, new long[] {4}, 8, null, 0);
  }

  private static HyperLogLogSketch sketch() {
    var sketch = new HyperLogLogSketch();
    sketch.add(1234L);
    return sketch;
  }

  private static void install(IndexHistogramManager manager, HistogramSnapshot snapshot)
      throws ReflectiveOperationException {
    // Install individual persisted fields without triggering a scan or another write path.
    var field = IndexHistogramManager.class.getDeclaredField("cache");
    field.setAccessible(true);
    @SuppressWarnings("unchecked")
    var cache = (ConcurrentHashMap<Integer, HistogramSnapshot>) field.get(manager);
    cache.put(manager.getEngineId(), snapshot);
    manager.setDirtyMutationsForTest(1);
  }

  private Path createIndex(boolean truncate) throws Exception {
    startManager();
    db.create(DB, DatabaseType.DISK, "admin", "admin", "admin");
    Path path;
    try (var session = open(DB)) {
      createEmptyIndex(session);
      path = statsPath(session);
    }
    closeManager();
    if (truncate) {
      Files.write(path, new byte[0]);
    }
    return path;
  }

  private static void createEmptyIndex(DatabaseSessionEmbedded session) {
    session.execute("create class Item").close();
    session.execute("create property Item.value STRING").close();
    session.execute("create index Item.value on Item (value) UNIQUE").close();
  }

  private static Path copiedPage(Path copy, Path source) {
    return copy.resolve(source.getFileName());
  }

  private static long statsFileId(DatabaseSessionEmbedded session) throws Exception {
    return session.getStorage().getWriteCache().fileIdByName(manager(session).getFullName());
  }

  private static Path statsPath(DatabaseSessionEmbedded session) throws Exception {
    var disk = (DiskStorage) session.getStorage();
    return disk.getStoragePath()
        .resolve(disk.getWriteCache().nativeFileNameById(statsFileId(session)));
  }

  private static IndexHistogramManager manager(DatabaseSessionEmbedded session) throws Exception {
    return engine(session).getHistogramManager();
  }

  private static BTreeIndexEngine engine(DatabaseSessionEmbedded session) throws Exception {
    var storage = session.getStorage();
    return (BTreeIndexEngine) storage.getIndexEngine(storage.loadIndexEngine(INDEX));
  }

  private Path root() {
    return directory.getRoot().toPath();
  }

  private DatabaseSessionEmbedded open(String name) {
    if (db == null) {
      startManager();
    }
    return db.open(name, "admin", "admin");
  }

  private void startManager() {
    var config = YouTrackDBConfig.builder().addGlobalConfigurationParameter(
        GlobalConfiguration.STORAGE_CHECKSUM_MODE, ChecksumMode.StoreAndSwitchReadOnlyMode);
    if (encrypted) {
      config.addGlobalConfigurationParameter(GlobalConfiguration.STORAGE_ENCRYPTION_KEY,
          "T1JJRU5UREJfSVNfQ09PTA==");
    }
    db = (YouTrackDBImpl) YourTracks.instance(root().toString(),
        config.build().toApacheConfiguration());
  }
}
