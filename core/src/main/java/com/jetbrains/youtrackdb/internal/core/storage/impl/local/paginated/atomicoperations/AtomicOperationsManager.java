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

package com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations;

import com.jetbrains.youtrackdb.api.exception.HighLevelException;
import com.jetbrains.youtrackdb.internal.common.concur.lock.ScalableRWLock;
import com.jetbrains.youtrackdb.internal.common.function.TxConsumer;
import com.jetbrains.youtrackdb.internal.common.function.TxFunction;
import com.jetbrains.youtrackdb.internal.common.log.LogManager;
import com.jetbrains.youtrackdb.internal.core.exception.BaseException;
import com.jetbrains.youtrackdb.internal.core.exception.CommonStorageComponentException;
import com.jetbrains.youtrackdb.internal.core.exception.CoreException;
import com.jetbrains.youtrackdb.internal.core.exception.StorageException;
import com.jetbrains.youtrackdb.internal.core.storage.cache.ApplyPhaseEpoch;
import com.jetbrains.youtrackdb.internal.core.storage.cache.ReadCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.WriteCache;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AtomicOperationIdGen;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation.CommitResult;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.operationsfreezer.FreezeKind;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.operationsfreezer.OperationsFreezer;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.base.StorageComponent;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.LogSequenceNumber;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.WriteAheadLog;
import com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3.BTreeFileStates;
import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/**
 * Manages the lifecycle of atomic operations for the storage engine.
 *
 * <p>Write locks are acquired directly on each {@link StorageComponent}'s
 * {@link com.jetbrains.youtrackdb.internal.common.concur.resource.SharedResourceAbstract
 * ReentrantReadWriteLock}, giving per-component granularity.
 *
 * @since 12/3/13
 */
public class AtomicOperationsManager {

  /** A failed indication update is retryable, not a broken storage engine. */
  public static final class RecoveryIndicationException extends StorageException
      implements HighLevelException {

    public RecoveryIndicationException(String storageName, IOException cause) {
      super(storageName, "Cannot durably set recovery indication before timestamp");
      initCause(cause);
    }
  }

  private final AtomicReference<Runnable> beforeTimestampTestAction = new AtomicReference<>();

  /** Installs a one-shot pause point after admission to this storage's writer window. */
  public void setBeforeTimestampActionForTesting(Runnable action) {
    if (!beforeTimestampTestAction.compareAndSet(null, action)) {
      throw new IllegalStateException("A timestamp test action is already installed");
    }
  }

  public void setFreezeRegisteredActionForTesting(Runnable action) {
    writeOperationsFreezer.setFreezeRegisteredActionForTesting(action);
  }

  public void clearTestActions() {
    beforeTimestampTestAction.set(null);
    writeOperationsFreezer.clearFreezeRegisteredActionForTesting();
  }

  private final AbstractStorage storage;

  @Nonnull
  private final WriteAheadLog writeAheadLog;

  private final CommitProtocolCounters commitProtocolCounters = new CommitProtocolCounters();

  /** Internal commit-apply statistics for this manager's storage lifetime. */
  public CommitProtocolCounters getCommitProtocolCounters() {
    return commitProtocolCounters;
  }

  private final ReadCache readCache;
  private final WriteCache writeCache;
  private final BTreeFileStates.Registry btreeFileStates;

  public BTreeFileStates.Registry getBTreeFileStates() {
    return btreeFileStates;
  }

  private final AtomicOperationIdGen idGen;
  private final ScalableRWLock segmentLock = new ScalableRWLock();
  private final RegistrationCutoffSource registrationCutoffSource = new RegistrationCutoffSource();

  // Only the manager can create a cutoff source. It always samples the same lock and ID
  // generator that the manager uses to allocate and register operations.
  final class RegistrationCutoffSource {

    private RegistrationCutoffSource() {
    }

