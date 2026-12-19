package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.jetbrains.youtrackdb.internal.DbTestBase;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.GremlinToMatchStrategy.CacheScope;
import com.jetbrains.youtrackdb.internal.core.metadata.MetadataDefault;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.ImmutableSchema;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaEmbedded;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaProxy;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaShared;
import com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

public class GremlinCacheSchemaViewTest extends DbTestBase {

  private static final String KEY = "shape";

  @Test
  public void currentPublishesFirstAndOlderPinnedReaderMissesBothMaps() {
    try (var pin = pinReader()) {
      var older = pin.reader();
      var cache = cache();
      changeSchema(older);
      var current = new CacheScope(cache.getGeneration(), true, session);
      var plan = mock(InternalExecutionPlan.class);
      var translation = new GremlinTranslationTemplate.Decline();
      publish(cache, session, current, plan, translation);

      older.activateOnCurrentThread();
      assertMisses(cache, older, "older reader after current publication");

      session.activateOnCurrentThread();
      assertHits(cache, plan, translation);
    }
  }

  @Test
  public void olderPinnedReaderPublishesNothingOnEmptyMapsAndCurrentReaderRecovers() {
    try (var pin = pinReader()) {
      var older = pin.reader();
      var cache = cache();
      changeSchema(older);
      var publications = new AtomicInteger();
      cache.afterPlanPublication = publications::incrementAndGet;
      cache.afterTranslationPublication = publications::incrementAndGet;
      var plan = mock(InternalExecutionPlan.class);
      var translation = new GremlinTranslationTemplate.Decline();
      older.activateOnCurrentThread();
      var stale = new CacheScope(cache.getGeneration(), true, older);
      assertMisses(cache, older, "older reader on empty maps");
      publish(cache, older, stale, plan, translation);
      assertSoftly(softly -> {
        softly.assertThat(cache.size()).as("no stale physical entry").isZero();
        softly.assertThat(cache.containsTranslation(KEY)).as("no stale translation").isFalse();
        softly.assertThat(publications.get()).as("no stale publication attempt").isZero();
      });

      session.activateOnCurrentThread();
      assertMisses(cache, session, "current reader before recovery");
      publish(cache, session, new CacheScope(cache.getGeneration(), true, session), plan,
          translation);
      assertThat(publications.get()).as("both current results published").isEqualTo(2);
      assertHits(cache, plan, translation);
    }
  }

  @Test
  public void unpinnedReaderWithDifferentCommittedDelegateCannotReuseOrPublish() throws Exception {
    var cache = cache();
    var plan = mock(InternalExecutionPlan.class);
    var translation = new GremlinTranslationTemplate.Decline();
    assertThat(session.getMetadata().getPinnedSchemaSnapshot()).isNull();
    publish(cache, session, new CacheScope(cache.getGeneration(), true, session), plan,
        translation);
    assertHits(cache, plan, translation);

    try (var reader = openDatabase()) {
      reader.activateOnCurrentThread();
      var metadata = reader.getMetadata();
      var proxy = metadata.getSchema();
      var field = MetadataDefault.class.getDeclaredField("schema");
      field.setAccessible(true);
      // Model a session whose proxy still points to another committed schema.
      field.set(metadata, new SchemaProxy(new SchemaEmbedded(), reader));
      try {
        assertThat(metadata.getPinnedSchemaSnapshot()).isNull();
        assertThat(GremlinPlanCache.instance(reader)).isSameAs(cache);
        assertMisses(cache, reader, "different committed delegate");

        var publications = new AtomicInteger();
        cache.afterPlanPublication = publications::incrementAndGet;
        cache.afterTranslationPublication = publications::incrementAndGet;
        publish(cache, reader, new CacheScope(cache.getGeneration(), true, reader),
            mock(InternalExecutionPlan.class), new GremlinTranslationTemplate.Decline());
        assertThat(publications.get()).as("no foreign-view publication attempt").isZero();
      } finally {
        cache.afterPlanPublication = null;
        cache.afterTranslationPublication = null;
        field.set(metadata, proxy);
      }
    }
    session.activateOnCurrentThread();
    assertHits(cache, plan, translation);
  }

