package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.core.command.BasicCommandContext;
import com.jetbrains.youtrackdb.internal.core.command.CommandContext;
import com.jetbrains.youtrackdb.internal.core.gremlin.GraphBaseTest;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.BoundaryOutputType;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.ResultShaping;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.YTDBMatchPlanStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.step.filter.YTDBHasLabelStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.YTDBStrategyUtil;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.query.Result;
import com.jetbrains.youtrackdb.internal.core.sql.executor.AbstractExecutionStep;
import com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan;
import com.jetbrains.youtrackdb.internal.core.sql.executor.SelectExecutionPlan;
import com.jetbrains.youtrackdb.internal.core.sql.executor.resultset.ExecutionStream;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.apache.tinkerpop.gremlin.process.traversal.Step;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.TraversalStrategies;
import org.apache.tinkerpop.gremlin.process.traversal.TraversalStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.Traverser;
import org.apache.tinkerpop.gremlin.process.traversal.TraverserGenerator;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__;
import org.apache.tinkerpop.gremlin.process.traversal.step.TraversalParent;
import org.apache.tinkerpop.gremlin.process.traversal.step.branch.OptionalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.CountGlobalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.PropertiesStep;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.AbstractTraversalStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.traverser.TraverserRequirement;
import org.apache.tinkerpop.gremlin.process.traversal.util.DefaultTraversal;
import org.apache.tinkerpop.gremlin.structure.Edge;
import org.apache.tinkerpop.gremlin.structure.Element;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;

public class PartialMatchExecutionTest extends GraphBaseTest {

  @Rule
  public final ForceMatchTranslationRule forceMatch = new ForceMatchTranslationRule();

  private Object targetId;
  private Object firstEdgeId;
  private Object secondEdgeId;

  @Before
  public void seedDuplicateArrivalsAndDecoy() {
    var session = YTDBStrategyUtil.resolveYtdbSession(graph.traversal().V().asAdmin());
    session.getConfiguration().setValue(
        GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED, true);
    session.createVertexClass("MixedStart").createProperty("rank", PropertyType.INTEGER);
    session.createVertexClass("MixedTarget").createProperty("name", PropertyType.STRING);
    session.createEdgeClass("mixedLink").createProperty("mark", PropertyType.STRING);
    session.createEdgeClass("mixedVisit");
    var target = graph.addVertex(T.label, "MixedTarget", "name", "target");
    var visit = graph.addVertex(T.label, "MixedTarget", "name", "visited");
    var decoy = graph.addVertex(T.label, "MixedTarget", "name", "decoy");
    var first = graph.addVertex(T.label, "MixedStart", "rank", 1);
    var second = graph.addVertex(T.label, "MixedStart", "rank", 1);
    var ignored = graph.addVertex(T.label, "MixedStart", "rank", 2);
    var firstEdge = first.addEdge("mixedLink", target, "mark", "first");
    var secondEdge = second.addEdge("mixedLink", target, "mark", "second");
    ignored.addEdge("mixedLink", decoy);
    target.addEdge("mixedVisit", visit);
    graph.tx().commit();
    targetId = target.id();
    firstEdgeId = firstEdge.id();
    secondEdgeId = secondEdge.id();
    GremlinPlanCache.instance(YTDBStrategyUtil.resolveYtdbSession(graph.traversal().V().asAdmin()))
        .invalidate();
  }

  @Test
  public void coldWarmAndDeclaredVerticesKeepDuplicateRowsAndRunThePreparedNativeChild()
      throws Exception {
    var ordinary = vertexQuery(1);
    ordinary.asAdmin().applyStrategies();
    assertThat(TranslatorEquivalenceSupport.countBoundarySteps(ordinary.asAdmin())).isZero();
    var expected = ordinary.toList();
    assertThat(expected).containsExactly("visited", "visited");

    PrivateCandidatePreparation.Boundary descriptor = null;
    for (var route : Route.values()) {
      var query = vertexQuery(1);
      var execution = installAtSelection(query, OptionalStep.class, route);
      execution.assertRetained(query.asAdmin(), PropertiesStep.class);
      assertThat(execution.suppressed).hasSize(1);
      var child = execution.suppressed.getFirst();
      assertThat(child.getSteps()).anyMatch(step -> step instanceof YTDBHasLabelStep);
      assertThat(TranslatorEquivalenceSupport.countBoundarySteps(child)).isZero();
      if (descriptor == null) {
        descriptor = execution.descriptor;
      } else {
        assertThat(execution.descriptor).isEqualTo(descriptor);
      }
      assertThat(query.toList()).containsExactlyInAnyOrderElementsOf(expected);
      execution.assertTrace(new Row(Vertex.class, targetId, 1), new Row(Vertex.class, targetId, 1));
    }
  }

