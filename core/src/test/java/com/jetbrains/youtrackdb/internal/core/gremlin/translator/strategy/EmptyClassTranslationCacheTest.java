package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.cache.Cache;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.api.gremlin.tokens.YTDBQueryConfigParam;
import com.jetbrains.youtrackdb.internal.SequentialTest;
import com.jetbrains.youtrackdb.internal.core.db.AbstractMetadataUpdateCache;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.SessionPoolImpl;
import com.jetbrains.youtrackdb.internal.core.exception.CommandExecutionException;
import com.jetbrains.youtrackdb.internal.core.gremlin.GraphBaseTest;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraph;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBTransaction;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.MultiPlanMatchStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.YTDBMatchPlanStep;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass;
import com.jetbrains.youtrackdb.internal.core.sql.executor.EmptyStep;
import com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.apache.tinkerpop.gremlin.process.traversal.Order;
import org.apache.tinkerpop.gremlin.process.traversal.P;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.decoration.OptionsStrategy;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.experimental.categories.Category;

public class EmptyClassTranslationCacheTest extends GraphBaseTest {

  private static final String JOB = "PersistentJob";
  private static final String CHILD = "SpecialJob";
  private static final String PARENT = "BaseJob";
  private static final List<String> TYPES = List.of("AUTH_CODES_CLEANUP", "SYNCHRONIZATION",
      "AUDIT_EXPORT", "IMPORT", "NOTIFY", "INDEX", "BACKUP", "REFRESH", "CLEANUP", "REPORT");

  @Rule
  public final ForceMatchTranslationRule forceMatch = new ForceMatchTranslationRule();

  private final AtomicInteger builds = new AtomicInteger();
  private final AtomicInteger lookupCounts = new AtomicInteger();
  private final AtomicInteger physicalPeeks = new AtomicInteger();
  private GremlinPlanCache cache;

  @Before
  public void createEmptyJobClasses() {
    var base = session.createVertexClass(PARENT);
    base.createProperty("status", PropertyType.STRING);
    var job = session.getSchema().createClass(JOB, base);
    for (var name : List.of("key", "activeKey", "type", "priority", "params", "errorMessage",
        "nodeId", "exclusionGroup")) {
      var property = job.createProperty(name, PropertyType.STRING);
      if (name.equals("activeKey")) {
        property.createIndex(SchemaClass.INDEX_TYPE.UNIQUE);
      }
    }
    for (var name : List.of("scheduledAt", "lastActiveAt", "completedAt")) {
      job.createProperty(name, PropertyType.LONG);
    }
    session.getSchema().createClass(CHILD, job);
    cache = GremlinPlanCache.instance(enable(graph));
    cache.beforeUncachedPlanning = (inputs, context) -> builds.incrementAndGet();
    cache.afterEmptyClassCount = records -> lookupCounts.incrementAndGet();
    cache.beforePhysicalPeek = physicalPeeks::incrementAndGet;
  }

  @After
  public void removeObservers() {
    if (cache != null) {
      cache.beforeUncachedPlanning = null;
      cache.beforeEmptyClassCount = null;
      cache.afterEmptyClassCount = null;
      cache.beforePhysicalPeek = null;
      cache.beforeEmptyTranslationStore = null;
      cache.afterPlanPublication = null;
    }
  }

  @Test
  public void bothSchedulerShapesHitOnSecondRunAndCopyTheDetachedEmptyPlan() {
    for (var timeout : List.of(true, false)) {
      var hits = cache.getTranslationHits();
      var plans = builds.get();
      var cold = scheduler(graph, timeout, true);
      assertThat(keys(cold)).isEmpty();
      assertThat(cache.size()).isZero();
      assertThat(builds.get()).isEqualTo(plans + 1);

      var warm = scheduler(graph, timeout, true);
      var step = boundary(warm);
      var template = step.getPlan();
      assertEmptyPlan(template);
      assertThat(template.getContext().isDetachedPlanTemplate()).isTrue();
      assertThat(keys(warm)).isEmpty();
      assertThat(step.getPlan()).isNotSameAs(template);
      assertThat(cache.getTranslationHits()).isEqualTo(hits + 1);
      assertThat(builds.get()).isEqualTo(plans + 1);
    }
  }

