package com.jetbrains.youtrackdb.internal.core.storage.cache.local;

import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.LogSequenceNumber;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.WriteAheadLog;
import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.file.Path;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import javax.annotation.Nullable;

/**
 * Conservative durable-page candidates, independent of cache flush bookkeeping.
 *
 * <p>Marking takes neither ordering domain. The caller serializes marks of the same page with
 * its page exclusive lock, as LockFreeReadCache does. Different pages can be marked concurrently.
 * The caller excludes page writers at a backup switch and excludes writers for a file during its
 * identity reset or deletion. The total lock order is
 * save order, external file inventory, then generation state. Save-order holders must not wait for
 * transactions, write pauses, or exclusive storage state.
 *
 * <p>Startup loading, verification and resolution run on one thread. The caller excludes backup
 * and checkpoint work throughout these startup operations.
 */
public final class ChangedPageTracker {

  static final int SEGMENT_WORDS = 512;
  static final int SEGMENT_BYTES = SEGMENT_WORDS * Long.BYTES;
  private static final VarHandle WORD = MethodHandles.arrayElementVarHandle(long[].class);
  private final ReentrantLock saveOrder = new ReentrantLock();
  private final ReentrantLock generationState = new ReentrantLock();
  private final AtomicLong failures = new AtomicLong();
  private final MutationClock mutations = new MutationClock();
  private long savedMutationVersion = -1;
  // Only a completed durable invalidation proves absence. Access requires save order.
  private boolean trustedFileMayExist = true;
  @Nullable private LogSequenceNumber durableCoverageLsn;
  private final AllocationObserver allocations;
  private final FileIndex<FileIdentity> identities = new FileIndex<>();
  private volatile Generation active;
  @Nullable private SealedGeneration sealed;
  private UUID trackerId = UUID.randomUUID();
  @Nullable private UUID lastCompleted;
  private long savedFailureVersion = -1;
  private boolean historyTrusted;
  private boolean startupVerificationPending;
  @Nullable private UUID pendingResetId;
  private long pendingResetVersion = -1;
  // Exists only under save order. It contains no bitmap copy.
  @Nullable private CompletionProposal completionProposal;

  public ChangedPageTracker() {
    this(kind -> {
    });
  }

  /** Test-only allocation and bit-publication observation, not an operator setting. */
  ChangedPageTracker(AllocationObserver allocations) {
    this.allocations = allocations;
    active = new Generation(allocations, mutations);
  }

  /** Sets a mark before transaction completion while the caller holds the page exclusive lock. */
  void mark(int fileId, long pageIndex) {
    try {
      checkFileId(fileId);
      if (pageIndex < 0) {
        throw new IllegalArgumentException("Negative page index");
      }
      var generation = active;
      var bitmap = generation.files.get(fileId);
      // The steady path needs only the generation's file lookup, not the identity registry.
      if (bitmap == null || !bitmap.identity.valid) {
        bitmap = generation.file(fileId, identity(fileId));
      }
      if (bitmap == null) {
        throw new IllegalStateException("File identity changed during marking");
      }
      bitmap.or(pageIndex >>> 6, 1L << (pageIndex & 63));
    } catch (RuntimeException | Error failure) {
      invalidate();
      throw failure;
    }
  }

  private FileIdentity identity(int fileId) {
    var existing = identities.get(fileId);
    if (existing != null) {
      return existing;
    }
    allocations.beforeAllocation(Allocation.IDENTITY);
    var created = new FileIdentity();
    var winner = identities.putIfAbsent(fileId, created);
    return winner == null ? created : winner;
  }

  /** Allocation-free loss of trust, also safe when the cause is exhausted heap memory. */
  void invalidate() {
    failures.incrementAndGet();
  }

  /** Live trust, including startup gating and any trust loss after verification. */
  public boolean isTrusted() {
    generationState.lock();
    try {
      return !startupVerificationPending && historyTrusted && savedFailureVersion == failures.get();
    } finally {
      generationState.unlock();
    }
  }

  /**
   * Establishes a boundary under the caller's short write pause, without waiting for save order.
   * A null result signals a pending backup and requires a full read without a third generation.
   */
  @Nullable SealedGeneration beginBackup() {
    return beginBoundary(null, true).internalSeal();
  }

