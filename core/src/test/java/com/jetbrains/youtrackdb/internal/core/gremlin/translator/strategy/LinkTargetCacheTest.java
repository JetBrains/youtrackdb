package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import static org.assertj.core.api.Assertions.assertThat;

import com.jetbrains.youtrackdb.internal.SequentialTest;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.gremlin.GraphBaseTest;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraph;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraphFactory;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBTransaction;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.YTDBMatchPlanStep;
import com.jetbrains.youtrackdb.internal.core.id.ChangeableRecordId;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass.INDEX_TYPE;
import com.jetbrains.youtrackdb.internal.core.sql.ResolvedOrderByNullsPlacement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.tinkerpop.gremlin.process.traversal.P;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversalSource;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__;
import org.apache.tinkerpop.gremlin.structure.Element;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.structure.util.GraphFactory;
import org.assertj.core.api.SoftAssertions;
import org.junit.Test;
import org.junit.experimental.categories.Category;

@Category(SequentialTest.class)
public class LinkTargetCacheTest extends GraphBaseTest {

  private static final String CONTACT = "JPEmailContact";
  private static final String USER = "JPBaseUser";
  private static final String EMAIL = "emailIdentity";
  private static final String LINK = "user_link";

  private static DatabaseSessionEmbedded db(YTDBGraph graph) {
    var tx = (YTDBTransaction) graph.tx();
    tx.readWrite();
    return tx.getDatabaseSession();
  }

  private record Fixture(Object a, Object b, Object aContact, Object aSecond, Object bContact,
      Object otherEmail, Object unverified, Object edge, Object foreign, Object foreignContact) {
  }

  private Vertex contact(String email, boolean verified) {
    return graph.addVertex(T.label, CONTACT, EMAIL, email, "verified", verified);
  }

  private Fixture seed(boolean indexed) {
    var session = db(graph);
    var type = session.createVertexClass(CONTACT);
    if (indexed) {
      type.createProperty(EMAIL, PropertyType.STRING).createIndex(INDEX_TYPE.NOTUNIQUE);
    }
    session.createVertexClass(USER);
    session.createVertexClass("OtherTarget");
    session.createEdgeClass(LINK);
    var a = graph.addVertex(T.label, USER, "login", "alice");
    var b = graph.addVertex(T.label, USER, "login", "bob");
    var foreign = graph.addVertex(T.label, "OtherTarget");
    var aContact = contact("shared", true);
    var edge = aContact.addEdge(LINK, a);
    aContact.addEdge(LINK, a);
    var aSecond = contact("shared", true);
    aSecond.addEdge(LINK, a);
    var bContact = contact("shared", true);
    bContact.addEdge(LINK, b);
    var otherEmail = contact("other", true);
    otherEmail.addEdge(LINK, a);
    var unverified = contact("shared", false);
    unverified.addEdge(LINK, a);
    var foreignContact = contact("shared", true);
    foreignContact.addEdge(LINK, foreign);
    // Without an index MATCH estimates half the class for a filtered source.
    for (int i = 0; i < 230; i++) {
      contact("unlinked-" + i, true);
    }
    contact("shared", true);
    graph.tx().commit();
    return new Fixture(a.id(), b.id(), aContact.id(), aSecond.id(), bContact.id(),
        otherEmail.id(), unverified.id(), edge.id(), foreign.id(), foreignContact.id());
  }

  private static GraphTraversal<Vertex, Vertex> query(GraphTraversalSource source, String email,
      boolean verified, Object rid) {
    return source.V().has(EMAIL, email).has("verified", verified)
        .where(__.out(LINK).hasId(rid)).hasLabel(CONTACT);
  }

  private static YTDBMatchPlanStep<?, ?> plan(Traversal.Admin<?, ?> traversal) {
    traversal.applyStrategies();
    assertThat(TranslatorEquivalenceSupport.countBoundarySteps(traversal.getSteps())).isOne();
    return (YTDBMatchPlanStep<?, ?>) traversal.getStartStep();
  }

