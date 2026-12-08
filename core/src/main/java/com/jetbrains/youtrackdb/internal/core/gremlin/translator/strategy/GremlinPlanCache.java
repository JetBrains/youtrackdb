package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.common.profiler.metrics.CoreMetrics;
import com.jetbrains.youtrackdb.internal.common.profiler.metrics.MetricDefinition;
import com.jetbrains.youtrackdb.internal.common.profiler.metrics.MetricScope.Global;
import com.jetbrains.youtrackdb.internal.common.profiler.metrics.MetricsRegistry;
import com.jetbrains.youtrackdb.internal.common.profiler.metrics.TimeRate;
import com.jetbrains.youtrackdb.internal.core.YouTrackDBEnginesManager;
import com.jetbrains.youtrackdb.internal.core.command.BasicCommandContext;
import com.jetbrains.youtrackdb.internal.core.command.CommandContext;
import com.jetbrains.youtrackdb.internal.core.db.AbstractMetadataUpdateCache;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.query.ExecutionPlan;
import com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.MatchPlanInputs;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BiConsumer;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/**
 * Bounded physical-plan and translation caches for Gremlin-to-MATCH compilation. Both maps share
 * the base metadata generation. Reads require both the captured and live generations. Publication
 * cannot replace a newer generation and stale cleanup removes only its own identity holder.
 * Production translations replace equal-generation residents. Private candidates keep the first
 * holder unless the publisher rejected that exact holder.
 *
 * <p>Physical entries own closed templates. Boundaries copy before execution and never run or close
 * a shared template. Schema transactions bypass both maps without recording hits or misses.
 * Hit and miss counters are lifetime totals.
 */
