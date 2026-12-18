package com.jetbrains.youtrackdb.internal.core.storage.impl.local;

import static com.jetbrains.youtrackdb.internal.core.storage.cache.local.ChangedPageTrackerCheckpointTest.observeFilesystem;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.jetbrains.youtrackdb.internal.LogRecordCollector;
import com.jetbrains.youtrackdb.internal.common.collection.closabledictionary.ClosableLinkedContainer;
import com.jetbrains.youtrackdb.internal.common.concur.lock.ReadersWriterSpinLock;
import com.jetbrains.youtrackdb.internal.common.concur.lock.ScalableRWLock;
import com.jetbrains.youtrackdb.internal.common.io.YTIOException;
import com.jetbrains.youtrackdb.internal.common.serialization.types.IntegerSerializer;
import com.jetbrains.youtrackdb.internal.common.types.ModifiableInteger;
import com.jetbrains.youtrackdb.internal.core.YouTrackDBEnginesManager;
import com.jetbrains.youtrackdb.internal.core.config.ContextConfiguration;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.exception.StorageException;
import com.jetbrains.youtrackdb.internal.core.index.engine.IndexHistogramManager;
import com.jetbrains.youtrackdb.internal.core.index.engine.v1.BTreeSingleValueIndexEngine;
import com.jetbrains.youtrackdb.internal.core.serialization.serializer.binary.BinarySerializerFactory;
import com.jetbrains.youtrackdb.internal.core.storage.Storage;
import com.jetbrains.youtrackdb.internal.core.storage.cache.WriteCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.ChangedPageTracker;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.ChangedPageTrackerFile;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.WOWCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.doublewritelog.DoubleWriteLog;
import com.jetbrains.youtrackdb.internal.core.storage.config.CollectionBasedStorageConfiguration;
import com.jetbrains.youtrackdb.internal.core.storage.fs.File;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.RecordSerializationContext;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsTable;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.LogSequenceNumber;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.MemoryWriteAheadLog;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.WriteAheadLog;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.cas.CASDiskWriteAheadLog;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.common.EmptyWALRecord;
import com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3.BTreeFileStates;
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransactionImpl;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import java.io.DataInputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.invocation.InvocationOnMock;

/**
 * Verifies checkpoint WAL cut caps, operation/cache recovery ownership, force ordering,
 * and maintenance failure handling.
 */
public class AbstractStorageWALCutTest {

  @Rule
  public final TemporaryFolder folder = new TemporaryFolder();

  private AbstractStorage storage;
  private WriteAheadLog writeAheadLog;
  private WriteCache writeCache;
  private AtomicOperationsTable atomicOperationsTable;
  private LogSequenceNumber checkpointLsn;
  private ChangedPageTracker tracker;
  private Path sideFile;

  @Before
  public void setUp() throws Exception {
    storage = mock(AbstractStorage.class, CALLS_REAL_METHODS);
    writeAheadLog = mock(WriteAheadLog.class);
    // A removing prediction makes every caller exercise real durable tracker publication.
    when(writeAheadLog.preflightCut(anyLong()))
        .thenAnswer(call -> new WriteAheadLog.CutPreflight(true, call.getArgument(0),
            new LogSequenceNumber(call.getArgument(0), 32)));
    tracker = new ChangedPageTracker();
    sideFile = folder.getRoot().toPath().resolve(ChangedPageTrackerFile.FILE_NAME);
    doAnswer(call -> tracker.checkpoint(sideFile, storage.writeAheadLog, call.getArgument(0)))
        .when(storage).checkpointChangedPages(anyLong());
    writeCache = mock(WriteCache.class);
    atomicOperationsTable = mock(AtomicOperationsTable.class);
    checkpointLsn = new LogSequenceNumber(20, 1);

    storage.writeAheadLog = writeAheadLog;
    storage.writeCache = writeCache;
    storage.atomicOperationsTable = atomicOperationsTable;
    // Shutdown scenarios represent an opened storage whose configuration finished loading.
    storage.configuration = mock(CollectionBasedStorageConfiguration.class, RETURNS_DEEP_STUBS);
    setPrivateField(storage, "initializedConfiguration", storage.configuration);
    // CALLS_REAL_METHODS skips constructor field initializers.
    for (var field : new String[] {
        "walVacuumRunCount", "walVacuumTimeNanos", "walVacuumRemovalRunCount"}) {
      setPrivateField(storage, field,
          com.jetbrains.youtrackdb.internal.common.profiler.metrics.Counter.NOOP);
    }
    for (var field : new String[] {"idGen", "atomicOperationsManager"}) {
      setPrivateField(storage, field,
          mock(AbstractStorage.class.getDeclaredField(field).getType()));
    }
    setPrivateField(storage, "commitWindowDepth", ThreadLocal.withInitial(() -> new int[1]));
    setPrivateField(storage, "checkpointFloorTestAction", new AtomicReference<>());
    setPrivateField(storage, "afterCloseAtomicTestAction", new AtomicReference<>());
    setPrivateField(storage, "beforeMaintenanceFloorReadTestAction", new AtomicReference<>());
    setPrivateField(storage, "beforeMaintenanceFloorTestAction", new AtomicReference<>());
    setPrivateField(storage, "afterMaintenanceFloorTestAction", new AtomicReference<>());
    setPrivateField(storage, "afterShutdownRemarkTestAction", new AtomicReference<>());

    when(writeAheadLog.log(any())).thenReturn(checkpointLsn);
    when(writeAheadLog.activeSegment()).thenReturn(checkpointLsn.getSegment());
    when(atomicOperationsTable.getSegmentEarliestOperationInProgress()).thenReturn(-1L);
  }

  /** A failed cache page keeps its WAL segment and leaves the storage dirty. */
  @Test
  public void cacheOnlyProtectionCutsToCacheBoundaryAndKeepsDirtyMarker() throws Exception {
    when(atomicOperationsTable.getSegmentEarliestNotPersistedOperation()).thenReturn(-1L);
    when(writeCache.getMinimalNotFlushedSegment()).thenReturn(7L);

    storage.flushAllData();

    verify(writeAheadLog).cutAllSegmentsSmallerThan(7);
    verify(writeAheadLog, never()).cutTill(any());
    verify(storage, never()).clearStorageDirty();
  }

  /** An unresolved committed operation keeps its WAL segment when the cache has no boundary. */
  @Test
  public void operationOnlyProtectionCutsToOperationBoundaryAndKeepsDirtyMarker()
      throws Exception {
    when(atomicOperationsTable.getSegmentEarliestNotPersistedOperation()).thenReturn(5L);
    when(writeCache.getMinimalNotFlushedSegment()).thenReturn(null);

    storage.flushAllData();

    verify(writeAheadLog).cutAllSegmentsSmallerThan(5);
    verify(writeAheadLog, never()).cutTill(any());
    verify(storage, never()).clearStorageDirty();
  }

  /** The earlier operation boundary wins when both owners retain different WAL segments. */
  @Test
  public void operationBoundaryWinsWhenEarlierThanCacheBoundary() throws Exception {
    when(atomicOperationsTable.getSegmentEarliestNotPersistedOperation()).thenReturn(3L);
    when(writeCache.getMinimalNotFlushedSegment()).thenReturn(9L);

    storage.flushAllData();

    verify(writeAheadLog).cutAllSegmentsSmallerThan(3);
    verify(writeAheadLog, never()).cutTill(any());
    verify(storage, never()).clearStorageDirty();
  }

  /** With no owner, a full checkpoint cuts to its record's segment and clears recovery. */
  @Test
  public void noProtectionPerformsNormalCutAndClearsDirtyMarker() throws Exception {
    when(atomicOperationsTable.getSegmentEarliestNotPersistedOperation()).thenReturn(-1L);
    when(writeCache.getMinimalNotFlushedSegment()).thenReturn(null);

    storage.flushAllData();

    verify(writeAheadLog).cutAllSegmentsSmallerThan(checkpointLsn.getSegment());
    verify(writeAheadLog, never()).cutTill(any());
    assertPublishedCoverage(checkpointLsn.getSegment());
    verify(storage).clearStorageDirty();
  }

  /** A cache owner newer than the pre-table active segment cannot raise the cut or clear recovery. */
  @Test
  public void fullCheckpointCapsLaterCacheOwnerAtPreTableActiveSegment() throws Exception {
    when(writeAheadLog.activeSegment()).thenReturn(25L);
    when(atomicOperationsTable.getSegmentEarliestNotPersistedOperation()).thenReturn(-1L);
    when(writeCache.getMinimalNotFlushedSegment()).thenReturn(30L);

    storage.flushAllData();

    verify(writeAheadLog).cutAllSegmentsSmallerThan(25L);
    verify(writeAheadLog, never()).cutTill(any());
    verify(storage, never()).clearStorageDirty();
  }

  /** An operation owner newer than the pre-table active segment is capped without a cache owner. */
  @Test
  public void fullCheckpointCapsLaterOperationOwnerAtPreTableActiveSegment() throws Exception {
    when(writeAheadLog.activeSegment()).thenReturn(23L);
    when(atomicOperationsTable.getSegmentEarliestNotPersistedOperation()).thenReturn(25L);
    when(writeCache.getMinimalNotFlushedSegment()).thenReturn(null);

    storage.flushAllData();

    verify(writeAheadLog).cutAllSegmentsSmallerThan(23L);
    verify(writeAheadLog, never()).cutTill(any());
    verify(storage, never()).clearStorageDirty();
  }

  /** The pre-table active segment caps a later cache owner, independently of the WAL end. */
  @Test
  public void fuzzyCheckpointCapsLaterCacheOwnerAtPreTableActiveSegment() throws Exception {
    prepareOnlineMaintenance();
    when(writeAheadLog.begin()).thenReturn(new LogSequenceNumber(1, 1));
    when(writeAheadLog.end()).thenReturn(new LogSequenceNumber(25, 1));
    when(atomicOperationsTable.getSegmentEarliestNotPersistedOperation()).thenReturn(-1L);
    when(writeCache.getMinimalNotFlushedSegment()).thenReturn(30L);

    storage.makeFuzzyCheckpoint();

    var sampleOrder = inOrder(writeAheadLog, atomicOperationsTable, writeCache, storage);
    sampleOrder.verify(writeAheadLog).end();
    sampleOrder.verify(writeAheadLog).activeSegment();
    sampleOrder.verify(atomicOperationsTable).getSegmentEarliestNotPersistedOperation();
    sampleOrder.verify(writeCache).getMinimalNotFlushedSegment();
    sampleOrder.verify(storage).saveCheckpointFloor(0L);
    sampleOrder.verify(writeCache).syncDataFiles();
    sampleOrder.verify(storage).checkpointChangedPages(20L);
    verify(writeAheadLog).cutAllSegmentsSmallerThan(20L);
  }

