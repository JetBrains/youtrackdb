package com.jetbrains.youtrackdb.internal.core.tx;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.api.exception.RecordDuplicatedException;
import com.jetbrains.youtrackdb.internal.DbTestBase;
import com.jetbrains.youtrackdb.internal.SequentialTest;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.CompletionOutcome;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.TransactionMetricsListener;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.TransactionMonitoringSettings;
import com.jetbrains.youtrackdb.internal.core.db.SessionListener;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass;
import com.jetbrains.youtrackdb.internal.core.query.RegisteredQuery;
import com.jetbrains.youtrackdb.internal.core.sql.executor.cache.QueryResultCache;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.Test;
import org.junit.experimental.categories.Category;

@Category(SequentialTest.class)
public class WriteCommitDispatchTest extends DbTestBase {

  private record Event(String recipient, String trackingId, String explicitId, String database) {
  }

  @Test
  public void sessionCommitUsesCapturedGlobalsBeforeFixedAttachedListeners() {
    var events = new ArrayList<Event>();
    var old = record("old", events);
    var unchanged = record("unchanged", events);
    var late = record("late", events);
    var attachedAfterSelection = record("too late", events);
    YourTracks.registerGlobalTransactionListener(old);
    YourTracks.registerGlobalTransactionListener(unchanged);
    try {
      var frontend = session.begin();
      var settings = attach(frontend, committed(details -> {
        frontend.monitoringSettings().addTransactionListener(attachedAfterSelection);
        frontend.monitoringSettings().setExplicitTrackingId("too late");
      }), record("local 1", events), record("local 2", events));
      settings.setExplicitTrackingId("explicit");
      YourTracks.removeGlobalTransactionListener(old);
      YourTracks.registerGlobalTransactionListener(late);

      session.begin();
      session.newVertex("V");
      session.commit();
      assertThat(events).isEmpty();
      session.commit();

      var next = session.begin();
      var fallback = next.getFallbackTrackingId();
      session.newVertex("V");
      session.commit();

      session.beginReadOnly();
      session.commit();
      session.begin();
      session.newVertex("V");
      session.rollback();

      assertThat(events).containsExactly(
          new Event("old", "explicit", "explicit", null),
          new Event("unchanged", "explicit", "explicit", null),
          new Event("local 1", "explicit", "explicit", null),
          new Event("local 2", "explicit", "explicit", null),
          new Event("unchanged", fallback, null, null),
          new Event("late", fallback, null, null));
    } finally {
      YourTracks.removeGlobalTransactionListener(old);
      YourTracks.removeGlobalTransactionListener(unchanged);
      YourTracks.removeGlobalTransactionListener(late);
    }
  }

  @Test
  public void listenerOwnedRecursionGuardAllowsOneCommitThroughAnotherSession() {
    var insideNestedCommit = new boolean[1];
    var outerTrackingId = new AtomicReference<String>();
    var nestedTrackingId = new AtomicReference<String>();
    var observed = new ArrayList<String>();
    var listener = new TransactionMetricsListener() {
      @Override
      public void writeTransactionCommitted(TransactionDetails details, long start, long duration) {
        if (insideNestedCommit[0]) {
          observed.add("nested " + details.getTransactionTrackingId());
          return;
        }

        outerTrackingId.set(details.getTransactionTrackingId());
        observed.add("outer " + details.getTransactionTrackingId());
        insideNestedCommit[0] = true;
        try (var other = openDatabase()) {
          var nested = other.begin();
          nestedTrackingId.set(nested.getFallbackTrackingId());
          other.newVertex("V").setProperty("listenerGuard", "nested");
          other.commit();
        } finally {
          insideNestedCommit[0] = false;
        }
      }
    };
    YourTracks.registerGlobalTransactionListener(listener);
    try {
      var outer = session.begin();
      var outerId = outer.getFallbackTrackingId();
      session.newVertex("V").setProperty("listenerGuard", "outer");
      session.commit();
      assertThat(outerTrackingId.get()).isEqualTo(outerId);
      assertThat(observed).containsExactly("outer " + outerId,
          "nested " + nestedTrackingId.get());
      assertThat(nestedTrackingId.get()).isNotEqualTo(outerId);
      assertDurableListenerGuardVertices();
    } finally {
      YourTracks.removeGlobalTransactionListener(listener);
    }
  }

