package com.jetbrains.youtrackdb.benchmarks.index;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.jetbrains.youtrackdb.internal.common.util.RawPair;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsManager;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsTable.AtomicOperationsSnapshot;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.AtomicUnitEndRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.FileCreatedWALRecord;
import com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3.BTreeSVBucketV3AddLeafEntryOp;
import com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3.BTreeSVEntryPointV3InitOp;
import com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3.BTreeSVNullBucketV3InitOp;
import java.io.IOException;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Test;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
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
import org.openjdk.jmh.runner.Defaults;

public class IndexOperationsBenchmarkTest {

  private static final int SEED_SIZE = 8192;
  private static final int SAMPLE_COMMITS = 32;
  private static final int SAMPLE_REWRITES = SAMPLE_COMMITS * 32;

  @Test
  public void benchmarkReadsFollowIndexChangesAcrossSnapshots() throws Exception {
    var benchmark = new IndexOperationsBenchmark();
    var state = new IndexOperationsBenchmark.ReadState();
    // Trial setup owns cleanup if its index check fails.
    state.openTrial();
    try {
      for (int key : new int[] {0, 17, 4095, 8191}) {
        state.next = key;
        assertEquals(state.rids[key], benchmark.pointLookup(state).orElseThrow());
      }
      assertTrue(benchmark.emptyTreeLookup(state).isEmpty());
      assertEquals(128, benchmark.rangeRead(state));
      state.closeSnapshot();

      var manager = state.storage.getAtomicOperationsManager();
      manager.executeInsideAtomicOperation(op -> {
        // Replace key 17's RID and remove key 18, leaving one fewer row in the range.
        assertTrue(state.storage.removeRidIndexEntry(state.indexId, 17, state.rids[17], op));
        assertTrue(state.storage.removeRidIndexEntry(state.indexId, 18, state.rids[18], op));
        state.storage.putRidIndexEntry(state.indexId, 17, state.rids[18], op);
        state.storage.putRidIndexEntry(state.indexId, null, state.rids[31], op);
      });
      state.snapshot = manager.startAtomicOperation();
      state.next = 17;
      assertEquals(state.rids[18], benchmark.pointLookup(state).orElseThrow());
      assertTrue(benchmark.pointLookup(state).isEmpty());
      assertEquals(127, benchmark.rangeRead(state));
      assertEquals(state.rids[31], benchmark.emptyTreeLookup(state).orElseThrow());
      state.closeSnapshot();

      manager.executeInsideAtomicOperation(op -> {
        assertTrue(state.storage.removeRidIndexEntry(state.indexId, null, state.rids[31], op));
        state.storage.putRidIndexEntry(state.indexId, null, state.rids[4095], op);
      });
      state.snapshot = manager.startAtomicOperation();
      assertEquals(state.rids[4095], benchmark.emptyTreeLookup(state).orElseThrow());
    } finally {
      state.closeTrial();
    }
    assertFalse(Files.exists(state.directory));
  }

  @Test
  public void jmhRunsOneFixedBurstPerSampleWithAnIterationScopedFixture() throws Exception {
    var benchmark = IndexOperationsBenchmark.class;
    var fixture = IndexOperationsBenchmark.WriteState.class;
    var method = benchmark.getMethod("batchPuts", fixture);
    assertTrue(method.isAnnotationPresent(Benchmark.class));
    assertEquals(List.of(Mode.SingleShotTime), List.of(method.getAnnotation(BenchmarkMode.class)
        .value()));
    var measurement = method.getAnnotation(Measurement.class);
    var warmup = method.getAnnotation(Warmup.class);
    assertEquals(1, effectiveBatchSize(measurement.batchSize(),
        benchmark.getAnnotation(Measurement.class).batchSize(), Measurement.BLANK_BATCHSIZE,
        Defaults.MEASUREMENT_BATCHSIZE));
    assertEquals(1, effectiveBatchSize(warmup.batchSize(),
        benchmark.getAnnotation(Warmup.class).batchSize(), Warmup.BLANK_BATCHSIZE,
        Defaults.WARMUP_BATCHSIZE));
    assertEquals(10, measurement.iterations());
    assertEquals(5, warmup.iterations());
    var threads = method.getAnnotation(Threads.class);
    assertEquals(1, (threads == null ? benchmark.getAnnotation(Threads.class) : threads).value());
    var unit = method.getAnnotation(OutputTimeUnit.class);
    assertEquals(TimeUnit.NANOSECONDS,
        (unit == null ? benchmark.getAnnotation(OutputTimeUnit.class) : unit).value());
    assertEquals(Scope.Thread, fixture.getAnnotation(State.class).value());
    assertEquals(Level.Iteration, fixture.getMethod("openIteration").getAnnotation(Setup.class)
        .value());
    assertEquals(Level.Iteration, fixture.getMethod("closeIteration").getAnnotation(TearDown.class)
        .value());
    assertEquals(SEED_SIZE, staticInt("SIZE"));
    assertEquals(SAMPLE_COMMITS, staticInt("COMMITS_PER_SAMPLE"));
    assertEquals(32, staticInt("BATCH"));
  }

