package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.core.gremlin.GraphBaseTest;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.YTDBStrategyUtil;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.tinkerpop.gremlin.process.traversal.P;
import org.apache.tinkerpop.gremlin.process.traversal.Pop;
import org.apache.tinkerpop.gremlin.process.traversal.Scope;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__;
import org.apache.tinkerpop.gremlin.process.traversal.lambda.ValueTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.step.ByModulating;
import org.apache.tinkerpop.gremlin.process.traversal.step.branch.LocalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.branch.OptionalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.AndStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.HasStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.IsStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.NotStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.OrStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.TraversalFilterStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.CoalesceStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.CountGlobalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.EdgeVertexStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.ElementMapStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.GraphStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.NoOpBarrierStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.PropertiesStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.PropertyMapStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.VertexStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.sideEffect.IdentityStep;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.optimization.LazyBarrierStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.traverser.TraverserRequirement;
import org.apache.tinkerpop.gremlin.process.traversal.util.TraversalHelper;
import org.apache.tinkerpop.gremlin.structure.T;
import org.junit.Test;

public class SuffixAdmissionTest extends GraphBaseTest {

  private static Traversal.Admin<?, ?> beforeSelection(Traversal.Admin<?, ?> root) {
    for (var strategy : root.getStrategies()) {
      if (strategy.getClass() == GremlinToMatchStrategy.class) {
        return root;
      }
      TraversalHelper.applyTraversalRecursively(strategy::apply, root);
    }
    throw new AssertionError("Missing selection strategy");
  }

  /** Each allowed concrete kind has a witness and its own structural reason for preserving counts. */
  @Test
  public void concretePositiveInventory() {
    var suffixes = List.of(
        __.values("key"), __.valueMap("key"), __.elementMap("key"), __.has("key", 1),
        __.is(P.eq(1)), __.filter(__.out("r")), __.not(__.out("r")),
        __.and(__.out("r"), __.in("r")), __.or(__.out("r"), __.in("r")),
        __.out("r"), __.inV(), __.optional(__.out("r")), __.coalesce(__.out("r"), __.in("r")),
        __.local(__.out("r")), __.barrier(2), __.count());
    var covered = new HashSet<Class<?>>();
    for (var suffix : suffixes) {
      var root = graph.traversal().V().asAdmin();
      suffix.asAdmin().getSteps().forEach(step -> root.addStep(step.clone()));
      var type = root.getSteps().get(1).getClass();
      covered.add(type);
      assertThat(SuffixAdmission.KINDS.get(type)).as(type.getName()).isNotBlank();
      assertThat(new SuffixAdmissionFacts(root).reason(1)).as(type.getName()).isNull();
    }
    assertThat(covered).containsExactlyInAnyOrderElementsOf(SuffixAdmission.KINDS.keySet());
  }

  /** The embedded strategies preserve these concrete suffix kinds for private admission. */
  @Test
  public void preparedPositiveInventory() {
    var g = graph.traversal();
    var covered = new HashSet<Class<?>>();
    checkPrepared(covered, g.V().values("key"), PropertiesStep.class);
    checkPrepared(covered, g.V().valueMap("key"), PropertyMapStep.class);
    checkPrepared(covered, g.V().elementMap("key"), ElementMapStep.class);
    checkPrepared(covered, g.V().has("key", 1), HasStep.class);
    checkPrepared(covered, g.V().is(P.neq("non-element")), IsStep.class);
    checkPrepared(covered, g.V().filter(__.out("r")), TraversalFilterStep.class);
    checkPrepared(covered, g.V().not(__.out("r")), NotStep.class);
    checkPrepared(covered, g.V().and(__.out("r"), __.in("r")), AndStep.class);
    checkPrepared(covered, g.V().or(__.out("r"), __.in("r")), OrStep.class);
    checkPrepared(covered, g.V().out("r"), VertexStep.class);
    checkPrepared(covered, g.E().inV(), EdgeVertexStep.class);
    checkPrepared(covered, g.V().optional(__.out("r")), OptionalStep.class);
    checkPrepared(covered, g.V().coalesce(__.out("r"), __.in("r")), CoalesceStep.class);
    checkPrepared(covered, g.V().local(__.out("r")), LocalStep.class);
    checkPrepared(covered, g.V().barrier(2), NoOpBarrierStep.class);
    checkPrepared(covered, g.V().count(), CountGlobalStep.class);
    assertThat(covered).containsExactlyInAnyOrderElementsOf(SuffixAdmission.KINDS.keySet());
  }

