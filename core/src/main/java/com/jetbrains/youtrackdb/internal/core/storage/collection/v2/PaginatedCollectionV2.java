/*
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.jetbrains.youtrackdb.internal.core.storage.collection.v2;

import com.jetbrains.youtrackdb.api.exception.RecordNotFoundException;
import com.jetbrains.youtrackdb.internal.common.io.FileUtils;
import com.jetbrains.youtrackdb.internal.common.log.LogManager;
import com.jetbrains.youtrackdb.internal.common.profiler.metrics.CoreMetrics;
import com.jetbrains.youtrackdb.internal.common.serialization.types.ByteSerializer;
import com.jetbrains.youtrackdb.internal.common.serialization.types.IntegerSerializer;
import com.jetbrains.youtrackdb.internal.common.serialization.types.LongSerializer;
import com.jetbrains.youtrackdb.internal.common.util.RawPairObjectInteger;
import com.jetbrains.youtrackdb.internal.core.YouTrackDBEnginesManager;
import com.jetbrains.youtrackdb.internal.core.config.StorageCollectionConfiguration;
import com.jetbrains.youtrackdb.internal.core.config.StoragePaginatedCollectionConfiguration;
import com.jetbrains.youtrackdb.internal.core.conflict.RecordConflictStrategy;
import com.jetbrains.youtrackdb.internal.core.exception.BaseException;
import com.jetbrains.youtrackdb.internal.core.exception.CollectionSizeLimitException;
import com.jetbrains.youtrackdb.internal.core.exception.PaginatedCollectionException;
import com.jetbrains.youtrackdb.internal.core.exception.StorageException;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.metadata.MetadataInternal;
import com.jetbrains.youtrackdb.internal.core.storage.PhysicalPosition;
import com.jetbrains.youtrackdb.internal.core.storage.RawBuffer;
import com.jetbrains.youtrackdb.internal.core.storage.RawPageBuffer;
import com.jetbrains.youtrackdb.internal.core.storage.Storage;
import com.jetbrains.youtrackdb.internal.core.storage.StorageCollection;
import com.jetbrains.youtrackdb.internal.core.storage.StorageReadResult;
import com.jetbrains.youtrackdb.internal.core.storage.cache.CacheEntry;
import com.jetbrains.youtrackdb.internal.core.storage.cache.OptimisticReadFailedException;
import com.jetbrains.youtrackdb.internal.core.storage.cache.ReadCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.WriteCache;
import com.jetbrains.youtrackdb.internal.core.storage.collection.CollectionPage;
import com.jetbrains.youtrackdb.internal.core.storage.collection.CollectionPositionMap;
import com.jetbrains.youtrackdb.internal.core.storage.collection.CollectionPositionMapBucket;
import com.jetbrains.youtrackdb.internal.core.storage.collection.CollectionPositionMapBucket.PositionEntry;
import com.jetbrains.youtrackdb.internal.core.storage.collection.PaginatedCollection;
import com.jetbrains.youtrackdb.internal.core.storage.collection.SnapshotKey;
import com.jetbrains.youtrackdb.internal.core.storage.collection.VisibilityKey;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.CollectionBrowseEntry;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.CollectionBrowsePage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileIdentity;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileNames;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileRole;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsTable.AtomicOperationsSnapshot;
import it.unimi.dsi.fastutil.ints.Int2ObjectFunction;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/**
 * Version 2 implementation of a paginated record collection for the YouTrackDB storage engine.
 *
 * <p>A "collection" is the physical storage unit that holds records belonging to a database class
 * (vertex type, edge type, or document type). Each collection manages its own data pages, position
 * map, and free-space index. Records are identified by a <em>collection position</em> (a
 * monotonically increasing {@code long}), which, combined with the collection {@link #id}, forms
 * the full Record ID (RID) of the form {@code #collectionId:collectionPosition}.
 *
 * <h2>Architecture Overview</h2>
 *
 * <p>A {@code PaginatedCollectionV2} is composed of four on-disk components, each stored as a
 * separate file managed through the disk-cache layer ({@link
 * com.jetbrains.youtrackdb.internal.core.storage.cache.ReadCache ReadCache} /
 * {@link com.jetbrains.youtrackdb.internal.core.storage.cache.WriteCache WriteCache}):
 *
 * <pre>{@code
 *  PaginatedCollectionV2
 *  |
 *  |-- Data file  (.pcl)           -- CollectionPage pages holding serialized record chunks
 *  |     page 0: PaginatedCollectionStateV2 (collection metadata / file-size counter)
 *  |     page 1..N: CollectionPage instances with record entries
 *  |
 *  |-- Position map  (.cpm)        -- CollectionPositionMapV2
 *  |     page 0: MapEntryPoint (stores the count of bucket pages)
 *  |     page 1..M: CollectionPositionMapBucket pages
 *  |       Each bucket holds up to MAX_ENTRIES position entries:
 *  |         [status: 1B][pageIndex: 8B][recordPosition: 4B][recordVersion: 8B]
 *  |
 *  |-- Free-space map  (.fsm)      -- FreeSpaceMap (three-level segment tree)
 *  |     page 0: root summary (max free space per middle page)
 *  |     middle pages: max free space per leaf page
 *  |     leaf pages: max free space per data page, in depth-first file order
 *  |
 *  |-- Dirty page bit set  (.dpb)  -- CollectionDirtyPageBitSet
 *        page 0..K: DirtyPageBitSetPage, one bit per data page
 *        a set bit marks a data page that holds the start chunk of a stale record
 * }</pre>
 *
 * <h2>Record Storage Layout</h2>
 *
 * <p>A record is serialized into an "entry" consisting of a metadata header followed by the raw
 * content bytes. The entry is then split into one or more <em>chunks</em> that are stored across
 * {@link CollectionPage} pages. Chunks form a singly-linked list via embedded page pointers,
 * enabling records larger than a single page to be stored.
 *
 * <pre>{@code
 *  Entry layout (logical):
 *  +------------+-------------+---------------------+-----------------------+
 *  | recordType | contentSize | collectionPosition  |    actual content     |
 *  |   (1 B)    |   (4 B)    |       (8 B)          |      (N bytes)        |
 *  +------------+-------------+---------------------+-----------------------+
 *  |<---------- METADATA_SIZE = 13 B -------------->|
 *
 *  Chunk layout on a CollectionPage (per page slot):
 *  +------------------+------------------+-----------------+
 *  |   entry data     | firstRecordFlag  | nextPagePointer |
 *  |   (variable)     |     (1 B)        |     (8 B)       |
 *  +------------------+------------------+-----------------+
 *
 *  Multi-chunk record (written tail-first, read head-first):
 *
 *  CollectionPage A (entry point)       CollectionPage B (tail)
 *  +---------------------------------+  +---------------------------+
 *  | metadata + content[0..P] | 1 |ptr--->| content[P+1..N] | 0 | -1 |
 *  +---------------------------------+  +---------------------------+
 *         ^                                    (nextPagePointer = -1
 *         |                                     means end of chain)
 *    Position map entry
 *    points here
 * }</pre>
 *
 * <p>The serialization writes chunks in <strong>reverse order</strong> (tail chunk first, head
 * chunk last). This means the entry-point chunk -- the one the position map points to -- is
 * always the last chunk written, which simplifies crash recovery: if the write is interrupted
 * before the entry point is written, the position map still points to the old (valid) data.
 *
 * <h2>MVCC and Snapshot Isolation</h2>
 *
 * <p>Records use multi-version concurrency control (MVCC) for snapshot isolation:
 * <ul>
 *   <li>Each record version is stamped with the writing transaction's {@code commitTs}.</li>
 *   <li>Before overwriting or deleting a record, the previous version's position entry is saved
 *       to a <em>snapshot index</em> (keyed by {@link SnapshotKey}) so concurrent readers can
 *       still access the old version.</li>
 *   <li>A <em>visibility index</em> (keyed by {@link VisibilityKey}) tracks when snapshot entries
 *       can be garbage-collected once all older transactions complete.</li>
 *   <li>Reads check version visibility via {@link
 *       com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsTable.AtomicOperationsSnapshot
 *       AtomicOperationsSnapshot} and fall back to historical entries when the current version
 *       is not yet visible.</li>
 * </ul>
 *
 * <h2>Concurrency</h2>
 *
 * <p>Read operations acquire a shared lock; write operations acquire an exclusive lock. All
 * structural mutations run inside an {@link AtomicOperation} for crash-safe atomicity via
 * write-ahead logging (WAL).
 *
 * @see CollectionPositionMapV2
 * @see FreeSpaceMap
 * @see CollectionPage
 * @see PaginatedCollectionStateV2
 */
public final class PaginatedCollectionV2 extends PaginatedCollection {

  /**
   * Maximum entry data that can fit in a single chunk on a {@link CollectionPage}. Derived from
   * {@link CollectionPage#MAX_RECORD_SIZE} minus the per-chunk overhead of the first-record flag
   * (1 byte) and the next-page pointer (8 bytes).
   */
  private static final int MAX_ENTRY_SIZE =
      CollectionPage.MAX_RECORD_SIZE - ByteSerializer.BYTE_SIZE - LongSerializer.LONG_SIZE;

  /**
   * Minimum chunk size: just the first-record flag (1 byte) + next-page pointer (8 bytes),
   * with no entry data. Used as a lower bound when requesting a page from the free-space map.
   */
  private static final int MIN_ENTRY_SIZE = ByteSerializer.BYTE_SIZE + LongSerializer.LONG_SIZE;

  /** Page index of the collection state page within the data file (.pcl). Always page 0. */
  private static final int STATE_ENTRY_INDEX = 0;

  /** On-disk binary format version for this collection implementation. */
  private static final int BINARY_VERSION = 3;

  /**
   * Size of the per-record metadata header that precedes the actual record content.
   * Delegates to {@link CollectionPage#RECORD_METADATA_HEADER_SIZE}.
   */
  private static final int METADATA_SIZE = CollectionPage.RECORD_METADATA_HEADER_SIZE;

  /**
   * Bit offset used to pack a page index and a record position into a single {@code long}
   * page pointer. The page index occupies bits [16..63] and the record position occupies
   * bits [0..15].
   *
   * @see #createPagePointer(long, int)
   * @see #getPageIndex(long)
   * @see #getRecordPosition(long)
   */
  private static final int PAGE_INDEX_OFFSET = 16;

  /** Bitmask to extract the 16-bit record position from a packed page pointer. */
  private static final int RECORD_POSITION_MASK = 0xFFFF;

  /** Whether this collection stores internal system data (e.g., schema metadata). */
  private final boolean systemCollection;

  /**
   * Maps logical collection positions to physical locations (page index + offset) in the data
   * file. Also tracks record status (ALLOCATED, FILLED, REMOVED) and version.
   */
  private final CollectionPositionMapV2 collectionPositionMap;

  /**
   * Three-level free-space map with root, middle, and leaf pages. It tracks the maximum free
   * space on each data page for O(log N) lookup of room for a new record chunk.
   */
  private final FreeSpaceMap freeSpaceMap;

  /**
   * Durable bit set that tracks which data pages contain at least one stale record's start
   * chunk. Set when {@link #keepPreviousRecordVersion} preserves a record version; cleared by
   * the records GC after processing the page. Used to avoid full collection scans during GC.
   */
  private final CollectionDirtyPageBitSet dirtyPageBitSet;

  /**
   * Approximate count of dead records in this collection whose snapshot index entries have
   * been evicted but whose physical record data has not yet been reclaimed by the records GC.
   *
   * <p>Incremented during {@link AbstractStorage#evictStaleSnapshotEntries} when a snapshot
   * entry for this collection is evicted. Decremented (clamped to zero) after the records GC
   * reclaims dead records. Starts at 0 on restart — pre-restart dead records are not counted,
   * but the GC can still reclaim them; the counter may briefly go negative without the clamp.
   *
   * <p>Used by the GC trigger condition to decide whether a GC pass is worthwhile.
   */
  private final AtomicLong deadRecordCount = new AtomicLong();

  /** Human-readable storage name, used in exception messages and logging. */
  private final String storageName;

  /** Per-collection rate meters for create/read/update/delete/conflict operations. */
  private StorageCollection.Meters meters = Meters.NOOP;

  /**
   * Numeric identifier for this collection, assigned during {@link #configure}. Forms the
   * "collection ID" part of a Record ID ({@code #id:collectionPosition}).
   */
  private volatile int id;

  /**
   * Stable identity on layouts 30 and 31. Null on layout 29 and for the configuration-owned
   * collection.
   */
  private Integer componentId;
  private final @Nullable PageFileIdentity dataIdentity;
  private volatile long approximateRecordsCount;

  /** Internal file ID assigned by the disk cache when the data file (.pcl) is opened/created. */
  private volatile long fileId;

  private static final int MAP_ROOT = 1;
  private static final int DATA_ROOT = 2;
  private static final int FREE_SPACE_ROOT = 4;
  private static final int DIRTY_BITS_ROOT = 8;
  private static final int ALL_ROOTS = MAP_ROOT | DATA_ROOT | FREE_SPACE_ROOT | DIRTY_BITS_ROOT;

  // Presence only. The contents of the roots still require the usual page validation.
  // The collection sets this fact only from committed state.
  private volatile boolean rootsPresent;

  // Operations with private root knowledge. Guarded by the collection writer lock.
  // Only the thread that owns the writer lock reads or changes the list. A reader
  // that publishes under the shared lock may reset it to null. Null when empty.
  private ArrayList<RootView> rootViews;

  /**
   * Private root knowledge of one operation. The reference is weak so that the
   * collection does not retain an operation after its commit or rollback.
   */
  private static final class RootView extends WeakReference<AtomicOperation> {

    /** The thread that owned the collection writer lock at registration. */
    private final long threadId = Thread.currentThread().threadId();

    /** True if the operation can hold an uncommitted root or file binding. */
    private boolean writer;

    /** Roots that the operation sees in the current file binding. */
    private int known;

    private RootView(final AtomicOperation operation) {
      super(operation);
    }
  }

  /** Strategy for resolving concurrent-modification conflicts on records in this collection. */
  private volatile RecordConflictStrategy recordConflictStrategy;
  private final long startOffset;