  private static List<Object> ids(List<? extends Element> rows) {
    return rows.stream().map(Element::id).toList();
  }

  private GraphTraversalSource literal(YTDBGraph current) {
    return current.traversal().withStrategies(
        new GremlinToMatchStrategy(GremlinToMatchTranslator::translate));
  }

  @Test
  public void eachValueRebindsAndWarmTraversalsKeepSeparateRows() throws Exception {
    var f = seed(true);
    var source = graph.traversal();
    var cache = GremlinPlanCache.instance(db(graph));
    var builds = new AtomicInteger();
    cache.beforeUncachedPlanning = (inputs, context) -> builds.incrementAndGet();
    try {
      var cold = query(source, "shared", true, f.a()).asAdmin();
      var template = plan(cold).getPlan();
      assertThat(template.prettyPrint(0, 2)).contains(CONTACT + "." + EMAIL);
      assertThat(ids(cold.toList())).containsExactlyInAnyOrder(f.aContact(), f.aSecond());
      var hits = cache.getTranslationHits();
      var misses = cache.getTranslationMisses();
      var physicalHits = cache.getHits();
      var physicalMisses = cache.getMisses();
      var changedId = query(source, "shared", true, f.b()).asAdmin();
      assertThat(plan(changedId).getPlan()).isSameAs(template);
      assertThat(ids(changedId.toList())).containsExactly(f.bContact());
      assertThat(cache.getTranslationHits()).isEqualTo(hits + 1);
      assertThat(cache.getTranslationMisses()).isEqualTo(misses);
      assertThat(cache.getHits()).isEqualTo(physicalHits);
      assertThat(cache.getMisses()).isEqualTo(physicalMisses);
      assertThat(builds.get()).isOne();

      var changedText = query(source, "other", true, f.a()).asAdmin();
      var changedFlag = query(source, "shared", false, f.a()).asAdmin();
      assertThat(plan(changedText).getPlan()).isSameAs(template);
      assertThat(plan(changedFlag).getPlan()).isSameAs(template);
      assertThat(changedText.hasNext()).isTrue();
      assertThat(changedFlag.hasNext()).isTrue();
      assertThat(ids(changedFlag.toList())).containsExactly(f.unverified());
      assertThat(ids(changedText.toList())).containsExactly(f.otherEmail());

      try (var first = query(source, "shared", true, f.a()).asAdmin();
          var second = query(source, "shared", true, f.b()).asAdmin()) {
        assertThat(plan(first).getPlan()).isSameAs(template);
        assertThat(plan(second).getPlan()).isSameAs(template);
        // hasNext opens each execution and may prefetch a row. The first still has a second row.
        assertThat(first.hasNext()).isTrue();
        assertThat(second.hasNext()).isTrue();
        assertThat(ids(second.toList())).containsExactly(f.bContact());
        assertThat(ids(first.toList())).containsExactlyInAnyOrder(f.aContact(), f.aSecond());
      }
    } finally {
      cache.beforeUncachedPlanning = null;
    }
  }

  @Test
  public void physicalCacheAndLiteralScanRecognizeTheSameFixedEnd() {
    var f = seed(false);
    var source =
        graph.traversal().withStrategies(GremlinToMatchStrategy.withTranslationCache(false));
    var cache = GremlinPlanCache.instance(db(graph));
    var cold = query(source, "shared", true, f.a()).asAdmin();
    var literal = query(literal(graph), "shared", true, f.a()).asAdmin();
    var template = plan(cold).getPlan();
    assertThat(plan(literal).getPlan().getSteps().stream()
        .map(step -> step.getClass().getSimpleName())).as("literal scan")
        .contains("KnownEndpointExistsStep");
    assertThat(template.getSteps().stream().map(step -> step.getClass().getSimpleName()))
        .as("bound scan").contains("KnownEndpointExistsStep");
    assertThat(ids(cold.toList())).isEqualTo(ids(literal.toList()));
    var hits = cache.getHits();
    var warm = query(source, "shared", true, f.b()).asAdmin();
    assertThat(plan(warm).getPlan()).isSameAs(template);
    assertThat(cache.getHits()).isEqualTo(hits + 1);
    assertThat(ids(warm.toList())).containsExactly(f.bContact());
  }

