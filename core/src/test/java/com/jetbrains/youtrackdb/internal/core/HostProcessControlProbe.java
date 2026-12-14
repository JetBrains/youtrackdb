package com.jetbrains.youtrackdb.internal.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import sun.misc.Signal;

/** Checks JVM process registrations without sending a signal. */
public final class HostProcessControlProbe implements AutoCloseable {

  static final String COMPLETED = "Host process control registration checks completed";

  private final sun.misc.SignalHandler hostHandler = signal -> {
  };
  private final Map<Signal, sun.misc.SignalHandler> previousHandlers = new LinkedHashMap<>();

  @SuppressWarnings("SystemOut") // The parent checks this message as well as the exit code.
  public static void main(String[] args) throws Exception {
    boolean hostControl = Boolean.parseBoolean(args[0]);
    assertEquals("A JVM hook was present before initialization", Set.of(), registeredHooks());
    // Initialize the JVM logging hook before measuring the engine's registrations.
    java.util.logging.LogManager.getLogManager();
    var baselineHooks = registeredHooks();
    try (var signals = new HostProcessControlProbe()) {
      signals.installHostHandlers();
      signals.assertRegistrations(true, baselineHooks);

      var manager = YouTrackDBEnginesManager.instance();
      try {
        assertTrue("Manager must be active after first start", manager.isActive());
        signals.assertRegistrations(hostControl, baselineHooks);
        manager.shutdown();
        assertFalse("Manager must be inactive after shutdown", manager.isActive());
        signals.assertRegistrations(true, baselineHooks);
        manager.startup();
        assertTrue("Manager must be active after restart", manager.isActive());
        signals.assertRegistrations(hostControl, baselineHooks);
      } finally {
        manager.shutdown();
        manager.shutdownPools();
      }
      assertFalse("Manager must be inactive after final shutdown", manager.isActive());
      signals.assertRegistrations(true, baselineHooks);
    }
    System.out.println(COMPLETED);
  }

  void installHostHandlers() {
    for (var name : new String[] {"INT", "TERM", "TRAP"}) {
      try {
        var signal = new Signal(name);
        previousHandlers.put(signal, Signal.handle(signal, hostHandler));
      } catch (IllegalArgumentException ignored) {
        // Some platforms do not let Java handle every signal.
      }
    }
    assertFalse("The JVM must expose at least one test signal", previousHandlers.isEmpty());
  }

  void assertRegistrations(boolean hostControl, Set<?> baselineHooks)
      throws ReflectiveOperationException {
    for (var signal : previousHandlers.keySet()) {
      // Signal.handle returns the registered handler. Restore it without raising the signal.
      var observed = Signal.handle(signal, hostHandler);
      Signal.handle(signal, observed);
      assertTrue("Unexpected handler for " + signal,
          hostControl ? observed == hostHandler : observed instanceof SignalHandler);
    }

    var observedHooks = registeredHooks();
    if (hostControl) {
      assertEquals("The JVM hook set changed", baselineHooks, observedHooks);
    } else {
      assertTrue("Existing JVM hooks changed", observedHooks.containsAll(baselineHooks));
      assertEquals("Number of new JVM hooks", 1, observedHooks.size() - baselineHooks.size());
      var newHook = observedHooks.stream().filter(hook -> !baselineHooks.contains(hook))
          .findFirst().orElseThrow();
      assertTrue("New JVM hook must be a YouTrackDBShutdownHook: " + newHook.getClass().getName(),
          newHook instanceof YouTrackDBShutdownHook);
    }
  }

  static Set<?> registeredHooks() throws ReflectiveOperationException {
    // Read the JVM registry. An engine hook object alone does not prove registration.
    var registryClass = Class.forName("java.lang.ApplicationShutdownHooks");
    var hooks = registryClass.getDeclaredField("hooks");
    hooks.setAccessible(true);
    synchronized (registryClass) {
      var registered = (Map<?, ?>) hooks.get(null);
      return Set.copyOf(registered.keySet());
    }
  }

  @Override
  public void close() {
    previousHandlers.forEach(Signal::handle);
  }
}