    long sampleFor(AtomicOperationsTable destination) {
      if (destination != atomicOperationsTable) {
        throw new IllegalArgumentException("Cutoff source belongs to a different operation table");
      }
      // Once sampled, every allocated ID through this cutoff has registered or failed
      // registration. Release the lock before the table scans so writers can register again.
      segmentLock.sharedLock();
      try {
        return idGen.getLastId();
      } finally {
        segmentLock.sharedUnlock();
      }
    }
  }

  private final OperationsFreezer writeOperationsFreezer = new OperationsFreezer();
  private final AtomicOperationsTable atomicOperationsTable;

  // Stable logical-component identity for this storage's lifetime. Retaining epochs in
  // the manager prevents a removed and recreated Java component with the same lock name
  // from escaping readers or writers that still hold the previous component instance.
  private final ConcurrentMap<String, ApplyPhaseEpoch> componentApplyPhaseEpochs =
      new ConcurrentHashMap<>();

  /**
   * Returns the apply epoch shared by every component in this storage with {@code lockName}.
   * The manager owns these identities for its complete lifetime.
   */
  public ApplyPhaseEpoch getApplyPhaseEpoch(String lockName) {
    return componentApplyPhaseEpochs.computeIfAbsent(
        Objects.requireNonNull(lockName), ignored -> new ApplyPhaseEpoch());
  }

  public AtomicOperationsManager(
      AbstractStorage storage, AtomicOperationsTable atomicOperationsTable) {
    this.storage = storage;
    this.writeAheadLog = storage.getWALInstance();
    this.readCache = storage.getReadCache();
    this.writeCache = storage.getWriteCache();
    this.btreeFileStates = new BTreeFileStates.Registry(writeCache);

    this.idGen = storage.getIdGen();
    this.atomicOperationsTable = atomicOperationsTable;
  }

  public AtomicOperation startAtomicOperation() {
    return new AtomicOperationBinaryTracking(storage, readCache, writeCache, writeAheadLog,
        storage.getId(),
        captureSnapshot(), storage.getSharedSnapshotIndex(), storage.getVisibilityIndex(),
        storage.getSnapshotIndexSize(),
        storage.getSharedEdgeSnapshotIndex(), storage.getEdgeVisibilityIndex(),
        storage.getEdgeSnapshotIndexSize(), null, commitProtocolCounters);
  }

  /** Captures a snapshot using a cutoff at which all allocated operations are registered. */
  public AtomicOperationsTable.AtomicOperationsSnapshot captureSnapshot() {
    return atomicOperationsTable.snapshotWithRegistrationCutoff(registrationCutoffSource);
  }

  public void startToApplyOperations(AtomicOperation atomicOperation) {
    startToApplyOperations(atomicOperation, false, null, true);
  }

  /**
   * The schema-armed variant of {@link #startToApplyOperations(AtomicOperation)}: a
   * schema-carrying commit's apply threads its arm signal and the shared gate-exception factory
   * into the freezer, whose loop-top and park-decision checkpoints then abort the entrant loudly
   * instead of parking it while an operator freeze is active. Data commits and the internal
   * atomic-operation wrappers use the unarmed variant — their freezer semantics are byte-for-byte
   * unchanged.
   */
  public void startToApplyOperations(AtomicOperation atomicOperation, final boolean schemaArmed,
      @Nullable final Supplier<? extends BaseException> schemaGate) {
    startToApplyOperations(atomicOperation, schemaArmed, schemaGate, false);
  }

