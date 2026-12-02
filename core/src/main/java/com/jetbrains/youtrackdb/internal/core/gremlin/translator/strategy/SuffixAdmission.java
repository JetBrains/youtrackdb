package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.BoundaryOutputType;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.ResultShaping;
import java.util.Map;
import javax.annotation.Nullable;
import org.apache.tinkerpop.gremlin.process.traversal.Step;
import org.apache.tinkerpop.gremlin.process.traversal.step.branch.LocalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.branch.OptionalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.AndStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.DedupGlobalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.HasStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.IsStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.NotStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.OrStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.PathFilterStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.RangeGlobalStepContract;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.SampleGlobalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.TailGlobalStepContract;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.TraversalFilterStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.CoalesceStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.CountGlobalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.DedupLocalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.EdgeOtherVertexStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.EdgeVertexStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.ElementMapStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.FoldStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.LoopsStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.MatchStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.NoOpBarrierStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.OrderGlobalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.OrderLocalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.PathStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.PropertiesStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.PropertyMapStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.RangeLocalStepContract;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.ReverseStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.SackStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.SampleLocalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.TailLocalStepContract;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.TraversalSelectStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.UnfoldStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.VertexStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.sideEffect.ProfileSideEffectStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.sideEffect.SideEffectCapStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.util.ReducingBarrierStep;

/** Positive inventory for native execution after a bulk-one element boundary. */
final class SuffixAdmission {

  static final Map<Class<?>, String> KINDS = Map.ofEntries(
      Map.entry(PropertiesStep.class, "Read each requested property with the input bulk"),
      Map.entry(PropertyMapStep.class, "Build a current-element map with the input bulk"),
      Map.entry(ElementMapStep.class, "Build a current-element map with the input bulk"),
      Map.entry(HasStep.class, "Keep or drop all occurrences by current element"),
      Map.entry(IsStep.class, "Keep or drop all occurrences by current value"),
      Map.entry(TraversalFilterStep.class, "Test a reset bulk-one child for existence"),
      Map.entry(NotStep.class, "Test a reset bulk-one child for absence"),
      Map.entry(AndStep.class, "Test each required child with a reset bulk-one start"),
      Map.entry(OrStep.class, "Test alternatives with reset bulk-one starts"),
      Map.entry(VertexStep.class, "Follow current-vertex links with the input bulk"),
      Map.entry(EdgeVertexStep.class, "Follow fixed current-edge endpoints with the input bulk"),
      Map.entry(OptionalStep.class, "Reset a child with the input bulk and require no reduction"),
      Map.entry(CoalesceStep.class, "Try reset bulk-one children and restore the input bulk"),
      Map.entry(LocalStep.class, "Reset the child for each logical input occurrence"),
      Map.entry(NoOpBarrierStep.class, "Regroup occurrences without changing their counts"),
      Map.entry(CountGlobalStep.class, "Sum logical occurrences at the suffix root"));

  static boolean sort(Step<?, ?> step) {
    return step.getClass() == OrderGlobalStep.class || step.getClass() == OrderLocalStep.class;
  }

  static boolean position(Step<?, ?> step) {
    Class<?> type = step.getClass();
    return RangeGlobalStepContract.CONCRETE_STEPS.contains(type)
        || RangeLocalStepContract.CONCRETE_STEPS.contains(type)
        || TailGlobalStepContract.CONCRETE_STEPS.contains(type)
        || TailLocalStepContract.CONCRETE_STEPS.contains(type);
  }

  @Nullable static PrivatePrefixDiscovery.Reason stepReason(Step<?, ?> step, boolean root,
      boolean insideOptional) {
    Class<?> type = step.getClass();
    if (insideOptional && step instanceof ReducingBarrierStep<?, ?>) {
      return PrivatePrefixDiscovery.Reason.OPTIONAL_REDUCTION;
    }
    if (sort(step) || position(step) || type == DedupGlobalStep.class
        || type == DedupLocalStep.class || type == FoldStep.class || type == UnfoldStep.class
        || type == ReverseStep.class || type == SampleGlobalStep.class
        || type == SampleLocalStep.class) {
      return PrivatePrefixDiscovery.Reason.SUFFIX_ORDER;
    }
    if (type == TraversalSelectStep.class) {
      return PrivatePrefixDiscovery.Reason.RUNTIME_KEY;
    }
    if (type == PathFilterStep.class || type == PathStep.class
        || type == EdgeOtherVertexStep.class) {
      return PrivatePrefixDiscovery.Reason.SUFFIX_PATH;
    }
    if (type == LoopsStep.class || type == SackStep.class || type == SideEffectCapStep.class
        || type == ProfileSideEffectStep.class) {
      return PrivatePrefixDiscovery.Reason.SUFFIX_STATE;
    }
    if (type == MatchStep.class) {
      return PrivatePrefixDiscovery.Reason.SUFFIX_MATCH;
    }
    if (!KINDS.containsKey(type) || (!root && type == CountGlobalStep.class)) {
      return PrivatePrefixDiscovery.Reason.OPAQUE_SUFFIX;
    }
    if (step instanceof NoOpBarrierStep<?> barrier
        && (!barrier.hasBuiltInBuffer() || barrier.getMaxBarrierSize() <= 0)) {
      return PrivatePrefixDiscovery.Reason.OPAQUE_SUFFIX;
    }
    return null;
  }

  @Nullable static PrivatePrefixDiscovery.Reason output(BoundaryOutputType type, ResultShaping shaping) {
    if (type == BoundaryOutputType.MAP) {
      return PrivatePrefixDiscovery.Reason.MAP_OUTPUT;
    }
    return type == BoundaryOutputType.ELEMENT && shaping.listShapingOps().isEmpty()
        && shaping.propertyMapBulkingCapacity() == 0
            ? null : PrivatePrefixDiscovery.Reason.UNSUPPORTED_OUTPUT;
  }

  private SuffixAdmission() {
  }
}
