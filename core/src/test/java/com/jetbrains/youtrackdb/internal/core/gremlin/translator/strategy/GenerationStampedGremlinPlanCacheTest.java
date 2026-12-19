package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.cache.Cache;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.SequentialTest;
import com.jetbrains.youtrackdb.internal.core.command.BasicCommandContext;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.gremlin.GraphBaseTest;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBTransaction;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.MixedQueryOwnerStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.YTDBMatchPlanStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.GremlinToMatchStrategy.CacheScope;
import com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.HasStep;
import org.apache.tinkerpop.gremlin.structure.T;
import org.junit.Test;
import org.junit.experimental.categories.Category;

/** Deterministic two-map generation races and explicit ownership tests. */
public class GenerationStampedGremlinPlanCacheTest extends GraphBaseTest {

  @org.junit.Rule
  public final com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.ForceMatchTranslationRule forceMatch =
      new com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.ForceMatchTranslationRule();

  /** Another session misses both maps after advance, before clear, and after late old insertion. */
  @Test
  public void advanceBeforeClearAndLatePublicationMissInBothMaps() throws Exception {
    var advanced = new CountDownLatch(1);
    var clear = new CountDownLatch(1);
    var cache = new GremlinPlanCache(8, () -> {
      advanced.countDown();
      await(clear);
    });
    var db = graphSession();
    var generation = cache.getGeneration();
    var plan = plan(db);
    cache.putInternal("physical", plan, db, new CacheScope(generation, true, db));
    cache.putTranslationInternal(translationKey, new GremlinTranslationTemplate.Decline(), db,
        new CacheScope(generation, true, db));
    var failure = new AtomicReference<Throwable>();
    var invalidator = new Thread(() -> {
      try {
        cache.invalidate();
      } catch (Throwable t) {
        failure.set(t);
      }
    });
    invalidator.start();
    try {
      await(advanced);
      try (var other = openDatabase()) {
        other.activateOnCurrentThread();
        assertMisses(cache, other);
        cache.putInternal("physical", plan(other), other, new CacheScope(generation, true, other));
        cache.putTranslationInternal(translationKey, new GremlinTranslationTemplate.Decline(),
            other, new CacheScope(generation, true, other));
        assertMisses(cache, other);
      }
    } finally {
      clear.countDown();
      invalidator.join(10_000);
      db.activateOnCurrentThread();
    }
    assertThat(invalidator.isAlive()).isFalse();
    assertThat(failure.get()).isNull();
    assertMisses(cache, db);
    cache.putInternal("physical", plan, db, new CacheScope(generation, true, db));
    cache.putTranslationInternal(translationKey, new GremlinTranslationTemplate.Decline(), db,
        new CacheScope(generation, true, db));
    assertMisses(cache, db);
    // Fresh builds publish current entries after stale publications remove their own holders.
    cache.putInternal("physical", plan, db, new CacheScope(cache.getGeneration(), true, db));
    var fresh = cache.peekStored("physical");
    var decline = new GremlinTranslationTemplate.Decline();
    cache.putTranslationInternal(translationKey, decline, db,
        new CacheScope(cache.getGeneration(), true, db));
    assertThat(cache.templateInternal("physical", db)).isSameAs(fresh);
    assertThat(cache.getTranslationInternal(translationKey, db)).isSameAs(decline);
  }

  /** A delayed old publisher cannot replace either newer entry with the same key. */
  @Test
  public void newerPhysicalAndTranslationPublicationsSurviveOldBuilds() {
    var cache = new GremlinPlanCache(8);
    var db = graphSession();
    var old = cache.getGeneration();
    var plan = plan(db);
    cache.invalidate();
    cache.putInternal("physical", plan, db, new CacheScope(cache.getGeneration(), true, db));
    var fresh = cache.peekStored("physical");
    var decline = new GremlinTranslationTemplate.Decline();
    cache.putTranslationInternal(translationKey, decline, db,
        new CacheScope(cache.getGeneration(), true, db));
    cache.putInternal("physical", plan, db, new CacheScope(old, true, db));
    cache.putTranslationInternal(translationKey, new GremlinTranslationTemplate.Decline(), db,
        new CacheScope(old, true, db));
    assertThat(cache.peekStored("physical")).isSameAs(fresh);
    assertThat(cache.getTranslationInternal(translationKey, db)).isSameAs(decline);
  }

