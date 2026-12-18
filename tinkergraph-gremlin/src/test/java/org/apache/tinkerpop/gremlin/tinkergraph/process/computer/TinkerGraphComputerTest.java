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
package org.apache.tinkerpop.gremlin.tinkergraph.process.computer;

import static org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.has;
import static org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.or;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BinaryOperator;
import org.apache.tinkerpop.gremlin.process.computer.Computer;
import org.apache.tinkerpop.gremlin.process.computer.ComputerResult;
import org.apache.tinkerpop.gremlin.process.computer.GraphComputer;
import org.apache.tinkerpop.gremlin.process.computer.Memory;
import org.apache.tinkerpop.gremlin.process.computer.MemoryComputeKey;
import org.apache.tinkerpop.gremlin.process.computer.MessageScope;
import org.apache.tinkerpop.gremlin.process.computer.Messenger;
import org.apache.tinkerpop.gremlin.process.computer.traversal.strategy.decoration.VertexProgramStrategy;
import org.apache.tinkerpop.gremlin.process.computer.util.StaticVertexProgram;
import org.apache.tinkerpop.gremlin.process.traversal.P;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.TraversalStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversalSource;
import org.apache.tinkerpop.gremlin.process.traversal.step.util.BulkSet;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.decoration.SubgraphStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.util.DefaultTraversalStrategies;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.tinkergraph.process.TinkerGraphNoStrategyComputerProvider;
import org.apache.tinkerpop.gremlin.tinkergraph.structure.TinkerFactory;
import org.apache.tinkerpop.gremlin.tinkergraph.structure.TinkerGraph;
import org.junit.Test;

public class TinkerGraphComputerTest {

  @Test(timeout = 30000)
  public void shouldMergeMutableBroadcastValuesOnCoordinatorAfterEveryWorkerFinishes()
      throws Exception {
    // Both workers contribute once per key. No worker-local reduction can mask a shared merge.
    // Two rounds verify publication before terminate and clearing of each worker memory.
    assertSuccessfulRounds(2, 2);
  }

  @Test(timeout = 30000)
  public void shouldWaitForEmptyPartitionBeforeMergingPopulatedPartition() throws Exception {
    // An empty worker still runs its iteration callbacks and participates in the barrier.
    assertSuccessfulRounds(2, 1);
  }

  @Test(timeout = 30000)
  public void shouldCompleteEmptyRoundsWithoutInvokingReducers() throws Exception {
    // All worker maps remain empty. Both rounds must publish the unchanged initial values.
    assertSuccessfulRounds(2, 0);
  }

  @Test(timeout = 30000)
  public void shouldPublishAndClearWorkerMemoryWithOneWorker() throws Exception {
    // This also exercises the merge path on machines that support only one worker.
    assertSuccessfulRounds(1, 1);
  }

  @Test(timeout = 30000)
  public void shouldPropagateWorkerFailureWithoutMergingAnyPartialResults() throws Exception {
    assumeTrue("Two workers require at least two processors",
        Runtime.getRuntime().availableProcessors() >= 2);
    try (TinkerGraph graph = TinkerGraph.open()) {
      graph.addVertex(T.id, 0);
      graph.addVertex(T.id, 1);
      final FailedRoundProgram program = new FailedRoundProgram();
      try {
        graph.compute().workers(2).program(program).submit().get(10, TimeUnit.SECONDS);
        fail("The worker failure must reach the caller");
      } catch (ExecutionException exception) {
        Throwable cause = exception;
        while (cause != null && cause != program.failure) {
          cause = cause.getCause();
        }
        assertSame("The original worker failure must propagate", program.failure, cause);
      }
      assertEquals("No reducer may run for a failed round", 0, program.merges.get());
      assertEquals(0L, program.sharedMemory.<BulkSet<String>>get(RoundProgram.BULK).longSize());
      assertTrue(program.sharedMemory.<Map<String, Integer>>get(RoundProgram.COUNTS).isEmpty());
    }
  }

