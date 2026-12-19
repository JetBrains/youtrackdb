package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import com.jetbrains.youtrackdb.internal.common.profiler.metrics.CoreMetrics;
import com.jetbrains.youtrackdb.internal.common.profiler.metrics.MetricDefinition;
import com.jetbrains.youtrackdb.internal.common.profiler.metrics.MetricScope.Global;
import com.jetbrains.youtrackdb.internal.common.profiler.metrics.MetricsRegistry;
import com.jetbrains.youtrackdb.internal.common.profiler.metrics.Ratio;
import com.jetbrains.youtrackdb.internal.core.YouTrackDBEnginesManager;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import javax.annotation.Nullable;

/**
 * Per-database counters for Gremlin-to-MATCH translation outcomes. Lives on {@code SharedContext}
 * beside {@link GremlinPlanCache}. Counts translation <em>attempts</em>: shapes the strategy tried
 * to cover — successes, declines (unsupported walk, edge / non-vertex start, repeat veto, cached
 * decline), rule-native choices, and throw-safety-net errors. Kill-switch / missing session and idempotent re-applies
 * (boundary already present) are not attempts.
 *
 * <p>Each recording also feeds four engine-global {@link Ratio} metrics in {@link CoreMetrics}
 * (success / decline / error / rule-native share of attempts). Shape frequencies for declines are bounded
 * ({@link #MAX_TRACKED_SHAPES}) so a long-running process cannot grow an unbounded map of rare
 * shapes.
 */
public final class GremlinTranslationMetrics {

  /** Cap on distinct step-shape keys retained for frequency reporting. */
  static final int MAX_TRACKED_SHAPES = 256;

  /**
   * Fixed structural reason for a partial prefix whose plan could not be built. No step list,
   * record content or predicate value belongs in this text. It is not a second decline attempt:
   * the full-translation decline was already counted.
   */
  static final String PARTIAL_PREFIX_PLAN_BUILD_REASON = "partial-prefix-plan-build";

  // Scoped test observation of structural work. No production counter, traversal or value is kept.
  enum Work {
    EXTRACT, LOOKUP, ADMIT, RECOGNISE, DISPATCH, RESCAN, HARVEST, COPY, BIND, BUILD, INSTALL
  }

  private static final java.util.concurrent.atomic.AtomicInteger WORK_OBSERVERS =
      new java.util.concurrent.atomic.AtomicInteger();
  private static final ThreadLocal<java.util.function.Consumer<Work>> WORK = new ThreadLocal<>();

  static AutoCloseable observeWork(java.util.function.Consumer<Work> observer) {
    if (WORK.get() != null) {
      throw new IllegalStateException("A work observer is already active on this thread");
    }
    WORK.set(observer);
    WORK_OBSERVERS.incrementAndGet();
    return () -> {
      WORK.remove();
      WORK_OBSERVERS.decrementAndGet();
    };
  }

  static void work(Work work) {
    if (WORK_OBSERVERS.get() != 0) {
      var observer = WORK.get();
      if (observer != null) {
        observer.accept(work);
      }
    }
  }

  private final LongAdder successes = new LongAdder();
  private final LongAdder declines = new LongAdder();
  private final LongAdder errors = new LongAdder();
  private final LongAdder ruleNative = new LongAdder();
  private final LongAdder nativeProofErrors = new LongAdder();
  private final LongAdder partialPrefixPlanBuildRefusals = new LongAdder();

  private final ConcurrentHashMap<DeclineSignature, LongAdder> declineShapes =
      new ConcurrentHashMap<>();

  private final Ratio successRatio;
  private final Ratio declineRatio;
  private final Ratio errorRatio;
  private final Ratio ruleNativeRatio;

  public GremlinTranslationMetrics() {
    this(YouTrackDBEnginesManager.instance().getMetricsRegistry());
  }

  /**
   * Package-visible so tests can inject a registry (or null) without standing up the engine.
   */
  GremlinTranslationMetrics(@Nullable MetricsRegistry registry) {
    this.successRatio = globalRatio(registry, CoreMetrics.GREMLIN_TRANSLATION_SUCCESS_RATIO);
    this.declineRatio = globalRatio(registry, CoreMetrics.GREMLIN_TRANSLATION_DECLINE_RATIO);
    this.errorRatio = globalRatio(registry, CoreMetrics.GREMLIN_TRANSLATION_ERROR_RATIO);
    this.ruleNativeRatio = globalRatio(registry, CoreMetrics.GREMLIN_TRANSLATION_RULE_NATIVE_RATIO);
  }

  /** Resolves the metrics holder for {@code session}'s shared context. */
  public static GremlinTranslationMetrics of(DatabaseSessionEmbedded session) {
    return session.getSharedContext().getGremlinTranslationMetrics();
  }

  public void recordSuccess() {
    successes.increment();
    // One attempt: success numerator advances; decline and error numerators stay zero.
    successRatio.record(1, 1);
    declineRatio.record(0, 1);
    errorRatio.record(0, 1);
    ruleNativeRatio.record(0, 1);
  }

  /**
   * Records a decline (walker returned null, or a cached decline template was reused). {@code
   * shape} is a step-class list or a structural safety reason, without literal values. Null or
   * blank shapes are counted but not tracked in the frequency map.
   */
  public void recordDecline(@Nullable String shape) {
    recordDeclineSignature(shape == null || shape.isBlank() ? null : DeclineSignature.text(shape));
  }

