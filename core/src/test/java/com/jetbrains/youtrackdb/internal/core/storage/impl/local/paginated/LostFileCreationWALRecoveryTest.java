package com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeFalse;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.common.collection.closabledictionary.ClosableLinkedContainer;
import com.jetbrains.youtrackdb.internal.common.io.FileUtils;
import com.jetbrains.youtrackdb.internal.common.io.IOUtils;
import com.jetbrains.youtrackdb.internal.core.config.ContextConfiguration;
import com.jetbrains.youtrackdb.internal.core.config.YouTrackDBConfig;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.engine.Engine;
import com.jetbrains.youtrackdb.internal.core.exception.StorageException;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass;
import com.jetbrains.youtrackdb.internal.core.storage.cache.ReadCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.WriteCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.WriteCache.RecoveryFilePermission;
import com.jetbrains.youtrackdb.internal.core.storage.cache.chm.LockFreeReadCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.ChangedPageTrackerCheckpointTest;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.WOWCache;
import com.jetbrains.youtrackdb.internal.core.storage.collection.v2.PaginatedCollectionStateV2;
import com.jetbrains.youtrackdb.internal.core.storage.disk.DiskStorage;
import com.jetbrains.youtrackdb.internal.core.storage.fs.AsyncFile;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.StorageBirthTestSupport;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsManager;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.base.DurablePage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.base.StorageComponent;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.AtomicUnitEndRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.AtomicUnitStartRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.FileCreatedWALRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.FileDeletedWALRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.LogSequenceNumber;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.PageAllocatedWALRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.PageOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.UpdatePageRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.WALRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.WriteAheadLog;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.cas.CASDiskWriteAheadLog;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.common.WriteableWALRecord;
import it.unimi.dsi.fastutil.ints.IntSet;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.AsynchronousFileChannel;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import net.jpountz.xxhash.XXHashFactory;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.function.ThrowingRunnable;

/** Exercises recovery from a durable WAL with the file-creation apply phase absent. */
public class LostFileCreationWALRecoveryTest {

  private static final String INDEX = "WalTarget.name";
  private static final String NAME_ID_MAP = "name_id_map_v3.cm";
  private static final String REGISTRY_PRIMARY = "non_durable_files.cm";
  private static final String REGISTRY_SHADOW = "non_durable_files_shadow.cm";
  private static final PageFileIdentity CONTROL = new PageFileIdentity(PageFileRole.RECORD_DATA,
      12023);
  private static final PageFileIdentity CANDIDATE = new PageFileIdentity(PageFileRole.RECORD_DATA,
      12024);
  private static final int STARTUP_DIRTY_OFFSET = Long.BYTES + Integer.BYTES;
  private static final int STARTUP_OPEN_VERSION_LENGTH_OFFSET = 25;
  private Path directory;

  @Before
  public void createDirectory() throws Exception {
    directory = Files.createTempDirectory("lost-file-creation-wal-");
  }

  @After
  public void deleteDirectory() {
    if (directory != null) {
      FileUtils.deleteRecursively(directory.toFile());
    }
  }

  /** A new class and its later transaction survive absent files and page writes on both opens. */
  @Test
  public void committedClassCreationAndLaterTransactionSurviveRecovery() throws Exception {
    runRecoveryScenario(false);
  }

  /** A same-transaction NOTUNIQUE-to-UNIQUE replacement recovers its new files and later entries. */
  @Test
  public void sameNameIndexReplacementAndLaterTransactionSurviveRecovery() throws Exception {
    runRecoveryScenario(true);
  }

  /** Layout 31 replays creating units without any map variant, including same-name replacement. */
  @Test
  public void layout31MaplessCreationAndLaterTransactionSurviveRecovery() throws Exception {
    runRecoveryScenario(true, true);
  }

  /** Recovery recreates a registered file that has not received its first page write. */
  @Test(timeout = 120_000)
  public void replaysNewFileWithNoPath() throws Exception {
    assertPendingFileRecovery(-1);
  }

  /** Recovery recognizes the new file even when its path has zero bytes. */
  @Test(timeout = 120_000)
  public void replaysNewFileWithZeroBytes() throws Exception {
    assertPendingFileRecovery(0);
  }

  /** Recovery retains the first written page and reconstructs the missing second page. */
  @Test(timeout = 120_000)
  public void replaysNewFileWithOneOfTwoPagesWritten() throws Exception {
    assertPendingFileRecovery(1);
  }