  public PaginatedCollectionV2(
      @Nonnull final String name, @Nonnull final AbstractStorage storage) {
    this(
        name,
        DEF_EXTENSION,
        CollectionPositionMap.DEF_EXTENSION,
        FreeSpaceMap.DEF_EXTENSION,
        CollectionDirtyPageBitSet.DEF_EXTENSION,
        storage);
  }

  public PaginatedCollectionV2(
      final String name,
      final String dataExtension,
      final String cpmExtension,
      final String fsmExtension,
      final String dpbExtension,
      final AbstractStorage storage) {
    this(name, dataExtension, cpmExtension, fsmExtension, dpbExtension, storage, null);
  }

  /** Prepares an explicitly owned family without changing legacy construction. */
  public PaginatedCollectionV2(
      String name, String dataExtension, String cpmExtension, String fsmExtension,
      String dpbExtension, AbstractStorage storage, PageFileIdentity dataIdentity) {
    this(name, dataExtension, cpmExtension, fsmExtension, dpbExtension, storage, dataIdentity, 0);
  }

  /** Prepares the collection with its fixed start offset before the files are bound. */
  public PaginatedCollectionV2(
      String name, String dataExtension, String cpmExtension, String fsmExtension,
      String dpbExtension, AbstractStorage storage, PageFileIdentity dataIdentity,
      long startOffset) {
    super(storage, name, dataExtension,
        dataIdentity == null ? name + dataExtension : PageFileNames.layout28(dataIdentity), true);
    validateIdentity(storage, dataExtension, dataIdentity,
        PageFileRole.RECORD_DATA, PageFileRole.CONFIG_DATA);

    this.dataIdentity = dataIdentity;
    componentId = dataIdentity != null && dataIdentity.role() == PageFileRole.RECORD_DATA
        ? dataIdentity.componentId() : null;
    systemCollection = MetadataInternal.SYSTEM_COLLECTION.contains(name);
    collectionPositionMap = new CollectionPositionMapV2(storage, getName(), getLockName(),
        cpmExtension, dataIdentity == null ? null : new PageFileIdentity(
            PageFileRole.fromCode(dataIdentity.kind(), 1), dataIdentity.componentId()),
        this, startOffset);
    this.startOffset = startOffset;
    freeSpaceMap = new FreeSpaceMap(storage, name, fsmExtension, getLockName(),
        dataIdentity == null ? null : new PageFileIdentity(
            PageFileRole.fromCode(dataIdentity.kind(), 2), dataIdentity.componentId()),
        this);
    dirtyPageBitSet = new CollectionDirtyPageBitSet(
        storage, name, dpbExtension, getLockName(),
        dataIdentity == null ? null : new PageFileIdentity(
            PageFileRole.fromCode(dataIdentity.kind(), 3), dataIdentity.componentId()),
        this);
    storageName = storage.getName();
  }

  @Override
  public void configure(final int id, final String collectionName) throws IOException {
    configure(id, collectionName, null);
  }

  @Override
  public void configure(final int id, final String collectionName, final Integer componentId)
      throws IOException {
    acquireExclusiveLock();
    try {
      validateConfiguredIdentity(componentId);
      init(id, collectionName, null);
      this.componentId = componentId;
    } finally {
      releaseExclusiveLock();
    }
  }

  private void validateConfiguredIdentity(Integer componentId) {
    if (dataIdentity != null) {
      Integer expected = dataIdentity.role() == PageFileRole.RECORD_DATA
          ? dataIdentity.componentId() : null;
      if (!java.util.Objects.equals(expected, componentId)) {
        throw new StorageException(
            storage.getName(), "Cannot replace collection page-file owner");
      }
    } else if (StorageFormat.usesIdentityOwnedPageFiles(storage.getStorageFormat())
        && this.componentId != null && !this.componentId.equals(componentId)) {
      // Legacy construction receives its owner at registration. Never retarget that live object.
      throw new StorageException(
          storage.getName(), "Cannot replace collection page-file owner");
    }
  }

  @Override
  public boolean exists(@Nonnull AtomicOperation atomicOperation) {
    return isFileExists(atomicOperation, getFullName(), dataIdentity);
  }

  @Override
  public StoragePaginatedCollectionConfiguration generateCollectionConfig() {
    return new StoragePaginatedCollectionConfiguration(
        id,
        getName(),
        null,
        true,
        StoragePaginatedCollectionConfiguration.DEFAULT_GROW_FACTOR,
        StoragePaginatedCollectionConfiguration.DEFAULT_GROW_FACTOR,
        null,
        null,
        null,
        Optional.ofNullable(recordConflictStrategy)
            .map(RecordConflictStrategy::getName)
            .orElse(null),
        BINARY_VERSION,
        componentId,
        startOffset);
  }

  @Override
  public void configure(final Storage storage, final StorageCollectionConfiguration config)
      throws IOException {
    acquireExclusiveLock();
    try {
      final var paginated = (StoragePaginatedCollectionConfiguration) config;
      if (paginated.getStartOffset() != startOffset) {
        throw new StorageException(storageName,
            "Cannot replace start offset for collection '" + config.name() + "'");
      }
      validateConfiguredIdentity(paginated.getComponentId());
      init(config.id(), config.name(), paginated.conflictStrategy);
      componentId = paginated.getComponentId();
    } finally {
      releaseExclusiveLock();
    }
  }

  @Override
  public void create(@Nonnull AtomicOperation atomicOperation) {
    executeInsideComponentOperation(
        atomicOperation,
        operation -> {
          acquireExclusiveLock();
          try {
            resetRootKnowledge(atomicOperation);
            approximateRecordsCount = 0;
            fileId = addFile(atomicOperation, getFullName(), dataIdentity);
            collectionPositionMap.create(atomicOperation);
            freeSpaceMap.create(atomicOperation);
            dirtyPageBitSet.create(atomicOperation);
          } finally {
            releaseExclusiveLock();
          }
        });
  }

  @Override
  public void open(@Nonnull AtomicOperation atomicOperation) {
    executeInsideComponentOperation(
        atomicOperation,
        operation -> {
          acquireExclusiveLock();
          try {
            resetRootKnowledge(null);
            fileId = openFile(atomicOperation, getFullName(), dataIdentity);
            collectionPositionMap.open(atomicOperation);

            // Load the persistent approximate records count AND the logical data-page
            // count from the state page in a single read. The state page's fileSize
            // counter records the number of data pages in use (NOT including the state
            // page itself); using it to bound the FSM-rebuild scan below avoids reading
            // partial-flush orphans past the truncate target and keeps page 0 (the state
            // page) out of the FSM, which would otherwise be wrapped as a CollectionPage
            // and contribute a garbage maxRecordSize to the free-space map.
            final boolean dataHasRoot = rootExtent(atomicOperation, fileId) > 0;
            final int dataPageCount;
            if (dataHasRoot) {
              try (final var stateCacheEntry =
                  loadPageForRead(atomicOperation, fileId, STATE_ENTRY_INDEX)) {
                final var state = new PaginatedCollectionStateV2(stateCacheEntry);
                approximateRecordsCount = state.getApproximateRecordsCount();
                dataPageCount = state.getFileSize();
              }
            } else {
              dataPageCount = 0;
              approximateRecordsCount = 0;
            }

            if (dataPageCount < 0 || dataPageCount > FreeSpaceMap.MAX_DATA_PAGE_INDEX) {
              throw new PaginatedCollectionException(storageName,
                  "Invalid data page count " + dataPageCount + ". Maximum data page index is "
                      + FreeSpaceMap.MAX_DATA_PAGE_INDEX + ".",
                  this);
            }

            if (freeSpaceMap.exists(atomicOperation)) {
              freeSpaceMap.open(atomicOperation);
            } else {
              final var additionalArgs2 = new Object[] {getName(), storageName};
              LogManager.instance()
                  .info(
                      this,
                      "Free space map is absent inside of %s collection of storage %s . Information"
                          + " about free space present inside of each page will be recovered.",
                      additionalArgs2);
              final var additionalArgs1 = new Object[] {getName(), storageName};
              LogManager.instance()
                  .info(
                      this,
                      "Scanning of free space for collection %s in storage %s started ...",
                      additionalArgs1);

              // Reconstruction creates the file. Record the writer before the binding changes.
              markRootAllocation(atomicOperation);
              freeSpaceMap.reconstruct(atomicOperation);
              if (dataHasRoot) {
                freeSpaceMap.initRoot(atomicOperation);
              }
              // FSM-rebuild recovery scan bounded by the state page's logical fileSize.
              // Data pages live at indices 1..dataPageCount (page 0 is the state page).
              // Bounding by logical fileSize avoids reading partial-flush orphans past
              // the truncate target and keeps the rebuilt FSM consistent with the
              // recovery-time orphan-truncation orchestrator
              // (AbstractStorage.truncateOrphansAfterRecovery), which runs after open()
              // and trims the file back to (fileSize + 1) * pageSize.
              for (long pageIndex = 1; pageIndex <= dataPageCount; pageIndex++) {

                try (final var cacheEntry =
                    loadPageForRead(atomicOperation, fileId, pageIndex)) {
                  final var collectionPage = new CollectionPage(cacheEntry);
                  freeSpaceMap.updatePageFreeSpace(
                      atomicOperation, (int) pageIndex, collectionPage.getMaxRecordSize());
                }

                if (pageIndex > 0 && pageIndex % 1_000 == 0) {
                  final var additionalArgs =
                      new Object[] {
                          pageIndex, dataPageCount, 100L * pageIndex / dataPageCount, getName()
                      };
                  LogManager.instance()
                      .info(
                          this,
                          "%d pages out of %d (%d %) were processed in collection %s ...",
                          additionalArgs);
                }
              }

              final var additionalArgs = new Object[] {getName()};
              LogManager.instance()
                  .info(this, "Page scan for collection %s " + "is completed.", additionalArgs);
            }

            if (dirtyPageBitSet.exists(atomicOperation)) {
              dirtyPageBitSet.open(atomicOperation);
            } else {
              // Reconstruction creates the file. Record the writer before the binding changes.
              markRootAllocation(atomicOperation);
              dirtyPageBitSet.reconstruct(atomicOperation);
              if (dataHasRoot) {
                dirtyPageBitSet.initRoot(atomicOperation);
              }
            }

            if (dataPageCount > 0
                && rootExtent(atomicOperation, collectionPositionMap.getFileId()) == 0) {
              throw new PaginatedCollectionException(storageName,
                  "The collection has data pages but the position map has no pages.", this);
            }
          } finally {
            releaseExclusiveLock();
          }
        });
  }

  @Override
  public void close() {
    close(true);
  }

  @Override
  public void close(final boolean flush) {
    acquireExclusiveLock();
    try {
      resetRootKnowledge(null);
      if (flush) {
        synch();
      }
      readCache.closeFile(fileId, flush, writeCache);
      collectionPositionMap.close(flush);
      dirtyPageBitSet.close(flush);
    } finally {
      releaseExclusiveLock();
    }
  }

  @Override
  public void delete(@Nonnull AtomicOperation atomicOperation) {
    executeInsideComponentOperation(
        atomicOperation,
        operation -> {
          acquireExclusiveLock();
          try {
            resetRootKnowledge(atomicOperation);
            deleteFile(atomicOperation, fileId, dataIdentity);
            collectionPositionMap.delete(atomicOperation);
            freeSpaceMap.delete(atomicOperation);
            dirtyPageBitSet.delete(atomicOperation);
          } finally {
            releaseExclusiveLock();
          }
        });
  }

  @Override
  protected boolean allowsPagelessOrphanCheck() {
    return true;
  }

  @Override
  protected int readLogicalPageCountFromEntryPoint(@Nonnull final AtomicOperation atomicOperation)
      throws IOException {
    try (final var stateCacheEntry =
        loadPageForRead(atomicOperation, fileId, STATE_ENTRY_INDEX)) {
      final var state = new PaginatedCollectionStateV2(stateCacheEntry);
      return state.getFileSize();
    }
  }

  @Override
  protected String getComponentTypeName() {
    return "PaginatedCollectionV2";
  }

  @Override
  protected String getLogicalCountFieldName() {
    // The state page stores the count of data pages, excluding the state page itself.
    // ensureRoots initializes the count to zero.
    return "state page fileSize";
  }

  /**
   * Delegates recovery-time orphan truncation of the embedded {@code .cpm} position map.
   * The position map has its own EP and can carry an independent partial-flush orphan
   * tail; the parent collection owns the lifecycle of the embedded map, so the truncate
   * dispatch lives here rather than in the orchestrator (which keeps the embedded map a
   * private implementation detail of the collection).
   */
  @Override
  protected void verifyAndTruncateOrphansSiblings(
      @Nonnull final AtomicOperation atomicOperation,
      @Nonnull final ReadCache readCache,
      @Nonnull final WriteCache writeCache)
      throws IOException {
    collectionPositionMap.verifyAndTruncateOrphans(atomicOperation, readCache, writeCache);
  }

  @Override
  public boolean isSystemCollection() {
    return systemCollection;
  }

  @Nullable @Override
  public String encryption() {
    return null;
  }

  @Override
  public PhysicalPosition allocatePosition(
      final byte recordType, @Nonnull AtomicOperation atomicOperation) {
    return calculateInsideComponentOperation(
        atomicOperation,
        operation -> {
          acquireExclusiveLock();
          try {
            ensureRoots(atomicOperation);
            return createPhysicalPosition(
                recordType, collectionPositionMap.allocate(atomicOperation), -1);
          } finally {
            releaseExclusiveLock();
          }
        });
  }

  /// Creates a new record in the collection. The record is serialized into one or more page chunks
  /// with the collection position embedded in the metadata header, then the position map is updated
  /// to point to the entry-point chunk.
  ///
  /// The collection position is determined before serialization so it can be embedded in the
  /// record's metadata header. If {@code allocatedPosition} is provided (pre-allocated via
  /// {@link #allocatePosition}), its position is reused; otherwise a new position is allocated via
  /// {@link CollectionPositionMapV2#allocate}. In both cases, after serialization the position map
  /// is updated with the final page location via {@link CollectionPositionMapV2#update}.
  @Override
  public PhysicalPosition createRecord(
      @Nonnull final byte[] content,
      final byte recordType,
      @Nullable final PhysicalPosition allocatedPosition,
      @Nonnull final AtomicOperation atomicOperation) {
    return calculateInsideComponentOperation(
        atomicOperation,
        operation -> {
          acquireExclusiveLock();
          try {
            if (allocatedPosition != null
                && collectionPositionMap.isBelowStartOffset(allocatedPosition.collectionPosition)) {
              throw new RecordNotFoundException(storageName,
                  new RecordId(id, allocatedPosition.collectionPosition));
            }
            ensureRoots(atomicOperation);
            return doCreateRecord(content, recordType, allocatedPosition,
                atomicOperation);
          } finally {
            releaseExclusiveLock();
          }
        });
  }

