package com.jetbrains.youtrackdb.internal.core.sql.executor.match;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.DbTestBase;
import com.jetbrains.youtrackdb.internal.common.concur.TimeoutException;
import com.jetbrains.youtrackdb.internal.core.command.BasicCommandContext;
import com.jetbrains.youtrackdb.internal.core.command.CommandContext;
import com.jetbrains.youtrackdb.internal.core.config.ContextConfiguration;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.RuntimeRidStartTestFactory;
import com.jetbrains.youtrackdb.internal.core.id.ChangeableRecordId;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.query.Result;
import com.jetbrains.youtrackdb.internal.core.sql.executor.AccumulatingTimeoutStep;
import com.jetbrains.youtrackdb.internal.core.sql.executor.FetchFromRidsStep;
import com.jetbrains.youtrackdb.internal.core.sql.executor.FilterStep;
import com.jetbrains.youtrackdb.internal.core.sql.executor.resultset.ExecutionStream;
import com.jetbrains.youtrackdb.internal.core.sql.executor.resultset.ExpireResultSet;
import com.jetbrains.youtrackdb.internal.core.sql.executor.resultset.TimeoutResultSet;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLBinaryCondition;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLBooleanExpression;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLEqualsOperator;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLExpression;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLIdentifier;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLTimeout;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLWhereClause;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.junit.Test;

/** Direct tests for the runtime MATCH source, without planner or translator wiring. */
public class RuntimeRidStartStepTest extends DbTestBase {

  private BasicCommandContext context(DatabaseSessionEmbedded db, Object value) {
    var ctx = new BasicCommandContext();
    ctx.setDatabaseSession(db);
    ctx.setInputParameters(Map.of(2, value));
    return ctx;
  }

  private RuntimeRidStartStep step(CommandContext ctx, String aliasClass,
      SQLWhereClause filter, boolean profiling) {
    return new RuntimeRidStartStep(
        RuntimeRidStartTestFactory.create("start", aliasClass, 2), filter, ctx, profiling);
  }

  private Result single(RuntimeRidStartStep step, CommandContext ctx) {
    var stream = step.start(ctx);
    try {
      assertTrue(stream.hasNext(ctx));
      var row = stream.next(ctx);
      assertFalse(stream.hasNext(ctx));
      assertSame(row, ctx.getSystemVariable(CommandContext.VAR_MATCHED));
      return row;
    } finally {
      stream.close(ctx);
    }
  }

  private void empty(RuntimeRidStartStep step, CommandContext ctx) {
    var stream = step.start(ctx);
    try {
      assertFalse(stream.hasNext(ctx));
    } finally {
      stream.close(ctx);
    }
  }

  private RecordId createVertex(String className) {
    session.begin();
    var vertex = session.newVertex(className);
    session.commit();
    return new RecordId(vertex.getIdentity());
  }

  /** Absent, non-RID, and non-persistent bindings signal a broken runtime-start invariant. */
  @Test
  public void invalidBindingsAreErrors() {
    var ctx = new BasicCommandContext();
    var step = step(ctx, "Animal", null, false);
    assertThrows(IllegalStateException.class, () -> step.start(ctx));
    ctx.setInputParameters(Map.of(2, "not a RID"));
    assertThrows(IllegalStateException.class, () -> step.start(ctx));
    ctx.setInputParameters(Map.of(2, new RecordId(5, -1)));
    assertThrows(IllegalStateException.class, () -> step.start(ctx));
  }

  @Test
  public void rejectsInvalidListBeforeLoadingEvenTheFirstValidMember() {
    session.createVertexClass("Animal");
    session.createVertexClass("Other");
    var valid = createVertex("Animal");
    var wrong = createVertex("Other");
    var db = mock(DatabaseSessionEmbedded.class);
    when(db.getConfiguration()).thenReturn(new ContextConfiguration());
    var wrongLength = RuntimeRidStartTestFactory.bindList(session, "Animal", valid);
    assertNotNull(wrongLength);
    for (var value : List.of(valid, List.of(valid), List.of(valid, valid, valid),
        List.of(valid, "not a RID"), Arrays.asList(valid, null),
        List.of(valid, new RecordId(valid.getCollectionId(), -1)), List.of(valid, wrong),
        List.of(valid, valid), wrongLength)) {
      var ctx = context(db, value);
      var step = new RuntimeRidStartStep(
          RuntimeRidStartTestFactory.createList("start", "Animal", 2, 2), null, ctx, false);
      assertThrows(IllegalStateException.class, () -> step.start(ctx));
    }
    verify(db, never()).load(any(RID.class));
  }

