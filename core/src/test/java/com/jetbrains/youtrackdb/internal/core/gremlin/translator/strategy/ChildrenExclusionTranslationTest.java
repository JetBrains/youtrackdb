package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.api.exception.RecordNotFoundException;
import com.jetbrains.youtrackdb.api.gremlin.tokens.YTDBQueryConfigParam;
import com.jetbrains.youtrackdb.internal.GlobalConfigurationScope;
import com.jetbrains.youtrackdb.internal.SequentialTest;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.SessionPoolImpl;
import com.jetbrains.youtrackdb.internal.core.db.record.record.DBRecord;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RecordHook;
import com.jetbrains.youtrackdb.internal.core.exception.CommandSQLParsingException;
import com.jetbrains.youtrackdb.internal.core.gremlin.GraphBaseTest;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraph;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraphFactory;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraphInternal;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.YTDBMatchPlanStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.lambda.RecordIdSortKeyTraversal;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.optimization.YTDBGraphStepStrategy;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.optimization.YTDBOrderRidTieBreakStrategy;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.optimization.YTDBStandardOrderSemanticsStrategy;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.FixedEndMatchRequest;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.FixedEndMatchRequest.Direction;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.FixedEndMatchRequest.Hop;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.FixedEndPlanningException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.apache.tinkerpop.gremlin.process.traversal.Order;
import org.apache.tinkerpop.gremlin.process.traversal.P;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.TraversalStrategy.DecorationStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.TraversalStrategy.VerificationStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversalSource;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.RangeGlobalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.FoldStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.GraphStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.OrderGlobalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.sideEffect.AggregateStep;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.AbstractTraversalStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.decoration.StandardOrderSemanticsStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.optimization.LazyBarrierStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.optimization.ProductiveByStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.verification.EdgeLabelVerificationStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.verification.LambdaRestrictionStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.verification.ReadOnlyStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.verification.ReservedKeysVerificationStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.verification.VerificationException;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.structure.util.GraphFactory;
import org.junit.Before;
import org.junit.Test;
import org.junit.experimental.categories.Category;

@Category(SequentialTest.class)
public class ChildrenExclusionTranslationTest extends GraphBaseTest {

  private Vertex parent;
  private Vertex empty;
  private Vertex unseen;
  private Vertex missingTarget;
  private Vertex child;
  private Vertex rankedTarget;
  private Object edgeParent;

  @Before
  public void createChildrenAndCandidates() {
    createQueryClasses(session);
    session.createVertexClass("EmptyExclusionTarget");
    session.createClass("ExclusionDocument");
    parent = graph.addVertex(T.label, "ExclusionParent");
    empty = graph.addVertex(T.label, "ExclusionParent");
    child = graph.addVertex(T.label, "ExclusionChild", "rank", 1);
    var missing = graph.addVertex(T.label, "ExclusionChild");
    var edge = child.addEdge("FirstLink", parent);
    missing.addEdge("FirstLink", parent);
    rankedTarget = graph.addVertex(T.label, "ExclusionTarget");
    missingTarget = graph.addVertex(T.label, "ExclusionTarget");
    unseen = graph.addVertex(T.label, "ExclusionTarget");
    child.addEdge("SecondLink", rankedTarget);
    child.addEdge("SecondLink", rankedTarget);
    missing.addEdge("SecondLink", missingTarget);
    graph.tx().commit();
    edgeParent = edge.id();
  }

  @Test
  public void installsTheForwardBuildAndReusesItAcrossParentsButNotAcrossMissingKeyModes() {
    var db = database();
    var cache = GremlinPlanCache.instance(db);
    var entries = new AtomicInteger();
    var counters = new GremlinShapeBuffer.Counters();
    GremlinShapeBuffer.startCounting(counters);
    cache.beforeUncachedPlanning = (input, context) -> {
      assertThat(context.getInputParameters()).isNullOrEmpty();
      entries.incrementAndGet();
    };
    try {
      Object keeping = null;
      for (boolean keep : List.of(true, false)) {
        var source = source(keep);
        var nativeSource = nativeSource(source);
        var expected = ids(query(nativeSource, parent.id()));
        if (keep) {
          assertThat(expected).containsExactly(unseen.id());
        } else {
          assertThat(expected).containsExactlyInAnyOrder(missingTarget.id(), unseen.id());
        }
        var attempts = GremlinTranslationMetrics.of(db).getAttempts();
        var successes = GremlinTranslationMetrics.of(db).getSuccesses();
        var cold = query(source, parent.id());
        var plan = installed(cold).getPlan();
        assertThat(ids(cold)).containsExactlyElementsOf(expected);
        var stepWalks = counters.stepWalks;
        var warm = query(source, empty.id());
        assertThat(installed(warm).getPlan()).isSameAs(plan);
        assertThat(counters.stepWalks - stepWalks).isOne();
        assertThat(ids(warm)).containsExactlyElementsOf(ids(query(nativeSource, empty.id())));
        assertThat(entries.get()).isEqualTo(keep ? 1 : 2);
        assertThat(GremlinTranslationMetrics.of(db).getAttempts()).isEqualTo(attempts + 2);
        assertThat(GremlinTranslationMetrics.of(db).getSuccesses()).isEqualTo(successes + 2);
        assertThat(plan).isNotSameAs(keeping);
        keeping = plan;
      }
      assertThat(counters.hits).isEqualTo(2);
    } finally {
      GremlinShapeBuffer.stopCounting();
      cache.beforeUncachedPlanning = null;
    }
  }

  @Test
  public void defaultSourceInstallsAndReusesTheForwardBuild() {
    var source = graph.traversal();
    var metrics = GremlinTranslationMetrics.of(database());
    var attempts = metrics.getAttempts();
    var successes = metrics.getSuccesses();
    var cold = query(source, parent.id());
    var plan = installed(cold).getPlan();
    assertThat(ids(cold)).containsExactlyElementsOf(ids(query(nativeSource(source), parent.id())));
    assertThat(metrics.getAttempts()).isEqualTo(attempts + 1);
    assertThat(metrics.getSuccesses()).isEqualTo(successes + 1);
    var warm = query(source, empty.id());
    assertThat(installed(warm).getPlan()).isSameAs(plan);
    assertThat(ids(warm)).containsExactlyElementsOf(ids(query(nativeSource(source), empty.id())));
    assertThat(metrics.getAttempts()).isEqualTo(attempts + 2);
    assertThat(metrics.getSuccesses()).isEqualTo(successes + 2);
  }

  @Test
  public void unlabelledTrailingIdentityIsRemovedBeforeTranslation() {
    var source = graph.traversal();
    var actual = query(source, parent.id()).identity();
    installed(actual);
    assertThat(ids(actual)).containsExactlyElementsOf(
        ids(query(nativeSource(source), parent.id()).identity()));
  }

  @Test
  public void fiftyOneDifferentParentsEachBuildTheirOwnSetOnOnePlan() throws Exception {
    var invocations = new ArrayList<ParentFixture>();
    for (int i = 0; i < 51; i++) {
      invocations.add(seedParent(graph, 1));
    }
    graph.tx().commit();
    assertThat(invocations.stream().map(ParentFixture::id)).hasSize(51).doesNotHaveDuplicates();
    var source = graph.traversal();
    var oracle = nativeSource(source);
    var cache = GremlinPlanCache.instance(database());
    var entries = observePlanner(cache);
    try {
      var distinctRows = new HashSet<List<Object>>();
      InternalExecutionPlan template = null;
      for (var invocation : invocations) {
        var expected = ids(query(oracle, invocation.id()));
        assertThat(expected).doesNotContainAnyElementsOf(invocation.targetIds());
        assertThat(distinctRows.add(expected)).as("distinct rows for %s", invocation.id()).isTrue();
        var childReads = new HashSet<Object>();
        var db = database();
        // The candidate scan cannot read an ExclusionChild. Only this build visits these children.
        var hook = db.registerHook(new ReadHook(id -> {
          if (invocation.childIds().contains(id)) {
            childReads.add(id);
          }
        }));
        try {
          template = assertRequestedRun(source, invocation.id(), template, expected,
              invocation.targetIds());
          assertThat(childReads).as("build-only child reads for parent %s", invocation.id())
              .containsExactlyInAnyOrderElementsOf(invocation.childIds());
        } finally {
          db.unregisterHook(hook);
        }
      }
      assertThat(entries.get()).as("planner entries including retries").isOne();
    } finally {
      cache.beforeUncachedPlanning = null;
    }
  }