  /** Real index invalidation makes an injected late decline miss and the next walk replace it. */
  @Test
  public void staleDeclineAfterIndexCreationIsReevaluated() {
    session.createVertexClass("Person").createProperty("name",
        com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.STRING);
    graph.addVertex(T.label, "Person", "name", "Alice");
    graph.tx().commit();
    var db = graphSession();
    db.getConfiguration().setValue(GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED,
        true);
    var cache = GremlinPlanCache.instance(db);
    var key = GremlinStepWalker.extractShape(
        graph.traversal().V().hasLabel("Person").has("name", "Alice").asAdmin(), db).key();
    var old = cache.getGeneration();
    graph.tx().commit();
    session.activateOnCurrentThread();
    session.execute("CREATE INDEX Person_name ON Person (name) NOTUNIQUE").close();
    db = graphSession();
    assertThat(cache.getGeneration()).isGreaterThan(old);
    cache.putTranslationInternal(key, new GremlinTranslationTemplate.Decline(), db,
        new CacheScope(old, true, db));
    assertThat(
        cache.getTranslationInternal(key, db, new CacheScope(cache.getGeneration(), true, db)))
        .isNull();
    var traversal = graph.traversal().V().hasLabel("Person").has("name", "Alice").asAdmin();
    GremlinToMatchStrategy.instance().apply(traversal);
    assertThat(traversal.getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
    assertThat(traversal.toList()).hasSize(1);
    assertThat(
        cache.getTranslationInternal(key, db, new CacheScope(cache.getGeneration(), true, db)))
        .isInstanceOf(GremlinTranslationTemplate.Translate.class);
  }

  /** Shape extraction reads schema before harvesting predicates. DDL during that harvest keeps g0. */
  @Test
  public void invalidationDuringShapeExtractionUsesTheGenerationCapturedBeforeItsMetadataRead() {
    graph.addVertex(T.label, "Person", "name", "Alice");
    graph.tx().commit();
    var db = enabledSession();
    var cache = GremlinPlanCache.instance(db);
    var before = cache.getGeneration();
    var traversal = graph.traversal().V().has("name", "Alice").asAdmin();
    var key = GremlinStepWalker.extractShape(traversal, db).key();
    var has = spy((HasStep<?>) traversal.getSteps().get(1));
    var reads = new AtomicInteger();
    doAnswer(call -> {
      var containers = call.callRealMethod();
      // Admission reads first. The second read is in shape extraction, after schema capture.
      if (reads.incrementAndGet() == 2) {
        cache.invalidate();
      }
      return containers;
    }).when(has).getHasContainers();
    traversal.removeStep(1);
    traversal.addStep(1, has);
    new GremlinToMatchStrategy(GremlinToMatchTranslator::translate, (s, translation, scope) -> {
      assertThat(scope.generation).isEqualTo(before);
      return GremlinToMatchStrategy.buildPlanEntry(s, translation, scope);
    }, true).apply(traversal);
    assertThat(reads.get()).isGreaterThanOrEqualTo(2);
    assertThat(cache.getGeneration()).isGreaterThan(before);
    assertThat(traversal.getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
    assertThat(
        cache.getTranslationInternal(key, db, new CacheScope(cache.getGeneration(), true, db)))
        .isNull();
  }

  /** Invalidation inside the walker stamps both late publications with the original generation. */
  @Test
  public void invalidationBeforeWalkingCannotRestampPhysicalOrTranslationPublication() {
    graph.addVertex(T.label, "Person", "name", "Alice");
    graph.tx().commit();
    var db = enabledSession();
    var cache = GremlinPlanCache.instance(db);
    var traversal = graph.traversal().V().has("name", "Alice").asAdmin();
    var key = GremlinStepWalker.extractShape(traversal, db).key();
    var strategy = new GremlinToMatchStrategy(t -> {
      cache.invalidate();
      return GremlinToMatchTranslator.translate(t);
    }, GremlinToMatchStrategy::buildPlanEntry, true);
    strategy.apply(traversal);
    assertThat(traversal.getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
    var boundary = (YTDBMatchPlanStep<?, ?>) traversal.getStartStep();
    var privatePlan = boundary.getPlan();
    assertThat(
        cache.getTranslationInternal(key, db, new CacheScope(cache.getGeneration(), true, db)))
        .isNull();
    assertThat(traversal.toList()).hasSize(1);
    assertThat(boundary.getPlan()).isSameAs(privatePlan);
  }

  /** Recognition of physical ownership never restamps the translation publication after DDL. */
  @Test
  public void invalidationAfterPhysicalOwnershipLeavesTranslationStale() {
    graph.addVertex(T.label, "Person", "name", "Alice");
    graph.tx().commit();
    var db = enabledSession();
    var cache = GremlinPlanCache.instance(db);
    var traversal = graph.traversal().V().has("name", "Alice").asAdmin();
    var key = GremlinStepWalker.extractShape(traversal, db).key();
    var strategy = new GremlinToMatchStrategy(GremlinToMatchTranslator::translate,
        (s, translation, scope) -> {
          var template = GremlinToMatchStrategy.buildPlanEntry(s, translation, scope);
          assertThat(template.sharedPlanTemplate).isTrue();
          cache.invalidate();
          return template;
        }, true);
    strategy.apply(traversal);
    assertThat(traversal.getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
    assertThat(
        cache.getTranslationInternal(key, db, new CacheScope(cache.getGeneration(), true, db)))
        .isNull();
    assertThat(traversal.toList()).hasSize(1);
  }

  /** Decision 22 rejects a newer physical holder and keeps the old walk private after DDL. */
  @Test
  public void oldWalkUsingAnotherSessionsFreshPhysicalEntryKeepsItsOwnStamp() {
    graph.addVertex(T.label, "Person", "name", "Alice");
    graph.tx().commit();
    var db = enabledSession();
    var cache = GremlinPlanCache.instance(db);
    var traversal = graph.traversal().V().has("name", "Alice").asAdmin();
    var key = GremlinStepWalker.extractShape(traversal, db).key();
    var fresh = new AtomicReference<GremlinPlanCache.Entry<InternalExecutionPlan>>();
    var physicalKey = new AtomicReference<String>();
    var strategy = new GremlinToMatchStrategy(t -> {
      var translation = GremlinToMatchTranslator.translate(t);
      physicalKey
          .set(GremlinPlanFingerprint.fingerprint(translation.inputs(), translation.shaping()));
      cache.invalidate();
      try (var other = openDatabase()) {
        other.activateOnCurrentThread();
        fresh.set(GremlinToMatchStrategy.buildPlanEntry(other, translation,
            new CacheScope(cache.getGeneration(), true, other)));
      } finally {
        db.activateOnCurrentThread();
      }
      return translation;
    }, GremlinToMatchStrategy::buildPlanEntry, true);
    var hits = cache.getHits();
    strategy.apply(traversal);
    // Approved captured-generation policy trades cross-generation reuse for a private rebuild.
    assertThat(cache.getHits()).isEqualTo(hits);
    var boundary = (YTDBMatchPlanStep<?, ?>) traversal.getStartStep();
    var privatePlan = boundary.getPlan();
    assertThat(privatePlan).isNotSameAs(fresh.get().value);
    assertThat(
        cache.getTranslationInternal(key, db, new CacheScope(cache.getGeneration(), true, db)))
        .isNull();
    assertThat(traversal.toList()).hasSize(1);
    assertThat(boundary.getPlan()).isSameAs(privatePlan);
    assertThat(
        cache.peekEntry(physicalKey.get(), db, new CacheScope(cache.getGeneration(), true, db)))
        .isSameAs(fresh.get());
  }

  /** A newer shared holder cannot publish a translation for bindings captured before invalidation. */
  @Test
  public void newerSharedHolderCannotPublishTranslationForOlderWalk() {
    graph.addVertex(T.label, "Person", "name", "Alice");
    graph.addVertex(T.label, "Person", "name", "Bob");
    graph.tx().commit();
    var nativeRows = graph.traversal().withoutStrategies(GremlinToMatchStrategy.class)
        .V().has("name", "Alice").toList();
    assertThat(nativeRows).hasSize(1);
    var db = enabledSession();
    var cache = GremlinPlanCache.instance(db);
    cache.invalidate();
    var captured = cache.getGeneration();
    var traversal = graph.traversal().V().has("name", "Alice").asAdmin();
    var key = GremlinStepWalker.extractShape(traversal, db).key();
    var builder = mock(GremlinToMatchStrategy.MatchPlanBuilder.class);
    when(builder.buildPlanEntry(any(), any(), any())).thenAnswer(invocation -> {
      GremlinToMatchStrategy.CacheScope scope = invocation.getArgument(2);
      assertThat(scope.eligible).isTrue();
      assertThat(scope.generation).isEqualTo(captured);
      cache.invalidate();
      GremlinToMatchTranslator.TranslationResult translation = invocation.getArgument(1);
      var newer = GremlinToMatchStrategy.buildPlanEntry(db, translation,
          new CacheScope(cache.getGeneration(), true, db));
      assertThat(newer.generation).isGreaterThan(scope.generation);
      var fingerprint = GremlinPlanFingerprint.fingerprint(translation.inputs(),
          translation.shaping());
      assertThat(cache.peekEntry(fingerprint, db, new CacheScope(cache.getGeneration(), true, db)))
          .isSameAs(newer);
      return newer;
    });
    var publications = new AtomicInteger();
    // Stale stores remove themselves, so a cache miss alone cannot detect a publication attempt.
    cache.afterTranslationPublication = publications::incrementAndGet;
    try {
      new GremlinToMatchStrategy(GremlinToMatchTranslator::translate, builder, true)
          .apply(traversal);
      assertThat(traversal.getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
      assertThat(traversal.toList()).containsExactlyElementsOf(nativeRows);
      assertThat(publications.get()).isZero();
      assertThat(cache.containsTranslation(key)).isFalse();
      assertThat(
          cache.getTranslationInternal(key, db, new CacheScope(cache.getGeneration(), true, db)))
          .isNull();
    } finally {
      cache.afterTranslationPublication = null;
    }
  }

  /** A fixture private plan sharing a physical key does not become a lazy shared boundary. */
  @Test
  public void keyEqualityDoesNotConferSharedOwnership() {
    graph.addVertex(T.label, "Person", "name", "Alice");
    graph.tx().commit();
    var db = enabledSession();
    var cache = GremlinPlanCache.instance(db);
    var translation = GremlinToMatchTranslator.translate(
        graph.traversal().V().has("name", "Alice").asAdmin());
    var scope = new CacheScope(cache.getGeneration(), true, db);
    var shared = GremlinToMatchStrategy.buildPlanEntry(db, translation, scope);
    assertThat(shared.sharedPlanTemplate).isTrue();
    var privatePlan = shared.value.copy(new BasicCommandContext(db));
    var traversal = graph.traversal().V().has("name", "Alice").asAdmin();
    var key = GremlinStepWalker.extractShape(traversal, db).key();
    new GremlinToMatchStrategy(t -> translation,
        (s, tr, access) -> GremlinPlanCache.Entry.owned(privatePlan, access.generation), true)
        .apply(traversal);
    assertThat(cache.containsTranslation(key)).isFalse();
    var boundary = (YTDBMatchPlanStep<?, ?>) traversal.getStartStep();
    assertThat(boundary.getPlan()).isSameAs(privatePlan);
    assertThat(traversal.toList()).hasSize(1);
    assertThat(boundary.getPlan()).isSameAs(privatePlan);
  }

  /** A timeout configuration change advances before lookup and invalidates both maps. */
  @Test
  public void changedTimeoutRejectsPhysicalAndTranslationTemplates() {
    var db = graphSession();
    var previous = db.getConfiguration().getValueAsLong(GlobalConfiguration.COMMAND_TIMEOUT);
    var cache = new GremlinPlanCache(8);
    var generation = cache.getGeneration();
    cache.putInternal("physical", plan(db), db, new CacheScope(generation, true, db));
    cache.putTranslationInternal(translationKey, new GremlinTranslationTemplate.Decline(), db,
        new CacheScope(generation, true, db));
    db.getConfiguration().setValue(GlobalConfiguration.COMMAND_TIMEOUT, previous + 1);
    try {
      assertThat(cache.templateInternal("physical", db)).isNull();
      assertThat(cache.getGeneration()).isGreaterThan(generation);
      assertThat(cache.getTranslationInternal(translationKey, db)).isNull();
    } finally {
      db.getConfiguration().setValue(GlobalConfiguration.COMMAND_TIMEOUT, previous);
    }
  }

  /** Disabled maps and null arguments do not publish or count, and non-cacheable plans stay private. */
  @Test
  public void disabledAndRefusedPublicationsHaveNoSharedProvenance() {
    var db = graphSession();
    var disabled = new GremlinPlanCache(0);
    var plan = plan(db);
    disabled.putInternal("p", plan, db, new CacheScope(0, true, db));
    assertThat(disabled.templateInternal("p", db)).isNull();
    disabled.putTranslationInternal(translationKey, new GremlinTranslationTemplate.Decline(), db,
        new CacheScope(0, true, db));
    assertThat(disabled.getTranslationInternal(translationKey, db)).isNull();
    assertThat(disabled.containsTranslation(translationKey)).isFalse();
    assertThat(disabled.getMisses()).isZero();
    var cache = new GremlinPlanCache(8);
    cache.putInternal(null, plan, db, new CacheScope(0, true, db));
    assertThat(cache.size()).isZero();
    assertThat(cache.templateInternal(null, db)).isNull();
    assertThat(
        cache.getTranslationInternal(null, db, new CacheScope(cache.getGeneration(), true, db)))
        .isNull();
    cache.putTranslationInternal(null, new GremlinTranslationTemplate.Decline(), db,
        new CacheScope(0, true, db));
    var refused = mock(InternalExecutionPlan.class);
    cache.putInternal("refused", refused, db, new CacheScope(0, true, db));
    assertThat(cache.peekStored("refused")).isNull();
    assertThat(GremlinPlanCache.template(null, db)).isNull();
    assertThat(GremlinPlanCache.template("p", null)).isNull();
    assertThat(GremlinPlanCache.get(null, new BasicCommandContext(db), db)).isNull();
    assertThat(GremlinPlanCache.get("p", new BasicCommandContext(db), null)).isNull();
    assertThat(GremlinPlanCache.getTranslation(null, db)).isNull();
    assertThat(GremlinPlanCache.getTranslation("t", null)).isNull();
    GremlinPlanCache.putTranslation(null, new GremlinTranslationTemplate.Decline(), db,
        new CacheScope(0, true, db));
    GremlinPlanCache.putTranslation(translationKey, null, db, new CacheScope(0, true, db));
    GremlinPlanCache.putTranslation(translationKey, new GremlinTranslationTemplate.Decline(), null,
        null);
  }

  /** Creation and rebuild completion reject interval plans in both Gremlin maps and SQL. */
  @Test
  public void fillCompletionClearsAllThreePlanCachePaths() {
    var clazz = session.createVertexClass("FilledCache");
    clazz.createProperty("k",
        com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.INTEGER);
    graph.addVertex(T.label, "FilledCache", "k", 1);
    graph.tx().commit();
    var db = session;
    var cache = GremlinPlanCache.instance(db);
    var sqlCache = db.getSharedContext().getYqlExecutionPlanCache();
    var listener = new com.jetbrains.youtrackdb.internal.common.listener.ProgressListener() {
      public void onBegin(Object task, long total, Object metadata) {
      }

      public boolean onProgress(Object task, long count, float percent) {
        return true;
      }

      public void onCompletition(DatabaseSessionEmbedded filling, Object task, boolean success) {
        if (!success) {
          return;
        }
        sqlCache.getInternal("sql", new BasicCommandContext(db), db);
        cache.prepare(db);
        var generation = cache.getGeneration();
        var sqlGeneration = sqlCache.getGeneration();
        cache.planEntry("physical", db, new CacheScope(generation, true, db));
        var template = mock(InternalExecutionPlan.class);
        when(template.canBeCached()).thenReturn(true);
        when(template.copy(any())).thenReturn(template);
        cache.putInternal("physical", template, db,
            new CacheScope(cache.getGeneration(), true, db));
        cache.putTranslationInternal(translationKey, new GremlinTranslationTemplate.Decline(), db,
            new CacheScope(cache.getGeneration(), true, db));
        sqlCache.putInternal("sql", template, db, sqlCache.getGeneration(), null);
        assertThat(cache.templateInternal("physical", db)).isNotNull();
        assertThat(cache.getTranslationInternal(translationKey, db)).isNotNull();
        assertThat(sqlCache.getInternal("sql", new BasicCommandContext(db), db)).isNotNull();
      }
    };
    var index = db.getSharedContext().getIndexManager().createIndex(db, "FilledCache.k",
        "NOTUNIQUE", new com.jetbrains.youtrackdb.internal.core.index.PropertyIndexDefinition(
            "FilledCache", "k",
            com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal.INTEGER),
        clazz.getCollectionIds(), listener, java.util.Map.of());
    assertMisses(cache, db);
    assertThat(sqlCache.getInternal("sql", new BasicCommandContext(db), db)).isNull();
    index.rebuild(db, listener);
    assertMisses(cache, db);
    assertThat(sqlCache.getInternal("sql", new BasicCommandContext(db), db)).isNull();
  }

  private void assertMisses(GremlinPlanCache cache, DatabaseSessionEmbedded db) {
    assertThat(cache.peekStored("physical")).isNull();
    assertThat(cache.contains("physical")).isFalse();
    assertThat(cache.templateInternal("physical", db)).isNull();
    assertThat(cache.getInternal("physical", new BasicCommandContext(db), db)).isNull();
    assertThat(cache.containsTranslation(translationKey)).isFalse();
    assertThat(cache.getTranslationInternal(translationKey, db)).isNull();
  }

  private static final GremlinShapeKey translationKey =
      new GremlinShapeKey(new Object[] {"translation"});

  private static InternalExecutionPlan plan(DatabaseSessionEmbedded db) {
    var plan = mock(InternalExecutionPlan.class);
    when(plan.canBeCached()).thenReturn(true);
    when(plan.copy(any())).thenAnswer(invocation -> {
      var copy = mock(InternalExecutionPlan.class);
      when(copy.getContext()).thenReturn(invocation.getArgument(0));
      return copy;
    });
    return plan;
  }

  @Test
  @Category(SequentialTest.class)
  public void orderedPartialGenerationIsPinnedBeforeLookup() throws Exception {
    var db = seedOrderedOptional();
    var cache = GremlinPlanCache.instance(db);
    try (var warmup = generatedOptional(1); var stale = generatedOptional(2)) {
      assertOrderedPartialRows(warmup, "visited");
      var residents = translationResidents(cache);
      assertThat(residents).hasSize(1);
      long generation = cache.getGeneration();
      long hits = cache.getTranslationHits();
      long misses = cache.getTranslationMisses();
      try (var work = GremlinTranslationMetrics.observeWork(stage -> {
        if (stage == GremlinTranslationMetrics.Work.LOOKUP) {
          assertThat(cache.getGeneration()).isEqualTo(generation);
          cache.invalidate();
        }
      })) {
        stale.asAdmin().applyStrategies();
      }
      assertThat(cache.getGeneration()).isGreaterThan(generation);
      assertThat(cache.getTranslationHits()).isEqualTo(hits);
      assertThat(cache.getTranslationMisses()).isEqualTo(misses + 1);
      assertThat(residents).isEmpty();
      assertOrderedPartialRows(stale, "decoy");
    }
  }

  @Test
  @Category(SequentialTest.class)
  public void orderedWarmPartialClosesRejectedCopyAndRebuildsWithFreshBindings() throws Exception {
    var db = seedOrderedOptional();
    var cache = GremlinPlanCache.instance(db);
    try (var warmup = generatedOptional(1); var stale = generatedOptional(2)) {
      assertOrderedPartialRows(warmup, "visited");
      var residents = translationResidents(cache);
      assertThat(residents).hasSize(1);
      var entry = residents.entrySet().iterator().next();
      var candidate = (GremlinTranslationTemplate.Candidate) entry.getValue().value;
      var translation = candidate.translation();
      var template = spy(translation.planTemplate());
      var rejected = new AtomicReference<InternalExecutionPlan>();
      doAnswer(call -> {
        cache.invalidate();
        var copy = spy((InternalExecutionPlan) call.callRealMethod());
        rejected.set(copy);
        return copy;
      }).when(template).copy(any());
      // Keep the real plan and shaping. Observe the copy made from the warm holder.
      cache.putTranslationInternal(entry.getKey(),
          new GremlinTranslationTemplate.Candidate(candidate.extent(), candidate.reason(),
              new GremlinTranslationTemplate.Translate(template, translation.boundaryAlias(),
                  translation.outputType(), translation.returnClass(), translation.shaping(),
                  translation.bindingCount(), translation.hasContributions(),
                  translation.decision())),
          db, cache.getGeneration());
      long hits = cache.getTranslationHits();
      stale.asAdmin().applyStrategies();
      assertThat(cache.getTranslationHits()).isEqualTo(hits + 1);
      assertThat(residents).isEmpty();
      assertThat(rejected.get()).isNotNull();
      verify(rejected.get()).close();
      verify(rejected.get(), never()).start();
      assertThat(((YTDBMatchPlanStep<?, ?>) stale.asAdmin().getStartStep()).getPlan())
          .isNotSameAs(rejected.get());
      assertOrderedPartialRows(stale, "decoy");
      verify(rejected.get()).close();
      verify(template, never()).close();
    }
  }

  @Test
  @Category(SequentialTest.class)
  public void orderedColdPublicationLoserExecutesWithoutReplacingNewerResident() throws Exception {
    var db = seedOrderedOptional();
    var cache = GremlinPlanCache.instance(db);
    var residents = translationResidents(cache);
    var winner = new AtomicReference<GremlinPlanCache.Entry<GremlinTranslationTemplate>>();
    try (var stale = generatedOptional(1); var current = generatedOptional(2);
        var next = generatedOptional(1)) {
      long generation = cache.getGeneration();
      cache.afterTranslationPublication = () -> {
        cache.afterTranslationPublication = null;
        assertThat(residents).hasSize(1);
        assertThat(residents.values().iterator().next().generation).isEqualTo(generation);
        cache.invalidate();
        current.asAdmin().applyStrategies();
        assertThat(residents).hasSize(1);
        winner.set(residents.values().iterator().next());
        assertThat(winner.get().generation).isGreaterThan(generation);
      };
      stale.asAdmin().applyStrategies();
      assertThat(winner.get()).isNotNull();
      assertThat(residents.values()).containsExactly(winner.get());
      assertOrderedPartialRows(stale, "visited");
      assertOrderedPartialRows(current, "decoy");
      long hits = cache.getTranslationHits();
      assertOrderedPartialRows(next, "visited");
      assertThat(cache.getTranslationHits()).isEqualTo(hits + 1);
      assertThat(residents.values()).containsExactly(winner.get());
    } finally {
      cache.afterTranslationPublication = null;
    }
  }

  private DatabaseSessionEmbedded seedOrderedOptional() {
    var db = graphSession();
    db.createVertexClass("GenerationStart");
    db.createVertexClass("GenerationTarget");
    db.createEdgeClass("generationLink");
    db.createEdgeClass("generationVisit");
    var first = graph.addVertex(T.label, "GenerationStart", "rank", 1);
    var second = graph.addVertex(T.label, "GenerationStart", "rank", 2);
    var target = graph.addVertex(T.label, "GenerationTarget", "name", "target");
    var visit = graph.addVertex(T.label, "GenerationTarget", "name", "visited");
    var decoy = graph.addVertex(T.label, "GenerationTarget", "name", "decoy");
    first.addEdge("generationLink", target);
    second.addEdge("generationLink", decoy);
    target.addEdge("generationVisit", visit);
    graph.tx().commit();
    var session = graphSession();
    assertThat(session.getTxSchemaState()).isNull();
    assertThat(session.getConfiguration().getValueAsBoolean(
        GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED)).isTrue();
    assertThat(session.getConfiguration().getValueAsBoolean(
        GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_PARTIAL_ENABLED)).isTrue();
    return session;
  }

  private GraphTraversal<?, String> generatedOptional(int rank) {
    return graph.traversal().V().hasLabel("GenerationStart").has("rank", rank)
        .out("generationLink").optional(__.out("generationVisit").hasLabel("GenerationTarget"))
        .values("name");
  }

  private static void assertOrderedPartialRows(GraphTraversal<?, String> query, String name) {
    if (!query.asAdmin().isLocked()) {
      query.asAdmin().applyStrategies();
    }
    assertThat(query.asAdmin().getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
    assertThat(query.asAdmin().getEndStep()).isInstanceOf(MixedQueryOwnerStep.class);
    assertThat(query.toList()).containsExactly(name);
  }

  // Observe the actual key and identity holder without exposing the map in production.
  @SuppressWarnings("unchecked")
  private static Map<Object, GremlinPlanCache.Entry<GremlinTranslationTemplate>>
      translationResidents(GremlinPlanCache cache) throws ReflectiveOperationException {
    var field = GremlinPlanCache.class.getDeclaredField("translationCache");
    field.setAccessible(true);
    return ((Cache<Object, GremlinPlanCache.Entry<GremlinTranslationTemplate>>) field.get(cache))
        .asMap();
  }

  private DatabaseSessionEmbedded enabledSession() {
    var db = graphSession();
    db.getConfiguration().setValue(GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED,
        true);
    return db;
  }

  private DatabaseSessionEmbedded graphSession() {
    var tx = (YTDBTransaction) graph.tx();
    tx.readWrite();
    return tx.getDatabaseSession();
  }

  private static void await(CountDownLatch latch) {
    try {
      assertThat(latch.await(10, TimeUnit.SECONDS)).as("race participant must make progress")
          .isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }
}
