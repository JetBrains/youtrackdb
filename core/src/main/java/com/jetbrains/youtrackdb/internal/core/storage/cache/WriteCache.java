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

package com.jetbrains.youtrackdb.internal.core.storage.cache;

import com.jetbrains.youtrackdb.internal.common.types.ModifiableBoolean;
import com.jetbrains.youtrackdb.internal.core.command.CommandOutputListener;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.BackgroundExceptionListener;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.PageIsBrokenListener;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileIdentity;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.LogSequenceNumber;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import javax.annotation.Nullable;

public interface WriteCache {

  /**
   * Adds listener which is called by cache if corruption of file page is detected.
   */
  void addPageIsBrokenListener(PageIsBrokenListener listener);

  /**
   * Removes listener which is called by cache if corruption of file page is detected.
   */
  @SuppressWarnings("unused")
  void removePageIsBrokenListener(PageIsBrokenListener listener);

  long bookFileId(String fileName);

  /** A booking and an idempotent release of only the reservation acquired by this call. */
  record FileBooking(long fileId, Runnable release) {
  }

  /** Legacy and memory caches keep their existing session-scoped booking lifecycle. */
  default FileBooking bookFileIdWithOwnership(String name, @Nullable Long suppliedId,
      boolean reconstructAuxiliary) {
    long booked = suppliedId == null ? bookFileId(name)
        : bookFileId(name, suppliedId, reconstructAuxiliary);
    return new FileBooking(booked, () -> {
    });
  }

  /** Whether this cache uses logical page files without the name-id map. */
  default boolean usesLogicalPageFiles() {
    return false;
  }

  /**
   * Books a positive supplied internal id without creating or changing a backing file.
   * The caller holds storage creation exclusion through insertion. Normal creation rejects
   * every existing pair, including negative bookings. Reconstruction permission is only for
   * a rebuildable auxiliary role of an explicitly established live owner, never a link-bag.
   * The name must be a strict layout 30 logical name for a free-space map, dirty-page bit set
   * or histogram. It permits only a matching negative pair without a backing file.
   * Disk caches retain deletion entries, so strict creation rejects them. Memory caches remove
   * registrations on deletion, so strict creation may book the deleted name and id again.
   */
  default long bookFileId(String fileName, long fileId, boolean reconstructAuxiliary) {
    throw new UnsupportedOperationException("Supplied-id booking is not supported");
  }

  /**
   * Non-mutating registration view. Returns null for absence, a positive internal id for
   * a live registration, or a negative internal id for deletion or booking state.
   * Unlike fileIdByName this view does not hide a wrong negative registration.
   * Memory caches retain negative bookings but return null after deletion.
   */
  @Nullable default Integer registeredFileId(String fileName) {
    throw new UnsupportedOperationException("Registration inspection is not supported");
  }

  /**
   * Registers new file in write cache and returns file id assigned to this file.
   *
   * <p>File id consist of two parts:
   *
   * <ol>
   *   <li>Internal id is permanent and can not be changed during life of storage {@link
   *       #internalFileId(long)}
   *   <li>Write cache id which is changed between storage open/close cycles
   * </ol>
   *
   * <p>If file with the same name is deleted and then new file is created this file with have the
   * same internal id.
   *
   * @param fileName Name of file to register inside storage.
   * @return Id of registered file
   */
  long loadFile(String fileName) throws IOException;

  /**
   * Admits a present expected disk file without creating it or persisting registration.
   * The caller owns storage lifecycle write exclusion. Missing roles remain absent so their
   * component load paths retain required-file failure and auxiliary reconstruction policy.
   * Repeated admission preserves logical extents and is safe during restore reseeding.
   */
  default boolean admitExpectedFile(PageFileIdentity identity) throws IOException {
    throw new UnsupportedOperationException("Expected-file admission is not supported");
  }

  /**
   * Admits a required configured file after recovery. If definitely absent, registers it with
   * zero pages and no backing file. The caller owns storage lifecycle write exclusion and must
   * establish that the component can open this role without pages.
   */
  default boolean admitExpectedFileOrRegisterEmpty(PageFileIdentity identity) throws IOException {
    throw new UnsupportedOperationException("Configured empty-file admission is not supported");
  }

