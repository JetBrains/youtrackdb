package com.jetbrains.youtrackdb.internal.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.SequentialTest;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBInternalEmbedded;
import com.jetbrains.youtrackdb.internal.core.engine.Engine;
import com.jetbrains.youtrackdb.internal.core.shutdown.ShutdownHandler;
import com.jetbrains.youtrackdb.internal.core.storage.Storage;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.experimental.categories.Category;
import org.junit.rules.TemporaryFolder;

/**
 * Tests the YouTrackDB engine shutdown handler mechanism.
 */
@Category(SequentialTest.class)
public class YouTrackShutDownTest {

  @Rule
  public final TemporaryFolder temporary = new TemporaryFolder();

  private int test = 0;

  @Before
  public void before() {
    YouTrackDBEnginesManager.instance().startup();
  }

  @After
  public void after() {
    YouTrackDBEnginesManager.instance().startup();
  }

  @Test
  public void testShutdownHandler() {

    YouTrackDBEnginesManager.instance()
        .addShutdownHandler(
            new ShutdownHandler() {
              @Override
              public int getPriority() {
                return 0;
              }

              @Override
              public void shutdown() throws Exception {
                test += 1;
              }
            });

    YouTrackDBEnginesManager.instance().shutdown();
    assertEquals(1, test);
    YouTrackDBEnginesManager.instance().startup();
    YouTrackDBEnginesManager.instance().shutdown();
    assertEquals(1, test);
  }

  @Test
  public void freshJvmWithHostPropertyKeepsHostSignalsAndAddsNoHookAtEachStart() throws Exception {
    checkFreshJvm(true);
  }

  @Test
  public void freshJvmWithoutHostPropertyRegistersEngineSignalsAndHookAtEachStart()
      throws Exception {
    checkFreshJvm(false);
  }

  @Test
  public void singletonRestartWithHostControlKeepsHostSignalsAndAddsNoHook() throws Exception {
    checkSingletonRestart(true);
  }

  @Test
  public void singletonRestartWithEngineControlRegistersEngineSignalsAndHook() throws Exception {
    checkSingletonRestart(false);
  }

  private void checkFreshJvm(boolean hostControl) throws Exception {
    var command = new ArrayList<String>();
    command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
    command.add("-Xmx256m");
    command.add("--add-opens=java.base/java.lang=ALL-UNNAMED");
    if (hostControl) {
      command.add("-Dyoutrackdb.environment.hostControlsProcessExit=true");
    }
    var classPath =
        System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
    var classPathFile = temporary.newFile("classpath.args").toPath();
    // The launcher reads argument files in the system encoding. Quote the entire class path
    // so it remains one argument, and escape literals the launcher treats specially in quotes.
    var escapedClassPath = classPath.replace("\\", "\\\\").replace("\"", "\\\"")
        .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t").replace("\f", "\\f");
    Files.writeString(classPathFile, "-cp\n\"" + escapedClassPath + "\"\n",
        Charset.forName(System.getProperty("native.encoding")));
    command.addAll(List.of("@" + classPathFile,
        HostProcessControlProbe.class.getName(), Boolean.toString(hostControl)));

    // Redirect output so the child can write while the parent waits.
    var log = temporary.newFile().toPath();
    var builder =
        new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile());
    for (var name : List.of("JDK_JAVA_OPTIONS", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS")) {
      builder.environment().remove(name);
    }

    var child = builder.start();
    boolean exited;
    try {
      exited = child.waitFor(60, TimeUnit.SECONDS);
    } finally {
      if (child.isAlive()) {
        child.destroyForcibly();
        assertTrue("Could not terminate host control probe", child.waitFor(10, TimeUnit.SECONDS));
      }
    }

    var output = Files.readString(log);
    assertTrue("Host control probe timed out:\n" + output, exited);
    assertEquals("Host control probe failed:\n" + output, 0, child.exitValue());
    assertTrue("Host control probe did not finish its checks:\n" + output,
        output.contains(HostProcessControlProbe.COMPLETED));
  }