  /// Creates a new record in the collection with the given content.
  ///
  /// This method handles the actual record creation logic, including serialization, page
  /// allocation, and updating the collection position map.
  ///
  /// @param content           the binary content of the record
  /// @param recordType        the type identifier for the record
  /// @param allocatedPosition if not null, the pre-allocated position to use; otherwise a new
  ///                          position will be allocated
  /// @param atomicOperation   the atomic operation context
  /// @return the physical position of the created record
  /// @throws IOException if an I/O error occurs during record creation
  private @Nonnull PhysicalPosition doCreateRecord(@Nonnull byte[] content,
      byte recordType, @Nullable PhysicalPosition allocatedPosition,
      @Nonnull AtomicOperation atomicOperation)
      throws IOException {
    var newRecordVersion = atomicOperation.getCommitTs();

    final long collectionPosition;
    if (allocatedPosition != null) {
      collectionPosition = allocatedPosition.collectionPosition;
    } else {
      collectionPosition = collectionPositionMap.allocate(atomicOperation);
    }

    final var result =
        serializeRecord(
            content,
            calculateCollectionEntrySize(content.length),
            recordType,
            newRecordVersion,
            collectionPosition,
            -1,
            atomicOperation,
            entrySize -> findNewPageToWrite(atomicOperation, entrySize),
            page -> {
              final var cacheEntry = page.getCacheEntry();
              try {
                cacheEntry.close();
              } catch (final IOException e) {
                throw BaseException.wrapException(
                    new PaginatedCollectionException(storageName,
                        "Can not store the record",
                        this),
                    e, storageName);
              }
            });

    final var nextPageIndex = result[0];
    final var nextPageOffset = result[1];
    assert result[2] == 0;

    collectionPositionMap.update(
        collectionPosition,
        new PositionEntry(nextPageIndex, nextPageOffset, newRecordVersion),
        atomicOperation);

    incrementApproximateRecordsCount(atomicOperation);

    return createPhysicalPosition(recordType, collectionPosition, newRecordVersion);
  }

  /**
   * Finds or allocates a data page with at least {@code entrySize} bytes of free space.
   *
   * <p>First consults the {@link FreeSpaceMap} for an existing page with enough room. If no
   * suitable page is found, a brand-new page is allocated from the data file and initialized.
   *
   * @param atomicOperation the current atomic operation context
   * @param entrySize       minimum free space required on the page (bytes)
   * @return a {@link CollectionPage} with enough room for the entry, never {@code null}
   */
  private CollectionPage findNewPageToWrite(
      final AtomicOperation atomicOperation, final int entrySize) {
    final CollectionPage page;
    try {
      // Ask the FSM for an existing page that can accommodate the chunk.
      final var nextPageToWrite = findNextFreePageIndexToWrite(entrySize, atomicOperation);

      final CacheEntry cacheEntry;
      boolean isNew;
      if (nextPageToWrite >= 0) {
        // Found an existing page with enough free space.
        cacheEntry = loadPageForWrite(atomicOperation, fileId, nextPageToWrite, true);
        isNew = false;
      } else {
        // No existing page fits -- grow the data file by one page.
        cacheEntry = allocateNewPage(atomicOperation);
        isNew = true;
      }

      page = new CollectionPage(cacheEntry);
      if (isNew) {
        page.init();
      }
    } catch (final IOException e) {
      throw BaseException.wrapException(
          new PaginatedCollectionException(storageName, "Can not store the record", this), e,
          storageName);
    }

    return page;
  }

  /// Serializes a record entry into one or more page chunks, writing them backward from the tail of
  /// the entry toward the head. Each chunk is stored on a page obtained from {@code pageSupplier}.
  /// The chunks form a singly-linked list via next-page pointers: the first chunk written (tail)
  /// has {@code nextPagePointer = -1}, and each subsequent chunk points to the previously written
  /// one. The last chunk written becomes the entry point (head of the chain, first to be read).
  ///
  /// <p>The entry layout is:
  /// {@code [recordType: 1B][contentSize: 4B][collectionPosition: 8B][actualContent: NB]}. Each
  /// chunk additionally carries a first-record flag (1B) and a next-page pointer (8B).
  ///
  /// @param content            the raw record bytes
  /// @param len                total entry size (metadata + content), or remaining bytes when
  ///                           continuing a partially written entry
  /// @param collectionPosition logical position embedded in the metadata header
  /// @param nextRecordPointer  initial next-page pointer ({@code -1} for a new entry, or a page
  ///                           pointer when continuing from a previous serialization)
  /// @param pageSupplier       provides a non-null {@link CollectionPage} with at least the
  ///                           requested free space; the current implementation uses
  ///                           {@code findNewPageToWrite} which always succeeds by allocating
  ///                           a new page if needed
  /// @param pagePostProcessor  called after each chunk is written (typically closes the page)
  /// @return {@code int[3]}: {@code [pageIndex, pageOffset, remainingBytes]} where
  /// {@code remainingBytes} is always 0
  private int[] serializeRecord(
      final byte[] content,
      final int len,
      final byte recordType,
      final long recordVersion,
      final long collectionPosition,
      final long nextRecordPointer,
      final AtomicOperation atomicOperation,
      final Int2ObjectFunction<CollectionPage> pageSupplier,
      final Consumer<CollectionPage> pagePostProcessor)
      throws IOException {

    var bytesToWrite = len;
    var chunkSize = calculateChunkSize(bytesToWrite);

    var nextRecordPointers = nextRecordPointer;
    var nextPageIndex = -1;
    var nextPageOffset = -1;

    while (bytesToWrite > 0) {
      // All current callers use findNewPageToWrite which always returns a page (either an
      // existing free page or a newly allocated one).
      final var page = pageSupplier.apply(Math.max(bytesToWrite, MIN_ENTRY_SIZE + 1));

      int maxRecordSize;
      try {
        // findNewPageToWrite guarantees that the page has adequate free space
        // (either via FSM lookup or by allocating a new page with full capacity).
        var availableInPage = page.getMaxRecordSize();
        final var pageChunkSize = Math.min(availableInPage, chunkSize);

        final var pair =
            serializeEntryChunk(
                content, pageChunkSize, bytesToWrite, nextRecordPointers, recordType,
                collectionPosition);
        final var chunk = pair.first;

        final var cacheEntry = page.getCacheEntry();
        nextPageOffset =
            page.appendRecord(
                recordVersion,
                chunk,
                -1,
                atomicOperation.getBookedRecordPositions(id, cacheEntry.getPageIndex()));
        assert nextPageOffset >= 0;

        bytesToWrite -= pair.second;
        assert bytesToWrite >= 0;

        nextPageIndex = cacheEntry.getPageIndex();

        if (bytesToWrite > 0) {
          chunkSize = calculateChunkSize(bytesToWrite);

          nextRecordPointers = createPagePointer(nextPageIndex, nextPageOffset);
        }
        maxRecordSize = page.getMaxRecordSize();
      } finally {
        pagePostProcessor.accept(page);
      }

      freeSpaceMap.updatePageFreeSpace(atomicOperation, nextPageIndex, maxRecordSize);
    }

    return new int[] {nextPageIndex, nextPageOffset, 0};
  }

  /// Builds a single chunk of a serialized record entry. The chunk layout is:
  /// {@code [data] [firstRecordFlag: 1B] [nextPagePointer: 8B]}, where {@code data} contains a
  /// portion of the entry bytes (content and/or metadata) written from the end backward.
  ///
  /// <p>The entry data is written in reverse order across chunks: the last bytes of actual
  /// content are written first (in the tail chunk), and the metadata header is written last (in the
  /// entry-point chunk). This reverse order, combined with the forward read-order concatenation of
  /// chunk data, reassembles the original entry layout:
  /// {@code [recordType][contentSize][collectionPosition][actualContent]}.
  ///
  /// <p><b>Metadata split prevention:</b> if the remaining metadata does not fully fit in the
  /// available space after content, the chunk is shrunk to hold only the content portion. This
  /// guarantees that metadata is never split across two chunks, which would corrupt the reassembled
  /// byte order during reading (since chunks are written backward but read forward).
  ///
  /// <p>The first-record flag is set to 1 only on the entry-point chunk (the chunk that
  /// completes the entire entry, i.e., {@code written == bytesToWrite}).
  ///
  /// @param recordContent      the raw record bytes (actual content only, no metadata)
  /// @param chunkSize          maximum size of the chunk byte array to produce
  /// @param bytesToWrite       total remaining entry bytes (metadata + content) to be written
  /// @param nextPagePointer    pointer to the next chunk in the chain ({@code -1} for the tail)
  /// @param recordType         record type byte stored in the metadata header
  /// @param collectionPosition logical position stored in the metadata header
  /// @return a pair of (chunk byte array, number of entry bytes written in this chunk)
  private static RawPairObjectInteger<byte[]> serializeEntryChunk(
      final byte[] recordContent,
      final int chunkSize,
      final int bytesToWrite,
      final long nextPagePointer,
      final byte recordType,
      final long collectionPosition) {
    var chunk = new byte[chunkSize];
    var offset = chunkSize - LongSerializer.LONG_SIZE;

    LongSerializer.serializeNative(nextPagePointer, chunk, offset);

    var written = 0;
    // Compute how many actual content bytes remain (total entry bytes minus metadata header).
    final var contentSize = bytesToWrite - METADATA_SIZE;
    // Reserve one byte for the first-record flag just before the next-page pointer.
    var firstRecordOffset = --offset;

    // Write actual content bytes from the end of recordContent backward. This places the
    // tail of the content closest to the first-record flag, and the head of the content
    // (or metadata) at the lowest addresses.
    if (contentSize > 0) {
      final var contentToWrite = Math.min(contentSize, offset);
      System.arraycopy(
          recordContent,
          contentSize - contentToWrite,
          chunk,
          offset - contentToWrite,
          contentToWrite);
      written = contentToWrite;
    }

    // Space remaining for metadata, after content + first-record flag + next-page pointer.
    var spaceLeft = chunkSize - written - LongSerializer.LONG_SIZE - ByteSerializer.BYTE_SIZE;

    if (spaceLeft > 0) {
      final var metadataToWrite = bytesToWrite - written;
      assert metadataToWrite <= METADATA_SIZE;

      if (metadataToWrite <= spaceLeft) {
        // All remaining metadata fits — build the full metadata array and copy the
        // relevant suffix (for intermediate chunks that write the tail of metadata)
        // or the entire array (for the entry-point chunk that writes all metadata).
        final var metadata = new byte[METADATA_SIZE];
        metadata[0] = recordType;
        IntegerSerializer.serializeNative(
            recordContent.length, metadata, ByteSerializer.BYTE_SIZE);
        LongSerializer.serializeNative(
            collectionPosition, metadata,
            ByteSerializer.BYTE_SIZE + IntegerSerializer.INT_SIZE);

        final var metadataOffset = METADATA_SIZE - metadataToWrite;
        System.arraycopy(
            metadata, metadataOffset, chunk, spaceLeft - metadataToWrite, metadataToWrite);
        written += metadataToWrite;
      } else {
        // Not enough room for all remaining metadata. To prevent metadata from being
        // split across chunks (which would corrupt the read-order assembly), shrink
        // the chunk to hold only the content written so far. The metadata will be
        // written entirely in a subsequent (larger) chunk.
        final var shrunkSize = written + ByteSerializer.BYTE_SIZE + LongSerializer.LONG_SIZE;
        final var shrunkChunk = new byte[shrunkSize];
        System.arraycopy(chunk, offset - written, shrunkChunk, 0, written);
        LongSerializer.serializeNative(
            nextPagePointer, shrunkChunk, shrunkSize - LongSerializer.LONG_SIZE);
        chunk = shrunkChunk;
        firstRecordOffset = written;
      }
    }

    assert written <= bytesToWrite;

    // The entry-point chunk is the last one written and the first one read. Mark it with
    // the first-record flag so the read path can identify a valid record head.
    if (written == bytesToWrite) {
      chunk[firstRecordOffset] = 1;
    }

    return new RawPairObjectInteger<>(chunk, written);
  }

  /**
   * Queries the {@link FreeSpaceMap} for an existing data page that can hold a chunk of the
   * given size.
   *
   * <p>If no page has enough room for the full chunk, and the entry is large (more than half
   * of {@link #MAX_ENTRY_SIZE}), a second attempt is made with half the chunk size. This
   * allows large records to be split across more chunks rather than immediately allocating a
   * new page, improving space utilization.
   *
   * @param bytesToWrite    the entry bytes remaining to write (clamped to {@link #MAX_ENTRY_SIZE})
   * @param atomicOperation the current atomic operation context
   * @return the data-file page index of a suitable page, or {@code -1} if none found
   */
  private int findNextFreePageIndexToWrite(int bytesToWrite, AtomicOperation atomicOperation)
      throws IOException {
    // Clamp to the maximum entry data per chunk -- larger entries will be split.
    if (bytesToWrite > MAX_ENTRY_SIZE) {
      bytesToWrite = MAX_ENTRY_SIZE;
    }

    // After clamping, bytesToWrite <= MAX_ENTRY_SIZE (8095) which is always below
    // MAX_PAGE_SIZE_BYTES - NORMALIZATION_INTERVAL (8160), so the "near-page-size"
    // path that used to exist here is unreachable and was removed.

    var chunkSize = calculateChunkSize(bytesToWrite);
    final boolean knowsRoots = rootsPresent || knowsAllRoots(atomicOperation);
    var pageIndex = freeSpaceMap.findFreePage(chunkSize, atomicOperation, knowsRoots);

    // Fallback: for large entries, try to find a page that can hold at least half.
    // This trades off more chunks for better page utilization.
    if (pageIndex < 0 && bytesToWrite > MAX_ENTRY_SIZE / 2) {
      final var halfChunkSize = calculateChunkSize(bytesToWrite / 2);
      if (halfChunkSize > 0) {
        pageIndex = freeSpaceMap.findFreePage(halfChunkSize / 2, atomicOperation, knowsRoots);
      }
    }

    return pageIndex;
  }

