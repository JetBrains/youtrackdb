package com.jetbrains.youtrackdb.internal.core.storage.cache;

import static org.junit.Assert.assertEquals;

import com.jetbrains.youtrackdb.internal.core.storage.cache.RefillOutcomeCounters.Outcome;
import java.util.concurrent.FutureTask;
import org.junit.Test;

public class RefillOutcomeCountersTest {

  @Test
  public void eachOutcomeIncrementsOnlyItsOwnSlotOnTheCallingThread() throws Exception {
    var task = new FutureTask<>(() -> {
      for (var outcome : Outcome.values()) {
        assertEquals(0, RefillOutcomeCounters.count(outcome));
      }
      var outcomes = Outcome.values();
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
    for (var outcome : Outcome.values()) {
      assertEquals(0, RefillOutcomeCounters.count(outcome));
    }
  }
}
