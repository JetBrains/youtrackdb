package com.jetbrains.youtrackdb.internal.core.sql.executor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import com.google.common.cache.CacheBuilder;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.BaseMemoryInternalDatabase;
import com.jetbrains.youtrackdb.internal.SequentialTest;
import com.jetbrains.youtrackdb.internal.common.thread.SoftThread;
import com.jetbrains.youtrackdb.internal.core.command.BasicCommandContext;
import com.jetbrains.youtrackdb.internal.core.db.AbstractMetadataUpdateCache;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.SharedContext;
import com.jetbrains.youtrackdb.internal.core.exception.CommandInterruptedException;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass;
import com.jetbrains.youtrackdb.internal.core.query.ResultSet;
import com.jetbrains.youtrackdb.internal.core.sql.SQLEngine;
import com.jetbrains.youtrackdb.internal.core.sql.parser.LocalResultSet;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLSelectStatement;
import com.jetbrains.youtrackdb.internal.core.sql.parser.YqlExecutionPlanCache;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.Before;
import org.junit.Test;
import org.junit.experimental.categories.Category;

@Category(SequentialTest.class)
public class SharedLookupCacheParityTest extends BaseMemoryInternalDatabase {

  private static final String SQL = "SELECT FROM ParityRow WHERE code = :code";
  private static final Map<String, Object> PARAMS = Map.of("code", "a");

  @Before
  public void createIndexedRows() {
    var schema = session.getMetadata().getSchema();
    var type = schema.createClass("ParityRow", schema.getClass("V"));
    type.createProperty("code", PropertyType.STRING);
    // Reuse the global property slot so the rename leaves the schema root unchanged.
    schema.createClass("PropertySlot").createProperty("newCode", PropertyType.STRING);
    type.createIndex("ParityRow.code", SchemaClass.INDEX_TYPE.UNIQUE, "code");
    session.begin();
    insert("ParityRow", "code", "a", "first");
    insert("ParityRow", "code", "b", "second");
    session.commit();
  }

  @Test
  public void cachedPropertyRenameMatchesTheCopyRoute() throws Exception {
    compareAfterRename(false);
  }

  @Test
  public void cachedClassRenameMatchesTheCopyRoute() throws Exception {
    compareAfterRename(true);
  }

  private void compareAfterRename(boolean classRename) throws Exception {
    var cache = YqlExecutionPlanCache.instance(session);
    session.begin();
    var cold = warm(session);
    try (AutoCloseable close = cold::close) {
      session.rollback();
      var generation = cache.getGeneration();
      session.begin();
      var type = session.getMetadata().getSchema().getClass("ParityRow");
      if (classRename) {
        type.setName("RenamedParityRow");
        insert("RenamedParityRow", "code", "new", "new");
      } else {
        type.getProperty("code").setName("newCode");
        insert("ParityRow", "newCode", "new", "new");
      }
      session.commit();

      session.begin();
      assertEquals(generation, cache.getGeneration());
      assertTrue(cache.contains(SQL));
      // YTDB-1897 can leave this entry stale. Compare to a cached copy, not a fresh plan.
      var hits = cache.getHits();
      var shared = parse(session, SQL).createExecutionPlan(context(session), false);
      assertEquals(hits + 1, cache.getHits());
      try (var actual = new LocalResultSet(session, shared)) {
        assertEquals(SharedLookupPlan.class, actual.getInternalExecutionPlan().getClass());
        replaceWithOrdinaryCopy(session, cold);
        try (var expected = session.query(SQL, PARAMS)) {
          assertEquals(SelectExecutionPlan.class, expected.getExecutionPlan().getClass());
          assertEquals(hits + 2, cache.getHits());
          assertEquals(markers(expected), markers(actual));
        }
      }
    } finally {
      session.rollback();
    }
  }

  @Test
  public void nestedLookupWithOuterParameterSharesAndMatchesTheCopyRoute() {
    var sql = "SELECT ? AS note FROM (SELECT FROM ParityRow WHERE code = ? LIMIT ?)";
    session.begin();
    try {
      var cache = YqlExecutionPlanCache.instance(session);
      try (var coldRows = nestedLookup(sql)) {
        var cold = nestedPlan(coldRows);
        assertEquals(SelectExecutionPlan.class, cold.getClass());
        for (int i = 0; i < 2; i++) {
          try (var shared = nestedLookup(sql)) {
            assertEquals(SharedLookupPlan.class, nestedPlan(shared).getClass());
            assertEquals(List.of("outer"), notes(shared));
          }
        }
        var expected = notes(coldRows);
        assertEquals(List.of("outer"), expected);
        var key = cold.getStatement();
        assertTrue(cache.contains(key));
        cache.putInternal(key, cold, session, cache.getGeneration(), null);
        try (var ordinary = nestedLookup(sql)) {
          assertEquals(SelectExecutionPlan.class, nestedPlan(ordinary).getClass());
          assertEquals(expected, notes(ordinary));
        }
      }
    } finally {
      session.rollback();
    }
  }

