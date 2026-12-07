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

package org.apache.tinkerpop.gremlin.process.traversal.step.map;

import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__;
import org.apache.tinkerpop.gremlin.process.traversal.step.StepTest;
import org.apache.tinkerpop.gremlin.process.traversal.util.DefaultTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.util.DefaultTraversal.PartialAccess;
import org.apache.tinkerpop.gremlin.process.traversal.util.TraversalRing;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;

import static org.hamcrest.CoreMatchers.instanceOf;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.apache.tinkerpop.gremlin.process.traversal.util.DefaultTraversalTest.adoptableChildFixture;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * @author Marko A. Rodriguez (http://markorodriguez.com)
 */
public class ProjectStepTest extends StepTest {

    @Override
    protected List<Traversal> getTraversals() {
        return Arrays.asList(
                __.project("x", "y"),
                __.project("x"),
                __.project("y"),
                __.project("x", "y").by(__.outE().count()).by("name"),
                __.project("x", "y").by("age").by("name"),
                __.project("x", "y").by(__.outE().count()),
                __.project("x").by(__.outE().count()),
                __.project("y").by("name")
        );
    }

    @Test
    public void directRingConstructionRefusesLateOperandWithoutRetiringEarlierOne() {
        final var first = adoptableChildFixture();
        final var protectedChild = new DefaultTraversal<>();
        PartialAccess.enablePartialPreparation(protectedChild);

        assertThrows(IllegalStateException.class, () -> new TraversalRing<>(first, protectedChild));
        final var terminal = PartialAccess.beginTerminalPreparation(first);
        assertTrue(terminal != null);
        terminal.release();

        final var ring = new TraversalRing<>(first);
        assertSame(first, ring.next());
        assertTrue(first.isRoot());
        assertNull(PartialAccess.beginTerminalPreparation(first));
    }

    @Test
    public void directRingAppendAndEqualMatchedReplacementPreserveSequenceAndCursorOnRefusal() {
        final var first = __.identity().asAdmin();
        final var equalMatcher = __.identity().asAdmin();
        final var second = __.constant("second").asAdmin();
        final var ring = new TraversalRing<Object, Object>(first, (Traversal.Admin) second);
        final var protectedChild = new DefaultTraversal<>();
        PartialAccess.enablePartialPreparation(protectedChild);
        assertNotSame(first, equalMatcher);
        assertEquals(first, equalMatcher);
        assertSame(first, ring.next());

        assertThrows(IllegalStateException.class, () -> ring.addTraversal(protectedChild));
        assertEquals(2, ring.size());
        assertSame(second, ring.next());

        assertThrows(IllegalStateException.class, () -> ring.replaceTraversal(equalMatcher, protectedChild));
        assertEquals(2, ring.size());
        assertSame(first, ring.getTraversals().get(0));
        assertSame(second, ring.getTraversals().get(1));
        assertSame(first, ring.next());

        final var unmatched = __.constant("unmatched").asAdmin();
        final var replacement = adoptableChildFixture();
        ring.replaceTraversal((Traversal.Admin) unmatched, replacement);
        final var terminal = PartialAccess.beginTerminalPreparation(replacement);
        assertTrue(terminal != null);
        terminal.release();
        ring.replaceTraversal(equalMatcher, replacement);
        assertNull(PartialAccess.beginTerminalPreparation(replacement));
        assertSame(second, ring.next());
        assertSame(replacement, ring.next());

        final var appended = adoptableChildFixture();
        ring.addTraversal(appended);
        assertNull(PartialAccess.beginTerminalPreparation(appended));
        assertSame(appended, ring.getTraversals().get(2));
    }

    @Test
    public void shouldThrowWhenDuplicateKeySupplied() {
        try {
            __.project("x", "x");
            fail("Should throw an exception.");
        } catch (final Exception re) {
            assertThat(re, instanceOf(IllegalArgumentException.class));
            assertThat(re.getMessage(), is("keys must be unique in ProjectStep"));
        }
    }
}