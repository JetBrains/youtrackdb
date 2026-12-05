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

import org.apache.tinkerpop.gremlin.process.traversal.Operator;
import org.apache.tinkerpop.gremlin.process.traversal.P;
import org.apache.tinkerpop.gremlin.process.traversal.Step;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.TraversalSideEffects;
import org.apache.tinkerpop.gremlin.process.traversal.TraversalStrategies;
import org.apache.tinkerpop.gremlin.process.traversal.TraversalStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.Traverser;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.DiscardStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.sideEffect.InjectStep;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.DefaultGraphTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversalSource;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__;
import org.apache.tinkerpop.gremlin.process.traversal.step.TraversalParent;
import org.apache.tinkerpop.gremlin.process.traversal.util.DefaultTraversal.PartialAccess;
import org.apache.tinkerpop.gremlin.structure.Graph;
import org.apache.tinkerpop.gremlin.structure.util.empty.EmptyGraph;
import org.apache.tinkerpop.gremlin.util.Serializer;
import org.apache.tinkerpop.gremlin.util.function.ConstantSupplier;
import org.apache.tinkerpop.gremlin.util.function.HashSetSupplier;
import org.hamcrest.CoreMatchers;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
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
import static org.junit.Assert.assertNotSame;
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
