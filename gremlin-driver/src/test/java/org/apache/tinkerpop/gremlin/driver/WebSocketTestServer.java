/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.tinkerpop.gremlin.driver;

import io.netty.channel.ChannelInitializer;
import io.netty.channel.socket.SocketChannel;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import org.apache.tinkerpop.gremlin.socket.server.SimpleSocketServer;
import org.apache.tinkerpop.gremlin.socket.server.SocketServerSettings;

final class WebSocketTestServer {

  private WebSocketTestServer() {
  }

  static SocketServerSettings readSettings() throws IOException {
    final SocketServerSettings settings = SocketServerSettings.read(
        Path.of("..", "gremlin-socket-server", "conf", "test-ws-gremlin.yaml"));
    settings.SERIALIZER = "GraphSONV2";
    return settings;
  }

  static void startOnEphemeralPort(final SimpleSocketServer server,
      final SocketServerSettings settings, final ChannelInitializer<SocketChannel> initializer)
      throws InterruptedException {
    settings.PORT = 0;
    final var channel = server.start(initializer);
    settings.PORT = ((InetSocketAddress) channel.localAddress()).getPort();
  }

  static void stopAndWait(final SimpleSocketServer server) throws InterruptedException {
    // Request shutdown of both groups before waiting for either one.
    server.stop();
    InterruptedException interrupted = null;
    while (true) {
      try {
        server.stopSync();
        break;
      } catch (InterruptedException e) {
        interrupted = e;
      }
    }
    if (interrupted != null) {
      throw interrupted;
    }
  }
}
