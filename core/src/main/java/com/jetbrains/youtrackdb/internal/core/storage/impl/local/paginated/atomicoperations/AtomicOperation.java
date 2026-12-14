package com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations;

import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.index.engine.HistogramDeltaHolder;
import com.jetbrains.youtrackdb.internal.core.index.engine.IndexCountDeltaHolder;
import com.jetbrains.youtrackdb.internal.core.storage.cache.CacheEntry;
import com.jetbrains.youtrackdb.internal.core.storage.cache.OptimisticReadScope;
import com.jetbrains.youtrackdb.internal.core.storage.collection.CollectionPositionMapBucket.PositionEntry;
import com.jetbrains.youtrackdb.internal.core.storage.collection.SnapshotKey;
import com.jetbrains.youtrackdb.internal.core.storage.collection.VisibilityKey;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.PureAdditionRanges;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsTable.AtomicOperationsSnapshot;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.base.StorageComponent;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.LogSequenceNumber;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.PageOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.WriteAheadLog;
import com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3.BTreeFileStates;
import com.jetbrains.youtrackdb.internal.core.storage.ridbag.ridbagbtree.EdgeSnapshotKey;
import com.jetbrains.youtrackdb.internal.core.storage.ridbag.ridbagbtree.EdgeVisibilityKey;
import com.jetbrains.youtrackdb.internal.core.storage.ridbag.ridbagbtree.LinkBagValue;
import it.unimi.dsi.fastutil.ints.IntSet;
import java.io.IOException;
import java.util.Map;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;

public interface AtomicOperation {

  enum RecordCacheEffect {
    CONTENT, VERSION, REMOVE
  }

  void stageRecordCacheWrite(RecordId id, RecordCacheEffect effect, byte type);

  void markRecordCacheWriteFailed();

  void stageRecordCacheRetire();

  void finishRecordCacheWrites(AbstractStorage storage, CommitResult result);

  @Nonnull
  AtomicOperationsSnapshot getAtomicOperationsSnapshot();

  void deactivate();

  /**
   * Validates commit prerequisites before persist hooks or commit WAL can run.
   * A validation failure may set the operation's rollback flag.
   */
  void validateCommit();

  long getCommitTs();

  long getCommitTsUnsafe();

  void startToApplyOperations(long commitTs);

  CacheEntry loadPageForWrite(long fileId, long pageIndex, int pageCount, boolean verifyChecksum)
      throws IOException;

  CacheEntry loadPageForRead(long fileId, long pageIndex) throws IOException;

  void addMetadata(AtomicOperationMetadata<?> metadata);

  AtomicOperationMetadata<?> getMetadata(String key);

