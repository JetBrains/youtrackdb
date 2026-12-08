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
import com.jetbrains.youtrackdb.internal.common.profiler.Ticker;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.QueryMonitoringMode;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.YTDBQueryMetricsStep;
import com.jetbrains.youtrackdb.internal.core.command.BasicCommandContext;
import com.jetbrains.youtrackdb.internal.core.command.CommandContext;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbeddedPooled;
import com.jetbrains.youtrackdb.internal.core.gremlin.GraphBaseTest;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBTransaction;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.BoundaryOutputType;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.MixedQueryOwnerStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.MultiPlanMatchStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.ResultShaping;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.YTDBMatchPlanStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.step.filter.YTDBHasLabelStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.YTDBStrategyUtil;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.query.RegisteredQuery;
import com.jetbrains.youtrackdb.internal.core.query.Result;
import com.jetbrains.youtrackdb.internal.core.sql.executor.AbstractExecutionStep;
import com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan;
import com.jetbrains.youtrackdb.internal.core.sql.executor.SelectExecutionPlan;
import com.jetbrains.youtrackdb.internal.core.sql.executor.resultset.ExecutionStream;
import com.jetbrains.youtrackdb.internal.core.sql.executor.resultset.OnCloseExecutionStream;
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransaction.TXSTATUS;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;
import org.apache.tinkerpop.gremlin.process.traversal.Step;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.TraversalStrategies;
import org.apache.tinkerpop.gremlin.process.traversal.Traverser;
import org.apache.tinkerpop.gremlin.process.traversal.TraverserGenerator;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.DefaultGraphTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__;
import org.apache.tinkerpop.gremlin.process.traversal.step.TraversalParent;
import org.apache.tinkerpop.gremlin.process.traversal.step.branch.OptionalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.CountGlobalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.PropertiesStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.util.AbstractStep;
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
    return graph.traversal().V().hasLabel("MixedStart").has("rank", 1)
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
