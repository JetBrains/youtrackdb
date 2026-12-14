package com.jetbrains.youtrackdb.internal.common.profiler.monitoring;

import javax.annotation.Nullable;

/// Observes an outer write-commit attempt after preprocessing and commit veto checks.
/// Begin, read-only commit, nested commit and explicit rollback do not produce an event.
/// An outer begin captures process-wide listeners in registration order.
/// The start of the measured attempt fixes delivery to that list.
/// It then selects attached listeners in insertion order.
/// The commit checks whether listeners are attached. Without a recipient it reads no tracking
/// identifier, timing mode or clock.
///
/// A listener exception, linkage error or assertion error does not stop later listeners.
/// The log names only the listener class and failure class.
/// Other listener errors propagate. A logging failure interrupts delivery only for
/// [VirtualMachineError] or [ThreadDeath]. An error during successful commit delivery
/// does not undo the write. The transaction closes before the error propagates.
///
/// A commit listener runs on the thread that commits the write. The following rules apply to that
/// thread and to the session that commits the write.
///
/// The listener cannot start or join a transaction on that session. It cannot run a query,
/// execution plan, command or script. It cannot browse, load, create or delete records or check
/// whether a record exists. It cannot use transaction helpers, commit, roll back or close the
/// session.
///
/// Calls that need a bound record cannot read or change its content. Examples include property
/// reads, `toJSON`, reading a blob stream and `updateFromJSON`. Formatting a loaded entity with
/// `toString` reads its content. Comparing it with a record identifier using `equals` loads a
/// record. Both calls are rejected.
///
/// The listener can read state the record already holds. Examples include identity, version, the
/// dirty flag and the lazy loading flag (`isLazyLoad`). It can compare two records from the same
/// session. The rule does not cover result sets, cursors or collection values obtained before commit.
///
/// The engine does not check methods it uses only to build, fill or refresh records in memory.
/// Examples include `fromStream` and `setDeserializedPropertyInternal`.
/// A `fill` with `dirty` set to `false` also skips the check. It does not mark the record dirty.
/// A listener must not call these methods. They can change the object in memory but do not change
/// stored data.
/// The engine rejects `fill` with `dirty` set to `true` as a record change.
///
/// The transaction handle allows status reads. Only an active handle reports its nesting depth.
/// It rejects other operations, including collection
/// factories such as `newEmbeddedList`. The Gremlin transaction object rejects open, reopen,
/// read-write, commit, rollback and close. It also rejects the first advance of a query on that
/// session. A prepared traversal that needs neither database access nor query monitoring can
/// still produce a value.
///
/// A rejected call throws an `IllegalStateException` with no operation data. If the listener lets
/// it escape, delivery logs only the listener class and failure class. Later listeners still run.
/// The commit keeps its normal result.
///
/// The listener can activate the session. It can read status and monitoring settings and change
/// Gremlin transaction settings. Internal session methods outside the listed entries are not
/// covered.
///
/// TinkerPop status callbacks run outside this rule. When both notifications occur, the status
/// callback follows write-commit delivery. Session after-commit and after-rollback listeners and
/// record hooks also run outside the rule.
///
/// Work through another session follows the normal database rules. A schema write on the listener
/// thread fails if the outer transaction holds the schema lock. Do not wait for another thread to
/// change the schema while holding that lock. A process-wide listener receives writes that it
/// commits through another session. The listener must limit its own recursion.
///
/// Avoid shutting down the pool or database from a listener. Pool shutdown closes the pool and
/// logs the committing session's refusal to close. The pool call returns normally. After a direct
/// commit, close the session that refused shutdown to release its storage resources. The closed pool
/// does not cause this close to fail. The session can still report its own close failure. Gremlin
/// closes the session for the completed transaction, not one opened for a newer transaction.
///
/// Shutdown from another thread is not rejected. Session teardown can wait until the commit ends.
/// Database shutdown can close sessions during delivery.
public interface TransactionMetricsListener {

  /// Called synchronously on the committing thread when a write transaction is committed
  /// successfully, providing information about its runtime. The callback fires after the
  /// storage commit completes but before after-commit work and transaction close.
  /// The measured duration excludes time spent in write-commit outcome listeners.
  ///
  /// This method will not be called if:
  /// - the transaction was read-only (no writes to the database), or
  /// - the commit is an inner commit of a nested transaction (only the outermost commit that
  ///   actually flushes to storage triggers the callback).
  ///
  /// @param txDetails       Provider of the transaction details.
  /// @param commitAtMillis  Exact or approximate (depending on the mode) timestamp of the
  ///                        transaction commit.
  /// @param commitTimeNanos Exact or approximate (depending on the mode) duration of the commit
  ///                        operation in nanoseconds.
  default void writeTransactionCommitted(TransactionDetails txDetails, long commitAtMillis,
      long commitTimeNanos) {
  }

  /// Called synchronously on the committing thread when a write transaction fails to commit
  /// (e.g., due to a concurrent modification conflict). The callback fires after rollback cleanup.
  /// If `SessionListener.onAfterTxRollback` throws an [Error], the caller receives it before
  /// failure delivery can start. The duration includes time spent in session rollback callbacks.
  /// It excludes time spent in write-commit outcome listeners.
  /// An error that interrupts delivery propagates with the commit exception suppressed when possible.
  ///
  /// @param txDetails       Provider of the transaction details.
  /// @param commitAtMillis  Exact or approximate (depending on the mode) timestamp when the
  ///                        commit was attempted.
  /// @param commitTimeNanos Exact or approximate (depending on the mode) duration from commit
  ///                        start through rollback cleanup, in nanoseconds.
  /// @param cause           The exception that caused the commit to fail.
  default void writeTransactionFailed(TransactionDetails txDetails, long commitAtMillis,
      long commitTimeNanos, Exception cause) {
  }

  /// A do-nothing listener.
  TransactionMetricsListener NO_OP = new TransactionMetricsListener() {
  };

  /// Callback-scoped transaction view. Owned strings may be copied and retained.
  /// The failure callback's exception, message and cause chain are callback-scoped.
  /// Retain failure only as [CompletionOutcome], never as an exception.
  /// Null means an object value is not available.
  interface TransactionDetails {

    /// The explicit tracking identifier when set, or the frontend transaction's numeric identifier.
    String getTransactionTrackingId();

    /// Database name captured for the commit, absent when unavailable.
    @Nullable default String getDatabaseName() {
      return null;
    }

    /// Explicit caller tracking identifier, absent when unset.
    @Nullable default String getExplicitTrackingId() {
      return null;
    }
  }
}
