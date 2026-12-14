package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import static org.assertj.core.api.Assertions.assertThat;

import com.jetbrains.youtrackdb.internal.SequentialTest;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.record.record.DBRecord;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RecordHook;
import com.jetbrains.youtrackdb.internal.core.gremlin.GraphBaseTest;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraph;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraphFactory;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBTransaction;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.MultiPlanMatchStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.ResultShaping;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.YTDBMatchPlanStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.GremlinToMatchStrategy.CacheScope;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.YTDBStrategyUtil;
import com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.IndexOrderedEdgeStep;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.structure.util.GraphFactory;
import org.junit.Test;
import org.junit.experimental.categories.Category;

/** Real shared-cache publication, ownership and runtime binding contracts. */
@Category(SequentialTest.class)
public class RuntimeRidStartCacheIntegrationTest extends GraphBaseTest {

  private DatabaseSessionEmbedded db(YTDBGraph current) {
    var tx = (YTDBTransaction) current.tx();
    tx.readWrite();
    return tx.getDatabaseSession();
  }

  private YTDBGraph readerGraph() {
    var config = getBaseConfiguration();
    config.setProperty(YTDBGraphFactory.CONFIG_USER_NAME, readerUser);
    config.setProperty(YTDBGraphFactory.CONFIG_USER_PWD, readerPassword);
    config.setProperty(YTDBGraphFactory.CONFIG_CREATE_IF_NOT_EXISTS, false);
    return (YTDBGraph) GraphFactory.open(config);
  }