  private void startToApplyOperations(
      AtomicOperation atomicOperation,
      final boolean schemaArmed,
      @Nullable final Supplier<? extends BaseException> schemaGate,
      final boolean moveToErrorOnFailure) {
    var freezerEntered = false;
    var tableRegistered = false;
    var commitTs = -1L;
    try {
      writeOperationsFreezer.startOperation(schemaArmed, schemaGate);
      freezerEntered = true;
      storage.checkRequiredForceFailureAtAdmission();
      // Checkpoint clearing excludes admitted writers. Do not enter another freezer or
      // acquire the storage state lock here: either could self-wait during shutdown.
      try {
        storage.ensureRecoveryIndicationBeforeTimestamp();
      } catch (IOException failure) {
        throw new RecoveryIndicationException(storage.getName(), failure);
      }
      if (beforeTimestampTestAction.get() != null) {
        final var beforeTimestamp = beforeTimestampTestAction.getAndSet(null);
        if (beforeTimestamp != null) {
          beforeTimestamp.run();
        }
      }

      // Register timestamps under the segment lock in increasing order. Read the WAL segment
      // first so a failed segment read cannot leave an unregistered timestamp in a snapshot.
      segmentLock.exclusiveLock();
      try {
        final var activeSegment = writeAheadLog.activeSegment();
        commitTs = idGen.nextId();
        atomicOperationsTable.startOperation(commitTs, activeSegment);
        // A failed registration owns no entry. Rolling it back could mark another live
        // operation as rolled back, so only release an entry after registration succeeds.
        tableRegistered = true;
      } finally {
        segmentLock.exclusiveUnlock();
      }

      atomicOperation.startToApplyOperations(commitTs);
    } catch (RuntimeException | Error startupFailure) {
      // Internal wrappers previously entered endAtomicOperation on startup failure. Preserve
      // their error-state transition without changing the direct-commit shutdown policy.
      if (moveToErrorOnFailure) {
        try {
          storage.moveToErrorStateIfNeeded(startupFailure);
        } catch (RuntimeException | Error cleanupFailure) {
          suppressCleanupFailure(startupFailure, cleanupFailure);
        }
      }
      // Startup has staged ownership. Release only stages that completed, and retain the
      // startup failure as the primary exception if any cleanup stage also fails.
      if (tableRegistered) {
        try {
          atomicOperationsTable.rollbackOperation(commitTs);
        } catch (RuntimeException | Error cleanupFailure) {
          suppressCleanupFailure(startupFailure, cleanupFailure);
        }
      }
      try {
        atomicOperation.deactivate();
      } catch (RuntimeException | Error cleanupFailure) {
        suppressCleanupFailure(startupFailure, cleanupFailure);
      }
      if (freezerEntered) {
        try {
          writeOperationsFreezer.endOperation();
        } catch (RuntimeException | Error cleanupFailure) {
          suppressCleanupFailure(startupFailure, cleanupFailure);
        }
      }
      throw startupFailure;
    }
  }

  private static void suppressCleanupFailure(Throwable startupFailure, Throwable cleanupFailure) {
    if (startupFailure != cleanupFailure) {
      startupFailure.addSuppressed(cleanupFailure);
    }
  }

  public <T> T calculateInsideAtomicOperation(final TxFunction<T> function)
      throws IOException {
    Throwable error = null;
    var applyStarted = false;
    final var atomicOperation = startAtomicOperation();
    try {
      startToApplyOperations(atomicOperation);
      applyStarted = true;
      return function.accept(atomicOperation);
    } catch (RecoveryIndicationException e) {
      throw new IOException("Cannot start atomic write without recovery indication", e);
    } catch (Exception | AssertionError e) {
      // AssertionError is included so a -ea-only assert thrown from the lambda body
      // routes through endAtomicOperation(op, error) for rollback, rather than
      // bypassing the catch, leaving error=null, and committing the op as if it
      // succeeded. The error variable is typed Throwable and BaseException.wrapException
      // accepts Throwable as its cause, so no further signature change is needed.
      // Error superclasses other than AssertionError (OutOfMemoryError,
      // StackOverflowError, LinkageError) are deliberately not caught here — the
      // rollback path is not the right response for those.
      error = e;
      throw BaseException.wrapException(
          new StorageException(storage.getName(),
              "Exception during execution of atomic operation inside of storage "
                  + storage.getName()),
          e, storage.getName());
    } finally {
      if (applyStarted) {
        endAtomicOperation(atomicOperation, error);
      }
    }
  }

