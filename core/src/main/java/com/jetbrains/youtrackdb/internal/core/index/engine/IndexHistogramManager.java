/*
 *
 *
 *  *
 *  *  Licensed under the Apache License, Version 2.0 (the "License");
 *  *  you may not use this file except in compliance with the License.
 *  *  You may obtain a copy of the License at
 *  *
 *  *       http://www.apache.org/licenses/LICENSE-2.0
 *  *
 *  *  Unless required by applicable law or agreed to in writing, software
 *  *  distributed under the License is distributed on an "AS IS" BASIS,
 *  *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  *  See the License for the specific language governing permissions and
 *  *  limitations under the License.
 *  *
 *
 *
 */

package com.jetbrains.youtrackdb.internal.core.index.engine;

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.common.comparator.DefaultComparator;
import com.jetbrains.youtrackdb.internal.common.concur.lock.ThreadInterruptedException;
import com.jetbrains.youtrackdb.internal.common.hash.MurmurHash3;
import com.jetbrains.youtrackdb.internal.common.log.LogManager;
import com.jetbrains.youtrackdb.internal.common.serialization.types.BinarySerializer;
import com.jetbrains.youtrackdb.internal.common.serialization.types.IntegerSerializer;
import com.jetbrains.youtrackdb.internal.common.serialization.types.LongSerializer;
import com.jetbrains.youtrackdb.internal.common.serialization.types.ShortSerializer;
import com.jetbrains.youtrackdb.internal.common.serialization.types.UTF8Serializer;
import com.jetbrains.youtrackdb.internal.core.exception.BaseException;
import com.jetbrains.youtrackdb.internal.core.exception.StorageException;
import com.jetbrains.youtrackdb.internal.core.index.CompositeKey;
import com.jetbrains.youtrackdb.internal.core.serialization.serializer.binary.BinarySerializerFactory;
import com.jetbrains.youtrackdb.internal.core.storage.Storage;
import com.jetbrains.youtrackdb.internal.core.storage.cache.CacheEntry;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileIdentity;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileNames;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileRole;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.base.DurablePage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.base.StorageComponent;
import com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.CellBTreeSingleValue;
import com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3.BTree;
import com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3.HistogramScan;
import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Manages persistent equi-depth histogram statistics for a single index engine.
 *
 * <p>Extends {@link StorageComponent} with its own file ({@code .ixs} extension).
 * Provides lifecycle, incremental maintenance, histogram construction, background
 * rebalancing, and planner read access.
 *
 * <p>Each index engine (single-value or multi-value) owns one histogram manager.
 * The manager does NOT modify the B-tree — it is a purely additive, separate
 * component with independent file storage.
 *
 * <p><b>Threading model:</b> Write-side methods ({@code onPut}, {@code onRemove})
 * accumulate deltas in a transaction-local {@link HistogramDelta} attached to the
 * {@link AtomicOperation}. Read-side methods ({@code getStatistics},
 * {@code getHistogram}) read from the storage-level
 * {@link ConcurrentHashMap ConcurrentHashMap&lt;Integer, HistogramSnapshot&gt;}.
 * Delta application on commit uses {@code cache.compute()} for atomicity.
 */
public class IndexHistogramManager extends StorageComponent {

  private static final Logger logger =
      LoggerFactory.getLogger(IndexHistogramManager.class);

  /** File extension for the statistics page. */
  public static final String IXS_EXTENSION = ".ixs";

  /**
   * Absolute minimum bucket count — below this, a histogram is not useful.
   * Not configurable (structural invariant, not a tuning knob).
   */
  static final int MINIMUM_BUCKET_COUNT = 4;

  private static final int MURMUR_SEED = 0x9747b28c;

  /**
   * Fixed header payload size in bytes (from NEXT_FREE_POSITION to start of
   * variable data). Used for page budget calculations.
   */
  // formatVersion(4) + serializerId(1) + totalCount(8) + distinctCount(8) +
  // nullCount(8) + mutationsSinceRebalance(8) + totalCountAtLastBuild(8) +
  // histogramDataLength(4) + hllRegisterCount(4) = 53 bytes
  static final int FIXED_HEADER_SIZE = HistogramStatsPage.FIXED_HEADER_SIZE;

  // ---- Instance state ----
  @Nullable private final PageFileIdentity identity;
  private final int engineId;
  private final boolean isSingleValue;
  private final ConcurrentHashMap<Integer, HistogramSnapshot> cache;
  @SuppressWarnings("unchecked")
  private final BinarySerializer<Object> keySerializer;
  private final BinarySerializerFactory serializerFactory;
  private final byte serializerId;

  private long fileId = -1;

  /**
   * Cached persist batch size — read from GlobalConfiguration at construction
   * time to avoid per-commit config lookup overhead on the hot path.
   */
  private final int persistBatchSize;

  // Cached rebalance-related configuration values — read from
  // GlobalConfiguration at construction time to avoid repeated config
  // lookups on every getHistogram() call (planner hot path).
  private final int histogramMinSize;
  private final double rebalanceMutationFraction;
  private final long maxRebalanceMutations;
  private final long minRebalanceMutations;
  private final long rebalanceFailureCooldownNs;

  /**
   * Maximum serialized size in bytes for a single histogram boundary key.
   * Boundaries exceeding this limit are truncated at character boundaries
   * (for strings) or prefix-truncated (for byte arrays) before the page
   * budget check. This is Strategy 1 from the implementation plan (Section
   * 5.3); bucket count reduction (Strategy 2) is the fallback.
   */
  private final int maxBoundaryBytes;

  /** Counts unsaved changes. Clear replaces the counter to discard claims from earlier saves. */
  private volatile AtomicLong dirtyMutations = new AtomicLong();

  // Null is idle. Each queued task and running scan has its own identity.
  private static final Object REBALANCE_BLOCKED = new Object();

  private static final class QueuedRebalance {

    // Allocate both identities before installing the queue reservation.
    private final Object runningOwner = new Object();
  }

  private final AtomicReference<Object> rebalanceOwner = new AtomicReference<>();
  private final Object rebalanceMonitor = new Object();

  // Waiters retain this notice if a failed teardown replaces it on resume.
  private TeardownNotice teardownNotice = new TeardownNotice();

  private static final class TeardownNotice {

    @Nullable private volatile String reason;
    private int treeAttempts;
    private boolean finalNotice;
  }

  @Nullable private Runnable beforeAnalyzeWaitForTest;

  /** Permanently blocks publication and background work after this manager loses its engine slot. */
  private volatile boolean detached;

  /** Runs immediately before a publication remap. Tests use it to stage slot reuse. */
  @Nullable private volatile Runnable prePublicationTestHook;
  @Nullable private volatile BiConsumer<Boolean, RebuildScan> rebuildScanListener;
  private volatile LongSupplier rebuildScanClock = System::nanoTime;

  /**
   * Monotonic timestamp ({@link System#nanoTime()}) of last rebalance failure.
   * Prevents retry storms under persistent I/O errors (cooldown period).
   * Uses nanoTime (not currentTimeMillis) to be immune to NTP clock adjustments.
   */
  private volatile long lastRebalanceFailureNanos;

  /**
   * Provides the sorted rebuild stream with its read operation and scan position.
   * The rebuild thread creates the read operation for version tracking.
   */
  @Nullable private volatile BiFunction<AtomicOperation, HistogramScan, Stream<Object>> keyStreamSupplier;
  @Nullable private volatile HistogramScan activeHistogramScan;

  private static final class ScanTeardown extends RuntimeException {
  }

  /**
   * Storage-level semaphore limiting concurrent rebalance tasks. Set by
   * the engine from DiskStorage. May be null before wiring.
   * Volatile: written during setup, read by background rebalance thread.
   */
  @Nullable private volatile Semaphore rebalanceSemaphore;

  /**
   * Number of key fields in the index definition (1 for simple, >1 for composite).
   * Volatile: written during setup, read by onPut/onRemove and background rebalance.
   */
  private volatile int keyFieldCount = 1;

  /** When true, onPut/onRemove are no-ops (used during bulk load / fillIndex). */
  private volatile boolean bulkLoading;

  /**
   * Background executor for scheduling histogram rebalance tasks. Set
   * post-construction by the storage layer once the database is fully open.
   * Before this is set, {@link #maybeScheduleHistogramWork} is a no-op (null
   * executor returns immediately).
   * <p>
   * <b>Must NOT be the ioExecutor used by {@code AsynchronousFileChannel}
   * for I/O completions.</b> Running blocking page reads on the ioExecutor
   * thread pool deadlocks because I/O completion callbacks need the same
   * threads.
   */
  @Nullable private volatile ExecutorService backgroundExecutor;

  /**
   * Creates a new histogram manager for the given index engine.
   *
   * @param storage           parent storage
   * @param name              base file name (same as the index file, without extension)
   * @param engineId          reusable engine registry slot, not the file component id
   * @param isSingleValue     true for single-value indexes, false for multi-value
   * @param cache             storage-level shared snapshot cache
   * @param keySerializer     serializer for boundary keys (leading field for composite)
   * @param serializerFactory factory for key serialization
   * @param serializerId      numeric ID of the key serializer (for page persistence)
   */
  public IndexHistogramManager(
      @Nonnull AbstractStorage storage,
      // The component name: the engine's ie_<fileBaseId> file stem (shared by the whole engine
      // file family), never the index's logical name — index names key no files.
      @Nonnull String name,
      int engineId,
      boolean isSingleValue,
      @Nonnull ConcurrentHashMap<Integer, HistogramSnapshot> cache,
      @Nonnull BinarySerializer<?> keySerializer,
      @Nonnull BinarySerializerFactory serializerFactory,
      byte serializerId) {
    this(storage, name, engineId, isSingleValue, cache, keySerializer, serializerFactory,
        serializerId, null);
  }

  /** Uses explicit file ownership on layout 30 while keeping the registry slot for snapshots. */
  @SuppressWarnings("unchecked")
  public IndexHistogramManager(
      @Nonnull AbstractStorage storage, @Nonnull String name, int engineId,
      boolean isSingleValue, @Nonnull ConcurrentHashMap<Integer, HistogramSnapshot> cache,
      @Nonnull BinarySerializer<?> keySerializer,
      @Nonnull BinarySerializerFactory serializerFactory, byte serializerId,
      @Nullable PageFileIdentity identity) {
    super(storage, name, IXS_EXTENSION,
        identity == null ? name + IXS_EXTENSION : PageFileNames.layout28(identity), true);
    validateIdentity(storage, IXS_EXTENSION, identity, PageFileRole.HISTOGRAM);
    this.identity = identity;
    this.engineId = engineId;
    this.isSingleValue = isSingleValue;
    this.cache = cache;
    this.keySerializer = (BinarySerializer<Object>) keySerializer;
    this.serializerFactory = serializerFactory;
    this.serializerId = serializerId;
    this.persistBatchSize =
        GlobalConfiguration.QUERY_STATS_PERSIST_BATCH_SIZE.getValueAsInteger();
    this.histogramMinSize =
        GlobalConfiguration.QUERY_STATS_HISTOGRAM_MIN_SIZE.getValueAsInteger();
    this.rebalanceMutationFraction =
        GlobalConfiguration.QUERY_STATS_REBALANCE_MUTATION_FRACTION
            .getValueAsDouble();
    this.maxRebalanceMutations =
        GlobalConfiguration.QUERY_STATS_MAX_REBALANCE_MUTATIONS.getValueAsLong();
    this.minRebalanceMutations =
        GlobalConfiguration.QUERY_STATS_MIN_REBALANCE_MUTATIONS.getValueAsLong();
    this.rebalanceFailureCooldownNs =
        java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(
            GlobalConfiguration.QUERY_STATS_REBALANCE_FAILURE_COOLDOWN
                .getValueAsLong());
    this.maxBoundaryBytes =
        GlobalConfiguration.QUERY_STATS_MAX_BOUNDARY_BYTES
            .getValueAsInteger();
  }

