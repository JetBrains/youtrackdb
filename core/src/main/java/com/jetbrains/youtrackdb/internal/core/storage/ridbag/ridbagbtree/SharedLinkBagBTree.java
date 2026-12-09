package com.jetbrains.youtrackdb.internal.core.storage.ridbag.ridbagbtree;

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.common.function.TxConsumer;
import com.jetbrains.youtrackdb.internal.common.function.TxFunction;
import com.jetbrains.youtrackdb.internal.common.log.LogManager;
import com.jetbrains.youtrackdb.internal.common.util.RawPair;
import com.jetbrains.youtrackdb.internal.core.exception.BaseException;
import com.jetbrains.youtrackdb.internal.core.exception.StorageException;
import com.jetbrains.youtrackdb.internal.core.serialization.serializer.binary.BinarySerializerFactory;
import com.jetbrains.youtrackdb.internal.core.storage.cache.AbstractWriteCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.CacheEntry;
import com.jetbrains.youtrackdb.internal.core.storage.cache.OptimisticReadFailedException;
import com.jetbrains.youtrackdb.internal.core.storage.cache.PageView;
import com.jetbrains.youtrackdb.internal.core.storage.cache.ReadCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.WriteCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.WOWCache;
import com.jetbrains.youtrackdb.internal.core.storage.disk.DiskStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileIdentity;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileNames;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileRole;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsTable.AtomicOperationsSnapshot;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.base.DurablePage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.base.StorageComponent;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntList;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Spliterator;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import java.util.zip.CRC32;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;

public final class SharedLinkBagBTree extends StorageComponent {

  private static final int MAX_PATH_LENGTH =
      GlobalConfiguration.BTREE_MAX_DEPTH.getValueAsInteger();

  private static final int ENTRY_POINT_INDEX = 0;
  private static final int ROOT_INDEX = 1;
  static final int CURSOR_BATCH_SIZE = 10;

  // Share the budget between seek and scan. Eight pages fit the scope's initial capacity.
  private static final int FORWARD_CURSOR_PAGE_LIMIT = 8;
  // Bucket header: free pointer, size, leaf flag, and two sibling pointers.
  private static final int CURSOR_BUCKET_HEADER_SIZE =
      DurablePage.NEXT_FREE_POSITION + 2 * Integer.BYTES + 1 + 2 * Long.BYTES;

  // The disk cache keeps these two stamp values private.
  private static final long MAGIC_NUMBER_WITHOUT_CHECKSUM = 0xEF30BCAFL;
  private static final long MAGIC_NUMBER_WITHOUT_CHECKSUM_ENCRYPTED = 0x2L;
  private static final long ENCRYPTED_MAGIC_MASK = 0xffL;

  private volatile long fileId;
  private volatile boolean pagesInitialized;
  // An admitted writer can use its own pages without publishing the shared fact.
  private long initializingCommitTs = -1;
  // A failed first write can leave operation-local pages that readers must not use.
  private long failedInitializationCommitTs = -1;
  private final BinarySerializerFactory serializerFactory;
  private final @Nullable PageFileIdentity identity;

  public SharedLinkBagBTree(final AbstractStorage storage, final String name,
      final String fileExtension) {
    this(storage, name, fileExtension, null);
  }

  /** Prepares an explicitly owned tree without changing name-based callers. */
  public SharedLinkBagBTree(AbstractStorage storage, String name, String fileExtension,
      @Nullable PageFileIdentity identity) {
    super(storage, name, fileExtension,
        identity == null ? name + fileExtension : PageFileNames.layout28(identity), true);
    validateIdentity(storage, fileExtension, identity, PageFileRole.LINK_BAG_TREE);
    this.identity = identity;
    this.serializerFactory = storage.getComponentsFactory().binarySerializerFactory;
  }

  @Override
  public long getFileId() {
    return fileId;
  }

  public void create(final AtomicOperation atomicOperation) {
    executeInsideComponentOperation(
        atomicOperation,
        (operation) -> {
          acquireExclusiveLock();
          try {
            rejectFailedInitialization(operation);
            final var fileName =
                identity == null ? getFullName() : PageFileNames.layout28(identity);
            final var initialize = !(storage instanceof DiskStorage)
                || writeCache.registeredFileId(fileName) != null;
            fileId = addFile(operation, getFullName(), identity);
            clearPageKnowledge();
            if (initialize) {
              initializePages(operation);
            }
          } finally {
            releaseExclusiveLock();
          }
        });
  }

  private void initializePages(AtomicOperation operation) throws IOException {
    try {
      try (var entry = allocatePageForWrite(operation, fileId, ENTRY_POINT_INDEX)) {
        new EntryPoint(entry).init();
      }
      try (var entry = allocatePageForWrite(operation, fileId, ROOT_INDEX)) {
        new Bucket(entry).init(true);
      }
      initializingCommitTs = operation.getCommitTsUnsafe();
    } catch (IOException | RuntimeException | Error failure) {
      failInitialization(operation);
      throw failure;
    }
  }

  // Track initialization per call so a later write in the same operation cannot claim it.
  private final class FirstWrite {
    private boolean initializedHere;

    void initialize(AtomicOperation operation) throws IOException {
      initializePages(operation);
      initializedHere = true;
    }

    void rollBackOnFailure(AtomicOperation operation) {
      if (initializedHere) {
        failInitialization(operation);
      }
    }
  }

  private void failInitialization(AtomicOperation operation) {
    failedInitializationCommitTs = operation.getCommitTsUnsafe();
    operation.rollbackInProgress();
  }

  private void rejectFailedInitialization(AtomicOperation operation) {
    if (failedInitializationCommitTs != -1
        && failedInitializationCommitTs == operation.getCommitTsUnsafe()) {
      throw new StorageException(storage.getName(),
          "Link bag tree initialization failed. The operation must roll back.");
    }
  }

  /** Clears transient knowledge when the manager discards this handle or recovery removes its pages. */
  public void clearPageKnowledge() {
    pagesInitialized = false;
    initializingCommitTs = -1;
  }

  private boolean hasPages(AtomicOperation operation) {
    if (pagesInitialized) {
      return true;
    }
    if (isExclusiveOwner()) {
      return hasPagesLocked(operation);
    }
    acquireSharedLock();
    try {
      return hasPagesLocked(operation);
    } finally {
      releaseSharedLock();
    }
  }

  private boolean hasPagesLocked(AtomicOperation operation) {
    if (pagesInitialized) {
      return true;
    }
    rejectFailedInitialization(operation);
    return (initializingCommitTs != -1 && initializingCommitTs == operation.getCommitTsUnsafe())
        || discoverCommittedPages(operation);
  }

  // The component lock excludes the writer. Serialize discovery among shared readers.
  private synchronized boolean discoverCommittedPages(AtomicOperation operation) {
    if (pagesInitialized) {
      return true;
    }
    if (physicalSize(operation, fileId, PhysicalReadIntent.DEFENSIVE_PRESENCE) <= 0) {
      return false;
    }
    // A local metadata page can belong to an initialization that has not committed.
    if (!operation.hasChangesForPage(fileId, ENTRY_POINT_INDEX)) {
      pagesInitialized = true;
    }
    return true;
  }

  public void load(AtomicOperation atomicOperation) {
    acquireExclusiveLock();
    try {
      fileId = openFile(atomicOperation, getFullName(), identity);
      clearPageKnowledge();
    } catch (final IOException e) {
      throw BaseException.wrapException(
          new StorageException(storage.getName(),
              "Exception during loading of rid bag " + getFullName()),
          e, storage.getName());
    } finally {
      releaseExclusiveLock();
    }
  }

