package com.jetbrains.youtrackdb.internal.core.sql.executor.match;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.DbTestBase;
import com.jetbrains.youtrackdb.internal.GlobalConfigurationScope;
import com.jetbrains.youtrackdb.internal.core.command.BasicCommandContext;
import com.jetbrains.youtrackdb.internal.core.command.CommandContext;
import com.jetbrains.youtrackdb.internal.core.sql.ResolvedOrderByNullsPlacement;
import com.jetbrains.youtrackdb.internal.core.sql.SQLEngine;
import com.jetbrains.youtrackdb.internal.core.sql.executor.AbstractExecutionStep;
import com.jetbrains.youtrackdb.internal.core.sql.executor.EmptyStep;
import com.jetbrains.youtrackdb.internal.core.sql.executor.ResultInternal;
import com.jetbrains.youtrackdb.internal.core.sql.executor.resultset.ExecutionStream;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLMatchStatement;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLOrderByItem;
import java.util.List;
import org.junit.Test;

/**
 * A MATCH node with both {@code class:} and a literal {@code rid:} must treat them as a
 * conjunction. A RID from an unrelated class yields no rows; a RID from a subclass still matches a
 * superclass alias.
 */
public class MatchClassLiteralRidTest extends DbTestBase {

  /**
   * Issue example: source RID belongs to {@code Other}, alias demands
   * {@code StartPerson}. Before the fix the RID-only fetch dropped the class and
   * the outgoing edge still returned destinations.
   */
  @Test
  public void literalRidOutsideAliasClassReturnsNoRows() {
    session.execute("CREATE class StartPerson extends V").close();
    session.execute("CREATE class Other extends V").close();
    session.execute("CREATE class Knows extends E").close();

    session.begin();
    var other = session.newVertex("Other");
    other.setProperty("name", "src");
    var target = session.newVertex("Other");
    target.setProperty("name", "dst");
    session.commit();
    var otherRid = other.getIdentity();
    var targetRid = target.getIdentity();

    session.begin();
    session.execute("CREATE EDGE Knows FROM " + otherRid + " TO " + targetRid).close();
    session.commit();

    session.begin();
    try (var wrong =
        session.query(
            "MATCH {class: StartPerson, rid: " + otherRid + ", as: s}"
                + ".out('Knows'){as: t} RETURN t")) {
      assertFalse(
          "a RID from an unrelated class must not satisfy a class-constrained alias",
          wrong.hasNext());
    }
    try (var right =
        session.query(
            "MATCH {class: Other, rid: " + otherRid + ", as: s}"
                + ".out('Knows'){as: t} RETURN t")) {
      assertEquals(
          "the same RID under its own class must still traverse",
          1,
          right.stream().count());
    }
    session.commit();
  }

  /**
   * Polymorphic {@code class:} includes subclasses: a subclass RID under a
   * superclass alias remains a match.
   */
  @Test
  public void literalRidOfSubclassMatchesSuperclassAlias() {
    session.execute("CREATE class RidPolyBase extends V").close();
    session.execute("CREATE class RidPolySub extends RidPolyBase").close();

    session.begin();
    var sub = session.newVertex("RidPolySub");
    sub.setProperty("name", "sub");
    session.commit();
    var subRid = sub.getIdentity();

    session.begin();
    try (var result =
        session.query(
            "MATCH {class: RidPolyBase, rid: " + subRid + ", as: a} RETURN a")) {
      assertEquals(
          "a subclass RID must satisfy a superclass alias",
          1,
          result.stream().count());
    }
    session.commit();
  }

