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
package org.apache.tinkerpop.gremlin.server;

import org.apache.tinkerpop.gremlin.driver.Cluster;
import org.apache.tinkerpop.gremlin.driver.simple.WebSocketClient;
import org.apache.tinkerpop.gremlin.server.util.ServerGremlinExecutor;

import java.net.URI;
import java.util.concurrent.CompletableFuture;

/**
 * @author Stephen Mallette (http://stephen.genoprime.com)
 */
public final class TestClientFactory {

    public static final String RESOURCE_PATH = "conf/remote-objects.yaml";

    // One fixture owns the endpoint in each test JVM. Reconnect tests use it while the server is down.
    private static volatile int port;

    public static CompletableFuture<ServerGremlinExecutor> startServer(final GremlinServer server) throws Exception {
        return server.start().thenApply(executor -> {
            port = server.getPort();
            return executor;
        });
    }

    public static int getPort() {
        final int boundPort = port;
        if (boundPort == 0) {
            throw new IllegalStateException("Start the Gremlin test server before creating a client");
        }
        return boundPort;
    }

    public static Cluster.Builder build() {
        return build("localhost");
    }

    public static Cluster.Builder build(final String address) {
        return Cluster.build(address).port(getPort());
    }

    public static Cluster open() {
        return build().create();
    }

    public static WebSocketClient createWebSocketClient() {
        return new WebSocketClient(URI.create("ws://localhost:" + getPort() + "/gremlin"));
    }

    public static WebSocketClient createSSLWebSocketClient() {
        return new WebSocketClient(URI.create("wss://localhost:" + getPort() + "/gremlin"));
    }

    public static String createURLString() {
        return createURLString("");
    }

    public static String createURLString(final String suffix) {
        return "http://localhost:" + getPort() + suffix;
    }
}
