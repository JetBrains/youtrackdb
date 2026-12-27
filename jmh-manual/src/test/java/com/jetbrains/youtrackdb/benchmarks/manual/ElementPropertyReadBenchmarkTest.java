package com.jetbrains.youtrackdb.benchmarks.manual;

import static com.jetbrains.youtrackdb.benchmarks.manual.ElementPropertyReadBenchmark.FIRST_VALUE;
import static com.jetbrains.youtrackdb.benchmarks.manual.ElementPropertyReadBenchmark.LATE_KEY;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.jetbrains.youtrackdb.api.exception.RecordNotFoundException;
import com.jetbrains.youtrackdb.api.gremlin.embedded.YTDBEdge;
import com.jetbrains.youtrackdb.api.gremlin.embedded.YTDBElement;
import com.jetbrains.youtrackdb.api.gremlin.embedded.YTDBProperty;
import com.jetbrains.youtrackdb.api.gremlin.embedded.YTDBVertex;
import com.jetbrains.youtrackdb.api.gremlin.embedded.YTDBVertexProperty;
import com.jetbrains.youtrackdb.benchmarks.manual.ElementPropertyReadBenchmark.Burst;
import com.jetbrains.youtrackdb.benchmarks.manual.ElementPropertyReadBenchmark.CollidingExecutor;
import com.jetbrains.youtrackdb.benchmarks.manual.ElementPropertyReadBenchmark.FirstReadWarmup;
import com.jetbrains.youtrackdb.benchmarks.manual.ElementPropertyReadBenchmark.Fixture;
import com.jetbrains.youtrackdb.benchmarks.manual.ElementPropertyReadBenchmark.Kind;
import com.jetbrains.youtrackdb.benchmarks.manual.ElementPropertyReadBenchmark.LateFixture;
import com.jetbrains.youtrackdb.benchmarks.manual.ElementPropertyReadBenchmark.LateSteady;
import com.jetbrains.youtrackdb.benchmarks.manual.ElementPropertyReadBenchmark.OpenTransaction;
import com.jetbrains.youtrackdb.benchmarks.manual.ElementPropertyReadBenchmark.Path;
import com.jetbrains.youtrackdb.benchmarks.manual.ElementPropertyReadBenchmark.Reader;
import com.jetbrains.youtrackdb.benchmarks.manual.ElementPropertyReadBenchmark.Steady;
import com.jetbrains.youtrackdb.benchmarks.manual.ElementPropertyReadBenchmark.Transactions;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.record.record.Entity;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RecordHook;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBElementImpl;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaShared;
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.tinkerpop.gremlin.structure.Edge;
import org.apache.tinkerpop.gremlin.structure.Element;
import org.apache.tinkerpop.gremlin.structure.Property;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.structure.VertexProperty;
import org.junit.Test;
import org.junit.function.ThrowingRunnable;
import org.openjdk.jmh.infra.BenchmarkParams;
import org.openjdk.jmh.infra.Blackhole;
import org.openjdk.jmh.infra.ThreadParams;

public class ElementPropertyReadBenchmarkTest {

  private static final List<Shape> SHAPES = List.of(
      new Shape(Kind.VERTEX, 1), new Shape(Kind.VERTEX, 3),
      new Shape(Kind.EDGE, 1), new Shape(Kind.EDGE, 3));
  private static final int BURST_THREADS = 119;
  private static final int REDIRECT_VALUE = FIRST_VALUE + 3;

  private final ElementPropertyReadBenchmark benchmark = new ElementPropertyReadBenchmark();

  @Test
  public void lateNameSteadyReadsReturnPresentValuesWithoutReloadingOwners() throws Exception {
    assertNull("The legacy validator must accept the benchmark key",
        SchemaShared.checkPropertyNameIfValid(LATE_KEY));
    var commonName = EntityImpl.class.getDeclaredMethod("isCommonPropertyName", String.class);
    commonName.setAccessible(true);
    assertEquals("The benchmark key must miss the fast name check",
        Boolean.FALSE, commonName.invoke(null, LATE_KEY));
    assertEquals("The benchmark key must pass the fast name check up to its final character",
        Boolean.TRUE, commonName.invoke(null, LATE_KEY.substring(0, LATE_KEY.length() - 1)));

    var expectedKey = "name ";
    for (var shape : SHAPES) {
      try (var fixture = new LateFixture()) {
        setup(fixture, shape, 1);
        for (var path : List.of(Path.DIRECT, Path.VALID_HOLDER)) {
          var worker = new LateSteady();
          worker.path = path;
          worker.recordReader(fixture, new ThreadParams(0, 1, 0, 1, 0, 1, 0, 1, 0, 1));
          assertEquals(Thread.currentThread().threadId(), fixture.steadyReaders[0]);
          worker.open(fixture);
          try {
            var session = fixture.graph.tx().getDatabaseSession();
            var loads = recordLoads(session);
            var recorder = new CountingFixture();
            for (int i = 0; i < fixture.size; i++) {
              var owner = worker.steady.elements[i];
              assertEquals(path == Path.VALID_HOLDER, owner == fixture.shared[i]);
              assertTrue(fixture.own[i].isNotBound(session));
              var loaded = cached(session, owner);
              assertNotNull(loaded);
              assertFalse(loaded.isNotBound(session));
              assertSame(loaded, raw(owner));
              assertTrue(owner.property(expectedKey).isPresent());
              var observed = recorder.record(owner);
              worker.steady.elements[i] = observed;
              try {
                loads.clear();
                assertEquals(FIRST_VALUE + i, benchmark.steadyLateNameRead(worker));
                assertNoWarmLoads("Steady late-name read " + path, loads);
                recorder.assertReadsForKey("Steady late-name read", null, expectedKey,
                    reads(observed, 1));
                assertSame(loaded, raw(owner));
              } finally {
                worker.steady.elements[i] = owner;
              }
            }
          } finally {
            worker.close(fixture);
          }
        }
      }
    }
  }

