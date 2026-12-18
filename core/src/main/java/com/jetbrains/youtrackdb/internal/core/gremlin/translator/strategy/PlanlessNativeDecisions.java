package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import java.util.ArrayList;
import java.util.Collections;
import java.util.concurrent.ConcurrentHashMap;
import javax.annotation.Nullable;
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
 * A shape that published a real prefix is never entered here. The stored value is the
 * translation-cache shape key so a warm hit can still count without re-encoding.
 */
final class PlanlessNativeDecisions {

  private static final int LIMIT = 4096;

  private static final ConcurrentHashMap<String, Object> NATIVE = new ConcurrentHashMap<>();

  private PlanlessNativeDecisions() {
  }

  /** Returns the published shape key when this traversal already stayed planless native. */
  @Nullable static Object alreadyNative(DatabaseSessionEmbedded session, Traversal.Admin<?, ?> traversal) {
    return NATIVE.get(key(session, traversal));
  }

  static void remember(DatabaseSessionEmbedded session, Traversal.Admin<?, ?> traversal,
      Object shapeKey) {
    if (shapeKey == null) {
      return;
    }
    if (NATIVE.size() > LIMIT) {
      NATIVE.clear();
    }
    NATIVE.put(key(session, traversal), shapeKey);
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
          // Each literal is its own decision. A blank-label decline for one record id must
          // not suppress the lookup of another target.
          body.append('|').append(container.getKey()).append(':');
          var predicate = container.getPredicate();
          body.append(predicate.getBiPredicate()).append(':');
          appendValue(body, predicate.getValue());
        }
      } else if (step instanceof VertexStep<?> vertex) {
        body.append(vertex.getDirection());
        for (var label : vertex.getEdgeLabels()) {
          body.append('|').append(label);
        }
      } else if (step instanceof PropertiesStep<?> properties) {
        body.append(properties.getReturnType());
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

  private static void appendValue(StringBuilder body, Object value) {
    if (value == null) {
      body.append("null");
      return;
    }
    if (value instanceof Object[] array) {
      body.append('[');
      for (var item : array) {
        appendValue(body, item);
        body.append(',');
      }
      body.append(']');
      return;
    }
    // An identity hash would make the same query miss every call. Keep the class instead.
    var text = String.valueOf(value);
    if (text.indexOf('@') >= 0) {
      body.append(value.getClass().getName());
      return;
    }
    body.append(text.length() > 200 ? text.substring(0, 200) : text);
  }
}
