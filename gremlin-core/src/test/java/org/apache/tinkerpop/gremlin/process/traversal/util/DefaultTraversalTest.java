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

package org.apache.tinkerpop.gremlin.process.traversal.util;

import org.apache.tinkerpop.gremlin.process.computer.traversal.step.map.TraversalVertexProgramStep;
import org.apache.tinkerpop.gremlin.process.traversal.Merge;
import org.apache.tinkerpop.gremlin.process.traversal.Operator;
import org.apache.tinkerpop.gremlin.process.traversal.P;
import org.apache.tinkerpop.gremlin.process.traversal.Step;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.TraversalSideEffects;
import org.apache.tinkerpop.gremlin.process.traversal.TraversalStrategies;
import org.apache.tinkerpop.gremlin.process.traversal.TraversalStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.Traverser;
import org.apache.tinkerpop.gremlin.process.traversal.lambda.GValueConstantTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.lambda.IdentityTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.step.GValue;
import org.apache.tinkerpop.gremlin.process.traversal.step.GValueHolder;
import org.apache.tinkerpop.gremlin.process.traversal.step.branch.OptionalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.branch.UnionStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.AndStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.ConnectiveStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.DiscardStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.WhereTraversalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.AbstractAddEdgeStepPlaceholder;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.AbstractAddElementStepPlaceholder;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.AddElementStepContract;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.AddEdgeStartStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.AddEdgeStartStepPlaceholder;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.AddEdgeStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.AddEdgeStepContract;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.AddEdgeStepPlaceholder;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.AddVertexStartStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.AddVertexStartStepPlaceholder;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.AddVertexStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.AddVertexStepContract;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.AddVertexStepPlaceholder;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.CoalesceStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.ConcatStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.MatchStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.MergeEdgeStepPlaceholder;
import org.apache.tinkerpop.gremlin.process.traversal.step.sideEffect.AddPropertyStepPlaceholder;
import org.apache.tinkerpop.gremlin.process.traversal.step.sideEffect.InjectStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.util.EmptyStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.util.Parameters;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.DefaultGraphTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversalSource;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__;
import org.apache.tinkerpop.gremlin.process.traversal.step.TraversalParent;
import org.apache.tinkerpop.gremlin.process.traversal.util.DefaultTraversal.ChildAdmission;
import org.apache.tinkerpop.gremlin.process.traversal.util.DefaultTraversal.PartialAccess;
import org.apache.tinkerpop.gremlin.structure.Graph;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.structure.util.empty.EmptyGraph;
import org.apache.tinkerpop.gremlin.util.Serializer;
import org.apache.tinkerpop.gremlin.util.function.ConstantSupplier;
import org.apache.tinkerpop.gremlin.util.function.HashSetSupplier;
import org.hamcrest.CoreMatchers;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.ConcurrentModificationException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.zip.GZIPInputStream;

import static org.apache.tinkerpop.gremlin.process.traversal.AnonymousTraversalSource.traversal;
import static org.hamcrest.number.OrderingComparison.greaterThan;
import static org.hamcrest.number.OrderingComparison.lessThan;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.core.Is.is;
import static org.junit.Assert.assertTrue;

/**
 * @author Marko A. Rodriguez (http://markorodriguez.com)
 */
public class DefaultTraversalTest {

    @Test
    public void ordinarySubclassCanDeclareProviderNamesAndStillUseTerminals() {
        final ConsumerTraversal root = new ConsumerTraversal();
        root.addStep(new InjectStep<>(root, "ordinary"));
        assertEquals(List.of("ordinary"), root.toList());
        assertTrue(root.isClosed());
    }

    private static final class ConsumerTraversal extends DefaultTraversal<String, String> {
        public void enablePartialPreparation() {
            throw new AssertionError("Consumer method is not a provider hook");
        }

        public <T> T installPartial(final Supplier<T> install, final T result) {
            return install.get();
        }

        public <T> T installPartial(final Supplier<T> install, final T result, final PartialFinalizer finalizer) {
            return result;
        }
    }

    @Test
    public void readsFreshEmptyTraversalFromAcceptedBase() throws Exception {
        // Gzip of Serializer.serializeObject(new DefaultTraversal<>()) at d9c238eb.
        final byte[] fixture = Base64.getMimeDecoder().decode("""
                    H4sIAAAAAAAAA61V3WsUVxQ/2WwS48dmk5TUFiLUqrRSdihWpMSPuCa2C5Mq3argg3gzc3dyzc3M9d47ZlfBtg/10QchtVKk
                    /0ApfakthSJFsMU+WQRF7IP4ah8EwQel9NyZnZ0xrsiIAzPsnrm/3/n8nfn+X+hTEqYC6VWIIM4crWjmz1MpAlHxJF3gzK8I
                    GThUqYqW5ASVivBKqBmvTNEGCbn+LLHePfrwcuOtbx8XYM1h6Hd4oKiLP3jgzFPXhhWzLU2dwKUaPrTRnxX7szr+rLY/q+3P
                    6vizqm3ohA2rG8wnfNp365oKDVvzUhkY0qzxDhIe0hniE49KDTvz8nyUxRtCTlRSC0M4mZewg92w211gPlL2CyKprzVM5+VS
                    mKTVacz+iMbUTtLjIUMU/lUahuxj5ASxTDOtOjUHVinm0ulGgzrmfW63HY/1lMa4NeHsDxTTLPA1VPPSxgFmOJCzz3BijOVM
                    DjZTJomVCqGaeozi+6mXz6HDgpzDob8QuKzByCynJhR1HE7DYFMAoHy25ZRPMs7vlC7tuHbj4rkCFGwYUUEoHVrzMfzQMWnG
                    Pmwom1yfsTcFeh412cdy3C0laZkSNL/8e/zCH+RiL/TUoKjYSWrCBFgsmmczQpeyBgnVnAmYgGKv0wtCt0xBtlx48nlp18Ch
                    AjKayLbnpHxKTz/e+69xszY+FhWmFEv1U+wFlqD19NzOEKPmIcF8n7oHiYwaFKXYH4UxnBboY6Lm8HjfwO3fr4wdvd4Lhb2w
                    kgfE3UscHcgaDOo5SdVcwN2m2DUJ0bW4Ah/lpE7L2FA0v059tfT1Lz9/0GvSXlxtDidQA7BzVkEnSyBT3c5icB7f+LN16tqD
                    qMQmxRGT4b5Xsbszgh3+bom9aZ/fXoABG4rztBVX04bBYPYYHsASGsNrKDRJ3dChMrWUFXHmaz6KlPCoaRrGM81qhH40wFY9
                    FIKzaG8OG8gMlR7dJygqLsDd+XY3TBX3vmwlhxJkHXl0ilzfDXlgGXCVartPAm/Gcl67vH/GONZtEp73QgjxfJCEyZdpVXbx
                    rb90/sw3Vx/+VoBiDXqaeLfwPokf1/hTUXM1jMQl4MT3cGlK5nsTsf6TS+PO6rIDPnklc9RZmqNLPxRP3Sl5BeixYVQ/eyDV
                    6Oupqmzj2G1r6xa/eXjpn83rzLx37Y+ETSl0T8A5jffjhgOZbW1W4pOhje//dP9sOQqmyNESr1AJ772YILW/UYUv/jryaF1E
                    0+NoGMuMW3psIlbnu9Hjf/By+kRiCQAA
                    """);
        try (final GZIPInputStream stream = new GZIPInputStream(new ByteArrayInputStream(fixture))) {
            final var root = (DefaultTraversal<?, ?>) Serializer.deserializeObject(stream.readAllBytes());
            assertFalse(root.isLocked());
            assertTrue(root.getSteps().isEmpty());
            assertFalse(root.hasNext());
        }
    }

    @Test
    public void partialResetRejectsCommonPreparationBeforeStrategiesAndLeavesNativeRootIdle() {
        final DefaultTraversal<?, ?> root = new DefaultTraversal<>();
        PartialAccess.enablePartialPreparation(root);
        final AtomicInteger preparations = new AtomicInteger();
        setPreparation(root, preparations::incrementAndGet);
        final InjectStep<String> source = spy(new InjectStep<>(root, "value"));
        doAnswer(call -> {
            rejectOnBothThreads(root::hasNext);
            return call.callRealMethod();
        }).when(source).reset();
        root.addStep(source);

        root.reset();
        assertFalse(root.isLocked());
        assertEquals(0, preparations.get());
        assertEquals("value", root.next());
        assertEquals(1, preparations.get());
    }

    @Test
    public void partialPreparationRejectsResetBeforeCallbacksAndPreservesVirtualReset() {
        final AtomicInteger dispatches = new AtomicInteger();
        final AtomicInteger resets = new AtomicInteger();
        final DefaultTraversal<?, ?> root = new DefaultTraversal<>() {
            @Override
            public void reset() {
                dispatches.incrementAndGet();
                super.reset();
            }
        };
        PartialAccess.enablePartialPreparation(root);
        final InjectStep<String> source = spy(new InjectStep<>(root, "value"));
        doAnswer(call -> {
            resets.incrementAndGet();
            return call.callRealMethod();
        }).when(source).reset();
        root.addStep(source);
        setPreparation(root, () -> rejectOnBothThreads(root::reset));

        assertEquals("value", root.next());
        assertEquals(2, dispatches.get());
        assertEquals(0, resets.get());
        root.reset();
        assertEquals(3, dispatches.get());
        // This single step is reset both as a member of steps and as finalEndStep.
        assertEquals(2, resets.get());
    }

    @Test
    public void partialEligibilityDoesNotBindAnUninstalledCloneOrAChild() {
        final DefaultTraversal<?, ?> child = (DefaultTraversal<?, ?>) __.<String>identity().asAdmin();
        final DefaultTraversal<?, ?> root = (DefaultTraversal<?, ?>) __.inject("value").optional(child).asAdmin();
        PartialAccess.enablePartialPreparation(root);
        final DefaultTraversal<?, ?> clone = root.clone();
        assertThrows(IllegalStateException.class, () -> PartialAccess.installPartial(clone, () -> true, true));
        assertFalse(child.isRoot());
        assertThrows(IllegalStateException.class, () -> PartialAccess.enablePartialPreparation(child));
    }