  enum RecoveryFilePermission {
    OPEN_ONLY, REPLAY_CREATE, RESTORE
  }

  /**
   * Resolves a computed disk identity before inventory hydration without using the name-id map.
   * Layout 31 orders resolution with first page writes. OPEN_ONLY returns false for an absent
   * file. REPLAY_CREATE authorizes creation from a complete creating WAL unit. RESTORE authorizes
   * creation after archive admission. The creating forms reuse registered published handles
   * and throw IOException if the path is not visible. Resolution refuses an unowned pending path.
   * Creation of a pending file publishes its disk presence without publishing any written pages.
   */
  default boolean resolveRecoveryFile(
      @Nullable String fileName, long fileId, RecoveryFilePermission permission)
      throws IOException {
    throw new UnsupportedOperationException("Identity recovery is not supported");
  }

  /** Empties any unregistered page file before admitting the full backup entry. */
  default void resolveFullRestoreFile(String fileName, long fileId) throws IOException {
    throw new UnsupportedOperationException("Full restore file replacement is not supported");
  }

  /** Carries the complete creating-unit dependency. Legacy implementations keep eager routing. */
  default long addFile(String fileName, long fileId, boolean nonDurable,
      LogSequenceNumber creationLsn) throws IOException {
    return addFile(fileName, fileId, nonDurable);
  }

  long addFile(String fileName) throws IOException;

  long addFile(String fileName, long fileId) throws IOException;

  /**
   * Registers a new file in the write cache with an explicit non-durability flag.
   *
   * <p>Non-durable files participate in the normal page cache lifecycle (load, store, flush to
   * disk, evict) but opt out of WAL logging, double-write log protection, and fsync. They are
   * automatically deleted on crash recovery.
   *
   * @param fileName Name of file to register inside storage.
   * @param fileId Id to assign to the file.
   * @param nonDurable If true, the file is registered as non-durable.
   * @return Id of registered file
   */
  default long addFile(String fileName, long fileId, boolean nonDurable) throws IOException {
    return addFile(fileName, fileId);
  }

  /**
   * Returns whether the given file is registered as non-durable.
   *
   * <p>Non-durable files opt out of WAL logging, double-write log protection, and fsync.
   *
   * @param fileId External file id to check.
   * @return true if the file is non-durable, false otherwise.
   */
  default boolean isNonDurable(long fileId) {
    return false;
  }

  /**
   * Returns id associated with given file or value &lt; 0 if such file does not exist.
   *
   * @param fileName File name id of which has to be returned.
   * @return id associated with given file or value &lt; 0 if such file does not exist.
   */
  long fileIdByName(String fileName);

  boolean checkLowDiskSpace() throws IOException;

  /**
   * Forces durable data files and flushes the WAL without removing WAL segments.
   * The caller owns the WAL cut and must perform it only after this method succeeds.
   */
  void syncDataFiles() throws IOException;

  void flushTillSegment(long segmentId);

  boolean exists(String fileName);

  boolean exists(long fileId);

  /**
   * Tests whether the backing file of a registered or logically live file exists on disk.
   * This query does not find unregistered leftover files. Memory caches use their live inventory.
   * Callers must check identity and logical membership separately. This query does not admit or
   * create a file.
   */
  default boolean physicalFileExists(long fileId) {
    return exists(fileId);
  }

  void restoreModeOn() throws IOException;

  void restoreModeOff();

  /** Installs crash-replay provenance on the calling thread. Null clears it. */
  default void setRecoveryPageContext(RecoveryPageContext context) {
  }

  void store(long fileId, long pageIndex, CachePointer dataPointer);

  void checkCacheOverflow() throws InterruptedException;

