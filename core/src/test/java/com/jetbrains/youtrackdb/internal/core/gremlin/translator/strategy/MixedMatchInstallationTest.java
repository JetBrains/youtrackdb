package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import static com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.MixedMatchInstallation.Result.INCOMPATIBLE_BOUNDARY;
import static com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.MixedMatchInstallation.Result.INSTALLED;
import static com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.MixedMatchInstallation.Result.INVALID_EXTENT;
import static com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.MixedMatchInstallation.Result.LOCKED;
import static com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.MixedMatchInstallation.Result.NOT_SELECTED;
import static com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.MixedMatchInstallation.Result.RESTORED;
import static com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.MixedMatchInstallation.Result.WRONG_ROOT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded.PartialQueryStartup;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.BoundaryOutputType;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.ListShapingOp;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.MixedQueryOwnerStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.ResultShaping;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.YTDBMatchPlanStep;
import com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.apache.tinkerpop.gremlin.process.traversal.Step;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.TraversalStrategies;
import org.apache.tinkerpop.gremlin.process.traversal.TraversalStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.DefaultGraphTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__;
import org.apache.tinkerpop.gremlin.process.traversal.step.TraversalParent;
import org.apache.tinkerpop.gremlin.process.traversal.step.branch.OptionalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.branch.RepeatStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.sideEffect.InjectStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.util.EmptyStep;
import org.apache.tinkerpop.gremlin.process.traversal.util.DefaultTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.util.DefaultTraversal.PartialAccess;
import org.apache.tinkerpop.gremlin.process.traversal.util.DefaultTraversalStrategies;
import org.apache.tinkerpop.gremlin.process.traversal.util.FastNoSuchElementException;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.junit.Test;

public class MixedMatchInstallationTest {

  private static final PrivateCandidatePreparation.Boundary ELEMENT =
      new PrivateCandidatePreparation.Boundary("element", BoundaryOutputType.ELEMENT,
          Vertex.class, ResultShaping.NONE);

  @Test
  public void directInstallLosesToResetBeforeAnySpliceOnEitherThread() {
    var root = root();
    root.mutations.clear();
    doAnswer(call -> {
      rejectOnBothThreads(() -> tryInstall(root));
      assertThat(root.mutations).isEmpty();
      return call.callRealMethod();
    }).when(root.source).reset();

    root.reset();
    assertThat(root.isLocked()).isFalse();
    assertThat(root.getStartStep()).isSameAs(root.source);
  }

  @Test
  public void directInstallRejectsResetAndRecursiveInstallBeforeTheirCallbacks() {
    var root = root();
    var plan = mock(InternalExecutionPlan.class);
    root.mutations.clear();
    root.beforeRemove = () -> {
      rejectOnBothThreads(root::reset);
      rejectOnBothThreads(() -> tryInstall(root));
      verify(root.source, never()).reset();
      assertThat(root.mutations).isEmpty();
      assertTerminalsRefused(root);
    };
    try (var prepared = selected(root, plan)) {
      assertThat(MixedMatchInstallation.install(root, prepared)).isEqualTo(INSTALLED);
    }
    assertThat(assertThrows(IllegalStateException.class, root::reset))
        .hasMessageContaining("fresh traversal");
    verify(root.source, never()).reset();
    verify(plan, never()).start();
    ((YTDBMatchPlanStep<?, ?>) root.getStartStep()).close();
  }

  @Test
  public void firstUnlockedIterateLosingToResetCannotWriteDiscard() {
    var root = root();
    var original = List.copyOf(root.getSteps());
    var bytecode = root.getBytecode().clone();
    root.mutations.clear();
    doAnswer(call -> {
      rejectOnBothThreads(root::iterate);
      assertThat(root.getBytecode()).as("losing iterate discard bytecode").isEqualTo(bytecode);
      assertThat(root.mutations).isEmpty();
      assertTopology(root, original);
      assertThat(root.closeCalls).isZero();
      assertThat(root.isClosed()).isFalse();
      assertNoNativePull(root);
      assertTerminalsRefused(root);
      return call.callRealMethod();
    }).when(root.source).reset();
    root.reset();
  }