  @Test
  public void smallAndLargeParentsReusePlansWarmedInOppositeOrdersInSeparateCaches()
      throws Exception {
    var otherName = databaseName + "Opposite";
    var config = getBaseConfiguration();
    config.setProperty(YTDBGraphFactory.CONFIG_DB_NAME, otherName);
    config.setProperty(YTDBGraphFactory.CONFIG_DB_TYPE, dbType);
    config.setProperty(YTDBGraphFactory.CONFIG_CREATE_IF_NOT_EXISTS, true);
    config.setProperty(YTDBGraphFactory.CONFIG_USER_NAME, adminUser);
    config.setProperty(YTDBGraphFactory.CONFIG_USER_ROLE, "admin");
    config.setProperty(YTDBGraphFactory.CONFIG_USER_PWD, adminPassword);
    try (var other = (YTDBGraph) GraphFactory.open(config)) {
      createQueryClasses(database(other));
      other.tx().rollback();
      var first = seedSizes(graph);
      var second = seedSizes(other);
      var firstDb = database();
      var firstCache = GremlinPlanCache.instance(firstDb);
      var firstKey = physicalKey(firstDb);
      graph.tx().rollback();
      var secondDb = database(other);
      var secondCache = GremlinPlanCache.instance(secondDb);
      var secondKey = physicalKey(secondDb);
      other.tx().rollback();
      assertThat(firstCache).as("independent database caches").isNotSameAs(secondCache);

      try {
        var secondGeneration = secondCache.getGeneration();
        var firstTemplate = assertOppositeSizes(graph, firstCache, first);
        var firstGeneration = firstCache.getGeneration();
        assertThat(firstCache.peekStored(firstKey))
            .as("first physical template before peer warm-up")
            .isSameAs(firstTemplate);
        assertThat(secondCache.contains(secondKey)).as("unwarmed peer physical entry").isFalse();
        assertThat(secondCache.getGeneration()).as("peer generation before warm-up")
            .isEqualTo(secondGeneration);

        var secondTemplate = assertOppositeSizes(other, secondCache, second.reversed());
        assertThat(secondCache.peekStored(secondKey)).as("second physical template after warm-up")
            .isSameAs(secondTemplate);
        assertThat(secondTemplate).as("independent physical templates").isNotSameAs(firstTemplate);
        assertPhysicalResident(firstCache, firstKey, firstTemplate, firstGeneration,
            "peer population");
        assertResident(graph, firstCache, first.getFirst(), firstTemplate, "peer population");

        var generationBeforeInvalidation = secondCache.getGeneration();
        secondCache.invalidate();
        assertThat(secondCache.contains(secondKey)).as("invalidated physical entry").isFalse();
        assertThat(secondCache.getGeneration()).as("invalidated generation")
            .isGreaterThan(generationBeforeInvalidation);
        assertPhysicalResident(firstCache, firstKey, firstTemplate, firstGeneration,
            "peer invalidation");
        assertResident(graph, firstCache, first.getLast(), firstTemplate, "peer invalidation");
      } finally {
        graph.tx().rollback();
        other.tx().rollback();
      }
    } finally {
      if (youTrackDB.exists(otherName)) {
        youTrackDB.drop(otherName);
      }
    }
  }

  private static String physicalKey(DatabaseSessionEmbedded db) {
    var keepMissing = db.getConfiguration()
        .getValueAsBoolean(GlobalConfiguration.QUERY_GREMLIN_ORDER_INCLUDES_MISSING_KEY);
    return new FixedEndMatchRequest("ExclusionTarget", List.of(
        new Hop(Direction.IN, "SecondLink", "ExclusionChild", keepMissing ? null : "rank"),
        new Hop(Direction.OUT, "FirstLink", "ExclusionParent", null)), 0).physicalKey();
  }

  private static void assertPhysicalResident(GremlinPlanCache cache, String key,
      InternalExecutionPlan template, long generation, String operation) {
    // A translation hit uses its own template reference without looking up the physical entry.
    assertThat(cache.peekStored(key)).as("resident physical template after %s", operation)
        .isSameAs(template);
    assertThat(cache.getGeneration()).as("local generation after %s", operation)
        .isEqualTo(generation);
  }

  private static List<ParentFixture> seedSizes(YTDBGraph current) {
    var fixtures = List.of(seedParent(current, 1), seedParent(current, 128));
    current.tx().commit();
    return fixtures;
  }

  private static InternalExecutionPlan assertOppositeSizes(YTDBGraph current,
      GremlinPlanCache cache, List<ParentFixture> fixtures) throws Exception {
    var source = current.traversal();
    var oracle = nativeSource(source);
    var entries = observePlanner(cache);
    try {
      InternalExecutionPlan template = null;
      for (var fixture : fixtures) {
        var other = fixture == fixtures.getFirst() ? fixtures.getLast() : fixtures.getFirst();
        var expected = ids(query(oracle, fixture.id()));
        assertThat(expected).doesNotContainAnyElementsOf(fixture.targetIds())
            .containsAll(other.targetIds());
        template =
            assertRequestedRun(source, fixture.id(), template, expected, fixture.targetIds());
        assertThat(entries.get()).as("planner entries after parent %s", fixture.id()).isOne();
      }
      return template;
    } finally {
      cache.beforeUncachedPlanning = null;
      current.tx().rollback();
    }
  }

  private static void assertResident(YTDBGraph current, GremlinPlanCache cache,
      ParentFixture fixture, InternalExecutionPlan template, String operation) throws Exception {
    var source = current.traversal();
    var expected = ids(query(nativeSource(source), fixture.id()));
    var hits = cache.getTranslationHits();
    var misses = cache.getTranslationMisses();
    try {
      var used = assertRequestedRun(source, fixture.id(), null, expected, fixture.targetIds());
      assertThat(cache.getTranslationHits() - hits).as("local hit after %s", operation).isOne();
      assertThat(cache.getTranslationMisses() - misses).as("local miss after %s", operation)
          .isZero();
      assertThat(used).as("resident template after %s", operation).isSameAs(template);
    } finally {
      current.tx().rollback();
    }
  }

  @Test
  public void twoSessionsCompleteDifferentBuildsOnOneTemplateBeforeEitherReturnsARow()
      throws Exception {
    var left = seedParent(graph, 2);
    var right = seedParent(graph, 2);
    graph.tx().commit();
    var source = graph.traversal();
    var oracle = nativeSource(source);
    var leftRows = ids(query(oracle, left.id()));
    var rightRows = ids(query(oracle, right.id()));
    assertThat(leftRows).containsAll(right.targetIds())
        .doesNotContainAnyElementsOf(left.targetIds());
    assertThat(rightRows).containsAll(left.targetIds())
        .doesNotContainAnyElementsOf(right.targetIds());
    var firstCandidate = leftRows.getFirst();
    assertThat(rightRows.getFirst()).isEqualTo(firstCandidate);
    var cache = GremlinPlanCache.instance(database());
    var entries = observePlanner(cache);
    var executor = Executors.newFixedThreadPool(2);
    try {
      InternalExecutionPlan template;
      try (var warm = query(source, left.id())) {
        template = installed(warm).getPlan();
      }
      graph.tx().rollback();
      var overlap = new BuildOverlap();
      var a = executor.submit(() -> runUntilPeerBuilds(left, leftRows, template, firstCandidate,
          overlap, true));
      var b = executor.submit(() -> runUntilPeerBuilds(right, rightRows, template, firstCandidate,
          overlap, false));
      // Allow the phase guards to report a stalled build before the worker join times out.
      assertThat(await(a, "left worker completion", 360)).as("independent database sessions")
          .isNotSameAs(await(b, "right worker completion", 360));
      assertThat(entries.get()).as("planner entries for both sessions and the warm-up").isOne();
    } finally {
      executor.shutdownNow();
      cache.beforeUncachedPlanning = null;
      assertThat(executor.awaitTermination(30, TimeUnit.SECONDS))
          .as("both session workers terminated").isTrue();
    }
  }

  private DatabaseSessionEmbedded runUntilPeerBuilds(ParentFixture fixture, List<Object> expected,
      InternalExecutionPlan template, Object firstCandidate, BuildOverlap overlap, boolean left)
      throws Exception {
    try {
      var db = database();
      try (var actual = query(graph.traversal(), fixture.id())) {
        var boundary = installed(actual);
        assertThat(boundary.getPlan()).as("shared cached template").isSameAs(template);
        var arrivals = new AtomicInteger();
        var buildReads = new HashSet<RID>();
        var children = fixture.childIds();
        var hook = db.registerHook(new ReadHook(id -> {
          if (children.contains(id) && buildReads.add(id) && buildReads.size() == 2) {
            overlap.midway(left);
          }
          if (id.equals(firstCandidate) && arrivals.getAndIncrement() == 0) {
            // Neither build can reach this candidate. Its read happens inside the first pull.
            try {
              assertBuiltKeys(boundary.getPlan(), fixture.targetIds());
            } catch (ReflectiveOperationException failure) {
              throw new AssertionError("Could not inspect the forward build", failure);
            }
            overlap.beforeFirstRow(left);
          }
        }));
        try {
          if (!left) {
            await(overlap.leftReading, "build overlap: left build reaches its child");
          }
          assertThat(actual.next().id()).isEqualTo(firstCandidate);
          assertThat(buildReads).as("build-only child reads before the first row").hasSize(2);
          assertThat(arrivals.get()).as("candidate read before the first row").isPositive();
          assertThat(overlap.bothBuilt())
              .as("both builds must finish before either session returns a row").isTrue();
          assertThat(boundary.getPlan()).as("session-local running plan").isNotSameAs(template);
          assertBuiltKeys(boundary.getPlan(), fixture.targetIds());
          var rows = new ArrayList<>(List.of(firstCandidate));
          actual.forEachRemaining(v -> rows.add(v.id()));
          assertThat(rows).containsExactlyElementsOf(expected);
        } finally {
          db.unregisterHook(hook);
        }
        return db;
      } finally {
        graph.tx().rollback();
      }
    } catch (Exception | Error failure) {
      overlap.fail(failure);
      throw failure;
    }
  }

  private static final class BuildOverlap {

    private final CompletableFuture<Void> leftReading = new CompletableFuture<>();
    private final CompletableFuture<Void> rightReading = new CompletableFuture<>();
    private final CompletableFuture<Void> leftBuilt = new CompletableFuture<>();
    private final CompletableFuture<Void> rightBuilt = new CompletableFuture<>();

    void midway(boolean left) {
      // Each fixture has one target per child. The build inserts the first target key before
      // it reads the second child. Pause both builds at that read, then let the left finish first.
      if (left) {
        leftReading.complete(null);
        await(rightReading, "build overlap: right build reaches its child");
      } else {
        rightReading.complete(null);
        await(leftBuilt, "build overlap: left build finishes during the right build");
      }
    }

    void beforeFirstRow(boolean left) {
      var own = left ? leftBuilt : rightBuilt;
      var peer = left ? rightBuilt : leftBuilt;
      own.complete(null);
      await(peer, "both builds complete before either first row");
    }

    boolean bothBuilt() {
      return leftBuilt.isDone() && !leftBuilt.isCompletedExceptionally()
          && rightBuilt.isDone() && !rightBuilt.isCompletedExceptionally();
    }

