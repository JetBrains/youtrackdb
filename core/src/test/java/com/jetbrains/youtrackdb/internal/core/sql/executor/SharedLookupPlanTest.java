package com.jetbrains.youtrackdb.internal.core.sql.executor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.BaseMemoryInternalDatabase;
import com.jetbrains.youtrackdb.internal.SequentialTest;
import com.jetbrains.youtrackdb.internal.core.command.BasicCommandContext;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.record.record.DBRecord;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RecordHookAbstract;
import com.jetbrains.youtrackdb.internal.core.db.record.record.Vertex;
import com.jetbrains.youtrackdb.internal.core.index.AbstractIndexDefinition;
import com.jetbrains.youtrackdb.internal.core.index.Index;
import com.jetbrains.youtrackdb.internal.core.index.IndexCallback;
import com.jetbrains.youtrackdb.internal.core.index.IndexDefinition;
import com.jetbrains.youtrackdb.internal.core.index.PropertyIndexDefinition;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass;
import com.jetbrains.youtrackdb.internal.core.query.ExecutionPlan;
import com.jetbrains.youtrackdb.internal.core.query.ExecutionStep;
import com.jetbrains.youtrackdb.internal.core.query.ResultSet;
import com.jetbrains.youtrackdb.internal.core.sql.ResolvedOrderByNullsPlacement;
import com.jetbrains.youtrackdb.internal.core.sql.SQLEngine;
import com.jetbrains.youtrackdb.internal.core.sql.parser.LocalResultSet;
import com.jetbrains.youtrackdb.internal.core.sql.parser.Node;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLAndBlock;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLBaseExpression;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLBaseIdentifier;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLBinaryCompareOperator;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLBinaryCondition;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLBooleanExpression;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLEqualsOperator;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLExpression;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLFromClause;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLFromItem;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLIdentifier;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLInputParameter;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLInteger;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLLimit;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLMathExpression;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLNamedParameter;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLNotBlock;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLNumber;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLOrBlock;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLPositionalParameter;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLSelectStatement;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLStatement;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLSuffixIdentifier;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLWhereClause;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SimpleNode;
import com.jetbrains.youtrackdb.internal.core.sql.parser.YqlExecutionPlanCache;
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransactionImpl;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.junit.Before;
import org.junit.Test;
import org.junit.experimental.categories.Category;
import org.mockito.AdditionalAnswers;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;

@Category(SequentialTest.class)
public class SharedLookupPlanTest extends BaseMemoryInternalDatabase {

  private static final String LOOKUP = "SELECT FROM LookupRow WHERE code = :code LIMIT :n";

  @Before
  public void createRowsAndIndex() {
    var schema = session.getMetadata().getSchema();
    var type = schema.createClass("LookupRow", schema.getClass("V"));
    type.createProperty("code", PropertyType.STRING);
    type.createProperty("number", PropertyType.INTEGER);
    type.createIndex("LookupRow.code", SchemaClass.INDEX_TYPE.UNIQUE, "code");
    type.createIndex("LookupRow.number", SchemaClass.INDEX_TYPE.UNIQUE, "number");
    session.begin();
    insert("a", 1);
    insert("b", 2);
    session.commit();
  }

  private Vertex insert(String code, int number) {
    var row = session.newVertex("LookupRow");
    row.setProperty("code", code);
    row.setProperty("number", number);
    return row;
  }

  @Test
  public void defaultAndCaseInsensitiveStringIndexesUseTheSharedPlan() {
    var type = session.getMetadata().getSchema().getClass("LookupRow");
    type.createProperty("label", PropertyType.STRING).setCollate("ci");
    session.begin();
    try (var rows = session.query("SELECT FROM LookupRow WHERE code = 'a'")) {
      rows.next().asEntity().setProperty("label", "Mixed");
    }
    session.commit();
    type.createIndex("LookupRow.label", SchemaClass.INDEX_TYPE.UNIQUE, "label");

    session.begin();
    for (var property : List.of("code", "label")) {
      var statement = parse("SELECT FROM LookupRow WHERE " + property + " = :code");
      var value = property.equals("code") ? "a" : "MIXED";
      var cold = publishObservedPlan(statement, context(session, value, 1));
      var scan = (FetchFromIndexStep) cold.steps.getFirst();
      var definition = scan.getDesc().getIndex().getDefinition();
      assertEquals(PropertyIndexDefinition.class, definition.getClass());
      assertEquals(property.equals("code") ? "default" : "ci", definition.getCollate().getName());
      for (var binding : List.of(value, "mIsSiNg")) {
        assertPreparation(statement, cold, "code", binding, true,
            binding.equals(value) ? List.of("a") : List.of());
      }
      cold.close();

      try (var rows = startObservedStringLookup(statement, cold, value)) {
        assertEquals(SharedLookupPlan.class, rows.getInternalExecutionPlan().getClass());
        assertEquals(List.of("a"), read(rows));
      }
    }
    session.rollback();
  }

  @Test
  public void coldSharedAndOrdinaryCachePlansReportIndexFetchEvenForMissingRows() {
    session.begin();
    var cache = YqlExecutionPlanCache.instance(session);
    for (var limit : List.of(1, 2)) {
      var sql = "SELECT FROM LookupRow WHERE code = :code LIMIT " + limit;
      var statement = parse(sql);
      var cold = statement.createExecutionPlan(context(session, "a", limit), false);
      assertEquals(SelectExecutionPlan.class, cold.getClass());
      assertTopLevelIndexFetch(true, cold);
      for (var key : List.of("a", "missing")) {
        var hits = cache.getHits();
        var warm = statement.createExecutionPlan(context(session, key, limit), false);
        assertEquals(hits + 1, cache.getHits());
        assertEquals(SharedLookupPlan.class, warm.getClass());
        assertTopLevelIndexFetch(true, warm);
        try (var rows = new LocalResultSet(session, warm)) {
          assertEquals(key.equals("a") ? List.of("a") : List.of(), read(rows));
        }
      }
      cache.putInternal(sql, cold, session, cache.getGeneration(), null);
      cold.close();
      for (var key : List.of("a", "missing")) {
        var hits = cache.getHits();
        var ordinary = statement.createExecutionPlan(context(session, key, limit), false);
        assertEquals(hits + 1, cache.getHits());
        assertEquals(SelectExecutionPlan.class, ordinary.getClass());
        assertTopLevelIndexFetch(true, ordinary);
        try (var rows = new LocalResultSet(session, ordinary)) {
          assertEquals(key.equals("a") ? List.of("a") : List.of(), read(rows));
        }
      }
    }
    session.rollback();
  }

  @Test
  public void classScansRemainOrdinaryAndReportNoIndexFetchOnColdAndWarmPaths() {
    session.begin();
    var cache = YqlExecutionPlanCache.instance(session);
    var statement = parse("SELECT FROM LookupRow");
    var hits = cache.getHits();
    for (int i = 0; i < 2; i++) {
      var plan = statement.createExecutionPlan(context(session, "a", 1), false);
      assertEquals(hits + i, cache.getHits());
      assertEquals(SelectExecutionPlan.class, plan.getClass());
      assertTopLevelIndexFetch(false, plan);
      try (var rows = new LocalResultSet(session, plan)) {
        assertEquals(2, read(rows).size());
      }
    }
    session.rollback();
  }

