package com.jetbrains.youtrackdb.internal.core.sql.executor.match;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.api.exception.RecordNotFoundException;
import com.jetbrains.youtrackdb.internal.SequentialTest;
import com.jetbrains.youtrackdb.internal.core.command.BasicCommandContext;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.gremlin.GraphBaseTest;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraphInternal;
import com.jetbrains.youtrackdb.internal.core.id.RecordIdInternal;
import com.jetbrains.youtrackdb.internal.core.sql.executor.AbstractExecutionStep;
import com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan;
import com.jetbrains.youtrackdb.internal.core.sql.executor.resultset.ExecutionStream;
import com.jetbrains.youtrackdb.internal.core.sql.executor.resultset.FilterExecutionStream;
import com.jetbrains.youtrackdb.internal.core.sql.parser.Pattern;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLMatchExpression;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLMatchStatement;
import com.jetbrains.youtrackdb.internal.core.sql.parser.YouTrackDBSql;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.junit.Test;
import org.junit.experimental.categories.Category;

@Category(SequentialTest.class)
public class DetachedForwardBuildTest extends GraphBaseTest {

  @Test
  public void matchClassScanKeepsNativeOrderAcrossSubclassesAndPendingChanges() {
    assertClassScanOrder("SmallScan", 9, true);
    assertClassScanOrder("LargeScan", (int) MatchExecutionPlanner.THRESHOLD + 30, false);
  }

  private void assertClassScanOrder(String base, int count, boolean prefetch) {
    var sub = base + "Sub";
    var leaf = base + "Leaf";
    session.createVertexClass(base);
    session.execute("CREATE CLASS " + sub + " EXTENDS " + base).close();
    session.execute("CREATE CLASS " + leaf + " EXTENDS " + sub).close();
    var labels = List.of(base, sub, leaf);
    var seeded = new ArrayList<Vertex>();
    for (int i = 0; i < count; i++) {
      seeded.add(graph.addVertex(T.label, labels.get(i % 3), "marker", i));
    }
    graph.tx().commit();

    var tx = ((YTDBGraphInternal) graph).tx();
    tx.open();
    var db = tx.getDatabaseSession();
    var config = db.getConfiguration();
    var translator = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED;
    var original = config.getValueAsBoolean(translator);
    config.setValue(translator, false);
    try {
      for (int i = 0; i < labels.size(); i++) {
        seeded.get(i).remove();
        seeded.get(i + 3).property("marker", -10 - i);
        graph.addVertex(T.label, labels.get(i), "marker", count + i);
      }

      var expected = graph.traversal().V().hasLabel(base).toList().stream()
          .map(v -> new ScanRow(v.id().toString(), v.<Integer>value("marker"))).toList();
      var expectedMarkers = IntStream.concat(IntStream.range(6, count + 3),
          IntStream.of(-10, -11, -12)).boxed().toList();
      assertThat(expected).extracting(ScanRow::marker)
          .containsExactlyInAnyOrderElementsOf(expectedMarkers);

      try (var rows = db.query("MATCH {class:" + base + ", as:c} RETURN c")) {
        assertThat(rows.getExecutionPlan().getSteps().stream()
            .anyMatch(MatchPrefetchStep.class::isInstance)).as("prefetch for %s", base)
            .isEqualTo(prefetch);
        var actual = new ArrayList<ScanRow>();
        while (rows.hasNext()) {
          var v = rows.next().getVertex("c");
          actual.add(new ScanRow(v.getIdentity().toString(), v.getProperty("marker")));
        }
        assertThat(actual).as("scan order for %s", base).containsExactlyElementsOf(expected);
      }
    } finally {
      config.setValue(translator, original);
      tx.rollback();
    }
  }

  @Test
  public void backwardLinksSubclassesAndFiltersKeepOrderedSqlSurvivors() throws Exception {
    createClasses();
    session.execute("CREATE CLASS ParentSub EXTENDS ParentNode").close();
    session.execute("CREATE CLASS MiddleSub EXTENDS MiddleNode").close();
    session.execute("CREATE CLASS TargetSub EXTENDS TargetNode").close();
    session.execute("CREATE CLASS FirstSub EXTENDS FirstHop").close();
    session.execute("CREATE CLASS SecondSub EXTENDS SecondHop").close();
    var end = graph.addVertex(T.label, "ParentSub", "keep", true);
    var emptyEnd = graph.addVertex(T.label, "ParentNode", "keep", true);
    var middle = graph.addVertex(T.label, "MiddleSub", "present", true);
    var rejected = graph.addVertex(T.label, "MiddleNode");
    var excluded = graph.addVertex(T.label, "TargetSub");
    var survivor = graph.addVertex(T.label, "TargetNode");
    middle.addEdge("FirstSub", end);
    rejected.addEdge("FirstHop", end);
    middle.addEdge("SecondSub", excluded);
    middle.addEdge("SecondSub", excluded);
    survivor.addEdge("SecondHop", middle);
    rejected.addEdge("SecondHop", survivor);
    graph.tx().commit();

    var db = graphSession();
    assertParity(db, statement(end.id()), survivor);
    assertParity(db, statement(emptyEnd.id()), survivor, excluded);
    middle.addEdge("SecondHop", survivor);
    assertParity(db, statement(end.id()));
  }