  @Test(timeout = 30000)
  public void shouldReduceSubgraphPlaceholdersWhenVertexProgramStrategyRunsFirst()
      throws Exception {
    final SubgraphStrategy subgraph = SubgraphStrategy.build()
        .checkAdjacentVertices(false)
        .edges(or(has("weight", 0.4d).hasLabel("created"), has("weight", 1.0d).hasLabel("created")))
        .vertices(has("name", P.within("josh", "lop", "ripple")))
        .create();
    try (TinkerGraph graph = TinkerFactory.createModern();
        GraphTraversalSource g = graph.traversal();
        GraphTraversalSource sg = new TinkerGraphNoStrategyComputerProvider().traversal(graph)
            .withComputer(Computer.compute().workers(1)).withStrategies(subgraph)) {
      final Object josh = g.V().has("name", "josh").id().next();
      assertEquals(2L, countWithVertexProgramFirst(sg.V(josh).out().count(), subgraph));
      assertEquals(0L, countWithVertexProgramFirst(sg.V(josh).in().count(), subgraph));
      assertEquals(2L, countWithVertexProgramFirst(sg.V(josh).bothE().count(), subgraph));
      assertEquals(2L, countWithVertexProgramFirst(sg.V(josh).both().count(), subgraph));
    }
  }

  private static long countWithVertexProgramFirst(final Traversal<?, Long> count,
      final SubgraphStrategy subgraph) {
    final Traversal.Admin<?, Long> traversal = count.asAdmin();
    final VertexProgramStrategy vertexProgram =
        traversal.getStrategies().getStrategy(VertexProgramStrategy.class).orElseThrow();
    final List<TraversalStrategy<?>> ordered = new ArrayList<>(traversal.getStrategies().toList());
    assertTrue("The outer traversal must have SubgraphStrategy", ordered.contains(subgraph));

    // Wrap the traversal first so the subgraph rewrite can create a placeholder in the program.
    ordered.remove(vertexProgram);
    ordered.add(ordered.indexOf(subgraph), vertexProgram);
    traversal.setStrategies(new OrderedStrategies(ordered));

    final List<TraversalStrategy<?>> actual = traversal.getStrategies().toList();
    final int programIndex = actual.indexOf(vertexProgram);
    assertTrue("The outer traversal must apply VertexProgramStrategy before SubgraphStrategy",
        programIndex >= 0 && programIndex < actual.indexOf(subgraph));
    return traversal.next();
  }

  private static class OrderedStrategies extends DefaultTraversalStrategies {

    private OrderedStrategies(final List<TraversalStrategy<?>> ordered) {
      // Insert in order without sorting the outer strategies again.
      traversalStrategies.addAll(ordered);
    }
  }

  private void assertSuccessfulRounds(final int workers, final int vertices) throws Exception {
    assumeTrue("Requested workers must be supported by the machine",
        Runtime.getRuntime().availableProcessors() >= workers);
    try (TinkerGraph graph = TinkerGraph.open()) {
      for (int i = 0; i < vertices; i++) {
        graph.addVertex();
      }
      final RoundProgram program = new RoundProgram(workers, vertices);
      final ComputerResult result = graph.compute().workers(workers).program(program)
          .submit().get(10, TimeUnit.SECONDS);
      program.assertValues(result.memory(), vertices * 6);
      assertEquals(1, result.memory().getIteration());
      assertEquals("Each populated worker merges two keys in each of two rounds",
          vertices * 4, program.merges.get());
    }
  }

  private static class RoundProgram extends StaticVertexProgram<Object> {

    private static final String BULK = "bulk";
    private static final String COUNTS = "counts";
    private final int workers;
    private final int vertices;
    private final CyclicBarrier startBarrier;
    private final AtomicInteger finishedWorkers = new AtomicInteger();
    final AtomicInteger merges = new AtomicInteger();
    private Thread coordinator;
    Memory sharedMemory;

    private RoundProgram(final int workers, final int vertices) {
      this.workers = workers;
      this.vertices = vertices;
      this.startBarrier = new CyclicBarrier(workers);
    }

    @Override
    public void setup(final Memory memory) {
      this.coordinator = Thread.currentThread();
      this.sharedMemory = memory;
      memory.set(BULK, new BulkSet<String>());
      memory.set(COUNTS, new HashMap<String, Integer>());
    }