    @Test
    public void directTerminalsPrepareOnceAndIterateOnlyDiscardsBeforeLock() {
        for (final boolean iterate : List.of(false, true)) {
            for (final boolean locked : List.of(false, true)) {
                final DefaultTraversal<String, String> root = partialRoot();
                final AtomicInteger preparations = new AtomicInteger();
                setPreparation(root, () -> {
                    preparations.incrementAndGet();
                    assertEquals(iterate && !locked, root.getEndStep() instanceof DiscardStep);
                    assertThrows(IllegalStateException.class, root::iterate);
                    assertFalse(root.isClosed());
                });
                if (locked) {
                    root.applyStrategies();
                }
                if (iterate) {
                    assertSame(root, root.iterate());
                } else {
                    assertEquals(List.of("first", "second"), root.toList());
                }
                assertEquals(iterate && !locked ? 2 : 1, root.getSteps().size());
                assertEquals(1, preparations.get());
                assertTrue(root.isClosed());
                root.reset();
                assertFalse(root.isClosed());
            }
        }
    }

    @Test
    public void consumerTerminalsDrainInOrderBeforeAndAfterLocking() {
        for (final boolean typed : List.of(false, true)) {
            for (final boolean locked : List.of(false, true)) {
                final DefaultTraversal<String, String> root = partialRoot();
                final List<String> events = new ArrayList<>();
                setPreparation(root, () -> events.add("prepared"));
                if (locked) {
                    root.applyStrategies();
                }
                if (typed) {
                    root.forEachRemaining(String.class, events::add);
                } else {
                    root.forEachRemaining(events::add);
                }
                assertEquals(List.of("prepared", "first", "second"), events);
                assertTrue(root.isClosed());
            }
        }
    }

    @Test
    public void consumerTerminalReleasesAdmissionWhenNextOverrideReturnsWithoutPreparing() {
        final DefaultTraversal<String, String> root = new DefaultTraversal<>() {
            private boolean first = true;

            @Override
            public String next() {
                if (!first) {
                    throw new NoSuchElementException();
                }
                first = false;
                assertThrows(IllegalStateException.class, this::reset);
                return "override";
            }
        };
        PartialAccess.enablePartialPreparation(root);
        final List<String> values = new ArrayList<>();
        root.forEachRemaining(value -> {
            assertFalse(root.isLocked());
            root.reset();
            values.add(value);
        });
        assertEquals(List.of("override"), values);
        assertTrue(root.isClosed());
    }

    @Test
    public void installedCopiesDispatchThroughTheirOwnBoundaryAndCannotReset() {
        final DefaultTraversal<String, String> root = partialRoot();
        final var finalizer = mock(DefaultTraversal.PartialFinalizer.class);
        when(finalizer.pullStep(any())).thenAnswer(call -> new BoundaryPull(call.getArgument(0)));
        assertTrue(PartialAccess.installPartial(root, () -> true, true, finalizer));
        final var unlockedCopy = root.clone();
        assertFalse(unlockedCopy.isLocked());
        verify(finalizer).verifyCopy(same(unlockedCopy), same(root.getStartStep()),
                same(unlockedCopy.getStartStep()));
        assertNotSame(root.getStartStep(), unlockedCopy.getStartStep());
        assertEquals("scalar:first", unlockedCopy.next());
        verify(finalizer).attach(same(unlockedCopy), same(unlockedCopy.getStartStep()));
        assertEquals("scalar:first", root.next());
        verify(finalizer).attach(same(root), same(root.getStartStep()));
        final var lockedCopy = root.clone();
        assertTrue(lockedCopy.isLocked());
        verify(finalizer).verifyCopy(same(lockedCopy), same(root.getStartStep()),
                same(lockedCopy.getStartStep()));
        lockedCopy.lock();
        assertEquals("scalar:first", lockedCopy.next());
        for (final var traversal : List.of(root, unlockedCopy, lockedCopy)) {
            assertThrows(IllegalStateException.class, traversal::reset);
            assertEquals("second", traversal.nextTraverser().get());
            assertFalse(traversal.hasNext());
        }
    }

    @Test
    public void failedStrategyInstallAbortsOnceAndRefusesOriginalAndCopy() {
        for (final RuntimeException failure : List.of(new IllegalArgumentException("attach"),
                new NoSuchElementException("attach"))) {
            final DefaultTraversal<String, String> root = partialRoot();
            final var finalizer = mock(DefaultTraversal.PartialFinalizer.class);
            final var disposal = new IllegalStateException("abort");
            final var boundary = root.getStartStep();
            doThrow(failure).when(finalizer).attach(root, boundary);
            doThrow(disposal).when(finalizer).abort(boundary);
            setPreparation(root, () -> assertTrue(PartialAccess.installPartial(root, () -> true, true, finalizer)));
            final var values = new ArrayList<String>();
            final var reported = assertThrows(RuntimeException.class, () -> root.fill(values));
            assertSame(failure, reported instanceof IllegalStateException ? reported.getCause() : reported);
            assertEquals(List.of(disposal), Arrays.asList(reported.getSuppressed()));
            assertTrue(values.isEmpty());
            assertFalse(root.isLocked());
            for (final var traversal : List.of(root, root.clone())) {
                assertSame(failure,
                        assertThrows(IllegalStateException.class, traversal::applyStrategies).getCause());
                assertSame(failure, assertThrows(IllegalStateException.class, traversal::reset).getCause());
            }
            verify(finalizer).attach(root, boundary);
            verify(finalizer).abort(boundary);
        }
    }

    @Test
    public void preparationRefusesToLockAfterStrategyCatchesInstallationFailure() {
        final var root = partialRoot();
        final var failure = new IllegalArgumentException("splice");
        setPreparation(root, () -> assertSame(failure, assertThrows(IllegalArgumentException.class,
                () -> PartialAccess.installPartial(root, () -> {
                    throw failure;
                }, true))));
        assertSame(failure, assertThrows(IllegalStateException.class, root::hasNext).getCause());
        assertFalse(root.isLocked());
    }

    @Test
    public void lateParameterRefusalPreservesParentCacheAndEarlierExactBinding() {
        final var receiver = new AddVertexStep<>(new DefaultTraversal<>(), (String) null);
        final Parameters parameters = receiver.getParameters();
        parameters.set(receiver, "prior", 1);
        final var earlier = (DefaultTraversal<?, ?>) __.select("earlyScope").asAdmin();
        final var later = (DefaultTraversal<?, ?>) __.select("lateScope").asAdmin();
        PartialAccess.enableAdoptablePreparation(earlier);
        PartialAccess.enableAdoptablePreparation(later);
        final var active = PartialAccess.beginTerminalPreparation(later);
        try {
            final var refusal = assertThrows(IllegalStateException.class,
                    () -> parameters.set(receiver, earlier, 2, "late", later));
            assertEquals("Cannot adopt a busy partial traversal", refusal.getMessage());
            assertEquals(Map.of("prior", List.of(1)), parameters.getRaw());
            assertTrue(parameters.getTraversals().isEmpty());
            assertTrue(parameters.getReferencedLabels().isEmpty());
            assertTrue(earlier.isRoot());
            final var earlierToken = PartialAccess.beginTerminalPreparation(earlier);
            assertTrue(earlierToken != null);
            earlierToken.release();

            assertThrows(IllegalStateException.class, () -> parameters.set(null, "late", later));
            assertFalse(parameters.contains("late"));
        } finally {
            active.release();
        }

        parameters.set(receiver, earlier, 2, "duplicate", earlier);
        assertSame(receiver, earlier.getParent());
        assertSame(earlier, parameters.getTraversals().get(0));
        assertSame(earlier, parameters.getTraversals().get(1));
        assertEquals(Set.of("earlyScope"), parameters.getReferencedLabels());
        assertNull(PartialAccess.beginTerminalPreparation(earlier));

        parameters.set(null, "detached", later);
        assertSame(later, parameters.get("detached", null).getFirst());
        assertTrue(later.isRoot());
        assertNull(PartialAccess.beginTerminalPreparation(later));
    }

    @Test
    public void forwardedParametersCheckAllExactOperandsBeforeAnyPublication() {
        final var receiver = new AddVertexStep<>(new DefaultTraversal<>(), (String) null);
        for (final TraversalParent parent : Arrays.asList(receiver, null)) {
            final var parameters = new Parameters();
            final var earlier = (DefaultTraversal<?, ?>) __.select("earlyScope").asAdmin();
            final var later = (DefaultTraversal<?, ?>) __.select("lateScope").asAdmin();
            PartialAccess.enableAdoptablePreparation(earlier);
            PartialAccess.enableAdoptablePreparation(later);
            for (final boolean reserveEarlier : List.of(false, true)) {
                final Object[] pairs = reserveEarlier
                        ? new Object[]{"prior", 2, earlier, "value", "late", later}
                        : new Object[]{"prior", 2, "late", later};
                try (final var admission = reserveEarlier ? ChildAdmission.reserve(earlier) : ChildAdmission.reserve()) {
                    assertThrows(IllegalStateException.class, () -> parameters.setReserved(parent, admission, pairs));
                }
                assertTrue(parameters.isEmpty());
                assertTrue(parameters.getTraversals().isEmpty());
                assertTrue(parameters.getReferencedLabels().isEmpty());
                for (final var child : List.of(earlier, later)) {
                    assertTrue(child.isRoot());
                    final var preserved = PartialAccess.beginTerminalPreparation(child);
                    assertNotNull(preserved);
                    preserved.release();
                }
            }
            try (final var admission = ChildAdmission.reserve(earlier, later)) {
                parameters.setReserved(parent, admission, "prior", 2, earlier, "value", "late", later);
            }
            assertSame(earlier, parameters.getRaw("prior", "late").keySet().iterator().next());
            assertSame(later, parameters.get("late", null).getFirst());
            assertEquals(Set.of("earlyScope", "lateScope"), parameters.getReferencedLabels());
            for (final var child : List.of(earlier, later)) {
                assertSame(parent == null ? EmptyStep.instance() : parent, child.getParent());
                assertNull(PartialAccess.beginTerminalPreparation(child));
            }
        }
    }

    @Test
    public void forwardedParametersPublishTheSnapshotEvenIfIntegrationChangesTheCallerArray() {
        final var receiver = spy(new AddVertexStep<>(new DefaultTraversal<>(), (String) null));
        final var parameters = new Parameters();
        final var earlier = (DefaultTraversal<?, ?>) __.identity().asAdmin();
        final var later = (DefaultTraversal<?, ?>) __.inject("original").asAdmin();
        final var replacement = __.inject("replacement").asAdmin();
        final Object[] pairs = {"early", earlier, "late", later};
        doAnswer(call -> {
            pairs[3] = replacement;
            return call.callRealMethod();
        }).when(receiver).integrateChild(same(earlier));
        try (final var admission = ChildAdmission.reserve()) {
            parameters.setReserved(receiver, admission, pairs);
        }
        assertSame(replacement, pairs[3]);
        assertSame(later, parameters.get("late", null).getFirst());
    }

