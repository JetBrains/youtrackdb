package org.apache.tinkerpop.gremlin.console.jsr223;

import static org.junit.Assert.assertEquals;

import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.Iterator;
import java.util.List;
import org.apache.groovy.groovysh.Groovysh;
import org.junit.Test;

public class GremlinConsoleEphemeralPortTest {

  @Test
  public void shouldSubmitRemoteExpressionWhilePort45940IsOccupied() throws Exception {
    try (var blocker = new ServerSocket()) {
      try {
        blocker.bind(new InetSocketAddress(45940));
      } catch (BindException occupied) {
        // Another process already occupies the port.
      }

      final var fixture = new AbstractGremlinServerIntegrationTest() {};
      try {
        fixture.setUp();
        try (var acceptor = new DriverRemoteAcceptor(
            new MockGroovyGremlinShellEnvironment(new Groovysh()))) {
          acceptor.connect(List.of(fixture.remoteYaml()));
          assertEquals("2", ((Iterator<?>) acceptor.submit(List.of("1+1"))).next());
        }
      } finally {
        fixture.tearDown();
      }
    }
  }
}
