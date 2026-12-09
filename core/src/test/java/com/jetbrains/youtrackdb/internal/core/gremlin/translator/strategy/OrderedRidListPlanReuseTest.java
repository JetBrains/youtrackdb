package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.cache.Cache;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.api.config.OrderByNullsPlacement;
import com.jetbrains.youtrackdb.api.gremlin.tokens.YTDBQueryConfigParam;
import com.jetbrains.youtrackdb.internal.SequentialTest;
import com.jetbrains.youtrackdb.internal.core.db.AbstractMetadataUpdateCache;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.SessionPoolImpl;
import com.jetbrains.youtrackdb.internal.core.db.SharedContext;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.exception.SecurityAccessException;
import com.jetbrains.youtrackdb.internal.core.gremlin.GraphBaseTest;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraph;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraphFactory;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBTransaction;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.AbstractMatchPlanStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.BoundaryOutputType;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.ResultShaping;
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
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.PlainPlanDecision;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.RuntimeRidStartStep;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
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

  private enum Route {
    MISS, PLAN_HIT, TRANSLATION_HIT
  }

  private final class Probe implements GremlinToMatchStrategy.TraversalTranslator {
    final GremlinToMatchStrategy strategy;
    int walks;
    int acquisitions;
    int plans;
    boolean declineList;
    GremlinPlanCache.Entry<InternalExecutionPlan> acquired;
    String fingerprint;
    GremlinShapeKey key;
    final List<String> reports = new ArrayList<>();

    Probe(boolean translations) {
      strategy = new GremlinToMatchStrategy(this, (db, translation, scope) -> {
        acquisitions++;
        fingerprint = GremlinPlanFingerprint.fingerprint(translation.inputs(),
            translation.shaping());
        acquired = GremlinToMatchStrategy.buildPlanEntry(db, translation, scope);
        return acquired;
      }, translations, reason -> {
        reports.add(reason);
        GremlinToMatchStrategy.assertAgreement(reason, false);
      });
    }

    void prepare(GraphTraversal<Vertex, Vertex> query) {
      duringPreparation(query, () -> {
        query.asAdmin().applyStrategies();
        return null;
      });
    }

    <T> T duringPreparation(GraphTraversal<?, ?> query, Supplier<T> operation) {
      query.asAdmin().getStrategies().addStrategies(strategy);
      var cache = cache();
      var previous = cache.beforeUncachedPlanning;
      cache.beforeUncachedPlanning = (inputs, ctx) -> {
        plans++;
        if (previous != null) {
          previous.accept(inputs, ctx);
        }
      };
      try {
        return operation.get();
      } finally {
        cache.beforeUncachedPlanning = previous;
      }
    }

    @Override
    public GremlinToMatchTranslator.TranslationResult translate(Traversal.Admin<?, ?> traversal) {
      throw new AssertionError("expected resolved translation settings");
    }

    @Override
    public GremlinToMatchTranslator.TranslationResult translate(Traversal.Admin<?, ?> traversal,
        Boolean missing, ResolvedOrderByNullsPlacement nulls, Boolean polymorphic,
        RuntimeRidStartEligibility.EligibleStart start) {
      walks++;
      return GremlinToMatchTranslator.translate(traversal, missing, nulls, polymorphic, start);
    }

    @Override
    public GremlinToMatchTranslator.TranslationResult translate(Traversal.Admin<?, ?> traversal,
        Boolean missing, ResolvedOrderByNullsPlacement nulls, Boolean polymorphic,
        TranslationEnvironment environment, RuntimeRidStartEligibility.EligibleStart start) {
      walks++;
      return declineList && start != null && start.list() != null ? null
          : GremlinStepWalker.production().walk(traversal, GremlinStepWalker.NO_CHILD_SCOPE,
              missing, nulls, polymorphic, true, start, environment);
    }

    void observeKey() {
      strategy.extractionObserver = extraction -> key = extraction.key();
    }

    void assertRoute(Route route, InternalExecutionPlan plan) {
      int expectedWalks = route == Route.TRANSLATION_HIT ? 0 : 1;
      assertThat(walks).as("walker calls").isEqualTo(expectedWalks);
      assertThat(acquisitions).as("plan acquisitions").isEqualTo(expectedWalks);
      assertThat(plans).as("uncached planner calls").isEqualTo(route == Route.MISS ? 1 : 0);
      if (acquired != null) {
        assertThat(acquired.value).as("boundary uses the acquired plan").isSameAs(plan);
      }
    }
  }

  private InternalExecutionPlan prepareList(GraphTraversal<Vertex, Vertex> query, boolean hit,
      Object... ids) throws ReflectiveOperationException {
    return prepareList(query, hit ? Route.TRANSLATION_HIT : Route.MISS, ids);
  }

  private InternalExecutionPlan prepareList(GraphTraversal<Vertex, Vertex> query, Route route,
      Object... ids) throws ReflectiveOperationException {
    return prepareList(query, route, new Probe(route != Route.PLAN_HIT), ids);
  }

  private InternalExecutionPlan prepareList(GraphTraversal<Vertex, Vertex> query, Route route,
      Probe probe, Object... ids) throws ReflectiveOperationException {
    var admin = query.asAdmin();
    var provider = admin.getStrategies().getStrategy(DnqOrder.class).orElseThrow();
    int previousBoundaries = provider.boundaries;
    probe.prepare(query);
    assertThat(admin.getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
    assertThat(provider.boundaries).as("provider strategy ran after translation")
        .isEqualTo(previousBoundaries + 1);
    var plan = assertListBoundary(admin, ids);
    probe.assertRoute(route, plan);
    return plan;
  }

  private static InternalExecutionPlan assertListBoundary(Traversal.Admin<?, ?> admin,
      Object... ids) throws ReflectiveOperationException {
    assertThat(admin.getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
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
      var resident = checkedPage(null, Route.MISS, true, b, a);
      assertThat(checkedPage(null, Route.PLAN_HIT, true, a, b)).isSameAs(resident);
      var firstPrivate = checkedPage(null, Route.MISS, false, c, b, a);
      assertThat(checkedPage(null, Route.MISS, false, b, a, c)).isNotSameAs(firstPrivate);
      assertThat(small.size()).as("only the two-member list is resident").isEqualTo(1);

      var ordinary = checkedPage("Page", Route.MISS, true);
      assertThat(checkedPage("Page", Route.PLAN_HIT, true)).isSameAs(ordinary);
      assertThat(small.listCount(false)).isEqualTo(1);
      small.invalidate();
      var admitted = checkedPage(null, Route.MISS, true, c, b, a);
      assertThat(checkedPage(null, Route.PLAN_HIT, true, b, a, c)).isSameAs(admitted);

      var zeroShare = new GremlinPlanCache(9);
      field.set(context, zeroShare);
      var zeroPrivate = checkedPage(null, Route.MISS, false, b, a);
      assertThat(checkedPage(null, Route.MISS, false, a, b)).isNotSameAs(zeroPrivate);
      assertThat(zeroShare.size()).isZero();
      assertThat(zeroShare.listCount(false)).isZero();
    } finally {
      field.set(context, original);
    }
  }

  private InternalExecutionPlan checkedPage(String label, Route route, boolean shared,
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
    var probe = new Probe(false);
    if (ids.length == 0) {
      GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.set(true);
    }
    try {
      InternalExecutionPlan plan;
      if (ids.length == 0) {
        probe.prepare(query);
        assertThat(query.asAdmin().getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
        plan = ((YTDBMatchPlanStep<?, ?>) query.asAdmin().getStartStep()).getPlan();
        assertThat(plan.prettyPrint(0, 2)).doesNotContain("FETCH FROM RID LIST PARAMETER");
      } else {
        plan = prepareList(query, route, probe, ids);
      }
      probe.assertRoute(route, plan);
      assertThat(probe.acquired.sharedPlanTemplate).as("boundary plan is shared").isEqualTo(shared);
      assertThat(cache.peekStored(probe.fingerprint)).isSameAs(shared ? plan : null);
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
    assertOverlappingListPages(true);
  }

  @Test
  public void physicalListHitRebindsWhileTheColdBoundaryIsStillUnread() throws Exception {
    assertOverlappingListPages(false);
  }

  private void assertOverlappingListPages(boolean translations) throws Exception {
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
    var seed = page(graph, "Page", Order.asc, 3, OrderByNullsPlacement.LAST, c, b, a);
    var template = prepareList(seed, Route.MISS, new Probe(translations), c, b, a);
    var left = seed;
    if (translations) {
      assertThat(rows(seed)).isEqualTo(expectedLeft);
      left = page(graph, "Page", Order.asc, 3, OrderByNullsPlacement.LAST, c, b, a);
      assertThat(prepareList(left, Route.TRANSLATION_HIT, c, b, a)).isSameAs(template);
    }
    var right = page(graph, "Page", Order.asc, 3, OrderByNullsPlacement.LAST, a, c, d);
    var rightRoute = translations ? Route.TRANSLATION_HIT : Route.PLAN_HIT;
    assertThat(prepareList(right, rightRoute, a, c, d)).isSameAs(template);
    assertThat(left.next().id()).isEqualTo(expectedLeft.getFirst());
    assertThat(right.next().id()).isEqualTo(expectedRight.getFirst());
    assertThat(rows(left)).isEqualTo(expectedLeft.subList(1, 3));
    assertThat(rows(right)).isEqualTo(expectedRight.subList(1, 3));
  }

  @Test
  public void interleavedHitsInTwoSessionsUseTheirOwnDescendingPages() throws Exception {
    var a = add("Page", "a");
    var b = add("Page", "tie");
    var c = add("Page", "tie");
    var d = add("Page", null);
    graph.tx().commit();
    var leftIds = new Object[] {b, a, c};
    var rightIds = new Object[] {d, a, b};
    var cache = cache();
    cache.setRuntimeRidStartEnabled(false);
    var leftControl = page(graph, "Page", Order.desc, 3, OrderByNullsPlacement.LAST, leftIds);
    var rightControl = page(graph, "Page", Order.desc, 3, OrderByNullsPlacement.LAST, rightIds);
    prepareLiteral(leftControl);
    prepareLiteral(rightControl);
    var leftExpected = rows(leftControl);
    var rightExpected = rows(rightControl);
    assertThat(leftExpected).containsExactlyInAnyOrder(b, c, a);
    assertThat(rightExpected).containsExactly(b, a, d);
    cache.setRuntimeRidStartEnabled(true);

    var warm = page(graph, "Page", Order.desc, 3, OrderByNullsPlacement.LAST, rightIds);
    var plan = prepareList(warm, false, rightIds);
    assertThat(rows(warm)).isEqualTo(rightExpected);
    var left = page(graph, "Page", Order.desc, 3, OrderByNullsPlacement.LAST, leftIds);
    assertThat(prepareList(left, true, leftIds)).isSameAs(plan);
    var leftDb = ((YTDBTransaction) graph.tx()).getDatabaseSession();
    assertThat(left.next().id()).isEqualTo(leftExpected.getFirst());
    try (var other = new SessionPoolImpl(youTrackDB, databaseName, adminUser, adminPassword)
        .asGraph()) {
      var right = page(other, "Page", Order.desc, 3, OrderByNullsPlacement.LAST, rightIds);
      assertThat(prepareList(right, true, rightIds)).isSameAs(plan);
      var rightDb = ((YTDBTransaction) other.tx()).getDatabaseSession();
      assertThat(rightDb).isNotSameAs(leftDb);
      assertThat(right.next().id()).isEqualTo(rightExpected.getFirst());
      leftDb.activateOnCurrentThread();
      assertThat(rows(left)).isEqualTo(leftExpected.subList(1, 3));
      rightDb.activateOnCurrentThread();
      assertThat(rows(right)).isEqualTo(rightExpected.subList(1, 3));
      other.tx().commit();
    } finally {
      leftDb.activateOnCurrentThread();
    }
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
      var plan = prepareList(query, Route.MISS, new Probe(false), ids);
      var hit = page(graph, null, direction, limit, placement, ids);
      assertThat(prepareList(hit, Route.PLAN_HIT, ids)).isSameAs(plan);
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
    // Observe the literal key without publishing a decline before the later duplicate walk.
    var rejectedProbe = new Probe(false);
    rejectedProbe.observeKey();
    rejectedProbe.prepare(duplicate);
    assertThat(duplicate.asAdmin().getStartStep()).isInstanceOf(GraphStep.class);
    var nativeDuplicate =
        configuredPage(graph, true, "Page", Order.asc, 2, OrderByNullsPlacement.LAST, a, a);
    assertThat(rows(nativeDuplicate)).containsExactly(a, a);
    assertThat(rows(duplicate)).isEqualTo(rows(configuredPage(graph, true, "Page", Order.asc, 2,
        OrderByNullsPlacement.LAST, a, a)));
    assertThat(cache().getHits()).isEqualTo(hits);
    var first = page(graph, "Page", Order.asc, 2, OrderByNullsPlacement.LAST, b, a);
    var cold = new Probe(true);
    cold.observeKey();
    var template = prepareList(first, Route.MISS, cold, b, a);
    assertThat(rows(first)).containsExactly(a, b);
    var edge = graph.traversal().V(a).next()
        .addEdge("Rel", graph.traversal().V(b).next()).id();
    graph.tx().commit();
    // Warm again after the schema change that created the edge class.
    var rewarmed = typedPage(b, a);
    template = prepareList(rewarmed, false, b, a);
    assertThat(rows(rewarmed)).containsExactly(a, b);
    for (var invalid : List.of(other, edge)) {
      var expected = literalRows("Page", a, invalid);
      var bad = new Probe(true);
      bad.observeKey();
      var query = typedPage(a, invalid);
      bad.prepare(query);
      assertThat(bad.key).isNotEqualTo(cold.key);
      assertThat(query.asAdmin().getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
      var literal = ((YTDBMatchPlanStep<?, ?>) query.asAdmin().getStartStep()).getPlan();
      bad.assertRoute(Route.MISS, literal);
      assertThat(literal).isNotSameAs(template);
      assertThat(literal.prettyPrint(0, 2)).contains("FETCH FROM RIDs");
      assertThat(rows(query)).isEqualTo(expected);
    }
    assertThat(cache().containsTranslation(rejectedProbe.key)).isFalse();
    var laterDuplicate = typedPage(a, a);
    var duplicateProbe = new Probe(true);
    duplicateProbe.observeKey();
    duplicateProbe.prepare(laterDuplicate);
    assertThat(duplicateProbe.key).isEqualTo(rejectedProbe.key);
    assertThat(duplicateProbe.walks).as("uncached duplicate walks before declining").isOne();
    assertThat(duplicateProbe.acquisitions).isZero();
    assertThat(duplicateProbe.plans).isZero();
    assertThat(laterDuplicate.asAdmin().getStartStep()).isInstanceOf(GraphStep.class);
    assertThat(rows(laterDuplicate)).containsExactly(a, a);
    var second = typedPage(a, b);
    var warm = new Probe(true);
    warm.observeKey();
    assertThat(prepareList(second, Route.TRANSLATION_HIT, warm, a, b)).isSameAs(template);
    assertThat(warm.key).isEqualTo(cold.key).isNotEqualTo(rejectedProbe.key);
    assertThat(GremlinPlanCache.getTranslation(rejectedProbe.key, session))
        .isInstanceOf(GremlinTranslationTemplate.Decline.class);
    assertThat(GremlinPlanCache.getTranslation(cold.key, session))
        .as("only a positive translation is resident under the admitted key")
        .isInstanceOf(GremlinTranslationTemplate.Translate.class);
    assertThat(rows(second)).containsExactly(a, b);
  }

  @Test
  public void aDeclinedListWalkDoesNotPublishOrReuseADecline() throws Exception {
    var a = add("Page", "a");
    var b = add("Page", "b");
    graph.tx().commit();
    var decline = new Probe(true);
    decline.declineList = true;
    decline.observeKey();
    var query = typedPage(b, a);
    decline.prepare(query);
    assertThat(decline.walks).isOne();
    assertThat(decline.acquisitions).isZero();
    assertThat(decline.plans).isZero();
    assertThat(query.asAdmin().getStartStep()).isInstanceOf(GraphStep.class);
    assertThat(cache().containsTranslation(decline.key)).isFalse();
    var expected = literalRows("Page", b, a);
    assertThat(rows(query)).isEqualTo(expected);

    // A defensive read must not honor even an artificially seeded decline under the list key.
    var db = ((YTDBTransaction) graph.tx()).getDatabaseSession();
    cache().putTranslationInternal(decline.key, GremlinTranslationTemplate.DECLINE, db,
        new GremlinToMatchStrategy.CacheScope(cache().getGeneration(), true, db));
    var cold = typedPage(a, b);
    var plan = prepareList(cold, false, a, b);
    assertThat(rows(cold)).isEqualTo(expected);
    var hit = typedPage(b, a);
    assertThat(prepareList(hit, true, b, a)).isSameAs(plan);
    assertThat(rows(hit)).isEqualTo(expected);
  }

  private enum ListHitFault {
    STALE_LOOKUP, STALE_REBUILD, DESCRIPTOR, TEMPLATE_SLOT, BINDING_COUNT, LAYOUT, BULKING, NEGATIVE_SLOT, OWNER, BINDING_IDENTITY
  }

  @Test
  public void staleListLookupDoesNotReportEvenWithAConflictingDescriptor() throws Exception {
    guardListHit(ListHitFault.STALE_LOOKUP);
  }

  @Test
  public void listScopeBecomesStaleDuringShapingRebuildAndFallsThroughWithoutReporting()
      throws Exception {
    guardListHit(ListHitFault.STALE_REBUILD);
  }

  @Test
  public void currentListLookupWithWrongDescriptorRetriesLiteralWithoutClosingTemplate()
      throws Exception {
    guardListHit(ListHitFault.DESCRIPTOR);
  }

  @Test
  public void currentListLookupWithWrongTemplateSlotRetriesLiteral() throws Exception {
    guardListHit(ListHitFault.TEMPLATE_SLOT);
  }

  @Test
  public void currentListLookupWithWrongBindingCountRetriesLiteral() throws Exception {
    guardListHit(ListHitFault.BINDING_COUNT);
  }

  @Test
  public void currentListLookupWithWrongContributionLayoutRetriesLiteral() throws Exception {
    guardListHit(ListHitFault.LAYOUT);
  }

  @Test
  public void currentListLookupWithWrongBulkingCapacityRetriesLiteral() throws Exception {
    guardListHit(ListHitFault.BULKING);
  }

  @Test
  public void currentListLookupWithNegativeSlotRetriesLiteralBeforeConstructingDescriptor()
      throws Exception {
    guardListHit(ListHitFault.NEGATIVE_SLOT);
  }

  @Test
  public void currentListLookupWithWrongOwnerRetriesLiteral() throws Exception {
    guardListHit(ListHitFault.OWNER);
  }

  @Test
  public void currentListLookupWithDifferentBindingObjectRetriesLiteral() throws Exception {
    guardListHit(ListHitFault.BINDING_IDENTITY);
  }

  private static void setEncoderField(GremlinShapeEncoder encoder, String name, Object value) {
    try {
      var field = GremlinShapeEncoder.class.getDeclaredField(name);
      field.setAccessible(true);
      field.set(encoder, value);
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
  }

  private void guardListHit(ListHitFault fault) throws Exception {
    var a = add("Page", "a");
    var b = add("Page", "b");
    graph.tx().commit();
    var expected = literalRows("Page", a, b);
    var cache = cache();
    var warm = new Probe(true);
    warm.observeKey();
    var cold = typedPage(b, a);
    var shared = spy(prepareList(cold, Route.MISS, warm, b, a));
    assertThat(rows(cold)).isEqualTo(expected);
    var db = ((YTDBTransaction) graph.tx()).getDatabaseSession();
    var scope = new GremlinToMatchStrategy.CacheScope(cache.getGeneration(), true, db);
    var stored =
        (GremlinTranslationTemplate.Translate) cache.getTranslationInternal(warm.key, db, scope);
    Runnable advanceView = () -> {
      assertThat(cache.canUse(db, scope)).isTrue();
      db.getSharedContext().getSchema().forceSnapshot();
      assertThat(cache.getGeneration()).isEqualTo(scope.generation);
      assertThat(cache.canUse(db, scope)).isFalse();
    };
    var shaping = stored.shaping();
    var rebuild = new AtomicInteger();
    if (fault == ListHitFault.STALE_REBUILD) {
      shaping = spy(shaping);
      doAnswer(call -> {
        // The list operations are first read during rebuild, after the first view check.
        if (rebuild.compareAndSet(0, 1)) {
          advanceView.run();
        }
        return call.callRealMethod();
      }).when(shaping).listShapingOps();
    } else if (fault == ListHitFault.BULKING) {
      shaping = shaping.withPropertyMapBulkingCapacity(shaping.propertyMapBulkingCapacity() + 1);
    }
    var layout = new ArrayList<>(stored.hasContributions());
    if (fault == ListHitFault.LAYOUT) {
      layout.add(new HasBindingContext.Contribution(
          new HasBindingContext(HasBindingContext.Destination.MATCH_VERTEX, List.of("Page"), true),
          List.of()));
    }
    var descriptor = stored.runtimeRidList();
    if (fault == ListHitFault.DESCRIPTOR || fault == ListHitFault.STALE_LOOKUP) {
      descriptor = RuntimeRidStart.forList(descriptor.alias(), "Wrong", descriptor.parameterSlot(),
          descriptor.listLength());
    }
    int slot = switch (fault) {
      case TEMPLATE_SLOT -> stored.runtimeRidSlot() + 1;
      case NEGATIVE_SLOT -> -1;
      default -> stored.runtimeRidSlot();
    };
    int bindingCount = stored.bindingCount() + (fault == ListHitFault.BINDING_COUNT ? 1 : 0);
    var candidate = new GremlinTranslationTemplate.Translate(shared, stored.boundaryAlias(),
        stored.outputType(), stored.returnClass(), shaping, bindingCount, List.copyOf(layout),
        PlainPlanDecision.rejected(PlainPlanDecision.Reason.PLAIN, null), slot, null, descriptor);
    assertThat(cache.putTranslationInternal(warm.key, candidate, db, scope)).isSameAs(candidate);
    var errors = GremlinTranslationMetrics.of(db).getErrors();
    var hit = new Probe(true);
    var seam = new AtomicInteger();
    hit.strategy.afterListTranslationLookup = () -> {
      seam.incrementAndGet();
      if (fault == ListHitFault.STALE_LOOKUP) {
        advanceView.run();
      } else {
        assertThat(cache.canUse(db, scope)).isTrue();
      }
    };
    // These faults are in invocation-local extraction, not in the cached template.
    hit.strategy.extractionObserver = extraction -> {
      if (fault == ListHitFault.OWNER) {
        assertThat(extraction.runtimeListOwner()).isNotNull();
        extraction.encoder().runtimeListOwner = null;
      } else if (fault == ListHitFault.NEGATIVE_SLOT) {
        assertThat(extraction.runtimeRidSlot()).isEqualTo(stored.runtimeRidSlot());
        // No valid descriptor can carry -1. Ensure the outer slot equality still passes.
        setEncoderField(extraction.encoder(), "runtimeRidSlot", -1);
      } else if (fault == ListHitFault.BINDING_IDENTITY) {
        var bindings = new HashMap<>(extraction.bindings());
        var original = (RuntimeRidListBinding) bindings.get(slot);
        var duplicate = spy(original);
        assertThat(duplicate).isNotSameAs(original);
        bindings.put(slot, duplicate);
        setEncoderField(extraction.encoder(), "frozenBindings", Map.copyOf(bindings));
      }
    };
    var query = typedPage(a, b);
    hit.prepare(query);
    assertThat(seam.get()).isOne();
    assertThat(rebuild.get()).as("view advanced during shaping rebuild")
        .isEqualTo(fault == ListHitFault.STALE_REBUILD ? 1 : 0);
    boolean stale = fault == ListHitFault.STALE_LOOKUP || fault == ListHitFault.STALE_REBUILD;
    assertThat(hit.acquisitions).as("plan acquisitions").isZero();
    assertThat(hit.walks).as("walker calls").isEqualTo(stale ? 2 : 1);
    assertThat(hit.plans).as("uncached planner calls").isOne();
    assertThat(hit.reports).hasSize(stale ? 0 : 1);
    assertThat(GremlinTranslationMetrics.of(db).getErrors()).isEqualTo(errors + (stale ? 0 : 1));
    assertThat(query.asAdmin().getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
    var plan = ((YTDBMatchPlanStep<?, ?>) query.asAdmin().getStartStep()).getPlan();
    assertThat(plan).isNotSameAs(shared);
    assertThat(plan.prettyPrint(0, 2)).contains("FETCH FROM RIDs", a.toString(), b.toString());
    assertThat(rows(query)).isEqualTo(expected);
    verify(shared, never()).close();
  }

  @Test
  public void translationShareRefusalKeepsPlanAndPrivatePlansNeverEnterTranslationMap()
      throws Exception {
    var a = add("Page", "a");
    var b = add("Page", "b");
    var c = add("Page", "c");
    graph.tx().commit();
    var expectedPair = literalRows("Page", b, a);
    var expectedTriple = literalRows("Page", a, b, c);
    var context = session.getSharedContext();
    var field = SharedContext.class.getDeclaredField("gremlinPlanCache");
    field.setAccessible(true);
    var original = cache();
    try {
      for (int size : List.of(10, 9, 0)) {
        var small = new GremlinPlanCache(size);
        field.set(context, small);
        if (size == 10) {
          var db = ((YTDBTransaction) graph.tx()).getDatabaseSession();
          var value = new GremlinTranslationTemplate.Translate(mock(InternalExecutionPlan.class),
              "seed", BoundaryOutputType.ELEMENT, Vertex.class, ResultShaping.NONE, 1, List.of(),
              PlainPlanDecision.rejected(PlainPlanDecision.Reason.INPUT_SHAPE, null),
              0, null, RuntimeRidStart.forList("seed", "Page", 0, 2));
          small.putTranslationInternal("seed", value, db,
              new GremlinToMatchStrategy.CacheScope(small.getGeneration(), true, db));
          assertThat(small.listCount(true)).isOne();
          assertThat(small.listCount(false)).isZero();
        }
        var query = typedPage(b, a);
        var cold = new Probe(true);
        cold.observeKey();
        if (size == 0) {
          cold.prepare(query);
          assertThat(query.asAdmin().getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
          var literal = ((YTDBMatchPlanStep<?, ?>) query.asAdmin().getStartStep()).getPlan();
          cold.assertRoute(Route.MISS, literal);
          assertThat(literal.prettyPrint(0, 2)).contains("FETCH FROM RIDs", a.toString(),
              b.toString());
          assertThat(small.getTranslationHits()).isZero();
          assertThat(small.getTranslationMisses()).isZero();
        } else {
          var plan = prepareList(query, Route.MISS, cold, b, a);
          assertThat(cold.acquired.sharedPlanTemplate).isEqualTo(size == 10);
          assertThat(small.peekStored(cold.fingerprint)).isSameAs(size == 10 ? plan : null);
          assertThat(small.containsTranslation(cold.key)).isFalse();
        }
        assertThat(rows(query)).isEqualTo(expectedPair);

        if (size == 10) {
          var updates = new AtomicInteger();
          small.afterTranslationPublication = updates::incrementAndGet;
          try {
            var retry = typedPage(a, b);
            var hit = new Probe(true);
            hit.observeKey();
            var resident = cold.acquired.value;
            assertThat(prepareList(retry, Route.PLAN_HIT, hit, a, b)).isSameAs(resident);
            assertThat(rows(retry)).isEqualTo(expectedPair);
            assertThat(small.peekStored(cold.fingerprint)).isSameAs(resident);
            assertThat(hit.key).isEqualTo(cold.key);
            assertThat(small.containsTranslation(hit.key)).isFalse();
            assertThat(updates.get()).as("refused translation map updates").isZero();

            var db = ((YTDBTransaction) graph.tx()).getDatabaseSession();
            var scope = new GremlinToMatchStrategy.CacheScope(small.getGeneration(), true, db);
            var seed = (GremlinTranslationTemplate.Translate) small.getTranslationInternal("seed",
                db, scope);
            assertThat(seed).isNotNull();
            var replacement = new GremlinTranslationTemplate.Translate(
                mock(InternalExecutionPlan.class), seed.boundaryAlias(), seed.outputType(),
                seed.returnClass(), seed.shaping(), seed.bindingCount(), seed.hasContributions(),
                seed.decision(), seed.runtimeRidSlot(), seed.fixedEndRequest(),
                seed.runtimeRidList());
            assertThat(small.putTranslationInternal("seed", replacement, db, scope))
                .isSameAs(replacement);
            assertThat(updates.get()).as("resident list replacement updates").isOne();
            assertThat(small.getTranslationInternal("seed", db, scope)).isSameAs(replacement);
            assertThat(small.listCount(true)).isOne();
          } finally {
            small.afterTranslationPublication = null;
          }
          // Independently fill only the plan share. The rejected candidate could fit in the
          // translation map, so this also detects publication of a template with an owned plan.
          small.invalidate();
          var pair = typedPage(b, a);
          var resident = prepareList(pair, Route.MISS, new Probe(false), b, a);
          assertThat(rows(pair)).isEqualTo(expectedPair);
          assertThat(small.listCount(true)).isZero();
          var rejected = new Probe(true);
          rejected.observeKey();
          var longer = typedPage(c, b, a);
          var owned = prepareList(longer, Route.MISS, rejected, c, b, a);
          assertThat(rejected.acquired.sharedPlanTemplate).isFalse();
          assertThat(small.peekStored(rejected.fingerprint)).isNull();
          assertThat(small.containsTranslation(rejected.key)).isFalse();
          assertThat(owned).isNotSameAs(resident);
          assertThat(rows(longer)).isEqualTo(expectedTriple);
        }
      }
    } finally {
      field.set(context, original);
    }
  }

  @Test
  public void listTranslationKeepsItsPlanAfterOnlyThePhysicalEntryIsEvicted() throws Exception {
    var a = add("Page", "a");
    var b = add("Page", "b");
    var c = add("Page", "c");
    graph.tx().commit();
    var expected = literalRows("Page", c, a);
    assertThat(expected).containsExactly(a, c);

    var cache = cache();
    var warm = new Probe(true);
    warm.observeKey();
    var cold = typedPage(b, a);
    var shared = prepareList(cold, Route.MISS, warm, b, a);
    assertThat(cache.peekStored(warm.fingerprint)).isSameAs(shared);
    assertThat(rows(cold)).containsExactly(a, b);
    var db = ((YTDBTransaction) graph.tx()).getDatabaseSession();
    var scope = new GremlinToMatchStrategy.CacheScope(cache.getGeneration(), true, db);
    var template = cache.getTranslationInternal(warm.key, db, scope);
    assertThat(template).isInstanceOf(GremlinTranslationTemplate.Translate.class);

    // Remove just the physical entry without advancing either the generation or view.
    var physicalMap = AbstractMetadataUpdateCache.class.getDeclaredField("cache");
    physicalMap.setAccessible(true);
    ((Cache<?, ?>) physicalMap.get(cache)).invalidate(warm.fingerprint);
    assertThat(cache.peekStored(warm.fingerprint)).isNull();
    assertThat(cache.getTranslationInternal(warm.key, db, scope)).isSameAs(template);

    var query = typedPage(c, a);
    assertThat(prepareList(query, Route.TRANSLATION_HIT, c, a)).isSameAs(shared);
    assertThat(rows(query)).isEqualTo(expected);
    assertThat(cache.peekStored(warm.fingerprint)).isNull();
  }

  @Test
  public void adoptedResidentPlanCanPublishAListTranslation() throws Exception {
    var a = add("Page", "a");
    var b = add("Page", "b");
    graph.tx().commit();
    var expected = literalRows("Page", b, a);
    var context = session.getSharedContext();
    var field = SharedContext.class.getDeclaredField("gremlinPlanCache");
    field.setAccessible(true);
    var original = cache();
    var raced = spy(new GremlinPlanCache(10));
    var intervened = new AtomicInteger();
    doAnswer(invocation -> {
      if (intervened.getAndIncrement() == 0) {
        // Model refusal of the caller's write followed by another publisher for the same key.
        raced.putInternal(invocation.getArgument(0), invocation.getArgument(1),
            invocation.getArgument(2), invocation.getArgument(3), true);
        return null;
      }
      return invocation.callRealMethod();
    }).when(raced).putInternal(any(), any(), any(), any(), org.mockito.ArgumentMatchers.eq(true));
    field.set(context, raced);
    try {
      var query = typedPage(b, a);
      var probe = new Probe(true);
      var plan = prepareList(query, Route.MISS, probe, b, a);
      assertThat(intervened.get()).isEqualTo(2);
      assertThat(probe.acquired.sharedPlanTemplate).isTrue();
      assertThat(raced.peekStored(probe.fingerprint)).isSameAs(plan);
      assertThat(rows(query)).isEqualTo(expected);
      var hit = typedPage(a, b);
      assertThat(prepareList(hit, true, a, b)).isSameAs(plan);
      assertThat(rows(hit)).isEqualTo(expected);
    } finally {
      field.set(context, original);
    }
  }

  @Test
  public void olderPinnedViewAndPrivateSchemaCannotReuseOrPublishListTranslations()
      throws Exception {
    var a = add("Page", "a");
    var b = add("Page", "b");
    graph.tx().commit();
    var expected = literalRows("Page", b, a);
    graph.tx().commit();
    try (var other = new SessionPoolImpl(youTrackDB, databaseName, adminUser, adminPassword)
        .asGraph()) {
      other.tx().open();
      var reader = ((YTDBTransaction) other.tx()).getDatabaseSession();
      var metadata = reader.getMetadata();
      metadata.makeThreadLocalSchemaSnapshot();
      try {
        cache().invalidate();
        session.getSharedContext().getSchema().forceSnapshot();
        var first = typedPage(b, a);
        var probe = new Probe(true);
        probe.observeKey();
        var shared = prepareList(first, Route.MISS, probe, b, a);
        assertThat(rows(first)).isEqualTo(expected);
        graph.tx().commit();
        verifyUnsharedPage(other, reader, shared, expected, 2, a, b);
        assertThat(cache().containsTranslation(probe.key)).isTrue();
      } finally {
        reader.activateOnCurrentThread();
        metadata.clearThreadLocalSchemaSnapshot();
      }
      reader.getMetadata().getSchema().createClass("PrivatePage");
      assertThat(reader.getTxSchemaState()).isNotNull();
      var hits = cache().getTranslationHits();
      var misses = cache().getTranslationMisses();
      verifyUnsharedPage(other, reader, null, expected, 1, a, b);
      assertThat(cache().getTranslationHits()).isEqualTo(hits);
      assertThat(cache().getTranslationMisses()).isEqualTo(misses);
      other.tx().rollback();
    } finally {
      session.activateOnCurrentThread();
    }
  }

  private void verifyUnsharedPage(YTDBGraph other, DatabaseSessionEmbedded reader,
      InternalExecutionPlan shared, List<Object> expected, int walks, Object... ids) {
    reader.activateOnCurrentThread();
    var query = page(other, "Page", Order.asc, 2, OrderByNullsPlacement.LAST, ids);
    var cache = cache();
    var publications = new AtomicInteger();
    var hits = cache.getTranslationHits();
    cache.afterPlanPublication = publications::incrementAndGet;
    cache.afterTranslationPublication = publications::incrementAndGet;
    var probe = new Probe(true);
    try {
      probe.prepare(query);
      assertThat(probe.walks).isEqualTo(walks);
      assertThat(probe.acquisitions).isEqualTo(walks == 1 ? 1 : 0);
      assertThat(probe.plans).isOne();
      assertThat(probe.reports).isEmpty();
      assertThat(query.asAdmin().getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
      var plan = ((YTDBMatchPlanStep<?, ?>) query.asAdmin().getStartStep()).getPlan();
      assertThat(plan).isNotSameAs(shared);
      assertThat(plan.prettyPrint(0, 2)).contains("FETCH FROM RIDs", ids[0].toString(),
          ids[1].toString());
      assertThat(rows(query)).isEqualTo(expected);
      assertThat(publications.get()).isZero();
      assertThat(cache.getTranslationHits()).isEqualTo(hits);
    } finally {
      cache.afterPlanPublication = null;
      cache.afterTranslationPublication = null;
    }
  }

  @Test
  public void sharedListTranslationContainsOnlyShapeAndNoInvocationBindings() throws Exception {
    var a = add("Page", "a");
    var b = add("Page", "b");
    graph.tx().commit();
    var expected = literalRows("Page", a, b);
    var probe = new Probe(true);
    probe.observeKey();
    var query = typedPage(b, a);
    var plan = prepareList(query, Route.MISS, probe, b, a);
    assertThat(rows(query)).isEqualTo(expected);
    var db = ((YTDBTransaction) graph.tx()).getDatabaseSession();
    var template =
        (GremlinTranslationTemplate.Translate) GremlinPlanCache.getTranslation(probe.key, db);
    assertThat(template.planTemplate()).isSameAs(plan);
    assertThat(template.runtimeRidList())
        .isEqualTo(RuntimeRidStart.forList(template.boundaryAlias(), "Page", 0, 2));
    assertThat(template.runtimeRidSlot()).isZero();
    assertThat(List.of(template.getClass().getRecordComponents())
        .stream().map(java.lang.reflect.RecordComponent::getName).toList())
        .containsExactly("planTemplate", "boundaryAlias", "outputType", "returnClass", "shaping",
            "bindingCount", "hasContributions", "decision", "runtimeRidSlot", "fixedEndRequest",
            "runtimeRidList");
    assertThat(plan.prettyPrint(0, 2)).doesNotContain(a.toString(), b.toString());
    var parameters = plan.getContext().getInputParameters();
    assertThat(parameters == null || !parameters.containsKey(template.runtimeRidSlot())).isTrue();
    var hit = typedPage(a, b);
    assertThat(prepareList(hit, true, a, b)).isSameAs(plan);
    assertThat(rows(hit)).isEqualTo(expected);
  }

  private List<Object> literalRows(String label, Object... ids) {
    var cache = cache();
    cache.setRuntimeRidStartEnabled(false);
    try {
      var control = page(graph, label, Order.asc, 2, OrderByNullsPlacement.LAST, ids);
      assertThat(prepareLiteral(control).prettyPrint(0, 2)).contains("FETCH FROM RIDs");
      return rows(control);
    } finally {
      cache.setRuntimeRidStartEnabled(true);
    }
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

  private enum LabelMode {
    NONE(null, true, "V"), POLYMORPHIC("Page", true, "Page"), EXACT("Page", false, "Page");

    final String label;
    final boolean polymorphic;
    final String sourceClass;

    LabelMode(String label, boolean polymorphic, String sourceClass) {
      this.label = label;
      this.polymorphic = polymorphic;
      this.sourceClass = sourceClass;
    }

    void assertSource(InternalExecutionPlan plan) throws ReflectiveOperationException {
      assertThat(plan.prettyPrint(0, 2)).contains(" class " + sourceClass + " RID list ?");
      var source = plan.getSteps().stream().filter(RuntimeRidStartStep.class::isInstance)
          .findFirst().orElseThrow();
      var filter = RuntimeRidStartStep.class.getDeclaredField("remainingFilter");
      filter.setAccessible(true);
      // Polymorphic membership is proved at admission. Exact membership still filters rows.
      assertThat(filter.get(source) != null).as("%s retains a class filter", this)
          .isEqualTo(this == EXACT);
    }
  }

  private record PageShape(LabelMode mode, Order direction, int limit,
      OrderByNullsPlacement nulls, List<Object> ids, List<Object> expected) {

    GraphTraversal<Vertex, Vertex> query(OrderedRidListPlanReuseTest test, Object[] writtenIds) {
      return test.configuredPage(test.graph, false, mode.polymorphic, mode.label, direction,
          limit, nulls, writtenIds);
    }
  }

  @Test
  public void listTranslationKeysSeparateLengthLimitDirectionNullPlacementAndLabelMode()
      throws Exception {
    var ids = createParentAndChildMembers();
    var child = ids[0];
    var parent = ids[1];
    var missing = add("Page", null);
    graph.tx().commit();
    var members = List.of(parent, missing, child);
    var last = OrderByNullsPlacement.LAST;
    var poly = LabelMode.POLYMORPHIC;
    var shapes = List.of(
        new PageShape(poly, Order.asc, 2, last, members, List.of(child, parent)),
        new PageShape(poly, Order.asc, 2, last, List.of(missing, child), List.of(child, missing)),
        new PageShape(poly, Order.asc, 1, last, members, List.of(child)),
        new PageShape(poly, Order.desc, 2, last, members, List.of(parent, child)),
        new PageShape(poly, Order.asc, 2, OrderByNullsPlacement.FIRST, members,
            List.of(missing, child)),
        new PageShape(LabelMode.NONE, Order.asc, 2, last, members, List.of(child, parent)),
        new PageShape(LabelMode.EXACT, Order.asc, 2, last, members, List.of(parent, missing)));
    var keys = new HashMap<GremlinShapeKey, PageShape>();
    var plans = new IdentityHashMap<InternalExecutionPlan, PageShape>();
    var residents = new HashMap<PageShape, GremlinTranslationTemplate.Translate>();
    var cache = cache();
    boolean previous = cache.isRuntimeRidStartEnabled();
    try {
      for (var shape : shapes) {
        var written = shape.ids.toArray();
        var cold = shape.query(this, written);
        var probe = observingProbe();
        var plan = prepareList(cold, Route.MISS, probe, written);
        shape.mode.assertSource(plan);
        assertThat(keys.put(probe.key, shape)).as("distinct key for %s", shape).isNull();
        assertThat(plans.put(plan, shape)).as("distinct plan for %s", shape).isNull();
        residents.put(shape, resident(probe, plan));
        assertThat(rows(cold)).isEqualTo(shape.expected);
      }

      // Leave every list shape resident before hitting any. Reverse each written RID order.
      for (var shape : shapes) {
        var written = shape.ids.reversed().toArray();
        var control = shape.query(this, written);
        cache.setRuntimeRidStartEnabled(false);
        assertThat(prepareLiteral(control).prettyPrint(0, 2)).contains("FETCH FROM RIDs");
        var literal = rows(control);
        assertThat(literal).as("literal rows for %s", shape).isEqualTo(shape.expected);

        cache.setRuntimeRidStartEnabled(true);
        var warm = shape.query(this, written);
        var probe = observingProbe();
        var plan = prepareList(warm, Route.TRANSLATION_HIT, probe, written);
        shape.mode.assertSource(plan);
        assertThat(keys.get(probe.key)).isSameAs(shape);
        assertThat(plans.get(plan)).isSameAs(shape);
        assertThat(resident(probe, plan)).isSameAs(residents.get(shape));
        assertThat(rows(warm)).isEqualTo(literal);
      }
    } finally {
      cache.setRuntimeRidStartEnabled(previous);
    }
  }

  private Probe observingProbe() {
    var probe = new Probe(true);
    probe.observeKey();
    return probe;
  }

  private GremlinTranslationTemplate.Translate resident(Probe probe, InternalExecutionPlan plan) {
    assertThat(probe.key).isNotNull();
    var entry = GremlinPlanCache.getTranslation(probe.key, session);
    assertThat(entry).isInstanceOf(GremlinTranslationTemplate.Translate.class);
    var translated = (GremlinTranslationTemplate.Translate) entry;
    assertThat(translated.planTemplate()).isSameAs(plan);
    return translated;
  }

  @Test
  public void literalStartLeavesSeparateScalarAndListTranslationsUntouched() throws Exception {
    var a = add("Page", "a");
    var b = add("Page", "b");
    var c = add("Page", "c");
    graph.traversal().V(a).next().addEdge("Link", graph.traversal().V(b).next());
    graph.traversal().V(c).next().addEdge("Link", graph.traversal().V(a).next());
    graph.tx().commit();
    var cache = cache();
    boolean previous = cache.isRuntimeRidStartEnabled();
    try {
      var scalar = scalarPage(a);
      var scalarProbe = observingProbe();
      var scalarPlan = prepareOtherStart(scalar, scalarProbe, Route.MISS, true, a);
      var scalarEntry = resident(scalarProbe, scalarPlan);
      assertThat(scalarEntry.runtimeRidSlot()).isZero();
      assertThat(scalarEntry.runtimeRidList()).isNull();
      assertThat(rows(scalar)).containsExactly(b);

      var list = typedPage(b, a);
      var listProbe = observingProbe();
      var listPlan = prepareList(list, Route.MISS, listProbe, b, a);
      var listEntry = resident(listProbe, listPlan);
      assertThat(listPlan).isNotSameAs(scalarPlan);
      assertThat(listEntry.runtimeRidList()).isNotNull();
      assertThat(listEntry.runtimeRidList().listLength()).isEqualTo(2);
      LabelMode.POLYMORPHIC.assertSource(listPlan);
      assertThat(rows(list)).containsExactly(a, b);

      cache.setRuntimeRidStartEnabled(false);
      var literal = typedPage(c, a);
      var literalProbe = observingProbe();
      var literalPlan = prepareOtherStart(literal, literalProbe, Route.MISS, false, c, a);
      assertThat(List.of(literalProbe.key, scalarProbe.key, listProbe.key)).doesNotHaveDuplicates();
      assertThat(literalPlan).isNotSameAs(scalarPlan).isNotSameAs(listPlan);
      assertThat(literalProbe.acquired.sharedPlanTemplate).isFalse();
      assertThat(cache.peekStored(literalProbe.fingerprint)).isNull();
      assertThat(cache.containsTranslation(literalProbe.key)).isFalse();
      assertThat(rows(literal)).containsExactly(a, c);

      // The scalar form needs a hop. Also compare it with its own literal shape.
      var scalarControl = scalarPage(c);
      var scalarControlProbe = observingProbe();
      prepareOtherStart(scalarControl, scalarControlProbe, Route.MISS, false, c);
      assertThat(scalarControlProbe.key).isNotEqualTo(scalarProbe.key);
      assertThat(scalarControlProbe.acquired.sharedPlanTemplate).isFalse();
      assertThat(cache.containsTranslation(scalarControlProbe.key)).isFalse();
      var scalarExpected = rows(scalarControl);
      assertThat(scalarExpected).containsExactly(a);
      assertThat(resident(scalarProbe, scalarPlan)).isSameAs(scalarEntry);
      assertThat(resident(listProbe, listPlan)).isSameAs(listEntry);
      assertThat(cache.peekStored(scalarProbe.fingerprint)).isSameAs(scalarPlan);
      assertThat(cache.peekStored(listProbe.fingerprint)).isSameAs(listPlan);

      cache.setRuntimeRidStartEnabled(true);
      var scalarHit = scalarPage(c);
      var scalarHitProbe = observingProbe();
      assertThat(prepareOtherStart(scalarHit, scalarHitProbe, Route.TRANSLATION_HIT, true, c))
          .isSameAs(scalarPlan);
      assertThat(resident(scalarHitProbe, scalarPlan)).isSameAs(scalarEntry);
      assertThat(rows(scalarHit)).isEqualTo(scalarExpected);
      var listHit = typedPage(c, b);
      var listHitProbe = observingProbe();
      assertThat(prepareList(listHit, Route.TRANSLATION_HIT, listHitProbe, c, b))
          .isSameAs(listPlan);
      LabelMode.POLYMORPHIC.assertSource(listPlan);
      assertThat(resident(listHitProbe, listPlan)).isSameAs(listEntry);
      assertThat(rows(listHit)).containsExactly(b, c);
    } finally {
      cache.setRuntimeRidStartEnabled(previous);
    }
  }

  private GraphTraversal<Vertex, Vertex> scalarPage(Object id) {
    return graph.traversal().V(id).hasLabel("Page").out("Link").hasLabel("Page")
        .order().by("name").range(0, 2);
  }

  private InternalExecutionPlan prepareOtherStart(GraphTraversal<Vertex, Vertex> query, Probe probe,
      Route route, boolean scalar, Object... ids) throws ReflectiveOperationException {
    probe.prepare(query);
    var boundary = query.asAdmin().getStartStep();
    assertThat(boundary).isInstanceOf(YTDBMatchPlanStep.class);
    var match = (YTDBMatchPlanStep<?, ?>) boundary;
    var plan = match.getPlan();
    probe.assertRoute(route, plan);
    var printed = plan.prettyPrint(0, 2);
    if (scalar) {
      assertThat(printed).contains("FETCH FROM RID PARAMETER");
      var field = AbstractMatchPlanStep.class.getDeclaredField("inputParameters");
      field.setAccessible(true);
      assertThat(((Map<?, ?>) field.get(boundary)).get(0)).isEqualTo(ids[0]);
    } else {
      assertThat(printed).contains("FETCH FROM RIDs");
      for (var id : ids) {
        assertThat(printed).contains(id.toString());
      }
    }
    return plan;
  }

  @Test
  public void explainRetainsTheListBoundaryAndWarmsOnlyTheTemplate() throws Exception {
    var a = add("Page", "a");
    var b = add("Page", "b");
    graph.tx().commit();
    var expected = literalRows("Page", b, a);
    var cold = typedPage(b, a);
    var coldProbe = observingProbe();
    var coldExplanation = coldProbe.duringPreparation(cold, cold::explain);
    var plan = assertListBoundary(
        coldExplanation.getStrategyTraversals().getLast().getValue1(), b, a);
    coldProbe.assertRoute(Route.MISS, plan);
    var entry = resident(coldProbe, plan);
    assertThat(cold.asAdmin().getStartStep()).isInstanceOf(GraphStep.class);

    var afterExplain = typedPage(a, b);
    assertThat(prepareList(afterExplain, Route.TRANSLATION_HIT, a, b)).isSameAs(plan);
    assertThat(rows(afterExplain)).isEqualTo(expected).containsExactly(a, b);

    var warm = typedPage(b, a);
    var warmProbe = observingProbe();
    var warmExplanation = warmProbe.duringPreparation(warm, warm::explain);
    assertThat(assertListBoundary(warmExplanation.getStrategyTraversals().getLast().getValue1(),
        b, a)).isSameAs(plan);
    warmProbe.assertRoute(Route.TRANSLATION_HIT, plan);
    assertThat(warmProbe.key).isEqualTo(coldProbe.key);
    assertThat(resident(warmProbe, plan)).isSameAs(entry);
    assertThat(warmExplanation.toString()).contains("DnqOrder", "YTDBMatchPlanStep")
        .isEqualTo(coldExplanation.toString());
    assertThat(warm.asAdmin().getStartStep()).isInstanceOf(GraphStep.class);
    assertThat(prepareList(warm, Route.TRANSLATION_HIT, b, a)).isSameAs(plan);
    assertThat(rows(warm)).isEqualTo(expected);
  }

  @Test
  public void bothProfileFormsRemainNativeWithoutReplacingTheWarmListEntries() throws Exception {
    var a = add("Page", "a");
    var b = add("Page", "b");
    graph.tx().commit();
    var expected = literalRows("Page", a, b);
    var cold = typedPage(b, a);
    var coldProbe = observingProbe();
    var plan = prepareList(cold, Route.MISS, coldProbe, b, a);
    var entry = resident(coldProbe, plan);
    assertThat(rows(cold)).isEqualTo(expected);
    var cache = cache();
    var publications = new AtomicInteger();
    var previousTranslation = cache.afterTranslationPublication;
    var previousPlan = cache.afterPlanPublication;
    cache.afterTranslationPublication = publications::incrementAndGet;
    cache.afterPlanPublication = publications::incrementAndGet;
    try {
      var metrics = typedPage(a, b).profile();
      assertNativeProfile(metrics, a, b);
      assertThat(metrics.next().toString()).contains("Traversal Metrics");

      var sideEffect = typedPage(a, b).profile("pageMetrics");
      assertNativeProfile(sideEffect, a, b);
      assertThat(rows(sideEffect)).isEqualTo(expected);
      assertThat(sideEffect.asAdmin().getSideEffects().<Object>get("pageMetrics").toString())
          .contains("Traversal Metrics");
      assertThat(publications).hasValue(0);
      assertThat(resident(coldProbe, plan)).isSameAs(entry);
      assertThat(cache.peekStored(coldProbe.fingerprint)).isSameAs(plan);
    } finally {
      cache.afterTranslationPublication = previousTranslation;
      cache.afterPlanPublication = previousPlan;
    }
  }

  private void assertNativeProfile(GraphTraversal<?, ?> query, Object... ids) {
    var probe = new Probe(true);
    var listLookups = new AtomicInteger();
    probe.strategy.afterListTranslationLookup = listLookups::incrementAndGet;
    probe.duringPreparation(query, () -> {
      query.asAdmin().applyStrategies();
      return null;
    });
    assertThat(query.asAdmin().getStartStep()).isExactlyInstanceOf(YTDBGraphStep.class);
    assertThat(((GraphStep<?, ?>) query.asAdmin().getStartStep()).getIds()).containsExactly(ids);
    assertThat(query.asAdmin().getSteps()).noneMatch(YTDBMatchPlanStep.class::isInstance);
    assertThat(probe.walks).isZero();
    assertThat(probe.acquisitions).isZero();
    assertThat(probe.plans).isZero();
    assertThat(listLookups).hasValue(0);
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

  private static final long FINITE_COMMAND_TIMEOUT = 60_000L;

  @Test
  public void listTimeoutKeepsLiteralRowsForEveryLabelModeOnMissAndHit() throws Exception {
    var ids = createParentAndChildMembers();
    var reversed = new Object[] {ids[1], ids[0]};
    var tx = (YTDBTransaction) graph.tx();
    tx.open();
    var configuration = tx.getDatabaseSession().getConfiguration();
    var key = GlobalConfiguration.COMMAND_TIMEOUT;
    var previous = configuration.setValue(key, Long.MAX_VALUE);
    var cache = cache();
    boolean previousCacheSetting = cache.isRuntimeRidStartEnabled();
    try {
      // The real literal chain is the oracle even when its filter deadline overflows.
      for (long budget : new long[] {Long.MAX_VALUE, FINITE_COMMAND_TIMEOUT}) {
        configuration.setValue(key, budget);
        for (var mode : LabelMode.values()) {
          var shape = new PageShape(mode, Order.asc, 2, OrderByNullsPlacement.LAST,
              List.of(ids), mode == LabelMode.EXACT ? List.of(ids[1]) : List.of(ids));
          cache.setRuntimeRidStartEnabled(false);
          var literal = shape.query(this, ids);
          var printed = prepareLiteral(literal).prettyPrint(0, 2);
          assertThat(printed).contains("FETCH FROM RIDs", "TIMEOUT (" + budget + "ms)");
          var expected = rows(literal);
          if (budget == FINITE_COMMAND_TIMEOUT) {
            assertThat(expected).as("finite timeout literal rows in %s mode", mode)
                .isEqualTo(shape.expected);
          }

          cache.setRuntimeRidStartEnabled(true);
          var cold = shape.query(this, ids);
          var warm = shape.query(this, reversed);
          var template = prepareList(cold, Route.MISS, ids);
          mode.assertSource(template);
          var hit = prepareList(warm, Route.TRANSLATION_HIT, reversed);
          assertThat(hit).isSameAs(template);
          assertThat(rows(cold)).as("%s label mode on miss at %s ms", mode, budget)
              .isEqualTo(expected);
          assertThat(rows(warm)).as("%s label mode on hit at %s ms", mode, budget)
              .isEqualTo(expected);
        }
      }
    } finally {
      configuration.setValue(key, previous);
      cache.setRuntimeRidStartEnabled(previousCacheSetting);
    }
  }

  @Test
  public void timeoutChangeInvalidatesBothListMapsBeforeTheNextPreparation() throws Exception {
    var ids = createParentAndChildMembers();
    var reversed = new Object[] {ids[1], ids[0]};
    var tx = (YTDBTransaction) graph.tx();
    tx.open();
    var configuration = tx.getDatabaseSession().getConfiguration();
    var timeout = GlobalConfiguration.COMMAND_TIMEOUT;
    var previous = configuration.setValue(timeout, FINITE_COMMAND_TIMEOUT);
    var cache = cache();
    boolean previousCacheSetting = cache.isRuntimeRidStartEnabled();
    try {
      var expectedBeforeChange = exactLiteralRows(FINITE_COMMAND_TIMEOUT, ids);
      assertThat(expectedBeforeChange).containsExactly(ids[1]);

      cache.setRuntimeRidStartEnabled(true);
      var cold = exactPage(ids);
      var seed = observingProbe();
      var oldPlan = prepareList(cold, Route.MISS, seed, ids);
      LabelMode.EXACT.assertSource(oldPlan);
      var oldEntry = resident(seed, oldPlan);
      assertThat(rows(cold)).isEqualTo(expectedBeforeChange);
      var warmed = exactPage(reversed);
      assertThat(prepareList(warmed, Route.TRANSLATION_HIT, reversed)).isSameAs(oldPlan);
      assertThat(rows(warmed)).isEqualTo(expectedBeforeChange);
      // This second resident is never rebuilt. It proves invalidation beyond the replaced key.
      var other = typedPage(ids);
      var otherSeed = observingProbe();
      var otherPlan = prepareList(other, Route.MISS, otherSeed, ids);
      LabelMode.POLYMORPHIC.assertSource(otherPlan);
      resident(otherSeed, otherPlan);
      assertThat(rows(other)).containsExactly(ids);
      assertThat(cache.peekStored(seed.fingerprint)).isSameAs(oldPlan);
      assertThat(cache.peekStored(otherSeed.fingerprint)).isSameAs(otherPlan);
      long generation = cache.getGeneration();

      long nextTimeout = 2 * FINITE_COMMAND_TIMEOUT;
      configuration.setValue(timeout, nextTimeout);
      // Do not use a cache accessor that normalizes the timeout before preparing this query.
      var miss = exactPage(reversed);
      var rebuilt = observingProbe();
      var newPlan = prepareList(miss, Route.MISS, rebuilt, reversed);
      LabelMode.EXACT.assertSource(newPlan);
      assertThat(cache.getGeneration()).isGreaterThan(generation);
      assertThat(cache.peekStored(otherSeed.fingerprint)).isNull();
      assertThat(cache.containsTranslation(otherSeed.key)).isFalse();
      assertThat(rebuilt.fingerprint).isEqualTo(seed.fingerprint);
      assertThat(rebuilt.key).isEqualTo(seed.key);
      assertThat(newPlan).isNotSameAs(oldPlan);
      assertThat(cache.peekStored(rebuilt.fingerprint)).isSameAs(newPlan);
      assertThat(resident(rebuilt, newPlan)).isNotSameAs(oldEntry);

      var hit = exactPage(ids);
      assertThat(prepareList(hit, Route.TRANSLATION_HIT, ids)).isSameAs(newPlan);
      var expectedAfterChange = exactLiteralRows(nextTimeout, ids);
      assertThat(expectedAfterChange).containsExactly(ids[1]);
      assertThat(rows(miss)).isEqualTo(expectedAfterChange);
      assertThat(rows(hit)).isEqualTo(expectedAfterChange);
    } finally {
      configuration.setValue(timeout, previous);
      cache.setRuntimeRidStartEnabled(previousCacheSetting);
    }
  }

  private List<Object> exactLiteralRows(long budget, Object... ids) {
    var cache = cache();
    boolean previous = cache.isRuntimeRidStartEnabled();
    try {
      cache.setRuntimeRidStartEnabled(false);
      var literal = exactPage(ids);
      assertThat(prepareLiteral(literal).prettyPrint(0, 2))
          .contains("FETCH FROM RIDs", "TIMEOUT (" + budget + "ms)");
      return rows(literal);
    } finally {
      cache.setRuntimeRidStartEnabled(previous);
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

  @Test
  public void committedRenameBeforeFirstPullMatchesLiteralOnTranslationHit() throws Exception {
    assertThat(renameBeforePull("Translation", true, true, true))
        .isEqualTo(renameBeforePull("Literal", false, false));
  }

  private List<String> renameBeforePull(String label, boolean runtime, boolean hit)
      throws Exception {
    return renameBeforePull(label, runtime, hit, false);
  }

  private List<String> renameBeforePull(String label, boolean runtime, boolean hit,
      boolean translations) throws Exception {
    var b = add(label, "b");
    var a = add(label, "a");
    graph.tx().commit();
    cache().setRuntimeRidStartEnabled(runtime);
    InternalExecutionPlan template = null;
    if (hit) {
      var warm = page(graph, label, Order.asc, 2, OrderByNullsPlacement.LAST, a, b);
      template = prepareList(warm, Route.MISS, new Probe(translations), a, b);
      assertThat(rows(warm)).containsExactly(a, b);
      graph.tx().commit();
    }
    var query = page(graph, label, Order.asc, 2, OrderByNullsPlacement.LAST, b, a);
    if (runtime) {
      var plan = prepareList(query,
          hit ? (translations ? Route.TRANSLATION_HIT : Route.PLAN_HIT) : Route.MISS, b, a);
      if (hit) {
        assertThat(plan).isSameAs(template);
      }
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
    var cold = page(graph, null, Order.asc, 3, OrderByNullsPlacement.LAST, c, a, b);
    var template = prepareList(cold, false, c, a, b);
    // Editing to "B" tests live values and distinguishes default order from folded order.
    graph.traversal().V(b).property("name", "B").iterate();
    graph.traversal().V(c).drop().iterate();
    cache().setRuntimeRidStartEnabled(false);
    var literal = page(graph, null, Order.asc, 3, OrderByNullsPlacement.LAST, c, a, b);
    assertThat(prepareLiteral(literal).prettyPrint(0, 2)).contains("FETCH FROM RIDs");
    var expected = rows(literal);
    assertThat(expected).containsExactly(b, a);
    cache().setRuntimeRidStartEnabled(true);
    var warm = page(graph, null, Order.asc, 3, OrderByNullsPlacement.LAST, b, c, a);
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
          InternalExecutionPlan adminTemplate = null;
          if (adminFirst) {
            adminTemplate = prepareList(admin, false, b, a);
            assertThat(rows(admin)).containsExactly(a, b);
            graph.tx().commit();
          }
          var restricted = page(reader, label, Order.asc, 2, OrderByNullsPlacement.LAST, a, b);
          var readerTemplate = prepareList(restricted, adminFirst, a, b);
          if (adminFirst) {
            assertThat(readerTemplate).isSameAs(adminTemplate);
          }
          if (error == null) {
            assertThat(rows(restricted)).isEqualTo(expected);
          } else {
            assertThat(catchThrowable(() -> rows(restricted)))
                .isExactlyInstanceOf(error.getClass()).hasMessage(error.getMessage());
          }
          reader.tx().rollback();
          if (!adminFirst) {
            assertThat(prepareList(admin, true, b, a)).isSameAs(readerTemplate);
            assertThat(rows(admin)).containsExactly(a, b);
            graph.tx().commit();
            var readerHit = page(reader, label, Order.asc, 2, OrderByNullsPlacement.LAST, a, b);
            assertThat(prepareList(readerHit, true, a, b)).isSameAs(readerTemplate);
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
