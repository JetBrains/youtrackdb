package com.jetbrains.youtrackdb.internal.core.db;

import static org.assertj.core.api.Assertions.assertThat;

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.api.exception.RecordDuplicatedException;
import com.jetbrains.youtrackdb.internal.DbTestBase;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.TransactionMetricsListener;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.TransactionMonitoringSettings;
import com.jetbrains.youtrackdb.internal.core.config.YouTrackDBConfig;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraphImplAbstract;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBTransaction;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass;
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransactionImpl;
import com.jetbrains.youtrackdb.internal.core.tx.Transaction;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.apache.commons.configuration2.BaseConfiguration;
import org.junit.Test;

public class PooledCommitCallbackGuardTest extends DbTestBase {

  @Test
  public void ownerThreadPoolShutdownRefusesSessionTeardownWithoutChangingCommitResult()
      throws Exception {
    var scenario = 0;
    for (var throughAlias : List.of(false, true)) {
      for (var failed : List.of(false, true)) {
        runPoolShutdownScenario(scenario++, throughAlias, failed);
      }
    }
  }

  @Test
  public void rollbackReportsPoolShutdownDuringSessionReturn() {
    var graph = (YTDBGraphImplAbstract) pool.asGraph();
    var tx = (YTDBTransaction) graph.tx();
    tx.open();
    tx.getDatabaseSession().registerListener(new SessionListener() {
      @Override
      public void onClose(DatabaseSessionEmbedded closing) {
        pool.close();
      }
    });

    var failure = captureCommit(tx::rollback);
    assertThat(failure)
        .isInstanceOf(com.jetbrains.youtrackdb.internal.core.exception.DatabaseException.class);
    assertThat(failure.getMessage()).startsWith("The pool is closed");
  }

  @Test
  public void listenerCommitReturnsBorrowedSessionToAnOpenOneSlotPool() {
    var configuration = new BaseConfiguration();
    configuration.setProperty(GlobalConfiguration.DB_POOL_MIN.getKey(), 0);
    configuration.setProperty(GlobalConfiguration.DB_POOL_MAX.getKey(), 1);
    configuration.setProperty(GlobalConfiguration.DB_POOL_ACQUIRE_TIMEOUT.getKey(), 500);
    var config = YouTrackDBConfig.builder().fromApacheConfiguration(configuration).build();
    try (var one = new SessionPoolImpl(youTrackDB, databaseName, adminUser, adminPassword,
        (YouTrackDBConfigImpl) config)) {
      var calls = new ArrayList<String>();
      var borrowed = one.acquire();
      try (borrowed) {
        var settings = new TransactionMonitoringSettings();
        settings.addTransactionListener(successListener(() -> calls.add("commit")));
        borrowed.begin().setMonitoringSettings(settings);
        borrowed.newVertex("V");
        borrowed.commit();
      }
      assertThat(calls).containsExactly("commit");
      try (var again = one.acquire()) {
        assertThat(again).isSameAs(borrowed);
        again.begin();
        again.newVertex("V");
        again.commit();
      }
    }
  }

  @Test
  public void poolShutdownWithoutAListenerReleasesOneStorageSession() {
    var configuration = new BaseConfiguration();
    configuration.setProperty(GlobalConfiguration.DB_POOL_MIN.getKey(), 0);
    configuration.setProperty(GlobalConfiguration.DB_POOL_MAX.getKey(), 1);
    var config = YouTrackDBConfig.builder().fromApacheConfiguration(configuration).build();
    try (var one = new SessionPoolImpl(youTrackDB, databaseName, adminUser, adminPassword,
        (YouTrackDBConfigImpl) config)) {
      var borrowed = one.acquire();
      borrowed.begin();
      borrowed.newVertex("V");
      borrowed.commit();
      var storage = borrowed.getStorage();
      var before = storage.getSessionsCount();
      one.close();
      assertThat(borrowed.isClosed()).isTrue();
      borrowed.close();
      assertThat(storage.getSessionsCount()).isEqualTo(before - 1);
    }
  }