  @Test
  public void globalListenerCannotUseCommittingSessionOnEitherOutcome() {
    var type = session.getMetadata().getSchema().createClass("GlobalGuard", 1);
    type.createProperty("key", PropertyType.STRING).createIndex(SchemaClass.INDEX_TYPE.UNIQUE);
    var results = new ArrayList<Throwable>();
    var listener = new TransactionMetricsListener() {
      private void probe() {
        try {
          session.exists(null);
          results.add(null);
        } catch (RuntimeException failure) {
          results.add(failure);
        }
      }

      @Override
      public void writeTransactionCommitted(TransactionDetails details, long start, long duration) {
        probe();
      }

      @Override
      public void writeTransactionFailed(TransactionDetails details, long start, long duration,
          Exception cause) {
        probe();
      }
    };
    YourTracks.registerGlobalTransactionListener(listener);
    try {
      session.begin();
      session.newInstance("GlobalGuard").setProperty("key", "same");
      session.commit();
      session.begin();
      session.newInstance("GlobalGuard").setProperty("key", "same");
      assertThrows(RecordDuplicatedException.class, session::commit);
      assertThat(results).hasSize(2).allSatisfy(failure -> assertThat(failure)
          .isExactlyInstanceOf(IllegalStateException.class)
          .hasMessage("Cannot use the committing session from a write-commit outcome listener"));
    } finally {
      YourTracks.removeGlobalTransactionListener(listener);
    }
  }

  private void assertDurableListenerGuardVertices() {
    session.beginReadOnly();
    try (var rows = session.query("select listenerGuard from V")) {
      assertThat(rows.stream().map(row -> (String) row.getProperty("listenerGuard")))
          .containsExactlyInAnyOrder("outer", "nested");
    } finally {
      session.rollback();
    }
  }

  @Test
  public void callbackDiagnosticAndAfterCommitFailuresDoNotUndoDurableWrite() {
    var events = new ArrayList<String>();
    session.registerListener(new SessionListener() {
      @Override
      public void onAfterTxCommit(Transaction transaction, Map<RID, RID> updatedRids) {
        events.add("after commit " + updatedRids.size());
        throw new AssertionError("after-commit probe");
      }

      @Override
      public void onAfterTxRollback(Transaction transaction) {
        events.add("rollback");
      }
    });
    var tx = session.begin();
    attach(tx, throwing(new IllegalStateException(), events),
        throwing(new LinkageError(), events), throwing(new AssertionError(), events),
        committed(details -> events.add("last")));
    session.newVertex("V").setProperty("probe", "kept");
    withDiagnosticHandler(record -> {
      if (record.getMessage().startsWith("After-commit work failed")) {
        events.add(record.getMessage());
      } else if (isListenerDiagnostic(record)) {
        events.add("diagnostic");
        throw new AssertionError("diagnostic probe");
      }
    }, session::commit);

    assertThat(tx.isActive()).isFalse();
    assertThat(events).containsExactly("IllegalStateException", "diagnostic",
        "LinkageError", "diagnostic", "AssertionError", "diagnostic", "last", "after commit 1",
        "After-commit work failed with java.lang.AssertionError");
    assertDurableVertex();
  }

