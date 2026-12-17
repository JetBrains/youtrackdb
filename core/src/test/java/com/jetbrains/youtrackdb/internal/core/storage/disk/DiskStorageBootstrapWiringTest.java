package com.jetbrains.youtrackdb.internal.core.storage.disk;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeFalse;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.SequentialTest;
import com.jetbrains.youtrackdb.internal.common.collection.closabledictionary.ClosableLinkedContainer;
import com.jetbrains.youtrackdb.internal.common.io.FileUtils;
import com.jetbrains.youtrackdb.internal.common.io.IOUtils;
import com.jetbrains.youtrackdb.internal.common.util.RawPairLongObject;
import com.jetbrains.youtrackdb.internal.core.YouTrackDBConstants;
import com.jetbrains.youtrackdb.internal.core.YouTrackDBEnginesManager;
import com.jetbrains.youtrackdb.internal.core.config.ContextConfiguration;
import com.jetbrains.youtrackdb.internal.core.config.YouTrackDBConfig;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBInternalEmbedded;
import com.jetbrains.youtrackdb.internal.core.engine.local.EngineLocalPaginated;
import com.jetbrains.youtrackdb.internal.core.exception.StorageException;
import com.jetbrains.youtrackdb.internal.core.index.Index;
import com.jetbrains.youtrackdb.internal.core.index.lifecycle.IndexBuildState;
import com.jetbrains.youtrackdb.internal.core.index.lifecycle.IndexLifecycle;
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl;
import com.jetbrains.youtrackdb.internal.core.storage.cache.ReadCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.ChangedPageTrackerCheckpointTest;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.PeriodicFlushTask;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.WOWCache;
import com.jetbrains.youtrackdb.internal.core.storage.collection.v2.PaginatedCollectionV2;
import com.jetbrains.youtrackdb.internal.core.storage.fs.AsyncFile;
import com.jetbrains.youtrackdb.internal.core.storage.fs.File;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.StorageBirthTestSupport;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.BootstrapMetadataTestSupport;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.FeatureFormatIdentity;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.LogicalSequenceFloor;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageBootstrapMetadata;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageIdentity;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageLineageIdentity;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageStartupMetadata;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.WriteAheadLog;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.cas.CASDiskWriteAheadLog;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.cas.WALFile;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousFileChannel;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.apache.commons.configuration2.BaseConfiguration;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.experimental.categories.Category;

/** Covers disk storage bootstrap creation and open wiring. */
public class DiskStorageBootstrapWiringTest {

  private static final String DATABASE = "bootstrapWiring";
  private static final String RESTORED_DATABASE = "bootstrapWiringRestored";
  private static final String DIRTY_DATABASE = "bootstrapWiringDirty";
  private static final String CRASH_CHILD_ARGUMENT = "restore-and-halt";
  private static final String BIRTH_CHILD_ARGUMENT = "birth-and-halt";
  private static final String DIRTY_CHILD_ARGUMENT = "commit-and-halt";
  private static final String COMMIT_RACE_CHILD_ARGUMENT = "commit-race-and-halt";
  private static final String DIRTY_CLASS = "DirtyWork";
  private static final String RECOVERY_CHILD_ARGUMENT = "recovery-commit-and-halt";

  /**
   * Commit count before the child reports its high-water mark. The count keeps that mark far above
   * the identifiers one open consumes, so a reopen without recovery cannot reach it.
   */
  private static final int DIRTY_COMMITS_BEFORE_REPORT = 1_000;

  /** Commit count after the report, so recovered evidence exceeds the reported mark. */
  private static final int DIRTY_COMMITS_AFTER_REPORT = 25;

  private static final long RAISED_FLOOR_DISTANCE = 1_000_000;
  private static final String ADMIN = "admin";

  private Path directory;

  @Before
  public void createDirectory() throws Exception {
    directory = Files.createTempDirectory("disk-bootstrap-wiring-");
  }

  @After
  public void deleteDirectory() {
    FileUtils.deleteRecursively(directory.toFile());
  }

  /** A rejected clean open changes no file and creates no log or cache file. */
  @Test
  public void mismatchedPageSizeRejectsCleanOpenWithoutFileChanges() throws Exception {
    try (var ignored = createDatabase()) {
      // Keep a clean image for admission.
    }
    rejectPageSizeOpenWithoutChanges(DATABASE, false);
  }

  /** A dirty image must fail admission before recovery changes any file. */
  @Test
  public void mismatchedPageSizeRejectsDirtyOpenWithoutFileChanges() throws Exception {
    var handshake = directory.resolve("page-size-dirty.txt");
    runCrashChild(DIRTY_CHILD_ARGUMENT, handshake);
    // Read the durable marker without opening or repairing the rejected image.
    var startup = Files.readAllBytes(directory.resolve(DIRTY_DATABASE).resolve("dirty.fl"));
    assertTrue("the child must leave the durable dirty marker set", startup[12] != 0);
    long reportedMark = Long.parseLong(Files.readString(handshake).trim());
    assertTrue("flushed commits must exceed the checkpoint floor",
        reportedMark > dirtyAuthority().readActiveRequired().sequenceFloor().highestIssued());
    rejectPageSizeOpenWithoutChanges(DIRTY_DATABASE, false);
  }

  /** An old record assumes eight and is admitted only by an eight-KB process. */
  @Test
  public void legacyPageSizeAdmissionUsesEightWithoutUpgradingRecord() throws Exception {
    try (var ignored = createDatabase()) {
      // Replace the authority encoding only, not the data.
    }
    rewriteAuthorityPageSize(DATABASE, 0);
    if (com.jetbrains.youtrackdb.api.config.GlobalConfiguration.DISK_CACHE_PAGE_SIZE
        .getValueAsInteger() == 8) {
      try (var manager = openManager();
          var ignored = manager.open(DATABASE, ADMIN, ADMIN)) {
        // The data uses the assumed size in this process.
      }
      try (var paths = Files.list(directory.resolve(DATABASE))) {
        for (var path : paths.filter(p -> p.toString().endsWith(".bsm")).toList()) {
          assertEquals(1, java.nio.ByteBuffer.wrap(Files.readAllBytes(path)).getInt(8));
        }
      }
    } else {
      rejectPageSizeOpenWithoutChanges(DATABASE, true);
    }
  }

  /** Per-database overrides fail both create and open before changing any existing file. */
  @Test
  public void perDatabasePageSizeOverridesRejectCreateAndOpenWithoutChanges() throws Exception {
    AbstractStorage storage;
    try (var manager = createDatabase();
        var session = manager.open(DATABASE, ADMIN, ADMIN)) {
      storage = (AbstractStorage) session.getStorage();
    }
    var config = new com.jetbrains.youtrackdb.internal.core.config.ContextConfiguration();
    var setting = com.jetbrains.youtrackdb.api.config.GlobalConfiguration.DISK_CACHE_PAGE_SIZE;
    config.setValue(setting, setting.getValueAsInteger() == 4 ? 8 : 4);
    var before = storageFiles(DATABASE);
    var openFailure = assertThrows(RuntimeException.class, () -> storage.open(config));
    assertConfigurationFailure(openFailure, setting.getValueAsInteger(),
        setting.getValueAsInteger() == 4 ? 8 : 4);
    assertFilesEqual(before, storageFiles(DATABASE));
    var createFailure = assertThrows(RuntimeException.class, () -> storage.create(config));
    assertConfigurationFailure(createFailure, setting.getValueAsInteger(),
        setting.getValueAsInteger() == 4 ? 8 : 4);
    assertFilesEqual(before, storageFiles(DATABASE));
  }

  /** Changing the global setting later fails before an existing image can change. */
  @Category(SequentialTest.class)
  @Test
  public void laterPageSizeChangeRejectsOpenWithoutChanges() throws Exception {
    AbstractStorage storage;
    try (var manager = createDatabase();
        var session = manager.open(DATABASE, ADMIN, ADMIN)) {
      storage = (AbstractStorage) session.getStorage();
    }
    var setting = com.jetbrains.youtrackdb.api.config.GlobalConfiguration.DISK_CACHE_PAGE_SIZE;
    int original = setting.getValueAsInteger();
    var before = storageFiles(DATABASE);
    try {
      setting.setValue(original == 4 ? 8 : 4);
      var failure = assertThrows(RuntimeException.class,
          () -> storage
              .open(new com.jetbrains.youtrackdb.internal.core.config.ContextConfiguration()));
      assertConfigurationFailure(failure, original, original == 4 ? 8 : 4);
    } finally {
      setting.setValue(original);
    }
    assertFilesEqual(before, storageFiles(DATABASE));
  }

  /** A rejected fresh create leaves an empty directory, with no identity or content files. */
  @Test
  public void perDatabasePageSizeOverrideRejectsFreshCreateWithoutFiles() throws Exception {
    var path = directory.resolve(DATABASE);
    assertFalse(Files.exists(path));
    try (var manager = openManager()) {
      var storage = new DiskStorage(DATABASE, path.toString(), 1, null, null, 0, 0,
          (YouTrackDBInternalEmbedded) manager.internal);
      var setting = com.jetbrains.youtrackdb.api.config.GlobalConfiguration.DISK_CACHE_PAGE_SIZE;
      int process = setting.getValueAsInteger();
      int configured = process == 4 ? 8 : 4;
      var config = new com.jetbrains.youtrackdb.internal.core.config.ContextConfiguration();
      config.setValue(setting, configured);
      var failure = assertThrows(RuntimeException.class, () -> storage.create(config));
      assertConfigurationFailure(failure, process, configured);
      assertTrue(Files.isDirectory(path));
      try (var files = Files.list(path)) {
        assertEquals(java.util.Set.of(),
            files.map(p -> p.getFileName().toString())
                .collect(java.util.stream.Collectors.toSet()));
      }
    }
  }

  private static void assertConfigurationFailure(Throwable failure, int process, int configured) {
    var message = failure.getMessage();
    assertTrue(message, message.contains(process + " KB"));
    assertTrue(message, message.contains("youtrackdb.storage.diskCache.pageSize"));
    if (message.contains("configuration passed for this database")) {
      assertTrue(message, message.contains("to " + configured + " KB"));
      assertTrue(message, message.contains("The process page size is " + process + " KB"));
      assertTrue(message, message.contains("database configuration or the instance configuration"));
      assertTrue(message, message.contains("Remove that value from the configuration"));
      assertTrue(message, message.contains("or set it to the process page size"));
    } else {
      assertTrue(message, message.contains("Configured page size is " + configured + " KB"));
      assertTrue(message, message.contains("changed after the process fixed"));
      assertTrue(message, message.contains("Restart the process"));
    }
  }