  public void executeInsideAtomicOperation(final TxConsumer consumer)
      throws IOException {
    Throwable error = null;
    var applyStarted = false;
    final var atomicOperation = startAtomicOperation();
    try {
      startToApplyOperations(atomicOperation);
      applyStarted = true;
      consumer.accept(atomicOperation);
    } catch (RecoveryIndicationException e) {
      throw new IOException("Cannot start atomic write without recovery indication", e);
    } catch (Exception | AssertionError e) {
      // AssertionError is included so a -ea-only assert thrown from the lambda body
      // routes through endAtomicOperation(op, error) for rollback, rather than
      // bypassing the catch, leaving error=null, and committing the op as if it
      // succeeded. The error variable is typed Throwable and BaseException.wrapException
      // accepts Throwable as its cause, so no further signature change is needed.
      // Error superclasses other than AssertionError (OutOfMemoryError,
      // StackOverflowError, LinkageError) are deliberately not caught here — the
      // rollback path is not the right response for those.
      error = e;
      throw BaseException.wrapException(
          new StorageException(storage.getName(),
              "Exception during execution of atomic operation inside of storage "
                  + storage.getName()),
          e, storage.getName());
    } finally {
      if (applyStarted) {
        endAtomicOperation(atomicOperation, error);
      }
    }
  }

  public void executeInsideComponentOperation(
      final AtomicOperation atomicOperation,
      final StorageComponent component,
      final TxConsumer consumer) {
    Objects.requireNonNull(atomicOperation);
    acquireExclusiveLockTillOperationComplete(atomicOperation, component);
    try {
      consumer.accept(atomicOperation);
      // Flush pending logical WAL records after successful component operation.
      // If the consumer throws, pending ops are NOT flushed — they will be
      // discarded when the atomic operation is rolled back.
      atomicOperation.flushPendingOperations();
    } catch (Exception | AssertionError e) {
      // AssertionError is included so a -ea-only assert thrown from the consumer
      // surfaces as a CommonStorageComponentException with component+storage context
      // rather than escaping as a bare Error. Error superclasses other than
      // AssertionError (OutOfMemoryError, StackOverflowError, LinkageError) are
      // deliberately not caught here.
      if (e instanceof CoreException coreException) {
        coreException.setComponentName(component.getLockName());
        coreException.setDbName(storage.getName());
      }

      throw BaseException.wrapException(
          new CommonStorageComponentException(
              "Exception during execution of component operation inside component "
                  + component.getLockName()
                  + " in storage "
                  + storage.getName(),
              component.getLockName(), storage.getName()),
          e, storage.getName());
    }
  }

  public <T> T calculateInsideComponentOperation(
      final AtomicOperation atomicOperation,
      final StorageComponent component,
      final TxFunction<T> function) {
    Objects.requireNonNull(atomicOperation);
    acquireExclusiveLockTillOperationComplete(atomicOperation, component);
    try {
      final T result = function.accept(atomicOperation);
      // Flush pending logical WAL records after successful component operation.
      // Capture return value first so flush happens before return.
      atomicOperation.flushPendingOperations();
      return result;
    } catch (Exception | AssertionError e) {
      // AssertionError is included so a -ea-only assert thrown from the function
      // surfaces as a CommonStorageComponentException with component+storage context
      // rather than escaping as a bare Error. Error superclasses other than
      // AssertionError (OutOfMemoryError, StackOverflowError, LinkageError) are
      // deliberately not caught here.
      throw BaseException.wrapException(
          new CommonStorageComponentException(
              "Exception during execution of component operation inside component "
                  + component.getLockName()
                  + " in storage "
                  + storage.getName(),
              component.getLockName(), storage.getName()),
          e, storage.getName());
    }
  }

  public long freezeWriteOperations(final FreezeKind kind,
      @Nullable Supplier<? extends BaseException> throwException) {
    return writeOperationsFreezer.freezeOperations(kind, throwException);
  }

  public void unfreezeWriteOperations(long id) {
    writeOperationsFreezer.releaseOperations(id);
  }

  /**
   * Whether an operator freeze is currently registered — the schema-commit gate's kind probe,
   * consumed by the storage-level entry probe, the write-lock abort predicate, and (inside the
   * freezer) the loop-top and park-decision checkpoints.
   */
  public boolean isOperatorFreezeActive() {
    return writeOperationsFreezer.isOperatorFreezeActive();
  }