  @Test
  public void fatalListenerOrDiagnosticClosesCommittedTransactionAndReleasesSchemaLock()
      throws Exception {
    for (boolean diagnostic : List.of(false, true)) {
      var events = new ArrayList<String>();
      var observer = new SessionListener() {
        @Override
        public void onAfterTxCommit(Transaction transaction, Map<RID, RID> updatedRids) {
          events.add("after commit");
        }

        @Override
        public void onAfterTxRollback(Transaction transaction) {
          events.add("rollback");
        }
      };
      session.registerListener(observer);
      var tx = session.begin();
      var className = diagnostic ? "DiagnosticProbe" : "ListenerProbe";
      session.getMetadata().getSchema().createClass(className, 1);
      var fatal = diagnostic ? new InternalError("fatal diagnostic") : new Error("fatal listener");
      attach(tx, throwing(diagnostic ? new AssertionError() : fatal, events),
          committed(details -> events.add("later")));
      if (!diagnostic) {
        // The close failure must not try to suppress the fatal error on itself.
        var query = mock(RegisteredQuery.class);
        doThrow(fatal).when(query).close();
        session.queryStarted("same-error", query);
      }
      withDiagnosticHandler(record -> {
        if (diagnostic && isListenerDiagnostic(record)) {
          throw fatal;
        }
      }, () -> assertThat(assertThrows(Error.class, session::commit)).isSameAs(fatal));
      session.unregisterListener(observer);

      assertThat(tx.getStatus()).isEqualTo(FrontendTransaction.TXSTATUS.COMPLETED);
      assertThat(tx.getAtomicOperation()).isNull();
      assertThat(events).containsExactly(diagnostic ? "AssertionError" : "Error");
      var schemaWrite = new FutureTask<>(() -> {
        try (var other = openDatabase()) {
          other.begin();
          var schema = other.getMetadata().getSchema();
          var committed = schema.getClass(className) != null;
          schema.createClass(className + "Next", 1);
          other.commit();
          return committed;
        }
      });
      assertThat(runSchemaProbe(schemaWrite)).isTrue();
      assertThat(session.begin()).isNotSameAs(tx);
      session.rollback();
    }
  }

  @Test
  public void duplicateKeyReachesCallbackButNotRetainedOutcomeOrListenerDiagnostic() {
    var key = "sensitive-probe-value";
    var type = session.getMetadata().getSchema().createClass("UniqueProbe", 1);
    type.createProperty("key", PropertyType.STRING).createIndex(SchemaClass.INDEX_TYPE.UNIQUE);
    session.begin();
    session.newInstance("UniqueProbe").setProperty("key", key);
    session.commit();

    var tx = session.begin();
    var events = new ArrayList<String>();
    var outcomes = new ArrayList<CompletionOutcome>();
    var failure = new TransactionMetricsListener() {
      @Override
      public void writeTransactionFailed(TransactionDetails details, long start, long duration,
          Exception cause) {
        events.add(!session.isTxActive() && cause.getMessage().contains(key)
            ? "failure after rollback" : "incorrect failure");
        outcomes.add(CompletionOutcome.failed(cause));
        throw new IllegalStateException(key, cause);
      }
    };
    attach(tx, failure, new TransactionMetricsListener() {
      @Override
      public void writeTransactionFailed(TransactionDetails details, long start, long duration,
          Exception cause) {
        events.add("next failure");
      }

      @Override
      public void writeTransactionCommitted(TransactionDetails details, long start, long duration) {
        events.add("wrong outcome");
      }
    });
    session.newInstance("UniqueProbe").setProperty("key", key);

    var diagnostics = new ArrayList<LogRecord>();
    withDiagnosticHandler(record -> {
      if (isListenerDiagnostic(record)) {
        diagnostics.add(record);
      }
    }, () -> assertThrows(RecordDuplicatedException.class, session::commit));

    assertThat(events).containsExactly("failure after rollback", "next failure");
    assertThat(outcomes).singleElement().satisfies(outcome -> {
      assertThat(outcome.success()).isFalse();
      assertThat(outcome.errorType()).isEqualTo(RecordDuplicatedException.class.getName());
      assertThat(outcome.toString()).doesNotContain(key);
    });
    assertThat(diagnostics).singleElement().satisfies(record -> {
      assertThat(record.getMessage()).isEqualTo("Write-commit listener "
          + failure.getClass().getName() + " failed with " + IllegalStateException.class.getName());
      assertThat(record.getThrown()).isNull();
    });
  }

  private record FailedDelivery(String recipient, String trackingId, long start, long duration,
      CompletionOutcome outcome) {
  }

