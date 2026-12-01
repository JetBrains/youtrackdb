package com.jetbrains.youtrackdb.internal.core.sql.executor;

import com.jetbrains.youtrackdb.internal.core.command.CommandContext;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.query.Result;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLExpression;
import java.util.ArrayList;
import java.util.List;
import javax.annotation.Nullable;

/**
 * Describes a RID-based pre-filter that can be resolved at execution time
 * to a set of accepted RIDs. Used by both the SELECT engine ({@link
 * ExpandStep}) and the MATCH engine to skip non-matching vertices without
 * loading them from storage.
 *
 * <p>Four variants are supported:
 * <ul>
 *   <li>{@link DirectRid} — {@code @rid = <expr>}
 *   <li>{@link EdgeRidLookup} — {@code out/in('EdgeClass').@rid = <expr>}
 *       (also used for MATCH back-reference intersection via
 *       {@code $matched.X.@rid})
 *   <li>{@link IndexLookup} — queries an index to produce the accepted
 *       RID set
 *   <li>{@link Composite} — combines multiple descriptors by intersecting
 *       their results at the bitmap level
 * </ul>
 */
public sealed interface RidFilterDescriptor {

  /**
   * Returns a cheap size estimate of the RidSet that {@link #resolve}
   * would produce, without performing full materialization. Used by
   * {@code EdgeTraversal.resolveWithCache()} to decide whether
   * materialization is worthwhile for a given forward link bag size
   * before paying the I/O cost.
   *
   * <p>Accuracy varies by descriptor type:
   * <ul>
   *   <li>{@link DirectRid} — always 1 (exact)
   *   <li>{@link EdgeRidLookup} — total reverse bag entries across the selected fields
   *       (requires loading the target vertex)
   *   <li>{@link IndexLookup} — histogram-based estimate (approximate)
   *   <li>{@link Composite} — minimum of child estimates
   * </ul>
   *
   * <p>Returns {@code -1} if the estimate is unavailable (e.g. the
   * target vertex cannot be loaded or the index has no statistics).
   *
   * <p>Implementations should use the pre-computed {@code cacheKey}
   * when available (e.g. {@link EdgeRidLookup} uses the target RID
   * from the cache key to avoid re-evaluating the expression).
   *
   * @param ctx      command context
   * @param cacheKey the value returned by {@link #cacheKey}, or
   *                 {@code null} if caching is disabled
   * @return estimated number of RIDs, or {@code -1} if unknown
   */
  int estimatedSize(CommandContext ctx, @Nullable Object cacheKey);

  /**
   * Resolves this descriptor against the current execution context
   * and returns a {@link RidSet} of accepted vertex RIDs, or
   * {@code null} if resolution fails or yields too many results
   * (exceeding {@link TraversalPreFilterHelper#maxRidSetSize()}).
   *
   * <p>Resolution uses only the absolute cap to bound materialization.
   * Per-vertex selectivity checks are performed by the caller — the
   * MATCH engine uses {@link #passesSelectivityCheck}, while the SELECT
   * engine uses {@link TraversalPreFilterHelper#passesRatioCheck}.
   *
   * <p>Implementations should use the pre-computed {@code cacheKey}
   * when available to avoid re-evaluating the expression.
   *
   * @param ctx      command context (may contain {@code $parent}
   *                 or {@code $matched} references)
   * @param cacheKey the value returned by {@link #cacheKey}, or
   *                 {@code null} if caching is disabled
   */
  @Nullable RidSet resolve(CommandContext ctx, @Nullable Object cacheKey);

  /**
   * Returns a key that identifies the resolved RidSet content for
   * caching purposes. Two consecutive calls with keys that are
   * {@link Object#equals equal} are guaranteed to produce the same
   * RidSet from {@link #resolve}. Returns {@code null} if caching
   * is not worthwhile (e.g. singleton sets).
   *
   * <p>Used by {@code EdgeTraversal.resolveWithCache()} in the MATCH
   * engine to avoid redundant index/reverse-edge-lookup I/O when
   * multiple vertices are processed through the same edge.
   */
  @Nullable Object cacheKey(CommandContext ctx);

