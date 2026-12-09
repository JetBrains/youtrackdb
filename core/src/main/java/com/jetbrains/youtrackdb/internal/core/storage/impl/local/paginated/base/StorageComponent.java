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

package com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.base;

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.common.concur.resource.SharedResourceAbstract;
import com.jetbrains.youtrackdb.internal.common.directmemory.PageFrame;
import com.jetbrains.youtrackdb.internal.common.function.TxConsumer;
import com.jetbrains.youtrackdb.internal.common.function.TxFunction;
import com.jetbrains.youtrackdb.internal.common.log.LogManager;
import com.jetbrains.youtrackdb.internal.core.exception.StorageException;
import com.jetbrains.youtrackdb.internal.core.storage.cache.AbstractWriteCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.ApplyPhaseEpoch;
import com.jetbrains.youtrackdb.internal.core.storage.cache.CacheEntry;
import com.jetbrains.youtrackdb.internal.core.storage.cache.OptimisticReadFailedException;
import com.jetbrains.youtrackdb.internal.core.storage.cache.OptimisticReadFailureCounters;
import com.jetbrains.youtrackdb.internal.core.storage.cache.OptimisticReadScope;
import com.jetbrains.youtrackdb.internal.core.storage.cache.PageView;
import com.jetbrains.youtrackdb.internal.core.storage.cache.ReadCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.WriteCache;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileIdentity;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileNames;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileRole;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsManager;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.CacheEntryChanges;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.function.Supplier;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/**
 * Base class for all storage-backed data structures that participate in the page cache lifecycle.
 * Durable components have their state restored from WAL after a crash; non-durable components are
 * deleted on crash recovery and recreated on next open.
 *
 * <h2>Cross-transaction discovery contract</h2>
 *
 * <p>Storage components must answer "is this page already on disk?" without leaking the cache's
 * in-flight allocation state across transactions. The convention enforced from this class:
 *
 * <ul>
 *   <li><b>Logical surface (preferred).</b> A component that owns an {@code EntryPoint} metadata
 *       page reads cross-transaction page-existence facts from {@code entryPoint.pagesSize} /
 *       {@code entryPoint.fileSize}. These counters advance only inside the same WAL atomic unit
 *       that performed the corresponding allocator call, so they are durably ordered with the
 *       allocator's effect — no in-flight {@code pageIndex} can leak.</li>
 *   <li><b>Physical surface (gated).</b> Where no {@code EntryPoint} exists or the call is a
 *       bootstrap / recovery-rebuild / defensive-probe shape that pre-dates the logical surface,
 *       physical-size reads from inside a {@code StorageComponent} route through
 *       {@link #physicalSize(AtomicOperation, long, PhysicalReadIntent)}. The intent argument is
 *       unused at runtime; it exists as an audit-grep anchor so the surviving consumer set stays
 *       enumerable. Direct calls to {@code WriteCache.getFilledUpTo} from storage components are
 *       not on the public discovery path.</li>
 * </ul>
 *
 * <p>The backup-snapshot iterator on the cache layer has its own named entry point
 * ({@code WriteCache.physicalSizeForBackupSnapshot}); it is a parallel gated surface for the one
 * call site that reads physical size outside any {@code StorageComponent}.
 *
 * @since 8/27/13
 */
public abstract class StorageComponent extends SharedResourceAbstract {
  protected final AtomicOperationsManager atomicOperationsManager;
  protected final AbstractStorage storage;
  protected final ReadCache readCache;
  protected final WriteCache writeCache;

  private volatile String name;
  private volatile String fullName;

  /**
   * Optional user-facing name for diagnostics, {@code null} when the component ({@code file})
   * name doubles as the user-facing identity. Index-engine components are keyed by internal
   * {@code ie_<fileBaseId>} stems that mean nothing to a user, so the owning engine installs the
   * index's logical name here and user-facing errors report it instead of the stem. Never used
   * for file or lock identity — those stay on {@link #name}.
   */
  @Nullable private volatile String displayName;

  private final String extension;

  private final String lockName;
  private final ApplyPhaseEpoch applyPhaseEpoch;

  private final boolean durable;

  private static final java.util.EnumSet<PageFileRole> REBUILDABLE_ROLES =
      java.util.EnumSet.of(PageFileRole.FREE_SPACE_MAP, PageFileRole.DIRTY_PAGE_BIT_SET,
          PageFileRole.CONFIG_FREE_SPACE_MAP, PageFileRole.CONFIG_DIRTY_PAGE_BIT_SET,
          PageFileRole.HISTOGRAM);

  /**
   * Validates explicit ownership only and returns nothing. Subclasses call this directly after
   * {@code super(...)} and before assigning fields or acquiring locks.
   * Legacy construction does not inspect the storage format.
   */
  protected static void validateIdentity(AbstractStorage storage, String extension,
      @Nullable PageFileIdentity identity, PageFileRole... allowedRoles) {
    if (identity == null) {
      return;
    }
    if (!StorageFormat.usesIdentityOwnedPageFiles(storage.getStorageFormat())) {
      throw new StorageException(storage.getName(), "Page-file identities require layout 30 or 31");
    }
    if (!extension.equals(identity.role().layout27Extension())
        || !java.util.List.of(allowedRoles).contains(identity.role())) {
      throw new IllegalArgumentException("Page-file role does not match the component");
    }
  }

  private long expectedFileId(PageFileIdentity identity) {
    return AbstractWriteCache.composeFileId(writeCache.getId(), identity.internalId());
  }

  /**
   * The owning caller asserts that the owner is live and this auxiliary can be rebuilt.
   * Creation requires the storage state write lock through the end of the atomic operation.
   */
  protected final long reconstructAuxiliary(AtomicOperation operation,
      @Nullable PageFileIdentity identity) throws IOException {
    if (identity == null || !REBUILDABLE_ROLES.contains(identity.role())) {
      throw new StorageException(storage.getName(), "Not a rebuildable auxiliary: " + identity);
    }
    return operation.addFile(PageFileNames.layout28(identity), expectedFileId(identity),
        !durable, true);
  }