    @Override
    public void workerIterationStart(final Memory memory) {
      try {
        // Force distinct worker tasks to enter the round together, including empty partitions.
        // No worker waits for a merge, since merges happen only after every task returns.
        this.startBarrier.await(5, TimeUnit.SECONDS);
      } catch (Exception exception) {
        throw new IllegalStateException("Workers did not enter the round together", exception);
      }
      assertValues(memory, this.vertices * 3 * memory.getIteration());
    }

    @Override
    public void execute(final Vertex vertex, final Messenger<Object> messenger,
        final Memory memory) {
      assertValues(memory, this.vertices * 3 * memory.getIteration());
      final BulkSet<String> contribution = new BulkSet<>();
      contribution.add("item", 3);
      memory.add(BULK, contribution);
      memory.add(COUNTS, new HashMap<>(Map.of("item", 3)));
    }

    @Override
    public void workerIterationEnd(final Memory memory) {
      // Broadcast reads must still see the previous round even after this worker has added values.
      assertValues(memory, this.vertices * 3 * memory.getIteration());
      this.finishedWorkers.incrementAndGet();
    }

    @Override
    public boolean terminate(final Memory memory) {
      assertSame(this.coordinator, Thread.currentThread());
      assertEquals(this.workers, this.finishedWorkers.get());
      assertValues(memory, this.vertices * 3 * (memory.getIteration() + 1));
      this.finishedWorkers.set(0);
      return memory.getIteration() == 1;
    }

    @Override
    public Set<MemoryComputeKey> getMemoryComputeKeys() {
      return new HashSet<>(Arrays.asList(
          MemoryComputeKey.of(BULK,
              checkedReducer((BulkSet<String> left, BulkSet<String> right) -> {
                left.addAll(right);
                return left;
              }), true, false),
          MemoryComputeKey.of(COUNTS,
              checkedReducer((Map<String, Integer> left, Map<String, Integer> right) -> {
                right.forEach((key, value) -> left.merge(key, value, Integer::sum));
                return left;
              }), true, false)));
    }

    private <A> BinaryOperator<A> checkedReducer(final BinaryOperator<A> reducer) {
      return (left, right) -> {
        this.merges.incrementAndGet();
        assertMergeAllowed();
        return reducer.apply(left, right);
      };
    }

    void assertMergeAllowed() {
      // A merge must run on the coordinator, after all end callbacks, not on a finishing worker.
      assertSame("Shared reducers must run on the coordinator", this.coordinator,
          Thread.currentThread());
      assertEquals("Every worker must finish before shared memory changes",
          this.workers, this.finishedWorkers.get());
    }

    void assertValues(final Memory memory, final int expected) {
      final BulkSet<String> bulk = memory.get(BULK);
      final Map<String, Integer> counts = memory.get(COUNTS);
      assertEquals(expected, bulk.longSize());
      assertEquals(expected, bulk.get("item"));
      assertEquals(expected, counts.getOrDefault("item", 0).intValue());
    }

    @Override
    public Set<MessageScope> getMessageScopes(final Memory memory) {
      return Collections.emptySet();
    }

    @Override
    public GraphComputer.ResultGraph getPreferredResultGraph() {
      return GraphComputer.ResultGraph.ORIGINAL;
    }

    @Override
    public GraphComputer.Persist getPreferredPersist() {
      return GraphComputer.Persist.NOTHING;
    }
  }

  private static final class FailedRoundProgram extends RoundProgram {

    private final IllegalStateException failure = new IllegalStateException("Worker failed");
    private final CountDownLatch successfulWorkerEnded = new CountDownLatch(1);

    private FailedRoundProgram() {
      super(2, 2);
    }

    @Override
    public void execute(final Vertex vertex, final Messenger<Object> messenger,
        final Memory memory) {
      super.execute(vertex, messenger, memory);
      if (vertex.id().equals(1)) {
        try {
          // Let a successful sibling finish its callbacks before this worker fails.
          assertTrue("The successful worker must finish",
              this.successfulWorkerEnded.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException exception) {
          Thread.currentThread().interrupt();
          throw new IllegalStateException(exception);
        }
        throw this.failure;
      }
    }

    @Override
    public void workerIterationEnd(final Memory memory) {
      super.workerIterationEnd(memory);
      this.successfulWorkerEnded.countDown();
    }

    @Override
    void assertMergeAllowed() {
      fail("A failed round must not merge any worker memory");
    }
  }
}
