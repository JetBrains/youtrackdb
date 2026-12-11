package com.jetbrains.youtrackdb.internal.core.sql.executor.match;

import com.jetbrains.youtrackdb.internal.common.concur.TimeoutException;
import com.jetbrains.youtrackdb.internal.core.command.CommandContext;
import com.jetbrains.youtrackdb.internal.core.command.ContextVariableReference;
import com.jetbrains.youtrackdb.internal.core.query.ExecutionStep;
import com.jetbrains.youtrackdb.internal.core.query.Result;
import com.jetbrains.youtrackdb.internal.core.sql.executor.AbstractExecutionStep;
import com.jetbrains.youtrackdb.internal.core.sql.executor.ExecutionStepInternal;
import com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan;
import com.jetbrains.youtrackdb.internal.core.sql.executor.ResultInternal;
import com.jetbrains.youtrackdb.internal.core.sql.executor.resultset.ExecutionStream;
import java.util.List;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/**
 * The **entry point** step for a MATCH pattern traversal — produces the initial set of
 * records for the first node in the scheduled edge order.
 * <p>
 * ### Data source selection
 * <p>
 * The step normally checks two sources in order. A fixed build root always uses its sub-plan.
 * <p>
 * 1. **Prefetched cache** — if the alias was eagerly loaded by a preceding
 *    {@link MatchPrefetchStep}, the cached results are read from the context variable
 *    `$$YouTrackDB_Prefetched_Alias_Prefix__<alias>`.
 * 2. **Sub-execution plan** — otherwise, a synthetic `SELECT` plan is executed to scan
 *    the alias's class or RID.
 * <p>
 * ### Output format
 * <p>
 * Each input record is wrapped in a new {@link ResultInternal} that stores the record
 * under the node's alias. This "row" accumulates additional alias → record mappings
 * as subsequent {@link MatchStep}s are executed. The context variable `$matched` is
 * also updated to point to the current row.
 *
 * @see MatchStep
 * @see MatchPrefetchStep
 * @see MatchExecutionPlanner
 */
public class MatchFirstStep extends AbstractExecutionStep {

  /** The pattern node whose records this step produces. */
  private final PatternNode node;

  @Nullable private final ContextVariableReference prefetchedVariable;

  /**
   * An optional sub-execution plan (typically a `SELECT` scan) used when no
   * prefetched data is available. May be `null` when prefetched data is expected.
   */
  private final InternalExecutionPlan executionPlan;

  /**
   * When true, this root streams a reported index order that also covers a trailing {@code @rid}
   * tie-break. Sets {@link CommandContext#VAR_INDEX_ORDERED_PRE_SORTED} per execution: withdrawn
   * when the transaction has pending record changes (same rule as
   * {@link IndexOrderedEdgeStep}).
   */
  private final boolean signalRidIndexOrder;

  /**
   * Constructs a step that reads from prefetched cache only (no sub-plan).
   */
  public MatchFirstStep(CommandContext context, PatternNode node, boolean profilingEnabled) {
    this(context, node, null, false, profilingEnabled);
  }

  /**
   * @param context          the command execution context
   * @param node             the pattern node whose alias names the output property
   * @param subPlan          the sub-execution plan to scan records, or `null` to use
   *                         prefetched data
   * @param profilingEnabled whether to collect execution statistics
   */
  public MatchFirstStep(
      CommandContext context,
      PatternNode node,
      InternalExecutionPlan subPlan,
      boolean profilingEnabled) {
    this(context, node, subPlan, false, profilingEnabled);
  }

  /**
   * @param signalRidIndexOrder when true, publish index-ordered pre-sorted signal for an accepted
   *                            {@code @rid} tie-break (clean-tx pass-through in OrderByStep)
   */
  public MatchFirstStep(
      CommandContext context,
      PatternNode node,
      InternalExecutionPlan subPlan,
      boolean signalRidIndexOrder,
      boolean profilingEnabled) {
    this(context, node, subPlan, signalRidIndexOrder, profilingEnabled, true);
  }

  static MatchFirstStep fixedSource(CommandContext context, PatternNode node,
      InternalExecutionPlan source, boolean profilingEnabled) {
    return new MatchFirstStep(context, node, source, false, profilingEnabled, false);
  }

  private MatchFirstStep(CommandContext context, PatternNode node, InternalExecutionPlan subPlan,
      boolean signalRidIndexOrder, boolean profilingEnabled, boolean usePrefetch) {
    super(context, profilingEnabled);
    assert MatchAssertions.checkNotNull(node, "pattern node");
    assert MatchAssertions.checkNotEmpty(node.alias, "pattern node alias");
    this.node = node;
    this.prefetchedVariable = usePrefetch ? new ContextVariableReference(
        MatchPrefetchStep.PREFETCHED_MATCH_ALIAS_PREFIX + node.alias) : null;
    this.executionPlan = subPlan;
    this.signalRidIndexOrder = signalRidIndexOrder;
  }

  @Override
  public void reset() {
    if (executionPlan != null) {
      executionPlan.reset(ctx);
    }
  }