  public StorageComponent(
      @Nonnull final AbstractStorage storage,
      @Nonnull final String name,
      final String extension,
      final String lockName,
      final boolean durable) {
    super();

    this.extension = extension;
    this.storage = storage;
    this.fullName = name + extension;
    this.name = name;
    this.atomicOperationsManager = storage.getAtomicOperationsManager();
    this.readCache = storage.getReadCache();
    this.writeCache = storage.getWriteCache();
    this.lockName = lockName;
    // Manager identity is stable for its lifetime. Resolve it once during component
    // construction so optimistic attempts and commit cleanup avoid shared-map probes.
    this.applyPhaseEpoch = atomicOperationsManager.getApplyPhaseEpoch(lockName);
    this.durable = durable;
  }

  /** Returns {@code true} if this component participates in WAL crash recovery. */
  public boolean isDurable() {
    return durable;
  }

  public String getLockName() {
    return lockName;
  }

  /** Returns the cached apply epoch for this component's storage and lock-name domain. */
  public ApplyPhaseEpoch getApplyPhaseEpoch() {
    return applyPhaseEpoch;
  }

  /** Acquires the shared lock on this component for use by {@link AtomicOperationsManager}. */
  public void lockShared() {
    acquireSharedLock();
  }

  /** Releases the shared lock on this component. */
  public void unlockShared() {
    releaseSharedLock();
  }

  /**
   * Acquires the exclusive lock on this component for use by
   * {@link AtomicOperationsManager}. Delegates to the protected
   * {@link com.jetbrains.youtrackdb.internal.common.concur.resource.SharedResourceAbstract#acquireExclusiveLock()}.
   */
  public void lockExclusive() {
    acquireExclusiveLock();
  }

  /**
   * Releases the exclusive lock on this component. Delegates to the protected
   * {@link com.jetbrains.youtrackdb.internal.common.concur.resource.SharedResourceAbstract#releaseExclusiveLock()}.
   */
  public void unlockExclusive() {
    releaseExclusiveLock();
  }

  public String getName() {
    return name;
  }

  public void setName(final String name) {
    this.name = name;
    this.fullName = name + extension;
  }

  public String getFullName() {
    return fullName;
  }

  /**
   * Installs the user-facing name reported by diagnostics (see {@link #getDisplayName()}).
   */
  public void setDisplayName(final String displayName) {
    this.displayName = displayName;
  }

  /**
   * The name user-facing errors should report for this component: the installed display name
   * when one exists (index-engine components report their index's logical name, not the internal
   * {@code ie_<fileBaseId>} file stem), otherwise the component name itself.
   */
  public String getDisplayName() {
    final var installed = displayName;
    return installed != null ? installed : name;
  }

  public String getExtension() {
    return extension;
  }

  protected <T> T calculateInsideComponentOperation(
      @Nonnull final AtomicOperation atomicOperation, final TxFunction<T> function) {
    return atomicOperationsManager.calculateInsideComponentOperation(
        atomicOperation, this, function);
  }

  protected void executeInsideComponentOperation(
      @Nonnull final AtomicOperation operation, final TxConsumer consumer) {
    atomicOperationsManager.executeInsideComponentOperation(operation, this, consumer);
  }

  /**
   * Names the canonical call-site shape for each cross-transaction physical-size read that routes
   * through {@link #physicalSize(AtomicOperation, long, PhysicalReadIntent)}. The value is unused
   * at runtime — its only job is to anchor audit-grep for the question "where does this storage
   * component read physical size from, and why is the physical surface the right answer here?".
   *
   * <p>Each constant describes a supported shape. {@link #BOOTSTRAP_EMPTINESS_CHECK} has no
   * production caller. A new consumer should pick the closest matching shape. If none fits,
   * revisit the cross-transaction discovery contract on the enclosing class before adding an
   * intent.
   */
  public enum PhysicalReadIntent {
    /**
     * Bootstrap-time emptiness check on first-time component initialisation. Pattern:
     * {@code if physicalSize(...) == 0 then writeBootstrapPage() else readBootstrapPage()}. The
     * logical surface does not exist yet because the {@code EntryPoint} page is what bootstrap
     * is about to write.
     */
    BOOTSTRAP_EMPTINESS_CHECK,

    /**
     * Recovery-time linear scan over the committed pages of an {@code EntryPoint}-equipped
     * component to rebuild an in-memory derived structure (e.g., a free-space map after a crash).
     * Pattern: {@code for (pageIndex = 0; pageIndex < physicalSize(...); pageIndex++) load(pageIndex)}.
     * The logical surface is unavailable until the rebuild completes.
     */
    RECOVERY_REBUILD,

    /**
     * Defensive presence probe before reading a fixed metadata page (typically page 1) on a file
     * whose first physical page may or may not exist yet. Pattern:
     * {@code if physicalSize(...) > metadataPageIndex then load(metadataPageIndex)}. The
     * discriminator is on the physical surface because the metadata page IS the logical surface
     * the component would otherwise consult.
     */
    DEFENSIVE_PRESENCE,

    /**
     * Pure-physical sizing read on an {@code EntryPoint}-less component. The component has no
     * logical counter — physical size is the only size it tracks. Always read under the
     * per-component exclusive lock so concurrent allocator activity is serialised.
     */
    EP_LESS_PURE_SIZING,

    /**
     * Pre-read before a growth loop that walks
     * {@code for (i = physicalSize(...); i <= target; i++) allocate(i)}. The loop establishes
     * the new logical extent under the per-component lock; the pre-read fixes the starting point
     * against current physical state without racing concurrent allocators inside the same
     * component (lock-held precondition).
     */
    GROWTH_LOOP_PRE_READ
  }