  @Test
  public void steadyReadsVisitEveryElementAndReuseTheBoundEntity() throws Exception {
    for (var shape : SHAPES) {
      var directEntities = new IdentityHashMap<YTDBElement, Entity>();
      var ridWrappers = new IdentityHashMap<YTDBElement, RID>();
      try (var fixture = new CountingFixture() {
        @Override
        YTDBElement direct(Entity entity) {
          var wrapper = super.direct(entity);
          directEntities.put(wrapper, entity);
          return wrapper;
        }

        @Override
        YTDBElement wrap(RID id) {
          var wrapper = super.wrap(id);
          ridWrappers.put(wrapper, id);
          return wrapper;
        }
      }) {
        setup(fixture, shape, 1);
        for (var path : Path.values()) {
          var worker = new Steady();
          worker.path = path;
          recordReader(fixture, worker, 0);
          worker.open(fixture);
          try {
            var session = fixture.graph.tx().getDatabaseSession();
            var loads = recordLoads(session);
            for (int i = 0; i < fixture.size; i++) {
              var element = worker.elements[i];
              assertTrue(fixture.own[i].isNotBound(session));
              var loaded = cached(session, element);
              assertNotNull("Steady setup must load the entity before measurement: " + path,
                  loaded);
              assertNotSame(fixture.own[i], loaded);
              assertFalse(loaded.isNotBound(session));
              switch (path) {
                case DIRECT -> {
                  assertFalse("DIRECT must not come from the RID factory",
                      ridWrappers.containsKey(element));
                  assertSame(loaded, directEntities.get(element));
                  assertSame(session.loadEntity((RID) element.id()), loaded);
                }
                case VALID_HOLDER -> assertSame(fixture.shared[i], element);
                case RID_BUILT -> assertSame(fixture.fromRid[i], element);
              }
              fixture.resetCalls();
              loads.clear();
              assertEquals(i + FIRST_VALUE, benchmark.steadyRead(worker));
              assertNoWarmLoads("Steady read " + path, loads);
              fixture.assertReads("Steady read", reads(element, 1));
              assertSame(loaded, raw(element));
            }
            for (int offset = fixture.size; offset <= 2 * fixture.size; offset++) {
              int i = offset % fixture.size;
              loads.clear();
              assertEquals(i + FIRST_VALUE, benchmark.steadyRead(worker));
              assertNoWarmLoads("Steady read " + path, loads);
              fixture.assertReads("Steady read after wrapping to the start",
                  reads(worker.elements[i], 1));
            }
          } finally {
            worker.close(fixture);
          }
        }
      }
    }
  }

  @Test
  public void simultaneousReadersShareFallbackWrappersButResolveSeparateSessionEntities()
      throws Exception {
    for (var shape : SHAPES) {
      try (var fixture = new CountingFixture(); var pool = Executors.newFixedThreadPool(2)) {
        setup(fixture, shape, 2);
        for (var path : Path.values()) {
          // Start observation only after both workers prime their own session.
          var ready = new CyclicBarrier(2, fixture::resetCalls);
          var left = pool.submit(() -> readSteady(fixture, path, 0, ready));
          var right = pool.submit(() -> readSteady(fixture, path, 1, ready));
          var first = left.get(10, TimeUnit.SECONDS);
          var second = right.get(10, TimeUnit.SECONDS);
          assertNotSame(first.loaded(), second.loaded());
          for (int i = 0; i < fixture.size; i++) {
            if (path == Path.DIRECT) {
              assertNotSame(first.elements()[i], second.elements()[i]);
            } else {
              assertSame(first.elements()[i], second.elements()[i]);
            }
          }
          // Calls from a thread other than either worker must not escape the per-call checks.
          fixture.assertReads("Simultaneous steady reads " + path);
        }
      }
    }
  }