  @Test
  public void pendingCreatesUpdatesAndDeletesOnBothHopsUseTheExecutingTransaction()
      throws Exception {
    createClasses();
    var end = graph.addVertex(T.label, "ParentNode", "keep", false);
    var middle = graph.addVertex(T.label, "MiddleNode");
    var deletedMiddle = graph.addVertex(T.label, "MiddleNode", "present", true);
    var orphanedMiddle = graph.addVertex(T.label, "MiddleNode", "present", true);
    var orphanedTarget = graph.addVertex(T.label, "TargetNode");
    orphanedMiddle.addEdge("SecondHop", orphanedTarget);
    var a = graph.addVertex(T.label, "TargetNode", "keep", false);
    var b = graph.addVertex(T.label, "TargetNode", "keep", true);
    var deleted = graph.addVertex(T.label, "TargetNode", "keep", true);
    var first = orphanedMiddle.addEdge("FirstHop", end);
    var keptFirst = middle.addEdge("FirstHop", end);
    var keptSecond = middle.addEdge("SecondHop", a);
    var second = middle.addEdge("SecondHop", b);
    middle.addEdge("SecondHop", deleted);
    deletedMiddle.addEdge("FirstHop", end);
    deletedMiddle.addEdge("SecondHop", b);
    graph.tx().commit();

    var db = graphSession();
    end.property("keep", true);
    middle.property("present", true);
    a.property("keep", true);
    deletedMiddle.remove();
    deleted.remove();
    first.remove();
    second.remove();
    keptFirst.property("marker", 1);
    keptSecond.property("marker", 2);
    assertThat(keptFirst.<Integer>value("marker")).isEqualTo(1);
    assertThat(keptSecond.<Integer>value("marker")).isEqualTo(2);
    middle.addEdge("FirstHop", end);
    var pendingTarget = graph.addVertex(T.label, "TargetNode", "keep", true);
    var pendingMiddle = graph.addVertex(T.label, "MiddleNode", "present", true);
    pendingMiddle.addEdge("FirstHop", end);
    pendingMiddle.addEdge("SecondHop", pendingTarget);
    var query = statement(end.id());
    assertParity(db, query, b, orphanedTarget);
    var newEnd = graph.addVertex(T.label, "ParentNode", "keep", true);
    pendingMiddle.addEdge("FirstHop", newEnd);
    assertParity(db, statement(newEnd.id()), a, b, orphanedTarget);
    end.remove();
    assertParity(db, query, a, b, orphanedTarget, pendingTarget);
  }

  private static List<Object> nativeExclusions(YTDBGraphInternal reader, Object end) {
    return reader.traversal().V(end).hasLabel("ParentNode").has("keep", true)
        .in("FirstHop").hasLabel("MiddleNode").has("present")
        .out("SecondHop").hasLabel("TargetNode").id().toList();
  }

  @Test
  public void deniedMiddleOrTargetDoesNotStopEitherHopBeforeAReadableSibling() throws Exception {
    createClasses();
    var fixed = graph.addVertex(T.label, "ParentNode", "keep", true);
    var firstMiddle = graph.addVertex(T.label, "MiddleNode", "present", true, "side", 1);
    var secondMiddle = graph.addVertex(T.label, "MiddleNode", "present", true, "side", 2);
    var firstTarget = graph.addVertex(T.label, "TargetNode", "side", 1);
    var secondTarget = graph.addVertex(T.label, "TargetNode", "side", 2);
    var survivor = graph.addVertex(T.label, "TargetNode", "side", 3);
    for (var middle : List.of(firstMiddle, secondMiddle)) {
      middle.addEdge("FirstHop", fixed);
      middle.addEdge("SecondHop", firstTarget);
      middle.addEdge("SecondHop", secondTarget);
    }
    graph.tx().commit();

    // Swap middle visibility in the same first-hop bag regardless of iterator order.
    for (int side : List.of(1, 2)) {
      session.activateOnCurrentThread();
      session.begin();
      setReaderPolicy("MiddleNode", "side = " + side);
      setReaderPolicy("TargetNode", "side <> " + (3 - side));
      session.commit();
      checkRestrictedBuild(fixed.id(), List.of(side == 1 ? firstTarget.id() : secondTarget.id()),
          survivor.id());
    }

    session.activateOnCurrentThread();
    session.begin();
    setReaderPolicy("MiddleNode", "true");
    setReaderPolicy("TargetNode", "true");
    setReaderPolicy("MiddleNode.present", "false");
    session.commit();
    checkRestrictedBuild(fixed.id(), List.of(), firstTarget.id(), secondTarget.id(), survivor.id());
  }

  @Test
  public void deniedTargetDoesNotStopTheSecondHopBeforeAReadableSibling() throws Exception {
    createClasses();
    var fixed = graph.addVertex(T.label, "ParentNode", "keep", true);
    var middle = graph.addVertex(T.label, "MiddleNode", "present", true);
    var first = graph.addVertex(T.label, "TargetNode", "side", 1);
    var second = graph.addVertex(T.label, "TargetNode", "side", 2);
    var survivor = graph.addVertex(T.label, "TargetNode", "side", 3);
    middle.addEdge("FirstHop", fixed);
    middle.addEdge("SecondHop", first);
    middle.addEdge("SecondHop", second);
    graph.tx().commit();

    // Use the same second-hop bag in both passes so one pass meets the denied target first.
    for (int denied : List.of(1, 2)) {
      session.activateOnCurrentThread();
      session.begin();
      setReaderPolicy("TargetNode", "side <> " + denied);
      session.commit();
      checkRestrictedBuild(fixed.id(), List.of(denied == 1 ? second.id() : first.id()),
          survivor.id());
    }
  }

  private void setReaderPolicy(String resource, String readRule) {
    var security = session.getSharedContext().getSecurity();
    var role = security.getRole(session, "reader");
    var name = "limit" + resource.replace(".", "");
    var policy = security.getSecurityPolicy(session, name);
    if (policy == null) {
      policy = security.createSecurityPolicy(session, name);
    }
    policy.setActive(true);
    policy.setReadRule(readRule);
    security.saveSecurityPolicy(session, policy);
    security.setSecurityPolicy(session, role, "database.class." + resource, policy);
  }

  private void checkRestrictedBuild(Object fixed, List<Object> excluded, Object... survivors)
      throws Exception {
    try (var reader = (YTDBGraphInternal) youTrackDB.cachedPool(databaseName, readerUser,
        readerPassword).asGraph()) {
      reader.tx().open();
      var db = reader.tx().getDatabaseSession();
      var config = db.getConfiguration();
      var translator = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED;
      var saved = config.getValueAsBoolean(translator);
      config.setValue(translator, false);
      try {
        assertThat(nativeExclusions(reader, fixed)).containsExactlyInAnyOrderElementsOf(excluded);
        var nativeSurvivors = reader.traversal().V().hasLabel("TargetNode").id().toList().stream()
            .filter(id -> !excluded.contains(id)).map(Object::toString).toList();
        assertThat(nativeSurvivors).containsExactlyInAnyOrderElementsOf(
            List.of(survivors).stream().map(Object::toString).toList());
        var ctx = context(db);
        var plan = forward(statement(fixed), ctx);
        try {
          var hash = findForward(plan);
          assertThat(drain(plan, ctx)).containsExactlyElementsOf(nativeSurvivors);
          assertThat(builtSet(hash)).containsExactlyInAnyOrderElementsOf(excluded.stream()
              .map(id -> JoinKey.ofRid((RecordIdInternal) id)).toList());
        } finally {
          plan.close();
        }
      } finally {
        config.setValue(translator, saved);
      }
    }
  }

