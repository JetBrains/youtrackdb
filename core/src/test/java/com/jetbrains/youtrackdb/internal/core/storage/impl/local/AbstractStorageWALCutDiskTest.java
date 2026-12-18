package com.jetbrains.youtrackdb.internal.core.storage.impl.local;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeFalse;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.LogRecordCollector;
import com.jetbrains.youtrackdb.internal.SequentialTest;
import com.jetbrains.youtrackdb.internal.common.collection.ConcurrentFilePageMap;
import com.jetbrains.youtrackdb.internal.common.collection.closabledictionary.ClosableEntry;
import com.jetbrains.youtrackdb.internal.common.collection.closabledictionary.ClosableLinkedContainer;
import com.jetbrains.youtrackdb.internal.common.concur.lock.ReadersWriterSpinLock;
import com.jetbrains.youtrackdb.internal.common.io.FileUtils;
import com.jetbrains.youtrackdb.internal.common.io.IOUtils;
import com.jetbrains.youtrackdb.internal.common.thread.ScheduledThreadPoolExecutorWithLogging;
import com.jetbrains.youtrackdb.internal.common.util.RawPairLongObject;
import com.jetbrains.youtrackdb.internal.core.YouTrackDBEnginesManager;
import com.jetbrains.youtrackdb.internal.core.config.ContextConfiguration;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.exception.StorageException;
import com.jetbrains.youtrackdb.internal.core.index.Index;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass;
import com.jetbrains.youtrackdb.internal.core.storage.cache.CacheEntry;
import com.jetbrains.youtrackdb.internal.core.storage.cache.CachePointer;
import com.jetbrains.youtrackdb.internal.core.storage.cache.PageCacheCounters;
import com.jetbrains.youtrackdb.internal.core.storage.cache.PageEntryFixture;
import com.jetbrains.youtrackdb.internal.core.storage.cache.chm.LockFreeReadCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.ChangedPageTracker;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.ChangedPageTrackerCheckpointTest;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.ChangedPageTrackerFile;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.PeriodicFlushTask;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.WOWCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.doublewritelog.DoubleWriteLog;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.doublewritelog.DoubleWriteLogGL;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.doublewritelog.DoubleWriteLogNoOP;
import com.jetbrains.youtrackdb.internal.core.storage.collection.CollectionPage;
import com.jetbrains.youtrackdb.internal.core.storage.collection.CollectionPageAppendRecordOp;
import com.jetbrains.youtrackdb.internal.core.storage.disk.DiskStorage;
import com.jetbrains.youtrackdb.internal.core.storage.disk.PeriodicFuzzyCheckpoint;
import com.jetbrains.youtrackdb.internal.core.storage.fs.AsyncFile;
import com.jetbrains.youtrackdb.internal.core.storage.fs.File;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileIdentity;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileNames;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileRole;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageStartupMetadata;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationTestBridge;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsManager;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsTable;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.operationsfreezer.FreezeKind;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.operationsfreezer.OperationsFreezer;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.AtomicUnitEndRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.AtomicUnitStartRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.LogSequenceNumber;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.WriteAheadLog;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.cas.CASDiskWriteAheadLog;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.cas.WALChannelFile;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.cas.WALFile;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.common.EmptyWALRecord;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.ints.IntSets;
import java.io.IOError;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousFileChannel;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import org.apache.commons.configuration2.BaseConfiguration;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.junit.experimental.categories.Category;

/**
 * Real disk-WAL retention while a late writer keeps its logged page changes private.
 * Runs sequentially because log collectors attach to the process-wide storage logger.
 */
@Category(SequentialTest.class)
public class AbstractStorageWALCutDiskTest {

  private static final String DATABASE = "walCut";
  private static final String DATA_FILE = "vacuum-private-page.dat";
  private static final byte[] PAYLOAD = {11, 37, 59, 83, 101};
  private Path root;

  @Before
  public void createDirectory() throws Exception {
    root = Files.createTempDirectory("wal-cut-disk-");
  }

  @After
  public void removeDirectory() {
    FileUtils.deleteRecursively(root.toFile());
  }

  /** Each real release confirms WAL coverage, forces data and the directory, then cuts. */
  @Test
  public void layout31OrdersAllThreeReleases() throws Exception {
    for (var step : OrderedStep.values()) {
      for (var noSave : List.of(false, true)) {
        assertCheckpointTrace(step, StorageFormat.LAYOUT_31, false, true, noSave, "none");
      }
    }
  }

  @Test(timeout = 90_000)
  public void fuzzyCheckpointKeepsCreationStartThroughTheForcesThenRemovesIt() throws Exception {
    assertPageZeroWalProtection(OrderedStep.FUZZY);
  }

  @Test(timeout = 90_000)
  public void walVacuumKeepsCreationStartThroughTheForcesThenRemovesIt() throws Exception {
    assertPageZeroWalProtection(OrderedStep.VACUUM);
  }

  @Test(timeout = 90_000)
  public void fullFlushKeepsCreationStartThroughTheForcesThenRemovesIt() throws Exception {
    assertPageZeroWalProtection(OrderedStep.FULL);
  }

  @Test(timeout = 90_000)
  public void fuzzyRetainsCreationStartAfterDoubleWriteTailReclamation() throws Exception {
    assertPageZeroWalProtection(OrderedStep.FUZZY, OrderedStep.FUZZY);
  }

  @Test(timeout = 90_000)
  public void vacuumRetainsCreationStartAfterDoubleWriteTailReclamation() throws Exception {
    assertPageZeroWalProtection(OrderedStep.VACUUM, OrderedStep.VACUUM);
  }

  @Test(timeout = 90_000)
  public void fullFlushRetainsCreationStartAfterFuzzyRotatesTheDoubleWriteLog() throws Exception {
    assertPageZeroWalProtection(OrderedStep.FULL, OrderedStep.FUZZY);
  }

  private void assertPageZeroWalProtection(OrderedStep step) throws Exception {
    // Without the double-write log, the release under test must force the newly written data.
    assertPageZeroWalProtection(step, null);
  }

