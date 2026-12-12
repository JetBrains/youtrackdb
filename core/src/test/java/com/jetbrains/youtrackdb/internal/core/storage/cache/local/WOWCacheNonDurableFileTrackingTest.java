package com.jetbrains.youtrackdb.internal.core.storage.cache.local;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.SequentialTest;
import com.jetbrains.youtrackdb.internal.common.collection.closabledictionary.ClosableLinkedContainer;
import com.jetbrains.youtrackdb.internal.common.directmemory.ByteBufferPool;
import com.jetbrains.youtrackdb.internal.common.directmemory.PageFrame;
import com.jetbrains.youtrackdb.internal.common.io.IOUtils;
import com.jetbrains.youtrackdb.internal.common.types.ModifiableBoolean;
import com.jetbrains.youtrackdb.internal.core.config.ContextConfiguration;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.exception.StorageException;
import com.jetbrains.youtrackdb.internal.core.storage.ChecksumMode;
import com.jetbrains.youtrackdb.internal.core.storage.cache.CachePointer;
import com.jetbrains.youtrackdb.internal.core.storage.cache.WriteCache.RecoveryFilePermission;
import com.jetbrains.youtrackdb.internal.core.storage.cache.chm.LockFreeReadCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.doublewritelog.DoubleWriteLog;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.doublewritelog.DoubleWriteLogNoOP;
import com.jetbrains.youtrackdb.internal.core.storage.fs.File;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.StorageBirthTestSupport;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileIdentity;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileNames;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileRole;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.base.DurablePage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.LogSequenceNumber;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.cas.CASDiskWriteAheadLog;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.AsynchronousFileChannel;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.junit.experimental.categories.Category;
import org.mockito.MockedStatic;

/**
 * Tests the in-memory non-durable file tracking in WOWCache: addFile with nonDurable flag,
 * isNonDurable queries, deleteFile cleanup, and close() clearing.
 *
 * <p>Tagged {@link SequentialTest} because {@link #beforeClass()} mutates two
 * {@link GlobalConfiguration} flags ({@code STORAGE_EXCLUSIVE_FILE_ACCESS}, {@code FILE_LOCK})
 * without per-method save/restore. {@link #afterClass()} captures the pre-test values in
 * {@link #beforeClass()} and restores them so a parallel surefire fork running afterwards is
 * not affected by the leak.
 */
@Category(SequentialTest.class)
public class WOWCacheNonDurableFileTrackingTest {

  private static final int PAGE_SIZE = DurablePage.NEXT_FREE_POSITION + 8;
  private static final long PAGES_FLUSH_INTERVAL = 10L;
  private static final int SHUTDOWN_TIMEOUT = 10_000;
  private static final long EXCLUSIVE_WRITE_CACHE_MAX_SIZE = 100L;

  private static Path storagePath;
  private static String storageName;
  private static final ByteBufferPool bufferPool = new ByteBufferPool(PAGE_SIZE);

  // Pre-test snapshot of the two GlobalConfiguration flags this class mutates. Captured in
  // beforeClass() and restored in afterClass() so the leak does not affect later tests.
  private static Object savedExclusiveFileAccess;
  private static Object savedFileLock;

  private CASDiskWriteAheadLog writeAheadLog;
  private WOWCache wowCache;
  private ClosableLinkedContainer<Long, File> files;

  /** A blocked primary write leaves a newer shadow, but a valid primary still wins on reopen. */
  @Test
  public void ordinaryRegistrySavesShadowBeforePrimaryAndReopensWithPrimaryPreference()
      throws Exception {
    for (var format : new StorageFormat[] {StorageFormat.LAYOUT_29, StorageFormat.LAYOUT_30}) {
      var root = Files.createDirectory(storagePath.resolve("layout-" + format.layoutVersion()));
      var directory = root.resolve("registry");
      var primary = directory.resolve("non_durable_files.cm");
      var shadow = directory.resolve("non_durable_files_shadow.cm");
      var first = new PageFileIdentity(PageFileRole.RECORD_DATA, 12000);
      var second = new PageFileIdentity(PageFileRole.RECORD_DATA, 12001);
      String firstName = format != StorageFormat.LAYOUT_29 ? PageFileNames.layout28(first)
          : "first.pcl";
      String secondName = format != StorageFormat.LAYOUT_29 ? PageFileNames.layout28(second)
          : "second.pcl";
      byte[] older;
      byte[] newer;
      try (var manager = (YouTrackDBImpl) YourTracks.instance(root.toString())) {
        try (var selection =
            StorageBirthTestSupport.selectBirthFormat(manager, "registry", format)) {
          manager.create("registry", DatabaseType.DISK, "admin", "admin", "admin");
        }
        try (var session = manager.open("registry", "admin", "admin")) {
          var cache = (WOWCache) session.getStorage().getWriteCache();
          assertEquals(format, session.getStorage().getStorageFormat());
          cache.addFile(firstName, cache.externalFileId(first.internalId()), true);
          older = Files.readAllBytes(primary);
          Files.delete(primary);
          Files.createDirectory(primary);
          try {
            assertThrows(IOException.class,
                () -> cache.addFile(secondName, cache.externalFileId(second.internalId()), true));
            assertTrue(cache.exists(secondName));
            assertTrue(cache.isNonDurable(cache.externalFileId(second.internalId())));
            newer = Files.readAllBytes(shadow);
            assertFalse(java.util.Arrays.equals(older, newer));
          } finally {
            Files.delete(primary);
          }
        }
      }

      for (boolean hasPrimary : new boolean[] {true, false}) {
        Files.write(shadow, newer);
        if (hasPrimary) {
          Files.write(primary, older);
        } else {
          Files.deleteIfExists(primary);
        }
        try (var manager = (YouTrackDBImpl) YourTracks.instance(root.toString());
            var session = manager.open("registry", "admin", "admin")) {
          var cache = session.getStorage().getWriteCache();
          assertEquals(format, session.getStorage().getStorageFormat());
          assertTrue(cache.exists(secondName));
          assertTrue(cache.isNonDurable(cache.externalFileId(first.internalId())));
          assertEquals(!hasPrimary, cache.isNonDurable(cache.externalFileId(second.internalId())));
        }
      }
    }
  }

  /** A stopped first save truncates the fallback shadow before it can create a new primary. */
  @Test
  public void ordinaryFirstRegistryWriteAfterFallbackCanLoseTheShadow() throws Exception {
    for (var format : new StorageFormat[] {StorageFormat.LAYOUT_29, StorageFormat.LAYOUT_30}) {
      var root = Files.createDirectory(storagePath.resolve("fallback-" + format.layoutVersion()));
      var directory = root.resolve("registry");
      var primary = directory.resolve("non_durable_files.cm");
      var shadow = directory.resolve("non_durable_files_shadow.cm");
      var first = new PageFileIdentity(PageFileRole.RECORD_DATA, 12000);
      var second = new PageFileIdentity(PageFileRole.RECORD_DATA, 12001);
      var firstName = format != StorageFormat.LAYOUT_29 ? PageFileNames.layout28(first)
          : "first.pcl";
      var secondName = format != StorageFormat.LAYOUT_29 ? PageFileNames.layout28(second)
          : "second.pcl";
      try (var manager = (YouTrackDBImpl) YourTracks.instance(root)) {
        try (var selection =
            StorageBirthTestSupport.selectBirthFormat(manager, "registry", format)) {
          manager.create("registry", DatabaseType.DISK, "admin", "admin", "admin");
        }
        try (var session = manager.open("registry", "admin", "admin")) {
          var cache = (WOWCache) session.getStorage().getWriteCache();
          cache.addFile(firstName, cache.externalFileId(first.internalId()), true);
        }
      }

      Files.delete(primary);
      assertTrue(Files.size(shadow) > 0);
      byte[] failedShadow;
      try (var manager = (YouTrackDBImpl) YourTracks.instance(root);
          var session = manager.open("registry", "admin", "admin")) {
        var cache = (WOWCache) session.getStorage().getWriteCache();
        assertEquals(format, session.getStorage().getStorageFormat());
        assertTrue(cache.isNonDurable(cache.externalFileId(first.internalId())));

        long secondId = cache.externalFileId(second.internalId());
        var failure = new IOException("first registry write stopped");
        try (var io = mockStatic(IOUtils.class, CALLS_REAL_METHODS)) {
          io.when(() -> IOUtils.writeByteBuffer(any(ByteBuffer.class), any(FileChannel.class),
              eq(0L))).thenThrow(failure);
          assertSame(failure,
              assertThrows(IOException.class, () -> cache.addFile(secondName, secondId, true)));
        }
        assertTrue(cache.exists(secondId));
        assertTrue(cache.isNonDurable(secondId));
        assertFalse(Files.exists(primary));
        failedShadow = Files.readAllBytes(shadow);
        assertEquals("the first write must reach the open with truncate", 0, failedShadow.length);
      }

      // Clean close may rewrite the side files. Present the actual failed-write bytes to a
      // fresh reader, while keeping the real map and page files from the closed storage.
      Files.deleteIfExists(primary);
      Files.write(shadow, failedShadow);
      try (var manager = (YouTrackDBImpl) YourTracks.instance(root);
          var session = manager.open("registry", "admin", "admin")) {
        assertEquals(format, session.getStorage().getStorageFormat());
        var cache = session.getStorage().getWriteCache();
        for (var name : new String[] {firstName, secondName}) {
          assertTrue(cache.exists(name));
          assertFalse(cache.isNonDurable(cache.fileIdByName(name)));
        }
      }
    }
  }

  @Test
  public void layout31RegistryDoesNotPublishFailedCandidateAndKeepsPrimaryPreference()
      throws Exception {
    var root = Files.createDirectory(storagePath.resolve("logical-registry"));
    var directory = root.resolve("registry");
    var primary = directory.resolve("non_durable_files.cm");
    var shadow = directory.resolve("non_durable_files_shadow.cm");
    var first = new PageFileIdentity(PageFileRole.RECORD_DATA, 12000);
    var second = new PageFileIdentity(PageFileRole.RECORD_DATA, 12001);
    byte[] older;
    byte[] newer;
    try (var manager = (YouTrackDBImpl) YourTracks.instance(root)) {
      createLayout31RegistryDatabase(manager);
      try (var session = manager.open("registry", "admin", "admin")) {
        var cache = session.getStorage().getWriteCache();
        assertTrue(cache.usesLogicalPageFiles());
        cache.addFile(PageFileNames.layout28(first), first.internalId(), true);
        older = Files.readAllBytes(primary);
        Files.delete(primary);
        Files.createDirectory(primary);
        try {
          long id = cache.externalFileId(second.internalId());
          assertThrows(IOException.class,
              () -> cache.addFile(PageFileNames.layout28(second), id, true));
          assertFalse(cache.exists(id));
          assertFalse(cache.isNonDurable(id));
          newer = Files.readAllBytes(shadow);
          assertFalse(java.util.Arrays.equals(older, newer));
        } finally {
          Files.delete(primary);
        }
      }
    }
    for (boolean hasPrimary : new boolean[] {true, false}) {
      Files.write(shadow, newer);
      if (hasPrimary) {
        Files.write(primary, older);
      } else {
        Files.deleteIfExists(primary);
      }
      try (var manager = (YouTrackDBImpl) YourTracks.instance(root);
          var session = manager.open("registry", "admin", "admin")) {
        var cache = session.getStorage().getWriteCache();
        assertTrue(cache.usesLogicalPageFiles());
        assertFalse(cache.exists(cache.externalFileId(second.internalId())));
        assertTrue(cache.isNonDurable(cache.externalFileId(first.internalId())));
        assertEquals(!hasPrimary, cache.isNonDurable(cache.externalFileId(second.internalId())));
      }
    }
  }

  @Test
  public void layout31FallbackAndInterruptedRegistrySaveKeepRecoveryEvidence() throws Exception {
    var root = Files.createDirectory(storagePath.resolve("logical-fallback"));
    var directory = root.resolve("registry");
    var primary = directory.resolve("non_durable_files.cm");
    var shadow = directory.resolve("non_durable_files_shadow.cm");
    var first = new PageFileIdentity(PageFileRole.RECORD_DATA, 12000);
    var second = new PageFileIdentity(PageFileRole.RECORD_DATA, 12001);
    try (var manager = (YouTrackDBImpl) YourTracks.instance(root)) {
      createLayout31RegistryDatabase(manager);
      try (var session = manager.open("registry", "admin", "admin")) {
        var cache = session.getStorage().getWriteCache();
        assertTrue(cache.usesLogicalPageFiles());
        cache.addFile(PageFileNames.layout28(first), first.internalId(), true);
      }
    }

    Files.delete(primary);
    var originalShadow = Files.readAllBytes(shadow);
    assertTrue(originalShadow.length > 0);
    try (var manager = (YouTrackDBImpl) YourTracks.instance(root);
        var session = manager.open("registry", "admin", "admin")) {
      var cache = session.getStorage().getWriteCache();
      assertTrue(cache.usesLogicalPageFiles());
      assertTrue(cache.isNonDurable(cache.externalFileId(first.internalId())));
      // Opening storage can reconstruct auxiliary files and repair the registry first.
      var writeTarget = Files.isRegularFile(primary) ? shadow : primary;
      var survivor = writeTarget.equals(primary) ? shadow : primary;
      org.junit.Assert.assertArrayEquals(originalShadow, Files.readAllBytes(survivor));
      long secondId = cache.externalFileId(second.internalId());
      var failure = new IOException("first registry write stopped");
      try (var io = mockStatic(IOUtils.class, CALLS_REAL_METHODS)) {
        io.when(() -> IOUtils.writeByteBuffer(any(ByteBuffer.class), any(FileChannel.class),
            eq(0L))).thenThrow(failure);
        assertSame(failure, assertThrows(IOException.class,
            () -> cache.addFile(PageFileNames.layout28(second), secondId, true)));
      }
      assertFalse(cache.exists(secondId));
      assertFalse(cache.isNonDurable(secondId));
      assertEquals(0, Files.size(writeTarget));
      org.junit.Assert.assertArrayEquals(originalShadow, Files.readAllBytes(survivor));
    }
  }

  private static void createLayout31RegistryDatabase(YouTrackDBImpl manager) throws Exception {
    try (var selection = StorageBirthTestSupport.selectBirthFormat(
        manager, "registry", StorageFormat.LAYOUT_31)) {
      manager.create("registry", DatabaseType.DISK, "admin", "admin", "admin");
    }
  }

  @BeforeClass
  public static void beforeClass() {
    // Snapshot before mutating so afterClass() can restore the exact pre-test values
    savedExclusiveFileAccess = GlobalConfiguration.STORAGE_EXCLUSIVE_FILE_ACCESS.getValue();
    savedFileLock = GlobalConfiguration.FILE_LOCK.getValue();
    GlobalConfiguration.STORAGE_EXCLUSIVE_FILE_ACCESS.setValue(false);
    GlobalConfiguration.FILE_LOCK.setValue(false);
    var buildDirectory = System.getProperty("buildDirectory", ".");
    storageName = "WOWCacheNonDurableTest";
    storagePath = Paths.get(buildDirectory).resolve(storageName);
  }

  @AfterClass
  public static void afterClass() {
    try {
      bufferPool.clear();
    } finally {
      // Restore the pre-test values even when buffer cleanup fails.
      if (savedExclusiveFileAccess != null) {
        GlobalConfiguration.STORAGE_EXCLUSIVE_FILE_ACCESS.setValue(savedExclusiveFileAccess);
      }
      if (savedFileLock != null) {
        GlobalConfiguration.FILE_LOCK.setValue(savedFileLock);
      }
    }
  }

  @Before
  public void setUp() throws Exception {
    cleanUp();

    Files.createDirectories(storagePath);
    files = new ClosableLinkedContainer<>(1024);

    writeAheadLog =
        new CASDiskWriteAheadLog(
            storageName,
            storagePath,
            storagePath,
            ContextConfiguration.WAL_DEFAULT_NAME,
            12_000,
            128,
            null,
            null,
            Integer.MAX_VALUE,
            Integer.MAX_VALUE,
            25,
            true,
            Locale.US,
            -1,
            1000,
            false,
            false,
            true,
            10);
    wowCache =
        new WOWCache(
            PAGE_SIZE,
            false,
            bufferPool,
            writeAheadLog,
            new DoubleWriteLogNoOP(),
            PAGES_FLUSH_INTERVAL,
            SHUTDOWN_TIMEOUT,
            EXCLUSIVE_WRITE_CACHE_MAX_SIZE,
            storagePath,
            storageName,
            files,
            1,
            ContextConfiguration.DOUBLE_WRITE_LOG_DEFAULT_NAME,
            ChecksumMode.StoreAndVerify,
            null,
            null,
            false,
            Executors.newCachedThreadPool());
    wowCache.loadRegisteredFiles();
  }

  @After
  public void tearDown() throws Exception {
    cleanUp();
  }

  private void resetRegistryFixture() throws IOException {
    cleanUp();
    Files.createDirectories(storagePath);
  }

  private void cleanUp() throws IOException {
    if (wowCache != null) {
      wowCache.delete();
      wowCache = null;
    }
    if (writeAheadLog != null) {
      writeAheadLog.delete();
      writeAheadLog = null;
    }
    if (storagePath != null && Files.exists(storagePath)) {
      try (var stream = Files.walk(storagePath)) {
        stream
            .sorted(java.util.Comparator.reverseOrder())
            .forEach(
                p -> {
                  try {
                    Files.deleteIfExists(p);
                  } catch (IOException e) {
                    // best-effort cleanup
                  }
                });
      }
    }
  }

