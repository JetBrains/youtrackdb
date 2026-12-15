package com.jetbrains.youtrackdb.internal.core.gremlin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

import com.jetbrains.youtrackdb.internal.core.db.record.record.Entity;
import java.lang.management.ManagementFactory;
import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import org.apache.tinkerpop.gremlin.structure.Edge;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.junit.Test;

public class YTDBElementEntityHolderTest extends GraphBaseTest {

  @Test
  public void projectionEntitiesAreCollectibleWhileWorkerThreadRemainsAlive() throws Exception {
    createProjectionFixture();
    var workerReady = new CountDownLatch(1);
    var releaseWorker = new CountDownLatch(1);
    var references = new AtomicReference<List<WeakReference<Entity>>>();
    var workerFailure = new AtomicReference<Throwable>();

    var worker = new Thread(() -> {
      try {
        references.set(loadProjectionEntitiesWithoutKeepingWrappers());
      } catch (Throwable failure) {
        workerFailure.set(failure);
        return;
      } finally {
        workerReady.countDown();
      }
      await(releaseWorker);
    });
    worker.start();

    try {
      assertTrue(workerReady.await(10, TimeUnit.SECONDS));
      assertNull(workerFailure.get());
      awaitCollection(references.get());
    } finally {
      stopWorker(worker, releaseWorker);
    }
  }

  @Test
  public void liveProjectionWrapperRetainsAndReusesItsValidEntity() {
    createVertexFixture();
    var wrapper = projectedVertex();
    var entity = ((YTDBElementImpl) wrapper).getRawEntity();
    var entityReference = new WeakReference<>(entity);
    entity = null;

    var collectionWitness = collectionWitness();
    awaitCollection(List.of(collectionWitness));

    assertNotNull(entityReference.get());
    assertSame(entityReference.get(), ((YTDBElementImpl) wrapper).getRawEntity());
    graph.tx().rollback();
  }

  @Test
  public void sharedProjectionWrapperUsesDifferentEntitiesOnDifferentThreads() throws Exception {
    createVertexFixture();
    var wrapper = projectedVertex();
    graph.tx().rollback();

    var workersReady = new CountDownLatch(2);
    var releaseWorkers = new CountDownLatch(1);
    var executor = readerPool(2);
    var results = new ExecutorCompletionService<Entity>(executor);
    try {
      for (int i = 0; i < 2; i++) {
        results.submit(() -> loadEntityAfterRelease(wrapper, workersReady, releaseWorkers));
      }
      assertTrue(workersReady.await(10, TimeUnit.SECONDS));
      releaseWorkers.countDown();
      assertNotSame(nextResult(results), nextResult(results));
      assertEquals(2, holderCount(holders((YTDBElementImpl) wrapper)));
    } finally {
      releaseWorkers.countDown();
      stopReaders(executor);
    }
  }

  @Test
  public void projectionWrapperReloadsAfterCommitAndRollback() {
    createVertexFixture();
    var wrapper = projectedVertex();

    var beforeCommit = ((YTDBElementImpl) wrapper).getRawEntity();
    graph.tx().commit();
    wrapper.label();
    var afterCommit = ((YTDBElementImpl) wrapper).getRawEntity();
    assertNotSame(beforeCommit, afterCommit);

    graph.tx().rollback();
    wrapper.label();
    var afterRollback = ((YTDBElementImpl) wrapper).getRawEntity();
    assertNotSame(afterCommit, afterRollback);
    graph.tx().rollback();
  }

  @Test
  public void projectionWrapperPreservesMutationAcrossRepeatedAccess() {
    createVertexFixture();
    var wrapper = projectedVertex();

    wrapper.property("value", "changed");
    assertEquals("changed", wrapper.value("value"));
    assertSame(
        ((YTDBElementImpl) wrapper).getRawEntity(),
        ((YTDBElementImpl) wrapper).getRawEntity());
    graph.tx().commit();

    assertEquals("changed", wrapper.value("value"));
    graph.tx().rollback();
  }

