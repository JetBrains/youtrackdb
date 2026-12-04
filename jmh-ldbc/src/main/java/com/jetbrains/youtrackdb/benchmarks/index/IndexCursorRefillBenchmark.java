package com.jetbrains.youtrackdb.benchmarks.index;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.internal.common.util.RawPair;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass;
import com.jetbrains.youtrackdb.internal.core.storage.cache.RefillOutcomeCounters;
import com.jetbrains.youtrackdb.internal.core.storage.cache.RefillOutcomeCounters.Outcome;
import com.jetbrains.youtrackdb.internal.core.storage.disk.DiskStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3.BTree;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.BenchmarkParams;
import org.openjdk.jmh.infra.Control;
import org.openjdk.jmh.infra.IterationParams;
import org.openjdk.jmh.runner.IterationType;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Threads(1)
@Fork(1)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
public class IndexCursorRefillBenchmark {

  static final int SIZE = 8192;
  static final int FAN_OUT = 256;
  static final int SHORT_READ = 51;
  private static final int SEED_COMMIT_SIZE = 128;
  private static final String DATABASE = "cursor-refill";
  private static final String UNIQUE = "Entry.key";
  private static final String MULTI = "Entry.groupKey";
  private static final Outcome[] OUTCOMES = Outcome.values();

  record WriterSample(long commits, long elapsedNanos) {
  }

  @State(Scope.Thread)
  public static class Fixture {

    @Param({"10"})
    public int expectedBatch;

    @Param({"false", "true"})
    public boolean writers;

    Path directory;
    DiskStorage storage;
    int uniqueId;
    int multiId;
    private RID insertRid;
    private YouTrackDBImpl instance;
    private final long[] before = new long[OUTCOMES.length];
    private CompletableFuture<Control> writerStart;
    private FutureTask<WriterSample> writer;
    private long startNanos;

    @Setup(Level.Iteration)
    public void setup(BenchmarkParams params) throws Exception {
      if (params.getThreads() != 1) {
        throw new IllegalArgumentException("The benchmark requires exactly one reader");
      }
      open();
    }

    private void open() throws Exception {
      verifyBatch(expectedBatch);
      directory = Files.createTempDirectory("ytdb-refill-jmh-");
      try {
        instance = (YouTrackDBImpl) YourTracks.instance(directory);
        instance.create(DATABASE, DatabaseType.DISK, "bench", "bench", "admin");
        try (var db = instance.open(DATABASE, "bench", "bench")) {
          storage = (DiskStorage) db.getStorage();
          var entry = db.createClassIfNotExist("Entry");
          entry.createProperty("key", PropertyType.INTEGER);
          entry.createProperty("groupKey", PropertyType.INTEGER);
          entry.createIndex(UNIQUE, SchemaClass.INDEX_TYPE.UNIQUE, "key");
          entry.createIndex(MULTI, SchemaClass.INDEX_TYPE.NOTUNIQUE, "groupKey");
          for (int first = 0; first < SIZE; first += SEED_COMMIT_SIZE) {
            db.begin();
            var firstEntity = db.newEntity("Entry");
            for (int key = first; key < first + SEED_COMMIT_SIZE; key++) {
              var entity = key == first ? firstEntity : db.newEntity("Entry");
              entity.setProperty("key", key);
              entity.setProperty("groupKey", key < FAN_OUT ? 0 : key);
            }
            db.commit();
            insertRid = firstEntity.getIdentity();
          }
          uniqueId = storage.loadIndexEngine(UNIQUE);
          multiId = storage.loadIndexEngine(MULTI);
        }
        for (var outcome : OUTCOMES) {
          before[outcome.ordinal()] = RefillOutcomeCounters.count(outcome);
        }
        if (writers) {
          writerStart = new CompletableFuture<>();
          writer = new FutureTask<>(this::appendWhileReading);
          Thread.ofPlatform().daemon().name("index-refill-writer").start(writer);
        }
      } catch (Throwable failure) {
        try {
          close();
        } catch (Exception cleanup) {
          failure.addSuppressed(cleanup);
        }
        throw failure;
      }
    }

    AtomicOperation snapshot(Control control) {
      if (writers && !writerStart.isDone()) {
        startNanos = System.nanoTime();
        writerStart.complete(control);
      }
      return storage.getAtomicOperationsManager().startAtomicOperation();
    }

    Stream<RID> indexValues(int indexId, int key, AtomicOperation op) throws Exception {
      return storage.getIndexValues(indexId, key, op);
    }

    Stream<RawPair<Object, RID>> ascendingEntries(int indexId, AtomicOperation op)
        throws Exception {
      return storage.getIndexStream(indexId, null, op);
    }

