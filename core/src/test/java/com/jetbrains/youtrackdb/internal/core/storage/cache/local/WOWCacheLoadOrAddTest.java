package com.jetbrains.youtrackdb.internal.core.storage.cache.local;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.LogRecordCollector;
import com.jetbrains.youtrackdb.internal.SequentialTest;
import com.jetbrains.youtrackdb.internal.common.collection.closabledictionary.ClosableLinkedContainer;
import com.jetbrains.youtrackdb.internal.common.concur.lock.ThreadInterruptedException;
import com.jetbrains.youtrackdb.internal.common.directmemory.ByteBufferPool;
import com.jetbrains.youtrackdb.internal.common.directmemory.DirectMemoryAllocator;
import com.jetbrains.youtrackdb.internal.common.directmemory.DirectMemoryAllocator.Intention;
import com.jetbrains.youtrackdb.internal.common.directmemory.PageFrame;
import com.jetbrains.youtrackdb.internal.common.directmemory.PageFramePool;
import com.jetbrains.youtrackdb.internal.common.types.ModifiableBoolean;
import com.jetbrains.youtrackdb.internal.core.config.ContextConfiguration;
import com.jetbrains.youtrackdb.internal.core.exception.StorageException;
import com.jetbrains.youtrackdb.internal.core.exception.WriteCacheException;
import com.jetbrains.youtrackdb.internal.core.storage.ChecksumMode;
import com.jetbrains.youtrackdb.internal.core.storage.cache.AbstractWriteCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.CachePointer;
import com.jetbrains.youtrackdb.internal.core.storage.cache.RecoveryPageContext;
import com.jetbrains.youtrackdb.internal.core.storage.cache.chm.LockFreeReadCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.doublewritelog.DoubleWriteLog;
import com.jetbrains.youtrackdb.internal.core.storage.cache.local.doublewritelog.DoubleWriteLogNoOP;
import com.jetbrains.youtrackdb.internal.core.storage.fs.AsyncFile;
import com.jetbrains.youtrackdb.internal.core.storage.fs.File;
import com.jetbrains.youtrackdb.internal.core.storage.fs.IOResult;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AtomicOperationIdGen;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileIdentity;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileNames;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileRole;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.base.DurablePage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.AtomicUnitEndRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.AtomicUnitStartRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.FileDeletedWALRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.LogSequenceNumber;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.PageAllocatedWALRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.TestPageOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.UpdatePageRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.WALChanges;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.WriteAheadLog;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.cas.CASDiskWriteAheadLog;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.common.WriteableWALRecord;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.AsynchronousFileChannel;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RunnableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;
import org.junit.experimental.categories.Category;
import org.junit.function.ThrowingRunnable;
import org.junit.rules.TestRule;
import org.junit.runner.Description;
import org.junit.runner.JUnitCore;
import org.junit.runner.Request;
import org.junit.runner.RunWith;
import org.junit.runner.notification.Failure;
import org.junit.runners.BlockJUnit4ClassRunner;
import org.junit.runners.model.FrameworkMethod;
import org.junit.runners.model.InitializationError;
import org.junit.runners.model.Statement;
import org.junit.runners.model.TestTimedOutException;
import org.mockito.AdditionalAnswers;
import org.mockito.Mockito;

/**
 * Disk-backed controls for ordinary WOWCache page loading, file lifecycle, and flush behavior.
 * Fixtures that simulate pending I/O do not submit real I/O against the observed buffers.
 */
// The fixture changes process-global file access flags.
@Category(SequentialTest.class)
@RunWith(WOWCacheLoadOrAddTest.FixtureRunner.class)
public class WOWCacheLoadOrAddTest {

  /** Applies each annotated body deadline where JUnit applies it, inside setup and teardown. */
  public static final class FixtureRunner extends BlockJUnit4ClassRunner {

    private final SharedFixtureGuard guard;

    public FixtureRunner(Class<?> type) throws InitializationError {
      this(type, sharedFixture);
    }

    private FixtureRunner(Class<?> type, SharedFixtureGuard guard) throws InitializationError {
      super(type);
      this.guard = guard;
    }

    @Override
    @SuppressWarnings("deprecation")
    protected Statement withPotentialTimeout(FrameworkMethod method, Object test, Statement body) {
      final long millis = method.getAnnotation(Test.class).timeout();
      return millis <= 0 ? body : guard.deadline(body, millis, TimeUnit.MILLISECONDS);
    }
  }

  /**
   * Same-JVM ownership of the shared path and buffer pool. A reported deadline, a user whose
   * exit is not confirmed, or an unverified teardown abandons the fixture until the JVM exits.
   */
  private static final class SharedFixtureGuard {

    private enum Use {
      IDLE, OWNED, ABANDONED
    }

    // One atomic value orders a reported deadline against the start of every reclamation.
    private final AtomicReference<Use> use = new AtomicReference<>(Use.IDLE);
    // One flag per submitted task that is still inside its work. A waiter that gives up sets it.
    private final Set<AtomicBoolean> delegates = ConcurrentHashMap.newKeySet();

    Statement classScope(Statement base) {
      return statement(() -> {
        assertSame("Previous test still owns the shared cache fixture", Use.IDLE, use.get());
        base.evaluate();
      });
    }

    Statement lifecycle(Statement base, BooleanSupplier reclaimed) {
      return statement(() -> {
        // Reserve on the runner thread, before any worker starts.
        assertTrue("Previous test still owns the shared cache fixture",
            use.compareAndSet(Use.IDLE, Use.OWNED));
        try {
          base.evaluate();
        } finally {
          // Only a verified teardown returns the fixture. Any other exit keeps it for good.
          if (!reclaimed.getAsBoolean() || !use.compareAndSet(Use.OWNED, Use.IDLE)) {
            abandon();
          }
        }
      });
    }

    /**
     * Reports a timeout at the boundary and deadline of JUnit's {@code FailOnTimeout}, but never
     * interrupts the worker. The fixture is abandoned before the failure unwinds, so a teardown
     * that follows on the reporting thread does not start.
     */
    Statement deadline(Statement base, long timeout, TimeUnit unit) {
      return statement(() -> {
        final var started = new CountDownLatch(1);
        final var task = new FutureTask<Throwable>(() -> {
          started.countDown();
          try {
            base.evaluate();
            return null;
          } catch (Throwable failure) {
            return failure;
          }
        });
        final var worker = new Thread(task, deadlineWorker(timeout, unit));
        worker.setDaemon(true);
        worker.start();
        final Throwable failure;
        try {
          started.await();
          failure = task.get(timeout, unit);
        } catch (InterruptedException interrupted) {
          // The worker can be anywhere in the fixture.
          abandon();
          throw interrupted;
        } catch (TimeoutException expired) {
          abandon();
          final var timedOut = new TestTimedOutException(timeout, unit);
          timedOut.setStackTrace(worker.getStackTrace());
          throw timedOut;
        }
        if (failure != null) {
          throw failure;
        }
      });
    }

    /** Starts a reclamation of a fixture resource. A reclamation that started may finish. */
    <T> T reclaim(T resource) {
      assertTrue("Unsettled test work may still use the shared cache fixture",
          delegates.stream().noneMatch(AtomicBoolean::get));
      assertSame("Shared cache fixture ownership is not confirmed", Use.OWNED, use.get());
      return resource;
    }

    /** Tells teardown whether it may start. An abandoned fixture keeps every resource. */
    boolean mayTearDown() {
      if (use.get() == Use.OWNED && !delegates.isEmpty()) {
        abandon();
        throw new AssertionError("Delegated test work still owns the shared cache fixture");
      }
      // The deadline or the failed join already reported an abandoned fixture.
      return use.get() == Use.OWNED;
    }

    /** Joins a fixture user. Without a confirmed exit nothing it may use is reclaimed. */
    boolean exited(Thread user, long millis) {
      try {
        user.join(millis);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      }
      final boolean exited = !user.isAlive();
      if (!exited) {
        abandon();
      }
      return exited;
    }

    void abandon() {
      use.set(Use.ABANDONED);
    }

    /** A cached pool that tracks each submitted task until its work exits. */
    ExecutorService executor() {
      return new ThreadPoolExecutor(0, Integer.MAX_VALUE, 60, TimeUnit.SECONDS,
          new SynchronousQueue<>()) {
        @Override
        protected <T> RunnableFuture<T> newTaskFor(Runnable task, T value) {
          return newTaskFor(Executors.callable(task, value));
        }

        @Override
        protected <T> RunnableFuture<T> newTaskFor(Callable<T> work) {
          final var unsettled = new AtomicBoolean();
          delegates.add(unsettled);
          return new FutureTask<>(() -> {
            try {
              return work.call();
            } finally {
              delegates.remove(unsettled);
            }
          }) {
            @Override
            public T get(long timeout, TimeUnit unit)
                throws InterruptedException, ExecutionException, TimeoutException {
              try {
                return super.get(timeout, unit);
              } catch (InterruptedException | TimeoutException gaveUp) {
                // The waiter stopped waiting without proof that the work stopped.
                unsettled.set(true);
                throw gaveUp;
              }
            }
          };
        }
      };
    }

    /** Clearing the pool frees every frame, so it needs the idle fixture for itself. */
    void clearIfIdle(Runnable clear) {
      if (use.compareAndSet(Use.IDLE, Use.OWNED)) {
        clear.run();
        use.compareAndSet(Use.OWNED, Use.IDLE);
      }
    }
  }

  private static String deadlineWorker(long timeout, TimeUnit unit) {
    return "Time-limited test, reported after " + timeout + " " + unit;
  }

  // Every test-initiated reclamation of a fixture resource in this class starts here.
  private static <T> T reclaim(T resource) {
    return sharedFixture.reclaim(resource);
  }

  private static Statement statement(ThrowingRunnable action) {
    return new Statement() {
      @Override
      public void evaluate() throws Throwable {
        action.run();
      }
    };
  }

  // The marker body budget in milliseconds. The marker lifecycle budget is three times as long.
  private static final long MARKER_DEADLINE = 300;

  /** Latches and markers for one run of {@link MarkerFixture}. No path, cache or native memory. */
  private static final class Markers {

    private final SharedFixtureGuard guard;
    private final String hold;
    private final CountDownLatch held = new CountDownLatch(1);
    private final CountDownLatch resume = new CountDownLatch(1);
    private final List<String> steps = new CopyOnWriteArrayList<>();
    private final Map<String, Thread> threads = new ConcurrentHashMap<>();
    private AssertionError bodyFailure;
    private IOException cleanupFailure;
    private Thread helper;

    private Markers(SharedFixtureGuard guard, String hold) {
      this.guard = guard;
      this.hold = hold;
    }

    // Records a step and its thread. The held step waits here. An interrupt would end the wait
    // without the finished marker.
    private void step(String name) throws InterruptedException {
      threads.put(name, Thread.currentThread());
      steps.add(name);
      if (name.equals(hold)) {
        held.countDown();
        resume.await();
        steps.add(name + " finished");
      }
    }

    private void body() throws Exception {
      try {
        step("body");
        if (bodyFailure != null) {
          throw bodyFailure;
        }
      } finally {
        // Body-local cleanup, as in the cache tests. It follows the helper join.
        if (helper == null || guard.exited(helper, 1)) {
          guard.reclaim(this).step("bodyCleanup");
        }
      }
    }
  }

  /** A marker-only test class. The real runner and guard give it the real lifecycle phases. */
  public static final class MarkerFixture {

    private static volatile Markers run;
    private volatile boolean reclaimed;

    @Rule(order = Integer.MIN_VALUE)
    public final TestRule lifecycle = (base, description) -> run.guard.lifecycle(
        description.getMethodName().startsWith("lifecycle")
            ? run.guard.deadline(base, 3 * MARKER_DEADLINE, TimeUnit.MILLISECONDS) : base,
        () -> this.reclaimed);

    @Before
    public void setUp() throws Exception {
      run.step("setUp");
      run.guard.reclaim(run).step("setUpCleanup");
    }

    @After
    public void tearDown() throws Exception {
      if (run.guard.mayTearDown()) {
        run.step("tearDown");
        if (run.cleanupFailure != null) {
          throw run.cleanupFailure;
        }
        reclaimed = true;
      }
    }

    @Test
    public void untimed() throws Exception {
      run.body();
    }

    @Test(timeout = MARKER_DEADLINE)
    public void body() throws Exception {
      run.body();
    }

    @Test
    public void lifecycle() throws Exception {
      run.body();
    }

    @Test(timeout = MARKER_DEADLINE)
    public void lifecycleAndBody() throws Exception {
      run.body();
    }
  }

  // Runs one marker method through the real runner and returns what JUnit reported for it.
  private static List<Throwable> runMarker(String method, Markers markers) throws Exception {
    MarkerFixture.run = markers;
    final var result = new JUnitCore().run(
        Request.runner(new FixtureRunner(MarkerFixture.class, markers.guard))
            .filterWith(Description.createTestDescription(MarkerFixture.class, method)));
    assertEquals(1, result.getRunCount());
    return result.getFailures().stream().map(Failure::getException).toList();
  }

  // Holds one step of a marker method and checks what JUnit reports while the worker is still
  // alive. Then lets the worker finish and checks that its exit reopened nothing.
  private static Markers assertReportedDeadline(String method, String hold, long millis,
      List<String> stepsAtReport) throws Exception {
    final var markers = new Markers(new SharedFixtureGuard(), hold);
    try {
      final var failures = runMarker(method, markers);
      assertEquals(1, failures.size());
      final var timeout = (TestTimedOutException) failures.get(0);
      assertEquals(millis, timeout.getTimeout());
      assertEquals(TimeUnit.MILLISECONDS, timeout.getTimeUnit());
      final var worker = markers.threads.get(hold);
      assertTrue("The reported deadline must leave the worker running", worker.isAlive());
      assertFalse("The reported deadline must not interrupt the worker", worker.isInterrupted());
      assertEquals(stepsAtReport, markers.steps);
      assertAbandoned(markers.guard);
    } finally {
      markers.resume.countDown();
    }
    joinReader(markers.threads.get(hold), 5_000);
    // The held step finished without an interrupt, and the late worker started nothing new.
    final var stepsAfterExit = new ArrayList<>(stepsAtReport);
    stepsAfterExit.add(hold + " finished");
    assertEquals(stepsAfterExit, markers.steps);
    assertAbandoned(markers.guard);
    return markers;
  }

  // Later methods, a later class run, new reclamation and the pool clear must all be refused.
  private static void assertAbandoned(SharedFixtureGuard guard) {
    final var touched = new AtomicBoolean();
    final var next = statement(() -> touched.set(true));
    assertEquals("Previous test still owns the shared cache fixture",
        assertThrows(AssertionError.class, guard.lifecycle(next, () -> true)::evaluate)
            .getMessage());
    assertThrows(AssertionError.class, guard.classScope(next)::evaluate);
    assertThrows(AssertionError.class, () -> guard.reclaim(touched));
    assertFalse(guard.mayTearDown());
    guard.clearIfIdle(() -> touched.set(true));
    assertFalse("An abandoned fixture must stay untouched", touched.get());
  }

  // The deadline wins. JUnit reports each budget at its own phase while the uninterrupted worker
  // is still held. The late worker then starts no cleanup, and its exit reopens nothing.
  @Test
  public void reportedDeadlineBarsReclamationAndReuseEvenAfterLateExit() throws Exception {
    final var runner = Thread.currentThread();
    final var started = List.of("setUp", "setUpCleanup", "body");
    // Annotation only: setup stays on the runner and teardown is refused there.
    var run = assertReportedDeadline("body", "body", MARKER_DEADLINE, started);
    assertSame(runner, run.threads.get("setUp"));
    assertNotSame(runner, run.threads.get("body"));
    // Lifecycle only: one worker runs setup and the body. Its own teardown is refused later.
    run = assertReportedDeadline("lifecycle", "body", 3 * MARKER_DEADLINE, started);
    assertNotSame(runner, run.threads.get("setUp"));
    assertSame(run.threads.get("setUp"), run.threads.get("body"));
    // Both: the body budget expires first, inside the lifecycle worker.
    run = assertReportedDeadline("lifecycleAndBody", "body", MARKER_DEADLINE, started);
    assertNotSame(runner, run.threads.get("setUp"));
    assertNotSame(run.threads.get("setUp"), run.threads.get("body"));
    // Both: a stall outside the body gets the lifecycle budget. Setup cleanup is refused later.
    assertReportedDeadline("lifecycleAndBody", "setUp", 3 * MARKER_DEADLINE, List.of("setUp"));
  }

  // Cleanup wins. A reclamation that started before the deadline finishes without an interrupt,
  // in the body and in teardown. Its completion does not return the fixture.
  @Test
  public void reportedDeadlineLetsStartedCleanupFinishWithoutReopeningTheFixture()
      throws Exception {
    assertReportedDeadline("body", "bodyCleanup", MARKER_DEADLINE,
        List.of("setUp", "setUpCleanup", "body", "bodyCleanup"));
    assertReportedDeadline("lifecycle", "tearDown", 3 * MARKER_DEADLINE,
        List.of("setUp", "setUpCleanup", "body", "bodyCleanup", "tearDown"));
  }

  // Without an expired deadline or an unconfirmed user, every method form runs all phases and a
  // verified teardown returns the fixture, also after an ordinary assertion failure.
  @Test
  public void verifiedTeardownReturnsTheFixtureAfterSuccessOrOrdinaryFailure() throws Exception {
    final var guard = new SharedFixtureGuard();
    final var all = List.of("setUp", "setUpCleanup", "body", "bodyCleanup", "tearDown");
    for (final var method : List.of("untimed", "body", "lifecycle", "lifecycleAndBody")) {
      final var failing = new Markers(guard, null);
      failing.bodyFailure = new AssertionError("body failed");
      assertEquals(List.of(failing.bodyFailure), runMarker(method, failing));
      assertEquals(all, failing.steps);
      final var passing = new Markers(guard, null);
      assertEquals(List.of(), runMarker(method, passing));
      assertEquals(all, passing.steps);
      if (method.equals("untimed")) {
        assertEquals(Set.of(Thread.currentThread()), Set.copyOf(passing.threads.values()));
      }
    }
    final var cleared = new AtomicBoolean();
    guard.clearIfIdle(() -> cleared.set(true));
    assertTrue("An idle fixture must allow the pool clear", cleared.get());
  }

