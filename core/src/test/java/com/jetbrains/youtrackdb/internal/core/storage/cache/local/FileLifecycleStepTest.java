package com.jetbrains.youtrackdb.internal.core.storage.cache.local;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.jetbrains.youtrackdb.internal.common.concur.lock.ThreadInterruptedException;
import com.jetbrains.youtrackdb.internal.common.thread.ScheduledThreadPoolExecutorWithLogging;
import com.jetbrains.youtrackdb.internal.core.exception.WriteCacheException;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.Timeout;

public class FileLifecycleStepTest {

  @Rule
  public final Timeout timeout = Timeout.seconds(30);

  @Test
  public void callerGuardsRejectWorkOnlyOnTheCommitExecutor() throws Exception {
    try (var executor = new ScheduledThreadPoolExecutorWithLogging(
        1, Executors.defaultThreadFactory())) {
      FileLifecycleStep.requireCaller(executor);
      FileLifecycleStep.requireRegistrationCaller(executor);
      executor.submit(() -> {
        var lifecycle = assertThrows(IllegalStateException.class,
            () -> FileLifecycleStep.requireCaller(executor));
        assertTrue(lifecycle.getMessage().contains("commitExecutor()"));
        var registration = assertThrows(IOException.class,
            () -> FileLifecycleStep.requireRegistrationCaller(executor));
        assertTrue(registration.getMessage().contains("commitExecutor()"));
      }).get(10, TimeUnit.SECONDS);
    }
  }

  @Test
  public void awaitPreservesIoAndUncheckedFailuresButWrapsOtherCheckedFailures() {
    try (var step = new FileLifecycleStep("storage", "File shrink")) {
      var io = new IOException("I/O failure");
      assertSame(io, assertThrows(IOException.class,
          () -> step.await(CompletableFuture.failedFuture(io))));
      var runtime = new IllegalStateException("shrink failed");
      assertSame(runtime, assertThrows(IllegalStateException.class,
          () -> step.await(CompletableFuture.failedFuture(runtime))));
      var fatal = new AssertionError("shrink error");
      assertSame(fatal, assertThrows(AssertionError.class,
          () -> step.await(CompletableFuture.failedFuture(fatal))));
      var checked = new Exception("checked failure");
      var wrapped = assertThrows(WriteCacheException.class,
          () -> step.await(CompletableFuture.failedFuture(checked)));
      assertSame(checked, wrapped.getCause());
      assertTrue(wrapped.getMessage().contains("File shrink failed"));
    }
  }

  @Test
  public void awaitClosePreservesUncheckedFailuresAndWrapsCancellationAndIoFailures() {
    try (var step = new FileLifecycleStep("storage", "File close")) {
      var cancelled = new CompletableFuture<Void>();
      cancelled.cancel(false);
      assertTrue(assertThrows(WriteCacheException.class, () -> step.awaitClose(cancelled))
          .getCause() instanceof CancellationException);

      var io = new IOException("close I/O failure");
      var wrapped = assertThrows(WriteCacheException.class,
          () -> step.awaitClose(CompletableFuture.failedFuture(io)));
      assertTrue(wrapped.getCause() instanceof ExecutionException);
      assertSame(io, wrapped.getCause().getCause());
      assertTrue(wrapped.getMessage().contains("File close was abnormally terminated"));
      var runtime = new IllegalStateException("close failed");
      assertSame(runtime, assertThrows(IllegalStateException.class,
          () -> step.awaitClose(CompletableFuture.failedFuture(runtime))));
      var fatal = new AssertionError("close error");
      assertSame(fatal, assertThrows(AssertionError.class,
          () -> step.awaitClose(CompletableFuture.failedFuture(fatal))));
    }
  }

