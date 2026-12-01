package com.jetbrains.youtrackdb.internal.common.profiler.monitoring;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import java.lang.reflect.Modifier;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.Test;

public class CompletionValuesTest {

  // A legacy implementation supplies only the original methods. New facts remain unknown.
  private static class LegacyDetails implements QueryMetricsListener.QueryDetails {
    @Override
    public String getQuery() {
      throw new AssertionError("A retained snapshot must not resolve query text");
    }

    @Override
    public String getQuerySummary() {
      return null;
    }

    @Override
    public String getTransactionTrackingId() {
      return null;
    }
  }

  @Test
  public void legacyDetailsHaveExplicitAbsenceWithoutInventingSuccessOrZero() {
    var details = new LegacyDetails();
    var value = QueryCompletion.capture(details);
    assertNull(value.transactionTrackingId());
    assertNull(value.explicitTrackingId());
    assertNull(value.querySummary());
    assertNull(value.operationName());
    assertNull(value.collectionName());
    assertNull(value.databaseName());
    assertNull(value.outcome());
    assertEquals(OptionalLong.empty(), value.resultCount());
    assertEquals(OptionalLong.empty(), value.startedAtEpochNanos());
    assertEquals(OptionalLong.empty(), value.finishedAtEpochNanos());
    assertEquals(OptionalLong.empty(), value.slowQueryThresholdOverrideNanos());
    assertNull(details.getErrorType());
    assertNull(details.getParentContext());
    assertNull(details.getExecutionPlan());
    TransactionMetricsListener.TransactionDetails tx = () -> "42";
    assertEquals("42", tx.getTransactionTrackingId());
    assertNull(tx.getDatabaseName());
    assertNull(tx.getExplicitTrackingId());
    TransactionMetricsListener.NO_OP.writeTransactionCommitted(tx, 1, 2);
    TransactionMetricsListener.NO_OP.writeTransactionFailed(tx, 1, 2, new Exception());
    QueryMetricsListener.NO_OP.queryFinished(details, 1, 2);
  }

  @Test
  public void snapshotSurvivesViewInvalidationAndNeverReadsLiveObjects() {
    var live = new LegacyDetails() {
      boolean closed;

      @Override
      public com.jetbrains.youtrackdb.internal.core.query.ExecutionPlan getExecutionPlan() {
        throw new AssertionError("A retained snapshot must not resolve a plan");
      }

      @Override
      public String getTransactionTrackingId() {
        if (closed) {
          throw new IllegalStateException();
        }
        return "entry-tx";
      }

      @Override
      public String getQuerySummary() {
        return "caller-tag";
      }

      @Override
      public String getExplicitTrackingId() {
        return "caller-id";
      }

      @Override
      public String getOperationName() {
        return "select";
      }

      @Override
      public String getCollectionName() {
        return "Item";
      }

      @Override
      public String getDatabaseName() {
        return "db";
      }

      @Override
      public CompletionOutcome getOutcome() {
        return CompletionOutcome.succeeded();
      }

      @Override
      public OptionalLong getResultCount() {
        return OptionalLong.of(0);
      }

      @Override
      public OptionalLong getStartedAtEpochNanos() {
        return OptionalLong.of(100);
      }

      @Override
      public OptionalLong getFinishedAtEpochNanos() {
        return OptionalLong.of(500);
      }

      @Override
      public OptionalLong getSlowQueryThresholdOverrideNanos() {
        return OptionalLong.of(0);
      }

      @Override
      public Context getParentContext() {
        throw new AssertionError("Context is callback-scoped");
      }
    };
    assertNull(live.getErrorType());
    var value = QueryCompletion.capture(live);
    live.closed = true;
    assertEquals("entry-tx", value.transactionTrackingId());
    assertEquals("caller-id", value.explicitTrackingId());
    assertEquals("caller-tag", value.querySummary());
    assertEquals("select", value.operationName());
    assertEquals("Item", value.collectionName());
    assertEquals("db", value.databaseName());
    assertEquals(CompletionOutcome.succeeded(), value.outcome());
    assertEquals(OptionalLong.of(0), value.resultCount());
    assertEquals(OptionalLong.of(100), value.startedAtEpochNanos());
    assertEquals(OptionalLong.of(500), value.finishedAtEpochNanos());
    assertEquals(OptionalLong.of(0), value.slowQueryThresholdOverrideNanos());
  }

  @Test
  public void failureRetainsOnlyTypeThroughFactoriesAndOutcomeDerivedAccessor() {
    var failure = new IllegalArgumentException("sensitive-value", new Exception("sensitive-cause"));
    var outcome = CompletionOutcome.failed(failure);
    assertFalse(outcome.success());
    assertEquals(IllegalArgumentException.class.getName(), outcome.errorType());
    assertFalse(outcome.toString().contains("sensitive"));
    assertTrue(CompletionOutcome.succeeded().success());
    assertNull(CompletionOutcome.succeeded().errorType());
    assertThrows(NullPointerException.class, () -> CompletionOutcome.failed(null));
    // No caller can inject a message or construct contradictory success and error values.
    assertTrue(Modifier.isFinal(CompletionOutcome.class.getModifiers()));
    for (var constructor : CompletionOutcome.class.getDeclaredConstructors()) {
      assertTrue(Modifier.isPrivate(constructor.getModifiers()));
    }
    var sameType = CompletionOutcome.failed(new IllegalArgumentException("different-message"));
    assertEquals(outcome, sameType);
    assertEquals(outcome.hashCode(), sameType.hashCode());
    var success = CompletionOutcome.succeeded();
    assertEquals(success, CompletionOutcome.succeeded());
    assertEquals(success.hashCode(), CompletionOutcome.succeeded().hashCode());
    assertEquals("CompletionOutcome[success=true, errorType=null]", success.toString());
    assertFalse(outcome.equals(null));
    assertFalse(outcome.equals("not an outcome"));
    assertFalse(outcome.equals(CompletionOutcome.succeeded()));
    assertFalse(outcome.equals(CompletionOutcome.failed(new IllegalStateException())));
    var details = new LegacyDetails() {
      @Override
      public CompletionOutcome getOutcome() {
        return outcome;
      }
    };
    assertEquals(outcome.errorType(), details.getErrorType());
    var retained = QueryCompletion.capture(details);
    assertEquals(outcome, retained.outcome());
    assertEquals(details.getErrorType(), retained.outcome().errorType());
    // Allow only the scalar types that the callback can safely hand off.
    var allowedTypes = Set.of(boolean.class, OptionalLong.class, String.class,
        CompletionOutcome.class);
    for (var type : new Class<?>[] {QueryCompletion.class, CompletionOutcome.class}) {
      for (var field : type.getDeclaredFields()) {
        if (!Modifier.isStatic(field.getModifiers())) {
          assertTrue("Unexpected retained field: " + field,
              allowedTypes.contains(field.getGenericType()));
        }
      }
    }
  }

  @Test
  public void contextUsesHostStorageAndScopeRestoresPreviousValue() {
    var key = ContextKey.<String>named("completion-test");
    var previous = Context.current();
    var captured = previous.with(key, "entry");
    try (var ignored = captured.makeCurrent()) {
      assertEquals("entry", Context.current().get(key));
    }
    assertSame(previous, Context.current());
    assertEquals("entry", captured.get(key));
  }
}
