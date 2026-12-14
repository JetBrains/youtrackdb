package com.jetbrains.youtrackdb.benchmarks.manual;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.storage.PhysicalPosition;
import com.jetbrains.youtrackdb.internal.core.storage.collection.CollectionPositionMap;
import com.jetbrains.youtrackdb.internal.core.storage.collection.v2.PaginatedCollectionV2;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Random;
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
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.infra.BenchmarkParams;

@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Threads(1)
@State(Scope.Thread)
public class CollectionScan {

  private static final String DATABASE = "scan";
  private static final String COLLECTION = "scanrecords";
  private static final String USER = "bench";
  private static final String PASSWORD = "bench";
  private static final int CACHE_MIB = 512;
  private static final int WRITE_CACHE_PERCENT = 5;
  private static final int LOAD_BATCH = 1024;
  // Request the rest of the bucket without imposing a smaller per-call limit.
  private static final int POSITION_LIMIT = Integer.MAX_VALUE;

  @Param("524288")
  public int recordCount;

  @Param("128")
  public int recordBytes;

  private Path directory;
  private YouTrackDBImpl instance;
  private DatabaseSessionEmbedded session;
  private AbstractStorage storage;
  private int collectionId;
  private PaginatedCollectionV2 collection;
  private AtomicOperation reader;

  @Setup(Level.Trial)
  public void setup(BenchmarkParams params) throws IOException {
    if (params.getThreads() != 1 || params.getForks() < 1) {
      throw new IllegalArgumentException("CollectionScan needs one reader and a forked JVM");
    }
    if (recordCount <= 0 || recordBytes <= 0
        || (long) recordCount * recordBytes > (CACHE_MIB / 2L) * 1024 * 1024) {
      throw new IllegalArgumentException(
          "Use positive record counts and sizes with at most 256 MiB of payload");
    }

    System.setProperty("youtrackdb.storage.diskCache.bufferSize", Integer.toString(CACHE_MIB));
    System.setProperty("youtrackdb.storage.diskCache.writeCachePart",
        Integer.toString(WRITE_CACHE_PERCENT));

    try {
      directory = Files.createTempDirectory("ytdb-scan-jmh-");
      instance = (YouTrackDBImpl) YourTracks.instance(directory);
      instance.create(DATABASE, DatabaseType.DISK, USER, PASSWORD, "admin");
      session = instance.open(DATABASE, USER, PASSWORD);
      storage = session.getStorage();
      if (!storage.getReadCache().supportsOptimisticReads()) {
        throw new IllegalStateException("CollectionScan needs a disk cache with optimistic reads");
      }

      collectionId = session.addCollection(COLLECTION);
      collection = storage.getCollectionInstances().stream()
          .filter(candidate -> candidate.getId() == collectionId)
          .map(PaginatedCollectionV2.class::cast)
          .findFirst()
          .orElseThrow();

      loadRecords();
      storage.synch();
      checkCacheCapacity();

      // One read-only snapshot serves both warm-up and measurement after all writes end.
      session.beginReadOnly();
      reader = session.getActiveTransaction().getAtomicOperation();
      browseRecords();
      scanPositions();
    } catch (IOException | RuntimeException | Error failure) {
      try {
        close();
      } catch (IOException | RuntimeException cleanup) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
  }

  private void loadRecords() throws IOException {
    var payload = new byte[recordBytes];
    new Random(42).nextBytes(payload);
    var operations = storage.getAtomicOperationsManager();
    for (int written = 0; written < recordCount;) {
      int batch = Math.min(recordCount - written, LOAD_BATCH);
      operations.executeInsideAtomicOperation(operation -> {
        for (int i = 0; i < batch; i++) {
          collection.createRecord(payload, (byte) 'd', null, operation);
        }
      });
      written += batch;
    }
  }

  private void checkCacheCapacity() {
    var cache = storage.getWriteCache();
    long dataPages = cache.getFilledUpTo(cache.fileIdByName(collection.getFileName()));
    long mapPages = cache.getFilledUpTo(
        cache.fileIdByName(COLLECTION + CollectionPositionMap.DEF_EXTENSION));
    int pageBytes = GlobalConfiguration.DISK_CACHE_PAGE_SIZE.getValueAsInteger() * 1024;
    int cacheMiB = GlobalConfiguration.DISK_CACHE_SIZE.getValueAsInteger();
    int writePercent = GlobalConfiguration.DISK_WRITE_CACHE_PART.getValueAsInteger();
    long readCacheBytes = cacheMiB * 1024L * 1024 * (100 - writePercent) / 100;
    long scanBytes = (dataPages + mapPages) * pageBytes;
    // Leave room for database metadata and pages touched by setup.
    if (scanBytes > readCacheBytes / 2) {
      throw new IllegalArgumentException("Collection data and position map need " + scanBytes
          + " bytes (" + readCacheBytes + " read cache bytes). Reduce the data set.");
    }
    System.out.printf("SCAN dataPages=%d mapPages=%d pageBytes=%d readCacheBytes=%d limit=%d%n",
        dataPages, mapPages, pageBytes, readCacheBytes, POSITION_LIMIT);
  }

  @Benchmark
  public long browseRecords() {
    long count = 0;
    long checksum = 0;
    var pages = storage.browseCollection(collectionId, true, reader);
    while (pages.hasNext()) {
      for (var entry : pages.next()) {
        checksum += entry.collectionPosition() + entry.buffer().buffer()[0];
        count++;
      }
    }
    checkCount(count);
    return checksum;
  }

  @Benchmark
  public long scanPositions() throws IOException {
    long count = 0;
    long checksum = 0;
    var positions = collection.ceilingPositions(new PhysicalPosition(0), POSITION_LIMIT, reader);
    while (positions.length != 0) {
      for (var position : positions) {
        checksum += position.collectionPosition;
      }
      count += positions.length;
      var last = positions[positions.length - 1];
      positions = collection.higherPositions(last, POSITION_LIMIT, reader);
    }
    checkCount(count);
    return checksum;
  }

  private void checkCount(long count) {
    if (count != recordCount) {
      throw new IllegalStateException("Expected " + recordCount + " records but scanned " + count);
    }
  }

  @TearDown(Level.Trial)
  public void close() throws IOException {
    try {
      if (session != null) {
        session.close();
      }
    } finally {
      try {
        if (instance != null) {
          instance.close();
        }
      } finally {
        if (directory != null) {
          try (var paths = Files.walk(directory)) {
            for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
              Files.delete(path);
            }
          }
        }
        directory = null;
      }
    }
  }
}
