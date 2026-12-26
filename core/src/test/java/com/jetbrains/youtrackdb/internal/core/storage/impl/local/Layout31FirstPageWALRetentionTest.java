package com.jetbrains.youtrackdb.internal.core.storage.impl.local;

import static com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorageWALCutDiskTest.await;
import static com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorageWALCutDiskTest.field;
import static com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorageWALCutDiskTest.observeCloseDirectory;
import static com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorageWALCutDiskTest.withWalForceFault;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.mock;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.common.collection.closabledictionary.ClosableLinkedContainer;
import com.jetbrains.youtrackdb.internal.common.io.IOUtils;
import com.jetbrains.youtrackdb.internal.core.config.ContextConfiguration;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.WOWCache;
import com.jetbrains.youtrackdb.internal.core.storage.collection.v2.PaginatedCollectionStateV2;
import com.jetbrains.youtrackdb.internal.core.storage.disk.DiskStorage;
import com.jetbrains.youtrackdb.internal.core.storage.fs.AsyncFile;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.LostFileCreationWALRecoveryTest;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileIdentity;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileNames;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileRole;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.AtomicUnitEndRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.AtomicUnitStartRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.WriteAheadLog;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousFileChannel;
import java.nio.channels.CompletionHandler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.commons.configuration2.BaseConfiguration;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class Layout31FirstPageWALRetentionTest {

  private static final PageFileIdentity TARGET =
      new PageFileIdentity(PageFileRole.RECORD_DATA, 12020);
  private static final PageFileIdentity SURVIVOR =
      new PageFileIdentity(PageFileRole.RECORD_DATA, 12021);

  @Rule
  public TemporaryFolder folder = new TemporaryFolder();

  /** A pending first page keeps the creating unit's start segment even when its commit is later. */
  @Test(timeout = 120_000)
  public void splitCreatingUnitRecoversWithoutItsPageFile() throws Exception {
    exercise(Scenario.SPLIT);
  }

  /**
   * A write after directory force cannot raise this checkpoint's limit. Both crash images recover.
   */
  @Test(timeout = 120_000)
  public void lateCompletionRecoversWithMissingOrEmptyPageFile() throws Exception {
    exercise(Scenario.LATE);
  }

  /** A durable drop releases the creating unit without a page write or resurrection on open. */
  @Test(timeout = 120_000)
  public void durableDropReleasesPendingPageWithoutWritingIt() throws Exception {
    exercise(Scenario.DROP);
  }

  private enum Scenario {
    SPLIT, LATE, DROP
  }

  private void exercise(Scenario scenario) throws Exception {
    var root = folder.getRoot().toPath();
    var config = new BaseConfiguration();
    config.setProperty(GlobalConfiguration.WAL_KEEP_SINGLE_SEGMENT.getKey(), false);
    config.setProperty(GlobalConfiguration.WAL_FUZZY_CHECKPOINT_INTERVAL.getKey(), 3600);
    config.setProperty(GlobalConfiguration.WAL_SEGMENTS_INTERVAL.getKey(), 3600);
    config.setProperty(GlobalConfiguration.STORAGE_COLLECTION_GC_PAUSE_INTERVAL.getKey(), 3600);
    config.setProperty(GlobalConfiguration.DISK_WRITE_CACHE_PAGE_FLUSH_INTERVAL.getKey(), 0);
    config.setProperty(GlobalConfiguration.STORAGE_CALL_FSYNC.getKey(), true);
    if (scenario == Scenario.DROP) {
      // Let the checkpoint, not the periodic log force, confirm the drop.
      config.setProperty(GlobalConfiguration.WAL_COMMIT_TIMEOUT.getKey(), 3_600_000);
    }
    if (scenario != Scenario.LATE) {
      config.setProperty(GlobalConfiguration.STORAGE_USE_DOUBLE_WRITE_LOG.getKey(), false);
    }
    try (var manager = (YouTrackDBImpl) YourTracks.instance(root.toString(), config);
        var selection =
            StorageBirthTestSupport.selectBirthFormat(manager, "source", StorageFormat.LAYOUT_31)) {
      manager.create("source", DatabaseType.DISK, "admin", "admin", "admin");
      if (scenario == Scenario.LATE) {
        // Start with an empty double write log. Rotating a populated creation-time log
        // would make the next page batch force all live files, including the target.
        manager.internal.forceDatabaseClose("source");
      }
      try (var session = manager.open("source", "admin", "admin")) {
        var disk = (DiskStorage) session.getStorage();
        var cache = (WOWCache) disk.getWriteCache();
        cache.pauseBackgroundFlush();
        try {
          disk.synch();
          runCuts(disk, cache, scenario);
        } finally {
          cache.resumeBackgroundFlush();
        }
      }
    }
    recover(root, "missing", scenario);
    if (scenario == Scenario.LATE) {
      recover(root, "empty", scenario);
    }
  }

  private static Path segment(DiskStorage disk, long number) {
    return disk.getStoragePath()
        .resolve(ContextConfiguration.WAL_DEFAULT_NAME + "." + number + ".wal");
  }

  private static void runCuts(DiskStorage disk, WOWCache cache, Scenario scenario)
      throws Exception {
    var wal = disk.getWALInstance();
    var witness = segment(disk, wal.begin().getSegment());
    wal.appendNewSegment();
    long start = wal.activeSegment();
    var protectedPath = segment(disk, start);
    var path = disk.getStoragePath().resolve(PageFileNames.layout28DiskName(TARGET));
    var operations = disk.getAtomicOperationsManager();
    long unit = operations.calculateInsideAtomicOperation(op -> {
      var id = op.addFile(PageFileNames.layout28(TARGET), false);
      try (var page = op.allocatePageForWrite(id, 0)) {
        new PaginatedCollectionStateV2(page).setFileSize(42);
      }
      if (scenario == Scenario.SPLIT) {
        op.flushPendingOperations();
        wal.appendNewSegment();
      }
      return op.getCommitTs();
    });
    long end = wal.activeSegment();
    wal.appendNewSegment();
    wal.flush();
    assertTrue(
        wal.read(wal.begin(start), 1000).stream().anyMatch(r -> r instanceof AtomicUnitStartRecord s
            && s.getOperationUnitId() == unit && s.getLsn().getSegment() == start));
    assertTrue(wal.read(wal.begin(end), 1000).stream()
        .anyMatch(r -> r instanceof AtomicUnitEndRecord e && e.getOperationUnitId() == unit
            && !e.isRollback() && e.getLsn().getSegment() == end));
    assertEquals(scenario == Scenario.SPLIT, start < end);
    assertTrue(Files.exists(witness));
    assertTrue(Files.exists(protectedPath));
    assertTrue(Files.notExists(path));
    try (var probe = new Probe(cache)) {
      if (scenario == Scenario.LATE) {
        lateCut(disk, cache, probe, path, witness);
      } else {
        disk.makeFuzzyCheckpoint();
      }
      assertTrue("First checkpoint must remove the older segment", Files.notExists(witness));
      assertTrue("First checkpoint must retain the creating unit", Files.exists(protectedPath));
      assertEquals(0, probe.forces.get());
      if (scenario == Scenario.DROP) {
        assertTrue(Files.notExists(path));
        operations.executeInsideAtomicOperation(op -> {
          op.deleteFile(cache.externalFileId(TARGET.internalId()));
          var id = op.addFile(PageFileNames.layout28(SURVIVOR), false);
          try (var page = op.allocatePageForWrite(id, 0)) {
            new PaginatedCollectionStateV2(page).setFileSize(84);
          }
        });
        var dropEnd = wal.end();
        withWalForceFault(wal, () -> {
          assertTrue("The checkpoint has not confirmed the drop", wal.getFlushedLsn()
              .compareTo(dropEnd) < 0);
          assertTrue("The unconfirmed drop must retain the creating segment",
              Files.exists(protectedPath));
        }, disk::makeFuzzyCheckpoint);
        assertTrue(wal.getFlushedLsn().compareTo(dropEnd) >= 0);
        assertTrue("Durable drop releases the creating segment", Files.notExists(protectedPath));
        wal.appendNewSegment();
        probe.submit.release();
        probe.complete.release();
        cache.flushTillSegment(wal.activeSegment());
        assertTrue("No channel submission for the dropped file", probe.submit.unused());
        assertTrue(Files.notExists(path));
      }
      if (scenario == Scenario.SPLIT) {
        assertTrue(probe.submit.unused());
        assertTrue(Files.notExists(path));
      }
      copy(disk, "missing", false);
      if (scenario == Scenario.DROP) {
        // The live drain wrote the survivor after the force pass. Recover it from the log.
        var survivor = disk.getStoragePath().resolveSibling("missing")
            .resolve(PageFileNames.layout28DiskName(SURVIVOR));
        Files.delete(survivor);
        assertTrue(Files.notExists(survivor));
      }
      if (scenario == Scenario.LATE) {
        copy(disk, "empty", true);
      }
      if (scenario != Scenario.DROP) {
        if (scenario == Scenario.SPLIT) {
          writeBatch(cache, wal, probe, path);
        }
        releaseCut(disk, probe, protectedPath);
      }
    }
  }

  private static void copy(DiskStorage disk, String name, boolean empty) throws Exception {
    var source = disk.getStoragePath();
    var image = source.resolveSibling(name);
    LostFileCreationWALRecoveryTest.copyRecoveryImage(disk, source, image);
    var target = image.resolve(PageFileNames.layout28DiskName(TARGET));
    if (empty) {
      assertTrue(Files.size(target) > 0);
      Files.write(target, new byte[0]);
      assertEquals(0, Files.size(target));
    } else {
      Files.deleteIfExists(target);
      assertTrue(Files.notExists(target));
    }
  }

  private static void recover(Path root, String name, Scenario scenario) throws Exception {
    try (var manager = (YouTrackDBImpl) YourTracks.instance(root.toString());
        var session = manager.open(name, "admin", "admin")) {
      var disk = (DiskStorage) session.getStorage();
      assertTrue(disk.wereDataRestoredAfterOpen());
      boolean drop = scenario == Scenario.DROP;
      if (drop) {
        assertFalse(disk.getWriteCache().exists(PageFileNames.layout28(TARGET)));
        assertTrue(
            Files.notExists(disk.getStoragePath().resolve(PageFileNames.layout28DiskName(TARGET))));
      }
      int value = disk.getAtomicOperationsManager().calculateInsideAtomicOperation(op -> {
        try (var page =
            op.loadPageForRead(op.loadFile(PageFileNames.layout28(drop ? SURVIVOR : TARGET)), 0)) {
          return new PaginatedCollectionStateV2(page).getFileSize();
        }
      });
      assertEquals(drop ? 84 : 42, value);
    }
  }

  private static void lateCut(DiskStorage disk, WOWCache cache, Probe probe, Path path,
      Path witness)
      throws Exception {
    AbstractStorage storage = disk;
    var wal = storage.writeAheadLog;
    var directoryReturned = new AtomicBoolean();
    var fixed = new AtomicBoolean();
    storage.setBeforeMaintenanceFloorReadActionForTesting(() -> {
      assertTrue(Files.notExists(path));
      fixed.set(true);
    });
    // Intercept the call before the real log takes its cut lock. Never change its boundary.
    storage.writeAheadLog = mock(WriteAheadLog.class, call -> {
      if (call.getMethod().getName().equals("cutAllSegmentsSmallerThan")) {
        assertTrue(fixed.get());
        assertEquals(!IOUtils.isOsWindows(), directoryReturned.get());
        assertTrue(Files.notExists(path));
        writeBatch(cache, wal, probe, path);
        assertTrue(Files.exists(witness));
      }
      return delegatesTo(wal).answer(call);
    });
    try (var dir = observeCloseDirectory(() -> false, () -> {
    }, () -> {
      assertTrue(Files.notExists(path));
      directoryReturned.set(true);
    })) {
      disk.makeFuzzyCheckpoint();
    } finally {
      storage.writeAheadLog = wal;
      storage.clearCheckpointActionsForTesting();
    }
  }

  private static void writeBatch(WOWCache cache, WriteAheadLog wal, Probe probe, Path path)
      throws Exception {
    var worker = Executors.newSingleThreadExecutor();
    try {
      var batch = worker.submit(() -> cache.flushTillSegment(wal.activeSegment()));
      try {
        probe.submit.waitFor("submit first page");
        assertEquals(0, Files.size(path));
        probe.submit.release();
        probe.complete.waitFor("complete first page");
        assertEquals(cache.pageSize(), Files.size(path));
        assertFalse(batch.isDone());
      } finally {
        probe.submit.release();
        probe.complete.release();
      }
      batch.get(30, TimeUnit.SECONDS);
      assertEquals("The write batch must not force the new file", 0, probe.forces.get());
    } finally {
      stop(worker, "first page write batch");
    }
  }

  private static void releaseCut(DiskStorage disk, Probe probe, Path protectedPath)
      throws Exception {
    var directory = new Gate();
    probe.holdForce = true;
    var worker = Executors.newSingleThreadExecutor();
    try {
      var cut = worker.submit(() -> {
        try (var observer = observeCloseDirectory(() -> false, directory::hold, () -> {
        })) {
          disk.makeFuzzyCheckpoint();
        }
        return null;
      });
      try {
        probe.force.waitFor("force new file");
        assertTrue(Files.exists(protectedPath));
        // This gate observes the checkpoint's own directory force. Double write log rotation
        // can force the directory earlier. The split case checks release with that log off.
        assertTrue(directory.unused());
        probe.force.release();
        if (!IOUtils.isOsWindows()) {
          directory.waitFor("force storage directory");
          assertTrue(Files.exists(protectedPath));
        }
      } finally {
        probe.force.release();
        directory.release();
      }
      cut.get(30, TimeUnit.SECONDS);
      assertEquals(IOUtils.isOsWindows(), directory.unused());
      assertTrue("Second checkpoint must remove the creating segment",
          Files.notExists(protectedPath));
    } finally {
      stop(worker, "release checkpoint");
    }
  }

  private static void stop(ExecutorService worker, String operation) throws InterruptedException {
    worker.shutdownNow();
    assertTrue("Worker did not stop: " + operation, worker.awaitTermination(30, TimeUnit.SECONDS));
  }

  private static final class Gate {
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch proceed = new CountDownLatch(1);

    void hold() {
      entered.countDown();
      await(proceed, "release physical operation");
    }

    void waitFor(String stage) {
      await(entered, stage);
    }

    void release() {
      proceed.countDown();
    }

    boolean unused() {
      return entered.getCount() != 0;
    }
  }

  private static final class Probe implements AutoCloseable {
    final Gate submit = new Gate();
    final Gate complete = new Gate();
    final Gate force = new Gate();
    final AtomicInteger forces = new AtomicInteger();
    volatile boolean holdForce;
    final WOWCache cache;
    final Object inventory;
    AsyncFile file;
    AsynchronousFileChannel original;

    Probe(WOWCache cache) throws Exception {
      this.cache = cache;
      var member = field(WOWCache.class, "files");
      inventory = member.get(cache);
      long target = cache.externalFileId(TARGET.internalId());
      member.set(cache, mock(ClosableLinkedContainer.class, call -> {
        if (call.getMethod().getName().equals("add") && call.getArgument(0).equals(target)) {
          file = call.getArgument(1);
          var channel = field(AsyncFile.class, "fileChannel");
          original = (AsynchronousFileChannel) channel.get(file);
          channel.set(file, mock(AsynchronousFileChannel.class, io -> {
            if (io.getMethod().getName().equals("write")) {
              ByteBuffer buffer = io.getArgument(0);
              CompletionHandler<Integer, Object> handler = io.getArgument(3);
              try {
                submit.hold();
              } catch (AssertionError error) {
                handler.failed(error, io.getArgument(2));
                return null;
              }
              original.write(buffer, (long) io.getArgument(1), io.getArgument(2),
                  new CompletionHandler<Integer, Object>() {
                    public void completed(Integer bytes, Object attachment) {
                      if (!buffer.hasRemaining()) {
                        try {
                          complete.hold();
                        } catch (AssertionError error) {
                          handler.failed(error, attachment);
                          return;
                        }
                      }
                      handler.completed(bytes, attachment);
                    }

                    public void failed(Throwable error, Object attachment) {
                      handler.failed(error, attachment);
                    }
                  });
              return null;
            }
            if (io.getMethod().getName().equals("force")) {
              forces.incrementAndGet();
              if (holdForce) {
                force.hold();
              }
            }
            return delegatesTo(original).answer(io);
          }));
        }
        return delegatesTo(inventory).answer(call);
      }));
    }

    @Override
    public void close() throws Exception {
      submit.release();
      complete.release();
      force.release();
      if (file != null) {
        field(AsyncFile.class, "fileChannel").set(file, original);
      }
      field(WOWCache.class, "files").set(cache, inventory);
    }
  }
}
