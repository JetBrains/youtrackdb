package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.SequentialTest;
import com.jetbrains.youtrackdb.internal.core.command.BasicCommandContext;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.gremlin.GraphBaseTest;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraph;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraphInternal;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.AbstractMatchPlanStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.BoundaryOutputType;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.ResultShaping;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.YTDBMatchPlanStep;
import com.jetbrains.youtrackdb.internal.core.id.ChangeableRecordId;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.FixedEndMatchRequest;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.FixedEndMatchRequest.Direction;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.FixedEndMatchRequest.Hop;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.FixedEndPlanningException;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.MatchExecutionPlanner;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.MatchPlanInputs;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.PlainPlanDecision;
import com.jetbrains.youtrackdb.internal.core.sql.parser.Pattern;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLExpression;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLIdentifier;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLInCondition;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLMatchStatement;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLMatchesCondition;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLWhereClause;
import com.jetbrains.youtrackdb.internal.core.sql.parser.YouTrackDBSql;
import java.io.ByteArrayInputStream;
import java.lang.reflect.Field;
import java.lang.reflect.RecordComponent;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.apache.tinkerpop.gremlin.process.traversal.P;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.assertj.core.api.SoftAssertions;
import org.junit.Before;
import org.junit.Test;
import org.junit.experimental.categories.Category;

@Category(SequentialTest.class)
public class RuntimeFixedEndCacheTest extends GraphBaseTest {

  private static final int SLOT = 4;
  private static final String SLOT_MARKER = "$g2m_slot_0$";
  private static final String PATH = ".in('FixedSecond'){class:FixedMiddle, as:b,"
      + " where:(present IS DEFINED)}.out('FixedFirst')";
  private static final String QUERY = "MATCH {class:FixedTarget, as:c}, NOT {as:c}"
      + PATH + "{class:FixedParent, as:a%s, where:(keep IS DEFINED)} RETURN c";

  private Vertex small;
  private Vertex large;
  private Vertex wrong;
  private Object edge;
  private List<String> smallKeys;
  private List<String> largeKeys;

  @Before
  public void seedFixedEnds() {
    for (var name : List.of("FixedParent", "FixedMiddle", "FixedTarget")) {
      session.createVertexClass(name);
    }
    session.createEdgeClass("FixedFirst");
    session.createEdgeClass("FixedSecond");
    small = graph.addVertex(T.label, "FixedParent", "keep", true, "tag", SLOT_MARKER);
    large = graph.addVertex(T.label, "FixedParent", "keep", true);
    wrong = graph.addVertex(T.label, "FixedMiddle", "present", true, "restricted", true);
    var middle = graph.addVertex(T.label, "FixedMiddle", "present", true);
    var firstEdge = wrong.addEdge("FixedFirst", small);
    middle.addEdge("FixedFirst", large);
    var one = graph.addVertex(T.label, "FixedTarget");
    wrong.addEdge("FixedSecond", one);
    var many = new ArrayList<Vertex>();
    for (int i = 0; i < 12; i++) {
      var target = graph.addVertex(T.label, "FixedTarget");
      middle.addEdge("FixedSecond", target);
      many.add(target);
    }
    graph.addVertex(T.label, "FixedTarget", "color", "red", "size", "large", "tag", SLOT_MARKER);
    graph.tx().commit();
    edge = firstEdge.id();
    smallKeys = List.of(one.id().toString());
    largeKeys = many.stream().map(v -> v.id().toString()).toList();
  }

  @Test
  public void bothCachesReuseOnePlanAcrossOppositeWarmUpsAndInterleavedExecution()
      throws Exception {
    var db = db(graph);
    var cache = GremlinPlanCache.instance(db);
    var missing = new RecordId(((RID) small.id()).getCollectionId(), 9999);
    var temporary = graph.addVertex(T.label, "FixedParent", "keep", true);
    var newTarget = graph.addVertex(T.label, "FixedTarget");
    wrong.addEdge("FixedFirst", temporary);
    wrong.addEdge("FixedSecond", newTarget);
    var smallExpected = new ArrayList<>(smallKeys);
    smallExpected.add(newTarget.id().toString());
    var invocationKeys = Map.of(small.id(), smallExpected, large.id(), largeKeys,
        missing, List.<String>of(), wrong.id(), List.<String>of(), edge, List.<String>of(),
        temporary.id(), smallExpected);
    var entries = new AtomicInteger();
    cache.beforeUncachedPlanning = (input, context) -> {
      entries.incrementAndGet();
      assertThat(context.getInputParameters()).isNullOrEmpty();
    };
    try {
      for (var first : List.of(small.id(), large.id(), missing, wrong.id())) {
        cache.invalidate();
        entries.set(0);
        var shape = new GremlinShapeKey(List.of("test-forward-build", QUERY, SLOT));
        var resident = prepare(db, request(SLOT), first);
        assertThat(resident.sharedPlanTemplate).isTrue();
        assertThat(prepare(db, request(SLOT), large.id())).isSameAs(resident);
        var template = new GremlinTranslationTemplate.Translate(resident.value, "c",
            BoundaryOutputType.ELEMENT, Vertex.class, ResultShaping.NONE, 1, List.of(),
            PlainPlanDecision.rejected(PlainPlanDecision.Reason.BOOLEAN_PROBE, null), SLOT,
            request(SLOT), null);
        var scope = new GremlinToMatchStrategy.CacheScope(resident.generation, true, db);
        assertThat(scope.view).isSameAs(resident.view);
        assertThat(GremlinPlanCache.putTranslation(shape, template, db, scope))
            .isSameAs(template);
        var ids = new ArrayList<>(invocationKeys.keySet());
        ids.remove(first);
        ids.addFirst(first);
        for (var id : ids) {
          var hit =
              (GremlinTranslationTemplate.Translate) GremlinPlanCache.getTranslation(shape, db);
          assertThat(hit).isSameAs(template);
          var run = boundary(graph, hit.planTemplate(), id, true);
          try {
            var expected = literal(db, id);
            if (id.equals(edge)) {
              assertThat(field(AbstractMatchPlanStep.class, "inputParameters").get(run))
                  .isEqualTo(Map.of(SLOT, id));
              assertThatThrownBy(run::next).isExactlyInstanceOf(IllegalStateException.class)
                  .hasMessage("Entity is not a vertex");
              assertThat(resident.value.getContext().getInputParameters()).isNullOrEmpty();
              assertThat(keys(resident.value)).isNull();
              continue;
            }
            var rows = new ArrayList<String>();
            rows.add(run.next().get().id().toString());
            assertThat(run.getPlan()).isNotSameAs(resident.value);
            assertThat(run.getPlan().getContext().getInputParameters()).containsEntry(SLOT, id);
            assertKeys(run.getPlan(), invocationKeys.get(id));
            if (id.equals(first)) {
              var other = id.equals(large.id()) ? small.id() : large.id();
              var concurrent = boundary(graph, hit.planTemplate(), other, true);
              try {
                assertThat(drain(concurrent)).containsExactlyElementsOf(literal(db, other));
                assertKeys(concurrent.getPlan(), invocationKeys.get(other));
                assertKeys(run.getPlan(), invocationKeys.get(id));
              } finally {
                concurrent.close();
              }
            }
            rows.addAll(drain(run));
            assertThat(rows).containsExactlyElementsOf(expected);
            run.reset();
          } finally {
            run.close();
          }
          assertThat(resident.value.getContext().getInputParameters()).isNullOrEmpty();
          assertThat(keys(resident.value)).isNull();
        }
        assertThat(entries.get()).isOne();
      }
    } finally {
      cache.beforeUncachedPlanning = null;
      graph.tx().rollback();
    }
  }

