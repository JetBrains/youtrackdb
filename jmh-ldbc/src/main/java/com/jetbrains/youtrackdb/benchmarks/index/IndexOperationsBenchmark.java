package com.jetbrains.youtrackdb.benchmarks.index;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.db.record.record.Entity;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass;
import com.jetbrains.youtrackdb.internal.core.storage.disk.DiskStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Threads(1)
@Fork(3)
@Warmup(iterations = 5, time = 3)
@Measurement(iterations = 10, time = 2)
public class IndexOperationsBenchmark {

  private static final int SIZE = 8192;
  static final int BATCH = 32;
  static final int BATCHES_PER_ITERATION = 128;
  private static final int RANGE = 128;
  private static final String DATABASE = "index-benchmark";
  private static final String INDEX = "Entry.key";
  private static final String USER = "bench";
  private static final String PASSWORD = "bench";

  public static class IndexState {

    Path directory;
    YouTrackDBImpl instance;
    DiskStorage storage;
    int indexId;
    final RID[] rids = new RID[SIZE];
    int next;

    public void open() throws IOException {
      directory = Files.createTempDirectory("ytdb-index-jmh-");
      try {
        instance = (YouTrackDBImpl) YourTracks.instance(directory);
        instance.create(DATABASE, DatabaseType.DISK, USER, PASSWORD, "admin");
        try (var db = instance.open(DATABASE, USER, PASSWORD)) {
          storage = (DiskStorage) db.getStorage();
          seed(db);
          indexId = storage.loadIndexEngine(INDEX);
        }
        next = 0;
      } catch (Throwable failure) {
        closeAfterFailure(failure);
        throw failure;
      }
    }

    void seed(DatabaseSessionEmbedded db) {
      var entry = db.createClassIfNotExist("Entry");
      entry.createProperty("key", PropertyType.INTEGER);
      entry.createIndex(INDEX, SchemaClass.INDEX_TYPE.NOTUNIQUE, "key");
      var entries = new Entity[BATCH];
      for (int first = 0; first < SIZE; first += BATCH) {
        db.begin();
        for (int offset = 0; offset < BATCH; offset++) {
          var entity = db.newEntity("Entry");
          entity.setProperty("key", first + offset);
          entries[offset] = entity;
        }
        db.commit();
        for (int offset = 0; offset < BATCH; offset++) {
          rids[first + offset] = entries[offset].getIdentity();
        }
      }
    }

    void closeAfterFailure(Throwable failure) {
      try {
        close();
      } catch (Throwable cleanupFailure) {
        if (cleanupFailure != failure) {
          failure.addSuppressed(cleanupFailure);
        }
      }
    }

    public void close() throws IOException {
      // Close the manager before removing any files that a failed create left behind.
      try {
        if (instance != null) {
          try (var manager = instance) {
            if (manager.exists(DATABASE)) {
              manager.drop(DATABASE);
            }
          }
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

  @State(Scope.Thread)
  public static class EmptyState extends IndexState {

    @Setup
    public void openTrial() throws IOException {
      open();
    }

    @TearDown
    public void closeTrial() throws IOException {
      close();
    }
  }

  @State(Scope.Thread)
  public static class WriteState extends IndexState {

    @Setup(Level.Iteration)
    public void openIteration() throws IOException {
      open();
    }

    @TearDown(Level.Iteration)
    public void closeIteration() throws IOException {
      close();
    }
  }

  @State(Scope.Thread)
  public static class ReadState extends IndexState {

    AtomicOperation snapshot;

    @Setup
    public void openTrial() throws Exception {
      open();
      checkData();
    }

    public void checkData() throws Exception {
      try {
        snapshot = storage.getAtomicOperationsManager().startAtomicOperation();
        checkSnapshot();
      } catch (Throwable failure) {
        closeAfterFailure(failure);
        throw failure;
      }
    }

    void checkSnapshot() throws Exception {
      try (var point = storage.getIndexValues(indexId, 0, snapshot);
          var empty = storage.getIndexValues(indexId, null, snapshot);
          var range = storage.iterateIndexEntriesBetween(
              indexId, 0, true, RANGE, false, true, null, snapshot)) {
        if (point.count() != 1 || empty.count() != 0 || range.count() != RANGE) {
          throw new IllegalStateException("Unexpected index contents");
        }
      }
    }

    @TearDown
    public void closeTrial() throws IOException {
      close();
    }

    @Override
    public void close() throws IOException {
      try {
        closeSnapshot();
      } finally {
        super.close();
      }
    }

    public void closeSnapshot() {
      if (snapshot != null) {
        snapshot.deactivate();
        snapshot = null;
      }
    }
  }

  @Benchmark
  public Optional<RID> pointLookup(ReadState state) throws Exception {
    var key = state.next++ & (SIZE - 1);
    try (var stream = state.storage.getIndexValues(state.indexId, key, state.snapshot)) {
      return stream.findFirst();
    }
  }

  @Benchmark
  public Optional<RID> emptyTreeLookup(ReadState state) throws Exception {
    try (var stream = state.storage.getIndexValues(state.indexId, null, state.snapshot)) {
      return stream.findFirst();
    }
  }

  @Benchmark
  public long rangeRead(ReadState state) throws Exception {
    try (var stream = state.storage.iterateIndexEntriesBetween(
        state.indexId, 0, true, RANGE, false, true, null, state.snapshot)) {
      var entries = stream.iterator();
      long count = 0;
      while (entries.hasNext()) {
        entries.next();
        count++;
      }
      return count;
    }
  }

  @Benchmark
  @BenchmarkMode(Mode.SingleShotTime)
  @Warmup(iterations = 5, batchSize = BATCHES_PER_ITERATION)
  @Measurement(iterations = 10, batchSize = BATCHES_PER_ITERATION)
  public void batchPuts(WriteState state) throws IOException {
    // Each iteration starts with the same tree and rewrites a fixed number of entries.
    int first = state.next;
    state.next = (first + BATCH) % SIZE;
    state.storage.getAtomicOperationsManager().executeInsideAtomicOperation(operation -> {
      for (int key = first; key < first + BATCH; key++) {
        state.storage.putRidIndexEntry(state.indexId, key, state.rids[key], operation);
      }
    });
  }

  @Benchmark
  public long endWithoutIndex(EmptyState state) throws IOException {
    return state.storage.getAtomicOperationsManager()
        .calculateInsideAtomicOperation(AtomicOperation::getCommitTs);
  }
}