  // An ordinary failing method whose helper outlives its join reclaims nothing, in its body or
  // in teardown, and keeps its own failure. The helper's later exit does not reopen the fixture.
  @Test
  public void failedOrInterruptedReaderJoinBlocksFixtureReuseAndClearing() throws Throwable {
    final var allowExit = new CompletableFuture<Void>();
    final var reader = Thread.ofPlatform().daemon().start(allowExit::join);
    final var markers = new Markers(new SharedFixtureGuard(), null);
    final var interrupted = new SharedFixtureGuard();
    try {
      markers.helper = reader;
      markers.bodyFailure = new AssertionError("body failed");
      assertEquals(List.of(markers.bodyFailure), runMarker("untimed", markers));
      assertEquals(List.of("setUp", "setUpCleanup", "body"), markers.steps);
      assertAbandoned(markers.guard);
      // An interrupted join proves no more than an expired one.
      Thread.currentThread().interrupt();
      assertFalse(interrupted.exited(reader, 5_000));
      assertTrue("The join must keep the interrupt", Thread.interrupted());
      assertAbandoned(interrupted);
    } finally {
      Thread.interrupted();
      allowExit.complete(null);
      joinReader(reader, 5_000);
    }
    assertAbandoned(markers.guard);
    assertAbandoned(interrupted);
    // A confirmed exit keeps the fixture usable.
    final var confirmed = new SharedFixtureGuard();
    assertTrue(confirmed.exited(reader, 1));
    confirmed.lifecycle(statement(() -> assertSame(reader, confirmed.reclaim(reader))),
        () -> true).evaluate();
  }

  // A teardown that fails is not a verified cleanup. JUnit keeps the body failure first, and
  // the fixture is not returned. The same holds for a fixture executor that does not stop.
  @Test
  public void unverifiedTeardownKeepsTheBodyFailureFirstAndBarsReuse() throws Exception {
    final var markers = new Markers(new SharedFixtureGuard(), null);
    markers.bodyFailure = new AssertionError("body failed");
    markers.cleanupFailure = new IOException("unlink failed");
    assertEquals(List.of(markers.bodyFailure, markers.cleanupFailure),
        runMarker("untimed", markers));
    assertEquals(List.of("setUp", "setUpCleanup", "body", "bodyCleanup", "tearDown"),
        markers.steps);
    assertAbandoned(markers.guard);

    final var executor = mock(ExecutorService.class);
    when(executor.awaitTermination(SHUTDOWN_TIMEOUT, TimeUnit.MILLISECONDS))
        .thenReturn(false).thenThrow(new InterruptedException("wait interrupted"));
    try {
      for (final boolean interruptedWait : new boolean[] {false, true}) {
        assertEquals("Fixture executor did not terminate",
            assertThrows(AssertionError.class, () -> stop(executor)).getMessage());
        assertEquals(interruptedWait, Thread.interrupted());
      }
    } finally {
      Thread.interrupted();
    }
  }

  // An interrupted controller cannot tell where its worker is. The worker that continues setup
  // later finds the fixture abandoned and reclaims nothing.
  @Test
  public void interruptedControllerAbandonsTheFixtureBeforeTheLateWorkerReclaims()
      throws Exception {
    final var markers = new Markers(new SharedFixtureGuard(), "setUp");
    final var runner = Thread.currentThread();
    final var interrupter = Thread.ofPlatform().daemon().start(new FutureTask<Void>(() -> {
      markers.held.await();
      runner.interrupt();
      return null;
    }));
    try {
      final var failures = runMarker("lifecycle", markers);
      assertEquals(1, failures.size());
      assertTrue(failures.get(0) instanceof InterruptedException);
      assertTrue(markers.threads.get("setUp").isAlive());
      assertEquals(List.of("setUp"), markers.steps);
      assertAbandoned(markers.guard);
    } finally {
      Thread.interrupted();
      markers.resume.countDown();
      joinReader(interrupter, 5_000);
    }
    joinReader(markers.threads.get("setUp"), 5_000);
    assertEquals(List.of("setUp", "setUp finished"), markers.steps);
    assertAbandoned(markers.guard);
  }

  // Submitted work that a waiter gave up on blocks body cleanup until that work exits. Work
  // that still runs at teardown abandons the fixture, and its later exit does not reopen it.
  @Test
  public void unsettledOrRunningDelegateBlocksReclamationAndTeardown() throws Throwable {
    final var guard = new SharedFixtureGuard();
    final var executor = guard.executor();
    final var allowFirst = new CountDownLatch(1);
    final var allowSecond = new CountDownLatch(1);
    try {
      guard.lifecycle(statement(() -> {
        final var first = executor.submit(() -> allowFirst.await(1, TimeUnit.MINUTES));
        // Running work alone does not block a reclamation. Tests reclaim beside held callers.
        assertSame(guard, guard.reclaim(guard));
        assertThrows(TimeoutException.class, () -> first.get(1, TimeUnit.MILLISECONDS));
        assertEquals("Unsettled test work may still use the shared cache fixture",
            assertThrows(AssertionError.class, () -> guard.reclaim(guard)).getMessage());
        allowFirst.countDown();
        assertTrue(first.get(5, TimeUnit.SECONDS));
        assertSame(guard, guard.reclaim(guard));
        assertTrue(guard.mayTearDown());

        executor.submit(() -> allowSecond.await(1, TimeUnit.MINUTES));
        assertEquals("Delegated test work still owns the shared cache fixture",
            assertThrows(AssertionError.class, guard::mayTearDown).getMessage());
      }), () -> true).evaluate();
    } finally {
      allowFirst.countDown();
      allowSecond.countDown();
      stop(executor);
    }
    assertAbandoned(guard);
  }

  private static void joinReader(Thread reader, long timeoutMillis) throws InterruptedException {
    reader.join(timeoutMillis);
    assertFalse("Reader did not terminate", reader.isAlive());
  }

  @Test
  public void ordinaryCloseReportsTheSameErrorAndKeepsTheOpenHandle() throws Exception {
    var path = prepareOrdinaryFileForAdoption();
    var before = Files.readAllBytes(path);
    var channel = ordinaryAdoptionChannel(path);
    var failure = new LinkageError("injected channel close failure");
    var caller = Thread.currentThread();
    doAnswer(call -> {
      assertSame(caller, Thread.currentThread());
      throw failure;
    }).when(channel).close();
    try (var opens = mockStatic(AsynchronousFileChannel.class)) {
      opens.when(() -> AsynchronousFileChannel.open(path,
          Set.of(StandardOpenOption.READ, StandardOpenOption.WRITE), asyncFileExecutor))
          .thenReturn(channel);
      long fileId = wowCache.loadFile(AUX);
      var handle = files.get(fileId);
      var openCount = files.openFilesCount();
      try {
        assertSame(failure, assertThrows(LinkageError.class, () -> wowCache.close(fileId, true)));
        assertSame(handle, files.get(fileId));
        assertTrue(handle.isOpen());
        assertEquals(openCount, files.openFilesCount());
        assertArrayEquals(before, Files.readAllBytes(path));
      } finally {
        Mockito.doNothing().when(channel).close();
      }
    }
  }

  @Test
  public void ordinaryNamedAdoptionLeavesTheHandleOpenAndUnownedOnFailureBeforeInsertion()
      throws Exception {
    verifyOrdinaryNamedAdoptionFailure(false);
  }

  @Test
  public void ordinaryNamedAdoptionLeavesTheHandleOpenAndOwnedOnFailureAfterInsertion()
      throws Exception {
    verifyOrdinaryNamedAdoptionFailure(true);
  }

  private void verifyOrdinaryNamedAdoptionFailure(boolean afterInsertion) throws Exception {
    wowCache.close();
    files = Mockito.spy(new ClosableLinkedContainer<Long, File>(1024));
    wowCache = newCache();
    wowCache.loadRegisteredFiles();
    var path = prepareOrdinaryFileForAdoption();
    var before = Files.readAllBytes(path);
    var channel = ordinaryAdoptionChannel(path);
    int internalId = -wowCache.registeredFileId(AUX);
    long fileId = wowCache.externalFileId(internalId);
    int openCount = files.openFilesCount();
    var failure = new IllegalStateException("injected container insertion failure");
    var opened = new AtomicReference<File>();
    doAnswer(call -> {
      opened.set(call.getArgument(1));
      if (afterInsertion) {
        call.callRealMethod();
      }
      throw failure;
    }).when(files).add(eq(fileId), any(File.class));
    try (var opens = mockStatic(AsynchronousFileChannel.class)) {
      opens.when(() -> AsynchronousFileChannel.open(path,
          Set.of(StandardOpenOption.READ, StandardOpenOption.WRITE), asyncFileExecutor))
          .thenReturn(channel);
      assertSame(failure, assertThrows(IllegalStateException.class, () -> wowCache.loadFile(AUX)));
      var handle = opened.get();
      assertNotNull(handle);
      assertTrue(handle.isOpen());
      if (afterInsertion) {
        assertSame(handle, files.get(fileId));
      } else {
        assertNull(files.get(fileId));
      }
      assertEquals(openCount + (afterInsertion ? 1 : 0), files.openFilesCount());
      assertEquals(Integer.valueOf(-internalId), wowCache.registeredFileId(AUX));
      assertArrayEquals(before, Files.readAllBytes(path));
      verify(channel, times(0)).close();
    } finally {
      // The map does not own either failed registration. Reclaim both handles explicitly.
      files.remove(fileId);
      if (opened.get() != null) {
        opened.get().close();
      }
      Files.deleteIfExists(path);
    }
  }

  @Test
  public void ordinaryShrinkPropagatesTheSameErrorFromPhysicalTruncate() throws Exception {
    verifyOrdinaryTruncateFailure(new LinkageError("injected channel truncate error"));
  }

  @Test
  public void ordinaryShrinkPropagatesTheSameIOExceptionFromPhysicalTruncate() throws Exception {
    verifyOrdinaryTruncateFailure(new IOException("injected channel truncate failure"));
  }

  private void verifyOrdinaryTruncateFailure(Throwable failure) throws Exception {
    var path = prepareOrdinaryFileForAdoption();
    var before = Files.readAllBytes(path);
    wowCache.pauseBackgroundFlush();
    long fileId = wowCache.loadFile(AUX);
    var handle = files.get(fileId);
    var readCache = new LockFreeReadCache(bufferPool, 1024L * PAGE_SIZE, PAGE_SIZE);
    var channelField = AsyncFile.class.getDeclaredField("fileChannel");
    channelField.setAccessible(true);
    var originalChannel = channelField.get(handle);
    var channel = ordinaryAdoptionChannel(path);
    var caller = Thread.currentThread();
    var target = 2L * PAGE_SIZE;
    when(channel.truncate(target)).thenAnswer(call -> {
      assertSame(caller, Thread.currentThread());
      throw failure;
    });
    try {
      storeOrdinaryImage(fileId, 2, 42);
      var tail = readCache.loadForRead(fileId, 2, wowCache, false);
      readCache.releaseFromRead(tail);

      // Model a retained DWL append with a failed data write and no outstanding I/O.
      installOrdinaryRetentionProbe();
      var wrapper = mock(File.class, AdditionalAnswers.delegatesTo(handle));
      Mockito.doThrow(new IOException("injected write failure")).when(wrapper)
          .write(Mockito.anyList());
      files.remove(fileId);
      try {
        files.add(fileId, wrapper);
        assertThrows(WriteCacheException.class, () -> wowCache.flush(fileId));
      } finally {
        files.remove(fileId);
        files.add(fileId, handle);
      }
      var retained = (PageRetentionState) cacheField("pageRetentionState");
      assertTrue(retained.hasRetainedContents(fileId));

      channelField.set(handle, channel);
      assertEquals(3L * PAGE_SIZE, handle.getFileSize());
      assertSame(failure, assertThrows(failure.getClass(),
          () -> readCache.shrinkFile(fileId, target, wowCache)));
      assertEquals(target, handle.getFileSize());
      assertArrayEquals(before, Files.readAllBytes(path));
      verify(channel).truncate(target);
      assertTrue(ordinaryCachedPages().isEmpty());
      assertTrue(retained.hasRetainedContents(fileId));
      assertSame(tail, readCache.getCacheEntryOptimistic(fileId, 2));
    } finally {
      channelField.set(handle, originalChannel);
      readCache.clear();
    }
  }

  private Path prepareOrdinaryFileForAdoption() throws IOException {
    var internalId = 123456;
    wowCache.bookFileId(AUX, internalId, false);
    var path = storagePath.resolve("ytdb-p28-collection-42-free-space-map_123456.fsm");
    return Files.write(path, new byte[3 * PAGE_SIZE]);
  }

  private static AsynchronousFileChannel ordinaryAdoptionChannel(Path path) throws IOException {
    var channel = mock(AsynchronousFileChannel.class);
    when(channel.size()).thenReturn(Files.size(path));
    return channel;
  }

  @Test
  public void interruptedOrdinaryPageLoadReturnsBeforeCompletionWithoutReturningFrame()
      throws Exception {
    assertOrdinaryInterruptedRead(false);
  }

  @Test
  public void interruptedOrdinaryVerificationReturnsItsBufferBeforeCompletionOnReopenedFile()
      throws Exception {
    assertOrdinaryInterruptedRead(true);
  }

  private void assertOrdinaryInterruptedRead(boolean verifyStorage) throws Exception {
    var fileId = wowCache.addFile(FILE_NAME);
    wowCache.pauseBackgroundFlush();
    wowCache.loadOrAdd(fileId, 0, false).decrementReadersReferrer();
    wowCache.flush(fileId);
    if (verifyStorage) {
      var fresh = files.get(fileId);
      wowCache.close();
      files = new ClosableLinkedContainer<>(1024);
      wowCache = newCache();
      wowCache.loadRegisteredFiles();
      wowCache.pauseBackgroundFlush();
      assertEquals(fileId, wowCache.fileIdByName(FILE_NAME));
      assertNotSame(fresh, files.get(fileId));
    }
    var handle = files.get(fileId);
    assertEquals(PAGE_SIZE, handle.getUnderlyingFileSize());
    var channelField = AsyncFile.class.getDeclaredField("fileChannel");
    channelField.setAccessible(true);
    var originalChannel = channelField.get(handle);
    var poolField = WOWCache.class.getDeclaredField("pageFramePool");
    poolField.setAccessible(true);
    var originalPool = poolField.get(wowCache);
    var allocator = new DirectMemoryAllocator();
    var frames = Mockito.spy(new PageFramePool(PAGE_SIZE, allocator, 1));
    var buffers = mock(ByteBufferPool.class, AdditionalAnswers.delegatesTo(bufferPool));
    var channel = mock(AsynchronousFileChannel.class);
    var interruption = new InterruptedException("injected read wait interruption");
    var lateFailure = new IOException("simulated late completion failure");
    // The pending future models completion without submitting any I/O on the native buffer.
    var read = Mockito.spy(new FutureTask<Integer>(() -> {
      throw lateFailure;
    }));
    Mockito.doAnswer(call -> {
      Thread.currentThread().interrupt();
      assertTrue(Thread.interrupted());
      throw interruption;
    }).when(read).get();
    when(channel.read(any(ByteBuffer.class), eq(0L))).thenReturn(read);

    try {
      channelField.set(handle, channel);
      poolField.set(wowCache, frames);
      setCacheField("bufferPool", buffers);
      assertFalse(Thread.currentThread().isInterrupted());
      var failure = assertThrows(ThreadInterruptedException.class, () -> {
        if (verifyStorage) {
          wowCache.checkStoredPages(null);
        } else {
          var loaded = wowCache.loadIfPresent(fileId, 0, false);
          if (loaded != null) {
            loaded.decrementReadersReferrer();
          }
        }
      });
      assertSame(interruption, failure.getCause());
      assertFalse(Thread.currentThread().isInterrupted());
      assertEquals(0, failure.getSuppressed().length);
      assertFalse("The read should still be pending after the caller returns", read.isDone());
      verify(read).get();
      verify(channel).read(any(ByteBuffer.class), eq(0L));
      verify(frames, times(verifyStorage ? 0 : 1))
          .acquire(true, Intention.LOAD_PAGE_FROM_DISK);
      verify(frames, times(0)).release(any(PageFrame.class));
      verify(buffers, times(verifyStorage ? 1 : 0)).release(any());

      read.run();
      assertTrue(read.isDone());
      var completion = assertThrows(ExecutionException.class, () -> read.get(0, TimeUnit.SECONDS));
      assertSame(lateFailure, completion.getCause());
    } finally {
      Thread.interrupted();
      read.run();
      channelField.set(reclaim(handle), originalChannel);
      poolField.set(wowCache, originalPool);
      setCacheField("bufferPool", bufferPool);
      // This fixture owns the acquired frame on the failed fresh load.
      reclaim(frames).clear();
      allocator.checkMemoryLeaks();
    }
  }

  @Test
  public void ordinaryDropUnlinksImmediatelyAndPublishesNegativeRegistration() throws Exception {
    wowCache.pauseBackgroundFlush();
    var id = wowCache.addFile(AUX, 123456);
    var path = storagePath.resolve(wowCache.nativeFileNameById(id));
    var handle = files.get(id);
    assertTrue(Files.exists(path));

    wowCache.deleteFile(id);

    assertFalse(Files.exists(path));
    assertFalse(handle.isOpen());
    assertNull(files.get(id));
    assertEquals(Integer.valueOf(-wowCache.internalFileId(id)), wowCache.registeredFileId(AUX));
  }

