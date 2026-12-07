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
package org.apache.tinkerpop.gremlin.process.traversal.step.branch;

import org.apache.tinkerpop.gremlin.process.traversal.Pick;
import org.apache.tinkerpop.gremlin.process.traversal.Step;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__;
import org.apache.tinkerpop.gremlin.process.traversal.step.StepTest;
import org.apache.tinkerpop.gremlin.process.traversal.util.DefaultTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.util.DefaultTraversal.PartialAccess;
import org.junit.Test;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import static org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.in;
import static org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.out;
import static org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.values;
import static org.apache.tinkerpop.gremlin.process.traversal.Pick.none;

/**
 * @author Daniel Kuppitz (http://gremlin.guru)
 */
public class BranchStepTest extends StepTest {

    @Test
    public void lateBranchOperandLeavesPredicateAndOptionListUntouched() throws Exception {
        final var branch = new BranchStep<Object, Object, Object>(new DefaultTraversal<>());
        final var predicate = (DefaultTraversal<?, ?>) __.identity().asAdmin();
        final var enable = PartialAccess.class.getDeclaredMethod("enableAdoptablePreparation", DefaultTraversal.class);
        enable.setAccessible(true);
        enable.invoke(null, predicate);
        final var binding = DefaultTraversal.class.getDeclaredField("partialPreparation");
        binding.setAccessible(true);
        final var prior = binding.get(predicate);
        final var step = predicate.getStartStep();
        final var sideEffects = predicate.getSideEffects();
        final var option = protectedChild();

        assertThrows(IllegalStateException.class, () -> branch.addChildOption(predicate, option));
        assertSame(prior, binding.get(predicate));
        assertSame(step, predicate.getStartStep());
        assertSame(sideEffects, predicate.getSideEffects());
        // The earlier reservation must have been released without retiring its binding.
        final var terminal = PartialAccess.beginTerminalPreparation(predicate);
        assertTrue(terminal != null);
        terminal.release();
        assertTrue(predicate.isRoot());
        assertTrue(option.isRoot());
        assertEquals(1, predicate.getSteps().size());
        assertEquals(1, option.getSteps().size());
        assertTrue(branch.getTraversalOptions().isEmpty());
        assertTrue(branch.getTraversalPickOptions().isEmpty());
    }

    @Test
    public void multiChildConstructorsRefuseBeforeEditingEarlierOperands() {
        final var root = new DefaultTraversal<>();
        final var predicate = __.identity().asAdmin();
        final var earlier = __.identity().asAdmin();
        final var late = protectedChild();

        assertThrows(IllegalStateException.class, () -> new ChooseStep<>(root, predicate, earlier, late));
        assertThrows(IllegalStateException.class, () -> new UnionStep<>(root, earlier, late));
        assertThrows(IllegalStateException.class, () -> new OptionalStep<>(root, late));
        assertTrue(predicate.isRoot());
        assertTrue(earlier.isRoot());
        assertEquals(1, predicate.getSteps().size());
        assertEquals(1, earlier.getSteps().size());
        assertEquals(1, late.getSteps().size());
    }

    @Test
    public void refusedChooseReplacementAndRepeatModulatorsKeepTheirPriorState() {
        final var root = new DefaultTraversal<>();
        final var late = protectedChild();
        final var choose = new ChooseStep<Object, Object, Object>(root, __.<Object>constant(Pick.none).asAdmin());
        final var defaultOption = choose.getTraversalPickOptions().get(Pick.none).getFirst();
        assertThrows(IllegalStateException.class, () -> choose.addChildOption(Pick.none, late));
        assertSame(defaultOption, choose.getTraversalPickOptions().get(Pick.none).getFirst());
        final var replacement = __.identity().asAdmin();
        choose.addChildOption(Pick.none, replacement);
        assertSame(replacement, choose.getTraversalPickOptions().get(Pick.none).getFirst());

        final var repeat = new RepeatStep<Object>(root);
        assertThrows(IllegalStateException.class, () -> repeat.setRepeatTraversal(late));
        assertThrows(IllegalStateException.class, () -> repeat.setUntilTraversal(late));
        assertThrows(IllegalStateException.class, () -> repeat.setEmitTraversal(late));
        assertNull(repeat.getRepeatTraversal());
        assertNull(repeat.getUntilTraversal());
        assertNull(repeat.getEmitTraversal());
        repeat.setRepeatTraversal(__.identity().asAdmin());
        repeat.setUntilTraversal(__.identity().asAdmin());
        repeat.setEmitTraversal(__.identity().asAdmin());
        assertFalse(repeat.untilFirst);
        assertFalse(repeat.emitFirst);
    }