  /** An earlier operation owner wins over both the WAL cap and a later cache owner. */
  @Test
  public void fuzzyCheckpointRetainsEarlierOperationOwner() throws Exception {
    prepareOnlineMaintenance();
    when(writeAheadLog.begin()).thenReturn(new LogSequenceNumber(1, 1));
    when(writeAheadLog.end()).thenReturn(checkpointLsn);
    when(atomicOperationsTable.getSegmentEarliestNotPersistedOperation()).thenReturn(7L);
    when(writeCache.getMinimalNotFlushedSegment()).thenReturn(30L);

    storage.makeFuzzyCheckpoint();

    verify(writeCache).syncDataFiles();
    verify(storage).checkpointChangedPages(7L);
    verify(writeAheadLog).cutAllSegmentsSmallerThan(7L);
  }

  /** With no cache owner, the pre-table active segment still caps a later WAL end. */
  @Test
  public void fuzzyCheckpointWithoutCacheOwnerCapsWalEndAtPreTableActiveSegment() throws Exception {
    prepareOnlineMaintenance();
    when(writeAheadLog.begin()).thenReturn(new LogSequenceNumber(1, 1));
    when(writeAheadLog.end()).thenReturn(new LogSequenceNumber(25, 1));
    when(atomicOperationsTable.getSegmentEarliestNotPersistedOperation()).thenReturn(-1L);
    when(writeCache.getMinimalNotFlushedSegment()).thenReturn(null);

    storage.makeFuzzyCheckpoint();

    verify(writeCache).syncDataFiles();
    verify(storage).checkpointChangedPages(20L);
    verify(writeAheadLog).cutAllSegmentsSmallerThan(20L);
  }

  /** An empty WAL supplies no cut cap, so fuzzy checkpoint cannot attempt maintenance. */
  @Test
  public void fuzzyCheckpointWithoutWalEndDoesNotAttemptCut() throws Exception {
    prepareOnlineMaintenance();
    when(writeAheadLog.end()).thenReturn(null);
    // An empty WAL has no cache owner. Mockito otherwise supplies a boxed zero boundary.
    when(writeCache.getMinimalNotFlushedSegment()).thenReturn(null);

    storage.makeFuzzyCheckpoint();

    verify(atomicOperationsTable).getSegmentEarliestNotPersistedOperation();
    verify(writeCache, never()).syncDataFiles();
    verify(storage, never()).checkpointChangedPages(anyLong());
    verify(writeAheadLog, never()).cutAllSegmentsSmallerThan(anyLong());
  }

  /** A task observes only the replacement WAL under the state lock and clears after failure. */
  @Test
  public void vacuumObservesCurrentWalAndCountsRemovalBeforeFailure() throws Exception {
    prepareOnlineMaintenance();
    final var oldWal = writeAheadLog;
    final var task = new WALVacuum(storage);
    final var currentWal = mock(WriteAheadLog.class);
    storage.writeAheadLog = currentWal;
    final var runs = com.jetbrains.youtrackdb.internal.common.profiler.metrics.Counter.create();
    final var time = com.jetbrains.youtrackdb.internal.common.profiler.metrics.Counter.create();
    final var removals = com.jetbrains.youtrackdb.internal.common.profiler.metrics.Counter.create();
    setPrivateField(storage, "walVacuumRunCount", runs);
    setPrivateField(storage, "walVacuumTimeNanos", time);
    setPrivateField(storage, "walVacuumRemovalRunCount", removals);
    final var lockField = AbstractStorage.class.getDeclaredField("stateLock");
    lockField.setAccessible(true);
    final var lock = (ScalableRWLock) lockField.get(storage);
    final var listener = new AtomicReference<Runnable>();
    doAnswer(call -> {
      assertThat(lock.isReadLockedByCurrentThread()).isTrue();
      listener.set(call.getArgument(0));
      return null;
    }).when(currentWal).setSegmentRemovalListener(org.mockito.ArgumentMatchers.any());
    when(currentWal.nonActiveSegments()).thenAnswer(call -> {
      listener.get().run();
      listener.get().run();
      throw new IllegalStateException("failure after segment removal");
    });
    task.run();
    assertThat(runs.getValue()).isEqualTo(1);
    assertThat(time.getValue()).isPositive();
    assertThat(removals.getValue()).isEqualTo(1);
    assertThat(listener.get()).isNull();
    verify(oldWal, never()).setSegmentRemovalListener(org.mockito.ArgumentMatchers.any());
    final long previousTime = time.getValue();
    org.mockito.Mockito.doReturn(new long[0]).when(currentWal).nonActiveSegments();
    task.run();
    assertThat(runs.getValue()).isEqualTo(2);
    assertThat(time.getValue()).isGreaterThan(previousTime);
    assertThat(removals.getValue()).isEqualTo(1);
    assertThat(listener.get()).isNull();
    storage.status = Storage.STATUS.CLOSED;
    task.run();
    assertThat(runs.getValue()).isEqualTo(3);
    assertThat(time.getValue()).isGreaterThan(previousTime);
    verify(currentWal, times(2)).nonActiveSegments();
  }

  /** A final cache sample newer than vacuum's early active segment cannot raise the cut cap. */
  @Test
  public void vacuumCapsLaterCacheOwnerAtPreTableActiveSegment() throws Exception {
    prepareOnlineMaintenance();
    when(writeAheadLog.nonActiveSegments()).thenReturn(new long[] {3L});
    when(writeAheadLog.activeSegment()).thenReturn(20L);
    when(atomicOperationsTable.getSegmentEarliestNotPersistedOperation()).thenReturn(-1L);
    when(writeCache.getMinimalNotFlushedSegment()).thenReturn(null, null, 30L);

    storage.runWALVacuum();

    var sampleOrder = inOrder(writeAheadLog, atomicOperationsTable, writeCache, storage);
    sampleOrder.verify(writeAheadLog, times(3)).activeSegment();
    sampleOrder.verify(atomicOperationsTable).getSegmentEarliestNotPersistedOperation();
    sampleOrder.verify(writeCache).getMinimalNotFlushedSegment();
    sampleOrder.verify(writeCache).syncDataFiles();
    sampleOrder.verify(storage).checkpointChangedPages(20L);
    verify(writeAheadLog).cutAllSegmentsSmallerThan(20L);
    verify(writeAheadLog, times(3)).activeSegment();
  }

  /** A protected checkpoint saves the floor before pruning WAL and retains the dirty flag. */
  @Test
  public void protectedCheckpointPublishesFloorBeforeProtectedCut() throws Exception {
    when(atomicOperationsTable.getSegmentEarliestNotPersistedOperation()).thenReturn(7L);
    when(writeCache.getMinimalNotFlushedSegment()).thenReturn(null);
    var floorObserved = new AtomicBoolean();
    storage.setCheckpointFloorActionForTesting(ignored -> {
      assertThat(cutCalls("cutAllSegmentsSmallerThan")).isZero();
      floorObserved.set(true);
    });

    storage.flushAllData();

    assertThat(floorObserved).isTrue();
    var floorThenCut = inOrder(storage, writeAheadLog);
    floorThenCut.verify(storage).saveCheckpointFloor(0L);
    floorThenCut.verify(writeAheadLog).cutAllSegmentsSmallerThan(7L);
    verify(storage, never()).clearStorageDirty();
  }

  /** A protected checkpoint cannot cut WAL or clear recovery when publishing the floor fails. */
  @Test
  public void failedProtectedFloorSavePreservesWalAndDirtyFlag() throws Exception {
    when(atomicOperationsTable.getSegmentEarliestNotPersistedOperation()).thenReturn(7L);
    doThrow(new IOException("floor unavailable")).when(storage).saveCheckpointFloor(anyLong());

    assertThatThrownBy(storage::flushAllData).hasMessageContaining("checkpoint creation");

    verify(writeAheadLog, never()).cutAllSegmentsSmallerThan(anyLong());
    verify(writeAheadLog, never()).cutTill(any());
    verify(storage, never()).clearStorageDirty();
  }

  /** An unprotected checkpoint saves the floor, cuts the WAL, then clears recovery. */
  @Test
  public void normalCheckpointPublishesFloorBeforeCutAndClear() throws Exception {
    when(atomicOperationsTable.getSegmentEarliestNotPersistedOperation()).thenReturn(-1L);
    when(writeCache.getMinimalNotFlushedSegment()).thenReturn(null);
    var floorObserved = new AtomicBoolean();
    storage.setCheckpointFloorActionForTesting(ignored -> {
      assertThat(cutCalls("cutAllSegmentsSmallerThan")).isZero();
      floorObserved.set(true);
    });

    storage.flushAllData();

    assertThat(floorObserved).isTrue();
    var floorCutThenClear = inOrder(storage, writeAheadLog);
    floorCutThenClear.verify(storage).saveCheckpointFloor(0L);
    floorCutThenClear.verify(writeAheadLog).cutAllSegmentsSmallerThan(checkpointLsn.getSegment());
    floorCutThenClear.verify(storage).clearStorageDirty();
  }

  /** A failed cache flush prevents both WAL deletion branches and dirty-marker cleanup. */
  @Test
  public void cacheFlushFailurePreventsWalCutAndDirtyMarkerChange() throws Exception {
    doThrow(new RuntimeException("latched page write failure")).when(writeCache).flush();

    assertThatThrownBy(storage::flushAllData)
        .isInstanceOf(RuntimeException.class)
        .hasMessageContaining("latched page write failure");

    verify(writeAheadLog, never()).cutTill(any());
    verify(writeAheadLog, never())
        .cutAllSegmentsSmallerThan(org.mockito.ArgumentMatchers.anyLong());
    verify(storage, never()).clearStorageDirty();
    verify(atomicOperationsTable, never()).getSegmentEarliestNotPersistedOperation();
    verify(writeCache, never()).getMinimalNotFlushedSegment();
  }

  /** A failed data-file force in the full flush cannot delete WAL or clear the dirty marker. */
  @Test
  public void fullCheckpointSyncFailurePreventsEveryWalCut() throws Exception {
    doThrow(new RuntimeException("injected file force failure")).when(writeCache).flush();

    assertThatThrownBy(storage::flushAllData)
        .isInstanceOf(RuntimeException.class)
        .hasMessageContaining("injected file force failure");
    verify(writeAheadLog, never()).cutTill(any());
    verify(writeAheadLog, never())
        .cutAllSegmentsSmallerThan(org.mockito.ArgumentMatchers.anyLong());
    verify(storage, never()).clearStorageDirty();
  }

  /** A vacuum force failure logs the error, skips WAL cleanup, and clears vacuum admission. */
  @Test
  public void vacuumSyncFailurePreventsFurtherCleanup() throws Exception {
    prepareFuzzyCheckpoint();
    final var vacuumInProgress = new AtomicBoolean(true);
    setPrivateField(storage, "walVacuumInProgress", vacuumInProgress);
    when(writeAheadLog.nonActiveSegments()).thenReturn(new long[] {3L});
    when(writeAheadLog.activeSegment()).thenReturn(4L);
    when(writeCache.getMinimalNotFlushedSegment()).thenReturn(null);
    when(atomicOperationsTable.getSegmentEarliestNotPersistedOperation()).thenReturn(-1L);
    doThrow(new IOException("injected file force failure")).when(writeCache).syncDataFiles();

    try (var logs = LogRecordCollector.attachTo(storage.getClass())) {
      storage.runWALVacuum();
      assertThat(logs.messages()).anyMatch(message -> message.startsWith("SEVERE")
          && message.contains("Error during flushing of data for fuzzy checkpoint"));
    }

    verify(writeCache).syncDataFiles();
    verify(writeAheadLog, never()).cutTill(any());
    verify(writeAheadLog, never()).cutAllSegmentsSmallerThan(anyLong());
    assertThat(vacuumInProgress).isFalse();
  }