  /**
   * Returns {@code true} if this descriptor's pre-filter is worth applying
   * given the estimated or actual RidSet size and the current vertex's link
   * bag size.
   *
   * <p>This method has dual-use semantics:
   * <ul>
   *   <li>In {@code EdgeTraversal.resolveWithCache()} (pre-materialization),
   *       {@code resolvedSize} is an <em>estimate</em>.</li>
   *   <li>In {@code MatchEdgeTraverser.applyPreFilter()} (post-materialization),
   *       {@code resolvedSize} is the actual {@code ridSet.size()}.</li>
   * </ul>
   *
   * <p>Implementations use descriptor-specific formulas:
   * <ul>
   *   <li>{@link DirectRid} — always returns {@code true}</li>
   *   <li>{@link EdgeRidLookup} — overlap-based ratio:
   *       {@code resolvedSize / linkBagSize <= edgeLookupMaxRatio}</li>
   *   <li>{@link IndexLookup} — class-level selectivity:
   *       {@code estimateSelectivity <= indexLookupMaxSelectivity}
   *       (ignores {@code resolvedSize} and {@code linkBagSize})</li>
   *   <li>{@link Composite} — returns {@code true} if any child passes</li>
   * </ul>
   *
   * @param resolvedSize the actual or estimated RidSet size
   * @param linkBagSize  the current vertex's link bag size
   * @param ctx          command context (for schema/statistics access)
   */
  boolean passesSelectivityCheck(int resolvedSize, int linkBagSize, CommandContext ctx);

  /**
   * Direct RID equality: {@code WHERE @rid = <expr>}.
   * Resolves the expression to a single RID and returns a singleton set.
   */
  record DirectRid(SQLExpression ridExpression) implements RidFilterDescriptor {

    /** A single-RID filter is always worth applying — zero cost. */
    @Override
    public boolean passesSelectivityCheck(
        int resolvedSize, int linkBagSize, CommandContext ctx) {
      return true;
    }

    /** A direct RID filter always produces exactly 1 entry. */
    @Override
    public int estimatedSize(CommandContext ctx, @Nullable Object cacheKey) {
      return 1;
    }

    @Override
    @Nullable public RidSet resolve(CommandContext ctx, @Nullable Object cacheKey) {
      var value = ridExpression.execute((Result) null, ctx);
      RID rid = TraversalPreFilterHelper.toRid(value);
      if (rid == null) {
        return null;
      }
      var set = new RidSet();
      set.add(rid);
      return set;
    }

    /** Singleton sets are trivial to rebuild; caching is not worthwhile. */
    @Override
    @Nullable public Object cacheKey(CommandContext ctx) {
      return null;
    }
  }

  /**
   * Reverse edge lookup: {@code WHERE out/in('EdgeClass').@rid = <expr>}.
   *
   * <p>Resolves the target RID from the expression, loads the target vertex,
   * reads the traversal's reverse link fields for the class and its subclasses,
   * and collects the secondary RIDs
   * (the vertices on the other side of each edge) into a {@link RidSet}.
   *
   * <p>Also used by the MATCH engine for back-reference intersection:
   * when a pattern has {@code {B}.edge{C, where: (@rid = $matched.X.@rid)}},
   * the expression resolves to the already-bound X's RID, and the reverse
   * lookup produces the set of vertices connected to X via the edge.
   *
   * <p>When {@code collectEdgeRids} is {@code true}, collects primary RIDs
   * (edge records) instead of secondary RIDs (vertices). This is needed
   * for {@code .outE()}/{@code .inE()} traversals where the link bag
   * iterator filters on edge RIDs, not vertex RIDs.
   */
  final class EdgeRidLookup implements RidFilterDescriptor {

    private final String edgeClassName;
    private final String traversalDirection;
    private final SQLExpression targetRidExpression;
    private final boolean collectEdgeRids;
    private final boolean singleField;
    @Nullable private final String literalField;
    private volatile Fields cachedFields;

    private record Fields(Object snapshot, List<String> names, int incomingCount) {
    }

    public EdgeRidLookup(String edgeClassName, String traversalDirection,
        SQLExpression targetRidExpression, boolean collectEdgeRids) {
      this(edgeClassName, traversalDirection, targetRidExpression, collectEdgeRids, false);
    }

    public EdgeRidLookup(String edgeClassName, String traversalDirection,
        SQLExpression targetRidExpression, boolean collectEdgeRids, boolean singleField) {
      this.edgeClassName = edgeClassName;
      this.traversalDirection = traversalDirection;
      this.targetRidExpression = targetRidExpression;
      this.collectEdgeRids = collectEdgeRids;
      this.singleField = singleField;
      this.literalField = singleField
          ? ("out".equals(traversalDirection) ? "in_" : "out_") + edgeClassName : null;
    }