  @Test
  public void successfulRegistrationReportsDeferredInterruptAndRestoresFlag() {
    Thread.currentThread().interrupt();
    try {
      var failure = assertThrows(IOException.class, () -> FileLifecycleStep
          .awaitRegistration("storage", () -> CompletableFuture.completedFuture(42)));
      assertTrue(failure.getCause() instanceof InterruptedException);
      assertEquals(0, failure.getSuppressed().length);
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  public void closeReportsInterruptReceivedAfterSuccessfulAwait() throws Exception {
    var step = new FileLifecycleStep("storage", "File shrink");
    assertEquals(Integer.valueOf(42), step.await(CompletableFuture.completedFuture(42)));
    Thread.currentThread().interrupt();
    try {
      var failure = assertThrows(ThreadInterruptedException.class, step::close);
      assertTrue(failure.getCause() instanceof InterruptedException);
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  public void registrationReportsCancellationAndNewCheckedStepFailure() {
    final var cancelled = new CompletableFuture<>();
    cancelled.cancel(false);
    assertThrows(java.io.IOException.class,
        () -> FileLifecycleStep.awaitRegistration("storage", () -> cancelled));

    final var failure = new Exception("unexpected checked failure");
    assertSame(failure, assertThrows(java.io.IOException.class,
        () -> FileLifecycleStep.awaitRegistration("storage",
            () -> CompletableFuture.failedFuture(failure)))
        .getCause());
  }

  @Test
  public void registrationReportsInterruptAsCheckedAndCarriesUncheckedStepFailure() {
    final var stepFailure = new IllegalStateException("registration failed");
    assertSame(stepFailure, assertThrows(IllegalStateException.class,
        () -> FileLifecycleStep.awaitRegistration("storage",
            () -> CompletableFuture.failedFuture(stepFailure))));

    Thread.currentThread().interrupt();
    try {
      final var report = assertThrows(IOException.class,
          () -> FileLifecycleStep.awaitRegistration("storage",
              () -> CompletableFuture.failedFuture(stepFailure)));
      assertTrue(report.getCause() instanceof InterruptedException);
      assertEquals(1, report.getSuppressed().length);
      assertSame(stepFailure, report.getSuppressed()[0]);
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  public void registrationPreservesCheckedStepFailureAndSuppressesInterruptReport() {
    final var stepFailure = new IOException("registration failed");
    Thread.currentThread().interrupt();
    try {
      assertSame(stepFailure, assertThrows(IOException.class,
          () -> FileLifecycleStep.awaitRegistration("storage",
              () -> CompletableFuture.failedFuture(stepFailure))));
      assertEquals(1, stepFailure.getSuppressed().length);
      assertTrue(stepFailure.getSuppressed()[0] instanceof IOException);
      assertTrue(stepFailure.getSuppressed()[0].getCause() instanceof InterruptedException);
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  public void registrationPreservesErrorAndSuppressesCheckedInterruptReport() {
    final var fatal = new AssertionError("registration failed");
    Thread.currentThread().interrupt();
    try {
      assertSame(fatal, assertThrows(AssertionError.class,
          () -> FileLifecycleStep.awaitRegistration("storage",
              () -> CompletableFuture.failedFuture(fatal))));
      assertEquals(1, fatal.getSuppressed().length);
      assertTrue(fatal.getSuppressed()[0] instanceof java.io.IOException);
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  public void completedFutureDefersPreexistingInterruptUntilClose() throws Exception {
    final var completed = CompletableFuture.completedFuture(42);
    try {
      final var step = new FileLifecycleStep("storage", "File shrink");
      Thread.currentThread().interrupt();

      assertEquals(Integer.valueOf(42), step.await(completed));
      assertFalse(Thread.currentThread().isInterrupted());
      assertThrows(ThreadInterruptedException.class, step::close);
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  public void firstInterruptionRemainsTheCauseAfterFurtherInterruptsAtCompletionAndCleanup()
      throws Exception {
    final var allowCompletion = new CountDownLatch(1);
    final var original = new AtomicReference<InterruptedException>();
    final var future = new FutureTask<>(() -> {
      assertTrue(allowCompletion.await(10, TimeUnit.SECONDS));
      return 42;
    }) {
      @Override
      public Integer get() throws InterruptedException, ExecutionException {
        try {
          final var result = super.get(10, TimeUnit.SECONDS);
          // Deliver another interrupt after completion but before the caller leaves await.
          Thread.currentThread().interrupt();
          return result;
        } catch (InterruptedException interrupted) {
          original.set(interrupted);
          allowCompletion.countDown();
          throw interrupted;
        } catch (TimeoutException timedOut) {
          throw new AssertionError(timedOut);
        }
      }
    };

    final var worker = Thread.ofVirtual().start(future);
    try {
      final var step = new FileLifecycleStep("storage", "File shrink");
      Thread.currentThread().interrupt();

      assertEquals(Integer.valueOf(42), step.await(future));
      assertFalse(Thread.currentThread().isInterrupted());
      // A cleanup-time interrupt must not replace the interruption already observed by await.
      Thread.currentThread().interrupt();
      final var failure = assertThrows(ThreadInterruptedException.class, step::close);
      assertSame(original.get(), failure.getCause());
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
      allowCompletion.countDown();
      assertTrue(worker.join(Duration.ofSeconds(10)));
    }
  }
}