  @Test
  public void terminalsLosingToPreparationCannotTakeCleanupOwnership() throws Exception {
    var root = new FaultRoot();
    root.source = spy(new InjectStep<>(root, "value"));
    var suffix = spy(new OptionalStep<>(root, __.<String>is("value").asAdmin()));
    root.addStep(root.source).addStep(suffix);
    root.as("retained");
    // Exercise the unlocked strategy overlap on the native topology.
    var plan = mock(InternalExecutionPlan.class);
    root.duringOrderedProvider(() -> {
      assertTerminalsRefused(root);
      try (var factory = mockStatic(YTDBMatchPlanStep.class, call -> {
        var result = call.callRealMethod();
        return result instanceof YTDBMatchPlanStep<?, ?> boundary ? spy(boundary) : result;
      }); var prepared = selected(root, plan)) {
        assertThat(MixedMatchInstallation.install(root, prepared)).isEqualTo(INSTALLED);
      }
      // Supply the first-use claim so the unstarted mock plan has a real close witness.
      ((YTDBMatchPlanStep<?, ?>) root.getStartStep())
          .bindPartialStartup(mock(PartialQueryStartup.class));
    });
    root.afterLock = () -> {
      assertThat(root.isLocked()).isTrue();
      assertThat(root.getEndStep()).isInstanceOf(MixedQueryOwnerStep.class);
      var boundary = (YTDBMatchPlanStep<?, ?>) root.getStartStep();
      assertThat(boundary.getPlan()).isSameAs(plan);
      assertThat(boundary.getNextStep()).isSameAs(suffix);
      // The winning thread stays in preparation until the overlapping terminals return.
      assertTerminalsRefused(root);
      verify(boundary, never()).next();
      verify(boundary, never()).hasNext();
      verify(boundary, never()).close();
      verify(suffix, never()).next();
      verify(suffix, never()).hasNext();
      verify(plan, never()).start();
      verify(plan, never()).close();
    };
    root.applyStrategies();
    assertThat(root.closeCalls).isZero();
    root.close();
    assertThat(root.closeCalls).isOne();
    assertDisposedWithoutOpening(plan);
  }

  private static void assertTerminalsRefused(FaultRoot root) {
    var original = List.copyOf(root.getSteps());
    var bytecode = root.getBytecode().clone();
    var mutations = List.copyOf(root.mutations);
    var output = new ArrayList<String>();
    for (Runnable attempt : List.<Runnable>of(() -> root.fill(output),
        () -> root.forEachRemaining(output::add),
        () -> root.forEachRemaining(String.class, output::add), root::iterate)) {
      rejectOnBothThreads(attempt);
      assertThat(root.closeCalls).as("losing terminal virtual close callbacks").isZero();
      assertThat(root.isClosed()).isFalse();
      assertThat(output).isEmpty();
      assertThat(root.getBytecode()).isEqualTo(bytecode);
      assertThat(root.mutations).containsExactlyElementsOf(mutations);
      assertLinks(root, original);
      assertNoNativePull(root);
    }
  }

  @Test
  public void winningIterateRejectsResetAtDiscardAndPreparationWithoutLendingAtDiscard() {
    var root = root();
    root.mutations.clear();
    int instructions = root.getBytecode().getStepInstructions().size();
    Runnable rejectReset = () -> {
      rejectOnBothThreads(root::reset);
      verify(root.source, never()).reset();
    };
    root.beforeDiscard = () -> {
      rejectReset.run();
      rejectOnBothThreads(() -> PartialAccess.installPartial(root, () -> {
        throw new AssertionError("discard cannot lend install admission");
      }, INSTALLED));
      assertThat(root.mutations).isEmpty();
    };
    root.duringStrategies(() -> {
      rejectReset.run();
      assertThat(root.getBytecode().getStepInstructions()).hasSize(instructions + 1);
      assertThat(root.mutations).containsExactly(new Mutation(true, 2, root.getEndStep()));
    });
    assertThat(root.iterate()).isSameAs(root);
    assertThat(root.closeCalls).isEqualTo(1);
  }

  @Test
  public void admittedFillClosesWhenPreparationLetsNestedResetRefusalEscape() {
    var root = root();
    root.duringStrategies(root::reset);
    assertThat(assertThrows(IllegalStateException.class, root::toList))
        .hasMessageContaining("in progress");
    verify(root.source, never()).reset();
    assertNoNativePull(root);
    assertThat(root.closeCalls).isEqualTo(1);
    assertThat(root.isClosed()).isTrue();
    root.reset();
    verify(root.source).reset();
  }

  @Test
  public void firstNativeReadReleasesBeforePullAndStaleCleanupCannotClearNewOwner() {
    var root = root();
    var entered = new CompletableFuture<Void>();
    var release = new CompletableFuture<Void>();
    var installer = new CompletableFuture<CompletableFuture<Void>>();
    root.map(row -> {
      installer.complete(CompletableFuture.runAsync(() -> PartialAccess.installPartial(root, () -> {
        entered.complete(null);
        release.orTimeout(5, TimeUnit.SECONDS).join();
        return null;
      }, new Object())));
      entered.orTimeout(5, TimeUnit.SECONDS).join();
      return row.get();
    });
    var output = new ArrayList<String>();
    try {
      root.forEachRemaining(row -> {
        assertThrows(IllegalStateException.class, root::reset);
        verify(root.source, never()).reset();
        output.add(row);
      });
      assertThat(output).containsExactly("value");
    } finally {
      release.complete(null);
      installer.thenCompose(future -> future).orTimeout(5, TimeUnit.SECONDS).join();
    }
    root.reset();
    verify(root.source).reset();
  }