  @Test
  public void bothSchedulerShapesSeeAnotherSessionsCommitThenReuseOrdinaryPlans() {
    for (var timeout : List.of(true, false)) {
      assertThat(keys(scheduler(graph, timeout, true))).isEmpty();
    }
    // Close the old read snapshot so the next poll can see the writer's commit.
    graph.tx().rollback();
    try (var writer = independentGraph()) {
      enable(writer);
      addJob(writer, JOB, "timeout", "EXECUTING");
      addJob(writer, JOB, "pending", "PENDING");
      writer.tx().commit();
    }
    enable(graph);
    for (var timeout : List.of(true, false)) {
      var key = timeout ? "timeout" : "pending";
      var counts = lookupCounts.get();
      var plans = builds.get();
      var misses = cache.getTranslationMisses();
      var populated = scheduler(graph, timeout, true);
      var plan = boundary(populated).getPlan();
      assertThat(plan.canBeCached()).isTrue();
      var explain = plan.prettyPrint(0, 2);
      assertThat(keys(populated)).as(explain).containsExactly(key);
      assertThat(cache.getTranslationMisses()).isEqualTo(misses + 1);
      var hits = cache.getTranslationHits();
      assertThat(keys(scheduler(graph, timeout, true))).containsExactly(key);
      assertThat(cache.getTranslationHits()).isEqualTo(hits + 1);
      assertThat(lookupCounts.get()).isEqualTo(counts + 1);
      assertThat(builds.get()).isEqualTo(plans + 1);
    }
    assertThat(cache.size()).isEqualTo(2);
  }

  @Test
  public void ownPendingCreateRejectsGuardAndOtherSessionStillSeesNoRows() {
    assertThat(keys(scheduler(graph, false, true))).isEmpty();
    try (var writer = independentGraph()) {
      enable(writer);
      addJob(writer, JOB, "private", "PENDING");
      enable(graph);
      var hits = cache.getTranslationHits();
      assertThat(keys(scheduler(graph, false, true))).isEmpty();
      assertThat(cache.getTranslationHits()).isEqualTo(hits + 1);
      enable(writer);
      assertThat(keys(scheduler(writer, false, true))).containsExactly("private");
      enable(graph);
      assertThat(keys(scheduler(graph, false, true))).isEmpty();
      enable(writer);
      writer.tx().rollback();
    } finally {
      enable(graph);
    }
  }

  @Test
  public void indexedSubclassDoesNotHideLaterDirectParentRecord() {
    session.activateOnCurrentThread();
    session.getSchema().getClass(CHILD).createIndex("SpecialJob.scheduledAt",
        SchemaClass.INDEX_TYPE.NOTUNIQUE, "scheduledAt");
    enable(graph);
    assertThat(keys(scheduler(graph, false, true))).isEmpty();
    assertThat(keys(scheduler(graph, false, true))).isEmpty();
    assertThat(lookupCounts.get()).isEqualTo(1);
    addJob(graph, JOB, "direct", "PENDING");
    graph.tx().commit();
    enable(graph);
    assertThat(keys(scheduler(graph, false, true))).containsExactly("direct");
  }

  @Test
  public void subclassCountRejectsParentGuardInBothLabelModes() {
    for (var polymorphic : List.of(true, false)) {
      assertThat(keys(scheduler(graph, false, polymorphic))).isEmpty();
      var hits = cache.getTranslationHits();
      assertThat(keys(scheduler(graph, false, polymorphic))).isEmpty();
      assertThat(cache.getTranslationHits()).isEqualTo(hits + 1);
    }
    addJob(graph, CHILD, "subclass", "PENDING");
    graph.tx().commit();
    enable(graph);
    var counts = lookupCounts.get();
    var misses = cache.getTranslationMisses();
    assertThat(keys(scheduler(graph, false, true))).containsExactly("subclass");
    assertThat(keys(scheduler(graph, false, false))).isEmpty();
    assertThat(cache.getTranslationMisses()).isEqualTo(misses + 2);
    assertThat(lookupCounts.get()).isEqualTo(counts + 2);
  }