  /// Computes the total entry size from the raw content size by adding the metadata header:
  /// {@code recordType (1B) + contentSize (4B) + collectionPosition (8B)}.
  private static int calculateCollectionEntrySize(final int contentSize) {
    return contentSize + METADATA_SIZE;
  }

  private static int calculateChunkSize(final int entrySize) {
    // entry content + first entry flag + next entry pointer
    return entrySize + ByteSerializer.BYTE_SIZE + LongSerializer.LONG_SIZE;
  }

  @Override
  @Nonnull
  public StorageReadResult readRecord(final long collectionPosition,
      @Nonnull AtomicOperation atomicOperation)
      throws IOException {
    // Validate a pageless miss without treating it as an exception from speculative page bytes.
    final var result = executeOptimisticStorageRead(
        atomicOperation,
        () -> hasPositionMapRoot(atomicOperation)
            ? doReadRecordOptimistic(collectionPosition, atomicOperation) : null,
        () -> doReadRecord(collectionPosition, atomicOperation));
    if (result == null) {
      throw new RecordNotFoundException(storageName, new RecordId(id, collectionPosition));
    }
    return result;
  }

  @Override
  public @Nonnull StorageReadResult readRecordForCache(long collectionPosition,
      AtomicOperation atomicOperation, ReadHead head) throws IOException {
    final var result = executeOptimisticStorageRead(
        atomicOperation,
        () -> hasPositionMapRoot(atomicOperation)
            ? doReadRecordOptimistic(collectionPosition, atomicOperation) : null,
        () -> {
          // The fallback holds the collection shared lock for both the map and the payload.
          var entry = collectionPositionMap.getWithStatus(collectionPosition, atomicOperation);
          var buffer = doReadRecord(collectionPosition, atomicOperation, entry);
          head.current = entry.status() == CollectionPositionMapBucket.FILLED
              && entry.entry().getRecordVersion() == buffer.recordVersion();
          return buffer;
        });
    if (result == null) {
      throw new RecordNotFoundException(storageName, new RecordId(id, collectionPosition));
    }
    return result;
  }

  /**
   * Reads current structural metadata through this operation's page changes, without history.
   * The caller must hold storage state protection that excludes structural writers.
   * Ordinary record reads retain their transaction snapshot visibility.
   */
  public RawBuffer readCurrentRecord(long collectionPosition, AtomicOperation atomicOperation)
      throws IOException {
    acquireSharedLock();
    try {
      var current = collectionPositionMap.getWithStatus(collectionPosition, atomicOperation);
      if (current.status() != CollectionPositionMapBucket.FILLED) {
        throw new RecordNotFoundException(storageName, new RecordId(id, collectionPosition));
      }
      var entry = current.entry();
      return readRecordFromHistoricalEntry(collectionPosition, entry.getPageIndex(),
          entry.getRecordPosition(), entry.getRecordVersion(), atomicOperation);
    } finally {
      releaseSharedLock();
    }
  }

  /** Reads a known historical version without scanning the snapshot history. */
  @Nullable public RawBuffer readHistoricalRecordVersion(long collectionPosition, long version,
      AtomicOperation atomicOperation) throws IOException {
    if (collectionPositionMap.isBelowStartOffset(collectionPosition)
        || !atomicOperation.getAtomicOperationsSnapshot().isEntryVisible(version)) {
      return null;
    }
    acquireSharedLock();
    try {
      var entry =
          atomicOperation.getSnapshotEntry(new SnapshotKey(id, collectionPosition, version));
      return entry == null ? null : readRecordFromHistoricalEntry(collectionPosition,
          entry.getPageIndex(), entry.getRecordPosition(), entry.getRecordVersion(),
          atomicOperation);
    } finally {
      releaseSharedLock();
    }
  }

  /// Reads a record from the collection at the specified position, with tombstone awareness
  /// for snapshot isolation.
  ///
  /// The method distinguishes three cases based on the position map entry status:
  /// 1. NOT_EXISTENT/ALLOCATED: the entry was never written -> RecordNotFoundException
  /// 2. REMOVED (tombstone): check if the deletion is visible to the current transaction.
  ///    If visible, the record is deleted -> RecordNotFoundException.
  ///    If not visible, read the old version from the history snapshot index.
  /// 3. FILLED: proceed with normal read (existing behavior with version visibility checks).
  ///
  /// @param collectionPosition the logical position of the record in the collection
  /// @param atomicOperation    the atomic operation context
  /// @return the raw buffer containing the record data, version, and type
  /// @throws IOException             if an I/O error occurs during record reading
  /// @throws RecordNotFoundException if the record does not exist at the specified position
  private @Nonnull RawBuffer doReadRecord(long collectionPosition,
      @Nonnull AtomicOperation atomicOperation) throws IOException {
    return doReadRecord(collectionPosition, atomicOperation,
        collectionPositionMap.getWithStatus(collectionPosition, atomicOperation));
  }

  private @Nonnull RawBuffer doReadRecord(long collectionPosition, AtomicOperation atomicOperation,
      CollectionPositionMapBucket.EntryWithStatus entryWithStatus) throws IOException {
    var snapshot = atomicOperation.getAtomicOperationsSnapshot();
    var commitTs = atomicOperation.getCommitTsUnsafe();
    var status = entryWithStatus.status();

    assert snapshot != null
        : "AtomicOperationsSnapshot must not be null during record read";

    // 1. Entry does not exist at all
    if (status == CollectionPositionMapBucket.NOT_EXISTENT
        || status == CollectionPositionMapBucket.ALLOCATED) {
      throw new RecordNotFoundException(storageName, new RecordId(id, collectionPosition));
    }

    // 2. Entry is a tombstone - check deletion visibility
    if (status == CollectionPositionMapBucket.REMOVED) {
      var deletionVersion = entryWithStatus.entry().getRecordVersion();
      if (isRecordVersionVisible(deletionVersion, commitTs, snapshot)) {
        // Deletion visible -> record is deleted from our perspective
        throw new RecordNotFoundException(storageName, new RecordId(id, collectionPosition));
      }
      // Deletion not visible -> read old version from history
      var historicalEntry = findHistoricalPositionEntry(
          collectionPosition, commitTs, snapshot, atomicOperation);
      if (historicalEntry == null) {
        throw new RecordNotFoundException(storageName, new RecordId(id, collectionPosition));
      }
      return readRecordFromHistoricalEntry(collectionPosition, historicalEntry.getPageIndex(),
          historicalEntry.getRecordPosition(), historicalEntry.getRecordVersion(),
          atomicOperation);
    }

    // 3. FILLED - use current entry (existing behavior with version visibility checks)
    var positionEntry = entryWithStatus.entry();
    return internalReadRecord(
        collectionPosition,
        positionEntry.getPageIndex(),
        positionEntry.getRecordPosition(),
        positionEntry.getRecordVersion(),
        atomicOperation);
  }

  /**
   * Optimistic variant of {@link #doReadRecord} — uses loadPageOptimistic() for position
   * map lookup and single-page record read. Falls back to pinned path via
   * OptimisticReadFailedException for: multi-page records, tombstone history lookups,
   * and any branch that requires pinned page access.
   */
  @Nonnull
  private StorageReadResult doReadRecordOptimistic(final long collectionPosition,
      @Nonnull final AtomicOperation atomicOperation) {
    // Speculative reads from PageView buffers can produce arbitrary garbage values
    // (sizes, offsets, array indices) that cause RuntimeExceptions unrelated to the
    // optimistic protocol. Wrap the entire body so any such exception triggers fallback
    // to the pinned path rather than propagating as a spurious error.
    try {
      return doReadRecordOptimisticInner(collectionPosition, atomicOperation);
    } catch (final OptimisticReadFailedException e) {
      // Normal optimistic failure — propagate for fallback.
      throw e;
    } catch (final RuntimeException e) {
      // Speculative garbage from concurrent eviction can cause RecordNotFoundException
      // (from status/deleted/type-byte reads on stale PageView buffers), AIOOBE, NPE,
      // NegativeArraySizeException, etc. Convert all to optimistic failure so the
      // pinned fallback path produces the authoritative answer.
      throw OptimisticReadFailedException.INSTANCE;
    }
  }

  @Nonnull
  private StorageReadResult doReadRecordOptimisticInner(final long collectionPosition,
      @Nonnull final AtomicOperation atomicOperation) {
    var entryWithStatus =
        collectionPositionMap.getWithStatusOptimistic(collectionPosition, atomicOperation);
    var snapshot = atomicOperation.getAtomicOperationsSnapshot();
    var commitTs = atomicOperation.getCommitTsUnsafe();
    var status = entryWithStatus.status();

    assert snapshot != null
        : "AtomicOperationsSnapshot must not be null during optimistic record read";

    // NOT_EXISTENT/ALLOCATED — the outer wrapper converts this RecordNotFoundException
    // to an optimistic failure so the pinned fallback produces the authoritative answer.
    if (status == CollectionPositionMapBucket.NOT_EXISTENT
        || status == CollectionPositionMapBucket.ALLOCATED) {
      throw new RecordNotFoundException(storageName, new RecordId(id, collectionPosition));
    }

    // Tombstone — needs history lookup which uses pinned pages, fall back.
    if (status == CollectionPositionMapBucket.REMOVED) {
      throw OptimisticReadFailedException.INSTANCE;
    }

    // Any other status (speculative garbage) — fall back.
    if (status != CollectionPositionMapBucket.FILLED) {
      throw OptimisticReadFailedException.INSTANCE;
    }

    // FILLED — read single page optimistically
    var positionEntry = entryWithStatus.entry();
    final var pageIndex = positionEntry.getPageIndex();
    final var recordPosition = positionEntry.getRecordPosition();

    final var pageView = loadPageOptimistic(atomicOperation, fileId, pageIndex);
    final var localPage = new CollectionPage(pageView);

    var recordVersion = localPage.getRecordVersion(recordPosition);
    var isRecordVisible = isRecordVersionVisible(recordVersion, commitTs, snapshot);

    if (!isRecordVisible) {
      // Needs history lookup — fall back to pinned path
      throw OptimisticReadFailedException.INSTANCE;
    }

    if (localPage.isDeleted(recordPosition)) {
      throw new RecordNotFoundException(storageName,
          new RecordId(id, collectionPosition));
    }

    final var recordSize = localPage.getRecordSize(recordPosition);
    // Minimum record size: at least the next-page-pointer and record-type byte
    if (recordSize < LongSerializer.LONG_SIZE + ByteSerializer.BYTE_SIZE) {
      throw OptimisticReadFailedException.INSTANCE;
    }

    // Read first-record-chunk flag — if not an entry-point chunk, fall back
    if (!localPage.isFirstRecordChunk(recordPosition)) {
      throw new RecordNotFoundException(storageName,
          new RecordId(id, collectionPosition));
    }

    // Check for multi-page record — fall back to pinned path for multi-page
    final var nextPagePointer = localPage.getNextPagePointer(recordPosition);
    if (nextPagePointer >= 0) {
      throw OptimisticReadFailedException.INSTANCE;
    }

    // Zero-copy path: construct RawPageBuffer with page coordinates
    final var recordType = localPage.getRecordByteValue(recordPosition, 0);
    final var contentOffset = localPage.getRecordContentOffset(recordPosition);
    final var contentLength = localPage.getRecordContentLength(recordPosition);

    return new RawPageBuffer(
        pageView.pageFrame(), pageView.stamp(),
        contentOffset, contentLength, recordVersion, recordType, pageView.cacheEntry());
  }

  @Nonnull
  private RawBuffer internalReadRecord(
      final long collectionPosition,
      long pageIndex,
      int recordPosition,
      long recordVersion,
      final AtomicOperation atomicOperation)
      throws IOException {

    final List<byte[]> recordChunks = new ArrayList<>(2);
    var contentSize = 0;

    long nextPagePointer;
    var firstEntry = true;
    var isRecordVisible = false;
    var snapshot = atomicOperation.getAtomicOperationsSnapshot();
    var operationTs = atomicOperation.getCommitTsUnsafe();

    do {
      try (final var cacheEntry = loadPageForRead(atomicOperation, fileId, pageIndex)) {
        final var localPage = new CollectionPage(cacheEntry);
        if (firstEntry) {
          recordVersion = localPage.getRecordVersion(recordPosition);
          isRecordVisible = isRecordVersionVisible(recordVersion, operationTs, snapshot);

          if (!isRecordVisible) {
            break;
          }
        }

        if (localPage.isDeleted(recordPosition)) {
          if (recordChunks.isEmpty()) {
            throw new RecordNotFoundException(storageName,
                new RecordId(id, collectionPosition));
          } else {
            throw new PaginatedCollectionException(storageName,
                "Content of record " + new RecordId(id, collectionPosition)
                    + " was broken",
                this);
          }
        }

        final var content =
            localPage.getRecordBinaryValue(
                recordPosition, 0, localPage.getRecordSize(recordPosition));
        assert content != null;

        if (firstEntry
            && content[content.length - LongSerializer.LONG_SIZE - ByteSerializer.BYTE_SIZE]
                == 0) {
          throw new RecordNotFoundException(storageName,
              new RecordId(id, collectionPosition));
        }

        recordChunks.add(content);
        nextPagePointer =
            LongSerializer.deserializeNative(
                content, content.length - LongSerializer.LONG_SIZE);
        contentSize += content.length - LongSerializer.LONG_SIZE - ByteSerializer.BYTE_SIZE;

        firstEntry = false;
      }

      pageIndex = getPageIndex(nextPagePointer);
      recordPosition = getRecordPosition(nextPagePointer);
    } while (nextPagePointer >= 0);

    if (!isRecordVisible) {
      var historicalPositionEntry = findHistoricalPositionEntry(collectionPosition, operationTs,
          snapshot, atomicOperation);

      if (historicalPositionEntry != null) {
        return readRecordFromHistoricalEntry(
            collectionPosition,
            historicalPositionEntry.getPageIndex(),
            historicalPositionEntry.getRecordPosition(),
            historicalPositionEntry.getRecordVersion(),
            atomicOperation);
      }

      throw new RecordNotFoundException(storageName, new RecordId(id, collectionPosition));
    }

    return parseRecordContent(collectionPosition, recordVersion, recordChunks, contentSize);
  }