  @Test
  public void requestedBuildAboveThresholdMatchesNativeForRestrictedReader() throws Exception {
    checkReaderMembership(false);
  }

  @Test
  public void membershipThroughCallerSessionMatchesNativeWhenEachNodeIsHidden() throws Exception {
    checkReaderMembership(true);
  }

  private void checkReaderMembership(boolean requested) throws Exception {
    createClasses();
    var fixed = graph.addVertex(T.label, "ParentNode", "keep", true, "visible", false);
    var middle = graph.addVertex(T.label, "MiddleNode", "present", true, "visible", false);
    var target = graph.addVertex(T.label, "TargetNode", "visible", false);
    var survivor = graph.addVertex(T.label, "TargetNode", "visible", true);
    middle.addEdge("FirstHop", fixed);
    middle.addEdge("SecondHop", target);
    var overflowParent = graph.addVertex(T.label, "ParentNode", "keep", true, "visible", true);
    var overflowMiddle = graph.addVertex(T.label, "MiddleNode", "present", true, "visible", true);
    var fallbackSurvivor =
        requested ? null : graph.addVertex(T.label, "TargetNode", "visible", true);
    overflowMiddle.addEdge("FirstHop", overflowParent);
    overflowMiddle.addEdge("SecondHop", survivor);
    if (!requested) {
      middle.addEdge("SecondHop", fallbackSurvivor);
      overflowMiddle.addEdge("SecondHop", target);
    }
    graph.tx().commit();
    var fixedId = fixed.id();
    var targetId = target.id();
    var survivorId = survivor.id();

    for (var hidden : List.of("none", "ParentNode", "MiddleNode", "TargetNode")) {
      session.activateOnCurrentThread();
      session.begin();
      for (var type : List.of("ParentNode", "MiddleNode", "TargetNode")) {
        setReaderPolicy(type, hidden.equals(type) ? "visible = true" : "true");
      }
      session.commit();

      try (var reader = (YTDBGraphInternal) youTrackDB.cachedPool(databaseName, readerUser,
          readerPassword).asGraph()) {
        reader.tx().open();
        var db = reader.tx().getDatabaseSession();
        var translator = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED;
        var config = db.getConfiguration();
        var original = config.getValueAsBoolean(translator);
        config.setValue(translator, false);
        try {
          var excluded = nativeExclusions(reader, fixedId);
          var nativeControl =
              requested ? List.of(targetId) : List.of(targetId, fallbackSurvivor.id());
          assertThat(excluded).as("native excluded with %s hidden", hidden)
              .containsExactlyInAnyOrderElementsOf(hidden.equals("none") ? nativeControl
                  : hidden.equals("TargetNode") && !requested ? List.of(fallbackSurvivor.id())
                      : List.of());
          var expected = reader.traversal().V().hasLabel("TargetNode").id().toList().stream()
              .filter(id -> !excluded.contains(id)).map(Object::toString).toList();
          assertThat(expected).contains(survivorId.toString());
          var context = context(db);
          if (!requested) {
            var baseline = planner(statement(fixedId)).createExecutionPlan(context, false, false);
            try {
              if (hidden.equals("ParentNode") || hidden.equals("MiddleNode")) {
                // YTDB-1987: Ordinary NOT can throw when the reader cannot see a record.
                assertThatThrownBy(() -> drain(baseline, context))
                    .isInstanceOf(RecordNotFoundException.class);
              } else {
                assertThat(drain(baseline, context)).containsExactlyElementsOf(expected);
              }
            } finally {
              baseline.close();
            }
            if (hidden.equals("MiddleNode")) {
              var limit = GlobalConfiguration.QUERY_MATCH_HASH_JOIN_THRESHOLD;
              var saved = limit.getValue();
              limit.setValue(1L);
              try {
                var overflow = forward(statement(overflowParent.id()), context);
                try {
                  var nativeExcluded = nativeExclusions(reader, overflowParent.id());
                  assertThat(nativeExcluded).containsExactlyInAnyOrder(targetId, survivorId);
                  var nativeSurvivors = reader.traversal().V().hasLabel("TargetNode").id().toList()
                      .stream().filter(id -> !nativeExcluded.contains(id))
                      .map(Object::toString).toList();
                  assertThat(nativeSurvivors).containsExactly(fallbackSurvivor.id().toString());
                  var hash = findForward(overflow);
                  assertThat(drain(overflow, context)).containsExactlyElementsOf(nativeSurvivors);
                  assertThat(builtSet(hash)).containsExactlyInAnyOrder(
                      JoinKey.ofRid((RecordIdInternal) targetId),
                      JoinKey.ofRid((RecordIdInternal) survivorId));
                } finally {
                  overflow.close();
                }
              } finally {
                limit.setValue(saved);
              }
            }
            continue;
          }
          if (hidden.equals("ParentNode")) {
            // The visible parent reaches the survivor. It cannot substitute for the hidden RID.
            var outer = prefetchedParents(db);
            context.setParentWithoutOverridingChild(outer);
          }
          var plan = forward(statement(fixedId), context);
          try {
            var hash = findForward(plan);
            assertThat(drain(plan, context)).as("survivors with %s hidden", hidden)
                .containsExactlyElementsOf(expected);
            assertThat(builtSet(hash)).as("hash with %s hidden", hidden)
                .containsExactlyInAnyOrderElementsOf(excluded.stream()
                    .map(id -> JoinKey.ofRid((RecordIdInternal) id)).toList());
          } finally {
            plan.close();
          }
        } finally {
          config.setValue(translator, original);
        }
      }
    }
  }

