package com.jetbrains.youtrackdb.internal.core.tx;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.jetbrains.youtrackdb.api.exception.RecordDuplicatedException;
import com.jetbrains.youtrackdb.internal.DbTestBase;
import com.jetbrains.youtrackdb.internal.common.profiler.Ticker;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.TransactionMetricsListener;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.TransactionMonitoringSettings;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.SessionListener;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.After;
import org.junit.Test;

public class FrontendTransactionImplTickerTest extends DbTestBase {

  @After
  public void rollbackIfLeftOpen() {
    if (session != null && !session.isClosed() && session.getTransactionInternal().isActive()) {
      session.rollback();
    }
  }

  /** Success timing includes storage work, but not delivery or session after-commit work. */
  @Test
  public void lightweightCommitReportsOnlyInjectedTickerTimes() {
    var ticker = mock(Ticker.class);
    when(ticker.approximateCurrentTimeMillis()).thenReturn(42L);
    var virtualTime = new AtomicLong(1_000L);
    when(ticker.approximateNanoTime()).thenAnswer(invocation -> virtualTime.get());
    session.registerListener(new SessionListener() {
      @Override
      public void onAfterTxCommit(Transaction transaction, Map<RID, RID> updatedRids) {
        virtualTime.addAndGet(1_000_000L);
      }
    });
    var values = new long[2];
    var calls = new int[1];
    var listener = new TransactionMetricsListener() {
      @Override
      public void writeTransactionCommitted(
          TransactionDetails details, long commitAtMillis, long commitTimeNanos) {
        calls[0]++;
        values[0] = commitAtMillis;
        values[1] = commitTimeNanos;
        virtualTime.addAndGet(1_000_000L);
      }
    };

    var tx = new ControlledTickerTransaction(session, ticker) {
      private boolean advancedDuringCommit;

      @Override
      public AtomicOperation getAtomicOperation() {
        // Storage reads the atomic operation while applying this real write.
        if (getStatus() == TXSTATUS.COMMITTING && !advancedDuringCommit) {
          virtualTime.addAndGet(4_000L);
          advancedDuringCommit = true;
        }
        return super.getAtomicOperation();
      }
    };
    session.begin(tx);
    var settings = new TransactionMonitoringSettings();
    settings.setExplicitTrackingId("controlled-tx");
    settings.addTransactionListener(listener);
    var laterDuration = new long[1];
    settings.addTransactionListener(new TransactionMetricsListener() {
      @Override
      public void writeTransactionCommitted(
          TransactionDetails details, long commitAtMillis, long commitTimeNanos) {
        laterDuration[0] = commitTimeNanos;
      }
    });
    tx.setMonitoringSettings(settings);
    var vertex = session.newVertex("V");
    vertex.setProperty("name", "controlled");
    session.commit();

    assertThat(calls[0]).isEqualTo(1);
    assertThat(values[0]).as("commit start must come from the injected ticker").isEqualTo(42L);
    assertThat(values[1]).as("commit duration includes the real storage work")
        .isEqualTo(4_000L);
    assertThat(laterDuration[0]).isEqualTo(4_000L);
    assertThat(virtualTime.get()).isEqualTo(2_005_000L);
  }

  @Test
  public void failedCommitDurationIncludesRollbackButExcludesListenerTime() {
    var type = session.getMetadata().getSchema().createClass("TimedFailure", 1);
    type.createProperty("key", PropertyType.STRING).createIndex(SchemaClass.INDEX_TYPE.UNIQUE);
    session.begin();
    session.newInstance("TimedFailure").setProperty("key", "duplicate");
    session.commit();

    var ticker = mock(Ticker.class);
    var clock = new AtomicLong(1_000L);
    when(ticker.approximateNanoTime()).thenAnswer(invocation -> clock.get());
    session.registerListener(new SessionListener() {
      @Override
      public void onAfterTxRollback(Transaction transaction) {
        clock.addAndGet(4_000L);
      }
    });
    var tx = new ControlledTickerTransaction(session, ticker);
    session.begin(tx);
    var durations = new ArrayList<Long>();
    var settings = new TransactionMonitoringSettings();
    for (int i = 0; i < 2; i++) {
      settings.addTransactionListener(new TransactionMetricsListener() {
        @Override
        public void writeTransactionFailed(
            TransactionDetails details, long commitAtMillis, long commitTimeNanos,
            Exception cause) {
          durations.add(commitTimeNanos);
          clock.addAndGet(1_000_000L);
        }
      });
    }
    tx.setMonitoringSettings(settings);
    session.newInstance("TimedFailure").setProperty("key", "duplicate");

    assertThrows(RecordDuplicatedException.class, session::commit);

    assertThat(durations).containsExactly(4_000L, 4_000L);
    assertThat(clock.get()).isEqualTo(2_005_000L);
  }

  private static class ControlledTickerTransaction extends FrontendTransactionImpl {

    private final Ticker controlledTicker;

    ControlledTickerTransaction(DatabaseSessionEmbedded session, Ticker ticker) {
      super(session);
      this.controlledTicker = ticker;
    }

    @Override
    Ticker ticker() {
      return controlledTicker;
    }
  }
}
