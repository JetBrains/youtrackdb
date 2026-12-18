package com.jetbrains.youtrackdb.internal.core.sql.executor.match;

/** A requested runtime fixed end cannot use the forward build. Leave the traversal native. */
public final class FixedEndPlanningException extends RuntimeException {

  public FixedEndPlanningException() {
    super("MATCH cannot plan the requested runtime fixed end");
  }
}
