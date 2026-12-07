package com.jetbrains.youtrackdb.benchmarks.manual;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.jetbrains.youtrackdb.benchmarks.manual.IndexCursorRefillBenchmark.Fixture;
import com.jetbrains.youtrackdb.benchmarks.manual.IndexCursorRefillBenchmark.Reader;
import com.jetbrains.youtrackdb.benchmarks.manual.IndexCursorRefillBenchmark.WriterSample;
import com.jetbrains.youtrackdb.internal.common.util.RawPair;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.storage.cache.RefillOutcomeCounters;
import com.jetbrains.youtrackdb.internal.core.storage.cache.RefillOutcomeCounters.Outcome;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.Test;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.infra.BenchmarkParams;
import org.openjdk.jmh.infra.Control;
import org.openjdk.jmh.infra.IterationParams;
import org.openjdk.jmh.runner.FailureAssistException;
import org.openjdk.jmh.runner.IterationType;
import org.openjdk.jmh.runner.WorkloadParams;
import org.openjdk.jmh.runner.options.TimeValue;

public class IndexCursorRefillBenchmarkTest {

  private static final long HANG_GUARD_MINUTES = 2;

  @Test
  public void rejectsWrongForkBatchBeforeOpeningDatabase() throws Exception {
    IndexCursorRefillBenchmark.verifyBatch(10);
    var state = new Fixture();
    state.expectedBatch = 64;
    var failure = assertThrows(IllegalStateException.class, () -> state.setup(params()));
    assertTrue(failure.getMessage().contains("Expected B-tree refill batch 64 but got 10"));
    assertThrows("Other JMH workers must not try to read an unopened database",
        FailureAssistException.class, () -> new Reader().setup(state));
  }

  @Test
  public void seededWorkloadsConsumeTheExpectedIndexEntries() throws Exception {
    var benchmark = new IndexCursorRefillBenchmark();
    var control = new Control();
    var state = new ObservedFixture();
    state.expectedBatch = 10;
    state.setup(params());
    assertNotNull("Iteration setup did not open a database", state.storage);
    var reader = new Reader();
    reader.setup(state);
    try (AutoCloseable teardown = () -> reader.tearDown(state, iteration(IterationType.WARMUP))) {
      var op = reader.snapshot(state, control);
      try (var rows = state.storage.getIndexValues(state.multiId, 0, op)) {
        long fanOut = rows.count();
        assertTrue("The multi-value key needs at least 64 entries but has " + fanOut, fanOut >= 64);
        assertEquals(IndexCursorRefillBenchmark.FAN_OUT, fanOut);
      } finally {
        op.deactivate();
      }
      var first = benchmark.firstMultiValue(state, reader, control);
      assertNotNull(first);
      assertEquals("The timed lookup must consume one RID from the multi-value cursor",
          List.of(first), state.values);

      assertEquals(51, benchmark.left51(state, reader, control));
      assertEquals("Left scan must consume keys 0 through 50 in order",
          IntStream.range(0, 51).boxed().toList(), state.keys);
      assertEquals(Access.ASCENDING, state.access);
      state.keys.clear();

      int size = IndexCursorRefillBenchmark.SIZE;
      assertEquals(size, benchmark.longScan(state, reader, control));
      assertEquals("Long scan must consume exactly the seeded range",
          IntStream.range(0, size).boxed().toList(), state.keys);
      assertEquals(Access.BOUNDED, state.access);
      state.keys.clear();

      assertEquals(51, benchmark.rightReplayControl(state, reader, control));
      assertEquals("Replay control must consume the rightmost keys in reverse order",
          IntStream.range(0, 51).map(i -> size - 1 - i).boxed().toList(), state.keys);
      assertEquals(Access.DESCENDING, state.access);
      assertThrows(IllegalStateException.class,
          () -> IndexCursorRefillBenchmark.requireCount(Stream.empty(), 51));
    }
    assertFalse(Files.exists(state.directory));
  }