  /** Records the same diagnostic signature without joining text on every compilation. */
  void recordDeclineTraversal(
      org.apache.tinkerpop.gremlin.process.traversal.Traversal.Admin<?, ?> traversal) {
    recordDeclineSignature(DeclineSignature.traversal(traversal));
  }

  void recordDeclineSignature(@Nullable DeclineSignature shape) {
    declines.increment();
    successRatio.record(0, 1);
    declineRatio.record(1, 1);
    errorRatio.record(0, 1);
    ruleNativeRatio.record(0, 1);
    trackShape(declineShapes, shape);
  }

  /**
   * Records a throw-safety-net failure (unexpected {@link RuntimeException} during walk/plan).
   * {@code shape} is the step-class list at the time of the failure.
   */
  public void recordError(@Nullable String shape) {
    errors.increment();
    successRatio.record(0, 1);
    declineRatio.record(0, 1);
    errorRatio.record(1, 1);
    ruleNativeRatio.record(0, 1);
  }

  /** Records a supported translation whose complete plan and boundary are proved plain. */
  public void recordRuleNative() {
    ruleNative.increment();
    successRatio.record(0, 1);
    declineRatio.record(0, 1);
    errorRatio.record(0, 1);
    ruleNativeRatio.record(1, 1);
  }

  /**
   * Counts a partial prefix that declined because its MATCH plan could not be built. Does not
   * increment declines or attempts, and does not retain the failure text.
   */
  void recordPartialPrefixPlanBuildRefusal() {
    partialPrefixPlanBuildRefusals.increment();
  }

  /** Lifetime partial prefix plan-build refusals. A repeated execution counts again. */
  public long getPartialPrefixPlanBuildRefusals() {
    return partialPrefixPlanBuildRefusals.sum();
  }

  /** Counts failed optional proofs separately from final routing outcomes and safety-net errors. */
  public void recordNativeProofError() {
    nativeProofErrors.increment();
  }

  /** Lifetime optional proof failures. Warm reuse of a failed proof does not increment this. */
  public long getNativeProofErrors() {
    return nativeProofErrors.sum();
  }

  public long getRuleNative() {
    return ruleNative.sum();
  }

  /** Lifetime rule-native share of all attempts, or zero before the first attempt. */
  public double ruleNativeShare() {
    return share(getRuleNative());
  }

  public long getSuccesses() {
    return successes.sum();
  }

  public long getDeclines() {
    return declines.sum();
  }

  public long getErrors() {
    return errors.sum();
  }

  /** Successes + declines + errors + rule-native choices. */
  public long getAttempts() {
    return getSuccesses() + getDeclines() + getErrors() + getRuleNative();
  }

  /**
   * Lifetime success share of attempts in {@code [0, 1]}, or {@code 0} when no attempts have been
   * recorded yet.
   */
  public double successShare() {
    return share(getSuccesses());
  }

  /**
   * Lifetime decline share of attempts in {@code [0, 1]}, or {@code 0} when no attempts have been
   * recorded yet.
   */
  public double declineShare() {
    return share(getDeclines());
  }

  /**
   * Lifetime error share of attempts in {@code [0, 1]}, or {@code 0} when no attempts have been
   * recorded yet.
   */
  public double errorShare() {
    return share(getErrors());
  }

  /**
   * Top declined step shapes by count, highest first, at most {@code limit} entries. Answers which
   * unsupported shapes dominate declines.
   */
  public List<ShapeCount> topDeclinedShapes(int limit) {
    return topShapes(declineShapes, limit);
  }

  private double share(long numerator) {
    var attempts = getAttempts();
    return attempts == 0 ? 0.0 : (double) numerator / (double) attempts;
  }

  private static void trackShape(ConcurrentHashMap<DeclineSignature, LongAdder> map,
      @Nullable DeclineSignature shape) {
    if (shape == null) {
      return;
    }
    var existing = map.get(shape);
    if (existing != null) {
      existing.increment();
      return;
    }
    if (map.size() >= MAX_TRACKED_SHAPES) {
      // At capacity: keep counting totals, but do not retain a new rare shape key.
      return;
    }
    map.computeIfAbsent(shape, ignored -> new LongAdder()).increment();
  }

  private static List<ShapeCount> topShapes(
      ConcurrentHashMap<DeclineSignature, LongAdder> map, int limit) {
    if (limit <= 0 || map.isEmpty()) {
      return List.of();
    }
    var entries = new ArrayList<ShapeCount>(map.size());
    for (var entry : map.entrySet()) {
      entries.add(new ShapeCount(entry.getKey().toString(), entry.getValue().sum()));
    }
    entries.sort(Comparator.comparingLong(ShapeCount::count).reversed()
        .thenComparing(ShapeCount::shape));
    var n = Math.min(limit, entries.size());
    var out = new ArrayList<ShapeCount>(n);
    for (int i = 0; i < n; i++) {
      var e = entries.get(i);
      out.add(e);
    }
    return List.copyOf(out);
  }

  private static Ratio globalRatio(
      @Nullable MetricsRegistry registry, MetricDefinition<Global, Ratio> definition) {
    return registry != null ? registry.globalMetric(definition) : Ratio.NOOP;
  }

  /**
   * One step-shape key and its lifetime count. Shape strings use step class simple names only (no
   * predicate literals).
   */
  public record ShapeCount(String shape, long count) {
  }
}