  /**
   * Allocates a fresh page at the given {@code pageIndex} and registers an in-progress
   * overlay for it, returning a {@code CacheEntry} usable inside this atomic operation.
   * <b>Cross-engine asymmetry: allocator-only on disk; eager-install total on in-memory.</b>
   * On the disk engine the contract is strictly allocator-only — callers targeting a
   * {@code pageIndex} below the committed file size raise {@link IllegalStateException};
   * use {@link #loadPageForWrite} for existing pages. The in-memory engine eagerly installs
   * the page in {@code MemoryFile} at allocation time and bypasses the below-floor check
   * so a TX rollback's cache-resident orphans can be re-used by the next TX; see
   * "Per-engine behavior" below.
   *
   * <p>The caller states the target pageIndex up front (typically computed from the
   * component's logical page count, e.g. {@code entryPoint.pagesSize + 1}). On the disk
   * engine the page is &quot;new&quot; iff the file was booked in this same TX or
   * {@code pageIndex >= writeCache.getFilledUpTo(fileId)}; otherwise the strict guard
   * fires.
   *
   * <p>If the page is already part of this operation's local page-change overlay (because
   * it was previously loaded for write or allocated earlier in the same TX), the existing
   * {@link CacheEntryChanges} is returned so callers see a stable overlay across repeated
   * accesses inside the same atomic operation. The early-return short-circuits the
   * allocator-only guard for idempotent re-entry.
   *
   * <p><b>Per-engine behavior.</b>
   *
   * <ul>
   *   <li><b>Disk engine.</b> The returned overlay is stub-shaped: the delegate wraps a
   *       {@link com.jetbrains.youtrackdb.internal.core.storage.cache.CachePointer} with a
   *       {@code null} native pointer. The real cache slot is materialized at commit time
   *       inside {@code commitChanges}'s pageChangesMap replay loop, which calls
   *       {@code readCache.loadOrAddForWrite} for each new-page entry. Disk-engine callers
   *       therefore must not read page bytes through the returned entry before commit; the
   *       {@code CacheEntryChanges} overlay buffers writes via {@code changes} and the
   *       materialised slot picks them up.
   *   <li><b>In-memory engine.</b> The page is eagerly installed in {@code MemoryFile} via
   *       the in-memory total cache primitive at allocation time, so the returned overlay
   *       carries a non-null buffer immediately and reads through it before commit are
   *       legal. Eager install is required because the in-memory engine's read-cache
   *       wrappers are non-total ({@code null}-on-miss); without it the commit-time replay
   *       loop would find no slot to apply page changes against. The strict below-floor
   *       guard is bypassed on this engine — a rolled-back TX leaves its eagerly-installed
   *       pages in {@code MemoryFile} (the cache is not rolled back), and the next TX must
   *       be allowed to re-allocate the same logical pageIndex without tripping
   *       {@code IllegalStateException}.
   * </ul>
   *
   * @param fileId    the file ID; must be open and registered with this operation
   * @param pageIndex zero-based page index to allocate; must be non-negative. On the disk
   *     engine it must target a page that does not yet exist in the committed file
   *     (otherwise {@link IllegalStateException}); the in-memory engine accepts any
   *     non-negative index to support rollback-orphan re-use.
   * @return a {@link CacheEntry} (a {@code CacheEntryChanges} overlay) positioned at the
   *     target page; never {@code null}
   * @throws IOException if the underlying cache primitive fails
   * @throws IllegalStateException on the disk engine when {@code pageIndex} is below the
   *     committed file size and no prior overlay exists for it; the in-memory engine
   *     bypasses this check for rollback-orphan re-use
   * @apiNote <b>Per-component-lock contract.</b> Callers MUST hold the per-component
   *     exclusive lock on the {@code StorageComponent} that owns {@code fileId}, acquired
   *     via {@code AtomicOperationsManager.executeInsideComponentOperation} /
   *     {@code calculateInsideComponentOperation} (which internally call {@code
   *     acquireExclusiveLockTillOperationComplete}). The per-component lock is what
   *     serialises two concurrent transactions that share the same {@code fileId} on the
   *     same component &mdash; without it, both transactions can race past the snapshot
   *     read of the file's logical page count and pass the same {@code pageIndex} to this
   *     method, tripping {@link IllegalStateException} on the disk engine (and reproducing
   *     the {@code "Page X:Y was allocated in other thread"} cascade at the cache layer).
   *     The contract propagates one layer down: the cache primitive that this method
   *     ultimately calls ({@code WriteCache.loadOrAdd} on the extend / gap-fill branches)
   *     carries the same precondition; see {@code WriteCache#loadOrAdd}'s {@code @apiNote}
   *     for the cache-layer phrasing.
   *
   *     <p>Production-reachable hot paths that share a {@code fileId} across concurrent
   *     transactions &mdash; {@code CollectionPositionMapV2.allocate} (wrapped by {@code
   *     PaginatedCollectionV2.allocatePosition}), {@code
   *     PaginatedCollectionV2.allocateNewPage}, and {@code
   *     IndexHistogramManager.writeSnapshotToPage} &mdash; are pinned by the {@code
   *     ProductionAllocatorConcurrencyMTTest} suite under {@code
   *     core/src/test/.../storage/impl/local/paginated/atomicoperations/}.
   *
   *     <p><b>Coverage shape of the MT pins.</b> The CPMV2 / PCV2 entry points hold
   *     TWO locks at the allocator site: the AOM per-component lock and an inner
   *     {@code acquireExclusiveLock()} on the same {@code SharedResourceAbstract}
   *     instance (a reentrant {@link java.util.concurrent.locks.ReentrantReadWriteLock}).
   *     Reentrancy makes the inner call a no-op while the AOM lock is held. The MT
   *     pin therefore only fails on a "both-locks-dropped" regression &mdash; a
   *     single-direction regression that drops only the AOM-level wrap (the
   *     documented contract above) is masked by the inner reentrant lock, because
   *     it still serialises the two threads independently. The IHM
   *     ({@code IndexHistogramManager.writeSnapshotToPage}) caller is single-locked
   *     (AOM only), so a regression at the AOM layer there fails the suite without
   *     ambiguity. Component initialisers that run once per index/component
   *     lifecycle (e.g. {@code BTree.create}, {@code SharedLinkBagBTree.splitRootBucket})
   *     are not reachable from concurrent session-level transactions and rely on the
   *     same per-component-lock contract rather than on a dedicated MT regression gate.
   */
  CacheEntry allocatePageForWrite(long fileId, long pageIndex) throws IOException;