  @Test
  public void explicitConsumersKeepVirtualOrderButOnlyOuterCloseCanResetAfterBypass() {
    for (boolean typed : List.of(false, true)) {
      var root = new EarlyExhaustionRoot();
      PartialAccess.enablePartialPreparation(root);
      assertThat(assertThrows(RuntimeException.class, () -> root.consume(typed, unexpected -> {
        throw new AssertionError(unexpected);
      }))).hasCauseInstanceOf(IllegalStateException.class);
      assertThat(root.events).containsExactly("next", "prepare", "close", "close", "reset");
      assertThat(root.isLocked()).isFalse();
      assertThat(root.isClosed()).isTrue();
    }
  }

  @Test
  public void explicitConsumersDelegateAndExhaustForBoundAndUnboundRoots() {
    class Root extends DefaultTraversal<String, String> implements ExplicitConsumer {
    }
    for (boolean bound : List.of(false, true)) {
      for (boolean typed : List.of(false, true)) {
        var root = new Root();
        root.addStep(new InjectStep<>(root, "native"));
        if (bound) {
          PartialAccess.enablePartialPreparation(root);
        }
        var output = new ArrayList<String>();
        root.consume(typed, output::add);
        root.consume(typed, output::add);
        assertThat(output).containsExactly("native");
        assertThat(root.isClosed()).isTrue();
      }
    }
  }

  private interface ExplicitConsumer extends Traversal.Admin<String, String> {

    default void consume(boolean typed, Consumer<String> consumer) {
      if (typed) {
        Traversal.Admin.super.forEachRemaining(String.class, consumer);
      } else {
        Traversal.Admin.super.forEachRemaining(consumer);
      }
    }
  }

  private static final class EarlyExhaustionRoot extends DefaultTraversal<String, String>
      implements ExplicitConsumer {

    final List<String> events = new ArrayList<>();

    @Override
    public String next() {
      events.add("next");
      return super.next();
    }

    @Override
    public void applyStrategies() {
      events.add("prepare");
      // Exhaust before the concrete preparation can consume a terminal handoff.
      throw FastNoSuchElementException.instance();
    }

    @Override
    public void close() throws Exception {
      events.add("close");
      reset();
      events.add("reset");
      super.close();
    }
  }

  private static void tryInstall(FaultRoot root) {
    var plan = mock(InternalExecutionPlan.class);
    try (var prepared = selected(root, plan)) {
      MixedMatchInstallation.install(root, prepared);
    } finally {
      assertDisposedWithoutOpening(plan);
    }
  }

  private static void rejectOnBothThreads(Runnable attempt) {
    assertThrows(IllegalStateException.class, attempt::run);
    try {
      CompletableFuture.runAsync(() -> assertThrows(IllegalStateException.class, attempt::run))
          .get(5, TimeUnit.SECONDS);
    } catch (Exception failure) {
      throw new AssertionError("Overlapping operation did not reject", failure);
    }
  }

  @Test
  public void rejectedOutcomesLeaveNativeStepsUntouchedAndReleaseAnyPlanOnce() {
    var root = root();
    checkRefusal(root, root, PrivatePrefixDiscovery.Reason.FULL_SUPPORTED, 2, ELEMENT,
        mock(InternalExecutionPlan.class), NOT_SELECTED);
    checkRefusal(root, root, PrivatePrefixDiscovery.Reason.COMPLETE_NATIVE, -1, null,
        null, NOT_SELECTED);
    checkRefusal(root, root(), PrivatePrefixDiscovery.Reason.SELECTED, 1, ELEMENT,
        mock(InternalExecutionPlan.class), WRONG_ROOT);
    checkRefusal(root, root, PrivatePrefixDiscovery.Reason.SELECTED, 2, ELEMENT,
        mock(InternalExecutionPlan.class), INVALID_EXTENT);
    checkRefusal(root, root, PrivatePrefixDiscovery.Reason.SELECTED, 0, ELEMENT,
        mock(InternalExecutionPlan.class), INVALID_EXTENT);
    checkRefusal(root, root, PrivatePrefixDiscovery.Reason.SELECTED, 1, ELEMENT,
        null, MixedMatchInstallation.Result.NO_PLAN);
    root.duringStrategies(() -> {
    });
    root.applyStrategies();
    assertThat(root.getEndStep()).isNotInstanceOf(MixedQueryOwnerStep.class);
    checkRefusal(root, root, PrivatePrefixDiscovery.Reason.SELECTED, 1, ELEMENT,
        mock(InternalExecutionPlan.class), LOCKED);
  }

