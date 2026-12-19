package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.DbTestBase;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.BoundaryOutputType;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.ResultShaping;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.GremlinToMatchStrategy.CacheScope;
import com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.PlainPlanDecision;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.junit.Test;

public class GremlinListShareLimitTest extends DbTestBase {

  @Test
  public void eachMapRefusesAtItsShareAndReleasesPlacesAfterEvictionAndInvalidation() {
    for (int capacity : new int[] {100, 10, 9, 1, 0}) {
      var cache = new GremlinPlanCache(capacity);
      int limit = capacity / 10;
      var scope = scope(cache, session);
      for (int i = 0; i < limit; i++) {
        publish(cache, "list" + i, session, scope, true);
        assertCounts(cache, i + 1);
      }
      var refused = publish(cache, "excess", session, scope, true);
      verify(refused, never()).copy(any());
      assertResident(cache, "excess", false);
      assertCounts(cache, limit);
      publish(cache, "ordinary", session, scope, false);
      assertResident(cache, "ordinary", capacity > 0);
      assertCounts(cache, limit);

      for (int i = 0; i < capacity * 4; i++) {
        publish(cache, "evict" + i, session, scope, false);
        assertReconciled(cache);
      }
      assertCounts(cache, 0);
      publish(cache, "afterEviction", session, scope, true);
      assertResident(cache, "afterEviction", limit > 0);
      assertCounts(cache, Math.min(1, limit));
      cache.onFunctionLibraryUpdate(session, databaseName);
      assertCounts(cache, 0);
      publish(cache, "afterMetadata", session, scope(cache, session), true);
      assertResident(cache, "afterMetadata", limit > 0);
      assertCounts(cache, Math.min(1, limit));

      var config = session.getConfiguration();
      var timeout = config.getValueAsLong(GlobalConfiguration.COMMAND_TIMEOUT);
      var override = config.setValue(GlobalConfiguration.COMMAND_TIMEOUT, timeout + 1);
      try {
        cache.prepare(session);
        assertCounts(cache, 0);
        publish(cache, "afterTimeout", session, scope(cache, session), true);
        assertResident(cache, "afterTimeout", limit > 0);
        assertCounts(cache, Math.min(1, limit));
      } finally {
        config.setValue(GlobalConfiguration.COMMAND_TIMEOUT, override);
      }
    }
  }

  @Test
  public void replacementsAtFullShareKeepOnePlaceAndLateUpdatesDoNotDebitTheStoredHolder() {
    var cache = new GremlinPlanCache(10);
    var original = scope(cache, session);
    publish(cache, "same", session, original, true);
    var oldPlan = cache.peekStored("same");
    var oldTranslation = cache.getTranslationInternal("same", session, original);
    assertCounts(cache, 1);

    session.getSharedContext().getSchema().forceSnapshot();
    var current = scope(cache, session);
    publish(cache, "same", session, current, true);
    var newPlan = cache.peekStored("same");
    var newTranslation = cache.getTranslationInternal("same", session, current);
    assertThat(newPlan).isNotNull().isNotSameAs(oldPlan);
    assertThat(newTranslation).isNotNull().isNotSameAs(oldTranslation);
    assertCounts(cache, 1);

    publish(cache, "same", session, original, true);
    assertCounts(cache, 1);
    assertThat(cache.peekStored("same")).isSameAs(newPlan);
    assertThat(cache.getTranslationInternal("same", session, current)).isSameAs(newTranslation);
    // This scope passes the view check. The compute callback must return the stored holder.
    publish(cache, "same", session, new CacheScope(current.generation - 1, true, session), true);
    assertCounts(cache, 1);
    assertThat(cache.peekStored("same")).isSameAs(newPlan);
    assertThat(cache.getTranslationInternal("same", session, current)).isSameAs(newTranslation);
  }

