/*
 *
 *
 *  *
 *  *  Licensed under the Apache License, Version 2.0 (the "License");
 *  *  you may not use this file except in compliance with the License.
 *  *  You may obtain a copy of the License at
 *  *
 *  *       http://www.apache.org/licenses/LICENSE-2.0
 *  *
 *  *  Unless required by applicable law or agreed to in writing, software
 *  *  distributed under the License is distributed on an "AS IS" BASIS,
 *  *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  *  See the License for the specific language governing permissions and
 *  *  limitations under the License.
 *  *
 *
 *
 */
package com.jetbrains.youtrackdb.internal.core.command;

import com.jetbrains.youtrackdb.internal.common.concur.TimeoutException;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.query.ExecutionStep;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLBooleanExpression;
import java.util.List;
import java.util.Map;
import javax.annotation.Nullable;

/**
 * Basic interface for commands. Manages the context variables during execution.
 */
public interface CommandContext {

  // ---- System variable IDs for hot-path context variables ----
  // These bypass all string processing in getVariable/setVariable and use a fast
  // int-keyed map. SQL expressions that reference these names (e.g. "$matched.alias")
  // still work through the string-based getVariable fallback.

  /** The current record being processed (used by projections, method calls, etc.). */
  int VAR_CURRENT = 0;
  /** The candidate record being evaluated in a MATCH filter or WHILE condition. */
  int VAR_CURRENT_MATCH = 1;
  /** The current MATCH result row (used by downstream WHERE clauses via $matched). */
  int VAR_MATCHED = 2;
  /** The current recursion depth in a MATCH WHILE/maxDepth traversal. */
  int VAR_DEPTH = 3;
  /** True when IndexOrderedEdgeStep output is pre-sorted by ORDER BY key. */
  int VAR_INDEX_ORDERED_PRE_SORTED = 4;
  // Next available ID: 5

  /** Immutable roles assigned by internal expression builders, never inferred from user names. */
  enum InternalVariable {
    CURRENT(VAR_CURRENT, "current"), CURRENT_MATCH(VAR_CURRENT_MATCH,
        "currentMatch"), MATCHED(VAR_MATCHED, "matched"), DEPTH(VAR_DEPTH, "depth");

    final int id;
    final String variableName;

    InternalVariable(int id, String variableName) {
      this.id = id;
      this.variableName = variableName;
    }

    public String getVariableName() {
      return variableName;
    }
  }

  /**
   * Reads a plan-time internal role with named-variable precedence and dynamic-value resolution.
   * Context implementations without a direct route retain their ordinary lookup behavior.
   */
  default Object getInternalVariable(InternalVariable variable) {
    return getVariable(variable.variableName);
  }

  void registerBooleanExpression(SQLBooleanExpression expression);

  List<SQLBooleanExpression> getParentWhereExpressions();

  enum TIMEOUT_STRATEGY {
    RETURN, EXCEPTION
  }

  Object getVariable(String iName);

  /** Reads an internal name preprocessed at plan construction, with ordinary scope semantics. */
  default Object getVariableByReference(ContextVariableReference variable) {
    return getVariable(variable.name);
  }

  Object getVariable(String iName, Object iDefaultValue);

  CommandContext setVariable(String iName, Object iValue);

  <T> void setSystemVariable(int id, T value);

  boolean hasSystemVariable(int id);

  @SuppressWarnings("TypeParameterUnusedInFormals")
  <T> T getSystemVariable(int id);

  CommandContext incrementVariable(String getNeighbors);

  Map<String, Object> getVariables();

  CommandContext getParent();

  CommandContext setParent(CommandContext iParentContext);

  CommandContext setChild(CommandContext context);

  /**
   * Updates a counter. Used to record metrics.
   *
   * @param iName  Metric's name
   * @param iValue delta to add or subtract
   * @return the updated metric value, or -1 if metrics are not being recorded
   */
  long updateMetric(String iName, long iValue);

  boolean isRecordingMetrics();

  CommandContext setRecordingMetrics(boolean recordMetrics);

  void beginExecution(long timeoutMs, TIMEOUT_STRATEGY iStrategy);

  /**
   * Check if timeout is elapsed, if defined.
   *
   * @return false if it the timeout is elapsed and strategy is "return"
   * @throws TimeoutException if the strategy is "exception" (default)
   */
  boolean checkTimeout();

  Map<Object, Object> getInputParameters();

  void setInputParameters(Map<Object, Object> inputParameters);

  /**
   * Merges a context with current one.
   *
   * @param iContext the context to merge into this one
   */
  void merge(CommandContext iContext);

  @Nullable DatabaseSessionEmbedded getDatabaseSession();

  void setDatabaseSession(DatabaseSessionEmbedded session);

  /** True for the context of an admitted cache template, which has no session. */
  boolean isDetachedPlanTemplate();

  void declareScriptVariable(String varName);

  boolean isScriptVariableDeclared(String varName);

  /**
   * Returns {@code true} if predicate push-down into ExpandStep should be
   * skipped during plan compilation. Used by materialized LET groups to
   * preserve the outer FilterStep when replacing SubQueryStep with
   * ListSourceStep.
   */
  boolean isSkipExpandPushDown();

  void setSkipExpandPushDown(boolean skip);

  /**
   * Returns {@code true} when the statement being planned runs as a per-record LET subquery with
   * the {@link com.jetbrains.youtrackdb.internal.core.sql.executor.LetQueryStep} hosting contract.
   * The correlated RID fetch fast path is allowed only in that host.
   */
  boolean isLetHostedCorrelatedRidFetch();

  void setLetHostedCorrelatedRidFetch(boolean value);

  void startProfiling(ExecutionStep step);

  void endProfiling(ExecutionStep step);

  StepStats getStats(ExecutionStep step);
}
