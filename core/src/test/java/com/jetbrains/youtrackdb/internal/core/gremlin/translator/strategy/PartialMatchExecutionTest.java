package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.api.gremlin.YTDBGraphTraversalSource;
import com.jetbrains.youtrackdb.internal.common.profiler.Ticker;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.QueryMonitoringMode;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.YTDBQueryMetricsStep;
import com.jetbrains.youtrackdb.internal.core.command.BasicCommandContext;
import com.jetbrains.youtrackdb.internal.core.command.CommandContext;
import com.jetbrains.youtrackdb.internal.core.config.ContextConfiguration;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbeddedPooled;
import com.jetbrains.youtrackdb.internal.core.db.SessionPoolImpl;
import com.jetbrains.youtrackdb.internal.core.gremlin.GraphBaseTest;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBElementImpl;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraphQuery;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBTransaction;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.AbstractMatchPlanStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.BoundaryOutputType;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.MixedQueryOwnerStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.MultiPlanMatchStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.ResultShaping;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.YTDBMatchPlanStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.step.filter.YTDBHasLabelStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.step.sideeffect.YTDBGraphStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.YTDBStrategyUtil;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.optimization.YTDBGraphStepStrategy;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass.INDEX_TYPE;
import com.jetbrains.youtrackdb.internal.core.query.RegisteredQuery;
import com.jetbrains.youtrackdb.internal.core.query.Result;
import com.jetbrains.youtrackdb.internal.core.sql.executor.AbstractExecutionStep;
import com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan;
import com.jetbrains.youtrackdb.internal.core.sql.executor.SelectExecutionPlan;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.MatchFirstStep;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.MatchPrefetchStep;
import com.jetbrains.youtrackdb.internal.core.sql.executor.resultset.ExecutionStream;
import com.jetbrains.youtrackdb.internal.core.sql.executor.resultset.FilterExecutionStream;
import com.jetbrains.youtrackdb.internal.core.sql.executor.resultset.OnCloseExecutionStream;
import com.jetbrains.youtrackdb.internal.core.sql.parser.LocalResultSet;
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransaction.TXSTATUS;
import com.jetbrains.youtrackdb.internal.core.util.CloseableIteratorWithCallback;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordedMethod;
import jdk.jfr.consumer.RecordingFile;
import org.apache.tinkerpop.gremlin.process.remote.RemoteConnection;
import org.apache.tinkerpop.gremlin.process.traversal.P;
import org.apache.tinkerpop.gremlin.process.traversal.Pop;
import org.apache.tinkerpop.gremlin.process.traversal.Step;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.TraversalStrategies;
import org.apache.tinkerpop.gremlin.process.traversal.Traverser;
import org.apache.tinkerpop.gremlin.process.traversal.TraverserGenerator;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.DefaultGraphTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversalSource;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__;
import org.apache.tinkerpop.gremlin.process.traversal.step.TraversalParent;
import org.apache.tinkerpop.gremlin.process.traversal.step.branch.OptionalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.HasStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.TraversalFilterStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.CoalesceStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.CountGlobalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.GraphStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.NoOpBarrierStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.PropertiesStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.PropertyValueStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.VertexStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.util.AbstractStep;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.decoration.SubgraphStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.traverser.TraverserRequirement;
import org.apache.tinkerpop.gremlin.process.traversal.util.DefaultTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.util.DefaultTraversal.ChildAdmission;
import org.apache.tinkerpop.gremlin.process.traversal.util.DefaultTraversal.PartialAccess;
import org.apache.tinkerpop.gremlin.process.traversal.util.DefaultTraversalStrategies;
import org.apache.tinkerpop.gremlin.process.traversal.util.FastNoSuchElementException;
import org.apache.tinkerpop.gremlin.structure.Edge;
import org.apache.tinkerpop.gremlin.structure.Element;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.structure.Transaction;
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
  public void generatedResetReadsLiveOverridesBeforeEffectsAndOwnsCallbacks() throws Exception {
    var full = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED;
    var partial = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_PARTIAL_ENABLED;
    var settings = YTDBStrategyUtil.resolveYtdbSession(graph.traversal().V().asAdmin())
        .getStorage().getContextConfiguration();
    assertThat(partial.getValueAsBoolean()).isTrue();
    var samples = new ArrayList<String>();
    Object fullOn = settingSample(samples, "full", true);
    Object partialOn = settingSample(samples, "partial", true);
    var previousFull = settings.setValue(full, fullOn);
    var previousPartial = settings.setValue(partial, partialOn);
    try (var query = graph.traversal().V().hasLabel("MixedStart")) {
      var root = query.asAdmin();
      var start = spy(root.getStartStep());
      root.removeStep(0);
      root.addStep(0, start);
      var resets = new java.util.concurrent.atomic.AtomicInteger();
      var callbacks = new java.util.concurrent.atomic.AtomicInteger();
      doAnswer(call -> {
        resets.incrementAndGet();
        assertThat(assertThrows(IllegalStateException.class, root::reset))
            .hasMessageContaining("already in progress");
        var competingReset =
            new FutureTask<>(() -> assertThrows(IllegalStateException.class, root::reset));
        Thread.ofPlatform().daemon().start(competingReset);
        assertThat(competingReset.get(10, TimeUnit.SECONDS))
            .hasMessageContaining("already in progress");
        callbacks.incrementAndGet();
        return call.callRealMethod();
      }).when(start).reset();

      Runnable refuse = () -> assertThat(assertThrows(IllegalStateException.class, root::reset))
          .hasMessageContaining("both translation switches");
      traceResetCalls("both-overrides", refuse, "key", "key");
      assertThat(samples).containsExactly("full", "partial");
      assertThat(settings.setValue(partial, null)).isSameAs(partialOn);
      samples.clear();
      traceResetCalls("removed-true", refuse, "key", "key", "fallback");
      assertThat(samples).containsExactly("full");
      assertThat(resets.get()).isZero();
      assertThat(callbacks.get()).isZero();

      // Global off must bypass partial even when a live true override is present.
      settings.setValue(full, settingSample(samples, "full", false));
      settings.setValue(partial, partialOn);
      samples.clear();
      traceResetCalls("global-off", root::reset, "key", "steps");
      assertThat(samples).containsExactly("full");
      assertThat(resets.get()).isEqualTo(1);
      assertThat(callbacks.get()).isEqualTo(1);

      settings.setValue(full, fullOn);
      var partialOff = settingSample(samples, "partial", false);
      settings.setValue(partial, partialOff);
      samples.clear();
      traceResetCalls("partial-off", root::reset, "key", "key", "steps");
      assertThat(samples).containsExactly("full", "partial");
      assertThat(resets.get()).isEqualTo(2);
      assertThat(callbacks.get()).isEqualTo(2);

      assertThat(settings.setValue(partial, null)).isSameAs(partialOff);
      samples.clear();
      traceResetCalls("removed-false", refuse, "key", "key", "fallback");
      assertThat(samples).containsExactly("full");
      assertThat(resets.get()).isEqualTo(2);
      assertThat(callbacks.get()).isEqualTo(2);
      System.out.println("Live reset: both-on and true-removal refused at 0 resets/0 callbacks;"
          + " off controls yielded 1 reset/1 callback each, then false-removal had no effects");
    } finally {
      settings.setValue(full, previousFull);
      settings.setValue(partial, previousPartial);
    }
  }

  private static Object settingSample(List<String> samples, String key, boolean value) {
    return new Object() {
      @Override
      public String toString() {
        samples.add(key);
        return Boolean.toString(value);
      }
    };
  }

  /**
   * A partial prefix whose MATCH plan cannot be built stays on the native route of the same
   * generated root: the rows match partial-off, no MATCH plan starts, and the refusal is a fixed
   * reason with no failure text. The full-translation decline is not counted a second time.
   * A repeat still reaches the planner, so the refusal was not published as a reusable decline.
   */
  @Test
  public void partialPrefixPlanBuildFailureReportsAFixedReasonAndStaysNative() throws Exception {
    var session = YTDBStrategyUtil.resolveYtdbSession(graph.traversal().V().asAdmin());
    var settings = session.getConfiguration();
    var partial = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_PARTIAL_ENABLED;
    var metrics = GremlinTranslationMetrics.of(session);
    var cache = GremlinPlanCache.instance(session);
    var previous = settings.getValue(partial);
    settings.setValue(partial, false);
    List<String> nativeRows;
    long nativeDeclineDelta;
    long nativeAttemptDelta;
    try {
      long declines = metrics.getDeclines();
      long attempts = metrics.getAttempts();
      long planBuild = metrics.getPartialPrefixPlanBuildRefusals();
      nativeRows = generatedVertexQuery(1).toList();
      nativeDeclineDelta = metrics.getDeclines() - declines;
      nativeAttemptDelta = metrics.getAttempts() - attempts;
      assertThat(metrics.getPartialPrefixPlanBuildRefusals()).isEqualTo(planBuild);
    } finally {
      settings.setValue(partial, true);
    }
    assertThat(nativeRows).containsExactly("visited", "visited");

    long declines = metrics.getDeclines();
    long attempts = metrics.getAttempts();
    long planBuild = metrics.getPartialPrefixPlanBuildRefusals();
    var failureText = "plan build saw rank=1 name=visited";
    cache.beforeUncachedPlanning = (inputs, context) -> {
      for (var frame : Thread.currentThread().getStackTrace()) {
        if (frame.getClassName().endsWith("PrivatePrefixDiscovery")) {
          throw new IllegalStateException(failureText);
        }
      }
    };
    try {
      var query = generatedVertexQuery(1);
      var rows = tracePlanStarts("partial-plan-build-refusal", 0, true, query::toList);
      assertThat(rows).containsExactlyElementsOf(nativeRows);
      assertThat(query.asAdmin().getStartStep()).isNotInstanceOf(YTDBMatchPlanStep.class);
      var again = tracePlanStarts("partial-plan-build-refusal-again", 0, true,
          () -> generatedVertexQuery(1).toList());
      assertThat(again).containsExactlyElementsOf(nativeRows);
    } finally {
      cache.beforeUncachedPlanning = null;
      settings.setValue(partial, previous);
    }
    assertThat(metrics.getPartialPrefixPlanBuildRefusals()).isEqualTo(planBuild + 2);
    assertThat(metrics.getDeclines() - declines).isEqualTo(nativeDeclineDelta * 2);
    assertThat(metrics.getAttempts() - attempts).isEqualTo(nativeAttemptDelta * 2);
    assertThat(metrics.topDeclinedShapes(256)).noneMatch(
        shape -> shape.shape().contains(failureText) || shape.shape().contains("rank=1"));
    assertThat(GremlinTranslationMetrics.PARTIAL_PREFIX_PLAN_BUILD_REASON)
        .isEqualTo("partial-prefix-plan-build");
  }

  /**
   * Partial-on rows for eligible generated shapes equal the partial-off rows. Partial-off is the
   * native route those shapes take when full translation declines, which is the route without
   * this feature. Each partial run must install a mixed boundary on the same session as the
   * suffix. Two overlapping bindings must keep their own rows.
   */
  @Test
  public void partialShapesMatchNativeRowsOnTheSameSession() throws Exception {
    var force = GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.get();
    GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.remove();
    var partial = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_PARTIAL_ENABLED;
    var session = YTDBStrategyUtil.resolveYtdbSession(graph.traversal().V().asAdmin());
    var settings = session.getConfiguration();
    var previous = settings.getValue(partial);
    try {
      settings.setValue(partial, false);
      var nativeValues = generatedVertexQuery(1).toList();
      var nativeDecoy = generatedVertexQuery(2).toList();
      var nativeEmpty = generatedVertexQuery(99).toList();
      var nativeFiltered = generatedFilteredName(2).toList();
      var nativeCount = generatedOptionalCount(1).toList();
      assertThat(nativeValues).containsExactly("visited", "visited");
      assertThat(nativeDecoy).containsExactly("decoy");
      assertThat(nativeEmpty).isEmpty();
      assertThat(nativeFiltered).isEmpty();

      settings.setValue(partial, true);
      assertPartialMatchesNative("optional-values", generatedVertexQuery(1), nativeValues);
      assertPartialMatchesNative("optional-other-binding", generatedVertexQuery(2), nativeDecoy);
      assertPartialMatchesNative("optional-empty", generatedVertexQuery(99), nativeEmpty);
      assertPartialMatchesNative("optional-suffix-filter", generatedFilteredName(2),
          nativeFiltered);
      assertPartialMatchesNative("optional-count", generatedOptionalCount(1), nativeCount);
      // Warm cache, opposite binding again: a reused plan must not keep the other rank's rows.
      assertPartialMatchesNative("optional-values-warm", generatedVertexQuery(1), nativeValues);

      var ready = new CountDownLatch(2);
      var start = new CountDownLatch(1);
      var rank1 = new AtomicReference<List<String>>();
      var rank2 = new AtomicReference<List<String>>();
      var failure = new AtomicReference<Throwable>();
      var first = Thread.ofPlatform().name("partial-rank-1").start(() -> {
        ready.countDown();
        runBinding(start, failure, () -> rank1.set(generatedVertexQuery(1).toList()));
      });
      var second = Thread.ofPlatform().name("partial-rank-2").start(() -> {
        ready.countDown();
        runBinding(start, failure, () -> rank2.set(generatedVertexQuery(2).toList()));
      });
      assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
      start.countDown();
      first.join(30_000);
      second.join(30_000);
      if (failure.get() != null) {
        throw new AssertionError("overlapping bindings", failure.get());
      }
      assertThat(rank1.get()).containsExactlyInAnyOrderElementsOf(nativeValues);
      assertThat(rank2.get()).containsExactlyInAnyOrderElementsOf(nativeDecoy);
    } finally {
      settings.setValue(partial, previous);
      if (force != null) {
        GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.set(force);
      }
    }
  }

  /**
   * User A warms a partial entry whose native suffix reads {@code secret}. A property policy hides
   * {@code secret} from the reader. The reader then runs the same shape, and the users alternate.
   * Each pull hits that entry, opens its prefix on the caller's session, and returns that user's
   * own translator-off rows. The reused plan must not keep A's secret.
   */
  @Test
  public void alternatingUsersHideTheSuffixPropertyAndReuseOnePartialEntry() throws Exception {
    var force = GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.get();
    GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.remove();
    try {
      session.createVertexClass("SecNote").createProperty("secret", PropertyType.STRING);
      session.createEdgeClass("secNoteLink");
      var note = graph.addVertex(T.label, "SecNote", "secret", "visible-secret");
      graph.addVertex(T.label, "SecNoteStart").addEdge("secNoteLink", note);
      graph.tx().commit();
      restrictReader("secNoteSecret", "database.class.SecNote.secret", "secret = '__never__'");
      var adminNative = nativeRows(graph.traversal(), this::suffixSecret);
      try (var readerGraph = new SessionPoolImpl(youTrackDB, databaseName, readerUser,
          readerPassword).asGraph()) {
        readerGraph.tx().readWrite();
        var readerNative = nativeRows(readerGraph.traversal(), this::suffixSecret);
        assertThat(readerNative).as("the reader must not receive the admin secret")
            .isNotEqualTo(adminNative);
        var cache = GremlinPlanCache.instance(session);
        cache.invalidate();
        var hits = cache.getTranslationHits();
        assertPartialUser("admin-cold", graph.traversal(), adminUser, this::suffixSecret,
            adminNative);
        assertThat(cache.getTranslationHits()).isEqualTo(hits);
        assertPartialUser("reader-warm", readerGraph.traversal(), readerUser, this::suffixSecret,
            readerNative);
        assertThat(cache.getTranslationHits()).isGreaterThan(hits);
        var afterReader = cache.getTranslationHits();
        assertPartialUser("admin-again", graph.traversal(), adminUser, this::suffixSecret,
            adminNative);
        assertPartialUser("reader-again", readerGraph.traversal(), readerUser, this::suffixSecret,
            readerNative);
        assertThat(cache.getTranslationHits()).isGreaterThan(afterReader);
      } finally {
        session.activateOnCurrentThread();
      }
    } finally {
      if (force != null) {
        GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.set(force);
      }
    }
  }

  /**
   * Two sources reach one readable target. A class policy hides one source from the reader. The
   * reader must receive that target once, the same rows as translator-off, from a partial prefix
   * opened on the reader session. Walking the hidden source would duplicate the target.
   */
  @Test
  public void hiddenSourceContributesNoExtraTargetOnThePartialPrefix() throws Exception {
    var force = GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.get();
    GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.remove();
    try {
      session.createVertexClass("SecSource").createProperty("hidden", PropertyType.BOOLEAN);
      session.createVertexClass("SecTarget").createProperty("label", PropertyType.STRING);
      session.createEdgeClass("secReach");
      session.createEdgeClass("secExtra");
      var target = graph.addVertex(T.label, "SecTarget", "label", "shared");
      graph.addVertex(T.label, "SecSource").addEdge("secReach", target);
      graph.addVertex(T.label, "SecSource", "hidden", true).addEdge("secReach", target);
      graph.tx().commit();
      restrictReader("secSourceVisibility", "database.class.SecSource", "hidden IS NOT DEFINED");
      var adminNative = nativeRows(graph.traversal(), this::hiddenSource);
      assertThat(adminNative).containsExactly("shared", "shared");
      try (var readerGraph = new SessionPoolImpl(youTrackDB, databaseName, readerUser,
          readerPassword).asGraph()) {
        readerGraph.tx().readWrite();
        var readerNative = nativeRows(readerGraph.traversal(), this::hiddenSource);
        assertThat(readerNative).containsExactly("shared");
        assertPartialUser("admin-sources", graph.traversal(), adminUser, this::hiddenSource,
            adminNative);
        assertPartialUser("reader-sources", readerGraph.traversal(), readerUser, this::hiddenSource,
            readerNative);
      } finally {
        session.activateOnCurrentThread();
      }
    } finally {
      if (force != null) {
        GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.set(force);
      }
    }
  }

  /**
   * The prefix filters on a property the reader cannot read, then the suffix reads a public value.
   * An indexed class and a class without that index must each stay on a partial prefix and match
   * the same user's translator-off rows. The indexed plan has to actually fetch from the index.
   */
  @Test
  public void hiddenPrefixFilterMatchesNativeOnIndexedAndRecordRoutes() throws Exception {
    var force = GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.get();
    GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.remove();
    try {
      var indexed = session.createVertexClass("SecIndexed");
      indexed.createProperty("code", PropertyType.INTEGER).createIndex(INDEX_TYPE.NOTUNIQUE);
      indexed.createProperty("publicName", PropertyType.STRING);
      var scanned = session.createVertexClass("SecScanned");
      scanned.createProperty("code", PropertyType.INTEGER);
      scanned.createProperty("publicName", PropertyType.STRING);
      session.createVertexClass("SecPublished").createProperty("publicName", PropertyType.STRING);
      session.createEdgeClass("secPublish");
      session.createEdgeClass("secTail");
      seedFilterClass("SecIndexed");
      seedFilterClass("SecScanned");
      graph.tx().commit();
      restrictReader("secIndexedCode", "database.class.SecIndexed.code", "code = -1");
      restrictReader("secScannedCode", "database.class.SecScanned.code", "code = -1");
      assertHiddenFilterRoute("SecIndexed", true);
      assertHiddenFilterRoute("SecScanned", false);
    } finally {
      if (force != null) {
        GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.set(force);
      }
    }
  }

  /**
   * A warm partial entry must not remember the reader's old property mask. After the role loses
   * the policy that hides {@code secret}, the next reader pull matches that user's new
   * translator-off rows and still hits the entry warmed by the admin.
   */
  @Test
  public void policyChangeOnAWarmPartialEntryFollowsTheReadersNewRule() throws Exception {
    var force = GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.get();
    GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.remove();
    try {
      session.createVertexClass("SecNote").createProperty("secret", PropertyType.STRING);
      session.createEdgeClass("secNoteLink");
      var note = graph.addVertex(T.label, "SecNote", "secret", "visible-secret");
      graph.addVertex(T.label, "SecNoteStart").addEdge("secNoteLink", note);
      graph.tx().commit();
      restrictReader("secNoteSecretLive", "database.class.SecNote.secret", "secret = '__never__'");
      var adminNative = nativeRows(graph.traversal(), this::suffixSecret);
      var cache = GremlinPlanCache.instance(session);
      cache.invalidate();
      assertPartialUser("admin-warms", graph.traversal(), adminUser, this::suffixSecret,
          adminNative);
      try (var readerGraph = new SessionPoolImpl(youTrackDB, databaseName, readerUser,
          readerPassword).asGraph()) {
        readerGraph.tx().readWrite();
        var hidden = nativeRows(readerGraph.traversal(), this::suffixSecret);
        assertThat(hidden).isNotEqualTo(adminNative);
        var hits = cache.getTranslationHits();
        assertPartialUser("reader-hidden", readerGraph.traversal(), readerUser, this::suffixSecret,
            hidden);
        assertThat(cache.getTranslationHits()).isGreaterThan(hits);
      } finally {
        session.activateOnCurrentThread();
      }
      session.begin();
      var security = session.getSharedContext().getSecurity();
      security.removeSecurityPolicy(session, security.getRole(session, "reader"),
          "database.class.SecNote.secret");
      session.commit();
      try (var readerGraph = new SessionPoolImpl(youTrackDB, databaseName, readerUser,
          readerPassword).asGraph()) {
        readerGraph.tx().readWrite();
        var revealed = nativeRows(readerGraph.traversal(), this::suffixSecret);
        assertThat(revealed).containsExactly("visible-secret");
        var hits = cache.getTranslationHits();
        assertPartialUser("reader-after-policy", readerGraph.traversal(), readerUser,
            this::suffixSecret, revealed);
        assertThat(cache.getTranslationHits()).isGreaterThan(hits);
      } finally {
        session.activateOnCurrentThread();
      }
    } finally {
      if (force != null) {
        GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.set(force);
      }
    }
  }

  private void seedFilterClass(String label) {
    var shown = graph.addVertex(T.label, label, "code", 1, "publicName", "shown");
    var other = graph.addVertex(T.label, label, "code", 2, "publicName", "other");
    var published = graph.addVertex(T.label, "SecPublished", "publicName", "shown");
    shown.addEdge("secPublish", published);
    other.addEdge("secPublish", published);
  }

  private void assertHiddenFilterRoute(String label, boolean indexed) throws Exception {
    var adminNative = nativeRows(graph.traversal(), source -> filteredPublic(source, label));
    assertThat(adminNative).containsExactly("shown");
    try (var readerGraph = new SessionPoolImpl(youTrackDB, databaseName, readerUser,
        readerPassword).asGraph()) {
      readerGraph.tx().readWrite();
      var readerNative = nativeRows(readerGraph.traversal(),
          source -> filteredPublic(source, label));
      var adminPlan = assertPartialUser(label + "-admin", graph.traversal(), adminUser,
          source -> filteredPublic(source, label), adminNative);
      var readerPlan = assertPartialUser(label + "-reader", readerGraph.traversal(), readerUser,
          source -> filteredPublic(source, label), readerNative);
      var needle = "FETCH FROM INDEX";
      if (indexed) {
        assertThat(adminPlan).as(label).contains(needle);
        assertThat(readerPlan).as(label).contains(needle);
      } else {
        assertThat(adminPlan).as(label).doesNotContain(needle);
        assertThat(readerPlan).as(label).doesNotContain(needle);
      }
    } finally {
      session.activateOnCurrentThread();
    }
  }

  private void restrictReader(String policyName, String resource, String readRule) {
    session.begin();
    var security = session.getSharedContext().getSecurity();
    var policy = security.createSecurityPolicy(session, policyName);
    policy.setActive(true);
    policy.setReadRule(readRule);
    security.saveSecurityPolicy(session, policy);
    security.setSecurityPolicy(session, security.getRole(session, "reader"), resource, policy);
    session.commit();
  }

  private GraphTraversal<Vertex, String> suffixSecret(GraphTraversalSource source) {
    return source.V().hasLabel("SecNoteStart").out("secNoteLink")
        .optional(__.out("secNoteVisit")).values("secret");
  }

  private GraphTraversal<Vertex, String> hiddenSource(GraphTraversalSource source) {
    return source.V().hasLabel("SecSource").out("secReach")
        .optional(__.out("secExtra")).values("label");
  }

  private GraphTraversal<Vertex, String> filteredPublic(GraphTraversalSource source, String label) {
    return source.V().hasLabel(label).has("code", 1).out("secPublish")
        .optional(__.out("secTail")).values("publicName");
  }

  private <T> List<T> nativeRows(GraphTraversalSource source,
      Function<GraphTraversalSource, GraphTraversal<?, T>> query) {
    return query.apply(source.withoutStrategies(GremlinToMatchStrategy.class)).toList();
  }

  /** Installs the partial prefix, checks the caller's session, pulls, and returns the plan text. */
  private <T> String assertPartialUser(String shape, GraphTraversalSource source, String user,
      Function<GraphTraversalSource, GraphTraversal<?, T>> query, List<T> nativeRows) {
    var traversal = query.apply(source);
    var root = traversal.asAdmin();
    root.applyStrategies();
    assertThat(root.getStartStep()).as(shape).isInstanceOf(YTDBMatchPlanStep.class);
    var boundary = (YTDBMatchPlanStep<?, ?>) root.getStartStep();
    assertThat(boundary.isMixedBoundary()).as(shape).isTrue();
    var caller = YTDBStrategyUtil.resolveYtdbSession(root);
    assertThat(boundary.getPlan().getContext().getDatabaseSession()).as(shape).isSameAs(caller);
    assertThat(caller.getCurrentUser().getName(caller)).as(shape).isEqualTo(user);
    var plan = boundary.getPlan().prettyPrint(0, 2);
    assertThat(traversal.toList()).as(shape).containsExactlyInAnyOrderElementsOf(nativeRows);
    assertThat(root.getStartStep()).as(shape).isSameAs(boundary);
    return plan;
  }

  private static void runBinding(CountDownLatch start, AtomicReference<Throwable> failure,
      Runnable query) {
    try {
      if (!start.await(10, TimeUnit.SECONDS)) {
        throw new IllegalStateException("binding did not start");
      }
      query.run();
    } catch (Throwable thrown) {
      failure.compareAndSet(null, thrown);
    }
  }

  private <T> void assertPartialMatchesNative(String shape, GraphTraversal<?, T> query,
      List<T> nativeRows) {
    var root = query.asAdmin();
    root.applyStrategies();
    assertThat(root.getStartStep()).as(shape).isInstanceOf(YTDBMatchPlanStep.class);
    var boundary = (YTDBMatchPlanStep<?, ?>) root.getStartStep();
    assertThat(boundary.isMixedBoundary()).as(shape).isTrue();
    assertThat(boundary.getPlan().getContext().getDatabaseSession()).as(shape)
        .isSameAs(YTDBStrategyUtil.resolveYtdbSession(root));
    assertThat(query.toList()).as(shape).containsExactlyInAnyOrderElementsOf(nativeRows);
  }

  @Test
  public void generatedLocalRootRunsActualMixedMatchOnColdWarmAndReenabledRoutes()
      throws Exception {
    var fullFlag = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED;
    var partialFlag = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_PARTIAL_ENABLED;
    var force = GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.get();
    GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.remove();
    var cold = generatedVertexQuery(1);
    var session = YTDBStrategyUtil.resolveYtdbSession(cold.asAdmin());
    var settings = session.getConfiguration();
    try {
      assertThat(settings.getValueAsBoolean(fullFlag)).isTrue();
      assertThat(settings.getValueAsBoolean(partialFlag)).isTrue();
      var coldObservation = runGeneratedMixed(cold, session, false, 1, "visited", "visited");
      graph.tx().commit();

      var warm = generatedVertexQuery(2);
      var warmSession = YTDBStrategyUtil.resolveYtdbSession(warm.asAdmin());
      var warmObservation = runGeneratedMixed(warm, warmSession, true, 2, "decoy");
      assertThat(warmObservation.startWitness).isNotSameAs(coldObservation.startWitness);
      assertThat(warmObservation.boundary).isNotSameAs(coldObservation.boundary);
      var cache = GremlinPlanCache.instance(warmSession);
      graph.tx().commit();

      var previousPartial = settings.setValue(partialFlag, false);
      try {
        long hits = cache.getTranslationHits();
        assertGeneratedNativeCanReset("retained-partial-off", true);
        assertThat(cache.getTranslationHits()).isEqualTo(hits + 1);
      } finally {
        settings.setValue(partialFlag, previousPartial);
      }
      var previousFull = settings.setValue(fullFlag, false);
      try {
        assertGeneratedNativeCanReset("global-off", false);
      } finally {
        settings.setValue(fullFlag, previousFull);
      }
      assertResetRefusesBeforeEffectsAfterRemovingTrueOverride(settings, partialFlag);
      var reenabled = generatedVertexQuery(1);
      runGeneratedMixed(reenabled, YTDBStrategyUtil.resolveYtdbSession(reenabled.asAdmin()),
          true, 1, "visited", "visited");
    } finally {
      if (force != null) {
        GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.set(force);
      }
    }
  }

  @Test
  public void generatedOptionalMatchesPartialOffFailureAndReleasesRouteResources()
      throws Exception {
    var force = GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.get();
    GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.remove();
    try (var success = generatedVertexQuery(1)) {
      var session = YTDBStrategyUtil.resolveYtdbSession(success.asAdmin());
      var settings = session.getConfiguration();
      var partial = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_PARTIAL_ENABLED;
      var previous = settings.setValue(partial, false);
      var failure = new IllegalStateException("first suffix property read");
      try (var nativeFailure = generatedVertexQuery(1);
          var mixedFailure = generatedVertexQuery(1)) {
        assertThat(settings.getValueAsBoolean(
            GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED)).isTrue();
        runPairedOptional(success, session, "paired-native-success", null, false);
        runPairedOptional(nativeFailure, session, "paired-native-failure", failure, false);
        settings.setValue(partial, true);
        runPairedOptional(mixedFailure, session, "paired-mixed-failure", failure, true);
      } finally {
        settings.setValue(partial, previous);
      }
    } finally {
      GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.set(force);
    }
  }

  private void runPairedOptional(GraphTraversal<?, String> query, DatabaseSessionEmbedded session,
      String phase, IllegalStateException failure, boolean mixed) throws Exception {
    var root = query.asAdmin();
    assertThat(YTDBStrategyUtil.resolveYtdbSession(root)).isSameAs(session);
    var transaction = session.getActiveTransaction();
    var installed = new AtomicReference<SelectExecutionPlan>();
    var witnessRef = new AtomicReference<StartWitness>();
    try (var installer = mockStatic(MixedMatchInstallation.class, call -> {
      if (call.getMethod().getName().equals("install")) {
        assertThat(mixed).isTrue();
        assertThat(call.getArgument(0, Traversal.Admin.class)).isSameAs(root);
        var plan = (SelectExecutionPlan) call.getArgument(1,
            PrivateCandidatePreparation.Prepared.class).plan();
        assertThat(installed.getAndSet(plan)).isNull();
        assertThat(plan.getContext().getDatabaseSession()).isSameAs(session);
        var witness = new StartWitness(plan.getContext());
        witnessRef.set(witness);
        plan.chain(witness);
      }
      return call.callRealMethod();
    })) {
      tracePreparation(phase, root::applyStrategies);
    }
    var start = root.getStartStep();
    var witness = witnessRef.get();
    if (mixed) {
      assertThat(root.getEndStep()).isInstanceOf(MixedQueryOwnerStep.class);
      assertThat(((YTDBMatchPlanStep<?, ?>) start).getPlan()).isSameAs(installed.get()).isNotNull();
      assertPropertyResetResources(witness, 0, 0);
    } else {
      assertThat(start).isInstanceOf(YTDBGraphStep.class);
    }

    var cursor = new AtomicReference<LocalResultSet>();
    var reads = new int[1];
    var tx = (YTDBTransaction) graph.tx();
    tx.onReadWrite(current -> {
      var stack = StackWalker.getInstance().walk(frames -> frames
          .map(frame -> frame.getClassName() + "#" + frame.getMethodName()).toList());
      if (!stack.contains(PropertiesStep.class.getName() + "#flatMap")
          || !stack.contains(YTDBElementImpl.class.getName() + "#readProperties")) {
        Transaction.READ_WRITE_BEHAVIOR.AUTO.accept(current);
        return;
      }
      assertThat(current).isSameAs(tx);
      assertThat(tx.isOpen()).isTrue();
      assertThat(tx.getDatabaseSession()).isSameAs(session);
      assertThat(session.getActiveTransaction()).isSameAs(transaction);
      if (reads[0]++ == 0 && !mixed) {
        // Locate the live cursor for this exact graph step plan, not a close proxy.
        var live =
            session.getActiveQueries().values().stream().filter(LocalResultSet.class::isInstance)
                .map(LocalResultSet.class::cast).toList();
        assertThat(live).hasSize(1);
        cursor.set(live.getFirst());
        assertThat(cursor.get().isClosed()).isFalse();
        assertThat(cursor.get().getInternalExecutionPlan())
            .isSameAs(((YTDBGraphStep<?, ?>) start).getLastExecutionPlan());
      }
      if (failure != null) {
        throw failure;
      }
    });
    try {
      tracePairedWindow(phase + "-pull", mixed ? List.of("match", "nested", "nested")
          : List.of("native"),
          !mixed && failure == null ? CloseableIteratorWithCallback.class : null,
          () -> {
            var rows = new ArrayList<String>();
            if (failure == null) {
              query.forEachRemaining(rows::add);
              assertThat(rows).containsExactly("visited", "visited");
            } else {
              assertThat(assertThrows(IllegalStateException.class, () -> rows.add(query.next())))
                  .isSameAs(failure);
              assertThat(rows).isEmpty();
            }
          });
    } finally {
      tx.onReadWrite(Transaction.READ_WRITE_BEHAVIOR.AUTO);
    }
    assertThat(reads[0]).isEqualTo(failure == null ? 2 : 1);
    if (mixed) {
      assertPropertyResetResources(witness, 1, 1);
    } else {
      assertThat(cursor.get().isClosed()).isEqualTo(failure == null);
      var stream = LocalResultSet.class.getDeclaredField("stream");
      stream.setAccessible(true);
      assertThat(stream.get(cursor.get())).isExactlyInstanceOf(FilterExecutionStream.class);
    }
    tracePairedWindow(phase + "-close", List.of(),
        !mixed && failure != null ? GraphStep.class : null, root::close);
    if (mixed) {
      assertPropertyResetResources(witness, 1, 1);
    }
    assertThat(mixed || cursor.get().isClosed()).isTrue();
    assertThat(session.getActiveTransaction()).isSameAs(transaction);
  }

  private static void tracePairedWindow(String phase, List<String> starts,
      Class<?> cursorCloseCaller, AutoCloseable run) throws Exception {
    var directory = System.getProperty("youtrackdb.test.matchOpenTraceDir");
    if (directory == null) {
      run.close();
      return;
    }
    var file = Files.createTempFile(Path.of(directory), phase + "-", ".jfr");
    try (var recording = new Recording()) {
      recording.enable("jdk.MethodTrace").withStackTrace().withThreshold(Duration.ZERO)
          .with("filter", SelectExecutionPlan.class.getName() + "::start;" + Stream.of(
              SelectExecutionPlan.class, LocalResultSet.class, FilterExecutionStream.class)
              .map(type -> type.getName() + "::close")
              .collect(java.util.stream.Collectors.joining(";")));
      recording.start();
      run.close();
      recording.stop();
      recording.dump(file);
    }
    var opens = new ArrayList<String>();
    var closes = new ArrayList<String>();
    for (var event : RecordingFile.readAllEvents(file).stream()
        .sorted(java.util.Comparator.comparing(jdk.jfr.consumer.RecordedEvent::getStartTime))
        .toList()) {
      assertThat(event.getThread().getJavaThreadId()).isEqualTo(Thread.currentThread().threadId());
      var frames = event.getStackTrace().getFrames();
      RecordedMethod method = event.getValue("method");
      if (isMethod(method, SelectExecutionPlan.class, "start")) {
        opens.add(isBoundaryCaller(frames, 0) ? "match"
            : isFrame(frames, 0, LocalResultSet.class, "start") && hasNativeGraphCaller(frames)
                ? "native"
                : (isFrame(frames, 0, MatchFirstStep.class, "internalStart")
                    || isFrame(frames, 0, MatchPrefetchStep.class, "internalStart"))
                    && hasEnclosingMatchStart(frames) ? "nested" : "unknown");
      } else if (isMethod(method, LocalResultSet.class, "close")) {
        // Exhaustion closes the iterator from hasNext. Explicit cleanup closes the graph step.
        closes.add(cursorCloseCaller != null && frames.stream().anyMatch(frame -> isMethod(
            frame.getMethod(), cursorCloseCaller,
            cursorCloseCaller == GraphStep.class ? "close" : "hasNext"))
                ? "cursor" : "unattributed cursor");
      } else if (isFrame(frames, 0, LocalResultSet.class, "close")) {
        closes.add(method.getType().getName());
      }
    }
    System.out.printf("Paired %s: %s %s trace=%s%n", phase, opens, closes, file.getFileName());
    assertThat(opens).as(phase).containsExactlyInAnyOrderElementsOf(starts);
    assertThat(closes).as(phase).containsExactlyElementsOf(cursorCloseCaller != null
        ? List.of("cursor", FilterExecutionStream.class.getName(),
            SelectExecutionPlan.class.getName())
        : List.of());
  }

  @Test
  public void generatedStrippedOptionalRunsSafeMixedAndChecksExactDeclaration() throws Exception {
    compareStripped("safe", T.label.getAccessor(), "MixedStart", true, "visited", "visited");
  }

  private void compareStripped(String probe, String key, String value, boolean checkDeclaration,
      String... expectedNative) throws Exception {
    var fullFlag = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED;
    var partialFlag = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_PARTIAL_ENABLED;
    var force = GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.get();
    GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.remove();
    try (var nativeRoot = strippedFilterRoot(key, value); var ordinary = strippedFilterRoot(key,
        value)) {
      var settings = YTDBStrategyUtil.resolveYtdbSession(nativeRoot).getConfiguration();
      assertThat(settings.getValueAsBoolean(fullFlag)).isTrue();
      assertThat(settings.getValueAsBoolean(partialFlag)).isTrue();
      List<String> nativeRows;
      var previous = settings.setValue(partialFlag, false);
      try (var installer = mockStatic(MixedMatchInstallation.class, CALLS_REAL_METHODS)) {
        tracePreparation(probe + "-off", nativeRoot::applyStrategies);
        assertThat(nativeRoot.getStartStep()).isExactlyInstanceOf(GraphStep.class);
        strippedRawFilter(nativeRoot.getSteps(), key, value);
        assertThat(nativeRoot.getSteps()).noneMatch(AbstractMatchPlanStep.class::isInstance)
            .noneMatch(MixedQueryOwnerStep.class::isInstance);
        // Stock GraphStep browses directly. No SQL start or release is inferred from this pull.
        nativeRows = tracePlanStarts(probe + "-off-pull", 0, false, nativeRoot::toList);
        installer.verify(() -> MixedMatchInstallation.install(any(), any()), never());
      } finally {
        settings.setValue(partialFlag, previous);
      }
      assertThat(nativeRows).containsExactlyInAnyOrder(expectedNative);
      var mixed = runStrippedMixed(ordinary, probe + "-ordinary", key, value, -1);
      System.out.printf("Stripped comparison %s: off=%s ordinary=%s cut=%d%n",
          probe, nativeRows, mixed.rows(), mixed.cut());
      assertThat(mixed.rows()).as("%s ordinary mixed versus stripped native", probe)
          .containsExactlyInAnyOrderElementsOf(nativeRows);
      if (checkDeclaration) {
        try (var fresh = strippedFilterRoot(key, value); var exact = fresh.clone()) {
          assertThat(runStrippedMixed(exact, probe + "-exact", key, value, mixed.cut()).rows())
              .containsExactlyInAnyOrderElementsOf(nativeRows);
        }
      }
    } finally {
      if (force != null) {
        GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.set(force);
      }
    }
  }

  private Traversal.Admin<Vertex, String> strippedFilterRoot(String key, String value) {
    var root = graph.traversal().withoutStrategies(YTDBGraphStepStrategy.class).V()
        .hasLabel("MixedStart").has("rank", 1);
    if (!key.equals(T.label.getAccessor())) {
      root.has(key, value);
    }
    return root.out("mixedLink").optional(__.out("mixedVisit")).<String>values("name").asAdmin();
  }

  private static Step<?, ?> strippedRawFilter(List<Step> steps, String key, String value) {
    return steps.stream().filter(step -> step.getClass() == HasStep.class)
        .filter(step -> ((HasStep<?>) step).getHasContainers().stream().anyMatch(
            filter -> filter.getKey().equals(key) && filter.getPredicate().equals(P.eq(value))))
        .findFirst().orElseThrow(() -> new AssertionError("Missing raw HasStep for " + key));
  }

  private record StrippedRun(List<String> rows, int cut) {
  }

  private StrippedRun runStrippedMixed(Traversal.Admin<Vertex, String> root, String route,
      String key, String value, int declaredCut) throws Exception {
    var suffix = optionalStep(root);
    var session = YTDBStrategyUtil.resolveYtdbSession(root);
    var transaction = session.getActiveTransaction();
    var metrics = GremlinTranslationMetrics.of(session);
    long declines = metrics.getDeclines();
    var selected = new TestSelection(root, OptionalStep.class,
        declaredCut < 0 ? Route.COLD : Route.DECLARED);
    var plan = new AtomicReference<SelectExecutionPlan>();
    var cut = new int[1];
    assertThat(root.getStrategies().getStrategy(GremlinToMatchStrategy.class))
        .containsSame(GremlinToMatchStrategy.instance());
    if (declaredCut >= 0) {
      atDeclaredSlot(root, prepared -> {
        try (var exact = exactSubgraph(prepared, declaredCut)) {
          assertThat(exact.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
          assertThat(MixedMatchInstallation.install(prepared, exact))
              .isEqualTo(MixedMatchInstallation.Result.INSTALLED);
        }
      });
    }
    var work = new ArrayList<GremlinTranslationMetrics.Work>();
    try (var installer = mockStatic(MixedMatchInstallation.class, call -> {
      if (!call.getMethod().getName().equals("install")) {
        return call.callRealMethod();
      }
      assertThat(call.getArgument(0, Traversal.Admin.class)).isSameAs(root);
      assertThat(plan.get()).isNull();
      var candidate = call.getArgument(1, PrivateCandidatePreparation.Prepared.class);
      assertThat(candidate.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
      assertThat(candidate.cacheHit()).isFalse();
      var steps = root.getSteps();
      cut[0] = candidate.extent();
      assertThat(root.getStartStep()).isExactlyInstanceOf(GraphStep.class);
      assertThat(steps.get(cut[0])).isSameAs(suffix);
      assertThat(cut[0]).isEqualTo(hopCut(root));
      var prefix = steps.subList(0, cut[0]);
      var filter = strippedRawFilter(prefix, key, value);
      if (declaredCut < 0) {
        // The real full provider rejects the first unadmitted step before partial continuation.
        assertThat(metrics.getDeclines()).isEqualTo(declines + 1);
        assertThat(prefix).allMatch(RootStepAdmission::admits);
        assertThat(RootStepAdmission.admits(suffix)).isFalse();
      } else {
        assertThat(cut[0]).isEqualTo(declaredCut);
      }
      plan.set((SelectExecutionPlan) candidate.plan());
      assertThat(plan.get().getContext().getDatabaseSession()).isSameAs(session);
      selected.startWitness = new StartWitness(plan.get().getContext());
      selected.startWitness.afterOpen =
          () -> assertThat(session.getActiveTransaction()).isSameAs(transaction);
      plan.get().chain(selected.startWitness);
      var result = call.callRealMethod();
      assertThat(result).isEqualTo(MixedMatchInstallation.Result.INSTALLED);
      assertThat(candidate.plan()).isNull();
      assertThat(root.getSteps()).noneMatch(step -> step == filter);
      return result;
    })) {
      try (var observation = GremlinTranslationMetrics.observeWork(work::add)) {
        tracePreparation(route, root::applyStrategies);
      }
      assertThat(root.getStartStep()).as("%s must install a mixed boundary", route)
          .isExactlyInstanceOf(YTDBMatchPlanStep.class);
      selected.boundary = (YTDBMatchPlanStep<?, ?>) root.getStartStep();
      assertThat(selected.boundary.getPlan()).isSameAs(plan.get());
      assertThat(selected.boundary.getNextStep()).isSameAs(suffix);
      if (declaredCut < 0) {
        assertThat(work).contains(GremlinTranslationMetrics.Work.LOOKUP,
            GremlinTranslationMetrics.Work.BUILD, GremlinTranslationMetrics.Work.INSTALL);
      } else {
        assertThat(work).doesNotContain(GremlinTranslationMetrics.Work.LOOKUP);
      }
      assertPropertyResetResources(selected.startWitness, 0, 0);
      trace(root, selected);
      var rows = tracePlanStarts(route + "-pull", 1, false, root::toList);
      assertPropertyResetResources(selected.startWitness, 1, 1);
      assertThat(selected.rows).hasSize(rows.size())
          .allMatch(row -> row.kind() == Vertex.class && row.bulk() == 1);
      System.out.printf("Stripped %s: rows=%s arrivals=%s opens=1 planCloses=1 streamCloses=1%n",
          route, rows, selected.rows);
      return new StrippedRun(rows, cut[0]);
    }
  }

  @Test
  public void stockSubgraphSavedLabelRefusesAnExactCompletedHop() throws Exception {
    seedSubgraph();
    var g = graph.traversal();
    var restricted = g.withStrategies(SubgraphStrategy.build().vertices(__.has("age", 40))
        .create());
    assertThat(g.withoutStrategies(GremlinToMatchStrategy.class).V().hasLabel("X")
        .as("a").out("e").<Vertex>select(Pop.last, "a").toList())
        .extracting(vertex -> vertex.<Integer>value("age")).containsOnly(40).hasSize(3);
    assertThat(restricted.withoutStrategies(GremlinToMatchStrategy.class).V().hasLabel("X")
        .as("a").out("e").select(Pop.last, "a").toList()).isEmpty();
    try (var full = restricted.V().hasLabel("X").as("a").out("e").select(Pop.last, "a")) {
      tracePreparation("subgraph-label-full", full.asAdmin()::applyStrategies);
      assertThat(full.asAdmin().getStartStep()).isInstanceOf(AbstractMatchPlanStep.class);
      assertThat(tracePlanStarts("subgraph-label-full-pull", 1, false, full::toList)).isEmpty();
    }
    try (var exact = restricted.V().hasLabel("X").as("a").out("e").select(Pop.last, "a")
        .asAdmin().clone()) {
      atDeclaredSlot(exact, root -> {
        var steps = root.getSteps();
        int cut = hopCut(root);
        assertThat(steps.get(cut - 2).getLabels()).contains("a");
        assertThat(steps.subList(0, cut)).anyMatch(step -> step instanceof HasStep<?> has
            && has.getHasContainers().stream().anyMatch(h -> h.getKey().equals("age")
                && h.getValue().equals(40)));
        try (var refused = exactSubgraph(root, cut)) {
          assertThat(refused.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.LABEL_SCOPE);
          assertThat(refused.plan()).isNull();
        }
      });
      tracePreparation("subgraph-label-exact", exact::applyStrategies);
      assertThat(tracePlanStarts("subgraph-label-exact-pull", 0, true, exact::toList)).isEmpty();
    }
  }

  @Test
  public void stockSubgraphDecoratedHopRunsColdWarmAndExactWithTheOriginalOptional()
      throws Exception {
    GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.remove();
    var g = graph.traversal();
    var nativeSource = g.withoutStrategies(GremlinToMatchStrategy.class);
    nativeSource.V().property("visible", true).iterate();
    var decoy = nativeSource.V().hasLabel("MixedTarget").has("name", "decoy").toList().getFirst();
    decoy.addEdge("mixedVisit", graph.addVertex(T.label, "MixedTarget", "name", "blocked"));
    graph.tx().commit();
    assertThat(subgraphOptional(nativeSource, 2).toList()).containsExactly("blocked");
    var restricted = g.withStrategies(SubgraphStrategy.build().vertices(__.has("visible", true))
        .create());
    for (var route : Route.values()) {
      int rank = route == Route.WARM ? 2 : 1;
      var expected = subgraphOptional(restricted.withoutStrategies(GremlinToMatchStrategy.class),
          rank).toList();
      assertThat(expected).containsExactly(rank == 1 ? new String[] {"visited", "visited"}
          : new String[] {"decoy"});
      var query = subgraphOptional(restricted, rank).asAdmin();
      try (var root = route == Route.DECLARED ? query.clone() : query) {
        var session = YTDBStrategyUtil.resolveYtdbSession(root);
        var transaction = session.getActiveTransaction();
        var cache = GremlinPlanCache.instance(session);
        long hits = cache.getTranslationHits();
        var execution = new TestSelection(root, OptionalStep.class, route);
        var suffix = optionalStep(root);
        var exactPlan = new AtomicReference<SelectExecutionPlan>();
        if (route == Route.DECLARED) {
          atDeclaredSlot(root, prepared -> {
            try (var candidate = exactSubgraph(prepared, prepared.getSteps().indexOf(suffix))) {
              assertThat(candidate.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
              assertThat(MixedMatchInstallation.install(prepared, candidate))
                  .isEqualTo(MixedMatchInstallation.Result.INSTALLED);
            }
          });
        }
        var work = new ArrayList<GremlinTranslationMetrics.Work>();
        try (var observation = GremlinTranslationMetrics.observeWork(work::add);
            var installer = mockStatic(MixedMatchInstallation.class, call -> {
              if (call.getMethod().getName().equals("install")) {
                assertThat(call.getArgument(0, Traversal.Admin.class)).isSameAs(root);
                var candidate = call.getArgument(1, PrivateCandidatePreparation.Prepared.class);
                assertThat(root.getStartStep()).isExactlyInstanceOf(GraphStep.class);
                int hop = hopCut(root);
                assertSubgraphFilter(root.getSteps().get(hop), "visible", true);
                assertThat(candidate.extent()).isEqualTo(hop + 1);
                assertThat(root.getSteps().get(candidate.extent())).isSameAs(suffix);
                assertThat(candidate.bindings()).containsValues(rank, true);
                assertThat(candidate.cacheHit()).isEqualTo(route == Route.WARM);
                var plan = (SelectExecutionPlan) candidate.plan();
                exactPlan.set(plan);
                assertThat(plan.getContext().getDatabaseSession()).isSameAs(session);
                execution.startWitness = new StartWitness(plan.getContext());
                execution.startWitness.afterOpen =
                    () -> assertThat(session.getActiveTransaction()).isSameAs(transaction);
                plan.chain(execution.startWitness);
                var result = call.callRealMethod();
                assertThat(candidate.plan()).isNull();
                return result;
              }
              return call.callRealMethod();
            })) {
          tracePreparation("subgraph-positive-" + route, root::applyStrategies);
        }
        if (route == Route.WARM) {
          assertThat(work.stream().filter(w -> w == GremlinTranslationMetrics.Work.EXTRACT
              || w == GremlinTranslationMetrics.Work.LOOKUP)).containsExactly(
                  GremlinTranslationMetrics.Work.EXTRACT, GremlinTranslationMetrics.Work.LOOKUP);
          assertThat(work).doesNotContain(GremlinTranslationMetrics.Work.RECOGNISE,
              GremlinTranslationMetrics.Work.BUILD);
        }
        assertThat(cache.getTranslationHits()).isEqualTo(hits + (route == Route.WARM ? 1 : 0));
        execution.boundary = (YTDBMatchPlanStep<?, ?>) root.getStartStep();
        assertThat(execution.boundary.getPlan()).isSameAs(exactPlan.get());
        assertThat(execution.boundary.getNextStep()).isSameAs(suffix);
        assertThat(execution.startWitness.starts).isZero();
        trace(root, execution);
        assertThat(tracePlanStarts("subgraph-positive-pull-" + route, 1, false, root::toList))
            .containsExactlyInAnyOrderElementsOf(expected);
        assertThat(execution.rows).hasSize(expected.size())
            .allMatch(row -> row.kind() == Vertex.class && row.bulk() == 1);
        assertThat(execution.startWitness.starts).isOne();
        assertThat(execution.startWitness.streamCloses).isOne();
        assertThat(execution.startWitness.closes).isOne();
        assertThat(session.getActiveTransaction()).isSameAs(transaction);
      }
    }
  }

  @Test
  public void stockSubgraphRewrittenPropertyVetoesMatchBeforeDeclarationMatching()
      throws Exception {
    GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.remove();
    seedSubgraph();
    var g = graph.traversal();
    var nativeSource = g.withoutStrategies(GremlinToMatchStrategy.class);
    var restricted = g.withStrategies(
        SubgraphStrategy.build().vertexProperties(__.hasValue("kept")).create());

    try (var unrestricted = subgraphPropertyValues(nativeSource);
        var nativeRestricted = subgraphPropertyValues(
            restricted.withoutStrategies(GremlinToMatchStrategy.class))) {
      assertThat(unrestricted.toList()).containsExactlyInAnyOrder("kept", "kept", "hidden");
      var expected = nativeRestricted.toList();
      assertThat(expected).containsExactlyInAnyOrder("kept", "kept");
      // The repeat exercises the real generated route again, not a warm MATCH hit.
      for (var route : List.of("cold", "repeat", "declared")) {
        var generated = subgraphPropertyValues(restricted).asAdmin();
        try (var root = route.equals("declared") ? generated.clone() : generated) {
          if (route.equals("declared")) {
            var originalStart = root.getStartStep();
            atDeclaredSlot(root, prepared -> {
              assertThat(prepared.getStartStep()).isSameAs(originalStart);
              assertRewrittenPropertySafetyVeto(prepared);
            });
          }
          try (var installer =
              mockStatic(MixedMatchInstallation.class, call -> call.callRealMethod())) {
            tracePreparation("subgraph-property-" + route, root::applyStrategies);
            installer.verifyNoInteractions();
          }
          assertThat(QuerySafetyAdmission.stored(root).reason())
              .isEqualTo(QuerySafetyAdmission.Reason.UNKNOWN_BEHAVIOR);
          assertThat(TranslatorEquivalenceSupport.countBoundarySteps(root)).isZero();
          assertThat(tracePlanStarts("subgraph-property-" + route + "-pull", 0, true, root::toList))
              .containsExactlyInAnyOrderElementsOf(expected);
        }
      }
    }
  }

  private static GraphTraversal<Vertex, String> subgraphPropertyValues(
      YTDBGraphTraversalSource source) {
    return source.V().hasLabel("X").has("age", 40).out("e").values("name");
  }

  private static void assertRewrittenPropertySafetyVeto(Traversal.Admin<?, ?> root) {
    int cut = hopCut(root);
    var steps = root.getSteps();
    var suffix = steps.subList(cut, steps.size());
    assertThat(suffix).hasSize(4);
    assertThat(suffix.get(0)).isExactlyInstanceOf(PropertiesStep.class);
    var properties = (PropertiesStep<?>) suffix.get(0);
    assertThat(properties.getReturnType())
        .isEqualTo(org.apache.tinkerpop.gremlin.structure.PropertyType.PROPERTY);
    assertThat(properties.getPropertyKeys()).containsExactly("name");
    assertThat(suffix.get(1)).isExactlyInstanceOf(NoOpBarrierStep.class);
    assertThat(suffix.get(2)).isExactlyInstanceOf(HasStep.class);
    assertThat(((HasStep<?>) suffix.get(2)).getHasContainers()).singleElement()
        .satisfies(filter -> {
          assertThat(filter.getKey()).isEqualTo(T.value.getAccessor());
          assertThat(filter.getPredicate()).isEqualTo(P.eq("kept"));
        });
    assertThat(suffix.get(3)).isExactlyInstanceOf(PropertyValueStep.class);

    var session = YTDBStrategyUtil.resolveYtdbSession(root);
    var inputs = GremlinStepWalker.WalkInputs.capture(root);
    var completions = new TreeSet<Integer>();
    GremlinStepWalker.production().walkObserved(root, inputs, completions::add);
    assertThat(completions).contains(cut);
    var shape = GremlinShapeExtractor.extractPartial(GremlinStepWalker.PRODUCTION_RECOGNISERS,
        GremlinStepWalker.TRANSPARENT_STEPS, root, session, inputs);
    // This is only a declaration attempt. The stock rewrite has no complete extraction key.
    assertThat(shape.complete()).isFalse();
    var declaration =
        new PrivateCandidatePreparation.Declaration(root, shape.key().toString(), cut);

    var cache = GremlinPlanCache.instance(session);
    long hits = cache.getTranslationHits();
    long misses = cache.getTranslationMisses();
    var work = new ArrayList<GremlinTranslationMetrics.Work>();
    // Install the observer after fixture extraction and walking, so it sees only real preparation.
    try (var observation = GremlinTranslationMetrics.observeWork(work::add);
        var refused = new PrivateCandidatePreparation(new PrivatePrefixDiscovery()).prepare(
            root, new PrivateCandidatePreparation.Policy(Set.of()), declaration)) {
      assertThat(refused.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SAFETY_VETO);
      assertThat(refused.plan()).isNull();
      assertThat(refused.cacheHit()).isFalse();
    } catch (Exception failure) {
      throw new AssertionError("Rewritten-property declaration attempt failed", failure);
    }
    assertThat(work).isEmpty();
    assertThat(cache.getTranslationHits()).isEqualTo(hits);
    assertThat(cache.getTranslationMisses()).isEqualTo(misses);
  }

  private static void assertSubgraphFilter(Step<?, ?> step, String key, Object value) {
    assertThat(step).isInstanceOf(HasStep.class);
    assertThat(((HasStep<?>) step).getHasContainers()).anySatisfy(filter -> {
      assertThat(filter.getKey()).isEqualTo(key);
      assertThat(filter.getValue()).isEqualTo(value);
    });
  }

  private void seedSubgraph() {
    var session = YTDBStrategyUtil.resolveYtdbSession(graph.traversal().V().asAdmin());
    session.createVertexClass("X").createProperty("age", PropertyType.INTEGER);
    session.createEdgeClass("e");
    var kept = graph.addVertex(T.label, "X", "age", 20, "name", "kept");
    graph.addVertex(T.label, "X", "age", 40).addEdge("e", kept);
    var second = graph.addVertex(T.label, "X", "age", 40);
    second.addEdge("e", kept);
    second.addEdge("e", graph.addVertex(T.label, "X", "age", 30, "name", "hidden"));
    graph.tx().commit();
  }

  private static GraphTraversal<Vertex, String> subgraphOptional(YTDBGraphTraversalSource source,
      int rank) {
    return source.V().hasLabel("MixedStart").has("rank", rank).out("mixedLink")
        .optional(__.out("mixedVisit")).values("name");
  }

  private static int hopCut(Traversal.Admin<?, ?> root) {
    return root.getSteps().indexOf(root.getSteps().stream().filter(VertexStep.class::isInstance)
        .findFirst().orElseThrow()) + 1;
  }

  private static void atDeclaredSlot(Traversal.Admin<?, ?> root,
      Consumer<Traversal.Admin<?, ?>> callback) {
    // Bind only the private declaration to the real registered slot, not another provider.
    var provider = root.getStrategies().getStrategy(GremlinToMatchStrategy.class).orElseThrow();
    assertThat(provider).isSameAs(GremlinToMatchStrategy.instance());
    PartialAccess.enablePartialPreparation((DefaultTraversal<?, ?>) root, provider, prepared -> {
      assertThat(prepared).isSameAs(root);
      assertThat(prepared.getStartStep()).isExactlyInstanceOf(GraphStep.class);
      callback.accept(prepared);
    });
  }

  private static PrivateCandidatePreparation.Prepared exactSubgraph(Traversal.Admin<?, ?> root,
      int cut) {
    var session = YTDBStrategyUtil.resolveYtdbSession(root);
    var cache = GremlinPlanCache.instance(session);
    long lookups = cache.getTranslationHits() + cache.getTranslationMisses();
    var inputs = GremlinStepWalker.WalkInputs.capture(root);
    var shape = GremlinShapeExtractor.extractPartial(GremlinStepWalker.PRODUCTION_RECOGNISERS,
        GremlinStepWalker.TRANSPARENT_STEPS, root, session, inputs);
    var completions = new java.util.TreeSet<Integer>();
    GremlinStepWalker.production().walkObserved(root, inputs, completions::add);
    assertThat(completions).contains(cut);
    var declaration =
        new PrivateCandidatePreparation.Declaration(root, shape.key().toString(), cut);
    var result = new PrivateCandidatePreparation(new PrivatePrefixDiscovery()).prepare(
        root, new PrivateCandidatePreparation.Policy(Set.of()), declaration);
    assertThat(cache.getTranslationHits() + cache.getTranslationMisses()).isEqualTo(lookups);
    assertThat(shape.complete()).as("Exact prepared shape, disposition %s, safety %s",
        result.reason(), QuerySafetyAdmission.stored(root).reason()).isTrue();
    return result;
  }

  @Test
  public void orderedEarlyDeclineChoosesBothHopsBeforeCoalesceNotTheLaterOptional()
      throws Exception {
    assertLongestGeneratedCut(CoalesceStep.class, "visited", "decoy");
  }

  @Test
  public void orderedLateDeclineChoosesBothHopsBeforeRootAdmittedFilter() throws Exception {
    assertLongestGeneratedCut(TraversalFilterStep.class, "target", "decoy");
  }

  private void assertLongestGeneratedCut(Class<?> suffixType, String first, String second)
      throws Exception {
    var seedSession = YTDBStrategyUtil.resolveYtdbSession(graph.traversal().V().asAdmin());
    seedSession.createEdgeClass("mixedLoop");
    for (var vertex : graph.traversal().V().hasLabel("MixedTarget").toList()) {
      vertex.addEdge("mixedLoop", vertex);
    }
    graph.tx().commit();
    var query = longestQuery(1, suffixType);
    var session = YTDBStrategyUtil.resolveYtdbSession(query.asAdmin());
    var settings = session.getConfiguration();
    var flag = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_PARTIAL_ENABLED;
    var force = GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.get();
    GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.remove();
    try {
      var cold = runGeneratedMixed(query, session, false, 1, suffixType, first, first);
      var warm =
          runGeneratedMixed(longestQuery(2, suffixType), session, true, 2, suffixType, second);
      assertThat(warm.boundary).isNotSameAs(cold.boundary);
      assertThat(warm.startWitness).isNotSameAs(cold.startWitness);
      var cache = GremlinPlanCache.instance(session);
      var raw = settings.setValue(flag, false);
      try (var nativeQuery = longestQuery(1, suffixType)) {
        long hits = cache.getTranslationHits();
        var work = new ArrayList<GremlinTranslationMetrics.Work>();
        try (var observation = GremlinTranslationMetrics.observeWork(work::add)) {
          tracePreparation(suffixType.getSimpleName() + "-off",
              nativeQuery.asAdmin()::applyStrategies);
        }
        assertThat(work).containsExactly(GremlinTranslationMetrics.Work.EXTRACT,
            GremlinTranslationMetrics.Work.LOOKUP);
        assertThat(cache.getTranslationHits()).isEqualTo(hits + 1);
        assertThat(TranslatorEquivalenceSupport.countBoundarySteps(nativeQuery.asAdmin())).isZero();
        assertThat(tracePlanStarts(suffixType.getSimpleName() + "-off-pull", 0, true,
            nativeQuery::toList)).containsExactly(first, first);
      } finally {
        settings.setValue(flag, raw);
      }
      runGeneratedMixed(longestQuery(1, suffixType), session, true, 1, suffixType, first, first);
    } finally {
      if (force != null) {
        GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.set(force);
      }
    }
  }

  private GraphTraversal<Vertex, String> longestQuery(int rank, Class<?> suffixType) {
    var prefix = graph.traversal().V().hasLabel("MixedStart").has("rank", rank)
        .out("mixedLink").out("mixedLoop");
    return (suffixType == CoalesceStep.class
        ? prefix.coalesce(__.out("mixedLoop"), __.out("mixedVisit"))
            .optional(__.out("mixedVisit").hasLabel("MixedTarget"))
        : prefix.filter(__.optional(__.out("mixedVisit")))).values("name");
  }

  @Test
  public void generatedOptionalFirstDisabledMissDoesNotPublishNativeOutcome() throws Exception {
    var query = generatedVertexQuery(1);
    var session = YTDBStrategyUtil.resolveYtdbSession(query.asAdmin());
    var cache = GremlinPlanCache.instance(session);
    var settings = session.getConfiguration();
    var flag = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_PARTIAL_ENABLED;
    var force = GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.get();
    GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.remove();
    try {
      var raw = settings.setValue(flag, false);
      try {
        long misses = cache.getTranslationMisses();
        long hits = cache.getTranslationHits();
        assertGeneratedNativeCanReset("disabled-first-miss", true);
        assertThat(cache.getTranslationMisses()).isEqualTo(misses + 1);
        // The full-translation decline is cached while partial is off. The next call
        // stops on that resident and does not walk the shape again.
        assertGeneratedNativeCanReset("disabled-cached-decline", true);
        assertThat(cache.getTranslationMisses()).isEqualTo(misses + 1);
        assertThat(cache.getTranslationHits()).isEqualTo(hits + 1);
      } finally {
        settings.setValue(flag, raw);
      }
      long misses = cache.getTranslationMisses();
      long hits = cache.getTranslationHits();
      // The stored decline is a hit, then prefix discovery replaces it. It does not
      // count as another shape miss, and it does not keep the traversal native.
      runGeneratedMixed(query, session, false, 1, "visited", "visited");
      assertThat(cache.getTranslationMisses()).isEqualTo(misses);
      assertThat(cache.getTranslationHits()).isEqualTo(hits + 1);
    } finally {
      if (force != null) {
        GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.set(force);
      }
    }
  }

  /**
   * Only a generated root whose last step can host a suffix enters the ordered partial loop.
   * An order/select tail and a start with concrete ids stay on the ordinary strategy loop.
   */
  @Test
  public void needsOrderedPreparationOnlyForPrefixCapableGeneratedTails() {
    GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.remove();
    var prefixCapable = graph.traversal().V().hasLabel("MixedStart").out("mixedLink")
        .values("name").asAdmin();
    var orderTail = graph.traversal().V().hasLabel("MixedStart").order().by("rank").asAdmin();
    var selectTail = graph.traversal().V().hasLabel("MixedStart").as("s").select("s").asAdmin();
    var withIds = graph.traversal().V(graph.traversal().V().hasLabel("MixedStart").next().id())
        .out("mixedLink").values("name").asAdmin();
    assertThat(GremlinToMatchStrategy.needsOrderedPreparation(prefixCapable)).isTrue();
    assertThat(GremlinToMatchStrategy.needsOrderedPreparation(orderTail)).isFalse();
    assertThat(GremlinToMatchStrategy.needsOrderedPreparation(selectTail)).isFalse();
    assertThat(GremlinToMatchStrategy.needsOrderedPreparation(withIds)).isFalse();
  }

  @Test
  public void onlyFreshGeneratedEmbeddedVertexRootsCanTakeOrderedPartialRoute() throws Exception {
    GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.remove();
    var g = graph.traversal();
    var session = YTDBStrategyUtil.resolveYtdbSession(g.V().asAdmin());
    var cache = GremlinPlanCache.instance(session);
    assertThat(session.getConfiguration().getValueAsBoolean(
        GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_PARTIAL_ENABLED)).isTrue();
    assertThat(session.getConfiguration().getValueAsBoolean(
        GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED)).isTrue();
    try (var fresh = generatedVertexQuery(1);
        var child = __.V().hasLabel("MixedStart").has("rank", 1).out("mixedLink")
            .optional(__.out("mixedVisit").hasLabel("MixedTarget")).values("name");
        var parent = g.inject("seed").local(child);
        var clone = fresh.asAdmin().clone();
        var edge = g.E().inV().optional(__.out("mixedVisit")).values("name");
        var noProvider = g.withoutStrategies(GremlinToMatchStrategy.class)
            .V().hasLabel("MixedStart").has("rank", 1).out("mixedLink")
            .optional(__.out("mixedVisit").hasLabel("MixedTarget")).values("name");
        var computer = g.withComputer().V();
        var remoteSource = new YTDBGraphTraversalSource(mock(RemoteConnection.class));
        var remote = remoteSource.V().optional(__.out("mixedVisit"))) {
      assertThat(assertThrows(IllegalStateException.class, fresh.asAdmin()::reset))
          .hasMessageContaining("both translation switches");
      assertThat(child.asAdmin().isRoot()).isFalse();
      var work = new ArrayList<GremlinTranslationMetrics.Work>();
      long hits = cache.getTranslationHits();
      long misses = cache.getTranslationMisses();
      try (var observation = GremlinTranslationMetrics.observeWork(work::add)) {
        // Direct use of the real strategy lacks the ordered callback authority.
        GremlinToMatchStrategy.instance().apply(fresh.asAdmin());
        assertThat(fresh.asAdmin().isLocked()).isFalse();
        assertThat(fresh.asAdmin().getStartStep()).isNotInstanceOf(AbstractMatchPlanStep.class);
        // No Computer job or remote submission is needed to witness reset binding absence.
        computer.asAdmin().reset();
        remote.asAdmin().reset();
        remote.asAdmin().applyStrategies();
        child.asAdmin().reset();
        parent.asAdmin().reset();
        clone.reset();
        edge.asAdmin().reset();
        // The parent's normal strategy pass also prepares its child.
        for (var traversal : List.of(parent.asAdmin(), clone, edge.asAdmin(),
            noProvider.asAdmin())) {
          traversal.applyStrategies();
        }
        for (var traversal : List.of(parent.asAdmin(), child.asAdmin(), clone, edge.asAdmin(),
            noProvider.asAdmin(), remote.asAdmin())) {
          assertThat(traversal.isLocked()).isTrue();
          assertThat(traversal.getStartStep()).isNotInstanceOf(AbstractMatchPlanStep.class);
          assertThat(traversal.getEndStep()).isNotInstanceOf(MixedQueryOwnerStep.class);
        }
      }
      assertThat(work).isEmpty();
      assertThat(cache.getTranslationHits()).isEqualTo(hits);
      assertThat(cache.getTranslationMisses()).isEqualTo(misses);
      assertThat(clone.toList()).containsExactly("visited", "visited");
      runGeneratedMixed(fresh, session, false, 1, "visited", "visited");
    }
  }

  @Test
  public void bothOffResetSkipsPartialReadAndSameRootPreparesAfterEnable() throws Exception {
    GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.remove();
    try (var query = generatedVertexQuery(1)) {
      var session = YTDBStrategyUtil.resolveYtdbSession(query.asAdmin());
      var settings = session.getConfiguration();
      var full = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED;
      var partial = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_PARTIAL_ENABLED;
      var samples = new ArrayList<String>();
      var oldFull = settings.setValue(full, settingSample(samples, "full-off", false));
      var oldPartial = settings.setValue(partial, settingSample(samples, "partial-off", false));
      try {
        // The reset visits both the root and its optional child.
        traceResetCalls("both-off", query.asAdmin()::reset, "key", "steps", "steps");
        assertThat(samples).containsExactly("full-off");
        assertThat(query.asAdmin().isLocked()).isFalse();
      } finally {
        settings.setValue(full, oldFull);
        settings.setValue(partial, oldPartial);
      }
      runGeneratedMixed(query, session, false, 1, "visited", "visited");
    }
  }

  private void assertGeneratedNativeCanReset(String route, boolean lookup) throws Exception {
    var nativeQuery = generatedVertexQuery(1);
    nativeQuery.asAdmin().reset();
    var work = new ArrayList<GremlinTranslationMetrics.Work>();
    try (var observation = GremlinTranslationMetrics.observeWork(work::add)) {
      tracePreparation(route, nativeQuery.asAdmin()::applyStrategies);
      assertThat(tracePlanStarts(route + "-pull", 0, true, nativeQuery::toList))
          .containsExactly("visited", "visited");
      assertThat(TranslatorEquivalenceSupport.countBoundarySteps(nativeQuery.asAdmin())).isZero();
      assertThat(nativeQuery.asAdmin().getEndStep()).isNotInstanceOf(MixedQueryOwnerStep.class);
    }
    if (lookup) {
      assertThat(work).containsExactly(GremlinTranslationMetrics.Work.EXTRACT,
          GremlinTranslationMetrics.Work.LOOKUP);
    } else {
      assertThat(work).isEmpty();
    }
  }

  private void assertResetRefusesBeforeEffectsAfterRemovingTrueOverride(
      com.jetbrains.youtrackdb.internal.core.config.ContextConfiguration settings,
      GlobalConfiguration partialFlag) throws Exception {
    try (var query = graph.traversal().V().hasLabel("MixedStart")) {
      var root = (DefaultTraversal<?, ?>) query.asAdmin();
      var previous = settings.setValue(partialFlag, true);
      try {
        assertThat(settings.setValue(partialFlag, null)).isEqualTo(true);
        root.close();
        assertThat(root.isClosed()).isTrue();
        assertThat(assertThrows(IllegalStateException.class, root::reset))
            .hasMessageContaining("both translation switches");
        assertThat(root.isClosed()).isTrue();
        assertThat(root.isLocked()).isFalse();
      } finally {
        settings.setValue(partialFlag, previous);
      }
    }
  }

  @Test
  public void generatedMixedSuffixPropertyResetPreservesCaughtPullAndReleasesOnEscape()
      throws Exception {
    var force = GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.get();
    GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.remove();
    try (var caught = generatedVertexQuery(1); var escaping = generatedVertexQuery(1);
        var fresh = generatedVertexQuery(1)) {
      var session = YTDBStrategyUtil.resolveYtdbSession(caught.asAdmin());
      var settings = session.getConfiguration();
      assertThat(settings.getValueAsBoolean(
          GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED)).isTrue();
      assertThat(settings.getValueAsBoolean(
          GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_PARTIAL_ENABLED)).isTrue();
      var continued = runGeneratedPropertyReset(caught, session, false);
      var failed = runGeneratedPropertyReset(escaping, session, true);
      var rerun = runGeneratedMixed(fresh, session, true, 1, "visited", "visited");
      assertThat(failed.boundary).isNotSameAs(continued.boundary);
      assertThat(failed.boundary.getPlan()).isNotSameAs(continued.boundary.getPlan());
      for (var earlier : List.of(continued, failed)) {
        assertThat(rerun.boundary).isNotSameAs(earlier.boundary);
        assertThat(rerun.boundary.getPlan()).isNotSameAs(earlier.boundary.getPlan());
        assertPropertyResetResources(earlier.startWitness, 1, 1);
      }
    } finally {
      GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.set(force);
    }
  }

  private TestSelection runGeneratedPropertyReset(GraphTraversal<?, String> query,
      DatabaseSessionEmbedded session, boolean escape) throws Exception {
    var root = query.asAdmin();
    var phase = escape ? "property-reset-escaping" : "property-reset-caught";
    var route = escape ? Route.WARM : Route.COLD;
    var execution = new TestSelection(root, OptionalStep.class, route);
    var installed = new AtomicReference<SelectExecutionPlan>();
    var work = new ArrayList<GremlinTranslationMetrics.Work>();
    try (var observation = GremlinTranslationMetrics.observeWork(work::add)) {
      try (var installer = mockStatic(MixedMatchInstallation.class, call -> {
        if (call.getMethod().getName().equals("install")) {
          assertThat(call.getArgument(0, Traversal.Admin.class)).isSameAs(root);
          var candidate = call.getArgument(1, PrivateCandidatePreparation.Prepared.class);
          assertThat(candidate.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
          assertThat(candidate.cacheHit()).isEqualTo(escape);
          var plan = (SelectExecutionPlan) candidate.plan();
          assertThat(installed.getAndSet(plan)).isNull();
          assertThat(plan.getContext().getDatabaseSession()).isSameAs(session);
          execution.startWitness = new StartWitness(plan.getContext());
          plan.chain(execution.startWitness);
        }
        return call.callRealMethod();
      })) {
        tracePreparation(phase, root::applyStrategies);
      }
      assertThat(work).contains(GremlinTranslationMetrics.Work.EXTRACT,
          GremlinTranslationMetrics.Work.LOOKUP, GremlinTranslationMetrics.Work.INSTALL);
      work.clear();
      assertThat(root.getEndStep()).isInstanceOf(MixedQueryOwnerStep.class);
      assertThat(root.getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
      execution.boundary = (YTDBMatchPlanStep<?, ?>) root.getStartStep();
      assertThat(execution.boundary.isMixedBoundary()).isTrue();
      assertThat(installed.get()).isNotNull().isSameAs(execution.boundary.getPlan());
      var steps = List.copyOf(root.getSteps());
      var arrival = new Row(Vertex.class, targetId, 1);
      var witness = execution.startWitness;
      assertPropertyResetResources(witness, 0, 0);
      trace(root, execution);

      var tx = (YTDBTransaction) graph.tx();
      var transaction = session.getActiveTransaction();
      var thread = Thread.currentThread();
      var rejection = new AtomicReference<IllegalStateException>();
      var reads = new ArrayList<Row>();
      tx.onReadWrite(current -> {
        // The stock values step calls readWrite before readProperties resolves the entity.
        if (!isNativeMixedPropertyRead()) {
          Transaction.READ_WRITE_BEHAVIOR.AUTO.accept(current);
          return;
        }
        assertThat(Thread.currentThread()).isSameAs(thread);
        assertThat(current).isSameAs(tx);
        assertThat(tx.isOpen()).isTrue();
        assertThat(tx.getDatabaseSession()).isSameAs(session);
        assertThat(session.getActiveTransaction()).isSameAs(transaction);
        reads.add(arrival);
        execution.assertTrace(reads.toArray(Row[]::new));
        assertPropertyResetResources(witness, 1, 0);
        if (rejection.get() == null) {
          try {
            traceResetCalls(phase,
                () -> rejection.set(assertThrows(IllegalStateException.class, root::reset)));
          } catch (Exception failure) {
            throw new AssertionError("Could not trace callback reset", failure);
          }
          assertThat(rejection.get()).hasMessageContaining("fresh traversal");
          assertThat(root.getSteps()).zipSatisfy(steps,
              (actual, expected) -> assertThat(actual).isSameAs(expected));
          assertThat(execution.boundary.getPlan()).isSameAs(installed.get());
          assertPropertyResetResources(witness, 1, 0);
          execution.assertTrace(arrival);
          if (escape) {
            throw rejection.get();
          }
        }
      });
      try {
        tracePlanStarts(phase + "-pull", 1, false, () -> {
          if (escape) {
            var primary = assertThrows(IllegalStateException.class, query::next);
            assertThat(primary).isSameAs(rejection.get());
            assertPropertyResetResources(witness, 1, 1);
            execution.assertTrace(arrival);
            root.close();
            assertThrows(NoSuchElementException.class, query::next);
          } else {
            assertThat(query.next()).isEqualTo("visited");
            assertThat(rejection.get()).isNotNull();
            assertThat(query.next()).isEqualTo("visited");
            assertThat(query.hasNext()).isFalse();
          }
          return null;
        });
      } finally {
        tx.onReadWrite(Transaction.READ_WRITE_BEHAVIOR.AUTO);
      }
      assertThat(work).isEmpty();
      assertThat(reads).hasSize(escape ? 1 : 2);
      execution.assertTrace(reads.toArray(Row[]::new));
      assertPropertyResetResources(witness, 1, 1);
      return execution;
    }
  }

  private static boolean isNativeMixedPropertyRead() {
    var stack = StackWalker.getInstance().walk(frames -> frames.toList());
    return stack.stream().anyMatch(frame -> frame.getClassName()
        .equals(YTDBElementImpl.class.getName()) && frame.getMethodName().equals("readProperties"))
        && stack.stream()
            .anyMatch(frame -> frame.getClassName().equals(PropertiesStep.class.getName())
                && frame.getMethodName().equals("flatMap"))
        && stack.stream().anyMatch(frame -> frame.getClassName()
            .equals(MixedQueryOwnerStep.class.getName())
            && frame.getMethodName().equals("processNextStart"));
  }

  private static void assertPropertyResetResources(StartWitness witness, int opens, int releases) {
    assertThat(witness.starts).as("MATCH prefix opens").isEqualTo(opens);
    assertThat(witness.closes).as("plan releases").isEqualTo(releases);
    assertThat(witness.streamCloses).as("stream releases").isEqualTo(releases);
  }

  private TestSelection runGeneratedMixed(GraphTraversal<?, String> query,
      DatabaseSessionEmbedded session, boolean warm, int rank, String... expected)
      throws Exception {
    return runGeneratedMixed(query, session, warm, rank, OptionalStep.class, expected);
  }

  private TestSelection runGeneratedMixed(GraphTraversal<?, String> query,
      DatabaseSessionEmbedded session, boolean warm, int rank, Class<?> suffixType,
      String... expected) throws Exception {
    var root = query.asAdmin();
    var suffix = root.getSteps().stream().filter(step -> step.getClass() == suffixType)
        .findFirst().orElseThrow();
    boolean late = suffixType == TraversalFilterStep.class;
    var transaction = session.getActiveTransaction();
    var thread = Thread.currentThread();
    var execution = new TestSelection(root, suffixType, warm ? Route.WARM : Route.COLD);
    var installed = new AtomicReference<InternalExecutionPlan>();
    var retainedStart = new AtomicReference<Step<?, ?>>();
    assertThat(assertThrows(IllegalStateException.class, root::reset))
        .hasMessageContaining("both translation switches");
    try (var installer = mockStatic(MixedMatchInstallation.class, call -> {
      if (call.getMethod().getName().equals("install")) {
        assertThat(call.getArgument(0, Traversal.Admin.class)).isSameAs(root);
        var candidate = call.getArgument(1, PrivateCandidatePreparation.Prepared.class);
        assertThat(candidate.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
        assertThat(candidate.cacheHit()).isEqualTo(warm);
        assertThat(candidate.bindings()).containsValue(rank);
        var firstRetained = root.getSteps().get(candidate.extent());
        retainedStart.set(firstRetained);
        assertThat(RootStepAdmission.admits(suffix)).isEqualTo(late);
        if (suffixType == OptionalStep.class) {
          assertThat(firstRetained).isSameAs(suffix);
        } else {
          var hops = root.getSteps().subList(0, candidate.extent()).stream()
              .filter(VertexStep.class::isInstance).toList();
          assertThat(hops).hasSize(2);
          assertThat(((VertexStep<?>) hops.getLast()).getEdgeLabels()).containsExactly("mixedLoop");
          assertThat(root.getSteps().get(candidate.extent() - 1)).isSameAs(hops.getLast());
          // LazyBarrierStrategy may preserve its stock bulk buffer immediately after the cut.
          if (firstRetained != suffix) {
            assertThat(firstRetained).isExactlyInstanceOf(NoOpBarrierStep.class);
            assertThat(firstRetained.getNextStep()).isSameAs(suffix);
          }
          assertThat(root.getSteps().subList(candidate.extent(), root.getSteps().size())
              .stream().anyMatch(OptionalStep.class::isInstance)).isEqualTo(!late);
          if (late) {
            assertThat(root.getSteps()).allMatch(RootStepAdmission::admits);
            var child = ((TraversalFilterStep<?>) suffix).getFilterTraversal();
            assertThat(child.getSteps()).anyMatch(OptionalStep.class::isInstance);
          }
        }
        assertThat(execution.startWitness).isNull();
        var plan = (SelectExecutionPlan) candidate.plan();
        installed.set(plan);
        assertThat(plan.getContext().getDatabaseSession()).isSameAs(session);
        execution.startWitness = new StartWitness(plan.getContext());
        execution.startWitness.afterOpen = () -> {
          assertThat(Thread.currentThread()).isSameAs(thread);
          assertThat(session.getActiveTransaction()).isSameAs(transaction);
        };
        plan.chain(execution.startWitness);
        var result = call.callRealMethod();
        assertThat(candidate.plan()).isNull();
        return result;
      }
      return call.callRealMethod();
    })) {
      var work = new ArrayList<GremlinTranslationMetrics.Work>();
      var route = (warm ? "warm" : "cold") + "-" + suffixType.getSimpleName() + "-rank-" + rank;
      try (var observation = GremlinTranslationMetrics.observeWork(work::add)) {
        tracePreparation(route, root::applyStrategies);
      }
      assertThat(java.util.Collections.frequency(work, GremlinTranslationMetrics.Work.EXTRACT))
          .isOne();
      assertThat(java.util.Collections.frequency(work, GremlinTranslationMetrics.Work.LOOKUP))
          .isOne();
      if (warm) {
        assertThat(work).containsExactly(GremlinTranslationMetrics.Work.EXTRACT,
            GremlinTranslationMetrics.Work.LOOKUP, GremlinTranslationMetrics.Work.BIND,
            GremlinTranslationMetrics.Work.RESCAN, GremlinTranslationMetrics.Work.HARVEST,
            GremlinTranslationMetrics.Work.COPY, GremlinTranslationMetrics.Work.INSTALL);
      } else {
        assertThat(java.util.Collections.frequency(work, GremlinTranslationMetrics.Work.RECOGNISE))
            .as("one full walk plus one selected-prefix walk").isEqualTo(2);
        assertThat(java.util.Collections.frequency(work, GremlinTranslationMetrics.Work.BUILD))
            .isOne();
        assertThat(work).contains(GremlinTranslationMetrics.Work.ADMIT,
            GremlinTranslationMetrics.Work.DISPATCH, GremlinTranslationMetrics.Work.RECOGNISE,
            GremlinTranslationMetrics.Work.RESCAN, GremlinTranslationMetrics.Work.BUILD,
            GremlinTranslationMetrics.Work.BIND, GremlinTranslationMetrics.Work.HARVEST,
            GremlinTranslationMetrics.Work.COPY, GremlinTranslationMetrics.Work.INSTALL);
      }
      execution.boundary = (YTDBMatchPlanStep<?, ?>) root.getStartStep();
      assertThat(execution.boundary.getPlan()).isSameAs(installed.get());
      assertThat(execution.boundary.getNextStep()).isSameAs(retainedStart.get());
      assertInstalledResetRefusesWithEitherSwitchOff(root, session, execution.boundary,
          retainedStart.get());
      assertThat(session.getActiveTransaction()).isSameAs(transaction);
      assertThat(execution.startWitness.starts).isZero();
      assertThat(execution.startWitness.closes).isZero();
      trace(root, execution);
      var output = tracePlanStarts(route + "-pull", 1, false, () -> {
        var rows = new ArrayList<String>();
        while (query.hasNext()) {
          rows.add(query.next());
        }
        return rows;
      });
      assertThat(output).containsExactly(expected);
      if (rank == 1) {
        execution.assertTrace(new Row(Vertex.class, targetId, 1),
            new Row(Vertex.class, targetId, 1));
      } else {
        assertThat(execution.rows).hasSize(1);
        assertThat(execution.rows.getFirst().bulk()).isOne();
      }
      root.close();
      assertThat(execution.startWitness.starts).isOne();
      assertThat(execution.startWitness.closes).isOne();
      assertThat(execution.startWitness.streamCloses).isOne();
      assertThat(session.getActiveTransaction()).isSameAs(transaction);
    }
    return execution;
  }

  private static void assertInstalledResetRefusesWithEitherSwitchOff(Traversal.Admin<?, ?> root,
      DatabaseSessionEmbedded session, YTDBMatchPlanStep<?, ?> boundary, Step<?, ?> suffix)
      throws Exception {
    var settings = session.getStorage().getContextConfiguration();
    var full = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED;
    var partial = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_PARTIAL_ENABLED;
    var samples = new ArrayList<String>();
    var owner = root.getEndStep();
    assertThat(owner).isInstanceOf(MixedQueryOwnerStep.class);
    var plan = boundary.getPlan();
    var transaction = session.getActiveTransaction();
    var oldFull = settings.setValue(full, settingSample(samples, "full", true));
    var oldPartial = settings.setValue(partial, settingSample(samples, "partial", false));
    try {
      for (var off : List.of(partial, full)) {
        if (off == full) {
          settings.setValue(full, settingSample(samples, "full", false));
          settings.setValue(partial, settingSample(samples, "partial", true));
        }
        traceResetCalls("installed-" + off.name(),
            () -> assertThat(assertThrows(IllegalStateException.class, root::reset))
                .hasMessageContaining("partially translated traversal cannot be reset"));
        assertThat(samples).isEmpty();
        assertThat(root.getStartStep()).isSameAs(boundary);
        assertThat(boundary.getNextStep()).isSameAs(suffix);
        assertThat(root.getEndStep()).isSameAs(owner);
        assertThat(boundary.getPlan()).isSameAs(plan);
        assertThat(plan.getContext().getDatabaseSession()).isSameAs(session);
        assertThat(session.getActiveTransaction()).isSameAs(transaction);
      }
    } finally {
      settings.setValue(partial, oldPartial);
      settings.setValue(full, oldFull);
    }
  }

  private static void traceResetCalls(String phase, Runnable reset, String... expected)
      throws Exception {
    // Observe the real accessor and callback even when the fallback is a Boolean.
    var directory = System.getProperty("youtrackdb.test.resetTraceDir");
    if (directory == null) {
      reset.run();
      return;
    }
    var file = Files.createTempFile(Path.of(directory), "settings-" + phase + "-", ".jfr");
    var thread = Thread.currentThread().threadId();
    var filter = ContextConfiguration.class.getName() + "::getValueAsBoolean;"
        + GlobalConfiguration.class.getName() + "::getValue;"
        + DefaultTraversal.class.getName() + "::resetSteps";
    try (var recording = new Recording()) {
      recording.enable("jdk.MethodTrace").withStackTrace().withThreshold(Duration.ZERO)
          .with("filter", filter);
      recording.start();
      reset.run();
      recording.stop();
      recording.dump(file);
    }
    var calls = new ArrayList<String>();
    var entries = RecordingFile.readAllEvents(file).stream()
        .filter(event -> event.getEventType().getName().equals("jdk.MethodTrace")
            && event.getThread().getJavaThreadId() == thread)
        .sorted(java.util.Comparator.comparing(jdk.jfr.consumer.RecordedEvent::getStartTime))
        .toList();
    for (var event : entries) {
      var method = event.<RecordedMethod>getValue("method");
      var signature = method.getType().getName() + "#" + method.getName() + method.getDescriptor();
      if (signature.equals(ContextConfiguration.class.getName() + "#getValueAsBoolean"
          + "(Lcom/jetbrains/youtrackdb/api/config/GlobalConfiguration;)Z")) {
        calls.add("key");
      } else if (signature.equals(GlobalConfiguration.class.getName()
          + "#getValue()Ljava/lang/Object;")) {
        // The full conversion witness (asserted by the caller) identifies the first
        // read. This fallback is nested under the second read, not a test getter.
        assertThat(event.getStackTrace().getFrames()).anyMatch(frame -> frame.getMethod().getType()
            .getName().equals(ContextConfiguration.class.getName())
            && frame.getMethod().getName().equals("getValue"));
        calls.add("fallback");
      } else {
        assertThat(signature).isEqualTo(DefaultTraversal.class.getName() + "#resetSteps()V");
        calls.add("steps");
      }
    }
    System.out.printf("Reset settings %s: %s trace=%s%n", phase, calls, file.getFileName());
    assertThat(calls).as(phase).containsExactly(expected);
  }

  static void tracePreparation(String route, Runnable prepare) throws Exception {
    tracePlanStarts(route + "-prepare", 0, false, () -> {
      prepare.run();
      return null;
    });
  }

  /** Opt-in JDK 25 evidence at actual plan entry, with no substitute plan or boundary. */
  static <T> T tracePlanStarts(String phase, int expectedMatch, boolean requireNative,
      Callable<T> run) throws Exception {
    var directory = System.getProperty("youtrackdb.test.matchOpenTraceDir");
    if (directory == null) {
      return run.call();
    }
    try (var recording = new Recording()) {
      recording.enable("jdk.MethodTrace").withStackTrace()
          .with("filter", SelectExecutionPlan.class.getName() + "::start")
          .withThreshold(Duration.ZERO);
      var file = Files.createTempFile(Path.of(directory), phase + "-", ".jfr");
      var thread = Thread.currentThread().threadId();
      recording.start();
      T result;
      try {
        result = run.call();
      } finally {
        recording.stop();
        recording.dump(file);
      }
      int match = 0;
      int nativeStarts = 0;
      int nested = 0;
      var unknown = new ArrayList<String>();
      for (var event : RecordingFile.readAllEvents(file)) {
        if (!event.getEventType().getName().equals("jdk.MethodTrace")) {
          continue;
        }
        var stack = event.getStackTrace();
        var frames = stack == null ? List.<RecordedFrame>of() : stack.getFrames();
        // MethodTrace stores the callee separately. Frame zero is its immediate caller.
        RecordedMethod callee = event.getValue("method");
        if (event.getThread() == null || event.getThread().getJavaThreadId() != thread
            || !isMethod(callee, SelectExecutionPlan.class, "start")) {
          unknown.add(event.toString());
        } else if (isBoundaryCaller(frames, 0)) {
          // On the mixed route this is cross-checked with StartWitness on the installed plan.
          match++;
        } else if (isFrame(frames, 0, LocalResultSet.class, "start")
            && hasNativeGraphCaller(frames)) {
          nativeStarts++;
        } else if ((isFrame(frames, 0, MatchFirstStep.class, "internalStart")
            || isFrame(frames, 0, MatchPrefetchStep.class, "internalStart"))
            && hasEnclosingMatchStart(frames)) {
          // This is a scan subplan within the MATCH open, not another root open.
          nested++;
        } else {
          unknown.add(event.toString());
        }
      }
      System.out.printf("Plan starts (JFR) %s: match=%d native=%d nested=%d unknown=%d trace=%s%n",
          phase, match, nativeStarts, nested, unknown.size(), file.getFileName());
      assertThat(unknown).as("unattributed starts in %s (%s)", phase, file).isEmpty();
      assertThat(match).as("root MATCH starts in %s", phase).isEqualTo(expectedMatch);
      if (expectedMatch == 0) {
        assertThat(nested).as("nested MATCH starts in %s", phase).isZero();
        if (requireNative) {
          assertThat(nativeStarts).as("native SQL positive control in %s", phase).isPositive();
        } else {
          assertThat(nativeStarts).as("SQL starts during %s", phase).isZero();
        }
      }
      return result;
    }
  }

  private static boolean isBoundaryCaller(List<RecordedFrame> frames, int index) {
    return isFrame(frames, index, YTDBMatchPlanStep.class, "startPlanStream")
        && isFrame(frames, index + 1, AbstractMatchPlanStep.class, "openArming");
  }

  private static boolean hasNativeGraphCaller(List<RecordedFrame> frames) {
    for (int i = 1; i + 1 < frames.size(); i++) {
      if (isFrame(frames, i, YTDBGraphQuery.class, "execute")
          && isFrame(frames, i + 1, YTDBGraphStep.class, "elements")) {
        return true;
      }
    }
    return false;
  }

  private static boolean hasEnclosingMatchStart(List<RecordedFrame> frames) {
    for (int i = 1; i + 2 < frames.size(); i++) {
      if (isFrame(frames, i, SelectExecutionPlan.class, "start")
          && isBoundaryCaller(frames, i + 1)) {
        return true;
      }
    }
    return false;
  }

  private static boolean isFrame(List<RecordedFrame> frames, int index, Class<?> type,
      String method) {
    return index < frames.size() && isMethod(frames.get(index).getMethod(), type, method);
  }

  private static boolean isMethod(RecordedMethod actual, Class<?> type, String method) {
    return actual != null && actual.getName().equals(method)
        && actual.getType().getName().equals(type.getName());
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
      assertThat(assertThrows(IllegalStateException.class, query.asAdmin()::reset))
          .hasMessageContaining("fresh traversal");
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
      assertThat(assertThrows(IllegalStateException.class, query.asAdmin()::reset))
          .hasMessageContaining("fresh traversal");
    }
  }

  @Test
  public void adoptedOptionalChildDrainsMatchRowsWithoutBindingClaimsOrSettingsProbes()
      throws Exception {
    var child = __.<Vertex, Vertex>out("mixedVisit").hasLabel("MixedTarget").asAdmin();
    var enable = PartialAccess.class.getDeclaredMethod("enableAdoptablePreparation",
        DefaultTraversal.class);
    enable.setAccessible(true);
    enable.invoke(null, child);
    var binding = DefaultTraversal.class.getDeclaredField("partialPreparation");
    binding.setAccessible(true);
    // Spy only on the idle binding, not the traversal, session or configuration.
    var childBinding = spy(binding.get(child));
    binding.set(child, childBinding);
    var entries = new ArrayList<String>();
    var settings = new ArrayList<String>();
    try (var terminal = mockStatic(PartialAccess.class, CALLS_REAL_METHODS);
        var admission = mockStatic(ChildAdmission.class, invocation -> {
          entries.add(invocation.getMethod().getName());
          return invocation.callRealMethod();
        });
        var util = mockStatic(YTDBStrategyUtil.class, invocation -> {
          var method = invocation.getMethod().getName();
          if (Set.of("translationSettings", "isPolymorphic", "orderIncludesMissingKey",
              "orderByNullsPlacements").contains(method)) {
            settings.add(method);
          }
          return invocation.callRealMethod();
        });
        var gate = mockStatic(GremlinToMatchStrategy.class, CALLS_REAL_METHODS)) {
      var control = PartialAccess.beginTerminalPreparation(child);
      assertThat(control).isNotNull();
      control.release();
      terminal.verify(() -> PartialAccess.beginTerminalPreparation(same(child)));
      assertThat(bindingCalls(childBinding)).contains("enter");

      var prefix = prefix(1);
      entries.clear();
      var query = prefix.optional(child).<String>values("name");
      var root = query.asAdmin();
      var optional = optionalStep(root);
      assertThat(optional.getLocalChildren().getFirst()).isSameAs(child);
      assertThat(entries).contains("reserve");
      assertThat(bindingCalls(childBinding)).contains("reserveChild", "retire");
      assertThat(binding.get(child)).isNull();
      terminal.clearInvocations();
      assertThat(PartialAccess.beginTerminalPreparation(child)).isNull();
      terminal.verify(() -> PartialAccess.beginTerminalPreparation(same(child)));

      var execution = new TestSelection(root, OptionalStep.class, Route.DECLARED);
      execution.bind();
      var rootBinding = spy(binding.get(root));
      binding.set(root, rootBinding);
      root.applyStrategies();
      assertThat(root.getStartStep()).isSameAs(execution.boundary);
      execution.assertRetained(root, OptionalStep.class);
      assertThat(execution.suppressed).anyMatch(suppressed -> suppressed == child);
      assertThat(optional.getLocalChildren().getFirst()).isSameAs(child);
      assertThat(child.getParent()).isSameAs(optional);
      assertThat(settings).contains("translationSettings", "isPolymorphic",
          "orderIncludesMissingKey", "orderByNullsPlacements");
      gate.verify(() -> GremlinToMatchStrategy.resolveSessionIfEnabled(same(root)),
          atLeastOnce());
      assertThat(bindingCalls(rootBinding)).contains("enter");

      trace(root, execution);
      var session = YTDBStrategyUtil.resolveYtdbSession(root);
      var transaction = session.getActiveTransaction();
      assertThat(transaction).isNotNull();
      entries.clear();
      settings.clear();
      terminal.clearInvocations();
      gate.clearInvocations();
      clearInvocations(rootBinding, childBinding);
      // Scalar pulls use the installed owner and route each native child reset normally.
      // Do not count mandatory transfer and transaction checks as preparation claims.
      var rows = new ArrayList<String>();
      while (query.hasNext()) {
        rows.add(query.next());
        assertThat(binding.get(child)).isNull();
      }
      assertThat(rows).containsExactly("visited", "visited");
      execution.assertTrace(new Row(Vertex.class, targetId, 1), new Row(Vertex.class, targetId, 1));
      assertThat(session.getActiveTransaction()).isSameAs(transaction);
      assertThat(entries).isEmpty();
      assertThat(settings).isEmpty();
      terminal.verifyNoInteractions();
      gate.verify(() -> GremlinToMatchStrategy.resolveSessionIfEnabled(any()), never());
      assertThat(bindingCalls(rootBinding)).isEmpty();
      assertThat(bindingCalls(childBinding)).isEmpty();
    }
  }

  private static List<String> bindingCalls(Object binding) {
    return mockingDetails(binding).getInvocations().stream()
        .map(call -> call.getMethod().getName())
        .filter(name -> Set.of("enter", "reserveChild", "retire").contains(name))
        .toList();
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
    PartialAccess.enablePartialPreparation((DefaultTraversal<?, ?>) root);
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
  public void ownerPreservesNativeBarrierBulkAndReleasesThePlanOnExhaustion() {
    for (boolean checkHasNext : List.of(false, true)) {
      var query = graph.traversal().E().<String>values("mark").barrier();
      var execution = ownControlledSuffix(query);
      var owner = execution.owner();
      assertThat(owner.hasNext()).isTrue();
      var result = owner.next();
      assertThat(result.get()).isEqualTo("first");
      assertThat(result.bulk()).isEqualTo(2);
      verify(execution.plan(), never()).close();

      if (checkHasNext) {
        assertThat(owner.hasNext()).isFalse();
      } else {
        assertThrows(NoSuchElementException.class, owner::next);
      }
      verify(execution.plan()).close();
      owner.close();
      assertThat(owner.hasNext()).isFalse();
      verify(execution.plan()).close();
    }
  }

  @Test
  public void ownerCloseRetiresBeforeReentryAndDropsAccessToAReadyNativeResult() {
    var execution = ownControlledSuffix(graph.traversal().E().<String>values("mark"));
    var owner = execution.owner();
    doAnswer(ignored -> {
      owner.close();
      assertThat(owner.hasNext()).isFalse();
      return null;
    }).when(execution.plan()).close();

    assertThat(owner.hasNext()).isTrue();
    owner.clone().close();
    verify(execution.plan(), never()).close();
    owner.close();
    assertThrows(NoSuchElementException.class, owner::next);
    owner.clone().close();
    owner.close();
    verify(execution.plan()).close();
  }

  @Test
  public void ownerKeepsTheNativeSuffixErrorPrimaryAndReleasesEvenWhenCleanupFails() {
    for (boolean sameFailure : List.of(false, true)) {
      var primary = new AssertionError("native suffix");
      var cleanup = sameFailure ? primary : new IllegalArgumentException("plan close");
      var query = graph.traversal().E().<String>values("mark").<String>map(input -> {
        assertThat(input.get()).isEqualTo("first");
        throw primary;
      });
      var execution = ownControlledSuffix(query);
      doThrow(cleanup).when(execution.plan()).close();

      var failure = sameFailure
          ? assertThrows(AssertionError.class, execution.owner()::hasNext)
          : assertThrows(AssertionError.class, execution.owner()::next);
      assertThat(failure).isSameAs(primary);
      assertThat(failure.getSuppressed())
          .containsExactly(sameFailure ? new Throwable[] {} : new Throwable[] {cleanup});
      verify(execution.plan()).close();
      execution.owner().close();
      verify(execution.plan()).close();
    }
  }

  @Test
  public void ownerReportsCleanupOnlyNoSuchElementAsFailureInsteadOfExhaustion() {
    for (boolean checkHasNext : List.of(false, true)) {
      var execution = ownControlledSuffix(graph.traversal().E().<String>values("mark").count());
      var owner = execution.owner();
      var cleanup = new NoSuchElementException("plan close");
      doThrow(cleanup).when(execution.plan()).close();

      assertThat(owner.next().get()).isEqualTo(2L);
      var failure = checkHasNext
          ? assertThrows(IllegalStateException.class, owner::hasNext)
          : assertThrows(IllegalStateException.class, owner::next);
      assertThat(failure.getCause()).isSameAs(cleanup);
      verify(execution.plan()).close();
      owner.close();
      verify(execution.plan()).close();
    }
  }

  @Test
  public void directInstallAndLockedCloneEachPullAndRetireTheirOwnPlan() {
    var root = graph.traversal().E().<String>values("mark").barrier().asAdmin();
    var suffix = root.getEndStep();
    var plan = installControlledSuffix(root);
    var copyPlan = mock(InternalExecutionPlan.class);
    var context = plan.getContext();
    when(copyPlan.getContext()).thenReturn(context);
    var copyRow = mock(Result.class);
    when(copyRow.getProperty("element")).thenReturn(secondEdgeId);
    when(copyPlan.start()).thenReturn(ExecutionStream.singleton(copyRow));
    when(plan.copy(any())).thenReturn(plan, copyPlan);

    assertThat(root.getEndStep()).isSameAs(suffix);
    root.applyStrategies();
    assertThat(root.getEndStep()).isInstanceOf(MixedQueryOwnerStep.class);
    assertThat(root.getEndStep().getPreviousStep()).isSameAs(suffix);

    assertThat(assertThrows(IllegalStateException.class, root::clone))
        .hasMessageContaining("independent mixed boundary");
    var copy = root.clone();
    assertThat(copy.getStartStep()).isNotSameAs(root.getStartStep());
    assertThat(copy.getEndStep()).isNotSameAs(root.getEndStep())
        .isInstanceOf(MixedQueryOwnerStep.class);
    assertThat(copy.next()).isEqualTo("second");
    assertThat(copy.hasNext()).isFalse();
    verify(copyPlan).close();
    verify(plan, never()).start();
    verify(plan, never()).close();

    var result = root.nextTraverser();
    assertThat(result.get()).isEqualTo("first");
    assertThat(result.bulk()).isEqualTo(2);
    assertThat(root.hasNext()).isFalse();
    verify(plan).close();
  }

  @Test
  public void installedScalarReadTransfersTheSameNativeTraverserWithRemainingBulk()
      throws Exception {
    var query = installedBulkQuery();
    var root = query.asAdmin();
    assertThat(query.hasNext()).isTrue();
    var nextEnd = AbstractStep.class.getDeclaredField("nextEnd");
    nextEnd.setAccessible(true);
    var nativeResult =
        (Traverser.Admin<?>) nextEnd.get(root.getEndStep().getPreviousStep());
    assertThat(nativeResult.bulk()).isEqualTo(2L);

    assertThat(query.next()).isEqualTo("target");
    assertThat(query.hasNext()).isTrue();
    var transferred = root.nextTraverser();
    assertThat(transferred).isSameAs(nativeResult);
    assertThat(transferred.bulk()).isEqualTo(1L);
    assertThat(query.hasNext()).isFalse();
    assertThat(transferred.bulk()).isEqualTo(1L);
    assertThat(query.hasNext()).isFalse();
    assertThrows(NoSuchElementException.class, query::next);
  }

  @Test
  public void installedScalarReadTransfersTheSameNativeTraverserAfterRelock()
      throws Exception {
    var query = installedBulkQuery();
    var root = query.asAdmin();
    assertThat(query.hasNext()).isTrue();
    var nextEnd = AbstractStep.class.getDeclaredField("nextEnd");
    nextEnd.setAccessible(true);
    var nativeResult =
        (Traverser.Admin<?>) nextEnd.get(root.getEndStep().getPreviousStep());
    assertThat(nativeResult.bulk()).isEqualTo(2L);

    assertThat(query.next()).isEqualTo("target");
    root.lock();
    var transferred = root.nextTraverser();
    assertThat(transferred).isSameAs(nativeResult);
    assertThat(transferred.bulk()).isEqualTo(1L);
  }

  @Test
  public void installedScalarMultiplicityAndDirectTerminalConsumptionStayDistinct()
      throws Exception {
    var scalar = installedBulkQuery();
    assertThat(scalar.next()).isEqualTo("target");
    assertThat(scalar.next()).isEqualTo("target");
    assertThat(scalar.hasNext()).isFalse();

    var direct = graph.traversal().E().<String>values("mark").barrier();
    installControlledSuffix(direct.asAdmin(), firstEdgeId, firstEdgeId, secondEdgeId);
    direct.asAdmin().applyStrategies();
    assertThat(direct.next()).isEqualTo("first");
    assertThat(direct.hasNext()).isTrue();
    // A direct terminal pulls the next native result, not the scalar remainder of "first".
    assertThat(direct.toList()).containsExactly("second");
    assertThrows(NoSuchElementException.class, direct.asAdmin()::nextTraverser);
  }

  @Test
  public void installedOwnerCloseInvalidatesHeldBulkButNotAnEarlierTransfer() throws Exception {
    for (boolean transferFirst : List.of(false, true)) {
      var query = installedBulkQuery();
      var root = query.asAdmin();
      assertThat(query.next()).isEqualTo("target");
      assertThat(query.hasNext()).isTrue();

      var transferred = transferFirst ? root.nextTraverser() : null;
      // Close the owner, not the traversal, so the ordinary closed flag cannot hide stale bulk.
      MixedQueryOwnerStep.class.cast(root.getEndStep()).close();
      if (transferFirst) {
        assertThat(transferred.get()).isEqualTo("target");
        assertThat(transferred.bulk()).isEqualTo(1L);
      }
      assertThrows(NoSuchElementException.class, root::nextTraverser);
      assertThrows(NoSuchElementException.class, query::next);
      assertThat(query.hasNext()).isFalse();
    }
  }

  @Test
  public void installedCloneAndSourceDoNotShareAnAlreadyHeldResult() throws Exception {
    var source = installedBulkQuery().asAdmin();
    assertThat(source.next()).isEqualTo("target");
    var copy = source.clone();
    try (source; copy) {
      assertThat(copy.getEndStep()).isNotSameAs(source.getEndStep());
      assertThat(copy.next()).isEqualTo("target");
      var sourceResult = source.nextTraverser();
      var copyResult = copy.nextTraverser();
      assertThat(copyResult.get()).isEqualTo("target");
      assertThat(copyResult).isNotSameAs(sourceResult);
      assertThat(copyResult.bulk()).isEqualTo(1L);
      assertThat(sourceResult.bulk()).isEqualTo(1L);
      assertThat(copy.hasNext()).isFalse();
      assertThat(source.hasNext()).isFalse();
    }
  }

  @Test
  public void generatedFillTransfersItsSetupToRealStrategyInstallAndClosesThePlan() {
    var query = prefix(1).<String>values("name").barrier();
    var root = query.asAdmin();
    var execution = new TestSelection(root, PropertiesStep.class, Route.DECLARED);
    execution.bind();
    assertThat(root.isLocked()).isFalse();
    var output = new ArrayList<String>();
    assertThat(query.fill(output)).isSameAs(output);
    assertThat(output).containsExactly("target", "target");
    assertThat(root.getStartStep()).isSameAs(execution.boundary);
    assertThat(root.getEndStep()).isInstanceOf(MixedQueryOwnerStep.class);
    assertThat(execution.startWitness.starts).isOne();
    assertThat(execution.startWitness.closes).isOne();
  }

  @Test
  public void generatedIterateKeepsIdentityAndClosesTheDirectlyInstalledPlan() {
    var query = graph.traversal().E().<String>values("mark").barrier();
    var plan = installControlledSuffix(query.asAdmin());
    assertThat(query.iterate()).isSameAs(query);
    verify(plan).start();
    verify(plan).close();
  }

  @Test
  public void fillKeepsCleanupFailureAheadOfCollectionFailure() {
    var query = graph.traversal().E().<String>values("mark").barrier();
    var plan = installControlledSuffix(query.asAdmin());
    var cleanup = new IllegalStateException("cleanup");
    doThrow(cleanup).when(plan).close();
    var collection = new ArrayList<String>() {
      @Override
      public boolean add(String value) {
        throw new IllegalArgumentException("collection");
      }
    };
    assertThat(assertThrows(RuntimeException.class, () -> query.fill(collection)))
        .hasCause(cleanup);
    verify(plan).start();
    verify(plan).close();
  }

  @Test
  public void installedWrappersKeepNativeBulkAndConsumersOwnCleanup() throws Exception {
    assertThat(installedBulkQuery().toSet()).containsExactly("target");
    assertThat(installedBulkQuery().toBulkSet().get("target")).isEqualTo(2L);
    for (boolean typed : List.of(false, true)) {
      var query = graph.traversal().E().<String>values("mark").barrier();
      var plan = installControlledSuffix(query.asAdmin());
      var expected = new IllegalArgumentException("consumer");
      Consumer<String> consumer = row -> {
        assertThat(row).isEqualTo("first");
        assertThat(assertThrows(IllegalStateException.class, query.asAdmin()::reset))
            .hasMessageContaining("fresh traversal");
        throw expected;
      };
      assertThat(assertThrows(IllegalArgumentException.class, () -> {
        if (typed) {
          query.forEachRemaining(String.class, consumer);
        } else {
          query.forEachRemaining(consumer);
        }
      })).isSameAs(expected);
      verify(plan).start();
      verify(plan).close();
      query.forEachRemaining(row -> {
        throw new AssertionError("initially closed");
      });
      query.forEachRemaining(String.class, row -> {
        throw new AssertionError("initially closed");
      });
      verify(plan).close();
    }
  }

  @Test
  public void nondelegatingFirstNextRefusesResetBeforeSyntheticRowAndReleasesForCleanup()
      throws Exception {
    var root = new DefaultTraversal<String, String>() {
      @Override
      public String next() {
        reset();
        return "synthetic";
      }
    };
    PartialAccess.enablePartialPreparation(root);
    var rows = new ArrayList<String>();
    assertThat(assertThrows(IllegalStateException.class, () -> root.forEachRemaining(rows::add)))
        .hasMessageContaining("in progress");
    assertThat(rows).isEmpty();
    assertThat(root.isClosed()).isTrue();
    root.reset();
    assertThat(root.isClosed()).isFalse();
  }

  @Test
  public void bypassingConcretePreparationKeepsClaimThroughCachedNativeTailCallback() {
    var root = new DefaultGraphTraversal<String, String>() {
      @Override
      public void applyStrategies() {
        lock();
      }
    };
    PartialAccess.enablePartialPreparation(root);
    var callbacks = new ArrayList<String>();
    root.inject("native").map(row -> {
      callbacks.add(row.get());
      root.reset();
      return row.get();
    });
    var rows = new ArrayList<String>();
    assertThat(assertThrows(IllegalStateException.class,
        () -> root.forEachRemaining(String.class, rows::add))).hasMessageContaining("in progress");
    assertThat(callbacks).containsExactly("native");
    assertThat(rows).isEmpty();
    assertThat(root.isClosed()).isTrue();
    root.reset();
  }

  private GraphTraversal<Vertex, String> installedBulkQuery() throws Exception {
    var query = prefix(1).<String>values("name").barrier();
    installAtSelection(query, PropertiesStep.class, Route.DECLARED);
    return query;
  }

  private enum PreparationProbe {
    SCALAR_CAUGHT, SCALAR_ESCAPE, TAIL_ESCAPE, SCALAR_COMPETING, AFTER_CHILD_LOCKS, OPERAND_CAUGHT, OPERAND_UNCAUGHT, OPERAND_LATER_ESCAPE, OPERAND_COMPETING, ERROR_WITHOUT_REFUSAL, EXHAUSTION, FAST_EXHAUSTION
  }

  @Test
  public void installedRootRefusesAllScalarReadsBeforePreparationAndReleasesTheExactPlan()
      throws Exception {
    checkFailedPreparation(PreparationProbe.SCALAR_CAUGHT, PreparationProbe.SCALAR_ESCAPE,
        PreparationProbe.TAIL_ESCAPE, PreparationProbe.SCALAR_COMPETING,
        PreparationProbe.AFTER_CHILD_LOCKS);
  }

  @Test
  public void installedOperandRefusalLatchesAcrossChildLockAndRetainsCleanupDiagnostics()
      throws Exception {
    checkFailedPreparation(PreparationProbe.OPERAND_CAUGHT, PreparationProbe.OPERAND_UNCAUGHT,
        PreparationProbe.OPERAND_LATER_ESCAPE, PreparationProbe.OPERAND_COMPETING);
  }

  @Test
  public void refusalFreeChildLockErrorEscapesFillUnchanged() throws Exception {
    checkFailedPreparation(PreparationProbe.ERROR_WITHOUT_REFUSAL);
  }

  @Test
  public void childLockExhaustionFailsFillAndClosedRootReadsWithTheExactCause() throws Exception {
    checkFailedPreparation(PreparationProbe.EXHAUSTION, PreparationProbe.FAST_EXHAUSTION);
  }

  private void checkFailedPreparation(PreparationProbe... schedules) throws Exception {
    var session = YTDBStrategyUtil.resolveYtdbSession(graph.traversal().V().asAdmin());
    var original = session.getActiveTransaction();
    assertThat(graph.tx().isOpen()).isTrue();
    for (var schedule : schedules) {
      var transfers = new ArrayList<Object>();
      var refusals = new ArrayList<IllegalStateException>();
      var tailRefusals = new ArrayList<IllegalStateException>();
      var tails = new ArrayList<Step<?, Vertex>>();
      Throwable childFailure = switch (schedule) {
        case SCALAR_COMPETING, ERROR_WITHOUT_REFUSAL -> new AssertionError("child lock");
        case OPERAND_COMPETING -> new RuntimeException("child lock", null, false, true) {
        };
        case EXHAUSTION -> new NoSuchElementException("child lock");
        case FAST_EXHAUSTION -> FastNoSuchElementException.instance();
        default -> null;
      };
      var childMessage = childFailure == null ? null : childFailure.getMessage();
      var cleanupFailure = new IllegalArgumentException("plan close");
      Consumer<DefaultGraphTraversal<Vertex, Vertex>> tryReads = root -> {
        assertThat(root.isLocked()).isTrue();
        assertThat(session.getActiveTransaction()).isSameAs(original);
        var refusal = assertThrows(IllegalStateException.class,
            () -> transfers.add(root.next()));
        refusals.add(refusal);
        assertThat(assertThrows(IllegalStateException.class,
            () -> transfers.add(root.nextTraverser()))).isSameAs(refusal);
        assertThat(assertThrows(IllegalStateException.class,
            () -> transfers.add(root.hasNext()))).isSameAs(refusal);
        assertThat(assertThrows(IllegalStateException.class,
            () -> transfers.add(tails.getFirst().hasNext()))).isSameAs(refusal);
        assertThat(assertThrows(IllegalStateException.class, root::clone))
            .hasMessage("Cannot copy a partial traversal during finalization");
      };
      var root = new DefaultGraphTraversal<Vertex, Vertex>(graph) {
        @Override
        public void lock() {
          // The finalizer has attached the owner. Capture it before the child locks.
          assertThat(getEndStep()).isInstanceOf(MixedQueryOwnerStep.class);
          tails.add(getEndStep());
          super.lock();
          if (schedule == PreparationProbe.AFTER_CHILD_LOCKS) {
            tryReads.accept(this);
          }
        }

        @Override
        public void close() throws Exception {
          if (!isClosed()) {
            // fill closes after abort. Probe the installed tail before the root closes.
            var tail = tails.getFirst();
            assertThat(getEndStep()).isSameAs(tail);
            var refusal = assertThrows(IllegalStateException.class,
                () -> transfers.add(tail.hasNext()));
            assertThat(assertThrows(IllegalStateException.class,
                () -> transfers.add(tail.next()))).isSameAs(refusal);
            tailRefusals.add(refusal);
          }
          super.close();
        }
      };
      var provider = GremlinToMatchStrategy.instance();
      root.setStrategies(new DefaultTraversalStrategies().addStrategies(provider));
      root.inject(mock(Vertex.class));
      var child = new DefaultGraphTraversal<Vertex, Vertex>() {
        @Override
        public void lock() {
          super.lock();
          assertThat(root.isLocked()).isTrue();
          assertThat(session.getActiveTransaction()).isSameAs(original);
          switch (schedule) {
            case OPERAND_CAUGHT, OPERAND_UNCAUGHT, OPERAND_LATER_ESCAPE, OPERAND_COMPETING -> {
              var refusal =
                  assertThrows(IllegalStateException.class, () -> ChildAdmission.reserve(root));
              refusals.add(refusal);
              assertThat(root.isRoot()).isTrue();
              if (schedule == PreparationProbe.OPERAND_UNCAUGHT) {
                throw refusal;
              }
              if (schedule == PreparationProbe.OPERAND_LATER_ESCAPE) {
                var later =
                    assertThrows(IllegalStateException.class, () -> ChildAdmission.reserve(root));
                assertThat(later).isNotSameAs(refusal);
                refusals.add(later);
                throw later;
              }
            }
            case SCALAR_CAUGHT, SCALAR_COMPETING -> tryReads.accept(root);
            case SCALAR_ESCAPE, TAIL_ESCAPE -> {
              Runnable read = schedule == PreparationProbe.SCALAR_ESCAPE
                  ? () -> transfers.add(root.next())
                  : () -> transfers.add(tails.getFirst().next());
              var refusal = assertThrows(IllegalStateException.class, read::run);
              refusals.add(refusal);
              throw refusal;
            }
            default -> {
              // No early read or reservation on the refusal-free lock schedules.
            }
          }
          if (childFailure instanceof Error error) {
            throw error;
          }
          if (childFailure != null) {
            throw (RuntimeException) childFailure;
          }
        }
      };
      child.identity();
      var suffix = spy(new OptionalStep<>(root, child));
      root.addStep(suffix);
      var plan = mock(InternalExecutionPlan.class);
      when(plan.getContext()).thenReturn(new BasicCommandContext(session));
      var row = mock(Result.class);
      when(row.getProperty("element")).thenReturn(targetId);
      when(plan.start()).thenAnswer(ignored -> ExecutionStream.singleton(row));
      var descriptor = new PrivateCandidatePreparation.Boundary("element",
          BoundaryOutputType.ELEMENT, Vertex.class, ResultShaping.NONE);
      var installed = new ArrayList<YTDBMatchPlanStep<?, ?>>();
      GremlinToMatchStrategy.InactivePartial.bind(root, provider, actual -> {
        assertThat(actual).isSameAs(root);
        // Spy before the splice so the installer and the suffix link refer to the same exact step.
        try (var factory = mockStatic(YTDBMatchPlanStep.class, call -> {
          var result = call.callRealMethod();
          return result instanceof YTDBMatchPlanStep<?, ?> boundary ? spy(boundary) : result;
        }); var prepared = new PrivateCandidatePreparation.Prepared(actual,
            PrivatePrefixDiscovery.Reason.SELECTED, 1, false, Map.of(), descriptor, plan, 0)) {
          assertThat(MixedMatchInstallation.install(actual, prepared))
              .isEqualTo(MixedMatchInstallation.Result.INSTALLED);
        }
        var boundary = (YTDBMatchPlanStep<?, ?>) actual.getStartStep();
        assertThat(suffix.getPreviousStep()).isSameAs(boundary);
        var startup = session.capturePartialQueryStartup();
        assertThat(startup).isNotNull();
        boundary.bindPartialStartup(startup);
        boundary.registerPartialOwnership();
        installed.add(boundary);
      });
      doThrow(cleanupFailure).when(plan).close();

      var output = new ArrayList<Vertex>();
      var failure = assertThrows(Throwable.class, () -> root.fill(output));
      assertThat(installed).hasSize(1);
      if (!root.isClosed()) {
        throw new AssertionError("fill did not close the root for " + schedule, failure);
      }
      assertThat(root.isLocked()).isFalse();
      assertThat(tailRefusals).hasSize(1);
      var tailRefusal = tailRefusals.getFirst();
      var readyMessage = "A read was attempted before the mixed query was ready."
          + " This traversal cannot finish preparation. Use a fresh traversal.";
      assertThat(tailRefusal).hasMessage(readyMessage);
      if (schedule.name().startsWith("OPERAND_")) {
        assertThat(refusals).isNotEmpty().allSatisfy(refusal -> assertThat(refusal)
            .hasMessage("Cannot adopt an installed partial traversal. Use a fresh traversal."));
      } else if (!refusals.isEmpty()) {
        assertThat(refusals).containsExactly(tailRefusal);
      }
      var escaping = childFailure == null ? refusals.getLast() : childFailure;
      if (childFailure instanceof NoSuchElementException) {
        assertThat(failure).isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Use a fresh traversal");
        assertThat(failure.getCause()).isSameAs(escaping);
      } else {
        assertThat(failure).isSameAs(escaping);
        assertThat(failure.getMessage()).isEqualTo(
            childFailure == null ? escaping.getMessage() : childMessage);
      }
      if (schedule == PreparationProbe.OPERAND_COMPETING) {
        assertThat(failure.getSuppressed()).isEmpty();
      } else {
        assertThat(failure.getSuppressed()).containsExactly(cleanupFailure);
      }
      if (tailRefusal != failure) {
        assertThat(tailRefusal).hasNoCause();
        assertThat(tailRefusal.getSuppressed()).isEmpty();
      }
      for (Runnable read : List.<Runnable>of(root::nextTraverser, root::hasNext, root::next)) {
        var repeated = assertThrows(IllegalStateException.class, read::run);
        assertThat(repeated).hasMessageContaining("Use a fresh traversal");
        assertThat(repeated.getCause()).isSameAs(escaping);
      }

      var boundary = installed.getFirst();
      assertThat(output).isEmpty();
      assertThat(transfers).isEmpty();
      verify(boundary, never()).next();
      verify(boundary, never()).hasNext();
      verify(suffix, never()).next();
      verify(suffix, never()).hasNext();
      verify(plan, never()).start();
      verify(plan).close();
      root.close();
      root.close();
      verify(plan).close();
      assertThat(session.getActiveTransaction()).isSameAs(original);
    }
  }

  @Test
  public void explicitCloseBeforeFirstPullReleasesTheExactInstalledPlanOnce() throws Exception {
    var query = vertexQuery(1);
    var execution = installAtSelection(query, OptionalStep.class, Route.DECLARED);
    var session = ((YTDBTransaction) graph.tx()).getDatabaseSession();
    var original = session.getActiveTransaction();
    var plan = (SelectExecutionPlan) execution.boundary.getPlan();
    assertThat(plan.getSteps().getLast()).isSameAs(execution.startWitness);

    query.close();
    query.close();

    assertThat(query.hasNext()).isFalse();
    assertThat(execution.boundary.getPlan()).isSameAs(plan);
    assertThat(execution.startWitness.starts).isZero();
    assertThat(execution.startWitness.closes).isOne();
    assertThat(session.getActiveTransaction()).isSameAs(original);
  }

  @Test
  public void explicitCloseInsideStartupCallbackPreventsAnyPlanWork() throws Exception {
    var query = vertexQuery(1);
    var execution = installAtSelection(query, OptionalStep.class, Route.DECLARED);
    var tx = graph.tx();
    tx.onReadWrite(current -> {
      try {
        query.close();
      } catch (Exception failure) {
        throw new AssertionError(failure);
      }
      // The close completes before the startup callback returns.
      assertThat(execution.startWitness.closes).isOne();
      assertThat(execution.startWitness.starts).isZero();
      assertThat(current.isOpen()).isTrue();
    });
    try {
      assertThat(query.hasNext()).isFalse();
      query.close();
      assertThat(execution.startWitness.starts).isZero();
      assertThat(execution.startWitness.closes).isOne();
      assertThat(execution.rows).isEmpty();
    } finally {
      tx.onReadWrite(Transaction.READ_WRITE_BEHAVIOR.AUTO);
    }
  }

  @Test
  public void explicitCloseBeforeFirstPullReportsCleanupOnlyExhaustionAsFailure() throws Exception {
    var query = vertexQuery(1);
    var execution = installAtSelection(query, OptionalStep.class, Route.DECLARED);
    var cause = new NoSuchElementException("close of the unstarted plan");
    execution.startWitness.closeFailure = cause;

    assertThat(assertThrows(IllegalStateException.class, query::close)).hasCause(cause);
    query.close();
    assertThat(execution.startWitness.closes).isOne();
    assertThat(execution.startWitness.starts).isZero();
  }

  @Test
  public void endedOriginalRejectsFirstPullWithoutReopeningAndFreshNativeAndFullStillRun()
      throws Exception {
    var query = vertexQuery(1);
    var execution = installAtSelection(query, OptionalStep.class, Route.DECLARED);
    var tx = graph.tx();
    tx.rollback();

    // No pull or explicit close has run. Transaction end owns this plan's sole release.
    assertThat(execution.startWitness.closes).isOne();
    assertThat(assertThrows(IllegalStateException.class, query::hasNext))
        .hasMessageContaining("original transaction");
    assertThat(execution.startWitness.starts).isZero();
    assertThat(execution.rows).isEmpty();
    assertThat(tx.isOpen()).isFalse();

    var full = prefix(1);
    full.asAdmin().applyStrategies();
    assertThat(full.asAdmin().getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
    assertThat(full.toList()).extracting(Vertex::id).containsExactly(targetId, targetId);
    tx.commit();

    var nativeQuery = vertexQuery(1);
    assertThat(nativeQuery.toList()).containsExactly("visited", "visited");
    assertThat(nativeQuery.asAdmin().getStartStep()).isNotInstanceOf(YTDBMatchPlanStep.class);
  }

  @Test
  public void installedCloneCannotAdoptReplacementOnTheSameSession() throws Exception {
    var query = vertexQuery(1);
    var execution = installAtSelection(query, OptionalStep.class, Route.DECLARED);
    var session = ((YTDBTransaction) graph.tx()).getDatabaseSession();
    var original = session.getActiveTransaction();

    session.rollback();
    var replacement = session.begin();
    assertThat(replacement).isNotSameAs(original);
    // Clone only after B exists. Its own plan must still carry A's provenance.
    var copy = query.asAdmin().clone();
    var copyPlan = (SelectExecutionPlan) ((YTDBMatchPlanStep<?, ?>) copy.getStartStep()).getPlan();
    var copyWitness = (StartWitness) copyPlan.getSteps().getLast();
    assertThat(copyWitness).isNotSameAs(execution.startWitness);
    assertThat(copyWitness.closes).isOne();
    assertThat(execution.startWitness.closes).isOne();

    assertThat(assertThrows(IllegalStateException.class, copy::next))
        .hasMessageContaining("original transaction");
    assertThat(assertThrows(IllegalStateException.class, query::next))
        .hasMessageContaining("original transaction");
    assertThat(copyWitness.starts).isZero();
    assertThat(execution.startWitness.starts).isZero();
    assertThat(session.getActiveTransaction()).isSameAs(replacement);
    assertThat(replacement.getStatus()).isEqualTo(TXSTATUS.BEGUN);
  }

  @Test
  public void soleUnstartedCloseFailureIsLoggedAndRollbackListenerCanOpenReplacement()
      throws Exception {
    var query = vertexQuery(1);
    var execution = installAtSelection(query, OptionalStep.class, Route.DECLARED);
    var tx = (YTDBTransaction) graph.tx();
    var session = tx.getDatabaseSession();
    var original = session.getActiveTransaction();
    var cause = new IllegalArgumentException("unstarted plan close");
    execution.startWitness.closeFailure = cause;
    var diagnostics = new ArrayList<Throwable>();
    var logger = Logger.getLogger(session.getClass().getName());
    var handler = new Handler() {
      @Override
      public void publish(LogRecord record) {
        diagnostics.add(record.getThrown());
      }

      @Override
      public void flush() {
      }

      @Override
      public void close() {
      }
    };
    var statuses = new ArrayList<Transaction.Status>();
    tx.addTransactionListener(status -> {
      statuses.add(status);
      tx.open();
    });
    logger.addHandler(handler);
    try {
      tx.rollback();
      assertThat(statuses).containsExactly(Transaction.Status.ROLLBACK);
      assertThat(diagnostics).contains(cause);
      assertThat(execution.startWitness.closes).isOne();
      assertThat(execution.startWitness.starts).isZero();
      assertThat(query.asAdmin().isLocked()).isTrue();
      assertThat(session.getActiveTransaction()).isNotSameAs(original);
      assertThat(tx.isOpen()).isTrue();
    } finally {
      tx.clearTransactionListeners();
      logger.removeHandler(handler);
    }
    assertThat(graph.traversal().V(targetId).next().id()).isEqualTo(targetId);
  }

  @Test
  public void actualEndRetiresIdleBulkAndLookaheadWithoutRevokingTransferredRow() throws Exception {
    for (boolean transferFirst : List.of(false, true)) {
      var query = prefix(1).<String>values("name").barrier();
      var execution = installAtSelection(query, PropertiesStep.class, Route.DECLARED);
      var root = query.asAdmin();
      assertThat(query.next()).isEqualTo("target");
      assertThat(query.hasNext()).isTrue();
      var transferred = transferFirst ? root.nextTraverser() : null;
      assertThat(execution.startWitness.closes).isZero();
      graph.tx().rollback();

      assertThat(execution.startWitness.starts).isOne();
      assertThat(execution.startWitness.closes).isOne();
      assertThat(execution.startWitness.streamCloses).isOne();
      assertThat(assertThrows(IllegalStateException.class, root::nextTraverser))
          .hasMessageContaining("original transaction");
      assertThrows(IllegalStateException.class, query::next);
      if (transferred != null) {
        assertThat(transferred.get()).isEqualTo("target");
        assertThat(transferred.bulk()).isOne();
      }

      assertThat(graph.traversal().V(targetId).next().id()).isEqualTo(targetId);
      graph.tx().rollback();
      assertThat(execution.startWitness.closes).isOne();
    }
  }

  @Test
  public void rollbackDuringNativePullDefersReleaseAndPreventsTransfer() throws Exception {
    var tx = graph.tx();
    var query = prefix(1).<String>values("name");
    var root = query.asAdmin();
    // Construct the probe so its input iterator tracks its own links through the splice.
    var suffix = mock(PropertiesStep.class, withSettings()
        .useConstructor(root, org.apache.tinkerpop.gremlin.structure.PropertyType.VALUE,
            new String[] {"name"})
        .defaultAnswer(CALLS_REAL_METHODS));
    root.removeStep(root.getSteps().size() - 1);
    root.addStep(suffix);
    var execution = installAtSelection(query, PropertiesStep.class, Route.DECLARED);
    assertThat(root.getSteps()).anyMatch(step -> step == suffix);
    var witness = execution.startWitness;
    var nativeResults = new ArrayList<Object>();
    doAnswer(call -> {
      var result = (Traverser.Admin<?>) call.callRealMethod();
      execution.assertTrace(new Row(Vertex.class, targetId, 1));
      assertThat(tx.isOpen()).isTrue();
      // The suffix produced a MATCH-backed value but has not returned it to the owner.
      tx.rollback();
      assertThat(tx.isOpen()).isFalse();
      assertThat(witness.closes).isZero();
      assertThat(witness.streamCloses).isZero();
      nativeResults.add(result.get());
      return result;
    }).when(suffix).next();

    assertThat(assertThrows(IllegalStateException.class, root::nextTraverser))
        .hasMessageContaining("original transaction");
    assertThat(nativeResults).containsExactly("target");
    assertThat(witness.closes).isOne();
    assertThat(witness.streamCloses).isOne();

    assertThat(((DefaultTraversal<?, ?>) root).isClosed()).isFalse();
    assertThat(assertThrows(IllegalStateException.class, root::nextTraverser))
        .hasMessageContaining("original transaction");
    assertThat(assertThrows(IllegalStateException.class, query::next))
        .hasMessageContaining("original transaction");
    execution.assertTrace(new Row(Vertex.class, targetId, 1));
    assertThat(nativeResults).containsExactly("target");
    verify(suffix).next();
    query.close();
    assertThat(witness.closes).isOne();
    assertThat(witness.streamCloses).isOne();
  }

  @Test
  public void startupRollbackCallbackCompletesButDoesNotEnterThePlan() throws Exception {
    var query = vertexQuery(1);
    var execution = installAtSelection(query, OptionalStep.class, Route.DECLARED);
    var tx = graph.tx();
    var statuses = new ArrayList<Transaction.Status>();
    tx.addTransactionListener(statuses::add);
    tx.onReadWrite(current -> {
      current.onReadWrite(Transaction.READ_WRITE_BEHAVIOR.AUTO);
      current.rollback();
      assertThat(current.isOpen()).isFalse();
    });
    try {
      assertThat(assertThrows(IllegalStateException.class, query::hasNext))
          .hasMessageContaining("original transaction");
      assertThat(statuses).containsExactly(Transaction.Status.ROLLBACK);
      assertThat(execution.startWitness.starts).isZero();
      assertThat(tx.isOpen()).isFalse();
    } finally {
      tx.onReadWrite(Transaction.READ_WRITE_BEHAVIOR.AUTO);
      tx.clearTransactionListeners();
    }
  }

  @Test
  public void liveOriginalCanRetryAfterWrongThreadAndStartupCallbackRejections() throws Exception {
    var query = vertexQuery(1);
    var execution = installAtSelection(query, OptionalStep.class, Route.DECLARED);
    var tx = (YTDBTransaction) graph.tx();
    var session = tx.getDatabaseSession();
    var original = session.getActiveTransaction();
    var rejectedPull = new FutureTask<>(() -> assertThrows(IllegalStateException.class,
        query::hasNext));
    Thread.startVirtualThread(rejectedPull);
    assertThat(rejectedPull.get()).hasMessageContaining("original transaction");
    assertThat(execution.startWitness.starts).isZero();

    var primary = new IllegalArgumentException("startup callback rejected");
    tx.onReadWrite(current -> {
      assertThat(execution.startWitness.starts).isZero();
      throw primary;
    });
    try {
      assertThat(assertThrows(IllegalArgumentException.class, query::next)).isSameAs(primary);
      assertThat(execution.startWitness.starts).isZero();
      assertThat(session.getActiveTransaction()).isSameAs(original);
    } finally {
      tx.onReadWrite(Transaction.READ_WRITE_BEHAVIOR.AUTO);
    }
    assertThat(query.toList()).containsExactly("visited", "visited");
    execution.assertTrace(new Row(Vertex.class, targetId, 1), new Row(Vertex.class, targetId, 1));
    assertThat(session.getActiveTransaction()).isSameAs(original);
  }

  @Test
  public void attachedOwnerRetiresTheStartedPlanWhenNativeMapFails() {
    var primary = new IllegalArgumentException("native suffix");
    var root = graph.traversal().E().<String>values("mark").<String>map(input -> {
      throw primary;
    }).asAdmin();
    var plan = installControlledSuffix(root);
    assertThat(assertThrows(IllegalArgumentException.class, root::next)).isSameAs(primary);
    assertThat(root.getEndStep()).isInstanceOf(MixedQueryOwnerStep.class);
    verify(plan).start();
    verify(plan).close();
  }

  @Test
  public void foreignSessionEndWhileMixedMatchIsOpening() throws Exception {
    onReaderThread(this::observeSessionEndWhileMatchIsOpening);
  }

  private void observeSessionEndWhileMatchIsOpening() throws Exception {
    var query = vertexQuery(1);
    var execution = installAtSelection(query, OptionalStep.class, Route.DECLARED);
    var session = ((YTDBTransaction) graph.tx()).getDatabaseSession();
    execution.startWitness.afterOpen = () -> endOnOtherThread(
        ((DatabaseSessionEmbeddedPooled) session)::realClose);
    var failure = assertThrows(RuntimeException.class, query::next);
    System.out.printf("END opening: %s, starts=%d closes=%d streamCloses=%d%n",
        failure.getClass().getSimpleName(), execution.startWitness.starts,
        execution.startWitness.closes, execution.startWitness.streamCloses);
    assertThat(execution.startWitness.starts).isOne();
    assertThat(session.isClosed()).isTrue();
    assertThrows(RuntimeException.class, session::activeTxCount);
    query.close();
  }

  @Test
  public void foreignPoolEndWhileNativeSuffixFetchesProperty() throws Exception {
    onReaderThread(() -> observePoolEndAtProperty(false));
  }

  @Test
  public void foreignPoolEndWhileMixedSuffixFetchesProperty() throws Exception {
    onReaderThread(() -> observePoolEndAtProperty(true));
  }

  private void observePoolEndAtProperty(boolean mixed) throws Exception {
    var query = prefix(1).<String>values("name");
    var execution = mixed ? installAtSelection(query, PropertiesStep.class, Route.DECLARED) : null;
    if (!mixed) {
      var session = YTDBStrategyUtil.resolveYtdbSession(query.asAdmin());
      session.getConfiguration().setValue(
          GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED, false);
      query.asAdmin().applyStrategies();
    }
    assertThat(query.asAdmin().getStartStep() instanceof YTDBMatchPlanStep).isEqualTo(mixed);
    var tx = (YTDBTransaction) graph.tx();
    var session = tx.getDatabaseSession();
    tx.onReadWrite(current -> {
      if (StackWalker.getInstance().walk(frames -> frames.anyMatch(
          frame -> frame.getMethodName().equals("readProperties")))) {
        endOnOtherThread(graph::close);
        if (mixed) {
          System.out.printf("END property before resume: closes=%d streamCloses=%d%n",
              execution.startWitness.closes, execution.startWitness.streamCloses);
        }
      }
    });
    var failure = assertThrows(RuntimeException.class, query::next);
    assertThat(session.isClosed()).isTrue();
    assertThrows(RuntimeException.class, session::activeTxCount);
    System.out.printf("END property mixed=%s: %s, starts=%d closes=%d streamCloses=%d%n",
        mixed, failure.getClass().getSimpleName(),
        mixed ? execution.startWitness.starts : 0, mixed ? execution.startWitness.closes : 0,
        mixed ? execution.startWitness.streamCloses : 0);
    query.close();
  }

  private void onReaderThread(org.junit.function.ThrowingRunnable reader) throws Exception {
    if (graph.tx().isOpen()) {
      graph.tx().commit();
    }
    var task = new FutureTask<>(() -> {
      try {
        reader.run();
      } catch (Throwable failure) {
        throw new AssertionError(failure);
      }
      return null;
    });
    var worker = Thread.startVirtualThread(task);
    try {
      task.get(25, TimeUnit.SECONDS);
    } finally {
      worker.interrupt();
      worker.join(10_000);
    }
  }

  private static void endOnOtherThread(Runnable close) {
    var task = new FutureTask<>(close, null);
    var worker = Thread.startVirtualThread(task);
    try {
      task.get(10, TimeUnit.SECONDS);
    } catch (Exception failure) {
      worker.interrupt();
      throw new AssertionError(failure);
    }
  }

  @Test
  @SuppressWarnings({"rawtypes", "unchecked"})
  public void monitoredFullStaleFillMatchesAcceptedBase() throws Exception {
    if (graph.tx().isOpen()) {
      graph.tx().commit();
    }
    var tx = (YTDBTransaction) graph.tx();
    tx.withQueryMonitoringMode(QueryMonitoringMode.LIGHTWEIGHT)
        .withQueryListener((details, started, duration) -> {
        });
    tx.open();
    var root = new DefaultGraphTraversal<Integer, Integer>(graph);
    var plan = mock(InternalExecutionPlan.class);
    when(plan.getContext()).thenReturn(new BasicCommandContext(tx.getDatabaseSession()));
    when(plan.start())
        .thenAnswer(ignored -> ExecutionStream.iterator(List.of(7, 8).iterator(), "value"));
    var ticker = mock(Ticker.class);
    var entered = new CountDownLatch(1);
    var reset = new FutureTask<>(() -> {
      assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
      verify(plan, never()).start();
      root.reset();
      return null;
    });
    when(ticker.approximateCurrentTimeMillis()).thenAnswer(ignored -> {
      entered.countDown();
      reset.get(10, TimeUnit.SECONDS);
      return 1L;
    }).thenReturn(2L);
    // The full step's element type is a compile-time marker. SCALAR projects the numeric cell.
    root.addStep(new YTDBMatchPlanStep<>((Traversal.Admin) root, Vertex.class, plan, "element",
        BoundaryOutputType.SCALAR));
    root.addStep(new YTDBQueryMetricsStep<>(root, tx, null, ticker));
    root.lock();

    var resetter = Thread.startVirtualThread(reset);
    try {
      var stale = root.fill(new ArrayList<Integer>());
      boolean closedBeforeFresh = root.isClosed();
      long startsBeforeFresh = mockingDetails(plan).getInvocations().stream()
          .filter(call -> call.getMethod().getName().equals("start")).count();
      long closesBeforeFresh = mockingDetails(plan).getInvocations().stream()
          .filter(call -> call.getMethod().getName().equals("close")).count();
      var fresh = new ArrayList<Integer>();
      while (root.hasNext()) {
        fresh.add(root.next());
      }
      boolean exhausted = !root.hasNext();
      // The accepted base drains both rows in stale fill and closes the root. This comparison
      // guards against a new difference, not a promise that overlapping full reset is safe.
      assertThat(List.<Object>of(stale, closedBeforeFresh, startsBeforeFresh, closesBeforeFresh,
          fresh, exhausted)).containsExactly(List.of(7, 8), true, 1L, 1L, List.of(), true);
    } finally {
      resetter.interrupt();
      resetter.join(10_000);
      assertThat(resetter.isAlive()).isFalse();
    }
  }

  @Test
  public void nativeMetricsRunsBeforeTheOwnerAndStillReportsOnCompletion() throws Exception {
    if (graph.tx().isOpen()) {
      graph.tx().commit();
    }
    var tx = (YTDBTransaction) graph.tx();
    var reported = new ArrayList<Boolean>();
    tx.withQueryMonitoringMode(QueryMonitoringMode.LIGHTWEIGHT)
        .withQueryListener((details, started, duration) -> reported.add(details.getExecutionPlan()
            != null));
    tx.open();

    var query = vertexQuery(1);
    var execution = installAtSelection(query, OptionalStep.class, Route.DECLARED);
    var owner = query.asAdmin().getEndStep();
    assertThat(owner.getPreviousStep()).isInstanceOf(YTDBQueryMetricsStep.class);
    assertThat(query.toList()).containsExactly("visited", "visited");
    execution.assertTrace(new Row(Vertex.class, targetId, 1), new Row(Vertex.class, targetId, 1));
    assertThat(reported).containsExactly(true);

    var full = prefix(1);
    full.asAdmin().applyStrategies();
    assertThat(full.asAdmin().getEndStep()).isInstanceOf(YTDBQueryMetricsStep.class);
    assertThat(full.toList()).extracting(Vertex::id).containsExactly(targetId, targetId);
    assertThat(reported).containsExactly(true, true);
    tx.commit();
  }

  @Test
  public void transactionEndClosesOnlyExactPendingRegistrationsAndAllowsReleaseReentry() {
    var session = YTDBStrategyUtil.resolveYtdbSession(graph.traversal().V().asAdmin());
    var original = session.getActiveTransaction();
    var events = new ArrayList<String>();
    var plan = mock(InternalExecutionPlan.class);
    var retired = session.registerPartialQuery(original, () -> events.add("retired"));
    var pending = session.registerPartialQuery(original, () -> {
      events.add("partial");
      assertThat(original.getStatus()).isEqualTo(TXSTATUS.ROLLBACKING);
      assertThat(session.registerPartialQuery(original, () -> events.add("ending"))).isNull();
      session.closeActiveQueries();
      plan.close();
    });
    assertThat(retired).isNotNull();
    assertThat(pending).isNotNull().isNotSameAs(retired);

    var ordinary = mock(RegisteredQuery.class);
    doAnswer(ignored -> {
      events.add("ordinary");
      // End has taken its snapshot. Explicit retirement must still win for this entry.
      assertThat(session.retirePartialQuery(retired)).isTrue();
      return null;
    }).when(ordinary).close();
    session.queryStarted("ordinary", ordinary);
    assertThat(session.getActiveQueries()).containsOnlyKeys("ordinary");
    assertThat(session.getActiveQuery("ordinary")).isSameAs(ordinary);
    verify(plan, never()).close();

    session.rollback();
    assertThat(events).containsExactly("ordinary", "partial");
    assertThat(session.getActiveQueries()).isEmpty();
    assertThat(session.retirePartialQuery(pending)).isFalse();
    assertThat(session.retirePartialQuery(retired)).isFalse();
    assertThat(session.registerPartialQuery(original, () -> events.add("ended"))).isNull();
    verify(ordinary).close();
    verify(plan, never()).start();
    verify(plan).close();

    var replacement = session.begin();
    assertThat(replacement).isNotSameAs(original);
    assertThat(session.registerPartialQuery(original, () -> events.add("stale"))).isNull();
    var next = session.registerPartialQuery(replacement, () -> events.add("replacement"));
    assertThat(next).isNotNull();
    assertThat(session.retirePartialQuery(pending)).isFalse();
    graph.tx().commit();
    assertThat(events).containsExactly("ordinary", "partial", "replacement");
    assertThat(session.retirePartialQuery(next)).isFalse();
    verify(plan).close();
  }

  @Test
  public void transactionEndPreservesOrdinaryFailureAndSuppressesPartialCleanupFailure() {
    var session = YTDBStrategyUtil.resolveYtdbSession(graph.traversal().V().asAdmin());
    var original = session.getActiveTransaction();
    var ordinaryFailure = new IllegalStateException("ordinary cleanup");
    var partialFailure = new IllegalStateException("partial cleanup");
    var ordinary = mock(RegisteredQuery.class);
    doThrow(ordinaryFailure).when(ordinary).close();
    session.queryStarted("ordinary", ordinary);
    var pending = session.registerPartialQuery(original, () -> {
      throw partialFailure;
    });
    assertThat(pending).isNotNull();

    assertThat(assertThrows(IllegalStateException.class, graph.tx()::rollback))
        .isSameAs(ordinaryFailure);
    assertThat(ordinaryFailure.getSuppressed()).containsExactly(partialFailure);
    assertThat(original.getStatus()).isEqualTo(TXSTATUS.ROLLED_BACK);
    assertThat(session.retirePartialQuery(pending)).isFalse();
    verify(ordinary).close();
  }

  private <E> OwnedSuffix<E> ownControlledSuffix(GraphTraversal<Edge, E> query) {
    var root = query.asAdmin();
    var suffix = root.getEndStep();
    var plan = installControlledSuffix(root);
    root.lock();
    assertThat(root.getEndStep()).isSameAs(suffix);
    var boundary = (YTDBMatchPlanStep<?, ?>) root.getStartStep();
    var owner = new MixedQueryOwnerStep<>(root, boundary);
    // Pull the exact retained suffix through the component without routing root reads to it.
    owner.setPreviousStep(suffix);
    owner.completePreparation();
    return new OwnedSuffix<>(owner, plan);
  }

  private InternalExecutionPlan installControlledSuffix(Traversal.Admin<Edge, ?> root) {
    return installControlledSuffix(root, firstEdgeId, firstEdgeId);
  }

  private InternalExecutionPlan installControlledSuffix(Traversal.Admin<Edge, ?> root,
      Object... ids) {
    PartialAccess.enablePartialPreparation((DefaultTraversal<?, ?>) root);
    var rows = Stream.of(ids).map(id -> {
      var row = mock(Result.class);
      when(row.getProperty("element")).thenReturn(id);
      return row;
    }).toList();
    var plan = mock(InternalExecutionPlan.class);
    when(plan.getContext()).thenReturn(
        new BasicCommandContext(YTDBStrategyUtil.resolveYtdbSession(root)));
    when(plan.start()).thenReturn(ExecutionStream.resultIterator(rows.iterator()));
    var descriptor = new PrivateCandidatePreparation.Boundary("element",
        BoundaryOutputType.ELEMENT, Edge.class, ResultShaping.NONE);
    try (var prepared = new PrivateCandidatePreparation.Prepared(
        root, PrivatePrefixDiscovery.Reason.SELECTED, 1, false, Map.of(), descriptor, plan, 0)) {
      assertThat(MixedMatchInstallation.install(root, prepared))
          .isEqualTo(MixedMatchInstallation.Result.INSTALLED);
    }
    return plan;
  }

  private record OwnedSuffix<E>(MixedQueryOwnerStep<E> owner, InternalExecutionPlan plan) {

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
    return fixtureVertexStart().hasLabel("MixedStart").has("rank", 1)
        .outE("mixedLink").as("link").inV().select("link").count();
  }

  @Test
  public void ordinaryNativeRootStillAllowsTranslationOfItsMidTraversalSourceChild() {
    var child = __.V().out("mixedLink").values("name");
    var root = graph.traversal().V().map(child).asAdmin();
    root.applyStrategies();
    assertThat(root.getStartStep()).isNotInstanceOf(YTDBMatchPlanStep.class);
    assertThat(MixedMatchInstallation.suppressesDescendant(child.asAdmin())).isFalse();
    assertThat(child.asAdmin().getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
  }

  @Test
  public void normalStrategiesStillTranslateAFullRootWithoutAMixedMarker() {
    for (boolean armed : List.of(false, true)) {
      var query = prefix(1);
      var root = (DefaultTraversal<?, ?>) query.asAdmin();
      if (armed) {
        GremlinToMatchStrategy.InactivePartial.bind(root, GremlinToMatchStrategy.instance(),
            traversal -> {
              throw new AssertionError("a full translation must win before partial preparation");
            });
      }
      root.applyStrategies();
      var boundary = (YTDBMatchPlanStep<?, ?>) root.getStartStep();
      assertThat(boundary.isMixedBoundary()).isFalse();
      assertThat(query.toList()).extracting(Vertex::id).containsExactly(targetId, targetId);
    }
  }

  @Test
  public void fullUnionWinsAtTheOrderedProviderSlotWithoutPartialWork() {
    var query = prefix(1).union(__.out("mixedVisit"), __.out("mixedVisit"));
    var root = (DefaultTraversal<?, ?>) query.asAdmin();
    var cache = GremlinPlanCache.instance(YTDBStrategyUtil.resolveYtdbSession(root));
    long lookups = cache.getTranslationHits() + cache.getTranslationMisses();
    int[] continuations = {0};
    var prepare = spy(new PrivateCandidatePreparation(new PrivatePrefixDiscovery()));
    try (var extract = mockStatic(GremlinShapeExtractor.class, CALLS_REAL_METHODS)) {
      GremlinToMatchStrategy.InactivePartial.bind(root, GremlinToMatchStrategy.instance(),
          traversal -> {
            continuations[0]++;
            prepare.prepare(traversal, new PrivateCandidatePreparation.Policy(Set.of(1))).close();
          });
      root.applyStrategies();
      assertThat(root.getStartStep()).isInstanceOf(MultiPlanMatchStep.class);
      assertThat(continuations[0]).as("partial continuation entries").isZero();
      verifyNoInteractions(prepare);
      extract.verify(
          () -> GremlinShapeExtractor.extractPartial(any(), any(), any(), any(), any()), never());
      assertThat(cache.getTranslationHits() + cache.getTranslationMisses()).isEqualTo(lookups);
    }
    assertThat(query.toList()).extracting(Vertex::label).containsOnly("MixedTarget").hasSize(4);
  }

  @Test
  public void onlyTheBoundProviderSlotDoesPartialWorkAfterDirectAndWrongInstanceDeclines() {
    var root = vertexQuery(1).asAdmin();
    var other = vertexQuery(1).asAdmin();
    var provider = new GremlinToMatchStrategy(t -> null);
    var wrong = spy(new GremlinToMatchStrategy(t -> null));
    assertThat(provider.equals(wrong)).isTrue();
    assertThat(wrong).isNotSameAs(provider);
    replaceProvider(root, provider);
    replaceProvider(other, wrong);
    var session = YTDBStrategyUtil.resolveYtdbSession(root);
    var cache = GremlinPlanCache.instance(session);
    long lookups = cache.getTranslationHits() + cache.getTranslationMisses();
    var prepare = spy(new PrivateCandidatePreparation(new PrivatePrefixDiscovery()));
    try (var extract = mockStatic(GremlinShapeExtractor.class, CALLS_REAL_METHODS)) {
      Runnable noPartialWork = () -> {
        verifyNoInteractions(prepare);
        extract.verify(
            () -> GremlinShapeExtractor.extractPartial(any(), any(), any(), any(), any()),
            never());
        assertThat(cache.getTranslationHits() + cache.getTranslationMisses()).isEqualTo(lookups);
      };
      GremlinToMatchStrategy.InactivePartial.bind((DefaultTraversal<?, ?>) other, provider,
          traversal -> {
            throw new AssertionError("wrong provider at the ordered slot");
          });
      GremlinToMatchStrategy.InactivePartial.bind((DefaultTraversal<?, ?>) root, provider,
          traversal -> {
            assertThat(traversal).isSameAs(root);
            provider.apply(traversal);
            provider.apply(other);
            noPartialWork.run();
            int cut = traversal.getSteps().indexOf(optionalStep(traversal));
            try (var prepared = prepare.prepare(traversal,
                new PrivateCandidatePreparation.Policy(Set.of(cut)))) {
              assertThat(prepared.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
            }
          });
      provider.apply(root);
      noPartialWork.run();
      other.applyStrategies();
      verify(wrong).apply(same(other));
      noPartialWork.run();
      root.applyStrategies();
      verify(prepare).prepare(same(root), any());
      extract.verify(() -> GremlinShapeExtractor.extractPartial(any(), any(), any(), any(), any()));
      assertThat(cache.getTranslationHits() + cache.getTranslationMisses()).isEqualTo(lookups + 1);
    }
  }

  private static OptionalStep<?> optionalStep(Traversal.Admin<?, ?> root) {
    return (OptionalStep<?>) root.getSteps().stream()
        .filter(OptionalStep.class::isInstance).findFirst().orElseThrow();
  }

  private GraphTraversal<Vertex, Vertex> fixtureVertexStart() {
    // The existing private binding tests use an unarmed copy, not a second binding on a
    // production root. No strategy has run on this copy or on its source.
    return graph.traversal().V().asAdmin().clone();
  }

  private GraphTraversal<Vertex, Vertex> prefix(int rank) {
    return fixtureVertexStart().hasLabel("MixedStart").has("rank", rank).out("mixedLink");
  }

  private GraphTraversal<Vertex, String> generatedVertexQuery(int rank) {
    return graph.traversal().V().hasLabel("MixedStart").has("rank", rank).out("mixedLink")
        .optional(__.out("mixedVisit").hasLabel("MixedTarget")).values("name");
  }

  private GraphTraversal<Vertex, String> generatedFilteredName(int rank) {
    return graph.traversal().V().hasLabel("MixedStart").has("rank", rank).out("mixedLink")
        .optional(__.out("mixedVisit").hasLabel("MixedTarget")).has("name", "visited")
        .values("name");
  }

  private GraphTraversal<Vertex, Long> generatedOptionalCount(int rank) {
    return graph.traversal().V().hasLabel("MixedStart").has("rank", rank).out("mixedLink")
        .optional(__.out("mixedVisit").hasLabel("MixedTarget")).count();
  }

  private GraphTraversal<Vertex, String> vertexQuery(int rank) {
    return prefix(rank).optional(__.out("mixedVisit").hasLabel("MixedTarget")).values("name");
  }

  private static TestSelection installAtSelection(GraphTraversal<?, ?> traversal,
      Class<?> suffixType, Route route) throws Exception {
    var root = traversal.asAdmin();
    var execution = new TestSelection(root, suffixType, route);
    execution.bind();
    root.reset();
    assertThat(root.isLocked()).isFalse();
    assertThat(execution.boundary).isNull();
    root.applyStrategies();
    assertThat(root.getStartStep()).isSameAs(execution.boundary);
    assertThat(execution.boundary.isMixedBoundary()).isTrue();
    assertThat(root.getEndStep()).isInstanceOf(MixedQueryOwnerStep.class);
    trace(root, execution);
    return execution;
  }

  private static void trace(Traversal.Admin<?, ?> root, TestSelection execution) throws Exception {
    // Observe actual traversers after generation without altering the admitted suffix.
    var generator = DefaultTraversal.class.getDeclaredField("generator");
    generator.setAccessible(true);
    generator.set(root, new TraceGenerator(root.getTraverserGenerator(), execution));
  }

  private static void replaceProvider(Traversal.Admin<?, ?> root,
      GremlinToMatchStrategy replacement) {
    var original = root.getStrategies().toList();
    var steps = new ArrayList<>(original);
    int slot = 0;
    while (slot < steps.size() && steps.get(slot) != GremlinToMatchStrategy.instance()) {
      slot++;
    }
    assertThat(slot).isLessThan(steps.size());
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
    private int closes;
    private int streamCloses;
    private Runnable afterOpen;
    private RuntimeException closeFailure;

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
      var stream = prev.start(context);
      if (afterOpen != null) {
        afterOpen.run();
      }
      return new OnCloseExecutionStream(stream, ignored -> streamCloses++);
    }

    @Override
    public void close() {
      closes++;
      super.close();
      if (closeFailure != null) {
        throw closeFailure;
      }
    }
  }

  private static final class TestSelection {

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

    void bind() {
      // Force the root's full walk to decline so these fixtures can exercise the requested cut.
      var provider = spy(new GremlinToMatchStrategy(traversal -> null));
      doAnswer(call -> {
        Traversal.Admin<?, ?> traversal = call.getArgument(0);
        if (MixedMatchInstallation.suppressesDescendant(traversal)) {
          suppressed.add(traversal);
        } else {
          GremlinToMatchStrategy.instance().apply(traversal);
        }
        return null;
      }).when(provider).apply(any());
      replaceProvider(root, provider);
      GremlinToMatchStrategy.InactivePartial.bind((DefaultTraversal<?, ?>) root, provider,
          traversal -> {
            assertThat(traversal).isSameAs(root);
            install();
          });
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

  @Test
  public void globallyDisabledPrivatePreparationLeavesTheNativeRootWithoutAnOwner()
      throws Exception {
    var ordinary = new DefaultGraphTraversal<String, String>();
    ordinary.inject("not read");
    ordinary.close();
    assertThat(ordinary.hasNext()).isFalse();
    assertThrows(NoSuchElementException.class, ordinary::next);

    var query = vertexQuery(1);
    var root = query.asAdmin();
    var config = YTDBStrategyUtil.resolveYtdbSession(root).getConfiguration();
    var flag = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED;
    boolean previous = config.getValueAsBoolean(flag);
    try {
      config.setValue(flag, false);
      var visits = new ArrayList<Traversal.Admin<?, ?>>();
      GremlinToMatchStrategy.InactivePartial.bind((DefaultTraversal<?, ?>) root,
          GremlinToMatchStrategy.instance(), traversal -> {
            visits.add(traversal);
            var prepare = new PrivateCandidatePreparation(new PrivatePrefixDiscovery());
            try (
                var refused =
                    prepare.prepare(root, new PrivateCandidatePreparation.Policy(Set.of()))) {
              assertThat(refused.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.DISABLED);
              assertThat(MixedMatchInstallation.install(root, refused))
                  .isEqualTo(MixedMatchInstallation.Result.NOT_SELECTED);
            }
          });

      assertThat(query.toList()).containsExactly("visited", "visited");
      assertThat(visits).containsExactly(root);
      assertThat(root.getEndStep()).isNotInstanceOf(MixedQueryOwnerStep.class);
      assertThat(query.hasNext()).isFalse();
      assertThrows(NoSuchElementException.class, query::next);
    } finally {
      config.setValue(flag, previous);
    }
  }

  @Test
  public void lazyPartialOffStaysNativeAndResettableWhileOrdinaryFullStillTranslates() {
    var query = vertexQuery(1);
    var root = query.asAdmin();
    var session = YTDBStrategyUtil.resolveYtdbSession(root);
    var config = session.getConfiguration();
    var flag = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_PARTIAL_ENABLED;
    boolean previous = config.getValueAsBoolean(flag);
    var refusals = new ArrayList<PrivatePrefixDiscovery.Reason>();
    try {
      config.setValue(flag, true);
      GremlinToMatchStrategy.InactivePartial.bind((DefaultTraversal<?, ?>) root,
          GremlinToMatchStrategy.instance(), traversal -> {
            var cut = 0;
            while (!(root.getSteps().get(cut) instanceof OptionalStep<?>)) {
              cut++;
            }
            var prepare = new PrivateCandidatePreparation(new PrivatePrefixDiscovery());
            try (var prepared =
                prepare.prepare(root, new PrivateCandidatePreparation.Policy(Set.of(cut)))) {
              refusals.add(prepared.reason());
              assertThat(prepared.plan()).isNull();
              assertThat(MixedMatchInstallation.install(root, prepared))
                  .isEqualTo(MixedMatchInstallation.Result.NOT_SELECTED);
            }
          });
      root.reset();
      assertThat(refusals).isEmpty();

      config.setValue(flag, false);
      assertThat(query.next()).isEqualTo("visited");
      assertThat(query.toList()).containsExactly("visited");
      assertThat(refusals).containsExactly(PrivatePrefixDiscovery.Reason.PARTIAL_DISABLED);
      assertThat(TranslatorEquivalenceSupport.countBoundarySteps(root)).isZero();
      assertThat(root.getEndStep()).isNotInstanceOf(MixedQueryOwnerStep.class);
      root.reset();

      var full = prefix(1);
      full.asAdmin().applyStrategies();
      var boundary = (YTDBMatchPlanStep<?, ?>) full.asAdmin().getStartStep();
      assertThat(boundary.isMixedBoundary()).isFalse();
      assertThat(full.toList()).extracting(Vertex::id).containsExactly(targetId, targetId);
    } finally {
      config.setValue(flag, previous);
    }
  }
}
