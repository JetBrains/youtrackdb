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
package com.jetbrains.youtrackdb.internal.core.storage.cache.local;

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.common.collection.closabledictionary.ClosableEntry;
import com.jetbrains.youtrackdb.internal.common.collection.closabledictionary.ClosableLinkedContainer;
import com.jetbrains.youtrackdb.internal.common.concur.lock.LockManager;
import com.jetbrains.youtrackdb.internal.common.concur.lock.PartitionedLockManager;
import com.jetbrains.youtrackdb.internal.common.concur.lock.ReadersWriterSpinLock;
import com.jetbrains.youtrackdb.internal.common.concur.lock.ThreadInterruptedException;
import com.jetbrains.youtrackdb.internal.common.directmemory.ByteBufferPool;
import com.jetbrains.youtrackdb.internal.common.directmemory.DirectMemoryAllocator;
import com.jetbrains.youtrackdb.internal.common.directmemory.DirectMemoryAllocator.Intention;
import com.jetbrains.youtrackdb.internal.common.directmemory.PageFrame;
import com.jetbrains.youtrackdb.internal.common.directmemory.PageFramePool;
import com.jetbrains.youtrackdb.internal.common.directmemory.Pointer;
import com.jetbrains.youtrackdb.internal.common.io.IOUtils;
import com.jetbrains.youtrackdb.internal.common.log.LogManager;
import com.jetbrains.youtrackdb.internal.common.serialization.types.IntegerSerializer;
import com.jetbrains.youtrackdb.internal.common.serialization.types.LongSerializer;
import com.jetbrains.youtrackdb.internal.common.serialization.types.StringSerializer;
import com.jetbrains.youtrackdb.internal.common.thread.ScheduledThreadPoolExecutorWithLogging;
import com.jetbrains.youtrackdb.internal.common.types.ModifiableBoolean;
import com.jetbrains.youtrackdb.internal.common.util.RawPair;
import com.jetbrains.youtrackdb.internal.common.util.RawPairLongObject;
import com.jetbrains.youtrackdb.internal.core.YouTrackDBEnginesManager;
import com.jetbrains.youtrackdb.internal.core.command.CommandOutputListener;
import com.jetbrains.youtrackdb.internal.core.exception.BaseException;
import com.jetbrains.youtrackdb.internal.core.exception.DatabaseException;
import com.jetbrains.youtrackdb.internal.core.exception.InvalidStorageEncryptionKeyException;
import com.jetbrains.youtrackdb.internal.core.exception.SecurityException;
import com.jetbrains.youtrackdb.internal.core.exception.StorageException;
import com.jetbrains.youtrackdb.internal.core.exception.WriteCacheException;
import com.jetbrains.youtrackdb.internal.core.storage.ChecksumMode;
import com.jetbrains.youtrackdb.internal.core.storage.cache.AbstractWriteCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.CachePointer;
import com.jetbrains.youtrackdb.internal.core.storage.cache.PageCacheCounters;
import com.jetbrains.youtrackdb.internal.core.storage.cache.PageDataVerificationError;
import com.jetbrains.youtrackdb.internal.core.storage.cache.ReadCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.RecoveryPageContext;
import com.jetbrains.youtrackdb.internal.core.storage.cache.WriteCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.doublewritelog.DoubleWriteLog;
import com.jetbrains.youtrackdb.internal.core.storage.disk.DiskStorage;
import com.jetbrains.youtrackdb.internal.core.storage.fs.AsyncFile;
import com.jetbrains.youtrackdb.internal.core.storage.fs.File;
import com.jetbrains.youtrackdb.internal.core.storage.fs.IOResult;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.PageIsBrokenListener;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileIdentity;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileNames;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.base.DurablePage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.LogSequenceNumber;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.WriteAheadLog;
import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import java.io.EOFException;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.InvalidAlgorithmParameterException;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.zip.CRC32;
import javax.annotation.Nullable;
import javax.crypto.BadPaddingException;
import javax.crypto.Cipher;
import javax.crypto.IllegalBlockSizeException;
import javax.crypto.NoSuchPaddingException;
import javax.crypto.SecretKey;
import javax.crypto.ShortBufferException;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import net.jpountz.xxhash.XXHash64;
import net.jpountz.xxhash.XXHashFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Write part of disk cache which is used to collect pages which were changed on read cache and
 * store them to the disk in background thread. In current implementation only single background
 * thread is used to store all changed data, despite of SSD parallelization capabilities we suppose
 * that better to write data in single big chunk by one thread than by many small chunks from many
 * threads introducing contention and multi threading overhead. Another reasons for usage of only
 * one thread are
 *
 * <ol>
 *   <li>That we should give room for readers to read data during data write phase
 *   <li>It provides much less synchronization overhead
 * </ol>
 *
 * <p>Background thread is running by with predefined intervals. Such approach allows SSD GC to use
 * pauses to make some clean up of half empty erase blocks. Also write cache is used for checking of
 * free space left on disk and putting of database in "read mode" if space limit is reached and to
 * perform fuzzy checkpoints. Write cache holds two different type of pages, pages which are shared
 * with read cache and pages which belong only to write cache (so called exclusive pages). Files in
 * write cache are accessed by id , there are two types of ids, internal used inside of write cache
 * and external used outside of write cache. Presence of two types of ids is caused by the fact that
 * read cache is global across all storages but each storage has its own write cache. So all ids of
 * files should be global across whole read cache. External id is created from internal id by
 * prefixing of internal id (in byte presentation) with bytes of write cache id which is unique
 * across all storages opened inside of single JVM. Write cache accepts external ids as file ids and
 * converts them to internal ids inside of its methods.
 *
 * @since 7/23/13
 */