  @Test
  public void unrequestedPlansRetainTheirOperationFamilies() throws Exception {
    var fixture = refusalFixture();
    var db = fixture.session();
    var pinned = fixture.pinned();
    var plain = "MATCH {class:TargetNode, as:c} RETURN c";
    var limit = GlobalConfiguration.QUERY_MATCH_HASH_JOIN_THRESHOLD;
    var saved = limit.getValue();
    limit.setValue(0L);
    try {
      assertUnrequestedPlan(db, pinned, "FilterNotMatchPatternStep");
      assertUnrequestedPlan(db, fixture.unpinned(), "FilterNotMatchPatternStep");
      assertUnrequestedPlan(db, plain, "ProjectionCalculationStep");
      var plan = withExists(fixture, plain).createExecutionPlan(context(db), false, false);
      try {
        assertThat(plan.getSteps()).anyMatch(FilterExistsMatchPatternStep.class::isInstance);
        assertThat(plan.prettyPrint(0, 2)).doesNotContain("FORWARD BUILD");
      } finally {
        plan.close();
      }
    } finally {
      limit.setValue(saved);
    }
  }

  @Test
  public void refusesWithoutNotAndKeepsBaselineRows() throws Exception {
    var fixture = refusalFixture();
    assertRefused(fixture.session(), "MATCH {class:TargetNode, as:c} RETURN c");
  }

  @Test
  public void refusesWithMultipleNotPatternsAndKeepsBaselineRows() throws Exception {
    var fixture = refusalFixture();
    var pinned = fixture.pinned();
    var not = pinned.substring(pinned.indexOf(", NOT "), pinned.indexOf(" RETURN"));
    assertRefused(fixture.session(), pinned.replace(" RETURN",
        not.replace("as:b", "as:x").replace("as:a", "as:y") + " RETURN"));
  }

  @Test
  public void refusesWithBothNotAndExistsAndKeepsBaselineRows() throws Exception {
    var fixture = refusalFixture();
    assertRefused(fixture.session(), () -> withExists(fixture, fixture.pinned()));
  }

  @Test
  public void refusesWithoutFixedEndAndKeepsBaselineRows() throws Exception {
    var fixture = refusalFixture();
    assertRefused(fixture.session(), fixture.unpinned());
  }

  @Test
  public void refusesWithMoreThanOneFixedRecordAndKeepsBaselineRows() throws Exception {
    var fixture = refusalFixture();
    assertRefused(fixture.session(),
        fixture.pinned().replace("as:b,", "as:b, rid:" + fixture.middleId() + ","));
  }

  @Test
  public void refusesLimitAndKeepsBaselineRows() throws Exception {
    var fixture = refusalFixture();
    assertRefused(fixture.session(), fixture.pinned() + " LIMIT 1");
  }

  @Test
  public void refusesAdditionalOuterAliasAndKeepsBaselineRows() throws Exception {
    var fixture = refusalFixture();
    assertRefused(fixture.session(),
        fixture.pinned().replace(", NOT ", ", {class:MiddleNode, as:b}, NOT "));
  }

  @Test
  public void refusesEdgeHopsAndKeepsBaselineRows() throws Exception {
    var fixture = refusalFixture();
    assertRefused(fixture.session(),
        fixture.pinned().replace(".in('SecondHop')", ".inE('SecondHop'){as:e}.outV()"));
  }

  @Test
  public void refusesContextDependentFiltersAndKeepsBaselineRows() throws Exception {
    var fixture = refusalFixture();
    assertRefused(fixture.session(),
        fixture.pinned().replace("present IS DEFINED", "$matched.c IS DEFINED"));
  }

  @Test
  public void refusesRepeatDepthAndKeepsBaselineRows() throws Exception {
    assertMiddleOptionRefused("maxDepth:1");
  }

  @Test
  public void refusesWhileConditionAndKeepsBaselineRows() throws Exception {
    assertMiddleOptionRefused("while:(false)");
  }

  @Test
  public void refusesDepthAliasAndKeepsBaselineRows() throws Exception {
    assertMiddleOptionRefused("depthAlias:hopDepth");
  }

  @Test
  public void refusesPathAliasAndKeepsBaselineRows() throws Exception {
    assertMiddleOptionRefused("pathAlias:hopPath");
  }

  @Test
  public void refusesOptionalHopAndKeepsBaselineRows() throws Exception {
    assertMiddleOptionRefused("optional:true");
  }

  @Test
  public void refusesRepeatedAliasAndKeepsBaselineRows() throws Exception {
    var fixture = refusalFixture();
    assertRefused(fixture.session(), fixture.pinned().replace("as:a,", "as:b,"));
  }

  @Test
  public void refusesExplicitOriginClassAndKeepsBaselineRows() throws Exception {
    var fixture = refusalFixture();
    assertRefused(fixture.session(), fixture.pinned().replace("NOT {as:c}",
        "NOT {class:TargetNode, as:c}"));
  }

  @Test
  public void refusesRecordDependentHopArgumentAndKeepsBaselineRows() throws Exception {
    var fixture = refusalFixture();
    assertRefused(fixture.session(), fixture.pinned().replace("in('SecondHop')",
        "in(hopLabel)"));
  }

  @Test
  public void refusesZeroHopNotAndKeepsBaselineRows() throws Exception {
    var fixture = refusalFixture();
    assertRefused(fixture.session(), "MATCH {class:TargetNode, as:c}, NOT {as:c} RETURN c");
  }

  @Test
  public void refusesRidExpressionAndKeepsBaselineRows() throws Exception {
    var fixture = refusalFixture();
    var pinned = fixture.pinned();
    var rid = pinned.substring(pinned.indexOf("rid:") + 4, pinned.indexOf(", where:(keep"));
    assertRefused(fixture.session(), pinned.replace("rid:" + rid, "rid:{\"@rid\":" + rid + "}"));
  }

  @Test
  public void refusesBooleanCheckWithNotAndKeepsBaselineRows() throws Exception {
    var fixture = refusalFixture();
    assertRefused(fixture.session(), () -> new MatchExecutionPlanner(
        refusalPlanInputs(fixture.pinned()).booleanCheck(new MatchBooleanCheck.Probe(
            existsPattern(fixture).getFirst())).build()));
  }