  public void delete(final AtomicOperation atomicOperation) {
    executeInsideComponentOperation(
        atomicOperation,
        operation -> {
          acquireExclusiveLock();
          try {
            deleteFile(atomicOperation, fileId, identity);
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
    rejectFailedInitialization(atomicOperation);
    try (final var entryPointCacheEntry =
        loadPageForRead(atomicOperation, fileId, ENTRY_POINT_INDEX)) {
      final var entryPoint = new EntryPoint(entryPointCacheEntry);
      return entryPoint.getPagesSize();
    }
  }

  @Override
  protected boolean truncateUninitializedFile(AtomicOperation operation, ReadCache readCache,
      WriteCache writeCache, long physicalPages) throws IOException {
    if (!(storage instanceof DiskStorage) || physicalPages <= ENTRY_POINT_INDEX
        || !isBlankPage(operation, ENTRY_POINT_INDEX)
        || (physicalPages > ROOT_INDEX && !isBlankPage(operation, ROOT_INDEX))) {
      return false;
    }

    // An interrupted first write can allocate pages beyond the root. Drop the entire extent.
    // The reads above release their pins before the cache evicts the removed pages.
    try {
      readCache.shrinkFile(fileId, 0, writeCache);
    } finally {
      // The reported file size can change even when shrinking throws.
      clearPageKnowledge();
    }
    LogManager.instance().warn(this, "Removed %d pages from uninitialized link bag tree '%s'.",
        physicalPages, getFullName());
    return true;
  }

  private boolean isBlankPage(AtomicOperation operation, int index) throws IOException {
    try (var entry = loadPageForRead(operation, fileId, index)) {
      if (entry == null) {
        throw new IOException("Could not read page " + index + " of " + getFullName());
      }
      var bytes = entry.getCachePointer().getBuffer();
      long magic = bytes.getLong(DurablePage.MAGIC_NUMBER_OFFSET);
      if (magic == 0) {
        // The open path still has status CLOSED here. Restore runs with status OPEN.
        return storage.getStatus() == AbstractStorage.STATUS.CLOSED && allZero(bytes, 0);
      }

      // Verified encrypted pages already have decoded bytes here.
      // The Off and Store modes return encoded bytes for encrypted storage, so this test
      // keeps the file.
      var lsn = DurablePage.getLogSequenceNumberFromPage(bytes);
      if (lsn.getSegment() != -1 || lsn.getPosition() != -1
          || !allZero(bytes, DurablePage.NEXT_FREE_POSITION)) {
        return false;
      }

      // A page read can return damaged bytes. Check the stamp as well as the empty content.
      long encryptedMagic = magic & ENCRYPTED_MAGIC_MASK;
      boolean hasUpdateCounter = (magic & ~ENCRYPTED_MAGIC_MASK) != 0;
      if (magic == MAGIC_NUMBER_WITHOUT_CHECKSUM
          || (hasUpdateCounter && encryptedMagic == MAGIC_NUMBER_WITHOUT_CHECKSUM_ENCRYPTED)) {
        return bytes.getInt(WOWCache.CHECKSUM_OFFSET) == 0;
      }
      if (magic == WOWCache.MAGIC_NUMBER_WITH_CHECKSUM
          || (hasUpdateCounter
              && encryptedMagic == WOWCache.MAGIC_NUMBER_WITH_CHECKSUM_ENCRYPTED)) {
        var crc = new CRC32();
        // Read a duplicate so the checksum does not change the pinned buffer's position.
        crc.update(bytes.duplicate().position(DurablePage.WAL_SEGMENT_OFFSET));
        return (int) crc.getValue() == bytes.getInt(WOWCache.CHECKSUM_OFFSET);
      }
      return false;
    }
  }

  private static boolean allZero(ByteBuffer bytes, int from) {
    for (int i = from; i < bytes.capacity(); i++) {
      if (bytes.get(i) != 0) {
        return false;
      }
    }
    return true;
  }

  public long getRidBagIdCounter(AtomicOperation atomicOperation) {
    return calculateInsideComponentOperation(
        atomicOperation,
        operation -> {
          if (!hasPagesLocked(operation)) {
            return 0L;
          }
          try (var entryPointCacheEntry =
              loadPageForRead(operation, fileId, ENTRY_POINT_INDEX)) {
            return new EntryPoint(entryPointCacheEntry).getRidBagIdCounter();
          }
        });
  }

  public void updateRidBagIdCounter(AtomicOperation atomicOperation, long counter) {
    final var firstWrite = new FirstWrite();
    final TxConsumer update = operation -> {
      if (!hasPagesLocked(operation)) {
        if (counter <= 0) {
          return;
        }
        firstWrite.initialize(operation);
      }
      try (var entryPointCacheEntry =
          loadPageForWrite(operation, fileId, ENTRY_POINT_INDEX, true)) {
        var entryPoint = new EntryPoint(entryPointCacheEntry);
        if (entryPoint.getRidBagIdCounter() < counter) {
          entryPoint.setRidBagIdCounter(counter);
        }
      }
    };
    try {
      executeInsideComponentOperation(atomicOperation, update);
    } catch (RuntimeException | Error failure) {
      firstWrite.rollBackOnFailure(atomicOperation);
      throw failure;
    }
  }

  @Override
  protected String getComponentTypeName() {
    return "SharedLinkBagBTree";
  }

  @Override
  protected String getLogicalCountFieldName() {
    // EP wrapper class ridbagbtree.EntryPoint stores the highest occupied data-page
    // index as pagesSize. Initialization seeds it at 1 (root + EP).
    return "pagesSize";
  }

  /**
   * Finds the current (single) B-tree entry for a logical edge identified by
   * the 3-tuple {@code (ridBagId, targetCollection, targetPosition)}, regardless
   * of its timestamp.
   *
   * <p>Since {@code ts} is the last comparison component in {@link EdgeKey}, a
   * prefix range search with {@code Long.MIN_VALUE} as the timestamp positions
   * us at or just before any entry with matching 3-tuple prefix. The
   * single-version invariant guarantees at most one B-tree entry per logical
   * edge, so checking the entry at the insertion point (and the right sibling's
   * first entry when the insertion point falls at the end of the bucket) is
   * sufficient.
   *
   * @return the current entry (key + value), or {@code null} if no entry exists
   *     for this logical edge
   */
  @Nullable public RawPair<EdgeKey, LinkBagValue> findCurrentEntry(
      final AtomicOperation atomicOperation,
      final long ridBagId,
      final int targetCollection,
      final long targetPosition) {
    try {
      if (!hasPages(atomicOperation)) {
        return null;
      }
      // Belt-and-braces hardening (YTDB-1178): a validated optimistic NULL is re-checked
      // once via the pinned path — the false-null is exactly the failure mode of the
      // historical mixed-apply-state race, and upstream LinkBag.remove turns it into
      // LinksConsistencyException while LinkBag.add silently overwrites the counter.
      return executeOptimisticStorageReadWithNullRecheck(
          atomicOperation,
          () -> findCurrentEntryOptimistic(
              atomicOperation, ridBagId, targetCollection, targetPosition),
          () -> findCurrentEntryInternal(atomicOperation, ridBagId, targetCollection,
              targetPosition),
          Objects::isNull,
          () -> lookupDescription(ridBagId, targetCollection, targetPosition));
    } catch (final IOException e) {
      throw BaseException.wrapException(
          new StorageException(storage.getName(),
              "Error during prefix lookup in rid bag btree [" + getName() + "]"),
          e, storage.getName());
    }
  }

  /**
   * Key coordinates for the null-recheck disagreement report.
   */
  private String lookupDescription(
      final long ridBagId, final int targetCollection, final long targetPosition) {
    return "ridBagId=" + ridBagId + ", targetCollection=" + targetCollection
        + ", targetPosition=" + targetPosition;
  }

  /**
   * Internal prefix lookup — callable inside both read operations and write
   * operations (when the exclusive lock is already held). See
   * {@link #findCurrentEntry} for the algorithm description.
   */
  @Nullable private RawPair<EdgeKey, LinkBagValue> findCurrentEntryInternal(
      final AtomicOperation atomicOperation,
      final long ridBagId,
      final int targetCollection,
      final long targetPosition) throws IOException {
    final var searchKey =
        new EdgeKey(ridBagId, targetCollection, targetPosition, Long.MIN_VALUE);
    final var result = findBucket(searchKey, atomicOperation);

    final int candidateIndex;
    if (result.getItemIndex() >= 0) {
      candidateIndex = result.getItemIndex();
    } else {
      candidateIndex = -result.getItemIndex() - 1;
    }

    try (final var cacheEntry =
        loadPageForRead(atomicOperation, fileId, result.getPageIndex())) {
      final var bucket = new Bucket(cacheEntry);

      if (candidateIndex < bucket.size()) {
        return checkEntryPrefix(
            bucket, candidateIndex, ridBagId, targetCollection, targetPosition);
      }

      // Insertion point is at the end of this bucket. The matching entry
      // may be the first entry on the right sibling page (can happen when
      // a bucket split placed the separator between Long.MIN_VALUE and the
      // actual ts). One hop is sufficient because the single-version
      // invariant guarantees at most one entry per 3-tuple prefix, and
      // findBucket lands us in the correct neighborhood.
      final long rightSibling = bucket.getRightSibling();
      if (rightSibling < 0) {
        return null;
      }

      try (final var siblingCacheEntry =
          loadPageForRead(atomicOperation, fileId, rightSibling)) {
        final var siblingBucket = new Bucket(siblingCacheEntry);
        // Empty leaf buckets should not exist in a well-formed B-tree
        // (only transiently during splits). This is a safety net.
        if (siblingBucket.isEmpty()) {
          return null;
        }
        return checkEntryPrefix(
            siblingBucket, 0, ridBagId, targetCollection, targetPosition);
      }
    }
  }

  /**
   * Optimistic path for findCurrentEntry: traverses the B-tree using
   * loadPageOptimistic() with per-level stamp validation, then performs the
   * prefix match on the leaf (including right-sibling hop if needed).
   */
  @Nullable private RawPair<EdgeKey, LinkBagValue> findCurrentEntryOptimistic(
      final AtomicOperation atomicOperation,
      final long ridBagId,
      final int targetCollection,
      final long targetPosition) {
    final var scope = atomicOperation.getOptimisticReadScope();
    final var searchKey =
        new EdgeKey(ridBagId, targetCollection, targetPosition, Long.MIN_VALUE);
    var pageIndex = (long) ROOT_INDEX;

    var depth = 0;
    while (true) {
      depth++;
      if (depth > MAX_PATH_LENGTH) {
        throw OptimisticReadFailedException.INSTANCE;
      }

      final var pageView = loadPageOptimistic(atomicOperation, fileId, pageIndex);
      final var bucket = new Bucket(pageView);
      final var index = bucket.find(searchKey, serializerFactory);

      if (bucket.isLeaf()) {
        final int candidateIndex = index >= 0 ? index : -index - 1;

        if (candidateIndex < bucket.size()) {
          return checkEntryPrefix(
              bucket, candidateIndex, ridBagId, targetCollection, targetPosition);
        }

        // Candidate is past the end of this leaf — check right sibling.
        final long rightSibling = bucket.getRightSibling();
        // Validate before following the sibling pointer.
        scope.validateLastOrThrow();

        if (rightSibling < 0) {
          return null;
        }

        final var siblingView =
            loadPageOptimistic(atomicOperation, fileId, rightSibling);
        final var siblingBucket = new Bucket(siblingView);
        if (siblingBucket.isEmpty()) {
          return null;
        }
        return checkEntryPrefix(
            siblingBucket, 0, ridBagId, targetCollection, targetPosition);
      }

      // Internal node — follow child pointer.
      if (index >= 0) {
        pageIndex = bucket.getRight(index);
      } else {
        final var insertionIndex = -index - 1;
        if (insertionIndex >= bucket.size()) {
          pageIndex = bucket.getRight(insertionIndex - 1);
        } else {
          pageIndex = bucket.getLeft(insertionIndex);
        }
      }
      scope.validateLastOrThrow();
    }
  }

  /**
   * Checks whether the entry at {@code index} in the given bucket matches the
   * 3-tuple prefix. Returns the key-value pair if it matches, {@code null}
   * otherwise.
   */
  @Nullable private RawPair<EdgeKey, LinkBagValue> checkEntryPrefix(
      final Bucket bucket,
      final int index,
      final long ridBagId,
      final int targetCollection,
      final long targetPosition) {
    final var entry = bucket.getEntry(index, serializerFactory);
    final var key = entry.getKey();
    if (key.ridBagId == ridBagId
        && key.targetCollection == targetCollection
        && key.targetPosition == targetPosition) {
      return new RawPair<>(key, entry.getValue());
    }
    return null;
  }

  /**
   * Returns {@code true} if the given edge version is visible to the current
   * transaction. Applies the self-read shortcut (version == currentOperationTs)
   * before checking the snapshot, matching the pattern in
   * PaginatedCollectionV2.isRecordVersionVisible().
   */
  static boolean isEdgeVersionVisible(long version, long currentOperationTs,
      @Nonnull AtomicOperationsSnapshot snapshot) {
    if (version == currentOperationTs) {
      return true;
    }
    return snapshot.isEntryVisible(version);
  }

  /**
   * Given a B-tree entry, checks its visibility for the current transaction:
   * <ul>
   *   <li>Visible and not tombstone → returns the entry</li>
   *   <li>Visible and tombstone → returns null (edge deleted)</li>
   *   <li>Not visible → searches the snapshot index for the newest visible
   *       non-tombstone version, returns it or null</li>
   * </ul>
   *
   * @return visible entry as (EdgeKey, LinkBagValue), or null if no visible
   *     non-tombstone version exists
   */
  @Nullable RawPair<EdgeKey, LinkBagValue> resolveVisibleEntry(
      final EdgeKey bTreeKey,
      final LinkBagValue bTreeValue,
      final AtomicOperation atomicOp) {
    assert atomicOp != null : "resolveVisibleEntry requires a non-null atomicOperation";
    final long currentOperationTs = atomicOp.getCommitTsUnsafe();
    final var snapshot = atomicOp.getAtomicOperationsSnapshot();

    if (isEdgeVersionVisible(bTreeKey.ts, currentOperationTs, snapshot)) {
      // Visible — return if live, null if tombstone
      if (bTreeValue.tombstone()) {
        return null;
      }
      return new RawPair<>(bTreeKey, bTreeValue);
    }

    // Not visible — fall back to snapshot index for a visible version
    return findVisibleSnapshotEntry(
        bTreeKey.ridBagId, bTreeKey.targetCollection, bTreeKey.targetPosition,
        currentOperationTs, snapshot, atomicOp);
  }

  /**
   * Searches the edge snapshot index for the newest visible version of the
   * logical edge identified by (ridBagId, targetCollection, targetPosition).
   * Iterates entries in descending version order (newest first). If the newest
   * visible version is a tombstone, returns null (edge is deleted from the
   * reader's perspective). If it is a live entry, returns it. If no visible
   * version exists, returns null.
   */
  @Nullable private RawPair<EdgeKey, LinkBagValue> findVisibleSnapshotEntry(
      final long ridBagId,
      final int targetCollection,
      final long targetPosition,
      final long currentOperationTs,
      final AtomicOperationsSnapshot snapshot,
      final AtomicOperation atomicOp) {
    final int linkBagFileId = AbstractWriteCache.extractFileId(getFileId());
    assert linkBagFileId > 0 : "linkBagFileId must be positive, got " + linkBagFileId;

    // Range: all versions of this logical edge (from MIN to MAX)
    final var lowerKey = new EdgeSnapshotKey(
        linkBagFileId, ridBagId, targetCollection, targetPosition, Long.MIN_VALUE);
    final var upperKey = new EdgeSnapshotKey(
        linkBagFileId, ridBagId, targetCollection, targetPosition, Long.MAX_VALUE);

    for (Map.Entry<EdgeSnapshotKey, LinkBagValue> entry : atomicOp
        .edgeSnapshotSubMapDescending(lowerKey, upperKey)) {
      final long version = entry.getKey().version();
      if (isEdgeVersionVisible(version, currentOperationTs, snapshot)) {
        if (entry.getValue().tombstone()) {
          // Newest visible version is a tombstone — edge is deleted
          return null;
        }
        // Reconstruct an EdgeKey with the snapshot version's ts
        final var edgeKey = new EdgeKey(
            ridBagId, targetCollection, targetPosition, version);
        return new RawPair<>(edgeKey, entry.getValue());
      }
    }
    return null;
  }

  /**
   * Finds the visible entry for a logical edge, combining prefix lookup in
   * the B-tree with SI visibility resolution. Returns the visible non-tombstone
   * entry, or null if the edge is not visible (deleted, invisible, or absent).
   */
  @Nullable public RawPair<EdgeKey, LinkBagValue> findVisibleEntry(
      final AtomicOperation atomicOperation,
      final long ridBagId,
      final int targetCollection,
      final long targetPosition) {
    try {
      if (!hasPages(atomicOperation)) {
        return null;
      }
      // Belt-and-braces hardening (YTDB-1178), keyed on the INNER tree-lookup null (the
      // holder written by the optimistic lambda) rather than the composed result: a stale
      // snapshot-index entry could otherwise mask a false tree-null. See
      // executeOptimisticStorageReadWithNullRecheck for the decision rules.
      final var treeLookupNull = new boolean[1];
      return executeOptimisticStorageReadWithNullRecheck(
          atomicOperation,
          () -> findVisibleEntryOptimistic(
              atomicOperation, ridBagId, targetCollection, targetPosition, treeLookupNull),
          () -> findVisibleEntryInternal(atomicOperation, ridBagId, targetCollection,
              targetPosition),
          result -> treeLookupNull[0],
          () -> lookupDescription(ridBagId, targetCollection, targetPosition));
    } catch (final IOException e) {
      throw BaseException.wrapException(
          new StorageException(storage.getName(),
              "Error during visible entry lookup in rid bag btree [" + getName() + "]"),
          e, storage.getName());
    }
  }

  /**
   * Optimistic path for findVisibleEntry: uses the optimistic B-tree traversal
   * for the prefix lookup, then performs in-memory visibility resolution.
   * The visibility resolution (resolveVisibleEntry / findVisibleSnapshotEntry)
   * operates on in-memory data structures, so no additional page I/O is needed.
   *
   * @param treeLookupNullOut single-element holder set to true when the inner tree lookup
   *                          returned null — the trigger signal for the validated-null
   *                          re-check in {@link #findVisibleEntry} (the composed result may
   *                          still be non-null via the snapshot index)
   */
  @Nullable private RawPair<EdgeKey, LinkBagValue> findVisibleEntryOptimistic(
      final AtomicOperation atomicOperation,
      final long ridBagId,
      final int targetCollection,
      final long targetPosition,
      final boolean[] treeLookupNullOut) {
    final var current = findCurrentEntryOptimistic(
        atomicOperation, ridBagId, targetCollection, targetPosition);
    treeLookupNullOut[0] = current == null;
    if (current == null) {
      final long currentOperationTs = atomicOperation.getCommitTsUnsafe();
      final var snapshot = atomicOperation.getAtomicOperationsSnapshot();
      return findVisibleSnapshotEntry(
          ridBagId, targetCollection, targetPosition,
          currentOperationTs, snapshot, atomicOperation);
    }
    return resolveVisibleEntry(current.first(), current.second(), atomicOperation);
  }

  @Nullable private RawPair<EdgeKey, LinkBagValue> findVisibleEntryInternal(
      final AtomicOperation atomicOperation,
      final long ridBagId,
      final int targetCollection,
      final long targetPosition) throws IOException {
    final var current = findCurrentEntryInternal(
        atomicOperation, ridBagId, targetCollection, targetPosition);
    if (current == null) {
      // No B-tree entry at all — check snapshot index directly.
      // This can happen if a concurrent transaction replaced an entry
      // that was moved to the snapshot index and the new entry is also
      // invisible.
      final long currentOperationTs = atomicOperation.getCommitTsUnsafe();
      final var snapshot = atomicOperation.getAtomicOperationsSnapshot();
      return findVisibleSnapshotEntry(
          ridBagId, targetCollection, targetPosition,
          currentOperationTs, snapshot, atomicOperation);
    }
    return resolveVisibleEntry(current.first(), current.second(), atomicOperation);
  }

  public LinkBagValue get(final EdgeKey key, AtomicOperation atomicOperation) {
    try {
      if (!hasPages(atomicOperation)) {
        return null;
      }
      return executeOptimisticStorageRead(
          atomicOperation,
          () -> getOptimistic(key, atomicOperation),
          () -> getPinned(key, atomicOperation));
    } catch (final IOException e) {
      throw BaseException.wrapException(
          new StorageException(storage.getName(),
              "Error during retrieving  of value for rid bag with name " + getName()),
          e, storage.getName());
    }
  }

  /**
   * Optimistic path for get: traverses the link bag B-tree using loadPageOptimistic()
   * with per-level stamp validation, then reads the value from the leaf page.
   */
  private LinkBagValue getOptimistic(
      final EdgeKey key, final AtomicOperation atomicOperation) {
    final var scope = atomicOperation.getOptimisticReadScope();
    var pageIndex = (long) ROOT_INDEX;

    var depth = 0;
    while (true) {
      depth++;
      if (depth > MAX_PATH_LENGTH) {
        // Under the optimistic path, a concurrent tree restructuring could cause
        // transient depth overflow from following stale pointers. Fall back to the
        // pinned path which will either find the key or report genuine corruption.
        throw OptimisticReadFailedException.INSTANCE;
      }

      final var pageView = loadPageOptimistic(atomicOperation, fileId, pageIndex);
      final var keyBucket = new Bucket(pageView);
      final var index = keyBucket.find(key, serializerFactory);

      if (keyBucket.isLeaf()) {
        if (index < 0) {
          return null;
        }
        return keyBucket.getValue(index, serializerFactory);
      }

      // Internal node: follow child pointer, then validate the stamp to catch eviction
      // before chasing a potentially stale page index.
      if (index >= 0) {
        pageIndex = keyBucket.getRight(index);
      } else {
        final var insertionIndex = -index - 1;
        if (insertionIndex >= keyBucket.size()) {
          pageIndex = keyBucket.getRight(insertionIndex - 1);
        } else {
          pageIndex = keyBucket.getLeft(insertionIndex);
        }
      }
      scope.validateLastOrThrow();
    }
  }

  /**
   * CAS-pinned fallback path for get: uses findBucket() + loadPageForRead() as before.
   */
  private LinkBagValue getPinned(
      final EdgeKey key, final AtomicOperation atomicOperation) throws IOException {
    final var bucketSearchResult = findBucket(key, atomicOperation);
    if (bucketSearchResult.getItemIndex() < 0) {
      return null;
    }

    final var pageIndex = bucketSearchResult.getPageIndex();

    try (final var keyBucketCacheEntry =
        loadPageForRead(atomicOperation, fileId, pageIndex)) {
      final var keyBucket = new Bucket(keyBucketCacheEntry);
      return keyBucket.getValue(bucketSearchResult.getItemIndex(), serializerFactory);
    }
  }

  public boolean put(final AtomicOperation atomicOperation, final EdgeKey key,
      final LinkBagValue value) {
    final var firstWrite = new FirstWrite();
    final TxFunction<Boolean> insert =
        operation -> {
          boolean result;
          boolean crossTxReplacement = false;
          acquireExclusiveLock();
          try {
            if (!hasPagesLocked(operation)) {
              firstWrite.initialize(operation);
            }
            // SI: check for existing entry with same logical edge but
            // possibly different ts (cross-transaction update).
            final var existing = findCurrentEntryInternal(
                atomicOperation, key.ridBagId, key.targetCollection, key.targetPosition);
            if (existing != null && existing.first().ts != key.ts) {
              // Cross-transaction update: preserve old version in snapshot
              // index, then remove the old entry so the insert below proceeds
              // as a fresh insert. The net tree size stays the same
              // (removeEntryByKey decrements, insert below increments).
              final var oldKey = existing.first();
              final var oldValue = existing.second();

              if (key.ts <= oldKey.ts) {
                throw new StorageException(storage.getName(),
                    "Version monotonicity violated in link bag btree [" + getName()
                        + "]: newTs=" + key.ts + " <= oldTs=" + oldKey.ts);
              }

              preserveInSnapshot(atomicOperation, oldKey, oldValue);
              removeEntryByKey(atomicOperation, oldKey);
              crossTxReplacement = true;
            }

            // Standard insert/update logic. After cross-tx snapshot
            // preservation, the old entry is gone and findBucketForUpdate
            // will find the insertion point for the new key. For same-ts
            // overwrites, findBucketForUpdate finds the exact key.
            final var serializedKey =
                EdgeKeySerializer.INSTANCE.serializeNativeAsWhole(serializerFactory, key,
                    (Object[]) null);
            var bucketSearchResult = findBucketForUpdate(key, atomicOperation);

            var keyBucketCacheEntry =
                loadPageForWrite(
                    atomicOperation, fileId, bucketSearchResult.getLastPathItem(), true);
            var keyBucket = new Bucket(keyBucketCacheEntry);
            final byte[] oldRawValue;

            if (bucketSearchResult.getItemIndex() > -1) {
              oldRawValue = keyBucket.getRawValue(bucketSearchResult.getItemIndex(),
                  serializerFactory);
              result = false;
            } else {
              oldRawValue = null;
              result = true;
            }

            final var serializedValue =
                LinkBagValueSerializer.INSTANCE.serializeNativeAsWhole(serializerFactory, value,
                    (Object[]) null);

            int insertionIndex;
            final int sizeDiff;
            if (bucketSearchResult.getItemIndex() >= 0) {
              assert oldRawValue != null;

              if (oldRawValue.length == serializedValue.length) {
                keyBucket.updateValue(
                    bucketSearchResult.getItemIndex(), serializedValue, serializedKey.length,
                    serializerFactory);
                keyBucketCacheEntry.close();
                return false;
              } else {
                keyBucket.removeLeafEntry(
                    bucketSearchResult.getItemIndex(), serializedKey.length, oldRawValue.length);
                insertionIndex = bucketSearchResult.getItemIndex();
                sizeDiff = 0;
              }
            } else {
              insertionIndex = -bucketSearchResult.getItemIndex() - 1;
              sizeDiff = 1;
            }

            insertLeafWithGCAndSplit(
                key, serializedKey, serializedValue,
                bucketSearchResult, keyBucketCacheEntry, keyBucket,
                insertionIndex, atomicOperation);

            if (sizeDiff != 0) {
              updateSize(sizeDiff, atomicOperation);
            }

            // Cross-tx replacement: the standard logic sees the new key as
            // a fresh insert (result=true) because the old entry was removed.
            // Override to false — logically this is a replacement.
            if (crossTxReplacement) {
              result = false;
            }
          } finally {
            releaseExclusiveLock();
          }

          return result;
        };
    try {
      return calculateInsideComponentOperation(atomicOperation, insert);
    } catch (RuntimeException | Error failure) {
      firstWrite.rollBackOnFailure(atomicOperation);
      throw failure;
    }
  }

  /**
   * Preserves the given entry in the edge snapshot and visibility indexes.
   * Called before modifying or removing a B-tree entry in a cross-transaction
   * update, so older transactions can still read the old version.
   */
  private void preserveInSnapshot(
      final AtomicOperation atomicOperation,
      final EdgeKey oldKey,
      final LinkBagValue oldValue) {
    final int linkBagFileId = AbstractWriteCache.extractFileId(getFileId());
    final var snapshotKey = new EdgeSnapshotKey(
        linkBagFileId, oldKey.ridBagId, oldKey.targetCollection,
        oldKey.targetPosition, oldKey.ts);

    atomicOperation.putEdgeSnapshotEntry(snapshotKey, oldValue);
    atomicOperation.putEdgeVisibilityEntry(
        new EdgeVisibilityKey(oldKey.ts, linkBagFileId, oldKey.ridBagId,
            oldKey.targetCollection, oldKey.targetPosition),
        snapshotKey);
  }

  /**
   * Removes a B-tree entry by exact key. Used internally within write
   * operations that already hold the exclusive lock. Decrements the tree size.
   */
  private void removeEntryByKey(
      final AtomicOperation atomicOperation,
      final EdgeKey key) throws IOException {
    final var searchResult = findBucket(key, atomicOperation);
    if (searchResult.getItemIndex() < 0) {
      throw new StorageException(storage.getName(),
          "removeEntryByKey: entry not found in link bag btree [" + getName()
              + "] for key " + key);
    }

    final var serializedKey =
        EdgeKeySerializer.INSTANCE.serializeNativeAsWhole(serializerFactory, key);
    try (final var cacheEntry =
        loadPageForWrite(atomicOperation, fileId, searchResult.getPageIndex(), true)) {
      final var bucket = new Bucket(cacheEntry);
      final var rawValue =
          bucket.getRawValue(searchResult.getItemIndex(), serializerFactory);
      bucket.removeLeafEntry(searchResult.getItemIndex(), serializedKey.length, rawValue.length);
      updateSize(-1, atomicOperation);
    }
  }

  @Nullable public EdgeKey firstKey(AtomicOperation atomicOperation) {
    try {
      if (!hasPages(atomicOperation)) {
        return null;
      }
      return executeOptimisticStorageRead(
          atomicOperation,
          () -> doFirstKey(atomicOperation),
          () -> doFirstKey(atomicOperation));
    } catch (final IOException e) {
      throw BaseException.wrapException(
          new StorageException(storage.getName(),
              "Error during finding first key in btree [" + getName() + "]"),
          e,
          storage.getName());
    }
  }

  @Nullable private EdgeKey doFirstKey(AtomicOperation atomicOperation) throws IOException {
    final var searchResult = firstItem(atomicOperation);
    if (searchResult.isEmpty()) {
      return null;
    }

    final var result = searchResult.get();

    try (final var cacheEntry =
        loadPageForRead(atomicOperation, fileId, result.getPageIndex())) {
      final var bucket = new Bucket(cacheEntry);
      return bucket.getKey(result.getItemIndex(), serializerFactory);
    }
  }

  private Optional<BucketSearchResult> firstItem(final AtomicOperation atomicOperation)
      throws IOException {
    final var path = new LinkedList<PagePathItemUnit>();

    long bucketIndex = ROOT_INDEX;

    var cacheEntry = loadPageForRead(atomicOperation, fileId, bucketIndex);
    var itemIndex = 0;
    try {
      var bucket = new Bucket(cacheEntry);

      while (true) {
        if (!bucket.isLeaf()) {
          if (bucket.isEmpty() || itemIndex > bucket.size()) {
            if (!path.isEmpty()) {
              final var pagePathItemUnit = path.removeLast();

              bucketIndex = pagePathItemUnit.getPageIndex();
              itemIndex = pagePathItemUnit.getItemIndex() + 1;
            } else {
              return Optional.empty();
            }
          } else {
            //noinspection ObjectAllocationInLoop
            path.add(new PagePathItemUnit(bucketIndex, itemIndex));

            if (itemIndex < bucket.size()) {
              bucketIndex = bucket.getLeft(itemIndex);
            } else {
              bucketIndex = bucket.getRight(itemIndex - 1);
            }

            itemIndex = 0;
          }
        } else {
          if (bucket.isEmpty()) {
            if (!path.isEmpty()) {
              final var pagePathItemUnit = path.removeLast();

              bucketIndex = pagePathItemUnit.getPageIndex();
              itemIndex = pagePathItemUnit.getItemIndex() + 1;
            } else {
              return Optional.empty();
            }
          } else {
            return Optional.of(new BucketSearchResult(0, bucketIndex));
          }
        }

        cacheEntry.close();

        cacheEntry = loadPageForRead(atomicOperation, fileId, bucketIndex);
        //noinspection ObjectAllocationInLoop
        bucket = new Bucket(cacheEntry);
      }
    } finally {
      cacheEntry.close();
    }
  }

  @Nullable public EdgeKey lastKey(AtomicOperation atomicOperation) {
    try {
      if (!hasPages(atomicOperation)) {
        return null;
      }
      return executeOptimisticStorageRead(
          atomicOperation,
          () -> doLastKey(atomicOperation),
          () -> doLastKey(atomicOperation));
    } catch (final IOException e) {
      throw BaseException.wrapException(
          new StorageException(storage.getName(),
              "Error during finding last key in btree [" + getName() + "]"),
          e, storage.getName());
    }
  }

  @Nullable private EdgeKey doLastKey(AtomicOperation atomicOperation) throws IOException {
    final var searchResult = lastItem(atomicOperation);
    if (searchResult.isEmpty()) {
      return null;
    }

    final var result = searchResult.get();

    try (final var cacheEntry =
        loadPageForRead(atomicOperation, fileId, result.getPageIndex())) {
      final var bucket = new Bucket(cacheEntry);
      return bucket.getKey(result.getItemIndex(), serializerFactory);
    }
  }

  private Optional<BucketSearchResult> lastItem(final AtomicOperation atomicOperation)
      throws IOException {
    final var path = new LinkedList<PagePathItemUnit>();

    long bucketIndex = ROOT_INDEX;

    var cacheEntry = loadPageForRead(atomicOperation, fileId, bucketIndex);

    var bucket = new Bucket(cacheEntry);

    var itemIndex = bucket.size() - 1;
    try {
      while (true) {
        if (!bucket.isLeaf()) {
          if (itemIndex < -1) {
            if (!path.isEmpty()) {
              final var pagePathItemUnit = path.removeLast();

              bucketIndex = pagePathItemUnit.getPageIndex();
              itemIndex = pagePathItemUnit.getItemIndex() - 1;
            } else {
              return Optional.empty();
            }
          } else {
            //noinspection ObjectAllocationInLoop
            path.add(new PagePathItemUnit(bucketIndex, itemIndex));

            if (itemIndex > -1) {
              bucketIndex = bucket.getRight(itemIndex);
            } else {
              bucketIndex = bucket.getLeft(0);
            }

            itemIndex = Bucket.MAX_PAGE_SIZE_BYTES + 1;
          }
        } else {
          if (bucket.isEmpty()) {
            if (!path.isEmpty()) {
              final var pagePathItemUnit = path.removeLast();

              bucketIndex = pagePathItemUnit.getPageIndex();
              itemIndex = pagePathItemUnit.getItemIndex() - 1;
            } else {
              return Optional.empty();
            }
          } else {
            return Optional.of(new BucketSearchResult(bucket.size() - 1, bucketIndex));
          }
        }

        cacheEntry.close();

        cacheEntry = loadPageForRead(atomicOperation, fileId, bucketIndex);

        //noinspection ObjectAllocationInLoop
        bucket = new Bucket(cacheEntry);
        if (itemIndex == Bucket.MAX_PAGE_SIZE_BYTES + 1) {
          itemIndex = bucket.size() - 1;
        }
      }
    } finally {
      cacheEntry.close();
    }
  }

  private UpdateBucketSearchResult splitBucket(
      final Bucket bucketToSplit,
      final CacheEntry entryToSplit,
      final IntList path,
      final IntList itemPointers,
      final int keyIndex,
      final AtomicOperation atomicOperation)
      throws IOException {
    final var splitLeaf = bucketToSplit.isLeaf();
    final var bucketSize = bucketToSplit.size();

    final var indexToSplit = bucketSize >>> 1;
    final var separationKey = bucketToSplit.getKey(indexToSplit, serializerFactory);
    final List<byte[]> rightEntries = new ArrayList<>(indexToSplit);

    final var startRightIndex = splitLeaf ? indexToSplit : indexToSplit + 1;

    for (var i = startRightIndex; i < bucketSize; i++) {
      rightEntries.add(bucketToSplit.getRawEntry(i, serializerFactory));
    }

    if (entryToSplit.getPageIndex() != ROOT_INDEX) {
      return splitNonRootBucket(
          path,
          itemPointers,
          keyIndex,
          entryToSplit.getPageIndex(),
          bucketToSplit,
          splitLeaf,
          indexToSplit,
          separationKey,
          rightEntries,
          atomicOperation);
    } else {
      return splitRootBucket(
          keyIndex,
          entryToSplit,
          bucketToSplit,
          splitLeaf,
          indexToSplit,
          separationKey,
          rightEntries,
          atomicOperation);
    }
  }

  private UpdateBucketSearchResult splitNonRootBucket(
      final IntList path,
      final IntList itemPointers,
      final int keyIndex,
      final int pageIndex,
      final Bucket bucketToSplit,
      final boolean splitLeaf,
      final int indexToSplit,
      final EdgeKey separationKey,
      final List<byte[]> rightEntries,
      final AtomicOperation atomicOperation)
      throws IOException {

    final CacheEntry rightBucketEntry;
    try (final var entryPointCacheEntry =
        loadPageForWrite(atomicOperation, fileId, ENTRY_POINT_INDEX, true)) {
      final var entryPoint = new EntryPoint(entryPointCacheEntry);
      // allocatePageForWrite registers a fresh overlay for any new pageIndex at or
      // above the in-progress allocation floor (the entry-point write lock plus the
      // monotonic pagesSize bookkeeping keep entryPoint.pagesSize + 1 above the
      // floor here), so the per-component pre-probe that previously discriminated
      // between "reuse pre-allocated pageIndex" and "extend via addPage" is no
      // longer required. A partial-replay orphan (physical extent ahead of logical
      // pagesSize after a crash) would surface as a hard IllegalStateException from
      // the AO allocator-only guard rather than silent reuse; end-to-end recovery
      // coverage lives in the integration regression test.
      final var newPageIndex = entryPoint.getPagesSize() + 1;
      rightBucketEntry =
          allocatePageForWrite(atomicOperation, fileId, newPageIndex);
      entryPoint.setPagesSize(newPageIndex);
    }

    try {
      final var newRightBucket = new Bucket(rightBucketEntry);
      newRightBucket.init(splitLeaf);
      newRightBucket.addAll(rightEntries);

      bucketToSplit.shrink(indexToSplit, serializerFactory);

      if (splitLeaf) {
        final var rightSiblingPageIndex = bucketToSplit.getRightSibling();

        newRightBucket.setRightSibling(rightSiblingPageIndex);
        newRightBucket.setLeftSibling(pageIndex);

        bucketToSplit.setRightSibling(rightBucketEntry.getPageIndex());

        if (rightSiblingPageIndex >= 0) {

          try (final var rightSiblingBucketEntry =
              loadPageForWrite(atomicOperation, fileId, rightSiblingPageIndex, true)) {
            final var rightSiblingBucket = new Bucket(rightSiblingBucketEntry);
            rightSiblingBucket.setLeftSibling(rightBucketEntry.getPageIndex());
          }
        }
      }

      long parentIndex = path.getInt(path.size() - 2);
      var parentCacheEntry = loadPageForWrite(atomicOperation, fileId, parentIndex, true);
      try {
        var parentBucket = new Bucket(parentCacheEntry);
        var insertionIndex = itemPointers.getInt(itemPointers.size() - 2);
        while (!parentBucket.addNonLeafEntry(
            insertionIndex,
            pageIndex,
            rightBucketEntry.getPageIndex(),
            EdgeKeySerializer.INSTANCE.serializeNativeAsWhole(serializerFactory, separationKey,
                (Object[]) null),
            true)) {
          final var bucketSearchResult =
              splitBucket(
                  parentBucket,
                  parentCacheEntry,
                  path.subList(0, path.size() - 1),
                  itemPointers.subList(0, itemPointers.size() - 1),
                  insertionIndex,
                  atomicOperation);

          parentIndex = bucketSearchResult.getLastPathItem();
          insertionIndex = bucketSearchResult.getItemIndex();

          if (parentIndex != parentCacheEntry.getPageIndex()) {
            parentCacheEntry.close();

            parentCacheEntry = loadPageForWrite(atomicOperation, fileId, parentIndex, true);
          }

          //noinspection ObjectAllocationInLoop
          parentBucket = new Bucket(parentCacheEntry);
        }

      } finally {
        parentCacheEntry.close();
      }

    } finally {
      rightBucketEntry.close();
    }

    final var resultPath = new IntArrayList(path.subList(0, path.size() - 1));
    final var resultItemPointers =
        new IntArrayList(itemPointers.subList(0, itemPointers.size() - 1));

    if (keyIndex <= indexToSplit) {
      resultPath.add(pageIndex);
      resultItemPointers.add(keyIndex);

      return new UpdateBucketSearchResult(resultItemPointers, resultPath, keyIndex);
    }

    final var parentIndex = resultItemPointers.size() - 1;
    resultItemPointers.set(parentIndex, resultItemPointers.getInt(parentIndex) + 1);
    resultPath.add(rightBucketEntry.getPageIndex());

    if (splitLeaf) {
      resultItemPointers.add(keyIndex - indexToSplit);
      return new UpdateBucketSearchResult(resultItemPointers, resultPath, keyIndex - indexToSplit);
    }

    resultItemPointers.add(keyIndex - indexToSplit - 1);
    return new UpdateBucketSearchResult(
        resultItemPointers, resultPath, keyIndex - indexToSplit - 1);
  }

  private UpdateBucketSearchResult splitRootBucket(
      final int keyIndex,
      final CacheEntry bucketEntry,
      Bucket bucketToSplit,
      final boolean splitLeaf,
      final int indexToSplit,
      final EdgeKey separationKey,
      final List<byte[]> rightEntries,
      final AtomicOperation atomicOperation)
      throws IOException {
    final List<byte[]> leftEntries = new ArrayList<>(indexToSplit);

    for (var i = 0; i < indexToSplit; i++) {
      leftEntries.add(bucketToSplit.getRawEntry(i, serializerFactory));
    }

    final CacheEntry leftBucketEntry;
    final CacheEntry rightBucketEntry;

    try (final var entryPointCacheEntry =
        loadPageForWrite(atomicOperation, fileId, ENTRY_POINT_INDEX, true)) {
      final var entryPoint = new EntryPoint(entryPointCacheEntry);
      // Two-page allocation back-to-back. Each call must target a fresh
      // pageIndex; reusing one "pagesSize + 1" value would hit the
      // same-pageIndex early-return in
      // AtomicOperationBinaryTracking#allocatePageForWrite, returning the
      // SAME overlay to both bucket entries and silently corrupting the
      // left-bucket writes once the right-bucket init() ran. A single
      // setPagesSize at the end publishes the post-allocation horizon.
      final var leftPageIndex = entryPoint.getPagesSize() + 1;
      leftBucketEntry =
          allocatePageForWrite(atomicOperation, fileId, leftPageIndex);

      final var rightPageIndex = leftPageIndex + 1;
      rightBucketEntry =
          allocatePageForWrite(atomicOperation, fileId, rightPageIndex);

      entryPoint.setPagesSize(rightPageIndex);
    }

    try {
      final var newLeftBucket = new Bucket(leftBucketEntry);
      newLeftBucket.init(splitLeaf);
      newLeftBucket.addAll(leftEntries);

      if (splitLeaf) {
        newLeftBucket.setRightSibling(rightBucketEntry.getPageIndex());
      }

    } finally {
      leftBucketEntry.close();
    }

    try {
      final var newRightBucket = new Bucket(rightBucketEntry);
      newRightBucket.init(splitLeaf);
      newRightBucket.addAll(rightEntries);

      if (splitLeaf) {
        newRightBucket.setLeftSibling(leftBucketEntry.getPageIndex());
      }
    } finally {
      rightBucketEntry.close();
    }

    bucketToSplit = new Bucket(bucketEntry);
    bucketToSplit.shrink(0, serializerFactory);
    if (splitLeaf) {
      bucketToSplit.switchBucketType();
    }

    bucketToSplit.addNonLeafEntry(
        0,
        leftBucketEntry.getPageIndex(),
        rightBucketEntry.getPageIndex(),
        EdgeKeySerializer.INSTANCE.serializeNativeAsWhole(serializerFactory, separationKey,
            (Object[]) null),
        true);

    final var resultPath = new IntArrayList(8);
    resultPath.add(ROOT_INDEX);

    final var itemPointers = new IntArrayList(8);

    if (keyIndex <= indexToSplit) {
      itemPointers.add(-1);
      itemPointers.add(keyIndex);

      resultPath.add(leftBucketEntry.getPageIndex());
      return new UpdateBucketSearchResult(itemPointers, resultPath, keyIndex);
    }

    resultPath.add(rightBucketEntry.getPageIndex());
    itemPointers.add(0);

    if (splitLeaf) {
      itemPointers.add(keyIndex - indexToSplit);
      return new UpdateBucketSearchResult(itemPointers, resultPath, keyIndex - indexToSplit);
    }

    itemPointers.add(keyIndex - indexToSplit - 1);
    return new UpdateBucketSearchResult(itemPointers, resultPath, keyIndex - indexToSplit - 1);
  }

  private void updateSize(final long diffSize, final AtomicOperation atomicOperation)
      throws IOException {
    try (final var entryPointCacheEntry =
        loadPageForWrite(atomicOperation, fileId, ENTRY_POINT_INDEX, true)) {
      final var entryPoint = new EntryPoint(entryPointCacheEntry);
      entryPoint.setTreeSize(entryPoint.getTreeSize() + diffSize);
    }
  }

  // ---- Tombstone GC + split insert helpers ----

  /**
   * Inserts a serialized leaf entry into the B-tree, attempting tombstone GC
   * before splitting if the target bucket is full. This is the shared
   * implementation used by both {@code put()} and {@code remove()} (for
   * cross-tx tombstone insertion).
   *
   * <p>The method attempts GC at most once per call. If GC frees space, the
   * insert is retried on the filtered bucket. If the bucket is still full
   * (either GC found nothing to remove, or the freed space is insufficient),
   * the normal split path proceeds.
   *
   * <p>The {@code keyBucketCacheEntry} is closed before this method returns.
   *
   * @param key the edge key being inserted (used for re-deriving insertion
   *     index after GC rebuild)
   * @param serializedKey pre-serialized key bytes
   * @param serializedValue pre-serialized value bytes
   * @param bucketSearchResult the search result pointing to the target bucket
   * @param keyBucketCacheEntry the cache entry for the target bucket page
   * @param keyBucket the bucket wrapper
   * @param insertionIndex the initial insertion index within the bucket
   * @param atomicOperation the enclosing atomic operation
   */
  private void insertLeafWithGCAndSplit(
      final EdgeKey key,
      final byte[] serializedKey,
      final byte[] serializedValue,
      UpdateBucketSearchResult bucketSearchResult,
      CacheEntry keyBucketCacheEntry,
      Bucket keyBucket,
      int insertionIndex,
      final AtomicOperation atomicOperation) throws IOException {

    // GC flag: attempt tombstone filtering at most once per insert.
    // If GC frees enough space, the retry succeeds without splitting.
    // If not, the normal split proceeds on the already-filtered bucket.
    boolean gcAttempted = false;

    while (!keyBucket.addLeafEntry(insertionIndex, serializedKey, serializedValue)) {
      // Attempt tombstone GC before splitting — removes tombstones
      // below the global LWM that have no lingering snapshot entries.
      // The LWM is computed once per GC attempt; this is safe because
      // we hold the exclusive lock — no concurrent modifications.
      if (!gcAttempted) {
        gcAttempted = true;
        final long lwm = storage.computeGlobalLowWaterMark();
        assert lwm > 0 : "Global LWM must be positive, got " + lwm;
        final int linkBagFileId = AbstractWriteCache.extractFileId(getFileId());
        final int removedCount =
            filterAndRebuildBucket(keyBucket, lwm, linkBagFileId, atomicOperation);
        if (removedCount > 0) {
          // Tree size accounting: updateSize(-removedCount) is correct for
          // all callers — see put() and remove() for the full case analysis.
          // The caller's own size adjustment (sizeDiff for put, +1 for
          // cross-tx remove) is applied separately after this method returns.
          updateSize(-removedCount, atomicOperation);

          // Re-derive insertion index — bucket contents changed.
          insertionIndex = keyBucket.find(key, serializerFactory);
          if (insertionIndex >= 0) {
            throw new StorageException(storage.getName(),
                "Key exists in bucket after GC rebuild in ["
                    + getName() + "]; index=" + insertionIndex);
          }
          insertionIndex = -insertionIndex - 1;

          // Retry the insert on the filtered bucket.
          continue;
        }
      }

      bucketSearchResult =
          splitBucket(
              keyBucket,
              keyBucketCacheEntry,
              bucketSearchResult.getPath(),
              bucketSearchResult.getInsertionIndexes(),
              insertionIndex,
              atomicOperation);

      insertionIndex = bucketSearchResult.getItemIndex();

      final var pageIndex = bucketSearchResult.getLastPathItem();

      if (pageIndex != keyBucketCacheEntry.getPageIndex()) {
        keyBucketCacheEntry.close();

        keyBucketCacheEntry = loadPageForWrite(atomicOperation, fileId, pageIndex, true);
      }

      //noinspection ObjectAllocationInLoop
      keyBucket = new Bucket(keyBucketCacheEntry);
    }

    keyBucketCacheEntry.close();
  }

  // ---- Tombstone GC helpers (used during leaf page split) ----

  /**
   * Checks whether any snapshot entries exist for the given logical edge.
   * Uses lazy iteration — only calls {@code hasNext()} so at most one entry
   * is materialized. This is safe because we only need to know whether any
   * snapshot entry exists, not how many.
   *
   * <p>The edge snapshot index merges both the local (per-atomic-operation)
   * buffer and the shared (global) snapshot index. This means a single check
   * covers both — no separate local/shared queries are needed.
   */
  private boolean hasEdgeSnapshotEntries(
      final int linkBagFileId,
      final long ridBagId,
      final int targetCollection,
      final long targetPosition,
      final AtomicOperation atomicOp) {
    final var lowerKey = new EdgeSnapshotKey(
        linkBagFileId, ridBagId, targetCollection, targetPosition, Long.MIN_VALUE);
    final var upperKey = new EdgeSnapshotKey(
        linkBagFileId, ridBagId, targetCollection, targetPosition, Long.MAX_VALUE);
    return atomicOp.edgeSnapshotSubMapDescending(lowerKey, upperKey)
        .iterator().hasNext();
  }

  /**
   * Determines whether a B-tree entry is a tombstone that can be safely
   * removed during GC. A tombstone is removable when all three conditions
   * hold:
   * <ol>
   *   <li>The entry is a tombstone ({@code value.tombstone()}).</li>
   *   <li>Its timestamp is strictly below the low-water mark
   *       ({@code key.ts < lwm}). Strict inequality is required because
   *       a transaction with {@code commitTs == lwm} is still active and
   *       may need to see the tombstone.</li>
   *   <li>No snapshot entries exist for the same logical edge — if a
   *       snapshot entry lingers (cleanup is lazy/threshold-based),
   *       removing the tombstone would let a stale reader fall through
   *       to the snapshot index and resurrect a deleted edge.</li>
   * </ol>
   */
  private boolean isRemovableTombstone(
      final EdgeKey key,
      final LinkBagValue value,
      final long lwm,
      final int linkBagFileId,
      final AtomicOperation atomicOp) {
    if (!value.tombstone()) {
      return false;
    }
    if (key.ts >= lwm) {
      return false;
    }
    return !hasEdgeSnapshotEntries(
        linkBagFileId, key.ridBagId, key.targetCollection, key.targetPosition, atomicOp);
  }

  /**
   * Filters removable tombstones from a leaf bucket and rebuilds it in place
   * with only the surviving entries. Returns the number of removed tombstones
   * (0 if none were found, in which case the bucket is not modified).
   *
   * <p>The in-place rebuild uses the same {@code shrink(0)} + {@code addAll()}
   * pattern as {@code splitRootBucket()} — both operate under an atomic
   * operation that guarantees the page write is crash-safe.
   */
  private int filterAndRebuildBucket(
      final Bucket keyBucket,
      final long lwm,
      final int linkBagFileId,
      final AtomicOperation atomicOp) {
    assert AbstractWriteCache.extractFileId(fileId) != 0
        : "fileId must be assigned before GC (fileId=" + fileId + ")";
    assert keyBucket.isLeaf()
        : "filterAndRebuildBucket must only be called on leaf buckets";

    final int bucketSize = keyBucket.size();
    final List<byte[]> survivors = new ArrayList<>(bucketSize);
    int removedCount = 0;

    for (int i = 0; i < bucketSize; i++) {
      final var key = keyBucket.getKey(i, serializerFactory);
      final var value = keyBucket.getValue(i, serializerFactory);

      if (isRemovableTombstone(key, value, lwm, linkBagFileId, atomicOp)) {
        removedCount++;
      } else {
        survivors.add(keyBucket.getRawEntry(i, serializerFactory));
      }
    }

    if (removedCount == 0) {
      return 0;
    }

    assert removedCount + survivors.size() == bucketSize
        : "Partition invariant violated: removed (" + removedCount
            + ") + survivors (" + survivors.size()
            + ") != original size (" + bucketSize + ")";

    keyBucket.shrink(0, serializerFactory);
    assert keyBucket.size() == 0
        : "Bucket must be empty after shrink(0), got " + keyBucket.size();
    keyBucket.addAll(survivors);
    assert keyBucket.size() == survivors.size()
        : "Bucket size after rebuild (" + keyBucket.size()
            + ") must equal survivor count (" + survivors.size() + ")";

    return removedCount;
  }

  private UpdateBucketSearchResult findBucketForUpdate(
      final EdgeKey key, final AtomicOperation atomicOperation) throws IOException {
    var pageIndex = ROOT_INDEX;

    final var path = new IntArrayList(8);
    final var itemIndexes = new IntArrayList(8);

    while (true) {
      if (path.size() > MAX_PATH_LENGTH) {
        throw new StorageException(storage.getName(),
            "We reached max level of depth of SBTree but still found nothing, seems like tree is in"
                + " corrupted state. You should rebuild index related to given query.");
      }

      path.add(pageIndex);

      try (final var bucketEntry = loadPageForRead(atomicOperation, fileId, pageIndex)) {
        final var keyBucket = new Bucket(bucketEntry);
        final var index = keyBucket.find(key, serializerFactory);

        if (keyBucket.isLeaf()) {
          itemIndexes.add(index);
          return new UpdateBucketSearchResult(itemIndexes, path, index);
        }

        if (index >= 0) {
          pageIndex = keyBucket.getRight(index);
          itemIndexes.add(index + 1);
        } else {
          final var insertionIndex = -index - 1;

          if (insertionIndex >= keyBucket.size()) {
            pageIndex = keyBucket.getRight(insertionIndex - 1);
          } else {
            pageIndex = keyBucket.getLeft(insertionIndex);
          }

          itemIndexes.add(insertionIndex);
        }
      }
    }
  }

  private BucketSearchResult findBucket(final EdgeKey key, final AtomicOperation atomicOperation)
      throws IOException {
    long pageIndex = ROOT_INDEX;

    var depth = 0;
    while (true) {
      depth++;
      if (depth > MAX_PATH_LENGTH) {
        throw new StorageException(storage.getName(),
            "We reached max level of depth of SBTree but still found nothing, seems like tree is in"
                + " corrupted state. You should rebuild index related to given query.");
      }

      try (final var bucketEntry = loadPageForRead(atomicOperation, fileId, pageIndex)) {
        final var keyBucket = new Bucket(bucketEntry);
        final var index = keyBucket.find(key, serializerFactory);

        if (keyBucket.isLeaf()) {
          return new BucketSearchResult(index, pageIndex);
        }

        if (index >= 0) {
          pageIndex = keyBucket.getRight(index);
        } else {
          final var insertionIndex = -index - 1;
          if (insertionIndex >= keyBucket.size()) {
            pageIndex = keyBucket.getRight(insertionIndex - 1);
          } else {
            pageIndex = keyBucket.getLeft(insertionIndex);
          }
        }
      }
    }
  }

  /**
   * Removes an edge entry. For cross-transaction removes (the existing entry has
   * a different {@code ts}), the old value is preserved in the snapshot index and
   * the entry is replaced by a tombstone with the new {@code ts}. For
   * same-transaction removes (same {@code ts}), the entry is physically deleted
   * — the caller created it in this transaction, so no other transaction can see
   * it and no tombstone is needed.
   *
   * <p>Tree size: cross-tx remove is net zero (remove + tombstone insert),
   * same-tx remove decrements by 1 (physical delete).
   *
   * @param key the edge key with the caller's commitTs as {@code ts}
   * @return the old value before removal, or {@code null} if no entry exists
   *     for this logical edge
   */
  public LinkBagValue remove(final AtomicOperation atomicOperation, final EdgeKey key) {
    return calculateInsideComponentOperation(
        atomicOperation,
        operation -> {
          acquireExclusiveLock();
          try {
            if (!hasPagesLocked(operation)) {
              return null;
            }
            // Find existing entry by prefix lookup (regardless of ts)
            final var existing = findCurrentEntryInternal(
                atomicOperation, key.ridBagId, key.targetCollection, key.targetPosition);
            if (existing == null) {
              return null;
            }

            final var oldKey = existing.first();
            final var oldValue = existing.second();

            // Already deleted — nothing to remove
            if (oldValue.tombstone()) {
              return null;
            }

            if (oldKey.ts != key.ts) {
              // Cross-transaction remove: preserve old version in snapshot index,
              // then replace the entry with a tombstone carrying the new ts.
              if (key.ts <= oldKey.ts) {
                throw new StorageException(storage.getName(),
                    "Version monotonicity violated in link bag btree [" + getName()
                        + "]: newTs=" + key.ts + " <= oldTs=" + oldKey.ts);
              }

              preserveInSnapshot(atomicOperation, oldKey, oldValue);
              removeEntryByKey(atomicOperation, oldKey);

              // Tombstone preserves the edge data, just marks as deleted
              final var tombstoneValue = new LinkBagValue(
                  oldValue.counter(), oldValue.secondaryCollectionId(),
                  oldValue.secondaryPosition(), true);
              assert tombstoneValue.tombstone()
                  : "Constructed tombstone value must have tombstone flag set";

              // Insert tombstone with new ts. removeEntryByKey decremented size
              // by 1; the insert below increments it back — net zero.
              final var serializedKey =
                  EdgeKeySerializer.INSTANCE.serializeNativeAsWhole(serializerFactory, key,
                      (Object[]) null);
              final var serializedValue =
                  LinkBagValueSerializer.INSTANCE.serializeNativeAsWhole(serializerFactory,
                      tombstoneValue, (Object[]) null);

              var bucketSearchResult = findBucketForUpdate(key, atomicOperation);
              assert bucketSearchResult.getItemIndex() < 0
                  : "Tombstone key must not exist in tree after removeEntryByKey; itemIndex="
                      + bucketSearchResult.getItemIndex();

              var keyBucketCacheEntry =
                  loadPageForWrite(
                      atomicOperation, fileId, bucketSearchResult.getLastPathItem(), true);
              var keyBucket = new Bucket(keyBucketCacheEntry);

              int insertionIndex = -bucketSearchResult.getItemIndex() - 1;

              insertLeafWithGCAndSplit(
                  key, serializedKey, serializedValue,
                  bucketSearchResult, keyBucketCacheEntry, keyBucket,
                  insertionIndex, atomicOperation);
              updateSize(1, atomicOperation);
            } else {
              // Same-transaction remove: physically delete the entry. The caller
              // created it in this transaction (same commitTs), so no other
              // transaction can see it — no snapshot preservation or tombstone
              // needed.
              removeEntryByKey(atomicOperation, oldKey);
            }

            return oldValue;
          } finally {
            releaseExclusiveLock();
          }
        });
  }

  public Stream<RawPair<EdgeKey, LinkBagValue>> iterateEntriesMinor(
      final EdgeKey key, final boolean inclusive, final boolean ascSortOrder,
      AtomicOperation atomicOperation) {
    try {
      return executeOptimisticStorageRead(
          atomicOperation,
          () -> doIterateEntriesMinor(key, inclusive, ascSortOrder, atomicOperation),
          () -> doIterateEntriesMinor(key, inclusive, ascSortOrder, atomicOperation));
    } catch (final IOException e) {
      throw BaseException.wrapException(
          new StorageException(storage.getName(),
              "Error during iteration of btree [" + getName() + "]"),
          e, storage.getName());
    }
  }

  private Stream<RawPair<EdgeKey, LinkBagValue>> doIterateEntriesMinor(
      final EdgeKey key, final boolean inclusive, final boolean ascSortOrder,
      AtomicOperation atomicOperation) {
    if (!ascSortOrder) {
      return StreamSupport.stream(
          iterateEntriesMinorDesc(key, inclusive, atomicOperation), false);
    }
    return StreamSupport.stream(
        iterateEntriesMinorAsc(key, inclusive, atomicOperation), false);
  }

  public Stream<RawPair<EdgeKey, LinkBagValue>> iterateEntriesMajor(
      final EdgeKey key, final boolean inclusive, final boolean ascSortOrder,
      AtomicOperation atomicOperation) {
    try {
      return executeOptimisticStorageRead(
          atomicOperation,
          () -> doIterateEntriesMajor(key, inclusive, ascSortOrder, atomicOperation),
          () -> doIterateEntriesMajor(key, inclusive, ascSortOrder, atomicOperation));
    } catch (final IOException e) {
      throw BaseException.wrapException(
          new StorageException(storage.getName(),
              "Error during iteration of btree [" + getName() + "]"),
          e, storage.getName());
    }
  }

  private Stream<RawPair<EdgeKey, LinkBagValue>> doIterateEntriesMajor(
      final EdgeKey key, final boolean inclusive, final boolean ascSortOrder,
      AtomicOperation atomicOperation) {
    if (ascSortOrder) {
      return StreamSupport.stream(
          iterateEntriesMajorAsc(key, inclusive, atomicOperation), false);
    }
    return StreamSupport.stream(
        iterateEntriesMajorDesc(key, inclusive, atomicOperation), false);
  }

  public Stream<RawPair<EdgeKey, LinkBagValue>> streamEntriesBetween(
      final EdgeKey keyFrom,
      final boolean fromInclusive,
      final EdgeKey keyTo,
      final boolean toInclusive,
      final boolean ascSortOrder, AtomicOperation atomicOperation) {
    try {
      return executeOptimisticStorageRead(
          atomicOperation,
          () -> doStreamEntriesBetween(keyFrom, fromInclusive, keyTo, toInclusive,
              ascSortOrder, atomicOperation),
          () -> doStreamEntriesBetween(keyFrom, fromInclusive, keyTo, toInclusive,
              ascSortOrder, atomicOperation));
    } catch (final IOException e) {
      throw BaseException.wrapException(
          new StorageException(storage.getName(),
              "Error during iteration of btree [" + getName() + "]"),
          e, storage.getName());
    }
  }

  private Stream<RawPair<EdgeKey, LinkBagValue>> doStreamEntriesBetween(
      final EdgeKey keyFrom, final boolean fromInclusive,
      final EdgeKey keyTo, final boolean toInclusive,
      final boolean ascSortOrder, AtomicOperation atomicOperation) {
    if (ascSortOrder) {
      return StreamSupport.stream(
          iterateEntriesBetweenAscOrder(keyFrom, fromInclusive, keyTo, toInclusive,
              atomicOperation),
          false);
    } else {
      return StreamSupport.stream(
          iterateEntriesBetweenDescOrder(keyFrom, fromInclusive, keyTo, toInclusive,
              atomicOperation),
          false);
    }
  }

  public Spliterator<RawPair<EdgeKey, LinkBagValue>> spliteratorEntriesBetween(
      final EdgeKey keyFrom,
      final boolean fromInclusive,
      final EdgeKey keyTo,
      final boolean toInclusive,
      final boolean ascSortOrder, AtomicOperation atomicOperation) {
    try {
      return executeOptimisticStorageRead(
          atomicOperation,
          () -> doSpliteratorEntriesBetween(keyFrom, fromInclusive, keyTo, toInclusive,
              ascSortOrder, atomicOperation),
          () -> doSpliteratorEntriesBetween(keyFrom, fromInclusive, keyTo, toInclusive,
              ascSortOrder, atomicOperation));
    } catch (final IOException e) {
      throw BaseException.wrapException(
          new StorageException(storage.getName(),
              "Error during iteration of btree [" + getName() + "]"),
          e, storage.getName());
    }
  }

  private Spliterator<RawPair<EdgeKey, LinkBagValue>> doSpliteratorEntriesBetween(
      final EdgeKey keyFrom, final boolean fromInclusive,
      final EdgeKey keyTo, final boolean toInclusive,
      final boolean ascSortOrder, AtomicOperation atomicOperation) {
    if (ascSortOrder) {
      return iterateEntriesBetweenAscOrder(keyFrom, fromInclusive, keyTo, toInclusive,
          atomicOperation);
    } else {
      return iterateEntriesBetweenDescOrder(keyFrom, fromInclusive, keyTo, toInclusive,
          atomicOperation);
    }
  }

  private Spliterator<RawPair<EdgeKey, LinkBagValue>> iterateEntriesMinorDesc(
      EdgeKey key, final boolean inclusive, AtomicOperation atomicOperation) {
    return new SpliteratorBackward(this, null, key, false, inclusive, atomicOperation);
  }

  private Spliterator<RawPair<EdgeKey, LinkBagValue>> iterateEntriesMinorAsc(
      EdgeKey key, final boolean inclusive, AtomicOperation atomicOperation) {
    return new SpliteratorForward(this, null, key, false,
        inclusive, atomicOperation);
  }

  private Spliterator<RawPair<EdgeKey, LinkBagValue>> iterateEntriesMajorAsc(
      EdgeKey key, final boolean inclusive, AtomicOperation atomicOperation) {
    return new SpliteratorForward(this, key, null, inclusive, false,
        atomicOperation);
  }

  private Spliterator<RawPair<EdgeKey, LinkBagValue>> iterateEntriesMajorDesc(
      EdgeKey key, final boolean inclusive, AtomicOperation atomicOperation) {
    return new SpliteratorBackward(this, key, null, inclusive, false,
        atomicOperation);
  }

  private Spliterator<RawPair<EdgeKey, LinkBagValue>> iterateEntriesBetweenAscOrder(
      EdgeKey keyFrom, final boolean fromInclusive, EdgeKey keyTo, final boolean toInclusive,
      AtomicOperation atomicOperation) {
    return new SpliteratorForward(this, keyFrom, keyTo, fromInclusive, toInclusive,
        atomicOperation);
  }

  private Spliterator<RawPair<EdgeKey, LinkBagValue>> iterateEntriesBetweenDescOrder(
      EdgeKey keyFrom, final boolean fromInclusive, EdgeKey keyTo, final boolean toInclusive,
      AtomicOperation atomicOperation) {
    return new SpliteratorBackward(this, keyFrom, keyTo, fromInclusive, toInclusive,
        atomicOperation);
  }

  void readForwardCursorBatch(EdgeKey startKey, boolean startInclusive, EdgeKey endKey,
      boolean endInclusive, EdgeKey lastKey, AtomicOperation atomicOperation,
      List<RawPair<EdgeKey, LinkBagValue>> batch) {
    var seekKey = lastKey != null ? lastKey : startKey;
    // An enclosing attempt uses the existing locked refill and owns page validation.
    if (seekKey == null || atomicOperation == null || !atomicOperation.isActive()
        || !readCache.supportsOptimisticReads()
        || atomicOperation.getOptimisticReadScope().isAttemptActive()) {
      readCursorBatch(startKey, startInclusive, endKey, endInclusive, true, lastKey,
          atomicOperation, batch);
      return;
    }

    try {
      if (!hasPages(atomicOperation)) {
        return;
      }
      executeOptimisticStorageRead(atomicOperation,
          () -> scanForwardOptimistic(seekKey, lastKey == null && startInclusive,
              endKey, endInclusive, atomicOperation, batch),
          () -> {
            batch.clear();
            readCursorBatchLocked(startKey, startInclusive, endKey, endInclusive, true,
                lastKey, atomicOperation, batch);
          });
    } catch (IOException e) {
      throw cursorReadFailure(e);
    }
  }

  private void scanForwardOptimistic(EdgeKey seekKey, boolean seekInclusive, EdgeKey endKey,
      boolean endInclusive, AtomicOperation op, List<RawPair<EdgeKey, LinkBagValue>> batch) {
    var scope = op.getOptimisticReadScope();
    long pageIndex = ROOT_INDEX;
    boolean seeking = true;
    for (int pages = 0; pages < FORWARD_CURSOR_PAGE_LIMIT; pages++) {
      if (pageIndex < ROOT_INDEX || pageIndex > Integer.MAX_VALUE
          || (seeking && pages >= MAX_PATH_LENGTH)) {
        throw OptimisticReadFailedException.INSTANCE;
      }
      var view = loadPageOptimistic(op, fileId, pageIndex);
      var bucket = new Bucket(view);
      boolean leaf = bucket.isLeaf();
      int size = bucket.size();
      int free = bucket.getFreePointer();
      if (free < CURSOR_BUCKET_HEADER_SIZE || free > view.buffer().limit()
          || size < 0 || size > (free - CURSOR_BUCKET_HEADER_SIZE) / Integer.BYTES
          || (!leaf && (!seeking || size == 0))) {
        throw OptimisticReadFailedException.INSTANCE;
      }

      int start = 0;
      if (seeking) {
        int slot = findCursorSlot(view, bucket, size, free, leaf, seekKey);
        int insertionSlot = slot >= 0 ? slot : -slot - 1;
        if (!leaf) {
          boolean right = slot >= 0 || insertionSlot == size;
          int childSlot = insertionSlot == size ? size - 1 : insertionSlot;
          int offset = cursorEntryOffset(view, bucket, childSlot, free);
          pageIndex = view.buffer().getInt(offset + (right ? Integer.BYTES : 0));
          scope.validateLastOrThrow();
          continue;
        }
        start = slot >= 0 && !seekInclusive ? slot + 1 : insertionSlot;
        seeking = false;
      }

      for (int i = start; i < size; i++) {
        int offset = cursorEntryOffset(view, bucket, i, free);
        var key = EdgeKeySerializer.INSTANCE.deserializeFromByteBufferObject(
            serializerFactory, offset, view.buffer());
        if (pastForwardEnd(key, endKey, endInclusive)) {
          return;
        }

        int keySize = EdgeKeySerializer.INSTANCE.getObjectSizeInByteBuffer(
            serializerFactory, offset, view.buffer());
        var value = LinkBagValueSerializer.INSTANCE.deserializeFromByteBufferObject(
            serializerFactory, offset + keySize, view.buffer());
        if (appendVisibleCursorEntry(key, value, op, batch)) {
          return;
        }
      }
      pageIndex = bucket.getRightSibling();
      scope.validateLastOrThrow();
      if (pageIndex == -1) {
        return;
      }
    }
    // A budget stop is not the end of the range, even if no visible entry was found.
    throw OptimisticReadFailedException.INSTANCE;
  }

  private int findCursorSlot(PageView view, Bucket bucket, int size, int free, boolean leaf,
      EdgeKey seekKey) {
    int low = 0;
    int high = size - 1;
    while (low <= high) {
      int mid = (low + high) >>> 1;
      int offset = cursorEntryOffset(view, bucket, mid, free);
      if (!leaf) {
        offset += 2 * Integer.BYTES;
      }
      var key = EdgeKeySerializer.INSTANCE.deserializeFromByteBufferObject(
          serializerFactory, offset, view.buffer());
      int cmp = key.compareTo(seekKey);
      if (cmp < 0) {
        low = mid + 1;
      } else if (cmp > 0) {
        high = mid - 1;
      } else {
        return mid;
      }
    }
    return -low - 1;
  }

  private static int cursorEntryOffset(PageView view, Bucket bucket, int slot, int free) {
    // Slots fit the validated table geometry. Keep the decoded offset local so a
    // concurrent change cannot replace it between the check and the entry read.
    int offset = bucket.getPointer(slot);
    if (offset < free || offset >= view.buffer().limit()) {
      throw OptimisticReadFailedException.INSTANCE;
    }
    return offset;
  }

  private static boolean pastForwardEnd(EdgeKey key, EdgeKey endKey, boolean inclusive) {
    if (endKey == null) {
      return false;
    }
    int cmp = key.compareTo(endKey);
    return cmp > 0 || (cmp == 0 && !inclusive);
  }

  // The caller supplies empty staging space for up to ten visible entries in physical key
  // order. The cursor publishes the batch only after success. An empty result means the
  // range or tree is exhausted, not just that one leaf has no visible entries.
  // Resume strictly past the last physical key, including its version timestamp.
  // Each scan page has its own pin (a hold that keeps the page resident).
  // Unchecked load failures propagate unchanged. A checked IOException is the cause of
  // a StorageException.
  // Unbounded starts use firstItem or lastItem, whose failure handling is tracked by YTDB-1680.
  void readCursorBatch(EdgeKey startKey, boolean startInclusive, EdgeKey endKey,
      boolean endInclusive, boolean forward, EdgeKey lastKey, AtomicOperation atomicOperation,
      List<RawPair<EdgeKey, LinkBagValue>> batch) {
    acquireSharedLock();
    try {
      if (!hasPagesLocked(atomicOperation)) {
        return;
      }
      readCursorBatchLocked(startKey, startInclusive, endKey, endInclusive, forward, lastKey,
          atomicOperation, batch);
    } catch (IOException e) {
      throw cursorReadFailure(e);
    } finally {
      releaseSharedLock();
    }
  }

  private BaseException cursorReadFailure(IOException e) {
    return BaseException.wrapException(
        new StorageException(storage.getName(), "Error during entity iteration"),
        e, storage.getName());
  }

  private void readCursorBatchLocked(EdgeKey startKey, boolean startInclusive, EdgeKey endKey,
      boolean endInclusive, boolean forward, EdgeKey lastKey, AtomicOperation atomicOperation,
      List<RawPair<EdgeKey, LinkBagValue>> batch) throws IOException {
    long pageIndex;
    int itemIndex;
    if (lastKey != null || startKey != null) {
      var position = findBucket(lastKey != null ? lastKey : startKey, atomicOperation);
      pageIndex = position.getPageIndex();
      itemIndex = position.getItemIndex();
      if (itemIndex < 0) {
        // A missing key gives the insertion slot. Backward scans start just before it.
        itemIndex = -itemIndex - (forward ? 1 : 2);
      } else if (lastKey != null || !startInclusive) {
        itemIndex += forward ? 1 : -1;
      }
    } else {
      var boundary = forward ? firstItem(atomicOperation) : lastItem(atomicOperation);
      if (boundary.isEmpty()) {
        return;
      }
      var position = boundary.get();
      pageIndex = position.getPageIndex();
      itemIndex = position.getItemIndex();
    }

    scanCursorLeaves(pageIndex, itemIndex, endKey, endInclusive, forward, atomicOperation, batch);
  }

  private void scanCursorLeaves(long pageIndex, int itemIndex, EdgeKey endKey,
      boolean endInclusive, boolean forward, AtomicOperation atomicOperation,
      List<RawPair<EdgeKey, LinkBagValue>> batch) throws IOException {
    int step = forward ? 1 : -1;
    while (pageIndex >= 0) {
      try (var cacheEntry = loadPageForRead(atomicOperation, fileId, pageIndex)) {
        var bucket = new Bucket(cacheEntry);
        int size = bucket.size();
        int start = forward ? itemIndex : Math.min(itemIndex, size - 1);
        for (int i = start; i >= 0 && i < size; i += step) {
          var entry = bucket.getEntry(i, serializerFactory);
          var key = entry.getKey();
          if (endKey != null) {
            int cmp = forward ? key.compareTo(endKey) : endKey.compareTo(key);
            if (cmp > 0 || (cmp == 0 && !endInclusive)) {
              return;
            }
          }

          if (appendVisibleCursorEntry(key, entry.getValue(), atomicOperation, batch)) {
            return;
          }
        }
        pageIndex = forward ? bucket.getRightSibling() : bucket.getLeftSibling();
        // Backward scans enter a sibling at its last slot, once its size is known.
        itemIndex = forward ? 0 : Integer.MAX_VALUE;
      }
    }
  }

  private boolean appendVisibleCursorEntry(EdgeKey key, LinkBagValue value, AtomicOperation op,
      List<RawPair<EdgeKey, LinkBagValue>> batch) {
    if (op != null) {
      var visible = resolveVisibleEntry(key, value, op);
      if (visible == null) {
        return false;
      }
      value = visible.second();
    }
    // Keep the physical key even when an older version supplies the value.
    batch.add(new RawPair<>(key, value));
    return batch.size() == CURSOR_BATCH_SIZE;
  }
}
