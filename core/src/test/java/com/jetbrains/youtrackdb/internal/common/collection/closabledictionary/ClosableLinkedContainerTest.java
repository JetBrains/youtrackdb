package com.jetbrains.youtrackdb.internal.common.collection.closabledictionary;

import com.jetbrains.youtrackdb.internal.test.ManualTest;
import com.jetbrains.youtrackdb.internal.test.ManualTestRule;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;

public class ClosableLinkedContainerTest {

  @Rule
  public final ManualTestRule manualTestRule = new ManualTestRule();

  /**
   * Resets state shared across tests via the static {@link CItem#openFiles} / {@link
   * CItem#maxDeltaLimit} counters, so that each test starts from a clean slate regardless of
   * JUnit's class/method ordering.
   */
  @Before
  public void resetStaticCounters() {
    CItem.openFiles.set(0);
    CItem.maxDeltaLimit.set(0);
  }

  /** A failed physical close keeps ownership, and explicit close still reports the error. */
  @Test
  public void failedChannelClosePreservesOwnedEntryAndExplicitCloseReportsFailure()
      throws Exception {
    final var dictionary = new ClosableLinkedContainer<Long, ClosableItem>(1);
    final var failing = org.mockito.Mockito.mock(ClosableItem.class);
    final var open = new AtomicBoolean(true);
    org.mockito.Mockito.when(failing.isOpen()).thenAnswer(invocation -> open.get());
    org.mockito.Mockito.doAnswer(invocation -> {
      throw new IllegalStateException("injected force failure");
    }).when(failing).close();
    org.mockito.Mockito.doCallRealMethod().when(failing).closeForEviction();
    dictionary.add(1L, failing);
    dictionary.add(2L, new CItem(1));

    Assert.assertSame("failed eviction keeps the file registered", failing, dictionary.get(1L));
    Assert.assertTrue("failed eviction leaves the handle open", open.get());
    Assert.assertEquals("another idle file can be evicted", 1, dictionary.openFilesCount());
    Assert.assertThrows(IllegalStateException.class, () -> dictionary.close(1L));
    Assert.assertEquals("explicit failure cannot claim closure", 1, dictionary.openFilesCount());
    final var acquired = dictionary.acquire(1L);
    Assert.assertNotNull(acquired);
    dictionary.release(acquired);
  }

  /** Each eviction pass skips a failed physical close while closing two other idle handles. */
  @Test
  public void failedEvictionSkipsSameEntryWhenSeveralOtherFilesCanClose() throws Exception {
    final var dictionary = new ClosableLinkedContainer<Long, ClosableItem>(1);
    final var failing = org.mockito.Mockito.mock(ClosableItem.class);
    final var attempts = new AtomicInteger();
    org.mockito.Mockito.when(failing.isOpen()).thenReturn(true);
    org.mockito.Mockito.doAnswer(invocation -> {
      attempts.incrementAndGet();
      throw new IllegalStateException("injected close failure");
    }).when(failing).close();
    org.mockito.Mockito.doCallRealMethod().when(failing).closeForEviction();
    dictionary.add(1L, failing);
    final var heldFailure = dictionary.acquire(1L);
    dictionary.add(2L, new CItem(2));
    // Entry 2 closes on add while entry 1 is held. Reopening it while 1 is held
    // creates an overflow of two acquired handles that cannot be evicted yet.
    final var heldSecond = dictionary.acquire(2L);
    Assert.assertNotNull(heldSecond);
    // Add 3 with both other handles acquired. It is closed by inline eviction,
    // then reopening it creates three acquired handles over a limit of one.
    dictionary.add(3L, new CItem(3));
    final var heldThird = dictionary.acquire(3L);
    Assert.assertNotNull(heldThird);
    dictionary.release(heldFailure);
    dictionary.release(heldSecond);
    dictionary.release(heldThird);
    // One pass must close both 2 and 3. It must not retry 1 after closing 2.
    dictionary.emptyBuffers();

    Assert.assertSame(failing, dictionary.get(1L));
    Assert.assertTrue(failing.isOpen());
    Assert.assertEquals("the failing owner is attempted only once in this eviction pass", 1,
        attempts.get());
    Assert.assertEquals("other idle handles restore the soft limit", 1,
        dictionary.openFilesCount());
    Assert.assertFalse(dictionary.get(2L).isOpen());
    Assert.assertFalse(dictionary.get(3L).isOpen());
  }