    void fail(Throwable failure) {
      for (var phase : List.of(leftReading, rightReading, leftBuilt, rightBuilt)) {
        phase.completeExceptionally(failure);
      }
    }
  }

  private static <T> T await(Future<T> signal, String phase) {
    return await(signal, phase, 90);
  }

  private static <T> T await(Future<T> signal, String phase, long timeoutSeconds) {
    try {
      return signal.get(timeoutSeconds, TimeUnit.SECONDS);
    } catch (TimeoutException failure) {
      throw new AssertionError("Hang waiting for " + phase, failure);
    } catch (ExecutionException failure) {
      throw new AssertionError("Worker failed during " + phase, failure.getCause());
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted while waiting for " + phase, interrupted);
    }
  }

  private record ReadHook(Consumer<RID> read) implements RecordHook {

    @Override
    public void onUnregister() {
    }

    @Override
    public void onTrigger(TYPE type, DBRecord record) {
      if (type == TYPE.READ) {
        read.accept(record.getIdentity());
      }
    }
  }

  @Test
  public void requestedBuildAboveTenThousandDistinctTargetsCompletesForBothUsers()
      throws Exception {
    var fixed = graph.addVertex(T.label, "ExclusionParent");
    var visible = graph.addVertex(T.label, "ExclusionChild", "rank", 1);
    var hidden = graph.addVertex(T.label, "ExclusionChild", "rank", 2, "hidden", true);
    visible.addEdge("FirstLink", fixed);
    hidden.addEdge("FirstLink", fixed);
    var survivor = graph.addVertex(T.label, "ExclusionTarget");
    hidden.addEdge("SecondLink", survivor);
    var targets = new ArrayList<Vertex>();
    for (int i = 0; i < 10_001; i++) {
      var target = graph.addVertex(T.label, "ExclusionTarget");
      targets.add(target);
      visible.addEdge("SecondLink", target);
    }
    visible.addEdge("SecondLink", targets.getFirst());
    graph.tx().commit();
    setReaderPolicy("ExclusionChild");
    var admin = graph.traversal();
    var adminOracle = nativeSource(admin);
    var visibleTargets = adminOracle.V(visible.id()).out("SecondLink").dedup().id().toList();
    assertThat(visibleTargets).containsExactlyInAnyOrderElementsOf(
        targets.stream().map(Vertex::id).toList()).hasSizeGreaterThan(10_000);
    assertThat(adminOracle.V(fixed.id()).in("FirstLink").hasId(hidden.id())
        .out("SecondLink").id().toList()).containsExactly(survivor.id());
    var adminKeys = new ArrayList<>(visibleTargets);
    adminKeys.add(survivor.id());
    var expected = ids(query(adminOracle, fixed.id()));
    assertThat(expected).doesNotContain(survivor.id());
    var limit = GlobalConfiguration.QUERY_MATCH_HASH_JOIN_THRESHOLD;
    try (var ignored = GlobalConfigurationScope.set(limit, 10_000L)) {
      var template = assertRequestedRun(admin, fixed.id(), null, expected, adminKeys);
      graph.tx().rollback();
      try (var reader = youTrackDB.cachedPool(databaseName, readerUser, readerPassword).asGraph()) {
        assertUnreadable(reader, hidden.id());
        var source = reader.traversal();
        var oracle = nativeSource(source);
        assertThat(oracle.V(visible.id()).out("SecondLink").dedup().id().toList())
            .containsExactlyInAnyOrderElementsOf(visibleTargets).hasSizeGreaterThan(10_000);
        var readerRows = ids(query(oracle, fixed.id()));
        assertThat(readerRows).contains(survivor.id());
        assertRequestedRun(source, fixed.id(), template, readerRows, visibleTargets);
      }
    }
  }

  @Test
  public void hiddenParentMatchesNativeAcrossBothCacheWarmOrders() throws Exception {
    assertRestrictedParity("ExclusionParent");
  }

  @Test
  public void hiddenChildMatchesNativeAcrossBothCacheWarmOrders() throws Exception {
    assertRestrictedParity("ExclusionChild");
  }

  @Test
  public void hiddenTargetMatchesNativeAcrossBothCacheWarmOrders() throws Exception {
    assertRestrictedParity("ExclusionTarget");
  }

  private void assertRestrictedParity(String resource) throws Exception {
    var fixed = graph.addVertex(T.label, "ExclusionParent", "hidden", true);
    var ranked = graph.addVertex(T.label, "ExclusionChild", "rank", 1, "hidden", true);
    ranked.addEdge("FirstLink", fixed);
    var first = graph.addVertex(T.label, "ExclusionTarget");
    ranked.addEdge("SecondLink", first);
    Object excludedId;
    Object siblingId;
    if (resource.equals("ExclusionTarget")) {
      var second = graph.addVertex(T.label, "ExclusionTarget");
      ranked.addEdge("SecondLink", second);
      graph.tx().commit();

      // Mark the first persisted neighbor as denied, independent of edge insertion order.
      var oracle = nativeSource(graph.traversal());
      var neighbors = oracle.V(ranked.id()).out("SecondLink").id().toList();
      assertThat(neighbors).containsExactlyInAnyOrder(first.id(), second.id());
      excludedId = neighbors.getFirst();
      siblingId = neighbors.getLast();
      oracle.V(excludedId).property("hidden", true).iterate();
      graph.tx().commit();
      assertThat(oracle.V(ranked.id()).out("SecondLink").id().toList())
          .as("denied target precedes readable sibling in the neighbor walk")
          .containsExactly(excludedId, siblingId);
      graph.tx().rollback();
    } else {
      first.property("hidden", true);
      graph.tx().commit();
      excludedId = first.id();
      siblingId = null;
    }
    setReaderPolicy(resource);
    var denied = switch (resource) {
      case "ExclusionParent" -> fixed.id();
      case "ExclusionChild" -> ranked.id();
      case "ExclusionTarget" -> excludedId;
      default -> throw new IllegalArgumentException(resource);
    };
    var cache = GremlinPlanCache.instance(database());
    graph.tx().rollback();
    try (var reader = youTrackDB.cachedPool(databaseName, readerUser, readerPassword).asGraph()) {
      assertUnreadable(reader, denied);
      reader.tx().rollback();
      for (boolean readerFirst : List.of(false, true)) {
        cache.invalidate();
        var entries = observePlanner(cache);
        try {
          InternalExecutionPlan template = null;
          for (var current : readerFirst ? List.of(reader, graph) : List.of(graph, reader)) {
            try {
              assertThat(GremlinPlanCache.instance(database(current))).isSameAs(cache);
              var source = current.traversal();
              var oracle = nativeSource(source);
              var expected = ids(query(oracle, fixed.id()));
              // YTDB-1987: ordinary MATCH NOT can throw on hidden records. Compare with Gremlin,
              // which skips hidden records, not with ordinary MATCH NOT.
              assertThat(expected.contains(excludedId)).as("visibility of the excluded target")
                  .isEqualTo(current == reader && !resource.equals("ExclusionTarget"));
              var hits = cache.getTranslationHits();
              var misses = cache.getTranslationMisses();
              var cold = template == null;
              var keys = new ArrayList<>();
              if (current != reader) {
                keys.add(excludedId);
              }
              if (siblingId != null) {
                keys.add(siblingId);
              }
              var used = assertRequestedRun(source, fixed.id(), null, expected, keys);
              if (siblingId != null) {
                assertThat(expected).as("readable sibling excluded from native rows")
                    .doesNotContain(siblingId);
              }
              assertThat(cache.getTranslationHits() - hits).as("cross-user translation hits")
                  .isEqualTo(cold ? 0 : 1);
              assertThat(cache.getTranslationMisses() - misses).as("cross-user translation misses")
                  .isEqualTo(cold ? 1 : 0);
              if (!cold) {
                assertThat(used).as("cross-user cached template").isSameAs(template);
              }
              template = used;
              assertThat(entries.get()).as("planner entries across users").isOne();
              // A readable edge is not a vertex. Translation must not swallow this start error.
              var error = catchThrowable(() -> ids(query(oracle, edgeParent)));
              assertThat(error).isExactlyInstanceOf(IllegalStateException.class)
                  .hasMessage("Entity is not a vertex");
              try (var invalid = query(source, edgeParent)) {
                assertThat(installed(invalid).getPlan()).isSameAs(template);
                assertThat(catchThrowable(() -> ids(invalid)))
                    .as("translated start error for %s", current == reader ? "reader" : "admin")
                    .isExactlyInstanceOf(error.getClass()).hasMessage(error.getMessage());
              }
            } finally {
              current.tx().rollback();
            }
          }
        } finally {
          cache.beforeUncachedPlanning = null;
        }
      }
    }
  }

  private static void createQueryClasses(DatabaseSessionEmbedded db) {
    for (var name : List.of("ExclusionParent", "ExclusionChild", "ExclusionTarget")) {
      db.createVertexClass(name);
    }
    db.createEdgeClass("FirstLink");
    db.createEdgeClass("SecondLink");
  }

  private static ParentFixture seedParent(YTDBGraph current, int size) {
    var fixed = current.addVertex(T.label, "ExclusionParent");
    var children = new ArrayList<Vertex>();
    var targets = new ArrayList<Vertex>();
    for (int i = 0; i < size; i++) {
      var ranked = current.addVertex(T.label, "ExclusionChild", "rank", i);
      var target = current.addVertex(T.label, "ExclusionTarget");
      ranked.addEdge("FirstLink", fixed);
      ranked.addEdge("SecondLink", target);
      children.add(ranked);
      targets.add(target);
    }
    return new ParentFixture(fixed, children, targets);
  }

  private record ParentFixture(Vertex parent, List<Vertex> children, List<Vertex> targets) {

    Object id() {
      return parent.id();
    }

    List<Object> childIds() {
      return children.stream().map(Vertex::id).toList();
    }

    List<Object> targetIds() {
      return targets.stream().map(Vertex::id).toList();
    }
  }