  @Test
  public void nonElementListAndBulkingDescriptorsRefuseBeforeMutation() {
    var root = root();
    for (var boundary : List.of(
        new PrivateCandidatePreparation.Boundary("element", BoundaryOutputType.SCALAR,
            Vertex.class, ResultShaping.NONE),
        new PrivateCandidatePreparation.Boundary("element", BoundaryOutputType.ELEMENT,
            Vertex.class,
            ResultShaping.NONE.withListShapingOps(List.of(mock(ListShapingOp.class)))),
        new PrivateCandidatePreparation.Boundary("element", BoundaryOutputType.ELEMENT,
            Vertex.class, ResultShaping.NONE.withPropertyMapBulkingCapacity(3)))) {
      checkRefusal(root, root, PrivatePrefixDiscovery.Reason.SELECTED, 1, boundary,
          mock(InternalExecutionPlan.class), INCOMPATIBLE_BOUNDARY);
    }
  }

  @Test
  public void successfulSpliceOnlyRemovesThePrefixAndInsertsTheBoundary() {
    var root = root();
    var last = root.getEndStep();
    root.addStep(1, new InjectStep<>(root, "second"));
    var first = root.getStartStep();
    var second = root.getSteps().get(1);
    root.mutations.clear();
    var plan = mock(InternalExecutionPlan.class);
    try (var prepared = new PrivateCandidatePreparation.Prepared(root,
        PrivatePrefixDiscovery.Reason.SELECTED, 2, false, Map.of(), ELEMENT, plan, 0)) {
      assertThat(MixedMatchInstallation.install(root, prepared)).isEqualTo(INSTALLED);
    }
    var boundary = root.getStartStep();
    assertThat(boundary).isInstanceOf(YTDBMatchPlanStep.class);
    assertThat(root.getEndStep()).isSameAs(last);
    assertThat(root.mutations).containsExactly(
        new Mutation(false, 1, second), new Mutation(false, 0, first),
        new Mutation(true, 0, boundary));
    ((YTDBMatchPlanStep<?, ?>) boundary).close();
  }

  @Test
  public void recoveryPreservesTheActualParentOfAnIdentityModulator() {
    var root = new FaultRoot();
    PartialAccess.enablePartialPreparation(root);
    root.inject("value").valueMap().by();
    var parent = (TraversalParent) root.getEndStep();
    var child = parent.getLocalChildren().getFirst();
    var originalParent = child.getParent();
    assertThat(originalParent).isSameAs(EmptyStep.instance());
    var plan = mock(InternalExecutionPlan.class);
    root.fault = Fault.AFTER_REMOVE;
    try (var prepared = selected(root, plan)) {
      assertThat(MixedMatchInstallation.install(root, prepared)).isEqualTo(RESTORED);
    }
    assertThat(parent.getLocalChildren().getFirst()).isSameAs(child);
    assertThat(child.getParent()).isSameAs(originalParent);
    assertDisposedWithoutOpening(plan);
  }

  @Test
  public void disposalFailureCannotReplaceAFatalMutationError() {
    for (boolean suppression : List.of(false, true)) {
      var root = root();
      var plan = mock(InternalExecutionPlan.class);
      root.fault = Fault.BEFORE_REMOVE;
      root.fatal = new Error("mutation", null, suppression, true) {
      };
      doThrow(root.secondary).when(plan).close();
      try (var prepared = selected(root, plan)) {
        assertThat(assertThrows(Error.class, () -> MixedMatchInstallation.install(root, prepared)))
            .isSameAs(root.fatal);
      }
      assertThat(root.fatal.getSuppressed())
          .containsExactly(suppression ? new Throwable[] {root.secondary} : new Throwable[0]);
      assertNoNativePull(root);
      assertDisposedWithoutOpening(plan);
    }
  }

