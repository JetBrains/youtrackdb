package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.YTDBQueryMetricsStrategy;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.optimization.YTDBGraphCountStrategy;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.optimization.YTDBGraphIoStepStrategy;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.optimization.YTDBGraphMatchStepStrategy;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.optimization.YTDBGraphStepStrategy;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.optimization.YTDBOrderCollationStrategy;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.optimization.YTDBOrderNullsStrategy;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.optimization.YTDBStandardOrderSemanticsStrategy;
import java.util.Map;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.finalization.ProfileStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.verification.EdgeLabelVerificationStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.verification.StandardVerificationStrategy;

/** Dispositions for later passes in the embedded strategy set and opt-in edge verification. */
final class PartialNativeStrategyDispositions {

  enum Disposition {
    NOT_REACHABLE, ALREADY_GUARDED, SAME_RESULT, REFUSE
  }

  record Entry(Disposition disposition, String reason) {
  }

  static final Map<Class<?>, Entry> PASSES = Map.ofEntries(
      Map.entry(YTDBGraphStepStrategy.class,
          new Entry(Disposition.REFUSE, "Do not split the source filter fold")),
      Map.entry(YTDBGraphCountStrategy.class,
          new Entry(Disposition.SAME_RESULT, "Native count still sums all logical rows")),
      Map.entry(YTDBGraphMatchStepStrategy.class,
          new Entry(Disposition.NOT_REACHABLE, "No native MATCH fragment survives admission")),
      Map.entry(YTDBOrderCollationStrategy.class,
          new Entry(Disposition.REFUSE, "Do not separate a sort from the producer it reads")),
      Map.entry(YTDBStandardOrderSemanticsStrategy.class,
          new Entry(Disposition.NOT_REACHABLE, "No sort remains in the suffix")),
      Map.entry(YTDBOrderNullsStrategy.class,
          new Entry(Disposition.NOT_REACHABLE, "No sort remains in the suffix")),
      Map.entry(ProfileStrategy.class,
          new Entry(Disposition.NOT_REACHABLE, "Admission excludes profile steps")),
      Map.entry(YTDBGraphIoStepStrategy.class,
          new Entry(Disposition.NOT_REACHABLE, "Admission excludes graph input and output")),
      Map.entry(YTDBQueryMetricsStrategy.class,
          new Entry(Disposition.SAME_RESULT, "Metrics reports the plan without changing rows")),
      Map.entry(StandardVerificationStrategy.class,
          new Entry(Disposition.SAME_RESULT, "The bounded grammar keeps standard verification")),
      Map.entry(EdgeLabelVerificationStrategy.class,
          new Entry(Disposition.ALREADY_GUARDED, "Recognition checks removed hop labels")));

  private PartialNativeStrategyDispositions() {
  }
}