  /// Reads record data from a known-valid historical position without re-checking version
  /// visibility. Used when the caller has already determined which historical version is
  /// appropriate (e.g., via {@link #findHistoricalPositionEntry} or from a REMOVED tombstone).
  /// The page-level version may have been updated in-place by {@link #updateRecordVersion},
  /// so the version from the historical position entry is used directly.
  @Nonnull
  private RawBuffer readRecordFromHistoricalEntry(
      final long collectionPosition,
      long pageIndex,
      int recordPosition,
      final long recordVersion,
      final AtomicOperation atomicOperation)
      throws IOException {

    final List<byte[]> recordChunks = new ArrayList<>(2);
    var contentSize = 0;
    long nextPagePointer;
    var firstEntry = true;

    do {
      try (final var cacheEntry = loadPageForRead(atomicOperation, fileId, pageIndex)) {
        final var localPage = new CollectionPage(cacheEntry);

        if (localPage.isDeleted(recordPosition)) {
          if (recordChunks.isEmpty()) {
            throw new RecordNotFoundException(storageName,
                new RecordId(id, collectionPosition));
          } else {
            throw new PaginatedCollectionException(storageName,
                "Content of record " + new RecordId(id, collectionPosition)
                    + " was broken",
                this);
          }
        }

        final var content =
            localPage.getRecordBinaryValue(
                recordPosition, 0, localPage.getRecordSize(recordPosition));
        assert content != null;

        if (firstEntry
            && content[content.length - LongSerializer.LONG_SIZE - ByteSerializer.BYTE_SIZE]
                == 0) {
          throw new RecordNotFoundException(storageName,
              new RecordId(id, collectionPosition));
        }

        recordChunks.add(content);
        nextPagePointer =
            LongSerializer.deserializeNative(
                content, content.length - LongSerializer.LONG_SIZE);
        contentSize += content.length - LongSerializer.LONG_SIZE - ByteSerializer.BYTE_SIZE;

        firstEntry = false;
      }

      pageIndex = getPageIndex(nextPagePointer);
      recordPosition = getRecordPosition(nextPagePointer);
    } while (nextPagePointer >= 0);

    return parseRecordContent(collectionPosition, recordVersion, recordChunks, contentSize);
  }

  /// Parses the metadata header and extracts the record content from assembled chunks.
  @Nonnull
  private RawBuffer parseRecordContent(
      long collectionPosition,
      long recordVersion,
      List<byte[]> recordChunks,
      int contentSize) {

    // convertRecordChunksToSingleChunk always returns a non-null result because
    // recordChunks is non-empty (callers add at least one chunk before invoking this method).
    var fullContent = convertRecordChunksToSingleChunk(recordChunks, contentSize);

    // Parse the metadata header: [recordType: 1B][contentSize: 4B][collectionPosition: 8B].
    var fullContentPosition = 0;

    final var recordType = fullContent[fullContentPosition];
    fullContentPosition++;

    final var readContentSize =
        IntegerSerializer.deserializeNative(fullContent, fullContentPosition);
    fullContentPosition += IntegerSerializer.INT_SIZE;

    assert readContentSize >= 0
        : "Negative content size in record #" + id + ":" + collectionPosition;
    // Verify that the collection position embedded in the record matches the expected one.
    assert assertPositionConsistency(collectionPosition,
        LongSerializer.deserializeNative(fullContent, fullContentPosition));
    fullContentPosition += LongSerializer.LONG_SIZE;

    // Extract the actual record content that follows the metadata header.
    assert fullContentPosition + readContentSize <= fullContent.length
        : "Content size " + readContentSize + " exceeds assembled data length "
            + fullContent.length + " at offset " + fullContentPosition;
    var recordContent =
        Arrays.copyOfRange(fullContent, fullContentPosition, fullContentPosition + readContentSize);

    return new RawBuffer(recordContent, recordVersion, recordType);
  }

  /// Checks whether a record version is visible to the current operation.
  ///
  /// The self-read shortcut ({@code recordVersion == currentOperationTs}) is essential:
  /// internal atomic operations (managed by {@code AtomicOperationsManager}) freely mix
  /// reads and writes within the same scope — e.g., storage configuration creates records
  /// then reads them back. These records are stamped with {@code commitTs} as their
  /// record version during page writes, and {@code commitTs > snapshotTs},
  /// so {@code snapshot.isEntryVisible()} returns false for them.
  /// The self-read check makes these intra-operation reads work correctly.
  private static boolean isRecordVersionVisible(long recordVersion, long currentOperationTs,
      @Nonnull AtomicOperationsSnapshot snapshot) {
    if (recordVersion == currentOperationTs) {
      return true;
    }

    return snapshot.isEntryVisible(recordVersion);
  }

  /// Searches historical snapshot entries for the most recent visible version of a record.
  ///
  /// The {@code currentOperationTs} parameter serves two purposes that cannot be removed:
  ///
  /// 1. **Search bound**: When the current operation has a commitTs ({@code >= 0}), the
  ///    upper bound is {@code currentOperationTs} (which is {@code > snapshotTs}
  ///    per the assertion). This ensures entries written by the current operation are
  ///    included in the range scan. For read-only operations ({@code currentOperationTs == -1}),
  ///    the bound is {@code snapshotTs + 1} — covering all entries that were registered
  ///    when the snapshot was taken.
  ///
  /// 2. **Self-read shortcut**: The {@code version == currentOperationTs} check in the loop
  ///    makes versions written by the current atomic operation visible to its own reads.
  ///    Internal atomic operations (managed by {@code AtomicOperationsManager}) freely mix
  ///    reads and writes — e.g., storage configuration creates records then reads them
  ///    back. {@code snapshot.isEntryVisible()} returns false for these versions because
  ///    {@code commitTs > snapshotTs}.
  @Nullable private PositionEntry findHistoricalPositionEntry(long collectionPosition,
      long currentOperationTs, @Nonnull AtomicOperationsSnapshot snapshot,
      @Nonnull AtomicOperation atomicOperation) {

    var snapshotTs = snapshot.snapshotTs();

    assert currentOperationTs == -1 || currentOperationTs > snapshotTs;

    var searchBound = currentOperationTs >= 0
        ? currentOperationTs : snapshotTs + 1;
    // Scope to this exact collection position; cover all historical versions
    var lowerKey = new SnapshotKey(id, collectionPosition, Long.MIN_VALUE);
    var upperKey = new SnapshotKey(id, collectionPosition, searchBound);
    var versionedChain =
        atomicOperation.snapshotSubMapDescending(lowerKey, upperKey);
    for (Map.Entry<SnapshotKey, PositionEntry> versionedEntry : versionedChain) {
      var version = versionedEntry.getKey().recordVersion();
      if (version == currentOperationTs || snapshot.isEntryVisible(version)) {
        return versionedEntry.getValue();
      }
    }

    return null;
  }

  @Override
  public boolean deleteRecord(@Nonnull AtomicOperation atomicOperation,
      final long collectionPosition) {
    return calculateInsideComponentOperation(
        atomicOperation,
        operation -> {
          acquireExclusiveLock();
          try {
            final var positionEntry =
                collectionPositionMap.get(collectionPosition, atomicOperation);
            if (positionEntry == null) {
              return false;
            }

            deleteRecordWithPreservingPreviousVersion(atomicOperation, collectionPosition,
                positionEntry);

            return true;
          } finally {
            releaseExclusiveLock();
          }
        });
  }

  /**
   * Deletes a record while preserving its previous version for MVCC readers. First saves the
   * current position entry to the snapshot index via {@link #keepPreviousRecordVersion}, then
   * marks the position map entry as REMOVED (tombstone) with the current transaction's commitTs
   * as the deletion version.
   */
  private void deleteRecordWithPreservingPreviousVersion(AtomicOperation atomicOperation,
      long collectionPosition,
      PositionEntry positionEntry) throws IOException {

    var recordVersion = atomicOperation.getCommitTs();
    keepPreviousRecordVersion(collectionPosition, recordVersion, atomicOperation, positionEntry);

    // Mark as REMOVED in the position map. The deletion version (commitTs) is stored so
    // readers can determine whether the deletion is visible to their snapshot.
    collectionPositionMap.remove(collectionPosition, recordVersion, atomicOperation);

    decrementApproximateRecordsCount(atomicOperation);
  }

  private void incrementApproximateRecordsCount(AtomicOperation atomicOperation)
      throws IOException {
    try (final var stateCacheEntry =
        loadPageForWrite(atomicOperation, fileId, STATE_ENTRY_INDEX, true)) {
      final var state = new PaginatedCollectionStateV2(stateCacheEntry);
      final var count = state.getApproximateRecordsCount();
      state.setApproximateRecordsCount(count + 1);
      approximateRecordsCount = count + 1;
    }
  }

  private void decrementApproximateRecordsCount(AtomicOperation atomicOperation)
      throws IOException {
    try (final var stateCacheEntry =
        loadPageForWrite(atomicOperation, fileId, STATE_ENTRY_INDEX, true)) {
      final var state = new PaginatedCollectionStateV2(stateCacheEntry);
      final var count = state.getApproximateRecordsCount();
      state.setApproximateRecordsCount(count - 1);
      approximateRecordsCount = count - 1;
    }
  }

  @Override
  public void updateRecord(
      final long collectionPosition,
      final byte[] content,
      final byte recordType,
      @Nonnull final AtomicOperation atomicOperation) {
    executeInsideComponentOperation(
        atomicOperation,
        operation -> {
          acquireExclusiveLock();
          try {
            doUpdateRecord(collectionPosition, content, recordType, atomicOperation);
          } finally {
            releaseExclusiveLock();
          }
        });
  }

  private void doUpdateRecord(long collectionPosition, @Nonnull byte[] content,
      byte recordType, @Nonnull AtomicOperation atomicOperation) throws IOException {
    final var positionEntry = collectionPositionMap.get(collectionPosition, atomicOperation);
    if (positionEntry == null) {
      throw new RecordNotFoundException(storageName, new RecordId(id, collectionPosition));
    }

    updateRecordWithPreservingPreviousVersion(collectionPosition, content,
        recordType, atomicOperation, positionEntry);
  }

  /**
   * Updates a record with new content while preserving the old version for MVCC readers. The
   * update always writes the new content to fresh page slot(s) (it does <em>not</em> overwrite
   * in place), then updates the position map to point to the new location. If the new content
   * happens to land on the same page/offset (unlikely in practice), only the version is updated.
   */
  private void updateRecordWithPreservingPreviousVersion(long collectionPosition, byte[] content,
      byte recordType, AtomicOperation atomicOperation,
      PositionEntry positionEntry) throws IOException {
    var newRecordVersion = atomicOperation.getCommitTs();
    keepPreviousRecordVersion(collectionPosition, newRecordVersion, atomicOperation, positionEntry);

    final var result =
        serializeRecord(
            content,
            calculateCollectionEntrySize(content.length),
            recordType,
            newRecordVersion,
            collectionPosition,
            -1,
            atomicOperation,
            entrySize -> findNewPageToWrite(atomicOperation, entrySize),
            page -> {
              final var cacheEntry = page.getCacheEntry();
              try {
                cacheEntry.close();
              } catch (final IOException e) {
                throw BaseException.wrapException(
                    new PaginatedCollectionException(storageName,
                        "Can not update record with rid "
                            + new RecordId(id, collectionPosition),
                        this),
                    e, storageName);
              }
            });

    final var nextPageIndex = result[0];
    final var nextRecordPosition = result[1];

    assert result[2] == 0;

    if (nextPageIndex != positionEntry.getPageIndex()
        || nextRecordPosition != positionEntry.getRecordPosition()) {
      collectionPositionMap.update(
          collectionPosition,
          new PositionEntry(nextPageIndex, nextRecordPosition, newRecordVersion),
          atomicOperation);
    } else if (newRecordVersion != positionEntry.getRecordVersion()) {
      collectionPositionMap.updateVersion(
          collectionPosition, newRecordVersion, atomicOperation);
    }
  }

  /**
   * Saves the current version of a record to the snapshot index before it is overwritten or
   * deleted, enabling MVCC snapshot isolation for concurrent readers.
   *
   * <p>If the old version equals the new version (i.e., the same transaction is overwriting its
   * own write), the snapshot is skipped because no other transaction could have seen that version.
   *
   * <p>Two index entries are created:
   * <ol>
   *   <li><b>Snapshot entry</b> ({@link SnapshotKey} -> {@link PositionEntry}): maps the old
   *       {@code (collectionId, collectionPosition, oldVersion)} triple to the physical page
   *       location of the old record. This allows readers with a snapshot older than
   *       {@code newRecordVersion} to find and read the previous version.</li>
   *   <li><b>Visibility entry</b> ({@link VisibilityKey} -> {@link SnapshotKey}): keyed by
   *       {@code newRecordVersion}, enables garbage collection of the snapshot entry once all
   *       transactions that could see the old version have completed.</li>
   * </ol>
   *
   * @param collectionPosition logical position of the record being modified
   * @param newRecordVersion   the commitTs of the modifying transaction
   * @param atomicOperation    the current atomic operation context
   * @param positionEntry      the current physical location of the record to preserve
   */
  private void keepPreviousRecordVersion(long collectionPosition, long newRecordVersion,
      AtomicOperation atomicOperation, PositionEntry positionEntry) throws IOException {
    try (final var cacheEntry = loadPageForRead(atomicOperation, fileId,
        positionEntry.getPageIndex())) {
      final var localPage = new CollectionPage(cacheEntry);
      var oldRecordVersion = localPage.getRecordVersion(positionEntry.getRecordPosition());
      if (oldRecordVersion == newRecordVersion) {
        // Same transaction overwriting its own write -- no need to preserve, because
        // no other transaction could have seen this version.
        return;
      }

      // Postcondition of the guard above: versions are guaranteed to differ here.
      // Assert monotonicity: new versions must always be greater than old ones.
      assert oldRecordVersion < newRecordVersion
          : "Record version must increase monotonically. "
              + "Collection: " + id + ", position: " + collectionPosition
              + ", oldVersion: " + oldRecordVersion + ", newVersion: " + newRecordVersion;

      // Store the old version's physical location in the snapshot index.
      var snapshotKey = new SnapshotKey(id, collectionPosition, oldRecordVersion);
      atomicOperation.putSnapshotEntry(snapshotKey, positionEntry);

      // Register a visibility entry so the snapshot can be garbage-collected once all
      // transactions that started before newRecordVersion have completed.
      var visibilityKey = new VisibilityKey(newRecordVersion, id, collectionPosition);
      atomicOperation.putVisibilityEntry(visibilityKey, snapshotKey);

      // Mark the start-chunk page as containing a stale record version, so the records
      // GC knows to scan this page. The position map entry always points to the start
      // chunk, so positionEntry.getPageIndex() is the correct page to mark.
      var pageIndex = positionEntry.getPageIndex();
      assert pageIndex <= Integer.MAX_VALUE
          : "Page index exceeds dirty page bit set capacity: " + pageIndex;
      dirtyPageBitSet.set((int) pageIndex, atomicOperation);
    }
  }

