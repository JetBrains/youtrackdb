package com.jetbrains.youtrackdb.internal.core.storage.cache;

import static com.jetbrains.youtrackdb.internal.core.storage.cache.OptimisticReadTestSupport.cacheEntry;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.fail;

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.common.directmemory.DirectMemoryAllocator;
import com.jetbrains.youtrackdb.internal.common.directmemory.DirectMemoryAllocator.Intention;
import com.jetbrains.youtrackdb.internal.common.directmemory.PageFrame;
import com.jetbrains.youtrackdb.internal.common.directmemory.PageFramePool;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Tests for OptimisticReadScope — the multi-page stamp tracker used by optimistic reads.
 * Covers: record/validate happy path, validateOrThrow on invalid stamp, validateLastOrThrow,
 * reset clears state, grow on overflow, empty scope validates, cross-thread stamp
 * invalidation via PageFrame exclusive lock (review finding R2), and the interplay of
 * per-page stamps with the apply-phase epoch check (YTDB-1178) — see
 * {@link ApplyPhaseEpochTest} for the pure epoch protocol.
 */
public class OptimisticReadScopeTest {

  private DirectMemoryAllocator allocator;
  private PageFramePool pool;

  @Before
  public void setUp() {
    GlobalConfiguration.DIRECT_MEMORY_TRACK_MODE.setValue(true);
    allocator = new DirectMemoryAllocator();
    pool = new PageFramePool(4096, allocator, 16);
  }

  @After
  public void tearDown() {
    pool.clear();
    allocator.checkMemoryLeaks();
    GlobalConfiguration.DIRECT_MEMORY_TRACK_MODE.setValue(false);
  }

  /** Nested starts preserve stamps and failure state without Java assertion side effects. */
  @Test
  public void testNestedAttemptKeepsStampsAndFailure() {
    var scope = new OptimisticReadScope();
    var epoch = new ApplyPhaseEpoch();
    var frame = pool.acquire(true, Intention.TEST);
    scope.beginAttempt(epoch);
    scope.recordPinned(frame, frame.tryOptimisticRead(), cacheEntry(frame));
    scope.beginAttempt(epoch);
    assertEquals(1, scope.count());
    scope.fail(OptimisticReadFailureCounters.Cause.LOAD);
    scope.beginAttempt(epoch);
    org.junit.Assert.assertTrue(scope.isFailed());
    scope.endAttempt();
    scope.endAttempt();
    org.junit.Assert.assertTrue(scope.isAttemptActive());
    org.junit.Assert.assertThrows(OptimisticReadFailedException.class, scope::validateOrThrow);
    org.junit.Assert.assertThrows(OptimisticReadFailedException.class, scope::validateLastOrThrow);
    scope.endAttempt();
    org.junit.Assert.assertFalse(scope.isAttemptActive());
    org.junit.Assert.assertFalse(scope.isFailed());
    scope.beginAttempt(epoch);
    assertEquals(0, scope.count());
    scope.validateOrThrow();
    scope.endAttempt();
    releaseFrame(frame);
  }

  /** A different nested domain fails rather than replace the outer epoch capture. */
  @Test
  public void testNestedDifferentDomainFails() {
    var scope = new OptimisticReadScope();
    scope.beginAttempt(new ApplyPhaseEpoch());
    scope.beginAttempt(new ApplyPhaseEpoch());
    org.junit.Assert.assertThrows(OptimisticReadFailedException.class, scope::validateOrThrow);
    scope.endAttempt();
    org.junit.Assert.assertTrue(scope.isFailed());
    scope.endAttempt();
  }

  /** Both recorded pages validate, and the scope keeps the original stamp after a write lock. */
  @Test
  public void testRecordAndValidateHappyPath() {
    var scope = new OptimisticReadScope();
    var frame1 = pool.acquire(true, Intention.TEST);
    var frame2 = pool.acquire(true, Intention.TEST);

    try {
      frame2.releaseExclusiveLock(frame2.acquireExclusiveLock());
      long stamp1 = frame1.tryOptimisticRead();
      long stamp2 = frame2.tryOptimisticRead();

      var entry1 = cacheEntry(frame1);
      var entry2 = cacheEntry(frame2);
      scope.record(frame1, stamp1, entry1);
      scope.record(frame2, stamp2, entry2);

      assertEquals(2, scope.count());
      assertSame(entry1, scope.getEntry(0));
      assertSame(entry2, scope.getEntry(1));
      assertEquals(stamp1, scope.getStamp(0));
      assertEquals(stamp2, scope.getStamp(1));
      scope.validateOrThrow();

      frame2.releaseExclusiveLock(frame2.acquireExclusiveLock());
      assertNotEquals(stamp2, frame2.tryOptimisticRead());
      assertEquals(stamp2, scope.getStamp(1));
    } finally {
      releaseFrame(frame1);
      releaseFrame(frame2);
    }
  }