  @Test
  public void listSnapshotDoesNotMixCoordinatesWhenTheIdentityChangesBetweenGetterCalls() {
    session.createVertexClass("Animal");
    var otherCollection = session.createClass("Dog", "Animal").getCollectionIds()[0];
    var original = createVertex("Animal");
    var hybrid = createVertex("Animal");
    var changing = spy(new ChangeableRecordId(original));
    // A split copy sees the old collection and the new position, which identify the hybrid.
    doAnswer(invocation -> {
      changing.setCollectionAndPosition(otherCollection, hybrid.getCollectionPosition());
      return original.getCollectionId();
    }).when(changing).getCollectionId();
    session.begin();
    var ctx = context(session, RuntimeRidStartTestFactory.bindList(session, "Animal", changing));
    var step = new RuntimeRidStartStep(
        RuntimeRidStartTestFactory.createList("start", "Animal", 2, 1), null, ctx, false);
    assertEquals(original, single(step, ctx).getProperty("start"));
  }

  @Test
  public void skipsDeletedMemberAndFiltersOnCurrentTransactionValues() {
    session.createVertexClass("Animal");
    var deleted = createVertex("Animal");
    var edited = createVertex("Animal");
    var blocked = createVertex("Animal");
    session.begin();
    session.loadEntity(deleted).delete();
    session.loadEntity(edited).setProperty("name", "edited");

    var condition = new SQLBinaryCondition(-1);
    condition.setLeft(new SQLExpression(new SQLIdentifier("name")));
    condition.setOperator(new SQLEqualsOperator(-1));
    var expectedName = new SQLExpression(-1);
    expectedName.setLiteralValue("edited");
    condition.setRight(expectedName);
    var filter = new SQLWhereClause(-1);
    filter.setBaseExpression(condition);
    var ctx = context(session,
        RuntimeRidStartTestFactory.bindList(session, "Animal", deleted, edited, blocked));
    var step = new RuntimeRidStartStep(
        RuntimeRidStartTestFactory.createList("start", "Animal", 2, 3), filter, ctx, false);
    assertEquals(edited, single(step, ctx).getProperty("start"));
  }

  @Test
  public void listFetchAppliesTheSameAccumulatingTimeoutAsLiteralFetch() {
    session.createVertexClass("Animal");
    var a = createVertex("Animal");
    var b = createVertex("Animal");
    session.begin();
    var binding = RuntimeRidStartTestFactory.bindList(session, "Animal", a, b);
    var db = spy(session);
    var ctx = context(db, binding);
    var descriptor = RuntimeRidStartTestFactory.createList("start", "Animal", 2, 2);
    var configuration = session.getConfiguration();
    var key = GlobalConfiguration.COMMAND_TIMEOUT;
    long previous = configuration.getValueAsLong(key);
    try {
      configuration.setValue(key, 0L);
      try (var wrappers = mockConstruction(TimeoutResultSet.class)) {
        var stream = new RuntimeRidStartStep(descriptor, null, ctx, false).start(ctx);
        assertTrue("zero timeout must not allocate a wrapper", wrappers.constructed().isEmpty());
        stream.close(ctx);
      }

      configuration.setValue(key, Long.MAX_VALUE);
      var stream = new RuntimeRidStartStep(descriptor, null, ctx, false).start(ctx);
      try {
        for (var id : List.of(a, b)) {
          assertTrue(stream.hasNext(ctx));
          assertEquals(id, stream.next(ctx).getProperty("start"));
        }
        assertFalse(stream.hasNext(ctx));
      } finally {
        stream.close(ctx);
      }

      // Wait inside the load, so elapsed time is above the threshold even on a fast machine.
      doAnswer(invocation -> {
        long begin = System.nanoTime();
        while (System.nanoTime() - begin < 3_000_000) {
          Thread.onSpinWait();
        }
        return invocation.callRealMethod();
      }).when(db).load(any(RID.class));
      configuration.setValue(key, 1L);
      var timeout = new SQLTimeout(-1);
      timeout.setVal(1L);
      var literal = new AccumulatingTimeoutStep(timeout, ctx, false);
      literal.setPrevious(new FetchFromRidsStep(List.of(a, b), ctx, false));
      var expected = expires(literal.start(ctx), ctx);
      assertEquals("Timeout expired", expected.getMessage());
      var list = new RuntimeRidStartStep(descriptor, null, ctx, false);
      configuration.setValue(key, 0L);
      var copy = (RuntimeRidStartStep) list.copy(ctx);
      assertEquals(expected.getMessage(), expires(copy.start(ctx), ctx).getMessage());
    } finally {
      configuration.setValue(key, previous);
    }
  }

