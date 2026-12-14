package com.jetbrains.youtrackdb.internal.common.profiler.monitoring;

import com.jetbrains.youtrackdb.api.gremlin.tokens.YTDBQueryConfigParam;
import com.jetbrains.youtrackdb.internal.core.YouTrackDBEnginesManager;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraph;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBTransaction;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.YTDBStrategyUtil;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal.Admin;
import org.apache.tinkerpop.gremlin.process.traversal.TraversalStrategy.FinalizationStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.AbstractTraversalStrategy;

/// TinkerPop strategy that adds a special metrics step for query monitoring.
public class YTDBQueryMetricsStrategy
    extends AbstractTraversalStrategy<FinalizationStrategy>
    implements FinalizationStrategy {

  private static final YTDBQueryMetricsStrategy INSTANCE = new YTDBQueryMetricsStrategy();

  private YTDBQueryMetricsStrategy() {
  }

  @Override
  public void apply(Admin<?, ?> traversal) {

    if (!traversal.isRoot() || traversal.getEndStep() instanceof YTDBQueryMetricsStep) {
      return;
    }

    if (!(traversal.getGraph().orElse(null) instanceof YTDBGraph ytdbGraph)) {
      // this is not an embedded mode
      return;
    }

    final var ytdbTx = ((YTDBTransaction) ytdbGraph.tx());
    if (!hasListeners(ytdbTx)) {
      return;
    }

    installStep(traversal, ytdbTx);
  }

  private static boolean hasListeners(YTDBTransaction tx) {
    var frontend = tx.activeFrontendForQuery();
    var global = frontend == null ? GlobalMetricsListeners.snapshot()
        : frontend.globalListenerSnapshot();
    return !global.queryListeners().isEmpty() || tx.isQueryMetricsEnabled();
  }

  private static void installStep(Admin<?, ?> traversal, YTDBTransaction tx) {
    // Use the same read-write behavior as the other inspection strategies. If it
    // declines to open, first advance can still select listeners without a transaction.
    tx.readWriteForTraversalStrategy();
    final var ticker = YouTrackDBEnginesManager.instance().getTicker();
    final String querySummary = YTDBStrategyUtil.getConfigValue(YTDBQueryConfigParam.querySummary,
        traversal);
    final var metricsStep = new YTDBQueryMetricsStep<>(traversal, tx, querySummary, ticker);
    traversal.addStep(metricsStep);
  }

  public static YTDBQueryMetricsStrategy instance() {
    return INSTANCE;
  }
}