  /**
   * Same conjunction on the index-ordered single-source path: wrong-class
   * {@code rid:} yields no rows; correct-class {@code rid:} still uses the
   * index-ordered step.
   */
  @Test
  public void literalRidOutsideClassEmptyOnIndexOrderedPath() {
    session.execute("CREATE class IoPerson extends V").close();
    session.execute("CREATE class IoWrong extends V").close();
    session.execute("CREATE class IoMessage extends V").close();
    session.execute("CREATE property IoMessage.ts LONG").close();
    session.execute("CREATE index IoMessage_ts on IoMessage (ts) NOTUNIQUE").close();
    session.execute("CREATE class IoCreated extends E").close();

    session.begin();
    var person = session.newVertex("IoPerson");
    person.setProperty("name", "p");
    var wrong = session.newVertex("IoWrong");
    wrong.setProperty("name", "w");
    for (var i = 0; i < 20; i++) {
      var msg = session.newVertex("IoMessage");
      msg.setProperty("ts", (long) i);
      session.newEdge(wrong, msg, "IoCreated");
      session.newEdge(person, msg, "IoCreated");
    }
    session.commit();
    var wrongRid = wrong.getIdentity();
    var personRid = person.getIdentity();

    try (var cfg =
        GlobalConfigurationScope.set(GlobalConfiguration.QUERY_INDEX_ORDERED_MIN_LINKBAG, 1)) {
      session.begin();
      try (var empty =
          session.query(
              "MATCH {class: IoPerson, rid: " + wrongRid + ", as: p}"
                  + ".out('IoCreated'){class: IoMessage, as: m} "
                  + "RETURN m.ts as ts ORDER BY ts ASC LIMIT 5")) {
        assertFalse(
            "index-ordered single-source must not load a LinkBag for a wrong-class rid",
            empty.hasNext());
      }
      try (var ok =
          session.query(
              "MATCH {class: IoPerson, rid: " + personRid + ", as: p}"
                  + ".out('IoCreated'){class: IoMessage, as: m} "
                  + "RETURN m.ts as ts ORDER BY ts ASC LIMIT 5")) {
        var plan = ok.getExecutionPlan().prettyPrint(0, 2);
        assertTrue(
            "correct-class rid: must still use INDEX ORDERED MATCH, plan was:\n" + plan,
            plan.contains("INDEX ORDERED MATCH"));
        assertEquals(5, ok.stream().count());
      }
      session.commit();
    }
  }

  /**
   * An isolated node (no edges) with class+rid outside the alias class must chain an
   * {@link EmptyStep} rather than a RID FROM. That is the planner short-circuit for the
   * single-node schedule path.
   */
  @Test
  public void isolatedWrongClassRidChainsEmptyStep() {
    session.execute("CREATE class IsoPerson extends V").close();
    session.execute("CREATE class IsoOther extends V").close();

    session.begin();
    var other = session.newVertex("IsoOther");
    other.setProperty("name", "x");
    session.commit();
    var otherRid = other.getIdentity();

    session.begin();
    var ctx = new BasicCommandContext(session);
    var plan = ((SQLMatchStatement) SQLEngine.parse(
        "MATCH {class: IsoPerson, rid: " + otherRid + ", as: a} RETURN a", session))
        .createExecutionPlanNoCache(ctx, false);
    try {
      assertTrue(
          "wrong-class isolated rid must plan EmptyStep, was:\n" + plan.prettyPrint(0, 2),
          plan.getSteps().stream().anyMatch(step -> step instanceof EmptyStep
              || step.getSubSteps().stream().anyMatch(EmptyStep.class::isInstance)));
      var stream = plan.start();
      try {
        assertFalse(stream.hasNext(ctx));
      } finally {
        stream.close(ctx);
      }
    } finally {
      plan.close();
    }
    session.commit();
  }

  /**
   * Membership helpers are the shared class+rid gate. Null class means no constraint; a null
   * RID or null session must refuse membership so callers cannot treat uncertainty as a match.
   */
  @Test
  public void membershipHelpersRefuseNullRidOrSession() {
    session.execute("CREATE class MembPerson extends V").close();
    session.execute("CREATE class MembOther extends V").close();
    session.begin();
    var person = session.newVertex("MembPerson");
    var other = session.newVertex("MembOther");
    session.commit();

    session.begin();
    var personRid = person.getIdentity();
    var otherRid = other.getIdentity();
    assertTrue(MatchEdgeTraverser.ridBelongsToClass(personRid, null, session));
    assertTrue(MatchEdgeTraverser.collectionBelongsToClass(
        personRid.getCollectionId(), null, session));
    assertFalse(MatchEdgeTraverser.ridBelongsToClass(null, "MembPerson", session));
    assertFalse(MatchEdgeTraverser.ridBelongsToClass(personRid, "MembPerson", null));
    assertFalse(MatchEdgeTraverser.collectionBelongsToClass(
        personRid.getCollectionId(), "MembPerson", null));
    assertTrue(MatchEdgeTraverser.ridBelongsToClass(personRid, "MembPerson", session));
    assertFalse(MatchEdgeTraverser.ridBelongsToClass(otherRid, "MembPerson", session));
    session.commit();
  }

