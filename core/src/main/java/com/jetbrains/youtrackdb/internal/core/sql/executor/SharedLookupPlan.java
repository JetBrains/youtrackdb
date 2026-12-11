package com.jetbrains.youtrackdb.internal.core.sql.executor;

import com.jetbrains.youtrackdb.internal.core.command.CommandContext;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.index.PropertyIndexDefinition;
import com.jetbrains.youtrackdb.internal.core.query.ExecutionStep;
import com.jetbrains.youtrackdb.internal.core.query.Result;
import com.jetbrains.youtrackdb.internal.core.sql.executor.resultset.ExecutionStream;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLAndBlock;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLBaseExpression;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLBinaryCondition;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLBooleanExpression;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLIdentifier;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLLimit;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLNamedParameter;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLOrBlock;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLPositionalParameter;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLSelectStatement;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLWhereClause;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/** A session-free template binds its unchanged chain to a single execution context. */
final class SharedLookupPlan extends SelectExecutionPlan {

  private final SelectExecutionPlan template;
  private final SQLIdentifier target;
  @Nullable private SQLSelectStatement genericStatementSource;

  private SharedLookupPlan(SelectExecutionPlan template, SQLIdentifier target,
      CommandContext context) {
    super(context, List.of());
    this.template = template;
    this.target = target;
  }

  @Nullable static Function<CommandContext, InternalExecutionPlan> prepare(
      SelectExecutionPlan plan, SQLIdentifier target, String property, SQLBinaryCondition equality,
      SQLLimit limit) {
    if (plan.getClass() != SelectExecutionPlan.class || !plan.hasUnpublishedLookupMetadata()) {
      return null;
    }
    // This family has no ORDER BY. The planner cannot establish either ordering fact.
    var order = plan.getOrderReport();
    if (order == null || order.fullOrderCovered() || order.ridOrderWithinEqualKeys()) {
      return null;
    }
    var steps = plan.getSteps();
    if (steps.size() != (limit == null ? 4 : 5)
        || !exact(steps.get(0), FetchFromIndexStep.class)
        || !exact(steps.get(1), GetValueFromIndexEntryStep.class)
        || !exact(steps.get(2), FilterStep.class)
        || !exact(steps.get(3), FilterByClassStep.class)
        || (limit != null && !exact(steps.get(4), LimitExecutionStep.class))) {
      return null;
    }
    for (int i = 0; i < steps.size(); i++) {
      var step = (AbstractExecutionStep) steps.get(i);
      if (step.isProfilingEnabled() || step.prev != (i == 0 ? null : steps.get(i - 1))
          || step.next != (i + 1 == steps.size() ? null : steps.get(i + 1))) {
        return null;
      }
    }
    if (limit != null && !((LimitExecutionStep) steps.get(4)).usesLimit(limit)) {
      return null;
    }
    var classStep = (FilterByClassStep) steps.get(3);
    if (classStep.getIdentifier() != target
        || !target.getStringValue().equals(classStep.getClassName())) {
      return null;
    }
    var records = (GetValueFromIndexEntryStep) steps.get(1);
    if (!records.hasPlainCollectionIds()) {
      return null;
    }
    // The direct class lookup restricts resolution to the target's polymorphic collections.
    var ids = records.getFilterCollectionIds();
    var schema = plan.ctx.getDatabaseSession().getMetadata().getImmutableSchemaSnapshot();
    var type = schema.getClassInternal(target.getStringValue());
    if (type == null || !Arrays.equals(ids, type.getPolymorphicCollectionIds())) {
      return null;
    }
    var scan = (FetchFromIndexStep) steps.getFirst();
    if (!scan.isOrderAsc() || !scan.isNullsFirst()) {
      return null;
    }
    var desc = scan.getDesc();
    if (!exact(desc, IndexSearchDescriptor.class)
        || desc.getAdditionalRangeCondition() != null) {
      return null;
    }
    var index = desc.getIndex();
    if (index == null || !index.isUnique()) {
      return null;
    }
    var definition = index.getDefinition();
    var filterStep = (FilterStep) steps.get(2);
    var where = filterStep.getWhereClause();
    if (definition == null || definition.getClass() != PropertyIndexDefinition.class
        || !definition.getProperties().equals(List.of(property))
        || !matches(desc.getKeyCondition(), equality)
        || !matchesFilter(desc.getRemainingCondition(), equality)
        || filterStep.getTimeoutMillis() != -1
        || !exact(where, SQLWhereClause.class) || where.getFlattened() != null
        || !matchesFilter(where.getBaseExpression(), equality)) {
      return null;
    }

    // Build the canonical unordered chain and leave run state unset.
    var template = new SelectExecutionPlan(null);
    var key = and(SQLSelectStatement.copyLookupEquality(equality));
    var filter = new SQLWhereClause(-1);
    filter.setBaseExpression(detachedFilter(key));
    var descriptor = new IndexSearchDescriptor(index, key, null, filter.getBaseExpression());
    template.chain(new FetchFromIndexStep.SharedEqualityStep(descriptor, bindingOperand(equality)));
    template.chain(new GetValueFromIndexEntryStep(null, new IntArrayList(ids), false));
    template.chain(new SharedFilterStep(filter));
    var detachedTarget = SQLSelectStatement.copyLookupIdentifier(target);
    template.chain(new FilterByClassStep(detachedTarget, null, false));
    if (limit != null) {
      template.chain(new LimitExecutionStep(limit.copy(), null, false));
    }
    return ctx -> new SharedLookupPlan(template, detachedTarget, ctx);
  }