  /** A fuzzy force failure reaches the caller as YTIOException and skips every WAL cut. */
  @Test
  public void fuzzySyncFailurePreventsWalCutAndReports() throws Exception {
    prepareFuzzyCheckpoint();
    when(atomicOperationsTable.getSegmentEarliestNotPersistedOperation()).thenReturn(-1L);
    when(writeCache.getMinimalNotFlushedSegment()).thenReturn(null);
    final var failure = new IOException("injected file force failure");
    doThrow(failure).when(writeCache).syncDataFiles();

    assertThatThrownBy(storage::makeFuzzyCheckpoint)
        .isInstanceOf(YTIOException.class).hasCause(failure);

    verify(writeCache).syncDataFiles();
    verify(writeAheadLog, never()).cutAllSegmentsSmallerThan(anyLong());
    verify(writeAheadLog, never()).cutTill(any());
  }

  /** Fuzzy cleanup cuts the sampled boundary after floor, data force, WAL force, and unlock. */
  @Test
  public void fuzzyCutFollowsForceOutsideCacheLocksWithFixedBoundary() throws Exception {
    assertMaintenanceCutOutsideCacheLocks(false);
  }

  /** Vacuum cleanup cuts the sampled boundary after floor, data force, WAL force, and unlock. */
  @Test
  public void vacuumCutFollowsForceOutsideCacheLocksWithFixedBoundary() throws Exception {
    assertMaintenanceCutOutsideCacheLocks(true);
  }

  private void assertMaintenanceCutOutsideCacheLocks(boolean vacuum) throws Exception {
    prepareFuzzyCheckpoint();
    final var storageWalForForce = new AtomicReference<CASDiskWriteAheadLog>();
    final var trackerForces = new AtomicInteger();
    final var stateField = AbstractStorage.class.getDeclaredField("stateLock");
    stateField.setAccessible(true);
    final var stateLock = (ScalableRWLock) stateField.get(storage);
    final var vacuumInProgress = new AtomicBoolean(true);
    setPrivateField(storage, "walVacuumInProgress", vacuumInProgress);
    when(writeAheadLog.nonActiveSegments()).thenReturn(new long[] {3L});
    when(atomicOperationsTable.getSegmentEarliestNotPersistedOperation()).thenReturn(5L);

    // Exercise the real sync method and lock, without a production test hook or timing sleeps.
    final var cache = mock(WOWCache.class, CALLS_REAL_METHODS);
    final var filesLock = org.mockito.Mockito.spy(new ReadersWriterSpinLock());
    final var holdsField = ReadersWriterSpinLock.class.getDeclaredField("lockHolds");
    holdsField.setAccessible(true);
    final var holds = (ThreadLocal<?>) holdsField.get(filesLock);
    final var doubleWrite = mock(DoubleWriteLog.class);
    final var checkpointActive = new AtomicBoolean();
    doAnswer(invocation -> {
      checkpointActive.set(true);
      return null;
    }).when(doubleWrite).startCheckpoint();
    doAnswer(invocation -> {
      checkpointActive.set(false);
      return null;
    }).when(doubleWrite).endCheckpoint();
    final var file = mock(File.class);
    when(file.isOpen()).thenReturn(true);
    final var files = new ClosableLinkedContainer<Long, File>(1);
    files.add(7L, file);
    for (var entry : Map.<String, Object>of("filesLock", filesLock, "files", files,
        "nameIdMap", new ConcurrentHashMap<>(Map.of("data", 7)),
        "nonDurableFileIds", new IntOpenHashSet(), "callFsync", true,
        "writeAheadLog", writeAheadLog, "doubleWriteLog", doubleWrite).entrySet()) {
      final var field = WOWCache.class.getDeclaredField(entry.getKey());
      field.setAccessible(true);
      field.set(cache, entry.getValue());
    }
    doReturn(null).when(cache).getMinimalNotFlushedSegment();
    doNothing().when(cache).flushTillSegment(anyLong());
    storage.writeCache = cache;
    doAnswer(invocation -> {
      assertThat(((ModifiableInteger) holds.get()).intValue()).isEqualTo(1);
      assertThat(checkpointActive).isTrue();
      // Later samples would raise the boundary. Neither caller may resample after forcing.
      when(writeAheadLog.activeSegment()).thenReturn(30L);
      when(atomicOperationsTable.getSegmentEarliestNotPersistedOperation()).thenReturn(7L);
      doReturn(9L).when(cache).getMinimalNotFlushedSegment();
      return null;
    }).when(file).synch();
    doAnswer(invocation -> {
      assertThat(((ModifiableInteger) holds.get()).intValue()).isZero();
      assertThat(checkpointActive).isFalse();
      assertThat(stateLock.isReadLockedByCurrentThread()).isTrue();
      return true;
    }).when(writeAheadLog).cutAllSegmentsSmallerThan(5L);

    // A real preflight acquires the actual WAL cutting lock. Neither publisher force may hold it.
    try (var realWal = createWal(); var publisher = observeFilesystem(call -> {
      final var method = call.getMethod().getName();
      if (method.equals("forceFile") || performsFolderForce(call) || method.equals("windowsMove")) {
        trackerForces.incrementAndGet();
        assertThat(((ModifiableInteger) holds.get()).intValue()).isZero();
        assertThat(checkpointActive).isFalse();
        assertThat(stateLock.isReadLockedByCurrentThread()).isTrue();
        final var lockField = CASDiskWriteAheadLog.class.getDeclaredField("cuttingLock");
        lockField.setAccessible(true);
        final var lock = (ScalableRWLock) lockField.get(storageWalForForce.get());
        assertThat(lock.isWriteLocked()).isFalse();
        assertThat(lock.isReadLockedByCurrentThread()).isFalse();
      }
      return call.callRealMethod();
    })) {
      storageWalForForce.set(realWal);
      while (realWal.activeSegment() < 6) {
        realWal.appendNewSegment();
        realWal.log(new EmptyWALRecord());
      }
      realWal.flush();
      when(writeAheadLog.preflightCut(5L)).thenAnswer(call -> realWal.preflightCut(5L));
      if (vacuum) {
        storage.runWALVacuum();
        assertThat(vacuumInProgress).isFalse();
      } else {
        storage.makeFuzzyCheckpoint();
      }
      assertThat(publisher.constructed()).hasSize(1);
      assertThat(trackerForces.get()).isEqualTo(2);
      assertPublishedCoverage(5L);
    }

    final var order = inOrder(storage, cache, file, writeAheadLog, doubleWrite, filesLock);
    order.verify(storage).saveCheckpointFloor(0L);
    order.verify(cache).syncDataFiles();
    order.verify(filesLock).acquireReadLock();
    order.verify(doubleWrite).startCheckpoint();
    order.verify(file).synch();
    order.verify(writeAheadLog).flush();
    order.verify(doubleWrite).endCheckpoint();
    order.verify(filesLock).releaseReadLock();
    order.verify(writeAheadLog).cutAllSegmentsSmallerThan(5L);
    verify(writeAheadLog, times(1)).cutAllSegmentsSmallerThan(anyLong());
    verify(writeAheadLog, never()).cutTill(any());
  }

  /** A fuzzy cut failure stays inside its IOException reporting boundary after successful force. */
  @Test
  public void fuzzyCutFailureReportsAfterSuccessfulForce() throws Exception {
    prepareFuzzyCheckpoint();
    when(atomicOperationsTable.getSegmentEarliestNotPersistedOperation()).thenReturn(-1L);
    when(writeCache.getMinimalNotFlushedSegment()).thenReturn(null);
    final var failure = new IOException("injected cut failure");
    doThrow(failure).when(writeAheadLog).cutAllSegmentsSmallerThan(20L);

    assertThatThrownBy(storage::makeFuzzyCheckpoint)
        .isInstanceOf(YTIOException.class).hasCause(failure);

    final var order = inOrder(writeCache, writeAheadLog);
    order.verify(writeCache).syncDataFiles();
    order.verify(writeAheadLog).cutAllSegmentsSmallerThan(20L);
  }

  /** A vacuum cut failure is logged, reaches the caller, and releases vacuum admission. */
  @Test
  public void vacuumCutFailureLogsAndClearsAdmission() throws Exception {
    prepareFuzzyCheckpoint();
    final var vacuumInProgress = new AtomicBoolean(true);
    setPrivateField(storage, "walVacuumInProgress", vacuumInProgress);
    when(writeAheadLog.nonActiveSegments()).thenReturn(new long[] {3L});
    when(atomicOperationsTable.getSegmentEarliestNotPersistedOperation()).thenReturn(-1L);
    when(writeCache.getMinimalNotFlushedSegment()).thenReturn(null);
    doThrow(new IOException("injected cut failure"))
        .when(writeAheadLog).cutAllSegmentsSmallerThan(20L);

    try (var logs = LogRecordCollector.attachTo(storage.getClass())) {
      assertThatThrownBy(storage::runWALVacuum).isInstanceOf(StorageException.class)
          .hasCauseInstanceOf(IOException.class);
      assertThat(logs.messages()).anyMatch(message -> message.startsWith("SEVERE")
          && message.contains("Error during flushing of data for fuzzy checkpoint"));
    }

    final var order = inOrder(writeCache, writeAheadLog);
    order.verify(writeCache).syncDataFiles();
    order.verify(writeAheadLog).cutAllSegmentsSmallerThan(20L);
    assertThat(vacuumInProgress).isFalse();
  }

  /** A failed initial shutdown checkpoint leaves OPEN so a later shutdown can retry. */
  @Test
  public void shutdownCheckpointFailureReturnsToOpenForRetry() throws Exception {
    setPrivateField(storage, "shutdownDuration",
        com.jetbrains.youtrackdb.internal.common.profiler.metrics.Stopwatch.NOOP);
    doAnswer(invocation -> false).when(storage).isInError();
    setPrivateField(storage, "indexEngines", new java.util.ArrayList<>());
    storage.status = Storage.STATUS.OPEN;
    doThrow(new RuntimeException("injected initial force failure"))
        .when(storage).flushAllData();

    assertThatThrownBy(storage::doShutdown)
        .isInstanceOf(RuntimeException.class)
        .hasMessageContaining("injected initial force failure");
    assertThat(storage.status).isEqualTo(Storage.STATUS.OPEN);
    // The retry reaches the next checkpoint rather than failing its status guard.
    assertThatThrownBy(storage::doShutdown)
        .hasMessageContaining("injected initial force failure");
    assertThat(storage.status).isEqualTo(Storage.STATUS.OPEN);
    verify(storage, times(2)).flushAllData();
  }