  ChangedPageTrackerBackup.Context beginBoundary(
      @Nullable ChangedPageTrackerBackup.Continuity head, boolean capable) {
    generationState.lock();
    try {
      if (sealed != null) {
        invalidate();
        return ChangedPageTrackerBackup.context(this, null, resetIdentifier(failures.get()),
            null, false, head, capable);
      }
      long version = failures.get();
      UUID identifier = resetIdentifier(version);
      boolean trusted = !startupVerificationPending && historyTrusted
          && savedFailureVersion == version;
      allocations.beforeBoundaryAllocation(BoundaryAllocation.REPLACEMENT);
      var replacement = new Generation(allocations, mutations);
      allocations.beforeBoundaryAllocation(BoundaryAllocation.SEAL);
      var boundary = new SealedGeneration(UUID.randomUUID(), active, identifier, version);
      allocations.beforeBoundaryAllocation(BoundaryAllocation.HANDLE);
      var handle = ChangedPageTrackerBackup.handle(this, boundary);
      allocations.beforeBoundaryAllocation(BoundaryAllocation.CONTEXT);
      var context = ChangedPageTrackerBackup.context(this, handle, identifier,
          savedFailureVersion == version ? lastCompleted : null, trusted, head, capable);
      // All fallible construction precedes ownership publication.
      sealed = boundary;
      active = replacement;
      mutations.changed();
      return context;
    } catch (RuntimeException | Error failure) {
      invalidate();
      throw failure;
    } finally {
      generationState.unlock();
    }
  }

  /**
   * Records confirmed durable completion. An untrusted backup must have read all pages.
   * Only an unchanged history since the boundary can establish new continuity.
   */
  void retire(SealedGeneration expected) {
    saveOrder.lock();
    generationState.lock();
    try {
      requireSealed(expected);
      long version = failures.get();
      historyTrusted = !startupVerificationPending
          && expected.failureVersion() == version && savedFailureVersion == version
          && expected.trackerIdentifier().equals(trackerId);
      lastCompleted = historyTrusted ? expected.identifier() : null;
      sealed = null;
      mutations.changed();
    } finally {
      generationState.unlock();
      saveOrder.unlock();
    }
  }

  /** Failure and Q-f custom-output cleanup share this merge without advancing continuity. */
  void mergeBack(SealedGeneration expected) {
    saveOrder.lock();
    try {
      Generation target;
      generationState.lock();
      try {
        requireSealed(expected);
        target = active;
      } finally {
        generationState.unlock();
      }
      // Keep sealed published until merging finishes. A switch must not overtake this merge.
      expected.pages().forEachFile((fileId, source) -> {
        var destination = target.file(fileId, source.identity);
        if (destination != null) {
          source.forEachWord(destination::or);
        }
      });
      generationState.lock();
      try {
        sealed = null;
        mutations.changed();
      } finally {
        generationState.unlock();
      }
    } catch (RuntimeException | Error failure) {
      invalidate();
      throw failure;
    } finally {
      saveOrder.unlock();
    }
  }

  /** Startup discards the loaded seal identifier, but preserves the last completed identifier. */
  void mergeLoadedSealed() {
    saveOrder.lock();
    try {
      SealedGeneration loaded;
      generationState.lock();
      try {
        loaded = sealed;
      } finally {
        generationState.unlock();
      }
      if (loaded != null) {
        mergeBack(loaded);
      }
    } finally {
      saveOrder.unlock();
    }
  }

  /** Creation and reuse start an empty file identity. The next mark creates its metadata lazily. */
  void resetFile(int fileId) {
    deleteFile(fileId);
  }

  /**
   * Takes only generation state after the caller's file inventory operation. Detached bitmaps are
   * not cleared or reused. Captured references remain readable. A merge that publishes after
   * deletion removes its invalid entry, without touching a reused identifier's bitmap.
   */
  void deleteFile(int fileId) {
    checkFileId(fileId);
    generationState.lock();
    try {
      var identity = identities.remove(fileId);
      if (identity != null) {
        identity.valid = false;
      }
      active.files.remove(fileId);
      if (sealed != null) {
        sealed.pages().files.remove(fileId);
      }
      // Even an empty reset establishes a new file identity for future marks.
      mutations.changed();
    } finally {
      generationState.unlock();
    }
  }

  /**
   * Publishes coverage or durably invalidates the side file before its associated bounded WAL cut.
   * The caller supplies a boundary already lowered by active-segment, operation-table and cache
   * protections. An operation-table entry may name a segment below the anchor. Fix the boundary
   * before capture and never raise it. Fuzzy callers fix it before data-file synchronization.
   * Full-flush callers fix it after cache flush and protection checks. This method never resamples
   * the anchor or raises the preflight boundary.
   *
   * <p>Call only after required data synchronization succeeds, the double-write checkpoint bracket
   * ends and the write-cache file inventory lock is released. The save-order holder must not start
   * transactions or wait for a write pause or exclusive storage state. In this method, short
   * generation-state locks and WAL cut locks are taken only after entering save order. Release WAL
   * cut locks before tracker filesystem work. Code holding WAL cut locks must not enter save order.
   * No generation state or WAL cutting lock spans tracker filesystem operations.
   *
   * <p>An unavailable preflight returns without capture, save or cut. A no-removal prediction is
   * not a WAL health check. It skips capture and save, but still invokes the bounded cut, as does
   * unchanged durable state. Retention changes can only lower that cut or make it a no-op.
   * A cutter failure can follow completed publication or invalidation. Cutting can remove segments
   * incrementally, so that failure does not promise rollback.
   *
   * @throws IOException if preflight or cutting fails, or side-file invalidation is not durable
   */
  public CheckpointResult checkpoint(Path sideFile, WriteAheadLog wal, long fixedBoundary)
      throws IOException {
    return checkpoint(sideFile, wal, fixedBoundary, new ChangedPageTrackerFile.FileOperations());
  }