  /**
   * Reads the physical (in-memory) file size, in pages, of the given file via the atomic
   * operation. Routes through {@link AtomicOperation#filledUpTo(long)} so the per-fileId
   * {@code FileChanges} placeholder side-effect on {@code AtomicOperationBinaryTracking} is
   * preserved on first touch — bypassing the atomic-operation layer would change in-transaction
   * semantics for callers that depend on the placeholder being registered before the next
   * {@code filledUpTo} call sees the existing-entry arm.
   *
   * <p>This helper is the gated entry point for storage-component callers whose call-site shape
   * matches one of the {@link PhysicalReadIntent} constants. The {@code intent} parameter is
   * unused at runtime; it anchors the audit-grep target so "who reads physical size from inside
   * a storage component, and which shape?" stays an enumerable question (the alternative — a
   * free-form helper — would force every reviewer to re-derive the shape from the call site).
   * Direct {@link AtomicOperation#filledUpTo(long)} access from a storage component is not on
   * the public discovery path.
   *
   * <p>Locking: this method does not acquire any lock of its own. Callers that need allocator
   * serialisation must hold the relevant per-component lock when invoking the helper.
   *
   * @param atomicOperation the enclosing atomic operation
   * @param fileId          external file id of the target file
   * @param intent          audit-grep anchor naming the canonical call-site shape
   * @return current physical file size in pages
   */
  protected long physicalSize(
      @Nonnull final AtomicOperation atomicOperation,
      final long fileId,
      @Nonnull final PhysicalReadIntent intent) {
    assert atomicOperation != null;
    return atomicOperation.filledUpTo(fileId);
  }

  protected static CacheEntry loadPageForWrite(
      @Nonnull final AtomicOperation atomicOperation,
      final long fileId,
      final long pageIndex,
      final boolean verifyCheckSum)
      throws IOException {
    assert atomicOperation != null;
    return atomicOperation.loadPageForWrite(fileId, pageIndex, 1, verifyCheckSum);
  }

  protected CacheEntry allocatePageForWrite(
      @Nonnull final AtomicOperation atomicOperation, final long fileId, final long pageIndex)
      throws IOException {
    assert atomicOperation != null;
    // The caller states the target pageIndex up front. AtomicOperation's
    // allocatePageForWrite bottoms out on the cache-layer load-or-add primitive,
    // so we no longer fall back to the legacy pageIndex-by-allocateSpace addPage
    // path — the prior loadPageForWrite-then-addPage shape exposed an in-flight
    // pageIndex via the cache's allocator before the page was published, which is
    // the race vector this fix structurally removes.
    return atomicOperation.allocatePageForWrite(fileId, pageIndex);
  }

  protected CacheEntry loadPageForRead(
      @Nonnull final AtomicOperation atomicOperation, final long fileId, final long pageIndex)
      throws IOException {
    assert atomicOperation != null;
    return atomicOperation.loadPageForRead(fileId, pageIndex);
  }

  protected void releasePageFromWrite(
      @Nonnull final AtomicOperation atomicOperation, final CacheEntry cacheEntry)
      throws IOException {
    assert atomicOperation != null;
    atomicOperation.releasePageFromWrite(cacheEntry);
  }

  protected void releasePageFromRead(
      @Nonnull final AtomicOperation atomicOperation, final CacheEntry cacheEntry) {
    assert atomicOperation != null;
    atomicOperation.releasePageFromRead(cacheEntry);
  }

  protected long addFile(@Nonnull final AtomicOperation atomicOperation, final String fileName)
      throws IOException {
    assert atomicOperation != null;
    return atomicOperation.addFile(fileName, !durable);
  }

  protected long addFile(AtomicOperation operation, String fileName,
      @Nullable PageFileIdentity identity) throws IOException {
    if (identity == null) {
      return addFile(operation, fileName);
    }
    return operation.addFile(PageFileNames.layout28(identity), expectedFileId(identity),
        !durable, false);
  }

  protected long openFile(@Nonnull final AtomicOperation atomicOperation, final String fileName)
      throws IOException {
    assert atomicOperation != null;
    return atomicOperation.loadFile(fileName);
  }

  protected long openFile(AtomicOperation operation, String fileName,
      @Nullable PageFileIdentity identity) throws IOException {
    if (identity == null) {
      return openFile(operation, fileName);
    }
    return operation.loadFile(PageFileNames.layout28(identity), expectedFileId(identity));
  }

  protected void deleteFile(@Nonnull final AtomicOperation atomicOperation, final long fileId)
      throws IOException {
    assert atomicOperation != null;
    atomicOperation.deleteFile(fileId);
  }

  protected void deleteFile(AtomicOperation operation, long fileId,
      @Nullable PageFileIdentity identity) throws IOException {
    if (identity != null
        && operation.loadFile(PageFileNames.layout28(identity), expectedFileId(identity))
            != fileId) {
      throw new StorageException(storage.getName(), "Deletion handle changed");
    }
    deleteFile(operation, fileId);
  }

  protected boolean isFileExists(
      @Nonnull final AtomicOperation atomicOperation, final String fileName) {
    assert atomicOperation != null;
    return atomicOperation.isFileExists(fileName);
  }

  protected boolean isFileExists(AtomicOperation operation, String fileName,
      @Nullable PageFileIdentity identity) {
    if (identity == null) {
      return isFileExists(operation, fileName);
    }
    return operation.isFileExists(PageFileNames.layout28(identity), expectedFileId(identity));
  }

  // --- Recovery-time orphan-truncation template method ---

  /**
   * Returns the cache file ID of this component's primary file. Components that expose
   * a backing file ID override this method. Recovery uses it for orphan truncation.
   * Collection root discovery also uses it for the free space map and dirty page bit set.
   */
  protected long getFileId() {
    throw new UnsupportedOperationException(
        "getFileId() not implemented for " + getClass().getName());
  }