  /**
   * @deprecated Use {@link #loadIfPresent(long, long, boolean)} for silent (non-extending) reads
   *     or {@link #loadOrAdd(long, long, boolean)} for allocating reads. This method carries the
   *     {@code cacheHit} out-parameter that the new primitives drop; it has no remaining
   *     production callers as of the read-cache concurrency fix. The legacy allocator that
   *     pre-published the new {@code pageIndex} before the cache entry was installed has been
   *     deleted; this overload is the only remaining legacy read primitive and will be deleted
   *     alongside the read-side API consolidation.
   */
  @Deprecated
  CachePointer load(
      long fileId, long startPageIndex, ModifiableBoolean cacheHit, boolean verifyChecksums)
      throws IOException;

  /**
   * Non-extending probe: returns the existing on-disk (or dirty-write-cache) page for
   * {@code (fileId, pageIndex)} if one exists, otherwise {@code null}. Unlike {@link #load} this
   * method drops the {@code cacheHit} out-parameter (the silent read path does not track cache
   * hits) and unlike {@link #loadOrAdd} it never extends the file or stamps a fresh empty buffer
   * on miss &mdash; it is the read-only probe primitive used by
   * {@code LockFreeReadCache.silentLoadForRead} for diagnostic readers (e.g. backup,
   * restore-mode probes) that must observe a page only if it already exists. Implementations
   * must preserve the dirty-page-priority order documented on {@link #load}: a more recent
   * dirty pointer in the write cache shadows an older on-disk version.
   *
   * @param fileId external file id of the target page
   * @param pageIndex zero-based page index inside that file
   * @param verifyChecksums whether checksum verification is enforced on the load branch
   * @return a {@link CachePointer} positioned at the target page, or {@code null} if the page
   *     does not exist on disk and is not in the dirty-write map
   * @throws IOException if the underlying disk I/O fails
   */
  CachePointer loadIfPresent(long fileId, long pageIndex, boolean verifyChecksums)
      throws IOException;

