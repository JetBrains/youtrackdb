package org.apache.tinkerpop.gremlin.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.net.BindException;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.kerby.kerberos.kerb.KrbException;
import org.apache.kerby.util.NetworkUtil;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class KdcFixturePortTest {

  private static final String KDC_HOST = "localhost";
  private static final int OLD_PORT = 4588;
  private static final int MAX_UDP_BLOCKER_ATTEMPTS = 16;
  private static final String KRB5_CONFIG = "java.security.krb5.conf";

  @Rule
  public TemporaryFolder folder = new TemporaryFolder();

  @Test
  public void shouldRetryAnOccupiedPortAndStartOnAFreePort() throws Exception {
    final String previousConfig = System.getProperty(KRB5_CONFIG);
    try (var blocker = new ServerSocket()) {
      occupyOldPort(blocker);
      final var attempts = new AtomicInteger();
      final var fixture = new KdcFixture(folder.getRoot().getPath(), KDC_HOST,
          () -> attempts.getAndIncrement() == 0 ? OLD_PORT : NetworkUtil.getServerPort());
      try {
        fixture.setUp();
        assertNotEquals(OLD_PORT, fixture.getPort());
        assertRetriedWithinLimit(attempts.get());
      } finally {
        fixture.close();
      }
      final var defaultFixture = new KdcFixture(folder.getRoot().getPath());
      try {
        defaultFixture.setUp();
        assertNotEquals(OLD_PORT, defaultFixture.getPort());
      } finally {
        defaultFixture.close();
      }
    } finally {
      restoreConfig(previousConfig);
    }
  }

  @Test
  public void shouldPropagateFailureAfterThreeTriesAndAllowFixtureCleanup() throws Exception {
    final String previousConfig = System.getProperty(KRB5_CONFIG);
    try (var blocker = new ServerSocket()) {
      occupyOldPort(blocker);
      final var attempts = new AtomicInteger();
      final var fixture = new KdcFixture(folder.getRoot().getPath(), KDC_HOST, () -> {
        attempts.incrementAndGet();
        return OLD_PORT;
      });

      try {
        assertThrows(KrbException.class, fixture::setUp);
        assertEquals(3, attempts.get());
        assertFalse("The last attempt must remove its configuration file",
            new File(fixture.testDir, "krb5.conf").exists());
        fixture.deletePrincipals();
      } finally {
        fixture.close();
      }
      assertFalse("Closing a fixture that did not start must remove its empty directory",
          fixture.testDir.exists());
    } finally {
      restoreConfig(previousConfig);
    }
  }

  @Test
  public void shouldReleaseTcpListenerBeforeRetryingAfterUdpCollision() throws Exception {
    final String previousConfig = System.getProperty(KRB5_CONFIG);
    try {
      for (int candidate = 0; candidate < MAX_UDP_BLOCKER_ATTEMPTS; candidate++) {
        try (var udpBlocker = new DatagramSocket(new InetSocketAddress(KDC_HOST, 0))) {
          // Let the OS choose and reserve a UDP port atomically, then check its TCP side.
          final var endpoint = (InetSocketAddress) udpBlocker.getLocalSocketAddress();
          try (var tcpProbe = new ServerSocket()) {
            tcpProbe.bind(endpoint);
          } catch (BindException occupied) {
            continue;
          }

          // Only UDP stays occupied. Kerby opens the TCP listener first.
          assertFixtureReleasesTcpListener(endpoint);
          return;
        }
      }
      throw new AssertionError("Could not find a UDP blocker port with a free TCP side");
    } finally {
      restoreConfig(previousConfig);
    }
  }

  private void assertFixtureReleasesTcpListener(final InetSocketAddress endpoint) throws Exception {
    final var attempts = new AtomicInteger();
    final var fixture = new KdcFixture(folder.getRoot().getPath(), KDC_HOST, () -> {
      final int attempt = attempts.incrementAndGet();
      if (attempt == 1) {
        return endpoint.getPort();
      }
      if (attempt == 2) {
        try (var tcpProbe = new ServerSocket()) {
          tcpProbe.bind(endpoint);
        } catch (IOException e) {
          throw new AssertionError("Failed KDC attempt did not release its TCP listener", e);
        }
      }
      return NetworkUtil.getServerPort();
    });
    try {
      fixture.setUp();
      assertNotEquals(endpoint.getPort(), fixture.getPort());
      assertRetriedWithinLimit(attempts.get());
    } finally {
      fixture.close();
    }
  }

  private static void assertRetriedWithinLimit(final int attempts) {
    assertTrue("Expected a retry within three attempts, got " + attempts,
        attempts >= 2 && attempts <= 3);
  }

  private static void occupyOldPort(final ServerSocket blocker) throws IOException {
    try {
      blocker.bind(new InetSocketAddress(KDC_HOST, OLD_PORT));
    } catch (BindException occupied) {
      // Another process already holds the KDC's TCP endpoint.
    }
  }

  private static void restoreConfig(final String previousConfig) {
    if (previousConfig == null) {
      System.clearProperty(KRB5_CONFIG);
    } else {
      System.setProperty(KRB5_CONFIG, previousConfig);
    }
  }
}
