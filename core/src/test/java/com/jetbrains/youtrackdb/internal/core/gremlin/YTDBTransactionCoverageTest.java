package com.jetbrains.youtrackdb.internal.core.gremlin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.api.exception.ConcurrentModificationException;
import com.jetbrains.youtrackdb.api.gremlin.YTDBGraphTraversalSource;
import com.jetbrains.youtrackdb.api.gremlin.tokens.YTDBQueryConfigParam;
import com.jetbrains.youtrackdb.internal.SequentialTest;
import com.jetbrains.youtrackdb.internal.common.profiler.Ticker;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.QueryMetricsListener;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.QueryMonitoringMode;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.TransactionMetricsListener;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.TransactionMonitoringSettings;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.YTDBQueryMetricsStep;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.YTDBQueryMetricsStrategy;
import com.jetbrains.youtrackdb.internal.core.YouTrackDBEnginesManager;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.SessionListener;
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransactionImpl;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.apache.commons.configuration2.BaseConfiguration;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__;
import org.apache.tinkerpop.gremlin.process.traversal.util.DefaultTraversalStrategies;
import org.apache.tinkerpop.gremlin.structure.Transaction;
import org.junit.Test;
import org.junit.experimental.categories.Category;

/**
 * Targets the {@link YTDBTransaction} listener / monitoring API surface that is otherwise
 * exercised only by JMH benchmarks and the higher-level
 * {@link GraphSuspendedTransactionTest}. Each test exercises a single contract:
 *
 * <ul>
 *   <li>{@code onReadWrite}/{@code onClose} accept a non-null consumer and return {@code this};
 *   <li>{@code onReadWrite}/{@code onClose} reject {@code null};
 *   <li>{@code addTransactionListener}/{@code removeTransactionListener}/
 *       {@code clearTransactionListeners} maintain a thread-safe listener set;
 *   <li>{@code withTrackingId} / {@code withQueryMonitoringMode} / {@code withQueryListener} /
 *       {@code withTransactionListener} are fluent setters returning {@code this} and
 *       reflected by the {@code is*Enabled} / {@code getQuery*} accessors;
 *   <li>{@code getTrackingId} returns the configured value or falls back to the active
 *       transaction's id when no tracking-id was set;
 *   <li>{@code getDatabaseSession} on a closed transaction throws.
 * </ul>
 *
 * <p>The class extends {@link GraphBaseTest} for the per-method graph fixture; a fresh
 * {@link YTDBTransaction} is obtained via {@code (YTDBTransaction) graph.tx()} for each test —
 * the {@link org.apache.tinkerpop.gremlin.structure.Graph#tx} method declares the upstream
 * {@link Transaction} return type so the cast is required to reach the YouTrackDB-specific
 * monitoring API.
 */
public class YTDBTransactionCoverageTest extends GraphBaseTest {

  @Test
  public void rollbackStatusListenerCanWriteButOutcomeCannotUseCachedSession() {
    var tx = ytdbTx();
    var events = new ArrayList<Transaction.Status>();
    var attempts = new ArrayList<RuntimeException>();
    tx.addTransactionListener(status -> {
      events.add(status);
      if (status == Transaction.Status.ROLLBACK) {
        var cached = ((YTDBGraphImplAbstract) graph).getUnderlyingDatabaseSession();
        var frontend = cached.begin();
        var settings = new TransactionMonitoringSettings();
        settings.addTransactionListener(new TransactionMetricsListener() {
          @Override
          public void writeTransactionCommitted(TransactionDetails details, long start,
              long duration) {
            attempts.add(captureCommitCallbackFailure(tx::readWrite));
            attempts.add(captureCommitCallbackFailure(tx::close));
            attempts.add(captureCommitCallbackFailure(tx::commit));
          }
        });
        frontend.setMonitoringSettings(settings);
        cached.newVertex("V");
        cached.commit();
      }
    });
    tx.onReadWrite(ignored -> {
    });
    tx.onClose(ignored -> {
    });
    tx.open();
    tx.rollback();
    assertEquals(List.of(Transaction.Status.ROLLBACK), events);
    assertEquals(3, attempts.size());
    for (var failure : attempts) {
      assertNotNull(failure);
      assertEquals("Cannot use the committing session from a write-commit outcome listener",
          failure.getMessage());
    }
  }

  @Test
  public void preparedTraversalFirstAccessRejectsWithoutArmingSteps() throws Exception {
    var tx = ytdbTx();
    var id = graph.addVertex().id();
    tx.commit();
    for (var fail : List.of(false, true)) {
      tx.open();
      var db = tx.getDatabaseSession();
      var data = graph.traversal().V(id).asAdmin();
      var pure = graph.traversal().inject(7).asAdmin();
      data.applyStrategies();
      pure.applyStrategies();
      var context = new com.jetbrains.youtrackdb.internal.core.command.BasicCommandContext(db);
      var plan =
          new com.jetbrains.youtrackdb.internal.core.sql.executor.SelectExecutionPlan(context);
      var match =
          new com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.YTDBMatchPlanStep<>(
              data, org.apache.tinkerpop.gremlin.structure.Vertex.class, plan, "v",
              com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.BoundaryOutputType.ELEMENT);
      var metrics = new YTDBQueryMetricsStep<>(data, tx, null,
          YouTrackDBEnginesManager.instance().getTicker());
      var started = YTDBQueryMetricsStep.class.getDeclaredField("hasStarted");
      started.setAccessible(true);
      var arming = match.getClass().getSuperclass().getDeclaredField("armingGraph");
      arming.setAccessible(true);
      var attempts = new ArrayList<RuntimeException>();
      var values = new ArrayList<Integer>();
      Runnable probe = () -> {
        attempts.add(captureCommitCallbackFailure(data::next));
        attempts.add(captureCommitCallbackFailure(metrics::hasNext));
        attempts.add(captureCommitCallbackFailure(match::hasNext));
        values.add(pure.next());
      };
      tx.withTransactionListener(new TransactionMetricsListener() {
        @Override
        public void writeTransactionCommitted(TransactionDetails details, long start,
            long duration) {
          probe.run();
        }

        @Override
        public void writeTransactionFailed(TransactionDetails details, long start, long duration,
            Exception cause) {
          probe.run();
        }
      });
      graph.traversal().V(id).property("age", fail ? 2 : 1).iterate();
      if (fail) {
        graph.withSuspendedTransaction(() -> {
          graph.traversal().V(id).property("age", 3).iterate();
          graph.tx().commit();
          return null;
        });
        assertThrows(ConcurrentModificationException.class, tx::commit);
      } else {
        tx.commit();
      }
      assertEquals(List.of(7), values);
      assertEquals(3, attempts.size());
      for (var rejection : attempts) {
        assertNotNull(rejection);
        assertEquals("Cannot use the committing session from a write-commit outcome listener",
            rejection.getMessage());
      }
      assertFalse("metrics step must not start", started.getBoolean(metrics));
      assertNull("MATCH must not claim the arming graph", arming.get(match));
      assertFalse(match.isExecutionPlanBound());
      assertSame(plan, match.getPlan());
    }
  }

  private YTDBTransaction ytdbTx() {
    return (YTDBTransaction) graph.tx();
  }

  @Test
  public void listenersAddedBeforeAndAfterOpenDeliverOnceInOrderAndDoNotCarryOver() {
    var tx = ytdbTx();
    var calls = new ArrayList<QueryRecorder>();
    var ids = new ArrayList<String>();
    var first = new QueryRecorder(calls, ids);
    var second = new QueryRecorder(calls, ids);
    assertEquals(first, second);
    var commitCalls = new ArrayList<CommitRecorder>();
    var commitIds = new ArrayList<String>();
    var explicitIds = new ArrayList<String>();
    var firstCommit = new CommitRecorder(commitCalls, commitIds, explicitIds);
    var secondCommit = new CommitRecorder(commitCalls, commitIds, explicitIds);
    assertEquals(firstCommit, secondCommit);

    tx.withQueryListener(first).withTransactionListener(firstCommit);
    graph.traversal().addV().toList();
    var frontend = tx.getDatabaseSession().getActiveTransaction();
    var firstId = Long.toString(frontend.getId());
    assertNull(frontend.monitoringSettings().getExplicitTrackingId());
    assertMembers(frontend.monitoringSettings().queryListeners(), first);
    assertMembers(frontend.monitoringSettings().transactionListeners(), firstCommit);
    assertEquals(firstId, frontend.getTrackingId());
    assertEquals(1, calls.size());
    assertSame(first, calls.getFirst());

    tx.withQueryListener(second).withQueryListener(first)
        .withTransactionListener(secondCommit).withTransactionListener(firstCommit);
    assertMembers(frontend.monitoringSettings().queryListeners(), first, second);
    assertMembers(frontend.monitoringSettings().transactionListeners(), firstCommit, secondCommit);
    graph.traversal().V().toList();
    tx.commit();

    assertEquals(3, calls.size());
    assertSame(first, calls.get(1));
    assertSame(second, calls.get(2));
    assertEquals(List.of(firstId, firstId, firstId), ids);
    assertMembers(commitCalls, firstCommit, secondCommit);
    assertSame(TransactionMonitoringSettings.EMPTY, frontend.monitoringSettings());

    assertSame(tx, ytdbTx());
    tx.withQueryListener(second).withTransactionListener(firstCommit);
    graph.traversal().addV().toList();
    var nextId = tx.getTrackingId();
    assertFalse(firstId.equals(nextId));
    tx.commit();
    assertEquals(4, calls.size());
    assertSame(second, calls.getLast());
    assertEquals(nextId, ids.getLast());
    assertEquals(List.of(firstId, firstId, nextId), commitIds);
    assertMembers(commitCalls, firstCommit, secondCommit, firstCommit);
    assertEquals(3, explicitIds.size());
    explicitIds.forEach(id -> assertNull(id));
  }

  private static void assertMembers(List<?> actual, Object... expected) {
    assertEquals(expected.length, actual.size());
    for (int index = 0; index < expected.length; index++) {
      assertSame("Listener at index " + index, expected[index], actual.get(index));
    }
  }

  private record CommitRecorder(List<CommitRecorder> calls, List<String> ids,
      List<String> explicitIds) implements TransactionMetricsListener {
    @Override
    public void writeTransactionCommitted(TransactionDetails details, long start, long duration) {
      calls.add(this);
      ids.add(details.getTransactionTrackingId());
      explicitIds.add(details.getExplicitTrackingId());
    }

    @Override
    public void writeTransactionFailed(
        TransactionDetails details, long start, long duration, Exception cause) {
      // A failed delivery cannot satisfy the assertions on recorded successes.
      calls.add(null);
    }

    @Override
    public String toString() {
      return "CommitRecorder@" + Integer.toHexString(System.identityHashCode(this));
    }
  }

  private record QueryRecorder(List<QueryRecorder> calls, List<String> ids)
      implements QueryMetricsListener {
    @Override
    public void queryFinished(QueryDetails details, long start, long duration) {
      calls.add(this);
      ids.add(details.getTransactionTrackingId());
    }

    @Override
    public String toString() {
      return "QueryRecorder@" + Integer.toHexString(System.identityHashCode(this));
    }
  }