  @Test
  public void currentReaderReplacesBothOldEntriesAfterSnapshotRefreshWithoutGenerationAdvance() {
    try (var pin = pinReader()) {
      var older = pin.reader();
      var cache = cache();
      var initial = new CacheScope(cache.getGeneration(), true, session);
      assertThat(initial.view)
          .isSameAs(older.getMetadata().getPinnedSchemaSnapshot().viewIdentity());
      publish(cache, session, initial, mock(InternalExecutionPlan.class),
          new GremlinTranslationTemplate.Decline());
      assertThat(cache.contains(KEY)).isTrue();
      assertThat(cache.containsTranslation(KEY)).isTrue();

      var schema = session.getSharedContext().getSchema();
      schema.forceSnapshot();
      var current = new CacheScope(cache.getGeneration(), true, session);
      assertThat(current.generation).isEqualTo(initial.generation);
      assertThat(current.view)
          .isNotSameAs(older.getMetadata().getPinnedSchemaSnapshot().viewIdentity());
      assertMisses(cache, session, "same-generation replacement view");

      var plan = mock(InternalExecutionPlan.class);
      var translation = new GremlinTranslationTemplate.Decline();
      publish(cache, session, current, plan, translation);
      assertHits(cache, plan, translation);
    }
  }

  @Test
  public void currentHitsDoNotEnumerateOrRebuildMetadataWhileAnotherReaderIsPinned()
      throws Exception {
    try (var pin = pinReader()) {
      var cache = cache();
      changeSchema(pin.reader());
      // Observe the real current snapshot on both the session and shared paths.
      var view = spy(session.getMetadata().getImmutableSchemaSnapshot());
      var field = SchemaShared.class.getDeclaredField("snapshot");
      field.setAccessible(true);
      field.set(session.getSharedContext().getSchema(), view);
      var plan = mock(InternalExecutionPlan.class);
      var translation = new GremlinTranslationTemplate.Decline();
      publish(cache, session, new CacheScope(cache.getGeneration(), true, session), plan,
          translation);

      try (var builds = mockConstruction(ImmutableSchema.class)) {
        assertHits(cache, plan, translation);
        verifyNoInteractions(view);
        assertThat(builds.constructed()).as("snapshot rebuilds on hit").isEmpty();
      }
    }
  }

  @Test
  public void unpinnedMissesAndHitsDoNotBuildAnAbsentSnapshot() throws Exception {
    var cache = cache();
    var generation = cache.getGeneration();
    assertThat(session.getMetadata().getPinnedSchemaSnapshot()).isNull();
    var schema = session.getSharedContext().getSchema();
    schema.forceSnapshot();
    var field = SchemaShared.class.getDeclaredField("snapshot");
    field.setAccessible(true);
    assertThat(field.get(schema)).isNull();
    assertThat(cache.getGeneration()).isEqualTo(generation);
    var plan = mock(InternalExecutionPlan.class);
    var translation = new GremlinTranslationTemplate.Decline();

    try (var builds = mockConstruction(ImmutableSchema.class)) {
      assertMisses(cache, session, "absent snapshot");
      assertThat(builds.constructed()).as("snapshot builds on cache misses").isEmpty();

      publish(cache, session, new CacheScope(generation, true, session), plan, translation);
      assertThat(builds.constructed()).as("snapshot builds on cache publication").isEmpty();

      assertHits(cache, plan, translation);
      assertThat(builds.constructed()).as("snapshot builds on cache hits").isEmpty();
    }
  }

  @Test
  public void latePhysicalPublicationCannotDisplaceTheCurrentViewAtEqualGeneration() {
    var cache = cache();
    var initial = new CacheScope(cache.getGeneration(), true, session);
    var currentPlan = mock(InternalExecutionPlan.class);
    var latePublisher = mock(InternalExecutionPlan.class);
    when(latePublisher.canBeCached()).thenReturn(true);
    // Copy runs after the first view check and before the map update.
    when(latePublisher.copy(any())).thenAnswer(call -> {
      var current = refreshView(cache, initial);
      cache.putInternal(KEY, publisherOf(currentPlan), session, current);
      assertThat(cache.templateInternal(KEY, session)).isSameAs(currentPlan);
      return mock(InternalExecutionPlan.class);
    });

    cache.putInternal(KEY, latePublisher, session, initial);

    var hits = cache.getHits();
    assertThat(cache.templateInternal(KEY, session)).as("current physical entry survives")
        .isSameAs(currentPlan);
    assertThat(cache.getHits()).isEqualTo(hits + 1);
  }