  @Test
  public void indexFetchSubclassCountsButNestedOnlyAndEmptyPlansDoNot() {
    session.begin();
    var ctx = context(session, "a", 1);
    var sorted = parse("SELECT FROM LookupRow ORDER BY code ASC")
        .createExecutionPlanNoCache(ctx, false);
    assertTrue(sorted.getSteps().stream().anyMatch(FetchFromIndexValuesStep.class::isInstance));
    assertTopLevelIndexFetch(true, sorted);
    sorted.close();

    var nested = parse("SELECT FROM (SELECT FROM LookupRow WHERE code = :code)")
        .createExecutionPlanNoCache(ctx, false);
    var subquery = (SubQueryStep) nested.getSteps().getFirst();
    assertTopLevelIndexFetch(true, subquery.subExecutionPlan);
    assertTopLevelIndexFetch(false, nested);
    nested.close();

    assertTopLevelIndexFetch(false, new SelectExecutionPlan(ctx));
    session.rollback();
  }

  @Test
  public void indexFetchAfterGlobalLetStillCountsAsTopLevel() {
    session.begin();
    var ctx = context(session, "a", 1);
    var plan = parse("SELECT $constant FROM LookupRow LET $constant = 1 WHERE code = :code")
        .createExecutionPlanNoCache(ctx, false);
    var steps = plan.getSteps();
    assertTrue(steps.getFirst() instanceof GlobalLetExpressionStep);
    assertTrue(steps.stream().skip(1).anyMatch(FetchFromIndexStep.class::isInstance));
    assertTopLevelIndexFetch(true, plan);
    plan.close();
    session.rollback();
  }

  @Test
  public void warmSharedPredicateDoesNotInspectDiagnosticStepsCopyOrStart()
      throws ReflectiveOperationException {
    session.begin();
    var cache = YqlExecutionPlanCache.instance(session);
    var statement = parse("SELECT FROM LookupRow WHERE code = :code LIMIT 1");
    statement.createExecutionPlan(context(session, "a", 1), false).close();
    var hits = cache.getHits();
    var warm = statement.createExecutionPlan(context(session, "a", 1), false);
    assertEquals(hits + 1, cache.getHits());
    assertEquals(SharedLookupPlan.class, warm.getClass());

    var guarded = spy((SharedLookupPlan) warm);
    doThrow(new AssertionError("Unexpected getSteps()")).when(guarded).getSteps();
    doThrow(new AssertionError("Unexpected copy()")).when(guarded).copy(any());
    doThrow(new AssertionError("Unexpected start()")).when(guarded).start();

    // Guard direct calls to the template without changing the template in the cache.
    var field = templateField();
    var guardedTemplate = spy((SelectExecutionPlan) field.get(guarded));
    doThrow(new AssertionError("Unexpected template.copy()")).when(guardedTemplate).copy(any());
    doThrow(new AssertionError("Unexpected template.start()")).when(guardedTemplate).start();
    doThrow(new AssertionError("Unexpected template.startWithContext()"))
        .when(guardedTemplate).startWithContext(any());
    field.set(guarded, guardedTemplate);

    assertTrue(guarded.hasTopLevelIndexFetch());
    session.rollback();
  }

  private static void assertTopLevelIndexFetch(boolean expected, InternalExecutionPlan plan) {
    var legacy = plan.getSteps().stream().anyMatch(step -> step instanceof FetchFromIndexStep);
    assertEquals(expected, legacy);
    assertEquals(legacy, plan.hasTopLevelIndexFetch());
  }

  @Test
  public void alternatingParametersAndLimitsAgreeWithOrdinaryCacheCopies() {
    session.begin();
    var statement = parse(LOOKUP);
    var cache = YqlExecutionPlanCache.instance(session);
    var cold = publishObservedPlan(statement, context(session, "a", 1));
    assertEquals(SelectExecutionPlan.class, cold.getClass());
    for (var code : List.of("a", "b", "missing")) {
      for (var limit : List.of(0, 1)) {
        var hits = cache.getHits();
        var shared = statement.createExecutionPlan(context(session, code, limit), false);
        assertEquals(SharedLookupPlan.class, shared.getClass());
        assertEquals(hits + 1, cache.getHits());
        var ordinary = cold.copy(context(session, code, limit));
        assertEquals(SelectExecutionPlan.class, ordinary.getClass());
        var index = sourceIndex(cold);
        resetIndexObservation(index);
        try (var actual = new LocalResultSet(session, shared);
            var expected = new LocalResultSet(session, ordinary)) {
          verify(index, times(3)).getDefinition();
          assertEquals("shared then ordinary index reads",
              List.of(FetchFromIndexStep.SharedEqualityStep.class, FetchFromIndexStep.class),
              indexReadCallers(index));
          assertEquals(observe(expected), observe(actual));
        }
      }
    }
    cold.close();
    session.rollback();
  }

  @Test
  public void oneCachedPlanChoosesPreparationForEachBindingAndEachStart() {
    session.begin();
    var statement = parse(LOOKUP);
    var cold = publishObservedPlan(statement, context(session, "a", 1));
    assertPreparation(statement, cold, "code", "a", true, List.of("a"));
    assertPreparation(statement, cold, "code", List.of("a"), false, null);
    assertPreparation(statement, cold, "code", null, false, null);
    assertPreparation(statement, cold, "code", 1, false, null);
    var binding = new CountingBinding("code", "b");
    var shared = sharedHit(statement, withBindings(binding));
    var index = sourceIndex(cold);
    resetIndexObservation(index);
    try (var rows = new LocalResultSet(session, shared)) {
      verify(index).getDefinition();
      assertEquals("scalar preparation", 1, binding.reads);
      assertIndexReadCaller(index, FetchFromIndexStep.SharedEqualityStep.class);
      assertEquals(List.of("b"), read(rows));
    }

    binding.put("code", List.of("a"));
    binding.reads = 0;
    var ordinaryBinding = new CountingBinding("code", List.of("a"));
    try (var expected = new LocalResultSet(session, cold.copy(withBindings(ordinaryBinding)))) {
      resetIndexObservation(index);
      try (var restarted = new LocalResultSet(session, shared)) {
        assertEquals("general preparation after restart", ordinaryBinding.reads + 1, binding.reads);
        assertIndexReadCaller(index, FetchFromIndexStep.class);
        assertEquals(observe(expected), observe(restarted));
      }
    }
    cold.close();
    session.rollback();
  }

  @Test
  public void singletonListBindingUsesGeneralPreparation() {
    assertGeneralPreparation(List.of("a"));
  }

  @Test
  public void realNullBindingUsesGeneralPreparation() {
    assertGeneralPreparation(null);
  }

  @Test
  public void integerBindingUsesGeneralPreparation() {
    assertGeneralPreparation(1);
  }

  private void assertGeneralPreparation(Object value) {
    session.begin();
    var statement = parse(LOOKUP);
    var cold = publishObservedPlan(statement, context(session, "a", 1));
    assertPreparation(statement, cold, "code", value, false, null);
    cold.close();
    session.rollback();
  }

  @Test
  public void longBoundaryAndMultibyteKeysUseScalarPreparationWithFullBounds() {
    session.begin();
    var statement = parse("SELECT FROM LookupRow WHERE code == ? LIMIT 1");
    var cold = publishObservedPlan(statement, withBindings(Map.of(0, "a")));
    var index = ((FetchFromIndexStep) cold.getSteps().getFirst()).getDesc().getIndex();
    int prefixLength = index.keyPrefixLength();
    assertTrue(prefixLength > 1);
    var prefix = "x".repeat(prefixLength);
    var longKey = prefix + "-long";
    var boundary = "y".repeat(prefixLength);
    var multibyte = "é".repeat(prefixLength) + "-long";
    insert(longKey, 3);
    insert(boundary, 4);
    insert(multibyte, 5);
    session.commit();

    session.begin();
    for (var value : List.of(longKey, boundary, multibyte)) {
      assertPreparation(statement, cold, 0, value, true, List.of(value));
    }
    assertPreparation(statement, cold, 0, prefix + "-miss", true, List.of());
    cold.close();
    session.rollback();
  }