  @Test
  public void queryKeepsFirstAdvanceSettingsAndLaterOperationsSeeChanges() throws Exception {
    var tx = ytdbTx();
    var calls = new ArrayList<QueryRecorder>();
    var ids = new ArrayList<String>();
    var first = new QueryRecorder(calls, ids);
    var second = new QueryRecorder(calls, ids);
    var commitCalls = new ArrayList<CommitRecorder>();
    var commitIds = new ArrayList<String>();
    var explicitIds = new ArrayList<String>();
    var listener = new CommitRecorder(commitCalls, commitIds, explicitIds);
    tx.withQueryListener(first).withTransactionListener(listener).open();
    graph.addVertex();
    var fallback = tx.getTrackingId();

    try (var query = graph.traversal().V()) {
      assertTrue(query.hasNext());
      tx.withQueryListener(second).withTrackingId("later");
    }
    assertMembers(calls, first);
    assertEquals(List.of(fallback), ids);

    graph.traversal().V().toList();
    assertMembers(calls, first, first, second);
    assertEquals(List.of(fallback, "later", "later"), ids);
    tx.commit();
    assertMembers(commitCalls, listener);
    assertEquals(List.of("later"), commitIds);
    assertEquals(List.of("later"), explicitIds);
  }

  @Test
  public void directSessionReplacementHasEmptySettingsUntilGremlinTransactionTouchesIt() {
    var tx = ytdbTx();
    var queryIds = new ArrayList<String>();
    var commitIds = new ArrayList<String>();
    var commitCalls = new ArrayList<CommitRecorder>();
    var explicitIds = new ArrayList<String>();
    var commitListener = new CommitRecorder(commitCalls, commitIds, explicitIds);
    tx.withQueryListener(
        (details, start, duration) -> queryIds.add(details.getTransactionTrackingId()))
        .withTransactionListener(commitListener).open();

    var session = tx.getDatabaseSession();
    var original = session.getActiveTransaction();
    session.rollback();
    var replacement = session.begin();
    var replacementId = Long.toString(replacement.getId());
    assertFalse(original.getId() == replacement.getId());
    assertSame(TransactionMonitoringSettings.EMPTY, replacement.monitoringSettings());
    graph.traversal().addV().toList();

    assertEquals(List.of(replacementId), queryIds);
    assertSame(replacement.monitoringSettings(), tx.monitoringSettings());
    assertMembers(replacement.monitoringSettings().transactionListeners(), commitListener);
    assertSame(TransactionMonitoringSettings.EMPTY, original.monitoringSettings());

    tx.commit();
    assertMembers(commitCalls, commitListener);
    assertEquals(List.of(replacementId), commitIds);
    assertEquals(1, explicitIds.size());
    assertNull(explicitIds.getFirst());
    assertSame(TransactionMonitoringSettings.EMPTY, tx.monitoringSettings());
  }

  @Test
  public void configurationAfterDirectRollbackLeavesUnconfiguredFrontendEmpty() {
    configurationAfterDirectRollbackLeavesFrontendEmpty(false);
  }

  @Test
  public void configurationAfterDirectRollbackLeavesPreviouslyConfiguredFrontendEmpty() {
    configurationAfterDirectRollbackLeavesFrontendEmpty(true);
  }

  private void configurationAfterDirectRollbackLeavesFrontendEmpty(boolean configureBeforeOpen) {
    var tx = ytdbTx();
    if (configureBeforeOpen) {
      tx.withTrackingId("previous");
    }
    tx.open();
    var session = tx.getDatabaseSession();
    var closed = session.getActiveTransaction();
    var previous = tx.getTrackingId();
    assertEquals(configureBeforeOpen ? "previous" : Long.toString(closed.getId()), previous);
    session.rollback();

    assertNull(session.getActiveTransactionOrNull());
    assertSame(TransactionMonitoringSettings.EMPTY, closed.monitoringSettings());
    if (configureBeforeOpen) {
      assertEquals("previous", tx.getTrackingId());
    } else {
      assertThrows(IllegalStateException.class, tx::getTrackingId);
    }
    tx.withTrackingId("next");
    assertSame("Configuration must leave the closed frontend empty",
        TransactionMonitoringSettings.EMPTY, closed.monitoringSettings());

    var queryIds = new ArrayList<String>();
    var commitListener = mock(TransactionMetricsListener.class);
    var commitIds = new ArrayList<String>();
    doAnswer(invocation -> {
      TransactionMetricsListener.TransactionDetails details = invocation.getArgument(0);
      commitIds.add(details.getTransactionTrackingId());
      return null;
    }).when(commitListener).writeTransactionCommitted(any(), anyLong(), anyLong());
    tx.withQueryListener(
        (details, start, duration) -> queryIds.add(details.getTransactionTrackingId()))
        .withTransactionListener(commitListener).open();
    graph.traversal().addV().toList();
    tx.commit();
    assertEquals(List.of("next"), queryIds);
    assertEquals(List.of("next"), commitIds);
    verify(commitListener).writeTransactionCommitted(any(), anyLong(), anyLong());
  }

  @Test
  public void followingSessionReplacementDuringFailedCommitDoesNotLeakSettings() {
    reopeningDuringFailedCommitDoesNotLeakSettings(false);
  }

  @Test
  public void reopeningGremlinTransactionDuringFailedCommitDoesNotLeakSettings() {
    reopeningDuringFailedCommitDoesNotLeakSettings(true);
  }

  private void reopeningDuringFailedCommitDoesNotLeakSettings(boolean reopenThroughWrapper) {
    var tx = ytdbTx();
    var id = graph.addVertex().id();
    tx.commit();

    var queryListener = mock(QueryMetricsListener.class);
    var commitListener = mock(TransactionMetricsListener.class);
    var threshold = Duration.ofMillis(7);
    tx.withTrackingId("completed").withQueryListener(queryListener)
        .withTransactionListener(commitListener).withSlowQueryThresholdOverride(threshold).open();
    var session = tx.getDatabaseSession();
    var completed = tx.monitoringSettings();
    graph.traversal().V(id).property("age", 1).iterate();
    record ObservedSettings(TransactionMonitoringSettings wrapper, boolean active,
        boolean activeSessionRetained, String trackingId, Duration thresholdOverride,
        RuntimeException rejection) {
    }
    var observed = new ArrayList<ObservedSettings>();
    doAnswer(invocation -> {
      RuntimeException rejection = null;
      try {
        if (reopenThroughWrapper) {
          tx.open();
        } else {
          session.begin();
        }
      } catch (RuntimeException failure) {
        rejection = failure;
      }
      boolean activeSessionRetained;
      try {
        activeSessionRetained = tx.getDatabaseSession() == session;
      } catch (RuntimeException failure) {
        activeSessionRetained = false;
      }
      observed.add(new ObservedSettings(tx.monitoringSettings(), session.isTxActive(),
          activeSessionRetained, tx.getTrackingId(), completed.slowQueryThresholdOverride(),
          rejection));
      return null;
    }).when(commitListener).writeTransactionFailed(any(), anyLong(), anyLong(), any());

    graph.withSuspendedTransaction(() -> {
      graph.traversal().V(id).property("age", 2).iterate();
      graph.tx().commit();
      return null;
    });
    assertThrows(ConcurrentModificationException.class, tx::commit);
    verify(commitListener).writeTransactionFailed(any(), anyLong(), anyLong(), any());
    assertEquals(1, observed.size());
    var state = observed.getFirst();
    assertNotNull("the callback reopen must be rejected", state.rejection());
    assertSame(IllegalStateException.class, state.rejection().getClass());
    assertEquals("Cannot use the committing session from a write-commit outcome listener",
        state.rejection().getMessage());
    assertSame(completed, state.wrapper());
    assertFalse(state.active());
    assertTrue("a rejected reopen preserves the current session binding",
        state.activeSessionRetained());
    assertEquals("completed", state.trackingId());
    assertEquals(threshold, state.thresholdOverride());
    assertFalse(tx.isOpen());
    var sessionClosed = session.isClosed();

    tx.open();
    var settings = tx.monitoringSettings();
    assertSame("The next wrapper transaction must not inherit completed settings",
        TransactionMonitoringSettings.EMPTY, settings);
    assertSame(settings, tx.getDatabaseSession().getActiveTransaction().monitoringSettings());
    assertTrue("a failed commit closes the unchanged borrowed session", sessionClosed);
    assertNull(settings.getExplicitTrackingId());
    assertTrue(settings.queryListeners().isEmpty());
    assertTrue(settings.transactionListeners().isEmpty());
    assertNull(settings.slowQueryThresholdOverride());
    graph.traversal().addV().toList();
    tx.commit();
    verify(queryListener).queryFinished(any(), anyLong(), anyLong());
    verify(commitListener, times(0)).writeTransactionCommitted(any(), anyLong(), anyLong());
    verify(commitListener).writeTransactionFailed(any(), anyLong(), anyLong(), any());
  }

  @Test
  public void firstGremlinQueryAdvanceDuringFailedCommitIsRejected() {
    var tx = ytdbTx();
    var id = graph.addVertex().id();
    tx.commit();

    var observations = new ArrayList<RuntimeException>();
    var gremlinOperations = new ArrayList<RuntimeException>();
    var events = new ArrayList<String>();
    var commitListener = new TransactionMetricsListener() {
      @Override
      public void writeTransactionFailed(TransactionDetails details, long start, long duration,
          Exception cause) {
        gremlinOperations.add(captureCommitCallbackFailure(tx::readWrite));
        gremlinOperations.add(captureCommitCallbackFailure(tx::open));
        gremlinOperations.add(captureCommitCallbackFailure(tx::commit));
        gremlinOperations.add(captureCommitCallbackFailure(tx::rollback));
        gremlinOperations.add(captureCommitCallbackFailure(tx::close));
        gremlinOperations.add(captureCommitCallbackFailure(tx::markTransactionControlBegin));
        gremlinOperations
            .add(captureCommitCallbackFailure(() -> YTDBTransaction.executeInTX(source -> {
            }, (YTDBGraphTraversalSource) graph.traversal())));
        gremlinOperations.add(captureCommitCallbackFailure(
            () -> ((YTDBGraphImplAbstract) graph).executeCommand("BEGIN", Map.of())));
        gremlinOperations.add(captureCommitCallbackFailure(
            () -> graph.traversal().yql("BEGIN").iterate()));
        try {
          var query = graph.traversal().V(id);
          query.hasNext();
          observations.add(null);
        } catch (RuntimeException failure) {
          observations.add(failure);
        }
        events.add("query attempt");
      }
    };
    var laterListener = new TransactionMetricsListener() {
      @Override
      public void writeTransactionFailed(TransactionDetails details, long start, long duration,
          Exception cause) {
        events.add("later");
      }
    };
    tx.withQueryListener((details, start, duration) -> {
    }).withTransactionListener(commitListener).withTransactionListener(laterListener).open();
    graph.traversal().V(id).property("age", 1).iterate();

    graph.withSuspendedTransaction(() -> {
      graph.traversal().V(id).property("age", 2).iterate();
      graph.tx().commit();
      return null;
    });
    assertThrows(ConcurrentModificationException.class, tx::commit);

    assertEquals(List.of("query attempt", "later"), events);
    assertEquals(1, observations.size());
    assertNotNull(observations.getFirst());
    assertSame(IllegalStateException.class, observations.getFirst().getClass());
    assertEquals("Cannot use the committing session from a write-commit outcome listener",
        observations.getFirst().getMessage());
    assertEquals(9, gremlinOperations.size());
    for (var failure : gremlinOperations) {
      assertNotNull(failure);
      assertSame(IllegalStateException.class, failure.getClass());
      assertEquals("Cannot use the committing session from a write-commit outcome listener",
          failure.getMessage());
    }
    assertFalse(tx.isOpen());
    tx.open();
    assertSame(TransactionMonitoringSettings.EMPTY, tx.monitoringSettings());
    graph.tx().rollback();
  }