  @Test
  public void projectionWrapperReloadsForSuspendedTransaction() {
    createVertexFixture();
    var wrapper = projectedVertex();
    var outerEntity = ((YTDBElementImpl) wrapper).getRawEntity();

    var innerEntity = graph.withSuspendedTransaction(() -> {
      wrapper.label();
      var entity = ((YTDBElementImpl) wrapper).getRawEntity();
      graph.tx().rollback();
      return entity;
    });

    assertNotSame(outerEntity, innerEntity);
    assertSame(outerEntity, ((YTDBElementImpl) wrapper).getRawEntity());
    graph.tx().rollback();
  }

  @Test
  public void fullRecordWrapperKeepsDirectEntityPath() throws Exception {
    createVertexFixture();
    var wrapper = (YTDBElementImpl) graph.traversal().yql("SELECT FROM HolderVertex").next();
    var fastPathEntity = fastPathEntityField().get(wrapper);

    assertNotNull(fastPathEntity);
    assertSame(fastPathEntity, wrapper.getRawEntity());
    assertNull(holderInfrastructureField().get(wrapper));
    graph.tx().rollback();
  }

  @Test
  public void queuedObsoleteOwnersAreRemovedInBatchesWithoutEvictingLiveHolder() throws Exception {
    createVertexFixture();
    var wrapper = (YTDBElementImpl) projectedVertex();
    var entity = wrapper.getRawEntity();
    var holders = holders(wrapper);
    var owner = Thread.currentThread();
    var live = holders.find(owner, owner.threadId());
    assertNotNull(live);

    var unusedEntity = mock(Entity.class);
    for (int i = 0; i < 40; i++) {
      var obsolete = new Thread();
      var holder = holders.add(obsolete, obsolete.threadId(), unusedEntity);
      // Explicit enqueue simulates collection without a GC or a running obsolete thread.
      assertTrue(holder.enqueue());
      Reference.reachabilityFence(obsolete);
    }

    assertEquals(41, holderCount(holders));
    for (int remaining : new int[] {25, 9, 1, 1}) {
      assertSame(entity, wrapper.getRawEntity());
      assertSame(live, holders.find(owner, owner.threadId()));
      assertEquals(remaining, holderCount(holders));
    }
    graph.tx().rollback();
  }

  @Test
  public void matchingIdentifierWithDifferentOwnerUsesFirstReadInsteadOfWrongEntity()
      throws Exception {
    createVertexFixture();
    var wrapper = (YTDBElementImpl) projectedVertex();
    var holders = installEmptyHolders(wrapper);
    var id = Thread.currentThread().threadId();
    var obsolete = new Thread();
    // Use a different record that passes the binding check in the current session.
    var wrongWrapper = (YTDBElementImpl) graph.addVertex(T.label, "HolderVertex", "value", "wrong");
    var wrongEntity = wrongWrapper.getRawEntity();
    assertFalse(wrongEntity.isNotBound(wrongWrapper.getGraph().tx().getDatabaseSession()));
    var oldHolder = holders.add(obsolete, id, wrongEntity);

    var loaded = wrapper.getRawEntity();

    assertNotSame(wrongEntity, loaded);
    assertEquals("original", loaded.getProperty("value"));
    assertSame(loaded, wrapper.getRawEntity());
    assertSame(oldHolder, holders.find(obsolete, id));
    assertEquals(2, holderCount(holders));
    graph.tx().rollback();
  }

  @Test
  public void queuedOldHolderWithReusedIdentifierLeavesReplacementAfterGrowth() throws Exception {
    createVertexFixture();
    var wrapper = (YTDBElementImpl) projectedVertex();
    var holders = installEmptyHolders(wrapper);
    var owner = Thread.currentThread();
    var id = owner.threadId();
    var obsolete = new Thread();
    var unusedEntity = mock(Entity.class);
    var oldHolder = holders.add(obsolete, id, unusedEntity);
    var loaded = wrapper.getRawEntity();
    var replacement = holders.find(owner, id);
    assertNotNull(replacement);

    // Resize with three same-ID holders and unlink the oldest from the resulting chain.
    var neighbour = new Thread();
    var neighbourHolder = holders.add(neighbour, id, unusedEntity);
    var otherOwners = new ArrayList<Thread>();
    for (int i = 0; i < 16; i++) {
      var otherOwner = new Thread();
      otherOwners.add(otherOwner);
      holders.add(otherOwner, otherOwner.threadId(), unusedEntity);
    }
    assertSame(oldHolder, holders.find(obsolete, id));
    assertTrue(oldHolder.enqueue());
    Reference.reachabilityFence(obsolete);

    assertSame(loaded, wrapper.getRawEntity());
    assertSame(replacement, holders.find(owner, id));
    assertSame(neighbourHolder, holders.find(neighbour, id));
    assertEquals(18, holderCount(holders));
    Reference.reachabilityFence(otherOwners);
    graph.tx().rollback();
  }