  private void assertPageZeroWalProtection(OrderedStep step, OrderedStep rotationStep)
      throws Exception {
    withDiskSession(StorageFormat.LAYOUT_31, rotationStep != null, session -> {
      var storage = (AbstractStorage) session.getStorage();
      var disk = (DiskStorage) storage;
      var cache = (WOWCache) storage.getWriteCache();
      var wal = storage.writeAheadLog;
      Path doubleWriteTail = null;
      if (rotationStep != null) {
        cache.flush(addCheckpointPage(storage, false));
        var log = (DoubleWriteLogGL) field(WOWCache.class, "doubleWriteLog").get(cache);
        var currentPath = DoubleWriteLogGL.class.getDeclaredMethod("createLogFilePath");
        currentPath.setAccessible(true);
        doubleWriteTail = (Path) currentPath.invoke(log);
        var size = Files.size(doubleWriteTail);
        assertTrue(size > 0 && size < field(DoubleWriteLogGL.class, "maxSegSize").getLong(log));
      }
      var oldSegment = walSegmentPath(disk, wal.begin().getSegment());
      assertTrue(Files.exists(oldSegment));
      newWalSegment(wal);
      var creatingSegment = wal.activeSegment();
      var unit = new AtomicLong(-1);
      int component = 105;
      var fileId = storage.getAtomicOperationsManager().calculateInsideAtomicOperation(op -> {
        unit.set(op.getCommitTs());
        var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, component);
        var id = op.addFile(PageFileNames.layout28(identity), false);
        try (var entry = op.allocatePageForWrite(id, 0)) {
          new CollectionPage(entry).init();
        }
        return id;
      });
      // With two inactive segments, vacuum prepares only through the older one. It can
      // make a real cut without waiting for the new file's first page to be written.
      newWalSegment(wal);
      var start = wal.read(wal.begin(creatingSegment), 0).stream()
          .filter(record -> record instanceof AtomicUnitStartRecord
              && ((AtomicUnitStartRecord) record).getOperationUnitId() == unit.get())
          .findFirst().orElseThrow().getLsn();
      var startSegment = walSegmentPath(disk, start.getSegment());
      var dataPath = pagePath(disk, component);
      var dirty = (Map<?, ?>) field(WOWCache.class, "writeCachePages").get(cache);
      var page = dirty.values().stream().map(CachePointer.class::cast)
          .filter(pointer -> pointer.getFileId() == fileId && pointer.getPageIndex() == 0)
          .findFirst().orElseThrow();

      IoAction unwritten = () -> {
        assertTrue("first page write must still be blocked", Files.notExists(dataPath));
        assertPersistedDirty(disk);
        assertCreationStart(wal, startSegment, start, unit.get());
      };
      var dataForced = new AtomicBoolean();
      var directoryForced = new AtomicBoolean();
      var cleanWrites = new AtomicInteger();
      try (var marker = observeStartupCleanWrites(disk, () -> {
        assertEquals("only the full flush may clear the marker", OrderedStep.FULL, step);
        assertTrue("clean marker must follow the new file's data force", dataForced.get());
        assertTrue("clean marker must follow the release's directory force",
            IOUtils.isOsWindows() || directoryForced.get());
        cleanWrites.incrementAndGet();
      })) {
        // Hold the real page latch, not a WAL cut limit. A full flush skips this page
        // when it cannot take the shared latch to copy the contents.
        var firstDirectoryForced = new AtomicBoolean();
        var stamp = page.acquireExclusiveLock();
        try (var directory = observeCloseDirectory(() -> false, unwritten, () -> {
          unwritten.run();
          firstDirectoryForced.set(true);
        })) {
          unwritten.run();
          runStep(storage, rotationStep == null ? step : rotationStep);
          assertTrue("production must delete an older WAL segment", Files.notExists(oldSegment));
          unwritten.run();
          assertEquals(!IOUtils.isOsWindows(), firstDirectoryForced.get());
        } finally {
          page.releaseExclusiveLock(stamp);
        }

        if (doubleWriteTail == null) {
          // Drain the write without an explicit file flush. The release must force the data.
          cache.flushTillSegment(start.getSegment() + 1);
        } else {
          writePageZeroAndReclaimDoubleWriteTail(storage, fileId, start, dataPath, doubleWriteTail);
          dataForced.set(true);
        }
        assertTrue(Files.size(dataPath) >= cache.pageSize());
        var file = (AsyncFile) handles(cache).get(fileId);
        assertEquals("only the double-write append should have forced the data",
            doubleWriteTail == null, file.needsSynchronizationOnClose());
        assertCreationStart(wal, startSegment, start, unit.get());
        assertPersistedDirty(disk);
        assertForcesBeforeCreationCut(storage, step, file, startSegment, start, unit.get(),
            dataForced, directoryForced);
        assertEquals("the full flush must write both clean marker copies",
            step == OrderedStep.FULL ? 2 : 0, cleanWrites.get());
      }
    });
  }

  private static void writePageZeroAndReclaimDoubleWriteTail(AbstractStorage storage, long fileId,
      LogSequenceNumber start, Path dataPath, Path tail) throws Exception {
    var disk = (DiskStorage) storage;
    var cache = (WOWCache) storage.getWriteCache();
    var log = field(WOWCache.class, "doubleWriteLog").get(cache);
    var channel = (FileChannel) field(DoubleWriteLogGL.class, "currentFile").get(log);
    assertTrue("the partial step must rotate the nonempty segment", Files.exists(tail));
    assertEquals("the new double-write segment must still be empty", 0, channel.size());
    var order = new CopyOnWriteArrayList<String>();
    try (var probe = new CloseProbe(storage)) {
      probe.observeInventory(fileId, -1, order, dataPath);
      cache.flushTillSegment(start.getSegment() + 1);
      assertTrue(order.toString(), order.indexOf("new-write") >= 0
          && order.indexOf("new-force") > order.indexOf("new-write"));
    }
    assertTrue("the append must reclaim the tail", Files.notExists(tail));
    // The append reclaims the old segment without replacing the active double-write segment.
    assertSame("the append must not rotate again", channel,
        field(DoubleWriteLogGL.class, "currentFile").get(log));
    assertTrue(channel.size() > 0);
  }

  private static AutoCloseable observeStartupCleanWrites(DiskStorage disk, IoAction onClean)
      throws ReflectiveOperationException {
    var metadata = field(DiskStorage.class, "startupMetadata").get(disk);
    var member = field(StorageStartupMetadata.class, "channel");
    var main = (FileChannel) member.get(metadata);
    var backup = disk.getStoragePath().resolve("dirty.flb");
    var backupOptions = new OpenOption[] {StandardOpenOption.READ, StandardOpenOption.CREATE_NEW,
        StandardOpenOption.WRITE, StandardOpenOption.SYNC};
    // Use a default answer so installation does not invoke the real CREATE_NEW open.
    var channels = mockStatic(FileChannel.class, call -> {
      var args = call.getRawArguments();
      if (call.getMethod().getName().equals("open") && args.length == 2
          && backup.equals(args[0]) && args[1] instanceof OpenOption[] options
          && Arrays.equals(backupOptions, options)) {
        return observeCleanWrites((FileChannel) call.callRealMethod(), onClean);
      }
      return call.callRealMethod();
    });
    var installed = false;
    try {
      member.set(metadata, observeCleanWrites(main, onClean));
      installed = true;
      return () -> {
        try {
          member.set(metadata, main);
        } finally {
          channels.close();
        }
      };
    } finally {
      if (!installed) {
        channels.close();
      }
    }
  }

  private static FileChannel observeCleanWrites(FileChannel channel, IoAction onClean) {
    return mock(FileChannel.class, call -> {
      var method = call.getMethod().getName();
      if (method.equals("implCloseChannel")) {
        channel.close();
        return null;
      }
      if (method.equals("write") && call.getArguments().length == 2
          && call.getArgument(1) instanceof Long offset) {
        ByteBuffer source = call.getArgument(0);
        long marker = 12 - offset;
        // Check the actual write count in case a short write does not reach the marker.
        boolean clean = marker >= 0 && marker < source.remaining()
            && source.get(source.position() + (int) marker) == 0;
        int written = (int) delegatesTo(channel).answer(call);
        if (clean && written > marker) {
          onClean.run();
        }
        return written;
      }
      return delegatesTo(channel).answer(call);
    });
  }

  private static Path walSegmentPath(DiskStorage disk, long segment) {
    return disk.getStoragePath().resolve(ContextConfiguration.WAL_DEFAULT_NAME
        + "." + segment + ".wal");
  }

  private static void assertCreationStart(WriteAheadLog wal, Path segment, LogSequenceNumber start,
      long unit) throws IOException {
    // The file check fails even if wal.read could still serve a buffered record.
    assertTrue("missing physical WAL segment " + segment, Files.isRegularFile(segment));
    var records = wal.read(start, 1);
    assertEquals(1, records.size());
    assertTrue(records.getFirst() instanceof AtomicUnitStartRecord);
    var record = (AtomicUnitStartRecord) records.getFirst();
    assertEquals(start, record.getLsn());
    assertEquals(unit, record.getOperationUnitId());
  }

  private static void assertForcesBeforeCreationCut(AbstractStorage storage, OrderedStep step,
      AsyncFile file, Path startSegment, LogSequenceNumber start, long unit,
      AtomicBoolean dataForced, AtomicBoolean directoryForced) throws Exception {
    var disk = (DiskStorage) storage;
    var wal = storage.writeAheadLog;
    IoAction stillProtected = () -> {
      assertCreationStart(wal, startSegment, start, unit);
      assertPersistedDirty(disk);
    };
    var channelField = field(AsyncFile.class, "fileChannel");
    var channel = (AsynchronousFileChannel) channelField.get(file);
    channelField.set(file, mock(AsynchronousFileChannel.class, call -> {
      if (call.getMethod().getName().equals("force")) {
        stillProtected.run();
        var result = delegatesTo(channel).answer(call);
        dataForced.set(true);
        return result;
      }
      return delegatesTo(channel).answer(call);
    }));
    try (var directory = observeCloseDirectory(() -> false, () -> {
      assertTrue("directory force must follow the new file's data force", dataForced.get());
      stillProtected.run();
    }, () -> {
      stillProtected.run();
      directoryForced.set(true);
    })) {
      runStep(storage, step);
      assertTrue("the new file must have been forced", dataForced.get());
      assertEquals(!IOUtils.isOsWindows(), directoryForced.get());
      assertTrue("production must delete the creating segment", Files.notExists(startSegment));
      assertTrue(wal.read(start, 1).isEmpty());
      assertEquals(step == OrderedStep.FULL ? 0 : 1, disk.readStartupMetadataForTesting()[12]);
    } finally {
      channelField.set(file, channel);
    }
  }

  /** Fuzzy checkpoint rotates a small DWL segment. The next durable append reclaims it. */
  @Test
  public void fuzzyMakesBelowLimitDwlSegmentReclaimable() throws Exception {
    assertBelowLimitDwlSegmentReclaimed(OrderedStep.FUZZY);
  }

  /** WAL vacuum rotates a small DWL segment. The next durable append reclaims it. */
  @Test
  public void vacuumMakesBelowLimitDwlSegmentReclaimable() throws Exception {
    assertBelowLimitDwlSegmentReclaimed(OrderedStep.VACUUM);
  }

  private void assertBelowLimitDwlSegmentReclaimed(OrderedStep step) throws Exception {
    withLayout31(storage -> {
      var cache = (WOWCache) storage.getWriteCache();
      var id = addCheckpointPage(storage, false);
      cache.flush(id);
      var dwl = (DoubleWriteLogGL) field(WOWCache.class, "doubleWriteLog").get(cache);
      var currentSegment = field(DoubleWriteLogGL.class, "currentSegment");
      var segment = currentSegment.getLong(dwl);
      var currentPath = DoubleWriteLogGL.class.getDeclaredMethod("createLogFilePath");
      currentPath.setAccessible(true);
      var oldPath = (Path) currentPath.invoke(dwl);
      var limit = field(DoubleWriteLogGL.class, "maxSegSize").getLong(dwl);
      var size = Files.size(oldPath);
      assertTrue("The current segment must be nonempty and smaller than the limit",
          size > 0 && size < limit);

      var wal = storage.getWALInstance();
      var oldBegin = wal.begin();
      newWalSegment(wal);
      runMaintenance(storage, step);
      assertTrue(wal.begin().compareTo(oldBegin) > 0);
      assertEquals(segment + 1, currentSegment.getLong(dwl));
      assertTrue("Checkpoint rotation leaves the old segment as a tail", Files.exists(oldPath));

      storage.getAtomicOperationsManager().executeInsideAtomicOperation(operation -> {
        try (var page = operation.loadPageForWrite(id, 0, 1, true)) {
          new CollectionPage(page).appendRecord(operation.getCommitTs(), PAYLOAD, -1,
              IntSets.EMPTY_SET);
        }
      });
      cache.flush(id);
      assertEquals("The append does not reach the size limit", segment + 1,
          currentSegment.getLong(dwl));
      assertTrue(Files.size((Path) currentPath.invoke(dwl)) > 0);
      assertTrue("The next durable append reclaims the old tail", Files.notExists(oldPath));
    });
  }

  /** A drop after WAL confirmation leaves the checkpoint responsible for the hidden file. */
  @Test
  public void forcesHiddenFileBeforeCutWhenDropFollowsWalConfirmation() throws Exception {
    assertHiddenFileRelease(HiddenFileOutcome.FORCE);
  }

  /** A covered drop leaves the hidden file to deferred deletion without a competing pin. */
  @Test
  public void coveredHiddenDropRemainsWithDeferredDeletion() throws Exception {
    assertHiddenFileRelease(HiddenFileOutcome.COVERED_DROP);
  }

  /** A failed hidden file force records on the writer before it releases the handle. */
  @Test
  public void failedHiddenFileForceStopsAdmissionBeforeHandleRelease() throws Exception {
    assertHiddenFileRelease(HiddenFileOutcome.FORCE_FAILURE);
  }

  /** A missing required hidden handle blocks the cut without stopping writes or a retry. */
  @Test
  public void missingHiddenCheckpointHandleBlocksReleaseWithoutRecording() throws Exception {
    assertHiddenFileRelease(HiddenFileOutcome.MISSING_HANDLE);
  }

  private enum HiddenFileOutcome {
    FORCE, COVERED_DROP, FORCE_FAILURE, MISSING_HANDLE
  }

  private void assertHiddenFileRelease(HiddenFileOutcome outcome) throws Exception {
    var coverDrop = outcome == HiddenFileOutcome.COVERED_DROP;
    var failForce = outcome == HiddenFileOutcome.FORCE_FAILURE;
    var missingHandle = outcome == HiddenFileOutcome.MISSING_HANDLE;
    withLayout31(storage -> {
      var cache = (WOWCache) storage.getWriteCache();
      var wal = storage.getWALInstance();
      newWalSegment(wal);
      var creatingSegment = wal.activeSegment();
      var id = addCheckpointPage(storage, false);
      cache.flush(id);
      var file = (AsyncFile) handles(cache).get(id);
      var path = ((DiskStorage) storage).getStoragePath().resolve(cache.nativeFileNameById(id));
      rewritePageBatch(file, cache);
      assertTrue(file.needsSynchronizationOnClose());
      newWalSegment(wal);
      var operations = storage.getAtomicOperationsManager();
      var dropEnd = new AtomicReference<LogSequenceNumber>();
      if (coverDrop) {
        operations.executeInsideAtomicOperation(op -> op.deleteFile(id));
        dropEnd.set(wal.end());
      }

      var events = new CopyOnWriteArrayList<String>();
      var confirmingThread = Thread.currentThread();
      var channelField = field(AsyncFile.class, "fileChannel");
      var channel = channelField.get(file);
      var begin = wal.begin();
      var injected = new IOException("Injected hidden data force failure");
      var failedForce = new AtomicBoolean();
      var missedAcquisition = new AtomicBoolean();
      var originalHandles = handles(cache);
      var handlesField = field(WOWCache.class, "files");
      if (failForce || missingHandle) {
        handlesField.set(cache, mock(ClosableLinkedContainer.class, invocation -> {
          if (missingHandle && invocation.getMethod().getName().equals("acquire")
              && invocation.getArgument(0).equals(id) && Thread.currentThread() != confirmingThread
              && dropEnd.get() != null) {
            missedAcquisition.set(true);
            return null;
          }
          if (invocation.getMethod().getName().equals("release")
              && failedForce.compareAndSet(true, false)) {
            var recorded = storage.error.get();
            var result = delegatesTo(originalHandles).answer(invocation);
            assertNotNull(recorded);
            assertSame(injected, recorded.getCause());
            return result;
          }
          return delegatesTo(originalHandles).answer(invocation);
        }));
      }
      channelField.set(file, mock(AsynchronousFileChannel.class, invocation -> {
        if (invocation.getMethod().getName().equals("force")) {
          assertNotSame("A hidden handle is forced only by the writer",
              confirmingThread, Thread.currentThread());
          events.add("hidden-force");
          if (failForce) {
            failedForce.set(true);
            throw injected;
          }
        }
        return delegatesTo(channel).answer(invocation);
      }));
      storage.writeAheadLog = mock(WriteAheadLog.class, invocation -> {
        var result = delegatesTo(wal).answer(invocation);
        switch (invocation.getMethod().getName()) {
          case "getFlushedLsn" -> {
            var confirmed = (LogSequenceNumber) result;
            if (!coverDrop) {
              operations.executeInsideAtomicOperation(op -> op.deleteFile(id));
              dropEnd.set(wal.end());
              assertTrue(confirmed.compareTo(dropEnd.get()) < 0);
            } else {
              assertTrue(confirmed.compareTo(dropEnd.get()) >= 0);
            }
            assertFalse(cache.files().containsValue(id));
            assertTrue(Files.exists(path));
          }
          case "cutAllSegmentsSmallerThan" -> {
            assertEquals(true, result);
            events.add("cut");
          }
          default -> {
          }
        }
        return result;
      });
      try {
        if (failForce) {
          var failure = assertThrows(RuntimeException.class, storage::makeFuzzyCheckpoint);
          assertCause(failure, injected);
          assertTrue(hasCause(failure, WOWCache.CheckpointDataForceException.class));
          assertEquals(List.of("hidden-force"), events);
          assertEquals(begin, wal.begin());
          assertTrue(storage.isDirty());
          assertTrue(file.needsSynchronizationOnClose());
          assertFalse("The failing handle must be released", failedForce.get());
          assertAdmissionStopped(storage, injected);
        } else if (missingHandle) {
          var failure = assertThrows(StorageException.class, storage::makeFuzzyCheckpoint);
          assertTrue(failure.getMessage().contains("has no handle for the checkpoint data pass"));
          assertTrue(missedAcquisition.get());
          assertTrue(events.isEmpty());
          assertEquals(begin, wal.begin());
          assertTrue(storage.isDirty());
          assertNull(storage.error.get());
        } else {
          storage.makeFuzzyCheckpoint();
          assertEquals(coverDrop ? List.of("cut") : List.of("hidden-force", "cut"), events);
          assertTrue(wal.begin().getSegment() > creatingSegment);
          assertTrue(Files.exists(path));
          assertSame(file, handles(cache).get(id));
          assertNull(field(WOWCache.class, "flushError").get(cache));
        }
      } finally {
        storage.writeAheadLog = wal;
        channelField.set(file, channel);
        handlesField.set(cache, originalHandles);
      }
      if (failForce) {
        wal.flush();
        var record = storage.error.get();
        assertCause(assertThrows(StorageException.class, storage::makeFuzzyCheckpoint), record);
        cache.flush();
        assertEquals(begin, wal.begin());
        assertTrue("The now covered drop must stay hidden", Files.exists(path));
        assertSame(file, handles(cache).get(id));
        return;
      }
      if (missingHandle) {
        assertWritable(storage);
        storage.makeFuzzyCheckpoint();
        assertTrue(wal.begin().getSegment() > creatingSegment);
      }
      wal.flush();
      cache.flush();
      assertTrue(Files.notExists(path));
      assertNull(handles(cache).get(id));
      assertNull(field(WOWCache.class, "flushError").get(cache));
    });
  }

  /** A stopped cache cannot authorize either a cut or a clean marker. */
  @Test
  public void stoppedCacheBlocksCheckpointReleaseWithoutReportingForceFailure() throws Exception {
    assertUnavailableCacheDoesNotRecord("stopFlush", "Write cache flush has stopped");
  }

  /** The ordered pass aborts when the cache has closed, without stopping admission. */
  @Test
  public void closedCacheBlocksCheckpointReleaseWithoutReportingForceFailure() throws Exception {
    assertUnavailableCacheDoesNotRecord("closed", "closed");
  }

  private void assertUnavailableCacheDoesNotRecord(String flag, String message) throws Exception {
    withLayout31(storage -> {
      var cache = (WOWCache) storage.getWriteCache();
      var wal = storage.getWALInstance();
      var begin = wal.begin();
      newWalSegment(wal);
      storage.makeStorageDirty();
      var unavailable = field(WOWCache.class, flag);
      // Full-flush preparation can encounter a closed cache before the ordered pass.
      var steps = flag.equals("closed")
          ? List.of(OrderedStep.FUZZY) : List.of(OrderedStep.FUZZY, OrderedStep.FULL);
      for (var step : steps) {
        unavailable.setBoolean(cache, true);
        try {
          var failure = assertThrows(StorageException.class, () -> runStep(storage, step));
          assertTrue(failure.getMessage().contains(message));
          assertFalse(hasCause(failure, AbstractStorage.OrderedCheckpointForceException.class));
          assertEquals(begin, wal.begin());
          assertTrue(storage.isDirty());
        } finally {
          unavailable.setBoolean(cache, false);
        }
        assertWritable(storage);
      }
    });
  }

  /** An interrupted wait drains the accepted writer task before it unlocks the inventory. */
  @Test(timeout = 90_000)
  public void interruptedHiddenCheckpointWaitDrainsTaskAndBlocksRelease() throws Exception {
    assertHiddenCheckpointWaitBlocksRelease(HiddenWaitOutcome.INTERRUPTED);
  }

  /** The accepted writer records its failed force even after the full-flush wait is interrupted. */
  @Test(timeout = 90_000)
  public void interruptedHiddenCheckpointWaitStillRecordsWriterForceFailure() throws Exception {
    assertHiddenCheckpointWaitBlocksRelease(HiddenWaitOutcome.INTERRUPTED_WITH_FORCE_FAILURE);
  }

  /** Rejection of only the hidden data pass blocks both releases without a force failure. */
  @Test(timeout = 90_000)
  public void rejectedHiddenCheckpointSubmissionBlocksRelease() throws Exception {
    assertHiddenCheckpointWaitBlocksRelease(HiddenWaitOutcome.REJECTED);
  }

  private enum HiddenWaitOutcome {
    INTERRUPTED, INTERRUPTED_WITH_FORCE_FAILURE, REJECTED
  }

  private void assertHiddenCheckpointWaitBlocksRelease(HiddenWaitOutcome outcome) throws Exception {
    var reject = outcome == HiddenWaitOutcome.REJECTED;
    var failForce = outcome == HiddenWaitOutcome.INTERRUPTED_WITH_FORCE_FAILURE;
    withLayout31(storage -> {
      var cache = (WOWCache) storage.getWriteCache();
      var wal = storage.writeAheadLog;
      var id = addCheckpointPage(storage, false);
      cache.flush(id);
      newWalSegment(wal);
      var begin = wal.begin();
      var beforeDrop = wal.getFlushedLsn();
      storage.getAtomicOperationsManager().executeInsideAtomicOperation(op -> op.deleteFile(id));
      assertTrue(wal.end().compareTo(beforeDrop) > 0);
      assertTrue(storage.isDirty());
      var originalHandles = handles(cache);
      var file = (AsyncFile) originalHandles.get(id);
      assertNotNull(file);
      var channelField = field(AsyncFile.class, "fileChannel");
      var channel = channelField.get(file);
      var handlesField = field(WOWCache.class, "files");
      if (failForce) {
        rewritePageBatch(file, cache);
        assertTrue(file.needsSynchronizationOnClose());
      }

      var preflightDone = new AtomicBoolean();
      var armed = new AtomicBoolean();
      var checkpointThread = new AtomicReference<Thread>();
      var submissions = new AtomicLong();
      var cuts = new AtomicLong();
      var waiting = new CountDownLatch(1);
      var waitingAgain = new CountDownLatch(1);
      var parked = new CountDownLatch(1);
      var resume = new CountDownLatch(1);
      var taskFinished = new AtomicBoolean();
      var unlockedBeforeTaskFinished = new AtomicBoolean();
      var rejection = new RejectedExecutionException("Reject only the hidden checkpoint pass");
      var injected = new IOException("Injected hidden force failure after interrupted wait");
      var failedForces = new AtomicLong();
      var releasedAfterFailure = new AtomicBoolean();
      var recordedAtRelease = new AtomicReference<Throwable>();
      if (failForce) {
        channelField.set(file, mock(AsynchronousFileChannel.class, invocation -> {
          if (invocation.getMethod().getName().equals("force") && waitingAgain.getCount() == 0) {
            failedForces.incrementAndGet();
            throw injected;
          }
          return delegatesTo(channel).answer(invocation);
        }));
        handlesField.set(cache, mock(ClosableLinkedContainer.class, invocation -> {
          if (invocation.getMethod().getName().equals("release") && failedForces.get() != 0
              && invocation.<ClosableEntry<Long, File>>getArgument(0).get() == file) {
            recordedAtRelease.set(storage.error.get());
            releasedAfterFailure.set(true);
          }
          return delegatesTo(originalHandles).answer(invocation);
        }));
      }
      var engine = YouTrackDBEnginesManager.instance();
      var writer = engine.getWowCacheFlushExecutor();
      var observedWriter = mock(ScheduledThreadPoolExecutorWithLogging.class, invocation -> {
        if (!invocation.getMethod().getName().equals("submit")) {
          return delegatesTo(writer).answer(invocation);
        }
        assertEquals(1, submissions.incrementAndGet());
        if (reject) {
          throw rejection;
        }
        var task = invocation.<Callable<?>>getArgument(0);
        var accepted = writer.submit(() -> {
          parked.countDown();
          await(resume, "release the accepted hidden checkpoint task");
          try {
            return task.call();
          } finally {
            taskFinished.set(true);
          }
        });
        return mock(Future.class, get -> {
          if (get.getMethod().getName().equals("get")) {
            if (waiting.getCount() == 0) {
              waitingAgain.countDown();
            } else {
              waiting.countDown();
            }
          }
          return delegatesTo(accepted).answer(get);
        });
      });
      var observedEngine = mock(YouTrackDBEnginesManager.class, invocation -> {
        if (armed.get() && invocation.getMethod().getName().equals("getWowCacheFlushExecutor")) {
          return observedWriter;
        }
        return delegatesTo(engine).answer(invocation);
      });
      var lockField = field(WOWCache.class, "filesLock");
      var lock = lockField.get(cache);
      var observedLock = mock(ReadersWriterSpinLock.class, invocation -> {
        if (Thread.currentThread() == checkpointThread.get() && submissions.get() != 0
            && invocation.getMethod().getName().equals("releaseReadLock")) {
          unlockedBeforeTaskFinished.set(!taskFinished.get());
        }
        return delegatesTo(lock).answer(invocation);
      });
      var cacheWal = field(WOWCache.class, "writeAheadLog");
      lockField.set(cache, observedLock);
      // Keep the real hidden entry through full-flush preparation. The ordered step still
      // confirms the real forced position through the storage's write-ahead log.
      cacheWal.set(cache,
          mock(WriteAheadLog.class,
              invocation -> invocation.getMethod().getName().equals("getFlushedLsn")
                  ? beforeDrop : delegatesTo(wal).answer(invocation)));
      storage.writeAheadLog = mock(WriteAheadLog.class, invocation -> {
        var result = delegatesTo(wal).answer(invocation);
        switch (invocation.getMethod().getName()) {
          case "preflightCut" -> {
            assertTrue(((WriteAheadLog.CutPreflight) result).removesSegments());
            preflightDone.set(true);
          }
          case "end" -> {
            // Give the ordered step a WAL limit before the drop without skipping the real flush.
            if (failForce && preflightDone.get()) {
              return beforeDrop;
            }
          }
          case "getFlushedLsn" -> {
            armed.set(true);
            if (failForce) {
              assertTrue(((LogSequenceNumber) result).compareTo(beforeDrop) >= 0);
              return beforeDrop;
            }
          }
          case "cutAllSegmentsSmallerThan" -> cuts.incrementAndGet();
          default -> {
          }
        }
        return result;
      });
      try (var worker = Executors.newSingleThreadExecutor()) {
        var checkpoint = worker.submit(() -> {
          checkpointThread.set(Thread.currentThread());
          try (var managers = mockStatic(YouTrackDBEnginesManager.class, CALLS_REAL_METHODS)) {
            managers.when(YouTrackDBEnginesManager::instance).thenReturn(observedEngine);
            return captureWorkerResult(storage::synch);
          }
        });
        try {
          if (!reject) {
            await(parked, "writer must reach the hidden checkpoint task");
            await(waiting, "checkpoint must wait for the accepted task");
            checkpointThread.get().interrupt();
            await(waitingAgain, "checkpoint must resume waiting after interruption");
          }
        } finally {
          resume.countDown();
        }
        var result = checkpoint.get(30, TimeUnit.SECONDS);
        assertEquals(1, submissions.get());
        if (reject) {
          assertSame(rejection, result.failure());
        } else {
          assertTrue(hasCause(result.failure(), InterruptedException.class));
          assertTrue(result.interrupted());
          assertTrue(taskFinished.get());
          assertFalse("The inventory must stay locked until the writer task finishes",
              unlockedBeforeTaskFinished.get());
        }
        assertFalse(hasCause(result.failure(), WOWCache.CheckpointDataForceException.class));
        assertFalse(
            hasCause(result.failure(), AbstractStorage.OrderedCheckpointForceException.class));
        assertEquals(0, cuts.get());
        assertEquals(begin, wal.begin());
        assertTrue(storage.isDirty());
      } finally {
        storage.writeAheadLog = wal;
        cacheWal.set(cache, wal);
        lockField.set(cache, lock);
        channelField.set(file, channel);
        handlesField.set(cache, originalHandles);
      }
      if (failForce) {
        assertEquals(1, failedForces.get());
        assertTrue(releasedAfterFailure.get());
        assertNotNull("The failure must be recorded before handle release",
            recordedAtRelease.get());
        assertSame(storage.error.get(), recordedAtRelease.get());
        assertAdmissionStopped(storage, injected);
        assertCause(assertThrows(StorageException.class, storage::makeFuzzyCheckpoint),
            recordedAtRelease.get());
        assertEquals(begin, wal.begin());
        assertSame("The covered file must remain hidden after the accepted task failed",
            file, handles(cache).get(id));
      } else {
        assertWritable(storage);
        newWalSegment(wal);
        storage.makeFuzzyCheckpoint();
        assertTrue("An aborted wait or submission must not stop a later cut",
            wal.begin().compareTo(begin) > 0);
        cache.flush();
        assertNull("The covered drop must be released after a transient exit",
            handles(cache).get(id));
      }
    });
  }

  /** Both tracker outcomes skip the step force on Windows. NO_SAVE honors fsync off. */
  @Test
  public void directoryPolicyAppliesToSavedAndNoSave() throws Exception {
    for (var windows : List.of(false, true)) {
      assertCheckpointTrace(OrderedStep.FUZZY, StorageFormat.LAYOUT_31, windows, true, true,
          "none");
    }
    assertCheckpointTrace(OrderedStep.FUZZY, StorageFormat.LAYOUT_31, true, true, false, "none");
    assertCheckpointTrace(OrderedStep.FUZZY, StorageFormat.LAYOUT_31, false, false, true, "none");
  }

  /** Tracker cleanup can force the directory but cannot authorize a cut or clean marker. */
  @Test
  public void cleanupDirectoryForceCannotAuthorizeRelease() throws Exception {
    assertCheckpointTrace(OrderedStep.FULL, StorageFormat.LAYOUT_31, false, true, false,
        "failed-publication");
  }

  /** Failure of the explicit directory force retains WAL and leaves the marker dirty. */
  @Test
  public void explicitDirectoryForceFailurePreventsCutAndCleanMarker() throws Exception {
    assertCheckpointTrace(OrderedStep.FULL, StorageFormat.LAYOUT_31, false, true, true,
        "failed-explicit-force");
  }

  /** Neither the save nor the no-save branch can unwind a failed directory force unrecorded. */
  @Test
  public void directoryForceStopsAdmissionBeforeClosingItsChannel() throws Exception {
    for (var step : OrderedStep.values()) {
      assertCheckpointTrace(step, StorageFormat.LAYOUT_31, false, true, true,
          "failed-explicit-force");
      assertCheckpointTrace(step, StorageFormat.LAYOUT_31, false, true, false,
          "failed-save-force");
    }
  }

  /** A tracker write error and a failed force during invalidation do not stop writes. */
  @Test
  public void trackerWriteAndCleanupForceFailuresDoNotStopAdmission() throws Exception {
    assertCheckpointTrace(OrderedStep.FULL, StorageFormat.LAYOUT_31, false, true, false,
        "failed-write");
    assertCheckpointTrace(OrderedStep.FULL, StorageFormat.LAYOUT_31, false, true, false,
        "failed-cleanup-force");
  }

  /** A missing or one-record-short confirmation cannot force data or cut WAL. */
  @Test
  public void unconfirmedWalRetainsRecoveryRecords() throws Exception {
    for (var confirmation : List.of("null", "short")) {
      assertCheckpointTrace(OrderedStep.FUZZY, StorageFormat.LAYOUT_31, false, true, false,
          confirmation);
      assertCheckpointTrace(OrderedStep.VACUUM, StorageFormat.LAYOUT_31, false, true, false,
          confirmation);
      assertCheckpointTrace(OrderedStep.FULL, StorageFormat.LAYOUT_31, false, true, false,
          confirmation);
    }
  }

  /** A clamped boundary adds no ordered forces unless full flush can publish a clean marker. */
  @Test
  public void clampedCutSkipsForcesButStillProtectsFullFlushMarker() throws Exception {
    for (var step : OrderedStep.values()) {
      assertCheckpointTrace(step, StorageFormat.LAYOUT_31, false, true, false, "clamp");
    }
  }

  /** Layout 29 keeps data-before-WAL maintenance and does not use ordered admission. */
  @Test
  public void legacyDiskDoesNotConfirmFlushedWalOrCheckRequiredForceRecord() throws Exception {
    assertCheckpointTrace(OrderedStep.FUZZY, StorageFormat.LAYOUT_29, false, true, false, "none");
  }

  /** The memory engine does not use ordered checkpoint or admission even with layout 31. */
  @Test
  public void memoryDoesNotConfirmFlushedWalOrCheckRequiredForceRecord() throws Exception {
    try (var manager = (YouTrackDBImpl) YourTracks.instance(root.toString());
        var format = StorageBirthTestSupport.selectBirthFormat(manager, "memory",
            StorageFormat.LAYOUT_31)) {
      manager.create("memory", DatabaseType.MEMORY, "admin", "admin", "admin");
      try (var session = manager.open("memory", "admin", "admin")) {
        var storage = (AbstractStorage) session.getStorage();
        assertEquals(StorageFormat.LAYOUT_31, storage.getStorageFormat());
        assertThrows(UnsupportedOperationException.class, storage.getWALInstance()::getFlushedLsn);
        storage.synch();
        storage.runWALVacuum();
        assertAdmissionIgnoresOrdinaryError(storage);
        assertAdmissionIgnoresRequiredForceRecord(storage);
      }
    }
  }

  private static void assertAdmissionIgnoresOrdinaryError(AbstractStorage storage)
      throws IOException {
    assertWritable(storage);
    var ordinaryError = new IllegalStateException("Ordinary storage error");
    storage.moveToErrorStateIfNeeded(ordinaryError);
    assertSame(ordinaryError, storage.error.get());
    assertEquals(1, (int) storage.getAtomicOperationsManager()
        .calculateInsideAtomicOperation(operation -> 1));
  }

  private static void assertAdmissionIgnoresRequiredForceRecord(AbstractStorage storage)
      throws IOException {
    var record = new AbstractStorage.OrderedCheckpointForceException(
        new IOException("Required-force record for the engine control"));
    storage.recordRequiredForceFailure(record);
    try {
      assertSame(record, storage.error.get());
      assertEquals(1, (int) storage.getAtomicOperationsManager()
          .calculateInsideAtomicOperation(operation -> 1));
    } finally {
      storage.error.set(null);
    }
  }

  private void assertCheckpointTrace(OrderedStep step, StorageFormat format, boolean windows,
      boolean fsync, boolean noSave, String condition) throws Exception {
    var database = "order" + Long.toUnsignedString(System.nanoTime());
    try (
        var manager =
            (YouTrackDBImpl) YourTracks.instance(root.toString(), checkpointConfig(fsync));
        var selection = StorageBirthTestSupport.selectBirthFormat(manager, database, format)) {
      manager.create(database, DatabaseType.DISK, "admin", "admin", "admin");
      try (var session = manager.open(database, "admin", "admin")) {
        var storage = (AbstractStorage) session.getStorage();
        var cache = (WOWCache) storage.getWriteCache();
        cache.pauseBackgroundFlush();
        storage.synch();
        var wal = storage.writeAheadLog;
        storage.makeStorageDirty();
        var oldBegin = wal.begin();
        wal.appendNewSegment();
        wal.log(new EmptyWALRecord());
        wal.log(new EmptyWALRecord());
        wal.flush();
        if (noSave) {
          var coverage = wal.begin(wal.activeSegment());
          if (step == OrderedStep.FULL) {
            coverage = new LogSequenceNumber(coverage.getSegment() + 1, coverage.getPosition());
          }
          seedCheckpointCoverage((DiskStorage) storage, coverage);
        }

        var events = new CopyOnWriteArrayList<String>();
        var directory = ((DiskStorage) storage).getStoragePath().toAbsolutePath();
        var dwl = (DoubleWriteLogGL) field(WOWCache.class, "doubleWriteLog").get(cache);
        var dwlChannel = (FileChannel) field(DoubleWriteLogGL.class, "currentFile").get(dwl);
        assertTrue("The DWL segment must contain real page writes", dwlChannel.size() > 0);
        var directoryForce = field(DoubleWriteLogGL.class, "directoryForce");
        var realDirectoryForce = directoryForce.get(dwl);
        var tracedDirectoryForce = mock(directoryForce.getType(), invocation -> {
          assertEquals(directory, invocation.getArgument(0));
          events.add("dwl-directory");
          return delegatesTo(realDirectoryForce).answer(invocation);
        });
        var metadata = field(DiskStorage.class, "startupMetadata").get(storage);
        var metadataChannel = field(StorageStartupMetadata.class, "channel");
        var main = (FileChannel) metadataChannel.get(metadata);
        var tracedMain = mock(FileChannel.class, invocation -> {
          var result = delegatesTo(main).answer(invocation);
          if (invocation.getMethod().getName().equals("write")) {
            events.add(storage.isDirty() ? "dirty-metadata-write" : "metadata-write");
          }
          return result;
        });

        var file = dataFile(cache);
        var fileChannel = field(AsyncFile.class, "fileChannel");
        var channel = (AsynchronousFileChannel) fileChannel.get(file);
        var observedChannel = mock(AsynchronousFileChannel.class, invocation -> {
          var result = delegatesTo(channel).answer(invocation);
          if (invocation.getMethod().getName().equals("force")) {
            events.add("data");
          }
          return result;
        });
        var expectedEnd = new AtomicReference<LogSequenceNumber>();
        var predecessor = new AtomicReference<LogSequenceNumber>();
        var observedWal = mock(WriteAheadLog.class, invocation -> {
          var method = invocation.getMethod().getName();
          if (method.equals("preflightCut")) {
            events.add("limit");
            if (step == OrderedStep.FULL && !condition.equals("clamp")) {
              // Complete a batch after the preparatory pass. The ordered pass must still force it.
              rewritePageBatch(file, cache);
            }
            if (condition.equals("clamp")) {
              expectedEnd.set(wal.end());
              return wal.preflightCut(oldBegin.getSegment());
            }
            var limit = delegatesTo(wal).answer(invocation);
            if (condition.equals("short")) {
              // Append inside preflight so sampling WAL end before it cannot satisfy the test.
              predecessor.set(wal.log(new EmptyWALRecord()));
              var end = wal.log(new EmptyWALRecord());
              assertEquals(end.getSegment(), predecessor.get().getSegment());
              assertTrue(predecessor.get().compareTo(end) < 0);
              expectedEnd.set(end);
            } else {
              expectedEnd.set(wal.end());
            }
            return limit;
          }
          var result = delegatesTo(wal).answer(invocation);
          if (method.equals("flush")) {
            events.add("wal");
          } else if (method.equals("getFlushedLsn")) {
            events.add("confirm");
            return switch (condition) {
              case "null" -> null;
              case "short" -> predecessor.get();
              default -> {
                assertTrue(((LogSequenceNumber) result).compareTo(expectedEnd.get()) >= 0);
                yield result;
              }
            };
          } else if (method.equals("cutAllSegmentsSmallerThan")) {
            assertEquals(true, result);
            events.add("cut");
          }
          return result;
        });
        var cacheWalField = field(WOWCache.class, "writeAheadLog");
        var cacheWal = (WriteAheadLog) cacheWalField.get(cache);
        cacheWalField.set(cache, mock(WriteAheadLog.class, invocation -> {
          var result = delegatesTo(cacheWal).answer(invocation);
          if (invocation.getMethod().getName().equals("flush")) {
            events.add("cache-wal");
          }
          return result;
        }));
        fileChannel.set(file, observedChannel);
        storage.writeAheadLog = observedWal;
        if (format == StorageFormat.LAYOUT_31) {
          directoryForce.set(dwl, tracedDirectoryForce);
          metadataChannel.set(metadata, tracedMain);
        }
        var directoryFailure = new IOException("Injected directory force failure");
        var failedDirectoryClosed = new AtomicBoolean();
        var failures = List.of("null", "short", "failed-publication", "failed-explicit-force",
            "failed-save-force", "failed-write", "failed-cleanup-force");
        try (var filesystem = ChangedPageTrackerCheckpointTest.observeFilesystem(invocation -> {
          return switch (invocation.getMethod().getName()) {
            case "windows" -> windows;
            case "write" -> {
              trackerEvent(format, events, "tracker-write");
              if (condition.equals("failed-write")) {
                throw new IOException("Injected tracker write failure");
              }
              yield invocation.callRealMethod();
            }
            case "windowsMove" -> {
              trackerEvent(format, events, "tracker-move");
              Files.move(invocation.getArgument(0), invocation.getArgument(1),
                  StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
              yield null;
            }
            case "move" -> {
              if (invocation.getMethod().getParameterCount() == 2) {
                trackerEvent(format, events, "tracker-move");
              }
              if (condition.equals("failed-publication")
                  || condition.equals("failed-cleanup-force")) {
                throw new IOException("Injected tracker move failure");
              }
              yield invocation.callRealMethod();
            }
            case "forceFolder" -> {
              if (invocation.getArguments().length == 2 && invocation.getArgument(1) == null) {
                // The null recorder delegates to the one-argument force observed below.
                yield invocation.callRealMethod();
              }
              assertEquals(directory, invocation.getArgument(0));
              assertTrue("Directory force must precede clearing the marker", storage.isDirty());
              if (condition.equals("failed-explicit-force")
                  || condition.equals("failed-save-force")
                      && invocation.getMethod().getParameterCount() == 2
                  || condition.equals("failed-cleanup-force")) {
                yield invocation.callRealMethod();
              }
              if (!IOUtils.isOsWindows()) {
                invocation.callRealMethod();
              }
              events.add("directory");
              yield null;
            }
            case "openFolder" -> {
              var cleanup = condition.equals("failed-cleanup-force");
              var failOnce = condition.equals("failed-save-force")
                  || condition.equals("failed-explicit-force");
              if (!cleanup && (!failOnce || failedDirectoryClosed.get())) {
                yield invocation.callRealMethod();
              }
              yield mock(FileChannel.class, channelCall -> {
                switch (channelCall.getMethod().getName()) {
                  case "force" -> {
                    events.add("directory-failed");
                    throw directoryFailure;
                  }
                  case "close", "implCloseChannel" -> {
                    failedDirectoryClosed.set(true);
                    if (cleanup) {
                      assertNull(storage.error.get());
                    } else {
                      assertSame(directoryFailure, storage.error.get().getCause());
                    }
                  }
                  default -> {
                  }
                }
                return null;
              });
            }
            default -> invocation.callRealMethod();
          };
        })) {
          if (step != OrderedStep.FULL && fsync) {
            rewritePageBatch(file, cache);
          }
          Runnable run = switch (step) {
            case FUZZY -> storage::makeFuzzyCheckpoint;
            case VACUUM -> storage::runWALVacuum;
            case FULL -> storage::synch;
          };
          if (failures.contains(condition)) {
            var failure = assertThrows(RuntimeException.class, run::run);
            if (condition.equals("null") || condition.equals("short")) {
              assertTrue(hasCause(failure, AbstractStorage.OrderedCheckpointForceException.class));
            }
          } else {
            run.run();
          }
        } finally {
          directoryForce.set(dwl, realDirectoryForce);
          metadataChannel.set(metadata, main);
          fileChannel.set(file, channel);
          storage.writeAheadLog = wal;
          cacheWalField.set(cache, cacheWal);
          cache.resumeBackgroundFlush();
        }

        if (format == StorageFormat.LAYOUT_29) {
          assertEquals(List.of("data", "cache-wal", "limit", "directory", "cut"), events);
        } else {
          var expected = new ArrayList<String>();
          if (step == OrderedStep.FULL) {
            expected.addAll(List.of("wal", "cache-wal", "wal"));
          }
          expected.add("limit");
          if (condition.equals("none") || step == OrderedStep.FULL && condition.equals("clamp")) {
            expected.addAll(List.of("wal", "confirm"));
            // DWL rotation follows the real host policy, not the simulated tracker policy.
            if (step != OrderedStep.FULL && !IOUtils.isOsWindows()) {
              expected.add("dwl-directory");
            }
            if (fsync && !condition.equals("clamp")) {
              expected.add("data");
            }
            if (condition.equals("none") && !noSave) {
              expected.addAll(List.of("tracker-write", "tracker-move"));
            }
            if (fsync && !windows) {
              expected.add("directory");
            }
            if (condition.equals("none")) {
              expected.add("cut");
            }
            if (step == OrderedStep.FULL) {
              expected.add("metadata-write");
            }
          } else if (!condition.equals("clamp")) {
            expected.addAll(List.of("wal", "confirm"));
            if (condition.startsWith("failed-")) {
              if (step != OrderedStep.FULL && !IOUtils.isOsWindows()) {
                expected.add("dwl-directory");
              }
              expected.add("data");
              switch (condition) {
                case "failed-publication" ->
                    expected.addAll(List.of("tracker-write", "tracker-move", "directory"));
                case "failed-explicit-force" -> expected.add("directory-failed");
                case "failed-save-force" -> expected.addAll(
                    List.of("tracker-write", "tracker-move", "directory-failed", "directory"));
                case "failed-write" -> expected.addAll(List.of("tracker-write", "directory"));
                case "failed-cleanup-force" ->
                    expected.addAll(List.of("tracker-write", "tracker-move", "directory-failed"));
                default -> throw new AssertionError(condition);
              }
            }
          }
          assertEquals(expected, events);
        }
        assertEquals(step != OrderedStep.FULL || failures.contains(condition), storage.isDirty());
        if (condition.equals("none")) {
          assertTrue(wal.begin().compareTo(oldBegin) > 0);
          if (format == StorageFormat.LAYOUT_29) {
            assertAdmissionIgnoresOrdinaryError(storage);
            assertAdmissionIgnoresRequiredForceRecord(storage);
          }
        } else {
          assertEquals(oldBegin, wal.begin());
          switch (condition) {
            case "null", "short" -> assertAdmissionStopped(storage, null);
            case "failed-explicit-force", "failed-save-force" -> {
              assertTrue(failedDirectoryClosed.get());
              assertAdmissionStopped(storage, directoryFailure);
            }
            case "failed-cleanup-force" -> {
              assertTrue(failedDirectoryClosed.get());
              assertWritable(storage);
            }
            default -> assertWritable(storage);
          }
        }
      }
    }
  }

  private static AsyncFile dataFile(WOWCache cache) throws Exception {
    var handles = handles(cache);
    for (var id : cache.files().values()) {
      var file = handles.get(id);
      if (file instanceof AsyncFile async && file.isOpen()
          && file.getFileSize() >= cache.pageSize()) {
        return async;
      }
    }
    throw new AssertionError("No materialized data file");
  }

  @SuppressWarnings("unchecked")
  private static ClosableLinkedContainer<Long, File> handles(WOWCache cache) throws Exception {
    return (ClosableLinkedContainer<Long, File>) field(WOWCache.class, "files").get(cache);
  }

  private static void rewritePageBatch(AsyncFile file, WOWCache cache) throws Exception {
    var bytes = ByteBuffer.allocate(cache.pageSize());
    file.read(0, bytes, true);
    file.write(List.of(new RawPairLongObject<>(0, bytes))).await();
  }

  private static void trackerEvent(StorageFormat format, List<String> events, String event) {
    if (format == StorageFormat.LAYOUT_31) {
      events.add(event);
    }
  }

  private static java.lang.reflect.Field field(Class<?> type, String name)
      throws ReflectiveOperationException {
    var field = type.getDeclaredField(name);
    field.setAccessible(true);
    return field;
  }

  private static BaseConfiguration checkpointConfig(boolean fsync) {
    var config = new BaseConfiguration();
    config.setProperty(GlobalConfiguration.WAL_KEEP_SINGLE_SEGMENT.getKey(), false);
    config.setProperty(GlobalConfiguration.WAL_FUZZY_CHECKPOINT_INTERVAL.getKey(), 3600);
    config.setProperty(GlobalConfiguration.WAL_SEGMENTS_INTERVAL.getKey(), 3600);
    config.setProperty(GlobalConfiguration.STORAGE_CALL_FSYNC.getKey(), fsync);
    return config;
  }

  private static void seedCheckpointCoverage(DiskStorage storage, LogSequenceNumber coverage)
      throws Exception {
    var field = DiskStorage.class.getDeclaredField("changedPageTracker");
    field.setAccessible(true);
    var tracker = field.get(storage);
    var publisher = ChangedPageTrackerFile.class.getDeclaredMethod("save", Path.class,
        ChangedPageTracker.class, LogSequenceNumber.class);
    publisher.setAccessible(true);
    assertEquals("SAVED", publisher.invoke(null,
        storage.getStoragePath().resolve(ChangedPageTrackerFile.FILE_NAME), tracker, coverage)
        .toString());
  }

  /** Fuzzy cuts older WAL and retains the new file's transaction before admission. */
  @Test(timeout = 90_000)
  public void fuzzyCutsOlderWalWhileNewFileAwaitsAdmission() throws Exception {
    assertMaintenanceSkipsUnpublishedFile(OrderedStep.FUZZY, false);
  }

  /** A finalized drop cannot make the checkpoint wait for an unrelated first page write. */
  @Test(timeout = 90_000)
  public void fuzzyCutsWhileNewFileAwaitsAdmissionAfterFinalizedDrop() throws Exception {
    assertMaintenanceSkipsUnpublishedFile(OrderedStep.FUZZY, false, true);
  }

  /** Vacuum cuts older WAL and retains the new file's transaction before admission. */
  @Test(timeout = 90_000)
  public void vacuumCutsOlderWalWhileNewFileAwaitsAdmission() throws Exception {
    assertMaintenanceSkipsUnpublishedFile(OrderedStep.VACUUM, false);
  }

  /** Fuzzy retains the transaction while the admitted file has not published disk presence. */
  @Test(timeout = 90_000)
  public void fuzzyCutsOlderWalWhileAdmittedNewFileIsUnpublished() throws Exception {
    assertMaintenanceSkipsUnpublishedFile(OrderedStep.FUZZY, true);
  }

  /** Vacuum retains the transaction while the admitted file has not published disk presence. */
  @Test(timeout = 90_000)
  public void vacuumCutsOlderWalWhileAdmittedNewFileIsUnpublished() throws Exception {
    assertMaintenanceSkipsUnpublishedFile(OrderedStep.VACUUM, true);
  }

  private void assertMaintenanceSkipsUnpublishedFile(OrderedStep step, boolean parkAfterAdmission)
      throws Exception {
    assertMaintenanceSkipsUnpublishedFile(step, parkAfterAdmission, false);
  }

  private void assertMaintenanceSkipsUnpublishedFile(OrderedStep step, boolean parkAfterAdmission,
      boolean finalizeDrop) throws Exception {
    withLayout31(storage -> {
      var cache = (WOWCache) storage.getWriteCache();
      var wal = storage.writeAheadLog;
      if (finalizeDrop) {
        var dropped = addCheckpointPage(storage, false, 101);
        cache.flush(dropped);
        var path =
            ((DiskStorage) storage).getStoragePath().resolve(cache.nativeFileNameById(dropped));
        assertTrue(Files.exists(path));
        storage.getAtomicOperationsManager()
            .executeInsideAtomicOperation(op -> op.deleteFile(dropped));
        wal.flush();
        cache.flush();
        assertTrue(Files.notExists(path));
        assertNull(handles(cache).get(dropped));
      }
      var oldBegin = wal.begin();
      newWalSegment(wal);
      var creatingSegment = wal.activeSegment();
      assertTrue(creatingSegment > oldBegin.getSegment());
      var fileId = addCheckpointPage(storage, false);
      newWalSegment(wal);
      var original = handles(cache);
      var created = new AtomicReference<AsyncFile>();
      var parked = new CountDownLatch(1);
      var resume = new CountDownLatch(1);
      var stepProbes = new CopyOnWriteArrayList<String>();
      var observed = mock(ClosableLinkedContainer.class, invocation -> {
        var method = invocation.getMethod().getName();
        if (method.equals("add") && invocation.getArgument(0).equals(fileId)) {
          created.set(invocation.getArgument(1));
          if (parkAfterAdmission) {
            var result = delegatesTo(original).answer(invocation);
            parked.countDown();
            await(resume, "release writer after page-file admission");
            return result;
          }
          parked.countDown();
          await(resume, "release writer before page-file admission");
        } else if (parked.getCount() == 0 && resume.getCount() != 0
            && List.of("acquire", "tryAcquire", "get").contains(method)
            && invocation.getArgument(0).equals(fileId)) {
          stepProbes.add(method);
        }
        return delegatesTo(original).answer(invocation);
      });
      var handlesField = field(WOWCache.class, "files");
      handlesField.set(cache, observed);
      try (var workers = Executors.newSingleThreadExecutor()) {
        var writer = new AtomicReference<Future<?>>();
        storage.writeAheadLog = mock(WriteAheadLog.class, invocation -> {
          var result = delegatesTo(wal).answer(invocation);
          if (invocation.getMethod().getName().equals("preflightCut")) {
            assertTrue(((WriteAheadLog.CutPreflight) result).removesSegments());
            writer.set(workers.submit(() -> cache.flush(fileId)));
            await(parked, "writer must finish the header before checkpoint data sync");
          }
          return result;
        });
        try {
          runStep(storage, step);
          assertEquals(creatingSegment, wal.begin().getSegment());
          assertTrue(Files.exists(((DiskStorage) storage).getStoragePath().resolve(
              ContextConfiguration.WAL_DEFAULT_NAME + "." + creatingSegment + ".wal")));
          assertEquals(parkAfterAdmission, original.get(fileId) != null);
          assertTrue(created.get().needsSynchronizationOnClose());
          assertTrue(stepProbes.toString(), stepProbes.isEmpty());
        } finally {
          storage.writeAheadLog = wal;
          resume.countDown();
          if (writer.get() != null) {
            writer.get().get(30, TimeUnit.SECONDS);
          }
        }
      } finally {
        handlesField.set(cache, original);
      }

      var published = (AsyncFile) original.get(fileId);
      assertSame(created.get(), published);
      rewritePageBatch(published, cache);
      var events = new CopyOnWriteArrayList<String>();
      var channelField = field(AsyncFile.class, "fileChannel");
      var channel = channelField.get(published);
      channelField.set(published, observeForces(channel, () -> events.add("data")));
      storage.writeAheadLog = mock(WriteAheadLog.class, invocation -> {
        var result = delegatesTo(wal).answer(invocation);
        if (invocation.getMethod().getName().equals("cutAllSegmentsSmallerThan")
            && Boolean.TRUE.equals(result)) {
          events.add("cut");
        }
        return result;
      });
      try {
        runStep(storage, step);
        assertEquals(List.of("data", "cut"), events);
        assertFalse(published.needsSynchronizationOnClose());
        assertTrue(wal.begin().getSegment() > creatingSegment);
      } finally {
        storage.writeAheadLog = wal;
        channelField.set(published, channel);
      }
    });
  }

  /** A real WAL reader blocks cuts. A clean or protected marker adds no ordered forces. */
  @Test(timeout = 90_000)
  public void readerClampsAlreadyCleanAndProtectedFullFlushes() throws Exception {
    withLayout31(storage -> {
      var cache = (WOWCache) storage.getWriteCache();
      var id = addCheckpointPage(storage, false);
      storage.synch();
      var wal = storage.writeAheadLog;
      var first = wal.begin();
      newWalSegment(wal);
      assertFalse(storage.isDirty());
      var readerOpen = new CountDownLatch(1);
      var finishRead = new CountDownLatch(1);
      try (var workers = Executors.newSingleThreadExecutor()) {
        var reader = workers.submit(() -> {
          try (var files = mockStatic(WALFile.class, CALLS_REAL_METHODS)) {
            files.when(() -> WALFile.createReadWALFile(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyLong())).thenAnswer(invocation -> {
                  readerOpen.countDown();
                  await(finishRead, "release WAL reader");
                  return invocation.callRealMethod();
                });
            return wal.read(first, 1);
          }
        });
        try {
          await(readerOpen, "reader must hold the limit for the first segment");
          var events = new CopyOnWriteArrayList<String>();
          var handlesField = field(WOWCache.class, "files");
          var original = handles(cache);
          handlesField.set(cache, observeInventoryVisits(original, id, Thread.currentThread(),
              events));
          storage.writeAheadLog = mock(WriteAheadLog.class, invocation -> {
            var method = invocation.getMethod().getName();
            var result = delegatesTo(wal).answer(invocation);
            if (List.of("flush", "preflightCut", "getFlushedLsn", "cutAllSegmentsSmallerThan")
                .contains(method)) {
              events.add(method);
            }
            if (method.equals("preflightCut")) {
              assertFalse(((WriteAheadLog.CutPreflight) result).removesSegments());
            }
            return result;
          });
          var table = storage.atomicOperationsTable;
          try (var filesystem = ChangedPageTrackerCheckpointTest.observeFilesystem(invocation -> {
            events.add(invocation.getMethod().getName());
            return invocation.callRealMethod();
          })) {
            storage.synch();
            assertEquals(List.of("flush", "prep-visit", "flush", "preflightCut"), events);
            assertFalse(storage.isDirty());
            assertEquals(first, wal.begin());

            storage.makeStorageDirty();
            storage.atomicOperationsTable = mock(AtomicOperationsTable.class, delegatesTo(table));
            doAnswer(invocation -> first.getSegment()).when(storage.atomicOperationsTable)
                .getSegmentEarliestNotPersistedOperation();
            events.clear();
            storage.synch();
            assertEquals(List.of("flush", "prep-visit", "flush", "preflightCut"), events);
            assertTrue(storage.isDirty());
            assertTrue(((DiskStorage) storage).readStartupMetadataForTesting()[12] != 0);
            assertEquals(first, wal.begin());
          } finally {
            handlesField.set(cache, original);
            storage.atomicOperationsTable = table;
            storage.writeAheadLog = wal;
          }
        } finally {
          finishRead.countDown();
        }
        assertFalse(reader.get(30, TimeUnit.SECONDS).isEmpty());
      }
    });
  }

  /** Releasing steps skip an open non-durable file even when its completed writes are dirty. */
  @Test
  public void orderedPassNeverVisitsOrForcesNonDurableFiles() throws Exception {
    withLayout31(storage -> {
      var cache = (WOWCache) storage.getWriteCache();
      var id = addCheckpointPage(storage, true);
      cache.flush(id);
      var original = handles(cache);
      var file = (AsyncFile) original.get(id);
      var events = new CopyOnWriteArrayList<String>();
      var wal = storage.writeAheadLog;
      var channelField = field(AsyncFile.class, "fileChannel");
      var channel = channelField.get(file);
      var handlesField = field(WOWCache.class, "files");
      handlesField.set(cache, mock(ClosableLinkedContainer.class, invocation -> {
        if (invocation.getMethod().getName().equals("acquire")
            && invocation.getArgument(0).equals(id)) {
          events.add("visit");
        }
        return delegatesTo(original).answer(invocation);
      }));
      channelField.set(file, observeForces(channel, () -> events.add("force")));
      storage.writeAheadLog = mock(WriteAheadLog.class, invocation -> {
        var result = delegatesTo(wal).answer(invocation);
        var method = invocation.getMethod().getName();
        if (method.equals("getFlushedLsn")) {
          events.add("confirm");
        } else if (method.equals("cutAllSegmentsSmallerThan") && Boolean.TRUE.equals(result)) {
          events.add("cut");
        }
        return result;
      });
      try {
        for (var step : OrderedStep.values()) {
          events.clear();
          rewritePageBatch(file, cache);
          var begin = wal.begin();
          newWalSegment(wal);
          runStep(storage, step);
          assertTrue(wal.begin().compareTo(begin) > 0);
          assertTrue(file.isOpen());
          assertTrue(file.needsSynchronizationOnClose());
          var confirm = events.indexOf("confirm");
          var cut = events.indexOf("cut");
          assertTrue(events.toString(), confirm >= 0 && cut > confirm);
          var ordered = events.subList(confirm, cut);
          assertFalse(ordered.toString(), ordered.contains("force"));
          assertFalse(ordered.toString(), ordered.contains("visit"));
        }
      } finally {
        storage.writeAheadLog = wal;
        channelField.set(file, channel);
        handlesField.set(cache, original);
      }
    });
  }

  /** The pass reopens and forces an evicted dirty file and does not force a clean file it visits. */
  @Test
  public void orderedPassReopensEvictedDirtyFileAndDoesNotForceCleanFiles() throws Exception {
    withLayout31(storage -> {
      var cache = (WOWCache) storage.getWriteCache();
      var id = addCheckpointPage(storage, false);
      var cleanId = addCheckpointPage(storage, false, 101);
      storage.synch();
      var original = handles(cache);
      var dirty = (AsyncFile) original.get(id);
      var clean = (AsyncFile) original.get(cleanId);
      rewritePageBatch(dirty, cache);
      var evictionTarget =
          mock(File.class, invocation -> invocation.getMethod().getName().equals("isOpen"));
      var limited = new ClosableLinkedContainer<Long, File>(1);
      limited.add(id, dirty);
      var channelField = field(AsyncFile.class, "fileChannel");
      var channel = channelField.get(dirty);
      assertNotNull(channel);
      var failingChannel = mock(AsynchronousFileChannel.class, invocation -> {
        if (invocation.getMethod().getName().equals("force")) {
          throw new IOException("Set up a closed dirty handle before the checkpoint");
        }
        return delegatesTo(channel).answer(invocation);
      });
      channelField.set(dirty, failingChannel);
      try {
        limited.add(cleanId, evictionTarget);
        var pin = limited.acquire(cleanId);
        limited.release(pin);
        assertFalse(dirty.isOpen());
      } finally {
        if (channelField.get(dirty) == failingChannel) {
          channelField.set(dirty, channel);
        }
      }
      assertTrue(dirty.needsSynchronizationOnClose());

      var cleanChannel = channelField.get(clean);
      var cleanForces = new AtomicLong();
      channelField.set(clean, observeForces(cleanChannel, cleanForces::incrementAndGet));
      var visits = new ArrayList<Long>();
      Set<ClosableEntry<Long, File>> reopenedEntries =
          Collections.newSetFromMap(new IdentityHashMap<>());
      var handlesField = field(WOWCache.class, "files");
      handlesField.set(cache, mock(ClosableLinkedContainer.class, invocation -> {
        var method = invocation.getMethod().getName();
        if (method.equals("acquire")) {
          long key = invocation.getArgument(0);
          visits.add(key);
          if (key == id) {
            var entry = limited.acquire(id);
            reopenedEntries.add(entry);
            return entry;
          }
        } else if (method.equals("release")) {
          ClosableEntry<Long, File> entry = invocation.getArgument(0);
          if (reopenedEntries.remove(entry)) {
            limited.release(entry);
            return null;
          }
        }
        return delegatesTo(original).answer(invocation);
      }));
      try {
        cache.syncCheckpointDataFiles(false, storage.getWALInstance().getFlushedLsn(), failure -> {
          throw new AssertionError("Unexpected force failure", failure);
        });
        assertTrue(visits.containsAll(List.of(id, cleanId)));
        assertTrue(dirty.isOpen());
        assertFalse(dirty.needsSynchronizationOnClose());
        assertEquals(0, cleanForces.get());
      } finally {
        channelField.set(clean, cleanChannel);
        handlesField.set(cache, original);
        if (!dirty.isOpen()) {
          dirty.open();
        }
      }
    });
  }

  /** Every release succeeds after it deletes a file with completed, unforced writes. */
  @Test
  public void deletedDirtyFileDoesNotBlockLaterReleases() throws Exception {
    assertDeletedDirtyFileDoesNotBlockReleases(false);
  }

  /** Every release succeeds when the deleted dirty file's path was already absent. */
  @Test
  public void deletedDirtyFileWithMissingPathDoesNotBlockLaterReleases() throws Exception {
    Assume.assumeFalse(IOUtils.isOsWindows());
    assertDeletedDirtyFileDoesNotBlockReleases(true);
  }

  private void assertDeletedDirtyFileDoesNotBlockReleases(boolean missingPath) throws Exception {
    withLayout31(storage -> {
      var cache = (WOWCache) storage.getWriteCache();
      var wal = storage.writeAheadLog;
      for (var step : OrderedStep.values()) {
        var id = addCheckpointPage(storage, false, 100 + step.ordinal());
        cache.flush(id);
        var file = (AsyncFile) handles(cache).get(id);
        rewritePageBatch(file, cache);
        assertTrue(file.needsSynchronizationOnClose());
        if (missingPath) {
          Files.delete(((DiskStorage) storage).getStoragePath()
              .resolve(cache.nativeFileNameById(id)));
        }
        storage.getReadCache().deleteFile(id, cache);
        assertNull(handles(cache).get(id));
        cache.flush();
        var begin = wal.begin();
        newWalSegment(wal);
        if (step == OrderedStep.FULL) {
          storage.makeStorageDirty();
        }
        runStep(storage, step);
        assertTrue(wal.begin().compareTo(begin) > 0);
        if (step == OrderedStep.FULL) {
          assertFalse(storage.isDirty());
        }
      }
    });
  }

  /** A releasing full flush visits the clean file in both passes without forcing it. */
  @Test
  public void releasingFullFlushRunsExactlyTwoInventoryPasses() throws Exception {
    withLayout31(storage -> {
      var cache = (WOWCache) storage.getWriteCache();
      var id = addCheckpointPage(storage, false);
      storage.synch();
      storage.makeStorageDirty();
      var wal = storage.writeAheadLog;
      var begin = wal.begin();
      var original = handles(cache);
      var file = (AsyncFile) original.get(id);
      var channelField = field(AsyncFile.class, "fileChannel");
      var channel = channelField.get(file);
      var forces = new AtomicLong();
      var events = new CopyOnWriteArrayList<String>();
      var handlesField = field(WOWCache.class, "files");
      handlesField.set(cache, observeInventoryVisits(original, id, Thread.currentThread(), events));
      channelField.set(file, observeForces(channel, forces::incrementAndGet));
      storage.writeAheadLog = mock(WriteAheadLog.class, invocation -> {
        var result = delegatesTo(wal).answer(invocation);
        var method = invocation.getMethod().getName();
        if (List.of("flush", "preflightCut", "getFlushedLsn", "cutAllSegmentsSmallerThan")
            .contains(method)) {
          events.add(method);
        }
        return result;
      });
      try {
        storage.synch();
        assertEquals(List.of("flush", "prep-visit", "flush", "preflightCut", "flush",
            "getFlushedLsn", "visit", "cutAllSegmentsSmallerThan"), events);
        assertEquals(0, forces.get());
        assertFalse(storage.isDirty());
        assertTrue(wal.begin().compareTo(begin) > 0);
      } finally {
        storage.writeAheadLog = wal;
        channelField.set(file, channel);
        handlesField.set(cache, original);
      }
    });
  }

  /** An interrupted acquire, a missing handle and a failed reopen cannot release protection. */
  @Test
  public void handleAcquisitionErrorsAreNotForceFailures() throws Exception {
    for (var step : OrderedStep.values()) {
      for (var kind : HandleFailure.values()) {
        withLayout31(storage -> {
          var cache = (WOWCache) storage.getWriteCache();
          var id = prepareFailingRelease(storage, step);
          var wal = storage.writeAheadLog;
          var begin = wal.begin();
          var original = handles(cache);
          var stepThread = new AtomicReference<Thread>();
          var handlesField = field(WOWCache.class, "files");
          handlesField.set(cache, mock(ClosableLinkedContainer.class, invocation -> {
            if (Thread.currentThread() != stepThread.get()
                || !invocation.getMethod().getName().equals("acquire")
                || !invocation.getArgument(0).equals(id)) {
              return delegatesTo(original).answer(invocation);
            }
            return switch (kind) {
              case NO_HANDLE -> null;
              case REOPEN_FAILURE -> throw new StorageException(storage.getName(),
                  "Injected reopen failure");
              case INTERRUPT -> interruptedAcquire(original, id);
            };
          }));
          try {
            var result = runOnWorker(() -> {
              stepThread.set(Thread.currentThread());
              runStep(storage, step);
            });
            assertNotNull(result.failure());
            assertFalse(hasCause(result.failure(),
                AbstractStorage.OrderedCheckpointForceException.class));
            assertEquals(begin, wal.begin());
            if (step == OrderedStep.FULL) {
              assertTrue(storage.isDirty());
            }
            assertEquals(kind == HandleFailure.INTERRUPT, result.interrupted());
            assertWritable(storage);
            stepThread.set(null);
            runStep(storage, step);
            assertTrue(wal.begin().compareTo(begin) > 0);
          } finally {
            handlesField.set(cache, original);
          }
        });
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static ClosableEntry<Long, File> interruptedAcquire(
      ClosableLinkedContainer<Long, File> handles, long id) throws Exception {
    var openLatch = (AtomicReference<
        CountDownLatch>) field(ClosableLinkedContainer.class, "openLatch").get(handles);
    var latch = new CountDownLatch(1);
    assertTrue(openLatch.compareAndSet(null, latch));
    try {
      Thread.currentThread().interrupt();
      return handles.acquire(id);
    } finally {
      openLatch.compareAndSet(latch, null);
      latch.countDown();
    }
  }

  @Test
  public void shrinkForcesTruncationOnlyFileBeforeFullCheckpointReleasesProtection()
      throws Exception {
    withLayout31(storage -> assertTruncationCheckpoint((DiskStorage) storage, false, false));
  }

  @Test
  public void trimOnOpenForcesTruncationOnlyFileBeforeFullCheckpointReleasesProtection()
      throws Exception {
    withLayout31(storage -> assertTruncationCheckpoint((DiskStorage) storage, true, false));
  }

  @Test
  public void failedOrderedForceOfTruncationOnlyFileKeepsWalAndStopsWrites() throws Exception {
    withLayout31(storage -> assertTruncationCheckpoint((DiskStorage) storage, false, true));
  }

  private static void assertTruncationCheckpoint(DiskStorage disk, boolean trim, boolean failForce)
      throws Exception {
    AbstractStorage storage = disk;
    var cache = (WOWCache) storage.getWriteCache();
    var id = prepareFailingRelease(storage, OrderedStep.FULL);
    var wal = storage.writeAheadLog;
    var begin = wal.begin();
    var segments = segmentFiles(disk, ".wal");
    var file = (AsyncFile) handles(cache).get(id);
    var path = disk.getStoragePath().resolve(file.getName());
    assertEquals(cache.pageSize(), Files.size(path));

    var channelField = field(AsyncFile.class, "fileChannel");
    var realChannel = new AtomicReference<AsynchronousFileChannel>();
    var checkpointThread = Thread.currentThread();
    var injected = new IOException("Injected ordered force failure after truncation");
    var successfulForces = new AtomicLong();
    var preflights = new AtomicLong();

    storage.writeAheadLog = mock(WriteAheadLog.class, invocation -> {
      var result = delegatesTo(wal).answer(invocation);
      if (!invocation.getMethod().getName().equals("preflightCut")) {
        return result;
      }
      assertEquals(1, preflights.incrementAndGet());
      // The recorder-less preparation has finished. Start with no unforced file changes.
      assertFalse(file.needsSynchronizationOnClose());
      if (trim) {
        var container = handles(cache);
        assertTrue(container.close(id));
        assertFalse(file.isOpen());
        try (var appender = FileChannel.open(path, java.nio.file.StandardOpenOption.APPEND)) {
          assertEquals(1, appender.write(ByteBuffer.wrap(new byte[] {42})));
          appender.force(true);
        }
        assertEquals(cache.pageSize() + 1L, Files.size(path));
        var reopened = container.acquire(id);
        try {
          assertSame(file, reopened.get());
        } finally {
          container.release(reopened);
        }
      } else {
        assertTrue(cache.shrinkFile(id, 0));
      }
      assertEquals(trim ? cache.pageSize() : 0, Files.size(path));

      var channel = (AsynchronousFileChannel) channelField.get(file);
      assertNotNull(channel);
      realChannel.set(channel);
      channelField.set(file, mock(AsynchronousFileChannel.class, call -> {
        if (!call.getMethod().getName().equals("force")) {
          return delegatesTo(channel).answer(call);
        }
        // The ordered pass is on the checkpoint thread, not on the cache writer.
        assertSame(checkpointThread, Thread.currentThread());
        assertPersistedDirty(disk);
        assertEquals(begin, wal.begin());
        assertTrue(segmentFiles(disk, ".wal").containsAll(segments));
        if (failForce) {
          throw injected;
        }
        var forced = delegatesTo(channel).answer(call);
        successfulForces.incrementAndGet();
        return forced;
      }));
      return result;
    });
    try {
      if (failForce) {
        var failure = assertThrows(RuntimeException.class, storage::synch);
        assertCause(failure, injected);
        assertAdmissionStopped(storage, injected);
        assertPersistedDirty(disk);
        assertEquals(begin, wal.begin());
        assertTrue(segmentFiles(disk, ".wal").containsAll(segments));
      } else {
        storage.synch();
        assertEquals("The checkpoint must force the file changed only by truncation",
            1, successfulForces.get());
        assertEquals(0, disk.readStartupMetadataForTesting()[12]);
        assertTrue(wal.begin().compareTo(begin) > 0);
        assertFalse(segmentFiles(disk, ".wal").containsAll(segments));
      }
      assertEquals(1, preflights.get());
    } finally {
      storage.writeAheadLog = wal;
      if (realChannel.get() != null) {
        channelField.set(file, realChannel.get());
      }
    }
  }

  @Test
  public void shrinkDoesNotAddForceToLayout29FullCheckpoint() throws Exception {
    withDiskSession(StorageFormat.LAYOUT_29, session -> {
      var storage = (AbstractStorage) session.getStorage();
      var cache = (WOWCache) storage.getWriteCache();
      var id = prepareFailingRelease(storage, OrderedStep.FULL);
      var file = (AsyncFile) handles(cache).get(id);
      assertEquals(cache.pageSize(), file.getUnderlyingFileSize());
      assertFalse(file.needsSynchronizationOnClose());
      var forces = new AtomicLong();
      withDataForceFault(file, forces::incrementAndGet, () -> {
        assertTrue(cache.shrinkFile(id, 0));
        assertEquals(0, file.getUnderlyingFileSize());
        storage.synch();
        assertEquals("Layout 29 must not force the file changed only by truncation",
            0, forces.get());
        assertFalse(storage.isDirty());
      });
    });
  }

  /** A failed channel force stops admission and leaves its dirty file eligible for a retry. */
  @Test
  public void failedDataForceIsReportedAsForceFailureAndRetried() throws Exception {
    for (var step : OrderedStep.values()) {
      withLayout31(storage -> {
        var cache = (WOWCache) storage.getWriteCache();
        var id = prepareFailingRelease(storage, step);
        var wal = storage.writeAheadLog;
        var begin = wal.begin();
        var file = (AsyncFile) handles(cache).get(id);
        var channelField = field(AsyncFile.class, "fileChannel");
        var channel = channelField.get(file);
        var failing = new AtomicBoolean();
        var injected = new IOException("Injected data force failure");
        var failedForce = new AtomicBoolean();
        var original = handles(cache);
        var handlesField = field(WOWCache.class, "files");
        handlesField.set(cache, mock(ClosableLinkedContainer.class, invocation -> {
          if (invocation.getMethod().getName().equals("release")
              && failedForce.compareAndSet(true, false)) {
            var observedAtRelease = storage.error.get();
            var result = delegatesTo(original).answer(invocation);
            assertNotNull(observedAtRelease);
            assertSame(injected, observedAtRelease.getCause());
            return result;
          }
          return delegatesTo(original).answer(invocation);
        }));
        var attempts = new AtomicLong();
        channelField.set(file, mock(AsynchronousFileChannel.class, invocation -> {
          if (invocation.getMethod().getName().equals("force")) {
            attempts.incrementAndGet();
            if (failing.get()) {
              failedForce.set(true);
              throw injected;
            }
          }
          return delegatesTo(channel).answer(invocation);
        }));
        storage.writeAheadLog = mock(WriteAheadLog.class, invocation -> {
          var result = delegatesTo(wal).answer(invocation);
          if (invocation.getMethod().getName().equals("preflightCut")) {
            // Dirty the file after preparation so the ordered pass sees the force failure.
            rewritePageBatch(file, cache);
            failing.set(true);
          }
          return result;
        });
        try {
          var failure = assertThrows(RuntimeException.class, () -> runStep(storage, step));
          assertTrue(hasCause(failure, AbstractStorage.OrderedCheckpointForceException.class));
          assertEquals(begin, wal.begin());
          assertTrue(file.needsSynchronizationOnClose());
          assertFalse("the failing file handle must be released", failedForce.get());
          assertAdmissionStopped(storage, injected);
          failing.set(false);
          storage.writeAheadLog = wal;
          if (step == OrderedStep.FULL) {
            assertTrue(storage.isDirty());
            runStep(storage, step);
            assertEquals(begin, wal.begin());
            file.synch();
          } else {
            var retry = assertThrows(StorageException.class, () -> runStep(storage, step));
            assertCause(retry, storage.error.get());
            assertEquals(1, attempts.get());
            assertEquals(begin, wal.begin());
            file.synch();
          }
          assertFalse(file.needsSynchronizationOnClose());
        } finally {
          handlesField.set(cache, original);
          storage.writeAheadLog = wal;
          channelField.set(file, channel);
        }
      });
    }
  }

  /** Rejecting the ordered WAL submission records the rejection before either release. */
  @Test
  public void rejectedOrderedWalFlushSubmissionStopsAdmission() throws Exception {
    withLayout31(storage -> {
      prepareFailingRelease(storage, OrderedStep.FULL);
      newWalSegment(storage.writeAheadLog);
      var wal = storage.writeAheadLog;
      var begin = wal.begin();
      var preflightDone = new AtomicBoolean();
      var submissions = new AtomicLong();
      var cuts = new AtomicLong();
      var rejection = new RejectedExecutionException("Reject ordered WAL flush submission");
      var engine = YouTrackDBEnginesManager.instance();
      var executor = engine.getWalFlushExecutor();
      var rejectingExecutor = mock(ScheduledThreadPoolExecutorWithLogging.class, invocation -> {
        if (invocation.getMethod().getName().equals("submit") && preflightDone.get()) {
          submissions.incrementAndGet();
          throw rejection;
        }
        return delegatesTo(executor).answer(invocation);
      });
      var observedEngine = mock(YouTrackDBEnginesManager.class, invocation -> {
        if (invocation.getMethod().getName().equals("getWalFlushExecutor")) {
          return rejectingExecutor;
        }
        return delegatesTo(engine).answer(invocation);
      });
      storage.writeAheadLog = mock(WriteAheadLog.class, invocation -> {
        var result = delegatesTo(wal).answer(invocation);
        switch (invocation.getMethod().getName()) {
          case "preflightCut" -> {
            assertTrue(((WriteAheadLog.CutPreflight) result).removesSegments());
            preflightDone.set(true);
          }
          case "cutAllSegmentsSmallerThan" -> cuts.incrementAndGet();
          default -> {
          }
        }
        return result;
      });
      try (var managers = mockStatic(YouTrackDBEnginesManager.class, CALLS_REAL_METHODS)) {
        managers.when(YouTrackDBEnginesManager::instance).thenReturn(observedEngine);
        var failure = assertThrows(RuntimeException.class, storage::synch);
        assertCause(failure, rejection);
        assertEquals(1, submissions.get());
        assertEquals(0, cuts.get());
        assertEquals(begin, wal.begin());
        assertTrue(storage.isDirty());
        assertAdmissionStopped(storage, rejection);
      } finally {
        storage.writeAheadLog = wal;
      }
    });
  }

  /** An interrupted WAL wait preserves the interrupt flag and an I/O failure has its own type. */
  @Test
  public void interruptedWalForceIsNotAForceFailureButFailedWalForceIs() throws Exception {
    for (var step : OrderedStep.values()) {
      for (var interrupted : List.of(false, true)) {
        withLayout31(storage -> {
          prepareFailingRelease(storage, step);
          var wal = storage.writeAheadLog;
          var begin = wal.begin();
          var armed = new AtomicBoolean();
          var injected = new IllegalStateException(
              new ExecutionException(new IOException("Injected WAL force failure")));
          storage.writeAheadLog = mock(WriteAheadLog.class, invocation -> {
            var method = invocation.getMethod().getName();
            if (method.equals("flush") && armed.get()) {
              if (interrupted) {
                throw new IllegalStateException(new InterruptedException("Injected WAL wait"));
              }
              throw injected;
            }
            var result = delegatesTo(wal).answer(invocation);
            if (method.equals("preflightCut")) {
              armed.set(true);
            }
            return result;
          });
          try {
            var result = runOnWorker(() -> runStep(storage, step));
            assertNotNull(result.failure());
            assertEquals(!interrupted, hasCause(result.failure(),
                AbstractStorage.OrderedCheckpointForceException.class));
            assertEquals(interrupted, result.interrupted());
            assertEquals(begin, wal.begin());
            if (interrupted) {
              assertWritable(storage);
            } else {
              assertAdmissionStopped(storage, injected);
            }
          } finally {
            storage.writeAheadLog = wal;
          }
        });
      }
    }
  }

  /** A cyclic WAL flush cause chain terminates, records the failure and stops admission. */
  @Test(timeout = 90_000)
  public void cyclicWalFlushFailureStopsAdmission() throws Exception {
    withLayout31(storage -> {
      prepareFailingRelease(storage, OrderedStep.FUZZY);
      var wal = storage.writeAheadLog;
      var begin = wal.begin();
      var injected = new IllegalStateException("Injected WAL flush failure");
      var cause = new IOException("Cyclic cause");
      injected.initCause(cause);
      cause.initCause(injected);
      storage.writeAheadLog = mock(WriteAheadLog.class, invocation -> {
        if (invocation.getMethod().getName().equals("flush")) {
          throw injected;
        }
        return delegatesTo(wal).answer(invocation);
      });
      try {
        var failure = assertThrows(RuntimeException.class, storage::makeFuzzyCheckpoint);
        assertSame(storage.error.get(), failure.getCause());
        assertEquals(begin, wal.begin());
        assertAdmissionStopped(storage, injected);
      } finally {
        storage.writeAheadLog = wal;
      }
    });
  }

  /** The real background task entry points record failure even without a foreground caller. */
  @Test(timeout = 90_000)
  public void timerAndSubmittedVacuumRecordFailedWalForce() throws Exception {
    var executor = YouTrackDBEnginesManager.instance().getFuzzyCheckpointExecutor();
    for (var step : List.of(OrderedStep.FUZZY, OrderedStep.VACUUM)) {
      withLayout31(storage -> {
        prepareFailingRelease(storage, step);
        var wal = storage.writeAheadLog;
        var begin = wal.begin();
        var injected = new IOException("Injected background WAL file force failure");
        var flushCaller = new AtomicReference<Thread>();
        storage.writeAheadLog = mock(WriteAheadLog.class, invocation -> {
          if (invocation.getMethod().getName().equals("flush")) {
            flushCaller.set(Thread.currentThread());
          }
          return delegatesTo(wal).answer(invocation);
        });
        try {
          withWalForceFault(wal, () -> {
            throw injected;
          }, () -> {
            if (step == OrderedStep.FUZZY) {
              executor.schedule(new PeriodicFuzzyCheckpoint((DiskStorage) storage), 0,
                  TimeUnit.SECONDS).get(30, TimeUnit.SECONDS);
            } else {
              storage.requestCheckpoint();
            }
            var worker = executor.submit(Thread::currentThread).get(30, TimeUnit.SECONDS);
            assertSame(worker, flushCaller.get());
            assertEquals(begin, wal.begin());
            assertAdmissionStoppedWithNestedCause(storage, injected);
          });
        } finally {
          storage.writeAheadLog = wal;
        }
      });
    }
  }

  /** A queued vacuum reports the first failure without forcing or stopping an admitted writer. */
  @Test(timeout = 90_000)
  public void firstFailureWinsWhileAnAdmittedWriteCompletes() throws Exception {
    withLayout31(storage -> {
      var id = prepareFailingRelease(storage, OrderedStep.FUZZY);
      var wal = storage.writeAheadLog;
      var begin = wal.begin();
      var firstFailure = new IOException("First failed WAL file force");
      var secondFailure = new AssertionError("Second failed WAL force");
      var enteredForce = new CountDownLatch(1);
      var failFirst = new CountDownLatch(1);
      var admitted = new CountDownLatch(1);
      var finishWriter = new CountDownLatch(1);
      var secondThread = new AtomicReference<Thread>();
      var attempts = new AtomicLong();
      var operations = storage.getAtomicOperationsManager();
      var orderedLock = (ReentrantLock) field(DiskStorage.class, "orderedCheckpointLock")
          .get(storage);
      storage.writeAheadLog = mock(WriteAheadLog.class, invocation -> {
        if (invocation.getMethod().getName().equals("flush")
            && attempts.getAndIncrement() != 0) {
          assertCause(storage.error.get(), firstFailure);
          throw secondFailure;
        }
        return delegatesTo(wal).answer(invocation);
      });
      operations.setBeforeTimestampActionForTesting(() -> {
        admitted.countDown();
        await(finishWriter, "resume the admitted writer");
      });
      try {
        withWalForceFault(wal, () -> {
          enteredForce.countDown();
          await(failFirst, "allow the first WAL force to fail");
          throw firstFailure;
        }, () -> {
          try (var workers = Executors.newFixedThreadPool(3)) {
            try {
              var writer = workers.submit(() -> {
                operations.executeInsideAtomicOperation(operation -> {
                  try (var page = operation.loadPageForWrite(id, 0, 1, true)) {
                    new CollectionPage(page).appendRecord(operation.getCommitTs(), PAYLOAD, -1,
                        IntSets.EMPTY_SET);
                  }
                });
                return null;
              });
              await(admitted, "writer must pass admission");
              var first = workers
                  .submit(() -> assertThrows(RuntimeException.class, storage::makeFuzzyCheckpoint));
              await(enteredForce, "first checkpoint must attempt the force");
              var second = workers.submit(() -> {
                secondThread.set(Thread.currentThread());
                return assertThrows(StorageException.class, storage::runWALVacuum);
              });
              var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
              while (secondThread.get() == null
                  || !orderedLock.hasQueuedThread(secondThread.get())) {
                assertTrue("vacuum must contend for the ordered step",
                    System.nanoTime() < deadline);
                Thread.sleep(1);
              }
              failFirst.countDown();
              assertCause(first.get(30, TimeUnit.SECONDS), firstFailure);
              assertCause(second.get(30, TimeUnit.SECONDS), storage.error.get());
              assertEquals(1, attempts.get());
              assertEquals(begin, wal.begin());
              var record = storage.error.get();
              assertCause(record, firstFailure);
              storage
                  .moveToErrorStateIfNeeded(new IllegalStateException("Unrelated storage error"));
              assertSame(record, storage.error.get());
              finishWriter.countDown();
              writer.get(30, TimeUnit.SECONDS);
            } finally {
              failFirst.countDown();
              finishWriter.countDown();
            }
          }
        });
      } finally {
        storage.writeAheadLog = wal;
      }
      assertAdmissionStoppedWithNestedCause(storage, firstFailure);
    });
  }

  /** Real failures reject every ordered release, including a full flush past its error check. */
  @Test(timeout = 120_000)
  public void recordedForceFailureRejectsAllOrderedReleases() throws Exception {
    for (var force : RequiredForce.values()) {
      if (force == RequiredForce.DIRECTORY && IOUtils.isOsWindows()) {
        continue;
      }
      withLayout31(storage -> assertOrderedReleasesRejected((DiskStorage) storage, force));
    }
  }

  private static void assertOrderedReleasesRejected(DiskStorage disk, RequiredForce force)
      throws Exception {
    var storage = (AbstractStorage) disk;
    var id = addCheckpointPage(storage, false);
    var cache = (WOWCache) storage.getWriteCache();
    var wal = storage.writeAheadLog;
    var atStep = new CountDownLatch(1);
    var resumeFull = new CountDownLatch(1);
    var forceAttempts = new AtomicLong();
    var preflights = new AtomicLong();
    storage.writeAheadLog = mock(WriteAheadLog.class, invocation -> {
      switch (invocation.getMethod().getName()) {
        case "flush" -> forceAttempts.incrementAndGet();
        case "preflightCut" -> preflights.incrementAndGet();
        default -> {
        }
      }
      return delegatesTo(wal).answer(invocation);
    });
    storage.setCheckpointFloorActionForTesting(ignored -> {
      atStep.countDown();
      await(resumeFull, "resume full flush after its preparation");
    });
    try (var worker = Executors.newSingleThreadExecutor()) {
      try {
        var full = worker.submit(() -> assertThrows(StorageException.class, storage::synch));
        await(atStep, "full flush must complete preparation before the failure");
        var begin = wal.begin();
        var segments = segmentFiles(disk, ".wal");
        var injected = new IOException("Required " + force + " force");
        switch (force) {
          case WAL -> withWalForceFault(wal, () -> {
            throw injected;
          }, () -> assertCause(
              assertThrows(RuntimeException.class, storage::makeFuzzyCheckpoint), injected));
          case DATA -> {
            var file = (AsyncFile) handles(cache).get(id);
            rewritePageBatch(file, cache);
            withDataForceFault(file, () -> {
              throw injected;
            }, () -> assertCause(
                assertThrows(RuntimeException.class, storage::makeFuzzyCheckpoint), injected));
          }
          case DIRECTORY -> {
            seedCheckpointCoverage(disk, wal.preflightCut(wal.activeSegment()).coverageLsn());
            withDirectoryForceFault(() -> {
              throw injected;
            }, () -> assertCause(
                assertThrows(RuntimeException.class, storage::makeFuzzyCheckpoint), injected));
          }
        }

        var record = storage.error.get();
        assertCause(record, injected);
        assertPersistedDirty(disk);
        var forcesBeforeRetry = forceAttempts.get();
        var preflightsBeforeRetry = preflights.get();
        resumeFull.countDown();
        assertCause(full.get(30, TimeUnit.SECONDS), record);
        assertCause(assertThrows(StorageException.class, storage::makeFuzzyCheckpoint), record);
        assertCause(assertThrows(StorageException.class, storage::runWALVacuum), record);
        assertTimerReportsRecord(disk, record);
        assertEquals(forcesBeforeRetry, forceAttempts.get());
        // Data and directory forces are after preflight, which no retry may reach.
        assertEquals(preflightsBeforeRetry, preflights.get());
        assertEquals(begin, wal.begin());
        assertEquals(segments, segmentFiles(disk, ".wal"));
        assertPersistedDirty(disk);
      } finally {
        resumeFull.countDown();
      }
    } finally {
      storage.clearCheckpointActionsForTesting();
      storage.writeAheadLog = wal;
    }
  }

  private static void assertTimerReportsRecord(DiskStorage disk, Throwable record)
      throws Exception {
    var logger = Logger.getLogger(PeriodicFuzzyCheckpoint.class.getName());
    var reported = new AtomicReference<Throwable>();
    var observer = new Handler() {
      @Override
      public void publish(LogRecord entry) {
        if (entry.getThrown() != null) {
          reported.set(entry.getThrown());
        }
      }

      @Override
      public void flush() {
      }

      @Override
      public void close() {
      }
    };
    logger.addHandler(observer);
    try {
      var timer = YouTrackDBEnginesManager.instance().getFuzzyCheckpointExecutor();
      timer.schedule(new PeriodicFuzzyCheckpoint(disk), 0, TimeUnit.SECONDS)
          .get(30, TimeUnit.SECONDS);
      assertTrue(reported.get() instanceof StorageException);
      assertCause(reported.get(), record);
    } finally {
      logger.removeHandler(observer);
    }
  }

  private static Set<Path> segmentFiles(DiskStorage disk, String extension) throws IOException {
    try (var paths = Files.list(disk.getStoragePath())) {
      return paths.filter(path -> path.toString().endsWith(extension)).collect(Collectors.toSet());
    }
  }

  private static void assertPersistedDirty(DiskStorage disk) throws IOException {
    assertTrue(((AbstractStorage) disk).isDirty());
    assertEquals(1, disk.readStartupMetadataForTesting()[12]);
  }

  private static void withDirectoryForceFault(IoAction fault, TestAction action) throws Exception {
    withDirectoryForceFault(fault, () -> {
    }, action);
  }

  private static void withDirectoryForceFault(IoAction fault, Runnable onClose, TestAction action)
      throws Exception {
    try (var ignored = ChangedPageTrackerCheckpointTest.observeFilesystem(invocation -> {
      return switch (invocation.getMethod().getName()) {
        case "openFolder" -> mock(FileChannel.class, channelCall -> {
          switch (channelCall.getMethod().getName()) {
            case "force" -> fault.run();
            case "close", "implCloseChannel" -> onClose.run();
            default -> {
            }
          }
          return null;
        });
        default -> invocation.callRealMethod();
      };
    })) {
      action.run();
    }
  }

  private enum RequiredForce {
    WAL, DATA, DIRECTORY
  }

  /** A writer rotates the double-write log and writes data while a failed step still owns its lock. */
  @Test(timeout = 90_000)
  public void writerRetainsTailWhileFailedStepFinishes() throws Exception {
    assumeFalse(IOUtils.isOsWindows());
    withLayout31(storage -> {
      var disk = (DiskStorage) storage;
      var cache = (WOWCache) storage.getWriteCache();
      var wal = storage.writeAheadLog;
      newWalSegment(wal);
      var first = addCheckpointPage(storage, false, 101);
      var second = addCheckpointPage(storage, false, 102);
      var third = addCheckpointPage(storage, false, 103);
      appendWitness(storage, second);
      appendWitness(storage, third);
      wal.flush();
      seedCheckpointCoverage(disk, wal.preflightCut(wal.activeSegment()).coverageLsn());
      var dwl = field(WOWCache.class, "doubleWriteLog").get(cache);
      field(DoubleWriteLogGL.class, "maxSegSize").setLong(dwl, 1);
      var directoryForce = new CountDownLatch(1);
      var publishFailure = new CountDownLatch(1);
      var channelClose = new CountDownLatch(1);
      var finishStep = new CountDownLatch(1);
      var injected = new IOException("Required directory force");
      try (var worker = Executors.newSingleThreadExecutor()) {
        try {
          var checkpoint = worker.submit(() -> {
            withDirectoryForceFault(() -> {
              directoryForce.countDown();
              await(publishFailure, "allow directory force to fail");
              throw injected;
            }, () -> {
              channelClose.countDown();
              await(finishStep, "allow failed step to release its lock");
            }, () -> assertCause(
                assertThrows(RuntimeException.class, storage::makeFuzzyCheckpoint), injected));
            return null;
          });
          await(directoryForce, "checkpoint must reach its final directory force");
          cache.flush(first);
          var before = segmentFiles(disk, DoubleWriteLogGL.EXTENSION);
          assertEquals(1, before.size());
          publishFailure.countDown();
          await(channelClose, "checkpoint must hold its lock after recording the failure");
          assertCause(storage.error.get(), injected);

          var inventory = handles(cache);
          var handlesField = field(WOWCache.class, "files");
          var visits = new CopyOnWriteArrayList<String>();
          var unrelatedId = cache.files().values().stream()
              .filter(id -> id != first && id != second && id != third)
              .filter(id -> inventory.get(id) instanceof AsyncFile file && file.isOpen())
              .findFirst().orElseThrow();
          handlesField.set(cache, observeInventoryVisits(inventory, unrelatedId,
              Thread.currentThread(), visits));
          try {
            cache.flush(second);
            assertFalse("The rotation must visit an unrelated file", visits.isEmpty());
            visits.clear();
            field(DoubleWriteLogGL.class, "maxSegSize").setLong(dwl, Long.MAX_VALUE);
            var rotated = segmentFiles(disk, DoubleWriteLogGL.EXTENSION);
            cache.flush(third);
            assertTrue("A batch below both limits must not repeat the file pass", visits.isEmpty());
            assertEquals(rotated, segmentFiles(disk, DoubleWriteLogGL.EXTENSION));
          } finally {
            handlesField.set(cache, inventory);
          }
          assertWrittenPayload(cache, second);
          assertWrittenPayload(cache, third);
          var after = segmentFiles(disk, DoubleWriteLogGL.EXTENSION);
          assertTrue(after.containsAll(before));
          assertEquals("The writer must rotate rather than skip its append", before.size() + 1,
              after.size());
          var data = (AsyncFile) handles(cache).get(second);
          assertNotNull(data);
          assertEquals(cache.pageSize(), data.getFileSize());
          assertFalse("The writer must synchronize its page before checking retention",
              data.needsSynchronizationOnClose());

          finishStep.countDown();
          checkpoint.get(30, TimeUnit.SECONDS);
        } finally {
          publishFailure.countDown();
          finishStep.countDown();
        }
      }
    });
  }

  /** A writer force retires the failed live file's pending pages but keeps its DWL tail. */
  @Test
  public void writerRetainsPhysicalSegmentAfterFailedLiveForce() throws Exception {
    withLayout31(storage -> {
      var disk = (DiskStorage) storage;
      var cache = (WOWCache) storage.getWriteCache();
      var wal = storage.writeAheadLog;
      newWalSegment(wal);
      var first = addCheckpointPage(storage, false, 101);
      var dwl = field(WOWCache.class, "doubleWriteLog").get(cache);
      field(DoubleWriteLogGL.class, "maxSegSize").setLong(dwl, Long.MAX_VALUE);
      var currentSegment = field(DoubleWriteLogGL.class, "currentSegment");
      var beforeRotation = currentSegment.getLong(dwl);
      var writer = YouTrackDBEnginesManager.instance().getWowCacheFlushExecutor();
      // An explicit file flush forces its file. Use the writer's batch path to leave it pending.
      var flushBatch = WOWCache.class.getDeclaredMethod(
          "flushWriteCacheFromMinLSN", long.class, long.class, int.class);
      flushBatch.setAccessible(true);
      var firstSegment = wal.activeSegment();
      wal.flush();
      writer.submit(() -> flushBatch.invoke(cache, firstSegment, firstSegment + 1, 100))
          .get(30, TimeUnit.SECONDS);
      var second = addCheckpointPage(storage, false, 102);
      var third = addCheckpointPage(storage, false, 103);
      appendWitness(storage, second);
      appendWitness(storage, third);
      var before = segmentFiles(disk, DoubleWriteLogGL.EXTENSION);
      assertEquals(1, before.size());
      var oldSegment = before.iterator().next();
      assertTrue(Files.size(oldSegment) > 0);
      var file = (AsyncFile) handles(cache).get(first);
      assertTrue(file.needsSynchronizationOnClose());
      var retention = field(WOWCache.class, "pageRetentionState").get(cache);
      var retainedSegments = retention.getClass().getDeclaredMethod("retainedSegments");
      retainedSegments.setAccessible(true);
      assertEquals(Set.of(beforeRotation),
          writer.submit(() -> retainedSegments.invoke(retention)).get(30, TimeUnit.SECONDS));

      var injected = new IOException("Required live page-file force");
      var stepThread = Thread.currentThread();
      withDataForceFault(file, () -> {
        assertSame(stepThread, Thread.currentThread());
        throw injected;
      }, () -> assertCause(
          assertThrows(RuntimeException.class, storage::makeFuzzyCheckpoint), injected));
      assertCause(storage.error.get(), injected);
      assertTrue(file.needsSynchronizationOnClose());
      assertEquals(beforeRotation + 1, currentSegment.getLong(dwl));
      assertEquals(Set.of(beforeRotation),
          writer.submit(() -> retainedSegments.invoke(retention)).get(30, TimeUnit.SECONDS));

      cache.flush(second);
      assertFalse("The writer must successfully force the first file",
          file.needsSynchronizationOnClose());
      assertEquals(Set.of(),
          writer.submit(() -> retainedSegments.invoke(retention)).get(30, TimeUnit.SECONDS));
      assertTrue("The old DWL segment must remain on disk after its last page retires",
          Files.exists(oldSegment));
      field(DoubleWriteLogGL.class, "maxSegSize").setLong(dwl, 1);
      cache.flush(third);
      assertEquals("The next writer append must rotate", beforeRotation + 2,
          currentSegment.getLong(dwl));
      assertTrue("The later writer rotation must also keep the old segment",
          Files.exists(oldSegment));
      assertWrittenPayload(cache, second);
      assertWrittenPayload(cache, third);
    });
  }

  private static long appendWitness(AbstractStorage storage, long id) throws IOException {
    return storage.getAtomicOperationsManager().calculateInsideAtomicOperation(operation -> {
      var timestamp = operation.getCommitTs();
      try (var entry = operation.loadPageForWrite(id, 0, 1, true)) {
        assertEquals(0, new CollectionPage(entry).appendRecord(
            timestamp, PAYLOAD, -1, IntSets.EMPTY_SET));
      }
      return timestamp;
    });
  }

  private static void assertWrittenPayload(WOWCache cache, long id) throws Exception {
    try (var pages = new PageEntryFixture(cache.pageSize(), 0)) {
      var entry = pages.acquireReader(id, 0);
      var bytes = entry.getCachePointer().getBuffer();
      ((AsyncFile) handles(cache).get(id)).read(0, bytes, true);
      bytes.clear();
      var page = new CollectionPage(entry);
      assertEquals(1, page.getRecordsCount());
      assertArrayEquals(PAYLOAD, page.getRecordBinaryValue(0, 0, PAYLOAD.length));
    }
  }

  /** An ordinary storage error permits checkpoint release and double-write log tail cleanup. */
  @Test
  public void ordinaryStorageErrorDoesNotRetainCheckpointOrWriterTail() throws Exception {
    withLayout31(storage -> {
      var disk = (DiskStorage) storage;
      var cache = (WOWCache) storage.getWriteCache();
      var wal = storage.writeAheadLog;
      newWalSegment(wal);
      var id = addCheckpointPage(storage, false);
      var begin = wal.begin();
      var ordinary = new IllegalStateException("Ordinary storage error");
      storage.moveToErrorStateIfNeeded(ordinary);
      assertSame(ordinary, storage.error.get());
      assertPersistedDirty(disk);
      storage.makeFuzzyCheckpoint();
      assertTrue(wal.begin().compareTo(begin) > 0);
      var afterFuzzy = wal.begin();
      newWalSegment(wal);
      storage.checkpointOrdered(wal.activeSegment(), false, true);
      assertTrue(wal.begin().compareTo(afterFuzzy) > 0);
      assertPersistedDirty(disk);
      var dwl = field(WOWCache.class, "doubleWriteLog").get(cache);
      field(DoubleWriteLogGL.class, "maxSegSize").setLong(dwl, 1);
      cache.flush(id);
      var before = segmentFiles(disk, DoubleWriteLogGL.EXTENSION);
      cache.flush(addCheckpointPage(storage, false, 101));
      var after = segmentFiles(disk, DoubleWriteLogGL.EXTENSION);
      assertEquals(1, after.size());
      assertFalse(before.isEmpty());
      assertTrue(Collections.disjoint(before, after));
      assertPersistedDirty(disk);
      storage.shutdown();
      assertEquals(AbstractStorage.STATUS.CLOSED, storage.getStatus());
      assertEquals(after, segmentFiles(disk, DoubleWriteLogGL.EXTENSION));
      assertEquals(1, Files.readAllBytes(disk.getStoragePath().resolve("dirty.fl"))[12]);
    });
  }

  @Test(timeout = 60_000)
  public void shutdownOrdersFinalForcesAfterTerminalPageCreationBeforeRecoveryRelease()
      throws Exception {
    assumeFalse(IOUtils.isOsWindows());
    assertShutdownForceOrder(false);
  }

  @Test(timeout = 60_000)
  public void windowsShutdownSkipsDirectoryForceButStillReleasesRecoveryProtection()
      throws Exception {
    assertShutdownForceOrder(true);
  }

  private void assertShutdownForceOrder(boolean windows) throws Exception {
    withLayout31(storage -> {
      var disk = (DiskStorage) storage;
      var cache = (WOWCache) storage.getWriteCache();
      var order = new CopyOnWriteArrayList<String>();
      var late = new AtomicBoolean();
      var id = addCheckpointPage(storage, false);
      var drop = addCheckpointPage(storage, false, 101);
      var nonDurable = addCheckpointPage(storage, true, 102);
      cache.flush();
      var dropPath = pagePath(disk, 101);
      var path = pagePath(disk, 105);
      var pending = new AtomicLong();
      var initiallyPresent = new AtomicBoolean();
      var hiddenOnDisk = new AtomicBoolean();
      var oldPageReady = new AtomicBoolean();
      var segmentsAtDirectory = new AtomicBoolean();
      var segmentsAtWalClose = new AtomicBoolean();
      var pendingPayload = new AtomicReference<byte[]>();
      var nonDurablePayload = new AtomicReference<byte[]>();
      var forceDuringRelease = new AtomicBoolean();
      var end = new AtomicReference<LogSequenceNumber>();
      var flushed = new AtomicReference<LogSequenceNumber>();
      var directoryChecks = (IoAction) () -> {
        segmentsAtDirectory.set(!segmentFiles(disk, DoubleWriteLogGL.EXTENSION).isEmpty());
        pendingPayload.set(readClosePayload(cache, pending.get(), path));
        nonDurablePayload.set(readClosePayload(cache, nonDurable, pagePath(disk, 102)));
        order.add("directory-enter");
      };
      try (var probe = new CloseProbe(storage);
          var directory = observeCloseDirectory(() -> windows && late.get(), () -> {
            if (late.get()) {
              directoryChecks.run();
            }
          }, () -> {
            if (late.get()) {
              order.add("directory-return");
            }
          })) {
        probe.observeCleanByte(order);
        probe.late(() -> {
          appendCloseWitness(storage, id);
          appendCloseWitness(storage, nonDurable);
          pending.set(addCheckpointPage(storage, false, 105));
          appendCloseWitness(storage, pending.get());
          initiallyPresent.set(Files.exists(path));
          // Rewrite the same page so an ordinary drop closer would try to force this handle.
          var toDrop = (AsyncFile) probe.files.get(drop);
          var pageBytes = ByteBuffer.allocate(cache.pageSize());
          toDrop.read(0, pageBytes, true);
          pageBytes.flip();
          toDrop.write(0, pageBytes);
          storage.getAtomicOperationsManager().executeInsideAtomicOperation(
              operation -> operation.deleteFile(drop));
          hiddenOnDisk.set(Files.exists(dropPath));
          probe.channel((AsyncFile) probe.files.get(drop), () -> order.add("dropped-force"),
              () -> {
              }, () -> {
              }, () -> {
              });
          probe.channel((AsyncFile) probe.files.get(id), () -> {
            oldPageReady.set(Files.size(path) >= cache.pageSize());
          }, () -> order.add("old-force"), () -> order.add("old-write"), () -> {
          });
          probe.channel((AsyncFile) probe.files.get(nonDurable), () -> {
            if (order.contains("directory-return")) {
              forceDuringRelease.set(true);
            }
          }, () -> order.add("non-durable-force"), () -> order.add("non-durable-write"), () -> {
          });
          probe.observeInventory(pending.get(), drop, order, dropPath);
          probe.observeDwl(order, null, () -> {
            if (windows || IOUtils.isOsWindows()) {
              pendingPayload.set(readClosePayload(cache, pending.get(), path));
              nonDurablePayload.set(readClosePayload(cache, nonDurable, pagePath(disk, 102)));
            }
          });
          probe.walChannel(() -> order.add("wal-force"), () -> {
            segmentsAtWalClose.set(!segmentFiles(disk, DoubleWriteLogGL.EXTENSION).isEmpty());
            order.add("wal-close");
          });
          probe.observeWal(end, flushed, order, false);
          disk.setBeforeFinalFloorActionForTesting(() -> order.add("before-floor"));
          late.set(true);
        });
        storage.shutdown();
        probe.assertSetup();
        boolean skipsDirectory = windows || IOUtils.isOsWindows();
        if (skipsDirectory) {
          assertFalse(order.contains("directory-enter"));
          assertFalse(order.contains("directory-return"));
        } else {
          assertBefore(order, "new-force", "directory-enter");
          assertBefore(order, "old-force", "directory-enter");
          assertBefore(order, "non-durable-force", "directory-enter");
          assertBefore(order, "unlink", "directory-enter");
          assertBefore(order, "directory-enter", "directory-return");
          assertBefore(order, "directory-return", "dwl-delete");
          assertTrue(segmentsAtDirectory.get());
        }
        assertArrayEquals(PAYLOAD, pendingPayload.get());
        assertArrayEquals(PAYLOAD, nonDurablePayload.get());
        assertFalse(initiallyPresent.get());
        assertTrue(hiddenOnDisk.get());
        assertTrue(oldPageReady.get());
        assertFalse(forceDuringRelease.get());
        assertFalse(segmentsAtWalClose.get());
        assertNotNull(end.get());
        assertNotNull(flushed.get());
        assertTrue(flushed.get().compareTo(end.get()) >= 0);
        assertBefore(order, "wal-force", "wal-flush-return");
        assertBefore(order, "wal-flush-return", "wal-position");
        assertBefore(order, "wal-position", "page-batch");
        assertBefore(order, "wal-position", "new-write");
        assertBefore(order, "new-write", "new-force");
        assertBefore(order, "new-force", "dwl-delete");
        assertBefore(order, "non-durable-force", "dwl-delete");
        assertBefore(order, "unlink", "dwl-delete");
        assertBefore(order, "dwl-delete", "dwl-deleted");
        assertBefore(order, "dwl-deleted", "wal-close");
        assertBefore(order, "wal-close", "before-floor");
        assertBefore(order, "dwl-delete-return", "wal-close-return");
        assertBefore(order, "wal-close-return", "clean-byte");
        assertBefore(order, "before-floor", "clean-byte");
        assertFalse(probe.segments.isEmpty());
        for (var event : List.of("wal-flush-return", "wal-position", "new-admission", "unlink",
            "old-force", "new-force", "non-durable-force", "dwl-delete-call", "dwl-delete-return",
            "wal-close-return", "before-floor", "clean-byte")) {
          assertFrequency(order, event, 1);
        }
        assertFrequency(order, "directory-enter", skipsDirectory ? 0 : 1);
        assertFrequency(order, "directory-return", skipsDirectory ? 0 : 1);
        var confirmation = order.indexOf("wal-position");
        var barrier = skipsDirectory
            ? Math.min(order.indexOf("new-force"),
                Math.min(order.indexOf("old-force"), order.indexOf("non-durable-force")))
            : order.indexOf("directory-enter");
        for (int i = 0; i < order.size(); i++) {
          var event = order.get(i);
          if (event.equals("page-batch") || event.endsWith("-write")) {
            assertTrue("Terminal write outside barrier interval: " + order,
                confirmation < i && i < barrier);
          }
        }
        assertFalse(order.contains("dwl-keep"));
        assertFalse(order.contains("dropped-force"));
        assertFalse(order.contains("ordinary-close"));
        assertFalse(Files.exists(dropPath));
        assertEquals(0, Files.readAllBytes(disk.getStoragePath().resolve("dirty.fl"))[12]);
      }
    });
  }

  @Test(timeout = 60_000)
  public void shortWalConfirmationDoesNotWriteOrCreateTerminalPages() throws Exception {
    withLayout31(storage -> {
      var disk = (DiskStorage) storage;
      var cache = (WOWCache) storage.getWriteCache();
      var id = addCheckpointPage(storage, false);
      cache.flush(id);
      var order = new CopyOnWriteArrayList<String>();
      var end = new AtomicReference<LogSequenceNumber>();
      var actual = new AtomicReference<LogSequenceNumber>();
      var late = new AtomicBoolean();
      try (var probe = new CloseProbe(storage)) {
        probe.late(() -> {
          appendCloseWitness(storage, id);
          var pending = addCheckpointPage(storage, false, 105);
          appendCloseWitness(storage, pending);
          late.set(Files.exists(pagePath(disk, 105)));
          probe.channel((AsyncFile) probe.files.get(id), () -> {
          }, () -> {
          },
              () -> order.add("old-write"), () -> {
              });
          probe.observeInventory(pending, -1, order, null);
          probe.observeWal(end, actual, order, true);
          probe.observeDwl(order, null);
        });
        assertThrows(StorageException.class, storage::shutdown);
        probe.assertSetup();
        assertNotNull(end.get());
        assertNotNull(actual.get());
        assertTrue(actual.get().compareTo(end.get()) >= 0);
        assertBefore(order, "wal-flush-return", "wal-position");
        assertNoTerminalWrites(order);
        assertFalse(late.get());
        assertFalse(Files.exists(pagePath(disk, 105)));
        probe.assertKept(order);
      }
    });
  }

  @Test(timeout = 60_000)
  public void interruptedWalConfirmationDrainsTheClosingStorageWithoutWritingPages()
      throws Exception {
    withLayout31(storage -> {
      var cache = (WOWCache) storage.getWriteCache();
      var read = (LockFreeReadCache) storage.readCache;
      var entries = closeReadEntries(read);
      var id = addCheckpointPage(storage, false);
      cache.flush(id);
      var wal = storage.writeAheadLog;
      var order = new CopyOnWriteArrayList<String>();
      var waiting = new CountDownLatch(1);
      var unblock = new CountDownLatch(1);
      var caller = new AtomicReference<Thread>();
      var entry = new AtomicReference<CacheEntry>();
      var interruptedWait = new AtomicReference<InterruptedException>();
      var interruptAtWalClose = new AtomicBoolean();
      var fixtureOwnsWalClose = new AtomicBoolean();
      try (var probe = new CloseProbe(storage)) {
        probe.observeCleanByte(order);
        probe.late(() -> {
          probe.watchUnwrittenPages(id, order);
          var loaded = read.loadForRead(id, 0, cache, true);
          entry.set(loaded);
          read.releaseFromRead(loaded);
          probe.replace(AbstractStorage.class, "readCache", storage,
              mock(LockFreeReadCache.class, call -> {
                var result = delegatesTo(read).answer(call);
                if (call.getMethod().getName().equals("drainAllEntries")) {
                  order.add(
                      Thread.currentThread() == caller.get() ? "drain-return" : "wrong-thread");
                }
                return result;
              }));
          probe.replace(AbstractStorage.class, "writeAheadLog", storage,
              mock(WriteAheadLog.class, call -> {
                switch (call.getMethod().getName()) {
                  case "flush" -> {
                    waiting.countDown();
                    try {
                      if (!unblock.await(10, TimeUnit.SECONDS)) {
                        throw new TimeoutException("Controller did not interrupt confirmation");
                      }
                    } catch (InterruptedException failure) {
                      interruptedWait.set(failure);
                      throw new IllegalStateException("Interrupted WAL wait", failure);
                    }
                    throw new IllegalStateException("Confirmation wait released without interrupt");
                  }
                  case "close" -> {
                    interruptAtWalClose.set(Thread.currentThread().isInterrupted());
                    // The fixture closes the real log without writing unconfirmed records.
                    return null;
                  }
                  default -> {
                    return delegatesTo(wal).answer(call);
                  }
                }
              }));
          fixtureOwnsWalClose.set(true);
        });
        try (var shutdown = Executors.newSingleThreadExecutor()) {
          var result = shutdown.submit(() -> {
            caller.set(Thread.currentThread());
            try {
              storage.shutdown();
              return null;
            } catch (StorageException failure) {
              return failure;
            }
          });
          try {
            awaitSetup(waiting, "enter final WAL confirmation");
            probe.assertSetup();
            assertNotNull(entry.get());
            assertSame(entry.get(), entries.get(id, 0));
            assertTrue(closeReadInventory(entries, cache).contains(entry.get()));
            caller.get().interrupt();
            var failure = result.get(10, TimeUnit.SECONDS);
            assertCacheCloseFailure(failure);
            assertEquals("Write-cache close was interrupted", failure.getCause().getMessage());
            assertCause(failure, interruptedWait.get());
            assertTrue(interruptAtWalClose.get());
            assertFrequency(order, "drain-return", 1);
            assertTrue(closeReadInventory(entries, cache).isEmpty());
            assertNoTerminalWrites(order);
            assertFalse(Files.exists(pagePath(probe.disk, 105)));
            assertFrequency(order, "dwl-delete-call", 0);
            assertFrequency(order, "clean-byte", 0);
            assertFalse(storage.hasRecordedForceFailure());
            assertEquals(AbstractStorage.STATUS.CLOSED, storage.getStatus());
            assertEquals(1,
                Files.readAllBytes(probe.disk.getStoragePath().resolve("dirty.fl"))[12]);
          } finally {
            unblock.countDown();
            result.get(10, TimeUnit.SECONDS);
          }
        } catch (TimeoutException failure) {
          probe.assertSetup();
          throw failure;
        } finally {
          if (fixtureOwnsWalClose.get() && storage.getStatus() == AbstractStorage.STATUS.CLOSED) {
            try {
              disposeResidualClosePages(read, cache);
            } finally {
              try {
                probe.releaseInterruptedCache();
              } finally {
                wal.close(false);
              }
            }
          }
        }
      }
    });
  }

  @Test(timeout = 60_000)
  public void rejectedDirtyPinLeavesSharedWriterFreeBeforeTheHolderReleases() throws Exception {
    withLayout31(storage -> {
      var cache = (WOWCache) storage.getWriteCache();
      var read = (LockFreeReadCache) storage.readCache;
      var entries = closeReadEntries(read);
      var writer = YouTrackDBEnginesManager.instance().getWowCacheFlushExecutor();
      var id = addCheckpointPage(storage, false);
      cache.flush(id);
      var order = new CopyOnWriteArrayList<String>();
      var pinned = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      var entry = new AtomicReference<CacheEntry>();
      var holder = new AtomicReference<Future<?>>();
      try (var probe = new CloseProbe(storage)) {
        Throwable outcome;
        CacheEntry entryAtFence;
        boolean dirtyAtFence;
        try (var workers = Executors.newFixedThreadPool(2)) {
          probe.late(() -> {
            probe.watchUnwrittenPages(id, order);
            holder.set(workers.submit(() -> {
              var loaded = read.loadForRead(id, 0, cache, true);
              try {
                var pointer = loaded.getCachePointer();
                var stamp = pointer.acquireExclusiveLock();
                try {
                  entry.set(loaded);
                  pinned.countDown();
                  if (!release.await(30, TimeUnit.SECONDS)) {
                    throw new TimeoutException("Controller did not observe close and release pin");
                  }
                } finally {
                  pointer.releaseExclusiveLock(stamp);
                }
              } finally {
                read.releaseFromRead(loaded);
              }
              return null;
            }));
            awaitSetup(pinned, "pin and lock the dirty frame");
          });
          var result = workers.submit(() -> shutdownOutcome(storage));
          try {
            outcome = result.get(10, TimeUnit.SECONDS);
            writer.submit(() -> null).get(5, TimeUnit.SECONDS);
            entryAtFence = entries.get(id, 0);
            var held = entry.get();
            dirtyAtFence =
                held != null && closeDirtyPages(cache).containsValue(held.getCachePointer());
          } finally {
            release.countDown();
            try {
              result.get(10, TimeUnit.SECONDS);
            } finally {
              if (holder.get() != null) {
                holder.get().get(10, TimeUnit.SECONDS);
              }
            }
          }
        } finally {
          if (storage.getStatus() == AbstractStorage.STATUS.CLOSED) {
            disposeResidualClosePages(read, cache);
          }
        }
        probe.assertSetup();
        var failure = expectCacheCloseFailure(outcome);
        assertTrue(failure.getCause().getCause().getMessage().contains(
            "Page with index 0 for file id " + id + " is used and cannot be removed"));
        assertSame(entry.get(), entryAtFence);
        assertTrue(dirtyAtFence);
        assertNoTerminalWrites(order);
        probe.assertReleased();
        probe.assertKept(order);
        assertFalse(storage.hasRecordedForceFailure());
      }
    });
  }

  @Test(timeout = 60_000)
  public void shortConfirmationRemainsPrimaryWhenTheDrainAlsoThrows() throws Exception {
    withLayout31(storage -> {
      var cache = (WOWCache) storage.getWriteCache();
      var read = (LockFreeReadCache) storage.readCache;
      var id = addCheckpointPage(storage, false);
      cache.flush(id);
      var order = new CopyOnWriteArrayList<String>();
      var drainFailure = new AssertionError("Injected read-cache drain error");
      try (var probe = new CloseProbe(storage)) {
        probe.late(() -> {
          probe.watchUnwrittenPages(id, order);
          probe.observeWal(new AtomicReference<>(), new AtomicReference<>(), order, true);
          probe.replace(AbstractStorage.class, "readCache", storage,
              mock(LockFreeReadCache.class, call -> {
                if (call.getMethod().getName().equals("drainAllEntries")) {
                  throw drainFailure;
                }
                return delegatesTo(read).answer(call);
              }));
        });
        try {
          var failure = assertThrows(StorageException.class, storage::shutdown);
          probe.assertSetup();
          assertCacheCloseFailure(failure);
          assertTrue(storage.hasRecordedForceFailure());
          assertSame(storage.error.get(), failure.getCause().getCause());
          assertTrue(
              storage.error.get().getCause().getMessage().contains("WAL flush did not reach"));
          assertArrayEquals(new Throwable[] {drainFailure}, failure.getCause().getSuppressed());
          assertFalse(closeDirtyPages(cache).isEmpty());
          assertNoTerminalWrites(order);
          probe.assertReleased();
          probe.assertKept(order);
        } finally {
          if (storage.getStatus() == AbstractStorage.STATUS.CLOSED) {
            disposeResidualClosePages(read, cache);
          }
        }
      }
    });
  }

  @Test(timeout = 60_000)
  public void genericErrorAtFirstDataReleaseKeepsRecoveryFilesAndDirtyMarker() throws Exception {
    withLayout31(storage -> {
      var cache = (WOWCache) storage.getWriteCache();
      var id = addCheckpointPage(storage, false);
      cache.flush(id);
      var injected = new IllegalStateException("Error at first strict data handle release");
      var order = new CopyOnWriteArrayList<String>();
      var late = new AtomicBoolean();
      var atFirstRelease = new AtomicBoolean();
      try (var probe = new CloseProbe(storage);
          var directory = observeCloseDirectory(() -> false, () -> {
          }, () -> {
            if (late.get()) {
              order.add("directory-return");
            }
          })) {
        probe.observeCleanByte(order);
        probe.late(() -> {
          appendCloseWitness(storage, id);
          probe.captureHandles();
          probe.observeDwl(order, null);
          probe.channel((AsyncFile) probe.files.get(id), () -> {
          }, () -> order.add("old-force"), () -> {
          }, () -> {
          });
          probe.replace(WOWCache.class, "files", cache, mock(ClosableLinkedContainer.class,
              call -> {
                if (call.getMethod().getName().equals("close") && call.getArguments().length == 2
                    && atFirstRelease.compareAndSet(false, true)) {
                  order.add("data-release");
                  storage.moveToErrorStateIfNeeded(injected);
                }
                return delegatesTo(probe.files).answer(call);
              }));
          late.set(true);
        });
        storage.shutdown();
        probe.assertSetup();
        assertBefore(order, "old-force", "data-release");
        if (!IOUtils.isOsWindows()) {
          assertBefore(order, "directory-return", "data-release");
        }
        assertBefore(order, "data-release", "dwl-keep");
        assertFrequency(order, "dwl-keep", 1);
        assertFrequency(order, "clean-byte", 0);
        assertSame(injected, storage.error.get());
        assertFalse(storage.hasRecordedForceFailure());
        probe.assertReleased();
        probe.assertKept(order);
      }
    });
  }

  @Test(timeout = 60_000)
  public void genericErrorAtFloorPublicationKeepsMarkerDirtyButPersistsTheFloor() throws Exception {
    withLayout31(storage -> {
      var disk = (DiskStorage) storage;
      var injected = new IllegalStateException("Error at final transaction floor publication");
      var order = new CopyOnWriteArrayList<String>();
      var id = addCheckpointPage(storage, false);
      var previous = new AtomicLong();
      var floor = new AtomicLong();
      try (var probe = new CloseProbe(storage)) {
        probe.observeCleanByte(order);
        probe.late(() -> {
          appendCloseWitness(storage, id);
          previous.set(ByteBuffer.wrap(disk.readStartupMetadataForTesting()).getLong(13));
          floor.set(storage.getIdGen().getLastId());
          disk.setBeforeFinalFloorActionForTesting(
              () -> storage.moveToErrorStateIfNeeded(injected));
        });
        storage.shutdown();
        probe.assertSetup();
        assertSame(injected, storage.error.get());
        assertFalse(storage.hasRecordedForceFailure());
        assertTrue(floor.get() > previous.get());
        var metadata = Files.readAllBytes(disk.getStoragePath().resolve("dirty.fl"));
        assertEquals(floor.get(), ByteBuffer.wrap(metadata).getLong(13));
        assertFrequency(order, "clean-byte", 0);
        assertEquals(1, metadata[12]);
        assertEquals(AbstractStorage.STATUS.CLOSED, storage.getStatus());
      }
    });
  }

  @Test(timeout = 60_000)
  public void finalDataForceFailureStopsWriterReleasesFilesAndReplaysOnPhysicalOpen()
      throws Exception {
    assertFinalCloseForceFails(RequiredForce.DATA);
  }

  @Test(timeout = 60_000)
  public void finalDirectoryForceFailureStopsWriterReleasesFilesAndReplaysOnPhysicalOpen()
      throws Exception {
    assumeFalse(IOUtils.isOsWindows());
    assertFinalCloseForceFails(RequiredForce.DIRECTORY);
  }

  @Test(timeout = 60_000)
  public void failedWalFutureStaysFailedThroughCacheTeardownAndPhysicalRecovery()
      throws Exception {
    assertFinalCloseForceFails(RequiredForce.WAL);
  }

  private void assertFinalCloseForceFails(RequiredForce force) throws Exception {
    withDiskSession(StorageFormat.LAYOUT_31, session -> {
      var disk = (DiskStorage) session.getStorage();
      var storage = (AbstractStorage) disk;
      var cache = (WOWCache) storage.getWriteCache();
      var wal = storage.writeAheadLog;
      var identity = new PageFileIdentity(PageFileRole.CONFIG_DATA,
          PageFileIdentity.CONFIGURATION_COMPONENT_ID);
      var id = cache.fileIdByName(PageFileNames.layout28(identity));
      var latePage = addCheckpointPage(storage, false);
      cache.flush(latePage);
      var rid = session.computeInTx(tx -> {
        var entity = tx.newEntity();
        entity.setProperty("marker", "committed");
        return entity.getIdentity();
      });
      var late = new AtomicBoolean();
      var activeWalFile = new AtomicReference<WALFile>();
      var cancelled = new AtomicBoolean();
      var pendingWasPresent = new AtomicBoolean();
      var injected = new IOException("Persistent final " + force + " force failure");
      var order = new CopyOnWriteArrayList<String>();
      try (var probe = new CloseProbe(storage);
          var directory = observeCloseDirectory(() -> false, () -> {
            if (late.get() && force == RequiredForce.DIRECTORY) {
              throw injected;
            }
          }, () -> {
          })) {
        probe.late(() -> {
          probe.captureHandles();
          if (force == RequiredForce.DATA) {
            probe.channel((AsyncFile) probe.files.get(id), () -> {
              throw injected;
            }, () -> {
            }, () -> {
            }, () -> {
            });
          } else if (force == RequiredForce.WAL) {
            appendCloseWitness(storage, latePage);
            var pending = addCheckpointPage(storage, false, 105);
            appendCloseWitness(storage, pending);
            pendingWasPresent.set(Files.exists(pagePath(disk, 105)));
            probe.channel((AsyncFile) probe.files.get(latePage), () -> {
            }, () -> {
            },
                () -> order.add("old-write"), () -> {
                });
            probe.observeInventory(pending, -1, order, null);
            // Cancel the periodic task after the last append so it cannot touch freed buffers.
            var periodic = (Future<?>) field(CASDiskWriteAheadLog.class, "recordsWriterFuture")
                .get(wal);
            cancelled.set(periodic.cancel(false));
            activeWalFile.set(probe.walChannel(() -> {
              throw injected;
            }, () -> {
            }));
          }
          probe.observeDwl(order, null);
          late.set(true);
        });
        try {
          var failure = assertThrows(StorageException.class, storage::shutdown);
          probe.assertSetup();
          assertCause(failure, injected);
          assertRecordedCloseForce(storage, injected);
          assertTrue((boolean) field(WOWCache.class, "stopFlush").get(cache));
          probe.assertReleased();
          probe.assertKept(order);
          if (force == RequiredForce.WAL) {
            assertTrue(cancelled.get());
            assertFalse(pendingWasPresent.get());
            assertFalse(Files.exists(pagePath(disk, 105)));
            assertNoTerminalWrites(order);
            var failed = (Future<?>) field(CASDiskWriteAheadLog.class, "writeFuture").get(wal);
            assertCause(assertThrows(ExecutionException.class,
                () -> failed.get(10, TimeUnit.SECONDS)), injected);
          }
        } finally {
          if (activeWalFile.get() != null) {
            // The current WAL close leaves the active channel open on a failed force result.
            activeWalFile.get().close();
          }
        }
      }
      assertPhysicalCloseRecovery(session, rid);
    });
  }

  private static void assertRecordedCloseForce(AbstractStorage storage, Throwable injected) {
    assertTrue(storage.error.get() instanceof AbstractStorage.OrderedCheckpointForceException);
    assertTrue(storage.hasRecordedForceFailure());
    assertCause(storage.error.get(), injected);
  }

  @Test(timeout = 60_000)
  public void walCloseFailureKeepsDirtyMarkerAndStoresLastIssuedTransactionBeforeRecovery()
      throws Exception {
    withDiskSession(StorageFormat.LAYOUT_31, session -> {
      var disk = (DiskStorage) session.getStorage();
      var storage = (AbstractStorage) disk;
      var rid = session.computeInTx(tx -> {
        var entity = tx.newEntity();
        entity.setProperty("marker", "committed");
        return entity.getIdentity();
      });
      var walCloseFailed = new AtomicBoolean();
      var segmentsAtWalClose = new AtomicBoolean();
      var last = new AtomicLong();
      try (var probe = new CloseProbe(storage)) {
        probe.late(() -> {
          last.set(storage.getIdGen().getLastId());
          probe.walChannel(() -> {
          }, () -> {
            segmentsAtWalClose.set(!segmentFiles(disk, DoubleWriteLogGL.EXTENSION).isEmpty());
            walCloseFailed.set(true);
            throw new IOException("WAL channel close reported failure");
          });
        });
        storage.shutdown();
        probe.assertSetup();
      }
      assertTrue(walCloseFailed.get());
      assertFalse(segmentsAtWalClose.get());
      assertEquals(AbstractStorage.STATUS.CLOSED, storage.getStatus());
      var metadata = Files.readAllBytes(disk.getStoragePath().resolve("dirty.fl"));
      assertEquals(1, metadata[12]);
      assertEquals(last.get(), ByteBuffer.wrap(metadata).getLong(13));
      assertPhysicalCloseRecovery(session, rid);
    });
  }

  @Test(timeout = 60_000)
  public void cleanStorageInGenericErrorStateKeepsDwlWithoutWritingMarker() throws Exception {
    withLayout31(storage -> {
      var disk = (DiskStorage) storage;
      var cache = (WOWCache) storage.getWriteCache();
      var id = addCheckpointPage(storage, false);
      cache.flush(id);
      storage.synch();
      var before = segmentFiles(disk, DoubleWriteLogGL.EXTENSION);
      assertFalse(before.isEmpty());
      assertEquals(0, disk.readStartupMetadataForTesting()[12]);
      storage.error.set(new IllegalStateException("Generic error without a write"));
      withMarkerWrites(disk, () -> {
        throw new AssertionError("Generic-error close must not write the marker");
      }, storage::shutdown);
      assertEquals(before, segmentFiles(disk, DoubleWriteLogGL.EXTENSION));
      assertEquals(0, Files.readAllBytes(disk.getStoragePath().resolve("dirty.fl"))[12]);
    });
  }

  @Test(timeout = 60_000)
  public void missingHandleInTerminalInventoryCannotAuthorizeRecoveryRelease() throws Exception {
    withLayout31(storage -> {
      var disk = (DiskStorage) storage;
      var cache = (WOWCache) storage.getWriteCache();
      var id = addCheckpointPage(storage, false);
      cache.flush(id);
      var removed = new AtomicReference<File>();
      var closed = new AtomicBoolean();
      try (var probe = new CloseProbe(storage)) {
        probe.late(() -> {
          closed.set(probe.files.close(id));
          removed.set(probe.files.remove(id));
        });
        assertThrows(StorageException.class, storage::shutdown);
        probe.assertSetup();
      }
      assertTrue(closed.get());
      assertNotNull(removed.get());
      assertNull(storage.error.get());
      assertFalse(segmentFiles(disk, DoubleWriteLogGL.EXTENSION).isEmpty());
      assertEquals(1, Files.readAllBytes(disk.getStoragePath().resolve("dirty.fl"))[12]);
    });
  }

  @Test(timeout = 60_000)
  public void successfulShutdownWithoutDoubleWriteLogPublishesCleanMarker() throws Exception {
    withDiskSession(StorageFormat.LAYOUT_31, false, session -> {
      var disk = (DiskStorage) session.getStorage();
      var storage = (AbstractStorage) disk;
      var dwl = field(WOWCache.class, "doubleWriteLog").get(storage.getWriteCache());
      assertEquals(DoubleWriteLogNoOP.class, dwl.getClass());
      var dirtyBeforeClose = new AtomicBoolean();
      try (var probe = new CloseProbe(storage)) {
        probe.late(() -> dirtyBeforeClose.set(storage.isDirty()));
        storage.shutdown();
        probe.assertSetup();
      }
      assertTrue(dirtyBeforeClose.get());
      assertTrue(segmentFiles(disk, DoubleWriteLogGL.EXTENSION).isEmpty());
      assertEquals(0, Files.readAllBytes(disk.getStoragePath().resolve("dirty.fl"))[12]);
    });
  }

  @Test
  public void layout31MemoryShutdownDoesNotEnterDiskCacheClose() throws Exception {
    try (var manager = (YouTrackDBImpl) YourTracks.instance(root.toString());
        var format = StorageBirthTestSupport.selectBirthFormat(manager, "memoryClose",
            StorageFormat.LAYOUT_31)) {
      manager.create("memoryClose", DatabaseType.MEMORY, "admin", "admin", "admin");
      try (var session = manager.open("memoryClose", "admin", "admin")) {
        var storage = (AbstractStorage) session.getStorage();
        assertEquals(StorageFormat.LAYOUT_31, storage.getStorageFormat());
        assertFalse(storage.usesOrderedCheckpoint());
        storage.shutdown();
        assertEquals(AbstractStorage.STATUS.CLOSED, storage.getStatus());
      }
    }
  }

  @Test(timeout = 60_000)
  public void skippedDirtyPageRefusesRecoveryReleaseWithAValidHandle() throws Exception {
    withLayout31(storage -> {
      var cache = (WOWCache) storage.getWriteCache();
      var id = addCheckpointPage(storage, false);
      cache.flush(id);
      var locked = new CountDownLatch(1);
      var unlock = new CountDownLatch(1);
      var unlocked = new CountDownLatch(1);
      var holder = new AtomicReference<Future<?>>();
      var validAtSkip = new AtomicBoolean();
      var releaseFailure = new AtomicReference<Exception>();
      var counters = cache.pageCacheCounters();
      var before = counters.flushSkips();
      var order = new CopyOnWriteArrayList<String>();
      try (var probe = new CloseProbe(storage); var worker = Executors.newSingleThreadExecutor()) {
        probe.observeCleanByte(order);
        probe.late(() -> {
          appendCloseWitness(storage, id);
          var dirty = (Map<?, ?>) field(WOWCache.class, "writeCachePages").get(cache);
          var pointer = dirty.values().stream().map(CachePointer.class::cast)
              .filter(page -> page.getFileId() == id).findFirst().orElseThrow();
          probe.observeDwl(order, null);
          probe.replace(WOWCache.class, "pageCacheCounters", cache,
              mock(PageCacheCounters.Flush.class, call -> {
                var result = delegatesTo(counters).answer(call);
                if (call.getMethod().getName().equals("recordFlushSkip")) {
                  validAtSkip.set(probe.files.get(id) != null);
                  unlock.countDown();
                  try {
                    if (!unlocked.await(30, TimeUnit.SECONDS)) {
                      releaseFailure.compareAndSet(null,
                          new TimeoutException("Timed out waiting for the skipped page to unlock"));
                    }
                  } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    releaseFailure.compareAndSet(null, failure);
                  }
                }
                return result;
              }));
          var task = worker.submit(() -> {
            var stamp = pointer.acquireExclusiveLock();
            try {
              locked.countDown();
              if (!unlock.await(30, TimeUnit.SECONDS)) {
                throw new TimeoutException("Terminal flush did not skip the held dirty page");
              }
            } finally {
              pointer.releaseExclusiveLock(stamp);
              unlocked.countDown();
            }
            return null;
          });
          holder.set(task);
          awaitSetup(locked, "hold the dirty page before terminal flush");
        });
        Throwable outcome;
        try {
          outcome = shutdownOutcome(storage);
        } finally {
          unlock.countDown();
          try {
            if (holder.get() != null) {
              holder.get().get(10, TimeUnit.SECONDS);
            }
          } finally {
            var fixtureFailure = releaseFailure.get();
            if (fixtureFailure != null) {
              throw new AssertionError(
                  "Fixture failed while waiting for the skipped page to unlock",
                  fixtureFailure);
            }
          }
        }
        probe.assertSetup();
        var failure = expectCacheCloseFailure(outcome);
        var cause = failure.getCause();
        while (cause != null && !(cause instanceof IOException
            && "Cannot close write cache with unwritten or unsynchronized pages"
                .equals(cause.getMessage()))) {
          cause = cause.getCause();
        }
        assertNotNull("Expected shutdown to refuse to close with an unwritten page", cause);
        assertTrue(validAtSkip.get());
        assertTrue(counters.flushSkips() > before);
        assertFrequency(order, "clean-byte", 0);
        assertNull(storage.error.get());
        probe.assertKept(order);
      }
    });
  }

  @Test(timeout = 60_000)
  public void realLayout29CloseDoesNotEnterStrictDiskDispatch() throws Exception {
    withDiskSession(StorageFormat.LAYOUT_29, session -> {
      var storage = (AbstractStorage) session.getStorage();
      var disk = (DiskStorage) storage;
      var original = (LockFreeReadCache) storage.readCache;
      var routes = new CopyOnWriteArrayList<String>();
      assertEquals(StorageFormat.LAYOUT_29, storage.getStorageFormat());
      try (var probe = new CloseProbe(storage)) {
        probe.late(() -> {
          probe.replace(AbstractStorage.class, "readCache", storage,
              mock(LockFreeReadCache.class, call -> {
                var method = call.getMethod().getName();
                if (method.equals("drainAllEntries") || method.equals("closeStorage")) {
                  routes.add(method);
                }
                return delegatesTo(original).answer(call);
              }));
        });
        storage.shutdown();
        probe.assertSetup();
      }
      assertEquals(List.of("closeStorage"), routes);
      assertTrue(segmentFiles(disk, DoubleWriteLogGL.EXTENSION).isEmpty());
      assertEquals(AbstractStorage.STATUS.CLOSED, storage.getStatus());
    });
  }

  @Test(timeout = 60_000)
  public void directoryForceErrorRemainsPrimaryAfterIndependentReleaseErrors() throws Exception {
    assumeFalse(IOUtils.isOsWindows());
    assertCloseReleaseFailure(true);
  }

  @Test(timeout = 60_000)
  public void releaseErrorAfterSuccessfulForcesStillKeepsRecoveryFiles() throws Exception {
    assertCloseReleaseFailure(false);
  }

  private void assertCloseReleaseFailure(boolean failDirectory) throws Exception {
    withLayout31(storage -> {
      var disk = (DiskStorage) storage;
      var cache = (WOWCache) storage.getWriteCache();
      var id = addCheckpointPage(storage, false);
      cache.flush(id);
      var primary = new IOError(new IOException("Directory force failed"));
      var release = new IOException("First data channel close failed");
      var keep = new IOException("Keep-close reported failure after closing the log");
      var late = new AtomicBoolean();
      var channelCloses = new AtomicLong();
      var walClosed = new AtomicBoolean();
      var metadataChannel = new AtomicReference<FileChannel>();
      var order = new CopyOnWriteArrayList<String>();
      try (var probe = new CloseProbe(storage);
          var directory = observeCloseDirectory(() -> false, () -> {
            if (late.get() && failDirectory) {
              throw primary;
            }
          }, () -> {
          })) {
        probe.late(() -> {
          appendCloseWitness(storage, id);
          probe.captureHandles();
          var metadata = field(DiskStorage.class, "startupMetadata").get(disk);
          metadataChannel.set((FileChannel) field(StorageStartupMetadata.class, "channel")
              .get(metadata));
          probe.walChannel(() -> {
          }, () -> walClosed.set(true));
          probe.channel((AsyncFile) probe.files.get(id), () -> {
          }, () -> {
          }, () -> {
          }, () -> {
            if (channelCloses.incrementAndGet() == 1) {
              throw release;
            }
          });
          probe.observeDwl(order, failDirectory ? () -> {
            throw keep;
          } : null);
          late.set(true);
        });
        var failure = assertThrows(StorageException.class, storage::shutdown);
        probe.assertSetup();
        if (failDirectory) {
          assertRecordedCloseForce(storage, primary);
          assertCause(failure, primary);
          assertSuppressedCause(failure, release);
          assertSuppressedCause(failure, keep);
        } else {
          assertNull(storage.error.get());
          assertCause(failure, release);
        }
        assertEquals(2, channelCloses.get());
        assertTrue(walClosed.get());
        assertFalse(metadataChannel.get().isOpen());
        probe.assertReleased();
        probe.assertKept(order);
      }
    });
  }

  @Test(timeout = 60_000)
  public void strictCloseForcesAnAlreadyAdmittedPendingHandleAfterWritingItsPage()
      throws Exception {
    withLayout31(storage -> {
      var cache = (WOWCache) storage.getWriteCache();
      var order = new CopyOnWriteArrayList<String>();
      var pending = new AtomicLong();
      try (var probe = new CloseProbe(storage)) {
        probe.late(() -> {
          pending.set(addCheckpointPage(storage, false, 105));
          appendCloseWitness(storage, pending.get());
          int internal = cache.internalFileId(pending.get());
          var table = field(WOWCache.class, "logicalFiles").get(cache);
          var live = table.getClass().getDeclaredMethod("live", int.class);
          live.setAccessible(true);
          var row = live.invoke(table, internal);
          var create = WOWCache.class.getDeclaredMethod("createPendingPageFile", int.class,
              row.getClass());
          create.setAccessible(true);
          create.invoke(cache, internal, row);
          var file = (AsyncFile) probe.files.get(pending.get());
          probe.captureHandle(pending.get(), file);
          probe.channel(file, () -> {
          }, () -> order.add("pending-force"), () -> order.add("pending-write"), () -> {
          });
          probe.observeDwl(order, null);
        });
        storage.shutdown();
        probe.assertSetup();
        assertBefore(order, "pending-write", "pending-force");
        assertBefore(order, "pending-force", "dwl-deleted");
        assertFrequency(order, "pending-force", 1);
        assertArrayEquals(PAYLOAD,
            readClosePayload(cache, pending.get(), pagePath(probe.disk, 105)));
        probe.assertReleased();
      }
    });
  }

  @Test(timeout = 60_000)
  public void strictCloseForcesUnpublishedHandleWithoutPublishingIt() throws Exception {
    assertUnpublishedHandleClose(false);
  }

  @Test(timeout = 60_000)
  public void lateUnregisterFailureAfterDetachmentKeepsDwlAndUnpublishedOwnershipEvidence()
      throws Exception {
    assertUnpublishedHandleClose(true);
  }

  private void assertUnpublishedHandleClose(boolean failUnregister) throws Exception {
    withLayout31(storage -> {
      var cache = (WOWCache) storage.getWriteCache();
      var witness = addCheckpointPage(storage, false);
      cache.flush(witness);
      var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 105);
      var name = PageFileNames.layout28(identity);
      var id = cache.externalFileId(identity.internalId());
      var order = new CopyOnWriteArrayList<String>();
      var unpublished = (IntOpenHashSet) field(WOWCache.class, "unpublishedFileIds").get(cache);
      var visibleDuringRelease = new AtomicBoolean();
      var injected = new IllegalStateException("Container drain failed after detachment");
      try (var probe = new CloseProbe(storage)) {
        probe.late(() -> {
          appendCloseWitness(storage, witness);
          var factory = WOWCache.class.getDeclaredMethod("createFileHandle", String.class,
              int.class);
          factory.setAccessible(true);
          var file = (AsyncFile) factory.invoke(cache, name, identity.internalId());
          file.create();
          probe.files.add(id, file);
          unpublished.add(identity.internalId());
          probe.captureHandle(id, file);
          probe.channel(file, () -> {
          }, () -> order.add("unpublished-force"), () -> {
          }, () -> {
            visibleDuringRelease.set(cache.exists(name));
            order.add("unpublished-close");
          });
          probe.observeDwl(order, null);
          if (failUnregister) {
            probe.replace(WOWCache.class, "files", cache,
                mock(ClosableLinkedContainer.class, call -> {
                  var result = delegatesTo(probe.files).answer(call);
                  if (call.getMethod().getName().equals("remove")
                      && call.getArgument(0).equals(id)) {
                    order.add("unpublished-detach");
                    throw injected;
                  }
                  return result;
                }));
          }
        });
        var outcome = shutdownOutcome(storage);
        probe.assertSetup();
        assertBefore(order, "unpublished-force", "unpublished-close");
        assertFrequency(order, "unpublished-force", 1);
        assertFalse(visibleDuringRelease.get());
        probe.assertReleased();
        if (failUnregister) {
          assertCause(outcome, injected);
          assertBefore(order, "unpublished-detach", "dwl-keep");
          assertTrue(unpublished.contains(identity.internalId()));
          assertFalse(storage.hasRecordedForceFailure());
          probe.assertKept(order);
        } else {
          assertNull(outcome);
          assertBefore(order, "unpublished-close", "dwl-deleted");
          assertFalse(unpublished.contains(identity.internalId()));
        }
      }
    });
  }

  @Test(timeout = 60_000)
  public void strictCloseHonorsTheCacheRecordAtTheDwlReleasePoint() throws Exception {
    withLayout31(storage -> {
      var cache = (WOWCache) storage.getWriteCache();
      var id = addCheckpointPage(storage, false);
      cache.flush(id);
      var recordVisible = new AtomicBoolean();
      var order = new CopyOnWriteArrayList<String>();
      try (var probe = new CloseProbe(storage)) {
        probe.late(() -> {
          appendCloseWitness(storage, id);
          probe.captureHandles();
          // Isolate the cache's record sample from its separate storage error sample.
          probe.replace(WOWCache.class, "requiredForceFailed", cache,
              (java.util.function.BooleanSupplier) recordVisible::get);
          probe.channel((AsyncFile) probe.files.get(id), () -> {
          }, () -> {
          }, () -> {
          }, () -> recordVisible.set(true));
          probe.observeCleanByte(order);
          probe.observeDwl(order, null);
        });
        storage.shutdown();
        probe.assertSetup();
        assertTrue(recordVisible.get());
        assertFalse(storage.isInError());
        probe.assertKept(order);
        probe.assertReleased();
      }
    });
  }

  @Test(timeout = 60_000)
  public void orderedCheckpointRefusesCacheCloseWindowBeforeWriterStop() throws Exception {
    withLayout31(storage -> {
      var disk = (DiskStorage) storage;
      var cache = (WOWCache) storage.getWriteCache();
      var id = addCheckpointPage(storage, false);
      cache.flush(id);
      var wal = storage.writeAheadLog;
      var begin = wal.begin();
      newWalSegment(wal);
      var dwl = segmentFiles(disk, DoubleWriteLogGL.EXTENSION);
      // Public shutdown excludes public checkpoints with the state write lock. Exercise the
      // cache-side defense directly with the flag combination before the writer barrier returns.
      var deferral = field(WOWCache.class, "deferDwlCleanup");
      assertFalse(field(WOWCache.class, "stopFlush").getBoolean(cache));
      deferral.setBoolean(cache, true);
      try {
        var failure = assertThrows(StorageException.class,
            () -> storage.checkpointOrdered(wal.activeSegment(), false, true));
        assertTrue(failure.getMessage().startsWith("Write cache close has begun"));
        assertEquals(begin, wal.begin());
        assertEquals(dwl, segmentFiles(disk, DoubleWriteLogGL.EXTENSION));
        assertPersistedDirty(disk);
        assertFalse(storage.hasRecordedForceFailure());
      } finally {
        deferral.setBoolean(cache, false);
      }
    });
  }

  private static void assertSuppressedCause(Throwable failure, Throwable expected) {
    for (var cause = failure; cause != null; cause = cause.getCause()) {
      for (var suppressed : cause.getSuppressed()) {
        for (var candidate = suppressed; candidate != null; candidate = candidate.getCause()) {
          if (candidate == expected) {
            return;
          }
        }
      }
    }
    throw new AssertionError("Missing suppressed error: " + expected, failure);
  }

  @Test(timeout = 60_000)
  public void nonDurableDataForceFailureKeepsRecoveryFilesAndReleasesAllHandles()
      throws Exception {
    withLayout31(storage -> {
      var cache = (WOWCache) storage.getWriteCache();
      var id = addCheckpointPage(storage, true);
      cache.flush(id);
      var injected = new IOException("Non-durable data channel force failed");
      var order = new CopyOnWriteArrayList<String>();
      try (var probe = new CloseProbe(storage)) {
        probe.late(() -> {
          appendCloseWitness(storage, id);
          probe.captureHandles();
          probe.channel((AsyncFile) probe.files.get(id), () -> {
            throw injected;
          },
              () -> {
              }, () -> order.add("non-durable-write"), () -> {
              });
          probe.observeDwl(order, null);
        });
        var failure = assertThrows(StorageException.class, storage::shutdown);
        probe.assertSetup();
        assertCause(failure, injected);
        assertRecordedCloseForce(storage, injected);
        assertTrue(order.contains("non-durable-write"));
        probe.assertReleased();
        probe.assertKept(order);
      }
    });
  }

  @Test(timeout = 60_000)
  public void coveredDropDoesNotReopenAClosedHandleWithAnAbsentPath() throws Exception {
    withLayout31(storage -> {
      var disk = (DiskStorage) storage;
      var cache = (WOWCache) storage.getWriteCache();
      var id = addCheckpointPage(storage, false);
      cache.flush(id);
      var path = pagePath(disk, 100);
      assertTrue(Files.exists(path));
      var closed = new AtomicBoolean();
      var order = new CopyOnWriteArrayList<String>();
      try (var probe = new CloseProbe(storage)) {
        probe.late(() -> {
          storage.getAtomicOperationsManager().executeInsideAtomicOperation(
              operation -> operation.deleteFile(id));
          closed.set(probe.files.close(id));
          Files.delete(path);
          probe.captureHandles();
          probe.observeInventory(-1, id, order, path);
          probe.observeDwl(order, null);
        });
        storage.shutdown();
        probe.assertSetup();
        assertTrue(closed.get());
        assertBefore(order, "unlink", "dwl-delete");
        assertTrue(order.contains("dwl-deleted"));
        assertFalse(Files.exists(path));
        probe.assertReleased();
        assertEquals(0, Files.readAllBytes(disk.getStoragePath().resolve("dirty.fl"))[12]);
      }
    });
  }

  @Test(timeout = 60_000)
  public void terminalCloseWaitsForLiveWriterThenDrainsBeforeWritingPages() throws Exception {
    withLayout31(storage -> {
      var cache = (WOWCache) storage.getWriteCache();
      var read = (LockFreeReadCache) storage.readCache;
      var id = addCheckpointPage(storage, false);
      var blank = addCheckpointPage(storage, false, 101);
      cache.flush();
      var engines = YouTrackDBEnginesManager.instance();
      var writer = engines.getWowCacheFlushExecutor();
      var caller = Thread.currentThread();
      var entered = new CountDownLatch(1);
      var finish = new CountDownLatch(1);
      var periodic = new AtomicReference<Future<?>>();
      var armed = new AtomicBoolean();
      var expectedPause = new AtomicBoolean();
      var rearmed = new AtomicLong();
      var scheduled = new CopyOnWriteArrayList<Future<?>>();
      var order = new CopyOnWriteArrayList<String>();
      try (var probe = new CloseProbe(storage)) {
        probe.late(() -> {
          try {
            appendCloseWitness(storage, id);
            probe.channel((AsyncFile) probe.files.get(id), () -> {
            }, () -> {
            },
                () -> order.add("page-write"), () -> {
                });
            probe.channel((AsyncFile) probe.files.get(blank), () -> {
            }, () -> {
            },
                () -> order.add("blank-write"), () -> {
                });

            // Park a real periodic task after it has checked the scheduling gates and
            // finished its exclusive-page pass. It holds no file or read-cache lock here.
            var cacheWal = (WriteAheadLog) field(WOWCache.class, "writeAheadLog").get(cache);
            probe.replace(WOWCache.class, "writeAheadLog", cache,
                mock(WriteAheadLog.class, call -> {
                  if (call.getMethod().getName().equals("begin") && entered.getCount() != 0) {
                    entered.countDown();
                    await(finish, "release the periodic task at shutdown quiescence");
                  }
                  return delegatesTo(cacheWal).answer(call);
                }));
            probe.replace(YouTrackDBEnginesManager.class, "wowCacheFlushExecutor", engines,
                mock(ScheduledThreadPoolExecutorWithLogging.class, call -> {
                  var method = call.getMethod().getName();
                  if (method.equals("schedule")
                      && call.getArgument(0) instanceof PeriodicFlushTask task
                      && field(PeriodicFlushTask.class, "WOWCache").get(task) == cache) {
                    if (armed.get()) {
                      rearmed.incrementAndGet();
                    }
                    // Only the controlled tasks below should be due during the close.
                    var delayed = writer.schedule(task, 1, TimeUnit.HOURS);
                    scheduled.add(delayed);
                    return delayed;
                  }
                  var result = delegatesTo(writer).answer(call);
                  if (method.equals("submit") && Thread.currentThread() == caller
                      && armed.get() && expectedPause.compareAndSet(false, true)) {
                    finish.countDown();
                  }
                  return result;
                }));
            cache.resumeBackgroundFlush();
            periodic.set(writer.submit(() -> {
              try {
                new PeriodicFlushTask(cache).run();
              } finally {
                order.add("periodic-return");
              }
            }));
            awaitSetup(entered, "periodic work must be live before close quiescence");

            // A real allocation queues blank initialization behind the parked invocation.
            cache.loadOrAdd(blank, 1, false).decrementReadersReferrer();
            var wal = storage.writeAheadLog;
            probe.replace(AbstractStorage.class, "writeAheadLog", storage,
                mock(WriteAheadLog.class, call -> {
                  var method = call.getMethod().getName();
                  if (method.equals("end")) {
                    order.add("wal-end");
                    // If no barrier was submitted, unblock only after recording the wrong order.
                    finish.countDown();
                  }
                  var result = delegatesTo(wal).answer(call);
                  if (method.equals("getFlushedLsn")) {
                    order.add("wal-position");
                  }
                  return result;
                }));
            probe.replace(AbstractStorage.class, "readCache", storage,
                mock(LockFreeReadCache.class, call -> {
                  var result = delegatesTo(read).answer(call);
                  if (call.getMethod().getName().equals("drainAllEntries")) {
                    writer.submit(new PeriodicFlushTask(cache)).get(10, TimeUnit.SECONDS);
                    order.add("drain-return");
                  }
                  return result;
                }));
            armed.set(true);
          } finally {
            if (!armed.get()) {
              finish.countDown();
            }
          }
        });
        try {
          storage.shutdown();
          probe.assertSetup();
          assertBefore(order, "periodic-return", "wal-end");
          assertBefore(order, "blank-write", "wal-end");
          assertBefore(order, "wal-position", "drain-return");
          assertBefore(order, "drain-return", "page-write");
          assertEquals(0, rearmed.get());
          var triggered = (Map<?, ?>) field(WOWCache.class, "triggeredTasks").get(cache);
          assertTrue(triggered.isEmpty());
          assertTrue(((Future<?>) field(WOWCache.class, "flushFuture").get(cache)).isDone());
          writer.submit(() -> {
          }).get(10, TimeUnit.SECONDS);
        } finally {
          finish.countDown();
          for (var delayed : scheduled) {
            delayed.cancel(false);
          }
          if (periodic.get() != null) {
            periodic.get().get(10, TimeUnit.SECONDS);
          }
        }
      }
    });
  }

  @Test(timeout = 60_000)
  public void refusedUnlinkDoesNotAcknowledgeUnforcedDropBytes() throws Exception {
    assumeFalse(IOUtils.isOsWindows());
    withLayout31(storage -> {
      var disk = (DiskStorage) storage;
      var cache = (WOWCache) storage.getWriteCache();
      var id = addCheckpointPage(storage, false);
      cache.flush(id);
      var path = pagePath(disk, 100);
      var writer = YouTrackDBEnginesManager.instance().getWowCacheFlushExecutor();
      var pendingBeforeDrop = new AtomicBoolean();
      var order = new CopyOnWriteArrayList<String>();
      var retention = field(WOWCache.class, "pageRetentionState").get(cache);
      var pending = retention.getClass().getDeclaredMethod("hasPendingSynchronization");
      pending.setAccessible(true);
      try (var probe = new CloseProbe(storage)) {
        probe.late(() -> {
          // The segment flush writes the page and its double-write image without
          // synchronizing the data channel.
          appendCloseWitness(storage, id);
          var limit = storage.writeAheadLog.end().getSegment() + 1;
          writer.submit(() -> cache.executeFlushTillSegment(limit)).get(10, TimeUnit.SECONDS);
          pendingBeforeDrop.set(writer.submit(() -> (boolean) pending.invoke(retention))
              .get(10, TimeUnit.SECONDS));
          storage.getAtomicOperationsManager().executeInsideAtomicOperation(
              operation -> operation.deleteFile(id));
          // Keep the real channel live. The nonempty replacement makes unlink fail at the
          // filesystem rather than simulating the return of the retention code.
          Files.move(path, path.resolveSibling("dropped-image"));
          Files.createDirectory(path);
          Files.createFile(path.resolve("keeps-directory-nonempty"));
          probe.channel((AsyncFile) probe.files.get(id), () -> order.add("dropped-force"),
              () -> {
              }, () -> {
              }, () -> {
              });
          probe.captureHandles();
          probe.observeDwl(order, null);
        });
        assertThrows(StorageException.class, storage::shutdown);
        probe.assertSetup();
        assertTrue("Expected genuine pending synchronization before the drop",
            pendingBeforeDrop.get());
        assertTrue(Files.isDirectory(path));
        assertTrue(writer.submit(() -> (boolean) pending.invoke(retention))
            .get(10, TimeUnit.SECONDS));
        assertFalse(order.contains("dropped-force"));
        assertNull(storage.error.get());
        probe.assertReleased();
        probe.assertKept(order);
      }
    });
  }

  private static void appendCloseWitness(AbstractStorage storage, long id) throws IOException {
    storage.getAtomicOperationsManager().executeInsideAtomicOperation(operation -> {
      try (var entry = operation.loadPageForWrite(id, 0, 1, true)) {
        var slot = new CollectionPage(entry).appendRecord(
            operation.getCommitTs(), PAYLOAD, -1, IntSets.EMPTY_SET);
        if (slot != 0) {
          throw new IOException("Expected the late record in slot zero, got " + slot);
        }
      }
    });
  }

  private static Path pagePath(DiskStorage disk, int component) {
    return disk.getStoragePath().resolve(
        PageFileNames.layout28DiskName(new PageFileIdentity(PageFileRole.RECORD_DATA, component)));
  }

  private static byte[] readClosePayload(WOWCache cache, long id, Path path) throws IOException {
    // Read the backing file independently of the write cache and its data handle.
    try (var pages = new PageEntryFixture(cache.pageSize(), 0);
        var channel = FileChannel.open(path)) {
      var entry = pages.acquireReader(id, 0);
      var bytes = entry.getCachePointer().getBuffer();
      channel.position(0);
      while (bytes.hasRemaining()) {
        if (channel.read(bytes) <= 0) {
          return null;
        }
      }
      bytes.clear();
      var page = new CollectionPage(entry);
      return page.getRecordsCount() == 1
          ? page.getRecordBinaryValue(0, 0, PAYLOAD.length) : null;
    }
  }

  private static void assertBefore(List<String> order, String first, String second) {
    assertTrue("Expected " + first + " before " + second + " in " + order,
        order.indexOf(first) >= 0 && order.indexOf(first) < order.indexOf(second));
  }

  private static void assertFrequency(List<String> order, String event, int expected) {
    assertEquals(event + " in " + order, expected, Collections.frequency(order, event));
  }

  private static void awaitSetup(CountDownLatch latch, String stage)
      throws InterruptedException, TimeoutException {
    try {
      if (!latch.await(10, TimeUnit.SECONDS)) {
        throw new TimeoutException("Timed out waiting to " + stage);
      }
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw failure;
    }
  }

  private static void assertNoTerminalWrites(List<String> order) {
    for (var event : List.of("page-batch", "new-admission", "new-write", "old-write")) {
      assertFalse("Unexpected " + event + " in " + order, order.contains(event));
    }
  }

  private static Throwable shutdownOutcome(AbstractStorage storage) {
    try {
      storage.shutdown();
      return null;
    } catch (Throwable failure) {
      return failure;
    }
  }

  private static StorageException expectCacheCloseFailure(Throwable outcome) {
    if (!(outcome instanceof StorageException failure)) {
      throw new AssertionError(
          outcome == null ? "Expected cache close to fail, but shutdown returned"
              : "Expected a storage exception from cache close",
          outcome);
    }
    assertCacheCloseFailure(failure);
    return failure;
  }

  private static void assertCacheCloseFailure(StorageException failure) {
    assertNotNull(failure);
    assertTrue(failure.getMessage().contains("Error during closing of disk cache"));
  }

  @SuppressWarnings("unchecked")
  private static ConcurrentFilePageMap<CacheEntry> closeReadEntries(LockFreeReadCache read)
      throws ReflectiveOperationException {
    return (ConcurrentFilePageMap<CacheEntry>) field(LockFreeReadCache.class, "data").get(read);
  }

  private static List<CacheEntry> closeReadInventory(ConcurrentFilePageMap<CacheEntry> entries,
      WOWCache cache) {
    var result = new ArrayList<CacheEntry>();
    entries.forEach((fileId, pageIndex, entry) -> {
      if ((int) (fileId >>> 32) == cache.getId()) {
        result.add(entry);
      }
    });
    return result;
  }

  @SuppressWarnings("unchecked")
  private static Map<?, CachePointer> closeDirtyPages(WOWCache cache)
      throws ReflectiveOperationException {
    return (Map<?, CachePointer>) field(WOWCache.class, "writeCachePages").get(cache);
  }

  private static void disposeResidualClosePages(LockFreeReadCache read, WOWCache cache)
      throws Exception {
    read.drainAllEntries(cache);
    var dirty = closeDirtyPages(cache);
    var remove = WOWCache.class.getDeclaredMethod("doRemoveCachePages", int.class, int.class);
    remove.setAccessible(true);
    YouTrackDBEnginesManager.instance().getWowCacheFlushExecutor().submit(() -> {
      var fileIds = dirty.values().stream().map(CachePointer::getFileId).distinct().toList();
      for (var fileId : fileIds) {
        remove.invoke(cache, cache.internalFileId(fileId), 0);
      }
      return null;
    }).get(10, TimeUnit.SECONDS);
  }

  private record CloseHandle(AsyncFile file, AsynchronousFileChannel channel) {
  }

  private static final class CloseProbe implements AutoCloseable {

    private final AbstractStorage storage;
    private final DiskStorage disk;
    private final WOWCache cache;
    private final ClosableLinkedContainer<Long, File> files;
    private final DoubleWriteLog log;
    private final List<TestAction> restores = new ArrayList<>();
    private final Map<Long, CloseHandle> handles = new java.util.concurrent.ConcurrentHashMap<>();
    private Throwable setupFailure;
    private Set<Path> segments;
    private FileChannel logChannel;

    CloseProbe(AbstractStorage storage) throws Exception {
      this.storage = storage;
      disk = (DiskStorage) storage;
      cache = (WOWCache) storage.getWriteCache();
      files = handles(cache);
      log = (DoubleWriteLog) field(WOWCache.class, "doubleWriteLog").get(cache);
    }

    void late(TestAction setup) {
      storage.setAfterCloseAtomicActionForTesting(ignored -> {
        try {
          setup.run();
        } catch (Exception | AssertionError failure) {
          setupFailure = failure;
        }
      });
    }

    void assertSetup() {
      if (setupFailure != null) {
        throw new AssertionError("Cannot install the terminal close fixture", setupFailure);
      }
    }

    void watchUnwrittenPages(long id, List<String> order) throws Exception {
      appendCloseWitness(storage, id);
      var pending = addCheckpointPage(storage, false, 105);
      appendCloseWitness(storage, pending);
      if (Files.exists(pagePath(disk, 105))) {
        throw new IOException("Expected a file that has not been materialized");
      }
      captureHandles();
      channel((AsyncFile) files.get(id), () -> {
      }, () -> {
      }, () -> order.add("old-write"), () -> {
      });
      observeInventory(pending, -1, order, null);
      observeDwl(order, null);
    }

    void releaseInterruptedCache() throws Exception {
      try {
        var close = WOWCache.class.getDeclaredMethod("closeShutdownHandle", long.class);
        close.setAccessible(true);
        for (var id : handles.keySet()) {
          close.invoke(cache, id);
          files.remove(id);
        }
      } finally {
        log.closeKeepingSegments();
      }
    }

    void captureHandles() throws Exception {
      var inventory = WOWCache.class.getDeclaredMethod("fileIdsIncludingHidden");
      inventory.setAccessible(true);
      for (var id : (Iterable<?>) inventory.invoke(cache)) {
        var externalId = cache.externalFileId((int) id);
        var file = (AsyncFile) files.get(externalId);
        if (file != null) {
          captureHandle(externalId, file);
        }
      }
    }

    private void captureHandle(long id, AsyncFile file) throws ReflectiveOperationException {
      handles.put(id, new CloseHandle(file,
          (AsynchronousFileChannel) field(AsyncFile.class, "fileChannel").get(file)));
    }

    void assertReleased() {
      assertFalse(handles.isEmpty());
      handles.forEach((id, handle) -> {
        assertNull("Still registered: " + id, files.get(id));
        assertFalse("Wrapper still open: " + id, handle.file().isOpen());
        if (handle.channel() != null) {
          assertFalse("Channel still open: " + id, handle.channel().isOpen());
        }
      });
    }

    void replace(Class<?> type, String name, Object owner, Object delegate)
        throws ReflectiveOperationException {
      var member = field(type, name);
      var original = member.get(owner);
      restores.add(() -> member.set(owner, original));
      member.set(owner, delegate);
    }

    void channel(AsyncFile file, IoAction beforeForce, IoAction afterForce,
        IoAction onWrite, IoAction beforeClose) throws ReflectiveOperationException {
      var original = (AsynchronousFileChannel) field(AsyncFile.class, "fileChannel").get(file);
      var delegate = mock(AsynchronousFileChannel.class, call -> {
        var method = call.getMethod().getName();
        switch (method) {
          case "force" -> beforeForce.run();
          case "write" -> onWrite.run();
          case "close" -> beforeClose.run();
          default -> {
          }
        }
        var result = delegatesTo(original).answer(call);
        if (method.equals("force")) {
          afterForce.run();
        }
        return result;
      });
      // The wrapper clears this field once it closes. Do not restore a closed channel into it.
      restores.add(() -> {
        var member = field(AsyncFile.class, "fileChannel");
        if (member.get(file) == delegate) {
          member.set(file, original);
        }
      });
      field(AsyncFile.class, "fileChannel").set(file, delegate);
    }

    void observeInventory(long pending, long drop, List<String> order, Path droppedPath)
        throws ReflectiveOperationException {
      replace(WOWCache.class, "files", cache, mock(ClosableLinkedContainer.class, call -> {
        var method = call.getMethod().getName();
        if (method.equals("add") && call.getArgument(0).equals(pending)) {
          var admitted = (AsyncFile) call.getArgument(1);
          captureHandle(pending, admitted);
          channel(admitted, () -> {
          }, () -> order.add("new-force"),
              () -> order.add("new-write"), () -> {
              });
          order.add("new-admission");
        }
        if (method.equals("close") && call.getArguments().length == 1) {
          order.add("ordinary-close");
        }
        var result = delegatesTo(files).answer(call);
        if (method.equals("remove") && call.getArgument(0).equals(drop)
            && !Files.exists(droppedPath)) {
          order.add("unlink");
        }
        return result;
      }));
    }

    void observeCleanByte(List<String> order) throws ReflectiveOperationException {
      var metadata = field(DiskStorage.class, "startupMetadata").get(disk);
      var member = field(StorageStartupMetadata.class, "channel");
      var original = (FileChannel) member.get(metadata);
      var terminal = new AtomicBoolean();
      storage.setAfterShutdownRemarkActionForTesting(() -> terminal.set(true));
      var delegate = mock(FileChannel.class, call -> {
        if (call.getMethod().getName().equals("implCloseChannel")) {
          original.close();
          return null;
        }
        if (terminal.get() && call.getMethod().getName().equals("write")
            && call.getArguments().length == 2 && call.getArgument(1) instanceof Long offset) {
          ByteBuffer source = call.getArgument(0);
          long marker = 12 - offset;
          boolean clean = marker >= 0 && marker < source.remaining()
              && source.get(source.position() + (int) marker) == 0;
          int written = (int) delegatesTo(original).answer(call);
          if (clean && written > marker) {
            order.add("clean-byte");
          }
          return written;
        }
        return delegatesTo(original).answer(call);
      });
      restores.add(() -> {
        if (member.get(metadata) == delegate && original.isOpen()) {
          member.set(metadata, original);
        }
      });
      member.set(metadata, delegate);
    }

    void observeWal(AtomicReference<LogSequenceNumber> end,
        AtomicReference<LogSequenceNumber> actual, List<String> order, boolean shortResult) {
      var wal = storage.writeAheadLog;
      restores.add(() -> storage.writeAheadLog = wal);
      storage.writeAheadLog = mock(WriteAheadLog.class, call -> {
        var result = delegatesTo(wal).answer(call);
        switch (call.getMethod().getName()) {
          case "close" -> order.add("wal-close-return");
          case "end" -> end.set((LogSequenceNumber) result);
          case "flush" -> order.add("wal-flush-return");
          case "getFlushedLsn" -> {
            actual.set((LogSequenceNumber) result);
            order.add("wal-position");
            if (shortResult) {
              return null;
            }
          }
          default -> {
          }
        }
        return result;
      });
    }

    WALFile walChannel(IoAction onFirstForce, IoAction afterClose)
        throws ReflectiveOperationException {
      var wal = storage.writeAheadLog;
      var original = (WALFile) field(CASDiskWriteAheadLog.class, "walFile").get(wal);
      var first = new AtomicBoolean(true);
      replace(CASDiskWriteAheadLog.class, "walFile", wal, mock(WALFile.class, call -> {
        var method = call.getMethod().getName();
        if (method.equals("force") && first.getAndSet(false)) {
          onFirstForce.run();
        }
        var result = delegatesTo(original).answer(call);
        if (method.equals("close")) {
          afterClose.run();
        }
        return result;
      }));
      return original;
    }

    void observeDwl(List<String> order, IoAction afterKeep) throws Exception {
      observeDwl(order, afterKeep, () -> {
      });
    }

    void observeDwl(List<String> order, IoAction afterKeep, IoAction beforeDelete)
        throws Exception {
      segments = segmentFiles(disk, DoubleWriteLogGL.EXTENSION);
      logChannel = (FileChannel) field(DoubleWriteLogGL.class, "currentFile").get(log);
      replace(WOWCache.class, "doubleWriteLog", cache, mock(DoubleWriteLog.class, call -> {
        var method = call.getMethod().getName();
        switch (method) {
          case "write" -> order.add("page-batch");
          case "close" -> {
            order.add("dwl-delete-call");
            beforeDelete.run();
            if (!segmentFiles(disk, DoubleWriteLogGL.EXTENSION).isEmpty()) {
              order.add("dwl-delete");
            }
          }
          case "closeKeepingSegments" -> order.add("dwl-keep");
          default -> {
          }
        }
        var result = delegatesTo(log).answer(call);
        if (method.equals("close")) {
          order.add("dwl-delete-return");
          if (segmentFiles(disk, DoubleWriteLogGL.EXTENSION).isEmpty()) {
            order.add("dwl-deleted");
          }
        }
        if (method.equals("closeKeepingSegments") && afterKeep != null) {
          afterKeep.run();
        }
        return result;
      }));
    }

    void assertKept(List<String> order) throws Exception {
      assertEquals(AbstractStorage.STATUS.CLOSED, storage.getStatus());
      assertTrue(order.contains("dwl-keep"));
      assertFrequency(order, "dwl-delete-call", 0);
      assertFalse(order.contains("dwl-delete"));
      assertFalse(order.contains("dwl-deleted"));
      assertNotNull(logChannel);
      assertFalse(logChannel.isOpen());
      var current = (FileChannel) field(DoubleWriteLogGL.class, "currentFile").get(log);
      assertFalse(current.isOpen());
      assertFalse(segments.isEmpty());
      assertTrue(segmentFiles(disk, DoubleWriteLogGL.EXTENSION).containsAll(segments));
      assertEquals(1, Files.readAllBytes(disk.getStoragePath().resolve("dirty.fl"))[12]);
    }

    @Override
    public void close() throws Exception {
      for (var restore : restores.reversed()) {
        restore.run();
      }
    }
  }

  private static AutoCloseable observeCloseDirectory(
      java.util.function.BooleanSupplier windows, IoAction onForce, IoAction afterForce) {
    return ChangedPageTrackerCheckpointTest.observeFilesystem(call -> {
      if (call.getMethod().getName().equals("windows")) {
        // The test forces the Windows policy only when it asks for it.
        return windows.getAsBoolean() || IOUtils.isOsWindows();
      }
      if (call.getMethod().getName().equals("openFolder")) {
        var channel = (FileChannel) call.callRealMethod();
        return mock(FileChannel.class, channelCall -> {
          var method = channelCall.getMethod().getName();
          if (method.equals("force")) {
            onForce.run();
          }
          if (method.equals("implCloseChannel")) {
            channel.close();
            return null;
          }
          var result = delegatesTo(channel).answer(channelCall);
          if (method.equals("force")) {
            afterForce.run();
          }
          return result;
        });
      }
      return call.callRealMethod();
    });
  }

  private static void assertPhysicalCloseRecovery(DatabaseSessionEmbedded session, RID rid) {
    var previous = session.getStorage();
    var manager = session.getSharedContext().getYouTrackDB();
    var name = session.getDatabaseName();
    session.close();
    manager.forceDatabaseClose(name);
    try (var reopened = manager.open(name, "admin", "admin")) {
      assertTrue(previous != reopened.getStorage());
      assertTrue(((AbstractStorage) reopened.getStorage()).wereDataRestoredAfterOpen());
      assertEquals("committed", reopened.computeInTx(
          tx -> (String) tx.loadEntity(rid).getProperty("marker")));
    }
  }

  /** A force failure on a clean storage leaves recovery indicated through either close path. */
  @Test(timeout = 90_000)
  public void cleanStorageRecoversAfterRequiredForceFailures() throws Exception {
    for (var force : RequiredForce.values()) {
      if (force == RequiredForce.DIRECTORY && IOUtils.isOsWindows()) {
        continue;
      }
      for (var forceClose : List.of(false, true)) {
        assertCleanStorageRecoversAfterRequiredForceFailure(force, forceClose);
      }
    }
  }

  private void assertCleanStorageRecoversAfterRequiredForceFailure(RequiredForce force,
      boolean forceClose) throws Exception {
    withDiskSession(StorageFormat.LAYOUT_31, session -> {
      var disk = (DiskStorage) session.getStorage();
      var storage = (AbstractStorage) disk;
      var manager = session.getSharedContext().getYouTrackDB();
      var name = session.getDatabaseName();
      var rid = session.computeInTx(tx -> {
        var entity = tx.newEntity();
        entity.setProperty("marker", "committed");
        return entity.getIdentity();
      });
      var fileId = addCheckpointPage(storage, false, 104);
      var cache = (WOWCache) storage.getWriteCache();
      storage.synch();
      var pagePath = disk.getStoragePath().resolve(cache.nativeFileNameById(fileId));
      var preimage = Files.readAllBytes(pagePath);
      var wal = storage.writeAheadLog;
      newWalSegment(wal);
      var segment = wal.activeSegment();
      var pin = wal.begin(segment);
      wal.addCutTillLimit(pin);
      try {
        var timestamp = appendWitness(storage, fileId);
        storage.synch();
        requiredAppend(wal, segment, fileId, timestamp, null);
      } finally {
        wal.removeCutTillLimit(pin);
      }
      newWalSegment(wal);
      assertEquals(0, disk.readStartupMetadataForTesting()[12]);
      var begin = wal.begin();
      assertTrue(wal.preflightCut(wal.activeSegment()).removesSegments());
      var injected = new IOException("Required " + force + " force on clean storage");
      TestAction checkpoint = storage::makeFuzzyCheckpoint;
      withWalForceFault(wal, () -> {
        assertPersistedDirty(disk);
        if (force == RequiredForce.WAL) {
          throw injected;
        }
      }, () -> {
        switch (force) {
          case WAL ->
              assertCause(assertThrows(RuntimeException.class, checkpoint::run), injected);
          case DATA -> {
            var file = dataFile(cache);
            rewritePageBatch(file, cache);
            withDataForceFault(file, () -> {
              throw injected;
            }, () -> assertCause(assertThrows(RuntimeException.class, checkpoint::run), injected));
          }
          case DIRECTORY -> {
            seedCheckpointCoverage(disk, wal.preflightCut(wal.activeSegment()).coverageLsn());
            withDirectoryForceFault(() -> {
              throw injected;
            }, () -> assertCause(assertThrows(RuntimeException.class, checkpoint::run), injected));
          }
        }
      });
      assertAdmissionStoppedWithNestedCause(storage, injected);
      assertEquals(begin, wal.begin());
      if (forceClose) {
        storage.close(null, true);
      } else {
        storage.shutdown();
      }
      assertEquals(AbstractStorage.STATUS.CLOSED, storage.getStatus());
      assertPersistedDirty(disk);

      session.close();
      manager.forceDatabaseClose(name);
      // Restore only a valid older page. The log and the recovery marker stay intact.
      assertFalse(java.util.Arrays.equals(preimage, Files.readAllBytes(pagePath)));
      Files.write(pagePath, preimage);
      assertArrayEquals(preimage, Files.readAllBytes(pagePath));
      try (var reopened = manager.open(name, "admin", "admin")) {
        assertTrue(((AbstractStorage) reopened.getStorage()).wereDataRestoredAfterOpen());
        var reopenedDisk = (DiskStorage) reopened.getStorage();
        var reopenedId = reopenedDisk.getWriteCache().fileIdByName(
            PageFileNames.layout28(new PageFileIdentity(PageFileRole.RECORD_DATA, 104)));
        assertSharedPage(reopenedDisk, reopenedId, true);
        assertEquals("committed", reopened.computeInTx(
            tx -> (String) tx.loadEntity(rid).getProperty("marker")));
      }
    });
  }

  /** A failed marker write aborts before the first force. Retry can still release the log. */
  @Test
  public void markerWriteFailureAbortsOrderedReleaseWithoutRecording() throws Exception {
    withLayout31(storage -> {
      var disk = (DiskStorage) storage;
      var wal = storage.writeAheadLog;
      newWalSegment(wal);
      var begin = wal.begin();
      assertEquals(0, disk.readStartupMetadataForTesting()[12]);
      var injected = new IOException("Cannot write the recovery marker");
      var writes = new AtomicLong();
      storage.writeAheadLog = mock(WriteAheadLog.class, invocation -> {
        assertFalse("Marker failure must precede the WAL force",
            invocation.getMethod().getName().equals("flush"));
        return delegatesTo(wal).answer(invocation);
      });
      try {
        withMarkerWrites(disk, () -> {
          writes.incrementAndGet();
          throw injected;
        }, () -> assertCause(
            assertThrows(RuntimeException.class, storage::makeFuzzyCheckpoint), injected));
        assertEquals(1, writes.get());
        assertEquals(begin, wal.begin());
        assertNull(storage.error.get());
        storage.checkRequiredForceFailureAtAdmission();
      } finally {
        storage.writeAheadLog = wal;
      }

      // Retry before admitting a write, which would establish the dirty marker itself.
      storage.makeFuzzyCheckpoint();
      assertTrue(wal.begin().compareTo(begin) > 0);
      assertPersistedDirty(disk);
      assertWritable(storage);
    });
  }

  /** The ordered step checks copy validity under the lock held by a concurrent floor repair. */
  @Test(timeout = 90_000)
  public void orderedMarkerCheckWaitsForCleanMainRepair() throws Exception {
    withLayout31(storage -> {
      var disk = (DiskStorage) storage;
      var metadataField = field(DiskStorage.class, "startupMetadata");
      var metadata = org.mockito.Mockito.spy((StorageStartupMetadata) metadataField.get(disk));
      metadataField.set(disk, metadata);
      var lock = (ReentrantLock) field(StorageStartupMetadata.class, "lock").get(metadata);
      var wal = storage.writeAheadLog;
      newWalSegment(wal);
      var begin = wal.begin();
      storage.makeStorageDirty();
      var injected = new IOException("Cannot write main metadata");
      withMarkerWrites(disk, () -> {
        throw injected;
      }, () -> assertSame(injected, assertThrows(IOException.class, metadata::clearDirty)));

      var repaired = new CountDownLatch(1);
      var finishFloor = new CountDownLatch(1);
      var forceEntered = new AtomicBoolean();
      var checkpointThread = new AtomicReference<Thread>();
      var backup = disk.getStoragePath().resolve("dirty.flb");
      var backupFailure = new IOException("Cannot create the next backup");
      doAnswer(invocation -> {
        if (Thread.currentThread() == checkpointThread.get()) {
          assertTrue("The first durability check must hold the metadata lock",
              lock.isHeldByCurrentThread());
        }
        return invocation.callRealMethod();
      }).when(metadata).isDurablyDirty();
      storage.writeAheadLog = mock(WriteAheadLog.class, invocation -> {
        if (invocation.getMethod().getName().equals("flush")) {
          forceEntered.set(true);
          assertPersistedDirty(disk);
        }
        return delegatesTo(wal).answer(invocation);
      });
      try (var workers = Executors.newFixedThreadPool(2)) {
        try {
          var floor = workers.submit(() -> {
            try (var channels = mockStatic(FileChannel.class, CALLS_REAL_METHODS)) {
              channels.when(() -> FileChannel.open(backup, java.nio.file.StandardOpenOption.READ,
                  java.nio.file.StandardOpenOption.CREATE_NEW,
                  java.nio.file.StandardOpenOption.WRITE,
                  java.nio.file.StandardOpenOption.SYNC)).thenAnswer(invocation -> {
                    assertEquals(0, disk.readStartupMetadataForTesting()[12]);
                    repaired.countDown();
                    await(finishFloor, "allow floor publication to fail after main repair");
                    throw backupFailure;
                  });
              assertSame(backupFailure, assertThrows(IOException.class,
                  () -> metadata.publishLastTxIdFloor(metadata.getLastTxId() + 1)));
            }
            return null;
          });
          await(repaired, "floor must repair the clean main before the checkpoint");
          var boundary = wal.activeSegment();
          var checkpoint = workers.submit(() -> {
            checkpointThread.set(Thread.currentThread());
            storage.checkpointOrdered(boundary, false, false);
            return null;
          });
          var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
          while (!checkpoint.isDone() && System.nanoTime() < deadline) {
            var thread = checkpointThread.get();
            if (thread != null && lock.hasQueuedThread(thread)) {
              break;
            }
            Thread.sleep(1);
          }
          if (checkpoint.isDone()) {
            checkpoint.get();
          }
          assertNotNull(checkpointThread.get());
          assertTrue(lock.hasQueuedThread(checkpointThread.get()));
          assertFalse(forceEntered.get());
          finishFloor.countDown();
          floor.get(15, TimeUnit.SECONDS);
          checkpoint.get(15, TimeUnit.SECONDS);
          assertTrue(forceEntered.get());
          assertTrue(wal.begin().compareTo(begin) > 0);
        } finally {
          finishFloor.countDown();
        }
      } finally {
        storage.writeAheadLog = wal;
      }
    });
  }

  /** A failed backup leaves dirty intent but requires a new marker at the retry's first force. */
  @Test
  public void retryPersistsMarkerAfterBackupFailureLeavesCleanMain() throws Exception {
    withLayout31(storage -> {
      var disk = (DiskStorage) storage;
      var wal = storage.writeAheadLog;
      newWalSegment(wal);
      var begin = wal.begin();
      var clean = disk.readStartupMetadataForTesting();
      assertEquals(0, clean[12]);
      var backup = disk.getStoragePath().resolve("dirty.flb");
      Files.createDirectory(backup);
      var obstruction = Files.createFile(backup.resolve("obstruction"));
      storage.writeAheadLog = mock(WriteAheadLog.class, invocation -> {
        assertFalse("Backup failure must precede the WAL force",
            invocation.getMethod().getName().equals("flush"));
        return delegatesTo(wal).answer(invocation);
      });
      try {
        assertTrue(hasCause(assertThrows(RuntimeException.class, storage::makeFuzzyCheckpoint),
            java.nio.file.DirectoryNotEmptyException.class));
        assertArrayEquals(clean, disk.readStartupMetadataForTesting());
        assertTrue(storage.isDirty());
        assertNull(storage.error.get());
        assertEquals(begin, wal.begin());
      } finally {
        storage.writeAheadLog = wal;
        Files.delete(obstruction);
        Files.delete(backup);
      }
      withWalForceFault(wal, () -> assertPersistedDirty(disk), storage::makeFuzzyCheckpoint);
      assertTrue(wal.begin().compareTo(begin) > 0);
      assertWritable(storage);
    });
  }

  /** A clamped release and a release from dirty storage both avoid marker writes. */
  @Test
  public void clampedAndAlreadyDirtyCheckpointsDoNotWriteMarker() throws Exception {
    withLayout31(storage -> {
      var disk = (DiskStorage) storage;
      var wal = storage.writeAheadLog;
      var begin = wal.begin();
      newWalSegment(wal);
      var clean = disk.readStartupMetadataForTesting();
      assertEquals(0, clean[12]);
      wal.addCutTillLimit(begin);
      IoAction noWrite = () -> {
        throw new AssertionError("Checkpoint must not write startup metadata");
      };
      try {
        withMarkerWrites(disk, noWrite, storage::makeFuzzyCheckpoint);
        assertEquals(begin, wal.begin());
        assertArrayEquals(clean, disk.readStartupMetadataForTesting());
      } finally {
        wal.removeCutTillLimit(begin);
      }

      storage.makeStorageDirty();
      assertPersistedDirty(disk);
      withMarkerWrites(disk, noWrite, storage::makeFuzzyCheckpoint);
      assertTrue(wal.begin().compareTo(begin) > 0);
      assertPersistedDirty(disk);
    });
  }

  /** Partial releases keep recovery indicated. A full flush can clear it after real cuts. */
  @Test
  public void successfulOrderedReleasesKeepOnlyFullFlushClean() throws Exception {
    withLayout31(storage -> {
      var disk = (DiskStorage) storage;
      var wal = storage.writeAheadLog;
      for (var step : OrderedStep.values()) {
        var begin = wal.begin();
        newWalSegment(wal);
        assertEquals(0, disk.readStartupMetadataForTesting()[12]);
        runStep(storage, step);
        assertTrue(wal.begin().compareTo(begin) > 0);
        assertEquals(step != OrderedStep.FULL, storage.isDirty());
        assertEquals(step == OrderedStep.FULL ? 0 : 1, disk.readStartupMetadataForTesting()[12]);
        if (step != OrderedStep.FULL) {
          storage.synch();
          assertEquals(0, disk.readStartupMetadataForTesting()[12]);
        }
      }
    });
  }

  /** Legacy maintenance cuts the log without writing a recovery marker. */
  @Test
  public void legacyCheckpointCutsWithoutWritingMarker() throws Exception {
    withDiskSession(StorageFormat.LAYOUT_29, session -> {
      var disk = (DiskStorage) session.getStorage();
      var storage = (AbstractStorage) disk;
      var wal = storage.writeAheadLog;
      var begin = wal.begin();
      newWalSegment(wal);
      var clean = disk.readStartupMetadataForTesting();
      assertEquals(0, clean[12]);
      withMarkerWrites(disk, () -> {
        throw new AssertionError("Legacy maintenance must not write startup metadata");
      }, storage::makeFuzzyCheckpoint);
      assertTrue(wal.begin().compareTo(begin) > 0);
      assertArrayEquals(clean, disk.readStartupMetadataForTesting());
    });
  }

  /** Layout 29 keeps its maintenance behavior without checking the required-force record. */
  @Test
  public void legacyMaintenanceDoesNotCheckRecordedForceFailure() throws Exception {
    for (var step : OrderedStep.values()) {
      withDiskSession(StorageFormat.LAYOUT_29, session -> {
        var storage = (AbstractStorage) spy((DiskStorage) session.getStorage());
        var disk = (DiskStorage) storage;
        var wal = storage.writeAheadLog;
        boolean full = step == OrderedStep.FULL;
        assertEquals(StorageFormat.LAYOUT_29, storage.getStorageFormat());
        assertEquals(AbstractStorage.STATUS.OPEN, storage.getStatus());
        if (full) {
          storage.makeStorageDirty();
          assertPersistedDirty(disk);
        }
        var begin = wal.begin();
        assertNotNull(begin);
        newWalSegment(wal);
        var active = wal.activeSegment();
        assertTrue(begin.getSegment() < active);
        assertTrue(wal.nonActiveSegments().length > 0);
        var recorded = new AbstractStorage.OrderedCheckpointForceException(
            new IOException("Layout 29 maintenance control"));
        assertNull(storage.error.get());
        storage.recordRequiredForceFailure(recorded);
        try {
          assertSame(recorded, storage.error.get());
          if (full) {
            var end = wal.end();
            storage.synch();
            verify(storage, never()).flushAllData();
            assertEquals(begin, wal.begin());
            assertEquals(end, wal.end());
            assertEquals(active, wal.activeSegment());
            assertPersistedDirty(disk);

            // Public synchronization skips the full body in the generic error state.
            runLegacyFullFlushBody(storage);
            assertTrue(wal.activeSegment() > active);
            assertPersistedDirty(disk);
          } else {
            assertFalse(storage.isDirty());
            withMarkerWrites(disk, () -> {
              throw new AssertionError("Legacy maintenance must not write the recovery marker");
            }, () -> runStep(storage, step));
            assertFalse(storage.isDirty());
            assertEquals(0, disk.readStartupMetadataForTesting()[12]);
          }
          assertTrue(step + " must advance the log begin", wal.begin().compareTo(begin) > 0);
          assertSame(recorded, storage.error.get());
          verify(storage, never()).rejectRecordedForceFailure();
          verify(storage, never()).hasRecordedForceFailure();
        } finally {
          storage.error.compareAndSet(recorded, null);
        }
      });
    }
  }

  private static void runLegacyFullFlushBody(AbstractStorage storage) {
    storage.stateLock.readLock().lock();
    try {
      var operations = storage.getAtomicOperationsManager();
      var freeze = operations.freezeWriteOperations(FreezeKind.TRANSIENT_QUIESCE, null);
      try {
        storage.flushAllData();
      } finally {
        operations.unfreezeWriteOperations(freeze);
      }
    } finally {
      storage.stateLock.readLock().unlock();
    }
  }

  /** Layout 29 really truncates a tail and closes without sampling the record. */
  @Test
  public void legacyWriterAndCloseDoNotCheckRequiredForceFailure() throws Exception {
    withDiskSession(StorageFormat.LAYOUT_29, session -> {
      var disk = (DiskStorage) session.getStorage();
      var storage = (AbstractStorage) disk;
      var cache = (WOWCache) storage.getWriteCache();
      assertNull(field(WOWCache.class, "requiredForceFailed").get(cache));
      var dwl = field(WOWCache.class, "doubleWriteLog").get(cache);
      field(DoubleWriteLogGL.class, "maxSegSize").setLong(dwl, 1);
      cache.flush(addLegacyPage(storage, "legacy-first"));
      var before = segmentFiles(disk, DoubleWriteLogGL.EXTENSION);
      assertFalse(before.isEmpty());
      cache.flush(addLegacyPage(storage, "legacy-second"));
      var after = segmentFiles(disk, DoubleWriteLogGL.EXTENSION);
      assertEquals(1, after.size());
      assertTrue(Collections.disjoint(before, after));
      storage.shutdown();
      assertEquals(AbstractStorage.STATUS.CLOSED, storage.getStatus());
      assertTrue(segmentFiles(disk, DoubleWriteLogGL.EXTENSION).isEmpty());
    });
  }

  private static long addLegacyPage(AbstractStorage storage, String name) throws IOException {
    return storage.getAtomicOperationsManager().calculateInsideAtomicOperation(operation -> {
      var id = operation.addFile(PageFileNames.layout27Collection(name, PageFileRole.RECORD_DATA),
          false);
      try (var entry = operation.allocatePageForWrite(id, 0)) {
        new CollectionPage(entry).init();
      }
      return id;
    });
  }

  /** Memory vacuum dispatches maintenance without calling disk release or marker operations. */
  @Test
  public void memoryVacuumDoesNotCheckRequiredForceFailureOrWriteMarker() throws Exception {
    try (var manager = (YouTrackDBImpl) YourTracks.instance(root.toString());
        var format = StorageBirthTestSupport.selectBirthFormat(manager, "memory",
            StorageFormat.LAYOUT_31)) {
      manager.create("memory", DatabaseType.MEMORY, "admin", "admin", "admin");
      try (var session = manager.open("memory", "admin", "admin")) {
        AbstractStorage storage = org.mockito.Mockito.spy((AbstractStorage) session.getStorage());
        var wal = storage.writeAheadLog;
        var cache = storage.writeCache;
        storage.writeAheadLog =
            mock(WriteAheadLog.class, invocation -> switch (invocation.getMethod().getName()) {
              case "nonActiveSegments" -> new long[] {1};
              case "activeSegment" -> 2L;
              default -> delegatesTo(wal).answer(invocation);
            });
        var observedCache =
            mock(com.jetbrains.youtrackdb.internal.core.storage.cache.WriteCache.class,
                invocation -> invocation.getMethod().getName().equals("getMinimalNotFlushedSegment")
                    ? null : delegatesTo(cache).answer(invocation));
        storage.writeCache = observedCache;
        try {
          storage.runWALVacuum();
          org.mockito.Mockito.verify(observedCache).syncDataFiles();
          org.mockito.Mockito.verify(storage).checkpointChangedPages(2);
          org.mockito.Mockito.verify(storage, org.mockito.Mockito.never()).makeStorageDirty();
          org.mockito.Mockito.verify(storage, org.mockito.Mockito.never())
              .checkpointOrdered(2, false, false);
          org.mockito.Mockito.verify(storage, org.mockito.Mockito.never())
              .hasRecordedForceFailure();
          org.mockito.Mockito.verify(storage, org.mockito.Mockito.never())
              .rejectRecordedForceFailure();
        } finally {
          storage.writeCache = cache;
          storage.writeAheadLog = wal;
        }
      }
    }
  }

  /** A full memory flush leaves no persisted recovery marker. */
  @Test
  public void memoryFullFlushDoesNotCreateMarker() throws Exception {
    try (var manager = (YouTrackDBImpl) YourTracks.instance(root.toString());
        var format = StorageBirthTestSupport.selectBirthFormat(manager, "memory",
            StorageFormat.LAYOUT_31)) {
      manager.create("memory", DatabaseType.MEMORY, "admin", "admin", "admin");
      try (var session = manager.open("memory", "admin", "admin")) {
        var storage = (AbstractStorage) session.getStorage();
        assertEquals(StorageFormat.LAYOUT_31, storage.getStorageFormat());
        storage.synch();
        try (var paths = Files.walk(root)) {
          assertFalse(paths.anyMatch(path -> path.getFileName().toString().equals("dirty.fl")));
        }
      }
    }
  }

  private static void withMarkerWrites(DiskStorage disk, IoAction onWrite, TestAction action)
      throws Exception {
    var metadata = field(DiskStorage.class, "startupMetadata").get(disk);
    var channelField = field(StorageStartupMetadata.class, "channel");
    var channel = (FileChannel) channelField.get(metadata);
    channelField.set(metadata, mock(FileChannel.class, invocation -> {
      if (invocation.getMethod().getName().equals("write")) {
        onWrite.run();
      }
      return delegatesTo(channel).answer(invocation);
    }));
    try {
      action.run();
    } finally {
      channelField.set(metadata, channel);
    }
  }

  /** Shutdown and forced close retain recovery files when the required directory force fails. */
  @Test(timeout = 90_000)
  public void closeAfterPersistentDirectoryForceFailureRetainsRecoveryFiles() throws Exception {
    assumeFalse(IOUtils.isOsWindows());
    for (var forceClose : List.of(false, true)) {
      withDiskSession(StorageFormat.LAYOUT_31, session -> {
        var disk = (DiskStorage) session.getStorage();
        var storage = (AbstractStorage) disk;
        var manager = session.getSharedContext().getYouTrackDB();
        var name = session.getDatabaseName();
        var wal = storage.writeAheadLog;
        newWalSegment(wal);
        var rid = session.computeInTx(tx -> {
          var entity = tx.newEntity();
          entity.setProperty("marker", "committed");
          return entity.getIdentity();
        });
        storage.getWriteCache().flush();
        assertPersistedDirty(disk);
        seedCheckpointCoverage(disk, wal.preflightCut(wal.activeSegment()).coverageLsn());

        var attempted = new AtomicLong();
        var injected = new IOException("Persistent required directory force failure");
        withDirectoryForceFault(() -> {
          attempted.incrementAndGet();
          throw injected;
        }, () -> {
          assertCause(assertThrows(RuntimeException.class, storage::makeFuzzyCheckpoint), injected);
          assertCause(storage.error.get(), injected);
          assertPersistedDirty(disk);
          var dwl = segmentFiles(disk, DoubleWriteLogGL.EXTENSION);
          var segments = segmentFiles(disk, ".wal");
          assertFalse(dwl.isEmpty());
          assertFalse(segments.isEmpty());
          if (forceClose) {
            storage.close(null, true);
          } else {
            storage.shutdown();
          }
          assertEquals(1, attempted.get());
          assertEquals(AbstractStorage.STATUS.CLOSED, storage.getStatus());
          assertEquals(dwl, segmentFiles(disk, DoubleWriteLogGL.EXTENSION));
          assertEquals(segments, segmentFiles(disk, ".wal"));
          assertEquals(1, Files.readAllBytes(disk.getStoragePath().resolve("dirty.fl"))[12]);
        });

        session.close();
        manager.forceDatabaseClose(name);
        try (var reopened = manager.open(name, "admin", "admin")) {
          assertTrue(((AbstractStorage) reopened.getStorage()).wereDataRestoredAfterOpen());
          assertEquals("committed", reopened.computeInTx(
              tx -> (String) tx.loadEntity(rid).getProperty("marker")));
        }
      });
    }
  }

  /** A covered drop stays hidden on disk after failure and recovery removes it on dirty open. */
  @Test(timeout = 90_000)
  public void admittedDropRetainsHiddenFileForRecoveryAfterFailure() throws Exception {
    for (var fail : List.of(false, true)) {
      withDiskSession(StorageFormat.LAYOUT_31, session -> {
        var disk = (DiskStorage) session.getStorage();
        var storage = (AbstractStorage) disk;
        var cache = (WOWCache) storage.getWriteCache();
        var wal = storage.writeAheadLog;
        var id = prepareFailingRelease(storage, OrderedStep.FUZZY);
        var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, 100);
        var path = disk.getStoragePath().resolve(PageFileNames.layout28DiskName(identity));
        assertTrue(Files.exists(path));
        var admitted = new CountDownLatch(1);
        var finishDrop = new CountDownLatch(1);
        var operations = storage.getAtomicOperationsManager();
        // A real commit dirties the marker before either the drop or the failing step.
        var otherId = addCheckpointPage(storage, false, 101);
        cache.flush(otherId);
        assertPersistedDirty(disk);
        operations.setBeforeTimestampActionForTesting(() -> {
          admitted.countDown();
          await(finishDrop, "allow admitted drop to finish");
        });
        try (var worker = Executors.newSingleThreadExecutor()) {
          try {
            var drop = worker.submit(() -> {
              operations.executeInsideAtomicOperation(operation -> operation.deleteFile(id));
              return null;
            });
            await(admitted, "drop must pass admission");
            if (fail) {
              var injected = new IOException("Required WAL force before admitted drop");
              withWalForceFault(wal, () -> {
                throw injected;
              }, () -> assertCause(
                  assertThrows(RuntimeException.class, storage::makeFuzzyCheckpoint), injected));
              assertCause(storage.error.get(), injected);
            }
            finishDrop.countDown();
            drop.get(30, TimeUnit.SECONDS);
          } finally {
            finishDrop.countDown();
          }
        }
        assertFalse(cache.exists(id));
        assertTrue(Files.exists(path));
        var dropEnd = wal.end();
        wal.flush();
        assertTrue(wal.getFlushedLsn().compareTo(dropEnd) >= 0);
        if (!fail) {
          storage.moveToErrorStateIfNeeded(new IllegalStateException("Ordinary storage error"));
        }
        cache.flush(otherId);
        assertEquals(fail, Files.exists(path));
        if (fail) {
          cache.resumeBackgroundFlush();
          try {
            YouTrackDBEnginesManager.instance().getWowCacheFlushExecutor()
                .submit(new PeriodicFlushTask(cache)).get(30, TimeUnit.SECONDS);
          } finally {
            cache.pauseBackgroundFlush();
          }
          assertTrue(Files.exists(path));
          assertPersistedDirty(disk);
          var manager = session.getSharedContext().getYouTrackDB();
          var name = session.getDatabaseName();
          storage.shutdown();
          assertTrue(Files.exists(path));
          session.close();
          manager.forceDatabaseClose(name);
          try (var reopened = manager.open(name, "admin", "admin")) {
            assertTrue(((AbstractStorage) reopened.getStorage()).wereDataRestoredAfterOpen());
            assertFalse(Files.exists(path));
          }
        }
      });
    }
  }

  /** A second call to the recorder cannot replace the first required-force failure. */
  @Test
  public void requiredForceRecorderKeepsFirstFailure() throws Exception {
    withLayout31(storage -> {
      var first = new AbstractStorage.OrderedCheckpointForceException(new IOException("First"));
      var second = new AbstractStorage.OrderedCheckpointForceException(new IOException("Second"));
      storage.recordRequiredForceFailure(first);
      storage.recordRequiredForceFailure(second);
      assertSame(first, storage.error.get());
    });
  }

  /** Full-flush preparation can report an in-progress operation without stopping admission. */
  @Test
  public void illegalFullFlushStateDoesNotStopAdmission() throws Exception {
    withLayout31(storage -> {
      var table = storage.atomicOperationsTable;
      var wal = storage.writeAheadLog;
      var begin = wal.begin();
      storage.atomicOperationsTable = mock(AtomicOperationsTable.class, delegatesTo(table));
      doAnswer(ignored -> wal.activeSegment()).when(storage.atomicOperationsTable)
          .getSegmentEarliestOperationInProgress();
      try {
        var failure = assertThrows(IllegalStateException.class, storage::synch);
        assertTrue(failure.getMessage().contains("atomic operations in progress"));
        assertEquals(begin, wal.begin());
      } finally {
        storage.atomicOperationsTable = table;
      }
      assertWritable(storage);
    });
  }

  /** A real WAL worker force failure is classified through the flush exception chain. */
  @Test(timeout = 90_000)
  public void realWalForceFailureRecordsIoButNotWorkerInterruption() throws Exception {
    for (var interrupted : List.of(false, true)) {
      withLayout31(storage -> {
        prepareFailingRelease(storage, OrderedStep.FUZZY);
        var begin = storage.writeAheadLog.begin();
        IOException injected = interrupted
            ? new ClosedByInterruptException() : new IOException("Injected WAL file force failure");
        withWalForceFault(storage.writeAheadLog, () -> {
          throw injected;
        }, () -> {
          var result = runOnWorker(storage::makeFuzzyCheckpoint);
          assertCause(result.failure(), injected);
          assertFalse("The worker did not interrupt the checkpoint thread", result.interrupted());
          assertTrue(hasCause(result.failure(),
              AbstractStorage.OrderedCheckpointForceException.class));
          assertEquals(begin, storage.writeAheadLog.begin());
          if (interrupted) {
            assertWritable(storage);
          } else {
            assertAdmissionStoppedWithNestedCause(storage, injected);
          }
        });
      });
    }
  }

  private static void withWalForceFault(WriteAheadLog wal, IoAction force, TestAction action)
      throws Exception {
    var fileField = field(CASDiskWriteAheadLog.class, "walFile");
    var futureField = field(CASDiskWriteAheadLog.class, "writeFuture");
    var file = fileField.get(wal);
    var future = futureField.get(wal);
    assertTrue(file instanceof WALChannelFile);
    var channelField = field(WALChannelFile.class, "channel");
    var channel = (FileChannel) channelField.get(file);
    var hit = new AtomicBoolean();
    channelField.set(file, mock(FileChannel.class, invocation -> {
      if (invocation.getMethod().getName().equals("force") && hit.compareAndSet(false, true)) {
        force.run();
      }
      return delegatesTo(channel).answer(invocation);
    }));
    try {
      action.run();
      assertTrue("The real WAL flush must reach the channel force", hit.get());
    } finally {
      channelField.set(file, channel);
      // Do not let the fixture's failed force future interfere with WAL close.
      futureField.set(wal, future);
    }
  }

  @FunctionalInterface
  private interface IoAction {

    void run() throws IOException;
  }

  @FunctionalInterface
  private interface TestAction {

    void run() throws Exception;
  }

  /** A legacy checkpoint reports a failed data force without recording a write stop. */
  @Test
  public void failedLegacyDataForceLeavesStorageWritable() throws Exception {
    withDiskSession(StorageFormat.LAYOUT_29, session -> {
      var storage = (AbstractStorage) session.getStorage();
      var cache = (WOWCache) storage.getWriteCache();
      var file = dataFile(cache);
      rewritePageBatch(file, cache);
      newWalSegment(storage.writeAheadLog);
      var begin = storage.writeAheadLog.begin();
      var injected = new IOException("Injected legacy data force failure");
      withDataForceFault(file, () -> {
        throw injected;
      }, () -> {
        assertCause(assertThrows(RuntimeException.class, storage::makeFuzzyCheckpoint), injected);
        assertEquals(begin, storage.writeAheadLog.begin());
      });
      assertWritable(storage);
    });
  }

  /** An interrupted ordered data force leaves admission open. */
  @Test
  public void interruptedDataForceLeavesStorageWritable() throws Exception {
    for (var interruption : List.of(new ClosedByInterruptException(),
        new IOException("Interrupted data force", new InterruptedException()))) {
      withLayout31(storage -> {
        var file = dirtyCheckpointFile(storage);
        var begin = storage.writeAheadLog.begin();
        withDataForceFault(file, () -> {
          throw interruption;
        }, () -> assertCause(
            assertThrows(RuntimeException.class, storage::makeFuzzyCheckpoint), interruption));
        assertEquals(begin, storage.writeAheadLog.begin());
        assertWritable(storage);
      });
    }
  }

  /** Neither opening the ordered directory channel nor an interrupted force stops writes. */
  @Test
  public void directoryOpenFailureAndInterruptedDirectoryForceLeaveStorageWritable()
      throws Exception {
    var openFailure = new IOException("Injected directory open failure");
    for (var injected : List.of(openFailure, new ClosedByInterruptException(),
        new IOException("Interrupted directory force", new InterruptedException()))) {
      withLayout31(storage -> {
        prepareFailingRelease(storage, OrderedStep.FUZZY);
        var disk = (DiskStorage) storage;
        var wal = storage.writeAheadLog;
        seedCheckpointCoverage(disk, wal.begin(wal.activeSegment()));
        var begin = wal.begin();
        try (var ignored = ChangedPageTrackerCheckpointTest
            .observeFilesystem(invocation -> switch (invocation.getMethod().getName()) {
              case "windows" -> false;
              case "openFolder" -> {
                if (injected == openFailure) {
                  throw injected;
                }
                yield mock(FileChannel.class, call -> {
                  if (call.getMethod().getName().equals("force")) {
                    throw injected;
                  }
                  return null;
                });
              }
              default -> invocation.callRealMethod();
            })) {
          assertCause(assertThrows(RuntimeException.class, storage::makeFuzzyCheckpoint), injected);
        }
        assertEquals(begin, wal.begin());
        assertWritable(storage);
      });
    }
  }

  /** A writer parked by full sync sees a force failure recorded before the freeze ends. */
  @Test(timeout = 90_000)
  public void waitingWriterChecksForFailureAfterFullFlushReleasesFreeze() throws Exception {
    withLayout31(storage -> {
      var id = prepareFailingRelease(storage, OrderedStep.FULL);
      var cache = (WOWCache) storage.getWriteCache();
      var file = (AsyncFile) handles(cache).get(id);
      var wal = storage.writeAheadLog;
      var forceEntered = new CountDownLatch(1);
      var failForce = new CountDownLatch(1);
      var injected = new IOException("Injected full-flush data force failure");
      var writerThread = new AtomicReference<Thread>();
      var operations = storage.getAtomicOperationsManager();
      var freezer = writeFreezer(storage);
      storage.writeAheadLog = mock(WriteAheadLog.class, invocation -> {
        var result = delegatesTo(wal).answer(invocation);
        if (invocation.getMethod().getName().equals("preflightCut")) {
          rewritePageBatch(file, cache);
        }
        return result;
      });
      try {
        withDataForceFault(file, () -> {
          forceEntered.countDown();
          await(failForce, "fail the force after the writer parks");
          throw injected;
        }, () -> {
          var workers = Executors.newFixedThreadPool(2, task -> {
            var worker = new Thread(task, "checkpoint-admission-test");
            worker.setDaemon(true);
            return worker;
          });
          try {
            var flush = workers.submit(
                () -> assertThrows(RuntimeException.class, storage::synch));
            await(forceEntered, "full flush must reach the required force");
            var writer = workers.submit(() -> {
              writerThread.set(Thread.currentThread());
              return assertThrows(StorageException.class,
                  () -> operations.calculateInsideAtomicOperation(operation -> 1));
            });
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (writerThread.get() == null
                || LockSupport.getBlocker(writerThread.get()) != freezer) {
              assertTrue("writer must park at the freezer", System.nanoTime() < deadline);
              Thread.sleep(1);
            }
            assertNull(storage.error.get());
            failForce.countDown();
            assertCause(flush.get(30, TimeUnit.SECONDS), injected);
            var rejected = writer.get(30, TimeUnit.SECONDS);
            assertNotNull(storage.error.get());
            assertCause(rejected, storage.error.get());
            assertFreezerBalanced(storage);
          } finally {
            failForce.countDown();
            // A writer still parked at a broken freezer cannot trap test teardown.
            workers.shutdownNow();
            assertTrue("checkpoint workers must terminate", workers.awaitTermination(
                10, TimeUnit.SECONDS));
          }
        });
      } finally {
        storage.writeAheadLog = wal;
      }
    });
  }

  /** An already admitted session commit publishes despite a concurrent required-force failure. */
  @Test(timeout = 90_000)
  public void admittedSessionCommitCompletesAndLaterCommitIsRejected() throws Exception {
    withDiskSession(StorageFormat.LAYOUT_31, session -> {
      var storage = (AbstractStorage) session.getStorage();
      var file = dirtyCheckpointFile(storage);
      var readyToApply = new CountDownLatch(1);
      var finishCommit = new CountDownLatch(1);
      var injected = new IOException("Injected checkpoint data force failure");
      var entered = new AtomicBoolean();
      session.begin();
      var entity = session.getActiveTransaction().newEntity();
      entity.setProperty("marker", "admitted");
      AtomicOperationTestBridge.installPageApplyHook(
          session.getActiveTransaction().getAtomicOperation(),
          new AtomicOperationTestBridge.TestPageApplyHook() {
            @Override
            public void beforePageApply(long fileId, long pageIndex) {
              if (entered.compareAndSet(false, true)) {
                readyToApply.countDown();
                await(finishCommit, "publish the admitted commit");
              }
            }
          });
      try (var worker = Executors.newSingleThreadExecutor()) {
        var checkpoint = worker.submit(() -> {
          try {
            await(readyToApply, "session commit must reach page publication");
            withDataForceFault(file, () -> {
              throw injected;
            }, () -> assertCause(
                assertThrows(RuntimeException.class, storage::makeFuzzyCheckpoint), injected));
            assertCause(storage.error.get(), injected);
          } finally {
            finishCommit.countDown();
          }
          return null;
        });
        session.commit();
        checkpoint.get(30, TimeUnit.SECONDS);
      }
      var rejected = assertThrows(RuntimeException.class,
          () -> session.executeInTx(transaction -> transaction.newEntity().setProperty(
              "marker", "rejected")));
      assertCause(rejected, storage.error.get());
      session.getLocalCache().clear();
      assertEquals("admitted", session.computeInTx(transaction -> (String) transaction
          .loadEntity(entity.getIdentity()).getProperty("marker")));
    });
  }

  /** Stopped layout 31 serves reads and reloads metadata without writing a clean marker. */
  @Test
  public void successfulReadsAndMetadataReloadAfterRequiredForceFailure() throws Exception {
    assertReadsWithoutMarkerWrites(false);
  }

  /** Stopped layout 31 reads and reloads even if a marker write would fail. */
  @Test
  public void readsAndReloadSucceedWhenMarkerWritesWouldFail() throws Exception {
    assertReadsWithoutMarkerWrites(true);
  }

  private void assertReadsWithoutMarkerWrites(boolean failWrites) throws Exception {
    withDiskSession(StorageFormat.LAYOUT_31, session -> {
      var storage = (AbstractStorage) session.getStorage();
      var schemaClass = session.getMetadata().getSchema().createClass("ReadAfterStop");
      schemaClass.createProperty("marker", PropertyType.STRING);
      var indexName = "ReadAfterStop.marker";
      schemaClass.createIndex(indexName, SchemaClass.INDEX_TYPE.NOTUNIQUE, "marker");
      var indexes = session.getSharedContext().getIndexManager();
      var descriptor = indexes.getIndex(indexName).getIdentity();
      var lifecycle = session.computeInTx(
          transaction -> transaction.loadEntity(descriptor).getLink(Index.LIFECYCLE_RECORD));
      var store = storage.getIndexBuildStateStore();
      var expected = store.read(descriptor, lifecycle);
      var record = session.computeInTx(transaction -> {
        var entity = transaction.newEntity();
        entity.setProperty("marker", "readable");
        return entity.getIdentity();
      });
      var file = dirtyCheckpointFile(storage);
      var injected = new IOException("Injected force failure before metadata reload");
      withDataForceFault(file, () -> {
        throw injected;
      }, () -> assertCause(
          assertThrows(RuntimeException.class, storage::makeFuzzyCheckpoint), injected));
      assertAdmissionStopped(storage, injected);
      var disk = (DiskStorage) storage;
      var originalMetadata = disk.readStartupMetadataForTesting();
      assertTrue(storage.isDirty());
      assertEquals(1, originalMetadata[12]);
      var metadata = field(DiskStorage.class, "startupMetadata").get(storage);
      var channelField = field(StorageStartupMetadata.class, "channel");
      var channel = (FileChannel) channelField.get(metadata);
      var writes = new AtomicLong();
      channelField.set(metadata, mock(FileChannel.class, invocation -> {
        if (invocation.getMethod().getName().equals("write")) {
          writes.incrementAndGet();
          if (failWrites) {
            throw new IOException("Unexpected recovery indication write");
          }
        }
        return delegatesTo(channel).answer(invocation);
      }));
      try {
        var actual = store.read(descriptor, lifecycle);
        assertEquals(expected.buildState(), actual.buildState());
        assertEquals(expected.recordVersion(), actual.recordVersion());
        assertEquals(0, writes.get());
        assertArrayEquals(originalMetadata, disk.readStartupMetadataForTesting());
        assertTrue(storage.isDirty());

        session.reload();
        assertNotNull(indexes.getIndex(indexName));
        assertEquals(descriptor, indexes.getIndex(indexName).getIdentity());
        session.getLocalCache().clear();
        assertEquals("readable", session.computeInTx(
            transaction -> (String) transaction.loadEntity(record).getProperty("marker")));
        assertAdmissionStopped(storage, injected);
        assertEquals(0, writes.get());
        assertArrayEquals(originalMetadata, disk.readStartupMetadataForTesting());
        assertTrue(storage.isDirty());
      } finally {
        channelField.set(metadata, channel);
      }
    });
  }

  /** A standalone layout 29 lifecycle read uses the legacy wrapper and dirties the marker. */
  @Test
  public void legacyLifecycleReadWritesRecoveryIndication() throws Exception {
    withDiskSession(StorageFormat.LAYOUT_29, session -> {
      var storage = (AbstractStorage) session.getStorage();
      var disk = (DiskStorage) storage;
      var schemaClass = session.getMetadata().getSchema().createClass("LegacyLifecycle");
      schemaClass.createProperty("marker", PropertyType.STRING);
      var indexName = "LegacyLifecycle.marker";
      schemaClass.createIndex(indexName, SchemaClass.INDEX_TYPE.NOTUNIQUE, "marker");
      var descriptor = session.getSharedContext().getIndexManager().getIndex(indexName)
          .getIdentity();
      var lifecycle = session.computeInTx(
          transaction -> transaction.loadEntity(descriptor).getLink(Index.LIFECYCLE_RECORD));
      var store = storage.getIndexBuildStateStore();
      var expected = store.read(descriptor, lifecycle);
      storage.synch();
      assertFalse(storage.isDirty());
      assertEquals(0, disk.readStartupMetadataForTesting()[12]);

      assertEquals(expected, store.read(descriptor, lifecycle));

      assertTrue(storage.isDirty());
      assertEquals(1, disk.readStartupMetadataForTesting()[12]);
    });
  }

  private static AsyncFile dirtyCheckpointFile(AbstractStorage storage) throws Exception {
    var id = prepareFailingRelease(storage, OrderedStep.FUZZY);
    var cache = (WOWCache) storage.getWriteCache();
    var file = (AsyncFile) handles(cache).get(id);
    rewritePageBatch(file, cache);
    return file;
  }

  private static void withDataForceFault(AsyncFile file, IoAction force, TestAction action)
      throws Exception {
    var channelField = field(AsyncFile.class, "fileChannel");
    var channel = channelField.get(file);
    channelField.set(file, mock(AsynchronousFileChannel.class, invocation -> {
      if (invocation.getMethod().getName().equals("force")) {
        force.run();
      }
      return delegatesTo(channel).answer(invocation);
    }));
    try {
      action.run();
    } finally {
      channelField.set(file, channel);
    }
  }

  private static void assertAdmissionStoppedWithNestedCause(AbstractStorage storage,
      Throwable injected) throws ReflectiveOperationException {
    assertCause(storage.error.get(), injected);
    assertAdmissionStopped(storage, null);
  }

  private static void assertAdmissionStopped(AbstractStorage storage, Throwable injected)
      throws ReflectiveOperationException {
    var recorded = storage.error.get();
    assertTrue(recorded instanceof AbstractStorage.OrderedCheckpointForceException);
    if (injected != null) {
      assertSame(injected, recorded.getCause());
    }
    var rejected = assertThrows(StorageException.class,
        () -> storage.getAtomicOperationsManager().executeInsideAtomicOperation(operation -> {
          throw new AssertionError("Rejected write entered the operation body");
        }));
    assertSame(recorded, rejected.getCause().getCause());
    assertSame(recorded, assertThrows(StorageException.class, storage::checkErrorState)
        .getCause());
    assertSame(recorded, storage.error.get());
    assertFreezerBalanced(storage);
  }

  private static OperationsFreezer writeFreezer(AbstractStorage storage)
      throws ReflectiveOperationException {
    return (OperationsFreezer) field(AtomicOperationsManager.class, "writeOperationsFreezer")
        .get(storage.getAtomicOperationsManager());
  }

  private static void assertFreezerBalanced(AbstractStorage storage)
      throws ReflectiveOperationException {
    var active = (LongAdder) field(OperationsFreezer.class, "operationsCount")
        .get(writeFreezer(storage));
    assertEquals("Rejected admission must repay its freezer entry", 0, active.sum());
  }

  private static void assertCause(Throwable failure, Throwable expected) {
    assertNotNull("Expected cause must exist", expected);
    for (var cause = failure; cause != null; cause = cause.getCause()) {
      if (cause == expected) {
        return;
      }
    }
    throw new AssertionError("Failure does not contain the expected cause " + expected, failure);
  }

  private static void assertWritable(AbstractStorage storage) throws IOException {
    assertNull(storage.error.get());
    assertEquals(1, (int) storage.getAtomicOperationsManager()
        .calculateInsideAtomicOperation(operation -> 1));
  }

  private static long prepareFailingRelease(AbstractStorage storage, OrderedStep step)
      throws Exception {
    var id = addCheckpointPage(storage, false);
    storage.synch();
    if (step == OrderedStep.FULL) {
      storage.makeStorageDirty();
    } else {
      newWalSegment(storage.writeAheadLog);
    }
    return id;
  }

  private static AsynchronousFileChannel observeForces(Object channel, Runnable onForce) {
    return mock(AsynchronousFileChannel.class, invocation -> {
      if (invocation.getMethod().getName().equals("force")) {
        onForce.run();
      }
      return delegatesTo(channel).answer(invocation);
    });
  }

  private static ClosableLinkedContainer<?, ?> observeInventoryVisits(
      ClosableLinkedContainer<Long, File> original, long id, Thread stepThread,
      List<String> events) {
    return mock(ClosableLinkedContainer.class, invocation -> {
      if (invocation.getMethod().getName().equals("acquire")
          && invocation.getArgument(0).equals(id)) {
        events.add(Thread.currentThread() == stepThread ? "visit" : "prep-visit");
      }
      return delegatesTo(original).answer(invocation);
    });
  }

  private static void runStep(AbstractStorage storage, OrderedStep step) {
    switch (step) {
      case FUZZY -> storage.makeFuzzyCheckpoint();
      case VACUUM -> storage.runWALVacuum();
      case FULL -> storage.synch();
    }
  }

  private static void runMaintenance(AbstractStorage storage, OrderedStep step) {
    if (step == OrderedStep.FUZZY) {
      storage.makeFuzzyCheckpoint();
    } else {
      assertEquals(OrderedStep.VACUUM, step);
      storage.runWALVacuum();
    }
  }

  private static boolean hasCause(Throwable failure, Class<? extends Throwable> type) {
    for (var cause = failure; cause != null; cause = cause.getCause()) {
      if (type.isInstance(cause)) {
        return true;
      }
    }
    return false;
  }

  private static WorkerResult runOnWorker(Runnable step) throws Exception {
    try (var worker = Executors.newSingleThreadExecutor()) {
      return worker.submit(() -> captureWorkerResult(step)).get(30, TimeUnit.SECONDS);
    }
  }

  private static WorkerResult captureWorkerResult(Runnable step) {
    Throwable failure = null;
    boolean interrupted;
    try {
      step.run();
    } catch (Throwable thrown) {
      failure = thrown;
    } finally {
      interrupted = Thread.interrupted();
    }
    return new WorkerResult(failure, interrupted);
  }

  private record WorkerResult(Throwable failure, boolean interrupted) {
  }

  private enum HandleFailure {
    INTERRUPT, NO_HANDLE, REOPEN_FAILURE
  }

  /** Two releasing steps serialize. A released reader limit cannot raise the first cut. */
  @Test(timeout = 90_000)
  public void checkpointsSerializeAndKeepPositiveCutWhileWriterMakesProgress() throws Exception {
    withLayout31(storage -> {
      var cache = (WOWCache) storage.getWriteCache();
      var id = addCheckpointPage(storage, false);
      storage.synch();
      var wal = storage.writeAheadLog;
      var begin = wal.begin();
      newWalSegment(wal);
      var retain = wal.begin(wal.activeSegment());
      newWalSegment(wal);
      var anchor = wal.activeSegment();
      wal.addCutTillLimit(retain);
      var firstLimit = new CountDownLatch(1);
      var finishFirst = new CountDownLatch(1);
      var secondAtLock = new CountDownLatch(1);
      var secondLimit = new CountDownLatch(1);
      var finishSecond = new CountDownLatch(1);
      var cutRoutes = new AtomicLong();
      storage.writeAheadLog = mock(WriteAheadLog.class, invocation -> {
        var result = delegatesTo(wal).answer(invocation);
        if (invocation.getMethod().getName().equals("preflightCut")) {
          var limit = (WriteAheadLog.CutPreflight) result;
          assertTrue(limit.removesSegments());
          if (cutRoutes.getAndIncrement() == 0) {
            assertEquals(retain.getSegment(), limit.effectiveBoundary());
            firstLimit.countDown();
            await(finishFirst, "release first checkpoint after its cut is fixed");
          } else {
            secondLimit.countDown();
            await(finishSecond, "release second checkpoint after checking the first cut");
          }
        }
        return result;
      });
      var heldReaderLimit = true;
      try (var workers = Executors.newFixedThreadPool(3)) {
        try {
          var first = workers.submit(storage::makeFuzzyCheckpoint);
          await(firstLimit, "first checkpoint must preflight its real positive cut");
          wal.removeCutTillLimit(retain);
          heldReaderLimit = false;
          assertEquals(anchor, wal.preflightCut(anchor).effectiveBoundary());

          var operations = storage.getAtomicOperationsManager();
          operations.executeInsideAtomicOperation(operation -> {
            try (var page = operation.loadPageForWrite(id, 0, 1, true)) {
              new CollectionPage(page).appendRecord(operation.getCommitTs(), PAYLOAD, -1,
                  IntSets.EMPTY_SET);
            }
          });
          var writer = workers.submit(() -> cache.flush(id));
          writer.get(15, TimeUnit.SECONDS);
          assertEquals(null, cache.getMinimalNotFlushedSegment());
          assertEquals(begin, wal.begin());

          var lock = (ReentrantLock) field(DiskStorage.class, "orderedCheckpointLock").get(storage);
          var secondThread = new AtomicReference<Thread>();
          storage.setAfterMaintenanceFloorActionForTesting(ignored -> {
            secondThread.set(Thread.currentThread());
            secondAtLock.countDown();
          });
          var second = workers.submit(storage::runWALVacuum);
          await(secondAtLock, "vacuum must finish preparation while fuzzy checkpoint is held");
          var queueDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
          while (!lock.hasQueuedThread(secondThread.get()) && secondLimit.getCount() != 0
              && !second.isDone() && System.nanoTime() < queueDeadline) {
            Thread.sleep(1);
          }
          assertTrue("vacuum must queue on the lock before the first checkpoint releases",
              lock.hasQueuedThread(secondThread.get()));
          assertEquals("vacuum cannot preflight while the lock is held", 1, secondLimit.getCount());
          finishFirst.countDown();
          first.get(30, TimeUnit.SECONDS);
          await(secondLimit, "vacuum must proceed after the first checkpoint releases");
          assertEquals(retain.getSegment(), wal.begin().getSegment());
          finishSecond.countDown();
          second.get(30, TimeUnit.SECONDS);
          assertEquals(anchor, wal.begin().getSegment());
        } finally {
          finishFirst.countDown();
          finishSecond.countDown();
        }
      } finally {
        if (heldReaderLimit) {
          wal.removeCutTillLimit(retain);
        }
        storage.clearCheckpointActionsForTesting();
        storage.writeAheadLog = wal;
      }
    });
  }

  private static long addCheckpointPage(AbstractStorage storage, boolean nonDurable)
      throws Exception {
    return addCheckpointPage(storage, nonDurable, 100);
  }

  private static long addCheckpointPage(AbstractStorage storage, boolean nonDurable, int number)
      throws Exception {
    return storage.getAtomicOperationsManager().calculateInsideAtomicOperation(operation -> {
      var identity = new PageFileIdentity(PageFileRole.RECORD_DATA, number);
      var id = operation.addFile(PageFileNames.layout28(identity), nonDurable);
      try (var entry = operation.allocatePageForWrite(id, 0)) {
        new CollectionPage(entry).init();
      }
      return id;
    });
  }

  private static void newWalSegment(WriteAheadLog wal) throws IOException {
    wal.appendNewSegment();
    wal.log(new EmptyWALRecord());
    wal.flush();
  }

  private void withLayout31(CheckpointTest test) throws Exception {
    withDiskSession(StorageFormat.LAYOUT_31,
        session -> test.run((AbstractStorage) session.getStorage()));
  }

  private void withDiskSession(StorageFormat format, SessionTest test) throws Exception {
    withDiskSession(format, true, test);
  }

  private void withDiskSession(StorageFormat format, boolean doubleWriteLog, SessionTest test)
      throws Exception {
    var database = DATABASE + Long.toUnsignedString(System.nanoTime());
    var config = checkpointConfig(true);
    if (!doubleWriteLog) {
      config.setProperty(GlobalConfiguration.STORAGE_USE_DOUBLE_WRITE_LOG.getKey(), false);
    }
    // WAL worker force faults belong to the explicitly scheduled checkpoint.
    config.setProperty(GlobalConfiguration.WAL_COMMIT_TIMEOUT.getKey(), 3_600_000);
    try (
        var manager = (YouTrackDBImpl) YourTracks.instance(root.toString(), config);
        var selection = StorageBirthTestSupport.selectBirthFormat(manager, database, format)) {
      manager.create(database, DatabaseType.DISK, "admin", "admin", "admin");
      try (var session = manager.open(database, "admin", "admin")) {
        var storage = (AbstractStorage) session.getStorage();
        var cache = storage.getWriteCache();
        cache.pauseBackgroundFlush();
        try {
          storage.synch();
          test.run(session);
        } finally {
          cache.resumeBackgroundFlush();
        }
      }
    }
  }

  @FunctionalInterface
  private interface CheckpointTest {
    void run(AbstractStorage storage) throws Exception;
  }

  @FunctionalInterface
  private interface SessionTest {
    void run(DatabaseSessionEmbedded session) throws Exception;
  }

  private enum OrderedStep {
    FUZZY, VACUUM, FULL
  }

  /**
   * The product task cuts real segment files through the changed-page tracker. A second
   * execution with no old segments counts a run and time, but not another removal run.
   */
  @Test(timeout = 90_000)
  public void vacuumMetricsFollowRealSegmentDeletionAndNoRemoval() throws Exception {
    final var config = new BaseConfiguration();
    config.setProperty(GlobalConfiguration.WAL_KEEP_SINGLE_SEGMENT.getKey(), false);
    config.setProperty(GlobalConfiguration.WAL_FUZZY_CHECKPOINT_INTERVAL.getKey(), 3600);
    config.setProperty(GlobalConfiguration.STORAGE_COLLECTION_GC_PAUSE_INTERVAL.getKey(), 3600);
    config.setProperty(GlobalConfiguration.WAL_SEGMENTS_INTERVAL.getKey(), 3600);
    try (var manager = (YouTrackDBImpl) YourTracks.instance(root.toString(), config)) {
      manager.create(DATABASE, DatabaseType.DISK, "admin", "admin", "admin");
      try (var session = manager.open(DATABASE, "admin", "admin")) {
        final var storage = (DiskStorage) session.getStorage();
        final var wal = storage.getWALInstance();
        final var cache = storage.getWriteCache();
        cache.pauseBackgroundFlush();
        try {
          storage.synch();
          wal.appendNewSegment();
          wal.flush();
          final var oldSegments = wal.nonActiveSegments();
          assertTrue(oldSegments.length > 0);
          final var paths = java.util.Arrays.stream(oldSegments)
              .mapToObj(segment -> storage.getStoragePath().resolve(
                  ContextConfiguration.WAL_DEFAULT_NAME + "." + segment + ".wal"))
              .toList();
          for (var path : paths) {
            assertTrue(Files.exists(path));
          }
          final var metrics = com.jetbrains.youtrackdb.internal.core.YouTrackDBEnginesManager
              .instance().getMetricsRegistry();
          final var runs = metrics.databaseMetric(
              com.jetbrains.youtrackdb.internal.common.profiler.metrics.CoreMetrics.WAL_VACUUM_RUN_COUNT,
              storage.getName());
          final var time = metrics.databaseMetric(
              com.jetbrains.youtrackdb.internal.common.profiler.metrics.CoreMetrics.WAL_VACUUM_TIME_NANOS,
              storage.getName());
          final var removals = metrics.databaseMetric(
              com.jetbrains.youtrackdb.internal.common.profiler.metrics.CoreMetrics.WAL_VACUUM_REMOVAL_RUN_COUNT,
              storage.getName());
          final long beforeRuns = runs.getValue();
          final long beforeTime = time.getValue();
          final long beforeRemovals = removals.getValue();
          final var task = new WALVacuum(storage);
          task.run();
          for (var path : paths) {
            assertFalse("vacuum must delete " + path, Files.exists(path));
          }
          assertEquals(beforeRuns + 1, runs.getValue().longValue());
          assertTrue(time.getValue() > beforeTime);
          assertEquals(beforeRemovals + 1, removals.getValue().longValue());
          final long afterRemovalTime = time.getValue();
          task.run();
          assertEquals(beforeRuns + 2, runs.getValue().longValue());
          assertTrue(time.getValue() > afterRemovalTime);
          assertEquals(beforeRemovals + 1, removals.getValue().longValue());
        } finally {
          cache.resumeBackgroundFlush();
        }
      }
    }
  }

  /**
   * Vacuum samples an empty real operation table, then a writer registers in S and logs a
   * real append plus its commit record before publishing any page. WAL rotates to S+1.
   * Vacuum must retain S even though its table observation and later cache observation are
   * empty. The serialized record identifies the operation, file, page, initial LSN and payload.
   * The unchanged data file and shared page prove that the append still needs WAL recovery.
   * This tests segment retention, not power-loss recovery.
   */
  @Test(timeout = 90_000)
  public void vacuumRetainsRequiredPageRecordFromWriterRegisteredAfterTableSample()
      throws Exception {
    final var config = new BaseConfiguration();
    config.setProperty(GlobalConfiguration.WAL_KEEP_SINGLE_SEGMENT.getKey(), false);
    // Only the explicitly scheduled vacuum may maintain this fixture during the test.
    config.setProperty(GlobalConfiguration.WAL_FUZZY_CHECKPOINT_INTERVAL.getKey(), 3600);
    config.setProperty(GlobalConfiguration.STORAGE_COLLECTION_GC_PAUSE_INTERVAL.getKey(), 3600);
    config.setProperty(GlobalConfiguration.WAL_SEGMENTS_INTERVAL.getKey(), 3600);
    try (var manager = (YouTrackDBImpl) YourTracks.instance(root.toString(), config)) {
      manager.create(DATABASE, DatabaseType.DISK, "admin", "admin", "admin");
      try (var session = manager.open(DATABASE, "admin", "admin")) {
        final var storage = (DiskStorage) session.getStorage();
        final var cache = storage.getWriteCache();
        final var wal = storage.getWALInstance();
        cache.pauseBackgroundFlush();
        try {
          final var operations = storage.getAtomicOperationsManager();
          // Use a durable, initialized page. Only this test writes its file.
          final long fileId = operations.calculateInsideAtomicOperation(operation -> {
            final var id = operation.addFile(DATA_FILE, false);
            try (var entry = operation.allocatePageForWrite(id, 0)) {
              new CollectionPage(entry).init();
            }
            return id;
          });
          storage.synch();
          // Resolve the cache mapping because logical names can differ from physical names.
          final var nativeFileName = cache.nativeFileNameById(fileId);
          assertNotNull("initialized file must have a physical cache mapping", nativeFileName);
          final var dataPath = storage.getStoragePath().resolve(nativeFileName);
          final var persistedPage = Files.readAllBytes(dataPath);
          final var originalTable = storage.atomicOperationsTable;
          assertEquals(-1, originalTable.getSegmentEarliestNotPersistedOperation());
          assertEquals(null, cache.getMinimalNotFlushedSegment());
          wal.appendNewSegment();
          wal.flush();
          final var segment = wal.activeSegment();
          assertTrue(wal.nonActiveSegments().length > 0);

          final var sampled = new CountDownLatch(1);
          final var resumeVacuum = new CountDownLatch(1);
          final var beforePageApply = new CountDownLatch(1);
          final var publishPage = new CountDownLatch(1);
          final var commitTs = new AtomicLong(-1);
          final var tableObservation = new AtomicLong(Long.MIN_VALUE);
          // Delegate to the same backing table used by the manager. Do not fabricate owners
          // or cut results. Park only after the real table has completed its observation.
          final var observedTable = mock(AtomicOperationsTable.class, delegatesTo(originalTable));
          doAnswer(invocation -> {
            final var observed = originalTable.getSegmentEarliestNotPersistedOperation();
            tableObservation.set(observed);
            sampled.countDown();
            await(resumeVacuum, "vacuum table observation must be released");
            return observed;
          }).when(observedTable).getSegmentEarliestNotPersistedOperation();
          storage.atomicOperationsTable = observedTable;
          try (var workers = Executors.newFixedThreadPool(2);
              var logs = LogRecordCollector.attachTo(storage.getClass())) {
            final var vacuum = workers.submit(((AbstractStorage) storage)::runWALVacuum);
            java.util.concurrent.Future<?> writer = null;
            try {
              assertTrue("vacuum must complete its real table sample",
                  sampled.await(30, TimeUnit.SECONDS));
              assertEquals(-1, tableObservation.get());
              writer = workers.submit(() -> {
                operations.executeInsideAtomicOperation(operation -> {
                  commitTs.set(operation.getCommitTs());
                  try (var entry = operation.loadPageForWrite(fileId, 0, 1, true)) {
                    assertEquals(0, new CollectionPage(entry).appendRecord(
                        commitTs.get(), PAYLOAD, -1, IntSets.EMPTY_SET));
                  }
                  AtomicOperationTestBridge.installPageApplyHook(operation,
                      new AtomicOperationTestBridge.TestPageApplyHook() {
                        @Override
                        public void beforePageApply(long appliedFile, long pageIndex) {
                          assertEquals(fileId, appliedFile);
                          assertEquals(0, pageIndex);
                          beforePageApply.countDown();
                          await(publishPage, "writer page publication must be released");
                        }
                      });
                });
                return null;
              });
              assertTrue("writer must log its commit before shared page publication",
                  beforePageApply.await(30, TimeUnit.SECONDS));
              assertEquals(segment, originalTable.getSegmentEarliestNotPersistedOperation());
              assertEquals(null, cache.getMinimalNotFlushedSegment());
              wal.flush();
              final var record = requiredAppend(wal, segment, fileId, commitTs.get(), null);
              assertSharedPage(storage, fileId, false);
              assertArrayEquals(persistedPage, Files.readAllBytes(dataPath));
              final var segmentPath = storage.getStoragePath().resolve(
                  ContextConfiguration.WAL_DEFAULT_NAME + "." + segment + ".wal");
              assertTrue("required segment must exist before vacuum", Files.exists(segmentPath));
              wal.appendNewSegment();
              wal.flush();
              assertEquals(segment + 1, wal.activeSegment());

              resumeVacuum.countDown();
              vacuum.get(30, TimeUnit.SECONDS);
              assertFalse("vacuum must complete without a swallowed maintenance failure",
                  logs.messages().stream().anyMatch(message -> message.startsWith("SEVERE")
                      && message.contains("fuzzy checkpoint")));
              assertSharedPage(storage, fileId, false);
              assertArrayEquals("vacuum cannot persist private changes", persistedPage,
                  Files.readAllBytes(dataPath));
              assertTrue("vacuum deleted required segment " + segment
                  + " containing append " + record + " for operation " + commitTs.get()
                  + ", file " + fileId + ", page 0 while its payload was unpublished",
                  Files.exists(segmentPath));
              requiredAppend(wal, segment, fileId, commitTs.get(), record);
              publishPage.countDown();
              writer.get(30, TimeUnit.SECONDS);
              assertSharedPage(storage, fileId, true);
            } finally {
              // Release both schedules even on the expected retention failure. Complete the
              // real writer before normal storage teardown so no freezer admission is leaked.
              resumeVacuum.countDown();
              publishPage.countDown();
              vacuum.get(30, TimeUnit.SECONDS);
              if (writer != null) {
                writer.get(30, TimeUnit.SECONDS);
              }
            }
          } finally {
            storage.atomicOperationsTable = originalTable;
          }
        } finally {
          cache.resumeBackgroundFlush();
        }
      }
    }
  }

  /** Fuzzy checkpoint still synchronizes and retains real dirty-page WAL with an error latched. */
  @Test(timeout = 90_000)
  public void fuzzyCheckpointRetainsRequiredRecordsWithLatchedFlushError() throws Exception {
    assertLatchedErrorRetention(Maintenance.FUZZY);
  }

  /** Vacuum reports its failed flush and keeps the dirty page's real append and commit records. */
  @Test(timeout = 90_000)
  public void vacuumRetainsRequiredRecordsWithLatchedFlushError() throws Exception {
    assertLatchedErrorRetention(Maintenance.VACUUM);
  }

  /** Synch propagates the latched cache error without cutting required WAL or clearing recovery. */
  @Test(timeout = 90_000)
  public void synchRetainsRequiredRecordsWithLatchedFlushError() throws Exception {
    assertLatchedErrorRetention(Maintenance.SYNCH);
  }

  private enum Maintenance {
    FUZZY, VACUUM, SYNCH
  }

  /** Seed a durable page, publish a committed append without flushing it, then latch cache failure. */
  private void assertLatchedErrorRetention(Maintenance route) throws Exception {
    final var config = new BaseConfiguration();
    config.setProperty(GlobalConfiguration.WAL_KEEP_SINGLE_SEGMENT.getKey(), false);
    config.setProperty(GlobalConfiguration.WAL_FUZZY_CHECKPOINT_INTERVAL.getKey(), 3600);
    config.setProperty(GlobalConfiguration.STORAGE_COLLECTION_GC_PAUSE_INTERVAL.getKey(), 3600);
    config.setProperty(GlobalConfiguration.WAL_SEGMENTS_INTERVAL.getKey(), 3600);
    try (var manager = (YouTrackDBImpl) YourTracks.instance(root.toString(), config)) {
      manager.create(DATABASE, DatabaseType.DISK, "admin", "admin", "admin");
      try (var session = manager.open(DATABASE, "admin", "admin")) {
        final var storage = (DiskStorage) session.getStorage();
        final var cache = storage.getWriteCache();
        final var wal = storage.getWALInstance();
        cache.pauseBackgroundFlush();
        final var errorField = WOWCache.class.getDeclaredField("flushError");
        errorField.setAccessible(true);
        try {
          final var operations = storage.getAtomicOperationsManager();
          final long fileId = operations.calculateInsideAtomicOperation(operation -> {
            final var id = operation.addFile(DATA_FILE, false);
            try (var entry = operation.allocatePageForWrite(id, 0)) {
              new CollectionPage(entry).init();
            }
            return id;
          });
          storage.synch();
          final var dataPath = storage.getStoragePath().resolve(cache.nativeFileNameById(fileId));
          final var persistedPage = Files.readAllBytes(dataPath);
          wal.appendNewSegment();
          final long segment = wal.activeSegment();
          final var commitTs = new AtomicLong();
          operations.executeInsideAtomicOperation(operation -> {
            commitTs.set(operation.getCommitTs());
            try (var entry = operation.loadPageForWrite(fileId, 0, 1, true)) {
              assertEquals(0, new CollectionPage(entry).appendRecord(
                  commitTs.get(), PAYLOAD, -1, IntSets.EMPTY_SET));
            }
          });
          wal.flush();
          final var appendLsn = requiredAppend(wal, segment, fileId, commitTs.get(), null);
          assertSharedPage(storage, fileId, true);
          assertArrayEquals(persistedPage, Files.readAllBytes(dataPath));
          final var owner = cache.getMinimalNotFlushedSegment();
          assertNotNull("the published page must retain its recovery WAL", owner);
          assertTrue(owner <= segment);
          final var beginBefore = wal.begin();
          assertTrue("an older segment must be removable", beginBefore.getSegment() < owner);
          wal.appendNewSegment();
          wal.flush();
          assertEquals(segment + 1, wal.activeSegment());
          final var failure = new IOException("injected latched write failure");
          // Inject only the cache latch. Synch must reach the real flush failure, not an
          // independently poisoned storage gate. Background writes remain paused throughout.
          assertEquals(null, errorField.get(cache));
          errorField.set(cache, failure);
          final var floorSaved = new AtomicBoolean();
          storage.setAfterMaintenanceFloorActionForTesting(ignored -> floorSaved.set(true));
          try (var logs = LogRecordCollector.attachTo(storage.getClass())) {
            switch (route) {
              case FUZZY -> {
                storage.makeFuzzyCheckpoint();
                assertTrue("fuzzy checkpoint must reach its real synchronization cut",
                    floorSaved.get());
                assertEquals(owner.longValue(), wal.begin().getSegment());
              }
              case VACUUM -> {
                final var reportedFailure = new AtomicBoolean();
                final var logger = Logger.getLogger(storage.getClass().getName());
                final var handler = new Handler() {
                  @Override
                  public void publish(LogRecord record) {
                    if (record.getLevel().intValue() < Level.SEVERE.intValue()
                        || !record.getMessage().contains("fuzzy checkpoint")) {
                      return;
                    }
                    for (var cause = record.getThrown(); cause != null; cause = cause.getCause()) {
                      if (cause == failure) {
                        reportedFailure.set(true);
                        return;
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
                  ((AbstractStorage) storage).runWALVacuum();
                  assertTrue("vacuum must report its failed cache flush", logs.messages().stream()
                      .anyMatch(message -> message.startsWith("SEVERE")
                          && message.contains("fuzzy checkpoint")));
                  assertTrue("vacuum must report the injected cache failure",
                      reportedFailure.get());
                  assertEquals(beginBefore, wal.begin());
                } finally {
                  logger.removeHandler(handler);
                }
              }
              case SYNCH -> {
                Throwable cause = assertThrows(RuntimeException.class, storage::synch);
                while (cause.getCause() != null) {
                  cause = cause.getCause();
                }
                assertSame("synch must propagate the injected cache failure", failure, cause);
                assertEquals(beginBefore, wal.begin());
              }
            }
          }
          assertSame("maintenance must not clear the cache failure", failure,
              errorField.get(cache));
          assertTrue("required real segment must remain on disk", Files.exists(
              storage.getStoragePath().resolve(
                  ContextConfiguration.WAL_DEFAULT_NAME + "." + segment + ".wal")));
          requiredAppend(wal, segment, fileId, commitTs.get(), appendLsn);
          assertSharedPage(storage, fileId, true);
          assertArrayEquals("latched failure must leave the needed payload off disk", persistedPage,
              Files.readAllBytes(dataPath));
          assertTrue("unflushed committed data must keep recovery indicated",
              storage.readStartupMetadataForTesting()[12] != 0);
        } finally {
          // Restore the injected latch only for normal fixture teardown.
          storage.clearCheckpointActionsForTesting();
          errorField.set(cache, null);
          cache.resumeBackgroundFlush();
        }
      }
    }
  }

  /** Read deserialized WAL records, including the successful commit that requires the append. */
  private static LogSequenceNumber requiredAppend(WriteAheadLog wal, long segment,
      long fileId, long commitTs, LogSequenceNumber expectedLsn) throws Exception {
    final var begin = wal.begin(segment);
    assertNotNull("required WAL segment must be readable", begin);
    final var records = wal.read(begin, 0);
    final var appends = records.stream()
        .filter(record -> record instanceof CollectionPageAppendRecordOp append
            && append.getOperationUnitId() == commitTs)
        .map(record -> (CollectionPageAppendRecordOp) record).toList();
    assertEquals("exactly one required append must survive WAL serialization", 1, appends.size());
    final var append = appends.getFirst();
    assertEquals(fileId, append.getFileId());
    assertEquals(0, append.getPageIndex());
    assertEquals(commitTs, append.getRecordVersion());
    assertEquals(0, append.getAllocatedIndex());
    assertArrayEquals(PAYLOAD, append.getRecord());
    assertNotNull(append.getInitialLsn());
    assertTrue(append.getInitialLsn().getSegment() < segment);
    assertEquals(segment, append.getLsn().getSegment());
    if (expectedLsn != null) {
      assertEquals(expectedLsn, append.getLsn());
    }
    assertTrue("the required append belongs to a successfully ended WAL unit",
        records.stream().anyMatch(record -> record instanceof AtomicUnitEndRecord end
            && end.getOperationUnitId() == commitTs && !end.isRollback()));
    return append.getLsn();
  }

  /** Check the shared page independently from the writer's private binary changes. */
  private static void assertSharedPage(DiskStorage storage, long fileId, boolean published)
      throws Exception {
    final var reader = storage.getAtomicOperationsManager().startAtomicOperation();
    final var entry = reader.loadPageForRead(fileId, 0);
    try {
      final var page = new CollectionPage(entry);
      assertEquals(published ? 1 : 0, page.getRecordsCount());
      if (published) {
        assertArrayEquals(PAYLOAD, page.getRecordBinaryValue(0, 0, PAYLOAD.length));
      }
    } finally {
      reader.releasePageFromRead(entry);
      reader.deactivate();
    }
  }

  private static void await(CountDownLatch latch, String description) {
    try {
      assertTrue(description, latch.await(30, TimeUnit.SECONDS));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(description, e);
    }
  }
}
