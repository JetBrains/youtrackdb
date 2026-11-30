package com.jetbrains.youtrackdb.benchmarks.index;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsManager;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsTable.AtomicOperationsSnapshot;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Test;

public class IndexOperationsBenchmarkTest {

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
  public void writeIterationsRebuildEqualFixturesAndBoundRetainedHistory() throws Exception {
    var benchmark = new IndexOperationsBenchmark();
    var state = new IndexOperationsBenchmark.WriteState();
    long initialHistory = -1;
    for (int iteration = 0; iteration < 2; iteration++) {
      state.openIteration();
      try {
        var history = state.storage.getIndexesSnapshotEntriesCount();
        if (iteration == 0) {
          initialHistory = history.get();
        }
        assertEquals(initialHistory, history.get());
        assertEquals(0, state.next);
        assertEquals(8192, liveEntries(state));
        for (int batch = 1; batch <= IndexOperationsBenchmark.BATCHES_PER_ITERATION; batch++) {
          benchmark.batchPuts(state);
          assertEquals(initialHistory + 2L * IndexOperationsBenchmark.BATCH * batch, history.get());
        }
        assertEquals(8192, liveEntries(state));
      } finally {
        state.closeIteration();
      }
      assertFalse(Files.exists(state.directory));
    }
  }

  @Test
  public void successiveBatchPutsRestoreOnlyTheirOwnMissingKeys() throws Exception {
    var benchmark = new IndexOperationsBenchmark();
    var state = new IndexOperationsBenchmark.WriteState();
    state.openIteration();
    try {
      int batchSize = IndexOperationsBenchmark.BATCH;
      var manager = state.storage.getAtomicOperationsManager();
      manager.executeInsideAtomicOperation(op -> {
        for (int key = 0; key < 2 * batchSize; key++) {
          assertTrue(state.storage.removeRidIndexEntry(state.indexId, key, state.rids[key], op));
        }
      });

      benchmark.batchPuts(state);
      assertBatchEntries(state, 0, true);
      assertBatchEntries(state, batchSize, false);
      benchmark.batchPuts(state);
      assertBatchEntries(state, batchSize, true);
    } finally {
      state.closeIteration();
    }
  }

  private static void assertBatchEntries(
      IndexOperationsBenchmark.WriteState state, int first, boolean present) throws Exception {
    var op = state.storage.getAtomicOperationsManager().startAtomicOperation();
    try {
      for (int key = first; key < first + IndexOperationsBenchmark.BATCH; key++) {
        try (var stream = state.storage.getIndexValues(state.indexId, key, op)) {
          assertEquals("key " + key, present ? List.of(state.rids[key]) : List.of(),
              stream.toList());
        }
      }
    } finally {
      op.deactivate();
    }
  }

  private static long liveEntries(IndexOperationsBenchmark.IndexState state) throws Exception {
    var op = state.storage.getAtomicOperationsManager().startAtomicOperation();
    try (var stream = state.storage.iterateIndexEntriesBetween(
        state.indexId, 0, true, 8192, false, true, null, op)) {
      return stream.count();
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