  @Test
  public void reversesBothAndKeepsBaselineRowsWithoutFixedEndClassOrFilter() throws Exception {
    createClasses();
    var end = graph.addVertex(T.label, "ParentNode");
    var incoming = graph.addVertex(T.label, "MiddleNode", "present", true);
    var outgoing = graph.addVertex(T.label, "MiddleNode", "present", true);
    var first = graph.addVertex(T.label, "TargetNode");
    var second = graph.addVertex(T.label, "TargetNode");
    incoming.addEdge("FirstHop", end);
    end.addEdge("FirstHop", outgoing);
    incoming.addEdge("SecondHop", first);
    outgoing.addEdge("SecondHop", second);
    graph.tx().commit();
    var query = statement(end.id()).replace(".out('FirstHop')", ".both('FirstHop')")
        .replace("class:ParentNode, ", "").replace(", where:(keep = true)", "")
        .replace("present IS DEFINED", "present IS DEFINED AND present = true OR present = false");
    var ctx = context(graphSession());
    var requested = forward(query, ctx);
    try {
      var hash = findForward(requested);
      assertThat(drain(requested, ctx)).isEmpty();
      assertThat(builtSet(hash)).containsExactlyInAnyOrder(
          JoinKey.ofRid((RecordIdInternal) first.id()),
          JoinKey.ofRid((RecordIdInternal) second.id()));
    } finally {
      requested.close();
    }
    assertParity(graphSession(), query);
  }

  @Test
  public void inheritedPrefetchDoesNotReplaceEitherLiteralFixedParent() throws Exception {
    createClasses();
    var empty = graph.addVertex(T.label, "ParentNode", "keep", true);
    var linked = graph.addVertex(T.label, "ParentNode", "keep", true);
    var middle = graph.addVertex(T.label, "MiddleNode", "present", true);
    var target = graph.addVertex(T.label, "TargetNode");
    middle.addEdge("FirstHop", linked);
    middle.addEdge("SecondHop", target);
    graph.tx().commit();

    var db = graphSession();
    var parent = prefetchedParents(db);
    for (var fixed : List.of(empty, linked)) {
      var child = context(db);
      child.setParentWithoutOverridingChild(parent);
      var requested = forward(statement(fixed.id()), child);
      try {
        findForward(requested);
        assertThat(drain(requested, child)).as("fixed parent %s", fixed.id())
            .containsExactlyElementsOf(fixed == empty ? List.of(target.id().toString())
                : List.of());
      } finally {
        requested.close();
      }
    }
  }

  private static BasicCommandContext prefetchedParents(DatabaseSessionEmbedded db)
      throws Exception {
    var parent = context(db);
    var prefetch = planner("MATCH {class:ParentNode, as:a} RETURN a")
        .createExecutionPlan(parent, false, false);
    try {
      assertThat(prefetch.getSteps()).anyMatch(MatchPrefetchStep.class::isInstance);
      prefetch.start().close(parent);
      return parent;
    } finally {
      prefetch.close();
    }
  }

  @Test
  public void refusesLuceneAtDisconnectedFixedEndAndKeepsBaselineRows() throws Exception {
    createClasses();
    var end = graph.addVertex(T.label, "ParentNode", "name", "x");
    graph.addVertex(T.label, "TargetNode");
    graph.tx().commit();
    assertRefused(graphSession(), statement(end.id()).replace("keep = true", "name LUCENE 'x'"));
  }

  @Test
  public void refusesMatchedReadInsideRidOperandAndKeepsBaselineRows() throws Exception {
    var fixture = refusalFixture();
    var target = graph.traversal().V(fixture.middleId()).out("SecondHop").next();
    assertRefused(fixture.session(), fixture.pinned().replace("keep = true",
        "{\"@rid\":$matched.c} = " + target.id()));
  }

  @Test
  public void refusesPositiveDepthAndPathAliasesAndKeepsPerCandidateRows() throws Exception {
    var fixture = refusalFixture();
    var threshold = GlobalConfiguration.QUERY_MATCH_HASH_JOIN_THRESHOLD;
    var saved = threshold.getValue();
    threshold.setValue(0L);
    try {
      for (var metadata : List.of("depthAlias", "pathAlias")) {
        assertRefused(fixture.session(), fixture.pinned().replace("{class:TargetNode, as:c},",
            "{class:TargetNode, as:c}.out('SecondHop'){as:z, maxDepth:1, "
                + metadata + ":b},"));
      }
    } finally {
      threshold.setValue(saved);
    }
  }

  private void assertMiddleOptionRefused(String option) throws Exception {
    var fixture = refusalFixture();
    assertRefused(fixture.session(), fixture.pinned().replace("as:b,", "as:b, " + option + ","));
  }

  private RefusalFixture refusalFixture() {
    createClasses();
    var end = graph.addVertex(T.label, "ParentNode", "keep", true);
    var middle = graph.addVertex(T.label, "MiddleNode", "present", true);
    var target = graph.addVertex(T.label, "TargetNode", "hopLabel", "SecondHop");
    graph.addVertex(T.label, "TargetNode", "hopLabel", "SecondHop");
    middle.addEdge("FirstHop", end);
    middle.addEdge("SecondHop", target);
    graph.tx().commit();
    var pinned = statement(end.id());
    return new RefusalFixture(graphSession(), pinned, pinned.replace(", rid:" + end.id(), ""),
        middle.id());
  }

  private static MatchExecutionPlanner withExists(RefusalFixture fixture, String query)
      throws Exception {
    return new MatchExecutionPlanner(refusalPlanInputs(query)
        .existsMatchExpressions(existsPattern(fixture)).build());
  }

  private static List<SQLMatchExpression> existsPattern(RefusalFixture fixture) throws Exception {
    return parse(fixture.pinned().replace("as:b", "as:x").replace("as:a", "as:y"))
        .getNotMatchExpressions();
  }

  private static MatchPlanInputs.Builder refusalPlanInputs(String query) throws Exception {
    var statement = parse(query);
    var pattern = new Pattern();
    pattern.addExpression(statement.getMatchExpressions().getFirst());
    return MatchPlanInputs.builder(pattern)
        .aliasClasses(Map.of("c", "TargetNode"))
        .notMatchExpressions(statement.getNotMatchExpressions())
        .returnItems(statement.getReturnItems())
        .returnAliases(statement.getReturnAliases())
        .returnNestedProjections(statement.getReturnNestedProjections());
  }

  private record RefusalFixture(DatabaseSessionEmbedded session, String pinned, String unpinned,
      Object middleId) {

  }

  @FunctionalInterface
  private interface PlannerFactory {

    MatchExecutionPlanner create() throws Exception;
  }