  @Test(expected = OptimisticReadFailedException.class)
  public void testValidateOrThrowOnInvalidStamp() {
    // Invalidates a stamp via exclusive lock and verifies validateOrThrow() throws.
    var scope = new OptimisticReadScope();
    var frame = pool.acquire(true, Intention.TEST);

    long stamp = frame.tryOptimisticRead();
    scope.record(frame, stamp, cacheEntry(frame));

    // Invalidate by acquiring and releasing the exclusive lock
    long writeStamp = frame.acquireExclusiveLock();
    frame.releaseExclusiveLock(writeStamp);

    // Should throw — stamp is now invalid
    scope.validateOrThrow();
  }

  @Test
  public void testValidateLastOrThrowHappyPath() {
    // Records two frames and validates only the last one succeeds.
    var scope = new OptimisticReadScope();
    var frame1 = pool.acquire(true, Intention.TEST);
    var frame2 = pool.acquire(true, Intention.TEST);

    scope.record(frame1, frame1.tryOptimisticRead(), cacheEntry(frame1));
    scope.record(frame2, frame2.tryOptimisticRead(), cacheEntry(frame2));

    // Should not throw — the last stamp is valid
    scope.validateLastOrThrow();

    releaseFrame(frame1);
    releaseFrame(frame2);
  }

  @Test(expected = OptimisticReadFailedException.class)
  public void testValidateLastOrThrowOnInvalidLastStamp() {
    // Invalidates only the last stamp and verifies validateLastOrThrow() throws.
    var scope = new OptimisticReadScope();
    var frame1 = pool.acquire(true, Intention.TEST);
    var frame2 = pool.acquire(true, Intention.TEST);

    scope.record(frame1, frame1.tryOptimisticRead(), cacheEntry(frame1));
    scope.record(frame2, frame2.tryOptimisticRead(), cacheEntry(frame2));

    // Invalidate only frame2
    long writeStamp = frame2.acquireExclusiveLock();
    frame2.releaseExclusiveLock(writeStamp);

    scope.validateLastOrThrow();
  }

  @Test
  public void testResetClearsState() {
    // Records frames, resets, and verifies count is zero and subsequent validate succeeds.
    var scope = new OptimisticReadScope();
    var frame = pool.acquire(true, Intention.TEST);

    scope.record(frame, frame.tryOptimisticRead(), cacheEntry(frame));
    assertEquals(1, scope.count());

    scope.reset();
    assertEquals(0, scope.count());

    // Empty scope should validate fine
    scope.validateOrThrow();

    releaseFrame(frame);
  }

  @Test
  public void testGrowOnOverflow() {
    // Records more than the initial capacity (8) to trigger array growth.
    var scope = new OptimisticReadScope();
    var frames = new PageFrame[12];

    for (int i = 0; i < 12; i++) {
      frames[i] = pool.acquire(true, Intention.TEST);
      scope.record(frames[i], frames[i].tryOptimisticRead(), cacheEntry(frames[i]));
    }

    assertEquals(12, scope.count());
    // All stamps should still be valid
    scope.validateOrThrow();

    for (var frame : frames) {
      releaseFrame(frame);
    }
  }

  @Test
  public void testEmptyScopeValidates() {
    // An empty scope (no recorded stamps) should validate successfully.
    var scope = new OptimisticReadScope();
    assertEquals(0, scope.count());
    scope.validateOrThrow();
  }

  @Test
  public void testCrossThreadStampInvalidation() throws Exception {
    // Verifies that an exclusive lock acquired from another thread invalidates the stamp,
    // causing validateOrThrow() to throw (review finding R2).
    var scope = new OptimisticReadScope();
    var frame = pool.acquire(true, Intention.TEST);

    long stamp = frame.tryOptimisticRead();
    scope.record(frame, stamp, cacheEntry(frame));

    var latch = new CountDownLatch(1);
    var error = new AtomicReference<Throwable>();

    // Invalidate from another thread
    var thread = new Thread(() -> {
      try {
        long writeStamp = frame.acquireExclusiveLock();
        frame.releaseExclusiveLock(writeStamp);
      } catch (Throwable t) {
        error.set(t);
      } finally {
        latch.countDown();
      }
    });
    thread.start();
    latch.await();

    if (error.get() != null) {
      fail("Background thread failed: " + error.get());
    }

    try {
      scope.validateOrThrow();
      fail("Expected OptimisticReadFailedException");
    } catch (OptimisticReadFailedException expected) {
      // Expected — stamp was invalidated by the other thread's exclusive lock
    }
  }