  // ---- Configuration setters wired post-construction by the storage layer ----

  public void setKeyStreamSupplier(Function<AtomicOperation, Stream<Object>> supplier) {
    setRebuildKeyStreamSupplier((op, scan) -> supplier.apply(op));
  }

  public void setRebuildKeyStreamSupplier(
      BiFunction<AtomicOperation, HistogramScan, Stream<Object>> supplier) {
    keyStreamSupplier = supplier;
  }

  @Nullable HistogramScan activeHistogramScan() {
    return activeHistogramScan;
  }

  public void setRebalanceSemaphore(Semaphore semaphore) {
    this.rebalanceSemaphore = semaphore;
  }

  public void setKeyFieldCount(int keyFieldCount) {
    this.keyFieldCount = keyFieldCount;
  }

  public void setBulkLoading(boolean bulkLoading) {
    this.bulkLoading = bulkLoading;
  }

  void setPrePublicationTestHook(@Nullable Runnable hook) {
    prePublicationTestHook = hook;
  }

  /** Test listener for completed scans. The first argument is true for ANALYZE INDEX. */
  void setRebuildScanListener(@Nullable BiConsumer<Boolean, RebuildScan> listener) {
    rebuildScanListener = listener;
  }

  void setRebuildScanClock(LongSupplier clock) {
    rebuildScanClock = clock;
  }

  record RebuildScan(long beforeCount, long scannedCount, long scanNanos) {
  }

  boolean isDetached() {
    return detached;
  }

  /**
   * Sets the IO executor for background rebalance scheduling. Called by
   * the storage layer after the database is fully open and the executor
   * is available. Also triggers a proactive rebalance check — if mutations
   * accumulated before a crash exceeded the threshold, an immediate
   * background rebalance is scheduled now that the executor is available.
   *
   * <p>Idempotent: calling this method multiple times with the same
   * executor is safe. The proactive rebalance check re-runs, but the
   * at-most-one CAS guard in {@code scheduleRebalance} prevents
   * duplicate rebalance tasks.
   *
   * @param executor the background executor, or null to disable background
   *                 rebalance. Must NOT be the ioExecutor used by
   *                 AsynchronousFileChannel — blocking reads on that executor
   *                 deadlock because completion callbacks need the same pool.
   */
  public void setBackgroundExecutor(@Nullable ExecutorService executor) {
    this.backgroundExecutor = executor;
    if (executor != null) {
      // Proactive rebalance check after database open (Section 5.7):
      // if mutations accumulated before a crash exceeded the threshold,
      // schedule an immediate rebalance now that the executor is available.
      maybeScheduleHistogramWork(executor);
    }
  }

  // ---- Lifecycle ----

  /** Permanently blocks this manager from publishing into its former engine slot. */
  public void detach() {
    synchronized (rebalanceMonitor) {
      if (detached) {
        return;
      }
      announceTeardown("the index was detached");
      detached = true;
      cache.remove(engineId);
    }
  }

  /**
   * Checks if the .ixs file exists. Used by the storage layer to decide
   * between the normal open path and the migration path.
   */
  public boolean statsFileExists(AtomicOperation op) {
    return isFileExists(op, getFullName(), identity);
  }

  /**
   * Registers the page-free .ixs file and publishes the statistics of a new index.
   */
  public void createStatsFile(AtomicOperation op) throws IOException {
    registerStatsFile(op, false);
    cache.put(engineId, createEmptySnapshot());
  }

  /**
   * Registers a missing .ixs file and stores its entry counts. A fresh disk file
   * stays empty for new-index counts. Does not build a histogram.
   *
   * <p>After calling this method, the snapshot in the CHM cache contains
   * the provided counters with no histogram. The first planner access
   * will trigger {@link #maybeScheduleHistogramWork} which will schedule
   * a background histogram build if the non-null count exceeds
   * {@code HISTOGRAM_MIN_SIZE}.
   *
   * @param op            current atomic operation
   * @param totalCount    total number of entries (including nulls)
   * @param distinctCount estimated distinct count (may overestimate for
   *                      multi-value indexes — corrected on first rebalance)
   * @param nullCount     number of null entries
   */
  public void createStatsFileWithCounters(AtomicOperation op,
      long totalCount, long distinctCount, long nullCount) throws IOException {
    registerStatsFile(op, true);

    // Install snapshot with initial counters (no histogram)
    var stats = new IndexStatistics(totalCount, distinctCount, nullCount);
    var snapshot = new HistogramSnapshot(
        stats, null, 0, 0, 0, false, null, false);
    cache.put(engineId, snapshot);

    // Save the counters if they require a new page or the file already has one.
    writeSnapshotToPage(op, snapshot);
  }

  /**
   * Opens the .ixs file and publishes its statistics. A file without pages uses new-index
   * statistics.
   */
  public void openStatsFile(AtomicOperation op, boolean removeUnusablePage) throws IOException {
    fileId = openFile(op, getFullName(), identity);
    var snapshot = physicalSize(op, fileId, PhysicalReadIntent.DEFENSIVE_PRESENCE) == 0
        ? createEmptySnapshot() : readSnapshotFromPage(op, removeUnusablePage);
    cache.put(engineId, snapshot);

    // Proactively check if rebalance is needed after loading
    // (handles the case where mutations accumulated before a crash)
    dirtyMutations.set(0L);
  }

  /**
   * Flushes dirty state and releases resources. Called by the engine
   * during index-level close (e.g., drop index, rebuild index).
   *
   * <p><b>Not called during normal storage-level close.</b> The storage
   * close path in {@code AbstractStorage} skips B-tree engine close calls
   * (the write cache closes all files). It blocks rebalances, flushes dirty
   * histogram data before the checkpoint, and calls
   * {@link #closeStatsFileAfterStorageCheckpoint()} only after success.
   *
   * <p>Waits for any in-progress background rebalance to finish before
   * cleanup. New analysis fails once close begins.
   */
  public void closeStatsFile() {
    waitForAndBlockRebalance("the index is closing or being rebuilt");
    closeBlockedStatsFile();
  }

  /** Blocks rebalances without discarding statistics before a fallible checkpoint. */
  public void blockRebalancesForStorageShutdown() {
    waitForAndBlockRebalance("the storage is shutting down");
  }

  /** Restores normal histogram use when the shutdown checkpoint fails. */
  public void resumeRebalancesAfterFailedStorageShutdown() {
    synchronized (rebalanceMonitor) {
      teardownNotice = new TeardownNotice();
      rebalanceOwner.set(null);
    }
  }

  /** Closes a statistics file whose rebalance guard was acquired before the checkpoint. */
  public void closeStatsFileAfterStorageCheckpoint() {
    closeBlockedStatsFile();
  }

  private void closeBlockedStatsFile() {
    try {
      if (fileId != -1) {
        flushIfDirtyOrFail();
      }
    } catch (IOException e) {
      logger.error("Failed to flush histogram stats on close for {}",
          getName(), e);
    }
    fileId = -1;
    detach();
  }

  /** Announces index delete or rebuild. The returned action withdraws a failed tree attempt. */
  public Runnable announceIndexDelete() {
    return announceIndexTeardown("the index is being dropped or rebuilt");
  }

  /** Announces index close. The returned action withdraws a failed tree attempt. */
  public Runnable announceIndexClose() {
    return announceIndexTeardown("the index is closing");
  }

  private Runnable announceIndexTeardown(String reason) {
    synchronized (rebalanceMonitor) {
      var notice = teardownNotice;
      var nextNotice = new TeardownNotice();
      Runnable withdraw = () -> {
        synchronized (rebalanceMonitor) {
          // New commands can run again. Current waiters keep the failed attempt's reason.
          if (--notice.treeAttempts == 0 && !notice.finalNotice && teardownNotice == notice) {
            teardownNotice = nextNotice;
          }
        }
      };
      notice.treeAttempts++;
      signalTeardown(reason);
      return withdraw;
    }
  }

  /**
   * Deletes the .ixs file. Called by the engine during index deletion.
   *
   * <p>Waits for any in-progress background rebalance to finish before
   * deletion, then permanently blocks future rebalances.
   */
  public void deleteStatsFile(AtomicOperation op) throws IOException {
    waitForAndBlockRebalance("the index is being dropped or rebuilt");
    if (identity != null) {
      storage.getAtomicOperationsManager().acquireExclusiveLockTillOperationComplete(op, this);
    }
    if (fileId != -1) {
      deleteFile(op, fileId, identity);
    }
    fileId = -1;
    detach();
  }

  /**
   * Waits until the rebalance CAS guard can be acquired, then leaves it
   * set to permanently prevent future background rebalances. Used by
   * {@link #closeStatsFile()} and {@link #deleteStatsFile} to ensure no
   * background task touches the file or cache after cleanup.
   *
   * <p>Parks the thread in 1 ms intervals to avoid burning CPU while
   * waiting for a potentially long-running rebalance scan. Logs a warning
   * if the wait exceeds 30 seconds.
   */
  private void waitForAndBlockRebalance(String reason) {
    synchronized (rebalanceMonitor) {
      announceTeardown(reason);
    }
    long waitStartNanos = System.nanoTime();
    boolean warned = false;
    while (!rebalanceOwner.compareAndSet(null, REBALANCE_BLOCKED)) {
      if (Thread.interrupted()) {
        Thread.currentThread().interrupt();
        logger.warn("Interrupted while waiting for rebalance to"
            + " complete during close/delete of {}", getName());
        // Close or delete must proceed even if the scan still owns the slot.
        rebalanceOwner.set(REBALANCE_BLOCKED);
        return;
      }
      LockSupport.parkNanos(1_000_000L); // 1 ms
      if (!warned
          && System.nanoTime() - waitStartNanos > 30_000_000_000L) {
        logger.warn("Waiting >30s for background rebalance to finish"
            + " during close/delete of {}", getName());
        warned = true;
      }
    }
  }

  private void announceTeardown(String reason) {
    teardownNotice.finalNotice = true;
    signalTeardown(reason);
  }

  private void signalTeardown(String reason) {
    if (teardownNotice.reason == null) {
      teardownNotice.reason = reason;
    }
    rebalanceMonitor.notifyAll();
  }

  private void releaseRebalance(Object owner) {
    synchronized (rebalanceMonitor) {
      if (rebalanceOwner.compareAndSet(owner, null)) {
        rebalanceMonitor.notifyAll();
      }
    }
  }

  // ---- Incremental updates ----

  /**
   * Returns the rebuild that has reached this changed entry's position, if any.
   * The caller still holds the exclusive lock of the tree from the index write.
   * The physical key already contains the RID for multi-value entries.
   */
  public @Nullable HistogramScan classifyChange(@Nullable Object key,
      @Nullable CompositeKey physicalKey, @Nullable CellBTreeSingleValue<CompositeKey> tree) {
    var scan = activeHistogramScan;
    if (scan == null || physicalKey == null || bulkLoading || extractLeadingField(key) == null) {
      return null;
    }
    var position = scan.position();
    if (position.finished()) {
      return scan;
    }
    if (!position.positioned()) {
      return null;
    }
    // Only the versioned B-tree supplies physical identities and scan positions.
    var writeKey = ((BTree<CompositeKey>) tree).preprocessHistogramKey(physicalKey);
    return position.includes(writeKey) ? scan : null;
  }