  @Test
  public void lateListPlanCannotDisplaceTheCurrentHolderAtEqualGeneration() {
    var cache = new GremlinPlanCache(10);
    var initial = scope(cache, session);
    var currentPublisher = publisherOf(mock(InternalExecutionPlan.class));
    var latePublisher = publisherOf(mock(InternalExecutionPlan.class));
    var holder = new AtomicReference<GremlinPlanCache.Entry<InternalExecutionPlan>>();
    // Copy runs between the outer view check and the map update.
    when(latePublisher.copy(any())).thenAnswer(call -> {
      var refreshed = refreshView(cache, initial);
      cache.putInternal("same", currentPublisher, session, refreshed, true);
      holder.set(cache.peekEntry("same", session, refreshed));
      assertThat(holder.get()).isNotNull();
      return mock(InternalExecutionPlan.class);
    });

    cache.putInternal("same", latePublisher, session, initial, true);

    assertThat(holder.get()).as("plan copy seam ran").isNotNull();
    assertThat(cache.peekEntry("same", session, scope(cache, session)))
        .as("current list plan holder survives").isSameAs(holder.get());
    assertListCount(cache, false, 1);
  }

  @Test
  public void lateListTranslationCannotDisplaceTheCurrentHolderAtEqualGeneration() {
    var cache = new GremlinPlanCache(10);
    var initial = scope(cache, session);
    var currentTemplate = listTemplate(mock(InternalExecutionPlan.class));
    class Key extends RetainedProbeKey {

      private boolean refreshOnHash = true;

      @Override
      public int hashCode() {
        // Compute hashes the key after the outer view check and before the map update.
        if (refreshOnHash) {
          refreshOnHash = false;
          var current = refreshView(cache, initial);
          assertThat(cache.putTranslationInternal(this, currentTemplate, session, current))
              .isSameAs(currentTemplate);
        }
        return 31;
      }
    }
    var key = new Key();

    cache.putTranslationInternal(key, listTemplate(mock(InternalExecutionPlan.class)),
        session, initial);

    assertThat(cache.getTranslationInternal(key, session))
        .as("current list translation survives").isSameAs(currentTemplate);
    assertListCount(cache, true, 1);
  }

  @Test
  public void zeroShareRefusesAListPlanWithoutInspectingOrCopyingIt() {
    var cache = new GremlinPlanCache(9);
    var plan = publisherOf(mock(InternalExecutionPlan.class));

    cache.putInternal("list", plan, session, scope(cache, session), true);

    verifyNoInteractions(plan);
  }

  @Test
  public void zeroShareListTranslationOnlyLooksUpTheResidentTemplate() {
    var cache = new GremlinPlanCache(9);
    var scope = scope(cache, session);
    var list = listTemplate(mock(InternalExecutionPlan.class));
    class Key extends RetainedProbeKey {

      private int hashes;

      @Override
      public int hashCode() {
        hashes++;
        return 31;
      }
    }
    var key = new Key();
    var absent = cache.putTranslationInternal(key, list, session, scope);
    int absentHashes = key.hashes;
    var ordinary = new GremlinTranslationTemplate.Decline();
    cache.putTranslationInternal(key, ordinary, session, scope);
    key.hashes = 0;
    var present = cache.putTranslationInternal(key, list, session, scope);

    assertSoftly(softly -> {
      softly.assertThat(absent).isNull();
      softly.assertThat(present).isSameAs(ordinary);
      // Guava hashes once per lookup. An update would have to hash the key again.
      softly.assertThat(absentHashes).as("hashes for an absent key").isEqualTo(1);
      softly.assertThat(key.hashes).as("hashes for a resident key").isEqualTo(1);
    });
  }