  private LocalResultSet nestedLookup(String sql) {
    var ctx = new BasicCommandContext();
    ctx.setDatabaseSession(session);
    ctx.setInputParameters(Map.of(0, "outer", 1, "a", 2, 1));
    return new LocalResultSet(session, parse(session, sql).createExecutionPlan(ctx, false));
  }

  private static InternalExecutionPlan nestedPlan(LocalResultSet rows) {
    return ((SubQueryStep) rows.getInternalExecutionPlan().getSteps().getFirst()).subExecutionPlan;
  }

  private static List<String> notes(ResultSet rows) {
    return rows.stream().map(row -> row.<String>getProperty("note")).toList();
  }

  @Test
  public void retainedPlanCanStartAgainAfterItsCursorCloses() {
    session.begin();
    try {
      var cold = warm(session);
      var statement = parse(session, SQL);
      var shared = statement.createExecutionPlan(context(session), false);
      assertEquals(SharedLookupPlan.class, shared.getClass());
      replaceWithOrdinaryCopy(session, cold);
      cold.close();
      var ordinary = statement.createExecutionPlan(context(session), false);
      assertEquals(SelectExecutionPlan.class, ordinary.getClass());
      for (var drain : List.of(false, true)) {
        try (var expected = new LocalResultSet(session, ordinary);
            var actual = new LocalResultSet(session, shared)) {
          if (drain) {
            assertEquals(List.of("first"), markers(expected));
            assertEquals(List.of("first"), markers(actual));
          }
          expected.close();
          actual.close();
          assertFalse(expected.hasNext());
          assertFalse(actual.hasNext());
        }
        try (var expected = new LocalResultSet(session, ordinary);
            var actual = new LocalResultSet(session, shared)) {
          var rows = markers(expected);
          assertEquals(List.of("first"), rows);
          assertEquals("Restart after drain=" + drain, rows, markers(actual));
        }
      }
    } finally {
      session.rollback();
    }
  }

  @Test
  public void cachedExplainAndSerializationBehaviorMatchTheCopyRoute() {
    session.begin();
    try {
      compareExplainAndSerialization("EXPLAIN " + SQL);
      compareExplainAndSerialization("EXPLAIN " + SQL + " LIMIT 1");
    } finally {
      session.rollback();
    }
  }

  private void compareExplainAndSerialization(String explain) {
    var cache = YqlExecutionPlanCache.instance(session);
    // The nested SELECT learns its standalone text on the first planning call.
    session.query(explain, PARAMS).close();
    try (var publication = session.query(explain, PARAMS)) {
      var cold = (InternalExecutionPlan) publication.getExecutionPlan();
      assertEquals(SelectExecutionPlan.class, cold.getClass());
      assertTrue(cache.contains(cold.getStatement()));
      var hits = cache.getHits();
      try (var unread = session.query(cold.getStatement(), PARAMS);
          var shared = session.query(explain, PARAMS)) {
        assertEquals(SharedLookupPlan.class, unread.getExecutionPlan().getClass());
        assertEquals(SharedLookupPlan.class, shared.getExecutionPlan().getClass());
        assertEquals(hits + 2, cache.getHits());
        cache.putInternal(cold.getStatement(), cold, session, cache.getGeneration(), null);
        try (var ordinary = session.query(explain, PARAMS)) {
          assertEquals(SelectExecutionPlan.class, ordinary.getExecutionPlan().getClass());
          assertEquals(hits + 3, cache.getHits());
          assertEquals(ordinary.next().toJSON(), shared.next().toJSON());
          var expected = (InternalExecutionPlan) ordinary.getExecutionPlan();
          var actual = (InternalExecutionPlan) shared.getExecutionPlan();
          assertEquals(expected.toResult(session).toJSON(), actual.toResult(session).toJSON());
          assertEquals(expected.prettyPrint(0, 3), actual.prettyPrint(0, 3));
          assertFalse(actual.toResult(session).toJSON().contains("SharedLookupPlan"));
          // The full machine-readable format is not supported on either route.
          assertThrows(UnsupportedOperationException.class, () -> expected.serialize(session));
          assertThrows(UnsupportedOperationException.class, () -> actual.serialize(session));
          var ordinarySteps = expected.getSteps();
          var sharedSteps = actual.getSteps();
          assertEquals(ordinarySteps.size(), sharedSteps.size());
          for (int i = 0; i < ordinarySteps.size(); i++) {
            var expectedStep = (ExecutionStepInternal) ordinarySteps.get(i);
            var actualStep = (ExecutionStepInternal) sharedSteps.get(i);
            assertEquals(expectedStep.getClass(), actualStep.getClass());
            if (expectedStep instanceof GetValueFromIndexEntryStep
                || expectedStep instanceof LimitExecutionStep) {
              assertThrows(UnsupportedOperationException.class,
                  () -> expectedStep.serialize(session));
              assertThrows(UnsupportedOperationException.class,
                  () -> actualStep.serialize(session));
            } else {
              assertEquals(expectedStep.serialize(session).toJSON(),
                  actualStep.serialize(session).toJSON());
            }
          }
          assertFalse(ordinary.hasNext());
          assertFalse(shared.hasNext());
          assertEquals(List.of("first"), markers(unread));
        }
      }
    }
  }

