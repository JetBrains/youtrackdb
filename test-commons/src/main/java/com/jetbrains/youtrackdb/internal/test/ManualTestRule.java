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

import org.junit.Assume;
import org.junit.rules.TestRule;
import org.junit.runner.Description;
import org.junit.runners.model.Statement;

/** Skips methods marked with {@link ManualTest} unless a manual run is enabled. */
public final class ManualTestRule implements TestRule {

  private static final String PROPERTY = "youtrackdb.test.manual";

  @Override
  public Statement apply(Statement base, Description description) {
    var manualTest = description.getAnnotation(ManualTest.class);
    if (manualTest == null) {
      return base;
    }
    return new Statement() {
      @Override
      public void evaluate() throws Throwable {
        Assume.assumeTrue(manualTest.reason() + " To run, set -D" + PROPERTY + "=true.",
            "true".equals(System.getProperty(PROPERTY)));
        base.evaluate();
      }
    };
  }
}