  @Test
  public void emptyFilteredAndBareCountsMatchNativeAndNeverUseAnEmptyGuard() {
    var db = enable(graph);
    for (var filtered : List.of(true, false)) {
      db.getConfiguration().setValue(GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED,
          false);
      var expected = count(filtered).next();
      enable(graph);
      assertThat(expected).isZero();
      for (var i = 0; i < 2; i++) {
        var query = count(filtered);
        var key = GremlinStepWalker.extractShape(query.asAdmin(), db).key();
        assertThat(query.next()).isEqualTo(expected);
        if (filtered) {
          assertThat(cache.containsTranslation(key)).isFalse();
        }
      }
    }
    assertThat(lookupCounts.get()).isZero();
  }

  @Test
  @Category(SequentialTest.class)
  public void coldEmptyClassDoesNotOpenSortWithZeroHeapCap() {
    var cap = GlobalConfiguration.QUERY_MAX_HEAP_ELEMENTS_ALLOWED_PER_OP;
    var previous = cap.getValue();
    cap.setValue(0);
    try {
      var query = scheduler(graph, false, true);
      assertEmptyPlan(boundary(query).getPlan());
      assertThat(keys(query)).isEmpty();
    } finally {
      cap.setValue(previous);
    }
  }

  @Test
  public void guardedHitDoesNotScanPopulatedParentIndex() {
    session.activateOnCurrentThread();
    session.getSchema().getClass(PARENT).getProperty("status")
        .createIndex(SchemaClass.INDEX_TYPE.NOTUNIQUE);
    enable(graph);
    graph.addVertex(T.label, PARENT, "status", "PENDING");
    graph.tx().commit();
    enable(graph);
    var cold = scheduler(graph, false, true);
    assertEmptyPlan(boundary(cold).getPlan());
    assertThat(keys(cold)).isEmpty();
    var warm = scheduler(graph, false, true);
    assertEmptyPlan(boundary(warm).getPlan());
    assertThat(keys(warm)).isEmpty();
    assertThat(builds.get()).isEqualTo(1);
    assertThat(lookupCounts.get()).isEqualTo(1);
  }

  @Test
  public void bothSchedulerShapesCountAndPeekOnlyInTheExpectedPhases() {
    for (var timeout : List.of(true, false)) {
      cache.invalidate();
      builds.set(0);
      lookupCounts.set(0);
      physicalPeeks.set(0);

      assertThat(keys(scheduler(graph, timeout, true))).isEmpty();
      assertOperations(0, 1, 1); // The cold build peeks at its physical publication.
      assertThat(keys(scheduler(graph, timeout, true))).isEmpty();
      assertOperations(1, 2, 1); // The guard counts and peeks without building.

      var job = addJob(graph, JOB, "temporary", timeout ? "EXECUTING" : "PENDING");
      var misses = cache.getTranslationMisses();
      assertThat(keys(scheduler(graph, timeout, true))).containsExactly("temporary");
      assertThat(cache.getTranslationMisses()).isEqualTo(misses + 1);
      assertOperations(2, 3, 2); // Only the cold read-back peeks after a nonzero count.

      var hits = cache.getTranslationHits();
      assertThat(keys(scheduler(graph, timeout, true))).containsExactly("temporary");
      assertThat(cache.getTranslationHits()).isEqualTo(hits + 1);
      assertOperations(2, 3, 2);
      job.remove();
      graph.tx().rollback();
      enable(graph);
      assertThat(keys(scheduler(graph, timeout, true))).isEmpty();
      assertThat(cache.getTranslationHits()).isEqualTo(hits + 2);
      assertOperations(2, 3, 2);
    }
  }

  @Test
  public void timedOutJobsReuseBothCacheEntriesAndHonorChangedRangeBounds() {
    var lowerBound = Long.MIN_VALUE;
    assertThat(keys(scheduler(graph, true, true, lowerBound, 50L))).isEmpty();
    assertOperations(0, 1, 1);

    var hits = cache.getTranslationHits();
    var warm = scheduler(graph, true, true, lowerBound, 60L);
    assertEmptyPlan(boundary(warm).getPlan());
    assertThat(keys(warm)).isEmpty();
    assertThat(cache.getTranslationHits()).isEqualTo(hits + 1);
    assertOperations(1, 2, 1);

    addJob(graph, JOB, "earlier", "EXECUTING").property("lastActiveAt", 60L);
    addJob(graph, JOB, "later", "EXECUTING").property("lastActiveAt", 80L);
    graph.tx().commit();
    enable(graph);

    // Store an ordinary plan whose cutoff matches neither committed job.
    var misses = cache.getTranslationMisses();
    assertThat(keys(scheduler(graph, true, true, lowerBound, 50L))).isEmpty();
    assertThat(cache.getTranslationMisses()).isEqualTo(misses + 1);
    assertThat(cache.size()).isEqualTo(1);
    assertOperations(2, 3, 2);

    assertTimedOutJobCacheHit(lowerBound, 60L, "earlier");
    assertTimedOutJobCacheHit(lowerBound, 55L);
    assertTimedOutJobCacheHit(80L, 85L, "later");
  }