public final class WOWCache extends AbstractWriteCache
    implements WriteCache, CachePointer.WritersListener {

  private final PageCacheCounters.Flush pageCacheCounters =
      new PageCacheCounters.Flush();

  public PageCacheCounters.Flush
      pageCacheCounters() {
    return pageCacheCounters;
  }

  private static final Logger logger = LoggerFactory.getLogger(WOWCache.class);

  /**
   * Minimum spacing between two emitted exclusive-write accounting-clamp diagnostics — see
   * {@link #exclusiveWriteAccountingClampWarnNanos}. One minute keeps a recurring drift visible for
   * as long as it lasts while bounding the log volume produced under the purge's page/group locks,
   * however many page keys are affected.
   */
  private static final long ACCOUNTING_CLAMP_WARN_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);

  static final long OPEN_FILE_STALL_WARN_NANOS = TimeUnit.SECONDS.toNanos(30);
  static final long OPEN_FILE_STALL_REPEAT_NANOS = TimeUnit.MINUTES.toNanos(5);

  private static final String ALGORITHM_NAME = "AES";
  private static final String TRANSFORMATION = "AES/CTR/NoPadding";

  private static final ThreadLocal<Cipher> CIPHER =
      ThreadLocal.withInitial(WOWCache::getCipherInstance);

  /**
   * Extension for the file which contains mapping between file name and file id
   */
  private static final String NAME_ID_MAP_EXTENSION = ".cm";

  /**
   * Name for file which contains first version of binary format
   */
  private static final String NAME_ID_MAP_V1 = "name_id_map" + NAME_ID_MAP_EXTENSION;

  /**
   * Name for file which contains second version of binary format. Second version of format contains
   * not only file name which is used in write cache but also file name which is used in file system
   * so those two names may be different which allows usage of case sensitive file names.
   */
  private static final String NAME_ID_MAP_V2 = "name_id_map_v2" + NAME_ID_MAP_EXTENSION;

  /**
   * Name for file which contains third version of binary format. Third version of format contains
   * not only file name which is used in write cache but also file name which is used in file system
   * so those two names may be different which allows usage of case sensitive file names. All this
   * information is wrapped by XX_HASH code which followed by content length, so any damaged records
   * are filtered out during loading of storage.
   */
  private static final String NAME_ID_MAP_V3 = "name_id_map_v3" + NAME_ID_MAP_EXTENSION;

  /**
   * Name of file temporary which contains third version of binary format. Temporary file is used to
   * prevent situation when DB is crashed because of migration to third version of binary format and
   * data are lost.
   *
   * @see #NAME_ID_MAP_V3
   * @see #storedNameIdMapToV3()
   */
  private static final String NAME_ID_MAP_V3_T = "name_id_map_v3_t" + NAME_ID_MAP_EXTENSION;

  /**
   * Name of the file which is used to compact file registry on close. All compacted data will be
   * written first to this file and then file will be atomically moved on the place of existing
   * registry.
   */
  private static final String NAME_ID_MAP_V2_BACKUP =
      "name_id_map_v2_backup" + NAME_ID_MAP_EXTENSION;

  /**
   * Maximum length of the row in file registry
   *
   * @see #NAME_ID_MAP_V3
   */
  private static final int MAX_FILE_RECORD_LEN = 16 << 10;

  /**
   * Primary side file for persisting non-durable file IDs.
   */
  private static final String NON_DURABLE_FILES = "non_durable_files" + NAME_ID_MAP_EXTENSION;

  /**
   * Shadow copy of the non-durable files side file. Written first during updates; if the primary
   * is corrupt on read, the shadow is used as fallback.
   */
  private static final String NON_DURABLE_FILES_SHADOW =
      "non_durable_files_shadow" + NAME_ID_MAP_EXTENSION;

  /**
   * Binary format version for the non-durable files side file. Format:
   * {@code [4 bytes version][8 bytes xxHash64][4 bytes count][count × 4 bytes fileId]}
   */
  private static final int NON_DURABLE_FILES_VERSION = 1;

  private static final long XX_HASH_SEED = 0xADF678FE45L;
  private static final XXHash64 XX_HASH_64;

  static {
    XX_HASH_64 = XXHashFactory.fastestInstance().hash64();
  }

  /**
   * Marks pages which have a checksum stored.
   */
  public static final long MAGIC_NUMBER_WITH_CHECKSUM = 0xFACB03FEL;

  /**
   * Marks pages which have a checksum stored and data encrypted
   */
  public static final long MAGIC_NUMBER_WITH_CHECKSUM_ENCRYPTED = 0x1L;

  /**
   * Marks pages which have no checksum stored.
   */
  private static final long MAGIC_NUMBER_WITHOUT_CHECKSUM = 0xEF30BCAFL;

  /**
   * Marks pages which have no checksum stored but have data encrypted
   */
  private static final long MAGIC_NUMBER_WITHOUT_CHECKSUM_ENCRYPTED = 0x2L;

  private static final int MAGIC_NUMBER_OFFSET = 0;

  public static final int CHECKSUM_OFFSET = MAGIC_NUMBER_OFFSET + LongSerializer.LONG_SIZE;

  private static final int PAGE_OFFSET_TO_CHECKSUM_FROM =
      LongSerializer.LONG_SIZE + IntegerSerializer.INT_SIZE;

  private static final int CHUNK_SIZE = 64 * 1024 * 1024;

  /**
   * Executor which runs in single thread all tasks are related to flush of write cache data.
   */
  private static ScheduledExecutorService commitExecutor() {
    return YouTrackDBEnginesManager.instance().getWowCacheFlushExecutor();
  }

  /**
   * Limit of free space on disk after which database will be switched to "read only" mode
   */
  private final long freeSpaceLimit =
      GlobalConfiguration.DISK_CACHE_FREE_SPACE_LIMIT.getValueAsLong() * 1024L * 1024L;

  /**
   * Listeners which are called once we detect that some of the pages of files are broken.
   */
  private final List<WeakReference<PageIsBrokenListener>> pageIsBrokenListeners =
      new CopyOnWriteArrayList<>();

  /**
   * Path to the storage root directory where all files served by write cache will be stored
   */
  private final Path storagePath;

  private final FileStore fileStore;

  /**
   * Container of all files are managed by write cache. That is special type of container which
   * ensures that only limited amount of files is open at the same time and opens closed files upon
   * request
   */
  private final ClosableLinkedContainer<Long, File> files;

  /**
   * The main storage of pages for write cache. If pages is hold by write cache it should be present
   * in this map. Map is ordered by position to speed up flush of pages to the disk
   */
  private final ConcurrentHashMap<PageKey, CachePointer> writeCachePages =
      new ConcurrentHashMap<>();

  /**
   * Storage for the pages which are hold only by write cache and are not shared with read cache.
   */
  private final ConcurrentSkipListSet<PageKey> exclusiveWritePages = new ConcurrentSkipListSet<>();

  /**
   * Container for dirty pages. Dirty pages table is concept taken from ARIES protocol. It contains
   * earliest LSNs of operations on each page which is potentially changed but not flushed to the
   * disk. It allows us by calculation of minimal LSN contained by this container calculate which
   * part of write ahead log may be already truncated. "dirty pages" itself is managed using
   * following algorithm.
   *
   * <ol>
   *   <li>Just after acquiring the exclusive lock on page we fetch LSN of latest record logged into
   *       WAL
   *   <li>If page with given index is absent into table we add it to this container
   * </ol>
   *
   * <p>Because we add last WAL LSN if we are going to modify page, it means that we can calculate
   * smallest LSN of operation which is not flushed to the log yet without locking of all operations
   * on database. There is may be situation when thread locks the page but did not add LSN to the
   * dirty pages table yet. If at the moment of start of iteration over the dirty pages table we
   * have a non empty dirty pages table it means that new operation on page will have LSN bigger
   * than any LSN already stored in table. If dirty pages table is empty at the moment of iteration
   * it means at the moment of start of iteration all page changes were flushed to the disk.
   */
  private final ConcurrentHashMap<PageKey, LogSequenceNumber> dirtyPages =
      new ConcurrentHashMap<>();

  // Replay state is confined to the replay thread. Flush and validation tasks never read it.
  private final ThreadLocal<RecoveryPageContext> recoveryPageContext = new ThreadLocal<>();

  /**
   * Copy of content of {@link #dirtyPages} table at the moment when
   * {@link #convertSharedDirtyPagesToLocal()} was called. This field is not thread safe because it
   * is used inside of tasks which are running inside of {@link #commitExecutor} thread. It is used
   * to keep results of postprocessing of {@link #dirtyPages} table. Every time we invoke
   * {@link #convertSharedDirtyPagesToLocal()} all content of dirty pages is removed and copied to
   * current field and {@link #localDirtyPagesBySegment} filed. Such approach is possible because
   * {@link #dirtyPages} table is filled by many threads but is read only from inside of
   * {@link #commitExecutor} thread.
   */
  private final HashMap<PageKey, LogSequenceNumber> localDirtyPages = new HashMap<>();

  /**
   * Copy of content of {@link #dirtyPages} table sorted by log segment and pages sorted by page
   * index.
   *
   * @see #localDirtyPages for details
   */
  private final TreeMap<Long, TreeSet<PageKey>> localDirtyPagesBySegment = new TreeMap<>();

  /**
   * Tracks copied and failed pages until a write of the same or newer contents succeeds.
   * Only the {@link #commitExecutor} thread accesses this state.
   */
  private final PageWriteTracker pageWriteTracker = new PageWriteTracker();

  /**
   * Approximate amount of all pages contained by write cache at the moment
   */
  private final AtomicLong writeCacheSize = new AtomicLong();

  /**
   * Counts invocations of the single-page extend branch of {@link #loadOrAdd}
   * ({@code pageIndex == currentSize}). Test-only positive-evidence probe: the
   * regression suite for the original poison-cascade bug uses this counter to prove that a
   * concurrent-insert workload genuinely exercised the file-extending allocator path, so a
   * future change that re-routes inserts away from the allocator (and would silently make
   * an absence-of-symptom assertion "pass" for the wrong reason) fails loud. Incremented at
   * the end of {@link #loadOrAddExtendBranch} after the successful allocation completes;
   * never decremented; overflow-safe on {@link LongAdder}'s 64-bit sum. Exposed via the
   * public {@link #getLoadOrAddExtendBranchInvocationsForTest} accessor for cross-package
   * test access; not part of the production API surface.
   */
  private final LongAdder loadOrAddExtendBranchInvocations = new LongAdder();

  /**
   * Counts invocations of the multi-page gap-fill branch of {@link #loadOrAdd}
   * ({@code pageIndex > currentSize}). Test-only positive-evidence probe — see the
   * {@link #loadOrAddExtendBranchInvocations} Javadoc above for the rationale. Incremented
   * at the end of {@link #loadOrAddGapFillBranch} after the successful allocation completes.
   * Primary use is WAL replay, which can reference page indices many pages past the current
   * file size. Outside replay this counter should not scale with the workload — small
   * non-zero counts are expected under concurrent inserts due to cross-component
   * snapshot-window races between the cache-extension reads inside
   * {@code LocalFreeRangeCache.loadOrAddForWrite} and the cache layer's own
   * {@code filledUpTo} read. A counter that grows in proportion to workload size signals a
   * regression in cache-extension coordination.
   */
  private final LongAdder loadOrAddGapFillBranchInvocations = new LongAdder();

  /**
   * Counts how many times {@link #removeExclusiveWritePage} found a key in
   * {@link #exclusiveWritePages} whose {@link #exclusiveWriteCacheSize} contribution had already
   * been consumed, and therefore clamped instead of decrementing below zero.
   *
   * <p>This is the observable form of the "best-effort" half of the exclusive-write accounting
   * invariant documented on {@link #removeExclusiveWritePage}. The clamp itself is deliberately
   * silent as far as behaviour goes — that is the point, it prevents a negative counter from
   * disabling back-pressure — which means without this counter the only trace would be a WARN
   * log line, and a regression that made the purge decrement unconditionally would be absorbed
   * by the clamp and become invisible to tests. Exposed via
   * {@link #getExclusiveWriteAccountingClampsForTest()} so a regression test can assert the
   * clamp never engages on the deterministic single-threaded paths.
   *
   * <p>A non-zero value in production is not an error: it records the known non-atomic
   * {@code addOnlyWriters}/{@code removeOnlyWriters} interleaving. A value that grows with load
   * is a real accounting regression.
   */
  private final LongAdder exclusiveWriteAccountingClamps = new LongAdder();

  /**
   * Counts how many accounting-clamp events actually emitted a log record, as opposed to being
   * throttled. Test-only observable, so a regression test can pin both arms of the throttle in
   * {@link #removeExclusiveWritePage}; exposed via
   * {@link #getExclusiveWriteAccountingClampWarningsForTest()}.
   */
  private final LongAdder exclusiveWriteAccountingClampWarnings = new LongAdder();

  /**
   * {@code System.nanoTime()} of the last emitted accounting-clamp diagnostic, throttling it to at
   * most one record per {@link #ACCOUNTING_CLAMP_WARN_INTERVAL_NANOS}.
   *
   * <p>Two opposing constraints meet here. The clamp is invoked per page key from inside
   * {@code doRemoveCachePages}' main loop, which holds both the per-key group lock and the page
   * frame's exclusive lock, on the single commit-executor thread that also runs every flush — so an
   * unbounded per-key WARN would emit one formatted record per page while holding those locks,
   * turning an accounting nuisance into a flush-thread stall. But a one-shot latch is the wrong
   * bound in the other direction: on a long-lived server a drift that recurs for months would be
   * invisible after its first occurrence, while the leak it accompanies can pin the periodic flush
   * at its 1 ms re-arm and eventually latch writer back-pressure. A time-based throttle keeps the
   * volume bounded (at most one record per interval per cache, however many keys drift) while
   * keeping a recurring problem permanently visible in the log.
   *
   * <p>Initialised one full interval in the past so the first clamp always emits.
   */
  private final AtomicLong exclusiveWriteAccountingClampWarnNanos =
      new AtomicLong(System.nanoTime() - ACCOUNTING_CLAMP_WARN_INTERVAL_NANOS);

  /**
   * Amount of exclusive pages are hold by write cache.
   */
  private final AtomicLong exclusiveWriteCacheSize = new AtomicLong();

  /**
   * Size of single page in cache in bytes.
   */
  private final int pageSize;

  /**
   * WAL instance
   */
  private final WriteAheadLog writeAheadLog;

  /**
   * Lock manager is used to acquire locks in RW mode for cases when we are going to read or write
   * page from write cache.
   */
  private final LockManager<PageKey> lockManager = new PartitionedLockManager<>();

  /**
   * We acquire lock managed by this manager in read mode if we need to read data from files, and in
   * write mode when we add, remove, or shrink a file.
   */
  private final ReadersWriterSpinLock filesLock = new ReadersWriterSpinLock();

  // Read and written only under filesLock. Independent of trust and generic restore mode.
  private boolean startupReplayPreservation;

  /**
   * Mapping between case sensitive file names are used in write cache and file's internal id. Name
   * of file in write cache is case sensitive and can be different from file name which is used to
   * store file in file system.
   */
  private final ConcurrentMap<String, Integer> nameIdMap = new ConcurrentHashMap<>();

  /**
   * Mapping between file's internal ids and case sensitive file names are used in write cache. Name
   * of file in write cache is case sensitive and can be different from file name which is used to
   * store file in file system.
   */
  private final ConcurrentMap<Integer, String> idNameMap = new ConcurrentHashMap<>();

  private final @Nullable StorageFormat diskFormat;
  private LogicalPageFileTable logicalFiles;
  private @Nullable BooleanSupplier requiredForceFailed;
  private final CachedPageCoverage cachedPageCoverage = new CachedPageCoverage();
  // Admission and close own these ids under filesLock, even if container insertion throws.
  private final IntOpenHashSet unpublishedFileIds = new IntOpenHashSet();
  // The flush executor owns handles until the first write publishes their extents.
  private final Int2ObjectOpenHashMap<LogicalPageFileTable.Extents> pendingCreationHandles =
      new Int2ObjectOpenHashMap<>();
  private boolean registrationLoadAttempted;

  /** Select the layout for a standalone cache fixture before loading registrations. */
  public void setStorageFormat(StorageFormat format) {
    setStorageFormat(format, null);
  }

  /** Select the layout and release guard for a standalone cache fixture. */
  public void setStorageFormat(StorageFormat format,
      @Nullable BooleanSupplier requiredForceFailed) {
    filesLock.acquireWriteLock();
    try {
      if (diskFormat != null) {
        throw new IllegalStateException("The disk cache layout is bound at construction");
      }
      if (registrationLoadAttempted) {
        throw new IllegalStateException("The cache layout must be selected before loading files");
      }
      initializeLogicalFiles(format, requiredForceFailed);
    } finally {
      filesLock.releaseWriteLock();
    }
  }

  private void initializeLogicalFiles(@Nullable StorageFormat format,
      @Nullable BooleanSupplier requiredForceFailed) {
    logicalFiles = format != null && format.usesLogicalPageFiles()
        ? new LogicalPageFileTable() : null;
    this.requiredForceFailed = logicalFiles == null ? null : requiredForceFailed;
  }

  private boolean retainsRecoveryFiles() {
    return requiredForceFailed != null && requiredForceFailed.getAsBoolean();
  }

  @Override
  public boolean usesLogicalPageFiles() {
    return logicalFiles != null;
  }

  LogicalPageFileTable logicalFiles() {
    return logicalFiles;
  }

  @Override
  public boolean admitExpectedFile(PageFileIdentity identity) throws IOException {
    if (logicalFiles == null) {
      throw new UnsupportedOperationException("Expected-file admission requires layout 31");
    }
    return orderedFileRegistration(() -> submitRegistrationStep(identity));
  }

  @Override
  public boolean admitExpectedFileOrRegisterEmpty(PageFileIdentity identity) throws IOException {
    if (!usesLogicalPageFiles()) {
      throw new UnsupportedOperationException("Configured empty-file admission requires layout 31");
    }
    return orderedFileRegistration(
        () -> submitRegistrationStep(identity, RecoveryFilePermission.OPEN_ONLY, true, false));
  }

  @Override
  public boolean resolveRecoveryFile(
      @Nullable String name, long fileId, RecoveryFilePermission permission) throws IOException {
    if (logicalFiles == null) {
      return WriteCache.super.resolveRecoveryFile(name, fileId, permission);
    }
    final var identity = name == null
        ? PageFileIdentity.decode(extractFileId(fileId))
        : LogicalPageFileTable.resolve(name, extractFileId(fileId));
    return orderedFileRegistration(() -> submitRegistrationStep(identity, permission));
  }

  @Override
  public void resolveFullRestoreFile(String name, long fileId) throws IOException {
    final var identity = LogicalPageFileTable.resolve(name, extractFileId(fileId));
    orderedFileRegistration(
        () -> submitRegistrationStep(identity, RecoveryFilePermission.RESTORE, false, true));
  }

  private boolean orderedFileRegistration(Supplier<Future<Boolean>> submit) throws IOException {
    FileLifecycleStep.requireRegistrationCaller(commitExecutor());
    filesLock.acquireWriteLock();
    try {
      checkForClose();
      return FileLifecycleStep.awaitRegistration(storageName, submit);
    } finally {
      filesLock.releaseWriteLock();
    }
  }

  Future<Boolean> submitRegistrationStep(PageFileIdentity identity) {
    return submitRegistrationStep(identity, RecoveryFilePermission.OPEN_ONLY);
  }

  Future<Boolean> submitRegistrationStep(PageFileIdentity identity,
      RecoveryFilePermission permission) {
    return submitRegistrationStep(identity, permission, false, false);
  }

  private Future<Boolean> submitRegistrationStep(PageFileIdentity identity,
      RecoveryFilePermission permission, boolean registerEmpty, boolean fullRestore) {
    return commitExecutor().submit(
        () -> registerResolvedPageFile(identity, permission, registerEmpty, fullRestore));
  }

  private boolean registerResolvedPageFile(PageFileIdentity identity,
      RecoveryFilePermission permission, boolean registerEmpty, boolean fullRestore)
      throws IOException, InterruptedException {
    final var internalId = identity.internalId();
    final var fileId = externalFileId(internalId);
    final var name = PageFileNames.layout28(identity);
    rejectHiddenFile(internalId);
    final var current = logicalFiles.live(internalId);
    final var existing = files.get(fileId);
    if (current != null) {
      if (!current.diskPresent()) {
        return resolvePendingPageFile(current, existing, permission) || registerEmpty;
      }
      if (existing == null) {
        throw new IOException("Missing registered page file " + name);
      }
      return registeredPageFileExists(existing, name, permission);
    }
    if (nonDurableRegistrySaveIncomplete && permission == RecoveryFilePermission.RESTORE
        && !nonDurableFileIds.contains(internalId)) {
      // A failed save may list an unpublished identity. Repair before restore admits it.
      writeNonDurableRegistry();
    }
    if (existing != null && (fullRestore || !unpublishedFileIds.contains(internalId))) {
      throw new IOException("Cannot admit an unowned page-file handle " + name);
    }
    if (registerEmpty
        && !backingPageFileExists(storagePath.resolve(PageFileNames.layout28DiskName(identity)))) {
      if (existing != null) {
        throw new IOException("Missing backing file for unpublished page-file handle " + name);
      }
      // Configuration supplies the identity. Admission does not create a WAL dependency.
      logicalFiles.register(name, internalId, nonDurableFileIds.contains(internalId), 0, 0, false);
      return true;
    }
    final var file = existing == null ? createFileHandle(name, internalId) : existing;
    final var exists = existing == null ? file.exists()
        : registeredPageFileExists(file, name, permission);
    if (!exists || fullRestore) {
      if (permission == RecoveryFilePermission.OPEN_ONLY) {
        return false;
      }
      // A dropped file can outlive a refused unlink. A full restore starts with no pages.
      if (fullRestore && exists
          && !Files.isRegularFile(storagePath.resolve(file.getName()), LinkOption.NOFOLLOW_LINKS)) {
        throw new IOException("Cannot empty a non-regular page file " + name);
      }
      // A complete creating WAL unit or an admitted restore entry authorizes creation.
      createFile(file, callFsync, fullRestore && !exists);
      if (fullRestore) {
        pageRetentionState.discardAfterRemoval(fileId, 0);
      }
      if (permission == RecoveryFilePermission.RESTORE && !startupReplayPreservation) {
        changedPageTracker.resetFile(internalId);
      }
    }
    final long allocated;
    final long written;
    try {
      if (existing == null && exists && !fullRestore) {
        openFile(storageName, file);
      }
      // A retained handle belongs to the container, which reopens it on acquisition.
      allocated = file.getFileSize() / pageSize;
      written = file.getUnderlyingFileSize() / pageSize;
      if (existing == null) {
        files.add(fileId, file);
      }
    } catch (IOException | InterruptedException | RuntimeException | Error failure) {
      if (files.get(fileId) == file) {
        unpublishedFileIds.add(internalId);
      } else {
        closeUnadmittedFile(file, failure);
      }
      throw failure;
    }
    // Readers cannot use the live row until its handle and both extents are available.
    logicalFiles.register(name, internalId, nonDurableFileIds.contains(internalId),
        allocated, written, true);
    unpublishedFileIds.remove(internalId);
    return true;
  }

  private static boolean registeredPageFileExists(File file, String name,
      RecoveryFilePermission permission) throws IOException {
    final var exists = file.exists();
    if (!exists && permission != RecoveryFilePermission.OPEN_ONLY) {
      // A missed probe cannot authorize creation on a registered handle.
      throw new IOException("Registered page file is not visible: " + name);
    }
    return exists;
  }

  private boolean resolvePendingPageFile(LogicalPageFileTable.State state, @Nullable File file,
      RecoveryFilePermission permission) throws IOException, InterruptedException {
    final int internalId = state.identity().internalId();
    final var failure = flushError;
    if (failure != null) {
      // The cache cannot finish pending materialization after a fatal flush failure.
      throw new IOException("Cannot resolve pending page file " + internalId, failure);
    }
    try {
      if (file != null && pendingCreationHandles.get(internalId) == state.extents()) {
        // Reserved space is not evidence of initialized pages.
        return true;
      }
      final var path = storagePath.resolve(PageFileNames.layout28DiskName(state.identity()));
      if (file != null || !Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
        throw new IOException("Cannot admit an unowned pending page file " + internalId);
      }
    } catch (RuntimeException unexpected) {
      throw new IOException("Cannot inspect pending page file " + internalId, unexpected);
    }
    if (permission == RecoveryFilePermission.OPEN_ONLY) {
      return false;
    }
    if (!logicalFiles.isCurrent(internalId, state.extents())) {
      throw new IOException("Obsolete pending page-file incarnation " + internalId);
    }
    if (state.nonDurable() && !savedNonDurableFileIds.contains(internalId)) {
      throw new IOException("Pending non-durable file lacks registry evidence " + internalId);
    }

    final var created = createFileHandle(PageFileNames.layout28(state.identity()), internalId);
    createFile(created, callFsync, true);
    admitRegistrationHandle(externalFileId(internalId), created);
    // Keep the live lifetime and its cached pages. The new file has no written pages.
    if (!logicalFiles.publishCompleted(internalId, state.extents(), 0)) {
      throw new IOException("Cannot publish pending page file " + internalId);
    }
    return true;
  }

  private static void closeUnadmittedFile(File file, Throwable failure) {
    try {
      if (file instanceof AsyncFile asyncFile) {
        asyncFile.closeAfterFailedCreate();
      } else {
        file.close();
      }
    } catch (IOException | RuntimeException | Error closeFailure) {
      if (closeFailure != failure) {
        failure.addSuppressed(closeFailure);
      }
    }
  }

  private java.util.Collection<Integer> liveFileIds() {
    return logicalFiles == null ? nameIdMap.values() : logicalFiles.liveIds();
  }

  private java.util.Collection<Integer> fileIdsIncludingHidden() {
    final var liveIds = liveFileIds();
    if (logicalFiles == null || logicalFiles.hiddenIds().isEmpty()) {
      return liveIds;
    }
    final var allIds = new ArrayList<>(liveIds);
    allIds.addAll(logicalFiles.hiddenIds());
    return allIds;
  }

  private boolean isHiddenFile(int internalId) {
    return logicalFiles != null && logicalFiles.hidden(internalId) != null;
  }

  // A commit drop is either hidden with retained disk state or finalized without it.
  private boolean isCommitDroppedFile(int internalId) {
    final var state = logicalFiles == null ? null : logicalFiles.state(internalId);
    return state != null && state.dropEndLsn() != null;
  }

  private void rejectCommitDroppedFile(int internalId) {
    if (isCommitDroppedFile(internalId)) {
      throw new StorageException(storageName, "File does not exist: " + internalId);
    }
  }

  private void rejectHiddenFile(int internalId) {
    if (isHiddenFile(internalId)) {
      throw new StorageException(storageName, "File does not exist: " + internalId);
    }
  }

  private final Random fileIdGen = new Random();

  /**
   * Path to the file which contains metadata for the files registered in storage.
   */
  private Path nameIdMapHolderPath;

  /**
   * Write cache id , which should be unique across all storages.
   */
  private final int id;

  /**
   * Pool of direct memory <code>ByteBuffer</code>s. We can not use them directly because they do
   * not have deallocator.
   */
  private final ByteBufferPool bufferPool;
  private final PageFramePool pageFramePool;

  private final String storageName;
  private final String doubleWriteLogFileName;

  private volatile ChecksumMode checksumMode;

  /**
   * Error thrown during data flush. Once error registered no more write operations are allowed.
   */
  private Throwable flushError;

  private final PageRetentionState pageRetentionState;

  // Close writes this flag once, and flush work reads it. Only a truncate that passed its final
  // check before close set the flag can complete. No truncate starts after that check sees it set.
  private volatile boolean deferDwlCleanup;

  /**
   * IV is used for AES encryption
   */
  private final byte[] iv;

  /**
   * Key is used for AES encryption
   */
  private final byte[] aesKey;

  private final int exclusiveWriteCacheMaxSize;

  private final boolean callFsync;

  private final int chunkSize;

  private final long pagesFlushInterval;
  private volatile boolean stopFlush;
  private boolean doubleWriteLogOpenAttempted;
  private volatile Future<?> flushFuture;

  /**
   * When {@code true}, the periodic flush task exits early at its entry guard
   * and does not re-arm itself in the finally block; foreground {@link #flush()}
   * is unaffected so production checkpoint paths keep working. Toggled only by
   * {@link #pauseBackgroundFlush()} / {@link #resumeBackgroundFlush()} —
   * intended for tests that need to read raw storage files without racing the
   * flusher (torn-page hazard).
   */
  private volatile boolean backgroundFlushPaused;

  private final ConcurrentHashMap<ExclusiveFlushTask, CountDownLatch> triggeredTasks =
      new ConcurrentHashMap<>();

  private final int shutdownTimeout;

  /**
   * Listeners which are called when exception in background data flush thread is happened.
   */
  private final List<WeakReference<BackgroundExceptionListener>> backgroundExceptionListeners =
      new CopyOnWriteArrayList<>();

  /**
   * Double write log which is used in write cache to prevent page tearing in case of server crash.
   */
  private final DoubleWriteLog doubleWriteLog;

  /**
   * Set of internal file IDs that are registered as non-durable. Non-durable files participate
   * in the normal page cache lifecycle but opt out of WAL logging, double-write log protection,
   * and fsync. Updated via clone-mutate-publish under {@link #filesLock} write lock; readers
   * access the volatile reference without locking for lock-free O(1) contains checks.
   */
  private volatile IntOpenHashSet nonDurableFileIds = new IntOpenHashSet();
  private boolean nonDurableRegistrySaveIncomplete;
  private volatile IntOpenHashSet savedNonDurableFileIds = new IntOpenHashSet();

  /**
   * When {@code true}, {@link #deleteFile(long)} skips the per-file
   * {@link #writeNonDurableRegistry()} call. Set during bulk recovery
   * ({@link #deleteNonDurableFilesOnRecovery}) to avoid redundant I/O —
   * the recovery method does a single batch registry write at the end.
   */
  private boolean suppressNonDurableRegistryPersist;

  private boolean closed;
  private final ExecutorService executor;

  private final boolean logFileDeletion;
  private final ChangedPageTracker changedPageTracker;

  public WOWCache(
      final int pageSize,
      final boolean logFileDeletion,
      final ByteBufferPool bufferPool,
      final WriteAheadLog writeAheadLog,
      final DoubleWriteLog doubleWriteLog,
      final long pagesFlushInterval,
      final int shutdownTimeout,
      final long exclusiveWriteCacheMaxSize,
      final Path storagePath,
      final String storageName,
      final ClosableLinkedContainer<Long, File> files,
      final int id, String doubleWriteLogFileName,
      final ChecksumMode checksumMode,
      final byte[] iv,
      final byte[] aesKey,
      final boolean callFsync,
      ExecutorService executor) {
    this(pageSize, logFileDeletion, bufferPool, writeAheadLog, doubleWriteLog, pagesFlushInterval,
        shutdownTimeout, exclusiveWriteCacheMaxSize, storagePath, storageName, files, id,
        doubleWriteLogFileName, checksumMode, iv, aesKey, callFsync, executor,
        new ChangedPageTracker());
  }

  /** Disk storage shares its selected tracker, loaded on existing open and fresh on creation. */
  public WOWCache(
      final int pageSize,
      final boolean logFileDeletion,
      final ByteBufferPool bufferPool,
      final WriteAheadLog writeAheadLog,
      final DoubleWriteLog doubleWriteLog,
      final long pagesFlushInterval,
      final int shutdownTimeout,
      final long exclusiveWriteCacheMaxSize,
      final Path storagePath,
      final String storageName,
      final ClosableLinkedContainer<Long, File> files,
      final int id, String doubleWriteLogFileName,
      final ChecksumMode checksumMode,
      final byte[] iv,
      final byte[] aesKey,
      final boolean callFsync,
      ExecutorService executor,
      ChangedPageTracker changedPageTracker) {
    this(pageSize, logFileDeletion, bufferPool, writeAheadLog, doubleWriteLog, pagesFlushInterval,
        shutdownTimeout, exclusiveWriteCacheMaxSize, storagePath, storageName, files, id,
        doubleWriteLogFileName, checksumMode, iv, aesKey, callFsync, executor, changedPageTracker,
        (Integer) GlobalConfiguration.STORAGE_DOUBLE_WRITE_LOG_SYNCHRONIZATION_LIMIT.getDefValue());
  }

  /** The retention limit belongs to this storage, independently of other caches. */
  public WOWCache(
      final int pageSize,
      final boolean logFileDeletion,
      final ByteBufferPool bufferPool,
      final WriteAheadLog writeAheadLog,
      final DoubleWriteLog doubleWriteLog,
      final long pagesFlushInterval,
      final int shutdownTimeout,
      final long exclusiveWriteCacheMaxSize,
      final Path storagePath,
      final String storageName,
      final ClosableLinkedContainer<Long, File> files,
      final int id, String doubleWriteLogFileName,
      final ChecksumMode checksumMode,
      final byte[] iv,
      final byte[] aesKey,
      final boolean callFsync,
      ExecutorService executor,
      ChangedPageTracker changedPageTracker,
      final int synchronizationLimit) {
    this(pageSize, logFileDeletion, bufferPool, writeAheadLog, doubleWriteLog, pagesFlushInterval,
        shutdownTimeout, exclusiveWriteCacheMaxSize, storagePath, storageName, files, id,
        doubleWriteLogFileName, checksumMode, iv, aesKey, callFsync, executor, changedPageTracker,
        synchronizationLimit, null, null, null);
  }

  /** Binds disk layout and recovery retention before publishing the first background task. */
  public WOWCache(
      final int pageSize,
      final boolean logFileDeletion,
      final ByteBufferPool bufferPool,
      final WriteAheadLog writeAheadLog,
      final DoubleWriteLog doubleWriteLog,
      final long pagesFlushInterval,
      final int shutdownTimeout,
      final long exclusiveWriteCacheMaxSize,
      final Path storagePath,
      final String storageName,
      final ClosableLinkedContainer<Long, File> files,
      final int id, String doubleWriteLogFileName,
      final ChecksumMode checksumMode,
      final byte[] iv,
      final byte[] aesKey,
      final boolean callFsync,
      ExecutorService executor,
      ChangedPageTracker changedPageTracker,
      final int synchronizationLimit,
      @Nullable StorageFormat diskFormat,
      @Nullable BooleanSupplier requiredForceFailed,
      @Nullable java.util.function.Consumer<PeriodicFlushTask> beforeFirstSubmission) {
    // Reject invalid settings before this cache can schedule any periodic work.
    this.pageRetentionState = new PageRetentionState(
        () -> ((ScheduledThreadPoolExecutorWithLogging) commitExecutor())
            .isExecutingOnCurrentThread(),
        synchronizationLimit);
    this.changedPageTracker = java.util.Objects.requireNonNull(changedPageTracker);
    this.logFileDeletion = logFileDeletion;
    this.doubleWriteLogFileName = doubleWriteLogFileName;
    if (aesKey != null && aesKey.length != 16 && aesKey.length != 24 && aesKey.length != 32) {
      throw new InvalidStorageEncryptionKeyException(storageName,
          "Invalid length of the encryption key, provided size is " + aesKey.length);
    }

    if (aesKey != null && iv == null) {
      throw new InvalidStorageEncryptionKeyException(storageName, "IV can not be null");
    }

    this.shutdownTimeout = shutdownTimeout;
    this.pagesFlushInterval = pagesFlushInterval;
    this.iv = iv;
    this.aesKey = aesKey;
    this.callFsync = callFsync;

    filesLock.acquireWriteLock();
    try {
      this.closed = true;

      this.id = id;
      this.files = files;
      this.chunkSize = CHUNK_SIZE / pageSize;

      this.pageSize = pageSize;
      this.writeAheadLog = writeAheadLog;
      this.bufferPool = bufferPool;
      this.pageFramePool = bufferPool.pageFramePool();

      this.checksumMode = checksumMode;
      this.exclusiveWriteCacheMaxSize = normalizeMemory(exclusiveWriteCacheMaxSize, pageSize);

      this.storagePath = storagePath;
      try {
        this.fileStore = Files.getFileStore(this.storagePath);
      } catch (final IOException e) {
        throw BaseException.wrapException(
            new StorageException(storageName, "Error during retrieving of file store"), e,
            storageName);
      }

      this.storageName = storageName;

      this.doubleWriteLog = doubleWriteLog;
      this.diskFormat = diskFormat;
      // The first scheduled task must see the selected registration mode.
      initializeLogicalFiles(diskFormat, requiredForceFailed);

      if (pagesFlushInterval > 0) {
        var task = new PeriodicFlushTask(this);
        if (beforeFirstSubmission != null) {
          beforeFirstSubmission.accept(task);
        }
        flushFuture = commitExecutor().schedule(task, pagesFlushInterval, TimeUnit.MILLISECONDS);
      }
      this.executor = executor;
    } finally {
      filesLock.releaseWriteLock();
    }
  }

  /**
   * Loads files already registered in storage. Has to be called before usage of this cache
   */
  public void loadRegisteredFiles() throws IOException, java.lang.InterruptedException {
    filesLock.acquireWriteLock();
    try {
      registrationLoadAttempted = true;
      if (logicalFiles == null) {
        initNameIdMapping();
      } else {
        Files.createDirectories(storagePath);
        nonDurableFileIds = readNonDurableRegistry();
        savedNonDurableFileIds = nonDurableFileIds;
      }

      doubleWriteLogOpenAttempted = true;
      doubleWriteLog.open(storageName, doubleWriteLogFileName, storagePath, pageSize);

      closed = false;
    } finally {
      filesLock.releaseWriteLock();
    }
  }

  /**
   * Adds listener which is triggered if exception is cast inside background flush data thread.
   *
   * @param listener Listener to trigger
   */
  @Override
  public void addBackgroundExceptionListener(final BackgroundExceptionListener listener) {
    backgroundExceptionListeners.add(new WeakReference<>(listener));
  }

  /**
   * Removes listener which is triggered if exception is cast inside background flush data thread.
   *
   * @param listener Listener to remove
   */
  @Override
  public void removeBackgroundExceptionListener(final BackgroundExceptionListener listener) {
    final List<WeakReference<BackgroundExceptionListener>> itemsToRemove = new ArrayList<>(1);

    for (final var ref : backgroundExceptionListeners) {
      final var l = ref.get();
      if (l != null && l.equals(listener)) {
        itemsToRemove.add(ref);
      }
    }

    backgroundExceptionListeners.removeAll(itemsToRemove);
  }

  /**
   * Fires event about exception is thrown in data flush thread
   */
  private void fireBackgroundDataFlushExceptionEvent(final Throwable e) {
    for (final var ref : backgroundExceptionListeners) {
      final var listener = ref.get();
      if (listener != null) {
        if (logicalFiles == null) {
          listener.onException(e);
        } else {
          try {
            listener.onException(e);
          } catch (Throwable notificationFailure) {
            LogManager.instance().error(this, "Background flush listener failed",
                notificationFailure);
          }
        }
      }
    }
  }

  private void latchLogicalFlushError(Throwable failure) {
    if (flushError == null) {
      flushError = failure;
      fireBackgroundDataFlushExceptionEvent(failure);
    }
  }

  private static int normalizeMemory(final long maxSize, final int pageSize) {
    final var tmpMaxSize = maxSize / pageSize;
    if (tmpMaxSize >= Integer.MAX_VALUE) {
      return Integer.MAX_VALUE;
    } else {
      return (int) tmpMaxSize;
    }
  }

  /**
   * Directory which contains all files managed by write cache.
   *
   * @return Directory which contains all files managed by write cache or <code>null</code> in case
   * of in memory database.
   */
  @Override
  public Path getRootDirectory() {
    return storagePath;
  }

  /**
   * @inheritDoc
   */
  @Override
  public void addPageIsBrokenListener(final PageIsBrokenListener listener) {
    pageIsBrokenListeners.add(new WeakReference<>(listener));
  }

  /**
   * @inheritDoc
   */
  @Override
  public void removePageIsBrokenListener(final PageIsBrokenListener listener) {
    final List<WeakReference<PageIsBrokenListener>> itemsToRemove = new ArrayList<>(1);

    for (final var ref : pageIsBrokenListeners) {
      final var pageIsBrokenListener = ref.get();

      if (pageIsBrokenListener == null || pageIsBrokenListener.equals(listener)) {
        itemsToRemove.add(ref);
      }
    }

    pageIsBrokenListeners.removeAll(itemsToRemove);
  }

  private void callPageIsBrokenListeners(final String fileName, final long pageIndex) {
    for (final var pageIsBrokenListenerWeakReference : pageIsBrokenListeners) {
      final var listener = pageIsBrokenListenerWeakReference.get();
      if (listener != null) {
        try {
          listener.pageIsBroken(fileName, pageIndex);
        } catch (final Exception e) {
          LogManager.instance()
              .error(
                  this,
                  "Error during notification of page is broken for storage " + storageName,
                  e);
        }
      }
    }
  }

  @Override
  public long bookFileId(final String fileName) {
    filesLock.acquireWriteLock();
    try {
      checkForClose();

      if (logicalFiles != null) {
        // Name-only booking takes the id from the canonical name.
        // It reuses RESERVED or DELETED ids.
        // The supplied-id overload refuses both unless reconstructAuxiliary is true.
        // That flag also limits booking to rebuildable auxiliary roles.
        // Delegating to that overload would change this method's behavior.
        var identity = PageFileNames.parseLayout28(fileName).orElseThrow(
            () -> new StorageException(storageName,
                "Not a canonical layout 31 logical name: " + fileName));
        int internalId = identity.internalId();
        rejectHiddenFile(internalId);
        if (logicalFiles.live(internalId) != null
            || files.get(composeFileId(id, internalId)) != null
            || backingFileMayExist(fileName, internalId)) {
          throw new StorageException(storageName,
              "File " + fileName + " has already been added or its backing path exists");
        }
        if (!logicalFiles.reserved(internalId)) {
          logicalFiles.reserve(fileName, internalId);
        }
        return composeFileId(id, internalId);
      }
      final var fileId = nameIdMap.get(fileName);
      if (fileId != null) {
        if (fileId < 0) {
          return composeFileId(id, -fileId);
        } else {
          throw new StorageException(storageName,
              "File " + fileName + " has already been added to the storage");
        }
      }
      while (true) {
        final var nextId = fileIdGen.nextInt(Integer.MAX_VALUE - 1) + 1;
        if (!idNameMap.containsKey(nextId) && !idNameMap.containsKey(-nextId)) {
          nameIdMap.put(fileName, -nextId);
          idNameMap.put(-nextId, fileName);
          return composeFileId(id, nextId);
        }
      }
    } finally {
      filesLock.releaseWriteLock();
    }
  }

  @Override
  public long bookFileId(String fileName, long fileId, boolean reconstructAuxiliary) {
    final int intId = extractFileId(fileId);
    if (intId <= 0) {
      throw new IllegalArgumentException("Internal file identifier must be positive");
    }
    if (logicalFiles != null) {
      validateLogicalRegistration(fileName, intId);
    }
    if (reconstructAuxiliary) {
      validateAuxiliaryReconstruction(fileName, storageName);
    }
    filesLock.acquireWriteLock();
    try {
      checkForClose();
      if (logicalFiles != null) {
        rejectHiddenFile(intId);
        if (logicalFiles.live(intId) != null
            || (!reconstructAuxiliary
                && (logicalFiles.reserved(intId) || logicalFiles.deleted(intId)))
            || files.get(composeFileId(id, intId)) != null
            || backingFileMayExist(fileName, intId)) {
          throw new StorageException(storageName,
              "Conflicting registration or backing file for " + fileName + " and id " + intId);
        }
        if (!logicalFiles.reserved(intId)) {
          logicalFiles.reserve(fileName, intId);
        }
        return composeFileId(id, intId);
      }
      final var registered = nameIdMap.get(fileName);
      final var liveName = idNameMap.get(intId);
      final var bookedOrDeletedName = idNameMap.get(-intId);
      final boolean nameRegisteredWithOtherState =
          registered != null && (!reconstructAuxiliary || registered != -intId);
      final boolean liveRegistrationExists = liveName != null;
      final boolean idBookedOrDeletedUnderOtherName =
          bookedOrDeletedName != null && !bookedOrDeletedName.equals(fileName);
      // Keep scans and disk path construction after the cheap conflict checks.
      if (nameRegisteredWithOtherState || liveRegistrationExists || idBookedOrDeletedUnderOtherName
          || hasOtherAliasForId(fileName, intId) || files.get(composeFileId(id, intId)) != null
          || backingFileMayExist(fileName, intId)) {
        throw new StorageException(storageName,
            "Conflicting registration or backing file for " + fileName + " and id " + intId);
      }
      nameIdMap.put(fileName, -intId);
      idNameMap.put(-intId, fileName);
      return composeFileId(id, intId);
    } finally {
      filesLock.releaseWriteLock();
    }
  }

  @Override
  public FileBooking bookFileIdWithOwnership(String name, Long suppliedId,
      boolean reconstructAuxiliary) {
    if (!usesLogicalPageFiles()) {
      return WriteCache.super.bookFileIdWithOwnership(name, suppliedId, reconstructAuxiliary);
    }
    filesLock.acquireWriteLock();
    try {
      int internalId = PageFileNames.parseLayout28(name).orElseThrow(
          () -> new StorageException(storageName,
              "Not a canonical layout 31 logical name: " + name))
          .internalId();
      var previous = logicalFiles.reservation(internalId);
      long booked = suppliedId == null ? bookFileId(name)
          : bookFileId(name, suppliedId, reconstructAuxiliary);
      var owned = previous == null ? logicalFiles.reservation(internalId) : null;
      return new FileBooking(booked, () -> {
        if (owned != null) {
          filesLock.acquireWriteLock();
          try {
            logicalFiles.releaseReservation(internalId, owned);
          } finally {
            filesLock.releaseWriteLock();
          }
        }
      });
    } finally {
      filesLock.releaseWriteLock();
    }
  }

  private boolean hasOtherAliasForId(String fileName, int intId) {
    // Older registries can contain several negative aliases for one id.
    for (final var entry : nameIdMap.entrySet()) {
      if (Math.abs(entry.getValue()) == intId && !entry.getKey().equals(fileName)) {
        return true;
      }
    }
    return false;
  }

  private boolean backingFileMayExist(String fileName, int intId) {
    // An indeterminate disk probe must also prevent booking.
    final var path = storagePath.resolve(createInternalFileName(fileName, intId));
    return logicalFiles == null ? !Files.notExists(path)
        : !Files.notExists(path, LinkOption.NOFOLLOW_LINKS);
  }

  @Override
  public Integer registeredFileId(String fileName) {
    filesLock.acquireReadLock();
    try {
      checkForClose();
      if (logicalFiles != null) {
        var identity = PageFileNames.parseLayout28(fileName).orElse(null);
        if (identity == null) {
          return null;
        }
        int internalId = identity.internalId();
        if (logicalFiles.live(internalId) != null) {
          return internalId;
        }
        return logicalFiles.reserved(internalId) || logicalFiles.deleted(internalId)
            ? -internalId : null;
      }
      return nameIdMap.get(fileName);
    } finally {
      filesLock.releaseReadLock();
    }
  }

  /**
   * @inheritDoc
   */
  @Override
  public int pageSize() {
    return pageSize;
  }

  /**
   * The caller holds an applied atomic operation or storage state write exclusion throughout.
   * Backup cannot publish trusted history while adoption releases and retakes inventory exclusion.
   */
  @Override
  public long loadFile(final String fileName) throws IOException {
    if (logicalFiles != null) {
      filesLock.acquireReadLock();
      try {
        checkForClose();
        final var internalId = logicalFiles.fileId(fileName);
        if (internalId == null) {
          throw new StorageException(storageName, "File does not exist: " + fileName);
        }
        return requireOpenRegisteredFile(fileName, internalId);
      } finally {
        filesLock.releaseReadLock();
      }
    }
    filesLock.acquireWriteLock();
    try {
      checkForClose();
      var fileId = nameIdMap.get(fileName);
      if (fileId != null && fileId >= 0) {
        return requireOpenRegisteredFile(fileName, fileId);
      }
      // Detection is state-free. Choose the ID and remove any tombstone only after fallback.
    } finally {
      filesLock.releaseWriteLock();
    }

    changedPageTracker.durableDistrust(storagePath.resolve(ChangedPageTrackerFile.FILE_NAME));

    filesLock.acquireWriteLock();
    try {
      checkForClose();

      var fileId = nameIdMap.get(fileName);

      // check that file is already registered
      if (!(fileId == null || fileId < 0)) {
        return requireOpenRegisteredFile(fileName, fileId);
      }

      if (fileId == null) {
        while (true) {
          final var nextId = fileIdGen.nextInt(Integer.MAX_VALUE - 1) + 1;
          if (!idNameMap.containsKey(nextId) && !idNameMap.containsKey(-nextId)) {
            fileId = nextId;
            break;
          }
        }
      } else {
        idNameMap.remove(fileId);
        fileId = -fileId;
      }

      final var fileClassic = createFileInstance(fileName, fileId);

      if (!fileClassic.exists()) {
        throw new StorageException(storageName,
            "File with name " + fileName + " does not exist in storage " + storageName);
      } else {
        // REGISTER THE FILE
        LogManager.instance()
            .debug(
                this,
                "File '"
                    + fileName
                    + "' is not registered in 'file name - id' map, but exists in file system."
                    + " Registering it",
                logger);

        openFile(storageName, fileClassic);
        if (callFsync) {
          // Adoption registers an existing file. Defer its force to the next data-file sync.
          fileClassic.markForSynchronization();
        }

        final var externalId = composeFileId(id, fileId);
        files.add(externalId, fileClassic);

        nameIdMap.put(fileName, fileId);
        idNameMap.put(fileId, fileName);

        writeNameIdEntry(new NameFileIdEntry(fileName, fileId, fileClassic.getName()), true);

        return externalId;
      }
    } catch (final java.lang.InterruptedException e) {
      throw BaseException.wrapException(
          new StorageException(storageName, "Load file was interrupted"), e, storageName);
    } finally {
      filesLock.releaseWriteLock();
    }
  }

  private long requireOpenRegisteredFile(String fileName, int fileId) {
    final var externalId = composeFileId(id, fileId);
    if (logicalFiles != null) {
      LogicalPageFileTable.resolve(fileName, fileId);
      if (!logicalFiles.live(fileId).diskPresent()) {
        return externalId;
      }
      final var file = files.get(externalId);
      if (file == null || !file.exists()) {
        throw new StorageException(storageName, "File is missing: " + fileName);
      }
      return externalId;
    }
    if (files.get(externalId) == null) {
      throw new StorageException(storageName,
          "File with given name " + fileName + " only partially registered in storage");
    }
    return externalId;
  }

  @Override
  public long addFile(final String fileName) throws IOException {
    if (logicalFiles != null) {
      var identity = PageFileNames.parseLayout28(fileName).orElseThrow(
          () -> new StorageException(storageName,
              "Not a canonical layout 31 logical name: " + fileName));
      return addFile(fileName, identity.internalId());
    }
    filesLock.acquireWriteLock();
    try {
      checkForClose();

      var fileId = nameIdMap.get(fileName);
      final File fileClassic;

      if (fileId != null && fileId >= 0) {
        throw new StorageException(storageName,
            "File with name " + fileName + " already exists in storage " + storageName);
      }

      if (fileId == null) {
        while (true) {
          final var nextId = fileIdGen.nextInt(Integer.MAX_VALUE - 1) + 1;
          if (!idNameMap.containsKey(nextId) && !idNameMap.containsKey(-nextId)) {
            fileId = nextId;
            break;
          }
        }
      } else {
        idNameMap.remove(fileId);
        fileId = -fileId;
      }

      final var externalId = composeFileId(id, fileId);
      discardRetainedContents(externalId, 0);
      fileClassic = createFileInstance(fileName, fileId);
      createFile(fileClassic, callFsync);
      if (!startupReplayPreservation) {
        changedPageTracker.resetFile(fileId);
      }

      files.add(externalId, fileClassic);

      nameIdMap.put(fileName, fileId);
      idNameMap.put(fileId, fileName);

      writeNameIdEntry(new NameFileIdEntry(fileName, fileId, fileClassic.getName()), true);

      return externalId;
    } catch (final java.lang.InterruptedException e) {
      throw BaseException.wrapException(
          new StorageException(storageName, "File add was interrupted"), e, storageName);
    } finally {
      filesLock.releaseWriteLock();
    }
  }

  @Override
  public long fileIdByName(final String fileName) {
    final var intId = logicalFiles == null ? nameIdMap.get(fileName)
        : logicalFiles.fileId(fileName);

    if (intId == null || intId < 0) {
      return -1;
    }

    return composeFileId(id, intId);
  }

  @Override
  public int internalFileId(final long fileId) {
    return extractFileId(fileId);
  }

  @Override
  public long externalFileId(final int fileId) {
    return composeFileId(id, fileId);
  }

  @Override
  public Long getMinimalNotFlushedSegment() {
    final var future = commitExecutor().submit(new FindMinDirtySegment(this));
    try {
      return future.get();
    } catch (final Exception e) {
      throw new IllegalStateException(e);
    }
  }

  @Override
  public void updateDirtyPagesTable(
      final CachePointer pointer, final LogSequenceNumber startLSN) {
    final var fileId = pointer.getFileId();
    final var intFileId = internalFileId(fileId);

    if (logicalFiles != null) {
      requireLivePageFileForUpdate(intFileId);
    }
    // Non-durable pages must never enter the dirtyPages table — they have no WAL records,
    // so tracking them would block WAL segment truncation for segments with no durable data.
    if (nonDurableFileIds.contains(intFileId)) {
      return;
    }

    final long pageIndex = pointer.getPageIndex();

    // Commit-time cache application runs before AtomicOperationsManager ends its freezer entry.
    // TRANSIENT_QUIESCE therefore waits for this mark, not just for the page exclusive lock.
    // Recovery and restore use lifecycle exclusion instead. Mark again even if still dirty.
    final var pageKey = new PageKey(intFileId, pageIndex);

    LogSequenceNumber dirtyLSN;
    if (startLSN != null) {
      dirtyLSN = startLSN;
    } else {
      dirtyLSN = writeAheadLog.end();
    }

    if (dirtyLSN == null) {
      dirtyLSN = new LogSequenceNumber(0, 0);
    }

    changedPageTracker.mark(intFileId, pageIndex);
    dirtyPages.merge(
        pageKey,
        dirtyLSN,
        (current, incoming) -> current.compareTo(incoming) <= 0 ? current : incoming);
  }

  @Override
  public void create() {
  }

  @Override
  public void open() {
  }

  @Override
  public long addFile(final String fileName, long fileId) throws IOException {
    return addFile(fileName, fileId, false);
  }

  @Override
  public long addFile(final String fileName, long fileId, final boolean nonDurable)
      throws IOException {
    return addFile(fileName, fileId, nonDurable, null);
  }

  @Override
  public long addFile(String fileName, long fileId, boolean nonDurable,
      LogSequenceNumber creationLsn) throws IOException {
    filesLock.acquireWriteLock();
    try {
      checkForClose();

      File fileClassic;

      final var existingFileId = logicalFiles == null ? nameIdMap.get(fileName) : null;

      final var intId = extractFileId(fileId);
      // Replay preservation suppresses tracker clearing, not file-ID validation.
      if (intId <= 0) {
        throw new IllegalArgumentException("Internal file identifier must be positive");
      }

      if (logicalFiles != null) {
        validateLogicalRegistration(fileName, intId);
        return registerPendingFile(fileName, intId, nonDurable, creationLsn);
      }
      if (existingFileId != null && existingFileId >= 0) {
        if (existingFileId == intId) {
          throw new StorageException(storageName,
              "File with name '" + fileName + "'' already exists in storage '" + storageName + "'");
        } else {
          throw new StorageException(storageName,
              "File with given name '"
                  + fileName
                  + "' already exists but has different id "
                  + existingFileId
                  + " vs. proposed "
                  + fileId);
        }
      }

      fileId = composeFileId(id, intId);
      fileClassic = files.get(fileId);

      if (fileClassic != null) {
        if (!fileClassic.getName().equals(createInternalFileName(fileName, intId))) {
          throw new StorageException(storageName,
              "File with given id exists but has different name "
                  + fileClassic.getName()
                  + " vs. proposed "
                  + fileName);
        }

        fileClassic.shrink(0);
        discardRetainedContents(fileId, 0);

        if (callFsync) {
          fileClassic.synch();
        }
      } else {
        discardRetainedContents(fileId, 0);
        fileClassic = createFileInstance(fileName, intId);
        createFile(fileClassic, callFsync);

        files.add(fileId, fileClassic);
      }

      // File events run under the caller's component writer exclusion, or storage lifecycle
      // exclusion during recovery/restore. filesLock orders inventory, not lock-free marks.
      // Empty-file creation during startup keeps both generations and their existing trust.
      if (!startupReplayPreservation) {
        changedPageTracker.resetFile(intId);
      }
      idNameMap.remove(-intId);

      nameIdMap.put(fileName, intId);
      idNameMap.put(intId, fileName);

      writeNameIdEntry(new NameFileIdEntry(fileName, intId, fileClassic.getName()), true);

      if (nonDurable) {
        final var updated = new IntOpenHashSet(nonDurableFileIds);
        updated.add(intId);
        nonDurableFileIds = updated;
        writeNonDurableRegistry();
      }

      return fileId;
    } catch (final java.lang.InterruptedException e) {
      throw BaseException.wrapException(
          new StorageException(storageName, "File add was interrupted"), e, storageName);
    } finally {
      filesLock.releaseWriteLock();
    }
  }

  @Override
  public boolean isNonDurable(final long fileId) {
    final var intId = extractFileId(fileId);
    return nonDurableFileIds.contains(intId);
  }

  private void validateLogicalRegistration(String name, int internalId) {
    try {
      LogicalPageFileTable.resolve(name, internalId);
    } catch (IllegalArgumentException e) {
      throw BaseException.wrapException(new StorageException(storageName,
          "Invalid layout 31 registration: " + name + " and id " + internalId), e, storageName);
    }
  }

  private static boolean backingPageFileExists(Path path) throws IOException {
    final BasicFileAttributes attributes;
    try {
      attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    } catch (NoSuchFileException absent) {
      return false;
    }
    if (attributes.isSymbolicLink()) {
      try {
        Files.readAttributes(path, BasicFileAttributes.class);
      } catch (NoSuchFileException danglingLink) {
        // A dangling link still occupies the path.
        throw new FileAlreadyExistsException(path.toString());
      }
    }
    return true;
  }

  // The caller holds filesLock for registration. The first changed-page write owns creation.
  private long registerPendingFile(String name, int internalId, boolean nonDurable,
      LogSequenceNumber creationLsn) throws IOException {
    rejectHiddenFile(internalId);
    long externalId = composeFileId(id, internalId);
    if (logicalFiles.live(internalId) != null || files.get(externalId) != null) {
      throw new StorageException(storageName, "File with name " + name + " already exists");
    }
    final var path = storagePath.resolve(createInternalFileName(name, internalId));
    if (backingPageFileExists(path)) {
      throw new StorageException(storageName, "Backing file already exists for " + name);
    }
    if (nonDurable) {
      final var candidate = new IntOpenHashSet(nonDurableFileIds);
      candidate.add(internalId);
      // A failed save must not classify this identity or let the writer see the file.
      writeNonDurableRegistry(candidate);
      nonDurableFileIds = candidate;
    } else if (nonDurableRegistrySaveIncomplete) {
      // Recovery must not discard a durable retry based on an unpublished registry candidate.
      writeNonDurableRegistry();
    }
    if (!startupReplayPreservation) {
      changedPageTracker.resetFile(internalId);
    }
    logicalFiles.register(name, internalId, nonDurableFileIds.contains(internalId),
        0, 0, false, creationLsn);
    return externalId;
  }

  @SuppressWarnings("CheckedExceptionNotThrown") // Interface contract declares IOException
  @Override
  public IntOpenHashSet deleteNonDurableFilesOnRecovery(
      final ReadCache readCache) throws IOException {
    // Snapshot the non-durable IDs under the lock, then release before calling
    // readCache.deleteFile() — which re-acquires filesLock internally via
    // WOWCache.deleteFile(). The lock is not reentrant.
    final IntOpenHashSet deletedIds;
    filesLock.acquireReadLock();
    try {
      final var currentSet = nonDurableFileIds;
      if (currentSet.isEmpty()) {
        return new IntOpenHashSet();
      }
      deletedIds = new IntOpenHashSet(currentSet);
    } finally {
      filesLock.releaseReadLock();
    }

    // Suppress per-file registry writes during bulk deletion — we do a single
    // batch write at the end to avoid redundant I/O (each writeNonDurableRegistry
    // rewrites the side files and may fsync).
    suppressNonDurableRegistryPersist = true;
    try {
      // Delete each non-durable file from both caches (lock-free iteration over snapshot)
      for (final var intIterator = deletedIds.iterator(); intIterator.hasNext();) {
        final var intId = intIterator.nextInt();
        final var externalId = composeFileId(id, intId);

        try {
          // readCache.deleteFile() clears read cache pages and delegates to
          // writeCache.deleteFile() which handles disk deletion, file registration cleanup,
          // and non-durable registry removal under filesLock.
          readCache.deleteFile(externalId, this);
        } catch (final Exception e) {
          // Keep the ID in deletedIds so WAL replay skips records for this file.
          // Non-durable pages were never WAL-logged, so replaying records on top of
          // stale non-durable data would produce silent corruption. The side file
          // still contains this ID — the next recovery retries the physical deletion.
          logger.error(
              "Failed to delete non-durable file with internal ID {} during crash recovery,"
                  + " continuing. WAL replay will skip records for this file.",
              intId,
              e);
        }
      }
    } finally {
      suppressNonDurableRegistryPersist = false;
    }

    // Persist the updated registry under the write lock. If all deletions succeeded,
    // nonDurableFileIds is already empty (each deleteFile call removed the ID) and
    // writeNonDurableRegistry() deletes the side files. If some failed, it persists
    // only the remaining IDs so the next recovery can retry them.
    // Wrapped in try-catch: the critical work (file deletion) is already done and
    // deletedIds must be returned so WAL replay can skip the correct records.
    filesLock.acquireWriteLock();
    try {
      writeNonDurableRegistry();
    } catch (final IOException e) {
      logger.error(
          "Failed to persist non-durable registry after crash recovery deletion,"
              + " stale side files may remain",
          e);
    } finally {
      filesLock.releaseWriteLock();
    }

    return deletedIds;
  }

  @Override
  public boolean checkLowDiskSpace() throws IOException {
    final var freeSpace = fileStore.getUsableSpace();
    return freeSpace < freeSpaceLimit;
  }

  @Override
  public void syncDataFiles() throws IOException {
    filesLock.acquireReadLock();
    try {
      checkForClose();

      doubleWriteLog.startCheckpoint();
      try {
        for (final var intId : liveFileIds()) {
          if (intId < 0) {
            continue;
          }

          // Non-durable files do not need fsync — their data is discarded on crash,
          // so forcing it to stable storage would be unnecessary write amplification.
          if (nonDurableFileIds.contains(intId)) {
            continue;
          }

          if (callFsync && (logicalFiles == null || logicalFiles.live(intId).diskPresent())) {
            final var fileId = composeFileId(id, intId);
            final var entry = files.acquire(fileId);
            try {
              final var fileClassic = entry.get();
              fileClassic.synch();
            } finally {
              files.release(entry);
            }
          }
        }

        writeAheadLog.flush();
      } finally {
        doubleWriteLog.endCheckpoint();
      }
    } catch (final java.lang.InterruptedException e) {
      throw BaseException.wrapException(
          new StorageException(storageName, "Fuzzy checkpoint was interrupted"),
          e, storageName);
    } finally {
      filesLock.releaseReadLock();
    }
  }

  /**
   * Forces durable data files in an ordered checkpoint step of layout 31. The caller has fixed
   * the write-ahead log (WAL) cut limit and confirmed the forced position.
   *
   * <p>Forces only when file synchronization is enabled. A new file without published disk
   * presence keeps its creating transaction in the WAL. The writer forces a hidden file unless
   * the confirmed position already covers its drop.
   *
   * <p>A file synchronization can throw {@link CheckpointDataForceException}. A cache or
   * handle acquisition failure, rejected submission, or interrupted task wait does not use
   * this wrapper.
   *
   * @param rotateDwl true to bracket a partial checkpoint or WAL cleanup with a double-write
   *     log checkpoint. The full flush passes false.
   * @param confirmedWalPosition forced WAL position confirmed by this checkpoint
   * @param forceFailureRecorder records a failed required force before any guard unwinds
   */
  public void syncCheckpointDataFiles(final boolean rotateDwl,
      final LogSequenceNumber confirmedWalPosition,
      Consumer<Throwable> forceFailureRecorder) throws IOException {
    filesLock.acquireReadLock();
    try {
      checkCheckpointCacheOpen();

      if (rotateDwl) {
        doubleWriteLog.startCheckpoint();
      }
      try {
        if (callFsync) {
          forceLiveCheckpointDataFiles(forceFailureRecorder);
          // Hide callers hold the write lock until their task finishes. Under this read lock,
          // the writer can only remove hidden IDs. An empty set stays empty for this pass.
          if (!logicalFiles.hiddenIds().isEmpty()) {
            forceHiddenCheckpointDataFiles(confirmedWalPosition, forceFailureRecorder);
          }
        }
        checkCheckpointCacheOpen();
        if (Thread.currentThread().isInterrupted()) {
          throw new InterruptedException();
        }
      } finally {
        if (rotateDwl) {
          doubleWriteLog.endCheckpoint();
        }
      }
    } catch (final java.lang.InterruptedException e) {
      // No force failed. Restore the flag so that the caller of the step sees the interruption.
      Thread.currentThread().interrupt();
      throw BaseException.wrapException(
          new ThreadInterruptedException("Checkpoint data pass was interrupted"), e, storageName);
    } finally {
      filesLock.releaseReadLock();
    }
  }

  private void checkCheckpointCacheOpen() {
    checkForClose();
    if (stopFlush) {
      throw new StorageException(storageName, "Write cache flush has stopped");
    }
    if (deferDwlCleanup) {
      throw new StorageException(storageName, "Write cache close has begun");
    }
  }

  // The caller holds filesLock. Keep the live file selection equal to syncDataFiles().
  private void forceLiveCheckpointDataFiles(Consumer<Throwable> forceFailureRecorder)
      throws IOException, InterruptedException {
    for (final var intId : liveFileIds()) {
      if (intId < 0 || !logicalFiles.live(intId).diskPresent()
          || nonDurableFileIds.contains(intId)) {
        continue;
      }
      final var entry = files.acquire(externalFileId(intId));
      if (entry == null) {
        // A published file without a handle is not forced. The step must not release WAL.
        throw new StorageException(storageName,
            "Published data file " + intId + " has no handle for the checkpoint data pass");
      }
      try {
        forceCheckpointFile(intId, entry.get(), forceFailureRecorder);
      } finally {
        files.release(entry);
      }
    }
  }

  // The caller holds filesLock. Keep it until the writer finishes even if the wait is interrupted.
  private void forceHiddenCheckpointDataFiles(LogSequenceNumber confirmedWalPosition,
      Consumer<Throwable> forceFailureRecorder) throws IOException {
    FileLifecycleStep.requireCaller(commitExecutor());
    ExecutionException writerFailure = null;
    try (var step = new FileLifecycleStep(storageName, "Checkpoint hidden data pass")) {
      try {
        step.awaitCompletion(commitExecutor().submit(() -> {
          checkCheckpointCacheOpen();
          forceHiddenCheckpointDataFilesOnWriter(confirmedWalPosition, forceFailureRecorder);
          return null;
        }));
      } catch (ExecutionException failure) {
        writerFailure = failure;
      }
    }
    if (writerFailure != null) {
      switch (writerFailure.getCause()) {
        case IOException io -> throw io;
        case RuntimeException runtime -> throw runtime;
        case Error error -> throw error;
        default -> throw FileLifecycleStep.fileWorkFailure(
            storageName, "Checkpoint hidden data pass", writerFailure);
      }
    }
  }

  // The writer owns both the hidden inventory and deferred deletion.
  private void forceHiddenCheckpointDataFilesOnWriter(LogSequenceNumber confirmedWalPosition,
      Consumer<Throwable> forceFailureRecorder) throws IOException, InterruptedException {
    for (var intId : logicalFiles.hiddenIds()) {
      var hidden = logicalFiles.hidden(intId);
      if (confirmedWalPosition.compareTo(hidden.dropEndLsn()) >= 0
          || nonDurableFileIds.contains(intId)) {
        continue;
      }
      var fileId = externalFileId(intId);
      var entry = files.acquire(fileId);
      if (entry == null) {
        // A hidden entry no longer carries the live file's publication state. Skip only if
        // there is no file to force. A pending-creation token can outlive the first page write.
        var path = storagePath.resolve(PageFileNames.layout28DiskName(hidden.identity()));
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
          continue;
        }
        throw new StorageException(storageName,
            "Hidden data file " + intId + " has no handle for the checkpoint data pass");
      }
      try {
        pageRetentionState.synchronizeOnFlushExecutor(Set.of(fileId),
            () -> forceCheckpointFile(intId, entry.get(), forceFailureRecorder));
      } finally {
        files.release(entry);
      }
    }
  }

  private static void forceCheckpointFile(int intId, File file,
      Consumer<Throwable> forceFailureRecorder) throws IOException {
    try {
      file.synch(forceFailureRecorder);
    } catch (RuntimeException forceFailure) {
      throw new CheckpointDataForceException(intId, forceFailure);
    }
  }

  /** A data file force failed in the ordered checkpoint data pass. */
  public static final class CheckpointDataForceException extends IOException {

    private CheckpointDataForceException(final int fileId, final RuntimeException cause) {
      super("Cannot force data file " + fileId + " in the checkpoint data pass", cause);
    }
  }

  public boolean callsFsync() {
    return callFsync;
  }

  @Override
  public void flushTillSegment(final long segmentId) {
    final var future = commitExecutor().submit(new FlushTillSegmentTask(this, segmentId));
    try {
      future.get();
    } catch (final Exception e) {
      throw DatabaseException.wrapException(
          new StorageException(storageName, "Error during data flush"), e, storageName);
    }
  }

  @Override
  public boolean exists(final String fileName) {
    filesLock.acquireReadLock();
    try {
      checkForClose();

      if (logicalFiles != null) {
        return logicalFiles.fileId(fileName) != null;
      }
      final var intId = nameIdMap.get(fileName);
      if (intId != null && intId >= 0) {
        final var fileClassic = files.get(externalFileId(intId));

        if (fileClassic == null) {
          return false;
        }
        return fileClassic.exists();
      }
      return false;
    } finally {
      filesLock.releaseReadLock();
    }
  }

  @Override
  public boolean physicalFileExists(long fileId) {
    filesLock.acquireReadLock();
    try {
      checkForClose();
      var intFileId = extractFileId(fileId);
      if (logicalFiles != null) {
        var state = logicalFiles.live(intFileId);
        return state != null && Files.exists(
            storagePath.resolve(PageFileNames.layout28DiskName(state.identity())));
      }
      var file = files.get(composeFileId(id, intFileId));
      return file != null && file.exists();
    } finally {
      filesLock.releaseReadLock();
    }
  }

  @Override
  public boolean exists(long fileId) {
    filesLock.acquireReadLock();
    try {
      checkForClose();

      final var intId = extractFileId(fileId);
      if (logicalFiles != null) {
        return logicalFiles.live(intId) != null;
      }
      fileId = composeFileId(id, intId);

      final var file = files.get(fileId);
      if (file == null) {
        return false;
      }
      return file.exists();
    } finally {
      filesLock.releaseReadLock();
    }
  }

  /**
   * Begins startup-replay preservation of active and sealed marks and trust for empty-file
   * creation and file removal. Only registration of unknown existing content revokes memory trust.
   * One lifecycle owner must exclude writers, backup and cuts, and pair a successful begin with
   * {@link #endStartupReplayPreservation()} in finally. Nested or repeated begin throws without
   * changing the active interval. The owner performs any durable distrust outside filesLock before
   * a cut or admission.
   */
  public void beginStartupReplayPreservation() {
    filesLock.acquireWriteLock();
    try {
      if (startupReplayPreservation) {
        throw new IllegalStateException("Startup-replay preservation is already active");
      }
      startupReplayPreservation = true;
    } finally {
      filesLock.releaseWriteLock();
    }
  }

  /** Ends startup-replay preservation. Repeated end is harmless under the single-owner contract. */
  public void endStartupReplayPreservation() {
    filesLock.acquireWriteLock();
    try {
      startupReplayPreservation = false;
    } finally {
      filesLock.releaseWriteLock();
    }
  }

  @Override
  public void setRecoveryPageContext(RecoveryPageContext context) {
    if (context == null) {
      recoveryPageContext.remove();
    } else {
      recoveryPageContext.set(context);
    }
  }

  @Override
  public void restoreModeOn() throws IOException {
    filesLock.acquireWriteLock();
    try {
      checkForClose();

      doubleWriteLog.restoreModeOn();
    } finally {
      filesLock.releaseWriteLock();
    }
  }

  @Override
  public void restoreModeOff() {
    filesLock.acquireWriteLock();
    try {
      checkForClose();

      doubleWriteLog.restoreModeOff();
    } finally {
      filesLock.releaseWriteLock();
    }
  }

  @Override
  public void checkCacheOverflow() throws java.lang.InterruptedException {
    while (exclusiveWriteCacheSize.get() > exclusiveWriteCacheMaxSize) {
      final var cacheBoundaryLatch = new CountDownLatch(1);
      final var completionLatch = new CountDownLatch(1);
      final var exclusiveFlushTask =
          new ExclusiveFlushTask(this, cacheBoundaryLatch, completionLatch);

      triggeredTasks.put(exclusiveFlushTask, completionLatch);
      commitExecutor().submit(exclusiveFlushTask);

      cacheBoundaryLatch.await();
    }
  }

  @Override
  public void store(final long fileId, final long pageIndex, final CachePointer dataPointer) {
    final var intId = extractFileId(fileId);

    filesLock.acquireReadLock();
    try {
      checkForClose();

      if (logicalFiles != null) {
        final var state = requireLivePageFileForUpdate(intId);
        if (pageIndex < 0 || pageIndex >= state.logicalExtent()) {
          throw new IllegalArgumentException("Page is outside the logical extent " + pageIndex);
        }
      }
      final var pageKey = new PageKey(intId, pageIndex);

      final var groupLock = lockManager.acquireExclusiveLock(pageKey);
      try {
        final var pagePointer = writeCachePages.get(pageKey);

        if (pagePointer == null) {
          doPutInCache(dataPointer, pageKey);
        } else {
          assert pagePointer.equals(dataPointer);
        }

      } finally {
        groupLock.unlock();
      }

    } finally {
      filesLock.releaseReadLock();
    }
  }

  private void doPutInCache(final CachePointer dataPointer, final PageKey pageKey) {
    if (logicalFiles == null) {
      writeCachePages.put(pageKey, dataPointer);
    } else {
      final var coverageLock = cachedPageCoverage.acquireExclusiveLock(pageKey.fileId);
      try {
        writeCachePages.put(pageKey, dataPointer);
        cachedPageCoverage.add(pageKey.fileId, pageKey.pageIndex,
            logicalFiles.live(pageKey.fileId).extents());
      } finally {
        coverageLock.unlock();
      }
    }

    writeCacheSize.incrementAndGet();

    dataPointer.setWritersListener(this);
    dataPointer.incrementWritersReferrer();
  }

  @Override
  public RegistrationEvidence registrationEvidence() {
    filesLock.acquireReadLock();
    try {
      checkForClose();
      if (logicalFiles != null) {
        return new RegistrationEvidence(
            List.copyOf(logicalFiles.inventory().keySet()), logicalFiles.deletedFiles());
      }
      var positive = new ArrayList<String>();
      var negative = new ArrayList<String>();
      nameIdMap.forEach((name, fileId) -> {
        if (fileId > 0) {
          positive.add(name);
        } else if (fileId < 0) {
          negative.add(name);
        }
      });
      return new RegistrationEvidence(List.copyOf(positive), List.copyOf(negative));
    } finally {
      filesLock.releaseReadLock();
    }
  }

  @Override
  public List<String> deletedFiles() {
    filesLock.acquireReadLock();
    try {
      checkForClose();
      if (logicalFiles != null) {
        return logicalFiles.deletedFiles();
      }
      final var result = new ArrayList<String>();
      for (final var entry : nameIdMap.entrySet()) {
        if (entry.getValue() < 0) {
          result.add(entry.getKey());
        }
      }
      return result;
    } finally {
      filesLock.releaseReadLock();
    }
  }

  @Override
  public Map<String, Long> files() {
    filesLock.acquireReadLock();
    try {
      checkForClose();

      if (logicalFiles != null) {
        final var inventory = logicalFiles.inventory();
        final var snapshot = HashMap.<String, Long>newHashMap(inventory.size());
        inventory.forEach((name, internalId) -> snapshot.put(name, externalFileId(internalId)));
        return Collections.unmodifiableMap(snapshot);
      }
      final var result = new Object2LongOpenHashMap<String>(1_000);
      result.defaultReturnValue(-1);
      for (final var entry : nameIdMap.entrySet()) {
        if (entry.getValue() > 0) {
          result.put(entry.getKey(), composeFileId(id, entry.getValue()));
        }
      }

      return result;
    } finally {
      filesLock.releaseReadLock();
    }
  }

  @Override
  public CachePointer load(
      final long fileId,
      final long startPageIndex,
      final ModifiableBoolean cacheHit,
      final boolean verifyChecksums)
      throws IOException {
    final var intId = extractFileId(fileId);
    filesLock.acquireReadLock();
    try {
      checkForClose();

      if (logicalFiles != null) {
        if (isCommitDroppedFile(intId)) {
          return null;
        }
        final var state = requireLivePageFile(intId);
        return loadLogicalPage(intId, startPageIndex, verifyChecksums, state, true, cacheHit);
      }
      final var pageKey = new PageKey(intId, startPageIndex);
      final var pageLock = lockManager.acquireSharedLock(pageKey);

      // check if page already presented in write cache
      final var pagePointer = writeCachePages.get(pageKey);

      // page is not cached load it from file
      if (pagePointer == null) {
        try {
          // load requested page and preload requested amount of pages
          final var filePagePointer =
              loadFileContent(intId, startPageIndex, verifyChecksums);
          if (filePagePointer != null) {
            filePagePointer.incrementReadersReferrer();
          }

          return filePagePointer;
        } finally {
          pageLock.unlock();
        }
      }

      pagePointer.incrementReadersReferrer();
      pageLock.unlock();

      cacheHit.setValue(true);

      return pagePointer;
    } finally {
      filesLock.releaseReadLock();
    }
  }

  /**
   * Non-extending probe shared by the silent-read code path. Mirrors {@link #load}'s
   * dirty-write-priority + on-disk-fallback semantics under the {@code lockManager}
   * shared lock for the {@link PageKey}, but drops the {@code cacheHit} out-parameter
   * (the silent reader does not track cache hits) and crucially never extends the file
   * or returns a magic-stamped empty buffer on miss &mdash; that branch belongs to
   * {@link #loadOrAdd}.
   *
   * <p><b>Returns null when:</b> the page is not in the dirty {@code writeCachePages}
   * map and {@link #loadFileContent} reports the on-disk file is shorter than the
   * requested {@code pageIndex} (and the double-write log has nothing for that page
   * either).
   *
   * <p><b>Lock ordering:</b> identical to {@link #load} &mdash; acquire
   * {@link #filesLock} read lock, then the per-{@link PageKey} {@code lockManager}
   * shared lock; release in reverse order.
   */
  @Override
  public CachePointer loadIfPresent(
      final long fileId, final long pageIndex, final boolean verifyChecksums) throws IOException {
    final var intId = extractFileId(fileId);
    filesLock.acquireReadLock();
    try {
      checkForClose();

      if (logicalFiles != null) {
        if (isCommitDroppedFile(intId)) {
          return null;
        }
        return loadLogicalPage(intId, pageIndex, verifyChecksums, requireLivePageFile(intId),
            false, null);
      }
      final var pageKey = new PageKey(intId, pageIndex);
      final var pageLock = lockManager.acquireSharedLock(pageKey);

      // Dirty-write priority: a more recent in-memory pointer shadows the on-disk image.
      final var pagePointer = writeCachePages.get(pageKey);

      if (pagePointer == null) {
        try {
          // On-disk fallback. loadFileContent returns null when the file is shorter than
          // the requested page (and the double-write log has no copy either) — propagate
          // that null straight back to the caller. Unlike loadOrAdd, we do not extend.
          final var filePagePointer = loadFileContent(intId, pageIndex, verifyChecksums);
          if (filePagePointer != null) {
            filePagePointer.incrementReadersReferrer();
          }

          return filePagePointer;
        } finally {
          pageLock.unlock();
        }
      }

      pagePointer.incrementReadersReferrer();
      pageLock.unlock();

      return pagePointer;
    } finally {
      filesLock.releaseReadLock();
    }
  }

  /**
   * Total page-access primitive: returns a usable {@link CachePointer} for the given
   * {@code (fileId, pageIndex)} regardless of whether the page already exists on disk.
   *
   * <p>The implementation reads the in-memory {@link AsyncFile} size once into
   * {@code currentSize} (in pages) and dispatches to one of three branches:
   *
   * <ul>
   *   <li>{@code pageIndex < currentSize} &mdash; <b>load existing</b>. Acquires the
   *       per-{@link PageKey} shared lock from {@code lockManager} (the same lock today's
   *       {@code load} takes to serialize against {@code doRemoveCachePages} and
   *       {@code flushExclusiveWriteCache}), probes the dirty {@code writeCachePages} map
   *       first &mdash; if a more recent dirty pointer is sitting there, returning it takes
   *       priority over an older on-disk version &mdash; and falls through to
   *       {@code loadFileContent} on miss. The {@code loadFileContent}-returns-null branch
   *       is defensive dead code today: with {@code pageIndex < currentSize} the test
   *       {@code fileClassic.getFileSize() < pageEndPosition} cannot fire, because both
   *       sides read the same in-memory {@link AsyncFile#getFileSize}. The fallback is
   *       preserved to absorb future divergence (sparse-region misses, DWL recovery flows
   *       that surface a null) without breaking the totality contract.
   *   <li>{@code pageIndex == currentSize} &mdash; <b>one-page extend</b>. Calls
   *       {@link AsyncFile#allocateSpace} (atomic {@code getAndAdd}), submits a single
   *       {@link EnsurePageIsValidInFileTask} on the {@code wowCacheFlushExecutor}
   *       (single-threaded, FIFO order across submissions), and returns a freshly-allocated
   *       empty {@link CachePointer}. The {@code lockManager} shared lock is <b>not</b>
   *       taken here: a freshly-installed pointer cannot race with concurrent flush until
   *       the caller's outer {@code data.compute} segment write lock publishes it.
   *   <li>{@code pageIndex > currentSize} &mdash; <b>multi-page gap-fill</b> (recovery
   *       only). Calls {@link AsyncFile#allocateSpace} once for {@code (pageIndex -
   *       currentSize + 1) * pageSize} bytes, submits an
   *       {@link EnsurePageIsValidInFileTask} for every gap page in
   *       {@code [currentSize, pageIndex]}, and returns the {@link CachePointer} for the
   *       requested {@code pageIndex} only. The intermediate gap pages are stamped on disk
   *       but not held in the read cache. Like the extend branch, the {@code lockManager}
   *       shared lock is not taken: the caller's outer {@code data.compute} segment write
   *       lock publishes the freshly-installed pointer before any concurrent flush could
   *       observe it.
   * </ul>
   *
   * <p><b>Totality contract.</b> The method never returns {@code null} for any open,
   * non-deleted file. The only way the contract breaks is if the file was concurrently
   * deleted by an unrelated thread, in which case {@code loadFileContent} surfaces an
   * {@link IllegalArgumentException} that propagates raw to the caller as a caller-bug
   * signal &mdash; the totality contract holds for the documented usage (caller still owns
   * the fileId). A defensive {@link IllegalArgumentException} guard at the dispatch prelude
   * also fires when the dispatch prelude itself observes a missing entry for {@code fileId}
   * before {@code loadFileContent} would have a chance to.
   *
   * <p><b>Caller precondition.</b> The caller holds the segment write lock for the
   * {@code (fileId, pageIndex)} key. The production caller is
   * {@link com.jetbrains.youtrackdb.internal.core.storage.cache.chm.LockFreeReadCache#doLoad},
   * shared by {@code loadForRead} and {@code loadOrAddForWrite}, which calls this method from
   * inside {@code data.compute(fileId, pageIndex, ...)} so the segment write lock is held
   * across the call. Lock ordering inside this method:
   * acquire {@link #filesLock} read lock; on the load branch additionally acquire the
   * {@code lockManager} shared lock for the {@link PageKey}; the dispatch prelude opens
   * one {@code files.acquire(fileId)} cycle and the chosen branch reuses the same handle
   * (load branch releases before delegating to {@code loadFileContent}, which re-acquires
   * internally; extend / gap-fill branches keep the handle open across
   * {@link AsyncFile#allocateSpace}).
   *
   * <p><b>Magic stamp.</b> The returned {@link CachePointer} on the extend / gap-fill
   * branches contains an in-memory empty buffer with LSN {@code (-1,-1)}; the on-disk
   * magic stamp is written asynchronously by {@link EnsurePageIsValidInFileTask}. The
   * task is idempotent (it only writes when the underlying file is shorter than the page
   * offset), so resubmissions on the gap-fill branch are safe.
   */
  @Override
  public CachePointer loadOrAdd(
      final long fileId, final long pageIndex, final boolean verifyChecksums)
      throws IOException {
    if (pageIndex < 0) {
      throw new IllegalArgumentException("Illegal page index value " + pageIndex);
    }
    final var intId = extractFileId(fileId);
    filesLock.acquireReadLock();
    try {
      checkForClose();

      if (logicalFiles != null) {
        return loadOrAddLogical(fileId, intId, pageIndex, verifyChecksums);
      }
      // Single files.acquire / files.release cycle covers the whole call: the dispatch
      // prelude reads AsyncFile.size for branch selection; the load branch releases before
      // delegating to loadFileContent (which re-acquires internally); the extend / gap-fill
      // branches keep the handle open across allocateSpace and release on the way out.
      final var entry = files.acquire(fileId);
      // Defensive guard against a concurrently-deleted / never-registered fileId. The
      // ClosableLinkedContainer returns null for an unknown key; a subsequent entry.get()
      // would NPE before the totality / IllegalArgumentException contract surfaces. Mirror
      // loadFileContent's existing guard so the deleted-file caller-bug signal is symmetric
      // across the two paths.
      if (entry == null) {
        throw new IllegalArgumentException(
            "File with id " + intId + " not found in WOW Cache");
      }
      var entryConsumed = false;
      try {
        final var fileClassic = entry.get();
        if (fileClassic == null) {
          throw new IllegalArgumentException(
              "File with id " + intId + " not found in WOW Cache");
        }
        // currentSize is in pages; the value is consistent within the call but other
        // threads may extend the file concurrently (different pageIndex keys are not
        // serialized by data.compute).
        final var currentSize = fileClassic.getFileSize() / pageSize;
        if (pageIndex < currentSize) {
          // Release the dispatch handle before the load branch: loadFileContent re-acquires
          // internally, so holding it across the call would double-acquire.
          files.release(entry);
          entryConsumed = true;
          return loadOrAddLoadBranch(intId, pageIndex, verifyChecksums);
        }
        if (pageIndex == currentSize) {
          return loadOrAddExtendBranch(intId, pageIndex, fileClassic);
        }
        // pageIndex > currentSize: gap-fill (recovery-only path under normal callers).
        return loadOrAddGapFillBranch(intId, pageIndex, currentSize, fileClassic);
      } finally {
        if (!entryConsumed) {
          files.release(entry);
        }
      }
    } catch (final java.lang.InterruptedException e) {
      throw BaseException.wrapException(
          new StorageException(storageName, "loadOrAdd was interrupted"), e, storageName);
    } finally {
      filesLock.releaseReadLock();
    }
  }

  /**
   * Load branch of {@link #loadOrAdd}: {@code pageIndex < currentSize}.
   *
   * <p>Probes the dirty-write map first (so a fresh in-memory page wins over its older
   * on-disk image), then falls through to {@code loadFileContent}. The
   * {@code loadFileContent}-returns-null branch is defensive dead code today: given
   * {@code pageIndex < currentSize} and that both dispatch prelude and {@code loadFileContent}
   * read the same in-memory {@link AsyncFile#getFileSize}, the
   * {@code fileClassic.getFileSize() < pageEndPosition} test inside {@code loadFileContent}
   * cannot fire on this path. The fallback is preserved to absorb future divergence
   * (e.g., {@code loadFileContent} taught to surface sparse-region misses, or DWL
   * recovery flows that return null) without breaking the totality contract.
   */
  private CachePointer loadOrAddLoadBranch(
      final int intId, final long pageIndex, final boolean verifyChecksums) throws IOException {
    final var context = recoveryPageContext.get();
    final var pageKey = new PageKey(intId, pageIndex);
    final var pageLock = lockManager.acquireSharedLock(pageKey);

    // Dirty-write priority: a more recent in-memory pointer wins over the on-disk image.
    final var pagePointer = writeCachePages.get(pageKey);
    if (pagePointer != null) {
      pagePointer.incrementReadersReferrer();
      pageLock.unlock();
      return pagePointer;
    }

    try {
      final var filePagePointer = loadFileContent(
          intId, pageIndex, verifyChecksums,
          context != null && context.isDeclaredPage(intId, pageIndex));
      if (filePagePointer != null) {
        filePagePointer.incrementReadersReferrer();
        return filePagePointer;
      }
      // Defensive totality fallback (dead code today; see method Javadoc): if
      // loadFileContent ever returns null on this path, return a magic-stamped empty
      // buffer without bumping AsyncFile.size so the totality contract holds.
      //
      // The assert surfaces a dispatch-prelude invariant regression in -ea test runs at
      // zero production cost: pageIndex < currentSize and loadFileContent share the same
      // AsyncFile.getFileSize read, so the loadFileContent-returns-null branch cannot fire
      // under the current implementation. If a future change (sparse-region misses, DWL
      // recovery flows, etc.) makes the fallback live, remove the assert.
      assert false
          : "loadFileContent returned null on load branch — dispatch prelude invariant"
              + " violated; pageIndex < currentSize should always find a page on disk"
              + " (intId=" + intId + " pageIndex=" + pageIndex + ")";
      return newEmptyCachePointer(composeFileId(id, intId), pageIndex);
    } finally {
      pageLock.unlock();
    }
  }

  /**
   * One-page extend branch of {@link #loadOrAdd}: {@code pageIndex == currentSize}.
   *
   * <p>Allocates one page worth of space in the file (atomic {@code getAndAdd}), submits
   * an idempotent {@link EnsurePageIsValidInFileTask} for the single allocated page,
   * returns a magic-stamped empty {@link CachePointer}. No {@code lockManager} shared
   * lock is taken: the caller's outer {@code data.compute} segment write lock publishes
   * the freshly-installed pointer before any concurrent flush could observe it.
   *
   * <p>The {@code fileClassic} reference is supplied by the dispatch prelude under a
   * single {@code files.acquire(fileId)} handle held across this branch; the helper does
   * not re-acquire.
   */
  private CachePointer loadOrAddExtendBranch(
      final int intId, final long pageIndex, final File fileClassic) throws IOException {
    final var allocatedPosition = fileClassic.allocateSpace(pageSize);
    final long allocatedIndex = allocatedPosition / pageSize;
    if (allocatedIndex < 0) {
      throw new IllegalStateException("Illegal page index value " + allocatedIndex);
    }
    // Hard sanity: callers compute pageIndex as entryPoint.pagesSize + 1, which by the
    // runtime invariant equals the current AsyncFile size in pages (no concurrent
    // allocator on the same file). If a concurrent allocator on a different pageIndex
    // raced ahead between our currentSize read and allocateSpace, the equality still
    // holds because allocateSpace is monotonic getAndAdd: a different caller would
    // already have seen our extension and routed to gap-fill instead. The check is a
    // hard throw rather than a Java assert so that a violation of the per-component
    // single-allocator invariant fails fast in production builds (no -ea).
    if (allocatedIndex != pageIndex) {
      throw new IllegalStateException(
          "loadOrAdd extend branch: allocated pageIndex "
              + allocatedIndex
              + " does not match requested pageIndex "
              + pageIndex);
    }
    commitExecutor()
        .submit(new EnsurePageIsValidInFileTask(intId, (int) pageIndex, this));
    // Positive-evidence probe — see field Javadoc. Counted at the end of the branch so a
    // throw from allocateSpace, the hard sanity check above, or the EnsurePageIsValidInFileTask
    // submission does not record a spurious increment.
    loadOrAddExtendBranchInvocations.increment();
    return newEmptyCachePointer(composeFileId(id, intId), pageIndex);
  }

  /**
   * Multi-page gap-fill branch of {@link #loadOrAdd}: {@code pageIndex > currentSize}.
   *
   * <p>Recovery-only path under normal callers (WAL replay can reference page indices
   * many pages beyond the current file size on a freshly-reopened storage). Allocates
   * {@code (pageIndex - currentSize + 1)} pages in one batched
   * {@link AsyncFile#allocateSpace} call, submits one
   * {@link EnsurePageIsValidInFileTask} per gap page in {@code [currentSize, pageIndex]},
   * and returns the {@link CachePointer} for the target page only. The intermediate gap
   * pages are stamped on disk but never installed in the read cache by this method.
   *
   * <p>The {@code fileClassic} reference is supplied by the dispatch prelude under a
   * single {@code files.acquire(fileId)} handle held across this branch; the helper does
   * not re-acquire.
   */
  private CachePointer loadOrAddGapFillBranch(
      final int intId, final long pageIndex, final long currentSize, final File fileClassic)
      throws IOException {
    final long pagesToAllocate = pageIndex - currentSize + 1L;
    final long requestedBytes = pagesToAllocate * pageSize;
    if (requestedBytes > Integer.MAX_VALUE) {
      throw new StorageException(
          storageName,
          "loadOrAdd gap-fill: requested allocation "
              + requestedBytes
              + " bytes exceeds AsyncFile.allocateSpace int limit (currentSize="
              + currentSize
              + ", pageIndex="
              + pageIndex
              + ")");
    }
    final var allocatedPosition = fileClassic.allocateSpace((int) requestedBytes);
    final long allocatedStartIndex = allocatedPosition / pageSize;
    if (allocatedStartIndex < 0) {
      throw new IllegalStateException("Illegal page index value " + allocatedStartIndex);
    }
    // Hard sanity: for the runtime caller invariant (single allocator per file at a time)
    // the allocated start index equals currentSize. Concurrent allocators on different
    // pageIndex keys would already have observed our gap-fill via AsyncFile.size and
    // routed to a different branch. The check is a hard throw rather than a Java assert
    // so that a violation of the per-component single-allocator invariant fails fast in
    // production builds (no -ea).
    if (allocatedStartIndex != currentSize) {
      throw new IllegalStateException(
          "loadOrAdd gap-fill branch: allocated start index "
              + allocatedStartIndex
              + " does not match currentSize "
              + currentSize);
    }
    // Submit EnsurePageIsValidInFileTask for every gap page (including the target).
    // The single-threaded wowCacheFlushExecutor preserves submission order so the gap
    // pages stamp in ascending order. Each task is idempotent (writeValidPageInFile
    // only writes if the underlying file is shorter than the page offset), so a
    // resubmission against an already-stamped page is a no-op.
    for (long gapPage = currentSize; gapPage <= pageIndex; gapPage++) {
      commitExecutor()
          .submit(new EnsurePageIsValidInFileTask(intId, (int) gapPage, this));
    }
    // Positive-evidence probe — see field Javadoc. Counted at the end of the branch so a
    // throw from allocateSpace or the hard sanity check above does not record a spurious
    // increment.
    loadOrAddGapFillBranchInvocations.increment();
    return newEmptyCachePointer(composeFileId(id, intId), pageIndex);
  }

  /**
   * Returns a freshly-allocated, cleared {@link CachePointer} for the extend / gap-fill
   * branches and for the load-branch totality fallback. The buffer is zero-filled; LSN
   * is initialised to {@code (-1,-1)}; the readers-referrer count is incremented so the
   * caller's release path balances correctly.
   */
  private CachePointer newEmptyCachePointer(final long fileId, final long pageIndex) {
    // Use ADD_NEW_PAGE_IN_DISK_CACHE for cache page allocation. The disk-stamp executor
    // path uses ADD_NEW_PAGE_IN_FILE separately, and mixing the two would collapse
    // memory-accounting buckets in profiling.
    final var pageFrame =
        pageFramePool.acquire(true, Intention.ADD_NEW_PAGE_IN_DISK_CACHE);
    DurablePage.setLogSequenceNumberForPage(
        pageFrame.getBuffer(), new LogSequenceNumber(-1, -1));
    final var cachePointer = new CachePointer(pageFrame, pageFramePool, fileId, (int) pageIndex);
    cachePointer.incrementReadersReferrer();
    return cachePointer;
  }

  @Override
  public void addOnlyWriters(final long fileId, final long pageIndex) {
    exclusiveWriteCacheSize.incrementAndGet();
    exclusiveWritePages.add(new PageKey(extractFileId(fileId), pageIndex));
  }

  @Override
  public void removeOnlyWriters(final long fileId, final long pageIndex) {
    exclusiveWriteCacheSize.decrementAndGet();
    exclusiveWritePages.remove(new PageKey(extractFileId(fileId), pageIndex));
  }

  @Override
  public void flush(final long fileId) {
    flushSelected(fileId, true);
  }

  private void flushSelected(long fileId, boolean runDeferredDeletes) {
    final var future = logicalFiles == null
        ? commitExecutor().submit(
            new FileFlushTask(this, Collections.singleton(extractFileId(fileId))))
        : commitExecutor().submit(() -> {
          executeFileFlush(new IntOpenHashSet(new int[] {extractFileId(fileId)}));
          if (runDeferredDeletes) {
            finishExplicitFlush();
          }
          return null;
        });
    try {
      future.get();
    } catch (final java.lang.InterruptedException e) {
      Thread.currentThread().interrupt();
      throw BaseException.wrapException(
          new ThreadInterruptedException("File flush was interrupted"), e, storageName);
    } catch (final Exception e) {
      throw BaseException.wrapException(
          new WriteCacheException(storageName, "File flush was abnormally terminated"), e,
          storageName);
    }
  }

  @Override
  public void flush() {
    flushAll(FileFlushMode.EXPLICIT);
  }

  private void flushAll(FileFlushMode mode) {
    final var future = logicalFiles == null
        ? commitExecutor().submit(new FileFlushTask(this, liveFileIds()))
        : commitExecutor().submit(() -> {
          doExecuteFileFlush(new IntOpenHashSet(liveFileIds()), mode);
          if (mode == FileFlushMode.EXPLICIT) {
            finishExplicitFlush();
          }
          return null;
        });
    try {
      future.get();
    } catch (final java.lang.InterruptedException e) {
      Thread.currentThread().interrupt();
      throw BaseException.wrapException(
          new ThreadInterruptedException("File flush was interrupted"), e, storageName);
    } catch (final Exception e) {
      throw BaseException.wrapException(
          new WriteCacheException(storageName, "File flush was abnormally terminated"), e,
          storageName);
    }
  }

  @Override
  public void pauseBackgroundFlush() {
    // Setting the flag first ensures any periodic flush that fires after this
    // point sees backgroundFlushPaused == true at the entry guard in
    // executePeriodicFlush and exits without doing any I/O or re-arming.
    backgroundFlushPaused = true;

    // The single writer finishes work in progress and work queued to run ahead of the barrier.
    // A running periodic flush waits for its asynchronous page writes before returning.
    // A periodic task that becomes due before cancellation sees the pause flag and exits
    // without flushing or rearming. The barrier does not wait for tasks with later due times.
    final var barrier = submitPauseBarrier();
    try {
      barrier.get();
    } catch (final java.lang.InterruptedException e) {
      Thread.currentThread().interrupt();
      throw BaseException.wrapException(
          new ThreadInterruptedException("Pausing background flush was interrupted"),
          e, storageName);
    } catch (final ExecutionException e) {
      throw BaseException.wrapException(
          new WriteCacheException(storageName, "Pause barrier failed"), e, storageName);
    }

    // Cancel any periodic future that the just-finished invocation re-armed
    // before its finally observed the flag write, OR that an even earlier
    // periodic invocation scheduled and we never had a chance to gate. We
    // can safely cancel(false) here: on a queued-but-not-started task it
    // removes the task from the executor's delay queue; on the currently
    // running task it only sets the cancelled bit (the task continues, but
    // its entry guard and finally re-arm both see the flag and skip work).
    // Without this, a fast PeriodicFlushTask.run() could return before the
    // queued task fired, leaving an orphan chain in the queue that
    // resumeBackgroundFlush would then duplicate.
    final var pending = flushFuture;
    if (pending != null) {
      pending.cancel(false);
    }
  }

  @Override
  public void resumeBackgroundFlush() {
    if (!backgroundFlushPaused) {
      return;
    }
    backgroundFlushPaused = false;

    // The periodic task that ran during the pause window saw the flag in its
    // finally block and skipped its re-schedule. Restart it explicitly so
    // background flushing resumes. If pagesFlushInterval == 0 or the cache
    // has been closed (stopFlush == true), stay idle — matching the
    // constructor's gating at construction time.
    if (pagesFlushInterval > 0 && !stopFlush) {
      flushFuture = scheduleResumeFlush();
    }
  }

  // Package-private test seam: submit the barrier no-op task used by
  // pauseBackgroundFlush(). Extracted so unit tests can stub the executor
  // interaction (the real commitExecutor() is a global singleton fetched
  // via YouTrackDBEnginesManager and cannot be mocked). Production
  // behavior is identical to inlining commitExecutor().submit(() -> null).
  Future<?> submitPauseBarrier() {
    return commitExecutor().submit(() -> null);
  }

  // Package-private test seam: schedule the periodic flush task used by
  // resumeBackgroundFlush(). Extracted so unit tests can verify that the
  // schedule branch is taken without depending on the real executor.
  // Production behavior is identical to inlining the
  // commitExecutor().schedule(...) call.
  Future<?> scheduleResumeFlush() {
    return commitExecutor().schedule(
        new PeriodicFlushTask(this), pagesFlushInterval, TimeUnit.MILLISECONDS);
  }

  // Retained internal site: the WriteCache implementer must keep this override so the
  // documented internal callers (LFRC.doLoad, AOBT.{allocatePageForWrite, filledUpTo,
  // commitChanges}, the Layer A helper body just below) dispatch to a concrete impl. The "deprecation"
  // suppression silences the deprecation warning the override would otherwise inherit
  // from the @Deprecated interface declaration.
  @SuppressWarnings("deprecation")
  @Override
  public long getFilledUpTo(long fileId) {
    final var intId = extractFileId(fileId);
    fileId = composeFileId(id, intId);

    filesLock.acquireReadLock();
    try {
      checkForClose();

      if (logicalFiles != null) {
        final var state = logicalFiles.live(intId);
        return state == null ? 0 : state.logicalExtent();
      }
      var file = files.get(fileId);
      // File may be null if it was concurrently deleted (e.g., during storage
      // close/drop while the periodic records GC is still running). Return 0
      // to indicate no pages — callers such as CollectionDirtyPageBitSet treat
      // this as a no-op, avoiding an NPE that would poison the storage error
      // state and hang the shutdown.
      if (file == null) {
        return 0;
      }
      return file.getFileSize() / pageSize;
    } finally {
      filesLock.releaseReadLock();
    }
  }

  private LogicalPageFileTable.State requireLivePageFile(int internalId) {
    if (isCommitDroppedFile(internalId)) {
      throw new StorageException(storageName, "File does not exist: " + internalId);
    }
    final var state = logicalFiles.live(internalId);
    if (state == null) {
      throw new IllegalArgumentException("File with id " + internalId + " not found in WOW Cache");
    }
    return state;
  }

  private LogicalPageFileTable.State requireLivePageFileForUpdate(int internalId) {
    final var state = requireLivePageFile(internalId);
    if (state.diskPresent() && files.get(externalFileId(internalId)) == null) {
      throw new IllegalArgumentException("No materialized page file for id " + internalId);
    }
    return state;
  }

  private CachePointer loadOrAddLogical(long fileId, int internalId, long pageIndex,
      boolean verifyChecksums)
      throws IOException, InterruptedException {
    final var state = requireLivePageFile(internalId);
    if (pageIndex < state.logicalExtent()) {
      final var pointer =
          loadLogicalPage(internalId, pageIndex, verifyChecksums, state, false, null);
      if (pointer != null) {
        return pointer;
      }
    } else {
      final long previous = state.logicalExtent();
      final long growth = pageIndex - previous + 1;
      if (pageIndex > Integer.MAX_VALUE || growth > Integer.MAX_VALUE / pageSize) {
        throw new StorageException(storageName, "Logical allocation exceeds int limit");
      }
      if (state.diskPresent()) {
        // Growth requires the caller's handle key, not just a matching logical registration.
        final var entry = files.acquire(fileId);
        if (entry == null) {
          throw new StorageException(storageName, "Missing materialized file " + internalId);
        }
        try {
          entry.get().reserveSpaceThrough((pageIndex + 1) * pageSize);
        } finally {
          files.release(entry);
        }
        for (long gap = state.logicalExtent(); gap <= pageIndex; gap++) {
          commitExecutor().submit(new EnsurePageIsValidInFileTask(internalId, (int) gap, this));
        }
      }
      state.extents().allocateThrough(pageIndex + 1);
      return newEmptyCachePointer(externalFileId(internalId), pageIndex);
    }
    // An unwritten lookup can race publication. Recheck before returning a blank.
    if (pageIndex < state.diskExtent()) {
      final var pointer =
          loadLogicalPage(internalId, pageIndex, verifyChecksums, state, false, null);
      if (pointer != null) {
        return pointer;
      }
      throw new StorageException(storageName, "Missing materialized page " + pageIndex);
    }
    return newEmptyCachePointer(externalFileId(internalId), pageIndex);
  }

  @Nullable private CachePointer loadLogicalPage(int internalId, long pageIndex,
      boolean verifyChecksums, LogicalPageFileTable.State state, boolean reportCacheHit,
      @Nullable ModifiableBoolean cacheHit) throws IOException {
    final var key = new PageKey(internalId, pageIndex);
    final var lock = lockManager.acquireSharedLock(key);
    CachePointer pointer;
    boolean hit;
    try {
      pointer = writeCachePages.get(key);
      hit = pointer != null;
      if (!hit) {
        final long writtenExtent = state.diskExtent();
        // A cached image survives a lost handle. Only a pending file may lack a handle.
        if (pageIndex >= writtenExtent && state.diskPresent()
            && files.get(externalFileId(internalId)) == null) {
          throw new StorageException(storageName, "Missing materialized file " + internalId);
        }
        pointer = loadFileContent(internalId, pageIndex, verifyChecksums, false, writtenExtent);
      }
      if (pointer != null) {
        pointer.incrementReadersReferrer();
      }
    } finally {
      lock.unlock();
    }
    if (hit && reportCacheHit) {
      cacheHit.setValue(true);
    }
    return pointer;
  }

  // Layer A helper body: this is the named gated entry point for the post-unfreeze
  // backup snapshot reader and wraps the @Deprecated getFilledUpTo. Listed on the
  // WriteCache.getFilledUpTo Javadoc as a retained internal caller.
  @SuppressWarnings("deprecation")
  @Override
  public long physicalSizeForBackupSnapshot(long fileId) {
    // Thin delegator — the wrapped call re-acquires filesLock as a read lock and applies
    // the null-file safety (returns 0 when the file was concurrently deleted). The
    // semantic difference is the audit-grep contract documented on the WriteCache
    // interface method, not the locking or branching shape.
    return getFilledUpTo(fileId);
  }

  @Override
  public long getExclusiveWriteCachePagesSize() {
    return exclusiveWriteCacheSize.get();
  }

  /**
   * Test-only accessor: number of page keys currently held in {@code exclusiveWritePages}.
   *
   * <p>{@link #getExclusiveWriteCachePagesSize()} exposes the {@code exclusiveWriteCacheSize}
   * counter that drives the flush scheduling and the writer back-pressure, but not the set the
   * counter is supposed to track. The regression suite for the {@code doRemoveCachePages}
   * accounting leak needs both, because "the counter came back to zero" and "the set was
   * actually emptied" are different claims and a fix can satisfy one without the other. Tests
   * must assert absolute expected values for each; cross-checking counter against set size is
   * vacuous, since the two leak in lockstep whenever the accounting is skipped.
   *
   * <p>Not part of the production API surface. Note also that this is a
   * {@link java.util.concurrent.ConcurrentSkipListSet} size — O(n) and not a snapshot — so it
   * must never be called on a hot path.
   *
   * <p>The {@code ForTest} suffix is intentional: it makes the test-only intent visible at
   * every call site.
   */
  public int getExclusiveWritePagesCountForTest() {
    return exclusiveWritePages.size();
  }

  /**
   * Test-only accessor: how many times the exclusive-write accounting clamp engaged — see
   * {@link #exclusiveWriteAccountingClamps}.
   *
   * <p>The expected value is per-scenario, not universally zero. On a path that never drifts the
   * counter and the set apart, zero is expected, and asserting it is what keeps the clamp from
   * silently absorbing a purge that decrements without having removed anything (see
   * {@code deleteFileDoesNotDecrementForPagesThatWereNeverPublishedAsWritersOnly}). A test that
   * deliberately builds the drift expects exactly as many clamps as keys it orphaned (see
   * {@code purgeClampsInsteadOfDrivingTheCounterNegativeOnAccountingDrift}). Both live in
   * {@code WOWCacheShrinkFileTest}.
   */
  public long getExclusiveWriteAccountingClampsForTest() {
    return exclusiveWriteAccountingClamps.sum();
  }

  /**
   * Test-only accessor: how many accounting-clamp events emitted a log record rather than being
   * throttled — see {@link #exclusiveWriteAccountingClampWarnings}. Lets a regression test pin both
   * arms of the throttle (the first clamp emits; a clamp inside the same interval does not) without
   * capturing log output.
   */
  public long getExclusiveWriteAccountingClampWarningsForTest() {
    return exclusiveWriteAccountingClampWarnings.sum();
  }

  /**
   * Test-only accessor: number of times the single-page extend branch of
   * {@link #loadOrAdd} has run to completion (post-allocate, post-sanity-check) since this
   * cache instance was constructed. The regression suite for the original poison-cascade
   * bug uses this counter to prove a concurrent-insert workload actually exercised the
   * file-extending allocator path (so a future change that re-routes inserts elsewhere
   * fails loud rather than silently "passing" an absence-of-symptom assertion). Not part
   * of the production API surface — callers outside the regression suite should not
   * depend on this method.
   *
   * <p>The {@code ForTest} suffix is intentional: it makes the test-only intent visible at
   * every call site (the production code never reads this counter; only the regression
   * tests do).
   */
  public long getLoadOrAddExtendBranchInvocationsForTest() {
    return loadOrAddExtendBranchInvocations.sum();
  }

  /**
   * Test-only accessor: number of times the multi-page gap-fill branch of
   * {@link #loadOrAdd} has run to completion (post-allocate, post-sanity-check) since this
   * cache instance was constructed. Mirrors
   * {@link #getLoadOrAddExtendBranchInvocationsForTest}. Outside WAL replay this counter
   * should not scale with workload size — small non-zero counts are expected under
   * concurrent inserts due to cross-component snapshot windows; a counter that grows in
   * proportion to workload size signals a regression in cache-extension coordination.
   */
  public long getLoadOrAddGapFillBranchInvocationsForTest() {
    return loadOrAddGapFillBranchInvocations.sum();
  }

  @Override
  public void deleteFile(final long fileId) throws IOException {
    final var intId = extractFileId(fileId);
    if (intId <= 0) {
      throw new IllegalArgumentException("Internal file identifier must be positive");
    }

    if (logicalFiles != null) {
      orderedDeleteFile(fileId, intId, DeletePolicy.LIVE);
      return;
    }

    filesLock.acquireWriteLock();
    try {
      checkForClose();

      final RawPair<String, String> file;
      final var future =
          commitExecutor().submit(new DeleteFileTask(this, fileId));
      try {
        file = future.get();
      } catch (final java.lang.InterruptedException e) {
        throw BaseException.wrapException(
            new ThreadInterruptedException("File data removal was interrupted"), e, storageName);
      } catch (final Exception e) {
        throw BaseException.wrapException(
            new WriteCacheException(storageName, "File data removal was abnormally terminated"), e,
            storageName);
      }

      // The caller excludes writers for this file through its component or lifecycle lock.
      // Startup removal keeps both generations and their existing trust, even for an absent file.
      // Ordinary deletion clears marks even for absent IDs.
      if (!startupReplayPreservation) {
        changedPageTracker.deleteFile(intId);
      }
      if (file != null) {
        // Remove from non-durable registry if present (clone-mutate-publish under filesLock)
        if (nonDurableFileIds.contains(intId)) {
          final var updated = new IntOpenHashSet(nonDurableFileIds);
          updated.remove(intId);
          nonDurableFileIds = updated;

          // During bulk recovery the caller batches a single registry write at the end,
          // so skip the per-file I/O here to avoid redundant fsync overhead.
          if (!suppressNonDurableRegistryPersist) {
            writeNonDurableRegistry();
          }
        }

        writeNameIdEntry(new NameFileIdEntry(file.second(), -intId, file.first()), true);
      }
    } finally {
      filesLock.releaseWriteLock();
    }
  }

  @Override
  public void deleteFile(long fileId, @Nullable LogSequenceNumber dropEndLsn) throws IOException {
    if (logicalFiles == null || dropEndLsn == null) {
      deleteFile(fileId);
      return;
    }
    final int internalId = extractFileId(fileId);
    if (internalId <= 0) {
      throw new IllegalArgumentException("Internal file identifier must be positive");
    }
    final var identity = PageFileIdentity.decode(internalId);
    FileLifecycleStep.requireCaller(commitExecutor());
    try (var step = new FileLifecycleStep(storageName, "File hide")) {
      filesLock.acquireWriteLock();
      try {
        checkForClose();
        step.await(submitHideStep(identity, dropEndLsn));
      } finally {
        filesLock.releaseWriteLock();
      }
    }
  }

  Future<Void> submitHideStep(PageFileIdentity identity, LogSequenceNumber dropEndLsn) {
    return commitExecutor().submit(() -> {
      hidePageFile(identity, dropEndLsn);
      return null;
    });
  }

  // The caller holds filesLock. The writer finishes earlier I/O before hiding the file.
  private void hidePageFile(PageFileIdentity identity, LogSequenceNumber dropEndLsn) {
    final int internalId = identity.internalId();
    if (isCommitDroppedFile(internalId)) {
      return;
    }
    final var path = storagePath.resolve(PageFileNames.layout28DiskName(identity));
    final boolean absent = files.get(externalFileId(internalId)) == null
        && !pendingCreationHandles.containsKey(internalId)
        && Files.notExists(path, LinkOption.NOFOLLOW_LINKS);
    doRemoveCachePages(internalId, 0);
    final var name = PageFileNames.layout28(identity);
    if (absent) {
      // No file bytes can survive this drop. Keep marks for hidden files until covered removal.
      changedPageTracker.deleteFile(internalId);
      logicalFiles.finalizeAbsentDrop(name, internalId, dropEndLsn);
    } else {
      // The hidden inventory owns shutdown of this handle, even if admission failed.
      logicalFiles.hide(name, internalId, dropEndLsn);
      unpublishedFileIds.remove(internalId);
    }
  }

  private enum DeletePolicy {
    LIVE, REPLAY, TASK
  }

  @Override
  public void deleteFileForReplay(long fileId) throws IOException {
    if (!usesLogicalPageFiles()) {
      deleteFile(fileId);
      return;
    }
    final int internalId = extractFileId(fileId);
    if (internalId <= 0) {
      throw new IllegalArgumentException("Internal file identifier must be positive");
    }
    orderedDeleteFile(fileId, internalId, DeletePolicy.REPLAY);
  }

  private void orderedDeleteFile(long fileId, int intFileId, DeletePolicy policy)
      throws IOException {
    FileLifecycleStep.requireCaller(commitExecutor());
    try (var step = new FileLifecycleStep(storageName, "File data removal")) {
      filesLock.acquireWriteLock();
      try {
        checkForClose();
        if (isCommitDroppedFile(intFileId)) {
          return;
        }
        final var future = policy == DeletePolicy.REPLAY
            ? commitExecutor().submit(() -> executeLogicalDeleteFile(fileId, policy))
            : submitDeleteStep(fileId);
        try {
          step.awaitCompletion(future);
        } catch (ExecutionException | CancellationException failure) {
          // Keep the single-file delete exception contract, including the task's original cause.
          throw BaseException.wrapException(
              new WriteCacheException(storageName, "File data removal was abnormally terminated"),
              failure, storageName);
        }

        try {
          // The caller excludes writers until marks and the registry reflect the deletion.
          if (!startupReplayPreservation) {
            changedPageTracker.deleteFile(intFileId);
          }
          if (nonDurableFileIds.contains(intFileId)) {
            final var updated = new IntOpenHashSet(nonDurableFileIds);
            updated.remove(intFileId);
            nonDurableFileIds = updated;
            if (!suppressNonDurableRegistryPersist) {
              writeNonDurableRegistry();
            }
          }
        } catch (java.nio.channels.ClosedByInterruptException failure) {
          // Keep the I/O error primary even if registry I/O consumes the interrupt.
          Thread.currentThread().interrupt();
          throw failure;
        }
      } finally {
        filesLock.releaseWriteLock();
      }
    }
  }

  Future<RawPair<String, String>> submitDeleteStep(long fileId) {
    return commitExecutor().submit(() -> executeLogicalDeleteFile(fileId, DeletePolicy.LIVE));
  }

  @Override
  public boolean shrinkFile(long fileId, final long targetBytes) throws IOException {
    return shrinkFile(fileId, targetBytes, null);
  }

  /** Runs tail cleanup on the caller after a confirmed shrink. */
  public boolean shrinkFile(long fileId, final long targetBytes, @Nullable Runnable clearTail)
      throws IOException {
    // Argument-validity guards run BEFORE any locking or pre-flight no-op so a contract
    // violation never lands a partial truncate and never racily competes with concurrent
    // file writers for filesLock. These checks run under default JVM flags (no -ea) — the
    // recovery-time orphan-truncation path runs once per storage open, so an unconditional
    // IllegalArgumentException is cheaper than the cost of a silent half-page truncate or
    // a runaway range purge.
    //
    //  - Non-negative: catches arithmetic underflow at the call site (a negative target
    //    would either bottom out in AsyncFile.shrink or, after the (int) cast, produce a
    //    negative minPageIndex that the downstream range filter (pageIndex >= minPageIndex)
    //    treats as match-all).
    //  - Page-aligned: a non-aligned target would silently truncate a half-page on disk
    //    via AsyncFile.shrink while keeping the whole page cached, yielding a torn read on
    //    the next reload.
    //  - No int overflow: targetBytes / pageSize beyond Integer.MAX_VALUE would wrap the
    //    (int) cast to a negative minPageIndex with the same match-all consequence above.
    if (targetBytes < 0) {
      throw new IllegalArgumentException(
          "Target shrink size must be non-negative: " + targetBytes);
    }
    final var pageSizeLocal = (long) pageSize;
    if (targetBytes % pageSizeLocal != 0) {
      throw new IllegalArgumentException(
          "targetBytes must be a multiple of pageSize: targetBytes="
              + targetBytes
              + " pageSize="
              + pageSizeLocal);
    }
    if (targetBytes / pageSizeLocal > Integer.MAX_VALUE) {
      throw new IllegalArgumentException(
          "minPageIndex would overflow int: targetBytes="
              + targetBytes
              + " pageSize="
              + pageSizeLocal);
    }
    final var intId = extractFileId(fileId);
    fileId = composeFileId(id, intId);
    if (logicalFiles != null) {
      return orderedShrinkFile(fileId, targetBytes, (int) (targetBytes / pageSizeLocal), clearTail);
    }
    final boolean shrunk = shrinkLegacyFile(fileId, targetBytes, intId, pageSizeLocal);
    if (shrunk && clearTail != null) {
      clearTail.run();
    }
    return shrunk;
  }

  private boolean shrinkLegacyFile(long fileId, long targetBytes, int intId, long pageSizeLocal)
      throws IOException {
    filesLock.acquireWriteLock();
    try {
      checkForClose();

      final var entry = files.acquire(fileId);
      // shrinkFile is only invoked by the recovery-time orphan-truncation orchestrator,
      // which iterates already-open components. A null entry here means the orchestrator
      // dispatched against a fileId that is no longer open — a contract violation worth
      // signalling loudly rather than silently no-op'ing. The orchestrator (in
      // AbstractStorage.truncateOrphansAfterRecovery) wraps each dispatch in a try/catch
      // that absorbs StorageException with a WARN log so a single corrupted component
      // does not poison recovery for the rest of the storage.
      if (entry == null) {
        throw new StorageException(
            storageName,
            "shrinkFile invoked on fileId="
                + intId
                + " but no file entry is open — recovery orchestrator must guarantee the"
                + " file is open before dispatching orphan truncation");
      }
      try {
        final var file = entry.get();
        // Pre-flight no-op: a target greater than or equal to the current
        // AsyncFile.getFileSize() has nothing to drop. The read of getFileSize() is
        // serialised against concurrent allocateSpace / shrink writers by the surrounding
        // filesLock writeLock + the AsyncFile internal exclusiveLock, so this snapshot is
        // stable for the duration of the call.
        if (file.getFileSize() <= targetBytes) {
          // Pre-flight no-op: nothing was truncated. Returning false here (versus true on
          // the real-truncate fall-through below) is derived from this same getFileSize()
          // snapshot held under filesLock.writeLock, so the read-cache orchestrator can
          // skip its purge without reopening a TOCTOU window on a recomputed size compare.
          return false;
        }
        // Drop write-back layer entries at pageIndex >= minPageIndex BEFORE
        // truncating the AsyncFile. If we truncated first, a concurrent periodic
        // flush could write a dirty orphan entry back to disk and re-extend the
        // file past targetBytes. Dirty entries below minPageIndex are preserved
        // (they belong to file regions the truncate does NOT drop and need to
        // survive the next periodic flush).
        final var minPageIndex = (int) (targetBytes / pageSizeLocal);
        removeCachedPages(intId, minPageIndex);
        file.shrink(targetBytes);
        discardRetainedContents(fileId, minPageIndex);
        // Boolean/physical-truncate contract: the true return below is the sole signal
        // LockFreeReadCache.shrinkFile uses to gate its read-cache purge. Pin that the
        // file actually reached targetBytes so a future refactor that reorders the return
        // relative to file.shrink (or inserts an early return between removeCachedPages and
        // the truncate) cannot silently desync the boolean from the physical state. -ea-only,
        // zero production cost; coverage-gate.py excludes assert lines.
        assert file.getFileSize() == targetBytes
            : "shrinkFile returned true but physical size "
                + file.getFileSize()
                + " != target "
                + targetBytes
                + " (boolean/truncate desync breaks the read-cache purge gate)";
        // The file was physically shrunk: signal the read-cache orchestrator to run its
        // range-scoped purge of cached entries at pageIndex >= minPageIndex.
        return true;
      } finally {
        files.release(entry);
      }
    } catch (final java.lang.InterruptedException e) {
      throw BaseException.wrapException(
          new StorageException(storageName, "File shrink was interrupted"),
          e, storageName);
    } finally {
      filesLock.releaseWriteLock();
    }
  }

  private boolean orderedShrinkFile(long fileId, long targetBytes, int minPageIndex,
      @Nullable Runnable clearTail) throws IOException {
    FileLifecycleStep.requireCaller(commitExecutor());
    try (var step = new FileLifecycleStep(storageName, "File shrink")) {
      filesLock.acquireWriteLock();
      try {
        checkForClose();
        final int internalId = extractFileId(fileId);
        rejectCommitDroppedFile(internalId);
        // Growth is excluded by filesLock. First creation publishes only the written extent.
        final var state = logicalFiles.live(internalId);
        if (state != null && state.logicalExtent() <= minPageIndex) {
          return false;
        }
        step.await(submitShrinkStep(fileId, targetBytes, minPageIndex));
      } finally {
        filesLock.releaseWriteLock();
      }
      if (clearTail != null) {
        try {
          clearTail.run();
        } catch (RuntimeException | Error failure) {
          // The overflow wait can consume an interrupt after the shrink step completes.
          for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof InterruptedException) {
              Thread.currentThread().interrupt();
              break;
            }
          }
          throw failure;
        }
      }
      return true;
    }
  }

  Future<Void> submitShrinkStep(long fileId, long targetBytes, int minPageIndex) {
    return commitExecutor().submit(() -> {
      shrinkPageFile(fileId, targetBytes, minPageIndex);
      return null;
    });
  }

  // Earlier writes have completed publication before this step runs on the commitExecutor()
  // thread. Later writes cannot observe the file before its extents have been clamped.
  private void shrinkPageFile(long fileId, long targetBytes, int minPageIndex)
      throws IOException, InterruptedException {
    final int intFileId = extractFileId(fileId);
    rejectCommitDroppedFile(intFileId);
    final var state = logicalFiles.live(intFileId);
    if (state != null && !state.diskPresent()) {
      if (files.get(fileId) == null) {
        if (pageRetentionState.hasRetainedContents(fileId)
            && !Files.notExists(storagePath.resolve(PageFileNames.layout28DiskName(
                state.identity())))) {
          throw new IOException("Cannot confirm absence of pending page file " + intFileId);
        }
        discardPagesForOrderedShrink(intFileId, minPageIndex);
        state.extents().shrink(minPageIndex);
        pageRetentionState.discardAfterRemoval(fileId, minPageIndex);
        return;
      }
      if (pendingCreationHandles.get(intFileId) != state.extents()) {
        throw new IOException("Cannot truncate an unowned pending page file " + intFileId);
      }
    }

    final var entry = acquireFileForShrink(fileId);
    try {
      if (state == null) {
        throw new IOException(
            "Cannot truncate a page file without a live logical entry " + intFileId);
      }
      final var file = entry.get();
      final long reservedBytes = file.getFileSize();
      discardPagesForOrderedShrink(intFileId, minPageIndex);
      file.shrink(Math.min(targetBytes, reservedBytes));
      // A failed channel truncate can leave the wrapper counter at the target. Check the disk
      // length before lowering extents or discarding protection, including on retry.
      if (file.getUnderlyingFileSize() > targetBytes) {
        throw new IOException(
            "Page file " + intFileId + " still exceeds " + targetBytes + " bytes after shrink");
      }
      state.extents().shrink(minPageIndex);
      pageRetentionState.discardAfterRemoval(fileId, minPageIndex);
    } finally {
      files.release(entry);
    }
  }

  private void discardPagesForOrderedShrink(int intFileId, int minPageIndex) {
    try {
      doRemoveCachePages(intFileId, minPageIndex);
    } catch (Exception | Error failure) {
      // Discard declares no checked exceptions. Catch Exception to include any checked failures.
      // Keep the original behind a wrapper to avoid the HighLevelException shortcut.
      throw FileLifecycleStep.fileWorkFailure(storageName, "File data removal",
          new ExecutionException("File data removal failed", failure));
    }
  }

  private ClosableEntry<Long, File> acquireFileForShrink(long fileId) throws InterruptedException {
    final var entry = files.acquire(fileId);
    // Recovery dispatches shrink only for open components. A missing handle is not a no-op.
    if (entry == null) {
      throw new StorageException(
          storageName,
          "shrinkFile invoked on fileId="
              + extractFileId(fileId)
              + " but no file entry is open — recovery orchestrator must guarantee the"
              + " file is open before dispatching orphan truncation");
    }
    return entry;
  }

  @Override
  public boolean fileIdsAreEqual(final long firsId, final long secondId) {
    final var firstIntId = extractFileId(firsId);
    final var secondIntId = extractFileId(secondId);

    return firstIntId == secondIntId;
  }

  @Override
  public void renameFile(long fileId, final String newFileName) throws IOException {
    if (logicalFiles != null) {
      throw new StorageException(storageName, "Layout 31 page files cannot be renamed: "
          + newFileName);
    }
    final var intId = extractFileId(fileId);
    fileId = composeFileId(id, intId);

    filesLock.acquireWriteLock();
    try {
      checkForClose();

      final var entry = files.acquire(fileId);

      if (entry == null) {
        return;
      }

      final String oldOsFileName;
      final var newOsFileName = createInternalFileName(newFileName, intId);

      try {
        final var file = entry.get();
        oldOsFileName = file.getName();

        final var newFile = storagePath.resolve(newOsFileName);
        file.renameTo(newFile);
      } finally {
        files.release(entry);
      }

      final var oldFileName = idNameMap.get(intId);

      nameIdMap.remove(oldFileName);
      nameIdMap.put(newFileName, intId);

      idNameMap.put(intId, newFileName);

      writeNameIdEntry(new NameFileIdEntry(oldFileName, -1, oldOsFileName), false);
      writeNameIdEntry(new NameFileIdEntry(newFileName, intId, newOsFileName), true);
    } catch (final java.lang.InterruptedException e) {
      throw BaseException.wrapException(
          new StorageException(storageName, "Rename of file was interrupted"),
          e, storageName);
    } finally {
      filesLock.releaseWriteLock();
    }
  }

  private void stopFlush() {
    stopFlush = true;

    // Capture the current scheduled future. The periodic flush task checks
    // stopFlush at the start, between flush phases, and before re-scheduling,
    // so it will exit promptly once we set the flag.
    final var future = flushFuture;

    for (final var completionLatch : triggeredTasks.values()) {
      try {
        if (!completionLatch.await(shutdownTimeout, TimeUnit.MILLISECONDS)) {
          throw new WriteCacheException(storageName,
              "Can not shutdown data flush for storage " + storageName);
        }
      } catch (final java.lang.InterruptedException e) {
        throw BaseException.wrapException(
            new WriteCacheException(storageName,
                "Flush of the data for storage " + storageName + " has been interrupted"),
            e, storageName);
      }
    }

    if (future != null) {
      // Wait for the periodic flush to complete. We must NOT call cancel(false)
      // before get(): FutureTask's state remains NEW while the callable is
      // executing, so cancel(false) would transition it to CANCELLED even though
      // the task is still running. get() on a CANCELLED future throws
      // CancellationException immediately without waiting for the task to finish,
      // causing a race where acquired direct memory buffers have not yet been
      // released when the shutdown leak detector runs.
      //
      // Instead we rely on the stopFlush flag: the periodic flush checks it at
      // the start, between flush phases, and in the finally block (skipping
      // re-schedule). If the task hasn't started, it will start and exit
      // immediately. If it's mid-flush, it will finish the current phase and
      // exit at the next checkpoint. get() waits for this to complete.
      try {
        future.get(shutdownTimeout, TimeUnit.MILLISECONDS);
      } catch (final java.lang.InterruptedException e) {
        Thread.currentThread().interrupt();
      } catch (final CancellationException e) {
        // The future may have been cancelled by a concurrent close() call;
        // in that case the task either never started or already completed.
      } catch (final ExecutionException e) {
        throw BaseException.wrapException(
            new WriteCacheException(storageName,
                "Error in execution of data flush for storage " + storageName),
            e, storageName);
      } catch (final TimeoutException e) {
        throw BaseException.wrapException(
            new WriteCacheException(storageName,
                "Can not shutdown data flush for storage " + storageName),
            e, storageName);
      }
    }

    // Quiescent-point invariant check for the exclusive-write accounting.
    //
    // What "quiescent" does and does not mean here. It is FLUSH-side quiescence only, and it
    // rests on the three things this method just did: stopFlush is set (so a periodic flush
    // exits at its entry guard), every triggered ExclusiveFlushTask's completionLatch has been
    // awaited, and the periodic flushFuture has been awaited. Storage shutdown, including
    // forced close, also holds the state write lock. It first drains operations holding state
    // read mode or a commit window under state write mode.
    // This cache method does not acquire that lock itself, so its local invariant relies on
    // flush-side quiescence rather than assuming storage lifecycle exclusion.
    //
    // The assertions in flushExclusivePagesIfNeeded and the exclusive-flush task sample this
    // counter while flushing is running. They cannot check its final value after the flush
    // workers stop. This assertion checks that shutdown state and the invariant the clamp
    // protects. Reporting a violation here is cheaper than the silent back-pressure loss it
    // would otherwise cause later.
    //
    // It is here rather than inside doRemoveCachePages because an assertion firing in the purge
    // aborts it mid-loop — leaking a PageFrame, orphaning a writeCachePages entry whose listener
    // was already nulled, and throwing out of deleteFile after the dirty pages were
    // dropped but the file was not removed — which is strictly worse than the leak being fixed.
    // removeExclusiveWritePage clamps and logs there instead.
    //
    // A failure here means some path other than removeExclusiveWritePage (which cannot go
    // negative by construction) drove the counter below zero; the prime suspect would be the
    // unconditional decrement in removeOnlyWriters. -ea only; coverage-gate.py excludes
    // assert lines, so this costs nothing in production.
    assert exclusiveWriteCacheSize.get() >= 0
        : "exclusiveWriteCacheSize is negative ("
            + exclusiveWriteCacheSize.get()
            + ") at flush shutdown for storage "
            + storageName;
  }

  @FunctionalInterface
  public interface CloseAction {
    void run() throws IOException;
  }

  private enum ClosePolicy {
    ORDINARY, KEEP_RECOVERY_FILES, STRICT
  }

  private record CloseResult(long[] closedIds, boolean recoveryReleaseAuthorized) {
  }

  /**
   * Closes a cache with logical page files under storage lifecycle exclusion. This strict close
   * is for layout 31 disk storage. Only disk storage shutdown calls it in production. Other
   * layouts use {@link #close()}.
   *
   * @param drainReadCache drains read cache entries for this storage before the terminal page flush
   * @param confirmWal confirms that the WAL's flushed position reaches the end sampled after the
   *     second write freeze. With forces disabled, a flush can advance that position without
   *     forcing files. A null callback or a failed confirmation prevents recovery file release.
   * @param recordForceFailure records a required force failure
   * @param forceWasInterrupted identifies interruptions in failures checked before resource close.
   *     The force failure recorder does not record failures classified as interruptions.
   * @param storageInError reports whether storage is in an error state at the release decision
   * @return {@code true} only if this close authorized recovery file release. Disk storage
   *     requires this result before it can publish the clean marker.
   */
  public boolean closeForShutdown(Runnable drainReadCache, @Nullable CloseAction confirmWal,
      Consumer<Throwable> recordForceFailure, Predicate<Throwable> forceWasInterrupted,
      BooleanSupplier storageInError) throws IOException {
    if (closed || confirmWal == null) {
      drainReadCache.run();
      closeOrdinarily(ClosePolicy.KEEP_RECOVERY_FILES);
      return false;
    }

    deferDwlCleanup = true;
    Exception failure = null;
    boolean drained = false;
    try {
      // Wait for queued initialization before setting the writer's stop flag.
      pauseBackgroundFlush();
      stopFlush();
      if (Thread.currentThread().isInterrupted()) {
        throw new InterruptedException();
      }
    } catch (Exception | Error e) {
      failure = addCloseFailure(failure, e);
    }
    checkCloseInterrupted(failure, forceWasInterrupted);

    if (failure == null) {
      try {
        confirmWal.run();
      } catch (Exception | Error e) {
        failure = addCloseFailure(failure, e);
      }
    }
    try {
      drainReadCache.run();
      drained = true;
    } catch (Exception | Error e) {
      failure = addCloseFailure(failure, e);
    }
    checkCloseInterrupted(failure, forceWasInterrupted);

    if (failure == null) {
      try {
        finishShutdownWrites(recordForceFailure);
      } catch (WriteCacheException e) {
        failure = e;
      } catch (Exception | Error e) {
        failure = addCloseFailure(failure, e);
      }
    }
    checkCloseInterrupted(failure, forceWasInterrupted);

    // A failed drain can leave a pinned frame. Discard would wait for it on the shared writer.
    if (failure != null && drained) {
      try {
        discardShutdownPages();
      } catch (Exception | Error e) {
        failure = addCloseFailure(failure, e);
      }
      checkCloseInterrupted(failure, forceWasInterrupted);
    }
    return closeResources(ClosePolicy.STRICT, failure, storageInError).recoveryReleaseAuthorized();
  }

  @Override
  public long[] close() throws IOException {
    return closeOrdinarily(ClosePolicy.ORDINARY).closedIds();
  }

  private CloseResult closeOrdinarily(ClosePolicy policy) throws IOException {
    if (!closed) {
      deferDwlCleanup = true;
    }
    if (logicalFiles == null) {
      flush();
    } else {
      flushAll(FileFlushMode.LEGACY_CLOSE);
    }
    stopFlush();

    // A failed open admits no page writers. Release its handles without final synchronization.
    if (!closed) {
      // This task also drains submissions without a completion waiter.
      final var barrier = commitExecutor().submit(() -> {
        if (logicalFiles != null) {
          deleteCoveredHiddenFiles();
        }
        synchronizeDataFilesForClose();
        if (logicalFiles != null && !writeCachePages.isEmpty()) {
          throw new IOException("Cannot close while logical pages await publication");
        }
        if (flushError != null) {
          throw BaseException.wrapException(
              new WriteCacheException(storageName, "Background flush failed before close"),
              flushError, storageName);
        }
        // An unreported write outcome is unknown, so its retained page may still be unresolved.
        if (pageRetentionState.hasUnresolvedPages()
            || pageRetentionState.hasPendingSynchronization()
            || !pageRetentionState.retainedSegments().isEmpty()) {
          throw new WriteCacheException(storageName,
              "Cannot close write cache while retained pages await a successful write or synchronization");
        }
        return null;
      });
      try {
        barrier.get();
      } catch (final InterruptedException e) {
        Thread.currentThread().interrupt();
        throw BaseException.wrapException(
            new WriteCacheException(storageName, "Write-cache close was interrupted"), e,
            storageName);
      } catch (final ExecutionException e) {
        throw BaseException.wrapException(
            new WriteCacheException(storageName, "Write-cache close safety check failed"),
            e.getCause(), storageName);
      }
    }

    return closeResources(policy, null, null);
  }

  private CloseResult closeResources(ClosePolicy policy, @Nullable Exception failure,
      @Nullable BooleanSupplier storageInError) throws IOException {
    final boolean strict = policy == ClosePolicy.STRICT;
    filesLock.acquireWriteLock();
    try {
      if (closed) {
        // Registry loading can fail after opening some handles. No page writers were admitted.
        // Close those handles without persisting the incomplete inventory.
        for (var fileId : liveFileIds()) {
          if (fileId >= 0) {
            long externalId = composeFileId(id, fileId);
            if (files.get(externalId) != null) {
              if (!files.close(externalId)) {
                throw new StorageException(storageName, "File is still in use: " + externalId);
              }
              files.remove(externalId);
            }
          }
        }
        if (logicalFiles != null) {
          logicalFiles.clear();
        }
        if (doubleWriteLogOpenAttempted) {
          doubleWriteLog.closeAfterFailedOpen();
          doubleWriteLogOpenAttempted = false;
        }
        return new CloseResult(new long[0], false);
      }

      final var fileIds = shutdownFileIds(strict);

      final var closedIds = new LongArrayList(1_000);
      final var idFileNameMap = new Int2ObjectOpenHashMap<String>(1_000);

      if (!strict && logicalFiles != null && !unpublishedFileIds.isEmpty()) {
        final var iterator = unpublishedFileIds.intIterator();
        while (iterator.hasNext()) {
          final var fileId = externalFileId(iterator.nextInt());
          if (!files.close(fileId)) {
            throw new StorageException(storageName, "Unpublished file is still in use: " + fileId);
          }
          final var handle = files.get(fileId);
          try {
            files.remove(fileId);
          } finally {
            // Removal can throw after detaching the handle while draining eviction work.
            if (handle == null || files.get(fileId) != handle) {
              iterator.remove();
            }
          }
        }
      }

      // A failed terminal task may have released a hidden handle before reporting failure.
      boolean keepOwnership = strict && failure != null;
      for (final var intFileId : fileIds) {
        if (intFileId < 0) {
          continue;
        }
        final var extId = composeFileId(id, intFileId);
        final var file = files.get(extId);
        if (logicalFiles != null && file == null) {
          continue;
        }

        if (strict) {
          try {
            closeShutdownHandle(extId);
          } catch (Exception | Error e) {
            failure = addCloseFailure(failure, e);
            keepOwnership = true;
            try {
              // The channel release may have succeeded on retry without closing the entry.
              if (file.isOpen()) {
                continue;
              }
              closeShutdownHandle(extId);
            } catch (Exception | Error reconcileFailure) {
              failure = addCloseFailure(failure, reconcileFailure);
              continue;
            }
          }
        } else {
          idFileNameMap.put(intFileId.intValue(), file.getName());
          if (!files.close(extId)) {
            throw new StorageException(storageName, "File is still in use: " + extId);
          }
        }
        closedIds.add(extId);
      }

      if (logicalFiles == null) {
        final var nameIdMapBackupPath = storagePath.resolve(NAME_ID_MAP_V2_BACKUP);
        try (final var nameIdMapHolder =
            FileChannel.open(
                nameIdMapBackupPath,
                StandardOpenOption.CREATE,
                StandardOpenOption.READ,
                StandardOpenOption.WRITE)) {
          nameIdMapHolder.truncate(0);

          for (final var entry : nameIdMap.entrySet()) {
            final String fileName;

            if (entry.getValue() >= 0) {
              fileName = idFileNameMap.get(entry.getValue().intValue());
            } else {
              fileName = entry.getKey();
            }

            writeNameIdEntry(
                nameIdMapHolder,
                new NameFileIdEntry(entry.getKey(), entry.getValue(), fileName),
                false);
          }

          if (callFsync) {
            nameIdMapHolder.force(true);
          }
        }

        try {
          Files.move(
              nameIdMapBackupPath,
              nameIdMapHolderPath,
              StandardCopyOption.REPLACE_EXISTING,
              StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
          Files.move(nameIdMapBackupPath, nameIdMapHolderPath, StandardCopyOption.REPLACE_EXISTING);
        }
      }

      boolean keepRecoveryFiles = false;
      if (!strict) {
        keepRecoveryFiles = retainsRecoveryFiles() || policy == ClosePolicy.KEEP_RECOVERY_FILES;
        closeDwl(keepRecoveryFiles);
      }

      for (final var closedId : closedIds) {
        if (strict) {
          try {
            files.remove(closedId);
          } catch (Exception | Error e) {
            failure = addCloseFailure(failure, e);
            // Keep ownership evidence even if removal already detached the handle.
            keepOwnership = true;
          }
        } else {
          files.remove(closedId);
        }
      }

      // Non-durable side files are intentionally preserved on clean shutdown so that
      // crash recovery can identify and delete non-durable files if the next startup
      // follows a crash. On clean open, initNameIdMapping() reads the side files to
      // restore the nonDurableFileIds set; on crash recovery, recoverIfNeeded() calls
      // deleteNonDurableFilesOnRecovery() which reads the same set and deletes the files.
      //
      // Best-effort final persist of non-durable state. Every mutation already writes
      // the registry, so this is redundant in the normal case. If it fails, the side
      // files still reflect the state from the last successful mutation write.
      try {
        writeNonDurableRegistry();
      } catch (final IOException e) {
        logger.warn("Failed to write non-durable registry during close", e);
      } catch (RuntimeException | Error e) {
        if (!strict) {
          throw e;
        }
        failure = addCloseFailure(failure, e);
      }

      if (strict) {
        // Release can fail after the handle has closed or detached. Sample after unregister.
        keepRecoveryFiles = failure != null || retainsRecoveryFiles()
            || storageInError.getAsBoolean();
        failure = closeShutdownDwl(keepRecoveryFiles, failure);
      }

      if (logicalFiles == null) {
        nameIdMap.clear();
        idNameMap.clear();
      } else if (!keepOwnership) {
        pendingCreationHandles.clear();
        unpublishedFileIds.clear();
        logicalFiles.clear();
      }
      nonDurableFileIds = new IntOpenHashSet();
      closed = true;

      if (failure instanceof RuntimeException runtimeFailure) {
        throw runtimeFailure;
      }
      if (failure != null) {
        throw (IOException) failure;
      }
      return new CloseResult(closedIds.toLongArray(), !keepRecoveryFiles);
    } finally {
      filesLock.releaseWriteLock();
    }
  }

  private void closeDwl(boolean keepRecoveryFiles) throws IOException {
    if (keepRecoveryFiles) {
      doubleWriteLog.closeKeepingSegments();
    } else {
      doubleWriteLog.close();
    }
    doubleWriteLogOpenAttempted = false;
  }

  private @Nullable Exception closeShutdownDwl(boolean keepRecoveryFiles,
      @Nullable Exception failure) {
    try {
      closeDwl(keepRecoveryFiles);
    } catch (Exception | Error e) {
      failure = addCloseFailure(failure, e);
      if (keepRecoveryFiles) {
        try {
          // Retry only the non-deleting close after a channel release failure.
          closeDwl(true);
        } catch (Exception | Error retryFailure) {
          failure = addCloseFailure(failure, retryFailure);
        }
      }
    }
    return failure;
  }

  private void finishShutdownWrites(Consumer<Throwable> recordForceFailure) throws IOException {
    final var terminal = commitExecutor().submit(() -> {
      doExecuteFileFlush(new IntOpenHashSet(liveFileIds()), FileFlushMode.CONFIRMED_CLOSE);
      deleteCoveredHiddenFiles(true);
      synchronizeDataFilesForClose(recordForceFailure);
      if (!writeCachePages.isEmpty() || earliestNotWrittenSegment() != null
          || pageRetentionState.hasUnresolvedPages()
          || pageRetentionState.hasPendingSynchronization()
          || !pageRetentionState.retainedSegments().isEmpty()) {
        throw new IOException("Cannot close write cache with unwritten or unsynchronized pages");
      }
      return null;
    });
    try {
      terminal.get();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("Write-cache close was interrupted", e);
    } catch (ExecutionException e) {
      throw BaseException.wrapException(
          new WriteCacheException(storageName, "File flush was abnormally terminated"), e,
          storageName);
    }
    if (callFsync) {
      ChangedPageTrackerFile.forceDirectoryForClose(storagePath, recordForceFailure);
    }
  }

  private void discardShutdownPages() throws IOException, InterruptedException, ExecutionException {
    var discard = commitExecutor().submit(() -> {
      Exception failure = null;
      var fileIds = new IntOpenHashSet();
      writeCachePages.keySet().forEach(key -> fileIds.add(key.fileId));
      for (int fileId : fileIds) {
        try {
          doRemoveCachePages(fileId, 0);
        } catch (Exception | Error e) {
          failure = addCloseFailure(failure, e);
        }
      }
      return failure;
    });
    final Exception failure;
    try {
      failure = discard.get();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw e;
    }
    if (failure != null) {
      throw (IOException) failure;
    }
  }

  private static void checkCloseInterrupted(@Nullable Exception failure,
      Predicate<Throwable> forceWasInterrupted) throws IOException {
    if (Thread.currentThread().isInterrupted()
        || (failure != null && forceWasInterrupted.test(failure))) {
      throw new IOException("Write-cache close was interrupted", failure);
    }
  }

  private static Exception addCloseFailure(@Nullable Exception first, Throwable later) {
    if (first == null) {
      return new IOException("Write-cache close safety check failed", later);
    }
    if (first != later && first.getCause() != later) {
      first.addSuppressed(later);
    }
    return first;
  }

  private void closeShutdownHandle(long fileId) {
    if (!files.close(fileId, this::closeWithoutSynchronization)) {
      throw new StorageException(storageName, "File is still in use: " + fileId);
    }
  }

  private void closeWithoutSynchronization(File file) {
    try {
      ((AsyncFile) file).closeWithoutSynchronization();
    } catch (IOException e) {
      throw BaseException.wrapException(
          new WriteCacheException(storageName, "Cannot release data file " + file.getName()),
          e, storageName);
    }
  }

  private void checkForClose() {
    if (closed) {
      throw new StorageException(storageName, "Write cache is closed and can not be used");
    }
  }

  @Override
  public void close(long fileId, final boolean flush) {
    if (logicalFiles != null) {
      orderedCloseFile(fileId, flush);
      return;
    }

    final var intId = extractFileId(fileId);
    fileId = composeFileId(id, intId);

    filesLock.acquireWriteLock();
    try {
      checkForClose();

      if (flush) {
        flush(intId);
      } else {
        removeCachedPages(intId);
      }

      if (!files.close(fileId)) {
        throw new StorageException(storageName,
            "Can not close file with id " + internalFileId(fileId) + " because it is still in use");
      }
    } finally {
      filesLock.releaseWriteLock();
    }
  }

  private void orderedCloseFile(long fileId, boolean flush) {
    final int intFileId = extractFileId(fileId);
    fileId = composeFileId(id, intFileId);
    FileLifecycleStep.requireCaller(commitExecutor());
    final var operation = flush ? "File flush" : "File data removal";
    try (var step = new FileLifecycleStep(storageName, operation)) {
      filesLock.acquireWriteLock();
      try {
        if (isCommitDroppedFile(intFileId)) {
          // Check writer failures without retiring the retained handle.
          if (flush) {
            checkForClose();
            flushSelected(fileId, false);
          }
          return;
        }
        checkForClose();
        step.awaitClose(submitCloseStep(fileId, intFileId, flush, operation));
      } finally {
        filesLock.releaseWriteLock();
      }
    }
  }

  Future<Void> submitCloseStep(long fileId, int intFileId, boolean flush, String operation) {
    return commitExecutor().submit(() -> {
      try {
        if (flush) {
          executeFileFlush(new IntOpenHashSet(new int[] {intFileId}));
        } else {
          doRemoveCachePages(intFileId, 0);
        }
      } catch (IOException | InterruptedException | RuntimeException | Error failure) {
        throw FileLifecycleStep.fileWorkFailure(storageName, operation,
            new ExecutionException(operation + " failed", failure));
      }

      // Close on the writer without dropping registration or pending ownership.
      if (!files.close(fileId)) {
        throw FileLifecycleStep.closeInUse(storageName, intFileId);
      }
      return null;
    });
  }

  @Nullable @Override
  public String restoreFileById(final long fileId) throws IOException {
    if (usesLogicalPageFiles()) {
      // Deleted map entries never authorize creation of logical page files.
      return null;
    }
    final var intId = extractFileId(fileId);
    filesLock.acquireWriteLock();
    try {
      checkForClose();

      for (final var entry : nameIdMap.entrySet()) {
        if (entry.getValue() == -intId) {
          addFile(entry.getKey(), fileId);
          return entry.getKey();
        }
      }
    } finally {
      filesLock.releaseWriteLock();
    }

    return null;
  }

  @Override
  public PageDataVerificationError[] checkStoredPages(
      final CommandOutputListener commandOutputListener) {
    final var notificationTimeOut = 5000;

    final List<PageDataVerificationError> errors = new ArrayList<>(0);

    filesLock.acquireWriteLock();
    try {
      checkForClose();

      for (final var intId : liveFileIds()) {
        if (intId < 0) {
          continue;
        }

        checkFileStoredPages(commandOutputListener, notificationTimeOut, errors, intId);
      }

      return errors.toArray(new PageDataVerificationError[0]);
    } catch (final java.lang.InterruptedException e) {
      throw BaseException.wrapException(new StorageException(storageName, "Thread was interrupted"),
          e, storageName);
    } finally {
      filesLock.releaseWriteLock();
    }
  }

  private void checkFileStoredPages(
      final CommandOutputListener commandOutputListener,
      @SuppressWarnings("SameParameterValue") final int notificationTimeOut,
      final List<PageDataVerificationError> errors,
      final Integer intId)
      throws java.lang.InterruptedException {
    boolean fileIsCorrect;
    final var externalId = composeFileId(id, intId);
    if (logicalFiles != null) {
      flush(intId);
      if (!logicalFiles.live(intId).diskPresent()) {
        return;
      }
    }
    final var entry = files.acquire(externalId);
    final var fileClassic = entry.get();
    final var fileName = fileNameById(externalFileId(intId));

    try {
      if (commandOutputListener != null) {
        commandOutputListener.onMessage("Flashing file " + fileName + "... ");
      }
      if (logicalFiles == null) {
        flush(intId);
      }

      if (commandOutputListener != null) {
        commandOutputListener.onMessage(
            "Start verification of content of " + fileName + "file ...\n");
      }

      var time = System.currentTimeMillis();

      final var state = logicalFiles == null ? null : logicalFiles.live(intId);
      final var filledUpTo = state == null ? fileClassic.getFileSize()
          : state.diskExtent() * pageSize;
      fileIsCorrect = true;

      for (long pos = 0; pos < filledUpTo; pos += pageSize) {
        var checkSumIncorrect = false;
        var magicNumberIncorrect = false;

        final var data = new byte[pageSize];

        final var pointer = bufferPool.acquireDirect(true, Intention.CHECK_FILE_STORAGE);
        try {
          final var byteBuffer = pointer.getNativeByteBuffer();
          fileClassic.read(pos, byteBuffer, true);
          byteBuffer.rewind();
          byteBuffer.get(data);
        } finally {
          bufferPool.release(pointer);
        }

        final var magicNumber =
            LongSerializer.deserializeNative(data, MAGIC_NUMBER_OFFSET);

        if (magicNumber != MAGIC_NUMBER_WITH_CHECKSUM
            && magicNumber != MAGIC_NUMBER_WITHOUT_CHECKSUM
            && magicNumber != MAGIC_NUMBER_WITH_CHECKSUM_ENCRYPTED
            && magicNumber != MAGIC_NUMBER_WITHOUT_CHECKSUM_ENCRYPTED) {
          magicNumberIncorrect = true;
          if (commandOutputListener != null) {
            commandOutputListener.onMessage(
                "Error: Magic number for page "
                    + (pos / pageSize)
                    + " in file '"
                    + fileName
                    + "' does not match!\n");
          }
          fileIsCorrect = false;
        }

        if (magicNumber != MAGIC_NUMBER_WITHOUT_CHECKSUM) {
          final var storedCRC32 =
              IntegerSerializer.deserializeNative(data, CHECKSUM_OFFSET);

          final var crc32 = new CRC32();
          crc32.update(
              data, PAGE_OFFSET_TO_CHECKSUM_FROM, data.length - PAGE_OFFSET_TO_CHECKSUM_FROM);
          final var calculatedCRC32 = (int) crc32.getValue();

          if (storedCRC32 != calculatedCRC32) {
            checkSumIncorrect = true;
            if (commandOutputListener != null) {
              commandOutputListener.onMessage(
                  "Error: Checksum for page "
                      + (pos / pageSize)
                      + " in file '"
                      + fileName
                      + "' is incorrect!\n");
            }
            fileIsCorrect = false;
          }
        }

        if (magicNumberIncorrect || checkSumIncorrect) {
          errors.add(
              new PageDataVerificationError(
                  magicNumberIncorrect, checkSumIncorrect, pos / pageSize, fileName));
        }

        if (commandOutputListener != null
            && System.currentTimeMillis() - time > notificationTimeOut) {
          time = notificationTimeOut;
          commandOutputListener.onMessage((pos / pageSize) + " pages were processed...\n");
        }
      }
    } catch (final IOException ioe) {
      if (commandOutputListener != null) {
        commandOutputListener.onMessage(
            "Error: Error during processing of file '"
                + fileName
                + "'. "
                + ioe.getMessage()
                + "\n");
      }

      fileIsCorrect = false;
    } finally {
      files.release(entry);
    }

    if (!fileIsCorrect) {
      if (commandOutputListener != null) {
        commandOutputListener.onMessage(
            "Verification of file '" + fileName + "' is finished with errors.\n");
      }
    } else {
      if (commandOutputListener != null) {
        commandOutputListener.onMessage(
            "Verification of file '" + fileName + "' is successfully finished.\n");
      }
    }
  }

  @Nullable private Throwable awaitDeletionBarrierAndReleaseHiddenHandles(
      FileLifecycleStep step, LongArrayList result) throws IOException {
    FileLifecycleStep.requireCaller(commitExecutor());
    try {
      step.await(submitDeletionBarrier());
    } catch (java.util.concurrent.RejectedExecutionException rejection) {
      throw BaseException.wrapException(
          new WriteCacheException(storageName, "Storage deletion barrier was rejected"),
          rejection, storageName);
    }

    Throwable failure = null;
    filesLock.acquireWriteLock();
    try {
      checkForClose();
      for (int internalId : logicalFiles.hiddenIds()) {
        final long fileId = externalFileId(internalId);
        if (files.get(fileId) != null) {
          try {
            // If close fails, leave the handle registered and continue with the remaining ids.
            closeHiddenHandle(fileId);
            files.remove(fileId);
            result.add(fileId);
          } catch (RuntimeException | Error cleanupFailure) {
            failure = accumulateDeletionFailure(failure, cleanupFailure);
          }
        }
      }
    } finally {
      filesLock.releaseWriteLock();
    }
    return failure;
  }

  @Nullable private static Throwable accumulateDeletionFailure(
      @Nullable Throwable first, @Nullable Throwable later) {
    if (first == null) {
      return later;
    }
    if (later != null && first != later) {
      first.addSuppressed(later);
    }
    return first;
  }

  Future<?> submitDeletionBarrier() {
    return commitExecutor().submit(() -> {
      // This task does no work. The writer runs tasks in order.
      // When this task finishes, every task accepted before it has finished.
      // That includes a periodic cycle still deleting files after an interrupted stopFlush().
    });
  }

  private long[] deleteLogicalCache() throws IOException {
    // Stop the periodic flush FIRST so the single-threaded commitExecutor is free
    // for DeleteFileTask submissions below. Without this, delete() can deadlock:
    // the main thread holds filesLock write lock and blocks on future.get(), while
    // a PeriodicFlushTask occupying the same single-threaded executor cannot
    // complete (e.g., stuck in writePageChunksToFiles retry loop or waiting on a
    // resource held by the main thread).
    final var result = new LongArrayList(1_024);
    // Report a barrier wait interruption only after cleanup. In particular, do not let
    // a hidden handle failure or a barrier wait interruption skip healthy live files.
    try (var step = new FileLifecycleStep(storageName, "Storage deletion barrier")) {
      Throwable failure = null;
      try {
        stopFlush();
      } catch (RuntimeException | Error stopFailure) {
        failure = stopFailure;
      }

      final boolean stopped = failure == null;
      try {
        // Even a failed stop can leave a pass in flight. Drain accepted writer work
        // before releasing this storage's hidden handles.
        failure = accumulateDeletionFailure(failure,
            awaitDeletionBarrierAndReleaseHiddenHandles(step, result));
        if (stopped) {
          deleteLiveFilesAndMetadata(result);
        }
      } catch (IOException | RuntimeException | Error later) {
        failure = accumulateDeletionFailure(failure, later);
      }

      switch (failure) {
        case null -> {
          return result.toLongArray();
        }
        case IOException io -> throw io;
        case RuntimeException runtime -> throw runtime;
        case Error error -> throw error;
        default -> throw new AssertionError(failure);
      }
    }
  }

  private void deleteLiveFilesAndMetadata(LongArrayList result) throws IOException {
    filesLock.acquireWriteLock();
    try {
      checkForClose();

      for (final int internalFileId : liveFileIds()) {
        if (internalFileId < 0) {
          continue;
        }

        final var externalId = composeFileId(id, internalFileId);

        final RawPair<String, String> file;
        final var future =
            commitExecutor().submit(new DeleteFileTask(this, externalId));
        try {
          file = future.get();
        } catch (final java.lang.InterruptedException e) {
          throw BaseException.wrapException(
              new ThreadInterruptedException("File data removal was interrupted"), e, storageName);
        } catch (final Exception e) {
          throw BaseException.wrapException(
              new WriteCacheException(storageName, "File data removal was abnormally terminated"),
              e, storageName);
        }

        if (file != null) {
          result.add(externalId);
        }
      }

      Files.deleteIfExists(storagePath.resolve(NON_DURABLE_FILES));
      Files.deleteIfExists(storagePath.resolve(NON_DURABLE_FILES_SHADOW));
      nonDurableFileIds = new IntOpenHashSet();
    } finally {
      filesLock.releaseWriteLock();
    }

    doubleWriteLog.close();
  }

  @Override
  public long[] delete() throws IOException {
    if (logicalFiles != null) {
      return deleteLogicalCache();
    }
    // Stop the periodic flush FIRST so the single-threaded commitExecutor is free
    // for DeleteFileTask submissions below. Without this, delete() can deadlock:
    // the main thread holds filesLock write lock and blocks on future.get(), while
    // a PeriodicFlushTask occupying the same single-threaded executor cannot
    // complete (e.g., stuck in writePageChunksToFiles retry loop or waiting on a
    // resource held by the main thread).
    stopFlush();

    final var result = new LongArrayList(1_024);
    filesLock.acquireWriteLock();
    try {
      checkForClose();

      for (final int internalFileId : nameIdMap.values()) {
        if (internalFileId < 0) {
          continue;
        }

        final var externalId = composeFileId(id, internalFileId);

        final RawPair<String, String> file;
        final var future =
            commitExecutor().submit(new DeleteFileTask(this, externalId));
        try {
          file = future.get();
        } catch (final java.lang.InterruptedException e) {
          throw BaseException.wrapException(
              new ThreadInterruptedException("File data removal was interrupted"), e, storageName);
        } catch (final Exception e) {
          throw BaseException.wrapException(
              new WriteCacheException(storageName, "File data removal was abnormally terminated"),
              e, storageName);
        }

        if (file != null) {
          result.add(externalId);
        }
      }

      if (nameIdMapHolderPath != null) {
        if (Files.exists(nameIdMapHolderPath)) {
          Files.delete(nameIdMapHolderPath);
        }

        nameIdMapHolderPath = null;
      }

      // Delete non-durable side files alongside name-id map deletion
      Files.deleteIfExists(storagePath.resolve(NON_DURABLE_FILES));
      Files.deleteIfExists(storagePath.resolve(NON_DURABLE_FILES_SHADOW));
      nonDurableFileIds = new IntOpenHashSet();
    } finally {
      filesLock.releaseWriteLock();
    }

    doubleWriteLog.close();

    return result.toLongArray();
  }

  @Override
  public String fileNameById(final long fileId) {
    final var intId = extractFileId(fileId);

    if (logicalFiles != null) {
      final var state = logicalFiles.live(intId);
      return state == null ? null : PageFileNames.layout28(state.identity());
    }
    return idNameMap.get(intId);
  }

  @Nullable @Override
  public String nativeFileNameById(final long fileId) {
    if (logicalFiles != null) {
      final var state = logicalFiles.live(extractFileId(fileId));
      return state == null ? null : PageFileNames.layout28DiskName(state.identity());
    }
    final var fileClassic = files.get(fileId);
    if (fileClassic != null) {
      return fileClassic.getName();
    }

    return null;
  }

  @Override
  public int getId() {
    return id;
  }

  private static void openFile(String storageName, final File fileClassic) {
    if (fileClassic.exists()) {
      if (!fileClassic.isOpen()) {
        fileClassic.open();
      }
    } else {
      throw new StorageException(storageName, "File " + fileClassic + " does not exist.");
    }
  }

  private static void createFile(final File fileClassic, final boolean callFsync)
      throws IOException {
    createFile(fileClassic, callFsync, false);
  }

  private static void createFile(final File fileClassic, final boolean callFsync,
      final boolean exclusive) throws IOException {
    try {
      if (exclusive || !fileClassic.exists()) {
        fileClassic.create();
      } else {
        if (!fileClassic.isOpen()) {
          fileClassic.open();
        }
        fileClassic.shrink(0);
        if (callFsync && fileClassic instanceof AsyncFile asyncFile) {
          // An earlier attempt can leave an empty file without ever forcing it.
          asyncFile.markForSynchronization();
        }
      }

      if (callFsync) {
        fileClassic.synch();
      }
    } catch (IOException | RuntimeException | Error failure) {
      // The caller registers the file only after this method returns. Do not orphan its handle.
      try {
        if (fileClassic.isOpen()) {
          if (fileClassic instanceof AsyncFile asyncFile) {
            asyncFile.closeAfterFailedCreate();
          } else {
            fileClassic.close();
          }
        }
      } catch (IOException | RuntimeException | Error closeFailure) {
        failure.addSuppressed(closeFailure);
      }
      throw failure;
    }
  }

  private void initNameIdMapping() throws IOException, java.lang.InterruptedException {
    if (!Files.exists(storagePath)) {
      Files.createDirectories(storagePath);
    }

    final var nameIdMapHolderV1 = storagePath.resolve(NAME_ID_MAP_V1);
    final var nameIdMapHolderV2 = storagePath.resolve(NAME_ID_MAP_V2);
    final var nameIdMapHolderV3 = storagePath.resolve(NAME_ID_MAP_V3);

    if (Files.exists(nameIdMapHolderV1)) {
      if (Files.exists(nameIdMapHolderV2)) {
        Files.delete(nameIdMapHolderV2);
      }
      if (Files.exists(nameIdMapHolderV3)) {
        Files.delete(nameIdMapHolderV3);
      }

      try (final var nameIdMapHolder =
          FileChannel.open(nameIdMapHolderV1, StandardOpenOption.WRITE, StandardOpenOption.READ)) {
        readNameIdMapV1(nameIdMapHolder);
      }

      Files.delete(nameIdMapHolderV1);
    } else if (Files.exists(nameIdMapHolderV2)) {
      if (Files.exists(nameIdMapHolderV3)) {
        Files.delete(nameIdMapHolderV3);
      }

      try (final var nameIdMapHolder =
          FileChannel.open(nameIdMapHolderV2, StandardOpenOption.WRITE, StandardOpenOption.READ)) {
        readNameIdMapV2(nameIdMapHolder);
      }

      Files.delete(nameIdMapHolderV2);
    }

    nameIdMapHolderPath = nameIdMapHolderV3;
    if (Files.exists(nameIdMapHolderPath)) {
      try (final var nameIdMapHolder =
          FileChannel.open(
              nameIdMapHolderPath, StandardOpenOption.WRITE, StandardOpenOption.READ)) {
        readNameIdMapV3(nameIdMapHolder);
      }
    } else {
      storedNameIdMapToV3();
    }

    // Load non-durable file IDs after all name-id map migrations are complete, so we can
    // filter out IDs that no longer exist in idNameMap.
    nonDurableFileIds = readNonDurableRegistry();
  }

  private void storedNameIdMapToV3() throws IOException {
    final var nameIdMapHolderFileV3T = storagePath.resolve(NAME_ID_MAP_V3_T);

    if (Files.exists(nameIdMapHolderFileV3T)) {
      Files.delete(nameIdMapHolderFileV3T);
    }

    final var v3NameIdMapHolder =
        FileChannel.open(
            nameIdMapHolderFileV3T,
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.READ);

    for (final var nameIdEntry : nameIdMap.entrySet()) {
      if (nameIdEntry.getValue() >= 0) {
        final var fileClassic = files.get(externalFileId(nameIdEntry.getValue()));
        final var fileSystemName = fileClassic.getName();

        final var nameFileIdEntry =
            new NameFileIdEntry(nameIdEntry.getKey(), nameIdEntry.getValue(), fileSystemName);
        writeNameIdEntry(v3NameIdMapHolder, nameFileIdEntry, false);
      } else {
        final var nameFileIdEntry =
            new NameFileIdEntry(nameIdEntry.getKey(), nameIdEntry.getValue(), "");
        writeNameIdEntry(v3NameIdMapHolder, nameFileIdEntry, false);
      }
    }

    if (callFsync) {
      v3NameIdMapHolder.force(true);
    }
    v3NameIdMapHolder.close();

    try {
      Files.move(
          nameIdMapHolderFileV3T,
          storagePath.resolve(NAME_ID_MAP_V3),
          StandardCopyOption.ATOMIC_MOVE);
    } catch (AtomicMoveNotSupportedException e) {
      Files.move(nameIdMapHolderFileV3T, storagePath.resolve(NAME_ID_MAP_V3));
    }
  }

  /**
   * Writes the current set of non-durable file IDs to the shadow-copy side file pair.
   * When fsync is enabled, the write protocol is write shadow → fsync → write primary → fsync.
   * When fsync is disabled, writes proceed without file synchronization.
   *
   * <p>Format: {@code [4 bytes version][8 bytes xxHash64][4 bytes count][count × 4 bytes fileId]}
   *
   * <p>Must be called under {@link #filesLock} write lock.
   */
  private void writeNonDurableRegistry() throws IOException {
    writeNonDurableRegistry(nonDurableFileIds);
  }

  private void writeNonDurableRegistry(IntOpenHashSet currentSet) throws IOException {
    if (logicalFiles != null) {
      // Withdraw removed IDs before I/O and authorize newly saved IDs only on success.
      final var retainedSavedSet = new IntOpenHashSet(savedNonDurableFileIds);
      retainedSavedSet.retainAll(currentSet);
      savedNonDurableFileIds = retainedSavedSet;
    }
    if (currentSet.isEmpty()) {
      // No non-durable files — delete both side files if they exist.
      // Delete shadow first, then primary: a crash between the two deletions leaves
      // the primary (which is read first on recovery) as the authoritative source.
      if (logicalFiles != null) {
        nonDurableRegistrySaveIncomplete = true;
      }
      Files.deleteIfExists(storagePath.resolve(NON_DURABLE_FILES_SHADOW));
      Files.deleteIfExists(storagePath.resolve(NON_DURABLE_FILES));
      if (logicalFiles != null) {
        savedNonDurableFileIds = currentSet;
        nonDurableRegistrySaveIncomplete = false;
      }
      return;
    }

    final var count = currentSet.size();
    // version(4) + xxHash(8) + count(4) + count*fileId(4)
    final var buffer = ByteBuffer.allocate(4 + 8 + 4 + count * 4);
    buffer.order(ByteOrder.BIG_ENDIAN);

    // Write version first
    buffer.putInt(NON_DURABLE_FILES_VERSION);

    // Reserve space for xxHash (will be written after content)
    final var hashPosition = buffer.position();
    assert hashPosition == 4
        : "hashPosition must be 4 (one version int written); got " + hashPosition;
    buffer.position(hashPosition + 8);

    // Write count and file IDs
    buffer.putInt(count);
    for (final var intIterator = currentSet.iterator(); intIterator.hasNext();) {
      buffer.putInt(intIterator.nextInt());
    }

    assert buffer.position() == buffer.capacity()
        : "Buffer not fully written: position=" + buffer.position()
            + " capacity=" + buffer.capacity();

    // Compute xxHash over the content after the hash field (from count onward)
    final var contentStart = hashPosition + 8;
    final var xxHash =
        XX_HASH_64.hash(buffer, contentStart, buffer.capacity() - contentStart, XX_HASH_SEED);
    buffer.putLong(hashPosition, xxHash);

    buffer.rewind();

    final var primaryPath = storagePath.resolve(NON_DURABLE_FILES);
    final var shadowPath = storagePath.resolve(NON_DURABLE_FILES_SHADOW);
    // Do not overwrite the only readable copy before the other copy is valid.
    final var primaryFirst = logicalFiles != null && nonDurableRegistrySaveIncomplete
        && readNonDurableRegistryContents(primaryPath) == null
        && readNonDurableRegistryContents(shadowPath) != null;
    if (logicalFiles != null) {
      nonDurableRegistrySaveIncomplete = true;
    }
    writeNonDurableRegistryFile(primaryFirst ? primaryPath : shadowPath, buffer);
    buffer.rewind();
    writeNonDurableRegistryFile(primaryFirst ? shadowPath : primaryPath, buffer);
    if (logicalFiles != null) {
      savedNonDurableFileIds = currentSet;
      nonDurableRegistrySaveIncomplete = false;
    }
  }

  private void writeNonDurableRegistryFile(Path path, ByteBuffer buffer) throws IOException {
    try (final var channel =
        FileChannel.open(
            path,
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.TRUNCATE_EXISTING)) {
      IOUtils.writeByteBuffer(buffer, channel, 0);
      if (callFsync) {
        channel.force(true);
      }
    }
  }

  /**
   * Reads non-durable file IDs from the shadow-copy side file pair.
   * Read protocol: try primary, if hash invalid → try shadow, if both invalid → return empty.
   * Layout 31 validates canonical IDs independently of the legacy inventory. Other layouts
   * filter IDs through {@link #idNameMap}.
   *
   * <p>Must be called under {@link #filesLock} write lock. Map-backed callers must load the map
   * first.
   */
  private IntOpenHashSet readNonDurableRegistry() {
    final var primaryPath = storagePath.resolve(NON_DURABLE_FILES);
    final var shadowPath = storagePath.resolve(NON_DURABLE_FILES_SHADOW);

    var result = readNonDurableRegistryFile(primaryPath);
    if (result != null) {
      return result;
    }

    result = readNonDurableRegistryFile(shadowPath);
    if (result != null) {
      if (logicalFiles != null) {
        nonDurableRegistrySaveIncomplete = true;
      }
      return result;
    }

    // Both missing or corrupt — safe fallback: treat all files as durable
    return new IntOpenHashSet();
  }

  /**
   * Attempts to read non-durable file IDs from a single side file. Returns null if the file
   * does not exist, is too small, or has an invalid xxHash.
   */
  private IntOpenHashSet readNonDurableRegistryFile(final Path path) {
    if (logicalFiles == null && !Files.exists(path)) {
      return null;
    }
    try {
      return readNonDurableRegistryContents(path);
    } catch (final IOException e) {
      logger.warn("Failed to read non-durable registry file {}", path, e);
      return null;
    }
  }

  private IntOpenHashSet readNonDurableRegistryContents(Path path) throws IOException {
    try (final var channel = FileChannel.open(path, StandardOpenOption.READ)) {
      final var size = channel.size();

      // Minimum valid size: version(4) + hash(8) + count(4) = 16 bytes
      if (size < 16) {
        logger.warn("Non-durable registry file {} is too small ({}), ignoring", path, size);
        return null;
      }

      // Sanity check: side file should never be larger than a few KB
      if (size > MAX_FILE_RECORD_LEN) {
        logger.warn("Non-durable registry file {} is too large ({}), ignoring", path, size);
        return null;
      }

      final var buffer = ByteBuffer.allocate((int) size);
      buffer.order(ByteOrder.BIG_ENDIAN);
      IOUtils.readByteBuffer(buffer, channel);
      buffer.rewind();

      final var version = buffer.getInt();
      if (version != NON_DURABLE_FILES_VERSION) {
        logger.warn(
            "Non-durable registry file {} has unsupported version {}, ignoring",
            path, version);
        return null;
      }

      final var storedHash = buffer.getLong();

      // Verify xxHash over content after the hash field
      final var contentStart = 4 + 8; // version + hash
      final var xxHash =
          XX_HASH_64.hash(buffer, contentStart, buffer.capacity() - contentStart, XX_HASH_SEED);
      if (xxHash != storedHash) {
        logger.warn("Non-durable registry file {} has invalid checksum, ignoring", path);
        return null;
      }

      final var count = buffer.getInt();
      if (count < 0 || count > (size - contentStart - 4) / 4) {
        logger.warn(
            "Non-durable registry file {} has invalid count {}, ignoring", path, count);
        return null;
      }

      final var result = new IntOpenHashSet(count);
      for (var i = 0; i < count; i++) {
        final var fileId = buffer.getInt();
        if (logicalFiles != null) {
          try {
            PageFileIdentity.decode(fileId);
          } catch (IllegalArgumentException e) {
            logger.warn("Non-durable registry file {} has invalid file id {}, ignoring",
                path, fileId, e);
            return null;
          }
        } else if (!idNameMap.containsKey(fileId)) {
          continue;
        }
        result.add(fileId);
      }

      return result;
    } catch (java.nio.file.NoSuchFileException absent) {
      if (logicalFiles == null) {
        throw absent;
      }
      return null;
    }
  }

  private volatile java.util.function.IntConsumer physicalCreationObserver;

  // Scoped per-cache observation at the physical directory-entry creation boundary.
  AutoCloseable observePhysicalCreation(java.util.function.IntConsumer observer) {
    if (physicalCreationObserver != null) {
      throw new IllegalStateException("Creation observer already installed");
    }
    physicalCreationObserver = observer;
    return () -> physicalCreationObserver = null;
  }

  private void physicalFileCreated(int fileId) {
    var observer = physicalCreationObserver;
    if (observer != null) {
      observer.accept(fileId);
    }
  }

  File createFileHandle(final String fileName, final int fileId) {
    return createFileInstance(fileName, fileId);
  }

  private AsyncFile createFileInstance(final String fileName, final int fileId) {
    final var internalFileName = createInternalFileName(fileName, fileId);
    final var logicalPageFiles = usesLogicalPageFiles();
    return new AsyncFile(
        storagePath.resolve(internalFileName),
        pageSize,
        logFileDeletion,
        this.executor,
        storageName,
        callFsync,
        () -> physicalFileCreated(fileId),
        logicalPageFiles,
        logicalPageFiles);
  }

  private static String createInternalFileName(final String fileName, final int fileId) {
    final var extSeparator = fileName.lastIndexOf('.');

    String prefix;
    if (extSeparator < 0) {
      prefix = fileName;
    } else if (extSeparator == 0) {
      prefix = "";
    } else {
      prefix = fileName.substring(0, extSeparator);
    }

    final String suffix;
    if (extSeparator < 0 || extSeparator == fileName.length() - 1) {
      suffix = "";
    } else {
      suffix = fileName.substring(extSeparator + 1);
    }

    prefix = prefix + "_" + fileId;

    if (extSeparator >= 0) {
      return prefix + "." + suffix;
    }

    return prefix;
  }

  /**
   * Read information about files are registered inside of write cache/storage File consist of rows
   * of variable length which contains following entries:
   *
   * <ol>
   *   <li>XX_HASH code of the content of the row excluding first two entries.
   *   <li>Length of the content of the row excluding of two entries above.
   *   <li>Internal file id, may be positive or negative depends on whether file is removed or not
   *   <li>Name of file inside of write cache, this name is case sensitive
   *   <li>Name of file which is used inside file system it can be different from name of file used
   *       inside write cache
   * </ol>
   */
  private void readNameIdMapV3(FileChannel nameIdMapHolder)
      throws IOException, java.lang.InterruptedException {
    nameIdMap.clear();

    long localFileCounter = -1;

    nameIdMapHolder.position(0);

    NameFileIdEntry nameFileIdEntry;

    final var idFileNameMap = new Int2ObjectOpenHashMap<String>(1_000);

    while ((nameFileIdEntry = readNextNameIdEntryV3(nameIdMapHolder)) != null) {
      // A deletion supersedes only the same logical name and positive id.
      // Historical swapped records keep their distinct physical-name aliases.
      final int recordedId = nameFileIdEntry.getFileId();
      if (recordedId < 0
          && nameFileIdEntry.getName().equals(idNameMap.get(-recordedId))) {
        idNameMap.remove(-recordedId);
        idFileNameMap.remove(-recordedId);
      }
      final long absFileId = Math.abs(nameFileIdEntry.getFileId());

      if (localFileCounter < absFileId) {
        localFileCounter = absFileId;
      }

      if (absFileId != 0) {
        nameIdMap.put(nameFileIdEntry.getName(), nameFileIdEntry.getFileId());
        idNameMap.put(nameFileIdEntry.getFileId(), nameFileIdEntry.getName());

        idFileNameMap.put(nameFileIdEntry.getFileId(), nameFileIdEntry.getFileSystemName());
      } else {
        nameIdMap.remove(nameFileIdEntry.getName());
        idNameMap.remove(nameFileIdEntry.getFileId());
        idFileNameMap.remove(nameFileIdEntry.getFileId());
      }
    }

    for (final var nameIdEntry : nameIdMap.entrySet()) {
      final int fileId = nameIdEntry.getValue();

      if (fileId >= 0) {
        final var externalId = composeFileId(id, nameIdEntry.getValue());

        if (files.get(externalId) == null) {
          final var path =
              storagePath.resolve(idFileNameMap.get(nameIdEntry.getValue().intValue()));
          final var file =
              new AsyncFile(
                  path, pageSize, logFileDeletion, this.executor, storageName, callFsync);

          if (file.exists()) {
            file.open();
            files.add(externalId, file);
          } else {
            idNameMap.remove(fileId);

            nameIdMap.put(nameIdEntry.getKey(), -fileId);
            idNameMap.put(-fileId, nameIdEntry.getKey());
          }
        }
      }
    }
  }

  /**
   * Read information about files are registered inside of write cache/storage File consist of rows
   * of variable length which contains following entries:
   *
   * <ol>
   *   <li>Internal file id, may be positive or negative depends on whether file is removed or not
   *   <li>Name of file inside of write cache, this name is case sensitive
   *   <li>Name of file which is used inside file system it can be different from name of file used
   *       inside write cache
   * </ol>
   */
  private void readNameIdMapV2(FileChannel nameIdMapHolder)
      throws IOException, java.lang.InterruptedException {
    nameIdMap.clear();

    long localFileCounter = -1;

    nameIdMapHolder.position(0);

    NameFileIdEntry nameFileIdEntry;

    final var idFileNameMap = new Int2ObjectOpenHashMap<String>(1_000);

    while ((nameFileIdEntry = readNextNameIdEntryV2(nameIdMapHolder)) != null) {
      final long absFileId = Math.abs(nameFileIdEntry.getFileId());

      if (localFileCounter < absFileId) {
        localFileCounter = absFileId;
      }

      if (absFileId != 0) {
        nameIdMap.put(nameFileIdEntry.getName(), nameFileIdEntry.getFileId());
        idNameMap.put(nameFileIdEntry.getFileId(), nameFileIdEntry.getName());

        idFileNameMap.put(nameFileIdEntry.getFileId(), nameFileIdEntry.getFileSystemName());
      } else {
        nameIdMap.remove(nameFileIdEntry.getName());
        idNameMap.remove(nameFileIdEntry.getFileId());

        idFileNameMap.remove(nameFileIdEntry.getFileId());
      }
    }

    for (final var nameIdEntry : nameIdMap.entrySet()) {
      final int fileId = nameIdEntry.getValue();

      if (fileId > 0) {
        final var externalId = composeFileId(id, nameIdEntry.getValue());

        if (files.get(externalId) == null) {
          final var path =
              storagePath.resolve(idFileNameMap.get(nameIdEntry.getValue().intValue()));
          final var file =
              new AsyncFile(
                  path, pageSize, logFileDeletion, this.executor, storageName, callFsync);

          if (file.exists()) {
            file.open();
            files.add(externalId, file);
          } else {
            idNameMap.remove(fileId);

            nameIdMap.put(nameIdEntry.getKey(), -fileId);
            idNameMap.put(-fileId, nameIdEntry.getKey());
          }
        }
      }
    }
  }

  private void readNameIdMapV1(final FileChannel nameIdMapHolder)
      throws IOException, java.lang.InterruptedException {
    // older versions of ODB incorrectly logged file deletions
    // some deleted files have the same id
    // because we reuse ids of removed files when we re-create them
    // we need to fix this situation
    final var filesWithNegativeIds =
        new Int2ObjectOpenHashMap<Set<String>>(1_000);

    nameIdMap.clear();

    long localFileCounter = -1;

    nameIdMapHolder.position(0);

    NameFileIdEntry nameFileIdEntry;
    while ((nameFileIdEntry = readNextNameIdEntryV1(nameIdMapHolder)) != null) {

      final long absFileId = Math.abs(nameFileIdEntry.getFileId());
      if (localFileCounter < absFileId) {
        localFileCounter = absFileId;
      }

      final var existingId = nameIdMap.get(nameFileIdEntry.getName());

      if (existingId != null && existingId < 0) {
        final var files = filesWithNegativeIds.get(existingId.intValue());

        if (files != null) {
          files.remove(nameFileIdEntry.getName());
          if (files.isEmpty()) {
            filesWithNegativeIds.remove(existingId.intValue());
          }
        }
      }

      if (nameFileIdEntry.getFileId() < 0) {
        var files = filesWithNegativeIds.get(nameFileIdEntry.getFileId());

        if (files == null) {
          files = new HashSet<>(8);
          files.add(nameFileIdEntry.getName());
          filesWithNegativeIds.put(nameFileIdEntry.getFileId(), files);
        } else {
          files.add(nameFileIdEntry.getName());
        }
      }

      nameIdMap.put(nameFileIdEntry.getName(), nameFileIdEntry.getFileId());
      idNameMap.put(nameFileIdEntry.getFileId(), nameFileIdEntry.getName());
    }

    for (final var nameIdEntry : nameIdMap.entrySet()) {
      if (nameIdEntry.getValue() >= 0) {
        final var externalId = composeFileId(id, nameIdEntry.getValue());

        if (files.get(externalId) == null) {
          final File fileClassic =
              new AsyncFile(
                  storagePath.resolve(nameIdEntry.getKey()),
                  pageSize,
                  logFileDeletion,
                  this.executor,
                  storageName,
                  callFsync);

          if (fileClassic.exists()) {
            fileClassic.open();
            files.add(externalId, fileClassic);
          } else {
            final var fileId = nameIdMap.get(nameIdEntry.getKey());

            if (fileId != null && fileId > 0) {
              nameIdMap.put(nameIdEntry.getKey(), -fileId);

              idNameMap.remove(fileId);
              idNameMap.put(-fileId, nameIdEntry.getKey());
            }
          }
        }
      }
    }

    final Set<String> fixedFiles = new HashSet<>(8);

    for (final var entry : filesWithNegativeIds.int2ObjectEntrySet()) {
      final var files = entry.getValue();

      if (files.size() > 1) {
        idNameMap.remove(entry.getIntKey());

        for (final var fileName : files) {
          int fileId;

          while (true) {
            final var nextId = fileIdGen.nextInt(Integer.MAX_VALUE - 1) + 1;
            if (!idNameMap.containsKey(nextId) && !idNameMap.containsKey(-nextId)) {
              fileId = nextId;
              break;
            }
          }

          nameIdMap.put(fileName, -fileId);
          idNameMap.put(-fileId, fileName);

          fixedFiles.add(fileName);
        }
      }
    }

    if (!fixedFiles.isEmpty()) {
      LogManager.instance()
          .warn(
              this,
              "Removed files "
                  + fixedFiles
                  + " had duplicated ids. Problem is fixed automatically.");
    }
  }

  @Nullable private static NameFileIdEntry readNextNameIdEntryV1(FileChannel nameIdMapHolder)
      throws IOException {
    try {
      var buffer = ByteBuffer.allocate(IntegerSerializer.INT_SIZE);
      IOUtils.readByteBuffer(buffer, nameIdMapHolder);
      buffer.rewind();

      final var nameSize = buffer.getInt();
      buffer = ByteBuffer.allocate(nameSize + LongSerializer.LONG_SIZE);

      IOUtils.readByteBuffer(buffer, nameIdMapHolder);
      buffer.rewind();

      final var name = StringSerializer.staticDeserializeFromByteBufferObject(buffer);
      final var fileId = (int) buffer.getLong();

      return new NameFileIdEntry(name, fileId);
    } catch (final EOFException ignore) {
      return null;
    }
  }

  @Nullable private static NameFileIdEntry readNextNameIdEntryV2(FileChannel nameIdMapHolder)
      throws IOException {
    try {
      var buffer = ByteBuffer.allocate(2 * IntegerSerializer.INT_SIZE);
      IOUtils.readByteBuffer(buffer, nameIdMapHolder);
      buffer.rewind();

      final var fileId = buffer.getInt();
      final var nameSize = buffer.getInt();

      buffer = ByteBuffer.allocate(nameSize);

      IOUtils.readByteBuffer(buffer, nameIdMapHolder);
      buffer.rewind();

      final var name = StringSerializer.staticDeserializeFromByteBufferObject(buffer);

      buffer = ByteBuffer.allocate(IntegerSerializer.INT_SIZE);
      IOUtils.readByteBuffer(buffer, nameIdMapHolder);
      buffer.rewind();

      final var fileNameSize = buffer.getInt();

      buffer = ByteBuffer.allocate(fileNameSize);
      IOUtils.readByteBuffer(buffer, nameIdMapHolder);
      buffer.rewind();

      final var fileName = StringSerializer.staticDeserializeFromByteBufferObject(buffer);

      return new NameFileIdEntry(name, fileId, fileName);

    } catch (final EOFException ignore) {
      return null;
    }
  }

  @Nullable private NameFileIdEntry readNextNameIdEntryV3(FileChannel nameIdMapHolder) throws IOException {
    try {
      final var xxHashLen = 8;
      final var recordSizeLen = 4;

      var buffer = ByteBuffer.allocate(xxHashLen + recordSizeLen);
      IOUtils.readByteBuffer(buffer, nameIdMapHolder);
      buffer.rewind();

      final var storedXxHash = buffer.getLong();
      final var recordLen = buffer.getInt();

      if (recordLen > MAX_FILE_RECORD_LEN) {
        LogManager.instance()
            .error(
                this,
                "Maximum record length in file registry can not exceed %d bytes. "
                    + "But actual record length %d.  Storage name : %s",
                null,
                MAX_FILE_RECORD_LEN,
                storageName,
                recordLen);
        return null;
      }

      buffer = ByteBuffer.allocate(recordLen);
      IOUtils.readByteBuffer(buffer, nameIdMapHolder);
      buffer.rewind();

      final var xxHash = DiskStorage.XX_HASH_64.hash(buffer, 0, recordLen,
          DiskStorage.XX_HASH_SEED);
      if (xxHash != storedXxHash) {
        LogManager.instance()
            .error(
                this, "Hash of the file registry is broken. Storage name : %s", null, storageName);
        return null;
      }

      final var fileId = buffer.getInt();
      final var name = StringSerializer.staticDeserializeFromByteBufferObject(buffer);
      final var fileName = StringSerializer.staticDeserializeFromByteBufferObject(buffer);

      return new NameFileIdEntry(name, fileId, fileName);

    } catch (final EOFException ignore) {
      return null;
    }
  }

  private void writeNameIdEntry(final NameFileIdEntry nameFileIdEntry, final boolean sync)
      throws IOException {
    try (final var nameIdMapHolder =
        FileChannel.open(nameIdMapHolderPath, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
      writeNameIdEntry(nameIdMapHolder, nameFileIdEntry, sync);
    }
  }

  private void writeNameIdEntry(
      final FileChannel nameIdMapHolder, final NameFileIdEntry nameFileIdEntry, final boolean sync)
      throws IOException {
    final var xxHashSize = 8;
    final var recordLenSize = 4;

    final var nameSize = StringSerializer.staticGetObjectSize(nameFileIdEntry.getName());
    final var fileNameSize = StringSerializer.staticGetObjectSize(
        nameFileIdEntry.getFileSystemName());

    // file id size + file name + file system name + xx_hash size + record_size size
    final var serializedRecord =
        ByteBuffer.allocate(
            IntegerSerializer.INT_SIZE + nameSize + fileNameSize + xxHashSize + recordLenSize);

    serializedRecord.position(xxHashSize + recordLenSize);

    // serialize file id
    serializedRecord.putInt(nameFileIdEntry.getFileId());

    // serialize file name
    StringSerializer.staticSerializeInByteBufferObject(nameFileIdEntry.getName(),
        serializedRecord);

    // serialize file system name
    StringSerializer.staticSerializeInByteBufferObject(nameFileIdEntry.getFileSystemName(),
        serializedRecord);

    final var recordLen = serializedRecord.position() - xxHashSize - recordLenSize;
    if (recordLen > MAX_FILE_RECORD_LEN) {
      throw new StorageException(storageName,
          "Maximum record length in file registry can not exceed "
              + MAX_FILE_RECORD_LEN
              + " bytes. But actual record length "
              + recordLen);
    }
    serializedRecord.putInt(xxHashSize, recordLen);

    final var xxHash =
        DiskStorage.XX_HASH_64.hash(serializedRecord, xxHashSize + recordLenSize, recordLen,
            DiskStorage.XX_HASH_SEED);
    serializedRecord.putLong(0, xxHash);

    serializedRecord.position(0);

    IOUtils.writeByteBuffer(serializedRecord, nameIdMapHolder, nameIdMapHolder.size());
    //noinspection ResultOfMethodCallIgnored
    nameIdMapHolder.write(serializedRecord);

    if (sync && callFsync) {
      nameIdMapHolder.force(true);
    }
  }

  /**
   * "Drop every {@code writeCachePages} dirty entry for this fileId" delegate. Forwards to
   * the range-scoped overload with {@code minPageIndex = 0}, which matches every page index.
   */
  private void removeCachedPages(final int fileId) {
    removeCachedPages(fileId, 0);
  }

  // Call under lifecycle writer exclusion. The executor task must never acquire filesLock.
  private void discardRetainedContents(long fileId, long firstRemovedPage) {
    if (!pageRetentionState.hasRetainedContents(fileId)) {
      return;
    }
    final var future = commitExecutor().submit(
        () -> pageRetentionState.discardAfterRemoval(fileId, firstRemovedPage));
    boolean interrupted = false;
    try {
      // Physical removal may already have succeeded. Complete the lifecycle operation even
      // when interrupted so its caller still purges the read cache and finishes registration.
      while (true) {
        try {
          future.get();
          return;
        } catch (final InterruptedException e) {
          interrupted = true;
        }
      }
    } catch (final ExecutionException e) {
      throw BaseException.wrapException(
          new WriteCacheException(storageName, "Retention discard failed"), e.getCause(),
          storageName);
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /**
   * Drops the {@code writeCachePages} entries at {@code pageIndex >= minPageIndex} for the
   * given file via {@link RemoveFilePagesTask} on the single-threaded commit executor.
   * Routing through the commit executor matters because the periodic-flush task runs on the
   * same executor, so dispatching the purge there orders it cleanly against any in-flight
   * flush.
   *
   * <p>With {@code minPageIndex = 0} this is "drop every dirty entry for this fileId" — the
   * shape used by {@code closeFile} and {@code deleteFile}. With a
   * positive {@code minPageIndex} the entries below the minimum survive — the shape used by
   * {@link #shrinkFile(long, long)} for the recovery-time orphan-truncation pass (those
   * entries belong to file regions the truncate does NOT drop and must survive the next
   * periodic flush).
   */
  private void removeCachedPages(final int fileId, final int minPageIndex) {
    final var future =
        commitExecutor().submit(new RemoveFilePagesTask(this, fileId, minPageIndex));
    try {
      future.get();
    } catch (final java.lang.InterruptedException e) {
      throw BaseException.wrapException(
          new ThreadInterruptedException("File data removal was interrupted"), e, storageName);
    } catch (final Exception e) {
      throw BaseException.wrapException(
          new WriteCacheException(storageName, "File data removal was abnormally terminated"), e,
          storageName);
    }
  }

  @Nullable private CachePointer loadFileContent(
      final int internalFileId, final long pageIndex, final boolean verifyChecksums)
      throws IOException {
    return loadFileContent(internalFileId, pageIndex, verifyChecksums, false);
  }

  /** Rebuilding is allowed only for a declared page loaded for crash replay writes. */
  @Nullable private CachePointer loadFileContent(final int internalFileId, final long pageIndex,
      final boolean verifyChecksums, final boolean rebuildAllowed)
      throws IOException {
    return loadFileContent(internalFileId, pageIndex, verifyChecksums, rebuildAllowed, -1);
  }

  @Nullable private CachePointer loadFileContent(final int internalFileId, final long pageIndex,
      final boolean verifyChecksums, final boolean rebuildAllowed, final long writtenExtent)
      throws IOException {
    final var fileId = composeFileId(id, internalFileId);
    final boolean tracksWrittenExtent = writtenExtent >= 0;
    if (tracksWrittenExtent && pageIndex >= writtenExtent) {
      return loadUnwrittenFromDoubleWriteLog(internalFileId, pageIndex, verifyChecksums);
    }
    try {
      final var entry = files.acquire(fileId);
      if (tracksWrittenExtent && entry == null) {
        throw new StorageException(storageName, "Missing materialized file " + internalFileId);
      }
      try {
        final var fileClassic = entry.get();
        if (fileClassic == null) {
          throw new IllegalArgumentException(
              "File with id " + internalFileId + " not found in WOW Cache");
        }

        final var pagePosition = pageIndex * pageSize;
        final var pageEndPosition = pagePosition + pageSize;

        // if page is not stored in the file may be page is stored in double write log
        if (tracksWrittenExtent || fileClassic.getFileSize() >= pageEndPosition) {
          var pageFrame = pageFramePool.acquire(true, Intention.LOAD_PAGE_FROM_DISK);
          var buffer = pageFrame.getBuffer();

          assert buffer.position() == 0;
          assert buffer.order() == ByteOrder.nativeOrder();

          try {
            fileClassic.read(pagePosition, buffer, tracksWrittenExtent);
          } catch (IOException | RuntimeException | Error failure) {
            if (tracksWrittenExtent) {
              pageFramePool.release(pageFrame);
            }
            throw failure;
          }

          if (verifyChecksums
              && (checksumMode == ChecksumMode.StoreAndVerify
                  || checksumMode == ChecksumMode.StoreAndThrow
                  || checksumMode == ChecksumMode.StoreAndSwitchReadOnlyMode)) {
            // if page is broken inside of data file we check double write log
            if (!verifyMagicChecksumAndDecryptPage(buffer, internalFileId, pageIndex)) {
              final var doubleWritePointer =
                  doubleWriteLog.loadPage(internalFileId, (int) pageIndex, bufferPool);

              if (doubleWritePointer == null) {
                if (rebuildAllowed) {
                  // Only the replay write-load allows rebuilding a declared page. Keep the
                  // header LSN unset so redo still sees an empty page.
                  buffer.clear();
                  buffer.put(new byte[pageSize]);
                  DurablePage.setLogSequenceNumberForPage(
                      buffer, new LogSequenceNumber(-1, -1));
                  LogManager.instance().warn(this,
                      "Crash recovery rebuilt new page %d of file '%s' in storage '%s' as an"
                          + " empty page. The page failed verification and the double write log"
                          + " has no copy of it. WAL replay applies this page's logged changes,"
                          + " if any.",
                      pageIndex, fileNameById(fileId), storageName);
                } else {
                  assertPageIsBroken(pageIndex, fileId, pageFrame);
                }
              } else {
                // Copy recovered data from double-write log into the PageFrame's buffer
                // and release the temporary double-write pointer back to ByteBufferPool.
                var dblBuffer = doubleWritePointer.getNativeByteBuffer();
                buffer.put(0, dblBuffer, 0, dblBuffer.capacity());
                bufferPool.release(doubleWritePointer);

                if (!verifyMagicChecksumAndDecryptPage(buffer, internalFileId, pageIndex)) {
                  assertPageIsBroken(pageIndex, fileId, pageFrame);
                }
              }
            }
          }

          buffer.position(0);
          return new CachePointer(pageFrame, pageFramePool, fileId, (int) pageIndex);
        } else {
          final var pointer =
              doubleWriteLog.loadPage(internalFileId, (int) pageIndex, bufferPool);
          if (pointer != null) {
            final var buffer = pointer.getNativeByteBuffer();
            assert buffer.position() == 0;

            if (verifyChecksums
                && (checksumMode == ChecksumMode.StoreAndVerify
                    || checksumMode == ChecksumMode.StoreAndThrow
                    || checksumMode == ChecksumMode.StoreAndSwitchReadOnlyMode)) {
              if (!verifyMagicChecksumAndDecryptPage(buffer, internalFileId, pageIndex)) {
                assertPageIsBroken(pageIndex, fileId, pointer);
              }
            }
          }

          return null;
        }
      } finally {
        files.release(entry);
      }
    } catch (final java.lang.InterruptedException e) {
      throw BaseException.wrapException(
          new StorageException(storageName, "Data load was interrupted"), e, storageName);
    }
  }

  private CachePointer loadUnwrittenFromDoubleWriteLog(int internalFileId, long pageIndex,
      boolean verifyChecksums) throws IOException {
    final var pointer = doubleWriteLog.loadPage(internalFileId, (int) pageIndex, bufferPool);
    if (pointer == null) {
      return null;
    }
    try {
      final var buffer = pointer.getNativeByteBuffer();
      final var frame = pageFramePool.acquire(true, Intention.LOAD_PAGE_FROM_DISK);
      if (verifyChecksums && (checksumMode == ChecksumMode.StoreAndVerify
          || checksumMode == ChecksumMode.StoreAndThrow
          || checksumMode == ChecksumMode.StoreAndSwitchReadOnlyMode)
          && !verifyMagicChecksumAndDecryptPage(buffer, internalFileId, pageIndex)) {
        // The frame overload owns release on a throwing verification failure.
        assertPageIsBroken(pageIndex, composeFileId(id, internalFileId), frame);
      }
      // Verification can decrypt the source buffer in place.
      frame.getBuffer().put(0, buffer, 0, pageSize);
      frame.getBuffer().position(0);
      return new CachePointer(frame, pageFramePool, composeFileId(id, internalFileId),
          (int) pageIndex);
    } finally {
      bufferPool.release(pointer);
    }
  }

  private void assertPageIsBroken(long pageIndex, long fileId, Pointer pointer) {
    final var message = formatPageBrokenMessage(pageIndex, fileId);

    if (checksumMode == ChecksumMode.StoreAndThrow) {
      bufferPool.release(pointer);
      throw new StorageException(storageName, message);
    } else if (checksumMode == ChecksumMode.StoreAndSwitchReadOnlyMode) {
      dumpStackTrace(message);
      callPageIsBrokenListeners(fileNameById(fileId), pageIndex);
    }
    // StoreAndVerify: log only (via formatPageBrokenMessage), return broken page
    // to caller for best-effort use.
  }

  private void assertPageIsBroken(long pageIndex, long fileId, PageFrame pageFrame) {
    final var message = formatPageBrokenMessage(pageIndex, fileId);

    if (checksumMode == ChecksumMode.StoreAndThrow) {
      pageFramePool.release(pageFrame);
      throw new StorageException(storageName, message);
    } else if (checksumMode == ChecksumMode.StoreAndSwitchReadOnlyMode) {
      dumpStackTrace(message);
      callPageIsBrokenListeners(fileNameById(fileId), pageIndex);
    }
    // StoreAndVerify: log only (via formatPageBrokenMessage), return broken page
    // to caller for best-effort use.
  }

  private String formatPageBrokenMessage(long pageIndex, long fileId) {
    final var message =
        "Magic number or check sum verification failed for page `"
            + pageIndex
            + "` of `"
            + fileNameById(fileId)
            + "`.";
    LogManager.instance().error(this, "%s", null, message);
    return message;
  }

  private void addMagicChecksumAndEncryption(
      final int intId, final int pageIndex, final ByteBuffer buffer) {
    assert buffer.order() == ByteOrder.nativeOrder();

    if (checksumMode != ChecksumMode.Off) {
      buffer.position(PAGE_OFFSET_TO_CHECKSUM_FROM);
      final var crc32 = new CRC32();
      crc32.update(buffer);
      final var computedChecksum = (int) crc32.getValue();

      buffer.position(CHECKSUM_OFFSET);
      buffer.putInt(computedChecksum);
    }

    if (aesKey != null) {
      var magicNumber = buffer.getLong(MAGIC_NUMBER_OFFSET);

      var updateCounter = magicNumber >>> 8;
      updateCounter++;

      if (checksumMode == ChecksumMode.Off) {
        magicNumber = (updateCounter << 8) | MAGIC_NUMBER_WITHOUT_CHECKSUM_ENCRYPTED;
      } else {
        magicNumber = (updateCounter << 8) | MAGIC_NUMBER_WITH_CHECKSUM_ENCRYPTED;
      }

      buffer.putLong(MAGIC_NUMBER_OFFSET, magicNumber);
      doEncryptionDecryption(intId, pageIndex, Cipher.ENCRYPT_MODE, buffer, updateCounter);
    } else {
      buffer.putLong(
          MAGIC_NUMBER_OFFSET,
          checksumMode == ChecksumMode.Off
              ? MAGIC_NUMBER_WITHOUT_CHECKSUM
              : MAGIC_NUMBER_WITH_CHECKSUM);
    }
  }

  private void doEncryptionDecryption(
      final int intId,
      final int pageIndex,
      final int mode,
      final ByteBuffer buffer,
      final long updateCounter) {
    try {
      final var cipher = CIPHER.get();
      final SecretKey aesKey = new SecretKeySpec(this.aesKey, ALGORITHM_NAME);

      final var updatedIv = new byte[iv.length];

      for (var i = 0; i < IntegerSerializer.INT_SIZE; i++) {
        updatedIv[i] = (byte) (iv[i] ^ ((pageIndex >>> i) & 0xFF));
      }

      for (var i = 0; i < IntegerSerializer.INT_SIZE; i++) {
        updatedIv[i + IntegerSerializer.INT_SIZE] =
            (byte) (iv[i + IntegerSerializer.INT_SIZE] ^ ((intId >>> i) & 0xFF));
      }

      for (var i = 0; i < LongSerializer.LONG_SIZE - 1; i++) {
        updatedIv[i + 2 * IntegerSerializer.INT_SIZE] =
            (byte) (iv[i + 2 * IntegerSerializer.INT_SIZE] ^ ((updateCounter >>> i) & 0xFF));
      }

      updatedIv[updatedIv.length - 1] = iv[iv.length - 1];

      cipher.init(mode, aesKey, new IvParameterSpec(updatedIv));

      final var outBuffer =
          ByteBuffer.allocate(buffer.capacity() - CHECKSUM_OFFSET).order(ByteOrder.nativeOrder());

      buffer.position(CHECKSUM_OFFSET);
      cipher.doFinal(buffer, outBuffer);

      buffer.position(CHECKSUM_OFFSET);
      outBuffer.position(0);
      buffer.put(outBuffer);

    } catch (InvalidKeyException e) {
      throw BaseException.wrapException(
          new InvalidStorageEncryptionKeyException(storageName, e.getMessage()),
          e, storageName);
    } catch (InvalidAlgorithmParameterException e) {
      throw new IllegalArgumentException("Invalid IV.", e);
    } catch (IllegalBlockSizeException | BadPaddingException | ShortBufferException e) {
      throw new IllegalStateException("Unexpected exception during CRT encryption.", e);
    }
  }

  @SuppressWarnings("BooleanMethodIsAlwaysInverted")
  private boolean verifyMagicChecksumAndDecryptPage(
      final ByteBuffer buffer, final int intId, final long pageIndex) {
    assert buffer.order() == ByteOrder.nativeOrder();

    buffer.position(MAGIC_NUMBER_OFFSET);
    final var magicNumber = buffer.getLong();

    if ((aesKey == null && magicNumber != MAGIC_NUMBER_WITH_CHECKSUM)
        || (magicNumber != MAGIC_NUMBER_WITH_CHECKSUM
            && (magicNumber & 0xFF) != MAGIC_NUMBER_WITH_CHECKSUM_ENCRYPTED)) {
      if ((aesKey == null && magicNumber != MAGIC_NUMBER_WITHOUT_CHECKSUM)
          || (magicNumber != MAGIC_NUMBER_WITHOUT_CHECKSUM
              && (magicNumber & 0xFF) != MAGIC_NUMBER_WITHOUT_CHECKSUM_ENCRYPTED)) {
        return false;
      }

      if (aesKey != null && (magicNumber & 0xFF) == MAGIC_NUMBER_WITHOUT_CHECKSUM_ENCRYPTED) {
        doEncryptionDecryption(
            intId, (int) pageIndex, Cipher.DECRYPT_MODE, buffer, magicNumber >>> 8);
      }

      return true;
    }

    if (aesKey != null && (magicNumber & 0xFF) == MAGIC_NUMBER_WITH_CHECKSUM_ENCRYPTED) {
      doEncryptionDecryption(
          intId, (int) pageIndex, Cipher.DECRYPT_MODE, buffer, magicNumber >>> 8);
    }

    buffer.position(CHECKSUM_OFFSET);
    final var storedChecksum = buffer.getInt();

    buffer.position(PAGE_OFFSET_TO_CHECKSUM_FROM);
    final var crc32 = new CRC32();
    crc32.update(buffer);
    final var computedChecksum = (int) crc32.getValue();

    return computedChecksum == storedChecksum;
  }

  private void dumpStackTrace(final String message) {
    final var stringWriter = new StringWriter();
    final var printWriter = new PrintWriter(stringWriter);

    printWriter.println(message);
    final var exception = new Exception();
    exception.printStackTrace(printWriter);
    printWriter.flush();

    LogManager.instance().error(this, stringWriter.toString(), null);
  }

  private java.util.Collection<Integer> shutdownFileIds(boolean strict) {
    final var fileIds = fileIdsIncludingHidden();
    if (!strict || unpublishedFileIds.isEmpty()) {
      return fileIds;
    }
    // Include owned handles without admitting them as live files.
    final var owned = new IntOpenHashSet(fileIds);
    owned.addAll(unpublishedFileIds);
    return owned;
  }

  private void synchronizeDataFilesForClose() throws InterruptedException, IOException {
    synchronizeDataFilesForClose(null);
  }

  private void synchronizeDataFilesForClose(@Nullable Consumer<Throwable> recorder)
      throws InterruptedException, IOException {
    if (!callFsync && recorder == null) {
      return;
    }
    for (int fileId : logicalFiles == null ? idNameMap.keySet()
        : shutdownFileIds(recorder != null)) {
      if (fileId < 0 || (recorder == null && (nonDurableFileIds.contains(fileId)
          || (logicalFiles != null && !isHiddenFile(fileId)
              && !logicalFiles.live(fileId).diskPresent())))) {
        continue;
      }
      final var entry = files.acquire(externalFileId(fileId));
      if (entry == null) {
        final var live = logicalFiles == null ? null : logicalFiles.live(fileId);
        if (recorder != null && ((live != null && live.diskPresent()) || isHiddenFile(fileId)
            || unpublishedFileIds.contains(fileId) || pendingCreationHandles.containsKey(fileId))) {
          throw new IOException("Missing materialized page file " + fileId);
        }
        continue;
      }
      try {
        var file = entry.get();
        pageRetentionState.synchronizeOnFlushExecutor(Set.of(externalFileId(fileId)),
            recorder == null ? file::synch : () -> file.synch(recorder));
      } finally {
        files.release(entry);
      }
    }
  }

  private void fsyncFiles(long syncToken) throws java.lang.InterruptedException, IOException {
    if (deferDwlCleanup) {
      // Final close synchronization covers these writes. Do not force or acknowledge a rotation
      // when its cleanup is deferred, or every close-time chunk would force the same rotation.
      return;
    }
    if (callFsync) {
      for (int intFileId : logicalFiles == null ? idNameMap.keySet() : fileIdsIncludingHidden()) {
        if (intFileId >= 0 && (logicalFiles == null || isHiddenFile(intFileId)
            || logicalFiles.live(intFileId).diskPresent())) {
          final var extFileId = externalFileId(intFileId);

          final var fileEntry = files.acquire(extFileId);
          // such thing can happen during db restore
          if (fileEntry == null) {
            continue;
          }
          try {
            final var fileClassic = fileEntry.get();
            pageRetentionState.synchronizeOnFlushExecutor(Set.of(extFileId),
                fileClassic::synch);
          } finally {
            files.release(fileEntry);
          }
        }
      }
    }

    // Sample after the data-file forces. If a failure is recorded during truncation,
    // the writer has already synchronized the pages covered by this token.
    // Close can also start during a force and defer log cleanup.
    if (deferDwlCleanup) {
      return;
    }
    if (retainsRecoveryFiles()) {
      doubleWriteLog.completeSyncKeepingSegments(syncToken);
      return;
    }
    // Truncate even without fsync so that the double-write log does not grow without bound.
    doubleWriteLog.acknowledgeSync(syncToken);
    doubleWriteLog.truncate(pageRetentionState.retainedSegments());
  }

  /**
   * Removes {@code pageKey} from {@link #exclusiveWritePages} and keeps
   * {@link #exclusiveWriteCacheSize} in step, but only if the key was actually present, and
   * never letting the counter fall below zero.
   *
   * <p>The conditional shape is load-bearing: {@link #doRemoveCachePages} runs against caller
   * orderings where the key may not have been published into the set at all (see the call
   * sites there), and an unconditional removal-independent decrement would drive the counter
   * negative on those orderings.
   *
   * <p><b>Guaranteed invariant:</b> this method can never make {@link #exclusiveWriteCacheSize}
   * negative. That matters more than the leak this whole routine exists to fix, because
   * {@link #checkCacheOverflow()} enforces writer back-pressure with
   * {@code while (exclusiveWriteCacheSize.get() > exclusiveWriteCacheMaxSize)} and
   * {@link #executePeriodicFlush} only flushes exclusive pages when the counter is
   * {@code >= 0} — so a single negative value disables both back-pressure and the proactive
   * exclusive flush for the rest of the storage's lifetime, with the symptom (unbounded write
   * cache growth) surfacing nowhere near the cause.
   *
   * <p><b>Best-effort invariant:</b> exact agreement between the counter and the set.
   * {@link #addOnlyWriters} and {@link #removeOnlyWriters} update the counter and the set as
   * two separate operations, and {@link CachePointer} invokes them *after* the CAS on its
   * referrer word without holding any lock that would order them against each other. Two
   * threads transitioning the same page in opposite directions can therefore land their
   * callbacks in the order opposite to their CAS order, leaving a key in the set whose counter
   * contribution has already been consumed. This method then finds a key to remove with
   * nothing left to decrement; it clamps and logs at WARN rather than going negative. The
   * non-negativity invariant itself is asserted at a quiescent point instead — see
   * {@link #stopFlush()} — never here, because an assertion firing inside the purge would
   * abort it mid-loop and leave a leaked page frame and a listener-less write-cache entry
   * behind.
   */
  private void removeExclusiveWritePage(final PageKey pageKey) {
    if (!exclusiveWritePages.remove(pageKey)) {
      return;
    }

    // Clamped decrement. getAndUpdate returns the PREVIOUS value, so previous <= 0 is exactly
    // the case where the clamp engaged and the counter had already lost this key's
    // contribution.
    final var previous =
        exclusiveWriteCacheSize.getAndUpdate(current -> current > 0 ? current - 1 : current);
    if (previous <= 0) {
      exclusiveWriteAccountingClamps.increment();
      // Throttled, not one-shot — see exclusiveWriteAccountingClampWarnNanos for why both bounds
      // matter. The counter above records every occurrence regardless.
      if (shouldLogAccountingClamp()) {
        exclusiveWriteAccountingClampWarnings.increment();
        LogManager.instance()
            .warn(
                this,
                "%s: exclusive-write page (%d,%d) was present in exclusiveWritePages while the"
                    + " counter was already %d; removed the key and left the counter unchanged"
                    + " rather than decrementing below zero. This is the known non-atomic"
                    + " addOnlyWriters/removeOnlyWriters drift and is harmless for durability"
                    + " (writeCachePages is the source of truth). Further occurrences within the"
                    + " next %d seconds are not logged; a message that keeps reappearing is what"
                    + " signals a real accounting regression.",
                (Throwable) null,
                storageName,
                pageKey.fileId,
                pageKey.pageIndex,
                previous,
                TimeUnit.NANOSECONDS.toSeconds(ACCOUNTING_CLAMP_WARN_INTERVAL_NANOS));
      }
    }
  }

  /**
   * Throttle gate for the accounting-clamp diagnostic: {@code true} at most once per
   * {@link #ACCOUNTING_CLAMP_WARN_INTERVAL_NANOS}. The compare-and-set makes the winner unique when
   * several threads clamp inside the same window, so the bound holds under concurrency and not only
   * on the single commit-executor thread that runs the purge.
   */
  private boolean shouldLogAccountingClamp() {
    final var now = System.nanoTime();
    final var last = exclusiveWriteAccountingClampWarnNanos.get();
    if (now - last < ACCOUNTING_CLAMP_WARN_INTERVAL_NANOS) {
      return false;
    }
    return exclusiveWriteAccountingClampWarnNanos.compareAndSet(last, now);
  }

  /**
   * Removes every {@code writeCachePages} entry whose {@code pageKey} matches
   * {@code (fileId == internalFileId && pageIndex >= minPageIndex)}, and drops the matching
   * {@link #exclusiveWritePages} bookkeeping for the same range. With
   * {@code minPageIndex = 0} this is "drop every dirty entry for this fileId" — the shape
   * used by {@code closeFile} and {@code deleteFile}. With a positive
   * {@code minPageIndex} the dirty pages below the truncate target survive (they belong to
   * file regions the truncate does NOT drop and must be persisted by the next periodic
   * flush), while pages at or past the target are dropped before the underlying file
   * shrink runs.
   *
   * <p>Because the purge nulls each page's writers listener (deliberately suppressing the
   * {@code removeOnlyWriters} callback that {@code decrementWritersReferrer} would fire),
   * the exclusive-write accounting has to be maintained by hand here — both for the keys
   * the {@code writeCachePages} scan visits and, in the post-loop sweep, for keys that
   * exist only in {@link #exclusiveWritePages}.
   */
  void doRemoveCachePages(int internalFileId, int minPageIndex) {
    final var entryIterator =
        writeCachePages.entrySet().iterator();
    while (entryIterator.hasNext()) {
      final var entry = entryIterator.next();
      final var pageKey = entry.getKey();

      if (pageKey.fileId == internalFileId && pageKey.pageIndex >= minPageIndex) {
        final var pagePointer = entry.getValue();
        final var groupLock = lockManager.acquireExclusiveLock(pageKey);
        try {
          long exclusiveStamp = pagePointer.acquireExclusiveLock();
          try {
            pagePointer.setWritersListener(null);
            // Nulling the listener above suppresses the removeOnlyWriters() callback that
            // decrementWritersReferrer() (below) would otherwise fire, so the
            // exclusive-write accounting must be done explicitly here. Without it the key
            // stays in exclusiveWritePages forever and exclusiveWriteCacheSize never
            // returns to zero, which pins the periodic flush task at its 1 ms re-arm
            // interval instead of 25 ms for the rest of the storage's lifetime and
            // eventually latches writers once the leaked count reaches
            // exclusiveWriteCacheMaxSize.
            //
            // The removal is CONDITIONAL because whether the key is in the set depends on the
            // caller's ordering AND on whether the page happens to be readers-free right now:
            //   * LockFreeReadCache.closeFile/deleteFile purge the read cache BEFORE this
            //     write-cache purge, so a page whose readers the purge released is readers-free
            //     by now and its key IS in exclusiveWritePages — this is the leak being fixed.
            //     Not a universal claim: a reference the read-cache purge cannot see (the
            //     silentLoadForRead blind spot described at the sweep below) would keep a page
            //     readers-held here too, which is the other reason the removal is conditional;
            //   * LockFreeReadCache.shrinkFile purges the write cache FIRST and
            //     clears the read cache afterwards, so a page that still has a reader has NOT
            //     been published into the set (its key is absent), while a page whose readers
            //     were already released has. Both cases occur with these purge orderings, so the
            //     removal must not assume either: an unconditional decrement would push the
            //     counter negative for the reader-held pages and disable the exclusive-write
            //     back-pressure entirely. (Both cases are covered by tests in
            //     WOWCacheShrinkFileTest.)
            // Done inside the page-frame exclusive-lock region so the lock-acquisition
            // ordering documented below is unchanged (set/counter mutations take no lock).
            removeExclusiveWritePage(pageKey);
            writeCacheSize.decrementAndGet();

            removeFromDirtyPages(pageKey);
          } finally {
            pagePointer.releaseExclusiveLock(exclusiveStamp);
          }

          // Decrement writers referrer AFTER releasing the exclusive lock.
          // decrementWritersReferrer() → decrementReferrer() may call
          // pageFramePool.release() which acquires the same PageFrame's
          // exclusive lock. StampedLock is non-reentrant, so calling this
          // under the exclusive lock would deadlock.
          // The group lock (lockManager) is still held, preventing concurrent
          // modifications to this page key.
          pagePointer.decrementWritersReferrer();

          if (logicalFiles == null) {
            entryIterator.remove();
          } else {
            final var coverageLock = cachedPageCoverage.acquireExclusiveLock(pageKey.fileId);
            try {
              entryIterator.remove();
              cachedPageCoverage.remove(pageKey.fileId, pageKey.pageIndex);
            } finally {
              coverageLock.unlock();
            }
          }
        } finally {
          groupLock.unlock();
        }
      }
    }

    // Post-loop sweep for keys that exist ONLY in exclusiveWritePages. The loop above
    // iterates writeCachePages, so it structurally cannot see them: the two structures are
    // only eventually consistent (flushExclusiveWriteCache documents writeCachePages as the
    // source of truth), and once the file is gone nothing else will ever remove such a key.
    //
    // Two constraints on this sweep:
    //   * It is RANGE-BOUND to [minPageIndex, +inf) for this file, never whole-file. Keys
    //     below minPageIndex belong to file regions shrinkFile deliberately
    //     keep, their writeCachePages entries survive, and decrementing for them would push
    //     exclusiveWriteCacheSize negative. exclusiveWritePages is a skip-list ordered by
    //     (fileId, pageIndex), so the bounded view is an O(log n + k) slice, not a scan.
    //   * It takes NO additional lock. This method runs on the commit executor, while
    //     filesLock's write lock is held by the thread that submitted the purge task
    //     (deleteFile / shrinkFile / close), so acquiring filesLock here
    //     would deadlock against the submitter. Both structures touched are concurrent, and
    //     the per-key group lock would buy nothing because CachePointer fires
    //     addOnlyWriters/removeOnlyWriters without holding it.
    //     Caveat on that exclusion: it is best-effort under interruption. If the submitter's
    //     future.get() throws InterruptedException, removeCachedPages / deleteFile rethrow
    //     without cancelling or awaiting this task, so their finally releases the filesLock
    //     write lock while the purge — including this sweep — may still be running, and a
    //     concurrent store() can then proceed. Tracked as its own follow-up item.
    //
    // KNOWN LIMITATION: this sweep NARROWS the orphan window on every ordering, and closes it
    // on none. Two residual producers can publish a key into exclusiveWritePages after the
    // sweep has moved past it, both by way of decrementReadersReferrer -> addOnlyWriters:
    //   * shrinkFile ordering — the read cache is still populated while the purge
    //     runs, so an ordinary release or an eviction
    //     (WTinyLFUPolicy.releaseCacheReference) can fire the callback for a page whose
    //     listener this method had not yet nulled.
    //   * closeFile/deleteFile ordering — eviction IS excluded here (clearFile ran first and
    //     WTinyLFUPolicy skips dead entries), but LockFreeReadCache.silentLoadForRead is a
    //     structural blind spot: it builds its CacheEntryImpl with insideCache=false and never
    //     inserts it into the read cache's map, so clearFile can neither see nor freeze it, and
    //     the matching releaseFromRead calls decrementReadersReferrer with no filesLock held.
    //     That blind spot is NOT demonstrated to be live today — subject to the same interruption
    //     caveat noted above: the exclusion below is a stateLock argument, so it is independent of
    //     filesLock, but if the submitter is interrupted out of future.get() then this sweep can
    //     still be running after its caller returned, and a stateLock-based exclusion says nothing
    //     about what the interrupted caller's thread does next. silentLoadForRead has exactly
    //     one production caller, DiskStorage.backupPagesWithChanges, and the whole per-page
    //     load/release loop runs under DiskStorage.backup's stateLock.readLock()
    //     (backup :930 acquires, :1000 releases, :979 calls storeBackupDataToStream, which calls
    //     backupPagesWithChanges at :1297), so it is excluded from any purge dispatched by a
    //     stateLock.writeLock() holder — which is what a schema-carry commit takes (see
    //     AbstractStorage.computeCommitWorkingSet's contract: read lock for a pure-data commit,
    //     write lock for a schema-carry commit). Whether EVERY file-dropping path takes the
    //     write lock has not been exhaustively verified, so treat this as "not demonstrated
    //     live" rather than "proven impossible", and re-check it if a second silentLoadForRead
    //     caller ever appears without that exclusion.
    // Closing the shrink window means changing read-cache locking, which is out of
    // scope here; a leaked key is accounting-only (writeCachePages remains the source of truth
    // for durability) and is now bounded by the clamp in removeExclusiveWritePage.
    final var orphanCandidates =
        exclusiveWritePages.subSet(
            new PageKey(internalFileId, minPageIndex), true,
            new PageKey(internalFileId, Long.MAX_VALUE), true);
    for (final var orphanKey : orphanCandidates) {
      // writeCachePages stays the source of truth: if an entry exists for this key the page
      // is still dirty and must remain a flush candidate, otherwise flushExclusiveWriteCache
      // would never write it back. store() needs filesLock's read lock, so no entry can
      // appear while the purge's submitter holds the write lock — this is defense in depth.
      if (!writeCachePages.containsKey(orphanKey)) {
        removeExclusiveWritePage(orphanKey);
      }
    }

    // The file lifecycle operation supersedes removed page contents. Pointer identity prevents
    // an old completion from satisfying a later file incarnation which reuses the numeric ID.
    pageWriteTracker.discardPages(composeFileId(id, internalFileId), minPageIndex);
  }

  public void setChecksumMode(final ChecksumMode checksumMode) { // for testing purposes only
    this.checksumMode = checksumMode;
  }

  private void flushExclusivePagesIfNeeded() throws java.lang.InterruptedException, IOException {
    final var ewcSize = exclusiveWriteCacheSize.get();
    assert ewcSize >= 0;

    if (ewcSize >= 0.8 * exclusiveWriteCacheMaxSize) {
      flushExclusiveWriteCache(null, ewcSize);
    }
  }

  @Nullable public Long executeFindDirtySegment() {
    // A latched write failure stops further writes, but it must not hide recovery protection.
    return earliestNotWrittenSegment();
  }

  private void convertSharedDirtyPagesToLocal() {
    for (final var entry : dirtyPages.entrySet()) {
      final var pageKey = entry.getKey();
      final var localLSN = localDirtyPages.get(pageKey);
      final var sharedLSN = entry.getValue();

      if (localLSN != null) {
        if (localLSN.compareTo(sharedLSN) <= 0) {
          continue;
        }
        removeLocalDirtyPage(pageKey, localLSN);
      }
      addLocalDirtyPage(pageKey, sharedLSN);
    }

    for (final var entry : localDirtyPages.entrySet()) {
      dirtyPages.remove(entry.getKey(), entry.getValue());
    }
  }

  private void addLocalDirtyPage(
      final PageKey pageKey, final LogSequenceNumber lsn) {
    localDirtyPages.put(pageKey, lsn);
    localDirtyPagesBySegment.computeIfAbsent(lsn.getSegment(), ignored -> new TreeSet<>())
        .add(pageKey);
  }

  private void removeLocalDirtyPage(
      final PageKey pageKey, final LogSequenceNumber lsn) {
    localDirtyPages.remove(pageKey);

    final var pages = localDirtyPagesBySegment.get(lsn.getSegment());
    assert pages != null;
    final var removed = pages.remove(pageKey);
    if (pages.isEmpty()) {
      localDirtyPagesBySegment.remove(lsn.getSegment());
    }
    assert removed;
  }

  /**
   * Removes a page from the dirty page tables because its content was copied for writing, and
   * remembers the page until the write result is known.
   *
   * <p>Call this instead of {@link #removeFromDirtyPages(PageKey)} from every copy phase of a
   * write round. The remembered LSN keeps {@link #earliestNotWrittenSegment()} honest when the
   * write fails afterwards.
   */
  @Nullable private PageWriteTracker.PageWriteAttempt removeFromDirtyPagesForWrite(
      final PageKey pageKey, final CachePointer pointer) {
    // Read both tables before the removal, and keep the smaller LSN. The shared table can hold
    // a newer entry for a page that was changed again after the local copy was taken.
    final var sharedLSN = dirtyPages.get(pageKey);
    final var localLSN = localDirtyPages.get(pageKey);

    removeFromDirtyPages(pageKey);

    final var trackedLSN = LogSequenceNumberUtils.earliest(localLSN, sharedLSN);
    return pageWriteTracker.pageCopyStarted(pointer, trackedLSN);
  }

  /**
   * Marks the copies taken so far in this write round as written to their data files.
   *
   * <p>Called after the asynchronous writes of a chunk batch were awaited successfully. Each
   * container carries the dirty LSN captured when that page left dirty tracking. Confirmation
   * removes only LSNs belonging to the successful batch. Copies waiting in later batches stay
   * tracked across intermediate batch writes.
   *
   * <p>The final file synchronization is a separate and later step, so this method reports
   * "reached the files", not "synchronized to stable storage".
   */
  private void confirmPagesWritten(
      final ArrayList<ArrayList<WritePageContainer>> chunks) {
    for (final var chunk : chunks) {
      for (final var page : chunk) {
        if (logicalFiles == null) {
          pageWriteTracker.pageWriteCompleted(page.writeAttempt);
          continue;
        }
        final var pointer = page.originalPagePointer;
        final var key = new PageKey(internalFileId(pointer.getFileId()), pointer.getPageIndex());
        if (isPagePublished(key)) {
          pageWriteTracker.pageWriteCompleted(page.writeAttempt);
        } else {
          final var lsn = pageWriteTracker.requiredLsn(page.writeAttempt);
          if (lsn != null) {
            // Keep a copy behind an unwritten predecessor selectable by the WAL writer.
            dirtyPages.merge(key, lsn, LogSequenceNumberUtils::earliest);
          }
        }
      }
    }
  }

  /**
   * Returns the earliest WAL segment that still holds page changes which did not reach the
   * data files, or {@code null} when every known page change was written.
   *
   * <p>The result covers dirty pages waiting for a write and pages whose write failed. It must
   * be called from the {@link #commitExecutor} thread, because it reads the executor-confined
   * dirty page tables.
   */
  @Nullable private Long earliestNotWrittenSegment() {
    convertSharedDirtyPagesToLocal();

    final var trackedLsn = pageWriteTracker.earliestNotWrittenLsn();
    final var dirtySegment =
        localDirtyPagesBySegment.isEmpty() ? null : localDirtyPagesBySegment.firstKey();
    if (trackedLsn == null) {
      return dirtySegment;
    }

    // WAL positions compare by segment first. Only the segment is needed to protect a cut.
    final var trackedSegment = trackedLsn.getSegment();
    return dirtySegment == null ? trackedSegment : Math.min(trackedSegment, dirtySegment);
  }

  private void removeFromDirtyPages(final PageKey pageKey) {
    dirtyPages.remove(pageKey);

    final var lsn = localDirtyPages.get(pageKey);
    if (lsn != null) {
      removeLocalDirtyPage(pageKey, lsn);
    }
  }

  private void flushWriteCacheFromMinLSN(
      final long segStart, final long segEnd, final int pagesFlushLimit)
      throws java.lang.InterruptedException, IOException {
    // first we try to find page which contains the oldest not flushed changes
    // that is needed to allow to compact WAL as earlier as possible
    convertSharedDirtyPagesToLocal();

    var copiedPages = 0;
    final var selectedPages = logicalFiles == null ? null : new HashSet<PageKey>();
    long coverageBudget = pagesFlushLimit;

    var chunks = new ArrayList<ArrayList<WritePageContainer>>(16);
    var chunk = new ArrayList<WritePageContainer>(16);

    var currentSegment = segStart;

    var chunksSize = 0;

    var fileIdSizeMap = new Int2LongOpenHashMap();
    fileIdSizeMap.defaultReturnValue(-1);

    LogSequenceNumber maxFullLogLSN = null;
    flushCycle : while (chunksSize < pagesFlushLimit && coverageBudget > 0) {
      final var segmentPages = localDirtyPagesBySegment.get(currentSegment);

      if (segmentPages == null) {
        currentSegment++;

        if (currentSegment >= segEnd) {
          break;
        }

        continue;
      }

      final var lsnPagesIterator = segmentPages.iterator();
      final List<PageKey> pageKeysToFlush = new ArrayList<>(pagesFlushLimit);

      while (lsnPagesIterator.hasNext() && pageKeysToFlush.size() < pagesFlushLimit - chunksSize) {
        final var pageKey = lsnPagesIterator.next();

        // Non-durable pages must never appear in dirtyPages (and therefore not in
        // localDirtyPagesBySegment). If this fires, updateDirtyPagesTable's early-return
        // guard was bypassed.
        assert !nonDurableFileIds.contains(pageKey.fileId)
            : "Non-durable page found in dirty pages table: fileId=" + pageKey.fileId
                + ", pageIndex=" + pageKey.pageIndex;

        var fileId = pageKey.fileId;
        var fileSize = fileIdSizeMap.get(fileId);

        if (fileSize == -1) {
          fileSize = selectedFileSize(fileId, chunks, chunk);
          if (fileSize < 0) {
            continue;
          }

          if (logicalFiles == null && (fileSize & (pageSize - 1)) != 0) {
            throw new StorageException(storageName,
                "Storage : "
                    + storageName
                    + ". File size is not multiple of page size. File id : "
                    + fileId);
          }
          fileIdSizeMap.put(fileId, fileSize);
        }

        var diff = (pageKey.pageIndex * pageSize - fileSize) / pageSize;
        // it is important to do not create holes in the file
        // otherwise restore process after crash will be aborted
        // because of invalid data
        if (diff > 0 && logicalFiles == null) {
          diff = Math.min(diff, pagesFlushLimit - chunksSize - pageKeysToFlush.size());
          var startPageIndex = fileSize / pageSize;

          for (var i = 0; i < diff; i++) {
            pageKeysToFlush.add(new PageKey(fileId, startPageIndex + i));
          }
        }

        var pageEnd = pageKey.pageIndex * pageSize + pageSize;
        if (pageEnd > fileSize) {
          fileIdSizeMap.put(fileId, pageEnd);
        }

        if (pageKeysToFlush.size() >= pagesFlushLimit - chunksSize) {
          break;
        }
        pageKeysToFlush.add(pageKey);
      }

      long lastPageIndex = -1;
      long lastFileId = -1;

      if (logicalFiles != null) {
        final var plan = precedingCachedPages(
            pageKeysToFlush, pagesFlushLimit - chunksSize, coverageBudget, selectedPages);
        coverageBudget = plan.remainingVisits();
        pageKeysToFlush.clear();
        for (final var key : plan.keys()) {
          if (pageKeysToFlush.size() >= pagesFlushLimit - chunksSize) {
            break;
          }
          pageKeysToFlush.add(key);
        }
      }
      for (final var pageKey : pageKeysToFlush) {
        if (lastFileId == -1) {
          if (!chunk.isEmpty()) {
            throw new IllegalStateException("Chunk is not empty !");
          }
        } else {
          if (lastPageIndex == -1) {
            throw new IllegalStateException("Last page index is -1");
          }

          if (lastFileId != pageKey.fileId || lastPageIndex != pageKey.pageIndex - 1) {
            if (!chunk.isEmpty()) {
              chunks.add(chunk);
              chunksSize += chunk.size();
              chunk = new ArrayList<>();
            }
          }
        }

        final var pointer = writeCachePages.get(pageKey);

        if (pointer == null) {
          // we marked page as dirty but did not put it in cache yet
          if (!chunk.isEmpty()) {
            chunks.add(chunk);
          }

          break flushCycle;
        }

        long sharedStamp = pointer.tryAcquireSharedLock();
        if (sharedStamp != 0) {
          final LogSequenceNumber fullLogLSN;
          final PageWriteTracker.PageWriteAttempt writeAttempt;

          final var directPointer =
              bufferPool.acquireDirect(false, Intention.COPY_PAGE_DURING_FLUSH);
          final var copy = directPointer.getNativeByteBuffer();
          assert copy.position() == 0;
          try {
            final var buffer = pointer.getBuffer();

            fullLogLSN = pointer.getEndLSN();

            assert buffer != null;
            assert buffer.position() == 0;
            assert copy.position() == 0;

            copy.put(0, buffer, 0, buffer.capacity());

            writeAttempt = removeFromDirtyPagesForWrite(pageKey, pointer);
            if (selectedPages != null) {
              selectedPages.add(pageKey);
            }

            copiedPages++;
          } finally {
            pointer.releaseSharedLock(sharedStamp);
          }

          if (fullLogLSN != null
              && (maxFullLogLSN == null || fullLogLSN.compareTo(maxFullLogLSN) > 0)) {
            maxFullLogLSN = fullLogLSN;
          }

          copy.position(0);

          // Store the shared lock stamp for later validation in removeWrittenPagesFromCache.
          // validate(stamp) returns false if any exclusive lock was acquired since the stamp
          // was issued — semantically identical to a version mismatch, since the version only
          // incremented under exclusive lock.
          chunk.add(
              new WritePageContainer(sharedStamp, copy, directPointer, pointer, writeAttempt));

          if (chunksSize + chunk.size() >= pagesFlushLimit) {
            chunks.add(chunk);
            chunksSize += chunk.size();
            chunk = new ArrayList<>(16);

            lastPageIndex = -1;
            lastFileId = -1;
          } else {
            lastPageIndex = pageKey.pageIndex;
            lastFileId = pageKey.fileId;
          }
        } else {
          pageCacheCounters.recordFlushSkip();
          if (!chunk.isEmpty()) {
            chunks.add(chunk);
            chunksSize += chunk.size();
            chunk = new ArrayList<>(16);
          }

          lastPageIndex = -1;
          lastFileId = -1;

          final var fileSize = selectedFileSize(pageKey.fileId, chunks, chunk);
          if (fileSize < 0) {
            continue;
          }
          if (pageKey.pageIndex * pageSize >= fileSize) {
            // if we can not write at least one page outside of the size of the file on disk
            // we should stop the process because otherwise hole in the file during restore
            // after crash will be treated as a invalid data and restore process will be aborted

            break flushCycle;
          }
        }
      }

      var chunksSizeBeforeFlush = chunksSize;

      if (!chunk.isEmpty()) {
        chunks.add(chunk);
        chunksSize += chunk.size();
        chunk = new ArrayList<>(16);
      }

      // Advance to the next segment when either:
      //  (a) the inner iterator is exhausted (all pages in the segment have been
      //      consumed — either collected into pageKeysToFlush or skipped because
      //      their file was concurrently deleted), or
      //  (b) no progress was made on this pass (chunksSize did not increase),
      //      which happens when all pages in pageKeysToFlush were skipped in the
      //      for-loop (e.g., files deleted between the collection and flush phases,
      //      or all page locks failed on pages whose files are now deleted).
      // Without this, the outer flushCycle loop would retry the same segment
      // indefinitely when all its pages reference concurrently deleted files.
      if (!lsnPagesIterator.hasNext() || chunksSize == chunksSizeBeforeFlush) {
        currentSegment++;

        if (currentSegment >= segEnd) {
          break;
        }
      }
    }

    // Use partitionAndFlushChunks for defense-in-depth: if a non-durable page ever
    // leaked into dirtyPages (bypassing the updateDirtyPagesTable guard), it would be
    // routed to flushNonDurablePages instead of going through the DWL/fsync path.
    // The assert at the top of the dirty-page iteration loop is the primary guard,
    // but it is disabled in production (-ea not set).
    final var flushedPages = partitionAndFlushChunks(chunks, maxFullLogLSN);
    if (copiedPages != flushedPages) {
      throw new IllegalStateException(
          "Copied pages (" + copiedPages + " ) != flushed pages (" + flushedPages + ")");
    }
  }

  LogicalPageFileTable.Extents lifetimeToken(int internalFileId) {
    final var state = logicalFiles == null ? null : logicalFiles.state(internalFileId);
    return state == null ? null : state.extents();
  }

  void writeValidPageInFile(int internalFileId, int pageIndex) {
    writeValidPageInFile(internalFileId, pageIndex, lifetimeToken(internalFileId));
  }

  void writeValidPageInFile(int internalFileId, int pageIndex,
      LogicalPageFileTable.Extents token) {
    if (logicalFiles != null) {
      if (stopFlush || flushError != null) {
        return;
      }
      try {
        writeMaterializedBlank(internalFileId, pageIndex, token);
      } catch (IOException | InterruptedException cause) {
        final var failure = BaseException.wrapException(
            new StorageException(storageName, "Error writing initial blank page"), cause,
            storageName);
        latchLogicalFlushError(failure);
        throw failure;
      } catch (RuntimeException | Error failure) {
        latchLogicalFlushError(failure);
        throw failure;
      }
      return;
    }
    if (flushError != null) {
      LogManager.instance()
          .error(
              this,
              "Can not write valid page in file because of the problems with data write, %s",
              null,
              flushError.getMessage());
      // Abandon the stamp after a latched write failure. executePeriodicFlush and
      // executeFlush also skip writes, while executeFileFlush and executeFlushTillSegment
      // throw instead of claiming durable completion. executeFindDirtySegment still reports
      // recovery protection, and syncDataFiles synchronizes files without cutting WAL.
      //
      // The write it skips cannot corrupt existing data — the guard below only writes when
      // getUnderlyingFileSize() <= pagePosition, i.e. strictly at or past end-of-file, so it
      // appends and never overwrites. What the early return avoids is issuing *new* physical
      // writes after a write failure has already been latched: this path writes through
      // file.write directly, bypassing the double-write log and any fsync, and flushError is
      // monotone and escalates via AbstractStorage.setInError, so the file is on its way to
      // read-only. Extending it further only widens torn-page exposure for a page no healthy
      // reader will reach, and recovery re-derives the physical size and re-runs the
      // idempotent gap-fill stamp anyway.
      return;
    }

    if (stopFlush) {
      return;
    }

    try {
      var pagePosition = (long) pageIndex * pageSize;
      var entry = files.acquire(externalFileId(internalFileId));
      if (entry == null) {
        // The file disappeared between this task being queued and it running: loadOrAdd's
        // extend / gap-fill branches submit EnsurePageIsValidInFileTask asynchronously, and
        // the live producer of that window is deleteFile -> executeDeleteFile, which calls
        // files.remove after the task was queued. (The whole-cache close() also removes every
        // file, but it sets stopFlush first, so the guard above already covers it.)
        // Nothing can be stamped for a file that is gone, so bail out
        // instead of dereferencing null.
        //
        // WARN rather than a silent skip, deliberately asymmetric with the null-entry skips on
        // the fsync paths (fsyncFiles, and the callFsync loop in executeFileFlush): there a
        // concurrently deleted file genuinely has nothing left to sync, so the null case is a
        // benign no-op. Here an allocation has already been acknowledged to a caller for a page
        // whose file has vanished; that is recoverable (the missing stamp can never be read
        // back from a file that no longer exists) but unexpected, so it must stay visible.
        LogManager.instance()
            .warn(
                this,
                "%s: skipping blank-page stamp for file id %d, page %d - the file was removed"
                    + " before the asynchronous page validation task ran",
                (Throwable) null,
                storageName,
                internalFileId,
                pageIndex);
        return;
      }
      try {
        var file = entry.get();
        if (file.getUnderlyingFileSize() <= pagePosition) {
          var pointer =
              DirectMemoryAllocator.instance()
                  .allocate(pageSize, true, Intention.ADD_NEW_PAGE_IN_FILE);
          try {
            var buffer = pointer.getNativeByteBuffer();
            DurablePage.setLogSequenceNumberForPage(buffer, new LogSequenceNumber(-1, -1));
            addMagicChecksumAndEncryption(internalFileId, pageIndex, buffer);

            buffer.position(0);
            file.write(pagePosition, buffer);
          } finally {
            DirectMemoryAllocator.instance().deallocate(pointer);
          }
        }
      } finally {
        files.release(entry);
      }
    } catch (final IOException | java.lang.InterruptedException e) {
      throw BaseException.wrapException(
          new StorageException(storageName,
              "Storage : "
                  + storageName
                  + "Error during of writing initial blank page for file  "
                  + fileNameById(externalFileId(internalFileId))),
          e, storageName);
    }
  }

  private int flushPages(
      final ArrayList<ArrayList<WritePageContainer>> chunks, final LogSequenceNumber fullLogLSN)
      throws java.lang.InterruptedException, IOException {
    if (chunks.isEmpty()) {
      return 0;
    }

    var requiredLsn = fullLogLSN;
    if (logicalFiles != null) {
      for (final var chunk : chunks) {
        for (final var page : chunk) {
          final var pointer = page.originalPagePointer;
          final var state = logicalFiles.live(internalFileId(pointer.getFileId()));
          final var creating = state == null ? null : state.creationLsn();
          // A null creation LSN adds no WAL dependency.
          if (creating != null && (requiredLsn == null || creating.compareTo(requiredLsn) > 0)) {
            requiredLsn = creating;
          }
        }
      }
    }
    if (requiredLsn != null) {
      var flushedLSN = writeAheadLog.getFlushedLsn();
      while (flushedLSN == null || flushedLSN.compareTo(requiredLsn) < 0) {
        writeAheadLog.flush();
        flushedLSN = writeAheadLog.getFlushedLsn();
      }
    }

    final DoubleWriteLog.AppendResult appendResult;
    final var retentionAttempts = new ArrayList<PageRetentionState.WriteAttempt>();

    var flushedPages = 0;

    final var containerPointers = new ArrayList<Pointer>(chunks.size());
    final var containerBuffers = new ArrayList<ByteBuffer>(chunks.size());
    final var chunkPageIndexes = new IntArrayList(chunks.size());
    final var chunkFileIds = new IntArrayList(chunks.size());

    final var buffersByFileId =
        new Long2ObjectOpenHashMap<ArrayList<RawPairLongObject<ByteBuffer>>>();
    try {
      flushedPages =
          copyPageChunksIntoTheBuffers(
              chunks,
              flushedPages,
              containerPointers,
              containerBuffers,
              buffersByFileId,
              chunkPageIndexes,
              chunkFileIds);
      appendResult = doubleWriteLog.write(containerBuffers, chunkFileIds, chunkPageIndexes);
      if (appendResult.segment() != null) {
        for (final var chunk : chunks) {
          for (final var page : chunk) {
            retentionAttempts.add(pageRetentionState.appendSucceeded(
                page.originalPagePointer, appendResult.segment(), true));
          }
        }
      }
      try {
        // Drain every submitted write before reporting any outcome or running synchronization.
        writePageChunksToFiles(buffersByFileId);
      } catch (final Exception | Error failure) {
        pageRetentionState.writesFailed(retentionAttempts);
        throw failure;
      }
      for (final var attempt : retentionAttempts) {
        pageRetentionState.writeSucceeded(attempt, callFsync);
      }
      if (appendResult.syncRequired()
          || (!deferDwlCleanup && pageRetentionState.synchronizationLimitReached())) {
        fsyncFiles(appendResult.syncToken());
      }
    } catch (final Exception | Error e) {
      // Release per-page copy buffers on error to prevent direct memory leak.
      // Each WritePageContainer holds a pageCopyDirectMemoryPointer allocated by
      // the caller (bufferPool.acquireDirect); normally released by
      // removeWrittenPagesFromCache, which is skipped on the error path.
      // We catch Error (not just Exception) because this method re-throws —
      // buffers must be released before any throwable propagates to the caller.
      for (final var chunk : chunks) {
        for (final var chunkPage : chunk) {
          bufferPool.release(chunkPage.pageCopyDirectMemoryPointer);
        }
      }
      throw e;
    } finally {
      for (final var containerPointer : containerPointers) {
        if (containerPointer != null) {
          DirectMemoryAllocator.instance().deallocate(containerPointer);
        }
      }
    }

    removeWrittenPagesFromCache(chunks);

    // The writes above were awaited, so these pages reached their data files and no longer
    // hold back WAL segment deletion. Reached the files, not synchronized to stable storage:
    // the final synchronization stays a separate step before any segment is deleted.
    confirmPagesWritten(chunks);

    return flushedPages;
  }

  /**
   * Flushes non-durable pages to their data files without WAL sync, double-write log, or
   * fsync. Non-durable data is discarded on crash, so these protections are unnecessary.
   * On I/O error, logs a warning but does NOT set {@code flushError} — a non-durable flush
   * failure must not block durable flushes.
   */
  private int flushNonDurablePages(final ArrayList<ArrayList<WritePageContainer>> chunks) {
    if (chunks.isEmpty()) {
      return 0;
    }

    // Count total pages upfront so we can return the correct count even on error.
    // The caller (flushExclusiveWriteCache) already incremented copiedPages for these
    // pages, so returning a matching count prevents the copiedPages != flushedPages
    // invariant check from crashing the flush thread on a non-durable I/O error.
    var totalPages = 0;
    for (final var chunk : chunks) {
      totalPages += chunk.size();
    }

    var flushedPages = 0;

    final var containerPointers = new ArrayList<Pointer>(chunks.size());
    final var containerBuffers = new ArrayList<ByteBuffer>(chunks.size());
    final var chunkPageIndexes = new IntArrayList(chunks.size());
    final var chunkFileIds = new IntArrayList(chunks.size());

    final var buffersByFileId =
        new Long2ObjectOpenHashMap<ArrayList<RawPairLongObject<ByteBuffer>>>();
    try {
      flushedPages =
          copyPageChunksIntoTheBuffers(
              chunks,
              flushedPages,
              containerPointers,
              containerBuffers,
              buffersByFileId,
              chunkPageIndexes,
              chunkFileIds);
      // Skip doubleWriteLog.write() — non-durable pages do not need DWL protection
      writePageChunksToFiles(buffersByFileId);
      // Skip fsyncFiles() — non-durable data does not need to be forced to stable storage
    } catch (final Exception | Error e) {
      // Ordinary data errors are retryable. A fatal logical file failure stops the flush.
      // Do NOT call removeWrittenPagesFromCache here — pages may not have been written
      // successfully, so they must remain in the write cache for retry on the next flush.
      // We catch Error (not just Exception) so that per-page copy buffers are released
      // even on OOM or other fatal conditions — matching the flushPages error path.
      LogManager.instance()
          .warn(
              this,
              "Error flushing non-durable pages in storage %s. Data will be discarded on crash.",
              e,
              storageName);
      // Release per-page copy buffers to prevent direct memory leak. Each
      // WritePageContainer holds a pageCopyDirectMemoryPointer allocated by the caller
      // (bufferPool.acquireDirect); normally released by removeWrittenPagesFromCache,
      // which we skip on error.
      for (final var chunk : chunks) {
        for (final var chunkPage : chunk) {
          bufferPool.release(chunkPage.pageCopyDirectMemoryPointer);
        }
      }
      if (logicalFiles != null && flushError != null) {
        throw BaseException.wrapException(
            new StorageException(storageName, "Fatal page-file failure"), flushError, storageName);
      }
      return totalPages;
    } finally {
      for (final var containerPointer : containerPointers) {
        if (containerPointer != null) {
          DirectMemoryAllocator.instance().deallocate(containerPointer);
        }
      }
    }

    removeWrittenPagesFromCache(chunks);

    return flushedPages;
  }

  /**
   * Partitions chunks by durability and flushes each group through the appropriate path:
   * durable chunks go through {@link #flushPages} (WAL sync + DWL + fsync), non-durable
   * chunks go through {@link #flushNonDurablePages} (write only, no crash protection).
   *
   * @return total number of pages flushed across both paths
   */
  private int partitionAndFlushChunks(
      final ArrayList<ArrayList<WritePageContainer>> chunks,
      final LogSequenceNumber fullLogLSN)
      throws java.lang.InterruptedException, IOException {
    if (chunks.isEmpty()) {
      return 0;
    }

    // Capture a consistent snapshot of the non-durable file ID set. The volatile read
    // happens once here instead of per-chunk, ensuring all chunks in a single call are
    // classified against the same snapshot.
    final var localNonDurableFileIds = nonDurableFileIds;

    // Fast path: when no non-durable files exist (common case for existing databases),
    // skip partitioning entirely — all chunks are durable.
    if (localNonDurableFileIds.isEmpty()) {
      return flushPages(chunks, fullLogLSN);
    }

    final var durableChunks = new ArrayList<ArrayList<WritePageContainer>>(chunks.size());
    final var nonDurableChunks = new ArrayList<ArrayList<WritePageContainer>>(chunks.size());

    for (final var chunk : chunks) {
      if (chunk.isEmpty()) {
        continue;
      }
      // All pages in a chunk share the same file (chunks are split on file boundaries
      // in flushExclusiveWriteCache and executeFileFlush), so checking the first page
      // is sufficient to classify the entire chunk.
      final var firstPage = chunk.getFirst();
      final var fileId = firstPage.originalPagePointer.getFileId();
      if (localNonDurableFileIds.contains(internalFileId(fileId))) {
        nonDurableChunks.add(chunk);
      } else {
        durableChunks.add(chunk);
      }
    }

    var flushed = 0;
    try {
      flushed += flushPages(durableChunks, fullLogLSN);
    } catch (final Exception | Error e) {
      // If the durable flush fails, release non-durable chunk buffers that would
      // otherwise leak (flushNonDurablePages is never called on the error path).
      for (final var chunk : nonDurableChunks) {
        for (final var chunkPage : chunk) {
          bufferPool.release(chunkPage.pageCopyDirectMemoryPointer);
        }
      }
      throw e;
    }
    flushed += flushNonDurablePages(nonDurableChunks);
    return flushed;
  }

  private boolean isPagePublished(PageKey pageKey) {
    if (logicalFiles == null) {
      return true;
    }
    final var state = logicalFiles.live(pageKey.fileId);
    return state != null && state.diskExtent() > pageKey.pageIndex;
  }

  private CachePointer removePublishedPage(PageKey pageKey) {
    if (logicalFiles == null) {
      return writeCachePages.remove(pageKey);
    }
    final var coverageLock = cachedPageCoverage.acquireExclusiveLock(pageKey.fileId);
    try {
      final var pointer = writeCachePages.remove(pageKey);
      cachedPageCoverage.remove(pageKey.fileId, pageKey.pageIndex);
      return pointer;
    } finally {
      coverageLock.unlock();
    }
  }

  private void removeWrittenPagesFromCache(ArrayList<ArrayList<WritePageContainer>> chunks) {
    for (final List<WritePageContainer> chunk : chunks) {
      for (var chunkPage : chunk) {
        // Always release the page copy's direct memory, even if stamp validation
        // fails. Without this, the buffer pool allocation made during the flush copy
        // phase (e.g., in executeFileFlush) would leak.
        try {
          final var pointer = chunkPage.originalPagePointer;

          final var pageKey =
              new PageKey(internalFileId(pointer.getFileId()), pointer.getPageIndex());

          final var lock = lockManager.acquireExclusiveLock(pageKey);
          try {
            // Validate the stamp captured during the copy phase. If no exclusive lock was
            // acquired on the PageFrame since the copy, the page data is still consistent
            // and the write cache entry can be removed. This is semantically identical to
            // the old version comparison: version only incremented under exclusive lock,
            // and validate(stamp) detects any exclusive lock acquisition since the stamp.
            final var pageFrame = pointer.getPageFrame();
            assert pageFrame != null : "Write cache page must have a PageFrame";
            // validate() works on released read stamps — it checks only the write-lock
            // sequence counter, not whether the read lock is still held.
            if (pageFrame != null && pageFrame.validate(chunkPage.pageStamp)
                && isPagePublished(pageKey)) {
              var removed = removePublishedPage(pageKey);
              if (removed == null) {
                throw new IllegalStateException("Page is not found in write cache");
              }

              writeCacheSize.decrementAndGet();

              // Decrement BEFORE nulling the listener: the page was flushed
              // successfully, so the listener notification should fire and let
              // removeOnlyWriters do the exclusive-write accounting.
              // (Contrast with doRemoveCachePages, which nulls the listener first
              // because the file is being dropped and the notification must be
              // suppressed, and therefore performs the exclusiveWritePages /
              // exclusiveWriteCacheSize bookkeeping by hand instead.)
              pointer.decrementWritersReferrer();
              pointer.setWritersListener(null);
            }
          } finally {
            lock.unlock();
          }
        } finally {
          bufferPool.release(chunkPage.pageCopyDirectMemoryPointer);
        }
      }
    }
  }

  private int copyPageChunksIntoTheBuffers(
      ArrayList<ArrayList<WritePageContainer>> chunks,
      int flushedPages,
      ArrayList<Pointer> containerPointers,
      ArrayList<ByteBuffer> containerBuffers,
      Long2ObjectOpenHashMap<ArrayList<RawPairLongObject<ByteBuffer>>> buffersByFileId,
      IntArrayList chunkPageIndexes,
      IntArrayList chunkFileIds) {
    for (final List<WritePageContainer> chunk : chunks) {
      if (chunk.isEmpty()) {
        continue;
      }
      flushedPages += chunk.size();

      final var containerPointer =
          DirectMemoryAllocator.instance()
              .allocate(
                  chunk.size() * pageSize, false, Intention.ALLOCATE_CHUNK_TO_WRITE_DATA_IN_BATCH);
      final var containerBuffer = containerPointer.getNativeByteBuffer();

      containerPointers.add(containerPointer);
      containerBuffers.add(containerBuffer);
      assert containerBuffer.position() == 0;

      for (var chunkPage : chunk) {
        final var buffer = chunkPage.copyOfPage;

        final var pointer = chunkPage.originalPagePointer;

        addMagicChecksumAndEncryption(
            extractFileId(pointer.getFileId()), pointer.getPageIndex(), buffer);

        buffer.position(0);
        containerBuffer.put(buffer);
      }

      final var firstPage = chunk.getFirst();
      final var firstCachePointer = firstPage.originalPagePointer;

      final var fileId = firstCachePointer.getFileId();
      final var pageIndex = firstCachePointer.getPageIndex();

      var fileBuffers = buffersByFileId.computeIfAbsent(fileId, (id) -> new ArrayList<>());
      fileBuffers.add(new RawPairLongObject<>(((long) pageIndex) * pageSize, containerBuffer));

      chunkPageIndexes.add(pageIndex);
      chunkFileIds.add(internalFileId(fileId));
    }
    return flushedPages;
  }

  private void writePageChunksToFiles(
      Long2ObjectOpenHashMap<ArrayList<RawPairLongObject<ByteBuffer>>> buffersByFileId)
      throws java.lang.InterruptedException, IOException {
    final var submittedWrites = new ArrayList<SubmittedWrite>(buffersByFileId.size());
    Throwable failure = null;
    try {
      final var filesIterator = buffersByFileId.long2ObjectEntrySet().iterator();
      Long2ObjectMap.Entry<ArrayList<RawPairLongObject<ByteBuffer>>> entry = null;
      final var slotWait = new OpenFileSlotWait(openFileSlotNanos());

      while (entry != null || filesIterator.hasNext()) {
        if (entry == null) {
          entry = filesIterator.next();
        }

        final var internalId = extractFileId(entry.getLongKey());
        final var state = logicalFiles == null ? null : requireWriterFile(internalId);
        if (logicalFiles != null) {
          if (state == null) {
            entry = null;
            continue;
          }
          if (!state.diskPresent()) {
            if (files.get(entry.getLongKey()) == null) {
              // Admission may wait for a slot. Release all handles owned by this batch first.
              drainSubmittedWrites(submittedWrites);
              createPendingPageFile(internalId, state);
            } else if (pendingCreationHandles.get(internalId) != state.extents()) {
              throw logicalPageFileFailure(
                  "Unmaterialized file has an unowned handle " + internalId);
            }
          } else {
            pendingCreationHandles.remove(internalId);
          }
        }
        final var fileEntry = files.tryAcquire(entry.getLongKey());
        if (fileEntry == null) {
          if (Thread.interrupted()) {
            throw new java.lang.InterruptedException("Interrupted while waiting for an open file");
          }
          if (submittedWrites.isEmpty()) {
            final var waitingFile = entry.getLongKey();
            slotWait.noProgress(openFileSlotNanos(), () -> LogManager.instance().warn(this,
                "Storage %s cannot acquire file %d (open files %d, limit %d). "
                    + "The file may be missing or all open files may be in use.",
                (Throwable) null, storageName, waitingFile,
                files.openFilesCount(), files.openFilesLimit()));
            Thread.sleep(1);
          } else {
            drainSubmittedWrites(submittedWrites);
          }
          continue;
        }
        slotWait.progress(openFileSlotNanos());

        try {
          long prefix = 0;
          if (logicalFiles != null) {
            // The caller keeps lifecycle state stable through the drain. The lifetime token
            // rejects obsolete completion but does not itself provide lifecycle exclusion.
            try {
              for (final var buffer : entry.getValue()) {
                fileEntry.get().reserveSpaceThrough(buffer.first + buffer.second.limit());
              }
              prefix = prepareMaterializedWrite(internalId, state, fileEntry.get(),
                  entry.getValue());
            } catch (IOException | RuntimeException | Error failureDuringInitialization) {
              if (!state.diskPresent()) {
                final var fatal = new PageFileFailure("Pending page-file initialization failed "
                    + internalId, failureDuringInitialization);
                latchLogicalFlushError(fatal);
                throw fatal;
              }
              throw failureDuringInitialization;
            }
          }
          submittedWrites.add(new SubmittedWrite(fileEntry, fileEntry.get().write(entry.getValue()),
              internalId, state == null ? null : state.extents(), prefix));
        } catch (final Throwable t) {
          try {
            files.release(fileEntry);
          } catch (final Throwable releaseFailure) {
            if (releaseFailure != t) {
              t.addSuppressed(releaseFailure);
            }
          }
          throw t;
        }
        entry = null;
      }

      drainSubmittedWrites(submittedWrites);
    } catch (final Throwable t) {
      failure = t;
      rethrowWriteFailure(t);
    } finally {
      try {
        drainSubmittedWrites(submittedWrites);
      } catch (final Throwable drainFailure) {
        if (failure != null) {
          if (failure != drainFailure) {
            failure.addSuppressed(drainFailure);
          }
        } else {
          rethrowWriteFailure(drainFailure);
        }
      }
    }
  }

  private void createPendingPageFile(int internalId, LogicalPageFileTable.State state)
      throws IOException {
    if (!logicalFiles.isCurrent(internalId, state.extents())) {
      throw logicalPageFileFailure("Obsolete pending page-file incarnation " + internalId);
    }
    if (state.nonDurable() && !savedNonDurableFileIds.contains(internalId)) {
      throw logicalPageFileFailure(
          "Pending non-durable file lacks registry evidence " + internalId);
    }
    final var file = createFileHandle(PageFileNames.layout28(state.identity()), internalId);
    try {
      createFile(file, false, true);
      admitRegistrationHandle(externalFileId(internalId), file);
      pendingCreationHandles.put(internalId, state.extents());
      // Handle admission is not reader-visible materialization. Completion publishes the prefix.
    } catch (IOException | java.lang.InterruptedException | RuntimeException | Error failure) {
      if (failure instanceof java.lang.InterruptedException) {
        Thread.currentThread().interrupt();
      }
      final var fatal = new PageFileFailure("Pending page-file creation failed " + internalId,
          failure);
      latchLogicalFlushError(fatal);
      throw fatal;
    }
  }

  private void admitRegistrationHandle(long fileId, File file)
      throws java.lang.InterruptedException {
    try {
      files.add(fileId, file);
    } catch (java.lang.InterruptedException | RuntimeException | Error failure) {
      if (files.get(fileId) != file) {
        closeUnadmittedFile(file, failure);
      }
      throw failure;
    }
  }

  private long prepareMaterializedWrite(int internalId, LogicalPageFileTable.State state, File file,
      ArrayList<RawPairLongObject<ByteBuffer>> buffers) throws IOException {
    buffers.sort(java.util.Comparator.comparingLong(buffer -> buffer.first));
    long cursor = state.diskExtent();
    long prefix = cursor;
    for (final var buffer : buffers) {
      final long start = buffer.first / pageSize;
      final long end = (buffer.first + buffer.second.limit()) / pageSize;
      for (; cursor < start; cursor++) {
        final boolean initialized = initializeUncachedPage(internalId, cursor, file);
        if (initialized && prefix == cursor) {
          prefix++;
        }
      }
      if (prefix >= start) {
        prefix = Math.max(prefix, end);
      }
      cursor = Math.max(cursor, end);
    }
    return prefix;
  }

  /** The page-key lock excludes cache insertion through the synchronous blank write. */
  private boolean initializeUncachedPage(int internalId, long pageIndex, File file)
      throws IOException {
    final var key = new PageKey(internalId, pageIndex);
    beforeBlankPageLock();
    final var lock = lockManager.acquireExclusiveLock(key);
    try {
      if (writeCachePages.containsKey(key)) {
        return false;
      }
      final var pointer = DirectMemoryAllocator.instance()
          .allocate(pageSize, true, Intention.ADD_NEW_PAGE_IN_FILE);
      try {
        final var buffer = pointer.getNativeByteBuffer();
        DurablePage.setLogSequenceNumberForPage(buffer, new LogSequenceNumber(-1, -1));
        addMagicChecksumAndEncryption(internalId, Math.toIntExact(pageIndex), buffer);
        buffer.position(0);
        file.reserveSpaceThrough((pageIndex + 1) * pageSize);
        file.write(java.util.List.of(new RawPairLongObject<>(pageIndex * pageSize, buffer)))
            .await();
      } finally {
        DirectMemoryAllocator.instance().deallocate(pointer);
      }
      return true;
    } finally {
      lock.unlock();
    }
  }

  /** Test seam immediately before the final cache-absence critical section. */
  void beforeBlankPageLock() {
  }

  private void writeMaterializedBlank(int internalId, int pageIndex,
      LogicalPageFileTable.Extents token) throws IOException, InterruptedException {
    // Reject obsolete work before inspecting the handle or coverage for the same ID.
    final var current = logicalFiles.state(internalId);
    if (current == null) {
      throw logicalPageFileFailure("Missing live page-file registration " + internalId);
    }
    if (current.kind() != LogicalPageFileTable.Kind.LIVE || current.extents() != token) {
      return;
    }
    final var state = requireWriterFile(internalId);
    if (state == null || state.diskExtent() > pageIndex) {
      return;
    }
    if (!state.diskPresent()) {
      if (!cachedPageCoverage.covers(internalId, pageIndex, token)) {
        throw logicalPageFileFailure("Pending blank has no covering changed image: " + internalId
            + ":" + pageIndex);
      }
      return;
    }
    final var entry = files.acquire(externalFileId(internalId));
    if (entry == null) {
      throw logicalPageFileFailure("Missing materialized registration " + internalId);
    }
    try {
      long prefix = state.diskExtent();
      while (prefix <= pageIndex && initializeUncachedPage(internalId, prefix, entry.get())) {
        prefix++;
      }
      logicalFiles.publishCompleted(internalId, token, prefix);
    } finally {
      files.release(entry);
    }
  }

  // Only a verified drop allows the writer to discard work without looking up a handle.
  @Nullable private LogicalPageFileTable.State requireWriterFile(int internalId)
      throws PageFileFailure {
    final var state = logicalFiles.live(internalId);
    if (state == null) {
      if (logicalFiles.deleted(internalId)) {
        return null;
      }
      throw logicalPageFileFailure("Missing live page-file registration " + internalId);
    }
    if (state.diskPresent()) {
      final var file = files.get(externalFileId(internalId));
      if (file == null || !file.exists()) {
        throw logicalPageFileFailure("Missing materialized page file " + internalId);
      }
    }
    return state;
  }

  private PageFileFailure logicalPageFileFailure(String message) {
    final var failure = new PageFileFailure(message);
    latchLogicalFlushError(failure);
    return failure;
  }

  /** Allows tests to advance the wait clock without waiting for real time to pass. */
  long openFileSlotNanos() {
    return System.nanoTime();
  }

  /**
   * Checks materialization before selecting pages. Only the ordinary cache may skip a
   * missing handle, since logical files cannot be removed while this writer owns selection.
   */
  private long selectedFileSize(int internalId, ArrayList<ArrayList<WritePageContainer>> chunks,
      ArrayList<WritePageContainer> chunk) throws IOException {
    if (logicalFiles == null) {
      final var file = files.get(externalFileId(internalId));
      return file == null ? -1 : file.getUnderlyingFileSize();
    }
    try {
      final var state = requireWriterFile(internalId);
      return state == null ? -1 : state.diskExtent() * pageSize;
    } catch (PageFileFailure failure) {
      abandonSelectedPages(chunks, chunk);
      throw failure;
    }
  }

  /** Returns unsubmitted copies to the pool after transferring their LSNs back to dirty pages. */
  private void abandonSelectedPages(ArrayList<ArrayList<WritePageContainer>> chunks,
      ArrayList<WritePageContainer> chunk) {
    final var released = Collections.newSetFromMap(new IdentityHashMap<Pointer, Boolean>());
    final var selected = new ArrayList<>(chunks);
    selected.add(chunk);
    for (final var selectedChunk : selected) {
      for (final var page : selectedChunk) {
        if (released.add(page.pageCopyDirectMemoryPointer)) {
          final var lsn = pageWriteTracker.requiredLsn(page.writeAttempt);
          if (lsn != null) {
            final var pointer = page.originalPagePointer;
            final var key =
                new PageKey(internalFileId(pointer.getFileId()), pointer.getPageIndex());
            dirtyPages.merge(key, lsn, LogSequenceNumberUtils::earliest);
            pageWriteTracker.pageWriteCompleted(page.writeAttempt);
          }
          bufferPool.release(page.pageCopyDirectMemoryPointer);
        }
      }
    }
  }

  /** Tracks time without a successful file acquisition. */
  static final class OpenFileSlotWait {

    private long lastProgressNanos;
    private long lastWarningNanos;

    OpenFileSlotWait(long startNanos) {
      lastProgressNanos = startNanos;
      lastWarningNanos = startNanos;
    }

    void progress(long nowNanos) {
      lastProgressNanos = nowNanos;
      lastWarningNanos = nowNanos;
    }

    void noProgress(long nowNanos, Runnable warning) {
      if (nowNanos - lastProgressNanos >= OPEN_FILE_STALL_WARN_NANOS
          && nowNanos - lastWarningNanos >= (lastWarningNanos == lastProgressNanos
              ? OPEN_FILE_STALL_WARN_NANOS : OPEN_FILE_STALL_REPEAT_NANOS)) {
        lastWarningNanos = nowNanos;
        warning.run();
      }
    }
  }

  /** Awaits every issued write before releasing its file handle and source buffers. */
  private void drainSubmittedWrites(final ArrayList<SubmittedWrite> submittedWrites)
      throws java.lang.InterruptedException, IOException {
    if (submittedWrites.isEmpty()) {
      return;
    }

    final var writes = new ArrayList<>(submittedWrites);
    submittedWrites.clear();
    Throwable failure = null;
    // A failed await may leave the interrupt flag set. Clear it between writes so the
    // remaining started writes can finish, then restore it for the caller after the drain.
    boolean interrupted = Thread.interrupted();
    for (final var write : writes) {
      try {
        write.result.await();
        if (write.token != null) {
          logicalFiles.publishCompleted(write.internalFileId, write.token, write.completedPrefix);
        }
      } catch (final Throwable t) {
        if (failure == null) {
          failure = t;
        } else if (failure != t) {
          failure.addSuppressed(t);
        }
      } finally {
        interrupted |= Thread.interrupted();
      }
    }
    // Release all acquired files even if one release fails. No page buffer may be freed
    // before the wait loop above has seen every started write finish.
    for (final var write : writes) {
      try {
        files.release(write.fileEntry);
      } catch (final Throwable t) {
        if (failure == null) {
          failure = t;
        } else if (failure != t) {
          failure.addSuppressed(t);
        }
      }
    }

    if (interrupted) {
      Thread.currentThread().interrupt();
    }
    if (failure != null) {
      rethrowWriteFailure(failure);
    }
  }

  private static void rethrowWriteFailure(final Throwable failure)
      throws java.lang.InterruptedException, IOException {
    if (failure instanceof java.lang.InterruptedException interrupted) {
      throw interrupted;
    }
    if (failure instanceof IOException ioException) {
      throw ioException;
    }
    if (failure instanceof RuntimeException runtimeException) {
      throw runtimeException;
    }
    if (failure instanceof Error error) {
      throw error;
    }
    throw new IOException("Unexpected page write failure", failure);
  }

  private record SubmittedWrite(ClosableEntry<Long, File> fileEntry, IOResult result,
      int internalFileId, LogicalPageFileTable.Extents token, long completedPrefix) {
  }

  private record SelectionPlan(TreeSet<PageKey> keys, long remainingVisits) {
  }

  /** Includes cached predecessors, even if the read cache still owns them. */
  private SelectionPlan precedingCachedPages(Iterable<PageKey> selected, long seedLimit,
      long remainingVisits, Set<PageKey> alreadySelected) {
    final var result = new TreeSet<PageKey>();
    final var upperByFile = new TreeMap<Integer, Long>();
    for (final var key : selected) {
      if (result.size() >= seedLimit) {
        break;
      }
      result.add(key);
      upperByFile.merge(key.fileId, key.pageIndex, Math::max);
    }
    for (final var entry : upperByFile.entrySet()) {
      final int fileId = entry.getKey();
      final long upper = entry.getValue();
      final var state = logicalFiles.live(fileId);
      if (state == null || state.diskExtent() >= upper) {
        continue;
      }
      final var pages = cachedPageCoverage.scanThrough(
          fileId, state.extents(), state.diskExtent(), upper, remainingVisits);
      for (final long page : pages) {
        final var key = new PageKey(fileId, page);
        if (page < upper && !alreadySelected.contains(key)) {
          result.add(key);
        }
      }
      remainingVisits -= pages.size();
      if (remainingVisits == 0) {
        // No later key is safe to select when the visit budget runs out.
        final long last = Math.min(upper, pages.getLast());
        result.tailSet(new PageKey(fileId, last), false).clear();
        break;
      }
    }
    return new SelectionPlan(result, remainingVisits);
  }

  private java.util.Iterator<PageKey> exclusivePagesToFlush(long limit) {
    if (logicalFiles == null) {
      return exclusiveWritePages.iterator();
    }
    return precedingCachedPages(exclusiveWritePages, limit,
        2 * Math.min(limit, Long.MAX_VALUE / 2), Set.of()).keys().iterator();
  }

  private void flushExclusiveWriteCache(final CountDownLatch latch, long pagesToFlushLimit)
      throws java.lang.InterruptedException, IOException {
    // method flushes at least chunkSize pages that exist in write cache but do not exist
    // in read cache. It is important to do not flush more than chunkSize pages at once because
    // it can lead to the situation when a lot of RAM will be consumed during page flush.
    // Method iterates over pages that do not exist in read cache in order sorted by file and
    // position
    // of page in file. It is important to do not create holes in the file
    // otherwise restore process after crash will be aborted
    // because of invalid data.
    // Pages are gathered together in chunks of adjacent pages in order to minimize the number of
    // IO operations. Once amount of pages needed to be flushed reaches chunk size it is flushed and
    // process continued till requested amount of pages not flushed.

    // amount of dirty pages that exist only in write cache
    final var ewcSize = exclusiveWriteCacheSize.get();

    // Snapshot for assertions — same pattern as executeFileFlush.
    final var localNonDurableFileIds = nonDurableFileIds;

    // we flush at least chunkSize pages but no more than amount of exclusive pages.
    pagesToFlushLimit = Math.min(Math.max(pagesToFlushLimit, chunkSize), ewcSize);

    var chunks = new ArrayList<ArrayList<WritePageContainer>>(16);
    var chunk = new ArrayList<WritePageContainer>(16);

    // latch is hold by write thread if limit of pages in write cache exceeded
    // it is important to release it once we lower amount of pages in write cache to the limit.
    if (latch != null && ewcSize <= exclusiveWriteCacheMaxSize) {
      latch.countDown();
    }

    LogSequenceNumber maxFullLogLSN = null;

    // cache of files sizes.
    var fileSizeMap = new Int2LongOpenHashMap();
    fileSizeMap.defaultReturnValue(-1);

    var flushedPages = 0;
    var copiedPages = 0;
    // Tracks flushedPages at the start of each cycle to detect infinite loops:
    // if a flushCycle reset occurs but no pages were flushed since the last reset,
    // the same conditions will repeat forever (e.g., pages in exclusiveWritePages
    // with no corresponding writeCachePages entry and file too small to extend).
    var flushedPagesAtCycleStart = 0;

    // total amount of pages in chunks that precedes current/active chunk
    var prevChunksSize = 0;
    long lastFileId = -1;
    long lastPageIndex = -1;

    var iterator = exclusivePagesToFlush(pagesToFlushLimit);
    flushCycle : while (flushedPages < pagesToFlushLimit) {
      // if nothing to flush we should add the last gathered chunk and stop cycle.
      if (!iterator.hasNext()) {
        if (!chunk.isEmpty()) {
          chunks.add(chunk);
          chunk = new ArrayList<>(16);
        }

        break;
      }

      final var pageKeyToFlush = iterator.next();
      var fileSize = fileSizeMap.get(pageKeyToFlush.fileId);
      if (fileSize < 0) {
        fileSize = selectedFileSize(pageKeyToFlush.fileId, chunks, chunk);
        if (fileSize < 0) {
          continue;
        }
        fileSizeMap.put(pageKeyToFlush.fileId, fileSize);
      }

      var pagesToFlush = new ArrayList<PageKey>();
      pagesToFlush.add(pageKeyToFlush);

      var diff = (pageKeyToFlush.pageIndex * pageSize - fileSize) / pageSize;
      // it is important to do not create holes in the file
      // otherwise restore process after crash will be aborted
      if (diff > 0 && logicalFiles == null) {
        var startPageIndex = fileSize / pageSize;
        for (var i = 0; i < diff; i++) {
          pagesToFlush.add(new PageKey(pageKeyToFlush.fileId, startPageIndex + i));
        }
      }
      // pages are sorted by position in index, so file size will be correctly incremented
      var pageEnd = pageKeyToFlush.pageIndex * pageSize + pageSize;
      if (pageEnd > fileSize) {
        fileSizeMap.put(pageKeyToFlush.fileId, pageEnd);
      }

      for (var pageKey : pagesToFlush) {
        final var pointer = writeCachePages.get(pageKey);
        // because accesses between maps not synchronized there could be eventual consistency
        // between exclusiveWritePages and writeCachePages. We treat writeCachePages as source of
        // truth.
        if (pointer == null) {
          final long writtenSize = selectedFileSize(pageKey.fileId, chunks, chunk);
          if (writtenSize < 0) {
            continue;
          }
          if (writtenSize < (pageKey.pageIndex + 1) * pageSize) {
            // if we can not write at least one page outside the size of the file on disk
            // we should stop the process because otherwise hole in the file during restore
            // after crash will be treated as an invalid data and restore process will be
            // aborted
            if (!chunk.isEmpty()) {
              chunks.add(chunk);
              chunk = new ArrayList<>(16);
            }

            flushedPages += partitionAndFlushChunks(chunks, maxFullLogLSN);
            if (logicalFiles != null) {
              // The submitted copies are already released. Try the remaining work next round.
              chunks.clear();
              break flushCycle;
            }
            if (latch != null && exclusiveWriteCacheSize.get() <= exclusiveWriteCacheMaxSize) {
              latch.countDown();
            }

            // If no pages were flushed since the last cycle reset, the same conditions
            // will repeat: pages exist in exclusiveWritePages with null writeCachePages
            // entries and the file is too small to extend. Break to avoid an infinite
            // loop that would monopolize the commitExecutor thread and deadlock callers
            // waiting to submit tasks (e.g., deleteFile).
            if (flushedPages == flushedPagesAtCycleStart) {
              LogManager.instance()
                  .warn(
                      this,
                      storageName
                          + ": flushExclusiveWriteCache: no progress in flush cycle, breaking."
                          + " exclusiveWritePages.size=%d, pageKey=(%d,%d)",
                      (Throwable) null,
                      exclusiveWritePages.size(),
                      pageKey.fileId,
                      pageKey.pageIndex);
              break flushCycle;
            }

            // reset flush cycle
            assert flushedPages > flushedPagesAtCycleStart
                : "Expected flush progress: flushedPages=" + flushedPages
                    + " flushedPagesAtCycleStart=" + flushedPagesAtCycleStart;
            flushedPagesAtCycleStart = flushedPages;
            chunks.clear();
            prevChunksSize = 0;
            iterator = exclusivePagesToFlush(pagesToFlushLimit - flushedPages);
            fileSizeMap.clear();
            continue flushCycle;
          }
        } else {
          long sharedStamp = pointer.tryAcquireSharedLock();
          if (sharedStamp != 0) {
            final LogSequenceNumber fullLSN;
            final PageWriteTracker.PageWriteAttempt writeAttempt;

            final var directPointer =
                bufferPool.acquireDirect(false, Intention.COPY_PAGE_DURING_EXCLUSIVE_PAGE_FLUSH);
            final var copy = directPointer.getNativeByteBuffer();
            assert copy.position() == 0;
            try {
              final var buffer = pointer.getBuffer();

              fullLSN = pointer.getEndLSN();

              assert buffer != null;
              assert buffer.position() == 0;
              assert copy.position() == 0;

              copy.put(0, buffer, 0, buffer.capacity());

              writeAttempt = removeFromDirtyPagesForWrite(pageKey, pointer);

              copiedPages++;
            } finally {
              pointer.releaseSharedLock(sharedStamp);
            }

            // Non-durable pages have null endLSN (setEndLSN is skipped in
            // commitChanges), so they are naturally excluded from maxFullLogLSN
            // by the null check. Only durable pages contribute to WAL pinning.
            if (fullLSN != null
                && (maxFullLogLSN == null || maxFullLogLSN.compareTo(fullLSN) < 0)) {
              assert !localNonDurableFileIds.contains(internalFileId(pointer.getFileId()))
                  : "Non-durable page should not have a non-null endLSN";
              maxFullLogLSN = fullLSN;
            }

            assert copy.position() == 0;

            if (!chunk.isEmpty()) {
              if (lastFileId != pointer.getFileId()
                  || lastPageIndex != pointer.getPageIndex() - 1) {
                chunks.add(chunk);
                prevChunksSize += chunk.size();
                chunk = new ArrayList<>(16);
              }
            }

            if (prevChunksSize + chunk.size() >= chunkSize) {
              if (!chunk.isEmpty()) {
                chunks.add(chunk);
                chunk = new ArrayList<>(16);
              }

              flushedPages += partitionAndFlushChunks(chunks, maxFullLogLSN);

              chunks.clear();
              prevChunksSize = 0;
            }

            chunk.add(
                new WritePageContainer(sharedStamp, copy, directPointer, pointer, writeAttempt));

            lastFileId = pointer.getFileId();
            lastPageIndex = pointer.getPageIndex();
          } else {
            pageCacheCounters.recordFlushSkip();
            if (!chunk.isEmpty()) {
              chunks.add(chunk);
              prevChunksSize += chunk.size();

              chunk = new ArrayList<>(16);
            }

            final var underlyingFileSize = selectedFileSize(pageKey.fileId, chunks, chunk);
            if (underlyingFileSize < 0) {
              continue;
            }
            // chunk size is reached flush limit, or we have a risk to have a hole in the file
            // that will lead to error during restore after crash process
            // we need to check only prevChunksSize because current chunk is empty
            if (prevChunksSize >= this.chunkSize
                || underlyingFileSize < (pageKey.pageIndex + 1) * pageSize) {
              flushedPages += partitionAndFlushChunks(chunks, maxFullLogLSN);

              chunks.clear();
              prevChunksSize = 0;

              if (latch != null && exclusiveWriteCacheSize.get() <= exclusiveWriteCacheMaxSize) {
                latch.countDown();
              }
            }

            if (logicalFiles != null && pageKey.pageIndex * pageSize >= underlyingFileSize) {
              // The sink cannot publish through a locked page without a written image.
              break flushCycle;
            }
            if (underlyingFileSize < (pageKey.pageIndex + 1) * pageSize) {
              // Break if no progress was made — same reasoning as the first
              // flushCycle reset above.
              if (flushedPages == flushedPagesAtCycleStart) {
                LogManager.instance()
                    .warn(
                        this,
                        storageName
                            + ": flushExclusiveWriteCache: no progress in flush cycle, breaking."
                            + " exclusiveWritePages.size=%d, pageKey=(%d,%d)",
                        (Throwable) null,
                        exclusiveWritePages.size(),
                        pageKey.fileId,
                        pageKey.pageIndex);
                break flushCycle;
              }
              // reset flush cycle, we can not afford holes in files
              assert flushedPages > flushedPagesAtCycleStart
                  : "Expected flush progress: flushedPages=" + flushedPages
                      + " flushedPagesAtCycleStart=" + flushedPagesAtCycleStart;
              flushedPagesAtCycleStart = flushedPages;
              iterator = exclusivePagesToFlush(pagesToFlushLimit - flushedPages);
              fileSizeMap.clear();
              continue flushCycle;
            }
          }
        }
      }
    }

    if (!chunk.isEmpty()) {
      chunks.add(chunk);
    }

    flushedPages += partitionAndFlushChunks(chunks, maxFullLogLSN);
    if (copiedPages != flushedPages) {
      throw new IllegalStateException(
          "Copied pages (" + copiedPages + " ) != flushed pages (" + flushedPages + ")");
    }
  }

  private enum FileFlushMode {
    EXPLICIT, LEGACY_CLOSE, CONFIRMED_CLOSE
  }

  Future<?> schedulePeriodicFlush(PeriodicFlushTask task, long interval) {
    return commitExecutor().schedule(task, interval, TimeUnit.MILLISECONDS);
  }

  public Void executeFileFlush(IntOpenHashSet fileIdSet)
      throws java.lang.InterruptedException, IOException {
    return doExecuteFileFlush(fileIdSet, FileFlushMode.EXPLICIT);
  }

  private Void doExecuteFileFlush(IntOpenHashSet fileIdSet, FileFlushMode mode)
      throws java.lang.InterruptedException, IOException {
    if (flushError != null) {
      // A file flush is the synchronization barrier before a full checkpoint cuts WAL.
      // Returning normally would let the checkpoint delete recovery records without syncing
      // data files after an earlier background write failure.
      final var iAdditionalArgs = new Object[] {flushError.getMessage()};
      LogManager.instance()
          .error(
              this,
              "Can not flush file data because of issue during data write, %s",
              null,
              iAdditionalArgs);
      throw new IOException("File flush cannot complete because a write failure is latched",
          flushError);
    }

    if (logicalFiles != null && !fileIdSet.isEmpty()) {
      final var selectedIds = new IntOpenHashSet(fileIdSet);
      var iterator = selectedIds.intIterator();
      while (iterator.hasNext()) {
        final int internalId = iterator.nextInt();
        final var state = logicalFiles.state(internalId);
        if (state == null) {
          final var failure = new PageFileFailure(
              "Missing live page-file registration " + internalId);
          // Reject the barrier without poisoning the writer unless it has page work to do.
          if (writeCachePages.keySet().stream().anyMatch(key -> key.fileId == internalId)) {
            latchLogicalFlushError(failure);
          }
          throw failure;
        }
        if (state.kind() != LogicalPageFileTable.Kind.LIVE) {
          iterator.remove();
        } else if (mode == FileFlushMode.CONFIRMED_CLOSE && state.diskPresent()
            && files.get(externalFileId(internalId)) == null) {
          // Do not send a dirty page into the slot-retry loop without a registered handle.
          throw new IOException("Missing materialized page file " + internalId);
        }
      }
      if (selectedIds.isEmpty()) {
        return null;
      }
      fileIdSet = selectedIds;
    }

    // Only flush WAL if at least one file in the set is durable. Non-durable
    // files never produce WAL records, so flushing is unnecessary overhead.
    final var localNonDurableFileIds = nonDurableFileIds;
    if (mode != FileFlushMode.CONFIRMED_CLOSE && localNonDurableFileIds.isEmpty()) {
      // Common case: no non-durable files exist — all files are durable.
      writeAheadLog.flush();
    } else if (mode != FileFlushMode.CONFIRMED_CLOSE) {
      boolean hasDurableFile = false;
      var idIterator = fileIdSet.intIterator();
      while (idIterator.hasNext()) {
        if (!localNonDurableFileIds.contains(idIterator.nextInt())) {
          hasDurableFile = true;
          break;
        }
      }
      if (hasDurableFile) {
        writeAheadLog.flush();
      }
    }

    final var pagesToFlush = new TreeSet<PageKey>();
    for (final var entry : writeCachePages.entrySet()) {
      final var pageKey = entry.getKey();
      if (fileIdSet.contains(pageKey.fileId)) {
        pagesToFlush.add(pageKey);
      }
    }

    LogSequenceNumber maxLSN = null;

    final var chunks = new ArrayList<ArrayList<WritePageContainer>>(chunkSize);
    for (final var pageKey : pagesToFlush) {
      if (fileIdSet.contains(pageKey.fileId)) {
        final var pagePointer = writeCachePages.get(pageKey);
        final var pageLock = lockManager.acquireExclusiveLock(pageKey);
        try {
          long sharedStamp = pagePointer.tryAcquireSharedLock();
          if (sharedStamp == 0) {
            pageCacheCounters.recordFlushSkip();
            continue;
          }
          try {
            final var buffer = pagePointer.getBuffer();

            final var directPointer = bufferPool.acquireDirect(false, Intention.FILE_FLUSH);
            final var copy = directPointer.getNativeByteBuffer();
            assert copy.position() == 0;

            assert buffer != null;
            assert buffer.position() == 0;
            copy.put(0, buffer, 0, buffer.capacity());

            final var endLSN = pagePointer.getEndLSN();

            // Non-durable pages have null endLSN (setEndLSN is skipped in
            // commitChanges), so they are naturally excluded from maxLSN.
            if (endLSN != null && (maxLSN == null || endLSN.compareTo(maxLSN) > 0)) {
              maxLSN = endLSN;
            }

            final var writeAttempt = removeFromDirtyPagesForWrite(pageKey, pagePointer);

            var chunk = new ArrayList<WritePageContainer>(1);
            chunk.add(
                new WritePageContainer(
                    sharedStamp, copy, directPointer, pagePointer, writeAttempt));
            chunks.add(chunk);
          } finally {
            pagePointer.releaseSharedLock(sharedStamp);
          }
        } finally {
          pageLock.unlock();
        }

        if (chunks.size() >= 4 * chunkSize) {
          partitionAndFlushChunks(chunks, maxLSN);
          chunks.clear();
        }
      }
    }

    partitionAndFlushChunks(chunks, maxLSN);
    if (logicalFiles != null && flushError != null) {
      throw new IOException("Page flush failed", flushError);
    }

    // Terminal close allows an unmaterialized row to have no handle. It rejects a missing
    // handle for a materialized row above and checks for unwritten or retained pages at its
    // final barrier.
    if (mode != FileFlushMode.CONFIRMED_CLOSE
        && (callFsync || (mode == FileFlushMode.EXPLICIT && logicalFiles != null))) {
      var fileIdIterator = fileIdSet.intIterator();
      while (fileIdIterator.hasNext()) {
        final var intFileId = fileIdIterator.nextInt();
        final var state = logicalFiles == null ? null : logicalFiles.live(intFileId);
        if (logicalFiles != null && (state == null || !state.diskPresent())) {
          continue;
        }

        final var finalId = composeFileId(id, intFileId);
        // Non-durable files do not need fsync, but an explicit logical flush
        // still accounts for their materialized handles.
        if (!callFsync || localNonDurableFileIds.contains(intFileId)) {
          if (logicalFiles != null && mode == FileFlushMode.EXPLICIT
              && files.get(finalId) == null) {
            throw logicalPageFileFailure("Missing materialized page file " + intFileId);
          }
          continue;
        }

        final var entry = files.acquire(finalId);
        if (entry == null) {
          if (logicalFiles != null && mode == FileFlushMode.EXPLICIT) {
            throw logicalPageFileFailure("Missing materialized page file " + intFileId);
          }
          continue;
        }
        try {
          pageRetentionState.synchronizeOnFlushExecutor(Set.of(finalId),
              () -> entry.get().synch());
        } finally {
          files.release(entry);
        }
      }
    }

    return null;
  }

  private void finishExplicitFlush() throws IOException, InterruptedException {
    // A stopped cache cannot start an explicit pass behind the close barrier.
    if (!stopFlush) {
      executeDeferredDeletes();
    }
  }

  /**
   * Forces the write-ahead log and runs the deferred delete pass before an in-place restore.
   * Refuses restore if any page file is still hidden.
   * The caller must not run on the writer thread and must hold storage lifecycle exclusion
   * through inventory capture.
   */
  public void prepareForInPlaceRestore() throws IOException {
    if (!usesLogicalPageFiles()) {
      return;
    }
    FileLifecycleStep.requireCaller(commitExecutor());
    try (var step = new FileLifecycleStep(storageName, "In-place restore preflight")) {
      step.await(commitExecutor().submit(() -> {
        writeAheadLog.flush();
        executeDeferredDeletes();
        if (!logicalFiles.hiddenIds().isEmpty()) {
          throw new IOException("Cannot restore while a page-file drop is still hidden");
        }
        return null;
      }));
    }
  }

  private void executeDeferredDeletes() throws IOException, InterruptedException {
    try {
      deleteCoveredHiddenFiles();
    } catch (IOException | RuntimeException | Error failure) {
      latchLogicalFlushError(failure);
      throw failure;
    }
  }

  // Writer only. A foreground caller can hold filesLock while waiting for this work.
  private void deleteCoveredHiddenFiles() throws IOException, InterruptedException {
    deleteCoveredHiddenFiles(false);
  }

  private void deleteCoveredHiddenFiles(boolean terminalClose)
      throws IOException, InterruptedException {
    if (logicalFiles == null) {
      return;
    }
    checkDeferredDeleteInterruption();
    final var hiddenIds = logicalFiles.hiddenIds();
    if (!hiddenIds.isEmpty()) {
      final var flushed = writeAheadLog.getFlushedLsn();
      if (flushed != null) {
        for (int internalId : hiddenIds) {
          final var hidden = logicalFiles.hidden(internalId);
          if (flushed.compareTo(hidden.dropEndLsn()) >= 0) {
            // Sample the force record after the WAL position. If a failure is recorded
            // during this deletion, the drop was already covered by the earlier sample.
            if (retainsRecoveryFiles()) {
              break;
            }
            deleteHiddenFile(internalId, hidden, terminalClose);
          }
        }
      }
    }
    // Reading the forced position may be interrupted even when no file is eligible.
    checkDeferredDeleteInterruption();
  }

  private void deleteHiddenFile(int internalId, LogicalPageFileTable.State hidden,
      boolean terminalClose) throws IOException, InterruptedException {
    checkDeferredDeleteInterruption();
    final long fileId = externalFileId(internalId);
    final var path = storagePath.resolve(PageFileNames.layout28DiskName(hidden.identity()));
    if (files.get(fileId) != null) {
      // Propagate close failures even if the handle also restored the interrupt flag.
      if (terminalClose) {
        // The directory force covers the unlink. Do not reopen or force the dropped file.
        closeShutdownHandle(fileId);
      } else if (callFsync) {
        // Explicit container close also retries a force missed by eviction. Only acknowledge
        // successfully synchronized writes. Retention for unresolved writes stays in place.
        pageRetentionState.synchronizeOnFlushExecutor(Set.of(fileId),
            () -> closeHiddenHandle(fileId));
      } else {
        closeHiddenHandle(fileId);
      }
    }
    // AsyncFile.close can finish despite interruption. Leave the closed handle registered
    // until the next pass. Once removed, finish unlink and publication as one writer step.
    checkDeferredDeleteInterruption();
    files.remove(fileId, () -> {
      pendingCreationHandles.remove(internalId);
      final var refusal = unlinkHiddenFile(path);
      if (refusal == null) {
        // The WAL covers the drop and the bytes are gone. Clear marks before the ID can be reused.
        changedPageTracker.deleteFile(internalId);
      }
      // Publish before retention or logging, which can fail independently of unlink.
      logicalFiles.finalizeHiddenDrop(internalId, hidden);
      if (refusal == null) {
        pageRetentionState.discardAfterRemoval(fileId, 0);
      } else {
        LogManager.instance().warn(this,
            "%s: cannot unlink dropped page file %s (file id %d)", refusal,
            storageName, path, fileId);
      }
    });
  }

  private void closeHiddenHandle(long fileId) {
    if (!files.close(fileId)) {
      throw new StorageException(storageName, "File is still in use: " + fileId);
    }
  }

  private static void checkDeferredDeleteInterruption() throws InterruptedException {
    if (Thread.currentThread().isInterrupted()) {
      throw new InterruptedException("Deferred page-file deletion was interrupted");
    }
  }

  @Nullable private Exception unlinkHiddenFile(Path path) {
    try {
      deleteHiddenPath(path);
    } catch (NoSuchFileException missing) {
      return null;
    } catch (Exception refusal) {
      // Any exception from the unlink call is a refusal. Finalize the drop without retrying.
      return refusal;
    }
    return null;
  }

  void deleteHiddenPath(Path path) throws IOException {
    Files.delete(path);
  }

  private static Cipher getCipherInstance() {
    try {
      return Cipher.getInstance(TRANSFORMATION);
    } catch (NoSuchAlgorithmException | NoSuchPaddingException e) {
      throw BaseException.wrapException(
          new SecurityException((String) null,
              "Implementation of encryption " + TRANSFORMATION + " is absent"),
          e, (String) null);
    }
  }

  @Override
  public String getStorageName() {
    return storageName;
  }

  @Nullable public RawPair<String, String> executeDeleteFile(long externalFileId)
      throws IOException, java.lang.InterruptedException {
    if (logicalFiles != null) {
      return executeLogicalDeleteFile(externalFileId, DeletePolicy.TASK);
    }
    final var internalFileId = extractFileId(externalFileId);
    final var fileId = composeFileId(id, internalFileId);

    doRemoveCachePages(internalFileId, 0);

    final var fileClassic = files.remove(fileId);

    if (fileClassic != null) {
      if (fileClassic.exists()) {
        fileClassic.delete();
      } else if (!Files.notExists(storagePath.resolve(fileClassic.getName()))) {
        throw new IOException("Cannot confirm removal of " + fileClassic.getName());
      }
      pageRetentionState.discardAfterRemoval(fileId, 0);

      final var name = idNameMap.get(internalFileId);

      idNameMap.remove(internalFileId);

      nameIdMap.put(name, -internalFileId);
      idNameMap.put(-internalFileId, name);

      return new RawPair<>(fileClassic.getName(), name);
    }

    return null;
  }

  @Nullable private RawPair<String, String> executeLogicalDeleteFile(long externalFileId,
      DeletePolicy policy) throws IOException, InterruptedException {
    final var internalFileId = extractFileId(externalFileId);
    final var fileId = composeFileId(id, internalFileId);
    if (isCommitDroppedFile(internalFileId)) {
      return null;
    }

    doRemoveCachePages(internalFileId, 0);

    // The caller holds filesLock while waiting for this task. Never reacquire it here.
    final var registered = files.get(fileId);
    PageFileIdentity identity = null;
    try {
      identity = PageFileIdentity.decode(internalFileId);
    } catch (IllegalArgumentException invalidId) {
      if (registered == null) {
        return null;
      }
      // Layout 31 admission requires decodable IDs, so registered handles cannot reach here.
    }

    final var name = PageFileNames.layout28(identity);
    final File removed;
    try {
      removed = files.remove(fileId);
    } catch (RuntimeException | Error failure) {
      // Removal can throw after detaching the handle. Unlink and repair have not run yet.
      if (registered == null || files.get(fileId) != registered) {
        unpublishedFileIds.remove(internalFileId);
      }
      throw failure;
    }
    final var owner = pendingCreationHandles.remove(internalFileId);
    final var file = removed != null ? removed : createFileHandle(name, internalFileId);
    final Exception refusal;
    try {
      refusal = unlinkPageFile(file, policy);
    } catch (IOException | RuntimeException | Error failure) {
      if (policy != DeletePolicy.TASK && removed != null) {
        repairFailedUnlink(fileId, internalFileId, removed, owner, failure);
      }
      throw failure;
    } finally {
      // Keep the marker only while the container owns the original handle after repair.
      if (removed == null || files.get(fileId) != removed) {
        unpublishedFileIds.remove(internalFileId);
      }
    }
    if (refusal == null) {
      pageRetentionState.discardAfterRemoval(fileId, 0);
    }
    logicalFiles.delete(name, internalFileId);
    if (refusal != null) {
      LogManager.instance().warn(this,
          "%s: cannot unlink dropped page file %s (file id %d)", refusal,
          storageName, storagePath.resolve(file.getName()), fileId);
    }
    return registered == null ? null : new RawPair<>(file.getName(), name);
  }

  @Nullable private static Exception unlinkPageFile(File file, DeletePolicy policy)
      throws IOException, InterruptedException {
    try {
      if (policy == DeletePolicy.REPLAY) {
        // Only AsyncFile backs canonical page files.
        return ((AsyncFile) file).deleteForReplay();
      }
      file.delete();
    } catch (NoSuchFileException missing) {
      // Finish logical deletion even when close reports a missing file.
    }
    return null;
  }

  private void repairFailedUnlink(long fileId, int internalFileId, File file,
      @Nullable LogicalPageFileTable.Extents owner, Throwable unlinkFailure) {
    try {
      // Reuse the wrapper and its reservation. Regular open uses READ and WRITE, not CREATE.
      file.open();
    } catch (RuntimeException | Error reopenFailure) {
      if (reopenFailure != unlinkFailure) {
        unlinkFailure.addSuppressed(reopenFailure);
      }
      return;
    }

    try {
      files.add(fileId, file);
    } catch (InterruptedException | RuntimeException | Error registrationFailure) {
      if (registrationFailure != unlinkFailure) {
        unlinkFailure.addSuppressed(registrationFailure);
      }
      // Admission can publish the entry before it fails. The container then owns the channel.
      if (files.get(fileId) != file) {
        try {
          if (file instanceof AsyncFile asyncFile) {
            asyncFile.closeAfterFailedCreate();
          } else {
            file.close();
          }
        } catch (IOException | RuntimeException | Error closeFailure) {
          if (closeFailure != unlinkFailure && closeFailure != registrationFailure) {
            unlinkFailure.addSuppressed(closeFailure);
          }
        }
        return;
      }
    }

    if (owner != null && logicalFiles.isCurrent(internalFileId, owner)) {
      pendingCreationHandles.put(internalFileId, owner);
    }
  }

  public void executePeriodicFlush(PeriodicFlushTask task) {
    // Gate periodic work and rearming for raw-file test snapshots and strict disk shutdown.
    // The pause barrier waits for work queued to run ahead of it on the single writer.
    // The pause cancels a periodic task with a later due time.
    if (stopFlush || backgroundFlushPaused) {
      return;
    }

    var flushInterval = pagesFlushInterval;

    try {
      if (flushError != null) {
        final var iAdditionalArgs = new Object[] {flushError.getMessage()};
        LogManager.instance()
            .error(
                this,
                "Can not flush data because of issue during data write, %s",
                null,
                iAdditionalArgs);
        return;
      }

      try {
        if (logicalFiles != null) {
          try {
            deleteCoveredHiddenFiles();
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return;
          }
        }
        if (writeCachePages.isEmpty()) {
          return;
        }

        var ewcSize = exclusiveWriteCacheSize.get();
        if (ewcSize >= 0) {
          flushExclusiveWriteCache(null, Math.min(ewcSize, 4L * chunkSize));

          // A locked unwritten predecessor can block progress in the logical cache.
          if (exclusiveWriteCacheSize.get() > 0
              && (logicalFiles == null || exclusiveWriteCacheSize.get() < ewcSize)) {
            flushInterval = 1;
          }
        }

        // Check stopFlush / backgroundFlushPaused between flush phases so
        // the flush aborts quickly when the cache is being shut down or a
        // test has paused background flushing.
        if (stopFlush || backgroundFlushPaused) {
          return;
        }

        final var begin = writeAheadLog.begin();
        final var end = writeAheadLog.end();
        final var segments = end.getSegment() - begin.getSegment() + 1;

        if (segments > 1) {
          convertSharedDirtyPagesToLocal();

          var firstSegment = localDirtyPagesBySegment.firstEntry();
          if (firstSegment != null) {
            final long firstSegmentIndex = firstSegment.getKey();
            if (firstSegmentIndex < end.getSegment()) {
              flushWriteCacheFromMinLSN(firstSegmentIndex, firstSegmentIndex + 1, chunkSize);
            }
          }

          firstSegment = localDirtyPagesBySegment.firstEntry();
          if (firstSegment != null && firstSegment.getKey() < end.getSegment()) {
            flushInterval = 1;
          }
        }
      } catch (final Error | Exception t) {
        LogManager.instance().error(this, "Exception during data flush", t);
        if (logicalFiles == null) {
          fireBackgroundDataFlushExceptionEvent(t);
          flushError = t;
        } else {
          latchLogicalFlushError(t);
        }
      }
    } finally {
      if (flushInterval > 0 && !stopFlush && !backgroundFlushPaused) {
        // Skip the re-arm while paused; resumeBackgroundFlush() restarts
        // the periodic task explicitly when the pause is lifted.
        flushFuture = logicalFiles == null
            ? commitExecutor().schedule(task, flushInterval, TimeUnit.MILLISECONDS)
            : schedulePeriodicFlush(task, flushInterval);
      }
    }
  }

  public void executeFlush(CountDownLatch cacheBoundaryLatch, CountDownLatch completionLatch) {
    if (stopFlush) {
      return;
    }

    try {
      if (flushError != null) {
        final var iAdditionalArgs = new Object[] {flushError.getMessage()};
        LogManager.instance()
            .error(
                this,
                "Can not flush data because of issue during data write, %s",
                null,
                iAdditionalArgs);
        return;
      }

      if (writeCachePages.isEmpty()) {
        return;
      }

      final var ewcSize = exclusiveWriteCacheSize.get();

      assert ewcSize >= 0;

      if (cacheBoundaryLatch != null && ewcSize <= exclusiveWriteCacheMaxSize) {
        cacheBoundaryLatch.countDown();
      }

      if (ewcSize > exclusiveWriteCacheMaxSize) {
        flushExclusiveWriteCache(cacheBoundaryLatch, chunkSize);
      }

    } catch (final Error | Exception t) {
      LogManager.instance().error(this, "Exception during data flush", t);
      if (logicalFiles == null) {
        fireBackgroundDataFlushExceptionEvent(t);
        flushError = t;
      } else {
        latchLogicalFlushError(t);
      }
    } finally {
      if (cacheBoundaryLatch != null) {
        cacheBoundaryLatch.countDown();
      }

      if (completionLatch != null) {
        completionLatch.countDown();
      }
    }
  }

  public Void executeFlushTillSegment(long segmentId)
      throws java.lang.InterruptedException, IOException {
    return doExecuteFlushTillSegment(segmentId);
  }

  private Void doExecuteFlushTillSegment(long segmentId)
      throws java.lang.InterruptedException, IOException {
    if (flushError != null) {
      // A latched failure is fail-stop. Returning normally would make WAL vacuum retry the
      // unchanged retained boundary forever while holding the storage state lock.
      final var iAdditionalArgs = new Object[] {flushError.getMessage()};
      LogManager.instance()
          .error(
              this,
              "Can not flush data till provided segment because of issue during data write, %s",
              null,
              iAdditionalArgs);
      throw new IOException("Data flush cannot progress because a write failure is latched",
          flushError);
    }

    convertSharedDirtyPagesToLocal();
    var firstEntry = localDirtyPagesBySegment.firstEntry();

    if (firstEntry == null) {
      return null;
    }

    long minDirtySegment = firstEntry.getKey();
    while (minDirtySegment < segmentId) {
      flushExclusivePagesIfNeeded();

      flushWriteCacheFromMinLSN(writeAheadLog.begin().getSegment(), segmentId, chunkSize);

      firstEntry = localDirtyPagesBySegment.firstEntry();

      if (firstEntry == null) {
        return null;
      }

      minDirtySegment = firstEntry.getKey();
    }

    return null;
  }

  private record WritePageContainer(long pageStamp, ByteBuffer copyOfPage,
      Pointer pageCopyDirectMemoryPointer,
      CachePointer originalPagePointer,
      @Nullable PageWriteTracker.PageWriteAttempt writeAttempt) {

  }
}