  @Test
  public void strategyPublishesAndSplicesTheRequestedTemplateWithoutWalkingAgain()
      throws Exception {
    var db = db(graph);
    var cache = GremlinPlanCache.instance(db);
    cache.invalidate();
    var walks = new AtomicInteger();
    var plans = new AtomicInteger();
    var publications = new AtomicInteger();
    var inputs = request(0);
    var strategy = new GremlinToMatchStrategy(traversal -> {
      walks.incrementAndGet();
      var start = RuntimeRidStartEligibility.evaluate(traversal, true);
      assertThat(start).isNotNull();
      return translation(inputs, start.rid(), 0);
    }, GremlinToMatchStrategy::buildPlanEntry, true);
    markRequestedExtraction(strategy, inputs, true);
    cache.beforeUncachedPlanning = (input, context) -> plans.incrementAndGet();
    cache.afterTranslationPublication = publications::incrementAndGet;
    try {
      // V(id).out() supplies a real harvested slot. The fixture translator gives it the detached
      // meaning under test instead of admitting that meaning in the production recognizer.
      var source = graph.traversal().withoutStrategies(GremlinToMatchStrategy.class);
      InternalExecutionPlan template = null;
      for (var id : List.of(small.id(), large.id())) {
        var query = source.V(id).out("FixedFirst");
        strategy.apply(query.asAdmin());
        assertThat(query.asAdmin().getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
        var step = (YTDBMatchPlanStep<?, ?>) query.asAdmin().getStartStep();
        if (template == null) {
          template = step.getPlan();
        } else {
          assertThat(step.getPlan()).isSameAs(template);
        }
        var rows = new ArrayList<String>();
        rows.add(query.next().id().toString());
        assertThat(step.getPlan()).isNotSameAs(template);
        assertKeys(step.getPlan(), id.equals(small.id()) ? smallKeys : largeKeys);
        query.forEachRemaining(v -> rows.add(v.id().toString()));
        assertThat(rows).containsExactlyElementsOf(literal(db, id));
      }
      assertThat(walks.get()).isOne();
      assertThat(plans.get()).isOne();
      assertThat(publications.get()).isOne();
    } finally {
      cache.beforeUncachedPlanning = null;
      cache.afterTranslationPublication = null;
    }
  }

  @Test
  public void translationRolesStaySeparateInBothWarmOrdersEvenWithEqualKeys()
      throws Exception {
    var cache = GremlinPlanCache.instance(db(graph));
    var source = graph.traversal().withoutStrategies(GremlinToMatchStrategy.class);
    var requested = request(0);
    var requestedStrategy = new GremlinToMatchStrategy(
        t -> translation(requested, small.id(), 0), GremlinToMatchStrategy::buildPlanEntry, true);
    var requestedRows = literal(db(graph), small.id());
    for (var distinctKey : List.of(false, true)) {
      markRequestedExtraction(requestedStrategy, requested, distinctKey);
      var actual = new ArrayList<List<String>>();
      for (var requestedFirst : List.of(true, false)) {
        cache.invalidate();
        for (var runRequest : List.of(requestedFirst, !requestedFirst)) {
          var query = source.V(small.id()).out("FixedFirst");
          var strategy = runRequest ? requestedStrategy : GremlinToMatchStrategy.instance();
          strategy.apply(query.asAdmin());
          actual.add(query.toList().stream().map(v -> v.id().toString()).toList());
        }
      }
      assertThat(actual).as("distinctKey=%s", distinctKey)
          .containsExactly(requestedRows, List.of(), List.of(), requestedRows);
    }
  }

  @Test
  public void equalCoarseKeysDoNotSharePlansAcrossDifferentRequestIdentities() throws Exception {
    var db = db(graph);
    var cache = GremlinPlanCache.instance(db);
    var source = graph.traversal().withoutStrategies(GremlinToMatchStrategy.class);
    var first = request(0);
    var other = new FixedEndMatchRequest(first.candidateClass(), List.of(
        new Hop(Direction.OUT, "FixedSecond", "FixedMiddle", "present"),
        first.hops().getLast()), 0);
    var requests = List.of(first, other);
    var oracle = List.of(literal(db, small.id()),
        literal(db, QUERY.replace(".in(", ".out("), small.id()));
    assertThat(oracle.getFirst()).isNotEqualTo(oracle.getLast());
    for (var order : List.of(List.of(0, 1), List.of(1, 0))) {
      cache.invalidate();
      var shapes = new ArrayList<GremlinShapeKey>();
      for (var i : order) {
        var strategy = new GremlinToMatchStrategy(t -> translation(requests.get(i), small.id(), 0),
            GremlinToMatchStrategy::buildPlanEntry, true);
        var query = source.V(small.id()).out("FixedFirst");
        strategy.extractionObserver = extraction -> {
          shapes.add(extraction.key());
          extraction.encoder().fixedEndRequest = requests.get(i);
        };
        strategy.apply(query.asAdmin());
        assertThat(query.asAdmin().getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
        assertThat(query.toList().stream().map(v -> v.id().toString()))
            .containsExactlyElementsOf(oracle.get(i));
      }
      assertThat(shapes.getFirst()).isEqualTo(shapes.getLast());
    }
  }

  @Test
  public void coldDisagreementAndInvalidWarmLayoutCannotUseRetainedNativeDecision()
      throws Exception {
    var db = db(graph);
    var cache = GremlinPlanCache.instance(db);
    var source = graph.traversal().withoutStrategies(GremlinToMatchStrategy.class);
    var request = request(0);
    var mismatched = new FixedEndMatchRequest("FixedMiddle", request.hops(), 0);
    var mismatchedSlot = request(1);
    var plan = prepare(db, request, small.id()).value;
    var publications = new AtomicInteger();
    cache.afterTranslationPublication = publications::incrementAndGet;
    try {
      for (var warm : List.of(false, true)) {
        for (var resident : List.of(mismatched, mismatchedSlot, request)) {
          var walks = new AtomicInteger();
          var strategy = new GremlinToMatchStrategy(t -> {
            walks.incrementAndGet();
            return translation(mismatched, wrong.id(), 0);
          }, GremlinToMatchStrategy::buildPlanEntry, true);
          strategy.extractionObserver = extraction -> {
            extraction.encoder().fixedEndRequest = request;
            if (warm) {
              // A poison decision makes guard ordering observable. For the identical identity arm,
              // disagree only on the resident layout.
              GremlinPlanCache.putTranslation(extraction.key(),
                  new GremlinTranslationTemplate.Translate(plan, "c", BoundaryOutputType.ELEMENT,
                      Vertex.class, ResultShaping.NONE, 1, List.of(),
                      new PlainPlanDecision(PlainPlanDecision.Reason.PLAIN, null, null),
                      resident == request ? 1 : resident.slot(), resident, null),
                  db, new GremlinToMatchStrategy.CacheScope(cache.getGeneration(), true, db));
            }
          };
          cache.invalidate();
          publications.set(0);
          var metrics = GremlinTranslationMetrics.of(db);
          var declines = metrics.getDeclines();
          var query = source.V(wrong.id()).out("FixedFirst");
          strategy.apply(query.asAdmin());
          assertThat(walks.get()).isOne();
          assertThat(metrics.getDeclines()).isEqualTo(declines + 1);
          assertThat(query.toList()).containsExactly(small);
          assertThat(publications.get()).isEqualTo(warm ? 1 : 0);
          assertThat(cache.peekStored(mismatched.physicalKey())).isNull();
        }
      }
    } finally {
      cache.afterTranslationPublication = null;
    }
  }

  @Test
  public void ordinaryAndRequestedTranslationsStaySeparateOnEqualCoarseKeys() throws Exception {
    var db = db(graph);
    var cache = GremlinPlanCache.instance(db);
    var source = graph.traversal().withoutStrategies(GremlinToMatchStrategy.class);
    var request = request(0);
    var ordinaryRows = source.V().out("FixedFirst").id().toList().stream()
        .map(Object::toString).toList();
    var requestedRows = literal(db, small.id());
    assertThat(ordinaryRows).isNotEqualTo(requestedRows);
    for (var firstRequested : List.of(false, true)) {
      cache.invalidate();
      var shapes = new ArrayList<GremlinShapeKey>();
      var requestedStrategy = new GremlinToMatchStrategy(
          t -> translation(request, small.id(), 0), GremlinToMatchStrategy::buildPlanEntry, true);
      requestedStrategy.extractionObserver = extraction -> {
        shapes.add(extraction.key());
        var encoder = extraction.encoder();
        encoder.fixedEndRequest = request;
        encoder.deferHarvest(() -> {
          setField(encoder, "runtimeRidSlot", 0);
          setField(encoder, "bindings", new LinkedHashMap<>(Map.of(0, small.id())));
        });
      };
      for (var requested : List.of(firstRequested, !firstRequested)) {
        var query = source.V().out("FixedFirst");
        if (requested) {
          requestedStrategy.apply(query.asAdmin());
          assertThat(query.asAdmin().getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
        } else {
          shapes.add(GremlinStepWalker.extractShape(query.asAdmin(), db).key());
          GremlinToMatchStrategy.instance().apply(query.asAdmin());
        }
        assertThat(query.toList().stream().map(v -> v.id().toString()))
            .containsExactlyElementsOf(requested ? requestedRows : ordinaryRows);
        var template = GremlinPlanCache.getTranslation(shapes.getLast(), db);
        assertThat(template).isInstanceOf(GremlinTranslationTemplate.Translate.class);
      }
      assertThat(shapes.getFirst()).isEqualTo(shapes.getLast());
    }
  }

  private static void setField(Object target, String name, Object value) {
    try {
      field(target.getClass(), name).set(target, value);
    } catch (IllegalAccessException e) {
      throw new AssertionError(e);
    }
  }

  @Test
  public void productionNotPredicateBindsMarkerTextAsDataAcrossPhysicalHits() {
    var db = db(graph);
    var cache = GremlinPlanCache.instance(db);
    cache.invalidate();
    var source = graph.traversal().withoutStrategies(GremlinToMatchStrategy.class);
    // Disable the translation cache so the second traversal exercises the physical cache.
    var strategy = GremlinToMatchStrategy.withTranslationCache(false);
    InternalExecutionPlan template = null;
    for (var value : List.of(SLOT_MARKER, "other")) {
      var query = source.V().hasLabel("FixedMiddle")
          .not(__.out("FixedFirst").has("tag", value));
      var expected = source.V().hasLabel("FixedMiddle")
          .not(__.out("FixedFirst").has("tag", value)).toList();
      strategy.apply(query.asAdmin());
      assertThat(query.asAdmin().getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
      var plan = ((YTDBMatchPlanStep<?, ?>) query.asAdmin().getStartStep()).getPlan();
      if (template == null) {
        template = plan;
      } else {
        assertThat(plan).isSameAs(template);
      }
      assertThat(query.toList()).containsExactlyElementsOf(expected);
      assertThat(expected).hasSize(value.equals(SLOT_MARKER) ? 1 : 2);
    }
  }

  @Test
  public void rawSyntaxCannotBeCombinedWithTheClosedRequest() throws Exception {
    // Both members of each rendering collision remain outside the request grammar.
    var queries = List.of(
        QUERY.replace("RETURN c", "RETURN c.range[0..1]"),
        QUERY.replace("RETURN c", "RETURN c.range[0..2]"),
        QUERY.replace("RETURN c", "RETURN (MATCH {as:x}, NOT {as:x}.out('FixedFirst')"
            + "{as:y, where:(kind = ?)} RETURN x)"),
        QUERY.replace("RETURN c", "RETURN (MATCH {as:x}, NOT {as:x}.out('FixedFirst')"
            + "{as:y, where:(kind = 'x')} RETURN x)"),
        QUERY.replace("RETURN c", "RETURN c ORDER BY p[?]"),
        QUERY.replace("RETURN c", "RETURN c ORDER BY p[0]"),
        QUERY.replace("as:c}", "as:c, where:(tag MATCHES ?)}"),
        QUERY.replace("as:c}", "as:c, where:(color = ? AND size = ?)}"),
        QUERY.replace("as:c}", "as:c, where:(size = ? AND color = ?)}"),
        QUERY.replace("as:c}", "as:c, where:(tag = '$g2m_slot_0$')}"),
        QUERY.replace("as:c}", "as:c, where:(tag = ?)}"),
        QUERY);
    for (var query : queries) {
      var raw = ordinaryInputs(query);
      if (query.equals(QUERY)) {
        var malformed = new SQLWhereClause(-1);
        malformed.setBaseExpression(new SQLInCondition(-1));
        raw = raw.toBuilder().aliasFilters(Map.of("c", malformed)).build();
      }
      if (query.contains("ORDER BY")) {
        raw = raw.toBuilder().orderBy(parse(query.formatted("")).getOrderBy()).build();
        var order = raw.orderBy().getItems().getFirst();
        order.setAlias(null);
        order.setRecordAttr("@rid");
      }
      if (query.contains("MATCHES")) {
        for (boolean find : List.of(false, true)) {
          var filter = new SQLWhereClause(-1);
          var regex = new SQLMatchesCondition(-1);
          regex.setExpression(new SQLExpression(new SQLIdentifier("tag")));
          regex.setRightExpression(parse("MATCH {as:x} RETURN ?").getReturnItems().getFirst());
          regex.setFindMode(find);
          filter.setBaseExpression(regex);
          assertRawRequestRejected(query,
              raw.toBuilder().aliasFilters(Map.of("c", filter)).build());
        }
      } else {
        assertRawRequestRejected(query, raw);
      }
    }
    assertThatThrownBy(() -> MatchPlanInputs.Builder.class.getMethod("fixedEndSlot", Integer.class))
        .isInstanceOf(NoSuchMethodException.class);
  }

  private void assertRawRequestRejected(String query, MatchPlanInputs raw) {
    assertThatThrownBy(() -> new GremlinToMatchTranslator.TranslationResult(raw, List.of(),
        List.of(), "c", BoundaryOutputType.ELEMENT, Vertex.class, Map.of(SLOT, small.id()), true,
        ResultShaping.NONE, List.of(), Map.of(), request(SLOT)))
        .as(query).isInstanceOf(IllegalArgumentException.class)
        .hasMessage("A fixed-end translation takes only its RID binding");
  }

  @Test
  public void unexpectedRequestedPlanningExceptionStillCountsAsAnError() throws Exception {
    var db = db(graph);
    var cache = GremlinPlanCache.instance(db);
    cache.invalidate();
    var metrics = GremlinTranslationMetrics.of(db);
    var errors = metrics.getErrors();
    var declines = metrics.getDeclines();
    var attempts = metrics.getAttempts();
    var inputs = request(0);
    cache.beforeUncachedPlanning = (input, context) -> {
      throw new IllegalStateException("synthetic planning error");
    };
    try {
      var strategy = new GremlinToMatchStrategy(t -> translation(inputs, wrong.id(), 0),
          GremlinToMatchStrategy::buildPlanEntry, true);
      markRequestedExtraction(strategy, inputs, false);
      var query = graph.traversal().withoutStrategies(GremlinToMatchStrategy.class)
          .V(wrong.id()).out("FixedFirst");
      strategy.apply(query.asAdmin());
      assertThat(query.toList()).containsExactly(small);
      assertThat(metrics.getErrors()).isEqualTo(errors + 1);
      assertThat(metrics.getDeclines()).isEqualTo(declines);
      assertThat(metrics.getAttempts()).isEqualTo(attempts + 1);
    } finally {
      cache.beforeUncachedPlanning = null;
    }
  }

  @Test
  public void fixedEndFetchSnapshotsChangeableCoordinatesTogether() throws Exception {
    var db = db(graph);
    var first = (RID) small.id();
    var second = (RID) large.id();
    var mutable =
        spy(new ChangeableRecordId(first.getCollectionId(), first.getCollectionPosition()));
    // A writer changes both coordinates immediately after a split read reads the collection.
    doAnswer(invocation -> {
      mutable.setCollectionAndPosition(second.getCollectionId(), second.getCollectionPosition());
      return first.getCollectionId();
    }).when(mutable).getCollectionId();
    var entry = prepare(db, request(SLOT), mutable);
    try (var run = boundary(graph, entry.value, mutable, true)) {
      assertThat(drain(run)).containsExactlyElementsOf(literal(db, first));
      assertKeys(run.getPlan(), smallKeys);
    }
  }

  @Test
  public void requestedBuildCollectsAllKeysEvenBelowTheOrdinaryHashCap() throws Exception {
    var db = db(graph);
    var entry = prepare(db, request(SLOT), large.id());
    var cap = GlobalConfiguration.QUERY_MATCH_HASH_JOIN_THRESHOLD;
    var previous = cap.getValue();
    try {
      for (var limit : List.of(1, 0, -1)) {
        cap.setValue(limit);
        try (var run = boundary(graph, entry.value, large.id(), true)) {
          var rows = new ArrayList<String>();
          rows.add(run.next().get().id().toString());
          assertKeys(run.getPlan(), largeKeys);
          rows.addAll(drain(run));
          assertThat(rows).containsExactlyElementsOf(literal(db, large.id()));
        }
      }
    } finally {
      cap.setValue(previous);
    }
  }

  @Test
  public void requestFieldMatrixSeparatesPhysicalEntriesAndPreservesLiteralExecution()
      throws Exception {
    // A second route from small reaches a target through a middle record without "present".
    // Dropping the presence check changes both the excluded set and the surviving rows.
    var absent = graph.addVertex(T.label, "FixedMiddle");
    var target = graph.addVertex(T.label, "FixedTarget");
    absent.addEdge("FixedFirst", small);
    absent.addEdge("FixedSecond", target);
    session.createVertexClass("Middle");
    session.createEdgeClass("FixedSecondFixed");
    graph.tx().commit();
    var base = request(SLOT);
    var first = base.hops().getFirst();
    var last = base.hops().getLast();
    Map<String, List<OracleCase>> variants = Map.of(
        "candidateClass", List.of(new OracleCase(new FixedEndMatchRequest("FixedMiddle",
            base.hops(), SLOT), QUERY.replace("class:FixedTarget", "class:FixedMiddle"))),
        "hops", List.of(
            new OracleCase(new FixedEndMatchRequest("FixedTarget", List.of(last), SLOT),
                QUERY.replace(PATH, ".out('FixedFirst')")),
            // FixedSecond + FixedMiddle and FixedSecondFixed + Middle concatenate to the same text.
            hops(new Hop(Direction.IN, "FixedSecondFixed", "Middle", "present"), last,
                QUERY.replace("'FixedSecond'", "'FixedSecondFixed'")
                    .replace("class:FixedMiddle", "class:Middle"))),
        "direction", List.of(
            hops(new Hop(Direction.OUT, "FixedSecond", "FixedMiddle", "present"), last,
                QUERY.replace(".in(", ".out(")),
            hops(first, new Hop(Direction.IN, "FixedFirst", "FixedParent", "keep"),
                QUERY.replace(".out(", ".in("))),
        "edgeLabel", List.of(
            hops(new Hop(Direction.IN, "FixedFirst", "FixedMiddle", "present"), last,
                QUERY.replace("'FixedSecond'", "'FixedFirst'")),
            hops(first, new Hop(Direction.OUT, "FixedSecond", "FixedParent", "keep"),
                QUERY.replace("'FixedFirst'", "'FixedSecond'"))),
        "nodeClass", List.of(
            hops(new Hop(Direction.IN, "FixedSecond", "FixedParent", "present"), last,
                QUERY.replace("class:FixedMiddle", "class:FixedParent")),
            hops(first, new Hop(Direction.OUT, "FixedFirst", "FixedMiddle", "keep"),
                QUERY.replace("class:FixedParent", "class:FixedMiddle"))),
        "presenceProperty", List.of(
            hops(new Hop(Direction.IN, "FixedSecond", "FixedMiddle", null), last,
                QUERY.replace(", where:(present IS DEFINED)", "")),
            hops(first, new Hop(Direction.OUT, "FixedFirst", "FixedParent", null),
                QUERY.replace(", where:(keep IS DEFINED)", "")),
            hops(new Hop(Direction.IN, "FixedSecond", "FixedMiddle", "absent"), last,
                QUERY.replace("present IS DEFINED", "absent IS DEFINED")),
            hops(first, new Hop(Direction.OUT, "FixedFirst", "FixedParent", "absent"),
                QUERY.replace("keep IS DEFINED", "absent IS DEFINED")),
            hops(new Hop(Direction.IN, "FixedSecond", "FixedMiddle", null),
                new Hop(Direction.OUT, "FixedFirst", "FixedParent", "present"),
                QUERY.replace(", where:(present IS DEFINED)", "")
                    .replace("keep IS DEFINED", "present IS DEFINED"))),
        "slot", List.of(new OracleCase(request(0), QUERY)));
    var components = Stream.of(FixedEndMatchRequest.class, Hop.class)
        .flatMap(record -> Arrays.stream(record.getRecordComponents()))
        .map(RecordComponent::getName).toList();
    assertThat(variants.keySet()).as("variation keys must match the request and hop components")
        .containsExactlyInAnyOrderElementsOf(components);
    var baseline = new OracleCase(base, QUERY);
    for (var component : components) {
      var cases = variants.get(component);
      assertThat(cases).as("variations for %s", component).isNotEmpty();
      for (var variation : cases) {
        assertPhysicalPair(baseline, variation);
      }
    }
  }

  @Test
  public void absentAndVertexNamedEdgeLabelsMatchLiteralSql() throws Exception {
    var base = request(SLOT);
    for (var label : List.of("NoSuchFixedEdge", "FixedMiddle")) {
      assertPhysicalPair(new OracleCase(base, QUERY),
          hops(new Hop(Direction.IN, label, "FixedMiddle", "present"), base.hops().getLast(),
              QUERY.replace("'FixedSecond'", "'" + label + "'")));
    }
  }

  @Test
  public void physicalKeyFramesFieldsInTheNamedOrder() {
    // A consistent field permutation is still injective. Pin the order independently.
    assertThat(request(SLOT).physicalKey()).isEqualTo("FixedEnd/v1:11:FixedTarget4:2:"
        + "I11:FixedSecond11:FixedMiddle17:presentO10:FixedFirst11:FixedParent14:keep");
  }

  private record OracleCase(FixedEndMatchRequest request, String sql) {
  }

  private static OracleCase hops(Hop first, Hop last, String sql) {
    return new OracleCase(new FixedEndMatchRequest("FixedTarget", List.of(first, last), SLOT), sql);
  }

  private void assertPhysicalPair(OracleCase base, OracleCase variation) throws Exception {
    var db = db(graph);
    var cache = GremlinPlanCache.instance(db);
    for (var order : List.of(List.of(base, variation), List.of(variation, base))) {
      cache.invalidate();
      GremlinPlanCache.Entry<InternalExecutionPlan> previous = null;
      for (var arm : order) {
        var entry = prepare(db, arm.request(), small.id());
        assertThat(entry.sharedPlanTemplate).isTrue();
        assertThat(entry).as("physical entry for %s", arm.request()).isNotSameAs(previous);
        assertThat(prepare(db, arm.request(), small.id())).isSameAs(entry);
        previous = entry;
        var expectedKeys = new ArrayList<String>();
        var expectedRows = literal(db, arm.sql(), small.id(), expectedKeys);
        try (var run =
            boundary(graph, entry.value, Map.of(arm.request().slot(), small.id()), true)) {
          assertThat(drain(run)).as("literal rows for %s", arm.request())
              .containsExactlyElementsOf(expectedRows);
          assertKeys(run.getPlan(), expectedKeys);
        }
      }
    }
  }

  @Test
  public void descriptorRejectsInvalidNamesHopsAndSlotsAndSnapshotsItsList() {
    var request = request(SLOT);
    var hops = new ArrayList<>(request.hops());
    var copy = new FixedEndMatchRequest(request.candidateClass(), hops, SLOT);
    hops.clear();
    assertThat(copy).isEqualTo(request);
    assertThatThrownBy(() -> copy.hops().clear()).isInstanceOf(UnsupportedOperationException.class);
    for (var invalid : List.<Runnable>of(
        () -> new FixedEndMatchRequest("", request.hops(), SLOT),
        () -> new FixedEndMatchRequest("FixedTarget", List.of(), SLOT),
        () -> new FixedEndMatchRequest("FixedTarget", request.hops(), -1),
        () -> new Hop(Direction.IN, "", "FixedMiddle", null),
        () -> new Hop(Direction.IN, "FixedSecond", "", null),
        () -> new Hop(Direction.IN, "FixedSecond", "FixedMiddle", ""))) {
      assertThatThrownBy(invalid::run).isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  public void nonVertexOrAbsentClassesDeclineWithoutPublishing() {
    session.getSchema().createClass("FixedDocument");
    var db = db(graph);
    var cache = GremlinPlanCache.instance(db);
    var base = request(0);
    var first = base.hops().getFirst();
    var last = base.hops().getLast();
    var missing = new RecordId(((RID) small.id()).getCollectionId(), 9999);
    SoftAssertions.assertSoftly(softly -> {
      for (var name : List.of("FixedFirst", "FixedDocument", "NoSuchFixedTarget", "Bad:Class")) {
        for (var invalid : List.of(
            new FixedEndMatchRequest(name, base.hops(), 0),
            new FixedEndMatchRequest(base.candidateClass(), List.of(
                new Hop(first.direction(), first.edgeLabel(), name, first.presenceProperty()),
                last), 0),
            new FixedEndMatchRequest(base.candidateClass(), List.of(first,
                new Hop(last.direction(), last.edgeLabel(), name, last.presenceProperty())), 0))) {
          cache.invalidate();
          softly.check(() -> assertRequestedDecline(invalid, missing));
        }
      }
    });
  }

  @Test
  public void invalidCandidateDoesNotDisturbAnotherRequestsWarmTemplate() throws Exception {
    var db = db(graph);
    var cache = GremlinPlanCache.instance(db);
    var source = graph.traversal().withoutStrategies(GremlinToMatchStrategy.class);
    var base = request(0);
    var valid = new GremlinToMatchStrategy(t -> translation(base, small.id(), 0),
        GremlinToMatchStrategy::buildPlanEntry, true);
    var shape = new AtomicReference<GremlinShapeKey>();
    markRequestedExtraction(valid, base, true);
    var mark = valid.extractionObserver;
    valid.extractionObserver = extraction -> {
      mark.accept(extraction);
      shape.set(extraction.key());
    };
    var query = source.V(small.id()).out("FixedSecond");
    valid.apply(query.asAdmin());
    assertThat(query.id().toList()).extracting(Object::toString)
        .containsExactlyElementsOf(literal(db, small.id()));
    var template = GremlinPlanCache.getTranslation(shape.get(), db);
    var physical = cache.peekStored(base.physicalKey());
    assertThat(template).isNotNull();
    assertThat(physical).isNotNull();

    assertRequestedDecline(new FixedEndMatchRequest("Bad:Class", base.hops(), 0), small.id());
    assertThat(GremlinPlanCache.getTranslation(shape.get(), db)).isSameAs(template);
    assertThat(cache.peekStored(base.physicalKey())).isSameAs(physical);
  }

  @Test
  public void unsupportedPresencePropertyUsesRealTypedRefusal() {
    var base = request(0);
    var invalid = new FixedEndMatchRequest(base.candidateClass(), List.of(
        new Hop(Direction.IN, "FixedSecond", "FixedMiddle", "$x"), base.hops().getLast()), 0);
    assertRequestedDecline(invalid, wrong.id());
  }

  private void assertRequestedDecline(FixedEndMatchRequest request, Object parent) {
    var db = db(graph);
    var cache = GremlinPlanCache.instance(db);
    var source = graph.traversal().withoutStrategies(GremlinToMatchStrategy.class);
    // The fixture separates the bound parent from the native start in the missing-RID cases.
    var expected = source.V(wrong.id()).out("FixedFirst").toList();
    assertThat(expected).containsExactly(small);
    assertThat(source.V(large.id()).out("FixedFirst").toList()).isEmpty();
    var strategy = new GremlinToMatchStrategy(t -> translation(request, parent, 0),
        GremlinToMatchStrategy::buildPlanEntry, true);
    var shape = new AtomicReference<GremlinShapeKey>();
    markRequestedExtraction(strategy, request, false);
    var mark = strategy.extractionObserver;
    strategy.extractionObserver = extraction -> {
      mark.accept(extraction);
      shape.set(extraction.key());
    };
    var query = source.V(wrong.id()).out("FixedFirst");
    var metrics = GremlinTranslationMetrics.of(db);
    var attempts = metrics.getAttempts();
    var errors = metrics.getErrors();
    var declines = metrics.getDeclines();
    var successes = metrics.getSuccesses();
    strategy.apply(query.asAdmin());
    assertThat(query.toList()).as("%s native rows", request).containsExactlyElementsOf(expected);
    assertThat(metrics.getAttempts() - attempts).as("%s attempts", request).isOne();
    assertThat(metrics.getDeclines() - declines).as("%s declines", request).isOne();
    assertThat(metrics.getErrors() - errors).as("%s errors", request).isZero();
    assertThat(metrics.getSuccesses() - successes).as("%s successes", request).isZero();
    assertThat(shape.get()).isNotNull();
    assertThat(GremlinPlanCache.getTranslation(shape.get(), db)).as("%s translation", request)
        .isNull();
    assertThat(cache.peekStored(request.physicalKey())).as("%s physical", request).isNull();
  }

  @Test
  public void fixedEndSlotsPartitionPhysicalTemplatesAndBindIndependently() throws Exception {
    var db = db(graph);
    var requested = request(SLOT);
    var zeroSlot = request(0);
    var first = prepare(db, requested, small.id());
    var bindings = Map.<Object, Object>of(0, large.id());
    var second = prepare(db, zeroSlot, large.id());
    assertThat(first.sharedPlanTemplate).isTrue();
    assertThat(second.sharedPlanTemplate).isTrue();
    assertThat(second.value).isNotSameAs(first.value);
    try (var run = boundary(graph, second.value, bindings, true)) {
      assertThat(drain(run)).containsExactlyElementsOf(literal(db, large.id()));
      assertKeys(run.getPlan(), largeKeys);
    }
  }

  @Test
  public void missingOrNonRidBindingFailsBeforeTheFixedEndLoad() throws Exception {
    var entry = prepare(db(graph), request(SLOT), small.id());
    for (var bindings : List.of(Map.<Object, Object>of(), Map.<Object, Object>of(SLOT, "bad"))) {
      try (var run = boundary(graph, entry.value, bindings, true)) {
        assertThatThrownBy(run::hasNext).isInstanceOf(IllegalStateException.class)
            .hasMessage("A requested MATCH exclusion build needs its RID binding");
      }
    }
  }

  @Test
  public void resetAndNewPullRebuildTheSetForTheCurrentParent() throws Exception {
    var db = db(graph);
    var first = (RID) small.id();
    var second = (RID) large.id();
    var mutable = new ChangeableRecordId(first.getCollectionId(), first.getCollectionPosition());
    var entry = prepare(db, request(SLOT), mutable);
    try (var run = boundary(graph, entry.value, mutable, true)) {
      assertThat(drain(run)).containsExactlyElementsOf(literal(db, first));
      assertKeys(run.getPlan(), smallKeys);
      run.reset();
      mutable.setCollectionAndPosition(second.getCollectionId(), second.getCollectionPosition());
      assertThat(drain(run)).containsExactlyElementsOf(literal(db, second));
      assertKeys(run.getPlan(), largeKeys);
      assertThat(entry.value.getContext().getInputParameters()).isNullOrEmpty();
      assertThat(keys(entry.value)).isNull();
    }
  }

  @Test
  public void refusalDeclinesOnceAndAnUncacheablePlanExecutesPrivately() throws Exception {
    var db = db(graph);
    var cache = GremlinPlanCache.instance(db);
    cache.invalidate();
    var publications = new AtomicInteger();
    cache.afterPlanPublication = publications::incrementAndGet;
    cache.afterTranslationPublication = publications::incrementAndGet;
    var request = request(0);
    var metrics = GremlinTranslationMetrics.of(db);
    var source = graph.traversal().withoutStrategies(GremlinToMatchStrategy.class);
    var strategy = new GremlinToMatchStrategy(t -> translation(request, wrong.id(), 0),
        GremlinToMatchStrategy::buildPlanEntry, true);
    markRequestedExtraction(strategy, request, false);
    try {
      var before = metrics.getAttempts();
      var declines = metrics.getDeclines();
      var errors = metrics.getErrors();
      var query = source.V(wrong.id()).out("FixedFirst");
      // This start has a different native answer than a scan or an empty traversal.
      var nativeRows = source.V(wrong.id()).out("FixedFirst").toList();
      assertThat(nativeRows).containsExactly(small);
      assertThat(source.V(large.id()).out("FixedFirst").toList()).isEmpty();
      cache.beforeUncachedPlanning = (input, context) -> {
        throw new FixedEndPlanningException();
      };
      strategy.apply(query.asAdmin());
      assertThat(query.toList()).containsExactlyElementsOf(nativeRows);
      assertThat(metrics.getAttempts()).isEqualTo(before + 1);
      assertThat(metrics.getDeclines()).isEqualTo(declines + 1);
      assertThat(metrics.getErrors()).isEqualTo(errors);

      // Enter a tx-local schema during planning, after the physical lookup. The cache refuses
      // admission of the built plan while that schema is active.
      cache.beforeUncachedPlanning = (input, context) -> db.getSchema()
          .createClass("UnpublishedFixedTarget", db.getSchema().getClass("V"));
      var privateEntry = new AtomicReference<GremlinPlanCache.Entry<InternalExecutionPlan>>();
      var privateStrategy = new GremlinToMatchStrategy(t -> translation(request, small.id(), 0),
          (session, translation, scope) -> {
            var entry = GremlinToMatchStrategy.buildPlanEntry(session, translation, scope);
            privateEntry.set(entry);
            return entry;
          }, true);
      markRequestedExtraction(privateStrategy, request, false);
      var privateQuery = source.V(small.id()).out("FixedFirst");
      var success = metrics.getSuccesses();
      privateStrategy.apply(privateQuery.asAdmin());
      assertThat(db.getTxSchemaState()).isNotNull();
      assertThat(privateEntry.get().sharedPlanTemplate).isFalse();
      assertThat(privateQuery.asAdmin().getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
      var run = (YTDBMatchPlanStep<?, ?>) privateQuery.asAdmin().getStartStep();
      var rows = new ArrayList<String>();
      rows.add(privateQuery.next().id().toString());
      assertKeys(run.getPlan(), smallKeys);
      privateQuery.forEachRemaining(v -> rows.add(v.id().toString()));
      assertThat(rows).containsExactlyElementsOf(literal(db, small.id()));
      assertThat(metrics.getSuccesses()).isEqualTo(success + 1);
      assertThat(cache.peekStored(request.physicalKey())).isNull();
      assertThat(publications.get()).isZero();
    } finally {
      cache.afterPlanPublication = null;
      cache.afterTranslationPublication = null;
      cache.beforeUncachedPlanning = null;
      graph.tx().rollback();
    }
  }

  @Test
  public void crossUserCacheHitsRecheckMiddleVertexReadPolicyInBothOrders() throws Exception {
    installMiddleReadPolicy();
    try (var reader = youTrackDB.cachedPool(databaseName, readerUser, readerPassword).asGraph()) {
      var adminDb = db(graph);
      var cache = GremlinPlanCache.instance(adminDb);
      for (boolean readerFirst : List.of(false, true)) {
        cache.invalidate();
        GremlinPlanCache.Entry<InternalExecutionPlan> first = null;
        for (var current : readerFirst ? List.of(reader, graph) : List.of(graph, reader)) {
          var currentDb = db(current);
          var resident = prepare(currentDb, request(SLOT), small.id());
          assertThat(resident.sharedPlanTemplate).isTrue();
          if (first == null) {
            first = resident;
          } else {
            assertThat(resident).isSameAs(first);
          }
          var expected = nativeExclusionRows(current);
          var run = boundary(current, resident.value, small.id(), true);
          try {
            assertThat(drain(run)).containsExactlyElementsOf(expected);
            assertKeys(run.getPlan(), current == reader ? List.of() : smallKeys);
          } finally {
            run.close();
            current.tx().rollback();
          }
        }
      }
    }
  }

  @Test
  public void warmStrategySpliceUsesTheExecutingUsersReadPolicyInBothOrders() throws Exception {
    installMiddleReadPolicy();
    var cache = GremlinPlanCache.instance(db(graph));
    var walks = new AtomicInteger();
    var requested = request(0);
    var strategy = new GremlinToMatchStrategy(t -> {
      walks.incrementAndGet();
      return translation(requested, small.id(), 0);
    }, GremlinToMatchStrategy::buildPlanEntry, true);
    markRequestedExtraction(strategy, requested, true);
    try (var reader = youTrackDB.cachedPool(databaseName, readerUser, readerPassword).asGraph()) {
      for (var order : List.of(List.of(graph, reader), List.of(reader, graph))) {
        cache.invalidate();
        walks.set(0);
        InternalExecutionPlan template = null;
        for (var current : order) {
          try {
            var expected = nativeExclusionRows(current);
            var source = current.traversal().withoutStrategies(GremlinToMatchStrategy.class);
            var query = source.V(small.id()).out("FixedFirst");
            strategy.apply(query.asAdmin());
            template = assertSplicedRows(query, template, expected,
                current == reader ? List.of() : smallKeys);
          } finally {
            current.tx().rollback();
          }
        }
        assertThat(walks.get()).isOne();
      }
    }
  }

  @Test
  public void warmStrategySpliceBindsAllSixParentKinds() throws Exception {
    var db = db(graph);
    GremlinPlanCache.instance(db).invalidate();
    var temporary = graph.addVertex(T.label, "FixedParent", "keep", true);
    var newMiddle = graph.addVertex(T.label, "FixedMiddle", "present", true);
    var newTarget = graph.addVertex(T.label, "FixedTarget");
    newMiddle.addEdge("FixedFirst", temporary);
    newMiddle.addEdge("FixedSecond", newTarget);
    var temporaryId = (RID) temporary.id();
    assertThat(temporaryId.isPersistent()).isFalse();
    var missing = new RecordId(((RID) small.id()).getCollectionId(), 9999);
    var requested = request(0);
    var walks = new AtomicInteger();
    var strategy = new GremlinToMatchStrategy(t -> {
      walks.incrementAndGet();
      return translation(requested, small.id(), 0);
    }, GremlinToMatchStrategy::buildPlanEntry, true);
    markRequestedExtraction(strategy, requested, true);
    var mark = strategy.extractionObserver;
    var useTemporary = new AtomicBoolean();
    var frozenBindings = field(GremlinShapeEncoder.class, "frozenBindings");
    strategy.extractionObserver = extraction -> {
      mark.accept(extraction);
      if (useTemporary.get()) {
        // The start-ID harvester accepts persistent carriers only. Supply the temporary RID
        // in the same harvested slot to exercise the requested warm splice, not recognition.
        assertThat(extraction.bindings()).containsEntry(0, small.id());
        try {
          frozenBindings.set(extraction.encoder(), Map.of(0, temporaryId));
        } catch (IllegalAccessException failure) {
          throw new AssertionError(failure);
        }
      }
    };
    try {
      var source = graph.traversal().withoutStrategies(GremlinToMatchStrategy.class);
      var publisher = source.V(small.id()).out("FixedFirst");
      strategy.apply(publisher.asAdmin());
      var template = assertSplicedRows(publisher, null, literal(db, small.id()), smallKeys);
      for (var id : List.of(small.id(), large.id(), missing, wrong.id(), edge, temporaryId)) {
        useTemporary.set(id == temporaryId);
        var query = source.V(useTemporary.get() ? small.id() : id).out("FixedFirst");
        var expectedKeys = new ArrayList<String>();
        var expectedRows = literal(db, QUERY, id, expectedKeys);
        if (useTemporary.get()) {
          assertThat(expectedKeys).containsExactly(newTarget.id().toString());
        }
        strategy.apply(query.asAdmin());
        if (id.equals(edge)) {
          assertThat(query.asAdmin().getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
          var boundary = (YTDBMatchPlanStep<?, ?>) query.asAdmin().getStartStep();
          assertThat(boundary.getPlan()).isSameAs(template);
          assertThat(field(AbstractMatchPlanStep.class, "inputParameters").get(boundary))
              .isEqualTo(Map.of(requested.slot(), id));
          assertThatThrownBy(query::next).isExactlyInstanceOf(IllegalStateException.class)
              .hasMessage("Entity is not a vertex");
        } else {
          assertSplicedRows(query, template, expectedRows, expectedKeys, requested.slot(), id);
        }
      }
      assertThat(walks.get()).isOne();
    } finally {
      graph.tx().rollback();
    }
  }

  private static InternalExecutionPlan assertSplicedRows(GraphTraversal<Vertex, Vertex> query,
      InternalExecutionPlan expectedTemplate, List<String> expectedRows, List<String> expectedKeys)
      throws Exception {
    return assertSplicedRows(query, expectedTemplate, expectedRows, expectedKeys, -1, null);
  }

  private static InternalExecutionPlan assertSplicedRows(GraphTraversal<Vertex, Vertex> query,
      InternalExecutionPlan expectedTemplate, List<String> expectedRows, List<String> expectedKeys,
      int parentSlot, Object expectedParent) throws Exception {
    assertThat(query.asAdmin().getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
    var step = (YTDBMatchPlanStep<?, ?>) query.asAdmin().getStartStep();
    var template = step.getPlan();
    if (expectedTemplate != null) {
      assertThat(template).isSameAs(expectedTemplate);
    }
    try (step) {
      var rows = new ArrayList<String>();
      rows.add(query.next().id().toString());
      var execution = step.getPlan();
      if (expectedParent != null) {
        assertThat(execution).isNotSameAs(template);
        assertThat(execution.getContext().getInputParameters().get(parentSlot))
            .as("bound fixed-end parent record").isEqualTo(expectedParent);
      }
      assertKeys(execution, expectedKeys);
      query.forEachRemaining(vertex -> rows.add(vertex.id().toString()));
      assertThat(rows).containsExactlyElementsOf(expectedRows);
    }
    return template;
  }

  private void installMiddleReadPolicy() {
    session.activateOnCurrentThread();
    session.begin();
    var security = session.getSharedContext().getSecurity();
    var policy = security.createSecurityPolicy(session, "fixedMiddlePolicy");
    policy.setActive(true);
    policy.setReadRule("restricted IS NOT DEFINED");
    security.saveSecurityPolicy(session, policy);
    security.setSecurityPolicy(session, security.getRole(session, "reader"),
        "database.class.FixedMiddle", policy);
    session.commit();
  }

  private List<String> nativeExclusionRows(YTDBGraph current) {
    var source = current.traversal().withoutStrategies(GremlinToMatchStrategy.class);
    return source.V(small.id()).hasLabel("FixedParent").where(__.properties("keep"))
        .in("FixedFirst").hasLabel("FixedMiddle").where(__.properties("present"))
        .order().by("present").out("FixedSecond").dedup().aggregate("excluded").fold()
        .flatMap(__.V().hasLabel("FixedTarget").where(P.without("excluded")))
        .id().toList().stream().map(Object::toString).toList();
  }

  private static void markRequestedExtraction(GremlinToMatchStrategy strategy,
      FixedEndMatchRequest request, boolean distinctKey) {
    strategy.extractionObserver = extraction -> {
      // The fixture reuses start-ID harvesting. Its meaning and, for normal use,
      // its structural identity are distinct from an ordinary forced start.
      var encoder = extraction.encoder();
      encoder.fixedEndRequest = request;
      if (distinctKey) {
        encoder.appendToken("test-forward-build");
      }
    };
  }

  private static FixedEndMatchRequest request(int slot) {
    return new FixedEndMatchRequest("FixedTarget", List.of(
        new Hop(Direction.IN, "FixedSecond", "FixedMiddle", "present"),
        new Hop(Direction.OUT, "FixedFirst", "FixedParent", "keep")), slot);
  }

  private static MatchPlanInputs ordinaryInputs(String query) throws Exception {
    var sql = parse(query.formatted(""));
    var positive = sql.getMatchExpressions().getFirst();
    var pattern = new Pattern();
    pattern.addExpression(positive);
    var filters = new HashMap<String, SQLWhereClause>();
    if (positive.getOrigin().getFilter() != null) {
      filters.put("c", positive.getOrigin().getFilter());
    }
    return MatchPlanInputs.builder(pattern).matchExpressions(sql.getMatchExpressions())
        .aliasClasses(Map.of("c", positive.getOrigin().getClassName(null)))
        .aliasFilters(filters).limit(sql.getLimit())
        .notMatchExpressions(sql.getNotMatchExpressions())
        .returnItems(sql.getReturnItems()).returnAliases(sql.getReturnAliases())
        .returnNestedProjections(sql.getReturnNestedProjections()).build();
  }

  private static SQLMatchStatement parse(String query) throws Exception {
    return (SQLMatchStatement) new YouTrackDBSql(new ByteArrayInputStream(
        query.getBytes(StandardCharsets.UTF_8))).parse();
  }

  private static GremlinPlanCache.Entry<InternalExecutionPlan> prepare(DatabaseSessionEmbedded db,
      FixedEndMatchRequest request, Object id) {
    var cache = GremlinPlanCache.instance(db);
    cache.prepare(db);
    return GremlinToMatchStrategy.buildPlanEntry(db, translation(request, id, request.slot()),
        new GremlinToMatchStrategy.CacheScope(cache.getGeneration(), true, db));
  }

  private static GremlinToMatchTranslator.TranslationResult translation(
      FixedEndMatchRequest request,
      Object id, int slot) {
    assertThat(request.slot()).isEqualTo(slot);
    return GremlinToMatchTranslator.TranslationResult.fixedEnd(request, id);
  }

  private static DatabaseSessionEmbedded db(YTDBGraph source) {
    var tx = ((YTDBGraphInternal) source).tx();
    tx.readWrite();
    return tx.getDatabaseSession();
  }

  private static YTDBMatchPlanStep<Vertex, Vertex> boundary(YTDBGraph source,
      InternalExecutionPlan plan, Object id, boolean shared) {
    return boundary(source, plan, Map.of(SLOT, id), shared);
  }

  private static YTDBMatchPlanStep<Vertex, Vertex> boundary(YTDBGraph source,
      InternalExecutionPlan plan, Map<Object, Object> bindings, boolean shared) {
    return new YTDBMatchPlanStep<>(source.traversal().V().asAdmin(), Vertex.class, plan, "c",
        BoundaryOutputType.ELEMENT, bindings, ResultShaping.NONE, shared);
  }

  private static List<String> drain(YTDBMatchPlanStep<Vertex, Vertex> step) {
    var rows = new ArrayList<String>();
    while (step.hasNext()) {
      rows.add(step.next().get().id().toString());
    }
    return rows;
  }

  private static List<String> literal(DatabaseSessionEmbedded db, Object id) throws Exception {
    return literal(db, QUERY, id);
  }

  private static List<String> literal(DatabaseSessionEmbedded db, String query, Object id)
      throws Exception {
    return literal(db, query, id, null);
  }

  private static List<String> literal(DatabaseSessionEmbedded db, String query, Object id,
      List<String> excluded) throws Exception {
    var create =
        MatchExecutionPlanner.class.getDeclaredMethod("createExecutionPlanWithForwardBuild",
            com.jetbrains.youtrackdb.internal.core.command.CommandContext.class, boolean.class);
    create.setAccessible(true);
    var ctx = new BasicCommandContext(db);
    var plan = (InternalExecutionPlan) create.invoke(
        new MatchExecutionPlanner(parse(query.formatted(", rid:" + id))), ctx, false);
    var rows = new ArrayList<String>();
    var stream = plan.start();
    try {
      while (stream.hasNext(ctx)) {
        rows.add(stream.next(ctx).getVertex("c").getIdentity().toString());
      }
      if (excluded != null) {
        for (var key : keys(plan)) {
          var rendered = key.toString();
          excluded.add(rendered.substring("JoinKey[".length(), rendered.length() - 1));
        }
      }
      return rows;
    } finally {
      stream.close(ctx);
      plan.close();
    }
  }

  private static Set<?> keys(InternalExecutionPlan plan) throws Exception {
    var hash = plan.getSteps().stream()
        .filter(step -> step.getClass().getSimpleName().equals("HashJoinMatchStep"))
        .findFirst().orElseThrow();
    return (Set<?>) field(hash.getClass(), "hashSet").get(hash);
  }

  private static void assertKeys(InternalExecutionPlan plan, List<String> expected)
      throws Exception {
    var keys = keys(plan);
    assertThat(keys).isNotNull();
    assertThat(keys.stream().map(Object::toString)).containsExactlyInAnyOrderElementsOf(
        expected.stream().map(id -> "JoinKey[" + id + "]").toList());
  }

  private static Field field(Class<?> type, String name) {
    try {
      var field = type.getDeclaredField(name);
      field.setAccessible(true);
      return field;
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError(failure);
    }
  }
}