  private SteadyReads readSteady(CountingFixture fixture, Path path, int index, CyclicBarrier ready)
      throws Exception {
    var worker = new Steady();
    worker.path = path;
    recordReader(fixture, worker, index);
    worker.open(fixture);
    try {
      var session = fixture.graph.tx().getDatabaseSession();
      var loads = recordLoads(session);
      var loaded = new Entity[fixture.size];
      for (int i = 0; i < fixture.size; i++) {
        var element = worker.elements[i];
        if (path == Path.VALID_HOLDER) {
          assertSame(fixture.shared[i], element);
        }
        assertTrue(fixture.own[i].isNotBound(session));
        loaded[i] = cached(session, element);
        assertNotNull("Each reader must prime its holder", loaded[i]);
        assertFalse(loaded[i].isNotBound(session));
      }
      ready.await(5, TimeUnit.SECONDS);
      for (int offset = 0; offset <= 2 * fixture.size; offset++) {
        int i = (index + offset) % fixture.size;
        assertEquals(i + FIRST_VALUE, benchmark.steadyRead(worker));
        var operation = "Simultaneous steady read " + path + ", worker " + index;
        assertNoWarmLoads(operation, loads);
        fixture.assertReads(operation, Thread.currentThread(), reads(worker.elements[i], 1));
        assertSame(loaded[i], raw(worker.elements[i]));
      }
      return new SteadyReads(worker.elements, loaded[0]);
    } finally {
      worker.close(fixture);
    }
  }

  private static void recordReader(Fixture fixture, Steady worker, int index) {
    int count = fixture.steadyReaders.length;
    worker.recordReader(fixture, new ThreadParams(index, count, 0, 1, 0, 1,
        index, count, index, count));
    assertEquals(Thread.currentThread().threadId(), fixture.steadyReaders[index]);
  }

  private record SteadyReads(YTDBElement[] elements, Entity loaded) {
  }

  @Test
  public void firstReadReplacesTheUnloadedEntityAndTransactionMethodsAlwaysClose()
      throws Exception {
    for (var shape : SHAPES) {
      try (var fixture = fixture(shape)) {
        var firstWarmup = new FirstReadWarmup();
        var warm = new Transactions();
        var open = new OpenTransaction();
        // Keep an entity from an earlier transaction for the stale-holder check.
        fixture.openIteration();
        Entity previous;
        try {
          previous = raw(fixture.shared[0]);
        } finally {
          fixture.closeIteration();
        }
        firstWarmup.warm(fixture);
        fixture.assertSetupReads("First-read warmup", 20_000);
        open.open(fixture);
        try {
          var session = fixture.graph.tx().getDatabaseSession();
          assertTrue(previous.isNotBound(session));
          assertTrue(fixture.own[0].isNotBound(session));
          assertNull(cached(session, fixture.shared[0]));
          var loads = recordLoads(session);
          fixture.resetCalls();
          assertEquals("First-read control returns its sentinel",
              1, benchmark.firstReadControl(firstWarmup, open));
          fixture.assertControl("First-read control");
          assertResolutions("First-read control", loads, List.of());
          for (var id : fixture.ids) {
            assertNull("First-read control must not load a record",
                session.getLocalCache().findRecord(id));
          }
          assertEquals("First read must return the property",
              FIRST_VALUE, benchmark.firstReadInTransaction(fixture, firstWarmup, open));
          fixture.assertReads("First read in transaction", reads(fixture.shared[0], 1));
          assertResolutions("First read in transaction", loads, List.of(fixture.ids[0]));
          var reloaded = cached(session, fixture.shared[0]);
          assertNotNull("Measured read must load the record", reloaded);
          assertNotSame(previous, reloaded);
          assertFalse(reloaded.isNotBound(session));
          assertSame(reloaded, raw(fixture.shared[0]));
        } finally {
          open.close(fixture);
        }
        warm.warmHolder(fixture);
        fixture.assertSetupReads("Transaction warmup", 1);
        assertEquals("Per-transaction read must return the property",
            FIRST_VALUE, benchmark.oneReadPerTransaction(fixture, warm));
        fixture.assertReads("Per-transaction read", reads(fixture.shared[0], 1));
        assertFalse(fixture.graph.tx().isOpen());
        assertTransactionControl(fixture, warm);
        removeSeededRecords(fixture);
        assertControlWithoutSeededRecords("Transaction control",
            () -> assertTransactionControl(fixture, warm));
        // The measured method must now fail. This proves that the removal exposes a read.
        assertThrows(RecordNotFoundException.class,
            () -> benchmark.oneReadPerTransaction(fixture, warm));
        assertFalse(fixture.graph.tx().isOpen());
      }
    }
  }

  private void assertTransactionControl(CountingFixture fixture, Transactions warm) {
    assertEquals(1, benchmark.transactionControl(fixture, warm));
    fixture.assertControl("Transaction control");
    assertFalse(fixture.graph.tx().isOpen());
  }

  private static void assertControlWithoutSeededRecords(String control, ThrowingRunnable run) {
    try {
      run.run();
    } catch (Throwable failure) {
      throw new AssertionError(control + " must not access a seeded record: "
          + "it failed after all seeded records were removed", failure);
    }
  }

