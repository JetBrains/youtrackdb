package com.jetbrains.youtrackdb.internal.common.profiler.monitoring;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.internal.SequentialTest;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Test;
import org.junit.experimental.categories.Category;

@Category(SequentialTest.class)
public class GlobalMetricsListenersTest {

  private final EqualListener first = new EqualListener();
  private final EqualListener second = new EqualListener();
  private final EqualListener third = new EqualListener();

  @After
  public void removeListeners() {
    for (var listener : List.of(first, second, third)) {
      YourTracks.removeGlobalQueryListener(listener);
      YourTracks.removeGlobalTransactionListener(listener);
    }
  }

  @Test
  public void membershipUsesIdentityAndReRegistrationMovesToTheEnd() {
    assertNotSame(first, second);
    assertEquals(first, second);
    assertTrue(YourTracks.registerGlobalQueryListener(first));
    assertTrue(YourTracks.registerGlobalQueryListener(second));
    assertTrue(YourTracks.registerGlobalTransactionListener(first));
    assertTrue(YourTracks.registerGlobalTransactionListener(second));

    var captured = GlobalMetricsListeners.snapshot();
    assertFalse(YourTracks.registerGlobalQueryListener(first));
    assertFalse(YourTracks.registerGlobalTransactionListener(first));
    assertFalse(YourTracks.removeGlobalQueryListener(third));
    assertFalse(YourTracks.removeGlobalTransactionListener(third));
    assertSame(captured, GlobalMetricsListeners.snapshot());

    assertTrue(YourTracks.removeGlobalQueryListener(first));
    assertTrue(YourTracks.removeGlobalTransactionListener(first));
    assertTrue(YourTracks.registerGlobalQueryListener(first));
    assertTrue(YourTracks.registerGlobalTransactionListener(first));

    assertOrder(captured.queryListeners(), first, second);
    assertOrder(captured.transactionListeners(), first, second);
    assertThrows(UnsupportedOperationException.class, captured.queryListeners()::clear);
    assertThrows(UnsupportedOperationException.class, captured.transactionListeners()::clear);
    var current = GlobalMetricsListeners.snapshot();
    assertOrder(current.queryListeners(), second, first);
    assertOrder(current.transactionListeners(), second, first);
  }

  @Test
  public void nullRegistrationAndRemovalLeaveTheSnapshotUnchanged() {
    var before = GlobalMetricsListeners.snapshot();
    assertThrows(NullPointerException.class, () -> YourTracks.registerGlobalQueryListener(null));
    assertThrows(NullPointerException.class, () -> YourTracks.removeGlobalQueryListener(null));
    assertThrows(NullPointerException.class,
        () -> YourTracks.registerGlobalTransactionListener(null));
    assertThrows(NullPointerException.class,
        () -> YourTracks.removeGlobalTransactionListener(null));
    assertSame(before, GlobalMetricsListeners.snapshot());
  }

  @Test
  public void competingSameObjectRegistrationsAndRemovalsHaveExactlyOneWinner()
      throws Exception {
    assertTrue(YourTracks.registerGlobalQueryListener(first));
    var registrations = contend(
        () -> YourTracks.registerGlobalQueryListener(second),
        () -> YourTracks.registerGlobalQueryListener(second));
    assertEquals(1, registrations.stream().filter(Boolean::booleanValue).count());
    var registered = GlobalMetricsListeners.snapshot();
    assertOrder(registered.queryListeners(), first, second);

    var removals = contend(
        () -> YourTracks.removeGlobalQueryListener(second),
        () -> YourTracks.removeGlobalQueryListener(second));
    assertEquals(1, removals.stream().filter(Boolean::booleanValue).count());
    assertOrder(GlobalMetricsListeners.snapshot().queryListeners(), first);
    assertOrder(registered.queryListeners(), first, second);
  }

  @Test
  public void competingChangesToDifferentListsBothSurviveInRegistrationOrder() throws Exception {
    assertTrue(YourTracks.registerGlobalQueryListener(first));
    assertTrue(YourTracks.registerGlobalTransactionListener(first));

    assertEquals(List.of(true, true), contend(
        () -> YourTracks.registerGlobalQueryListener(second),
        () -> YourTracks.registerGlobalTransactionListener(third)));

    var current = GlobalMetricsListeners.snapshot();
    assertOrder(current.queryListeners(), first, second);
    assertOrder(current.transactionListeners(), first, third);
  }

  private static List<Boolean> contend(Callable<Boolean> left, Callable<Boolean> right)
      throws Exception {
    var entering = new CountDownLatch(2);
    var firstCall = new FutureTask<>(() -> {
      entering.countDown();
      return left.call();
    });
    var secondCall = new FutureTask<>(() -> {
      entering.countDown();
      return right.call();
    });
    var firstThread = Thread.ofPlatform().daemon().unstarted(firstCall);
    var secondThread = Thread.ofPlatform().daemon().unstarted(secondCall);
    try {
      synchronized (GlobalMetricsListeners.class) {
        firstThread.start();
        secondThread.start();
        assertTrue(entering.await(10, TimeUnit.SECONDS));
        // Hold the writer lock until both calls are waiting to change the registry.
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (firstThread.getState() != Thread.State.BLOCKED
            || secondThread.getState() != Thread.State.BLOCKED) {
          assertTrue("Both writers must contend for the registry lock",
              System.nanoTime() - deadline < 0);
          Thread.sleep(1);
        }
      }
      return List.of(firstCall.get(10, TimeUnit.SECONDS), secondCall.get(10, TimeUnit.SECONDS));
    } finally {
      firstThread.join(TimeUnit.SECONDS.toMillis(10));
      secondThread.join(TimeUnit.SECONDS.toMillis(10));
    }
  }

  private static void assertOrder(List<?> actual, Object... expected) {
    assertEquals(expected.length, actual.size());
    for (int i = 0; i < expected.length; i++) {
      assertSame(expected[i], actual.get(i));
    }
  }

  private static final class EqualListener
      implements QueryMetricsListener, TransactionMetricsListener {

    @Override
    public void queryFinished(QueryDetails details, long startedAtMillis, long durationNanos) {
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof EqualListener;
    }

    @Override
    public int hashCode() {
      return 1;
    }
  }
}