  /**
   * Accumulates a put delta in the transaction-local {@link HistogramDelta}.
   *
   * @param op           current atomic operation
   * @param key          the original key (before CompositeKey wrapping); may be null
   * @param isSingleVal  true for single-value indexes
   * @param addedEntry   true if a new or restored entry became live
   */
  public void onPut(AtomicOperation op, @Nullable Object key,
      boolean isSingleVal, boolean addedEntry) {
    onPut(op, key, isSingleVal, addedEntry, null, null);
  }

  /** Classifies a live addition under the caller's tree lock and accumulates its stats delta. */
  public void onPut(AtomicOperation op, @Nullable Object key, boolean isSingleVal,
      boolean addedEntry, @Nullable CompositeKey physicalKey,
      @Nullable CellBTreeSingleValue<CompositeKey> tree) {
    if (!addedEntry || bulkLoading) {
      return;
    }
    classifyChange(key, physicalKey, tree);

    var delta = op.getOrCreateHistogramDeltas().getOrCreate(engineId);
    delta.mutationCount++;
    delta.totalCountDelta++;
    // The histogram contains only entries with a non-null leading field.
    Object effectiveKey = extractLeadingField(key);
    if (effectiveKey == null) {
      delta.nullCountDelta++;
      return;
    }

    var snapshot = cache.get(engineId);

    if (snapshot != null && snapshot.histogram() != null) {
      delta.initFrequencyDeltas(
          snapshot.histogram().bucketCount(), snapshot.version());
      // If a rebalance changed the bucket layout after the delta was first
      // initialized, the snapshot version will differ from the delta's recorded
      // version.  The frequencyDeltas array was sized for the OLD layout, so
      // indexing it with a bucket from the NEW histogram could cause an
      // ArrayIndexOutOfBoundsException.  Skip the frequency update — the stale
      // deltas will be discarded at commit time by the version check in
      // computeNewSnapshot (Section 5.7).
      if (delta.snapshotVersion == snapshot.version()) {
        int bucket = snapshot.histogram().findBucket(effectiveKey);
        delta.frequencyDeltas[bucket]++;
      }
    }

    // Multi-value: update per-transaction HLL sketch for NDV tracking
    if (!isSingleVal && snapshot != null && snapshot.hllSketch() != null) {
      long hash = hashKey(effectiveKey);
      delta.getOrCreateHll().add(hash);
    }
  }

  /**
   * Accumulates a remove delta in the transaction-local {@link HistogramDelta}.
   *
   * @param op          current atomic operation
   * @param key         the original key; may be null
   * @param isSingleVal true for single-value indexes
   */
  public void onRemove(AtomicOperation op, @Nullable Object key,
      boolean isSingleVal) {
    onRemove(op, key, isSingleVal, null, null);
  }

  /** Classifies a live removal under the caller's tree lock and accumulates its stats delta. */
  public void onRemove(AtomicOperation op, @Nullable Object key, boolean isSingleVal,
      @Nullable CompositeKey physicalKey, @Nullable CellBTreeSingleValue<CompositeKey> tree) {
    if (bulkLoading) {
      return;
    }
    classifyChange(key, physicalKey, tree);

    var delta = op.getOrCreateHistogramDeltas().getOrCreate(engineId);
    delta.mutationCount++;
    delta.totalCountDelta--;

    Object effectiveKey = extractLeadingField(key);
    if (effectiveKey == null) {
      delta.nullCountDelta--;
      return;
    }

    var snapshot = cache.get(engineId);

    if (snapshot != null && snapshot.histogram() != null) {
      delta.initFrequencyDeltas(
          snapshot.histogram().bucketCount(), snapshot.version());
      // Skip frequency update on version mismatch — same reasoning as onPut.
      if (delta.snapshotVersion == snapshot.version()) {
        int bucket = snapshot.histogram().findBucket(effectiveKey);
        delta.frequencyDeltas[bucket]--;
      }
    }
    // HLL is insert-only — not updated on remove (Section 6.2)
  }

  // ---- Commit: apply deltas to CHM cache ----

  /**
   * Applies accumulated deltas from a committed transaction to the CHM cache.
   * Called by the storage after commitIndexes() succeeds.
   *
   * @param delta the accumulated delta for this engine
   */
  public void applyDelta(HistogramDelta delta) {
    var published = publish(delta);
    if (published == null || detached) {
      return;
    }
    // ConcurrentHashMap.compute returns only after the new value is visible. Publishing first and
    // adding second ensures a flusher that claims this count can also read its snapshot. This method
    // invokes the remap once and adds once, while every declined result returns before this point.
    long newDirty = dirtyMutations.addAndGet(delta.mutationCount);
    if (newDirty >= persistBatchSize) {
      try {
        flushIfDirtyOrFail();
      } catch (IOException e) {
        logger.error("Failed to flush histogram stats for {}", getName(), e);
      }
    }
  }

  /**
   * Publishes through one atomic remap so detach and slot replacement cannot interleave.
   *
   * @return the value retained in the cache after the remap
   */
  @Nullable private HistogramSnapshot publish(UnaryOperator<HistogramSnapshot> merge) {
    final var hook = prePublicationTestHook;
    if (hook != null) {
      hook.run();
    }

    final var result = cache.compute(engineId, (slot, current) -> {
      if (detached) {
        return current;
      }
      final var next = merge.apply(current);
      return next != null ? next : current;
    });
    if (result == null || detached) {
      logger.debug("Declined histogram publication for detached or absent engine {}", engineId);
    }
    return result;
  }

  /**
   * Publishes a commit delta without the helper lambda and result-array allocations of the general
   * merge path. The remaining lambda must capture the delta because {@code ConcurrentHashMap.compute}
   * supplies only the key and current value. The caller records dirty work after this remap returns.
   */
  @Nullable private HistogramSnapshot publish(HistogramDelta delta) {
    final var hook = prePublicationTestHook;
    if (hook != null) {
      hook.run();
    }

    final var result = cache.compute(engineId, (slot, current) -> {
      if (detached || current == null) {
        return current;
      }
      return computeNewSnapshot(current, delta);
    });
    if (result == null || detached) {
      logger.debug("Declined histogram publication for detached or absent engine {}", engineId);
    }
    return result;
  }

  /**
   * Computes a new immutable snapshot by applying the given delta to the
   * current snapshot. Pure function (no side effects).
   */
  static HistogramSnapshot computeNewSnapshot(
      HistogramSnapshot current, HistogramDelta delta) {
    // Apply scalar counters, clamping to >= 0
    long newTotal = Math.max(0,
        current.stats().totalCount() + delta.totalCountDelta);
    long newNull = Math.max(0,
        current.stats().nullCount() + delta.nullCountDelta);

    // Compute distinct count
    long newDistinct;
    HyperLogLogSketch newHll = current.hllSketch();
    if (newHll != null && delta.hllSketch != null) {
      // Multi-value: clone and merge HLL, update distinctCount from estimate
      newHll = newHll.copy();
      newHll.merge(delta.hllSketch);
      newDistinct = newHll.estimate();
    } else if (newHll != null) {
      // Multi-value but no HLL updates in this delta
      newDistinct = current.stats().distinctCount();
    } else {
      // Single-value: distinctCount == non-null count (each key is unique,
      // and null is tracked separately via nullCount — not a "distinct key")
      newDistinct = Math.max(0, newTotal - newNull);
    }

    var newStats = new IndexStatistics(newTotal, newDistinct, newNull);

    // Apply frequency deltas if version matches
    EquiDepthHistogram newHistogram = current.histogram();
    boolean hasDrifted = current.hasDriftedBuckets();

    if (newHistogram != null && delta.frequencyDeltas != null
        && current.version() == delta.snapshotVersion) {
      // Version matches — apply per-bucket deltas
      long[] newFreqs = new long[newHistogram.bucketCount()];
      for (int i = 0; i < newHistogram.bucketCount(); i++) {
        long freq = newHistogram.frequencies()[i] + delta.frequencyDeltas[i];
        if (freq < 0) {
          hasDrifted = true;
          freq = 0;
        }
        newFreqs[i] = freq;
      }

      // Use the accurate scalar counter (newTotal - newNull) for nonNullCount
      // instead of the sum of clamped frequencies. Clamping negative frequencies
      // to zero (when deletes target entries inserted before the histogram was
      // built) causes nonNullSum to undercount. The scalar counters track every
      // commit exactly, so they are the authoritative source.
      long accurateNonNull = Math.max(0, newTotal - newNull);
      assert accurateNonNull <= newTotal
          : "nonNullCount (" + accurateNonNull
              + ") exceeds totalCount (" + newTotal + ")";
      newHistogram = new EquiDepthHistogram(
          newHistogram.bucketCount(),
          newHistogram.boundaries(),
          newFreqs,
          newHistogram.distinctCounts(),
          accurateNonNull,
          newHistogram.mcvValue(),
          newHistogram.mcvFrequency());
    } else if (newHistogram != null) {
      // Version mismatch or no frequency deltas — bucket frequencies stay as-is
      // (the rebalanced histogram's frequencies are already accurate at rebalance
      // time). However, nonNullCount must still track the authoritative scalar
      // counters. Without this update, nonNullCount freezes at the rebalance-time
      // value while totalCount/nullCount continue to advance through subsequent
      // commits, causing drift between histogram.nonNullCount() and the true
      // (totalCount - nullCount).
      long accurateNonNull = Math.max(0, newTotal - newNull);
      if (newHistogram.nonNullCount() != accurateNonNull) {
        newHistogram = new EquiDepthHistogram(
            newHistogram.bucketCount(),
            newHistogram.boundaries(),
            newHistogram.frequencies(),
            newHistogram.distinctCounts(),
            accurateNonNull,
            newHistogram.mcvValue(),
            newHistogram.mcvFrequency());
      }
    }

    long newMutations =
        current.mutationsSinceRebalance() + delta.mutationCount;

    return new HistogramSnapshot(
        newStats,
        newHistogram,
        newMutations,
        current.totalCountAtLastBuild(),
        current.version(),
        hasDrifted,
        newHll,
        current.hllOnPage1());
  }

  // ---- Planner reads ----

  /** Returns the current index statistics from the CHM cache, or null on a cache miss. */
  @Nullable public IndexStatistics getStatistics() {
    var snapshot = cache.get(engineId);
    if (snapshot != null) {
      return snapshot.stats();
    }
    return null;
  }

  /**
   * Returns the current histogram from the CHM cache, or null if no
   * histogram has been built yet. Evaluates the rebalance trigger on each
   * call — if mutation thresholds are exceeded, schedules a background
   * rebalance on the background executor (non-blocking).
   */
  @Nullable public EquiDepthHistogram getHistogram() {
    // Read snapshot before scheduling — any rebalance triggered by this call
    // must not affect the returned value (callers see a point-in-time view).
    var snapshot = cache.get(engineId);
    maybeScheduleHistogramWork(backgroundExecutor);
    return snapshot != null ? snapshot.histogram() : null;
  }

  /**
   * Returns the full snapshot from the CHM cache.
   */
  @Nullable public HistogramSnapshot getSnapshot() {
    return cache.get(engineId);
  }

  // ---- Histogram construction ----