    @Test
    public void rejectedVertexLabelReplacementKeepsDefaultAndUserLabelFlag() {
        final var host = new DefaultTraversal<>();
        final var vertex = new AddVertexStep<>(host, (String) null);
        final var start = new AddVertexStartStep(host, (String) null);
        final var label = (DefaultTraversal<?, ?>) __.inject("person").asAdmin();
        PartialAccess.enableAdoptablePreparation(label);
        final var active = PartialAccess.beginTerminalPreparation(label);
        try {
            for (final AddVertexStepContract<?> receiver : List.of(vertex, start)) {
                assertThrows(IllegalStateException.class, () -> receiver.addProperty(T.label, label));
                assertEquals(Vertex.DEFAULT_LABEL, receiver.getLabel());
                assertFalse(receiver.hasUserProvidedLabel());
                assertTrue(receiver.getLocalChildren().isEmpty());
            }
            assertTrue(label.isRoot());
        } finally {
            active.release();
        }

        vertex.addProperty(T.label, label);
        assertTrue(vertex.hasUserProvidedLabel());
        assertSame(label, vertex.getLabel());
        assertSame(label, vertex.getLocalChildren().getFirst());
        assertSame(vertex, label.getParent());
        start.addProperty(T.label, "person");
        assertEquals("person", start.getLabel());
    }

    @Test
    public void liveParameterViewsRefuseLateWritesAndStillPublishOrdinaryValues() {
        final Parameters parameters = new Parameters();
        parameters.set(null, "k", 1, "k", 2);
        final List<Object> values = parameters.get("k", null);
        final List<Object> raw = parameters.getRaw().get("k");
        final var child = (DefaultTraversal<?, ?>) __.identity().asAdmin();
        final var busy = (DefaultTraversal<?, ?>) __.identity().asAdmin();
        PartialAccess.enableAdoptablePreparation(child);
        PartialAccess.enableAdoptablePreparation(busy);
        final var active = PartialAccess.beginTerminalPreparation(busy);
        try {
            assertThrows(IllegalStateException.class, () -> raw.addAll(Arrays.asList(child, busy)));
            assertThrows(IllegalStateException.class, () -> raw.subList(0, 1).set(0, busy));
            assertThrows(IllegalStateException.class, () -> values.listIterator().add(busy));
            assertThrows(IllegalStateException.class, () -> parameters.rename("k", busy));
            assertEquals(List.of(1, 2), values);
            assertSame(values.getFirst(), raw.getFirst());

            final List<Traversal.Admin<Object, Object>> cached = parameters.getTraversals();
            assertThrows(IllegalStateException.class, () -> cached.add((Traversal.Admin) busy));
            assertTrue(cached.isEmpty());
            final var before = PartialAccess.beginTerminalPreparation(child);
            assertTrue(before != null);
            before.release();
        } finally {
            active.release();
        }

        raw.subList(1, 2).set(0, child);
        assertSame(child, values.getLast());
        assertNull(PartialAccess.beginTerminalPreparation(child));
        parameters.getTraversals().add((Traversal.Admin) busy);
        assertSame(busy, parameters.getTraversals().getFirst());
        assertNull(PartialAccess.beginTerminalPreparation(busy));
        values.reversed().addFirst(3);
        assertEquals(List.of(1, child, 3), raw);
    }

    @Test
    public void parameterReplaceAllKeepsBackingOrderAndCommittedPrefixAcrossViews() {
        for (int shape = 0; shape < 4; shape++) {
            final var parameters = new Parameters();
            parameters.set(null, "k", 1, "k", 2, "k", 3, "k", 4, "k", 5);
            final var alias = parameters.getRaw().get("k");
            final var values = parameters.get("k", null);
            final var view = switch (shape) {
                case 0 -> values;
                case 1 -> values.reversed();
                case 2 -> values.subList(0, 3).reversed();
                default -> values.reversed().subList(1, 5).reversed().subList(0, 3).reversed();
            };
            final var first = (DefaultTraversal<?, ?>) __.inject("first").asAdmin();
            final var busy = (DefaultTraversal<?, ?>) __.inject("busy").asAdmin();
            PartialAccess.enableAdoptablePreparation(first);
            PartialAccess.enableAdoptablePreparation(busy);
            final var parent = busy.getParent();
            final var calls = new ArrayList<>();
            try (final var active = ChildAdmission.reserve(busy)) {
                assertEquals("Cannot adopt a busy partial traversal",
                        assertThrows(IllegalStateException.class, () -> view.replaceAll(value -> {
                            calls.add(value);
                            if (value.equals(1)) {
                                return first;
                            }
                            assertEquals(2, value);
                            assertSame(first, alias.getFirst());
                            assertNull(PartialAccess.beginTerminalPreparation(first));
                            return busy;
                        })).getMessage());
                assertEquals(List.of(1, 2), calls);
                assertSame(first, alias.getFirst());
                assertEquals(List.of(2, 3, 4, 5), alias.subList(1, 5));
                assertSame(parent, busy.getParent());
                active.checkOperand(busy);
                assertThrows(IllegalStateException.class, () -> ChildAdmission.reserve(busy));
            }
            final var retry = PartialAccess.beginTerminalPreparation(busy);
            assertNotNull(retry);
            retry.release();
            view.replaceAll(value -> value.equals(2) ? busy : value);
            assertSame(busy, alias.get(1));
            assertSame(parent, busy.getParent());
            assertNull(PartialAccess.beginTerminalPreparation(busy));
        }
    }

    @Test
    public void parameterReplaceAllRetiresTheStoredResultEvenWhenNestedReplacementInvalidatesBulkCall() {
        final var parameters = new Parameters();
        parameters.set(null, "k", 1);
        final var alias = parameters.getRaw().get("k");
        final var values = parameters.get("k", null);
        final var child = (DefaultTraversal<?, ?>) __.identity().asAdmin();
        PartialAccess.enableAdoptablePreparation(child);

        assertThrows(ConcurrentModificationException.class, () -> values.replaceAll(value -> {
            alias.replaceAll(current -> current);
            return child;
        }));

        assertSame(child, alias.getFirst());
        assertNull(PartialAccess.beginTerminalPreparation(child));
    }

    @Test
    public void parameterReplaceAllDoesNotRetireAnOperandIfTheCallbackThrowsBeforeItsStore() {
        final var parameters = new Parameters();
        final var child = (DefaultTraversal<?, ?>) __.identity().asAdmin();
        parameters.set(null, "k", child);
        PartialAccess.enableAdoptablePreparation(child);
        final var values = parameters.get("k", null);
        final var failure = new IllegalArgumentException("callback");
        assertSame(failure, assertThrows(IllegalArgumentException.class, () -> values.replaceAll(value -> {
            assertSame(child, value);
            throw failure;
        })));
        assertSame(child, values.getFirst());
        final var preserved = PartialAccess.beginTerminalPreparation(child);
        assertNotNull(preserved);
        preserved.release();
    }

    @Test
    public void parameterReplaceAllReportsCaughtBusyRefusalWithoutReplacingAnEarlierFailure() {
        final var parameters = new Parameters();
        parameters.set(null, "k", 1, "k", 2, "k", 3);
        final var values = parameters.get("k", null);
        for (final boolean resetting : List.of(false, true)) {
            for (final boolean earlierFailure : List.of(false, true)) {
                final var child = partialRoot();
                final var parent = new OptionalStep<>(new DefaultTraversal<>(), new DefaultTraversal<>());
                final var refusals = new ArrayList<IllegalStateException>();
                final Runnable attempt = () -> {
                    if (earlierFailure) {
                        refusals.add(assertThrows(IllegalStateException.class, () -> parent.integrateChild(child)));
                    }
                    refusals.add(assertThrows(IllegalStateException.class, () -> values.replaceAll(value -> {
                        if (value.equals(1)) {
                            return "stored";
                        }
                        assertEquals(2, value);
                        assertEquals("stored", values.getFirst());
                        return child;
                    })));
                };
                if (resetting) {
                    final var start = spy(new InjectStep<>(child, "start"));
                    doAnswer(call -> {
                        attempt.run();
                        return call.callRealMethod();
                    }).when(start).reset();
                    child.addStep(start);
                } else {
                    setPreparation(child, attempt);
                }

                final Runnable operation = resetting ? child::reset : child::applyStrategies;
                final var failed = assertThrows(IllegalStateException.class, operation::run);
                assertEquals(earlierFailure ? 2 : 1, refusals.size());
                assertSame(refusals.getFirst(), failed.getCause());
                assertEquals("Cannot adopt this partial traversal during preparation or reset. Use a fresh traversal.",
                        refusals.getLast().getMessage());
                assertEquals(List.of("stored", 2, 3), values);
                assertTrue(child.isRoot());
                assertSame(refusals.getFirst(), assertThrows(IllegalStateException.class, child::reset).getCause());
                values.set(0, 1);
            }
        }
    }

    @Test
    public void parameterIteratorsFailFastAfterRemovalThroughAnotherView() {
        final var parameters = new Parameters();
        parameters.set(null, "k", 1, "k", 2);
        final var iterator = parameters.get("k", null).iterator();
        assertEquals(1, iterator.next());
        parameters.getRaw().get("k").removeLast();
        assertThrows(ConcurrentModificationException.class, iterator::next);
    }

    @Test
    public void rangedReverseIteratorKeepsItsPositionAndBindingOnRefusedWrites() {
        final var parameters = new Parameters();
        parameters.set(null, "k", 0, "k", 1, "k", 2, "k", 3);
        final var values = parameters.get("k", null);
        final var cursor = values.subList(1, 3).reversed().listIterator(0);
        final var added = (DefaultTraversal<?, ?>) __.inject("added").asAdmin();
        final var replaced = (DefaultTraversal<?, ?>) __.inject("replaced").asAdmin();
        PartialAccess.enableAdoptablePreparation(added);
        PartialAccess.enableAdoptablePreparation(replaced);
        assertThrows(IllegalStateException.class, () -> cursor.set(replaced));
        try (final var active = ChildAdmission.reserve(added, replaced)) {
            assertEquals(2, cursor.next());
            assertEquals("Cannot adopt a busy partial traversal",
                    assertThrows(IllegalStateException.class, () -> cursor.add(added)).getMessage());
            assertEquals("Cannot adopt a busy partial traversal",
                    assertThrows(IllegalStateException.class, () -> cursor.set(replaced)).getMessage());
            assertEquals(1, cursor.nextIndex());
            assertEquals(List.of(0, 1, 2, 3), values);
        }
        cursor.set(replaced);
        cursor.add(added);
        assertSame(added, cursor.previous());
        assertSame(replaced, values.get(3));
        cursor.remove();
        assertEquals(List.of(0, 1, replaced, 3), values);
        assertNull(PartialAccess.beginTerminalPreparation(added));
        assertNull(PartialAccess.beginTerminalPreparation(replaced));
    }