  private static AtomicInteger observePlanner(GremlinPlanCache cache) {
    var entries = new AtomicInteger();
    cache.beforeUncachedPlanning = (input, context) -> {
      entries.incrementAndGet();
      assertThat(context.getInputParameters()).isNullOrEmpty();
    };
    return entries;
  }

  private static InternalExecutionPlan assertRequestedRun(GraphTraversalSource source, Object id,
      InternalExecutionPlan warmTemplate, List<Object> expectedRows, List<Object> excluded)
      throws Exception {
    try (var actual = query(source, id)) {
      var boundary = installed(actual);
      var template = boundary.getPlan();
      if (warmTemplate != null) {
        assertThat(template).as("cached plan for parent %s", id).isSameAs(warmTemplate);
      }
      var rows = new ArrayList<Object>();
      rows.add(actual.next().id());
      assertBuiltKeys(boundary.getPlan(), excluded);
      assertThat(boundary.getPlan()).as("live plan for parent %s", id).isNotSameAs(template);
      actual.forEachRemaining(vertex -> rows.add(vertex.id()));
      assertThat(rows).as("native rows for parent %s", id).containsExactlyElementsOf(expectedRows);
      return template;
    }
  }

  private static void assertBuiltKeys(InternalExecutionPlan plan, List<Object> excluded)
      throws ReflectiveOperationException {
    var hash = plan.getSteps().stream()
        .filter(step -> step.getClass().getSimpleName().equals("HashJoinMatchStep"))
        .findFirst().orElseThrow();
    // Read the live set before traversal close clears it. Plan text alone proves no execution.
    var field = hash.getClass().getDeclaredField("hashSet");
    field.setAccessible(true);
    var keys = (Set<?>) field.get(hash);
    assertThat(keys).as("completed forward build").isNotNull();
    assertThat(keys).extracting("value").as("forward build keys")
        .containsExactlyInAnyOrderElementsOf(excluded);
  }

  private void setReaderPolicy(String resource) {
    session.activateOnCurrentThread();
    session.begin();
    var security = session.getSharedContext().getSecurity();
    var policy = security.createSecurityPolicy(session, "exclusionVisibility");
    policy.setActive(true);
    policy.setReadRule("hidden IS NOT DEFINED");
    security.saveSecurityPolicy(session, policy);
    security.setSecurityPolicy(session, security.getRole(session, "reader"),
        "database.class." + resource, policy);
    session.commit();
  }

  private static void assertUnreadable(YTDBGraph reader, Object id) {
    var db = database(reader);
    assertThat(catchThrowable(() -> db.getActiveTransaction().loadEntity((RID) id)))
        .as("restricted reader cannot read %s", id).isInstanceOf(RecordNotFoundException.class);
  }

  @Test
  public void charsetThatCorruptsTheScanPreservesTheNativeErrorOnACacheMiss() {
    assertCharsetPreservesNativeError(false);
  }

  @Test
  public void charsetThatCorruptsTheScanPreservesTheNativeErrorDespiteACachedPlan() {
    assertCharsetPreservesNativeError(true);
  }

  private void assertCharsetPreservesNativeError(boolean warm) {
    var source = graph.traversal();
    var db = database();
    var cache = GremlinPlanCache.instance(db);
    cache.invalidate();
    var plan = warm ? installed(query(source, parent.id())).getPlan() : null;
    // Keep the SQL statement cache cold even when the translation cache holds the plan.
    db.getSharedContext().getYqlStatementCache().clear();
    var original = db.getStorage().getCharset();
    // Retain the warm plan across the charset changes to exercise cache-hit admission.
    var context = db.getSharedContext();
    if (warm) {
      context.unregisterListener(cache);
    }
    try {
      db.set(DatabaseSessionEmbedded.ATTRIBUTES.CHARSET, "x-JIS0208");
      var oracle = nativeSource(source);
      assertThat(catchThrowable(() -> ids(query(oracle, parent.id()))))
          .isExactlyInstanceOf(CommandSQLParsingException.class);
      assertDeclines(query(source, parent.id()), query(oracle, parent.id()),
          GremlinTranslationMetrics.of(db));
    } finally {
      try {
        db.set(DatabaseSessionEmbedded.ATTRIBUTES.CHARSET, original);
      } finally {
        if (warm) {
          context.registerListener(cache);
        }
      }
    }

    var restored = query(source, empty.id());
    var restoredPlan = installed(restored).getPlan();
    if (warm) {
      assertThat(restoredPlan).isSameAs(plan);
    }
    assertThat(ids(restored))
        .containsExactlyElementsOf(ids(query(nativeSource(source), empty.id())));
  }

  @Test
  public void encodableButLossyPrintableAsciiKeepsTheScanNative() {
    var db = database();
    var original = db.getStorage().getCharset();
    var source = graph.traversal();
    try {
      // IBM864 encodes printable ASCII but maps the percent sign to the Arabic percent sign.
      db.set(DatabaseSessionEmbedded.ATTRIBUTES.CHARSET, "IBM864");
      var oracle = nativeSource(source);
      assertThat(ids(query(oracle, parent.id()))).contains(unseen.id());
      assertDeclines(query(source, parent.id()), query(oracle, parent.id()),
          GremlinTranslationMetrics.of(db));
    } finally {
      db.set(DatabaseSessionEmbedded.ATTRIBUTES.CHARSET, original);
    }
  }

  @Test
  public void nullStorageCharsetKeepsTheNativeScanAndCountsDeclinesOnAColdCall() {
    assertNullStorageCharsetDeclines(false);
  }

  @Test
  public void nullStorageCharsetKeepsTheNativeScanAndCountsDeclinesAfterAValidCall() {
    assertNullStorageCharsetDeclines(true);
  }

  private void assertNullStorageCharsetDeclines(boolean warm) {
    var db = database();
    var source = graph.traversal();
    GremlinPlanCache.instance(db).invalidate();
    if (warm) {
      var valid = query(source, parent.id());
      installed(valid);
      assertThat(ids(valid))
          .containsExactlyElementsOf(ids(query(nativeSource(source), parent.id())));
    }
    try {
      db.command("ALTER DATABASE CHARSET NULL");
      assertThat(db.getStorage().getCharset()).isNull();
      // Force the native scan to parse SQL with the current charset.
      db.getSharedContext().getYqlStatementCache().clear();
      var oracle = nativeSource(source);
      assertThat(catchThrowable(() -> ids(query(oracle, parent.id()))))
          .isExactlyInstanceOf(NullPointerException.class);
      assertInvalidCharsetDeclines(db, source);
    } finally {
      db.set(DatabaseSessionEmbedded.ATTRIBUTES.CHARSET, "UTF-8");
    }
    var restored = query(source, parent.id());
    installed(restored);
    assertThat(ids(restored))
        .containsExactlyElementsOf(ids(query(nativeSource(source), parent.id())));
  }

  @Test
  public void invalidNonNullCharsetNamesKeepNativeRowsWithoutTranslatorErrors() {
    var db = database();
    var source = graph.traversal();
    for (var charset : List.of("", " ", "not-a-real-charset", "UTF/8", " UTF-8 ")) {
      try {
        db.command("ALTER DATABASE CHARSET '" + charset + "'");
        assertThat(db.getStorage().getCharset()).isEqualTo(charset);
        db.getSharedContext().getYqlStatementCache().clear();
        assertInvalidCharsetDeclines(db, source);
      } finally {
        db.set(DatabaseSessionEmbedded.ATTRIBUTES.CHARSET, "UTF-8");
      }
    }
  }

  private void assertInvalidCharsetDeclines(DatabaseSessionEmbedded db,
      GraphTraversalSource source) {
    var metrics = GremlinTranslationMetrics.of(db);
    var attempts = metrics.getAttempts();
    var declines = metrics.getDeclines();
    var errors = metrics.getErrors();
    assertNativeParity(query(source, parent.id()), query(nativeSource(source), parent.id()));
    assertThat(metrics.getErrors()).isEqualTo(errors);
    assertThat(metrics.getAttempts()).isEqualTo(attempts + 2);
    assertThat(metrics.getDeclines()).isEqualTo(declines + 2);
  }

  @Test
  public void unrelatedTenStepRootsFailTheFixedPositionGate() {
    var source = source(true).withoutStrategies(LazyBarrierStrategy.class);
    var hops = source.V(parent.id());
    var filters = source.V(parent.id());
    for (int i = 0; i < 8; i++) {
      hops.out("SecondLink");
      filters.filter(t -> true);
    }
    var metrics = GremlinTranslationMetrics.of(database());
    for (var traversal : List.of(hops, filters)) {
      var actual = traversal.flatMap(__.out("SecondLink"));
      var attempts = metrics.getAttempts();
      var declines = metrics.getDeclines();
      actual.asAdmin().applyStrategies();
      assertThat(metrics.getAttempts()).isEqualTo(attempts + 2);
      assertThat(metrics.getDeclines()).isEqualTo(declines + 2);
      assertThat(actual.asAdmin().getSteps()).hasSize(10);
      assertThat(ChildrenExclusion.couldMatch(actual.asAdmin())).isFalse();
    }
  }

  @Test
  public void rejectedCandidateArmDoesNotPrepareTheRootsCache() {
    var db = database();
    var cache = GremlinPlanCache.instance(db);
    var config = db.getConfiguration();
    var flag = GlobalConfiguration.COMMAND_TIMEOUT;
    var previous = config.getValueAsLong(flag);
    cache.prepare(db);
    var generation = cache.getGeneration();
    try {
      config.setValue(flag, previous + 1);
      prefix(source(true), parent.id(), "FirstLink", "SecondLink", "rank", Order.asc)
          .fold().flatMap(__.identity()).asAdmin().applyStrategies();
      assertThat(cache.getGeneration()).isEqualTo(generation);
    } finally {
      config.setValue(flag, previous);
    }
  }

