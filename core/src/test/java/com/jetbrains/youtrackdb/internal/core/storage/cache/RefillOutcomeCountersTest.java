package com.jetbrains.youtrackdb.internal.core.storage.cache;

import static org.junit.Assert.assertEquals;

import com.jetbrains.youtrackdb.internal.core.storage.cache.RefillOutcomeCounters.Outcome;
import java.util.concurrent.FutureTask;
import org.junit.Test;

public class RefillOutcomeCountersTest {

  @Test
  public void eachOutcomeIncrementsOnlyItsOwnSlotOnTheCallingThread() throws Exception {
    var outcomes = Outcome.values();
    // A reused test worker can already have counts from earlier refills.
    var baseline = new long[outcomes.length];
    for (int i = 0; i < outcomes.length; i++) {
      baseline[i] = RefillOutcomeCounters.count(outcomes[i]);
    }
    var task = new FutureTask<>(() -> {
      for (var outcome : outcomes) {
        assertEquals(0, RefillOutcomeCounters.count(outcome));
      }
      for (int i = 0; i < outcomes.length; i++) {
        for (int n = 0; n <= i; n++) {
          RefillOutcomeCounters.record(outcomes[i]);
        }
      }
      for (int i = 0; i < outcomes.length; i++) {
        assertEquals(i + 1L, RefillOutcomeCounters.count(outcomes[i]));
      }
      return null;
    });
    new Thread(task).start();
    task.get();
    for (int i = 0; i < outcomes.length; i++) {
      assertEquals(baseline[i], RefillOutcomeCounters.count(outcomes[i]));
    }
  }
}
