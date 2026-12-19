package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.core.gremlin.GraphBaseTest;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.step.sideeffect.YTDBGraphStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.YTDBStrategyUtil;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.optimization.YTDBGraphStepStrategy;
import com.jetbrains.youtrackdb.internal.core.metadata.PrivatePreparationSchemaScope;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass.INDEX_TYPE;
import com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntPredicate;
import org.apache.tinkerpop.gremlin.process.traversal.P;
import org.apache.tinkerpop.gremlin.process.traversal.Pop;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.decoration.RequirementsStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.optimization.RepeatUnrollStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.traverser.TraverserRequirement;
import org.apache.tinkerpop.gremlin.structure.T;
import org.assertj.core.api.SoftAssertions;
import org.junit.Before;
import org.junit.Test;

/** Private preparation tests assert cuts and work independently of result fallback. */
public class PrivatePrefixDiscoveryTest extends GraphBaseTest {

  private final List<Integer> recognitions = new ArrayList<>();
  private final AtomicInteger builds = new AtomicInteger();
  private InternalExecutionPlan plan;

  @Before
  public void enableTranslator() {
    var session = YTDBStrategyUtil.resolveYtdbSession(graph.traversal().V().asAdmin());
    session.getConfiguration().setValue(
        GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED, true);
    plan = mock(InternalExecutionPlan.class);
    when(plan.getSteps()).thenReturn(List.of());
  }

  private PrivatePrefixDiscovery discovery() {
    return discovery(-1, false);
  }

  private PrivatePrefixDiscovery discovery(int declinedSize, boolean failBuild) {
    return new PrivatePrefixDiscovery((traversal, inputs, observer) -> {
      if (observer == null) {
        recognitions.add(traversal.getSteps().size());
      }
      var result = GremlinStepWalker.production().walkObserved(traversal, inputs, observer);
      return observer == null && traversal.getSteps().size() == declinedSize ? null : result;
    }, (session, translation, scope) -> {
      builds.incrementAndGet();
      assertThat(scope.eligible).isFalse();
      if (failBuild) {
        throw new IllegalStateException("build fixture");
      }
      return GremlinPlanCache.Entry.owned(plan, scope.generation);
    });
  }

  private PrivatePrefixDiscovery.Outcome run(PrivatePrefixDiscovery discovery,
      Traversal.Admin<?, ?> traversal, IntPredicate admission) {
    var safety = QuerySafetyAdmission.prepare(traversal);
    assertThat(safety.reason()).isEqualTo(QuerySafetyAdmission.Reason.SAFE);
    var evidence = QuerySafetyAdmission.stored(traversal);
    var result = discovery.discover(traversal, safety, admission);
    // Prefix recognition never replaces or prepares the root's safety evidence.
    assertThat(QuerySafetyAdmission.stored(traversal)).isSameAs(evidence);
    return result;
  }

  /** A selected standalone plan is discarded under its marker if pin release fails. */
  @Test
  public void standaloneReleaseFailureClosesSelectedPlanAndPreservesCleanupEvidence() {
    var real = YTDBStrategyUtil.resolveYtdbSession(graph.traversal().V().asAdmin());
    var db = spy(real);
    var metadata = spy(real.getMetadata());
    org.mockito.Mockito.doReturn(metadata).when(db).getMetadata();
    var primary = new AssertionError("standalone release");
    var cleanup = new IllegalStateException("standalone discard");
    org.mockito.Mockito.doAnswer(call -> {
      call.callRealMethod();
      throw primary;
    }).when(metadata).clearThreadLocalSchemaSnapshot();
    org.mockito.Mockito.doAnswer(call -> {
      assertThat(com.jetbrains.youtrackdb.internal.core.metadata.PrivatePreparationSchemaScope
          .isActive(db)).isTrue();
      throw cleanup;
    }).when(plan).close();
    try (var strategy = org.mockito.Mockito.mockStatic(GremlinToMatchStrategy.class,
        org.mockito.Mockito.CALLS_REAL_METHODS)) {
      strategy.when(() -> GremlinToMatchStrategy.resolveSessionIfEnabled(
          org.mockito.ArgumentMatchers.any())).thenReturn(db);
      org.assertj.core.api.Assertions.assertThatThrownBy(() -> run(discovery(),
          graph.traversal().V().out("knows").optional(__.out("unused")).asAdmin(), cut -> true))
          .isSameAs(primary).hasSuppressedException(cleanup);
      verify(plan).close();
      assertThat(metadata.getThreadLocalSchemaSnapshotPinCount()).isZero();
      assertThat(com.jetbrains.youtrackdb.internal.core.metadata.PrivatePreparationSchemaScope
          .isActive(db)).isFalse();
    }
  }