  @Test
  public void incompleteRecoveryCannotLookLikeExhaustionToTerminal() {
    for (var damage : List.of(Damage.THROWING, Damage.NONE)) {
      var root = root(false);
      var plan = mock(InternalExecutionPlan.class);
      root.fault = Fault.AFTER_REMOVE;
      root.primary = new NoSuchElementException("mutation");
      root.damage = damage;
      if (damage == Damage.NONE) {
        doThrow(root.secondary).when(plan).close();
      }
      root.duringOrderedProvider(() -> {
        try (var prepared = selected(root, plan)) {
          MixedMatchInstallation.install(root, prepared);
        }
      });
      var failure = assertThrows(IllegalStateException.class, root::toList);
      assertThat(failure).hasCause(root.primary);
      assertThat(failure.getSuppressed()).containsExactly(root.secondary);
      assertNoNativePull(root);
      assertDisposedWithoutOpening(plan);
    }
  }

  @Test
  public void strategyCatchingDamagedInstallCannotReadOrResumeNativePreparation() {
    var root = root(false);
    var plan = mock(InternalExecutionPlan.class);
    root.fault = Fault.AFTER_REMOVE;
    root.damage = Damage.THROWING;
    root.duringOrderedProvider(() -> {
      try (var prepared = selected(root, plan)) {
        assertThat(assertThrows(IllegalStateException.class,
            () -> MixedMatchInstallation.install(root, prepared))).isSameAs(root.primary);
      }
      assertThrows(IllegalStateException.class, root::hasNext);
      assertThrows(IllegalStateException.class, root::next);
    });

    assertThat(assertThrows(IllegalStateException.class, root::next)).hasCause(root.primary);
    assertThat(root.isLocked()).isFalse();
    assertThat(assertThrows(IllegalStateException.class, root::nextTraverser))
        .hasCause(root.primary);
    assertThrows(IllegalStateException.class, root::reset);
    assertNoNativePull(root);
    verify(root.source, never()).reset();
    assertDisposedWithoutOpening(plan);
  }

  @Test
  public void caughtBusyAdoptionDuringSplicePreventsPullAndTransfer() throws Exception {
    var root = new FaultRoot();
    root.source = spy(new InjectStep<>(root, "value"));
    var child = __.<String>is("value").asAdmin();
    var suffix = spy(new OptionalStep<>(root, child));
    root.addStep(root.source).addStep(suffix);
    var provider = spy(GremlinToMatchStrategy.instance());
    var sideEffects = root.getSideEffects();
    sideEffects.register("childOnly", () -> "value", null);
    var receiver = new RepeatStep<String>(new DefaultTraversal<>());
    var refusals = new ArrayList<IllegalStateException>();
    var plan = mock(InternalExecutionPlan.class);
    var startup = mock(PartialQueryStartup.class);
    root.mutations.clear();
    root.beforeRemove = () -> {
      var refusal =
          assertThrows(IllegalStateException.class, () -> receiver.setRepeatTraversal(root));
      assertThat(refusal).hasMessageContaining(
          "Cannot adopt this partial traversal during preparation or reset. Use a fresh traversal.");
      refusals.add(refusal);
      assertThat(receiver.getGlobalChildren()).isEmpty();
      assertThat(receiver.getTraversal().getSideEffects().keys()).isEmpty();
      assertThat(root.getSideEffects()).isSameAs(sideEffects);
      assertThat(root.mutations).isEmpty();
      assertLinks(root, List.of(root.source, suffix));
      assertThat(child.getParent()).isSameAs(suffix);
    };
    root.duringOrderedProvider(provider, () -> {
      try (var prepared = selected(root, plan)) {
        assertThat(MixedMatchInstallation.install(root, prepared)).isEqualTo(INSTALLED);
      }
      var boundary = (YTDBMatchPlanStep<?, ?>) root.getStartStep();
      assertLinks(root, List.of(boundary, suffix));
      assertThat(suffix.getLocalChildren().getFirst()).isSameAs(child);
      assertThat(child.getParent()).isSameAs(suffix);
      // Observe first use and release on the exact boundary that the splice installed.
      boundary.bindPartialStartup(startup);
      verify(plan, never()).close();
    });
    var failure = assertThrows(IllegalStateException.class, root::applyStrategies);
    // Observe the provider that ran the splice, not a later strategy that never ran on the root.
    verify(provider, never()).apply(same(child));
    assertThat(failure.getCause()).isSameAs(refusals.getFirst());
    assertThat(root.isLocked()).isFalse();
    for (Runnable read : List.<Runnable>of(root::next, root::nextTraverser, root::hasNext)) {
      assertThat(assertThrows(IllegalStateException.class, read::run).getCause()).isSameAs(failure);
    }
    assertThat(root.isClosed()).isFalse();
    assertThat(root.closeCalls).isZero();
    verifyNoInteractions(startup);
    verify(suffix, never()).hasNext();
    verify(suffix, never()).next();
    assertNoNativePull(root);
    assertDisposedWithoutOpening(plan);
    root.close();
    assertDisposedWithoutOpening(plan);
  }