    Stream<RawPair<Object, RID>> boundedEntries(int indexId, int from, int to, AtomicOperation op)
        throws Exception {
      return storage.iterateIndexEntriesBetween(indexId, from, true, to, false, true, null, op);
    }

    Stream<RawPair<Object, RID>> descendingEntries(int indexId, AtomicOperation op)
        throws Exception {
      return storage.getIndexDescStream(indexId, null, op);
    }

    private WriterSample appendWhileReading() throws IOException {
      var control = writerStart.join();
      if (control == null) {
        return new WriterSample(0, 0);
      }
      var manager = storage.getAtomicOperationsManager();
      long commits = 0;
      long endNanos = startNanos;
      for (int next = SIZE; !control.stopMeasurement; next++) {
        int key = next;
        manager.executeInsideAtomicOperation(op -> {
          storage.putRidIndexEntry(uniqueId, key, insertRid, op);
          storage.putRidIndexEntry(multiId, key, insertRid, op);
        });
        long completedNanos = System.nanoTime();
        if (!control.stopMeasurement) {
          // End the sample at the last commit that belongs to the count.
          commits++;
          endNanos = completedNanos;
        }
      }
      return new WriterSample(commits, endNanos - startNanos);
    }

    WriterSample stopWriter() throws Exception {
      // Release the writer even if the harness never entered the reader loop.
      writerStart.complete(null);
      return writer.get();
    }

    @TearDown(Level.Iteration)
    public void tearDown(IterationParams params) throws Exception {
      try {
        var report = finish();
        if (params.getType() == IterationType.MEASUREMENT) {
          System.out.println(report);
        }
      } finally {
        close();
      }
    }

    private String finish() throws Exception {
      double rate = 0;
      if (writers) {
        var sample = stopWriter();
        if (sample.commits() == 0) {
          throw new IllegalStateException("No writer commits in the reader interval");
        }
        rate = sample.commits() * 1e9 / sample.elapsedNanos();
      }
      var result = new StringBuilder(String.format(Locale.ROOT, "writer commits/s=%.3f", rate));
      result.append(" | reader refills:");
      for (var outcome : OUTCOMES) {
        result.append(' ').append(outcome).append('=')
            .append(RefillOutcomeCounters.count(outcome) - before[outcome.ordinal()]);
      }
      return result.toString();
    }

    void close() throws IOException {
      try {
        if (instance != null) {
          instance.close();
        }
      } finally {
        try (var paths = Files.walk(directory)) {
          for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
            Files.delete(path);
          }
        }
      }
    }
  }

  static void verifyBatch(int expected) throws ReflectiveOperationException {
    var field = BTree.class.getDeclaredField("SPLITERATOR_CACHE_SIZE");
    field.setAccessible(true);
    int actual = field.getInt(null);
    if (actual != expected) {
      throw new IllegalStateException("Expected B-tree refill batch " + expected + " but got "
          + actual + ". Set -Dyoutrackdb.index.stream.prefetchSize at fork start.");
    }
  }

  @Benchmark
  public RID firstMultiValue(Fixture state, Control control) throws Exception {
    var op = state.snapshot(control);
    try (var rows = state.indexValues(state.multiId, 0, op)) {
      return rows.findFirst().orElseThrow();
    } finally {
      op.deactivate();
    }
  }

  @Benchmark
  public long left51(Fixture state, Control control) throws Exception {
    var op = state.snapshot(control);
    try (var rows = state.ascendingEntries(state.uniqueId, op)) {
      return requireCount(rows.limit(SHORT_READ), SHORT_READ);
    } finally {
      op.deactivate();
    }
  }

  @Benchmark
  @BenchmarkMode(Mode.Throughput)
  @OutputTimeUnit(TimeUnit.SECONDS)
  public long longScan(Fixture state, Control control) throws Exception {
    var op = state.snapshot(control);
    try (var rows = state.boundedEntries(state.uniqueId, 0, SIZE, op)) {
      return requireCount(rows, SIZE);
    } finally {
      op.deactivate();
    }
  }

  @Benchmark
  public long rightReplayControl(Fixture state, Control control) throws Exception {
    var op = state.snapshot(control);
    try (var rows = state.descendingEntries(state.uniqueId, op)) {
      return requireCount(rows.limit(SHORT_READ), SHORT_READ);
    } finally {
      op.deactivate();
    }
  }

  static long requireCount(Stream<RawPair<Object, RID>> rows, long expected) {
    long count = rows.count();
    if (count != expected) {
      throw new IllegalStateException("Expected " + expected + " visible entries but got " + count);
    }
    return count;
  }
}