    @Test
    public void parameterRenameClaimsOnlyTheExactKeyItInserts() {
        final var parameters = new Parameters();
        final var retained = (DefaultTraversal<?, ?>) __.identity().asAdmin();
        final var argument = (DefaultTraversal<?, ?>) __.identity().asAdmin();
        assertNotSame(retained, argument);
        assertEquals((Object) retained, argument);
        parameters.set(null, retained, "old value", "source", "new value");
        final var originalParent = argument.getParent();
        PartialAccess.enableAdoptablePreparation(argument);
        final var active = PartialAccess.beginTerminalPreparation(argument);
        try {
            parameters.rename("source", argument);
            assertSame(retained, parameters.getRaw().keySet().iterator().next());
            assertEquals(List.of("new value"), parameters.get(retained, null));
            assertFalse(parameters.contains("source"));
            assertSame(originalParent, argument.getParent());
        } finally {
            active.release();
        }

        final var retry = PartialAccess.beginTerminalPreparation(argument);
        assertNotNull(retry);
        try {
            // Removing the equal old key frees the slot, so this rename would insert the argument.
            assertThrows(IllegalStateException.class, () -> parameters.rename(retained, argument));
            assertSame(retained, parameters.getRaw().keySet().iterator().next());
            assertEquals(List.of("new value"), parameters.get(retained, null));
        } finally {
            retry.release();
        }
        parameters.rename(retained, argument);
        assertSame(argument, parameters.getRaw().keySet().iterator().next());
        assertEquals(List.of("new value"), parameters.get(argument, null));
        assertSame(originalParent, argument.getParent());
        assertNull(PartialAccess.beginTerminalPreparation(argument));

        parameters.rename("absent", retained);
        assertSame(argument, parameters.getRaw().keySet().iterator().next());
        assertTrue(parameters.contains(argument));
        assertNull(parameters.getRaw().get(argument));
    }

    @Test
    public void parameterViewClearDelegatesOnceWithoutIndexedRemovals() {
        final var bulkClears = new AtomicInteger();
        final var rangeClears = new AtomicInteger();
        final var indexedRemovals = new AtomicInteger();
        final var backing = new ArrayList<Object>(List.of(0, 1, 2, 3)) {
            @Override
            public void clear() {
                bulkClears.incrementAndGet();
                super.clear();
            }

            @Override
            protected void removeRange(final int fromIndex, final int toIndex) {
                rangeClears.incrementAndGet();
                super.removeRange(fromIndex, toIndex);
            }

            @Override
            public Object remove(final int index) {
                indexedRemovals.incrementAndGet();
                return super.remove(index);
            }
        };
        final var parameters = new Parameters() {
            {
                this.parameters.put("key", backing);
            }
        };
        final var view = parameters.get("key", null);
        final var alias = parameters.getRaw().get("key");
        view.subList(1, 3).clear();
        assertEquals(1, rangeClears.get());
        assertEquals(List.of(0, 3), alias);

        final var iterator = view.iterator();
        assertEquals(0, iterator.next());

        view.clear();

        assertEquals(0, indexedRemovals.get());
        assertEquals(1, bulkClears.get());
        assertTrue(alias.isEmpty());
        assertThrows(ConcurrentModificationException.class, iterator::next);
    }

    @Test
    public void busyMutationOperandsLeaveEarlierChildrenAndExistingOptionsUntouched() {
        final var host = new DefaultTraversal<>();
        final var earlier = (DefaultTraversal<?, ?>) __.inject("key").asAdmin();
        final var later = (DefaultTraversal<?, ?>) __.identity().asAdmin();
        final var vertex = new AddVertexStepPlaceholder<>(host, (String) null);
        final var property = new AddPropertyStepPlaceholder<>(host, null, "name", "old");
        final var merge = new MergeEdgeStepPlaceholder<>(host, false);
        final Traversal.Admin<?, Map<Object, Object>> prior =
                __.<Map<Object, Object>>constant(Map.of()).asAdmin();
        merge.setOnCreate(prior);
        PartialAccess.enableAdoptablePreparation(earlier);
        PartialAccess.enableAdoptablePreparation(later);
        final var active = PartialAccess.beginTerminalPreparation(later);
        try {
            assertThrows(IllegalStateException.class,
                    () -> new AddPropertyStepPlaceholder<>(host, null, earlier, later));
            assertThrows(IllegalStateException.class, () -> property.addProperty(earlier, later));
            assertThrows(IllegalStateException.class, () -> vertex.addProperty(earlier, later));
            assertThrows(IllegalStateException.class, () -> vertex.setLabel(later));
            assertThrows(IllegalStateException.class, () -> vertex.setElementId(later));
            assertThrows(IllegalStateException.class, () -> merge.setOnCreate((Traversal.Admin) later));
            assertEquals(Vertex.DEFAULT_LABEL, vertex.getLabel());
            assertNull(vertex.getElementId());
            assertTrue(vertex.getPropertiesWithGValues().isEmpty());
            assertTrue(property.getPropertiesWithGValues().isEmpty());
            assertSame(prior, merge.getOnCreateTraversal());
            assertTrue(later.isRoot());
            assertTrue(earlier.isRoot());
            final var token = PartialAccess.beginTerminalPreparation(earlier);
            assertTrue(token != null);
            token.release();
        } finally {
            active.release();
        }

        vertex.addProperty(earlier, later);
        assertSame(vertex, earlier.getParent());
        assertSame(vertex, later.getParent());
        assertSame(later, vertex.getPropertiesWithGValues().get(earlier).getFirst());
        assertNull(PartialAccess.beginTerminalPreparation(earlier));
        assertNull(PartialAccess.beginTerminalPreparation(later));
    }

    @Test
    public void directWrappedIdSetterRefusesWhileBusyBeforeRegisteringAndRetainsExactOperandOnRetry() {
        assertWrappedIdRefusalAndRetry("setterId", AddVertexStepPlaceholder::setElementId);
    }

    @Test
    public void idPropertyRefusesWhileBusyBeforeOuterRegistrationAndRetainsExactOperandOnRetry() {
        assertWrappedIdRefusalAndRetry("propertyId", (holder, value) -> holder.addProperty(T.id, value));
    }

    private static void assertWrappedIdRefusalAndRetry(final String name,
            final BiConsumer<AddVertexStepPlaceholder<Object>, Object> writeId) {
        final var host = new DefaultTraversal<>();
        final var holder = new AddVertexStepPlaceholder<Object>(host, (String) null);
        final var child = new DefaultTraversal<>();
        final var wrapper = GValue.of(name, child);
        final var prior = GValue.of("prior", "value");
        holder.addProperty("p", prior);
        final var parent = child.getParent();
        final var manager = host.getGValueManager();
        final var properties = Map.of("p", List.of(prior));

        refuseWhileBusy(child, () -> writeId.accept(holder, wrapper));
        assertNull(holder.getElementIdWithGValue());
        assertEquals(Set.of(prior), manager.getGValues());
        assertEquals(properties, holder.getPropertiesWithGValues());
        assertSame(parent, child.getParent());

        writeId.accept(holder, wrapper);
        assertSame(wrapper, holder.getElementIdWithGValue());
        assertSame(child, ((GValue<?>) holder.getElementIdWithGValue()).get());
        assertSame(wrapper, manager.getGValues().stream().filter(v -> name.equals(v.getName())).findFirst().orElseThrow());
        assertEquals(Set.of("prior", name), manager.getUnpinnedVariableNames());
        assertEquals(properties, holder.getPropertiesWithGValues());
        assertSame(parent, child.getParent());
        assertNull(PartialAccess.beginTerminalPreparation(child));
    }

    @Test
    public void rawIdPropertyRefusesWhileBusyThenIntegratesTheSameChildOnRetry() {
        final var holder = new AddVertexStepPlaceholder<>(new DefaultTraversal<>(), (String) null);
        final var child = new DefaultTraversal<>();
        final var parent = child.getParent();

        refuseWhileBusy(child, () -> holder.addProperty(T.id, child));
        assertNull(holder.getElementIdWithGValue());
        assertSame(parent, child.getParent());

        holder.addProperty(T.id, child);
        assertSame(child, holder.getElementIdWithGValue());
        assertSame(holder, child.getParent());
        assertNull(PartialAccess.beginTerminalPreparation(child));
    }

    @Test
    public void ordinaryIdPropertyDispatchesToTheOverrideAndDuplicateIdKeepsTheFirstValue() {
        final var writes = new AtomicInteger();
        final var holder = new AddVertexStepPlaceholder<Object>(new DefaultTraversal<>(), (String) null) {
            @Override
            public void setElementId(final Object value) {
                writes.incrementAndGet();
                super.setElementId(value);
            }
        };
        holder.addProperty(T.id, 7);
        assertEquals(1, writes.get());
        assertThrows(IllegalArgumentException.class, () -> holder.addProperty(T.id, 8));
        assertEquals(2, writes.get());
        assertEquals(7, holder.getElementIdWithGValue());
    }

    @Test
    public void matchingIdUpdateRefusesBeforeEarlierLabelWriteAndRetainsExactOperandOnRetry() {
        final var host = new DefaultTraversal<>();
        final var prior = GValue.of("shared", "original");
        final var holder = new AddVertexStepPlaceholder<>(host, prior);
        holder.setElementId(prior);
        holder.addProperty("p", prior);
        final var child = new DefaultTraversal<>();
        final var parent = child.getParent();
        final var manager = host.getGValueManager();

        refuseWhileBusy(child, () -> holder.updateVariable("shared", child));
        assertSame(prior, holder.getLabelWithGValue());
        assertSame(prior, holder.getElementIdWithGValue());
        assertSame(prior, holder.getPropertiesWithGValues().get("p").getFirst());
        assertSame(prior, manager.getGValues().iterator().next());
        assertSame(parent, child.getParent());

        holder.updateVariable("shared", child);
        final var replacement = (GValue<?>) holder.getElementIdWithGValue();
        assertEquals("shared", replacement.getName());
        assertSame(child, replacement.get());
        assertSame(child, ((GValue<?>) holder.getLabelWithGValue()).get());
        assertSame(child, ((GValue<?>) holder.getPropertiesWithGValues().get("p").getFirst()).get());
        assertSame(prior, manager.getGValues().iterator().next());
        assertSame(parent, child.getParent());
        assertNull(PartialAccess.beginTerminalPreparation(child));
    }