    public String edgeClassName() {
      return edgeClassName;
    }

    public String traversalDirection() {
      return traversalDirection;
    }

    public SQLExpression targetRidExpression() {
      return targetRidExpression;
    }

    public boolean collectEdgeRids() {
      return collectEdgeRids;
    }

    private Fields fields(CommandContext ctx) {
      var snapshot = ctx.getDatabaseSession().getMetadata().getImmutableSchemaSnapshot();
      var cached = cachedFields;
      if (cached != null && cached.snapshot() == snapshot) {
        return cached;
      }
      var names = TraversalPreFilterHelper.reverseLinkFields(
          snapshot, edgeClassName, traversalDirection);
      int incomingCount = 0;
      if ("both".equals(traversalDirection)) {
        // Group directions once per schema snapshot, not once per source vertex.
        var ordered = new ArrayList<String>(names.size());
        for (var name : names) {
          if (name.startsWith("in_")) {
            ordered.add(name);
          }
        }
        incomingCount = ordered.size();
        for (var name : names) {
          if (!name.startsWith("in_")) {
            ordered.add(name);
          }
        }
        names = ordered;
      }
      var resolved = new Fields(snapshot, names, incomingCount);
      cachedFields = resolved;
      return resolved;
    }

    /** Returns the sole field name when the traversal can use a single-field lookup. */
    @Nullable public String singleReverseField(CommandContext ctx) {
      if (literalField != null) {
        return literalField;
      }
      if (ctx.getDatabaseSession() == null) {
        return null;
      }
      var names = fields(ctx).names();
      return names.size() == 1 ? names.getFirst() : null;
    }

    /** Reads a single link field without deserializing the other vertex properties. */
    public int singleFieldSize(CommandContext ctx, @Nullable Object cacheKey, String field) {
      RID target = cacheKey instanceof RID rid ? rid : resolveTargetRid(ctx);
      return target == null ? -1 : TraversalPreFilterHelper.reverseLinkBagSize(target, field, ctx);
    }

    /**
     * Overlap-based ratio check: {@code resolvedSize / linkBagSize <=
     * edgeLookupMaxRatio}. Replicates the original
     * {@link TraversalPreFilterHelper#passesRatioCheck} formula exactly.
     * When {@code linkBagSize} is unknown (zero or negative), passes
     * conservatively.
     */
    @Override
    public boolean passesSelectivityCheck(
        int resolvedSize, int linkBagSize, CommandContext ctx) {
      if (linkBagSize <= 0) {
        return true;
      }
      return (double) resolvedSize / linkBagSize
          <= TraversalPreFilterHelper.edgeLookupMaxRatio();
    }

    /**
     * Returns the directional total, or the larger directional total for both().
     * Uses the pre-computed target RID from {@code cacheKey} to avoid
     * re-evaluating the expression.
     */
    @Override
    public int estimatedSize(CommandContext ctx, @Nullable Object cacheKey) {
      var field = singleReverseField(ctx);
      if (field != null) {
        return singleFieldSize(ctx, cacheKey, field);
      }
      var sizes = prepare(ctx, cacheKey);
      return sizes == null ? -1 : sizes.estimate();
    }

    /**
     * Resolves the reverse edge lookup. Uses the pre-computed target RID
     * from {@code cacheKey} to avoid re-evaluating the expression.
     */
    @Override
    @Nullable public RidSet resolve(CommandContext ctx, @Nullable Object cacheKey) {
      RID targetRid = cacheKey instanceof RID rid ? rid : resolveTargetRid(ctx);
      if (targetRid == null || ctx.getDatabaseSession() == null) {
        return null;
      }
      if (literalField != null) {
        return TraversalPreFilterHelper.resolveReverseEdgeLookup(
            targetRid, literalField, collectEdgeRids, ctx);
      }
      return TraversalPreFilterHelper.resolveReverseEdgeLookup(
          targetRid, fields(ctx).names(), collectEdgeRids, ctx);
    }

