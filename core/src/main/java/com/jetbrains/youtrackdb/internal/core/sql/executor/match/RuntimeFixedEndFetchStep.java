package com.jetbrains.youtrackdb.internal.core.sql.executor.match;

import com.jetbrains.youtrackdb.api.exception.RecordNotFoundException;
import com.jetbrains.youtrackdb.internal.core.command.CommandContext;
import com.jetbrains.youtrackdb.internal.core.db.record.record.Entity;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.id.ChangeableRecordId;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.id.RecordIdInternal;
import com.jetbrains.youtrackdb.internal.core.query.ExecutionStep;
import com.jetbrains.youtrackdb.internal.core.sql.executor.AbstractExecutionStep;
import com.jetbrains.youtrackdb.internal.core.sql.executor.ResultInternal;
import com.jetbrains.youtrackdb.internal.core.sql.executor.resultset.ExecutionStream;

/** Loads a requested build root as a Gremlin vertex before the class filter runs. */
final class RuntimeFixedEndFetchStep extends AbstractExecutionStep {

  private final int slot;

  RuntimeFixedEndFetchStep(int slot, CommandContext ctx, boolean profiling) {
    super(ctx, profiling);
    this.slot = slot;
  }

  @Override
  public ExecutionStream internalStart(CommandContext ctx) {
    var parameters = ctx.getInputParameters();
    if (parameters == null || !(parameters.get(slot) instanceof RID rid)) {
      throw new IllegalStateException("A requested MATCH exclusion build needs its RID binding");
    }
    // Snapshot coordinates for this stream. Do not retain the caller's changeable RID.
    var snapshot = rid instanceof ChangeableRecordId changeable
        ? changeable.copy() : new RecordId(rid);
    if (!((RecordIdInternal) snapshot).isValidPosition()) {
      return ExecutionStream.empty();
    }
    var session = ctx.getDatabaseSession();
    Entity entity;
    try {
      entity = session.getActiveTransaction().loadEntity(snapshot);
    } catch (RecordNotFoundException missing) {
      return ExecutionStream.empty();
    }
    return ExecutionStream.singleton(ResultInternal.fromLoadedRecord(session, entity.asVertex()));
  }

  @Override
  public boolean canBeCached() {
    return true;
  }

  @Override
  public ExecutionStep copy(CommandContext ctx) {
    return new RuntimeFixedEndFetchStep(slot, ctx, profilingEnabled);
  }
}