  @Test
  public void openSharedRunSurvivesReplacingTheSameCacheKeyWithoutInvalidation() throws Exception {
    session.begin();
    var cache = YqlExecutionPlanCache.instance(session);
    var cold = warm(session);
    try (AutoCloseable close = cold::close;
        var open = session.query(SQL, PARAMS)) {
      assertEquals(SharedLookupPlan.class, open.getExecutionPlan().getClass());
      var generation = cache.getGeneration();
      var hits = cache.getHits();
      replaceWithOrdinaryCopy(session, cold);
      assertEquals(generation, cache.getGeneration());
      assertTrue(cache.contains(SQL));
      try (var replacement = session.query(SQL, PARAMS)) {
        assertEquals(SelectExecutionPlan.class, replacement.getExecutionPlan().getClass());
        assertEquals(hits + 1, cache.getHits());
        assertEquals(List.of("first"), markers(replacement));
      }
      assertEquals(List.of("first"), markers(open));
    } finally {
      session.rollback();
    }
  }

  @Test
  public void missAndBothHitRoutesEachProbeOnceAndOnlyOrdinaryHitCopies() throws Exception {
    var cache = YqlExecutionPlanCache.instance(session);
    var field = AbstractMetadataUpdateCache.class.getDeclaredField("cache");
    field.setAccessible(true);
    var original = field.get(cache);
    // Guava counts getIfPresent calls even if a caller accidentally omits its outcome counter.
    var observed = CacheBuilder.newBuilder().maximumSize(16).recordStats().build();
    field.set(cache, observed);
    session.begin();
    try {
      var ctx = context(session);
      var hits = cache.getHits();
      var misses = cache.getMisses();
      try (var allocations = mockConstruction(SelectExecutionPlan.class)) {
        assertNull(YqlExecutionPlanCache.get(SQL, ctx, session));
        assertTrue(allocations.constructed().isEmpty());
      }
      assertEquals(1, observed.stats().requestCount());
      assertEquals(hits, cache.getHits());
      assertEquals(misses + 1, cache.getMisses());

      var cold = warm(session);
      try (AutoCloseable close = cold::close) {
        assertEquals(2, observed.stats().requestCount());
        assertEquals(hits, cache.getHits());
        assertEquals(misses + 2, cache.getMisses());
        hits = cache.getHits();
        misses = cache.getMisses();
        var probes = observed.stats().requestCount();
        try (var allocations = mockConstruction(SelectExecutionPlan.class)) {
          var hit = parse(session, SQL).createExecutionPlan(ctx, false);
          assertEquals(SharedLookupPlan.class, hit.getClass());
          assertTrue(allocations.constructed().isEmpty());
          hit.close();
        }
        assertEquals(probes + 1, observed.stats().requestCount());
        assertEquals(hits + 1, cache.getHits());
        assertEquals(misses, cache.getMisses());

        var other = SQL + " AND marker = 'first'";
        parse(session, other).createExecutionPlan(ctx, false).close();
        assertTrue(cache.contains(other));
        hits = cache.getHits();
        misses = cache.getMisses();
        probes = observed.stats().requestCount();
        // Let copyOn populate the new plan's steps while recording its allocation.
        try (var allocations = mockConstruction(SelectExecutionPlan.class,
            (plan, ignored) -> {
              plan.steps = new ArrayList<>();
              when(plan.getSteps()).thenCallRealMethod();
            })) {
          var hit = parse(session, other).createExecutionPlan(ctx, false);
          assertEquals(SelectExecutionPlan.class, hit.getClass());
          assertEquals(1, allocations.constructed().size());
          assertSame(allocations.constructed().getFirst(), hit);
        }
        assertEquals(probes + 1, observed.stats().requestCount());
        assertEquals(hits + 1, cache.getHits());
        assertEquals(misses, cache.getMisses());
      }
    } finally {
      session.rollback();
      field.set(cache, original);
    }
  }