  @Test
  public void successfulGremlinCommitRejectsWrapperAndQueryReentry() {
    var tx = ytdbTx();
    var rejections = new ArrayList<RuntimeException>();
    var allowedFailures = new ArrayList<RuntimeException>();
    var events = new ArrayList<String>();
    var callbackTransactionListener = new TransactionMetricsListener() {
    };
    tx.withQueryListener((details, start, duration) -> {
    }).withTransactionListener(new TransactionMetricsListener() {
      @Override
      public void writeTransactionCommitted(TransactionDetails details, long start, long duration) {
        rejections.add(captureCommitCallbackFailure(tx::open));
        rejections.add(captureCommitCallbackFailure(tx::readWrite));
        rejections.add(captureCommitCallbackFailure(tx::commit));
        rejections.add(captureCommitCallbackFailure(tx::rollback));
        rejections.add(captureCommitCallbackFailure(tx::close));
        rejections.add(captureCommitCallbackFailure(tx::markTransactionControlBegin));
        rejections.add(captureCommitCallbackFailure(() -> YTDBTransaction.executeInTX(source -> {
        }, (YTDBGraphTraversalSource) graph.traversal())));
        rejections.add(captureCommitCallbackFailure(
            () -> ((YTDBGraphImplAbstract) graph).executeCommand("BEGIN", Map.of())));
        rejections.add(captureCommitCallbackFailure(
            () -> graph.traversal().yql("BEGIN").iterate()));
        rejections.add(captureCommitCallbackFailure(() -> {
          var query = graph.traversal().V();
          query.hasNext();
        }));
        allowedFailures.add(captureCommitCallbackFailure(() -> tx.withTrackingId("callback")));
        allowedFailures.add(captureCommitCallbackFailure(
            () -> tx.withQueryMonitoringMode(QueryMonitoringMode.EXACT)));
        allowedFailures.add(captureCommitCallbackFailure(
            () -> tx.withQueryListener((queryDetails, queryStart, queryDuration) -> {
            })));
        allowedFailures.add(captureCommitCallbackFailure(
            () -> tx.withTransactionListener(callbackTransactionListener)));
        allowedFailures.add(captureCommitCallbackFailure(
            () -> tx.withSlowQueryThresholdOverride(Duration.ofMillis(1))));
        allowedFailures.add(captureCommitCallbackFailure(() -> {
          tx.isOpen();
          tx.isTransactionMetricsEnabled();
          tx.getQueryMonitoringMode();
          tx.monitoringSettings();
          tx.getTrackingId();
          tx.getDatabaseSession();
          tx.getDatabaseSession().isTxActive();
        }));
        events.add("commit callback");
      }
    }).open();
    tx.addTransactionListener(status -> events.add("status " + status));
    graph.traversal().addV().property("callbackGuard", "success").iterate();

    tx.commit();

    assertTrue(events.contains("commit callback"));
    assertTrue(events.contains("status COMMIT"));
    assertEquals(10, rejections.size());
    assertEquals(6, allowedFailures.size());
    for (var failure : allowedFailures) {
      assertNull(failure);
    }
    for (var failure : rejections) {
      assertNotNull(failure);
      assertSame(IllegalStateException.class, failure.getClass());
      assertEquals("Cannot use the committing session from a write-commit outcome listener",
          failure.getMessage());
    }
    assertFalse(tx.isOpen());
    tx.open();
    assertSame(TransactionMonitoringSettings.EMPTY, tx.monitoringSettings());
    try (var rows = session.query("select from V where callbackGuard = 'success'")) {
      assertTrue(rows.hasNext());
    }
    tx.rollback();
  }

  private static RuntimeException captureCommitCallbackFailure(Runnable operation) {
    try {
      operation.run();
      return null;
    } catch (RuntimeException failure) {
      return failure;
    }
  }

  @Test
  public void lateQueryCloseKeepsTheObservedIdentifierAndListeners() throws Exception {
    var tx = ytdbTx();
    var ids = new ArrayList<String>();
    tx.open();
    tx.withQueryListener((details, start, duration) -> ids.add(details.getTransactionTrackingId()));
    graph.addVertex();
    var query = graph.traversal().V();
    assertTrue(query.hasNext());
    var observed = tx.getTrackingId();
    tx.commit();
    assertTrue(ids.isEmpty());

    tx.open();
    var otherListener = mock(QueryMetricsListener.class);
    tx.withQueryListener(otherListener);
    assertFalse(observed.equals(tx.getTrackingId()));
    query.close();

    assertEquals(List.of(observed), ids);
    verify(otherListener, times(0)).queryFinished(any(), anyLong(), anyLong());
    tx.rollback();
  }

  @Test
  @Category(SequentialTest.class)
  public void firstQueryPullAfterDirectRollbackDoesNotReportClosedId() throws Exception {
    assertFirstPullAfterDirectRollback(false, false);
  }

  @Test
  @Category(SequentialTest.class)
  public void firstQueryPullAfterDirectRollbackReportsNullEvenIfItOpens() throws Exception {
    assertFirstPullAfterDirectRollback(true, false);
  }

  @Test
  @Category(SequentialTest.class)
  public void firstQueryPullReportsNullEvenIfItOpensAndCommits() throws Exception {
    assertFirstPullAfterDirectRollback(true, true);
  }

  private record QueryValues(String effective, String explicit, Long threshold, String summary) {
  }

  @Test
  public void queryCapturesValuesOnceEvenAcrossRollbackAndReplacement() throws Exception {
    var tx = ytdbTx();
    var values = new ArrayList<QueryValues>();
    QueryMetricsListener listener = (details, start,
        duration) -> values.add(new QueryValues(details.getTransactionTrackingId(),
            details.getExplicitTrackingId(), details.getSlowQueryThresholdOverrideNanos(),
            details.getQuerySummary()));
    tx.withTrackingId("original").withSlowQueryThresholdOverride(Duration.ZERO)
        .withQueryListener(listener);
    var query =
        graph.traversal().with(YTDBQueryConfigParam.querySummary, "caller summary").inject(1);
    assertTrue(query.hasNext());
    tx.withTrackingId("edited").withSlowQueryThresholdOverride(Duration.ofNanos(12));
    tx.rollback();
    tx.withQueryListener(listener).open();
    var replacementId = tx.getTrackingId();
    query.close();
    graph.traversal().inject(1).toList();

    tx.withSlowQueryThresholdOverride(Duration.ofSeconds(Long.MAX_VALUE));
    graph.traversal().inject(1).toList();
    assertEquals(List.of(new QueryValues("original", "original", 0L, "caller summary"),
        new QueryValues(replacementId, null, null, null),
        new QueryValues(replacementId, null, Long.MAX_VALUE, null)), values);
  }

  @Test
  @Category(SequentialTest.class)
  public void soleNoOpQueryListenerSkipsStepAndReadWriteBehavior() {
    var tx = ytdbTx();
    tx.withQueryListener(QueryMetricsListener.NO_OP);
    tx.onReadWrite(ignored -> {
      throw new AssertionError("A sole NO_OP must not trigger read-write");
    });
    try {
      var query = injectedQuery(ignored -> {
      });
      query.applyStrategies();
      assertFalse(query.getEndStep() instanceof YTDBQueryMetricsStep);
      assertFalse(tx.isOpen());
    } finally {
      tx.onReadWrite(Transaction.READ_WRITE_BEHAVIOR.AUTO);
    }
  }

  @Test
  @Category(SequentialTest.class)
  public void nestedMetricsInspectionKeepsTheOuterOpenInspectionOnly() {
    var tx = ytdbTx();
    var readWrites = new ArrayList<String>();
    tx.onReadWrite(transaction -> {
      readWrites.add("ordinary");
      transaction.open();
    });
    var global = recordQuery(new ArrayList<>(), "global");
    try {
      var unmonitored = injectedQuery(ignored -> {
      });
      unmonitored.applyStrategies();
      assertFalse(unmonitored.getEndStep() instanceof YTDBQueryMetricsStep);
      assertTrue(readWrites.isEmpty());
      assertFalse(tx.isOpen());

      assertTrue(YourTracks.registerGlobalQueryListener(global));
      installedQuery(ignored -> {
      });
      assertEquals(List.of("ordinary"), readWrites);
      assertTrue(tx.isOpen());
      assertFalse(tx.hasCallerTransaction());
      tx.onReadWrite(Transaction.READ_WRITE_BEHAVIOR.AUTO);
      tx.rollback();

      tx.onReadWrite(transaction -> {
        if (readWrites.size() == 1) {
          readWrites.add("outer");
          installedQuery(ignored -> {
          });
        } else {
          assertEquals(List.of("ordinary", "outer"), readWrites);
          readWrites.add("inner");
          transaction.open();
        }
      });
      installedQuery(ignored -> {
      });
      assertEquals(List.of("ordinary", "outer", "inner"), readWrites);
      assertTrue(tx.isOpen());
      assertFalse("Nested inspection must not promote the outer transaction",
          tx.hasCallerTransaction());
    } finally {
      tx.onReadWrite(Transaction.READ_WRITE_BEHAVIOR.AUTO);
      YourTracks.removeGlobalQueryListener(global);
    }
  }

  @Test
  @Category(SequentialTest.class)
  public void globalMetricsInspectionMatchesDefaultStrategyInspectionForDdl()
      throws Exception {
    var tx = ytdbTx();
    var calls = new ArrayList<QueryCall>();
    var global = recordQuery(calls, "global");
    var statuses = new ArrayList<Transaction.Status>();
    tx.addTransactionListener(statuses::add);
    try {
      var unmonitored = graph.traversal().inject(1).asAdmin();
      unmonitored.applyStrategies();
      assertFalse(unmonitored.getEndStep() instanceof YTDBQueryMetricsStep);
      assertTrue(tx.isOpen());
      assertFalse(tx.hasCallerTransaction());
      assertTrue(statuses.isEmpty());
      ((YTDBGraphInternal) graph).executeCommand("create class WithoutMonitor extends V", Map.of());
      assertEquals(List.of(Transaction.Status.COMMIT), statuses);
      assertFalse(tx.isOpen());

      statuses.clear();
      assertTrue(YourTracks.registerGlobalQueryListener(global));
      assertFalse(unmonitored.getEndStep() instanceof YTDBQueryMetricsStep);
      var monitored = installedQuery(ignored -> {
      });
      assertTrue(tx.isOpen());
      assertFalse(tx.hasCallerTransaction());
      var id = tx.getTrackingId();
      assertEquals(Integer.valueOf(1), monitored.next());
      monitored.close();
      assertEquals(List.of(new QueryCall("global", id)), calls);
      assertTrue(statuses.isEmpty());
      ((YTDBGraphInternal) graph).executeCommand("create class WithMonitor extends V", Map.of());
      assertEquals(List.of(Transaction.Status.COMMIT), statuses);
      assertFalse(tx.isOpen());
    } finally {
      YourTracks.removeGlobalQueryListener(global);
      tx.clearTransactionListeners();
    }
  }

