package com.jetbrains.youtrackdb.internal.core.storage.ridbag.ridbagbtree;

import static com.jetbrains.youtrackdb.internal.core.storage.ridbag.LinkCollectionsBTreeManagerSharedAllocatorTest.allocatorCounter;
import static com.jetbrains.youtrackdb.internal.core.storage.ridbag.ridbagbtree.SharedLinkBagBTreePagelessTest.hasPublishedPages;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBInternalEmbedded;
import com.jetbrains.youtrackdb.internal.core.storage.ChecksumMode;
import com.jetbrains.youtrackdb.internal.core.storage.cache.ReadCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.WOWCache;
import com.jetbrains.youtrackdb.internal.core.storage.disk.DiskStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.StorageBirthTestSupport;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.WalTestUtils;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.base.DurablePage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.LogSequenceNumber;
import com.jetbrains.youtrackdb.internal.core.storage.ridbag.LinkCollectionsBTreeManagerShared;
import com.jetbrains.youtrackdb.internal.core.storage.ridbag.ridbagbtree.SharedLinkBagBTreePagelessTest.AccessProbe;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.zip.CRC32;
import org.apache.commons.configuration2.BaseConfiguration;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class SharedLinkBagBTreeRecoveryTest {

  private static final String NAME = "recovery";
  private static final int SLOT = 9876;
  private static final long MAGIC_NUMBER_WITHOUT_CHECKSUM = 0xEF30BCAFL;
  private static final ChecksumMode DEFAULT_MODE = ChecksumMode.StoreAndSwitchReadOnlyMode;
  private static final EdgeKey KEY = new EdgeKey(7, 3, 1, 0);
  private static final LinkBagValue VALUE = new LinkBagValue(3, 0, 0, false);

  @Rule
  public final TemporaryFolder directory = new TemporaryFolder();

  @Test
  public void dirtyOpenRemovesTwoRawZeroPagesInDefaultChecksumMode() throws Exception {
    assertBlankPagesRemoved(DEFAULT_MODE, Blank.RAW, 2, FirstWrite.LINK);
  }

  @Test
  public void dirtyOpenRemovesTwoStampedBlankPagesInDefaultChecksumMode() throws Exception {
    assertBlankPagesRemoved(DEFAULT_MODE, Blank.CHECKSUMMED, 2, FirstWrite.IDENTIFIER);
  }

  @Test
  public void dirtyOpenRemovesAStampedMetadataPageWithoutARootInStrictChecksumMode()
      throws Exception {
    assertBlankPagesRemoved(ChecksumMode.StoreAndThrow, Blank.NO_CHECKSUM, 1, FirstWrite.LINK);
  }

  @Test
  public void dirtyOpenRemovesTheWholeExtentOfAnInterruptedFirstWrite() throws Exception {
    assertBlankPagesRemoved(DEFAULT_MODE, Blank.CHECKSUMMED, 5, FirstWrite.IDENTIFIER);
  }

  @Test
  public void dirtyOpenRemovesOneRawZeroPageWithoutReadingPastIt() throws Exception {
    assertBlankPagesRemoved(DEFAULT_MODE, Blank.RAW, 1, FirstWrite.LINK);
  }

  @Test
  public void dirtyOpenKeepsAnInitializedRootWithBlankMetadata() throws Exception {
    var fixture = createTree(DEFAULT_MODE, true);
    fixture.writeBlankPages(0, 1, Blank.CHECKSUMMED);
    fixture.assertPagesOnDisk(2);

    withReopenedTree(fixture, (storage, tree) -> fixture.assertPagesOnDisk(2));
  }

  @Test
  public void dirtyOpenKeepsABlankRootAndAppliesTheInitializedMetadataSize() throws Exception {
    var fixture = createTree(DEFAULT_MODE, true);
    fixture.writeBlankPages(1, 2, Blank.CHECKSUMMED);
    fixture.assertPagesOnDisk(3);

    withReopenedTree(fixture, (storage, tree) -> {
      fixture.assertPagesOnDisk(2);
      storage.getAtomicOperationsManager().executeInsideAtomicOperation(
          op -> assertThat(tree.getRidBagIdCounter(op)).isEqualTo(-fixture.linkBagId()));
    });
  }

  @Test
  public void dirtyOpenRemovesOnlyTheTailOfATreeWithLinksAndAnIdentifier() throws Exception {
    var fixture = createTree(DEFAULT_MODE, true);
    fixture.writeBlankPages(2, 1, Blank.CHECKSUMMED);
    fixture.assertPagesOnDisk(3);

    withReopenedTree(fixture, (storage, tree) -> {
      fixture.assertPagesOnDisk(2);
      storage.getAtomicOperationsManager().executeInsideAtomicOperation(op -> {
        assertThat(tree.get(KEY, op)).isEqualTo(VALUE);
        assertThat(tree.getRidBagIdCounter(op)).isEqualTo(-fixture.linkBagId());
      });
    });
  }

  @Test
  public void replayOfCreationAloneKeepsTheTreeWithoutPages() throws Exception {
    assertReplayedTree(null);
  }

  @Test
  public void replayOfFirstLinkRestoresBothPagesAndTheLink() throws Exception {
    assertReplayedTree(FirstWrite.LINK);
  }

  @Test
  public void replayOfFirstIdentifierRestoresBothPagesAndTheCounter() throws Exception {
    assertReplayedTree(FirstWrite.IDENTIFIER);
  }

  private void assertReplayedTree(FirstWrite firstWrite) throws Exception {
    var config = diskConfig(ChecksumMode.StoreAndThrow);
    var root = directory.getRoot().toPath();
    var copyRoot = directory.newFolder().toPath();
    Fixture copy;
    try (var db = (YouTrackDBImpl) YourTracks.instance(root.toString(), config)) {
      createDatabase(db);
      try (var session = (DatabaseSessionEmbedded) db.open(NAME, "admin", "admin")) {
        var storage = (DiskStorage) session.getStorage();
        var sourceDirectory = root.resolve(NAME);
        var copyDirectory = copyRoot.resolve(NAME);
        var pageSize = storage.getWriteCache().pageSize();
        var priorCounter = allocatorCounter(storage);
        var copiedFixture = new Fixture[1];
        WalTestUtils.withWalProtection(session, () -> {
          // Keep the data files from before the selected unit and the log from after it.
          if (firstWrite == null) {
            WalTestUtils.copyDirtyStorage(sourceDirectory, copyDirectory);
          }
          var tree = createComponent(storage);
          var fileName = storage.getWriteCache().nativeFileNameById(tree.getFileId());
          long linkBagId = 0;
          assertThat(Files.size(sourceDirectory.resolve(fileName))).isZero();
          if (firstWrite != null) {
            WalTestUtils.copyDirtyStorage(sourceDirectory, copyDirectory);
            linkBagId = storage.getAtomicOperationsManager().calculateInsideAtomicOperation(op -> {
              if (firstWrite == FirstWrite.LINK) {
                tree.put(op, KEY, VALUE);
                return 0L;
              }
              var pointer = manager(storage).createBTree(SLOT, op, null);
              assertThat(pointer.linkBagId()).isEqualTo(-priorCounter - 1);
              return pointer.linkBagId();
            });
          }
          copiedFixture[0] = new Fixture(config, copyRoot, copyDirectory.resolve(fileName),
              pageSize, linkBagId, priorCounter);
          storage.getWALInstance().flush();
          try (var files = Files.list(sourceDirectory)) {
            for (var file : files.filter(path -> path.toString().endsWith(".wal")).toList()) {
              Files.copy(file, copyDirectory.resolve(file.getFileName()),
                  StandardCopyOption.REPLACE_EXISTING);
            }
          }
        });
        copy = copiedFixture[0];
      }
    }
    if (firstWrite == null) {
      assertThat(copy.file()).doesNotExist();
    } else {
      copy.assertPagesOnDisk(0);
    }
    withReopenedTree(copy, (storage, tree) -> {
      if (firstWrite == null) {
        copy.assertPagesOnDisk(0);
        assertEmptyWithoutPageRequests(storage, tree);
        copy.assertPagesOnDisk(0);
      } else {
        copy.assertPagesOnDisk(2);
        assertTreeContents(storage, tree, firstWrite == FirstWrite.LINK ? VALUE : null,
            firstWrite == FirstWrite.IDENTIFIER ? -copy.linkBagId() : 0);
        copy.assertPagesOnDisk(2);
      }
    });
  }

  @Test
  public void cleanReopenKeepsTheTreeWithoutPagesAndAcceptsItsFirstWrite() throws Exception {
    var fixture = createTree(ChecksumMode.StoreAndThrow, false);
    fixture.assertPagesOnDisk(0);
    try (var db =
        (YouTrackDBImpl) YourTracks.instance(fixture.root().toString(), fixture.config());
        var session = db.open(NAME, "admin", "admin")) {
      var storage = session.getStorage();
      assertThat(storage.wereDataRestoredAfterOpen()).isFalse();
      var tree = loadedTree(storage);
      fixture.assertPagesOnDisk(0);
      assertEmptyWithoutPageRequests(storage, tree);
      fixture.assertPagesOnDisk(0);
      var linkBagId = writeLinkAndIdentifier(storage, tree, fixture.allocatorCounter());
      assertTreeContents(storage, tree, VALUE, -linkBagId);
    }
    fixture.assertPagesOnDisk(2);
  }

  @Test
  public void cleanReopenRetainsAnInitializedTreeAndItsCounter() throws Exception {
    var fixture = createTree(ChecksumMode.StoreAndThrow, true);
    fixture.assertPagesOnDisk(2);
    try (var db =
        (YouTrackDBImpl) YourTracks.instance(fixture.root().toString(), fixture.config());
        var session = db.open(NAME, "admin", "admin")) {
      var storage = session.getStorage();
      assertThat(storage.wereDataRestoredAfterOpen()).isFalse();
      fixture.assertPagesOnDisk(2);
      assertTreeContents(storage, loadedTree(storage), VALUE, -fixture.linkBagId());
      fixture.assertPagesOnDisk(2);
    }
  }

  @Test
  public void fullBackupRestoresATreeWithoutPagesAndItAcceptsItsFirstLink() throws Exception {
    assertBackupOfPagelessTree(false);
  }

  @Test
  public void incrementalBackupRestoresTheFirstLinkAndIdentifierAfterAnEmptyFullBackup()
      throws Exception {
    assertBackupOfPagelessTree(true);
  }

  private void assertBackupOfPagelessTree(boolean incremental) throws Exception {
    var fixture = createTree(ChecksumMode.StoreAndThrow, false);
    var backup = directory.newFolder().toPath();
    var target = "restored";
    try (var db =
        (YouTrackDBImpl) YourTracks.instance(fixture.root().toString(), fixture.config())) {
      long linkBagId = 0;
      try (var source = db.open(NAME, "admin", "admin")) {
        var storage = source.getStorage();
        fixture.assertPagesOnDisk(0);
        assertThat(storage.fullBackup(backup)).isNotNull();
        fixture.assertPagesOnDisk(0);
        if (incremental) {
          var tree = loadedTree(storage);
          linkBagId = writeLinkAndIdentifier(storage, tree, fixture.allocatorCounter());
          storage.getWriteCache().flush(tree.getFileId());
          fixture.assertPagesOnDisk(2);
          assertThat(storage.backup(backup)).isNotNull();
          fixture.assertPagesOnDisk(2);
        }
      }
      ((YouTrackDBInternalEmbedded) db.internal).restore(target, backup.toString(), null, null);
      var restored = fixture.forDatabase(target);
      restored.assertPagesOnDisk(incremental ? 2 : 0);
      try (var session = db.open(target, "admin", "admin")) {
        var storage = session.getStorage();
        var tree = loadedTree(storage);
        if (!incremental) {
          assertEmptyWithoutPageRequests(storage, tree);
          restored.assertPagesOnDisk(0);
          linkBagId = writeLinkAndIdentifier(storage, tree, fixture.allocatorCounter());
          storage.getWriteCache().flush(tree.getFileId());
        }
        assertTreeContents(storage, tree, VALUE, -linkBagId);
        restored.assertPagesOnDisk(2);
      }
    }
  }

  @Test
  public void reusingADeletedSlotAfterCloseCreatesAnEmptyTwoPageTree() throws Exception {
    var fixture = createTree(ChecksumMode.StoreAndThrow, true);
    fixture.assertPagesOnDisk(2);
    try (var db =
        (YouTrackDBImpl) YourTracks.instance(fixture.root().toString(), fixture.config());
        var session = db.open(NAME, "admin", "admin")) {
      var storage = session.getStorage();
      assertTreeContents(storage, loadedTree(storage), VALUE, -fixture.linkBagId());
      deleteComponent(storage);
      assertThat(fixture.file()).doesNotExist();
    }
    assertThat(fixture.file()).doesNotExist();
    try (var db =
        (YouTrackDBImpl) YourTracks.instance(fixture.root().toString(), fixture.config());
        var session = db.open(NAME, "admin", "admin")) {
      var storage = session.getStorage();
      var replacement = createComponent(storage);
      storage.getWriteCache().flush(replacement.getFileId());
      fixture.assertPagesOnDisk(2);
      assertTreeContents(storage, replacement, null, 0);
      fixture.assertPagesOnDisk(2);
    }
  }

  @Test
  public void incrementalRestoreOfAReusedSlotKeepsOnlyTheReplacementTree() throws Exception {
    var fixture = createTree(ChecksumMode.StoreAndThrow, true);
    var backup = directory.newFolder().toPath();
    var target = "restored";
    try (var db =
        (YouTrackDBImpl) YourTracks.instance(fixture.root().toString(), fixture.config())) {
      try (var source = db.open(NAME, "admin", "admin")) {
        var storage = source.getStorage();
        fixture.assertPagesOnDisk(2);
        assertTreeContents(storage, loadedTree(storage), VALUE, -fixture.linkBagId());
        assertThat(storage.fullBackup(backup)).isNotNull();
        fixture.assertPagesOnDisk(2);
        deleteComponent(storage);
        assertThat(fixture.file()).doesNotExist();
        var replacement = createComponent(storage);
        storage.getWriteCache().flush(replacement.getFileId());
        fixture.assertPagesOnDisk(2);
        assertTreeContents(storage, replacement, null, 0);
        assertThat(storage.backup(backup)).isNotNull();
        fixture.assertPagesOnDisk(2);
      }
      ((YouTrackDBInternalEmbedded) db.internal).restore(target, backup.toString(), null, null);
      var restored = fixture.forDatabase(target);
      restored.assertPagesOnDisk(2);
      try (var session = db.open(target, "admin", "admin")) {
        var storage = session.getStorage();
        assertTreeContents(storage, loadedTree(storage), null, 0);
        restored.assertPagesOnDisk(2);
      }
    }
  }

  @Test
  public void fullRestoreRemovesStampedBlankPagesAndAllowsTheFirstWrite() throws Exception {
    var fixture = createTree(ChecksumMode.StoreAndThrow, false);
    fixture.writeBlankPages(0, 2, Blank.CHECKSUMMED);
    var backup = directory.newFolder().toPath();
    var target = "restored";
    try (var db =
        (YouTrackDBImpl) YourTracks.instance(fixture.root().toString(), fixture.config())) {
      try (var source = db.open(NAME, "admin", "admin")) {
        var storage = source.getStorage();
        assertThat(storage.wereDataRestoredAfterOpen()).isFalse();
        fixture.assertPagesOnDisk(2);
        assertThat(storage.fullBackup(backup)).isNotNull();
        fixture.assertPagesOnDisk(2);
      }
      ((YouTrackDBInternalEmbedded) db.internal).restore(target, backup.toString(), null, null);
      var restored = fixture.forDatabase(target);
      assertThat(Files.size(restored.file())).as("file size after restore").isZero();
      try (var session = db.open(target, "admin", "admin")) {
        var storage = session.getStorage();
        var tree = loadedTree(storage);
        assertEmptyWithoutPageRequests(storage, tree);
        restored.assertPagesOnDisk(0);
        var linkBagId = writeLinkAndIdentifier(storage, tree, fixture.allocatorCounter());
        storage.getWriteCache().flush(tree.getFileId());
        assertTreeContents(storage, tree, VALUE, -linkBagId);
        restored.assertPagesOnDisk(2);
      }
    }
  }

  @Test
  public void recoveryKeepsRawZeroPagesAndPageKnowledgeWhileStorageIsOpen() throws Exception {
    // Skip checksum verification so the disk cache returns the raw zero pages.
    var fixture = createTree(ChecksumMode.Store, false);
    fixture.writeBlankPages(0, 2, Blank.RAW);
    try (var db =
        (YouTrackDBImpl) YourTracks.instance(fixture.root().toString(), fixture.config());
        var session = db.open(NAME, "admin", "admin")) {
      var storage = session.getStorage();
      assertThat(storage.getStatus()).isEqualTo(AbstractStorage.STATUS.OPEN);
      assertThat(storage.wereDataRestoredAfterOpen()).isFalse();
      var tree = loadedTree(storage);
      fixture.assertPagesOnDisk(2);
      assertThat(hasPublishedPages(tree)).isTrue();

      storage.getAtomicOperationsManager().executeInsideAtomicOperation(
          op -> tree.verifyAndTruncateOrphans(op, storage.getReadCache(), storage.getWriteCache()));

      assertThat(Files.size(fixture.file())).as("raw zero pages while open")
          .isEqualTo(2L * fixture.pageSize());
      assertThat(hasPublishedPages(tree)).isTrue();
    }
  }

  @Test
  public void recoveryClearsPageKnowledgeWhenShrinkThrows() throws Exception {
    var fixture = createTree(ChecksumMode.StoreAndThrow, false);
    fixture.writeBlankPages(0, 2, Blank.CHECKSUMMED);
    try (var db =
        (YouTrackDBImpl) YourTracks.instance(fixture.root().toString(), fixture.config());
        var session = db.open(NAME, "admin", "admin")) {
      var storage = session.getStorage();
      var tree = loadedTree(storage);
      assertThat(hasPublishedPages(tree)).isTrue();
      fixture.assertPagesOnDisk(2);

      var cache = storage.getReadCache();
      var writeCache = storage.getWriteCache();
      var failingCache = mock(ReadCache.class, delegatesTo(cache));
      var failure = new IOException("Could not finish shrinking link bag file");
      doAnswer(call -> {
        // Model a shrink that has already made the reported extent zero when it fails.
        cache.shrinkFile(tree.getFileId(), 0, writeCache);
        throw failure;
      }).when(failingCache).shrinkFile(tree.getFileId(), 0, writeCache);

      storage.getAtomicOperationsManager()
          .executeInsideAtomicOperation(op -> assertThatThrownBy(
              () -> tree.verifyAndTruncateOrphans(op, failingCache, writeCache))
              .isSameAs(failure));

      fixture.assertPagesOnDisk(0);
      assertThat(hasPublishedPages(tree)).as("page knowledge after shrink failure").isFalse();
      assertEmptyWithoutPageRequests(storage, tree);
      fixture.assertPagesOnDisk(0);
    }
  }

  @Test
  public void recoveryPassRemovesStampedBlankPagesWhileStorageIsOpen() throws Exception {
    var fixture = createTree(ChecksumMode.StoreAndThrow, false);
    fixture.writeBlankPages(0, 2, Blank.CHECKSUMMED);
    fixture.assertPagesOnDisk(2);
    try (var db =
        (YouTrackDBImpl) YourTracks.instance(fixture.root().toString(), fixture.config());
        var session = db.open(NAME, "admin", "admin")) {
      var storage = session.getStorage();
      assertThat(storage.getStatus()).isEqualTo(AbstractStorage.STATUS.OPEN);
      assertThat(storage.wereDataRestoredAfterOpen()).isFalse();
      var tree = loadedTree(storage);
      fixture.assertPagesOnDisk(2);
      storage.getAtomicOperationsManager().executeInsideAtomicOperation(
          op -> tree.verifyAndTruncateOrphans(op, storage.getReadCache(), storage.getWriteCache()));
      fixture.assertPagesOnDisk(0);
      assertEmptyWithoutPageRequests(storage, tree);
      fixture.assertPagesOnDisk(0);
    }
  }

  @Test
  public void recoveryRemovesBlankPagesStampedByTheEncryptedDiskCache() throws Exception {
    var config = diskConfig(DEFAULT_MODE);
    config.setProperty(GlobalConfiguration.STORAGE_ENCRYPTION_KEY.getKey(),
        "QUJDREVGR0hJSktMTU5PUA==");
    var fixture = createTree(config, false);
    fixture.assertPagesOnDisk(0);
    try (var db =
        (YouTrackDBImpl) YourTracks.instance(fixture.root().toString(), fixture.config());
        var session = db.open(NAME, "admin", "admin")) {
      var storage = session.getStorage();
      var cache = storage.getWriteCache();
      var id = loadedTree(storage).getFileId();
      // Extend the file without recording tree changes. The cache stamps the blank pages.
      cache.loadOrAdd(id, 0, true).decrementReadersReferrer();
      cache.loadOrAdd(id, 1, true).decrementReadersReferrer();
      cache.flush(id);
      fixture.assertPagesOnDisk(2);
    }
    fixture.assertPagesOnDisk(2);
    withReopenedTree(fixture, (storage, tree) -> {
      fixture.assertPagesOnDisk(0);
      assertEmptyWithoutPageRequests(storage, tree);
      fixture.assertPagesOnDisk(0);
    });
  }

  @Test
  public void recoveryKeepsANonblankRootEvenWhenItsLogPositionIsUnset() throws Exception {
    var fixture = createTree(DEFAULT_MODE, true);
    fixture.assertPagesOnDisk(2);
    fixture.writeBlankPages(0, 1, Blank.CHECKSUMMED);
    try (var file = new RandomAccessFile(fixture.file().toFile(), "rw")) {
      var page = ByteBuffer.allocate(fixture.pageSize()).order(ByteOrder.nativeOrder());
      file.seek(fixture.pageSize());
      file.readFully(page.array());
      // Leave the initialized root bytes in place under a valid blank-page header.
      stampBlankChecksumHeader(page);
      file.seek(fixture.pageSize());
      file.write(page.array());
    }
    fixture.assertPagesOnDisk(2);
    withReopenedTree(fixture, (storage, tree) -> fixture.assertPagesOnDisk(2));
  }

  @Test
  public void recoveryDoesNotShrinkWhenTheRootReadReturnsNoPage() throws Exception {
    var fixture = createTree(DEFAULT_MODE, false);
    fixture.writeBlankPages(0, 2, Blank.CHECKSUMMED);
    fixture.assertPagesOnDisk(2);
    try (var db =
        (YouTrackDBImpl) YourTracks.instance(fixture.root().toString(), fixture.config());
        var session = db.open(NAME, "admin", "admin")) {
      var storage = session.getStorage();
      var tree = loadedTree(storage);
      storage.getAtomicOperationsManager().executeInsideAtomicOperation(op -> {
        var delegate = delegatesTo(op);
        var missingRoot = mock(AtomicOperation.class, call -> {
          if (call.getMethod().getName().equals("loadPageForRead")
              && (long) call.getArgument(1) == 1) {
            return null;
          }
          return delegate.answer(call);
        });
        assertThatThrownBy(() -> tree.verifyAndTruncateOrphans(missingRoot, storage.getReadCache(),
            storage.getWriteCache()))
            .isInstanceOf(IOException.class).hasMessageContaining("Could not read page 1");
      });
      fixture.assertPagesOnDisk(2);
    }
  }

  private static void deleteComponent(AbstractStorage storage) throws IOException {
    storage.getAtomicOperationsManager().executeInsideAtomicOperation(
        op -> manager(storage).deleteComponentByCollectionId(op, SLOT));
  }

  private static SharedLinkBagBTree createComponent(AbstractStorage storage) throws IOException {
    return storage.getAtomicOperationsManager().calculateInsideAtomicOperation(op -> {
      var manager = manager(storage);
      manager.createComponent(op, SLOT);
      return manager.getComponentByCollectionId(SLOT, op);
    });
  }

  private static SharedLinkBagBTree loadedTree(AbstractStorage storage) throws IOException {
    return storage.getAtomicOperationsManager().calculateInsideAtomicOperation(
        op -> manager(storage).getComponentByCollectionId(SLOT, op));
  }

  private static long writeLinkAndIdentifier(AbstractStorage storage, SharedLinkBagBTree tree,
      long baseline) throws IOException {
    return storage.getAtomicOperationsManager().calculateInsideAtomicOperation(op -> {
      tree.put(op, KEY, VALUE);
      var pointer = manager(storage).createBTree(SLOT, op, null);
      assertThat(pointer.linkBagId()).isEqualTo(-(baseline + 1));
      return pointer.linkBagId();
    });
  }

  private static void assertTreeContents(AbstractStorage storage, SharedLinkBagBTree tree,
      LinkBagValue value, long counter) throws IOException {
    storage.getAtomicOperationsManager().executeInsideAtomicOperation(op -> {
      assertThat(tree.get(KEY, op)).isEqualTo(value);
      assertThat(tree.getRidBagIdCounter(op)).isEqualTo(counter);
    });
  }

  private static void assertEmptyWithoutPageRequests(AbstractStorage storage,
      SharedLinkBagBTree tree) throws Exception {
    var probe = new AccessProbe(storage, tree);
    storage.getAtomicOperationsManager().executeInsideAtomicOperation(operation -> {
      var op = probe.observe(operation);
      assertThat(tree.get(KEY, op)).isNull();
      assertThat(tree.getRidBagIdCounter(op)).isZero();
      probe.assertAccess(2);
    });
  }

  private void assertBlankPagesRemoved(ChecksumMode mode, Blank blank, int pages,
      FirstWrite firstWrite) throws Exception {
    var fixture = createTree(mode, false);
    fixture.writeBlankPages(0, pages, blank);
    fixture.assertPagesOnDisk(pages);

    withReopenedTree(fixture, (storage, tree) -> {
      assertThat(Files.size(fixture.file())).as("file size is zero after recovery").isZero();
      assertEmptyWithoutPageRequests(storage, tree);
      fixture.assertPagesOnDisk(0);

      var operations = storage.getAtomicOperationsManager();
      var linkBagId = operations.calculateInsideAtomicOperation(op -> {
        if (firstWrite == FirstWrite.LINK) {
          tree.put(op, KEY, VALUE);
          return 0L;
        }
        var pointer = manager(storage).createBTree(SLOT, op, null);
        assertThat(pointer.linkBagId()).isEqualTo(-fixture.allocatorCounter() - 1);
        return pointer.linkBagId();
      });
      operations.executeInsideAtomicOperation(op -> {
        if (firstWrite == FirstWrite.LINK) {
          assertThat(tree.get(KEY, op)).isEqualTo(VALUE);
          assertThat(tree.getRidBagIdCounter(op)).isZero();
        } else {
          assertThat(tree.get(KEY, op)).isNull();
          assertThat(tree.getRidBagIdCounter(op)).isEqualTo(-linkBagId);
        }
      });
      storage.getWriteCache().flush(tree.getFileId());
      fixture.assertPagesOnDisk(2);
    });
  }

  private static BaseConfiguration diskConfig(ChecksumMode mode) {
    var config = new BaseConfiguration();
    config.setProperty(GlobalConfiguration.STORAGE_CHECKSUM_MODE.getKey(), mode.name());
    config.setProperty(GlobalConfiguration.STORAGE_USE_DOUBLE_WRITE_LOG.getKey(), false);
    return config;
  }

  private static void createDatabase(YouTrackDBImpl db) throws Exception {
    try (var ignored =
        StorageBirthTestSupport.selectBirthFormat(db, NAME, StorageFormat.LAYOUT_29)) {
      db.create(NAME, DatabaseType.DISK, "admin", "admin", "admin");
    }
  }

  private Fixture createTree(ChecksumMode mode, boolean initialized) throws Exception {
    return createTree(diskConfig(mode), initialized);
  }

  private Fixture createTree(BaseConfiguration config, boolean initialized) throws Exception {
    var root = directory.getRoot().toPath();
    Fixture fixture;
    try (var db = (YouTrackDBImpl) YourTracks.instance(root.toString(), config)) {
      createDatabase(db);
      try (var session = db.open(NAME, "admin", "admin")) {
        var storage = session.getStorage();
        var priorCounter = allocatorCounter(storage);
        var allocation = storage.getAtomicOperationsManager().calculateInsideAtomicOperation(op -> {
          var manager = manager(storage);
          manager.createComponent(op, SLOT);
          var created = manager.getComponentByCollectionId(SLOT, op);
          if (initialized) {
            created.put(op, KEY, VALUE);
            var pointer = manager.createBTree(SLOT, op, null);
            assertThat(pointer.linkBagId()).isEqualTo(-priorCounter - 1);
            return new TreeAllocation(created, pointer.linkBagId());
          }
          return new TreeAllocation(created, 0);
        });
        var cache = storage.getWriteCache();
        var fileName = cache.nativeFileNameById(allocation.tree().getFileId());
        var file = root.resolve(NAME).resolve(fileName);
        fixture = new Fixture(config, root, file, cache.pageSize(), allocation.linkBagId(),
            priorCounter);
      }
    }
    fixture.assertPagesOnDisk(initialized ? 2 : 0);
    return fixture;
  }

  private void withReopenedTree(Fixture fixture, ReopenedTree assertions) throws Exception {
    // Force recovery without leaving cached pages or a pending unit to replay.
    var storagePath = fixture.root().resolve(NAME);
    Files.deleteIfExists(storagePath.resolve("dirty.fl"));
    Files.deleteIfExists(storagePath.resolve("dirty.flb"));
    try (var db = (YouTrackDBImpl) YourTracks.instance(fixture.root().toString(), fixture.config());
        var session = db.open(NAME, "admin", "admin")) {
      var storage = session.getStorage();
      storage.checkErrorState();
      assertThat(storage.wereDataRestoredAfterOpen()).isTrue();
      var tree = storage.getAtomicOperationsManager().calculateInsideAtomicOperation(
          op -> manager(storage).getComponentByCollectionId(SLOT, op));
      assertions.check(storage, tree);
    }
  }

  private static LinkCollectionsBTreeManagerShared manager(AbstractStorage storage) {
    return (LinkCollectionsBTreeManagerShared) storage.getLinkCollectionsBtreeCollectionManager();
  }

  private enum Blank {
    RAW, CHECKSUMMED, NO_CHECKSUM
  }

  private enum FirstWrite {
    LINK, IDENTIFIER
  }

  @FunctionalInterface
  private interface ReopenedTree {
    void check(AbstractStorage storage, SharedLinkBagBTree tree) throws Exception;
  }

  private static void stampBlankChecksumHeader(ByteBuffer page) {
    DurablePage.setLogSequenceNumberForPage(page, new LogSequenceNumber(-1, -1));
    var crc = new CRC32();
    crc.update(page.duplicate().position(DurablePage.WAL_SEGMENT_OFFSET));
    page.putInt(WOWCache.CHECKSUM_OFFSET, (int) crc.getValue());
    page.putLong(DurablePage.MAGIC_NUMBER_OFFSET, WOWCache.MAGIC_NUMBER_WITH_CHECKSUM);
  }

  private record TreeAllocation(SharedLinkBagBTree tree, long linkBagId) {
  }

  private record Fixture(BaseConfiguration config, Path root, Path file, int pageSize,
      long linkBagId, long allocatorCounter) {

    Fixture forDatabase(String database) {
      return new Fixture(config, root, root.resolve(database).resolve(file.getFileName()),
          pageSize, linkBagId, allocatorCounter);
    }

    void assertPagesOnDisk(int pages) throws IOException {
      assertThat(Files.size(file)).isEqualTo((long) pages * pageSize);
    }

    void writeBlankPages(int start, int count, Blank blank) throws IOException {
      var page = ByteBuffer.allocate(pageSize).order(ByteOrder.nativeOrder());
      if (blank != Blank.RAW) {
        // Match the blank page header written when the disk cache extends a file.
        if (blank == Blank.CHECKSUMMED) {
          stampBlankChecksumHeader(page);
        } else {
          DurablePage.setLogSequenceNumberForPage(page, new LogSequenceNumber(-1, -1));
          page.putLong(DurablePage.MAGIC_NUMBER_OFFSET, MAGIC_NUMBER_WITHOUT_CHECKSUM);
        }
      }
      try (var data = new RandomAccessFile(file.toFile(), "rw")) {
        data.seek((long) start * pageSize);
        for (int i = 0; i < count; i++) {
          data.write(page.array());
        }
      }
    }
  }
}
