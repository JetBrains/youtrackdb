package com.jetbrains.youtrackdb.internal.core.sql.parser;

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.core.command.BasicCommandContext;
import com.jetbrains.youtrackdb.internal.core.command.CommandContext;
import com.jetbrains.youtrackdb.internal.core.db.AbstractMetadataUpdateCache;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.metadata.PrivatePreparationSchemaScope;
import com.jetbrains.youtrackdb.internal.core.query.ExecutionPlan;
import com.jetbrains.youtrackdb.internal.core.sql.ResolvedOrderByNullsPlacement;
import com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/**
 * LRU cache for already prepared YQL/SQL execution plans using Guava Cache. Stores itself in
 * SharedContext as a resource and acts as an entry point for the SQL executor.
 *
 * <p><b>Metadata generation.</b> Every entry carries the generation captured before its build's
 * first metadata read. Invalidation advances the generation before clearing. Lookup accepts only
 * the current generation, including when an older build inserts after clearing. A hit copies an
 * ordinary plan template or binds a shared lookup chain to the caller's context. Neither path takes
 * a cache-wide lock.
 *
 * <p><b>Null placement stamp.</b> A plan build can bake the position of null sort keys into a step,
 * so a plan prepared under one placement must never be served under another. Each stored plan
 * therefore carries the placement pair its own build resolved, and a lookup compares that stamp
 * against the pair the looking-up session resolves. A mismatch drops that one plan and reports a
 * miss, which leaves every other prepared plan in place. A build that resolved no placement stores
 * no stamp. A lookup of such a plan skips placement configuration resolution. Every lookup still
 * reads the command timeout configuration.
 */