  private void runPoolShutdownScenario(int scenario, boolean throughAlias, boolean failed)
      throws Exception {
    var className = "PoolGuard" + scenario;
    var schema = session.getMetadata().getSchema().createClass(className, 1);
    var keyProperty = schema.createProperty("key", PropertyType.STRING);
    if (failed) {
      keyProperty.createIndex(SchemaClass.INDEX_TYPE.UNIQUE);
      session.begin();
      session.newInstance(className).setProperty("key", "existing");
      session.commit();
    }

    var configuration = new BaseConfiguration();
    configuration.setProperty(GlobalConfiguration.DB_POOL_MIN.getKey(), 0);
    configuration.setProperty(GlobalConfiguration.DB_POOL_MAX.getKey(), 1);
    var poolConfig = YouTrackDBConfig.builder().fromApacheConfiguration(configuration).build();
    var localPool = new SessionPoolImpl(youTrackDB, databaseName, adminUser, adminPassword,
        (YouTrackDBConfigImpl) poolConfig);
    var graph = (YTDBGraphImplAbstract) localPool.asGraph();
    var alias = (YTDBGraphImplAbstract) localPool.asGraph();
    DatabaseSessionEmbedded pooledSession = null;
    var events = new ArrayList<String>();
    try {
      FrontendTransactionImpl frontend;
      YTDBTransaction graphTx = null;
      if (throughAlias) {
        graphTx = (YTDBTransaction) graph.tx();
        graphTx.open();
        pooledSession = graphTx.getDatabaseSession();
        frontend = pooledSession.getActiveTransaction();
      } else {
        pooledSession = localPool.acquire();
        frontend = pooledSession.begin();
      }

      var callbackSession = pooledSession;
      var closeRefusals = new ArrayList<RuntimeException>();
      var reuseFailures = new ArrayList<Throwable>();
      pooledSession.getMetadata().getSchema().createClass("PoolGuardMutex" + scenario, 1);
      var mutex = pooledSession.getSharedContext().getMetadataWriteMutex();
      assertThat(mutex.isEngagedBy(pooledSession)).isTrue();
      pooledSession.registerListener(new SessionListener() {
        @Override
        public void onAfterTxCommit(Transaction transaction,
            java.util.Map<com.jetbrains.youtrackdb.internal.core.db.record.record.RID,
                com.jetbrains.youtrackdb.internal.core.db.record.record.RID> updatedRids) {
          events.add("after commit " + updatedRids.size());
        }

        @Override
        public void onAfterTxRollback(Transaction transaction) {
          events.add("rollback");
        }
      });

      var shutdown = outcomeListener(ignored -> {
        reuseFailures.add(captureCommit(callbackSession::reuse));
        closeRefusals.add(captureClose(callbackSession));
        if (throughAlias) {
          alias.close();
        } else {
          localPool.close();
        }
        events.add("shutdown returned");
      });
      var later = outcomeListener(ignored -> events.add("later"));
      if (throughAlias) {
        graphTx.withTransactionListener(shutdown).withTransactionListener(later);
      } else {
        var settings = new TransactionMonitoringSettings();
        settings.addTransactionListener(shutdown);
        settings.addTransactionListener(later);
        frontend.setMonitoringSettings(settings);
      }

      pooledSession.newInstance(className).setProperty("key", failed ? "existing" : "stored");
      var storage = pooledSession.getStorage();
      var beforeClose = storage.getSessionsCount();
      var commitFailure = captureCommit(throughAlias ? graphTx::commit : pooledSession::commit);
      if (failed) {
        assertThat(commitFailure).isExactlyInstanceOf(RecordDuplicatedException.class);
        assertThat(events).containsExactly("rollback", "shutdown returned", "later");
      } else {
        assertThat(commitFailure).isNull();
        assertThat(events).containsExactly("shutdown returned", "later", "after commit 2");
      }
      assertThat(reuseFailures).hasSize(1);
      assertThat(reuseFailures.getFirst()).isExactlyInstanceOf(IllegalStateException.class)
          .hasMessage("Cannot use the committing session from a write-commit outcome listener");
      assertThat(closeRefusals).hasSize(1);
      assertThat(closeRefusals.getFirst()).isExactlyInstanceOf(IllegalStateException.class);
      assertThat(closeRefusals.getFirst().getMessage())
          .isEqualTo("Cannot use the committing session from a write-commit outcome listener");
      assertThat(mutex.isEngagedBy(pooledSession)).isFalse();
      if (throughAlias) {
        assertThat(pooledSession.isClosed()).isTrue();
        assertThat(captureClose(pooledSession)).isNull();
      } else {
        assertThat(pooledSession.isClosed()).isFalse();
        assertThat(captureClose(pooledSession)).isNull();
        assertThat(pooledSession.isClosed()).isTrue();
        pooledSession.close();
      }
      assertThat(storage.getSessionsCount()).isEqualTo(beforeClose - 1);
      assertDurableValue(className, failed ? List.of("existing") : List.of("stored"));
      verifySchemaWriterCanProceed("PoolGuardAfter" + scenario);
    } finally {
      if (pooledSession != null && !pooledSession.isClosed()) {
        try {
          pooledSession.close();
        } catch (RuntimeException ignored) {
          // Pool shutdown intentionally refuses a later return after the session is closed.
        }
      }
      localPool.close();
    }
  }