  @Test
  public void warmBoundAndUncachedLiteralAgreeOnTargetVariantsAndNativeOrder() {
    var f = seed(false);
    var source = graph.traversal();
    var support = new TranslatorEquivalenceSupport(() -> db(graph));
    support.assertEquivalent("readable target with repeated links",
        TranslatorEquivalenceSupport.Recognition.RECOGNIZED,
        TranslatorEquivalenceSupport.Cardinality.NON_EMPTY,
        rows -> rows.stream().map(row -> ((Element) row).id().toString()).toList(),
        () -> query(source, "shared", true, f.a()));
    var a = (RID) f.a();
    var missing = new RecordId(a.getCollectionId(), Long.MAX_VALUE);
    var cache = GremlinPlanCache.instance(db(graph));
    for (var rid : List.of(f.a(), missing, f.foreign(), f.edge(), f.b())) {
      var hits = cache.getTranslationHits();
      var rows = compareRoutes(source, literal(graph), rid);
      if (rid.equals(f.foreign())) {
        assertThat(cache.getTranslationHits()).isEqualTo(hits + 1);
        assertThat(rows).containsExactly(f.foreignContact());
      }
    }
    source.withoutStrategies(GremlinToMatchStrategy.class).V(f.b()).next().remove();
    compareRoutes(source, literal(graph), f.b());
  }

  private static List<Object> compareRoutes(GraphTraversalSource source,
      GraphTraversalSource literal, Object rid) {
    var bound = query(source, "shared", true, rid).asAdmin();
    var reference = query(literal, "shared", true, rid).asAdmin();
    plan(bound);
    plan(reference);
    var rows = ids(bound.toList());
    assertThat(rows).isEqualTo(ids(reference.toList()));
    return rows;
  }

  @Test
  public void mutableOperandIsSnapshottedOnColdAndWarmStrategies() {
    var f = seed(false);
    for (var source : List.of(literal(graph), graph.traversal(), graph.traversal())) {
      var a = (RID) f.a();
      var b = (RID) f.b();
      var operand = new ChangeableRecordId(a.getCollectionId(), a.getCollectionPosition());
      var traversal = query(source, "shared", true, operand).asAdmin();
      plan(traversal);
      operand.setCollectionAndPosition(b.getCollectionId(), b.getCollectionPosition());
      assertThat(ids(traversal.toList())).containsExactlyInAnyOrder(f.aContact(), f.aSecond());
    }
  }

  @Test
  public void emptyPlansAreNotPublishedAndNewRowsAreVisible() {
    var session = db(graph);
    session.createVertexClass(CONTACT);
    session.createVertexClass(USER);
    session.createEdgeClass(LINK);
    var user = graph.addVertex(T.label, USER);
    graph.tx().commit();
    var cache = GremlinPlanCache.instance(db(graph));
    var source = graph.traversal();
    for (int i = 0; i < 2; i++) {
      var empty = query(source, "shared", true, user.id()).asAdmin();
      assertThat(plan(empty).getPlan().canBeCached()).isFalse();
      assertThat(empty.toList()).isEmpty();
      assertThat(cache.size()).isZero();
    }
    var row = contact("shared", true);
    row.addEdge(LINK, user);
    graph.tx().commit();
    assertThat(ids(query(source, "shared", true, user.id()).toList())).containsExactly(row.id());
  }