  @Test
  public void ordinaryDeleteReturnsOnInterruptionBeforeTheQueuedUnlinkFinishes() throws Exception {
    wowCache.pauseBackgroundFlush();
    var id = wowCache.addFile(AUX, 123456);
    var path = storagePath.resolve(wowCache.nativeFileNameById(id));
    var entered = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    var caller = new AtomicReference<Thread>();
    var cache = Mockito.spy(wowCache);
    doAnswer(call -> {
      assertNotSame(caller.get(), Thread.currentThread());
      entered.countDown();
      assertTrue(resume.await(10, TimeUnit.SECONDS));
      return call.callRealMethod();
    }).when(cache).executeDeleteFile(id);
    // Keep the spy as the fixture owner since Mockito copies mutable cache fields.
    wowCache = cache;
    var deletion = asyncFileExecutor.submit(() -> {
      caller.set(Thread.currentThread());
      var error = assertThrows(ThreadInterruptedException.class, () -> cache.deleteFile(id));
      assertEquals("File data removal was interrupted", error.getMessage());
      assertTrue(error.getCause() instanceof InterruptedException);
      assertFalse(Thread.currentThread().isInterrupted());
    });
    try {
      assertTrue(entered.await(10, TimeUnit.SECONDS));
      caller.get().interrupt();
      deletion.get(10, TimeUnit.SECONDS);
      assertTrue(Files.exists(path));
      assertTrue(cache.exists(id));
    } finally {
      resume.countDown();
      try {
        deletion.get(10, TimeUnit.SECONDS);
      } finally {
        try {
          awaitOrdinaryFlushExecutor();
        } catch (InterruptedException | ExecutionException | TimeoutException failure) {
          sharedFixture.abandon();
          throw failure;
        }
      }
    }
    assertFalse(Files.exists(path));
    assertFalse(cache.exists(id));
  }

  @Test
  public void ordinaryCloseRunsOnCallerAndKeepsTheClosedRegistration() throws Exception {
    wowCache.pauseBackgroundFlush();
    var id = wowCache.addFile(FILE_NAME);
    var original = files.remove(id);
    var handle = Mockito.spy(original);
    files.add(id, handle);
    var caller = Thread.currentThread();
    doAnswer(call -> {
      assertSame(caller, Thread.currentThread());
      return call.callRealMethod();
    }).when(handle).close();

    wowCache.close(id, false);

    verify(handle).close();
    assertSame(handle, files.get(id));
    assertFalse(handle.isOpen());
    assertEquals(0, files.openFilesCount());
    assertEquals(id, wowCache.fileIdByName(FILE_NAME));
  }

  @Test
  public void ordinaryDirectRegistrationReusesTheHandleAndHonorsMapDeletion() throws Exception {
    wowCache.pauseBackgroundFlush();
    var id = wowCache.addFile(AUX, 123456);
    var path = storagePath.resolve(wowCache.nativeFileNameById(id));
    var handle = files.get(id);
    assertEquals(0L, Files.size(path));
    assertEquals(id, wowCache.loadFile(AUX));
    assertSame(handle, files.get(id));
    assertEquals(1, files.openFilesCount());

    wowCache.deleteFile(id);
    assertThrows(StorageException.class, () -> wowCache.loadFile(AUX));
    assertEquals(AUX, wowCache.restoreFileById(id));
    assertEquals(id, wowCache.loadFile(AUX));
    assertNotSame(handle, files.get(id));
    assertEquals(1, files.openFilesCount());
    assertEquals(0L, Files.size(path));
  }

  @Test
  public void failedOrdinaryOpenSizeCheckClosesTheChannelAndAllowsNamedRetry() throws Exception {
    var path = prepareOrdinaryFileForAdoption();
    var expected = new byte[PAGE_SIZE];
    expected[0] = 42;
    Files.write(path, expected);
    var failure = new IOException("injected channel size failure");
    var channel = mock(AsynchronousFileChannel.class);
    when(channel.size()).thenThrow(failure);
    int internal = -wowCache.registeredFileId(AUX);
    long id = wowCache.externalFileId(internal);
    try (var opens = mockStatic(AsynchronousFileChannel.class)) {
      opens.when(() -> AsynchronousFileChannel.open(path,
          Set.of(StandardOpenOption.READ, StandardOpenOption.WRITE), asyncFileExecutor))
          .thenReturn(channel);
      assertSame(failure, assertThrows(StorageException.class, () -> wowCache.loadFile(AUX))
          .getCause());
      verify(channel).close();
    }
    assertNull(files.get(id));
    assertEquals(0, files.openFilesCount());
    assertEquals(Integer.valueOf(-internal), wowCache.registeredFileId(AUX));
    assertArrayEquals(expected, Files.readAllBytes(path));

    assertEquals(id, wowCache.loadFile(AUX));
    assertEquals(1, wowCache.getFilledUpTo(id));
    var loaded = wowCache.loadOrAdd(id, 0, false);
    try {
      assertEquals(42, loaded.getBuffer().get(0));
    } finally {
      loaded.decrementReadersReferrer();
    }
  }

  @Test
  public void ordinaryRegisteredLookupDoesNotRemeasureTheOwnedHandle() throws Exception {
    var id = wowCache.addFile(FILE_NAME);
    var handle = Mockito.spy(files.remove(id));
    files.add(id, handle);
    Mockito.doThrow(new IOException("unexpected size measurement")).when(handle)
        .getUnderlyingFileSize();

    assertEquals(id, wowCache.loadFile(FILE_NAME));
    assertSame(handle, files.get(id));
    assertTrue(handle.isOpen());
    assertEquals(1, files.openFilesCount());
    verify(handle, times(0)).getUnderlyingFileSize();
  }

  @Test
  public void selectedAndFullOrdinaryFlushForceAnOpenHandleEvenWithoutCachedPages()
      throws Exception {
    wowCache.pauseBackgroundFlush();
    var id = wowCache.addFile(FILE_NAME);
    var handle = Mockito.spy(files.remove(id));
    files.add(id, handle);
    setCacheField("callFsync", true);
    assertTrue(ordinaryCachedPages().isEmpty());

    wowCache.flush(id);
    verify(handle).synch();
    wowCache.flush();
    verify(handle, times(2)).synch();
  }

  @Test
  public void emptyOrdinaryFlushSkipsMissingContainerHandleWithoutLatching() throws Exception {
    wowCache.pauseBackgroundFlush();
    var id = wowCache.addFile(FILE_NAME);
    var handle = files.remove(id);
    try {
      assertNotNull(handle);
      assertTrue(ordinaryCachedPages().isEmpty());
      assertEquals(id, wowCache.fileIdByName(FILE_NAME));
      for (boolean fsync : new boolean[] {true, false}) {
        setCacheField("callFsync", fsync);
        wowCache.flush(id);
        wowCache.flush();
        assertNull(cacheField("flushError"));
      }
    } finally {
      files.add(id, handle);
    }
  }

  @Test
  public void ordinaryShrinkDropsOnlyWriteCacheTailAndFlushWritesThePrefix() throws Exception {
    wowCache.pauseBackgroundFlush();
    var id = wowCache.addFile(FILE_NAME);
    storeOrdinaryImage(id, 0, 31);
    storeOrdinaryImage(id, 1, 32);
    awaitOrdinaryFlushExecutor();
    assertEquals(2, ordinaryCachedPages().size());

    assertTrue(wowCache.shrinkFile(id, PAGE_SIZE));
    assertEquals(Set.of(new PageKey(wowCache.internalFileId(id), 0)),
        ordinaryCachedPages().keySet());
    assertEquals(PAGE_SIZE, files.get(id).getUnderlyingFileSize());

    wowCache.flush(id);
    assertTrue(ordinaryCachedPages().isEmpty());
    assertOrdinaryImage(id, 0, 31);
  }

  @Test
  public void ordinaryMultiFileFlushDrainsStartedCompletionsAndCanRetry() throws Exception {
    wowCache.pauseBackgroundFlush();
    var first = wowCache.addFile(FILE_NAME);
    var second = wowCache.addFile("other.tst");
    storeOrdinaryImage(first, 0, 101);
    storeOrdinaryImage(second, 0, 202);
    awaitOrdinaryFlushExecutor();
    installOrdinaryRetentionProbe();
    var failure = new IllegalStateException("injected completion failure");
    var started = new AtomicInteger();
    var drained = new AtomicInteger();
    var originals = new TreeMap<Long, File>();
    try {
      for (long id : new long[] {first, second}) {
        var original = files.remove(id);
        originals.put(id, original);
        var wrapper = mock(File.class, AdditionalAnswers.delegatesTo(original));
        doAnswer(call -> {
          // There is no OS I/O in this arm. D must still await both submitted results.
          started.incrementAndGet();
          return (IOResult) () -> {
            assertEquals(2, started.get());
            if (drained.incrementAndGet() == 1) {
              throw failure;
            }
          };
        }).when(wrapper).write(Mockito.anyList());
        files.add(id, wrapper);
      }

      var reported = assertThrows(WriteCacheException.class, () -> wowCache.flush());
      assertSame(failure, reported.getCause().getCause());
      assertEquals(2, drained.get());
      var retained = (PageRetentionState) cacheField("pageRetentionState");
      assertTrue(retained.hasRetainedContents(first));
      assertTrue(retained.hasRetainedContents(second));
      assertOrdinaryImage(first, 0, 101);
      assertOrdinaryImage(second, 0, 202);
      assertNull(cacheField("flushError"));
    } finally {
      for (var entry : originals.entrySet()) {
        files.remove(entry.getKey());
        files.add(entry.getKey(), entry.getValue());
      }
    }
    wowCache.flush();
    assertTrue(ordinaryCachedPages().isEmpty());
    var retained = (PageRetentionState) cacheField("pageRetentionState");
    assertFalse(retained.hasRetainedContents(first));
    assertFalse(retained.hasRetainedContents(second));
    assertOrdinaryImage(first, 0, 101);
    assertOrdinaryImage(second, 0, 202);
  }

  @Test
  public void ordinaryNonDurableWriteFailureKeepsTheImageForRetryWithoutNotifyingListeners()
      throws Exception {
    wowCache.pauseBackgroundFlush();
    var id = wowCache.addFile(FILE_NAME, wowCache.bookFileId(FILE_NAME), true);
    storeOrdinaryImage(id, 0, 728);
    awaitOrdinaryFlushExecutor();
    var original = files.remove(id);
    var wrapper = mock(File.class, AdditionalAnswers.delegatesTo(original));
    var observed = new ArrayList<Throwable>();
    BackgroundExceptionListener throwing = error -> {
      throw new IllegalStateException("injected listener failure");
    };
    BackgroundExceptionListener observer = observed::add;
    wowCache.addBackgroundExceptionListener(throwing);
    wowCache.addBackgroundExceptionListener(observer);
    try {
      Mockito.doThrow(new IOException("ordinary write failure")).when(wrapper)
          .write(Mockito.anyList());
      files.add(id, wrapper);

      wowCache.flush(id);
      verify(wrapper).write(Mockito.anyList());
      verify(wrapper, times(0)).create();
      assertTrue(observed.isEmpty());
      assertNull(cacheField("flushError"));
      assertOrdinaryImage(id, 0, 728);
    } finally {
      files.remove(id);
      files.add(id, original);
      wowCache.removeBackgroundExceptionListener(throwing);
      wowCache.removeBackgroundExceptionListener(observer);
    }
    wowCache.flush(id);
    assertNull(cacheField("flushError"));
    assertTrue(ordinaryCachedPages().isEmpty());
    assertOrdinaryImage(id, 0, 728);
  }

  private void installOrdinaryRetentionProbe() throws ReflectiveOperationException, IOException {
    var dwl = Mockito.spy(new DoubleWriteLogNoOP());
    when(dwl.write(any(), any(), any())).thenReturn(new DoubleWriteLog.AppendResult(3L, false, 0));
    setCacheField("doubleWriteLog", dwl);
  }

  private void storeOrdinaryImage(long id, int pageIndex, int value) throws IOException {
    var pointer = wowCache.loadOrAdd(id, pageIndex, false);
    try {
      pointer.getBuffer().putInt(DurablePage.NEXT_FREE_POSITION, value);
      wowCache.store(id, pageIndex, pointer);
    } finally {
      pointer.decrementReadersReferrer();
    }
  }

  private void assertOrdinaryImage(long id, int pageIndex, int value) throws IOException {
    var pointer = wowCache.loadIfPresent(id, pageIndex, false);
    assertNotNull(pointer);
    try {
      assertEquals(value, pointer.getBuffer().getInt(DurablePage.NEXT_FREE_POSITION));
    } finally {
      pointer.decrementReadersReferrer();
    }
  }

  private Map<?, ?> ordinaryCachedPages() throws ReflectiveOperationException {
    return (Map<?, ?>) cacheField("writeCachePages");
  }

  private Object cacheField(String name) throws ReflectiveOperationException {
    var field = WOWCache.class.getDeclaredField(name);
    field.setAccessible(true);
    return field.get(wowCache);
  }

  private void awaitOrdinaryFlushExecutor()
      throws InterruptedException, ExecutionException, TimeoutException {
    wowCache.submitPauseBarrier().get(10, TimeUnit.SECONDS);
  }

  private enum EmptyFileOrigin {
    NEW, LEFTOVER_WITH_SUPPLIED_ID, LEFTOVER_WITH_BOOKED_ID
  }

  @Test
  public void emptyFileIsForcedOnceBeforeRegistrationAndNotOnCleanReopen() throws Exception {
    assertEmptyFileCreationForce(EmptyFileOrigin.NEW, null);
  }

  @Test
  public void failedEmptyFileForcePropagatesWithoutRegisteringFile() throws Exception {
    assertEmptyFileCreationForce(EmptyFileOrigin.NEW,
        new IOException("injected data file force failure"));
  }

  @Test
  public void leftoverEmptyFileIsForcedOnceBeforeRegistrationWithSuppliedId() throws Exception {
    assertEmptyFileCreationForce(EmptyFileOrigin.LEFTOVER_WITH_SUPPLIED_ID, null);
  }

  @Test
  public void failedLeftoverEmptyFileForceLeavesRegistryUnchangedWithSuppliedId() throws Exception {
    assertEmptyFileCreationForce(EmptyFileOrigin.LEFTOVER_WITH_SUPPLIED_ID,
        new IOException("injected data file force failure"));
  }

  @Test
  public void leftoverEmptyFileIsForcedOnceBeforeRegistrationByName() throws Exception {
    assertEmptyFileCreationForce(EmptyFileOrigin.LEFTOVER_WITH_BOOKED_ID, null);
  }

  @Test
  public void failedLeftoverEmptyFileForceLeavesRegistryUnchangedWhenAddingByName()
      throws Exception {
    assertEmptyFileCreationForce(EmptyFileOrigin.LEFTOVER_WITH_BOOKED_ID,
        new IOException("injected data file force failure"));
  }

  @Test
  public void leftoverEmptyFileRegistersWithoutForceWhenFsyncIsDisabled() throws Exception {
    assertEmptyFileCreationForce(EmptyFileOrigin.LEFTOVER_WITH_SUPPLIED_ID, null, false);
  }

  @Test
  public void adoptedEmptyFileIsForcedOnceAtNextDataFileSyncNotDuringAdoption() throws Exception {
    assertEmptyFileAdoptionForce(true);
  }

  @Test
  public void adoptedEmptyFileIsNotForcedWhenFsyncIsDisabled() throws Exception {
    assertEmptyFileAdoptionForce(false);
  }

  private void assertEmptyFileAdoptionForce(boolean callFsync) throws Exception {
    wowCache.close();
    files = new ClosableLinkedContainer<>(1024);
    wowCache = newCache(callFsync);
    wowCache.loadRegisteredFiles();

    int internalId = 123456;
    wowCache.bookFileId(AUX, internalId, false);
    var expectedPath = storagePath.resolve("ytdb-p28-collection-42-free-space-map_123456.fsm");
    Files.createFile(expectedPath);
    assertEquals(Integer.valueOf(-internalId), wowCache.registeredFileId(AUX));

    var channel = mock(AsynchronousFileChannel.class);
    try (var opens = mockStatic(AsynchronousFileChannel.class)) {
      opens.when(() -> AsynchronousFileChannel.open(expectedPath,
          Set.of(StandardOpenOption.READ, StandardOpenOption.WRITE), asyncFileExecutor))
          .thenReturn(channel);

      wowCache.loadFile(AUX);
      assertEquals(Integer.valueOf(internalId), wowCache.registeredFileId(AUX));
      verify(channel, times(0)).force(true);

      wowCache.syncDataFiles();
      verify(channel, times(callFsync ? 1 : 0)).force(true);

      wowCache.close();
      wowCache = null;
    }
    verify(channel, times(callFsync ? 1 : 0)).force(true);
  }

  private void assertEmptyFileCreationForce(EmptyFileOrigin origin, IOException forceFailure)
      throws Exception {
    assertEmptyFileCreationForce(origin, forceFailure, true);
  }