  private void rejectPageSizeOpenWithoutChanges(String database, boolean legacy) throws Exception {
    if (!legacy) {
      int configured = com.jetbrains.youtrackdb.api.config.GlobalConfiguration.DISK_CACHE_PAGE_SIZE
          .getValueAsInteger();
      rewriteAuthorityPageSize(database, configured == 4 ? 8 : 4);
    }
    var before = storageFiles(database);
    try (var manager = openManager()) {
      var storage = new DiskStorage(database, directory.resolve(database).toString(),
          1, null, null, 0, 0, (YouTrackDBInternalEmbedded) manager.internal);
      var failure = assertThrows(RuntimeException.class, () -> storage.open(
          new com.jetbrains.youtrackdb.internal.core.config.ContextConfiguration()));
      assertTrue(failure.getMessage().contains("youtrackdb.storage.diskCache.pageSize"));
      int configured = com.jetbrains.youtrackdb.api.config.GlobalConfiguration.DISK_CACHE_PAGE_SIZE
          .getValueAsInteger();
      var message = failure.getMessage();
      assertTrue(message, message.contains("Configured page size is " + configured + " KB"));
      assertTrue(message, message.contains(
          "Database page size is " + (legacy ? 8 : configured == 4 ? 8 : 4) + " KB"));
      assertTrue(message, message.contains("The process reads this setting at start"));
      assertTrue(message, message.contains("Restart the process after you change the setting."));
      if (legacy) {
        assertTrue(message, message.contains("8 KB is assumed"));
        assertTrue(message, message.contains("Do not set 8"));
      }
      // A failed first physical open must still leave no registered storage.
      var managerFailure = assertThrows(RuntimeException.class,
          () -> manager.open(database, ADMIN, ADMIN));
      assertTrue(hasCauseMessage(managerFailure, "youtrackdb.storage.diskCache.pageSize"));
      assertEquals(null, ((YouTrackDBInternalEmbedded) manager.internal).getStorage(database));
    }
    assertFilesEqual(before, storageFiles(database));
  }

  /** A rejected reuse open keeps the live storage registered and usable by both valid sessions. */
  @Test
  public void rejectedOverrideKeepsLiveStorageRegistered() throws Exception {
    try (var manager = createDatabase();
        var first = manager.open(DATABASE, ADMIN, ADMIN)) {
      var internal = (YouTrackDBInternalEmbedded) manager.internal;
      var storage = first.getStorage();
      var setting = com.jetbrains.youtrackdb.api.config.GlobalConfiguration.DISK_CACHE_PAGE_SIZE;
      int process = setting.getValueAsInteger();
      var config = YouTrackDBConfig.builder()
          .addGlobalConfigurationParameter(setting, process == 4 ? 8 : 4).build();
      var failure = assertThrows(RuntimeException.class,
          () -> manager.open(DATABASE, ADMIN, ADMIN, config));
      assertTrue(hasCauseMessage(failure, "configuration passed for this database"));
      assertSame(storage, internal.getStorage(DATABASE));
      assertFalse(storage.isClosed(first));
      first.activateOnCurrentThread();
      first.getMetadata().getSchema().createClass("StillUsable");
      try (var next = manager.open(DATABASE, ADMIN, ADMIN)) {
        assertSame(storage, next.getStorage());
        assertTrue(next.getMetadata().getSchema().existsClass("StillUsable"));
      }
      first.activateOnCurrentThread();
      assertTrue(first.getMetadata().getSchema().existsClass("StillUsable"));
      assertEquals(1, internal.getStorages().size());
    }
  }

  /** A later global change rejects fresh creation before any identity or content file exists. */
  @Category(SequentialTest.class)
  @Test
  public void laterPageSizeChangeRejectsFreshCreateWithoutFiles() throws Exception {
    try (var manager = openManager()) {
      var path = directory.resolve(DATABASE);
      var storage = new DiskStorage(DATABASE, path.toString(), 1, null, null, 0, 0,
          (YouTrackDBInternalEmbedded) manager.internal);
      var setting = com.jetbrains.youtrackdb.api.config.GlobalConfiguration.DISK_CACHE_PAGE_SIZE;
      int original = setting.getValueAsInteger();
      com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.ProcessPageSize.bytes();
      try {
        setting.setValue(original == 4 ? 8 : 4);
        var failure = assertThrows(RuntimeException.class, () -> storage.create(
            new com.jetbrains.youtrackdb.internal.core.config.ContextConfiguration()));
        assertConfigurationFailure(failure, original, original == 4 ? 8 : 4);
      } finally {
        setting.setValue(original);
      }
      assertTrue(Files.isDirectory(path));
      try (var files = Files.list(path)) {
        assertEquals(0, files.count());
      }
    }
  }

  /** Invalid sizes and inconsistent copies expose recovery advice on the storage exception. */
  @Test
  public void invalidPageSizeRecordsExposeActionableStorageErrors() throws Exception {
    try (var ignored = createDatabase()) {
      // Supply an otherwise healthy image.
    }
    for (int size : new int[] {0, 3}) {
      rewriteAuthorityPageSize(DATABASE, size, 2);
      assertInvalidPageSizeOpen("Invalid database page size " + size + " KB", "invalid");
    }
    rewriteAuthorityPageSize(DATABASE, 8);
    try (var paths = Files.list(directory.resolve(DATABASE))) {
      var path = paths.filter(p -> p.toString().endsWith(".bsm")).findFirst().orElseThrow();
      var bytes = Files.readAllBytes(path);
      var buffer = java.nio.ByteBuffer.wrap(bytes);
      buffer.putInt(8, 1).putInt(12, 1);
      buffer.putLong(72, net.jpountz.xxhash.XXHashFactory.fastestInstance().hash64()
          .hash(bytes, 0, 72, 0x648B7A2195D3L));
      Files.write(path, bytes);
    }
    assertInvalidPageSizeOpen("no recorded page size", "inconsistent");
  }

  private void assertInvalidPageSizeOpen(String detail, String condition) throws Exception {
    var before = storageFiles(DATABASE);
    try (var manager = openManager()) {
      var storage = new DiskStorage(DATABASE, directory.resolve(DATABASE).toString(),
          1, null, null, 0, 0, (YouTrackDBInternalEmbedded) manager.internal);
      var failure = assertThrows(RuntimeException.class, () -> storage.open(
          new com.jetbrains.youtrackdb.internal.core.config.ContextConfiguration()));
      var message = failure.getMessage();
      assertTrue(message, message.contains(detail));
      assertTrue(message, message.contains("storage identity record is " + condition));
      assertTrue(message, message.contains("Configured page size is "
          + com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.ProcessPageSize
              .kibibytes()
          + " KB"));
      assertTrue(message, message.contains(
          "Changing youtrackdb.storage.diskCache.pageSize does not help"));
      assertTrue(message, message.contains("Restore the database from a backup"));
      if (condition.equals("inconsistent")) {
        assertTrue(message, message.contains("8 KB"));
      }
    }
    assertFilesEqual(before, storageFiles(DATABASE));
  }

  private void rewriteAuthorityPageSize(String database, int size) throws Exception {
    rewriteAuthorityPageSize(database, size, size == 0 ? 1 : 2);
  }

  private void rewriteAuthorityPageSize(String database, int size, int encoding) throws Exception {
    try (var paths = Files.list(directory.resolve(database))) {
      for (var path : paths.filter(p -> p.toString().endsWith(".bsm")).toList()) {
        var bytes = Files.readAllBytes(path);
        var buffer = java.nio.ByteBuffer.wrap(bytes);
        buffer.putInt(8, encoding);
        buffer.putInt(12, (size << 16) | 1);
        buffer.putLong(72, net.jpountz.xxhash.XXHashFactory.fastestInstance().hash64()
            .hash(bytes, 0, 72, 0x648B7A2195D3L));
        Files.write(path, bytes);
      }
    }
  }

  private java.util.Map<Path, byte[]> storageFiles(String database) throws Exception {
    var files = new java.util.TreeMap<Path, byte[]>();
    try (var paths = Files.walk(directory.resolve(database))) {
      for (var path : paths.filter(Files::isRegularFile).toList()) {
        files.put(path, Files.readAllBytes(path));
      }
    }
    return files;
  }

  private static void assertFilesEqual(
      java.util.Map<Path, byte[]> before, java.util.Map<Path, byte[]> after) {
    assertEquals("No new write-ahead log or cache file", before.keySet(), after.keySet());
    before.forEach((path, bytes) -> org.junit.Assert.assertArrayEquals(
        path.toString(), bytes, after.get(path)));
  }

  /** Creation publishes active format one and open reloads the same identities. */
  @Test
  public void creationPublishesActiveAuthorityAndOpenReloadsIdentity() throws Exception {
    StorageIdentity storageIdentity;
    StorageLineageIdentity lineageIdentity;
    try (var youTrackDB = createDatabase()) {
      try (var session = youTrackDB.open(DATABASE, ADMIN, ADMIN)) {
        var storage = (AbstractStorage) session.getStorage();
        storageIdentity = storage.getStorageIdentity();
        lineageIdentity = storage.getStorageLineageIdentity();
      }
    }

    var authority = authority();
    var active = authority.readActiveRequired();
    assertEquals(1, active.format().version());
    assertEquals(storageIdentity, active.storageIdentity());
    assertEquals(lineageIdentity, active.lineageIdentity());

    try (var youTrackDB = openManager();
        var session = youTrackDB.open(DATABASE, ADMIN, ADMIN)) {
      var storage = (AbstractStorage) session.getStorage();
      assertEquals(storageIdentity, storage.getStorageIdentity());
      assertEquals(lineageIdentity, storage.getStorageLineageIdentity());
    }
  }

  /**
   * Open reports the missing-record reason for a directory without any bootstrap artifact.
   *
   * <p>The scenario removes every authority copy and also removes the authority lock file, so the
   * directory holds content files only. The expected outcome is one open failure whose cause names
   * the missing-record reason. The scenario keeps the lock file out on purpose, because a
   * remaining lock file would turn the directory into birth residue.
   */
  @Test
  public void openRejectsAbsentAuthority() throws Exception {
    try (var ignored = createDatabase()) {
      // Closing the manager leaves a complete disk image for the open attempt.
    }
    deleteAuthorityFiles();
    Files.delete(directory.resolve(DATABASE).resolve("storage-bootstrap.bsml"));

    try (var youTrackDB = openManager()) {
      var failure =
          assertThrows(RuntimeException.class, () -> youTrackDB.open(DATABASE, ADMIN, ADMIN));
      assertTrue(hasCauseMessage(failure, "AUTHORITY_MISSING"));
    }
  }

  /** Damaged records of a complete database retain the inspect-before-deletion advice on open. */
  @Test
  public void damagedAuthorityOpenKeepsBaseAdvice() throws Exception {
    try (var ignored = createDatabase()) {
      // Keep all content files and corrupt only the identity record checksums.
    }
    try (var paths = Files.list(directory.resolve(DATABASE))) {
      var copies = paths.filter(p -> p.toString().endsWith(".bsm")).toList();
      assertFalse(copies.isEmpty());
      for (var path : copies) {
        var bytes = Files.readAllBytes(path);
        bytes[72] ^= 1;
        Files.write(path, bytes);
      }
    }
    var before = storageFiles(DATABASE);
    try (var manager = openManager()) {
      var storage = new DiskStorage(DATABASE, directory.resolve(DATABASE).toString(),
          1, null, null, 0, 0, (YouTrackDBInternalEmbedded) manager.internal);
      var failure = assertThrows(StorageException.class, () -> storage.open(
          new com.jetbrains.youtrackdb.internal.core.config.ContextConfiguration()));
      assertEquals("Cannot open database '" + DATABASE + "'. "
          + "The database carries no complete bootstrap authority record. An interrupted creation"
          + " produces this state. Damaged bootstrap authority records of a complete database"
          + " produce the same state. Inspect the database directory before any deletion. A"
          + " backup restores a complete database. A drop removes a database whose creation"
          + " never finished.\r\n\tDB Name=\"" + DATABASE + "\"", failure.getMessage());
      assertTrue(hasCauseMessage(failure, "INTERRUPTED_BIRTH"));
    }
    assertFilesEqual(before, storageFiles(DATABASE));
  }