  @Test
  public void declinedRootStillValidatesTheReservedAliasInTheCandidateArm() {
    var actual = prefix(source(true), parent.id(), "FirstLink", "SecondLink", "rank", Order.asc)
        .fold().flatMap(__.V().hasLabel("ExclusionTarget").where(P.without("excluded"))
            .as("$reserved"));
    assertThat(catchThrowable(() -> actual.asAdmin().applyStrategies()))
        .isExactlyInstanceOf(ReservedAliasException.class);
  }

  @Test
  public void nullStartIdsLeaveTheChildrenExclusionNativeAndCountOneDecline() {
    var traversal = query(source(true), parent.id()).asAdmin();
    var start = (GraphStep<?, ?>) traversal.getStartStep();
    start.clearIds();
    start.addIds(List.of());
    assertThat(start.getIds()).isNull();
    assertThat(ChildrenExclusion.couldMatch(traversal)).isTrue();
    var nativeSteps = List.copyOf(traversal.getSteps());
    var metrics = GremlinTranslationMetrics.of(database());
    var declines = metrics.getDeclines();
    var errors = metrics.getErrors();

    // Apply only to the root so the candidate traversal does not add a second decline.
    GremlinToMatchStrategy.instance().apply(traversal);

    assertThat(traversal.getSteps()).containsExactlyElementsOf(nativeSteps);
    assertThat(metrics.getErrors()).as("translator errors").isEqualTo(errors);
    assertThat(metrics.getDeclines()).as("translator declines").isEqualTo(declines + 1);
  }

  @Test
  public void unrelatedEdgeInclusionRetainsBothNativeDeclines() {
    var source = source(true).withoutStrategies(LazyBarrierStrategy.class);
    var actual = source.E(edgeParent).outV().order().by("rank", Order.asc).out("SecondLink")
        .dedup().aggregate("seen").fold()
        .flatMap(__.V().hasLabel("ExclusionTarget").where(P.within("seen")));
    var metrics = GremlinTranslationMetrics.of(database());
    var attempts = metrics.getAttempts();
    var declines = metrics.getDeclines();
    actual.asAdmin().applyStrategies();
    assertThat(metrics.getAttempts()).isEqualTo(attempts + 2);
    assertThat(metrics.getDeclines()).isEqualTo(declines + 2);
  }

  @Test
  public void refusedPlanLeavesTheNativeShapeAndCountsTheBaseDeclines() {
    var source = source(true);
    var db = database();
    var metrics = GremlinTranslationMetrics.of(db);
    var cache = GremlinPlanCache.instance(db);
    var entered = new AtomicInteger();
    cache.beforeUncachedPlanning = (input, context) -> {
      entered.incrementAndGet();
      throw new FixedEndPlanningException();
    };
    try {
      var attempts = metrics.getAttempts();
      var declines = metrics.getDeclines();
      assertNativeParity(query(source, parent.id()), query(nativeSource(source), parent.id()));
      assertThat(metrics.getAttempts()).isEqualTo(attempts + 2);
      assertThat(metrics.getDeclines()).isEqualTo(declines + 2);
      assertThat(entered.get()).isEqualTo(1);
    } finally {
      cache.beforeUncachedPlanning = null;
    }
  }

  @Test
  public void resetAndCloneUseTheCurrentLinksWithThePreparedOrderPolicy() {
    var source = source(false);
    var query = query(source, parent.id());
    installed(query);
    assertThat(ids(query)).containsExactlyElementsOf(ids(query(nativeSource(source), parent.id())));
    child.addEdge("SecondLink", unseen);
    var expected = ids(query(nativeSource(source), parent.id()));
    assertThat(expected).containsExactly(missingTarget.id());
    // Both switches on refuses reset before it touches the plan. Children exclusion does
    // not need the partial switch, so turning that switch off still has to replay the
    // prepared order against the edge added after the first pull.
    assertThat(catchThrowable(() -> query.asAdmin().reset()))
        .isExactlyInstanceOf(IllegalStateException.class)
        .hasMessage(
            "Cannot reset traversal while both translation switches are on. Use a fresh traversal.");
    var settings = database().getStorage().getContextConfiguration();
    var partial = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_PARTIAL_ENABLED;
    var previousPartial = settings.setValue(partial, false);
    try {
      query.asAdmin().reset();
      var clone = query.asAdmin().clone();
      assertThat(ids(query)).containsExactlyElementsOf(expected);
      assertThat(clone.toList().stream().map(Vertex::id).toList())
          .containsExactlyElementsOf(expected);
    } finally {
      settings.setValue(partial, previousPartial);
    }
  }

  @Test
  public void settingsWithNoProviderDroppingStrategyAndExactClassModeDeclineEvenWhenWarm() {
    var type = session.createClass("UnlinkedTargetSubtype", "ExclusionTarget");
    var unlinked = graph.addVertex(T.label, type.getName());
    graph.tx().commit();
    var source = source(false);
    assertThat(ids(query(source, parent.id()))).contains(missingTarget.id(), unlinked.id());
    assertThat(ids(query(nativeSource(source)
        .with(YTDBQueryConfigParam.polymorphicQuery.name(), false), parent.id())))
        .containsExactlyInAnyOrder(missingTarget.id(), unseen.id());
    var metrics = GremlinTranslationMetrics.of(database());
    for (var variant : List.of(
        source.withoutStrategies(YTDBStandardOrderSemanticsStrategy.class),
        source.with(YTDBQueryConfigParam.polymorphicQuery.name(), false),
        source.withSideEffect("excluded",
            (Supplier<List<Vertex>>) () -> new ArrayList<>(List.of(unseen))))) {
      assertDeclines(query(variant, parent.id()), query(nativeSource(variant), parent.id()),
          metrics);
    }
  }

  @Test
  public void subclassesAndPendingTargetsFollowTheNativeOrderedClassScan() {
    session.createClass("SpecialParent", "ExclusionParent");
    session.createClass("SpecialChild", "ExclusionChild");
    session.createClass("SpecialTarget", "ExclusionTarget");
    var specialParent = graph.addVertex(T.label, "SpecialParent");
    var specialChild = graph.addVertex(T.label, "SpecialChild", "rank", 2);
    var specialTarget = graph.addVertex(T.label, "SpecialTarget");
    specialChild.addEdge("FirstLink", specialParent);
    specialChild.addEdge("SecondLink", specialTarget);
    graph.tx().commit();
    var source = source(false);
    var pendingTarget = graph.addVertex(T.label, "SpecialTarget");
    var pendingExcluded = graph.addVertex(T.label, "ExclusionTarget");
    specialChild.addEdge("SecondLink", pendingExcluded);
    var expected = ids(query(nativeSource(source), specialParent.id()));
    assertThat(expected).contains(pendingTarget.id())
        .doesNotContain(specialTarget.id(), pendingExcluded.id());
    var translated = query(source, specialParent.id());
    installed(translated);
    assertThat(ids(translated)).containsExactlyElementsOf(expected);
  }

  @Test
  public void aPropertyPolicyHidesTheKeyWithoutDroppingAVisibleNull() throws Exception {
    var nullable = graph.addVertex(T.label, "ExclusionChild", "rank", null, "visible", true);
    var nullTarget = graph.addVertex(T.label, "ExclusionTarget");
    nullable.addEdge("FirstLink", parent);
    nullable.addEdge("SecondLink", nullTarget);
    graph.tx().commit();
    session.activateOnCurrentThread();
    session.begin();
    var security = session.getSharedContext().getSecurity();
    var policy = security.createSecurityPolicy(session, "exclusionRankPolicy");
    policy.setActive(true);
    policy.setReadRule("visible = true");
    security.saveSecurityPolicy(session, policy);
    security.setSecurityPolicy(session, security.getRole(session, "reader"),
        "database.class.ExclusionChild.rank", policy);
    session.commit();
    try (var reader = new SessionPoolImpl(youTrackDB, databaseName, readerUser, readerPassword)
        .asGraph()) {
      for (boolean keep : List.of(true, false)) {
        var source = reader.traversal().with(YTDBQueryConfigParam.orderIncludesMissingKey, keep)
            .withoutStrategies(ProductiveByStrategy.class);
        var expected = ids(query(nativeSource(source), parent.id()));
        if (keep) {
          assertThat(expected).containsExactly(unseen.id());
        } else {
          assertThat(expected).containsExactlyInAnyOrder(rankedTarget.id(), missingTarget.id(),
              unseen.id());
        }
        var actual = query(source, parent.id());
        installed(actual);
        assertThat(ids(actual)).containsExactlyElementsOf(expected);
      }
      var dropping = reader.traversal().with(YTDBQueryConfigParam.orderIncludesMissingKey, false);
      var tx = ((YTDBGraphInternal) reader).tx();
      var metrics = GremlinTranslationMetrics.of(tx.getDatabaseSession());
      var productive = dropping.withStrategies(ProductiveByStrategy.instance());
      assertDeclines(query(productive, parent.id()), query(nativeSource(productive), parent.id()),
          metrics, 3);
      var listed = dropping.withStrategies(
          ProductiveByStrategy.build().productiveKeys("rank").create());
      var actual = query(listed, parent.id());
      installed(actual);
      assertThat(ids(actual))
          .containsExactlyElementsOf(ids(query(nativeSource(listed), parent.id())));
    } finally {
      session.activateOnCurrentThread();
    }
  }

  @Test
  public void registrySwitchLeavesTheNativeShapeAndCountsNoAttempt() {
    var db = database();
    var config = db.getConfiguration();
    var flag = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED;
    var previous = config.getValueAsBoolean(flag);
    var source = source(true);
    var metrics = GremlinTranslationMetrics.of(db);
    var attempts = metrics.getAttempts();
    try {
      config.setValue(flag, false);
      var disabled = query(source, parent.id());
      var expected = query(nativeSource(source), parent.id());
      assertNativeParity(disabled, expected);
      assertThat(metrics.getAttempts()).isEqualTo(attempts);
    } finally {
      config.setValue(flag, previous);
    }
  }

