package com.jetbrains.youtrackdb.internal.core.sql.executor.match;

import com.jetbrains.youtrackdb.api.exception.RecordNotFoundException;
import com.jetbrains.youtrackdb.internal.common.concur.TimeoutException;
import com.jetbrains.youtrackdb.internal.core.command.CommandContext;
import com.jetbrains.youtrackdb.internal.core.db.record.record.DBRecord;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.RuntimeRidStart;
import com.jetbrains.youtrackdb.internal.core.id.ChangeableRecordId;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.query.ExecutionStep;
import com.jetbrains.youtrackdb.internal.core.sql.executor.AbstractExecutionStep;
import com.jetbrains.youtrackdb.internal.core.sql.executor.ExecutionStepInternal;
import com.jetbrains.youtrackdb.internal.core.sql.executor.ResultInternal;
import com.jetbrains.youtrackdb.internal.core.sql.executor.resultset.ExecutionStream;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLWhereClause;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/** Direct MATCH source for persistent RIDs supplied by the current execution. */
public final class RuntimeRidStartStep extends AbstractExecutionStep {

  private final RuntimeRidStart start;
  private final SQLWhereClause remainingFilter;

  public RuntimeRidStartStep(
      RuntimeRidStart start,
      SQLWhereClause remainingFilter,
      CommandContext ctx,
      boolean profilingEnabled) {
    super(ctx, profilingEnabled);
    this.start = Objects.requireNonNull(start);
    this.remainingFilter = remainingFilter;
  }

  @Override
  public ExecutionStream internalStart(CommandContext ctx) throws TimeoutException {
    if (prev != null) {
      prev.start(ctx).close(ctx);
    }

    var parameters = ctx.getInputParameters();
    var value = parameters == null ? null : parameters.get(start.parameterSlot());
    if (start.listLength() > 0) {
      return startList(value, ctx);
    }
    if (!(value instanceof RID rid) || !rid.isPersistent()) {
      throw new IllegalStateException("runtime RID start requires a persistent RID for alias "
          + start.alias());
    }
    // Copy the coordinates before the load. A caller can bind a changeable RID whose position
    // changes at commit, but neither the step nor its template may retain that object.
    var boundRid = new RecordId(rid);
    var session = ctx.getDatabaseSession();
    // Unlike MatchEdgeTraverser.matchesClass, an unowned collection must not trigger a load.
    if (!MatchEdgeTraverser.ridBelongsToClass(boundRid, start.aliasClass(), session)) {
      return ExecutionStream.empty();
    }

    DBRecord loaded;
    try {
      loaded = session.load(boundRid);
    } catch (RecordNotFoundException notFound) {
      return ExecutionStream.empty();
    }
    var record = new ResultInternal(session, loaded);
    if (remainingFilter != null && !remainingFilter.matchesFilters(record, ctx)) {
      return ExecutionStream.empty();
    }
    var row = new ResultInternal(session);
    row.setProperty(start.alias(), record);
    return ExecutionStream.singleton(row).map((result, context) -> {
      context.setSystemVariable(CommandContext.VAR_MATCHED, result);
      return result;
    });
  }

  private ExecutionStream startList(Object value, CommandContext ctx) {
    if (!(value instanceof List<?> list) || list.size() != start.listLength()) {
      throw invalidList("expected a list of length " + start.listLength());
    }

    var schema = ctx.getDatabaseSession().getMetadata().getImmutableSchemaSnapshot();
    var aliasClass = schema.getClassInternal(start.aliasClass());
    var snapshot = new RID[start.listLength()];
    var members = list.iterator();
    // Validate the entire binding before opening the loader. Resolve the alias class once and
    // reuse immutable coordinates. Mutable RIDs cannot change what the loader sees.
    for (int i = 0; i < snapshot.length; i++) {
      if (!members.hasNext()) {
        throw invalidList("length changed while binding");
      }
      if (!(members.next() instanceof RID rid)) {
        throw invalidList("expected a persistent RID at index " + i);
      }
      var coordinate = switch (rid) {
        case RecordId immutable -> immutable;
        // Read both coordinates from the same atomic backing value.
        case ChangeableRecordId changeable -> changeable.copy();
        default -> new RecordId(rid);
      };
      if (!coordinate.isPersistent()) {
        throw invalidList("expected a persistent RID at index " + i);
      }
      if (aliasClass == null
          || !aliasClass.hasPolymorphicCollectionId(coordinate.getCollectionId())) {
        throw invalidList("RID collection is outside the alias class at index " + i);
      }
      snapshot[i] = coordinate;
    }
    if (members.hasNext()) {
      throw invalidList("length changed while binding");
    }

    var records = ExecutionStream.loadIterator(Arrays.asList(snapshot).iterator(), true);
    if (remainingFilter != null) {
      records = records.filter(
          (record, context) -> remainingFilter.matchesFilters(record, context) ? record : null);
    }
    return records.map((record, context) -> {
      var row = new ResultInternal(context.getDatabaseSession());
      row.setMatchProperty(start.alias(), record);
      context.setSystemVariable(CommandContext.VAR_MATCHED, row);
      return row;
    });
  }

  private IllegalStateException invalidList(String reason) {
    return new IllegalStateException("runtime RID list start for alias " + start.alias()
        + ": " + reason);
  }

  @Override
  public boolean canBeCached() {
    // The template retains no bound RID, loaded record, or schema snapshot; copies own their filters.
    return true;
  }

  @Override
  public ExecutionStep copy(CommandContext ctx) {
    return new RuntimeRidStartStep(
        start, remainingFilter == null ? null : remainingFilter.copy(), ctx, profilingEnabled);
  }

  @Override
  public String prettyPrint(int depth, int indent) {
    var text = new StringBuilder(ExecutionStepInternal.getIndent(depth, indent))
        .append(start.listLength() == 0 ? "+ FETCH FROM RID PARAMETER"
            : "+ FETCH FROM RID LIST PARAMETER");
    if (profilingEnabled) {
      text.append(" (").append(getCostFormatted()).append(")");
    }
    return text.append("\n")
        .append(ExecutionStepInternal.getIndent(depth, indent))
        .append("  alias ").append(start.alias())
        .append(" class ").append(start.aliasClass())
        .append(start.listLength() == 0 ? " RID ?" : " RID list ? length " + start.listLength())
        .toString();
  }
}