  /**
   * Recovery-time orphan-truncation pass invoked by
   * {@code AbstractStorage.truncateOrphansAfterRecovery()} after WAL replay has settled
   * logical state. Reads the entry-point's logical-page counter via the
   * {@link #readLogicalPageCountFromEntryPoint} hook, computes the expected physical file size
   * as {@code max(pageSize, (logicalPages + 1) * pageSize)}, and dispatches to
   * {@link ReadCache#shrinkFile(long, long, WriteCache)} to drop any physical pages beyond the
   * logical horizon (the partial-flush "orphan" pages that survive a crash between an
   * allocator-only physical extend and the corresponding logical-counter advance).
   *
   * <p>Components that allow an absent entry point check the physical extent first. A zero extent
   * runs only the sibling hook. The corruption check reuses a positive extent. The logical
   * count and page size determine the truncate target.
   *
   * <p>The {@code max(pageSize, ...)} floor preserves the EP page itself on the fresh-component
   * branch ({@code logicalPages == 0}): a healthy CPMV2 or PCV2 computes a target of
   * {@code 1 * pageSize}, which keeps the EP / state page and is a no-op against current
   * physical state. For BTree / SLBB whose {@code init()} sets the counter to {@code 1}, the
   * floor only matters defensively against the corruption shape ruled out by the guard below.
   *
   * <p>Corruption guard: if {@code logicalPages == 0} AND physical bytes exceed one EP page,
   * the pass skips the truncate with a WARN log rather than mask the inconsistency. The
   * combination covers two distinct shapes:
   *
   * <ul>
   *   <li>(a) a true {@code logical < physical} corruption shape that WAL replay is supposed
   *       to prevent — operators handle this through the storage-corruption runbook;</li>
   *   <li>(b) a bootstrap with a partial-flush orphan: an allocation extended the
   *       physical file before a crash, but the EP counter is still its initial
   *       0 while physical now holds the partial-flushed orphan tail. The escape valve is
   *       the allocator-only {@code op.loadOrAddPageForWrite} contract — the next allocation
   *       observes the physical orphan via the {@code op.filledUpTo > knownIndex} check and
   *       throws {@code IllegalStateException} loudly, surfacing the issue at first write
   *       rather than silently absorbing it.</li>
   * </ul>
   *
   * <p>Both shapes are handled identically here: skip-with-WARN, leaving the truncate for
   * operator review. Asymmetry note: BTree / SLBB EPs {@code init()} their counter to
   * {@code 1}, so {@code logicalPages == 0} is itself anomalous; CPMV2 / PCV2 EPs
   * initialize their counters to {@code 0}. An opted-in component with zero extent needs
   * no entry-point read or shrink. The second clause distinguishes an initialized empty
   * collection file (one EP page) from a file with a zero counter and an orphan tail.
   *
   * <p>EP-read failures (e.g., a corrupted EP page surfaced by
   * {@code checksumMode=StoreAndThrow}) propagate the {@link IOException} through this
   * method and abort the enclosing {@code open()} / incremental-restore flow. This is
   * intentional: without the EP we cannot compute the truncate target, and silently skipping
   * the component would re-introduce the partial-flush-orphan path the pass exists to fix.
   *
   * <p>{@link #verifyAndTruncateOrphansSiblings} checks the embedded position map even
   * when the primary file has no pages. The corruption warning ends the pass before
   * the sibling check.
   *
   * @param atomicOperation enclosing recovery-pass atomic operation
   * @param readCache       read cache the truncate dispatches through
   * @param writeCache      write cache backing the read cache
   * @throws IOException if the entry-point page cannot be read or the underlying shrink fails
   */
  public final void verifyAndTruncateOrphans(
      @Nonnull final AtomicOperation atomicOperation,
      @Nonnull final ReadCache readCache,
      @Nonnull final WriteCache writeCache)
      throws IOException {
    final long fileId = getFileId();
    final boolean allowsPageless = allowsPagelessOrphanCheck();
    final int logicalPages;
    final long physicalPages;
    if (allowsPageless) {
      physicalPages = physicalSize(atomicOperation, fileId, PhysicalReadIntent.RECOVERY_REBUILD);
      if (physicalPages == 0) {
        verifyAndTruncateOrphansSiblings(atomicOperation, readCache, writeCache);
        return;
      }
      logicalPages = readLogicalPageCountFromEntryPoint(atomicOperation);
    } else {
      logicalPages = readLogicalPageCountFromEntryPoint(atomicOperation);
      physicalPages = physicalSize(atomicOperation, fileId, PhysicalReadIntent.RECOVERY_REBUILD);
    }
    final int pageSize = writeCache.pageSize();
    final long physicalBytes = physicalPages * (long) pageSize;

    if (logicalPages == 0 && physicalBytes > pageSize) {
      // Format eagerly so the message does not collide with LogManager.warn's three-arg
      // dbName overload (which would consume the first String arg as a dbName prefix).
      final String msg =
          String.format(
              "Storage corruption signal: %s '%s' EP reports %s=0 but physical file holds"
                  + " %d pages (> 1). Skipping orphan-truncation; investigate manually.",
              getComponentTypeName(), getName(), getLogicalCountFieldName(), physicalPages);
      LogManager.instance().warn(this, msg);
      return;
    }

    final long targetBytes = Math.max((long) pageSize, ((long) logicalPages + 1L) * pageSize);
    readCache.shrinkFile(fileId, targetBytes, writeCache);

    // Hook for components with embedded sibling files (PCV2's embedded CPM is the only
    // current case). Default no-op; overridden where needed.
    verifyAndTruncateOrphansSiblings(atomicOperation, readCache, writeCache);
  }

  /** Whether zero extent permits skipping the entry-point read while still checking siblings. */
  protected boolean allowsPagelessOrphanCheck() {
    return false;
  }