  @Test
  @Category(SequentialTest.class)
  public void globalMetricsInspectionInsideHelperMakesDdlJoinCallerSession() {
    var tx = ytdbTx();
    var global = recordQuery(new ArrayList<>(), "global");
    var statuses = new ArrayList<Transaction.Status>();
    tx.addTransactionListener(statuses::add);
    try {
      for (boolean monitored : new boolean[] {false, true}) {
        if (monitored) {
          assertTrue(YourTracks.registerGlobalQueryListener(global));
        }
        graph.computeInTx(source -> {
          assertFalse(tx.isOpen());
          if (monitored) {
            installedQuery(ignored -> {
            });
          } else {
            source.inject(1).asAdmin().applyStrategies();
          }
          assertTrue(tx.hasCallerTransaction());
          var session = tx.getDatabaseSession();
          var name = monitored ? "HelperWithMonitor" : "HelperWithoutMonitor";
          ((YTDBGraphInternal) graph).executeCommand("create class " + name + " extends V",
              Map.of());
          assertTrue(tx.hasCallerTransaction());
          assertSame(session, tx.getDatabaseSession());
          assertTrue(statuses.isEmpty());
          return null;
        });
        assertEquals(List.of(Transaction.Status.COMMIT), statuses);
        assertFalse(tx.isOpen());
        statuses.clear();
      }
    } finally {
      YourTracks.removeGlobalQueryListener(global);
      tx.clearTransactionListeners();
    }
  }

  @Test
  @Category(SequentialTest.class)
  public void capturedGlobalsPrecedeConfiguredListenersDespiteRegistryChanges() throws Exception {
    var tx = ytdbTx();
    var calls = new ArrayList<QueryCall>();
    var first = recordQuery(calls, "G1");
    var second = recordQuery(calls, "G2");
    var late = recordQuery(calls, "G3");
    try {
      assertTrue(YourTracks.registerGlobalQueryListener(first));
      assertTrue(YourTracks.registerGlobalQueryListener(second));
      tx.withTrackingId("one").withQueryListener(recordQuery(calls, "T1"))
          .withQueryListener(recordQuery(calls, "T2")).open();
      assertTrue(YourTracks.removeGlobalQueryListener(first));
      assertTrue(YourTracks.registerGlobalQueryListener(late));

      var query = installedQuery(ignored -> {
      });
      assertTrue(query.hasNext());
      query.close();
      query.close();
      tx.rollback();

      var next = installedQuery(ignored -> {
      });
      var nextId = tx.getTrackingId();
      assertTrue(next.hasNext());
      next.close();
      assertEquals(List.of(new QueryCall("G1", "one"), new QueryCall("G2", "one"),
          new QueryCall("T1", "one"), new QueryCall("T2", "one"),
          new QueryCall("G2", nextId), new QueryCall("G3", nextId)), calls);
    } finally {
      YourTracks.removeGlobalQueryListener(first);
      YourTracks.removeGlobalQueryListener(second);
      YourTracks.removeGlobalQueryListener(late);
    }
  }

  @Test
  @Category(SequentialTest.class)
  public void removedGlobalBetweenPresenceAndBeginDoesNotReceiveCompletion() throws Exception {
    var tx = ytdbTx();
    var calls = new ArrayList<QueryCall>();
    var global = recordQuery(calls, "removed");
    var ticker = mock(Ticker.class, ignored -> {
      throw new AssertionError("Empty selection must not read the ticker");
    });
    var tickerSource = mock(YouTrackDBEnginesManager.class);
    when(tickerSource.getTicker()).thenReturn(ticker);
    try (var engine = mockStatic(YouTrackDBEnginesManager.class, CALLS_REAL_METHODS)) {
      assertTrue(YourTracks.registerGlobalQueryListener(global));
      tx.onReadWrite(transaction -> {
        assertTrue(YourTracks.removeGlobalQueryListener(global));
        transaction.open();
        // Use the test ticker only after the real frontend captured the empty membership.
        engine.when(YouTrackDBEnginesManager::instance).thenReturn(tickerSource);
      });
      var query = installedQuery(ignored -> {
      });
      assertTrue(tx.isOpen());
      assertTrue(tx.getDatabaseSession().getActiveTransaction()
          .globalListenerSnapshot().queryListeners().isEmpty());
      assertTrue(query.hasNext());
      query.close();
      assertTrue(calls.isEmpty());
    } finally {
      tx.onReadWrite(Transaction.READ_WRITE_BEHAVIOR.AUTO);
      YourTracks.removeGlobalQueryListener(global);
    }
  }

  @Test
  public void throwingReadWriteBehaviorSurfacesFromMetricsInspection() {
    var tx = ytdbTx();
    tx.withQueryListener((details, start, duration) -> {
    });
    var failure = new IllegalStateException("read-write rejected");
    tx.onReadWrite(ignored -> {
      throw failure;
    });
    try {
      var query = injectedQuery(ignored -> {
      });
      assertSame(failure, assertThrows(IllegalStateException.class, query::hasNext));
      assertFalse(tx.isOpen());
    } finally {
      tx.onReadWrite(Transaction.READ_WRITE_BEHAVIOR.AUTO);
    }
  }

  private void assertFirstPullAfterDirectRollback(boolean opensTransaction, boolean commits)
      throws Exception {
    var tx = ytdbTx();
    var calls = new ArrayList<QueryCall>();
    tx.withQueryListener(recordQuery(calls, "A")).open();
    var query = installedQuery(ignored -> {
      if (opensTransaction) {
        tx.open();
        if (commits) {
          tx.commit();
        }
      }
    });

    var global = recordQuery(calls, "live");
    tx.getDatabaseSession().rollback();
    assertTrue(YourTracks.registerGlobalQueryListener(global));
    try {
      assertTrue(query.hasNext());
      assertEquals(opensTransaction && !commits, tx.isOpen());
      query.close();
      assertEquals(List.of(new QueryCall("live", null), new QueryCall("A", null)), calls);
    } finally {
      YourTracks.removeGlobalQueryListener(global);
    }
  }

  @Test
  @Category(SequentialTest.class)
  public void firstPullInCommitStatusCallbackBindsListenerButNoId() {
    assertFirstPullInStatusCallbackBindsListenerButNoId(Transaction.Status.COMMIT);
  }

  @Test
  @Category(SequentialTest.class)
  public void firstPullInRollbackStatusCallbackBindsListenerButNoId() {
    assertFirstPullInStatusCallbackBindsListenerButNoId(Transaction.Status.ROLLBACK);
  }

  private void assertFirstPullInStatusCallbackBindsListenerButNoId(Transaction.Status expected) {
    var tx = ytdbTx();
    var calls = new ArrayList<QueryCall>();
    tx.withTrackingId("outer").withQueryListener(recordQuery(calls, "A")).open();
    var next = recordQuery(calls, "B");
    var query = installedQuery(ignored -> {
      tx.open();
      assertSame(TransactionMonitoringSettings.EMPTY, tx.monitoringSettings());
      tx.withTrackingId("replacement").withQueryListener(next);
    });
    var global = recordQuery(calls, "live");
    Consumer<Transaction.Status> callback = status -> {
      if (status == expected) {
        assertTrue(YourTracks.registerGlobalQueryListener(global));
        assertFalse(tx.isOpen());
        assertTrue(query.hasNext());
        assertEquals("replacement", tx.getTrackingId());
        closeQuery(query);
      }
    };
    tx.addTransactionListener(callback);

    try {
      if (expected == Transaction.Status.COMMIT) {
        tx.commit();
      } else {
        tx.rollback();
      }
    } finally {
      tx.removeTransactionListener(callback);
      YourTracks.removeGlobalQueryListener(global);
    }

    assertEquals(List.of(new QueryCall("live", null), new QueryCall("A", null)), calls);
  }

  @Test
  public void firstPullIgnoresInPullConfigurationAndOpen() throws Exception {
    var tx = ytdbTx();
    var calls = new ArrayList<QueryCall>();
    var first = recordQuery(calls, "A");
    var next = recordQuery(calls, "N");
    tx.withQueryListener(first);
    var inspectionCalls = new AtomicBoolean();
    tx.onReadWrite(ignored -> inspectionCalls.set(true));
    Traversal.Admin<Integer, Integer> query;
    try {
      query = installedQuery(ignored -> {
        tx.withTrackingId("first-B").withQueryListener(next).open();
      });
    } finally {
      tx.onReadWrite(Transaction.READ_WRITE_BEHAVIOR.AUTO);
    }
    assertTrue(inspectionCalls.get());

    assertFalse(tx.isOpen());
    assertEquals(Integer.valueOf(1), query.next());
    query.close();

    assertEquals(List.of(new QueryCall("A", null)), calls);
    var frontend = tx.getDatabaseSession().getActiveTransaction();
    assertEquals("first-B", frontend.getTrackingId());
    assertMembers(frontend.monitoringSettings().queryListeners(), first, next);
  }

  @Test
  public void queryClosingInsideFirstPullDeliversOneNullIdAtClose() throws Exception {
    var tx = ytdbTx();
    var calls = new ArrayList<QueryCall>();
    tx.withQueryListener(recordQuery(calls, "A")).open();
    var expected = List.of(new QueryCall("A", null));
    var query = installedQuery(running -> {
      tx.open();
      assertTrue(calls.isEmpty());
      closeQuery(running);
      assertEquals(expected, calls);
    });

    tx.getDatabaseSession().rollback();
    query.hasNext();
    query.close();

    assertEquals(expected, calls);
  }

  @Test
  public void resetAndReplayBindsNewListenerAndId() throws Exception {
    var tx = ytdbTx();
    var calls = new ArrayList<QueryCall>();
    tx.withTrackingId("first").withQueryListener(recordQuery(calls, "A")).open();
    var query = installedQuery(ignored -> {
    });

    assertTrue(query.hasNext());
    query.close();
    tx.rollback();
    tx.withTrackingId("second").withQueryListener(recordQuery(calls, "B")).open();
    query.reset();
    // Supply a fresh traverser for the second execution.
    query.addStart(query.getTraverserGenerator().generate(2, query.getStartStep(), 1));
    assertEquals(Integer.valueOf(2), query.next());
    query.close();

    assertEquals(List.of(new QueryCall("A", "first"), new QueryCall("B", "second")), calls);
  }

  @Test
  public void replayAfterRollbackIntoListenerFreeTransactionDoesNotReadClock() throws Exception {
    var tx = ytdbTx();
    var calls = new ArrayList<QueryCall>();
    tx.withTrackingId("first").withQueryListener(recordQuery(calls, "A")).open();
    var ticker = mock(Ticker.class);
    var query = __.inject(1).asAdmin();
    query.addStep(new YTDBQueryMetricsStep<Integer>(query, tx, null, ticker));
    assertTrue(query.hasNext());
    query.close();
    tx.rollback();

    tx.open();
    var forbidden = new AssertionError("Listener-free replay must not read the ticker");
    doThrow(forbidden).when(ticker).approximateCurrentTimeMillis();
    doThrow(forbidden).when(ticker).approximateNanoTime();
    query.reset();
    query.addStart(query.getTraverserGenerator().generate(1, query.getStartStep(), 1));
    assertTrue(query.hasNext());
    assertEquals(Integer.valueOf(1), query.next());
    query.close();
    assertEquals(List.of(new QueryCall("A", "first")), calls);
  }