    @Test
    public void nonmatchingIdUpdateDoesNotClaimOrRetireTheBusyOperand() {
        final var host = new DefaultTraversal<>();
        final var holder = new AddVertexStepPlaceholder<>(host, (String) null);
        final var prior = GValue.of("id", 1);
        holder.setElementId(prior);
        holder.addProperty("p", prior);
        final var list = holder.getPropertiesWithGValues().get("p");
        final var child = new DefaultTraversal<>();
        final var parent = child.getParent();
        PartialAccess.enableAdoptablePreparation(child);
        final var active = PartialAccess.beginTerminalPreparation(child);
        try {
            holder.updateVariable("different", child);
            assertSame(prior, holder.getElementIdWithGValue());
            assertSame(list, holder.getPropertiesWithGValues().get("p"));
            assertSame(prior, list.getFirst());
            assertSame(parent, child.getParent());
        } finally {
            active.release();
        }
        final var idle = PartialAccess.beginTerminalPreparation(child);
        assertNotNull(idle);
        idle.release();
    }

    @Test
    public void wrappedPropertyRefusesBeforeKeyIntegrationOrRegistrationAndRetainsExactOperandOnRetry() {
        final var host = new DefaultTraversal<>();
        final var holder = new AddVertexStepPlaceholder<>(host, (String) null);
        final var key = __.inject("key").asAdmin();
        final var keyParent = key.getParent();
        final var child = new DefaultTraversal<>();
        final var childParent = child.getParent();
        final var wrapper = GValue.of("property", child);
        final var prior = GValue.of("prior", "value");
        holder.addProperty("p", prior);
        final var manager = host.getGValueManager();

        refuseWhileBusy(child, () -> holder.addProperty(key, wrapper));
        assertSame(keyParent, key.getParent());
        assertSame(childParent, child.getParent());
        assertEquals(Set.of(prior), manager.getGValues());
        assertEquals(Map.of("p", List.of(prior)), holder.getPropertiesWithGValues());

        holder.addProperty(key, wrapper);
        assertSame(holder, key.getParent());
        assertSame(childParent, child.getParent());
        assertSame(prior, holder.getPropertiesWithGValues().get("p").getFirst());
        assertSame(wrapper, holder.getPropertiesWithGValues().get(key).getFirst());
        assertSame(wrapper, manager.getGValues().stream()
                .filter(v -> "property".equals(v.getName())).findFirst().orElseThrow());
        assertSame(child, holder.getProperties().get(key).getFirst());
        assertNull(PartialAccess.beginTerminalPreparation(child));
    }

    @Test
    public void wrappedStandalonePropertyConstructorRefusesBeforeEffectsAndRetainsExactOperandOnRetry() {
        final var host = new DefaultTraversal<>();
        final var key = __.inject("key").asAdmin();
        final var keyParent = key.getParent();
        final var child = new DefaultTraversal<>();
        final var childParent = child.getParent();
        final var wrapper = GValue.of("property", child);
        final var manager = host.getGValueManager();

        refuseWhileBusy(child, () -> new AddPropertyStepPlaceholder<>(host, null, key, wrapper));
        assertSame(keyParent, key.getParent());
        assertSame(childParent, child.getParent());
        assertTrue(manager.getGValues().isEmpty());

        final var holder = new AddPropertyStepPlaceholder<>(host, null, key, wrapper);
        assertSame(key, holder.getKey());
        assertSame(holder, key.getParent());
        assertSame(wrapper, holder.getValueWithGValue());
        assertSame(wrapper, manager.getGValues().iterator().next());
        assertSame(child, wrapper.get());
        assertSame(childParent, child.getParent());
        assertNull(PartialAccess.beginTerminalPreparation(child));
    }

    @Test
    public void wrappedStandaloneMetapropertySetterRefusesBeforeEffectsAndRetainsExactOperandOnRetry() {
        final var host = new DefaultTraversal<>();
        final var holder = new AddPropertyStepPlaceholder<>(host, null, "key", "value");
        final var key = __.inject("meta").asAdmin();
        final var keyParent = key.getParent();
        final var child = new DefaultTraversal<>();
        final var childParent = child.getParent();
        final var wrapper = GValue.of("meta", child);
        final var manager = host.getGValueManager();

        refuseWhileBusy(child, () -> holder.addProperty(key, wrapper));
        assertSame(keyParent, key.getParent());
        assertSame(childParent, child.getParent());
        assertTrue(manager.getGValues().isEmpty());
        assertTrue(holder.getPropertiesWithGValues().isEmpty());

        holder.addProperty(key, wrapper);
        assertSame(key, holder.getPropertiesWithGValues().keySet().iterator().next());
        assertSame(holder, key.getParent());
        assertSame(wrapper, holder.getPropertiesWithGValues().get(key).getFirst());
        assertSame(wrapper, manager.getGValues().iterator().next());
        assertSame(child, wrapper.get());
        assertSame(childParent, child.getParent());
        assertNull(PartialAccess.beginTerminalPreparation(child));
    }

    @Test
    public void propertyOnlyUpdateRefusesBeforeEarlierLabelWriteAndRetainsExactOperandOnRetry() {
        final var host = new DefaultTraversal<>();
        final var prior = GValue.of("shared", "original");
        final var holder = new AddVertexStepPlaceholder<>(host, prior);
        final var id = GValue.of("id", 1);
        holder.setElementId(id);
        holder.addProperty("p", prior);
        final var list = holder.getPropertiesWithGValues().get("p");
        final var child = new DefaultTraversal<>();
        final var parent = child.getParent();
        final var manager = host.getGValueManager();

        refuseWhileBusy(child, () -> holder.updateVariable("shared", child));
        assertSame(prior, holder.getLabelWithGValue());
        assertSame(id, holder.getElementIdWithGValue());
        assertSame(list, holder.getPropertiesWithGValues().get("p"));
        assertSame(prior, list.getFirst());
        assertEquals(Set.of(prior, id), manager.getGValues());
        assertTrue(manager.getGValues().stream().anyMatch(v -> v == prior));
        assertTrue(manager.getGValues().stream().anyMatch(v -> v == id));
        assertSame(parent, child.getParent());

        holder.updateVariable("shared", child);
        assertSame(child, ((GValue<?>) holder.getLabelWithGValue()).get());
        assertSame(child, ((GValue<?>) holder.getPropertiesWithGValues().get("p").getFirst()).get());
        assertSame(parent, child.getParent());
        assertNull(PartialAccess.beginTerminalPreparation(child));
    }

    @Test
    public void concreteElementConversionRefusesBeforeReparentingLabelsAndEndpoints() {
        final List<BiFunction<DefaultTraversal<?, ?>, Traversal.Admin<String, String>,
                AbstractAddElementStepPlaceholder<?, ?, ?>>> holders = List.of(
                        AddVertexStepPlaceholder::new, AddVertexStartStepPlaceholder::new,
                        AddEdgeStepPlaceholder::new, AddEdgeStartStepPlaceholder::new);
        for (final var create : holders) {
            final var label = new DefaultTraversal<String, String>();
            final var from = new DefaultTraversal<String, String>();
            final var to = new DefaultTraversal<String, String>();
            final var late = new DefaultTraversal<String, String>();
            final var holder = create.apply(new DefaultTraversal<>(), label);
            holder.addProperty("late", GValue.of(late));
            final boolean edge = holder instanceof AbstractAddEdgeStepPlaceholder<?>;
            if (holder instanceof AbstractAddEdgeStepPlaceholder<?> edgeHolder) {
                edgeHolder.addFrom(from);
                edgeHolder.addTo(to);
            }

            refuseWhileBusy(late, holder::asConcreteStep);
            assertSame(holder, label.getParent());
            assertTrue(late.isRoot());
            if (edge) {
                assertSame(holder, from.getParent());
                assertSame(holder, to.getParent());
            }

            final var concrete = (TraversalParent) holder.asConcreteStep();
            assertSame(concrete, label.getParent());
            assertSame(concrete, late.getParent());
            assertNull(PartialAccess.beginTerminalPreparation(late));
            if (concrete instanceof AddEdgeStepContract<?> edgeStep) {
                assertSame(from, edgeStep.getFrom());
                assertSame(to, edgeStep.getTo());
                assertSame(concrete, from.getParent());
                assertSame(concrete, to.getParent());

                final var wrapped = new GValueConstantTraversal<>(GValue.of("from", 17));
                final var edgeHolder = (AbstractAddEdgeStepPlaceholder<?>) holder;
                edgeHolder.addFrom(wrapped);
                final Object exactFrom = wrapped.getConstantTraversal();
                final var withWrappedFrom = (AddEdgeStepContract<?>) edgeHolder.asConcreteStep();
                assertTrue(withWrappedFrom.getLocalChildren().stream().anyMatch(child -> child == exactFrom));
                assertEquals(17, ((Vertex) withWrappedFrom.getFrom()).id());
                assertSame(to, withWrappedFrom.getTo());
            }
        }
    }

    @Test
    public void concretePropertyConversionRefusesBeforeReparentingThePrimaryKey() {
        final var key = new DefaultTraversal<String, String>();
        final var late = new DefaultTraversal<String, String>();
        final var holder = new AddPropertyStepPlaceholder<Vertex>(new DefaultTraversal<>(), null, key, "value");
        holder.addProperty("meta", GValue.of(late));

        refuseWhileBusy(late, holder::asConcreteStep);
        assertSame(holder, key.getParent());
        assertTrue(late.isRoot());

        final var step = holder.asConcreteStep();
        assertSame(key, step.getKey());
        assertSame(late, step.getProperties().get("meta").getFirst());
        assertSame(step, key.getParent());
        assertSame(step, late.getParent());
    }

    @Test
    public void projectedReductionRefusesBeforeChangingHolderValuesOrStepLinks() {
        for (int kind = 0; kind < 3; kind++) {
            final var host = new DefaultTraversal<>();
            final var earlier = new DefaultTraversal<String, String>();
            final var late = new DefaultTraversal<String, String>();
            final var old = GValue.of("parameter", "original");
            final GValueHolder<?, ?> holder;
            final Supplier<Object> holderValue;
            if (kind == 2) {
                final var property = new AddPropertyStepPlaceholder<Vertex>(host, null, earlier, "value");
                property.addProperty("late", old);
                holder = property;
                holderValue = () -> property.getPropertiesWithGValues().get("late").getFirst();
            } else {
                final AbstractAddElementStepPlaceholder<?, ?, ?> element = kind == 0
                        ? new AddVertexStepPlaceholder<>(host, earlier)
                        : new AddVertexStartStepPlaceholder(host, earlier);
                element.addProperty("late", old);
                element.addProperty("late", "discarded by the variable update");
                holder = element;
                holderValue = () -> element.getPropertiesWithGValues().get("late").getFirst();
            }
            final var before = new DiscardStep<>(host);
            final var after = new DiscardStep<>(host);
            host.addStep(before).addStep(holder).addStep(after);
            final String id = holder.getId();
            host.getGValueManager().updateVariable("parameter", late);

            refuseWhileBusy(late, holder::reduce);
            assertSame(old, holderValue.get());
            assertEquals(id, holder.getId());
            assertSame(holder, host.getSteps().get(1));
            assertSame(before, holder.getPreviousStep());
            assertSame(after, holder.getNextStep());
            assertSame(holder, before.getNextStep());
            assertSame(holder, after.getPreviousStep());
            assertSame(holder, earlier.getParent());
            assertTrue(late.isRoot());

            holder.reduce();
            final Step<?, ?> concrete = host.getSteps().get(1);
            assertNotSame(holder, concrete);
            assertSame(concrete, before.getNextStep());
            assertSame(concrete, after.getPreviousStep());
            assertSame(concrete, earlier.getParent());
            assertSame(concrete, late.getParent());
            assertSame(late, ((GValue<?>) holderValue.get()).get());
            if (concrete instanceof AddVertexStepContract<?> vertex) {
                assertEquals(1, vertex.getProperties().get("late").size());
                assertSame(late, vertex.getProperties().get("late").getFirst());
            }
            assertNull(PartialAccess.beginTerminalPreparation(late));
        }
    }

