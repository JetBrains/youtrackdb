package com.jetbrains.youtrackdb.internal.common.profiler.monitoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.jetbrains.youtrackdb.internal.common.profiler.Ticker;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBTransaction;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__;
import org.junit.Test;

public class YTDBQueryMetricsStepTickerTest {

  @Test
  public void closeReleasesBoundListenerEvenWhenItThrows() throws Exception {
    var bound = YTDBQueryMetricsStep.class.getDeclaredField("listener");
    bound.setAccessible(true);
    for (var throwsOnClose : new boolean[] {false, true}) {
      var tx = mock(YTDBTransaction.class);
      var settings = new TransactionMonitoringSettings();
      var calls = new int[1];
      QueryMetricsListener listener = (details, start, duration) -> {
        calls[0]++;
        if (throwsOnClose) {
          throw new IllegalStateException("listener failure");
        }
      };
      settings.addQueryListener(listener);
      when(tx.monitoringSettings()).thenReturn(settings);
      when(tx.getQueryMonitoringMode()).thenReturn(QueryMonitoringMode.LIGHTWEIGHT);
      var traversal = __.inject(7).asAdmin();
      var step = new YTDBQueryMetricsStep<Integer>(traversal, tx, null, mock(Ticker.class));
      traversal.addStep(step);

      assertThat(traversal.hasNext()).isTrue();
      assertSame(listener, bound.get(step));
      step.close();
      assertNull(bound.get(step));
      step.close();
      assertThat(calls[0]).isEqualTo(1);
    }
  }

  /** A lightweight query reports the injected ticker millis and exact ticker nano delta. */
  @Test
  public void lightweightQueryReportsOnlyInjectedTickerTimes() throws Exception {
    var tx = mock(YTDBTransaction.class);
    var ticker = mock(Ticker.class);
    var result = new long[2];
    var calls = new int[1];
    when(tx.getQueryMonitoringMode()).thenReturn(QueryMonitoringMode.LIGHTWEIGHT);
    var settings = new TransactionMonitoringSettings();
    when(tx.monitoringSettings()).thenReturn(settings);
    settings.addQueryListener((details, started, duration) -> {
      calls[0]++;
      result[0] = started;
      result[1] = duration;
    });
    when(ticker.approximateCurrentTimeMillis()).thenReturn(42L);
    when(ticker.approximateNanoTime()).thenReturn(1_000L, 5_000L);

    var traversal = __.inject(7).asAdmin();
    var step = new YTDBQueryMetricsStep<Integer>(traversal, tx, null, ticker);
    traversal.addStep(step);
    assertThat(traversal.hasNext()).isTrue();
    step.close();

    assertThat(calls[0]).isEqualTo(1);
    assertThat(result[0]).as("start must come from the injected ticker").isEqualTo(42L);
    assertThat(result[1]).as("duration must use the injected nano delta").isEqualTo(4_000L);
  }
}