  @Test
  public void filteredListFetchMatchesLiteralTimeoutRowsAndSlowLoadError() {
    session.createVertexClass("Animal");
    var a = createVertex("Animal");
    var b = createVertex("Animal");
    session.begin();
    var binding = RuntimeRidStartTestFactory.bindList(session, "Animal", a, b);
    var db = spy(session);
    var ctx = context(db, binding);
    var descriptor = RuntimeRidStartTestFactory.createList("start", "Animal", 2, 2);
    var filter = new SQLWhereClause(-1);
    filter.setBaseExpression(SQLBooleanExpression.TRUE);
    var configuration = session.getConfiguration();
    var key = GlobalConfiguration.COMMAND_TIMEOUT;
    long previous = configuration.getValueAsLong(key);
    try {
      configuration.setValue(key, 0L);
      // Neither timeout clock is reachable when its stream wrapper is not constructed.
      try (var expiry = mockConstruction(ExpireResultSet.class);
          var accumulating = mockConstruction(TimeoutResultSet.class)) {
        var stream = new RuntimeRidStartStep(descriptor, filter, ctx, false).start(ctx);
        try {
          assertTrue("zero timeout must not allocate a deadline wrapper",
              expiry.constructed().isEmpty());
          assertTrue("zero timeout must not allocate an accumulating wrapper",
              accumulating.constructed().isEmpty());
        } finally {
          stream.close(ctx);
        }
      }

      for (long budget : new long[] {0L, 60_000L, Long.MAX_VALUE}) {
        configuration.setValue(key, budget);
        var expected = timeoutRows(filteredLiteralFetch(a, b, filter, ctx, budget), ctx, false);
        if (budget != Long.MAX_VALUE) {
          assertEquals(List.of(a, b), expected);
        }
        var list = new RuntimeRidStartStep(descriptor, filter, ctx, false);
        assertEquals("filtered rows at budget " + budget, expected,
            timeoutRows(list.start(ctx), ctx, true));
      }

      // Cross the budget inside hasNext's load, not by waiting between pulls.
      long budget = 250L;
      configuration.setValue(key, budget);
      var loadEntered = new AtomicBoolean();
      doAnswer(invocation -> {
        loadEntered.set(true);
        long begin = System.nanoTime();
        while (System.nanoTime() - begin <= (budget + 2) * 1_000_000) {
          Thread.onSpinWait();
        }
        return invocation.callRealMethod();
      }).when(db).load(any(RID.class));
      var expected = expiresAfterLoad(() -> filteredLiteralFetch(a, b, filter, ctx, budget),
          ctx, loadEntered, budget);
      assertEquals("Timeout expired", expected.getMessage());
      var actual = expiresAfterLoad(
          () -> new RuntimeRidStartStep(descriptor, filter, ctx, false).start(ctx),
          ctx, loadEntered, budget);
      assertEquals(expected.getClass(), actual.getClass());
      assertEquals(expected.getMessage(), actual.getMessage());
    } finally {
      configuration.setValue(key, previous);
    }
  }

  private static ExecutionStream filteredLiteralFetch(RecordId a, RecordId b,
      SQLWhereClause filter, CommandContext ctx, long budget) {
    var where = new FilterStep(filter, ctx, budget, false);
    where.setPrevious(new FetchFromRidsStep(List.of(a, b), ctx, false, true));
    if (budget == 0) {
      return where.start(ctx);
    }
    var timeout = new SQLTimeout(-1);
    timeout.setVal(budget);
    var accumulating = new AccumulatingTimeoutStep(timeout, ctx, false);
    accumulating.setPrevious(where);
    return accumulating.start(ctx);
  }

  private static List<RID> timeoutRows(ExecutionStream stream, CommandContext ctx,
      boolean match) {
    var ids = new ArrayList<RID>();
    try {
      while (stream.hasNext(ctx)) {
        var row = stream.next(ctx);
        ids.add(match ? row.getProperty("start") : row.getIdentity());
      }
      return ids;
    } finally {
      stream.close(ctx);
    }
  }

  private static TimeoutException expires(ExecutionStream stream, CommandContext ctx) {
    try {
      assertTrue(stream.hasNext(ctx));
      return assertThrows(TimeoutException.class, () -> stream.next(ctx));
    } finally {
      stream.close(ctx);
    }
  }