  /** Shutdown flushes histogram statistics before freezing writers for the checkpoint. */
  @Test
  public void shutdownFlushesHistogramsBeforeCheckpointFreeze() throws Exception {
    prepareShutdownTeardown();
    doAnswer(invocation -> false).when(storage).isInError();
    var histogram = mock(IndexHistogramManager.class);
    var engine = mock(BTreeSingleValueIndexEngine.class);
    when(engine.getHistogramManager()).thenReturn(histogram);
    setPrivateField(storage, "indexEngines", new java.util.ArrayList<>(java.util.List.of(engine)));
    var freezeCalled = new AtomicBoolean();
    var flushedAfterFreeze = new AtomicBoolean();
    doAnswer(invocation -> {
      freezeCalled.set(true);
      return 0L;
    }).when(storage.atomicOperationsManager)
        .freezeWriteOperations(any(), org.mockito.ArgumentMatchers.isNull());
    doAnswer(invocation -> {
      flushedAfterFreeze.set(freezeCalled.get());
      return null;
    }).when(histogram).flushIfDirty();

    storage.doShutdown();

    verify(histogram).flushIfDirty();
    assertThat(freezeCalled).isTrue();
    assertThat(flushedAfterFreeze).isFalse();
  }

  /** A failed shutdown re-mark restores OPEN and histograms, then a retry closes. */
  @Test
  public void failedShutdownRemarkReleasesFreezeAndAllowsRetry() throws Exception {
    prepareShutdownTeardown();
    doAnswer(invocation -> false).when(storage).isInError();
    var histogram = mock(IndexHistogramManager.class);
    var engine = mock(BTreeSingleValueIndexEngine.class);
    when(engine.getHistogramManager()).thenReturn(histogram);
    setPrivateField(storage, "indexEngines", new java.util.ArrayList<>(java.util.List.of(engine)));
    doThrow(new IOException("re-mark unavailable")).doNothing()
        .when(storage).makeStorageDirty();

    assertThatThrownBy(storage::doShutdown)
        .isInstanceOf(IOException.class)
        .hasMessageContaining("re-mark unavailable");
    assertThat(storage.status).isEqualTo(Storage.STATUS.OPEN);
    verify(histogram).resumeRebalancesAfterFailedStorageShutdown();
    verify(storage.atomicOperationsManager).unfreezeWriteOperations(0L);
    storage.doShutdown();
    assertThat(storage.status).isEqualTo(Storage.STATUS.CLOSED);
    verify(storage, times(2)).flushAllData();
  }

  /** A histogram-bearing storage remains usable after a failed checkpoint and closes on retry. */
  @Test(timeout = 10_000)
  public void shutdownCheckpointFailureRestoresHistogramAndCompletesRetry() throws Exception {
    prepareShutdownTeardown();
    doAnswer(invocation -> false).when(storage).isInError();
    final var monitor = mock(StaleTransactionMonitor.class);
    setPrivateField(storage, "staleTransactionMonitor", monitor);
    final var histogramCache = new ConcurrentHashMap<Integer,
        com.jetbrains.youtrackdb.internal.core.index.engine.HistogramSnapshot>();
    final var manager = new IndexHistogramManager(storage, "test-index", 1, true,
        histogramCache, IntegerSerializer.INSTANCE,
        BinarySerializerFactory.create(BinarySerializerFactory.CURRENT_BINARY_FORMAT_VERSION),
        IntegerSerializer.ID);
    final var fileId = IndexHistogramManager.class.getDeclaredField("fileId");
    fileId.setAccessible(true);
    fileId.setLong(manager, 42L);
    final var rebalanceGuard = IndexHistogramManager.class.getDeclaredField("rebalanceOwner");
    rebalanceGuard.setAccessible(true);
    final var guard = (java.util.concurrent.atomic.AtomicReference<?>) rebalanceGuard.get(manager);
    final var engine = mock(BTreeSingleValueIndexEngine.class);
    when(engine.getHistogramManager()).thenReturn(manager);
    setPrivateField(storage, "indexEngines", new java.util.ArrayList<>(java.util.List.of(engine)));
    doThrow(new RuntimeException("injected initial force failure"))
        .doNothing().when(storage).flushAllData();

    assertThatThrownBy(storage::doShutdown)
        .hasMessageContaining("injected initial force failure");
    assertThat(storage.status).isEqualTo(Storage.STATUS.OPEN);
    assertThat(guard.get()).isNull();
    assertThat(fileId.getLong(manager)).isEqualTo(42L);
    verify(monitor, never()).stop();
    storage.doShutdown();
    assertThat(storage.status).isEqualTo(Storage.STATUS.CLOSED);
    assertThat(guard.get()).isNotNull();
    assertThat(fileId.getLong(manager)).isEqualTo(-1L);
    verify(monitor).stop();
    verify(storage, times(2)).flushAllData();
  }

  /** A histogram-statistics flush error is logged without skipping the checkpoint or shutdown. */
  @Test
  public void shutdownContinuesAfterHistogramStatisticsFlushFailure() throws Exception {
    prepareShutdownTeardown();
    doAnswer(invocation -> false).when(storage).isInError();
    final var manager = mock(IndexHistogramManager.class);
    when(manager.getName()).thenReturn("failing-stats");
    doThrow(new RuntimeException("injected statistics flush failure"))
        .when(manager).flushIfDirty();
    final var engine = mock(BTreeSingleValueIndexEngine.class);
    when(engine.getHistogramManager()).thenReturn(manager);
    setPrivateField(storage, "indexEngines", new java.util.ArrayList<>(java.util.List.of(engine)));

    try (var logs = LogRecordCollector.attachTo(storage.getClass())) {
      storage.doShutdown();
      assertThat(logs.messages()).anyMatch(message -> message.startsWith("SEVERE")
          && message.contains("failing-stats")
          && message.contains("Failed to flush histogram stats"));
    }

    verify(manager).blockRebalancesForStorageShutdown();
    verify(manager).flushIfDirty();
    verify(storage).flushAllData();
    verify(manager).closeStatsFileAfterStorageCheckpoint();
    assertThat(storage.status).isEqualTo(Storage.STATUS.CLOSED);
  }

  /** A histogram file close error does not undo a successful checkpoint or halt shutdown. */
  @Test
  public void shutdownContinuesAfterHistogramStatisticsCloseFailure() throws Exception {
    prepareShutdownTeardown();
    doAnswer(invocation -> false).when(storage).isInError();
    final var manager = mock(IndexHistogramManager.class);
    when(manager.getName()).thenReturn("failing-stats");
    doThrow(new RuntimeException("injected statistics close failure"))
        .when(manager).closeStatsFileAfterStorageCheckpoint();
    final var engine = mock(BTreeSingleValueIndexEngine.class);
    when(engine.getHistogramManager()).thenReturn(manager);
    setPrivateField(storage, "indexEngines", new java.util.ArrayList<>(java.util.List.of(engine)));

    try (var logs = LogRecordCollector.attachTo(storage.getClass())) {
      storage.doShutdown();
      assertThat(logs.messages()).anyMatch(message -> message.startsWith("SEVERE")
          && message.contains("failing-stats")
          && message.contains("Failed to close histogram stats"));
    }

    verify(manager).flushIfDirty();
    verify(storage).flushAllData();
    verify(manager).closeStatsFileAfterStorageCheckpoint();
    verify(writeAheadLog).close();
    assertThat(storage.status).isEqualTo(Storage.STATUS.CLOSED);
  }

  /** A failed final file force preserves dirty metadata and reports after teardown. */
  @Test
  public void shutdownFinalCacheForceFailureMarksDirtyAndReports() throws Exception {
    prepareShutdownTeardown();
    // Run the real tracker checkpoint before injecting the final cache-close failure.
    doAnswer(invocation -> false).when(storage).isInError();
    when(atomicOperationsTable.getSegmentEarliestNotPersistedOperation()).thenReturn(-1L);
    when(writeCache.getMinimalNotFlushedSegment()).thenReturn(null);
    storage.status = Storage.STATUS.OPEN;
    storage.readCache = mock(com.jetbrains.youtrackdb.internal.core.storage.cache.ReadCache.class);
    doThrow(new IOException("injected final force failure"))
        .when(storage.readCache).closeStorage(writeCache);
    assertThatThrownBy(storage::doShutdown)
        .hasMessageContaining("Error during closing of disk cache");
    verify(storage, times(2)).makeStorageDirty();
    verify(storage).postCloseSteps(false, true, 0L);
    assertPublishedCoverage(20L);
    verify(storage.atomicOperationsManager, times(2)).unfreezeWriteOperations(0L);
    assertThat(storage.status).isEqualTo(Storage.STATUS.CLOSED);
  }

  /** A failed dirty-marker write cannot mask the cache error or skip remaining teardown. */
  @Test
  public void shutdownDirtyMarkerFailurePreservesOriginalCacheError() throws Exception {
    prepareShutdownTeardown();
    // Even without another storage error, metadata teardown must see the failed cache close.
    doAnswer(invocation -> false).when(storage).isInError();
    storage.status = Storage.STATUS.OPEN;
    storage.readCache = mock(com.jetbrains.youtrackdb.internal.core.storage.cache.ReadCache.class);
    final var cacheFailure = new IOException("injected final force failure");
    final var dirtyFailure = new IOException("injected metadata write failure");
    final var metadataCloseFailure = new IOException("injected metadata close failure");
    doThrow(cacheFailure).when(storage.readCache).closeStorage(writeCache);
    doNothing().doThrow(dirtyFailure).when(storage).makeStorageDirty();
    doThrow(metadataCloseFailure).when(storage).postCloseSteps(false, true, 0L);

    assertThatThrownBy(storage::doShutdown)
        .hasMessageContaining("Error during closing of disk cache")
        .satisfies(failure -> {
          assertThat(failure.getCause()).isSameAs(cacheFailure);
          assertThat(cacheFailure.getSuppressed())
              .containsExactly(dirtyFailure, metadataCloseFailure);
        });
    verify(writeAheadLog).close();
    verify(storage).postCloseSteps(false, true, 0L);
    verify(storage, never()).postCloseSteps(false, false, 0L);
    assertThat(storage.status).isEqualTo(Storage.STATUS.CLOSED);
  }