    @Test
    public void namedIdStagingLeavesHolderAndBindingIntactUntilExactStockReduction() {
        final List<BiFunction<DefaultTraversal<?, ?>, Traversal.Admin<String, String>,
                AbstractAddElementStepPlaceholder<?, ?, ?>>> holders = List.of(
                        AddVertexStepPlaceholder::new, AddVertexStartStepPlaceholder::new,
                        AddEdgeStepPlaceholder::new, AddEdgeStartStepPlaceholder::new);
        for (final var create : holders) {
            final var host = new DefaultTraversal<>();
            final var label = new DefaultTraversal<String, String>();
            final var holder = create.apply(host, label);
            final var oldId = GValue.of("id", "original-id");
            holder.setElementId(oldId);
            final var before = new DiscardStep<>(host);
            final var after = new DiscardStep<>(host);
            host.addStep(before).addStep(holder).addStep(after);
            final String stepId = holder.getId();
            final var child = new DefaultTraversal<>();
            final var parent = child.getParent();
            PartialAccess.enableAdoptablePreparation(child);
            final var manager = host.getGValueManager();

            manager.updateVariable("id", child);
            final var staged = manager.getGValues().iterator().next();
            assertEquals("id", staged.getName());
            assertSame(child, staged.get());
            assertSame(oldId, holder.getElementIdWithGValue());
            assertSame(parent, child.getParent());

            final var active = PartialAccess.beginTerminalPreparation(child);
            assertNotNull(active);
            try {
                final var failure = assertThrows(IllegalStateException.class, holder::reduce);
                assertEquals("Cannot adopt a busy partial traversal", failure.getMessage());
                assertSame(staged, manager.getGValues().iterator().next());
                assertSame(oldId, holder.getElementIdWithGValue());
                assertEquals(stepId, holder.getId());
                assertSame(holder, host.getSteps().get(1));
                assertSame(before, holder.getPreviousStep());
                assertSame(after, holder.getNextStep());
                assertSame(holder, before.getNextStep());
                assertSame(holder, after.getPreviousStep());
                assertSame(holder, label.getParent());
                assertSame(parent, child.getParent());
            } finally {
                active.release();
            }

            holder.reduce();
            final var concrete = (AddElementStepContract<?, ?>) host.getSteps().get(1);
            assertNotSame(holder, concrete);
            assertSame(concrete, before.getNextStep());
            assertSame(concrete, after.getPreviousStep());
            assertSame(before, concrete.getPreviousStep());
            assertSame(after, concrete.getNextStep());
            assertSame(staged, manager.getGValues().iterator().next());
            assertSame(child, ((GValue<?>) holder.getElementIdWithGValue()).get());
            assertSame(child, concrete.getElementId());
            assertSame(concrete, child.getParent());
            assertSame(concrete, label.getParent());
            assertNull(PartialAccess.beginTerminalPreparation(child));
        }
    }

    @Test
    public void projectedEdgeReductionRefusesBeforeReplacingEndpointConstantsOrMutatingTheHolder() {
        final List<BiFunction<DefaultTraversal<?, ?>, Traversal.Admin<String, String>,
                AbstractAddEdgeStepPlaceholder<?>>> holders = List.of(
                        AddEdgeStepPlaceholder::new, AddEdgeStartStepPlaceholder::new);
        for (final var create : holders) {
            final var host = new DefaultTraversal<>();
            final var label = new DefaultTraversal<String, String>();
            final var late = new DefaultTraversal<String, String>();
            final var oldProperty = GValue.of("property", "original");
            final var oldId = GValue.of("id", "original-id");
            final var oldFrom = GValue.of("from", 17);
            final var oldTo = GValue.of("to", 29);
            final var from = new GValueConstantTraversal<>(oldFrom);
            final var to = new GValueConstantTraversal<>(oldTo);
            final var oldFromChild = from.getConstantTraversal();
            final var oldToChild = to.getConstantTraversal();
            final var oldFromParent = oldFromChild.getParent();
            final var oldToParent = oldToChild.getParent();
            final var holder = create.apply(host, label);
            holder.addFrom(from);
            holder.addTo(to);
            holder.addProperty("late", oldProperty);
            holder.setElementId(oldId);

            final var before = new DiscardStep<>(host);
            final var after = new DiscardStep<>(host);
            host.addStep(before).addStep(holder).addStep(after);
            final String stepId = holder.getId();
            host.getGValueManager().updateVariable("from", 31);
            host.getGValueManager().updateVariable("to", 43);
            host.getGValueManager().updateVariable("property", late);
            host.getGValueManager().updateVariable("id", "replacement-id");

            refuseWhileBusy(late, holder::reduce);
            assertSame(oldFrom, from.getGValue());
            assertSame(oldTo, to.getGValue());
            assertSame(oldFromChild, from.getConstantTraversal());
            assertSame(oldToChild, to.getConstantTraversal());
            assertSame(oldFromParent, oldFromChild.getParent());
            assertSame(oldToParent, oldToChild.getParent());
            assertSame(oldProperty, holder.getPropertiesWithGValues().get("late").getFirst());
            assertSame(oldId, holder.getElementIdWithGValue());
            assertEquals(stepId, holder.getId());
            assertSame(holder, host.getSteps().get(1));
            assertSame(before, holder.getPreviousStep());
            assertSame(after, holder.getNextStep());
            assertSame(holder, before.getNextStep());
            assertSame(holder, after.getPreviousStep());
            assertSame(holder, label.getParent());
            assertTrue(late.isRoot());

            holder.reduce();
            final var concrete = (AddEdgeStepContract<?>) host.getSteps().get(1);
            assertNotSame(holder, concrete);
            assertEquals("replacement-id", concrete.getElementId());
            assertSame(concrete, before.getNextStep());
            assertSame(concrete, after.getPreviousStep());
            assertSame(label, concrete.getLabel());
            assertSame(late, concrete.getProperties().get("late").getFirst());
            assertSame(concrete, label.getParent());
            assertSame(concrete, late.getParent());
            assertNotSame(oldFromChild, from.getConstantTraversal());
            assertNotSame(oldToChild, to.getConstantTraversal());
            assertEquals(Integer.valueOf(31), from.getGValue().get());
            assertEquals(Integer.valueOf(43), to.getGValue().get());
            assertEquals(31, ((Vertex) concrete.getFrom()).id());
            assertEquals(43, ((Vertex) concrete.getTo()).id());
            final List<? extends Traversal.Admin<?, ?>> children = concrete.getLocalChildren();
            assertTrue(children.stream().anyMatch(child -> child == from.getConstantTraversal()));
            assertTrue(children.stream().anyMatch(child -> child == to.getConstantTraversal()));
            assertNull(PartialAccess.beginTerminalPreparation(late));
        }
    }

    @Test
    public void edgeSubclassReductionUpdatesVariablesBeforeCallingVirtualConversion() {
        final List<Function<DefaultTraversal<?, ?>, AbstractAddEdgeStepPlaceholder<?>>> holders = List.of(
                host -> new AddEdgeStepPlaceholder<>(host, "edge") {
                    @Override
                    public AddEdgeStep<Object> asConcreteStep() {
                        assertEquals(GValue.of("from", 31), getFromWithGValue());
                        return new AddEdgeStep<>(host, "subclass");
                    }
                },
                host -> new AddEdgeStartStepPlaceholder(host, "edge") {
                    @Override
                    public AddEdgeStartStep asConcreteStep() {
                        assertEquals(GValue.of("from", 31), getFromWithGValue());
                        return new AddEdgeStartStep(host, "subclass");
                    }
                });
        for (final var create : holders) {
            final var host = new DefaultTraversal<>();
            final var holder = create.apply(host);
            holder.addFrom(new GValueConstantTraversal<>(GValue.of("from", 17)));
            host.addStep(holder);
            host.getGValueManager().updateVariable("from", 31);

            holder.reduce();

            assertEquals("subclass", ((AddEdgeStepContract<?>) host.getStartStep()).getLabel());
        }
    }

    private static void refuseWhileBusy(final DefaultTraversal<?, ?> child, final Runnable operation) {
        PartialAccess.enableAdoptablePreparation(child);
        final var active = PartialAccess.beginTerminalPreparation(child);
        try {
            final var failure = assertThrows(IllegalStateException.class, operation::run);
            assertEquals("Cannot adopt a busy partial traversal", failure.getMessage());
        } finally {
            active.release();
        }
    }

    @Test
    public void lateRefusalAndUnusedReservationLeaveTheExactBindingUnretired() {
        final DefaultTraversal<String, String> child = new DefaultTraversal<>();
        PartialAccess.enableAdoptablePreparation(child);
        final var privateChild = partialRoot();

        assertThrows(IllegalStateException.class, () -> ChildAdmission.reserve(child, child, privateChild));
        try (final ChildAdmission unused = ChildAdmission.reserve(child, child)) {
            assertThrows(IllegalStateException.class, child::reset);
            assertThrows(IllegalStateException.class, () -> ChildAdmission.reserve(child));
        }

        final var before = PartialAccess.beginTerminalPreparation(child);
        assertTrue(before != null);
        before.release();
        final var optional = new OptionalStep<>(new DefaultTraversal<>(), child);
        assertSame(child, optional.getLocalChildren().getFirst());
        assertTrue(child.isRoot());
        assertNull(PartialAccess.beginTerminalPreparation(child));
    }