  private static TimeoutException expiresAfterLoad(Supplier<ExecutionStream> start,
      CommandContext ctx, AtomicBoolean loadEntered, long budget) {
    int maxAttempts = 20;
    for (int attempt = 0; attempt < maxAttempts; attempt++) {
      loadEntered.set(false);
      long t0 = System.currentTimeMillis();
      var stream = start.get();
      try {
        boolean hasNext = stream.hasNext(ctx);
        long t1 = System.currentTimeMillis();
        if (!hasNext && !loadEntered.get()) {
          // The deadline is set at or after t0. A correct stream can expire before the load
          // only if t1 - t0 is above the budget.
          long elapsed = t1 - t0;
          assertTrue("Stream ended before its deadline: first hasNext returned false before the "
              + "load after " + elapsed + " ms with a " + budget + " ms budget", elapsed > budget);
          continue;
        }
        assertTrue(hasNext);
        return assertThrows(TimeoutException.class, () -> stream.next(ctx));
      } finally {
        stream.close(ctx);
      }
    }
    throw new AssertionError("The machine could not run the test: all " + maxAttempts
        + " attempts paused longer than the " + budget + " ms budget before the first pull.");
  }

  /** A subclass is accepted, while a different collection is rejected before any load. */
  @Test
  public void subclassAndWrongClassDoNotShareTheLoadPath() {
    session.createVertexClass("Animal");
    session.createClass("Dog", "Animal");
    session.createVertexClass("Other");
    var dog = createVertex("Dog");
    var wrong = createVertex("Other");
    session.begin();
    var ctx = context(session, dog);
    assertEquals(dog, single(step(ctx, "Animal", null, false), ctx).getProperty("start"));

    var db = mock(DatabaseSessionEmbedded.class);
    when(db.getMetadata()).thenReturn(session.getMetadata());
    var wrongCtx = context(db, wrong);
    empty(step(wrongCtx, "Animal", null, false), wrongCtx);
    verify(db, never()).load(any(RID.class));
  }

  /** Missing and deleted persistent records produce no row, and an unowned collection never loads. */
  @Test
  public void missingDeletedAndUnownedCollection() {
    session.createVertexClass("Animal");
    var rid = createVertex("Animal");
    session.begin();
    var missing = new RecordId(rid.getCollectionId(), rid.getCollectionPosition() + 100000);
    var missingCtx = context(session, missing);
    empty(step(missingCtx, "Animal", null, false), missingCtx);

    session.loadEntity(rid).delete();
    var deletedCtx = context(session, rid);
    empty(step(deletedCtx, "Animal", null, false), deletedCtx);
    session.rollback();
    session.begin();
    assertNotNull(single(step(deletedCtx, "Animal", null, false), deletedCtx));

    var unowned = session.addCollection("unowned_runtime_start");
    var db = mock(DatabaseSessionEmbedded.class);
    when(db.getMetadata()).thenReturn(session.getMetadata());
    var unownedCtx = context(db, new RecordId(unowned, 1));
    empty(step(unownedCtx, "Animal", null, false), unownedCtx);
    verify(db, never()).load(any(RID.class));
  }

  /** A deletion committed before execution returns no row through the storage read path. */
  @Test
  public void committedDeleteReturnsNoRow() {
    session.createVertexClass("Animal");
    var rid = createVertex("Animal");
    session.begin();
    session.loadEntity(rid).delete();
    session.commit();

    session.begin();
    var ctx = context(session, rid);
    empty(step(ctx, "Animal", null, false), ctx);
  }

  /** A temporary RID is a defect, whereas a committed create is readable after commit. */
  @Test
  public void pendingCreateRejectedAndCommittedCreateAccepted() {
    session.createVertexClass("Animal");
    session.begin();
    var vertex = session.newVertex("Animal");
    var temporary = context(session, vertex.getIdentity());
    assertThrows(IllegalStateException.class,
        () -> step(temporary, "Animal", null, false).start(temporary));
    session.commit();
    session.begin();
    var committed = context(session, new RecordId(vertex.getIdentity()));
    single(step(committed, "Animal", null, false), committed);
  }