  @Test
  public void cleanMarkerDoesNotAdmitPendingBirth() throws Exception {
    createDiskImage(StorageFormat.LAYOUT_31);
    var active = authority().readRequired();
    deleteAuthorityFiles();
    authority().createBirth(active.storageIdentity(), active.lineageIdentity(),
        StorageFormat.LAYOUT_31);
    var pending = authority().readRequired();
    assertEquals(StorageBootstrapMetadata.State.BIRTH_IN_PROGRESS, pending.state());
    assertEquals(StorageFormat.LAYOUT_31, pending.storageFormat());
    assertEquals("The pending image must carry a clean marker", 0,
        Files.readAllBytes(directory.resolve(DATABASE).resolve("dirty.fl"))[12]);

    try (var manager = openManager()) {
      var storage = spy(coldDiskStorage(manager));
      try (var cleanup = cleanupColdStorage(storage)) {
        var failure = assertThrows(StorageException.class, () -> storage.open(recoveryConfig()));
        assertTrue(failure.toString(), hasCauseMessage(failure, "INTERRUPTED_BIRTH"));
        verify(storage, never()).checkIfStorageDirty();
      }
    }
  }

  @Test
  public void birthStaysPendingThroughFullSynchronization() throws Exception {
    var states = new ArrayList<StorageBootstrapMetadata.State>();
    var walForced = new AtomicBoolean();
    Consumer<AbstractStorage> inspect = storage -> {
      try {
        states.add(readBirthStateFromCopiedRecords());
      } catch (IOException failure) {
        throw new UncheckedIOException(failure);
      }
    };
    try (var manager = (YouTrackDBImpl) YourTracks.instance(directory.toString(), forceConfig());
        var layout = StorageBirthTestSupport.selectBirthFormat(manager, DATABASE,
            StorageFormat.LAYOUT_31);
        var observer = StorageBirthTestSupport.observeBirthCompletion(storage -> {
          inspect.accept(storage);
          assertTrue("Genesis has not cleared the recovery marker",
              durableDirty((DiskStorage) storage));
          storage.setCheckpointFloorActionForTesting(
              target -> observeWalForce(target.getWALInstance(), () -> walForced.set(true)));
        }, storage -> {
          inspect.accept(storage);
          assertTrue("Full synchronization forced the open WAL channel", walForced.get());
          assertFalse("Full synchronization has cleared the marker",
              durableDirty((DiskStorage) storage));
        })) {
      manager.create(DATABASE, DatabaseType.DISK, ADMIN, ADMIN, ADMIN);
      states.add(readBirthStateFromCopiedRecords());
    }
    assertEquals("Before synchronization, after synchronization, and after create",
        List.of(StorageBootstrapMetadata.State.BIRTH_IN_PROGRESS,
            StorageBootstrapMetadata.State.BIRTH_IN_PROGRESS,
            StorageBootstrapMetadata.State.ACTIVE),
        states);
  }

  private StorageBootstrapMetadata.State readBirthStateFromCopiedRecords() throws IOException {
    var copy = Files.createTempDirectory(directory, "birth-state-");
    try (var files = Files.list(directory.resolve(DATABASE))) {
      for (var file : files.filter(path -> path.toString().endsWith(".bsm")).toList()) {
        Files.copy(file, copy.resolve(file.getFileName()));
      }
    }
    var snapshot = new StorageBootstrapMetadata(copy, new FeatureFormatIdentity(1)).readRequired();
    assertEquals(StorageFormat.LAYOUT_31, snapshot.storageFormat());
    return snapshot.state();
  }

  @Test
  public void recoveryFlushForcesWalThenDataThenStorageDirectory() throws Exception {
    // Windows publishes through a write-through move rather than forcing a directory channel.
    assumeFalse(IOUtils.isOsWindows());
    var image = crashImage();
    try (var manager = openManager()) {
      var storage = new RecoveryProbe(manager, image.replay(), null);
      try (var cleanup = cleanupColdStorage(storage);
          var directoryProbe = ChangedPageTrackerCheckpointTest.observeFilesystem(call -> {
            var result = call.callRealMethod();
            if (storage.ordered && call.getMethod().getName().equals("forceFolder")
                && call.getArguments().length == 2) {
              assertEquals(storage.getStoragePath(), call.getArgument(0));
              storage.events.add("directory");
            }
            return result;
          })) {
        storage.open(recoveryConfig());
        image.assertReplayed(storage);
        assertEquals("Preparation force must not satisfy the ordered pass",
            List.of("preparation data", "WAL", "ordered data", "directory"), storage.events);
      }
    }
  }

  @Test
  public void firstReleaseAfterRecoveryForcesFileShortenedOnlyByOrphanRemoval() throws Exception {
    var image = crashImage();
    var path = image.orphan().path();
    var original = Files.readAllBytes(path);
    try (var file = FileChannel.open(path, StandardOpenOption.APPEND)) {
      var tail = ByteBuffer.allocate(image.pageSize());
      while (tail.hasRemaining()) {
        file.write(tail);
      }
      file.force(true);
    }
    assertEquals(original.length + image.pageSize(), Files.size(path));

    try (var manager = openManager()) {
      var storage = new RecoveryProbe(manager, null, image.orphan());
      try (var cleanup = cleanupColdStorage(storage);
          AutoCloseable cutProbe = () -> {
            var wal = storage.getWALInstance();
            if (wal != null) {
              wal.setSegmentRemovalListener(null);
            }
          }) {
        storage.open(recoveryConfig());
        image.assertReplayed(storage);
        assertArrayEquals("Orphan removal must keep the original pages", original,
            Files.readAllBytes(path));
        assertEquals(List.of("dirty", "truncate"), storage.events);
        storage.synch();
        assertFalse("Synchronization wrote a clean marker", durableDirty(storage));
        assertEquals("The first WAL deletion after the shrink must follow a real file force",
            List.of("dirty", "truncate", "shortened data", "cut", "clean"), storage.events);
      }
    }
  }

  private CrashImage crashImage() throws Exception {
    PageFile replay;
    PageFile orphan;
    int pageSize;
    try (var manager = (YouTrackDBImpl) YourTracks.instance(directory.toString(), forceConfig());
        var layout = StorageBirthTestSupport.selectBirthFormat(manager, DATABASE,
            StorageFormat.LAYOUT_31)) {
      manager.create(DATABASE, DatabaseType.DISK, ADMIN, ADMIN, ADMIN);
      try (var session = manager.open(DATABASE, ADMIN, ADMIN)) {
        session.getMetadata().getSchema().createClass("Replay");
        session.getMetadata().getSchema().createClass("Orphan");
        session.executeInTx(tx -> {
          session.newEntity("Replay").setProperty("value", "before");
          session.newEntity("Orphan").setProperty("value", "keep");
        });
        var storage = (DiskStorage) session.getStorage();
        var cache = (WOWCache) storage.getWriteCache();
        replay = pageFile(session, storage, cache, "Replay");
        orphan = pageFile(session, storage, cache, "Orphan");
        pageSize = cache.pageSize();
      }
    }
    var before = Files.readAllBytes(replay.path());
    runCrashChild(RECOVERY_CHILD_ARGUMENT, directory.resolve("unused-handshake"));
    assertArrayEquals("The child's commit must still need replay", before,
        Files.readAllBytes(replay.path()));
    return new CrashImage(replay, orphan, pageSize, before);
  }

  private static PageFile pageFile(DatabaseSessionEmbedded session, DiskStorage storage,
      WOWCache cache, String className) {
    var collectionId = session.getMetadata().getSchema().getClass(className).getCollectionIds()[0];
    var collection = (PaginatedCollectionV2) storage.getCollectionInstances().stream()
        .filter(candidate -> candidate.getId() == collectionId).findFirst().orElseThrow();
    var id = collection.getFileId();
    var nativeName = cache.nativeFileNameById(id);
    assertNotNull("The fixture must have a physical file for " + className, nativeName);
    return new PageFile(cache.internalFileId(id), storage.getStoragePath().resolve(nativeName));
  }

  private record PageFile(int id, Path path) {
  }

  private record CrashImage(PageFile replay, PageFile orphan, int pageSize, byte[] before) {
    void assertReplayed(DiskStorage storage) throws IOException {
      assertEquals(StorageFormat.LAYOUT_31, storage.getStorageFormat());
      assertTrue("Physical open must take the recovery path", storage.wereDataRestoredAfterOpen());
      assertFalse("Recovery must apply the child's committed page changes",
          Arrays.equals(before, Files.readAllBytes(replay.path())));
    }
  }

  private static BaseConfiguration forceConfig() {
    var config = new BaseConfiguration();
    config.setProperty(GlobalConfiguration.STORAGE_CALL_FSYNC.getKey(), true);
    config.setProperty(GlobalConfiguration.WAL_KEEP_SINGLE_SEGMENT.getKey(), false);
    config.setProperty(GlobalConfiguration.WAL_FUZZY_CHECKPOINT_INTERVAL.getKey(), 3600);
    config.setProperty(GlobalConfiguration.WAL_COMMIT_TIMEOUT.getKey(), 3_600_000);
    config.setProperty(GlobalConfiguration.DISK_WRITE_CACHE_PAGE_FLUSH_INTERVAL.getKey(),
        3_600_000);
    return config;
  }

  private static ContextConfiguration recoveryConfig() {
    return YouTrackDBConfig.builder().fromApacheConfiguration(forceConfig()).build()
        .getConfiguration();
  }

  private final class RecoveryProbe extends DiskStorage {

    private final PageFile replay;
    private final PageFile orphan;
    private final List<String> events = new CopyOnWriteArrayList<>();
    private boolean recoveryFlush;
    private volatile boolean ordered;

    RecoveryProbe(YouTrackDBImpl manager, PageFile replay, PageFile orphan) {
      super(DATABASE, directory.resolve(DATABASE).toString(), Integer.MAX_VALUE,
          diskEngine().getReadCache(), engineFiles(), 64L << 20, 64L << 20,
          (YouTrackDBInternalEmbedded) manager.internal);
      this.replay = replay;
      this.orphan = orphan;
    }