  @Test
  public void eachScanBuildsNewWrappersFromTheSeededIdentifiers() throws Exception {
    var sink = new Blackhole("Today's password is swordfish. I understand instantiating "
        + "Blackholes directly is dangerous.");
    var shapes = new ArrayList<>(SHAPES);
    for (var kind : Kind.values()) {
      shapes.add(new Shape(kind, 96));
    }
    for (var shape : shapes) {
      var observed = new ArrayList<YTDBElement>();
      var redirect = new AtomicReference<RID>();
      try (var fixture = new CountingFixture() {
        @Override
        YTDBElement wrap(RID id) {
          var target = redirect.get();
          var wrapper = super.wrap(target == null ? id : target);
          observed.add(wrapper);
          return wrapper;
        }
      }) {
        setup(fixture, shape, 1);
        var redirectId = seedRedirect(fixture);
        var open = new OpenTransaction();
        open.open(fixture);
        try {
          var session = fixture.graph.tx().getDatabaseSession();
          var loads = recordLoads(session);
          observed.clear();
          benchmark.scanControl(fixture, open, sink);
          assertEquals(fixture.size, observed.size());
          assertResolutions("Scan control", loads, List.of());
          fixture.assertControl("Scan control");
          for (int i = 0; i < fixture.size; i++) {
            assertEquals(fixture.shared[i].id(), observed.get(i).id());
            assertNotSame(fixture.fromRid[i], observed.get(i));
            assertNull("Scan control must not load the record", cached(session, observed.get(i)));
          }
          fixture.resetCalls();
          observed.clear();
          long expectedSum = (long) fixture.size * (2L * FIRST_VALUE + fixture.size - 1) / 2;
          // Each new wrapper resolves its RID once, even when the session already has the entity.
          for (int scan = 0; scan < 2; scan++) {
            assertEquals(expectedSum, benchmark.scanNewElements(fixture, open, sink));
            assertResolutions("New element scan " + (scan + 1), loads, List.of(fixture.ids));
          }
          assertEquals(2 * fixture.size, observed.size());
          fixture.assertReads("Two scans", observed.stream()
              .map(wrapper -> reads(wrapper, 1)).toArray(Reads[]::new));
          for (int i = 0; i < fixture.size; i++) {
            var first = observed.get(i);
            var second = observed.get(fixture.size + i);
            assertEquals(fixture.shared[i].id(), first.id());
            assertEquals(first.id(), second.id());
            assertNotSame(fixture.shared[i], first);
            assertNotSame(fixture.fromRid[i], first);
            assertNotSame(first, second);
            assertTrue(fixture.own[i].isNotBound(session));
            assertNotSame(fixture.own[i], raw(first));
            assertSame(raw(first), raw(second));
          }
          // Only a read of the newly built wrappers can return the redirected values.
          redirect.set(redirectId);
          fixture.resetCalls();
          observed.clear();
          loads.clear();
          assertEquals("Scan must read the wrappers returned by the RID factory",
              (long) fixture.size * REDIRECT_VALUE, benchmark.scanNewElements(fixture, open, sink));
          assertResolutions("Redirected scan", loads,
              Collections.nCopies(fixture.size, redirectId));
          fixture.assertReads("Redirected scan", observed.stream()
              .map(wrapper -> reads(wrapper, 1)).toArray(Reads[]::new));
        } finally {
          open.close(fixture);
        }
      }
    }
  }

  private static RID seedRedirect(Fixture fixture) {
    // Use a separate target so the redirect tests even a single-element scan.
    var tx = fixture.graph.tx();
    tx.open();
    var vertex = fixture.graph.addVertex();
    YTDBElement target = fixture.kind == Kind.VERTEX ? vertex : vertex.addEdge("E", vertex);
    target.property("name", REDIRECT_VALUE);
    var id = (RID) target.id();
    tx.commit();
    return id;
  }