  private static void assertUnrequestedPlan(DatabaseSessionEmbedded db,
      String query, String lastOperation) throws Exception {
    var ctx = context(db);
    var plan = planner(query).createExecutionPlan(ctx, false, false);
    try {
      assertThat(plan.getSteps().stream().map(step -> step.getClass().getSimpleName()))
          .as(query).contains("MatchFirstStep", lastOperation);
      assertThat(plan.prettyPrint(0, 2)).doesNotContain("FORWARD BUILD");
    } finally {
      plan.close();
    }
  }

  private static void assertRefused(DatabaseSessionEmbedded db, String query) throws Exception {
    assertRefused(db, () -> planner(query));
  }

  private static void assertRefused(DatabaseSessionEmbedded db, PlannerFactory factory)
      throws Exception {
    var baselineContext = context(db);
    var requestedContext = context(db);
    var baseline = factory.create().createExecutionPlan(baselineContext, false, false);
    var requested = factory.create().createExecutionPlanWithForwardBuild(requestedContext, false);
    try {
      assertThat(requested.prettyPrint(0, 2)).doesNotContain("FORWARD BUILD");
      assertThat(requested.getSteps().stream().map(Object::getClass))
          .containsExactlyElementsOf(baseline.getSteps().stream().map(Object::getClass).toList());
      assertThat(drain(requested, requestedContext))
          .containsExactlyElementsOf(drain(baseline, baselineContext));
    } finally {
      baseline.close();
      requested.close();
    }
  }

  @Test
  public void requestedBuildMatchesNativeAboveThresholdAndWithThresholdDisabled()
      throws Exception {
    createClasses();
    var end = graph.addVertex(T.label, "ParentNode", "keep", true);
    var middle = graph.addVertex(T.label, "MiddleNode", "present", true);
    var first = graph.addVertex(T.label, "TargetNode");
    var survivor = graph.addVertex(T.label, "TargetNode");
    var second = graph.addVertex(T.label, "TargetNode");
    var otherSurvivor = graph.addVertex(T.label, "TargetNode");
    middle.addEdge("FirstHop", end);
    middle.addEdge("SecondHop", first);
    middle.addEdge("SecondHop", first);
    middle.addEdge("SecondHop", second);
    graph.tx().commit();

    var db = graphSession();
    var config = db.getConfiguration();
    var translator = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED;
    var original = config.getValueAsBoolean(translator);
    var limit = GlobalConfiguration.QUERY_MATCH_HASH_JOIN_THRESHOLD;
    var saved = limit.getValue();
    config.setValue(translator, false);
    try {
      for (var threshold : List.of(1L, 0L, -1L)) {
        limit.setValue(threshold);
        var excluded = graph.traversal().V(end.id()).hasLabel("ParentNode")
            .in("FirstHop").hasLabel("MiddleNode").out("SecondHop").hasLabel("TargetNode")
            .id().dedup().toList();
        assertThat(excluded).containsExactlyInAnyOrder(first.id(), second.id());
        var expected = graph.traversal().V().hasLabel("TargetNode").id().toList().stream()
            .filter(id -> !excluded.contains(id)).map(Object::toString).toList();
        assertThat(expected).containsExactlyInAnyOrder(
            survivor.id().toString(), otherSurvivor.id().toString());
        var ctx = context(db);
        var plan = forward(statement(end.id()), ctx);
        try {
          var hash = findForward(plan);
          assertThat(drain(plan, ctx)).as("threshold %s", threshold)
              .containsExactlyElementsOf(expected);
          assertThat(builtSet(hash)).containsExactlyInAnyOrder(
              JoinKey.ofRid((RecordIdInternal) first.id()),
              JoinKey.ofRid((RecordIdInternal) second.id()));
        } finally {
          plan.close();
        }
      }
    } finally {
      config.setValue(translator, original);
      limit.setValue(saved);
    }
  }

  @Test
  public void unrequestedOriginHashDiscardsOverflowAndDisabledThresholdSelectsProbe()
      throws Exception {
    var fixture = refusalFixture();
    var db = fixture.session();
    var middle = graph.traversal().V(fixture.middleId()).next();
    var extraExcluded = graph.addVertex(T.label, "TargetNode");
    middle.addEdge("SecondHop", extraExcluded);

    var limit = GlobalConfiguration.QUERY_MATCH_HASH_JOIN_THRESHOLD;
    var min = GlobalConfiguration.QUERY_MATCH_HASH_JOIN_UPSTREAM_MIN;
    var savedLimit = limit.getValue();
    var savedMin = min.getValue();
    try {
      var ctx = context(db);
      min.setValue(0L);
      limit.setValue(10_000L);
      var query = fixture.pinned();
      var plan = planner(query).createExecutionPlan(ctx, false, false);
      try {
        assertThat(plan.prettyPrint(0, 2)).contains("HASH ANTI_JOIN")
            .doesNotContain("FORWARD BUILD");
        var hash = plan.getSteps().stream().filter(HashJoinMatchStep.class::isInstance)
            .map(HashJoinMatchStep.class::cast).findFirst().orElseThrow();
        var expected = drain(plan, ctx);
        assertThat(expected).hasSize(1);
        assertThat(builtSet(hash)).hasSize(2);

        // Lower the runtime threshold after planning to exercise the origin-build fallback.
        limit.setValue(1L);
        assertThat(drain(plan, ctx)).containsExactlyElementsOf(expected);
        assertThat(builtSet(hash)).isNull();

        limit.setValue(0L);
        var disabledContext = context(db);
        var disabled = planner(query).createExecutionPlan(disabledContext, false, false);
        try {
          assertThat(disabled.getSteps()).anyMatch(FilterNotMatchPatternStep.class::isInstance)
              .noneMatch(HashJoinMatchStep.class::isInstance);
          assertThat(drain(disabled, disabledContext)).containsExactlyElementsOf(expected);
        } finally {
          disabled.close();
        }
      } finally {
        plan.close();
      }
    } finally {
      limit.setValue(savedLimit);
      min.setValue(savedMin);
    }
  }

