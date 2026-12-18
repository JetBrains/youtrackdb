package com.jetbrains.youtrackdb.internal.common.profiler.monitoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.jetbrains.youtrackdb.internal.SequentialTest;
import com.jetbrains.youtrackdb.internal.common.log.LogManager;
import com.jetbrains.youtrackdb.internal.common.profiler.Ticker;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.QueryMetricsListener.QueryDetails;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBTransaction;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__;
import org.junit.Test;
import org.junit.experimental.categories.Category;

public class YTDBQueryMetricsStepTickerTest {

  @Test
  public void closeReleasesBoundListenerEvenWhenItThrows() throws Exception {
    var bound = YTDBQueryMetricsStep.class.getDeclaredField("transactionListeners");
    var global = YTDBQueryMetricsStep.class.getDeclaredField("globalListeners");
    bound.setAccessible(true);
    global.setAccessible(true);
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
      var membership = (List<?>) bound.get(step);
      assertEquals(1, membership.size());
      assertSame(listener, membership.getFirst());
      step.close();
      assertNull(bound.get(step));
      assertNull(global.get(step));
      step.close();
      assertThat(calls[0]).isEqualTo(1);
    }
  }

  @Test
  public void emptySelectionOnFirstAdvanceOrReplayDoesNotReadTicker() throws Exception {
    var tx = mock(YTDBTransaction.class);
    var ticker = mock(Ticker.class);
    var settings = new TransactionMonitoringSettings();
    var calls = new int[1];
    settings.addQueryListener((details, start, duration) -> calls[0]++);
    when(tx.getQueryMonitoringMode()).thenReturn(QueryMonitoringMode.LIGHTWEIGHT);
    when(tx.monitoringSettings()).thenReturn(settings);
    var traversal = __.inject(7).asAdmin();
    var step = new YTDBQueryMetricsStep<Integer>(traversal, tx, null, ticker);
    traversal.addStep(step);

    when(tx.monitoringSettings()).thenReturn(TransactionMonitoringSettings.EMPTY);
    var forbidden = new AssertionError("Empty selection must not read the ticker");
    when(ticker.approximateCurrentTimeMillis()).thenThrow(forbidden);
    when(ticker.approximateNanoTime()).thenThrow(forbidden);
    assertThat(traversal.next()).isEqualTo(7);
    traversal.close();
    assertEquals(0, calls[0]);

    traversal.reset();
    traversal.addStart(traversal.getTraverserGenerator().generate(7, traversal.getStartStep(), 1));
    when(tx.monitoringSettings()).thenReturn(settings);
    doReturn(1L).when(ticker).approximateCurrentTimeMillis();
    doReturn(2L).when(ticker).approximateNanoTime();
    assertThat(traversal.hasNext()).isTrue();
    traversal.close();
    assertEquals(1, calls[0]);

    traversal.reset();
    traversal.addStart(traversal.getTraverserGenerator().generate(7, traversal.getStartStep(), 1));
    when(tx.monitoringSettings()).thenReturn(TransactionMonitoringSettings.EMPTY);
    doThrow(forbidden).when(ticker).approximateCurrentTimeMillis();
    doThrow(forbidden).when(ticker).approximateNanoTime();
    assertThat(traversal.hasNext()).isTrue();
    assertThat(traversal.next()).isEqualTo(7);
    traversal.close();
    assertEquals(1, calls[0]);
  }

  @Test
  public void containsEachListenerFailureAndLogsOnlyClassNamesEvenWhenLoggingThrows()
      throws Exception {
    var tx = mock(YTDBTransaction.class);
    var settings = new TransactionMonitoringSettings();
    var recipients = new ArrayList<QueryDetails>();
    var order = new ArrayList<Integer>();
    var failures = List.of(
        new IllegalStateException("g.V().has('privateField', 'privateValue')",
            new IllegalArgumentException("g.E().has('otherField', 'causeValue')")),
        new LinkageError("private linkage"),
        new AssertionError("private assertion"));
    var throwing = new ArrayList<QueryMetricsListener>();
    for (int i = 0; i < failures.size(); i++) {
      var index = i;
      QueryMetricsListener listener = (details, start, duration) -> {
        order.add(index);
        recipients.add(details);
        var failure = failures.get(index);
        if (failure instanceof Error error) {
          throw error;
        }
        throw (RuntimeException) failure;
      };
      throwing.add(listener);
      settings.addQueryListener(listener);
    }
    settings.addQueryListener((details, start, duration) -> {
      order.add(3);
      recipients.add(details);
    });
    when(tx.getQueryMonitoringMode()).thenReturn(QueryMonitoringMode.LIGHTWEIGHT);
    when(tx.monitoringSettings()).thenReturn(settings);
    var traversal = __.inject("private parameter").asAdmin();
    var step = new YTDBQueryMetricsStep<String>(traversal, tx, "private summary",
        mock(Ticker.class));
    traversal.addStep(step);
    assertThat(traversal.hasNext()).isTrue();

    var log = mock(LogManager.class);
    var template = "Query listener %s failed with %s";
    doThrow(new IllegalStateException("log backend failure")).when(log)
        .error(step, template, null, throwing.getFirst().getClass().getName(),
            failures.getFirst().getClass().getName());
    try (var manager = mockStatic(LogManager.class)) {
      manager.when(LogManager::instance).thenReturn(log);
      step.close();
      step.close();
    }

    assertEquals(List.of(0, 1, 2, 3), order);
    recipients.forEach(details -> assertSame(recipients.getFirst(), details));
    for (int i = 0; i < failures.size(); i++) {
      verify(log, times(1)).error(step, template, null, throwing.get(i).getClass().getName(),
          failures.get(i).getClass().getName());
    }
    verifyNoMoreInteractions(log);
  }

  @Test
  public void plainErrorFromLogCallDoesNotStopLaterListener() throws Exception {
    var fixture = failingListenerFixture();
    var log = failingLog(fixture, new Error("logger"));
    try (var manager = mockStatic(LogManager.class)) {
      manager.when(LogManager::instance).thenReturn(log);
      fixture.step().close();
      fixture.step().close();
    }
    assertEquals(List.of("later"), fixture.calls());
  }

  @Test
  @SuppressWarnings("removal") // ThreadDeath must still propagate while the JVM can throw it.
  public void virtualMachineErrorAndThreadDeathFromLogCallPropagate() throws Exception {
    for (var fatal : List.of(new InternalError("logger"), new ThreadDeath())) {
      var fixture = failingListenerFixture();
      var log = failingLog(fixture, fatal);
      try (var manager = mockStatic(LogManager.class)) {
        manager.when(LogManager::instance).thenReturn(log);
        assertSame(fatal, assertThrows(Error.class, fixture.step()::close));
        fixture.step().close();
      }
      assertThat(fixture.calls()).isEmpty();
    }
  }

  @Test
  @Category(SequentialTest.class)
  public void errorFromRealLogHandlerDoesNotStopLaterListener() throws Exception {
    var fixture = failingListenerFixture();
    var records = new ArrayList<LogRecord>();
    closeWithLogHandler(fixture, records, new Error("handler"));
    assertEquals(1, records.size());
    assertEquals(List.of("later"), fixture.calls());
  }

  @Test
  @Category(SequentialTest.class)
  public void realLogRecordContainsOnlyClassesAndNoListenerThrowable() throws Exception {
    var fixture = failingListenerFixture();
    var records = new ArrayList<LogRecord>();
    closeWithLogHandler(fixture, records, null);
    assertEquals(1, records.size());
    var record = records.getFirst();
    assertEquals("Query listener %s failed with %s".formatted(
        fixture.listener().getClass().getName(), fixture.failure().getClass().getName()),
        record.getMessage());
    assertThat(record.getParameters()).isNullOrEmpty();
    assertNull(record.getThrown());
    assertEquals(List.of("later"), fixture.calls());
  }

  private static void closeWithLogHandler(FailingListenerFixture fixture,
      List<LogRecord> records, Error loggingFailure) throws Exception {
    var logger = Logger.getLogger(YTDBQueryMetricsStep.class.getName());
    var previousLevel = logger.getLevel();
    var previousUseParentHandlers = logger.getUseParentHandlers();
    var handler = new Handler() {
      @Override
      public void publish(LogRecord record) {
        records.add(record);
        if (loggingFailure != null) {
          throw loggingFailure;
        }
      }

      @Override
      public void flush() {
      }

      @Override
      public void close() {
      }
    };
    handler.setLevel(Level.ALL);
    logger.addHandler(handler);
    try {
      logger.setLevel(Level.ALL);
      logger.setUseParentHandlers(false);
      fixture.step().close();
      fixture.step().close();
    } finally {
      logger.removeHandler(handler);
      logger.setLevel(previousLevel);
      logger.setUseParentHandlers(previousUseParentHandlers);
    }
  }

  private static LogManager failingLog(FailingListenerFixture fixture, Error loggingFailure) {
    var log = mock(LogManager.class);
    doThrow(loggingFailure).when(log)
        .error(fixture.step(), "Query listener %s failed with %s", null,
            fixture.listener().getClass().getName(), fixture.failure().getClass().getName());
    return log;
  }

  private record FailingListenerFixture(YTDBQueryMetricsStep<Integer> step,
      QueryMetricsListener listener, IllegalStateException failure, List<String> calls) {
  }

  private static FailingListenerFixture failingListenerFixture() {
    var tx = mock(YTDBTransaction.class);
    var settings = new TransactionMonitoringSettings();
    var calls = new ArrayList<String>();
    var failure = new IllegalStateException("g.V().has('privateField', 'privateValue')",
        new IllegalArgumentException("g.E().has('otherField', 'causeValue')"));
    QueryMetricsListener listener = (details, start, duration) -> {
      throw failure;
    };
    settings.addQueryListener(listener);
    settings.addQueryListener((details, start, duration) -> calls.add("later"));
    when(tx.getQueryMonitoringMode()).thenReturn(QueryMonitoringMode.LIGHTWEIGHT);
    when(tx.monitoringSettings()).thenReturn(settings);
    var traversal = __.inject(7).asAdmin();
    var step = new YTDBQueryMetricsStep<Integer>(traversal, tx, null, mock(Ticker.class));
    traversal.addStep(step);
    assertThat(traversal.hasNext()).isTrue();
    return new FailingListenerFixture(step, listener, failure, calls);
  }

  @Test
  public void uncontainedListenerErrorPropagatesAndCloseDoesNotRetry() throws Exception {
    var tx = mock(YTDBTransaction.class);
    var settings = new TransactionMonitoringSettings();
    var failure = new Error("uncontained listener error");
    settings.addQueryListener((details, start, duration) -> {
      throw failure;
    });
    settings.addQueryListener((details, start, duration) -> {
      throw new AssertionError("delivery must stop on an uncontained error");
    });
    when(tx.getQueryMonitoringMode()).thenReturn(QueryMonitoringMode.LIGHTWEIGHT);
    when(tx.monitoringSettings()).thenReturn(settings);
    var traversal = __.inject(7).asAdmin();
    var step = new YTDBQueryMetricsStep<Integer>(traversal, tx, null, mock(Ticker.class));
    traversal.addStep(step);
    assertThat(traversal.hasNext()).isTrue();
    assertSame(failure, assertThrows(Error.class, step::close));
    step.close();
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