  @Test
  public void sourcePreprocessesPendingCreatesBeforeReadingTheLookupBinding() {
    session.begin();
    var statement = parse(LOOKUP);
    var cold = publishObservedPlan(statement, context(session, "a", 1));
    var index = sourceIndex(cold);
    var events = new ArrayList<String>();
    var hook = new RecordHookAbstract() {
      @Override
      public void onBeforeRecordCreate(DBRecord record) {
        events.add("preprocess");
      }
    };
    session.registerHook(hook);
    try {
      insert("pending", 3);
      var binding = new HashMap<Object, Object>(Map.of("code", "pending", "n", 1)) {
        @Override
        public Object get(Object key) {
          if ("code".equals(key)) {
            events.add("read");
          }
          return super.get(key);
        }
      };
      var shared = sharedHit(statement, withBindings(binding));
      assertTrue(events.isEmpty());
      resetIndexObservation(index);
      try (var rows = new LocalResultSet(session, shared)) {
        assertEquals(List.of("preprocess", "read"), events);
        assertIndexReadCaller(index, FetchFromIndexStep.SharedEqualityStep.class);
        assertEquals(List.of("pending"), read(rows));
      }
    } finally {
      session.unregisterHook(hook);
      cold.close();
      session.rollback();
    }
  }

  @Test
  public void decodedLiteralUsesScalarPreparationOnACacheHit() {
    session.begin();
    var value = "a'b";
    insert(value, 3);
    var sql = "SELECT FROM LookupRow WHERE code = \"a'b\"";
    var statement = parse(sql);
    var ctx = withBindings(Map.of());
    var cold = publishObservedPlan(statement, ctx);
    var index = sourceIndex(cold);
    var warm = sharedHit(statement, ctx);

    // The delegating index isolates definition reads by the source from those inside the index.
    resetIndexObservation(index);
    try (var expected = new LocalResultSet(session, cold.copy(withBindings(Map.of())))) {
      verify(index, times(2)).getDefinition();
      assertIndexReadCaller(index, FetchFromIndexStep.class);
      resetIndexObservation(index);
      try (var actual = new LocalResultSet(session, warm)) {
        verify(index, times(1)).getDefinition();
        assertIndexReadCaller(index, FetchFromIndexStep.SharedEqualityStep.class);
        assertEquals(List.of(value), observe(expected).stream().map(RowObservation::code).toList());
        assertEquals(List.of(value), read(actual));
      }
    }

    var failure = new IllegalStateException("range acquisition failed");
    doThrow(failure).when(index).streamEntriesBetween(session, value, true, value, true, true);
    assertRangeAcquisitionFails(failure, cold.copy(withBindings(Map.of())));
    assertRangeAcquisitionFails(failure, sharedHit(statement, withBindings(Map.of())));
    cold.close();
    session.rollback();
  }

  private void assertRangeAcquisitionFails(IllegalStateException failure,
      InternalExecutionPlan plan) {
    assertSame(failure, assertThrows(IllegalStateException.class, () -> {
      try (var rows = new LocalResultSet(session, plan)) {
        // Close the cursor if acquisition unexpectedly succeeds.
      }
    }));
  }