  /**
   * Reads the logical-page counter from this component's entry-point page. Each EP-equipped
   * subclass loads its EP via {@link #loadPageForRead}, wraps the cache entry in the
   * appropriate EP wrapper class, returns the counter, and releases the page. The counter
   * binding is {@code pagesSize} for BTree / SharedLinkBagBTree and {@code fileSize} for
   * CollectionPositionMapV2 / PaginatedCollectionV2.
   *
   * <p>Default-throw because EP-less components ({@code FreeSpaceMap},
   * {@code CollectionDirtyPageBitSet}, {@code IndexHistogramManager}) cannot satisfy this
   * contract — they have no logical-page counter on disk. The orchestrator never invokes
   * {@code verifyAndTruncateOrphans} on EP-less components, so the default is unreachable
   * in production.
   *
   * @param atomicOperation the enclosing recovery-pass atomic operation
   * @return the logical-page counter stored in the entry-point
   * @throws IOException if the entry-point page cannot be read
   */
  protected int readLogicalPageCountFromEntryPoint(
      @Nonnull final AtomicOperation atomicOperation) throws IOException {
    throw new UnsupportedOperationException(
        "readLogicalPageCountFromEntryPoint not implemented for " + getClass().getName());
  }

  /**
   * Returns the human-readable component-type name used in the
   * {@link #verifyAndTruncateOrphans} corruption-guard WARN log
   * (e.g., {@code "BTree"}, {@code "CollectionPositionMapV2"}).
   */
  protected String getComponentTypeName() {
    throw new UnsupportedOperationException(
        "getComponentTypeName not implemented for " + getClass().getName());
  }

  /**
   * Returns the EP field name surfaced in the {@link #verifyAndTruncateOrphans}
   * corruption-guard WARN log so operators see which counter was read
   * (e.g., {@code "pagesSize"} for BTree / SLBB, {@code "fileSize"} for CPMV2 / PCV2).
   */
  protected String getLogicalCountFieldName() {
    throw new UnsupportedOperationException(
        "getLogicalCountFieldName not implemented for " + getClass().getName());
  }

  /**
   * Sibling-file truncation hook invoked at the tail of {@link #verifyAndTruncateOrphans}
   * for components that embed a second EP-equipped file (PCV2's embedded
   * {@code CollectionPositionMapV2} is the only current case). Default: no-op.
   *
   * @param atomicOperation the enclosing recovery-pass atomic operation
   * @param readCache       read cache the sibling truncate dispatches through
   * @param writeCache      write cache backing the read cache
   * @throws IOException if the sibling's EP read or shrink fails
   */
  protected void verifyAndTruncateOrphansSiblings(
      @Nonnull final AtomicOperation atomicOperation,
      @Nonnull final ReadCache readCache,
      @Nonnull final WriteCache writeCache)
      throws IOException {
    // default: no embedded siblings.
  }

  // --- Optimistic read infrastructure ---

  /**
   * Functional interface for the optimistic read lambda. Must support IOException.
   */
  @FunctionalInterface
  protected interface OptimisticReadFunction<T> {
    T apply() throws IOException;
  }

  /**
   * Functional interface for the void variant of optimistic read lambda.
   */
  @FunctionalInterface
  protected interface OptimisticReadAction {
    void run() throws IOException;
  }

  /**
   * Functional interface for the pinned (fallback) read lambda.
   */
  @FunctionalInterface
  protected interface PinnedReadFunction<T> {
    T apply() throws IOException;
  }

  /**
   * Functional interface for the void variant of the pinned (fallback) read lambda.
   */
  @FunctionalInterface
  protected interface PinnedReadAction {
    void run() throws IOException;
  }

  /**
   * Returns an optimistic {@link PageView} without pinning a cache hit.
   * On a miss during an attempt, a supporting cache can load an existing page.
   * The load releases its temporary pin before returning the view.
   * After reading the buffer, validate its cached-frame identity and stamp with
   * {@link OptimisticReadScope#validateOrThrow()} or
   * {@link OptimisticReadScope#validateLastOrThrow()}.
   *
   * @param atomicOperation the current atomic operation (provides the scope)
   * @param fileId          the file ID of the page
   * @param pageIndex       the page index within the file
   * @return a PageView with the speculative buffer, frame, and stamp
   * @throws OptimisticReadFailedException if the page cannot be read optimistically
   */
  protected PageView loadPageOptimistic(
      @Nonnull final AtomicOperation atomicOperation,
      final long fileId,
      final long pageIndex) {
    assert atomicOperation != null;
    assert pageIndex >= 0 && pageIndex <= Integer.MAX_VALUE
        : "pageIndex out of int range: " + pageIndex;

    final var scope = atomicOperation.getOptimisticReadScope();
    scope.checkFailed();

    // If the current transaction has uncommitted WAL changes for this page,
    // the optimistic path would return stale committed data. Force fallback.
    if (atomicOperation.hasChangesForPage(fileId, pageIndex)) {
      throw OptimisticReadFailureCounters
          .failure(OptimisticReadFailureCounters.Cause.LOCAL_CHANGES);
    }

    final var entry = readCache.getCacheEntryOptimistic(fileId, pageIndex);
    // Outside an attempt the transaction load can grow the file.
    if (entry == null && scope.isAttemptActive() && readCache.supportsOptimisticReads()) {
      return loadMissingPageOptimistic(atomicOperation, scope, fileId, pageIndex);
    }
    final var pointer = entry == null ? null : entry.getCachePointer();
    final PageFrame frame = pointer == null ? null : pointer.getPageFrame();
    if (frame == null) {
      throw OptimisticReadFailureCounters.failure(OptimisticReadFailureCounters.Cause.LOOKUP_MISS);
    }

    final long stamp = frame.tryOptimisticRead();
    if (stamp == 0) {
      // Exclusive lock is held — cannot read optimistically
      throw OptimisticReadFailureCounters.failure(OptimisticReadFailureCounters.Cause.STAMP);
    }

    checkPageCoordinates(frame, fileId, pageIndex);
    scope.record(frame, stamp, entry);
    return new PageView(frame.getBuffer(), frame, stamp, entry);
  }