    /** Loads and measures all selected link fields for MATCH execution. */
    @Nullable public TraversalPreFilterHelper.ReverseLookup prepare(
        CommandContext ctx, @Nullable Object cacheKey) {
      RID target = cacheKey instanceof RID rid ? rid : resolveTargetRid(ctx);
      if (target == null || ctx.getDatabaseSession() == null) {
        return null;
      }
      if (literalField != null) {
        int size = TraversalPreFilterHelper.reverseLinkBagSize(target, literalField, ctx);
        return new TraversalPreFilterHelper.ReverseLookup(size, size);
      }
      var selection = fields(ctx);
      return TraversalPreFilterHelper.prepareReverseLookup(
          target, selection.names(), selection.incomingCount(), "both".equals(traversalDirection),
          ctx);
    }

    /** Gives each execution step its own snapshot-keyed field-list cache. */
    public EdgeRidLookup copyForExecution() {
      return new EdgeRidLookup(
          edgeClassName, traversalDirection, targetRidExpression, collectEdgeRids, singleField);
    }

    /** Resolves the target RID from the expression. */
    @Nullable private RID resolveTargetRid(CommandContext ctx) {
      var value = targetRidExpression.execute((Result) null, ctx);
      return TraversalPreFilterHelper.toRid(value);
    }

    /**
     * Returns the resolved target RID. The RidSet is the same as long as
     * the target vertex does not change (e.g. same {@code $matched.person}).
     */
    @Override
    @Nullable public Object cacheKey(CommandContext ctx) {
      return resolveTargetRid(ctx);
    }
  }

  /**
   * Index-based pre-filter: queries an index for a given condition and
   * collects matching RIDs.
   *
   * <p>Used by the MATCH engine when a target node has an indexable filter
   * that does not reference {@code $matched} (e.g.
   * {@code WHERE creationDate >= :start AND creationDate < :end}).
   */
  record IndexLookup(
      IndexSearchDescriptor indexDescriptor) implements RidFilterDescriptor {

    /**
     * Class-level selectivity check: {@code estimateSelectivity <=
     * indexLookupMaxSelectivity}. Ignores {@code resolvedSize} and
     * {@code linkBagSize} — the selectivity is a property of the index
     * condition and the class, not of any specific vertex's link bag.
     *
     * <p>Returns {@code false} (REJECT) when statistics are unavailable
     * ({@code estimateSelectivity} returns {@code < 0} or {@link Double#NaN}).
     * Without a known selectivity we cannot bound the build cost {@code B},
     * which the design's bounded-loss contract requires before committing to
     * materialise — same rationale as the MATCH runtime path
     * ({@code EdgeTraversal.checkIndexLookupAmortization} and
     * {@code EdgeTraversal.evaluateIndexLookupAmortization}), which also
     * short-circuits to REJECT on unknown selectivity. Keeping the two
     * paths semantically aligned avoids a silent contract divergence one
     * planner change away.
     */
    @Override
    public boolean passesSelectivityCheck(
        int resolvedSize, int linkBagSize, CommandContext ctx) {
      double selectivity = indexDescriptor.estimateSelectivity(ctx);
      if (Double.isNaN(selectivity) || selectivity < 0) {
        return false; // unknown selectivity — reject, see javadoc above.
      }
      return selectivity <= TraversalPreFilterHelper.indexLookupMaxSelectivity();
    }

    /**
     * Returns a histogram-based estimate of index hits. Approximate but
     * cheap (O(1), uses cached statistics). The {@code cacheKey} is not
     * used (index results are constant for the entire query).
     */
    @Override
    public int estimatedSize(CommandContext ctx, @Nullable Object cacheKey) {
      long est = indexDescriptor.estimateHits(ctx);
      if (est < 0) {
        return -1;
      }
      return (int) Math.min(est, Integer.MAX_VALUE);
    }

    @Override
    @Nullable public RidSet resolve(CommandContext ctx, @Nullable Object cacheKey) {
      return TraversalPreFilterHelper.resolveIndexToRidSet(
          indexDescriptor, ctx);
    }

    /**
     * Index query parameters are {@code :namedParams} or literals (never
     * {@code $matched}), so the result is constant for the entire query.
     *
     * <p>Delegates to
     * {@link IndexSearchDescriptor#cacheFingerprint()}, which includes
     * the index name plus the key condition and any additional range
     * condition. Index name alone would alias two IndexLookups on the
     * same index but different conditions — today the MATCH planner
     * emits at most one IndexLookup per edge (see
     * {@code MatchExecutionPlanner.findIndexForFilter}), so collisions
     * cannot occur, but pinning the contract on planner discipline made
     * the cache key a silent correctness trap one planner change away.
     * The fingerprint removes that dependency at the cost of one extra
     * string concatenation per cache miss (bounded by
     * {@code CACHE_CAPACITY} = 64 per query).
     */
    @Override
    @Nullable public Object cacheKey(CommandContext ctx) {
      return indexDescriptor.cacheFingerprint();
    }
  }

