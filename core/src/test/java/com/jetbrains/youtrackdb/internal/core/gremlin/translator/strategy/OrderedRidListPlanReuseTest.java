package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.api.config.OrderByNullsPlacement;
import com.jetbrains.youtrackdb.api.gremlin.tokens.YTDBQueryConfigParam;
import com.jetbrains.youtrackdb.internal.SequentialTest;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.SharedContext;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.exception.SecurityAccessException;
import com.jetbrains.youtrackdb.internal.core.gremlin.GraphBaseTest;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraph;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraphFactory;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBTransaction;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.AbstractMatchPlanStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.YTDBMatchPlanStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.step.sideeffect.YTDBGraphStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.optimization.YTDBOrderRidTieBreakStrategy;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.ImmutableSchema;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.metadata.security.Role;
import com.jetbrains.youtrackdb.internal.core.metadata.security.Rule;
import com.jetbrains.youtrackdb.internal.core.sql.ResolvedOrderByNullsPlacement;
import com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.RuntimeRidStartStep;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.tinkerpop.gremlin.process.traversal.Order;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.TraversalStrategy.ProviderOptimizationStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.lambda.ValueTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.GraphStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.OrderGlobalStep;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.AbstractTraversalStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.decoration.OptionsStrategy;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.structure.util.GraphFactory;
import org.junit.Test;
import org.junit.experimental.categories.Category;

/** Exercises list admission and physical reuse through the normal strategy pass. */
@Category(SequentialTest.class)
public class OrderedRidListPlanReuseTest extends GraphBaseTest {

  private static final class DnqOrder extends
      AbstractTraversalStrategy<ProviderOptimizationStrategy>
      implements ProviderOptimizationStrategy {

    private int boundaries;

    @Override
    public Set<Class<? extends ProviderOptimizationStrategy>> applyPrior() {
      return Set.of(GremlinToMatchStrategy.class);
    }

    @Override
    public void apply(Traversal.Admin<?, ?> traversal) {
      if (traversal.getStartStep() instanceof YTDBMatchPlanStep<?, ?>) {
        boundaries++;
        return;
      }
      for (var step : traversal.getSteps()) {
        if (step instanceof OrderGlobalStep<?, ?> order) {
          assertThat(order.getComparators().getFirst().getValue0())
              .isInstanceOf(ValueTraversal.class);
        }
      }
    }
  }

  private GremlinPlanCache cache() {
    return GremlinPlanCache.instance(session);
  }

  private GraphTraversal<Vertex, Vertex> page(YTDBGraph current, String label, Order direction,
      int limit, OrderByNullsPlacement placement, Object... ids) {
    return configuredPage(current, false, label, direction, limit, placement, ids);
  }

  private GraphTraversal<Vertex, Vertex> configuredPage(YTDBGraph current, boolean nativeOnly,
      String label, Order direction, int limit, OrderByNullsPlacement placement, Object... ids) {
    return configuredPage(current, nativeOnly, true, label, direction, limit, placement, ids);
  }

  private GraphTraversal<Vertex, Vertex> configuredPage(YTDBGraph current, boolean nativeOnly,
      boolean polymorphic, String label, Order direction, int limit,
      OrderByNullsPlacement placement,
      Object... ids) {
    var source = current.traversal();
    if (nativeOnly) {
      source = source.withoutStrategies(GremlinToMatchStrategy.class);
    }
    var start = source.V(ids);
    if (label != null) {
      start = start.hasLabel(label);
    }
    var admin = start.asAdmin();
    admin.setStrategies(admin.getStrategies().clone().addStrategies(
        OptionsStrategy.build()
            .with(YTDBQueryConfigParam.orderByNullsPlacementAsc.name(), placement.name())
            .with(YTDBQueryConfigParam.orderByNullsPlacementDesc.name(), placement.name())
            .with(YTDBQueryConfigParam.polymorphicQuery.name(), polymorphic)
            .create(),
        new DnqOrder()));
    return start.order().by("name", direction).range(0, limit);
  }