  /** Records an unpinned page and returns its buffer. The caller checks local page changes. */
  protected ByteBuffer recordOptimisticPage(
      OptimisticReadScope scope, long fileId, long pageIndex) {
    scope.checkFailed();
    final var entry = readCache.getCacheEntryOptimistic(fileId, pageIndex);
    final var pointer = entry == null ? null : entry.getCachePointer();
    final PageFrame frame = pointer == null ? null : pointer.getPageFrame();
    if (frame == null) {
      throw OptimisticReadFailureCounters.failure(OptimisticReadFailureCounters.Cause.LOOKUP_MISS);
    }

    final long stamp = frame.tryOptimisticRead();
    if (stamp == 0) {
      // Exclusive lock is held — cannot read optimistically
      throw OptimisticReadFailureCounters.failure(OptimisticReadFailureCounters.Cause.STAMP);
    }

    checkPageCoordinates(frame, fileId, pageIndex);
    scope.record(frame, stamp, entry);
    return frame.getBuffer();
  }

  private PageView loadMissingPageOptimistic(
      AtomicOperation operation, OptimisticReadScope scope, long fileId, long pageIndex) {
    final CacheEntry entry;
    try {
      entry = operation.loadPageForRead(fileId, pageIndex);
    } catch (IOException e) {
      scope.fail(OptimisticReadFailureCounters.Cause.LOAD);
      throw OptimisticReadFailedException.INSTANCE;
    }
    if (entry == null) {
      // The transaction or cache already marked the attempt.
      throw OptimisticReadFailedException.INSTANCE;
    }

    try {
      if (entry instanceof CacheEntryChanges) {
        throw OptimisticReadFailureCounters
            .failure(OptimisticReadFailureCounters.Cause.LOCAL_CHANGES);
      }
      // Reuse the identity and stamp that the scoped load recorded while pinned.
      final int last = scope.count() - 1;
      final var frame = scope.getFrame(last);
      checkPageCoordinates(frame, fileId, pageIndex);
      return new PageView(frame.getBuffer(), frame, scope.getStamp(last), entry);
    } finally {
      operation.releasePageFromRead(entry);
    }
  }

  private static void checkPageCoordinates(PageFrame frame, long fileId, long pageIndex) {
    // A frame can move after a lookup. A load can normalize the file ID.
    if (frame.getFileId() != fileId || frame.getPageIndex() != (int) pageIndex) {
      throw OptimisticReadFailureCounters.failure(OptimisticReadFailureCounters.Cause.COORDINATES);
    }
  }

  /**
   * Tries an optimistic read before taking the component's shared lock.
   *
   * <p>Optimistic lookups do not pin cache hits. Loads pin pages while recording their stamps.
   * Writers and frame-pool reuse invalidate stamps. Final validation also checks cached-frame
   * identity because eviction alone need not invalidate stamps. If validation rejects the read,
   * the pinned lambda runs under the component's shared lock.
   *
   * <p>A shared-cache load failure that a locked hit cannot repeat is kept in the scope.
   * Loads then return no page and validation signals a failed attempt. Only the outermost
   * wrapper reports the original throwable, after the lambda has unwound its page locals.
   * Such a failure skips the locked fallback, even if the lambda swallows the retry signal
   * or exits with another exception.
   *
   * <p>Reentrancy note: acquireSharedLock() is safe even if the current thread already
   * holds the exclusive lock on this component — SharedResourceAbstract's lock tracking
   * handles this by skipping the read lock acquisition when the thread owns the write lock.
   *
   * @param atomicOperation the current atomic operation
   * @param optimistic      lambda that reads data via loadPageOptimistic()
   * @param pinned          lambda that reads data via the existing loadPageForRead() path
   * @return the result from whichever path succeeds
   */
  protected <T> T executeOptimisticStorageRead(
      @Nonnull final AtomicOperation atomicOperation,
      final OptimisticReadFunction<T> optimistic,
      final PinnedReadFunction<T> pinned) throws IOException {
    assert atomicOperation != null;

    final OptimisticReadScope scope = atomicOperation.getOptimisticReadScope();
    scope.beginAttempt(getApplyPhaseEpoch());

    var attemptClosedByFallback = false;
    try {
      final T result = optimistic.apply();
      scope.validateOrThrow();

      // Record successful access for all pages in the scope, so the eviction
      // policy's frequency sketch stays accurate.
      recordOptimisticAccesses(scope);

      return result;
    } catch (final RuntimeException | AssertionError e) {
      if (scope.isOutermostAttempt()) {
        scope.checkLoadFailure();
      }
      // Catch RuntimeException and AssertionError because speculative reads from
      // stale/reused PageFrames can produce arbitrary exceptions (AIOOBE, NPE, etc.)
      // and assertion failures (e.g., position-consistency checks seeing stale data)
      // before stamp validation has a chance to detect the inconsistency.
      // All such errors are safe to swallow here — the pinned fallback path will
      // produce the correct result. Checked exceptions and other Errors are NOT
      // caught — they propagate to the caller (and the finally below still closes
      // the attempt).

      // End production attempt state before entering the pinned fallback.
      attemptClosedByFallback = true;
      scope.endAttempt();
      if (scope.isAttemptActive()) {
        // Do not run a pinned fallback inside a failed enclosing attempt.
        if (!(e instanceof OptimisticReadFailedException)) {
          scope.fail(OptimisticReadFailureCounters.Cause.LOAD);
        }
        throw OptimisticReadFailedException.INSTANCE;
      }

      acquireSharedLock();
      try {
        return pinned.apply();
      } finally {
        releaseSharedLock();
      }
    } finally {
      if (!attemptClosedByFallback) {
        try {
          // Report only after the lambda unwinds, including checked-exception and Error exits.
          if (scope.isOutermostAttempt()) {
            scope.checkLoadFailure();
          }
        } finally {
          scope.endAttempt();
        }
      }
    }
  }