  CheckpointResult checkpoint(Path sideFile, WriteAheadLog wal, long fixedBoundary,
      ChangedPageTrackerFile.FileOperations files) throws IOException {
    saveOrder.lock();
    try {
      var preflight = preflightForCheckpoint(wal, fixedBoundary);
      return preflight == null
          ? new CheckpointResult(CheckpointOutcome.PREFLIGHT_UNAVAILABLE, false)
          : finishCheckpoint(sideFile, wal, preflight, files, null, false);
    } finally {
      saveOrder.unlock();
    }
  }

  @Nullable public static WriteAheadLog.CutPreflight preflightForCheckpoint(
      WriteAheadLog wal, long fixedBoundary) throws IOException {
    final WriteAheadLog.CutPreflight preflight;
    try {
      preflight = wal.preflightCut(fixedBoundary);
    } catch (IllegalStateException | NoSuchElementException unavailable) {
      return null;
    }
    if (preflight == null) {
      throw new IllegalStateException("WAL cut preflight is required");
    }
    return preflight;
  }

  /** Publishes and cuts at the frozen boundary after WAL and data synchronization. */
  public CheckpointResult checkpointOrdered(Path sideFile, WriteAheadLog wal,
      WriteAheadLog.CutPreflight preflight, boolean callFsync,
      Consumer<Throwable> forceFailureRecorder) throws IOException {
    Objects.requireNonNull(forceFailureRecorder);
    saveOrder.lock();
    try {
      return finishCheckpoint(sideFile, wal, preflight,
          new ChangedPageTrackerFile.FileOperations(), forceFailureRecorder, callFsync);
    } finally {
      saveOrder.unlock();
    }
  }

