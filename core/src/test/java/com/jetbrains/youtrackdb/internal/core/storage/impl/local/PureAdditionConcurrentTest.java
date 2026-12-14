package com.jetbrains.youtrackdb.internal.core.storage.impl.local;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.api.exception.ConcurrentModificationException;
import com.jetbrains.youtrackdb.internal.core.YouTrackDBEnginesManager;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBInternalEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag;
import com.jetbrains.youtrackdb.internal.core.record.impl.EdgeEntityImpl;
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class PureAdditionConcurrentTest {

  private static final String DATABASE = "edgeRace";
  private static final String OUT = "out_";
  private static final String IN = "in_";
  private static final int WORKERS = 4;
  private static final int ROUNDS = 16;
  private static final int ATTEMPTS = 8;
  private static final int WAIT_SECONDS = 10;

  @Rule
  public TemporaryFolder directory = new TemporaryFolder();

  // A JUnit timeout ends the runner's wait and fails the test.
  // It cannot stop a worker or an engine close that ignores interruption.
  @Test(timeout = 45_000)
  public void concurrentAdditionsMergeAndPreserveBothBagsWhenEnabled() throws Exception {
    race(true);
  }

  @Test(timeout = 45_000)
  public void concurrentAdditionsConflictThenPreserveBothBagsWhenDisabled() throws Exception {
    race(false);
  }

  private record Addition(RID edge, RID opposite) {

    static Addition of(EdgeEntityImpl edge, VertexEntityImpl opposite) {
      return new Addition(edge.getIdentity().copy(), opposite.getIdentity().copy());
    }
  }

  private record Pair(Addition out, Addition in) {
  }

  private record Result(Pair edges, long firstReadVersion, int firstConflicts, boolean merged) {
  }

  // Workers race to add edges to the same hub. Both settings must preserve every edge.
  // Commits take timestamps before they acquire locks. Without a retry advancing the version,
  // a round has no first-attempt merge only if the highest timestamp takes the locks first.
  // We expect a merge across the rounds, but the order is not guaranteed.
  // PureAdditionMergeCommitTest checks both settings with a fixed commit order.
  private void race(boolean enabled) throws Exception {
    try (var engine = new YouTrackDBInternalEmbedded(directory.newFolder().getPath(), null,
        YouTrackDBEnginesManager.instance(), false)) {
      var config = engine.getConfiguration().getConfiguration();
      config.setValue(GlobalConfiguration.STORAGE_MERGE_CONCURRENT_EDGE_ADDITIONS, enabled);
      config.setValue(GlobalConfiguration.LINK_COLLECTION_EMBEDDED_TO_BTREE_THRESHOLD, -1);
      config.setValue(GlobalConfiguration.LINK_COLLECTION_BTREE_TO_EMBEDDED_THRESHOLD, -1);
      new YouTrackDBImpl(engine).create(DATABASE, DatabaseType.MEMORY);

      RID hub;
      Pair seed;
      try (var db = engine.openNoAuthorization(DATABASE)) {
        db.begin();
        var vertex = (VertexEntityImpl) db.newVertex();
        var out = (VertexEntityImpl) db.newVertex();
        var in = (VertexEntityImpl) db.newVertex();
        var outEdge = (EdgeEntityImpl) vertex.addEdge(out);
        var inEdge = (EdgeEntityImpl) in.addEdge(vertex);
        db.commit();
        hub = vertex.getIdentity().copy();
        seed = new Pair(Addition.of(outEdge, out), Addition.of(inEdge, in));

        db.begin();
        VertexEntityImpl stored = db.load(hub);
        assertFalse("The seeded outgoing bag must use a tree", bag(stored, OUT).isEmbedded());
        assertFalse("The seeded incoming bag must use a tree", bag(stored, IN).isEmbedded());
        db.commit();
      }

      var results = runWorkers(engine, hub);
      var expectedOut = new HashMap<>(Map.of(seed.out().edge(), seed.out().opposite()));
      var expectedIn = new HashMap<>(Map.of(seed.in().edge(), seed.in().opposite()));
      int merges = 0;
      for (int round = 0; round < ROUNDS; round++) {
        long readVersion = results.getFirst().get(round).firstReadVersion();
        int firstConflicts = 0;
        for (var worker : results) {
          var result = worker.get(round);
          assertEquals("First attempts must read the same version in round " + round,
              readVersion, result.firstReadVersion());
          firstConflicts += result.firstConflicts();
          merges += result.merged() ? 1 : 0;
          var pair = result.edges();
          assertNull(expectedOut.put(pair.out().edge(), pair.out().opposite()));
          assertNull(expectedIn.put(pair.in().edge(), pair.in().opposite()));
        }
        if (!enabled) {
          assertEquals("First-attempt conflicts with merging disabled in round " + round,
              WORKERS - 1, firstConflicts);
        }
      }
      if (enabled) {
        assertTrue("Expected at least one merge with merging enabled", merges > 0);
      } else {
        assertEquals("Expected no merges with merging disabled", 0, merges);
      }

      try (var db = engine.openNoAuthorization(DATABASE)) {
        db.begin();
        assertStored(db, hub, OUT, IN, expectedOut);
        assertStored(db, hub, IN, OUT, expectedIn);
        db.commit();
      }
    }
  }

  private static List<List<Result>> runWorkers(YouTrackDBInternalEmbedded engine, RID hub)
      throws Exception {
    var staged = new CyclicBarrier(WORKERS);
    var committed = new CyclicBarrier(WORKERS);
    var pool = Executors.newFixedThreadPool(WORKERS);
    var completion = new ExecutorCompletionService<List<Result>>(pool);
    var failures = new ConcurrentLinkedQueue<AssertionError>();
    var results = new ArrayList<List<Result>>(WORKERS);
    Throwable controllerFailure = null;
    Throwable cleanupFailure = null;
    try {
      for (int i = 0; i < WORKERS; i++) {
        int workerId = i;
        completion.submit(() -> {
          int round = 0;
          AssertionError recorded = null;
          try (var db = engine.openNoAuthorization(DATABASE)) {
            try {
              var workerResults = new ArrayList<Result>(ROUNDS);
              for (; round < ROUNDS; round++) {
                workerResults.add(addPair(db, hub, staged));
                committed.await(WAIT_SECONDS, TimeUnit.SECONDS);
              }
              return workerResults;
            } catch (Throwable cause) {
              // Record the failure before closing the session, which may also fail or block.
              recorded = workerFailure(workerId, round, cause);
              failures.add(recorded);
              throw recorded;
            }
          } catch (Throwable cause) {
            if (recorded == null) {
              failures.add(workerFailure(workerId, round, cause));
            }
            throw cause;
          }
        });
      }
      for (int i = 0; i < WORKERS; i++) {
        var worker = completion.poll(WAIT_SECONDS, TimeUnit.SECONDS);
        assertTrue("Timed out waiting for a commit worker", worker != null);
        results.add(worker.get(0, TimeUnit.SECONDS));
      }
    } catch (ExecutionException ignored) {
      // The worker has already recorded its failure. Collect peer failures during shutdown.
    } catch (Throwable failure) {
      controllerFailure = failure;
    } finally {
      try {
        pool.shutdownNow();
        assertTrue("Commit workers did not stop",
            pool.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS));
      } catch (Throwable failure) {
        cleanupFailure = failure;
      }
    }

    // Prefer substantive worker failures, then controller, barrier timeout, broken barrier,
    // interruption, and cleanup. Keep the first recorded failure within each worker rank.
    var recordedFailures = new ArrayList<>(failures);
    AssertionError primary = null;
    for (var failure : recordedFailures) {
      if (primary == null || workerFailureRank(failure) < workerFailureRank(primary)) {
        primary = failure;
      }
    }
    if (controllerFailure != null && (primary == null || workerFailureRank(primary) > 0)) {
      primary = new AssertionError("Commit race failed", controllerFailure);
    } else if (primary == null && cleanupFailure != null) {
      primary = new AssertionError("Commit race failed", cleanupFailure);
    }
    if (primary != null) {
      for (var peer : recordedFailures) {
        if (peer != primary) {
          primary.addSuppressed(peer);
        }
      }
      if (controllerFailure != null && controllerFailure != primary.getCause()) {
        primary.addSuppressed(controllerFailure);
      }
      if (cleanupFailure != null && cleanupFailure != primary.getCause()) {
        primary.addSuppressed(cleanupFailure);
      }
      throw primary;
    }
    return results;
  }

  private static int workerFailureRank(AssertionError failure) {
    return switch (failure.getCause()) {
      case TimeoutException ignored -> 1;
      case BrokenBarrierException ignored -> 2;
      case InterruptedException ignored -> 3;
      default -> 0;
    };
  }

  private static AssertionError workerFailure(int worker, int round, Throwable cause) {
    return new AssertionError("Worker " + worker + " failed in round " + round, cause);
  }

  private static Result addPair(DatabaseSessionEmbedded db, RID hub, CyclicBarrier staged)
      throws Exception {
    long firstReadVersion = -1;
    for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
      db.begin();
      VertexEntityImpl vertex = db.load(hub);
      long readVersion = vertex.getVersion();
      var out = (VertexEntityImpl) db.newVertex();
      var in = (VertexEntityImpl) db.newVertex();
      var outEdge = (EdgeEntityImpl) vertex.addEdge(out);
      var inEdge = (EdgeEntityImpl) in.addEdge(vertex);
      if (attempt == 0) {
        firstReadVersion = readVersion;
        staged.await(WAIT_SECONDS, TimeUnit.SECONDS);
      }
      try {
        db.commit();
      } catch (ConcurrentModificationException conflict) {
        assertEquals("Only the hub can conflict", hub, conflict.getRid());
        if (attempt == ATTEMPTS - 1) {
          throw new AssertionError("Hub still conflicts after " + ATTEMPTS + " attempts", conflict);
        }
        continue;
      }

      // The session vertex object retains the read version on a merge. The created edges
      // report the commit version. Read both without reloading the records.
      long commitVersion = outEdge.getVersionNoLoad();
      assertEquals(commitVersion, inEdge.getVersionNoLoad());
      assertTrue("The commit must advance the version", commitVersion > readVersion);
      long heldVersion = vertex.getVersionNoLoad();
      boolean merged = heldVersion == readVersion;
      if (!merged) {
        assertEquals("Without a merge, the session vertex and created edges share a version",
            commitVersion, heldVersion);
      }
      return new Result(new Pair(Addition.of(outEdge, out), Addition.of(inEdge, in)),
          firstReadVersion, attempt == 0 ? 0 : 1, merged);
    }
    throw new AssertionError("Attempt limit must be positive");
  }

  private static LinkBag bag(VertexEntityImpl vertex, String field) {
    return (LinkBag) vertex.getPropertyInternal(field);
  }

  private static void assertStored(DatabaseSessionEmbedded db, RID hub, String field,
      String reverse, Map<RID, RID> expected) {
    VertexEntityImpl vertex = db.load(hub);
    var stored = bag(vertex, field);
    assertFalse(stored.isEmbedded());
    assertEquals("Stored hub bag size for " + field, 1 + WORKERS * ROUNDS, stored.size());
    var actual = new HashMap<RID, RID>();
    for (var entry : stored) {
      assertNull("Duplicate entry in " + field,
          actual.put(entry.primaryRid(), entry.secondaryRid()));
    }
    assertEquals("Hub bag entries for " + field, expected, actual);
    expected.forEach((edgeId, oppositeId) -> {
      EdgeEntityImpl edge = db.load(edgeId);
      assertEquals(hub, (OUT.equals(field) ? edge.getFrom() : edge.getTo()).getIdentity());
      assertEquals(oppositeId, (OUT.equals(field) ? edge.getTo() : edge.getFrom()).getIdentity());
      VertexEntityImpl opposite = db.load(oppositeId);
      var back = bag(opposite, reverse);
      assertEquals("Opposite bag size", 1, back.size());
      var entries = back.iterator();
      assertTrue(entries.hasNext());
      var entry = entries.next();
      assertEquals(edgeId, entry.primaryRid());
      assertEquals(hub, entry.secondaryRid());
      assertFalse(entries.hasNext());
    });
  }
}