  @Test
  public void lifecycleWorkUsesNewTerminatedThreadsWithoutDependingOnCollection() throws Exception {
    for (var shape : SHAPES) {
      try (var fixture = fixture(shape)) {
        var readers = fixture.readers;
        var element = fixture.shared[0];
        assertEquals("New-thread read must return the property",
            FIRST_VALUE, benchmark.firstReadOnNewThread(fixture));
        var first = readers.getLast();
        fixture.assertReads("First read on a new thread", reads(element, first.thread(), 1));
        assertEquals(FIRST_VALUE, benchmark.firstReadOnNewThread(fixture));
        var second = readers.getLast();
        fixture.assertReads("Repeated first read on a new thread",
            reads(element, second.thread(), 1));
        assertEquals(2, readers.size());
        assertNotSame(first.thread(), second.thread());
        var burst = new Burst();
        burst.burstThreads = BURST_THREADS;
        fixture.warmBurst(burst);
        var terminated = new AtomicReference<Thread[]>();
        burst.prepare(fixture, dead -> {
          // Each helper thread reads once. Setup then primes both wrappers on this thread.
          var expected = new ArrayList<Reads>();
          for (var thread : dead) {
            expected.add(reads(burst.afterBurst, thread, 1));
          }
          expected.add(reads(burst.afterBurst, 1));
          expected.add(reads(burst.baseline, 1));
          fixture.assertReads("Burst preparation", expected.toArray(Reads[]::new));
          terminated.set(dead);
        });
        try {
          var dead = terminated.get();
          assertNotNull("Burst preparation must reach the collection wait", dead);
          assertEquals(BURST_THREADS, dead.length);
          assertEquals(2 + BURST_THREADS, readers.size());
          for (int i = 0; i < dead.length; i++) {
            assertSame("The collection wait must receive the burst readers",
                readers.get(2 + i).thread(), dead[i]);
          }
          assertEquals(element.id(), burst.afterBurst.id());
          assertEquals(burst.afterBurst.id(), burst.baseline.id());
          assertNotSame(burst.afterBurst, burst.baseline);
          assertEquals(BURST_THREADS,
              Arrays.stream(dead).mapToLong(Thread::threadId).distinct().count());
          for (var thread : dead) {
            assertEquals(Thread.State.TERMINATED, thread.getState());
            assertNotSame(first.thread(), thread);
            assertNotSame(second.thread(), thread);
          }
          var session = fixture.graph.tx().getDatabaseSession();
          assertTrue(fixture.own[0].isNotBound(session));
          var resolved = cached(session, burst.afterBurst);
          assertNotNull("Burst setup must load the measured record", resolved);
          var loads = recordLoads(session);
          fixture.resetCalls();
          assertEquals((long) BURST_THREADS * FIRST_VALUE, benchmark.burstCleanup(burst));
          fixture.assertReads("Burst cleanup", reads(burst.afterBurst, BURST_THREADS));
          assertNoWarmLoads("Burst cleanup", loads);
          assertEquals((long) BURST_THREADS * FIRST_VALUE, benchmark.burstCleanupControl(burst));
          fixture.assertReads("Burst cleanup control", reads(burst.baseline, BURST_THREADS));
          assertNoWarmLoads("Burst cleanup control", loads);
          assertSame(resolved, raw(burst.afterBurst));
          assertSame(resolved, raw(burst.baseline));
          assertFalse(resolved.isNotBound(session));
        } finally {
          burst.close(fixture);
        }

        assertNewThreadControl(fixture);
        removeSeededRecords(fixture);
        assertControlWithoutSeededRecords("New-thread control",
            () -> assertNewThreadControl(fixture));
        // The measured method must now fail. This proves that the removal exposes a read.
        var failure = assertThrows(ExecutionException.class,
            () -> benchmark.firstReadOnNewThread(fixture));
        assertTrue(failure.getCause() instanceof RecordNotFoundException);
      }
    }
  }

  private void assertNewThreadControl(CountingFixture fixture) throws Exception {
    var readers = fixture.readers;
    int previous = readers.size();
    assertEquals(1, benchmark.newThreadControl(fixture));
    fixture.assertControl("New-thread control");
    assertEquals("New-thread control must start a fresh reader", previous + 1, readers.size());
    var control = readers.getLast().thread();
    assertEquals(Thread.State.TERMINATED, control.getState());
    assertTrue(
        readers.subList(0, previous).stream().noneMatch(reader -> reader.thread() == control));
  }

  @Test
  public void interruptedWorkerFailsAtOnceAndLeavesTheReaderAlone() throws Exception {
    // A JMH timeout interrupts a worker that waits for a reader. JMH discards an
    // InterruptedException from a warmdown call, so the wait must fail with another type.
    // The worker must neither wait for the reader nor interrupt it.
    for (var shape : SHAPES) {
      assertInterruptedWorker(shape, false);
      assertInterruptedWorker(shape, true);
    }
  }

  private void assertInterruptedWorker(Shape shape, boolean burstSetup) throws Exception {
    var release = new CountDownLatch(1);
    var readerInterrupted = new AtomicBoolean();
    var children = new ArrayList<Thread>();
    try (var fixture = new Fixture() {
      @Override
      Reader startReader(YTDBElement element, boolean withRead) {
        var task = new FutureTask<>(() -> {
          try {
            // Bound the stall so that a worker that waits for the reader cannot hang the test.
            release.await(10, TimeUnit.SECONDS);
          } catch (InterruptedException interrupt) {
            readerInterrupted.set(true);
          }
          return FIRST_VALUE;
        });
        children.add(Thread.ofPlatform().daemon().start(task));
        Thread.currentThread().interrupt();
        return new Reader(children.getLast(), task);
      }
    }) {
      seed(fixture, shape);
      boolean readerAlive;
      try {
        var failure = assertThrows(IllegalStateException.class, () -> {
          if (burstSetup) {
            var burst = new Burst();
            burst.burstThreads = 2;
            burst.prepare(fixture, dead -> {
            });
            burst.close(fixture);
          } else {
            benchmark.firstReadOnNewThread(fixture);
          }
        });
        assertTrue(failure.getCause() instanceof InterruptedException);
        readerAlive = children.getFirst().isAlive();
      } finally {
        Thread.interrupted();
        release.countDown();
      }
      for (var child : children) {
        child.join();
      }
      assertTrue("The worker must not wait for the reader", readerAlive);
      assertFalse("The worker must not interrupt the reader", readerInterrupted.get());
    }
  }