  @Test
  public void duplicateKeyDeliversTheSameFailureAndTimingToCapturedGlobalsThenLocals() {
    var type = session.getMetadata().getSchema().createClass("UniqueRecipients", 1);
    type.createProperty("key", PropertyType.STRING).createIndex(SchemaClass.INDEX_TYPE.UNIQUE);
    session.begin();
    session.newInstance("UniqueRecipients").setProperty("key", "duplicate");
    session.commit();

    var deliveries = new ArrayList<FailedDelivery>();
    var global1 = recordFailedDelivery("global 1", deliveries);
    var global2 = recordFailedDelivery("global 2", deliveries);
    var late = recordFailedDelivery("late", deliveries);
    YourTracks.registerGlobalTransactionListener(global1);
    YourTracks.registerGlobalTransactionListener(global2);
    try {
      var tx = session.begin();
      YourTracks.removeGlobalTransactionListener(global1);
      YourTracks.registerGlobalTransactionListener(late);
      attach(tx, recordFailedDelivery("local 1", deliveries),
          recordFailedDelivery("local 2", deliveries)).setExplicitTrackingId("duplicate attempt");
      session.newInstance("UniqueRecipients").setProperty("key", "duplicate");

      var cause = assertThrows(RecordDuplicatedException.class, session::commit);

      assertThat(deliveries).extracting(FailedDelivery::recipient)
          .containsExactly("global 1", "global 2", "local 1", "local 2");
      var first = deliveries.getFirst();
      assertThat(deliveries).allSatisfy(delivery -> {
        assertThat(delivery.trackingId()).isEqualTo("duplicate attempt");
        assertThat(delivery.outcome()).isEqualTo(CompletionOutcome.failed(cause));
        assertThat(delivery.start()).isEqualTo(first.start());
        assertThat(delivery.duration()).isEqualTo(first.duration());
      });
    } finally {
      YourTracks.removeGlobalTransactionListener(global1);
      YourTracks.removeGlobalTransactionListener(global2);
      YourTracks.removeGlobalTransactionListener(late);
    }
  }

  private static TransactionMetricsListener recordFailedDelivery(String recipient,
      List<FailedDelivery> deliveries) {
    return new TransactionMetricsListener() {
      @Override
      public void writeTransactionCommitted(TransactionDetails details, long start, long duration) {
        deliveries.add(new FailedDelivery(recipient, details.getTransactionTrackingId(), start,
            duration, CompletionOutcome.succeeded()));
      }

      @Override
      public void writeTransactionFailed(TransactionDetails details, long start, long duration,
          Exception cause) {
        deliveries.add(new FailedDelivery(recipient, details.getTransactionTrackingId(), start,
            duration, CompletionOutcome.failed(cause)));
      }
    };
  }

  @Test
  public void closeFailuresEscapeAfterTheOnlyOutcomeAndReleaseTheSchemaLock() throws Exception {
    for (boolean cacheFailure : List.of(false, true)) {
      var events = new ArrayList<String>();
      var global = outcome("global", events);
      YourTracks.registerGlobalTransactionListener(global);
      var observer = new SessionListener() {
        @Override
        public void onBeforeTxRollback(Transaction transaction) {
          events.add("rollback");
        }
      };
      session.registerListener(observer);
      var className = cacheFailure ? "CacheCloseProbe" : "QueryCloseProbe";
      try {
        var tx = session.begin();
        attach(tx, outcome("local", events));
        session.getMetadata().getSchema().createClass(className, 1);
        var record = session.newInstance(className);
        record.setProperty("probe", "kept");
        tx.setCustomData("cleanup", "present");
        var closeFailure = new IllegalStateException("close probe");
        if (cacheFailure) {
          var cache = mock(QueryResultCache.class);
          doThrow(closeFailure).when(cache).clear();
          var field = FrontendTransactionImpl.class.getDeclaredField("queryResultCache");
          field.setAccessible(true);
          field.set(tx, cache);
        } else {
          var query = mock(RegisteredQuery.class);
          doThrow(closeFailure).when(query).close();
          session.queryStarted("close-probe", query);
        }

        assertThat(assertThrows(RuntimeException.class, session::commit)).isSameAs(closeFailure);
        assertThat(events).containsExactly("global success", "local success");
        assertThat(tx.getStatus()).isEqualTo(FrontendTransaction.TXSTATUS.COMPLETED);
        assertThat(tx.getAtomicOperation()).isNull();
        assertThat(session.getTransactionInternal()).isInstanceOf(FrontendTransactionNoTx.class);
        assertThat(tx.getEntryCount()).as("retained record entries").isZero();
        assertThat(tx.getCustomData("cleanup")).isNull();
        assertThat(record.isUnloaded()).isTrue();
      } finally {
        session.unregisterListener(observer);
        YourTracks.removeGlobalTransactionListener(global);
      }

      var readAndWrite = new FutureTask<>(() -> {
        try (var other = openDatabase()) {
          other.begin();
          try (var rows = other.query("select from " + className + " where probe = 'kept'")) {
            assertThat(rows.hasNext()).isTrue();
            rows.next();
            assertThat(rows.hasNext()).isFalse();
          }
          other.getMetadata().getSchema().createClass(className + "Next", 1);
          other.commit();
          return true;
        }
      });
      assertThat(runSchemaProbe(readAndWrite)).isTrue();
    }
  }