  /**
   * Builds a histogram from a sorted stream of non-null keys.
   *
   * <p>Implements the equi-depth construction algorithm with:
   * <ul>
   *   <li>MCV tracking (one extra comparison per key transition)</li>
   *   <li>Bucket target based on the square root of the scanned entry count.
   *       The configured maximum and the serialization limit cap the target.</li>
   *   <li>Boundary truncation for variable-length keys (Strategy 1)</li>
   *   <li>Dynamic bucket count reduction if boundaries still exceed page
   *       space after truncation (Strategy 2)</li>
   *   <li>HLL sketch population for multi-value indexes</li>
   * </ul>
   *
   * @param op           atomic operation for page I/O
   * @param sortedKeys   non-null keys only (sorted by DefaultComparator).
   *                     The caller is responsible for closing this stream.
   * @param totalCount   total entries including nulls (may be approximate).
   *                     The build uses this count for the early-exit check and the
   *                     statistics snapshot.
   * @param nullCount    number of null entries (may be approximate)
   * @param keyFieldCnt  number of key fields (1 for simple, >1 for composite)
   * @return for the normal path: exact count of non-null keys consumed from the
   *     stream (callers can use this to recalibrate approximate counters). For the
   *     early-exit path (nonNullCount < histogramMinSize): the approximate
   *     {@code totalCount - nullCount} input — no stream elements are consumed.
   */
  public long buildHistogram(AtomicOperation op, Stream<Object> sortedKeys,
      long totalCount, long nullCount, int keyFieldCnt) throws IOException {
    var prepared = prepareHistogram(sortedKeys, totalCount, nullCount, keyFieldCnt);
    publishHistogramAfterFill(op, prepared);
    return prepared.nonNullCount();
  }

  /** Carries the image and recalibration count from the scan to the fill write. */
  public record PreparedHistogram(HistogramSnapshot snapshot, long nonNullCount) {
  }

  /** Scans and fits the histogram without publishing or taking a kept lock. */
  public PreparedHistogram prepareHistogram(Stream<Object> sortedKeys,
      long totalCount, long nullCount, int keyFieldCnt) {
    long nonNullCount = totalCount - nullCount;
    if (nonNullCount < histogramMinSize) {
      // Too few non-null keys for histogram; install counters-only snapshot.
      // distinctCount = nonNullCount for both single-value (each key unique)
      // and multi-value (overestimates — corrected on first rebalance when
      // exact NDV is computed from the key scan).
      var stats = new IndexStatistics(totalCount, nonNullCount, nullCount);
      var snapshot = new HistogramSnapshot(
          stats, null, 0, totalCount, 0, false, null, false);
      return new PreparedHistogram(snapshot, nonNullCount);
    }

    // Compute effective keys (leading field for composite indexes)
    Stream<Object> effectiveKeys;
    if (keyFieldCnt > 1) {
      effectiveKeys =
          sortedKeys.map(k -> ((CompositeKey) k).getKeys().getFirst());
    } else {
      effectiveKeys = sortedKeys;
    }

    int configuredBuckets = GlobalConfiguration.QUERY_STATS_HISTOGRAM_BUCKETS.getValueAsInteger();

    // For multi-value indexes, create the HLL sketch before the scan so
    // scanAndBuild can populate it during the single pass over all keys.
    // This ensures the HLL reflects the full index NDV after construction,
    // so incremental delta merges don't reset distinctCount to near-zero.
    HyperLogLogSketch hll = null;
    KeyHasher hasher = null;
    if (!isSingleValue) {
      hll = new HyperLogLogSketch();
      hasher = this::hashKey;
    }

    // Build histogram via single-pass scan (also populates HLL if non-null)
    var scan = scanKeys(effectiveKeys, new RankGrid(candidateCapacity(configuredBuckets)),
        hll, hasher);
    // Leading nulls belong to the main tree but count as null for the planner.
    // Keep the captured total if commits changed the tree during the scan.
    long leadingNulls = scan.treeEntryCount() - scan.entryCount();
    long statsNullCount = nullCount + Math.min(leadingNulls, nonNullCount);
    var result = scan.build(targetBucketCount(configuredBuckets, scan.entryCount(), 0));
    if (result == null) {
      // No keys qualify for buckets. Keep uniform statistics and the scanned tree count.
      var stats = new IndexStatistics(totalCount, 0, statsNullCount);
      var snapshot = new HistogramSnapshot(
          stats, null, 0, totalCount, 0, false, null, false);
      return new PreparedHistogram(snapshot, scan.treeEntryCount());
    }

    long scannedNonNull = scan.entryCount();

    // Apply boundary truncation and page budget check
    var fitResult = fitToPage(result, scannedNonNull);

    boolean hllOnPage1 = false;
    if (!isSingleValue) {
      hllOnPage1 = fitResult != null && fitResult.hllOnPage1;
    }

    EquiDepthHistogram histogram =
        fitResult != null ? fitResult.histogram : null;
    long exactDistinctCount = result.totalDistinct;
    var stats = new IndexStatistics(totalCount, exactDistinctCount, statsNullCount);
    var snapshot = new HistogramSnapshot(
        stats, histogram, 0, totalCount, 0, false, hll, hllOnPage1);
    return new PreparedHistogram(snapshot, scan.treeEntryCount());
  }

  /**
   * Publishes a prepared fill result after the caller has locked the index trees.
   *
   * @return whether the prepared image was published
   */
  public boolean publishHistogramAfterFill(AtomicOperation op, PreparedHistogram prepared)
      throws IOException {
    // Keep the direct write boundary so pending log records stay with the caller.
    storage.getAtomicOperationsManager().acquireExclusiveLockTillOperationComplete(op, this);
    if (!canPublishBuild()) {
      return false;
    }
    var snapshot = prepared.snapshot();
    if (publish(current -> snapshot) != snapshot) {
      return false;
    }
    writeSnapshotUnderLock(op, snapshot);
    return true;
  }

  /** Validates a completed build while holding the manager lock. */
  private boolean canPublishBuild() {
    return !detached;
  }

  // ---- Rebalance ----

  /**
   * Checks if a histogram build or rebalance is needed and schedules it
   * if so. Called from planner reads (getHistogram). Does NOT block the
   * planner — returns immediately with the current (possibly stale) data.
   *
   * @param executor the background executor for rebalance tasks, or null if
   *                 background rebalance is not available
   */
  public void maybeScheduleHistogramWork(
      @Nullable ExecutorService executor) {
    if (detached || executor == null) {
      return;
    }
    var snapshot = cache.get(engineId);
    if (snapshot == null) {
      return;
    }

    long nonNullCount =
        snapshot.stats().totalCount() - snapshot.stats().nullCount();
    if (nonNullCount < histogramMinSize) {
      return;
    }

    // Initial build: no histogram yet and no previous build attempt
    if (snapshot.histogram() == null
        && snapshot.totalCountAtLastBuild() == 0) {
      scheduleRebalance(executor);
      return;
    }

    // Rebalance threshold check
    long rebalanceThreshold = computeRebalanceThreshold(snapshot);
    if (snapshot.mutationsSinceRebalance() > rebalanceThreshold) {
      scheduleRebalance(executor);
    }
  }

  /**
   * Runs its own synchronous scan after any running rebalance. Replaces queued work.
   * Bypasses the storage-level semaphore and minimum size threshold.
   *
   * @return this scan's publication, or the current snapshot if no histogram can be built
   * @throws StorageException if the index or storage is closing or closed
   * @throws ThreadInterruptedException if interrupted while waiting for a running scan
   */
  @Nullable public HistogramSnapshot analyzeIndex() {
    var owner = new Object();
    final TeardownNotice notice;
    synchronized (rebalanceMonitor) {
      notice = teardownNotice;
      checkAnalyzeTeardown(notice);
      if (keyStreamSupplier == null) {
        return null;
      }
      claimAnalyze(owner, notice);
    }
    try {
      var published = doRebalance(owner, notice, true);
      if (published != null) {
        return published;
      }
      synchronized (rebalanceMonitor) {
        checkAnalyzeTeardown(notice);
        return cache.get(engineId);
      }
    } finally {
      releaseRebalance(owner);
    }
  }

  // ---- Reset ----

  /**
   * Resets the statistics and unsaved changes after index clear or truncate.
   * Stores an empty image only if the .ixs file already has a page.
   */
  public void resetOnClear(AtomicOperation op) throws IOException {
    lockExclusive();
    try {
      var emptySnapshot = createEmptySnapshot();
      if (publish(current -> emptySnapshot) != emptySnapshot) {
        return;
      }
      dirtyMutations = new AtomicLong();

      if (fileId != -1 && physicalSize(op, fileId, PhysicalReadIntent.DEFENSIVE_PRESENCE) > 0) {
        var cacheEntry = loadPageForWrite(op, fileId, 0, true);
        try {
          var page = new HistogramStatsPage(cacheEntry);
          page.writeEmpty(serializerId);
        } finally {
          releasePageFromWrite(op, cacheEntry);
        }
      }
    } finally {
      unlockExclusive();
    }
  }

  // ---- Checkpoint flush ----

  /**
   * Persists the current CHM snapshot to the .ixs page if there are
   * uncommitted mutations, using a caller-provided {@link AtomicOperation}.
   * Available for callers that already have an operation context; the
   * checkpoint/shutdown path uses the no-arg {@link #flushIfDirty()} instead.
   *
   * <p>The caller must already hold every tree lock of this index that its operation needs.
   * The save keeps the statistics manager lock until the operation ends.
   */
  public void flushIfDirty(AtomicOperation op) throws IOException {
    if (detached || fileId == -1 || dirtyMutations.get() == 0) {
      return;
    }
    storage.getAtomicOperationsManager().acquireExclusiveLockTillOperationComplete(op, this);
    if (fileId == -1) {
      return;
    }
    var claim = new SaveClaim();
    try {
      saveUnderLock(op, claim);
    } catch (IOException e) {
      claim.restore();
      throw e;
    }
  }

  /**
   * Persists the current CHM snapshot to the .ixs page if there are
   * uncommitted (dirty) mutations. Creates its own AtomicOperation (via
   * {@code executeInsideAtomicOperation}). Called by
   * {@code AbstractStorage.flushDirtyHistograms()} during fuzzy checkpoint,
   * synch, close, and recovery.
   *
   * <p>This method logs checked failures. The strict variant
   * {@link #flushIfDirtyOrFail()} propagates them.
   */
  public void flushIfDirty() {
    try {
      flushIfDirtyOrFail();
    } catch (IOException e) {
      // The strict variant already restored the dirty count, so the next flush retries.
      logger.error("Failed to flush histogram stats for {}"
          + " during checkpoint", getName(), e);
    }
  }

  /**
   * Persists the current snapshot of this index histogram, and reports every failure.
   *
   * <p>An index histogram is index statistics data that the index engine keeps in a separate
   * file. The write-ahead log never carries that data, so a swallowed write failure loses that
   * data forever. The durability barrier of storage birth therefore calls this strict variant.
   *
   * <p>On failure, this method restores the claim to the counter the save used.
   * A clear can replace that counter and discard its unsaved changes.
   *
   * @throws IOException when the write of the index statistics page fails
   */
  public void flushIfDirtyOrFail() throws IOException {
    if (!detached && dirtyMutations.get() > 0) {
      flushSnapshotToPage();
    }
  }

  // ---- Internal: histogram construction ----

  /**
   * Result of {@link #fitToPage}: the fitted histogram and whether the
   * HLL registers were spilled to page 1.
   */
  record FitResult(EquiDepthHistogram histogram, boolean hllOnPage1) {
  }

