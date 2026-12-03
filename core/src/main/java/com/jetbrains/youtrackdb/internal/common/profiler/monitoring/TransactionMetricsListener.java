package com.jetbrains.youtrackdb.internal.common.profiler.monitoring;

import javax.annotation.Nullable;

/// Observes an outer write-commit attempt after preprocessing and commit veto checks.
/// Begin, read-only commit, nested commit and explicit rollback do not produce an event.
/// An outer begin captures process-wide listeners in registration order.
/// The start of the measured attempt fixes delivery to that list.
/// It then selects attached listeners in insertion order.
///
/// A listener exception, linkage error or assertion error does not stop later listeners.
/// The log names only the listener class and failure class.
/// Other listener errors propagate. A logging failure interrupts delivery only for
/// [VirtualMachineError] or [ThreadDeath]. An error during successful commit delivery
/// does not undo the write. The transaction closes before the error propagates.
///
/// A commit listener must not work on the committing session. The database does not enforce
/// this rule.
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