  @Test
  public void concurrentFirstReadsGrowTheTableWhileWarmReadersKeepTheirEntities()
      throws Exception {
    createVertexFixture();
    var wrapper = (YTDBElementImpl) projectedVertex();
    graph.tx().rollback();

    var holders = installEmptyHolders(wrapper);
    int initialCapacity = buckets(holders).length();
    int warmReaders = 2;
    int newReaders = 34;
    int readerCount = warmReaders + newReaders;
    var start = new CyclicBarrier(readerCount);
    var firstReads = new CountDownLatch(newReaders);
    var allFirstReads = new CyclicBarrier(readerCount);
    var executor = readerPool(readerCount);
    var results = new ExecutorCompletionService<Entity>(executor);
    try {
      for (int i = 0; i < readerCount; i++) {
        boolean warm = i < warmReaders;
        results.submit(() -> readDuringGrowth(wrapper, warm, start, firstReads, allFirstReads));
      }
      var entities = Collections.newSetFromMap(new IdentityHashMap<Entity, Boolean>());
      for (int i = 0; i < readerCount; i++) {
        assertTrue("Each thread must resolve its own entity", entities.add(nextResult(results)));
      }
      assertTrue("Concurrent first reads must grow the table",
          buckets(holders).length() > initialCapacity);
      assertEquals(readerCount, holderCount(holders));
    } finally {
      stopReaders(executor);
    }
  }

  @Test
  public void validHolderReadFinishesWhileFirstReaderWaitsToAddAndDoubleTheTable()
      throws Exception {
    createVertexFixture();
    var wrapper = (YTDBElementImpl) projectedVertex();
    graph.tx().rollback();

    var holders = installEmptyHolders(wrapper);
    int initialCapacity = buckets(holders).length();
    var retainedOwners = new ArrayList<Thread>();
    var unusedEntity = mock(Entity.class);
    // Leave one slot for the warm reader so the next add must double the table.
    for (int i = 1; i < initialCapacity; i++) {
      var owner = new Thread();
      retainedOwners.add(owner);
      holders.add(owner, owner.threadId(), unusedEntity);
    }

    var ready = new CompletableFuture<Entity>();
    var readNow = new CountDownLatch(1);
    var writerThread = new AtomicReference<Thread>();
    var executor = readerPool(2);
    try {
      var warm = executor.submit(() -> readWhenWriterIsBlocked(wrapper, ready, readNow));
      var warmEntity = result(ready);

      Future<Entity> writer;
      synchronized (holders) {
        writer = executor.submit(() -> {
          writerThread.set(Thread.currentThread());
          graph.tx().open();
          try {
            var entity = wrapper.getRawEntity();
            assertEquals("original", entity.getProperty("value"));
            return entity;
          } finally {
            graph.tx().rollback();
          }
        });
        awaitBlockedAdd(holders, writerThread, writer);
        readNow.countDown();
        assertSame(warmEntity, result(warm));
      }
      assertNotSame(warmEntity, result(writer));
      assertEquals(initialCapacity * 2, buckets(holders).length());
    } finally {
      readNow.countDown();
      stopReaders(executor);
      Reference.reachabilityFence(retainedOwners);
    }
  }