  private Traversal.Admin<Integer, Integer> installedQuery(
      Consumer<Traversal.Admin<Integer, Integer>> firstPull) {
    var query = injectedQuery(firstPull);
    query.applyStrategies();
    assertTrue(query.getEndStep() instanceof YTDBQueryMetricsStep);
    return query;
  }

  private Traversal.Admin<Integer, Integer> injectedQuery(
      Consumer<Traversal.Admin<Integer, Integer>> firstPull) {
    var traversal = __.inject(1);
    var query = traversal.asAdmin();
    traversal.sideEffect(ignored -> firstPull.accept(query));
    query.setGraph(graph);
    // The default strategies may open a transaction before the metrics step runs.
    query.setStrategies(new DefaultTraversalStrategies()
        .addStrategies(YTDBQueryMetricsStrategy.instance()));
    return query;
  }

  private static void closeQuery(Traversal.Admin<?, ?> query) {
    try {
      query.close();
    } catch (Exception e) {
      throw new AssertionError(e);
    }
  }

  private static QueryMetricsListener recordQuery(List<QueryCall> calls, String listener) {
    return (details, start, duration) -> calls
        .add(new QueryCall(listener, details.getTransactionTrackingId()));
  }

  private record QueryCall(String listener, String id) {
  }

  @Test
  public void queryCallbackThatReopensKeepsTheOriginalTrackingId() {
    var tx = ytdbTx();
    var ids = new ArrayList<String>();
    tx.withQueryListener((details, start, duration) -> {
      tx.commit();
      tx.open();
      ids.add(details.getTransactionTrackingId());
      ids.add(tx.getTrackingId());
    }).open();
    var original = tx.getTrackingId();

    graph.traversal().addV().toList();

    assertEquals(2, ids.size());
    assertEquals(original, ids.getFirst());
    assertFalse(original.equals(ids.getLast()));
  }

  @Test
  public void queryWithoutOpenTransactionDoesNotBorrowLaterFallbackId() throws Exception {
    assertQueryWithoutOpenTransactionReportsNoId(false);
  }

  @Test
  public void queryWithoutOpenTransactionDoesNotReportPendingExplicitId() throws Exception {
    assertQueryWithoutOpenTransactionReportsNoId(true);
  }

  private void assertQueryWithoutOpenTransactionReportsNoId(boolean explicit) throws Exception {
    var tx = ytdbTx();
    if (explicit) {
      tx.withTrackingId("pending");
    }
    var calls = new ArrayList<QueryCall>();
    tx.withQueryListener(recordQuery(calls, "A"));
    tx.onReadWrite(ignored -> {
    });
    Traversal.Admin<Integer, Integer> query;
    try {
      query = installedQuery(ignored -> {
      });
    } finally {
      tx.onReadWrite(Transaction.READ_WRITE_BEHAVIOR.AUTO);
    }

    assertTrue(query.hasNext());
    assertFalse(tx.isOpen());
    tx.withQueryListener(recordQuery(calls, "B")).open();
    if (explicit) {
      assertEquals("pending", tx.getTrackingId());
    } else {
      assertNotNull(tx.getTrackingId());
    }
    query.close();

    assertEquals(List.of(new QueryCall("A", null)), calls);
    tx.rollback();
  }

  @Test
  public void thresholdSurvivesNestedBeginAndImplicitReadAndResetsAfterRollback() {
    var tx = ytdbTx();
    tx.open();
    var session = tx.getDatabaseSession();
    var frontend = session.getActiveTransaction();
    assertSame(TransactionMonitoringSettings.EMPTY, frontend.monitoringSettings());
    assertSame(TransactionMonitoringSettings.EMPTY, tx.monitoringSettings());
    assertNull(frontend.monitoringSettings().slowQueryThresholdOverride());
    assertTrue(assertThrows(NullPointerException.class,
        () -> tx.withSlowQueryThresholdOverride(null)).getMessage().contains("null"));
    assertTrue(assertThrows(IllegalArgumentException.class,
        () -> tx.withSlowQueryThresholdOverride(Duration.ofNanos(-1))).getMessage()
        .contains("negative"));
    assertSame(tx, tx.withSlowQueryThresholdOverride(Duration.ZERO));
    assertEquals(Duration.ZERO, frontend.monitoringSettings().slowQueryThresholdOverride());
    var positive = Duration.ofMillis(3);
    var queryListener = mock(QueryMetricsListener.class);
    tx.withSlowQueryThresholdOverride(positive).withTrackingId("caller")
        .withQueryListener(queryListener).withQueryMonitoringMode(QueryMonitoringMode.EXACT);

    assertSame(frontend, session.begin());
    assertEquals(2, frontend.amountOfNestedTxs());
    var settings = frontend.monitoringSettings();
    try (var rows = session.query("select 1 as value")) {
      assertTrue(rows.hasNext());
    }
    assertSame(frontend, session.getActiveTransaction());
    assertSame(settings, frontend.monitoringSettings());
    assertEquals(2, frontend.amountOfNestedTxs());
    assertEquals(positive, settings.slowQueryThresholdOverride());
    assertEquals("caller", settings.getExplicitTrackingId());
    assertEquals("caller", frontend.getTrackingId());
    assertEquals(List.of(queryListener), settings.queryListeners());
    assertEquals(QueryMonitoringMode.EXACT, settings.mode());
    session.commit();
    tx.rollback();

    assertSame(TransactionMonitoringSettings.EMPTY, frontend.monitoringSettings());
    assertSame(tx, ytdbTx());
    tx.withSlowQueryThresholdOverride(positive);
    tx.open();
    assertEquals(positive,
        tx.getDatabaseSession().getActiveTransaction().monitoringSettings()
            .slowQueryThresholdOverride());
    tx.rollback();
    tx.open();
    assertSame(TransactionMonitoringSettings.EMPTY,
        tx.getDatabaseSession().getActiveTransaction().monitoringSettings());
    tx.rollback();
  }

  /** {@code onReadWrite} returns {@code this} for fluent chaining. */
  @Test
  public void onReadWriteReturnsThis() {
    var tx = ytdbTx();
    var returned = tx.onReadWrite(t -> {
    });
    assertSame(tx, returned);
  }

  /** {@code onReadWrite} rejects {@code null} via the {@code Optional.orElseThrow} arm. */
  @Test
  public void onReadWriteRejectsNull() {
    var tx = ytdbTx();
    assertThrows(IllegalArgumentException.class, () -> tx.onReadWrite(null));
  }

  /** {@code onClose} returns {@code this}. */
  @Test
  public void onCloseReturnsThis() {
    var tx = ytdbTx();
    var returned = tx.onClose(t -> {
    });
    assertSame(tx, returned);
  }

  /** {@code onClose} rejects {@code null} via the same {@code Optional.orElseThrow} arm. */
  @Test
  public void onCloseRejectsNull() {
    var tx = ytdbTx();
    assertThrows(IllegalArgumentException.class, () -> tx.onClose(null));
  }

  /**
   * Adding a listener via {@code addTransactionListener} causes it to fire on commit;
   * {@code removeTransactionListener} prevents the next commit's listener invocation.
   */
  @Test
  public void addAndRemoveTransactionListenerControlsCommitFiring() {
    List<Transaction.Status> events = new ArrayList<>();
    var listener = (java.util.function.Consumer<Transaction.Status>) events::add;

    graph.tx().open();
    graph.tx().addTransactionListener(listener);
    graph.addVertex();
    graph.tx().commit();
    assertEquals(List.of(Transaction.Status.COMMIT), events);

    // After commit, monitoring state is cleared; re-arm listener and verify removal.
    events.clear();
    graph.tx().open();
    graph.tx().addTransactionListener(listener);
    graph.tx().removeTransactionListener(listener);
    graph.addVertex();
    graph.tx().commit();
    assertTrue(
        "removed listener must not fire on subsequent commit",
        events.isEmpty());
  }

  /** {@code clearTransactionListeners} drops every listener. */
  @Test
  public void clearTransactionListenersDropsAllRegistrations() {
    List<Transaction.Status> events = new ArrayList<>();
    graph.tx().open();
    graph.tx().addTransactionListener(events::add);
    graph.tx().addTransactionListener(events::add);
    graph.tx().clearTransactionListeners();
    graph.addVertex();
    graph.tx().commit();
    assertTrue("cleared listeners must not fire", events.isEmpty());
  }

  /**
   * Default monitoring mode is {@link QueryMonitoringMode#LIGHTWEIGHT}; default listeners
   * are the {@code NO_OP} sentinels and the corresponding {@code is*Enabled} predicates
   * report {@code false}.
   */
  @Test
  public void defaultMonitoringStateIsLightweightAndDisabled() {
    var tx = ytdbTx();
    assertEquals(QueryMonitoringMode.LIGHTWEIGHT, tx.getQueryMonitoringMode());
    assertFalse(tx.isQueryMetricsEnabled());
    assertFalse(tx.isTransactionMetricsEnabled());
    assertSame(QueryMetricsListener.NO_OP, tx.getQueryMetricsListener());
  }

  /** Setting a non-NO_OP query listener flips {@code isQueryMetricsEnabled} to {@code true}. */
  @Test
  public void withQueryListenerEnablesMetricsFlag() {
    var tx = ytdbTx();
    QueryMetricsListener listener = (qd, startedAtMillis, executionTimeNanos) -> {
      // no-op test listener
    };
    var returned = tx.withQueryListener(listener);
    assertSame(tx, returned);
    assertTrue(tx.isQueryMetricsEnabled());
    assertSame(listener, tx.getQueryMetricsListener());
  }

  /**
   * Setting a non-NO_OP transaction listener flips {@code isTransactionMetricsEnabled}
   * to {@code true}. {@link TransactionMetricsListener} is not a single-abstract-method
   * functional interface (both methods are {@code default}), so we instantiate an anonymous
   * subclass directly.
   */
  @Test
  public void withTransactionListenerEnablesMetricsFlag() {
    var tx = ytdbTx();
    var listener = new TransactionMetricsListener() {
    };
    var returned = tx.withTransactionListener(listener);
    assertSame(tx, returned);
    assertTrue(tx.isTransactionMetricsEnabled());
  }

  /** {@code withQueryMonitoringMode} is reflected by {@code getQueryMonitoringMode}. */
  @Test
  public void withQueryMonitoringModeIsObservable() {
    var tx = ytdbTx();
    var returned = tx.withQueryMonitoringMode(QueryMonitoringMode.EXACT);
    assertSame(tx, returned);
    assertEquals(QueryMonitoringMode.EXACT, tx.getQueryMonitoringMode());
  }

  /** {@code withTrackingId} is reflected by {@code getTrackingId} verbatim. */
  @Test
  public void withTrackingIdIsObservable() {
    var tx = ytdbTx();
    var returned = tx.withTrackingId("test-tracking-id");
    assertSame(tx, returned);
    // Reading getTrackingId requires an active session — open a tx first.
    graph.tx().open();
    assertEquals("test-tracking-id", tx.getTrackingId());
    graph.tx().rollback();
  }