  @Test
  public void healthySpliceDispatchesTheProviderToTheExactRetainedChild() throws Exception {
    try (var root = root(false)) {
      var suffix = (TraversalParent) root.getEndStep();
      var child = suffix.getLocalChildren().getFirst();
      var provider = spy(GremlinToMatchStrategy.instance());
      var plan = mock(InternalExecutionPlan.class);
      root.duringOrderedProvider(provider, () -> {
        try (var prepared = selected(root, plan)) {
          assertThat(MixedMatchInstallation.install(root, prepared)).isEqualTo(INSTALLED);
        }
      });

      root.applyStrategies();

      verify(provider).apply(same(child));
      assertThat(root.isLocked()).isTrue();
    }
  }

  /**
   * A splice fault after the prefix is removed restores the same root inside the ordered
   * provider. The first pull then runs those restored native steps, without reset, clone or a
   * second preparation. Both switches still refuse reset before any step effect. Turning the
   * global switch off samples only that switch and allows reset. The restored steps stay the
   * original native steps, and the unstarted plan stays closed.
   */
  @Test
  public void restoredSpliceContinuesNativeOnTheSameRootWithoutAnotherPreparation() {
    var root = root(false);
    var original = List.copyOf(root.getSteps());
    var plan = mock(InternalExecutionPlan.class);
    root.fault = Fault.AFTER_REMOVE;
    var samples = new ArrayList<String>();
    boolean[] globalOn = {true};
    boolean[] partialOn = {true};
    int[] preparations = {0};
    var provider = GremlinToMatchStrategy.instance();
    root.setStrategies(new DefaultTraversalStrategies().addStrategies(provider));
    PartialAccess.bindGeneratedRoot(root, provider, admin -> {
      preparations[0]++;
      assertThat(admin).isSameAs(root);
      if (!globalOn[0] || !partialOn[0]) {
        return;
      }
      try (var prepared = selected(root, plan)) {
        assertThat(MixedMatchInstallation.install(admin, prepared)).isEqualTo(RESTORED);
      }
    }, () -> {
      samples.add("full");
      if (!globalOn[0]) {
        return;
      }
      samples.add("partial");
      if (partialOn[0]) {
        throw new IllegalStateException(
            "Cannot reset traversal while both translation switches are on. Use a fresh traversal.");
      }
    });

    assertThat(root.toList()).containsExactly("value");
    assertThat(preparations[0]).isOne();
    assertThat(root.isLocked()).isTrue();
    assertTopology(root, original);
    assertDisposedWithoutOpening(plan);
    verify(root.source, never()).reset();

    samples.clear();
    assertThat(assertThrows(IllegalStateException.class, root::reset))
        .hasMessageContaining("both translation switches");
    assertThat(samples).containsExactly("full", "partial");
    verify(root.source, never()).reset();
    assertThat(preparations[0]).isOne();

    globalOn[0] = false;
    samples.clear();
    root.reset();
    assertThat(samples).containsExactly("full");
    verify(root.source).reset();
    assertTopology(root, original);

    globalOn[0] = true;
    partialOn[0] = false;
    samples.clear();
    root.reset();
    assertThat(samples).containsExactly("full", "partial");
    assertThat(root.getSteps()).containsExactlyElementsOf(original);
    assertThat(preparations[0]).isOne();
    verify(plan, never()).start();
  }

  @Test
  public void removalAndInsertionFaultsRestoreBeforeReturningToNativeExecution() {
    for (var fault : Fault.values()) {
      var root = root();
      var original = List.copyOf(root.getSteps());
      var plan = mock(InternalExecutionPlan.class);
      root.fault = fault;
      try (var prepared = selected(root, plan)) {
        assertThat(MixedMatchInstallation.install(root, prepared)).isEqualTo(RESTORED);
      }
      assertThat(root.fired).isTrue();
      assertTopology(root, original);
      assertDisposedWithoutOpening(plan);
      assertNoNativePull(root);
      root.reset();
      assertThat(root.isLocked()).isFalse();
      verify(root.source).reset();
      root.duringStrategies(() -> {
      });
      root.applyStrategies();
      assertTopology(root, original);
      assertThat(root.toList()).containsExactly("value");
      verify(root.source).next();
    }
  }