  /** An idle file with a failed sync frees its slot while retaining its dirty marker. */
  @Test
  public void failedEvictionSyncClosesIdleFileAndAllowsSecondAcquisition() throws Exception {
    final var dictionary = new ClosableLinkedContainer<Long, ClosableItem>(1);
    final var dirty = new AtomicBoolean(true);
    final var open = new AtomicBoolean(true);
    final var failing = new ClosableItem() {
      @Override
      public boolean isOpen() {
        return open.get();
      }

      @Override
      public void open() {
        open.set(true);
      }

      @Override
      public void close() {
        if (dirty.get()) {
          throw new IllegalStateException("force failed");
        }
        open.set(false);
      }

      @Override
      public void closeForEviction() {
        // Model the AsyncFile force failure followed by a successful bare channel close.
        open.set(false);
      }

      @Override
      public boolean needsSynchronizationOnClose() {
        return dirty.get();
      }
    };
    dictionary.add(1L, failing);
    dictionary.add(2L, new CItem(1));

    Assert.assertFalse("failed sync releases the idle channel", failing.isOpen());
    Assert.assertTrue("failed sync keeps the dirty marker", dirty.get());
    final var second = dictionary.tryAcquire(2L);
    Assert.assertNotNull("the second file gets an open slot", second);
    dictionary.release(second);
    Assert.assertEquals(1, dictionary.openFilesCount());

    // The owning storage reopens its closed entry. Explicit close still reports its force error.
    Assert.assertThrows(IllegalStateException.class, () -> dictionary.close(1L));
    Assert.assertTrue(failing.isOpen());
    dirty.set(false);
    Assert.assertTrue(dictionary.close(1L));
  }

  /** Failed explicit closes release idle entries and clear a previously cached no-progress result. */
  @Test
  public void failedExplicitClosesInvalidateNoProgressCache() throws Exception {
    final var dictionary = new ClosableLinkedContainer<Long, ClosableItem>(1);
    class FailingExplicitClose implements ClosableItem {
      private boolean open = true;
      private boolean failEviction;

      FailingExplicitClose(boolean failEviction) {
        this.failEviction = failEviction;
      }

      @Override
      public boolean isOpen() {
        return open;
      }

      @Override
      public void open() {
        open = true;
      }

      @Override
      public void close() {
        throw new IllegalStateException("explicit synchronization failed");
      }

      @Override
      public void closeForEviction() {
        if (failEviction) {
          throw new IllegalStateException("eviction close failed");
        }
        open = false;
      }
    }
    dictionary.add(1L, new FailingExplicitClose(true));
    final var first = dictionary.acquire(1L);
    final var secondFile = new FailingExplicitClose(false);
    dictionary.add(2L, secondFile);
    final var second = dictionary.acquire(2L);
    Assert.assertEquals(2, dictionary.openFilesCount());
    Assert.assertNull("both acquired entries prevent eviction", dictionary.tryAcquire(1L));
    dictionary.release(first);
    dictionary.release(second);
    secondFile.failEviction = true;
    // Model a concurrent limit check that cached the all-acquired state just before close.
    final var cacheField = ClosableLinkedContainer.class.getDeclaredField(
        "lastNoProgressOpenFiles");
    cacheField.setAccessible(true);
    ((AtomicInteger) cacheField.get(dictionary)).set(2);
    Assert.assertThrows(IllegalStateException.class, () -> dictionary.close(1L));
    secondFile.failEviction = false;
    final var acquired = dictionary.tryAcquire(2L);
    Assert.assertNotNull("idle second entry must become eligible for eviction", acquired);
    dictionary.release(acquired);
  }