  private void assertTimedOutJobCacheHit(long lowerBound, long cutoff, String... expectedKeys) {
    var hits = cache.getTranslationHits();
    var misses = cache.getTranslationMisses();
    var physicalHits = cache.getHits();
    var actual = keys(scheduler(graph, true, true, lowerBound, cutoff));
    assertThat(cache.getTranslationHits()).as("translation hits at cutoff %s", cutoff)
        .isEqualTo(hits + 1);
    assertThat(cache.getTranslationMisses()).isEqualTo(misses);
    // A translation hit reuses its plan template without a physical cache lookup.
    assertThat(cache.getHits()).isEqualTo(physicalHits);
    assertOperations(2, 3, 2);
    assertThat(actual).as("job keys for [%s, %s]", lowerBound, cutoff)
        .containsExactly(expectedKeys);

    var db = enable(graph);
    db.getConfiguration().setValue(GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED,
        false);
    try {
      assertThat(actual).isEqualTo(keys(scheduler(graph, true, true, lowerBound, cutoff)));
    } finally {
      enable(graph);
    }
  }

  private void assertOperations(int counts, int peeks, int plans) {
    assertThat(lookupCounts.get()).as("guard counts").isEqualTo(counts);
    assertThat(physicalPeeks.get()).as("physical peeks").isEqualTo(peeks);
    assertThat(builds.get()).as("planner builds").isEqualTo(plans);
  }

  @Test
  @Category(SequentialTest.class)
  public void ordinaryPhysicalPlanWinsBeforeTheWriterPublishesItsTranslation() throws Exception {
    assertThat(keys(scheduler(graph, false, true))).isEmpty();
    withWriterPausedAfterPlanStore(() -> {
      var cap = GlobalConfiguration.QUERY_MAX_HEAP_ELEMENTS_ALLOWED_PER_OP;
      var previous = cap.getValue();
      var hits = cache.getHits();
      cap.setValue(0);
      try {
        assertThatThrownBy(() -> keys(scheduler(graph, false, true)))
            .isInstanceOf(CommandExecutionException.class)
            .hasMessageContaining(cap.getKey());
      } finally {
        cap.setValue(previous);
      }
      assertThat(cache.getHits()).isEqualTo(hits + 1);
      assertThat(lookupCounts.get()).isEqualTo(2); // Each session counts once.
    });
  }

  @Test
  public void writerReadsItsOwnRowsAfterPhysicalRemovalAndEmptyReaderPublication()
      throws Exception {
    var physical = physicalCache();
    withWriterPausedAfterPlanStore(() -> {
      assertThat(physical.asMap()).hasSize(1);
      // Remove only the physical entry. Neither the generation nor the schema view moves.
      physical.asMap().remove(physical.asMap().keySet().iterator().next());
      assertThat(keys(scheduler(graph, false, true))).isEmpty();
      assertThat(keys(scheduler(graph, false, true))).isEmpty();
      assertThat(lookupCounts.get()).isEqualTo(1);
      assertThat(physical.asMap()).isEmpty();
    });
  }

  @Test
  @Category(SequentialTest.class)
  public void ordinaryPlanPublishedDuringGuardLookupWins() {
    assertThat(keys(scheduler(graph, false, true))).isEmpty();
    var cap = GlobalConfiguration.QUERY_MAX_HEAP_ELEMENTS_ALLOWED_PER_OP;
    var previous = cap.getValue();
    cache.beforeEmptyClassCount = () -> {
      cache.beforeEmptyClassCount = null;
      var reader = ((YTDBTransaction) graph.tx()).getDatabaseSession();
      try (var writer = independentGraph()) {
        enable(writer);
        addJob(writer, JOB, "private", "PENDING");
        assertThat(keys(scheduler(writer, false, true))).containsExactly("private");
        writer.tx().rollback();
      } finally {
        reader.activateOnCurrentThread();
      }
      cap.setValue(0);
      assertNextGuardCountIsZero();
    };
    try {
      assertSortLimitError(cap);
      assertThat(cache.getHits()).isEqualTo(1);
    } finally {
      cap.setValue(previous);
    }
  }