  @Test
  public void failedOwnerInsertionReleasesWithoutOpeningAndPoisonsTheRoot() {
    var root = root();
    var plan = mock(InternalExecutionPlan.class);
    var failure = new NoSuchElementException("owner insertion");
    var disposal = new IllegalArgumentException("plan disposal");
    doThrow(disposal).when(plan).close();
    try (var prepared = selected(root, plan)) {
      assertThat(MixedMatchInstallation.install(root, prepared)).isEqualTo(INSTALLED);
    }
    root.duringStrategies(() -> {
    });
    root.ownerInsertionFailure = failure;

    var reported = assertThrows(IllegalStateException.class, root::hasNext);
    assertThat(reported.getCause()).isSameAs(failure);
    assertThat(reported.getSuppressed()).containsExactly(disposal);
    assertThat(root.isLocked()).isFalse();
    assertThat(assertThrows(IllegalStateException.class, root::next).getCause())
        .isSameAs(failure);
    assertThat(assertThrows(IllegalStateException.class, root::reset).getCause())
        .isSameAs(failure);
    verify(root.source, never()).reset();
    assertDisposedWithoutOpening(plan);
    assertNoNativePull(root);
  }

  @Test
  public void silentAndThrowingRestorationDamageKeepTheMutationFailurePrimary() {
    for (var damage : List.of(Damage.SILENT, Damage.THROWING)) {
      var root = root();
      var plan = mock(InternalExecutionPlan.class);
      root.fault = Fault.AFTER_INSERT;
      root.damage = damage;
      try (var prepared = selected(root, plan)) {
        assertThat(assertThrows(RuntimeException.class,
            () -> MixedMatchInstallation.install(root, prepared))).isSameAs(root.primary);
      }
      assertThat(root.fired).isTrue();
      assertThat(root.damageFired).isTrue();
      assertThat(root.primary.getSuppressed()).hasSize(1);
      if (damage == Damage.THROWING) {
        assertThat(root.primary.getSuppressed()[0]).isSameAs(root.secondary);
      } else {
        assertThat(root.primary.getSuppressed()[0])
            .hasMessage("Native step relationships were not restored");
      }
      assertNoNativePull(root);
      assertDisposedWithoutOpening(plan);
    }
  }

  @Test
  public void disposalFailureAfterRestorationFailsEvenWithoutPrimarySuppression() {
    for (boolean suppression : List.of(true, false)) {
      var root = root();
      var original = List.copyOf(root.getSteps());
      var plan = mock(InternalExecutionPlan.class);
      root.fault = Fault.AFTER_REMOVE;
      root.primary = new RuntimeException("mutation", null, suppression, true) {
      };
      doThrow(root.secondary).when(plan).close();
      try (var prepared = selected(root, plan)) {
        var failure = assertThrows(RuntimeException.class,
            () -> MixedMatchInstallation.install(root, prepared));
        if (suppression) {
          assertThat(failure).isSameAs(root.primary);
        } else {
          assertThat(failure).hasCause(root.primary);
        }
        assertThat(failure.getSuppressed()).containsExactly(root.secondary);
      }
      assertThat(root.fired).isTrue();
      assertTopology(root, original);
      assertNoNativePull(root);
      assertDisposedWithoutOpening(plan);
    }
  }

  private static void assertNoNativePull(FaultRoot root) {
    verify(root.source, never()).hasNext();
    verify(root.source, never()).next();
  }

  private static void checkRefusal(FaultRoot root, FaultRoot owner,
      PrivatePrefixDiscovery.Reason reason, int extent,
      PrivateCandidatePreparation.Boundary boundary,
      InternalExecutionPlan plan, MixedMatchInstallation.Result result) {
    var original = List.copyOf(root.getSteps());
    root.mutations.clear();
    try (var prepared = new PrivateCandidatePreparation.Prepared(owner, reason, extent, false,
        Map.of(), boundary, plan, 0)) {
      assertThat(MixedMatchInstallation.install(root, prepared)).isEqualTo(result);
    }
    assertTopology(root, original);
    assertThat(root.mutations).isEmpty();
    if (plan != null) {
      assertDisposedWithoutOpening(plan);
    }
  }

  private static FaultRoot root() {
    return root(true);
  }

  private static FaultRoot root(boolean bind) {
    var root = new FaultRoot();
    root.source = spy(new InjectStep<>(root, "value"));
    root.addStep(root.source);
    root.optional(__.is("value")).as("retained");
    if (bind) {
      PartialAccess.enablePartialPreparation(root);
    }
    return root;
  }

  private static PrivateCandidatePreparation.Prepared selected(FaultRoot root,
      InternalExecutionPlan plan) {
    return new PrivateCandidatePreparation.Prepared(root, PrivatePrefixDiscovery.Reason.SELECTED,
        1, false, Map.of(), ELEMENT, plan, 0);
  }