  /** Latest completed unit wins, owns one private plan, and leaves original steps unchanged. */
  @Test
  public void longestCutUsesOneFreshRecognitionAndOneBuild() {
    var traversal = graph.traversal().V().out("knows").out("created")
        .optional(__.out("unused")).asAdmin();
    var steps = List.copyOf(traversal.getSteps());
    try (var outcome = run(discovery(), traversal, cut -> true)) {
      assertThat(outcome.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
      assertThat(outcome.cut()).isEqualTo(3);
      assertThat(recognitions).containsExactly(3);
      assertThat(builds.get()).isEqualTo(1);
      assertThat(outcome.plan()).isSameAs(plan);
      assertThat(traversal.getSteps()).containsExactlyElementsOf(steps);
    }
    verify(plan).close();
  }

  /** A failed longer candidate cannot contaminate the shorter candidate or a later invocation. */
  @Test
  public void failedCandidateAndNextInvocationHaveFreshState() {
    var discovery = discovery(3, false);
    for (int invocation = 0; invocation < 2; invocation++) {
      var traversal = graph.traversal().V().out("knows").out("created")
          .optional(__.out("unused")).asAdmin();
      try (var outcome = run(discovery, traversal, cut -> true)) {
        assertThat(outcome.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
        assertThat(outcome.cut()).isEqualTo(2);
        assertThat(outcome.translation().boundaryAlias()).isEqualTo("$g2m_anon_0");
      }
    }
    assertThat(recognitions).containsExactly(3, 2, 3, 2);
    assertThat(builds.get()).isEqualTo(2);
  }

  /** Multi-step edge units and transparent barriers offer only completed root positions. */
  @Test
  public void multiStepAndTransparentUnitsKeepLiteralCuts() {
    var shapes = List.of(
        graph.traversal().V().outE("knows").inV().optional(__.out()),
        graph.traversal().V().barrier().out("knows").optional(__.out()),
        graph.traversal().V().barrier().outE("knows").inV()
            .out("created").optional(__.out("unused")));
    var cuts = List.of(3, 3, 5);
    for (int i = 0; i < shapes.size(); i++) {
      try (var outcome = run(discovery(), shapes.get(i).asAdmin(), cut -> true)) {
        assertThat(outcome.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
        assertThat(outcome.cut()).isEqualTo(cuts.get(i));
      }
    }
    assertThat(recognitions).containsExactly(3, 3, 5);
    assertThat(builds.get()).isEqualTo(3);
  }

  /** Observed completions settle a deferred hop, but neither sorted prefix reaches a build. */
  @Test
  public void deferredHopLimitIsOverReportedCompletions() {
    var shapes = List.of(
        graph.traversal().V().order().by("name").out("knows").optional(__.out()),
        graph.traversal().V().order().by("name").out("knows").values("name")
            .optional(__.is(P.eq("unused"))));
    var lastCompletions = List.of(2, 4);
    for (int i = 0; i < shapes.size(); i++) {
      var root = shapes.get(i).asAdmin();
      var completions = new ArrayList<Integer>();
      GremlinStepWalker.production().walkObserved(root, GremlinStepWalker.WalkInputs.capture(root),
          completions::add);
      assertThat(completions.getLast()).isEqualTo(lastCompletions.get(i));
      try (var outcome = run(discovery(), root, cut -> true)) {
        assertThat(outcome.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.PREFIX_SORT);
      }
    }
    assertThat(recognitions).isEmpty();
    assertThat(builds.get()).isZero();
  }

  /** Replaced scalar and positional fixtures cannot build a plan at their previous cuts. */
  @Test
  public void oldScalarAndPositionFixturesRefuseBeforeBuilding() {
    var scalar = graph.traversal().V().out("knows").values("name")
        .optional(__.is(P.eq("unused"))).asAdmin();
    var position = graph.traversal().V().limit(10).optional(__.out()).asAdmin();
    assertThat(run(discovery(), scalar, cut -> cut == 3).reason())
        .isEqualTo(PrivatePrefixDiscovery.Reason.UNSUPPORTED_OUTPUT);
    assertThat(run(discovery(), position, cut -> cut == 2).reason())
        .isEqualTo(PrivatePrefixDiscovery.Reason.PREFIX_POSITION);
    assertThat(recognitions).isEmpty();
    assertThat(builds.get()).isZero();
  }

  /** Increasing runs of non-element cuts require no fresh recognition of any prefix. */
  @Test
  public void nonElementCutSearchDoesNotRecognizeEachPrefix() {
    var work = new ArrayList<List<?>>();
    for (String kind : List.of("count", "valueMap", "values")) {
      var reason = kind.equals("valueMap") ? PrivatePrefixDiscovery.Reason.MAP_OUTPUT
          : PrivatePrefixDiscovery.Reason.UNSUPPORTED_OUTPUT;
      for (int size : List.of(24, 48)) {
        var root = nonElementCuts(kind, size);
        try (var refused = run(discovery(), root, cut -> cut > 1)) {
          assertThat(refused.reason()).isEqualTo(reason);
          assertThat(refused.plan()).isNull();
        }
        work.add(List.of(kind, size, recognitions.size(),
            recognitions.stream().mapToInt(Integer::intValue).sum()));
        recognitions.clear();
      }
    }
    assertThat(builds).hasValue(0);
    assertThat(work).containsExactly(
        List.of("count", 24, 0, 0), List.of("count", 48, 0, 0),
        List.of("valueMap", 24, 0, 0), List.of("valueMap", 48, 0, 0),
        List.of("values", 24, 0, 0), List.of("values", 48, 0, 0));
  }

  /** A refused longer count cut does not hide the eligible element cut at V(). */
  @Test
  public void structurallyRefusedCountDoesNotHideShorterElementCut() {
    try (var selected = run(discovery(), nonElementCuts("count", 4), cut -> true)) {
      assertThat(selected.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
      assertThat(selected.cut()).isEqualTo(1);
      assertThat(selected.plan()).isNotNull();
    }
    assertThat(builds).hasValue(1);
    assertThat(recognitions).containsExactly(1);
  }

  /** An unknown structural output may trigger one effective refusal, not a retry at every cut. */
  @Test
  public void effectiveOutputRefusalTerminatesCutSearch() {
    var root = graph.traversal().V().unfold().optional(__.is(P.eq("unused"))).asAdmin();
    assertThat(new SuffixAdmissionFacts(root).reason(2)).isNull();
    try (var refused = run(discovery(), root, cut -> true)) {
      assertThat(refused.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.UNSUPPORTED_OUTPUT);
      assertThat(refused.plan()).isNull();
    }
    assertThat(recognitions).containsExactly(2);
    assertThat(builds).hasValue(0);
  }

  @Test
  public void structuralOutputFactsAgreeWithEffectiveWalkerOutput() {
    var session = YTDBStrategyUtil.resolveYtdbSession(graph.traversal().V().asAdmin());
    var person = session.createVertexClass("CandidatePerson");
    person.createProperty("age", PropertyType.INTEGER);
    person.createProperty("name", PropertyType.STRING);
    session.createEdgeClass("knows");
    SoftAssertions.assertSoftly(softly -> {
      for (boolean hop : List.of(false, true)) {
        checkOutput(softly, outputContext(hop).valueMap("name"), true,
            PrivatePrefixDiscovery.Reason.MAP_OUTPUT);
        checkOutput(softly, outputContext(hop).elementMap("name"), true,
            PrivatePrefixDiscovery.Reason.MAP_OUTPUT);
        checkOutput(softly, outputContext(hop).project("name").by("name"), true,
            PrivatePrefixDiscovery.Reason.MAP_OUTPUT);
        checkOutput(softly, outputContext(hop).select(Pop.last, "origin", "target"), true,
            PrivatePrefixDiscovery.Reason.MAP_OUTPUT,
            PrivatePrefixDiscovery.Reason.NATIVE_MAP_SCOPE);
        checkOutput(softly, outputContext(hop).select(Pop.last, "origin").by("name"), true,
            PrivatePrefixDiscovery.Reason.MAP_OUTPUT,
            PrivatePrefixDiscovery.Reason.NATIVE_MAP_SCOPE);
        checkOutput(softly, outputContext(hop).group().by("name").by(__.count()), true,
            PrivatePrefixDiscovery.Reason.MAP_OUTPUT);
        checkOutput(softly, outputContext(hop).groupCount().by("name"), true,
            PrivatePrefixDiscovery.Reason.MAP_OUTPUT);
        checkOutput(softly, outputContext(hop).count(), true,
            PrivatePrefixDiscovery.Reason.UNSUPPORTED_OUTPUT);
        checkOutput(softly, outputContext(hop).values("age"), true,
            PrivatePrefixDiscovery.Reason.UNSUPPORTED_OUTPUT);
        checkOutput(softly, outputContext(hop).values("age", "name"), true,
            PrivatePrefixDiscovery.Reason.UNSUPPORTED_OUTPUT);
        checkOutput(softly, outputContext(hop).values("age").sum(), true,
            PrivatePrefixDiscovery.Reason.UNSUPPORTED_OUTPUT);
        checkOutput(softly, outputContext(hop).values("age").min(), true,
            PrivatePrefixDiscovery.Reason.UNSUPPORTED_OUTPUT);
        checkOutput(softly, outputContext(hop).values("age").max(), true,
            PrivatePrefixDiscovery.Reason.UNSUPPORTED_OUTPUT);
        checkOutput(softly, outputContext(hop).values("age").mean(), true,
            PrivatePrefixDiscovery.Reason.UNSUPPORTED_OUTPUT);
        checkOutput(softly, outputContext(hop).valueMap("name").barrier(), true,
            PrivatePrefixDiscovery.Reason.MAP_OUTPUT);
        checkOutput(softly, outputContext(hop).count().barrier(), true,
            PrivatePrefixDiscovery.Reason.UNSUPPORTED_OUTPUT);
      }
      checkOutput(softly, graph.traversal().V().hasLabel("CandidatePerson").as("origin")
          .select(Pop.last, "origin").fold(), false, PrivatePrefixDiscovery.Reason.MAP_OUTPUT);
      checkOutput(softly, graph.traversal().V().out("knows").fold(), false,
          PrivatePrefixDiscovery.Reason.UNSUPPORTED_OUTPUT);
    });
  }

  private GraphTraversal<?, ?> outputContext(boolean hop) {
    var source = graph.traversal().V().as("origin").hasLabel("CandidatePerson");
    return (hop ? source.out("knows") : source.has("age", 29)).as("target");
  }

  private static void checkOutput(SoftAssertions softly, GraphTraversal<?, ?> prefix,
      boolean predicted, PrivatePrefixDiscovery.Reason expected) {
    checkOutput(softly, prefix, predicted, expected, predicted ? expected : null);
  }

  private static void checkOutput(SoftAssertions softly, GraphTraversal<?, ?> prefix,
      boolean predicted, PrivatePrefixDiscovery.Reason expected,
      PrivatePrefixDiscovery.Reason structural) {
    String description = prefix.toString();
    var traversal = prefix.asAdmin();
    var session = YTDBStrategyUtil.resolveYtdbSession(traversal);
    try (var scope = PrivatePreparationSchemaScope.open(session)) {
      var inputs = GremlinStepWalker.WalkInputs.capture(traversal);
      var translation = GremlinStepWalker.production().walkObserved(traversal, inputs, null);
      softly.assertThat(translation).as(description).isNotNull();
      if (translation == null) {
        return;
      }
      var effective = SuffixAdmission.output(translation.outputType(), translation.shaping());
      softly.assertThat(effective).as("effective %s", description).isEqualTo(expected);
      int cut = traversal.getSteps().size();
      prefix.optional(__.is("unused"));
      var facts = new SuffixAdmissionFacts(traversal);
      softly.assertThat(facts.predictedOutputRefusal(cut))
          .as("predicted output %s, effective %s", description, effective)
          .isEqualTo(predicted ? effective : null);
      softly.assertThat(facts.reason(cut)).as("structural %s", description).isEqualTo(structural);
    }
  }

  private Traversal.Admin<?, ?> nonElementCuts(String kind, int size) {
    org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal<?, ?> query =
        graph.traversal().V();
    for (int i = 0; i < size; i++) {
      query = switch (kind) {
        case "count" -> query.count();
        case "valueMap" -> query.valueMap("age");
        default -> query.values("next");
      };
    }
    return query.optional(__.is(P.eq("unused"))).asAdmin();
  }

  /** Every filter in an open native source run folds, but a transparent barrier closes it. */
  @Test
  public void foldCutsAgreeWithNativePreparation() {
    var traversal = graph.traversal().V().hasLabel("Person").barrier()
        .has("name", "marko").asAdmin();
    traversal.addStep(2, __.has("age", 29).asAdmin().getStartStep().clone());
    var rules = new PartialCutRules(traversal.getSteps());
    assertThat(rules.splitsFold(1)).isTrue();
    assertThat(rules.splitsFold(2)).isTrue();
    assertThat(rules.splitsFold(3)).isFalse();
    assertThat(rules.splitsFold(4)).isFalse();
    YTDBGraphStepStrategy.instance().apply(traversal);
    var source = (YTDBGraphStep<?, ?>) traversal.getStartStep();
    assertThat(source.getHasContainers()).hasSize(2);
    assertThat(traversal.getSteps()).hasSize(3);
    var laterSource = graph.traversal().V().barrier().V().has("name", "marko").asAdmin();
    assertThat(new PartialCutRules(laterSource.getSteps()).splitsFold(3)).isTrue();
  }

  /** Consecutive suffix orders both read labels before the cut, not only the preceding sort. */
  @Test
  public void orderCollationDependenciesCrossConsecutiveSorts() {
    var traversal = graph.traversal().V().hasLabel("Person").order().by("age")
        .order().by("name").optional(__.out()).asAdmin();
    var rules = new PartialCutRules(traversal.getSteps());
    assertThat(rules.splitsOrder(1)).isTrue();
    assertThat(rules.splitsOrder(2)).isTrue();
    assertThat(rules.splitsOrder(3)).isTrue();
    assertThat(rules.splitsOrder(4)).isFalse();
    try (var outcome = run(discovery(), traversal, cut -> cut == 3)) {
      assertThat(outcome.plan()).isNull();
    }
    assertThat(recognitions).isEmpty();
    assertThat(builds.get()).isZero();
  }

  /** Native class resolution crosses both sorts and a scalar projection at the refused cuts. */
  @Test
  public void collationCutsCrossCheckNativeProducerResolution() {
    var session = YTDBStrategyUtil.resolveYtdbSession(graph.traversal().V().asAdmin());
    ModernGraphFixture.seed(graph, session);
    session = YTDBStrategyUtil.resolveYtdbSession(graph.traversal().V().asAdmin());
    var schema = session.getMetadata().getImmutableSchemaSnapshot();
    var queries = List.of(
        graph.traversal().V().hasLabel("Person").order().by("age").order().by("name"),
        graph.traversal().V().hasLabel("Person").values("name").order());
    for (var query : queries) {
      var traversal = query.asAdmin();
      var rules = new PartialCutRules(traversal.getSteps());
      var nativeClasses =
          com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.optimization.YTDBOrderCollationStrategy
              .orderedClasses(schema, traversal.getEndStep());
      assertThat(nativeClasses).extracting(c -> c.getName()).containsExactly("Person");
      for (int cut = 1; cut < traversal.getSteps().size(); cut++) {
        assertThat(rules.splitsOrder(cut)).isTrue();
      }
      var suffix = traversal.clone();
      suffix.removeStep(0);
      suffix.removeStep(0);
      assertThat(
          com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.optimization.YTDBOrderCollationStrategy
              .orderedClasses(schema, suffix.getEndStep()))
          .isNotEqualTo(nativeClasses);
    }
  }

  /** Endpoint inference reads the edge producer, but the walker never offers an interior edge cut. */
  @Test
  public void endpointCollationBackWalkStaysInsideCompletedEdgeUnit() {
    var session = YTDBStrategyUtil.resolveYtdbSession(graph.traversal().V().asAdmin());
    ModernGraphFixture.seed(graph, session);
    session = YTDBStrategyUtil.resolveYtdbSession(graph.traversal().V().asAdmin());
    var person = session.getSchema().getClass("Person");
    var edge = session.getSchema().getClass("knows");
    edge.getProperty("in").setLinkedClass(person);
    edge.getProperty("out").setLinkedClass(person);
    graph.tx().commit();
    session = YTDBStrategyUtil.resolveYtdbSession(graph.traversal().V().asAdmin());
    var schema = session.getMetadata().getImmutableSchemaSnapshot();
    var queries = List.of(
        graph.traversal().V().outE("knows").has("weight", 1.0d).inV().order().by("name"),
        graph.traversal().V().outE("knows").has("weight", 1.0d).outV().order().by("name"),
        graph.traversal().V().outE("knows").has("weight", 1.0d).otherV().order().by("name"));
    for (var query : queries) {
      var traversal = query.asAdmin();
      var classes =
          com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.optimization.YTDBOrderCollationStrategy
              .orderedClasses(schema, traversal.getEndStep());
      assertThat(classes).extracting(c -> c.getName()).containsExactly("Person");
      var completions = new ArrayList<Integer>();
      GremlinStepWalker.production().walkObserved(traversal,
          GremlinStepWalker.WalkInputs.capture(traversal), completions::add);
      assertThat(completions).contains(4).doesNotContain(2, 3);
      // The completed endpoint is before the sort, whose collation still needs that endpoint.
      assertThat(new PartialCutRules(traversal.getSteps()).splitsOrder(4)).isTrue();
      var suffix = traversal.clone();
      for (int i = 0; i < 4; i++) {
        suffix.removeStep(0);
      }
      assertThat(
          com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.optimization.YTDBOrderCollationStrategy
              .orderedClasses(schema, suffix.getEndStep()))
          .isNotEqualTo(classes);
    }
  }

  /** The registered strategy order fixes RID tie-breaks on the whole traversal before selection. */
  @Test
  public void ridTieBreakRunsBeforeTranslationSelection() {
    var strategies = graph.traversal().V().asAdmin().getStrategies().toList();
    var classes = strategies.stream().map(Object::getClass).toList();
    assertThat(classes.indexOf(
        com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.optimization.YTDBOrderRidTieBreakStrategy.class))
        .isNotNegative().isLessThan(classes.indexOf(GremlinToMatchStrategy.class));
  }

  /** A production warm call performs one token emission, lookup and safety check without extraction. */
  @Test
  public void productionWarmCallKeepsExactPreparationCounts() {
    var session = YTDBStrategyUtil.resolveYtdbSession(graph.traversal().V().asAdmin());
    ModernGraphFixture.seed(graph, session);
    session = YTDBStrategyUtil.resolveYtdbSession(graph.traversal().V().asAdmin());
    var cache = GremlinPlanCache.instance(session);
    cache.invalidate();
    GremlinToMatchStrategy.instance().apply(graph.traversal().V().has("age", 29).asAdmin());
    var warm = graph.traversal().V().has("age", 32).asAdmin();
    var extractions = new AtomicInteger();
    var counters = new GremlinShapeBuffer.Counters();
    GremlinShapeBuffer.startCounting(counters);
    var cacheSpy = spy(cache);
    var safetyChecks = new AtomicInteger();
    long hits = cache.getTranslationHits();
    try (var walker = org.mockito.Mockito.mockStatic(GremlinStepWalker.class, invocation -> {
      if (invocation.getMethod().getName().equals("extractShape")) {
        extractions.incrementAndGet();
      }
      return invocation.callRealMethod();
    }); var plans = org.mockito.Mockito.mockStatic(GremlinPlanCache.class, invocation -> {
      if (invocation.getMethod().getName().equals("instance")) {
        return cacheSpy;
      }
      return invocation.callRealMethod();
    }); var safety = org.mockito.Mockito.mockStatic(QuerySafetyAdmission.class, invocation -> {
      if (invocation.getMethod().getName().equals("prepare")) {
        safetyChecks.incrementAndGet();
      }
      return invocation.callRealMethod();
    })) {
      GremlinToMatchStrategy.instance().apply(warm);
    } finally {
      GremlinShapeBuffer.stopCounting();
    }
    assertThat(counters.emissions).isEqualTo(1);
    assertThat(counters.extractions).isZero();
    assertThat(counters.bindingMaps).isZero();
    assertThat(counters.contributions).isZero();
    assertThat(cacheSpy.getTranslationHits()).isEqualTo(hits + 1);
    assertThat(extractions.get()).isZero();
    verify(cacheSpy).getTranslationEntry(org.mockito.ArgumentMatchers.any(),
        org.mockito.ArgumentMatchers.any(),
        org.mockito.ArgumentMatchers.any(GremlinToMatchStrategy.CacheScope.class));
    assertThat(safetyChecks.get()).isEqualTo(1);
  }

  /** Root union candidates cost no fresh recognition or build when earlier cuts lack admission. */
  @Test
  public void rootUnionIsRefusedStructurally() {
    var traversal = graph.traversal().V().union(__.out("knows"), __.out("created"))
        .optional(__.out()).asAdmin();
    try (var outcome = run(discovery(), traversal, cut -> cut >= 2)) {
      assertThat(outcome.plan()).isNull();
    }
    assertThat(recognitions).isEmpty();
    assertThat(builds.get()).isZero();
  }

  /** RID-bearing accepted prefixes terminate without a plan, even if an earlier prefix exists. */
  @Test
  public void identifiersNeverReachPlanBuilding() {
    var traversal = graph.traversal().V("#12:0").out("knows").optional(__.out()).asAdmin();
    try (var outcome = run(discovery(2, false), traversal, cut -> true)) {
      assertThat(outcome.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.RECORD_IDENTIFIERS);
    }
    assertThat(recognitions).isEmpty();
    assertThat(builds.get()).isZero();
    var unadmitted = graph.traversal().V("#12:0").out("knows").optional(__.out()).asAdmin();
    assertThat(run(discovery(), unadmitted, null).reason())
        .isEqualTo(PrivatePrefixDiscovery.Reason.CUT_ADMISSION);
  }

  /** A selected build failure is terminal rather than permission to build a shorter plan. */
  @Test
  public void planFailureDoesNotResumeSearch() {
    var traversal = graph.traversal().V().out("knows").optional(__.out()).asAdmin();
    try (var outcome = run(discovery(-1, true), traversal, cut -> true)) {
      assertThat(outcome.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.PLAN_BUILD_FAILURE);
    }
    assertThat(recognitions).containsExactly(2);
    assertThat(builds.get()).isEqualTo(1);
  }

  /** A real plain plan is closed, remains native, and does not reopen candidate selection. */
  @Test
  public void plainSelectedPlanIsTerminal() {
    var discovery = new PrivatePrefixDiscovery((traversal, inputs, observer) -> {
      if (observer == null) {
        recognitions.add(traversal.getSteps().size());
      }
      return GremlinStepWalker.production().walkObserved(traversal, inputs, observer);
    }, (session, translation, scope) -> {
      builds.incrementAndGet();
      plan = org.mockito.Mockito.spy(
          GremlinToMatchStrategy.buildPlanEntry(session, translation, scope).value);
      return GremlinPlanCache.Entry.owned(plan, scope.generation);
    });
    var admissions = new ArrayList<Integer>();
    ModernGraphFixture.seed(graph,
        YTDBStrategyUtil.resolveYtdbSession(graph.traversal().V().asAdmin()));
    var traversal = graph.traversal().V().hasLabel("Person").optional(__.out()).asAdmin();
    var completions = new ArrayList<Integer>();
    GremlinStepWalker.production().walkObserved(traversal,
        GremlinStepWalker.WalkInputs.capture(traversal), completions::add);
    assertThat(completions).contains(1, 2);
    try (var outcome = run(discovery, traversal, cut -> {
      admissions.add(cut);
      return true;
    })) {
      assertThat(outcome.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.PLAIN);
    }
    assertThat(admissions).containsExactly(2);
    assertThat(recognitions).containsExactly(2);
    assertThat(builds.get()).isEqualTo(1);
    verify(plan).close();
  }

  /**
   * A unique equality on an indexed property is the same native lookup full translation leaves
   * native. The prefix plan must close instead of staying selected. A selected plan would be
   * copied and started on every later call. A following hop is a different plan: the planner
   * prefetches a non-root alias and the plain gate keeps that translation.
   */
  @Test
  public void indexedEqualityPrefixStaysNative() {
    var session = YTDBStrategyUtil.resolveYtdbSession(graph.traversal().V().asAdmin());
    var person = session.createVertexClass("IndexedPerson");
    person.createProperty("id", PropertyType.LONG).createIndex(INDEX_TYPE.UNIQUE);
    graph.addVertex(T.label, "IndexedPerson", "id", 7L);
    graph.tx().commit();
    var lookup = graph.traversal().V().hasLabel("IndexedPerson").has("id", 7L)
        .optional(__.values("id")).asAdmin();
    try (var lookedUp = run(new PrivatePrefixDiscovery(), lookup, cut -> true)) {
      assertThat(lookedUp.reason()).as(String.valueOf(lookedUp.decision()))
          .isEqualTo(PrivatePrefixDiscovery.Reason.PLAIN);
      assertThat(lookedUp.plan()).isNull();
    }
  }

  /** Missing evidence, safety veto, full support and missing cut admission have distinct reasons. */
  @Test
  public void admissionOutcomesAreDistinctAndArgumentOnly() {
    var discovery = discovery();
    var traversal = graph.traversal().V().optional(__.out()).asAdmin();
    assertThat(discovery.discover(traversal, null, cut -> true).reason())
        .isEqualTo(PrivatePrefixDiscovery.Reason.MISSING_SAFETY);
    var unsafe = graph.traversal().V().as("$native").drop().asAdmin();
    assertThat(
        discovery.discover(unsafe, QuerySafetyAdmission.prepare(unsafe), cut -> true).reason())
        .isEqualTo(PrivatePrefixDiscovery.Reason.SAFETY_VETO);
    assertThat(run(discovery, graph.traversal().V().asAdmin(), cut -> true).reason())
        .isEqualTo(PrivatePrefixDiscovery.Reason.FULL_SUPPORTED);
    assertThat(run(discovery, traversal, null).reason())
        .isEqualTo(PrivatePrefixDiscovery.Reason.CUT_ADMISSION);
    assertThat(recognitions).isEmpty();
    assertThat(builds.get()).isZero();
  }

  /** Evidence for another safe traversal cannot admit an unsafe traversal, even after its scan. */
  @Test
  public void foreignSafetyEvidenceIsMissing() {
    var safe = graph.traversal().V().asAdmin();
    var foreign = QuerySafetyAdmission.prepare(safe);
    var unsafe = graph.traversal().V().filter(v -> true).optional(__.out()).asAdmin();
    assertThat(discovery().discover(unsafe, foreign, cut -> true).reason())
        .isEqualTo(PrivatePrefixDiscovery.Reason.MISSING_SAFETY);
    QuerySafetyAdmission.prepare(unsafe);
    assertThat(discovery().discover(unsafe, foreign, cut -> true).reason())
        .isEqualTo(PrivatePrefixDiscovery.Reason.MISSING_SAFETY);
    assertThat(recognitions).isEmpty();
    assertThat(builds.get()).isZero();
  }

  /** Exhausting recognition without completions is capability decline and leaves the root intact. */
  @Test
  public void noCompletedCandidateIsCapabilityDecline() {
    var traversal = graph.traversal().V().optional(__.out()).asAdmin();
    var steps = List.copyOf(traversal.getSteps());
    var discovery = new PrivatePrefixDiscovery((query, inputs, observer) -> null,
        (session, translation, scope) -> {
          builds.incrementAndGet();
          throw new AssertionError("no candidate");
        });
    assertThat(run(discovery, traversal, cut -> true).reason())
        .isEqualTo(PrivatePrefixDiscovery.Reason.CAPABILITY_DECLINE);
    assertThat(builds.get()).isZero();
    assertThat(traversal.getSteps()).containsExactlyElementsOf(steps);
  }

  /** An unrolled, fully recognisable repeat retains the production repeat veto precedence. */
  @Test
  public void unrolledFullRepeatIsNotFullSupported() {
    var traversal = graph.traversal().V().repeat(__.out("knows")).times(2).asAdmin();
    QuerySafetyAdmission.prepare(traversal);
    RepeatDeclineStrategy.instance().apply(traversal);
    RepeatUnrollStrategy.instance().apply(traversal);
    assertThat(GremlinStepWalker.production().walk(traversal)).isNotNull();
    assertThat(run(discovery(), traversal, cut -> true).reason())
        .isEqualTo(PrivatePrefixDiscovery.Reason.REPEAT);
    assertThat(recognitions).isEmpty();
    assertThat(builds.get()).isZero();
  }

  /** Repeat evidence survives unrolling without suppressing a repeat-free child's own full walk. */
  @Test
  public void repeatMarkerAndRecursiveScanBothRefusePartialOnly() {
    var traversal = graph.traversal().V().repeat(__.out("knows")).times(2)
        .optional(__.out()).asAdmin();
    assertThat(PartialSourceState.repeat(traversal)).isTrue();
    QuerySafetyAdmission.prepare(traversal);
    RepeatDeclineStrategy.instance().apply(traversal);
    RepeatUnrollStrategy.instance().apply(traversal);
    assertThat(PartialSourceState.repeat(traversal)).isTrue();
    assertThat(run(discovery(), traversal, cut -> true).reason())
        .isEqualTo(PrivatePrefixDiscovery.Reason.REPEAT);
    assertThat(GremlinStepWalker.production().walk(graph.traversal().V().out("knows").asAdmin()))
        .isNotNull();
    assertThat(recognitions).isEmpty();
    assertThat(builds.get()).isZero();
  }

  /** Structural cuts are rejected before recognition, with a reason that does not contain values. */
  @Test
  public void structuralReasonsRequireNoCandidateWork() {
    var shapes = List.of(
        graph.traversal().V().has("name", "marko"),
        graph.traversal().V().hasLabel("Person").order().by("age").order().by("name"),
        graph.traversal().V().union(__.out("knows"), __.out("created")));
    var cuts = List.of(1, 3, 2);
    var reasons = List.of(PrivatePrefixDiscovery.Reason.FOLD_CUT,
        PrivatePrefixDiscovery.Reason.ORDER_CUT, PrivatePrefixDiscovery.Reason.MULTI_PLAN);
    for (int i = 0; i < shapes.size(); i++) {
      int completion = cuts.get(i);
      // The seam supplies only the declined attempt's history. A candidate call is a test failure.
      var discovery = new PrivatePrefixDiscovery((traversal, inputs, observer) -> {
        assertThat(observer).isNotNull();
        observer.accept(completion);
        return null;
      }, (session, translation, scope) -> {
        throw new AssertionError("structural refusal built a plan");
      });
      var traversal = shapes.get(i).optional(__.out("unused")).asAdmin();
      assertThat(run(discovery, traversal, cut -> true).reason()).isEqualTo(reasons.get(i));
    }
    assertThat(recognitions).isEmpty();
    assertThat(builds.get()).isZero();
  }

  /** Disabled and non-root private calls refuse without candidates or a plan. */
  @Test
  public void completeNativeAndDisabledRemainDistinctFromCapabilityDecline() {
    var child = __.out("knows").asAdmin();
    var parent = graph.traversal().V().optional(child).asAdmin();
    var safety = QuerySafetyAdmission.prepare(parent);
    assertThat(discovery().discover(child, safety, cut -> true).reason())
        .isEqualTo(PrivatePrefixDiscovery.Reason.COMPLETE_NATIVE);
    var traversal = graph.traversal().V().optional(__.out()).asAdmin();
    safety = QuerySafetyAdmission.prepare(traversal);
    var configuration = YTDBStrategyUtil.resolveYtdbSession(traversal).getConfiguration();
    configuration.setValue(GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED, false);
    assertThat(discovery().discover(traversal, safety, cut -> true).reason())
        .isEqualTo(PrivatePrefixDiscovery.Reason.DISABLED);
    configuration.setValue(GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED, true);
    assertThat(new PrivatePrefixDiscovery().discover(traversal, safety, cut -> true).reason())
        .isEqualTo(PrivatePrefixDiscovery.Reason.PLAIN);
    assertThat(recognitions).isEmpty();
    assertThat(builds.get()).isZero();
  }

  /** The shared safety scan runs once on the root and never on any copied prefix. */
  @Test
  public void discoveryDoesNotRepeatSafetyPreparation() {
    var traversal = org.mockito.Mockito.spy(
        graph.traversal().V().out("knows").optional(__.out()).asAdmin());
    var scans = new AtomicInteger();
    org.mockito.Mockito.doAnswer(invocation -> {
      if (java.util.Arrays.stream(Thread.currentThread().getStackTrace())
          .anyMatch(frame -> frame.getClassName().endsWith("QuerySafetyAdmission$Scan")
              && frame.getMethodName().equals("visit"))) {
        scans.incrementAndGet();
      }
      return invocation.callRealMethod();
    }).when(traversal).getSteps();
    try (var outcome = run(discovery(), traversal, cut -> true)) {
      assertThat(outcome.cut()).isEqualTo(2);
    }
    assertThat(scans.get()).isEqualTo(1);
    assertThat(recognitions).containsExactly(2);
    assertThat(builds.get()).isEqualTo(1);
  }

  /** Source suppliers run only during native execution with identical translator-on/off results. */
  @Test
  public void sourceStateKeepsProductionNativeWithoutExtraSupplierCalls() {
    var session = YTDBStrategyUtil.resolveYtdbSession(graph.traversal().V().asAdmin());
    var configuration = session.getConfiguration();
    ModernGraphFixture.seed(graph, session);
    var calls = new AtomicInteger();
    List<?> expected = null;
    int expectedCalls = -1;
    for (boolean enabled : List.of(false, true)) {
      configuration.setValue(
          GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED, enabled);
      calls.set(0);
      var traversal = graph.traversal().withSideEffect("state",
          (java.util.function.Supplier<Integer>) calls::incrementAndGet)
          .V().hasLabel("Person").optional(__.out("knows")).values("name").asAdmin();
      var results = traversal.toList().stream().map(Object::toString).sorted().toList();
      assertThat(TranslatorEquivalenceSupport.countBoundarySteps(traversal)).isZero();
      assertThat(results).isNotEmpty();
      if (expected == null) {
        expected = results;
        expectedCalls = calls.get();
      } else {
        assertThat(results).isEqualTo(expected);
        assertThat(calls.get()).isEqualTo(expectedCalls);
      }
    }
    assertThat(recognitions).isEmpty();
    assertThat(builds.get()).isZero();
  }

  /** Attached named state and operator-only sack state are partial refusals without evaluation. */
  @Test
  public void attachedStateAndSackDeclarationsAreDetected() {
    var calls = new AtomicInteger();
    var attached = graph.traversal().V().optional(__.out()).asAdmin();
    attached.getSideEffects().register("state", calls::incrementAndGet, null);
    assertThat(run(discovery(), attached, cut -> true).reason())
        .isEqualTo(PrivatePrefixDiscovery.Reason.SOURCE_STATE);
    var operatorOnly = graph.traversal().V().optional(__.out()).asAdmin();
    operatorOnly.getSideEffects().setSack(null, value -> {
      calls.incrementAndGet();
      return value;
    }, null);
    assertThat(PartialSourceState.configured(operatorOnly)).isTrue();
    var sack = graph.traversal().withSack(
        (java.util.function.Supplier<Integer>) calls::incrementAndGet,
        (java.util.function.UnaryOperator<Integer>) value -> {
          calls.incrementAndGet();
          return value;
        }, (java.util.function.BinaryOperator<Integer>) (left, right) -> {
          calls.incrementAndGet();
          return left;
        }).V().optional(__.out()).asAdmin();
    assertThat(run(discovery(), sack, cut -> true).reason())
        .isEqualTo(PrivatePrefixDiscovery.Reason.SOURCE_STATE);
    assertThat(calls.get()).isZero();
    assertThat(recognitions).isEmpty();
    assertThat(builds.get()).isZero();
  }

  /** Bytecode-only declarations and isolated attached state each refuse without invoking callbacks. */
  @Test
  public void declarationOnlyAndAttachedStateHaveIndependentEvidence() {
    var calls = new AtomicInteger();
    for (String operator : List.of("withSideEffect", "withSack", "withBulk", "withPath")) {
      var traversal = graph.traversal().V().optional(__.out()).asAdmin();
      assertThat(PartialSourceState.configured(traversal)).isFalse();
      traversal.getBytecode().addSource(operator);
      assertThat(run(discovery(), traversal, cut -> true).reason())
          .isEqualTo(PrivatePrefixDiscovery.Reason.SOURCE_STATE);
    }
    for (int kind = 0; kind < 5; kind++) {
      var traversal = graph.traversal().V().optional(__.out()).asAdmin();
      java.util.function.Supplier<Integer> supplier = calls::incrementAndGet;
      java.util.function.UnaryOperator<Integer> splitter = value -> {
        calls.incrementAndGet();
        return value;
      };
      java.util.function.BinaryOperator<Integer> merger = (a, b) -> {
        calls.incrementAndGet();
        return a;
      };
      switch (kind) {
        case 0 -> traversal.getSideEffects().setSack(supplier, null, null);
        case 1 -> traversal.getSideEffects().setSack(null, splitter, null);
        case 2 -> traversal.getSideEffects().setSack(null, null, merger);
        case 3 -> traversal.getSideEffects().register("state", supplier, null);
        case 4 -> traversal.addStep(
            new org.apache.tinkerpop.gremlin.process.traversal.step.util.RequirementsStep<>(
                traversal, java.util.Set.of(TraverserRequirement.PATH)));
        default -> throw new AssertionError();
      }
      assertThat(run(discovery(), traversal, cut -> true).reason())
          .isEqualTo(PrivatePrefixDiscovery.Reason.SOURCE_STATE);
    }
    assertThat(calls.get()).isZero();
    assertThat(recognitions).isEmpty();
    assertThat(builds.get()).isZero();
  }

  /** Every source-state family has equal native execution with translation on and off. */
  @Test
  public void sourceFamiliesKeepNativeResultsAndExecutionCallCounts() {
    var session = YTDBStrategyUtil.resolveYtdbSession(graph.traversal().V().asAdmin());
    ModernGraphFixture.seed(graph, session);
    session = YTDBStrategyUtil.resolveYtdbSession(graph.traversal().V().asAdmin());
    var configuration = session.getConfiguration();
    for (String family : List.of("effects", "supplier", "splitter", "merger", "bulk", "path")) {
      List<String> expected = null;
      List<Integer> expectedCalls = null;
      List<Integer> expectedPreparationCalls = null;
      for (boolean enabled : List.of(false, true)) {
        var supplierCalls = new AtomicInteger();
        var splitCalls = new AtomicInteger();
        var mergeCalls = new AtomicInteger();
        java.util.function.Supplier<Integer> supplier = () -> {
          supplierCalls.incrementAndGet();
          return 1;
        };
        java.util.function.UnaryOperator<Integer> splitter = value -> {
          splitCalls.incrementAndGet();
          return value;
        };
        java.util.function.BinaryOperator<Integer> merger = (a, b) -> {
          mergeCalls.incrementAndGet();
          return a + b;
        };
        var source = switch (family) {
          case "effects" -> graph.traversal().withSideEffect("state", supplier);
          case "supplier" -> graph.traversal().withSack(supplier);
          case "splitter" -> graph.traversal().withSack(supplier, splitter);
          case "merger" -> graph.traversal().withSack(supplier, merger);
          case "bulk" -> graph.traversal().withBulk(false);
          case "path" -> graph.traversal().withPath();
          default -> throw new AssertionError();
        };
        configuration.setValue(
            GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED, true);
        var traversal = source.V().hasLabel("Person").optional(__.out("knows"))
            .values("name").asAdmin();
        assertThat(run(discovery(), traversal, cut -> true).reason())
            .isEqualTo(PrivatePrefixDiscovery.Reason.SOURCE_STATE);
        assertThat(List.of(supplierCalls.get(), splitCalls.get(), mergeCalls.get()))
            .containsOnly(0);
        configuration.setValue(
            GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED, enabled);
        traversal.applyStrategies();
        // Native strategies may initialise declared state. Keep those calls separate from
        // discovery, which must call nothing, and from subsequent traversal execution.
        var preparationCalls = List.of(supplierCalls.getAndSet(0), splitCalls.getAndSet(0),
            mergeCalls.getAndSet(0));
        assertThat(TranslatorEquivalenceSupport.countBoundarySteps(traversal)).isZero();
        var results = traversal.toList().stream().map(Object::toString).sorted().toList();
        var executionCalls = List.of(supplierCalls.get(), splitCalls.get(), mergeCalls.get());
        assertThat(results).isNotEmpty();
        if (expected == null) {
          expected = results;
          expectedCalls = executionCalls;
          expectedPreparationCalls = preparationCalls;
        } else {
          assertThat(results).as(family).isEqualTo(expected);
          assertThat(preparationCalls).as(family + " preparation")
              .isEqualTo(expectedPreparationCalls);
          assertThat(executionCalls).as(family + " execution").isEqualTo(expectedCalls);
        }
        source.close();
      }
    }
    assertThat(recognitions).isEmpty();
    assertThat(builds.get()).isZero();
  }

  /** Declarations and attached sacks, operators and requirements are inspected, never evaluated. */
  @Test
  public void sourceStateInspectionDoesNotCallUserFunctions() {
    var calls = new AtomicInteger();
    java.util.function.Supplier<Integer> supplier = () -> calls.incrementAndGet();
    var shapes = List.of(
        graph.traversal().withSideEffect("state", supplier).V().optional(__.out()),
        graph.traversal().withSack(supplier).V().optional(__.out()),
        graph.traversal().withBulk(false).V().optional(__.out()),
        graph.traversal().withPath().V().optional(__.out()));
    for (var shape : shapes) {
      assertThat(run(discovery(), shape.asAdmin(), cut -> true).reason())
          .isEqualTo(PrivatePrefixDiscovery.Reason.SOURCE_STATE);
    }
    var attached = graph.traversal().V().optional(__.out()).asAdmin();
    attached.getSideEffects().setSack(supplier, x -> {
      calls.incrementAndGet();
      return x;
    }, (a, b) -> {
      calls.incrementAndGet();
      return a;
    });
    assertThat(run(discovery(), attached, cut -> true).reason())
        .isEqualTo(PrivatePrefixDiscovery.Reason.SOURCE_STATE);
    var requirement = graph.traversal().V().optional(__.out()).asAdmin();
    RequirementsStrategy.addRequirements(requirement.getStrategies(), TraverserRequirement.PATH);
    assertThat(run(discovery(), requirement, cut -> true).reason())
        .isEqualTo(PrivatePrefixDiscovery.Reason.SOURCE_STATE);
    assertThat(calls.get()).isZero();
    assertThat(recognitions).isEmpty();
    assertThat(builds.get()).isZero();
  }
}