  @Override
  public void updateRecordVersion(long collectionPosition,
      @Nonnull AtomicOperation atomicOperation) {
    executeInsideComponentOperation(
        atomicOperation,
        operation -> {
          acquireExclusiveLock();
          try {
            final var positionEntry =
                collectionPositionMap.get(collectionPosition, atomicOperation);
            if (positionEntry == null) {
              throw new RecordNotFoundException(storageName,
                  new RecordId(id, collectionPosition));
            }

            final var pageIndex = positionEntry.getPageIndex();
            final var recordPosition = positionEntry.getRecordPosition();
            final var newRecordVersion = atomicOperation.getCommitTs();

            keepPreviousRecordVersion(
                collectionPosition, newRecordVersion, atomicOperation, positionEntry);

            try (final var cacheEntry = loadPageForWrite(atomicOperation, fileId, pageIndex,
                true)) {
              final var localPage = new CollectionPage(cacheEntry);
              if (localPage.getRecordByteValue(
                  recordPosition, -LongSerializer.LONG_SIZE - ByteSerializer.BYTE_SIZE)
                  == 0) {
                throw new RecordNotFoundException(storageName,
                    new RecordId(id, collectionPosition));
              }

              if (!localPage.setRecordVersion(recordPosition, versionToInt(newRecordVersion))) {
                throw new RecordNotFoundException(storageName,
                    new RecordId(id, collectionPosition));
              }

              collectionPositionMap.updateVersion(
                  collectionPosition, newRecordVersion, atomicOperation);
            }
          } finally {
            releaseExclusiveLock();
          }
        });
  }

  @Override
  public long getTombstonesCount() {
    return 0;
  }

  @Nullable @Override
  public PhysicalPosition getPhysicalPosition(final PhysicalPosition position,
      @Nonnull AtomicOperation atomicOperation)
      throws IOException {
    return executeOptimisticStorageRead(
        atomicOperation,
        () -> doGetPhysicalPositionOptimistic(position.collectionPosition, atomicOperation),
        () -> doGetPhysicalPosition(position, atomicOperation));
  }

  @Nullable private PhysicalPosition doGetPhysicalPositionOptimistic(
      long collectionPosition, AtomicOperation atomicOperation) {
    requireActiveForOptimisticLookup(atomicOperation);
    final var entry = collectionPositionMap.getFilledOptimistic(
        collectionPosition, atomicOperation);
    if (entry == null) {
      return null;
    }

    final var page = loadPageOptimistic(atomicOperation, fileId, entry.getPageIndex());
    return readPhysicalPosition(collectionPosition, entry, new CollectionPage(page));
  }

  @Nullable private PhysicalPosition doGetPhysicalPosition(
      final PhysicalPosition position,
      @Nonnull AtomicOperation atomicOperation) throws IOException {
    final var collectionPosition = position.collectionPosition;
    final var positionEntry =
        collectionPositionMap.get(collectionPosition, atomicOperation);

    if (positionEntry == null) {
      return null;
    }

    try (final var cacheEntry =
        loadPageForRead(atomicOperation, fileId, positionEntry.getPageIndex())) {
      return readPhysicalPosition(collectionPosition, positionEntry,
          new CollectionPage(cacheEntry));
    }
  }

  @Nullable private static PhysicalPosition readPhysicalPosition(long collectionPosition,
      CollectionPositionMapBucket.PositionEntry entry, CollectionPage page) {
    final var recordPosition = entry.getRecordPosition();
    if (page.isDeleted(recordPosition)) {
      return null;
    }

    if (page.getRecordByteValue(
        recordPosition, -LongSerializer.LONG_SIZE - ByteSerializer.BYTE_SIZE) == 0) {
      return null;
    }

    final var physicalPosition = new PhysicalPosition();
    physicalPosition.recordSize = -1;
    physicalPosition.recordType = page.getRecordByteValue(recordPosition, 0);
    physicalPosition.recordVersion = entry.getRecordVersion();
    physicalPosition.collectionPosition = collectionPosition;

    assert assertVersionConsistency(
        physicalPosition.recordVersion, page.getRecordVersion(recordPosition));

    return physicalPosition;
  }

  @Override
  public boolean exists(long collectionPosition, @Nonnull AtomicOperation atomicOperation)
      throws IOException {
    return executeOptimisticStorageRead(
        atomicOperation,
        () -> doExistsOptimistic(collectionPosition, atomicOperation),
        () -> doExists(collectionPosition, atomicOperation));
  }

  private boolean doExistsOptimistic(long collectionPosition, AtomicOperation atomicOperation) {
    requireActiveForOptimisticLookup(atomicOperation);
    final var entry = collectionPositionMap.getFilledOptimistic(
        collectionPosition, atomicOperation);
    if (entry == null) {
      return false;
    }

    final var page = loadPageOptimistic(atomicOperation, fileId, entry.getPageIndex());
    return !new CollectionPage(page).isDeleted(entry.getRecordPosition());
  }

  private boolean doExists(long collectionPosition, @Nonnull AtomicOperation atomicOperation)
      throws IOException {
    final var positionEntry =
        collectionPositionMap.get(collectionPosition, atomicOperation);

    if (positionEntry == null) {
      return false;
    }

    final var pageIndex = positionEntry.getPageIndex();
    final var recordPosition = positionEntry.getRecordPosition();

    try (final var cacheEntry = loadPageForRead(atomicOperation, fileId, pageIndex)) {
      final var localPage = new CollectionPage(cacheEntry);
      return !localPage.isDeleted(recordPosition);
    }
  }

  @Override
  public long getEntries(@Nonnull AtomicOperation atomicOperation) {
    try {
      return executeOptimisticStorageRead(
          atomicOperation,
          () -> doGetEntries(atomicOperation),
          () -> doGetEntries(atomicOperation));
    } catch (final IOException ioe) {
      throw BaseException.wrapException(
          new PaginatedCollectionException(storageName,
              "Error during retrieval of size of '"
                  + getName() + "' collection",
              this),
          ioe, storageName);
    }
  }

  private long doGetEntries(@Nonnull AtomicOperation atomicOperation) throws IOException {
    var snapshot = atomicOperation.getAtomicOperationsSnapshot();
    var commitTs = atomicOperation.getCommitTsUnsafe();

    var count = new long[] {0};
    // Single pass over all position map entries (FILLED and REMOVED).
    // FILLED entries are counted when their version is visible.
    // REMOVED entries (tombstones) are counted only when the deletion
    // is NOT visible (i.e., the record was deleted after the reader's
    // snapshot started) AND a visible historical version exists.
    collectionPositionMap.forEachEntry(atomicOperation,
        (position, status, recordVersion) -> {
          if (status == CollectionPositionMapBucket.FILLED) {
            if (isRecordVersionVisible(recordVersion, commitTs, snapshot)) {
              count[0]++;
            } else {
              var historical = findHistoricalPositionEntry(
                  position, commitTs, snapshot, atomicOperation);
              if (historical != null) {
                count[0]++;
              }
            }
          } else {
            // REMOVED: skip positions deleted by the current transaction
            if (commitTs >= 0
                && atomicOperation.containsVisibilityEntry(
                    new VisibilityKey(commitTs, id, position))) {
              return;
            }

            // For REMOVED entries, recordVersion holds the deletion timestamp.
            // If the deletion is visible to the reader, the record is gone.
            if (isRecordVersionVisible(recordVersion, commitTs, snapshot)) {
              return;
            }

            // The deletion is not yet visible - check if there's a historical
            // version that the reader can see.
            var historical = findHistoricalPositionEntry(
                position, commitTs, snapshot, atomicOperation);
            if (historical != null) {
              count[0]++;
            }
          }
        });

    return count[0];
  }

  @Override
  public long getApproximateRecordsCount() {
    return approximateRecordsCount;
  }

  /**
   * Increments the dead record counter by one. Called from snapshot index eviction when a
   * snapshot entry for this collection is removed.
   */
  public void incrementDeadRecordCount() {
    deadRecordCount.incrementAndGet();
  }

  /**
   * Returns the current dead record count. Primarily for testing and monitoring.
   */
  public long getDeadRecordCount() {
    return deadRecordCount.get();
  }

  /**
   * Returns whether this collection has accumulated enough dead records to justify a GC pass.
   *
   * <p>The trigger condition is:
   * <pre>
   *   deadRecords &gt; minThreshold + scaleFactor * approximateRecordsCount
   * </pre>
   * where {@code minThreshold} avoids thrashing on small collections and {@code scaleFactor}
   * scales the threshold with collection size.
   *
   * @param minThreshold minimum dead record count before GC is considered
   * @param scaleFactor  fraction of collection size added to the threshold
   * @return {@code true} if the GC trigger condition is met
   */
  public boolean isGcTriggered(int minThreshold, float scaleFactor) {
    long deadRecords = deadRecordCount.get();
    long threshold = minThreshold + (long) ((double) scaleFactor * approximateRecordsCount);
    return deadRecords > threshold;
  }

  /**
   * Reclaims dead records from this collection's data pages.
   *
   * <p>Iterates over pages marked in the {@link #dirtyPageBitSet} and, for each start-chunk
   * record on those pages, checks whether the record is stale:
   * <ol>
   *   <li>The position map no longer points to this page/slot (the record has been superseded
   *       or deleted).</li>
   *   <li>The snapshot index no longer contains an entry for this record version (no active
   *       transaction can observe it).</li>
   * </ol>
   * If both conditions hold, the record's entire chunk chain is deleted (start chunk plus all
   * continuation chunks) within a single atomic operation per dirty page.
   *
   * <p>After processing a page, the dirty bit is cleared only if no stale start chunks
   * remain. This prevents losing track of pages that still need processing.
   *
   * <p>I/O errors on individual pages are caught, logged, and skipped — the GC continues
   * with the next dirty page. The method does not throw checked exceptions.
   *
   * @param snapshotIndex the shared snapshot index from the storage, used to check whether
   *                      any active transaction still references a record version
   * @return the total number of records reclaimed across all dirty pages
   */
  public long collectDeadRecords(
      ConcurrentSkipListMap<SnapshotKey, PositionEntry> snapshotIndex) {
    var pageIndex = -1;
    var totalReclaimed = 0L;

    while (true) {
      final var searchFrom = pageIndex + 1;
      // [0] = nextPageIndex (-1 = done), [1] = reclaimedInPage.
      // Initialized to [-1, 0] so that an exception causes the loop to break.
      final var result = new int[] {-1, 0};
      try {
        atomicOperationsManager.executeInsideAtomicOperation(atomicOperation -> {
          executeInsideComponentOperation(atomicOperation, operation -> {
            var nextPageIndex = dirtyPageBitSet.nextSetBit(searchFrom, operation);
            result[0] = nextPageIndex;

            if (nextPageIndex == -1) {
              return;
            }

            result[1] = processDirtyPage(
                nextPageIndex, snapshotIndex, operation);
          });
        });
      } catch (Exception e) {
        // Continue only when the atomic body discovered a real dirty page. Startup failures
        // leave the sentinel at -1 and terminate this collection attempt. Advancing from
        // searchFrom in that case would invent page indexes and retry until integer overflow.
        final var failedPage = result[0];
        LogManager.instance().error(
            this,
            "Error during records GC on collection '%s' in storage '%s'"
                + (failedPage >= 0 ? " at page %d, skipping page" : " before page discovery"),
            e, getName(), storageName, failedPage);
      }

      pageIndex = result[0];
      if (pageIndex == -1) {
        break;
      }

      totalReclaimed += result[1];
    }

    // Subtract reclaimed records from the counter in one shot, clamped to zero.
    // The clamp handles the post-restart case where GC deletes pre-restart dead
    // records that were never counted (counter started at 0 on restart).
    if (totalReclaimed > 0) {
      final var reclaimed = totalReclaimed;
      deadRecordCount.updateAndGet(current -> Math.max(0, current - reclaimed));
    }

    return totalReclaimed;
  }

  /**
   * Processes a single dirty page, deleting all stale start-chunk records found on it.
   *
   * <p>Must be called within an atomic operation and inside the collection's component
   * operation (exclusive lock held). This serializes against concurrent
   * {@link #keepPreviousRecordVersion} calls that may set dirty bits on the same page.
   *
   * @param pageIndex     the data page index to process
   * @param snapshotIndex the shared snapshot index
   * @param atomicOperation the current atomic operation context
   * @return the number of records reclaimed on this page
   */
  private int processDirtyPage(
      int pageIndex,
      ConcurrentSkipListMap<SnapshotKey, PositionEntry> snapshotIndex,
      AtomicOperation atomicOperation) throws IOException {
    final var touchedContinuationPages = new LinkedHashSet<CacheEntry>();
    try {
      var anyStaleRemaining = false;
      var deletedAny = false;
      var reclaimedInPage = 0;

      try (final var cacheEntry =
          loadPageForWrite(atomicOperation, fileId, pageIndex, true)) {
        final var page = new CollectionPage(cacheEntry);
        final var slotsCount = page.getPageIndexesLength();

        for (var recordPosition = 0; recordPosition < slotsCount;
            recordPosition++) {
          if (page.isDeleted(recordPosition)) {
            continue;
          }

          // Only process start chunks. Continuation chunks on this page belong
          // to records whose start chunks live on other pages; they will be
          // cleaned when those pages are processed.
          if (!page.isFirstRecordChunk(recordPosition)) {
            continue;
          }

          var recordVersion = page.getRecordVersion(recordPosition);
          var collectionPos =
              page.readCollectionPositionFromRecord(recordPosition);

          // Check whether this record version is the current live version.
          var currentEntry =
              collectionPositionMap.get(collectionPos, atomicOperation);

          if (currentEntry != null
              && currentEntry.getPageIndex() == pageIndex
              && currentEntry.getRecordPosition() == recordPosition) {
            // This is the live version — skip.
            continue;
          }

          // Check whether the snapshot index still holds an entry for this
          // record version. If it does, some active transaction may still
          // need to read this version — skip it for now.
          var snapshotKey =
              new SnapshotKey(id, collectionPos, recordVersion);
          if (snapshotIndex.containsKey(snapshotKey)) {
            anyStaleRemaining = true;
            continue;
          }

          // Safe to reclaim: delete the entire record across all pages in
          // the chunk chain.
          deleteRecordChunks(page, recordPosition, atomicOperation,
              touchedContinuationPages);
          reclaimedInPage++;
          deletedAny = true;
        }

        if (!anyStaleRemaining) {
          dirtyPageBitSet.clear(pageIndex, atomicOperation);
        }

        // Compact the start-chunk page and update the free space map so the
        // allocator can reuse the reclaimed space.
        if (deletedAny) {
          page.doDefragmentation();
          freeSpaceMap.updatePageFreeSpace(
              atomicOperation, pageIndex, page.getMaxRecordSize());
        }
      }

      // Defragment continuation pages and update their free space maps.
      if (deletedAny) {
        for (var contEntry : touchedContinuationPages) {
          final var contPage = new CollectionPage(contEntry);
          contPage.doDefragmentation();
          freeSpaceMap.updatePageFreeSpace(
              atomicOperation, (int) contEntry.getPageIndex(),
              contPage.getMaxRecordSize());
        }
      }

      return reclaimedInPage;
    } finally {
      for (var contEntry : touchedContinuationPages) {
        contEntry.close();
      }
    }
  }