  private static void assertTopology(FaultRoot root, List<Step> original) {
    assertLinks(root, original);
    assertThat(root.getEndStep().getLabels()).containsExactly("retained");
    var child = ((TraversalParent) root.getEndStep()).getLocalChildren().getFirst();
    assertThat(child.getParent()).isSameAs(root.getEndStep());
    assertThat(MixedMatchInstallation.suppressesDescendant(child)).isFalse();
  }

  private static void assertLinks(FaultRoot root, List<Step> original) {
    assertThat(root.getSteps()).hasSize(original.size());
    assertThat(root.getParent()).isSameAs(EmptyStep.instance());
    for (int i = 0; i < original.size(); i++) {
      var step = original.get(i);
      assertThat(root.getSteps().get(i)).isSameAs(step);
      assertThat(step.getTraversal()).isSameAs(root);
      assertThat(step.getPreviousStep())
          .isSameAs(i == 0 ? EmptyStep.instance() : original.get(i - 1));
      assertThat(step.getNextStep())
          .isSameAs(i + 1 == original.size() ? EmptyStep.instance() : original.get(i + 1));
    }
  }

  private static void assertDisposedWithoutOpening(InternalExecutionPlan plan) {
    verify(plan).close();
    verify(plan, never()).start();
  }

  private enum Fault {
    BEFORE_REMOVE, AFTER_REMOVE, BEFORE_INSERT, AFTER_INSERT
  }

  private enum Damage {
    NONE, SILENT, THROWING
  }

  private record Mutation(boolean add, int index, Step<?, ?> step) {

  }

  private static final class FaultRoot extends DefaultGraphTraversal<String, String> {

    final List<Mutation> mutations = new ArrayList<>();
    InjectStep<String> source;
    Runnable beforeRemove;
    Runnable beforeDiscard = () -> {
    };
    Runnable afterLock = () -> {
    };
    int closeCalls;

    @Override
    public GraphTraversal<String, String> discard() {
      beforeDiscard.run();
      return super.discard();
    }

    @Override
    public void lock() {
      super.lock();
      afterLock.run();
    }

    @Override
    public void close() throws Exception {
      closeCalls++;
      super.close();
    }

    Error fatal;
    Fault fault;
    Damage damage = Damage.NONE;
    boolean fired;
    boolean damageFired;
    RuntimeException primary = new IllegalStateException("mutation");
    RuntimeException ownerInsertionFailure;
    final RuntimeException secondary = new IllegalStateException("secondary");

    void duringOrderedProvider(Runnable callback) {
      duringOrderedProvider(GremlinToMatchStrategy.instance(), callback);
    }

    void duringOrderedProvider(GremlinToMatchStrategy provider, Runnable callback) {
      setStrategies(new DefaultTraversalStrategies().addStrategies(provider));
      GremlinToMatchStrategy.InactivePartial.bind(this, provider, root -> callback.run());
    }

    void duringStrategies(Runnable callback) {
      var strategies = mock(TraversalStrategies.class);
      TraversalStrategy<?> strategy = mock(TraversalStrategy.class);
      doAnswer(ignored -> {
        callback.run();
        return null;
      }).when(strategy).apply(this);
      when(strategies.iterator()).thenAnswer(ignored -> List.of(strategy).iterator());
      setStrategies(strategies);
    }

    @Override
    public <S, E> Traversal.Admin<S, E> removeStep(int index) {
      if (beforeRemove != null) {
        beforeRemove.run();
      }
      mutations.add(new Mutation(false, index, getSteps().get(index)));
      trip(Fault.BEFORE_REMOVE);
      var result = super.<S, E>removeStep(index);
      trip(Fault.AFTER_REMOVE);
      return result;
    }

    @Override
    public <S, E> Traversal.Admin<S, E> addStep(int index, Step<?, ?> step) {
      mutations.add(new Mutation(true, index, step));
      if (step instanceof MixedQueryOwnerStep<?> && ownerInsertionFailure != null) {
        super.addStep(index, step);
        throw ownerInsertionFailure;
      }
      if (step instanceof YTDBMatchPlanStep<?, ?>) {
        trip(Fault.BEFORE_INSERT);
        var result = super.<S, E>addStep(index, step);
        trip(Fault.AFTER_INSERT);
        return result;
      }
      if (fired && !damageFired && damage != Damage.NONE) {
        damageFired = true;
        if (damage == Damage.THROWING) {
          throw secondary;
        }
        var result = super.<S, E>addStep(index, step);
        step.setPreviousStep(null);
        return result;
      }
      return super.addStep(index, step);
    }

    private void trip(Fault point) {
      if (fault == point && !fired) {
        fired = true;
        if (fatal != null) {
          throw fatal;
        }
        throw primary;
      }
    }
  }
}