  @Test
  public void overlappingFixturesDoNotShareTheDatabaseManager() throws Exception {
    for (var shape : SHAPES) {
      var otherKind = shape.kind() == Kind.EDGE ? Kind.VERTEX : Kind.EDGE;
      try (var right = fixture(shape)) {
        try (var left = fixture(new Shape(otherKind, shape.size()))) {
          poisonIntegerRead(left);
          assertFirstReadOnNewThread(right);
        }
        assertFirstReadOnNewThread(right);
      }
    }
  }

  private void assertFirstReadOnNewThread(CountingFixture fixture) throws Exception {
    assertEquals(FIRST_VALUE, benchmark.firstReadOnNewThread(fixture));
    fixture.assertReads("New-thread read in overlapping fixtures",
        reads(fixture.shared[0], fixture.readers.getLast().thread(), 1));
  }

  @Test
  public void recorderPreservesPublicTypesAndRoutesPropertyOwnersBackToTheSameProxy()
      throws Exception {
    for (var shape : SHAPES) {
      try (var fixture = fixture(shape)) {
        var open = new OpenTransaction();
        open.open(fixture);
        try {
          var proxy = fixture.shared[0];
          var delegate = (YTDBElement) unwrap(proxy);
          assertEquals(shape.kind() == Kind.VERTEX, proxy instanceof YTDBVertex);
          assertEquals(shape.kind() == Kind.VERTEX, proxy instanceof Vertex);
          assertEquals(shape.kind() == Kind.EDGE, proxy instanceof YTDBEdge);
          assertEquals(shape.kind() == Kind.EDGE, proxy instanceof Edge);
          assertSamePresentation(delegate, proxy);

          var property = proxy.<Integer>property("name");
          assertTrue(property.isPresent());
          assertEquals(FIRST_VALUE, property.value().intValue());
          assertEquals(shape.kind() == Kind.VERTEX, property instanceof YTDBVertexProperty);
          assertEquals(shape.kind() == Kind.VERTEX, property instanceof VertexProperty);
          assertSame(proxy, property.element());
          assertSame(proxy, proxy.properties("name").next().element());
          assertSamePresentation(delegate.property("name"), property);

          fixture.resetCalls();
          assertEquals(FIRST_VALUE, property.element().<Integer>value("name").intValue());
          assertThrows(AssertionError.class, () -> fixture.assertReads("Property owner"));
        } finally {
          open.close(fixture);
        }
      }
    }
  }

  private static void assertSamePresentation(Object delegate, Object proxy) {
    assertEquals(delegate, proxy);
    assertEquals(proxy, delegate);
    assertEquals(proxy.hashCode(), delegate.hashCode());
    assertEquals(proxy.toString(), delegate.toString());
  }

  @Test
  public void customWorkersHaveDistinctHighIdsWithIdenticalLowBits() throws Exception {
    try (var pool = new CollidingExecutor(4, "test")) {
      var barrier = new CyclicBarrier(4);
      var results = new ArrayList<Future<Long>>();
      for (int i = 0; i < 4; i++) {
        results.add(pool.submit(() -> {
          barrier.await(5, TimeUnit.SECONDS);
          return Thread.currentThread().threadId();
        }));
      }
      var ids = new HashSet<Long>();
      for (var result : results) {
        long id = result.get(10, TimeUnit.SECONDS);
        assertTrue(id > 127);
        assertEquals(0L, id & 127);
        assertTrue(ids.add(id));
      }
    }
  }

  private static Entity cached(DatabaseSessionEmbedded session, YTDBElement element) {
    return (Entity) session.getLocalCache().findRecord((RID) element.id());
  }

  private static Entity raw(YTDBElement element) {
    var delegate = element instanceof YTDBElementImpl impl ? impl
        : ((WrapperCalls) Proxy.getInvocationHandler(element)).delegate;
    return delegate.getRawEntity();
  }

  private static List<RID> recordLoads(DatabaseSessionEmbedded session) {
    // The session reports record resolutions to its hooks, including cache hits.
    // The session drops the hooks when the pooled session closes.
    var loads = new ArrayList<RID>();
    session.registerHook((type, record) -> {
      if (type == RecordHook.TYPE.READ) {
        loads.add(record.getIdentity());
      }
    });
    return loads;
  }

  private static void assertNoWarmLoads(String operation, List<RID> loads) {
    assertEquals(operation + " must not resolve a record. This check assumes that a timed "
        + "warm read does not call the session to resolve its entity.", List.of(), loads);
  }