  @Test
  public void lateTranslationPublicationCannotDisplaceTheCurrentViewAtEqualGeneration() {
    var cache = cache();
    var initial = new CacheScope(cache.getGeneration(), true, session);
    var currentTranslation = new GremlinTranslationTemplate.Decline();
    class Key extends RetainedProbeKey {

      private boolean refreshOnHash = true;

      @Override
      public int hashCode() {
        // The map hashes the key after the first view check and before locking the update.
        if (refreshOnHash) {
          refreshOnHash = false;
          var current = refreshView(cache, initial);
          assertThat(cache.putTranslationInternal(this, currentTranslation, session, current))
              .isSameAs(currentTranslation);
        }
        return 31;
      }
    }
    var key = new Key();

    cache.putTranslationInternal(key, new GremlinTranslationTemplate.Decline(), session, initial);

    var hits = cache.getTranslationHits();
    assertThat(cache.getTranslationInternal(key, session)).as("current translation entry survives")
        .isSameAs(currentTranslation);
    assertThat(cache.getTranslationHits()).isEqualTo(hits + 1);
  }

  private CacheScope refreshView(GremlinPlanCache cache, CacheScope initial) {
    session.getSharedContext().getSchema().forceSnapshot();
    var current = new CacheScope(cache.getGeneration(), true, session);
    assertThat(current.generation).isEqualTo(initial.generation);
    assertThat(current.view).isNotSameAs(initial.view);
    return current;
  }

  private PinnedReader pinReader() {
    var reader = openDatabase();
    reader.activateOnCurrentThread();
    reader.getMetadata().makeThreadLocalSchemaSnapshot();
    session.activateOnCurrentThread();
    return new PinnedReader(reader);
  }

  private record PinnedReader(DatabaseSessionEmbedded reader) implements AutoCloseable {

    @Override
    public void close() {
      reader.activateOnCurrentThread();
      reader.getMetadata().clearThreadLocalSchemaSnapshot();
      reader.close();
    }
  }

  private GremlinPlanCache cache() {
    var cache = GremlinPlanCache.instance(session);
    cache.prepare(session);
    return cache;
  }

  private void changeSchema(DatabaseSessionEmbedded older) {
    session.activateOnCurrentThread();
    var before = cache().getGeneration();
    session.createVertexClass("NewCacheView");
    assertThat(cache().getGeneration()).isGreaterThan(before);
    assertThat(session.getMetadata().getImmutableSchemaSnapshot().existsClass("NewCacheView"))
        .isTrue();
    assertThat(older.getMetadata().getPinnedSchemaSnapshot().existsClass("NewCacheView")).isFalse();
  }

  private static void publish(GremlinPlanCache cache, DatabaseSessionEmbedded db, CacheScope scope,
      InternalExecutionPlan stored, GremlinTranslationTemplate translation) {
    cache.putInternal(KEY, publisherOf(stored), db, scope);
    cache.putTranslationInternal(KEY, translation, db, scope);
  }

  private static InternalExecutionPlan publisherOf(InternalExecutionPlan stored) {
    var publisher = mock(InternalExecutionPlan.class);
    when(publisher.canBeCached()).thenReturn(true);
    when(publisher.copy(any())).thenReturn(stored);
    return publisher;
  }

  private static void assertMisses(GremlinPlanCache cache, DatabaseSessionEmbedded db,
      String path) {
    var planMisses = cache.getMisses();
    var translationMisses = cache.getTranslationMisses();
    var plan = cache.templateInternal(KEY, db);
    var translation = cache.getTranslationInternal(KEY, db);
    assertSoftly(softly -> {
      softly.assertThat(plan).as("%s: physical miss", path).isNull();
      softly.assertThat(translation).as("%s: translation miss", path).isNull();
      softly.assertThat(cache.getMisses()).as("physical miss counter").isEqualTo(planMisses + 1);
      softly.assertThat(cache.getTranslationMisses()).as("translation miss counter")
          .isEqualTo(translationMisses + 1);
    });
  }

  private void assertHits(GremlinPlanCache cache, InternalExecutionPlan plan,
      GremlinTranslationTemplate translation) {
    var planHits = cache.getHits();
    var translationHits = cache.getTranslationHits();
    var actualPlan = cache.templateInternal(KEY, session);
    var actualTranslation = cache.getTranslationInternal(KEY, session);
    assertSoftly(softly -> {
      softly.assertThat(actualPlan).as("current physical hit").isSameAs(plan);
      softly.assertThat(actualTranslation).as("current translation hit").isSameAs(translation);
      softly.assertThat(cache.getHits()).as("physical hit counter").isEqualTo(planHits + 1);
      softly.assertThat(cache.getTranslationHits()).as("translation hit counter")
          .isEqualTo(translationHits + 1);
    });
  }
}