  void releasePageFromRead(CacheEntry cacheEntry);

  void releasePageFromWrite(CacheEntry cacheEntry) throws IOException;

  long filledUpTo(long fileId);

  /**
   * Registers a new file with an explicit non-durability flag.
   *
   * @param fileName    the file name to register
   * @param nonDurable  if true, the file is non-durable (no WAL, no DWL, no fsync)
   * @return the file ID assigned to the new file
   */
  long addFile(String fileName, boolean nonDurable) throws IOException;

  /**
   * Registers a new durable file. Delegates to {@link #addFile(String, boolean)} with
   * {@code nonDurable = false}.
   */
  default long addFile(String fileName) throws IOException {
    return addFile(fileName, false);
  }

  /**
   * Creates a file with a supplied identity. The caller must hold the storage state write
   * lock through booking and commit. Reconstruction permission requires a rebuildable
   * auxiliary role of an established live owner. Any rejection makes the operation rollback-only.
   */
  long addFile(String fileName, long expectedId, boolean nonDurable,
      boolean reconstructAuxiliary) throws IOException;

  /** Opens only a matching registered identity, including this operation's pending state. */
  long loadFile(String fileName, long expectedId) throws IOException;

  /** Checks actual presence after validating the registered and operation-local identity. */
  boolean isFileExists(String fileName, long expectedId);

  long loadFile(String fileName) throws IOException;

  void deleteFile(long fileId) throws IOException;

  boolean isFileExists(String fileName);

  long fileIdByName(String name);

  enum ComponentLockMode {
    SHARED, EXCLUSIVE
  }

  @Nullable ComponentLockMode lockedObjectMode(String lockName);

  void addLockedObject(String lockName, ComponentLockMode mode);

  void rollbackInProgress();

  boolean isRollbackInProgress();

  LogSequenceNumber commitChanges(long commitTs, WriteAheadLog writeAheadLog) throws IOException;

  Iterable<String> lockedObjects();

  /** Tracks a locked StorageComponent so it can be released at operation end. */
  void addLockedComponent(StorageComponent component);

  /** Enables distinct-page accounting for subsequent page accesses. Disabled by default. */
  void enablePageTracking();

  /** Returns the distinct pages touched after tracking was enabled, or zero before then. */
  int touchedPagesCount();

  /**
   * Enforces the one-collection contract of caller-owned record writes. Future multi-collection
   * support must acquire collection locks in ascending identifier order before any mutation.
   */
  void validateRecordCollectionLockOrder(int collectionId);