  @Test
  public void interleavedCopiesKeepTheirOwnSetsAndResetAndCloseReleaseThem() throws Exception {
    createClasses();
    var end = graph.addVertex(T.label, "ParentNode", "keep", true);
    var middle = graph.addVertex(T.label, "MiddleNode", "present", true);
    var first = graph.addVertex(T.label, "TargetNode");
    var second = graph.addVertex(T.label, "TargetNode");
    middle.addEdge("FirstHop", end);
    middle.addEdge("SecondHop", first);
    graph.tx().commit();

    var db = graphSession();
    var leftContext = context(db);
    var rightContext = context(db);
    var template = forward(statement(end.id()), context(db));
    var left = template.copy(leftContext);
    var right = template.copy(rightContext);
    var leftHash = findForward(left);
    var rightHash = findForward(right);
    var leftRows = left.start();
    try {
      assertThat(leftRows.hasNext(leftContext)).isTrue();
      middle.addEdge("SecondHop", second);
      assertThat(drain(right, rightContext)).isEmpty();
      assertThat(leftRows.next(leftContext).getVertex("c").getIdentity()).isEqualTo(second.id());
      assertThat(leftRows.hasNext(leftContext)).isFalse();
      assertThat(builtSet(findForward(template))).isNull();
      assertThat(builtSet(leftHash)).hasSize(1);
      var populatedCopy = left.copy(context(db));
      try {
        assertThat(builtSet(findForward(populatedCopy))).isNull();
      } finally {
        populatedCopy.close();
      }
      assertThat(builtSet(rightHash)).hasSize(2);
      rightHash.reset();
      assertThat(builtSet(rightHash)).isNull();
      assertThat(builtSet(leftHash)).hasSize(1);
    } finally {
      leftRows.close(leftContext);
      left.close();
      right.close();
      template.close();
    }
    assertThat(builtSet(leftHash)).isNull();
    assertThat(builtSet(rightHash)).isNull();
  }

  @Test
  public void probeUsesBuiltKeysAfterLinksChangeBeforeTheFirstCandidate() throws Exception {
    createClasses();
    var end = graph.addVertex(T.label, "ParentNode", "keep", true);
    var middle = graph.addVertex(T.label, "MiddleNode", "present", true);
    var excluded = graph.addVertex(T.label, "TargetNode");
    var survivor = graph.addVertex(T.label, "TargetNode");
    middle.addEdge("FirstHop", end);
    var oldLink = middle.addEdge("SecondHop", excluded);
    graph.tx().commit();

    var db = graphSession();
    var ctx = context(db);
    var query = statement(end.id());
    var plan = forward(query, ctx);
    var hash = findForward(plan);
    var rows = plan.start();
    try {
      assertThat(builtSet(hash)).containsExactly(JoinKey.ofRid((RecordIdInternal) excluded.id()));
      // Change both decisions before hasNext or next can probe a candidate.
      oldLink.remove();
      middle.addEdge("SecondHop", survivor);
      assertThat(rows.hasNext(ctx)).isTrue();
      assertThat(rows.next(ctx).getVertex("c").getIdentity()).isEqualTo(survivor.id());
      assertThat(rows.hasNext(ctx)).isFalse();
    } finally {
      rows.close(ctx);
      plan.close();
    }

    // A new execution in the same transaction sees the changed links.
    assertParity(db, query, excluded);
  }

  @Test
  public void resetOpenProbeCannotReturnAnUntestedCandidateOnRetry() throws Exception {
    var fixture = refusalFixture();
    var ctx = context(fixture.session());
    var plan = forward(fixture.pinned(), ctx);
    var hash = findForward(plan);
    var probe = hash.start(ctx);
    try {
      assertThat(builtSet(hash)).hasSize(1);
      hash.reset();
      assertThatThrownBy(() -> probe.hasNext(ctx)).isInstanceOf(IllegalStateException.class)
          .hasMessage("forward build execution is closed");
      assertThatThrownBy(() -> {
        var row = probe.next(ctx);
        throw new AssertionError("Returned untested candidate " + row.getVertex("c").getIdentity());
      }).isInstanceOf(IllegalStateException.class).hasMessage("forward build execution is closed");
    } finally {
      probe.close(ctx);
      plan.close();
    }
  }

  @Test
  public void retainedProbeReleasesKeysOnResetAndCloseWhileAnotherCopyStillProbes()
      throws Exception {
    var fixture = refusalFixture();
    var leftContext = context(fixture.session());
    var rightContext = context(fixture.session());
    var left = forward(fixture.pinned(), leftContext);
    var right = left.copy(rightContext);
    var leftHash = findForward(left);
    var rightHash = findForward(right);
    var rightRows = right.start();
    try {
      for (boolean reset : List.of(true, false)) {
        var probe = leftHash.start(leftContext);
        var filterField = FilterExecutionStream.class.getDeclaredField("filter");
        filterField.setAccessible(true);
        var filter = filterField.get(probe);
        var keys = builtSet(leftHash);
        assertThat(keys).hasSize(1);
        assertThat(retainsKeys(filter, keys)).isTrue();
        probe.close(leftContext);
        if (reset) {
          leftHash.reset();
        } else {
          left.close();
        }
        assertThat(retainsKeys(filterField.get(probe), keys)).as("reset = %s", reset).isFalse();
        assertThat(builtSet(rightHash)).hasSize(1);
      }
      assertThat(rightRows.hasNext(rightContext)).isTrue();
      rightRows.next(rightContext);
      assertThat(rightRows.hasNext(rightContext)).isFalse();
    } finally {
      rightRows.close(rightContext);
      right.close();
      left.close();
    }
  }

  private static boolean retainsKeys(Object filter, Set<JoinKey> keys) throws Exception {
    for (var field : filter.getClass().getDeclaredFields()) {
      if (Set.class.isAssignableFrom(field.getType())) {
        field.setAccessible(true);
        if (field.get(filter) == keys) {
          return true;
        }
      }
    }
    return false;
  }

  @Test
  public void emptyCandidatePlanStartsWithCompletedBuildBeforeOpeningInput() throws Exception {
    createClasses();
    var end = graph.addVertex(T.label, "ParentNode", "keep", true);
    graph.tx().commit();
    var ctx = context(graphSession());
    var plan = forward(statement(end.id()), ctx);
    try {
      var hash = findForward(plan);
      assertThat(builtSet(hash)).isNull();
      var input = mock(AbstractExecutionStep.class);
      when(input.start(any())).thenAnswer(invocation -> {
        assertThat(builtSet(hash)).isEmpty();
        return ExecutionStream.empty();
      });
      hash.setPrevious(input);
      hash.start(ctx).close(ctx);
      verify(input).start(ctx);
    } finally {
      plan.close();
    }

    var wholeContext = context(ctx.getDatabaseSession());
    var wholePlan = forward(statement(end.id()), wholeContext);
    try {
      var hash = findForward(wholePlan);
      assertThat(builtSet(hash)).isNull();
      assertThat(drain(wholePlan, wholeContext)).isEmpty();
      assertThat(builtSet(hash)).isEmpty();
    } finally {
      wholePlan.close();
    }
  }