  /** A clean closed entry does not reopen, while a dirty closed entry retries its sync. */
  @Test
  public void explicitCloseSkipsCleanClosedEntryButReopensDirtyClosedEntry() throws Exception {
    final var dictionary = new ClosableLinkedContainer<Long, ClosableItem>(1);
    final var clean = org.mockito.Mockito.mock(ClosableItem.class);
    org.mockito.Mockito.when(clean.isOpen()).thenReturn(true);
    dictionary.add(1L, clean);
    dictionary.add(2L, new CItem(1));
    Assert.assertTrue(dictionary.close(1L));
    org.mockito.Mockito.verify(clean, org.mockito.Mockito.never()).open();

    final var dirtyDictionary = new ClosableLinkedContainer<Long, ClosableItem>(1);
    final var dirty = org.mockito.Mockito.mock(ClosableItem.class);
    org.mockito.Mockito.when(dirty.isOpen()).thenReturn(true);
    org.mockito.Mockito.when(dirty.needsSynchronizationOnClose()).thenReturn(true);
    org.mockito.Mockito.doThrow(new IllegalStateException("sync failed")).when(dirty).close();
    dirtyDictionary.add(1L, dirty);
    dirtyDictionary.add(2L, new CItem(1));
    Assert.assertThrows(IllegalStateException.class, () -> dirtyDictionary.close(1L));
    org.mockito.Mockito.verify(dirty).open();
  }