  @Test
  public void teardownReportsTheExactSumOfBothReadersOnlyForMeasurement() throws Exception {
    assertEquals("JMH must seed once per iteration, not once per reader",
        Scope.Benchmark, Fixture.class.getAnnotation(State.class).value());
    var state = new Fixture();
    state.expectedBatch = 10;
    try (var reports = new Reports()) {
      runReaders(state, IterationType.WARMUP, List.of(Outcome.FALLBACK_PAGE_READ_LIMIT),
          List.of(Outcome.SUCCESS));
      assertEquals("Warmup must not print a report", List.of(), reports.lines());

      var totals = runReaders(state, IterationType.MEASUREMENT,
          List.of(Outcome.SUCCESS, Outcome.FALLBACK_VALIDATION),
          List.of(Outcome.SUCCESS, Outcome.SUCCESS, Outcome.LOCKED_FILE_NOT_READY));
      var expected = expectedReport(2, totals);
      assertEquals("Measurement must print one report with both readers and their exact deltas",
          List.of(expected), reports.lines());
    }
  }

  @Test
  public void firstInvocationWithBothFlagsSetReportsNoOutcomes() throws Exception {
    var state = new Fixture();
    state.expectedBatch = 10;
    state.setup(params());
    var control = new Control();
    control.startMeasurement = true;
    control.stopMeasurement = true;
    var reader = new Reader();
    reader.setup(state);
    try (var reports = new Reports()) {
      try (AutoCloseable teardown = () -> reader.tearDown(state,
          iteration(IterationType.MEASUREMENT))) {
        assertEquals(51, new IndexCursorRefillBenchmark().left51(state, reader, control));
        RefillOutcomeCounters.record(Outcome.SUCCESS);
      }
      assertEquals(List.of(expectedReport(1, Map.of())), reports.lines());
    }
    assertFalse(Files.exists(state.directory));
  }

  private static String expectedReport(int readers, Map<Outcome, Long> totals) {
    var expected = new StringBuilder("writer commits/s=0.000 | readers=")
        .append(readers).append(" | reader refills:");
    for (var outcome : Outcome.values()) {
      expected.append(' ').append(outcome).append('=').append(totals.getOrDefault(outcome, 0L));
    }
    return expected.toString();
  }