  /**
   * Result of a single-pass histogram construction scan.
   */
  static final class BuildResult {
    final Comparable<?>[] boundaries;
    final long[] frequencies;
    final long[] distinctCounts;
    final int actualBucketCount;
    final long totalDistinct; // global NDV from scan
    final Comparable<?> mcvValue;
    final long mcvFrequency;

    BuildResult(Comparable<?>[] boundaries, long[] frequencies,
        long[] distinctCounts, int actualBucketCount, long totalDistinct,
        Comparable<?> mcvValue, long mcvFrequency) {
      this.boundaries = boundaries;
      this.frequencies = frequencies;
      this.distinctCounts = distinctCounts;
      this.actualBucketCount = actualBucketCount;
      this.totalDistinct = totalDistinct;
      this.mcvValue = mcvValue;
      this.mcvFrequency = mcvFrequency;
    }
  }

  // The bucket setting is a target. The grid may supply fewer cuts after a long equal-key
  // run or when the target exceeds the number of retained candidates.
  static int targetBucketCount(int configuredBuckets, long entryCount, long prevDistinct) {
    int target = Math.min(configuredBuckets, (int) Math.sqrt(entryCount));
    target = Math.min(target, EquiDepthHistogram.MAX_DESERIALIZE_BUCKET_COUNT);
    if (prevDistinct > 0 && prevDistinct < target) {
      target = (int) prevDistinct;
    }
    return Math.max(target, MINIMUM_BUCKET_COUNT);
  }

  static int candidateCapacity(int configuredBuckets) {
    return (int) Math.min(32L * Math.max(MINIMUM_BUCKET_COUNT, configuredBuckets), 16_384);
  }

  /** Builds with an explicit target for tests of the cut rule. */
  @Nullable static BuildResult scanAndBuild(Stream<Object> keys, int targetBuckets) {
    return scanAndBuild(keys, targetBuckets, null, null);
  }

  @Nullable static BuildResult scanAndBuild(Stream<Object> keys, int targetBuckets,
      @Nullable HyperLogLogSketch hll, @Nullable KeyHasher hasher) {
    return scanKeys(keys, new RankGrid(candidateCapacity(targetBuckets)), hll, hasher)
        .build(targetBuckets);
  }

  @FunctionalInterface
  interface KeyHasher {
    long hash(Object key);
  }

  /**
   * Retains the first key change at or after each rank-grid mark. One change may cover several
   * marks. Rank zero holds the minimum key. The grid only coarsens when another candidate would
   * overflow the capacity.
   */
  static final class RankGrid {
    private final int capacity;
    private Comparable<?>[] keys = new Comparable<?>[0];
    private long[] ranks = new long[0];
    private long[] previousRanks = new long[0];
    private long[] distinctCounts = new long[0];
    private int size;
    private long step = 1;

    RankGrid(int capacity) {
      this.capacity = capacity;
    }

    int allocatedSize() {
      return keys.length;
    }

    long step() {
      return step;
    }

    void offer(Comparable<?> key, long rank, long previousRank, long distinctCount) {
      while (rank == 0 || crossesMark(rank, previousRank)) {
        if (size == capacity) {
          coarsen();
          continue;
        }
        if (size == keys.length) {
          int length = Math.min(capacity, Math.max(1, size * 2));
          keys = Arrays.copyOf(keys, length);
          ranks = Arrays.copyOf(ranks, length);
          previousRanks = Arrays.copyOf(previousRanks, length);
          distinctCounts = Arrays.copyOf(distinctCounts, length);
        }
        keys[size] = key;
        ranks[size] = rank;
        previousRanks[size] = previousRank;
        distinctCounts[size] = distinctCount;
        size++;
        return;
      }
    }

    private boolean crossesMark(long rank, long previousRank) {
      // The power-of-two step lets us compare grid cells without dividing.
      return (rank & -step) != (previousRank & -step);
    }

    private void coarsen() {
      step *= 2;
      int kept = 1;
      // A coarser mark is also a finer mark. Retain a change exactly when the preceding
      // run crosses a coarser mark, even if the change itself is not on that mark.
      for (int i = 1; i < size; i++) {
        if (crossesMark(ranks[i], previousRanks[i])) {
          keys[kept] = keys[i];
          ranks[kept] = ranks[i];
          previousRanks[kept] = previousRanks[i];
          distinctCounts[kept++] = distinctCounts[i];
        }
      }
      Arrays.fill(keys, kept, size, null);
      size = kept;
    }
  }

  static KeyScan scanKeys(Stream<Object> effectiveKeys, RankGrid grid,
      @Nullable HyperLogLogSketch hll, @Nullable KeyHasher hasher) {
    var comparator = DefaultComparator.INSTANCE;
    long totalSeen = 0;
    long treeEntryCount = 0;
    long distinctCount = 0;
    Comparable<?> prevKey = null;
    long currentRunLength = 0;
    Comparable<?> mcv = null;
    long mcvFrequency = 0;
    var iterator = effectiveKeys.iterator();

    while (iterator.hasNext()) {
      var rawKey = iterator.next();
      // A null leading field excludes the entry from buckets, not from its tree count.
      treeEntryCount++;
      if (rawKey == null) {
        continue;
      }
      var key = (Comparable<?>) rawKey;
      if (hll != null) {
        hll.add(hasher.hash(rawKey));
      }

      if (totalSeen == 0 || comparator.compare(key, prevKey) != 0) {
        if (currentRunLength > mcvFrequency) {
          mcv = prevKey;
          mcvFrequency = currentRunLength;
        }
        grid.offer(key, totalSeen, totalSeen - currentRunLength, distinctCount);
        currentRunLength = 0;
        distinctCount++;
        prevKey = key;
      }
      totalSeen++;
      currentRunLength++;
    }

    if (currentRunLength > mcvFrequency) {
      mcv = prevKey;
      mcvFrequency = currentRunLength;
    }
    return new KeyScan(grid, treeEntryCount, totalSeen, distinctCount, prevKey, mcv, mcvFrequency);
  }

  record KeyScan(RankGrid grid, long treeEntryCount, long entryCount, long distinctCount,
      Comparable<?> maxKey,
      Comparable<?> mcv, long mcvFrequency) {

    /**
     * Builds equi-depth buckets from the scanned entry count and the retained key changes.
     * With step one every key change is eligible. Coarser grids can provide fewer cuts after
     * long runs of equal keys or when the target exceeds the available candidates.
     * The 16,384-key limit counts candidate boundaries. The scan can retain two more keys:
     * the most common key and the last key.
     *
     * <p>Before page fitting, the grid can shift a bucket's entry count from the ideal
     * by at most about 6 percent plus one run of equal keys up to 512 target buckets.
     * Above 512 target buckets the candidate limit stays at 16,384, so the grid's share
     * of this bound grows in proportion to the target. It is about 12 percent at 1,024
     * buckets and about 25 percent at 2,048 buckets.
     */
    @Nullable BuildResult build(int targetBuckets) {
      if (entryCount == 0) {
        return null;
      }

      int limit = Math.min(targetBuckets, grid.size);
      var boundaries = new Comparable<?>[limit + 1];
      var frequencies = new long[limit];
      var distinctCounts = new long[limit];
      boundaries[0] = grid.keys[0];
      long lastRank = 0;
      long lastDistinct = 0;
      int bucket = 0;
      long quotient = entryCount / targetBuckets;
      long remainder = entryCount % targetBuckets;
      for (int i = 1; i < grid.size && bucket < limit - 1; i++) {
        long rank = grid.ranks[i];
        long cut = bucket + 1L;
        // Compare entries including the triggering key against ceil(cut * N / target).
        // Split the calculation to avoid overflowing the product with N.
        long threshold = cut * quotient + (cut * remainder + targetBuckets - 1) / targetBuckets;
        if (rank + 1 >= threshold) {
          long distinctBefore = grid.distinctCounts[i];
          frequencies[bucket] = rank - lastRank;
          distinctCounts[bucket] = distinctBefore - lastDistinct;
          boundaries[++bucket] = grid.keys[i];
          lastRank = rank;
          lastDistinct = distinctBefore;
        }
      }
      frequencies[bucket] = entryCount - lastRank;
      distinctCounts[bucket] = distinctCount - lastDistinct;
      int count = bucket + 1;
      boundaries[count] = maxKey;
      if (count < limit) {
        boundaries = Arrays.copyOf(boundaries, count + 1);
        frequencies = Arrays.copyOf(frequencies, count);
        distinctCounts = Arrays.copyOf(distinctCounts, count);
      }
      return new BuildResult(boundaries, frequencies, distinctCounts, count, distinctCount, mcv,
          mcvFrequency);
    }
  }

  /**
   * Instance convenience wrapper that delegates to the static
   * {@link #fitToPage(BuildResult, long, boolean, int,
   * BoundarySizeCalculator)}.
   */
  @Nullable private FitResult fitToPage(BuildResult result, long nonNullCount) {
    // Strategy 1: truncate oversized variable-length boundary keys before
    // checking page budget. This preserves the full bucket count when
    // individual keys are long but truncation makes them fit. Only applies
    // to variable-length serializers (strings, byte arrays); fixed-length
    // keys (int, long, double, date) are never truncated.
    BuildResult truncated = result;
    if (!keySerializer.isFixedLength()) {
      truncated = truncateBoundaries(
          result, maxBoundaryBytes, keySerializer, serializerFactory);
    }

    // The writer stores the full MCV, even when its boundary form is truncated.
    int mcvKeySize = result.mcvValue != null
        ? keySerializer.getObjectSize(serializerFactory, result.mcvValue)
        : 0;
    var fit = fitToPage(truncated, nonNullCount, isSingleValue, mcvKeySize,
        this::computeBoundaryBytes);
    if (fit == null) {
      logger.warn("No histogram fits the statistics page for index {}", getName());
    }
    return fit;
  }

  /**
   * Checks page budget and reduces bucket count if boundaries don't fit
   * (Strategy 2). Boundary truncation (Strategy 1) is applied by the
   * instance wrapper before calling this method. When the HLL is spilled
   * to page 1, the returned {@link FitResult#hllOnPage1} is {@code true}.
   *
   * <p>Package-private and static for testability — all serializer-dependent
   * logic is injected via the {@code boundarySizeCalc} function.
   *
   * @param result         the scan result to fit
   * @param nonNullCount   total non-null entries
   * @param singleValue    true for single-value indexes (no HLL budget)
   * @param mcvKeySize     serialized size of the MCV key (0 if no MCV)
   * @param boundarySizeCalc computes total serialized boundary bytes
   * @return the fit result, or null if keys are too large for any useful
   *         histogram
   */
  @Nullable static FitResult fitToPage(BuildResult result, long nonNullCount,
      boolean singleValue, int mcvKeySize,
      BoundarySizeCalculator boundarySizeCalc) {
    int originalCount = result.actualBucketCount;
    int hllSize = singleValue ? 0 : HyperLogLogSketch.serializedSize();
    int boundaryBytes = boundarySizeCalc.computeSize(result.boundaries, originalCount);
    if (boundaryBytes <= computeMaxBoundarySpace(originalCount, hllSize, mcvKeySize)) {
      return new FitResult(new EquiDepthHistogram(
          originalCount, result.boundaries, result.frequencies, result.distinctCounts,
          nonNullCount, result.mcvValue, result.mcvFrequency), false);
    }

    // Spill before reducing resolution. Boundary sizes need not be monotonic
    // because each candidate keeps different source endpoints.
    boolean spilled = !singleValue;
    int minimum = Math.min(originalCount, MINIMUM_BUCKET_COUNT);
    for (int count = originalCount; count >= minimum; count--) {
      var candidate = count == originalCount ? result
          : mergeBuckets(result.boundaries, result.frequencies, result.distinctCounts,
              originalCount, count);
      int size = boundarySizeCalc.computeSize(candidate.boundaries, count);
      if (size <= computeMaxBoundarySpace(count, 0, mcvKeySize)) {
        return new FitResult(new EquiDepthHistogram(
            count, candidate.boundaries, candidate.frequencies, candidate.distinctCounts,
            nonNullCount, result.mcvValue, result.mcvFrequency), spilled);
      }
    }
    return null;
  }

