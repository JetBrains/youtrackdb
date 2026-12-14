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
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.LogRecordCollector;
import com.jetbrains.youtrackdb.internal.SequentialTest;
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
import com.jetbrains.youtrackdb.internal.core.exception.StorageException;
import com.jetbrains.youtrackdb.internal.core.index.Index;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.ChangedPageTracker;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.ChangedPageTrackerCheckpointTest;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.ChangedPageTrackerFile;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.WOWCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.doublewritelog.DoubleWriteLogGL;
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
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.operationsfreezer.OperationsFreezer;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.AtomicUnitEndRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.LogSequenceNumber;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.WriteAheadLog;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.cas.CASDiskWriteAheadLog;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.cas.WALChannelFile;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.cas.WALFile;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.common.EmptyWALRecord;
import it.unimi.dsi.fastutil.ints.IntSets;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousFileChannel;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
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
          return;
        }
        if (missingHandle) {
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
      } else {
        assertWritable(storage);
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
        channelField.set(file, mock(AsynchronousFileChannel.class, invocation -> {
          if (failing.get() && invocation.getMethod().getName().equals("force")) {
            failedForce.set(true);
            throw injected;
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
            // These maintenance paths can retry independently of write admission.
            runStep(storage, step);
            assertTrue(wal.begin().compareTo(begin) > 0);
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

  /** Competing failing checkpoints keep the first record without stopping an admitted writer. */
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
                return assertThrows(AssertionError.class, storage::runWALVacuum);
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
              assertSame(secondFailure, second.get(30, TimeUnit.SECONDS));
              assertEquals(2, attempts.get());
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
      assertFalse(storage.isDirty());
      assertEquals(0, originalMetadata[12]);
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
        assertFalse(storage.isDirty());

        session.reload();
        assertNotNull(indexes.getIndex(indexName));
        assertEquals(descriptor, indexes.getIndex(indexName).getIdentity());
        session.getLocalCache().clear();
        assertEquals("readable", session.computeInTx(
            transaction -> (String) transaction.loadEntity(record).getProperty("marker")));
        assertAdmissionStopped(storage, injected);
        assertEquals(0, writes.get());
        assertArrayEquals(originalMetadata, disk.readStartupMetadataForTesting());
        assertFalse(storage.isDirty());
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
    var database = DATABASE + Long.toUnsignedString(System.nanoTime());
    var config = checkpointConfig(true);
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