  /**
   * Total page-access primitive: returns a usable {@link CachePointer} for the given
   * {@code (fileId, pageIndex)} regardless of whether the page already exists on disk.
   *
   * <p>The method dispatches to one of three branches depending on whether
   * {@code pageIndex} is less than, equal to, or greater than the current in-memory file
   * size (in pages):
   * <ul>
   *   <li><b>Load existing</b> ({@code pageIndex < currentSize}) &mdash; returns the
   *       existing on-disk (or dirty-write-cache) page. On the disk engine this acquires
   *       the per-{@link com.jetbrains.youtrackdb.internal.core.storage.cache.local.PageKey}
   *       shared {@code lockManager} lock (same policy as the legacy {@code load});
   *       the in-memory engine has no equivalent lock.</li>
   *   <li><b>One-page extend</b> ({@code pageIndex == currentSize}) &mdash; atomically
   *       extends the file by one page via {@code AsyncFile.allocateSpace}, submits an
   *       {@link com.jetbrains.youtrackdb.internal.core.storage.cache.local.EnsurePageIsValidInFileTask}
   *       on the single-threaded FIFO {@code wowCacheFlushExecutor}, and returns a
   *       freshly-allocated magic-stamped empty {@link CachePointer}.
   *       The {@code lockManager} shared lock is <b>not</b> taken on this branch: the
   *       freshly-installed pointer is published only after the caller's outer
   *       {@code data.compute} segment write lock releases it.</li>
   *   <li><b>Multi-page gap-fill</b> ({@code pageIndex > currentSize}; recovery only)
   *       &mdash; allocates space for the entire gap in one batched call, submits one
   *       {@code EnsurePageIsValidInFileTask} per gap page in {@code [currentSize,
   *       pageIndex]}, and returns only the target page's {@link CachePointer}. Gap-fill
   *       is the recovery-only branch; callers under normal operation always target
   *       {@code pagesSize + 1} (from the component's {@code entryPoint}), so
   *       {@code pageIndex > currentSize} can only occur during WAL replay.
   *       The {@code lockManager} shared lock is not taken here either, for the same
   *       reason as the extend branch.</li>
   * </ul>
   *
   * <p><b>Caller precondition.</b> For the disk engine: the segment write lock for the
   * {@code (fileId, pageIndex)} key must be held by the caller &mdash; that is, the call
   * must originate from inside a {@code LockFreeReadCache.data.compute} lambda. The
   * in-memory engine ({@code DirectMemoryOnlyDiskCache}) enforces its own install-or-fetch
   * atomicity via {@code MemoryFile.loadOrAddPage} without a segment lock.
   *
   * <p><b>Totality contract.</b> The method never returns {@code null} for any open,
   * non-deleted file. An {@link IllegalArgumentException} is thrown &mdash; not a null
   * return &mdash; if the file has been concurrently deleted or was never registered;
   * that is a caller-bug signal. Any {@link java.io.IOException} from the underlying disk
   * I/O propagates raw.
   *
   * <p><b>Runtime invariant.</b> Under normal (non-recovery) operation the caller computes
   * the target {@code pageIndex} from {@code entryPoint.pagesSize + 1}: the logical page
   * count on the component's {@code EntryPoint} metadata page, which is bumped only on
   * commit inside the same WAL atomic unit. This guarantees {@code pageIndex ==
   * currentSize} on the extend branch; the gap-fill branch is structurally unreachable
   * until the write-side API collapse rewires the WAL replay loops.
   *
   * <p><b>FIFO + monotonic submission.</b> {@code EnsurePageIsValidInFileTask} submissions
   * for a given {@code fileId} are monotonically increasing in {@code pageIndex} by
   * construction (the per-component lock serializes concurrent allocators). Combined with
   * the single-threaded FIFO executor, this guarantees that every gap page in
   * {@code [old_size, pageIndex]} is stamped in order; no interior zero page can survive
   * across a crash. See design.md §"Crash safety" for the three crash scenarios and
   * their walk-throughs.
   *
   * @param fileId external file id of the target page
   * @param pageIndex zero-based page index inside that file; must be &ge; 0
   * @param verifyChecksums whether checksum verification is enforced on the load branch
   * @return a non-null {@link CachePointer} positioned at the target page
   * @throws IllegalArgumentException if {@code pageIndex < 0} or the file is deleted /
   *     never registered
   * @throws IOException if the underlying disk I/O fails
   * @apiNote <b>Per-component-lock contract on the extend / gap-fill branches.</b>
   *     Callers reaching the extend or gap-fill branch (i.e. allocating a fresh
   *     {@code (fileId, pageIndex)}) MUST hold the per-component exclusive lock on the
   *     {@code StorageComponent} that owns {@code fileId}, acquired via {@code
   *     AtomicOperationsManager.executeInsideComponentOperation} /
   *     {@code calculateInsideComponentOperation} (which internally call {@code
   *     acquireExclusiveLockTillOperationComplete}). The per-component lock is what
   *     serialises two concurrent transactions that share the same {@code fileId} on the
   *     same component — without it, both transactions can race past the snapshot read of
   *     the file's logical page count and submit the same {@code pageIndex} to this method,
   *     tripping {@link IllegalStateException} from the cache's allocator-uniqueness check
   *     ({@code "Page X:Y was allocated in other thread"}).
   *
   *     <p>Production-reachable hot paths that share a {@code fileId} across concurrent
   *     transactions — {@code CollectionPositionMapV2.allocate} (wrapped by {@code
   *     PaginatedCollectionV2.allocatePosition}), {@code
   *     PaginatedCollectionV2.allocateNewPage}, and {@code
   *     IndexHistogramManager.writeSnapshotToPage} — are pinned by the {@code
   *     ProductionAllocatorConcurrencyMTTest} suite under {@code
   *     core/src/test/.../storage/impl/local/paginated/atomicoperations/}.
   *
   *     <p><b>Coverage shape of the MT pins.</b> The CPMV2 / PCV2 entry points
   *     ({@code PaginatedCollectionV2.allocatePosition},
   *     {@code PaginatedCollectionV2.createRecord} on the {@code allocateNewPage} branch)
   *     hold TWO locks at the allocator site: the AOM per-component lock acquired by
   *     {@code calculateInsideComponentOperation}, and an inner
   *     {@code acquireExclusiveLock()} on the same {@code SharedResourceAbstract}
   *     instance. Reentrancy makes the inner call a no-op while the AOM lock is held.
   *     The MT pin therefore only fails on a "both-locks-dropped" regression — a
   *     single-direction regression that drops only the AOM-level wrap (the documented
   *     contract above) is masked by the inner {@code acquireExclusiveLock}, because
   *     the inner per-component {@link java.util.concurrent.locks.ReentrantReadWriteLock}
   *     still serialises the two threads and the test passes even though the contract
   *     has been broken at the AOM layer. The IHM
   *     ({@code IndexHistogramManager.writeSnapshotToPage}) caller is single-locked
   *     (AOM only, via {@code acquireExclusiveLockTillOperationComplete} directly), so
   *     a regression at the AOM layer there fails the suite without ambiguity.
   *     Component initialisers that run once per index/component lifecycle (e.g.
   *     {@code BTree.create}, {@code SharedLinkBagBTree.splitRootBucket}) are not
   *     reachable from concurrent session-level transactions and rely on the same
   *     per-component-lock contract rather than on a dedicated MT regression gate.
   *
   *     <p>Load-branch ({@code pageIndex < currentSize}) callers do not require the
   *     per-component lock for safety from this method's perspective; the per-page
   *     {@code lockManager} shared lock covers concurrent reads. The lock contract above
   *     applies to allocator-shaped uses.
   */
  CachePointer loadOrAdd(long fileId, long pageIndex, boolean verifyChecksums) throws IOException;