  private static Map<Outcome, Long> runReaders(Fixture state, IterationType type,
      List<Outcome> firstOutcomes, List<Outcome> secondOutcomes) throws Exception {
    state.setup(params(2));
    var seededDirectory = state.directory;
    var benchmark = new IndexCursorRefillBenchmark();
    var control = new Control();
    var barrier = new CyclicBarrier(2);
    var params = iteration(type);
    // The fixture owner is not a reader. Its counts must not appear in the report.
    RefillOutcomeCounters.record(Outcome.FALLBACK_LOCAL_CHANGES);
    var totals = new EnumMap<Outcome, Long>(Outcome.class);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var first = pool.submit(
          () -> runReader(state, benchmark, control, barrier, params, firstOutcomes, true));
      var second = pool.submit(
          () -> runReader(state, benchmark, control, barrier, params, secondOutcomes, false));
      totals.putAll(first.get());
      second.get().forEach((outcome, count) -> totals.merge(outcome, count, Long::sum));
    }
    assertEquals("Readers must share the one seeded database", seededDirectory, state.directory);
    assertFalse(Files.exists(seededDirectory));
    return totals;
  }

  private static Map<Outcome, Long> runReader(Fixture state, IndexCursorRefillBenchmark benchmark,
      Control control, CyclicBarrier barrier, IterationParams params, List<Outcome> outcomes,
      boolean first) throws Exception {
    RefillOutcomeCounters.record(Outcome.SUCCESS);
    var reader = new Reader();
    reader.setup(state);
    try (AutoCloseable teardown = () -> reader.tearDown(state, params)) {
      assertEquals(51, benchmark.left51(state, reader, control));
      RefillOutcomeCounters.record(Outcome.FALLBACK_PAGE_READ_LIMIT);
      barrier.await(HANG_GUARD_MINUTES, TimeUnit.MINUTES);
      if (first) {
        control.startMeasurement = true;
      }
      barrier.await(HANG_GUARD_MINUTES, TimeUnit.MINUTES);
      // Sample only this scan on its reader thread, apart from the injected outcomes.
      var expected = snapshotRefillCounts();
      assertEquals(51, benchmark.left51(state, reader, control));
      expected.replaceAll((outcome, baseline) -> RefillOutcomeCounters.count(outcome) - baseline);
      for (var outcome : outcomes) {
        RefillOutcomeCounters.record(outcome);
        expected.merge(outcome, 1L, Long::sum);
      }
      barrier.await(HANG_GUARD_MINUTES, TimeUnit.MINUTES);
      if (first) {
        control.stopMeasurement = true;
      }
      barrier.await(HANG_GUARD_MINUTES, TimeUnit.MINUTES);
      if (first) {
        assertEquals(51, benchmark.left51(state, reader, control));
        RefillOutcomeCounters.record(Outcome.FALLBACK_LOCAL_CHANGES);
        assertEquals(51, benchmark.left51(state, reader, control));
        RefillOutcomeCounters.record(Outcome.SUCCESS);
      }
      // The second reader samples in teardown without a call after stop.
      return expected;
    }
  }

  private static Map<Outcome, Long> snapshotRefillCounts() {
    var counts = new EnumMap<Outcome, Long>(Outcome.class);
    for (var outcome : Outcome.values()) {
      counts.put(outcome, RefillOutcomeCounters.count(outcome));
    }
    return counts;
  }

  @Test
  public void rightEndWriterReportsRateFromTheCompletedSample() throws Exception {
    var benchmark = new IndexCursorRefillBenchmark();
    var control = new Control();
    var state = new Fixture();
    state.expectedBatch = 10;
    state.writers = true;
    state.setup(params());
    var reader = new Reader();
    reader.setup(state);
    try (var reports = new Reports()) {
      WriterSample sample;
      // Resource cleanup stops the writer even if an assertion fails. It preserves that failure.
      try (AutoCloseable teardown = () -> {
        control.stopMeasurement = true;
        reader.tearDown(state, iteration(IterationType.MEASUREMENT));
      }) {
        assertEquals(51, benchmark.rightReplayControl(state, reader, control));
        assertTrue("Writer must wait for a reader to observe the start flag",
            state.writerAwaitingStart());
        control.startMeasurement = true;
        assertEquals(51, benchmark.rightReplayControl(state, reader, control));
        assertFalse("Observing the start flag must release the writer",
            state.writerAwaitingStart());
        long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(HANG_GUARD_MINUTES);
        // Wait for the second appended key so the first commit is already counted.
        while (!secondAppendIsVisible(state, reader, control)) {
          assertTrue("No committed right-end append", System.nanoTime() < deadline);
          assertEquals(51, benchmark.rightReplayControl(state, reader, control));
        }
        control.stopMeasurement = true;
        sample = state.stopWriter();
      }
      assertTrue("Expected at least one counted commit", sample.commits() > 0);
      assertTrue("Expected positive writer sample duration", sample.elapsedNanos() > 0);
      double expectedRate = sample.commits() * 1e9 / sample.elapsedNanos();
      var lines = reports.lines();
      assertEquals(1, lines.size());
      String rate = lines.getFirst().split(" \\| ", 2)[0];
      assertEquals("Writer rate must use the elapsed time saved with the count",
          String.format(Locale.ROOT, "writer commits/s=%.3f", expectedRate), rate);
      assertFalse("Writer rate must be positive", rate.equals("writer commits/s=0.000"));
    }
    assertFalse(Files.exists(state.directory));
  }

  @Test
  public void reportsFailureWhenWriterArmHasNoMeasuredCommits() throws Exception {
    var state = new Fixture();
    state.expectedBatch = 10;
    state.writers = true;
    state.setup(params());
    var reader = new Reader();
    reader.setup(state);
    var failure = assertThrows(IllegalStateException.class,
        () -> reader.tearDown(state, iteration(IterationType.MEASUREMENT)));
    assertTrue(failure.getMessage().contains("No writer commits"));
    assertFalse(Files.exists(state.directory));
  }

  private static BenchmarkParams params() {
    return params(1);
  }

  private static BenchmarkParams params(int threads) {
    return new BenchmarkParams(IndexCursorRefillBenchmark.class.getName(), "", true,
        threads, new int[] {1}, List.of(), 1, 0, iteration(IterationType.WARMUP),
        iteration(IterationType.MEASUREMENT), Mode.AverageTime, new WorkloadParams(),
        TimeUnit.MICROSECONDS, 1, "", List.of(), "", "", "", "", TimeValue.minutes(5));
  }

  private static IterationParams iteration(IterationType type) {
    return new IterationParams(type, 1, TimeValue.seconds(1), 1);
  }

  private static boolean secondAppendIsVisible(Fixture state, Reader reader, Control control)
      throws Exception {
    var op = reader.snapshot(state, control);
    try (var rows = state.storage.getIndexDescStream(state.uniqueId, null, op)) {
      return (int) rows.findFirst().orElseThrow().first() >= IndexCursorRefillBenchmark.SIZE + 1;
    } finally {
      op.deactivate();
    }
  }

  private enum Access {
    ASCENDING, BOUNDED, DESCENDING
  }

  private static final class ObservedFixture extends Fixture {

    final List<RID> values = new ArrayList<>();
    final List<Integer> keys = new ArrayList<>();
    Access access;

    @Override
    Stream<RID> indexValues(int indexId, int key, AtomicOperation op) throws Exception {
      assertEquals("First result must come from the multi-value index", multiId, indexId);
      assertEquals("First result must come from the seeded multi-value key", 0, key);
      return super.indexValues(indexId, key, op).peek(values::add);
    }

    @Override
    Stream<RawPair<Object, RID>> ascendingEntries(int indexId, AtomicOperation op)
        throws Exception {
      assertEquals(uniqueId, indexId);
      access = Access.ASCENDING;
      return observe(super.ascendingEntries(indexId, op));
    }

    @Override
    Stream<RawPair<Object, RID>> boundedEntries(int indexId, int from, int to, AtomicOperation op)
        throws Exception {
      assertEquals(uniqueId, indexId);
      assertEquals(0, from);
      assertEquals(IndexCursorRefillBenchmark.SIZE, to);
      access = Access.BOUNDED;
      return observe(super.boundedEntries(indexId, from, to, op));
    }

    @Override
    Stream<RawPair<Object, RID>> descendingEntries(int indexId, AtomicOperation op)
        throws Exception {
      assertEquals(uniqueId, indexId);
      access = Access.DESCENDING;
      return observe(super.descendingEntries(indexId, op));
    }

    private Stream<RawPair<Object, RID>> observe(Stream<RawPair<Object, RID>> rows) {
      // A filter forces count() to traverse even if the source reports its size.
      return rows.filter(row -> {
        keys.add((int) row.first());
        return true;
      });
    }
  }

  private static final class Reports implements AutoCloseable {

    private final PrintStream original = System.out;
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private final PrintStream capture = new PrintStream(bytes, true, StandardCharsets.UTF_8);

    Reports() {
      System.setOut(capture);
    }

    List<String> lines() {
      return bytes.toString(StandardCharsets.UTF_8).lines()
          .filter(line -> line.startsWith("writer commits/s=")).toList();
    }

    @Override
    public void close() {
      System.setOut(original);
      capture.close();
    }
  }
}