  private static int effectiveBatchSize(int method, int type, int blank, int defaultSize) {
    // JMH falls back to the class setting and then the runner default for an omitted size.
    if (method != blank) {
      return method;
    }
    return type == blank ? defaultSize : type;
  }

  private static int staticInt(String name) throws ReflectiveOperationException {
    var field = IndexOperationsBenchmark.class.getDeclaredField(name);
    field.setAccessible(true);
    return field.getInt(null);
  }

  @Test
  public void writeIterationsRebuildEqualFixturesAndBoundRetainedHistory() throws Exception {
    var benchmark = new IndexOperationsBenchmark();
    var state = new IndexOperationsBenchmark.WriteState();
    List<RawPair<Object, RID>> initialRows = null;
    long initialHistory = 0;
    for (int iteration = 0; iteration < 2; iteration++) {
      state.openIteration();
      try {
        var history = state.storage.getIndexesSnapshotEntriesCount();
        var rows = liveRows(state);
        if (iteration == 0) {
          initialRows = rows;
          initialHistory = history.get();
        }
        assertSameRows("same starting rows", initialRows, rows);
        assertEquals("same starting history", initialHistory, history.get());
        assertEquals(SEED_SIZE, rows.size());
        for (int key = 0; key < SEED_SIZE; key++) {
          assertEquals(new RawPair<>(key, state.rids[key]), rows.get(key));
        }
        assertSampleCommits(benchmark, state);
        assertSameRows("bounded key and RID set", rows, liveRows(state));
        assertEquals("history from each rewrite", 2L * SAMPLE_REWRITES,
            history.get() - initialHistory);

        // Make the next setup prove that it restores values, not just the row count.
        state.storage.getAtomicOperationsManager().executeInsideAtomicOperation(op -> {
          assertTrue(state.storage.removeRidIndexEntry(state.indexId, 0, state.rids[0], op));
          state.storage.putRidIndexEntry(state.indexId, 0, state.rids[1], op);
        });
        assertEquals(new RawPair<>(0, state.rids[1]), liveRows(state).getFirst());
      } finally {
        state.closeIteration();
      }
      assertFalse(Files.exists(state.directory));
    }
  }

  @Test
  public void batchPutsRestoreEveryPairInTheFixedPrefixButNotTheNextKey() throws Exception {
    var benchmark = new IndexOperationsBenchmark();
    var state = new IndexOperationsBenchmark.WriteState();
    state.openIteration();
    try {
      // Missing entries make the exact write span observable on the populated tree.
      var manager = state.storage.getAtomicOperationsManager();
      manager.executeInsideAtomicOperation(op -> {
        for (int key = 0; key <= SAMPLE_REWRITES; key++) {
          assertTrue(state.storage.removeRidIndexEntry(state.indexId, key, state.rids[key], op));
        }
      });

      benchmark.batchPuts(state);

      var rows = liveRows(state);
      assertEquals(SEED_SIZE - 1, rows.size());
      for (int key = 0; key < SAMPLE_REWRITES; key++) {
        assertEquals(new RawPair<>(key, state.rids[key]), rows.get(key));
      }
      assertEquals(SAMPLE_REWRITES + 1, rows.get(SAMPLE_REWRITES).first());
    } finally {
      state.closeIteration();
    }
  }