  void flush(long fileId);

  void flush();

  /**
   * Reads the physical (in-memory) file size, in pages, of the given file.
   *
   * <p><b>Deprecated for external callers.</b> Cross-component callers must funnel physical-size
   * reads through the gated helper set: {@link #physicalSizeForBackupSnapshot(long)} for the
   * post-unfreeze incremental-backup snapshot reader (Layer A), and
   * {@code StorageComponent.physicalSize(AtomicOperation, long, PhysicalReadIntent)} for every
   * {@code StorageComponent}-anchored consumer (Layer B). The helper set is the audit-grep entry
   * surface for "who reads physical size from outside the cache / atomic-operation core?" — a
   * new direct call to this method anywhere outside the documented internal set below is a
   * regression.
   *
   * <p><b>Documented internal callers (retained intentionally, suppress this deprecation
   * warning at method scope):</b>
   * <ul>
   *   <li>{@code LockFreeReadCache.doLoad} — pre-call file-size snapshot for the
   *       {@code markAllocated} flag computation; the snapshot is taken under the
   *       {@code data.compute} segment write lock and feeds the freshly-allocated branch.
   *   <li>{@code AtomicOperationBinaryTracking.allocatePageForWrite} — allocation-floor
   *       classifier for the {@code isNew} slow path, read under the per-component exclusive
   *       lock.
   *   <li>{@code AtomicOperationBinaryTracking.filledUpTo} — committed-file fall-through; the
   *       method routes Layer B helpers through {@code AtomicOperation.filledUpTo} so the
   *       in-TX {@code FileChanges} placeholder side-effect is preserved on first touch.
   *   <li>{@code AtomicOperationBinaryTracking.commitChanges} — committed physical file-size
   *       floor for WAL records that declare newly allocated pages.
   *   <li>{@link #physicalSizeForBackupSnapshot(long)} — the Layer A helper body delegates here
   *       inside the {@link WriteCache} implementers ({@code WOWCache},
   *       {@code DirectMemoryOnlyDiskCache}).
   *   <li>The {@link WriteCache} implementers themselves carry the method on their override
   *       lists; the override declarations are part of this internal set.
   * </ul>
   *
   * @param fileId external file id of the target file
   * @return current in-memory file size in pages
   * @deprecated External / cross-component callers must use {@link
   *     #physicalSizeForBackupSnapshot(long)} (Layer A) or {@code
   *     StorageComponent.physicalSize(AtomicOperation, long, PhysicalReadIntent)} (Layer B).
   *     The six sites enumerated above are the only retained internal callers.
   */
  @Deprecated(forRemoval = false)
  long getFilledUpTo(long fileId);