  private static void checkPrepared(Set<Class<?>> covered, GraphTraversal<?, ?> query,
      Class<?> kind) {
    var root = beforeSelection(query.asAdmin());
    assertThat(root.getEndStep().getClass()).as(root.toString()).isEqualTo(kind);
    assertThat(SuffixAdmission.KINDS.get(kind)).as(kind.getName()).isNotBlank();
    assertThat(new SuffixAdmissionFacts(root).reason(root.getSteps().size() - 1))
        .as(root.toString()).isNull();
    covered.add(kind);
  }

  /** A labeled-only path requirement refuses even without a scoping key or a full path. */
  @Test
  public void labeledPathRequirementRefusesWithoutFullPathRequirement() {
    var root = graph.traversal().V().out("r").asAdmin();
    // Isolate the requirement from the grammar checks for known path readers.
    var step = spy(root.getEndStep());
    doReturn(Set.of(TraverserRequirement.LABELED_PATH)).when(step).getRequirements();
    assertThat(step.getClass()).isEqualTo(VertexStep.class);
    root.removeStep(1);
    root.addStep(step);
    assertThat(new SuffixAdmissionFacts(root).reason(1))
        .isEqualTo(PrivatePrefixDiscovery.Reason.SUFFIX_PATH);
  }

  /** A concrete root identity suffix refuses in the exact kind check. */
  @Test
  public void concreteIdentitySuffixRefusesAsOpaque() {
    var root = graph.traversal().V().identity().asAdmin();
    assertThat(root.getEndStep()).isExactlyInstanceOf(IdentityStep.class);
    assertThat(new SuffixAdmissionFacts(root).reason(1))
        .isEqualTo(PrivatePrefixDiscovery.Reason.OPAQUE_SUFFIX);
  }

  /** Preparation keeps a sole identity child, so the otherwise eligible cut cannot build. */
  @Test
  public void preparedOptionalIdentityRefusesBeforeDiscoveryBuild() {
    var g = graph.traversal();
    var root = beforeSelection(g.V().out("r").optional(__.identity()).asAdmin());
    var control = beforeSelection(g.V().out("r").optional(__.out("unused")).asAdmin());
    var session = YTDBStrategyUtil.resolveYtdbSession(root);
    session.getConfiguration().setValue(
        GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED, true);
    int cut = 2;
    var optional = (OptionalStep<?>) root.getEndStep();
    assertThat(optional.getLocalChildren().getFirst().getEndStep())
        .isExactlyInstanceOf(IdentityStep.class);
    assertThat(new SuffixAdmissionFacts(control).reason(cut)).isNull();
    var builds = new AtomicInteger();
    var discovery = new PrivatePrefixDiscovery(GremlinStepWalker.production()::walkObserved,
        (db, translation, scope) -> {
          builds.incrementAndGet();
          throw new AssertionError("Opaque suffix must not reach the plan builder");
        });
    try (var refused = discovery.discover(root, QuerySafetyAdmission.prepare(root),
        candidate -> candidate == cut)) {
      assertThat(refused.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.OPAQUE_SUFFIX);
      assertThat(refused.plan()).isNull();
    }
    assertThat(builds).hasValue(0);
  }

  /** A cut immediately before count would have to supply the vertex property itself. */
  @Test
  public void propertyOutputRefusesBeforeDiscoveryBuild() {
    var session = YTDBStrategyUtil.resolveYtdbSession(graph.traversal().V().asAdmin());
    session.getConfiguration().setValue(
        GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED, true);
    var root = beforeSelection(graph.traversal().V().properties("key").count()
        .optional(__.is(P.eq(0L))).asAdmin());
    int cut = 2;
    assertThat(root.getSteps().get(cut - 1)).isExactlyInstanceOf(PropertiesStep.class);
    assertThat(new SuffixAdmissionFacts(root).reason(cut))
        .isEqualTo(PrivatePrefixDiscovery.Reason.PROPERTY_OUTPUT);
    var seen = new HashSet<Integer>();
    var discovery = new PrivatePrefixDiscovery((traversal, inputs, observer) -> {
      assertThat(observer).isNotNull();
      return GremlinStepWalker.production().walkObserved(traversal, inputs, completion -> {
        seen.add(completion);
        observer.accept(completion);
      });
    }, (db, translation, scope) -> {
      throw new AssertionError("Property output must not reach the plan builder");
    });
    try (var refused = discovery.discover(root, QuerySafetyAdmission.prepare(root),
        candidate -> candidate == cut)) {
      assertThat(seen).contains(cut);
      assertThat(refused.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.PROPERTY_OUTPUT);
      assertThat(refused.plan()).isNull();
    }
  }