  @Test
  public void emptyPrefixOpensAndEmitsNothingToTheNativePropertyReader() throws Exception {
    var query = vertexQuery(99);
    var execution = installAtSelection(query, OptionalStep.class, Route.DECLARED);
    execution.assertRetained(query.asAdmin(), PropertiesStep.class);
    assertThat(query.toList()).isEmpty();
    execution.assertTrace();
  }

  @Test
  public void nativeRootCountIsRetainedAndSumsLogicalArrivalsIncludingZero() throws Exception {
    for (int rank : List.of(1, 99)) {
      var query = prefix(rank).optional(__.out("mixedVisit")).count();
      var execution = installAtSelection(query, OptionalStep.class, Route.DECLARED);
      execution.assertRetained(query.asAdmin(), CountGlobalStep.class);
      assertThat(query.toList()).containsExactly(rank == 1 ? 2L : 0L);
      var row = new Row(Vertex.class, targetId, 1);
      execution.assertTrace(rank == 1 ? new Row[] {row, row} : new Row[] {});
    }
  }

  @Test
  public void declaredEdgesKeepKindIdentityAndBulkForNativeRootCount() throws Exception {
    var nativeQuery = edgeCountQuery();
    var nativeRoot = nativeQuery.asAdmin();
    nativeRoot.setStrategies(nativeRoot.getStrategies().clone()
        .removeStrategies(GremlinToMatchStrategy.class));
    nativeRoot.applyStrategies();
    assertThat(TranslatorEquivalenceSupport.countBoundarySteps(nativeRoot)).isZero();
    var expected = nativeQuery.toList();
    assertThat(expected).containsExactly(2L);

    var query = edgeCountQuery();
    var execution = installAtSelection(query, CountGlobalStep.class, Route.DECLARED);
    execution.assertRetained(query.asAdmin(), CountGlobalStep.class);
    assertThat(query.toList()).containsExactlyElementsOf(expected);
    execution.assertTrace(new Row(Edge.class, firstEdgeId, 1),
        new Row(Edge.class, secondEdgeId, 1));
  }

  @Test
  public void vertexIdentifierCannotReachNativeCountAsAnEdge() {
    var query = graph.traversal().E().count();
    var row = installIdentifierOnlyEdge(query.asAdmin(), targetId, ResultShaping.NONE);
    assertThrows(IllegalStateException.class, query::toList);
    verify(row, never()).getEdge("element");
  }

  @Test
  public void mixedEdgeKeepsAnIdentifierOnlyRowLazy() {
    for (var shaping : List.of(ResultShaping.NONE,
        ResultShaping.NONE.withRowDedupAlias("element"))) {
      var query = graph.traversal().E().identity();
      var row = installIdentifierOnlyEdge(query.asAdmin(), firstEdgeId, shaping);
      assertThat(query.toList()).extracting(Edge::id).containsExactly(firstEdgeId);
      verify(row, never()).getEdge("element");
    }
  }

  private Result installIdentifierOnlyEdge(Traversal.Admin<?, ?> root, Object id,
      ResultShaping shaping) {
    var row = mock(Result.class);
    when(row.getProperty("element")).thenReturn(id);
    var plan = mock(InternalExecutionPlan.class);
    when(plan.getContext()).thenReturn(
        new BasicCommandContext(YTDBStrategyUtil.resolveYtdbSession(root)));
    when(plan.start()).thenReturn(ExecutionStream.singleton(row));
    var descriptor = new PrivateCandidatePreparation.Boundary("element",
        BoundaryOutputType.ELEMENT, Edge.class, shaping);
    try (var prepared = new PrivateCandidatePreparation.Prepared(
        root, PrivatePrefixDiscovery.Reason.SELECTED, 1, false, Map.of(), descriptor, plan, 0)) {
      assertThat(MixedMatchInstallation.install(root, prepared))
          .isEqualTo(MixedMatchInstallation.Result.INSTALLED);
    }
    root.lock();
    return row;
  }

  @Test
  public void descendantsOfAFullBoundaryAreNotSuppressed() {
    var root = __.<Vertex>start().asAdmin();
    var child = __.<Vertex>identity().asAdmin();
    root.addStep(new YTDBMatchPlanStep<>(root, Vertex.class, mock(InternalExecutionPlan.class),
        "element", BoundaryOutputType.ELEMENT));
    root.addStep(new OptionalStep<>(root, child));
    assertThat(YTDBStrategyUtil.rootTraversal(child)).isSameAs(root);
    assertThat(MixedMatchInstallation.suppressesDescendant(child)).isFalse();
  }