  private static Object bindingOperand(SQLBinaryCondition equality) {
    var base = (SQLBaseExpression) equality.getRight().getMathExpression();
    var literal = base.getStringLiteralValue();
    if (literal != null) {
      return literal;
    }

    // The parser's serialized operand exposes the exact name and slot without evaluating SQL.
    // Read it only at publication and keep no result object or session in the template.
    Result parameter = base.serialize(null).getProperty("inputParam");
    if (SQLNamedParameter.class.getName().equals(parameter.getProperty("__class"))) {
      var named = new SQLNamedParameter(-1);
      named.deserialize(parameter);
      return named;
    }
    return SQLPositionalParameter.forSlot(parameter.getProperty("paramNumber"));
  }

  private static boolean matchesFilter(SQLBooleanExpression expression,
      SQLBinaryCondition equality) {
    return exact(expression, SQLOrBlock.class)
        && matches(onlyChild(((SQLOrBlock) expression).getSubBlocks()), equality);
  }

  private static boolean matches(SQLBooleanExpression expression, SQLBinaryCondition equality) {
    return exact(expression, SQLAndBlock.class)
        && onlyChild(((SQLAndBlock) expression).getSubBlocks()) instanceof SQLBinaryCondition actual
        && SQLSelectStatement.sameLookupEquality(actual, equality);
  }

  private static boolean exact(Object value, Class<?> type) {
    return value != null && value.getClass() == type;
  }

  private static SQLBooleanExpression onlyChild(List<SQLBooleanExpression> children) {
    return children != null && children.size() == 1 ? children.getFirst() : null;
  }

  private static SQLAndBlock and(SQLBinaryCondition equality) {
    var block = new SQLAndBlock(-1);
    block.addSubBlock(equality);
    return block;
  }

  private static SQLAndBlock detachedKey(SQLAndBlock key) {
    return and(SQLSelectStatement.copyLookupEquality(
        (SQLBinaryCondition) key.getSubBlocks().getFirst()));
  }

  private static SQLOrBlock detachedFilter(SQLAndBlock key) {
    var filter = new SQLOrBlock(-1);
    filter.addSubBlock(detachedKey(key));
    return filter;
  }

  static final class SharedFilterStep extends FilterStep {

    SharedFilterStep(SQLWhereClause filter) {
      super(filter, null, -1, false);
    }

    private SQLOrBlock detachedExpression() {
      var filter = (SQLOrBlock) getWhereClause().getBaseExpression();
      return detachedFilter((SQLAndBlock) filter.getSubBlocks().getFirst());
    }

    @Override
    void registerWhere(CommandContext ctx) {
      // The run context exposes its registered nodes. Give it a private predicate.
      ctx.registerBooleanExpression(detachedExpression());
    }

    @Override
    public ExecutionStep copy(CommandContext context) {
      var where = new SQLWhereClause(-1);
      where.setBaseExpression(detachedExpression());
      return new FilterStep(where, context, getTimeoutMillis(), false);
    }
  }

  @Override
  public ExecutionStream start() {
    return template.startWithContext(ctx);
  }

  @Override
  public void close() {
    // The result set owns the per-start stream. The shared chain has no run state to close.
  }

  @Override
  public OrderReport getOrderReport() {
    return template.getOrderReport();
  }

  @Override
  public boolean hasTopLevelIndexFetch() {
    // Inspect the shared chain directly. Diagnostic step inspection copies it.
    return template.hasTopLevelIndexFetch();
  }

  @Override
  public @Nonnull List<ExecutionStep> getSteps() {
    return copy(ctx).getSteps();
  }

  @Override
  public @Nonnull String prettyPrint(int depth, int indent) {
    return template.prettyPrint(depth, indent);
  }

  @Override
  public @Nonnull Result toResult(@Nullable DatabaseSessionEmbedded session) {
    return ((SelectExecutionPlan) copy(ctx)).toResult(session);
  }

  @Override
  public Result serialize(DatabaseSessionEmbedded session) {
    return copy(ctx).serialize(session);
  }

  @Override
  public void setGenericStatementFrom(SQLSelectStatement statement) {
    genericStatementSource = statement;
  }

  @Override
  public String getGenericStatement() {
    // Use the calling SELECT to preserve the spelling and placeholders of its generic text.
    var source = genericStatementSource;
    if (source != null) {
      super.setGenericStatement(source.toGenericStatement());
      genericStatementSource = null;
    }
    return super.getGenericStatement();
  }

  @Override
  public InternalExecutionPlan copy(CommandContext context) {
    var copy = new SelectExecutionPlan(context);
    copy.setStatement(getStatement());
    copy.setOrderReport(getOrderReport());

    // Inspection can expose steps and parser nodes. Rebuild the chain with private nodes.
    var scan = (FetchFromIndexStep) template.steps.getFirst();
    var desc = scan.getDesc();
    var filter = (FilterStep) template.steps.get(2).copy(context);
    copy.chain(scan.lookupCopy(new IndexSearchDescriptor(desc.getIndex(),
        detachedKey((SQLAndBlock) desc.getKeyCondition()), null,
        filter.getWhereClause().getBaseExpression()), context));
    var ids = ((GetValueFromIndexEntryStep) template.steps.get(1)).getFilterCollectionIds();
    copy.chain(new GetValueFromIndexEntryStep(
        context, new IntArrayList(ids), false));
    copy.chain(filter);
    copy.chain(new FilterByClassStep(SQLSelectStatement.copyLookupIdentifier(target), context,
        false));
    if (template.steps.size() == 5) {
      copy.chain((ExecutionStepInternal) template.steps.getLast().copy(context));
    }
    return copy;
  }
}