  private void assertEmptyFileCreationForce(
      EmptyFileOrigin origin, IOException forceFailure, boolean callFsync) throws Exception {
    wowCache.close();
    files = new ClosableLinkedContainer<>(1024);
    wowCache = newCache(callFsync);
    wowCache.loadRegisteredFiles();

    int internalId = 123456;
    boolean addByName = origin == EmptyFileOrigin.LEFTOVER_WITH_BOOKED_ID;
    if (addByName) {
      // Booking lets the name-only add select a known path without publishing a positive entry.
      wowCache.bookFileId(AUX, internalId, false);
    }

    var expectedPath = storagePath.resolve("ytdb-p28-collection-42-free-space-map_123456.fsm");
    if (origin != EmptyFileOrigin.NEW) {
      Files.createFile(expectedPath);
    }

    Integer previousId = addByName ? -internalId : null;
    assertEquals(previousId, wowCache.registeredFileId(AUX));
    var registry = storagePath.resolve("name_id_map_v3.cm");
    var before = Files.readAllBytes(registry);
    var channel = mock(AsynchronousFileChannel.class);
    var dataPath = new AtomicReference<Path>();
    doAnswer(invocation -> {
      assertEquals(0L, Files.size(dataPath.get()));
      assertArrayEquals(before, Files.readAllBytes(registry));
      if (forceFailure != null) {
        throw forceFailure;
      }
      return null;
    }).when(channel).force(true);

    try (var opens = mockStatic(AsynchronousFileChannel.class)) {
      opens.when(() -> AsynchronousFileChannel.open(any(Path.class),
          eq(Set.of(StandardOpenOption.READ, StandardOpenOption.WRITE)), eq(asyncFileExecutor)))
          .thenAnswer(invocation -> {
            dataPath.set(invocation.getArgument(0));
            return channel;
          });

      if (forceFailure != null) {
        var error = assertThrows(StorageException.class,
            () -> addEmptyFile(addByName, internalId));
        assertSame(forceFailure, error.getCause());
        assertEquals(previousId, wowCache.registeredFileId(AUX));
        assertArrayEquals(before, Files.readAllBytes(registry));
        verify(channel).close();
      } else {
        addEmptyFile(addByName, internalId);
        assertTrue(Files.size(registry) > before.length);
        wowCache.close();
        files = new ClosableLinkedContainer<>(1024);
        wowCache = newCache(callFsync);
        wowCache.loadRegisteredFiles();
        assertEquals(Integer.valueOf(internalId), wowCache.registeredFileId(AUX));
        wowCache.close();
        wowCache = null;
      }
    }
    assertEquals(expectedPath, dataPath.get());
    verify(channel, times(callFsync ? 1 : 0)).force(true);
  }

  private void addEmptyFile(boolean addByName, int internalId) throws IOException {
    if (addByName) {
      wowCache.addFile(AUX);
    } else {
      wowCache.addFile(AUX, internalId);
    }
  }

  /** Negative inventory is a detached snapshot, includes bookings, and never changes live files. */
  @Test
  public void deletionInventorySeparatesLiveFilesAndSurvivesReopen() throws Exception {
    final long deleted = wowCache.addFile(AUX, 123456);
    wowCache.deleteFile(deleted);
    wowCache.bookFileId(OTHER, 123457, false);
    final long live = wowCache.addFile("live.dat", 123458);
    final var snapshot = wowCache.deletedFiles();
    assertEquals(java.util.Set.of(AUX, OTHER), new java.util.HashSet<>(snapshot));
    assertEquals(Map.of("live.dat", live), wowCache.files());
    snapshot.clear();
    assertEquals(2, wowCache.deletedFiles().size());
    wowCache.close();
    files = new ClosableLinkedContainer<>(1024);
    wowCache = newCache();
    wowCache.loadRegisteredFiles();
    assertEquals(java.util.Set.of(AUX, OTHER),
        new java.util.HashSet<>(wowCache.deletedFiles()));
    assertEquals(Map.of("live.dat", live), wowCache.files());
    assertThrows(StorageException.class, () -> wowCache.bookFileId(AUX, deleted, false));
  }

  /** All normal conflicts, including identical live and negative pairs, reject without mutation. */
  @Test
  public void suppliedBookingRejectsLiveAndNegativeConflicts() throws Exception {
    final int supplied = 123456;
    final String name = AUX;
    assertNull(wowCache.registeredFileId(name));
    final long booked = wowCache.bookFileId(name, supplied, false);
    assertEquals(supplied, wowCache.internalFileId(booked));
    assertEquals(Integer.valueOf(-supplied), wowCache.registeredFileId(name));
    assertEquals(-1L, wowCache.fileIdByName(name));
    assertThrows(StorageException.class, () -> wowCache.bookFileId(name, supplied, false));
    for (boolean auxiliary : new boolean[] {false, true}) {
      assertThrows(StorageException.class,
          () -> wowCache.bookFileId(name, supplied + 1, auxiliary));
      assertThrows(StorageException.class,
          () -> wowCache.bookFileId(OTHER, booked, auxiliary));
    }
    assertNull(wowCache.registeredFileId(OTHER));
    assertEquals(Integer.valueOf(-supplied), wowCache.registeredFileId(name));
    // Only the explicit live-owner auxiliary permission may reuse this matching negative pair.
    assertEquals(booked, wowCache.bookFileId(name, booked, true));
    wowCache.addFile(name, booked);
    assertEquals(Integer.valueOf(supplied), wowCache.registeredFileId(name));
    for (boolean auxiliary : new boolean[] {false, true}) {
      assertThrows(StorageException.class, () -> wowCache.bookFileId(name, booked, auxiliary));
      assertThrows(StorageException.class,
          () -> wowCache.bookFileId(name, supplied + 1, auxiliary));
      assertThrows(StorageException.class,
          () -> wowCache.bookFileId(OTHER, booked, auxiliary));
    }
    assertThrows(IllegalArgumentException.class, () -> wowCache.bookFileId("invalid", 0, false));
    assertThrows(IllegalArgumentException.class, () -> wowCache.bookFileId("invalid", -1, false));
    assertNull(wowCache.registeredFileId("invalid"));
  }

  /** A legacy NUL-name booking must report its conflict before any disk path is built. */
  @Test
  public void suppliedBookingRejectsLegacyNulNameBeforeProbingDisk() {
    final String name = "bad" + (char) 0 + ".dat";
    final long booked = wowCache.bookFileId(name);
    final int internalId = wowCache.internalFileId(booked);
    final var failure = assertThrows(StorageException.class,
        () -> wowCache.bookFileId(name, booked, false));
    assertEquals(new StorageException(storageName,
        "Conflicting registration or backing file for " + name + " and id " + internalId)
        .getMessage(), failure.getMessage());
    assertEquals(Integer.valueOf(-internalId), wowCache.registeredFileId(name));
  }

  /** Wrong deletion entries stay visible and reject. Only a matching auxiliary may rebuild. */
  @Test
  public void suppliedBookingChecksDeletionEntriesWithoutReactivatingThem() throws Exception {
    final long deleted = wowCache.addFile(AUX, 123456);
    wowCache.deleteFile(deleted);
    assertEquals(Integer.valueOf(-123456), wowCache.registeredFileId(AUX));
    for (boolean auxiliary : new boolean[] {false, true}) {
      assertThrows(StorageException.class, () -> wowCache.bookFileId(AUX, 123457, auxiliary));
      assertThrows(StorageException.class, () -> wowCache.bookFileId(OTHER, deleted, auxiliary));
    }
    // Strict creation rejects even a matching deletion entry.
    assertThrows(StorageException.class, () -> wowCache.bookFileId(AUX, deleted, false));
    assertEquals(Integer.valueOf(-123456), wowCache.registeredFileId(AUX));
    assertEquals(deleted, wowCache.bookFileId(AUX, deleted, true));
    wowCache.addFile(AUX, deleted);
    assertEquals(Integer.valueOf(123456), wowCache.registeredFileId(AUX));
  }

  /** A test double cannot silently replace a supplied id with random name-based allocation. */
  @Test
  public void unsupportedCacheBookingFailsExplicitly() {
    final var cache = mock(com.jetbrains.youtrackdb.internal.core.storage.cache.WriteCache.class,
        Mockito.CALLS_REAL_METHODS);
    assertThrows(UnsupportedOperationException.class, () -> cache.bookFileId("a", 1, false));
    assertThrows(UnsupportedOperationException.class, () -> cache.registeredFileId("a"));
    assertTrue(cache.deletedFiles().isEmpty());
  }

  /** Rejected booking never truncates an existing file or adopts an unregistered leftover. */
  @Test
  public void suppliedBookingPreservesBackingBytesAndRejectsLeftovers() throws Exception {
    final int supplied = 123456;
    final long live = wowCache.addFile(AUX, supplied);
    final Path backing = storagePath.resolve(wowCache.nativeFileNameById(live));
    final byte[] bytes = {1, 3, 5, 7};
    Files.write(backing, bytes);
    assertThrows(StorageException.class,
        () -> wowCache.bookFileId(AUX, live, true));
    assertArrayEquals(bytes, Files.readAllBytes(backing));
    assertEquals(bytes.length, Files.size(backing));
    final Path orphan = storagePath.resolve("ytdb-p28-collection-43-free-space-map_123457.fsm");
    Files.write(orphan, bytes);
    for (boolean auxiliary : new boolean[] {false, true}) {
      assertThrows(StorageException.class,
          () -> wowCache.bookFileId(OTHER, 123457, auxiliary));
      assertArrayEquals(bytes, Files.readAllBytes(orphan));
      assertEquals(bytes.length, Files.size(orphan));
      assertNull(wowCache.registeredFileId(OTHER));
    }
  }

  /** Reopen the appended registry without close, then rebuild the auxiliary, not a disk alias. */
  @Test
  public void deletionRecordSurvivesRegistryReopenWithoutCleanClose() throws Exception {
    final String logical = AUX;
    final long fileId = wowCache.addFile(logical, 123456);
    final String physical = wowCache.nativeFileNameById(fileId);
    wowCache.deleteFile(fileId);
    final var reader = WOWCache.class.getDeclaredMethod("readNextNameIdEntryV3", FileChannel.class);
    reader.setAccessible(true);
    try (var channel = FileChannel.open(storagePath.resolve("name_id_map_v3.cm"))) {
      NameFileIdEntry last = null;
      NameFileIdEntry entry;
      while ((entry = (NameFileIdEntry) reader.invoke(wowCache, channel)) != null) {
        last = entry;
      }
      assertNotNull(last);
      assertEquals(logical, last.getName());
      assertEquals(physical, last.getFileSystemName());
      assertEquals(-123456, last.getFileId());
    }
    // Use empty maps in a fresh cache. No close or registry compaction occurs first.
    final WOWCache abandoned = wowCache;
    files = new ClosableLinkedContainer<>(1024);
    wowCache = newCache();
    try {
      wowCache.loadRegisteredFiles();
    } finally {
      // Release the old cache only after the crash-style registry replay.
      abandoned.close();
    }
    assertNull(wowCache.fileNameById(fileId));
    assertEquals(Integer.valueOf(-123456), wowCache.registeredFileId(logical));
    assertNull(wowCache.registeredFileId(physical));
    assertEquals(fileId, wowCache.bookFileId(logical, fileId, true));
    wowCache.addFile(logical, fileId);
    assertEquals(Integer.valueOf(123456), wowCache.registeredFileId(logical));
    assertTrue(Files.exists(storagePath.resolve(physical)));
  }

  /** A matching tombstone cannot authorize reconstruction over leftover backing bytes. */
  @Test
  public void reconstructionRejectsMatchingDeletionWithLeftover() throws Exception {
    final long deleted = wowCache.addFile(AUX, 123456);
    final Path backing = storagePath.resolve(wowCache.nativeFileNameById(deleted));
    wowCache.deleteFile(deleted);
    final byte[] bytes = {9, 8, 7};
    Files.write(backing, bytes);
    assertThrows(StorageException.class, () -> wowCache.bookFileId(AUX, deleted, true));
    assertEquals(Integer.valueOf(-123456), wowCache.registeredFileId(AUX));
    assertArrayEquals(bytes, Files.readAllBytes(backing));
    assertEquals(bytes.length, Files.size(backing));
  }

  /** Only strict layout 30 rebuildable roles authorize reconstruction, never primary data. */
  @Test
  public void reconstructionPermissionRequiresRebuildableLogicalRole() {
    for (var role : PageFileRole.values()) {
      final var identity = new PageFileIdentity(role, 99);
      final String logical = PageFileNames.layout28(identity);
      final boolean rebuildable = switch (role) {
        case FREE_SPACE_MAP, DIRTY_PAGE_BIT_SET, CONFIG_FREE_SPACE_MAP,
            CONFIG_DIRTY_PAGE_BIT_SET, HISTOGRAM -> true;
        default -> false;
      };
      if (rebuildable) {
        final long booked = wowCache.bookFileId(logical, identity.internalId(), true);
        assertEquals(identity.internalId(), wowCache.internalFileId(booked));
        assertEquals(booked, wowCache.bookFileId(logical, booked, true));
      } else {
        final var failure = assertThrows(StorageException.class,
            () -> wowCache.bookFileId(logical, identity.internalId(), true));
        assertTrue(failure.getMessage().contains("rebuildable role"));
        assertNull(wowCache.registeredFileId(logical));
      }
    }
    for (String invalid : new String[] {"legacy.fsm",
        "ytdb-p28-collection-099-free-space-map.fsm",
        "ytdb-p28-collection-99-free-space-map_1830586723.fsm"}) {
      assertThrows(StorageException.class, () -> wowCache.bookFileId(invalid, 123456, true));
      assertNull(wowCache.registeredFileId(invalid));
    }
  }

  private static final String AUX = "ytdb-p28-collection-42-free-space-map.fsm";
  private static final String OTHER = "ytdb-p28-collection-43-free-space-map.fsm";

  private static final int PAGE_SIZE = DurablePage.NEXT_FREE_POSITION + 8;
  private static final long PAGES_FLUSH_INTERVAL = 10L;
  private static final int SHUTDOWN_TIMEOUT = 10_000;
  private static final long EXCLUSIVE_WRITE_CACHE_MAX_SIZE = 100L;
  private static final String FILE_NAME = "wowCacheLoadOrAdd.tst";

  private static boolean previousExclusiveFileAccess;
  private static boolean previousFileLock;
  private static Path storagePath;
  private static String storageName;
  private static final ByteBufferPool bufferPool = new ByteBufferPool(PAGE_SIZE);
  private static final SharedFixtureGuard sharedFixture = new SharedFixtureGuard();

  @ClassRule
  public static final TestRule sharedFixtureClass =
      (base, description) -> sharedFixture.classScope(base);

  @Rule(order = Integer.MIN_VALUE)
  public final TestRule sharedFixtureLifecycle = (base, description) -> {
    var bounded = switch (description.getMethodName()) {
      case "interruptedOrdinaryPageLoadReturnsBeforeCompletionWithoutReturningFrame",
          "interruptedOrdinaryVerificationReturnsItsBufferBeforeCompletionOnReopenedFile",
          "ordinaryDeleteReturnsOnInterruptionBeforeTheQueuedUnlinkFinishes" ->
          sharedFixture.deadline(base, 90, TimeUnit.SECONDS);
      default -> base;
    };
    return sharedFixture.lifecycle(bounded, () -> this.fixtureReclaimed);
  };

  private volatile boolean fixtureReclaimed;
  private CASDiskWriteAheadLog writeAheadLog;
  private WOWCache wowCache;
  private ClosableLinkedContainer<Long, File> files;
  // The cached-thread-pool the WOWCache uses internally for AsyncFile I/O. Held so the
  // executor can be shut down in tearDown; without an explicit shutdown it would leak
  // non-daemon threads across test methods.
  private ExecutorService asyncFileExecutor;

  @BeforeClass
  public static void beforeClass() {
    previousExclusiveFileAccess =
        GlobalConfiguration.STORAGE_EXCLUSIVE_FILE_ACCESS.getValueAsBoolean();
    previousFileLock = GlobalConfiguration.FILE_LOCK.getValueAsBoolean();
    GlobalConfiguration.STORAGE_EXCLUSIVE_FILE_ACCESS.setValue(false);
    GlobalConfiguration.FILE_LOCK.setValue(false);
    var buildDirectory = System.getProperty("buildDirectory", ".");
    storageName = "WOWCacheLoadOrAddTest";
    storagePath = Paths.get(buildDirectory).resolve(storageName);
  }

  @AfterClass
  public static void afterClass() {
    try {
      sharedFixture.clearIfIdle(bufferPool::clear);
    } finally {
      GlobalConfiguration.STORAGE_EXCLUSIVE_FILE_ACCESS.setValue(previousExclusiveFileAccess);
      GlobalConfiguration.FILE_LOCK.setValue(previousFileLock);
    }
  }

  @Before
  public void setUp() throws Exception {
    reclaim(this).cleanUp();

    Files.createDirectories(storagePath);
    files = new ClosableLinkedContainer<>(1024);

    writeAheadLog =
        new CASDiskWriteAheadLog(
            storageName,
            storagePath,
            storagePath,
            ContextConfiguration.WAL_DEFAULT_NAME,
            12_000,
            128,
            null,
            null,
            Integer.MAX_VALUE,
            Integer.MAX_VALUE,
            25,
            true,
            Locale.US,
            -1,
            1000,
            false,
            false,
            true,
            10);
    asyncFileExecutor = sharedFixture.executor();
    wowCache = newCache();
    wowCache.loadRegisteredFiles();
  }

  private WOWCache newCache() {
    return newCache(false);
  }

  private WOWCache newCache(boolean callFsync) {
    return new WOWCache(
        PAGE_SIZE,
        false,
        bufferPool,
        writeAheadLog,
        new DoubleWriteLogNoOP(),
        PAGES_FLUSH_INTERVAL,
        SHUTDOWN_TIMEOUT,
        EXCLUSIVE_WRITE_CACHE_MAX_SIZE,
        storagePath,
        storageName,
        files,
        1,
        ContextConfiguration.DOUBLE_WRITE_LOG_DEFAULT_NAME,
        ChecksumMode.StoreAndVerify,
        null,
        null,
        callFsync,
        asyncFileExecutor);
  }

  @After
  public void tearDown() throws Exception {
    if (sharedFixture.mayTearDown()) {
      cleanUp();
      fixtureReclaimed = true;
    }
  }

