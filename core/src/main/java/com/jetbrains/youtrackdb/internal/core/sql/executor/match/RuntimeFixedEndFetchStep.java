package com.jetbrains.youtrackdb.internal.core.sql.executor.match;

import com.jetbrains.youtrackdb.internal.core.command.CommandContext;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.id.ChangeableRecordId;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.query.ExecutionStep;
import com.jetbrains.youtrackdb.internal.core.sql.executor.AbstractExecutionStep;
import com.jetbrains.youtrackdb.internal.core.sql.executor.resultset.ExecutionStream;
import java.util.List;

/** Fetches a requested build root with the same loader as a literal RID. */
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
    return ExecutionStream.loadIterator(List.of(snapshot).iterator(), false);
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