    @Test
    public void ordinaryUnionConstructionStillDispatchesToTheOptionOverride() {
        final var calls = new AtomicInteger();
        final var option = __.identity().asAdmin();
        final var union = new UnionStep<Object, Object>(new DefaultTraversal<>(), option) {
            @Override
            public void addChildOption(final Pick pickToken, final Traversal.Admin<Object, Object> operand) {
                assertSame(option, operand);
                calls.incrementAndGet();
                super.addChildOption(pickToken, operand);
            }
        };
        assertEquals(1, calls.get());
        assertSame(option, union.getGlobalChildren().getFirst());
    }

    @Test
    public void doublingConstantSizeOptionsDoublesVisitsWithoutRevisitingOrCopyingSiblings() {
        final int n = 32;
        assertEquals(2 * optionVisits(n), optionVisits(2 * n));
    }

    private static int optionVisits(final int count) {
        final List<Traversal.Admin<Object, Object>> retained = new ArrayList<>();
        final List<Traversal.Admin<Object, Object>> bucket = new AbstractList<>() {
            @Override
            public boolean add(final Traversal.Admin<Object, Object> option) {
                // Normal amortized growth is not admission work.
                return retained.add(option);
            }

            @Override
            public Traversal.Admin<Object, Object> get(final int index) {
                throw new AssertionError("Append scanned or copied the existing bucket");
            }

            @Override
            public int size() {
                return retained.size();
            }
        };
        final var branch = new BranchStep<Object, Object, Pick>(new DefaultTraversal<>()) {
            @Override
            public List<Traversal.Admin<Object, Object>> getGlobalChildren() {
                throw new AssertionError("Append enumerated global siblings");
            }

            @Override
            public List<Traversal.Admin<?, ?>> getLocalChildren() {
                throw new AssertionError("Append enumerated local siblings");
            }
        };
        branch.getTraversalPickOptions().put(Pick.any, bucket);
        final List<Traversal.Admin<Object, Object>> options = new ArrayList<>();
        final List<AtomicInteger> visits = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            final var visitsToOption = new AtomicInteger();
            final var option = new DefaultTraversal<Object, Object>() {
                @Override
                public List<Step> getSteps() {
                    visitsToOption.incrementAndGet();
                    return super.getSteps();
                }

                @Override
                public DefaultTraversal<Object, Object> clone() {
                    throw new AssertionError("Append cloned an operand");
                }
            };
            visits.add(visitsToOption);
            options.add(option);
            branch.addChildOption(Pick.any, option);
        }
        assertSame(bucket, branch.getTraversalPickOptions().get(Pick.any));
        assertEquals(count, retained.size());
        for (int i = 0; i < count; i++) {
            assertSame(options.get(i), retained.get(i));
        }
        final int perOption = visits.getFirst().get();
        assertTrue(perOption > 0);
        for (final var optionVisits : visits) {
            assertEquals(perOption, optionVisits.get());
        }
        return visits.stream().mapToInt(AtomicInteger::get).sum();
    }

    private static Traversal.Admin<Object, Object> protectedChild() {
        final var child = (DefaultTraversal<Object, Object>) __.identity().asAdmin();
        PartialAccess.enablePartialPreparation(child);
        return child;
    }

    @Override
    protected List<Traversal> getTraversals() {
        return Arrays.asList(
                __.branch(values("name")).option("marko", out()).option(none, in()),
                __.branch(values("name")).option("marko", in()).option(none, out()),
                __.branch(values("name")).option("josh", out()).option(none, in())
        );
    }
}
