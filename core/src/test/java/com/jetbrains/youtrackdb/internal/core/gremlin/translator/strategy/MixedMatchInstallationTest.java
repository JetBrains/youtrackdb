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
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.BoundaryOutputType;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.ListShapingOp;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.ResultShaping;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.YTDBMatchPlanStep;
import com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import org.apache.tinkerpop.gremlin.process.traversal.Step;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.DefaultGraphTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__;
import org.apache.tinkerpop.gremlin.process.traversal.step.TraversalParent;
import org.apache.tinkerpop.gremlin.process.traversal.step.sideEffect.InjectStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.util.EmptyStep;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.junit.Test;

public class MixedMatchInstallationTest {

  private static final PrivateCandidatePreparation.Boundary ELEMENT =
      new PrivateCandidatePreparation.Boundary("element", BoundaryOutputType.ELEMENT,
          Vertex.class, ResultShaping.NONE);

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
    root.lock();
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
      var root = root();
      var plan = mock(InternalExecutionPlan.class);
      root.fault = Fault.AFTER_REMOVE;
      root.primary = new NoSuchElementException("mutation");
      root.damage = damage;
      if (damage == Damage.NONE) {
        doThrow(root.secondary).when(plan).close();
      }
      root.beforeStrategies = () -> {
        try (var prepared = selected(root, plan)) {
          MixedMatchInstallation.install(root, prepared);
        }
      };
      var failure = assertThrows(IllegalStateException.class, root::toList);
      assertThat(failure).hasCause(root.primary);
      assertThat(failure.getSuppressed()).containsExactly(root.secondary);
      assertNoNativePull(root);
      assertDisposedWithoutOpening(plan);
    }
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
      root.lock();
      assertThat(root.toList()).containsExactly("value");
      verify(root.source).next();
    }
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
    var root = new FaultRoot();
    root.source = spy(new InjectStep<>(root, "value"));
    root.addStep(root.source);
    root.optional(__.is("value")).as("retained");
    return root;
  }

  private static PrivateCandidatePreparation.Prepared selected(FaultRoot root,
      InternalExecutionPlan plan) {
    return new PrivateCandidatePreparation.Prepared(root, PrivatePrefixDiscovery.Reason.SELECTED,
        1, false, Map.of(), ELEMENT, plan, 0);
  }

  private static void assertTopology(FaultRoot root, List<Step> original) {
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
    assertThat(root.getEndStep().getLabels()).containsExactly("retained");
    var child = ((TraversalParent) root.getEndStep()).getLocalChildren().getFirst();
    assertThat(child.getParent()).isSameAs(root.getEndStep());
    assertThat(MixedMatchInstallation.suppressesDescendant(child)).isFalse();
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
    Runnable beforeStrategies;
    Error fatal;
    Fault fault;
    Damage damage = Damage.NONE;
    boolean fired;
    boolean damageFired;
    RuntimeException primary = new IllegalStateException("mutation");
    final RuntimeException secondary = new IllegalStateException("secondary");

    @Override
    public void applyStrategies() {
      if (beforeStrategies != null) {
        beforeStrategies.run();
      }
      super.applyStrategies();
    }

    @Override
    public <S, E> Traversal.Admin<S, E> removeStep(int index) {
      mutations.add(new Mutation(false, index, getSteps().get(index)));
      trip(Fault.BEFORE_REMOVE);
      var result = super.<S, E>removeStep(index);
      trip(Fault.AFTER_REMOVE);
      return result;
    }

    @Override
    public <S, E> Traversal.Admin<S, E> addStep(int index, Step<?, ?> step) {
      mutations.add(new Mutation(true, index, step));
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