  /**
   * Functional interface for computing total serialized boundary bytes.
   * Injected into {@link #fitToPage} to decouple from the key serializer.
   */
  @FunctionalInterface
  interface BoundarySizeCalculator {
    int computeSize(Comparable<?>[] boundaries, int bucketCount);
  }

  // ---- Strategy 1: Boundary truncation for variable-length keys ----

  /**
   * Truncates a single boundary key if its serialized size exceeds
   * {@code maxBytes}. For String keys, truncation happens at character
   * boundaries to produce a valid, shorter string that preserves sort
   * order (a prefix is always &le; the full string in lexicographic
   * order). For byte[] keys, a simple prefix is taken. For other
   * variable-length types (e.g., Decimal), no truncation is applied
   * (their serialized sizes are typically well within budget).
   *
   * @return the original key if no truncation needed, or a truncated copy
   */
  @SuppressWarnings("unchecked")
  static <T> Comparable<T> truncateBoundary(
      Comparable<?> key, int maxBytes,
      BinarySerializer<Object> serializer,
      BinarySerializerFactory factory) {
    int serializedSize = serializer.getObjectSize(factory, key);
    if (serializedSize <= maxBytes) {
      return (Comparable<T>) key;
    }

    if (key instanceof String s) {
      // Truncate the String so its serialized form fits within maxBytes.
      // The serializer uses either UTF8Serializer (2-byte header + UTF-8)
      // or StringSerializer (4-byte header + UTF-16). We compute the
      // maximum payload bytes and truncate the string at character
      // boundaries.
      return (Comparable<T>) truncateString(
          s, maxBytes, serializer);
    }

    // Other variable-length types (byte[], Decimal): no truncation.
    // byte[] does not implement Comparable and is not used as B-tree keys;
    // Decimal is typically small enough (10-20 bytes).
    // The bucket count reduction fallback (Strategy 2) handles edge cases.
    return (Comparable<T>) key;
  }

  /**
   * Truncates a String so its serialized form fits within {@code maxBytes}.
   * Operates at character boundaries: for UTF-8 serialization, finds the
   * last complete character whose UTF-8 encoding fits; for UTF-16
   * serialization, truncates at char boundaries avoiding surrogate pair
   * splits. The truncated string preserves sort order (a prefix is always
   * &le; the full string in {@code String.compareTo()} order).
   */
  private static String truncateString(
      String s, int maxBytes,
      BinarySerializer<Object> serializer) {
    // Determine the header overhead for this serializer:
    // UTF8Serializer: 2-byte short header
    // StringSerializer: 4-byte int header (length in chars × 2)
    boolean isUtf8 = serializer.getId() == UTF8Serializer.ID;
    int headerSize = isUtf8
        ? ShortSerializer.SHORT_SIZE
        : IntegerSerializer.INT_SIZE;
    int maxPayload = maxBytes - headerSize;
    if (maxPayload <= 0) {
      return s; // can't truncate below header size
    }

    if (isUtf8) {
      // UTF-8 encoding: each char may be 1–4 bytes. Walk forward
      // counting encoded bytes, stop before exceeding maxPayload.
      return truncateStringUtf8(s, maxPayload);
    } else {
      // UTF-16 encoding: each char is exactly 2 bytes, except surrogate
      // pairs which are 4 bytes (2 chars × 2 bytes each). Truncate at
      // the last complete character/surrogate-pair boundary.
      int maxChars = maxPayload / 2;
      if (maxChars >= s.length()) {
        return s;
      }
      // Don't split a surrogate pair: if the last char would be a high
      // surrogate (leading surrogate), back up one position.
      if (maxChars > 0
          && Character.isHighSurrogate(s.charAt(maxChars - 1))) {
        maxChars--;
      }
      return maxChars > 0 ? s.substring(0, maxChars) : s;
    }
  }

  /**
   * Truncates a String so its UTF-8 encoded form fits within
   * {@code maxUtf8Bytes}. Respects character boundaries: never splits
   * a multi-byte UTF-8 sequence.
   */
  private static String truncateStringUtf8(String s, int maxUtf8Bytes) {
    int byteCount = 0;
    int charIndex = 0;
    while (charIndex < s.length()) {
      int codePoint = s.codePointAt(charIndex);
      int cpBytes;
      if (codePoint <= 0x7F) {
        cpBytes = 1;
      } else if (codePoint <= 0x7FF) {
        cpBytes = 2;
      } else if (codePoint <= 0xFFFF) {
        cpBytes = 3;
      } else {
        cpBytes = 4;
      }
      if (byteCount + cpBytes > maxUtf8Bytes) {
        break;
      }
      byteCount += cpBytes;
      charIndex += Character.charCount(codePoint);
    }
    return charIndex > 0 ? s.substring(0, charIndex) : s;
  }

  /**
   * Shortens oversized boundaries in a {@link BuildResult}. For non-null keys,
   * the shortened boundaries are nondecreasing. A boundary that sorts below
   * its adjusted predecessor takes that predecessor's value. Equal boundaries
   * merge and their buckets' frequencies and distinct counts are summed.
   *
   * @return a new BuildResult with truncated boundaries and merged
   *         buckets, or the original result if no truncation was needed
   */
  static BuildResult truncateBoundaries(
      BuildResult result, int maxBoundaryBytes,
      BinarySerializer<Object> serializer,
      BinarySerializerFactory factory) {
    // Check if any boundary needs truncation (fast path: skip if all fit)
    boolean needsTruncation = false;
    for (int i = 0; i <= result.actualBucketCount; i++) {
      int size = serializer.getObjectSize(factory, result.boundaries[i]);
      if (size > maxBoundaryBytes) {
        needsTruncation = true;
        break;
      }
    }
    if (!needsTruncation) {
      return result;
    }

    // Truncate all boundaries
    var truncated = new Comparable<?>[result.actualBucketCount + 1];
    for (int i = 0; i <= result.actualBucketCount; i++) {
      truncated[i] = truncateBoundary(
          result.boundaries[i], maxBoundaryBytes, serializer, factory);
    }

    // Check for adjacent equal boundaries after truncation and merge
    var comparator = DefaultComparator.INSTANCE;
    // Compare with the adjusted predecessor so a run of inversions keeps the same maximum.
    int uniqueCount = 1; // boundaries[0] is always kept
    for (int i = 1; i <= result.actualBucketCount; i++) {
      int order = comparator.compare(truncated[i], truncated[i - 1]);
      if (order < 0) {
        truncated[i] = truncated[i - 1];
      } else if (order > 0) {
        uniqueCount++;
      }
    }

    // If no adjacent duplicates, return with truncated boundaries
    if (uniqueCount == result.actualBucketCount + 1) {
      return new BuildResult(truncated, result.frequencies,
          result.distinctCounts, result.actualBucketCount,
          result.totalDistinct, result.mcvValue, result.mcvFrequency);
    }

    // Merge adjacent buckets whose boundaries became equal.
    // newBucketCount = uniqueCount - 1 (each unique pair of boundaries
    // defines one bucket).
    int newBucketCount = uniqueCount - 1;
    if (newBucketCount < 1) {
      // All boundaries collapsed to the same value — degenerate case.
      // Return a single-bucket histogram.
      long totalFreq = 0;
      long totalNdv = 0;
      for (int i = 0; i < result.actualBucketCount; i++) {
        totalFreq += result.frequencies[i];
        totalNdv += result.distinctCounts[i];
      }
      var bounds = new Comparable<?>[] {truncated[0], truncated[0]};
      return new BuildResult(bounds, new long[] {totalFreq},
          new long[] {totalNdv}, 1, result.totalDistinct,
          result.mcvValue, result.mcvFrequency);
    }

    var newBounds = new Comparable<?>[newBucketCount + 1];
    var newFreqs = new long[newBucketCount];
    var newNdvs = new long[newBucketCount];

    newBounds[0] = truncated[0];
    int newIdx = 0;
    long accFreq = 0;
    long accNdv = 0;

    for (int i = 0; i < result.actualBucketCount; i++) {
      accFreq += result.frequencies[i];
      accNdv += result.distinctCounts[i];

      // Check if the next boundary is different from the current one
      // (i.e., we've reached the end of a group of merged buckets).
      // The next boundary is truncated[i + 1].
      if (comparator.compare(truncated[i + 1], truncated[i]) != 0) {
        newFreqs[newIdx] = accFreq;
        newNdvs[newIdx] = accNdv;
        newBounds[newIdx + 1] = truncated[i + 1];
        newIdx++;
        accFreq = 0;
        accNdv = 0;
      }
    }

    // A terminal run of equal boundaries belongs to the last emitted bucket.
    newFreqs[newIdx - 1] += accFreq;
    newNdvs[newIdx - 1] += accNdv;

    return new BuildResult(newBounds, newFreqs, newNdvs, newBucketCount,
        result.totalDistinct, result.mcvValue, result.mcvFrequency);
  }

  /**
   * Computes the serialized size of all boundaries including 4-byte length
   * prefixes.
   */
  private int computeBoundaryBytes(Comparable<?>[] boundaries,
      int bucketCount) {
    int total = 0;
    for (int i = 0; i <= bucketCount; i++) {
      int keySize =
          keySerializer.getObjectSize(serializerFactory, boundaries[i]);
      total += IntegerSerializer.INT_SIZE + keySize;
    }
    return total;
  }

  /**
   * Per-blob overhead in {@link EquiDepthHistogram#serialize}: bucketCount(4) +
   * nonNullCount(8) + mcvFrequency(8) + mcvKeyLength(4).
   */
  static final int HISTOGRAM_BLOB_HEADER_SIZE =
      IntegerSerializer.INT_SIZE + LongSerializer.LONG_SIZE
          + LongSerializer.LONG_SIZE + IntegerSerializer.INT_SIZE;

  /**
   * Computes available page space for boundaries given the current
   * bucket count, HLL size, and MCV key size.  The result is the number
   * of bytes that may be occupied by serialized boundary keys (each
   * prefixed with a 4-byte length) within the histogram data blob on
   * page 0.
   */
  static int computeMaxBoundarySpace(
      int bucketCount, int hllSize, int mcvKeySize) {
    int pagePayload =
        DurablePage.MAX_PAGE_SIZE_BYTES - DurablePage.NEXT_FREE_POSITION;
    return pagePayload - FIXED_HEADER_SIZE
        - HISTOGRAM_BLOB_HEADER_SIZE // blob header inside EquiDepthHistogram.serialize()
        - bucketCount * LongSerializer.LONG_SIZE // frequencies
        - bucketCount * LongSerializer.LONG_SIZE // distinctCounts
        - hllSize
        - mcvKeySize;
  }