  /** Only cuts separating a matching definition and read lose the prefix label. */
  @Test
  public void suffixNamesInChildrenAndNamedPathReadersCompareWithPrefixLabels() {
    var labelled = graph.traversal().V().as("origin").out("r")
        .optional(__.select("origin")).asAdmin();
    assertThat(new SuffixAdmissionFacts(labelled).reason(2))
        .isEqualTo(PrivatePrefixDiscovery.Reason.LABEL_SCOPE);
    var namedPath = graph.traversal().V().as("origin").out("r")
        .optional(__.simplePath().from("origin")).asAdmin();
    assertThat(new SuffixAdmissionFacts(namedPath).reason(2))
        .isEqualTo(PrivatePrefixDiscovery.Reason.LABEL_SCOPE);
    var noRead = graph.traversal().V().as("origin").out("r").values("origin").asAdmin();
    assertThat(new SuffixAdmissionFacts(noRead).reason(2)).isNull();
  }

  /** Path history, state, dynamic names, native MATCH and unsupported kinds refuse independently. */
  @Test
  public void positiveInventoryDoesNotAdmitStatefulAndOpaqueKinds() {
    var suffixes = List.of(
        __.path(), __.select("unavailable"), __.sack(), __.loops("loop"),
        __.select(__.constant("origin")), __.match(__.as("a").out("r").as("b")),
        __.constant(1));
    var reasons = List.of(
        PrivatePrefixDiscovery.Reason.SUFFIX_PATH, PrivatePrefixDiscovery.Reason.OPAQUE_SUFFIX,
        PrivatePrefixDiscovery.Reason.SUFFIX_STATE, PrivatePrefixDiscovery.Reason.SUFFIX_STATE,
        PrivatePrefixDiscovery.Reason.RUNTIME_KEY, PrivatePrefixDiscovery.Reason.SUFFIX_MATCH,
        PrivatePrefixDiscovery.Reason.OPAQUE_SUFFIX);
    for (int i = 0; i < reasons.size(); i++) {
      var root = graph.traversal().V().asAdmin();
      root.addStep(suffixes.get(i).asAdmin().getStartStep().clone());
      assertThat(new SuffixAdmissionFacts(root).reason(1)).isEqualTo(reasons.get(i));
    }
  }

  /** A merge can use history even when no suffix step reads a label by name. */
  @Test
  public void unsortedPrefixLabelsRefuseMergingSuffixAndUnlabelledControlQualifies() {
    var labelled = graph.traversal().V().out("r").as("kept").barrier(2).values("key").asAdmin();
    var unlabelled = graph.traversal().V().out("r").barrier(2).values("key").asAdmin();
    assertThat(new SuffixAdmissionFacts(labelled).reason(2))
        .isEqualTo(PrivatePrefixDiscovery.Reason.LOST_EQUALITY_STATE);
    assertThat(new SuffixAdmissionFacts(unlabelled).reason(2)).isNull();
  }

  /** An optional child with the incoming bulk cannot reduce it to a single count. */
  @Test
  public void optionalReductionHasItsOwnReason() {
    var reducer = graph.traversal().V().out("r").optional(__.count()).asAdmin();
    var control = graph.traversal().V().out("r").optional(__.out("s")).asAdmin();
    assertThat(new SuffixAdmissionFacts(reducer).reason(2))
        .isEqualTo(PrivatePrefixDiscovery.Reason.OPTIONAL_REDUCTION);
    assertThat(new SuffixAdmissionFacts(control).reason(2)).isNull();
  }

  /** Whole-native optional reduction sees the merged bulk when an explicit barrier is present. */
  @Test
  public void nativeOptionalReductionCanObserveMergedBulk() {
    var session = YTDBStrategyUtil.resolveYtdbSession(graph.traversal().V().asAdmin());
    session.getConfiguration().setValue(
        GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED, false);
    session.createVertexClass("Start");
    session.createVertexClass("End");
    session.createEdgeClass("r");
    session.createEdgeClass("s");
    var middle = graph.addVertex(T.label, "End");
    graph.addVertex(T.label, "Start").addEdge("r", middle);
    graph.addVertex(T.label, "Start").addEdge("r", middle);
    middle.addEdge("s", graph.addVertex(T.label, "End"));
    middle.addEdge("s", graph.addVertex(T.label, "End"));
    graph.tx().commit();
    var source = graph.traversal().withoutStrategies(LazyBarrierStrategy.class);
    var merged = source.V().hasLabel("Start").out("r").barrier()
        .optional(__.out("s").count()).toList();
    var separate = source.V().hasLabel("Start").out("r")
        .optional(__.out("s").count()).toList();
    assertThat(merged).containsExactlyInAnyOrder(0L, 4L);
    assertThat(separate).containsExactlyInAnyOrder(0L, 2L, 2L);
  }