    @Test
    public void equalButDistinctUnionOperandsRetireIndependentlyAndRunOnEveryRow() {
        final var first = (DefaultTraversal<String, String>) __.<String>identity().asAdmin();
        final var second = (DefaultTraversal<String, String>) __.<String>identity().asAdmin();
        assertNotSame(first, second);
        assertEquals(first, second);
        PartialAccess.enableAdoptablePreparation(first);
        PartialAccess.enableAdoptablePreparation(second);
        final var host = __.inject("a", "b", "c").asAdmin();
        final var union = new UnionStep<String, String>(host, first, second);
        host.addStep(union);

        assertSame(first, union.getGlobalChildren().get(0));
        assertSame(second, union.getGlobalChildren().get(1));
        assertNull(PartialAccess.beginTerminalPreparation(first));
        assertNull(PartialAccess.beginTerminalPreparation(second));
        assertEquals(List.of("a", "a", "b", "b", "c", "c"), host.toList());
    }

    @Test
    public void directParentingRejectsPrivateAndInstalledRootsAndRetiresOnlyOnAChange() {
        final var parent = new OptionalStep<>(new DefaultTraversal<>(), new DefaultTraversal<>());
        final var child = new DefaultTraversal<>();
        PartialAccess.enableAdoptablePreparation(child);
        child.setParent(null);
        final var before = PartialAccess.beginTerminalPreparation(child);
        assertTrue(before != null);
        before.release();

        child.setParent(parent);
        child.setParent(parent);
        assertSame(parent, child.getParent());
        child.setParent(null);
        child.reset();
        assertTrue(child.isRoot());
        assertNull(PartialAccess.beginTerminalPreparation(child));

        final var protectedRoot = partialRoot();
        assertThrows(IllegalStateException.class, () -> protectedRoot.setParent(parent));
        assertTrue(PartialAccess.installPartial(protectedRoot, () -> true, true));
        assertThrows(IllegalStateException.class, () -> parent.integrateChild(protectedRoot));
        assertTrue(protectedRoot.isRoot());
    }

    @Test
    public void caughtAdoptionRefusalSurfacesFromPreparationAndReset() {
        for (final boolean resetting : List.of(false, true)) {
            final var child = partialRoot();
            final var parent = new OptionalStep<>(new DefaultTraversal<>(), new DefaultTraversal<>());
            final List<IllegalStateException> refusals = new ArrayList<>();
            final Runnable attempt = () -> refusals.add(assertThrows(IllegalStateException.class,
                    () -> parent.integrateChild(child)));
            if (resetting) {
                final InjectStep<String> start = spy(new InjectStep<>(child, "start"));
                doAnswer(call -> {
                    attempt.run();
                    return call.callRealMethod();
                }).when(start).reset();
                child.addStep(start);
            } else {
                setPreparation(child, attempt);
            }

            final Runnable operation = resetting ? child::reset : child::applyStrategies;
            assertSame(assertThrows(IllegalStateException.class, operation::run).getCause(), refusals.getFirst());
            assertTrue(child.isRoot());
            assertFalse(child.isLocked());
            final var reentry = assertThrows(IllegalStateException.class, child::reset);
            assertSame(refusals.getFirst(), reentry.getCause());
            assertEquals("Partial traversal failed. Use a fresh traversal.", reentry.getMessage());
        }
    }

    @Test
    public void integrationCallbackCannotBorrowRetirementAndItsFailureDoesNotUndoParenting() {
        final var parent = new OptionalStep<>(new DefaultTraversal<>(), new DefaultTraversal<>());
        final var failure = new IllegalArgumentException("merge callback");
        final var child = new DefaultTraversal<String, String>() {
            @Override
            public void setSideEffects(final TraversalSideEffects sideEffects) {
                assertThrows(IllegalStateException.class, () -> new OptionalStep<>(new DefaultTraversal<>(), this));
                assertThrows(IllegalStateException.class, () -> this.setParent(null));
                throw failure;
            }
        };
        PartialAccess.enableAdoptablePreparation(child);

        assertSame(failure, assertThrows(IllegalArgumentException.class, () -> parent.integrateChild(child)));
        assertSame(parent, child.getParent());
        assertNull(PartialAccess.beginTerminalPreparation(child));
        child.setParent(null);
        for (int i = 0; i < 8; i++) {
            child.reset();
        }
        assertNull(PartialAccess.beginTerminalPreparation(child));
    }

    @Test
    public void resetAndDirectParentingRejectACapturedBindingAfterAdoption() throws Exception {
        final Field bindingField = DefaultTraversal.class.getDeclaredField("partialPreparation");
        bindingField.setAccessible(true);
        for (final boolean resetting : List.of(false, true)) {
            final var child = new DefaultTraversal<>();
            PartialAccess.enableAdoptablePreparation(child);
            final Object binding = bindingField.get(child);
            final var parent = new OptionalStep<>(new DefaultTraversal<>(), new DefaultTraversal<>());
            final Runnable operation = resetting ? child::reset : () -> child.setParent(parent);
            final var stale = new CompletableFuture<IllegalStateException>();
            synchronized (binding) {
                final Thread reader = Thread.ofPlatform().daemon().start(() -> {
                    try {
                        stale.complete(assertThrows(IllegalStateException.class, operation::run));
                    } catch (final Throwable error) {
                        stale.completeExceptionally(error);
                    }
                });
                // Each operation captures the exact binding before its first monitor entry.
                final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (reader.getState() != Thread.State.BLOCKED && !stale.isDone() && System.nanoTime() < deadline) {
                    Thread.yield();
                }
                assertEquals(Thread.State.BLOCKED, reader.getState());
                child.setParent(parent);
            }
            assertTrue(stale.get(5, TimeUnit.SECONDS).getMessage().contains("retired"));
            assertSame(parent, child.getParent());
            child.reset();
        }
    }

    public static <S, E> DefaultTraversal<S, E> adoptableChildFixture() {
        final DefaultTraversal<S, E> child = new DefaultTraversal<>();
        PartialAccess.enableAdoptablePreparation(child);
        return child;
    }

    @Test
    public void lateConstructorRefusalPreservesEarlierChildBindingAndSteps() {
        final var host = new DefaultTraversal<>();
        final List<BiConsumer<DefaultTraversal<String, String>, DefaultTraversal<String, String>>> constructors =
                List.of((first, last) -> new AndStep<>(host, first, last),
                        (first, last) -> new CoalesceStep<>(host, first, last),
                        (first, last) -> new ConcatStep<>(host, first, last),
                        (first, last) -> new MatchStep<>(host, ConnectiveStep.Connective.AND, first, last));
        for (final var construct : constructors) {
            final var first = (DefaultTraversal<String, String>) __.<String>as("a").identity().as("b").asAdmin();
            PartialAccess.enableAdoptablePreparation(first);
            final var last = partialRoot();
            final var start = first.getStartStep();
            final var end = first.getEndStep();
            final var sideEffects = first.getSideEffects();

            assertThrows(IllegalStateException.class, () -> construct.accept(first, last));

            assertTrue(first.isRoot());
            assertSame(sideEffects, first.getSideEffects());
            assertSame(start, first.getStartStep());
            assertSame(end, first.getEndStep());
            assertEquals(Set.of("a"), start.getLabels());
            assertEquals(Set.of("b"), end.getLabels());
            final var terminal = PartialAccess.beginTerminalPreparation(first);
            assertTrue(terminal != null);
            terminal.release();
        }
    }

    @Test
    public void whereConstructionAndMatchAppendRefuseBeforeRewritingChildOrReceiverLabels() {
        final var host = new DefaultTraversal<>();
        final var child = (DefaultTraversal<String, String>) __.<String>as("a").identity().as("b").asAdmin();
        PartialAccess.enablePartialPreparation(child);
        final var start = child.getStartStep();
        final var end = child.getEndStep();
        final var retained = __.as("oldStart").identity().as("oldEnd").asAdmin();
        final var match = new MatchStep<>(host, ConnectiveStep.Connective.AND, retained);

        assertThrows(IllegalStateException.class, () -> new WhereTraversalStep<>(host, child));
        assertThrows(IllegalStateException.class, () -> match.addGlobalChild(child));

        assertSame(start, child.getStartStep());
        assertSame(end, child.getEndStep());
        assertEquals(Set.of("a"), start.getLabels());
        assertEquals(Set.of("b"), end.getLabels());
        assertTrue(child.isRoot());
        assertEquals(1, match.getGlobalChildren().size());
        assertSame(retained, match.getGlobalChildren().getFirst());
        assertEquals(Set.of("oldStart"), match.getMatchStartLabels());
        assertEquals(Set.of("oldEnd"), match.getMatchEndLabels());
    }

    @Test
    public void bypassAndDeferredEndpointsRetireOnRetentionAndKeepTheOldChildOnRefusal() {
        final var bypass = new IdentityTraversal<String>();
        final var oldBypass = DefaultTraversalTest.<String, String>adoptableChildFixture();
        final var oldOut = adoptableChildFixture();
        final var oldIn = adoptableChildFixture();
        final var protectedRoot = partialRoot();
        final var merge = new MergeEdgeStepPlaceholder<>(new DefaultTraversal<>(), false);

        bypass.setBypassTraversal(oldBypass);
        merge.addChildOption(Merge.outV, oldOut);
        merge.addChildOption(Merge.inV, oldIn);
        for (final var child : List.of(oldBypass, oldOut, oldIn)) {
            assertTrue(child.isRoot());
            assertNull(PartialAccess.beginTerminalPreparation(child));
        }

        assertThrows(IllegalStateException.class, () -> bypass.setBypassTraversal(protectedRoot));
        assertThrows(IllegalStateException.class, () -> merge.addChildOption(Merge.outV, protectedRoot));
        assertThrows(IllegalStateException.class, () -> merge.addChildOption(Merge.inV, protectedRoot));
        assertSame(oldBypass, bypass.getBypassTraversal());
        final var concrete = merge.asConcreteStep();
        assertSame(oldOut, concrete.getOutVTraversal());
        assertSame(oldIn, concrete.getInVTraversal());
        assertTrue(protectedRoot.isRoot());
    }

    private static DefaultTraversal<String, String> partialRoot() {
        final DefaultTraversal<String, String> root = new DefaultTraversal<>();
        PartialAccess.enablePartialPreparation(root);
        root.addStep(new InjectStep<>(root, "first", "second"));
        root.setStrategies(new DefaultTraversalStrategies());
        return root;
    }

    // Distinguish the scalar dispatch from direct traverser pulls on the same boundary.
    private static final class BoundaryPull extends DefaultTraversal.PartialPullStep<String> {
        private final Step<?, String> boundary;

        BoundaryPull(final DefaultTraversal<?, String> root) {
            super(root);
            boundary = root.getEndStep();
        }