  /**
   * Merges balanced contiguous source groups. Group sizes differ by at most one.
   * Ordered endpoints and the frequency and distinct-count sums are preserved.
   */
  static BuildResult mergeBuckets(
      Comparable<?>[] boundaries, long[] frequencies,
      long[] distinctCounts, int originalCount, int targetCount) {
    var newBounds = new Comparable<?>[targetCount + 1];
    var newFreqs = new long[targetCount];
    var newNDV = new long[targetCount];

    newBounds[0] = boundaries[0];
    for (int i = 0; i < targetCount; i++) {
      int start = (int) ((long) i * originalCount / targetCount);
      int end = (int) ((long) (i + 1) * originalCount / targetCount);
      long freqSum = 0;
      long ndvSum = 0;
      for (int j = start; j < end; j++) {
        freqSum += frequencies[j];
        ndvSum += distinctCounts[j];
      }
      newFreqs[i] = freqSum;
      newNDV[i] = ndvSum;
      newBounds[i + 1] = boundaries[end];
    }

    return new BuildResult(newBounds, newFreqs, newNDV, targetCount, 0,
        null, 0);
  }

  // ---- Internal: rebalance ----

  // Package-private for testability (RebalanceTriggerTest).
  long computeRebalanceThreshold(HistogramSnapshot snapshot) {
    long threshold =
        (long) (snapshot.totalCountAtLastBuild() * rebalanceMutationFraction);
    threshold = Math.min(threshold, maxRebalanceMutations);
    threshold = Math.max(threshold, minRebalanceMutations);
    if (snapshot.hasDriftedBuckets()) {
      threshold = Math.max(1, threshold / 2);
    }
    return threshold;
  }

  /**
   * Reserves work for the executor. The work counts as running once the executor thread claims it,
   * even before it opens the key stream.
   */
  private void scheduleRebalance(ExecutorService executor) {
    // Check cooldown — only enforce when a failure has actually occurred
    // (lastRebalanceFailureNanos != 0). Without this guard, on JVM startup
    // System.nanoTime() - 0 could theoretically be negative (nanoTime spec
    // allows negative values), which would bypass the cooldown.
    if (lastRebalanceFailureNanos != 0
        && System.nanoTime() - lastRebalanceFailureNanos
            < rebalanceFailureCooldownNs) {
      return;
    }
    var queued = new QueuedRebalance();
    if (!rebalanceOwner.compareAndSet(null, queued)) {
      return;
    }
    try {
      executor.submit(() -> {
        var running = queued.runningOwner;
        final TeardownNotice notice;
        synchronized (rebalanceMonitor) {
          if (!rebalanceOwner.compareAndSet(queued, running)) {
            return;
          }
          notice = teardownNotice;
        }
        try {
          lastRebalanceFailureNanos = 0;
          doRebalance(running, notice, false);
        } catch (Exception e) {
          lastRebalanceFailureNanos = System.nanoTime();
          logger.error("Histogram rebalance failed for {}", getName(), e);
        } finally {
          releaseRebalance(running);
        }
      });
    } catch (Exception e) {
      releaseRebalance(queued);
      if (!(e instanceof RejectedExecutionException)) {
        logger.warn("Failed to schedule histogram rebalance for {}",
            getName(), e);
      }
    }
  }

  /**
   * Performs the actual rebalance: scan keys, build histogram, install in
   * CHM cache.
   *
   * @param scanNotice the teardown notice retained when this rebuild claims the scan slot
   */
  @Nullable private HistogramSnapshot doRebalance(Object owner, TeardownNotice scanNotice,
      boolean bypassMinSize) {
    var notice = bypassMinSize ? scanNotice : null;
    if (keyStreamSupplier == null || fileId == -1) {
      return null;
    }

    // Acquire semaphore if available (bypass for ANALYZE INDEX)
    Semaphore sem = bypassMinSize ? null : rebalanceSemaphore;
    if (sem != null && !sem.tryAcquire()) {
      return null; // deferred — will re-trigger on next planner read
    }

    HistogramScan scanState = new HistogramScan(() -> {
      if (scanNotice.reason != null) {
        throw new ScanTeardown();
      }
    });
    try {
      var snapshot = cache.get(engineId);
      if (snapshot == null) {
        return null;
      }

      long totalCount = snapshot.stats().totalCount();
      long nullCount = snapshot.stats().nullCount();
      long nonNullCount = totalCount - nullCount;

      if (!bypassMinSize && nonNullCount < histogramMinSize) {
        return null;
      }

      int configuredBuckets = GlobalConfiguration.QUERY_STATS_HISTOGRAM_BUCKETS.getValueAsInteger();

      // For multi-value indexes, create the HLL before the scan so it gets
      // populated during the single pass (same approach as buildHistogram).
      HyperLogLogSketch newHll = null;
      KeyHasher hasher = null;
      if (!isSingleValue) {
        newHll = new HyperLogLogSketch();
        hasher = this::hashKey;
      }

      // Scan sorted keys. A lightweight read-only atomic operation is created
      // on this thread for snapshot visibility and tsMin tracking, then
      // deactivated after the stream is consumed.
      KeyScan scan;
      synchronized (rebalanceMonitor) {
        // An interrupted shutdown drain can retire this owner before the scan starts.
        if (rebalanceOwner.get() != owner) {
          return null;
        }
        activeHistogramScan = scanState;
      }
      var atomicOp = storage.getAtomicOperationsManager().startAtomicOperation();
      try {
        var scanClock = rebuildScanClock;
        long start = scanClock.getAsLong();
        try (Stream<Object> keyStream = keyStreamSupplier.apply(atomicOp, scanState)) {
          Stream<Object> effectiveKeys;
          if (keyFieldCount > 1) {
            effectiveKeys =
                keyStream.map(k -> ((CompositeKey) k).getKeys().getFirst());
          } else {
            effectiveKeys = keyStream;
          }
          scan = scanKeys(effectiveKeys, new RankGrid(candidateCapacity(configuredBuckets)),
              newHll, hasher);
          var record = new RebuildScan(
              nonNullCount, scan.entryCount(), scanClock.getAsLong() - start);
          logger.debug("Histogram scan for engine {}: {}", engineId, record);
          var listener = rebuildScanListener;
          if (listener != null) {
            listener.accept(bypassMinSize, record);
          }
        }
      } finally {
        atomicOp.deactivate();
      }
      var result = scan.build(targetBucketCount(
          configuredBuckets, scan.entryCount(), snapshot.stats().distinctCount()));
      if (result == null) {
        // A nonempty tree with no bucket members can be expensive to scan again.
        if (scan.treeEntryCount() > 0) {
          lastRebalanceFailureNanos = System.nanoTime();
        }
        return null;
      }

      var fitResult = fitToPage(result, scan.entryCount());
      if (fitResult == null) {
        // Keep the earlier snapshot and bound repeated scans and warnings with
        // the same cooldown used for rebalance failures.
        lastRebalanceFailureNanos = System.nanoTime();
        return null;
      }

      // Skip write admission if teardown has already made publication impossible.
      synchronized (rebalanceMonitor) {
        if (cannotPublishRebalance(notice)) {
          return null;
        }
      }
      return publishAndStoreRebalance(fitResult, result.totalDistinct, newHll, notice);
    } catch (ScanTeardown ignored) {
      return null;
    } finally {
      synchronized (rebalanceMonitor) {
        if (activeHistogramScan == scanState) {
          activeHistogramScan = null;
        }
      }
      if (sem != null) {
        sem.release();
      }
    }
  }

  @Nullable private HistogramSnapshot publishAndStoreRebalance(FitResult fit, long distinctCount,
      @Nullable HyperLogLogSketch hll, @Nullable TeardownNotice notice) {
    // Keep the exact publication even if a commit replaces it or the write fails.
    var published = new HistogramSnapshot[1];
    try {
      // Admit the write before taking the manager lock. The scan has finished.
      boolean written = storage.getAtomicOperationsManager().calculateInsideAtomicOperation(
          op -> calculateInsideComponentOperation(op, lockedOp -> {
            published[0] = publishRebalanceUnderLock(fit, distinctCount, hll, notice);
            if (published[0] == null) {
              return false;
            }
            // A commit can update the cached counters without the manager lock.
            var snapshotToWrite = cache.get(engineId);
            if (snapshotToWrite == null || detached || fileId == -1) {
              return false;
            }
            writeSnapshotUnderLock(lockedOp, snapshotToWrite);
            return true;
          }));
      if (written) {
        dirtyMutations.set(0L);
      }
    } catch (IOException e) {
      if (published[0] == null && !detached) {
        // Keep the fitted image for readers and a later flush. Do not start a write here.
        lockExclusive();
        try {
          published[0] = publishRebalanceUnderLock(fit, distinctCount, hll, notice);
        } finally {
          unlockExclusive();
        }
      }
      dirtyMutations.incrementAndGet();
      logger.error("Failed to persist rebalanced histogram for {}", getName(), e);
    }
    return published[0];
  }

  @Nullable private HistogramSnapshot publishRebalanceUnderLock(FitResult fit, long distinctCount,
      @Nullable HyperLogLogSketch hll, @Nullable TeardownNotice notice) {
    var hook = prePublicationTestHook;
    if (hook != null) {
      hook.run();
    }
    // Order the cache remap with teardown announcement, not with file I/O.
    synchronized (rebalanceMonitor) {
      if (cannotPublishRebalance(notice)) {
        return null;
      }
      // Keep scalar counters from commits that occurred during the scan.
      return cache.computeIfPresent(engineId, (slot, old) -> new HistogramSnapshot(
          new IndexStatistics(old.stats().totalCount(), distinctCount, old.stats().nullCount()),
          fit.histogram, 0, old.stats().totalCount(), old.version() + 1, false,
          hll, !isSingleValue && fit.hllOnPage1));
    }
  }

  private boolean cannotPublishRebalance(@Nullable TeardownNotice notice) {
    return notice == null ? detached : analyzeTeardownReason(notice) != null;
  }

  @Nullable private String analyzeTeardownReason(TeardownNotice notice) {
    var status = storage.getStatus();
    if (status == Storage.STATUS.CLOSING) {
      return "the storage is shutting down";
    }
    if (status == Storage.STATUS.CLOSED) {
      return "the storage is closed";
    }
    if (notice.reason != null) {
      return notice.reason;
    }
    return detached ? "the index was detached" : null;
  }

  private void checkAnalyzeTeardown(TeardownNotice notice) {
    var reason = analyzeTeardownReason(notice);
    if (reason != null) {
      throw new StorageException(storage.getName(), "Cannot analyze index " + getDisplayName()
          + " because " + reason);
    }
  }