  /** A user iterator supplier and a lambda predicate are never called by private admission. */
  @Test
  public void executableOverridesAreRefusedWithoutInvocation() {
    var session = YTDBStrategyUtil.resolveYtdbSession(graph.traversal().V().asAdmin());
    session.getConfiguration().setValue(
        GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED, true);
    var discovery = new PrivatePrefixDiscovery();
    var withSupplier = graph.traversal().V().optional(__.out("r")).asAdmin();
    ((GraphStep<?, ?>) withSupplier.getStartStep()).setIteratorSupplier(() -> {
      throw new AssertionError("source iterator");
    });
    var withPredicate = graph.traversal().V().optional(__.filter(v -> {
      throw new AssertionError("predicate");
    })).asAdmin();
    for (var shape : List.of(withSupplier, withPredicate)) {
      try (var refused =
          discovery.discover(shape, QuerySafetyAdmission.prepare(shape), cut -> true)) {
        assertThat(refused.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SAFETY_VETO);
      }
    }
  }

  /** Global and child sorts refuse independently of a value-only property suffix. */
  @Test
  public void prefixSortsRefuseEvenWhenNested() {
    var rootSort = graph.traversal().V().out("r").order().values("key").asAdmin();
    var childSort = graph.traversal().V().filter(__.out("r").order(Scope.local))
        .values("key").asAdmin();
    var control = graph.traversal().V().filter(__.out("r")).values("key").asAdmin();
    assertThat(new SuffixAdmissionFacts(rootSort).reason(3))
        .isEqualTo(PrivatePrefixDiscovery.Reason.PREFIX_SORT);
    assertThat(new SuffixAdmissionFacts(childSort).reason(2))
        .isEqualTo(PrivatePrefixDiscovery.Reason.PREFIX_SORT);
    assertThat(new SuffixAdmissionFacts(control).reason(2)).isNull();
  }

  /** Position steps refuse upstream and downstream, including tail after both barrier capacities. */
  @Test
  public void positionStepsCannotSelectRowsOnEitherSide() {
    var source = graph.traversal();
    var roots = List.of(source.V().limit(1), source.V().range(1, 2),
        source.V().skip(1), source.V().tail(1));
    for (var query : roots) {
      var root = query.values("key").asAdmin();
      assertThat(new SuffixAdmissionFacts(root).reason(2))
          .isEqualTo(PrivatePrefixDiscovery.Reason.PREFIX_POSITION);
      assertThat(new SuffixAdmissionFacts(root).reason(1))
          .isEqualTo(PrivatePrefixDiscovery.Reason.SUFFIX_ORDER);
    }
    assertThat(new SuffixAdmissionFacts(source.V().values("key").asAdmin()).reason(1)).isNull();
    for (int capacity : List.of(1, 2)) {
      var shape = source.V().hasLabel("Start").out("r").barrier(capacity).out("s").tail(2)
          .optional(__.out("z")).asAdmin();
      assertThat(new SuffixAdmissionFacts(shape).reason(6))
          .isEqualTo(PrivatePrefixDiscovery.Reason.PREFIX_POSITION);
    }
  }

  /** A value modulator with an executable bypass refuses on either side of a cut. */
  @Test
  public void valueTraversalBypassIsNotProvedByItsKey() {
    for (var bypass : List.of(__.values("key"), __.order().values("key"))) {
      var root = graph.traversal().V().valueMap("key").asAdmin();
      ((ByModulating) root.getEndStep())
          .modulateBy(new ValueTraversal<>("key", bypass.asAdmin()));
      assertThat(new SuffixAdmissionFacts(root).reason(1))
          .isEqualTo(PrivatePrefixDiscovery.Reason.OPAQUE_VALUE_BYPASS);
    }
    var prefix = graph.traversal().V().as("origin").out("r").project("other").asAdmin();
    ((ByModulating) prefix.getEndStep())
        .modulateBy(new ValueTraversal<>("key", __.values("key").asAdmin()));
    var root = graph.traversal().V().as("origin").out("r").project("other")
        .select(Pop.last, "origin").optional(__.out("s")).asAdmin();
    root.removeStep(2);
    root.addStep(2, prefix.getEndStep().clone());
    assertThat(new SuffixAdmissionFacts(root).reason(4))
        .isEqualTo(PrivatePrefixDiscovery.Reason.OPAQUE_VALUE_BYPASS);
  }