  /**
   * Verifies that a file added with nonDurable=true is reported as non-durable by isNonDurable,
   * while a file added with nonDurable=false (or via the 2-arg addFile) is reported as durable.
   */
  @Test
  public void testAddFileWithNonDurableFlag() throws IOException {
    // Add a durable file via the standard 2-arg addFile
    final var durableFileId = wowCache.addFile("durable.tst");
    assertFalse(
        "File added via 2-arg addFile should be durable",
        wowCache.isNonDurable(durableFileId));

    // Add a non-durable file via the 3-arg addFile
    final var bookedId = wowCache.bookFileId("nonDurable.tst");
    final var nonDurableFileId =
        wowCache.addFile("nonDurable.tst", bookedId, true);
    assertTrue(
        "File added with nonDurable=true should be non-durable",
        wowCache.isNonDurable(nonDurableFileId));
  }

  /**
   * Verifies that a file added with nonDurable=false via the 3-arg overload is reported as
   * durable, identical to using the 2-arg addFile.
   */
  @Test
  public void testAddFileWithNonDurableFalse() throws IOException {
    final var bookedId = wowCache.bookFileId("durableExplicit.tst");
    final var fileId = wowCache.addFile("durableExplicit.tst", bookedId, false);
    assertFalse(
        "File added with nonDurable=false should be durable",
        wowCache.isNonDurable(fileId));
  }

  /**
   * Verifies that isNonDurable returns false for an unknown/non-existent file ID, which is the
   * safe fallback (treat as durable).
   */
  @Test
  public void testIsNonDurableForUnknownFileReturnsFalse() {
    // An arbitrary file ID that was never registered
    assertFalse(
        "isNonDurable should return false for unknown file IDs",
        wowCache.isNonDurable(999_999L));
  }

  /**
   * Verifies that deleting a non-durable file removes it from the non-durable registry, so
   * isNonDurable returns false after deletion.
   */
  @Test
  public void testDeleteFileRemovesFromNonDurableRegistry() throws IOException {
    final var bookedId = wowCache.bookFileId("toDelete.tst");
    final var fileId = wowCache.addFile("toDelete.tst", bookedId, true);
    assertTrue(wowCache.isNonDurable(fileId));

    wowCache.deleteFile(fileId);

    assertFalse(
        "isNonDurable should return false after the non-durable file is deleted",
        wowCache.isNonDurable(fileId));
  }

  /**
   * Verifies that deleting a durable file does not affect the non-durable registry (no crash,
   * no spurious entries).
   */
  @Test
  public void testDeleteDurableFileDoesNotAffectNonDurableRegistry() throws IOException {
    final var durableId = wowCache.addFile("durableToDelete.tst");
    final var bookedNdId = wowCache.bookFileId("ndFile.tst");
    final var ndFileId = wowCache.addFile("ndFile.tst", bookedNdId, true);

    // Delete the durable file
    wowCache.deleteFile(durableId);

    // Non-durable file should still be tracked
    assertTrue(
        "Non-durable file should remain in registry after deleting a different durable file",
        wowCache.isNonDurable(ndFileId));
  }

  /**
   * Verifies that close() clears the non-durable file IDs set entirely, so no stale non-durable
   * entries remain after cache shutdown. Uses multiple non-durable files to verify the set is
   * fully cleared (not just one specific entry).
   */
  @Test
  public void testCloseResetsNonDurableRegistry() throws IOException {
    final var bookedId1 = wowCache.bookFileId("ndClose1.tst");
    final var fileId1 = wowCache.addFile("ndClose1.tst", bookedId1, true);

    final var bookedId2 = wowCache.bookFileId("ndClose2.tst");
    final var fileId2 = wowCache.addFile("ndClose2.tst", bookedId2, true);

    // Confirm both are tracked before close
    assertTrue(wowCache.isNonDurable(fileId1));
    assertTrue(wowCache.isNonDurable(fileId2));

    wowCache.close();

    // After close, both entries must be gone — verifies the set was fully cleared
    assertFalse(
        "First non-durable file should be absent from registry after close()",
        wowCache.isNonDurable(fileId1));
    assertFalse(
        "Second non-durable file should be absent from registry after close()",
        wowCache.isNonDurable(fileId2));

    // Prevent double-close in tearDown
    wowCache = null;
  }

  /**
   * Verifies that multiple non-durable files can be tracked simultaneously and that each has
   * independent lifecycle in the registry.
   */
  @Test
  public void testMultipleNonDurableFiles() throws IOException {
    final var booked1 = wowCache.bookFileId("nd1.tst");
    final var nd1 = wowCache.addFile("nd1.tst", booked1, true);

    final var booked2 = wowCache.bookFileId("nd2.tst");
    final var nd2 = wowCache.addFile("nd2.tst", booked2, true);

    final var durableId = wowCache.addFile("durable.tst");

    assertTrue(wowCache.isNonDurable(nd1));
    assertTrue(wowCache.isNonDurable(nd2));
    assertFalse(wowCache.isNonDurable(durableId));

    // Delete one non-durable file — the other should remain
    wowCache.deleteFile(nd1);
    assertFalse(wowCache.isNonDurable(nd1));
    assertTrue(
        "Second non-durable file should remain after deleting the first",
        wowCache.isNonDurable(nd2));
  }

  /**
   * Verifies that renaming a non-durable file does not change its non-durable status, since
   * the internal file ID (used as the registry key) is unchanged by renaming.
   */
  @Test
  public void testRenameFilePreservesNonDurableStatus() throws IOException {
    final var bookedId = wowCache.bookFileId("ndRename.tst");
    final var fileId = wowCache.addFile("ndRename.tst", bookedId, true);
    assertTrue(wowCache.isNonDurable(fileId));

    wowCache.renameFile(fileId, "ndRenamed.tst");

    assertTrue(
        "Non-durable status must survive a rename (internal ID is unchanged)",
        wowCache.isNonDurable(fileId));
  }

  /**
   * Verifies that if addFile(name, id, nonDurable=true) throws because the file name is
   * already registered, the non-durable registry remains unmodified.
   */
  @Test
  public void testAddFileFailureDoesNotPoisonNonDurableRegistry() throws IOException {
    // Register a file name so the second addFile call will fail
    final var existingId = wowCache.addFile("conflict.tst");
    assertFalse(wowCache.isNonDurable(existingId));

    // Attempt to add the same name as non-durable with a different booked ID
    final var bookedId = wowCache.bookFileId("another.tst");
    assertThrows(
        "Expected StorageException for duplicate file name",
        StorageException.class,
        () -> wowCache.addFile("conflict.tst", bookedId, true));

    // Registry must not contain the booked ID's internal ID
    assertFalse(
        "Failed addFile must not leave a non-durable entry behind",
        wowCache.isNonDurable(bookedId));
    // The existing durable file must still be durable
    assertFalse(wowCache.isNonDurable(existingId));
  }

  /**
   * Registry mutations skip every channel force when the cache disables fsync.
   */
  @Test
  public void testRegistryMutationsDoNotForceWhenFsyncIsDisabled() throws Exception {
    assertRegistryMutationForces(false);
  }

  /**
   * Registry mutations retain their channel force when the cache enables fsync.
   */
  @Test
  public void testRegistryMutationsForceWhenFsyncIsEnabled() throws Exception {
    assertRegistryMutationForces(true);
  }

  private void assertRegistryMutationForces(boolean callFsync) throws Exception {
    wowCache.delete();
    createNewCache(callFsync);

    final Field registryPathField = WOWCache.class.getDeclaredField("nameIdMapHolderPath");
    registryPathField.setAccessible(true);
    final var registryPath = (Path) registryPathField.get(wowCache);

    final var channels = new ArrayList<FileChannel>();
    for (var i = 0; i < 4; i++) {
      channels.add(
          spy(
              FileChannel.open(
                  registryPath, StandardOpenOption.READ, StandardOpenOption.WRITE)));
    }

    final var nextChannel = new java.util.concurrent.atomic.AtomicInteger();
    final var stubbingChannel = new FileChannel[1];
    try (MockedStatic<FileChannel> mockedChannels =
        mockStatic(FileChannel.class, CALLS_REAL_METHODS)) {
      try {
        mockedChannels
            .when(
                () -> stubbingChannel[0] = FileChannel.open(
                    registryPath, StandardOpenOption.READ, StandardOpenOption.WRITE))
            .thenAnswer(invocation -> channels.get(nextChannel.getAndIncrement()));
      } finally {
        // CALLS_REAL_METHODS opens a separate channel while recording the stub.
        if (stubbingChannel[0] != null) {
          stubbingChannel[0].close();
        }
      }
      assertNotNull("stub setup must open the registry channel", stubbingChannel[0]);

      final var fileId = wowCache.addFile("forceRegistry.tst");
      wowCache.renameFile(fileId, "forceRegistryRenamed.tst");
      wowCache.deleteFile(fileId);
    }

    assertEquals("add, rename twice, and delete must open four registry channels", 4,
        nextChannel.get());
    if (callFsync) {
      final var forceCount =
          channels.stream()
              .flatMap(channel -> mockingDetails(channel).getInvocations().stream())
              .filter(invocation -> invocation.getMethod().getName().equals("force"))
              .count();
      assertEquals("add, rename, and delete must each force their durable registry entry", 3,
          forceCount);
    } else {
      for (final var channel : channels) {
        assertEquals(
            "disabled fsync must suppress every registry force invocation",
            0,
            countInvocations(channel, "force"));
      }
    }
  }

  /** Clean close suppresses the rewritten registry force when fsync is disabled. */
  @Test
  public void testCleanCloseRegistryRewriteSkipsForceWhenFsyncIsDisabled() throws Exception {
    assertCleanCloseRegistryForces(false, 0);
  }

  /** Clean close retains the rewritten registry force when fsync is enabled. */
  @Test
  public void testCleanCloseRegistryRewriteForcesWhenFsyncIsEnabled() throws Exception {
    assertCleanCloseRegistryForces(true, 1);
  }

  private void assertCleanCloseRegistryForces(boolean callFsync, long expectedForces)
      throws Exception {
    wowCache.delete();
    createNewCache(callFsync);
    wowCache.addFile("closeForceProbe.tst");

    final var backupPath = storagePath.resolve("name_id_map_v2_backup.cm");
    final var channel =
        spy(
            FileChannel.open(
                backupPath,
                StandardOpenOption.CREATE,
                StandardOpenOption.READ,
                StandardOpenOption.WRITE));
    final var stubbingChannel = new FileChannel[1];
    try (MockedStatic<FileChannel> mockedChannels =
        mockStatic(FileChannel.class, CALLS_REAL_METHODS)) {
      try {
        mockedChannels
            .when(
                () -> stubbingChannel[0] = FileChannel.open(
                    backupPath,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.READ,
                    StandardOpenOption.WRITE))
            .thenReturn(channel);
      } finally {
        // Close the real channel opened by CALLS_REAL_METHODS during stub setup.
        if (stubbingChannel[0] != null) {
          stubbingChannel[0].close();
        }
      }
      assertNotNull("stub setup must open the backup channel", stubbingChannel[0]);
      wowCache.close();
      wowCache = null;
    }

    assertEquals(
        "clean-close registry force count must follow callFsync",
        expectedForces,
        countInvocations(channel, "force"));
  }

  /** V3 migration suppresses its registry force when fsync is disabled. */
  @Test
  public void testV3MigrationSkipsForceWhenFsyncIsDisabled() throws Exception {
    assertV3MigrationForces(false, 0);
  }

  /** V3 migration retains its registry force when fsync is enabled. */
  @Test
  public void testV3MigrationForcesWhenFsyncIsEnabled() throws Exception {
    assertV3MigrationForces(true, 1);
  }

  private void assertV3MigrationForces(boolean callFsync, long expectedForces) throws Exception {
    wowCache.delete();
    createNewCache(callFsync);

    Files.deleteIfExists(storagePath.resolve("name_id_map_v3.cm"));
    final var temporaryPath = storagePath.resolve("name_id_map_v3_t.cm");
    final var channel = new java.util.concurrent.atomic.AtomicReference<FileChannel>();
    final var stubbingChannel = new FileChannel[1];
    try (MockedStatic<FileChannel> mockedChannels =
        mockStatic(FileChannel.class, CALLS_REAL_METHODS)) {
      try {
        mockedChannels
            .when(
                () -> stubbingChannel[0] = FileChannel.open(
                    temporaryPath,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.READ))
            .thenAnswer(
                invocation -> {
                  final var realChannel =
                      temporaryPath
                          .getFileSystem()
                          .provider()
                          .newFileChannel(
                              temporaryPath,
                              java.util.Set.of(
                                  StandardOpenOption.CREATE,
                                  StandardOpenOption.WRITE,
                                  StandardOpenOption.READ));
                  final var channelSpy = spy(realChannel);
                  channel.set(channelSpy);
                  return channelSpy;
                });
      } finally {
        // Close the real channel opened by CALLS_REAL_METHODS during stub setup.
        if (stubbingChannel[0] != null) {
          stubbingChannel[0].close();
        }
      }
      assertNotNull("stub setup must open the temporary channel", stubbingChannel[0]);
      invokeFsyncFilesOrMigration(wowCache, "storedNameIdMapToV3");
    }

    assertNotNull("migration must open its temporary registry channel", channel.get());
    assertEquals(
        "V3 migration force count must follow callFsync",
        expectedForces,
        countInvocations(channel.get(), "force"));
  }

  /** fsyncFiles skips per-file synchronization but still truncates the DWL when disabled. */
  @Test
  public void testFsyncFilesSkipsFilesButTruncatesDwlWhenFsyncIsDisabled() throws Exception {
    assertFsyncFilesBehavior(false);
  }

  /** fsyncFiles synchronizes files and truncates the DWL when fsync is enabled. */
  @Test
  public void testFsyncFilesSynchronizesFilesAndTruncatesDwlWhenFsyncIsEnabled()
      throws Exception {
    assertFsyncFilesBehavior(true);
  }

  private void assertFsyncFilesBehavior(boolean callFsync) throws Exception {
    wowCache.delete();
    final var doubleWriteLog = mock(DoubleWriteLog.class);
    createNewCache(callFsync, doubleWriteLog);

    final var fileId = wowCache.addFile("fsyncFilesProbe.tst");
    final var realFile = files.remove(fileId);
    realFile.close();
    final var file = mock(File.class);
    when(file.isOpen()).thenReturn(true);
    when(file.exists()).thenAnswer(invocation -> realFile.exists());
    when(file.getName()).thenReturn(realFile.getName());
    doAnswer(invocation -> {
      realFile.delete();
      return null;
    }).when(file).delete();
    files.add(fileId, file);

    invokeFsyncFilesOrMigration(wowCache, "fsyncFiles");

    if (callFsync) {
      verify(file).synch();
    } else {
      verify(file, never()).synch();
    }
    verify(doubleWriteLog).acknowledgeSync(1L);
    verify(doubleWriteLog).truncate(java.util.Set.of());
  }

  /** A partial two-file synchronization failure prevents WAL and recovery-copy cleanup. */
  @Test
  public void testSyncDataFilesStopsCleanupAfterPartialForceFailure() throws Exception {
    wowCache.delete();
    final var doubleWriteLog = mock(DoubleWriteLog.class);
    createNewCache(true, doubleWriteLog);

    final var firstId = wowCache.addFile("syncFirst.tst");
    final var secondId = wowCache.addFile("syncSecond.tst");
    final var firstReal = files.remove(firstId);
    final var secondReal = files.remove(secondId);
    firstReal.close();
    secondReal.close();
    final var attempts = new AtomicInteger();
    final var first = mock(File.class);
    final var second = mock(File.class);
    when(first.isOpen()).thenReturn(true);
    when(second.isOpen()).thenReturn(true);
    when(first.exists()).thenAnswer(invocation -> firstReal.exists());
    when(second.exists()).thenAnswer(invocation -> secondReal.exists());
    when(first.getName()).thenReturn(firstReal.getName());
    when(second.getName()).thenReturn(secondReal.getName());
    doAnswer(invocation -> {
      firstReal.delete();
      return null;
    }).when(first).delete();
    doAnswer(invocation -> {
      secondReal.delete();
      return null;
    }).when(second).delete();
    doAnswer(invocation -> {
      if (attempts.incrementAndGet() == 2) {
        throw new StorageException(storageName, "injected second force failure");
      }
      return null;
    }).when(first).synch();
    doAnswer(invocation -> {
      if (attempts.incrementAndGet() == 2) {
        throw new StorageException(storageName, "injected second force failure");
      }
      return null;
    }).when(second).synch();
    files.add(firstId, first);
    files.add(secondId, second);
    final var originalBegin = writeAheadLog.begin();

    assertThrows(StorageException.class, () -> wowCache.syncDataFiles());
    assertEquals("one successful file must precede the failure", 2, attempts.get());
    assertEquals("failed attempt must retain WAL", originalBegin, writeAheadLog.begin());
    verify(doubleWriteLog, never()).truncate();
    verify(doubleWriteLog).endCheckpoint();

    wowCache.syncDataFiles();
    assertEquals("the next attempt retries both files", 4, attempts.get());
  }