  /**
   * Void variant of {@link #executeOptimisticStorageRead(AtomicOperation,
   * OptimisticReadFunction, PinnedReadFunction)}.
   */
  protected void executeOptimisticStorageRead(
      @Nonnull final AtomicOperation atomicOperation,
      final OptimisticReadAction optimistic,
      final PinnedReadAction pinned) throws IOException {
    assert atomicOperation != null;

    final OptimisticReadScope scope = atomicOperation.getOptimisticReadScope();
    scope.beginAttempt(getApplyPhaseEpoch());

    var attemptClosedByFallback = false;
    try {
      optimistic.run();
      scope.validateOrThrow();

      recordOptimisticAccesses(scope);
    } catch (final RuntimeException | AssertionError e) {
      if (scope.isOutermostAttempt()) {
        scope.checkLoadFailure();
      }
      // See comment in the T-returning overload above.
      attemptClosedByFallback = true;
      scope.endAttempt();
      if (scope.isAttemptActive()) {
        // Do not run a pinned fallback inside a failed enclosing attempt.
        if (!(e instanceof OptimisticReadFailedException)) {
          scope.fail(OptimisticReadFailureCounters.Cause.LOAD);
        }
        throw OptimisticReadFailedException.INSTANCE;
      }

      acquireSharedLock();
      try {
        pinned.run();
      } finally {
        releaseSharedLock();
      }
    } finally {
      if (!attemptClosedByFallback) {
        try {
          // Report only after the lambda unwinds, including checked-exception and Error exits.
          if (scope.isOutermostAttempt()) {
            scope.checkLoadFailure();
          }
        } finally {
          scope.endAttempt();
        }
      }
    }
  }

  // Rate limiter state for the null-recheck disagreement ERROR: nanoTime of the last
  // emitted message, 0 = never emitted. Per component instance, CAS-updated so
  // concurrent readers emit at most ~one message per interval.
  private final AtomicLong lastNullRecheckErrorNanos = new AtomicLong();

  /**
   * Variant of {@link #executeOptimisticStorageRead(AtomicOperation, OptimisticReadFunction,
   * PinnedReadFunction)} for point lookups whose NULL result is load-bearing — the
   * belt-and-braces hardening for the apply-phase epoch (YTDB-1178). The historical failure
   * mode this guards against is a <em>false null</em>: an optimistic B-tree descent composing
   * a per-page-valid but mutually inconsistent view and concluding "absent" for a present
   * key. The epoch protects against fallback commits. Page-set commits lock every frame
   * before the first change, so frame stamps, cached-frame identity and the pinned-load
   * rules protect readers. This re-check is an independent second line of defense and
   * a live detector for any unmodeled anomaly.
   *
   * <p>Decision rules:
   *
   * <ul>
   *   <li>The re-check triggers ONLY when the optimistic attempt completed cleanly (cached-frame
   *       identity, stamps, and epoch validated) and {@code recheckTrigger} accepts the result
   *       (typically: the lookup came back null). It NEVER triggers after the pinned fallback
   *       ran — the fallback's result is already authoritative, and re-checking it would make
   *       every legitimate miss pay the pinned cost twice more.
   *   <li>Nested attempts skip the locked re-check. Their result and stamps remain covered by
   *       the outer attempt's final validation and locked fallback.
   *   <li>On an outermost trigger, the pinned lambda runs once under the component shared lock.
   *       A non-null pinned result that differs from the optimistic one is a disagreement: a rate-limited
   *       ERROR is emitted and the pinned result is returned. If the pinned result is null too,
   *       the null is confirmed and returned silently.
   *   <li>The trigger fires only on the load-bearing NULL by design: stale validated
   *       NON-null results are guaranteed consistent by the validation protocol, and
   *       re-verifying them would double the pinned cost of every successful lookup.
   * </ul>
   *
   * @param recheckTrigger    evaluated on the validated optimistic result; return true to
   *                          request the pinned re-check (e.g. {@code Objects::isNull}, or a
   *                          flag captured from an inner lookup when the composed result can
   *                          mask the load-bearing null)
   * @param lookupDescription lazily built key coordinates for the disagreement report
   */
  @Nullable protected <T> T executeOptimisticStorageReadWithNullRecheck(
      @Nonnull final AtomicOperation atomicOperation,
      final OptimisticReadFunction<T> optimistic,
      final PinnedReadFunction<T> pinned,
      final Predicate<T> recheckTrigger,
      final Supplier<String> lookupDescription) throws IOException {
    assert atomicOperation != null;

    final OptimisticReadScope scope = atomicOperation.getOptimisticReadScope();
    scope.beginAttempt(getApplyPhaseEpoch());

    final T result;
    var attemptClosedByFallback = false;
    try {
      result = optimistic.apply();
      scope.validateOrThrow();

      recordOptimisticAccesses(scope);
    } catch (final RuntimeException | AssertionError e) {
      if (scope.isOutermostAttempt()) {
        scope.checkLoadFailure();
      }
      // Same fallback semantics as executeOptimisticStorageRead — and deliberately NO
      // re-check on this path: the pinned result below is already authoritative.
      attemptClosedByFallback = true;
      scope.endAttempt();
      if (scope.isAttemptActive()) {
        // Do not run a pinned fallback inside a failed enclosing attempt.
        if (!(e instanceof OptimisticReadFailedException)) {
          scope.fail(OptimisticReadFailureCounters.Cause.LOAD);
        }
        throw OptimisticReadFailedException.INSTANCE;
      }

      acquireSharedLock();
      try {
        return pinned.apply();
      } finally {
        releaseSharedLock();
      }
    } finally {
      if (!attemptClosedByFallback) {
        try {
          // Report only after the lambda unwinds, including checked-exception and Error exits.
          if (scope.isOutermostAttempt()) {
            scope.checkLoadFailure();
          }
        } finally {
          scope.endAttempt();
        }
      }
    }

    // Reaching here means the optimistic attempt completed cleanly (the catch above either
    // returned or threw). The trigger and the re-check run OUTSIDE the try/catch so that a
    // pinned-path failure cannot be misrouted into a second fallback.
    if (scope.isAttemptActive() || !recheckTrigger.test(result)) {
      return result;
    }

    final T pinnedResult;
    acquireSharedLock();
    try {
      pinnedResult = pinned.apply();
    } finally {
      releaseSharedLock();
    }

    if (pinnedResult != null && !Objects.equals(pinnedResult, result)) {
      errorOptimisticNullRecheckDisagreement(lookupDescription);
      return pinnedResult;
    }
    // Agreement (typically both null): confirm silently. The reverse-direction
    // disagreement — optimistic non-null, pinned null — is DELIBERATELY silent: that is
    // the snapshot-hit shape (the composed optimistic value came from the in-memory
    // snapshot index while the tree had nothing). The pinned run saw the same or newer
    // state, and the optimistic value is the SI-correct answer for this operation's
    // snapshot, so it is preferred and no anomaly is reported.
    return pinnedResult != null ? pinnedResult : result;
  }