  /**
   * Combines multiple descriptors by resolving each and intersecting
   * the results at the bitmap level. Used when an edge has both a
   * back-reference lookup and an index pre-filter.
   */
  record Composite(
      List<RidFilterDescriptor> descriptors) implements RidFilterDescriptor {

    /**
     * Returns {@code true} if ANY child passes. Since the composite
     * intersects child results, the output is bounded by the smallest
     * (most selective) child. If even one child is selective enough,
     * the intersection is worth computing.
     *
     * <p>Note: {@code resolvedSize} is the composite's overall estimate
     * (minimum of children), not individual child estimates. This makes
     * the {@link EdgeRidLookup} ratio check more permissive (smaller
     * numerator), which is intentionally conservative.
     */
    @Override
    public boolean passesSelectivityCheck(
        int resolvedSize, int linkBagSize, CommandContext ctx) {
      for (var d : descriptors) {
        if (d.passesSelectivityCheck(resolvedSize, linkBagSize, ctx)) {
          return true;
        }
      }
      return false;
    }

    /**
     * Returns the minimum of child estimates. Since Composite intersects
     * results, the output is bounded by the smallest input. Each child
     * receives {@code null} as its cache key (Composite manages its own
     * composite key).
     */
    @Override
    public int estimatedSize(CommandContext ctx, @Nullable Object cacheKey) {
      int min = -1;
      for (var d : descriptors) {
        int est = d.estimatedSize(ctx, null);
        if (est >= 0 && (min < 0 || est < min)) {
          min = est;
        }
      }
      return min;
    }

    @Override
    @Nullable public RidSet resolve(CommandContext ctx, @Nullable Object cacheKey) {
      RidSet combined = null;
      for (var desc : descriptors) {
        var partial = desc.resolve(ctx, null);
        combined = TraversalPreFilterHelper.intersect(combined, partial);
      }
      return combined;
    }

    @Override
    @Nullable public Object cacheKey(CommandContext ctx) {
      var keys = new ArrayList<>(descriptors.size());
      for (var d : descriptors) {
        var k = d.cacheKey(ctx);
        if (k == null) {
          return null;
        }
        keys.add(k);
      }
      return keys;
    }

    /**
     * Returns the first {@link IndexLookup} child, or {@code null} if none
     * exists. Used by {@code EdgeTraversal} to apply the build amortization
     * guard and selectivity caching to Composite descriptors that contain
     * an expensive index lookup.
     */
    @Nullable public IndexLookup findIndexLookup() {
      for (var d : descriptors) {
        if (d instanceof IndexLookup il) {
          return il;
        }
      }
      return null;
    }

    /**
     * Returns {@code true} if any child whose type is NOT {@code excludeType}
     * passes its selectivity check. Used by {@code EdgeTraversal} after the
     * IndexLookup child was rejected by the amortization guard: at that
     * point we want to know whether any OTHER child (e.g.
     * {@link EdgeRidLookup} for a back-reference) still justifies
     * materialisation. Falling back to {@link #passesSelectivityCheck}
     * would re-include the just-rejected IndexLookup in the {@code anyMatch}
     * iteration, which is at best redundant and at worst incorrect if
     * {@code IndexLookup.passesSelectivityCheck} and the amortization
     * threshold ever diverge.
     *
     * @param excludeType  descriptor type to skip when checking
     * @param resolvedSize estimated/resolved RidSet size (same value
     *                     passed to {@link #passesSelectivityCheck})
     * @param linkBagSize  current vertex's link bag size
     * @param ctx          command context
     * @return {@code true} if any non-excluded child passes its check
     */
    public boolean anyChildPassesExcluding(
        Class<? extends RidFilterDescriptor> excludeType,
        int resolvedSize, int linkBagSize, CommandContext ctx) {
      for (var d : descriptors) {
        if (excludeType.isInstance(d)) {
          continue;
        }
        if (d.passesSelectivityCheck(resolvedSize, linkBagSize, ctx)) {
          return true;
        }
      }
      return false;
    }
  }
}