  @Test
  public void startingAndPullingASharedHitDoesNotCopyThePlan() {
    session.begin();
    try {
      warm(session).close();
      try (var allocations = mockConstruction(SelectExecutionPlan.class,
          withSettings().defaultAnswer(CALLS_REAL_METHODS), (plan, construction) -> {
            plan.ctx = (BasicCommandContext) construction.arguments().getFirst();
            plan.steps = new ArrayList<>();
          });
          var orderReports = mockConstruction(SelectExecutionPlan.OrderReport.class);
          var rows = session.query(SQL, PARAMS)) {
        assertEquals(SharedLookupPlan.class, rows.getExecutionPlan().getClass());
        assertTrue(rows.hasNext());
        assertEquals("first", rows.next().<String>getProperty("marker"));
        assertTrue("execution must not copy the plan", allocations.constructed().isEmpty());
        assertTrue("execution must reuse the template order report",
            orderReports.constructed().isEmpty());
      }
    } finally {
      session.rollback();
    }
  }

  @Test
  public void disabledCacheDoesNotPrepareTemplatesOnRepeatedLookups() throws Exception {
    var field = SharedContext.class.getDeclaredField("yqlExecutionPlanCache");
    field.setAccessible(true);
    var shared = session.getSharedContext();
    var original = shared.getYqlExecutionPlanCache();
    var disabled = new YqlExecutionPlanCache(0);
    field.set(shared, disabled);
    session.begin();
    try (var preparations = mockConstruction(SharedLookupPlan.SharedFilterStep.class)) {
      for (int i = 0; i < 2; i++) {
        try (var rows = session.query(SQL, PARAMS)) {
          assertEquals(SelectExecutionPlan.class, rows.getExecutionPlan().getClass());
          assertEquals(List.of("first"), markers(rows));
        }
      }
      assertFalse(disabled.contains(SQL));
      assertTrue("disabled cache must not prepare templates", preparations.constructed().isEmpty());
    } finally {
      field.set(shared, original);
      session.rollback();
    }
  }

  @Test
  public void configuredTimeoutRejectsSharingAndRemovingItAllowsSharingAgain() {
    var config = session.getConfiguration();
    var prior = config.getValue(GlobalConfiguration.COMMAND_TIMEOUT);
    session.begin();
    try {
      warm(session).close();
      try (var shared = session.query(SQL, PARAMS)) {
        assertEquals(SharedLookupPlan.class, shared.getExecutionPlan().getClass());
        assertEquals(List.of("first"), markers(shared));
      }

      config.setValue(GlobalConfiguration.COMMAND_TIMEOUT, 30_000L);
      // The timeout change invalidates during the first probe, after generation capture.
      warm(session).close();
      warm(session).close();
      var cache = YqlExecutionPlanCache.instance(session);
      var hits = cache.getHits();
      try (var timed = session.query(SQL, PARAMS)) {
        assertEquals(SelectExecutionPlan.class, timed.getExecutionPlan().getClass());
        assertEquals(hits + 1, cache.getHits());
        assertEquals(AccumulatingTimeoutStep.class,
            timed.getExecutionPlan().getSteps().getLast().getClass());
        assertEquals(List.of("first"), markers(timed));
      }

      config.setValue(GlobalConfiguration.COMMAND_TIMEOUT, 0L);
      warm(session).close();
      warm(session).close();
      try (var shared = session.query(SQL, PARAMS)) {
        assertEquals(SharedLookupPlan.class, shared.getExecutionPlan().getClass());
        assertEquals(List.of("first"), markers(shared));
      }
    } finally {
      config.setValue(GlobalConfiguration.COMMAND_TIMEOUT, prior);
      session.rollback();
    }
  }