  private Entity readDuringGrowth(YTDBElementImpl wrapper, boolean warm, CyclicBarrier start,
      CountDownLatch firstReads, CyclicBarrier allFirstReads) throws Exception {
    graph.tx().open();
    try {
      var entity = warm ? wrapper.getRawEntity() : null;
      start.await(10, TimeUnit.SECONDS);
      if (warm) {
        do {
          assertSame(entity, wrapper.getRawEntity());
        } while (!firstReads.await(0, TimeUnit.SECONDS));
      } else {
        entity = wrapper.getRawEntity();
        firstReads.countDown();
      }

      var owner = Thread.currentThread();
      var holders = holders(wrapper);
      var holder = holders.find(owner, owner.threadId());
      assertNotNull(holder);
      allFirstReads.await(10, TimeUnit.SECONDS);
      assertEquals("original", entity.getProperty("value"));
      for (int i = 0; i < 64; i++) {
        assertSame(entity, wrapper.getRawEntity());
        assertSame(holder, holders.find(owner, owner.threadId()));
      }
      return entity;
    } finally {
      graph.tx().rollback();
    }
  }

  private Entity readWhenWriterIsBlocked(YTDBElementImpl wrapper, CompletableFuture<Entity> ready,
      CountDownLatch readNow) {
    try {
      graph.tx().open();
      try {
        var entity = wrapper.getRawEntity();
        ready.complete(entity);
        await(readNow);
        assertSame(entity, wrapper.getRawEntity());
        assertEquals("original", entity.getProperty("value"));
        return entity;
      } finally {
        graph.tx().rollback();
      }
    } catch (Throwable failure) {
      ready.completeExceptionally(failure);
      throw failure;
    }
  }

  private static void awaitBlockedAdd(ElementEntityHolders holders,
      AtomicReference<Thread> writerThread, Future<Entity> writer) throws Exception {
    var threads = ManagementFactory.getThreadMXBean();
    var monitorId = System.identityHashCode(holders);
    var testThreadId = Thread.currentThread().threadId();
    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    do {
      if (writer.isDone()) {
        result(writer);
        throw new AssertionError("First read finished without waiting to add its holder");
      }
      var thread = writerThread.get();
      if (thread != null) {
        var info = threads.getThreadInfo(thread.threadId(), 1);
        if (info != null && info.getThreadState() == Thread.State.BLOCKED
            && info.getLockOwnerId() == testThreadId
            && info.getLockInfo().getIdentityHashCode() == monitorId) {
          assertEquals("add", info.getStackTrace()[0].getMethodName());
          return;
        }
      }
      Thread.sleep(1);
    } while (System.nanoTime() - deadline < 0);
    throw new AssertionError("First reader did not reach the holder table monitor");
  }

  private static ExecutorService readerPool(int readers) {
    // Even a stranded worker must not keep the test JVM alive after bounded teardown.
    return Executors.newFixedThreadPool(readers, Thread.ofPlatform().daemon().factory());
  }

  private static void stopReaders(ExecutorService executor) throws InterruptedException {
    executor.shutdownNow();
    assertTrue("Readers did not stop", executor.awaitTermination(10, TimeUnit.SECONDS));
  }

  private static Entity nextResult(ExecutorCompletionService<Entity> results) throws Exception {
    // Take whichever read finishes first so a failed cold reader is not hidden by a warm wait.
    var completed = results.poll(20, TimeUnit.SECONDS);
    assertNotNull("No reader finished within the deadline", completed);
    return result(completed);
  }

  private static Entity result(Future<Entity> future) throws Exception {
    try {
      return future.get(10, TimeUnit.SECONDS);
    } catch (ExecutionException failure) {
      if (failure.getCause() instanceof Exception cause) {
        throw cause;
      }
      throw (Error) failure.getCause();
    }
  }

  private List<WeakReference<Entity>> loadProjectionEntitiesWithoutKeepingWrappers() {
    var vertex = projectedVertex();
    var edge = projectedEdge();
    assertEquals("HolderVertex", vertex.label());
    assertEquals("HolderEdge", edge.label());

    var references = List.of(
        new WeakReference<>(((YTDBElementImpl) vertex).getRawEntity()),
        new WeakReference<>(((YTDBElementImpl) edge).getRawEntity()));
    graph.tx().rollback();
    return references;
  }