public final class GremlinPlanCache
    extends AbstractMetadataUpdateCache<String, GremlinPlanCache.Entry<InternalExecutionPlan>> {

  /** Each publication has its own identity, including publications of the shared decline sentinel. */
  static final class Entry<T> {
    final T value;
    final long generation;
    // Provenance survives removal from the cache. A query never takes ownership of a template.
    final boolean sharedPlanTemplate;

    Entry(T value, long generation) {
      this(value, generation, false);
    }

    /** Explicit ownership for a fresh private plan or fixture. */
    static <T> Entry<T> owned(T value, long generation) {
      return new Entry<>(value, generation, false);
    }

    Entry(T value, long generation, boolean sharedPlanTemplate) {
      this.value = value;
      this.generation = generation;
      this.sharedPlanTemplate = sharedPlanTemplate;
    }
  }

  private volatile long lastGlobalTimeout = GlobalConfiguration.COMMAND_TIMEOUT.getValueAsLong();
  @Nullable private final Cache<Object, Entry<GremlinTranslationTemplate>> translationCache;
  private final LongAdder translationHits = new LongAdder();
  private final LongAdder translationMisses = new LongAdder();
  @Nullable private final Runnable beforeClear;

  // Test hooks expose publication and advance-before-clear interleavings without locking readers.
  @Nullable volatile Runnable afterPlanPublication;
  @Nullable volatile Runnable afterTranslationPublication;
  @Nullable volatile Runnable afterCounterIncrement;

  private volatile boolean runtimeRidStartEnabled = true;

  /** Internal database-scoped benchmark control. It is resolved once per query. */
  public boolean isRuntimeRidStartEnabled() {
    return runtimeRidStartEnabled;
  }

  public void setRuntimeRidStartEnabled(boolean enabled) {
    runtimeRidStartEnabled = enabled;
  }

  /** Observe-only seam at the real planner boundary. It may count or throw, not supply a plan. */
  @Nullable volatile BiConsumer<MatchPlanInputs, BasicCommandContext> beforeUncachedPlanning;

  /**
   * @param size the size of the cache; 0 means cache disabled
   */
  public GremlinPlanCache(int size) {
    this(size, null);
  }

  GremlinPlanCache(int size, @Nullable Runnable beforeClear) {
    super(size);
    this.translationCache = size > 0 ? CacheBuilder.newBuilder().maximumSize(size).build() : null;
    this.beforeClear = beforeClear;
  }

  boolean isEnabled() {
    return cacheEnabled();
  }

  /** Capture before settings, shape extraction, or walking can read metadata. */
  public long getGeneration() {
    return getInvalidationCounter();
  }

  /** Returns true only for a currently valid physical entry. */
  public boolean contains(String fingerprint) {
    return peekStored(fingerprint) != null;
  }

  /** Returns true only for a currently valid translation or decline entry. */
  public boolean containsTranslation(Object shapeKey) {
    var entry = translationCache == null ? null : translationCache.getIfPresent(shapeKey);
    return entry != null && entry.generation == getInvalidationCounter();
  }

  public long getTranslationHits() {
    return translationHits.sum();
  }

  public long getTranslationMisses() {
    return translationMisses.sum();
  }

  @Nullable public static InternalExecutionPlan get(
      String fingerprint, CommandContext ctx, DatabaseSessionEmbedded db) {
    if (db == null || fingerprint == null) {
      return null;
    }
    return instance(db).getInternal(fingerprint, ctx, db);
  }

  /** Returns a closed template. The caller must copy it before executing or closing. */
  @Nullable public static InternalExecutionPlan template(
      String fingerprint, DatabaseSessionEmbedded db) {
    if (db == null || fingerprint == null) {
      return null;
    }
    return instance(db).templateInternal(fingerprint, db);
  }

  @Nullable public static GremlinTranslationTemplate getTranslation(
      Object shapeKey, DatabaseSessionEmbedded db) {
    if (db == null || shapeKey == null) {
      return null;
    }
    var cache = instance(db);
    cache.prepare(db);
    return cache.getTranslationInternal(shapeKey, db, cache.getInvalidationCounter());
  }

  /** Production publication: an equal-or-newer generation replaces the resident holder. */
  @Nullable static GremlinTranslationTemplate putTranslation(
      Object shapeKey, GremlinTranslationTemplate template, DatabaseSessionEmbedded db,
      long generation) {
    if (db != null && shapeKey != null && template != null) {
      return instance(db).putTranslationInternal(shapeKey, template, db, generation);
    }
    return null;
  }

  /**
   * Private candidate publication: the first holder wins unless this caller rejected that exact
   * holder. Valid concurrent winners are preserved.
   */
  @Nullable static GremlinTranslationTemplate putTranslation(
      Object shapeKey, GremlinTranslationTemplate template, DatabaseSessionEmbedded db,
      long walkGeneration, @Nullable Entry<GremlinTranslationTemplate> rejected) {
    return instance(db).putTranslationInternal(shapeKey, template, db, walkGeneration, rejected);
  }

  /**
   * Normalize timeout before shape extraction. Returns whether this call performed the timeout
   * invalidation itself.
   */
  boolean prepare(DatabaseSessionEmbedded db) {
    return invalidateIfTimeoutChanged(db);
  }

  void putInternal(
      String fingerprint, ExecutionPlan plan, DatabaseSessionEmbedded db, long generation) {
    if (db.getTxSchemaState() != null || fingerprint == null || !cacheEnabled()) {
      return;
    }
    var internal = (InternalExecutionPlan) plan;
    // Session-specific count and security decisions must not enter the shared cache.
    if (!internal.canBeCached()) {
      return;
    }
    var copy = internal.copy(new BasicCommandContext(db));
    copy.close();
    var entry = new Entry<InternalExecutionPlan>(copy, generation, true);
    cache.asMap().compute(fingerprint,
        (key, previous) -> previous == null || previous.generation <= generation ? entry
            : previous);
    var hook = afterPlanPublication;
    if (hook != null) {
      hook.run();
    }
    if (getInvalidationCounter() != generation) {
      cache.asMap().remove(fingerprint, entry);
    }
  }

  @Nullable InternalExecutionPlan getInternal(
      String fingerprint, CommandContext ctx, DatabaseSessionEmbedded db) {
    var stored = templateInternal(fingerprint, db);
    return stored == null ? null : stored.copy(ctx);
  }

  @Nullable InternalExecutionPlan templateInternal(String fingerprint, DatabaseSessionEmbedded db) {
    if (db.getTxSchemaState() != null) {
      return null;
    }
    prepare(db);
    var entry = planEntry(fingerprint, db, getInvalidationCounter());
    return entry == null ? null : entry.value;
  }

  /** Returns only a current closed template, without recording a hit or miss. */
  @Nullable InternalExecutionPlan peekStored(String fingerprint) {
    var entry = getCached(fingerprint);
    return entry != null && entry.generation == getInvalidationCounter() ? entry.value : null;
  }

  /** The captured value precedes parameter harvesting; a newer entry cannot serve old bindings. */
  @Nullable Entry<InternalExecutionPlan> planEntry(
      String fingerprint, DatabaseSessionEmbedded db, long captured) {
    if (db.getTxSchemaState() != null) {
      return null;
    }
    prepare(db);
    if (fingerprint == null || !cacheEnabled()) {
      return null;
    }
    var entry = getCached(fingerprint);
    if (valid(entry, captured)) {
      recordHit();
      recordProfilerRate(CoreMetrics.GREMLIN_PLAN_CACHE_HIT_RATE);
      return entry;
    }
    recordMiss();
    recordProfilerRate(CoreMetrics.GREMLIN_PLAN_CACHE_MISS_RATE);
    return null;
  }

  @Nullable Entry<InternalExecutionPlan> peekEntry(String fingerprint, long captured) {
    var entry = getCached(fingerprint);
    return valid(entry, captured) ? entry : null;
  }

  private boolean valid(@Nullable Entry<?> entry, long captured) {
    return entry != null && entry.generation == captured
        && entry.generation == getInvalidationCounter();
  }

  @Nullable GremlinTranslationTemplate getTranslationInternal(
      Object shapeKey, DatabaseSessionEmbedded db) {
    prepare(db);
    return getTranslationInternal(shapeKey, db, getInvalidationCounter());
  }

  @Nullable GremlinTranslationTemplate getTranslationInternal(
      Object shapeKey, DatabaseSessionEmbedded db, long captured) {
    var entry = getTranslationEntry(shapeKey, db, captured);
    return entry == null ? null : entry.value;
  }

  /** Returns the current identity holder, so a caller can later name it as rejected. */
  @Nullable Entry<GremlinTranslationTemplate> getTranslationEntry(
      Object shapeKey, DatabaseSessionEmbedded db) {
    prepare(db);
    return getTranslationEntry(shapeKey, db, getInvalidationCounter());
  }

  @Nullable Entry<GremlinTranslationTemplate> getTranslationEntry(
      Object shapeKey, DatabaseSessionEmbedded db, long captured) {
    if (db.getTxSchemaState() != null) {
      return null;
    }
    prepare(db);
    if (shapeKey == null || translationCache == null) {
      return null;
    }
    GremlinTranslationMetrics.work(GremlinTranslationMetrics.Work.LOOKUP);
    var entry = translationCache.getIfPresent(shapeKey);
    if (valid(entry, captured)) {
      translationHits.increment();
      return entry;
    }
    translationMisses.increment();
    return null;
  }

  /**
   * Production shapes and private candidates are separate immutable key domains. A leased buffer
   * is lookup-only and must never become a retained key, even during rejected repair.
   */
  private static boolean retainableKey(Object shapeKey) {
    return shapeKey instanceof GremlinShapeKey
        || shapeKey instanceof PrivateCandidatePreparation.CandidateKey;
  }

  @Nullable GremlinTranslationTemplate putTranslationInternal(
      Object shapeKey, GremlinTranslationTemplate template, DatabaseSessionEmbedded db,
      long generation) {
    if (db.getTxSchemaState() != null || !retainableKey(shapeKey) || translationCache == null) {
      return null;
    }
    var entry = new Entry<GremlinTranslationTemplate>(template, generation);
    translationCache.asMap().compute(shapeKey,
        (key, previous) -> previous == null || previous.generation <= generation ? entry
            : previous);
    var hook = afterTranslationPublication;
    if (hook != null) {
      hook.run();
    }
    if (getInvalidationCounter() != generation) {
      translationCache.asMap().remove(shapeKey, entry);
    }
    var resident = translationCache.getIfPresent(shapeKey);
    return valid(resident, generation) ? resident.value : null;
  }

  @Nullable GremlinTranslationTemplate putTranslationInternal(Object shapeKey,
      GremlinTranslationTemplate template, DatabaseSessionEmbedded db, long walkGeneration,
      @Nullable Entry<GremlinTranslationTemplate> rejected) {
    if (db.getTxSchemaState() != null || !retainableKey(shapeKey) || translationCache == null
        || walkGeneration != getInvalidationCounter()) {
      return null;
    }
    var entry = new Entry<GremlinTranslationTemplate>(template, walkGeneration);
    // Cold proofs do not hold a lock. First publication wins unless this caller rejected
    // that exact holder. Identity prevents a delayed repair from replacing another winner.
    translationCache.asMap().compute(shapeKey, (key, previous) -> {
      if (walkGeneration != getInvalidationCounter()) {
        return previous;
      }
      return previous == null || previous.generation < walkGeneration
          || (previous == rejected && previous.generation == walkGeneration) ? entry : previous;
    });
    var hook = afterTranslationPublication;
    if (hook != null) {
      hook.run();
    }
    if (getInvalidationCounter() != walkGeneration) {
      translationCache.asMap().remove(shapeKey, entry);
    }
    var winner = translationCache.getIfPresent(shapeKey);
    return valid(winner, walkGeneration) ? winner.value : null;
  }

  @Override
  protected void afterGenerationAdvanced() {
    var hook = afterCounterIncrement;
    if (hook != null) {
      hook.run();
    }
    if (beforeClear != null) {
      beforeClear.run();
    }
  }

  @Override
  public void invalidate() {
    super.invalidate();
    if (translationCache != null) {
      translationCache.invalidateAll();
    }
  }

  private boolean invalidateIfTimeoutChanged(DatabaseSessionEmbedded db) {
    var currentGlobalTimeout =
        db.getConfiguration().getValueAsLong(GlobalConfiguration.COMMAND_TIMEOUT);
    if (currentGlobalTimeout != this.lastGlobalTimeout) {
      invalidate();
      this.lastGlobalTimeout = currentGlobalTimeout;
      return true;
    }
    return false;
  }

  private static void recordProfilerRate(MetricDefinition<Global, TimeRate> definition) {
    var registry = metricsRegistry();
    if (registry != null) {
      registry.globalMetric(definition).record();
    }
  }

  @Nullable private static MetricsRegistry metricsRegistry() {
    try {
      return YouTrackDBEnginesManager.instance().getMetricsRegistry();
    } catch (RuntimeException ignored) {
      return null;
    }
  }

  public static @Nonnull GremlinPlanCache instance(@Nonnull DatabaseSessionEmbedded db) {
    return db.getSharedContext().getGremlinPlanCache();
  }
}