  /**
   * Deletes all chunks of a record starting from the given start chunk, following the
   * {@code nextPagePointer} chain to delete every continuation chunk on its respective page.
   *
   * <p>The next-page pointer is read <em>before</em> deleting each chunk so the chain can
   * still be traversed. Continuation pages are added to {@code touchedContinuationPages} so
   * the caller can defragment them in a single batched pass.
   *
   * @param startPage                the page containing the start chunk
   * @param recordPosition           the pointer-array slot of the start chunk
   * @param atomicOperation          the current atomic operation context
   * @param touchedContinuationPages accumulator for continuation page cache entries that
   *                                 need defragmentation; entries are added but not closed
   */
  private void deleteRecordChunks(
      CollectionPage startPage, int recordPosition,
      AtomicOperation atomicOperation,
      LinkedHashSet<CacheEntry> touchedContinuationPages) throws IOException {
    var currentPage = startPage;
    var currentPosition = recordPosition;

    while (true) {
      // Read the forward pointer before deleting this chunk's data.
      var nextPagePointer = currentPage.getNextPagePointer(currentPosition);
      currentPage.deleteRecord(currentPosition, true);

      if (nextPagePointer == -1) {
        break;
      }

      var nextPageIndex = getPageIndex(nextPagePointer);
      var nextRecordPosition = getRecordPosition(nextPagePointer);
      var contCacheEntry =
          loadPageForWrite(atomicOperation, fileId, nextPageIndex, true);
      touchedContinuationPages.add(contCacheEntry);
      currentPage = new CollectionPage(contCacheEntry);
      currentPosition = nextRecordPosition;
    }
  }

  @Override
  public long getNextPosition(@Nonnull AtomicOperation atomicOperation) throws IOException {
    acquireSharedLock();
    try {
      return collectionPositionMap.getNextPosition(atomicOperation);
    } finally {
      releaseSharedLock();
    }
  }

  @Override
  public long getFirstPosition(@Nonnull AtomicOperation atomicOperation) throws IOException {
    return executeOptimisticStorageRead(
        atomicOperation,
        () -> collectionPositionMap.getFirstPosition(atomicOperation,
            useOptimisticPositionScan(atomicOperation)),
        () -> collectionPositionMap.getFirstPosition(atomicOperation));
  }

  @Override
  public long getLastPosition(@Nonnull AtomicOperation atomicOperation) throws IOException {
    return executeOptimisticStorageRead(
        atomicOperation,
        () -> collectionPositionMap.getLastPosition(atomicOperation,
            useOptimisticPositionScan(atomicOperation)),
        () -> collectionPositionMap.getLastPosition(atomicOperation));
  }

  @Override
  public String getFileName() {
    return writeCache.fileNameById(fileId);
  }

  @Override
  public int getId() {
    return id;
  }

  /**
   * Returns the fileId used in disk cache.
   */
  @Override
  public long getFileId() {
    return fileId;
  }

  @Override
  public void synch() {
    acquireSharedLock();
    try {
      writeCache.flush(fileId);
      collectionPositionMap.flush();
      dirtyPageBitSet.flush();
    } finally {
      releaseSharedLock();
    }
  }

  @Override
  public PhysicalPosition[] higherPositions(final PhysicalPosition position, int limit,
      @Nonnull AtomicOperation atomicOperation)
      throws IOException {
    return executeOptimisticStorageRead(
        atomicOperation,
        () -> doHigherPositions(position, limit, atomicOperation,
            useOptimisticPositionScan(atomicOperation)),
        () -> doHigherPositions(position, limit, atomicOperation, false));
  }

  private PhysicalPosition[] doHigherPositions(final PhysicalPosition position, int limit,
      @Nonnull AtomicOperation atomicOperation, boolean optimistic) throws IOException {
    final var collectionPositions =
        collectionPositionMap.higherPositions(position.collectionPosition,
            atomicOperation, limit, optimistic);
    return convertToPhysicalPositions(collectionPositions);
  }

  @Override
  public PhysicalPosition[] ceilingPositions(final PhysicalPosition position, int limit,
      @Nonnull AtomicOperation atomicOperation)
      throws IOException {
    return executeOptimisticStorageRead(
        atomicOperation,
        () -> doCeilingPositions(position, limit, atomicOperation,
            useOptimisticPositionScan(atomicOperation)),
        () -> doCeilingPositions(position, limit, atomicOperation, false));
  }

  private PhysicalPosition[] doCeilingPositions(final PhysicalPosition position, int limit,
      @Nonnull AtomicOperation atomicOperation, boolean optimistic) throws IOException {
    final var collectionPositions =
        collectionPositionMap.ceilingPositions(position.collectionPosition,
            atomicOperation, limit, optimistic);
    return convertToPhysicalPositions(collectionPositions);
  }

  @Override
  public PhysicalPosition[] lowerPositions(final PhysicalPosition position, int limit,
      @Nonnull AtomicOperation atomicOperation)
      throws IOException {
    return executeOptimisticStorageRead(
        atomicOperation,
        () -> doLowerPositions(position, limit, atomicOperation,
            useOptimisticPositionScan(atomicOperation)),
        () -> doLowerPositions(position, limit, atomicOperation, false));
  }

  private PhysicalPosition[] doLowerPositions(final PhysicalPosition position, int limit,
      @Nonnull AtomicOperation atomicOperation, boolean optimistic) throws IOException {
    final var collectionPositions =
        collectionPositionMap.lowerPositions(position.collectionPosition,
            atomicOperation, limit, optimistic);
    return convertToPhysicalPositions(collectionPositions);
  }

  @Override
  public PhysicalPosition[] floorPositions(final PhysicalPosition position, int limit,
      @Nonnull AtomicOperation atomicOperation)
      throws IOException {
    return executeOptimisticStorageRead(
        atomicOperation,
        () -> doFloorPositions(position, limit, atomicOperation,
            useOptimisticPositionScan(atomicOperation)),
        () -> doFloorPositions(position, limit, atomicOperation, false));
  }

  private PhysicalPosition[] doFloorPositions(final PhysicalPosition position, int limit,
      @Nonnull AtomicOperation atomicOperation, boolean optimistic) throws IOException {
    final var collectionPositions =
        collectionPositionMap.floorPositions(position.collectionPosition,
            atomicOperation, limit, optimistic);
    return convertToPhysicalPositions(collectionPositions);
  }

  @Override
  public RecordConflictStrategy getRecordConflictStrategy() {
    return recordConflictStrategy;
  }

  @Override
  public void setRecordConflictStrategy(final String stringValue) {
    acquireExclusiveLock();
    try {
      recordConflictStrategy =
          YouTrackDBEnginesManager.instance().getRecordConflictStrategy().getStrategy(stringValue);
    } finally {
      releaseExclusiveLock();
    }
  }

  /**
   * Shared initialization logic called by both {@link #configure} overloads. Validates the
   * collection name, optionally sets the record conflict strategy, registers per-collection
   * metrics, and stores the numeric collection ID.
   */
  private void init(final int id, final String name, final String conflictStrategy)
      throws IOException {
    FileUtils.checkValidName(name);

    if (conflictStrategy != null) {
      this.recordConflictStrategy =
          YouTrackDBEnginesManager.instance().getRecordConflictStrategy()
              .getStrategy(conflictStrategy);
    }

    final var metrics = YouTrackDBEnginesManager.instance().getMetricsRegistry();
    this.meters = new Meters(
        metrics.classMetric(CoreMetrics.RECORD_CREATE_RATE, storageName, name),
        metrics.classMetric(CoreMetrics.RECORD_READ_RATE, storageName, name),
        metrics.classMetric(CoreMetrics.RECORD_UPDATE_RATE, storageName, name),
        metrics.classMetric(CoreMetrics.RECORD_DELETE_RATE, storageName, name),
        metrics.classMetric(CoreMetrics.RECORD_CONFLICT_RATE, storageName, name));
    this.id = id;
  }

  @Override
  public void setCollectionName(final String newName) {
    acquireExclusiveLock();
    try {
      // Explicit identities keep canonical file names independent of the collection name.
      if (dataIdentity == null) {
        writeCache.renameFile(fileId, newName + getExtension());
      }
      collectionPositionMap.rename(newName);
      freeSpaceMap.rename(newName);
      dirtyPageBitSet.rename(newName);

      setName(newName);
    } catch (IOException e) {
      throw BaseException.wrapException(
          new PaginatedCollectionException(storageName, "Error during renaming of collection",
              this),
          e, storageName);
    } finally {
      releaseExclusiveLock();
    }
  }

  private static PhysicalPosition createPhysicalPosition(
      final byte recordType, final long collectionPosition, final long version) {
    final var physicalPosition = new PhysicalPosition();
    physicalPosition.recordType = recordType;
    physicalPosition.recordSize = -1;
    physicalPosition.collectionPosition = collectionPosition;
    physicalPosition.recordVersion = version;
    return physicalPosition;
  }

  /**
   * Reassembles a multi-chunk record into a single contiguous byte array by concatenating the
   * data portions of each chunk (stripping the trailing first-record flag and next-page pointer
   * from each). If the record fits in a single chunk, the original array is returned as-is.
   *
   * @param recordChunks list of raw chunk byte arrays in read order (head to tail)
   * @param contentSize  total data bytes across all chunks (excluding per-chunk overhead)
   * @return a single byte array containing the full entry (metadata + content)
   */
  private static byte[] convertRecordChunksToSingleChunk(
      final List<byte[]> recordChunks, final int contentSize) {
    final byte[] fullContent;
    if (recordChunks.size() == 1) {
      fullContent = recordChunks.getFirst();
    } else {
      fullContent = new byte[contentSize + LongSerializer.LONG_SIZE + ByteSerializer.BYTE_SIZE];
      var fullContentPosition = 0;
      for (final var recordChuck : recordChunks) {
        System.arraycopy(
            recordChuck,
            0,
            fullContent,
            fullContentPosition,
            recordChuck.length - LongSerializer.LONG_SIZE - ByteSerializer.BYTE_SIZE);
        fullContentPosition +=
            recordChuck.length - LongSerializer.LONG_SIZE - ByteSerializer.BYTE_SIZE;
      }
    }
    return fullContent;
  }

  /**
   * Packs a page index and a record position into a single {@code long} pointer.
   *
   * <pre>{@code
   * Bit layout of the packed pointer:
   *  63                 16  15              0
   *  +--------------------+-----------------+
   *  |    pageIndex       | recordPosition  |
   *  +--------------------+-----------------+
   * }</pre>
   *
   * @see #getPageIndex(long)
   * @see #getRecordPosition(long)
   */
  private static long createPagePointer(final long pageIndex, final int pagePosition) {
    return pageIndex << PAGE_INDEX_OFFSET | pagePosition;
  }

  /** Extracts the 16-bit record position from a packed page pointer. */
  private static int getRecordPosition(final long nextPagePointer) {
    return (int) (nextPagePointer & RECORD_POSITION_MASK);
  }

  /** Extracts the page index (bits 16..63) from a packed page pointer. */
  private static long getPageIndex(final long nextPagePointer) {
    return nextPagePointer >>> PAGE_INDEX_OFFSET;
  }

  /**
   * Allocates a new data page in the collection's data file and increments the file-size counter
   * stored on the state page (page 0).
   *
   * <p>The collection tracks its own "logical" file size in
   * {@link PaginatedCollectionStateV2#getFileSize()}. The per-component lock plus the state-page
   * write lock plus the monotonic logical fileSize bookkeeping below guarantee {@code fileSize + 1}
   * is at or above the in-progress allocation floor when {@link AtomicOperation#allocatePageForWrite}
   * is called, so its allocator-only contract is satisfied (it registers a fresh overlay for a
   * strictly-new pageIndex).
   *
   * <p>If a previous transaction crashed after physically extending the file but before bumping
   * the logical file-size counter, the physical file may carry an orphan past the logical end.
   * The allocator-only contract would throw {@link IllegalStateException} for such a target
   * rather than silently reuse it -- the structural fix moves the partial-replay-orphan recovery
   * hazard from silent reuse to a loud failure surface. End-to-end coverage of that recovery
   * flow lives in the integration regression test.
   *
   * @param atomicOperation the current atomic operation context
   * @return a {@link CacheEntry} for the newly allocated page (caller must close it)
   */
  private CacheEntry allocateNewPage(AtomicOperation atomicOperation) throws IOException {
    CacheEntry cacheEntry;
    try (final var stateCacheEntry =
        loadPageForWrite(atomicOperation, fileId, STATE_ENTRY_INDEX, true)) {
      final var collectionState = new PaginatedCollectionStateV2(stateCacheEntry);
      final var fileSize = collectionState.getFileSize();
      // Refuse before allocation or logical growth. The enclosing atomic operation rolls back
      // any earlier record chunks and position bookings.
      if (fileSize >= FreeSpaceMap.MAX_DATA_PAGE_INDEX) {
        throw new CollectionSizeLimitException(storageName, this, FreeSpaceMap.MAX_DATA_PAGE_INDEX);
      }

      // Per-component lock + state-page write lock + monotonic logical fileSize
      // bookkeeping keep fileSize + 1 at or above the in-progress allocation
      // floor, satisfying allocatePageForWrite's allocator-only contract: the
      // call registers a fresh overlay and throws IllegalStateException if the
      // target is below the floor (partial-replay-orphan recovery: physical
      // extent ahead of logical fileSize after a crash now surfaces as a hard
      // failure rather than silent reuse).
      cacheEntry = allocatePageForWrite(atomicOperation, fileId, fileSize + 1);

      collectionState.setFileSize(fileSize + 1);
    }
    return cacheEntry;
  }