  /**
   * Test-observability only: see {@link OperationsFreezer#registeredOperatorFreezeIdCount()}.
   */
  public int registeredOperatorFreezeIdCount() {
    return writeOperationsFreezer.registeredOperatorFreezeIdCount();
  }

  /**
   * Ends the current atomic operation on this manager.
   */
  public void endAtomicOperation(@Nonnull final AtomicOperation operation, final Throwable error)
      throws IOException {
    // Local mutable copy of the inbound error: validation or Hook A may capture a
    // failure into this slot and convert the commit into a rollback,
    // so the parameter cannot stay final downstream.
    Throwable currentError = error;
    try {
      try {
        storage.moveToErrorStateIfNeeded(currentError);
        if (currentError != null) {
          operation.rollbackInProgress();
        }
      } catch (Throwable failure) {
        publishOutcome(operation, CommitResult.ROLLED_BACK);
        throw failure;
      }

      Throwable endFailure = null;
      try {
        final long commitTs;
        final boolean rollBack;
        try {
          if (currentError == null && !operation.isRollbackInProgress()) {
            try {
              operation.validateCommit();
            } catch (RuntimeException validationFailure) {
              // This is before persist hooks and committing WAL, not a catch around commitChanges.
              currentError = validationFailure;
              operation.rollbackInProgress();
            }
          }
          // Hook A — persist accumulated index count deltas to BTree entry
          // point pages before WAL commit. Runs only on the success path
          // (no inbound error, not already rolling back). The holder tracks whether
          // persistence already ran. See AbstractStorage.persistIndexCountDeltas.
          //
          // Failure handling: capture RuntimeException | AssertionError into
          // the local currentError slot, mark the storage in error mode
          // (subject to the AssertionError skip-branch in
          // AbstractStorage.setInError, which deliberately skips the
          // error-state flip for asserts so a stray dev/test invariant
          // violation does not poison the storage), and flip the operation to
          // rollback so the
          // subsequent commitChanges call is skipped. The captured throwable
          // is re-raised after the inner releaseLocks below to keep the lock
          // window correctness story intact (releaseLocks must run before the
          // exception escapes). IOException is not caught here because
          // AbstractStorage.persistIndexCountDeltas does not declare it — the
          // underlying BTree.addToApproximateEntriesCount routes IO failures
          // through executeInsideComponentOperation, which converts them into
          // CommonStorageComponentException (a runtime) before the persist
          // method returns.
          //
          // Bounded catch: the persist hook's catch excludes LinkageError,
          // OutOfMemoryError, StackOverflowError, and InternalError. The
          // enclosing handler publishes ROLLED_BACK and rethrows without changing
          // the table. These errors escape this method and reach AbstractStorage.commit's
          // outer catch (Error) at the call site, which routes through
          // logAndPrepareForRethrow(Error) and lands setInError — genuine VM errors
          // still poison the storage, matching the precedent in the four
          // executeInsideAtomicOperation wrapper catches.
          if (currentError == null && !operation.isRollbackInProgress()) {
            var holder = operation.getIndexCountDeltas();
            if (holder != null && !holder.isPersisted()) {
              try {
                storage.persistIndexCountDeltas(operation);
              } catch (RuntimeException | AssertionError persistFailure) {
                currentError = persistFailure;
                storage.moveToErrorStateIfNeeded(persistFailure);
                operation.rollbackInProgress();
              }
            }
          }

          commitTs = operation.getCommitTs();
          rollBack = currentError != null || operation.isRollbackInProgress();
        } catch (Throwable failure) {
          // No commit step ran. Preserve the existing table state and rethrow.
          publishOutcome(operation, CommitResult.ROLLED_BACK);
          throw failure;
        }

        if (rollBack) {
          try {
            atomicOperationsTable.rollbackOperation(commitTs);
          } catch (Throwable failure) {
            publishOutcome(operation, CommitResult.ROLLED_BACK);
            throw failure;
          }
          publishOutcome(operation, CommitResult.ROLLED_BACK);
        } else {
          try {
            // Only the commit path can apply physical writes. Recovery relies on rollback
            // leaving no physical orphan when a clean shutdown skips WAL replay.
            assert !operation.isRollbackInProgress()
                : "commitChanges reached on a rolled-back operation:"
                    + " a rollback must perform no physical write";
          } catch (Throwable failure) {
            publishOutcome(operation, CommitResult.ROLLED_BACK);
            throw failure;
          }
          try {
            operation.beginBTreeFileLifecycle(btreeFileStates);
          } catch (Throwable failure) {
            try {
              atomicOperationsTable.rollbackOperation(commitTs);
            } catch (Throwable rollbackFailure) {
              suppressCleanupFailure(failure, rollbackFailure);
            }
            publishOutcome(operation, CommitResult.ROLLED_BACK);
            throw failure;
          }
          final LogSequenceNumber lsn;
          try {
            lsn = operation.commitChanges(commitTs, writeAheadLog);
          } catch (Throwable failure) {
            // An apply failure leaves the table entry in progress.
            publishOutcome(operation, CommitResult.IN_DOUBT);
            throw failure;
          }
          publishOutcome(operation, CommitResult.APPLIED);
          atomicOperationsTable.commitOperation(commitTs);
          if (lsn != null) {
            writeAheadLog.addEventAt(
                lsn, () -> atomicOperationsTable.persistOperation(commitTs));
          } else {
            // Pure non-durable operation — no WAL record to wait for.
            atomicOperationsTable.persistOperation(commitTs);
          }
        }

        // Apply hook for index count deltas and histogram deltas. Runs on the
        // success path only, after commitChanges and atomicOperationsTable
        // commit/persist, and before the inner-finally releaseLocks below.
        //
        // Placement before releaseLocks is load-bearing. The per-index lock
        // acquired by AbstractStorage.lockIndexes at AbstractStorage.java:2255
        // lives on operation.lockedComponents() and is released by
        // releaseLocks below. Holding the lock during apply keeps the next
        // transaction's pure-delta encoding from reading a stale in-memory
        // counter at clear() or buildInitialHistogram. Downstream consumers:
        // the clear() pure-delta encoding in BTreeMultiValueIndexEngine and
        // BTreeSingleValueIndexEngine, and the buildInitialHistogram
        // recalibration on both engines. Regression guard:
        // EndAtomicOperationHookOrderingTest.
        //
        // Cache-only contract: apply failure must not mask a successful
        // commit. The WAL record is already durable; counters will be
        // recalibrated by load() on restart or buildInitialHistogram() on
        // recovery. Catch covers RuntimeException and AssertionError to
        // absorb the engine-mutator clamp-and-error path. Bounded catch:
        // LinkageError, OutOfMemoryError, StackOverflowError, and
        // InternalError escape so genuine VM errors still poison the storage.
        //
        // Gate mirrors the persist hook above: currentError == null AND
        // !operation.isRollbackInProgress(). The second clause is structurally
        // redundant on this path (the only failure source between the persist
        // gate and here is commitChanges, whose throw bypasses this block via
        // the inner-finally), but it keeps Hook A and Hook B visually
        // symmetric so a future intermediate mutator that flips rollback in
        // place cannot silently bypass the apply gate.
        if (currentError == null && !operation.isRollbackInProgress()) {
          try {
            operation.publishPureAdditions(storage);
          } catch (RuntimeException | AssertionError failure) {
            LogManager.instance().warn(this, "Pure addition publication failed after commit",
                failure);
          }
          var indexHolder = operation.getIndexCountDeltas();
          if (indexHolder != null && !indexHolder.isApplied()) {
            tryApply(() -> storage.applyIndexCountDeltas(operation),
                "Index count delta application failed after successful commit");
          }
          var histogramHolder = operation.getHistogramDeltas();
          if (histogramHolder != null && !histogramHolder.isApplied()) {
            tryApply(() -> storage.applyHistogramDeltas(operation),
                "Histogram delta application failed after successful commit");
          }
        }

      } catch (IOException | RuntimeException | Error failure) {
        endFailure = failure;
        throw failure;
      } finally {
        if (operation instanceof AtomicOperationBinaryTracking tracking
            && tracking.usesLogicalPageFiles()) {
          finishOperation(tracking, endFailure != null ? endFailure : currentError);
        } else {
          releaseLocks(operation);
          operation.deactivate();
        }
      }

      // Re-raise a prerequisite or persist failure captured above. Must run after
      // the inner-finally releaseLocks so the per-index locks are released
      // before the exception escapes. The wrap is structurally required for
      // AssertionError: endAtomicOperation declares only throws IOException,
      // so a raw throw of an arbitrary Throwable would not compile. Routing
      // the AssertionError through StorageException (a RuntimeException via
      // BaseException) lands at AbstractStorage.commit's outer
      // catch (RuntimeException), which calls
      // logAndPrepareForRethrow(RuntimeException) — that overload does not
      // call setInError again, so the explicit moveToErrorStateIfNeeded
      // above is the single source of the in-error flip on this path.
      // RuntimeException short-circuits as-is so existing error-type
      // contracts (e.g. ConcurrentModificationException) survive intact.
      if (currentError != null && currentError != error) {
        // Validation captures RuntimeException and Hook A captures RuntimeException or
        // AssertionError. Keep this dispatch in sync with those bounded catches.
        assert currentError instanceof RuntimeException
            || currentError instanceof AssertionError
            : "Validation or Hook A must yield RuntimeException | AssertionError, got "
                + currentError.getClass().getName();
        if (currentError instanceof RuntimeException re) {
          throw re;
        }
        // currentError is an AssertionError here — the inner-catch types
        // (RuntimeException | AssertionError) leave AssertionError as the
        // only non-RuntimeException residual.
        throw BaseException.wrapException(
            new StorageException(storage.getName(), "Error during transaction commit"),
            currentError, storage.getName());
      }
    } finally {
      writeOperationsFreezer.endOperation();
    }
  }