  @Test
  public void insertedRootOrTrailingCandidateStepRetainsBothNativeDeclines() {
    var source = source(true);
    var metrics = GremlinTranslationMetrics.of(database());
    for (boolean trailing : List.of(false, true)) {
      Function<GraphTraversalSource, GraphTraversal<?, Vertex>> build = g -> {
        var prefix = prefix(g, parent.id(), "FirstLink", "SecondLink", "rank", Order.asc);
        var arm = __.V().hasLabel("ExclusionTarget").where(P.without("excluded"));
        if (trailing) {
          arm.filter(t -> false);
        } else {
          var aggregate = prefix.asAdmin().getSteps().getLast();
          prefix.asAdmin().removeStep(prefix.asAdmin().getSteps().size() - 1);
          prefix.sideEffect(t -> {
          }).asAdmin().addStep(aggregate);
        }
        return prefix.fold().flatMap(arm);
      };
      var attempts = metrics.getAttempts();
      var declines = metrics.getDeclines();
      assertNativeParity(build.apply(source), build.apply(nativeSource(source)));
      assertThat(metrics.getAttempts()).isEqualTo(attempts + 2);
      assertThat(metrics.getDeclines()).isEqualTo(declines + 2);
    }
  }

  @Test
  public void changedFoldAndNearMissesDoNotUseTheTemplateInEitherWarmUpOrder() {
    record Variant(String name, Function<GraphTraversalSource, GraphTraversal<?, Vertex>> build) {
    }
    var variants = List.of(
        new Variant("steps follow the exclusion", g -> query(g, parent.id()).limit(0)),
        new Variant("sack", g -> query(g.withSack(1), parent.id())),
        new Variant("path", g -> query(g.withPath(), parent.id())),
        new Variant("an inserted decoration", g -> query(g.withStrategies(new ZeroChildren()),
            parent.id())),
        new Variant("the aggregate key is also a step label", g -> g.V(parent.id())
            .hasLabel("ExclusionParent").as("excluded").in("FirstLink").hasLabel("ExclusionChild")
            .order().by("rank", Order.asc).out("SecondLink").dedup().aggregate("excluded").fold()
            .flatMap(__.V().hasLabel("ExclusionTarget").where(P.without("excluded")))),
        new Variant("second order key", g -> {
          var query = query(g, parent.id());
          var order = (OrderGlobalStep<?, ?>) query.asAdmin().getSteps().get(4);
          order.modulateBy(__.values("other").asAdmin(), Order.desc);
          return query;
        }),
        new Variant("no RID tie break",
            g -> query(g.withoutStrategies(YTDBOrderRidTieBreakStrategy.class), parent.id())),
        new Variant("changed hop direction", g -> g.V(parent.id()).hasLabel("ExclusionParent")
            .out("FirstLink").hasLabel("ExclusionChild").order().by("rank", Order.asc)
            .out("SecondLink").dedup().aggregate("excluded").fold()
            .flatMap(__.V().hasLabel("ExclusionTarget").where(P.without("excluded")))),
        new Variant("descending primary order with ascending RID tie-break", g -> {
          var actual = traversal(g, parent.id(), "FirstLink", "SecondLink",
              "ExclusionTarget", "rank", Order.desc, P.without("excluded"));
          var order = (OrderGlobalStep<?, ?>) actual.asAdmin().getSteps().get(4);
          order.modulateBy(new RecordIdSortKeyTraversal<>(), Order.asc);
          return actual;
        }),
        new Variant("within", g -> traversal(g, parent.id(), "FirstLink", "SecondLink",
            "ExclusionTarget", "rank", Order.asc, P.within("excluded"))),
        new Variant("extra candidate filter", g -> prefix(g, parent.id(), "FirstLink",
            "SecondLink", "rank", Order.asc).fold()
            .flatMap(__.V().hasLabel("ExclusionTarget").hasId(rankedTarget.id())
                .where(P.without("excluded")))),
        new Variant("custom list fold", g -> prefix(g, parent.id(), "FirstLink",
            "SecondLink", "rank", Order.asc)
            .<List<Vertex>>fold(new ArrayList<>(), (list, vertex) -> list)
            .flatMap(__.V().hasLabel("ExclusionTarget").where(P.without("excluded")))),
        new Variant("custom fold reducer on a default seed", this::withThrowingFold));
    var db = database();
    var metrics = GremlinTranslationMetrics.of(db);
    var cache = GremlinPlanCache.instance(db);
    var source = source(true);
    for (var variant : variants) {
      for (boolean validFirst : List.of(true, false)) {
        cache.invalidate();
        if (validFirst) {
          var valid = query(source, parent.id());
          installed(valid);
          assertThat(ids(valid)).containsExactly(unseen.id());
        }
        try {
          assertDeclines(variant.build().apply(source), variant.build().apply(nativeSource(source)),
              metrics);
        } catch (AssertionError failure) {
          throw new AssertionError(variant.name(), failure);
        }
        if (!validFirst) {
          var valid = query(source, parent.id());
          installed(valid);
          assertThat(ids(valid)).containsExactly(unseen.id());
        }
      }
    }
  }

  private GraphTraversal<Vertex, Vertex> withThrowingFold(GraphTraversalSource source) {
    var query = query(source, parent.id());
    var steps = query.asAdmin().getSteps();
    @SuppressWarnings("unchecked")
    var fold = (FoldStep<Vertex, List<Vertex>>) steps.get(steps.size() - 2);
    fold.setReducingBiOperator((seed, value) -> {
      throw new IllegalStateException("custom fold reducer");
    });
    return query;
  }

  @Test
  public void aCustomReducerStillThrowsWhenPulled() {
    var source = source(true);
    installed(query(source, empty.id()));
    assertThat(catchThrowable(() -> ids(withThrowingFold(source))))
        .isExactlyInstanceOf(IllegalStateException.class).hasMessage("custom fold reducer");
  }

  public static final class ZeroChildren extends AbstractTraversalStrategy<DecorationStrategy>
      implements DecorationStrategy {

    @Override
    public void apply(Traversal.Admin<?, ?> traversal) {
      if (traversal.isRoot()) {
        traversal.addStep(4, new RangeGlobalStep<>(traversal, 0, 0));
      }
    }
  }

  @Test
  public void explicitStandardStrategyDropsMissingKeysAndStillRejectsExplicitKeeping() {
    var source = graph.traversal().withStrategies(StandardOrderSemanticsStrategy.instance());
    var actual = query(source, parent.id());
    installed(actual);
    assertThat(ids(actual))
        .containsExactlyElementsOf(ids(query(nativeSource(source), parent.id())));
    assertThat(catchThrowable(() -> ids(query(source
        .with(YTDBQueryConfigParam.orderIncludesMissingKey.name(), true), parent.id()))))
        .isExactlyInstanceOf(ContradictoryOrderSemanticsException.class);
  }

  @Test
  public void keepingModeSharesThePhysicalPlanButNotTheTemplateAcrossSortProperties() {
    var cache = GremlinPlanCache.instance(database());
    var publications = new AtomicInteger();
    var entries = new AtomicInteger();
    cache.afterTranslationPublication = publications::incrementAndGet;
    cache.beforeUncachedPlanning = (input, context) -> entries.incrementAndGet();
    try {
      var source = source(true);
      var nativeSource = nativeSource(source);
      for (var key : List.of("rank", "anotherRank", "rank", "anotherRank")) {
        var actual = traversal(source, parent.id(), "FirstLink", "SecondLink", "ExclusionTarget",
            key, Order.asc, P.without("excluded"));
        installed(actual);
        assertThat(ids(actual)).containsExactlyElementsOf(ids(traversal(nativeSource, parent.id(),
            "FirstLink", "SecondLink", "ExclusionTarget", key, Order.asc, P.without("excluded"))));
      }
      assertThat(publications.get()).isEqualTo(2);
      assertThat(entries.get()).isOne();
    } finally {
      cache.afterTranslationPublication = null;
      cache.beforeUncachedPlanning = null;
    }
  }

  @Test
  public void eachHopAndClassContributeToTemplateIdentity() {
    var source = source(true);
    var cache = GremlinPlanCache.instance(database());
    var entries = new AtomicInteger();
    var counters = new GremlinShapeBuffer.Counters();
    GremlinShapeBuffer.startCounting(counters);
    cache.beforeUncachedPlanning = (input, context) -> entries.incrementAndGet();
    var base = List.of("ExclusionParent", "FirstLink", "ExclusionChild", "SecondLink",
        "ExclusionTarget");
    var alternatives = List.of("V", "SecondLink", "V", "FirstLink", "EmptyExclusionTarget");
    try {
      for (boolean warm : List.of(false, true)) {
        for (int i = -1; i < base.size(); i++) {
          var names = new ArrayList<>(base);
          if (i >= 0) {
            names.set(i, alternatives.get(i));
          }
          Function<GraphTraversalSource, GraphTraversal<Vertex, Vertex>> build =
              g -> g.V(parent.id()).hasLabel(names.get(0)).in(names.get(1)).hasLabel(names.get(2))
                  .order().by("rank", Order.asc).out(names.get(3)).dedup().aggregate("excluded")
                  .fold().flatMap(__.V().hasLabel(names.get(4)).where(P.without("excluded")));
          var actual = build.apply(source);
          installed(actual);
          assertThat(ids(actual)).containsExactlyElementsOf(ids(build.apply(nativeSource(source))));
          assertThat(entries.get()).isEqualTo(warm ? base.size() + 1 : i + 2);
          assertThat(counters.hits).isEqualTo(warm ? i + 2 : 0);
        }
      }
    } finally {
      GremlinShapeBuffer.stopCounting();
      cache.beforeUncachedPlanning = null;
    }
  }