  /** Returns the StorageComponents locked by this operation. */
  Iterable<StorageComponent> lockedComponents();

  void addDeletedRecordPosition(final int collectionId, final int pageIndex,
      final int recordPosition);

  IntSet getBookedRecordPositions(final int collectionId, final int pageIndex);

  /**
   * Buffers a snapshot entry locally. The entry is flushed to the shared snapshot index
   * during {@link #commitChanges(long, WriteAheadLog)}, before page changes are applied.
   */
  void putSnapshotEntry(SnapshotKey key, PositionEntry value);

  /**
   * Retrieves a snapshot entry, checking the local buffer first, then the shared index.
   *
   * @return the entry, or {@code null} if not found in either layer
   */
  PositionEntry getSnapshotEntry(SnapshotKey key);

  /**
   * Returns entries from both the local buffer and the shared snapshot index in the range
   * {@code [fromInclusive, toInclusive]} in <b>descending</b> key order. Local buffer
   * entries shadow shared entries with the same key. The returned iterable is lazy — shared
   * map entries are not copied.
   */
  Iterable<Map.Entry<SnapshotKey, PositionEntry>> snapshotSubMapDescending(
      SnapshotKey fromInclusive, SnapshotKey toInclusive);

  /**
   * Buffers a visibility entry locally. The entry is flushed to the shared visibility index
   * during {@link #commitChanges(long, WriteAheadLog)}, before page changes are applied.
   */
  void putVisibilityEntry(VisibilityKey key, SnapshotKey value);

  /**
   * Checks whether a visibility entry exists, checking the local buffer first, then the
   * shared index.
   */
  boolean containsVisibilityEntry(VisibilityKey key);

  /**
   * Returns the histogram delta holder for this transaction, or {@code null}
   * if no histogram operations have occurred in this transaction yet.
   */
  @javax.annotation.Nullable HistogramDeltaHolder getHistogramDeltas();

  /**
   * Returns the histogram delta holder for this transaction, creating it
   * lazily if absent. Used by {@code IndexHistogramManager.onPut/onRemove}
   * to accumulate per-engine deltas within the transaction scope.
   */
  @Nonnull
  HistogramDeltaHolder getOrCreateHistogramDeltas();

  void stagePureAddition(PureAdditionRanges.Addition addition);

  void publishPureAdditions(AbstractStorage storage);

  /**
   * Returns the index count delta holder for this transaction, or
   * {@code null} if no index count operations have occurred yet.
   */
  @Nullable IndexCountDeltaHolder getIndexCountDeltas();

  /**
   * Returns the index count delta holder for this transaction, creating it
   * lazily if absent. Used by index engine put/remove methods to accumulate
   * per-engine count deltas within the transaction scope.
   */
  @Nonnull
  IndexCountDeltaHolder getOrCreateIndexCountDeltas();

  /** The outcome of applying an atomic operation, independent of later table publication. */
  enum CommitResult {
    APPLIED,
    /** The operation ended without a commit step or page apply. Table rollback may fail. */
    ROLLED_BACK, IN_DOUBT
  }

  @FunctionalInterface
  interface CommitResultCallback {
    /** Receives one result before component unlock. Do not use the ended operation or throw. */
    void accept(long fileId, CommitResult result);
  }

  /**
   * Registers one callback for a file after admission as a writer and before the operation ends.
   * Rejects a second registration for the same normalized file ID. The callback receives the
   * storage-qualified ID if the storage has its own ID, as for page access.
   */
  void registerCommitResult(long fileId, @Nonnull CommitResultCallback callback);

  /** Ends callback registration and delivers the result. For use by the operation manager only. */
  void publishCommitResult(CommitResult result);

  /** Marks new files before the commit can expose them in the shared cache. */
  default void beginBTreeFileLifecycle(BTreeFileStates.Registry registry) {
  }