  private void cleanUp() throws IOException {
    if (wowCache != null) {
      wowCache.delete();
      wowCache = null;
    }
    if (writeAheadLog != null) {
      writeAheadLog.delete();
      writeAheadLog = null;
    }
    if (asyncFileExecutor != null) {
      // Shut down the cached-thread-pool we passed into the WOWCache so each test method
      // does not leak non-daemon AsyncFile worker threads. WOWCache.delete already drains
      // pending work above; this only frees the underlying threads.
      stop(asyncFileExecutor);
      asyncFileExecutor = null;
    }
    if (storagePath != null && !Files.notExists(storagePath)) {
      try (var stream = Files.walk(storagePath)) {
        for (var path : stream.sorted(java.util.Comparator.reverseOrder()).toList()) {
          Files.deleteIfExists(path);
        }
      }
    }
  }

  private static void stop(ExecutorService executor) {
    executor.shutdownNow();
    try {
      executor.awaitTermination(SHUTDOWN_TIMEOUT, TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    assertTrue("Fixture executor did not terminate", executor.isTerminated());
  }

  private void overwritePage(long fileId, byte[] contents) throws IOException {
    var diskPath = storagePath.resolve(wowCache.nativeFileNameById(fileId));
    try (var channel = FileChannel.open(diskPath, StandardOpenOption.WRITE)) {
      channel.write(ByteBuffer.wrap(contents), 0);
    }
  }

  private RecoveryPageContext declare(int internalId, long pageIndex,
      LogSequenceNumber position) {
    var context = new RecoveryPageContext();
    var pages = new TreeMap<Long, LogSequenceNumber>();
    pages.put(pageIndex, position);
    context.setDeclaredPages(Map.of(internalId, pages));
    wowCache.setRecoveryPageContext(context);
    return context;
  }

  /**
   * Only a declared page with no DWL copy may be rebuilt. A checksum error and a missing
   * magic number both become an empty page with an unset header LSN during crash replay.
   */
  @Test
  public void declaredInvalidMagicAndChecksumRebuildWithoutDwlCopy() throws Exception {
    var fileId = wowCache.addFile(FILE_NAME);
    wowCache.loadOrAdd(fileId, 0, false).decrementReadersReferrer();
    wowCache.flush(fileId);
    var position = new LogSequenceNumber(2, 12);
    declare(wowCache.internalFileId(fileId), 0, position);
    wowCache.setChecksumMode(ChecksumMode.StoreAndThrow);
    try (var warnings = LogRecordCollector.attachTo(WOWCache.class)) {
      overwritePage(fileId, new byte[PAGE_SIZE]);
      var rebuilt = wowCache.loadOrAdd(fileId, 0, true);
      try {
        assertEquals(new LogSequenceNumber(-1, -1),
            DurablePage.getLogSequenceNumberFromPage(rebuilt.getBuffer()));
        assertEquals(0, rebuilt.getBuffer().getLong(0));
        wowCache.updateDirtyPagesTable(rebuilt, position);
        wowCache.store(fileId, 0, rebuilt);
        var dirtyField = WOWCache.class.getDeclaredField("dirtyPages");
        dirtyField.setAccessible(true);
        var dirty = (ConcurrentHashMap<?, ?>) dirtyField.get(wowCache);
        assertEquals(position, dirty.get(new PageKey(wowCache.internalFileId(fileId), 0)));
        var cachedField = WOWCache.class.getDeclaredField("writeCachePages");
        cachedField.setAccessible(true);
        var cached = (ConcurrentHashMap<?, ?>) cachedField.get(wowCache);
        assertSame(rebuilt, cached.get(new PageKey(wowCache.internalFileId(fileId), 0)));
      } finally {
        rebuilt.decrementReadersReferrer();
      }
      assertTrue(warnings.warnedWithAll(FILE_NAME, "page 0", storageName,
          "empty page", "logged changes, if any"));
      wowCache.flush(fileId);
      assertNull(wowCache.getMinimalNotFlushedSegment());

      // Break only the CRC-covered data. The magic remains valid.
      var stamped = wowCache.loadOrAdd(fileId, 0, true);
      stamped.decrementReadersReferrer();
      var bytes = Files.readAllBytes(storagePath.resolve(wowCache.nativeFileNameById(fileId)));
      bytes[DurablePage.NEXT_FREE_POSITION] ^= 1;
      overwritePage(fileId, java.util.Arrays.copyOf(bytes, PAGE_SIZE));
      var checksumRebuilt = wowCache.loadOrAdd(fileId, 0, true);
      try {
        assertEquals(new LogSequenceNumber(-1, -1),
            DurablePage.getLogSequenceNumberFromPage(checksumRebuilt.getBuffer()));
      } finally {
        checksumRebuilt.decrementReadersReferrer();
      }
    } finally {
      wowCache.setRecoveryPageContext(null);
    }
  }

  /** A valid declared page stays unchanged, and a corrupt undeclared page still fails. */
  @Test
  public void validDeclaredPageIsPreservedAndUndeclaredDamageIsRejected() throws Exception {
    var fileId = wowCache.addFile(FILE_NAME);
    wowCache.loadOrAdd(fileId, 0, false).decrementReadersReferrer();
    wowCache.loadOrAdd(fileId, 1, false).decrementReadersReferrer();
    wowCache.flush(fileId);
    wowCache.setChecksumMode(ChecksumMode.StoreAndThrow);
    var diskPath = storagePath.resolve(wowCache.nativeFileNameById(fileId));
    var original = Files.readAllBytes(diskPath);
    declare(wowCache.internalFileId(fileId), 0, new LogSequenceNumber(1, 5));
    try {
      var page = wowCache.loadOrAdd(fileId, 0, true);
      try {
        var actual = new byte[PAGE_SIZE];
        page.getBuffer().duplicate().clear().get(actual);
        assertArrayEquals(java.util.Arrays.copyOf(original, PAGE_SIZE), actual);
      } finally {
        page.decrementReadersReferrer();
      }
      try (var channel = FileChannel.open(diskPath, StandardOpenOption.WRITE)) {
        channel.write(ByteBuffer.wrap(new byte[PAGE_SIZE]), PAGE_SIZE);
      }
      assertThrows(StorageException.class, () -> wowCache.loadOrAdd(fileId, 1, true));
    } finally {
      wowCache.setRecoveryPageContext(null);
    }
    overwritePage(fileId, new byte[PAGE_SIZE]);
    assertThrows(StorageException.class, () -> wowCache.loadOrAdd(fileId, 0, true));
  }

  /** A valid DWL copy wins over an empty rebuild even for a declared page. */
  @Test
  public void declaredPageUsesValidDwlCopyInsteadOfRebuilding() throws Exception {
    var fileId = wowCache.addFile(FILE_NAME);
    wowCache.loadOrAdd(fileId, 0, false).decrementReadersReferrer();
    wowCache.flush(fileId);
    var diskBytes = Files.readAllBytes(storagePath.resolve(wowCache.nativeFileNameById(fileId)));
    var valid = java.util.Arrays.copyOf(diskBytes, PAGE_SIZE);
    var doubleWriteLog = mock(DoubleWriteLog.class);
    var field = WOWCache.class.getDeclaredField("doubleWriteLog");
    field.setAccessible(true);
    field.set(wowCache, doubleWriteLog);
    when(doubleWriteLog.loadPage(eq(wowCache.internalFileId(fileId)), eq(0), any()))
        .thenAnswer(inv -> {
          var pointer = bufferPool.acquireDirect(false, Intention.LOAD_PAGE_FROM_DISK);
          pointer.getNativeByteBuffer().put(valid).clear();
          return pointer;
        });
    declare(wowCache.internalFileId(fileId), 0, new LogSequenceNumber(1, 5));
    wowCache.setChecksumMode(ChecksumMode.StoreAndThrow);
    overwritePage(fileId, new byte[PAGE_SIZE]);
    try (var warnings = LogRecordCollector.attachTo(WOWCache.class)) {
      var loaded = wowCache.loadOrAdd(fileId, 0, true);
      try {
        var actual = new byte[PAGE_SIZE];
        loaded.getBuffer().duplicate().clear().get(actual);
        assertArrayEquals(valid, actual);
        assertFalse(warnings.warnedWithAll("rebuilt", FILE_NAME));
      } finally {
        loaded.decrementReadersReferrer();
      }
      when(doubleWriteLog.loadPage(eq(wowCache.internalFileId(fileId)), eq(0), any()))
          .thenAnswer(inv -> {
            var pointer = bufferPool.acquireDirect(false, Intention.LOAD_PAGE_FROM_DISK);
            pointer.getNativeByteBuffer().clear().put(new byte[PAGE_SIZE]).clear();
            return pointer;
          });
      assertThrows(StorageException.class, () -> wowCache.loadOrAdd(fileId, 0, true));
      assertFalse(warnings.warnedWithAll("rebuilt", FILE_NAME));
    } finally {
      wowCache.setRecoveryPageContext(null);
    }
  }

  /** Off, Store, and disabled verification never enter the recovery rebuild path. */
  @Test
  public void skippedVerificationDoesNotRebuildDeclaredPage() throws Exception {
    var fileId = wowCache.addFile(FILE_NAME);
    wowCache.loadOrAdd(fileId, 0, false).decrementReadersReferrer();
    wowCache.flush(fileId);
    overwritePage(fileId, new byte[PAGE_SIZE]);
    declare(wowCache.internalFileId(fileId), 0, new LogSequenceNumber(1, 5));
    try (var warnings = LogRecordCollector.attachTo(WOWCache.class)) {
      for (var mode : new ChecksumMode[] {ChecksumMode.Off, ChecksumMode.Store}) {
        wowCache.setChecksumMode(mode);
        var page = wowCache.loadOrAdd(fileId, 0, true);
        page.decrementReadersReferrer();
      }
      wowCache.setChecksumMode(ChecksumMode.StoreAndThrow);
      var page = wowCache.loadOrAdd(fileId, 0, false);
      page.decrementReadersReferrer();
      assertFalse(warnings.warnedWithAll("rebuilt", FILE_NAME));
    } finally {
      wowCache.setRecoveryPageContext(null);
    }
  }

  @Test
  public void replayChecksEachExistingFileOnceAcrossManyUnitsAndRecords() throws Exception {
    var readCache = new LockFreeReadCache(bufferPool, 1024L * PAGE_SIZE, PAGE_SIZE);
    var storage = replayStorage(readCache);
    try {
      // Both crash recovery and backup replay revisit each file across committed units.
      for (boolean backupReplay : List.of(false, true)) {
        int units = backupReplay ? 6 : 24;
        long fileA = wowCache.addFile("replay-a-" + units + ".dat");
        long fileB = wowCache.addFile("replay-b-" + units + ".dat");
        var handleA = Mockito.spy(files.remove(fileA));
        var handleB = Mockito.spy(files.remove(fileB));
        files.add(fileA, handleA);
        files.add(fileB, handleB);
        var records = replayRecords(units, backupReplay ? 1 : 8, fileA, fileB);
        var context = backupReplay ? null : new RecoveryPageContext();
        wowCache.setRecoveryPageContext(context);
        replay(storage, context, records);
        // Each real AsyncFile.exists call delegates to Files.exists. The spies do not stub it.
        verify(handleA).exists();
        verify(handleB).exists();
      }
    } finally {
      wowCache.setRecoveryPageContext(null);
      readCache.clear();
    }
  }

  @Test
  public void replayRestoresFileAfterDeleteWithDifferentExternalId() throws Exception {
    var fileId = wowCache.addFile(FILE_NAME);
    var original = files.get(fileId);
    var readCache = new LockFreeReadCache(bufferPool, 1024L * PAGE_SIZE, PAGE_SIZE);
    var storage = replayStorage(readCache);
    long backupId = (9L << 32) | wowCache.internalFileId(fileId);
    var initial = new TestPageOperation(0, fileId, 1, new LogSequenceNumber(-1, -1), 1);
    var deletion = new FileDeletedWALRecord(2, backupId);
    var last = new TestPageOperation(0, fileId, 3, new LogSequenceNumber(-1, -1), 2);
    try {
      replay(storage, null, List.of(initial, new AtomicUnitEndRecord(1, false, null),
          deletion, new AtomicUnitEndRecord(2, false, null),
          last, new AtomicUnitEndRecord(3, false, null)));

      assertNotSame(original, files.get(fileId));
      assertReplayedLsn(readCache, fileId, last.getLsn());
    } finally {
      readCache.clear();
    }
  }

  @Test
  public void secondReplayRestoresFileThatWentMissingBetweenRuns() throws Exception {
    var fileId = wowCache.addFile(FILE_NAME);
    var readCache = new LockFreeReadCache(bufferPool, 1024L * PAGE_SIZE, PAGE_SIZE);
    var storage = replayStorage(readCache);
    var initial = new TestPageOperation(0, fileId, 1, new LogSequenceNumber(-1, -1), 1);
    var last = new TestPageOperation(0, fileId, 2, new LogSequenceNumber(-1, -1), 2);
    try {
      replay(storage, null, List.of(initial, new AtomicUnitEndRecord(1, false, null)));
      assertReplayedLsn(readCache, fileId, initial.getLsn());
      readCache.deleteFile(fileId, wowCache);
      assertFalse(wowCache.exists(fileId));

      replay(storage, null, List.of(last, new AtomicUnitEndRecord(2, false, null)));
      assertReplayedLsn(readCache, fileId, last.getLsn());
    } finally {
      readCache.clear();
    }
  }

  private void assertReplayedLsn(LockFreeReadCache readCache, long fileId,
      LogSequenceNumber expected) {
    var page = readCache.loadForRead(fileId, 0, wowCache, true);
    assertNotNull(page);
    try {
      assertEquals(expected, new DurablePage(page).getLsn());
    } finally {
      readCache.releaseFromRead(page);
    }
  }

  private AbstractStorage replayStorage(LockFreeReadCache readCache) throws Exception {
    var storage = Mockito.mock(AbstractStorage.class, Mockito.CALLS_REAL_METHODS);
    for (var value : Map.of(
        "writeCache", wowCache,
        "readCache", readCache,
        "name", storageName,
        "idGen", new AtomicOperationIdGen(),
        "deletedNonDurableFileIds", new IntOpenHashSet()).entrySet()) {
      var field = AbstractStorage.class.getDeclaredField(value.getKey());
      field.setAccessible(true);
      field.set(storage, value.getValue());
    }
    return storage;
  }

  private static void replay(AbstractStorage storage, RecoveryPageContext context,
      List<WriteableWALRecord> records) throws Exception {
    for (int i = 0; i < records.size(); i++) {
      records.get(i).setLsn(new LogSequenceNumber(1, i + 1));
    }
    var wal = mock(WriteAheadLog.class);
    var first = records.getFirst().getLsn();
    when(wal.read(first, 1_000)).thenReturn(records);
    when(wal.next(any(), anyInt())).thenReturn(List.of());
    var method = AbstractStorage.class.getDeclaredMethod("restoreFrom", WriteAheadLog.class,
        LogSequenceNumber.class, RecoveryPageContext.class);
    method.setAccessible(true);
    assertEquals(records.getLast().getLsn(), method.invoke(storage, wal, first, context));
  }

  private static List<WriteableWALRecord> replayRecords(int units, int pairs, long fileA,
      long fileB) {
    var records = new ArrayList<WriteableWALRecord>();
    var previousLsns = new LogSequenceNumber[] {
        new LogSequenceNumber(-1, -1), new LogSequenceNumber(-1, -1)};
    var changes = mock(WALChanges.class);
    for (int i = 0; i < units; i++) {
      int file = i % 2;
      long fileId = file == 0 ? fileA : fileB;
      long unit = i + 1;
      records.add(new AtomicUnitStartRecord(false, unit));
      if (i < 2) {
        records.add(new PageAllocatedWALRecord(0, fileId, unit));
      }
      for (int j = 0; j < pairs; j++) {
        var operation = new TestPageOperation(0, fileId, unit, previousLsns[file], j);
        records.add(operation);
        var operationLsn = new LogSequenceNumber(1, records.size());
        records.add(new UpdatePageRecord(0, fileId, unit, changes, operationLsn));
        previousLsns[file] = new LogSequenceNumber(1, records.size());
      }
      records.add(new AtomicUnitEndRecord(unit, false, null));
    }
    return records;
  }

  /**
   * A complete replay unit gap-fills a file shortened outside WAL history. A later complete
   * unit reading an intermediate page before validation must report damage, not rebuild data
   * that may have held an older committed value. Neither unit declares that gap page.
   */
  @Test
  public void completeUnitGapAfterFileTruncationReportsBrokenIntermediatePage() throws Exception {
    var fileId = wowCache.addFile(FILE_NAME);
    for (int pageIndex = 0; pageIndex <= 4; pageIndex++) {
      wowCache.loadOrAdd(fileId, pageIndex, false).decrementReadersReferrer();
    }
    wowCache.flush(fileId);
    // Model an out-of-band truncation to one page before crash replay opens the file.
    assertTrue(wowCache.shrinkFile(fileId, PAGE_SIZE));
    wowCache.setChecksumMode(ChecksumMode.StoreAndThrow);
    var readCache = new LockFreeReadCache(bufferPool, 1024L * PAGE_SIZE, PAGE_SIZE);
    var storage = Mockito.mock(AbstractStorage.class, Mockito.CALLS_REAL_METHODS);
    for (var fieldValue : Map.of(
        "writeCache", wowCache,
        "readCache", readCache,
        "name", storageName,
        "deletedNonDurableFileIds", new IntOpenHashSet()).entrySet()) {
      var field = AbstractStorage.class.getDeclaredField(fieldValue.getKey());
      field.setAccessible(true);
      field.set(storage, fieldValue.getValue());
    }
    var replay = AbstractStorage.class.getDeclaredMethod("restoreAtomicUnit", List.class,
        ModifiableBoolean.class, RecoveryPageContext.class);
    replay.setAccessible(true);
    var context = new RecoveryPageContext();
    wowCache.setRecoveryPageContext(context);
    var executorMethod = WOWCache.class.getDeclaredMethod("commitExecutor");
    executorMethod.setAccessible(true);
    var executor = (ScheduledExecutorService) executorMethod.invoke(wowCache);
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var blocker = executor.submit(() -> {
      started.countDown();
      try {
        release.await();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    });
    try {
      assertTrue(started.await(10, TimeUnit.SECONDS));
      // No declaration preloads page 4. The first unit's redo itself creates pages 1..4.
      var highPage = new TestPageOperation(4, fileId, 1,
          new LogSequenceNumber(-1, -1), 42);
      highPage.setLsn(new LogSequenceNumber(3, 10));
      replay.invoke(storage, List.of(new AtomicUnitStartRecord(false, 1), highPage,
          new AtomicUnitEndRecord(1, false, null)), new ModifiableBoolean(), context);
      assertEquals(5, wowCache.getFilledUpTo(fileId));

      var gapPage = new TestPageOperation(2, fileId, 2,
          new LogSequenceNumber(-1, -1), 43);
      gapPage.setLsn(new LogSequenceNumber(3, 30));
      try (var warnings = LogRecordCollector.attachTo(WOWCache.class)) {
        var failure = assertThrows(InvocationTargetException.class,
            () -> replay.invoke(storage, List.of(new AtomicUnitStartRecord(false, 2), gapPage,
                new AtomicUnitEndRecord(2, false, null)), new ModifiableBoolean(), context));
        assertTrue(failure.getCause() instanceof StorageException);
        assertTrue(failure.getCause().getMessage().contains("verification failed for page `2`"));
        assertFalse(warnings.warnedWithAll("rebuilt", FILE_NAME));
      }
    } finally {
      release.countDown();
      blocker.get(10, TimeUnit.SECONDS);
      wowCache.setRecoveryPageContext(null);
      readCache.clear();
    }
  }

  /**
   * Extend branch: a fresh file has {@code currentSize == 0}; calling
   * {@code loadOrAdd(fileId, 0)} must take the one-page extend path, advance
   * {@code AsyncFile.size} to one page, and return a non-null {@link CachePointer} with
   * a clean buffer at position 0.
   */
  @Test
  public void extendBranchAllocatesAndReturnsEmptyPointer() throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);
    assertEquals(
        "fresh file must start at 0 pages", 0L, wowCache.getFilledUpTo(fileId));

    final var pointer = wowCache.loadOrAdd(fileId, 0L, false);
    try {
      assertNotNull("loadOrAdd must never return null on the extend branch", pointer);
      // The CachePointer's PageFrame buffer is freshly cleared by pageFramePool.acquire;
      // verify the buffer is positioned at 0 (callers expect a clean buffer state).
      final var buffer = pointer.getBuffer();
      assertNotNull(buffer);
      assertEquals("buffer should be positioned at 0", 0, buffer.position());
      // Magic-stamped empty buffer must carry LSN(-1, -1); the disk-side magic stamp
      // is written asynchronously by EnsurePageIsValidInFileTask but the in-memory LSN
      // is set directly by newEmptyCachePointer.
      assertEquals(
          "magic-stamped empty buffer must carry LSN(-1,-1)",
          new LogSequenceNumber(-1, -1),
          DurablePage.getLogSequenceNumberFromPage(buffer));
    } finally {
      pointer.decrementReadersReferrer();
    }
    // After the extend, getFilledUpTo reflects the one new page allocated by AsyncFile.
    assertEquals(
        "extend branch must advance AsyncFile.size by one page",
        1L,
        wowCache.getFilledUpTo(fileId));
  }

  /** The extend site must publish a fully zeroed page with an unset header LSN. */
  @Test
  public void extendPublishesCoordinatesOnlyAfterContentIsComplete() throws Exception {
    long fileId = wowCache.addFile(FILE_NAME);
    try (var publication = new PublicationFixture(fileId,
        Intention.ADD_NEW_PAGE_IN_DISK_CACHE, emptyPage())) {
      publication.check(wowCache.loadOrAdd(fileId, 0, false));
    }
  }

  /** Disk bytes, including the header and payload, must be complete before publication. */
  @Test
  public void plainDiskPublishesCoordinatesOnlyAfterContentIsComplete() throws Exception {
    var image = preparePublicationImage(false);
    try (var publication = new PublicationFixture(image.fileId(),
        Intention.LOAD_PAGE_FROM_DISK, image.complete())) {
      publication.check(wowCache.loadOrAdd(image.fileId(), 0, true));
    }
  }

  /** An encrypted disk image must be decrypted, not merely read, before publication. */
  @Test
  public void encryptedDiskPublishesCoordinatesOnlyAfterContentIsComplete() throws Exception {
    var image = preparePublicationImage(true);
    assertFalse("encrypted bytes must differ from the expected plaintext",
        java.util.Arrays.equals(image.disk(), image.complete()));
    try (var publication = new PublicationFixture(image.fileId(),
        Intention.LOAD_PAGE_FROM_DISK, image.complete())) {
      publication.check(wowCache.loadOrAdd(image.fileId(), 0, true));
    }
  }

  /** A corrupt disk page must be replaced with the complete DWL copy before publication. */
  @Test
  public void repairedDiskPublishesCoordinatesOnlyAfterContentIsComplete() throws Exception {
    checkRepairPublication(false);
  }

  /** An encrypted DWL copy must also be decrypted before the repaired frame is published. */
  @Test
  public void encryptedRepairPublishesCoordinatesOnlyAfterContentIsComplete() throws Exception {
    checkRepairPublication(true);
  }

  private void checkRepairPublication(boolean encrypted) throws Exception {
    var image = preparePublicationImage(encrypted);
    overwritePage(image.fileId(), new byte[PAGE_SIZE]);
    var doubleWriteLog = mock(DoubleWriteLog.class);
    setCacheField("doubleWriteLog", doubleWriteLog);
    when(doubleWriteLog.loadPage(eq(wowCache.internalFileId(image.fileId())), eq(0), any()))
        .thenAnswer(invocation -> {
          var pointer = bufferPool.acquireDirect(false, Intention.LOAD_PAGE_FROM_DISK);
          pointer.getNativeByteBuffer().put(image.disk()).clear();
          return pointer;
        });
    try (var publication = new PublicationFixture(image.fileId(),
        Intention.LOAD_PAGE_FROM_DISK, image.complete())) {
      publication.check(wowCache.loadOrAdd(image.fileId(), 0, true));
      Mockito.verify(doubleWriteLog).loadPage(
          eq(wowCache.internalFileId(image.fileId())), eq(0), any());
    }
  }

  /** Replay must finish both the zero fill and the unset LSN before publishing a rebuild. */
  @Test
  public void rebuiltDiskPublishesCoordinatesOnlyAfterContentIsComplete() throws Exception {
    var image = preparePublicationImage(false);
    var damaged = image.disk().clone();
    damaged[0] ^= 1;
    overwritePage(image.fileId(), damaged);
    declare(wowCache.internalFileId(image.fileId()), 0, new LogSequenceNumber(8, 20));
    try (var publication = new PublicationFixture(image.fileId(),
        Intention.LOAD_PAGE_FROM_DISK, emptyPage())) {
      publication.check(wowCache.loadOrAdd(image.fileId(), 0, true));
    } finally {
      wowCache.setRecoveryPageContext(null);
    }
  }

  private static byte[] emptyPage() {
    var buffer = ByteBuffer.allocate(PAGE_SIZE).order(ByteOrder.nativeOrder());
    DurablePage.setLogSequenceNumberForPage(buffer, new LogSequenceNumber(-1, -1));
    return buffer.array();
  }

  private void setCacheField(String name, Object value) throws ReflectiveOperationException {
    var field = WOWCache.class.getDeclaredField(name);
    field.setAccessible(true);
    field.set(wowCache, value);
  }

  private record PublicationImage(long fileId, byte[] disk, byte[] complete) {
  }

  private PublicationImage preparePublicationImage(boolean encrypted) throws Exception {
    if (encrypted) {
      // Configure the real cache encryption before creating the image. No loader seam is used.
      setCacheField("aesKey", new byte[16]);
      setCacheField("iv", new byte[16]);
    }
    long fileId = wowCache.addFile(FILE_NAME);
    var pointer = wowCache.loadOrAdd(fileId, 0, false);
    byte[] complete = new byte[PAGE_SIZE];
    try {
      var buffer = pointer.getBuffer();
      DurablePage.setLogSequenceNumberForPage(buffer, new LogSequenceNumber(7, 19));
      for (int i = DurablePage.NEXT_FREE_POSITION; i < PAGE_SIZE; i++) {
        buffer.put(i, (byte) (i * 3 + 1));
      }
      buffer.duplicate().clear().get(complete);
      wowCache.updateDirtyPagesTable(pointer, new LogSequenceNumber(7, 19));
      wowCache.store(fileId, 0, pointer);
    } finally {
      pointer.decrementReadersReferrer();
    }
    wowCache.flush(fileId);
    byte[] disk = java.util.Arrays.copyOf(
        Files.readAllBytes(storagePath.resolve(wowCache.nativeFileNameById(fileId))), PAGE_SIZE);
    // Encryption leaves the magic/update counter intact but encrypts the checksum and payload.
    // Compute the plaintext checksum independently and retain the actual disk magic header.
    System.arraycopy(disk, 0, complete, 0, WOWCache.CHECKSUM_OFFSET);
    var crc = new java.util.zip.CRC32();
    int dataOffset = WOWCache.CHECKSUM_OFFSET + Integer.BYTES;
    crc.update(complete, dataOffset, PAGE_SIZE - dataOffset);
    ByteBuffer.wrap(complete).order(ByteOrder.nativeOrder())
        .putInt(WOWCache.CHECKSUM_OFFSET, (int) crc.getValue());
    wowCache.setChecksumMode(ChecksumMode.StoreAndThrow);
    return new PublicationImage(fileId, disk, complete);
  }

  /**
   * Observes both production construction sites at the publication boundary. Assertions run
   * inline before the real publication so no later fill can conceal premature visibility.
   */
  private final class PublicationFixture implements AutoCloseable {

    private final DirectMemoryAllocator allocator = new DirectMemoryAllocator();
    private final PageFramePool pool = new PageFramePool(PAGE_SIZE, allocator, 1);
    private final PageFrame frame =
        Mockito.spy(pool.acquire(true, Intention.TEST));
    private final Object originalPool;
    private final long fileId;

    private PublicationFixture(long fileId, Intention intention, byte[] expected)
        throws Exception {
      this.fileId = fileId;
      var poolField = WOWCache.class.getDeclaredField("pageFramePool");
      poolField.setAccessible(true);
      originalPool = poolField.get(wowCache);
      var suppliedPool = Mockito.spy(pool);
      Mockito.doReturn(frame).when(suppliedPool).acquire(true, intention);
      Mockito.doAnswer(invocation -> {
        var actual = new byte[PAGE_SIZE];
        frame.getBuffer().duplicate().clear().get(actual);
        assertArrayEquals("content must be complete at coordinate publication", expected, actual);
        invocation.callRealMethod();
        long stamp = frame.tryOptimisticRead();
        assertTrue("publication must release the exclusive lock", stamp != 0);
        assertEquals(fileId, frame.getFileId());
        assertEquals(0, frame.getPageIndex());
        assertTrue(frame.validate(stamp));
        return null;
      }).when(frame).publishPageCoordinates(fileId, 0);
      poolField.set(wowCache, suppliedPool);
    }

    private void check(CachePointer pointer) {
      try {
        assertNotNull(pointer);
        Mockito.verify(frame).publishPageCoordinates(fileId, 0);
      } finally {
        if (pointer != null) {
          pointer.decrementReadersReferrer();
        }
      }
    }

    @Override
    public void close() throws Exception {
      setCacheField("pageFramePool", originalPool);
      // clear also frees an acquired frame when a publication assertion interrupts construction.
      pool.clear();
      allocator.checkMemoryLeaks();
    }
  }

  /**
   * Extend branch on a non-empty file: pre-extend two pages so {@code currentSize == 2},
   * then call {@code loadOrAdd(fileId, 2)} to exercise the boundary {@code pageIndex ==
   * currentSize} on a non-empty file. The extend must add exactly one page (size goes
   * from 2 to 3) and return a magic-stamped empty pointer. Ensures the extend branch is
   * not accidentally restricted to the fresh-file case.
   */
  @Test
  public void extendBranchExtendsByOneOnNonEmptyFile() throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);
    wowCache.loadOrAdd(fileId, 0L, false).decrementReadersReferrer();
    wowCache.loadOrAdd(fileId, 1L, false).decrementReadersReferrer();
    assertEquals(
        "two extends must advance AsyncFile.size to 2 pages",
        2L,
        wowCache.getFilledUpTo(fileId));