  private InternalExecutionPlan prepareList(GraphTraversal<Vertex, Vertex> query, boolean hit,
      Object... ids) throws ReflectiveOperationException {
    long physicalHits = cache().getHits();
    long translationHits = cache().getTranslationHits();
    long translationMisses = cache().getTranslationMisses();
    var admin = query.asAdmin();
    var provider = admin.getStrategies().getStrategy(DnqOrder.class).orElseThrow();
    int previousBoundaries = provider.boundaries;
    admin.applyStrategies();
    assertThat(cache().getHits()).as("physical list hit").isEqualTo(physicalHits + (hit ? 1 : 0));
    assertThat(cache().getTranslationHits()).as("list translation hit").isEqualTo(translationHits);
    assertThat(cache().getTranslationMisses()).as("list translation lookup")
        .isEqualTo(translationMisses);
    assertThat(admin.getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
    assertThat(provider.boundaries).as("provider strategy ran after translation")
        .isEqualTo(previousBoundaries + 1);
    var boundary = (YTDBMatchPlanStep<?, ?>) admin.getStartStep();
    var plan = boundary.getPlan();
    assertThat(plan.getSteps()).as("admitted list source")
        .anyMatch(RuntimeRidStartStep.class::isInstance);
    assertThat(plan.prettyPrint(0, 2)).contains("FETCH FROM RID LIST PARAMETER");
    var planningParameters = plan.getContext().getInputParameters();
    assertThat(planningParameters == null || !planningParameters.containsKey(0))
        .as("template does not retain the list").isTrue();
    var field = AbstractMatchPlanStep.class.getDeclaredField("inputParameters");
    field.setAccessible(true);
    assertThat(((Map<?, ?>) field.get(boundary)).get(0)).isInstanceOf(RuntimeRidListBinding.class);
    var binding = (RuntimeRidListBinding) ((Map<?, ?>) field.get(boundary)).get(0);
    var coordinates = new ArrayList<>();
    binding.iterator().forEachRemaining(coordinates::add);
    assertThat(coordinates).as("written RID slot order").containsExactly(ids);
    return plan;
  }

  private static InternalExecutionPlan prepareLiteral(GraphTraversal<Vertex, Vertex> query) {
    query.asAdmin().applyStrategies();
    assertThat(query.asAdmin().getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
    var plan = ((YTDBMatchPlanStep<?, ?>) query.asAdmin().getStartStep()).getPlan();
    assertThat(plan.prettyPrint(0, 2)).as("literal control source")
        .doesNotContain("FETCH FROM RID LIST PARAMETER");
    return plan;
  }

  private Object add(String label, String name) {
    return (name == null ? graph.addVertex(T.label, label)
        : graph.addVertex(T.label, label, "name", name)).id();
  }

  private static List<Object> rows(GraphTraversal<Vertex, Vertex> traversal) {
    return traversal.toList().stream().map(Vertex::id).toList();
  }

  @Test
  public void fullAndZeroListSharesUsePrivatePlansWithoutBlockingOrdinaryReuse() throws Exception {
    var a = add("Page", "z");
    var b = add("Page", "a");
    var c = add("Page", null);
    graph.tx().commit();
    var context = session.getSharedContext();
    var field = SharedContext.class.getDeclaredField("gremlinPlanCache");
    field.setAccessible(true);
    var original = cache();
    var small = new GremlinPlanCache(10);
    field.set(context, small);
    try {
      var resident = checkedPage(null, false, true, b, a);
      assertThat(checkedPage(null, true, true, a, b)).isSameAs(resident);
      var firstPrivate = checkedPage(null, false, false, c, b, a);
      assertThat(checkedPage(null, false, false, b, a, c)).isNotSameAs(firstPrivate);
      assertThat(small.size()).as("only the two-member list is resident").isEqualTo(1);

      var ordinary = checkedPage("Page", false, true);
      assertThat(checkedPage("Page", true, true)).isSameAs(ordinary);
      assertThat(small.listCount(false)).isEqualTo(1);
      small.invalidate();
      var admitted = checkedPage(null, false, true, c, b, a);
      assertThat(checkedPage(null, true, true, b, a, c)).isSameAs(admitted);

      var zeroShare = new GremlinPlanCache(9);
      field.set(context, zeroShare);
      var zeroPrivate = checkedPage(null, false, false, b, a);
      assertThat(checkedPage(null, false, false, a, b)).isNotSameAs(zeroPrivate);
      assertThat(zeroShare.size()).isZero();
      assertThat(zeroShare.listCount(false)).isZero();
    } finally {
      field.set(context, original);
    }
  }

  private InternalExecutionPlan checkedPage(String label, boolean hit, boolean shared,
      Object... ids) throws Exception {
    var cache = cache();
    cache.setRuntimeRidStartEnabled(false);
    var control = configuredPage(graph, ids.length == 0, label, Order.asc, 3,
        OrderByNullsPlacement.LAST, ids);
    if (ids.length != 0) {
      prepareLiteral(control);
    }
    var expected = rows(control);
    cache.setRuntimeRidStartEnabled(true);

    var query = page(graph, label, Order.asc, 3, OrderByNullsPlacement.LAST, ids);
    var walks = new AtomicInteger();
    var walker = new GremlinToMatchStrategy.TraversalTranslator() {
      @Override
      public GremlinToMatchTranslator.TranslationResult translate(Traversal.Admin<?, ?> traversal) {
        throw new AssertionError("expected resolved translation settings");
      }

      @Override
      public GremlinToMatchTranslator.TranslationResult translate(Traversal.Admin<?, ?> traversal,
          Boolean missing, ResolvedOrderByNullsPlacement nulls, Boolean polymorphic,
          TranslationEnvironment environment, RuntimeRidStartEligibility.EligibleStart start) {
        walks.incrementAndGet();
        return GremlinStepWalker.production().walk(traversal, GremlinStepWalker.NO_CHILD_SCOPE,
            missing, nulls, polymorphic, true, start, environment);
      }
    };
    var acquisition = new AtomicReference<GremlinPlanCache.Entry<InternalExecutionPlan>>();
    var fingerprint = new AtomicReference<String>();
    query.asAdmin().getStrategies().addStrategies(new GremlinToMatchStrategy(walker,
        (db, translation, scope) -> {
          fingerprint.set(GremlinPlanFingerprint.fingerprint(translation.inputs(),
              translation.shaping()));
          var result = GremlinToMatchStrategy.buildPlanEntry(db, translation, scope);
          acquisition.set(result);
          return result;
        }));
    var plans = new AtomicInteger();
    cache.beforeUncachedPlanning = (inputs, ctx) -> plans.incrementAndGet();
    if (ids.length == 0) {
      GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.set(true);
    }
    try {
      var plan = ids.length == 0 ? prepareLiteral(query) : prepareList(query, hit, ids);
      assertThat(walks.get()).as("walker calls").isEqualTo(1);
      assertThat(plans.get()).as("uncached planner calls").isEqualTo(hit ? 0 : 1);
      assertThat(acquisition.get().sharedPlanTemplate).as("boundary plan is shared")
          .isEqualTo(shared);
      assertThat(acquisition.get().value).isSameAs(plan);
      assertThat(cache.peekStored(fingerprint.get())).isSameAs(shared ? plan : null);
      assertThat(rows(query)).isEqualTo(expected);
      return plan;
    } finally {
      GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.remove();
      cache.beforeUncachedPlanning = null;
    }
  }

  @Test
  public void sameLengthRebindsInWrittenOrderAndKeepsOverlappingInvocationsPrivate()
      throws Exception {
    session.createVertexClass("Page");
    var a = add("Page", "tie");
    var b = add("Page", "tie");
    var c = add("Page", null);
    var d = add("Page", "first");
    graph.tx().commit();
    cache().setRuntimeRidStartEnabled(false);
    var controlLeft = page(graph, "Page", Order.asc, 3, OrderByNullsPlacement.LAST, c, b, a);
    var controlRight = page(graph, "Page", Order.asc, 3, OrderByNullsPlacement.LAST, a, c, d);
    assertThat(prepareLiteral(controlLeft).prettyPrint(0, 2)).contains("FETCH FROM RIDs");
    assertThat(prepareLiteral(controlRight).prettyPrint(0, 2)).contains("FETCH FROM RIDs");
    var expectedLeft = rows(controlLeft);
    var expectedRight = rows(controlRight);
    assertThat(expectedLeft).hasSize(3).contains(b, a, c);
    assertThat(expectedRight).containsExactly(d, a, c);
    cache().setRuntimeRidStartEnabled(true);
    var left = page(graph, "Page", Order.asc, 3, OrderByNullsPlacement.LAST, c, b, a);
    var right = page(graph, "Page", Order.asc, 3, OrderByNullsPlacement.LAST, a, c, d);
    var template = prepareList(left, false, c, b, a);
    assertThat(prepareList(right, true, a, c, d)).isSameAs(template);
    assertThat(left.next().id()).isEqualTo(expectedLeft.getFirst());
    assertThat(right.next().id()).isEqualTo(expectedRight.getFirst());
    assertThat(rows(left)).isEqualTo(expectedLeft.subList(1, 3));
    assertThat(rows(right)).isEqualTo(expectedRight.subList(1, 3));
  }

  @Test
  public void countLimitDirectionAndNullPlacementSeparatePhysicalEntries() throws Exception {
    var a = add("Page", "z");
    var b = add("Page", "a");
    var c = add("Page", null);
    graph.tx().commit();
    for (int kind = 0; kind < 5; kind++) {
      var ids = kind == 1 ? new Object[] {a, b} : new Object[] {c, a, b};
      int limit = kind == 2 ? 1 : 2;
      var direction = kind == 3 ? Order.desc : Order.asc;
      var placement = kind == 4 ? OrderByNullsPlacement.FIRST : OrderByNullsPlacement.LAST;
      var query = page(graph, null, direction, limit, placement, ids);
      var plan = prepareList(query, false, ids);
      var hit = page(graph, null, direction, limit, placement, ids);
      assertThat(prepareList(hit, true, ids)).isSameAs(plan);
      cache().setRuntimeRidStartEnabled(false);
      var control = page(graph, null, direction, limit, placement, ids);
      assertThat(prepareLiteral(control).prettyPrint(0, 2)).contains("FETCH FROM RIDs");
      var expected = rows(control);
      cache().setRuntimeRidStartEnabled(true);
      assertThat(rows(query)).isEqualTo(expected);
      assertThat(rows(hit)).isEqualTo(expected);
    }
  }

  @Test
  public void wrongClassAndDuplicateListsDoNotPoisonEligibleListsOfThatLength() throws Exception {
    var a = add("Page", "a");
    var b = add("Page", "b");
    var other = add("Wrong", "c");
    graph.tx().commit();
    var rejected = page(graph, "Page", Order.asc, 2, OrderByNullsPlacement.LAST, a, other);
    var hits = cache().getHits();
    assertThat(prepareLiteral(rejected).prettyPrint(0, 2))
        .contains("FETCH FROM RIDs", a.toString()).doesNotContain(other.toString());
    assertThat(rows(rejected)).containsExactly(a);
    var duplicate = page(graph, "Page", Order.asc, 2, OrderByNullsPlacement.LAST, a, a);
    duplicate.asAdmin().applyStrategies();
    assertThat(duplicate.asAdmin().getStartStep()).isInstanceOf(GraphStep.class);
    var nativeDuplicate =
        configuredPage(graph, true, "Page", Order.asc, 2, OrderByNullsPlacement.LAST, a, a);
    assertThat(rows(nativeDuplicate)).containsExactly(a, a);
    assertThat(rows(duplicate)).isEqualTo(rows(configuredPage(graph, true, "Page", Order.asc, 2,
        OrderByNullsPlacement.LAST, a, a)));
    assertThat(cache().getHits()).isEqualTo(hits);
    var first = page(graph, "Page", Order.asc, 2, OrderByNullsPlacement.LAST, b, a);
    var second = page(graph, "Page", Order.asc, 2, OrderByNullsPlacement.LAST, a, b);
    var translationCache = GremlinToMatchStrategy.withTranslationCache(true);
    var listKeys = new ArrayList<GremlinShapeKey>();
    translationCache.extractionObserver = extraction -> listKeys.add(extraction.key());
    for (var query : List.of(first, second)) {
      query.asAdmin().getStrategies().addStrategies(translationCache);
    }
    var template = prepareList(first, false, b, a);
    assertThat(prepareList(second, true, a, b)).isSameAs(template);
    assertThat(listKeys).hasSize(2).containsOnly(listKeys.getFirst());
    assertThat(cache().containsTranslation(listKeys.getFirst()))
        .as("no translation entry under the admitted list key").isFalse();
    assertThat(rows(first)).containsExactly(a, b);
    assertThat(rows(second)).containsExactly(a, b);
  }

  @Test
  public void nonVertexIdentifierStaysOnLiteralPathWithNativeErrorControl() {
    var a = graph.addVertex(T.label, "Page", "name", "a");
    var b = graph.addVertex(T.label, "Page", "name", "b");
    var edge = a.addEdge("Link", b);
    graph.tx().commit();
    long hits = cache().getHits();
    var rejected = page(graph, null, Order.asc, 2, OrderByNullsPlacement.LAST, edge.id(), a.id());
    assertThat(prepareLiteral(rejected).prettyPrint(0, 2)).contains("FETCH FROM RIDs");
    assertThat(rows(rejected)).containsExactly(a.id());
    var nativePage = configuredPage(graph, true, null, Order.asc, 2,
        OrderByNullsPlacement.LAST, edge.id(), a.id());
    nativePage.asAdmin().applyStrategies();
    assertThat(nativePage.asAdmin().getStartStep()).isInstanceOf(YTDBGraphStep.class);
    // The native graph API tries to open the edge as a vertex. Literal MATCH skips it.
    assertThat(catchThrowable(() -> rows(nativePage)))
        .isExactlyInstanceOf(IllegalStateException.class)
        .hasMessage("Entity is not a vertex");
    assertThat(cache().getHits()).isEqualTo(hits);
  }

  @Test
  public void explainUsesTheListPlanAndProfileKeepsNativeResults() throws Exception {
    var a = add("Page", "a");
    var b = add("Page", "b");
    graph.tx().commit();
    var query = typedPage(b, a);
    var explanation = query.explain().toString();
    assertThat(explanation).contains("DnqOrder", "YTDBMatchPlanStep");
    // Explanation applies strategies to a clone. This invocation still needs its own binding.
    prepareList(query, true, b, a);
    var expected = rows(query);
    assertThat(expected).containsExactly(a, b);
    long profiledHits = cache().getHits();
    var profile = typedPage(b, a).profile();
    profile.asAdmin().applyStrategies();
    assertThat(profile.asAdmin().getStartStep()).isExactlyInstanceOf(YTDBGraphStep.class);
    assertThat(profile.next().toString()).contains("Traversal Metrics");
    var passthrough = typedPage(b, a).profile("pageMetrics");
    passthrough.asAdmin().applyStrategies();
    assertThat(passthrough.asAdmin().getStartStep()).isExactlyInstanceOf(YTDBGraphStep.class);
    assertThat(rows(passthrough)).isEqualTo(expected);
    assertThat(cache().getHits()).as("profile does not reuse a list plan").isEqualTo(profiledHits);
  }

  @Test
  public void membershipIncludesOwnAndInheritedCollectionsButNoForeignCollections() {
    var ids = createParentAndChildMembers();
    var other = session.createVertexClass("Other");
    var edge = session.createEdgeClass("Rel");
    var snapshot = session.getMetadata().getImmutableSchemaSnapshot();
    var startClass = snapshot.getClassInternal("Page");
    assertThat(RuntimeRidListBinding.admit(ids, startClass)).isNotNull();
    for (int collection : List.of(other.getCollectionIds()[0], edge.getCollectionIds()[0],
        session.addCollection("unowned"))) {
      assertThat(RuntimeRidListBinding.admit(
          new Object[] {ids[1], new RecordId(collection, 1)}, startClass))
          .as("foreign collection %s", collection).isNull();
    }
  }

  @Test
  public void exactLabelKeepsTheExactClassFilterOnMissAndHit() throws Exception {
    session.createVertexClass("Page");
    session.createClass("SubPage", "Page");
    var parent = add("Page", "b");
    var child = add("SubPage", "a");
    graph.tx().commit();
    cache().setRuntimeRidStartEnabled(false);
    var literal = exactPage(parent, child);
    assertThat(prepareLiteral(literal).prettyPrint(0, 2)).contains("FETCH FROM RIDs");
    var expected = rows(literal);
    assertThat(expected).containsExactly(parent);

    cache().setRuntimeRidStartEnabled(true);
    var cold = exactPage(parent, child);
    var warm = exactPage(child, parent);
    var template = prepareList(cold, false, parent, child);
    assertThat(prepareList(warm, true, child, parent)).isSameAs(template);
    assertThat(rows(cold)).isEqualTo(expected);
    assertThat(rows(warm)).isEqualTo(expected);
  }

  @Test
  public void listTimeoutKeepsLiteralRowsForEveryLabelModeOnMissAndHit() throws Exception {
    var ids = createParentAndChildMembers();
    var tx = (YTDBTransaction) graph.tx();
    tx.open();
    var configuration = tx.getDatabaseSession().getConfiguration();
    var key = GlobalConfiguration.COMMAND_TIMEOUT;
    long previous = configuration.getValueAsLong(key);
    try {
      // A very large budget exercises the literal filter deadline without waiting for a clock.
      configuration.setValue(key, Long.MAX_VALUE);
      for (var mode : List.of("none", "polymorphic", "exact")) {
        var label = mode.equals("none") ? null : "Page";
        boolean polymorphic = !mode.equals("exact");
        cache().setRuntimeRidStartEnabled(false);
        var literal = configuredPage(graph, false, polymorphic, label, Order.asc, 2,
            OrderByNullsPlacement.LAST, ids);
        var plan = prepareLiteral(literal).prettyPrint(0, 2);
        assertThat(plan).contains("FETCH FROM RIDs", "TIMEOUT (" + Long.MAX_VALUE + "ms)");
        var expected = rows(literal);

        cache().setRuntimeRidStartEnabled(true);
        var cold = configuredPage(graph, false, polymorphic, label, Order.asc, 2,
            OrderByNullsPlacement.LAST, ids);
        var warm = configuredPage(graph, false, polymorphic, label, Order.asc, 2,
            OrderByNullsPlacement.LAST, ids);
        var template = prepareList(cold, false, ids);
        assertThat(prepareList(warm, true, ids)).isSameAs(template);
        var coldRows = rows(cold);
        var warmRows = rows(warm);
        assertThat(coldRows).as("%s label mode on miss", mode).isEqualTo(expected);
        assertThat(warmRows).as("%s label mode on hit", mode).isEqualTo(expected);
      }
    } finally {
      configuration.setValue(key, previous);
      cache().setRuntimeRidStartEnabled(true);
    }
  }

  private GraphTraversal<Vertex, Vertex> exactPage(Object... ids) {
    return configuredPage(graph, false, false, "Page", Order.asc, 2,
        OrderByNullsPlacement.LAST, ids);
  }

  private GraphTraversal<Vertex, Vertex> typedPage(Object... ids) {
    return page(graph, "Page", Order.asc, 2, OrderByNullsPlacement.LAST, ids);
  }

  private GremlinToMatchStrategy.TraversalTranslator listWalker(boolean disagree) {
    return new GremlinToMatchStrategy.TraversalTranslator() {
      @Override
      public GremlinToMatchTranslator.TranslationResult translate(Traversal.Admin<?, ?> traversal) {
        throw new AssertionError("expected resolved translation settings");
      }

      @Override
      public GremlinToMatchTranslator.TranslationResult translate(
          Traversal.Admin<?, ?> traversal, Boolean missing, ResolvedOrderByNullsPlacement nulls,
          Boolean polymorphic, RuntimeRidStartEligibility.EligibleStart runtimeStart) {
        var result = GremlinToMatchTranslator.translate(
            traversal, missing, nulls, polymorphic, runtimeStart);
        if (!disagree || runtimeStart == null) {
          return result;
        }
        // Keep the descriptor and slot, but substitute a binding from a different invocation.
        return new GremlinToMatchTranslator.TranslationResult(
            result.inputs(), result.childPlans(), result.postConcatOps(), result.boundaryAlias(),
            result.outputType(), result.returnClass(), Map.of(0, new Object()),
            result.cacheEligible(),
            result.shaping(), result.hasContributions(), result.userLabelAliases());
      }
    };
  }

  @Test
  public void encoderWalkerDisagreementRetriesLiteralWithoutUsingTheListCache() {
    var a = add("Page", "a");
    var b = add("Page", "b");
    graph.tx().commit();
    var cache = cache();
    var reports = new ArrayList<String>();
    var publications = new AtomicInteger();
    var strategy = new GremlinToMatchStrategy(listWalker(true),
        GremlinToMatchStrategy::buildPlanEntry, true, reports::add);
    var query = typedPage(b, a);
    query.asAdmin().getStrategies().addStrategies(strategy);
    long hits = cache.getHits();
    long misses = cache.getMisses();
    long errors = GremlinTranslationMetrics.of(session).getErrors();
    cache.afterPlanPublication = publications::incrementAndGet;
    try {
      assertThat(prepareLiteral(query).prettyPrint(0, 2)).contains("FETCH FROM RIDs");
      assertThat(rows(query)).containsExactly(a, b);
    } finally {
      cache.afterPlanPublication = null;
    }
    assertThat(cache.getHits()).isEqualTo(hits);
    assertThat(cache.getMisses()).isEqualTo(misses);
    assertThat(publications.get()).isZero();
    assertThat(reports).containsExactly("Cold RID list binding agreement failed");
    assertThat(GremlinTranslationMetrics.of(session).getErrors()).isEqualTo(errors + 1);
    assertFreshLiteralRows(List.of(a, b), b, a);
  }

  @Test
  public void superclassChangeBeforeAcquisitionRetriesWithoutLookingUpAListPlan() {
    var ids = createParentAndChildMembers();
    var query = typedPage(ids);
    var builds = new AtomicInteger();
    var strategy = new GremlinToMatchStrategy(listWalker(false), (db, translation, scope) -> {
      builds.incrementAndGet();
      return GremlinToMatchStrategy.buildPlanEntry(db, translation, scope);
    });
    strategy.extractionObserver = extraction -> {
      assertThat(extraction.runtimeListOwner()).isSameAs(query.asAdmin().getStartStep());
      detachSubclass(((YTDBTransaction) graph.tx()).getDatabaseSession());
    };
    query.asAdmin().getStrategies().addStrategies(strategy);
    assertThat(prepareLiteral(query).prettyPrint(0, 2)).contains("FETCH FROM RIDs");
    assertThat(builds.get()).as("no list plan acquisition after a view change").isZero();
    var actual = rows(query);
    assertThat(actual).containsExactly(ids[1]);
    assertFreshLiteralRows(actual, ids);
  }

  @Test
  public void nonCandidateStrategyDoesNotBuildAnAbsentSchemaSnapshot() {
    var a = add("Page", "a");
    var b = add("Page", "b");
    graph.tx().commit();
    var traversal = graph.traversal().V(a, b).asAdmin();
    var start = traversal.getStartStep();
    // Decline before normal planning to measure admission, not later metadata use.
    var strategy = new GremlinToMatchStrategy(ignored -> null);
    session.getSharedContext().getSchema().forceSnapshot();
    try (var builds = mockConstruction(ImmutableSchema.class)) {
      strategy.apply(traversal);
      assertThat(builds.constructed()).as("snapshots built by list rejection").isEmpty();
      assertThat(traversal.getStartStep()).isSameAs(start);
    } finally {
      // If admission built a snapshot, discard the mock before teardown uses the schema.
      session.getSharedContext().getSchema().forceSnapshot();
    }
  }

  @Test
  public void ownedPlanClosesIfThePostBuildViewCheckThrows() throws Exception {
    var ids = createParentAndChildMembers();
    var query = typedPage(ids);
    var tx = (YTDBTransaction) graph.tx();
    tx.open();
    var db = tx.getDatabaseSession();
    var metadata = db.getMetadata();
    var throwing = spy(metadata);
    doThrow(new IllegalStateException("test view check")).when(throwing)
        .getPinnedSchemaSnapshot();
    var metadataField = DatabaseSessionEmbedded.class.getDeclaredField("metadata");
    metadataField.setAccessible(true);
    var owned = new AtomicReference<InternalExecutionPlan>();
    var strategy = new GremlinToMatchStrategy(listWalker(false), (reading, translation, scope) -> {
      var ownedScope = new GremlinToMatchStrategy.CacheScope(scope.generation, false, reading);
      var entry = GremlinToMatchStrategy.buildPlanEntry(reading, translation, ownedScope);
      var plan = spy(entry.value);
      owned.set(plan);
      try {
        metadataField.set(reading, throwing);
      } catch (IllegalAccessException e) {
        throw new AssertionError(e);
      }
      return GremlinPlanCache.Entry.owned(plan, scope.generation);
    });
    var errors = GremlinTranslationMetrics.of(session).getErrors();
    var start = query.asAdmin().getStartStep();
    try {
      strategy.apply(query.asAdmin());
    } finally {
      metadataField.set(db, metadata);
    }
    verify(owned.get()).close();
    assertThat(query.asAdmin().getStartStep()).isSameAs(start);
    assertThat(GremlinTranslationMetrics.of(session).getErrors()).isEqualTo(errors + 1);
  }

  @Test
  public void superclassChangeAfterOwnedPlanBuildClosesItAndRetriesLiteral() throws Exception {
    superclassChangeAfterAcquisition(false);
  }

  @Test
  public void superclassChangeAfterSharedPlanHitLeavesItOpenAndRetriesLiteral() throws Exception {
    superclassChangeAfterAcquisition(true);
  }

  private void superclassChangeAfterAcquisition(boolean shared) throws Exception {
    var ids = createParentAndChildMembers();
    var acquired = new AtomicReference<InternalExecutionPlan>();
    var cache = cache();
    if (shared) {
      var warm = typedPage(ids);
      var template = spy(prepareList(warm, false, ids));
      assertThat(rows(warm)).containsExactly(ids);
      graph.tx().commit();
      var publisher = mock(InternalExecutionPlan.class);
      when(publisher.canBeCached()).thenReturn(true);
      when(publisher.copy(any())).thenReturn(template);
      cache.beforeUncachedPlanning = (inputs, ctx) -> {
        throw new AssertionError("expected a physical hit");
      };
      var warmStrategy = new GremlinToMatchStrategy(listWalker(false), (db, translation, scope) -> {
        var key = GremlinPlanFingerprint.fingerprint(translation.inputs(), translation.shaping());
        cache.putInternal(key, publisher, db, scope);
        clearInvocations(template);
        var entry = GremlinToMatchStrategy.buildPlanEntry(db, translation, scope);
        assertThat(entry.value).isSameAs(template);
        assertThat(entry.sharedPlanTemplate).isTrue();
        acquired.set(entry.value);
        cache.beforeUncachedPlanning = null;
        detachSubclass(db);
        return entry;
      });
      var query = typedPage(ids);
      query.asAdmin().getStrategies().addStrategies(warmStrategy);
      try {
        assertRetryAfterAcquisition(query, acquired, true, ids);
      } finally {
        cache.beforeUncachedPlanning = null;
      }
    } else {
      var strategy = new GremlinToMatchStrategy(listWalker(false), (db, translation, scope) -> {
        var ownedScope = new GremlinToMatchStrategy.CacheScope(scope.generation, false, db);
        var entry = GremlinToMatchStrategy.buildPlanEntry(db, translation, ownedScope);
        assertThat(entry.sharedPlanTemplate).isFalse();
        var owned = spy(entry.value);
        acquired.set(owned);
        detachSubclass(db);
        return GremlinPlanCache.Entry.owned(owned, scope.generation);
      });
      var query = typedPage(ids);
      query.asAdmin().getStrategies().addStrategies(strategy);
      assertRetryAfterAcquisition(query, acquired, false, ids);
    }
  }

  private void assertRetryAfterAcquisition(GraphTraversal<Vertex, Vertex> query,
      AtomicReference<InternalExecutionPlan> acquired, boolean shared, Object[] ids) {
    long hits = cache().getHits();
    assertThat(prepareLiteral(query).prettyPrint(0, 2)).contains("FETCH FROM RIDs");
    assertThat(cache().getHits()).isEqualTo(hits + (shared ? 1 : 0));
    assertThat(acquired.get()).isNotNull();
    if (shared) {
      verify(acquired.get(), never()).close();
    } else {
      verify(acquired.get()).close();
    }
    var actual = rows(query);
    assertThat(actual).containsExactly(ids[1]);
    assertFreshLiteralRows(actual, ids);
  }

  private Object[] createParentAndChildMembers() {
    session.createVertexClass("Page");
    session.createClass("SubPage", "Page");
    var child = add("SubPage", "a");
    var parent = add("Page", "b");
    graph.tx().commit();
    return new Object[] {child, parent};
  }

  private void detachSubclass(DatabaseSessionEmbedded reading) {
    try (var writer = openDatabase()) {
      writer.execute("ALTER CLASS SubPage SUPERCLASSES V").close();
    } finally {
      reading.activateOnCurrentThread();
    }
  }

  private void assertFreshLiteralRows(List<Object> expected, Object... ids) {
    graph.tx().commit();
    cache().setRuntimeRidStartEnabled(false);
    var control = typedPage(ids);
    assertThat(prepareLiteral(control).prettyPrint(0, 2)).contains("FETCH FROM RIDs");
    assertThat(rows(control)).isEqualTo(expected);
  }

  @Test
  public void invalidSortNameDoesNotHitThePlanForTwoSortItems() throws Exception {
    var a = add("Page", "a");
    var b = add("Page", "b");
    graph.tx().commit();
    var normal = collisionPage(true, "name", a, b);
    prepareList(normal, false, a, b);
    assertThat(rows(normal)).containsExactly(a);

    var selector = "name ASC NULLS LAST, $g2m_v0.@rid";
    long hits = cache().getHits();
    var alternate = collisionPage(false, selector, a, b);
    alternate.asAdmin().applyStrategies();
    assertThat(cache().getHits()).as("invalid sort name must not hit").isEqualTo(hits);
    assertThat(alternate.asAdmin().getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
    var boundary = (YTDBMatchPlanStep<?, ?>) alternate.asAdmin().getStartStep();
    assertThat(boundary.getPlan().prettyPrint(0, 2)).contains("FETCH FROM RIDs")
        .doesNotContain("FETCH FROM RID LIST PARAMETER");
    var error = catchThrowable(() -> rows(alternate));
    cache().setRuntimeRidStartEnabled(false);
    var literal = collisionPage(false, selector, a, b);
    prepareLiteral(literal);
    var expected = catchThrowable(() -> rows(literal));
    assertThat(expected).isExactlyInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Invalid property name");
    assertThat(error).isExactlyInstanceOf(expected.getClass()).hasMessage(expected.getMessage());
  }

  private GraphTraversal<Vertex, Vertex> collisionPage(boolean tie, String key, Object... ids) {
    var source = graph.traversal()
        .with(YTDBQueryConfigParam.orderByNullsPlacementAsc.name(), "LAST")
        .with(YTDBQueryConfigParam.orderIncludesMissingKey.name(), true);
    if (!tie) {
      source = source.withoutStrategies(YTDBOrderRidTieBreakStrategy.class);
    }
    var start = source.V(ids);
    var admin = start.asAdmin();
    admin.setStrategies(admin.getStrategies().clone().addStrategies(new DnqOrder()));
    return start.order().by(key, Order.asc).limit(1);
  }

  @Test
  public void committedRenameBeforeFirstPullMatchesLiteralOnMissAndPhysicalHit() throws Exception {
    var expected = renameBeforePull("Literal", false, false);
    assertThat(renameBeforePull("Cold", true, false)).isEqualTo(expected);
    assertThat(renameBeforePull("Warm", true, true)).isEqualTo(expected);
  }

  private List<String> renameBeforePull(String label, boolean runtime, boolean hit)
      throws Exception {
    var b = add(label, "b");
    var a = add(label, "a");
    graph.tx().commit();
    cache().setRuntimeRidStartEnabled(runtime);
    if (hit) {
      var warm = page(graph, label, Order.asc, 2, OrderByNullsPlacement.LAST, a, b);
      prepareList(warm, false, a, b);
      assertThat(rows(warm)).containsExactly(a, b);
      graph.tx().commit();
    }
    var query = page(graph, label, Order.asc, 2, OrderByNullsPlacement.LAST, b, a);
    if (runtime) {
      prepareList(query, hit, b, a);
    } else {
      assertThat(prepareLiteral(query).prettyPrint(0, 2)).contains("FETCH FROM RIDs");
    }
    var reading = ((YTDBTransaction) graph.tx()).getDatabaseSession();
    try (var writer = openDatabase()) {
      writer.execute("ALTER CLASS " + label + " NAME " + label + "Renamed").close();
    } finally {
      reading.activateOnCurrentThread();
    }
    assertThat(reading.getMetadata().getImmutableSchemaSnapshot().getClassInternal(label))
        .as("old name is gone before first pull").isNull();
    var result = query.toList().stream().map(v -> (String) v.value("name")).toList();
    graph.tx().commit();
    assertThat(result).containsExactly("a", "b");
    return result;
  }

  @Test
  public void mixedCollationsAndLiveChangesKeepLiteralOrderAndSkipDeletedRows() throws Exception {
    session.createVertexClass("Exact").createProperty("name", PropertyType.STRING);
    session.createVertexClass("Folded").createProperty("name", PropertyType.STRING)
        .setCollate("ci");
    var a = add("Exact", "a");
    var b = add("Folded", "z");
    var c = add("Exact", "c");
    graph.tx().commit();
    // Editing to "B" tests live values and distinguishes default order from folded order.
    graph.traversal().V(b).property("name", "B").iterate();
    graph.traversal().V(c).drop().iterate();
    cache().setRuntimeRidStartEnabled(false);
    var literal = page(graph, null, Order.asc, 3, OrderByNullsPlacement.LAST, c, a, b);
    assertThat(prepareLiteral(literal).prettyPrint(0, 2)).contains("FETCH FROM RIDs");
    var expected = rows(literal);
    assertThat(expected).containsExactly(b, a);
    cache().setRuntimeRidStartEnabled(true);
    var cold = page(graph, null, Order.asc, 3, OrderByNullsPlacement.LAST, c, a, b);
    var warm = page(graph, null, Order.asc, 3, OrderByNullsPlacement.LAST, b, c, a);
    var template = prepareList(cold, false, c, a, b);
    assertThat(prepareList(warm, true, b, c, a)).isSameAs(template);
    assertThat(rows(cold)).as("deleted member does not truncate the list").isEqualTo(expected);
    assertThat(rows(warm)).as("warm list sees the live transaction values").isEqualTo(expected);
  }

  @Test
  public void sharedListUsesReaderAccessAndSortValuesRegardlessOfWarmupOrder() throws Exception {
    for (var denied : List.of("Class", "Collection", "Record", "Property")) {
      var label = "Page" + denied;
      session.createVertexClass(label);
      var a = add(label, "a");
      var b = add(label, "b");
      graph.tx().commit();
      session.begin();
      var security = session.getSharedContext().getSecurity();
      var readerRole = security.getRole(session, "reader");
      var collection = ((RID) a).getCollectionId();
      switch (denied) {
        case "Class" -> readerRole.revoke(session, Rule.ResourceGeneric.CLASS,
            label, Role.PERMISSION_READ);
        case "Collection" -> readerRole.revoke(session, Rule.ResourceGeneric.COLLECTION,
            session.getCollectionNameById(collection), Role.PERMISSION_READ);
        default -> {
          var policy = security.createSecurityPolicy(session, label + "Policy");
          policy.setActive(true);
          policy.setReadRule("name = 'b'");
          security.saveSecurityPolicy(session, policy);
          security.setSecurityPolicy(session, readerRole,
              "database.class." + label + (denied.equals("Property") ? ".name" : ""), policy);
        }
      }
      readerRole.save(session);
      session.commit();
      var config = getBaseConfiguration();
      config.setProperty(YTDBGraphFactory.CONFIG_USER_NAME, readerUser);
      config.setProperty(YTDBGraphFactory.CONFIG_USER_PWD, readerPassword);
      config.setProperty(YTDBGraphFactory.CONFIG_CREATE_IF_NOT_EXISTS, false);
      try (var reader = (YTDBGraph) GraphFactory.open(config)) {
        cache().setRuntimeRidStartEnabled(false);
        var literal = page(reader, label, Order.asc, 2, OrderByNullsPlacement.LAST, a, b);
        assertThat(prepareLiteral(literal).prettyPrint(0, 2)).contains("FETCH FROM RIDs");
        List<Object> expected = null;
        Throwable error = null;
        if (denied.equals("Collection")) {
          error = catchThrowable(() -> rows(literal));
          assertThat(error).isInstanceOf(SecurityAccessException.class);
        } else {
          expected = rows(literal);
          assertThat(expected).containsExactlyElementsOf(switch (denied) {
            case "Class" -> List.of();
            case "Record" -> List.of(b);
            default -> List.of(b, a);
          });
        }
        reader.tx().rollback();
        cache().setRuntimeRidStartEnabled(true);
        for (boolean adminFirst : List.of(false, true)) {
          cache().invalidate();
          var admin = page(graph, label, Order.asc, 2, OrderByNullsPlacement.LAST, b, a);
          if (adminFirst) {
            prepareList(admin, false, b, a);
            assertThat(rows(admin)).containsExactly(a, b);
            graph.tx().commit();
          }
          var restricted = page(reader, label, Order.asc, 2, OrderByNullsPlacement.LAST, a, b);
          prepareList(restricted, adminFirst, a, b);
          if (error == null) {
            assertThat(rows(restricted)).isEqualTo(expected);
          } else {
            assertThat(catchThrowable(() -> rows(restricted)))
                .isExactlyInstanceOf(error.getClass()).hasMessage(error.getMessage());
          }
          reader.tx().rollback();
          if (!adminFirst) {
            prepareList(admin, true, b, a);
            assertThat(rows(admin)).containsExactly(a, b);
            graph.tx().commit();
            var readerHit = page(reader, label, Order.asc, 2, OrderByNullsPlacement.LAST, a, b);
            prepareList(readerHit, true, a, b);
            if (error == null) {
              assertThat(rows(readerHit)).as("reader-first warm result").isEqualTo(expected);
            } else {
              assertThat(catchThrowable(() -> rows(readerHit)))
                  .as("reader-first warm error")
                  .isExactlyInstanceOf(error.getClass()).hasMessage(error.getMessage());
            }
            reader.tx().rollback();
          }
        }
      } finally {
        session.activateOnCurrentThread();
      }
    }
  }
}