  @Test
  public void foreignThreadPoolShutdownDuringListenerStillDefersToTheCommitOwner()
      throws Exception {
    var configuration = new BaseConfiguration();
    configuration.setProperty(GlobalConfiguration.DB_POOL_MIN.getKey(), 0);
    configuration.setProperty(GlobalConfiguration.DB_POOL_MAX.getKey(), 1);
    var poolConfig = YouTrackDBConfig.builder().fromApacheConfiguration(configuration).build();
    var localPool = new SessionPoolImpl(youTrackDB, databaseName, adminUser, adminPassword,
        (YouTrackDBConfigImpl) poolConfig);
    var sessionRef = new AtomicReference<DatabaseSessionEmbedded>();
    var mutexRef = new AtomicReference<MetadataWriteMutex>();
    var enteredListener = new CountDownLatch(1);
    var releaseListener = new CountDownLatch(1);
    var events = new java.util.concurrent.CopyOnWriteArrayList<String>();
    var listenerFailures = new java.util.concurrent.CopyOnWriteArrayList<Throwable>();
    var commit = new FutureTask<Throwable>(() -> {
      var borrowed = localPool.acquire();
      sessionRef.set(borrowed);
      var frontend = borrowed.begin();
      borrowed.getMetadata().getSchema().createClass("ForeignPoolCallbackLock", 1)
          .createProperty("key", PropertyType.STRING);
      mutexRef.set(borrowed.getSharedContext().getMetadataWriteMutex());
      var settings = new TransactionMonitoringSettings();
      settings.addTransactionListener(successListener(() -> {
        events.add("callback entered");
        enteredListener.countDown();
        try {
          if (!releaseListener.await(20, TimeUnit.SECONDS)) {
            listenerFailures.add(new IllegalStateException("listener release timed out"));
          }
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          listenerFailures.add(interrupted);
        }
      }));
      settings.addTransactionListener(successListener(() -> events.add("later")));
      frontend.setMonitoringSettings(settings);
      borrowed.newInstance("ForeignPoolCallbackLock").setProperty("key", "stored");
      borrowed.commit();
      return null;
    });
    var owner = new Thread(commit, "foreign-pool-commit-owner");
    owner.start();
    try {
      assertThat(enteredListener.await(10, TimeUnit.SECONDS)).isTrue();
      var borrowed = sessionRef.get();
      var mutex = mutexRef.get();
      assertThat(borrowed.getStatus()).isEqualTo(DatabaseSessionEmbedded.STATUS.OPEN);
      assertThat(mutex.isEngagedBy(borrowed)).isTrue();

      localPool.close();
      assertThat(localPool.isClosed()).isTrue();
      assertThat(borrowed.getStatus()).isEqualTo(DatabaseSessionEmbedded.STATUS.OPEN);
      assertThat(mutex.isEngagedBy(borrowed)).isTrue();
    } finally {
      releaseListener.countDown();
      owner.join(10000);
      assertThat(owner.isAlive()).isFalse();
    }

    assertThat(commit.get(1, TimeUnit.SECONDS)).isNull();
    assertThat(listenerFailures).isEmpty();
    assertThat(events).containsExactly("callback entered", "later");
    var borrowed = sessionRef.get();
    assertThat(borrowed.isClosed()).isTrue();
    assertThat(mutexRef.get().isEngagedBy(borrowed)).isFalse();
    assertDurableValue("ForeignPoolCallbackLock", List.of("stored"));
    verifySchemaWriterCanProceed("ForeignPoolCallbackAfter");
  }

  private static TransactionMetricsListener successListener(Runnable callback) {
    return new TransactionMetricsListener() {
      @Override
      public void writeTransactionCommitted(TransactionDetails details, long start, long duration) {
        callback.run();
      }
    };
  }

  private static TransactionMetricsListener outcomeListener(Consumer<Exception> callback) {
    return new TransactionMetricsListener() {
      @Override
      public void writeTransactionCommitted(TransactionDetails details, long start, long duration) {
        callback.accept(null);
      }

      @Override
      public void writeTransactionFailed(TransactionDetails details, long start, long duration,
          Exception cause) {
        callback.accept(cause);
      }
    };
  }

  private static Throwable captureCommit(Runnable commit) {
    try {
      commit.run();
      return null;
    } catch (RuntimeException | Error failure) {
      return failure;
    }
  }

  private static RuntimeException captureClose(DatabaseSessionEmbedded pooledSession) {
    try {
      pooledSession.close();
      return null;
    } catch (RuntimeException failure) {
      return failure;
    }
  }

  private void assertDurableValue(String className, List<String> expected) {
    session.beginReadOnly();
    try (var rows = session.query("select key from " + className)) {
      assertThat(rows.stream().map(row -> (String) row.getProperty("key")))
          .containsExactlyInAnyOrderElementsOf(expected);
    } finally {
      session.rollback();
    }
  }

  private void verifySchemaWriterCanProceed(String className) throws Exception {
    var task = new FutureTask<>(() -> {
      try (var other = openDatabase()) {
        other.begin();
        other.getMetadata().getSchema().createClass(className, 1);
        other.commit();
        return true;
      }
    });
    var worker = new Thread(task, "pool-shutdown-schema-probe");
    worker.start();
    try {
      assertThat(task.get(10, TimeUnit.SECONDS)).isTrue();
    } finally {
      worker.interrupt();
      worker.join(5000);
      assertThat(worker.isAlive()).isFalse();
    }
  }
}