  @Test
  public void wrongClassFixedEndSurvivesDespiteMatchingPredicateAndLinks() throws Exception {
    assertRejectedFixedEnd("MiddleNode", true);
  }

  @Test
  public void falseFixedPredicateSurvivesDespiteMatchingClassAndLinks() throws Exception {
    assertRejectedFixedEnd("ParentNode", false);
  }

  private void assertRejectedFixedEnd(String fixedClass, boolean keep) throws Exception {
    createClasses();
    var fixed = graph.addVertex(T.label, fixedClass, "keep", keep);
    var middle = graph.addVertex(T.label, "MiddleNode", "present", true);
    var target = graph.addVertex(T.label, "TargetNode");
    middle.addEdge("FirstHop", fixed);
    middle.addEdge("SecondHop", target);
    graph.tx().commit();
    assertParity(graphSession(), statement(fixed.id()), target);
  }

  @Test
  public void characterizesMissingWrongClassAndEdgeFixedStartsAgainstNative() throws Exception {
    createClasses();
    var end = graph.addVertex(T.label, "ParentNode", "keep", true);
    var other = graph.addVertex(T.label, "MiddleNode");
    var target = graph.addVertex(T.label, "TargetNode");
    var edge = other.addEdge("SecondHop", target);
    graph.tx().commit();
    var missing = end.id();
    end.remove();
    graph.tx().commit();

    var db = graphSession();
    var translator = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED;
    var config = db.getConfiguration();
    var original = config.getValueAsBoolean(translator);
    config.setValue(translator, false);
    try {
      for (var id : List.of(missing, other.id(), edge.id())) {
        var ctx = context(db);
        var plan = forward(statement(id), ctx);
        try {
          var hash = findForward(plan);
          assertThat(drain(plan, ctx)).containsExactly(target.id().toString());
          assertThat(builtSet(hash)).isEmpty();
          if (id.equals(edge.id())) {
            assertThatThrownBy(() -> graph.traversal().V(id).hasLabel("ParentNode").toList())
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("not a vertex");
          } else {
            assertThat(graph.traversal().V(id).hasLabel("ParentNode").toList()).isEmpty();
          }
        } finally {
          plan.close();
        }
      }
    } finally {
      config.setValue(translator, original);
    }
  }

  @SuppressWarnings("unchecked")
  private static Set<JoinKey> builtSet(HashJoinMatchStep hash) throws Exception {
    var field = HashJoinMatchStep.class.getDeclaredField("hashSet");
    field.setAccessible(true);
    return (Set<JoinKey>) field.get(hash);
  }

  private void createClasses() {
    for (var type : List.of("ParentNode", "MiddleNode", "TargetNode")) {
      session.createVertexClass(type);
    }
    session.createEdgeClass("FirstHop");
    session.createEdgeClass("SecondHop");
  }

  private DatabaseSessionEmbedded graphSession() {
    var tx = ((YTDBGraphInternal) graph).tx();
    tx.readWrite();
    return tx.getDatabaseSession();
  }

  private static String statement(Object end) {
    return "MATCH {class:TargetNode, as:c}, NOT {as:c}.in('SecondHop')"
        + "{class:MiddleNode, as:b, where:(present IS DEFINED)}.out('FirstHop')"
        + "{class:ParentNode, as:a, rid:" + end + ", where:(keep = true)} RETURN c";
  }

  private static BasicCommandContext context(DatabaseSessionEmbedded db) {
    var context = new BasicCommandContext(db);
    context.setInputParameters(Map.of());
    return context;
  }

  private static SQLMatchStatement parse(String query) throws Exception {
    var bytes = new ByteArrayInputStream(query.getBytes(StandardCharsets.UTF_8));
    return (SQLMatchStatement) new YouTrackDBSql(bytes).parse();
  }

  private static MatchExecutionPlanner planner(String query) throws Exception {
    return new MatchExecutionPlanner(parse(query));
  }

  private static InternalExecutionPlan forward(String query, BasicCommandContext context)
      throws Exception {
    return planner(query).createExecutionPlanWithForwardBuild(context, false);
  }

  private static HashJoinMatchStep findForward(InternalExecutionPlan plan) {
    assertThat(plan.prettyPrint(0, 2)).contains("FORWARD BUILD", "FETCH FROM RIDs");
    return plan.getSteps().stream().filter(HashJoinMatchStep.class::isInstance)
        .map(HashJoinMatchStep.class::cast).findFirst().orElseThrow();
  }

  private static List<String> drain(InternalExecutionPlan plan, BasicCommandContext context) {
    var stream = plan.start();
    try {
      var rows = new ArrayList<String>();
      while (stream.hasNext(context)) {
        rows.add(stream.next(context).getVertex("c").getIdentity().toString());
      }
      return rows;
    } finally {
      stream.close(context);
    }
  }

  private static void assertParity(DatabaseSessionEmbedded db, String query, Vertex... expected)
      throws Exception {
    var oldContext = context(db);
    var newContext = context(db);
    var oldPlan = planner(query).createExecutionPlan(oldContext, false, false);
    var newPlan = forward(query, newContext);
    try {
      assertThat(oldPlan.prettyPrint(0, 2)).doesNotContain("FORWARD BUILD");
      var hash = findForward(newPlan);
      var oracle = drain(oldPlan, oldContext);
      assertThat(oracle).containsExactlyInAnyOrderElementsOf(
          List.of(expected).stream().map(v -> v.id().toString()).toList());
      assertThat(drain(newPlan, newContext)).containsExactlyElementsOf(oracle);
      assertThat(builtSet(hash)).as("set built by this execution").isNotNull();
    } finally {
      newPlan.close();
      oldPlan.close();
    }
  }

  private record ScanRow(String identity, int marker) {

  }
}