  /**
   * When {@code withTrackingId} is NOT called, {@code getTrackingId} falls back to the
   * active transaction id (an {@link Object#toString} of the {@code FrontendTransactionId}).
   */
  @Test
  public void getTrackingIdFallsBackToActiveTransactionId() {
    graph.tx().open();
    var fallback = ytdbTx().getTrackingId();
    assertNotNull(fallback);
    assertFalse("fallback tracking-id must be non-empty", fallback.isEmpty());
    graph.tx().rollback();
  }

  /**
   * Rollback clears the completed activation's monitoring after notification callbacks finish.
   */
  @Test
  public void rollbackClearsMonitoringState() {
    var tx = ytdbTx();
    tx.withTrackingId("tracking")
        .withQueryMonitoringMode(QueryMonitoringMode.EXACT)
        .withQueryListener((qd, sam, etn) -> {
        })
        .withTransactionListener(new TransactionMetricsListener() {
        });

    graph.tx().open();
    graph.addVertex();
    graph.tx().rollback();

    // After rollback, monitoring state is cleared.
    assertEquals(QueryMonitoringMode.LIGHTWEIGHT, tx.getQueryMonitoringMode());
    assertFalse(tx.isQueryMetricsEnabled());
    assertFalse(tx.isTransactionMetricsEnabled());
  }

  /**
   * Fluent setters reject {@code null} via {@link java.util.Objects#requireNonNull} —
   * exercise each branch.
   */
  @Test
  public void fluentSettersRejectNull() {
    var tx = ytdbTx();
    assertThrowsNpe(() -> tx.withTrackingId(null));
    assertThrowsNpe(() -> tx.withQueryMonitoringMode(null));
    assertThrowsNpe(() -> tx.withQueryListener(null));
    assertThrowsNpe(() -> tx.withTransactionListener(null));
  }

  /**
   * {@code getDatabaseSession} on a closed transaction throws — pin the
   * {@code activeSession == null} branch.
   */
  @Test
  public void getDatabaseSessionOnClosedTxThrows() {
    var tx = ytdbTx();
    var thrown = assertThrows(IllegalStateException.class, tx::getDatabaseSession);
    assertTrue(
        "expected message to mention 'not active' but was: " + thrown.getMessage(),
        thrown.getMessage().contains("not active"));
  }

  /**
   * On a fresh thread-local transaction without ever opening, {@code isOpen} returns
   * {@code false} — covers the {@code activeSession == null} path of
   * {@link YTDBTransaction#isOpen()}.
   */
  @Test
  public void freshTransactionIsClosed() {
    var tx = ytdbTx();
    assertFalse(tx.isOpen());
  }

  /** Listeners can read completed settings before or after graph close, even when they then fail. */
  @Test
  public void completionNotificationsObserveCompletedMonitoring() {
    for (var commit : new boolean[] {true, false}) {
      for (var fail : new boolean[] {false, true}) {
        for (var beforeGraph : new boolean[] {false, true}) {
          var tx = ytdbTx();
          tx.clearTransactionListeners();
          var queryListener = mock(QueryMetricsListener.class);
          var transactionListener = mock(TransactionMetricsListener.class);
          var notified = new AtomicBoolean();
          var frontend = new AtomicReference<FrontendTransactionImpl>();
          var threshold = Duration.ofMillis(7);
          var failure = new IllegalStateException("after reading completed monitoring");
          Consumer<Transaction.Status> listener = status -> {
            assertEquals(commit ? Transaction.Status.COMMIT : Transaction.Status.ROLLBACK, status);
            assertEquals("t1", tx.getTrackingId());
            assertEquals(QueryMonitoringMode.EXACT, tx.getQueryMonitoringMode());
            assertSame(queryListener, tx.getQueryMetricsListener());
            assertTrue(tx.isQueryMetricsEnabled());
            assertTrue(tx.isTransactionMetricsEnabled());
            var settings = tx.monitoringSettings();
            assertEquals("t1", settings.getExplicitTrackingId());
            assertEquals(QueryMonitoringMode.EXACT, settings.mode());
            assertEquals(threshold, settings.slowQueryThresholdOverride());
            assertMembers(settings.queryListeners(), queryListener);
            assertMembers(settings.transactionListeners(), transactionListener);
            assertSame(TransactionMonitoringSettings.EMPTY, frontend.get().monitoringSettings());
            notified.set(true);
            if (fail) {
              throw failure;
            }
          };
          if (beforeGraph) {
            tx.addTransactionListener(listener);
          }
          tx.withTrackingId("t1").withQueryMonitoringMode(QueryMonitoringMode.EXACT)
              .withQueryListener(queryListener).withTransactionListener(transactionListener)
              .withSlowQueryThresholdOverride(threshold);
          tx.open();
          graph.addVertex();
          var session = tx.getDatabaseSession();
          frontend.set(session.getActiveTransaction());
          if (!beforeGraph) {
            tx.addTransactionListener(listener);
          }
          if (fail) {
            assertSame(failure, assertThrows(RuntimeException.class, () -> complete(tx, commit)));
          } else {
            complete(tx, commit);
          }
          assertTrue("the monitoring-reading listener must run", notified.get());
          assertTrue(session.isClosed());
          assertFalse(tx.isOpen());
          assertMonitoringCleared(tx);
          assertThrows(IllegalStateException.class, tx::getTrackingId);
          verify(transactionListener, times(commit ? 1 : 0))
              .writeTransactionCommitted(any(), anyLong(), anyLong());
          tx.removeTransactionListener(listener);
        }
      }
    }
  }

  @Test
  public void sessionlessCommitNotificationReadsEnclosingFallbackId() {
    assertSessionlessNotificationReadsEnclosingFallbackId(true);
  }

  @Test
  public void sessionlessRollbackNotificationReadsEnclosingFallbackId() {
    assertSessionlessNotificationReadsEnclosingFallbackId(false);
  }

  private void assertSessionlessNotificationReadsEnclosingFallbackId(boolean nestedCommit) {
    var tx = ytdbTx();
    tx.open();
    var expected = tx.getTrackingId();
    var ids = new ArrayList<String>();
    var nested = new AtomicBoolean();
    tx.onReadWrite(ignored -> {
    });
    Consumer<Transaction.Status> listener = status -> {
      assertFalse(tx.isOpen());
      if (nested.getAndSet(true)) {
        assertEquals(nestedCommit ? Transaction.Status.COMMIT : Transaction.Status.ROLLBACK,
            status);
        ids.add(tx.getTrackingId());
      } else {
        assertEquals(Transaction.Status.COMMIT, status);
        complete(tx, nestedCommit);
      }
    };
    tx.addTransactionListener(listener);
    try {
      tx.commit();
      assertEquals(List.of(expected), ids);
    } finally {
      tx.removeTransactionListener(listener);
      tx.onReadWrite(Transaction.READ_WRITE_BEHAVIOR.AUTO);
    }
  }

  @Test
  public void statusCallbackCanReadFallbackAndPrepareSettingsWithoutOpening() {
    var tx = ytdbTx();
    tx.open();
    var frontend = tx.getDatabaseSession().getActiveTransaction();
    var fallback = tx.getTrackingId();
    Consumer<Transaction.Status> listener = status -> {
      assertSame(TransactionMonitoringSettings.EMPTY, frontend.monitoringSettings());
      assertEquals(fallback, tx.getTrackingId());
      tx.withTrackingId("pending").withSlowQueryThresholdOverride(Duration.ZERO);
      assertFalse(tx.isOpen());
    };

    tx.addTransactionListener(listener);
    try {
      tx.rollback();
    } finally {
      tx.removeTransactionListener(listener);
    }
    assertEquals("pending", tx.getTrackingId());
    tx.open();
    assertEquals("pending", tx.getTrackingId());
    assertEquals(Duration.ZERO, tx.monitoringSettings().slowQueryThresholdOverride());
    tx.rollback();
  }

  @Test
  public void statusCallbackCanOpenAndConfigureIndependentSettings() {
    for (var commit : new boolean[] {true, false}) {
      var tx = ytdbTx();
      var completedThreshold = Duration.ofMillis(7);
      var newThreshold = Duration.ZERO;
      tx.withSlowQueryThresholdOverride(completedThreshold).open();
      Consumer<Transaction.Status> listener = status -> {
        var completed = tx.monitoringSettings();
        assertEquals(completedThreshold, completed.slowQueryThresholdOverride());
        tx.open();
        var reopened = tx.getDatabaseSession().getActiveTransaction();
        assertSame(TransactionMonitoringSettings.EMPTY, tx.monitoringSettings());
        assertSame(TransactionMonitoringSettings.EMPTY, reopened.monitoringSettings());
        tx.withSlowQueryThresholdOverride(newThreshold);
        assertSame(tx.monitoringSettings(), reopened.monitoringSettings());
        assertEquals(newThreshold, reopened.monitoringSettings().slowQueryThresholdOverride());
        assertEquals(completedThreshold, completed.slowQueryThresholdOverride());
      };
      tx.addTransactionListener(listener);
      try {
        complete(tx, commit);
        assertTrue(tx.isOpen());
        assertEquals(newThreshold, tx.monitoringSettings().slowQueryThresholdOverride());
      } finally {
        tx.removeTransactionListener(listener);
      }
      tx.rollback();
    }
  }

  /** Identical values belong to the newer generation, including configuration before open. */
  @Test
  public void identicalMonitoringSettingsSurviveNewerActivation() {
    for (var commit : new boolean[] {true, false}) {
      for (var fail : new boolean[] {false, true}) {
        for (var beforeGraph : new boolean[] {false, true}) {
          for (var configureBeforeOpen : new boolean[] {false, true}) {
            var tx = ytdbTx();
            tx.clearTransactionListeners();
            var queryListener = mock(QueryMetricsListener.class);
            var transactionListener = mock(TransactionMetricsListener.class);
            var failure = new IllegalArgumentException("after identical configuration");
            Runnable configure = () -> tx.withTrackingId("same")
                .withQueryMonitoringMode(QueryMonitoringMode.EXACT)
                .withQueryListener(queryListener).withTransactionListener(transactionListener);
            Consumer<Transaction.Status> listener = status -> {
              if (configureBeforeOpen) {
                configure.run();
                tx.open();
              } else {
                tx.open();
                assertMonitoringCleared(tx);
                configure.run();
              }
              if (fail) {
                throw failure;
              }
            };
            if (beforeGraph) {
              tx.addTransactionListener(listener);
            }
            configure.run();
            tx.open();
            graph.addVertex();
            if (!beforeGraph) {
              tx.addTransactionListener(listener);
            }
            if (fail) {
              assertSame(failure, assertThrows(RuntimeException.class, () -> complete(tx, commit)));
            } else {
              complete(tx, commit);
            }
            assertTrue(tx.isOpen());
            assertEquals("same", tx.getTrackingId());
            assertEquals(QueryMonitoringMode.EXACT, tx.getQueryMonitoringMode());
            assertSame(queryListener, tx.getQueryMetricsListener());
            assertTrue(tx.isQueryMetricsEnabled());
            assertTrue(tx.isTransactionMetricsEnabled());
            tx.removeTransactionListener(listener);
            graph.addVertex();
            tx.commit();
            verify(transactionListener, times(commit ? 2 : 1))
                .writeTransactionCommitted(any(), anyLong(), anyLong());
          }
        }
      }
    }
  }