        @Override
        public String nextScalar() {
            return "scalar:" + processNextStart().get();
        }

        @Override
        protected Traverser.Admin<String> processNextStart() {
            return boundary.next();
        }
    }

    @Test
    public void logicalRootUsesOrdinaryDispatchEvenWhenItHasAnOrderedBinding() {
        final var computerStep = new TraversalVertexProgramStep(new DefaultTraversal<>(), __.identity().asAdmin());
        // Model a GraphComputer child reaching its own strategy pass with a binding.
        final var root = new DefaultTraversal<Object, Object>() {
            void makeLogicalRoot() {
                this.parent = computerStep;
            }
        };
        final TraversalStrategy<?> provider = mock(TraversalStrategy.class);
        final var strategies = mock(TraversalStrategies.class);
        when(strategies.iterator()).thenAnswer(ignored -> List.of(provider).iterator());
        root.setStrategies(strategies);
        PartialAccess.enablePartialPreparation(root, provider, traversal -> {
            throw new AssertionError("logical root must not gain ordered authority");
        });
        root.makeLogicalRoot();
        assertFalse(root.isRoot());
        root.applyStrategies();
        verify(provider).apply(same(root));
    }

    private static void setPreparation(final DefaultTraversal<?, ?> root, final Runnable callback) {
        final TraversalStrategies strategies = mock(TraversalStrategies.class);
        final TraversalStrategy<?> strategy = mock(TraversalStrategy.class);
        doAnswer(ignored -> {
            callback.run();
            return null;
        }).when(strategy).apply(root);
        when(strategies.iterator()).thenAnswer(ignored -> List.of(strategy).iterator());
        root.setStrategies(strategies);
    }

    // The foreign attempt must finish before its winner returns from the callback.
    private static void rejectOnBothThreads(final Runnable attempt) {
        assertThrows(IllegalStateException.class, attempt::run);
        try {
            CompletableFuture.runAsync(() -> assertThrows(IllegalStateException.class, attempt::run))
                    .get(5, TimeUnit.SECONDS);
        } catch (final Exception failure) {
            throw new AssertionError("Overlapping operation did not reject", failure);
        }
    }

    @Test
    public void shouldRespectThreadInterruption() throws Exception {
        final AtomicBoolean exceptionThrown = new AtomicBoolean(false);
        final AtomicInteger counter = new AtomicInteger(0);
        final CountDownLatch startedIterating = new CountDownLatch(100);
        final List<Integer> l = IntStream.range(0, 1000000).boxed().collect(Collectors.toList());
        final Thread t = new Thread(() -> {
            try {
                __.inject(l).unfold().sideEffect(i -> {
                    startedIterating.countDown();
                    counter.incrementAndGet();
                }).iterate();
            } catch (Exception ex) {
                exceptionThrown.set(ex instanceof TraversalInterruptedException);
            }
        });

        t.start();
        startedIterating.await();
        t.interrupt();
        t.join();

        // ensure that some but not all of the traversal was iterated and that the right exception was tossed
        assertThat(counter.get(), greaterThan(0));
        assertThat(counter.get(), lessThan(1000000));
        assertThat(exceptionThrown.get(), CoreMatchers.is(true));
    }

    @Test
    public void shouldCloneTraversalCorrectly() {
        final DefaultGraphTraversal<?, ?> original = new DefaultGraphTraversal<>();
        original.out().groupCount("m").values("name").count();
        final DefaultTraversal<?, ?> clone = (DefaultTraversal) original.clone();
        assertEquals(original.hashCode(), clone.hashCode());
        assertEquals(original.getSteps().size(), clone.getSteps().size());

        for (int i = 0; i < original.steps.size(); i++) {
            assertEquals(original.getSteps().get(i), clone.getSteps().get(i));
        }
        assertNotEquals(original.sideEffects, clone.sideEffects);
        original.getSideEffects().set("m", 1);
        assertEquals(1, original.getSideEffects().<Integer>get("m").intValue());
        clone.getSideEffects().set("m", 2);
        assertEquals(1, original.getSideEffects().<Integer>get("m").intValue());
        assertEquals(2, clone.getSideEffects().<Integer>get("m").intValue());
        assertNotSame(original.bytecode, clone.bytecode);
        assertEquals(original.closed, clone.closed);
    }

    @Test
    public void shouldBeTheSameSideEffectsThroughoutAllChildTraversals() {
        final DefaultTraversal.Admin<?, ?> traversal = (DefaultTraversal.Admin) __.out().repeat(__.in().groupCount("a").by(__.select("a"))).in();
        final TraversalSideEffects sideEffects = traversal.getSideEffects();
        sideEffects.register("a", (Supplier) HashSetSupplier.instance(), Operator.addAll);
        sideEffects.register("b", new ConstantSupplier<>(1), Operator.sum);
        assertEquals(1, sideEffects.<Integer>get("b").intValue());
        assertFalse(traversal.isLocked());
        traversal.applyStrategies();
        assertTrue(traversal.isLocked());
        sideEffects.add("b", 7);
        assertEquals(0, sideEffects.<Set>get("a").size());
        assertEquals(8, sideEffects.<Integer>get("b").intValue());
        recursiveTestTraversals(traversal, sideEffects, sideEffects.get("a"), 8);
        sideEffects.add("a", new HashSet<>(Arrays.asList("marko", "bob")));
        sideEffects.set("b", 3);
        recursiveTestTraversals(traversal, sideEffects, new HashSet<>(Arrays.asList("marko", "bob")), 3);
        sideEffects.add("a", new HashSet<>(Arrays.asList("marko", "x", "x", "bob")));
        sideEffects.add("b", 10);
        recursiveTestTraversals(traversal, sideEffects, new HashSet<>(Arrays.asList("marko", "bob", "x")), 13);
    }

    @Test
    public void shouldLock() {
        final Traversal t = getBigDeepTraversal();
        t.asAdmin().lock();
        recursiveTestLock(t.asAdmin());
    }


    @Test
    public void shouldLockAfterApplyingStrategies() {
        final Traversal t = getBigDeepTraversal();
        t.asAdmin().applyStrategies();
        recursiveTestLock(t.asAdmin());
    }

    private static Traversal getBigDeepTraversal() {
        final Graph graph = EmptyGraph.instance();
        final GraphTraversalSource g = traversal().withEmbedded(graph);

        final Traversal t = g.V().or(
                __.has("name", P.within(new HashSet<>(Arrays.asList("DARK STAR", "ST. STEPHEN", "CHINA CAT SUNFLOWER")))),
                __.has("songType", P.eq("cover"))).where(
                __.coalesce(
                        __.where(
                                __.union(
                                        __.as("a").inE("sungBy").choose(
                                                __.has("weight"), __.has("weight", P.gt(1)), __.identity()
                                        ).outV().filter(__.has("weight", P.lt(1))),
                                        __.as("a").outE("followedBy").choose(
                                                __.has("weight"), __.has("weight", P.gt(1)), __.identity()
                                        ).inV().where(
                                                __.coalesce(
                                                        __.where(
                                                                __.union(
                                                                        __.as("a").outE("followedBy").choose(
                                                                                __.has("weight"), __.has("weight", P.gt(1)), __.identity()
                                                                        ).inV().has("songType", P.neq("cover")).where(
                                                                                __.coalesce(
                                                                                        __.where(
                                                                                                __.union(
                                                                                                        __.as("a").outE("followedBy").choose(
                                                                                                                __.has("weight"), __.has("weight", P.gt(1)), __.identity()
                                                                                                        ).inV().where(
                                                                                                                __.coalesce(
                                                                                                                        __.where(
                                                                                                                                __.union(
                                                                                                                                        __.as("a").outE("followedBy").choose(
                                                                                                                                                __.has("weight"), __.has("weight", P.gt(1)), __.identity()
                                                                                                                                        ).inV().where(
                                                                                                                                                __.coalesce(
                                                                                                                                                        __.where(
                                                                                                                                                                __.union(
                                                                                                                                                                        __.as("a").outE("followedBy").choose(
                                                                                                                                                                                __.has("weight"), __.has("weight", P.gt(1)), __.identity()
                                                                                                                                                                        ).inV().has("songType", P.within("original"))
                                                                                                                                                                )
                                                                                                                                                        )
                                                                                                                                                )
                                                                                                                                        )
                                                                                                                                )
                                                                                                                        )
                                                                                                                )
                                                                                                        )
                                                                                                )
                                                                                        )
                                                                                )
                                                                        )
                                                                )
                                                        )
                                                )
                                        )
                                ).dedup().select("a")
                        )
                ));
        return t;
    }

    private void recursiveTestLock(final Traversal.Admin<?, ?> traversal) {
        assertThat(traversal.isLocked(), is(true));
        for (final Step<?, ?> step : traversal.getSteps()) {
            if (step instanceof TraversalParent) {
                ((TraversalParent) step).getGlobalChildren().forEach(this::recursiveTestLock);
                ((TraversalParent) step).getLocalChildren().forEach(this::recursiveTestLock);
            }
        }
    }

    private void recursiveTestTraversals(final Traversal.Admin<?, ?> traversal, final TraversalSideEffects sideEffects, final Set aValue, final int bValue) {
        assertTrue(traversal.getSideEffects() == sideEffects);
        assertEquals(sideEffects.keys().size(), traversal.getSideEffects().keys().size());
        assertEquals(bValue, traversal.getSideEffects().<Integer>get("b").intValue());
        assertEquals(aValue.size(), traversal.getSideEffects().<Set>get("a").size());
        assertFalse(aValue.stream().filter(k -> !traversal.getSideEffects().<Set>get("a").contains(k)).findAny().isPresent());
        assertFalse(traversal.getSideEffects().exists("c"));
        for (final Step<?, ?> step : traversal.getSteps()) {
            assertTrue(step.getTraversal().getSideEffects() == sideEffects);
            assertEquals(sideEffects.keys().size(), step.getTraversal().getSideEffects().keys().size());
            assertEquals(bValue, step.getTraversal().getSideEffects().<Integer>get("b").intValue());
            assertEquals(aValue.size(), step.getTraversal().getSideEffects().<Set>get("a").size());
            assertFalse(aValue.stream().filter(k -> !step.getTraversal().getSideEffects().<Set>get("a").contains(k)).findAny().isPresent());
            assertFalse(step.getTraversal().getSideEffects().exists("c"));
            if (step instanceof TraversalParent) {
                ((TraversalParent) step).getGlobalChildren().forEach(t -> this.recursiveTestTraversals(t, sideEffects, aValue, bValue));
                ((TraversalParent) step).getLocalChildren().forEach(t -> this.recursiveTestTraversals(t, sideEffects, aValue, bValue));
            }
        }
    }
}