    @Override
    protected void flushAllData() {
      recoveryFlush = replay != null && wereDataRestoredAfterOpen() && events.isEmpty();
      if (recoveryFlush) {
        var file = observePageFile(replay);
        setCheckpointFloorActionForTesting(storage -> {
          try {
            // The preparation already forced this file. Rewriting a page without changing its
            // contents gives the ordered pass an independent force to perform.
            assertFalse(file.needsSynchronizationOnClose());
            var bytes = ByteBuffer.allocate(((WOWCache) getWriteCache()).pageSize());
            file.read(0, bytes, true);
            file.write(List.of(new RawPairLongObject<>(0, bytes))).await();
          } catch (Exception failure) {
            throw new AssertionError(failure);
          }
        });
      }
      try {
        super.flushAllData();
      } finally {
        recoveryFlush = false;
      }
    }

    @Override
    protected void checkpointOrdered(long boundary, boolean full, boolean clean)
        throws IOException {
      if (!recoveryFlush) {
        super.checkpointOrdered(boundary, full, clean);
        return;
      }
      observeWalForce(getWALInstance(), () -> {
        if (ordered) {
          events.add("WAL");
        }
      });
      ordered = true;
      try {
        super.checkpointOrdered(boundary, full, clean);
      } finally {
        ordered = false;
      }
    }

    @Override
    protected void truncateOrphansAfterRecovery(AtomicOperation operation) throws IOException {
      if (orphan != null) {
        observePageFile(orphan);
        getWALInstance().setSegmentRemovalListener(() -> {
          if (events.contains("truncate") && !events.contains("cut")) {
            events.add("cut");
          }
        });
      }
      super.truncateOrphansAfterRecovery(operation);
    }

    @Override
    protected void clearStorageDirty() throws IOException {
      super.clearStorageDirty();
      if (orphan != null && events.contains("truncate")) {
        assertFalse(durableDirty(this));
        events.add("clean");
      }
    }

    private AsyncFile observePageFile(PageFile target) {
      var cache = (WOWCache) getWriteCache();
      var file = (AsyncFile) engineFiles().get(cache.externalFileId(target.id()));
      assertNotNull(target.toString(), file);
      var channel = field(AsyncFile.class, "fileChannel");
      try {
        var real = (AsynchronousFileChannel) channel.get(file);
        assertNotNull(target.toString(), real);
        if (orphan != null) {
          assertFalse("The orphan file must start without pending writes",
              file.needsSynchronizationOnClose());
        }
        channel.set(file, mock(AsynchronousFileChannel.class, call -> {
          var method = call.getMethod().getName();
          if (orphan != null && method.equals("truncate")) {
            var metadata = (StorageStartupMetadata) field(DiskStorage.class, "startupMetadata")
                .get(this);
            assertTrue("The dirty marker must already be durable",
                metadata.isDurablyDirty() && durableDirty(this));
            events.add("dirty");
          }
          if (orphan != null && method.equals("write")) {
            throw new AssertionError("The orphan file must change only by truncation");
          }
          var result = delegatesTo(real).answer(call);
          if (method.equals("truncate")) {
            events.add("truncate");
          } else if (method.equals("force")) {
            events.add(
                orphan != null ? "shortened data" : ordered ? "ordered data" : "preparation data");
          }
          return result;
        }));
        return file;
      } catch (IllegalAccessException failure) {
        throw new AssertionError(failure);
      }
    }
  }

  private static void observeWalForce(WriteAheadLog wal, Runnable onForce) {
    var current = field(CASDiskWriteAheadLog.class, "walFile");
    try {
      var original = (WALFile) current.get(wal);
      assertNotNull("Preparation must have opened a real WAL channel", original);
      current.set(wal, mock(WALFile.class, call -> {
        var result = delegatesTo(original).answer(call);
        if (call.getMethod().getName().equals("force")) {
          onForce.run();
        }
        return result;
      }));
    } catch (IllegalAccessException failure) {
      throw new AssertionError(failure);
    }
  }

  private static EngineLocalPaginated diskEngine() {
    return (EngineLocalPaginated) YouTrackDBEnginesManager.instance().getEngine("disk");
  }

  @SuppressWarnings("unchecked")
  private static ClosableLinkedContainer<Long, File> engineFiles() {
    try {
      return (ClosableLinkedContainer<Long, File>) field(EngineLocalPaginated.class, "files")
          .get(diskEngine());
    } catch (IllegalAccessException failure) {
      throw new AssertionError(failure);
    }
  }

  /** Open rejects a disk storage carrying an interrupted birth record. */
  @Test
  public void openRejectsInterruptedBirth() throws Exception {
    try (var ignored = createDatabase()) {
      // Closing the manager leaves a complete disk image for authority replacement.
    }
    deleteAuthorityFiles();
    authority().createBirth(StorageIdentity.random(), StorageLineageIdentity.random());

    try (var youTrackDB = openManager()) {
      assertThrows(RuntimeException.class, () -> youTrackDB.open(DATABASE, ADMIN, ADMIN));
    }
  }

  /**
   * Open reports the named interrupted-birth reason for a directory with lock-file residue.
   *
   * <p>The scenario keeps only the authority lock file of a complete image. The expected outcome is
   * a storage failure whose message names the interrupted-birth admission reason.
   */
  @Test
  public void openReportsInterruptedBirthForLockFileResidue() throws Exception {
    try (var ignored = createDatabase()) {
      // Closing the manager leaves a complete disk image for the residue construction.
    }
    deleteAuthorityFiles();
    assertTrue(Files.exists(directory.resolve(DATABASE).resolve("storage-bootstrap.bsml")));

    try (var youTrackDB = openManager()) {
      var failure =
          assertThrows(RuntimeException.class, () -> youTrackDB.open(DATABASE, ADMIN, ADMIN));
      assertTrue(hasCauseMessage(failure, "INTERRUPTED_BIRTH"));
    }
  }

  /**
   * The directory scanner lists a database directory that holds only birth residue.
   *
   * <p>The scenario creates a directory with the authority lock file alone. The expected outcome is
   * one listing entry, so the listing agrees with the existence probe.
   */
  @Test
  public void directoryScannerListsBirthResidueDirectory() throws Exception {
    var residueDirectory = Files.createDirectory(directory.resolve("residueOnly"));
    Files.createFile(residueDirectory.resolve("storage-bootstrap.bsml"));

    try (var youTrackDB = openManager()) {
      assertTrue(youTrackDB.listDatabases().contains("residueOnly"));
      assertTrue(youTrackDB.exists("residueOnly"));
    }
  }

  /** Disk open installs a higher authority floor before issuing startup operations. */
  @Test
  public void openConsumesHigherAuthorityFloor() throws Exception {
    long authorityFloor;
    try (var ignored = createDatabase()) {
      // A graceful close supplies ordinary startup progress before authority is raised above it.
    }
    var metadata = authority();
    var active = metadata.readActiveRequired();
    authorityFloor = 1_000_000;
    metadata.advanceFloor(
        active,
        new LogicalSequenceFloor(
            active.storageIdentity(), active.lineageIdentity(), authorityFloor));

    try (var youTrackDB = openManager();
        var session = youTrackDB.open(DATABASE, ADMIN, ADMIN)) {
      var storage = (AbstractStorage) session.getStorage();
      assertTrue(storage.getIdGen().getLastId() > authorityFloor);
    }
  }

  /** Disk open uses graceful-close progress when it exceeds the active authority floor. */
  @Test
  public void openConsumesHigherStartupFloor() throws Exception {
    try (var ignored = createDatabase()) {
      // A graceful close creates valid startup metadata before this test raises its evidence.
    }
    var active = authority().readActiveRequired();
    var startupFloor = active.sequenceFloor().highestIssued() + 1_000_000;
    var startup =
        new StorageStartupMetadata(
            directory.resolve(DATABASE).resolve("dirty.fl"),
            directory.resolve(DATABASE).resolve("dirty.flb"));
    startup.open(YouTrackDBConstants.getRawVersion());
    try {
      startup.setLastTxId(startupFloor);
    } finally {
      startup.close();
    }

    try (var youTrackDB = openManager();
        var session = youTrackDB.open(DATABASE, ADMIN, ADMIN)) {
      var storage = (AbstractStorage) session.getStorage();
      assertTrue(storage.getIdGen().getLastId() > startupFloor);
    }
  }

  /** Disk open refuses an exhausted authority floor before any identifier can wrap. */
  @Test
  public void openRejectsExhaustedAuthorityFloor() throws Exception {
    try (var ignored = createDatabase()) {
      // A complete image is required before its authority floor can be advanced.
    }
    var metadata = authority();
    var active = metadata.readActiveRequired();
    metadata.advanceFloor(
        active,
        new LogicalSequenceFloor(
            active.storageIdentity(), active.lineageIdentity(), Long.MAX_VALUE));

    try (var youTrackDB = openManager()) {
      var failure =
          assertThrows(RuntimeException.class, () -> youTrackDB.open(DATABASE, ADMIN, ADMIN));
      assertTrue(hasCauseMessage(failure, "identifier space is exhausted"));
    }
  }

  /**
   * A new image resumes above its final creation timestamp after an abrupt stop without writes.
   *
   * <p>The child performs normal database creation, reports the generator mark, and halts without
   * closing the manager. The parent deletes both startup metadata copies so the bootstrap authority
   * is the only remaining durable opening floor. Restart must not reuse a creation timestamp.
   */
  @Test
  public void birthAuthorityFloorSurvivesAbruptStopWithoutLaterWrite() throws Exception {
    var handshake = directory.resolve("birth-floor.txt");
    runCrashChild(BIRTH_CHILD_ARGUMENT, handshake);

    var issuedBeforeHalt = Long.parseLong(Files.readString(handshake).trim());
    var storageDirectory = directory.resolve(DATABASE);
    // Remove both startup copies. Otherwise their checkpoint floor masks a missing birth floor.
    Files.deleteIfExists(storageDirectory.resolve("dirty.fl"));
    Files.deleteIfExists(storageDirectory.resolve("dirty.flb"));
    assertFalse(Files.exists(storageDirectory.resolve("dirty.fl")));
    assertFalse(Files.exists(storageDirectory.resolve("dirty.flb")));
    var durable = authority().readActiveRequired();
    assertTrue("genesis must issue timestamps", issuedBeforeHalt > 0);
    assertEquals("activation must publish the creation generator mark",
        issuedBeforeHalt, durable.sequenceFloor().highestIssued());

    try (var manager = openManager();
        var session = ((YouTrackDBInternalEmbedded) manager.internal)
            .openNoAuthorization(DATABASE)) {
      assertTrue("restart must resume above every creation timestamp",
          ((DiskStorage) session.getStorage()).getIdGen().getLastId() > issuedBeforeHalt);
    }
  }

  /**
   * A fresh-target restore survives a halt after activation without reusing its highest timestamp.
   *
   * <p>The child writes only the post-restore generator, then uses {@link Runtime#halt(int)}.
   * After the halt, the parent confirms the durable authority floor and expects reopen to issue
   * only timestamps above the child's high-water mark.
   */
  @Test
  public void restoredAuthorityFloorSurvivesAbruptStopAfterActivation() throws Exception {
    var handshake = directory.resolve("restore-floor.txt");
    runCrashChild(CRASH_CHILD_ARGUMENT, handshake);

    var issuedBeforeHalt = Long.parseLong(Files.readString(handshake).trim());
    var durable = restoredAuthority().readRequired();
    assertEquals(issuedBeforeHalt, durable.sequenceFloor().highestIssued());

    try (var youTrackDB = openManager();
        var session = youTrackDB.open(RESTORED_DATABASE, ADMIN, ADMIN)) {
      var storage = (AbstractStorage) session.getStorage();
      assertTrue(storage.getIdGen().getLastId() > issuedBeforeHalt);
    }
  }