  /** Retirement counts the state observed under its lock, not an earlier OPEN state. */
  @Test
  public void retirementAfterConcurrentEvictionCountsClosedStateOnce() throws Exception {
    final var dictionary = new ClosableLinkedContainer<Long, ClosableItem>(2);
    final var enteredClose = new CountDownLatch(1);
    final var allowClose = new CountDownLatch(1);
    final var file = new CItem(2) {
      @Override
      public void closeForEviction() {
        enteredClose.countDown();
        try {
          if (!allowClose.await(5, TimeUnit.SECONDS)) {
            throw new AssertionError("eviction did not resume");
          }
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new AssertionError(e);
        }
        super.close();
      }
    };
    dictionary.add(1L, file);
    dictionary.add(2L, new CItem(2));
    try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      final var add = workers.submit(() -> {
        dictionary.add(3L, new CItem(2));
        return null;
      });
      Assert.assertTrue("eviction entered close", enteredClose.await(5, TimeUnit.SECONDS));
      final var removalThread = new java.util.concurrent.atomic.AtomicReference<Thread>();
      final var remove = workers.submit(() -> {
        removalThread.set(Thread.currentThread());
        return dictionary.remove(1L);
      });
      // Wait until retirement blocks on the eviction lock before releasing close.
      final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (removalThread.get() == null || removalThread.get().getState()
          != Thread.State.WAITING) {
        Assert.assertTrue("retirement must reach the state lock", System.nanoTime() < deadline);
        Thread.yield();
      }
      allowClose.countDown();
      add.get(5, TimeUnit.SECONDS);
      Assert.assertSame(file, remove.get(5, TimeUnit.SECONDS));
    } finally {
      allowClose.countDown();
    }
    Assert.assertEquals("retirement cannot subtract a closed handle twice", 2,
        dictionary.openFilesCount());
  }

  @Test
  public void testSingleItemAddRemove() throws Exception {
    final ClosableItem closableItem = new CItem(10);
    final var dictionary =
        new ClosableLinkedContainer<Long, ClosableItem>(10);

    dictionary.add(1L, closableItem);

    var entry = dictionary.acquire(0L);
    Assert.assertNull(entry);

    entry = dictionary.acquire(1L);
    Assert.assertNotNull(entry);
    dictionary.release(entry);

    Assert.assertTrue(dictionary.checkAllLRUListItemsInMap());
    Assert.assertTrue(dictionary.checkAllOpenItemsInLRUList());
  }

  @Test
  public void testCloseHalfOfTheItems() throws Exception {
    final var dictionary =
        new ClosableLinkedContainer<Long, ClosableItem>(10);

    for (var i = 0; i < 10; i++) {
      final ClosableItem closableItem = new CItem(i);
      dictionary.add((long) i, closableItem);
    }

    var entry = dictionary.acquire(10L);
    Assert.assertNull(entry);

    for (var i = 0; i < 5; i++) {
      entry = dictionary.acquire((long) i);
      dictionary.release(entry);
    }

    dictionary.emptyBuffers();

    Assert.assertTrue(dictionary.checkAllLRUListItemsInMap());
    Assert.assertTrue(dictionary.checkAllOpenItemsInLRUList());

    for (var i = 0; i < 5; i++) {
      dictionary.add(10L + i, new CItem(10 + i));
    }

    for (var i = 0; i < 5; i++) {
      Assert.assertTrue(dictionary.get((long) i).isOpen());
    }

    for (var i = 5; i < 10; i++) {
      Assert.assertFalse(dictionary.get((long) i).isOpen());
    }

    for (var i = 10; i < 15; i++) {
      Assert.assertTrue(dictionary.get((long) i).isOpen());
    }

    Assert.assertTrue(dictionary.checkAllLRUListItemsInMap());
    Assert.assertTrue(dictionary.checkAllOpenItemsInLRUList());
  }

  /**
   * Drives the container into the exact shape that triggered the macOS-arm CI hang: {@code
   * openFiles > openLimit} while every entry in the LRU list is ACQUIRED. The returned list owns
   * those acquired entries — the caller must release them in a {@code finally}.
   *
   * <p>Recipe (single-threaded, deterministic):
   * <ol>
   *   <li>Add exactly {@code openLimit} entries, then acquire every one of them.</li>
   *   <li>{@code add(openLimit)}: inline eviction inside {@code LogAdd} closes the new OPEN
   *       entry (all older ones are ACQUIRED), leaving it CLOSED in the data map.</li>
   *   <li>{@code acquire(openLimit)}: transitions CLOSED → ACQUIRED via {@code
   *       makeAcquiredFromClosed}; {@code logOpen} bumps {@code openFiles} to
   *       {@code openLimit + 1}. All LRU entries are now ACQUIRED and the counter exceeds the
   *       limit.</li>
   * </ol>
   */
  private static List<ClosableEntry<Long, ClosableItem>> primeAllAcquiredOverflow(
      final ClosableLinkedContainer<Long, ClosableItem> dictionary, final int openLimit)
      throws InterruptedException {
    for (long i = 0; i < openLimit; i++) {
      dictionary.add(i, new CItem((int) i));
    }
    final var acquired = new ArrayList<ClosableEntry<Long, ClosableItem>>(openLimit + 1);
    for (long i = 0; i < openLimit; i++) {
      final var entry = dictionary.acquire(i);
      Assert.assertNotNull("priming: acquire(" + i + ") must succeed", entry);
      acquired.add(entry);
    }

    dictionary.add((long) openLimit, new CItem(openLimit));
    final var reopened = dictionary.acquire((long) openLimit);
    Assert.assertNotNull(
        "priming: reopen of just-closed entry must return a handle", reopened);
    acquired.add(reopened);

    Assert.assertTrue(
        "priming: openFiles must exceed openLimit to exercise the livelock path —"
            + " got openFiles=" + dictionary.openFilesCount() + ", openLimit=" + openLimit,
        dictionary.openFilesCount() > openLimit);
    return acquired;
  }

  /**
   * Runs the given task on a fresh single-thread executor and blocks up to {@code timeoutMs}
   * milliseconds for its result. A timeout fails the test with {@code failureMessage} — the
   * pre-fix livelocked thread does not respond to {@code interrupt()}, so we cancel the future
   * to stop waiting and {@code shutdownNow} + {@code awaitTermination} surface the leak instead
   * of hiding it.
   *
   * <p>Timeout budget (10 s by default) is ~10 000× the fix's run-time (microseconds); any
   * timeout indicates a real hang, not CI jitter.
   */
  private static <T> T runBounded(
      final Callable<T> task, final long timeoutMs, final String failureMessage)
      throws Exception {
    final ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      final Future<T> future = executor.submit(task);
      try {
        return future.get(timeoutMs, TimeUnit.MILLISECONDS);
      } catch (TimeoutException e) {
        future.cancel(true);
        Assert.fail(failureMessage);
        throw new AssertionError("unreachable");
      }
    } finally {
      executor.shutdownNow();
      if (!executor.awaitTermination(2, TimeUnit.SECONDS)) {
        System.err.println(
            "warning: worker thread did not terminate after shutdownNow — likely still"
                + " livelocked in the production code");
      }
    }
  }

  /**
   * Regression test for a livelock in {@code checkOpenFilesLimit}: when every currently-open
   * entry is in ACQUIRED state and {@code openFiles > openLimit}, {@code emptyBuffers()} cannot
   * close anything, and the looping thread spun forever while holding {@code openLatch},
   * blocking every other thread that tries to add or acquire an entry.
   *
   * <p>This hang was observed on the macOS-arm integration-test pipeline (the deadlock-watchdog
   * fired after 3600 s).
   *
   * <p>The test verifies three contracts of the soft-limit fix:
   * <ol>
   *   <li>{@code add()} returns within a bounded time even while {@code openFiles > openLimit}
   *       and every entry is ACQUIRED.</li>
   *   <li>The newly-added entry is actually inserted into the data map (not silently dropped).
   *       </li>
   *   <li>Once the acquired entries are released, a follow-up eviction brings {@code openFiles}
   *       back to at most {@code openLimit} — the soft-limit violation is transient.</li>
   * </ol>
   */
  @Test
  public void testAddDoesNotLivelockWhenAllEntriesAreAcquired() throws Exception {
    final int openLimit = 4;
    final var dictionary = new ClosableLinkedContainer<Long, ClosableItem>(openLimit);

    final var acquired = primeAllAcquiredOverflow(dictionary, openLimit);
    try {
      runBounded(
          () -> {
            dictionary.add((long) openLimit + 1, new CItem(openLimit + 1));
            return null;
          },
          10_000L,
          "add() hung while every entry was acquired — checkOpenFilesLimit livelocked");

      Assert.assertNotNull(
          "add must insert the new entry into the data map, not silently drop it",
          dictionary.get((long) openLimit + 1));
    } finally {
      for (final var entry : acquired) {
        dictionary.release(entry);
      }
    }

    // Soft-limit recovery: once acquired entries are released, a follow-up eviction must bring
    // openFiles back to within openLimit. Another add triggers the eviction path.
    dictionary.add((long) openLimit + 2, new CItem(openLimit + 2));
    dictionary.emptyBuffers();
    Assert.assertTrue(
        "soft-limit violation should be transient; after release openFilesCount="
            + dictionary.openFilesCount() + " exceeds openLimit=" + openLimit,
        dictionary.openFilesCount() <= openLimit);
    Assert.assertTrue(dictionary.checkAllLRUListItemsInMap());
    Assert.assertTrue(dictionary.checkAllOpenItemsInLRUList());
  }

  /**
   * Companion regression test for {@code acquire()} — the {@code add} test exercises the same
   * {@code checkOpenFilesLimit} entry point, but a dedicated {@code acquire}-under-overflow
   * test pins the contract for both callers of {@code checkOpenFilesLimit} against future
   * refactors.
   *
   * <p>Because every entry is ACQUIRED by the main thread, a second thread re-acquiring an
   * existing key bumps the acquire counter and returns the same handle; the test asserts the
   * return is non-null and corresponds to the expected key.
   */
  @Test
  public void testAcquireDoesNotLivelockWhenAllEntriesAreAcquired() throws Exception {
    final int openLimit = 4;
    final var dictionary = new ClosableLinkedContainer<Long, ClosableItem>(openLimit);

    final var acquired = primeAllAcquiredOverflow(dictionary, openLimit);
    try {
      final ClosableEntry<Long, ClosableItem> reAcquired =
          runBounded(
              () -> dictionary.acquire(0L),
              10_000L,
              "acquire() hung while every entry was acquired — checkOpenFilesLimit livelocked");

      Assert.assertNotNull(
          "re-acquiring an existing key must return the same handle, not null", reAcquired);
      Assert.assertSame(
          "acquired handle must reference the CItem that was originally added under key 0",
          acquired.get(0).get(), reAcquired.get());
      dictionary.release(reAcquired);
    } finally {
      for (final var entry : acquired) {
        dictionary.release(entry);
      }
    }
  }

  /**
   * Regression test for {@link ClosableLinkedContainer#tryAcquire(Object)}: when every entry is
   * acquired and {@code openFiles > openLimit}, {@code tryAcquire} must return in a bounded
   * time — {@code null} for a key that is currently acquired by another thread (cannot be
   * re-acquired in that direction of the state machine), or the handle otherwise. The main
   * thread holds key {@code 0L} exclusively through this test's reference to the list; a
   * background {@code tryAcquire(0L)} call on the SAME container must not block indefinitely.
   *
   * <p>(The state-machine contract around {@code tryAcquire}: it reuses {@code doAcquireEntry},
   * which increments the acquire count if the entry is already ACQUIRED. So {@code tryAcquire}
   * can actually return a non-null handle even while key {@code 0L} is held elsewhere. What
   * matters for this regression is the bounded-time contract, not which branch fires.)
   */
  @Test
  public void testTryAcquireDoesNotLivelockWhenAllEntriesAreAcquired() throws Exception {
    final int openLimit = 4;
    final var dictionary = new ClosableLinkedContainer<Long, ClosableItem>(openLimit);

    final var acquired = primeAllAcquiredOverflow(dictionary, openLimit);
    try {
      final ClosableEntry<Long, ClosableItem> result =
          runBounded(
              () -> dictionary.tryAcquire(0L),
              10_000L,
              "tryAcquire() hung while every entry was acquired —"
                  + " tryCheckOpenFilesLimit livelocked");
      // Whether result is null (limit still exceeded → soft-skip) or non-null (increment of
      // acquire count), only bounded termination is the regression contract. If non-null, we
      // must release it so the main-thread finally doesn't leak references.
      if (result != null) {
        dictionary.release(result);
      }
    } finally {
      for (final var entry : acquired) {
        dictionary.release(entry);
      }
    }
  }

  /**
   * Regression test for the multi-thread gating contract of {@code openLatch}: N threads
   * simultaneously call {@code add} while every entry is ACQUIRED. All must return within a
   * bounded time.
   *
   * <p>This catches a future refactor that removes {@code latch.countDown()} from the fix's
   * {@code finally} block — the single-thread regressions wouldn't notice, but the waiters in
   * this test would hang on {@code ol.await()} until the 10 s budget trips.
   */
  @Test
  public void testConcurrentAddsUnblockWhenAllEntriesAreAcquired() throws Exception {
    final int openLimit = 4;
    final int contenders = 8;
    final var dictionary = new ClosableLinkedContainer<Long, ClosableItem>(openLimit);

    final var acquired = primeAllAcquiredOverflow(dictionary, openLimit);
    final var barrier = new CyclicBarrier(contenders);
    final ExecutorService pool = Executors.newFixedThreadPool(contenders);
    try {
      final List<Future<Void>> futures = new ArrayList<>(contenders);
      for (int i = 0; i < contenders; i++) {
        final long key = (long) openLimit + 1 + i;
        futures.add(
            pool.submit(
                () -> {
                  barrier.await();
                  dictionary.add(key, new CItem((int) key));
                  return null;
                }));
      }

      for (int i = 0; i < contenders; i++) {
        try {
          futures.get(i).get(10, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
          for (final var f : futures) {
            f.cancel(true);
          }
          Assert.fail(
              "concurrent add(" + ((long) openLimit + 1 + i) + ") hung —"
                  + " at least one waiter was not released by openLatch.countDown()");
        }
      }

      for (int i = 0; i < contenders; i++) {
        Assert.assertNotNull(
            "concurrent add must insert each key into the data map",
            dictionary.get((long) openLimit + 1 + i));
      }
    } finally {
      pool.shutdownNow();
      Assert.assertTrue(
          "pool must terminate after shutdownNow",
          pool.awaitTermination(5, TimeUnit.SECONDS));
      Collections.reverse(acquired);
      for (final var entry : acquired) {
        dictionary.release(entry);
      }
    }
  }

  @Test
  @ManualTest(reason = "Takes about 16 minutes. Set -Dyoutrackdb.test.deadlock.timeout.minutes"
      + " above the 15-minute local watchdog default for a manual run.")
  public void testMultipleThreadsConsistency() throws Exception {
    CItem.openFiles.set(0);
    CItem.maxDeltaLimit.set(0);

    var executor = Executors.newCachedThreadPool();
    List<Future<Void>> futures = new ArrayList<Future<Void>>();
    var latch = new CountDownLatch(1);

    var limit = 60000;

    var dictionary =
        new ClosableLinkedContainer<Long, CItem>(16);
    futures.add(executor.submit(new Adder(dictionary, latch, 0, limit / 3)));
    futures.add(executor.submit(new Adder(dictionary, latch, limit / 3, 2 * limit / 3)));

    var stop = new AtomicBoolean();

    for (var i = 0; i < 16; i++) {
      futures.add(executor.submit(new Acquier(dictionary, latch, limit, stop)));
    }

    latch.countDown();

    Thread.sleep(60000);

    futures.add(executor.submit(new Adder(dictionary, latch, 2 * limit / 3, limit)));

    Thread.sleep(15 * 60000);

    stop.set(true);
    for (var future : futures) {
      future.get();
    }

    dictionary.emptyBuffers();

    Assert.assertTrue(dictionary.checkAllLRUListItemsInMap());
    Assert.assertTrue(dictionary.checkAllOpenItemsInLRUList());
    Assert.assertTrue(dictionary.checkNoClosedItemsInLRUList());
    Assert.assertTrue(dictionary.checkLRUSize());
    Assert.assertTrue(dictionary.checkLRUSizeEqualsToCapacity());

    System.out.println("Open files " + CItem.openFiles.get());
    System.out.println("Max open files limit overhead " + CItem.maxDeltaLimit.get());
  }

  private class Adder implements Callable<Void> {

    private final ClosableLinkedContainer<Long, CItem> dictionary;
    private final CountDownLatch latch;
    private final int from;
    private final int to;

    public Adder(
        ClosableLinkedContainer<Long, CItem> dictionary, CountDownLatch latch, int from, int to) {
      this.dictionary = dictionary;
      this.latch = latch;
      this.from = from;
      this.to = to;
    }

    @Override
    public Void call() throws Exception {
      latch.await();

      try {
        for (var i = from; i < to; i++) {
          dictionary.add((long) i, new CItem(i));
        }
      } catch (Exception e) {
        e.printStackTrace();
        throw e;
      }

      System.out.println("Add from " + from + " to " + to + " completed");

      return null;
    }
  }

  private class Acquier implements Callable<Void> {

    private final ClosableLinkedContainer<Long, CItem> dictionary;
    private final CountDownLatch latch;
    private final int limit;
    private final AtomicBoolean stop;

    public Acquier(
        ClosableLinkedContainer<Long, CItem> dictionary,
        CountDownLatch latch,
        int limit,
        AtomicBoolean stop) {
      this.dictionary = dictionary;
      this.latch = latch;
      this.limit = limit;
      this.stop = stop;
    }

    @Override
    public Void call() throws Exception {
      latch.await();

      long counter = 0;
      var start = System.nanoTime();

      try {
        var random = new Random();

        while (!stop.get()) {
          var index = random.nextInt(limit);
          final var entry = dictionary.acquire((long) index);
          if (entry != null) {
            Assert.assertTrue(entry.get().isOpen());
            counter++;
            dictionary.release(entry);
          }
        }

      } catch (Exception e) {
        e.printStackTrace();
        throw e;
      }

      var end = System.nanoTime();

      System.out.println(
          "Files processed " + counter + " nanos per item " + (end - start) / counter);
      return null;
    }
  }

  private static class CItem implements ClosableItem {

    public static AtomicInteger openFiles = new AtomicInteger();
    public static AtomicInteger maxDeltaLimit = new AtomicInteger();

    private volatile boolean open = true;

    private final int openLimit;

    public CItem(int openLimit) {
      this.openLimit = openLimit;

      countOpenFiles();
    }

    @Override
    public boolean isOpen() {
      return open;
    }

    @Override
    public void close() {
      open = false;

      var count = openFiles.decrementAndGet();

      if (count - openLimit > 0) {
        while (true) {
          var max = maxDeltaLimit.get();
          if (count - openLimit > max) {
            if (maxDeltaLimit.compareAndSet(max, count - openLimit)) {
              break;
            }
          } else {
            break;
          }
        }
      }
    }

    @Override
    public void open() {
      open = true;

      countOpenFiles();
    }

    private void countOpenFiles() {
      var count = openFiles.incrementAndGet();
      if (count - openLimit > 0) {
        while (true) {
          var max = maxDeltaLimit.get();
          if (count - openLimit > max) {
            if (maxDeltaLimit.compareAndSet(max, count - openLimit)) {
              break;
            }
          } else {
            break;
          }
        }
      }
    }
  }
}
