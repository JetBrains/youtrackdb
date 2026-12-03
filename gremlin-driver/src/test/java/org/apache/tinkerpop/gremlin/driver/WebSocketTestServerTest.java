package org.apache.tinkerpop.gremlin.driver;

import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.socket.SocketChannel;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.apache.tinkerpop.gremlin.socket.server.SimpleSocketServer;
import org.apache.tinkerpop.gremlin.socket.server.TestWSGremlinInitializer;
import org.apache.tinkerpop.gremlin.util.ser.Serializers;
import org.junit.Test;

public class WebSocketTestServerTest {

  @Test
  public void shouldServeRequestsWhilePort45943IsOccupied() throws Exception {
    try (var blocker = new ServerSocket()) {
      try {
        blocker.bind(new InetSocketAddress(45943));
      } catch (BindException occupied) {
        // Another process already holds the port.
      }

      final var settings = WebSocketTestServer.readSettings();
      final var server = new SimpleSocketServer(settings);
      try {
        WebSocketTestServer.startOnEphemeralPort(server, settings,
            new TestWSGremlinInitializer(settings));
        assertNotEquals(45943, settings.PORT);

        final var cluster = Cluster.build("localhost").port(settings.PORT)
            .serializer(Serializers.GRAPHSON_V2).create();
        try {
          assertNotNull(cluster.connect().submit("1").one().getVertex());
        } finally {
          cluster.close();
        }
      } finally {
        WebSocketTestServer.stopAndWait(server);
      }
    }
  }

  @Test
  public void shouldCloseAcceptedChannelBeforePropagatingInterruptedShutdown() throws Exception {
    final var settings = WebSocketTestServer.readSettings();
    final var server = new SimpleSocketServer(settings);
    final var accepted = new CompletableFuture<Channel>();
    try {
      WebSocketTestServer.startOnEphemeralPort(server, settings, new ChannelInitializer<>() {
        @Override
        protected void initChannel(final SocketChannel channel) {
          accepted.complete(channel);
        }
      });
      try (var client = new Socket("localhost", settings.PORT)) {
        final var channel = accepted.get(5, TimeUnit.SECONDS);
        Thread.currentThread().interrupt();
        assertThrows(InterruptedException.class, () -> WebSocketTestServer.stopAndWait(server));
        assertTrue("Shutdown must close the accepted channel before returning",
            channel.closeFuture().isDone());
      }
    } finally {
      Thread.interrupted();
      WebSocketTestServer.stopAndWait(server);
    }
  }
}