  private static void checkSingletonRestart(boolean hostControl) throws Exception {
    var setting = GlobalConfiguration.ENVIRONMENT_HOST_CONTROLS_PROCESS_EXIT;
    var wasChanged = setting.isChanged();
    var previousValue = setting.getValueAsBoolean();
    var manager = YouTrackDBEnginesManager.instance();
    assertTrue("Manager must be active before the restart check", manager.isActive());
    manager.shutdown();
    assertFalse("Manager must be inactive after shutdown", manager.isActive());

    try (var signals = new HostProcessControlProbe()) {
      var baselineHooks = HostProcessControlProbe.registeredHooks();
      signals.installHostHandlers();
      setting.setValue(hostControl);
      try {
        manager.startup();
        assertTrue("Manager must be active after restart", manager.isActive());
        signals.assertRegistrations(hostControl, baselineHooks);
      } finally {
        manager.shutdown();
      }
      assertFalse("Manager must be inactive after final shutdown", manager.isActive());
    } finally {
      if (wasChanged) {
        setting.setValue(previousValue);
      } else {
        setting.resetToDefault();
      }
    }
  }

  /**
   * Verifies that shutdownEngines() catches and logs exceptions thrown by individual
   * engines without propagating them, so that a single failing engine does not prevent
   * the rest of the shutdown sequence from completing. Registers both a healthy and a
   * failing engine, then asserts that shutdown() was invoked on both regardless of
   * ConcurrentHashMap iteration order.
   *
   * <p>The test engines remain in the singleton's engines map after this test, but
   * they are harmless: after shutdown() they report isRunning()==false, so
   * shutdownEngines() skips them in subsequent calls via the isRunning() guard.
   */
  @Test
  public void testShutdownEnginesCatchesExceptions() {
    var manager = YouTrackDBEnginesManager.instance();
    var failingEngineName = "test-failing-engine";
    var healthyEngineName = "test-healthy-engine";

    // Track whether shutdown() was actually invoked on each engine.
    var failingShutdownCalled = new AtomicBoolean(false);
    var healthyShutdownCalled = new AtomicBoolean(false);

    // Register a healthy engine that shuts down normally.
    manager.registerEngine(
        createTestEngine(healthyEngineName, false, healthyShutdownCalled));
    // Register a failing engine whose shutdown() always throws.
    manager.registerEngine(
        createTestEngine(failingEngineName, true, failingShutdownCalled));

    // If shutdownEngines() fails to catch the exception, manager.shutdown()
    // will throw and the assertions below will never execute, failing this test.
    manager.shutdown();

    // Both engines' shutdown() must have been called, regardless of iteration order.
    assertTrue("Failing engine shutdown() should have been called",
        failingShutdownCalled.get());
    assertTrue("Healthy engine shutdown() should have been called",
        healthyShutdownCalled.get());

    // Both engines should be in non-running state.
    assertFalse("Failing engine should not be running after shutdown",
        manager.getEngine(failingEngineName).isRunning());
    assertFalse("Healthy engine should not be running after shutdown",
        manager.getEngine(healthyEngineName).isRunning());
  }

  /**
   * Creates a test engine stub. If {@code failOnShutdown} is true, the engine's
   * shutdown() throws a RuntimeException after transitioning to the non-running state.
   * The {@code shutdownCalled} flag is set to true when shutdown() is invoked,
   * allowing the caller to verify invocation independently of isRunning() state.
   */
  private static Engine createTestEngine(String name, boolean failOnShutdown,
      AtomicBoolean shutdownCalled) {
    return new Engine() {
      private boolean running = true;

      @Override
      public String getName() {
        return name;
      }

      @Override
      public Storage createStorage(String iURL, long maxWalSegSize,
          long doubleWriteLogMaxSegSize, int storageId,
          YouTrackDBInternalEmbedded context) {
        return null;
      }

      @Override
      public void shutdown() {
        shutdownCalled.set(true);
        running = false;
        if (failOnShutdown) {
          throw new RuntimeException("Simulated engine shutdown failure");
        }
      }

      @Override
      public void startup() {
        running = true;
      }

      @Override
      public String getNameFromPath(String dbPath) {
        return dbPath;
      }

      @Override
      public boolean isRunning() {
        return running;
      }
    };
  }
}
