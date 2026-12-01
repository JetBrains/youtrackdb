package com.jetbrains.youtrackdb.internal.common.profiler.monitoring;

import java.util.Objects;
import javax.annotation.Nullable;

/// Retainable success or failure. Only the failure type name survives the callback.
/// This value never holds an exception, its message or its cause chain.
public final class CompletionOutcome {

  private final boolean success;
  @Nullable private final String errorType;

  // Factories are the only construction path, so callers cannot supply arbitrary error text.
  private CompletionOutcome(boolean success, @Nullable String errorType) {
    this.success = success;
    this.errorType = errorType;
  }

  /// A successful operation has no error type.
  public static CompletionOutcome succeeded() {
    return new CompletionOutcome(true, null);
  }

  /// Copy only the class name. The caller must not retain the supplied failure.
  public static CompletionOutcome failed(Throwable failure) {
    return new CompletionOutcome(false, failure.getClass().getName());
  }

  public boolean success() {
    return success;
  }

  /// Failure class name, or null on success.
  @Nullable public String errorType() {
    return errorType;
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof CompletionOutcome outcome
        && success == outcome.success && Objects.equals(errorType, outcome.errorType);
  }

  @Override
  public int hashCode() {
    return Objects.hash(success, errorType);
  }

  @Override
  public String toString() {
    return "CompletionOutcome[success=" + success + ", errorType=" + errorType + "]";
  }
}