public class YqlExecutionPlanCache
    extends AbstractMetadataUpdateCache<String, YqlExecutionPlanCache.StampedPlan> {

  private final AtomicLong generation = new AtomicLong();

  private volatile long lastGlobalTimeout =
      GlobalConfiguration.COMMAND_TIMEOUT.getValueAsLong();

  /**
   * A prepared plan together with its build-start generation and resolved null placement pair.
   *
   * <p>{@code placements} is {@code null} when the build resolved none, which marks the plan as one
   * no placement change can invalidate.
   */
  record StampedPlan(
      @Nullable InternalExecutionPlan plan,
      long generation,
      @Nullable ResolvedOrderByNullsPlacement placements,
      @Nullable Function<CommandContext, InternalExecutionPlan> binder) {

  }

  /**
   * @param size the size of the cache; 0 means cache disabled
   */
  public YqlExecutionPlanCache(int size) {
    super(size);
  }

  public static long getLastInvalidation(@Nonnull DatabaseSessionEmbedded db) {
    return instance(db).getLastInvalidation();
  }

  /** Capture before any metadata or configuration read that shapes this entry's build. */
  public static long getGeneration(@Nonnull DatabaseSessionEmbedded db) {
    return instance(db).getGeneration();
  }

  public long getGeneration() {
    return generation.get();
  }

  @Override
  public void invalidate() {
    // Advance first. Entries inserted by an overlapping old build must miss even before clearing.
    generation.incrementAndGet();
    super.invalidate();
  }

  /**
   * @param statement an SQL statement
   * @return true if the corresponding executor is present in the cache
   */
  public boolean contains(String statement) {
    return containsKey(statement);
  }

  /**
   * Returns an already prepared SQL execution plan, taking it from the cache if it exists or
   * creating a new one if it doesn't.
   *
   * @param statement the SQL statement
   * @param ctx       the command context
   * @param db        the current DB instance
   * @return a statement executor from the cache
   */
  @Nullable
  public static ExecutionPlan get(
      String statement, CommandContext ctx, DatabaseSessionEmbedded db) {
    if (db == null) {
      throw new IllegalArgumentException("DB cannot be null");
    }
    if (statement == null) {
      return null;
    }

    var resource = db.getSharedContext().getYqlExecutionPlanCache();
    return resource.getInternal(statement, ctx, db);
  }

  /**
   * Publishes a freshly built plan.
   *
   * @param buildGeneration the unchanged generation captured at this entry's own build start
   * @param placements      the null placement pair the enclosing scope resolved, or {@code null}
   *                        when the scope resolved none. Read it inside the scope so lookup can
   *                        validate any placement-sensitive work covered by that scope.
   */
  public static void put(
      String statement,
      ExecutionPlan plan,
      DatabaseSessionEmbedded db,
      long buildGeneration,
      @Nullable ResolvedOrderByNullsPlacement placements) {
    if (db == null) {
      throw new IllegalArgumentException("DB cannot be null");
    }
    if (statement == null) {
      return;
    }

    var resource = db.getSharedContext().getYqlExecutionPlanCache();
    resource.putInternal(statement, plan, db, buildGeneration, placements);
  }

  public void putInternal(
      String statement,
      ExecutionPlan plan,
      DatabaseSessionEmbedded db,
      long buildGeneration,
      @Nullable ResolvedOrderByNullsPlacement placements) {
    putInternal(statement, plan, db, buildGeneration, placements, null);
  }

  /** Checks the publication bypasses before the planner prepares a shared template. */
  boolean canPublishPlan(String statement, DatabaseSessionEmbedded db) {
    // Plans built against a transaction-local schema must not reach other sessions.
    // Private preparation must not export plans shaped by its pinned schema.
    return statement != null && cacheEnabled() && db.getTxSchemaState() == null
        && !PrivatePreparationSchemaScope.isActive(db);
  }

  /** Accepts lookup publications only from the parser's built-in publisher. */
  public final void putLookup(SQLSelectStatement.LookupPublishingPlanner publisher, String statement,
      ExecutionPlan plan, DatabaseSessionEmbedded db, long buildGeneration,
      @Nullable ResolvedOrderByNullsPlacement placements,
      @Nullable Function<CommandContext, InternalExecutionPlan> binder) {
    Objects.requireNonNull(publisher);
    putInternal(statement, plan, db, buildGeneration, placements, binder);
  }

  private void putInternal(String statement, ExecutionPlan plan, DatabaseSessionEmbedded db,
      long buildGeneration, @Nullable ResolvedOrderByNullsPlacement placements,
      @Nullable Function<CommandContext, InternalExecutionPlan> binder) {
    if (!canPublishPlan(statement, db)) {
      return;
    }

    // Copy the plan outside the cache data structure — no lock contention on copy()
    InternalExecutionPlan internal = null;
    if (binder == null) {
      var ctx = new BasicCommandContext();
      ctx.setDatabaseSession(db);
      internal = ((InternalExecutionPlan) plan).copy(ctx);
      // This copy is never executed.
      internal.close();
      ctx.detachPlanTemplate();
    }
    var entry = new StampedPlan(internal, buildGeneration, placements, binder);
    // Compare inside the map operation. An old publisher must not overwrite a newer build.
    // There is no post-insert cleanup: a late stale entry misses until a fresh build replaces it.
    cache.asMap().compute(statement, (key, previous) ->
        previous == null || previous.generation() <= buildGeneration ? entry : previous);
  }

  /**
   * Returns the cached execution plan for the given SQL statement, or null if not found.
   *
   * @param statement an SQL statement
   * @param ctx       the command context
   * @param db        the database session
   * @return the corresponding execution plan from cache, or null if not found
   */
  @Nullable
  public ExecutionPlan getInternal(
      String statement, CommandContext ctx, DatabaseSessionEmbedded db) {
    var currentGlobalTimeout =
        db.getConfiguration().getValueAsLong(GlobalConfiguration.COMMAND_TIMEOUT);
    if (currentGlobalTimeout != this.lastGlobalTimeout) {
      // The timeout shapes every prepared plan, so a change drops the whole cache. Checked before
      // Guava is touched, so no plan prepared under the previous timeout can become a hit.
      invalidate();
      this.lastGlobalTimeout = currentGlobalTimeout;
    }

    if (statement == null || !cacheEnabled()) {
      return null;
    }
    if (db.getTxSchemaState() != null || PrivatePreparationSchemaScope.isActive(db)) {
      // Private preparation must not import plans shaped by another schema view.
      // An open schema- or index-changing transaction plans against its tx-local schema view
      // (tx-created classes with provisional collection ids, tx-dropped classes and indexes).
      // A plan cached from committed state can be stale against that view (for example a
      // pre-cached polymorphic scan that misses a tx-created subclass), so the shared cache is
      // bypassed for the transaction's duration. Schema transactions are rare, so the extra
      // planning cost is negligible.
      return null;
    }

    // Guava Cache handles LRU eviction and concurrent access internally
    var result = getCached(statement);
    if (result != null && result.generation() == generation.get()) {
      var stamp = result.placements();
      if (stamp != null && !stamp.equals(db.getPlanNullPlacements().resolve())) {
        // This plan was prepared under another null placement, so its baked-in order no longer
        // matches what the statement must return. Drop this one plan and report a miss so the
        // caller prepares it again. A plan with no stamp skips this branch and its configuration
        // read entirely.
        // Remove only the checked entry, not a replacement published during placement resolution.
        cache.asMap().computeIfPresent(statement,
            (key, current) -> current == result ? null : current);
        recordMiss();
        return null;
      }
      recordHit();
      var binder = result.binder();
      return binder == null ? result.plan().copy(ctx) : binder.apply(ctx);
    }
    recordMiss();
    return null;
  }

  public static @Nonnull YqlExecutionPlanCache instance(@Nonnull DatabaseSessionEmbedded db) {
    return db.getSharedContext().getYqlExecutionPlanCache();
  }
}