  /**
   * Reads the physical (in-memory) file size, in pages, of the given file for the
   * post-unfreeze incremental-backup snapshot iteration.
   *
   * <p>Named alias for the gated read of {@link #getFilledUpTo(long)} that callers from
   * outside the cache / atomic-operation core must funnel through. The cross-component
   * discovery contract enforced by this helper set: cross-TX readers route through the
   * logical surface (the component's {@code EntryPoint} {@code pagesSize} /
   * {@code fileSize}) where one exists; physical-size reads from outside the documented
   * internal set route through this helper (cache-layer entry point used by the backup
   * snapshot) or through
   * {@code StorageComponent.physicalSize(AtomicOperation, long, PhysicalReadIntent)}
   * (storage-component entry point used by every other surviving consumer). Tightening
   * the discovery surface to this small named helper set turns "who reads physical size
   * from outside the cache/AOBT internal core?" into an audit-grep-able question.
   * {@link #getFilledUpTo(long)} stays callable for the documented internal set
   * ({@code LockFreeReadCache.doLoad}, {@code AtomicOperationBinaryTracking.{filledUpTo,
   * allocatePageForWrite, commitChanges}}, and the {@link WriteCache} implementers) and now carries an
   * {@code @Deprecated} marker so a new external caller trips a deprecation warning at
   * compile time.
   *
   * <p><b>Sole expected caller.</b> {@code DiskStorage.backupPagesWithChanges} — the
   * incremental-backup snapshot iterator. The method runs <b>after</b> {@code
   * freezeWriteOperations} has been unfrozen in the enclosing {@code
   * storeBackupDataToStream} path: concurrent writes can extend the file during the
   * snapshot read, and correctness is recovered by the subsequent WAL replay on restore.
   * The method name calls out that this is a post-unfreeze read so future readers do not
   * mistake it for a quiesced surface.
   *
   * <p>Behaviour and locking match {@link #getFilledUpTo(long)} bit-for-bit: the
   * {@code WOWCache} impl re-acquires the existing {@code filesLock} read lock and the
   * null-file safety (returning {@code 0} when the file was concurrently deleted) inside
   * the wrapped call; the in-memory {@code DirectMemoryOnlyDiskCache} mirrors the same
   * delegation.
   *
   * @param fileId external file id of the target file
   * @return current in-memory file size in pages, or {@code 0} if the file was
   *     concurrently deleted / was never registered
   */
  long physicalSizeForBackupSnapshot(long fileId);

  long getExclusiveWriteCachePagesSize();

  void deleteFile(long fileId) throws IOException;

  /**
   * Redoes a committed drop. The default calls the ordinary delete.
   * A normal return does not guarantee that the cache physically removed the file.
   */
  default void deleteFileForReplay(long fileId) throws IOException {
    deleteFile(fileId);
  }

  /**
   * Applies a drop during commit. The position is the log sequence number of the end record
   * of the dropping atomic unit. A null position requests immediate deletion. A non-null
   * position hides the file in the layout 31 disk cache. Other caches delete immediately.
   */
  default void deleteFile(long fileId, LogSequenceNumber dropEndLsn) throws IOException {
    deleteFile(fileId);
  }

