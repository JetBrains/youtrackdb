package com.jetbrains.youtrackdb.internal.common.profiler.monitoring;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import javax.annotation.Nullable;

/// Process-wide registry for query and write-commit listeners.
public final class GlobalMetricsListeners {

  public static final Snapshot EMPTY = new Snapshot(List.of(), List.of());
  private static volatile Snapshot current = EMPTY;

  private GlobalMetricsListeners() {
  }

  /// Both listener lists are immutable and ordered by registration.
  public record Snapshot(
      List<QueryMetricsListener> queryListeners,
      List<TransactionMetricsListener> transactionListeners) {

    public Snapshot {
      queryListeners = List.copyOf(queryListeners);
      transactionListeners = List.copyOf(transactionListeners);
    }
  }

  /// Capture for an operation that starts without a transaction.
  public record NonTransactionalSelection(List<QueryMetricsListener> queryListeners) {

    public NonTransactionalSelection {
      queryListeners = List.copyOf(queryListeners);
    }

    public List<TransactionMetricsListener> transactionListeners() {
      return List.of();
    }

    @Nullable public String getTransactionTrackingId() {
      return null;
    }

    @Nullable public String getExplicitTrackingId() {
      return null;
    }
  }

  public static Snapshot snapshot() {
    return current;
  }

  /// Call once at operation start. Keep the selection if the operation later begins a transaction.
  public static NonTransactionalSelection selectWithoutTransaction() {
    return new NonTransactionalSelection(current.queryListeners());
  }

  public static synchronized boolean registerQueryListener(QueryMetricsListener listener) {
    return changeQueryListeners(listener, true);
  }

  public static synchronized boolean removeQueryListener(QueryMetricsListener listener) {
    return changeQueryListeners(listener, false);
  }

  public static synchronized boolean registerTransactionListener(
      TransactionMetricsListener listener) {
    return changeTransactionListeners(listener, true);
  }

  public static synchronized boolean
      removeTransactionListener(TransactionMetricsListener listener) {
    return changeTransactionListeners(listener, false);
  }

  private static boolean changeQueryListeners(QueryMetricsListener listener, boolean register) {
    var before = current;
    var after = update(before.queryListeners(), listener, register);
    if (after == before.queryListeners()) {
      return false;
    }
    current = new Snapshot(after, before.transactionListeners());
    return true;
  }

  private static boolean changeTransactionListeners(
      TransactionMetricsListener listener, boolean register) {
    var before = current;
    var after = update(before.transactionListeners(), listener, register);
    if (after == before.transactionListeners()) {
      return false;
    }
    current = new Snapshot(before.queryListeners(), after);
    return true;
  }

  // Writers hold the class monitor from identity lookup through snapshot publication.
  private static <T> List<T> update(List<T> listeners, T listener, boolean register) {
    Objects.requireNonNull(listener);
    for (int i = 0; i < listeners.size(); i++) {
      if (listeners.get(i) == listener) {
        if (register) {
          return listeners;
        }
        var updated = new ArrayList<>(listeners);
        updated.remove(i);
        return updated;
      }
    }
    if (!register) {
      return listeners;
    }
    var updated = new ArrayList<>(listeners);
    updated.add(listener);
    return updated;
  }
}
