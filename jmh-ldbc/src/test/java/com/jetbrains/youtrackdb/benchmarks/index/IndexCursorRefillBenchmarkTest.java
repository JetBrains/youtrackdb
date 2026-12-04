package com.jetbrains.youtrackdb.benchmarks.index;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.jetbrains.youtrackdb.benchmarks.index.IndexCursorRefillBenchmark.Fixture;
import com.jetbrains.youtrackdb.benchmarks.index.IndexCursorRefillBenchmark.WriterSample;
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
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.Test;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.infra.BenchmarkParams;
import org.openjdk.jmh.infra.Control;
import org.openjdk.jmh.infra.IterationParams;
import org.openjdk.jmh.runner.IterationType;
import org.openjdk.jmh.runner.WorkloadParams;
import org.openjdk.jmh.runner.options.TimeValue;

public class IndexCursorRefillBenchmarkTest {

  @Test
  public void rejectsWrongForkBatchBeforeOpeningDatabase() throws Exception {
    IndexCursorRefillBenchmark.verifyBatch(10);
    var state = new Fixture();
    state.expectedBatch = 64;
    var failure = assertThrows(IllegalStateException.class, () -> state.setup(params()));
    assertTrue(failure.getMessage().contains("Expected B-tree refill batch 64 but got 10"));
  }

  @Test
  public void seededWorkloadsConsumeTheExpectedIndexEntries() throws Exception {
    var benchmark = new IndexCursorRefillBenchmark();
    var control = new Control();
    var state = new ObservedFixture();
    state.expectedBatch = 10;
    state.setup(params());
    assertNotNull("Iteration setup did not open a database", state.storage);
    try (AutoCloseable teardown = () -> state.tearDown(iteration(IterationType.WARMUP))) {
      var op = state.snapshot(control);
      try (var rows = state.storage.getIndexValues(state.multiId, 0, op)) {
        long fanOut = rows.count();
        assertTrue("The multi-value key needs at least 64 entries but has " + fanOut, fanOut >= 64);
        assertEquals(IndexCursorRefillBenchmark.FAN_OUT, fanOut);
      } finally {
        op.deactivate();
      }
      var first = benchmark.firstMultiValue(state, control);
      assertNotNull(first);
      assertEquals("The timed lookup must consume one RID from the multi-value cursor",
          List.of(first), state.values);

      assertEquals(51, benchmark.left51(state, control));
      assertEquals("Left scan must consume keys 0 through 50 in order",
          IntStream.range(0, 51).boxed().toList(), state.keys);
      assertEquals(Access.ASCENDING, state.access);
      state.keys.clear();

      int size = IndexCursorRefillBenchmark.SIZE;
      assertEquals(size, benchmark.longScan(state, control));
      assertEquals("Long scan must consume exactly the seeded range",
          IntStream.range(0, size).boxed().toList(), state.keys);
      assertEquals(Access.BOUNDED, state.access);
      state.keys.clear();

      assertEquals(51, benchmark.rightReplayControl(state, control));
      assertEquals("Replay control must consume the rightmost keys in reverse order",
          IntStream.range(0, 51).map(i -> size - 1 - i).boxed().toList(), state.keys);
      assertEquals(Access.DESCENDING, state.access);
      assertThrows(IllegalStateException.class,
          () -> IndexCursorRefillBenchmark.requireCount(Stream.empty(), 51));
    }
    assertFalse(Files.exists(state.directory));
  }

  @Test
  public void teardownReportsExactReaderDeltasOnlyForMeasurement() throws Exception {
    var state = new Fixture();
    state.expectedBatch = 10;
    RefillOutcomeCounters.record(Outcome.SUCCESS);
    try (var reports = new Reports()) {
      state.setup(params());
      RefillOutcomeCounters.record(Outcome.SUCCESS);
      state.tearDown(iteration(IterationType.WARMUP));
      assertEquals("Warmup must not print a report", List.of(), reports.lines());

      state.setup(params());
      var other = new Thread(() -> RefillOutcomeCounters.record(Outcome.FALLBACK_LOCAL_CHANGES));
      other.start();
      other.join();
      RefillOutcomeCounters.record(Outcome.SUCCESS);
      RefillOutcomeCounters.record(Outcome.FALLBACK_VALIDATION);
      RefillOutcomeCounters.record(Outcome.LOCKED_FILE_NOT_READY);
      state.tearDown(iteration(IterationType.MEASUREMENT));
      var expected = new StringBuilder("writer commits/s=0.000 | reader refills:");
      for (var outcome : Outcome.values()) {
        int count = switch (outcome) {
          case SUCCESS, FALLBACK_VALIDATION, LOCKED_FILE_NOT_READY -> 1;
          default -> 0;
        };
        expected.append(' ').append(outcome).append('=').append(count);
      }
      assertEquals("Measurement must print exact reader deltas", List.of(expected.toString()),
          reports.lines());
    }
    assertFalse(Files.exists(state.directory));
  }

  @Test
  public void rightEndWriterReportsRateFromTheCompletedSample() throws Exception {
    var benchmark = new IndexCursorRefillBenchmark();
    var control = new Control();
    var state = new Fixture();
    state.expectedBatch = 10;
    state.writers = true;
    state.setup(params());
    try (var reports = new Reports()) {
      WriterSample sample;
      // Resource cleanup stops the writer even if an assertion fails. It preserves that failure.
      try (AutoCloseable teardown = () -> {
        control.stopMeasurement = true;
        state.tearDown(iteration(IterationType.MEASUREMENT));
      }) {
        assertEquals(51, benchmark.rightReplayControl(state, control));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        // Wait for the second appended key so the first commit is already counted.
        while (!secondAppendIsVisible(state, control)) {
          assertTrue("No committed right-end append", System.nanoTime() < deadline);
          assertEquals(51, benchmark.rightReplayControl(state, control));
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
    var failure = assertThrows(IllegalStateException.class,
        () -> state.tearDown(iteration(IterationType.MEASUREMENT)));
    assertTrue(failure.getMessage().contains("No writer commits"));
    assertFalse(Files.exists(state.directory));
  }

  private static BenchmarkParams params() {
    return new BenchmarkParams(IndexCursorRefillBenchmark.class.getName(), "", true,
        1, new int[] {1}, List.of(), 1, 0, iteration(IterationType.WARMUP),
        iteration(IterationType.MEASUREMENT), Mode.AverageTime, new WorkloadParams(),
        TimeUnit.MICROSECONDS, 1, "", List.of(), "", "", "", "", TimeValue.minutes(5));
  }

  private static IterationParams iteration(IterationType type) {
    return new IterationParams(type, 1, TimeValue.seconds(1), 1);
  }

  private static boolean secondAppendIsVisible(Fixture state, Control control) throws Exception {
    var op = state.snapshot(control);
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