  /**
   * Produces the initial stream of MATCH rows. Each output row contains a single
   * property `alias → record`, and the context variable `$matched` is set to the
   * current row so that downstream `WHERE` clauses can reference previously matched
   * aliases via `$matched.<alias>`.
   */
  @Override
  public ExecutionStream internalStart(CommandContext ctx) throws TimeoutException {
    // Drain any previous step (shouldn't normally exist for the first step in a plan)
    if (prev != null) {
      prev.start(ctx).close(ctx);
    }

    ExecutionStream data;
    var alias = getAlias();

    // Check whether the alias was prefetched by a MatchPrefetchStep
    @SuppressWarnings("unchecked")
    var matchedNodes =
        prefetchedVariable == null ? null
            : (List<Result>) ctx.getVariableByReference(prefetchedVariable);
    if (matchedNodes != null) {
      data = ExecutionStream.resultIterator(matchedNodes.iterator());
    } else {
      // A step built without a sub-plan is one the planner knows a MatchPrefetchStep feeds. Inside
      // a hash join's build plan that reasoning does not hold — the build side is materialized
      // before the upstream prefetch step runs — so those roots keep their own scan.
      assert executionPlan != null
          : "no prefetched data and no sub-plan for alias " + alias;
      data = executionPlan.start();
    }

    // OrderByStep reads this before pulling rows; set it before returning the stream.
    if (signalRidIndexOrder) {
      // Any pending record change can put index entries out of @rid order within a key group
      // (provisional identifiers). Checked per execution — the plan is cacheable across txs.
      var ridOrderHolds = ctx.getDatabaseSession().getTransactionInternal().getEntryCount() == 0;
      ctx.setSystemVariable(
          CommandContext.VAR_INDEX_ORDERED_PRE_SORTED, Boolean.valueOf(ridOrderHolds));
    }

    // Wrap each raw record into a MATCH row: { alias → record }
    return data.map(
        (result, context) -> {
          var newResult = new ResultInternal(context.getDatabaseSession());
          newResult.setMatchProperty(getAlias(), result);
          context.setSystemVariable(CommandContext.VAR_MATCHED, newResult);
          return newResult;
        });
  }

  @Override
  public boolean canBeCached() {
    return executionPlan == null || executionPlan.canBeCached();
  }

  /**
   * Exposes the scan sub-plan's steps so plan introspection can see the nested fetch, or an empty
   * list when this step carries no sub-plan.
   * <p>
   * The inherited default reports no children, which hides the sub-plan from every caller that
   * walks {@link ExecutionStep#getSubSteps()} — {@code EXPLAIN} result documents built by
   * {@link ExecutionStep#toResult}, and the index-usage scans in the test tree that ask whether a
   * plan fetches from an index. (No production index-usage scan reads this accessor;
   * {@code YTDBGraphQuery.usedIndexes} walks top-level steps and {@code getSubExecutionPlans()}
   * only.) {@link #prettyPrint} already inlines the same sub-plan, so the text rendering was the
   * only place the nested steps were visible.
   * <p>
   * The empty list means the pattern planner built this step without a sub-plan, which it does
   * for an alias a {@link MatchPrefetchStep} already loads — an alias whose estimated cardinality
   * is below {@code MatchExecutionPlanner.THRESHOLD} and whose filter does not depend on
   * {@code $matched}. That step reads the prefetch cache in {@link #internalStart} and would
   * never start a sub-plan, so its fetch lives under {@code MatchPrefetchStep}, which overrides
   * this accessor for the same reason. An alias the planner does not prefetch keeps its scan
   * here. The rule is about how the planner built the step, not about pattern shape: it holds for
   * an isolated node and for the root of an edge pattern alike.
   * <p>
   * A hash join's build plan is the one place a prefetched alias is scanned twice, and the
   * duplication is in the query rather than in this accessor. {@code HashJoinMatchStep}
   * materializes its build side before it starts its upstream, so the {@code MatchPrefetchStep}
   * ahead of it in the chain has not run and its cache does not exist yet; the build root's
   * sub-plan is the only source of build rows and the planner builds it for every alias. Both
   * the NOT anti-join and the hash-join branch builders work that way. A caller tallying fetches
   * through {@code getSubSteps()} therefore reads two class fetches for such an alias, and the
   * query performs two.
   * <p>
   * {@code getSubExecutionPlans()} deliberately keeps its empty default. Callers such as the
   * index-counting test helpers walk both accessors, so publishing the same nested steps through
   * both would make them count every nested fetch twice.
   */
  @Nonnull
  @Override
  public List<ExecutionStep> getSubSteps() {
    return executionPlan == null ? List.of() : List.copyOf(executionPlan.getSteps());
  }

  @Override
  public String prettyPrint(int depth, int indent) {
    var spaces = ExecutionStepInternal.getIndent(depth, indent);
    var result = new StringBuilder();
    result.append(spaces);
    result.append("+ SET \n");
    result.append(spaces);
    result.append("   ");
    result.append(getAlias());
    if (executionPlan != null) {
      result.append("\n");
      result.append(spaces);
      result.append("  AS\n");
      result.append(executionPlan.prettyPrint(depth + 1, indent));
    }

    return result.toString();
  }

  String getAlias() {
    return this.node.alias;
  }

  InternalExecutionPlan getSourcePlan() {
    return executionPlan;
  }

  MatchFirstStep withSourcePlan(InternalExecutionPlan sourcePlan, CommandContext context) {
    // A candidate source has scan order, not an index order requested by the query.
    return new MatchFirstStep(context, node.copy(), sourcePlan, false, profilingEnabled);
  }

  @Override
  public ExecutionStep copy(CommandContext ctx) {
    PatternNode nodeCopy = null;
    InternalExecutionPlan executionPlanCopy = null;

    if (node != null) {
      nodeCopy = node.copy();
    }
    if (executionPlan != null) {
      executionPlanCopy = executionPlan.copy(ctx);
    }

    return new MatchFirstStep(
        ctx, nodeCopy, executionPlanCopy, signalRidIndexOrder, profilingEnabled,
        prefetchedVariable != null);
  }
}
