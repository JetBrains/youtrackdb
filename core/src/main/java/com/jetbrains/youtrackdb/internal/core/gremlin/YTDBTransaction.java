package com.jetbrains.youtrackdb.internal.core.gremlin;

import com.jetbrains.youtrackdb.api.gremlin.YTDBGraphTraversal;
import com.jetbrains.youtrackdb.api.gremlin.YTDBGraphTraversalSource;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.QueryMetricsListener;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.QueryMonitoringMode;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.TransactionMetricsListener;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.TransactionMonitoringSettings;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransactionImpl;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.function.Consumer;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import org.apache.commons.lang3.function.FailableConsumer;
import org.apache.commons.lang3.function.FailableFunction;
import org.apache.tinkerpop.gremlin.structure.Transaction;
import org.apache.tinkerpop.gremlin.structure.util.AbstractTransaction;
import org.apache.tinkerpop.gremlin.structure.util.TransactionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class YTDBTransaction extends AbstractTransaction {

  private static final Logger logger = LoggerFactory.getLogger(YTDBTransaction.class);

  private Consumer<Transaction> readWriteConsumerInternal = READ_WRITE_BEHAVIOR.AUTO;
  private Consumer<Transaction> closeConsumerInternal = CLOSE_BEHAVIOR.ROLLBACK;

  private final CopyOnWriteArraySet<Consumer<Status>> transactionListeners =
      new CopyOnWriteArraySet<>();
  private final YTDBGraphImplAbstract graph;
  private DatabaseSessionEmbedded activeSession;
  private YTDBGraphImplAbstract.ThreadLocalState owningScope;
  private long activation;
  private Completion completion;
  private final Consumer<Status> sessionCloseListener = status -> closeCompletedSession();
  private TransactionRole transactionRole;
  private boolean strategyInspection;
  private int helperScopeDepth;

  private long monitoringGeneration;
  private TransactionMonitoringSettings monitoring = TransactionMonitoringSettings.EMPTY;

  public YTDBTransaction(YTDBGraphImplAbstract graph) {
    super(graph);
    this.graph = graph;
  }

  public static <X extends Exception> void executeInTX(
      FailableConsumer<YTDBGraphTraversalSource, X> code, YTDBGraphTraversalSource g) throws X {
    var ok = false;
    var tx = g.tx();
    var ytdbTx = tx instanceof YTDBTransaction localTx ? localTx : null;
    if (ytdbTx != null) {
      ytdbTx.enterHelperScope();
    }
    try {
      code.accept(tx.begin(YTDBGraphTraversalSource.class));
      ok = true;
    } finally {
      try {
        finishTx(ok, tx);
      } finally {
        if (ytdbTx != null) {
          ytdbTx.exitHelperScope();
        }
      }
    }
  }

  public static <X extends Exception> void executeInTX(
      FailableFunction<YTDBGraphTraversalSource, YTDBGraphTraversal<?, ?>, X> code,
      YTDBGraphTraversalSource g) throws X {
    var ok = false;
    var tx = g.tx();
    var ytdbTx = tx instanceof YTDBTransaction localTx ? localTx : null;
    if (ytdbTx != null) {
      ytdbTx.enterHelperScope();
    }
    try {
      var traversal = code.apply(tx.begin(YTDBGraphTraversalSource.class));
      traversal.iterate();
      ok = true;
    } finally {
      try {
        finishTx(ok, tx);
      } finally {
        if (ytdbTx != null) {
          ytdbTx.exitHelperScope();
        }
      }
    }
  }

  public static <X extends Exception, R> R computeInTx(
      FailableFunction<YTDBGraphTraversalSource, R, X> code, YTDBGraphTraversalSource g) throws X {
    var ok = false;
    R result;
    var tx = g.tx();
    var ytdbTx = tx instanceof YTDBTransaction localTx ? localTx : null;
    if (ytdbTx != null) {
      ytdbTx.enterHelperScope();
    }
    try {
      result = code.apply(tx.begin(YTDBGraphTraversalSource.class));
      ok = true;
    } finally {
      try {
        finishTx(ok, tx);
      } finally {
        if (ytdbTx != null) {
          ytdbTx.exitHelperScope();
        }
      }
    }
    return result;
  }

  private static void finishTx(boolean ok, Transaction tx) {
    if (tx.isOpen()) {
      if (ok) {
        try {
          tx.commit();
        } catch (Exception e) {
          logger.error("Failed to commit transaction", e);
          if (e instanceof RuntimeException re) {
            throw re;
          }
          throw new IllegalStateException("Failed to commit transaction", e);
        }
      } else {
        try {
          tx.rollback();
        } catch (Exception e) {
          logger.error("Failed to rollback transaction", e);
        }
      }
    }
  }

  /** Opens a transaction without making strategy inspection a caller operation. */
  public void readWriteForTraversalStrategy() {
    checkCommitOutcomeListenerAccess();
    if (isOpen()) {
      return;
    }
    // The read-write callback can apply strategies to another traversal before opening.
    var previousInspection = strategyInspection;
    strategyInspection = true;
    try {
      readWrite();
    } finally {
      strategyInspection = previousInspection;
    }
  }

  /** Returns whether real caller work has claimed the active transaction. */
  public boolean hasCallerTransaction() {
    return isOpen() && transactionRole == TransactionRole.CALLER_ACTIVE;
  }

  public void markTransactionControlBegin() {
    checkCommitOutcomeListenerAccess();
    if (isOpen()) {
      transactionRole = TransactionRole.CALLER_ACTIVE;
    }
  }

  public void checkCommitOutcomeListenerAccess() {
    var session = activeSession;
    if (session == null) {
      session = graph.cachedSession(this);
    }
    if (session != null) {
      session.checkCommitOutcomeListenerAccess();
    }
  }

  private void enterHelperScope() {
    checkCommitOutcomeListenerAccess();
    helperScopeDepth++;
    if (isOpen()) {
      transactionRole = TransactionRole.CALLER_ACTIVE;
    }
  }

  private void exitHelperScope() {
    helperScopeDepth--;
  }

  @Override
  public boolean isOpen() {
    if (activeSession != null) {
      return activeSession.isTxActive();
    }

    return false;
  }

  @Override
  public Transaction onReadWrite(Consumer<Transaction> consumer) {
    this.readWriteConsumerInternal =
        Optional.ofNullable(consumer)
            .orElseThrow(Exceptions::onReadWriteBehaviorCannotBeNull);
    return this;
  }

  @Override
  public Transaction onClose(Consumer<Transaction> consumer) {
    this.closeConsumerInternal =
        Optional.ofNullable(consumer)
            .orElseThrow(Exceptions::onReadWriteBehaviorCannotBeNull);
    return this;
  }

  @Override
  public void addTransactionListener(Consumer<Status> listener) {
    transactionListeners.add(listener);
  }

  @Override
  public void removeTransactionListener(Consumer<Status> listener) {
    transactionListeners.remove(listener);
  }

  @Override
  public void clearTransactionListeners() {
    transactionListeners.clear();
  }

  @Override
  protected void doClose() {
    checkCommitOutcomeListenerAccess();
    closeConsumerInternal.accept(this);
  }

  @Override
  protected void doReadWrite() {
    checkCommitOutcomeListenerAccess();
    readWriteConsumerInternal.accept(this);
    if (!strategyInspection && isOpen()) {
      transactionRole = TransactionRole.CALLER_ACTIVE;
    }
  }

  @Override
  public void open() {
    checkCommitOutcomeListenerAccess();
    super.open();
  }

  @Override
  protected void doOpen() {
    detachCompletedMonitoring();
    var ok = false;
    try {
      activeSession = graph.getUnderlyingDatabaseSession();
      owningScope = graph.currentScope();
      var frontend = activeSession.begin();
      frontend.setMonitoringSettings(monitoring);
      activation++;
      transactionRole = strategyInspection && helperScopeDepth == 0
          ? TransactionRole.INSPECTION_ONLY
          : TransactionRole.CALLER_ACTIVE;
      ok = true;
    } finally {
      if (!ok) {
        activeSession = null;
        transactionRole = null;
      }
    }
  }

  @Override
  public void commit() {
    complete(true);
  }

  @Override
  public void rollback() {
    complete(false);
  }

  private void complete(boolean commit) {
    // Match AbstractTransaction's read-write, database step, and listener order.
    readWrite();
    var frontend = followActiveFrontend();
    var previousCompletion = completion;
    // A sessionless notification can read the enclosing ID without changing settings cleanup.
    var inheritsId = activeSession == null && previousCompletion != null
        && previousCompletion.hasFrontendId() && ownsCompletedMonitoring(previousCompletion);
    var frontendId = frontend != null ? frontend.getId()
        : inheritsId ? previousCompletion.frontendId() : 0;
    var attempted = new Completion(activeSession, owningScope, activation, monitoringGeneration,
        frontend != null || inheritsId, frontendId);
    completion = attempted;
    try {
      if (commit) {
        doCommit();
      } else {
        doRollback();
      }
      if (commit) {
        fireOnCommit();
      } else {
        fireOnRollback();
      }
    } catch (RuntimeException | Error failure) {
      // A listener can reopen this transaction, even on the same pooled session.
      // Its session belongs to the newer activation, not this completion attempt.
      if (activation == attempted.activation()) {
        try {
          graph.closeCachedSession(attempted.scope(), attempted.session());
        } catch (RuntimeException | Error cleanupFailure) {
          if (failure != cleanupFailure) {
            failure.addSuppressed(cleanupFailure);
          }
        }
      }
      throw failure;
    } finally {
      // Following a session replacement keeps the same settings generation.
      if (ownsCompletedMonitoring(attempted)) {
        resetMonitoring();
      }
      // A callback can complete a reopened activation. Restore the enclosing attempt.
      completion = previousCompletion;
    }
  }

  void addSessionCloseListener() {
    // One stable listener per transaction preserves registration order and set deduplication.
    addTransactionListener(sessionCloseListener);
  }

  private void closeCompletedSession() {
    var completed = completion;
    if (completed == null || activation != completed.activation()) {
      return;
    }
    var session = completed.session();
    if (session != null && session.isTxActive()) {
      throw new IllegalStateException("Transaction is still active");
    }
    graph.closeCachedSession(completed.scope(), session);
  }

  private record Completion(DatabaseSessionEmbedded session,
      YTDBGraphImplAbstract.ThreadLocalState scope, long activation,
      long monitoringGeneration, boolean hasFrontendId, long frontendId) {
  }

  @Override
  protected void doCommit() throws TransactionException {
    if (activeSession != null) {
      var committingSettings = monitoring;
      try {
        activeSession.commit();
      } catch (RuntimeException | Error failure) {
        var attempted = completion;
        // Failed storage commit can roll back the frontend opened by the failure callback.
        // Clear the inherited settings only if that reopen lost its frontend on the same session.
        if (activation != attempted.activation() && activeSession == attempted.session()
            && owningScope == attempted.scope()
            && monitoringGeneration == attempted.monitoringGeneration()
            && monitoring == committingSettings
            && (activeSession.isClosed()
                || (activeSession.isActiveOnCurrentThread() && !activeSession.isTxActive()))) {
          resetMonitoring();
        }
        throw failure;
      } finally {
        activeSession = null;
        transactionRole = null;
      }
    }
  }

  @Override
  protected void doRollback() throws TransactionException {
    if (activeSession != null) {
      try {
        activeSession.rollback();
      } finally {
        activeSession = null;
        transactionRole = null;
      }
    }
  }

  @SuppressWarnings("unchecked")
  @Override
  public YTDBGraphTraversalSource begin() {
    return new YTDBGraphTraversalSource(graph);
  }

  @Override
  protected void fireOnCommit() {
    this.transactionListeners.forEach(c -> c.accept(Status.COMMIT));
  }

  @Override
  protected void fireOnRollback() {
    this.transactionListeners.forEach(c -> c.accept(Status.ROLLBACK));
  }

  private boolean ownsCompletedMonitoring(Completion attempt) {
    return activation == attempt.activation()
        && monitoringGeneration == attempt.monitoringGeneration();
  }

  private void detachCompletedMonitoring() {
    // A callback can prepare new settings before it opens a new wrapper transaction.
    if (completion != null && activeSession == null && ownsCompletedMonitoring(completion)) {
      resetMonitoring();
      monitoringGeneration++;
    }
  }

  private void resetMonitoring() {
    monitoring = TransactionMonitoringSettings.EMPTY;
  }

  private FrontendTransactionImpl followActiveFrontend() {
    if (activeSession == null) {
      return null;
    }
    var current = activeSession.getActiveTransactionOrNull();
    // A session can replace its transaction without closing the Gremlin wrapper.
    if (current != null && current.monitoringSettings() != monitoring) {
      current.setMonitoringSettings(monitoring);
    }
    return current;
  }

  /// Returns the active session transaction without opening a transaction.
  @Nullable public FrontendTransactionImpl activeFrontendForQuery() {
    return activeSession == null ? null : activeSession.getActiveTransactionOrNull();
  }

  private TransactionMonitoringSettings monitoringForConfiguration() {
    detachCompletedMonitoring();
    var frontend = followActiveFrontend();
    if (monitoring == TransactionMonitoringSettings.EMPTY) {
      monitoring = new TransactionMonitoringSettings();
      if (frontend != null) {
        frontend.setMonitoringSettings(monitoring);
      }
    }
    return monitoring;
  }

  public DatabaseSessionEmbedded getDatabaseSession() {
    if (activeSession == null) {
      throw new IllegalStateException("Transaction is not active");
    }

    return activeSession;
  }

  /// Sets an explicit tracking identifier for this transaction.
  /// Without it, completion uses the frontend transaction's numeric identifier.
  /// The explicit identifier is absent in the settings unless the caller supplies it.
  /// Configure before open to apply the setting to the next transaction.
  public YTDBTransaction withTrackingId(@Nonnull String trackingId) {
    Objects.requireNonNull(trackingId);
    monitoringForConfiguration().setExplicitTrackingId(trackingId);
    return this;
  }

  /// Sets the timing mode for the current transaction or the next transaction to open.
  /// Lightweight mode uses approximate clocks. Exact mode uses precise clocks at higher cost.
  public YTDBTransaction withQueryMonitoringMode(@Nonnull QueryMonitoringMode mode) {
    Objects.requireNonNull(mode);
    monitoringForConfiguration().setMode(mode);
    return this;
  }

  /// Adds a query metrics listener in embedded mode.
  /// Query completion calls process-wide listeners first, then these listeners in insertion order.
  /// This method has the same support level as [QueryMetricsListener].
  /// Adding the same object again leaves its position unchanged.
  /// Distinct objects stay registered even if they compare equal.
  /// This setting applies to the active transaction or the next transaction to open.
  /// It does not carry over after completion.
  /// Query completion fixes its selection and transaction values at the first advance.
  /// See [com.jetbrains.youtrackdb.api.YourTracks#registerGlobalQueryListener] for delivery rules.
  public YTDBTransaction withQueryListener(@Nonnull QueryMetricsListener listener) {
    Objects.requireNonNull(listener);
    monitoringForConfiguration().addQueryListener(listener);
    return this;
  }

  /// Returns whether configured query listeners enable monitoring on their own.
  public boolean isQueryMetricsEnabled() {
    var listeners = monitoring.queryListeners();
    return !listeners.isEmpty()
        && (listeners.size() != 1 || listeners.getFirst() != QueryMetricsListener.NO_OP);
  }

  public @Nonnull QueryMonitoringMode getQueryMonitoringMode() {
    return monitoring.mode();
  }

  /// Returns the explicit tracking identifier or the active frontend's numeric identifier.
  /// During completion, the numeric identifier remains available with the completed settings.
  /// Throws if no identifier is available.
  public @Nonnull String getTrackingId() {
    var frontend = followActiveFrontend();
    var explicit = monitoring.getExplicitTrackingId();
    if (explicit != null) {
      return explicit;
    }
    if (frontend != null) {
      return frontend.getFallbackTrackingId();
    }
    var attempted = completion;
    if (attempted != null && attempted.hasFrontendId() && ownsCompletedMonitoring(attempted)) {
      return Long.toString(attempted.frontendId());
    }
    throw new IllegalStateException("Transaction is not active");
  }

  /// Returns the settings for the active frontend transaction or the settings prepared before open.
  /// A Gremlin status callback can read the completed settings here even after the frontend closes.
  /// The wrapper keeps these settings through teardown unless a callback prepares a new transaction.
  public TransactionMonitoringSettings monitoringSettings() {
    followActiveFrontend();
    return monitoring;
  }

  /// Returns the listener that delivers to the configured query listeners in insertion order.
  public QueryMetricsListener getQueryMetricsListener() {
    return monitoring.queryDispatch();
  }

  /// Adds an embedded write-commit listener after any process-wide listeners.
  /// Commit start fixes the selection. Configured listeners run in insertion order.
  /// See [TransactionMetricsListener] for the delivery and failure rules.
  /// This method has the same support level as [TransactionMetricsListener].
  /// Adding the same object again leaves its position unchanged.
  /// Distinct objects stay registered even if they compare equal.
  /// This setting applies to the active transaction or the next transaction to open.
  /// It does not carry over after completion.
  public YTDBTransaction withTransactionListener(@Nonnull TransactionMetricsListener listener) {
    Objects.requireNonNull(listener);
    monitoringForConfiguration().addTransactionListener(listener);
    return this;
  }

  public boolean isTransactionMetricsEnabled() {
    return monitoring.hasTransactionListeners();
  }

  /// Stores a slow-query threshold for the active transaction or the next transaction to open.
  /// Query completion captures the threshold at first advance and reports it in nanoseconds.
  /// A value above the range of a long reports [Long#MAX_VALUE].
  /// An unset threshold is absent. Zero is a valid threshold. This method does not compare times.
  /// @throws NullPointerException if the threshold is null
  /// @throws IllegalArgumentException if the threshold is negative
  public YTDBTransaction withSlowQueryThresholdOverride(@Nonnull Duration threshold) {
    Objects.requireNonNull(threshold, "Slow-query threshold must not be null");
    if (threshold.isNegative()) {
      throw new IllegalArgumentException("Slow-query threshold must not be negative");
    }
    monitoringForConfiguration().setSlowQueryThresholdOverride(threshold);
    return this;
  }

  private enum TransactionRole {
    INSPECTION_ONLY, CALLER_ACTIVE
  }
}