  /** A token modulator in a nested suffix step cannot use executable bypass state. */
  @Test
  public void nestedSuffixTokenBypassRefusesEveryProperCut() {
    var map = __.valueMap("key");
    var token = new org.apache.tinkerpop.gremlin.process.traversal.lambda.TokenTraversal<
        Object, Object>(T.label);
    ((ByModulating) map.asAdmin().getEndStep()).modulateBy(token);
    var root = graph.traversal().V().out("r").optional(map).asAdmin();
    assertThat(new SuffixAdmissionFacts(root).reason(2)).isNull();

    token.setBypassTraversal(__.<Object>identity().asAdmin());
    var facts = new SuffixAdmissionFacts(root);
    assertThat(facts.reason(1)).isEqualTo(PrivatePrefixDiscovery.Reason.OPAQUE_VALUE_BYPASS);
    assertThat(facts.reason(2)).isEqualTo(PrivatePrefixDiscovery.Reason.OPAQUE_VALUE_BYPASS);
  }

  /** Every proposed cut sees the same prepared suffix limit without another scan or a build. */
  @Test
  public void preparedLateRefusalVisitsGrowLinearly() {
    var session = YTDBStrategyUtil.resolveYtdbSession(graph.traversal().V().asAdmin());
    session.getConfiguration().setValue(
        GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED, true);
    int previous = 0;
    for (int hops : List.of(24, 48)) {
      var query = graph.traversal().V();
      for (int i = 0; i < hops; i++) {
        query = query.out("r");
      }
      var root = beforeSelection(query.optional(__.out("s")).limit(1).asAdmin());
      var facts = new SuffixAdmissionFacts(root);
      int visits = facts.visits();
      assertThat(visits).isPositive().isLessThan(3 * hops);
      assertThat(visits).isEqualTo(root.getSteps().size() + 1);
      if (previous != 0) {
        assertThat(visits - previous).isBetween(24, 48);
      }
      previous = visits;
      var builds = new AtomicInteger();
      var observedCuts = new HashSet<Integer>();
      var discovery = new PrivatePrefixDiscovery((traversal, inputs, observer) -> {
        assertThat(observer).isNotNull();
        return GremlinStepWalker.production().walkObserved(traversal, inputs, cut -> {
          observedCuts.add(cut);
          observer.accept(cut);
        });
      }, (db, translation, scope) -> {
        builds.incrementAndGet();
        throw new AssertionError("Refusal must precede the build");
      });
      try (
          var refused = discovery.discover(root, QuerySafetyAdmission.prepare(root), cut -> true)) {
        assertThat(refused.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SUFFIX_ORDER);
      }
      assertThat(facts.visits()).isEqualTo(visits);

      var preparation = new PrivateCandidatePreparation(discovery);
      var scans = new AtomicInteger();
      var measured = spy(root);
      var stack = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
      doAnswer(call -> {
        // Count every facts pass, including instances whose visits are not returned.
        if (stack.walk(frames -> frames
            .anyMatch(frame -> frame.getDeclaringClass() == SuffixAdmissionFacts.class))) {
          scans.incrementAndGet();
        }
        return call.callRealMethod();
      }).when(measured).getSteps();
      // The prepared root also has barriers, so not every literal position is a completion.
      observedCuts.remove(root.getSteps().size());
      assertThat(observedCuts).contains(1).hasSizeGreaterThan(hops / 2);
      for (var cuts : List.of(Set.of(1), Set.copyOf(observedCuts))) {
        observedCuts.clear();
        scans.set(0);
        try (var result = preparation.prepare(measured,
            new PrivateCandidatePreparation.Policy(cuts))) {
          assertThat(observedCuts).containsAll(cuts);
          assertThat(result.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SUFFIX_ORDER);
          assertThat(result.admissionVisits()).isEqualTo(visits);
          assertThat(scans).as("admission scans for %s cuts", cuts.size()).hasValue(1);
        }
      }
      assertThat(builds).hasValue(0);
    }
  }
}