  private static void await(CountDownLatch latch) {
    try {
      assertThat(latch.await(30, TimeUnit.SECONDS)).as("bounded rendezvous").isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  private static GremlinToMatchStrategy.MatchPlanBuilder builder(
      java.util.function.Consumer<GremlinPlanCache.Entry<InternalExecutionPlan>> afterReturn) {
    return new GremlinToMatchStrategy.MatchPlanBuilder() {
      @Override
      public GremlinPlanCache.Entry<InternalExecutionPlan> buildPlanEntry(
          DatabaseSessionEmbedded session, GremlinToMatchTranslator.TranslationResult result,
          GremlinToMatchStrategy.CacheScope scope) {
        var entry = GremlinToMatchStrategy.buildPlanEntry(session, result, scope);
        afterReturn.accept(entry);
        return entry;
      }
    };
  }

  /** Ordered value chains and non-hoistable hop checks stay literal under the real strategies. */
  @Test
  public void developOrderedSlicesAndBooleanHopsStayLiteral() {
    var a = graph.addVertex(T.label, "ExcludedStart");
    var b = graph.addVertex(T.label, "ExcludedTarget", "name", "B");
    var c = graph.addVertex(T.label, "ExcludedTarget", "name", "a");
    a.addEdge("excludedLink", b);
    a.addEdge("excludedLink", c);
    b.addEdge("nestedLink", c);
    graph.tx().commit();
    var cache = GremlinPlanCache.instance(db(graph));
    var attempts = new AtomicInteger();
    cache.beforeUncachedPlanning = (input, context) -> {
      attempts.incrementAndGet();
      assertThat(input.runtimeRidStarts()).isEmpty();
    };
    try {
      for (int arm = 0; arm < 4; arm++) {
        final int shape = arm;
        java.util.function.Function<
            org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversalSource,
            org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal<?, ?>> query =
                source -> {
                  var hop = source.V(a.id()).out("excludedLink");
                  return switch (shape) {
                    case 0 -> hop.values("name").order();
                    case 1 -> hop.values("name").order().limit(1);
                    case 2 -> hop.order().by("name").range(1, 3);
                    default -> hop.and(org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__
                        .out("nestedLink"),
                        org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__
                            .has("name", "B"));
                  };
                };
        cache.invalidate();
        var translated = query.apply(graph.traversal()).asAdmin();
        translated.applyStrategies();
        assertThat(translated.getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
        assertThat(
            ((YTDBMatchPlanStep<?, ?>) translated.getStartStep()).getPlan().prettyPrint(0, 2))
            .doesNotContain("FETCH FROM RID PARAMETER");
        assertThat(translated.toList()).isEqualTo(query.apply(graph.traversal()
            .withoutStrategies(GremlinToMatchStrategy.class)).toList());
      }
      assertThat(attempts.get()).isEqualTo(4);
    } finally {
      cache.beforeUncachedPlanning = null;
    }
  }

  /**
   * Terminal order, with or without a limit, publishes one template per slice shape, not per RID.
   * Tiny and hub starts share that template with empty, deleted and wrong-class starts.
   * Duplicate scores, null keys and subclass labels expose ordering and class-guard mistakes.
   */
  @Test
  public void orderedLimitsReuseOnePlanAcrossRecordsAndValues() {
    session.createVertexClass("LimitStart");
    session.execute("CREATE CLASS LimitChildStart EXTENDS LimitStart").close();
    var target = session.createVertexClass("LimitTarget");
    target.createProperty("score",
        com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.INTEGER);
    target.createProperty("tag",
        com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.STRING);
    session.execute("CREATE CLASS LimitChildTarget EXTENDS LimitTarget").close();
    session.execute("CREATE INDEX LimitTarget_score ON LimitTarget (score) NOTUNIQUE").close();
    session.execute("CREATE INDEX LimitTarget_tag ON LimitTarget (tag) NOTUNIQUE").close();
    session.createEdgeClass("limitLink");
    var tiny = graph.addVertex(T.label, "LimitStart");
    var hub = graph.addVertex(T.label, "LimitChildStart");
    var empty = graph.addVertex(T.label, "LimitStart");
    var deleted = graph.addVertex(T.label, "LimitStart");
    var wrong = graph.addVertex(T.label, "LimitTarget", "tag", "wrong");
    for (int i = 0; i < 200; i++) {
      var vertex = graph.addVertex(T.label, i == 150 ? "LimitChildTarget" : "LimitTarget",
          "score", i / 2, "tag", i == 150 ? "rare" : "common");
      vertex.addEdge("limitLink", hub);
      if (i == 0 || i == 150) {
        vertex.addEdge("limitLink", tiny);
        vertex.addEdge("limitLink", wrong);
      }
    }
    var nullKey = graph.addVertex(T.label, "LimitTarget", "tag", "common", "score", null);
    nullKey.addEdge("limitLink", hub);
    graph.tx().commit();
    var missing = new com.jetbrains.youtrackdb.internal.core.id.RecordId(
        (com.jetbrains.youtrackdb.internal.core.db.record.record.RID) deleted.id());
    graph.traversal().V(missing).drop().iterate();
    graph.tx().commit();
    session.getIndex("LimitTarget_tag").analyzeHistogram(session);
    var cache = GremlinPlanCache.instance(db(graph));
    var runs = new AtomicInteger();
    var literalRuns = new AtomicInteger();
    cache.beforeUncachedPlanning = (input, context) -> {
      if (input.runtimeRidStarts().isEmpty()) {
        literalRuns.incrementAndGet();
      } else {
        runs.incrementAndGet();
      }
    };
    try {
      cache.invalidate();
      var templates = new java.util.HashMap<String, InternalExecutionPlan>();
      for (var direction : List.of(org.apache.tinkerpop.gremlin.process.traversal.Order.asc,
          org.apache.tinkerpop.gremlin.process.traversal.Order.desc)) {
        for (long limit : List.of(1L, 5L, 0L, -1L)) {
          var starts = List.of(tiny.id(), hub.id(), hub.id(), empty.id(), missing, wrong.id());
          for (int route = 0; route < starts.size(); route++) {
            var id = starts.get(route);
            var tag = route == 0 || route == 2 ? "rare" : "common";
            var source = graph.traversal().withStrategies(
                GremlinToMatchStrategy.withTranslationCache(route != 1));
            var hits = cache.getHits();
            var translationHits = cache.getTranslationHits();
            var query = orderedLimit(source, id, tag, direction, limit).asAdmin();
            query.applyStrategies();
            assertThat(query.getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
            var boundary = (YTDBMatchPlanStep<?, ?>) query.getStartStep();
            var template = templates.computeIfAbsent(direction + ":" + limit,
                key -> boundary.getPlan());
            assertThat(boundary.getPlan()).as("direction %s limit %s route %s runs %s",
                direction, limit, route, runs.get()).isSameAs(template);
            if (limit != 0) {
              assertThat(template.prettyPrint(0, 2))
                  .contains("FETCH FROM RID PARAMETER", "INDEX ORDERED MATCH");
            }
            assertThat(runs.get()).as("no retry or repeated planning").isEqualTo(templates.size());
            if (route == 1) {
              assertThat(cache.getHits()).isEqualTo(hits + 1);
            } else if (route > 1) {
              assertThat(cache.getTranslationHits()).isEqualTo(translationHits + 1);
            }
            var rows = query.toList();
            assertThat(boundary.getPlan()).isNotSameAs(template);
            if (limit != 0 && route < 3) {
              var executed = boundary.getPlan().getSteps().stream()
                  .filter(IndexOrderedEdgeStep.class::isInstance)
                  .map(IndexOrderedEdgeStep.class::cast).findFirst().orElseThrow();
              // The same template must reprice both adjacency size and equality selectivity.
              var expected = switch (route) {
                case 0 -> IndexOrderedEdgeStep.RuntimePath.LOAD_UNSORTED;
                case 1 -> limit < 0 ? IndexOrderedEdgeStep.RuntimePath.LOAD_UNSORTED
                    : IndexOrderedEdgeStep.RuntimePath.INDEX_SCAN;
                default -> IndexOrderedEdgeStep.RuntimePath.EQUALITY_FETCH;
              };
              assertThat(executed.getChosenRuntimePath())
                  .as("direction %s limit %s route %s", direction, limit, route)
                  .isEqualTo(expected);
            }
            if (limit < 0) {
              var sql = "SELECT FROM (MATCH {class:LimitStart, as:s, where:(@rid IN ["
                  + id + "])}.in('limitLink'){class:LimitTarget, as:t, where:(tag = :tag)}"
                  + " RETURN t.score AS score) ORDER BY score " + direction;
              try (var reference = db(graph).query(sql, java.util.Map.of("tag", tag))) {
                assertThat(reference.stream().map(row -> row.getProperty("score")).toList())
                    .isEqualTo(rows.stream()
                        .map(row -> ((org.apache.tinkerpop.gremlin.structure.Vertex) row)
                            .property("score").orElse(null))
                        .toList());
              }
              var executed = boundary.getPlan().getSteps().stream()
                  .filter(IndexOrderedEdgeStep.class::isInstance)
                  .map(IndexOrderedEdgeStep.class::cast).findFirst().orElseThrow();
              assertThat(executed.getChosenRuntimePath())
                  .isNotEqualTo(IndexOrderedEdgeStep.RuntimePath.INDEX_SCAN);
            }
            assertThat(rows).isEqualTo(orderedLimit(
                source.withoutStrategies(GremlinToMatchStrategy.class), id, tag, direction, limit)
                .toList());
            if (limit == 0 || route >= 3) {
              assertThat(rows).isEmpty();
            } else {
              assertThat(rows).hasSize(route == 1 ? (limit < 0 ? 200 : (int) limit) : 1);
            }
            cache.setRuntimeRidStartEnabled(false);
            try {
              int before = literalRuns.get();
              // Repeating the literal control also pins PF1: neither cache reuses a RID plan.
              for (int repeat = 0; repeat < 2; repeat++) {
                assertThat(orderedLimit(source, id, tag, direction, limit).toList())
                    .isEqualTo(rows);
              }
              assertThat(literalRuns.get()).isEqualTo(before + 2);
            } finally {
              cache.setRuntimeRidStartEnabled(true);
            }
          }
        }
      }
      assertThat(templates.values()).doesNotHaveDuplicates().hasSize(8);
      // Reopen every entry after both directions are cached. A direction-key collision or
      // eviction would lose template identity or cause another planning run.
      for (var direction : List.of(org.apache.tinkerpop.gremlin.process.traversal.Order.asc,
          org.apache.tinkerpop.gremlin.process.traversal.Order.desc)) {
        for (long limit : List.of(0L, 1L, 5L, -1L)) {
          var query = orderedLimit(graph.traversal(), hub.id(), "common", direction, limit)
              .asAdmin();
          query.applyStrategies();
          assertThat(((YTDBMatchPlanStep<?, ?>) query.getStartStep()).getPlan())
              .isSameAs(templates.get(direction + ":" + limit));
          assertThat(query.toList()).isEqualTo(orderedLimit(graph.traversal()
              .withoutStrategies(GremlinToMatchStrategy.class), hub.id(), "common", direction,
              limit).toList());
        }
      }
      assertThat(runs.get()).isEqualTo(8);
    } finally {
      cache.beforeUncachedPlanning = null;
      cache.setRuntimeRidStartEnabled(true);
    }
  }

  private static org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal<?, ?>
      orderedLimit(
          org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversalSource source,
          Object id, String tag, org.apache.tinkerpop.gremlin.process.traversal.Order direction,
          long limit) {
    var ordered = source.V(id).hasLabel("LimitStart").in("limitLink").has("tag", tag)
        .hasLabel("LimitTarget").order().by("score", direction);
    return limit < 0 ? ordered : ordered.limit(limit);
  }

  /** Producer-class ci, mixed and unknown comparisons retain exact order on both warm routes. */
  @Test
  public void producerCollationOrderReusesRuntimeTemplates() {
    producerCollationOrderReusesRuntimeTemplates(false);
  }

  /** A target label and property predicate retain producer collation and both warm cache routes. */
  @Test
  public void targetPredicatesRetainProducerCollationOnWarmRuntimePlans() {
    producerCollationOrderReusesRuntimeTemplates(true);
  }

  private void producerCollationOrderReusesRuntimeTemplates(boolean filtered) {
    for (var mode : List.of("Ci", "Mixed", "Unknown")) {
      session.activateOnCurrentThread();
      var first = session.createVertexClass("OrderFirst" + mode);
      first.createProperty("name",
          com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.STRING)
          .setCollate("ci");
      var second = session.createVertexClass("OrderSecond" + mode);
      second.createProperty("name",
          com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.STRING)
          .setCollate(mode.equals("Mixed") ? "default" : "ci");
      var one = "OrderOne" + mode;
      var two = "OrderTwo" + mode;
      var edgeOne = session.createEdgeClass(one);
      var edgeTwo = session.createEdgeClass(two);
      if (!mode.equals("Unknown")) {
        edgeOne.getProperty("in").setLinkedClass(first);
        edgeTwo.getProperty("in").setLinkedClass(second);
      }
      var a = graph.addVertex(T.label, "OrderSource" + mode);
      var b = graph.addVertex(T.label, "OrderSource" + mode);
      for (var name : List.of("B", "a", "A")) {
        a.addEdge(one, graph.addVertex(T.label, "OrderFirst" + mode, "name", name));
        a.addEdge(two, graph.addVertex(T.label, "OrderSecond" + mode, "name", name));
        b.addEdge(one, graph.addVertex(T.label, "OrderFirst" + mode, "name", name + "z"));
      }
      a.addEdge(two, graph.addVertex(T.label, "OrderSecond" + mode));
      graph.tx().commit();
      var cache = GremlinPlanCache.instance(db(graph));
      var runs = new AtomicInteger();
      cache.beforeUncachedPlanning = (input, context) -> runs.incrementAndGet();
      try {
        for (var direction : List.of(org.apache.tinkerpop.gremlin.process.traversal.Order.asc,
            org.apache.tinkerpop.gremlin.process.traversal.Order.desc)) {
          cache.invalidate();
          runs.set(0);
          InternalExecutionPlan template = null;
          java.util.function.BiFunction<
              org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversalSource,
              Object,
              org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal<?,
                  ?>> ordered =
                      (source, id) -> {
                        var hop = source.V(id).out(one, two);
                        if (filtered) {
                          hop.hasLabel("OrderFirst" + mode).has("name",
                              org.apache.tinkerpop.gremlin.process.traversal.P.neq("absent"));
                        }
                        return hop.order().by("name", direction);
                      };
          for (int route = 0; route < 3; route++) {
            var id = route == 0 ? a.id() : b.id();
            var source = graph.traversal().withStrategies(
                GremlinToMatchStrategy.withTranslationCache(route != 1));
            var query = ordered.apply(source, id).asAdmin();
            query.applyStrategies();
            assertThat(query.getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
            var boundary = (YTDBMatchPlanStep<?, ?>) query.getStartStep();
            if (template == null) {
              template = boundary.getPlan();
            }
            assertThat(boundary.getPlan()).isSameAs(template);
            assertThat(runs.get()).isEqualTo(1);
            var rows = query.toList();
            assertThat(boundary.getPlan()).isNotSameAs(template);
            assertThat(template.prettyPrint(0, 2)).contains("FETCH FROM RID PARAMETER")
                .doesNotContain("PREFETCH", "INDEX ORDERED MATCH", a.id().toString(),
                    b.id().toString());
            var nativeRows = ordered.apply(source.withoutStrategies(GremlinToMatchStrategy.class),
                id).toList();
            cache.setRuntimeRidStartEnabled(false);
            try {
              assertThat(rows).isEqualTo(nativeRows)
                  .isEqualTo(ordered.apply(source, id).toList());
            } finally {
              cache.setRuntimeRidStartEnabled(true);
            }
            runs.decrementAndGet();
          }
        }
      } finally {
        cache.beforeUncachedPlanning = null;
        graph.tx().rollback();
      }
    }
  }

  /** Creation and rebuild finish after extraction, so an interval walk cannot adopt a new holder. */
  @Test
  public void indexCompletionRejectsParkedRuntimeWalks() throws Exception {
    var a = graph.addVertex(T.label, "IntervalPerson", "k", 1);
    var b = graph.addVertex(T.label, "IntervalPerson", "k", 2);
    a.addEdge("intervalLink", b);
    graph.tx().commit();
    session.activateOnCurrentThread();
    var admin = session;
    var clazz = admin.getMetadata().getSchema().getClass("IntervalPerson");
    clazz.createProperty("k",
        com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.INTEGER);
    var collections = clazz.getCollectionIds();
    var cache = GremlinPlanCache.instance(admin);
    com.jetbrains.youtrackdb.internal.core.index.Index index = null;
    for (var rebuild : List.of(false, true)) {
      var extracted = new CountDownLatch(1);
      var resume = new CountDownLatch(1);
      var failure = new AtomicReference<Throwable>();
      var oldGeneration = new java.util.concurrent.atomic.AtomicLong(-1);
      var translation = new AtomicReference<GremlinToMatchTranslator.TranslationResult>();
      var shapeKey = new AtomicReference<GremlinShapeKey>();
      var returned = new AtomicReference<GremlinPlanCache.Entry<InternalExecutionPlan>>();
      var worker = new Thread(() -> {
        try (var reader = readerGraph()) {
          var reading = db(reader);
          var strategy = new GremlinToMatchStrategy(t -> {
            oldGeneration.set(cache.getGeneration());
            shapeKey.set(GremlinStepWalker.extractShape(t, reading, null, null, null,
                RuntimeRidStartEligibility.evaluate(t, true)).key());
            var decision = RuntimeRidStartEligibility.evaluate(t, true);
            assertThat(decision).as("parked runtime decision").isNotNull();
            assertThat(YTDBStrategyUtil.isPolymorphic(t)).as("reader polymorphism").isNotNull();
            assertThat(YTDBStrategyUtil.orderByNullsPlacements(t)).as("reader null placement")
                .isNotNull();
            var result = GremlinToMatchTranslator.translate(t, null, null, null, decision);
            assertThat(result).as("interval translation").isNotNull();
            translation.set(result);
            extracted.countDown();
            await(resume);
            return result;
          }, builder(returned::set), true);
          var query = reader.traversal().withoutStrategies(GremlinToMatchStrategy.class)
              .V(a.id()).out("intervalLink").asAdmin();
          strategy.apply(query);
          assertThat(query.getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
          assertThat(TranslatorEquivalenceSupport.sortedIds(query.toList()))
              .containsExactly(b.id().toString());
          query.close();
        } catch (Throwable t) {
          failure.set(t);
          extracted.countDown();
        }
      });
      var listener = new com.jetbrains.youtrackdb.internal.common.listener.ProgressListener() {
        public void onBegin(Object task, long total, Object metadata) {
        }

        public boolean onProgress(Object task, long count, float percent) {
          return true;
        }

        public void onCompletition(DatabaseSessionEmbedded filling, Object task, boolean success) {
          assertThat(success).isTrue();
          worker.start();
          await(extracted);
          assertThat(failure.get()).isNull();
        }
      };
      try {
        if (rebuild) {
          index.rebuild(admin, listener);
        } else {
          index = admin.getSharedContext().getIndexManager().createIndex(admin,
              "IntervalPerson.k", "NOTUNIQUE",
              new com.jetbrains.youtrackdb.internal.core.index.PropertyIndexDefinition(
                  "IntervalPerson", "k",
                  com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal.INTEGER),
              collections, listener, java.util.Map.of());
        }
        assertThat(cache.getGeneration()).isGreaterThan(oldGeneration.get());
        var result = translation.get();
        assertThat(result.inputs().runtimeRidStarts()).hasSize(1);
        var fingerprint = GremlinPlanFingerprint.fingerprint(result.inputs(), result.shaping());
        var fresh = GremlinToMatchStrategy.buildPlanEntry(admin, result,
            new CacheScope(cache.getGeneration(), true, admin));
        assertThat(fresh.sharedPlanTemplate).isTrue();
        resume.countDown();
        worker.join(30000);
        assertThat(worker.isAlive()).isFalse();
        assertThat(failure.get()).isNull();
        assertThat(returned.get().sharedPlanTemplate).isFalse();
        assertThat(returned.get().generation).isEqualTo(oldGeneration.get());
        assertThat(cache.peekStored(fingerprint)).isSameAs(fresh.value);
        assertThat(cache.containsTranslation(shapeKey.get())).isFalse();
      } finally {
        resume.countDown();
        worker.join(30000);
      }
    }
  }

  /** Fill completion after holder return keeps single and union templates shared on both opens. */
  @Test
  public void postReturnIndexCompletionStillCopiesSingleAndUnion() throws Exception {
    var a = graph.addVertex(T.label, "FillOwner");
    var b = graph.addVertex(T.label, "FillOwner");
    a.addEdge("fillOwnerLink", b);
    graph.tx().commit();
    session.activateOnCurrentThread();
    var admin = session;
    var cache = GremlinPlanCache.instance(admin);
    for (var rebuild : List.of(false, true)) {
      for (var union : List.of(false, true)) {
        graph.tx().rollback();
        admin.activateOnCurrentThread();
        var name = "FillRemoval" + rebuild + union;
        var clazz = admin.createVertexClass(name);
        clazz.createProperty("k",
            com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.INTEGER);
        var collections = clazz.getCollectionIds();
        var definition = new com.jetbrains.youtrackdb.internal.core.index.PropertyIndexDefinition(
            name, "k",
            com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal.INTEGER);
        var manager = admin.getSharedContext().getIndexManager();
        var initialIndex = rebuild
            ? manager.createIndex(admin, name + ".k", "NOTUNIQUE", definition,
                collections, null, java.util.Map.of())
            : null;
        var raw = graph.traversal().V(a.id()).out("fillOwnerLink").asAdmin();
        var child = GremlinToMatchTranslator.translate(raw, null, null, null,
            RuntimeRidStartEligibility.evaluate(raw, true));
        admin.activateOnCurrentThread();
        var scope = new CacheScope(cache.getGeneration(), true, admin);
        var holder = GremlinToMatchStrategy.buildPlanEntry(admin, child, scope);
        var publisher = org.mockito.Mockito.spy(holder.value);
        org.mockito.Mockito.doAnswer(call -> org.mockito.Mockito.spy(call.callRealMethod()))
            .when(publisher).copy(org.mockito.ArgumentMatchers.any());
        var fingerprint = GremlinPlanFingerprint.fingerprint(child.inputs(), child.shaping());
        cache.putInternal(fingerprint, publisher, admin, scope);
        var template = cache.peekStored(fingerprint);
        org.mockito.Mockito.clearInvocations(template);
        var retained = new AtomicReference<GremlinPlanCache.Entry<InternalExecutionPlan>>();
        var translated = union ? GremlinToMatchTranslator.TranslationResult.multiPlan(
            List.of(new GremlinToMatchTranslator.TranslationResult.ChildPlan(child.inputs(),
                child.inputParameters(), child.cacheEligible())),
            List.of(), child.boundaryAlias(),
            child.outputType(), child.returnClass(), child.shaping()) : child;
        var filling = admin;
        var strategy = new GremlinToMatchStrategy(t -> translated, builder(entry -> {
          assertThat(entry.value).isSameAs(template);
          retained.set(entry);
          filling.activateOnCurrentThread();
          try {
            if (rebuild) {
              initialIndex.rebuild(filling);
            } else {
              manager.createIndex(filling, name + ".k", "NOTUNIQUE", definition,
                  collections, null, java.util.Map.of());
            }
          } finally {
            db(graph).activateOnCurrentThread();
          }
        }));
        for (int open = 0; open < 2; open++) {
          var query = graph.traversal().withoutStrategies(GremlinToMatchStrategy.class)
              .V(a.id()).out("fillOwnerLink").asAdmin();
          if (open == 0) {
            strategy.apply(query);
          } else {
            new GremlinToMatchStrategy(t -> translated, (s, tr, access) -> retained.get())
                .apply(query);
          }
          assertThat(TranslatorEquivalenceSupport.sortedIds(query.toList()))
              .containsExactly(b.id().toString());
          var executed = union ? ((MultiPlanMatchStep<?, ?>) query.getStartStep())
              .getPlans().getFirst() : ((YTDBMatchPlanStep<?, ?>) query.getStartStep()).getPlan();
          assertThat(executed).isNotSameAs(template);
          query.close();
          org.mockito.Mockito.verify(template, org.mockito.Mockito.never()).start();
          org.mockito.Mockito.verify(template, org.mockito.Mockito.never()).close();
        }
      }
    }
  }

  /**
   * Every structural arm plans once across distinct RID answers and both cache routes. Literal
   * and native controls pin actual slice members, count multiplicities, absent values and order.
   */
  @Test
  public void structuralFamiliesReuseTemplatesAcrossRids() {
    db(graph).getMetadata().getSchema().getClass("V")
        .createProperty("name",
            com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.STRING)
        .createIndex(
            com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass.INDEX_TYPE.NOTUNIQUE);
    graph.tx().commit();
    var a = graph.addVertex(T.label, "StructuralStart");
    var b = graph.addVertex(T.label, "StructuralStart");
    var x = graph.addVertex(T.label, "StructuralTarget", "name", "tie");
    var y = graph.addVertex(T.label, "StructuralTarget", "name", "tie");
    var z = graph.addVertex(T.label, "StructuralTarget");
    var n = graph.addVertex(T.label, "StructuralTarget", "name", null);
    a.addEdge("structuralFirst", x);
    a.addEdge("structuralFirst", x);
    a.addEdge("structuralSecond", y);
    a.addEdge("structuralSecond", z);
    a.addEdge("structuralSecond", n);
    b.addEdge("structuralFirst", y);
    b.addEdge("structuralSecond", b);
    // Distinct incoming answers and repeated links make direction and BOTH multiplicity visible.
    z.addEdge("structuralFirst", a);
    z.addEdge("structuralFirst", a);
    y.addEdge("structuralSecond", a);
    n.addEdge("structuralFirst", b);
    b.addEdge("structuralFirst", b);
    graph.tx().commit();
    var session = db(graph);
    var cache = GremlinPlanCache.instance(session);
    var flag =
        com.jetbrains.youtrackdb.api.config.GlobalConfiguration.QUERY_GREMLIN_ORDER_INCLUDES_MISSING_KEY;
    var original = session.getConfiguration().getValueAsBoolean(flag);
    var runs = new AtomicInteger();
    cache.beforeUncachedPlanning = (input, context) -> {
      runs.incrementAndGet();
      if (!input.runtimeRidStarts().isEmpty()) {
        assertThat(input.runtimeRidStarts().values())
            .allSatisfy(start -> assertThat(start.parameterSlot()).isZero());
        assertThat(context.getInputParameters()).isNullOrEmpty();
      }
    };
    try {
      // A finite cap also reuses the indexed runtime source for the actual target alias V.
      session.getConfiguration().setValue(flag, false);
      for (var id : List.of(a.id(), b.id())) {
        var cap = graph.traversal().V(id).out("structuralFirst")
            .order().by("name").limit(1).asAdmin();
        assertThat(RuntimeRidStartEligibility.evaluate(cap, true)).isNotNull();
        cap.applyStrategies();
        assertThat(((YTDBMatchPlanStep<?, ?>) cap.getStartStep()).getPlan().prettyPrint(0, 2))
            .contains("INDEX ORDERED MATCH", "FETCH FROM RID PARAMETER");
        assertThat(TranslatorEquivalenceSupport.sortedIds(cap.toList())).isEqualTo(
            TranslatorEquivalenceSupport.sortedIds(graph.traversal()
                .withoutStrategies(GremlinToMatchStrategy.class).V(id).out("structuralFirst")
                .order().by("name").limit(1).toList()));
      }
      assertThat(runs.get()).isEqualTo(1);
      for (boolean missingKeys : List.of(false, true)) {
        session.getConfiguration().setValue(flag, missingKeys);
        for (int arm = 0; arm < 41; arm++) {
          // Additional direction/label combinations need one cross-RID hit, not every cache route.
          if (arm >= 14 && arm < 39 && missingKeys) {
            continue;
          }
          for (boolean hasId : arm < 14 || arm >= 39 ? List.of(false, true) : List.of(false)) {
            cache.invalidate();
            runs.set(0);
            InternalExecutionPlan template = null;
            for (int route = 0; route < (arm < 14 || arm >= 39 ? 3 : 2); route++) {
              var id = route == 0 ? a.id() : b.id();
              var source = graph.traversal().withStrategies(
                  GremlinToMatchStrategy.withTranslationCache(route != 1));
              // Explicit ProductiveBy exercises wrapped keys under both missing-key settings.
              if (arm >= 39) {
                source = source.withStrategies(
                    org.apache.tinkerpop.gremlin.process.traversal.strategy.optimization.ProductiveByStrategy
                        .instance());
              }
              if (arm == 13) {
                source = source.withoutStrategies(
                    com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.optimization.YTDBOrderRidTieBreakStrategy.class);
              }
              var query = structural(source, id, hasId, arm).asAdmin();
              var hits = cache.getHits();
              var translationHits = cache.getTranslationHits();
              query.applyStrategies();
              assertThat(query.getStartStep()).as("arm %s", arm)
                  .isInstanceOf(YTDBMatchPlanStep.class);
              var boundary = (YTDBMatchPlanStep<?, ?>) query.getStartStep();
              if (template == null) {
                template = boundary.getPlan();
              }
              assertThat(boundary.getPlan()).as("arm %s route %s", arm, route).isSameAs(template);
              assertThat(runs.get()).as("warm planner runs arm %s", arm).isEqualTo(1);
              assertThat(cache.getHits()).isEqualTo(hits + (route == 1 ? 1 : 0));
              assertThat(cache.getTranslationHits())
                  .isEqualTo(translationHits + (route == 2 ? 1 : 0));
              var rows = query.toList();
              assertThat(boundary.getPlan()).isNotSameAs(template);
              assertThat(boundary.getPlan().getContext().getInputParameters())
                  .isEqualTo(java.util.Map.of(0, id));
              assertThat(template.getContext().getInputParameters()).isNullOrEmpty();
              assertThat(template.prettyPrint(0, 2)).contains("FETCH FROM RID PARAMETER")
                  .doesNotContain(a.id().toString(), b.id().toString(), "INDEX ORDERED");
              var nativeSource = source.withoutStrategies(GremlinToMatchStrategy.class);
              var nativeRows = structural(nativeSource, id, hasId, arm).toList();
              cache.setRuntimeRidStartEnabled(false);
              List<?> literalRows;
              try {
                literalRows = structural(source, id, hasId, arm).toList();
              } finally {
                cache.setRuntimeRidStartEnabled(true);
              }
              // Literal controls do real planning. Exclude only their observed attempt.
              runs.decrementAndGet();
              if ((arm >= 6 && arm <= 9) || arm == 13 || arm >= 39
                  || (arm >= 14 && (arm - 14) % 5 == 4)) {
                assertThat(rows).isEqualTo(nativeRows).isEqualTo(literalRows);
              } else {
                assertThat(TranslatorEquivalenceSupport.sortedIdsOrValues(rows))
                    .isEqualTo(TranslatorEquivalenceSupport.sortedIdsOrValues(nativeRows))
                    .isEqualTo(TranslatorEquivalenceSupport.sortedIdsOrValues(literalRows));
              }
            }
          }
        }
      }
    } finally {
      session.getConfiguration().setValue(flag, original);
      cache.beforeUncachedPlanning = null;
      cache.setRuntimeRidStartEnabled(true);
    }
  }

  /**
   * Start, target and edge predicates rebind on both warm routes. Parallel links make duplicate
   * loss visible. Missing, null and nonmatching properties distinguish neq and membership rules.
   */
  @Test
  public void predicateFamiliesReuseBothCachesWithFreshValues() {
    var a = graph.addVertex(T.label, "PredicateStart", "start", "first", "active", true);
    var b = graph.addVertex(T.label, "PredicateStart", "start", "second", "active", true);
    var x = graph.addVertex(T.label, "PredicateTarget", "value", 10, "name", "first");
    var y = graph.addVertex(T.label, "PredicateTarget", "value", 20, "name", "second");
    var missing = graph.addVertex(T.label, "PredicateTarget");
    var presentNull = graph.addVertex(T.label, "PredicateTarget", "value", null);
    for (var start : List.of(a, b)) {
      start.addEdge("predicateLink", x, "edge", 10);
      start.addEdge("predicateLink", x, "edge", 10);
      start.addEdge("predicateLink", y, "edge", 20);
      start.addEdge("predicateLink", missing, "edge", -1);
      start.addEdge("predicateLink", presentNull, "edge", -1);
    }
    // Target edge has a deliberately opposite value. Filtering the endpoint would be wrong.
    x.property("edge", 20);
    y.property("edge", 10);
    // Each edge arm has both matches, an edge-only match and a membership-only match.
    // Distinct Integer operands expose swaps between all three parameter slots.
    var edgeMatches = new java.util.ArrayList<Object>();
    for (int value : List.of(10, 20)) {
      // Cold and warm queries require different membership members to accept the repeated target.
      var first =
          graph.addVertex(T.label, "PredicateTarget", "value", value + (value == 10 ? 1 : 2),
              "name", value == 10 ? "first" : "second", "edge", -1);
      var edgeOnly = graph.addVertex(T.label, "PredicateTarget", "value", value + 3,
          "name", "edge-only", "edge", -1);
      var memberOnly =
          graph.addVertex(T.label, "PredicateTarget", "value", value + (value == 10 ? 2 : 1),
              "name", "member-only", "edge", -1);
      edgeMatches.add(first.id());
      for (var start : List.of(a, b)) {
        start.addEdge("predicateFilteredLink", first, "edge", value + 100);
        start.addEdge("predicateFilteredLink", first, "edge", value + 100);
        start.addEdge("predicateFilteredLink", edgeOnly, "edge", value + 100);
        start.addEdge("predicateFilteredLink", memberOnly, "edge", -1);
      }
    }
    graph.tx().commit();
    var session = db(graph);
    var cache = GremlinPlanCache.instance(session);
    var flag =
        com.jetbrains.youtrackdb.api.config.GlobalConfiguration.QUERY_GREMLIN_POLYMORPHIC_BY_DEFAULT;
    var original = session.getConfiguration().getValueAsBoolean(flag);
    var runs = new AtomicInteger();
    cache.beforeUncachedPlanning = (input, context) -> runs.incrementAndGet();
    try {
      for (boolean poly : List.of(false, true)) {
        session.getConfiguration().setValue(flag, poly);
        for (boolean hasId : List.of(false, true)) {
          for (int arm = 0; arm < 16; arm++) {
            cache.invalidate();
            runs.set(0);
            InternalExecutionPlan template = null;
            List<?> cold = null;
            for (int route = 0; route < 3; route++) {
              var id = route == 0 ? a.id() : b.id();
              int value = route == 0 ? 10 : 20;
              var source = graph.traversal().withStrategies(
                  GremlinToMatchStrategy.withTranslationCache(route != 1));
              var query = predicateQuery(source, id, hasId, arm, value).asAdmin();
              var hits = cache.getHits();
              var translationHits = cache.getTranslationHits();
              query.applyStrategies();
              assertThat(query.getStartStep()).as("arm %s", arm)
                  .isInstanceOf(YTDBMatchPlanStep.class);
              var boundary = (YTDBMatchPlanStep<?, ?>) query.getStartStep();
              if (template == null) {
                template = boundary.getPlan();
              }
              assertThat(boundary.getPlan()).as("arm %s route %s", arm, route).isSameAs(template);
              assertThat(runs.get()).isEqualTo(1);
              assertThat(cache.getHits()).isEqualTo(hits + (route == 1 ? 1 : 0));
              assertThat(cache.getTranslationHits())
                  .isEqualTo(translationHits + (route == 2 ? 1 : 0));
              var rows = query.toList();
              if (arm >= 10) {
                var match = edgeMatches.get(route == 0 ? 0 : 1).toString();
                var name = route == 0 ? "first" : "second";
                if (arm == 10) {
                  assertThat(TranslatorEquivalenceSupport.sortedIds(rows))
                      .as("edge and membership intersection route %s", route)
                      .containsExactly(match, match);
                } else if (arm == 11) {
                  assertThat(rows).isEqualTo(List.of(2L));
                } else if (arm == 12) {
                  assertThat(TranslatorEquivalenceSupport.sortedStrings(rows))
                      .containsExactly(name, name);
                } else if (arm == 13 || arm == 14) {
                  assertThat(TranslatorEquivalenceSupport.sortedIds(rows))
                      .containsExactly(match);
                } else {
                  assertThat(rows.stream()
                      .map(row -> ((org.apache.tinkerpop.gremlin.structure.Vertex) row).id()
                          .toString())
                      .toList())
                      .containsExactly(match, match);
                }
              }
              assertThat(boundary.getPlan()).isNotSameAs(template);
              var expected = new java.util.LinkedHashMap<Object, Object>();
              expected.put(0, hasId ? (value == 10 ? "first" : "second") : id);
              expected.put(1, hasId ? id : (value == 10 ? "first" : "second"));
              expected.put(2, false);
              if (arm >= 10) {
                expected.put(3, value + 100);
                expected.put(4, value + 1);
                expected.put(5, value + 2);
              } else if (arm != 0 && arm != 9) {
                expected.put(3, value);
                if (arm == 7 || arm == 8) {
                  expected.put(4, value);
                  expected.put(5, "member" + value);
                }
              }
              assertThat(boundary.getPlan().getContext().getInputParameters()).isEqualTo(expected);
              assertThat(template.getContext().getInputParameters()).isNullOrEmpty();
              assertThat(template.prettyPrint(0, 2)).contains("FETCH FROM RID PARAMETER")
                  .doesNotContain(a.id().toString(), b.id().toString(), "first", "second");
              var nativeRows = predicateQuery(
                  source.withoutStrategies(GremlinToMatchStrategy.class), id, hasId, arm, value)
                  .toList();
              cache.setRuntimeRidStartEnabled(false);
              List<?> literalRows;
              try {
                literalRows = predicateQuery(source, id, hasId, arm, value).toList();
              } finally {
                cache.setRuntimeRidStartEnabled(true);
              }
              runs.decrementAndGet();
              if (arm >= 11) {
                assertThat(rows).as("ordered or projected arm %s", arm)
                    .isEqualTo(nativeRows).isEqualTo(literalRows);
              } else {
                assertThat(TranslatorEquivalenceSupport.sortedIdsOrValues(rows))
                    .as("arm %s route %s", arm, route)
                    .isEqualTo(TranslatorEquivalenceSupport.sortedIdsOrValues(nativeRows))
                    .isEqualTo(TranslatorEquivalenceSupport.sortedIdsOrValues(literalRows));
              }
              if (route == 0) {
                cold = rows;
              } else if (arm == 1 || arm == 7 || arm == 10 || arm >= 12) {
                assertThat(rows).as("different warm answer arm %s", arm).isNotEqualTo(cold);
              }
            }
          }
        }
      }
    } finally {
      session.getConfiguration().setValue(flag, original);
      cache.beforeUncachedPlanning = null;
      cache.setRuntimeRidStartEnabled(true);
    }
  }

  private static org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal<?, ?>
      predicateQuery(
          org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversalSource source,
          Object id, boolean hasId, int arm, int value) {
    var start = hasId ? source.V().has("start", value == 10 ? "first" : "second").hasId(id)
        : source.V(id).has("start", value == 10 ? "first" : "second");
    start.has("active", org.apache.tinkerpop.gremlin.process.traversal.P.neq(false));
    var hop = arm >= 10
        ? start.outE("predicateFilteredLink").has("edge", value + 100).inV()
        : start.out("predicateLink");
    hop.hasLabel("PredicateTarget");
    org.apache.tinkerpop.gremlin.process.traversal.P<?> p =
        org.apache.tinkerpop.gremlin.process.traversal.P.eq(value);
    if (arm >= 10) {
      hop.has("value", org.apache.tinkerpop.gremlin.process.traversal.P.within(
          value + 1, value + 2));
    } else if (arm != 0 && arm != 9) {
      p = switch (arm) {
        case 2 -> org.apache.tinkerpop.gremlin.process.traversal.P.neq(value);
        case 3 -> org.apache.tinkerpop.gremlin.process.traversal.P.lt(value);
        case 4 -> org.apache.tinkerpop.gremlin.process.traversal.P.lte(value);
        case 5 -> org.apache.tinkerpop.gremlin.process.traversal.P.gt(value);
        case 6 -> org.apache.tinkerpop.gremlin.process.traversal.P.gte(value);
        case 7 -> org.apache.tinkerpop.gremlin.process.traversal.P.within(
            value, value, "member" + value);
        case 8 -> org.apache.tinkerpop.gremlin.process.traversal.P.without(
            value, value, "member" + value);
        default -> p;
      };
      hop.has("value", p);
    }
    return switch (arm) {
      case 9, 11 -> hop.count();
      case 12 -> hop.values("name");
      case 13 -> hop.limit(1);
      case 14 -> hop.range(0, 1);
      case 15 -> hop.order().by("name");
      default -> hop;
    };
  }

  /**
   * Every exact scalar class survives runtime, literal and native execution with fresh bindings.
   * Each start reaches matching and nonmatching targets, so equality must reject a candidate.
   * The first two string properties compare the same predicate with and without a target index.
   */
  @Test
  public void exactScalarClassesHaveBehavioralParityAcrossWarmRoutes() {
    db(graph).getMetadata().getSchema().getClass("V")
        .createProperty("scalar1",
            com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.STRING)
        .createIndex(
            com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass.INDEX_TYPE.NOTUNIQUE);
    graph.tx().commit();
    var a = graph.addVertex(T.label, "ScalarPredicateStart");
    var b = graph.addVertex(T.label, "ScalarPredicateStart");
    var x = graph.addVertex(T.label, "ScalarPredicateTarget");
    var y = graph.addVertex(T.label, "ScalarPredicateTarget");
    Object[][] values = {{"first", "second"}, {"first", "second"}, {true, false},
        {(byte) 1, (byte) 2},
        {(short) 1, (short) 2}, {1, 2}, {1L, 2L}, {1F, 2F}, {1D, 2D},
        {new java.math.BigDecimal("1"), new java.math.BigDecimal("2")}};
    for (int i = 0; i < values.length; i++) {
      x.property("scalar" + i, values[i][0]);
      y.property("scalar" + i, values[i][1]);
    }
    a.addEdge("scalarPredicateLink", x);
    a.addEdge("scalarPredicateLink", x);
    a.addEdge("scalarPredicateLink", y);
    b.addEdge("scalarPredicateLink", y);
    b.addEdge("scalarPredicateLink", x);
    graph.tx().commit();
    var cache = GremlinPlanCache.instance(db(graph));
    var runs = new AtomicInteger();
    cache.beforeUncachedPlanning = (input, context) -> runs.incrementAndGet();
    try {
      for (int i = 0; i < values.length; i++) {
        cache.invalidate();
        runs.set(0);
        InternalExecutionPlan template = null;
        for (int route = 0; route < 3; route++) {
          var id = route == 0 ? a.id() : b.id();
          var value = values[i][route == 0 ? 0 : 1];
          var source = graph.traversal().withStrategies(
              GremlinToMatchStrategy.withTranslationCache(route != 1));
          var query = source.V(id).out("scalarPredicateLink").has("scalar" + i,
              org.apache.tinkerpop.gremlin.process.traversal.P.eq(
                  org.apache.tinkerpop.gremlin.process.traversal.step.GValue.of("value", value)))
              .asAdmin();
          var hits = cache.getHits();
          var translationHits = cache.getTranslationHits();
          query.applyStrategies();
          var boundary = (YTDBMatchPlanStep<?, ?>) query.getStartStep();
          if (template == null) {
            template = boundary.getPlan();
          }
          assertThat(boundary.getPlan()).isSameAs(template);
          assertThat(runs.get()).isEqualTo(1);
          assertThat(cache.getHits()).isEqualTo(hits + (route == 1 ? 1 : 0));
          assertThat(cache.getTranslationHits()).isEqualTo(translationHits + (route == 2 ? 1 : 0));
          var rows = TranslatorEquivalenceSupport.sortedIds(query.toList());
          assertThat(rows).hasSize(route == 0 ? 2 : 1);
          if (route == 0) {
            assertThat(rows).as("scalar %s cold matches only", i)
                .containsExactly(x.id().toString(), x.id().toString());
          } else {
            assertThat(rows).as("scalar %s warm route %s matches only", i, route)
                .containsExactly(y.id().toString());
          }
          assertThat(boundary.getPlan()).isNotSameAs(template);
          assertThat(template.getContext().getInputParameters()).isNullOrEmpty();
          assertThat(boundary.getPlan().getContext().getInputParameters())
              .isEqualTo(java.util.Map.of(0, id, 1, value));
          assertThat(rows).isEqualTo(TranslatorEquivalenceSupport.sortedIds(source
              .withoutStrategies(GremlinToMatchStrategy.class).V(id).out("scalarPredicateLink")
              .has("scalar" + i, value).toList()));
          cache.setRuntimeRidStartEnabled(false);
          try {
            assertThat(rows).isEqualTo(TranslatorEquivalenceSupport.sortedIds(source.V(id)
                .out("scalarPredicateLink").has("scalar" + i, value).toList()));
          } finally {
            cache.setRuntimeRidStartEnabled(true);
          }
          runs.decrementAndGet();
        }
      }
    } finally {
      cache.beforeUncachedPlanning = null;
      cache.setRuntimeRidStartEnabled(true);
    }
  }

  /** A loaded start filter observes transaction-local changes, mismatch, wrong class and deletion. */
  @Test
  public void startPredicatesRecheckCurrentRecordOnWarmCount() {
    var a = graph.addVertex(T.label, "CurrentPredicateStart", "active", true);
    var b = graph.addVertex(T.label, "CurrentPredicateStart", "active", true);
    var other = graph.addVertex(T.label, "OtherPredicateStart", "active", true);
    var target = graph.addVertex(T.label, "CurrentPredicateTarget");
    a.addEdge("currentPredicateLink", target);
    b.addEdge("currentPredicateLink", target);
    other.addEdge("currentPredicateLink", target);
    graph.tx().commit();
    var cache = GremlinPlanCache.instance(db(graph));
    cache.invalidate();
    var runs = new AtomicInteger();
    cache.beforeUncachedPlanning = (input, context) -> runs.incrementAndGet();
    try {
      for (int arm = 0; arm < 6; arm++) {
        Object id = arm == 0 ? a.id() : arm == 3 ? other.id()
            : arm == 4 ? new com.jetbrains.youtrackdb.internal.core.id.RecordId(
                ((com.jetbrains.youtrackdb.internal.core.id.RecordIdInternal) a.id())
                    .getCollectionId(),
                Long.MAX_VALUE)
                : b.id();
        if (arm == 1) {
          b.property("active", false);
        } else if (arm == 2) {
          b.property("active", true);
        } else if (arm == 5) {
          b.remove();
        }
        var query = graph.traversal().V(id).hasLabel("CurrentPredicateStart")
            .has("active", true).out("currentPredicateLink").count().asAdmin();
        query.applyStrategies();
        assertThat(query.getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
        var rows = query.toList();
        assertThat(rows).as("current record arm %s", arm)
            .containsExactly(arm == 0 || arm == 2 ? 1L : 0L);
        assertThat(runs.get()).isEqualTo(1);
        cache.setRuntimeRidStartEnabled(false);
        try {
          assertThat(graph.traversal().V(id).hasLabel("CurrentPredicateStart")
              .has("active", true).out("currentPredicateLink").count().toList()).isEqualTo(rows);
        } finally {
          cache.setRuntimeRidStartEnabled(true);
        }
        runs.decrementAndGet();
      }
    } finally {
      cache.beforeUncachedPlanning = null;
      cache.setRuntimeRidStartEnabled(true);
    }
  }

  /**
   * Label placement changes the translation key but not the two-property physical filter order.
   * Non-polymorphic mode adds its slotless class predicate without disturbing either binding.
   */
  @Test
  public void labelPlacementSharesPhysicalTemplateWithoutSwappingPropertyBindings() {
    var a = graph.addVertex(T.label, "CrossKeyStart");
    var b = graph.addVertex(T.label, "CrossKeyStart");
    var x = graph.addVertex(T.label, "CrossKeyTarget", "a", 1, "b", "first");
    var y = graph.addVertex(T.label, "CrossKeyTarget", "a", 2, "b", "second");
    a.addEdge("crossKeyLink", x);
    b.addEdge("crossKeyLink", y);
    graph.tx().commit();
    var session = db(graph);
    var flag =
        com.jetbrains.youtrackdb.api.config.GlobalConfiguration.QUERY_GREMLIN_POLYMORPHIC_BY_DEFAULT;
    var original = session.getConfiguration().getValueAsBoolean(flag);
    session.getConfiguration().setValue(flag, false);
    var cache = GremlinPlanCache.instance(session);
    cache.invalidate();
    var runs = new AtomicInteger();
    cache.beforeUncachedPlanning = (input, context) -> runs.incrementAndGet();
    try {
      InternalExecutionPlan template = null;
      GremlinShapeKey key = null;
      for (int route = 0; route < 3; route++) {
        var id = route == 0 ? a.id() : b.id();
        var hop = graph.traversal().V(id).out("crossKeyLink");
        if (route == 0) {
          hop.hasLabel("CrossKeyTarget").has("a", 1).has("b", "first");
        } else {
          hop.has("a", 2).hasLabel("CrossKeyTarget").has("b", "second");
        }
        var query = hop.asAdmin();
        var decision = RuntimeRidStartEligibility.evaluate(query, true);
        var shape = GremlinStepWalker.extractShape(query, session, false,
            com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.YTDBStrategyUtil
                .orderByNullsPlacements(query),
            false, decision);
        assertThat(shape.bindings()).isEqualTo(java.util.Map.of(0, id, 1, route == 0 ? 1 : 2,
            2, route == 0 ? "first" : "second"));
        if (key == null) {
          key = shape.key();
        } else {
          assertThat(shape.key()).isNotEqualTo(key);
        }
        long hits = cache.getHits();
        long translationHits = cache.getTranslationHits();
        query.applyStrategies();
        var boundary = (YTDBMatchPlanStep<?, ?>) query.getStartStep();
        if (template == null) {
          template = boundary.getPlan();
        }
        assertThat(boundary.getPlan()).isSameAs(template);
        assertThat(runs.get()).isEqualTo(1);
        assertThat(cache.getHits()).isEqualTo(hits + (route == 1 ? 1 : 0));
        assertThat(cache.getTranslationHits()).isEqualTo(translationHits + (route == 2 ? 1 : 0));
        assertThat(TranslatorEquivalenceSupport.sortedIds(query.toList()))
            .containsExactly((route == 0 ? x.id() : y.id()).toString());
        assertThat(boundary.getPlan()).isNotSameAs(template);
        assertThat(boundary.getPlan().getContext().getInputParameters())
            .isEqualTo(shape.bindings());
        assertThat(template.getContext().getInputParameters()).isNullOrEmpty();
      }
    } finally {
      session.getConfiguration().setValue(flag, original);
      cache.beforeUncachedPlanning = null;
    }
  }

  private static org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal<?, ?>
      structural(org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversalSource g,
          Object id, boolean hasId, int arm) {
    var start = hasId ? g.V().hasId(id) : g.V(id);
    var direction = org.apache.tinkerpop.gremlin.structure.Direction.OUT;
    String[] labels = {"structuralFirst", "structuralSecond"};
    if (arm >= 39) {
      arm = arm == 39 ? 6 : 7;
    } else if (arm >= 14) {
      int combination = (arm - 14) / 5;
      direction = switch (combination) {
        case 0 -> org.apache.tinkerpop.gremlin.structure.Direction.OUT;
        case 1, 2 -> org.apache.tinkerpop.gremlin.structure.Direction.IN;
        default -> org.apache.tinkerpop.gremlin.structure.Direction.BOTH;
      };
      if (combination == 0 || combination == 1 || combination == 3) {
        labels = new String[] {"structuralFirst"};
      }
      arm = switch ((arm - 14) % 5) {
        case 0 -> 0;
        case 1 -> 2;
        case 2 -> 3;
        case 3 -> 4;
        default -> 6;
      };
    }
    var hop = start.to(direction, labels);
    return switch (arm) {
      case 0 -> hop;
      case 1 -> hop.count();
      case 2 -> hop.values("name");
      case 3 -> hop.limit(2);
      case 4 -> hop.range(1, 3);
      case 5 -> hop.range(1, 1);
      case 6, 13 -> hop.order().by("name");
      case 7 -> hop.order().by("name", org.apache.tinkerpop.gremlin.process.traversal.Order.desc);
      case 8 -> hop.order().by("name").by(T.id);
      case 9 -> hop.order().by("name", org.apache.tinkerpop.gremlin.process.traversal.Order.desc)
          .by(T.id, org.apache.tinkerpop.gremlin.process.traversal.Order.desc);
      // Replace the just-added vertex hop with its explicit edge-count counterpart.
      case 10, 11, 12 -> {
        hop.asAdmin().removeStep(hop.asAdmin().getSteps().size() - 1);
        yield switch (arm) {
          case 10 -> start.outE("structuralFirst", "structuralSecond").count();
          case 11 -> start.inE("structuralFirst", "structuralSecond").count();
          default -> start.bothE("structuralFirst", "structuralSecond").count();
        };
      }
      default -> throw new AssertionError(arm);
    };
  }

  /** Missing, wrong-class and deleted starts retain the scalar zero on a warm count template. */
  @Test
  public void countMissingAndDeletedStartsReturnExactlyOneZero() {
    var a = graph.addVertex(T.label, "CountStart");
    var empty = graph.addVertex(T.label, "CountStart");
    var other = graph.addVertex(T.label, "CountOther");
    a.addEdge("countLink", other);
    a.addEdge("countLink", other);
    graph.tx().commit();
    var rid = (com.jetbrains.youtrackdb.internal.core.id.RecordIdInternal) a.id();
    var missing = new com.jetbrains.youtrackdb.internal.core.id.RecordId(
        rid.getCollectionId(), Long.MAX_VALUE);
    var cache = GremlinPlanCache.instance(db(graph));
    var runs = new AtomicInteger();
    cache.beforeUncachedPlanning = (input, context) -> runs.incrementAndGet();
    try {
      for (boolean hasId : List.of(false, true)) {
        cache.invalidate();
        runs.set(0);
        InternalExecutionPlan template = null;
        for (var id : List.of(a.id(), empty.id(), missing, other.id())) {
          var source = graph.traversal();
          var query = (hasId ? source.V().hasId(id) : source.V(id))
              .hasLabel("CountStart").out("countLink").count().asAdmin();
          query.applyStrategies();
          var boundary = (YTDBMatchPlanStep<?, ?>) query.getStartStep();
          if (template == null) {
            template = boundary.getPlan();
          }
          assertThat(boundary.getPlan()).isSameAs(template);
          assertThat(query.toList()).containsExactly(id.equals(a.id()) ? 2L : 0L);
          var nativeSource = graph.traversal().withoutStrategies(GremlinToMatchStrategy.class);
          assertThat((hasId ? nativeSource.V().hasId(id) : nativeSource.V(id))
              .hasLabel("CountStart").out("countLink").count().toList())
              .containsExactly(id.equals(a.id()) ? 2L : 0L);
        }
        assertThat(runs.get()).isEqualTo(1);
      }
      // Compare actual target READ events with the same RID, data and empty transaction cache.
      // Count may materialize targets in both plans, but runtime must not add any target reads.
      var target = new com.jetbrains.youtrackdb.internal.core.id.RecordId(
          (com.jetbrains.youtrackdb.internal.core.id.RecordIdInternal) other.id());
      var targetLoads = new AtomicInteger();
      RecordHook hook = new RecordHook() {
        @Override
        public void onUnregister() {
        }

        @Override
        public void onTrigger(TYPE type, DBRecord record) {
          if (type == TYPE.READ && target.equals(record.getIdentity())) {
            targetLoads.incrementAndGet();
          }
        }
      };
      int runtimeLoads = 0;
      List<?> runtimeRows = List.of();
      for (boolean runtime : List.of(true, false)) {
        graph.tx().commit();
        var session = db(graph);
        session.getLocalCache().clear();
        assertThat(session.getLocalCache().findRecord(target)).isNull();
        targetLoads.set(0);
        cache.setRuntimeRidStartEnabled(runtime);
        session.registerHook(hook);
        try {
          var rows = graph.traversal().V().hasId(a.id()).hasLabel("CountStart")
              .out("countLink").count().toList();
          assertThat(rows).containsExactly(2L);
          if (runtime) {
            runtimeRows = rows;
            runtimeLoads = targetLoads.get();
            assertThat(runs.get()).isEqualTo(1);
          } else {
            assertThat(rows).isEqualTo(runtimeRows);
            assertThat(runtimeLoads).as("runtime target READs versus literal target READs")
                .isLessThanOrEqualTo(targetLoads.get());
          }
        } finally {
          session.unregisterHook(hook);
          cache.setRuntimeRidStartEnabled(true);
        }
      }
      cache.setRuntimeRidStartEnabled(false);
      try {
        assertThat(graph.traversal().V(missing).hasLabel("CountStart")
            .out("countLink").count().toList()).containsExactly(0L);
      } finally {
        cache.setRuntimeRidStartEnabled(true);
      }
      var beforeDelete = runs.get();
      graph.traversal().V(a.id()).drop().iterate();
      assertThat(graph.traversal().V().hasId(a.id()).hasLabel("CountStart")
          .out("countLink").count().toList()).containsExactly(0L);
      graph.tx().commit();
      assertThat(graph.traversal().V().hasId(a.id()).hasLabel("CountStart")
          .out("countLink").count().toList()).containsExactly(0L);
      assertThat(runs.get()).isEqualTo(beforeDelete);
    } finally {
      cache.beforeUncachedPlanning = null;
    }
  }

  /**
   * Every unlabeled direction and final operation uses one template across both warm routes.
   * Parallel edges, subclasses, self-loops and absent values preserve occurrence multiplicity.
   * A large unindexed target population prevents literal prefetch, making READ comparison useful.
   */
  @Test
  public void unlabeledFinalsReuseTemplatesWithoutExtraTargetLoads() {
    var a = graph.addVertex(T.label, "UnlabeledVertex", "group", 1, "name", "a");
    var b = graph.addVertex(T.label, "UnlabeledVertex", "group", 2, "name", "b");
    var targets = new java.util.ArrayList<org.apache.tinkerpop.gremlin.structure.Vertex>();
    var schema = db(graph).getMetadata().getSchema();
    schema.createClass("UnlabeledChild", schema.getClass("E"));
    Object edgeId = null;
    for (int i = 0; i < 600; i++) {
      var target = i % 3 == 0
          ? graph.addVertex(T.label, "UnlabeledVertex", "group", i % 2 + 1)
          : graph.addVertex(T.label, "UnlabeledVertex", "group", i % 2 + 1,
              "name", "target" + i);
      targets.add(target);
      var start = i % 2 == 0 ? a : b;
      var edge = start.addEdge(i % 3 == 0 ? "UnlabeledChild" : "unlabeledOther", target);
      edgeId = edge.id();
      if (i % 5 == 0) {
        start.addEdge("UnlabeledChild", target);
      }
      target.addEdge("unlabeledOther", start);
    }
    a.addEdge("UnlabeledChild", a);
    a.addEdge("UnlabeledChild", a);
    b.addEdge("unlabeledOther", b);
    // Each predicate independently excludes a reachable target in every direction.
    for (var start : List.of(a, b)) {
      var wrongGroup = graph.addVertex(T.label, "UnlabeledVertex", "group", 0,
          "name", "excludedProperty");
      var wrongLabel = graph.addVertex(T.label, "UnlabeledOtherVertex", "group", 2,
          "name", "excludedLabel");
      for (var target : List.of(wrongGroup, wrongLabel)) {
        targets.add(target);
        start.addEdge("unlabeledOther", target);
        target.addEdge("unlabeledOther", start);
      }
    }
    graph.tx().commit();
    // Commit rewrites ChangeableRecordId coordinates. Hash only immutable, persistent copies.
    var ids = targets.stream().map(target -> new com.jetbrains.youtrackdb.internal.core.id.RecordId(
        (com.jetbrains.youtrackdb.internal.core.id.RecordIdInternal) target.id()))
        .collect(java.util.stream.Collectors.toSet());
    var session = db(graph);
    var cache = GremlinPlanCache.instance(session);
    var runs = new AtomicInteger();
    var inputs = new java.util.ArrayList<
        com.jetbrains.youtrackdb.internal.core.sql.executor.match.MatchPlanInputs>();
    cache.beforeUncachedPlanning = (input, context) -> {
      runs.incrementAndGet();
      inputs.add(input);
    };
    var loads = new AtomicInteger();
    RecordHook hook = new RecordHook() {
      @Override
      public void onUnregister() {
      }

      @Override
      public void onTrigger(TYPE type, DBRecord record) {
        if (type == TYPE.READ && ids.contains(record.getIdentity())) {
          loads.incrementAndGet();
        }
      }
    };
    var flag =
        com.jetbrains.youtrackdb.api.config.GlobalConfiguration.QUERY_GREMLIN_ORDER_INCLUDES_MISSING_KEY;
    var original = session.getConfiguration().getValueAsBoolean(flag);
    try {
      for (boolean missing : List.of(false, true)) {
        session.getConfiguration().setValue(flag, missing);
        for (var direction : org.apache.tinkerpop.gremlin.structure.Direction.values()) {
          for (boolean hasId : List.of(false, true)) {
            for (boolean filtered : List.of(false, true)) {
              for (int arm = 0; arm < 7; arm++) {
                if (filtered && (arm == 0 || arm == 6)) {
                  continue;
                }
                cache.invalidate();
                runs.set(0);
                inputs.clear();
                InternalExecutionPlan template = null;
                List<?> cold = null;
                for (int route = 0; route < 3; route++) {
                  Object id = route == 0 ? a.id() : b.id();
                  int value = route == 0 ? 1 : 2;
                  var source = graph.traversal().withStrategies(
                      GremlinToMatchStrategy.withTranslationCache(route != 1));
                  graph.tx().commit();
                  session = db(graph);
                  session.getLocalCache().clear();
                  loads.set(0);
                  session.registerHook(hook);
                  var query = unlabeled(source, id, hasId, direction, arm, filtered, value)
                      .asAdmin();
                  var hits = cache.getHits();
                  var translationHits = cache.getTranslationHits();
                  query.applyStrategies();
                  assertThat(query.getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
                  var boundary = (YTDBMatchPlanStep<?, ?>) query.getStartStep();
                  if (template == null) {
                    template = boundary.getPlan();
                  }
                  assertThat(boundary.getPlan()).isSameAs(template);
                  assertThat(runs.get()).isEqualTo(1);
                  assertThat(cache.getHits()).isEqualTo(hits + (route == 1 ? 1 : 0));
                  assertThat(cache.getTranslationHits())
                      .isEqualTo(translationHits + (route == 2 ? 1 : 0));
                  List<?> rows;
                  try {
                    rows = query.toList();
                  } finally {
                    session.unregisterHook(hook);
                  }
                  int runtimeLoads = loads.get();
                  if (!filtered && (arm == 1 || arm == 6)) {
                    long expectedCount = switch (direction) {
                      case OUT -> route == 0 ? 364L : 363L;
                      case IN -> route == 0 ? 304L : 303L;
                      case BOTH -> route == 0 ? 668L : 666L;
                    };
                    assertThat(rows).isEqualTo(List.of(expectedCount));
                  }
                  if (filtered) {
                    if (arm == 1) {
                      long expectedCount = switch (direction) {
                        case OUT -> route == 0 ? 362L : 361L;
                        case IN -> route == 0 ? 302L : 301L;
                        case BOTH -> route == 0 ? 664L : 662L;
                      };
                      assertThat(rows).isEqualTo(List.of(expectedCount));
                    } else {
                      assertThat(rows).isNotEmpty();
                      if (arm == 2) {
                        assertThat(rows.stream().map(Object::toString).toList())
                            .doesNotContain("excludedProperty", "excludedLabel");
                      } else {
                        assertThat(rows).allSatisfy(row -> {
                          var vertex = (org.apache.tinkerpop.gremlin.structure.Vertex) row;
                          assertThat(vertex.label()).isEqualTo("UnlabeledVertex");
                          assertThat((int) vertex.value("group")).isGreaterThanOrEqualTo(value);
                        });
                      }
                    }
                  }
                  assertThat(boundary.getPlan()).isNotSameAs(template);
                  var expected = new java.util.LinkedHashMap<Object, Object>();
                  expected.put(0, id);
                  if (filtered) {
                    expected.put(1, value);
                    expected.put(2, value);
                  }
                  assertThat(boundary.getPlan().getContext().getInputParameters())
                      .isEqualTo(expected);
                  assertThat(template.getContext().getInputParameters()).isNullOrEmpty();
                  assertThat(template.prettyPrint(0, 2)).contains("FETCH FROM RID PARAMETER")
                      .doesNotContain("PREFETCH", "INDEX ORDERED", a.id().toString(),
                          b.id().toString());
                  var nativeRows = unlabeled(
                      source.withoutStrategies(GremlinToMatchStrategy.class), id, hasId,
                      direction, arm, filtered, value).toList();
                  cache.setRuntimeRidStartEnabled(false);
                  graph.tx().commit();
                  session = db(graph);
                  session.getLocalCache().clear();
                  loads.set(0);
                  session.registerHook(hook);
                  try {
                    var literal = unlabeled(source, id, hasId, direction, arm, filtered, value)
                        .asAdmin();
                    literal.applyStrategies();
                    var literalBoundary = (YTDBMatchPlanStep<?, ?>) literal.getStartStep();
                    assertThat(literalBoundary.getPlan().prettyPrint(0, 2))
                        // Literal RID sources can prefetch the single root. Target aliases must not.
                        .doesNotContain("PREFETCH $g2m_anon");
                    assertThat(matchStructure(boundary.getPlan()))
                        .isEqualTo(matchStructure(literalBoundary.getPlan()));
                    assertThat(inputs.getFirst().orderCollationClasses())
                        .isEqualTo(inputs.getLast().orderCollationClasses());
                    var literalRows = literal.toList();
                    if (arm == 2) {
                      assertThat(loads.get()).as("values must observe real target READs")
                          .isPositive();
                    }
                    assertThat(runtimeLoads).as("target READs outside prefetch")
                        .isLessThanOrEqualTo(loads.get());
                    if (arm >= 3 && arm <= 5) {
                      assertThat(rows).isEqualTo(nativeRows).isEqualTo(literalRows);
                    } else {
                      assertThat(TranslatorEquivalenceSupport.sortedIdsOrValues(rows))
                          .isEqualTo(TranslatorEquivalenceSupport.sortedIdsOrValues(nativeRows))
                          .isEqualTo(TranslatorEquivalenceSupport.sortedIdsOrValues(literalRows));
                    }
                  } finally {
                    session.unregisterHook(hook);
                    cache.setRuntimeRidStartEnabled(true);
                  }
                  runs.decrementAndGet();
                  if (route == 0) {
                    cold = rows;
                  } else {
                    // Each RID has distinct scalar counts as well as distinct vertex/value rows.
                    assertThat(rows).isNotEqualTo(cold);
                  }
                }
              }
            }
          }
        }
      }
      // An edge passed to V is a wrong-class start, not an incident-edge count.
      for (var direction : org.apache.tinkerpop.gremlin.structure.Direction.values()) {
        for (var id : List.of(edgeId, new com.jetbrains.youtrackdb.internal.core.id.RecordId(
            ((com.jetbrains.youtrackdb.internal.core.id.RecordIdInternal) a.id())
                .getCollectionId(),
            Long.MAX_VALUE))) {
          assertThat(graph.traversal().V(id).to(direction).count().toList())
              .containsExactly(0L);
        }
      }
    } finally {
      db(graph).getConfiguration().setValue(flag, original);
      cache.beforeUncachedPlanning = null;
      cache.setRuntimeRidStartEnabled(true);
    }
  }

  /** Start-only filters retain warm runtime count templates for written vertex and edge hops. */
  @Test
  public void startFilteredUnlabeledCountsReuseTemplates() {
    var a = graph.addVertex(T.label, "StartFiltered", "group", 1);
    var b = graph.addVertex(T.label, "StartFiltered", "group", 2);
    a.addEdge("startFilteredLink", b);
    graph.tx().commit();
    var cache = GremlinPlanCache.instance(db(graph));
    var runs = new AtomicInteger();
    cache.beforeUncachedPlanning = (input, context) -> {
      assertThat(input.runtimeRidStarts()).hasSize(1);
      runs.incrementAndGet();
    };
    try {
      for (var direction : org.apache.tinkerpop.gremlin.structure.Direction.values()) {
        for (boolean edge : List.of(false, true)) {
          cache.invalidate();
          runs.set(0);
          InternalExecutionPlan template = null;
          for (int route = 0; route < 3; route++) {
            var id = route == 0 ? a.id() : b.id();
            int value = route == 0 ? 1 : 2;
            var source = graph.traversal().withStrategies(
                GremlinToMatchStrategy.withTranslationCache(route != 1));
            var query = startFilteredCount(source, id, value, direction, edge).asAdmin();
            query.applyStrategies();
            assertThat(query.getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
            var boundary = (YTDBMatchPlanStep<?, ?>) query.getStartStep();
            if (template == null) {
              template = boundary.getPlan();
            }
            assertThat(boundary.getPlan()).isSameAs(template);
            assertThat(template.prettyPrint(0, 2)).contains("FETCH FROM RID PARAMETER");
            assertThat(runs.get()).isEqualTo(1);
            var rows = query.toList();
            assertThat(rows).isEqualTo(startFilteredCount(
                source.withoutStrategies(GremlinToMatchStrategy.class),
                id, value, direction, edge).toList());
            cache.setRuntimeRidStartEnabled(false);
            cache.beforeUncachedPlanning = null;
            try {
              assertThat(rows).isEqualTo(
                  startFilteredCount(source, id, value, direction, edge).toList());
            } finally {
              cache.setRuntimeRidStartEnabled(true);
              cache.beforeUncachedPlanning = (input, context) -> {
                assertThat(input.runtimeRidStarts()).hasSize(1);
                runs.incrementAndGet();
              };
            }
          }
        }
      }
    } finally {
      cache.beforeUncachedPlanning = null;
      cache.setRuntimeRidStartEnabled(true);
    }
  }

  private static org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal<?, Long>
      startFilteredCount(
          org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversalSource source,
          Object id, int value, org.apache.tinkerpop.gremlin.structure.Direction direction,
          boolean edge) {
    var start = source.V(id).has("group", value);
    return edge ? start.toE(direction).count() : start.to(direction).count();
  }

  /** An existing isolated vertex returns scalar zero from the same template as a connected start. */
  @Test
  public void isolatedUnlabeledCountUsesWarmRuntimeTemplate() {
    var a = graph.addVertex(T.label, "IsolatedStart");
    var empty = graph.addVertex(T.label, "IsolatedStart");
    var target = graph.addVertex(T.label, "IsolatedStart");
    a.addEdge("isolatedLink", target);
    graph.tx().commit();
    var cache = GremlinPlanCache.instance(db(graph));
    var runs = new AtomicInteger();
    cache.beforeUncachedPlanning = (input, context) -> {
      assertThat(input.runtimeRidStarts()).hasSize(1);
      runs.incrementAndGet();
    };
    try {
      for (var direction : org.apache.tinkerpop.gremlin.structure.Direction.values()) {
        cache.invalidate();
        runs.set(0);
        var cold = graph.traversal().V(a.id()).to(direction).count().asAdmin();
        cold.applyStrategies();
        var template = ((YTDBMatchPlanStep<?, ?>) cold.getStartStep()).getPlan();
        cold.toList();
        for (boolean translation : List.of(false, true)) {
          var source = graph.traversal().withStrategies(
              GremlinToMatchStrategy.withTranslationCache(translation));
          var warm = source.V(empty.id()).to(direction).count().asAdmin();
          warm.applyStrategies();
          assertThat(warm.getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
          assertThat(((YTDBMatchPlanStep<?, ?>) warm.getStartStep()).getPlan())
              .isSameAs(template);
          assertThat(template.prettyPrint(0, 2)).contains("FETCH FROM RID PARAMETER");
          assertThat(warm.toList()).containsExactly(0L);
          assertThat(runs.get()).isEqualTo(1);
          assertThat(source.withoutStrategies(GremlinToMatchStrategy.class)
              .V(empty.id()).to(direction).count().toList()).containsExactly(0L);
        }
        cache.setRuntimeRidStartEnabled(false);
        cache.beforeUncachedPlanning = null;
        try {
          assertThat(graph.traversal().V(empty.id()).to(direction).count().toList())
              .containsExactly(0L);
        } finally {
          cache.setRuntimeRidStartEnabled(true);
          cache.beforeUncachedPlanning = (input, context) -> {
            assertThat(input.runtimeRidStarts()).hasSize(1);
            runs.incrementAndGet();
          };
        }
      }
    } finally {
      cache.beforeUncachedPlanning = null;
      cache.setRuntimeRidStartEnabled(true);
    }
  }

  private static List<String> matchStructure(InternalExecutionPlan plan) {
    // The RID parameter shifts predicate slots by one relative to literal translation.
    return plan.getSteps().stream()
        .filter(
            step -> step instanceof com.jetbrains.youtrackdb.internal.core.sql.executor.match.MatchStep)
        .map(step -> ((com.jetbrains.youtrackdb.internal.core.sql.executor.match.MatchStep) step)
            .prettyPrint(0, 2).replaceAll("\\?\\d+", "?"))
        .toList();
  }

  private static org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal<?, ?>
      unlabeled(
          org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversalSource source,
          Object id, boolean hasId, org.apache.tinkerpop.gremlin.structure.Direction direction,
          int arm, boolean filtered, int value) {
    var start = hasId ? source.V().hasId(id) : source.V(id);
    if (filtered) {
      start.has("group", value);
    }
    if (arm == 6) {
      return start.toE(direction).count();
    }
    var hop = start.to(direction);
    if (filtered) {
      hop.hasLabel("UnlabeledVertex").has("group",
          org.apache.tinkerpop.gremlin.process.traversal.P.gte(value));
    }
    return switch (arm) {
      case 0 -> hop;
      case 1 -> hop.count();
      case 2 -> hop.values("name");
      case 3 -> hop.order().by("name");
      case 4 -> hop.order().by("name").by(T.id);
      default -> hop.order().by("name", org.apache.tinkerpop.gremlin.process.traversal.Order.desc)
          .by(T.id, org.apache.tinkerpop.gremlin.process.traversal.Order.desc);
    };
  }

  /** Removal after a real builder return never makes the surviving shared template owned. */
  @Test
  public void postReturnInvalidationStillCopiesOnOpen() throws Exception {
    var a = graph.addVertex(T.label, "OwnershipPerson");
    var b = graph.addVertex(T.label, "OwnershipPerson");
    var x = graph.addVertex(T.label, "OwnershipPerson");
    a.addEdge("ownershipLink", x);
    b.addEdge("ownershipLink", a);
    graph.tx().commit();
    var session = db(graph);
    var cache = GremlinPlanCache.instance(session);
    var runs = new AtomicInteger();
    cache.beforeUncachedPlanning = (inputs, context) -> runs.incrementAndGet();
    var returned = new CountDownLatch(1);
    var removed = new CountDownLatch(1);
    var failure = new AtomicReference<Throwable>();
    var worker = new Thread(() -> {
      try {
        await(returned);
        cache.invalidate();
      } catch (Throwable t) {
        failure.set(t);
      } finally {
        removed.countDown();
      }
    });
    try {
      var source =
          graph.traversal().withStrategies(GremlinToMatchStrategy.withTranslationCache(false));
      var cold = source.V(a.id()).out("ownershipLink").asAdmin();
      cold.applyStrategies();
      var originalTemplate = ((YTDBMatchPlanStep<?, ?>) cold.getStartStep()).getPlan();
      var publishing = org.mockito.Mockito.spy(originalTemplate);
      org.mockito.Mockito
          .doAnswer(invocation -> org.mockito.Mockito.spy(invocation.callRealMethod()))
          .when(publishing).copy(org.mockito.ArgumentMatchers.any());
      var raw = source.V(a.id()).out("ownershipLink").asAdmin();
      var decision = RuntimeRidStartEligibility.evaluate(raw, true);
      var result = GremlinToMatchTranslator.translate(raw, null, null, null, decision);
      var fp = GremlinPlanFingerprint.fingerprint(result.inputs(), result.shaping());
      cache.putInternal(fp, publishing, session,
          new CacheScope(cache.getInvalidationCounter(), true, session));
      var template = cache.peekStored(fp);
      org.mockito.Mockito.clearInvocations(template);
      var survivor = source.V(a.id()).out("ownershipLink").asAdmin();
      survivor.applyStrategies();
      assertThat(((YTDBMatchPlanStep<?, ?>) survivor.getStartStep()).getPlan()).isSameAs(template);
      worker.start();
      var strategy = new GremlinToMatchStrategy(t -> GremlinToMatchTranslator.translate(t,
          null, null, null, RuntimeRidStartEligibility.evaluate(t, true)), builder(entry -> {
            assertThat(entry.value).isSameAs(template);
            returned.countDown();
            await(removed);
          }));
      var query = graph.traversal().withoutStrategies(GremlinToMatchStrategy.class)
          .V(b.id()).out("ownershipLink").asAdmin();
      strategy.apply(query);
      var boundary = (YTDBMatchPlanStep<?, ?>) query.getStartStep();
      assertThat(boundary.getPlan()).isSameAs(template);
      assertThat(query.toList())
          .extracting(v -> ((org.apache.tinkerpop.gremlin.structure.Vertex) v).id())
          .containsExactly(a.id());
      assertThat(boundary.getPlan()).isNotSameAs(template);
      query.close();
      org.mockito.Mockito.verify(template, org.mockito.Mockito.never()).start();
      org.mockito.Mockito.verify(template, org.mockito.Mockito.never()).close();
      assertThat(survivor.toList()).hasSize(1);
      assertThat(((YTDBMatchPlanStep<?, ?>) survivor.getStartStep()).getPlan())
          .isNotSameAs(template).isNotSameAs(boundary.getPlan());
      assertThat(template.getContext().getInputParameters()).isNullOrEmpty();
      org.mockito.Mockito.verify(template, org.mockito.Mockito.never()).start();
      org.mockito.Mockito.verify(template, org.mockito.Mockito.never()).close();
      assertThat(runs.get()).isEqualTo(1);
    } finally {
      returned.countDown();
      removed.countDown();
      worker.join(30000);
      cache.beforeUncachedPlanning = null;
    }
    assertThat(worker.isAlive()).isFalse();
    assertThat(failure.get()).isNull();
  }

  /**
   * Invalidation after a union child's production holder returns cannot transfer template ownership.
   * Both this boundary and a later boundary must copy the retained holder independently.
   */
  @Test
  public void postReturnUnionInvalidationStillCopiesChildren() throws Exception {
    var a = graph.addVertex(T.label, "UnionOwnershipPerson");
    var b = graph.addVertex(T.label, "UnionOwnershipPerson");
    a.addEdge("unionOwnershipLink", b);
    graph.tx().commit();
    var session = db(graph);
    var cache = GremlinPlanCache.instance(session);
    var child = GremlinToMatchTranslator.translate(graph.traversal().V()
        .hasLabel("UnionOwnershipPerson").out("unionOwnershipLink").asAdmin());
    assertThat(child).isNotNull();
    var scope = new CacheScope(cache.getGeneration(), true, session);
    var initial = GremlinToMatchStrategy.buildPlanEntry(session, child, scope);
    assertThat(initial.sharedPlanTemplate).isTrue();
    var publisher = org.mockito.Mockito.spy(initial.value);
    org.mockito.Mockito.doAnswer(invocation -> org.mockito.Mockito.spy(invocation.callRealMethod()))
        .when(publisher).copy(org.mockito.ArgumentMatchers.any());
    var fingerprint = GremlinPlanFingerprint.fingerprint(child.inputs(), child.shaping());
    cache.putInternal(fingerprint, publisher, session, scope);
    var template = cache.peekStored(fingerprint);
    org.mockito.Mockito.clearInvocations(template);
    var multi = GremlinToMatchTranslator.TranslationResult.multiPlan(
        List.of(new GremlinToMatchTranslator.TranslationResult.ChildPlan(
            child.inputs(), child.inputParameters(), child.cacheEligible())),
        List.of(), child.boundaryAlias(), child.outputType(), child.returnClass(), child.shaping());
    var returned = new CountDownLatch(1);
    var removed = new CountDownLatch(1);
    var failure = new AtomicReference<Throwable>();
    var retained = new AtomicReference<GremlinPlanCache.Entry<InternalExecutionPlan>>();
    var worker = new Thread(() -> {
      try {
        await(returned);
        cache.invalidate();
      } catch (Throwable t) {
        failure.set(t);
      } finally {
        removed.countDown();
      }
    });
    worker.start();
    try {
      var strategy = new GremlinToMatchStrategy(t -> multi, builder(entry -> {
        assertThat(entry.value).isSameAs(template);
        assertThat(entry.sharedPlanTemplate).isTrue();
        retained.set(entry);
        returned.countDown();
        await(removed);
      }));
      var query = graph.traversal().withoutStrategies(GremlinToMatchStrategy.class).V().asAdmin();
      strategy.apply(query);
      assertThat(query.getStartStep()).isInstanceOf(MultiPlanMatchStep.class);
      var boundary = (MultiPlanMatchStep<?, ?>) query.getStartStep();
      var copy = boundary.getPlans().getFirst();
      assertThat(copy).isNotSameAs(template);
      assertThat(cache.peekStored(fingerprint)).isNull();
      assertThat(TranslatorEquivalenceSupport.sortedIds(query.toList()))
          .containsExactly(b.id().toString());
      query.close();
      org.mockito.Mockito.verify(template, org.mockito.Mockito.never()).start();
      org.mockito.Mockito.verify(template, org.mockito.Mockito.never()).close();

      // A retained production holder remains shared even when installed by another boundary later.
      var survivor =
          graph.traversal().withoutStrategies(GremlinToMatchStrategy.class).V().asAdmin();
      new GremlinToMatchStrategy(t -> multi, (db, translation, access) -> retained.get())
          .apply(survivor);
      assertThat(survivor.getStartStep()).isInstanceOf(MultiPlanMatchStep.class);
      var survivorCopy = ((MultiPlanMatchStep<?, ?>) survivor.getStartStep()).getPlans().getFirst();
      assertThat(survivorCopy).isNotSameAs(template).isNotSameAs(copy);
      assertThat(TranslatorEquivalenceSupport.sortedIds(survivor.toList()))
          .containsExactly(b.id().toString());
      survivor.close();
      org.mockito.Mockito.verify(template, org.mockito.Mockito.never()).start();
      org.mockito.Mockito.verify(template, org.mockito.Mockito.never()).close();
    } finally {
      returned.countDown();
      removed.countDown();
      worker.join(30000);
    }
    assertThat(worker.isAlive()).isFalse();
    assertThat(failure.get()).isNull();
  }

  /** A real cached empty adjacency observes data-only growth without changing its generation. */
  @Test
  public void cachedEmptyTargetSeesCommittedLinksAndTransactionChanges() {
    var a = graph.addVertex(T.label, "GrowthPerson");
    // Create the label before warming, without giving the measured start an outgoing edge.
    var b = graph.addVertex(T.label, "GrowthPerson");
    b.addEdge("growthLink", a);
    graph.tx().commit();
    var cache = GremlinPlanCache.instance(db(graph));
    var inputs = new java.util.ArrayList<
        com.jetbrains.youtrackdb.internal.core.sql.executor.match.MatchPlanInputs>();
    cache.beforeUncachedPlanning = (input, context) -> {
      if (!input.runtimeRidStarts().isEmpty()) {
        inputs.add(input);
      }
    };
    try {
      var cold = graph.traversal().V(a.id()).out("growthLink").asAdmin();
      cold.applyStrategies();
      var template = ((YTDBMatchPlanStep<?, ?>) cold.getStartStep()).getPlan();
      assertThat(template.canBeCached()).isTrue();
      assertThat(inputs).hasSize(1);
      var fp = GremlinPlanFingerprint.fingerprint(inputs.getFirst(), ResultShaping.NONE);
      assertThat(cache.peekStored(fp)).isSameAs(template);
      assertThat(cold.toList()).isEmpty();
      var generation = cache.getInvalidationCounter();
      graph.tx().commit();
      graph.traversal().V(a.id()).next().addEdge("growthLink", graph.traversal().V(b.id()).next());
      graph.tx().commit();
      assertThat(cache.getInvalidationCounter()).isEqualTo(generation);
      for (boolean hasId : List.of(false, true)) {
        var source = graph.traversal();
        var query =
            (hasId ? source.V().hasId(a.id()) : source.V(a.id())).out("growthLink").asAdmin();
        query.applyStrategies();
        assertThat(((YTDBMatchPlanStep<?, ?>) query.getStartStep()).getPlan()).isSameAs(template);
        assertThat(TranslatorEquivalenceSupport.sortedIds(query.toList()))
            .containsExactly(b.id().toString());
      }
      assertThat(inputs).hasSize(1);
      var persistent = (com.jetbrains.youtrackdb.internal.core.id.RecordIdInternal) a.id();
      var missing = new com.jetbrains.youtrackdb.internal.core.id.RecordId(
          persistent.getCollectionId(), Long.MAX_VALUE);
      assertThat(graph.traversal().V(missing).out("growthLink").toList()).isEmpty();
      assertThat(graph.traversal().withoutStrategies(GremlinToMatchStrategy.class)
          .V(missing).out("growthLink").toList()).isEmpty();
      graph.traversal().V(a.id()).outE("growthLink").drop().iterate();
      assertThat(graph.traversal().V(a.id()).out("growthLink").toList()).isEmpty();
      graph.tx().rollback();
      assertThat(TranslatorEquivalenceSupport
          .sortedIds(graph.traversal().V(a.id()).out("growthLink").toList()))
          .containsExactly(b.id().toString());
      graph.traversal().V(a.id()).drop().iterate();
      assertThat(graph.traversal().V(a.id()).out("growthLink").toList()).isEmpty();
      graph.tx().rollback();
      assertThat(graph.traversal().V(a.id()).out("growthLink").toList()).hasSize(1);
      graph.traversal().V(a.id()).drop().iterate();
      graph.tx().commit();
      assertThat(graph.traversal().V(a.id()).out("growthLink").toList()).isEmpty();
      var nativeSource = graph.traversal().withoutStrategies(GremlinToMatchStrategy.class);
      assertThat(nativeSource.V(a.id()).out("growthLink").toList()).isEmpty();
      assertThat(inputs).hasSize(1);
    } finally {
      cache.beforeUncachedPlanning = null;
    }
  }

  /** An uncommitted create stays literal, then its persistent identity reuses the runtime shape. */
  @Test
  public void pendingCreateIsLiteralAndCommittedCreateReusesWarmTemplate() {
    var a = graph.addVertex(T.label, "CreatedPerson");
    var b = graph.addVertex(T.label, "CreatedPerson");
    a.addEdge("createdLink", b);
    graph.tx().commit();
    var cache = GremlinPlanCache.instance(db(graph));
    var attempts = new java.util.ArrayList<
        com.jetbrains.youtrackdb.internal.core.sql.executor.match.MatchPlanInputs>();
    cache.beforeUncachedPlanning = (input, context) -> attempts.add(input);
    try {
      var cold = graph.traversal().V(a.id()).out("createdLink").asAdmin();
      cold.applyStrategies();
      var template = ((YTDBMatchPlanStep<?, ?>) cold.getStartStep()).getPlan();
      assertThat(cold.toList()).hasSize(1);
      var target =
          graph.traversal().withoutStrategies(GremlinToMatchStrategy.class).V(b.id()).next();
      var pending = graph.addVertex(T.label, "CreatedPerson");
      pending.addEdge("createdLink", target);
      var query = graph.traversal().V(pending.id()).out("createdLink").asAdmin();
      assertThat(RuntimeRidStartEligibility.evaluate(query, true)).isNull();
      query.applyStrategies();
      assertThat(query.toList()).hasSize(1);
      assertThat(attempts).hasSize(2);
      assertThat(attempts.getLast().runtimeRidStarts()).isEmpty();
      graph.tx().commit();
      var committed = graph.traversal().V(pending.id()).out("createdLink").asAdmin();
      committed.applyStrategies();
      var boundary = (YTDBMatchPlanStep<?, ?>) committed.getStartStep();
      assertThat(boundary.getPlan()).isSameAs(template);
      assertThat(committed.toList()).hasSize(1);
      assertThat(boundary.getPlan()).isNotSameAs(template);
      assertThat(attempts).hasSize(2);
    } finally {
      cache.beforeUncachedPlanning = null;
    }
  }

  /** Warm base-class templates must recheck subclass and unrelated starts in the current mode. */
  @Test
  public void warmClassConstraintChecksActualStartInBothModes() {
    var session = db(graph);
    session.createVertexClass("ClassBase");
    session.createClass("ClassSub", "ClassBase");
    session.createVertexClass("ClassOther");
    graph.tx().commit();
    var base = graph.addVertex(T.label, "ClassBase");
    var sub = graph.addVertex(T.label, "ClassSub");
    var other = graph.addVertex(T.label, "ClassOther");
    for (var v : List.of(base, sub, other)) {
      v.addEdge("classLink", other);
    }
    graph.tx().commit();
    var cache = GremlinPlanCache.instance(db(graph));
    var runs = new AtomicInteger();
    cache.beforeUncachedPlanning = (input, context) -> runs.incrementAndGet();
    var config = db(graph).getConfiguration();
    var flag =
        com.jetbrains.youtrackdb.api.config.GlobalConfiguration.QUERY_GREMLIN_POLYMORPHIC_BY_DEFAULT;
    var original = config.getValueAsBoolean(flag);
    try {
      for (boolean poly : List.of(true, false)) {
        config.setValue(flag, poly);
        for (boolean hasId : List.of(false, true)) {
          cache.invalidate();
          runs.set(0);
          InternalExecutionPlan template = null;
          for (var id : List.of(base.id(), sub.id(), other.id())) {
            var source = graph.traversal();
            var q = (hasId ? source.V().hasId(id) : source.V(id)).hasLabel("ClassBase")
                .out("classLink").asAdmin();
            q.applyStrategies();
            var step = (YTDBMatchPlanStep<?, ?>) q.getStartStep();
            if (template == null) {
              template = step.getPlan();
            }
            assertThat(step.getPlan()).isSameAs(template);
            var rows = TranslatorEquivalenceSupport.sortedIds(q.toList());
            var nativeSource = graph.traversal().withoutStrategies(GremlinToMatchStrategy.class);
            var nativeQ = (hasId ? nativeSource.V().hasId(id) : nativeSource.V(id))
                .hasLabel("ClassBase").out("classLink");
            assertThat(rows).isEqualTo(TranslatorEquivalenceSupport.sortedIds(nativeQ.toList()));
            assertThat(rows).hasSize(id.equals(base.id()) || poly && id.equals(sub.id()) ? 1 : 0);
            assertThat(step.getPlan()).isNotSameAs(template);
            assertThat(step.getPlan().getContext().getInputParameters())
                .isEqualTo(java.util.Map.of(0, id));
          }
          assertThat(runs.get()).isEqualTo(1);
        }
      }
    } finally {
      config.setValue(flag, original);
      cache.beforeUncachedPlanning = null;
    }
  }

  /** Runtime plans skip shared maps during schema transactions and rebuild after committed DDL. */
  @Test
  public void runtimeSchemaChangesBypassAndInvalidateBothMaps() {
    var a = graph.addVertex(T.label, "SchemaPerson");
    var b = graph.addVertex(T.label, "SchemaPerson");
    a.addEdge("schemaLink", b);
    graph.tx().commit();
    var cache = GremlinPlanCache.instance(db(graph));
    var attempts = new AtomicInteger();
    cache.beforeUncachedPlanning = (input, context) -> attempts.incrementAndGet();
    try {
      var cold = graph.traversal().V(a.id()).out("schemaLink").asAdmin();
      cold.applyStrategies();
      var template = ((YTDBMatchPlanStep<?, ?>) cold.getStartStep()).getPlan();
      assertThat(cold.toList()).hasSize(1);
      var hits = cache.getHits();
      var misses = cache.getMisses();
      var th = cache.getTranslationHits();
      var tm = cache.getTranslationMisses();
      db(graph).createClass("RuntimeTxOnly");
      var local = graph.traversal().V(a.id()).out("schemaLink").asAdmin();
      local.applyStrategies();
      var localStep = (YTDBMatchPlanStep<?, ?>) local.getStartStep();
      var owned = localStep.getPlan();
      assertThat(owned).isNotSameAs(template);
      assertThat(local.toList()).hasSize(1);
      assertThat(localStep.getPlan()).isSameAs(owned);
      assertThat(cache.getHits()).isEqualTo(hits);
      assertThat(cache.getMisses()).isEqualTo(misses);
      assertThat(cache.getTranslationHits()).isEqualTo(th);
      assertThat(cache.getTranslationMisses()).isEqualTo(tm);
      graph.tx().rollback();
      var restored = graph.traversal().V(a.id()).out("schemaLink").asAdmin();
      restored.applyStrategies();
      assertThat(((YTDBMatchPlanStep<?, ?>) restored.getStartStep()).getPlan()).isSameAs(template);
      assertThat(restored.toList()).hasSize(1);
      var generation = cache.getInvalidationCounter();
      db(graph).createClass("RuntimeCommitted");
      graph.tx().commit();
      assertThat(cache.getInvalidationCounter()).isGreaterThan(generation);
      var rebuilt = graph.traversal().V(a.id()).out("schemaLink").asAdmin();
      rebuilt.applyStrategies();
      assertThat(((YTDBMatchPlanStep<?, ?>) rebuilt.getStartStep()).getPlan())
          .isNotSameAs(template);
      assertThat(rebuilt.toList()).hasSize(1);
      assertThat(attempts.get()).isEqualTo(3);
    } finally {
      cache.beforeUncachedPlanning = null;
    }
  }

  /** Lazy clones, unchanged reset and closed reopen retain per-execution state on real cache hits. */
  @Test
  public void publishedTemplateHasIndependentLazyClonesAndReopens() throws Exception {
    var a = graph.addVertex(T.label, "LifecyclePerson");
    var b = graph.addVertex(T.label, "LifecyclePerson");
    a.addEdge("lifecycleLink", b);
    graph.tx().commit();
    var cache = GremlinPlanCache.instance(db(graph));
    var inputs = new AtomicReference<
        com.jetbrains.youtrackdb.internal.core.sql.executor.match.MatchPlanInputs>();
    var resetSettings = db(graph).getConfiguration();
    var partialFlag =
        com.jetbrains.youtrackdb.api.config.GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_PARTIAL_ENABLED;
    var previousPartial = resetSettings.setValue(partialFlag, false);
    cache.beforeUncachedPlanning = (input, context) -> inputs.set(input);
    try {
      var query = graph.traversal().V(a.id()).out("lifecycleLink").asAdmin();
      query.applyStrategies();
      var step = (YTDBMatchPlanStep<?, ?>) query.getStartStep();
      var template = step.getPlan();
      var clone = query.clone();
      var cloneStep = (YTDBMatchPlanStep<?, ?>) clone.getStartStep();
      assertThat(cloneStep.getPlan()).isSameAs(template);
      var fp = GremlinPlanFingerprint.fingerprint(inputs.get(), ResultShaping.NONE);
      assertThat(cache.peekStored(fp)).isSameAs(template);
      assertThat(template.getContext().getInputParameters()).isNullOrEmpty();
      assertThat(((com.jetbrains.youtrackdb.internal.core.command.BasicCommandContext) template
          .getContext()).hasLocalVariableKeys()).isFalse();
      assertThat(query.next().id()).isEqualTo(b.id());
      var live = step.getPlan();
      assertThat(live).isNotSameAs(template);
      assertThat(live.getContext().getParent()).isNull();
      assertThat(live.getContext().getDatabaseSession()).isSameAs(db(graph));
      assertThat(live.getContext().getInputParameters()).isEqualTo(java.util.Map.of(0, a.id()));
      query.reset();
      assertThat(query.next().id()).isEqualTo(b.id());
      assertThat(step.getPlan()).isSameAs(live);
      assertThat(clone.next().id()).isEqualTo(b.id());
      assertThat(cloneStep.getPlan()).isNotSameAs(live).isNotSameAs(template);
      query.close();
      query.reset();
      assertThat(query.next().id()).isEqualTo(b.id());
      assertThat(step.getPlan()).isNotSameAs(live).isNotSameAs(template);
      query.close();
      clone.close();
      assertThat(template.prettyPrint(0, 2)).contains("FETCH FROM RID PARAMETER")
          .doesNotContain(a.id().toString(), b.id().toString());
      assertThat(((com.jetbrains.youtrackdb.internal.core.command.BasicCommandContext) template
          .getContext()).hasLocalVariableKeys()).isFalse();
    } finally {
      cache.beforeUncachedPlanning = null;
      resetSettings.setValue(partialFlag, previousPartial);
    }
  }

  /** A non-cacheable unrestricted count adopts a restricted session's generic shared plan. */
  @Test
  public void nonCacheableCountAdoptsAnotherSessionsPublication() throws Exception {
    graph.addVertex(T.label, "AdoptionPerson", "name", "allowed");
    graph.addVertex(T.label, "AdoptionPerson", "name", "denied");
    graph.tx().commit();
    var admin = db(graph);
    var security = admin.getSharedContext().getSecurity();
    var policy = security.createSecurityPolicy(admin, "adoptionReadPolicy");
    policy.setActive(true);
    policy.setReadRule("name = 'allowed'");
    security.saveSecurityPolicy(admin, policy);
    security.setSecurityPolicy(admin, security.getRole(admin, "reader"),
        "database.class.AdoptionPerson", policy);
    graph.tx().commit();
    admin = db(graph);
    var cache = GremlinPlanCache.instance(admin);
    cache.invalidate();
    var generation = cache.getInvalidationCounter();
    var missed = new CountDownLatch(1);
    var published = new CountDownLatch(1);
    var failure = new AtomicReference<Throwable>();
    var stored = new AtomicReference<InternalExecutionPlan>();
    var publications = new AtomicInteger();
    var attempts = new AtomicInteger();
    cache.afterPlanPublication = publications::incrementAndGet;
    cache.beforeUncachedPlanning = (inputs, context) -> {
      attempts.incrementAndGet();
      if (context.getDatabaseSession().getCurrentUser().getName(context.getDatabaseSession())
          .equals("admin")) {
        missed.countDown();
        await(published);
      }
    };
    var worker = new Thread(() -> {
      try (var reader = readerGraph()) {
        await(missed);
        assertThat(GremlinPlanCache.instance(db(reader))).isSameAs(cache);
        var query =
            reader.traversal().withStrategies(GremlinToMatchStrategy.withTranslationCache(false))
                .V().hasLabel("AdoptionPerson").count().asAdmin();
        query.applyStrategies();
        assertThat(query.getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
        var template = ((YTDBMatchPlanStep<?, ?>) query.getStartStep()).getPlan();
        assertThat(template.canBeCached()).isTrue();
        stored.set(template);
        assertThat(query.toList()).containsExactly(1L);
        assertThat(((YTDBMatchPlanStep<?, ?>) query.getStartStep()).getPlan())
            .isNotSameAs(template);
        reader.tx().rollback();
      } catch (Throwable t) {
        failure.set(t);
      } finally {
        published.countDown();
      }
    });
    worker.start();
    try {
      var query =
          graph.traversal().withStrategies(GremlinToMatchStrategy.withTranslationCache(false))
              .V().hasLabel("AdoptionPerson").count().asAdmin();
      query.applyStrategies();
      assertThat(failure.get()).isNull();
      assertThat(query.getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
      var boundary = (YTDBMatchPlanStep<?, ?>) query.getStartStep();
      assertThat(boundary.getPlan()).isSameAs(stored.get());
      assertThat(query.toList()).containsExactly(2L);
      assertThat(boundary.getPlan()).isNotSameAs(stored.get());
      assertThat(publications.get()).isEqualTo(1);
      assertThat(attempts.get()).isEqualTo(2);
      assertThat(cache.getInvalidationCounter()).isEqualTo(generation);
    } finally {
      missed.countDown();
      published.countDown();
      worker.join(30000);
      cache.beforeUncachedPlanning = null;
      cache.afterPlanPublication = null;
    }
    assertThat(worker.isAlive()).isFalse();
    assertThat(failure.get()).isNull();
  }
}
