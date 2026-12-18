package com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YouTrackDB.LocalUserCredential;
import com.jetbrains.youtrackdb.api.YouTrackDB.PredefinedLocalRole;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Group;
import org.openjdk.jmh.annotations.GroupThreads;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

/// Measures capture through the manager on a shared table with no storage I/O.
/// Run idle with JMH's `-t 1` and `-t 4`. Run moving with `-tg 1,1 -t 2` and
/// `-tg 4,1 -t 5` to use one group with one writer and either one or four readers.
/// The moving group's reader score measures capture under writer load.
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 3, time = 1)
@Fork(2)
public class AtomicOperationsSnapshotBenchmark {

  @Param({"0", "1000", "10000"})
  public int retainedEntries;

  private YouTrackDBImpl db;
  private AtomicOperationsManager manager;

  @Setup
  public void setUp() {
    var path = Path.of(System.getProperty("buildDirectory", "./target"))
        .toAbsolutePath().resolve("databases").resolve("AtomicOperationsSnapshotBenchmark");
    db = (YouTrackDBImpl) YourTracks.instance(path);
    var name = "snapshotBench";
    db.create(name, DatabaseType.MEMORY,
        new LocalUserCredential("admin", "adminpwd", PredefinedLocalRole.ADMIN));

    try (var session = db.open(name, "admin", "adminpwd")) {
      var storage = session.getStorage();
      var idGen = storage.getIdGen();
      var table = new AtomicOperationsTable(16_384, idGen.getLastId() + 1);
      // Seed the table before any reader starts. Later writes register through the manager.
      for (var index = 0; index < retainedEntries; index++) {
        var id = idGen.nextId();
        table.startOperation(id, 0);
        table.rollbackOperation(id);
      }
      manager = new AtomicOperationsManager(storage, table);
    }
  }

  @TearDown
  public void tearDown() {
    db.close();
  }

  @Benchmark
  public AtomicOperation idle() {
    return manager.startAtomicOperation();
  }

  @Benchmark
  @Group("moving")
  @GroupThreads(4)
  public AtomicOperation capture() {
    return manager.startAtomicOperation();
  }

  @Benchmark
  @Group("moving")
  @GroupThreads(1)
  public void writer() throws IOException {
    var operation = manager.startAtomicOperation();
    manager.startToApplyOperations(operation);
    operation.rollbackInProgress();
    manager.endAtomicOperation(operation, null);
  }
}