  @Test
  public void blankLinkLabelsDeclineSeparatelyForEachLiteralTarget() throws Exception {
    var f = seed(false);
    var source = graph.traversal();
    var cache = GremlinPlanCache.instance(db(graph));
    var counters = new SoftAssertions();
    for (var labels : List.of(new String[] {" "}, new String[] {LINK, " "})) {
      for (var rid : List.of(f.a(), f.b())) {
        var hits = cache.getTranslationHits();
        var misses = cache.getTranslationMisses();
        try (var traversal = source.V().where(__.out(labels).hasId(rid)).hasLabel(CONTACT)) {
          var admin = traversal.asAdmin();
          admin.applyStrategies();
          assertThat(TranslatorEquivalenceSupport.countBoundarySteps(admin.getSteps())).isZero();
          counters.assertThat(cache.getTranslationMisses())
              .as("translation misses for labels %s, target %s", List.of(labels), rid)
              .isEqualTo(misses + 1);
          counters.assertThat(cache.getTranslationHits())
              .as("translation hits for labels %s, target %s", List.of(labels), rid)
              .isEqualTo(hits);
        }
      }
    }
    counters.assertAll();
  }

  @Test
  public void rejectedOperandsAndChildPositionsKeepTheirLiteralKeys() throws Exception {
    var f = seed(false);
    var a = __.out(LINK).hasId(f.a()).asAdmin();
    var source = graph.traversal();
    var temp = graph.addVertex(T.label, USER);
    var vertex = source.V(f.a()).next();
    var production = GremlinToMatchStrategy.withTranslationCache(true);
    var reference = new GremlinToMatchStrategy(GremlinToMatchTranslator::translate,
        GremlinToMatchStrategy::buildPlanEntry, true);
    var productionSource = source.withStrategies(production);
    var referenceSource = source.withStrategies(reference);
    var cache = GremlinPlanCache.instance(db(graph));
    var textId = source.V().where(__.out(LINK).hasId(f.a().toString()));
    for (var traversal : List.of(
        source.V().where(__.out(LINK).hasId(f.a(), f.b())),
        source.V().where(__.out(LINK).hasId(P.within(f.a()))),
        source.V().where(__.out(LINK).hasId(P.neq(f.a()))),
        textId,
        source.V().where(__.out(LINK).has(T.id, P.eq(null))),
        source.V().where(__.out(LINK).has(T.id, P.eq(vertex))),
        source.V().where(__.out(LINK).hasId(temp.id())),
        source.V().not(a.clone()), source.V().and(a.clone(), __.has(EMAIL)),
        source.V().or(a.clone(), __.has(EMAIL)),
        source.V().where(__.out(LINK).out(LINK).hasId(f.a())),
        source.V().where(__.in(LINK).hasId(f.a())),
        source.V().where(a.clone()).where(__.out(LINK).hasId(f.b())),
        source.V().where(a.clone()).hasId(f.aContact()),
        source.V().hasId(f.aContact()).where(a.clone()),
        source.V(f.aContact()).where(a.clone()))) {
      var admin = traversal.asAdmin();
      var encoder = new GremlinShapeEncoder(db(graph).getSchema());
      encoder.admitLinkTarget = true;
      var extraction = GremlinShapeExtractor.extract(GremlinStepWalker.PRODUCTION_RECOGNISERS,
          GremlinStepWalker.TRANSPARENT_STEPS, admin, null, ResolvedOrderByNullsPlacement.SHIPPED,
          true, TranslationEnvironment.resolve(admin, db(graph)), encoder);
      assertThat(encoder.linkTarget()).as(admin.toString()).isNull();
      assertThat(extraction.key()).isEqualTo(GremlinStepWalker.extractShape(admin, db(graph), null,
          ResolvedOrderByNullsPlacement.SHIPPED, true).key());
      assertThat(extraction.bindings()).isEmpty();

      // Isolate both maps so the literal arm cannot supply the production arm's warm entry.
      cache.invalidate();
      var expected = observeRoutes(admin, referenceSource, reference, cache);
      cache.invalidate();
      var actual = observeRoutes(admin, productionSource, production, cache);
      assertThat(actual).as("post-strategy route and cache effects for %s", admin)
          .isEqualTo(expected);
      if (traversal == textId) {
        // Pin the supported literal route as well as parity with the admission-disabled arm.
        assertThat(actual).allSatisfy(route -> {
          assertThat(route.boundaries()).isOne();
          assertThat(route.translationHits()).isZero();
          assertThat(route.translationMisses()).isOne();
          assertThat(route.storedTranslation()).isFalse();
          assertThat(route.storedPlans()).isZero();
        });
      }
    }
  }