  @Test
  public void nonemptyStoredCollectionStaysNativeColdAndWarm() {
    assertDeclinesColdAndWarm("rank", g -> {
      var actual = query(g, empty.id());
      actual.asAdmin().getSideEffects().set("excluded", new ArrayList<>(List.of(unseen)));
      return actual;
    }, g -> {
    });
  }

  @Test
  public void addedAggregateValueStaysNativeColdAndWarm() {
    assertDeclinesColdAndWarm("rank", g -> {
      var actual = query(g, empty.id());
      actual.asAdmin().getSideEffects().add("excluded", List.of(unseen));
      return actual;
    }, g -> {
    });
  }

  @Test
  public void mergedAggregateValueStaysNativeColdAndWarm() {
    assertDeclinesColdAndWarm("rank", g -> {
      var actual = query(g, empty.id());
      var incoming = query(g, empty.id()).asAdmin().getSideEffects();
      incoming.add("excluded", List.of(unseen));
      incoming.mergeInto(actual.asAdmin().getSideEffects());
      return actual;
    }, g -> {
    });
  }

  @Test
  public void emptyStoredCollectionStaysNativeWhenFilledAfterPreparation() {
    assertDeclinesColdAndWarm("rank", g -> {
      var actual = query(g, empty.id());
      actual.asAdmin().getSideEffects().set("excluded", new ArrayList<Vertex>());
      return actual;
    }, g -> g.asAdmin().getSideEffects().<List<Vertex>>get("excluded").add(unseen));
  }

  @Test
  public void sharedPredicateChangedByAnotherTraversalKeepsItsCapturedScope() {
    assertDeclinesColdAndWarm("rank", g -> {
      var p = P.without("other");
      var actual = queryWithOtherScope(g, p);
      nativeSource(g).withSideEffect("other", List.of("excluded")).inject("probe")
          .where(p).iterate();
      return actual;
    }, g -> {
    });
  }

  @Test
  public void changedCallerListDoesNotChangeTheCapturedPredicateScope() {
    assertDeclinesColdAndWarm("rank", g -> {
      var keys = new ArrayList<>(List.of("other"));
      var actual = queryWithOtherScope(g, P.without(keys));
      keys.set(0, "excluded");
      return actual;
    }, g -> {
    });
  }

  private GraphTraversal<Vertex, Vertex> queryWithOtherScope(GraphTraversalSource source,
      P<String> p) {
    return traversal(source.withSideEffect("other", List.of(unseen)), empty.id(),
        "FirstLink", "SecondLink", "ExclusionTarget", "rank", Order.asc, p);
  }

  @Test
  public void removingTheGraphStepStrategyKeepsTheExactLabelTestColdAndWarm() {
    session.createClass("SpecialTarget", "ExclusionTarget");
    var subclass = graph.addVertex(T.label, "SpecialTarget");
    graph.tx().commit();
    assertThat(ids(query(nativeSource(source(true)), empty.id()))).contains(subclass.id());
    assertDeclinesColdAndWarm("rank",
        g -> query(g.withoutStrategies(YTDBGraphStepStrategy.class), empty.id()), g -> {
        });
  }

  @Test
  public void lambdaRestrictionStillRejectsTheNativeOrderStepColdAndWarm() {
    assertDeclinesColdAndWarm("lambdaRank", g -> traversal(
        g.withStrategies(LambdaRestrictionStrategy.instance()), parent.id(), "FirstLink",
        "SecondLink", "ExclusionTarget", "lambdaRank", Order.asc, P.without("excluded")),
        g -> {
        });
  }

  @Test
  public void customVerificationStillRejectsTheNativeAggregateStepColdAndWarm() {
    assertDeclinesColdAndWarm("rank",
        g -> query(g.withStrategies(new RejectAggregate()), parent.id()), g -> {
        });
  }

  public static final class RejectAggregate
      extends AbstractTraversalStrategy<VerificationStrategy> implements VerificationStrategy {

    @Override
    public void apply(Traversal.Admin<?, ?> traversal) {
      if (traversal.getSteps().stream().anyMatch(AggregateStep.class::isInstance)) {
        throw new VerificationException("Aggregate is not allowed", traversal);
      }
    }
  }

  private void assertDeclinesColdAndWarm(String sort,
      Function<GraphTraversalSource, GraphTraversal<?, Vertex>> build,
      Consumer<GraphTraversal<?, Vertex>> beforePull) {
    var db = database();
    var cache = GremlinPlanCache.instance(db);
    var metrics = GremlinTranslationMetrics.of(db);
    var source = source(true);
    var entries = new AtomicInteger();
    var publications = new AtomicInteger();
    cache.beforeUncachedPlanning = (input, context) -> entries.incrementAndGet();
    cache.afterTranslationPublication = publications::incrementAndGet;
    var counters = new GremlinShapeBuffer.Counters();
    GremlinShapeBuffer.startCounting(counters);
    try {
      cache.invalidate();
      for (boolean warm : List.of(false, true)) {
        var declines = metrics.getDeclines();
        var attempts = metrics.getAttempts();
        var hits = cache.getTranslationHits();
        var misses = cache.getTranslationMisses();
        assertNativeParity(build.apply(source), build.apply(nativeSource(source)), beforePull);
        // The unchanged candidate-arm pass looks up its own ordinary shape, not the motif.
        assertThat(cache.getTranslationHits() - hits).as("child hits when warm=%s", warm)
            .isEqualTo(warm ? 1 : 0);
        assertThat(cache.getTranslationMisses() - misses).as("child misses when warm=%s", warm)
            .isEqualTo(warm ? 0 : 1);
        assertThat(metrics.getDeclines()).isEqualTo(declines + 2);
        assertThat(metrics.getAttempts()).isEqualTo(attempts + 2);
        assertThat(entries.get()).isEqualTo(warm ? 1 : 0);
        var previousPublications = publications.get();
        assertThat(previousPublications).isEqualTo(warm ? 2 : 1);
        var previousHits = counters.hits;
        var accepted = traversal(source, warm ? empty.id() : parent.id(), "FirstLink",
            "SecondLink", "ExclusionTarget", sort, Order.asc, P.without("excluded"));
        installed(accepted);
        assertThat(entries.get()).isOne();
        assertThat(publications.get()).isEqualTo(previousPublications + (warm ? 0 : 1));
        assertThat(counters.hits).isEqualTo(previousHits + (warm ? 1 : 0));
      }
    } finally {
      GremlinShapeBuffer.stopCounting();
      cache.beforeUncachedPlanning = null;
      cache.afterTranslationPublication = null;
    }
  }

  @Test
  public void allowedVerifiersAndUnrelatedStoredValuesStillPermitMatch() {
    var source = source(true).withStrategies(ReadOnlyStrategy.instance(),
        ReservedKeysVerificationStrategy.build().throwException().create(),
        EdgeLabelVerificationStrategy.build().throwException().create());
    assertThat(ids(query(nativeSource(source), parent.id()))).containsExactly(unseen.id());
    var actual = query(source, parent.id());
    var sideEffects = actual.asAdmin().getSideEffects();
    sideEffects.register("unrelated", List::of, (previous, next) -> previous);
    sideEffects.set("unrelated", List.of());
    installed(actual);
    assertThat(ids(actual)).containsExactly(unseen.id());
  }

  @Test
  public void replacedRidTieBreakStaysNativeEvenWithTwoAscendingComparators() {
    assertDeclinesColdAndWarm("rank", g -> {
      var actual = query(g.withoutStrategies(YTDBOrderRidTieBreakStrategy.class), parent.id());
      var order = (OrderGlobalStep<?, ?>) actual.asAdmin().getSteps().get(4);
      order.modulateBy(__.values("other").asAdmin(), Order.asc);
      return actual;
    }, g -> {
    });
  }

  @Test
  public void literalEdgeAndStoredValueGuardsAlsoApplyWithoutTheTemplateCache() {
    session.createClass("'FirstLink'", "E");
    var source = source(true).withStrategies(GremlinToMatchStrategy.withTranslationCache(false));
    var normal = query(source, parent.id());
    installed(normal);
    assertThat(ids(normal)).containsExactly(unseen.id());

    var metrics = GremlinTranslationMetrics.of(database());
    var oracle = nativeSource(source);
    assertDeclines(traversal(source, parent.id(), "'FirstLink'", "SecondLink", "ExclusionTarget",
        "rank", Order.asc, P.without("excluded")),
        traversal(oracle, parent.id(), "'FirstLink'", "SecondLink", "ExclusionTarget", "rank",
            Order.asc, P.without("excluded")),
        metrics);

    var actual = query(source, empty.id());
    var expected = query(oracle, empty.id());
    for (var traversal : List.of(actual, expected)) {
      traversal.asAdmin().getSideEffects().set("excluded", new ArrayList<>(List.of(unseen)));
    }
    assertDeclines(actual, expected, metrics);
  }

  @Test
  public void onlyAsciiCandidateNamesUseTheTemplateColdAndWarm() {
    var source = source(true);
    var cache = GremlinPlanCache.instance(database());
    for (var name : List.of("M_2", "M\u203E", "M照", "Mi`d", "M" + '\\' + "u0075", "\u2003")) {
      session.createVertexClass(name);
      graph.addVertex(T.label, name);
    }
    graph.tx().commit();
    for (var name : List.of("M\u203E", "M照", "Mi`d", "M" + '\\' + "u0075", "\u2003")) {
      cache.invalidate();
      for (boolean warm : List.of(false, true)) {
        if (warm) {
          installed(query(source, parent.id(), "M_2"));
        }
        var hits = cache.getTranslationHits();
        var misses = cache.getTranslationMisses();
        var actual = query(source, empty.id(), name);
        assertNativeParity(actual, query(nativeSource(source), empty.id(), name));
        assertThat(cache.getTranslationHits() - hits).as("%s child hits, warm=%s", name, warm)
            .isEqualTo(warm ? 1 : 0);
        assertThat(cache.getTranslationMisses() - misses).as("%s child misses, warm=%s", name, warm)
            .isEqualTo(warm ? 0 : 1);
      }
    }
    var ascii = query(source, empty.id(), "M_2");
    installed(ascii);
    assertThat(ids(ascii))
        .containsExactlyElementsOf(ids(query(nativeSource(source), empty.id(), "M_2")));
  }