  private CheckpointResult finishCheckpoint(Path sideFile, WriteAheadLog wal,
      WriteAheadLog.CutPreflight preflight, ChangedPageTrackerFile.FileOperations files,
      @Nullable Consumer<Throwable> forceFailureRecorder, boolean callFsync) throws IOException {
    var outcome = CheckpointOutcome.NO_SAVE;
    if (preflight.removesSegments()) {
      var coverage = preflight.coverageLsn();
      if (coverage == null) {
        throw new IllegalStateException("Removing WAL cut requires retained-record coverage");
      }
      if (hasUnsavedChanges(coverage)) {
        var saved =
            ChangedPageTrackerFile.save(sideFile, this, coverage, files, forceFailureRecorder);
        if (!saved.allowsWalCut()) {
          throw new IOException("Changed-page tracker side-file invalidation failed: " + sideFile);
        }
        if (forceFailureRecorder != null && saved != ChangedPageTrackerFile.SaveResult.SAVED) {
          throw new IOException("Changed-page tracker publication failed: " + sideFile);
        }
        outcome = saved == ChangedPageTrackerFile.SaveResult.SAVED
            ? CheckpointOutcome.SAVED : CheckpointOutcome.INVALIDATED;
      }
    }
    if (forceFailureRecorder != null && outcome == CheckpointOutcome.NO_SAVE) {
      if (callFsync && !files.windows()) {
        files.forceFolder(sideFile.toAbsolutePath().getParent(), forceFailureRecorder);
      }
      if (!preflight.removesSegments()) {
        return new CheckpointResult(outcome, false);
      }
    }
    // Preserve inherited cancellation without letting it close channels during the cut.
    boolean interrupted = Thread.interrupted();
    try {
      return new CheckpointResult(outcome,
          wal.cutAllSegmentsSmallerThan(preflight.effectiveBoundary()));
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /** The side-file action, distinct from whether the later bounded cut actually removed WAL. */
  public enum CheckpointOutcome {
    NO_SAVE, SAVED, INVALIDATED, PREFLIGHT_UNAVAILABLE
  }

  /** Unavailability has no cut invocation. Other outcomes report the real bounded cut result. */
  public record CheckpointResult(CheckpointOutcome outcome, boolean segmentsRemoved) {
  }

  /**
   * Unknown-content adoption holds an applied atomic operation or storage state write exclusion.
   * It holds no inventory lock while waiting for save order or performing invalidation I/O.
   */
  public void durableDistrust(Path sideFile) throws IOException {
    var failure = ChangedPageTrackerFile.invalidateWithCause(sideFile, this,
        new ChangedPageTrackerFile.FileOperations());
    if (failure != null) {
      throw new IOException("Failed to durably distrust changed-page tracker: " + sideFile,
          failure);
    }
  }

  boolean trustedFileMayExist() {
    requireSaveOrder();
    return trustedFileMayExist;
  }

  void trustedFileMayExist(boolean value) {
    requireSaveOrder();
    trustedFileMayExist = value;
  }

  /** Later save code holds this domain from capture through publication and the associated cut. */
  ReentrantLock saveOrderLock() {
    return saveOrder;
  }

  /**
   * Captures identifiers and live references together. It does not clone any bitmap.
   * A pending reset proposes the identifier that the side file must store on a successful save.
   */
  SaveState capture() {
    requireSaveOrder();
    // Read before capture. Mutators publish their state before incrementing the clock.
    // A change missed by the streaming capture remains unsaved after publication.
    long mutationVersion = mutationVersion();
    generationState.lock();
    try {
      long version = failures.get();
      boolean reset = version != savedFailureVersion;
      var proposal = completionProposal;
      boolean completionTrusted = proposal != null && proposal.eligible
          && proposal.boundary.failureVersion() == version && !startupVerificationPending;
      var state = new SaveState(completionTrusted ? proposal.boundary.trackerIdentifier()
          : resetIdentifier(version),
          completionTrusted ? proposal.boundary.identifier() : reset ? null : lastCompleted,
          completionTrusted || (!reset && !startupVerificationPending && historyTrusted),
          active, sealed, version, reset, mutationVersion);
      if (proposal != null) {
        proposal.captured = state;
      }
      return state;
    } finally {
      generationState.unlock();
    }
  }

  /** A captured state cannot certify coverage if a mark failed after capture. */
  boolean isCaptureValid(SaveState state) {
    requireSaveOrder();
    return state.failureVersion() == failures.get();
  }

  /**
   * Explicit hook for successful durable publication. Check its result before certifying a cut.
   * A checkpoint reset does not recover missing backup history or enable selective reads.
   */
  boolean saveSucceeded(SaveState state) {
    return saveSucceeded(state, null);
  }

  /** Records only the version read before capture, never the live version after disk I/O. */
  boolean saveSucceeded(SaveState state, @Nullable LogSequenceNumber coverageLsn) {
    requireSaveOrder();
    generationState.lock();
    try {
      if (!isCaptureValid(state)) {
        return false;
      }
      if (state.resetsTracker() || completionProposal != null) {
        trackerId = state.trackerIdentifier();
        lastCompleted = completionProposal == null ? null : state.lastCompletedIdentifier();
        historyTrusted = completionProposal != null && state.trusted();
        savedFailureVersion = state.failureVersion();
      }
      // Installing the proposed identifier applies the captured state, not a new mutation.
      // Coverage belongs to this publication and is compared separately from the mutation clock.
      durableCoverageLsn = coverageLsn;
      savedMutationVersion = state.mutationVersion();
      return isCaptureValid(state);
    } finally {
      generationState.unlock();
    }
  }

  /** A reset proposal is stable across begin, checkpoint and completion at one failure version. */
  private UUID resetIdentifier(long version) {
    if (version == savedFailureVersion) {
      return trackerId;
    }
    if (pendingResetId == null || pendingResetVersion != version) {
      pendingResetId = UUID.randomUUID();
      pendingResetVersion = version;
    }
    return pendingResetId;
  }

  /** Capture once so file removal cannot change an in-progress candidate stream. */
  @Nullable FileBitmap candidateBitmap(SealedGeneration boundary, int fileId) {
    checkFileId(fileId);
    generationState.lock();
    try {
      return sealed == boundary ? boundary.pages().files.get(fileId) : null;
    } finally {
      generationState.unlock();
    }
  }

  /** Live trust for an owned boundary, including failures since its capture. */
  boolean isBoundaryTrusted(SealedGeneration boundary) {
    generationState.lock();
    try {
      long version = failures.get();
      return sealed == boundary && boundary.failureVersion() == version
          && !startupVerificationPending && historyTrusted && savedFailureVersion == version;
    } finally {
      generationState.unlock();
    }
  }

  void validateBoundary(SealedGeneration boundary) {
    requireSaveOrder();
    generationState.lock();
    try {
      requireSealed(boundary);
    } finally {
      generationState.unlock();
    }
  }

  void stageCompletion(SealedGeneration boundary, boolean fullRead, boolean selectionEligible) {
    requireSaveOrder();
    generationState.lock();
    try {
      requireSealed(boundary);
      var proposal = new CompletionProposal(boundary, fullRead
          || (selectionEligible && !startupVerificationPending && historyTrusted
              && savedFailureVersion == failures.get()));
      completionProposal = proposal;
      // Trust is installed only by validated publication, never by preliminary validation.
      historyTrusted = false;
      lastCompleted = null;
      sealed = null;
      mutations.changed();
    } finally {
      generationState.unlock();
    }
  }

  void beforeCompletionCapture() {
    allocations.beforeCompletionCapture();
  }

  boolean completionInstalled(SealedGeneration boundary) {
    requireSaveOrder();
    var state = Objects.requireNonNull(completionProposal).captured;
    return state != null && state.trusted() && isCaptureValid(state)
        && boundary.trackerIdentifier().equals(state.trackerIdentifier())
        && boundary.identifier().equals(state.lastCompletedIdentifier()) && isTrusted();
  }

  void clearCompletion() {
    requireSaveOrder();
    completionProposal = null;
  }

  private static final class CompletionProposal {

    private final SealedGeneration boundary;
    private final boolean eligible;
    @Nullable private SaveState captured;

    private CompletionProposal(SealedGeneration boundary, boolean eligible) {
      this.boundary = boundary;
      this.eligible = eligible;
    }
  }

  /**
   * Includes marks, identities, generation references, continuity, trust and coverage.
   * Requires save order so merge-back cannot expose bits before its version increment.
   */
  boolean hasUnsavedChanges(LogSequenceNumber coverageLsn) {
    requireSaveOrder();
    generationState.lock();
    try {
      return savedMutationVersion != mutationVersion()
          || !Objects.equals(durableCoverageLsn, coverageLsn);
    } finally {
      generationState.unlock();
    }
  }

  @Nullable LogSequenceNumber durableCoverageLsn() {
    generationState.lock();
    try {
      return durableCoverageLsn;
    } finally {
      generationState.unlock();
    }
  }

  /** Toggles the trust gate under the class's startup threading contract. */
  void startupVerificationPending(boolean pending) {
    generationState.lock();
    try {
      if (startupVerificationPending != pending) {
        startupVerificationPending = pending;
        // A save made while pending must not hide a later trust resolution.
        mutations.changed();
      }
    } finally {
      generationState.unlock();
    }
  }

  private long mutationVersion() {
    return failures.get() + mutations.version();
  }

  /** A validated, private restoration has no concurrent writers before startup replay. */
  void loadedCoverage(LogSequenceNumber coverageLsn) {
    durableCoverageLsn = coverageLsn;
    savedMutationVersion = mutationVersion();
  }

  private void requireSaveOrder() {
    if (!saveOrder.isHeldByCurrentThread()) {
      throw new IllegalStateException("Save-order domain is required");
    }
  }

  private void requireSealed(SealedGeneration expected) {
    if (sealed != expected) {
      invalidate();
      throw new IllegalStateException("Sealed generation does not match");
    }
  }

  private static void checkFileId(int fileId) {
    if (fileId <= 0) {
      throw new IllegalArgumentException("Internal file identifier must be positive");
    }
  }

  /**
   * No-I/O streaming restoration for a validated side file. Trust still needs the caller's WAL
   * coverage check. The builder shares one identity per file across both loaded generations.
   */
  static Restoration restoration(UUID trackerIdentifier, @Nullable UUID lastCompletedIdentifier,
      boolean trusted, @Nullable UUID sealedIdentifier) {
    return new Restoration(trackerIdentifier, lastCompletedIdentifier, trusted, sealedIdentifier);
  }

  static final class Restoration {

    private final ChangedPageTracker tracker = new ChangedPageTracker();
    private boolean finished;

    private Restoration(UUID trackerIdentifier, @Nullable UUID lastCompletedIdentifier,
        boolean trusted, @Nullable UUID sealedIdentifier) {
      tracker.trackerId = Objects.requireNonNull(trackerIdentifier);
      tracker.lastCompleted = lastCompletedIdentifier;
      tracker.historyTrusted = trusted;
      tracker.savedFailureVersion = 0;
      if (sealedIdentifier != null) {
        tracker.sealed = new SealedGeneration(sealedIdentifier,
            new Generation(tracker.allocations, tracker.mutations),
            trackerIdentifier, 0);
      }
    }

    void activeWord(int fileId, long wordIndex, long bits) {
      word(tracker.active, fileId, wordIndex, bits);
    }

    void sealedWord(int fileId, long wordIndex, long bits) {
      var loaded = tracker.sealed;
      if (loaded == null) {
        throw new IllegalStateException("No loaded sealed generation");
      }
      word(loaded.pages(), fileId, wordIndex, bits);
    }

    private void word(Generation generation, int fileId, long wordIndex, long bits) {
      requireOpen();
      checkFileId(fileId);
      if (wordIndex < 0 || wordIndex > (Long.MAX_VALUE >>> 6)) {
        throw new IllegalArgumentException("Invalid bitmap word index");
      }
      if (bits != 0) {
        var bitmap = generation.file(fileId, tracker.identity(fileId));
        Objects.requireNonNull(bitmap).or(wordIndex, bits);
      }
    }

    ChangedPageTracker build() {
      requireOpen();
      finished = true;
      return tracker;
    }

    private void requireOpen() {
      if (finished) {
        throw new IllegalStateException("Restoration is complete");
      }
    }
  }

  record SaveState(UUID trackerIdentifier, @Nullable UUID lastCompletedIdentifier, boolean trusted,
      Generation active, @Nullable SealedGeneration sealed, long failureVersion,
      boolean resetsTracker, long mutationVersion) {
  }

  record SealedGeneration(UUID identifier, Generation pages, UUID trackerIdentifier,
      long failureVersion) {
  }

  static final class Generation {

    private final FileIndex<FileBitmap> files = new FileIndex<>();
    private final AllocationObserver allocations;
    private final MutationClock mutations;

    private Generation(AllocationObserver allocations, MutationClock mutations) {
      this.allocations = allocations;
      this.mutations = mutations;
    }

    @Nullable private FileBitmap file(int fileId, FileIdentity identity) {
      while (identity.valid) {
        var existing = files.get(fileId);
        if (existing != null) {
          if (existing.identity == identity) {
            return existing;
          }
          if (existing.identity.valid) {
            // An old merge must not replace marks belonging to a reused file identifier.
            return null;
          }
        }
        allocations.beforeAllocation(Allocation.FILE);
        var created = new FileBitmap(identity, allocations, mutations);
        boolean published = existing == null ? files.putIfAbsent(fileId, created) == null
            : files.replace(fileId, existing, created);
        if (published) {
          // Deletion can run while allocation or publication is in flight. Remove only our entry.
          if (!identity.valid) {
            files.remove(fileId, created);
            return null;
          }
          return created;
        }
      }
      return null;
    }

    /** Ascending candidates, without duplicates or a materialized page list. */
    void forEachCandidate(int fileId, LongConsumer consumer) {
      checkFileId(fileId);
      var bitmap = files.get(fileId);
      if (bitmap != null) {
        bitmap.forEachWord((wordIndex, value) -> {
          long remaining = value;
          while (remaining != 0) {
            consumer.accept((wordIndex << 6) + Long.numberOfTrailingZeros(remaining));
            remaining &= remaining - 1;
          }
        });
      }
    }

    /** Streaming access for later persistence, with ascending internal file identifiers. */
    void forEachFile(BiConsumer<Integer, FileBitmap> consumer) {
      files.forEach((fileId, bitmap) -> {
        if (bitmap.identity.valid) {
          consumer.accept(fileId, bitmap);
        }
      });
    }
  }

  /**
   * Primitive-key compressed radix index. Each immutable branch tests the highest bit that
   * distinguishes its children. A lookup reads at most 31 branches and creates no objects.
   * Structural updates copy only their search path, then publish the complete tree by root CAS.
   * Removal collapses the parent into its surviving child, leaving no historical key paths.
   */
  private static final class FileIndex<T> {

    private final AtomicReference<FileEntry<T>> root = new AtomicReference<>();

    @Nullable private T get(int key) {
      return get(root.get(), key);
    }

    @Nullable private static <T> T get(@Nullable FileEntry<T> entry, int key) {
      while (entry != null && entry.bit != 0) {
        entry = (key & entry.bit) == 0 ? entry.left : entry.right;
      }
      return entry != null && entry.key == key ? entry.value : null;
    }

    @Nullable private T putIfAbsent(int key, T value) {
      while (true) {
        var before = root.get();
        var existing = get(before, key);
        if (existing != null) {
          return existing;
        }
        if (root.compareAndSet(before, put(before, key, value))) {
          return null;
        }
      }
    }

    private boolean replace(int key, T expected, T value) {
      return change(key, expected, value);
    }

    @Nullable private T remove(int key) {
      while (true) {
        var before = root.get();
        var existing = get(before, key);
        if (existing == null || root.compareAndSet(before, remove(before, key))) {
          return existing;
        }
      }
    }

    private boolean remove(int key, T expected) {
      return change(key, expected, null);
    }

    private boolean change(int key, T expected, @Nullable T value) {
      while (true) {
        var before = root.get();
        // Identity comparison prevents a late cleanup from removing a reused file's bitmap.
        if (get(before, key) != expected) {
          return false;
        }
        var after = value == null ? remove(before, key) : put(before, key, value);
        if (root.compareAndSet(before, after)) {
          return true;
        }
      }
    }

    private static <T> FileEntry<T> put(@Nullable FileEntry<T> entry, int key, T value) {
      if (entry == null) {
        return new FileEntry<>(key, 0, value, null, null);
      }
      int differingBit = Integer.highestOneBit(key ^ entry.key);
      if (differingBit > entry.bit) {
        var leaf = new FileEntry<>(key, 0, value, null, null);
        return (key & differingBit) == 0
            ? new FileEntry<>(key, differingBit, null, leaf, entry)
            : new FileEntry<>(key, differingBit, null, entry, leaf);
      }
      if (entry.bit == 0) {
        return new FileEntry<>(key, 0, value, null, null);
      }
      if ((key & entry.bit) == 0) {
        return new FileEntry<>(entry.key, entry.bit, null,
            put(entry.left, key, value), entry.right);
      }
      return new FileEntry<>(entry.key, entry.bit, null,
          entry.left, put(entry.right, key, value));
    }

    @Nullable private static <T> FileEntry<T> remove(FileEntry<T> entry, int key) {
      // The caller found this key in the same immutable root before entering this recursion.
      if (entry.bit == 0) {
        return null;
      }
      if ((key & entry.bit) == 0) {
        var remaining = remove(Objects.requireNonNull(entry.left), key);
        return remaining == null ? entry.right
            : new FileEntry<>(entry.key, entry.bit, null, remaining, entry.right);
      }
      var remaining = remove(Objects.requireNonNull(entry.right), key);
      return remaining == null ? entry.left
          : new FileEntry<>(entry.key, entry.bit, null, entry.left, remaining);
    }

    private void forEach(BiConsumer<Integer, T> consumer) {
      visit(root.get(), consumer);
    }

    private static <T> void visit(@Nullable FileEntry<T> entry, BiConsumer<Integer, T> consumer) {
      if (entry == null) {
        return;
      }
      if (entry.bit == 0) {
        consumer.accept(entry.key, entry.value);
      } else {
        visit(entry.left, consumer);
        visit(entry.right, consumer);
      }
    }

    private static final class FileEntry<T> {

      private final int key;
      private final int bit;
      @Nullable private final T value;
      @Nullable private final FileEntry<T> left;
      @Nullable private final FileEntry<T> right;

      private FileEntry(int key, int bit, @Nullable T value, @Nullable FileEntry<T> left,
          @Nullable FileEntry<T> right) {
        this.key = key;
        this.bit = bit;
        this.value = value;
        this.left = left;
        this.right = right;
      }
    }
  }

  private static final class FileIdentity {

    private volatile boolean valid = true;
  }

  static final class FileBitmap {

    private final FileIdentity identity;
    private final RadixTree segments;
    private final AllocationObserver allocations;
    private final MutationClock mutations;

    private FileBitmap(FileIdentity identity, AllocationObserver allocations,
        MutationClock mutations) {
      this.identity = identity;
      this.allocations = allocations;
      this.mutations = mutations;
      segments = new RadixTree(allocations);
    }

    void forEachCandidate(long upperBound, ChangedPageTrackerBackup.CandidateConsumer consumer)
        throws IOException {
      if (upperBound > 0) {
        RadixTree.candidates(segments.root.get(), 0, upperBound, consumer);
      }
    }

    private void or(long wordIndex, long bits) {
      if (!identity.valid) {
        return;
      }
      long segmentIndex = wordIndex >>> 9;
      var slot = segments.leaf(segmentIndex);
      int index = (int) (segmentIndex & 255);
      var segment = (long[]) slot.get(index);
      if (segment == null) {
        allocations.beforeAllocation(Allocation.SEGMENT);
        var created = new long[SEGMENT_WORDS];
        if (slot.compareAndSet(index, null, created)) {
          segment = created;
          mutations.changed();
        } else {
          segment = (long[]) slot.get(index);
        }
      }
      int word = (int) (wordIndex & (SEGMENT_WORDS - 1));
      long existing = (long) WORD.getVolatile(segment, word);
      if ((existing & bits) != bits) {
        long before = publishBits(segment, word, bits);
        if ((before & bits) != bits) {
          mutations.changed();
        }
      }
    }

    private long publishBits(long[] segment, int word, long bits) {
      // The test seam belongs to publication so tests can pause before the visible word change.
      allocations.beforeBitPublication();
      return (long) WORD.getAndBitwiseOr(segment, word, bits);
    }

    /** Nonzero atomic words only. Concurrent additions require the caller's WAL coverage proof. */
    void forEachWord(WordConsumer consumer) {
      segments.visit((segmentIndex, value) -> {
        var segment = (long[]) value;
        for (int word = 0; word < SEGMENT_WORDS; word++) {
          long bits = (long) WORD.getVolatile(segment, word);
          if (bits != 0 && identity.valid) {
            consumer.accept((segmentIndex << 9) + word, bits);
          }
        }
      });
    }
  }

  /**
   * Padded lanes distribute first-bit updates by writer, rather than contending on one counter.
   * Already set bits never touch this clock. A version read sums monotonic lanes before capture.
   * It need not be an atomic snapshot: every observed increment follows its visible state change,
   * and an increment not observed here makes a later version differ. As with an ordinary long
   * sequence, equality assumes fewer than 2^64 mutations between comparisons.
   */
  private static final class MutationClock {

    private static final int LANES = 64;
    private static final int STRIDE = 8;
    private final AtomicLongArray lanes = new AtomicLongArray(LANES * STRIDE);

    private void changed() {
      int lane = (int) (Thread.currentThread().threadId() & (LANES - 1));
      lanes.incrementAndGet(lane * STRIDE);
    }

    private long version() {
      long version = 0;
      for (int lane = 0; lane < LANES; lane++) {
        version += lanes.get(lane * STRIDE);
      }
      return version;
    }
  }

  @FunctionalInterface
  interface WordConsumer {

    void accept(long wordIndex, long bits);
  }

  enum Allocation {
    NODE, IDENTITY, FILE, SEGMENT
  }

  enum BoundaryAllocation {
    REPLACEMENT, SEAL, HANDLE, CONTEXT
  }

  @FunctionalInterface
  interface AllocationObserver {

    void beforeAllocation(Allocation kind);

    default void beforeBitPublication() {
    }

    default void beforeCompletionCapture() {
    }

    default void beforeBoundaryAllocation(BoundaryAllocation kind) {
    }
  }

  /**
   * One level covers the first 256 segments. CAS root growth adds eight key bits at a time, up
   * to the 48 segment-index bits needed for Long.MAX_VALUE pages. Published subtrees never move
   * or disappear, so writers that keep an older root still publish into the current tree.
   */
  private static final class RadixTree {

    private final AllocationObserver allocations;
    private final AtomicReference<Node> root;

    private RadixTree(AllocationObserver allocations) {
      this.allocations = allocations;
      root = new AtomicReference<>(newNode(0));
    }

    private Node newNode(int shift) {
      allocations.beforeAllocation(Allocation.NODE);
      return new Node(shift);
    }

    private AtomicReferenceArray<Object> leaf(long key) {
      var node = root.get();
      while ((key >>> (node.shift + 8)) != 0) {
        var grown = newNode(node.shift + 8);
        grown.slots.set(0, node);
        if (root.compareAndSet(node, grown)) {
          node = grown;
        } else {
          node = root.get();
        }
      }
      while (node.shift > 0) {
        int index = (int) ((key >>> node.shift) & 255);
        var child = (Node) node.slots.get(index);
        if (child == null) {
          var created = newNode(node.shift - 8);
          child = node.slots.compareAndSet(index, null, created)
              ? created : (Node) node.slots.get(index);
        }
        node = child;
      }
      return node.slots;
    }

    /**
     * At most six radix frames cover every nonnegative long page index. The captured sealed
     * bitmap is immutable even if its file identity is invalidated during the callback.
     */
    private static void candidates(Node node, long prefix, long upperBound,
        ChangedPageTrackerBackup.CandidateConsumer consumer) throws IOException {
      for (int index = 0; index < 256; index++) {
        long key = prefix | ((long) index << node.shift);
        if (key > ((upperBound - 1) >>> 15)) {
          return;
        }
        var value = node.slots.get(index);
        if (value == null) {
          continue;
        }
        if (node.shift > 0) {
          candidates((Node) value, key, upperBound, consumer);
          continue;
        }
        var segment = (long[]) value;
        long base = key << 15;
        for (int word = 0; word < SEGMENT_WORDS; word++) {
          long pageBase = base + ((long) word << 6);
          if (pageBase >= upperBound) {
            return;
          }
          long remaining = (long) WORD.getVolatile(segment, word);
          while (remaining != 0) {
            long page = pageBase + Long.numberOfTrailingZeros(remaining);
            if (page >= upperBound) {
              return;
            }
            consumer.accept(page);
            remaining &= remaining - 1;
          }
        }
      }
    }

    private void visit(EntryConsumer consumer) {
      visit(root.get(), 0, consumer);
    }

    private static void visit(Node node, long prefix, EntryConsumer consumer) {
      for (int index = 0; index < 256; index++) {
        var value = node.slots.get(index);
        if (value != null) {
          long key = prefix | ((long) index << node.shift);
          if (node.shift == 0) {
            consumer.accept(key, value);
          } else {
            visit((Node) value, key, consumer);
          }
        }
      }
    }

    private static final class Node {

      private final int shift;
      private final AtomicReferenceArray<Object> slots = new AtomicReferenceArray<>(256);

      private Node(int shift) {
        this.shift = shift;
      }
    }
  }

  @FunctionalInterface
  private interface EntryConsumer {

    void accept(long key, Object value);
  }
}