  private void finishOperation(AtomicOperationBinaryTracking operation, Throwable primary) {
    Throwable failure = primary;
    // Each finalizer must run even when an earlier one fails. Preserve the commit failure.
    try {
      operation.releaseFileBookings();
    } catch (RuntimeException | Error secondary) {
      failure = recordCleanupFailure(failure, secondary);
    }
    try {
      releaseLocks(operation);
    } catch (RuntimeException | Error secondary) {
      failure = recordCleanupFailure(failure, secondary);
    }
    try {
      operation.deactivate();
    } catch (RuntimeException | Error secondary) {
      failure = recordCleanupFailure(failure, secondary);
    }
    if (primary == null) {
      if (failure instanceof RuntimeException runtime) {
        throw runtime;
      }
      if (failure != null) {
        throw (Error) failure;
      }
    }
  }

  private static Throwable recordCleanupFailure(Throwable failure, Throwable secondary) {
    if (failure == null) {
      return secondary;
    }
    suppressCleanupFailure(failure, secondary);
    return failure;
  }

  private void publishOutcome(AtomicOperation operation, CommitResult result) {
    operation.finishRecordCacheWrites(storage, result);
    operation.publishCommitResult(result);
    try {
      operation.finishBTreeFileLifecycle(btreeFileStates, result);
    } catch (Throwable failure) {
      try {
        operation.invalidateBTreeFileLifecycle(btreeFileStates);
      } catch (Throwable invalidationFailure) {
        logLifecycleFailure(result, invalidationFailure);
      }
      logLifecycleFailure(result, failure);
    }
  }

