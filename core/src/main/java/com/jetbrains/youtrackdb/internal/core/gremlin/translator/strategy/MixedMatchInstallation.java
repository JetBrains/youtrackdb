package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.BoundaryOutputType;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.MixedQueryOwnerStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.ResultShaping;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.YTDBMatchPlanStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.YTDBStrategyUtil;
import com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.stream.Stream;
import org.apache.tinkerpop.gremlin.process.traversal.Step;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.step.TraversalParent;
import org.apache.tinkerpop.gremlin.process.traversal.step.util.EmptyStep;
import org.apache.tinkerpop.gremlin.process.traversal.util.DefaultTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.util.DefaultTraversal.PartialAccess;
import org.apache.tinkerpop.gremlin.structure.Edge;
import org.apache.tinkerpop.gremlin.structure.Vertex;

/** Installs a prepared element prefix and leaves the native suffix in place. */
final class MixedMatchInstallation {

  enum Result {
    INSTALLED, NOT_SELECTED, WRONG_ROOT, LOCKED, INVALID_EXTENT, NO_PLAN, INCOMPATIBLE_BOUNDARY, RESTORED
  }

  private static final DefaultTraversal.PartialFinalizer FINALIZER =
      new DefaultTraversal.PartialFinalizer() {
        @Override
        public void attach(DefaultTraversal<?, ?> root, Step<?, ?> boundary) {
          if (root.getStartStep() != boundary || root.getEndStep() == boundary) {
            throw new IllegalStateException("Expected a mixed boundary followed by native steps");
          }
          var suffix = root.getEndStep();
          var owner = new MixedQueryOwnerStep<>(root, (YTDBMatchPlanStep<?, ?>) boundary);
          root.addStep(owner);
          if (root.getEndStep() != owner || owner.getPreviousStep() != suffix
              || suffix.getNextStep() != owner) {
            throw new IllegalStateException("Mixed query owner was not attached to the suffix");
          }
        }

        @Override
        public void abort(Step<?, ?> boundary) {
          // Only failed preparation reaches here. No pull has acquired the plan.
          ((YTDBMatchPlanStep<?, ?>) boundary).abortMixedInstallation();
        }

        @Override
        public void verifyCopy(DefaultTraversal<?, ?> copy, Step<?, ?> original,
            Step<?, ?> boundary) {
          var source = (YTDBMatchPlanStep<?, ?>) original;
          if (!(boundary instanceof YTDBMatchPlanStep<?, ?> mixed) || mixed == source
              || !mixed.isMixedBoundary() || mixed.getTraversal() != copy
              || mixed.getPlan() == null || mixed.getPlan() == source.getPlan()) {
            throw new IllegalStateException("Expected an independent mixed boundary in the copy");
          }
          if (copy.isLocked()) {
            if (!(copy.getEndStep() instanceof MixedQueryOwnerStep<?> owner)) {
              throw new IllegalStateException("Expected a mixed query owner in the prepared copy");
            }
            owner.bindBoundary(mixed);
          }
          mixed.registerPartialOwnership();
        }

        @Override
        public DefaultTraversal.PartialPullStep<?> pullStep(DefaultTraversal<?, ?> root) {
          return ((MixedQueryOwnerStep<?>) root.getEndStep()).newPullStep();
        }

        @Override
        public void completePreparation(DefaultTraversal<?, ?> root) {
          ((MixedQueryOwnerStep<?>) root.getEndStep()).completePreparation();
        }
      };

  private MixedMatchInstallation() {
  }

  /** An unconfirmed root at the parent lookup bound does not supply suppression evidence. */
  static boolean suppressesDescendant(Traversal.Admin<?, ?> traversal) {
    var root = YTDBStrategyUtil.rootTraversal(traversal);
    return traversal != root && root.isRoot()
        && root.getStartStep() instanceof YTDBMatchPlanStep<?, ?> boundary
        && boundary.isMixedBoundary();
  }

  /**
   * The caller retains the prepared outcome if admission fails. Once admitted, the installer
   * releases the plan unless the new boundary takes ownership through a successful splice.
   */
  static Result install(Traversal.Admin<?, ?> root, PrivateCandidatePreparation.Prepared prepared) {
    GremlinTranslationMetrics.work(GremlinTranslationMetrics.Work.INSTALL);
    try {
      if (!(root instanceof DefaultTraversal<?, ?> traversal)) {
        throw new IllegalStateException("Mixed MATCH installation requires a default traversal");
      }
      return PartialAccess.installPartial(traversal, () -> installOwned(root, prepared),
          Result.INSTALLED,
          FINALIZER);
    } catch (NoSuchElementException failure) {
      // Gremlin terminal operations treat this exception as normal exhaustion.
      throw new IllegalStateException("Mixed MATCH installation failed", failure);
    }
  }

  private static Result installOwned(Traversal.Admin<?, ?> root,
      PrivateCandidatePreparation.Prepared prepared) {
    var plan = prepared.takePlan();
    Result refusal;
    YTDBMatchPlanStep<?, ?> boundary = null;
    List<StepState> original = null;
    try {
      refusal = refusal(root, prepared, plan);
      if (refusal == null) {
        boundary = createBoundary(root, prepared, plan);
        original = root.getSteps().stream().map(StepState::capture).toList();
      }
    } catch (RuntimeException | Error primary) {
      releaseAfterFailure(plan, primary);
      throw primary;
    }
    if (refusal != null) {
      if (plan != null) {
        plan.close();
      }
      return refusal;
    }

    try {
      // Leave the retained steps in place. Each removal shifts their references in the step list.
      for (int i = prepared.extent() - 1; i >= 0; i--) {
        root.removeStep(i);
      }
      root.addStep(0, boundary);
      if (root.getStartStep() != boundary) {
        throw new IllegalStateException("The mixed boundary was not installed");
      }
      if (prepared.startup() != null) {
        boundary.bindPartialStartup(prepared.startup());
      }
    } catch (RuntimeException primary) {
      try {
        restore(root, original);
      } catch (RuntimeException | Error secondary) {
        var failure = attach(primary, secondary);
        releaseAfterFailure(plan, failure);
        throw failure;
      }
      releaseAfterFailure(plan, primary);
      return Result.RESTORED;
    } catch (Error primary) {
      releaseAfterFailure(plan, primary);
      throw primary;
    }
    // Ownership moved to the boundary. Registration loss retires it without restoring native work.
    boundary.registerPartialOwnership();
    return Result.INSTALLED;
  }