  private record Route(int boundaries, GremlinShapeKey key, long translationHits,
      long translationMisses, boolean storedTranslation, long storedPlans) {
  }

  private static List<Route> observeRoutes(Traversal.Admin<?, ?> raw, GraphTraversalSource source,
      GremlinToMatchStrategy strategy, GremlinPlanCache cache) throws Exception {
    var routes = new ArrayList<Route>(2);
    for (int i = 0; i < 2; i++) {
      var hits = cache.getTranslationHits();
      var misses = cache.getTranslationMisses();
      var key = new AtomicReference<GremlinShapeKey>();
      strategy.extractionObserver = extraction -> {
        assertThat(extraction.encoder().linkTarget()).as(raw.toString()).isNull();
        key.set(extraction.key());
      };
      try (var run = raw.clone()) {
        run.setStrategies(source.getStrategies());
        run.applyStrategies();
        int boundaries = TranslatorEquivalenceSupport.countBoundarySteps(run.getSteps());
        var shape = key.get();
        assertThat(shape).as("post-strategy shape for %s", raw).isNotNull();
        routes.add(new Route(boundaries, shape, cache.getTranslationHits() - hits,
            cache.getTranslationMisses() - misses, cache.containsTranslation(shape), cache.size()));
      } finally {
        strategy.extractionObserver = null;
      }
    }
    return routes;
  }

  @Test
  public void filterSharesTheWhereTemplateAndRebindsTheTarget() throws Exception {
    var f = seed(false);
    var source = graph.traversal();
    var cache = GremlinPlanCache.instance(db(graph));
    try (var where = source.V().hasLabel(CONTACT).where(__.out(LINK).hasId(f.a())).asAdmin();
        var filter = source.V().hasLabel(CONTACT).filter(__.out(LINK).hasId(f.a())).asAdmin();
        var changed = source.V().hasLabel(CONTACT).filter(__.out(LINK).hasId(f.b())).asAdmin()) {
      var template = plan(where).getPlan();
      assertThat(ids(where.toList())).containsExactlyInAnyOrder(f.aContact(), f.aSecond(),
          f.otherEmail(), f.unverified());
      var hits = cache.getTranslationHits();
      var misses = cache.getTranslationMisses();
      assertThat(plan(filter).getPlan()).isSameAs(template);
      assertThat(ids(filter.toList())).containsExactlyInAnyOrder(f.aContact(), f.aSecond(),
          f.otherEmail(), f.unverified());
      assertThat(plan(changed).getPlan()).isSameAs(template);
      assertThat(ids(changed.toList())).containsExactly(f.bContact());
      assertThat(cache.getTranslationHits()).isEqualTo(hits + 2);
      assertThat(cache.getTranslationMisses()).isEqualTo(misses);
    }
  }