  private Entity loadEntityAfterRelease(
      Vertex wrapper, CountDownLatch workersReady, CountDownLatch releaseWorkers) {
    workersReady.countDown();
    await(releaseWorkers);
    try {
      wrapper.label();
      return ((YTDBElementImpl) wrapper).getRawEntity();
    } finally {
      graph.tx().rollback();
    }
  }

  private void createProjectionFixture() {
    session.getSchema().createVertexClass("HolderVertex");
    session.getSchema().createEdgeClass("HolderEdge");
    var first = graph.addVertex(T.label, "HolderVertex", "value", "first");
    var second = graph.addVertex(T.label, "HolderVertex", "value", "second");
    first.addEdge("HolderEdge", second);
    graph.tx().commit();
  }

  private void createVertexFixture() {
    session.getSchema().createVertexClass("HolderVertex");
    graph.addVertex(T.label, "HolderVertex", "value", "original");
    graph.tx().commit();
  }

  private Vertex projectedVertex() {
    return (Vertex) singleProjection("SELECT @rid AS rid FROM HolderVertex").get("rid");
  }

  private Edge projectedEdge() {
    return (Edge) singleProjection("SELECT @rid AS rid FROM HolderEdge").get("rid");
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> singleProjection(String query) {
    return (Map<String, Object>) graph.traversal().yql(query).next();
  }

  private static WeakReference<Object> collectionWitness() {
    return new WeakReference<>(new Object());
  }

  private static void awaitCollection(List<? extends WeakReference<?>> references) {
    for (var attempt = 0; attempt < 100; attempt++) {
      if (references.stream().allMatch(reference -> reference.get() == null)) {
        return;
      }

      System.gc();
      var pressure = new byte[1024 * 1024];
      pressure[0] = 1;
    }

    assertTrue(
        "The garbage collector did not collect all observed objects",
        references.stream().allMatch(reference -> reference.get() == null));
  }

  private static void await(CountDownLatch latch) {
    try {
      assertTrue(latch.await(20, TimeUnit.SECONDS));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError(interrupted);
    }
  }

  private static void stopWorker(Thread worker, CountDownLatch releaseWorker) {
    releaseWorker.countDown();
    var interrupted = joinWorker(worker);
    if (worker.isAlive()) {
      worker.interrupt();
      interrupted |= joinWorker(worker);
    }
    if (interrupted) {
      Thread.currentThread().interrupt();
    }
    assertFalse(worker.isAlive());
  }

  private static boolean joinWorker(Thread worker) {
    try {
      worker.join(10_000);
      return false;
    } catch (InterruptedException interrupted) {
      return true;
    }
  }

  private static Field fastPathEntityField() throws Exception {
    var field = YTDBElementImpl.class.getDeclaredField("fastPathEntity");
    field.setAccessible(true);
    return field;
  }

  private static Field holderInfrastructureField() throws Exception {
    var field = YTDBElementImpl.class.getDeclaredField("holderInfrastructure");
    field.setAccessible(true);
    return field;
  }

  private static ElementEntityHolders installEmptyHolders(YTDBElementImpl wrapper)
      throws Exception {
    var holders = new ElementEntityHolders();
    holderInfrastructureField().set(wrapper, holders);
    return holders;
  }

  private static ElementEntityHolders holders(YTDBElementImpl wrapper) throws Exception {
    return (ElementEntityHolders) holderInfrastructureField().get(wrapper);
  }

  private static AtomicReferenceArray<?> buckets(ElementEntityHolders holders) throws Exception {
    var field = ElementEntityHolders.class.getDeclaredField("buckets");
    field.setAccessible(true);
    return (AtomicReferenceArray<?>) field.get(holders);
  }

  private static int holderCount(ElementEntityHolders holders) throws Exception {
    var buckets = buckets(holders);
    int count = 0;
    for (int i = 0; i < buckets.length(); i++) {
      var node = buckets.get(i);
      if (node != null) {
        var next = node.getClass().getDeclaredField("next");
        next.setAccessible(true);
        while (node != null) {
          count++;
          node = next.get(node);
        }
      }
    }
    return count;
  }
}