  @Test
  public void testReuseAfterReset() {
    // Verifies that the scope can be reused after reset with new stamps.
    var scope = new OptimisticReadScope();
    var frame = pool.acquire(true, Intention.TEST);

    scope.record(frame, frame.tryOptimisticRead(), cacheEntry(frame));
    scope.validateOrThrow();
    scope.reset();

    // Record a fresh stamp and validate again
    scope.record(frame, frame.tryOptimisticRead(), cacheEntry(frame));
    assertEquals(1, scope.count());
    scope.validateOrThrow();

    releaseFrame(frame);
  }

  @Test(expected = OptimisticReadFailedException.class)
  public void testFirstStampInvalidSecondValid() {
    // When the first stamp is invalid but the second is valid, validateOrThrow()
    // should still throw because it checks all stamps.
    var scope = new OptimisticReadScope();
    var frame1 = pool.acquire(true, Intention.TEST);
    var frame2 = pool.acquire(true, Intention.TEST);

    scope.record(frame1, frame1.tryOptimisticRead(), cacheEntry(frame1));
    scope.record(frame2, frame2.tryOptimisticRead(), cacheEntry(frame2));

    // Invalidate only frame1
    long writeStamp = frame1.acquireExclusiveLock();
    frame1.releaseExclusiveLock(writeStamp);

    scope.validateOrThrow();
  }

  // --- Apply-phase epoch integration (YTDB-1178) ---

  @Test
  public void testEpochOverlapFailsEvenWhenAllStampsValid() {
    // Per-page stamps are a temporal-only check. A commit apply phase overlapping the
    // read window must fail validateOrThrow() even though every recorded stamp is still
    // valid — the pages could be a mix of pre- and post-commit state.
    var epoch = new ApplyPhaseEpoch();
    var scope = new OptimisticReadScope(epoch);
    var frame = pool.acquire(true, Intention.TEST);

    scope.reset(); // capture the quiescent epoch
    scope.record(frame, frame.tryOptimisticRead(), cacheEntry(frame));

    // A writer enters the apply phase mid-read; the frame's stamp is untouched.
    epoch.enterApplyPhase();
    try {
      scope.validateOrThrow();
      fail("Expected OptimisticReadFailedException — apply phase overlapped the read");
    } catch (OptimisticReadFailedException expected) {
      // expected — the epoch check caught the overlap the stamps cannot see
    } finally {
      epoch.exitApplyPhase();
    }

    releaseFrame(frame);
  }

  @Test
  public void testValidateLastOrThrowSkipsEpochCheck() {
    // validateLastOrThrow() checks cached-frame identity and the stamp during traversal.
    // It leaves the epoch check to validateOrThrow(). With an apply phase in flight,
    // validateLastOrThrow must pass for a live entry with a valid stamp, while
    // validateOrThrow on the same scope must fail.
    var epoch = new ApplyPhaseEpoch();
    var scope = new OptimisticReadScope(epoch);
    var frame = pool.acquire(true, Intention.TEST);

    scope.reset();
    scope.record(frame, frame.tryOptimisticRead(), cacheEntry(frame));

    epoch.enterApplyPhase();
    try {
      // Identity and stamp checks pass even though an apply phase is in flight.
      scope.validateLastOrThrow();

      try {
        scope.validateOrThrow();
        fail("Expected OptimisticReadFailedException from the epoch check");
      } catch (OptimisticReadFailedException expected) {
        // expected — only validateOrThrow performs the epoch check
      }
    } finally {
      epoch.exitApplyPhase();
    }

    releaseFrame(frame);
  }

  /**
   * Helper to release a frame back to the pool with the required exclusive lock protocol.
   */
  private void releaseFrame(PageFrame frame) {
    long stamp = frame.acquireExclusiveLock();
    frame.setPageCoordinates(-1, -1);
    frame.releaseExclusiveLock(stamp);
    pool.release(frame);
  }
}