  /**
   * Emits the rate-limited disagreement ERROR for the validated-null re-check. Protected so
   * unit tests can override it to capture emissions; the rate limiter itself lives in
   * {@link #tryAcquireNullRecheckErrorSlot(long)} and is tested directly.
   *
   * <p>ERROR (not WARN) because for the production wiring the miss cannot be explained by
   * benign timing: visibility is resolved against a fixed snapshot captured at operation
   * construction, so a concurrently committed insert would be filtered out anyway — a
   * disagreement here indicates a genuine optimistic-read anomaly.
   */
  protected void errorOptimisticNullRecheckDisagreement(
      final Supplier<String> lookupDescription) {
    if (!tryAcquireNullRecheckErrorSlot(System.nanoTime())) {
      return;
    }
    LogManager.instance()
        .error(
            this,
            "Pinned re-check in component '%s' found an entry that the validated optimistic"
                + " lookup missed (%s). The lookup self-healed — the pinned result was"
                + " returned — but this indicates a possible optimistic-read/epoch anomaly:"
                + " visibility is resolved against a fixed operation snapshot, so a"
                + " concurrently committed insert cannot explain the miss. Please report this"
                + " occurrence. At most one such message is logged per configured interval per"
                + " component (youtrackdb.storage.optimisticRead.nullRecheckReportIntervalSecs,"
                + " default 60s).",
            // The explicit null Throwable pins the single
            // error(requester, message, exception, Object...) overload — unlike warn, error
            // has no (requester, dbName, message, ...) sibling that two String arguments
            // could silently select.
            null,
            getName(),
            lookupDescription.get());
  }

  /**
   * Rate limiter for the disagreement ERROR: returns true if the caller won the right to
   * log at {@code nowNanos} (at most one win per configured interval, see
   * {@link GlobalConfiguration#STORAGE_OPTIMISTIC_READ_NULL_RECHECK_REPORT_INTERVAL_SECS}).
   * CAS-based so concurrent winners are unique. Package-private for direct unit testing
   * with controlled timestamps.
   */
  boolean tryAcquireNullRecheckErrorSlot(final long nowNanos) {
    final long intervalNanos = nullRecheckErrorIntervalNanos();
    while (true) {
      final long last = lastNullRecheckErrorNanos.get();
      // 0 is the "never logged" sentinel; a genuine nanoTime of exactly 0 would merely
      // allow one extra message, which is harmless.
      if (last != 0 && nowNanos - last < intervalNanos) {
        return false;
      }
      if (lastNullRecheckErrorNanos.compareAndSet(last, nowNanos)) {
        return true;
      }
    }
  }

  /**
   * Resolves the null-recheck report rate-limit interval in nanoseconds. Components read
   * configuration through the storage's per-database {@code ContextConfiguration} — the
   * dominant idiom at this layer (cf. {@code StaleTransactionMonitor}) — falling back to
   * the {@link GlobalConfiguration} default when no context configuration is available
   * (unit-test component doubles built around mock storages; production components exist
   * only for open storages, which always carry one). Resolved lazily on each limiter
   * check: the check runs only on the rare disagreement path, so the map lookup is
   * negligible and component construction stays free of configuration-lifecycle ordering
   * concerns.
   */
  private long nullRecheckErrorIntervalNanos() {
    final var contextConfiguration = storage.getContextConfiguration();
    final int intervalSecs =
        contextConfiguration != null
            ? contextConfiguration.getValueAsInteger(
                GlobalConfiguration.STORAGE_OPTIMISTIC_READ_NULL_RECHECK_REPORT_INTERVAL_SECS)
            : GlobalConfiguration.STORAGE_OPTIMISTIC_READ_NULL_RECHECK_REPORT_INTERVAL_SECS
                .getValueAsInteger();
    return TimeUnit.SECONDS.toNanos(intervalSecs);
  }

  /**
   * Records accesses for the cache entries that the outermost attempt validated.
   * The pinned read path already records accesses for pinned pages.
   */
  protected final void recordOptimisticAccesses(final OptimisticReadScope scope) {
    if (!scope.isOutermostAttempt()) {
      return;
    }
    for (int i = 0; i < scope.count(); i++) {
      if (scope.isPinned(i)) {
        continue;
      }
      readCache.recordOptimisticAccess(scope.getEntry(i));
    }
  }
}