  /**
   * A crashed disk image adopts recovered evidence that stands above its opening floor.
   *
   * <p>The child creates the database, commits {@value #DIRTY_COMMITS_BEFORE_REPORT}
   * transactions, reports the generator mark it reached, commits
   * {@value #DIRTY_COMMITS_AFTER_REPORT} further transactions, flushes the write-ahead log, and
   * halts. The image therefore stays dirty and its log holds completed operations above the
   * reported mark. The parent then opens that image through the ordinary open path.
   *
   * <p>The expected outcome is one replay pass whose generator ends above the reported mark. An
   * open that skipped the recovery call fails this test, as a measured mutation confirmed. Such an
   * open reads unrecovered pages and never reports a replay, and its generator would hold only the
   * low authority floor of a fresh birth.
   */
  @Test
  public void crashOpenAdoptsRecoveredEvidenceAboveOpeningFloor() throws Exception {
    var handshake = directory.resolve("dirty-floor.txt");
    runCrashChild(DIRTY_CHILD_ARGUMENT, handshake);

    var reportedMark = Long.parseLong(Files.readString(handshake).trim());
    var openingFloor = dirtyAuthority().readActiveRequired().sequenceFloor().highestIssued();
    assertTrue(
        "the child must leave recovered evidence above the opening floor",
        reportedMark > openingFloor);

    try (var youTrackDB = openManager();
        var session = youTrackDB.open(DIRTY_DATABASE, ADMIN, ADMIN)) {
      var storage = (AbstractStorage) session.getStorage();
      assertTrue("open must replay the write ahead log", storage.wereDataRestoredAfterOpen());
      assertTrue(
          "recovered evidence must raise the generator",
          storage.getIdGen().getLastId() > reportedMark);
    }
  }

  /**
   * A crashed disk image keeps an opening floor that stands above its recovered evidence.
   *
   * <p>The scenario reuses the crashed image of the test above and then raises the durable
   * authority floor {@value #RAISED_FLOOR_DISTANCE} above the child's reported mark. Replay
   * evidence is therefore lower than the installed floor.
   *
   * <p>The expected outcome is one replay pass that leaves the higher installed floor in place. An
   * open that skipped the recovery call fails this test, as a measured mutation confirmed. Such an
   * open reads unrecovered pages and never reports a replay.
   */
  @Test
  public void crashOpenKeepsOpeningFloorAboveRecoveredEvidence() throws Exception {
    var handshake = directory.resolve("dirty-floor.txt");
    runCrashChild(DIRTY_CHILD_ARGUMENT, handshake);

    var reportedMark = Long.parseLong(Files.readString(handshake).trim());
    var metadata = dirtyAuthority();
    var active = metadata.readActiveRequired();
    var raisedFloor = reportedMark + RAISED_FLOOR_DISTANCE;
    metadata.advanceFloor(
        active,
        new LogicalSequenceFloor(
            active.storageIdentity(), active.lineageIdentity(), raisedFloor));

    try (var youTrackDB = openManager();
        var session = youTrackDB.open(DIRTY_DATABASE, ADMIN, ADMIN)) {
      var storage = (AbstractStorage) session.getStorage();
      assertTrue("open must replay the write ahead log", storage.wereDataRestoredAfterOpen());
      assertTrue(
          "replay must not rewind the installed floor",
          storage.getIdGen().getLastId() > raisedFloor);
    }
  }

  /** A checkpoint between commit preparation and admission cannot clear its indication. */
  @Test(timeout = 60_000)
  public void checkpointBetweenOldCommitMarkAndTimestampLeavesRecoveryEnabled() throws Exception {
    try (var manager = createDatabase();
        var setup = manager.open(DATABASE, ADMIN, ADMIN)) {
      setup.getMetadata().getSchema().createClass("WindowCommit");
      var storage = (DiskStorage) setup.getStorage();
      var prepared = new CountDownLatch(1);
      var proceed = new CountDownLatch(1);
      storage.setBeforeCommitApplyActionForTesting(() -> {
        prepared.countDown();
        await(proceed);
      });
      assertThrows(IllegalStateException.class,
          () -> storage.setBeforeCommitApplyActionForTesting(() -> {
          }));
      var commit = CompletableFuture.runAsync(() -> {
        try (var session = manager.open(DATABASE, ADMIN, ADMIN)) {
          session.begin();
          session.newEntity("WindowCommit").setProperty("payload", "window");
          session.commit();
        }
      });
      try {
        assertTrue(prepared.await(15, TimeUnit.SECONDS));
        storage.synch();
        assertFalse("checkpoint must clear the pre-admission indication", durableDirty(storage));
      } finally {
        proceed.countDown();
      }
      commit.get(15, TimeUnit.SECONDS);
      assertTrue("admitted commit must re-mark after checkpoint", durableDirty(storage));
    }
  }

  /** After a checkpoint overtakes commit preparation, abrupt exit must replay the later commit. */
  @Test(timeout = 120_000)
  public void checkpointCommitRaceSurvivesAbruptStopAndResumesIds() throws Exception {
    var handshake = directory.resolve("commit-race-floor.txt");
    runCrashChild(COMMIT_RACE_CHILD_ARGUMENT, handshake);
    var committedMark = Long.parseLong(Files.readString(handshake).trim());
    try (var manager = openManager();
        var session = manager.open(DATABASE, ADMIN, ADMIN)) {
      var storage = (DiskStorage) session.getStorage();
      assertTrue("the raced commit must cause WAL replay", storage.wereDataRestoredAfterOpen());
      assertTrue("open must resume above the raced timestamp",
          storage.getIdGen().getLastId() > committedMark);
    }
  }

  /** Open-time atomic work must set the indication after a clean close and before its timestamp. */
  @Test(timeout = 60_000)
  @Category(SequentialTest.class)
  public void openTimeAtomicWriteMarksBeforeTakingTimestamp() throws Exception {
    try (var ignored = createDatabase()) {
      // A clean close leaves open-time work responsible for enabling recovery again.
    }
    var otherRoot = createOtherStorageWithSameName();
    var observedBefore = new AtomicBoolean();
    var observedAtTimestamp = new AtomicBoolean();
    DiskStorage.setOpenIndicationActionForTesting(
        directory.resolve(DATABASE),
        storage -> storage.setBeforeRecoveryIndicationActionForTesting(() -> {
          assertFalse("open must start with a clean indication", durableDirty(storage));
          observedBefore.set(true);
          storage.getAtomicOperationsManager().setBeforeTimestampActionForTesting(() -> {
            assertTrue("open-time timestamp must follow the durable write", durableDirty(storage));
            observedAtTimestamp.set(true);
          });
        }));
    try (var other = (YouTrackDBImpl) YourTracks.instance(otherRoot.toString());
        var unrelated = other.open(DATABASE, ADMIN, ADMIN)) {
      assertTrue(unrelated.getStorage() != null);
      assertFalse("another storage must not consume the observer", observedBefore.get());
      try (var manager = openManager();
          var session = manager.open(DATABASE, ADMIN, ADMIN)) {
        assertTrue(observedBefore.get());
        assertTrue(observedAtTimestamp.get());
      }
    } finally {
      DiskStorage.clearOpenIndicationActionForTesting();
    }
  }

  @Test(timeout = 60_000)
  public void layout29UsesMapAtFirstCacheSubmissionBeforeLoad() throws Exception {
    assertInitialCacheSubmission(StorageFormat.LAYOUT_29);
  }

  @Test(timeout = 60_000)
  public void layout30UsesMapAtFirstCacheSubmissionBeforeLoad() throws Exception {
    assertInitialCacheSubmission(StorageFormat.LAYOUT_30);
  }

  @Test(timeout = 60_000)
  public void layout31UsesIdentityModeAtFirstCacheSubmissionBeforeLoad() throws Exception {
    createDiskImage(StorageFormat.LAYOUT_31);
    var map = directory.resolve(DATABASE).resolve("name_id_map_v3.cm");
    boolean mapAbsentAtBirth = Files.notExists(map);
    try (var manager = openManager()) {
      var storage = coldDiskStorage(manager);
      try (var cleanup = cleanupColdStorage(storage)) {
        var first = new AtomicReference<InitialCacheSubmission>();
        observeFirstCacheSubmission(storage, first);
        storage.open(periodicOpenConfiguration());
        var observed = first.get();
        assertNotNull(observed);
        assertTrue("mode at first submission", observed.logicalPageFiles());
        assertTrue(mapAbsentAtBirth);
        assertFalse("registration load already started", observed.registrationStarted());
        assertSame(storage.getWriteCache(), observed.cache());
        assertEquals(StorageFormat.LAYOUT_31, storage.getStorageFormat());
        // The logical cache does not use a map path as its registration-load marker.
        assertFalse("registration load already attempted", observed.registrationLoadAttempted());
        assertTrue(field(WOWCache.class, "registrationLoadAttempted").getBoolean(observed.cache()));
        assertFalse(field(WOWCache.class, "closed").getBoolean(observed.cache()));
        assertNull(field(WOWCache.class, "nameIdMapHolderPath").get(observed.cache()));
        assertThrows(IllegalStateException.class,
            () -> observed.cache().setStorageFormat(StorageFormat.LAYOUT_30));
      }
    }
    assertTrue(Files.notExists(map));
  }

  private void assertInitialCacheSubmission(StorageFormat format) throws Exception {
    createDiskImage(format);
    var map = directory.resolve(DATABASE).resolve("name_id_map_v3.cm");
    assertTrue(Files.exists(map));
    try (var manager = openManager()) {
      var storage = coldDiskStorage(manager);
      try (var cleanup = cleanupColdStorage(storage)) {
        var first = new AtomicReference<InitialCacheSubmission>();
        observeFirstCacheSubmission(storage, first);
        storage.open(periodicOpenConfiguration());
        var observed = first.get();
        assertNotNull(observed);
        assertFalse("mode at first submission", observed.logicalPageFiles());
        assertFalse("registration load already started", observed.registrationStarted());
        assertSame(storage.getWriteCache(), observed.cache());
        assertEquals(format, storage.getStorageFormat());
        assertNotNull(field(WOWCache.class, "nameIdMapHolderPath").get(observed.cache()));
      }
    }
    assertTrue(Files.exists(map));
  }

  /** Break DWL open after the real layout 29 map has installed page-file handles. */
  @Test(timeout = 60_000)
  public void failedRegistrationLoadStopsCacheAndReleasesHandlesBeforeUnlock() throws Exception {
    createDiskImage(StorageFormat.LAYOUT_29);
    try (var manager = openManager()) {
      var storage = coldDiskStorage(manager);
      try (var cleanup = cleanupColdStorage(storage)) {
        assertFailedRegistrationLoad(storage);
      }
      try (var session = manager.open(DATABASE, ADMIN, ADMIN)) {
        assertNotSame(storage, session.getStorage());
        assertFalse(session.getStorage().getWriteCache().files().isEmpty());
      }
    }
  }