  /** Full checkpoint and fuzzy checkpoint both stop on a real AsyncFile force failure. */
  @Test
  public void testRealAsyncFileForceFailureBlocksFlushAndCheckpointCleanup() throws Exception {
    wowCache.delete();
    final var doubleWriteLog = mock(DoubleWriteLog.class);
    createNewCache(true, doubleWriteLog);
    final var fileId = wowCache.addFile("realForceFailure.tst");
    final var file =
        (com.jetbrains.youtrackdb.internal.core.storage.fs.AsyncFile) files.get(fileId);
    final var channelField = file.getClass().getDeclaredField("fileChannel");
    channelField.setAccessible(true);
    final var original = (java.nio.channels.AsynchronousFileChannel) channelField.get(file);
    final var channel = mock(java.nio.channels.AsynchronousFileChannel.class,
        org.mockito.AdditionalAnswers.delegatesTo(original));
    channelField.set(file, channel);
    file.allocateSpace(PAGE_SIZE);
    file.write(0, ByteBuffer.allocate(PAGE_SIZE));
    final var attempts = new AtomicInteger();
    org.mockito.Mockito.doAnswer(invocation -> {
      if (attempts.incrementAndGet() <= 2) {
        throw new IOException("injected data-file force failure");
      }
      return null;
    }).when(channel).force(true);
    final var begin = writeAheadLog.begin();
    final var storage = mock(
        com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage.class,
        CALLS_REAL_METHODS);
    final var storageType =
        com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage.class;
    final var walField = storageType.getDeclaredField("writeAheadLog");
    walField.setAccessible(true);
    walField.set(storage, writeAheadLog);
    final var cacheField = storageType.getDeclaredField("writeCache");
    cacheField.setAccessible(true);
    cacheField.set(storage, wowCache);
    final var checkpoint = storageType.getDeclaredMethod("flushAllData");
    checkpoint.setAccessible(true);

    final var failure = assertThrows(java.lang.reflect.InvocationTargetException.class,
        () -> checkpoint.invoke(storage));
    assertTrue("real full checkpoint reports the file-force failure",
        failure.getCause() instanceof RuntimeException);
    assertThrows(StorageException.class,
        () -> wowCache.syncDataFiles());
    assertEquals("neither failure can delete WAL", begin, writeAheadLog.begin());
    verify(doubleWriteLog, never()).truncate();
    wowCache.flush();
    wowCache.syncDataFiles();
    assertEquals("both paths invoked file force again", 3, attempts.get());
  }

  /** Failed cleanup synchronization leaves a real rotation pending until a successful retry. */
  @Test
  public void testFsyncFilesFailureRetainsDwlCopies() throws Exception {
    wowCache.delete();
    final var doubleWriteLog =
        new com.jetbrains.youtrackdb.internal.core.storage.cache.local.doublewritelog.DoubleWriteLogGL(
            Long.MAX_VALUE, 512);
    createNewCache(true, doubleWriteLog);
    final var fileId = wowCache.addFile("failedDwlSync.tst");
    final var realFile = files.remove(fileId);
    realFile.close();
    final var file = mock(File.class);
    when(file.isOpen()).thenReturn(true);
    when(file.exists()).thenAnswer(invocation -> realFile.exists());
    when(file.getName()).thenReturn(realFile.getName());
    doAnswer(invocation -> {
      realFile.delete();
      return null;
    }).when(file).delete();
    final var attempts = new AtomicInteger();
    doAnswer(invocation -> {
      if (attempts.incrementAndGet() <= 2) {
        throw new StorageException(storageName, "injected force failure");
      }
      return null;
    }).when(file).synch();
    files.add(fileId, file);

    final var buffers = new ArrayList<ByteBuffer>();
    buffers.add(ByteBuffer.allocate(PAGE_SIZE));
    final var ids = it.unimi.dsi.fastutil.ints.IntArrayList.of(1);
    final var pages = it.unimi.dsi.fastutil.ints.IntArrayList.of(0);
    assertFalse(doubleWriteLog.write(buffers, ids, pages).syncRequired());
    doubleWriteLog.startCheckpoint();
    doubleWriteLog.endCheckpoint();
    final var oldSegment = storagePath.resolve(
        ContextConfiguration.DOUBLE_WRITE_LOG_DEFAULT_NAME + "_0.dwl");

    for (int i = 0; i < 2; i++) {
      assertTrue(doubleWriteLog.write(buffers, ids, pages).syncRequired());
      final var invocation = assertThrows(java.lang.reflect.InvocationTargetException.class,
          () -> invokeFsyncFilesOrMigration(wowCache, "fsyncFiles"));
      assertTrue(invocation.getCause() instanceof StorageException);
      assertTrue(Files.exists(oldSegment));
    }
    assertTrue(doubleWriteLog.write(buffers, ids, pages).syncRequired());
    invokeFsyncFilesOrMigration(wowCache, "fsyncFiles");
    assertEquals(3, attempts.get());
    assertFalse(Files.exists(oldSegment));
    assertFalse(doubleWriteLog.write(buffers, ids, pages).syncRequired());
  }

  /** A creation-time force failure closes the file before it can be registered. */
  @Test
  public void testCreateFileForceFailureDoesNotLeaveUnownedOpenFile() throws Exception {
    final var file = mock(File.class);
    final var open = new AtomicBoolean(true);
    when(file.exists()).thenReturn(true);
    when(file.isOpen()).thenAnswer(invocation -> open.get());
    doAnswer(invocation -> {
      open.set(false);
      return null;
    }).when(file).close();
    doThrow(new StorageException(storageName, "injected initial force failure"))
        .when(file).synch();
    final var method = WOWCache.class.getDeclaredMethod("createFile", File.class, boolean.class);
    method.setAccessible(true);

    final var failure = assertThrows(java.lang.reflect.InvocationTargetException.class,
        () -> method.invoke(null, file, true));
    assertTrue(failure.getCause() instanceof StorageException);
    assertFalse("failed creation must close its unregistered handle", open.get());
    verify(file).close();
  }

  /** A failed initial force through addFile closes the real unregistered AsyncFile channel. */
  @Test
  public void failedCreationForceClosesUnregisteredAsyncFileHandle() throws Exception {
    wowCache.delete();
    createNewCache(true);
    final var name = "failedCreationForce.tst";
    final var bookedId = wowCache.bookFileId(name);
    final var path = storagePath.resolve("failedCreationForce_"
        + WOWCache.extractFileId(bookedId) + ".tst");
    final var realChannel = new AtomicReference<AsynchronousFileChannel>();
    final var channel = new AtomicReference<AsynchronousFileChannel>();

    try (MockedStatic<AsynchronousFileChannel> opens =
        mockStatic(AsynchronousFileChannel.class, CALLS_REAL_METHODS)) {
      opens.when(() -> AsynchronousFileChannel.open(eq(path), any(), any(ExecutorService.class)))
          .thenAnswer(invocation -> {
            final var real = (AsynchronousFileChannel) invocation.callRealMethod();
            realChannel.set(real);
            final var tracked = mock(AsynchronousFileChannel.class, delegatesTo(real));
            doThrow(new IOException("injected initial force failure"))
                .when(tracked).force(true);
            channel.set(tracked);
            return tracked;
          });

      final var failure = assertThrows(StorageException.class,
          () -> wowCache.addFile(name));
      assertTrue(failure.getMessage().contains("synchronizing"));
      assertNotNull("the data file must open before its initial force", channel.get());
      verify(channel.get()).close();
      assertFalse("failed creation must close the unregistered channel", channel.get().isOpen());
      assertEquals("failed creation cannot register the file", null, files.get(bookedId));
    } finally {
      if (realChannel.get() != null) {
        realChannel.get().close();
      }
    }
  }

  /** A file in use cannot be silently discarded by whole-cache close. */
  @Test
  public void testCloseKeepsAcquiredFileRegisteredUntilReleased() throws Exception {
    final var fileId = wowCache.addFile("inUseAtClose.tst");
    final var acquired = files.acquire(fileId);
    assertNotNull(acquired);
    try {
      final var failure = assertThrows(StorageException.class, wowCache::close);
      assertTrue(failure.getMessage().contains("still in use"));
      assertNotNull("failed close retains the file owner", files.get(fileId));
      assertTrue(files.get(fileId).isOpen());
    } finally {
      files.release(acquired);
    }
    wowCache.close();
    assertEquals(null, files.get(fileId));
    wowCache = null;
  }

  /** A failed cleanup retains the original creation error and reports the close error. */
  @Test
  public void testCreateFileFailedOpenSuppressesCleanupFailure() throws Exception {
    final var file = mock(File.class);
    final var failure = new StorageException(storageName, "injected open failure");
    final var closeFailure = new StorageException(storageName, "injected close failure");
    when(file.exists()).thenReturn(true);
    when(file.isOpen()).thenReturn(false, true);
    doThrow(failure).when(file).open();
    doThrow(closeFailure).when(file).close();
    final var method = WOWCache.class.getDeclaredMethod("createFile", File.class, boolean.class);
    method.setAccessible(true);

    final var invocation = assertThrows(java.lang.reflect.InvocationTargetException.class,
        () -> method.invoke(null, file, true));
    assertEquals(failure, invocation.getCause());
    assertEquals(1, failure.getSuppressed().length);
    assertEquals(closeFailure, failure.getSuppressed()[0]);
    verify(file).close();
    verify(file, never()).synch();
  }

  /** Failed cache close leaves the file registered for a later owner-controlled attempt. */
  @Test
  public void testCloseForceFailureKeepsFileRegistered() throws Exception {
    final var fileId = wowCache.addFile("closeFailure.tst");
    final var realFile = files.remove(fileId);
    realFile.close();
    final var file = mock(File.class);
    when(file.isOpen()).thenReturn(true);
    when(file.getName()).thenReturn("closeFailure.tst");
    doThrow(new StorageException(storageName, "injected close force failure"))
        .when(file).close();
    files.add(fileId, file);

    assertThrows(StorageException.class, wowCache::close);
    assertEquals("failed close cannot orphan its handle", file, files.get(fileId));
  }

  /** A registry-force failure leaves closed entries and their names owned for a retry. */
  @Test
  public void testCloseRegistryForceFailureCanRetryWithoutLosingFileNames() throws Exception {
    wowCache.delete();
    createNewCache(true);
    final var fileId = wowCache.addFile("retryRegistryForce.tst");
    final var backupPath = storagePath.resolve("name_id_map_v2_backup.cm");
    final var forceCalls = new AtomicInteger();
    final var stubbingChannel = new FileChannel[1];
    try (MockedStatic<FileChannel> channels = mockStatic(FileChannel.class, CALLS_REAL_METHODS)) {
      try {
        channels.when(() -> stubbingChannel[0] = FileChannel.open(backupPath,
            StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE))
            .thenAnswer(invocation -> {
              final var real = backupPath.getFileSystem().provider().newFileChannel(backupPath,
                  java.util.Set.of(StandardOpenOption.CREATE, StandardOpenOption.READ,
                      StandardOpenOption.WRITE));
              final var channel = spy(real);
              org.mockito.Mockito.doAnswer(force -> {
                if (forceCalls.incrementAndGet() == 1) {
                  throw new IOException("injected registry force failure");
                }
                force.callRealMethod();
                return null;
              }).when(channel).force(true);
              return channel;
            });
      } finally {
        // Close the real channel opened by CALLS_REAL_METHODS during stub setup.
        if (stubbingChannel[0] != null) {
          stubbingChannel[0].close();
        }
      }
      assertNotNull("stub setup must open the backup channel", stubbingChannel[0]);
      assertThrows(IOException.class, wowCache::close);
      assertEquals("failed registry write must retain the file owner", false,
          files.get(fileId) == null);
      assertEquals("physical file closed but still owned", false, files.get(fileId).isOpen());
      wowCache.close();
    }
    assertEquals(2, forceCalls.get());
    assertEquals("successful close releases the file registration", null, files.get(fileId));
    createNewCache(true);
    assertTrue("a retried close must persist the original name",
        wowCache.fileIdByName("retryRegistryForce.tst") >= 0);
  }

  /** A partial close transitions successful files to CLOSED without orphaning the failed one. */
  @Test
  public void testPartialCloseReopensEarlierFileAndRetriesFailedFile() throws Exception {
    final var firstId = wowCache.addFile("partialFirst.tst");
    final var secondId = wowCache.addFile("partialSecond.tst");
    final var closes = new AtomicInteger();
    for (final var id : new long[] {firstId, secondId}) {
      final var real = files.remove(id);
      final var name = real.getName();
      real.close();
      final var open = new AtomicBoolean(true);
      final var file = mock(File.class);
      when(file.getName()).thenReturn(name);
      when(file.isOpen()).thenAnswer(invocation -> open.get());
      org.mockito.Mockito.doAnswer(invocation -> {
        open.set(true);
        return null;
      }).when(file).open();
      org.mockito.Mockito.doAnswer(invocation -> {
        if (closes.incrementAndGet() == 2) {
          throw new StorageException(storageName, "injected second close failure");
        }
        open.set(false);
        return null;
      }).when(file).close();
      files.add(id, file);
    }
    assertThrows(StorageException.class, wowCache::close);
    final var firstClosedId = files.get(firstId).isOpen() ? secondId : firstId;
    final var failedId = firstClosedId == firstId ? secondId : firstId;
    assertFalse("completed file channel is physically closed", files.get(firstClosedId).isOpen());
    assertTrue("failed file channel stays owned", files.get(failedId).isOpen());
    final var acquired = files.acquire(firstClosedId);
    assertTrue("container must reopen a completed file after partial failure",
        acquired.get().isOpen());
    files.release(acquired);
    wowCache.close();
    assertTrue("failed file must be retried", closes.get() >= 3);
    wowCache = null;
  }

  private static void invokeFsyncFilesOrMigration(WOWCache cache, String methodName)
      throws Exception {
    final boolean sync = methodName.equals("fsyncFiles");
    final Method method = sync
        ? WOWCache.class.getDeclaredMethod(methodName, long.class)
        : WOWCache.class.getDeclaredMethod(methodName);
    method.setAccessible(true);
    if (sync) {
      try {
        com.jetbrains.youtrackdb.internal.core.YouTrackDBEnginesManager.instance()
            .getWowCacheFlushExecutor().submit(() -> {
              method.invoke(cache, 1L);
              return null;
            }).get(10, java.util.concurrent.TimeUnit.SECONDS);
      } catch (java.util.concurrent.ExecutionException failure) {
        throw (java.lang.reflect.InvocationTargetException) failure.getCause();
      }
    } else {
      method.invoke(cache);
    }
  }

  private static long countInvocations(Object mock, String methodName) {
    return mockingDetails(mock).getInvocations().stream()
        .filter(invocation -> invocation.getMethod().getName().equals(methodName))
        .count();
  }

  // --- Side file persistence tests ---

  /**
   * Reopens the WOWCache by closing the current instance and creating a new one against the
   * same storage path. The WAL is also closed and reopened.
   */

  @Test
  public void layout31FailedPrimaryOpenAfterShadowDoesNotPublishNonDurableIdentity()
      throws Exception {
    assertFailedRegistryDoesNotPublish(false);
  }

  @Test
  public void layout31FailedPrimaryWriteDoesNotPublishNonDurableIdentity() throws Exception {
    assertFailedRegistryDoesNotPublish(true);
  }

