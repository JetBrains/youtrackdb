package com.jetbrains.youtrackdb.internal.core.storage.impl.local;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.SequentialTest;
import com.jetbrains.youtrackdb.internal.core.config.YouTrackDBConfig;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.exception.CommandInterruptedException;
import com.jetbrains.youtrackdb.internal.core.exception.StorageException;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.index.Indexes;
import com.jetbrains.youtrackdb.internal.core.index.engine.IndexStatistics;
import com.jetbrains.youtrackdb.internal.core.index.engine.v1.BTreeIndexEngine;
import com.jetbrains.youtrackdb.internal.core.index.engine.v1.BTreeMultiValueIndexEngine;
import com.jetbrains.youtrackdb.internal.core.index.engine.v1.BTreeSingleValueIndexEngine;
import com.jetbrains.youtrackdb.internal.core.storage.ChecksumMode;
import com.jetbrains.youtrackdb.internal.core.storage.cache.ReadCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.WriteCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.chm.LockFreeReadCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.WOWCache;
import com.jetbrains.youtrackdb.internal.core.storage.disk.DiskStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.FeatureFormatIdentity;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageAdmissionException;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageBootstrapMetadata;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.WalTestUtils;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.base.DurablePage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.LogSequenceNumber;
import com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3.BTree;
import com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3.CellBTreeSingleValueEntryPointV3;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.zip.CRC32;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.experimental.categories.Category;
import org.junit.rules.TemporaryFolder;