  private GraphTraversal<Vertex, Long> edgeCountQuery() {
    return graph.traversal().V().hasLabel("MixedStart").has("rank", 1)
        .outE("mixedLink").as("link").inV().select("link").count();
  }

  @Test
  public void ordinaryNativeRootStillAllowsTranslationOfItsMidTraversalSourceChild() {
    var child = __.V().out("mixedLink").values("name");
    var root = graph.traversal().V().map(child).asAdmin();
    replaceSelection(root, new TestSelection(root, null, null));
    root.applyStrategies();
    assertThat(root.getStartStep()).isNotInstanceOf(YTDBMatchPlanStep.class);
    assertThat(MixedMatchInstallation.suppressesDescendant(child.asAdmin())).isFalse();
    assertThat(child.asAdmin().getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
  }

  @Test
  public void normalStrategiesStillTranslateAFullRootWithoutAMixedMarker() {
    var query = prefix(1);
    query.asAdmin().applyStrategies();
    var boundary = (YTDBMatchPlanStep<?, ?>) query.asAdmin().getStartStep();
    assertThat(boundary.isMixedBoundary()).isFalse();
    assertThat(query.toList()).extracting(Vertex::id).containsExactly(targetId, targetId);
  }

  private GraphTraversal<Vertex, Vertex> prefix(int rank) {
    return graph.traversal().V().hasLabel("MixedStart").has("rank", rank).out("mixedLink");
  }

  private GraphTraversal<Vertex, String> vertexQuery(int rank) {
    return prefix(rank).optional(__.out("mixedVisit").hasLabel("MixedTarget")).values("name");
  }

  private static TestSelection installAtSelection(GraphTraversal<?, ?> traversal,
      Class<?> suffixType, Route route) throws Exception {
    var root = traversal.asAdmin();
    var execution = new TestSelection(root, suffixType, route);
    replaceSelection(root, execution);
    root.applyStrategies();
    assertThat(root.getStartStep()).isSameAs(execution.boundary);
    assertThat(execution.boundary.isMixedBoundary()).isTrue();
    trace(root, execution);
    return execution;
  }

  private static void trace(Traversal.Admin<?, ?> root, TestSelection execution) throws Exception {
    // Observe actual traversers after generation without altering the admitted suffix.
    var generator = DefaultTraversal.class.getDeclaredField("generator");
    generator.setAccessible(true);
    generator.set(root, new TraceGenerator(root.getTraverserGenerator(), execution));
  }

  private static void replaceSelection(Traversal.Admin<?, ?> root, TestSelection replacement) {
    var original = root.getStrategies().toList();
    var steps = new ArrayList<>(original);
    int slot = steps.indexOf(GremlinToMatchStrategy.instance());
    assertThat(slot).isNotNegative();
    steps.set(slot, replacement);
    var strategies = mock(TraversalStrategies.class, CALLS_REAL_METHODS);
    when(strategies.iterator()).thenAnswer(ignored -> steps.iterator());
    when(strategies.toList()).thenReturn(List.copyOf(steps));
    root.setStrategies(strategies);
    var control = new ArrayList<>(root.getStrategies().toList());
    assertThat(control.set(slot, original.get(slot))).isSameAs(replacement);
    assertThat(control).containsExactlyElementsOf(original);
  }

  private enum Route {
    COLD, WARM, DECLARED
  }

  private record Row(Class<? extends Element> kind, Object id, long bulk) {

  }

  private record TraceGenerator(TraverserGenerator delegate, TestSelection execution)
      implements TraverserGenerator {

    @Override
    public Set<TraverserRequirement> getProvidedRequirements() {
      return delegate.getProvidedRequirements();
    }

    @Override
    public <S> Traverser.Admin<S> generate(S value, Step<S, ?> step, long bulk) {
      var traverser = delegate.generate(value, step, bulk);
      if (step == execution.boundary) {
        var element = (Element) traverser.get();
        assertThat(element).isInstanceOfAny(Vertex.class, Edge.class);
        execution.rows.add(new Row(element instanceof Vertex ? Vertex.class : Edge.class,
            element.id(), traverser.bulk()));
      }
      return traverser;
    }
  }

  private static final class StartWitness extends AbstractExecutionStep {

    private int starts;

    StartWitness(CommandContext context) {
      super(context, false);
    }

    @Override
    public StartWitness copy(CommandContext context) {
      return new StartWitness(context);
    }

    @Override
    protected ExecutionStream internalStart(CommandContext context) {
      starts++;
      return prev.start(context);
    }
  }

  private static final class TestSelection
      extends AbstractTraversalStrategy<TraversalStrategy.ProviderOptimizationStrategy>
      implements TraversalStrategy.ProviderOptimizationStrategy {

    private final Traversal.Admin<?, ?> root;
    private final Class<?> suffixType;
    private final Route route;
    private final List<Traversal.Admin<?, ?>> suppressed = new ArrayList<>();
    private final List<Row> rows = new ArrayList<>();
    private StartWitness startWitness;
    private YTDBMatchPlanStep<?, ?> boundary;
    private PrivateCandidatePreparation.Boundary descriptor;
    private List<Step> retained;

    TestSelection(Traversal.Admin<?, ?> root, Class<?> suffixType, Route route) {
      this.root = root;
      this.suffixType = suffixType;
      this.route = route;
    }

    @Override
    public void apply(Traversal.Admin<?, ?> traversal) {
      if (MixedMatchInstallation.suppressesDescendant(traversal)) {
        suppressed.add(traversal);
      } else if (traversal != root || route == null) {
        GremlinToMatchStrategy.instance().apply(traversal);
      } else {
        install();
      }
    }

    private void install() {
      var session = YTDBStrategyUtil.resolveYtdbSession(root);
      var original = List.copyOf(root.getSteps());
      int cut = 0;
      while (cut < original.size() && !suffixType.isInstance(original.get(cut))) {
        cut++;
      }
      assertThat(cut).isBetween(1, original.size() - 1);
      var originalParents = new IdentityHashMap<Traversal.Admin<?, ?>, TraversalParent>();
      for (var step : original.subList(cut, original.size())) {
        if (step instanceof TraversalParent parent) {
          children(parent).forEach(child -> originalParents.put(child, child.getParent()));
        }
      }
      var policy = new PrivateCandidatePreparation.Policy(Set.of(cut));
      var prepare = new PrivateCandidatePreparation(new PrivatePrefixDiscovery());
      PrivateCandidatePreparation.Declaration declaration = null;
      if (route == Route.DECLARED) {
        var extraction = GremlinShapeExtractor.extractPartial(
            GremlinStepWalker.PRODUCTION_RECOGNISERS, GremlinStepWalker.TRANSPARENT_STEPS,
            root, session, GremlinStepWalker.WalkInputs.capture(root));
        declaration = new PrivateCandidatePreparation.Declaration(root,
            extraction.key().toString(), cut);
      }
      try (var prepared = prepare.prepare(root, policy, declaration)) {
        assertThat(prepared.reason()).as("Prepared classes: %s",
            original.stream().map(step -> step.getClass().getSimpleName()).toList())
            .isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
        assertThat(prepared.cacheHit()).isEqualTo(route == Route.WARM);
        assertThat(prepared.extent()).isEqualTo(cut);
        descriptor = prepared.boundary();
        var plan = (SelectExecutionPlan) prepared.plan();
        startWitness = new StartWitness(plan.getContext());
        plan.chain(startWitness);
        assertThat(MixedMatchInstallation.install(root, prepared)).as("Install route: %s", route)
            .isEqualTo(MixedMatchInstallation.Result.INSTALLED);
      }
      boundary = (YTDBMatchPlanStep<?, ?>) root.getStartStep();
      assertThat(boundary.getLabels()).isEmpty();
      assertThat(root.getSteps()).hasSize(1 + original.size() - cut);
      for (int i = cut; i < original.size(); i++) {
        var retained = original.get(i);
        assertThat(root.getSteps().get(i - cut + 1)).isSameAs(retained);
        assertThat(retained.getTraversal()).isSameAs(root);
        if (retained instanceof TraversalParent parent) {
          children(parent).forEach(child -> {
            assertThat(originalParents).containsKey(child);
            assertThat(child.getParent()).isSameAs(originalParents.get(child));
          });
        }
      }
      retained = original.subList(cut, original.size());
      assertThat(boundary.getNextStep()).isSameAs(retained.getFirst());
      assertThat(retained.getFirst().getPreviousStep()).isSameAs(boundary);
    }

    private static Stream<Traversal.Admin<?, ?>> children(TraversalParent parent) {
      return Stream.concat(parent.getLocalChildren().stream(), parent.getGlobalChildren().stream());
    }

    void assertRetained(Traversal.Admin<?, ?> traversal, Class<?> type) {
      assertThat(retained).anyMatch(step -> type.isInstance(step)
          && traversal.getSteps().stream().anyMatch(current -> current == step));
    }

    void assertTrace(Row... expected) {
      assertThat(startWitness.starts).isEqualTo(1);
      assertThat(rows).containsExactlyInAnyOrder(expected);
    }
  }
}