  static SelectExecutionPlan publishObservedPlan(SQLSelectStatement statement,
      BasicCommandContext ctx) {
    // Check the real planner route before replacing its cache entry with an observed plan.
    assertAutomaticPublication(statement, ctx);
    var cold = unpublishedPlan(statement, ctx);
    var scan = (FetchFromIndexStep) cold.steps.getFirst();
    var desc = scan.getDesc();
    var index = mock(Index.class, new IndexReadObserver(desc.getIndex()));
    scan.desc = new IndexSearchDescriptor(index, desc.getKeyCondition(), null,
        desc.getRemainingCondition());
    var db = ctx.getDatabaseSession();
    try {
      var constructor = SQLSelectStatement.LookupPublishingPlanner.class
          .getDeclaredConstructor(SQLSelectStatement.class);
      constructor.setAccessible(true);
      SelectExecutionPlanner publisher = constructor.newInstance(statement);
      publisher.publishPlan(statement.getOriginalStatement(), cold, db,
          YqlExecutionPlanCache.instance(db).getGeneration(), null);
      return cold;
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
  }

  private static void assertAutomaticPublication(SQLSelectStatement statement,
      BasicCommandContext ctx) {
    var cache = YqlExecutionPlanCache.instance(ctx.getDatabaseSession());
    var sql = statement.getOriginalStatement();
    assertFalse("expected a cold cache for " + sql, cache.contains(sql));
    var cold = statement.createExecutionPlan(ctx, false);
    try {
      assertEquals(SelectExecutionPlan.class, cold.getClass());
      assertTrue("automatic publication for " + sql, cache.contains(sql));
      var hits = cache.getHits();
      var warm = statement.createExecutionPlan(ctx, false);
      try {
        assertEquals(SharedLookupPlan.class, warm.getClass());
        assertEquals(hits + 1, cache.getHits());
      } finally {
        warm.close();
      }
    } finally {
      cold.close();
    }
  }

  static Index sourceIndex(InternalExecutionPlan cold) {
    return ((FetchFromIndexStep) cold.getSteps().getFirst()).getDesc().getIndex();
  }

  private static IndexReadObserver indexReadObserver(Index index) {
    return (IndexReadObserver) mockingDetails(index).getMockCreationSettings().getDefaultAnswer();
  }

  static void resetIndexObservation(Index index) {
    clearInvocations(index);
    indexReadObserver(index).callers.clear();
  }

  private static List<Class<?>> indexReadCallers(Index index) {
    return List.copyOf(indexReadObserver(index).callers);
  }

  static void assertIndexReadCaller(Index index, Class<?> caller) {
    assertEquals("index read caller", List.of(caller), indexReadCallers(index));
  }

  private static final class IndexReadObserver implements Answer<Object> {

    private static final StackWalker WALKER =
        StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
    // The mock may serve two session threads. Keep observations with the mock, not the test.
    private final ConcurrentLinkedQueue<Class<?>> callers = new ConcurrentLinkedQueue<>();
    private final Answer<Object> delegate;

    IndexReadObserver(Index index) {
      delegate = AdditionalAnswers.delegatesTo(index);
    }

    @Override
    public Object answer(InvocationOnMock invocation) throws Throwable {
      var name = invocation.getMethod().getName();
      if (name.equals("streamEntriesBetween") || name.equals("getNullKeyRids")) {
        // Find the source issuing the read, not an outer caller that chose the preparation route.
        callers.add(WALKER.walk(frames -> frames.map(StackWalker.StackFrame::getDeclaringClass)
            .filter(type -> type.getNestHost() == FetchFromIndexStep.class)
            .findFirst().orElseThrow()));
      }
      return delegate.answer(invocation);
    }
  }

  private void assertPreparation(SQLSelectStatement statement, InternalExecutionPlan cold,
      Object slot, Object value, boolean scalar, List<String> expectedCodes) {
    var actualBinding = new CountingBinding(slot, value);
    var ordinaryBinding = new CountingBinding(slot, value);
    var shared = sharedHit(statement, withBindings(actualBinding));
    var index = sourceIndex(cold);
    try (var expected = new LocalResultSet(session, cold.copy(withBindings(ordinaryBinding)))) {
      resetIndexObservation(index);
      try (var actual = new LocalResultSet(session, shared)) {
        // Pulling rows can also evaluate the residual equality. Count only start-time reads.
        assertEquals("preparation for " + value,
            scalar ? 1 : ordinaryBinding.reads + 1, actualBinding.reads);
        // The caller distinguishes general preparation even if it reuses the definition.
        verify(index, times(scalar ? 1 : 3)).getDefinition();
        assertIndexReadCaller(index,
            scalar ? FetchFromIndexStep.SharedEqualityStep.class : FetchFromIndexStep.class);
        if (scalar) {
          verify(index).streamEntriesBetween(session, value, true, value, true, true);
        }
        var rows = observe(expected);
        if (expectedCodes != null) {
          assertEquals(expectedCodes, rows.stream().map(RowObservation::code).toList());
        }
        assertEquals(rows, observe(actual));
      }
    }
  }

  private LocalResultSet startObservedStringLookup(SQLSelectStatement statement,
      InternalExecutionPlan cold, String key) {
    var shared = sharedHit(statement, context(session, key, 1));
    var index = sourceIndex(cold);
    resetIndexObservation(index);
    var rows = new LocalResultSet(session, shared);
    try {
      verify(index).getDefinition();
      assertIndexReadCaller(index, FetchFromIndexStep.SharedEqualityStep.class);
      return rows;
    } catch (AssertionError failure) {
      rows.close();
      throw failure;
    }
  }

  private InternalExecutionPlan sharedHit(SQLSelectStatement statement, BasicCommandContext ctx) {
    var cache = YqlExecutionPlanCache.instance(session);
    var hits = cache.getHits();
    var plan = statement.createExecutionPlan(ctx, false);
    assertEquals(SharedLookupPlan.class, plan.getClass());
    assertEquals(hits + 1, cache.getHits());
    return plan;
  }

  private BasicCommandContext withBindings(Map<Object, Object> parameters) {
    var ctx = new BasicCommandContext();
    ctx.setDatabaseSession(session);
    ctx.setInputParameters(parameters);
    return ctx;
  }

  private static final class CountingBinding extends HashMap<Object, Object> {

    private final Object slot;
    private int reads;

    CountingBinding(Object slot, Object value) {
      this.slot = slot;
      put(slot, value);
      put("n", 1);
    }

    @Override
    public Object get(Object key) {
      if (slot.equals(key)) {
        reads++;
      }
      return super.get(key);
    }
  }

  @Test
  public void inspectionAndCloseDoNotAffectAnotherRunOrSurvivingCursorAfterInvalidation()
      throws ReflectiveOperationException {
    session.begin();
    var statement = parse(LOOKUP);
    var cache = YqlExecutionPlanCache.instance(session);
    var cold = publishObservedPlan(statement, context(session, "a", 1));
    try (var a = startObservedStringLookup(statement, cold, "a");
        var b = startObservedStringLookup(statement, cold, "b")) {
      var first = a.getInternalExecutionPlan();
      var second = b.getInternalExecutionPlan();
      assertEquals(SharedLookupPlan.class, first.getClass());
      assertEquals(SharedLookupPlan.class, second.getClass());
      assertNotSame(first, second);
      assertSame(templateOf(first), templateOf(second));
      assertNotSame(first.getContext(), second.getContext());
      assertSame(session, first.getContext().getDatabaseSession());
      assertEquals(cold.prettyPrint(0, 2), first.prettyPrint(0, 2));
      assertEquals(cold.toResult(session).<String>getProperty(InternalExecutionPlan.JAVA_TYPE),
          first.toResult(session).<String>getProperty(InternalExecutionPlan.JAVA_TYPE));
      assertEquals(cold.getSteps().getFirst().getCost(), first.getSteps().getFirst().getCost());
      assertNotSame(first.getSteps().getFirst(), second.getSteps().getFirst());
      a.close();
      assertFalse(a.hasNext());
      cache.invalidate();
      assertEquals(List.of("b"), read(b));
    }
    cold.close();
    session.rollback();
  }

  @Test
  public void registeredAndInspectedOperatorsCannotExposeMarkersToOtherRuns() throws Exception {
    session.begin();
    var statement = parse(LOOKUP);
    statement.createExecutionPlan(context(session, "a", 1), false).close();
    SelectExecutionPlan template;
    try (var a = new LocalResultSet(session,
        statement.createExecutionPlan(context(session, "a", 1), false))) {
      var run = a.getInternalExecutionPlan();
      assertEquals(SharedLookupPlan.class, run.getClass());
      template = (SelectExecutionPlan) templateOf(run);
      var registered = registeredEquality(run);
      var inspectedSteps = run.getSteps();
      var inspectedScan = scanEquality((FetchFromIndexStep) inspectedSteps.getFirst());
      var inspectedFilter = filterEquality((FilterStep) inspectedSteps.get(2));
      var marker = run.getContext();
      operator(registered).jjtSetValue(marker);
      operator(inspectedScan).jjtSetValue(marker);
      operator(inspectedFilter).jjtSetValue(marker);
      assertNull(
          operator(scanEquality((FetchFromIndexStep) template.steps.getFirst())).jjtGetValue());
      assertNull(operator(filterEquality((FilterStep) template.steps.get(2))).jjtGetValue());

      // Check a second run before the first run closes.
      assertNoOperatorMarker(statement, template);
    }
    assertNoOperatorMarker(statement, template);
    session.rollback();
  }

  private void assertNoOperatorMarker(SQLSelectStatement statement, SelectExecutionPlan template)
      throws ReflectiveOperationException {
    try (var rows = new LocalResultSet(session,
        statement.createExecutionPlan(context(session, "b", 1), false))) {
      var run = rows.getInternalExecutionPlan();
      assertEquals(SharedLookupPlan.class, run.getClass());
      assertSame(template, templateOf(run));
      assertNull(operator(registeredEquality(run)).jjtGetValue());
      assertNull(
          operator(scanEquality((FetchFromIndexStep) run.getSteps().getFirst())).jjtGetValue());
      assertNull(operator(filterEquality((FilterStep) run.getSteps().get(2))).jjtGetValue());
      assertEquals(List.of("b"), read(rows));
    }
  }

  private static SQLEqualsOperator operator(SQLBinaryCondition condition) {
    return (SQLEqualsOperator) condition.getOperator();
  }

  private static SQLBinaryCondition registeredEquality(InternalExecutionPlan run) {
    return filterEquality(run.getContext().getParentWhereExpressions().getFirst());
  }

  private static SQLBinaryCondition filterEquality(FilterStep step) {
    return filterEquality(step.getWhereClause().getBaseExpression());
  }

  private static SQLBinaryCondition filterEquality(SQLBooleanExpression expression) {
    return keyEquality((SQLAndBlock) ((SQLOrBlock) expression).getSubBlocks().getFirst());
  }

  private static SQLBinaryCondition keyEquality(SQLAndBlock key) {
    return (SQLBinaryCondition) key.getSubBlocks().getFirst();
  }

  private static SQLBinaryCondition scanEquality(FetchFromIndexStep step) {
    return keyEquality((SQLAndBlock) step.getDesc().getKeyCondition());
  }

  @Test
  public void sharedHitAndOrdinaryHitExposeEqualSqlMetadataBeforeAndAfterClose() {
    session.begin();
    var cache = YqlExecutionPlanCache.instance(session);
    for (var sql : List.of(LOOKUP, "SELECT FROM LookupRow WHERE code = ?",
        "SELECT FROM LookupRow WHERE code = ? LIMIT ?",
        "SELECT FROM LookupRow WHERE code == 'b' LIMIT 1")) {
      var statement = parse(sql);
      var ctx = context(session, "b", 1);
      ctx.setInputParameters(Map.of("code", "b", "n", 1, 0, "b", 1, 1));
      statement.createExecutionPlan(ctx, false).close();
      var warm = statement.createExecutionPlan(ctx, false);
      assertEquals(sql, SharedLookupPlan.class, warm.getClass());
      assertEquals(sql, warm.getStatement());
      var copy = warm.copy(ctx);
      assertEquals(sql, copy.getStatement());
      assertNull(copy.getGenericStatement());
      cache.putInternal(sql, copy, session, cache.getGeneration(), null);
      var hits = cache.getHits();
      var ordinary = statement.createExecutionPlan(ctx, false);
      assertEquals("Expected an ordinary cache hit for " + sql, hits + 1, cache.getHits());
      assertEquals(SelectExecutionPlan.class, ordinary.getClass());
      String generic;
      try (var sharedRows = new LocalResultSet(session, warm);
          var ordinaryRows = new LocalResultSet(session, ordinary)) {
        assertEquals(ordinary.getStatement(), warm.getStatement());
        generic = warm.getGenericStatement();
        assertEquals(statement.toGenericStatement(), generic);
        assertEquals(ordinary.getGenericStatement(), generic);
      }
      assertEquals(generic, warm.getGenericStatement());
      assertEquals(ordinary.getGenericStatement(), warm.getGenericStatement());
      var renderedSharedCopy = warm.copy(ctx);
      var ordinaryCopy = ordinary.copy(ctx);
      assertEquals(sql, renderedSharedCopy.getStatement());
      assertEquals(sql, ordinaryCopy.getStatement());
      assertNull("A copy must omit rendered generic SQL for " + sql,
          renderedSharedCopy.getGenericStatement());
      assertNull(ordinaryCopy.getGenericStatement());
      renderedSharedCopy.close();
      ordinaryCopy.close();
      copy.close();
    }
    session.rollback();
  }

  @Test
  public void sharedHitRendersItsOwnCallerOnFirstReadAfterClose() {
    session.begin();
    var cached = parse(LOOKUP);
    var ctx = context(session, "a", 1);
    cached.createExecutionPlan(ctx, false).close();
    var caller = cached.copy();
    caller.setOriginalStatement(LOOKUP);
    var run = caller.createExecutionPlan(ctx, false);
    assertEquals(SharedLookupPlan.class, run.getClass());
    try (var rows = new LocalResultSet(session, run)) {
      assertEquals(List.of("a"), read(rows));
    }
    var originalLimit = caller.getLimit();
    caller.setLimit(null);
    var expected = caller.toGenericStatement();
    assertNotEquals(cached.toGenericStatement(), expected);
    assertEquals("The first read must render the calling statement", expected,
        run.getGenericStatement());
    caller.setLimit(originalLimit);
    assertEquals(expected, run.getGenericStatement());

    var laterRun = caller.createExecutionPlan(ctx, false);
    assertEquals(SharedLookupPlan.class, laterRun.getClass());
    assertEquals(cached.toGenericStatement(), laterRun.getGenericStatement());
    laterRun.close();
    session.rollback();
  }

  @Test
  public void defaultPlanDispatchStoresEagerGenericTextThroughTheStringSetter() {
    var caller = parse(LOOKUP).copy();
    var expected = caller.toGenericStatement();
    InternalExecutionPlan plan = new ScriptExecutionPlan(context(session, "a", 1));
    plan.setGenericStatementFrom(caller);
    caller.setLimit(null);
    assertNotEquals(expected, caller.toGenericStatement());
    assertEquals(expected, plan.getGenericStatement());
  }

  @Test
  public void warmLiteralAndPositionalLookupsShareAndReturnTheSelectedRow() {
    session.begin();
    for (var sql : List.of("SELECT FROM LookupRow WHERE code = 'a'",
        "SELECT FROM LookupRow WHERE code = ?")) {
      var statement = parse(sql);
      var context = context(session, "a", 1);
      context.setInputParameters(Map.of(0, "a"));
      var cold = statement.createExecutionPlan(context, false);
      assertEquals(SelectExecutionPlan.class, cold.getClass());
      var warm = statement.createExecutionPlan(context, false);
      assertEquals(SharedLookupPlan.class, warm.getClass());
      try (var actual = new LocalResultSet(session, warm);
          var expected = new LocalResultSet(session, cold)) {
        var observed = observe(expected);
        assertEquals(List.of("a"), observed.stream().map(RowObservation::code).toList());
        assertEquals(observed, observe(actual));
      }
    }
    session.rollback();
  }

  private static Object templateOf(InternalExecutionPlan run) throws ReflectiveOperationException {
    return templateField().get(run);
  }

  private static Field templateField() throws NoSuchFieldException {
    var field = SharedLookupPlan.class.getDeclaredField("template");
    field.setAccessible(true);
    return field;
  }

  @Test
  public void closingSecondCursorBeforeReadingDoesNotAffectFirstOrNextRun() {
    session.begin();
    var statement = parse(LOOKUP);
    var cold = publishObservedPlan(statement, context(session, "a", 1));
    try (var a = startObservedStringLookup(statement, cold, "a");
        var b = startObservedStringLookup(statement, cold, "b")) {
      assertEquals(SharedLookupPlan.class, a.getInternalExecutionPlan().getClass());
      assertEquals(SharedLookupPlan.class, b.getInternalExecutionPlan().getClass());
      b.close();
      assertFalse(b.hasNext());
      assertEquals(List.of("a"), read(a));
      assertLookupMatchesCopy(statement, cold, "b", List.of("b"));
    }
    cold.close();
    session.rollback();
  }

  @Test
  public void extraConditionAndNonStringIndexUseOrdinaryCacheCopies() {
    session.begin();
    var cache = YqlExecutionPlanCache.instance(session);
    for (var sql : List.of("SELECT FROM LookupRow WHERE code = :code AND number = :n",
        "SELECT FROM LookupRow WHERE number = :n")) {
      var statement = parse(sql);
      statement.createExecutionPlan(context(session, "a", 1), false).close();
      assertTrue(cache.contains(sql));
      var hits = cache.getHits();
      var caller = statement.copy();
      caller.setOriginalStatement(sql);
      var ordinary = caller.createExecutionPlan(context(session, "a", 1), false);
      assertEquals(SelectExecutionPlan.class, ordinary.getClass());
      assertEquals(hits + 1, cache.getHits());
      caller.setTarget(null);
      var expected = statement.toGenericStatement();
      assertNotEquals(expected, caller.toGenericStatement());
      assertEquals(expected, ordinary.getGenericStatement());
      try (var rows = new LocalResultSet(session, ordinary)) {
        assertEquals(List.of("a"), read(rows));
      }
    }
    session.rollback();
  }

  @Test
  public void pendingInsertKeyChangeAndDeleteMatchOrdinaryPlanCopies() {
    session.begin();
    var statement = parse(LOOKUP);
    var cold = publishObservedPlan(statement, context(session, "a", 1));
    try {
      var pending = insert("pending", 3);
      assertLookupMatchesCopy(statement, cold, "pending", List.of("pending"));
      pending.setProperty("code", "moved");
      assertLookupMatchesCopy(statement, cold, "pending", List.of());
      assertLookupMatchesCopy(statement, cold, "moved", List.of("moved"));
      var existing = (Vertex) session.query("SELECT FROM LookupRow WHERE code = 'a'")
          .toList().getFirst().asEntity();
      existing.setProperty("code", "changed");
      assertLookupMatchesCopy(statement, cold, "a", List.of());
      assertLookupMatchesCopy(statement, cold, "changed", List.of("changed"));
      existing.delete();
      assertLookupMatchesCopy(statement, cold, "changed", List.of());
    } finally {
      cold.close();
      session.rollback();
    }
  }

  @Test
  public void inheritedUniqueIndexKeepsChildRowsAndRejectsSiblingRows() {
    var schema = session.getMetadata().getSchema();
    var parent = schema.getClass("LookupRow");
    schema.createClass("LookupChild", parent);
    schema.createClass("LookupSibling", parent);
    session.begin();
    var child = session.newVertex("LookupChild");
    child.setProperty("code", "child");
    child.setProperty("number", 3);
    var sibling = session.newVertex("LookupSibling");
    sibling.setProperty("code", "sibling");
    sibling.setProperty("number", 4);
    session.commit();
    session.begin();
    var statement = parse("SELECT FROM LookupChild WHERE code = :code");
    var cold = publishObservedPlan(statement, context(session, "child", 1));
    try {
      assertLookupMatchesCopy(statement, cold, "child", List.of("child"));
      assertLookupMatchesCopy(statement, cold, "sibling", List.of());
    } finally {
      cold.close();
      session.rollback();
    }
  }

  private void assertLookupMatchesCopy(SQLSelectStatement statement, InternalExecutionPlan cold,
      String key, List<String> expected) {
    var copy = cold.copy(context(session, key, 1));
    assertEquals(SelectExecutionPlan.class, copy.getClass());
    try (var actual = startObservedStringLookup(statement, cold, key);
        var ordinary = new LocalResultSet(session, copy)) {
      assertEquals(SharedLookupPlan.class, actual.getInternalExecutionPlan().getClass());
      var observed = observe(ordinary);
      assertEquals(expected, observed.stream().map(RowObservation::code).toList());
      assertEquals(observed, observe(actual));
    }
  }

  @Test
  public void resultCacheMissUsesWarmPlanAndReplayDoesNotProbeThePlanCache() {
    var flag = GlobalConfiguration.QUERY_TX_RESULT_CACHE_ENABLED;
    var previous = flag.getValueAsBoolean();
    var sql = "SELECT FROM LookupRow WHERE code = :code";
    var cache = YqlExecutionPlanCache.instance(session);
    var statement = parse(sql);
    flag.setValue(true);
    try {
      session.begin();
      var cold = statement.createExecutionPlan(context(session, "a", 1), false);
      session.rollback();
      for (var type : List.of(SharedLookupPlan.class, SelectExecutionPlan.class)) {
        if (type == SelectExecutionPlan.class) {
          cache.putInternal(sql, cold, session, cache.getGeneration(), null);
        }
        var hits = cache.getHits();
        session.begin();
        var tx = (FrontendTransactionImpl) session.getTransactionInternal();
        try (var first = session.query(sql, Map.of("code", "a"))) {
          var plan = (InternalExecutionPlan) first.getExecutionPlan();
          assertEquals(type, plan.getClass());
          assertEquals(sql, plan.getStatement());
          assertEquals(statement.toGenericStatement(), plan.getGenericStatement());
          assertSame(session, plan.getContext().getDatabaseSession());
          assertEquals(List.of("a"), read(first));
          assertEquals(hits + 1, cache.getHits());
          assertEquals(1, tx.getQueryResultCache().getMetrics().getMisses());
          try (var replay = session.query(sql, Map.of("code", "a"))) {
            // Fully buffered replay reports no execution plan on either route.
            assertNull(replay.getExecutionPlan());
            assertEquals(List.of("a"), read(replay));
          }
          assertEquals(1, tx.getQueryResultCache().getMetrics().getHits());
          assertEquals(hits + 1, cache.getHits());
        }
        session.rollback();
      }
      cold.close();
    } finally {
      flag.setValue(previous);
    }
  }

  @Test
  public void twoSessionThreadsUseOneTemplateAndKeepTheirParametersPrivate() throws Exception {
    var statement = parse(LOOKUP);
    session.begin();
    var cold = publishObservedPlan(statement, context(session, "a", 1));
    var index = sourceIndex(cold);
    cold.close();
    session.rollback();
    resetIndexObservation(index);
    var ready = new CountDownLatch(2);
    try (var workers = Executors.newFixedThreadPool(2)) {
      var first = workers.submit(() -> parallelRun(statement, ready, "a"));
      var second = workers.submit(() -> parallelRun(statement, ready, "b"));
      assertSame(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS));
      workers.shutdown();
      assertTrue("both workers terminated", workers.awaitTermination(5, TimeUnit.SECONDS));
      // Each worker starts one scalar lookup (one read) and one ordinary copy (two reads).
      verify(index, times(6)).getDefinition();
      var callers = indexReadCallers(index);
      assertEquals("index reads across both sessions", 4, callers.size());
      assertEquals("scalar reads", 2,
          Collections.frequency(callers, FetchFromIndexStep.SharedEqualityStep.class));
      assertEquals("general reads", 2, Collections.frequency(callers, FetchFromIndexStep.class));
    } finally {
      session.activateOnCurrentThread();
    }
  }