  /** Each setter starts fresh before reopen and carries no other completed settings with it. */
  @Test
  public void partialMonitoringConfiguredBeforeReopenStartsFromDefaults() {
    var queryListener = mock(QueryMetricsListener.class);
    var transactionListener = mock(TransactionMetricsListener.class);
    List<Consumer<YTDBTransaction>> setters = List.of(
        tx -> tx.withTrackingId("newer"),
        tx -> tx.withQueryMonitoringMode(QueryMonitoringMode.EXACT),
        tx -> tx.withQueryListener(queryListener),
        tx -> tx.withTransactionListener(transactionListener));
    for (var commit : new boolean[] {true, false}) {
      for (var setting = 0; setting < setters.size(); setting++) {
        var tx = ytdbTx();
        tx.clearTransactionListeners();
        var selectedSetting = setting;
        Runnable assertConfigured = () -> {
          assertEquals(selectedSetting == 1 ? QueryMonitoringMode.EXACT
              : QueryMonitoringMode.LIGHTWEIGHT, tx.getQueryMonitoringMode());
          assertSame(selectedSetting == 2 ? queryListener : QueryMetricsListener.NO_OP,
              tx.getQueryMetricsListener());
          assertEquals(selectedSetting == 2, tx.isQueryMetricsEnabled());
          assertEquals(selectedSetting == 3, tx.isTransactionMetricsEnabled());
        };
        Consumer<Transaction.Status> listener = status -> {
          setters.get(selectedSetting).accept(tx);
          assertConfigured.run();
          if (selectedSetting == 0) {
            assertEquals("newer", tx.getTrackingId());
          } else {
            assertThrows(IllegalStateException.class, tx::getTrackingId);
          }
          tx.open();
        };
        tx.addTransactionListener(listener);
        monitor(tx, "completed");
        tx.open();
        complete(tx, commit);
        assertTrue(tx.isOpen());
        assertFalse("completed".equals(tx.getTrackingId()));
        if (selectedSetting == 0) {
          assertEquals("newer", tx.getTrackingId());
        }
        assertConfigured.run();
        tx.removeTransactionListener(listener);
        tx.rollback();
      }
    }
  }

  /** An early completion listener failure stops notifications but releases the session and metrics. */
  @Test
  public void earlyListenerFailureCleansCommitAndRollback() {
    for (var commit : new boolean[] {true, false}) {
      var tx = ytdbTx();
      tx.clearTransactionListeners();
      var failure = new IllegalStateException("listener failed");
      List<Transaction.Status> events = new ArrayList<>();
      Consumer<Transaction.Status> listener = status -> {
        events.add(status);
        throw failure;
      };
      tx.addTransactionListener(listener);
      monitor(tx, "completed");
      tx.open();
      graph.addVertex();
      var session = tx.getDatabaseSession();
      var scope = ((YTDBGraphImplAbstract) graph).currentScope();
      assertSame(failure, assertThrows(RuntimeException.class,
          () -> complete(tx, commit)));
      assertEquals(List.of(commit ? Transaction.Status.COMMIT : Transaction.Status.ROLLBACK),
          events);
      assertTrue(session.isClosed());
      assertFalse(tx.isOpen());
      assertMonitoringCleared(tx);
      // Both cleanup owners can run without closing the detached session again.
      ((YTDBGraphImplAbstract) graph).closeCachedSession(scope, session);
      tx.removeTransactionListener(listener);
      tx.open();
      assertFalse("completed".equals(tx.getTrackingId()));
      assertEquals(commit ? 1L : 0L, (long) graph.traversal().V().count().next());
      // Remove committed data before the rollback case in this test.
      graph.traversal().V().drop().iterate();
      tx.commit();
    }
  }

  /** Explicit and traversal-driven listener activations survive failure before or after graph close. */
  @Test
  public void listenerFailurePreservesNewerActivation() {
    for (var traversal : new boolean[] {false, true}) {
      for (var beforeGraph : new boolean[] {false, true}) {
        var tx = ytdbTx();
        tx.clearTransactionListeners();
        var failure = new IllegalArgumentException("after reopen");
        Consumer<Transaction.Status> listener = status -> {
          if (traversal) {
            graph.traversal().V().count().next();
          } else {
            tx.open();
          }
          monitor(tx, "newer");
          throw failure;
        };
        if (beforeGraph) {
          tx.addTransactionListener(listener);
        }
        monitor(tx, "completed");
        tx.open();
        var attemptedSession = tx.getDatabaseSession();
        if (!beforeGraph) {
          tx.addTransactionListener(listener);
        }
        assertSame(failure, assertThrows(RuntimeException.class, tx::commit));
        assertTrue(tx.isOpen());
        assertTrue(tx.getDatabaseSession().isTxActive());
        assertFalse(tx.getDatabaseSession().isClosed());
        if (beforeGraph) {
          assertSame(attemptedSession, tx.getDatabaseSession());
        }
        assertEquals("newer", tx.getTrackingId());
        assertEquals(QueryMonitoringMode.EXACT, tx.getQueryMonitoringMode());
        assertTrue(tx.isQueryMetricsEnabled());
        assertTrue(tx.isTransactionMetricsEnabled());
        tx.removeTransactionListener(listener);
        tx.rollback();
      }
    }
  }

  /** A later listener can reopen after a successful notification without losing the new metrics. */
  @Test
  public void successfulNotificationPreservesNewerMonitoring() {
    for (var commit : new boolean[] {true, false}) {
      var tx = ytdbTx();
      tx.open();
      Consumer<Transaction.Status> listener = status -> {
        tx.open();
        monitor(tx, "newer");
      };
      tx.addTransactionListener(listener);
      complete(tx, commit);
      assertTrue(tx.isOpen());
      assertEquals("newer", tx.getTrackingId());
      assertTrue(tx.isTransactionMetricsEnabled());
      tx.removeTransactionListener(listener);
      tx.rollback();
    }
  }

  /** Failed commit and rollback cleanup preserve metrics configured by a real session-close hook. */
  @Test
  public void sessionCloseCallbackPreservesNewerMonitoringAfterListenerFailure() {
    for (var commit : new boolean[] {true, false}) {
      var tx = ytdbTx();
      tx.clearTransactionListeners();
      var failure = new IllegalStateException("early listener failed");
      Consumer<Transaction.Status> listener = status -> {
        throw failure;
      };
      tx.addTransactionListener(listener);
      monitor(tx, "completed");
      tx.open();
      var attemptedSession = tx.getDatabaseSession();
      var reopened = new AtomicBoolean();
      QueryMetricsListener queryListener = (details, start, duration) -> {
      };
      var transactionListener = mock(TransactionMetricsListener.class);
      attemptedSession.registerListener(new SessionListener() {
        @Override
        public void onClose(DatabaseSessionEmbedded session) {
          if (reopened.compareAndSet(false, true)) {
            tx.open();
            assertMonitoringCleared(tx);
            tx.withTrackingId("newer").withQueryMonitoringMode(QueryMonitoringMode.EXACT)
                .withQueryListener(queryListener).withTransactionListener(transactionListener);
          }
        }
      });
      assertSame(failure, assertThrows(RuntimeException.class, () -> complete(tx, commit)));
      assertTrue("session-close callback must run", reopened.get());
      assertTrue(attemptedSession.isClosed());
      assertTrue(tx.isOpen());
      assertFalse(tx.getDatabaseSession().isClosed());
      assertEquals("newer", tx.getTrackingId());
      assertEquals(QueryMonitoringMode.EXACT, tx.getQueryMonitoringMode());
      assertSame(queryListener, tx.getQueryMetricsListener());
      assertTrue(tx.isTransactionMetricsEnabled());
      tx.removeTransactionListener(listener);
      graph.addVertex();
      tx.commit();
      verify(transactionListener).writeTransactionCommitted(any(), anyLong(), anyLong());
    }
  }

  /** Successful session close can reopen with fresh defaults and retain even identical settings. */
  @Test
  public void sessionCloseCallbackPreservesNewerMonitoringAfterSuccessfulCompletion() {
    for (var commit : new boolean[] {true, false}) {
      var tx = ytdbTx();
      var queryListener = mock(QueryMetricsListener.class);
      var transactionListener = mock(TransactionMetricsListener.class);
      Runnable configure = () -> tx.withTrackingId("same")
          .withQueryMonitoringMode(QueryMonitoringMode.EXACT)
          .withQueryListener(queryListener).withTransactionListener(transactionListener);
      configure.run();
      tx.open();
      var attemptedSession = tx.getDatabaseSession();
      var reopened = new AtomicBoolean();
      attemptedSession.registerListener(new SessionListener() {
        @Override
        public void onClose(DatabaseSessionEmbedded session) {
          if (reopened.compareAndSet(false, true)) {
            assertEquals("same", tx.getTrackingId());
            assertEquals(QueryMonitoringMode.EXACT, tx.getQueryMonitoringMode());
            tx.open();
            assertMonitoringCleared(tx);
            configure.run();
          }
        }
      });
      complete(tx, commit);
      assertTrue(reopened.get());
      assertTrue(attemptedSession.isClosed());
      assertTrue(tx.isOpen());
      assertEquals("same", tx.getTrackingId());
      assertEquals(QueryMonitoringMode.EXACT, tx.getQueryMonitoringMode());
      assertSame(queryListener, tx.getQueryMetricsListener());
      assertTrue(tx.isTransactionMetricsEnabled());
      graph.addVertex();
      tx.commit();
      verify(transactionListener).writeTransactionCommitted(any(), anyLong(), anyLong());
    }
  }

  /** Reopening without new settings never inherits completed metrics, on either outcome route. */
  @Test
  public void notificationReopenWithoutConfigurationGetsFreshMonitoring() {
    for (var commit : new boolean[] {true, false}) {
      for (var fail : new boolean[] {false, true}) {
        for (var beforeGraph : new boolean[] {false, true}) {
          var tx = ytdbTx();
          tx.clearTransactionListeners();
          var failure = new IllegalArgumentException("after reopen");
          Consumer<Transaction.Status> listener = status -> {
            tx.open();
            if (fail) {
              throw failure;
            }
          };
          if (beforeGraph) {
            tx.addTransactionListener(listener);
          }
          var completedListener = mock(TransactionMetricsListener.class);
          monitor(tx, "completed");
          tx.withTransactionListener(completedListener);
          tx.open();
          graph.addVertex();
          if (!beforeGraph) {
            tx.addTransactionListener(listener);
          }
          if (fail) {
            assertSame(failure, assertThrows(RuntimeException.class, () -> complete(tx, commit)));
          } else {
            complete(tx, commit);
          }
          assertTrue(tx.isOpen());
          assertFalse("completed".equals(tx.getTrackingId()));
          assertMonitoringCleared(tx);
          tx.removeTransactionListener(listener);
          graph.addVertex();
          tx.commit();
          verify(completedListener, times(commit ? 1 : 0))
              .writeTransactionCommitted(any(), anyLong(), anyLong());
        }
      }
    }
  }