  /**
   * One-way shrink primitive: reduces the on-disk physical size of {@code fileId} to
   * {@code targetBytes}, dropping any cached dirty page entries that sit at or above
   * the target. This primitive carries an explicit target and never grows the file:
   * callers passing a
   * {@code targetBytes} greater than or equal to the current physical file size get a
   * no-op.
   *
   * <p>Used by the recovery-time orphan-truncation pass to repair the
   * {@code logical &lt;= physical} invariant on the four entry-point-equipped storage
   * components (BTree, SharedLinkBagBTree, CollectionPositionMapV2,
   * PaginatedCollectionV2) after a partial-flush crash leaves physical pages past the
   * EP-stored logical counter.
   *
   * <p>The disk impl ({@code WOWCache}) acquires {@code filesLock.writeLock} so the
   * truncate is mutually exclusive against concurrent file-table mutations; the
   * write-back layer's dirty pages at {@code pageIndex >= targetBytes / pageSize} are
   * dropped via the range-scoped {@code removeCachedPagesAtLeast} purge before the
   * underlying {@code AsyncFile.shrink} runs, so a concurrent flush of an orphan
   * dirty entry cannot re-extend the file past the target. Dirty entries below the
   * target are preserved and will be persisted by the next periodic flush.
   *
   * <p>The in-memory impl ({@code DirectMemoryOnlyDiskCache}) is a no-op: an
   * in-memory engine cannot produce on-disk orphans, so the recovery pass has
   * nothing to repair. It always returns {@code false}.
   *
   * <p>Test-mock implementers throw {@link UnsupportedOperationException}; only the
   * two production implementers (WOWCache and DirectMemoryOnlyDiskCache) need to
   * participate in the recovery pass.
   *
   * <p><b>Return contract.</b> Returns {@code true} iff the file was physically
   * shrunk, {@code false} on the pre-flight no-op (a {@code targetBytes} greater
   * than or equal to the current physical file size, which drops nothing). The
   * boolean lets the read-cache orchestrator ({@code LockFreeReadCache.shrinkFile})
   * skip the read-cache purge on a no-op shrink, so the recovery-time pass costs
   * O(1) per untouched component instead of an O(capacity) sweep. The disk impl
   * derives the boolean from the same {@code getFileSize()} snapshot held under
   * {@code filesLock.writeLock} that drives its early-return, so the return is
   * exact: a recomputed size comparison after the lock drops would reopen a
   * TOCTOU race.
   *
   * @param fileId external file id of the target file
   * @param targetBytes new physical size in bytes; must be {@code >= 0} and should be
   *     a multiple of the page size (the recovery pass always supplies a
   *     page-aligned value)
   * @return {@code true} if the file was physically truncated, {@code false} on the
   *     pre-flight no-op
   * @throws IOException if the underlying disk I/O fails during the truncate
   */
  boolean shrinkFile(long fileId, long targetBytes) throws IOException;

  void renameFile(long fileId, String newFileName) throws IOException;

  long[] close() throws IOException;

  void close(long fileId, boolean flush);

  PageDataVerificationError[] checkStoredPages(CommandOutputListener commandOutputListener);

  long[] delete() throws IOException;

  String fileNameById(long fileId);

  /**
   * Obtains native file name by the given file id.
   *
   * <p>Native file name is a file name of a "physical" on-disk file, it may differ from the
   * "virtual" logical file name.
   *
   * @param fileId the file id to obtain the native file name of.
   * @return the obtained native file name or {@code null} if the passed file id doesn't correspond
   * to any file.
   */
  String nativeFileNameById(long fileId);

  int getId();

  Map<String, Long> files();

  /**
   * Returns a snapshot of negative-registration names, separate from live {@link #files()}.
   * Implementations may return no names. The default, used by the memory cache, is empty.
   * The disk cache returns every negative registration, including booked ids without a file.
   */
  default List<String> deletedFiles() {
    return List.of();
  }

  /**
   * Registration evidence for component-id seeding. Layout 31 disk caches return hydrated live
   * logical names and session reservations and deletions, never map-only evidence. Map-backed
   * caches may include persisted aliases and malformed names so the allocator can validate them.
   */
  record RegistrationEvidence(List<String> positiveNames, List<String> negativeNames) {
  }

  default RegistrationEvidence registrationEvidence() {
    return new RegistrationEvidence(List.copyOf(files().keySet()), deletedFiles());
  }

  /**
   * DO NOT DELETE THIS METHOD IT IS USED IN ENTERPRISE STORAGE
   *
   * @return Size of page inside of cache.
   */
  int pageSize();

  /**
   * Finds if there was file in write cache with given id which is deleted right now. If such file
   * exists it creates new file with the same name at it was in deleted file.
   *
   * @param fileId If of file which should be restored
   * @return Name of restored file or <code>null</code> if such name does not exist
   */
  String restoreFileById(long fileId) throws IOException;