  @Test
  public void layout31DurableRetryRepairsShadowBeforePublishing() throws Exception {
    for (boolean force : new boolean[] {false, true}) {
      wowCache.delete();
      createNewCache(force, new DoubleWriteLogNoOP(), StorageFormat.LAYOUT_31);
      wowCache.pauseBackgroundFlush();
      try {
        final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 12301);
        final var name = PageFileNames.layout28(identity);
        final var id = wowCache.externalFileId(identity.internalId());
        final var primary = storagePath.resolve("non_durable_files.cm");

        assertRegistrationFailsWhileWritingPrimary(name, id, primary);
        assertTrue(loadRegistryFromDisk().contains(identity.internalId()));
        assertEquals(id, wowCache.addFile(name, id, false));
        assertFalse("Recovery must not discard the durable retry",
            loadRegistryFromDisk().contains(identity.internalId()));
        assertFalse(wowCache.isNonDurable(id));
        assertFalse(wowCache.logicalFiles().live(identity.internalId()).nonDurable());
      } finally {
        wowCache.resumeBackgroundFlush();
      }
    }
  }

  @Test
  public void layout31FailedRepairDoesNotPublishDurableRetry() throws Exception {
    for (boolean force : new boolean[] {false, true}) {
      wowCache.delete();
      createNewCache(force, new DoubleWriteLogNoOP(), StorageFormat.LAYOUT_31);
      wowCache.pauseBackgroundFlush();
      try {
        final var retained = new PageFileIdentity(PageFileRole.RECORD_DATA, 12302);
        wowCache.addFile(PageFileNames.layout28(retained), retained.internalId(), true);
        final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 12301);
        final var name = PageFileNames.layout28(identity);
        final var id = wowCache.externalFileId(identity.internalId());
        final var primary = storagePath.resolve("non_durable_files.cm");

        assertRegistrationFailsWhileWritingPrimary(name, id, primary);
        assertRegistryWriteFails(primary, () -> wowCache.addFile(name, id, false));
        assertFalse(wowCache.exists(id));
        assertFalse(wowCache.isNonDurable(id));
        assertFalse(Files.exists(storagePath.resolve(PageFileNames.layout28DiskName(identity))));
        assertEquals(id, wowCache.addFile(name, id, false));
        assertFalse(wowCache.logicalFiles().live(identity.internalId()).nonDurable());
        assertEquals(IntOpenHashSet.of(retained.internalId()), loadRegistryFromDisk());
        assertEquals(java.util.Set.of(retained.internalId()), registryIds(primary));
        assertEquals(java.util.Set.of(retained.internalId()),
            registryIds(storagePath.resolve("non_durable_files_shadow.cm")));
      } finally {
        wowCache.resumeBackgroundFlush();
      }
    }
  }

  @Test
  public void layout31DurableRegistrationDoesNotOpenRegistryWithoutEarlierFailure()
      throws Exception {
    for (boolean force : new boolean[] {false, true}) {
      wowCache.delete();
      createNewCache(force, new DoubleWriteLogNoOP(), StorageFormat.LAYOUT_31);
      wowCache.pauseBackgroundFlush();
      try {
        final var retained = new PageFileIdentity(PageFileRole.RECORD_DATA, 12302);
        wowCache.addFile(PageFileNames.layout28(retained), retained.internalId(), true);
        final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 12301);
        final var id = wowCache.externalFileId(identity.internalId());
        try (var channels = mockStatic(FileChannel.class, CALLS_REAL_METHODS)) {
          assertEquals(id, wowCache.addFile(PageFileNames.layout28(identity), id, false));
          channels.verifyNoInteractions();
        }
        assertEquals(IntOpenHashSet.of(retained.internalId()), loadRegistryFromDisk());
      } finally {
        wowCache.resumeBackgroundFlush();
      }
    }
  }

  @Test
  public void registryRepairKeepsShadowWhenFirstWriteStops() throws Exception {
    assertRegistrySurvivorAtWriteStop(1);
  }

  @Test
  public void registryRepairKeepsPrimaryWhenSecondWriteStops() throws Exception {
    assertRegistrySurvivorAtWriteStop(2);
  }

  @Test
  public void healthyRegistrySaveOnlyWritesShadowThenPrimary() throws Exception {
    wowCache.delete();
    createNewCache(false, new DoubleWriteLogNoOP(), StorageFormat.LAYOUT_31);
    final var a = new PageFileIdentity(PageFileRole.RECORD_DATA, 12302);
    final var b = new PageFileIdentity(PageFileRole.RECORD_DATA, 12301);
    final var primary = storagePath.resolve("non_durable_files.cm");
    final var shadow = storagePath.resolve("non_durable_files_shadow.cm");
    assertFalse(Files.exists(primary));
    assertFalse(Files.exists(shadow));
    assertRegistrySaveOnlyWritesShadowThenPrimary(a, primary, shadow);
    assertEquals(Set.of(a.internalId()), registryIds(primary));
    assertEquals(Set.of(a.internalId()), registryIds(shadow));
    assertRegistrySaveOnlyWritesShadowThenPrimary(b, primary, shadow);
  }

  private void assertRegistrySaveOnlyWritesShadowThenPrimary(PageFileIdentity identity,
      Path primary, Path shadow) throws IOException {
    final var events = new ArrayList<String>();
    final var writeOptions = Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE,
        StandardOpenOption.TRUNCATE_EXISTING);
    try (var channels = mockStatic(FileChannel.class, invocation -> {
      final Path path = invocation.getArgument(0);
      // The varargs overload forwards here. Log before opening, even if the open fails.
      if (invocation.getMethod().getParameterTypes()[1] == Set.class
          && (primary.equals(path) || shadow.equals(path))) {
        final var copy = primary.equals(path) ? "primary" : "shadow";
        final Set<?> options = invocation.getArgument(1);
        events.add(copy + " open" + (writeOptions.equals(options) ? "" : " with " + options));
        final var channel = (FileChannel) invocation.callRealMethod();
        final var delegate = delegatesTo(channel);
        return mock(FileChannel.class, call -> {
          final var method = call.getMethod().getName();
          final var event = copy + " " + method;
          // IOUtils can take multiple consecutive writes to drain one buffer.
          if (!method.equals("write") || !event.equals(events.getLast())) {
            events.add(event);
          }
          return delegate.answer(call);
        });
      }
      return invocation.callRealMethod();
    }); var paths = mockStatic(Files.class, invocation -> {
      if (Arrays.stream(invocation.getArguments())
          .anyMatch(arg -> primary.equals(arg) || shadow.equals(arg))) {
        events.add("Files." + invocation.getMethod().getName());
      }
      return invocation.callRealMethod();
    })) {
      wowCache.addFile(PageFileNames.layout28(identity), identity.internalId(), true);
    }
    assertEquals("Saving " + identity,
        List.of("shadow open", "shadow write", "shadow close",
            "primary open", "primary write", "primary close"),
        events);
  }

  private void assertRegistrySurvivorAtWriteStop(int stop) throws Exception {
    wowCache.delete();
    createNewCache(false, new DoubleWriteLogNoOP(), StorageFormat.LAYOUT_31);
    final var a = new PageFileIdentity(PageFileRole.RECORD_DATA, 12302);
    final var b = new PageFileIdentity(PageFileRole.RECORD_DATA, 12301);
    final var primary = storagePath.resolve("non_durable_files.cm");
    final var shadow = storagePath.resolve("non_durable_files_shadow.cm");
    wowCache.addFile(PageFileNames.layout28(a), a.internalId(), true);
    assertTrue(wowCache.resolveRecoveryFile(PageFileNames.layout28(a),
        wowCache.externalFileId(a.internalId()), RecoveryFilePermission.RESTORE));
    assertRegistrationFailsWhileWritingPrimary(PageFileNames.layout28(b),
        wowCache.externalFileId(b.internalId()), primary);

    assertRegistryWriteStopsAt(stop,
        () -> wowCache.addFile(PageFileNames.layout28(b), b.internalId(), false));
    assertEquals("recovery selection at write " + stop,
        stop == 1 ? IntOpenHashSet.of(a.internalId(), b.internalId())
            : IntOpenHashSet.of(a.internalId()),
        loadRegistryFromDisk());
    assertEquals(0, Files.size(stop == 1 ? primary : shadow));
    assertEquals(stop == 1 ? java.util.Set.of(a.internalId(), b.internalId())
        : java.util.Set.of(a.internalId()), registryIds(stop == 1 ? shadow : primary));
    assertFalse(wowCache.exists(wowCache.externalFileId(b.internalId())));
    if (stop == 2) {
      // The second write left only primary readable. Interrupt the next retry at its first write.
      final var primaryBytes = Files.readAllBytes(primary);
      assertRegistryWriteStopsAt(1,
          () -> wowCache.addFile(PageFileNames.layout28(b), b.internalId(), false));
      assertEquals(IntOpenHashSet.of(a.internalId()), loadRegistryFromDisk());
      assertArrayEquals(primaryBytes, Files.readAllBytes(primary));
      assertEquals(0, Files.size(shadow));
    }
    wowCache.addFile(PageFileNames.layout28(b), b.internalId(), false);
    assertEquals(java.util.Set.of(a.internalId()), registryIds(primary));
    assertEquals(java.util.Set.of(a.internalId()), registryIds(shadow));
  }

  @Test
  public void layout31RestoreRepairsBeforeFirstDurableAdmissionButNotRefresh() throws Exception {
    assertRestoreRepairsBeforeFirstAdmission(false);
    assertRestoreRepairsBeforeFirstAdmission(true);
  }

  private void assertRestoreRepairsBeforeFirstAdmission(boolean existing) throws Exception {
    wowCache.delete();
    createNewCache(false, new DoubleWriteLogNoOP(), StorageFormat.LAYOUT_31);
    final var a = new PageFileIdentity(PageFileRole.RECORD_DATA, 12302);
    final var b = new PageFileIdentity(PageFileRole.RECORD_DATA, 12301);
    final var c = new PageFileIdentity(PageFileRole.RECORD_DATA, 12303);
    final var name = PageFileNames.layout28(b);
    final long id = wowCache.externalFileId(b.internalId());
    final var primary = storagePath.resolve("non_durable_files.cm");
    final var shadow = storagePath.resolve("non_durable_files_shadow.cm");
    final var backing = storagePath.resolve(PageFileNames.layout28DiskName(b));
    if (existing) {
      assertTrue(wowCache.resolveRecoveryFile(name, id, RecoveryFilePermission.RESTORE));
      detachIdentity(id);
    }
    assertEquals(existing, Files.exists(backing));
    assertNull(files.get(id));
    assertNull(wowCache.logicalFiles().live(b.internalId()));
    wowCache.addFile(PageFileNames.layout28(a), a.internalId(), true);
    // When the target already exists on disk, fail the save for a different identity.
    final var unpublished = existing ? c : b;
    assertRegistrationFailsWhileWritingPrimary(PageFileNames.layout28(unpublished),
        unpublished.internalId(), primary);
    assertEquals(Set.of(a.internalId(), unpublished.internalId()), registryIds(shadow));

    // A directory cannot be read as registry bytes or replaced by the writer.
    Files.delete(primary);
    Files.createDirectory(primary);
    try {
      assertThrows("existing backing file: " + existing, IOException.class,
          () -> wowCache.resolveRecoveryFile(name, id, RecoveryFilePermission.RESTORE));
      assertNull(files.get(id));
      assertNull(wowCache.logicalFiles().live(b.internalId()));
      assertEquals(existing, Files.exists(backing));
      assertEquals(Set.of(a.internalId(), unpublished.internalId()), registryIds(shadow));
    } finally {
      Files.delete(primary);
    }

    assertTrue(wowCache.resolveRecoveryFile(name, id, RecoveryFilePermission.RESTORE));
    assertFalse(wowCache.logicalFiles().live(b.internalId()).nonDurable());
    assertEquals(java.util.Set.of(a.internalId()), registryIds(primary));
    assertEquals(java.util.Set.of(a.internalId()), registryIds(shadow));

    assertRegistrationFailsWhileWritingPrimary(PageFileNames.layout28(c), c.internalId(), primary);
    assertTrue(wowCache.resolveRecoveryFile(name, id, RecoveryFilePermission.RESTORE));
    assertEquals(java.util.Set.of(a.internalId(), c.internalId()), registryIds(shadow));
  }

  private static void assertRegistryWriteStopsAt(int stop,
      org.junit.function.ThrowingRunnable save) {
    final var failure = new IOException("registry write stopped");
    final var writes = new AtomicInteger();
    try (var io = mockStatic(IOUtils.class, CALLS_REAL_METHODS)) {
      io.when(() -> IOUtils.writeByteBuffer(any(ByteBuffer.class), any(FileChannel.class), eq(0L)))
          .thenAnswer(invocation -> {
            if (writes.incrementAndGet() == stop) {
              throw failure;
            }
            return invocation.callRealMethod();
          });
      assertEquals(failure, assertThrows(IOException.class, save));
    }
    assertEquals(stop, writes.get());
  }

  private IntOpenHashSet loadRegistryFromDisk() throws Exception {
    final var method = WOWCache.class.getDeclaredMethod("readNonDurableRegistry");
    method.setAccessible(true);
    // This sequential test pauses background flush and has no concurrent registry writers.
    return (IntOpenHashSet) method.invoke(wowCache);
  }

  private void assertFailedRegistryDoesNotPublish(boolean failWrite) throws Exception {
    for (boolean force : new boolean[] {false, true}) {
      wowCache.delete();
      createNewCache(force, new DoubleWriteLogNoOP(), StorageFormat.LAYOUT_31);
      wowCache.pauseBackgroundFlush();
      try {
        var failed = new PageFileIdentity(PageFileRole.RECORD_DATA, 12301);
        var later = new PageFileIdentity(PageFileRole.RECORD_DATA, 12302);
        var name = PageFileNames.layout28(failed);
        var id = wowCache.externalFileId(failed.internalId());
        var primary = storagePath.resolve("non_durable_files.cm");
        var shadow = storagePath.resolve("non_durable_files_shadow.cm");
        if (failWrite) {
          assertRegistrationFailsWhileWritingPrimary(name, id, primary);
        } else {
          Files.createDirectory(primary);
          try {
            assertThrows(IOException.class, () -> wowCache.addFile(name, id, true));
          } finally {
            Files.delete(primary);
          }
        }
        assertEquals(java.util.Set.of(failed.internalId()), registryIds(shadow));
        assertFalse(wowCache.exists(id));
        assertFalse(wowCache.isNonDurable(id));
        assertFalse(Files.exists(storagePath.resolve(PageFileNames.layout28DiskName(failed))));
        var saved = WOWCache.class.getDeclaredField("savedNonDurableFileIds");
        saved.setAccessible(true);
        assertFalse(((it.unimi.dsi.fastutil.ints.IntSet) saved.get(wowCache))
            .contains(failed.internalId()));

        wowCache.addFile(PageFileNames.layout28(later), later.internalId(), true);
        assertEquals(java.util.Set.of(later.internalId()), registryIds(primary));
        assertEquals(java.util.Set.of(later.internalId()), registryIds(shadow));
        assertEquals(id, wowCache.addFile(name, id, true));
        assertTrue(wowCache.isNonDurable(id));
        assertTrue(wowCache.logicalFiles().live(failed.internalId()).nonDurable());
        assertEquals(IntOpenHashSet.of(later.internalId(), failed.internalId()),
            loadRegistryFromDisk());
      } finally {
        wowCache.resumeBackgroundFlush();
      }
    }
  }

  private void assertRegistrationFailsWhileWritingPrimary(String name, long id, Path primary)
      throws IOException {
    assertRegistryWriteFails(primary, () -> wowCache.addFile(name, id, true));
  }

  private static void assertRegistryWriteFails(Path primary,
      org.junit.function.ThrowingRunnable add)
      throws IOException {
    final var options = new StandardOpenOption[] {
        StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING
    };
    final var failure = new IOException("Primary registry write failed");
    try (var channel = spy(FileChannel.open(primary, options));
        var mockChannels = mockStatic(FileChannel.class, CALLS_REAL_METHODS)) {
      doThrow(failure).when(channel).write(org.mockito.ArgumentMatchers.any(ByteBuffer.class),
          org.mockito.ArgumentMatchers.anyLong());
      final var setup = new FileChannel[1];
      try {
        mockChannels.when(() -> setup[0] = FileChannel.open(primary, options)).thenReturn(channel);
      } finally {
        if (setup[0] != null) {
          setup[0].close();
        }
      }
      org.junit.Assert.assertSame(failure, assertThrows(IOException.class, add));
    }
  }

  private static java.util.Set<Integer> registryIds(Path path) throws IOException {
    var bytes = ByteBuffer.wrap(Files.readAllBytes(path));
    bytes.position(12);
    var count = bytes.getInt();
    var result = new java.util.HashSet<Integer>();
    for (int i = 0; i < count; i++) {
      result.add(bytes.getInt());
    }
    assertEquals(0, bytes.remaining());
    return result;
  }

  private void createNewCache(boolean callFsync, DoubleWriteLog doubleWriteLog,
      StorageFormat format)
      throws Exception {
    if (writeAheadLog != null) {
      writeAheadLog.close();
    }
    writeAheadLog =
        new CASDiskWriteAheadLog(
            storageName,
            storagePath,
            storagePath,
            ContextConfiguration.WAL_DEFAULT_NAME,
            12_000,
            128,
            null,
            null,
            Integer.MAX_VALUE,
            Integer.MAX_VALUE,
            25,
            true,
            Locale.US,
            -1,
            1000,
            false,
            false,
            true,
            10);

    files = new ClosableLinkedContainer<>(1024);
    wowCache =
        new WOWCache(
            PAGE_SIZE,
            false,
            bufferPool,
            writeAheadLog,
            doubleWriteLog,
            PAGES_FLUSH_INTERVAL,
            SHUTDOWN_TIMEOUT,
            EXCLUSIVE_WRITE_CACHE_MAX_SIZE,
            storagePath,
            storageName,
            files,
            1,
            ContextConfiguration.DOUBLE_WRITE_LOG_DEFAULT_NAME,
            ChecksumMode.StoreAndVerify,
            null,
            null,
            callFsync,
            Executors.newCachedThreadPool());
    wowCache.setStorageFormat(format);
    wowCache.loadRegisteredFiles();
  }

  @Test
  public void layout31FirstSaveAfterShadowFallbackPreservesRecoveryEvidence() throws Exception {
    wowCache.delete();
    createNewCache(false, new DoubleWriteLogNoOP(), StorageFormat.LAYOUT_31);
    final var a = new PageFileIdentity(PageFileRole.RECORD_DATA, 12302);
    final var b = new PageFileIdentity(PageFileRole.RECORD_DATA, 12301);
    wowCache.addFile(PageFileNames.layout28(a), a.internalId(), true);
    wowCache.close();
    final var primary = storagePath.resolve("non_durable_files.cm");
    Files.delete(primary);
    createNewCache(false, new DoubleWriteLogNoOP(), StorageFormat.LAYOUT_31);

    // The retained ID is still non-durable, so admission does not repair primary.
    assertTrue(wowCache.resolveRecoveryFile(PageFileNames.layout28(a),
        wowCache.externalFileId(a.internalId()), RecoveryFilePermission.RESTORE));
    assertFalse(Files.exists(primary));

    assertRegistryWriteStopsAt(1,
        () -> wowCache.addFile(PageFileNames.layout28(b), b.internalId(), true));
    assertEquals(IntOpenHashSet.of(a.internalId()), loadRegistryFromDisk());
  }

  @Test
  public void registryValidationFailureLeavesTheSurvivorUntouched() throws Exception {
    wowCache.delete();
    createNewCache(false, new DoubleWriteLogNoOP(), StorageFormat.LAYOUT_31);
    final var a = new PageFileIdentity(PageFileRole.RECORD_DATA, 12302);
    final var b = new PageFileIdentity(PageFileRole.RECORD_DATA, 12301);
    final var primary = storagePath.resolve("non_durable_files.cm");
    final var shadow = storagePath.resolve("non_durable_files_shadow.cm");
    wowCache.addFile(PageFileNames.layout28(a), a.internalId(), true);
    assertRegistrationFailsWhileWritingPrimary(PageFileNames.layout28(b), b.internalId(), primary);
    final var primaryBytes = Files.readAllBytes(primary);
    assertEquals(0, primaryBytes.length);
    final var shadowBytes = Files.readAllBytes(shadow);
    assertEquals(Set.of(a.internalId(), b.internalId()), registryIds(shadow));
    for (var unreadable : List.of(primary, shadow)) {
      final var failure = new IOException("registry readability check failed: " + unreadable);
      try (var channels = mockStatic(FileChannel.class, invocation -> {
        if (unreadable.equals(invocation.getArgument(0))
            && invocation.getArgument(1) == StandardOpenOption.READ) {
          throw failure;
        }
        return invocation.callRealMethod();
      })) {
        if (unreadable.equals(primary)) {
          // Recovery can fall back after an I/O error. A save must not treat it as absence.
          assertEquals(IntOpenHashSet.of(a.internalId(), b.internalId()), loadRegistryFromDisk());
        }
        assertEquals(failure, assertThrows(unreadable.toString(), IOException.class,
            () -> wowCache.addFile(PageFileNames.layout28(b), b.internalId(), false)));
      }
      assertArrayEquals(primaryBytes, Files.readAllBytes(primary));
      assertArrayEquals(shadowBytes, Files.readAllBytes(shadow));
    }
    assertFalse(wowCache.exists(wowCache.externalFileId(b.internalId())));
    wowCache.addFile(PageFileNames.layout28(b), b.internalId(), false);
    assertEquals(IntOpenHashSet.of(a.internalId()), loadRegistryFromDisk());
  }

  @Test
  public void registryRetryValidatesBytesLeftByFailedForceAndCanDeleteBoth() throws Exception {
    wowCache.delete();
    createNewCache(true, new DoubleWriteLogNoOP(), StorageFormat.LAYOUT_31);
    final var a = new PageFileIdentity(PageFileRole.RECORD_DATA, 12302);
    final var b = new PageFileIdentity(PageFileRole.RECORD_DATA, 12301);
    final var shadow = storagePath.resolve("non_durable_files_shadow.cm");
    final var primary = storagePath.resolve("non_durable_files.cm");
    final var failure = new IOException("shadow force failed");
    try (var channels = mockStatic(FileChannel.class, invocation -> {
      FileChannel channel = (FileChannel) invocation.callRealMethod();
      if (invocation.getMethod().getParameterTypes()[1] == java.nio.file.OpenOption[].class
          && shadow.equals(invocation.getArgument(0))) {
        channel = spy(channel);
        doThrow(failure).when(channel).force(true);
      }
      return channel;
    })) {
      assertEquals(failure, assertThrows(IOException.class,
          () -> wowCache.addFile(PageFileNames.layout28(a), a.internalId(), true)));
    }
    assertFalse(Files.exists(primary));

    assertRegistryWriteStopsAt(1,
        () -> wowCache.addFile(PageFileNames.layout28(b), b.internalId(), true));
    assertEquals(IntOpenHashSet.of(a.internalId()), loadRegistryFromDisk());

    // A durable admission repairs the authoritative empty set without opening either copy.
    try (var channels = mockStatic(FileChannel.class, CALLS_REAL_METHODS)) {
      wowCache.addFile(PageFileNames.layout28(a), a.internalId(), false);
      channels.verifyNoInteractions();
    }
    assertFalse(Files.exists(primary));
    assertFalse(Files.exists(shadow));

    // With no earlier members, a stopped first write leaves no image to protect.
    assertRegistryWriteStopsAt(1,
        () -> wowCache.addFile(PageFileNames.layout28(b), b.internalId(), true));
    wowCache.addFile(PageFileNames.layout28(b), b.internalId(), true);
    assertEquals(java.util.Set.of(b.internalId()), registryIds(primary));
    assertEquals(java.util.Set.of(b.internalId()), registryIds(shadow));
  }

  /** Layout 31 close neither serializes nor forces the map, with either fsync setting. */
  @Test
  public void layout31CleanCloseLeavesMapBytesAndBackupPathUntouched() throws Exception {
    for (boolean callFsync : new boolean[] {false, true}) {
      if (wowCache != null) {
        wowCache.delete();
      }
      createNewCache(callFsync, new DoubleWriteLogNoOP(), StorageFormat.LAYOUT_31);
      final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, callFsync ? 43 : 42);
      wowCache.addFile(PageFileNames.layout28(identity), identity.internalId());
      final var map = storagePath.resolve("name_id_map_v3.cm");
      final var bytes = new byte[] {7, 2, 8};
      Files.write(map, bytes);
      assertTrue(bytes.length > 0);
      final var backup = storagePath.resolve("name_id_map_v2_backup.cm");
      Files.createDirectory(backup);
      // A legacy close cannot open this nonempty directory as its backup channel.
      final var marker = backup.resolve("untouched");
      Files.write(marker, new byte[] {3, 1, 4});
      wowCache.close();
      wowCache = null;
      org.junit.Assert.assertArrayEquals(bytes, Files.readAllBytes(map));
      org.junit.Assert.assertArrayEquals(new byte[] {3, 1, 4}, Files.readAllBytes(marker));
      Files.delete(marker);
      Files.delete(backup);
    }
  }

  /** Layout 31 open ignores corrupt legacy variants and never creates a migrated V3 map. */
  @Test
  public void layout31OpenDoesNotMigrateLegacyMaps() throws Exception {
    wowCache.delete();
    final var bytes = new byte[] {9, 2, 6, 5};
    final var legacy = storagePath.resolve("name_id_map.cm");
    final var v2 = storagePath.resolve("name_id_map_v2.cm");
    Files.write(legacy, bytes);
    Files.write(v2, bytes);
    final var v3 = storagePath.resolve("name_id_map_v3.cm");
    createNewCache(true, new DoubleWriteLogNoOP(), StorageFormat.LAYOUT_31);
    assertTrue(wowCache.files().isEmpty());
    assertFalse(Files.exists(v3));
    assertFalse(Files.exists(storagePath.resolve("name_id_map_v3_t.cm")));
    org.junit.Assert.assertArrayEquals(bytes, Files.readAllBytes(legacy));
    org.junit.Assert.assertArrayEquals(bytes, Files.readAllBytes(v2));
    wowCache.close();
    wowCache = null;
    assertFalse(Files.exists(v3));
    org.junit.Assert.assertArrayEquals(bytes, Files.readAllBytes(legacy));
    org.junit.Assert.assertArrayEquals(bytes, Files.readAllBytes(v2));
  }

  /** Skipping map close does not hide a required file-close failure or lose its retry owner. */
  @Test
  public void layout31CloseReportsFileFailureWithoutAccessingMapBackup() throws Exception {
    wowCache.delete();
    createNewCache(true, new DoubleWriteLogNoOP(), StorageFormat.LAYOUT_31);
    final var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 42);
    final var fileId = wowCache.externalFileId(identity.internalId());
    assertTrue(wowCache.resolveRecoveryFile(PageFileNames.layout28(identity), fileId,
        RecoveryFilePermission.RESTORE));
    final var map = storagePath.resolve("name_id_map_v3.cm");
    final var bytes = new byte[] {7, 2, 8};
    Files.write(map, bytes);
    final var backup = storagePath.resolve("name_id_map_v2_backup.cm");
    Files.createDirectory(backup);
    final var real = files.remove(fileId);
    real.close();
    final var file = mock(File.class);
    when(file.isOpen()).thenReturn(true);
    when(file.getName()).thenReturn(PageFileNames.layout28DiskName(identity));
    final var failure = new StorageException(storageName, "required layout 31 file close failed");
    doThrow(failure).doNothing().when(file).close();
    files.add(fileId, file);
    org.junit.Assert.assertSame(failure, assertThrows(StorageException.class, wowCache::close));
    org.junit.Assert.assertSame(file, files.get(fileId));
    org.junit.Assert.assertArrayEquals(bytes, Files.readAllBytes(map));
    wowCache.close();
    assertEquals(null, files.get(fileId));
    wowCache = null;
    verify(file, org.mockito.Mockito.times(2)).close();
    org.junit.Assert.assertArrayEquals(bytes, Files.readAllBytes(map));
    assertTrue(Files.isDirectory(backup));
    Files.delete(backup);
  }

  /** An undecodable primary id invalidates the whole copy and selects the valid shadow. */
  @Test
  public void undecodablePrimaryFallsBackToShadow() throws Exception {
    assertUndecodableRegistryFallback(false);
  }

  /** Two checksummed but undecodable copies use the existing empty-set fallback. */
  @Test
  public void undecodableCopiesUseEmptyFallback() throws Exception {
    assertUndecodableRegistryFallback(true);
  }

  private void assertUndecodableRegistryFallback(boolean corruptShadow) throws Exception {
    wowCache.close();
    createNewCache(false, new DoubleWriteLogNoOP(), StorageFormat.LAYOUT_31);
    var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 12200);
    var name = PageFileNames.layout28(identity);
    var id = wowCache.addFile(name, wowCache.externalFileId(identity.internalId()), true);
    assertTrue(wowCache.isNonDurable(id));
    assertTrue(wowCache.resolveRecoveryFile(name, id, RecoveryFilePermission.RESTORE));
    wowCache.close();
    // A valid entry before the invalid one also proves that the copy is not partially accepted.
    var buffer = ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN);
    buffer.putInt(1).putLong(0).putInt(2).putInt(identity.internalId()).putInt(0);
    var hash = net.jpountz.xxhash.XXHashFactory.fastestInstance().hash64()
        .hash(buffer, 12, 12, 0xADF678FE45L);
    buffer.putLong(4, hash);
    Files.write(storagePath.resolve("non_durable_files.cm"), buffer.array());
    if (corruptShadow) {
      Files.write(storagePath.resolve("non_durable_files_shadow.cm"), buffer.array());
    }
    createNewCache(false, new DoubleWriteLogNoOP(), StorageFormat.LAYOUT_31);
    assertTrue(wowCache.files().isEmpty());
    assertTrue(wowCache.admitExpectedFile(identity));
    assertEquals(!corruptShadow, wowCache.isNonDurable(id));
    var state = wowCache.logicalFiles().live(identity.internalId());
    assertEquals(!corruptShadow, state.nonDurable());
    assertTrue(state.diskPresent());
    assertTrue(Files.exists(storagePath.resolve(PageFileNames.layout28DiskName(identity))));
  }

  private void reopenCache() throws Exception {
    wowCache.close();
    createNewCache();
  }

  /**
   * Creates a new WAL + WOWCache against the same storage path. Callers that already closed
   * the old cache (e.g., to corrupt side files before reopening) call this directly.
   */
  /** Handle-free deletion preserves alias tombstones and tolerates undecodable absent ids. */
  @Test
  public void identityHandleFreeDeletionLeavesMapsUnchanged() throws Exception {
    resetRegistryFixture();
    createNewCache(false, new DoubleWriteLogNoOP(), StorageFormat.LAYOUT_31);
    var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 12013);
    var name = PageFileNames.layout28(identity);
    long id = wowCache.externalFileId(identity.internalId());
    Files.createFile(storagePath.resolve(PageFileNames.layout28DiskName(identity)));
    assertTrue(wowCache.admitExpectedFile(identity));
    detachIdentity(id);
    var nameField = WOWCache.class.getDeclaredField("nameIdMap");
    var idField = WOWCache.class.getDeclaredField("idNameMap");
    nameField.setAccessible(true);
    idField.setAccessible(true);
    @SuppressWarnings("unchecked")
    var names = (java.util.Map<String, Integer>) nameField.get(wowCache);
    @SuppressWarnings("unchecked")
    var ids = (java.util.Map<Integer, String>) idField.get(wowCache);
    names.put("legacyAlias", -identity.internalId());
    ids.put(-identity.internalId(), "legacyAlias");
    var namesBefore = java.util.Map.copyOf(names);
    var idsBefore = java.util.Map.copyOf(ids);
    var registry = storagePath.resolve("name_id_map_v3.cm");
    byte[] registryBefore = {3, 5, 8};
    Files.write(registry, registryBefore);
    // Seed live logical state without restoring a physical handle.
    wowCache.logicalFiles().register(name, identity.internalId(), false);
    wowCache.deleteFile(id);
    assertFalse(Files.exists(storagePath.resolve(PageFileNames.layout28DiskName(identity))));
    assertTrue(wowCache.logicalFiles().deleted(identity.internalId()));
    assertEquals(namesBefore, names);
    assertEquals(idsBefore, ids);
    assertTrue(java.util.Arrays.equals(registryBefore, Files.readAllBytes(registry)));
    long invalidId = wowCache.externalFileId(Integer.MAX_VALUE);
    assertThrows(IllegalArgumentException.class, () -> PageFileIdentity.decode(Integer.MAX_VALUE));
    wowCache.deleteFile(invalidId);
    wowCache.deleteFile(id);
    assertEquals(namesBefore, names);
    assertEquals(idsBefore, ids);
    assertTrue(java.util.Arrays.equals(registryBefore, Files.readAllBytes(registry)));
  }

  /** Lookup waits for deletion's existing exclusion, then both threads finish without deadlock. */
  @Test(timeout = 20_000)
  public void identityDeletionAndLookupOverlapUnderExclusion() throws Exception {
    assertIdentityDeletionAndLookupOverlapUnderExclusion(true);
    assertIdentityDeletionAndLookupOverlapUnderExclusion(false);
  }

  private void assertIdentityDeletionAndLookupOverlapUnderExclusion(boolean expected)
      throws Exception {
    resetRegistryFixture();
    createNewCache(false, new DoubleWriteLogNoOP(), StorageFormat.LAYOUT_31);
    var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 12008);
    long id = wowCache.externalFileId(identity.internalId());
    if (expected) {
      Files.createFile(storagePath.resolve(PageFileNames.layout28DiskName(identity)));
      assertTrue(wowCache.admitExpectedFile(identity));
    } else {
      assertTrue(wowCache.resolveRecoveryFile(
          PageFileNames.layout28(identity), id, RecoveryFilePermission.RESTORE));
    }
    for (var fieldName : new String[] {"nameIdMap", "idNameMap"}) {
      var field = WOWCache.class.getDeclaredField(fieldName);
      field.setAccessible(true);
      ((java.util.Map<?, ?>) field.get(wowCache)).clear();
    }
    wowCache.logicalFiles().clear();
    var real = files.remove(id);
    var deleting = new java.util.concurrent.CountDownLatch(1);
    var release = new java.util.concurrent.CountDownLatch(1);
    var lookupStarted = new java.util.concurrent.CountDownLatch(1);
    var lookupThread = new java.util.concurrent.atomic.AtomicReference<Thread>();
    var lockField = WOWCache.class.getDeclaredField("filesLock");
    lockField.setAccessible(true);
    var lock = lockField.get(wowCache);
    var wrapped = spy(real);
    doAnswer(invocation -> {
      deleting.countDown();
      assertTrue(release.await(5, java.util.concurrent.TimeUnit.SECONDS));
      return invocation.callRealMethod();
    }).when(wrapped).delete();
    files.add(id, wrapped);
    var executor = Executors.newFixedThreadPool(2);
    try {
      var deletion = executor.submit(() -> {
        wowCache.deleteFile(id);
        return null;
      });
      assertTrue(deleting.await(5, java.util.concurrent.TimeUnit.SECONDS));
      var lookup = executor.submit(() -> {
        lookupThread.set(Thread.currentThread());
        lookupStarted.countDown();
        return expected ? wowCache.admitExpectedFile(identity)
            : wowCache.resolveRecoveryFile(null, id, RecoveryFilePermission.OPEN_ONLY);
      });
      assertTrue(lookupStarted.await(5, java.util.concurrent.TimeUnit.SECONDS));
      long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3);
      while (java.util.concurrent.locks.LockSupport.getBlocker(lookupThread.get()) != lock
          && !lookup.isDone() && System.nanoTime() < deadline) {
        Thread.sleep(1);
      }
      org.junit.Assert.assertSame("lookup must park on filesLock before deletion is released", lock,
          java.util.concurrent.locks.LockSupport.getBlocker(lookupThread.get()));
      assertFalse("lookup cannot pass the active deletion exclusion", lookup.isDone());
      release.countDown();
      deletion.get(5, java.util.concurrent.TimeUnit.SECONDS);
      assertFalse(lookup.get(5, java.util.concurrent.TimeUnit.SECONDS));
      assertFalse(Files.exists(storagePath.resolve(PageFileNames.layout28DiskName(identity))));
    } finally {
      release.countDown();
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS));
    }
  }

  /** Present computed files survive repeated creation replay and WAL-cut open without map entries. */
  @Test
  public void identityOpenPreservesContentWithoutMapOrLogicalMembership() throws Exception {
    wowCache.delete();
    createNewCache(false, new DoubleWriteLogNoOP(), StorageFormat.LAYOUT_31);
    var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 12002);
    var name = PageFileNames.layout28(identity);
    long id = wowCache.externalFileId(identity.internalId());
    assertTrue(wowCache.resolveRecoveryFile(name, id, RecoveryFilePermission.RESTORE));
    var file = files.get(id);
    file.allocateSpace(PAGE_SIZE);
    var bytes = new byte[PAGE_SIZE];
    java.util.Arrays.fill(bytes, (byte) 42);
    file.write(0, ByteBuffer.wrap(bytes));
    detachIdentity(id);
    var path = storagePath.resolve(PageFileNames.layout28DiskName(identity));
    var before = Files.readAllBytes(path);
    assertTrue(wowCache.resolveRecoveryFile(null, id, RecoveryFilePermission.OPEN_ONLY));
    assertTrue(wowCache.resolveRecoveryFile(name, id, RecoveryFilePermission.REPLAY_CREATE));
    assertTrue(java.util.Arrays.equals(before, Files.readAllBytes(path)));
    assertEquals(1, wowCache.getFilledUpTo(id));
    assertEquals(Integer.valueOf(identity.internalId()), wowCache.registeredFileId(name));
    wowCache.deleteFile(id);
  }

  /** Restore admission validates both canonical spelling and expected id before any creation. */
  @Test
  public void identityRestoreRejectsWrongNameAndIdBeforeCreating() throws Exception {
    wowCache.delete();
    createNewCache(false, new DoubleWriteLogNoOP(), StorageFormat.LAYOUT_31);
    var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 12003);
    var name = PageFileNames.layout28(identity);
    long id = wowCache.externalFileId(identity.internalId());
    assertThrows(IllegalArgumentException.class,
        () -> wowCache.resolveRecoveryFile("wrong.pcl", id, RecoveryFilePermission.RESTORE));
    assertThrows(IllegalArgumentException.class,
        () -> wowCache.resolveRecoveryFile(name, id + 1, RecoveryFilePermission.RESTORE));
    assertFalse(Files.exists(storagePath.resolve(PageFileNames.layout28DiskName(identity))));
    try (var ignored = StorageBirthTestSupport.poisonSessionMaps(wowCache)) {
      assertTrue(wowCache.resolveRecoveryFile(name, id, RecoveryFilePermission.RESTORE));
      assertTrue(Files.exists(storagePath.resolve(PageFileNames.layout28DiskName(identity))));
    }
    assertTrue(wowCache.resolveRecoveryFile(name, id, RecoveryFilePermission.REPLAY_CREATE));
    assertTrue(wowCache.resolveRecoveryFile(name, id, RecoveryFilePermission.RESTORE));
    wowCache.deleteFile(id);
  }

  /** Registry recovery retains unhydrated ids and cleanup deletes computed paths without deadlock. */
  @Test(timeout = 10000)
  public void identityCleanupWithoutMapOrHandleKeepsRegistryConsistent() throws Exception {
    wowCache.delete();
    createNewCache(false, new DoubleWriteLogNoOP(), StorageFormat.LAYOUT_31);
    var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 12004);
    var name = PageFileNames.layout28(identity);
    long id = wowCache.addFile(name, wowCache.externalFileId(identity.internalId()), true);
    assertTrue(wowCache.resolveRecoveryFile(name, id, RecoveryFilePermission.RESTORE));
    var path = storagePath.resolve(PageFileNames.layout28DiskName(identity));
    wowCache.close();
    // Model a crash image with a persisted registry but no identity-map evidence.
    for (var map : new String[] {"name_id_map.cm", "name_id_map_v2.cm",
        "name_id_map_v2_backup.cm", "name_id_map_v3.cm", "name_id_map_v3_t.cm"}) {
      var mapPath = storagePath.resolve(map);
      Files.deleteIfExists(mapPath);
      assertFalse(Files.exists(mapPath));
    }
    createNewCache(false, new DoubleWriteLogNoOP(), StorageFormat.LAYOUT_31);
    assertTrue(wowCache.isNonDurable(id));
    assertNull(files.get(id));
    assertTrue(Files.exists(path));
    var readCache = createReadCache();
    try {
      assertTrue(wowCache.deleteNonDurableFilesOnRecovery(readCache)
          .contains(identity.internalId()));
      assertFalse(wowCache.isNonDurable(id));
      assertTrue(loadRegistryFromDisk().isEmpty());
      assertFalse(Files.exists(path));
      assertEquals("logical deletion remains visible without map hydration",
          Integer.valueOf(-identity.internalId()), wowCache.registeredFileId(name));
      var namesField = WOWCache.class.getDeclaredField("nameIdMap");
      namesField.setAccessible(true);
      assertTrue("handle-free deletion leaves the session map absent",
          ((java.util.Map<?, ?>) namesField.get(wowCache)).isEmpty());
      assertFalse(wowCache.resolveRecoveryFile(null, id, RecoveryFilePermission.OPEN_ONLY));
      wowCache.deleteFile(id); // Repeating deletion must also make progress.
    } finally {
      readCache.clear();
    }
  }

  private void detachIdentity(long id) throws Exception {
    files.remove(id).close();
    for (var fieldName : new String[] {"nameIdMap", "idNameMap"}) {
      var field = WOWCache.class.getDeclaredField(fieldName);
      field.setAccessible(true);
      ((java.util.Map<?, ?>) field.get(wowCache)).clear();
    }
    wowCache.logicalFiles().clear();
  }

  private void createNewCache() throws Exception {
    createNewCache(false);
  }

  private void createNewCache(boolean callFsync) throws Exception {
    createNewCache(callFsync, new DoubleWriteLogNoOP());
  }

  private void createNewCache(boolean callFsync, DoubleWriteLog doubleWriteLog) throws Exception {
    writeAheadLog.close();
    writeAheadLog =
        new CASDiskWriteAheadLog(
            storageName,
            storagePath,
            storagePath,
            ContextConfiguration.WAL_DEFAULT_NAME,
            12_000,
            128,
            null,
            null,
            Integer.MAX_VALUE,
            Integer.MAX_VALUE,
            25,
            true,
            Locale.US,
            -1,
            1000,
            false,
            false,
            true,
            10);

    files = new ClosableLinkedContainer<>(1024);
    wowCache =
        new WOWCache(
            PAGE_SIZE,
            false,
            bufferPool,
            writeAheadLog,
            doubleWriteLog,
            PAGES_FLUSH_INTERVAL,
            SHUTDOWN_TIMEOUT,
            EXCLUSIVE_WRITE_CACHE_MAX_SIZE,
            storagePath,
            storageName,
            files,
            1,
            ContextConfiguration.DOUBLE_WRITE_LOG_DEFAULT_NAME,
            ChecksumMode.StoreAndVerify,
            null,
            null,
            callFsync,
            Executors.newCachedThreadPool());
    wowCache.loadRegisteredFiles();
  }

  /**
   * Verifies that non-durable file IDs are persisted to side files and correctly restored
   * after a close/reopen cycle. The non-durable file should still be reported as non-durable
   * after reopening.
   */
  @Test
  public void testNonDurableRegistryPersistsAcrossCloseReopen() throws Exception {
    final var bookedId = wowCache.bookFileId("ndPersist.tst");
    final var fileId = wowCache.addFile("ndPersist.tst", bookedId, true);
    assertTrue(wowCache.isNonDurable(fileId));

    // Also add a durable file to verify it remains durable
    final var durableId = wowCache.addFile("durablePersist.tst");
    assertFalse(wowCache.isNonDurable(durableId));

    reopenCache();

    // After reopen, non-durable file should still be non-durable
    final var restoredNdId = wowCache.fileIdByName("ndPersist.tst");
    assertTrue("Non-durable file must be findable by name after reopen", restoredNdId >= 0);
    assertTrue(
        "Non-durable status must survive close/reopen via side file persistence",
        wowCache.isNonDurable(restoredNdId));

    // Durable file should still be durable
    final var restoredDurableId = wowCache.fileIdByName("durablePersist.tst");
    assertTrue("Durable file must be findable by name after reopen", restoredDurableId >= 0);
    assertFalse(
        "Durable file should remain durable after close/reopen",
        wowCache.isNonDurable(restoredDurableId));
  }

  /**
   * Verifies that when the primary side file is corrupted (by truncating it), the shadow
   * copy is used as fallback and non-durable status is preserved.
   */
  @Test
  public void testCorruptPrimaryFallsBackToShadow() throws Exception {
    final var bookedId = wowCache.bookFileId("ndCorrupt.tst");
    final var fileId = wowCache.addFile("ndCorrupt.tst", bookedId, true);
    assertTrue(wowCache.isNonDurable(fileId));

    wowCache.close();

    // Corrupt the primary side file by truncating it
    final var primaryPath = storagePath.resolve("non_durable_files.cm");
    assertTrue("Primary side file should exist", Files.exists(primaryPath));
    try (var ch = java.nio.channels.FileChannel.open(primaryPath,
        java.nio.file.StandardOpenOption.WRITE)) {
      ch.truncate(2); // Truncate to an invalid size
    }

    // Reopen — should fall back to shadow
    createNewCache();

    final var restoredId = wowCache.fileIdByName("ndCorrupt.tst");
    assertTrue(restoredId >= 0);
    assertTrue(
        "Non-durable status must be recovered from shadow when primary is corrupt",
        wowCache.isNonDurable(restoredId));
  }

  /**
   * Verifies that when both the primary and shadow side files are missing or corrupt,
   * all files are treated as durable (safe fallback).
   */
  @Test
  public void testBothSideFilesCorruptTreatsAllAsDurable() throws Exception {
    final var bookedId = wowCache.bookFileId("ndBothCorrupt.tst");
    final var fileId = wowCache.addFile("ndBothCorrupt.tst", bookedId, true);
    assertTrue(wowCache.isNonDurable(fileId));

    wowCache.close();

    // Delete both side files
    Files.deleteIfExists(storagePath.resolve("non_durable_files.cm"));
    Files.deleteIfExists(storagePath.resolve("non_durable_files_shadow.cm"));

    // Reopen — should treat all files as durable
    createNewCache();

    final var restoredId = wowCache.fileIdByName("ndBothCorrupt.tst");
    assertTrue(restoredId >= 0);
    assertFalse(
        "With both side files missing, all files should be treated as durable",
        wowCache.isNonDurable(restoredId));
  }

  /**
   * Verifies that when the primary side file has a valid size but corrupted content (invalid
   * xxHash checksum), the shadow copy is used as fallback.
   */
  @Test
  public void testCorruptChecksumFallsBackToShadow() throws Exception {
    final var bookedId = wowCache.bookFileId("ndChecksum.tst");
    wowCache.addFile("ndChecksum.tst", bookedId, true);

    wowCache.close();

    // Corrupt the primary side file by overwriting content bytes (after version+hash header)
    // while keeping the file large enough to pass the size check
    final var primaryPath = storagePath.resolve("non_durable_files.cm");
    try (var ch = java.nio.channels.FileChannel.open(primaryPath,
        java.nio.file.StandardOpenOption.WRITE)) {
      // Overwrite the xxHash field with zeros to make the checksum invalid
      ch.position(4); // skip version
      ch.write(java.nio.ByteBuffer.allocate(8)); // zero out the hash
    }

    // Reopen — should fall back to shadow
    createNewCache();

    final var restoredId = wowCache.fileIdByName("ndChecksum.tst");
    assertTrue(restoredId >= 0);
    assertTrue(
        "Non-durable status must be recovered from shadow when primary has bad checksum",
        wowCache.isNonDurable(restoredId));
  }

  /**
   * Verifies that when both primary and shadow have corrupted checksums, the safe fallback
   * treats all files as durable.
   */
  @Test
  public void testBothChecksumCorruptTreatsAllAsDurable() throws Exception {
    final var bookedId = wowCache.bookFileId("ndBothBad.tst");
    wowCache.addFile("ndBothBad.tst", bookedId, true);

    wowCache.close();

    // Corrupt both files by zeroing the hash
    for (var fileName : new String[] {"non_durable_files.cm", "non_durable_files_shadow.cm"}) {
      final var path = storagePath.resolve(fileName);
      try (var ch = java.nio.channels.FileChannel.open(path,
          java.nio.file.StandardOpenOption.WRITE)) {
        ch.position(4);
        ch.write(java.nio.ByteBuffer.allocate(8));
      }
    }

    createNewCache();

    final var restoredId = wowCache.fileIdByName("ndBothBad.tst");
    assertTrue(restoredId >= 0);
    assertFalse(
        "With both checksums corrupt, all files should be treated as durable",
        wowCache.isNonDurable(restoredId));
  }

  /**
   * Verifies that a side file with an unsupported version is ignored (treated as corrupt).
   */
  @Test
  public void testUnsupportedVersionTreatsAsDurable() throws Exception {
    final var bookedId = wowCache.bookFileId("ndVersion.tst");
    wowCache.addFile("ndVersion.tst", bookedId, true);

    wowCache.close();

    // Overwrite the version field in both files to an unsupported value
    for (var fileName : new String[] {"non_durable_files.cm", "non_durable_files_shadow.cm"}) {
      final var path = storagePath.resolve(fileName);
      try (var ch = java.nio.channels.FileChannel.open(path,
          java.nio.file.StandardOpenOption.WRITE)) {
        ch.position(0);
        final var buf = java.nio.ByteBuffer.allocate(4);
        buf.putInt(999); // unsupported version
        buf.flip();
        ch.write(buf);
      }
    }

    createNewCache();

    final var restoredId = wowCache.fileIdByName("ndVersion.tst");
    assertTrue(restoredId >= 0);
    assertFalse(
        "With unsupported version, all files should be treated as durable",
        wowCache.isNonDurable(restoredId));
  }

  /**
   * Verifies that deleting the last non-durable file removes both side files, exercising
   * the empty-set deletion branch of writeNonDurableRegistry.
   */
  @Test
  public void testDeleteLastNonDurableFileRemovesSideFiles() throws Exception {
    final var bookedId = wowCache.bookFileId("ndLast.tst");
    final var fileId = wowCache.addFile("ndLast.tst", bookedId, true);
    assertTrue(Files.exists(storagePath.resolve("non_durable_files.cm")));
    assertTrue(Files.exists(storagePath.resolve("non_durable_files_shadow.cm")));

    wowCache.deleteFile(fileId);

    assertFalse(
        "Primary side file must be deleted when last non-durable file is removed",
        Files.exists(storagePath.resolve("non_durable_files.cm")));
    assertFalse(
        "Shadow side file must be deleted when last non-durable file is removed",
        Files.exists(storagePath.resolve("non_durable_files_shadow.cm")));
  }

  /**
   * Simulates a crash where the primary side file was never created but the shadow is valid.
   * Recovery must read the shadow and restore non-durable status.
   */
  @Test
  public void testPrimaryAbsentShadowPresentRestoresFromShadow() throws Exception {
    final var bookedId = wowCache.bookFileId("ndShadowOnly.tst");
    wowCache.addFile("ndShadowOnly.tst", bookedId, true);

    wowCache.close();

    // Remove only the primary; leave the shadow intact
    Files.delete(storagePath.resolve("non_durable_files.cm"));
    assertTrue(Files.exists(storagePath.resolve("non_durable_files_shadow.cm")));

    createNewCache();

    final var restoredId = wowCache.fileIdByName("ndShadowOnly.tst");
    assertTrue(restoredId >= 0);
    assertTrue(
        "Non-durable status must be recovered from shadow when primary is absent",
        wowCache.isNonDurable(restoredId));
  }

  /**
   * Verifies that delete() removes both non-durable side files alongside the name-id map.
   */
  @Test
  public void testDeleteRemovesSideFiles() throws Exception {
    final var bookedId = wowCache.bookFileId("ndDelete.tst");
    wowCache.addFile("ndDelete.tst", bookedId, true);

    // Verify side files exist
    assertTrue(Files.exists(storagePath.resolve("non_durable_files.cm")));
    assertTrue(Files.exists(storagePath.resolve("non_durable_files_shadow.cm")));

    wowCache.delete();
    wowCache = null;

    assertFalse(
        "Primary side file should be deleted after delete()",
        Files.exists(storagePath.resolve("non_durable_files.cm")));
    assertFalse(
        "Shadow side file should be deleted after delete()",
        Files.exists(storagePath.resolve("non_durable_files_shadow.cm")));
  }

  /**
   * Verifies that when no non-durable files exist, the side files are not created (or are
   * deleted if they existed from a previous state).
   */
  @Test
  public void testNoNonDurableFilesProducesNoSideFiles() throws Exception {
    // Add only durable files
    wowCache.addFile("durable1.tst");
    wowCache.addFile("durable2.tst");

    wowCache.close();

    assertFalse(
        "Primary side file should not exist when there are no non-durable files",
        Files.exists(storagePath.resolve("non_durable_files.cm")));
    assertFalse(
        "Shadow side file should not exist when there are no non-durable files",
        Files.exists(storagePath.resolve("non_durable_files_shadow.cm")));

    wowCache = null;
  }

  /**
   * Verifies that multiple non-durable file IDs are correctly serialized and deserialized
   * across a close/reopen cycle. Uses 3 non-durable files to exercise the multi-entry
   * iteration in both write and read paths of the side file.
   */
  @Test
  public void testMultipleNonDurableFilesPersistAcrossReopen() throws Exception {
    final var booked1 = wowCache.bookFileId("ndMulti1.tst");
    final var id1 = wowCache.addFile("ndMulti1.tst", booked1, true);
    final var booked2 = wowCache.bookFileId("ndMulti2.tst");
    final var id2 = wowCache.addFile("ndMulti2.tst", booked2, true);
    final var booked3 = wowCache.bookFileId("ndMulti3.tst");
    final var id3 = wowCache.addFile("ndMulti3.tst", booked3, true);
    final var durableId = wowCache.addFile("durableMulti.tst");

    assertTrue(wowCache.isNonDurable(id1));
    assertTrue(wowCache.isNonDurable(id2));
    assertTrue(wowCache.isNonDurable(id3));
    assertFalse(wowCache.isNonDurable(durableId));

    reopenCache();

    assertTrue(
        "First non-durable file must survive reopen",
        wowCache.isNonDurable(wowCache.fileIdByName("ndMulti1.tst")));
    assertTrue(
        "Second non-durable file must survive reopen",
        wowCache.isNonDurable(wowCache.fileIdByName("ndMulti2.tst")));
    assertTrue(
        "Third non-durable file must survive reopen",
        wowCache.isNonDurable(wowCache.fileIdByName("ndMulti3.tst")));
    assertFalse(
        "Durable file must remain durable after reopen",
        wowCache.isNonDurable(wowCache.fileIdByName("durableMulti.tst")));
  }

  // --- Dirty pages table tests ---

  /**
   * Verifies that calling updateDirtyPagesTable for a non-durable file's page does NOT add
   * the page to the dirtyPages map. This is the critical invariant: non-durable pages must
   * never enter the dirty pages table, because they have no WAL records and would block WAL
   * segment truncation.
   *
   * <p>Also verifies that a durable file's page IS added to the dirty pages table under the
   * same conditions, confirming the skip is targeted at non-durable files only.
   */
  @Test
  public void testUpdateDirtyPagesTableSkipsNonDurableFile() throws Exception {
    // Add a non-durable file
    final var bookedNdId = wowCache.bookFileId("ndDirty.tst");
    final var ndFileId = wowCache.addFile("ndDirty.tst", bookedNdId, true);
    assertTrue(wowCache.isNonDurable(ndFileId));

    // Add a durable file for comparison
    final var durableFileId = wowCache.addFile("durableDirty.tst");
    assertFalse(wowCache.isNonDurable(durableFileId));

    // Create sentinel CachePointers (null pointer/frame is fine — updateDirtyPagesTable
    // only reads fileId and pageIndex from the pointer)
    final var ndPointer0 = new CachePointer((PageFrame) null, null, ndFileId, 0);
    final var ndPointer42 = new CachePointer((PageFrame) null, null, ndFileId, 42);
    final var durablePointer = new CachePointer((PageFrame) null, null, durableFileId, 0);

    final var startLsn = new LogSequenceNumber(0, 0);

    // Call updateDirtyPagesTable for both files at multiple page indexes
    wowCache.updateDirtyPagesTable(ndPointer0, startLsn);
    wowCache.updateDirtyPagesTable(ndPointer42, startLsn);
    wowCache.updateDirtyPagesTable(durablePointer, startLsn);

    // Also test the null-LSN path (falls back to writeAheadLog.end()) to confirm the
    // early return fires before any LSN resolution logic
    final var ndPointerNullLsn = new CachePointer((PageFrame) null, null, ndFileId, 99);
    wowCache.updateDirtyPagesTable(ndPointerNullLsn, null);

    // Access the private dirtyPages field via reflection
    final Field dirtyPagesField = WOWCache.class.getDeclaredField("dirtyPages");
    dirtyPagesField.setAccessible(true);
    @SuppressWarnings("unchecked")
    final var dirtyPages =
        (ConcurrentHashMap<PageKey, LogSequenceNumber>) dirtyPagesField.get(wowCache);

    // Build the expected page keys using the internal file IDs
    final var ndInternalId = wowCache.internalFileId(ndFileId);
    final var durableInternalId = wowCache.internalFileId(durableFileId);
    final var ndPageKey0 = new PageKey(ndInternalId, 0);
    final var ndPageKey42 = new PageKey(ndInternalId, 42);
    final var ndPageKey99 = new PageKey(ndInternalId, 99);
    final var durablePageKey = new PageKey(durableInternalId, 0);

    assertFalse(
        "Non-durable page 0 must NOT appear in dirtyPages table",
        dirtyPages.containsKey(ndPageKey0));
    assertFalse(
        "Non-durable page 42 must NOT appear in dirtyPages table",
        dirtyPages.containsKey(ndPageKey42));
    assertFalse(
        "Non-durable page 99 (null LSN path) must NOT appear in dirtyPages table",
        dirtyPages.containsKey(ndPageKey99));
    assertTrue(
        "Durable page must appear in dirtyPages table",
        dirtyPages.containsKey(durablePageKey));
    assertEquals(
        "Durable page's dirty LSN must match the provided startLSN",
        startLsn,
        dirtyPages.get(durablePageKey));

    // Falsification: temporarily clear the nonDurableFileIds set so all files appear durable,
    // re-call updateDirtyPagesTable for the non-durable file, and verify the page IS now added.
    // This proves the early-return guard (not some other reason) prevented the insertion above.
    final Field ndSetField = WOWCache.class.getDeclaredField("nonDurableFileIds");
    ndSetField.setAccessible(true);
    final var originalSet = ndSetField.get(wowCache);
    try {
      ndSetField.set(wowCache, new IntOpenHashSet());

      wowCache.updateDirtyPagesTable(ndPointer0, startLsn);

      assertTrue(
          "Falsification: without the non-durable guard, the page must appear in dirtyPages",
          dirtyPages.containsKey(ndPageKey0));
    } finally {
      // Restore original set to avoid side effects on tearDown
      ndSetField.set(wowCache, originalSet);
    }
  }

  /**
   * Verifies that syncDataFiles skips non-durable files during the fsync loop. Uses a
   * WOWCache instance with callFsync=true and deletes the non-durable file's underlying
   * data file from disk before calling syncDataFiles. If the skip works correctly, no
   * IOException is thrown (the deleted file is never opened for fsync). If the skip were
   * absent, the method would fail trying to synch a file whose handle was invalidated.
   */
  @Test
  public void testSyncDataFilesSkipsNonDurableFiles() throws Exception {
    // Close the default cache (callFsync=false) and create one with callFsync=true
    wowCache.delete();
    writeAheadLog.close();

    writeAheadLog =
        new CASDiskWriteAheadLog(
            storageName,
            storagePath,
            storagePath,
            ContextConfiguration.WAL_DEFAULT_NAME,
            12_000,
            128,
            null,
            null,
            Integer.MAX_VALUE,
            Integer.MAX_VALUE,
            25,
            true,
            Locale.US,
            -1,
            1000,
            false,
            false,
            true,
            10);

    files = new ClosableLinkedContainer<>(1024);
    wowCache =
        new WOWCache(
            PAGE_SIZE,
            false,
            bufferPool,
            writeAheadLog,
            new DoubleWriteLogNoOP(),
            PAGES_FLUSH_INTERVAL,
            SHUTDOWN_TIMEOUT,
            EXCLUSIVE_WRITE_CACHE_MAX_SIZE,
            storagePath,
            storageName,
            files,
            1,
            ContextConfiguration.DOUBLE_WRITE_LOG_DEFAULT_NAME,
            ChecksumMode.StoreAndVerify,
            null,
            null,
            true, // callFsync=true
            Executors.newCachedThreadPool());
    wowCache.loadRegisteredFiles();

    // Create a durable file
    final var durableFileId = wowCache.addFile("durableSync.tst");
    assertFalse(wowCache.isNonDurable(durableFileId));

    // Create a non-durable file
    final var bookedNdId = wowCache.bookFileId("ndSync.tst");
    final var ndFileId = wowCache.addFile("ndSync.tst", bookedNdId, true);
    assertTrue(wowCache.isNonDurable(ndFileId));

    // Verify callFsync is true via reflection — ensures we are testing the fsync path,
    // not the trivial no-fsync path. Without this, the test could pass even if the
    // WOWCache was accidentally constructed with callFsync=false.
    final Field callFsyncField = WOWCache.class.getDeclaredField("callFsync");
    callFsyncField.setAccessible(true);
    assertTrue("WOWCache must have callFsync=true for this test",
        callFsyncField.getBoolean(wowCache));

    // Close the non-durable file's channel via the ClosableLinkedContainer. When
    // syncDataFiles attempts to fsync a closed channel, it throws. If the non-durable
    // skip works correctly, the closed channel is never reached.
    final var ndExternalId = wowCache.externalFileId(
        wowCache.internalFileId(ndFileId));
    final var ndEntry = files.acquire(ndExternalId);
    assertFalse("Non-durable file entry must exist", ndEntry == null);
    ndEntry.get().close();
    files.release(ndEntry);

    // syncDataFiles should succeed — the non-durable file is skipped before fsync.
    // The durable file's channel is still open, so its fsync proceeds normally.
    wowCache.syncDataFiles();
  }

  /**
   * Verifies that file IDs present in the side file but absent from the name-id map
   * (stale entries from a crash or manual edit) are silently dropped during reload.
   * Exercises the idNameMap.containsKey filter in readNonDurableRegistryFile.
   */
  @Test
  public void testStaleFileIdInSideFileIsFilteredOnReload() throws Exception {
    // Register two non-durable files
    final var booked1 = wowCache.bookFileId("ndStale1.tst");
    final var nd1 = wowCache.addFile("ndStale1.tst", booked1, true);
    final var booked2 = wowCache.bookFileId("ndStale2.tst");
    final var nd2 = wowCache.addFile("ndStale2.tst", booked2, true);

    // Close to persist both IDs in the side file
    wowCache.close();

    // Save the side files that contain both nd1 and nd2
    final var primaryPath = storagePath.resolve("non_durable_files.cm");
    final var shadowPath = storagePath.resolve("non_durable_files_shadow.cm");
    final var savedPrimary = Files.readAllBytes(primaryPath);
    final var savedShadow = Files.readAllBytes(shadowPath);

    // Reopen and delete nd1 (this rewrites side files without nd1)
    createNewCache();
    wowCache.deleteFile(nd1);
    wowCache.close();

    // Restore the old side files that still reference both nd1 and nd2
    Files.write(primaryPath, savedPrimary);
    Files.write(shadowPath, savedShadow);

    createNewCache();

    // nd1 was deleted from the name-id map, so its stale entry should be filtered out
    assertFalse(
        "Stale file ID should be filtered out on reload",
        wowCache.isNonDurable(nd1));
    // nd2 still exists, so it should be preserved
    final var restoredNd2 = wowCache.fileIdByName("ndStale2.tst");
    assertTrue(restoredNd2 >= 0);
    assertTrue(
        "Valid non-durable file should survive reload with stale entries",
        wowCache.isNonDurable(restoredNd2));
  }

  // --- Crash recovery deletion tests ---

  /**
   * Creates a LockFreeReadCache instance for use by crash recovery tests.
   */
  private LockFreeReadCache createReadCache() {
    final long maxMemory = 64L * 1024 * 1024; // 64 MB
    return new LockFreeReadCache(bufferPool, maxMemory, PAGE_SIZE);
  }

  /**
   * Verifies that deleteNonDurableFilesOnRecovery removes non-durable files from both caches,
   * cleans up name-id maps, and returns the correct set of deleted internal file IDs.
   * Durable files must remain intact.
   */
  @Test
  public void testDeleteNonDurableFilesOnRecovery() throws Exception {
    // Register a durable and a non-durable file
    final var durableId = wowCache.addFile("recoverDurable.tst");
    final var bookedNdId = wowCache.bookFileId("recoverNd.tst");
    final var ndFileId = wowCache.addFile("recoverNd.tst", bookedNdId, true);

    assertTrue(wowCache.isNonDurable(ndFileId));
    assertFalse(wowCache.isNonDurable(durableId));
    assertTrue(wowCache.exists(ndFileId));
    assertTrue(wowCache.exists(durableId));

    final var readCache = createReadCache();
    try {
      final var deletedIds = wowCache.deleteNonDurableFilesOnRecovery(readCache);

      // Verify the returned set contains the non-durable file's internal ID
      assertFalse("Deleted set should not be empty", deletedIds.isEmpty());
      final var ndIntId = wowCache.internalFileId(ndFileId);
      assertTrue(
          "Deleted set must contain the non-durable file's internal ID",
          deletedIds.contains(ndIntId));

      // Non-durable file should be gone from write cache
      assertFalse(
          "Non-durable file must not exist in write cache after recovery deletion",
          wowCache.exists(ndFileId));

      // Non-durable file should no longer be in the non-durable registry
      assertFalse(
          "Non-durable file must be removed from registry after recovery deletion",
          wowCache.isNonDurable(ndFileId));

      // Durable file must remain
      assertTrue(
          "Durable file must still exist after recovery deletion",
          wowCache.exists(durableId));
      assertFalse(wowCache.isNonDurable(durableId));

      // Side files should be deleted
      assertFalse(
          "Primary side file should be deleted after recovery",
          Files.exists(storagePath.resolve("non_durable_files.cm")));
      assertFalse(
          "Shadow side file should be deleted after recovery",
          Files.exists(storagePath.resolve("non_durable_files_shadow.cm")));
    } finally {
      readCache.deleteStorage(wowCache);
      wowCache = null;
    }
  }

  /**
   * Verifies that deleteNonDurableFilesOnRecovery correctly handles multiple non-durable files,
   * deleting all of them while preserving durable files.
   */
  @Test
  public void testDeleteMultipleNonDurableFilesOnRecovery() throws Exception {
    final var durableId = wowCache.addFile("multiRecoverDurable.tst");

    final var booked1 = wowCache.bookFileId("multiRecoverNd1.tst");
    final var nd1 = wowCache.addFile("multiRecoverNd1.tst", booked1, true);
    final var booked2 = wowCache.bookFileId("multiRecoverNd2.tst");
    final var nd2 = wowCache.addFile("multiRecoverNd2.tst", booked2, true);

    final var readCache = createReadCache();
    try {
      final var deletedIds = wowCache.deleteNonDurableFilesOnRecovery(readCache);

      assertEquals("Should have deleted 2 non-durable files", 2, deletedIds.size());

      // Both non-durable files should be gone
      assertFalse(wowCache.exists(nd1));
      assertFalse(wowCache.exists(nd2));

      // Durable file must remain
      assertTrue(wowCache.exists(durableId));
    } finally {
      readCache.deleteStorage(wowCache);
      wowCache = null;
    }
  }

  /**
   * Verifies that deleteNonDurableFilesOnRecovery is a no-op when no non-durable files exist,
   * returning an empty set without affecting durable files.
   */
  @Test
  public void testDeleteNonDurableFilesOnRecoveryWithEmptyRegistry() throws Exception {
    // Only durable files
    final var durableId = wowCache.addFile("emptyRecoverDurable.tst");

    final var readCache = createReadCache();
    try {
      final var deletedIds = wowCache.deleteNonDurableFilesOnRecovery(readCache);

      assertTrue("Deleted set should be empty when no non-durable files exist",
          deletedIds.isEmpty());
      assertTrue("Durable file must still exist", wowCache.exists(durableId));
    } finally {
      readCache.deleteStorage(wowCache);
      wowCache = null;
    }
  }

  /**
   * Verifies that after close/reopen (simulating a crash where the side file persisted the
   * non-durable IDs), deleteNonDurableFilesOnRecovery correctly deletes the non-durable files
   * that were restored from the side file.
   */
  @Test
  public void testDeleteNonDurableFilesOnRecoveryAfterReopen() throws Exception {
    // Register a non-durable file and a durable file
    final var bookedNdId = wowCache.bookFileId("reopenRecoverNd.tst");
    final var ndFileId = wowCache.addFile("reopenRecoverNd.tst", bookedNdId, true);
    final var durableId = wowCache.addFile("reopenRecoverDurable.tst");

    // Simulate restart by closing and reopening
    reopenCache();

    // Verify non-durable status was restored from side file
    final var restoredNdId = wowCache.fileIdByName("reopenRecoverNd.tst");
    assertTrue(restoredNdId >= 0);
    assertTrue(wowCache.isNonDurable(restoredNdId));

    // Now perform crash recovery deletion
    final var readCache = createReadCache();
    try {
      final var deletedIds = wowCache.deleteNonDurableFilesOnRecovery(readCache);

      assertFalse("Should have deleted the non-durable file", deletedIds.isEmpty());
      assertFalse(
          "Non-durable file should be gone after recovery",
          wowCache.exists(restoredNdId));

      // Durable file must remain
      final var restoredDurableId = wowCache.fileIdByName("reopenRecoverDurable.tst");
      assertTrue(restoredDurableId >= 0);
      assertTrue(wowCache.exists(restoredDurableId));
    } finally {
      readCache.deleteStorage(wowCache);
      wowCache = null;
    }
  }

  /**
   * Verifies that deleteNonDurableFilesOnRecovery succeeds when the non-durable file's
   * on-disk data file is already missing (e.g., never flushed to disk or already deleted by
   * a prior recovery). The underlying deleteFile handles missing OS files gracefully without
   * throwing — this tests the success path, not the exception-handling path.
   */
  @Test
  public void testDeleteNonDurableFilesOnRecoverySucceedsWhenDiskFileMissing() throws Exception {
    final var bookedNdId = wowCache.bookFileId("missingOnDisk.tst");
    final var ndFileId = wowCache.addFile("missingOnDisk.tst", bookedNdId, true);
    assertTrue(wowCache.isNonDurable(ndFileId));

    // Manually delete the on-disk data file to simulate a crash where data was never flushed
    final var intId = wowCache.internalFileId(ndFileId);
    final var nativeFileName = wowCache.nativeFileNameById(ndFileId);
    assertNotNull("nativeFileName should not be null", nativeFileName);
    final var dataFilePath = storagePath.resolve(nativeFileName);
    assertTrue("Data file should exist before manual deletion", Files.exists(dataFilePath));
    Files.delete(dataFilePath);
    assertFalse("Data file should be gone after manual deletion", Files.exists(dataFilePath));

    final var readCache = createReadCache();
    try {
      // This should not throw — the missing file should be handled gracefully
      final var deletedIds = wowCache.deleteNonDurableFilesOnRecovery(readCache);

      // The returned set should still contain the file ID (it was in the registry)
      assertTrue(
          "Deleted set must contain the non-durable file's internal ID even if disk file missing",
          deletedIds.contains(intId));

      // Side files should be cleaned up
      assertFalse(
          "Primary side file should be deleted after recovery",
          Files.exists(storagePath.resolve("non_durable_files.cm")));
      assertFalse(
          "Shadow side file should be deleted after recovery",
          Files.exists(storagePath.resolve("non_durable_files_shadow.cm")));
    } finally {
      readCache.deleteStorage(wowCache);
      wowCache = null;
    }
  }

  /**
   * Verifies that calling deleteNonDurableFilesOnRecovery twice is idempotent: the second call
   * returns an empty set and does not throw, since the first call already deleted everything.
   */
  @Test
  public void testDeleteNonDurableFilesOnRecoveryIsIdempotent() throws Exception {
    final var bookedNdId = wowCache.bookFileId("idempotent.tst");
    wowCache.addFile("idempotent.tst", bookedNdId, true);

    final var readCache = createReadCache();
    try {
      // First call — should delete the file
      final var firstResult = wowCache.deleteNonDurableFilesOnRecovery(readCache);
      assertFalse("First call should return non-empty set", firstResult.isEmpty());

      // Second call — should be a no-op
      final var secondResult = wowCache.deleteNonDurableFilesOnRecovery(readCache);
      assertTrue(
          "Second call should return empty set (everything already deleted)",
          secondResult.isEmpty());
    } finally {
      readCache.deleteStorage(wowCache);
      wowCache = null;
    }
  }

  /**
   * Verifies that clean shutdown preserves both non-durable side files on disk, confirming
   * they are available for crash recovery identification on the next startup. Also verifies
   * that after a clean reopen, non-durable files remain intact (not deleted) and recovery
   * deletion correctly removes them.
   */
  @Test
  public void testCleanShutdownPreservesSideFilesForCrashRecovery() throws Exception {
    final var bookedNdId = wowCache.bookFileId("ndShutdown.tst");
    wowCache.addFile("ndShutdown.tst", bookedNdId, true);
    final var durableId = wowCache.addFile("durableShutdown.tst");

    // Side files should exist while cache is open
    assertTrue(
        "Primary side file should exist before close",
        Files.exists(storagePath.resolve("non_durable_files.cm")));
    assertTrue(
        "Shadow side file should exist before close",
        Files.exists(storagePath.resolve("non_durable_files_shadow.cm")));

    // Close cleanly
    wowCache.close();

    // Side files must survive clean shutdown
    assertTrue(
        "Primary side file must survive clean shutdown",
        Files.exists(storagePath.resolve("non_durable_files.cm")));
    assertTrue(
        "Shadow side file must survive clean shutdown",
        Files.exists(storagePath.resolve("non_durable_files_shadow.cm")));

    // Reopen and verify non-durable file is still present (not deleted on clean open)
    createNewCache();
    final var restoredNdId = wowCache.fileIdByName("ndShutdown.tst");
    assertTrue(restoredNdId >= 0);
    assertTrue(
        "Non-durable file should be present after clean reopen (not crash recovery)",
        wowCache.isNonDurable(restoredNdId));
    assertTrue(
        "Non-durable file should exist in write cache after clean reopen",
        wowCache.exists(restoredNdId));

    // Now simulate crash recovery by calling deleteNonDurableFilesOnRecovery
    final var readCache = createReadCache();
    try {
      final var deletedIds = wowCache.deleteNonDurableFilesOnRecovery(readCache);

      assertFalse("Recovery should have deleted the non-durable file", deletedIds.isEmpty());
      assertFalse(
          "Non-durable file should be gone after crash recovery",
          wowCache.exists(restoredNdId));

      // Durable file must still exist
      final var restoredDurableId = wowCache.fileIdByName("durableShutdown.tst");
      assertTrue(restoredDurableId >= 0);
      assertTrue(wowCache.exists(restoredDurableId));

      // Side files should be cleaned up after recovery
      assertFalse(
          "Primary side file should be deleted after recovery",
          Files.exists(storagePath.resolve("non_durable_files.cm")));
    } finally {
      readCache.deleteStorage(wowCache);
      wowCache = null;
    }
  }

  /**
   * TC1/TY1 — Verifies partial failure behavior of deleteNonDurableFilesOnRecovery: when
   * readCache.deleteFile() throws for one non-durable file while succeeding for another, the
   * method must:
   * (1) return deletedIds containing BOTH IDs (snapshot taken before any deletion),
   * (2) keep the failed file in the live registry,
   * (3) remove the successful file from the live registry,
   * (4) persist remaining (failed) IDs to the side file for next recovery retry.
   */
  @Test
  public void testDeleteNonDurableFilesOnRecoveryPartialFailure() throws Exception {
    // Register two non-durable files and one durable file
    final var durableId = wowCache.addFile("partialRecoverDurable.tst");

    final var booked1 = wowCache.bookFileId("partialRecoverNd1.tst");
    final var nd1 = wowCache.addFile("partialRecoverNd1.tst", booked1, true);
    final var booked2 = wowCache.bookFileId("partialRecoverNd2.tst");
    final var nd2 = wowCache.addFile("partialRecoverNd2.tst", booked2, true);

    final var nd1IntId = wowCache.internalFileId(nd1);
    final var nd2IntId = wowCache.internalFileId(nd2);

    assertTrue(wowCache.isNonDurable(nd1));
    assertTrue(wowCache.isNonDurable(nd2));

    // Create a spy ReadCache that throws for nd2 but delegates normally for nd1
    final var readCache = spy(createReadCache());
    doThrow(new IOException("Simulated disk failure for nd2"))
        .when(readCache).deleteFile(eq(nd2), any());

    try {
      final var deletedIds = wowCache.deleteNonDurableFilesOnRecovery(readCache);

      // (1) deletedIds is a snapshot taken before deletion — must contain exactly both IDs
      assertEquals(
          "Snapshot should contain exactly 2 non-durable IDs",
          2, deletedIds.size());
      assertTrue(
          "Snapshot should contain nd1 internal ID",
          deletedIds.contains(nd1IntId));
      assertTrue(
          "Snapshot should contain nd2 internal ID",
          deletedIds.contains(nd2IntId));

      // (2) Failed file (nd2) must remain in the live non-durable registry
      assertTrue(
          "Failed file should still be in non-durable registry",
          wowCache.isNonDurable(nd2));

      // (3) Successful file (nd1) must be removed from the live registry
      assertFalse(
          "Successfully deleted file should be removed from registry",
          wowCache.isNonDurable(nd1));
      assertFalse(
          "Successfully deleted file should no longer exist in cache",
          wowCache.exists(nd1));

      // (4) Side files should still exist — writeNonDurableRegistry() persisted
      //     the remaining failed ID
      assertTrue(
          "Primary side file should exist after partial failure",
          Files.exists(storagePath.resolve("non_durable_files.cm")));
      assertTrue(
          "Shadow side file should exist after partial failure",
          Files.exists(storagePath.resolve("non_durable_files_shadow.cm")));

      // (5) Re-read side files to verify only the failed ID is persisted
      final var restoredIds = readNonDurableIdsFromSideFile();
      assertEquals(
          "Side file should contain exactly one ID (the failed file)",
          1, restoredIds.size());
      assertTrue(
          "Side file should contain the failed file's internal ID",
          restoredIds.contains(nd2IntId));

      // (6) Verify readCache.deleteFile was actually called for the successful file
      verify(readCache).deleteFile(eq(nd1), any());

      // Durable file must remain intact
      assertTrue(wowCache.exists(durableId));
      assertFalse(wowCache.isNonDurable(durableId));
    } finally {
      // nd2 still exists — delete via wowCache directly (not readCache spy)
      if (wowCache != null) {
        try {
          // Use a fresh readCache for cleanup to avoid the spy's exception
          var cleanupReadCache = createReadCache();
          cleanupReadCache.deleteStorage(wowCache);
        } catch (Exception ignored) {
          // best-effort cleanup
        }
        wowCache = null;
      }
    }
  }

  // --- Flush path tests ---

  /**
   * Writes data to a page and stores it in the write cache.
   */
  private void writeAndStorePage(long fileId, int pageIndex, byte[] data) throws Exception {
    // Extend the file to the target pageIndex via the total loadOrAdd primitive;
    // release the temporary referrer immediately since the subsequent load() bumps its own.
    wowCache.loadOrAdd(fileId, pageIndex, false).decrementReadersReferrer();
    var ptr = wowCache.load(fileId, pageIndex, new ModifiableBoolean(), false);
    long stamp = ptr.acquireExclusiveLock();
    var buf = ptr.getBuffer();
    assertNotNull(buf);
    buf.put(DurablePage.NEXT_FREE_POSITION, data);
    DurablePage.setLogSequenceNumberForPage(buf, new LogSequenceNumber(0, 0));
    ptr.releaseExclusiveLock(stamp);
    wowCache.store(fileId, pageIndex, ptr);
    ptr.decrementReadersReferrer();
  }

  /**
   * Verifies that the partitioned flush path works end-to-end for both durable and non-durable
   * files. When dirty pages exist for both file types, {@code partitionAndFlushChunks} splits
   * them into durable chunks (flushed via {@code flushPages} with DWL + fsync) and non-durable
   * chunks (flushed via {@code flushNonDurablePages} without DWL/fsync).
   *
   * <p>The test writes pages, flushes via {@code close(fileId, true)} (per-file flush),
   * then reads data back from disk. The per-file flush goes through executeFileFlush →
   * partitionAndFlushChunks → flushPages / flushNonDurablePages.
   *
   * <p>This test covers:
   * <ul>
   *   <li>{@code partitionAndFlushChunks} — partition logic and dual-path dispatch</li>
   *   <li>{@code flushNonDurablePages} — entire method (write without DWL/fsync)</li>
   *   <li>{@code flushPages} — durable flush path (with DWL)</li>
   *   <li>{@code executeFileFlush} — page copy logic for both file types</li>
   * </ul>
   */
  @Test
  public void testFlushMixedDurableAndNonDurablePages() throws Exception {
    // Create one durable and one non-durable file
    final var durableFileId = wowCache.addFile("flushDurable.tst");
    assertFalse(wowCache.isNonDurable(durableFileId));

    final var bookedNdId = wowCache.bookFileId("flushNonDurable.tst");
    final var ndFileId = wowCache.addFile("flushNonDurable.tst", bookedNdId, true);
    assertTrue(wowCache.isNonDurable(ndFileId));

    // Write pages to both files
    final var durableData = new byte[] {1, 2, 3, 4, 5, 6, 7, 8};
    final var ndData = new byte[] {10, 20, 30, 40, 50, 60, 70, 80};

    writeAndStorePage(durableFileId, 0, durableData);
    writeAndStorePage(ndFileId, 0, ndData);

    // Per-file flush goes through executeFileFlush → partitionAndFlushChunks,
    // which routes durable chunks to flushPages and non-durable to flushNonDurablePages.
    wowCache.close(durableFileId, true);
    wowCache.close(ndFileId, true);

    // Re-load from disk to verify data was written correctly.
    // After close(fileId, true), the pages are flushed and removed from write cache,
    // so load() reads from the on-disk file.
    var durableCheck = wowCache.load(durableFileId, 0, new ModifiableBoolean(), false);
    var checkBuf = durableCheck.getBuffer();
    assertNotNull(checkBuf);
    var readData = new byte[8];
    checkBuf.get(DurablePage.NEXT_FREE_POSITION, readData);
    durableCheck.decrementReadersReferrer();
    for (int i = 0; i < 8; i++) {
      assertEquals("Durable page data mismatch at offset " + i, durableData[i], readData[i]);
    }

    var ndCheck = wowCache.load(ndFileId, 0, new ModifiableBoolean(), false);
    checkBuf = ndCheck.getBuffer();
    assertNotNull(checkBuf);
    checkBuf.get(DurablePage.NEXT_FREE_POSITION, readData);
    ndCheck.decrementReadersReferrer();
    for (int i = 0; i < 8; i++) {
      assertEquals("Non-durable page data mismatch at offset " + i, ndData[i], readData[i]);
    }
  }

  /**
   * Verifies that flushing only non-durable files (no durable files in the flush set) goes
   * through the non-durable flush path without triggering WAL flush or DWL writes. The fast
   * path in {@code executeFileFlush} detects an all-non-durable file set and skips WAL flush.
   */
  @Test
  public void testFlushOnlyNonDurablePages() throws Exception {
    final var bookedNdId = wowCache.bookFileId("flushNdOnly.tst");
    final var ndFileId = wowCache.addFile("flushNdOnly.tst", bookedNdId, true);
    assertTrue(wowCache.isNonDurable(ndFileId));

    final var data = new byte[] {11, 22, 33, 44, 55, 66, 77, 88};

    writeAndStorePage(ndFileId, 0, data);

    // Per-file flush for non-durable-only: executeFileFlush → partitionAndFlushChunks
    // → flushNonDurablePages (all chunks are non-durable, WAL flush is skipped)
    wowCache.close(ndFileId, true);

    // Re-load from disk (file was closed, but WOWCache still manages the name-id map)
    var check = wowCache.load(ndFileId, 0, new ModifiableBoolean(), false);
    var checkBuf = check.getBuffer();
    assertNotNull(checkBuf);
    var readData = new byte[8];
    checkBuf.get(DurablePage.NEXT_FREE_POSITION, readData);
    check.decrementReadersReferrer();
    for (int i = 0; i < 8; i++) {
      assertEquals("Non-durable page data mismatch at offset " + i, data[i], readData[i]);
    }
  }

  /**
   * Verifies that flushing multiple pages across both durable and non-durable files exercises
   * the chunk-splitting logic in the flush path. Multiple pages ensure that chunk boundaries
   * are hit and that each chunk is correctly classified as durable or non-durable.
   */
  @Test
  public void testFlushMultiplePagesPartitioned() throws Exception {
    final var durableFileId = wowCache.addFile("flushMultiDurable.tst");
    final var bookedNdId = wowCache.bookFileId("flushMultiNd.tst");
    final var ndFileId = wowCache.addFile("flushMultiNd.tst", bookedNdId, true);

    // Write 5 pages to each file
    for (int p = 0; p < 5; p++) {
      writeAndStorePage(durableFileId, p, new byte[] {(byte) (p + 1), 0, 0, 0, 0, 0, 0, 0});
      writeAndStorePage(ndFileId, p, new byte[] {(byte) (p + 100), 0, 0, 0, 0, 0, 0, 0});
    }

    // Per-file flush goes through partitionAndFlushChunks for each file
    wowCache.close(durableFileId, true);
    wowCache.close(ndFileId, true);

    // Verify all durable pages
    for (int p = 0; p < 5; p++) {
      var ptr = wowCache.load(durableFileId, p, new ModifiableBoolean(), false);
      var buf = ptr.getBuffer();
      assertNotNull(buf);
      assertEquals(
          "Durable page " + p + " data mismatch",
          (byte) (p + 1),
          buf.get(DurablePage.NEXT_FREE_POSITION));
      ptr.decrementReadersReferrer();
    }

    // Verify all non-durable pages
    for (int p = 0; p < 5; p++) {
      var ptr = wowCache.load(ndFileId, p, new ModifiableBoolean(), false);
      var buf = ptr.getBuffer();
      assertNotNull(buf);
      assertEquals(
          "Non-durable page " + p + " data mismatch",
          (byte) (p + 100),
          buf.get(DurablePage.NEXT_FREE_POSITION));
      ptr.decrementReadersReferrer();
    }
  }

  /**
   * Reads the non-durable IDs from the primary side file (non_durable_files.cm).
   * Format: [4 bytes version] [8 bytes xxHash64] [4 bytes count] [count * 4 bytes IDs]
   * (big-endian, matching writeNonDurableRegistry)
   */
  private IntOpenHashSet readNonDurableIdsFromSideFile() throws IOException {
    final var path = storagePath.resolve("non_durable_files.cm");
    final var bytes = Files.readAllBytes(path);
    final var buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
    // Version field — detect format drift if writeNonDurableRegistry changes
    final var version = buf.getInt();
    assertEquals("Unexpected side file version", 1, version);
    // Skip xxHash (8 bytes)
    buf.position(buf.position() + 8);
    final var count = buf.getInt();
    final var ids = new IntOpenHashSet(count);
    for (int i = 0; i < count; i++) {
      ids.add(buf.getInt());
    }
    return ids;
  }
}