  /** Nested completion restores the enclosing attempt and never closes a third activation. */
  @Test
  public void reentrantCompletionPreservesNewestActivationAndMonitoring() {
    var tx = ytdbTx();
    tx.clearTransactionListeners();
    monitor(tx, "outer");
    var reentered = new AtomicBoolean();
    Consumer<Transaction.Status> listener = status -> {
      if (reentered.compareAndSet(false, true)) {
        assertEquals("outer", tx.getTrackingId());
        tx.open();
        assertMonitoringCleared(tx);
        monitor(tx, "nested");
        tx.commit();
        tx.open();
        assertMonitoringCleared(tx);
        monitor(tx, "newest");
      } else {
        assertEquals("nested", tx.getTrackingId());
        assertEquals(QueryMonitoringMode.EXACT, tx.getQueryMonitoringMode());
        assertTrue(tx.isQueryMetricsEnabled());
        assertTrue(tx.isTransactionMetricsEnabled());
      }
    };
    tx.addTransactionListener(listener);
    tx.open();
    var attemptedSession = tx.getDatabaseSession();
    tx.commit();
    assertTrue(reentered.get());
    assertTrue(tx.isOpen());
    assertFalse(tx.getDatabaseSession().isClosed());
    assertEquals("newest", tx.getTrackingId());
    assertEquals(QueryMonitoringMode.EXACT, tx.getQueryMonitoringMode());
    assertTrue(tx.isQueryMetricsEnabled());
    assertTrue(tx.isTransactionMetricsEnabled());
    tx.removeTransactionListener(listener);
    tx.rollback();
    assertTrue(attemptedSession.isClosed());
  }

  /** Outer commit and rollback close only their session while the suspended inner cache stays live. */
  @Test
  public void successfulOuterCompletionLeavesIdleOrActiveInnerSessionAlone() {
    for (var commit : new boolean[] {true, false}) {
      for (var activeInner : new boolean[] {false, true}) {
        var tx = ytdbTx();
        monitor(tx, "outer");
        tx.open();
        var outerSession = tx.getDatabaseSession();
        List<Transaction.Status> events = new ArrayList<>();
        Consumer<Transaction.Status> listener = events::add;
        tx.addTransactionListener(listener);
        graph.withSuspendedTransaction(() -> {
          var inner = ytdbTx();
          monitor(inner, "inner");
          if (activeInner) {
            inner.open();
          }
          var innerSession = ((YTDBGraphImplAbstract) graph).getUnderlyingDatabaseSession();
          complete(tx, commit);
          assertTrue(outerSession.isClosed());
          assertFalse(tx.isOpen());
          assertMonitoringCleared(tx);
          assertFalse(innerSession.isClosed());
          assertSame(innerSession,
              ((YTDBGraphImplAbstract) graph).getUnderlyingDatabaseSession());
          assertEquals(activeInner, inner.isOpen());
          assertEquals("inner", inner.getTrackingId());
          assertTrue(inner.isTransactionMetricsEnabled());
          assertEquals(List.of(commit ? Transaction.Status.COMMIT : Transaction.Status.ROLLBACK),
              events);
          if (activeInner) {
            assertSame(innerSession, inner.getDatabaseSession());
            inner.rollback();
          }
          return null;
        });
        assertSame(tx, graph.tx());
        tx.removeTransactionListener(listener);
      }
    }
  }

  /** A listener failing after outer graph cleanup must not close an idle suspended inner session. */
  @Test
  public void failedOuterNotificationLeavesIdleInnerSessionAlone() {
    for (var commit : new boolean[] {true, false}) {
      var tx = ytdbTx();
      monitor(tx, "outer");
      tx.open();
      var outerSession = tx.getDatabaseSession();
      var failure = new IllegalStateException("late listener failed");
      Consumer<Transaction.Status> listener = status -> {
        assertTrue("graph listener must close the outer session first", outerSession.isClosed());
        throw failure;
      };
      tx.addTransactionListener(listener);
      graph.withSuspendedTransaction(() -> {
        var inner = ytdbTx();
        monitor(inner, "inner");
        var innerSession = ((YTDBGraphImplAbstract) graph).getUnderlyingDatabaseSession();
        assertSame(failure, assertThrows(RuntimeException.class, () -> complete(tx, commit)));
        assertTrue(outerSession.isClosed());
        assertMonitoringCleared(tx);
        assertFalse(innerSession.isClosed());
        assertFalse(inner.isOpen());
        assertSame(innerSession, ((YTDBGraphImplAbstract) graph).getUnderlyingDatabaseSession());
        assertEquals("inner", inner.getTrackingId());
        assertTrue(inner.isTransactionMetricsEnabled());
        return null;
      });
      assertSame(tx, graph.tx());
      tx.removeTransactionListener(listener);
    }
  }

  /** A conflicting outer commit in a suspended scope closes only the outer session. */
  @Test
  public void failedOuterCommitLeavesSuspendedInnerSessionActive() {
    var tx = ytdbTx();
    tx.open();
    var vertex = graph.addVertex();
    var id = vertex.id();
    tx.commit();
    monitor(tx, "outer");
    tx.open();
    graph.traversal().V(id).property("age", 1).iterate();
    var outerSession = tx.getDatabaseSession();
    graph.withSuspendedTransaction(() -> {
      var inner = ytdbTx();
      inner.open();
      graph.traversal().V(id).property("age", 2).iterate();
      inner.commit();
      monitor(inner, "inner");
      inner.open();
      var innerSession = inner.getDatabaseSession();
      assertThrows(ConcurrentModificationException.class, tx::commit);
      assertTrue(outerSession.isClosed());
      assertMonitoringCleared(tx);
      assertSame(innerSession, inner.getDatabaseSession());
      assertTrue(inner.isOpen());
      assertFalse(innerSession.isClosed());
      assertEquals("inner", inner.getTrackingId());
      inner.rollback();
      return null;
    });
    assertSame(tx, graph.tx());
    tx.open();
    assertFalse("outer".equals(tx.getTrackingId()));
    tx.rollback();
  }

  /** A database failure stays primary when close also fails, including identical throwable objects. */
  @Test
  public void databaseFailureSuppressesDistinctCloseFailureAndDetachesOnce() {
    for (var sameFailure : new boolean[] {false, true}) {
      var fixture = mockSessionGraph();
      var failure = new AssertionError("database failure");
      var closeFailure = sameFailure ? failure : new AssertionError("incomplete teardown");
      doThrow(failure).when(fixture.session()).commit();
      doThrow(closeFailure).when(fixture.session()).close();
      var tx = fixture.graph().tx();
      monitor(tx, "completed");
      tx.open();
      var scope = fixture.graph().currentScope();
      assertSame(failure, assertThrows(AssertionError.class, tx::commit));
      assertEquals(sameFailure ? 0 : 1, failure.getSuppressed().length);
      if (!sameFailure) {
        assertSame(closeFailure, failure.getSuppressed()[0]);
      }
      assertMonitoringCleared(tx);
      assertFalse(tx.isOpen());
      fixture.graph().closeCachedSession(scope, fixture.session());
      verify(fixture.session(), times(1)).close();
      var fresh = mock(DatabaseSessionEmbedded.class);
      when(fixture.graph().acquireSession()).thenReturn(fresh);
      assertSame(fresh, fixture.graph().getUnderlyingDatabaseSession());
    }
  }

  /** A real nested database begin leaves work active after graph commit and reaches the guard. */
  @Test
  public void nestedDatabaseCommitRejectsStillActiveSessionAndCleansIt() {
    var tx = ytdbTx();
    tx.clearTransactionListeners();
    var nestingObserved = new AtomicBoolean();
    Consumer<Transaction.Status> earlyListener = status -> {
      assertEquals(Transaction.Status.COMMIT, status);
      var session = ((YTDBGraphImplAbstract) graph).getUnderlyingDatabaseSession();
      assertTrue("nested commit must leave the database transaction active", session.isTxActive());
      assertEquals(1, session.getActiveTransaction().amountOfNestedTxs());
      nestingObserved.set(true);
    };
    tx.addTransactionListener(earlyListener);
    monitor(tx, "nested");
    tx.open();
    var session = tx.getDatabaseSession();
    session.begin();
    assertEquals(2, session.getActiveTransaction().amountOfNestedTxs());
    graph.addVertex();
    var lateNotified = new AtomicBoolean();
    Consumer<Transaction.Status> lateListener = status -> lateNotified.set(true);
    tx.addTransactionListener(lateListener);
    var failure = assertThrows(IllegalStateException.class, tx::commit);
    assertEquals("Transaction is still active", failure.getMessage());
    assertTrue(nestingObserved.get());
    assertFalse("the guard must stop later notifications", lateNotified.get());
    assertTrue(session.isClosed());
    assertFalse(tx.isOpen());
    assertMonitoringCleared(tx);
    tx.removeTransactionListener(earlyListener);
    tx.removeTransactionListener(lateListener);
    tx.open();
    assertFalse("nested".equals(tx.getTrackingId()));
    assertEquals("unfinished nested work must not be saved", 0L,
        (long) graph.traversal().V().count().next());
    tx.rollback();
  }

  /** A graph-listener close failure is primary and must not trigger a second pooled close. */
  @Test
  public void graphListenerCloseFailureIsPrimaryAndNotRetried() {
    var fixture = mockSessionGraph();
    var failure = new IllegalStateException("close failed");
    doThrow(failure).when(fixture.session()).close();
    var tx = fixture.graph().tx();
    monitor(tx, "completed");
    tx.open();
    assertSame(failure, assertThrows(RuntimeException.class, tx::commit));
    assertEquals(0, failure.getSuppressed().length);
    assertMonitoringCleared(tx);
    verify(fixture.session(), times(1)).close();
  }

  private static void complete(YTDBTransaction tx, boolean commit) {
    if (commit) {
      tx.commit();
    } else {
      tx.rollback();
    }
  }

  private static void monitor(YTDBTransaction tx, String id) {
    tx.withTrackingId(id).withQueryMonitoringMode(QueryMonitoringMode.EXACT)
        .withQueryListener((details, start, duration) -> {
        }).withTransactionListener(new TransactionMetricsListener() {
        });
  }

  private static void assertMonitoringCleared(YTDBTransaction tx) {
    assertEquals(QueryMonitoringMode.LIGHTWEIGHT, tx.getQueryMonitoringMode());
    assertFalse(tx.isQueryMetricsEnabled());
    assertFalse(tx.isTransactionMetricsEnabled());
    assertSame(QueryMetricsListener.NO_OP, tx.getQueryMetricsListener());
  }

  private static MockSessionGraph mockSessionGraph() {
    var graph = mock(YTDBGraphImplAbstract.class,
        withSettings().useConstructor(new BaseConfiguration()).defaultAnswer(CALLS_REAL_METHODS));
    var session = mock(DatabaseSessionEmbedded.class);
    var active = new AtomicReference<FrontendTransactionImpl>();
    when(graph.acquireSession()).thenReturn(session);
    when(session.isTxActive()).thenAnswer(invocation -> active.get() != null);
    when(session.getActiveTransactionOrNull()).thenAnswer(invocation -> active.get());
    when(session.begin()).thenAnswer(invocation -> {
      var frontend = new FrontendTransactionImpl(session, false);
      active.set(frontend);
      return frontend;
    });
    doAnswer(invocation -> {
      active.set(null);
      return null;
    }).when(session).commit();
    return new MockSessionGraph(graph, session);
  }

  private record MockSessionGraph(YTDBGraphImplAbstract graph, DatabaseSessionEmbedded session) {
  }

  /**
   * Tiny helper — assert that a thunk throws {@link NullPointerException}. Avoids a
   * test-utility import from elsewhere (kept local).
   */
  private static void assertThrowsNpe(Runnable thunk) {
    assertThrows(NullPointerException.class, thunk::run);
  }
}