  private Object parallelRun(SQLSelectStatement statement, CountDownLatch ready, String key)
      throws Exception {
    try (var runner = openDatabase()) {
      runner.begin();
      var run = statement.createExecutionPlan(context(runner, key, 1), false);
      assertEquals(SharedLookupPlan.class, run.getClass());
      assertSame(runner, run.getContext().getDatabaseSession());
      var template = templateOf(run);
      try (var rows = new LocalResultSet(runner, run)) {
        ready.countDown();
        assertTrue("both executions started", ready.await(10, TimeUnit.SECONDS));
        var copy = run.copy(context(runner, key, 1));
        assertEquals(SelectExecutionPlan.class, copy.getClass());
        try (var expected = new LocalResultSet(runner, copy)) {
          assertEquals(List.of(key), read(expected));
          assertEquals(List.of(key), read(rows));
        }
      }
      runner.rollback();
      return template;
    }
  }

  @Test
  public void timeoutProfileNonUniqueAndCompositePlansNeverUseSharedSteps() {
    var type = session.getMetadata().getSchema().getClass("LookupRow");
    type.createProperty("label", PropertyType.STRING);
    type.createProperty("groupName", PropertyType.STRING);
    type.createProperty("memberName", PropertyType.STRING);
    type.createIndex("LookupRow.label", SchemaClass.INDEX_TYPE.NOTUNIQUE, "label");
    session.begin();
    try (var rows = session.query("SELECT FROM LookupRow")) {
      while (rows.hasNext()) {
        var row = rows.next().asEntity();
        row.setProperty("groupName", row.getProperty("code"));
        row.setProperty("memberName", "member");
      }
    }
    session.commit();
    type.createIndex("LookupRow.groupMember", SchemaClass.INDEX_TYPE.UNIQUE,
        "groupName", "memberName");
    session.begin();
    var cache = YqlExecutionPlanCache.instance(session);
    for (var sql : List.of("SELECT FROM LookupRow WHERE label = :code",
        "SELECT FROM LookupRow WHERE groupName = :code",
        "SELECT FROM LookupRow WHERE code = :code TIMEOUT 10000")) {
      var statement = parse(sql);
      statement.createExecutionPlan(context(session, "a", 1), false).close();
      var hits = cache.getHits();
      var warm = statement.createExecutionPlan(context(session, "a", 1), false);
      assertEquals(SelectExecutionPlan.class, warm.getClass());
      assertEquals(hits + 1, cache.getHits());
      warm.close();
    }
    var statement = parse(LOOKUP);
    statement.createExecutionPlan(context(session, "a", 1), false).close();
    var hits = cache.getHits();
    var profile = statement.createExecutionPlan(context(session, "a", 1), true);
    assertEquals(SelectExecutionPlan.class, profile.getClass());
    assertEquals(hits, cache.getHits());
    profile.close();
    session.rollback();
  }