  /**
   * Index-ordered single-source must refuse a stray upstream RID whose collection is outside
   * the declared source class, without loading its LinkBag. The planner EmptyStep normally
   * prevents this shape; the step still guards the boundary when upstream is injected.
   */
  @Test
  public void indexOrderedRefusesWrongClassSingleSource() {
    session.execute("CREATE class IoGuardPerson extends V").close();
    session.execute("CREATE class IoGuardWrong extends V").close();
    session.execute("CREATE class IoGuardMessage extends V").close();
    session.execute("CREATE property IoGuardMessage.ts LONG").close();
    session.execute("CREATE index IoGuardMessage_ts on IoGuardMessage (ts) NOTUNIQUE").close();
    session.execute("CREATE class IoGuardCreated extends E").close();

    session.begin();
    var person = session.newVertex("IoGuardPerson");
    var wrong = session.newVertex("IoGuardWrong");
    for (var i = 0; i < 8; i++) {
      var msg = session.newVertex("IoGuardMessage");
      msg.setProperty("ts", (long) i);
      session.newEdge(person, msg, "IoGuardCreated");
      session.newEdge(wrong, msg, "IoGuardCreated");
    }
    session.commit();

    try (var cfg =
        GlobalConfigurationScope.set(GlobalConfiguration.QUERY_INDEX_ORDERED_MIN_LINKBAG, 1)) {
      session.begin();
      var ctx = new BasicCommandContext(session);
      var comparison = new SQLOrderByItem();
      comparison.setRecordAttr("ts");
      comparison.setType(SQLOrderByItem.ASC);
      var index = session.getMetadata().getImmutableSchemaSnapshot()
          .getClassInternal("IoGuardMessage").getIndexesInternal().iterator().next();
      // Explicit sourceClassName: the guard under test. A planner-built step may omit it
      // when admission does not need the class for cost, which would skip the refuse path.
      var step = new IndexOrderedEdgeStep(
          ctx, "p", "m", "IoGuardCreated", "out_IoGuardCreated", index, true, comparison,
          ResolvedOrderByNullsPlacement.SHIPPED, null, null, null, null, "IoGuardPerson",
          null, "IoGuardMessage", false, 0, false, false);

      var wrongRow = new ResultInternal(session);
      wrongRow.setProperty("p", wrong);
      step.setPrevious(new AbstractExecutionStep(ctx, false) {
        @Override
        public ExecutionStream internalStart(CommandContext context) {
          return ExecutionStream.resultIterator(List.of(wrongRow).iterator());
        }

        @Override
        public AbstractExecutionStep copy(CommandContext context) {
          throw new UnsupportedOperationException("test upstream is execution-local");
        }
      });

      var stream = step.internalStart(ctx);
      try {
        assertFalse(
            "wrong-class single source must not produce index-ordered targets",
            stream.hasNext(ctx));
        assertEquals(
            Boolean.FALSE,
            ctx.getSystemVariable(CommandContext.VAR_INDEX_ORDERED_PRE_SORTED));
      } finally {
        stream.close(ctx);
      }
      session.commit();
    }
  }