  /** Remaining filters reject records and each copy keeps its own AST. */
  @Test
  public void filterAndCopyAreIndependent() {
    session.createVertexClass("Animal");
    var rid = createVertex("Animal");
    session.begin();
    var filter = new SQLWhereClause(-1);
    filter.setBaseExpression(SQLBooleanExpression.FALSE);
    var ctx = context(session, rid);
    var template = step(ctx, "Animal", filter, false);
    var copiedCtx = context(session, rid);
    var copy = (RuntimeRidStartStep) template.copy(copiedCtx);
    filter.setBaseExpression(SQLBooleanExpression.TRUE);
    empty(copy, copiedCtx);
    single(template, ctx);
    copiedCtx.setInputParameters(Map.of(2,
        new RecordId(rid.getCollectionId(), rid.getCollectionPosition() + 100000)));
    empty(copy, copiedCtx);
    single(template, ctx);
  }

  /** A data-dependent filter is evaluated for each record and copied below its container. */
  @Test
  public void predicateCopyRetainsIndependentRecordChecks() {
    session.createVertexClass("Animal");
    session.begin();
    var allowed = session.newVertex("Animal");
    allowed.setProperty("name", "allowed");
    var denied = session.newVertex("Animal");
    denied.setProperty("name", "denied");
    session.commit();
    var allowedRid = new RecordId(allowed.getIdentity());
    var deniedRid = new RecordId(denied.getIdentity());

    var condition = new SQLBinaryCondition(-1);
    condition.setLeft(new SQLExpression(new SQLIdentifier("name")));
    condition.setOperator(new SQLEqualsOperator(-1));
    var expectedName = new SQLExpression(-1);
    expectedName.setLiteralValue("allowed");
    condition.setRight(expectedName);
    var filter = new SQLWhereClause(-1);
    filter.setBaseExpression(condition);
    session.begin();
    var ctx = context(session, allowedRid);
    var template = step(ctx, "Animal", filter, false);
    assertEquals(allowedRid, single(template, ctx).getProperty("start"));
    ctx.setInputParameters(Map.of(2, deniedRid));
    empty(template, ctx);

    var copyCtx = context(session, allowedRid);
    var copy = (RuntimeRidStartStep) template.copy(copyCtx);
    var changedName = new SQLExpression(-1);
    changedName.setLiteralValue("denied");
    condition.setRight(changedName);
    ctx.setInputParameters(Map.of(2, allowedRid));
    empty(template, ctx);
    assertEquals(allowedRid, single(copy, copyCtx).getProperty("start"));
    ctx.setInputParameters(Map.of(2, deniedRid));
    assertEquals(deniedRid, single(template, ctx).getProperty("start"));
    copyCtx.setInputParameters(Map.of(2, deniedRid));
    empty(copy, copyCtx);
  }

  /** A cacheable template remains independent of the runtime RID binding. */
  @Test
  public void runtimeRidStartIsCacheable() {
    var ctx = new BasicCommandContext();
    assertTrue(step(ctx, "Animal", null, false).canBeCached());
  }

  /** EXPLAIN never prints either RID, and profiling records the full start call. */
  @Test
  public void planOutputHidesBoundValuesAndProfiles() {
    session.createVertexClass("Animal");
    var first = createVertex("Animal");
    var second = createVertex("Animal");
    session.begin();
    var ctx = context(session, first);
    var step = step(ctx, "Animal", null, true);
    var before = step.prettyPrint(0, 3);
    assertEquals(first, single(step, ctx).getProperty("start"));
    ctx.setInputParameters(Map.of(2, second));
    assertEquals(second, single(step, ctx).getProperty("start"));
    var after = step.prettyPrint(0, 3);
    for (var text : new String[] {before, after}) {
      assertTrue(text.contains("start"));
      assertTrue(text.contains("Animal"));
      assertTrue(text.contains("?"));
      assertFalse(text.contains(first.toString()));
      assertFalse(text.contains(second.toString()));
    }
    assertTrue(after.contains("μs"));
    var structured = step.toResult(session);
    for (var field : new String[] {"name", "type", "javaType", "cost", "subSteps",
        "description"}) {
      assertNotNull(structured.getProperty(field));
    }
    assertTrue(step.getCost() >= 0);
  }

  /** An edge collection is not a subclass of the vertex alias class. */
  @Test
  public void edgeCollectionDoesNotStartAVertexMatch() {
    session.createVertexClass("Animal");
    session.createEdgeClass("Rel");
    session.begin();
    var from = session.newVertex("Animal");
    var to = session.newVertex("Animal");
    var edge = session.newEdge(from, to, "Rel");
    session.commit();
    var ctx = context(session, new RecordId(edge.getIdentity()));
    empty(step(ctx, "Animal", null, false), ctx);
  }
}