  private static void releaseAfterFailure(InternalExecutionPlan plan, Throwable primary) {
    if (plan != null) {
      try {
        plan.close();
      } catch (RuntimeException | Error disposal) {
        throw attach(primary, disposal);
      }
    }
  }

  private static Result refusal(Traversal.Admin<?, ?> root,
      PrivateCandidatePreparation.Prepared prepared, InternalExecutionPlan plan) {
    if (prepared.reason() != PrivatePrefixDiscovery.Reason.SELECTED) {
      return Result.NOT_SELECTED;
    }
    if (!root.isRoot() || root != prepared.root()) {
      return Result.WRONG_ROOT;
    }
    if (root.isLocked()) {
      return Result.LOCKED;
    }
    if (prepared.extent() <= 0 || prepared.extent() >= root.getSteps().size()) {
      return Result.INVALID_EXTENT;
    }
    if (plan == null) {
      return Result.NO_PLAN;
    }
    var boundary = prepared.boundary();
    return boundary != null && compatible(boundary) ? null : Result.INCOMPATIBLE_BOUNDARY;
  }

  private static boolean compatible(PrivateCandidatePreparation.Boundary boundary) {
    var shaping = boundary.shaping();
    // Row distinctness is compatible with element projection. Map and list shaping are not.
    return boundary.outputType() == BoundaryOutputType.ELEMENT && !boundary.alias().isEmpty()
        && (Vertex.class.isAssignableFrom(boundary.returnClass())
            || Edge.class.isAssignableFrom(boundary.returnClass()))
        && shaping.equals(ResultShaping.NONE.withRowDedupAlias(shaping.rowDedupAlias()));
  }

  @SuppressWarnings({"rawtypes", "unchecked"})
  private static YTDBMatchPlanStep<?, ?> createBoundary(Traversal.Admin root,
      PrivateCandidatePreparation.Prepared prepared, InternalExecutionPlan plan) {
    var boundary = prepared.boundary();
    return YTDBMatchPlanStep.mixedBoundary(root, boundary.returnClass(), plan, boundary.alias(),
        prepared.bindings(), boundary.shaping());
  }

  private record ChildState(Traversal.Admin<?, ?> traversal, TraversalParent parent) {

  }

  private record StepState(Step<?, ?> step, Set<String> labels, List<ChildState> children) {

    static StepState capture(Step<?, ?> step) {
      // An identity modulator can report EmptyStep instead of its enclosing step.
      var children = childrenOf(step).stream()
          .map(child -> new ChildState(child, child.getParent())).toList();
      return new StepState(step, Set.copyOf(step.getLabels()), children);
    }

    private static List<Traversal.Admin<?, ?>> childrenOf(Step<?, ?> step) {
      if (step instanceof TraversalParent parent) {
        return Stream.<Traversal.Admin<?, ?>>concat(parent.getLocalChildren().stream(),
            parent.getGlobalChildren().stream()).toList();
      }
      return List.of();
    }

    boolean childrenRestored() {
      var current = childrenOf(step);
      if (current.size() != children.size()) {
        return false;
      }
      for (int i = 0; i < children.size(); i++) {
        var saved = children.get(i);
        if (current.get(i) != saved.traversal() || current.get(i).getParent() != saved.parent()) {
          return false;
        }
      }
      return true;
    }
  }

  private static void restore(Traversal.Admin<?, ?> root, List<StepState> original) {
    for (int i = root.getSteps().size() - 1; i >= 0; i--) {
      root.removeStep(i);
    }
    for (var state : original) {
      root.addStep(state.step());
    }
    if (!root.isRoot() || root.getSteps().size() != original.size()) {
      throw new IllegalStateException("Native root or step count was not restored");
    }
    for (int i = 0; i < original.size(); i++) {
      var state = original.get(i);
      var step = state.step();
      var previous = i == 0 ? EmptyStep.instance() : original.get(i - 1).step();
      var next = i + 1 == original.size() ? EmptyStep.instance() : original.get(i + 1).step();
      if (root.getSteps().get(i) != step || step.getTraversal() != root
          || step.getPreviousStep() != previous || step.getNextStep() != next
          || !state.labels().equals(step.getLabels()) || !state.childrenRestored()) {
        throw new IllegalStateException("Native step relationships were not restored");
      }
    }
  }

  private static RuntimeException attach(Throwable primary, Throwable secondary) {
    if (primary instanceof Error error) {
      if (primary != secondary) {
        error.addSuppressed(secondary);
      }
      throw error;
    }
    if (!(primary instanceof NoSuchElementException)) {
      if (primary == secondary) {
        return (RuntimeException) primary;
      }
      primary.addSuppressed(secondary);
      for (var suppressed : primary.getSuppressed()) {
        if (suppressed == secondary) {
          return (RuntimeException) primary;
        }
      }
    }
    var reported = new IllegalStateException("Mixed MATCH installation failed", primary);
    if (primary != secondary) {
      reported.addSuppressed(secondary);
    }
    return reported;
  }
}