@Category(SequentialTest.class)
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
    openManager(null);
  }

  private void openManager(ChecksumMode checksumMode) {
    var builder = YouTrackDBConfig.builder()
        .addGlobalConfigurationParameter(GlobalConfiguration.WAL_FUZZY_CHECKPOINT_INTERVAL,
            100000000);
    if (checksumMode != null) {
      builder.addGlobalConfigurationParameter(GlobalConfiguration.STORAGE_CHECKSUM_MODE,
          checksumMode);
    }
    db = (YouTrackDBImpl) YourTracks.instance(directory.getRoot().toString(),
        builder.build().toApacheConfiguration());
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
  public void cleanOpenDoesNotAddPageZeroRequestsForIndexDataFiles() throws Exception {
    createDatabase(DatabaseType.DISK);
    List<String> files = new ArrayList<>();
    try (var session = open(DATABASE)) {
      createClass(session);
      createSingle(session);
      createMulti(session);
      files.addAll(dataFiles(session).stream().map(DataFile::name).toList());
    }
    try (var session = reopenWithReadObserver(DATABASE)) {
      for (var file : files) {
        assertThat(pageZeroRequests(session.getStorage(), file)).as(file).isEmpty();
      }
    }
    try (var session = open(DATABASE)) {
      var storage = session.getStorage();
      var single = engine(session, SINGLE);
      var multi = engine(session, MULTI);
      storage.getAtomicOperationsManager().executeInsideAtomicOperation(op -> {
        assertThat(single.put(op, "value", KEPT)).isTrue();
        assertThat(multi.put(op, "value", KEPT)).isTrue();
        assertThat(multi.put(op, null, KEPT)).isTrue();
      });
    }
    try (var session = reopenWithReadObserver(DATABASE)) {
      var storage = session.getStorage();
      for (var file : files) {
        // This is the request sequence measured on the unmodified populated trees.
        assertThat(pageZeroRequests(storage, file)).as(file)
            .containsExactly("silentLoadForRead", "getCacheEntryOptimistic", "loadForRead");
      }
      var single = engine(session, SINGLE);
      var multi = engine(session, MULTI);
      storage.getAtomicOperationsManager().executeInsideAtomicOperation(op -> {
        single.clear(storage, op);
        multi.clear(storage, op);
      });
    }
    closeManager();
    openManager();
    try (var warnings = new RepairWarnings(); var session = open(DATABASE)) {
      assertIndex(session, SINGLE, 5, "value", List.of(), 0, 0, 2, 0);
      assertIndex(session, MULTI, 5, "value", List.of(), 0, 0, 2, 0, 2, 0);
      assertThat(warnings.messages()).isEmpty();
    }
  }

  @Test
  public void cleanOpenRemovesOneAndSeveralBlankPagesInLayout29() throws Exception {
    assertCleanOpenRemovesBlankPages(StorageFormat.LAYOUT_29);
  }

  @Test
  public void cleanOpenRemovesOneAndSeveralBlankPagesInLayout30() throws Exception {
    assertCleanOpenRemovesBlankPages(StorageFormat.LAYOUT_30);
  }

  private void assertCleanOpenRemovesBlankPages(StorageFormat format) throws Exception {
    try (var ignored = StorageBirthTestSupport.selectBirthFormat(db, DATABASE, format)) {
      createDatabase(DatabaseType.DISK);
    }
    List<DataFile> files;
    try (var session = open(DATABASE)) {
      assertThat(session.getStorage().getStorageFormat()).isEqualTo(format);
      createClass(session);
      createSingle(session);
      createMulti(session);
      files = dataFiles(session);
    }
    for (int pages : new int[] {1, 3}) {
      closeManager();
      for (var file : files) {
        assertThat(Files.size(file.path())).isEqualTo(0);
        appendBlankPages(file, pages);
        assertThat(Files.size(file.path())).isEqualTo((long) pages * file.pageSize());
      }
      openManager();
      try (var warnings = new RepairWarnings(); var session = open(DATABASE)) {
        assertThat(session.getStorage().wereDataRestoredAfterOpen()).isFalse();
        assertThat(dataFiles(session)).isEqualTo(files);
        for (var file : files) {
          assertThat(Files.size(file.path())).isEqualTo(0);
        }
        assertThat(warnings.messages()).hasSize(3);
        for (var file : files) {
          assertThat(warnings.messages()).anySatisfy(message -> assertThat(message)
              .contains(file.nativeName(), "index '" + file.index() + "'",
                  "No entries remain in this file.",
                  "rebuild the index before the next incremental backup"));
        }
        assertIndex(session, SINGLE, 5, "value", List.of(), 0, 0, 0, 0);
        assertIndex(session, MULTI, 5, null, List.of(), 0, 0, 0, 0, 0, 0);
      }
    }
    RID row;
    try (var session = open(DATABASE)) {
      session.begin();
      row = insert(session, "single", "value");
      session.commit();
      assertIndex(session, SINGLE, 5, "value", List.of(row), 1, 0, 2, 0);
      assertIndex(session, MULTI, 5, null, List.of(row), 0, 1, 0, 0, 2, 0);
    }
    closeManager();
    openManager();
    try (var warnings = new RepairWarnings(); var session = open(DATABASE)) {
      assertIndex(session, SINGLE, 5, "value", List.of(row), 1, 0, 2, 0);
      assertIndex(session, MULTI, 5, null, List.of(row), 0, 1, 0, 0, 2, 0);
      assertThat(warnings.messages()).isEmpty();
    }
  }

  @Test
  public void openRepairsBlankMainBeforeReadingPopulatedNullTreeCount() throws Exception {
    createDatabase(DatabaseType.DISK);
    DataFile main;
    DataFile nullKey;
    RID row;
    try (var session = open(DATABASE)) {
      createClass(session);
      createMulti(session);
      session.begin();
      row = insert(session, "multi", null);
      session.commit();
      var cache = session.getStorage().getWriteCache();
      var trees = trees(engine(session, MULTI));
      main = dataFile(session, MULTI, trees.getFirst().getFileId());
      nullKey = dataFile(session, MULTI, trees.getLast().getFileId());
      assertThat(cache.getFilledUpTo(trees.getLast().getFileId())).isEqualTo(2);
    }
    closeManager();
    appendBlankPages(main, 1);
    openManager();
    try (var warnings = new RepairWarnings(); var session = openWithReadObserver(DATABASE)) {
      assertRepairBeforeCount(session.getStorage(), main.name(), nullKey.name());
      assertThat(warnings.messages()).singleElement().asString()
          .contains("file '" + main.nativeName() + "' of index '" + MULTI + "'",
              "No entries remain in this file. Other files of the index can still hold entries.",
              "If the index held entries before this check, rebuild the index"
                  + " before the next incremental backup.");
      assertIndex(session, MULTI, 5, null, List.of(row), 0, 1, 0, 0, 2, 0);
      session.executeInTx(tx -> tx.newEntity("Item").setProperty("multi", "value"));
      assertIndex(session, MULTI, 5, null, List.of(row), 1, 1, 2, 0, 2, 0);
    }
    closeManager();
    openManager();
    try (var warnings = new RepairWarnings(); var session = open(DATABASE)) {
      assertIndex(session, MULTI, 5, null, List.of(row), 1, 1, 2, 0, 2, 0);
      assertThat(warnings.messages()).isEmpty();
    }
  }

  @Test
  public void openRepairsBlankNullTreeBeforeReadingPopulatedMainCount() throws Exception {
    createDatabase(DatabaseType.DISK);
    DataFile main;
    DataFile nullKey;
    RID row;
    try (var session = open(DATABASE)) {
      createClass(session);
      createMulti(session);
      session.begin();
      row = insert(session, "multi", "value");
      session.commit();
      var trees = trees(engine(session, MULTI));
      main = dataFile(session, MULTI, trees.getFirst().getFileId());
      nullKey = dataFile(session, MULTI, trees.getLast().getFileId());
    }
    closeManager();
    assertThat(Files.size(nullKey.path())).isEqualTo(0);
    appendBlankPages(nullKey, 1);
    openManager();
    try (var session = openWithReadObserver(DATABASE)) {
      assertRepairBeforeCount(session.getStorage(), nullKey.name(), main.name());
      assertThat(Files.size(nullKey.path())).isEqualTo(0);
      assertIndex(session, MULTI, 5, "value", List.of(row), 1, 0, 2, 0, 0, 0);
    }
  }

  @Test
  public void legacyEngineDataFilesWithZeroWitnessAndRawBucketsKeepTheirPages() throws Exception {
    createDatabase(DatabaseType.DISK);
    List<DataFile> files;
    var buckets = new ArrayList<DataFile>();
    try (var session = open(DATABASE)) {
      createClass(session);
      session.begin();
      createSingle(session);
      createMulti(session);
      IndexEngineFileBaseIdTest.selectDeferredIndexVersion(session, SINGLE, -1);
      IndexEngineFileBaseIdTest.selectDeferredIndexVersion(session, MULTI, 4);
      session.commit();
      files = dataFiles(session);
      for (var name : List.of(SINGLE, MULTI)) {
        for (var tree : trees(engine(session, name))) {
          buckets.add(dataFile(session, name, bucketId(tree)));
        }
      }
    }
    closeManager();
    for (var file : files) {
      setZeroWitness(file);
    }
    openManager();
    try (var warnings = new RepairWarnings(); var session = open(DATABASE)) {
      assertIndex(session, SINGLE, -1, "value", List.of(), 0, 0, 2, 1);
      assertIndex(session, MULTI, 4, null, List.of(), 0, 0, 2, 1, 2, 1);
      assertThat(warnings.messages()).isEmpty();
    }
    for (var bucket : buckets) {
      assertThat(Files.size(bucket.path())).isEqualTo(bucket.pageSize());
    }
  }

  @Test
  public void ordinaryLoadAndFailedDropReloadLeaveBlankDataPagesAlone() throws Exception {
    createDatabase(DatabaseType.DISK);
    try (var warnings = new RepairWarnings(); var session = open(DATABASE)) {
      createClass(session);
      createSingle(session);
      var storage = session.getStorage();
      var original = engine(session, SINGLE);
      var id = trees(original).getFirst().getFileId();
      var writes = storage.getWriteCache();
      var reads = storage.getReadCache();
      var page = reads.loadOrAddForWrite(id, 0, writes, true, null);
      reads.releaseFromWrite(page, writes, false);
      writes.flush(id);
      assertThat(writes.getFilledUpTo(id)).isEqualTo(1);
      storage.getAtomicOperationsManager().executeInsideAtomicOperation(
          op -> original.load(storage.configuration.getIndexEngine(SINGLE, -1, op), op));
      assertThat(writes.getFilledUpTo(id)).isEqualTo(1);

      storage.setPostEngineBuildTestHook(() -> {
        assertThat(storage.isIndexEngineRegisteredInCommitWindow(SINGLE)).isFalse();
        throw new CommandInterruptedException(DATABASE, "Injected drop failure");
      });
      try {
        session.begin();
        session.getSharedContext().getIndexManager().dropIndex(session, SINGLE);
        assertThrows(CommandInterruptedException.class, session::commit);
      } finally {
        storage.setPostEngineBuildTestHook(null);
      }
      var restored = engine(session, SINGLE);
      assertThat(restored).isNotSameAs(original);
      assertThat(trees(restored).getFirst().getFileId()).isEqualTo(id);
      assertThat(writes.getFilledUpTo(id)).isEqualTo(1);
      assertThat(warnings.messages()).isEmpty();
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
  public void dirtyCopyChecksBlankDataAfterReplayingCompletedWrites() throws Exception {
    createDatabase(DatabaseType.DISK);
    DataFile blank;
    DataFile nullKey;
    var copy = directory.getRoot().toPath().resolve("crashCopy");
    try (var session = open(DATABASE)) {
      createClass(session);
      createMulti(session);
      var trees = trees(engine(session, MULTI));
      blank = dataFile(session, MULTI, trees.getFirst().getFileId());
      nullKey = dataFile(session, MULTI, trees.getLast().getFileId());
    }
    closeManager();
    openManager();
    var rows = new ArrayList<RID>();
    try (var session = open(DATABASE)) {
      var disk = (DiskStorage) session.getStorage();
      WalTestUtils.withWalProtection(session, () -> {
        session.begin();
        rows.add(insert(session, "multi", null));
        session.commit();
        disk.getWALInstance().flush();
        WalTestUtils.copyDirtyStorage(disk.getStoragePath(), copy);
      });
    }
    var copied = new DataFile(blank.index(), blank.name(), copy.resolve(blank.path().getFileName()),
        blank.pageSize());
    assertThat(Files.size(copied.path())).isEqualTo(0);
    appendBlankPages(copied, 3);
    closeManager();
    openManager();
    try (var warnings = new RepairWarnings(); var session = openWithReadObserver("crashCopy")) {
      assertThat(session.getStorage().wereDataRestoredAfterOpen()).isTrue();
      assertThat(Files.size(copied.path())).isEqualTo(0);
      assertThat(warnings.messages()).singleElement().asString().contains(blank.nativeName(),
          MULTI);
      assertRepairBeforeCount(session.getStorage(), blank.name(), nullKey.name());
      assertIndex(session, MULTI, 5, null, rows, 0, 1, 0, 0, 2, 0);
    }
  }

  @Test
  public void restoreChecksBlankDataAtTheEndOfFullAndIncrementalBackups() throws Exception {
    createDatabase(DatabaseType.DISK);
    var backup = directory.newFolder().toPath();
    DataFile main;
    RID row;
    try (var session = open(DATABASE)) {
      createClass(session);
      createMulti(session);
      var disk = (DiskStorage) session.getStorage();
      main = dataFile(session, MULTI, trees(engine(session, MULTI)).getFirst().getFileId());
      var id = disk.getWriteCache().fileIdByName(main.name());
      writeBlankPage(disk, id, 0);
      disk.fullBackup(backup);
      session.begin();
      row = insert(session, "multi", null);
      session.commit();
      // The extra page and its new LSN prove that the check sees the incremental unit.
      writeBlankPage(disk, id, 1);
      assertThat(disk.backup(backup)).isNotBlank();
    }
    assertRestoredBlank(backup, "restoredChain", main, row);

    var full = directory.newFolder().toPath();
    try (var session = open(DATABASE)) {
      session.getStorage().fullBackup(full);
    }
    assertRestoredBlank(full, "restoredFull", main, row);
  }

  private void assertRestoredBlank(Path backup, String name, DataFile main, RID nullRow)
      throws Exception {
    try (var warnings = new RepairWarnings()) {
      var sawBothPages = new AtomicBoolean();
      setReadObserver(name, reads -> {
        try {
          doAnswer(call -> {
            long id = call.getArgument(0);
            WriteCache writes = call.getArgument(2);
            if (main.name().equals(writes.fileNameById(id))) {
              sawBothPages.set(writes.getFilledUpTo(id) == 2);
            }
            return call.callRealMethod();
          }).when(reads).shrinkFile(anyLong(), eq(0L), any());
        } catch (IOException impossible) {
          throw new AssertionError(impossible);
        }
      });
      try {
        db.restore(name, backup.toString());
      } finally {
        DiskStorage.clearOpenIndicationActionForTesting();
      }
      assertThat(sawBothPages).as("the last backup unit must precede the check").isTrue();
      try (var session = open(name)) {
        var storage = session.getStorage();
        var restoredTrees = trees(engine(session, MULTI));
        var restoredMain = dataFile(session, MULTI, restoredTrees.getFirst().getFileId());
        var nullKey = dataFile(session, MULTI, restoredTrees.getLast().getFileId());
        assertThat(warnings.messages()).singleElement().asString()
            .contains(restoredMain.nativeName(), MULTI);
        assertRepairBeforeCount(storage, main.name(), nullKey.name());
        assertIndex(session, MULTI, 5, null, List.of(nullRow), 0, 1, 0, 0, 2, 0);
      }
    }
  }

  @Test
  public void coldOpenLogsDamageAndRepairsDecodedZeroInSwitchReadOnlyMode() throws Exception {
    var blank = closeWithBlankSingleFile();
    corruptChecksum(blank.path());
    openManager(ChecksumMode.StoreAndSwitchReadOnlyMode);
    try (var warnings = new RepairWarnings(); var session = openWithReadObserver(DATABASE)) {
      var storage = session.getStorage();
      assertThat(storage.isInError()).isFalse();
      assertThat(warnings.broken())
          .anySatisfy(message -> assertThat(message).contains(blank.name()));
      assertThat(warnings.messages()).singleElement().asString().contains(blank.nativeName(),
          SINGLE);
      assertThat(Files.size(blank.path())).isEqualTo(0);
      assertThat(pageZeroRequests(storage, blank.name())).containsExactly("silentLoadForRead");
    }
  }

  @Test
  public void coldOpenFailsWithoutRemovingDamagedPageInThrowMode() throws Exception {
    var blank = closeWithBlankSingleFile();
    corruptChecksum(blank.path());
    openManager(ChecksumMode.StoreAndThrow);
    try (var warnings = new RepairWarnings()) {
      var failure = assertThrows(RuntimeException.class, () -> openWithReadObserver(DATABASE));
      assertThat(failure).hasStackTraceContaining(blank.name())
          .hasStackTraceContaining("check sum verification failed");
      assertThat(warnings.messages()).isEmpty();
      assertThat(Files.size(blank.path())).isEqualTo(blank.pageSize());
    }
  }

  @Test
  public void restoreDoesNotActivateAfterVerifiedReadLatchesChecksumError() throws Exception {
    createDatabase(DatabaseType.DISK);
    var backup = directory.newFolder().toPath();
    DataFile blank;
    try (var session = open(DATABASE)) {
      createClass(session);
      createSingle(session);
      var disk = (DiskStorage) session.getStorage();
      blank = dataFile(session, SINGLE, trees(engine(session, SINGLE)).getFirst().getFileId());
      writeBlankPage(disk, disk.getWriteCache().fileIdByName(blank.name()), 0);
      disk.fullBackup(backup);
    }
    closeManager();
    openManager(ChecksumMode.StoreAndSwitchReadOnlyMode);
    var target = directory.getRoot().toPath().resolve("brokenRestore");
    var verified = new AtomicBoolean();
    var damagedFile = new AtomicReference<Path>();
    // Drop only the selected file's cache entries. The check must verify disk bytes,
    // not reuse the clean frame that the backup restore just wrote.
    var clearFile = LockFreeReadCache.class.getDeclaredMethod("clearFile",
        long.class, WriteCache.class);
    clearFile.setAccessible(true);
    setReadObserver("brokenRestore", reads -> doAnswer(call -> {
      long id = call.getArgument(0);
      WriteCache writes = call.getArgument(2);
      if (blank.name().equals(writes.fileNameById(id))) {
        assertThat(call.<Boolean>getArgument(3)).isTrue();
        assertThat(verified.compareAndSet(false, true)).isTrue();
        writes.flush(id);
        clearFile.invoke(reads, id, writes);
        var path = target.resolve(writes.nativeFileNameById(id));
        damagedFile.set(path);
        corruptChecksum(path);
      }
      return call.callRealMethod();
    }).when(reads).silentLoadForRead(anyLong(), eq(0), any(), anyBoolean()));
    try (var warnings = new RepairWarnings()) {
      var failure = assertThrows(RuntimeException.class,
          () -> db.restore("brokenRestore", backup.toString()));
      assertThat(verified).isTrue();
      assertThat(warnings.broken())
          .anySatisfy(message -> assertThat(message).contains(blank.name()));
      assertThat(failure).hasStackTraceContaining(blank.name())
          .hasStackTraceContaining("Internal error happened in storage");
      assertThat(warnings.messages()).as("no removal warning or rebuild advice").isEmpty();
      assertThat(Files.size(damagedFile.get())).isEqualTo(blank.pageSize());
      var metadata = new StorageBootstrapMetadata(target, new FeatureFormatIdentity(1));
      var refusal = assertThrows(StorageAdmissionException.class, metadata::readActiveRequired);
      assertThat(refusal.reason()).isEqualTo(StorageAdmissionException.Reason.INTERRUPTED_RESTORE);
    } finally {
      DiskStorage.clearOpenIndicationActionForTesting();
    }
  }

  @Test
  public void purgeFailureAfterCutStopsOpenWithoutWarningAndFreshStorageCanOpen() throws Exception {
    var blank = closeWithBlankSingleFile();
    openManager();
    var cut = new AtomicBoolean();
    setReadObserver(DATABASE, reads -> {
      try {
        doAnswer(call -> {
          long fileId = call.getArgument(0);
          WriteCache writes = call.getArgument(2);
          if (!blank.name().equals(writes.fileNameById(fileId))) {
            return call.callRealMethod();
          }
          var pin = reads.loadForRead(fileId, 0, writes, true);
          try {
            return call.callRealMethod();
          } catch (StorageException failure) {
            assertThat(Files.size(blank.path())).isEqualTo(0);
            cut.set(true);
            throw failure;
          } finally {
            reads.releaseFromRead(pin);
          }
        }).when(reads).shrinkFile(anyLong(), eq(0L), any());
      } catch (IOException impossible) {
        throw new AssertionError(impossible);
      }
    });
    try (var warnings = new RepairWarnings()) {
      var failure = assertThrows(RuntimeException.class, () -> open(DATABASE));
      assertThat(cut).isTrue();
      assertThat(failure)
          .hasStackTraceContaining("The check could not complete page removal for file '"
              + blank.nativeName() + "' of index '" + SINGLE + "'.")
          .hasStackTraceContaining("is used and cannot be removed");
      assertThat(warnings.messages()).isEmpty();
    } finally {
      DiskStorage.clearOpenIndicationActionForTesting();
    }
    closeManager();
    openManager();
    try (var warnings = new RepairWarnings(); var session = open(DATABASE)) {
      assertIndex(session, SINGLE, 5, "value", List.of(), 0, 0, 0, 0);
      assertThat(warnings.messages()).isEmpty();
    }
  }

  @Test
  public void blankRawBucketIsKeptAndFirstRawNullPutUsesItsExistingPage() throws Exception {
    createDatabase(DatabaseType.DISK);
    DataFile bucket;
    try (var session = open(DATABASE)) {
      createClass(session);
      createSingle(session);
      var tree = trees(engine(session, SINGLE)).getFirst();
      bucket = dataFile(session, SINGLE, bucketId(tree));
    }
    closeManager();
    assertThat(Files.size(bucket.path())).isEqualTo(0);
    appendBlankPages(bucket, 1);
    openManager();
    try (var warnings = new RepairWarnings(); var session = open(DATABASE)) {
      assertThat(Files.size(bucket.path())).isEqualTo(bucket.pageSize());
      var tree = trees(engine(session, SINGLE)).getFirst();
      var storage = session.getStorage();
      storage.getAtomicOperationsManager().executeInsideAtomicOperation(op -> {
        assertThat(tree.get(null, op)).isNull();
        assertThat(tree.put(op, null, KEPT)).isTrue();
      });
      storage.getAtomicOperationsManager()
          .executeInsideAtomicOperation(op -> assertThat(tree.get(null, op)).isEqualTo(KEPT));
      assertThat(Files.size(bucket.path())).isEqualTo(bucket.pageSize());
      assertThat(warnings.messages()).isEmpty();
    }
  }

  @Test
  public void backupRestoresPageFreeIndexThenItsFirstEntry() throws Exception {
    createDatabase(DatabaseType.DISK);
    var backup = directory.newFolder().toPath();
    var unchangedIndex = "Extra.unchanged";
    String fullUnit;
    RID row;
    try (var session = open(DATABASE)) {
      createClass(session);
      createSingle(session);
      // This index has no entries in either backup unit.
      session.execute("create class Extra").close();
      session.execute("create property Extra.unchanged STRING").close();
      session.execute("create index Extra.unchanged on Extra (unchanged) NOTUNIQUE").close();
      assertIndex(session, SINGLE, 5, "backed up", List.of(), 0, 0, 0, 0);
      fullUnit = session.getStorage().fullBackup(backup);
    }
    db.restore("restoredEmpty", backup.toString());
    Path emptySingle;
    Path emptyUnchanged;
    try (var restored = open("restoredEmpty")) {
      assertIndex(restored, SINGLE, 5, "backed up", List.of(), 0, 0, 0, 0);
      emptySingle = statisticsFilePath(restored, SINGLE);
      emptyUnchanged = statisticsFilePath(restored, unchangedIndex);
    }
    db.internal.forceDatabaseClose("restoredEmpty");
    assertThat(Files.size(emptySingle)).isZero();
    assertThat(Files.size(emptyUnchanged)).isZero();
    try (var restored = open("restoredEmpty")) {
      assertNewIndexStatistics(restored, SINGLE);
      assertNewIndexStatistics(restored, unchangedIndex);
    }
    try (var session = open(DATABASE)) {
      session.begin();
      row = insert(session, "single", "backed up");
      session.commit();
      assertIndex(session, SINGLE, 5, "backed up", List.of(row), 1, 0, 2, 0);
      // This empty index exists only in the incremental unit, not in the full backup.
      session.execute("create property Extra.value STRING").close();
      session.execute("create index Extra.value on Extra (value) NOTUNIQUE").close();
      assertThat(session.getStorage().backup(backup)).endsWith("-1-" + DATABASE + ".ibu");
      assertThat(backup.resolve(fullUnit)).exists();
    }
    db.restore("restoredFilled", backup.toString());
    Path incrementalOnly;
    Path inBothUnits;
    try (var restored = open("restoredFilled")) {
      assertIndex(restored, SINGLE, 5, "backed up", List.of(row), 1, 0, 2, 0);
      incrementalOnly = statisticsFilePath(restored, "Extra.value");
      inBothUnits = statisticsFilePath(restored, unchangedIndex);
    }
    db.internal.forceDatabaseClose("restoredFilled");
    assertThat(Files.size(incrementalOnly)).isZero();
    assertThat(Files.size(inBothUnits))
        .as("statistics file size for %s after restoring the backup chain", unchangedIndex)
        .isZero();
    try (var restored = open("restoredFilled")) {
      assertNewIndexStatistics(restored, "Extra.value");
      assertNewIndexStatistics(restored, unchangedIndex);
    }
  }

  private static Path statisticsFilePath(DatabaseSessionEmbedded session, String index)
      throws Exception {
    var manager = engine(session, index).getHistogramManager();
    var id = session.getStorage().getWriteCache().fileIdByName(manager.getFullName());
    return dataFile(session, index, id).path();
  }

  private static void assertNewIndexStatistics(DatabaseSessionEmbedded session, String index)
      throws Exception {
    var manager = engine(session, index).getHistogramManager();
    assertThat(manager.getStatistics()).isEqualTo(new IndexStatistics(0, 0, 0));
    assertThat(manager.getHistogram()).isNull();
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

  private record DataFile(String index, String name, Path path, int pageSize) {

    String nativeName() {
      return path.getFileName().toString();
    }
  }

  private static List<DataFile> dataFiles(DatabaseSessionEmbedded session) throws Exception {
    var files = new ArrayList<DataFile>();
    for (var index : List.of(SINGLE, MULTI)) {
      for (var tree : trees(engine(session, index))) {
        files.add(dataFile(session, index, tree.getFileId()));
      }
    }
    return files;
  }

  private static DataFile dataFile(DatabaseSessionEmbedded session, String index, long id) {
    var disk = (DiskStorage) session.getStorage();
    var writes = disk.getWriteCache();
    return new DataFile(index, writes.fileNameById(id),
        disk.getStoragePath().resolve(writes.nativeFileNameById(id)), writes.pageSize());
  }

  private static void setZeroWitness(DataFile file) throws Exception {
    var offset = CellBTreeSingleValueEntryPointV3.class.getDeclaredField("PAGES_SIZE_OFFSET");
    offset.setAccessible(true);
    var page = ByteBuffer.allocate(file.pageSize()).order(ByteOrder.nativeOrder());
    try (var disk = new RandomAccessFile(file.path().toFile(), "rw")) {
      disk.seek(0);
      disk.readFully(page.array());
      assertThat(page.getInt(offset.getInt(null))).isPositive();
      page.putInt(offset.getInt(null), 0);
      stampChecksum(page);
      disk.seek(0);
      disk.write(page.array());
    }
  }

  private static void stampChecksum(ByteBuffer page) {
    page.putLong(0, WOWCache.MAGIC_NUMBER_WITH_CHECKSUM);
    var body = WOWCache.CHECKSUM_OFFSET + Integer.BYTES;
    var crc = new CRC32();
    crc.update(page.array(), body, page.capacity() - body);
    page.putInt(WOWCache.CHECKSUM_OFFSET, (int) crc.getValue());
  }

  private static void appendBlankPages(DataFile file, int pages) throws IOException {
    var page = ByteBuffer.allocate(file.pageSize()).order(ByteOrder.nativeOrder());
    DurablePage.setLogSequenceNumberForPage(page, new LogSequenceNumber(-1, -1));
    stampChecksum(page);
    try (var output = Files.newOutputStream(file.path(), StandardOpenOption.APPEND)) {
      for (int i = 0; i < pages; i++) {
        output.write(page.array());
      }
    }
  }

  private DataFile closeWithBlankSingleFile() throws Exception {
    createDatabase(DatabaseType.DISK);
    DataFile blank;
    try (var session = open(DATABASE)) {
      createClass(session);
      createSingle(session);
      blank = dataFile(session, SINGLE, trees(engine(session, SINGLE)).getFirst().getFileId());
    }
    closeManager();
    assertThat(Files.size(blank.path())).isEqualTo(0);
    appendBlankPages(blank, 1);
    return blank;
  }

  private static void writeBlankPage(DiskStorage disk, long id, int pageIndex) throws IOException {
    var reads = disk.getReadCache();
    var writes = disk.getWriteCache();
    var entry = reads.loadOrAddForWrite(id, pageIndex, writes, true, null);
    try {
      DurablePage.setLogSequenceNumberForPage(entry.getCachePointer().getBuffer(),
          disk.getWALInstance().end());
    } finally {
      reads.releaseFromWrite(entry, writes, true);
    }
    writes.flush(id);
  }

  private static void corruptChecksum(Path path) throws IOException {
    try (var file = new RandomAccessFile(path.toFile(), "rw")) {
      var offset = WOWCache.CHECKSUM_OFFSET;
      file.seek(offset);
      var old = file.readByte();
      file.seek(offset);
      file.writeByte(old ^ 0xff);
    }
  }

  private DatabaseSessionEmbedded reopenWithReadObserver(String name) {
    closeManager();
    openManager();
    return openWithReadObserver(name);
  }

  private DatabaseSessionEmbedded openWithReadObserver(String name) {
    setReadObserver(name, reads -> {
    });
    try {
      return open(name);
    } finally {
      DiskStorage.clearOpenIndicationActionForTesting();
    }
  }

  private void setReadObserver(String name, Consumer<ReadCache> configure) {
    DiskStorage.setOpenIndicationActionForTesting(directory.getRoot().toPath().resolve(name),
        disk -> {
          AbstractStorage storage = disk;
          storage.readCache = spy(storage.readCache);
          configure.accept(storage.readCache);
        });
  }

  private static void assertRepairBeforeCount(AbstractStorage storage, String blank,
      String populated)
      throws IOException {
    var writes = storage.getWriteCache();
    var reads = storage.getReadCache();
    long blankId = writes.fileIdByName(blank);
    long populatedId = writes.fileIdByName(populated);
    var ordered = inOrder(reads);
    ordered.verify(reads).silentLoadForRead(blankId, 0, writes, true);
    ordered.verify(reads).shrinkFile(blankId, 0, writes);
    var calls = mockingDetails(reads).getInvocations();
    var shrink = calls.stream()
        .filter(call -> call.getMethod().getName().equals("shrinkFile")
            && Long.valueOf(blankId).equals(call.getArgument(0)))
        .findFirst().orElseThrow();
    var count = calls.stream()
        .filter(call -> call.getMethod().getName().equals("getCacheEntryOptimistic")
            && Long.valueOf(populatedId).equals(call.getArgument(0))
            && Long.valueOf(0).equals(call.getArgument(1)))
        .findFirst().orElseThrow();
    assertThat(shrink.getSequenceNumber()).as("remove pages before the first count read")
        .isLessThan(count.getSequenceNumber());
  }

  private static List<String> pageZeroRequests(AbstractStorage storage, String file) {
    long id = storage.getWriteCache().fileIdByName(file);
    return mockingDetails(storage.getReadCache()).getInvocations().stream()
        .filter(invocation -> {
          var args = invocation.getArguments();
          var method = invocation.getMethod().getName();
          return args.length >= 2 && Long.valueOf(id).equals(args[0])
              && args[1] instanceof Number number && number.longValue() == 0
              && (method.contains("LoadForRead") || method.contains("loadForRead")
                  || method.equals("getCacheEntryOptimistic"));
        })
        .map(invocation -> invocation.getMethod().getName()).toList();
  }

  private static final class RepairWarnings extends Handler implements AutoCloseable {

    private final Logger logger = Logger.getLogger("");
    private final ConcurrentLinkedQueue<String> messages = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<String> broken = new ConcurrentLinkedQueue<>();

    RepairWarnings() {
      logger.addHandler(this);
    }

    List<String> messages() {
      return List.copyOf(messages);
    }

    List<String> broken() {
      return List.copyOf(broken);
    }

    @Override
    public void publish(LogRecord record) {
      var message = record.getMessage();
      if (record.getLevel() == Level.WARNING
          && (message.contains("Removed all pages") || message.contains("rebuild the index"))) {
        messages.add(message);
      }
      if (record.getLevel() == Level.SEVERE && message.contains("has broken page")) {
        broken.add(message);
      }
    }

    @Override
    public void flush() {
    }

    @Override
    public void close() {
      logger.removeHandler(this);
    }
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