  @Test
  public void publicationRejectsRewiredStepsAndDescriptorsWithDifferentPredicates() {
    session.begin();
    var statement = parse("SELECT FROM LookupRow WHERE code = :code");
    var context = context(session, "a", 1);
    var cold = unpublishedPlan(statement, context);
    var scan = (FetchFromIndexStep) cold.steps.getFirst();
    var original = scan.getDesc();
    var and = (SQLAndBlock) original.getKeyCondition();
    var condition = (SQLBinaryCondition) and.getSubBlocks().getFirst();
    var target = statement.getTarget().getItem().getIdentifier();
    assertTrue(SharedLookupPlan.prepare(cold, target, "code", condition, null) != null);
    scan.next = null;
    assertNull(SharedLookupPlan.prepare(cold, target, "code", condition, null));
    scan.next = cold.steps.get(1);
    cold.steps.get(1).setPrevious(null);
    assertNull(SharedLookupPlan.prepare(cold, target, "code", condition, null));
    cold.steps.get(1).setPrevious(scan);
    scan.setProfilingEnabled(true);
    assertNull(SharedLookupPlan.prepare(cold, target, "code", condition, null));
    scan.setProfilingEnabled(false);

    for (var key : Arrays.asList(null, condition, new SQLAndBlock(-1))) {
      scan.desc = new IndexSearchDescriptor(original.getIndex(), key, null,
          original.getRemainingCondition());
      assertNull(SharedLookupPlan.prepare(cold, target, "code", condition, null));
    }
    scan.desc = new IndexSearchDescriptor(original.getIndex(), and, condition,
        original.getRemainingCondition());
    assertNull(SharedLookupPlan.prepare(cold, target, "code", condition, null));
    for (var residual : Arrays.asList(null, and, new SQLOrBlock(-1))) {
      scan.desc = new IndexSearchDescriptor(original.getIndex(), and, null, residual);
      assertNull(SharedLookupPlan.prepare(cold, target, "code", condition, null));
    }
    scan.desc = original;
    assertNull(SharedLookupPlan.prepare(cold, new SQLIdentifier("V"), "code", condition, null));
    cold.close();
    session.rollback();
  }

