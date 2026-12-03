package org.apache.tinkerpop.gremlin.server;

import static org.junit.Assert.assertEquals;

import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import org.apache.tinkerpop.gremlin.driver.Cluster;
import org.junit.Test;

public class GremlinServerEphemeralPortTest {

  @Test
  public void shouldServeRequestsWhilePort45940IsOccupied() throws Exception {
    try (var blocker = new ServerSocket()) {
      try {
        blocker.bind(new InetSocketAddress(45940));
      } catch (BindException occupied) {
        // Another process already occupies the port.
      }

      final var fixture = new AbstractGremlinServerIntegrationTest() {};
      try {
        fixture.setUp();
        final Cluster cluster = TestClientFactory.open();
        try {
          assertEquals(2, cluster.connect().submit("1+1").one().getInt());
        } finally {
          cluster.close();
        }
      } finally {
        fixture.tearDown();
      }
    }
  }
}