  boolean hasPositionMapRoot(final AtomicOperation operation) {
    if (rootsPresent) {
      return true;
    }
    if (isExclusiveOwner()) {
      // This thread owns the writer lock. The answer is exact without a retry.
      return hasPositionMapRootAsLockOwner(operation);
    }
    if (operation.getOptimisticReadScope().isAttemptActive()) {
      if (rootExtent(operation, collectionPositionMap.getFileId()) == 0) {
        return false;
      }
      // Memory may expose another operation's new pages before commit. Retry
      // with the collection lock before using positive extents for discovery.
      throw OptimisticReadFailedException.INSTANCE;
    }
    acquireSharedLock();
    try {
      return (discoverRootsAsReader(operation) & MAP_ROOT) != 0;
    } finally {
      releaseSharedLock();
    }
  }

  private long rootExtent(final AtomicOperation operation, final long id) {
    return physicalSize(operation, id, PhysicalReadIntent.DEFENSIVE_PRESENCE);
  }

  // Serialize discovery among pinned readers. The shared lock excludes every thread
  // that owns the writer lock. Each operation that changed a root has ended.
  private synchronized int discoverRootsAsReader(final AtomicOperation operation) {
    assert isSharedOwner() && !isExclusiveOwner();
    if (rootsPresent) {
      return ALL_ROOTS;
    }
    return probeRoots(operation, false, true);
  }

  // Answers for an operation on the thread that owns the writer lock. Another
  // operation on this thread can still hold uncommitted roots.
  // While the root creator is live, another operation on its thread can repeat one map size read.
  // That cost ends when the root creator ends.
  private boolean hasPositionMapRootAsLockOwner(final AtomicOperation operation) {
    final var view = rootView(operation);
    if (view != null && (view.known & MAP_ROOT) != 0) {
      return true;
    }
    if (!hasRootWriter()) {
      return (probeRoots(operation, false, true) & MAP_ROOT) != 0;
    }
    // Do not publish. Answer from the view of this operation and remember the answer.
    if (rootExtent(operation, collectionPositionMap.getFileId()) == 0) {
      return false;
    }
    (view != null ? view : addRootView(operation)).known |= MAP_ROOT;
    return true;
  }

  // Reads the root extents in the view of the operation. A caller may publish only
  // if no operation can hold an uncommitted root.
  private int probeRoots(
      final AtomicOperation operation, final boolean allFiles, final boolean publish) {
    assert isSharedOwner() || isExclusiveOwner();
    final long mapPages = rootExtent(operation, collectionPositionMap.getFileId());
    if (mapPages == 0 && !allFiles) {
      return 0;
    }

    final long dataPages = rootExtent(operation, fileId);
    final long fsmPages = rootExtent(operation, freeSpaceMap.getFileId());
    final long dirtyPages = rootExtent(operation, dirtyPageBitSet.getFileId());
    final int present = (mapPages > 0 ? MAP_ROOT : 0)
        | (dataPages > 0 ? DATA_ROOT : 0)
        | (fsmPages > 0 ? FREE_SPACE_ROOT : 0)
        | (dirtyPages > 0 ? DIRTY_BITS_ROOT : 0);
    if (publish && present == ALL_ROOTS) {
      // No listed operation holds an uncommitted root. The shared fact replaces
      // all private knowledge.
      rootViews = null;
      rootsPresent = true;
    }
    return present;
  }

  // Drops the entries of ended operations. Returns the entry of this operation or null.
  private RootView rootView(final AtomicOperation operation) {
    assert isExclusiveOwner();
    final var views = rootViews;
    if (views == null) {
      return null;
    }
    final long threadId = Thread.currentThread().threadId();
    final var lockName = getLockName();
    RootView found = null;
    for (int i = views.size() - 1; i >= 0; i--) {
      final var view = views.get(i);
      final var owner = view.get();
      if (owner == operation) {
        found = view;
      } else if (owner == null
          // Another thread owned the writer lock. That operation released the lock.
          || view.threadId != threadId
          // An operation drops its lock bookkeeping after commit or rollback.
          || owner.lockedObjectMode(lockName) == null) {
        views.remove(i);
      }
    }
    if (views.isEmpty()) {
      rootViews = null;
    }
    return found;
  }

  private RootView addRootView(final AtomicOperation operation) {
    final var view = new RootView(operation);
    if (rootViews == null) {
      rootViews = new ArrayList<>(1);
    }
    rootViews.add(view);
    return view;
  }

  // Call rootView first. It drops the entries of ended operations.
  private boolean hasRootWriter() {
    final var views = rootViews;
    if (views != null) {
      for (final var view : views) {
        if (view.writer) {
          return true;
        }
      }
    }
    return false;
  }

  private boolean knowsAllRoots(final AtomicOperation operation) {
    final var view = rootView(operation);
    return view != null && view.known == ALL_ROOTS;
  }

  // Record the writer before it can expose the new root through an extent query.
  void markRootAllocation(final AtomicOperation operation) {
    var view = rootView(operation);
    if (view == null) {
      view = addRootView(operation);
    }
    view.writer = true;
  }

  // Called under the writer lock when the file binding changes. The private
  // knowledge of every operation describes the previous binding.
  private void resetRootKnowledge(@Nullable final AtomicOperation bindingWriter) {
    assert isExclusiveOwner();
    rootsPresent = false;
    if (bindingWriter != null) {
      markRootAllocation(bindingWriter);
    }
    final var views = rootViews;
    if (views != null) {
      for (final var view : views) {
        view.known = 0;
      }
    }
  }

  /** Called under the collection writer lock before creating a position or record. */
  private void ensureRoots(final AtomicOperation operation) throws IOException {
    if (rootsPresent) {
      return;
    }
    var view = rootView(operation);
    if (view != null && view.known == ALL_ROOTS) {
      return;
    }
    final int present = probeRoots(operation, true, !hasRootWriter());
    if (rootsPresent) {
      return;
    }
    if (view == null) {
      view = addRootView(operation);
    }
    if (present != ALL_ROOTS) {
      // Record the writer before the first allocation.
      view.writer = true;
      if ((present & DATA_ROOT) == 0) {
        try (final var entry = allocatePageForWrite(operation, fileId, STATE_ENTRY_INDEX)) {
          final var state = new PaginatedCollectionStateV2(entry);
          state.setFileSize(0);
          state.setApproximateRecordsCount(0);
        }
      }
      if ((present & MAP_ROOT) == 0) {
        collectionPositionMap.initRoot(operation);
      }
      if ((present & FREE_SPACE_ROOT) == 0) {
        freeSpaceMap.initRoot(operation);
      }
      if ((present & DIRTY_BITS_ROOT) == 0) {
        dirtyPageBitSet.initRoot(operation);
      }
    }
    // Only this operation may use the knowledge. It is never copied to rootsPresent.
    view.known = ALL_ROOTS;
  }

  private static PhysicalPosition[] convertToPhysicalPositions(final long[] collectionPositions) {
    final var positions = new PhysicalPosition[collectionPositions.length];

    for (var i = 0; i < collectionPositions.length; i++) {
      final var physicalPosition = new PhysicalPosition();
      physicalPosition.collectionPosition = collectionPositions[i];
      positions[i] = physicalPosition;
    }

    return positions;
  }

  @Override
  public RECORD_STATUS getRecordStatus(final long collectionPosition,
      @Nonnull AtomicOperation atomicOperation) throws IOException {
    return executeOptimisticStorageRead(
        atomicOperation,
        () -> {
          requireActiveForOptimisticLookup(atomicOperation);
          return toRecordStatus(
              collectionPositionMap.getWithStatusOptimistic(collectionPosition, atomicOperation)
                  .status());
        },
        () -> doGetRecordStatus(collectionPosition, atomicOperation));
  }

  private static void requireActiveForOptimisticLookup(AtomicOperation atomicOperation) {
    if (!atomicOperation.isActive()) {
      // Let the pinned lookup decide whether it needs to use the operation.
      throw OptimisticReadFailedException.INSTANCE;
    }
  }

  private RECORD_STATUS doGetRecordStatus(long collectionPosition,
      @Nonnull AtomicOperation atomicOperation) throws IOException {
    return toRecordStatus(collectionPositionMap.getStatus(collectionPosition, atomicOperation));
  }

  private RECORD_STATUS toRecordStatus(byte status) {
    return switch (status) {
      case CollectionPositionMapBucket.NOT_EXISTENT -> RECORD_STATUS.NOT_EXISTENT;
      case CollectionPositionMapBucket.ALLOCATED -> RECORD_STATUS.ALLOCATED;
      case CollectionPositionMapBucket.FILLED -> RECORD_STATUS.PRESENT;
      case CollectionPositionMapBucket.REMOVED -> RECORD_STATUS.REMOVED;
      default -> throw new IllegalStateException(
          "Invalid record status : " + status + " for collection " + getName());
    };
  }

  /// Verifies that the version stored in the position map matches the version stored on the data
  /// page. Must only be called within {@code assert} statements.
  @SuppressWarnings("SameReturnValue")
  private static boolean assertVersionConsistency(
      long positionMapVersion, long pageVersion) {
    if (positionMapVersion != pageVersion) {
      throw new AssertionError(
          "Version mismatch: positionMap=" + positionMapVersion
              + " page=" + pageVersion);
    }
    return true;
  }

  /// Verifies that the collection position stored in the serialized record matches the expected
  /// collection position. Must only be called within {@code assert} statements.
  @SuppressWarnings("SameReturnValue")
  private static boolean assertPositionConsistency(
      long expectedPosition, long storedPosition) {
    if (expectedPosition != storedPosition) {
      throw new AssertionError(
          "Collection position mismatch: expected=" + expectedPosition
              + " stored=" + storedPosition);
    }
    return true;
  }

  /// Safely narrows a {@code long} record version to {@code int}. Throws if the value does not fit,
  /// preventing silent truncation during the transition period before the rest of the codebase
  /// migrates from {@code int} to {@code long} versions.
  private static int versionToInt(long version) {
    if ((int) version != version) {
      throw new IllegalStateException(
          "Record version " + version + " exceeds int range");
    }
    return (int) version;
  }

  @Override
  public void acquireAtomicExclusiveLock(@Nonnull AtomicOperation atomicOperation) {
    atomicOperationsManager.acquireExclusiveLockTillOperationComplete(atomicOperation, this);
  }

  @Override
  public String toString() {
    return "disk collection: " + getName();
  }

  @Nullable @Override
  public CollectionBrowsePage nextPage(
      long prevPagePosition,
      final boolean forwards,
      @Nonnull AtomicOperation atomicOperation) throws IOException {
    final long effectivePrevPagePosition = prevPagePosition < 0 ? -1 : prevPagePosition;
    return executeOptimisticStorageRead(
        atomicOperation,
        () -> doNextPage(effectivePrevPagePosition, forwards, atomicOperation,
            useOptimisticPositionScan(atomicOperation)),
        () -> doNextPage(effectivePrevPagePosition, forwards, atomicOperation, false));
  }

  private boolean useOptimisticPositionScan(AtomicOperation operation) {
    if (!readCache.supportsOptimisticReads()) {
      return false;
    }
    requireActiveForOptimisticLookup(operation);
    return true;
  }

  @Nullable private CollectionBrowsePage doNextPage(
      long effectivePrevPagePosition,
      boolean forwards,
      @Nonnull AtomicOperation atomicOperation,
      boolean optimistic) throws IOException {
    // The map validates the copied batch before its pointers can select data pages.
    final var nextPositions = forwards ? collectionPositionMap.higherPositionsEntries(
        effectivePrevPagePosition, atomicOperation, optimistic)
        : collectionPositionMap.lowerPositionsEntriesReversed(
            effectivePrevPagePosition, atomicOperation, optimistic);

    if (nextPositions.length > 0) {
      var snapshot = atomicOperation.getAtomicOperationsSnapshot();
      var operationTs = atomicOperation.getCommitTsUnsafe();

      final List<CollectionBrowseEntry> next = new ArrayList<>(nextPositions.length);
      for (final var pos : nextPositions) {
        // Check visibility before doing the expensive page read.
        // The position map is shared across transactions, so it may contain
        // entries for records inserted by concurrent transactions that are
        // not yet visible to this snapshot.
        if (isRecordVersionVisible(pos.getRecordVersion(), operationTs, snapshot)) {
          final var buff =
              internalReadRecord(
                  pos.getPosition(), pos.getPage(), pos.getOffset(),
                  pos.getRecordVersion(), atomicOperation);
          next.add(new CollectionBrowseEntry(pos.getPosition(), buff));
        } else {
          // Record version not visible — check for a historical version
          // (e.g., the record was updated by a concurrent transaction and
          // the old version is still visible to this snapshot).
          var historicalEntry = findHistoricalPositionEntry(
              pos.getPosition(), operationTs, snapshot, atomicOperation);
          if (historicalEntry != null) {
            final var buff = readRecordFromHistoricalEntry(
                pos.getPosition(),
                historicalEntry.getPageIndex(),
                historicalEntry.getRecordPosition(),
                historicalEntry.getRecordVersion(),
                atomicOperation);
            next.add(new CollectionBrowseEntry(pos.getPosition(), buff));
          }
          // else: record was inserted by a concurrent transaction and has no
          // historical version visible to this snapshot — skip it.
        }
      }

      if (next.isEmpty()) {
        return null;
      }
      return new CollectionBrowsePage(next);
    } else {
      return null;
    }
  }

  @Override
  public Meters meters() {
    return meters;
  }

}