  /** Reports the outcome of file creation, deletion and replacement to the state registry. */
  default void finishBTreeFileLifecycle(BTreeFileStates.Registry registry, CommitResult result) {
  }

  /** Discards remembered state for files touched by an uncertain apply or a failed report. */
  default void invalidateBTreeFileLifecycle(BTreeFileStates.Registry registry) {
  }

  // --- Edge snapshot methods (parallel to collection snapshot methods above) ---

  /**
   * Buffers an edge snapshot entry locally. The entry is flushed to the shared edge snapshot
   * index during {@link #commitChanges(long, WriteAheadLog)}, before page changes are applied.
   */
  void putEdgeSnapshotEntry(EdgeSnapshotKey key, LinkBagValue value);

  /**
   * Retrieves an edge snapshot entry, checking the local buffer first, then the shared index.
   *
   * @return the entry, or {@code null} if not found in either layer
   */
  LinkBagValue getEdgeSnapshotEntry(EdgeSnapshotKey key);

  /**
   * Returns edge snapshot entries from both the local buffer and the shared edge snapshot index
   * in the range {@code [fromInclusive, toInclusive]} in <b>descending</b> key order. Local
   * buffer entries shadow shared entries with the same key. The returned iterable is lazy.
   */
  Iterable<Map.Entry<EdgeSnapshotKey, LinkBagValue>> edgeSnapshotSubMapDescending(
      EdgeSnapshotKey fromInclusive, EdgeSnapshotKey toInclusive);

  /**
   * Buffers an edge visibility entry locally. The entry is flushed to the shared edge
   * visibility index during {@link #commitChanges(long, WriteAheadLog)}.
   */
  void putEdgeVisibilityEntry(EdgeVisibilityKey key, EdgeSnapshotKey value);

  /**
   * Checks whether an edge visibility entry exists, checking the local buffer first, then the
   * shared index.
   */
  boolean containsEdgeVisibilityEntry(EdgeVisibilityKey key);

  /**
   * Registers a logical page operation with this atomic operation. The operation is accumulated
   * in the page's {@link CacheEntryChanges} and flushed to WAL at component operation boundaries.
   * The page must already be loaded for write (CacheEntryChanges must exist).
   *
   * <p>Default no-op for non-tracking implementations (e.g., read-only operations).
   */
  default void registerPageOperation(long fileId, long pageIndex, PageOperation op) {
    // no-op by default
  }

  /**
   * Flushes all pending logical page operations to the WAL. Called at component operation
   * boundaries by {@code AtomicOperationsManager.executeInsideComponentOperation()}.
   *
   * <p>Default no-op for non-tracking implementations.
   */
  default void flushPendingOperations() throws IOException {
    // no-op by default
  }

  @SuppressWarnings("unused")
  boolean isActive();

  /**
   * Returns whether this atomic operation has uncommitted WAL changes for the given page.
   * Used by the optimistic read path to force a fallback to the CAS-pinned path when
   * the current transaction has in-progress modifications for the requested page,
   * ensuring optimistic reads never return stale committed data.
   *
   * @param fileId    the file ID
   * @param pageIndex the page index within the file
   * @return true if this operation has local changes for the page
   */
  boolean hasChangesForPage(long fileId, long pageIndex);

  /** Returns whether this operation added, deleted, or reused the file. */
  boolean hasFileLifecycleChange(long fileId);

  /**
   * Returns the optimistic read scope for accumulating page stamps during multi-page
   * optimistic reads. The scope is reused across attempts within the same operation.
   *
   * <p>Default implementation throws UnsupportedOperationException as a defensive guard
   * for any external implementations that don't support optimistic reads.
   */
  default OptimisticReadScope getOptimisticReadScope() {
    throw new UnsupportedOperationException(
        "Optimistic read scope not supported by " + getClass().getSimpleName());
  }
}