  private static void assertFailedRegistrationLoad(DiskStorage storage) throws Exception {
    var first = new AtomicReference<InitialCacheSubmission>();
    observeFirstCacheSubmission(storage, first);
    var acquiredHandles = new ArrayList<File>();
    var realReadCache = storage.getReadCache();
    var observedReadCache = mock(ReadCache.class, delegatesTo(realReadCache));
    doAnswer(call -> {
      var cache = (WOWCache) call.getArgument(0);
      @SuppressWarnings("unchecked")
      var files = (ClosableLinkedContainer<Long, File>) field(WOWCache.class, "files").get(cache);
      // The public inventory rejects reads until registration load completes.
      var registeredIds = (java.util.Map<?, ?>) field(WOWCache.class, "nameIdMap").get(cache);
      for (var id : registeredIds.values()) {
        var handle = files.get(cache.externalFileId((Integer) id));
        if (handle != null && handle.isOpen()) {
          acquiredHandles.add(handle);
        }
      }
      realReadCache.closeStorage(cache);
      return null;
    }).when(observedReadCache).closeStorage(any());
    field(AbstractStorage.class, "readCache").set(storage, observedReadCache);

    // Sample cleanup at entry to the real metadata close, not just after open returns.
    var metadataField = field(DiskStorage.class, "startupMetadata");
    var metadata = spy((StorageStartupMetadata) metadataField.get(storage));
    metadataField.set(storage, metadata);
    var cleanedBeforeUnlock = new AtomicBoolean();
    doAnswer(call -> {
      var submitted = first.get();
      // Teardown waits for the cache's current future, which may be a rearm.
      var future = submitted == null ? null
          : (Future<?>) field(WOWCache.class, "flushFuture").get(submitted.cache());
      cleanedBeforeUnlock.set(future != null && future.isDone()
          && field(WOWCache.class, "stopFlush").getBoolean(submitted.cache())
          && !acquiredHandles.isEmpty() && acquiredHandles.stream().noneMatch(File::isOpen));
      return call.callRealMethod();
    }).when(metadata).close();

    var config = periodicOpenConfiguration();
    config.setValue(GlobalConfiguration.STORAGE_USE_DOUBLE_WRITE_LOG, true);
    config.setValue(ContextConfiguration.DOUBLE_WRITE_LOG_NAME, "missing-parent/registration");
    var failure = assertThrows(RuntimeException.class, () -> storage.open(config));
    assertTrue(failure.toString(),
        hasCauseMessage(failure, Path.of("missing-parent", "registration_0.dwl").toString()));
    assertTrue("metadata close must follow cache stop and page handle release",
        cleanedBeforeUnlock.get());
  }

  private void createDiskImage(StorageFormat format) throws Exception {
    try (var manager = openManager();
        var ignored = StorageBirthTestSupport.selectBirthFormat(manager, DATABASE, format)) {
      manager.create(DATABASE, DatabaseType.DISK, ADMIN, ADMIN, ADMIN);
    }
  }

  private DiskStorage coldDiskStorage(YouTrackDBImpl manager) {
    return (DiskStorage) YouTrackDBEnginesManager.instance().getEngine("disk").createStorage(
        directory.resolve(DATABASE).toString(), 64L << 20, 64L << 20, Integer.MAX_VALUE,
        (YouTrackDBInternalEmbedded) manager.internal);
  }

  private static AutoCloseable cleanupColdStorage(DiskStorage storage) {
    return () -> {
      // These cold instances are not manager-owned. Failed open can make shutdown a no-op.
      try (AutoCloseable shutdown = storage::shutdown) {
        for (var name : new String[] {"fuzzyCheckpointTask", "recordsGcTask"}) {
          var task = (Future<?>) field(DiskStorage.class, name).get(storage);
          if (task != null) {
            task.cancel(false);
          }
        }
      }
    };
  }

  private static ContextConfiguration periodicOpenConfiguration() {
    var config = new ContextConfiguration();
    config.setValue(GlobalConfiguration.DISK_WRITE_CACHE_PAGE_FLUSH_INTERVAL, 50);
    return config;
  }

  private static void observeFirstCacheSubmission(
      DiskStorage storage, AtomicReference<InitialCacheSubmission> first) {
    var taskCache = field(PeriodicFlushTask.class, "WOWCache");
    var registrationPath = field(WOWCache.class, "nameIdMapHolderPath");
    var registrationAttempted = field(WOWCache.class, "registrationLoadAttempted");
    storage.beforeFirstCacheSubmissionForTesting = task -> {
      try {
        var cache = (WOWCache) taskCache.get(task);
        first.set(new InitialCacheSubmission(
            cache, registrationPath.get(cache) != null, cache.usesLogicalPageFiles(),
            registrationAttempted.getBoolean(cache)));
      } catch (IllegalAccessException e) {
        throw new AssertionError(e);
      }
    };
  }

