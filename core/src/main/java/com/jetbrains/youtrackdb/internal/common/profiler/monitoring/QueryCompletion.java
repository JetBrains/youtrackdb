package com.jetbrains.youtrackdb.internal.common.profiler.monitoring;

import javax.annotation.Nullable;

/// Owned scalar completion values. Safe to retain independently of the callback view.
/// Producers bind identity and transaction choices at entry and reuse them at completion.
/// No query text, parameter values, plan, Context, result or transaction belongs here.
/// For every completion value, null means that the value is not available.
/// A present zero is a real zero.
/// Check for null before reading a number as a primitive `long`.
public record QueryCompletion(
    @Nullable String transactionTrackingId,
    @Nullable String explicitTrackingId,
    @Nullable String querySummary,
    @Nullable String operationName,
    @Nullable String collectionName,
    @Nullable String databaseName,
    @Nullable CompletionOutcome outcome,
    @Nullable Long resultCount,
    @Nullable Long startedAtEpochNanos,
    @Nullable Long finishedAtEpochNanos,
    @Nullable Long slowQueryThresholdOverrideNanos) {

  /// Copy scalar accessors during the callback, without resolving query text or a live plan.
  public static QueryCompletion capture(QueryMetricsListener.QueryDetails details) {
    return new QueryCompletion(
        details.getTransactionTrackingId(), details.getExplicitTrackingId(),
        details.getQuerySummary(),
        details.getOperationName(), details.getCollectionName(), details.getDatabaseName(),
        details.getOutcome(), details.getResultCount(), details.getStartedAtEpochNanos(),
        details.getFinishedAtEpochNanos(), details.getSlowQueryThresholdOverrideNanos());
  }
}