  @SuppressWarnings("SystemOut") // Report even if the logging backend fails.
  private void logLifecycleFailure(CommitResult result, Throwable failure) {
    try {
      LogManager.instance().error(this, "B-tree file lifecycle report failed (%s)", failure,
          result);
    } catch (Throwable loggingFailure) {
      try {
        System.err.println("B-tree file lifecycle report failed (" + result
            + "): " + failure.getClass().getName());
      } catch (Throwable fallbackFailure) {
        // Reporting must not interrupt commit completion or replace its error.
      }
    }
  }

  public void ensureThatComponentsUnlocked(@Nonnull final AtomicOperation operation) {
    releaseLocks(operation);
  }

  /**
   * Runs a single apply call inside the lifecycle apply hook and absorbs any
   * {@link RuntimeException} or {@link AssertionError} into a warn-level log
   * record. Centralises the cache-only contract so the index-count and
   * histogram branches above stay structurally identical: changing the catch
   * surface or the log level once updates both sites.
   *
   * <p>VM errors ({@link OutOfMemoryError}, {@link LinkageError},
   * {@link StackOverflowError}, {@link InternalError}) are deliberately not
   * caught here. They escape to {@code AbstractStorage.commit}'s outer
   * {@code catch (Error)} so genuine VM failures still poison the storage,
   * matching the precedent set by the persist hook above and the four
   * executeInsideAtomicOperation wrapper catches in this class.
   */
  private void tryApply(Runnable applyCall, String warnMessage) {
    try {
      applyCall.run();
    } catch (RuntimeException | AssertionError applyFailure) {
      LogManager.instance().warn(this, warnMessage, applyFailure);
    }
  }