  @Test
  @Category(SequentialTest.class)
  public void ordinaryPlanPublishedBeforeLastRecordDeletionWinsOverZeroCount() {
    assertThat(keys(scheduler(graph, false, true))).isEmpty();
    addJob(graph, JOB, "committed", "PENDING");
    graph.tx().commit();
    enable(graph);
    var cap = GlobalConfiguration.QUERY_MAX_HEAP_ELEMENTS_ALLOWED_PER_OP;
    var previous = cap.getValue();
    cache.beforeEmptyClassCount = () -> {
      cache.beforeEmptyClassCount = null;
      var reader = ((YTDBTransaction) graph.tx()).getDatabaseSession();
      try (var writer = independentGraph()) {
        enable(writer);
        var query = scheduler(writer, false, true);
        assertThat(boundary(query).getPlan().canBeCached()).isTrue();
        assertThat(cache.size()).isEqualTo(1);
        writer.traversal().V().hasLabel(JOB).drop().iterate();
        writer.tx().commit();
      } finally {
        reader.activateOnCurrentThread();
      }
      assertNextGuardCountIsZero();
    };
    cap.setValue(0);
    try {
      assertSortLimitError(cap);
      assertThat(cache.getHits()).isEqualTo(1);
    } finally {
      cap.setValue(previous);
    }
  }

  // Arm this after the writer finishes so its nested counts reach only the default observer.
  private void assertNextGuardCountIsZero() {
    var observer = cache.afterEmptyClassCount;
    cache.afterEmptyClassCount = records -> {
      cache.afterEmptyClassCount = observer;
      observer.accept(records);
      assertThat(records).isZero();
    };
  }

  private void assertSortLimitError(GlobalConfiguration cap) {
    assertThatThrownBy(() -> keys(scheduler(graph, false, true)))
        .isInstanceOf(CommandExecutionException.class).hasMessageContaining(cap.getKey());
  }

  @Test
  public void lateGuardedPublicationPreservesTheOrdinaryTranslation() throws Exception {
    var ready = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    cache.beforeEmptyTranslationStore = () -> {
      ready.countDown();
      await(resume);
    };
    try (var executor = Executors.newSingleThreadExecutor()) {
      var empty = executor.submit(() -> ForceMatchTranslationRule.callWithMatch(() -> {
        try (var reader = independentGraph()) {
          enable(reader);
          return keys(scheduler(reader, false, true));
        }
      }));
      try {
        await(ready);
        addJob(graph, JOB, "writer", "PENDING");
        assertThat(keys(scheduler(graph, false, true))).containsExactly("writer");
        assertThat(cache.size()).isEqualTo(1);
      } finally {
        resume.countDown();
      }
      assertThat(empty.get(30, TimeUnit.SECONDS)).isEmpty();
    }
    physicalCache().invalidateAll();
    var hits = cache.getTranslationHits();
    assertThat(keys(scheduler(graph, false, true))).containsExactly("writer");
    assertThat(cache.getTranslationHits()).isEqualTo(hits + 1);
    assertThat(builds.get()).isEqualTo(2);
    assertThat(lookupCounts.get()).isZero();
  }

  @Test
  public void stalePinnedViewDoesNotPrepareAGuardedTranslation() {
    var db = enable(graph);
    var metadata = db.getMetadata();
    metadata.makeThreadLocalSchemaSnapshot();
    try {
      db.getSharedContext().getSchema().forceSnapshot();
      assertThat(cache.canUse(db, new GremlinToMatchStrategy.CacheScope(
          cache.getGeneration(), true, db))).isFalse();
      cache.beforeEmptyTranslationStore = () -> {
        throw new AssertionError("A stale scope prepared a guarded template");
      };
      for (var i = 0; i < 2; i++) {
        assertThat(keys(scheduler(graph, false, true))).isEmpty();
      }
      assertOperations(0, 2, 2);
      assertThat(cache.getTranslationHits()).isZero();
    } finally {
      metadata.clearThreadLocalSchemaSnapshot();
    }
  }