  @Test
  public void firstPullInterruptionAndSessionCloseMatchCopyAndLeaveTemplateReusable()
      throws Exception {
    // The engine checks this worker's shutdown flag when it reads the first index entry.
    var work = new FutureTask<Void>(() -> {
      var thread = (LookupThread) Thread.currentThread();
      var idleSession = session;
      try (var runner = openDatabase()) {
        runner.begin();
        var cold = warm(runner);
        try (AutoCloseable close = cold::close) {
          var cache = YqlExecutionPlanCache.instance(runner);
          var hits = cache.getHits();
          var shared = (LocalResultSet) runner.query(SQL, PARAMS);
          try (shared) {
            assertEquals(SharedLookupPlan.class, shared.getExecutionPlan().getClass());
            assertSame(runner, shared.getInternalExecutionPlan().getContext().getDatabaseSession());
            assertEquals(hits + 1, cache.getHits());
            assertNotNull(runner.getActiveQuery(shared.getQueryId()));
            idleSession.activateOnCurrentThread();
            assertNull(idleSession.getActiveQuery(shared.getQueryId()));
            runner.activateOnCurrentThread();

            // Use a different cache key for the copy so the original template remains published.
            var copySql = SQL + " ";
            cache.putInternal(copySql, cold, runner, cache.getGeneration(), null);
            try (var ordinary = (LocalResultSet) runner.query(copySql, PARAMS)) {
              assertEquals(SelectExecutionPlan.class, ordinary.getExecutionPlan().getClass());
              assertEquals(hits + 2, cache.getHits());
              assertNotNull(runner.getActiveQuery(ordinary.getQueryId()));
              thread.interruptPull(true);
              try {
                var expected = assertThrows(CommandInterruptedException.class, ordinary::hasNext);
                var actual = assertThrows(CommandInterruptedException.class, shared::hasNext);
                assertEquals(expected.getMessage(), actual.getMessage());
              } finally {
                thread.interruptPull(false);
              }
              runner.closeActiveQueries();
              for (var rows : List.of(ordinary, shared)) {
                assertTrue(rows.isClosed());
                assertFalse(rows.hasNext());
                assertNull(runner.getActiveQuery(rows.getQueryId()));
              }
            }
            try (var again = runner.query(SQL, PARAMS)) {
              assertEquals(SharedLookupPlan.class, again.getExecutionPlan().getClass());
              assertEquals(hits + 3, cache.getHits());
              assertNotSame(shared.getExecutionPlan(), again.getExecutionPlan());
              assertSame(templateOf(shared), templateOf((LocalResultSet) again));
              assertEquals(List.of("first"), markers(again));
            }
          }
        } finally {
          runner.rollback();
        }
      }
      return null;
    });
    var thread = new LookupThread(work);
    thread.start();
    try {
      work.get(30, TimeUnit.SECONDS);
    } finally {
      work.cancel(true);
      thread.join(5000);
      session.activateOnCurrentThread();
      assertFalse("lookup worker terminated", thread.isAlive());
    }
  }

  private static class LookupThread extends SoftThread {

    private final FutureTask<Void> work;
    private boolean interruptPull;

    private LookupThread(FutureTask<Void> work) {
      super("cached-lookup-interruption");
      this.work = work;
    }

    private void interruptPull(boolean value) {
      interruptPull = value;
    }

    @Override
    public boolean isShutdownFlag() {
      return interruptPull;
    }

    @Override
    public void run() {
      work.run();
    }

    @Override
    protected void execute() {
      throw new AssertionError("Uses run directly");
    }
  }

  private static Object templateOf(LocalResultSet rows) throws ReflectiveOperationException {
    var field = SharedLookupPlan.class.getDeclaredField("template");
    field.setAccessible(true);
    return field.get(rows.getInternalExecutionPlan());
  }

  private static InternalExecutionPlan warm(DatabaseSessionEmbedded db) {
    var cold = parse(db, SQL).createExecutionPlan(context(db), false);
    assertEquals(SelectExecutionPlan.class, cold.getClass());
    assertTrue(YqlExecutionPlanCache.instance(db).contains(SQL));
    return cold;
  }

  private static void replaceWithOrdinaryCopy(DatabaseSessionEmbedded db,
      InternalExecutionPlan cold) {
    var cache = YqlExecutionPlanCache.instance(db);
    cache.putInternal(SQL, cold, db, cache.getGeneration(), null);
  }

  private void insert(String cls, String property, String code, String marker) {
    var row = session.newVertex(cls);
    row.setProperty(property, code);
    row.setProperty("marker", marker);
  }

  private static SQLSelectStatement parse(DatabaseSessionEmbedded db, String sql) {
    return (SQLSelectStatement) SQLEngine.parse(sql, db);
  }

  private static BasicCommandContext context(DatabaseSessionEmbedded db) {
    var ctx = new BasicCommandContext();
    ctx.setDatabaseSession(db);
    ctx.setInputParameters(Map.of("code", "a"));
    return ctx;
  }

  private static List<String> markers(ResultSet rows) {
    return rows.stream().map(row -> row.<String>getProperty("marker")).toList();
  }
}
