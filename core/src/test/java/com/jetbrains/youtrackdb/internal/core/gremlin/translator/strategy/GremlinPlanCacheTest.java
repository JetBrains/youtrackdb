package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.core.CachedPlanReachability;
import com.jetbrains.youtrackdb.internal.core.command.BasicCommandContext;
import com.jetbrains.youtrackdb.internal.core.command.CommandContext;
import com.jetbrains.youtrackdb.internal.core.db.AbstractMetadataUpdateCache;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.SessionPoolImpl;
import com.jetbrains.youtrackdb.internal.core.gremlin.GraphBaseTest;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBTransaction;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.BoundaryOutputType;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.MultiPlanMatchStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.ResultShaping;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.YTDBMatchPlanStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.GremlinToMatchStrategy.CacheScope;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass;
import com.jetbrains.youtrackdb.internal.core.sql.executor.CartesianProductStep;
import com.jetbrains.youtrackdb.internal.core.sql.executor.ExecutionStepInternal;
import com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan;
import com.jetbrains.youtrackdb.internal.core.sql.executor.SelectExecutionPlan;
import com.jetbrains.youtrackdb.internal.core.sql.executor.SubQueryStep;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.IndexOrderedEdgeStep;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.MatchPlanInputs;
import com.jetbrains.youtrackdb.internal.core.sql.parser.Pattern;
import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.tinkerpop.gremlin.process.traversal.Order;
import org.apache.tinkerpop.gremlin.process.traversal.P;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversalSource;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__;
import org.apache.tinkerpop.gremlin.structure.Direction;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.junit.Before;
import org.junit.Test;

/**
 * R6 determinism and correctness tests for {@link GremlinPlanCache} and {@link
 * GremlinPlanFingerprint}: distinct shapes occupy distinct entries, same shapes fingerprint
 * identically, positional rebinding serves the second value's multiset, literal RID shapes bypass
 * the cache, schema changes invalidate entries, a second apply records a hit, and a cache hit
 * returns the same multiset as a cold rebuild.
 */
public class GremlinPlanCacheTest extends GraphBaseTest {

  @org.junit.Rule
  public final com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.ForceMatchTranslationRule forceMatch =
      new com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.ForceMatchTranslationRule();

  private static final GremlinShapeKey repairKey = new GremlinShapeKey(new Object[] {"repair"});

  /** Translation publication retains only shape or private-candidate keys, never plain strings. */
  private static GremlinShapeKey translationKey(String name) {
    return new GremlinShapeKey(new Object[] {name});
  }

  private final TranslatorEquivalenceSupport support =
      new TranslatorEquivalenceSupport(this::graphSession);

  @Before
  public void enableTranslator() {
    support.setTranslatorEnabled(true);
    GremlinPlanCache.instance(graphSession()).invalidate();
  }