  /**
   * YTDB-1394: a data commit pauses after state admission and recovery marking, before timestamp
   * registration. Forced close must wait for its read lock and clear only after commit apply ends.
   */
  @Test(timeout = 30_000)
  public void forcedCloseWaitsForAdmittedCommitBeforeClearingDirtyMarker() throws Exception {
    final var stateLock = prepareForcedClose();
    final var admitted = new CountDownLatch(1);
    final var resume = new CountDownLatch(1);
    final var commitApplied = new AtomicBoolean();
    final var dirty = new AtomicBoolean();
    final var transaction = mock(FrontendTransactionImpl.class);
    final var session = mock(DatabaseSessionEmbedded.class, RETURNS_DEEP_STUBS);
    final var operation = mock(AtomicOperation.class);
    when(transaction.getDatabaseSession()).thenReturn(session);
    when(session.getTxSchemaState()).thenReturn(null);
    when(transaction.getIndexOperations()).thenReturn(Map.of());
    when(transaction.getRecordOperationsInternal()).thenReturn(List.of());
    when(transaction.getAtomicOperation()).thenReturn(operation);
    when(transaction.getRecordSerializationContext())
        .thenReturn(mock(RecordSerializationContext.class));
    doAnswer(invocation -> {
      assertThat(stateLock.isReadLockedByCurrentThread()).isTrue();
      assertThat(storage.status).isEqualTo(Storage.STATUS.OPEN);
      dirty.set(true);
      return null;
    }).when(storage).ensureRecoveryIndicationBeforeTimestamp();
    doAnswer(invocation -> {
      // Model the manager's recovery-marking step before timestamp/table registration.
      storage.ensureRecoveryIndicationBeforeTimestamp();
      admitted.countDown();
      assertThat(resume.await(10, TimeUnit.SECONDS)).isTrue();
      return null;
    }).when(storage.atomicOperationsManager).startToApplyOperations(operation, false, null);
    doAnswer(invocation -> {
      // Shutdown re-marks after its checkpoint and before close-time atomic work.
      assertThat(storage.status).isEqualTo(Storage.STATUS.CLOSING);
      assertThat(stateLock.isWriteLockedByCurrentThread()).isTrue();
      assertThat(commitApplied).isTrue();
      dirty.set(true);
      return null;
    }).when(storage).makeStorageDirty();
    doAnswer(invocation -> {
      assertThat(stateLock.isReadLockedByCurrentThread()).isTrue();
      commitApplied.set(true);
      return null;
    }).when(storage.atomicOperationsManager).ensureThatComponentsUnlocked(operation);
    doAnswer(invocation -> {
      assertThat(commitApplied).as("clean marker must follow admitted commit apply").isTrue();
      assertThat(stateLock.isWriteLockedByCurrentThread()).isTrue();
      dirty.set(false);
      return null;
    }).when(storage).clearStorageDirty();
    doAnswer(invocation -> {
      // Model the final metadata clear after the re-mark and successful cache close.
      assertThat(commitApplied).as("final clean marker must follow admitted commit apply").isTrue();
      assertThat(stateLock.isWriteLockedByCurrentThread()).isTrue();
      assertThat(dirty).as("close-time work must retain the recovery indication").isTrue();
      dirty.set(false);
      return null;
    }).when(storage).postCloseSteps(false, false, 0L);

    final var workers = Executors.newFixedThreadPool(2);
    try {
      final var commit = workers.submit(() -> storage.commit(transaction, false));
      assertThat(admitted.await(10, TimeUnit.SECONDS)).isTrue();
      final var close = workers.submit(() -> storage.close(null, true));
      awaitForcedCloseReaderDrain(stateLock, close);
      assertThat(dirty).isTrue();
      verify(storage, never()).flushAllData();
      verify(storage, never()).clearStorageDirty();
      resume.countDown();
      assertThat(commit.get(10, TimeUnit.SECONDS)).isEmpty();
      close.get(10, TimeUnit.SECONDS);
      verify(storage.atomicOperationsManager).startToApplyOperations(operation, false, null);
      verify(storage.atomicOperationsManager).endAtomicOperation(operation, null);
      verify(storage).clearStorageDirty();
      verify(storage).ensureRecoveryIndicationBeforeTimestamp();
      verify(storage).makeStorageDirty();
      verify(storage).postCloseSteps(false, false, 0L);
      assertThat(dirty).isFalse();
      assertThat(storage.status).isEqualTo(Storage.STATUS.CLOSED);
      assertStateWriteLockReleased(stateLock);
    } finally {
      resume.countDown();
      workers.shutdownNow();
      assertThat(workers.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
  }

  /** A running fuzzy checkpoint keeps forced close outside shutdown until its force returns. */
  @Test(timeout = 30_000)
  public void forcedCloseWaitsForRunningFuzzyCheckpoint() throws Exception {
    assertForcedCloseWaitsForCheckpoint(false);
  }

  /** A running WAL vacuum keeps forced close outside shutdown until its force returns. */
  @Test(timeout = 30_000)
  public void forcedCloseWaitsForRunningWalVacuum() throws Exception {
    assertForcedCloseWaitsForCheckpoint(true);
  }

  /** An idle forced close completes real shutdown, clears the marker and releases write mode. */
  @Test
  public void forcedCloseCompletesNormallyAndReleasesStateWriteLock() throws Exception {
    final var stateLock = prepareForcedClose();
    doAnswer(invocation -> {
      assertThat(stateLock.isWriteLockedByCurrentThread()).isTrue();
      return null;
    }).when(storage).clearStorageDirty();

    storage.close(null, true);

    verify(storage).clearStorageDirty();
    verify(writeAheadLog).close();
    assertThat(storage.status).isEqualTo(Storage.STATUS.CLOSED);
    assertStateWriteLockReleased(stateLock);
  }

  /** A failed initial checkpoint releases forced-close write mode so shutdown can retry. */
  @Test
  public void forcedCloseCheckpointFailureReleasesStateWriteLockForRetry() throws Exception {
    final var stateLock = prepareForcedClose();
    doThrow(new RuntimeException("injected forced-close checkpoint failure"))
        .doCallRealMethod().when(storage).flushAllData();

    assertThatThrownBy(() -> storage.close(null, true))
        .hasMessageContaining("injected forced-close checkpoint failure");
    assertThat(storage.status).isEqualTo(Storage.STATUS.OPEN);
    verify(storage, never()).clearStorageDirty();
    assertStateWriteLockReleased(stateLock);
    storage.close(null, true);
    assertThat(storage.status).isEqualTo(Storage.STATUS.CLOSED);
    assertStateWriteLockReleased(stateLock);
  }

  /** Checked failures and Errors keep the existing reporting path and release forced-close mode. */
  @Test
  public void forcedCloseReleasesStateWriteLockAfterCheckedFailureAndError() throws Exception {
    final var stateLock = prepareForcedClose();
    doThrow(new IOException("injected checked shutdown failure"))
        .doThrow(new AssertionError("injected shutdown error")).when(storage).doShutdown();

    assertThatThrownBy(() -> storage.close(null, true))
        .hasCauseInstanceOf(IOException.class);
    assertStateWriteLockReleased(stateLock);
    assertThatThrownBy(() -> storage.close(null, true))
        .isInstanceOf(AssertionError.class).hasMessage("injected shutdown error");
    assertStateWriteLockReleased(stateLock);
  }

  /** Non-forced close delegates within ten seconds while another thread holds state read mode. */
  @Test
  public void nonForcedCloseDoesNotAcquireStateWriteLock() throws Exception {
    final var stateLock = prepareForcedClose();
    final var session = mock(DatabaseSessionEmbedded.class);
    doNothing().when(storage).close(session);
    final var worker = Executors.newSingleThreadExecutor();
    stateLock.readLock().lock();
    try {
      worker.submit(() -> storage.close(session, false)).get(10, TimeUnit.SECONDS);
      verify(storage).close(session);
      verify(storage, never()).doShutdown();
    } finally {
      // Lock acquisition ignores interrupts, so release the reader before stopping the worker.
      stateLock.readLock().unlock();
      worker.shutdownNow();
      assertThat(worker.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
    assertStateWriteLockReleased(stateLock);
  }

  private ScalableRWLock prepareForcedClose() throws Exception {
    prepareShutdownTeardown();
    final var stateLock = new ScalableRWLock();
    setPrivateField(storage, "stateLock", stateLock);
    setPrivateField(storage, "error", new AtomicReference<Throwable>());
    setPrivateField(storage, "beforeCommitApplyTestAction", new AtomicReference<>());
    doAnswer(invocation -> false).when(storage).isInError();
    when(atomicOperationsTable.getSegmentEarliestNotPersistedOperation()).thenReturn(-1L);
    when(writeCache.getMinimalNotFlushedSegment()).thenReturn(null);
    return stateLock;
  }

  private void assertForcedCloseWaitsForCheckpoint(final boolean vacuum) throws Exception {
    final var stateLock = prepareForcedClose();
    setPrivateField(storage, "walVacuumInProgress", new AtomicBoolean(true));
    when(writeAheadLog.begin()).thenReturn(new LogSequenceNumber(1, 1));
    when(writeAheadLog.end()).thenReturn(checkpointLsn);
    when(writeAheadLog.nonActiveSegments()).thenReturn(new long[] {3L});
    final var forcing = new CountDownLatch(1);
    final var resume = new CountDownLatch(1);
    doAnswer(invocation -> {
      assertThat(stateLock.isReadLockedByCurrentThread()).isTrue();
      forcing.countDown();
      assertThat(resume.await(10, TimeUnit.SECONDS)).isTrue();
      return null;
    }).when(writeCache).syncDataFiles();
    final var workers = Executors.newFixedThreadPool(2);
    try {
      final var checkpoint = workers.submit(() -> {
        if (vacuum) {
          storage.runWALVacuum();
        } else {
          storage.makeFuzzyCheckpoint();
        }
      });
      assertThat(forcing.await(10, TimeUnit.SECONDS)).isTrue();
      final var close = workers.submit(() -> storage.close(null, true));
      awaitForcedCloseReaderDrain(stateLock, close);
      assertThat(storage.status).isEqualTo(Storage.STATUS.OPEN);
      verify(storage, never()).flushAllData();
      verify(storage, never()).clearStorageDirty();
      resume.countDown();
      checkpoint.get(10, TimeUnit.SECONDS);
      close.get(10, TimeUnit.SECONDS);
      verify(storage).clearStorageDirty();
      assertThat(storage.status).isEqualTo(Storage.STATUS.CLOSED);
      assertStateWriteLockReleased(stateLock);
    } finally {
      resume.countDown();
      workers.shutdownNow();
      assertThat(workers.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
  }

  private static void awaitForcedCloseReaderDrain(
      final ScalableRWLock stateLock, final Future<?> close) throws Exception {
    // ScalableRWLock sets the observable write bit before draining existing readers.
    // Waiting for that bit proves close reached lock acquisition, not just worker scheduling.
    final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!stateLock.isWriteLocked() && !close.isDone() && System.nanoTime() < deadline) {
      Thread.yield();
    }
    if (close.isDone()) {
      close.get(10, TimeUnit.SECONDS);
      throw new AssertionError("forced close completed while an admitted reader was paused");
    }
    assertThat(stateLock.isWriteLocked()).as("forced close must reach reader drain").isTrue();
    assertThat(close.isDone()).isFalse();
  }

  private static void assertStateWriteLockReleased(final ScalableRWLock stateLock) {
    assertThat(stateLock.writeLock().tryLock()).as("forced close must release write mode").isTrue();
    stateLock.writeLock().unlock();
  }

  /** A full checkpoint rejects in-progress operations before making any deletion decision. */
  @Test
  public void inProgressOperationPreventsEveryWalCutAndDirtyMarkerChange() throws Exception {
    when(atomicOperationsTable.getSegmentEarliestOperationInProgress()).thenReturn(4L);

    assertThatThrownBy(storage::flushAllData)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("atomic operations in progress");

    verify(writeAheadLog, never()).cutTill(any());
    verify(writeAheadLog, never())
        .cutAllSegmentsSmallerThan(org.mockito.ArgumentMatchers.anyLong());
    verify(storage, never()).clearStorageDirty();
  }

  /** A failed vacuum flush ends the invocation without synchronizing or deleting WAL. */
  @Test(timeout = 10_000)
  public void vacuumStopsWhenFlushCannotProgress() throws Exception {
    setPrivateField(storage, "stateLock", new ScalableRWLock());
    setPrivateField(storage, "walVacuumInProgress", new AtomicBoolean(true));
    storage.status = Storage.STATUS.OPEN;

    when(writeAheadLog.nonActiveSegments()).thenReturn(new long[] {3L});
    when(writeAheadLog.activeSegment()).thenReturn(4L);
    doThrow(new RuntimeException("latched page write failure"))
        .when(writeCache).flushTillSegment(4L);

    storage.runWALVacuum();

    verify(writeCache).getMinimalNotFlushedSegment();
    verify(writeCache).flushTillSegment(4L);
    verify(writeCache, never()).syncDataFiles();
    verify(writeAheadLog, never()).cutAllSegmentsSmallerThan(anyLong());
  }

  /** A tracker-only boundary stops vacuum without synchronization and releases the state lock. */
  @Test(timeout = 10_000)
  public void vacuumStopsWhenRetainedBoundaryCannotProgress() throws Exception {
    final var stateLock = new ScalableRWLock();
    final var flushCalls = new AtomicInteger();
    setPrivateField(storage, "stateLock", stateLock);
    final var vacuumInProgress = new AtomicBoolean(true);
    setPrivateField(storage, "walVacuumInProgress", vacuumInProgress);
    storage.status = Storage.STATUS.OPEN;

    when(writeAheadLog.nonActiveSegments()).thenReturn(new long[] {4L, 8L});
    when(writeAheadLog.activeSegment()).thenReturn(9L);
    when(writeCache.getMinimalNotFlushedSegment()).thenReturn(4L);
    doAnswer(
        invocation -> {
          if (flushCalls.incrementAndGet() > 1) {
            throw new AssertionError("vacuum retried an unchanged tracker-only boundary");
          }
          return null;
        })
        .when(writeCache)
        .flushTillSegment(6L);

    storage.runWALVacuum();

    verify(writeCache).flushTillSegment(6L);
    verify(writeCache, never()).syncDataFiles();
    verify(writeAheadLog, never()).cutAllSegmentsSmallerThan(anyLong());
    verify(atomicOperationsTable, never()).compactTable();
    assertThat(vacuumInProgress).isFalse();
    assertThat(stateLock.writeLock().tryLock(1, TimeUnit.SECONDS)).isTrue();
    stateLock.writeLock().unlock();
  }

  /** A changing cache boundary keeps vacuum flushing until it reaches the requested segment. */
  @Test
  public void vacuumContinuesWhileRetainedBoundaryProgresses() throws Exception {
    setPrivateField(storage, "stateLock", new ScalableRWLock());
    setPrivateField(storage, "walVacuumInProgress", new AtomicBoolean(true));
    storage.status = Storage.STATUS.OPEN;

    when(writeAheadLog.nonActiveSegments()).thenReturn(new long[] {4L, 8L});
    when(writeAheadLog.activeSegment()).thenReturn(9L);
    when(writeCache.getMinimalNotFlushedSegment()).thenReturn(4L, 5L, 6L, 6L);
    when(atomicOperationsTable.getSegmentEarliestNotPersistedOperation()).thenReturn(-1L);

    storage.runWALVacuum();

    verify(writeCache, times(2)).flushTillSegment(6L);
    verify(atomicOperationsTable).compactTable();
    verify(writeCache).syncDataFiles();
    verify(writeAheadLog).cutAllSegmentsSmallerThan(6L);
  }

  /** A concurrently published earlier boundary receives another flush opportunity. */
  @Test
  public void vacuumRetriesWhenRetainedBoundaryMovesBackward() throws Exception {
    setPrivateField(storage, "stateLock", new ScalableRWLock());
    setPrivateField(storage, "walVacuumInProgress", new AtomicBoolean(true));
    storage.status = Storage.STATUS.OPEN;

    when(writeAheadLog.nonActiveSegments()).thenReturn(new long[] {4L, 8L});
    when(writeAheadLog.activeSegment()).thenReturn(9L);
    when(writeCache.getMinimalNotFlushedSegment()).thenReturn(5L, 4L, 6L, 6L);
    when(atomicOperationsTable.getSegmentEarliestNotPersistedOperation()).thenReturn(-1L);

    storage.runWALVacuum();

    verify(writeCache, times(2)).flushTillSegment(6L);
    verify(writeCache).syncDataFiles();
    verify(writeAheadLog).cutAllSegmentsSmallerThan(6L);
  }

  /** Operation-first sampling observes a requirement transferred into cache during the sample. */
  @Test
  public void operationToCacheTransferCannotEscapeBothOwnershipSamples() throws Exception {
    var cacheRequirementPublished = new AtomicBoolean();
    when(atomicOperationsTable.getSegmentEarliestNotPersistedOperation()).thenAnswer(invocation -> {
      cacheRequirementPublished.set(true);
      return -1L;
    });
    when(writeCache.getMinimalNotFlushedSegment())
        .thenAnswer(invocation -> cacheRequirementPublished.get() ? 6L : null);

    storage.flushAllData();

    var ownershipOrder = inOrder(atomicOperationsTable, writeCache);
    ownershipOrder.verify(atomicOperationsTable).getSegmentEarliestNotPersistedOperation();
    ownershipOrder.verify(writeCache).getMinimalNotFlushedSegment();
    verify(writeAheadLog).cutAllSegmentsSmallerThan(6);
    verify(writeAheadLog, never()).cutTill(any());
    verify(storage, never()).clearStorageDirty();
  }

  /** Installs constructor-owned online maintenance fields on the real-method mock. */
  private void prepareOnlineMaintenance() throws Exception {
    setPrivateField(storage, "stateLock", new ScalableRWLock());
    setPrivateField(storage, "walVacuumInProgress", new AtomicBoolean(true));
    setPrivateField(storage, "indexEngines", new java.util.ArrayList<>());
    storage.status = Storage.STATUS.OPEN;
  }

  /** Counts WAL cuts without changing Mockito verification state inside a checkpoint hook. */
  private long cutCalls(String name) {
    return mockingDetails(writeAheadLog).getInvocations().stream()
        .filter(invocation -> invocation.getMethod().getName().equals(name))
        .count();
  }

  /** A fuzzy sample retains protection transferred from the table to cache below its anchor. */
  @Test
  public void fuzzyCheckpointObservesOperationToCacheTransfer() throws Exception {
    prepareFuzzyCheckpoint();
    publishCacheProtectionDuringTableSample();

    storage.makeFuzzyCheckpoint();

    verify(writeCache).syncDataFiles();
    verify(writeAheadLog).cutAllSegmentsSmallerThan(6L);
    assertTableBeforeCacheTransferSample();
  }

  /** The final vacuum sample sees a transfer even when earlier flush-loop cache reads miss it. */
  @Test
  public void vacuumObservesOperationToCacheTransferInFinalSample() throws Exception {
    setPrivateField(storage, "stateLock", new ScalableRWLock());
    setPrivateField(storage, "walVacuumInProgress", new AtomicBoolean(true));
    storage.status = Storage.STATUS.OPEN;
    when(writeAheadLog.nonActiveSegments()).thenReturn(new long[] {3L});
    publishCacheProtectionDuringTableSample();

    storage.runWALVacuum();

    verify(writeCache).syncDataFiles();
    verify(writeAheadLog).cutAllSegmentsSmallerThan(6L);
    assertTableBeforeCacheTransferSample();
  }

  private void publishCacheProtectionDuringTableSample() {
    final var cacheRequirementPublished = new AtomicBoolean();
    when(atomicOperationsTable.getSegmentEarliestNotPersistedOperation()).thenAnswer(invocation -> {
      // The operation publishes its pages before it leaves the table. The sample sees no entry.
      cacheRequirementPublished.set(true);
      return -1L;
    });
    when(writeCache.getMinimalNotFlushedSegment())
        .thenAnswer(invocation -> cacheRequirementPublished.get() ? 6L : null);
  }

  private void assertTableBeforeCacheTransferSample() {
    final var ownershipOrder = inOrder(atomicOperationsTable, writeCache);
    ownershipOrder.verify(atomicOperationsTable).getSegmentEarliestNotPersistedOperation();
    ownershipOrder.verify(writeCache).getMinimalNotFlushedSegment();
  }

  /** A cache boundary below the fuzzy anchor still limits the cut. */
  @Test
  public void fuzzyCheckpointKeepsEarlierCacheProtection() throws Exception {
    prepareFuzzyCheckpoint();
    when(atomicOperationsTable.getSegmentEarliestNotPersistedOperation()).thenReturn(-1L);
    when(writeCache.getMinimalNotFlushedSegment()).thenReturn(7L);

    storage.makeFuzzyCheckpoint();

    verify(writeCache).syncDataFiles();
    verify(writeAheadLog).cutAllSegmentsSmallerThan(7L);
  }

  /** Operation protection below both the fuzzy anchor and cache boundary still wins. */
  @Test
  public void fuzzyCheckpointKeepsEarlierOperationProtection() throws Exception {
    prepareFuzzyCheckpoint();
    when(atomicOperationsTable.getSegmentEarliestNotPersistedOperation()).thenReturn(5L);
    when(writeCache.getMinimalNotFlushedSegment()).thenReturn(9L);

    storage.makeFuzzyCheckpoint();

    verify(writeCache).syncDataFiles();
    verify(writeAheadLog).cutAllSegmentsSmallerThan(5L);
  }

  /** With no cache protection, a fuzzy checkpoint caps its WAL end at the active anchor. */
  @Test
  public void fuzzyCheckpointCapsWalEndWithoutCacheProtection() throws Exception {
    prepareFuzzyCheckpoint();
    when(writeAheadLog.activeSegment()).thenReturn(10L);
    when(atomicOperationsTable.getSegmentEarliestNotPersistedOperation()).thenReturn(-1L);
    when(writeCache.getMinimalNotFlushedSegment()).thenReturn(null);

    storage.makeFuzzyCheckpoint();

    verify(writeCache).syncDataFiles();
    verify(writeAheadLog).cutAllSegmentsSmallerThan(10L);
  }

  /** An anchor at WAL begin preserves the fuzzy no-progress exit even with a later cache. */
  @Test
  public void fuzzyCheckpointDoesNotSyncWhenAnchorCannotAdvance() throws Exception {
    prepareFuzzyCheckpoint();
    when(writeAheadLog.activeSegment()).thenReturn(1L);
    when(atomicOperationsTable.getSegmentEarliestNotPersistedOperation()).thenReturn(-1L);
    when(writeCache.getMinimalNotFlushedSegment()).thenReturn(9L);

    storage.makeFuzzyCheckpoint();

    verify(writeCache, never()).syncDataFiles();
    verify(writeAheadLog, never()).cutAllSegmentsSmallerThan(anyLong());
  }

  /** An operation below the final vacuum anchor still retains its earlier WAL segment. */
  @Test
  public void vacuumKeepsEarlierOperationProtection() throws Exception {
    setPrivateField(storage, "stateLock", new ScalableRWLock());
    setPrivateField(storage, "walVacuumInProgress", new AtomicBoolean(true));
    storage.status = Storage.STATUS.OPEN;
    when(writeAheadLog.nonActiveSegments()).thenReturn(new long[] {3L});
    when(writeAheadLog.activeSegment()).thenReturn(10L);
    when(atomicOperationsTable.getSegmentEarliestNotPersistedOperation()).thenReturn(5L);
    when(writeCache.getMinimalNotFlushedSegment()).thenReturn(null);

    storage.runWALVacuum();

    verify(writeCache).syncDataFiles();
    verify(writeAheadLog).cutAllSegmentsSmallerThan(5L);
  }

  /** Rotation after logging cannot raise the unprotected full-flush cut above its record. */
  @Test
  public void unprotectedFullFlushKeepsEarlierLoggedBoundaryAfterRotation() throws Exception {
    when(writeAheadLog.activeSegment()).thenReturn(21L);
    when(atomicOperationsTable.getSegmentEarliestNotPersistedOperation()).thenReturn(-1L);
    when(writeCache.getMinimalNotFlushedSegment()).thenReturn(null);

    storage.flushAllData();

    var order = inOrder(writeAheadLog, writeCache, atomicOperationsTable);
    order.verify(writeAheadLog).log(any());
    order.verify(writeCache).flush();
    order.verify(writeAheadLog).activeSegment();
    order.verify(atomicOperationsTable).getSegmentEarliestOperationInProgress();
    order.verify(writeAheadLog).flush();
    order.verify(atomicOperationsTable).getSegmentEarliestNotPersistedOperation();
    order.verify(writeCache).getMinimalNotFlushedSegment();
    order.verify(writeAheadLog).cutAllSegmentsSmallerThan(checkpointLsn.getSegment());
    verify(writeAheadLog, never()).cutAllSegmentsSmallerThan(21L);
    verify(storage).clearStorageDirty();
  }

  /** Memory WAL accepts the zero anchor in protected and unprotected full flushes. */
  @Test
  public void memoryWalFullFlushAcceptsZeroAnchorAndNoOpCuts() throws Exception {
    var memoryWal = org.mockito.Mockito.spy(new MemoryWriteAheadLog());
    storage.writeAheadLog = memoryWal;
    setPrivateField(storage, "stateLock", new ScalableRWLock());
    setPrivateField(storage, "walVacuumInProgress", new AtomicBoolean(true));
    when(atomicOperationsTable.getSegmentEarliestNotPersistedOperation()).thenReturn(-1L);
    when(writeCache.getMinimalNotFlushedSegment()).thenReturn(7L, (Long) null);

    storage.flushAllData();
    storage.flushAllData();

    verify(memoryWal, times(2)).cutAllSegmentsSmallerThan(0L);
    verify(memoryWal, never()).cutTill(any());
    verify(storage, times(1)).clearStorageDirty();
    assertThat(memoryWal.activeSegment()).isZero();
    assertThat(memoryWal.preflightCut(7).removesSegments()).isFalse();
    storage.runWALVacuum();
  }

  /** Every ordinary caller completes both durability barriers before its single bounded cut. */
  @Test
  public void allCallersPublishBeforeCutWithRemovingPreflight() throws Exception {
    for (var caller : CutCaller.values()) {
      prepareCaller(caller);
      final var events = new ArrayList<String>();
      doAnswer(call -> {
        events.add("floor");
        return null;
      }).when(storage).saveCheckpointFloor(anyLong());
      doAnswer(call -> {
        events.add("data");
        return null;
      }).when(writeCache).flush();
      doAnswer(call -> {
        events.add("data");
        return null;
      }).when(writeCache).syncDataFiles();
      doAnswer(call -> {
        assertPublishedCoverage(caller.boundary);
        assertThat(events).containsSubsequence("data", "forceFile", "published");
        assertThat(events.indexOf("floor")).isLessThan(events.indexOf("forceFile"));
        events.add("cut");
        return true;
      }).when(writeAheadLog).cutAllSegmentsSmallerThan(caller.boundary);
      try (var publisher = observeFilesystem(call -> {
        final var result = call.callRealMethod();
        final var method = call.getMethod().getName();
        if (method.equals("forceFile")) {
          events.add(method);
        } else if (performsFolderForce(call) || method.equals("windowsMove")) {
          events.add("published");
        }
        return result;
      })) {
        invokeCaller(caller);
        assertThat(publisher.constructed()).hasSize(1);
      }
      verify(storage).checkpointChangedPages(caller.boundary);
      verify(writeAheadLog, times(1)).cutAllSegmentsSmallerThan(anyLong());
      verify(writeAheadLog, never()).cutTill(any());
      assertThat(events).endsWith("cut");
    }
  }

  /** Failed publication and failed durable invalidation forbid every cut, then callers retry. */
  @Test
  public void allCallersReportFailedInvalidationAndRetryWithoutCut() throws Exception {
    for (var caller : CutCaller.values()) {
      prepareCaller(caller);
      Files.createDirectory(sideFile);
      final var blocker = sideFile.resolve("blocker");
      Files.writeString(blocker, "retain authority");
      try (var logs = LogRecordCollector.attachTo(storage.getClass())) {
        assertThatThrownBy(() -> invokeCaller(caller))
            .isInstanceOf(caller == CutCaller.FUZZY ? YTIOException.class : StorageException.class)
            .hasCauseInstanceOf(IOException.class)
            .rootCause().hasMessageContaining("side-file invalidation failed");
        if (caller == CutCaller.VACUUM) {
          assertThat(logs.messages()).anyMatch(message -> message.startsWith("SEVERE")
              && message.contains("Error during flushing"));
          assertThat(vacuumAdmission()).isFalse();
        }
      }
      verify(writeAheadLog, never()).cutAllSegmentsSmallerThan(anyLong());
      verify(storage, never()).clearStorageDirty();
      Files.delete(blocker);
      Files.delete(sideFile);
      invokeCaller(caller);
      assertPublishedCoverage(caller.boundary);
      verify(writeAheadLog).cutAllSegmentsSmallerThan(caller.boundary);
    }
  }

  /** A recoverable save failure logs and durably invalidates authority before the allowed cut. */
  @Test
  public void allCallersCutOnlyAfterDurableInvalidationOfFailedSave() throws Exception {
    for (var caller : CutCaller.values()) {
      prepareCaller(caller);
      final var invalidated = new AtomicBoolean();
      final var failNextForce = new AtomicBoolean(true);
      doAnswer(call -> {
        assertThat(invalidated).isTrue();
        assertThat(!Files.exists(sideFile) || Files.size(sideFile) == 0).isTrue();
        return true;
      }).when(writeAheadLog).cutAllSegmentsSmallerThan(caller.boundary);
      try (var publisher = observeFilesystem(call -> {
        if (call.getMethod().getName().equals("forceFile") && failNextForce.getAndSet(false)) {
          throw new IOException("injected tracker force failure");
        }
        final var result = call.callRealMethod();
        if (call.getMethod().getName().equals("forceFolder")
            || call.getMethod().getName().equals("windowsMove")
            || call.getMethod().getName().equals("truncateAndForce")) {
          invalidated.set(true);
        }
        return result;
      }); var logs = LogRecordCollector.attachTo(ChangedPageTrackerFile.class)) {
        invokeCaller(caller);
        assertThat(publisher.constructed()).hasSize(1);
        assertThat(logs.messages()).anyMatch(message -> message.contains("Failed to save"));
      }
      verify(writeAheadLog).cutAllSegmentsSmallerThan(caller.boundary);
    }
  }

  /** Unavailable prediction neither publishes nor cuts, and unprotected flush keeps recovery. */
  @Test
  public void allCallersLeaveRecoveryPendingWhenPreflightUnavailable() throws Exception {
    for (var caller : CutCaller.values()) {
      prepareCaller(caller);
      doThrow(new IllegalStateException("closed inventory"))
          .when(writeAheadLog).preflightCut(caller.boundary);
      try (var publisher = observeFilesystem(call -> call.callRealMethod())) {
        invokeCaller(caller);
        assertThat(publisher.constructed()).hasSize(1);
      }
      assertThat(Files.exists(sideFile)).isFalse();
      verify(writeAheadLog, never()).cutAllSegmentsSmallerThan(anyLong());
      verify(storage, never()).clearStorageDirty();
    }
  }

  /** A blocked preflight skips both forces but still uses the bounded cut and normal clear rule. */
  @Test
  public void noRemovalPredictionSkipsSaveWithoutInventingCoverage() throws Exception {
    for (var caller : CutCaller.values()) {
      prepareCaller(caller);
      doReturn(new WriteAheadLog.CutPreflight(false, 1, null))
          .when(writeAheadLog).preflightCut(caller.boundary);
      try (var publisher = observeFilesystem(call -> {
        assertThat(call.getMethod().getName()).isNotIn("forceFile", "forceFolder", "windowsMove");
        return call.callRealMethod();
      })) {
        invokeCaller(caller);
        assertThat(publisher.constructed()).hasSize(1);
      }
      verify(writeAheadLog).cutAllSegmentsSmallerThan(1L);
      assertThat(Files.exists(sideFile)).isFalse();
      if (caller == CutCaller.UNPROTECTED) {
        verify(storage).clearStorageDirty();
      } else {
        verify(storage, never()).clearStorageDirty();
      }
    }
  }

  /** An Error at tracker force propagates unchanged after cleanup and never invokes cutting. */
  @Test
  public void allCallersPropagateTrackerErrorWithoutCut() throws Exception {
    for (var caller : CutCaller.values()) {
      prepareCaller(caller);
      final var failure = new AssertionError("injected tracker force error");
      try (var publisher = observeFilesystem(call -> {
        if (call.getMethod().getName().equals("forceFile")) {
          throw failure;
        }
        return call.callRealMethod();
      })) {
        assertThatThrownBy(() -> invokeCaller(caller)).isSameAs(failure);
        assertThat(publisher.constructed()).hasSize(1);
      }
      verify(writeAheadLog, never()).cutAllSegmentsSmallerThan(anyLong());
      verify(storage, never()).clearStorageDirty();
      if (caller == CutCaller.VACUUM) {
        assertThat(vacuumAdmission()).isFalse();
      }
    }
  }

  /** Inventory loss in the cutter remains a reported failure after publication, not unavailability. */
  @Test
  public void allCallersReportCutterInventoryLossAndKeepPublicationForRetry() throws Exception {
    for (var caller : CutCaller.values()) {
      prepareCaller(caller);
      final var failure = new NoSuchElementException("inventory lost while cutting");
      doAnswer(call -> {
        assertPublishedCoverage(caller.boundary);
        throw failure;
      }).when(writeAheadLog).cutAllSegmentsSmallerThan(caller.boundary);
      try (var logs = LogRecordCollector.attachTo(storage.getClass())) {
        final var assertion = assertThatThrownBy(() -> invokeCaller(caller));
        if (caller == CutCaller.VACUUM) {
          assertion.isInstanceOf(StorageException.class).hasCause(failure);
          assertThat(logs.messages()).anyMatch(message -> message.startsWith("SEVERE")
              && message.contains("Error during flushing"));
          assertThat(vacuumAdmission()).isFalse();
        } else {
          assertion.isSameAs(failure);
        }
      }
      assertPublishedCoverage(caller.boundary);
      verify(storage, never()).clearStorageDirty();
      doReturn(true).when(writeAheadLog).cutAllSegmentsSmallerThan(caller.boundary);
      invokeCaller(caller);
      verify(writeAheadLog, times(2)).cutAllSegmentsSmallerThan(caller.boundary);
    }
  }

  /** Fuzzy cancellation before state admission reports interruption without publishing or cutting. */
  @Test
  public void fuzzyInterruptBeforeAdmissionSkipsTrackerAndCut() throws Exception {
    prepareCaller(CutCaller.FUZZY);
    Thread.currentThread().interrupt();
    try {
      assertThatThrownBy(storage::makeFuzzyCheckpoint)
          .isInstanceOf(
              com.jetbrains.youtrackdb.internal.common.concur.lock.ThreadInterruptedException.class);
      verify(storage, never()).checkpointChangedPages(anyLong());
      verify(writeAheadLog, never()).cutAllSegmentsSmallerThan(anyLong());
      assertThat(Files.exists(sideFile)).isFalse();
    } finally {
      Thread.interrupted();
    }
  }

  /** Both background callers preserve cancellation while the cutter sees a cleared flag. */
  @Test(timeout = 30_000)
  public void checkpointThreadPreservesInterruptAfterInvalidationAndRetries() throws Exception {
    final var worker = Executors.newSingleThreadExecutor(r -> new Thread(r, "checkpoint-test"));
    try {
      for (var caller : List.of(CutCaller.FUZZY, CutCaller.VACUUM)) {
        prepareCaller(caller);
        doAnswer(call -> {
          assertThat(Thread.currentThread().isInterrupted()).isFalse();
          // Durable invalidation removes the file or publishes an empty file on Windows.
          assertThat(!Files.exists(sideFile)
              || (Files.isRegularFile(sideFile) && Files.size(sideFile) == 0)).isTrue();
          return true;
        }).when(writeAheadLog).cutAllSegmentsSmallerThan(caller.boundary);
        // Cancellation arrives after state admission but before the tracker channel force.
        doAnswer(call -> {
          Thread.currentThread().interrupt();
          return null;
        }).when(writeCache).syncDataFiles();
        worker.submit(() -> {
          try {
            invokeCaller(caller);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
          } finally {
            Thread.interrupted();
          }
        }).get(10, TimeUnit.SECONDS);
        doReturn(true).when(writeAheadLog).cutAllSegmentsSmallerThan(caller.boundary);
        doNothing().when(writeCache).syncDataFiles();
        worker.submit(() -> invokeCaller(caller)).get(10, TimeUnit.SECONDS);
        assertPublishedCoverage(caller.boundary);
      }
    } finally {
      worker.shutdownNow();
      assertThat(worker.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
  }

  /** A real shutdown checkpoint failure releases its first pause and restores OPEN for retry. */
  @Test
  public void shutdownTrackerFailureReleasesPauseAndCompletesRealRetry() throws Exception {
    final var stateLock = prepareForcedClose();
    final var paused = new AtomicBoolean();
    doAnswer(call -> {
      paused.set(true);
      return 0L;
    }).when(storage.atomicOperationsManager)
        .freezeWriteOperations(any(), org.mockito.ArgumentMatchers.isNull());
    doAnswer(call -> {
      paused.set(false);
      return null;
    }).when(storage.atomicOperationsManager).unfreezeWriteOperations(0L);
    Files.createDirectory(sideFile);
    final var blocker = sideFile.resolve("blocker");
    Files.writeString(blocker, "retain authority");
    assertThatThrownBy(() -> storage.close(null, true)).isInstanceOf(StorageException.class)
        .rootCause().hasMessageContaining("side-file invalidation failed");
    assertThat(storage.status).isEqualTo(Storage.STATUS.OPEN);
    verify(storage.atomicOperationsManager).unfreezeWriteOperations(0L);
    verify(writeAheadLog, never()).cutAllSegmentsSmallerThan(anyLong());
    verify(storage, never()).clearStorageDirty();
    assertStateWriteLockReleased(stateLock);
    assertThat(paused).isFalse();
    Files.delete(blocker);
    Files.delete(sideFile);
    final var forces = new AtomicInteger();
    try (var publisher = observeFilesystem(call -> {
      final var method = call.getMethod().getName();
      if (method.equals("forceFile") || performsFolderForce(call) || method.equals("windowsMove")) {
        assertThat(paused).isTrue();
        assertThat(stateLock.isWriteLockedByCurrentThread()).isTrue();
        forces.incrementAndGet();
      }
      return call.callRealMethod();
    })) {
      storage.close(null, true);
      assertThat(publisher.constructed()).hasSize(1);
      assertThat(forces.get()).isEqualTo(2);
    }
    assertThat(paused).isFalse();
    assertPublishedCoverage(20L);
    assertThat(storage.status).isEqualTo(Storage.STATUS.CLOSED);
    verify(storage.atomicOperationsManager, times(3)).unfreezeWriteOperations(0L);
    assertStateWriteLockReleased(stateLock);
  }

  private static boolean performsFolderForce(InvocationOnMock call) {
    // The null recorder delegates to the one-argument force.
    return call.getMethod().getName().equals("forceFolder")
        && (call.getArguments().length == 1 || call.getArgument(1) != null);
  }

  /** Final clean-close metadata is separate from an unavailable earlier tracker checkpoint. */
  @Test
  public void shutdownUnavailableCheckpointStillReachesSeparateFinalCloseClear() throws Exception {
    prepareForcedClose();
    doThrow(new IllegalStateException("closed inventory"))
        .when(writeAheadLog).preflightCut(20L);
    storage.close(null, true);
    verify(storage, never()).clearStorageDirty();
    verify(storage).makeStorageDirty();
    verify(storage).postCloseSteps(false, false, 0L);
    verify(storage.atomicOperationsManager, times(2)).unfreezeWriteOperations(0L);
    verify(writeAheadLog, never()).cutAllSegmentsSmallerThan(anyLong());
    assertThat(storage.status).isEqualTo(Storage.STATUS.CLOSED);
  }

  private void prepareCaller(CutCaller caller) throws Exception {
    clearInvocations(storage, writeAheadLog, writeCache);
    Files.deleteIfExists(sideFile);
    tracker = new ChangedPageTracker();
    prepareFuzzyCheckpoint();
    setPrivateField(storage, "walVacuumInProgress", new AtomicBoolean(true));
    when(writeAheadLog.nonActiveSegments()).thenReturn(new long[] {3L});
    when(atomicOperationsTable.getSegmentEarliestNotPersistedOperation())
        .thenReturn(caller == CutCaller.PROTECTED ? 7L : -1L);
    when(writeCache.getMinimalNotFlushedSegment()).thenReturn(null);
  }

  private AtomicBoolean vacuumAdmission() throws Exception {
    final var field = AbstractStorage.class.getDeclaredField("walVacuumInProgress");
    field.setAccessible(true);
    return (AtomicBoolean) field.get(storage);
  }

  private void invokeCaller(CutCaller caller) {
    switch (caller) {
      case FUZZY -> storage.makeFuzzyCheckpoint();
      case VACUUM -> {
        try {
          vacuumAdmission().set(true);
        } catch (Exception e) {
          throw new AssertionError(e);
        }
        storage.runWALVacuum();
      }
      case PROTECTED, UNPROTECTED -> storage.flushAllData();
    }
  }

  private void assertPublishedCoverage(long segment) throws IOException {
    assertThat(Files.isRegularFile(sideFile)).isTrue();
    try (var in = new DataInputStream(Files.newInputStream(sideFile))) {
      assertThat(in.readInt()).isEqualTo(0x59544350);
      assertThat(in.readInt()).isEqualTo(1);
      in.readUnsignedByte();
      assertThat(new LogSequenceNumber(in).getSegment()).isEqualTo(segment);
    }
    assertThat(Files.exists(sideFile.resolveSibling(ChangedPageTrackerFile.TEMPORARY_FILE_NAME)))
        .isFalse();
  }

  private CASDiskWriteAheadLog createWal() throws IOException {
    // Wait for concurrent engine startup to install the metrics registry used by the WAL.
    YouTrackDBEnginesManager.startUp(false);
    final var directory = folder.newFolder().toPath();
    return new CASDiskWriteAheadLog("force", directory, directory,
        ContextConfiguration.WAL_DEFAULT_NAME, 100, 64, null, null,
        Integer.MAX_VALUE, Integer.MAX_VALUE, 20, true, Locale.US, -1,
        1000, false, false, false, 10);
  }

  private enum CutCaller {
    FUZZY(20), VACUUM(20), PROTECTED(7), UNPROTECTED(20);

    private final long boundary;

    CutCaller(long boundary) {
      this.boundary = boundary;
    }
  }

  private void prepareFuzzyCheckpoint() throws Exception {
    setPrivateField(storage, "stateLock", new ScalableRWLock());
    setPrivateField(storage, "indexEngines", new java.util.ArrayList<>());
    storage.status = Storage.STATUS.OPEN;
    when(writeAheadLog.begin()).thenReturn(new LogSequenceNumber(1, 1));
    when(writeAheadLog.end()).thenReturn(checkpointLsn);
  }

  /** Installs the fields needed to run shutdown through metadata teardown in this mock fixture. */
  private void prepareShutdownTeardown() throws Exception {
    setPrivateField(storage, "shutdownDuration",
        com.jetbrains.youtrackdb.internal.common.profiler.metrics.Stopwatch.NOOP);
    setPrivateField(storage, "indexEngines", new java.util.ArrayList<>());
    for (final var field : new String[] {"linkCollectionsBTreeManager", "collections",
        "collectionMap", "indexEngineNameMap", "sharedSnapshotIndex", "visibilityIndex",
        "snapshotIndexSize", "sharedEdgeSnapshotIndex", "edgeVisibilityIndex",
        "edgeSnapshotIndexSize", "sharedIndexesSnapshot", "indexesSnapshotVisibilityIndex",
        "sharedNullIndexesSnapshot", "nullIndexSnapshotVisibilityIndex",
        "indexesSnapshotEntriesCount", "idGen", "atomicOperationsManager"}) {
      final var declared = AbstractStorage.class.getDeclaredField(field);
      setPrivateField(storage, field, mock(declared.getType()));
    }
    when(storage.atomicOperationsManager.getBTreeFileStates())
        .thenReturn(new BTreeFileStates.Registry(writeCache));
    storage.status = Storage.STATUS.OPEN;
  }

  /** Sets a constructor-initialized field on a Mockito real-method mock. */
  private static void setPrivateField(
      final AbstractStorage target, final String name, final Object value) throws Exception {
    final Field field = AbstractStorage.class.getDeclaredField(name);
    field.setAccessible(true);
    field.set(target, value);
  }
}