  private static boolean runSchemaProbe(FutureTask<Boolean> probe) throws Exception {
    var worker = Thread.ofVirtual().start(probe);
    try {
      return probe.get(10, TimeUnit.SECONDS);
    } finally {
      worker.interrupt();
      worker.join();
    }
  }

  @Test
  public void fatalFailureDeliveryKeepsTheCommitExceptionWhenSuppressionIsAvailable() {
    var type = session.getMetadata().getSchema().createClass("FatalFailureProbe", 1);
    type.createProperty("key", PropertyType.STRING).createIndex(SchemaClass.INDEX_TYPE.UNIQUE);
    session.begin();
    session.newInstance("FatalFailureProbe").setProperty("key", "duplicate");
    session.commit();

    // Cover both a fatal listener and a fatal diagnostic. A preallocated error can disable
    // suppression, but it must still propagate unchanged.
    var noSuppression = new Error("no suppression", null, false, false) {
    };
    for (var fatal : List.of(new Error("listener"), new InternalError("diagnostic"),
        noSuppression)) {
      var cause = new AtomicReference<Exception>();
      var events = new ArrayList<String>();
      var tx = session.begin();
      attach(tx, new TransactionMetricsListener() {
        @Override
        public void writeTransactionFailed(TransactionDetails details, long start, long duration,
            Exception failure) {
          events.add("first failure");
          events.add(session.isTxActive() ? "active" : "rolled back");
          cause.set(failure);
          if (fatal instanceof InternalError) {
            throw new AssertionError("trigger diagnostic");
          }
          throw fatal;
        }
      }, outcome("later", events));
      session.newInstance("FatalFailureProbe").setProperty("key", "duplicate");
      withDiagnosticHandler(record -> {
        if (fatal instanceof InternalError && isListenerDiagnostic(record)) {
          throw fatal;
        }
      }, () -> assertThat(assertThrows(Error.class, session::commit)).isSameAs(fatal));

      assertThat(events).containsExactly("first failure", "rolled back");
      assertThat(tx.getStatus()).isEqualTo(FrontendTransaction.TXSTATUS.ROLLED_BACK);
      assertThat(cause.get()).isInstanceOf(RecordDuplicatedException.class);
      if (fatal == noSuppression) {
        assertThat(fatal.getSuppressed()).isEmpty();
      } else {
        assertThat(fatal.getSuppressed()).containsExactly(cause.get());
      }
    }
  }

  @Test
  public void recoverableAfterCommitWorkAndDiagnosticFailuresKeepCallerSuccess() {
    var events = new ArrayList<String>();
    var workFailure = new AssertionError("after-commit probe");
    session.registerListener(new SessionListener() {
      @Override
      public void onAfterTxCommit(Transaction transaction, Map<RID, RID> updatedRids) {
        throw workFailure;
      }

      @Override
      public void onBeforeTxRollback(Transaction transaction) {
        events.add("rollback");
      }
    });
    var tx = session.begin();
    attach(tx, outcome("local", events));
    session.newVertex("V").setProperty("probe", "kept");
    withDiagnosticHandler(record -> {
      if (record.getMessage().startsWith("After-commit work failed")) {
        events.add("diagnostic attempt");
        throw new AssertionError("log probe");
      }
    }, session::commit);
    assertThat(events).containsExactly("local success", "diagnostic attempt");
    assertThat(tx.getStatus()).isEqualTo(FrontendTransaction.TXSTATUS.COMPLETED);
    assertDurableVertex();
  }