  private static void assertSampleCommits(
      IndexOperationsBenchmark benchmark, IndexOperationsBenchmark.WriteState state)
      throws IOException {
    var wal = state.storage.getWALInstance();
    var start = wal.end();
    wal.addCutTillLimit(start);
    try {
      benchmark.batchPuts(state);
      var end = wal.end();

      // Count durable units that add index leaf entries, not unrelated background commits.
      var writes = new HashSet<Long>();
      int commits = 0;
      var cursor = start;
      while (cursor.compareTo(end) < 0) {
        var records = wal.next(cursor, 256);
        assertFalse("WAL must reach the sample end", records.isEmpty());
        for (var record : records) {
          cursor = record.getLsn();
          if (cursor.compareTo(end) > 0) {
            break;
          }
          assertFalse("no file creation in the sample", record instanceof FileCreatedWALRecord);
          assertFalse("no first write in the sample", record instanceof BTreeSVEntryPointV3InitOp
              || record instanceof BTreeSVNullBucketV3InitOp);
          if (record instanceof BTreeSVBucketV3AddLeafEntryOp add) {
            writes.add(add.getOperationUnitId());
          } else if (record instanceof AtomicUnitEndRecord unit && !unit.isRollback()
              && writes.remove(unit.getOperationUnitId())) {
            commits++;
          }
        }
      }
      assertEquals("one commit per batch", SAMPLE_COMMITS, commits);
    } finally {
      wal.removeCutTillLimit(start);
    }
  }

  private static void assertSameRows(
      String message, List<RawPair<Object, RID>> expected, List<RawPair<Object, RID>> actual) {
    assertEquals(message, expected.size(), actual.size());
    for (int row = 0; row < expected.size(); row++) {
      assertEquals(message + " at row " + row, expected.get(row), actual.get(row));
    }
  }

  private static List<RawPair<Object, RID>> liveRows(IndexOperationsBenchmark.WriteState state)
      throws Exception {
    var op = state.storage.getAtomicOperationsManager().startAtomicOperation();
    try (var stream = state.storage.getIndexStream(state.indexId, null, op);
        var nullRows = state.storage.getIndexValues(state.indexId, null, op)) {
      assertEquals("no null keys", 0, nullRows.count());
      return stream.toList();
    } finally {
      op.deactivate();
    }
  }

  @Test
  public void emptyOperationsAdvanceCommitTimestampAndBecomeSnapshotVisible() throws Exception {
    var benchmark = new IndexOperationsBenchmark();
    var state = new IndexOperationsBenchmark.EmptyState();
    state.openTrial();
    try {
      var manager = state.storage.getAtomicOperationsManager();
      for (int call = 0; call < 2; call++) {
        var before = takeSnapshot(manager);
        long commitTs = benchmark.endWithoutIndex(state);
        var after = takeSnapshot(manager);
        assertTrue("commit timestamp must be newer than the pre-call watermark",
            commitTs > before.snapshotTs());
        assertFalse(before.isEntryVisible(commitTs));
        assertTrue(after.snapshotTs() >= commitTs);
        assertTrue(after.isEntryVisible(commitTs));
      }
    } finally {
      state.closeTrial();
    }
  }

  private static AtomicOperationsSnapshot takeSnapshot(AtomicOperationsManager manager) {
    var reader = manager.startAtomicOperation();
    try {
      return reader.getAtomicOperationsSnapshot();
    } finally {
      reader.deactivate();
    }
  }

  @Test
  public void failedSeedClosesSessionBeforeManagerAndRemovesDatabase() {
    var failure = new IllegalStateException("seed");
    var sessionWasClosed = new AtomicBoolean();
    var state = new IndexOperationsBenchmark.IndexState() {
      DatabaseSessionEmbedded session;

      @Override
      void seed(DatabaseSessionEmbedded db) {
        session = db;
        throw failure;
      }

      @Override
      public void close() throws IOException {
        sessionWasClosed.set(session.isClosed() && instance.isOpen());
        super.close();
      }
    };
    assertSame(failure, assertThrows(IllegalStateException.class, state::open));
    assertTrue(sessionWasClosed.get());
    assertFalse(state.instance.isOpen());
    assertFalse(Files.exists(state.directory));
  }

  @Test
  public void failedReadCheckDeactivatesSnapshotBeforeManagerAndRemovesDatabase() {
    var failure = new IllegalStateException("check");
    var snapshotWasClosed = new AtomicBoolean();
    var state = new IndexOperationsBenchmark.ReadState() {
      AtomicOperation reader;

      @Override
      void checkSnapshot() {
        reader = snapshot;
        throw failure;
      }

      @Override
      public void closeSnapshot() {
        super.closeSnapshot();
        snapshotWasClosed.set(!reader.isActive() && instance.isOpen());
      }
    };
    assertSame(failure, assertThrows(IllegalStateException.class, state::openTrial));
    assertTrue(snapshotWasClosed.get());
    assertFalse(state.instance.isOpen());
    assertFalse(Files.exists(state.directory));
  }
}
