package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import java.util.ArrayList;
import java.util.Collections;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.step.TraversalParent;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.HasStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.RangeGlobalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.GraphStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.OrderGlobalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.PropertiesStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.VertexStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.util.HasContainer;

/**
 * A planless native decision, remembered before the ordered encoding. The key includes the
 * plan-cache identity and generation, so a schema change cannot keep a stale native answer.
 * A shape that published a real prefix is never entered here.
 */
final class PlanlessNativeDecisions {

  private static final int LIMIT = 4096;

  private static final ConcurrentHashMap<String, Boolean> NATIVE = new ConcurrentHashMap<>();

  private static final ConcurrentHashMap<String, Boolean> ORDERED = new ConcurrentHashMap<>();

  private PlanlessNativeDecisions() {
  }

  static boolean alreadyNative(DatabaseSessionEmbedded session, Traversal.Admin<?, ?> traversal) {
    return NATIVE.containsKey(key(session, traversal));
  }

  static void remember(DatabaseSessionEmbedded session, Traversal.Admin<?, ?> traversal) {
    remember(NATIVE, key(session, traversal));
  }

  /** Ordinary full translation declined, so the next call starts on the ordered route. */
  static boolean needsOrdered(DatabaseSessionEmbedded session, Traversal.Admin<?, ?> traversal) {
    return ORDERED.containsKey(key(session, traversal));
  }

  static void rememberOrdered(DatabaseSessionEmbedded session, Traversal.Admin<?, ?> traversal) {
    remember(ORDERED, key(session, traversal));
  }

  private static void remember(ConcurrentHashMap<String, Boolean> decisions, String key) {
    if (decisions.size() > LIMIT) {
      decisions.clear();
    }
    decisions.put(key, Boolean.TRUE);
  }

  private static String key(DatabaseSessionEmbedded session, Traversal.Admin<?, ?> traversal) {
    var cache = GremlinPlanCache.instance(session);
    var body = new StringBuilder();
    append(body, traversal);
    return System.identityHashCode(cache) + ":" + cache.getGeneration() + ":" + body;
  }

  private static void append(StringBuilder body, Traversal.Admin<?, ?> traversal) {
    for (var step : traversal.getSteps()) {
      body.append(step.getClass().getName()).append('{');
      var labels = new ArrayList<>(step.getLabels());
      Collections.sort(labels);
      body.append(labels);
      if (step instanceof GraphStep<?, ?> graph) {
        body.append("#ids=").append(graph.getIds().length);
      } else if (step instanceof HasStep<?> has) {
        for (HasContainer container : has.getHasContainers()) {
          // Literal values stay out of the key. Rank 1 and rank 2 are one structural decision,
          // matching the translation cache, which binds those values as parameters.
          body.append('|').append(container.getKey()).append(':');
          body.append(container.getPredicate().getBiPredicate());
        }
      } else if (step instanceof VertexStep<?> vertex) {
        body.append(vertex.getDirection());
        for (var label : vertex.getEdgeLabels()) {
          body.append('|').append(label);
        }
      } else if (step instanceof PropertiesStep<?> properties) {
        for (var key : properties.getPropertyKeys()) {
          body.append('|').append(key);
        }
      } else if (step instanceof RangeGlobalStep<?> range) {
        body.append(range.getLowRange()).append(':').append(range.getHighRange());
      } else if (step instanceof OrderGlobalStep<?, ?> order) {
        for (var comparator : order.getComparators()) {
          append(body, comparator.getValue0());
        }
      }
      if (step instanceof TraversalParent parent) {
        for (var child : parent.getLocalChildren()) {
          body.append("L");
          append(body, child);
        }
        for (var child : parent.getGlobalChildren()) {
          body.append("G");
          append(body, child);
        }
      }
      body.append('}');
    }
  }
}
