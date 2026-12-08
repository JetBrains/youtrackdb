package com.jetbrains.youtrackdb.internal.core.sql.executor;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.common.io.FileUtils;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.query.ResultSet;
import com.jetbrains.youtrackdb.internal.core.sql.parser.YqlExecutionPlanCache;
import com.jetbrains.youtrackdb.internal.core.storage.disk.DiskStorage;
import com.jetbrains.youtrackdb.internal.core.storage.memory.DirectMemoryStorage;
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransactionImpl;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.infra.Blackhole;

/** Measures one cached SQL statement and one transaction and storage mode per fork. */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class CachedSqlLookupBenchmark {

  private static final String DB = "lookup";
  private static final String USER = "benchadmin";
  private static final String PASSWORD = "benchmark-fixture";
  private static final String POINT_SQL = "SELECT FROM LookupPoint WHERE k = :k LIMIT 1";
  private static final String POINT_INDEX = "LookupPoint_k";
  private static final String PAIR_INDEX = "LookupPair_ab";
  private static final int INPUT_COUNT = 4;

  public enum Cell {
    FOUND(POINT_SQL, POINT_INDEX, "k"), MISSING(POINT_SQL, POINT_INDEX, "k"), SCAN(
        "SELECT FROM LookupScan WHERE k = :k LIMIT 1", null,
        "k"), RANGE("SELECT FROM LookupPoint WHERE k >= :lo AND k < :hi LIMIT 1", POINT_INDEX,
            "k"), COMPOSITE("SELECT FROM LookupPair WHERE a = :a AND b = :b LIMIT 1", PAIR_INDEX,
                "a"), EXTRA("SELECT FROM LookupPoint WHERE k = :k AND marker = :m LIMIT 1",
                    POINT_INDEX, "k");

    final String sql;
    final String indexName;
    final String keyProperty;

    Cell(String sql, String indexName, String keyProperty) {
      this.sql = sql;
      this.indexName = indexName;
      this.keyProperty = keyProperty;
    }
  }

  public enum StorageMode {
    MEMORY, DISK, FRESH_TX
  }

  public enum Route {
    BASE, CANDIDATE
  }

  @Param
  public Cell cell;

  @Param
  public StorageMode storageMode;

  @Param
  public Route route;

  private record Input(Map<String, Object> parameters, String expectedKey) {
  }

  private final Input[] inputs = new Input[INPUT_COUNT];
  private int cursor;
  private Path directory;
  private YouTrackDBImpl database;
  private DatabaseSessionEmbedded session;

  @Setup(Level.Trial)
  public void setup(Blackhole blackhole) throws IOException {
    // Set this before session authentication can access a transaction.
    GlobalConfiguration.QUERY_TX_RESULT_CACHE_ENABLED.setValue(false);
    directory = Files.createTempDirectory("cached-sql-lookup-");
    try {
      database = (YouTrackDBImpl) YourTracks.instance(directory);
      database.create(DB, storageMode == StorageMode.DISK ? DatabaseType.DISK : DatabaseType.MEMORY,
          USER, PASSWORD, "admin");
      session = database.open(DB, USER, PASSWORD);
      verifyStorage();
      createFixture();

      for (int i = 0; i < INPUT_COUNT; i++) {
        var key = key(64 + 512 * i);
        var gap = key(65 + 512 * i);
        inputs[i] = switch (cell) {
          case FOUND, SCAN -> new Input(Map.of("k", key), key);
          case MISSING -> new Input(Map.of("k", gap), null);
          case RANGE -> new Input(Map.of("lo", key, "hi", gap), key);
          case COMPOSITE -> new Input(Map.of("a", key, "b", "pair"), key);
          case EXTRA -> new Input(Map.of("k", key, "m", "ok"), key);
        };
        if (cell == Cell.FOUND || cell == Cell.MISSING) {
          require(inputs[i].parameters().get("k") instanceof String,
              "Expected a non-null String binding for :k at input " + i);
        }
      }

      require(!session.isTxActive(), "Expected no active transaction after fixture creation");
      FrontendTransactionImpl retainedReadTx = null;
      if (storageMode != StorageMode.FRESH_TX) {
        session.beginReadOnly();
        retainedReadTx = session.getActiveTransaction();
      }
      // Warm all four inputs through the measured operation to check its transaction lifecycle.
      for (int i = 0; i < INPUT_COUNT; i++) {
        lookup(blackhole);
        verifyTransaction(retainedReadTx);
      }
      for (var input : inputs) {
        verifyLookup(input);
      }
    } catch (RuntimeException | Error failure) {
      try {
        tearDown();
      } catch (RuntimeException | Error cleanup) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
  }

  private void verifyStorage() {
    var storage = session.getStorage();
    if (storageMode == StorageMode.DISK) {
      require(storage instanceof DiskStorage,
          "Expected disk storage but got " + storage.getClass().getSimpleName());
    } else {
      require(storage instanceof DirectMemoryStorage,
          "Expected memory storage but got " + storage.getClass().getSimpleName());
    }
  }

  private void verifyTransaction(FrontendTransactionImpl retainedReadTx) {
    var activeTx = session.getActiveTransactionOrNull();
    if (storageMode == StorageMode.FRESH_TX) {
      require(activeTx == null, "Expected no active transaction after fresh lookup");
    } else {
      // Identity proves the active transaction is the one setup opened with beginReadOnly().
      require(activeTx != null && activeTx == retainedReadTx && activeTx.activeTxCount() == 1,
          "Expected exactly one retained read-only transaction after lookup");
    }
  }

  private void createFixture() {
    for (var sql : List.of(
        "CREATE CLASS LookupPoint",
        "CREATE PROPERTY LookupPoint.k STRING",
        "CREATE PROPERTY LookupPoint.marker STRING",
        "CREATE INDEX " + POINT_INDEX + " ON LookupPoint (k) UNIQUE",
        "CREATE CLASS LookupPair",
        "CREATE PROPERTY LookupPair.a STRING",
        "CREATE PROPERTY LookupPair.b STRING",
        "CREATE INDEX " + PAIR_INDEX + " ON LookupPair (a,b) UNIQUE",
        "CREATE CLASS LookupScan",
        "CREATE PROPERTY LookupScan.k STRING")) {
      execute(sql);
    }
    session.begin();
    for (int i = 0; i < 1024; i++) {
      var key = key(2 * i);
      execute("INSERT INTO LookupPoint SET k = ?, marker = 'ok'", key);
      execute("INSERT INTO LookupPair SET a = ?, b = 'pair'", key);
    }
    for (int i = 0; i < INPUT_COUNT; i++) {
      execute("INSERT INTO LookupScan SET k = ?", key(64 + 512 * i));
    }
    session.commit();
  }

  private static String key(int number) {
    return String.format(Locale.ROOT, "k%05d", number);
  }

  private void execute(String sql, Object... args) {
    try (var rows = session.execute(sql, args)) {
      while (rows.hasNext()) {
        rows.next();
      }
    }
  }

  private void verifyLookup(Input input) {
    boolean fresh = storageMode == StorageMode.FRESH_TX;
    if (fresh) {
      session.beginReadOnly();
    }
    try {
      var cache = YqlExecutionPlanCache.instance(session);
      long hits = cache.getHits();
      try (var rows = session.query(cell.sql, input.parameters())) {
        require(session.getActiveTransaction().getQueryResultCache() == null,
            "Transaction result cache is enabled");
        require(cache.getHits() - hits == 1, "Expected exactly one plan cache hit");
        verifyPlan(rows);
        if (input.expectedKey() != null) {
          require(rows.hasNext(), "Missing row for " + input.expectedKey());
          Object actual = rows.next().getProperty(cell.keyProperty);
          require(input.expectedKey().equals(actual), "Unexpected row key: " + actual);
        }
        require(!rows.hasNext(), "Unexpected extra row for " + input.parameters());
      }
    } finally {
      if (fresh) {
        session.rollback();
      }
    }
  }

  private void verifyPlan(ResultSet rows) {
    var plan = rows.getExecutionPlan();
    var expected = route == Route.CANDIDATE && (cell == Cell.FOUND || cell == Cell.MISSING)
        ? "SharedLookupPlan" : "SelectExecutionPlan";
    var actual = plan == null ? "no plan" : plan.getClass().getSimpleName();
    require(expected.equals(actual), "Expected plan " + expected + " but got " + actual);

    // The shared plan builds an inspection copy here. Keep this work outside timing.
    var first = plan.getSteps().getFirst();
    if (cell.indexName == null) {
      require(first instanceof FetchFromClassExecutionStep,
          "Expected class scan but got " + first.getClass().getSimpleName());
    } else {
      require(
          first instanceof FetchFromIndexStep index && cell.indexName.equals(index.getIndexName()),
          "Expected first step to read index " + cell.indexName);
      // The first-step check established the name to use for the metadata lookup.
      var index = session.getIndex(cell.indexName);
      require(index != null && index.isUnique(), "Expected unique index " + cell.indexName);
      var definition = index.getDefinition();
      var expectedProperties = cell == Cell.COMPOSITE ? List.of("a", "b") : List.of("k");
      var properties = definition == null ? null : definition.getProperties();
      require(expectedProperties.equals(properties),
          "Expected index " + cell.indexName + " properties " + expectedProperties
              + " but got " + properties);
    }
  }

  private void require(boolean condition, String message) {
    if (!condition) {
      throw new IllegalStateException(cell + "/" + storageMode + "/" + route + ": " + message);
    }
  }

  @Benchmark
  public void lookup(Blackhole blackhole) {
    var input = inputs[cursor];
    cursor = (cursor + 1) % INPUT_COUNT;
    boolean fresh = storageMode == StorageMode.FRESH_TX;
    if (fresh) {
      session.beginReadOnly();
    }
    try (var rows = session.query(cell.sql, input.parameters())) {
      while (rows.hasNext()) {
        blackhole.consume(rows.next());
      }
    } finally {
      if (fresh) {
        session.rollback();
      }
    }
  }

  @TearDown(Level.Trial)
  public void tearDown() {
    try (var manager = database; var opened = session) {
      if (opened != null) {
        opened.rollback();
      }
    } finally {
      FileUtils.deleteRecursively(directory.toFile());
    }
  }
}