  @Test
  public void staleOwnPublicationsReleaseTheirPlacesBeforeTheParkedClear() throws Exception {
    var advanced = new CountDownLatch(1);
    var clear = new CountDownLatch(1);
    var cache = new GremlinPlanCache(100, () -> {
      advanced.countDown();
      await(clear);
    });
    var stale = scope(cache, session);
    publish(cache, "seed", session, stale, true);
    try (var workers = Executors.newSingleThreadExecutor()) {
      var invalidation = workers.submit(cache::invalidate);
      try {
        await(advanced);
        assertCounts(cache, 1);
        assertResident(cache, "seed", false);
        cache.afterPlanPublication = () -> assertThat(cache.listCount(false)).isEqualTo(2);
        cache.afterTranslationPublication = () -> assertThat(cache.listCount(true)).isEqualTo(2);
        try {
          publish(cache, "stale", session, stale, true);
        } finally {
          cache.afterPlanPublication = null;
          cache.afterTranslationPublication = null;
        }
        assertCounts(cache, 1);
        publish(cache, "fresh", session, scope(cache, session), true);
        assertResident(cache, "fresh", true);
      } finally {
        clear.countDown();
      }
      invalidation.get(10, TimeUnit.SECONDS);
    }
    assertCounts(cache, 0);
  }

  @Test
  public void competingPlanPublishersThatReadTheSameCountFillOnlyOneLastPlace() throws Exception {
    competingPublishersCanFillOnlyOneLastPlace(false);
  }

  @Test
  public void competingTranslationPublishersThatReadTheSameCountFillOnlyOneLastPlace()
      throws Exception {
    competingPublishersCanFillOnlyOneLastPlace(true);
  }

  private void competingPublishersCanFillOnlyOneLastPlace(boolean translation) throws Exception {
    var cache = new GremlinPlanCache(100);
    for (int i = 0; i < 9; i++) {
      publish(cache, "seed" + i, session, scope(cache, session), true);
    }
    assertCounts(cache, 9);
    var bothRead = new CountDownLatch(2);
    cache.afterReadForNewListReservation(translation, count -> {
      assertThat(count).as("count read before either reservation").isEqualTo(9);
      bothRead.countDown();
      await(bothRead);
    });
    // Guava 33.6.0-jre at capacity 100 hashes these keys to locked segments 2 and 0.
    var keys = List.of("last0", "last1");
    try {
      race(2, (worker, db) -> {
        var key = keys.get(worker);
        var copy = mock(InternalExecutionPlan.class);
        if (translation) {
          cache.putTranslationInternal(key, listTemplate(copy), db, scope(cache, db));
        } else {
          cache.putInternal(key, publisherOf(copy), db, scope(cache, db), true);
        }
      });
    } finally {
      cache.afterReadForNewListReservation(translation, null);
    }
    assertThat(bothRead.getCount()).as("both publishers read nine before reserving").isZero();
    assertThat(keys.stream().filter(translation ? cache::containsTranslation : cache::contains)
        .count()).as("new keys resident after contention").isEqualTo(1);
    assertListCount(cache, translation, 10);
    assertListCount(cache, !translation, 9);
  }

  @Test
  public void concurrentReplacementsEvictionsAndClearsSettleWithoutLosingAPlace() throws Exception {
    var cache = new GremlinPlanCache(100);
    race(4, (worker, db) -> {
      for (int i = 0; i < 160; i++) {
        if (worker == 0 && i % 9 == 0) {
          cache.invalidate();
        }
        publish(cache, "list" + i % 12, db, scope(cache, db), true);
        publish(cache, "other" + worker + "-" + i, db, scope(cache, db), false);
      }
    });
    assertReconciled(cache);
    assertThat(cache.residentLists(false)).as("settled physical list residents")
        .isLessThanOrEqualTo(10);
    assertThat(cache.residentLists(true)).as("settled translation list residents")
        .isLessThanOrEqualTo(10);
    cache.invalidate();
    assertCounts(cache, 0);
    publish(cache, "free", session, scope(cache, session), true);
    assertCounts(cache, 1);
    assertResident(cache, "free", true);
  }

