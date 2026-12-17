package com.jetbrains.youtrackdb.benchmarks.manual;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YouTrackDB;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.api.gremlin.embedded.YTDBElement;
import com.jetbrains.youtrackdb.internal.core.db.record.record.Edge;
import com.jetbrains.youtrackdb.internal.core.db.record.record.Entity;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.db.record.record.Vertex;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBEdgeImpl;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBElementImpl;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraphInternal;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBVertexImpl;
import com.sun.management.HotSpotDiagnosticMXBean;
import java.lang.management.ManagementFactory;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;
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
import org.openjdk.jmh.infra.Blackhole;
import org.openjdk.jmh.infra.ThreadParams;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class ElementPropertyReadBenchmark {

  static final int FIRST_VALUE = 2;
  // The trailing space misses the fast check but is valid after the name is trimmed.
  static final String LATE_KEY = "name ";
  private static final int WARMUP_CALLS = 20_000;

  public enum Kind {
    VERTEX, EDGE
  }

  public enum Path {
    DIRECT, VALID_HOLDER, RID_BUILT
  }

  @State(Scope.Benchmark)
  public static class Fixture implements AutoCloseable {

    @Param({"VERTEX", "EDGE"})
    public Kind kind;

    @Param({"1", "96", "262144"})
    public int size;

    private final ReentrantReadWriteLock lifetime = new ReentrantReadWriteLock();
    private java.nio.file.Path directory;
    private YouTrackDB database;
    YTDBGraphInternal graph;
    RID[] ids;
    YTDBElement[] shared;
    YTDBElement[] fromRid;
    Entity[] own;
    long[] steadyReaders;

    @Setup(Level.Trial)
    public void setup(BenchmarkParams params) throws Exception {
      steadyReaders = new long[params.getThreads()];
      seed();
    }

    void seed() throws Exception {
      // Give each trial its own in-memory manager, even when fixtures overlap.
      directory = Files.createTempDirectory("property-read-");
      try {
        database = YourTracks.instance(directory);
        database.create("propertyRead", DatabaseType.MEMORY, "bench", "bench", "admin");
        graph = (YTDBGraphInternal) database.openTraversal("propertyRead", "bench", "bench")
            .getGraph();
        ids = new RID[size];
        shared = new YTDBElement[size];
        own = new Entity[size];
        fromRid = new YTDBElement[size];
        for (int first = 0; first < size; first += 1024) {
          graph.tx().open();
          var endpoint = kind == Kind.EDGE ? graph.addVertex() : null;
          for (int i = first; i < Math.min(size, first + 1024); i++) {
            var element = kind == Kind.VERTEX ? graph.addVertex()
                : endpoint.addEdge("E", endpoint);
            element.property("name", i + FIRST_VALUE);
            var wrapper = (YTDBElementImpl) element;
            ids[i] = wrapper.id();
            own[i] = wrapper.getRawEntity();
            shared[i] = seeded(wrapper);
          }
          graph.tx().commit();
          for (int i = first; i < Math.min(size, first + 1024); i++) {
            fromRid[i] = wrap(ids[i]);
          }
        }
      } catch (Exception | Error failure) {
        try {
          close();
        } catch (Exception cleanup) {
          failure.addSuppressed(cleanup);
        }
        throw failure;
      }
    }

    YTDBElement seeded(YTDBElementImpl element) {
      return element;
    }

    YTDBElement wrap(RID id) {
      return kind == Kind.VERTEX ? new YTDBVertexImpl(graph, id) : new YTDBEdgeImpl(graph, id);
    }

    YTDBElement direct(Entity entity) {
      return kind == Kind.VERTEX ? new YTDBVertexImpl(graph, (Vertex) entity)
          : new YTDBEdgeImpl(graph, (Edge) entity);
    }

    void openIteration() {
      lifetime.readLock().lock();
      try {
        graph.tx().open();
      } catch (RuntimeException | Error failure) {
        lifetime.readLock().unlock();
        throw failure;
      }
    }

    void closeIteration() {
      try {
        graph.tx().rollback();
      } finally {
        lifetime.readLock().unlock();
      }
    }

    Reader startReader(YTDBElement element, boolean withRead) {
      var task = new FutureTask<>(() -> inTransaction(this, element, withRead));
      return new Reader(Thread.ofPlatform().daemon().name("property-read").start(task), task);
    }

    @TearDown(Level.Trial)
    @Override
    public void close() throws Exception {
      // JMH brings workers to teardown but does not wait for their rollback to finish.
      lifetime.writeLock().lock();
      try {
        try {
          if (steadyReaders != null && steadyReaders[0] != 0) {
            System.out.println("Property read worker IDs: " + Arrays.toString(steadyReaders));
          }
          if (graph != null) {
            graph.close();
          }
        } finally {
          try {
            if (database != null) {
              database.close();
            }
          } finally {
            Files.deleteIfExists(directory);
          }
        }
      } finally {
        lifetime.writeLock().unlock();
      }
    }
  }

  @State(Scope.Thread)
  public static class Steady {

    @Param({"DIRECT", "VALID_HOLDER", "RID_BUILT"})
    public Path path;

    YTDBElement[] elements;
    private int next;

    @Setup(Level.Trial)
    public void recordReader(Fixture fixture, ThreadParams params) {
      fixture.steadyReaders[params.getThreadIndex()] = Thread.currentThread().threadId();
      next = params.getThreadIndex() % fixture.size;
    }

    @Setup(Level.Iteration)
    public void open(Fixture fixture) {
      fixture.openIteration();
      try {
        prepareElements(fixture);
      } catch (RuntimeException | Error failure) {
        fixture.closeIteration();
        throw failure;
      }
    }

    private void prepareElements(Fixture fixture) {
      elements = switch (path) {
        case DIRECT -> new YTDBElement[fixture.size];
        case VALID_HOLDER -> fixture.shared;
        case RID_BUILT -> fixture.fromRid;
      };
      var session = fixture.graph.tx().getDatabaseSession();
      for (int i = 0; i < elements.length; i++) {
        if (path == Path.DIRECT) {
          elements[i] = fixture.direct(session.loadEntity(fixture.ids[i]));
        }
        read(elements[i]);
      }
    }

    @TearDown(Level.Iteration)
    public void close(Fixture fixture) {
      fixture.closeIteration();
    }

    YTDBElement nextElement() {
      var element = elements[next];
      if (++next == elements.length) {
        next = 0;
      }
      return element;
    }
  }

  @State(Scope.Benchmark)
  public static class LateFixture extends Fixture {

    @Override
    YTDBElement seeded(YTDBElementImpl element) {
      element.property(LATE_KEY, element.<Integer>value("name"));
      return element;
    }
  }

  @State(Scope.Thread)
  public static class LateSteady {

    @Param({"DIRECT", "VALID_HOLDER"})
    public Path path;

    final Steady steady = new Steady();

    @Setup(Level.Trial)
    public void recordReader(LateFixture fixture, ThreadParams params) {
      steady.path = path;
      steady.recordReader(fixture, params);
    }

    @Setup(Level.Iteration)
    public void open(LateFixture fixture) {
      steady.open(fixture);
      try {
        for (var element : steady.elements) {
          readLate(element);
        }
      } catch (RuntimeException | Error failure) {
        steady.close(fixture);
        throw failure;
      }
    }

    @TearDown(Level.Iteration)
    public void close(LateFixture fixture) {
      steady.close(fixture);
    }
  }

  @State(Scope.Thread)
  public static class Transactions {

    @Setup(Level.Trial)
    public void warmHolder(Fixture fixture) {
      inTransaction(fixture, true);
    }
  }

  @State(Scope.Thread)
  public static class FirstReadWarmup {

    @Setup(Level.Trial)
    public void warm(Fixture fixture) {
      // Repeated rollback leaves a stale holder in place for the scored transaction.
      int sum = 0;
      for (int i = 0; i < WARMUP_CALLS; i++) {
        sum += inTransaction(fixture, true);
      }
      if (sum != FIRST_VALUE * WARMUP_CALLS) {
        throw new IllegalStateException("Missing seeded property during first-read warmup");
      }
    }
  }

  @State(Scope.Thread)
  public static class OpenTransaction {

    @Setup(Level.Iteration)
    public void open(Fixture fixture) {
      fixture.openIteration();
    }

    @TearDown(Level.Iteration)
    public void close(Fixture fixture) {
      fixture.closeIteration();
    }
  }

  @FunctionalInterface
  interface CollectionWait {

    void await(Thread[] dead) throws InterruptedException;
  }

  @State(Scope.Thread)
  public static class Burst {

    @Param({"119"})
    public int burstThreads;

    YTDBElement afterBurst;
    YTDBElement baseline;

    @Setup(Level.Trial)
    public void warmCode(Fixture fixture) {
      // Run the timed loop on a separate wrapper so the burst retains its pending cleanup.
      var scratch = fixture.wrap((RID) fixture.shared[0].id());
      fixture.graph.tx().open();
      try {
        long sum = 0;
        for (int i = 0; i < WARMUP_CALLS; i++) {
          sum += readBurst(scratch, burstThreads);
        }
        if (sum != (long) FIRST_VALUE * WARMUP_CALLS * burstThreads) {
          throw new IllegalStateException("Missing seeded property during burst warmup");
        }
      } finally {
        fixture.graph.tx().rollback();
      }
    }

    @Setup(Level.Iteration)
    public void prepare(Fixture fixture) throws Exception {
      prepare(fixture, ElementPropertyReadBenchmark::awaitCollection);
    }

    void prepare(Fixture fixture, CollectionWait collectionWait) throws Exception {
      var dead = startBurst(fixture);
      var dump = System.getProperty("propertyRead.heapDump");
      if (dump != null) {
        // Keep the terminated threads reachable until the live heap dump finishes.
        ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class).dumpHeap(dump, true);
      }
      fixture.openIteration();
      try {
        read(afterBurst);
        read(baseline);
        collectionWait.await(dead);
      } catch (Exception | Error failure) {
        close(fixture);
        throw failure;
      }
    }

    private Thread[] startBurst(Fixture fixture) throws Exception {
      afterBurst = fixture.wrap(fixture.ids[0]);
      baseline = fixture.wrap(fixture.ids[0]);
      return seedBurst(fixture, afterBurst, burstThreads);
    }

    @TearDown(Level.Iteration)
    public void close(Fixture fixture) {
      fixture.closeIteration();
    }
  }

  @Benchmark
  public int steadyRead(Steady worker) {
    return read(worker.nextElement());
  }

  @Benchmark
  public int steadyLateNameRead(LateSteady worker) {
    return readLate(worker.steady.nextElement());
  }

  private static int readLate(YTDBElement element) {
    var property = element.<Integer>property(LATE_KEY);
    return property.isPresent() ? property.value() : -1;
  }

  @Benchmark
  @BenchmarkMode(Mode.SingleShotTime)
  public int firstReadInTransaction(
      Fixture fixture, FirstReadWarmup warm, OpenTransaction open) {
    return read(fixture.shared[0]);
  }

  @Benchmark
  @BenchmarkMode(Mode.SingleShotTime)
  public int firstReadControl(FirstReadWarmup warm, OpenTransaction open) {
    return 1;
  }

  @Benchmark
  public int oneReadPerTransaction(Fixture fixture, Transactions warm) {
    return inTransaction(fixture, true);
  }

  @Benchmark
  public int transactionControl(Fixture fixture, Transactions warm) {
    return inTransaction(fixture, false);
  }

  @Benchmark
  public long scanNewElements(Fixture fixture, OpenTransaction open, Blackhole sink) {
    long sum = 0;
    for (var id : fixture.ids) {
      var wrapper = fixture.wrap(id);
      sink.consume(wrapper);
      sum += read(wrapper);
    }
    return sum;
  }

  @Benchmark
  public void scanControl(Fixture fixture, OpenTransaction open, Blackhole sink) {
    for (var id : fixture.ids) {
      sink.consume(fixture.wrap(id));
    }
  }

  @Benchmark
  public int firstReadOnNewThread(Fixture fixture) throws Exception {
    return readOnNewThread(fixture, true);
  }

  @Benchmark
  public int newThreadControl(Fixture fixture) throws Exception {
    return readOnNewThread(fixture, false);
  }

  @Benchmark
  @Threads(1)
  @BenchmarkMode(Mode.SingleShotTime)
  public long burstCleanup(Burst burst) {
    return readBurst(burst.afterBurst, burst.burstThreads);
  }

  @Benchmark
  @Threads(1)
  @BenchmarkMode(Mode.SingleShotTime)
  public long burstCleanupControl(Burst burst) {
    return readBurst(burst.baseline, burst.burstThreads);
  }

  static long readBurst(YTDBElement element, int count) {
    long sum = 0;
    for (int i = 0; i < count; i++) {
      sum += read(element);
    }
    return sum;
  }

  record Reader(Thread thread, FutureTask<Integer> task) {

    int finish() throws Exception {
      try {
        thread.join();
        return task.get();
      } catch (InterruptedException failure) {
        // JMH discards an InterruptedException from a warmdown call and continues to teardown.
        // Fail with another type instead. Leave the daemon reader alone.
        throw new IllegalStateException("Interrupted while waiting for a reader thread", failure);
      }
    }
  }

  private static int readOnNewThread(Fixture fixture, boolean withRead) throws Exception {
    return fixture.startReader(fixture.shared[0], withRead).finish();
  }

  private static Thread[] seedBurst(Fixture fixture, YTDBElement element, int count)
      throws Exception {
    var readers = new Reader[count];
    for (int i = 0; i < count; i++) {
      readers[i] = fixture.startReader(element, true);
    }
    var dead = new Thread[count];
    for (int i = 0; i < count; i++) {
      if (readers[i].finish() != FIRST_VALUE) {
        throw new IllegalStateException("Missing seeded property");
      }
      dead[i] = readers[i].thread();
    }
    return dead;
  }

  private static void awaitCollection(Thread[] dead) throws InterruptedException {
    var queue = new ReferenceQueue<Thread>();
    var witnesses = Arrays.stream(dead).map(thread -> new WeakReference<>(thread, queue)).toList();
    Arrays.fill(dead, null);
    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    int remaining = witnesses.size();
    while (remaining != 0 && System.nanoTime() < deadline) {
      System.gc();
      if (queue.remove(25) != null) {
        remaining--;
      }
      while (queue.poll() != null) {
        remaining--;
      }
    }
    Reference.reachabilityFence(witnesses);
    if (remaining != 0) {
      throw new IllegalStateException("Garbage collector did not enqueue all thread witnesses");
    }
  }

  // JMH 1.37 CUSTOM executors expose a public (int, String) constructor.
  public static final class CollidingExecutor extends ThreadPoolExecutor {

    public CollidingExecutor(int threads, String prefix) {
      super(threads, threads, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
          runnable -> collidingThread(prefix, runnable));
    }

    private static Thread collidingThread(String prefix, Runnable runnable) {
      // Leave the low seven bits equal so a table indexed by those bits sees collisions.
      Thread thread;
      do {
        thread = Thread.ofPlatform().daemon().name(prefix).unstarted(runnable);
      } while (thread.threadId() <= 127 || (thread.threadId() & 127) != 0);
      return thread;
    }
  }

  static int inTransaction(Fixture fixture, boolean withRead) {
    return inTransaction(fixture, fixture.shared[0], withRead);
  }

  static int inTransaction(Fixture fixture, YTDBElement element, boolean withRead) {
    var tx = fixture.graph.tx();
    tx.open();
    try {
      return withRead ? read(element) : 1;
    } finally {
      tx.rollback();
    }
  }

  static int read(YTDBElement element) {
    var property = element.<Integer>property("name");
    return property.isPresent() ? property.value() : 0;
  }
}
