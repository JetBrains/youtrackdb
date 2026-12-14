package com.jetbrains.youtrackdb.internal.core.storage.cache;

/**
 * Counts index tree refill outcomes on the calling thread. Record once at the refill boundary.
 * Sample the same thread before and after an interval to exclude work on other threads.
 */
public final class RefillOutcomeCounters {

  public enum Outcome {
    SUCCESS, FALLBACK_VALIDATION, FALLBACK_PAGE_READ_LIMIT, FALLBACK_LOCAL_CHANGES, LOCKED_NO_ACTIVE_OPERATION, LOCKED_UNSUPPORTED_CACHE, LOCKED_NESTED_ATTEMPT, LOCKED_FILE_NOT_READY, LOCKED_EXCLUSIVE_TREE_LOCK,
    /** The scan policy requires a locked read for configuration or histogram scans. */
    LOCKED_SCAN_POLICY
  }

  private static final int OUTCOME_COUNT = Outcome.values().length;
  private static final ThreadLocal<long[]> COUNTS =
      ThreadLocal.withInitial(() -> new long[OUTCOME_COUNT]);

  private RefillOutcomeCounters() {
  }

  public static void record(Outcome outcome) {
    COUNTS.get()[outcome.ordinal()]++;
  }

  public static long count(Outcome outcome) {
    return COUNTS.get()[outcome.ordinal()];
  }
}