  /** The fixture preserves WAL bytes across a stop before redo and a stop after page-zero redo. */
  @Test(timeout = 120_000)
  public void repeatedRecoveryCompletesCreationAndPartlyWrittenRedo() throws Exception {
    for (boolean partial : new boolean[] {false, true}) {
      var root = Files.createDirectory(directory.resolve("repeat-" + partial));
      var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 12040);
      var diskName = PageFileNames.layout28DiskName(identity);
      var source = root.resolve("source");
      var first = root.resolve("recovered");
      var second = root.resolve("second");
      byte[] expected;
      try (var manager = (YouTrackDBImpl) YourTracks.instance(root.toString())) {
        createPendingRecoverySource(manager);
        try (var session = manager.open("source", "admin", "admin")) {
          var storage = (DiskStorage) session.getStorage();
          checkpointRecoverySource(storage);
          WalTestUtils.withWalProtection(session, () -> {
            var before = storage.getWALInstance().end();
            long id = WalTestUtils.commitFixtureChange(manager, storage, op -> {
              long file = op.addFile(PageFileNames.layout28(identity), false);
              writeRecoveryPage(op, file, 0, 42);
              writeRecoveryPage(op, file, 1, 84);
              return file;
            });
            storage.getWALInstance().flush();
            copyRecoveryImage(storage, source, first);
            assertCopiedCreatingUnit(storage, source, first,
                storage.getWALInstance().next(before, 1000), PageFileNames.layout28(identity), 2);
            assertFalse(Files.exists(first.resolve(diskName)));
            storage.getWriteCache().flush(id);
          });
          expected = Files.readAllBytes(source.resolve(diskName));
        }
      }
      boolean[] captured = {false};
      try (var manager = (YouTrackDBImpl) YourTracks.instance(root.toString())) {
        observeRecoveryCache(manager, storage -> {
          var real = storage.getReadCache();
          var delegate = delegatesTo(real);
          return mock(LockFreeReadCache.class, call -> {
            if (call.getMethod().getName().equals("loadOrAddForWrite")
                && storage.getWriteCache().internalFileId(call.getArgument(0))
                    == identity.internalId()
                && (long) call.getArgument(1) == (partial ? 1 : 0)
                && StackWalker.getInstance().walk(frames -> frames.anyMatch(
                    frame -> frame.getMethodName().equals("applyAtomicUnitRecords")))
                && !captured[0]) {
              var path = first.resolve(diskName);
              assertTrue("Recovery must create the physical file before redo", Files.exists(path));
              if (partial) {
                storage.getWriteCache().flush(
                    storage.getWriteCache().externalFileId(identity.internalId()));
              }
              copyRecoveryImage(storage, first, second);
              if (partial) {
                // Preloading persists both pages. Keep the existing second page pending redo.
                var bytes = Files.readAllBytes(second.resolve(diskName));
                int secondPage = storage.getWriteCache().pageSize();
                assertEquals("Both preloaded pages must exist at the stop", expected.length,
                    bytes.length);
                assertArrayEquals("The completed first page must already match the writer",
                    Arrays.copyOf(expected, secondPage), Arrays.copyOf(bytes, secondPage));
                assertEquals("The existing second page must still await payload redo", 0,
                    ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder()).getInt(
                        secondPage + DurablePage.NEXT_FREE_POSITION + 2 * Integer.BYTES));
              } else {
                // Allocation can initialize a physical blank page before its first redo.
                var bytes = Files.readAllBytes(second.resolve(diskName));
                if (bytes.length > 0) {
                  assertEquals("Page-zero payload must not be replayed before capture", 0,
                      ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder()).getInt(
                          DurablePage.NEXT_FREE_POSITION
                              + 2 * Integer.BYTES));
                }
              }
              captured[0] = true;
            }
            return delegate.answer(call);
          });
        });
        try (var session = manager.open("recovered", "admin", "admin")) {
          assertTrue(session.getStorage().wereDataRestoredAfterOpen());
        }
      }
      assertTrue("Capture must run inside page replay", captured[0]);
      try (var manager = (YouTrackDBImpl) YourTracks.instance(root.toString());
          var session = manager.open("second", "admin", "admin")) {
        assertTrue(session.getStorage().wereDataRestoredAfterOpen());
        var bytes = Files.readAllBytes(second.resolve(diskName));
        var storage = session.getStorage();
        assertEquals("Second recovery must redo the existing second-page payload", 84,
            ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder()).getInt(
                storage.getWriteCache().pageSize()
                    + DurablePage.NEXT_FREE_POSITION + 2 * Integer.BYTES));
        assertArrayEquals("Second recovery must restore both complete pages", expected, bytes);
      }
    }
  }

  /** A real replay unlink survives another stop while an unrelated WAL-only file recovers. */
  @Test(timeout = 120_000)
  public void presentFileReplayUnlinkSurvivesSecondRecovery() throws Exception {
    var dropped = new PageFileIdentity(PageFileRole.RECORD_DATA, 12041);
    var live = new PageFileIdentity(PageFileRole.RECORD_DATA, 12042);
    var source = directory.resolve("source");
    var first = directory.resolve("recovered");
    var second = directory.resolve("second");
    var droppedName = PageFileNames.layout28DiskName(dropped);
    var liveName = PageFileNames.layout28DiskName(live);
    byte[] expected;
    try (var manager = (YouTrackDBImpl) YourTracks.instance(directory.toString())) {
      createPendingRecoverySource(manager);
      try (var session = manager.open("source", "admin", "admin")) {
        var storage = (DiskStorage) session.getStorage();
        checkpointRecoverySource(storage);
        // WAL retention is fixture-preserved. This does not test automatic retention.
        WalTestUtils.withWalProtection(session, () -> {
          long id = WalTestUtils.commitFixtureChange(manager, storage, op -> {
            long file = op.addFile(PageFileNames.layout28(dropped), false);
            writeRecoveryPage(op, file, 0, 42);
            return file;
          });
          storage.getWriteCache().flush(id);
          byte[] presentBytes = Files.readAllBytes(source.resolve(droppedName));
          WalTestUtils.commitFixtureChange(manager, storage, op -> {
            op.deleteFile(id);
            long file = op.addFile(PageFileNames.layout28(live), false);
            writeRecoveryPage(op, file, 0, 84);
            return file;
          });
          storage.getWALInstance().flush();
          copyRecoveryImage(storage, source, first);
          Files.write(first.resolve(droppedName), presentBytes);
          assertTrue("The first recovery must physically remove a present file",
              Files.isRegularFile(first.resolve(droppedName)));
          assertFalse(Files.exists(first.resolve(liveName)));
          storage.getWriteCache().flush(
              storage.getWriteCache().fileIdByName(PageFileNames.layout28(live)));
        });
        expected = Files.readAllBytes(source.resolve(liveName));
      }
    }
    boolean[] captured = {false};
    try (var manager = (YouTrackDBImpl) YourTracks.instance(directory.toString())) {
      observeRecoveryCache(manager, storage -> {
        var real = storage.getReadCache();
        var observed = mock(LockFreeReadCache.class, delegatesTo(real));
        doAnswer(call -> {
          long id = call.getArgument(0);
          boolean target = storage.getWriteCache().internalFileId(id) == dropped.internalId();
          if (target) {
            assertTrue("The real unlink must start with a present disk file",
                Files.isRegularFile(first.resolve(droppedName)));
          }
          real.deleteFileForReplay(id, call.getArgument(1));
          if (target) {
            assertFalse("The real unlink must remove the disk file",
                Files.exists(first.resolve(droppedName)));
            copyRecoveryImage(storage, first, second);
            captured[0] = true;
          }
          return null;
        }).when(observed).deleteFileForReplay(anyLong(), any());
        return observed;
      });
      try (var session = manager.open("recovered", "admin", "admin")) {
        assertTrue(session.getStorage().wereDataRestoredAfterOpen());
      }
    }
    assertTrue("Capture must follow the real replay unlink", captured[0]);
    assertFalse(Files.exists(second.resolve(droppedName)));
    // A resolver interaction for obsolete redo is itself a failure, even if open would succeed.
    try (var identities = org.mockito.Mockito.mockStatic(PageFileIdentity.class,
        org.mockito.Mockito.CALLS_REAL_METHODS)) {
      identities.when(() -> PageFileIdentity.decode(dropped.internalId())).thenAnswer(call -> {
        assertFalse("Obsolete redo must skip file resolution",
            StackWalker.getInstance().walk(frames -> frames.anyMatch(
                frame -> frame.getMethodName().equals("resolveRecoveryFile"))));
        return call.callRealMethod();
      });
      try (var manager = (YouTrackDBImpl) YourTracks.instance(directory.toString());
          var session = manager.open("second", "admin", "admin")) {
        assertTrue(session.getStorage().wereDataRestoredAfterOpen());
        assertFalse(Files.exists(second.resolve(droppedName)));
        assertArrayEquals(expected, Files.readAllBytes(second.resolve(liveName)));
      }
    }
  }

  /**
   * A file without pages gets its first two pages in a later unit that spans two WAL segments.
   * A real fuzzy checkpoint removes older WAL while both page writes are pending. The first
   * recovery recreates the file. The test copies a second crash image before page-zero redo and
   * removes the unforced file entry from the copy. The second recovery must recreate the file
   * from the same retained unit and restore both pages. The entry counts as unforced only when
   * no thread forced the storage directory between the replay creation and the end of the copy.
   */
  @Test(timeout = 120_000)
  public void productRetainedFirstWriteSurvivesCrashDuringReplay() throws Exception {
    var fixture = retainedFirstWrite();
    var path = fixture.first().resolve(fixture.diskName());
    var captured = new AtomicBoolean();
    var atCapture = new AtomicReference<List<String>>();
    try (var forces = new DirectoryForces(fixture.first(), path, directory);
        var manager = (YouTrackDBImpl) YourTracks.instance(directory.toString())) {
      observeFirstPageRedo(manager, storage -> {
        assertTrue("Replay must create the physical file before redo", Files.isRegularFile(path));
        var bytes = Files.readAllBytes(path);
        int payload = DurablePage.NEXT_FREE_POSITION + 2 * Integer.BYTES;
        // Page allocation can put a blank first page on disk before payload redo. A part of that
        // write can be visible. Read the payload only when the file holds the whole field.
        if (bytes.length >= payload + Integer.BYTES) {
          assertEquals("Page-zero payload must still await redo", 0,
              ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder()).getInt(payload));
        }
        assertFalse("Only one replay capture is expected", captured.getAndSet(true));
        copyWithLostEntry(storage, fixture);
        atCapture.set(forces.completed());
      });
      try (var probe = ChangedPageTrackerCheckpointTest.observeFilesystem(call -> {
        var result = call.callRealMethod();
        if (call.getMethod().getName().equals("forceFolder")) {
          // Startup forces the directory before replay creates the file.
          forces.keepIfTargetAbsent();
        }
        return result;
      }); var session = manager.open("recovered", "admin", "admin", fixture.config())) {
        assertTrue(session.getStorage().wereDataRestoredAfterOpen());
      }
      assertTrue("Capture must run before first-page redo", captured.get());
      // Replay wraps a failure of its callback, so these checks follow the open.
      // Windows cannot force a directory. Every other system forces it during startup.
      assertTrue("The recorder must see a directory force before replay creation",
          IOUtils.isOsWindows() || !forces.beforeCreation().isEmpty());
      // A force that returns before the copy ends would make the new entry durable.
      assertEquals("No directory force may return between replay creation and the capture",
          forces.beforeCreation(), atCapture.get());
    }
    assertSecondRecovery(fixture);
  }

  /**
   * The first recovery of the same source image runs to its end. Its final checkpoint must force
   * the recreated file and then the storage directory. Only then may it remove the WAL of the
   * writing unit, and only after that removal may it write the clean marker. A crash image copied
   * before that directory force still holds the start segment and the dirty marker. That image
   * must recover both pages after it loses the unforced file entry. The entry counts as unforced
   * only when no thread forced the storage directory between the replay creation and that copy.
   */
  @Test(timeout = 120_000)
  public void recoveryCheckpointKeepsFirstWriteWalUntilDirectoryForce() throws Exception {
    // Windows publishes through a write-through move instead of a directory force.
    assumeFalse(IOUtils.isOsWindows());
    var fixture = retainedFirstWrite();
    var changes = new TargetChanges();
    var directoryForced = new AtomicBoolean();
    var released = new AtomicBoolean();
    var clean = new AtomicBoolean();
    var owner = new DiskStorage[1];
    var target = fixture.first().resolve(fixture.diskName());
    var startPath = fixture.first().resolve(fixture.startName());
    try (var forces = new DirectoryForces(fixture.first(), target, directory);
        var manager = (YouTrackDBImpl) YourTracks.instance(directory.toString())) {
      observeFirstPageRedo(manager, storage -> {
        owner[0] = storage;
        observeTargetForce(storage, changes);
        storage.getWALInstance().setSegmentRemovalListener(() -> {
          if (Files.notExists(startPath) && !released.get()) {
            assertTrue("Writing WAL release must follow directory force", directoryForced.get());
            assertTrue("The marker must still be dirty at writing WAL release", dirty(storage));
            released.set(true);
          }
        });
        // The open sets the marker again for its first writer after recovery. This action runs
        // just before that write, so it sees the marker that the checkpoint left.
        storage.setBeforeRecoveryIndicationActionForTesting(
            () -> clean.set(released.get() && !dirty(storage)));
      });
      try (var probe = ChangedPageTrackerCheckpointTest.observeFilesystem(call -> {
        boolean force = call.getMethod().getName().equals("forceFolder");
        // The first directory force after replay creation is the capture point.
        if (force && !directoryForced.get() && fixture.first().equals(call.getArgument(0))
            && Files.exists(target)) {
          assertNotNull("Redo must precede the first directory force after replay creation",
              owner[0]);
          assertTrue("A file force must cover the latest target write before directory force",
              changes.latestChangeForced());
          assertTrue("The writing segment must survive until directory force",
              Files.isRegularFile(startPath));
          assertTrue("The replay pin must be gone at the completion checkpoint",
              cutLimits(owner[0].getWALInstance()).isEmpty());
          assertArrayEquals("Both pages must be on disk before directory force", fixture.expected(),
              Files.readAllBytes(target));
          copyWithLostEntry(owner[0], fixture);
          // A force that returns before the copy ends would make the new entry durable.
          var before = forces.beforeCreation();
          assertEquals("No directory force may return between replay creation and the capture",
              before, forces.completed());
          var result = call.callRealMethod();
          assertEquals("The recorder must see the completion directory force",
              before.size() + 1, forces.completed().size());
          directoryForced.set(true);
          return result;
        }
        var result = call.callRealMethod();
        if (force) {
          // Startup forces the directory before replay creates the file.
          forces.keepIfTargetAbsent();
        }
        return result;
      }); var session = manager.open("recovered", "admin", "admin", fixture.config())) {
        assertTrue(session.getStorage().wereDataRestoredAfterOpen());
        assertTrue("Capture must run at the completion directory force", directoryForced.get());
        assertTrue("The uninterrupted checkpoint must release the writing segment", released.get());
        assertTrue("The clean marker must follow the writing WAL release", clean.get());
      } finally {
        if (owner[0] != null) {
          owner[0].getWALInstance().setSegmentRemovalListener(null);
        }
      }
    }
    assertSecondRecovery(fixture);
  }

  private record RetainedFirstWrite(YouTrackDBConfig config, Path first, Path second,
      String diskName, String startName, Set<String> segments, byte[] expected) {
  }

  private RetainedFirstWrite retainedFirstWrite() throws Exception {
    var config = YouTrackDBConfig.builder()
        .addGlobalConfigurationParameter(GlobalConfiguration.WAL_KEEP_SINGLE_SEGMENT, false)
        .addGlobalConfigurationParameter(GlobalConfiguration.WAL_FUZZY_CHECKPOINT_INTERVAL, 3600)
        .addGlobalConfigurationParameter(GlobalConfiguration.WAL_SEGMENTS_INTERVAL, 3600)
        .addGlobalConfigurationParameter(GlobalConfiguration.STORAGE_COLLECTION_GC_PAUSE_INTERVAL,
            3600)
        // No periodic flush may write the new pages. The file then has no path at the crash.
        .addGlobalConfigurationParameter(GlobalConfiguration.DISK_WRITE_CACHE_PAGE_FLUSH_INTERVAL,
            0)
        .addGlobalConfigurationParameter(GlobalConfiguration.STORAGE_CALL_FSYNC, true)
        // A process stop keeps the double-write log, so every crash image carries it.
        .addGlobalConfigurationParameter(GlobalConfiguration.STORAGE_USE_DOUBLE_WRITE_LOG, true)
        .build();
    var name = PageFileNames.layout28(CANDIDATE);
    var diskName = PageFileNames.layout28DiskName(CANDIDATE);
    var source = directory.resolve("source");
    var first = directory.resolve("recovered");
    try (var manager = (YouTrackDBImpl) YourTracks.instance(directory.toString());
        var selection = StorageBirthTestSupport.selectBirthFormat(manager, "source",
            StorageFormat.LAYOUT_31)) {
      manager.create("source", DatabaseType.DISK, config, "admin", "admin", "admin");
      try (var session = manager.open("source", "admin", "admin", config)) {
        var storage = (DiskStorage) session.getStorage();
        assertMapFreeDiskOwner(storage, source);
        var cache = (WOWCache) storage.getWriteCache();
        cache.pauseBackgroundFlush();
        try {
          checkpointRecoverySource(storage);
          var wal = storage.getWALInstance();
          var registration = WalTestUtils.commitFixtureChange(manager, storage,
              op -> op.addFile(name, false));
          var older = source.resolve(walSegmentName(storage, wal.end().getSegment()));
          assertEquals("Registration must leave an empty logical file", 0,
              cache.getFilledUpTo(registration));
          wal.appendNewSegment();
          var start = wal.activeSegment();
          long writingUnit = WalTestUtils.commitFixtureChange(manager, storage, op -> {
            writeRecoveryPage(op, registration, 0, 42);
            op.flushPendingOperations();
            wal.appendNewSegment();
            writeRecoveryPage(op, registration, 1, 84);
            return op.getCommitTs();
          });
          var end = wal.end().getSegment();
          assertEquals("The later writing unit must span two segments", start + 1, end);
          wal.appendNewSegment();
          wal.flush();
          assertTrue("The older registration segment must exist before the cut",
              Files.isRegularFile(older));
          assertTrue("The source cut must have no WAL cut limit", cutLimits(wal).isEmpty());
          storage.makeFuzzyCheckpoint();
          assertTrue("The source cut must delete the older registration segment",
              Files.notExists(older));
          assertTrue("The first crash image must have no target path",
              Files.notExists(source.resolve(diskName)));
          var records = wal.read(wal.begin(), 1_000);
          assertTrue("Page-zero evidence must belong to the later writing unit",
              records.stream().anyMatch(r -> r instanceof PageAllocatedWALRecord page
                  && page.getOperationUnitId() == writingUnit && page.getPageIndex() == 0
                  && cache.fileIdsAreEqual(page.getFileId(), registration)));
          copyRecoveryImage(storage, source, first);
          assertCopiedCreatingUnit(storage, source, first, records, name, 2);
          // Obtain the independent byte reference through the writer's normal full checkpoint.
          storage.synch();
          var expected = Files.readAllBytes(source.resolve(diskName));
          assertEquals(2 * cache.pageSize(), expected.length);
          var startName = walSegmentName(storage, start);
          return new RetainedFirstWrite(config, first, directory.resolve("second"), diskName,
              startName, Set.of(startName, walSegmentName(storage, end)), expected);
        } finally {
          cache.resumeBackgroundFlush();
        }
      }
    }
  }

  private static void observeFirstPageRedo(YouTrackDBImpl manager, RecoveryCacheObserverHook action)
      throws Exception {
    observeRecoveryCache(manager, storage -> {
      var delegate = delegatesTo(storage.getReadCache());
      return mock(LockFreeReadCache.class, call -> {
        if (call.getMethod().getName().equals("loadOrAddForWrite")
            && storage.getWriteCache().internalFileId(call.getArgument(0)) == CANDIDATE.internalId()
            && (long) call.getArgument(1) == 0
            && StackWalker.getInstance().walk(frames -> frames.anyMatch(
                frame -> frame.getMethodName().equals("applyAtomicUnitRecords")))) {
          action.run(storage);
        }
        return delegate.answer(call);
      });
    });
  }

  @FunctionalInterface
  private interface RecoveryCacheObserverHook {
    void run(DiskStorage storage) throws Exception;
  }

  private static Map<?, ?> cutLimits(WriteAheadLog wal) throws ReflectiveOperationException {
    return (Map<?, ?>) field(CASDiskWriteAheadLog.class, "cutTillLimits").get(wal);
  }

  private static java.lang.reflect.Field field(Class<?> owner, String name)
      throws NoSuchFieldException {
    var member = owner.getDeclaredField(name);
    member.setAccessible(true);
    return member;
  }

  private static boolean dirty(DiskStorage storage) {
    try {
      return readValidStartupMetadata(storage)[STARTUP_DIRTY_OFFSET] > 0;
    } catch (IOException failure) {
      throw new AssertionError("Cannot read the checkpoint dirty marker", failure);
    }
  }

  /**
   * Lists the forces of one directory that returned in this Java process, on every thread and
   * from every caller. Java Flight Recorder (JFR) reports each force of a file channel with the
   * path of that channel. The product forces a directory only through such a channel.
   */
  private static final class DirectoryForces implements AutoCloseable {

    private final Recording recording = new Recording();
    private final Path forced;
    private final Path target;
    private final Path scratch;
    private List<String> beforeCreation = List.of();
    private int dumps;

    DirectoryForces(Path forced, Path target, Path scratch) {
      this.forced = forced;
      this.target = target;
      this.scratch = scratch;
      // Disk mode keeps every event, so each dump holds all forces since this start.
      recording.setToDisk(true);
      recording.enable("jdk.FileForce").withoutThreshold().withStackTrace();
      recording.start();
    }

    /** Returns one entry for each force of the directory that has returned, in start order. */
    synchronized List<String> completed() throws IOException {
      var dump = scratch.resolve("directory-forces-" + dumps++ + ".jfr");
      recording.dump(dump);
      try {
        return RecordingFile.readAllEvents(dump).stream()
            .filter(event -> event.getEventType().getName().equals("jdk.FileForce")
                && isForcedDirectory(event.getString("path")))
            .sorted(Comparator.comparing(RecordedEvent::getStartTime))
            .map(DirectoryForces::describe).toList();
      } finally {
        Files.delete(dump);
      }
    }

    /** Keeps the current list as the list before creation while the target path is absent. */
    synchronized void keepIfTargetAbsent() throws IOException {
      if (Files.notExists(target)) {
        var completed = completed();
        // The second path check follows the dump. Every kept force returned before creation.
        if (Files.notExists(target)) {
          beforeCreation = completed;
        }
      }
    }

    synchronized List<String> beforeCreation() {
      return beforeCreation;
    }

    private boolean isForcedDirectory(String path) {
      try {
        return path != null && Files.isDirectory(Path.of(path))
            && Files.isSameFile(Path.of(path), forced);
      } catch (IOException gone) {
        // Another test can delete its own directory between the two checks.
        return false;
      }
    }

    private static String describe(RecordedEvent event) {
      var thread = event.getThread() == null ? "unknown thread" : event.getThread().getJavaName();
      var trace = event.getStackTrace();
      // Name the nearest product frames. The names of test and lambda frames change between runs.
      var callers = trace == null ? List.<String>of() : trace.getFrames().stream()
          .map(frame -> frame.getMethod().getType().getName() + "." + frame.getMethod().getName()
              + ":" + frame.getLineNumber())
          .filter(frame -> frame.startsWith("com.jetbrains.") && !frame.contains("$$Lambda")
              && !frame.contains(LostFileCreationWALRecoveryTest.class.getName()))
          .map(frame -> frame.substring(frame.lastIndexOf('.', frame.lastIndexOf('.') - 1) + 1))
          .limit(6).toList();
      return thread + " in " + String.join(" < ", callers);
    }

    @Override
    public void close() {
      recording.close();
    }
  }

  /** Counts the content changes of the target file and the changes that a force covers. */
  private static final class TargetChanges {

    private final AtomicInteger made = new AtomicInteger();
    private final AtomicInteger forced = new AtomicInteger();

    /** True when a successful force started after the latest write or truncation. */
    boolean latestChangeForced() {
      int changes = made.get();
      return changes > 0 && forced.get() == changes;
    }
  }

  @SuppressWarnings("unchecked")
  private static void observeTargetForce(DiskStorage storage, TargetChanges changes)
      throws Exception {
    var cache = storage.getWriteCache();
    var inventory = (ClosableLinkedContainer<Long, AsyncFile>) field(WOWCache.class, "files")
        .get(cache);
    var file = inventory.get(cache.externalFileId(CANDIDATE.internalId()));
    assertNotNull("Replay must create the target before installing the force observer", file);
    var member = field(AsyncFile.class, "fileChannel");
    var channel = (AsynchronousFileChannel) member.get(file);
    var delegate = delegatesTo(channel);
    member.set(file, mock(AsynchronousFileChannel.class, call -> {
      var name = call.getMethod().getName();
      if (name.equals("write") || name.equals("truncate")) {
        // Count the change before it reaches the channel. A running force can miss it.
        changes.made.incrementAndGet();
      }
      int covered = changes.made.get();
      var result = delegate.answer(call);
      if (name.equals("force")) {
        // Only a force that returns without a failure covers the changes before its start.
        changes.forced.set(covered);
      }
      return result;
    }));
  }

  private static void copyWithLostEntry(DiskStorage storage, RetainedFirstWrite fixture)
      throws IOException {
    copyRecoveryImage(storage, fixture.first(), fixture.second());
    // Model loss of just the unforced directory entry. Leave the copied WAL untouched.
    Files.delete(fixture.second().resolve(fixture.diskName()));
    for (var segment : fixture.segments()) {
      assertEquals("The second image must keep every byte of " + segment, -1,
          Files.mismatch(fixture.first().resolve(segment), fixture.second().resolve(segment)));
    }
  }

  private void assertSecondRecovery(RetainedFirstWrite fixture) throws Exception {
    var target = fixture.second().resolve(fixture.diskName());
    assertTrue("The second image must lack the target entry", Files.notExists(target));
    var redone = new AtomicBoolean();
    try (var manager = (YouTrackDBImpl) YourTracks.instance(directory.toString())) {
      observeFirstPageRedo(manager, storage -> redone.set(true));
      try (var session = manager.open("second", "admin", "admin", fixture.config())) {
        assertTrue("The second image must enter WAL recovery",
            session.getStorage().wereDataRestoredAfterOpen());
        assertTrue("Second replay must recreate the lost entry", Files.isRegularFile(target));
        assertArrayEquals("Second replay must restore both complete pages", fixture.expected(),
            Files.readAllBytes(target));
      }
    }
    assertTrue("The second recovery must redo page zero from the retained WAL", redone.get());
  }

  @FunctionalInterface
  private interface RecoveryCacheObserver {
    ReadCache observe(DiskStorage storage) throws IOException;
  }

  private static void observeRecoveryCache(YouTrackDBImpl manager,
      RecoveryCacheObserver observer) throws Exception {
    var field = manager.internal.getClass().getDeclaredField("disk");
    field.setAccessible(true);
    var engine = spy((Engine) field.get(manager.internal));
    doAnswer(call -> {
      var storage = (DiskStorage) call.callRealMethod();
      var cacheField = AbstractStorage.class.getDeclaredField("readCache");
      cacheField.setAccessible(true);
      cacheField.set(storage, observer.observe(storage));
      return storage;
    }).when(engine).createStorage(anyString(), anyLong(), anyLong(), anyInt(), any());
    field.set(manager.internal, engine);
  }

  /** A fuzzy checkpoint cuts older WAL, but dirty open can still recreate the unwritten file. */
  @Test(timeout = 120_000)
  public void layout31RecoversUnwrittenPageZeroAfterFuzzyCheckpointCutsOlderWal() throws Exception {
    var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 12025);
    var name = PageFileNames.layout28(identity);
    var diskName = PageFileNames.layout28DiskName(identity);
    var source = directory.resolve("source");
    var image = directory.resolve("recovered");
    var imageFile = image.resolve(diskName);
    int committedValue = 0x12345678;
    var config = YouTrackDBConfig.builder()
        .addGlobalConfigurationParameter(GlobalConfiguration.WAL_KEEP_SINGLE_SEGMENT, false)
        .addGlobalConfigurationParameter(GlobalConfiguration.WAL_FUZZY_CHECKPOINT_INTERVAL, 3600)
        .addGlobalConfigurationParameter(GlobalConfiguration.WAL_SEGMENTS_INTERVAL, 3600)
        .addGlobalConfigurationParameter(GlobalConfiguration.STORAGE_COLLECTION_GC_PAUSE_INTERVAL,
            3600)
        .addGlobalConfigurationParameter(GlobalConfiguration.DISK_WRITE_CACHE_PAGE_FLUSH_INTERVAL,
            0)
        .addGlobalConfigurationParameter(GlobalConfiguration.STORAGE_CALL_FSYNC, true)
        .build();
    try (var manager = (YouTrackDBImpl) YourTracks.instance(directory.toString())) {
      try (var selection = StorageBirthTestSupport.selectBirthFormat(
          manager, "source", StorageFormat.LAYOUT_31)) {
        manager.create("source", DatabaseType.DISK, config, "admin", "admin", "admin");
      }
      try (var session = manager.open("source", "admin", "admin", config)) {
        var storage = (DiskStorage) session.getStorage();
        assertMapFreeDiskOwner(storage, source);
        assertPeriodicFlushDisabled(storage);
        var cache = (WOWCache) storage.getWriteCache();
        assertTrue("The fixture must enable storage forces", cache.callsFsync());
        assertTrue("The fixture must use the default double-write log",
            storage.getContextConfiguration().getValueAsBoolean(
                GlobalConfiguration.STORAGE_USE_DOUBLE_WRITE_LOG));
        checkpointRecoverySource(storage);
        var wal = storage.getWALInstance();
        var olderSegment = source.resolve(walSegmentName(storage, wal.begin().getSegment()));
        // Drain background writes without installing a WAL cut limit. The fuzzy checkpoint
        // can force existing files, but it does not submit a write for this new page.
        try {
          cache.pauseBackgroundFlush();
          wal.appendNewSegment();
          var creatingSegment = wal.activeSegment();
          var before = wal.end();
          long id = WalTestUtils.commitFixtureChange(manager, storage, op -> {
            long fileId = op.addFile(name, false);
            writeRecoveryPage(op, fileId, 0, committedValue);
            return fileId;
          });
          assertTrue("The creating unit must register the file", cache.exists(id));
          assertEquals("The creating unit must fit in one segment",
              creatingSegment, wal.end().getSegment());
          // Make the creating segment inactive, so it is not kept merely because it is current.
          wal.appendNewSegment();
          wal.flush();
          var creatingRecords = wal.next(before, 1_000);

          assertTrue("The older segment must physically exist before the checkpoint",
              Files.isRegularFile(olderSegment));
          storage.makeFuzzyCheckpoint();
          assertTrue("The fuzzy checkpoint must physically delete the older segment",
              Files.notExists(olderSegment, LinkOption.NOFOLLOW_LINKS));
          assertTrue("The new page must not have been written before the copy",
              Files.notExists(source.resolve(diskName), LinkOption.NOFOLLOW_LINKS));
          copyRecoveryImage(storage, source, image);
          assertCopiedCreatingUnit(storage, source, image, creatingRecords, name, 1);
        } finally {
          cache.resumeBackgroundFlush();
        }
      }
    }

    assertTrue("The image must lack the new file before open",
        Files.notExists(imageFile, LinkOption.NOFOLLOW_LINKS));
    try (var manager = (YouTrackDBImpl) YourTracks.instance(directory.toString());
        var session = manager.open("recovered", "admin", "admin", config)) {
      var storage = (DiskStorage) session.getStorage();
      assertMapFreeDiskOwner(storage, image);
      assertTrue("Opening the dirty image must enter WAL recovery",
          storage.wereDataRestoredAfterOpen());
      assertTrue("Recovery must recreate the missing physical file",
          Files.isRegularFile(imageFile));
      assertTrue("Recovery must register the recreated file", storage.getWriteCache().exists(name));
      int recoveredValue = WalTestUtils.commitFixtureChange(manager, storage, op -> {
        try (var page = op.loadPageForRead(op.loadFile(name), 0)) {
          assertNotNull("Recovery must recreate page 0", page);
          return new PaginatedCollectionStateV2(page).getFileSize();
        }
      });
      assertEquals("Page 0 must contain the committed value from WAL replay",
          committedValue, recoveredValue);
    }
  }

  private void assertPendingFileRecovery(int writtenPages) throws Exception {
    var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 12020);
    var name = PageFileNames.layout28(identity);
    var diskName = PageFileNames.layout28DiskName(identity);
    var source = directory.resolve("source");
    var image = directory.resolve("recovered");
    var sourceFile = source.resolve(diskName);
    var imageFile = image.resolve(diskName);
    byte[] committedBytes;
    try (var manager = (YouTrackDBImpl) YourTracks.instance(directory.toString())) {
      createPendingRecoverySource(manager);
      try (var session = manager.open("source", "admin", "admin")) {
        var storage = (DiskStorage) session.getStorage();
        var cache = storage.getWriteCache();
        var wal = storage.getWALInstance();
        checkpointRecoverySource(storage);
        WalTestUtils.withWalProtection(session, () -> {
          assertMapFreeDiskOwner(storage, source);
          assertPeriodicFlushDisabled(storage);
          var before = wal.end();
          long id = WalTestUtils.commitFixtureChange(manager, storage, op -> {
            long newId = op.addFile(name, false);
            writeRecoveryPage(op, newId, 0, 42);
            writeRecoveryPage(op, newId, 1, 84);
            return newId;
          });
          // A pending file is registered in the cache but has no path on disk.
          assertTrue("The new file must be registered", cache.exists(id));
          assertTrue("The new file must be pending before any explicit flush",
              Files.notExists(sourceFile, LinkOption.NOFOLLOW_LINKS));
          wal.flush();
          var records = wal.next(before, 1_000);

          if (writtenPages >= 0) {
            cache.flush(id);
          }
          copyRecoveryImage(storage, source, image);
          assertCopiedCreatingUnit(storage, source, image, records, name, 2);

          if (writtenPages < 0) {
            assertTrue("The image must have no page-file path",
                Files.notExists(imageFile, LinkOption.NOFOLLOW_LINKS));
            cache.flush(id);
          } else {
            // Keep any complete leading pages that could reach disk before a stop.
            long extent = (long) writtenPages * cache.pageSize();
            try (var channel = FileChannel.open(imageFile, StandardOpenOption.WRITE)) {
              channel.truncate(extent);
            }
            assertEquals("The image must have the requested written extent",
                extent, Files.size(imageFile));
          }
        });
        committedBytes = Files.readAllBytes(sourceFile);
        assertEquals("The flushed source must contain both committed pages",
            2L * cache.pageSize(), committedBytes.length);
      }
    }
    try (var manager = (YouTrackDBImpl) YourTracks.instance(directory.toString());
        var session = manager.open("recovered", "admin", "admin")) {
      assertMapFreeDiskOwner((DiskStorage) session.getStorage(), image);
      assertTrue("The image must go through WAL recovery",
          session.getStorage().wereDataRestoredAfterOpen());
      assertArrayEquals("Recovered file bytes", committedBytes, Files.readAllBytes(imageFile));
    }
  }

  /** Dirty open clears the saved registration of a non-durable file with no disk path. */
  @Test(timeout = 120_000)
  public void discardsPendingNonDurableFileOnReopen() throws Exception {
    var transientFile = new PageFileIdentity(PageFileRole.RECORD_DATA, 12021);
    var durableFile = new PageFileIdentity(PageFileRole.RECORD_DATA, 12022);
    var transientName = PageFileNames.layout28(transientFile);
    var durableName = PageFileNames.layout28(durableFile);
    var transientDiskName = PageFileNames.layout28DiskName(transientFile);
    var source = directory.resolve("source");
    var image = directory.resolve("recovered");
    var transientPath = image.resolve(transientDiskName);
    var durablePath = image.resolve(PageFileNames.layout28DiskName(durableFile));
    var primary = image.resolve("non_durable_files.cm");
    var shadow = image.resolve("non_durable_files_shadow.cm");
    try (var manager = (YouTrackDBImpl) YourTracks.instance(directory.toString())) {
      createPendingRecoverySource(manager);
      try (var session = manager.open("source", "admin", "admin")) {
        var storage = (DiskStorage) session.getStorage();
        var cache = storage.getWriteCache();
        var wal = storage.getWALInstance();
        checkpointRecoverySource(storage);
        WalTestUtils.withWalProtection(session, () -> {
          assertMapFreeDiskOwner(storage, source);
          assertPeriodicFlushDisabled(storage);
          var before = wal.end();
          long id = WalTestUtils.commitFixtureChange(manager, storage, op -> {
            long transientId = op.addFile(transientName, true);
            writeRecoveryPage(op, transientId, 0, 42);
            // A durable file in the same commit gives recovery a logged change to replay.
            long durableId = op.addFile(durableName, false);
            writeRecoveryPage(op, durableId, 0, 84);
            return transientId;
          });
          assertTrue("The non-durable file must be registered", cache.exists(id));
          assertTrue("The registration must be non-durable", cache.isNonDurable(id));
          assertTrue("The non-durable file must be pending on the source",
              Files.notExists(source.resolve(transientDiskName), LinkOption.NOFOLLOW_LINKS));
          wal.flush();
          var records = wal.next(before, 1_000);
          assertFalse("A non-durable file must not have a WAL create record",
              records.stream().anyMatch(record -> record instanceof FileCreatedWALRecord created
                  && transientName.equals(created.getFileName())));

          copyRecoveryImage(storage, source, image);
          assertCopiedCreatingUnit(storage, source, image, records, durableName, 1);
          assertTrue("The image must have no non-durable page-file path",
              Files.notExists(transientPath, LinkOption.NOFOLLOW_LINKS));
          assertTrue("The image must have no durable page-file path",
              Files.notExists(durablePath, LinkOption.NOFOLLOW_LINKS));
          assertTrue("The primary registry must retain the pending ID",
              registryContains(primary, transientFile));
          assertTrue("The shadow registry must retain the pending ID",
              registryContains(shadow, transientFile));
        });
      }
    }
    try (var manager = (YouTrackDBImpl) YourTracks.instance(directory.toString());
        var session = manager.open("recovered", "admin", "admin")) {
      var storage = (DiskStorage) session.getStorage();
      var cache = storage.getWriteCache();
      assertMapFreeDiskOwner(storage, image);
      assertTrue("The image must go through WAL recovery", storage.wereDataRestoredAfterOpen());
      assertTrue("The durable file from the same unit must be recovered",
          cache.exists(durableName));
      assertEquals("Recovery must write the durable page from the same unit",
          cache.pageSize(), Files.size(durablePath));
      assertFalse("Recovery must not publish the discarded file", cache.exists(transientName));
      assertTrue("Recovery must not materialize the discarded file",
          Files.notExists(transientPath, LinkOption.NOFOLLOW_LINKS));
      assertFalse("Recovery must clear the pending ID from the primary registry",
          registryContains(primary, transientFile));
      assertFalse("Recovery must clear the pending ID from the shadow registry",
          registryContains(shadow, transientFile));
      int durableValue = WalTestUtils.commitFixtureChange(manager, storage, op -> {
        try (var page = op.loadPageForRead(op.loadFile(durableName), 0)) {
          return new PaginatedCollectionStateV2(page).getFileSize();
        }
      });
      assertEquals("Recovery must replay the durable page value from the same unit", 84,
          durableValue);
    }
  }

  /** Flushed redo needs committed cancellation evidence before mapless recovery can skip it. */
  @Test
  public void cancelledFlushedPagesStayAbsentOnRecovery() throws Exception {
    assertCancelledRecovery(0, false);
  }

  /** Commit drains pending redo before deletion, so recovery never creates the cancelled file. */
  @Test
  public void cancelledPendingPagesStayAbsentOnRecovery() throws Exception {
    assertCancelledRecovery(1, false);
  }

  /** Both flushed and pending redo remain skipped after a crash during deletion replay. */
  @Test
  public void cancelledMixedPagesStayAbsentAfterSecondCrash() throws Exception {
    assertCancelledRecovery(2, true);
  }

  private void assertCancelledRecovery(int mode, boolean secondCrash) throws Exception {
    var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 12030);
    String name = PageFileNames.layout28(identity);
    var source = directory.resolve("source");
    var image = directory.resolve("recovered");
    var second = directory.resolve("second");
    try (var manager = (YouTrackDBImpl) YourTracks.instance(directory.toString())) {
      createPendingRecoverySource(manager);
      try (var session = manager.open("source", "admin", "admin")) {
        var storage = (DiskStorage) session.getStorage();
        checkpointRecoverySource(storage);
        WalTestUtils.withWalProtection(session, () -> {
          var wal = storage.getWALInstance();
          var before = wal.end();
          long id = WalTestUtils.commitFixtureChange(manager, storage, op -> {
            long fileId = op.addFile(name, false);
            writeRecoveryPage(op, fileId, 0, 42);
            if (mode != 1) {
              op.flushPendingOperations();
            }
            if (mode == 2) {
              writeRecoveryPage(op, fileId, 1, 84);
            }
            op.deleteFile(fileId);
            return fileId;
          });
          wal.flush();
          var records = wal.next(before, 1000);
          int pages = mode == 2 ? 2 : 1;
          assertEquals("Exact cancellation unit size", pages + 3, records.size());
          assertTrue(records.getFirst() instanceof AtomicUnitStartRecord);
          for (int i = 1; i <= pages; i++) {
            assertTrue(records.get(i) instanceof PageOperation);
            assertEquals(id, ((PageOperation) records.get(i)).getFileId());
          }
          assertTrue(records.get(pages + 1) instanceof FileDeletedWALRecord);
          assertEquals(id, ((FileDeletedWALRecord) records.get(pages + 1)).getFileId());
          assertTrue(records.getLast() instanceof AtomicUnitEndRecord);
          assertFalse(storage.getWriteCache().exists(id));
          assertFalse(Files.exists(source.resolve(PageFileNames.layout28DiskName(identity))));
          copyRecoveryImage(storage, source, image);
        });
      }
    }
    boolean[] captured = {false};
    try (var manager = (YouTrackDBImpl) YourTracks.instance(directory.toString())) {
      if (secondCrash) {
        captureCrashAfterDeletion(manager, image, second, identity, captured);
      }
      try (var session = manager.open("recovered", "admin", "admin")) {
        assertTrue(session.getStorage().wereDataRestoredAfterOpen());
        assertFalse(((DiskStorage) session.getStorage()).getWriteCache().exists(name));
        assertFalse(Files.exists(image.resolve(PageFileNames.layout28DiskName(identity))));
      }
    }
    if (secondCrash) {
      assertTrue("The second image must come from inside replay, not a clean close", captured[0]);
      try (var manager = (YouTrackDBImpl) YourTracks.instance(directory.toString());
          var session = manager.open("second", "admin", "admin")) {
        assertTrue(session.getStorage().wereDataRestoredAfterOpen());
        assertFalse(((DiskStorage) session.getStorage()).getWriteCache().exists(name));
        assertFalse(Files.exists(second.resolve(PageFileNames.layout28DiskName(identity))));
      }
    }
  }

  private static void captureCrashAfterDeletion(YouTrackDBImpl manager, Path source, Path image,
      PageFileIdentity identity, boolean[] captured) throws Exception {
    // Replace this manager's factory only. Copy the live recovery bytes at the deletion boundary.
    // The first recovery may finish normally after capture. Its later writes cannot reach the copy.
    var engineField = manager.internal.getClass().getDeclaredField("disk");
    engineField.setAccessible(true);
    var engine = spy((Engine) engineField.get(manager.internal));
    doAnswer(call -> {
      var storage = (DiskStorage) call.callRealMethod();
      var real = storage.getReadCache();
      var observed = mock(LockFreeReadCache.class, delegatesTo(real));
      doAnswer(deletion -> {
        real.deleteFileForReplay(deletion.getArgument(0), deletion.getArgument(1));
        long id = deletion.getArgument(0);
        if (storage.getWriteCache().internalFileId(id) == identity.internalId()) {
          assertFalse(Files.exists(source.resolve(PageFileNames.layout28DiskName(identity))));
          copyRecoveryImage(storage, source, image);
          captured[0] = true;
        }
        return null;
      }).when(observed).deleteFileForReplay(anyLong(), any());
      var field = AbstractStorage.class.getDeclaredField("readCache");
      field.setAccessible(true);
      field.set(storage, observed);
      return storage;
    }).when(engine).createStorage(anyString(), anyLong(), anyLong(), anyInt(), any());
    engineField.set(manager.internal, engine);
  }

  /** Rollback with pending or flushed redo leaves no file and no committed cancellation unit. */
  @Test
  public void cancelledRollbackAndIncompleteUnitsStayAbsent() throws Exception {
    for (boolean flush : new boolean[] {false, true}) {
      var root = Files.createDirectory(directory.resolve("rollback-" + flush));
      var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 12031);
      String name = PageFileNames.layout28(identity);
      var image = root.resolve("recovered");
      try (var manager = (YouTrackDBImpl) YourTracks.instance(root.toString())) {
        createPendingRecoverySource(manager);
        try (var session = manager.open("source", "admin", "admin")) {
          var storage = (DiskStorage) session.getStorage();
          checkpointRecoverySource(storage);
          WalTestUtils.withWalProtection(session, () -> {
            var wal = storage.getWALInstance();
            var before = wal.end();
            WalTestUtils.commitFixtureChange(manager, storage, op -> {
              long id = op.addFile(name, false);
              writeRecoveryPage(op, id, 0, 42);
              if (flush) {
                op.flushPendingOperations();
              }
              op.deleteFile(id);
              // Capture before the manager can end the operation. This is an incomplete unit.
              wal.flush();
              copyRecoveryImage(storage, root.resolve("source"), image);
              op.rollbackInProgress();
              return null;
            });
            assertFalse(storage.getWriteCache().exists(name));
            var records = wal.next(before, 1000);
            assertEquals(flush ? 2 : 0, records.size());
            assertFalse(records.stream().anyMatch(AtomicUnitEndRecord.class::isInstance));
          });
        }
      }
      try (var manager = (YouTrackDBImpl) YourTracks.instance(root.toString());
          var session = manager.open("recovered", "admin", "admin")) {
        assertTrue(session.getStorage().wereDataRestoredAfterOpen());
        assertFalse(((DiskStorage) session.getStorage()).getWriteCache().exists(name));
        assertFalse(Files.exists(image.resolve(PageFileNames.layout28DiskName(identity))));
      }
    }
  }

  /** Cancellation does not refuse either form of committed-file re-add on real layout 31 storage. */
  @Test
  public void cancelledNewFileAllowsCommittedDeleteAndReadd() throws Exception {
    try (var manager = (YouTrackDBImpl) YourTracks.instance(directory.toString())) {
      createPendingRecoverySource(manager);
      try (var session = manager.open("source", "admin", "admin")) {
        var storage = (DiskStorage) session.getStorage();
        assertTrue(storage.getWriteCache().usesLogicalPageFiles());
        WalTestUtils.withWalProtection(session, () -> {
          for (boolean supplied : new boolean[] {false, true}) {
            var committedIdentity = new PageFileIdentity(PageFileRole.RECORD_DATA,
                supplied ? 12051 : 12050);
            String committedName = PageFileNames.layout28(committedIdentity);
            long committedId = WalTestUtils.commitFixtureChange(manager, storage, op -> {
              long id = op.addFile(committedName, false);
              writeRecoveryPage(op, id, 0, 42);
              return id;
            });
            var cancelledIdentity = new PageFileIdentity(PageFileRole.RECORD_DATA,
                supplied ? 12053 : 12052);
            String cancelledName = PageFileNames.layout28(cancelledIdentity);
            var wal = storage.getWALInstance();
            var before = wal.end();
            var lockField = AbstractStorage.class.getDeclaredField("stateLock");
            lockField.setAccessible(true);
            var lock =
                (com.jetbrains.youtrackdb.internal.common.concur.lock.ScalableRWLock) lockField
                    .get(storage);
            long cancelledId;
            lock.exclusiveLock();
            try {
              cancelledId = storage.getAtomicOperationsManager()
                  .calculateInsideAtomicOperation(op -> {
                    long id = op.addFile(cancelledName, false);
                    writeRecoveryPage(op, id, 0, 84);
                    op.deleteFile(id);
                    op.deleteFile(committedId);
                    long reused = supplied ? op.addFile(committedName, committedId, false, false)
                        : op.addFile(committedName, false);
                    assertEquals(committedId, reused);
                    assertFalse("Committed re-add must not mark rollback",
                        op.isRollbackInProgress());
                    return id;
                  });
            } finally {
              lock.exclusiveUnlock();
            }
            wal.flush();
            var records = wal.next(before, 1000);
            assertEquals("Only cancellation contributes page and deletion records", 4,
                records.size());
            assertTrue(records.getFirst() instanceof AtomicUnitStartRecord);
            assertTrue(records.get(1) instanceof PageOperation);
            assertEquals(cancelledId, ((PageOperation) records.get(1)).getFileId());
            assertTrue(records.get(2) instanceof FileDeletedWALRecord);
            assertEquals(cancelledId, ((FileDeletedWALRecord) records.get(2)).getFileId());
            assertTrue(records.getLast() instanceof AtomicUnitEndRecord);
            assertFalse(((AtomicUnitEndRecord) records.getLast()).isRollback());
            assertEquals(committedId, storage.getWriteCache().fileIdByName(committedName));
            assertEquals(1, storage.getWriteCache().getFilledUpTo(committedId));
            assertTrue(storage.getWriteCache().exists(committedName));
            WalTestUtils.commitFixtureChange(manager, storage, op -> {
              var page = op.loadPageForRead(committedId, 0);
              try {
                assertEquals("Committed data survives the re-add", 42,
                    new PaginatedCollectionStateV2(page).getFileSize());
              } finally {
                op.releasePageFromRead(page);
              }
              return null;
            });
            assertFalse(storage.getWriteCache().exists(cancelledName));
          }
        });
      }
    }
  }

  /** A real deletion is durable in the crash image, but its missing unit end prevents replay. */
  @Test
  public void cancelledDeletionWithoutUnitEndIsIgnoredOnRecovery() throws Exception {
    var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 12054);
    String name = PageFileNames.layout28(identity);
    var image = directory.resolve("recovered");
    boolean[] captured = {false};
    try (var manager = (YouTrackDBImpl) YourTracks.instance(directory.toString())) {
      createPendingRecoverySource(manager);
      try (var session = manager.open("source", "admin", "admin")) {
        var storage = (DiskStorage) session.getStorage();
        checkpointRecoverySource(storage);
        WalTestUtils.withWalProtection(session, () -> {
          var wal = storage.getWALInstance();
          var before = wal.end();
          var observed = mock(WriteAheadLog.class, delegatesTo(wal));
          doAnswer(call -> {
            WriteableWALRecord record = call.getArgument(0);
            var lsn = wal.log(record);
            if (record instanceof FileDeletedWALRecord deletion
                && storage.getWriteCache().internalFileId(deletion.getFileId())
                    == identity.internalId()) {
              wal.flush();
              var records = wal.next(before, 1000);
              assertEquals("Capture after start, page and deletion, before unit end", 3,
                  records.size());
              assertTrue(records.getFirst() instanceof AtomicUnitStartRecord);
              assertTrue(records.get(1) instanceof PageOperation);
              assertEquals(deletion.getFileId(), ((PageOperation) records.get(1)).getFileId());
              assertTrue(records.getLast() instanceof FileDeletedWALRecord);
              assertEquals(lsn, records.getLast().getLsn());
              assertTrue(wal.getFlushedLsn().compareTo(lsn) >= 0);
              copyRecoveryImage(storage, directory.resolve("source"), image);
              captured[0] = true;
            }
            return lsn;
          }).when(observed).log(any(WriteableWALRecord.class));
          var operations = storage.getAtomicOperationsManager();
          var field = AtomicOperationsManager.class.getDeclaredField("writeAheadLog");
          field.setAccessible(true);
          field.set(operations, observed);
          try {
            WalTestUtils.commitFixtureChange(manager, storage, op -> {
              long id = op.addFile(name, false);
              writeRecoveryPage(op, id, 0, 42);
              op.deleteFile(id);
              return null;
            });
          } finally {
            field.set(operations, wal);
          }
          assertTrue("The image must be captured inside deletion logging", captured[0]);
          // The source may finish. Its end record must not reach the already copied image.
          wal.flush();
          var completed = wal.next(before, 1000);
          assertEquals(4, completed.size());
          assertTrue(completed.getLast() instanceof AtomicUnitEndRecord);
        });
      }
    }
    try (var manager = (YouTrackDBImpl) YourTracks.instance(directory.toString());
        var session = manager.open("recovered", "admin", "admin")) {
      assertTrue("Opening the dirty image must run recovery",
          session.getStorage().wereDataRestoredAfterOpen());
      assertFalse(((DiskStorage) session.getStorage()).getWriteCache().exists(name));
      assertFalse(Files.exists(image.resolve(PageFileNames.layout28DiskName(identity))));
    }
  }

  /** Caught refusals through name, component creation and auxiliary rebuild still roll back. */
  @Test
  public void cancelledFlushedFileCannotBeRecreatedThroughAnyEntryPoint() throws Exception {
    try (var manager = (YouTrackDBImpl) YourTracks.instance(directory.toString())) {
      createPendingRecoverySource(manager);
      try (var session = manager.open("source", "admin", "admin")) {
        var storage = (DiskStorage) session.getStorage();
        var lockField = AbstractStorage.class.getDeclaredField("stateLock");
        lockField.setAccessible(true);
        var lock = (com.jetbrains.youtrackdb.internal.common.concur.lock.ScalableRWLock) lockField
            .get(storage);
        for (int form = 0; form < 3; form++) {
          var identity = new PageFileIdentity(PageFileRole.FREE_SPACE_MAP, 12040 + form);
          var name = PageFileNames.layout28(identity);
          var component = new CancellationComponent(storage);
          int entryPoint = form;
          var before = storage.getWALInstance().end();
          WalTestUtils.commitFixtureChange(manager, storage, op -> {
            lock.exclusiveLock();
            try {
              long id = op.addFile(name, false);
              writeRecoveryPage(op, id, 0, 42);
              op.flushPendingOperations();
              op.deleteFile(id);
              assertThrows(StorageException.class, () -> {
                if (entryPoint == 0) {
                  op.addFile(name, false);
                } else {
                  component.create(op, identity, entryPoint == 2);
                }
              });
              assertTrue(op.isRollbackInProgress());
              return null;
            } finally {
              lock.exclusiveUnlock();
            }
          });
          assertFalse(storage.getWriteCache().exists(name));
          assertFalse(Files.exists(directory.resolve("source")
              .resolve(PageFileNames.layout28DiskName(identity))));
          storage.getWALInstance().flush();
          var records = storage.getWALInstance().next(before, 1000);
          assertEquals(2, records.size());
          assertTrue(records.getFirst() instanceof AtomicUnitStartRecord);
          assertTrue(records.getLast() instanceof PageOperation);
        }
      }
    }
  }

  private static final class CancellationComponent extends StorageComponent {
    private CancellationComponent(DiskStorage storage) {
      super(storage, "cancel", ".fsm", "cancel", true);
    }

    private long create(AtomicOperation op, PageFileIdentity identity, boolean rebuild)
        throws IOException {
      return rebuild ? reconstructAuxiliary(op, identity) : addFile(op, "unused", identity);
    }
  }

  /** Cold open recovers the shadow ID, and an interrupted save leaves it recoverable. */
  @Test(timeout = 120_000)
  public void layout31StoppedFirstRegistryWritePreservesShadowOnColdOpen() throws Exception {
    var source = directory.resolve("source");
    var stopped = directory.resolve("stopped");
    var primary = source.resolve(REGISTRY_PRIMARY);
    var shadow = source.resolve(REGISTRY_SHADOW);
    try (var manager = (YouTrackDBImpl) YourTracks.instance(directory.toString())) {
      createPendingRecoverySource(manager);
      try (var session = manager.open("source", "admin", "admin")) {
        var storage = (DiskStorage) session.getStorage();
        assertMapFreeDiskOwner(storage, source);
        assertEquals(externalId(storage.getWriteCache(), CONTROL),
            addRegistryFile(storage.getWriteCache(), CONTROL, true));
      }
    }
    assertEquals(Set.of(CONTROL.internalId()), registryIds(shadow));
    byte[] survivor = Files.readAllBytes(shadow);
    Files.write(primary, new byte[] {1});

    try (var manager = (YouTrackDBImpl) YourTracks.instance(directory.toString());
        var session = manager.open("source", "admin", "admin")) {
      var storage = (DiskStorage) session.getStorage();
      assertMapFreeDiskOwner(storage, source);
      var cache = storage.getWriteCache();
      assertFalse(storage.wereDataRestoredAfterOpen());
      assertTrue("The invalid primary must not hide the shadow ID",
          cache.isNonDurable(externalId(cache, CONTROL)));
      checkpointRecoverySource(storage);
      // Startup rebuilds page-free auxiliary files and repairs the primary before returning.
      assertArrayEquals(survivor, Files.readAllBytes(primary));
      assertArrayEquals(survivor, Files.readAllBytes(shadow));
      WalTestUtils.withWalProtection(session, () -> {
        stopRegistryWrite(source, List.of(shadow), () -> addRegistryFile(cache, CANDIDATE, true));
        assertEquals(0, Files.size(shadow));
        assertArrayEquals(survivor, Files.readAllBytes(primary));
        assertUnpublished(cache, source);
        var startup = readValidStartupMetadata(storage);
        assertEquals("Use clean metadata to observe selection without discarding the ID", 0,
            startup[STARTUP_DIRTY_OFFSET]);
        copyStorageWithStartupMetadata(source, stopped, startup);
      });
    }
    assertEquals(0, Files.size(stopped.resolve(REGISTRY_SHADOW)));
    assertArrayEquals(survivor, Files.readAllBytes(stopped.resolve(REGISTRY_PRIMARY)));
    try (var manager = (YouTrackDBImpl) YourTracks.instance(directory.toString());
        var session = manager.open("stopped", "admin", "admin")) {
      var storage = (DiskStorage) session.getStorage();
      assertMapFreeDiskOwner(storage, stopped);
      assertFalse(storage.wereDataRestoredAfterOpen());
      var cache = storage.getWriteCache();
      assertTrue("The stopped-state owner must select the surviving primary",
          cache.isNonDurable(externalId(cache, CONTROL)));
      assertUnpublished(cache, stopped);
    }
  }

  @Test(timeout = 120_000)
  public void layout31DurableAddRepairsRegistryBeforeDirtyReplay() throws Exception {
    assertRegistryRepairBeforeAdmission(false);
  }

  @Test(timeout = 120_000)
  public void layout31FirstRestoreAdmissionRepairsRegistryBeforeDirtyReplay() throws Exception {
    assertRegistryRepairBeforeAdmission(true);
  }

  private void assertRegistryRepairBeforeAdmission(boolean restore) throws Exception {
    var source = directory.resolve("source");
    var image = directory.resolve("recovered");
    var primary = source.resolve(REGISTRY_PRIMARY);
    var shadow = source.resolve(REGISTRY_SHADOW);
    var durableName = PageFileNames.layout28(CANDIDATE);
    var durableDiskName = PageFileNames.layout28DiskName(CANDIDATE);
    var controlDiskName = PageFileNames.layout28DiskName(CONTROL);
    var sourceFile = source.resolve(durableDiskName);
    var imageFile = image.resolve(durableDiskName);
    int committedValue = 0x12345678;
    byte[] committedBytes;
    try (var manager = (YouTrackDBImpl) YourTracks.instance(directory.toString())) {
      createPendingRecoverySource(manager);
      try (var session = manager.open("source", "admin", "admin")) {
        var storage = (DiskStorage) session.getStorage();
        assertMapFreeDiskOwner(storage, source);
        var cache = storage.getWriteCache();
        var wal = storage.getWALInstance();
        long durableId = externalId(cache, CANDIDATE);
        checkpointRecoverySource(storage);
        WalTestUtils.withWalProtection(session, () -> {
          assertPeriodicFlushDisabled(storage);
          assertFalse(storage.getContextConfiguration().getValueAsBoolean(
              GlobalConfiguration.STORAGE_USE_DOUBLE_WRITE_LOG));
          var beforeControl = wal.end();
          long controlId = WalTestUtils.commitFixtureChange(manager, storage, op -> {
            long id = op.addFile(PageFileNames.layout28(CONTROL), true);
            writeRecoveryPage(op, id, 0, 42);
            return id;
          });
          cache.flush(controlId);
          assertTrue(cache.isNonDurable(controlId));
          assertEquals(cache.pageSize(),
              Files.size(source.resolve(controlDiskName)));
          assertRegistryContainsOnlyControl(source);

          stopRegistryWrite(source, List.of(shadow, primary),
              () -> addRegistryFile(cache, CANDIDATE, true));
          assertEquals(0, Files.size(primary));
          assertEquals(Set.of(CONTROL.internalId(), CANDIDATE.internalId()), registryIds(shadow));
          byte[] survivor = Files.readAllBytes(shadow);
          assertUnpublished(cache, source);

          WalTestUtils.ThrowingRunnable admit = restore
              ? () -> assertTrue(cache.resolveRecoveryFile(durableName, durableId,
                  RecoveryFilePermission.RESTORE))
              : () -> assertEquals(durableId, addRegistryFile(cache, CANDIDATE, false));
          // The directory blocks registry I/O on either caller or worker, without a thread mock.
          Files.delete(primary);
          Files.createDirectory(primary);
          try {
            var refusal = assertThrows(IOException.class, admit::run);
            assertTrue("Admission must propagate a registry repair failure: " + refusal,
                Arrays.stream(refusal.getStackTrace())
                    .anyMatch(frame -> frame.getClassName().equals(WOWCache.class.getName())
                        && frame.getMethodName().equals("writeNonDurableRegistry")));
            assertUnpublished(cache, source);
            assertArrayEquals(survivor, Files.readAllBytes(shadow));
          } finally {
            Files.delete(primary);
          }

          // Retry from the stopped write's truncated regular file, not a missing primary.
          Files.createFile(primary);
          assertTrue(Files.isRegularFile(primary));
          assertEquals(0, Files.size(primary));
          admit.run();
          assertTrue(cache.exists(durableId));
          assertFalse(cache.isNonDurable(durableId));
          assertRegistryContainsOnlyControl(source);
          WalTestUtils.commitFixtureChange(manager, storage, op -> {
            writeRecoveryPage(op, durableId, 0, 7);
            return null;
          });
          cache.flush(durableId);
          byte[] baseline = Files.readAllBytes(sourceFile);
          var beforeUpdate = wal.end();
          WalTestUtils.commitFixtureChange(manager, storage, op -> {
            var page = op.loadPageForWrite(durableId, 0, 1, true);
            try {
              new PaginatedCollectionStateV2(page).setFileSize(committedValue);
            } finally {
              op.releasePageFromWrite(page);
            }
            return null;
          });
          wal.flush();
          assertFalse("A must have no WAL creation evidence",
              wal.next(beforeControl, 1_000).stream()
                  .anyMatch(record -> record instanceof FileCreatedWALRecord created
                      && PageFileNames.layout28(CONTROL).equals(created.getFileName())));
          assertArrayEquals("The update must not have reached the source page", baseline,
              Files.readAllBytes(sourceFile));
          copyRecoveryImage(storage, source, image);
          assertTrue(Files.notExists(image.resolve(NAME_ID_MAP), LinkOption.NOFOLLOW_LINKS));
          assertRegistryContainsOnlyControl(image);
          assertEquals(cache.pageSize(),
              Files.size(image.resolve(controlDiskName)));
          assertArrayEquals(baseline, Files.readAllBytes(imageFile));
          assertCopiedUpdateUnit(storage, source, image, wal.next(beforeUpdate, 1_000), durableId);
          // Obtain the exact committed bytes on the source only after taking the dirty image.
          cache.flush(durableId);
          assertFalse("The captured page must differ from the committed page",
              Arrays.equals(baseline, Files.readAllBytes(sourceFile)));
        });
        committedBytes = Files.readAllBytes(sourceFile);
      }
    }
    try (var manager = (YouTrackDBImpl) YourTracks.instance(directory.toString());
        var session = manager.open("recovered", "admin", "admin")) {
      var storage = (DiskStorage) session.getStorage();
      assertMapFreeDiskOwner(storage, image);
      assertTrue("The image must go through WAL recovery", storage.wereDataRestoredAfterOpen());
      assertArrayEquals("WAL recovery must write the exact committed page bytes", committedBytes,
          Files.readAllBytes(imageFile));
      assertTrue("Recovery must physically discard the non-durable control",
          Files.notExists(image.resolve(controlDiskName), LinkOption.NOFOLLOW_LINKS));
      assertEquals(Set.of(), registryIds(image.resolve(REGISTRY_PRIMARY)));
      assertEquals(Set.of(), registryIds(image.resolve(REGISTRY_SHADOW)));
      var cache = storage.getWriteCache();
      assertTrue(cache.admitExpectedFile(CANDIDATE));
      int value = WalTestUtils.commitFixtureChange(manager, storage, op -> {
        try (var page = op.loadPageForRead(op.loadFile(durableName), 0)) {
          return new PaginatedCollectionStateV2(page).getFileSize();
        }
      });
      assertEquals(committedValue, value);
    }
  }

  private static void stopRegistryWrite(Path root, List<Path> expected, ThrowingRunnable save)
      throws IOException {
    var failure = new IOException("Stopped registry write");
    var targets = new ArrayList<Path>();
    var channels = new ArrayList<FileChannel>();
    try (var opens = mockStatic(FileChannel.class, invocation -> {
      var channel = (FileChannel) invocation.callRealMethod();
      Path path = invocation.getArgument(0);
      if ((root.resolve(REGISTRY_PRIMARY).equals(path)
          || root.resolve(REGISTRY_SHADOW).equals(path))
          && Arrays.asList(invocation.getArguments())
              .contains(StandardOpenOption.TRUNCATE_EXISTING)) {
        targets.add(path);
        channels.add(channel);
      }
      return channel;
    }); var io = mockStatic(IOUtils.class, CALLS_REAL_METHODS)) {
      io.when(() -> IOUtils.writeByteBuffer(any(ByteBuffer.class), any(FileChannel.class), eq(0L)))
          .thenAnswer(invocation -> {
            FileChannel channel = invocation.getArgument(1);
            if (channels.indexOf(channel) == expected.size() - 1) {
              assertEquals("The writer must have already truncated its target", 0, channel.size());
              throw failure;
            }
            return invocation.callRealMethod();
          });
      assertSame(failure, assertThrows(IOException.class, save));
    }
    assertEquals("Registry write targets in actual open order", expected, targets);
  }

  private static void assertMapFreeDiskOwner(DiskStorage storage, Path path) {
    assertEquals(path, storage.getStoragePath());
    assertEquals(StorageFormat.LAYOUT_31, storage.getStorageFormat());
    assertTrue(storage.getWriteCache().usesLogicalPageFiles());
    assertTrue(Files.notExists(path.resolve(NAME_ID_MAP), LinkOption.NOFOLLOW_LINKS));
  }

  private static long externalId(WriteCache cache, PageFileIdentity identity) {
    return cache.externalFileId(identity.internalId());
  }

  private static long addRegistryFile(WriteCache cache, PageFileIdentity identity,
      boolean nonDurable) throws IOException {
    return cache.addFile(PageFileNames.layout28(identity), externalId(cache, identity), nonDurable);
  }

  private static void assertRegistryContainsOnlyControl(Path root) throws IOException {
    assertEquals(Set.of(CONTROL.internalId()), registryIds(root.resolve(REGISTRY_PRIMARY)));
    assertEquals(Set.of(CONTROL.internalId()), registryIds(root.resolve(REGISTRY_SHADOW)));
  }

  private static void assertUnpublished(WriteCache cache, Path root) throws Exception {
    long id = externalId(cache, CANDIDATE);
    assertFalse(cache.exists(id));
    assertFalse(cache.exists(PageFileNames.layout28(CANDIDATE)));
    assertFalse(cache.isNonDurable(id));
    assertTrue(Files.notExists(root.resolve(PageFileNames.layout28DiskName(CANDIDATE)),
        LinkOption.NOFOLLOW_LINKS));
    var saved = WOWCache.class.getDeclaredField("savedNonDurableFileIds");
    saved.setAccessible(true);
    assertFalse("Failed registry save must not authorize creation",
        ((IntSet) saved.get(cache)).contains(CANDIDATE.internalId()));
  }

  private static void checkpointRecoverySource(DiskStorage storage) throws IOException {
    storage.synch();
    assertEquals("A checkpoint must leave clean startup metadata", 0,
        readValidStartupMetadata(storage)[STARTUP_DIRTY_OFFSET]);
  }

  public static void copyRecoveryImage(DiskStorage storage, Path source, Path image)
      throws IOException {
    var main = readValidStartupMetadata(storage);
    assertTrue("The committed source must persist a dirty flag at capture",
        main[STARTUP_DIRTY_OFFSET] > 0);
    copyStorageWithStartupMetadata(source, image, main);
  }

  private static void copyStorageWithStartupMetadata(Path source, Path image, byte[] main)
      throws IOException {
    WalTestUtils.copyDirtyStorage(source, image);
    // Keep the main bytes read through the owning channel and any protective copy.
    Files.write(image.resolve("dirty.fl"), main);
    var backup = source.resolve("dirty.flb");
    if (Files.exists(backup)) {
      Files.copy(backup, image.resolve("dirty.flb"));
    }
  }

  private static byte[] readValidStartupMetadata(DiskStorage storage) throws IOException {
    var main = storage.readStartupMetadataForTesting();
    int fixedSize = STARTUP_OPEN_VERSION_LENGTH_OFFSET + Integer.BYTES;
    assertTrue("Startup metadata must contain the current format header",
        main.length >= fixedSize);
    var data = ByteBuffer.wrap(main);
    assertEquals("Startup metadata checksum", data.getLong(0),
        XXHashFactory.fastestInstance().hash64()
            .hash(main, Long.BYTES, main.length - Long.BYTES, 0xADF678FE45L));
    assertEquals("Startup metadata format", StorageStartupMetadata.VERSION,
        data.getInt(Long.BYTES));
    int versionLength = data.getInt(STARTUP_OPEN_VERSION_LENGTH_OFFSET);
    assertTrue("Startup metadata version string length must be valid", versionLength >= -1);
    assertEquals("Startup metadata must contain the whole version string",
        fixedSize + Math.max(0L, versionLength), main.length);
    return main;
  }

  private static boolean registryContains(Path registry, PageFileIdentity file) throws IOException {
    return registryIds(registry).contains(file.internalId());
  }

  private static Set<Integer> registryIds(Path registry) throws IOException {
    if (Files.notExists(registry, LinkOption.NOFOLLOW_LINKS)) {
      return Set.of();
    }
    var bytes = ByteBuffer.wrap(Files.readAllBytes(registry));
    assertTrue("The registry must contain a header and count", bytes.remaining() >= 16);
    assertEquals("Registry format version", 1, bytes.getInt());
    long checksum = bytes.getLong();
    // The checksum covers the count and internal file IDs, not the header.
    assertEquals("Registry payload checksum", checksum,
        XXHashFactory.fastestInstance().hash64()
            .hash(bytes, bytes.position(), bytes.remaining(), 0xADF678FE45L));
    int count = bytes.getInt();
    assertEquals("Registry count must match its payload", (long) count * Integer.BYTES,
        bytes.remaining());
    var ids = new HashSet<Integer>();
    for (int i = 0; i < count; i++) {
      assertTrue("Registry IDs must be unique", ids.add(bytes.getInt()));
    }
    return ids;
  }

  private static void createPendingRecoverySource(YouTrackDBImpl manager) throws Exception {
    var config = YouTrackDBConfig.builder()
        .addGlobalConfigurationParameter(GlobalConfiguration.WAL_KEEP_SINGLE_SEGMENT, false)
        .addGlobalConfigurationParameter(GlobalConfiguration.WAL_FUZZY_CHECKPOINT_INTERVAL, 3600)
        .addGlobalConfigurationParameter(GlobalConfiguration.STORAGE_COLLECTION_GC_PAUSE_INTERVAL,
            3600)
        .addGlobalConfigurationParameter(GlobalConfiguration.DISK_WRITE_CACHE_PAGE_FLUSH_INTERVAL,
            0)
        .addGlobalConfigurationParameter(GlobalConfiguration.STORAGE_CALL_FSYNC, true)
        // The double-write log stores page copies. Leave only the WAL as a recovery source.
        .addGlobalConfigurationParameter(GlobalConfiguration.STORAGE_USE_DOUBLE_WRITE_LOG, false)
        .build();
    try (var selection = StorageBirthTestSupport.selectBirthFormat(
        manager, "source", StorageFormat.LAYOUT_31)) {
      manager.create("source", DatabaseType.DISK, config, "admin", "admin", "admin");
    }
  }

  private static void assertPeriodicFlushDisabled(DiskStorage storage) {
    assertEquals("Periodic page flushing must be disabled", 0,
        storage.getContextConfiguration().getValueAsInteger(
            GlobalConfiguration.DISK_WRITE_CACHE_PAGE_FLUSH_INTERVAL));
  }

  private static void writeRecoveryPage(AtomicOperation operation, long id, long index, int value)
      throws IOException {
    var page = operation.allocatePageForWrite(id, index);
    try {
      new PaginatedCollectionStateV2(page).setFileSize(value);
    } finally {
      operation.releasePageFromWrite(page);
    }
  }

  private static void assertCopiedCreatingUnit(DiskStorage storage, Path source, Path image,
      List<? extends WALRecord> records, String name, int pageCount) throws IOException {
    long fileId = storage.getWriteCache().fileIdByName(name);
    assertTrue("This fixture must use identity recovery",
        storage.getWriteCache().usesLogicalPageFiles());
    assertFalse("Real layout 31 writer output must omit every creation record",
        records.stream().anyMatch(FileCreatedWALRecord.class::isInstance));
    var creation = records.stream().filter(PageAllocatedWALRecord.class::isInstance)
        .map(PageAllocatedWALRecord.class::cast)
        .filter(record -> record.getPageIndex() == 0
            && storage.getWriteCache().fileIdsAreEqual(record.getFileId(), fileId))
        .findFirst().orElseThrow(() -> new AssertionError("Missing page-zero declaration in WAL"));
    long unitId = creation.getOperationUnitId();
    var start = records.stream().filter(AtomicUnitStartRecord.class::isInstance)
        .map(AtomicUnitStartRecord.class::cast)
        .filter(record -> record.getOperationUnitId() == unitId)
        .findFirst().orElseThrow(() -> new AssertionError("Missing creating unit start in WAL"));
    var end = records.stream().filter(AtomicUnitEndRecord.class::isInstance)
        .map(AtomicUnitEndRecord.class::cast)
        .filter(record -> record.getOperationUnitId() == unitId && !record.isRollback())
        .findFirst().orElseThrow(() -> new AssertionError("Missing creating unit commit in WAL"));
    assertTrue("The WAL must have forced the complete creating unit",
        storage.getWALInstance().getFlushedLsn().compareTo(end.getLsn()) >= 0);
    assertTrue("The unit start must precede page-zero evidence",
        start.getLsn().compareTo(creation.getLsn()) < 0);
    var allocatedPages = new HashSet<Long>();
    var loggedPages = new HashSet<Long>();
    var unitSegments = new HashSet<Long>();
    // WAL records in the same unit can compare equal. Use positions to delimit the unit.
    for (var record : records) {
      var lsn = record.getLsn();
      if (lsn.compareTo(start.getLsn()) < 0 || lsn.compareTo(end.getLsn()) > 0) {
        continue;
      }
      unitSegments.add(lsn.getSegment());
      if (record instanceof PageAllocatedWALRecord allocation
          && allocation.getOperationUnitId() == unitId
          && storage.getWriteCache().fileIdsAreEqual(allocation.getFileId(), fileId)) {
        allocatedPages.add(allocation.getPageIndex());
      }
      if (record instanceof PageOperation page && page.getOperationUnitId() == unitId
          && storage.getWriteCache().fileIdsAreEqual(page.getFileId(), creation.getFileId())) {
        loggedPages.add(page.getPageIndex());
      }
    }
    for (long index = 0; index < pageCount; index++) {
      assertTrue("The creating unit must declare page " + index, allocatedPages.contains(index));
      assertTrue("The creating unit must log the changes for page " + index,
          loggedPages.contains(index));
    }
    assertCopiedWalSegments(storage, source, image, unitSegments);
  }

  private static void assertCopiedUpdateUnit(DiskStorage storage, Path source, Path image,
      List<? extends WALRecord> records, long id) throws IOException {
    var update = records.stream().filter(PageOperation.class::isInstance)
        .map(PageOperation.class::cast)
        .filter(record -> record.getPageIndex() == 0
            && storage.getWriteCache().fileIdsAreEqual(record.getFileId(), id))
        .findFirst().orElseThrow(() -> new AssertionError("Missing candidate update in WAL"));
    long unit = update.getOperationUnitId();
    var start = records.stream().filter(AtomicUnitStartRecord.class::isInstance)
        .map(AtomicUnitStartRecord.class::cast)
        .filter(record -> record.getOperationUnitId() == unit)
        .findFirst().orElseThrow(() -> new AssertionError("Missing update start in WAL"));
    var end = records.stream().filter(AtomicUnitEndRecord.class::isInstance)
        .map(AtomicUnitEndRecord.class::cast)
        .filter(record -> record.getOperationUnitId() == unit && !record.isRollback())
        .findFirst().orElseThrow(() -> new AssertionError("Missing update commit in WAL"));
    assertTrue(start.getLsn().compareTo(update.getLsn()) < 0);
    assertTrue(update.getLsn().compareTo(end.getLsn()) < 0);
    assertTrue(storage.getWALInstance().getFlushedLsn().compareTo(end.getLsn()) >= 0);
    var segments = new HashSet<Long>();
    for (var record : records) {
      if (record.getLsn().compareTo(start.getLsn()) >= 0
          && record.getLsn().compareTo(end.getLsn()) <= 0) {
        segments.add(record.getLsn().getSegment());
      }
    }
    assertCopiedWalSegments(storage, source, image, segments);
  }

  private static void assertCopiedWalSegments(DiskStorage storage, Path source, Path image,
      Set<Long> unitSegments) throws IOException {
    for (long segment : unitSegments) {
      var segmentName = walSegmentName(storage, segment);
      var copiedSegment = image.resolve(segmentName);
      assertTrue("The image must contain the WAL segment " + segmentName,
          Files.isRegularFile(copiedSegment));
      assertEquals("The image must retain every byte of " + segmentName,
          -1, Files.mismatch(source.resolve(segmentName), copiedSegment));
    }
  }

  private static String walSegmentName(DiskStorage storage, long segment) {
    var walName = storage.getContextConfiguration().getValueAsString(
        ContextConfiguration.WAL_BASE_NAME, ContextConfiguration.WAL_DEFAULT_NAME);
    return walName + "." + segment + WriteAheadLog.WAL_SEGMENT_EXTENSION;
  }

  private void runRecoveryScenario(boolean replaceIndex) throws Exception {
    runRecoveryScenario(replaceIndex, false);
  }

  private void runRecoveryScenario(boolean replaceIndex, boolean layout31) throws Exception {
    var config = YouTrackDBConfig.builder()
        .addGlobalConfigurationParameter(GlobalConfiguration.WAL_FUZZY_CHECKPOINT_INTERVAL,
            100000000)
        .addGlobalConfigurationParameter(GlobalConfiguration.DISK_WRITE_CACHE_PAGE_FLUSH_INTERVAL,
            0)
        .addGlobalConfigurationParameter(GlobalConfiguration.STORAGE_CALL_FSYNC, true)
        .build();
    var pageFreeFiles = new HashSet<String>();
    try (var manager = (YouTrackDBImpl) YourTracks.instance(directory.toString())) {
      if (layout31) {
        try (var selection = StorageBirthTestSupport.selectBirthFormat(
            manager, "source", StorageFormat.LAYOUT_31)) {
          manager.create("source", DatabaseType.DISK, config, "admin", "admin", "admin");
        }
      } else {
        manager.create("source", DatabaseType.DISK, config, "admin", "admin", "admin");
      }
      try (var session = manager.open("source", "admin", "admin")) {
        session.getMetadata().getSchema().createClass("Baseline");
        session.executeInTx(tx -> session.newEntity("Baseline").setProperty("value", "before"));
        if (replaceIndex) {
          var schema = session.getMetadata().getSchema();
          var target = layout31 ? schema.createClass("WalTarget", 1)
              : schema.createClass("WalTarget");
          if (layout31) {
            // Materialize the existing collection before the replay window. A first write to an
            // earlier pathless registration does not carry creation evidence in its WAL unit.
            session.executeInTx(tx -> session.newEntity("WalTarget").setProperty("name", "seed"));
            // The replacement index must still be built on an empty class.
            session.executeInTx(tx -> session.command("delete from WalTarget"));
          }
          target.createProperty("name", PropertyType.STRING);
          target.createIndex(INDEX, SchemaClass.INDEX_TYPE.NOTUNIQUE, "name");
        }
        session.freeze();
        session.release();

        WalTestUtils.withWalProtection(session, () -> {
          var storage = (DiskStorage) session.getStorage();
          var cache = storage.getWriteCache();
          var wal = storage.getWALInstance();
          var source = directory.resolve("source");
          var copy = Files.createDirectory(directory.resolve("recovered"));
          if (layout31) {
            assertMapFreeDiskOwner(storage, source);
          }
          var baselineMap = layout31 ? null : Files.readAllBytes(source.resolve(NAME_ID_MAP));
          var baselineFiles = new HashMap<String, byte[]>();
          var absentBaselineFiles = new HashSet<String>();
          var baselineNames = new HashSet<>(cache.files().keySet());
          for (var id : cache.files().values()) {
            var nativeName = cache.nativeFileNameById(id);
            var path = source.resolve(nativeName);
            if (layout31 && Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
              assertEquals("A pathless baseline file must have no pages: " + nativeName,
                  0, cache.getFilledUpTo(id));
              absentBaselineFiles.add(nativeName);
            } else {
              baselineFiles.put(nativeName, Files.readAllBytes(path));
            }
          }
          var beforeA = wal.end();

          // One commit replaces the engine under the same logical name with a fresh file family.
          // The baseline class stays empty because in-transaction index builds require that.
          session.begin();
          if (replaceIndex) {
            session.getSharedContext().getIndexManager().dropIndex(session, INDEX);
            session.getMetadata().getSchema().getClass("WalTarget")
                .createIndex(INDEX, SchemaClass.INDEX_TYPE.UNIQUE, "name");
          } else {
            session.getMetadata().getSchema().createClass("WalTarget");
          }
          session.newEntity("WalTarget").setProperty("name", "first");
          session.commit();
          var afterA = wal.end();
          session.begin();
          session.newEntity("WalTarget").setProperty("name", "later");
          session.command("update Baseline set value = 'after'");
          session.commit();
          wal.flush();
          assertTrue(wal.getFlushedLsn().compareTo(wal.end()) >= 0);

          var newFiles = new HashMap<String, String>();
          for (var entry : cache.files().entrySet()) {
            if (!baselineNames.contains(entry.getKey())) {
              newFiles.put(entry.getKey(), cache.nativeFileNameById(entry.getValue()));
            }
          }
          assertFalse("The first commit must create a new file family", newFiles.isEmpty());
          assertReplayOrder(storage, beforeA, afterA, newFiles.keySet());

          // Drain blank-page initialization tasks as well as periodic writes before the raw copy.
          cache.pauseBackgroundFlush();
          if (layout31) {
            for (var id : cache.files().values()) {
              var nativeName = cache.nativeFileNameById(id);
              if (cache.getFilledUpTo(id) == 0
                  && Files.notExists(source.resolve(nativeName), LinkOption.NOFOLLOW_LINKS)) {
                pageFreeFiles.add(nativeName);
              }
            }
          }
          try (var paths = Files.list(source)) {
            for (var path : paths.toList()) {
              var name = path.getFileName().toString();
              if (!name.endsWith(".dwl") && !name.equals("dirty.fl") && !name.equals("dirty.flb")) {
                Files.copy(path, copy.resolve(name), StandardCopyOption.REPLACE_EXISTING);
              }
            }
          }
          // Restore the registry too. A negative booked-id entry would enable restoreFileById
          // and hide a missing pending-create consult. Restore every baseline page to exclude
          // already-flushed effects of the later transaction. No double-write log is retained.
          if (!layout31) {
            Files.write(copy.resolve(NAME_ID_MAP), baselineMap);
          }
          for (var nativeName : newFiles.values()) {
            Files.deleteIfExists(copy.resolve(nativeName));
            assertFalse(Files.exists(copy.resolve(nativeName)));
          }
          for (var entry : baselineFiles.entrySet()) {
            Files.write(copy.resolve(entry.getKey()), entry.getValue());
          }
          if (layout31) {
            for (var nativeName : absentBaselineFiles) {
              var path = copy.resolve(nativeName);
              Files.deleteIfExists(path);
              assertTrue(Files.notExists(path, LinkOption.NOFOLLOW_LINKS));
            }
          } else {
            assertArrayEquals(baselineMap, Files.readAllBytes(copy.resolve(NAME_ID_MAP)));
          }
        });
      }
    }
    // New managers force storage close, so the second open also checks persisted recovery effects.
    for (var open = 0; open < 2; open++) {
      if (layout31) {
        StorageBirthTestSupport.removeNameIdMaps(directory.resolve("recovered"));
      }
      try (var manager = (YouTrackDBImpl) YourTracks.instance(directory.toString());
          var session = manager.open("recovered", "admin", "admin")) {
        assertEquals(layout31 ? 31 : 29, session.getStorage().getStorageFormat().layoutVersion());
        if (layout31) {
          assertTrue(session.getStorage().getWriteCache().usesLogicalPageFiles());
        }
        assertRecoveredData(session, replaceIndex);
        if (layout31 && open == 0) {
          assertFalse("Recovery admission must not recreate the name-id map",
              Files.exists(directory.resolve("recovered").resolve(NAME_ID_MAP)));
        }
        var cache = ((DiskStorage) session.getStorage()).getWriteCache();
        for (var id : cache.files().values()) {
          if (!layout31) {
            assertTrue(Files.exists(directory.resolve("recovered")
                .resolve(cache.nativeFileNameById(id))));
            continue;
          }
          var nativeName = cache.nativeFileNameById(id);
          var path = directory.resolve("recovered").resolve(nativeName);
          if (pageFreeFiles.contains(nativeName)
              && Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
            var extent = cache.getFilledUpTo(id);
            if (extent != 0) {
              var role = PageFileIdentity.decode(cache.internalFileId(id)).role();
              assertTrue("Only a rebuilt auxiliary can have pages without a path: " + nativeName
                  + " (" + role + ", " + extent + " pages)",
                  role == PageFileRole.HISTOGRAM || role == PageFileRole.FREE_SPACE_MAP
                      || role == PageFileRole.DIRTY_PAGE_BIT_SET);
              // An owner can allocate pages on open before the cache publishes the file.
              cache.flush(id);
              assertTrue("Missing rebuilt file: " + nativeName,
                  Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS));
              assertEquals("Wrong size for rebuilt file: " + nativeName,
                  extent * cache.pageSize(), Files.size(path));
            }
          } else {
            assertTrue("Missing recovered file: " + nativeName, Files.exists(path));
          }
        }
      }
    }
  }

  private static void assertRecoveredData(DatabaseSessionEmbedded session, boolean replaceIndex) {
    session.executeInTx(tx -> {
      try (var rows = session.query("select name from WalTarget order by name")) {
        assertEquals(List.of("first", "later"),
            rows.stream().map(row -> row.<String>getProperty("name")).toList());
      }
      try (var rows = session.query("select value from Baseline")) {
        assertEquals("after", rows.next().getProperty("value"));
        assertFalse(rows.hasNext());
      }
      if (replaceIndex) {
        var index = session.getSharedContext().getIndexManager().getIndex(INDEX);
        assertNotNull("The replacement index must be published", index);
        assertTrue("Recovery must retain the new index type", index.isUnique());
        for (var name : List.of("first", "later")) {
          try (var rids = index.getRids(session, name)) {
            assertEquals("The replacement index must contain " + name, 1, rids.count());
          }
        }
      }
    });
  }

  private static void assertReplayOrder(DiskStorage storage, LogSequenceNumber beforeA,
      LogSequenceNumber afterA, Set<String> newFiles) throws Exception {
    var wal = storage.getWALInstance();
    var cache = storage.getWriteCache();
    var newIds = new HashSet<Long>();
    newFiles.forEach(name -> newIds.add(cache.fileIdByName(name)));
    var records = new ArrayList<WALRecord>();
    var batch = wal.next(beforeA, 1_000);
    while (!batch.isEmpty()) {
      records.addAll(batch);
      batch = wal.next(batch.getLast().getLsn(), 1_000);
    }
    var firstPage = new HashMap<Long, Map<Long, LogSequenceNumber>>();
    var creatingUnits = new HashSet<Long>();
    var completedUnits = new HashSet<Long>();
    var pageBeforeEvidence = false;
    int creationRecords = 0;
    var laterCommit = false;
    for (var record : records) {
      if (record instanceof PageOperation page) {
        firstPage.computeIfAbsent(page.getOperationUnitId(), id -> new HashMap<>())
            .putIfAbsent(page.getFileId(), page.getLsn());
      } else if (record instanceof UpdatePageRecord page) {
        firstPage.computeIfAbsent(page.getOperationUnitId(), id -> new HashMap<>())
            .putIfAbsent(page.getFileId(), page.getLsn());
      } else if (record instanceof FileCreatedWALRecord create
          && newFiles.contains(create.getFileName())) {
        creationRecords++;
        assertFalse("Identity-aware output must omit creation records",
            cache.usesLogicalPageFiles());
        creatingUnits.add(create.getOperationUnitId());
        var page = firstPage.getOrDefault(create.getOperationUnitId(), Map.of())
            .get(create.getFileId());
        pageBeforeEvidence |= page != null && page.compareTo(create.getLsn()) < 0;
      } else if (record instanceof PageAllocatedWALRecord allocation
          && cache.usesLogicalPageFiles() && allocation.getPageIndex() == 0
          && newIds.stream().anyMatch(id -> cache.fileIdsAreEqual(id, allocation.getFileId()))) {
        creatingUnits.add(allocation.getOperationUnitId());
        var page = firstPage.getOrDefault(allocation.getOperationUnitId(), Map.of())
            .get(allocation.getFileId());
        pageBeforeEvidence |= page != null && page.compareTo(allocation.getLsn()) < 0;
      } else if (record instanceof AtomicUnitEndRecord end) {
        completedUnits.add(end.getOperationUnitId());
        laterCommit |= end.getLsn().compareTo(afterA) > 0;
      }
    }
    if (!cache.usesLogicalPageFiles()) {
      assertTrue("Legacy writer output must retain creation records", creationRecords > 0);
    }
    assertFalse("The new file family must have creating-unit evidence", creatingUnits.isEmpty());
    assertTrue("Page redo must precede its lifecycle evidence in a committed unit",
        pageBeforeEvidence);
    assertTrue("Every file-creating unit must have a durable end", completedUnits.containsAll(
        creatingUnits));
    assertTrue("A later committed unit must follow transaction A", laterCommit);
  }
}