  private static Field field(Class<?> owner, String name) {
    try {
      var field = owner.getDeclaredField(name);
      field.setAccessible(true);
      return field;
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
  }

  private record InitialCacheSubmission(
      WOWCache cache, boolean registrationStarted, boolean logicalPageFiles,
      boolean registrationLoadAttempted) {
  }

  /** A failed open-time indication releases the startup metadata lock for a fresh open. */
  @Test(timeout = 60_000)
  @Category(SequentialTest.class)
  public void failedOpenIndicationClosesMetadataAndPermitsRetry() throws Exception {
    try (var ignored = createDatabase()) {
      // The next open must perform its own atomic setup on a clean image.
    }
    var otherRoot = createOtherStorageWithSameName();
    DiskStorage.setOpenIndicationActionForTesting(directory.resolve(DATABASE), storage -> storage
        .failNextRecoveryIndicationForTesting(new IOException("open indication rejected")));
    try (var other = (YouTrackDBImpl) YourTracks.instance(otherRoot.toString());
        var unrelated = other.open(DATABASE, ADMIN, ADMIN);
        var manager = openManager()) {
      assertTrue("another storage must open without consuming the failure",
          unrelated.getStorage() != null);
      var failure = assertThrows(RuntimeException.class,
          () -> manager.open(DATABASE, ADMIN, ADMIN));
      assertTrue(hasCauseMessage(failure, "open indication rejected"));
      try (var retry = manager.open(DATABASE, ADMIN, ADMIN)) {
        assertTrue("retry must acquire the metadata lock and open", retry.getStorage() != null);
      }
    } finally {
      DiskStorage.clearOpenIndicationActionForTesting();
    }
  }

  /** A real backup creation failure crosses the disk bridge and rejects the timestamp. */
  @Test(timeout = 60_000)
  public void metadataWriteFailureRejectsCommitBeforeTimestamp() throws Exception {
    try (var manager = createDatabase();
        var session = manager.open(DATABASE, ADMIN, ADMIN)) {
      session.getMetadata().getSchema().createClass("MetadataFailureCommit");
      var storage = (DiskStorage) session.getStorage();
      storage.synch();
      var before = storage.getIdGen().getLastId();
      var backup = directory.resolve(DATABASE).resolve("dirty.flb");
      Files.createDirectory(backup);
      var obstacle = Files.createFile(backup.resolve("cannot-delete"));
      try {
        session.begin();
        session.newEntity("MetadataFailureCommit").setProperty("payload", "failed");
        var failure = assertThrows(RuntimeException.class, session::commit);
        assertTrue(hasCauseMessage(failure, "dirty.flb"));
        assertEquals("metadata failure must not allocate an id", before,
            storage.getIdGen().getLastId());
        assertFalse(durableDirty(storage));
        session.rollback();
      } finally {
        Files.deleteIfExists(obstacle);
        Files.deleteIfExists(backup);
      }
      session.begin();
      session.newEntity("MetadataFailureCommit").setProperty("payload", "retry");
      session.commit();
      assertTrue(durableDirty(storage));
      storage.checkErrorState();
    }
  }

  /** A failed indication write rejects a commit without issuing an identifier, then retries. */
  @Test(timeout = 60_000)
  public void commitIndicationFailureReportsAndRetriesWithoutErrorState() throws Exception {
    try (var manager = createDatabase();
        var session = manager.open(DATABASE, ADMIN, ADMIN)) {
      session.getMetadata().getSchema().createClass("RetryCommit");
      var storage = (DiskStorage) session.getStorage();
      storage.synch();
      var before = storage.getIdGen().getLastId();
      storage.failNextRecoveryIndicationForTesting(new IOException("injected indication failure"));
      assertThrows(IllegalStateException.class,
          () -> storage.failNextRecoveryIndicationForTesting(new IOException("duplicate")));
      session.begin();
      session.newEntity("RetryCommit").setProperty("payload", "first");
      var failure = assertThrows(RuntimeException.class, session::commit);
      assertTrue(hasCauseMessage(failure, "injected indication failure"));
      assertEquals("failed write must take no timestamp", before,
          storage.getIdGen().getLastId());
      assertFalse("failed indication must not be treated as durable", durableDirty(storage));
      session.rollback();
      session.begin();
      session.newEntity("RetryCommit").setProperty("payload", "second");
      session.commit();
      assertTrue(durableDirty(storage));
    }
  }

  /** No operation may take a timestamp after a clear until the indication reaches disk. */
  @Test(timeout = 60_000)
  public void standaloneAtomicWriteMarksAfterCheckpointBeforeTimestamp() throws Exception {
    try (var manager = createDatabase();
        var session = manager.open(DATABASE, ADMIN, ADMIN)) {
      var storage = (DiskStorage) session.getStorage();
      storage.synch();
      assertFalse(durableDirty(storage));
      storage.setBeforeRecoveryIndicationActionForTesting(
          () -> assertFalse("write must not yet have a durable indication", durableDirty(storage)));
      assertThrows(IllegalStateException.class,
          () -> storage.setBeforeRecoveryIndicationActionForTesting(() -> {
          }));
      storage.getAtomicOperationsManager().setBeforeTimestampActionForTesting(
          () -> assertTrue("timestamp follows the durable indication", durableDirty(storage)));
      storage.getAtomicOperationsManager().executeInsideAtomicOperation(op -> {
        // The same entry point serves histogram, records GC, and open-time writers.
      });
      assertTrue(durableDirty(storage));
    }
  }

  /** Record cleanup reports a failed indication at ERROR and retries on the next pass. */
  @Test(timeout = 60_000)
  public void recordsGcFailureLogsAndNextPassMarksBeforeTimestamp() throws Exception {
    try (var manager = createDatabase();
        var session = manager.open(DATABASE, ADMIN, ADMIN)) {
      var storage = (DiskStorage) session.getStorage();
      var collection = storage.getCollectionInstances().stream()
          .filter(PaginatedCollectionV2.class::isInstance)
          .map(PaginatedCollectionV2.class::cast).findFirst().orElseThrow();
      storage.synch();
      var before = storage.getIdGen().getLastId();
      var rejected = new IOException("records GC indication rejected");
      storage.failNextRecoveryIndicationForTesting(rejected);
      var logged = new java.util.concurrent.atomic.AtomicBoolean();
      var logger = Logger.getLogger("");
      var handler = new Handler() {
        @Override
        public void publish(LogRecord record) {
          if (record.getLevel().intValue() < Level.SEVERE.intValue()
              || !record.getMessage().contains("records GC")) {
            return;
          }
          for (var cause = record.getThrown(); cause != null; cause = cause.getCause()) {
            if (cause == rejected) {
              logged.set(true);
            }
          }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
      };
      logger.addHandler(handler);
      try {
        collection.collectDeadRecords(storage.getSharedSnapshotIndex());
      } finally {
        logger.removeHandler(handler);
      }
      assertTrue("failed records GC must log at ERROR", logged.get());
      assertEquals("failed records GC must not allocate a timestamp", before,
          storage.getIdGen().getLastId());
      assertFalse(durableDirty(storage));
      storage.getAtomicOperationsManager().setBeforeTimestampActionForTesting(
          () -> assertTrue("records GC must set indication before timestamp",
              durableDirty(storage)));
      collection.collectDeadRecords(storage.getSharedSnapshotIndex());
      assertTrue(durableDirty(storage));
      storage.checkErrorState();
    }
  }

  private static boolean durableDirty(DiskStorage storage) {
    try {
      return storage.readStartupMetadataForTesting()[12] != 0;
    } catch (IOException failure) {
      throw new RuntimeException(failure);
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(15, TimeUnit.SECONDS)) {
        throw new AssertionError("Timed out waiting for commit admission");
      }
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new AssertionError(failure);
    }
  }

  /** Layout 29 restore reuses the map-mode cache and adopts the backed-up progress. */
  @Test
  public void restoreAdoptsProgressWithoutLifecycleRewrite() throws Exception {
    assertRestoreAdoptsProgress(StorageFormat.LAYOUT_29);
  }

  /** Layout 30 restore reuses the map-backed cache and adopts the backed-up progress. */
  @Test
  public void layout30RestoreAdoptsProgressWithoutReplacingCache() throws Exception {
    assertRestoreAdoptsProgress(StorageFormat.LAYOUT_30);
  }

  private void assertRestoreAdoptsProgress(StorageFormat format) throws Exception {
    createDiskImage(format);
    var backupDirectory = Files.createDirectory(directory.resolve("backup"));
    var map = directory.resolve(DATABASE).resolve("name_id_map_v3.cm");
    assertTrue(Files.exists(map));
    try (var youTrackDB = openManager();
        var session = youTrackDB.open(DATABASE, ADMIN, ADMIN)) {
      var storage = (DiskStorage) session.getStorage();
      var cache = (WOWCache) storage.getWriteCache();
      assertEquals(format, storage.getStorageFormat());
      var manager = session.getSharedContext().getIndexManager();
      var index = manager.getIndex("OUser.name");
      var lifecycle =
          session.computeInTx(
              tx -> tx.loadEntity(index.getIdentity()).getLink(Index.LIFECYCLE_RECORD));
      var store = storage.getIndexBuildStateStore();
      var initial = store.read(index.getIdentity(), lifecycle);
      var state = initial.buildState();
      var backedUpState = lifecycleState(state, 31, 77L);
      var backedUp = store.publish(index.getIdentity(), lifecycle, initial, backedUpState);
      var firstHolder = storage.getIndexLifecycle(index.getIdentity());

      var storageIdentity = storage.getStorageIdentity();
      var lineageIdentity = storage.getStorageLineageIdentity();
      storage.backup(backupDirectory);
      store.publish(
          index.getIdentity(), lifecycle, backedUp, lifecycleState(backedUpState, 99, null));
      storage.restoreFromBackup(backupDirectory, null);
      manager.reload(session);

      assertSame(cache, storage.getWriteCache());
      assertEquals(format, storage.getStorageFormat());
      assertTrue(Files.exists(map));
      assertEquals(storageIdentity, storage.getStorageIdentity());
      assertNotEquals(lineageIdentity, storage.getStorageLineageIdentity());
      assertThrows(IllegalStateException.class, firstHolder::get);
      var restoredIndex = manager.getIndex("OUser.name");
      var restored = storage.getIndexLifecycle(restoredIndex.getIdentity()).snapshot();
      assertNotSame(firstHolder, storage.getIndexLifecycle(restoredIndex.getIdentity()));
      assertEquals(IndexLifecycle.EXISTS, restored.lifecycle());
      assertEquals(31, restored.buildState().completedUnits());
      assertEquals(null, restored.buildState().ownerEpoch());
      var durable = store.read(restoredIndex.getIdentity(), lifecycle);
      assertEquals(31, durable.buildState().completedUnits());
      assertEquals(Long.valueOf(77), durable.buildState().ownerEpoch());
      assertEquals(backedUp.recordVersion(), durable.recordVersion());
      assertEquals(
          storage.getStorageLineageIdentity(),
          authority().readActiveRequired().lineageIdentity());
    }
  }

  /** Map-free layout 31 restore reuses the logical page-file cache and adopts the backed-up progress. */
  @Test
  public void layout31RestoreAdoptsProgressWithoutReplacingCache() throws Exception {
    createDiskImage(StorageFormat.LAYOUT_31);
    var backupDirectory = Files.createDirectory(directory.resolve("backup"));
    var map = directory.resolve(DATABASE).resolve("name_id_map_v3.cm");
    assertTrue(Files.notExists(map, LinkOption.NOFOLLOW_LINKS));
    try (var youTrackDB = openManager();
        var session = youTrackDB.open(DATABASE, ADMIN, ADMIN)) {
      var storage = (DiskStorage) session.getStorage();
      var cache = (WOWCache) storage.getWriteCache();
      assertEquals(StorageFormat.LAYOUT_31, storage.getStorageFormat());
      assertTrue(cache.usesLogicalPageFiles());
      var manager = session.getSharedContext().getIndexManager();
      var index = manager.getIndex("OUser.name");
      var lifecycle =
          session.computeInTx(
              tx -> tx.loadEntity(index.getIdentity()).getLink(Index.LIFECYCLE_RECORD));
      var store = storage.getIndexBuildStateStore();
      var initial = store.read(index.getIdentity(), lifecycle);
      var state = initial.buildState();
      var backedUpState = lifecycleState(state, 31, 77L);
      var backedUp = store.publish(index.getIdentity(), lifecycle, initial, backedUpState);
      var firstHolder = storage.getIndexLifecycle(index.getIdentity());

      var storageIdentity = storage.getStorageIdentity();
      var lineageIdentity = storage.getStorageLineageIdentity();
      storage.backup(backupDirectory);
      store.publish(
          index.getIdentity(), lifecycle, backedUp, lifecycleState(backedUpState, 99, null));
      storage.restoreFromBackup(backupDirectory, null);
      manager.reload(session);

      assertSame(cache, storage.getWriteCache());
      assertEquals(StorageFormat.LAYOUT_31, storage.getStorageFormat());
      assertTrue(cache.usesLogicalPageFiles());
      assertTrue(Files.notExists(map, LinkOption.NOFOLLOW_LINKS));
      assertEquals(storageIdentity, storage.getStorageIdentity());
      assertNotEquals(lineageIdentity, storage.getStorageLineageIdentity());
      assertThrows(IllegalStateException.class, firstHolder::get);
      var restoredIndex = manager.getIndex("OUser.name");
      var restored = storage.getIndexLifecycle(restoredIndex.getIdentity()).snapshot();
      assertNotSame(firstHolder, storage.getIndexLifecycle(restoredIndex.getIdentity()));
      assertEquals(IndexLifecycle.EXISTS, restored.lifecycle());
      assertEquals(31, restored.buildState().completedUnits());
      assertEquals(null, restored.buildState().ownerEpoch());
      var durable = store.read(restoredIndex.getIdentity(), lifecycle);
      assertEquals(31, durable.buildState().completedUnits());
      assertEquals(Long.valueOf(77), durable.buildState().ownerEpoch());
      assertEquals(backedUp.recordVersion(), durable.recordVersion());
      assertEquals(
          storage.getStorageLineageIdentity(),
          authority().readActiveRequired().lineageIdentity());
    }
  }

  private static IndexBuildState lifecycleState(
      IndexBuildState state, long completedUnits, Long ownerEpoch) {
    return new IndexBuildState(
        state.formatVersion(),
        state.descriptorIdentity(),
        state.lifecycle(),
        state.buildIncarnation(),
        ownerEpoch,
        state.completionCut(),
        completedUnits,
        state.suspended(),
        state.failure(),
        state.failureMessage());
  }

  /** Activation wraps an authority read failure with the creation context. */
  @Test
  public void activationWrapsBootstrapAuthorityFailure() throws Exception {
    try (var youTrackDB = createDatabase();
        var session = youTrackDB.open(DATABASE, ADMIN, ADMIN)) {
      var storage = (DiskStorage) session.getStorage();
      deleteAuthorityFiles();
      var failure = assertThrows(
          StorageException.class,
          () -> storage.activateBootstrapSnapshot(
              "Cannot activate the storage bootstrap birth"));

      assertEquals(
          "Cannot activate the storage bootstrap birth\r\n\tDB Name=\"bootstrapWiring\"",
          failure.getMessage());
    }
  }

  /** Restore publication wraps an authority read failure with the restore context. */
  @Test
  public void lineageReplacementWrapsBootstrapAuthorityFailure() throws Exception {
    try (var youTrackDB = createDatabase();
        var session = youTrackDB.open(DATABASE, ADMIN, ADMIN)) {
      var storage = (DiskStorage) session.getStorage();
      deleteAuthorityFiles();
      var failure = assertThrows(StorageException.class, storage::beginLineageReplacement);

      assertEquals(
          "Cannot publish the storage restore authority\r\n\tDB Name=\"bootstrapWiring\"",
          failure.getMessage());
    }
  }

  /** Drop removes bootstrap authority and permits creating the same database name again. */
  @Test
  public void dropThenCreateWithSameNameSucceeds() throws Exception {
    try (var youTrackDB = createDatabase()) {
      youTrackDB.drop(DATABASE);
      assertFalse(Files.exists(directory.resolve(DATABASE)));

      youTrackDB.create(DATABASE, DatabaseType.DISK, ADMIN, ADMIN, ADMIN);
      try (var session = youTrackDB.open(DATABASE, ADMIN, ADMIN)) {
        assertEquals(DATABASE, session.getDatabaseName());
      }
    }
  }

  /** Real creation reports a failed durable birth move and leaves no openable storage. */
  @Test
  public void failedBirthPublicationLeavesNoActiveAuthority() throws Exception {
    var storageDirectory = directory.resolve(DATABASE);
    try (var failedPublication = BootstrapMetadataTestSupport.failNextPublication();
        var youTrackDB = openManager()) {
      var failure = assertThrows(
          RuntimeException.class,
          () -> youTrackDB.create(DATABASE, DatabaseType.DISK, ADMIN, ADMIN, ADMIN));

      assertTrue(hasCauseMessage(failure, "Cannot publish the storage bootstrap birth"));
      assertTrue(hasCauseMessage(failure, "injected birth publication failure"));
      assertTrue(failedPublication.candidateObserved().get());
    }

    assertFalse(hasActiveAuthorityFile(storageDirectory));
    try (var youTrackDB = openManager()) {
      assertThrows(RuntimeException.class, () -> youTrackDB.open(DATABASE, ADMIN, ADMIN));
    }
  }

  /** Runs the abrupt-stop half of one crash test named by the first argument. */
  public static void main(String[] arguments) throws Exception {
    if (arguments.length != 3) {
      throw new IllegalArgumentException("Expected a child mode, root path, and handshake path");
    }
    var root = Path.of(arguments[1]);
    var handshake = Path.of(arguments[2]);
    switch (arguments[0]) {
      case CRASH_CHILD_ARGUMENT -> restoreAndHalt(root, handshake);
      case BIRTH_CHILD_ARGUMENT -> birthAndHalt(root, handshake);
      case DIRTY_CHILD_ARGUMENT -> commitAndHalt(root, handshake);
      case COMMIT_RACE_CHILD_ARGUMENT -> commitRaceAndHalt(root, handshake);
      case RECOVERY_CHILD_ARGUMENT -> commitForRecoveryAndHalt(root);
      default -> throw new IllegalArgumentException("Unknown child mode " + arguments[0]);
    }
  }

  /** Creates a database through the normal genesis path and halts without closing. */
  private static void birthAndHalt(Path root, Path handshake) throws Exception {
    var manager = (YouTrackDBImpl) YourTracks.instance(root.toString());
    manager.create(DATABASE, DatabaseType.DISK);
    var storage = ((YouTrackDBInternalEmbedded) manager.internal).getStorage(DATABASE);
    reportMark(handshake, storage.getIdGen().getLastId());
    Runtime.getRuntime().halt(0);
  }

  /** Restores a fresh target, reports the post-restore mark, and halts. */
  private static void restoreAndHalt(Path root, Path handshake) throws Exception {
    var backup = Files.createDirectory(root.resolve("crash-backup"));

    try (var sourceManager = (YouTrackDBImpl) YourTracks.instance(root.toString())) {
      sourceManager.create(DATABASE, DatabaseType.DISK, ADMIN, ADMIN, ADMIN);
      try (var source = sourceManager.open(DATABASE, ADMIN, ADMIN)) {
        ((AbstractStorage) source.getStorage()).backup(backup);
      }
    }

    DiskStorage.setRestoreBarrierActionForTesting(storage -> storage.getIdGen().nextId());
    var restoredManager = (YouTrackDBImpl) YourTracks.instance(root.toString());
    restoredManager.restore(RESTORED_DATABASE, backup.toString());
    var restored =
        ((YouTrackDBInternalEmbedded) restoredManager.internal).getStorage(RESTORED_DATABASE);
    var highestIssued = restored.getIdGen().getLastId();
    reportMark(handshake, highestIssued);
    Runtime.getRuntime().halt(0);
  }

  /**
   * Commits transactions, reports the mark reached before its last commits, and halts.
   *
   * <p>The manager stays open on purpose, so the halt leaves a dirty image for recovery. The
   * explicit log flush makes the last commits readable by the parent process. A checkpoint would
   * clear the dirty marker instead and would remove the recovery this child prepares.
   */
  private static void commitAndHalt(Path root, Path handshake) throws Exception {
    var manager = (YouTrackDBImpl) YourTracks.instance(root.toString());
    manager.create(DIRTY_DATABASE, DatabaseType.DISK, ADMIN, ADMIN, ADMIN);
    var session = manager.open(DIRTY_DATABASE, ADMIN, ADMIN);
    var storage = (AbstractStorage) session.getStorage();
    session.getMetadata().getSchema().createClass(DIRTY_CLASS);

    commitEntities(session, DIRTY_COMMITS_BEFORE_REPORT);
    var reportedMark = storage.getIdGen().getLastId();
    commitEntities(session, DIRTY_COMMITS_AFTER_REPORT);
    storage.getWALInstance().flush();

    reportMark(handshake, reportedMark);
    Runtime.getRuntime().halt(0);
  }

  private static void commitForRecoveryAndHalt(Path root) {
    var manager = (YouTrackDBImpl) YourTracks.instance(root.toString(), forceConfig());
    var session = manager.open(DATABASE, ADMIN, ADMIN);
    var storage = (DiskStorage) session.getStorage();
    storage.getWriteCache().pauseBackgroundFlush();
    session.executeInTx(tx -> session.newEntity("Replay").setProperty("value", "redo"));
    storage.getWALInstance().flush();
    Runtime.getRuntime().halt(0);
  }

  /** Pause a prepared commit, checkpoint its old mark, then halt after its later timestamp. */
  private static void commitRaceAndHalt(Path root, Path handshake) throws Exception {
    var manager = (YouTrackDBImpl) YourTracks.instance(root.toString());
    manager.create(DATABASE, DatabaseType.DISK, ADMIN, ADMIN, ADMIN);
    var setup = manager.open(DATABASE, ADMIN, ADMIN);
    setup.getMetadata().getSchema().createClass("WindowCommit");
    var writer = manager.open(DATABASE, ADMIN, ADMIN);
    var storage = (DiskStorage) setup.getStorage();
    var prepared = new CountDownLatch(1);
    var proceed = new CountDownLatch(1);
    storage.setBeforeCommitApplyActionForTesting(() -> {
      prepared.countDown();
      await(proceed);
    });
    var commit = CompletableFuture.runAsync(() -> {
      writer.begin();
      writer.newEntity("WindowCommit").setProperty("payload", "raced");
      writer.commit();
    });
    try {
      if (!prepared.await(15, TimeUnit.SECONDS)) {
        throw new AssertionError("commit did not reach the pre-admission pause");
      }
      storage.synch();
      if (durableDirty(storage)) {
        throw new AssertionError("checkpoint did not clear the indication");
      }
      // Widen the distance from the checkpoint floor so a skipped replay cannot pass by chance.
      for (var i = 0; i < 1_000; i++) {
        storage.getIdGen().nextId();
      }
    } finally {
      proceed.countDown();
    }
    commit.get(15, TimeUnit.SECONDS);
    var committedMark = storage.getIdGen().getLastId();
    storage.getWALInstance().flush();
    reportMark(handshake, committedMark);
    Runtime.getRuntime().halt(0);
  }

  private static void commitEntities(DatabaseSessionEmbedded session, int count) {
    for (var index = 0; index < count; index++) {
      session.begin();
      var entity = (EntityImpl) session.newEntity(DIRTY_CLASS);
      entity.setProperty("payload", index);
      session.commit();
    }
  }

  private static void reportMark(Path handshake, long mark) throws Exception {
    Files.writeString(
        handshake,
        Long.toString(mark),
        StandardOpenOption.CREATE_NEW,
        StandardOpenOption.WRITE);
    try (var channel = FileChannel.open(handshake, StandardOpenOption.WRITE)) {
      channel.force(true);
    }
  }

  /**
   * Runs one crash child to completion and fails the calling test on any child problem.
   *
   * <p>The method drains child output on another thread, so a full pipe buffer cannot block the
   * child. The timeout path terminates the child forcibly and waits for that termination.
   */
  private void runCrashChild(String mode, Path handshake) throws Exception {
    var process = startCrashChild(mode, directory, handshake);
    var outputRead =
        CompletableFuture.supplyAsync(
            () -> {
              try {
                return process.getInputStream().readAllBytes();
              } catch (Exception failure) {
                throw new RuntimeException(failure);
              }
            });
    try {
      assertTrue(mode + " child timed out", process.waitFor(90, TimeUnit.SECONDS));
      var output = new String(outputRead.get(10, TimeUnit.SECONDS));
      assertEquals(mode + " child failed: " + output, 0, process.exitValue());
    } finally {
      if (process.isAlive()) {
        process.destroyForcibly();
      }
      assertTrue(mode + " child did not terminate", process.waitFor(10, TimeUnit.SECONDS));
    }
  }

  private static Process startCrashChild(String mode, Path root, Path handshake) throws Exception {
    var javaExecutable = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    var testClasspath =
        System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
    return new ProcessBuilder(
        javaExecutable,
        "-Dyoutrackdb.storage.diskCache.pageSize="
            + com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.ProcessPageSize
                .kibibytes(),
        "-cp",
        testClasspath,
        DiskStorageBootstrapWiringTest.class.getName(),
        mode,
        root.toString(),
        handshake.toString())
        .redirectErrorStream(true)
        .start();
  }

  /** Creates a second disk image with the same name to exercise path-scoped open hooks. */
  private Path createOtherStorageWithSameName() throws IOException {
    var otherRoot = Files.createDirectory(directory.resolve("other-root"));
    try (var other = (YouTrackDBImpl) YourTracks.instance(otherRoot.toString())) {
      other.create(DATABASE, DatabaseType.DISK, ADMIN, ADMIN, ADMIN);
    }
    return otherRoot;
  }

  private YouTrackDBImpl createDatabase() {
    var youTrackDB = openManager();
    youTrackDB.create(DATABASE, DatabaseType.DISK, ADMIN, ADMIN, ADMIN);
    return youTrackDB;
  }

  private YouTrackDBImpl openManager() {
    return (YouTrackDBImpl) YourTracks.instance(directory.toString());
  }

  private StorageBootstrapMetadata authority() throws Exception {
    return new StorageBootstrapMetadata(
        directory.resolve(DATABASE), new FeatureFormatIdentity(1));
  }

  private StorageBootstrapMetadata restoredAuthority() throws Exception {
    return new StorageBootstrapMetadata(
        directory.resolve(RESTORED_DATABASE), new FeatureFormatIdentity(1));
  }

  private StorageBootstrapMetadata dirtyAuthority() throws Exception {
    return new StorageBootstrapMetadata(
        directory.resolve(DIRTY_DATABASE), new FeatureFormatIdentity(1));
  }

  private void deleteAuthorityFiles() throws Exception {
    try (var paths = Files.list(directory.resolve(DATABASE))) {
      for (var path : paths.filter(
          candidate -> candidate.getFileName().toString().startsWith("storage-bootstrap-"))
          .toList()) {
        Files.delete(path);
      }
    }
  }

  private static boolean hasCauseMessage(Throwable failure, String expectedMessage) {
    for (var current = failure; current != null; current = current.getCause()) {
      if (current.getMessage() != null && current.getMessage().contains(expectedMessage)) {
        return true;
      }
    }
    return false;
  }

  private static boolean hasActiveAuthorityFile(Path storageDirectory) throws Exception {
    if (!Files.exists(storageDirectory)) {
      return false;
    }
    try (var paths = Files.list(storageDirectory)) {
      return paths.anyMatch(path -> path.getFileName().toString().matches(
          "storage-bootstrap-[0-2]\\.bsm"));
    }
  }
}