  /**
   * Adds listener which is triggered if exception is cast inside background flush data thread.
   *
   * @param listener Listener to trigger
   */
  void addBackgroundExceptionListener(BackgroundExceptionListener listener);

  /**
   * Removes listener which is triggered if exception is cast inside background flush data thread.
   *
   * @param listener Listener to remove
   */
  void removeBackgroundExceptionListener(BackgroundExceptionListener listener);

  /**
   * Directory which contains all files managed by write cache.
   *
   * @return Directory which contains all files managed by write cache or <code>null</code> in case
   * of in memory database.
   */
  Path getRootDirectory();

  /**
   * Returns internal file id which is unique and always the same for given file in contrary to
   * external id which changes over close/open cycle of cache.
   *
   * @param fileId External file id.
   * @return Internal file id.
   */
  int internalFileId(long fileId);

  /**
   * Converts unique internal file id to external one. External id is combination of internal id and
   * write cache id, which changes every time when cache is closed and opened again.
   *
   * @param fileId Internal file id.
   * @return External file id.
   * @see #internalFileId(long)
   * @see #getId()
   */
  long externalFileId(int fileId);

  /**
   * DO NOT DELETE THIS METHOD IT IS USED IN ENTERPRISE STORAGE
   *
   * <p>Takes two ids and checks whether they are equal from point of view of write cache. In other
   * words methods checks whether two ids in reality contain the same internal ids.
   */
  boolean fileIdsAreEqual(long firsId, long secondId);

  Long getMinimalNotFlushedSegment();

  void updateDirtyPagesTable(CachePointer pointer, LogSequenceNumber startLSN);

  void create() throws IOException;

  void open() throws IOException;

  /**
   * Deletes all non-durable files from both read and write caches during crash recovery.
   *
   * <p>Called before WAL replay in {@code AbstractStorage.recoverIfNeeded()}. The method reads
   * the persisted non-durable file IDs (already loaded at startup), deletes each file from
   * both caches, removes their name-id map entries, clears the in-memory registry, and deletes
   * the side files. Returns the set of deleted internal file IDs so WAL replay can skip records
   * referencing them.
   *
   * @param readCache The read cache from which to delete non-durable files.
   * @return Set of internal file IDs that were deleted, for use by WAL replay skip logic.
   *     Empty if no non-durable files existed.
   */
  default IntOpenHashSet deleteNonDurableFilesOnRecovery(ReadCache readCache) throws IOException {
    return new IntOpenHashSet();
  }

  /**
   * Pauses the background <i>periodic</i> page-flush task and drains any
   * in-flight page write started by it. After this returns: every async
   * page write started by the previous periodic-flush invocation has been
   * awaited, no scheduled periodic flush will fire until
   * {@link #resumeBackgroundFlush()} is called, and direct calls to
   * {@link #flush()} from any thread are still allowed (so the storage's
   * freeze / checkpoint paths keep working).
   *
   * <p>Note: only the periodic flush task is gated. Foreground flush paths
   * (explicit {@link #flush()}, {@link #flushTillSegment(long)},
   * {@code checkCacheOverflow}) and on-demand tasks (file creation,
   * page allocation) are <i>not</i> gated. Callers must therefore avoid
   * triggering writes from other threads while paused, otherwise pages
   * may still be written to disk during the pause window.
   *
   * <p>Intended for tests that need to read raw storage files without racing
   * with the periodic flusher (torn-page hazard). Not part of any
   * production-runtime contract. The default is a no-op for in-memory and
   * mock implementations that have no background flusher.
   */
  default void pauseBackgroundFlush() {
  }

  /**
   * Re-enables background flushing previously paused via
   * {@link #pauseBackgroundFlush()}. Calling without a prior pause is a no-op,
   * so it is safe to call unconditionally in a {@code finally} block on the
   * same thread that called pause. The default is a no-op for in-memory and
   * mock implementations.
   */
  default void resumeBackgroundFlush() {
  }

  String getStorageName();
}
