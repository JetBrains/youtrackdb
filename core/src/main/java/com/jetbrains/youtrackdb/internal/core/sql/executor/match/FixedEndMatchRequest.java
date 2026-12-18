package com.jetbrains.youtrackdb.internal.core.sql.executor.match;

import com.jetbrains.youtrackdb.internal.core.sql.executor.match.builder.MatchWhereBuilder;
import com.jetbrains.youtrackdb.internal.core.sql.parser.Pattern;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLExpression;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLIdentifier;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLMatchExpression;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLMatchFilter;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLMatchPathItem;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLWhereClause;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.annotation.Nullable;

/** A single candidate scan with one detached NOT chain ending at a runtime RID. */
public record FixedEndMatchRequest(String candidateClass, List<Hop> hops, int slot) {

  public static final String CANDIDATE_ALIAS = "c";

  public FixedEndMatchRequest {
    requireName(candidateClass);
    hops = List.copyOf(hops);
    if (hops.isEmpty() || slot < 0) {
      throw new IllegalArgumentException("A fixed end needs a hop and a positional slot");
    }
  }

  public enum Direction {
    IN, OUT
  }

  public record Hop(Direction direction, String edgeLabel, String nodeClass,
      @Nullable String presenceProperty) {

    public Hop {
      Objects.requireNonNull(direction);
      requireName(edgeLabel);
      requireName(nodeClass);
      if (presenceProperty != null) {
        requireName(presenceProperty);
      }
    }
  }

  private static void requireName(String name) {
    if (Objects.requireNonNull(name).isEmpty()) {
      throw new IllegalArgumentException("A fixed-end name must not be empty");
    }
  }

  /** Separate domain from the ordinary P: fingerprint. No runtime value enters this key. */
  public String physicalKey() {
    var key = new StringBuilder("FixedEnd/v1:");
    appendName(key, candidateClass);
    key.append(slot).append(':').append(hops.size()).append(':');
    for (var hop : hops) {
      key.append(hop.direction() == Direction.IN ? 'I' : 'O');
      appendName(key, hop.edgeLabel());
      appendName(key, hop.nodeClass());
      var property = hop.presenceProperty();
      key.append(property == null ? '0' : '1');
      if (property != null) {
        appendName(key, property);
      }
    }
    return key.toString();
  }

  private static void appendName(StringBuilder key, String name) {
    key.append(name.length()).append(':').append(name);
  }

  /** The planner alone materializes these inputs. No caller can supply or retain their AST. */
  MatchPlanInputs plannerInputs() {
    var candidate = new SQLMatchExpression(-1);
    candidate.setOrigin(SQLMatchFilter.fromAliasAndClass(CANDIDATE_ALIAS, null));
    var pattern = new Pattern();
    pattern.addExpression(candidate);

    var detached = new SQLMatchExpression(-1);
    detached.setOrigin(SQLMatchFilter.fromAliasAndClass(CANDIDATE_ALIAS, null));
    var items = new ArrayList<SQLMatchPathItem>(hops.size());
    for (var hop : hops) {
      var item = new SQLMatchPathItem(-1);
      var labels = new String[] {hop.edgeLabel()};
      switch (hop.direction()) {
        case IN -> item.inPathWithLabels(labels);
        case OUT -> item.outPathWithLabels(labels);
      }
      var reached = SQLMatchFilter.fromAliasAndClass("fe" + items.size(), null);
      reached.setClassName(hop.nodeClass());
      if (hop.presenceProperty() != null) {
        var where = new SQLWhereClause(-1);
        where.setBaseExpression(new MatchWhereBuilder().isDefined(hop.presenceProperty()));
        reached.setFilter(where);
      }
      item.setFilter(reached);
      items.add(item);
    }
    detached.setItems(items);

    return MatchPlanInputs.builder(pattern)
        .aliasClasses(Map.of(CANDIDATE_ALIAS, candidateClass))
        .notMatchExpressions(List.of(detached))
        .returnItems(List.of(new SQLExpression(new SQLIdentifier(CANDIDATE_ALIAS))))
        .returnAliases(Collections.singletonList(null))
        .returnNestedProjections(Collections.singletonList(null))
        .build();
  }
}