  private static void assertResolutions(String operation, List<RID> loads, List<RID> expected) {
    assertEquals(operation + " must resolve exactly the expected records. This check assumes "
        + "the session fires a READ hook for each resolution, even on cache hits.", expected,
        loads);
    loads.clear();
  }

  private record Reads(YTDBElement wrapper, Thread thread, int count) {
  }

  private static Reads reads(YTDBElement wrapper, int count) {
    return new Reads(wrapper, Thread.currentThread(), count);
  }

  private static Reads reads(YTDBElement wrapper, Thread thread, int count) {
    return new Reads(wrapper, thread, count);
  }

  private record Call(YTDBElement wrapper, Thread thread, String method, Object key, Call source) {
  }

  private static class CountingFixture extends Fixture {

    final List<Reader> readers = new ArrayList<>();
    private final List<Call> calls = Collections.synchronizedList(new ArrayList<>());
    private int burstWarmupWrappers = -1;

    @Override
    YTDBElement seeded(YTDBElementImpl element) {
      return record(super.seeded(element));
    }

    @Override
    YTDBElement wrap(RID id) {
      var wrapper = super.wrap(id);
      if (burstWarmupWrappers >= 0) {
        burstWarmupWrappers++;
        return wrapper;
      }
      return record(wrapper);
    }

    @Override
    YTDBElement direct(Entity entity) {
      return record(super.direct(entity));
    }

    @Override
    Reader startReader(YTDBElement element, boolean withRead) {
      var reader = super.startReader(element, withRead);
      readers.add(reader);
      return reader;
    }

    private YTDBElement record(YTDBElement element) {
      return (YTDBElement) Proxy.newProxyInstance(YTDBElement.class.getClassLoader(),
          element.getClass().getInterfaces(), new WrapperCalls((YTDBElementImpl) element, calls));
    }

    void resetCalls() {
      calls.clear();
    }

    void warmBurst(Burst burst) {
      // The trial warmup uses a scratch wrapper. Do not retain its millions of calls.
      burstWarmupWrappers = 0;
      try {
        burst.warmCode(this);
        assertEquals("Burst warmup must use a scratch wrapper", 1, burstWarmupWrappers);
      } finally {
        burstWarmupWrappers = -1;
        resetCalls();
      }
    }

    void assertSetupReads(String operation, long count) {
      assertEquals(operation + " must read the seeded wrapper", count,
          takeCalls(null).stream().filter(call -> call.wrapper() == shared[0]
              && call.method().equals("property/1") && call.source() == null).count());
    }

    void assertControl(String operation) {
      for (var call : takeCalls(null)) {
        assertNull(operation + " must not call a property", call.source());
        assertEquals(operation + " may call only id() on a fixture wrapper", "id/0",
            call.method());
      }
    }

    private List<Call> takeCalls(Thread thread) {
      var selected = new ArrayList<Call>();
      synchronized (calls) {
        calls.removeIf(call -> {
          if (thread == null || call.thread() == thread) {
            selected.add(call);
            return true;
          }
          return false;
        });
      }
      return selected;
    }

    void assertReads(String operation, Reads... expected) {
      assertReads(operation, null, expected);
    }

    void assertReads(String operation, Thread thread, Reads... expected) {
      assertReadsForKey(operation, thread, "name", expected);
    }

    void assertReadsForKey(String operation, Thread thread, String key, Reads... expected) {
      // Distinct wrappers can have the same RID. Compare identities, not element equality.
      var actual = new IdentityHashMap<YTDBElement, Map<Thread, Integer>>();
      var propertyCalls = new IdentityHashMap<Call, List<String>>();
      for (var call : takeCalls(thread)) {
        var source = call.source();
        if (source != null) {
          var methods = propertyCalls.get(source);
          assertNotNull(operation + " called a property outside its read", methods);
          assertSame(operation + " called a property on a different thread",
              source.thread(), call.thread());
          methods.add(call.method());
        } else {
          assertEquals(operation + " may call only property(key) on a fixture wrapper",
              "property/1", call.method());
          assertEquals(operation + " must read the seeded property", key, call.key());
          actual.computeIfAbsent(call.wrapper(), wrapper -> new HashMap<>())
              .merge(call.thread(), 1, Integer::sum);
          propertyCalls.put(call, new ArrayList<>());
        }
      }
      propertyCalls.values().forEach(methods -> assertEquals(
          operation + " must call isPresent() and value() once on each returned property",
          List.of("isPresent/0", "value/0"), methods));
      var wanted = new IdentityHashMap<YTDBElement, Map<Thread, Integer>>();
      for (var reads : expected) {
        wanted.computeIfAbsent(reads.wrapper(), wrapper -> new HashMap<>())
            .merge(reads.thread(), reads.count(), Integer::sum);
      }
      assertEquals(operation + " read an unexpected set of wrappers",
          wanted.size(), actual.size());
      wanted.forEach((wrapper, threads) -> assertEquals(
          operation + " property reads by thread", threads, actual.get(wrapper)));
    }
  }

  private static final class WrapperCalls implements InvocationHandler {