  private void releaseLocks(AtomicOperation operation) {
    Throwable releaseFailure = null;
    // Drain every component even when one release fails, so one broken lock cannot leak the rest.
    var compIter = operation.lockedComponents().iterator();
    while (compIter.hasNext()) {
      var component = compIter.next();
      try {
        final var mode = operation.lockedObjectMode(component.getLockName());
        if (mode == AtomicOperation.ComponentLockMode.SHARED) {
          if (component.isSharedOwner()) {
            component.unlockShared();
          }
        } else if (component.isExclusiveOwner()) {
          // A null mode is treated as exclusive for compatibility with test doubles.
          component.unlockExclusive();
        }
      } catch (RuntimeException | Error failure) {
        if (releaseFailure == null) {
          releaseFailure = failure;
        } else if (releaseFailure != failure) {
          releaseFailure.addSuppressed(failure);
        }
      } finally {
        compIter.remove();
      }
    }

    // The mode map is the dedup structure. Draining its key view clears names and modes together.
    var nameIter = operation.lockedObjects().iterator();
    while (nameIter.hasNext()) {
      nameIter.next();
      nameIter.remove();
    }

    if (releaseFailure instanceof RuntimeException runtimeException) {
      throw runtimeException;
    }
    if (releaseFailure instanceof Error error) {
      throw error;
    }
  }

  /** Acquires a shared component lock for the lifetime of the atomic operation. */
  public void acquireSharedLockTillOperationComplete(
      @Nonnull AtomicOperation operation, @Nonnull StorageComponent component) {
    storage.checkErrorState();

    final var lockName = component.getLockName();
    final var heldMode = operation.lockedObjectMode(lockName);
    if (heldMode != null) {
      // Exclusive mode is stronger, while a repeated shared acquisition is idempotent.
      return;
    }

    component.lockShared();
    operation.addLockedComponent(component);
    operation.addLockedObject(lockName, AtomicOperation.ComponentLockMode.SHARED);
  }

  /**
   * Acquires an exclusive component lock for the lifetime of the atomic operation.
   * Shared-to-exclusive upgrades fail before entering the non-upgradable component lock.
   */
  public void acquireExclusiveLockTillOperationComplete(
      @Nonnull AtomicOperation operation, @Nonnull StorageComponent component) {
    storage.checkErrorState();

    final var lockName = component.getLockName();
    final var heldMode = operation.lockedObjectMode(lockName);
    if (heldMode == AtomicOperation.ComponentLockMode.SHARED) {
      throw new IllegalStateException(
          "Cannot upgrade component '" + lockName + "' from SHARED to EXCLUSIVE mode");
    }
    if (heldMode == AtomicOperation.ComponentLockMode.EXCLUSIVE) {
      return;
    }

    component.lockExclusive();
    operation.addLockedComponent(component);
    operation.addLockedObject(lockName, AtomicOperation.ComponentLockMode.EXCLUSIVE);
  }

}