  @Test
  public void vetoBeforeStorageCommitDoesNotReportAnOutcome() {
    var events = new ArrayList<String>();
    var global = outcome("global", events);
    YourTracks.registerGlobalTransactionListener(global);
    session.registerListener(new SessionListener() {
      @Override
      public void onBeforeTxCommit(Transaction transaction) {
        throw new IllegalStateException("veto probe");
      }
    });
    try {
      var tx = session.begin();
      attach(tx, outcome("local", events));
      session.newVertex("V");
      assertThrows(RuntimeException.class, session::commit);
      assertThat(tx.getStatus()).isEqualTo(FrontendTransaction.TXSTATUS.ROLLED_BACK);
      assertThat(events).isEmpty();
    } finally {
      YourTracks.removeGlobalTransactionListener(global);
    }
  }

  @Test
  public void preprocessingFailureBeforeStorageCommitDoesNotReportAnOutcome() {
    var events = new ArrayList<String>();
    var failure = new IllegalStateException("preprocessing probe");
    var tx = new FrontendTransactionImpl(session) {
      @Override
      public void preProcessRecordsAndExecuteCallCallbacks() {
        throw failure;
      }
    };
    session.begin(tx);
    attach(tx, outcome("local", events));
    session.newVertex("V");

    assertThat(assertThrows(RuntimeException.class, session::commit)).isSameAs(failure);
    assertThat(tx.getStatus()).isEqualTo(FrontendTransaction.TXSTATUS.ROLLED_BACK);
    assertThat(events).isEmpty();
  }

  private static TransactionMetricsListener outcome(String name, List<String> events) {
    return new TransactionMetricsListener() {
      @Override
      public void writeTransactionCommitted(TransactionDetails details, long start, long duration) {
        events.add(name + " success");
      }

      @Override
      public void writeTransactionFailed(TransactionDetails details, long start, long duration,
          Exception cause) {
        events.add(name + " failure");
      }
    };
  }

  private void assertDurableVertex() {
    session.begin();
    try (var rows = session.query("select from V where probe = 'kept'")) {
      assertThat(rows.hasNext()).isTrue();
      rows.next();
      assertThat(rows.hasNext()).isFalse();
    } finally {
      session.rollback();
    }
  }

  private static boolean isListenerDiagnostic(LogRecord record) {
    return record.getMessage().startsWith("Write-commit listener ");
  }

  private static void withDiagnosticHandler(Consumer<LogRecord> consume, Runnable body) {
    var logger = Logger.getLogger(FrontendTransactionImpl.class.getName());
    var prior = logger.getLevel();
    var handler = new Handler() {
      @Override
      public void publish(LogRecord record) {
        consume.accept(record);
      }

      @Override
      public void flush() {
      }

      @Override
      public void close() {
      }
    };
    logger.setLevel(Level.ALL);
    logger.addHandler(handler);
    try {
      body.run();
    } finally {
      logger.removeHandler(handler);
      logger.setLevel(prior);
    }
  }

  private static TransactionMonitoringSettings attach(
      FrontendTransactionImpl tx, TransactionMetricsListener... listeners) {
    var settings = new TransactionMonitoringSettings();
    for (var listener : listeners) {
      settings.addTransactionListener(listener);
    }
    tx.setMonitoringSettings(settings);
    return settings;
  }

  private static TransactionMetricsListener record(String name, List<Event> events) {
    return committed(details -> events.add(new Event(name, details.getTransactionTrackingId(),
        details.getExplicitTrackingId(), details.getDatabaseName())));
  }

  private static TransactionMetricsListener throwing(Throwable failure, List<String> events) {
    return new TransactionMetricsListener() {
      @Override
      public void writeTransactionCommitted(TransactionDetails details, long start, long duration) {
        events.add(failure.getClass().getSimpleName());
        if (failure instanceof Error error) {
          throw error;
        }
        throw (RuntimeException) failure;
      }

      @Override
      public void writeTransactionFailed(TransactionDetails details, long start, long duration,
          Exception cause) {
        events.add("wrong outcome");
      }
    };
  }

  private static TransactionMetricsListener
      committed(Consumer<TransactionMetricsListener.TransactionDetails> action) {
    return new TransactionMetricsListener() {
      @Override
      public void writeTransactionCommitted(TransactionDetails details, long start, long duration) {
        action.accept(details);
      }
    };
  }
}