  @Test
  public void unkeyedGroupCountBuildsTwiceWithoutAGuard() {
    assertNoGuard(() -> graph.traversal().V().hasLabel(JOB)
        .has("status", "PENDING").groupCount(), List.of(Map.of()));
  }

  @Test
  public void orderedExpansionBuildsTwiceWithoutAGuard() {
    session.activateOnCurrentThread();
    session.createEdgeClass("knows");
    enable(graph);
    assertNoGuard(() -> graph.traversal().V().has("name", "Abe")
        .order().by("name").limit(1).out("knows"), List.of());
  }

  @Test
  public void disjunctionWithDifferentLabelGatesBuildsTwiceWithoutAGuard() {
    session.activateOnCurrentThread();
    session.createVertexClass("A");
    session.createVertexClass("B");
    enable(graph);
    assertNoGuard(() -> graph.traversal().V()
        .or(__.hasLabel("A").has("p", 1), __.hasLabel("B").has("q", 2)), List.of());
  }

  private void assertNoGuard(Supplier<GraphTraversal<?, ?>> traversal, List<?> expected) {
    for (var i = 0; i < 2; i++) {
      var query = traversal.get();
      assertEmptyPlan(boundary(query).getPlan());
      assertThat(query.toList()).isEqualTo(expected);
    }
    assertThat(cache.getTranslationHits()).isZero();
    assertThat(lookupCounts.get()).isZero();
    assertThat(builds.get()).isEqualTo(2);
  }

  @Test
  public void multiPlanUnionDoesNotRetainEmptyChildTranslationOrPhysicalPlan() {
    for (var i = 0; i < 2; i++) {
      var query = graph.traversal().V().hasLabel(JOB).<Vertex>union(__.has("status", "PENDING"),
          __.has("status", "EXECUTING"));
      query.asAdmin().applyStrategies();
      assertThat(query.asAdmin().getStartStep()).isInstanceOf(MultiPlanMatchStep.class);
      var step = (MultiPlanMatchStep<?, ?>) query.asAdmin().getStartStep();
      step.getPlans().forEach(EmptyClassTranslationCacheTest::assertEmptyPlan);
      assertThat(keys(query)).isEmpty();
    }
    assertThat(builds.get()).isEqualTo(4);
    assertThat(cache.size()).isZero();
    assertThat(cache.getTranslationHits()).isZero();
    assertThat(lookupCounts.get()).isZero();
  }

  @Test
  public void bareExactLabelAndMultipleLabelsDoNotRetainAnEmptyGuard() {
    for (var i = 0; i < 2; i++) {
      var exact = graph.traversal().with(YTDBQueryConfigParam.polymorphicQuery.name(), false)
          .V().hasLabel(JOB);
      var multiple = graph.traversal().V().hasLabel(JOB, PARENT).has("status", "PENDING");
      assertEmptyPlan(boundary(exact).getPlan());
      assertEmptyPlan(boundary(multiple).getPlan());
      assertThat(keys(exact)).isEmpty();
      assertThat(keys(multiple)).isEmpty();
    }
    assertThat(builds.get()).isEqualTo(4);
    assertThat(cache.getTranslationHits()).isZero();
    assertThat(lookupCounts.get()).isZero();
  }

  @Test
  public void sqlMatchAndSelectEmptyStepsRemainUncached() {
    session.activateOnCurrentThread();
    var sqlCache = session.getSharedContext().getYqlExecutionPlanCache();
    for (var query : List.of("MATCH {class: PersistentJob, as: j, where: (status = 'PENDING')}"
        + " RETURN $elements", "SELECT FROM PersistentJob WHERE status = null")) {
      for (var i = 0; i < 2; i++) {
        try (var rows = session.query(query)) {
          assertThat(rows.getExecutionPlan().getSteps()).hasSize(1);
          assertThat(rows.getExecutionPlan().getSteps().getFirst()).isInstanceOf(EmptyStep.class);
          assertThat(rows.toList()).isEmpty();
        }
        assertThat(sqlCache.contains(query)).isFalse();
      }
    }
    assertThat(cache.size()).isZero();
    assertThat(lookupCounts.get()).isZero();
  }

