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

import org.apache.commons.configuration2.BaseConfiguration;
import org.apache.commons.configuration2.Configuration;
import org.apache.tinkerpop.gremlin.util.ser.GraphSONMessageSerializerV2;
import org.apache.tinkerpop.gremlin.util.ser.GraphSONMessageSerializerV3;
import org.apache.tinkerpop.shaded.jackson.core.StreamReadConstraints;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;
import org.yaml.snakeyaml.parser.ParserException;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;

public class ClusterConfigTest {

    @Rule
    public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void shouldCloseConfigurationStreamAfterSuccessfulBuild() throws IOException {
        assertConfigurationStreamClosed("hosts: [localhost]", null);
    }

    @Test
    public void shouldCloseConfigurationStreamAndPropagateMalformedYamlError() throws IOException {
        assertConfigurationStreamClosed("hosts: [localhost", ParserException.class);
    }

    @Test
    public void shouldThrowFileNotFoundExceptionForMissingConfiguration() {
        final File file = new File(temporaryFolder.getRoot(), "missing.yaml");
        assertThrows(FileNotFoundException.class, () -> Cluster.build(file));
    }

    @Test
    public void shouldReportConfigurationStreamCloseFailure() throws IOException {
        final File file = temporaryFolder.newFile("cluster.yaml");
        final Settings configuration = new Settings();
        configuration.hosts = Arrays.asList("localhost");
        final IOException closeFailure = new IOException("close failed");
        try (final MockedStatic<Settings> settings = mockStatic(Settings.class)) {
            settings.when(() -> Settings.read(any(InputStream.class))).thenReturn(configuration);
            try (final MockedConstruction<FileInputStream> streams = mockConstruction(FileInputStream.class,
                    (stream, context) -> doThrow(closeFailure).when(stream).close())) {
                final UncheckedIOException error = assertThrows(UncheckedIOException.class, () -> Cluster.build(file));
                assertSame(closeFailure, error.getCause());
            }
        }
    }

    private void assertConfigurationStreamClosed(final String yaml,
                                                 final Class<? extends Throwable> parseError) throws IOException {
        final File file = temporaryFolder.newFile("cluster.yaml");
        Files.writeString(file.toPath(), yaml);
        final AtomicReference<InputStream> capturedStream = new AtomicReference<>();
        try (final MockedStatic<Settings> settings = mockStatic(Settings.class)) {
            settings.when(() -> Settings.read(any(InputStream.class))).thenAnswer(invocation -> {
                capturedStream.set(invocation.getArgument(0));
                return invocation.callRealMethod();
            });
            if (parseError == null) {
                assertNotNull(Cluster.build(file));
            } else {
                assertThrows(parseError, () -> Cluster.build(file));
            }
            assertNotNull("Settings.read must receive the configuration stream", capturedStream.get());
            assertThrows("Cluster.build must close the configuration stream", IOException.class,
                    capturedStream.get()::read);
        } finally {
            if (capturedStream.get() != null) {
                capturedStream.get().close();
            }
        }
    }

    @Test
    public void shouldPropagateSerializerConstraintsForGraphSON3() {
        final Configuration config = new BaseConfiguration();
        config.setProperty("serializer.config.maxNumberLength", 999);
        config.setProperty("serializer.config.maxStringLength", 123456);
        config.setProperty("serializer.config.maxNestingDepth", 55);
        config.setProperty("hosts", Arrays.asList("localhost"));

        config.setProperty("serializer.className", GraphSONMessageSerializerV3.class.getCanonicalName());
        final Cluster cluster = Cluster.open(config);
        assertTrue(cluster.getSerializer() instanceof GraphSONMessageSerializerV3);
        final GraphSONMessageSerializerV3 serV3 = (GraphSONMessageSerializerV3) cluster.getSerializer();
        final StreamReadConstraints constraints = serV3.getMapper().getFactory().streamReadConstraints();

        assertEquals(999, constraints.getMaxNumberLength());
        assertEquals(123456, constraints.getMaxStringLength());
        assertEquals(55, constraints.getMaxNestingDepth());
    }

    @Test
    public void shouldPropagateSerializerConstraintsForGraphSON2() {
        final Configuration config = new BaseConfiguration();
        config.setProperty("serializer.config.maxNumberLength", 999);
        config.setProperty("serializer.config.maxStringLength", 123456);
        config.setProperty("serializer.config.maxNestingDepth", 55);
        config.setProperty("hosts", Arrays.asList("localhost"));

        config.setProperty("serializer.className", GraphSONMessageSerializerV2.class.getCanonicalName());
        final Cluster cluster = Cluster.open(config);
        assertTrue(cluster.getSerializer() instanceof GraphSONMessageSerializerV2);
        final GraphSONMessageSerializerV2 serV2 = (GraphSONMessageSerializerV2) cluster.getSerializer();
        final StreamReadConstraints constraints = serV2.getMapper().getFactory().streamReadConstraints();

        assertEquals(999, constraints.getMaxNumberLength());
        assertEquals(123456, constraints.getMaxStringLength());
        assertEquals(55, constraints.getMaxNestingDepth());
    }
}