  /** Claims a scan slot while holding the rebalance monitor. */
  private void claimAnalyze(Object owner, TeardownNotice notice) {
    long warnAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    boolean warned = false;
    while (true) {
      checkAnalyzeTeardown(notice);
      var current = rebalanceOwner.get();
      if (current == null || current instanceof QueuedRebalance) {
        if (rebalanceOwner.compareAndSet(current, owner)) {
          return;
        }
        continue;
      }
      try {
        if (beforeAnalyzeWaitForTest != null) {
          beforeAnalyzeWaitForTest.run();
        }
        long remaining = warnAt - System.nanoTime();
        if (!warned && remaining <= 0) {
          logger.warn("Waiting >30s for histogram rebuild before analyzing {}", getDisplayName());
          warned = true;
        }
        // Shutdown may set CLOSING while it drains a different index.
        long statusCheckNanos = TimeUnit.MILLISECONDS.toNanos(25);
        TimeUnit.NANOSECONDS.timedWait(rebalanceMonitor,
            warned ? statusCheckNanos : Math.min(statusCheckNanos, remaining));
        if (Thread.interrupted()) {
          throw new InterruptedException();
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw BaseException.wrapException(
            new ThreadInterruptedException(
                "Interrupted while waiting to analyze " + getDisplayName()),
            e, storage.getName());
      }
    }
  }

  // ---- Internal: page I/O ----

  private void registerStatsFile(AtomicOperation op, boolean reconstruct) throws IOException {
    if (identity != null) {
      storage.getAtomicOperationsManager().acquireExclusiveLockTillOperationComplete(op, this);
    }
    // Load-time reconstruction belongs to an established live engine. Only that path may
    // reuse a matching deletion entry. Both paths hold the storage state write lock.
    fileId = reconstruct && identity != null
        ? reconstructAuxiliary(op, identity) : addFile(op, getFullName(), identity);
  }

  private HistogramSnapshot createEmptySnapshot() {
    var stats = new IndexStatistics(0, 0, 0);
    return new HistogramSnapshot(stats, null, 0, 0, 0, false, null, false);
  }

  /**
   * Reads the snapshot from the .ixs file. Reads page 0 first; if the
   * HLL page-1 flag is set, also reads page 1 to load the HLL registers.
   */
  private HistogramSnapshot readSnapshotFromPage(AtomicOperation op, boolean removeUnusablePage)
      throws IOException {
    HistogramSnapshot snapshot = null;
    var cacheEntry = loadPageForRead(op, fileId, 0);
    try {
      var page = new HistogramStatsPage(cacheEntry);
      // A cached page can carry a failure that recovery reported before this load.
      if (!removeUnusablePage
          || (!storage.pageFailedVerificationAtOpen(writeCache.fileNameById(fileId), 0)
              && !page.hasNoStatisticsImage())) {
        snapshot = page.readSnapshot(keySerializer, serializerFactory);
      }
    } finally {
      releasePageFromRead(op, cacheEntry);
    }
    if (snapshot == null) {
      removeFirstPageAtOpen();
      return createEmptySnapshot();
    }

    // Defensive physical-presence probe for the optional HLL page 1. Pages 0 and 1
    // are written in the same atomic op, so under normal operation `hllOnPage1()`
    // implies page 1 is present; this probe guards against a partial-crash window
    // between the page-0 and page-1 writes. Stays on physical extent (rather than a
    // logical bookkeeping field) for tx-uniform behaviour with the rest of IHM.
    // Option A (probe + skip) is pre-committed here -- do NOT migrate to a
    // `loadIfPresent`-style helper.
    if (snapshot.hllOnPage1()) {
      long filledUpTo = physicalSize(op, fileId, PhysicalReadIntent.DEFENSIVE_PRESENCE);
      if (filledUpTo > 1) {
        var page1Entry = loadPageForRead(op, fileId, 1);
        try {
          var hll = HistogramStatsPage.readHllFromPage1(page1Entry);
          snapshot = new HistogramSnapshot(
              snapshot.stats(), snapshot.histogram(),
              snapshot.mutationsSinceRebalance(),
              snapshot.totalCountAtLastBuild(),
              snapshot.version(), snapshot.hasDriftedBuckets(),
              hll, true);
        } finally {
          releasePageFromRead(op, page1Entry);
        }
      } else {
        // Page 1 missing — fall back to empty HLL; next rebalance
        // will rebuild it from the sorted key stream.
        logger.warn("HLL page-1 flag set but page 1 missing for {};"
            + " will rebuild on next rebalance", getName());
        snapshot = new HistogramSnapshot(
            snapshot.stats(), snapshot.histogram(),
            snapshot.mutationsSinceRebalance(),
            snapshot.totalCountAtLastBuild(),
            snapshot.version(), snapshot.hasDriftedBuckets(),
            new HyperLogLogSketch(), true);
      }
    }

    return snapshot;
  }

  private void removeFirstPageAtOpen() {
    var fileName = writeCache.nativeFileNameById(fileId);
    try {
      readCache.shrinkFile(fileId, 0, writeCache);
    } catch (IOException | RuntimeException cause) {
      var failure = new StorageException(storage.getName(),
          "Could not remove the first statistics page from file '" + fileName + "'.");
      failure.initCause(cause);
      throw failure;
    }
    LogManager.instance().warn(this, storage.getName(),
        "Removed the first statistics page from file '%s' of index '%s'.",
        fileName, getDisplayName());
  }

  /**
   * Locks this manager and writes the statistics constructed from entry counts.
   */
  private void writeSnapshotToPage(AtomicOperation op,
      HistogramSnapshot snapshot) throws IOException {
    storage.getAtomicOperationsManager()
        .acquireExclusiveLockTillOperationComplete(op, this);
    writeSnapshotUnderLock(op, snapshot, hasRetainedStatsPage());
  }

  private boolean hasRetainedStatsPage() {
    if (!writeCache.exists(fileId)) {
      return false;
    }
    // Registration resets the caller's logical extent even when it retains the file.
    // Probe the committed extent separately. The write still uses the caller's overlay.
    var probe = storage.getAtomicOperationsManager().startAtomicOperation();
    try {
      return physicalSize(probe, fileId, PhysicalReadIntent.DEFENSIVE_PRESENCE) > 0;
    } finally {
      probe.deactivate();
    }
  }

  private static boolean hasNewIndexStatistics(HistogramSnapshot snapshot) {
    // Match the persisted fields in HistogramStatsPage.writeSnapshot.
    var stats = snapshot.stats();
    return stats.totalCount() == 0 && stats.distinctCount() == 0 && stats.nullCount() == 0
        && snapshot.mutationsSinceRebalance() == 0 && snapshot.totalCountAtLastBuild() == 0
        && snapshot.histogram() == null && snapshot.hllSketch() == null && !snapshot.hllOnPage1();
  }

  private void writeSnapshotUnderLock(AtomicOperation op, HistogramSnapshot snapshot)
      throws IOException {
    writeSnapshotUnderLock(op, snapshot, false);
  }

  private void writeSnapshotUnderLock(AtomicOperation op, HistogramSnapshot snapshot,
      boolean writeEmptyImage) throws IOException {
    // The operation's extent includes pages it has allocated but not yet committed.
    long pages = physicalSize(op, fileId, PhysicalReadIntent.DEFENSIVE_PRESENCE);
    if (pages == 0 && !writeEmptyImage && hasNewIndexStatistics(snapshot)) {
      return;
    }
    var cacheEntry = pages == 0
        ? allocatePageForWrite(op, fileId, 0) : loadPageForWrite(op, fileId, 0, true);
    try {
      var page = new HistogramStatsPage(cacheEntry);
      page.writeSnapshot(snapshot, serializerId,
          keySerializer, serializerFactory);
    } finally {
      releasePageFromWrite(op, cacheEntry);
    }

    // Write a spilled sketch after its page 0 image, in the same atomic operation.
    // The manager lock protects the choice between allocating and loading page 1.
    if (snapshot.hllOnPage1() && snapshot.hllSketch() != null) {
      CacheEntry page1Entry;
      if (pages > 1) {
        page1Entry = loadPageForWrite(op, fileId, 1, true);
      } else {
        page1Entry = allocatePageForWrite(op, fileId, 1);
      }
      try {
        HistogramStatsPage.writeHllToPage1(page1Entry, snapshot.hllSketch());
      } finally {
        releasePageFromWrite(op, page1Entry);
      }
    }
  }

  private void flushSnapshotToPage() throws IOException {
    var claim = new SaveClaim();
    boolean completed = false;
    try {
      storage.getAtomicOperationsManager()
          .executeInsideAtomicOperation(op -> executeInsideComponentOperation(op,
              lockedOp -> saveUnderLock(lockedOp, claim)));
      completed = true;
    } finally {
      if (!completed) {
        claim.restore();
      }
    }
  }

  private void saveUnderLock(AtomicOperation op, SaveClaim claim) throws IOException {
    if (detached) {
      return;
    }
    claim.counter = dirtyMutations;
    claim.count = claim.counter.getAndSet(0);
    if (claim.count > 0) {
      var snapshot = cache.get(engineId);
      if (snapshot != null && fileId != -1) {
        writeSnapshotUnderLock(op, snapshot);
      }
    }
  }

  private static final class SaveClaim {

    private AtomicLong counter;
    private long count;

    private void restore() {
      // Completion can release the lock before a failure reaches the save.
      // Restore only to the counter that this save claimed under the lock.
      if (count > 0) {
        counter.addAndGet(count);
      }
    }
  }

  // ---- Internal: key utilities ----

  /** Returns the first user field, including for a key wrapped by a single-field index. */
  private static Object extractLeadingField(@Nullable Object key) {
    if (key instanceof CompositeKey compositeKey) {
      return compositeKey.getKeys().getFirst();
    }
    return key;
  }

  /**
   * Hashes a key value to a 64-bit long for HLL register update.
   * Uses type-specific hashing for common key types to avoid byte[]
   * allocation via serialization on the hot onPut/rebalance path.
   * String keys use a two-round long hash (hashCode → MurmurHash3) to
   * avoid allocating a serialized byte[] per key.
   */
  long hashKey(Object key) {
    if (key instanceof Long v) {
      return MurmurHash3.murmurHash3_x64_64(v, MURMUR_SEED);
    } else if (key instanceof Integer v) {
      return MurmurHash3.murmurHash3_x64_64(v, MURMUR_SEED);
    } else if (key instanceof Double v) {
      return MurmurHash3.murmurHash3_x64_64(
          Double.doubleToLongBits(v), MURMUR_SEED);
    } else if (key instanceof java.util.Date v) {
      return MurmurHash3.murmurHash3_x64_64(v.getTime(), MURMUR_SEED);
    } else if (key instanceof String v) {
      // Hash chars directly for full 64-bit entropy. Unlike the
      // String.hashCode() → long mixer approach (which caps at 2^32
      // distinct outputs and plateaus the HLL around ~4M), this reads
      // charAt() values into MurmurHash3 blocks — no byte[] allocation,
      // full 64-bit range, O(n) same as hashCode() on first call.
      return MurmurHash3.murmurHash3_x64_64(v, MURMUR_SEED);
    }
    // Remaining variable-length types (byte[], Decimal, CompositeKey):
    // fall back to serialization.
    byte[] bytes = keySerializer.serializeNativeAsWhole(
        serializerFactory, key);
    return MurmurHash3.murmurHash3_x64_64(bytes, MURMUR_SEED);
  }

  // ---- Public accessors ----

  public int getKeyFieldCount() {
    return keyFieldCount;
  }

  // ---- Accessors for testing ----

  int getEngineId() {
    return engineId;
  }

  long getDirtyMutations() {
    return dirtyMutations.get();
  }

  boolean isRebalanceInProgress() {
    return rebalanceOwner.get() != null;
  }

  long getLastRebalanceFailureNanos() {
    return lastRebalanceFailureNanos;
  }

  void setLastRebalanceFailureNanos(long nanos) {
    this.lastRebalanceFailureNanos = nanos;
  }

  void setFileIdForTest(long fileId) {
    this.fileId = fileId;
  }

  void setDirtyMutationsForTest(long value) {
    dirtyMutations.set(value);
  }

  void resetRebalanceInProgressForTest() {
    rebalanceOwner.set(null);
  }

  void setBeforeAnalyzeWaitForTest(Runnable hook) {
    beforeAnalyzeWaitForTest = hook;
  }
}