  @Test
  public void warmFilterAndControlsKeepTheExistingEmissionBudget() {
    var f = seed(false);
    var source = graph.traversal();
    plan(query(source, "shared", true, f.a()).asAdmin());
    var cases = List.of(query(source, "shared", true, f.b()),
        source.V().where(__.out(LINK).hasId(f.a().toString())).hasLabel(CONTACT),
        source.V().where(__.out(LINK)).where(__.out(LINK)).where(__.out(LINK)).hasLabel(CONTACT));
    for (int i = 0; i < cases.size(); i++) {
      var counters = new GremlinShapeBuffer.Counters();
      GremlinShapeBuffer.startCounting(counters);
      try {
        cases.get(i).asAdmin().applyStrategies();
      } finally {
        GremlinShapeBuffer.stopCounting();
      }
      assertThat(counters.emissions).isOne();
      assertThat(counters.fallbacks).isEqualTo(i < 2 ? 1 : 0);
      assertThat(counters.countScans).isEqualTo(i < 2 ? 2 : 4);
      // Count scans only see buffered work. Every full retry materializes an Extraction.
      assertThat(counters.extractions).as("extractions for control %s", i).isOne();
      if (i == 0) {
        assertThat(
            TranslatorEquivalenceSupport.countBoundarySteps(cases.get(i).asAdmin().getSteps()))
            .isOne();
      }
    }
  }

  @Test
  public void uniqueLoginReusesItsNativeAndSlicedDecisions() {
    var session = db(graph);
    session.createVertexClass(USER).createProperty("login", PropertyType.STRING)
        .createIndex(INDEX_TYPE.UNIQUE);
    graph.addVertex(T.label, USER, "login", "alice");
    graph.addVertex(T.label, USER, "login", "bob");
    graph.tx().commit();
    var cache = GremlinPlanCache.instance(db(graph));
    for (var limited : List.of(false, true)) {
      var hits = cache.getTranslationHits();
      for (var login : List.of("alice", "bob", "missing")) {
        var traversal = graph.traversal().V().has("login", login).hasLabel(USER);
        var admin = (limited ? traversal.limit(2) : traversal).asAdmin();
        admin.applyStrategies();
        assertThat(TranslatorEquivalenceSupport.countBoundarySteps(admin.getSteps()))
            .isEqualTo(limited ? 1 : 0);
        assertThat(admin.toList().stream().map(vertex -> vertex.value("login")))
            .containsExactlyElementsOf(login.equals("missing") ? List.of() : List.of(login));
      }
      assertThat(cache.getTranslationHits()).isEqualTo(hits + 2);
    }
  }

  @Test
  public void readerReusesWarmPlanWithoutGainingAccessToHiddenTarget() throws Exception {
    var f = seed(true);
    var admin = db(graph);
    var security = admin.getSharedContext().getSecurity();
    var policy = security.createSecurityPolicy(admin, "hideLinkTarget");
    policy.setActive(true);
    policy.setReadRule("login = 'bob'");
    security.saveSecurityPolicy(admin, policy);
    security.setSecurityPolicy(admin, security.getRole(admin, "reader"), "database.class." + USER,
        policy);
    graph.tx().commit();
    var cold = query(graph.traversal(), "shared", true, f.a()).asAdmin();
    var template = plan(cold).getPlan();
    assertThat(cold.toList()).isNotEmpty();
    graph.tx().rollback();
    var config = getBaseConfiguration();
    config.setProperty(YTDBGraphFactory.CONFIG_USER_NAME, readerUser);
    config.setProperty(YTDBGraphFactory.CONFIG_USER_PWD, readerPassword);
    config.setProperty(YTDBGraphFactory.CONFIG_CREATE_IF_NOT_EXISTS, false);
    try (var reader = (YTDBGraph) GraphFactory.open(config)) {
      var bound = query(reader.traversal(), "shared", true, f.a()).asAdmin();
      var reference = query(literal(reader), "shared", true, f.a()).asAdmin();
      assertThat(plan(bound).getPlan()).isSameAs(template);
      plan(reference);
      assertThat(outcome(bound)).isEqualTo(outcome(reference));
      reader.tx().rollback();
    }
  }

  private static Object outcome(Traversal.Admin<?, Vertex> traversal) {
    try {
      return ids(traversal.toList());
    } catch (RuntimeException e) {
      return e.getClass();
    }
  }
}