  @Test
  public void nameResolutionMismatchesStayNativeInBothMissingKeyModes() {
    for (var name : List.of("'FirstLink'", "\"FirstLink\"", "`FirstLink`", "''",
        "'SecondLink'", "\"SecondLink\"", "`SecondLink`")) {
      session.createClass(name, "E");
    }
    for (var name : List.of("Mi`d", "M" + '\\' + "u0075", "\u2003", "M照", "M?")) {
      session.createVertexClass(name);
      graph.addVertex(T.label, name);
    }
    child.addEdge("'FirstLink'", empty);
    child.addEdge("'SecondLink'", unseen);
    graph.tx().commit();
    session.set(DatabaseSessionEmbedded.ATTRIBUTES.CHARSET, "UTF-8");
    var metrics = GremlinTranslationMetrics.of(database());
    for (boolean keep : List.of(true, false)) {
      var source = source(keep);
      assertNameDeclinesBeforePlanning(query(source, parent.id(), "\u2003"),
          query(nativeSource(source), parent.id(), "\u2003"), metrics);
    }
    session.set(DatabaseSessionEmbedded.ATTRIBUTES.CHARSET, "ISO-8859-1");
    for (boolean keep : List.of(true, false)) {
      var source = source(keep);
      var nativeSource = nativeSource(source);
      for (var e1 : List.of("'FirstLink'", "\"FirstLink\"", "`FirstLink`", "''")) {
        assertDeclines(traversal(source, parent.id(), e1, "SecondLink", "ExclusionTarget",
            "rank", Order.asc, P.without("excluded")),
            traversal(nativeSource, parent.id(), e1, "SecondLink", "ExclusionTarget",
                "rank", Order.asc, P.without("excluded")),
            metrics);
      }
      for (var e2 : List.of("'SecondLink'", "\"SecondLink\"", "`SecondLink`")) {
        assertDeclines(traversal(source, parent.id(), "FirstLink", e2, "ExclusionTarget",
            "rank", Order.asc, P.without("excluded")),
            traversal(nativeSource, parent.id(), "FirstLink", e2, "ExclusionTarget",
                "rank", Order.asc, P.without("excluded")),
            metrics);
      }
      for (var candidate : List.of("Mi`d", "M" + '\\' + "u0075", "M照")) {
        assertNameDeclinesBeforePlanning(query(source, parent.id(), candidate),
            query(nativeSource, parent.id(), candidate), metrics);
      }
      for (var property : List.of("p:q", "p q", "out_SecondLink", "@class", "~label")) {
        assertDeclines(traversal(source, parent.id(), "FirstLink", "SecondLink",
            "ExclusionTarget", property, Order.asc, P.without("excluded")),
            traversal(nativeSource, parent.id(), "FirstLink", "SecondLink",
                "ExclusionTarget", property, Order.asc, P.without("excluded")),
            metrics);
      }
    }
  }

  private void assertNameDeclinesBeforePlanning(GraphTraversal<?, Vertex> actual,
      GraphTraversal<?, Vertex> expected, GremlinTranslationMetrics metrics) {
    var cache = GremlinPlanCache.instance(database());
    cache.beforeUncachedPlanning = (input, context) -> {
      throw new AssertionError("An unsupported name must not reach the planner");
    };
    try {
      assertDeclines(actual, expected, metrics);
    } finally {
      cache.beforeUncachedPlanning = null;
    }
  }

  @Test
  public void parentConversionMatchesNativeBeforeClassFilteringOnColdAndWarmCalls() {
    var source = source(true);
    var nativeSource = nativeSource(source);
    var cache = GremlinPlanCache.instance(database());
    var collection = ((RID) parent.id()).getCollectionId();
    var document = database().getActiveTransaction().newEntity("ExclusionDocument");
    document.setProperty("name", "document");
    graph.tx().commit();
    var pending = graph.addVertex(T.label, "ExclusionParent");
    child.addEdge("FirstLink", pending);
    for (var id : List.of(edgeParent, document.getIdentity(), child.id(),
        new RecordId(collection, 999_999),
        new RecordId(collection, -1), pending.id())) {
      cache.invalidate();
      assertParentOutcome(source, nativeSource, id, "ExclusionTarget");
      installed(query(source, parent.id()));
      assertParentOutcome(source, nativeSource, id, "ExclusionTarget");
    }
    cache.invalidate();
    assertParentOutcome(source, nativeSource, edgeParent, "EmptyExclusionTarget");
    assertThat(ids(query(source, parent.id(), "EmptyExclusionTarget"))).isEmpty();
    assertParentOutcome(source, nativeSource, edgeParent, "EmptyExclusionTarget");
  }

  private static void assertParentOutcome(GraphTraversalSource source,
      GraphTraversalSource nativeSource, Object id, String candidate) {
    var actual = query(source, id, candidate);
    installed(actual);
    var expected = query(nativeSource, id, candidate);
    var rows = new ArrayList<Object>();
    var error = catchThrowable(() -> rows.addAll(ids(expected)));
    if (error == null) {
      assertThat(ids(actual)).containsExactlyElementsOf(rows);
    } else {
      var actualError = catchThrowable(() -> ids(actual));
      assertThat(actualError).isExactlyInstanceOf(error.getClass()).hasMessage(error.getMessage());
    }
  }

  private static void assertDeclines(GraphTraversal<?, Vertex> actual,
      GraphTraversal<?, Vertex> expected, GremlinTranslationMetrics metrics) {
    assertDeclines(actual, expected, metrics, 2);
  }

  private static void assertDeclines(GraphTraversal<?, Vertex> actual,
      GraphTraversal<?, Vertex> expected, GremlinTranslationMetrics metrics, int count) {
    var declines = metrics.getDeclines();
    var attempts = metrics.getAttempts();
    assertNativeParity(actual, expected);
    assertThat(metrics.getDeclines()).isEqualTo(declines + count);
    assertThat(metrics.getAttempts()).isEqualTo(attempts + count);
  }

  private static void assertNativeParity(GraphTraversal<?, Vertex> actual,
      GraphTraversal<?, Vertex> expected) {
    assertNativeParity(actual, expected, g -> {
    });
  }

  private static void assertNativeParity(GraphTraversal<?, Vertex> actual,
      GraphTraversal<?, Vertex> expected, Consumer<GraphTraversal<?, Vertex>> beforePull) {
    var expectedPreparation = catchThrowable(() -> expected.asAdmin().applyStrategies());
    var actualPreparation = catchThrowable(() -> actual.asAdmin().applyStrategies());
    if (expectedPreparation == null) {
      assertThat(actualPreparation).isNull();
    } else {
      assertThat(actualPreparation).isExactlyInstanceOf(expectedPreparation.getClass())
          .hasMessage(expectedPreparation.getMessage());
    }
    assertThat(actual.asAdmin().getSteps().stream().map(Object::getClass).toList())
        .isEqualTo(expected.asAdmin().getSteps().stream().map(Object::getClass).toList());
    if (expectedPreparation != null) {
      return;
    }
    beforePull.accept(expected);
    beforePull.accept(actual);
    var rows = new ArrayList<Object>();
    var error = catchThrowable(() -> rows.addAll(ids(expected)));
    if (error == null) {
      assertThat(ids(actual)).containsExactlyElementsOf(rows);
    } else {
      assertThat(catchThrowable(() -> ids(actual))).isExactlyInstanceOf(error.getClass())
          .hasMessage(error.getMessage());
    }
  }

  private static YTDBMatchPlanStep<?, ?> installed(GraphTraversal<?, ?> query) {
    query.asAdmin().applyStrategies();
    assertThat(query.asAdmin().getSteps()).hasSize(1);
    assertThat(query.asAdmin().getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
    var boundary = (YTDBMatchPlanStep<?, ?>) query.asAdmin().getStartStep();
    assertThat(boundary.getPlan().prettyPrint(0, 2)).contains("FORWARD BUILD");
    return boundary;
  }

  private DatabaseSessionEmbedded database() {
    return database(graph);
  }

  private static DatabaseSessionEmbedded database(YTDBGraph current) {
    var tx = ((YTDBGraphInternal) current).tx();
    tx.readWrite();
    return tx.getDatabaseSession();
  }

  private GraphTraversalSource source(boolean keep) {
    return graph.traversal().with(YTDBQueryConfigParam.orderIncludesMissingKey, keep);
  }

  private static GraphTraversalSource nativeSource(GraphTraversalSource source) {
    return source.withoutStrategies(GremlinToMatchStrategy.class);
  }

  private static GraphTraversal<Vertex, Vertex> query(GraphTraversalSource source, Object parent) {
    return query(source, parent, "ExclusionTarget");
  }

  private static GraphTraversal<Vertex, Vertex> query(GraphTraversalSource source, Object parent,
      String candidate) {
    return traversal(source, parent, "FirstLink", "SecondLink", candidate, "rank", Order.asc,
        P.without("excluded"));
  }

  private static GraphTraversal<Vertex, Vertex> traversal(GraphTraversalSource source,
      Object parent,
      String first, String second, String candidate, String property, Order order,
      P<String> where) {
    return prefix(source, parent, first, second, property, order).fold()
        .flatMap(__.V().hasLabel(candidate).where(where));
  }

  private static GraphTraversal<Vertex, Vertex> prefix(GraphTraversalSource source, Object parent,
      String first, String second, String property, Order order) {
    return source.V(parent).hasLabel("ExclusionParent").in(first).hasLabel("ExclusionChild")
        .order().by(property, order).out(second).dedup().aggregate("excluded");
  }

  private static List<Object> ids(GraphTraversal<?, Vertex> query) {
    return query.toList().stream().map(Vertex::id).toList();
  }
}