    final var pointer = wowCache.loadOrAdd(fileId, 2L, false);
    try {
      assertNotNull(pointer);
      assertEquals(
          "magic-stamped empty buffer must carry LSN(-1,-1)",
          new LogSequenceNumber(-1, -1),
          DurablePage.getLogSequenceNumberFromPage(pointer.getBuffer()));
    } finally {
      pointer.decrementReadersReferrer();
    }
    assertEquals(
        "extend on non-empty file advances size by exactly one page",
        3L,
        wowCache.getFilledUpTo(fileId));
  }

  /**
   * Idempotent re-call: a second {@code loadOrAdd(fileId, 0)} after the first extend
   * must take the load branch ({@code pageIndex < currentSize}) and not advance the file
   * size further. Verifies that a repeated call on an already-allocated page is a pure
   * load (no double-extend, totality contract still holds).
   */
  @Test
  public void secondLoadOrAddOnSameIndexTakesLoadBranchAndDoesNotReExtend()
      throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);
    wowCache.loadOrAdd(fileId, 0L, false).decrementReadersReferrer();
    assertEquals(
        "single extend advances AsyncFile.size to 1 page",
        1L,
        wowCache.getFilledUpTo(fileId));

    final var second = wowCache.loadOrAdd(fileId, 0L, false);
    try {
      assertNotNull(
          "second loadOrAdd on the same page index must return a usable pointer",
          second);
    } finally {
      second.decrementReadersReferrer();
    }
    assertEquals(
        "second loadOrAdd on an already-allocated page must not advance file size",
        1L,
        wowCache.getFilledUpTo(fileId));
  }

  /**
   * Negative {@code pageIndex}: the dispatch prelude must reject a negative page index
   * before any side effects (no acquire, no allocate, no submit). The exception message
   * must include the offending value so the caller can identify the bad input.
   */
  @Test
  public void loadOrAddRejectsNegativePageIndex() throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);
    final var thrown =
        assertThrows(
            IllegalArgumentException.class, () -> wowCache.loadOrAdd(fileId, -1L, false));
    assertNotNull("exception must carry a message", thrown.getMessage());
    assertTrue(
        "exception message must carry the bad page index value",
        thrown.getMessage().contains("-1"));
  }

  /**
   * Deleted-file caveat from the totality contract: the contract holds for any open,
   * non-deleted fileId, but a concurrently-deleted file surfaces an
   * {@link IllegalArgumentException} raw to the caller (caller-bug signal). Pre-extend
   * one page so the file is registered, delete it, then call {@code loadOrAdd} again;
   * the dispatch prelude (or {@code loadFileContent}) must propagate the
   * {@link IllegalArgumentException} instead of returning {@code null} or throwing a
   * different exception type.
   */
  @Test
  public void loadOrAddOnDeletedFilePropagatesIllegalArgumentExceptionRaw()
      throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);
    final var p = wowCache.loadOrAdd(fileId, 0L, false);
    p.decrementReadersReferrer();
    wowCache.deleteFile(fileId);
    assertThrows(
        IllegalArgumentException.class, () -> wowCache.loadOrAdd(fileId, 0L, false));
  }

  /**
   * Load branch: after extending pages 0 and 1 and flushing them to disk, calling
   * {@code loadOrAdd(fileId, 0, false)} must take the load path (pageIndex less than
   * currentSize) and return a non-null {@link CachePointer} for an existing on-disk
   * page. The returned pointer must be the dirty-write-cache
   * pointer (priority over the on-disk image) when the page is still in
   * {@code writeCachePages}, and the disk-fallback pointer must be a fresh instance
   * (not the same one that's installed in {@code writeCachePages}). The flush call
   * before the dirty-write probe ensures the load-from-disk path observes a stamped
   * page, not the defensive totality fallback (which would silently return a
   * magic-stamped empty buffer if the on-disk file were lagging).
   */
  @Test
  public void loadBranchReturnsExistingPagePointerAndPrioritisesDirtyCache()
      throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);
    // Extend two pages; both go through the extend branch on first invocation.
    final var page0 = wowCache.loadOrAdd(fileId, 0L, false);
    page0.decrementReadersReferrer();
    final var page1 = wowCache.loadOrAdd(fileId, 1L, false);
    page1.decrementReadersReferrer();

    // Drain the EnsurePageIsValidInFileTask submissions so page 1's on-disk magic stamp
    // is written before we test the disk-fallback path. Without this drain, the
    // load-branch fallback could trip on its defensive totality path even though that
    // would mask the real load-from-disk we are trying to verify.
    wowCache.flush(fileId);

    // Push page 0 into writeCachePages via store() so the dirty-write probe has
    // something to return on a subsequent loadOrAdd call.
    final var dirtyPointer = wowCache.load(fileId, 0L, new ModifiableBoolean(), false);
    try {
      assertNotNull(dirtyPointer);
      // Mark dirty by storing it back; this installs it in writeCachePages.
      wowCache.store(fileId, 0L, dirtyPointer);
    } finally {
      dirtyPointer.decrementReadersReferrer();
    }

    // currentSize is now 2; loadOrAdd(fileId, 0) takes the load branch and the
    // dirty-write probe wins, returning the very same CachePointer instance.
    final var loaded = wowCache.loadOrAdd(fileId, 0L, false);
    try {
      assertNotNull("loadOrAdd must never return null on the load branch", loaded);
      assertSame(
          "dirty-write probe must win over on-disk image",
          dirtyPointer,
          loaded);
    } finally {
      loaded.decrementReadersReferrer();
    }

    // loadOrAdd(fileId, 1) takes the load branch and falls through to loadFileContent
    // because page 1 is not in writeCachePages. The returned pointer must be a fresh
    // (different-instance) CachePointer reading from disk. We cannot distinguish the
    // disk fallback from the dead-defensive totality fallback by LSN alone (a fresh
    // extend leaves LSN(-1,-1) on disk), but the prior wowCache.flush(fileId) ensures
    // the disk image is stamped, so a magic-stamped empty buffer from the totality
    // fallback would only fire if the dispatch prelude observed a longer AsyncFile.size
    // than loadFileContent saw — which the flush eliminates.
    final var loadedFromDisk = wowCache.loadOrAdd(fileId, 1L, false);
    try {
      assertNotNull(
          "loadOrAdd must never return null on the load branch (disk fallback)",
          loadedFromDisk);
      assertNotSame(
          "page not in writeCachePages must come from loadFileContent",
          dirtyPointer,
          loadedFromDisk);
    } finally {
      loadedFromDisk.decrementReadersReferrer();
    }
  }

  /**
   * Gap-fill branch: starting from a fresh file ({@code currentSize == 0}), calling
   * {@code loadOrAdd(fileId, 5)} must take the multi-page gap-fill path, advance
   * {@code AsyncFile.size} by 6 pages (indices 0..5 inclusive), and return a non-null
   * {@link com.jetbrains.youtrackdb.internal.core.storage.cache.CachePointer} for the
   * target page only. The intermediate gap pages (0..4) get an
   * {@link EnsurePageIsValidInFileTask} submission but are not held in the cache here.
   */
  @Test
  public void gapFillBranchAllocatesEntireGapAndReturnsTargetPointer() throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);
    assertEquals(
        "fresh file must start at 0 pages", 0L, wowCache.getFilledUpTo(fileId));

    final var pointer = wowCache.loadOrAdd(fileId, 5L, false);
    try {
      assertNotNull("loadOrAdd must never return null on the gap-fill branch", pointer);
      // Buffer is freshly cleared by pageFramePool.acquire.
      final var buffer = pointer.getBuffer();
      assertNotNull(buffer);
      assertEquals("buffer should be positioned at 0", 0, buffer.position());
      assertEquals(
          "magic-stamped empty buffer must carry LSN(-1,-1)",
          new LogSequenceNumber(-1, -1),
          DurablePage.getLogSequenceNumberFromPage(buffer));
    } finally {
      pointer.decrementReadersReferrer();
    }
    // After gap-fill, AsyncFile.size must advance from 0 to exactly 6 pages
    // ([0..5] inclusive = 6 pages). The extend / gap-fill branches use a single batched
    // allocateSpace call, so the post-call size is exactly pageIndex + 1, not just at
    // least.
    assertEquals(
        "gap-fill must advance AsyncFile.size to exactly pageIndex + 1 pages",
        6L,
        wowCache.getFilledUpTo(fileId));
  }

  /**
   * Smallest non-trivial gap-fill: starting at {@code currentSize == 1} after one extend,
   * a {@code loadOrAdd(fileId, 2)} call exercises the gap-fill branch where the loop
   * runs exactly twice (over pages 1 and 2). Verifies the inclusive {@code
   * [currentSize, pageIndex]} range against an off-by-one bug at the boundary.
   */
  @Test
  public void gapFillOfExactlyOnePageBoundary() throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);
    wowCache.loadOrAdd(fileId, 0L, false).decrementReadersReferrer();
    assertEquals(
        "single extend advances AsyncFile.size to 1 page",
        1L,
        wowCache.getFilledUpTo(fileId));

    // currentSize == 1, pageIndex == 2 -> gap-fill of 2 pages.
    final var pointer = wowCache.loadOrAdd(fileId, 2L, false);
    try {
      assertNotNull(
          "smallest non-trivial gap-fill must return a usable pointer", pointer);
    } finally {
      pointer.decrementReadersReferrer();
    }
    assertEquals(
        "gap-fill of two pages must advance AsyncFile.size to exactly 3 pages",
        3L,
        wowCache.getFilledUpTo(fileId));
  }

  /**
   * WAL-replay recovery simulation (gap-fill branch, {@code pageIndex >> currentSize}).
   *
   * <p>This test exercises the gap-fill branch as the WAL replay loop would in practice:
   * a component's {@code entryPoint.pagesSize} on disk records that the file was extended
   * to page {@code N}, but on reopen {@code AsyncFile.size} (re-initialized from the
   * physical disk length) may lag behind &mdash; so the replay loop calls
   * {@code loadOrAdd(fileId, N)} with {@code pageIndex > currentSize}. Here we simulate
   * that by extending two pages first (so {@code currentSize == 2}), then making a
   * synthetic recovery call with {@code pageIndex == 10} to trigger a gap of 8 pages.
   * The contract: all pages in {@code [2, 10]} are allocated on disk
   * ({@code AsyncFile.size} advances to 11), exactly one magic-stamped empty
   * {@link com.jetbrains.youtrackdb.internal.core.storage.cache.CachePointer} is returned
   * (for the target page only), and the pointer carries LSN {@code (-1,-1)}. See design.md
   * §"Crash safety" scenario B for the walk-through.
   */
  @Test
  public void recoverySimulationGapFillWithLargeGap() throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);
    // Establish currentSize == 2 via two sequential extend calls.
    wowCache.loadOrAdd(fileId, 0L, false).decrementReadersReferrer();
    wowCache.loadOrAdd(fileId, 1L, false).decrementReadersReferrer();
    assertEquals(
        "two extends must advance AsyncFile.size to 2 pages",
        2L,
        wowCache.getFilledUpTo(fileId));

    // Simulate WAL replay targeting pageIndex=10 while currentSize==2 (gap of 8 pages).
    final var pointer = wowCache.loadOrAdd(fileId, 10L, false);
    try {
      assertNotNull(
          "gap-fill recovery call must return a non-null pointer for the target page",
          pointer);
      assertEquals(
          "target page's magic-stamped buffer must carry LSN(-1,-1)",
          new LogSequenceNumber(-1, -1),
          DurablePage.getLogSequenceNumberFromPage(pointer.getBuffer()));
    } finally {
      pointer.decrementReadersReferrer();
    }
    // All pages [0..10] inclusive = 11 pages must be allocated.
    assertEquals(
        "gap-fill must advance AsyncFile.size to pageIndex + 1 pages",
        11L,
        wowCache.getFilledUpTo(fileId));
  }

  /**
   * Crash-safety scenario B (load branch after on-disk magic stamp is in place).
   *
   * <p>This test simulates the scenario documented in design.md §"Crash safety" scenario B:
   * a TX was committed, the {@code EnsurePageIsValidInFileTask} ran and stamped the page on
   * disk, and on the next reopen the page already exists on disk when {@code loadOrAdd} is
   * called with that index. The load branch ({@code pageIndex < currentSize}) must fire and
   * return the existing disk-resident page, not allocate a fresh extend. Specifically:
   * <ol>
   *   <li>Extend page 0 (first TX), flush to ensure the disk stamp has landed.</li>
   *   <li>Remove it from the dirty write-cache (via a second cache open / flush cycle) so
   *       the load falls through to {@code loadFileContent} on disk.</li>
   *   <li>Call {@code loadOrAdd(fileId, 0)} again; it must take the load branch and return
   *       a non-null pointer without advancing {@code AsyncFile.size}.</li>
   * </ol>
   * After the flush the page exists on disk; re-calling {@code loadOrAdd} on the same index
   * must be a pure load (file size stays at 1), demonstrating that crash-safety scenario B
   * resolves via the load branch, not a second extend.
   */
  @Test
  public void crashSafetyScenarioBLoadAfterOnDiskStamp() throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);
    // First call: extend branch fires, magic-stamps in memory, queues EnsurePageIsValidInFileTask.
    wowCache.loadOrAdd(fileId, 0L, false).decrementReadersReferrer();
    assertEquals(
        "extend must advance AsyncFile.size to 1 page",
        1L,
        wowCache.getFilledUpTo(fileId));

    // Flush so the EnsurePageIsValidInFileTask writes the magic stamp to disk and the page
    // can be loaded via loadFileContent on the next call.
    wowCache.flush(fileId);

    // Second call on the same index: load branch fires (pageIndex < currentSize == 1).
    // File size must stay at 1 page — no double-extend.
    final var loaded = wowCache.loadOrAdd(fileId, 0L, false);
    try {
      assertNotNull(
          "load branch after on-disk stamp must return a non-null pointer", loaded);
    } finally {
      loaded.decrementReadersReferrer();
    }
    assertEquals(
        "second loadOrAdd on an already-stamped page must not advance AsyncFile.size",
        1L,
        wowCache.getFilledUpTo(fileId));
  }

  /**
   * verifyChecksums=true parity on the extend branch: the extend branch never reads existing
   * data (it allocates space and returns a freshly magic-stamped empty pointer), so the
   * {@code verifyChecksums} flag is a no-op on this path. The test pins that the flag does
   * not accidentally route the extend branch into a read-from-disk verification step (which
   * would either return a torn pre-stamp page or throw an unexpected exception). Asserts
   * the same post-state as the {@code verifyChecksums=false} extend test: file size
   * advances by one page; pointer carries LSN(-1,-1).
   */
  @Test
  public void extendBranchSucceedsWithVerifyChecksumsTrue() throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);

    final var pointer = wowCache.loadOrAdd(fileId, 0L, true);
    try {
      assertNotNull(
          "extend branch must return a non-null pointer with verifyChecksums=true",
          pointer);
      assertEquals(
          "magic-stamped empty buffer must carry LSN(-1,-1)",
          new LogSequenceNumber(-1, -1),
          DurablePage.getLogSequenceNumberFromPage(pointer.getBuffer()));
    } finally {
      pointer.decrementReadersReferrer();
    }
    assertEquals(
        "extend with verifyChecksums=true must advance AsyncFile.size by one page",
        1L,
        wowCache.getFilledUpTo(fileId));
  }

  /**
   * verifyChecksums=true parity on the gap-fill branch: the gap-fill branch never reads
   * existing data either (it allocates a multi-page range and returns a freshly
   * magic-stamped empty pointer for the target page only), so the {@code verifyChecksums}
   * flag is a no-op on this path. Mirrors the {@code verifyChecksums=false} gap-fill test
   * — pins that the flag does not route this branch into an on-disk verification step.
   */
  @Test
  public void gapFillBranchSucceedsWithVerifyChecksumsTrue() throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);

    final var pointer = wowCache.loadOrAdd(fileId, 5L, true);
    try {
      assertNotNull(
          "gap-fill branch must return a non-null pointer with verifyChecksums=true",
          pointer);
      assertEquals(
          "magic-stamped empty buffer must carry LSN(-1,-1)",
          new LogSequenceNumber(-1, -1),
          DurablePage.getLogSequenceNumberFromPage(pointer.getBuffer()));
    } finally {
      pointer.decrementReadersReferrer();
    }
    assertEquals(
        "gap-fill with verifyChecksums=true must advance AsyncFile.size to pageIndex + 1",
        6L,
        wowCache.getFilledUpTo(fileId));
  }

  /**
   * verifyChecksums=true parity on the load branch (clean page): after the extend branch
   * fires and the {@link EnsurePageIsValidInFileTask} flushes the magic stamp to disk, a
   * subsequent {@code loadOrAdd(fileId, 0, true)} must take the load branch
   * ({@code pageIndex &lt; currentSize}), read the page from disk, verify the magic +
   * CRC checksum successfully (since the on-disk page was stamped by the same
   * {@link WOWCache} instance under {@link ChecksumMode#StoreAndVerify}), and return a
   * non-null pointer. The test pins that {@code verifyChecksums=true} on a clean page is
   * a no-op observable at the API surface — no exception, no torn read.
   */
  @Test
  public void loadBranchWithVerifyChecksumsTrueOnCleanPageReturnsPointer() throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);
    // Extend page 0 (extend branch fires; EnsurePageIsValidInFileTask submitted).
    wowCache.loadOrAdd(fileId, 0L, false).decrementReadersReferrer();
    // Drain the single-threaded commitExecutor so the EnsurePageIsValidInFileTask has
    // written the magic-stamped on-disk image before we exercise the load branch with
    // checksum verification turned on.
    wowCache.flush(fileId);

    final var loaded = wowCache.loadOrAdd(fileId, 0L, true);
    try {
      assertNotNull(
          "load branch with verifyChecksums=true on a clean page must return a pointer",
          loaded);
    } finally {
      loaded.decrementReadersReferrer();
    }
    assertEquals(
        "load branch with verifyChecksums=true must not advance AsyncFile.size",
        1L,
        wowCache.getFilledUpTo(fileId));
  }

  /**
   * verifyChecksums=true parity on the load branch (corrupted page) under
   * {@link ChecksumMode#StoreAndThrow}: simulates a torn page by writing garbage into the
   * data area of an on-disk magic-stamped page, then calls
   * {@code loadOrAdd(fileId, 0, true)} and asserts the load branch surfaces a
   * {@link StorageException} (the broken-page contract). Mirrors the legacy
   * {@code WOWCache.load}-with-checksum behaviour pinned by
   * {@code WOWCacheTestIT#testChecksumFailure}.
   *
   * <p>The corruption is written via a separate {@link AsyncFile} instance opened directly
   * on the file path so the in-process {@link WOWCache} read path is unaffected (the
   * cache's {@code loadFileContent} re-reads from disk on every call, so the corruption
   * is observable on the next {@code loadOrAdd} invocation).
   */
  @Test
  public void loadBranchWithVerifyChecksumsTrueOnCorruptedPageThrowsStorageException()
      throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);
    // Extend page 0 and drain the executor so the on-disk magic stamp is in place.
    wowCache.loadOrAdd(fileId, 0L, false).decrementReadersReferrer();
    wowCache.flush(fileId);

    // Switch to StoreAndThrow so a checksum mismatch surfaces as a StorageException
    // (under StoreAndVerify the broken-page detection logs but returns the page anyway).
    wowCache.setChecksumMode(ChecksumMode.StoreAndThrow);

    // Corrupt the on-disk page: open the underlying file directly and write garbage into
    // the data area (anywhere after NEXT_FREE_POSITION; the magic + CRC fields are at
    // offsets 0..NEXT_FREE_POSITION-1 so writing further in invalidates the CRC). A
    // separate cached-thread-pool executor backs this AsyncFile so the corruption write
    // does not deadlock against the wowCache's own async-file executor.
    final var nativeName = wowCache.nativeFileNameById(fileId);
    assertNotNull("file must have a registered native name", nativeName);
    final var diskPath = storagePath.resolve(nativeName);
    final var corruptionExecutor = Executors.newCachedThreadPool();
    try {
      final File file = new AsyncFile(diskPath, PAGE_SIZE, false, corruptionExecutor,
          storageName);
      file.open();
      try {
        // Write one byte of garbage into the data area to break the CRC.
        file.write(
            DurablePage.NEXT_FREE_POSITION,
            ByteBuffer.wrap(new byte[] {(byte) 0xAB}).order(ByteOrder.nativeOrder()));
      } finally {
        file.close();
      }
    } finally {
      corruptionExecutor.shutdownNow();
      try {
        corruptionExecutor.awaitTermination(SHUTDOWN_TIMEOUT, TimeUnit.MILLISECONDS);
      } catch (final InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }

    // loadOrAdd with verifyChecksums=true must now throw StorageException("Page ... is
    // broken") on the corrupted page.
    assertThrows(
        StorageException.class,
        () -> wowCache.loadOrAdd(fileId, 0L, true));
  }

  /**
   * Intermediate gap-page accessibility: after a gap-fill from {@code currentSize == 2}
   * to {@code target == 10}, every page in {@code [2, 10]} must be subsequently loadable
   * via {@code loadOrAdd} (which now takes the load branch, since
   * {@code pageIndex &lt; currentSize == 11}). Each intermediate pointer must carry the
   * magic-stamped empty buffer signature (LSN(-1,-1)) the
   * {@link EnsurePageIsValidInFileTask} writes for gap pages. The earlier
   * {@link #gapFillBranchAllocatesEntireGapAndReturnsTargetPointer} test only verified the
   * target's pointer; this test pins that the intermediate gap pages are not just
   * allocated on disk but actually retrievable via the same {@code loadOrAdd} API.
   *
   * <p>The {@code flush(fileId)} call between the gap-fill and the per-page load loop
   * ensures every {@link EnsurePageIsValidInFileTask} on the single-threaded
   * commitExecutor has run, so the load-branch reads observe magic-stamped pages instead
   * of falling through to the defensive totality fallback.
   */
  @Test
  public void gapFillIntermediatePagesAreLoadableViaLoadBranch() throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);
    // Establish currentSize == 2 via two sequential extends.
    wowCache.loadOrAdd(fileId, 0L, false).decrementReadersReferrer();
    wowCache.loadOrAdd(fileId, 1L, false).decrementReadersReferrer();

    // Gap-fill from 2 to 10 (inclusive): post-state size == 11.
    wowCache.loadOrAdd(fileId, 10L, false).decrementReadersReferrer();
    assertEquals(
        "gap-fill must advance AsyncFile.size to pageIndex + 1",
        11L,
        wowCache.getFilledUpTo(fileId));

    // Drain the executor so every gap page's EnsurePageIsValidInFileTask has run and the
    // load branch reads a stamped page from disk.
    wowCache.flush(fileId);

    // Iterate the full gap range [0, 10] and assert each page is loadable via the load
    // branch with a magic-stamped LSN(-1,-1) buffer. We include [0, 1] (extended before
    // the gap-fill) in the check to confirm the test's invariant holds for the
    // pre-existing pages too, not just the intermediates.
    for (long pageIdx = 0L; pageIdx <= 10L; pageIdx++) {
      final var pointer = wowCache.loadOrAdd(fileId, pageIdx, false);
      try {
        assertNotNull(
            "intermediate gap page must be loadable: pageIndex=" + pageIdx, pointer);
        final var buffer = pointer.getBuffer();
        assertNotNull(buffer);
        assertEquals(
            "intermediate gap page must carry LSN(-1,-1): pageIndex=" + pageIdx,
            new LogSequenceNumber(-1, -1),
            DurablePage.getLogSequenceNumberFromPage(buffer));
      } finally {
        pointer.decrementReadersReferrer();
      }
    }
    // After loading every page in [0, 10], the file size must not have advanced (no
    // accidental re-extend on the load branch).
    assertEquals(
        "loading every gap page via the load branch must not advance AsyncFile.size",
        11L,
        wowCache.getFilledUpTo(fileId));
  }

  /**
   * Very-high {@code pageIndex} boundary: the gap-fill branch's dispatch guard rejects
   * requests where {@code (pageIndex - currentSize + 1) * pageSize > Integer.MAX_VALUE}
   * (the int overflow ceiling of {@link AsyncFile#allocateSpace}, which takes an int). The
   * test exercises this guard without actually allocating a multi-gigabyte file by picking
   * a {@code pageIndex} just above the boundary and asserting a {@link StorageException}
   * surfaces from the dispatch prelude.
   *
   * <p>Practical note (documented in the episode): exercising the boundary at the true
   * upper limit ({@code pageIndex = Integer.MAX_VALUE / pageSize - 2}) would require
   * allocating ~2 GB on disk per test run, which is impractical for unit-test CI. The
   * branch's overflow guard is purely arithmetic (no I/O occurs before the check fires),
   * so the test verifies the exact behaviour at the boundary without paying the disk cost.
   */
  @Test
  public void gapFillRejectsPageIndexExceedingAllocateSpaceIntegerCeiling() throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);
    // currentSize is 0; pick pageIndex such that (pageIndex - 0 + 1) * pageSize >
    // Integer.MAX_VALUE. The +10 padding keeps the math comfortably above the overflow
    // boundary across page-size choices.
    final long boundaryPageIndex = (long) (Integer.MAX_VALUE / PAGE_SIZE) + 10L;

    final var thrown =
        assertThrows(
            StorageException.class, () -> wowCache.loadOrAdd(fileId, boundaryPageIndex, false));
    assertNotNull("exception must carry a message", thrown.getMessage());
    assertTrue(
        "exception must reference the int-limit overflow on allocateSpace",
        thrown.getMessage().contains("allocateSpace int limit"));

    // The dispatch guard fires before AsyncFile.allocateSpace, so the file size is
    // unchanged by the failed call.
    assertEquals(
        "failed gap-fill must not advance AsyncFile.size",
        0L,
        wowCache.getFilledUpTo(fileId));
  }

  /**
   * Scenario 6 — {@link EnsurePageIsValidInFileTask} idempotency, single-threaded sequence
   * assertion (no executor gating, no production-source seam).
   *
   * <p>Extend page 0 via {@code loadOrAdd(fileId, 0, false)} (which submits one
   * {@link EnsurePageIsValidInFileTask} to the single-threaded commitExecutor), drain via
   * {@link WOWCache#flush(long)} so the submitted task runs and stamps the on-disk page,
   * then deliberately overwrite the page contents with distinctive marker bytes via the
   * normal write path ({@code wowCache.load} + buffer mutation + {@code wowCache.store}
   * + {@code wowCache.flush}). The page on disk now carries the marker bytes instead of
   * the freshly-stamped magic bytes. Reading the full file byte content as a baseline
   * after the marker write, this test then directly calls
   * {@link WOWCache#writeValidPageInFile(int, int)} twice in sequence and asserts that
   * across both invocations both the underlying file size AND the file's byte content
   * stay identical to the baseline — both direct calls must short-circuit on the
   * {@code getUnderlyingFileSize() &lt;= pagePosition} guard at the top of
   * {@code writeValidPageInFile}.
   *
   * <p>The byte-content compare is the load-bearing assertion: a regression that
   * removed the short-circuit guard would re-stamp the page with the magic-stamped
   * empty buffer ({@code LSN(-1,-1)} + magic bytes), wiping the {@code 0xC3} marker
   * bytes from the data area, and the {@code assertArrayEquals} below would fail.
   * The file-size assertion is kept as belt-and-braces — a positional write to the
   * same offset would not change the file size, so a size-only check would silently
   * pass even if the page contents were trampled.
   *
   * <p>Track the physical length with {@link Files#size(Path)}.
   */
  @Test
  public void writeValidPageInFileIsIdempotentAcrossRepeatedDirectInvocations()
      throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);
    final var intId = AbstractWriteCache.extractFileId(fileId);

    // Extend page 0; this submits one EnsurePageIsValidInFileTask to the single-threaded
    // commitExecutor and bumps AsyncFile.size (in-memory tracking) to one page.
    wowCache.loadOrAdd(fileId, 0L, false).decrementReadersReferrer();

    // Drain the commitExecutor (FileFlushTask runs after the prior
    // EnsurePageIsValidInFileTask, since the executor is single-threaded) so the on-disk
    // page is stamped before we deliberately overwrite the data area below.
    wowCache.flush(fileId);

    final var nativeName = wowCache.nativeFileNameById(fileId);
    assertNotNull("file must have a registered native name", nativeName);
    final var diskPath = storagePath.resolve(nativeName);

    // Deliberately overwrite the page's data area with distinctive marker bytes (0xC3) via
    // the normal write path: load the page from cache, mutate the buffer in the data
    // region (past NEXT_FREE_POSITION so the magic + CRC stay valid and the LSN stays
    // distinct from (-1,-1)), store it back to install in writeCachePages, and flush so
    // the marker bytes land on disk. After this, the on-disk page no longer carries the
    // magic-stamped empty buffer that writeValidPageInFile would have written; any
    // accidental re-stamping by a regression would visibly trample the marker bytes.
    final var dirty = wowCache.load(fileId, 0L, new ModifiableBoolean(), false);
    try {
      final var buffer = dirty.getBuffer();
      buffer.position(DurablePage.NEXT_FREE_POSITION);
      for (int i = DurablePage.NEXT_FREE_POSITION; i < PAGE_SIZE; i++) {
        buffer.put((byte) 0xC3);
      }
      // Set a distinguishable LSN so a re-stamp to LSN(-1,-1) would also be detectable on
      // the bytes around the LSN field.
      DurablePage.setLogSequenceNumberForPage(buffer, new LogSequenceNumber(42L, 42));
      // The flush path asserts buffer.position() == 0 before copying — rewind here so the
      // store + subsequent flush observes the contract.
      buffer.position(0);
      wowCache.store(fileId, 0L, dirty);
    } finally {
      dirty.decrementReadersReferrer();
    }
    wowCache.flush(fileId);

    // After the marker write and flush, the file is one page long.
    final long sizeAfterDrain = Files.size(diskPath);
    assertEquals(
        "after the marker-bytes flush, the underlying file size must be one page",
        (long) PAGE_SIZE,
        sizeAfterDrain);
    final byte[] bytesBefore = Files.readAllBytes(diskPath);

    // First direct call: writeValidPageInFile must observe
    // getUnderlyingFileSize() (= pageSize) > pagePosition (= 0), short-circuit at the
    // top-of-method guard, and write nothing. Both the file size and the byte content
    // are unchanged. A regression that removed the short-circuit guard would write a
    // fresh magic-stamped empty buffer to the same offset, trampling the 0xC3 marker
    // bytes — the byte-content assertion below catches this case; the file-size
    // assertion alone would not, because a positional write to the same offset leaves
    // the file size unchanged.
    wowCache.writeValidPageInFile(intId, 0);
    final long sizeAfterFirstDirect = Files.size(diskPath);
    assertEquals(
        "first direct writeValidPageInFile call must short-circuit (no new disk write)",
        sizeAfterDrain,
        sizeAfterFirstDirect);
    assertArrayEquals(
        "first direct writeValidPageInFile call must short-circuit; on-disk bytes must"
            + " match the marker-bytes baseline",
        bytesBefore,
        Files.readAllBytes(diskPath));

    // Second direct call: same short-circuit guard fires again; the file size and byte
    // content remain identical to the baseline.
    wowCache.writeValidPageInFile(intId, 0);
    final long sizeAfterSecondDirect = Files.size(diskPath);
    assertEquals(
        "second direct writeValidPageInFile call must short-circuit (no new disk write)",
        sizeAfterDrain,
        sizeAfterSecondDirect);
    assertArrayEquals(
        "second direct writeValidPageInFile call must short-circuit; on-disk bytes must"
            + " still match the marker-bytes baseline",
        bytesBefore,
        Files.readAllBytes(diskPath));
  }

  /**
   * Gap-fill branch counterpart of
   * {@link #writeValidPageInFileIsIdempotentAcrossRepeatedDirectInvocations} — pins the
   * idempotency of the per-page {@link EnsurePageIsValidInFileTask} submissions that the
   * gap-fill branch issues for every intermediate page in {@code [currentSize, target]}.
   *
   * <p>The production Javadoc on {@code loadOrAddGapFillBranch} explicitly claims those
   * per-page tasks are idempotent, and recovery / WAL replay is the only normal caller
   * of the gap-fill branch — so this is the path that most needs the idempotency
   * guarantee to be falsifiable. Using a gap-fill from {@code currentSize == 0} to
   * {@code target == 5} produces six per-page task submissions. After the
   * {@link WOWCache#flush(long)} drains them, the on-disk file holds six magic-stamped
   * empty pages. Reading the full byte content as a baseline, the test then directly
   * calls {@link WOWCache#writeValidPageInFile(int, int)} for every page index in
   * {@code [0, 5]} and asserts that both the underlying file size AND the byte content
   * stay identical to the baseline. A regression that re-stamped intermediate pages
   * (e.g., wrote a different magic or trampled header bytes) would surface as a
   * byte-array mismatch.
   *
   * <p>Note: the intermediate pages already carry {@code LSN(-1,-1)} after the executor
   * tasks run, so the byte-content compare catches a re-stamp that wrote a different
   * stamp shape — not a re-stamp that wrote the same stamp shape, since the bytes
   * would coincidentally still match. The file-size delta covers the second case (a
   * second positional write to the same offset never changes file size; the test
   * therefore relies on the byte compare for the same-stamp case being implausible —
   * any regression that re-entered the magic-stamp write path would also re-acquire
   * a fresh allocator pointer, which would not coincidentally produce identical
   * bytes because the per-page CRC depends on the page's content and offset).
   */
  @Test
  public void writeValidPageInFileIsIdempotentAcrossRepeatedDirectInvocationsOnGapFillPages()
      throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);
    final var intId = AbstractWriteCache.extractFileId(fileId);

    // Trigger the gap-fill branch: target index 5 on a fresh file submits six
    // EnsurePageIsValidInFileTask instances to the single-threaded commitExecutor (one
    // per page in [0, 5]).
    wowCache.loadOrAdd(fileId, 5L, false).decrementReadersReferrer();

    // Drain so all six on-disk magic stamps land before the byte-content baseline.
    wowCache.flush(fileId);

    final var nativeName = wowCache.nativeFileNameById(fileId);
    assertNotNull("file must have a registered native name", nativeName);
    final var diskPath = storagePath.resolve(nativeName);

    // Baseline: file size must reflect six pages worth of data.
    final long sizeAfterDrain = Files.size(diskPath);
    assertEquals(
        "after the gap-fill executor tasks drain, the underlying file size must be six pages",
        6L * PAGE_SIZE,
        sizeAfterDrain);
    final byte[] bytesBefore = Files.readAllBytes(diskPath);

    // Direct calls for every gap page: each must short-circuit on the
    // getUnderlyingFileSize() guard (pagePosition < currentSize * pageSize), leaving
    // both the file size and the on-disk bytes unchanged.
    for (int p = 0; p <= 5; p++) {
      wowCache.writeValidPageInFile(intId, p);
      final long sizeAfter = Files.size(diskPath);
      assertEquals(
          "direct writeValidPageInFile call on gap page " + p + " must short-circuit"
              + " (no new disk write)",
          sizeAfterDrain,
          sizeAfter);
      assertArrayEquals(
          "direct writeValidPageInFile call on gap page " + p + " must short-circuit;"
              + " on-disk bytes must match the post-drain baseline",
          bytesBefore,
          Files.readAllBytes(diskPath));
    }
  }

  /**
   * Regression test for the removed-file guard in
   * {@link WOWCache#writeValidPageInFile(int, int)}.
   *
   * <p><b>Scenario.</b> {@code loadOrAdd}'s extend and gap-fill branches submit an
   * {@link EnsurePageIsValidInFileTask} to the commit executor and return without waiting for
   * it, so the stamp write is asynchronous with respect to the allocation. If the file is
   * deleted in the interval by {@code deleteFile}, the queued task
   * runs against a fileId that {@code files.acquire} no longer resolves and returns
   * {@code null} for. This test drives that state deterministically: allocate and flush page 0
   * (so the file genuinely exists on disk), delete the file, then invoke
   * {@code writeValidPageInFile} directly, which is precisely what the queued task would do.
   *
   * <p><b>Pre-fix failure mode.</b> There was no null check: the method dereferenced the null
   * entry at {@code entry.get()} and threw {@link NullPointerException} out of the flush
   * executor (and would then have called {@code files.release(null)} from the finally block).
   * The fix logs at WARN and returns.
   *
   * <p><b>Assertions.</b> The call must not throw, and it must not resurrect the deleted file
   * on disk — a stamp write here would recreate a file the storage believes is gone.
   */
  @Test
  public void writeValidPageInFileSkipsStampWhenFileWasAlreadyRemoved() throws IOException {
    final var fileId = wowCache.addFile(FILE_NAME);
    final var intId = AbstractWriteCache.extractFileId(fileId);

    // Allocate page 0 and drain the executor so the file exists on disk with a stamped page.
    wowCache.loadOrAdd(fileId, 0L, false).decrementReadersReferrer();
    wowCache.flush(fileId);

    final var nativeName = wowCache.nativeFileNameById(fileId);
    assertNotNull("file must have a registered native name", nativeName);
    final var diskPath = storagePath.resolve(nativeName);
    assertTrue("the file must exist on disk before the delete", Files.exists(diskPath));

    // Remove the file. This unregisters it from the `files` container, so every subsequent
    // files.acquire(...) for this id resolves to null.
    wowCache.deleteFile(fileId);
    assertFalse("deleteFile must remove the file from disk", Files.exists(diskPath));

    // Stand-in for an EnsurePageIsValidInFileTask that was queued before the delete and runs
    // after it. Pre-fix this threw NullPointerException from entry.get(); post-fix it logs a
    // WARN and returns.
    wowCache.writeValidPageInFile(intId, 0);

    assertFalse(
        "writeValidPageInFile must not resurrect a file that was already removed",
        Files.exists(diskPath));
  }

  /**
   * Regression test for the missing early return after the {@code flushError} diagnostic in
   * {@link WOWCache#writeValidPageInFile(int, int)}.
   *
   * <p><b>Scenario.</b> Once a background flush has failed, {@code flushError} is set and every
   * other flush-path entry point ({@code executeFileFlush}, {@code executeFindDirtySegment},
   * {@code executePeriodicFlush}, {@code executeFlush}) logs and returns immediately — see the
   * sibling tests in {@code WOWCacheFlushErrorTest}. {@code writeValidPageInFile} logged the
   * same "can not write valid page in file" diagnostic and then carried on writing anyway,
   * contradicting its own message and stamping a blank page into a file whose write cache is
   * already known to be unflushable.
   *
   * <p><b>How the state is driven.</b> {@code flushError} is a private field with no setter, so
   * it is injected by reflection — the same seam {@code WOWCacheFlushErrorTest} uses for the
   * four sibling guards. The target page index is deliberately past the end of the freshly
   * created (zero-length) file, so the inner
   * {@code getUnderlyingFileSize() <= pagePosition} short-circuit does NOT fire and the method
   * would genuinely attempt the write.
   *
   * <p><b>Pre-fix failure mode.</b> Falling through reached {@code AsyncFile.write}, whose
   * {@code checkPosition} rejects an offset outside the allocated region and throws
   * {@code StorageException("You are going to access region outside of allocated file
   * position")} — a RuntimeException that the method's {@code catch (IOException |
   * InterruptedException)} does not intercept, so it escaped raw to the flush executor. Post-fix
   * the method returns at the guard and nothing is attempted.
   *
   * <p><b>Assertions.</b> The call must not throw and must not have extended the file. The
   * injected {@code flushError} is cleared in a finally block so the {@code tearDown} teardown
   * path ({@code wowCache.delete()}) is not perturbed by it.
   */
  @Test
  public void writeValidPageInFileSkipsStampWhenFlushErrorIsRecorded() throws Exception {
    final var fileId = wowCache.addFile(FILE_NAME);
    final var intId = AbstractWriteCache.extractFileId(fileId);
    assertEquals("fresh file must start at 0 pages", 0L, wowCache.getFilledUpTo(fileId));

    final var flushErrorField = WOWCache.class.getDeclaredField("flushError");
    flushErrorField.setAccessible(true);
    flushErrorField.set(wowCache, new IOException("injected flush failure"));
    try {
      // Page 3 is past the end of the zero-length file, so the underlying-size short-circuit
      // inside writeValidPageInFile cannot mask the flushError guard: the only thing that can
      // stop the write here is the early return under test.
      wowCache.writeValidPageInFile(intId, 3);
    } finally {
      flushErrorField.set(wowCache, null);
    }

    assertEquals(
        "writeValidPageInFile must not extend the file after a recorded flush error",
        0L,
        wowCache.getFilledUpTo(fileId));
  }
}
