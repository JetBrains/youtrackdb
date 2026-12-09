package com.jetbrains.youtrackdb.internal.common.profiler.monitoring;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import javax.annotation.Nullable;

/// Monitoring settings shared by the frontend transaction and its Gremlin wrapper.
/// The empty instance is read-only. Listener lists are immutable and ordered.
public final class TransactionMonitoringSettings {

  public static final TransactionMonitoringSettings EMPTY = new TransactionMonitoringSettings();

  private QueryMonitoringMode mode = QueryMonitoringMode.LIGHTWEIGHT;
  private String explicitTrackingId;
  private Duration slowQueryThresholdOverride;
  private List<QueryMetricsListener> queryListeners = List.of();
  private List<TransactionMetricsListener> transactionListeners = List.of();
  private QueryMetricsListener queryDispatch = QueryMetricsListener.NO_OP;

  public QueryMonitoringMode mode() {
    return mode;
  }

  public void setMode(QueryMonitoringMode mode) {
    requireConfigurable();
    this.mode = mode;
  }

  @Nullable public String getExplicitTrackingId() {
    return explicitTrackingId;
  }

  public void setExplicitTrackingId(String id) {
    requireConfigurable();
    explicitTrackingId = id;
  }

  @Nullable public Duration slowQueryThresholdOverride() {
    return slowQueryThresholdOverride;
  }

  public void setSlowQueryThresholdOverride(Duration threshold) {
    requireConfigurable();
    slowQueryThresholdOverride = threshold;
  }

  public List<QueryMetricsListener> queryListeners() {
    return queryListeners;
  }

  public List<TransactionMetricsListener> transactionListeners() {
    return transactionListeners;
  }

  public QueryMetricsListener queryDispatch() {
    return queryDispatch;
  }

  public boolean hasTransactionListeners() {
    return !transactionListeners.isEmpty()
        && (transactionListeners.size() != 1
            || transactionListeners.getFirst() != TransactionMetricsListener.NO_OP);
  }

  public void addQueryListener(QueryMetricsListener listener) {
    requireConfigurable();
    var updated = append(queryListeners, listener);
    if (updated != queryListeners) {
      queryListeners = updated;
      queryDispatch = updated.size() == 1 ? listener : (details, start, duration) -> {
        for (var member : updated) {
          member.queryFinished(details, start, duration);
        }
      };
    }
  }

  public void addTransactionListener(TransactionMetricsListener listener) {
    requireConfigurable();
    transactionListeners = append(transactionListeners, listener);
  }

  private static <T> List<T> append(List<T> listeners, T listener) {
    for (var member : listeners) {
      if (member == listener) {
        return listeners;
      }
    }
    var updated = new ArrayList<>(listeners);
    updated.add(listener);
    return List.copyOf(updated);
  }

  private void requireConfigurable() {
    if (this == EMPTY) {
      throw new IllegalStateException("The shared empty monitoring settings cannot be configured");
    }
  }
}
