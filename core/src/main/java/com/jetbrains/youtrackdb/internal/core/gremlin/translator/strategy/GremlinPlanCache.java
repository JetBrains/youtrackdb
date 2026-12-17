package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.cache.RemovalNotification;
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
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.GremlinToMatchStrategy.CacheScope;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaShared.ViewIdentity;
import com.jetbrains.youtrackdb.internal.core.query.ExecutionPlan;
import com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.MatchPlanInputs;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BiConsumer;
import java.util.function.IntConsumer;
import java.util.function.LongConsumer;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/**
 * Bounded physical-plan and translation caches for Gremlin-to-MATCH compilation. Both maps share
 * the base metadata generation. Reads also match the session's schema view. Only the current
 * committed view can publish. Stale cleanup removes only its own identity holder.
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
    @Nullable final ViewIdentity view;
    // Provenance survives removal from the cache. A query never takes ownership of a template.
    final boolean sharedPlanTemplate;
    final boolean list;
    @Nullable final EmptyClassGuard emptyClassGuard;

    Entry(T value, long generation) {
      this(value, generation, null, false);
    }

    /** Explicit ownership for a fresh private plan or fixture. */
    static <T> Entry<T> owned(T value, long generation) {
      return new Entry<>(value, generation);
    }

    Entry(T value, long generation, @Nullable ViewIdentity view, boolean sharedPlanTemplate) {
      this(value, generation, view, sharedPlanTemplate, false);
    }

    Entry(T value, long generation, @Nullable ViewIdentity view, boolean sharedPlanTemplate,
        boolean list) {
      this(value, generation, view, sharedPlanTemplate, list, null);
    }

    Entry(T value, long generation, @Nullable ViewIdentity view, boolean sharedPlanTemplate,
        boolean list, @Nullable EmptyClassGuard emptyClassGuard) {
      this.value = value;
      this.generation = generation;
      this.view = view;
      this.sharedPlanTemplate = sharedPlanTemplate;
      this.list = list;
      this.emptyClassGuard = emptyClassGuard;
    }
  }

  record EmptyClassGuard(String className, String fingerprint) {
  }

  private static final class ListShare {

    private final int limit;
    private final AtomicInteger count = new AtomicInteger();
    @Nullable private volatile IntConsumer afterReadForNewReservation;

    private ListShare(int limit) {
      this.limit = limit;
    }

    private boolean reserve(@Nullable Entry<?> previous) {
      if (previous != null && previous.list) {
        // The old holder's removal notification balances this increment.
        count.incrementAndGet();
        return true;
      }
      int current = count.get();
      var hook = afterReadForNewReservation;
      if (hook != null && current < limit) {
        hook.accept(current);
      }
      while (current < limit) {
        if (count.compareAndSet(current, current + 1)) {
          return true;
        }
        current = count.get();
      }
      return false;
    }

    private void release(RemovalNotification<?, ? extends Entry<?>> notification) {
      var holder = notification.getValue();
      if (holder != null && holder.list) {
        count.decrementAndGet();
      }
    }
  }

  private final ListShare planLists;
  private final ListShare translationLists;
  private volatile long lastGlobalTimeout = GlobalConfiguration.COMMAND_TIMEOUT.getValueAsLong();
  @Nullable private final Cache<Object, Entry<GremlinTranslationTemplate>> translationCache;
  private final LongAdder translationHits = new LongAdder();
  private final LongAdder translationMisses = new LongAdder();
  @Nullable private final Runnable beforeClear;

  // Test hooks expose publication and advance-before-clear interleavings without locking readers.
  @Nullable volatile Runnable afterPlanPublication;
  @Nullable volatile Runnable afterTranslationPublication;
  @Nullable volatile Runnable afterCounterIncrement;
  @Nullable volatile Runnable beforeEmptyClassCount;
  @Nullable volatile LongConsumer afterEmptyClassCount;
  @Nullable volatile Runnable beforePhysicalPeek;
  @Nullable volatile Runnable beforeEmptyTranslationStore;

  private volatile boolean runtimeRidStartEnabled = true;

  /** Internal database-scoped benchmark control. It is resolved once per query. */
  public boolean isRuntimeRidStartEnabled() {
    return runtimeRidStartEnabled;
  }

  public void setRuntimeRidStartEnabled(boolean enabled) {
    runtimeRidStartEnabled = enabled;
  }

  /** Observe-only seam at the planner boundary. Closed fixed-end requests pass no raw inputs. */
  @Nullable volatile BiConsumer<MatchPlanInputs, BasicCommandContext> beforeUncachedPlanning;

  /**
   * @param size the size of the cache; 0 means cache disabled
   */
  public GremlinPlanCache(int size) {
    this(size, null);
  }

  GremlinPlanCache(int size, @Nullable Runnable beforeClear) {
    this(size, beforeClear, new ListShare(size / 10));
  }

  private GremlinPlanCache(int size, @Nullable Runnable beforeClear, ListShare planLists) {
    super(size, planLists.limit > 0 ? planLists::release : null);
    this.planLists = planLists;
    this.translationLists = new ListShare(size / 10);
    this.translationCache = size <= 0 ? null : translationLists.limit == 0
        ? CacheBuilder.newBuilder().maximumSize(size).build()
        : CacheBuilder.newBuilder().maximumSize(size).removalListener(translationLists::release)
            .build();
    this.beforeClear = beforeClear;
  }

  // Test hook runs once after the first eligible count read and before the first CAS.
  void afterReadForNewListReservation(boolean translation, @Nullable IntConsumer hook) {
    (translation ? translationLists : planLists).afterReadForNewReservation = hook;
  }

  // Test inspection is meaningful only after concurrent map operations settle.
  int listCount(boolean translation) {
    return (translation ? translationLists : planLists).count.get();
  }

  long residentLists(boolean translation) {
    var map = translation ? translationCache : cache;
    return map == null ? 0 : map.asMap().values().stream().filter(entry -> entry.list).count();
  }

  boolean isEnabled() {
    return cacheEnabled();
  }

  /** Capture before settings, shape extraction, or walking can read metadata. */
  public long getGeneration() {
    return getInvalidationCounter();
  }

  /** Checks the physical map's generation without a session view. */
  public boolean contains(String fingerprint) {
    return peekStored(fingerprint) != null;
  }

  /**
   * Reads the resident without counting a hit or a miss. Publication uses this to see whether
   * the planless candidate it just wrote is the one that stayed.
   */
  @Nullable GremlinTranslationTemplate peekTranslation(Object shapeKey) {
    var entry = translationCache == null || shapeKey == null
        ? null : translationCache.getIfPresent(shapeKey);
    if (entry == null || entry.generation != getInvalidationCounter()) {
      return null;
    }
    return entry.value;
  }

  /** Checks the translation map's generation without a session view. */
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
    return instance(db).getTranslationInternal(shapeKey, db);
  }

  /** Production publication: an equal-or-newer generation replaces the resident holder. */
  @Nullable static GremlinTranslationTemplate putTranslation(
      Object shapeKey, GremlinTranslationTemplate template, DatabaseSessionEmbedded db,
      CacheScope scope) {
    return putTranslation(shapeKey, template, db, scope, null);
  }

  /**
   * Production publication that can also retain an empty-class guard. A null guard is the
   * ordinary translation.
   */
  @Nullable static GremlinTranslationTemplate putTranslation(
      Object shapeKey, GremlinTranslationTemplate template, DatabaseSessionEmbedded db,
      CacheScope scope, @Nullable EmptyClassGuard guard) {
    if (db != null && shapeKey != null && template != null) {
      return instance(db).putTranslationInternal(shapeKey, template, db, scope, guard);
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
      String fingerprint, ExecutionPlan plan, DatabaseSessionEmbedded db, CacheScope scope) {
    putInternal(fingerprint, plan, db, scope, false);
  }

  void putInternal(String fingerprint, ExecutionPlan plan, DatabaseSessionEmbedded db,
      CacheScope scope, boolean list) {
    if (fingerprint == null || !cacheEnabled() || !scope.currentView(db)) {
      return;
    }
    if (list && planLists.count.get() >= planLists.limit) {
      // Refuse a new key without inspecting the plan. Compute checks replacements again.
      var previous = planLists.limit == 0 ? null : cache.asMap().get(fingerprint);
      if (previous == null || !previous.list) {
        return;
      }
    }
    var internal = (InternalExecutionPlan) plan;
    // Session-specific count and security decisions must not enter the shared cache.
    if (!internal.canBeCached()) {
      return;
    }
    var ctx = new BasicCommandContext(db);
    var copy = internal.copy(ctx);
    copy.close();
    ctx.detachPlanTemplate();
    var entry = new Entry<InternalExecutionPlan>(copy, scope.generation, scope.view, true, list);
    cache.asMap().compute(fingerprint,
        (key, previous) -> replacement(previous, entry, db, scope, planLists));
    var hook = afterPlanPublication;
    if (hook != null) {
      hook.run();
    }
    if (!canUse(db, scope)) {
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
    var entry = planEntry(fingerprint, db, new CacheScope(getGeneration(), true, db));
    return entry == null ? null : entry.value;
  }

  /** Inspects a closed template by generation only. Does not record a hit or miss. */
  @Nullable InternalExecutionPlan peekStored(String fingerprint) {
    var entry = getCached(fingerprint);
    return entry != null && entry.generation == getInvalidationCounter() ? entry.value : null;
  }

  /** The captured value precedes parameter harvesting; a newer entry cannot serve old bindings. */
  @Nullable Entry<InternalExecutionPlan> planEntry(
      String fingerprint, DatabaseSessionEmbedded db, CacheScope scope) {
    if (db.getTxSchemaState() != null) {
      return null;
    }
    prepare(db);
    if (fingerprint == null || !cacheEnabled()) {
      return null;
    }
    var entry = getCached(fingerprint);
    if (valid(entry, db, scope)) {
      recordHit();
      recordProfilerRate(CoreMetrics.GREMLIN_PLAN_CACHE_HIT_RATE);
      return entry;
    }
    recordMiss();
    recordProfilerRate(CoreMetrics.GREMLIN_PLAN_CACHE_MISS_RATE);
    return null;
  }

  @Nullable Entry<InternalExecutionPlan> peekEntry(
      String fingerprint, DatabaseSessionEmbedded db, CacheScope scope) {
    var hook = beforePhysicalPeek;
    if (hook != null) {
      hook.run();
    }
    var entry = getCached(fingerprint);
    return valid(entry, db, scope) ? entry : null;
  }

  boolean canUse(DatabaseSessionEmbedded db, CacheScope scope) {
    return scope.generation == getInvalidationCounter() && scope.currentView(db);
  }

  private boolean valid(@Nullable Entry<?> entry, DatabaseSessionEmbedded db, CacheScope scope) {
    return entry != null && entry.generation == scope.generation && entry.view == scope.view
        && canUse(db, scope);
  }

  @Nullable private static <T> Entry<T> replacement(@Nullable Entry<T> previous, Entry<T> entry,
      DatabaseSessionEmbedded db, CacheScope scope, ListShare share) {
    // Recheck under the map update so a late writer cannot displace a newer view.
    if ((previous != null && previous.generation > entry.generation) || !scope.currentView(db)) {
      return previous;
    }
    return !entry.list || share.reserve(previous) ? entry : previous;
  }

  @Nullable GremlinTranslationTemplate getTranslationInternal(
      Object shapeKey, DatabaseSessionEmbedded db) {
    prepare(db);
    return getTranslationInternal(shapeKey, db, new CacheScope(getGeneration(), true, db));
  }

  @Nullable GremlinTranslationTemplate getTranslationInternal(
      Object shapeKey, DatabaseSessionEmbedded db, CacheScope scope) {
    var entry = getTranslationEntry(shapeKey, db, scope);
    return entry == null ? null : entry.value;
  }

  /** Returns the current identity holder, so a caller can later name it as rejected. */
  @Nullable Entry<GremlinTranslationTemplate> getTranslationEntry(
      Object shapeKey, DatabaseSessionEmbedded db) {
    prepare(db);
    return getTranslationEntry(shapeKey, db, new CacheScope(getGeneration(), true, db));
  }

  /** Generation-only lookup for a private candidate captured before extraction. */
  @Nullable Entry<GremlinTranslationTemplate> getTranslationEntry(
      Object shapeKey, DatabaseSessionEmbedded db, long captured) {
    if (captured != getInvalidationCounter()) {
      return null;
    }
    return getTranslationEntry(shapeKey, db, new CacheScope(captured, true, db));
  }

  @Nullable Entry<GremlinTranslationTemplate> getTranslationEntry(
      Object shapeKey, DatabaseSessionEmbedded db, CacheScope scope) {
    if (db.getTxSchemaState() != null) {
      return null;
    }
    prepare(db);
    if (shapeKey == null || translationCache == null) {
      return null;
    }
    GremlinTranslationMetrics.work(GremlinTranslationMetrics.Work.LOOKUP);
    var entry = translationCache.getIfPresent(shapeKey);
    if (valid(entry, db, scope) && acceptsEmptyClass(entry.emptyClassGuard, db, scope)) {
      translationHits.increment();
      return entry;
    }
    translationMisses.increment();
    return null;
  }

  /**
   * Production shapes, private candidates, root-union keys, test strings and probe keys may be
   * retained. A leased buffer is lookup-only and must never become a retained key.
   */
  private static boolean retainableKey(Object shapeKey) {
    return shapeKey instanceof GremlinShapeKey
        || shapeKey instanceof PrivateCandidatePreparation.CandidateKey
        || shapeKey instanceof RootRidUnionRecogniser.Key
        || shapeKey instanceof String
        || shapeKey instanceof RetainedProbeKey;
  }

  private boolean acceptsEmptyClass(@Nullable EmptyClassGuard guard, DatabaseSessionEmbedded db,
      CacheScope scope) {
    if (guard == null) {
      return true;
    }
    var type = db.getMetadata().getImmutableSchemaSnapshot().getClassInternal(guard.className());
    if (type == null) {
      return false;
    }
    var beforeCount = beforeEmptyClassCount;
    if (beforeCount != null) {
      beforeCount.run();
    }
    // Match the planner's polymorphic count, including this session's pending changes.
    var records = type.approximateCount(db);
    var afterCount = afterEmptyClassCount;
    if (afterCount != null) {
      afterCount.accept(records);
    }
    // The cold planner also checks for an ordinary plan after counting.
    return records == 0 && peekEntry(guard.fingerprint(), db, scope) == null;
  }

  /** Discard only the stale pair that this run observed, not a concurrent replacement. */
  void discardRootUnion(RootRidUnionRecogniser.Key key,
      GremlinTranslationTemplate.RootRidUnion pair) {
    var entry = translationCache.getIfPresent(key);
    if (entry != null && entry.value == pair) {
      translationCache.asMap().remove(key, entry);
    }
  }

  /** Generation publication used by private-candidate fixtures and older call sites. */
  @Nullable GremlinTranslationTemplate putTranslationInternal(
      Object shapeKey, GremlinTranslationTemplate template, DatabaseSessionEmbedded db,
      long generation) {
    if (generation != getInvalidationCounter()) {
      return null;
    }
    return putTranslationInternal(shapeKey, template, db, new CacheScope(generation, true, db));
  }

  @Nullable GremlinTranslationTemplate putTranslationInternal(
      Object shapeKey, GremlinTranslationTemplate template, DatabaseSessionEmbedded db,
      CacheScope scope) {
    return putTranslationInternal(shapeKey, template, db, scope, null);
  }

  @Nullable GremlinTranslationTemplate putTranslationInternal(
      Object shapeKey, GremlinTranslationTemplate template, DatabaseSessionEmbedded db,
      CacheScope scope, @Nullable EmptyClassGuard guard) {
    if (guard != null) {
      var hook = beforeEmptyTranslationStore;
      if (hook != null) {
        hook.run();
      }
    }
    if (!retainableKey(shapeKey) || translationCache == null || !scope.currentView(db)) {
      return null;
    }
    var list = template instanceof GremlinTranslationTemplate.Translate translated
        && translated.runtimeRidList() != null && translated.runtimeRidList().listLength() > 0;
    if (list && translationLists.limit > 0
        && translationLists.count.get() >= translationLists.limit) {
      // Skip compute for a new list when the share is full.
      // Use compute to replace a resident list entry.
      var previous = translationCache.getIfPresent(shapeKey);
      if (previous == null || !previous.list) {
        return valid(previous, db, scope) ? previous.value : null;
      }
    }
    if (!list || translationLists.limit > 0) {
      var entry = new Entry<>(template, scope.generation, scope.view, false, list, guard);
      translationCache.asMap().compute(shapeKey, (key, previous) -> {
        if (guard != null && previous != null && previous.emptyClassGuard == null
            && previous.generation == entry.generation && previous.view == entry.view) {
          return previous;
        }
        return replacement(previous, entry, db, scope, translationLists);
      });
      var hook = afterTranslationPublication;
      if (hook != null) {
        hook.run();
      }
      if (!canUse(db, scope)) {
        translationCache.asMap().remove(shapeKey, entry);
      }
    }
    var resident = translationCache.getIfPresent(shapeKey);
    // A publisher cannot use a guarded resident without testing it in its own session.
    return valid(resident, db, scope) && resident.emptyClassGuard == null ? resident.value : null;
  }

  @Nullable GremlinTranslationTemplate putTranslationInternal(Object shapeKey,
      GremlinTranslationTemplate template, DatabaseSessionEmbedded db, long walkGeneration,
      @Nullable Entry<GremlinTranslationTemplate> rejected) {
    if (db.getTxSchemaState() != null || !retainableKey(shapeKey) || translationCache == null
        || walkGeneration != getInvalidationCounter()) {
      return null;
    }
    var scope = new CacheScope(walkGeneration, true, db);
    if (!canUse(db, scope)) {
      return null;
    }
    var entry = new Entry<GremlinTranslationTemplate>(template, walkGeneration, scope.view, false);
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
    if (!canUse(db, scope)) {
      translationCache.asMap().remove(shapeKey, entry);
    }
    var winner = translationCache.getIfPresent(shapeKey);
    return valid(winner, db, scope) ? winner.value : null;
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
