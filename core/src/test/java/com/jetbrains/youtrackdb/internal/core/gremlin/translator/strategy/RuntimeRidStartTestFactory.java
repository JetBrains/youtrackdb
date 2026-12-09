package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.GremlinToMatchStrategy.CacheScope;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;

/** Creates runtime RID starts for MATCH tests outside the translator package. */
public final class RuntimeRidStartTestFactory {

  private RuntimeRidStartTestFactory() {
  }

  /** Publish through the real cache without widening its production visibility. */
  public static void cache(String key,
      com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan plan,
      com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded db) {
    var cache = GremlinPlanCache.instance(db);
    cache.putInternal(key, plan, db, new CacheScope(cache.getGeneration(), true, db));
  }

  public static RuntimeRidStart createList(String alias, String aliasClass, int slot, int length) {
    return RuntimeRidStart.forList(alias, aliasClass, slot, length);
  }

  public static RuntimeRidListBinding bindList(DatabaseSessionEmbedded db, String className,
      Object... ids) {
    var schema = db.getMetadata().getImmutableSchemaSnapshot();
    return RuntimeRidListBinding.admit(ids, schema.getClassInternal(className));
  }

  public static RuntimeRidListBinding repeatedMembers(RecordId... ids)
      throws ReflectiveOperationException {
    // Exercise the source in isolation. The Gremlin admission never produces repeated members.
    var constructor = RuntimeRidListBinding.class.getDeclaredConstructor(RecordId[].class);
    constructor.setAccessible(true);
    return constructor.newInstance((Object) ids);
  }

  public static RuntimeRidStart create(String alias, String aliasClass, int slot) {
    return new RuntimeRidStart(alias, aliasClass, slot);
  }
}