  @Test
  public void admissionRejectsPlanAndDescriptorSubclassesBeforeReadingThem() {
    var target = new SQLIdentifier("LookupRow");
    var context = context(session, "a", 1);
    var planSubclass = new SelectExecutionPlan(context) {
      @Override
      public List<ExecutionStep> getSteps() {
        throw new AssertionError("Admission must check the plan class before reading steps");
      }
    };
    assertNull(SharedLookupPlan.prepare(planSubclass, target, "code", null, null));

    session.begin();
    var statement = parse("SELECT FROM LookupRow WHERE code = :code");
    var cold = unpublishedPlan(statement, context);
    var scan = (FetchFromIndexStep) cold.steps.getFirst();
    target = statement.getTarget().getItem().getIdentifier();
    var equality = scanEquality(scan);
    var original = scan.getDesc();
    scan.desc = new IndexSearchDescriptor(original.getIndex()) {
      @Override
      public Index getIndex() {
        throw new AssertionError("Admission must check the descriptor class before reading it");
      }
    };
    assertNull(SharedLookupPlan.prepare(cold, target, "code", equality, null));
    cold.close();
    session.rollback();
  }

  @Test
  public void plannedScanOperandWithAnExtraChildPublishesAnOrdinaryCopy() throws Exception {
    session.begin();
    var sql = "SELECT FROM LookupRow WHERE code = :code";
    var statement = parse(sql);
    var cold = unpublishedPlan(statement, context(session, "a", 1));
    var equality = scanEquality((FetchFromIndexStep) cold.steps.getFirst());
    var source = SQLSelectStatement.copyLookupEquality(equality);
    var planned = equality.getLeft().getMathExpression();
    planned.setChildExpressions(List.of(new SQLBaseExpression(-1)));
    assertEquals(source, equality);
    assertNull(
        SharedLookupPlan.prepare(cold, statement.getTarget().getItem().getIdentifier(),
            "code", source, null));

    var constructor = SQLSelectStatement.LookupPublishingPlanner.class
        .getDeclaredConstructor(SQLSelectStatement.class);
    constructor.setAccessible(true);
    SelectExecutionPlanner publisher = constructor.newInstance(statement);
    var cache = YqlExecutionPlanCache.instance(session);
    publisher.publishPlan(sql, cold, session, cache.getGeneration(), null);
    assertTrue(cache.contains(sql));
    var hits = cache.getHits();
    var warm = statement.createExecutionPlan(context(session, "a", 1), false);
    assertEquals(SelectExecutionPlan.class, warm.getClass());
    assertEquals(hits + 1, cache.getHits());
    try (var rows = new LocalResultSet(session, warm)) {
      assertEquals(List.of("a"), read(rows));
    }
    cold.close();
    session.rollback();
  }

  @Test
  public void plannedLimitIsNotItsSource() throws Exception {
    var impostor = new SQLLimit(-1) {
      @Override
      public boolean equals(Object other) {
        return true;
      }

      @Override
      public int getValue(com.jetbrains.youtrackdb.internal.core.command.CommandContext ctx) {
        return 0;
      }

      @Override
      public SQLLimit copy() {
        return this;
      }
    };
    alteredPlanUsesCopy(4, "limit", impostor, List.of());
  }

  @Test
  public void plannedLimitChildIsNotItsSource() throws Exception {
    var altered = parse("SELECT FROM LookupRow WHERE code = :code LIMIT 0").getLimit();
    alteredPlanUsesCopy(4, "limit", altered, List.of());
  }

  @Test
  public void classStepIdentifierIsNotItsCachedName() throws Exception {
    alteredPlanUsesCopy(3, "identifier", new SQLIdentifier("OUser"), List.of());
  }

  private void alteredPlanUsesCopy(int step, String name, Object value, List<String> expected)
      throws Exception {
    session.begin();
    var sql = "SELECT FROM LookupRow WHERE code = :code LIMIT 1";
    var statement = parse(sql);
    var cold = unpublishedPlan(statement, context(session, "a", 1));
    var owner = cold.steps.get(step);
    var field = owner.getClass().getDeclaredField(name);
    field.setAccessible(true);
    field.set(owner, value);
    var cache = YqlExecutionPlanCache.instance(session);
    var constructor = SQLSelectStatement.LookupPublishingPlanner.class
        .getDeclaredConstructor(SQLSelectStatement.class);
    constructor.setAccessible(true);
    SelectExecutionPlanner publisher = constructor.newInstance(statement);
    publisher.publishPlan(sql, cold, session, cache.getGeneration(), null);
    var hits = cache.getHits();
    var warm = statement.createExecutionPlan(context(session, "a", 1), false);
    assertEquals(SelectExecutionPlan.class, warm.getClass());
    assertEquals(hits + 1, cache.getHits());
    try (var copyRows = new LocalResultSet(session, cold.copy(context(session, "a", 1)));
        var warmRows = new LocalResultSet(session, warm)) {
      var copied = read(copyRows);
      assertEquals(expected, copied);
      assertEquals(copied, read(warmRows));
    }
    cold.close();
    session.rollback();
  }

  @Test
  public void quotedNamesDoubleEqualsAndIntegerAndLongLimitsShare() {
    for (var suffix : List.of("= :code LIMIT 1", "== :code LIMIT 1L")) {
      var sql = "SELECT FROM `LookupRow` WHERE `code` " + suffix;
      var statement = parse(sql);
      session.begin();
      for (int i = 0; i < 2; i++) {
        var plan = statement.createExecutionPlan(context(session, "a", 1), false);
        if (i == 1) {
          assertEquals(sql, SharedLookupPlan.class, plan.getClass());
        }
        try (var rows = new LocalResultSet(session, plan)) {
          assertEquals(List.of("a"), read(rows));
        }
      }
      session.rollback();
    }
  }