  private interface Worker {
    void run(int index, DatabaseSessionEmbedded db);
  }

  private void race(int participants, Worker work) throws Exception {
    var ready = new CountDownLatch(participants);
    var start = new CountDownLatch(1);
    var workers =
        Executors.newFixedThreadPool(participants, Thread.ofPlatform().daemon().factory());
    try {
      var futures = new ArrayList<Future<?>>();
      for (int i = 0; i < participants; i++) {
        int index = i;
        futures.add(workers.submit(() -> {
          try (var db = openDatabase()) {
            ready.countDown();
            await(start);
            work.run(index, db);
          }
        }));
      }
      try {
        await(ready);
      } finally {
        start.countDown();
      }
      for (var future : futures) {
        future.get(30, TimeUnit.SECONDS);
      }
    } finally {
      // Interrupt stalled workers without waiting indefinitely for them to exit.
      workers.shutdownNow();
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      assertThat(latch.await(10, TimeUnit.SECONDS)).as("race participant makes progress").isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  private static InternalExecutionPlan publish(GremlinPlanCache cache, String key,
      DatabaseSessionEmbedded db, CacheScope scope, boolean list) {
    var copy = mock(InternalExecutionPlan.class);
    var plan = publisherOf(copy);
    cache.putInternal(key, plan, db, scope, list);
    cache.putTranslationInternal(key,
        list ? listTemplate(copy) : new GremlinTranslationTemplate.Decline(),
        db, scope);
    return plan;
  }

  private static InternalExecutionPlan publisherOf(InternalExecutionPlan copy) {
    var plan = mock(InternalExecutionPlan.class);
    when(plan.canBeCached()).thenReturn(true);
    when(plan.copy(any())).thenReturn(copy);
    return plan;
  }

  private static GremlinTranslationTemplate.Translate listTemplate(InternalExecutionPlan copy) {
    return new GremlinTranslationTemplate.Translate(copy, "v", BoundaryOutputType.ELEMENT,
        Vertex.class, ResultShaping.NONE, 1, List.of(),
        PlainPlanDecision.rejected(PlainPlanDecision.Reason.START_ACCESS, null),
        -1, null, RuntimeRidStart.forList("v", "V", 0, 2));
  }

  private CacheScope refreshView(GremlinPlanCache cache, CacheScope initial) {
    session.getSharedContext().getSchema().forceSnapshot();
    var current = scope(cache, session);
    assertThat(current.generation).isEqualTo(initial.generation);
    assertThat(current.view).isNotSameAs(initial.view);
    return current;
  }

  private static void assertListCount(GremlinPlanCache cache, boolean translation, int expected) {
    assertThat(cache.residentLists(translation)).as("raw list residents").isEqualTo(expected);
    assertThat(cache.listCount(translation)).as("list reservations match raw residents")
        .isEqualTo(cache.residentLists(translation));
  }

  private static CacheScope scope(GremlinPlanCache cache, DatabaseSessionEmbedded db) {
    return new CacheScope(cache.getGeneration(), true, db);
  }

  private static void assertResident(GremlinPlanCache cache, String key, boolean resident) {
    assertThat(cache.contains(key)).as("physical residency for %s", key).isEqualTo(resident);
    assertThat(cache.containsTranslation(key)).as("translation residency for %s", key)
        .isEqualTo(resident);
  }

  private static void assertCounts(GremlinPlanCache cache, int expected) {
    assertReconciled(cache);
    assertThat(cache.listCount(false)).as("physical list count").isEqualTo(expected);
    assertThat(cache.listCount(true)).as("translation list count").isEqualTo(expected);
  }

  private static void assertReconciled(GremlinPlanCache cache) {
    assertThat(cache.listCount(false)).as("physical count matches raw residents")
        .isEqualTo(cache.residentLists(false));
    assertThat(cache.listCount(true)).as("translation count matches raw residents")
        .isEqualTo(cache.residentLists(true));
  }
}