    private final YTDBElementImpl delegate;
    private final List<Call> calls;

    private WrapperCalls(YTDBElementImpl delegate, List<Call> calls) {
      this.delegate = delegate;
      this.calls = calls;
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
      var signature = signature(method);
      var call = new Call((YTDBElement) proxy, Thread.currentThread(), signature,
          signature.equals("property/1") ? args[0] : null, null);
      calls.add(call);
      return recordProperties(invokeDelegate(delegate, method, args), delegate, (Element) proxy,
          calls, call);
    }
  }

  private static String signature(Method method) {
    return method.getName() + "/" + method.getParameterCount();
  }

  private record PropertyOwner(Property<?> delegate, Element owner, Element proxyOwner,
      List<Call> calls, Call source) implements InvocationHandler {

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
      calls.add(new Call(source.wrapper(), Thread.currentThread(), signature(method), null,
          source));
      var result = invokeDelegate(delegate, method, args);
      if (method.getName().equals("element") && result == owner) {
        return proxyOwner;
      }
      // A vertex property can itself own properties.
      return delegate instanceof Element element
          ? recordProperties(result, element, (Element) proxy, calls, source) : result;
    }
  }

  private static Object recordProperties(Object result, Element owner, Element proxyOwner,
      List<Call> calls, Call source) {
    if (result instanceof Property<?> property) {
      return recordProperty(property, owner, proxyOwner, calls, source);
    }
    if (result instanceof Iterator<?> iterator) {
      // Keep the iterator lazy and leave items that are not properties alone.
      return new Iterator<>() {
        @Override
        public boolean hasNext() {
          return iterator.hasNext();
        }

        @Override
        public Object next() {
          var item = iterator.next();
          return item instanceof Property<?> property
              ? recordProperty(property, owner, proxyOwner, calls, source) : item;
        }

        @Override
        public void remove() {
          iterator.remove();
        }
      };
    }
    return result;
  }

  private static Property<?> recordProperty(Property<?> property, Element owner,
      Element proxyOwner, List<Call> calls, Call source) {
    Class<?> type = switch (property) {
      case YTDBVertexProperty<?> ignored -> YTDBVertexProperty.class;
      case YTDBProperty<?> ignored -> YTDBProperty.class;
      case VertexProperty<?> ignored -> VertexProperty.class;
      default -> Property.class;
    };
    return (Property<?>) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
        new PropertyOwner(property, owner, proxyOwner, calls, source));
  }

  private static Object invokeDelegate(Object delegate, Method method, Object[] args)
      throws Throwable {
    try {
      if (args != null && args.length == 1 && method.getName().equals("equals")) {
        // Compare delegates so equality does not record calls on another proxy.
        args = new Object[] {unwrap(args[0])};
      }
      return method.invoke(delegate, args);
    } catch (InvocationTargetException failure) {
      throw failure.getCause();
    }
  }

  private static Object unwrap(Object object) {
    if (object != null && Proxy.isProxyClass(object.getClass())) {
      return switch (Proxy.getInvocationHandler(object)) {
        case WrapperCalls wrapper -> wrapper.delegate;
        case PropertyOwner property -> property.delegate();
        default -> object;
      };
    }
    return object;
  }

  private static void removeSeededRecords(CountingFixture fixture) {
    // New transactions cannot load the seeded records after this commit.
    fixture.graph.tx().open();
    for (var element : fixture.shared) {
      element.remove();
    }
    if (fixture.kind == Kind.EDGE) {
      // The self-loop endpoints are seeded records too. Remove them after the edges.
      fixture.graph.vertices().forEachRemaining(Vertex::remove);
    }
    fixture.graph.tx().commit();
    fixture.resetCalls();
  }

  private static void poisonIntegerRead(Fixture fixture) {
    // An accidental integer value read in a control must fail.
    fixture.graph.tx().open();
    fixture.shared[0].property("name", "not an integer");
    fixture.graph.tx().commit();
  }

  private static CountingFixture fixture(Shape shape) throws Exception {
    var fixture = new CountingFixture();
    setup(fixture, shape, 1);
    return fixture;
  }

  private static void setup(Fixture fixture, Shape shape, int threads) throws Exception {
    fixture.kind = shape.kind();
    fixture.size = shape.size();
    // Fixture setup only uses the JMH worker count.
    fixture.setup(new BenchmarkParams(null, null, true, threads, null, null, 0, 0, null, null,
        null, null, null, 1, null, null, null, null, null, null, null));
    assertEquals("Fixture setup must allocate a slot for each worker", threads,
        fixture.steadyReaders.length);
    assertEquals("Fixture must seed the requested size", shape.size(), fixture.ids.length);
  }

  private static void seed(Fixture fixture, Shape shape) throws Exception {
    fixture.kind = shape.kind();
    fixture.size = shape.size();
    fixture.seed();
    assertEquals("Fixture must seed the requested size", shape.size(), fixture.ids.length);
  }

  private record Shape(Kind kind, int size) {
  }
}