  /**
   * Multi-source index-ordered startup drops out-of-class upstream rows. When every source
   * fails membership, the step returns empty rather than loading any LinkBag.
   */
  @Test
  public void indexOrderedDropsWrongClassAmongMultipleSources() {
    session.execute("CREATE class IoMultiPerson extends V").close();
    session.execute("CREATE class IoMultiWrong extends V").close();
    session.execute("CREATE class IoMultiMessage extends V").close();
    session.execute("CREATE property IoMultiMessage.ts LONG").close();
    session.execute("CREATE index IoMultiMessage_ts on IoMultiMessage (ts) NOTUNIQUE").close();
    session.execute("CREATE class IoMultiCreated extends E").close();

    session.begin();
    var person = session.newVertex("IoMultiPerson");
    var wrong1 = session.newVertex("IoMultiWrong");
    var wrong2 = session.newVertex("IoMultiWrong");
    for (var i = 0; i < 8; i++) {
      var msg = session.newVertex("IoMultiMessage");
      msg.setProperty("ts", (long) i);
      session.newEdge(person, msg, "IoMultiCreated");
      session.newEdge(wrong1, msg, "IoMultiCreated");
    }
    session.commit();

    try (var cfg =
        GlobalConfigurationScope.set(GlobalConfiguration.QUERY_INDEX_ORDERED_MIN_LINKBAG, 1)) {
      session.begin();
      var ctx = new BasicCommandContext(session);
      var comparison = new SQLOrderByItem();
      comparison.setRecordAttr("ts");
      comparison.setType(SQLOrderByItem.ASC);
      var index = session.getMetadata().getImmutableSchemaSnapshot()
          .getClassInternal("IoMultiMessage").getIndexesInternal().iterator().next();
      var guarded = new IndexOrderedEdgeStep(
          ctx, "p", "m", "IoMultiCreated", "out_IoMultiCreated", index, true, comparison,
          ResolvedOrderByNullsPlacement.SHIPPED, null, null, null, null, "IoMultiPerson",
          null, "IoMultiMessage", false, 0, false, false);
      var wrongA = new ResultInternal(session);
      wrongA.setProperty("p", wrong1);
      var wrongB = new ResultInternal(session);
      wrongB.setProperty("p", wrong2);
      guarded.setPrevious(new AbstractExecutionStep(ctx, false) {
        @Override
        public ExecutionStream internalStart(CommandContext context) {
          return ExecutionStream.resultIterator(List.of(wrongA, wrongB).iterator());
        }

        @Override
        public AbstractExecutionStep copy(CommandContext context) {
          throw new UnsupportedOperationException("test upstream is execution-local");
        }
      });

      var emptyStream = guarded.internalStart(ctx);
      try {
        assertFalse(
            "all-wrong multi-source must not load any LinkBag",
            emptyStream.hasNext(ctx));
        assertEquals(
            Boolean.FALSE,
            ctx.getSystemVariable(CommandContext.VAR_INDEX_ORDERED_PRE_SORTED));
      } finally {
        emptyStream.close(ctx);
      }

      // Mixed upstream: keep the in-class source, drop the out-of-class one.
      var mixed = new IndexOrderedEdgeStep(
          ctx, "p", "m", "IoMultiCreated", "out_IoMultiCreated", index, true, comparison,
          ResolvedOrderByNullsPlacement.SHIPPED, null, null, null, null, "IoMultiPerson",
          null, "IoMultiMessage", false, 0, false, false);
      var okRow = new ResultInternal(session);
      okRow.setProperty("p", person);
      var badRow = new ResultInternal(session);
      badRow.setProperty("p", wrong1);
      mixed.setPrevious(new AbstractExecutionStep(ctx, false) {
        @Override
        public ExecutionStream internalStart(CommandContext context) {
          return ExecutionStream.resultIterator(List.of(okRow, badRow).iterator());
        }

        @Override
        public AbstractExecutionStep copy(CommandContext context) {
          throw new UnsupportedOperationException("test upstream is execution-local");
        }
      });
      var mixedStream = mixed.internalStart(ctx);
      try {
        assertTrue(
            "in-class source among mixed upstream must still produce targets",
            mixedStream.hasNext(ctx));
        assertEquals(
            IndexOrderedEdgeStep.RuntimePath.LOAD_UNSORTED_MULTI,
            mixed.getChosenRuntimePath());
      } finally {
        mixedStream.close(ctx);
      }
      session.commit();
    }
  }
}
