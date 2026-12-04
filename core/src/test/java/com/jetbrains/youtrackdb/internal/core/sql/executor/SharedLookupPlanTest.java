package com.jetbrains.youtrackdb.internal.core.sql.executor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.BaseMemoryInternalDatabase;
import com.jetbrains.youtrackdb.internal.SequentialTest;
import com.jetbrains.youtrackdb.internal.core.command.BasicCommandContext;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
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
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.junit.Before;
import org.junit.Test;
import org.junit.experimental.categories.Category;
import org.mockito.AdditionalAnswers;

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
      var cold = (SelectExecutionPlan) statement.createExecutionPlan(
          context(session, value, 1), false);
      var scan = (FetchFromIndexStep) cold.steps.getFirst();
      var definition = scan.getDesc().getIndex().getDefinition();
      assertEquals(PropertyIndexDefinition.class, definition.getClass());
      assertEquals(property.equals("code") ? "default" : "ci", definition.getCollate().getName());
      cold.close();

      var warm = statement.createExecutionPlan(context(session, value, 1), false);
      assertEquals(SharedLookupPlan.class, warm.getClass());
      try (var rows = new LocalResultSet(session, warm)) {
        assertEquals(List.of("a"), read(rows));
      }
    }
    session.rollback();
  }

  @Test
  public void alternatingParametersAndLimitsAgreeWithOrdinaryCacheCopies() {
    session.begin();
    var statement = parse(LOOKUP);
    var cache = YqlExecutionPlanCache.instance(session);
    var cold = statement.createExecutionPlan(context(session, "a", 1), false);
    assertEquals(SelectExecutionPlan.class, cold.getClass());
    for (var code : List.of("a", "b", "missing")) {
      for (var limit : List.of(0, 1)) {
        var hits = cache.getHits();
        var shared = statement.createExecutionPlan(context(session, code, limit), false);
        assertEquals(SharedLookupPlan.class, shared.getClass());
        assertEquals(hits + 1, cache.getHits());
        var ordinary = cold.copy(context(session, code, limit));
        assertEquals(SelectExecutionPlan.class, ordinary.getClass());
        try (var actual = new LocalResultSet(session, shared);
            var expected = new LocalResultSet(session, ordinary)) {
          assertEquals(observe(expected), observe(actual));
        }
      }
    }
    cold.close();
    session.rollback();
  }

  @Test
  public void inspectionAndCloseDoNotAffectAnotherRunOrSurvivingCursorAfterInvalidation()
      throws ReflectiveOperationException {
    session.begin();
    var statement = parse(LOOKUP);
    var cache = YqlExecutionPlanCache.instance(session);
    var cold = statement.createExecutionPlan(context(session, "a", 1), false);
    try (var a = new LocalResultSet(session,
        statement.createExecutionPlan(context(session, "a", 1), false));
        var b = new LocalResultSet(session,
            statement.createExecutionPlan(context(session, "b", 1), false))) {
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
    var field = SharedLookupPlan.class.getDeclaredField("template");
    field.setAccessible(true);
    return field.get(run);
  }

  @Test
  public void closingSecondCursorBeforeReadingDoesNotAffectFirstOrNextRun() {
    session.begin();
    var statement = parse(LOOKUP);
    var cold = statement.createExecutionPlan(context(session, "a", 1), false);
    try (var a = new LocalResultSet(session,
        statement.createExecutionPlan(context(session, "a", 1), false));
        var b = new LocalResultSet(session,
            statement.createExecutionPlan(context(session, "b", 1), false))) {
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
    var cold = statement.createExecutionPlan(context(session, "a", 1), false);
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
    var cold = statement.createExecutionPlan(context(session, "child", 1), false);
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
    var run = statement.createExecutionPlan(context(session, key, 1), false);
    assertEquals(SharedLookupPlan.class, run.getClass());
    var copy = cold.copy(context(session, key, 1));
    assertEquals(SelectExecutionPlan.class, copy.getClass());
    try (var actual = new LocalResultSet(session, run);
        var ordinary = new LocalResultSet(session, copy)) {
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
    statement.createExecutionPlan(context(session, "a", 1), false).close();
    session.rollback();
    var ready = new CountDownLatch(2);
    try (var workers = Executors.newFixedThreadPool(2)) {
      var first = workers.submit(() -> parallelRun(statement, ready, "a"));
      var second = workers.submit(() -> parallelRun(statement, ready, "b"));
      assertSame(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS));
      workers.shutdown();
      assertTrue("both workers terminated", workers.awaitTermination(5, TimeUnit.SECONDS));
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