  private Cache<?, ?> physicalCache() throws ReflectiveOperationException {
    var field = AbstractMetadataUpdateCache.class.getDeclaredField("cache");
    field.setAccessible(true);
    return (Cache<?, ?>) field.get(cache);
  }

  private void withWriterPausedAfterPlanStore(Runnable reader) throws Exception {
    var stored = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    cache.afterPlanPublication = () -> {
      cache.afterPlanPublication = null;
      stored.countDown();
      await(resume);
    };
    try (var executor = Executors.newSingleThreadExecutor()) {
      var result = executor.submit(() -> ForceMatchTranslationRule.callWithMatch(() -> {
        try (var writer = independentGraph()) {
          enable(writer);
          addJob(writer, JOB, "writer", "PENDING");
          return keys(scheduler(writer, false, true));
        }
      }));
      try {
        await(stored);
        reader.run();
      } finally {
        resume.countDown();
      }
      assertThat(result.get(30, TimeUnit.SECONDS)).containsExactly("writer");
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  private static GraphTraversal<Vertex, Vertex> scheduler(YTDBGraph source, boolean timeout,
      boolean polymorphic) {
    return scheduler(source, timeout, polymorphic, Long.MIN_VALUE, 50L);
  }

  private static GraphTraversal<Vertex, Vertex> scheduler(YTDBGraph source, boolean timeout,
      boolean polymorphic, long lowerBound, long cutoff) {
    var options = OptionsStrategy.build()
        .with(YTDBQueryConfigParam.orderByNullsPlacementAsc.name(), "LAST")
        .with(YTDBQueryConfigParam.orderByNullsPlacementDesc.name(), "LAST")
        .with(YTDBQueryConfigParam.polymorphicQuery.name(), polymorphic).create();
    var traversal = source.traversal().withStrategies(options).V();
    if (timeout) {
      traversal.has("status", "EXECUTING").has("type", P.within(new ArrayList<>(TYPES)))
          .has("lastActiveAt", P.gte(lowerBound).and(P.lte(cutoff)));
    } else {
      traversal.has("status", "PENDING").has("type", TYPES.getFirst())
          .has("priority", "HIGHEST");
    }
    return traversal.hasLabel(JOB).order().by(timeout ? "lastActiveAt" : "scheduledAt", Order.asc)
        .limit(1);
  }

  private GraphTraversal<Vertex, Long> count(boolean filtered) {
    var query = graph.traversal().V().hasLabel(JOB);
    return (filtered ? query.has("status", "PENDING") : query).count();
  }

  private static Vertex addJob(YTDBGraph source, String label, String key, String status) {
    return source.addVertex(T.label, label, "key", key, "activeKey", key, "status", status,
        "type", TYPES.getFirst(), "priority", "HIGHEST", "scheduledAt", 1L, "lastActiveAt", 1L);
  }

  private static List<String> keys(GraphTraversal<?, Vertex> query) {
    return query.toList().stream().map(vertex -> vertex.<String>value("key")).toList();
  }

  private static YTDBMatchPlanStep<?, ?> boundary(GraphTraversal<?, ?> query) {
    query.asAdmin().applyStrategies();
    assertThat(query.asAdmin().getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
    return (YTDBMatchPlanStep<?, ?>) query.asAdmin().getStartStep();
  }

  private static void assertEmptyPlan(InternalExecutionPlan plan) {
    assertThat(plan.canBeCached()).isFalse();
    assertThat(plan.getSteps()).hasSize(1);
    assertThat(plan.getSteps().getFirst()).isInstanceOf(EmptyStep.class);
  }

  private YTDBGraph independentGraph() {
    return new SessionPoolImpl(youTrackDB, databaseName, adminUser, adminPassword).asGraph();
  }

  private static DatabaseSessionEmbedded enable(YTDBGraph source) {
    var tx = (YTDBTransaction) source.tx();
    if (tx.isOpen()) {
      tx.getDatabaseSession().activateOnCurrentThread();
    }
    tx.readWrite();
    var db = tx.getDatabaseSession();
    db.activateOnCurrentThread();
    db.getConfiguration().setValue(GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED,
        true);
    return db;
  }
}