  @Test
  public void aSubclassOfTheStringIndexDefinitionUsesTheCopyRoute() throws Exception {
    session.begin();
    var sql = "SELECT FROM LookupRow WHERE code = :code";
    var statement = parse(sql);
    var cold = unpublishedPlan(statement, context(session, "a", 1));
    var scan = (FetchFromIndexStep) cold.steps.getFirst();
    var original = scan.getDesc();
    var index = mock(Index.class, AdditionalAnswers.delegatesTo(original.getIndex()));
    var definition = new PropertyIndexDefinition("LookupRow", "code", PropertyTypeInternal.STRING) {
    };
    assertEquals(original.getIndex().getDefinition().getProperties(), definition.getProperties());
    doReturn(definition).when(index).getDefinition();
    scan.desc = new IndexSearchDescriptor(index, original.getKeyCondition(), null,
        original.getRemainingCondition());

    var constructor = SQLSelectStatement.LookupPublishingPlanner.class
        .getDeclaredConstructor(SQLSelectStatement.class);
    constructor.setAccessible(true);
    SelectExecutionPlanner publisher = constructor.newInstance(statement);
    var cache = YqlExecutionPlanCache.instance(session);
    publisher.publishPlan(sql, cold, session, cache.getGeneration(), null);
    var hits = cache.getHits();
    var warm = statement.createExecutionPlan(context(session, "a", 1), false);
    assertEquals(SelectExecutionPlan.class, warm.getClass());
    assertEquals(hits + 1, cache.getHits());
    try (var rows = new LocalResultSet(session, warm)) {
      assertEquals(List.of("a"), read(rows));
    }
    cold.close();
    session.rollback();
  }

  @Test
  public void plannerExposesNoBinderAndItsLookupPublisherCannotBeConstructedExternally()
      throws NoSuchMethodException {
    var putLookup = YqlExecutionPlanCache.class.getDeclaredMethod("putLookup",
        SQLSelectStatement.LookupPublishingPlanner.class, String.class,
        ExecutionPlan.class,
        DatabaseSessionEmbedded.class, long.class, ResolvedOrderByNullsPlacement.class,
        Function.class);
    assertTrue(Modifier.isFinal(putLookup.getModifiers()));
    for (var method : SelectExecutionPlanner.class.getDeclaredMethods()) {
      assertFalse(Function.class.isAssignableFrom(method.getReturnType())
          && (Modifier.isPublic(method.getModifiers())
              || Modifier.isProtected(method.getModifiers())));
    }
    var publisher = SQLSelectStatement.LookupPublishingPlanner.class;
    assertTrue(Modifier.isFinal(publisher.getModifiers()));
    for (var constructor : publisher.getDeclaredConstructors()) {
      assertTrue(Modifier.isPrivate(constructor.getModifiers()));
    }
    var ordinary = new SelectExecutionPlanner(parse(LOOKUP));
    assertThrows(IllegalStateException.class,
        () -> ordinary.publishLookupPlan(LOOKUP, null, session, 0, null, null, null, null, null));
  }

  @Test
  public void unexpectedFieldsRequireReviewOfTheSharedPlanAndEveryAdmittedNode() {
    // Guard template plans, steps, descriptors and expressions.
    // Guard statement nodes and the index definition that admission reads.
    // The index handle, schema class and schema property are already shared by all sessions.
    // Publication does not create them, and both routes read them the same way.
    fields(PropertyIndexDefinition.class, "className field keyType");
    fields(AbstractIndexDefinition.class, "collate nullValuesIgnored");
    fields(IndexDefinition.class);
    fields(IndexCallback.class);
    fields(SharedLookupPlan.class, "template target genericStatementSource");
    fields(SharedLookupPlan.SharedFilterStep.class);
    fields(SelectExecutionPlan.class,
        "location ctx steps lastStep statement genericStatement orderReport");
    fields(SelectExecutionPlan.OrderReport.class, "fullOrderCovered ridOrderWithinEqualKeys");
    fields(SelectExecutionPlanner.class,
        "COMBINATION_FUNCTIONS TRANSLATOR_ALIAS_PREFIX info orderRequestMode requestRidTieBreak statement");
    fields(SQLSelectStatement.LookupPublishingPlanner.class, "select");
    fields(SQLStatement.class, "originalStatement CUSTOM_STRICT_SQL");
    fields(SQLSelectStatement.class,
        "target projection whereClause groupBy orderBy unwind skip limit fetchPlan letClause timeout parallel noCache");
    fields(SQLFromClause.class, "item");
    fields(SQLFromItem.class,
        "rids inputParams metadata statement inputParam identifier functionCall modifier");
    fields(SQLNotBlock.class, "sub negate");
    fields(InternalExecutionPlan.class, "JAVA_TYPE");
    fields(ExecutionStepInternal.class);
    fields(ExecutionStep.class);
    fields(AbstractExecutionStep.class, "ctx prev next profilingEnabled alreadyClosed");
    fields(FetchFromIndexStep.class, "desc orderAsc beforeRangeLookup nullsFirst");
    fields(FetchFromIndexStep.SharedEqualityStep.class, "operand");
    fields(IndexSearchDescriptor.class,
        "index keyCondition additionalRangeCondition remainingCondition");
    fields(GetValueFromIndexEntryStep.class, "filterCollectionIds");
    fields(FilterStep.class, "timeoutMillis whereClause");
    fields(FilterByClassStep.class, "identifier className");
    fields(LimitExecutionStep.class, "limit negativeIsUnbounded $assertionsDisabled");
    fields(SimpleNode.class,
        "PARAMETER_PLACEHOLDER parent children id value parser firstToken lastToken");
    fields(Node.class);
    fields(SQLBooleanExpression.class, "TRUE FALSE");
    fields(SQLBinaryCompareOperator.class);
    fields(SQLWhereClause.class, "baseExpression flattened $assertionsDisabled");
    fields(SQLOrBlock.class, "subBlocks");
    fields(SQLAndBlock.class, "subBlocks");
    fields(SQLBinaryCondition.class, "left operator right");
    fields(SQLEqualsOperator.class, "INSTANCE doubleEquals");
    fields(SQLExpression.class,
        "singleQuotes doubleQuotes isNull rid mathExpression arrayConcatExpression json booleanExpression booleanValue literalValue");
    fields(SQLMathExpression.class, "NULL_VALUE childExpressions operators");
    fields(SQLBaseExpression.class, "number identifier inputParam string modifier");
    fields(SQLBaseIdentifier.class, "levelZero suffix");
    fields(SQLSuffixIdentifier.class,
        "identifier recordAttribute star getPropertyFirstEligibility");
    fields(SQLIdentifier.class, "value quoted internalAlias");
    fields(SQLLimit.class, "num inputParam");
    fields(SQLNumber.class);
    fields(SQLInteger.class, "value");
    fields(SQLInputParameter.class, "dateFormatString");
    fields(SQLNamedParameter.class, "paramNumber paramName");
    fields(SQLPositionalParameter.class, "paramNumber");
  }

  private static void fields(Class<?> type, String... expected) {
    var expectedNames = expected.length == 0 ? List.of() : Arrays.stream(expected[0].split(" "))
        .sorted().toList();
    var actual = Arrays.stream(type.getDeclaredFields()).map(Field::getName).sorted().toList();
    assertEquals(type.getSimpleName(), expectedNames, actual);
  }

  private static SelectExecutionPlan unpublishedPlan(SQLSelectStatement statement,
      BasicCommandContext context) {
    return (SelectExecutionPlan) new SelectExecutionPlanner(statement)
        .createExecutionPlan(context, false, false);
  }

  private SQLSelectStatement parse(String sql) {
    return (SQLSelectStatement) SQLEngine.parse(sql, session);
  }

  private static BasicCommandContext context(DatabaseSessionEmbedded session, String code, int n) {
    var context = new BasicCommandContext();
    context.setDatabaseSession(session);
    context.setInputParameters(Map.of("code", code, "n", n));
    return context;
  }

  private record RowObservation(RID identity, boolean entity, String code, Integer number) {
  }

  private static List<RowObservation> observe(ResultSet rows) {
    return rows.toList().stream().map(row -> new RowObservation(row.getIdentity(), row.isEntity(),
        row.getProperty("code"), row.getProperty("number"))).toList();
  }

  private static List<String> read(ResultSet rows) {
    return rows.toList().stream().map(row -> row.<String>getProperty("code")).toList();
  }
}