  /** Both resident caches release the publisher and a different session reuses the index plan. */
  @Test
  public void residentTemplatesDoNotRetainClosedPublisher() throws Exception {
    seedOrderedGraph();
    var main = graphSession();
    var cache = GremlinPlanCache.instance(main);
    cache.invalidate();
    DatabaseSessionEmbedded publisher;
    var nestedKey = "nested-index-plan";
    try (var other = new SessionPoolImpl(youTrackDB, databaseName, adminUser, adminPassword)
        .asGraph()) {
      var tx = (YTDBTransaction) other.tx();
      tx.readWrite();
      publisher = tx.getDatabaseSession();
      assertThat(publisher).isNotSameAs(main);
      publisher.getConfiguration().setValue(
          GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED, true);

      assertThat(other.traversal().V().hasLabel("Src").toList()).hasSize(1);
      var indexed = retentionIndexTraversal(other.traversal()).asAdmin();
      indexed.applyStrategies();
      assertThat(indexed.getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
      var indexPlan = ((YTDBMatchPlanStep<?, ?>) indexed.getStartStep()).getPlan();
      assertThat(indexPlan.prettyPrint(0, 2)).contains("Tgt.score");
      assertThat(indexed.toList()).hasSize(6);

      // Publish a nested physical plan around the indexed MATCH plan built by the real traversal.
      var ctx = new BasicCommandContext(publisher);
      var nested = new SelectExecutionPlan(ctx);
      nested.chain(new SubQueryStep(indexPlan.copy(ctx), ctx, ctx, false));
      cache.putInternal(nestedKey, nested, publisher,
          new CacheScope(cache.getGeneration(), true, publisher));
      nested.close();
    }

    var plans = CachedPlanReachability.residents(cache, AbstractMetadataUpdateCache.class, "cache");
    var translations =
        CachedPlanReachability.residents(cache, GremlinPlanCache.class, "translationCache");
    assertThat(plans).hasSize(3);
    assertThat(plans.containsKey(nestedKey)).isTrue();
    assertThat(translations).hasSize(2);
    var residentPlans = plans.values().stream()
        .map(entry -> (InternalExecutionPlan) ((GremlinPlanCache.Entry<?>) entry).value).toList();
    var residentSteps = residentPlans.stream().flatMap(plan -> plan.getSteps().stream()).toList();
    var subquery = residentSteps.stream().filter(SubQueryStep.class::isInstance)
        .findFirst().orElseThrow();
    var childField = SubQueryStep.class.getDeclaredField("subExecutionPlan");
    childField.setAccessible(true);
    var child = (InternalExecutionPlan) childField.get(subquery);
    assertThat(child.getSteps()).isNotEmpty();
    assertThat(child.prettyPrint(0, 2)).contains("Tgt.score");
    assertThat(residentSteps).anyMatch(step -> !(step instanceof SubQueryStep)
        && ((ExecutionStepInternal) step).prettyPrint(0, 2).contains("Tgt.score"));
    assertThat(translations.values()).anyMatch(entry -> ((GremlinPlanCache.Entry<
        ?>) entry).value instanceof GremlinTranslationTemplate.Translate translate
        && translate.planTemplate().prettyPrint(0, 2).contains("Tgt.score"));

    // The walk covers all resident values, so its reach is limited to the shapes published here.
    CachedPlanReachability.assertDetached(publisher,
        Map.of("Gremlin plan cache", plans, "Gremlin translation cache", translations));

    main.activateOnCurrentThread();
    var hits = cache.getTranslationHits();
    var physicalLookups = cache.getHits() + cache.getMisses();
    assertThat(retentionIndexTraversal(graph.traversal()).toList()).hasSize(6)
        .allSatisfy(vertex -> assertThat(vertex.<Integer>value("score")).isEqualTo(3));
    assertThat(cache.getTranslationHits()).isEqualTo(hits + 1);
    assertThat(cache.getHits() + cache.getMisses()).isEqualTo(physicalLookups);
  }

  private static GraphTraversal<Vertex, Vertex> retentionIndexTraversal(
      GraphTraversalSource source) {
    return source.V().hasLabel("Tgt").has("score", 3);
  }

  /** EXPLAIN on a resident index intersection omits estimates that need a session. */
  @Test
  public void residentMatchIndexIntersectionOmitsSessionEstimates() throws Exception {
    seedOrderedGraph();
    var traversal = graph.traversal().V().hasLabel("Src").has("name", "source")
        .out("LINK").hasLabel("Tgt").has("score", 3);
    var plan = residentPlan(traversal);
    assertThat(plan.prettyPrint(0, 2)).contains("intersection: index Tgt.score")
        .doesNotContain("selectivity=", "estHits=");
  }

  /** An admitted Boolean filter stays cacheable when inspected without a session. */
  @Test
  public void residentBooleanFilterPreservesAdmissionResult() throws Exception {
    var article = graph.addVertex(T.label, "Article", "slug", "yes");
    article.addEdge("category", graph.addVertex(T.label, "Category", "uid", "u"));
    graph.addVertex(T.label, "Article", "slug", "no");
    graph.tx().commit();

    var traversal = graph.traversal().V().hasLabel("Article")
        .or(__.out("category").has("uid", "u"), __.has("slug", "yes"));
    var plan = residentPlan(traversal);
    assertThat(plan.prettyPrint(0, 2)).contains("BOOLEAN OR", "BOOLEAN FILTER");
    assertThat(plan.canBeCached()).isTrue();
  }

  private InternalExecutionPlan residentPlan(GraphTraversal<?, ?> traversal) throws Exception {
    var admin = traversal.asAdmin();
    GremlinToMatchStrategy.instance().apply(admin);
    assertThat(admin.getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
    var plan = ((YTDBMatchPlanStep<?, ?>) admin.getStartStep()).getPlan();
    var cache = GremlinPlanCache.instance(graphSession());
    var plans = CachedPlanReachability.residents(cache, AbstractMetadataUpdateCache.class, "cache");
    assertThat(plans.values()).anyMatch(entry -> ((GremlinPlanCache.Entry<?>) entry).value == plan);
    assertThat(plan.getContext().isDetachedPlanTemplate()).isTrue();
    return plan;
  }

  /** Capacity-one translation eviction must lose the old shape and admit its fresh replacement. */
  @Test
  public void translationEntriesEvictAndCanBeRebuilt() {
    var cache = new GremlinPlanCache(1);
    var firstKey = new GremlinShapeKey(new Object[] {"first"});
    var secondKey = new GremlinShapeKey(new Object[] {"second"});
    var first = new GremlinTranslationTemplate.Decline();
    var second = new GremlinTranslationTemplate.Decline();
    var generation = cache.getGeneration();
    cache.putTranslationInternal(firstKey, first, graphSession(),
        new CacheScope(generation, true, graphSession()));
    cache.putTranslationInternal(secondKey, second, graphSession(),
        new CacheScope(generation, true, graphSession()));
    assertThat(cache.containsTranslation(firstKey)).isFalse();
    assertThat(cache.getTranslationInternal(firstKey, graphSession())).isNull();
    assertThat(cache.getTranslationInternal(secondKey, graphSession())).isSameAs(second);
    var rebuilt = new GremlinTranslationTemplate.Decline();
    assertThat(cache.putTranslationInternal(firstKey, rebuilt, graphSession(),
        new CacheScope(generation, true, graphSession())))
        .isSameAs(rebuilt);
    assertThat(cache.getTranslationInternal(firstKey, graphSession())).isSameAs(rebuilt);
    assertThat(cache.containsTranslation(secondKey)).isFalse();
  }

  /** Same-generation publication replaces the resident and returns the stored engine decision. */
  @Test
  public void laterSameGenerationPublicationReplacesResident() {
    var cache = GremlinPlanCache.instance(graphSession());
    var generation = cache.getGeneration();
    var rejected = new GremlinTranslationTemplate.Decline();
    var fresh = new GremlinTranslationTemplate.Decline();
    GremlinPlanCache.putTranslation(repairKey, rejected, graphSession(),
        new CacheScope(generation, true, graphSession()));
    assertThat(GremlinPlanCache.putTranslation(repairKey, fresh, graphSession(),
        new CacheScope(generation, true, graphSession())))
        .isSameAs(fresh);
    assertThat(GremlinPlanCache.putTranslation(repairKey, fresh, graphSession(),
        new CacheScope(generation, true, graphSession())))
        .isSameAs(fresh);
    assertThat(GremlinPlanCache.getTranslation(repairKey, graphSession())).isSameAs(fresh);
  }

  /** Each same-generation publication replaces the previous identity holder. */
  @Test
  public void laterPublicationReturnsTheNewResident() {
    var cache = GremlinPlanCache.instance(graphSession());
    var generation = cache.getGeneration();
    var rejected = new GremlinTranslationTemplate.Decline();
    GremlinPlanCache.putTranslation(repairKey, rejected, graphSession(),
        new CacheScope(generation, true, graphSession()));
    var winner = new GremlinTranslationTemplate.Decline();
    GremlinPlanCache.putTranslation(repairKey, winner, graphSession(),
        new CacheScope(generation, true, graphSession()));
    var later = new GremlinTranslationTemplate.Decline();
    assertThat(GremlinPlanCache.putTranslation(repairKey, later, graphSession(),
        new CacheScope(generation, true, graphSession())))
        .isSameAs(later);
    assertThat(GremlinPlanCache.getTranslation(repairKey, graphSession())).isSameAs(later);
  }

  /** Invalidation forbids an old repair from publishing into an empty or a newer generation. */
  @Test
  public void obsoleteRepairCannotPublishOrReplaceCurrentEntry() {
    var cache = GremlinPlanCache.instance(graphSession());
    var generation = cache.getGeneration();
    GremlinPlanCache.putTranslation(repairKey, new GremlinTranslationTemplate.Decline(),
        graphSession(), new CacheScope(generation, true, graphSession()));
    cache.invalidate();
    assertThat(GremlinPlanCache.putTranslation(repairKey, new GremlinTranslationTemplate.Decline(),
        graphSession(), new CacheScope(generation, true, graphSession()))).isNull();
    assertThat(cache.containsTranslation(repairKey)).isFalse();
    var current = new GremlinTranslationTemplate.Decline();
    GremlinPlanCache.putTranslation(repairKey, current, graphSession(),
        new CacheScope(cache.getGeneration(), true, graphSession()));
    assertThat(GremlinPlanCache.putTranslation(repairKey, new GremlinTranslationTemplate.Decline(),
        graphSession(), new CacheScope(generation, true, graphSession()))).isNull();
    assertThat(GremlinPlanCache.getTranslation(repairKey, graphSession())).isSameAs(current);
  }

  /** {@code eq(null)} (bare {@code IS NULL}) and scalar {@code eq(v)} ({@code = ?}) differ in fingerprint. */
  @Test
  public void runtimeRidFirstFamilyWarmReuseGrid() {
    var a = graph.addVertex(T.label, "Person", "name", "A");
    var b = graph.addVertex(T.label, "Person", "name", "B");
    var x = graph.addVertex(T.label, "Person", "name", "X");
    var y = graph.addVertex(T.label, "Person", "name", "Y");
    a.addEdge("knows", x);
    a.addEdge("knows", x); // Preserve duplicate target rows, not just set membership.
    x.addEdge("knows", a);
    b.addEdge("knows", y);
    y.addEdge("knows", b);
    graph.tx().commit();
    var cache = GremlinPlanCache.instance(graphSession());
    var runs = new AtomicInteger();
    var inputs = new ArrayList<MatchPlanInputs>();
    cache.beforeUncachedPlanning = (input, context) -> {
      runs.incrementAndGet();
      inputs.add(input);
      assertThat(context.getInputParameters()).isNullOrEmpty();
    };
    try {
      for (boolean translationCache : List.of(true, false)) {
        for (int spelling = 0; spelling < 3; spelling++) {
          for (int classMode = 0; classMode < 3; classMode++) {
            for (var direction : Direction.values()) {
              for (boolean hopLabel : List.of(true, false)) {
                final int startSpelling = spelling;
                final int labelMode = classMode;
                withPolymorphic(classMode != 2, () -> {
                  cache.invalidate();
                  runs.set(0);
                  inputs.clear();
                  var source = graph.traversal().withStrategies(
                      GremlinToMatchStrategy.withTranslationCache(translationCache));
                  var cold = ridHop(source, a.id(), startSpelling, labelMode, direction, hopLabel)
                      .asAdmin();
                  cold.applyStrategies();
                  assertThat(cold.getSteps()).hasSize(1);
                  assertThat(cold.getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
                  var first = (YTDBMatchPlanStep<?, ?>) cold.getStartStep();
                  var template = first.getPlan();
                  assertThat(runs.get()).isEqualTo(1);
                  assertThat(inputs).hasSize(1);
                  var descriptor = inputs.getFirst().runtimeRidStarts().values();
                  assertThat(descriptor).hasSize(1);
                  assertThat(descriptor.iterator().next().parameterSlot()).isZero();
                  var fp =
                      GremlinPlanFingerprint.fingerprint(inputs.getFirst(), ResultShaping.NONE);
                  assertThat(cache.peekStored(fp)).isSameAs(template);
                  var text = template.prettyPrint(0, 2);
                  assertThat(text).contains("FETCH FROM RID PARAMETER")
                      .doesNotContain(a.id().toString(), b.id().toString());
                  var coldRows = TranslatorEquivalenceSupport.sortedIds(cold.toList());
                  assertThat(coldRows).isNotEmpty();
                  assertThat(first.getPlan()).isNotSameAs(template);
                  var planHits = cache.getHits();
                  var planMisses = cache.getMisses();
                  var translationHits = cache.getTranslationHits();
                  var translationMisses = cache.getTranslationMisses();
                  var warm = ridHop(source, b.id(), startSpelling, labelMode, direction, hopLabel)
                      .asAdmin();
                  warm.applyStrategies();
                  assertThat(warm.getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
                  var second = (YTDBMatchPlanStep<?, ?>) warm.getStartStep();
                  assertThat(second.getPlan()).isSameAs(template);
                  assertThat(runs.get()).isEqualTo(1);
                  assertThat(cache.getHits()).isEqualTo(planHits + (translationCache ? 0 : 1));
                  assertThat(cache.getMisses()).isEqualTo(planMisses);
                  assertThat(cache.getTranslationHits())
                      .isEqualTo(translationHits + (translationCache ? 1 : 0));
                  assertThat(cache.getTranslationMisses()).isEqualTo(translationMisses);
                  var warmRows = TranslatorEquivalenceSupport.sortedIds(warm.toList());
                  assertThat(warmRows).isNotEmpty().isNotEqualTo(coldRows);
                  assertThat(second.getPlan()).isNotSameAs(template).isNotSameAs(first.getPlan());
                  assertThat(second.getPlan().getContext().getInputParameters())
                      .isEqualTo(Map.of(0, b.id()));
                  var nativeSource =
                      graph.traversal().withoutStrategies(GremlinToMatchStrategy.class);
                  for (var id : List.of(a.id(), b.id())) {
                    var nativeWalk = ridHop(nativeSource, id, startSpelling, labelMode,
                        direction, hopLabel).asAdmin();
                    nativeWalk.applyStrategies();
                    assertThat(TranslatorEquivalenceSupport.countBoundarySteps(nativeWalk))
                        .isZero();
                    assertThat(TranslatorEquivalenceSupport.sortedIds(nativeWalk.toList()))
                        .isEqualTo(id.equals(a.id()) ? coldRows : warmRows);
                  }
                });
              }
            }
          }
        }
      }
    } finally {
      cache.beforeUncachedPlanning = null;
    }
  }

  /** A mid-query switch flip cannot change the snapshot decision between shape and walk passes. */
  @Test
  public void runtimeSwitchIsResolvedOnceBeforeLookupAndBothPassesReadOneIdentity() {
    var id = mock(com.jetbrains.youtrackdb.internal.core.db.record.record.Identifiable.class);
    var first = graph.addVertex(T.label, "Person");
    var second = graph.addVertex(T.label, "Person");
    first.addEdge("knows", second);
    graph.tx().commit();
    var a = new com.jetbrains.youtrackdb.internal.core.id.RecordId(
        (com.jetbrains.youtrackdb.internal.core.id.RecordIdInternal) first.id());
    var b = new com.jetbrains.youtrackdb.internal.core.id.RecordId(
        (com.jetbrains.youtrackdb.internal.core.id.RecordIdInternal) second.id());
    var cache = GremlinPlanCache.instance(graphSession());
    var seen = new ArrayList<GremlinToMatchTranslator.TranslationResult>();
    var attempts = new AtomicInteger();
    for (boolean graphStart : List.of(true, false)) {
      cache.setRuntimeRidStartEnabled(true);
      org.mockito.Mockito.doAnswer(invocation -> {
        cache.setRuntimeRidStartEnabled(false);
        return a;
      }).doThrow(new AssertionError("snapshot read twice")).when(id).getIdentity();
      GremlinToMatchStrategy.TraversalTranslator translator =
          new GremlinToMatchStrategy.TraversalTranslator() {
            @Override
            public GremlinToMatchTranslator.TranslationResult translate(
                org.apache.tinkerpop.gremlin.process.traversal.Traversal.Admin<?, ?> traversal) {
              throw new AssertionError("resolved decision overload required");
            }

            @Override
            public GremlinToMatchTranslator.TranslationResult translate(
                org.apache.tinkerpop.gremlin.process.traversal.Traversal.Admin<?, ?> traversal,
                Boolean order,
                com.jetbrains.youtrackdb.internal.core.sql.ResolvedOrderByNullsPlacement nulls,
                Boolean polymorphic,
                RuntimeRidStartEligibility.EligibleStart decision) {
              assertThat(decision).isNotNull();
              var extracted =
                  GremlinStepWalker.extractShape(traversal, graphSession(), order, nulls,
                      polymorphic, decision);
              var result = GremlinToMatchTranslator.translate(traversal, order, nulls,
                  polymorphic, decision);
              assertThat(result.inputParameters()).isEqualTo(Map.of(0, a))
                  .isEqualTo(extracted.bindings());
              seen.add(result);
              return result;
            }
          };
      cache.beforeUncachedPlanning = (input, context) -> attempts.incrementAndGet();
      try {
        var admin = (graphStart ? graph.traversal().V(id) : graph.traversal().V().hasId(id))
            .out("knows").asAdmin();
        new GremlinToMatchStrategy(translator).apply(admin);
        assertThat(admin.getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
        assertThat(seen).hasSize(graphStart ? 1 : 2);
        assertThat(attempts.get()).isEqualTo(1); // The second spelling shares the plan fingerprint.
        assertThat(cache.isRuntimeRidStartEnabled()).isFalse();
        org.mockito.Mockito.doReturn(b).when(id).getIdentity();
      } finally {
        cache.setRuntimeRidStartEnabled(true);
        cache.beforeUncachedPlanning = null;
      }
    }
  }

  /** A warm runtime key cannot serve switch-off literal input. Switching back on keeps reuse. */
  @Test
  public void runtimeRidSwitchOffBypassesWarmTemplateAndRestoresLiteralPlanning() {
    var a = graph.addVertex(T.label, "Person", "name", "A");
    var b = graph.addVertex(T.label, "Person", "name", "B");
    a.addEdge("knows", b);
    b.addEdge("knows", a);
    graph.tx().commit();
    var cache = GremlinPlanCache.instance(graphSession());
    var attempts = new ArrayList<MatchPlanInputs>();
    cache.beforeUncachedPlanning = (input, context) -> attempts.add(input);
    try {
      var cold = graph.traversal().V(a.id()).out("knows").asAdmin();
      cold.applyStrategies();
      var template = ((YTDBMatchPlanStep<?, ?>) cold.getStartStep()).getPlan();
      assertThat(cold.toList()).hasSize(1);
      assertThat(attempts).hasSize(1);
      var runtimeFp = GremlinPlanFingerprint.fingerprint(attempts.getFirst(), ResultShaping.NONE);
      var translationHits = cache.getTranslationHits();
      cache.setRuntimeRidStartEnabled(false);
      var literal = graph.traversal().V(a.id()).out("knows").asAdmin();
      literal.applyStrategies();
      assertThat(literal.getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
      assertThat(attempts).hasSize(2);
      var literalInput = attempts.get(1);
      assertThat(literalInput.runtimeRidStarts()).isEmpty();
      assertThat(literalInput.aliasFilters().get("$g2m_v0").toString()).contains(a.id().toString());
      assertThat(cache.getTranslationHits()).isEqualTo(translationHits);
      assertThat(
          cache.contains(GremlinPlanFingerprint.fingerprint(literalInput, ResultShaping.NONE)))
          .isFalse();
      assertThat(cache.peekStored(runtimeFp)).isSameAs(template);
      assertThat(literal.toList()).hasSize(1);
      cache.setRuntimeRidStartEnabled(true);
      var warm = graph.traversal().V(b.id()).out("knows").asAdmin();
      warm.applyStrategies();
      assertThat(((YTDBMatchPlanStep<?, ?>) warm.getStartStep()).getPlan()).isSameAs(template);
      assertThat(attempts).hasSize(2);
      assertThat(TranslatorEquivalenceSupport.sortedIds(warm.toList()))
          .containsExactly(a.id().toString());
    } finally {
      cache.setRuntimeRidStartEnabled(true);
      cache.beforeUncachedPlanning = null;
    }
  }

  private static GraphTraversal<Vertex, Vertex> ridHop(GraphTraversalSource source, Object id,
      int spelling, int classMode, Direction direction, boolean hopLabel) {
    var traversal = spelling == 0 ? source.V(id)
        : spelling == 1 ? source.V().hasId(id) : source.V().hasId(P.eq(id));
    if (classMode != 0) {
      traversal.hasLabel("Person");
    }
    String[] labels = hopLabel ? new String[] {"knows"} : new String[0];
    return switch (direction) {
      case OUT -> traversal.out(labels);
      case IN -> traversal.in(labels);
      case BOTH -> traversal.both(labels);
    };
  }

  /** Union copies have no template parent, bind explicit parameters and reject every local key. */
  @Test
  @SuppressWarnings("unchecked")
  public void unionChildCopyIsParentlessBoundAndGuarded() throws Exception {
    var inputs = MatchPlanInputs.builder(new Pattern()).build();
    var translation = GremlinToMatchTranslator.TranslationResult.multiPlan(
        List.of(new GremlinToMatchTranslator.TranslationResult.ChildPlan(
            inputs, Map.of(0, "child"), true)),
        List.of(), "v",
        BoundaryOutputType.ELEMENT, Vertex.class, ResultShaping.NONE);
    var template = mock(InternalExecutionPlan.class);
    var templateContext = new BasicCommandContext();
    when(template.getContext()).thenReturn(templateContext);
    when(template.canBeCached()).thenReturn(true);
    var copy = mock(InternalExecutionPlan.class);
    when(template.copy(any())).thenAnswer(invocation -> {
      CommandContext context = invocation.getArgument(0);
      assertThat(context.getParent()).isNull();
      assertThat(context.getDatabaseSession()).isSameAs(graphSession());
      assertThat(context.getInputParameters()).containsEntry(0, "child");
      when(copy.getContext()).thenReturn(context);
      return copy;
    });
    var session = graphSession();
    var cache = GremlinPlanCache.instance(session);
    var publisher = mock(InternalExecutionPlan.class);
    when(publisher.canBeCached()).thenReturn(true);
    when(publisher.copy(any())).thenReturn(template);
    cache.putInternal("unionCopyFixture", publisher, session,
        new CacheScope(cache.getGeneration(), true, session));
    var holder = cache.peekEntry("unionCopyFixture", session,
        new CacheScope(cache.getGeneration(), true, session));
    org.mockito.Mockito.clearInvocations(template);
    var strategy = new GremlinToMatchStrategy(ignored -> translation,
        (db, result, scope) -> holder);
    var method = GremlinToMatchStrategy.class.getDeclaredMethod("buildChildPlans",
        com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded.class,
        GremlinToMatchTranslator.TranslationResult.class, GremlinToMatchStrategy.CacheScope.class);
    method.setAccessible(true);
    assertThat(
        (List<InternalExecutionPlan>) method.invoke(strategy, graphSession(), translation,
            new CacheScope(cache.getGeneration(), true, session)))
        .containsExactly(copy);
    for (boolean system : new boolean[] {false, true}) {
      for (Object value : new Object[] {"seeded", null}) {
        var dirty = new BasicCommandContext();
        if (system) {
          dirty.setSystemVariable(12345, value);
        } else {
          dirty.setVariable("seeded", value);
        }
        when(template.getContext()).thenReturn(dirty);
        assertThatExceptionOfType(InvocationTargetException.class)
            .isThrownBy(() -> method.invoke(strategy, graphSession(), translation,
                new CacheScope(cache.getGeneration(), true, session)))
            .withCauseInstanceOf(IllegalStateException.class);
      }
    }
    verify(template, never()).start();
    verify(template, never()).close();
  }

  /** {@code eq(null)} (bare {@code IS NULL}) and scalar {@code eq(v)} ({@code = ?}) differ in fingerprint. */
  @Test
  public void eqNull_and_eqValue_distinctFingerprints() {
    var nullWalk = walk(() -> graph.traversal().V().has("age", P.eq(null)));
    var valueWalk = walk(() -> graph.traversal().V().has("age", P.eq(30)));
    assertThat(fingerprint(nullWalk)).isNotEqualTo(fingerprint(valueWalk));
  }

  /** Distinct {@code hasLabel} class names stay discriminating in the fingerprint (R1). */
  @Test
  public void distinctHasLabel_distinctFingerprints_polymorphicAndNonPolymorphic() {
    seedPersonEmployeeHierarchy();
    withPolymorphic(true, () -> {
      var person = walk(() -> graph.traversal().V().hasLabel("Person"));
      var company = walk(() -> graph.traversal().V().hasLabel("Company"));
      assertThat(fingerprint(person)).isNotEqualTo(fingerprint(company));
    });
    withPolymorphic(false, () -> {
      var person = walk(() -> graph.traversal().V().hasLabel("Person"));
      var employee = walk(() -> graph.traversal().V().hasLabel("Employee"));
      assertThat(fingerprint(person)).isNotEqualTo(fingerprint(employee));
    });
  }

  /** NOT-differing shapes ({@code not(out(a))} vs {@code not(out(b))}, NOT vs no-NOT) differ (A1). */
  @Test
  public void notDifferingShapes_distinctFingerprints() {
    seedKnowsGraph();
    var notA = walk(() -> graph.traversal().V().not(__.out("knows")));
    var notB = walk(() -> graph.traversal().V().not(__.out("likes")));
    assertThat(fingerprint(notA)).isNotEqualTo(fingerprint(notB));

    var noNot = walk(() -> graph.traversal().V());
    assertThat(fingerprint(notA)).isNotEqualTo(fingerprint(noNot));
  }

  /**
   * With runtime RID starts disabled, hasId plus a hop stays literal and bypasses the plan cache.
   * Bare RID lookups also translate literally and stay uncached.
   */
  @Test
  public void hasId_bypassesPlanCache() {
    var alice = graph.addVertex(T.label, "Person", "name", "Alice");
    graph.tx().commit();
    var result = walk(() -> graph.traversal().V().hasId(alice.id()).out("knows"));
    assertThat(result.cacheEligible()).isFalse();

    var cache = GremlinPlanCache.instance(graphSession());
    cache.setRuntimeRidStartEnabled(false);
    try {
      apply(() -> graph.traversal().V().hasId(alice.id()).out("knows"));
      assertThat(cache.contains(fingerprint(result))).isFalse();
    } finally {
      cache.setRuntimeRidStartEnabled(true);
    }
  }

  /** Two independent walks of the same shape produce identical fingerprints (R2). */
  @Test
  public void sameShape_identicalFingerprint() {
    graph.addVertex(T.label, "Person", "name", "Alice", "age", 30);
    graph.addVertex(T.label, "Person", "name", "Bob", "age", 40);
    graph.tx().commit();

    var first = walk(() -> graph.traversal().V().has("age", P.eq(30)));
    var second = walk(() -> graph.traversal().V().has("age", P.eq(99)));
    assertThat(fingerprint(first)).isEqualTo(fingerprint(second));
  }

  /**
   * A cached plan reused with a second predicate value returns the second value's multiset, not the
   * first's (R3).
   */
  @Test
  public void cachedPlan_rebindsSecondValue() {
    graph.addVertex(T.label, "Person", "name", "Alice", "age", 30);
    graph.addVertex(T.label, "Person", "name", "Bob", "age", 40);
    graph.tx().commit();

    apply(() -> graph.traversal().V().has("age", 30));
    var fp = fingerprint(walk(() -> graph.traversal().V().has("age", P.eq(30))));
    assertThat(GremlinPlanCache.instance(graphSession()).contains(fp)).isTrue();

    var secondRun = apply(() -> graph.traversal().V().has("age", 40));
    assertThat(sortedNames(secondRun)).containsExactly("Bob");
  }

  /**
   * The range type guard's comparability-block names are part of the plan's shape, so two guards
   * naming different blocks must not share a cache entry — while two guards naming the same block
   * and differing only in the compared value must.
   *
   * <p>{@code STRING} and {@code BOOLEAN} are the pair that matters: both are one-name blocks, so a
   * rendering that collapses the names to placeholders makes the two keys byte-identical. The guard
   * reaches the key through the alias-filter section only, which is why an edge-free shape such as
   * {@code not(has(…))} is where the collision would land — a shape with a hop carries its filter on
   * a path item, and path items are already rendered verbatim.
   */
  @Test
  public void guardBlockNames_discriminateFingerprints_whileValuesDoNot() {
    var booleanBlock = walk(() -> graph.traversal().V().not(__.has("v", P.lt(true))));
    var stringBlock = walk(() -> graph.traversal().V().not(__.has("v", P.lt("m"))));
    assertThat(fingerprint(booleanBlock))
        .as("a BOOLEAN-block guard and a STRING-block guard are different plans")
        .isNotEqualTo(fingerprint(stringBlock));

    var otherStringValue = walk(() -> graph.traversal().V().not(__.has("v", P.lt("z"))));
    assertThat(fingerprint(stringBlock))
        .as("two guards naming the same block must still share one entry — the compared value is "
            + "rebound per execution, so splitting on it would cost plan reuse for nothing")
        .isEqualTo(fingerprint(otherStringValue));
  }

  /**
   * The row-level consequence of the fingerprint above: after a guarded shape has been compiled and
   * cached, the same shape with a literal of another runtime type must answer for its own guard, not
   * be served the cached one.
   *
   * <p>Values of five runtime types sit under one undeclared key. Natively — the container is inside
   * a {@code not(…)} child and therefore unfolded — a range comparison only relates operands of the
   * same comparability block, so {@code lt(true)} sees the two Booleans and {@code lt("m")} sees the
   * three Strings. Served the Boolean run's cached plan, the String run would keep {@code s_alpha}
   * as well, because a {@code BOOLEAN} type conjunct is false for a String and the enclosing
   * {@code NOT} then passes the row: five rows against native's four.
   */
  @Test
  public void cachedGuardedPlan_isNotServedToAnotherLiteralType() {
    graph.addVertex(T.label, "Types", "name", "s_alpha", "v", "alpha");
    graph.addVertex(T.label, "Types", "name", "s_zulu", "v", "zulu");
    graph.addVertex(T.label, "Types", "name", "b_true", "v", true);
    graph.addVertex(T.label, "Types", "name", "b_false", "v", false);
    graph.addVertex(T.label, "Types", "name", "n_ten", "v", 10);
    graph.tx().commit();

    var booleanRun = apply(() -> graph.traversal().V().not(__.has("v", P.lt(true))));
    assertThat(sortedNames(booleanRun))
        .as("not(v < true) withdraws only the Boolean below true")
        .containsExactly("b_true", "n_ten", "s_alpha", "s_zulu");
    assertThat(
        GremlinPlanCache.instance(graphSession())
            .contains(fingerprint(walk(() -> graph.traversal().V()
                .not(__.has("v", P.lt(true)))))))
        .as("the Boolean-guard plan must be cached, else the second run cannot be served it")
        .isTrue();

    var stringRun = apply(() -> graph.traversal().V().not(__.has("v", P.lt("m"))));
    assertThat(sortedNames(stringRun))
        .as("not(v < \"m\") withdraws only the String below \"m\" — being served the Boolean run's "
            + "guard would keep s_alpha too")
        .containsExactly("b_false", "b_true", "n_ten", "s_zulu");
  }

  /** {@code within} with different element counts does not collide on fingerprint. */
  @Test
  public void withinDifferentSizes_distinctFingerprints() {
    var one = walk(() -> graph.traversal().V().has("age", P.within(30)));
    var two = walk(() -> graph.traversal().V().has("age", P.within(30, 40)));
    assertThat(fingerprint(one)).isNotEqualTo(fingerprint(two));
  }

  /**
   * Distinct {@code limit} / {@code skip} literals must not share a cache entry — they are inline in
   * MATCH and not rebound per execution.
   */
  @Test
  public void distinctLimitSkip_distinctFingerprints() {
    var limit2 = walk(() -> graph.traversal().V().limit(2));
    var limit5 = walk(() -> graph.traversal().V().limit(5));
    assertThat(fingerprint(limit2)).isNotEqualTo(fingerprint(limit5));

    var skip1 = walk(() -> graph.traversal().V().skip(1));
    var skip2 = walk(() -> graph.traversal().V().skip(2));
    assertThat(fingerprint(skip1)).isNotEqualTo(fingerprint(skip2));
  }

  /** {@code order().by(...)} differs from unordered {@code g.V()} in the fingerprint. */
  @Test
  public void orderBy_distinctFromUnordered() {
    var plain = walk(() -> graph.traversal().V());
    var ordered =
        walk(() -> graph.traversal().V().order()
            .by("name", org.apache.tinkerpop.gremlin.process.traversal.Order.desc));
    assertThat(fingerprint(plain)).isNotEqualTo(fingerprint(ordered));
  }

  /** {@code dedup()} (DISTINCT) differs from a non-distinct walk of the same hop shape. */
  @Test
  public void dedup_distinctFromNonDistinct() {
    seedKnowsGraph();
    var plain = walk(() -> graph.traversal().V().out("knows"));
    var deduped = walk(() -> graph.traversal().V().out("knows").dedup());
    assertThat(fingerprint(plain)).isNotEqualTo(fingerprint(deduped));
  }

  /** {@code groupCount().by("name")} differs from bare {@code count()} in the fingerprint. */
  @Test
  public void groupCount_distinctFromCount() {
    var count = walk(() -> graph.traversal().V().count());
    var groupCount = walk(() -> graph.traversal().V().groupCount().by("name"));
    assertThat(fingerprint(count)).isNotEqualTo(fingerprint(groupCount));
  }

  // ---------------------------------------------------------------------------
  // SF2 / TC4 — the fingerprint discriminates result-shaping variants, and a user
  // identifier embedding fingerprint delimiter chars ([ ] : ; ->) cannot forge
  // another walk's key. GremlinPlanFingerprint length-prefixes every
  // variable-length token, so no combination of user strings can collide.
  // ---------------------------------------------------------------------------

  /** {@code order().by("name", asc)} and {@code .desc} occupy distinct fingerprints (direction). */
  @Test
  public void orderAscVsDesc_distinctFingerprints() {
    var asc = walk(() -> graph.traversal().V().order().by("name", Order.asc));
    var desc = walk(() -> graph.traversal().V().order().by("name", Order.desc));
    assertThat(fingerprint(asc)).isNotEqualTo(fingerprint(desc));
  }

  /** {@code order().by("name")} and {@code order().by("age")} differ (order key property). */
  @Test
  public void orderByDifferentKeys_distinctFingerprints() {
    var byName = walk(() -> graph.traversal().V().order().by("name"));
    var byAge = walk(() -> graph.traversal().V().order().by("age"));
    assertThat(fingerprint(byName)).isNotEqualTo(fingerprint(byAge));
  }

  /** {@code group().by("name")} and {@code group().by("age")} differ (group key property). */
  @Test
  public void groupByDifferentKeys_distinctFingerprints() {
    var byName = walk(() -> graph.traversal().V().group().by("name"));
    var byAge = walk(() -> graph.traversal().V().group().by("age"));
    assertThat(fingerprint(byName)).isNotEqualTo(fingerprint(byAge));
  }

  /**
   * SF2 injection guard: a single {@code has()} key {@code "a]b:c"} that embeds the fingerprint's
   * delimiter characters must not share a fingerprint with the two-key split {@code has("a").has(
   * "b:c")}. Length-prefixing makes each token self-delimiting, so the delimiters inside the crafted
   * key cannot merge/split the encoding into the split shape's key. A raw delimiter concatenation
   * (the pre-SF2 form) is exactly the collision this pins against.
   */
  @Test
  public void craftedHasKeyWithDelimiters_distinctFromSplitKeys() {
    var crafted = walk(() -> graph.traversal().V().has("a]b:c", P.eq(1)));
    var split = walk(() -> graph.traversal().V().has("a", P.eq(1)).has("b:c", P.eq(1)));
    assertThat(fingerprint(crafted)).isNotEqualTo(fingerprint(split));
  }

  /**
   * SF2 injection guard on the RETURN projection: a {@code values("x]")} key embedding a delimiter
   * must not collide with the plain {@code values("x")} key. The trailing {@code ]} is carried
   * verbatim inside a length-prefixed token, so it cannot forge the plain key's encoding.
   */
  @Test
  public void craftedValuesKeyWithDelimiter_distinctFromPlainKey() {
    var crafted = walk(() -> graph.traversal().V().values("x]"));
    var plain = walk(() -> graph.traversal().V().values("x"));
    assertThat(fingerprint(crafted)).isNotEqualTo(fingerprint(plain));
  }

  /**
   * Committed create/drop invalidates both a missing-label decline and an equality-label template.
   * A provisional extraction boundary never certifies that the class exists.
   */
  @Test
  public void ordinaryEqualityLabel_committedCreateAndDropInvalidateTranslation() {
    var missing = graph.traversal().V().hasLabel("LifecyclePerson").has("age", 30).asAdmin();
    var key = GremlinStepWalker.extractShape(missing, graphSession()).key();
    GremlinToMatchStrategy.instance().apply(missing);
    assertThat(TranslatorEquivalenceSupport.countBoundarySteps(missing)).isZero();
    assertThat(missing.toList()).isEmpty();
    var cache = GremlinPlanCache.instance(graphSession());
    assertThat(GremlinPlanCache.getTranslation(key, graphSession()))
        .isInstanceOf(GremlinTranslationTemplate.Decline.class);
    graph.tx().commit();

    var txSession = graphSession();
    var hitsBeforeTx = cache.getTranslationHits();
    var missesBeforeTx = cache.getTranslationMisses();
    txSession.getSchema().createClass("LifecyclePerson", txSession.getSchema().getClass("V"));
    assertThat(txSession.getTxSchemaState()).isNotNull();
    assertThat(apply(() -> graph.traversal().V().hasLabel("LifecyclePerson").has("age", 30)))
        .as("tx-local creation must bypass the committed missing-label decline").isEmpty();
    assertThat(cache.getTranslationHits()).isEqualTo(hitsBeforeTx);
    assertThat(cache.getTranslationMisses()).isEqualTo(missesBeforeTx);
    graph.tx().rollback();

    graphSession().createVertexClass("LifecyclePerson");
    graph.tx().commit();
    assertThat(cache.containsTranslation(key)).isFalse();
    graph.addVertex(T.label, "LifecyclePerson", "name", "Alice", "age", 30);
    graph.tx().commit();
    assertThat(sortedNames(apply(() -> graph.traversal().V().hasLabel("LifecyclePerson")
        .has("age", 30)))).containsExactly("Alice");
    var fp = fingerprint(walk(() -> graph.traversal().V().hasLabel("LifecyclePerson")
        .has("age", 30)));
    assertThat(cache.contains(fp)).isTrue();
    assertThat(cache.containsTranslation(key)).isTrue();
    var hits = cache.getTranslationHits();
    assertThat(sortedNames(apply(() -> graph.traversal().V().hasLabel("LifecyclePerson")
        .has("age", 30)))).containsExactly("Alice");
    assertThat(cache.getTranslationHits()).isEqualTo(hits + 1);
    graph.traversal().V().hasLabel("LifecyclePerson").drop().iterate();
    graph.tx().commit();
    hitsBeforeTx = cache.getTranslationHits();
    missesBeforeTx = cache.getTranslationMisses();
    graphSession().getSchema().dropClass("LifecyclePerson");
    assertThat(graphSession().getTxSchemaState()).isNotNull();
    var txDropped = graph.traversal().V().hasLabel("LifecyclePerson").has("age", 30).asAdmin();
    GremlinToMatchStrategy.instance().apply(txDropped);
    assertThat(TranslatorEquivalenceSupport.countBoundarySteps(txDropped)).isZero();
    assertThat(txDropped.toList()).isEmpty();
    assertThat(cache.getTranslationHits()).isEqualTo(hitsBeforeTx);
    assertThat(cache.getTranslationMisses()).isEqualTo(missesBeforeTx);
    graph.tx().commit();
    assertThat(cache.contains(fp)).isFalse();
    assertThat(cache.containsTranslation(key)).isFalse();
    var dropped = graph.traversal().V().hasLabel("LifecyclePerson").has("age", 30).asAdmin();
    GremlinToMatchStrategy.instance().apply(dropped);
    assertThat(TranslatorEquivalenceSupport.countBoundarySteps(dropped)).isZero();
    assertThat(dropped.toList()).isEmpty();
  }

  /** Schema listener invalidates the cache; no live schema mutation required. */
  @Test
  public void schemaChange_invalidatesCache() {
    graph.addVertex(T.label, "Person", "name", "Alice", "age", 30);
    graph.tx().commit();

    apply(() -> graph.traversal().V().has("age", 30));
    var fp = fingerprint(walk(() -> graph.traversal().V().has("age", P.eq(30))));
    var shapeKey =
        GremlinStepWalker.extractShape(
            graph.traversal().V().has("age", P.eq(30)).asAdmin(), graphSession())
            .key();
    assertThat(GremlinPlanCache.instance(graphSession()).contains(fp)).isTrue();
    assertThat(GremlinPlanCache.instance(graphSession()).containsTranslation(shapeKey)).isTrue();

    var cache = GremlinPlanCache.instance(graphSession());
    var before = cache.getInvalidationCounter();
    cache.onSchemaUpdate(null, "test", null);
    assertThat(cache.getInvalidationCounter()).isGreaterThan(before);
    assertThat(GremlinPlanCache.instance(graphSession()).contains(fp)).isFalse();
    assertThat(GremlinPlanCache.instance(graphSession()).containsTranslation(shapeKey))
        .as("schema invalidation must clear the translation cache as well as the plan cache")
        .isFalse();
  }

  /**
   * First apply of a shape records a plan-cache miss and a translation-cache miss; the second apply
   * of the same shape hits the translation cache and never consults the plan cache. Proof the
   * production {@code apply} path skipped the walker, not silently rebuilt.
   */
  @Test
  public void secondApply_recordsCacheHit() {
    graph.addVertex(T.label, "Person", "name", "Alice", "age", 30);
    graph.tx().commit();

    var cache = GremlinPlanCache.instance(graphSession());
    var hitsBefore = cache.getHits();
    var missesBefore = cache.getMisses();
    var translationHitsBefore = cache.getTranslationHits();
    var translationMissesBefore = cache.getTranslationMisses();

    apply(() -> graph.traversal().V().has("age", 30));
    assertThat(cache.getMisses()).isEqualTo(missesBefore + 1);
    assertThat(cache.getHits()).isEqualTo(hitsBefore);
    assertThat(cache.getTranslationMisses()).isEqualTo(translationMissesBefore + 1);
    assertThat(cache.getTranslationHits()).isEqualTo(translationHitsBefore);

    apply(() -> graph.traversal().V().has("age", 40));
    assertThat(cache.getTranslationHits()).isEqualTo(translationHitsBefore + 1);
    assertThat(cache.getTranslationMisses()).isEqualTo(translationMissesBefore + 1);
    assertThat(cache.getHits())
        .as("a translation-cache hit must not look up the plan cache")
        .isEqualTo(hitsBefore);
    assertThat(cache.getMisses()).isEqualTo(missesBefore + 1);
  }

  /**
   * A committed control traversal populates both caches. After a schema write in the same graph
   * session, a previously cached plan must not be served, and a new traversal must not populate
   * either shared cache or change its counters. Outside the transaction the new shape caches again.
   */
  @Test
  public void schemaTransactionSkipsExistingAndNewPlanAndTranslationEntries() {
    graph.addVertex(T.label, "Person", "name", "Alice", "age", 30);
    graph.tx().commit();

    var session = graphSession();
    var cache = GremlinPlanCache.instance(session);
    var oldFp = fingerprint(walk(() -> graph.traversal().V().hasLabel("Person").has("age", 30)));
    var newFp = fingerprint(walk(() -> graph.traversal().V().hasLabel("Person").has("name", "Alice")
        .has("age", 30)));
    var oldShape = GremlinStepWalker.extractShape(
        graph.traversal().V().hasLabel("Person").has("age", 30).asAdmin(), session).key();
    var newShape = GremlinStepWalker.extractShape(
        graph.traversal().V().hasLabel("Person").has("name", "Alice").has("age", 30).asAdmin(),
        session).key();
    assertThat(sortedNames(apply(() -> graph.traversal().V().hasLabel("Person").has("age", 30))))
        .containsExactly("Alice");
    assertThat(cache.contains(oldFp)).as("the committed traversal must cache its plan").isTrue();
    assertThat(cache.containsTranslation(oldShape))
        .as("the committed traversal must cache its translation").isTrue();
    assertThat(cache.contains(newFp)).isFalse();
    assertThat(cache.containsTranslation(newShape)).isFalse();
    var oldTemplate = cache.peekStored(oldFp);
    var hits = cache.getHits();
    var misses = cache.getMisses();
    var translationHits = cache.getTranslationHits();
    var translationMisses = cache.getTranslationMisses();

    session.getMetadata().getSchema().createClass("TxGremlinOnly");
    assertThat(session.getTxSchemaState()).isNotNull();
    var inTx = graph.traversal().V().hasLabel("Person").has("age", 30).asAdmin();
    GremlinToMatchStrategy.instance().apply(inTx);
    assertThat(inTx.getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
    var txStep = (YTDBMatchPlanStep<?, ?>) inTx.getStartStep();
    var txPlan = txStep.getPlan();
    assertThat(txPlan)
        .as("the tx-local traversal must own a fresh plan, not the shared template")
        .isNotSameAs(oldTemplate);
    assertThat(sortedNames(inTx.toList())).containsExactly("Alice");
    assertThat(txStep.getPlan())
        .as("a fresh tx plan must be owned by the step, not copied as a shared template on open")
        .isSameAs(txPlan);
    assertThat(sortedNames(apply(() -> graph.traversal().V().hasLabel("Person").has("name", "Alice")
        .has("age", 30)))).containsExactly("Alice");
    assertThat(cache.getHits()).isEqualTo(hits);
    assertThat(cache.getMisses()).isEqualTo(misses);
    assertThat(cache.getTranslationHits()).isEqualTo(translationHits);
    assertThat(cache.getTranslationMisses()).isEqualTo(translationMisses);
    assertThat(cache.contains(newFp)).as("the tx-built plan must not leak").isFalse();
    assertThat(cache.containsTranslation(newShape))
        .as("the tx-built translation must not leak").isFalse();

    graph.tx().rollback();
    assertThat(cache.contains(newFp)).isFalse();
    assertThat(cache.containsTranslation(newShape)).isFalse();
    assertThat(sortedNames(apply(() -> graph.traversal().V().hasLabel("Person").has("name", "Alice")
        .has("age", 30)))).containsExactly("Alice");
    assertThat(cache.contains(newFp)).as("outside the schema tx the plan caches again").isTrue();
    assertThat(cache.containsTranslation(newShape))
        .as("outside the schema tx the translation caches again").isTrue();
  }

  /**
   * Direct plan lookups must not return a committed template or record a hit during schema DDL.
   * Direct plan publication must not leave a new entry behind after the transaction rolls back.
   */
  @Test
  public void schemaTransactionSkipsDirectPlanReadsAndWrites() {
    graph.addVertex(T.label, "Person", "name", "Alice", "age", 30);
    graph.tx().commit();
    var session = graphSession();
    var cache = GremlinPlanCache.instance(session);
    var fp = fingerprint(walk(() -> graph.traversal().V().has("age", 30)));
    var newFp = fingerprint(walk(() -> graph.traversal().V().has("name", "Alice")));
    apply(() -> graph.traversal().V().has("age", 30));
    var stored = cache.peekStored(fp);
    assertThat(stored).as("committed control supplies a real plan template").isNotNull();
    assertThat(newFp).isNotEqualTo(fp);
    assertThat(cache.contains(newFp)).isFalse();
    var hits = cache.getHits();
    var misses = cache.getMisses();

    session.getMetadata().getSchema().createClass("TxDirectPlanOnly");
    assertThat(session.getTxSchemaState()).isNotNull();
    assertThat(GremlinPlanCache.template(fp, session)).isNull();
    var ctx = new BasicCommandContext(session);
    assertThat(GremlinPlanCache.get(fp, ctx, session)).isNull();
    cache.putInternal(newFp, stored, session,
        new CacheScope(cache.getInvalidationCounter(), true, session));
    assertThat(cache.contains(newFp)).as("direct tx publication must be refused").isFalse();
    assertThat(cache.getHits()).isEqualTo(hits);
    assertThat(cache.getMisses()).isEqualTo(misses);
    graph.tx().rollback();
    var resumed = graphSession(); // rollback replaces the graph's active session
    assertThat(cache.contains(newFp)).isFalse();
    assertThat(GremlinPlanCache.template(fp, resumed)).isSameAs(stored);
  }

  /**
   * Direct translation reads and writes must bypass the shared map during schema DDL, including
   * decline templates that would otherwise skip the walker altogether.
   */
  @Test
  public void schemaTransactionSkipsDirectTranslationReadsAndWrites() {
    graph.addVertex(T.label, "Person", "name", "Alice", "age", 30);
    graph.tx().commit();
    var session = graphSession();
    var cache = GremlinPlanCache.instance(session);
    var shape = GremlinStepWalker.extractShape(
        graph.traversal().V().has("age", 30).asAdmin(), session).key();
    var newShape = GremlinStepWalker.extractShape(
        graph.traversal().V().has("name", "Alice").asAdmin(), session).key();
    apply(() -> graph.traversal().V().has("age", 30));
    assertThat(cache.containsTranslation(shape)).isTrue();
    assertThat(newShape).isNotEqualTo(shape);
    assertThat(cache.containsTranslation(newShape)).isFalse();
    var translationHits = cache.getTranslationHits();
    var translationMisses = cache.getTranslationMisses();

    session.getMetadata().getSchema().createClass("TxDirectTranslationOnly");
    assertThat(session.getTxSchemaState()).isNotNull();
    assertThat(GremlinPlanCache.getTranslation(shape, session)).isNull();
    GremlinPlanCache.putTranslation(
        newShape, GremlinTranslationTemplate.DECLINE, session,
        new CacheScope(cache.getInvalidationCounter(), true, session));
    assertThat(cache.containsTranslation(newShape))
        .as("direct tx publication must not write a decline template")
        .isFalse();
    assertThat(cache.getTranslationHits()).isEqualTo(translationHits);
    assertThat(cache.getTranslationMisses()).isEqualTo(translationMisses);
    graph.tx().rollback();
    var resumed = graphSession(); // rollback replaces the graph's active session
    assertThat(cache.containsTranslation(newShape)).isFalse();
    assertThat(GremlinPlanCache.getTranslation(shape, resumed)).isNotNull();
  }

  /**
   * Even if the counted lookup refuses a stored template, the uncounted peek after planning must
   * not replace a tx-built plan with the stale stored instance of the same fingerprint.
   */
  @Test
  public void schemaTransactionBuildPlanDoesNotPeekStoredTemplate() {
    graph.addVertex(T.label, "Person", "name", "Alice", "age", 30);
    graph.tx().commit();
    var session = graphSession();
    var cache = GremlinPlanCache.instance(session);
    var translation = walk(() -> graph.traversal().V().has("age", 30));
    var fp = fingerprint(translation);
    apply(() -> graph.traversal().V().has("age", 30));
    var stored = cache.peekStored(fp);
    assertThat(stored).isNotNull();
    var hits = cache.getHits();
    var misses = cache.getMisses();

    session.getMetadata().getSchema().createClass("TxPeekOnly");
    var txPlan = GremlinToMatchStrategy.buildPlanEntry(session, translation,
        new CacheScope(cache.getGeneration(), false, session)).value;
    assertThat(txPlan).as("the tx builder must not return the uncounted stored plan")
        .isNotSameAs(stored);
    assertThat(cache.getHits()).isEqualTo(hits);
    assertThat(cache.getMisses()).isEqualTo(misses);
    txPlan.close();
    graph.tx().rollback();
  }

  /**
   * A committed union stores each child under its own fingerprint. Compiling a union with a new
   * child during schema DDL must neither publish that child nor evict or replace the committed
   * children. The tx-local subclass test below pins that committed children are not served.
   */
  @Test
  public void schemaTransactionSkipsCachedUnionChildPlans() {
    var alice = graph.addVertex(T.label, "Person", "name", "Alice");
    var bob = graph.addVertex(T.label, "Person", "name", "Bob");
    alice.addEdge("knows", bob);
    graph.tx().commit();

    var cache = GremlinPlanCache.instance(graphSession());
    var translation = walk(() -> graph.traversal().V()
        .union(__.out("knows"), __.in("knows")));
    assertThat(translation.isMultiPlan()).isTrue();
    assertThat(translation.childPlans()).hasSize(2);
    var childFingerprints = translation.childPlans().stream()
        .map(child -> GremlinPlanFingerprint.fingerprint(child.inputs(), translation.shaping()))
        .toList();
    assertThat(childFingerprints).doesNotHaveDuplicates();
    for (var fp : childFingerprints) {
      assertThat(cache.contains(fp)).isFalse();
    }
    var committed = graph.traversal().V().union(__.out("knows"), __.in("knows")).asAdmin();
    GremlinToMatchStrategy.instance().apply(committed);
    assertThat(committed.getStartStep()).isInstanceOf(MultiPlanMatchStep.class);
    assertThat(sortedNames(committed.toList())).containsExactly("Alice", "Bob");
    var misses = cache.getMisses();
    assertThat(misses).as("the committed union must cache child plans").isGreaterThan(0);
    var storedChildren = childFingerprints.stream().map(cache::peekStored).toList();
    for (var stored : storedChildren) {
      assertThat(stored)
          .as("the committed union must actually store each child, not merely look it up")
          .isNotNull();
    }
    var hits = cache.getHits();
    var translationHits = cache.getTranslationHits();
    var translationMisses = cache.getTranslationMisses();

    graphSession().getMetadata().getSchema().createClass("TxUnionOnly");
    var newTranslation = walk(() -> graph.traversal().V()
        .union(__.out("knows"), __.in("knows"), __.out("likes")));
    var newChild = newTranslation.childPlans().get(2);
    var newChildFp = GremlinPlanFingerprint.fingerprint(
        newChild.inputs(), newTranslation.shaping());
    assertThat(childFingerprints).doesNotContain(newChildFp);
    assertThat(cache.contains(newChildFp)).isFalse();
    var inTx = graph.traversal().V().union(__.out("knows"), __.in("knows"),
        __.out("likes")).asAdmin();
    GremlinToMatchStrategy.instance().apply(inTx);
    assertThat(inTx.getStartStep()).isInstanceOf(MultiPlanMatchStep.class);
    var txChildren = ((MultiPlanMatchStep<?, ?>) inTx.getStartStep()).getPlans();
    assertThat(txChildren).hasSize(3);
    assertThat(sortedNames(inTx.toList())).containsExactly("Alice", "Bob");
    for (var i = 0; i < childFingerprints.size(); i++) {
      assertThat(cache.peekStored(childFingerprints.get(i)))
          .as("tx compilation must neither evict nor replace committed child " + i)
          .isSameAs(storedChildren.get(i));
    }
    assertThat(cache.contains(newChildFp))
        .as("a new tx-only union child must not publish its plan")
        .isFalse();
    assertThat(cache.getHits()).isEqualTo(hits);
    assertThat(cache.getMisses()).isEqualTo(misses);
    assertThat(cache.getTranslationHits()).isEqualTo(translationHits);
    assertThat(cache.getTranslationMisses()).isEqualTo(translationMisses);
    graph.tx().rollback();
  }

  /**
   * A committed union caches child plans with the current polymorphic scan set. A tx-local Person
   * subclass adds a provisional collection to that set. Each fresh child must see its new vertex,
   * while a stored child served through any number of copies would miss it. Both the query result
   * and the unchanged stored templates pin the schema-transaction cache boundary.
   */
  @Test
  public void schemaTransactionUnionChildrenScanTxLocalSubclassRecords() {
    graph.addVertex(T.label, "Person", "name", "Alice", "age", 30);
    graph.addVertex(T.label, "Person", "name", "Bob", "age", 40);
    graph.tx().commit();

    var cache = GremlinPlanCache.instance(graphSession());
    var translation = walk(() -> graph.traversal().V()
        .union(__.has("name", "Alice"), __.has("age", 40)));
    assertThat(translation.isMultiPlan()).isTrue();
    var childFingerprints = translation.childPlans().stream()
        .map(child -> GremlinPlanFingerprint.fingerprint(child.inputs(), translation.shaping()))
        .toList();
    assertThat(childFingerprints).hasSize(2).doesNotHaveDuplicates();
    var committed = graph.traversal().V()
        .union(__.has("name", "Alice"), __.has("age", 40)).asAdmin();
    GremlinToMatchStrategy.instance().apply(committed);
    assertThat(committed.getStartStep()).isInstanceOf(MultiPlanMatchStep.class);
    assertThat(sortedNames(committed.toList())).containsExactly("Alice", "Bob");
    var storedChildren = childFingerprints.stream().map(cache::peekStored).toList();
    assertThat(storedChildren).doesNotContainNull();
    var hits = cache.getHits();
    var misses = cache.getMisses();

    var session = graphSession();
    var schema = session.getMetadata().getSchema();
    schema.createClass("TxUnionPerson", schema.getClass("Person"));
    assertThat(session.getTxSchemaState()).isNotNull();
    // graph.addVertex would resolve the label through a separate session, which cannot see the
    // tx-local class. Create the vertex through this session's transaction instead.
    var txVertex = session.getActiveTransaction().newVertex("TxUnionPerson");
    txVertex.setProperty("name", "Alice");
    txVertex.setProperty("age", 40);
    for (var i = 0; i < childFingerprints.size(); i++) {
      assertThat(cache.peekStored(childFingerprints.get(i)))
          .as("the stored child " + i + " must survive the tx setup, or nothing could be served")
          .isSameAs(storedChildren.get(i));
    }

    var inTx = graph.traversal().V()
        .union(__.has("name", "Alice"), __.has("age", 40)).asAdmin();
    GremlinToMatchStrategy.instance().apply(inTx);
    assertThat(inTx.getStartStep()).isInstanceOf(MultiPlanMatchStep.class);
    var rows = inTx.toList();
    var txRows = rows.stream()
        .map(Vertex.class::cast)
        .filter(v -> "Alice".equals(v.value("name")) && Integer.valueOf(40).equals(v.value("age")))
        .count();
    assertThat(txRows)
        .as("each union child must scan the tx-local subclass collection; a miss means a stored"
            + " pre-transaction child plan was served")
        .isEqualTo(2);
    assertThat(sortedNames(rows)).containsExactly("Alice", "Alice", "Alice", "Bob");
    assertThat(cache.getHits()).isEqualTo(hits);
    assertThat(cache.getMisses()).isEqualTo(misses);
    for (var i = 0; i < childFingerprints.size(); i++) {
      assertThat(cache.peekStored(childFingerprints.get(i)))
          .as("tx compilation must neither evict nor replace committed child " + i)
          .isSameAs(storedChildren.get(i));
    }
    graph.tx().rollback();
  }

  /**
   * Cold rebuild (after invalidate) and a subsequent cache hit return the same multiset for the
   * same predicate value — plan reuse must not change Gremlin results.
   */
  @Test
  public void cacheHit_sameResultsAsColdRebuild() {
    graph.addVertex(T.label, "Person", "name", "Alice", "age", 30);
    graph.addVertex(T.label, "Person", "name", "Bob", "age", 40);
    graph.addVertex(T.label, "Person", "name", "Carol", "age", 30);
    graph.tx().commit();

    var cache = GremlinPlanCache.instance(graphSession());
    var cold = sortedNames(apply(() -> graph.traversal().V().has("age", 30)));
    assertThat(cold).containsExactly("Alice", "Carol");

    cache.invalidate();
    var rebuilt = sortedNames(apply(() -> graph.traversal().V().has("age", 30)));
    assertThat(rebuilt).isEqualTo(cold);

    var hitsBefore = cache.getTranslationHits();
    var warm = sortedNames(apply(() -> graph.traversal().V().has("age", 30)));
    assertThat(cache.getTranslationHits()).isEqualTo(hitsBefore + 1);
    assertThat(warm).isEqualTo(cold);
  }

  /**
   * A count plan carries the non-cacheable {@code CountFromClassStep}, so it must never be cached:
   * a second apply of {@code g.V().count()} records another miss, not a hit. Guards the security fix
   * — caching the plan would replay a build-time security-policy decision on another session and
   * disclose a class's true count past a row-hiding READ policy (see {@code CountFromClassStep}).
   */
  @Test
  public void countPlan_notCached_secondApplyIsMiss() {
    graph.addVertex(T.label, "Person", "name", "Alice");
    graph.tx().commit();

    var cache = GremlinPlanCache.instance(graphSession());
    var hitsBefore = cache.getHits();
    var missesBefore = cache.getMisses();
    var translationHitsBefore = cache.getTranslationHits();
    var translationMissesBefore = cache.getTranslationMisses();

    apply(() -> graph.traversal().V().count());
    apply(() -> graph.traversal().V().count());

    assertThat(cache.getHits()).isEqualTo(hitsBefore);
    assertThat(cache.getMisses()).isEqualTo(missesBefore + 2);
    assertThat(cache.getTranslationHits())
        .as("a non-cacheable count plan must not be stored as a translation template")
        .isEqualTo(translationHitsBefore);
    assertThat(cache.getTranslationMisses()).isEqualTo(translationMissesBefore + 2);
  }

  /**
   * Concurrent {@code contains()} / {@code invalidate()} against one shared {@link GremlinPlanCache}
   * must never throw and must keep the lifetime hit/miss counters non-negative. Eight threads start
   * together on a {@link CyclicBarrier} to maximise interleaving; two of them also invalidate
   * periodically while the rest only read. Only the thread-safe cache is touched off-thread (Guava
   * cache + {@code LongAdder} counters + {@code AtomicLong} timestamp) — the seed, the plan
   * population, and the fingerprint are computed on the main thread first, because the graph session
   * is thread-affine and cannot be driven from worker threads. This complements the {@code
   * buildPlan} concurrent-invalidation guard by pinning that the cache structure itself is safe
   * under a read/invalidate race. Mirrors {@code YqlExecutionPlanCacheTest#testConcurrentAccess}.
   */
  @Test
  public void concurrentContainsAndInvalidate_neverThrowsAndKeepsCountersNonNegative()
      throws InterruptedException {
    graph.addVertex(T.label, "Person", "name", "Alice", "age", 30);
    graph.tx().commit();
    var cache = GremlinPlanCache.instance(graphSession());
    // Populate the cache so contains() has a live entry to race with invalidate().
    apply(() -> graph.traversal().V().has("age", 30));
    var fp = fingerprint(walk(() -> graph.traversal().V().has("age", P.eq(30))));

    var threadCount = 8;
    var iterations = 500;
    var barrier = new CyclicBarrier(threadCount);
    var done = new CountDownLatch(threadCount);
    var firstError = new AtomicReference<Throwable>();

    for (var t = 0; t < threadCount; t++) {
      var invalidator = t < 2; // two threads also invalidate; the remaining six only read
      var worker = new Thread(() -> {
        try {
          barrier.await(); // release all threads at once
          for (var i = 0; i < iterations; i++) {
            cache.contains(fp);
            if (cache.getHits() < 0 || cache.getMisses() < 0) {
              throw new AssertionError("cache counters went negative under concurrency");
            }
            if (invalidator && (i % 50) == 0) {
              cache.invalidate();
            }
          }
        } catch (Throwable e) {
          firstError.compareAndSet(null, e);
        } finally {
          done.countDown();
        }
      });
      worker.start();
    }

    assertThat(done.await(30, TimeUnit.SECONDS))
        .as("all cache-concurrency workers must finish within 30s")
        .isTrue();
    assertThat(firstError.get())
        .as("no worker thread may throw during concurrent contains()/invalidate()")
        .isNull();
    assertThat(cache.getHits()).isGreaterThanOrEqualTo(0);
    assertThat(cache.getMisses()).isGreaterThanOrEqualTo(0);
  }

  /** Ordered MATCH translations reuse closed templates and open private copies on both calls. */
  @Test
  public void indexOrderedPlansReuseClosedTemplatesAndPrivateCopies() {
    seedOrderedGraph();
    var supplier = orderedTraversal();
    var translation = walk(supplier);
    var fp = fingerprint(translation);
    var cache = GremlinPlanCache.instance(graphSession());
    var shape = GremlinStepWalker.extractShape(supplier.get().asAdmin(), graphSession()).key();
    var hits = cache.getHits();
    var translationHits = cache.getTranslationHits();
    List<?> expected;
    support.setTranslatorEnabled(false);
    try {
      expected = supplier.get().toList().stream().map(v -> v.id().toString()).toList();
    } finally {
      support.setTranslatorEnabled(true);
    }
    for (var i = 0; i < 2; i++) {
      var traversal = supplier.get().asAdmin();
      GremlinToMatchStrategy.instance().apply(traversal);
      assertThat(traversal.getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
      var boundary = (YTDBMatchPlanStep<?, ?>) traversal.getStartStep();
      var eager = boundary.getPlan();
      assertThat(eager.canBeCached()).isTrue();
      assertThat(eager.getSteps()).anyMatch(IndexOrderedEdgeStep.class::isInstance);
      assertThat(cache.peekStored(fp)).isSameAs(eager);
      assertThat(traversal.toList().stream().map(v -> v.id().toString()).toList())
          .isEqualTo(expected);
      assertThat(boundary.getPlan()).isNotSameAs(eager);
      assertThat(cache.contains(fp)).isTrue();
      assertThat(cache.containsTranslation(shape)).isTrue();
    }
    assertThat(cache.getHits()).isEqualTo(hits);
    assertThat(cache.getTranslationHits()).isEqualTo(translationHits + 1);
    // Ordinary ORDER BY uses the same cache permission.
    var plain = walk(() -> graph.traversal().V().hasLabel("Tgt").order().by("name"));
    apply(() -> graph.traversal().V().hasLabel("Tgt").order().by("name"));
    assertThat(cache.contains(fingerprint(plain))).isTrue();
  }

  /** Ordered union children copy shared builder templates and preserve both result sequences. */
  @Test
  public void multiPlanOrderedChildrenCopySharedTemplatesAndMatchSinglePlanResults() {
    seedOrderedGraph();
    var single = walk(orderedTraversal());
    var child = new GremlinToMatchTranslator.TranslationResult.ChildPlan(single.inputs(),
        single.inputParameters(), true);
    var multi = GremlinToMatchTranslator.TranslationResult.multiPlan(List.of(child, child),
        List.of(), single.boundaryAlias(), single.outputType(), single.returnClass(),
        single.shaping());
    var built = new ArrayList<InternalExecutionPlan>();
    var strategy = new GremlinToMatchStrategy(t -> multi, (db, translation, start) -> {
      var entry = GremlinToMatchStrategy.buildPlanEntry(db, translation, start);
      built.add(entry.value);
      return entry;
    });
    var traversal = graph.traversal().V().hasLabel("Src").asAdmin();
    strategy.apply(traversal);
    assertThat(traversal.getStartStep()).isInstanceOf(MultiPlanMatchStep.class);
    var plans = ((MultiPlanMatchStep<?, ?>) traversal.getStartStep()).getPlans();
    assertThat(plans).hasSize(2);
    for (var i = 0; i < plans.size(); i++) {
      assertThat(plans.get(i)).isNotSameAs(built.get(i));
      assertThat(plans.get(i).getContext().getParent()).isNull();
      assertThat(plans.get(i).getSteps()).anyMatch(IndexOrderedEdgeStep.class::isInstance);
    }
    var expected = new ArrayList<>(sortedNames(apply(orderedTraversal())));
    expected.addAll(new ArrayList<>(expected));
    expected.sort(String::compareTo);
    assertThat(sortedNames(traversal.toList())).isEqualTo(expected);
    assertThat(GremlinPlanCache.instance(graphSession()).contains(fingerprint(single))).isTrue();
  }

  /** Cacheable subquery children reach the multi-plan boundary without replacing builder instances. */
  @Test
  public void multiPlanSubqueryOrderedChildrenKeepBuilderInstances() {
    assertNestedOrderedChildrenKeepBuilderInstances(
        (ordered, ctx) -> new SubQueryStep(ordered, ctx, ctx, false));
  }

  /** Cacheable Cartesian product children keep their nested ordered plans without private copies. */
  @Test
  public void multiPlanCartesianOrderedChildrenKeepBuilderInstances() {
    assertNestedOrderedChildrenKeepBuilderInstances((ordered, ctx) -> {
      var product = new CartesianProductStep(ctx, false);
      product.addSubPlan(ordered);
      return product;
    });
  }

  private void assertNestedOrderedChildrenKeepBuilderInstances(
      java.util.function.BiFunction<InternalExecutionPlan, BasicCommandContext,
          ExecutionStepInternal> wrap) {
    seedOrderedGraph();
    var single = walk(orderedTraversal());
    var child = new GremlinToMatchTranslator.TranslationResult.ChildPlan(single.inputs(),
        single.inputParameters(), true);
    var multi = GremlinToMatchTranslator.TranslationResult.multiPlan(List.of(child, child),
        List.of(), single.boundaryAlias(), single.outputType(), single.returnClass(),
        single.shaping());
    var built = new ArrayList<InternalExecutionPlan>();
    var strategy = new GremlinToMatchStrategy(t -> multi, (db, translation, start) -> {
      var entry = GremlinToMatchStrategy.buildPlanEntry(db, translation, start);
      assertThat(entry.sharedPlanTemplate).isTrue();
      assertThat(entry.value.getSteps()).anyMatch(IndexOrderedEdgeStep.class::isInstance);
      var ctx = new BasicCommandContext(db);
      var outer = new SelectExecutionPlan(ctx);
      // The builder owns the wrapper and the nested execution copy.
      outer.chain(wrap.apply(entry.value.copy(ctx), ctx));
      assertThat(outer.canBeCached()).isTrue();
      assertThat(outer.getSteps()).noneMatch(IndexOrderedEdgeStep.class::isInstance);
      built.add(outer);
      return GremlinPlanCache.Entry.owned(outer, start.generation);
    });
    var traversal = graph.traversal().V().hasLabel("Src").asAdmin();
    strategy.apply(traversal);
    assertThat(traversal.getStartStep()).isInstanceOf(MultiPlanMatchStep.class);
    var plans = ((MultiPlanMatchStep<?, ?>) traversal.getStartStep()).getPlans();
    assertThat(built).hasSize(2);
    assertThat(plans).hasSize(2);
    for (var i = 0; i < plans.size(); i++) {
      assertThat(plans.get(i)).as("nested ordered child %s keeps builder identity", i)
          .isSameAs(built.get(i));
    }
    var expected = new ArrayList<>(sortedNames(apply(orderedTraversal())));
    expected.addAll(new ArrayList<>(expected));
    expected.sort(String::compareTo);
    assertThat(sortedNames(traversal.toList())).isEqualTo(expected);
  }

  /** Real nested ordered subquery and product plans publish closed copies without EXPLAIN changes. */
  @Test
  public void nestedIndexOrderedPlansPublishPrivateCopies() {
    seedOrderedGraph();
    var db = graphSession();
    var cache = GremlinPlanCache.instance(db);
    var ctx = new BasicCommandContext(db);
    var ordered = GremlinToMatchStrategy.buildPlanEntry(db, walk(orderedTraversal()),
        new CacheScope(cache.getGeneration(), false, db)).value;
    var product = new CartesianProductStep(ctx, false);
    product.addSubPlan(ordered);
    var subquery = new SubQueryStep(ordered, ctx, ctx, false);
    for (var step : List.of(product, subquery)) {
      var outer = new SelectExecutionPlan(ctx);
      outer.chain(step);
      assertThat(outer.canBeCached()).isTrue();
      var explain = outer.prettyPrint(0, 2);
      var key = "nested-" + step.getClass().getSimpleName();
      cache.putInternal(key, outer, db, new CacheScope(cache.getGeneration(), true, db));
      var stored = cache.peekStored(key);
      assertThat(stored).isNotNull().isNotSameAs(outer);
      assertThat(cache.peekStored(key)).isSameAs(stored);
      assertThat(stored.prettyPrint(0, 2)).isEqualTo(explain);
      var copy = GremlinPlanCache.get(key, new BasicCommandContext(db), db);
      assertThat(copy).isNotSameAs(stored);
      copy.close();
    }
    ordered.close();
  }

  private void seedOrderedGraph() {
    session.activateOnCurrentThread();
    var target = session.createVertexClass("Tgt");
    target.createProperty("score", PropertyType.INTEGER)
        .createIndex(SchemaClass.INDEX_TYPE.NOTUNIQUE);
    session.createVertexClass("Src");
    session.createEdgeClass("LINK");
    var source = graph.addVertex(T.label, "Src", "name", "source");
    for (var i = 0; i < 40; i++) {
      source.addEdge("LINK", graph.addVertex(T.label, "Tgt", "score", i % 7, "name", "n" + i));
    }
    graph.tx().commit();
  }

  private java.util.function.Supplier<
      org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal<Vertex, Vertex>>
      orderedTraversal() {
    return () -> graph.traversal().V().hasLabel("Src").out("LINK").hasLabel("Tgt")
        .order().by("score");
  }

  /** A timeout flip invalidates once before the generation is captured, then a warm hit stays warm. */
  @Test
  public void changedTimeoutThenSameShapeTwiceHasOnePlanMiss() {
    graph.addVertex(T.label, "Person", "name", "Alice", "age", 30);
    graph.tx().commit();
    var config = graphSession().getConfiguration();
    var old = config.getValueAsLong(GlobalConfiguration.COMMAND_TIMEOUT);
    var cache = GremlinPlanCache.instance(graphSession());
    try {
      config.setValue(GlobalConfiguration.COMMAND_TIMEOUT, old + 1);
      var generation = cache.getInvalidationCounter();
      var misses = cache.getMisses();
      var translationHits = cache.getTranslationHits();
      // Apply without executing: this test counts cache/planner lookups, not result projection.
      var first = graph.traversal().V().has("age", 30).asAdmin();
      GremlinToMatchStrategy.instance().apply(first);
      assertThat(first.getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
      var second = graph.traversal().V().has("age", 40).asAdmin();
      GremlinToMatchStrategy.instance().apply(second);
      assertThat(second.getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
      assertThat(cache.getInvalidationCounter()).isEqualTo(generation + 1);
      assertThat(cache.getMisses()).as("one cold planner lookup, not two").isEqualTo(misses + 1);
      assertThat(cache.getTranslationHits()).isEqualTo(translationHits + 1);
    } finally {
      config.setValue(GlobalConfiguration.COMMAND_TIMEOUT, old);
    }
  }

  /** A store before invalidation is cleared, while a late store removes its own stale entry. */
  @Test
  public void translationStoreBeforeAndAfterInvalidationNeverServesOldGeneration() {
    var session = graphSession();
    var cache = GremlinPlanCache.instance(session);
    cache.prepare(session);
    var old = cache.getInvalidationCounter();
    cache.putTranslationInternal(translationKey("before"), GremlinTranslationTemplate.DECLINE,
        session, new CacheScope(old, true, session));
    assertThat(cache.getTranslationInternal(translationKey("before"), session,
        new CacheScope(old, true, session))).isNotNull();
    cache.invalidate();
    assertThat(cache.containsTranslation(translationKey("before"))).isFalse();
    cache.putTranslationInternal(translationKey("after"), GremlinTranslationTemplate.DECLINE,
        session, new CacheScope(old, true, session));
    assertThat(cache.containsTranslation(translationKey("after"))).isFalse();
    cache.putTranslationInternal(translationKey("after"), GremlinTranslationTemplate.DECLINE,
        session, new CacheScope(cache.getInvalidationCounter(), true, session));
    assertThat(cache.containsTranslation(translationKey("after"))).isTrue();
    assertThat(cache.getTranslationInternal(translationKey("after"), session,
        new CacheScope(old, true, session)))
        .as("old bindings must reject even a new live entry").isNull();
  }

  /**
   * A reader that captured an older generation rejects translation and plan entries published
   * after real schema DDL. The park is the reader's first translation-cache lookup after
   * generation capture and before that lookup returns. QuerySafetyAdmission refuses anonymous
   * {@link P} subclasses, so the old getValue harvest park is no longer reachable on apply.
   */
  @Test
  public void parkedReaderRejectsNewEntryAfterInvalidation() throws Exception {
    graph.addVertex(T.label, "Person", "name", "Alice", "age", 30);
    graph.tx().commit();
    var session = graphSession();
    var cache = org.mockito.Mockito.spy(GremlinPlanCache.instance(session));
    var shape = GremlinStepWalker.extractShape(
        graph.traversal().V().has("age", 30).has("age", 30).asAdmin(), session).key();
    var fp = fingerprint(walk(() -> graph.traversal().V().has("age", 30).has("age", 30)));
    var readerParked = new CountDownLatch(1);
    var writerDone = new CountDownLatch(1);
    var armLookups = new java.util.concurrent.atomic.AtomicBoolean();
    var parkedOnce = new java.util.concurrent.atomic.AtomicBoolean();
    var readerThread = Thread.currentThread();
    org.mockito.Mockito.doAnswer(invocation -> {
      // Only the armed reader parks, and only once. The writer must keep moving.
      if (armLookups.get()
          && Thread.currentThread() == readerThread
          && parkedOnce.compareAndSet(false, true)) {
        readerParked.countDown();
        awaitLatch(writerDone);
      }
      return invocation.callRealMethod();
      // apply() looks up through getTranslationEntry. getTranslationInternal calls that
      // method, so a spy on the wrapper never sees the reader.
    }).when(cache).getTranslationEntry(org.mockito.ArgumentMatchers.any(),
        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(CacheScope.class));
    // Ordinary predicates pass QuerySafetyAdmission; values stay out of the structural key.
    var reader = graph.traversal().V().has("age", 30).has("age", 30).asAdmin();
    var failure = new AtomicReference<Throwable>();
    var worker = new Thread(() -> {
      try {
        awaitLatch(readerParked);
        // Real committed schema DDL, not a direct call to the cache listener.
        var tx = (YTDBTransaction) graph.tx();
        tx.readWrite();
        tx.getDatabaseSession().getMetadata().getSchema().createClass("ReaderNewSchema");
        tx.commit();
        var fresh = graph.traversal().V().has("age", 40).has("age", 40).asAdmin();
        ForceMatchTranslationRule.callWithMatch(() -> {
          GremlinToMatchStrategy.instance().apply(fresh);
          return null;
        });
        assertThat(fresh.getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
        assertThat(cache.containsTranslation(shape)).isTrue();
        assertThat(cache.contains(fp)).isTrue();
      } catch (Throwable t) {
        failure.set(t);
      } finally {
        writerDone.countDown();
      }
    }, "parked-reader-writer");
    var translationMisses = cache.getTranslationMisses();
    var planMisses = cache.getMisses();
    var before = cache.getInvalidationCounter();
    worker.start();
    try (var caches = org.mockito.Mockito.mockStatic(GremlinPlanCache.class,
        org.mockito.Mockito.CALLS_REAL_METHODS)) {
      caches.when(() -> GremlinPlanCache.instance(org.mockito.ArgumentMatchers.any()))
          .thenReturn(cache);
      try {
        armLookups.set(true);
        GremlinToMatchStrategy.instance().apply(reader);
      } finally {
        writerDone.countDown();
        worker.join(TimeUnit.SECONDS.toMillis(10));
      }
    }
    assertThat(worker.isAlive()).isFalse();
    assertThat(failure.get()).isNull();
    assertThat(parkedOnce.get()).isTrue();
    assertThat(cache.getInvalidationCounter()).isGreaterThan(before);
    assertThat(reader.getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
    assertThat(cache.getTranslationMisses()).isEqualTo(translationMisses + 2);
    assertThat(cache.getMisses()).isEqualTo(planMisses + 2);
  }

  /** Readers reject stale publications, then writers physically remove their own holders. */
  @Test
  public void readersRejectPublishedStaleEntriesBeforeCleanup() {
    var session = graphSession();
    var cache = GremlinPlanCache.instance(session);
    var old = cache.getInvalidationCounter();
    cache.invalidate();
    var plan = mock(InternalExecutionPlan.class);
    when(plan.canBeCached()).thenReturn(true);
    when(plan.copy(any())).thenAnswer(invocation -> mock(InternalExecutionPlan.class));
    cache.afterPlanPublication = () -> {
      assertThat(cache.size()).isEqualTo(1);
      assertThat(cache.planEntry("pending", session, new CacheScope(old, true, session))).isNull();
    };
    cache.afterTranslationPublication = () -> {
      assertThat(cache.containsTranslation(translationKey("pending"))).isFalse();
      assertThat(cache.getTranslationInternal(translationKey("pending"), session,
          new CacheScope(old, true, session))).isNull();
    };
    try {
      cache.putInternal("pending", plan, session, new CacheScope(old, true, session));
      assertThat(cache.size()).as("stale physical holder is removed").isZero();
      cache.putTranslationInternal(translationKey("pending"), GremlinTranslationTemplate.DECLINE,
          session, new CacheScope(old, true, session));
      assertThat(rawTranslationContains(cache, "pending"))
          .as("stale translation holder is removed").isFalse();
    } finally {
      cache.afterPlanPublication = null;
      cache.afterTranslationPublication = null;
    }
    assertThat(cache.contains("pending")).isFalse();
    assertThat(cache.containsTranslation(translationKey("pending"))).isFalse();
  }

  /** The real strategy carries a plan hit's generation into its translation publication. */
  @Test
  public void stalePlanCopiedIntoTranslationKeepsPlanGeneration() {
    graph.addVertex(T.label, "Person", "age", 30);
    graph.tx().commit();
    var session = graphSession();
    var cache = GremlinPlanCache.instance(session);
    var translation = walk(() -> graph.traversal().V().has("age", 30));
    var shape = GremlinStepWalker.extractShape(
        graph.traversal().V().has("age", 30).asAdmin(), session).key();
    var generation = cache.getInvalidationCounter();
    var seeded = GremlinToMatchStrategy.buildPlanEntry(session, translation,
        new CacheScope(generation, true, session));
    assertThat(cache.peekStored(fingerprint(translation))).isSameAs(seeded.value);
    assertThat(cache.containsTranslation(shape)).isFalse();
    var planHits = cache.getHits();
    var reachedPublication = new java.util.concurrent.atomic.AtomicBoolean();
    var builder = new GremlinToMatchStrategy.MatchPlanBuilder() {
      @Override
      public GremlinPlanCache.Entry<InternalExecutionPlan> buildPlanEntry(
          com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded db,
          GremlinToMatchTranslator.TranslationResult result,
          GremlinToMatchStrategy.CacheScope captured) {
        return GremlinToMatchStrategy.buildPlanEntry(db, result, captured);
      }
    };
    var strategy = new GremlinToMatchStrategy(t -> translation, builder, true,
        GremlinToMatchStrategy::assertAgreement, () -> {
          reachedPublication.set(true);
          assertThat(cache.contains(fingerprint(translation)))
              .as("the plan-cache hit still exists when the strategy selects copy-on-open")
              .isTrue();
          cache.onSchemaUpdate(null, "after-plan-hit", null);
        });
    var reader = graph.traversal().V().has("age", 40).asAdmin();
    strategy.apply(reader);
    assertThat(reader.getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
    assertThat(reachedPublication.get()).isTrue();
    assertThat(cache.getHits()).isEqualTo(planHits + 1);
    assertThat(cache.containsTranslation(shape)).isFalse();
    assertThat(cache.getTranslationInternal(shape, session,
        new CacheScope(cache.getInvalidationCounter(), true, session)))
        .isNull();
  }

  /** A builder parked inside copy publishes only after invalidation and removes its old entry. */
  @Test
  public void planStoreDuringInvalidationRemovesOnlyItsOwnPublication() throws Exception {
    var session = graphSession();
    var cache = GremlinPlanCache.instance(session);
    cache.prepare(session);
    var captured = cache.getInvalidationCounter();
    var copying = new CountDownLatch(1);
    var invalidated = new CountDownLatch(1);
    var plan = mock(InternalExecutionPlan.class);
    when(plan.canBeCached()).thenReturn(true);
    when(plan.copy(any())).thenAnswer(invocation -> {
      copying.countDown();
      awaitLatch(invalidated);
      return mock(InternalExecutionPlan.class);
    });
    var worker = new Thread(() -> {
      awaitLatch(copying);
      cache.invalidate();
      invalidated.countDown();
    });
    worker.start();
    try {
      cache.putInternal("parked", plan, session, new CacheScope(captured, true, session));
      assertThat(cache.contains("parked")).isFalse();
      assertThat(cache.getInvalidationCounter()).isEqualTo(captured + 1);
    } finally {
      copying.countDown();
      invalidated.countDown();
      worker.join(TimeUnit.SECONDS.toMillis(10));
    }
    assertThat(worker.isAlive()).isFalse();
    // Force a late builder to publish under the old generation, then show that a fresh
    // builder can publish this same fingerprint without being removed by that stale store.
    cache.putInternal("parked", plan, session, new CacheScope(captured, true, session));
    assertThat(cache.contains("parked")).isFalse();
    var fresh = cache.getInvalidationCounter();
    cache.putInternal("parked", plan, session, new CacheScope(fresh, true, session));
    assertThat(cache.contains("parked")).isTrue();
    assertThat(cache.planEntry("parked", session, new CacheScope(captured, true, session)))
        .isNull();
    assertThat(cache.planEntry("parked", session, new CacheScope(fresh, true, session)))
        .isNotNull();
  }

  /** A stale plan writer cannot remove a replacement published between its put and its check. */
  @Test
  public void stalePlanCleanupPreservesReplacement() {
    var session = graphSession();
    var cache = GremlinPlanCache.instance(session);
    var old = cache.getInvalidationCounter();
    cache.invalidate();
    var fresh = cache.getInvalidationCounter();
    var plan = mock(InternalExecutionPlan.class);
    when(plan.canBeCached()).thenReturn(true);
    when(plan.copy(any())).thenAnswer(invocation -> mock(InternalExecutionPlan.class));
    var replacement = new AtomicReference<InternalExecutionPlan>();
    cache.afterPlanPublication = () -> {
      cache.afterPlanPublication = null;
      // A is published with the old generation. B replaces it before A's guarded removal.
      assertThat(cache.size()).isEqualTo(1);
      cache.putInternal("replacement", plan, session, new CacheScope(fresh, true, session));
      replacement.set(cache.peekStored("replacement"));
    };
    try {
      cache.putInternal("replacement", plan, session, new CacheScope(old, true, session));
      assertThat(cache.peekStored("replacement")).isSameAs(replacement.get());
      assertThat(
          cache.planEntry("replacement", session, new CacheScope(fresh, true, session)).value)
          .isSameAs(replacement.get());
    } finally {
      cache.afterPlanPublication = null;
    }
  }

  /** A Decline payload is shared, but stale cleanup compares publication holders by identity. */
  @Test
  public void staleDeclineCleanupPreservesFreshDecline() {
    var session = graphSession();
    var cache = GremlinPlanCache.instance(session);
    var old = cache.getInvalidationCounter();
    cache.invalidate();
    var fresh = cache.getInvalidationCounter();
    cache.afterTranslationPublication = () -> {
      cache.afterTranslationPublication = null;
      assertThat(cache.containsTranslation(translationKey("decline"))).isFalse();
      cache.putTranslationInternal(translationKey("decline"), GremlinTranslationTemplate.DECLINE,
          session, new CacheScope(fresh, true, session));
    };
    try {
      cache.putTranslationInternal(translationKey("decline"), GremlinTranslationTemplate.DECLINE,
          session, new CacheScope(old, true, session));
      assertThat(cache.containsTranslation(translationKey("decline"))).isTrue();
      assertThat(cache.getTranslationInternal(translationKey("decline"), session,
          new CacheScope(fresh, true, session)))
          .isSameAs(GremlinTranslationTemplate.DECLINE);
    } finally {
      cache.afterTranslationPublication = null;
    }
  }

  /** Stale stores remove their holders while invalidation is paused before either map clear. */
  @Test
  public void storesDuringPausedInvalidationCannotLeaveOldEntries() throws Exception {
    var session = graphSession();
    var cache = GremlinPlanCache.instance(session);
    var old = cache.getInvalidationCounter();
    var incremented = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var error = new AtomicReference<Throwable>();
    cache.afterCounterIncrement = () -> {
      incremented.countDown();
      awaitLatch(release);
    };
    var invalidator = new Thread(() -> {
      try {
        cache.onSchemaUpdate(null, "paused-schema-change", null);
      } catch (Throwable t) {
        error.set(t);
      }
    });
    invalidator.start();
    try {
      assertThat(incremented.await(10, TimeUnit.SECONDS)).isTrue();
      assertThat(cache.getInvalidationCounter()).isEqualTo(old + 1);
      var plan = mock(InternalExecutionPlan.class);
      when(plan.canBeCached()).thenReturn(true);
      when(plan.copy(any())).thenAnswer(invocation -> mock(InternalExecutionPlan.class));
      cache.putInternal("during", plan, session, new CacheScope(old, true, session));
      assertThat(cache.size()).as("stale physical holder is removed before clear").isZero();
      cache.putTranslationInternal(translationKey("during"), GremlinTranslationTemplate.DECLINE,
          session, new CacheScope(old, true, session));
      assertThat(rawTranslationContains(cache, "during"))
          .as("stale translation holder is removed before clear").isFalse();
      assertThat(cache.contains("during")).isFalse();
      assertThat(cache.containsTranslation(translationKey("during"))).isFalse();
    } finally {
      release.countDown();
      invalidator.join(TimeUnit.SECONDS.toMillis(10));
      cache.afterCounterIncrement = null;
    }
    assertThat(invalidator.isAlive()).isFalse();
    assertThat(error.get()).isNull();
    assertThat(cache.contains("during")).isFalse();
    assertThat(cache.containsTranslation(translationKey("during"))).isFalse();
  }

  /** Two invalidations overlap, and the delayed first clear also drops an intervening store. */
  @Test
  public void twoConcurrentInvalidationsAdvanceCounterTwice() throws Exception {
    var session = graphSession();
    var cache = GremlinPlanCache.instance(session);
    var before = cache.getInvalidationCounter();
    var plan = mock(InternalExecutionPlan.class);
    when(plan.canBeCached()).thenReturn(true);
    when(plan.copy(any())).thenAnswer(invocation -> mock(InternalExecutionPlan.class));
    var firstIncremented = new CountDownLatch(1);
    var releaseFirst = new CountDownLatch(1);
    var first = new java.util.concurrent.atomic.AtomicBoolean(true);
    var error = new AtomicReference<Throwable>();
    cache.afterCounterIncrement = () -> {
      if (first.compareAndSet(true, false)) {
        firstIncremented.countDown();
        awaitLatch(releaseFirst);
      }
    };
    var a = new Thread(() -> {
      try {
        cache.invalidate();
      } catch (Throwable t) {
        error.compareAndSet(null, t);
      }
    });
    var b = new Thread(() -> {
      try {
        cache.invalidate();
      } catch (Throwable t) {
        error.compareAndSet(null, t);
      }
    });
    a.start();
    try {
      assertThat(firstIncremented.await(10, TimeUnit.SECONDS)).isTrue();
      assertThat(cache.getInvalidationCounter()).isEqualTo(before + 1);
      cache.putInternal("first", plan, session, new CacheScope(before, true, session));
      cache.putTranslationInternal(translationKey("first"), GremlinTranslationTemplate.DECLINE,
          session, new CacheScope(before, true, session));
      assertThat(cache.planEntry("first", session, new CacheScope(before, true, session))).isNull();
      assertThat(cache.getTranslationInternal(translationKey("first"), session,
          new CacheScope(before, true, session))).isNull();
      b.start();
      b.join(TimeUnit.SECONDS.toMillis(10));
      assertThat(b.isAlive()).isFalse();
      assertThat(cache.getInvalidationCounter()).isEqualTo(before + 2);
      cache.putInternal("second", plan, session, new CacheScope(before + 1, true, session));
      cache.putTranslationInternal(translationKey("second"), GremlinTranslationTemplate.DECLINE,
          session, new CacheScope(before + 1, true, session));
      assertThat(cache.planEntry("second", session, new CacheScope(before + 1, true, session)))
          .isNull();
      assertThat(cache.getTranslationInternal(translationKey("second"), session,
          new CacheScope(before + 1, true, session))).isNull();
      // The second invalidation has cleared. A live store now precedes the first clear.
      cache.putInternal("fresh", plan, session, new CacheScope(before + 2, true, session));
      cache.putTranslationInternal(translationKey("fresh"), GremlinTranslationTemplate.DECLINE,
          session, new CacheScope(before + 2, true, session));
      assertThat(cache.contains("fresh")).isTrue();
      assertThat(cache.containsTranslation(translationKey("fresh"))).isTrue();
    } finally {
      releaseFirst.countDown();
      a.join(TimeUnit.SECONDS.toMillis(10));
      b.join(TimeUnit.SECONDS.toMillis(10));
      cache.afterCounterIncrement = null;
    }
    assertThat(a.isAlive()).isFalse();
    assertThat(b.isAlive()).isFalse();
    assertThat(error.get()).isNull();
    assertThat(cache.getInvalidationCounter()).isEqualTo(before + 2);
    assertThat(cache.contains("fresh")).isFalse();
    assertThat(cache.containsTranslation(translationKey("fresh"))).isFalse();
    assertThat(cache.planEntry("first", session, new CacheScope(before, true, session))).isNull();
    assertThat(cache.planEntry("second", session, new CacheScope(before + 1, true, session)))
        .isNull();
    assertThat(cache.getTranslationInternal(translationKey("first"), session,
        new CacheScope(before, true, session))).isNull();
    assertThat(cache.getTranslationInternal(translationKey("second"), session,
        new CacheScope(before + 1, true, session)))
        .isNull();
  }

  /** Bypass generation-filtered reads so cleanup assertions observe physical map membership. */
  private static boolean rawTranslationContains(GremlinPlanCache cache, String key) {
    try {
      var field = GremlinPlanCache.class.getDeclaredField("translationCache");
      field.setAccessible(true);
      var translations = (com.google.common.cache.Cache<?, ?>) field.get(cache);
      assertThat(translations).isNotNull();
      return translations.asMap().containsKey(translationKey(key));
    } catch (ReflectiveOperationException e) {
      throw new AssertionError("cannot inspect raw translation cache", e);
    }
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      if (!latch.await(10, TimeUnit.SECONDS)) {
        throw new AssertionError("timed out waiting for cache worker");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  // ---------------------------------------------------------------------------
  // Helpers
  // ---------------------------------------------------------------------------

  private GremlinToMatchTranslator.TranslationResult walk(
      java.util.function.Supplier<
          ? extends org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal<?,
              ?>> supplier) {
    var admin = supplier.get().asAdmin();
    var result = GremlinStepWalker.production().walk(admin);
    assertThat(result).isNotNull();
    return result;
  }

  private List<?> apply(
      java.util.function.Supplier<
          ? extends org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal<?,
              ?>> supplier) {
    var admin = supplier.get().asAdmin();
    GremlinToMatchStrategy.instance().apply(admin);
    assertThat(admin.getSteps()).hasSize(1);
    assertThat(admin.getSteps().getFirst()).isInstanceOf(YTDBMatchPlanStep.class);
    return admin.toList();
  }

  private static String fingerprint(GremlinToMatchTranslator.TranslationResult result) {
    var inputs = result.inputs();
    assertThat(inputs).as("single-plan cache tests require MatchPlanInputs").isNotNull();
    return GremlinPlanFingerprint.fingerprint(inputs, result.shaping());
  }

  private static List<String> sortedNames(List<?> vertices) {
    return vertices.stream().map(v -> ((Vertex) v).value("name")).map(Object::toString).sorted()
        .toList();
  }

  private void seedPersonEmployeeHierarchy() {
    graph.addVertex(T.label, "Person", "name", "Pat");
    graph.addVertex(T.label, "Employee", "name", "Em");
    graph.addVertex(T.label, "Company", "name", "Co");
    graph.tx().commit();
  }

  private void seedKnowsGraph() {
    var alice = graph.addVertex(T.label, "Person", "name", "Alice");
    var bob = graph.addVertex(T.label, "Person", "name", "Bob");
    alice.addEdge("knows", bob);
    alice.addEdge("likes", bob);
    graph.tx().commit();
  }

  private com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded graphSession() {
    var tx = (YTDBTransaction) graph.tx();
    tx.readWrite();
    return tx.getDatabaseSession();
  }

  private void withPolymorphic(boolean value, Runnable body) {
    var config = graphSession().getConfiguration();
    var previous =
        config.getValueAsBoolean(GlobalConfiguration.QUERY_GREMLIN_POLYMORPHIC_BY_DEFAULT);
    config.setValue(GlobalConfiguration.QUERY_GREMLIN_POLYMORPHIC_BY_DEFAULT, value);
    try {
      body.run();
    } finally {
      config.setValue(GlobalConfiguration.QUERY_GREMLIN_POLYMORPHIC_BY_DEFAULT, previous);
    }
  }
}
