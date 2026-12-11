/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.jetbrains.youtrackdb.internal.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.AssumptionViolatedException;
import org.junit.Test;
import org.junit.function.ThrowingRunnable;
import org.junit.runner.Description;
import org.junit.runners.model.Statement;

public class ManualTestRuleTest {

  private static final String PROPERTY = "youtrackdb.test.manual";
  private static final String REASON = "Needs a long-running workload.";
  private static final Object PROPERTY_LOCK = new Object();
  private final ManualTestRule rule = new ManualTestRule();

  @Test
  public void skipsAnnotatedMethodWithReasonAndPropertyWhenPropertyIsAbsent() throws Throwable {
    var evaluated = new AtomicBoolean();
    var statement = rule.apply(statement(() -> evaluated.set(true)), manualDescription());

    withProperty(null, () -> {
      var failure = assertThrows(AssumptionViolatedException.class, statement::evaluate);
      assertTrue(failure.getMessage().contains(REASON));
      assertTrue(failure.getMessage().contains("-D" + PROPERTY + "=true"));
      assertFalse(evaluated.get());
    });
  }

  @Test
  public void skipsAnnotatedMethodWhenPropertyIsFalse() throws Throwable {
    var evaluated = new AtomicBoolean();
    var statement = rule.apply(statement(() -> evaluated.set(true)), manualDescription());

    withProperty("false", () -> {
      assertThrows(AssumptionViolatedException.class, statement::evaluate);
      assertFalse(evaluated.get());
    });
  }

  @Test
  public void runsAnnotatedMethodWhenPropertyBecomesTrueAfterRuleApplication() throws Throwable {
    var evaluated = new AtomicBoolean();
    withProperty(null, () -> {
      var statement = rule.apply(statement(() -> evaluated.set(true)), manualDescription());
      withProperty("true", statement::evaluate);
      assertTrue(evaluated.get());
    });
  }

  @Test
  public void runsUnannotatedMethodWithPropertyAbsentAndWithPropertyTrue() throws Throwable {
    var evaluations = new AtomicInteger();
    var statement = rule.apply(statement(evaluations::incrementAndGet),
        Description.createTestDescription(ManualTestRuleTest.class, "ordinaryFixture"));

    withProperty(null, statement::evaluate);
    assertEquals(1, evaluations.get());
    withProperty("true", statement::evaluate);
    assertEquals(2, evaluations.get());
  }

  private static Description manualDescription() throws NoSuchMethodException {
    var method = ManualTestRuleTest.class.getDeclaredMethod("manualFixture");
    return Description.createTestDescription(ManualTestRuleTest.class, method.getName(),
        method.getAnnotations());
  }

  @ManualTest(reason = REASON)
  private static void manualFixture() {
  }

  private static Statement statement(ThrowingRunnable body) {
    return new Statement() {
      @Override
      public void evaluate() throws Throwable {
        body.run();
      }
    };
  }

  private static void withProperty(String value, ThrowingRunnable body) throws Throwable {
    synchronized (PROPERTY_LOCK) {
      var previous = System.getProperty(PROPERTY);
      try {
        setProperty(value);
        body.run();
      } finally {
        setProperty(previous);
      }
    }
  }

  private static void setProperty(String value) {
    if (value == null) {
      System.clearProperty(PROPERTY);
    } else {
      System.setProperty(PROPERTY, value);
    }
  }
}
