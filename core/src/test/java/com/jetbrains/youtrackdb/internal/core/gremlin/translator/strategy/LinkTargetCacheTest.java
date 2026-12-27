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
import com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.tinkerpop.gremlin.process.traversal.P;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversalSource;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.VertexStep;
import org.apache.tinkerpop.gremlin.structure.Direction;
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

  public static GraphTraversalSource literal(YTDBGraph current) {
    return current.traversal().withStrategies(
        new GremlinToMatchStrategy(GremlinToMatchTranslator::translate));
  }

  private record Paths(Object a, Object b, Object foreign, Object deleted, Object self,
      Object y, Object z) {
  }

  private Paths seedPaths() {
    db(graph).createVertexClass(CONTACT);
    db(graph).createVertexClass(USER);
    db(graph).createVertexClass("OtherTarget");
    db(graph).createEdgeClass(LINK);
    db(graph).createEdgeClass("alt");
    db(graph).createEdgeClass("third");
    db(graph).createEdgeClass("fourth");
    var x = contact("x", true);
    var y = contact("y", true);
    var z = contact("z", true);
    var a = graph.addVertex(T.label, USER, "login", "hidden");
    var b = graph.addVertex(T.label, USER, "login", "visible");
    var m = graph.addVertex(T.label, USER, "login", "hidden");
    var n = graph.addVertex(T.label, USER, "login", "visible");
    var foreign = graph.addVertex(T.label, "OtherTarget");
    var deleted = graph.addVertex(T.label, USER);
    x.addEdge(LINK, a);
    x.addEdge(LINK, a);
    a.addEdge(LINK, x);
    a.addEdge(LINK, y);
    z.addEdge(LINK, a);
    y.addEdge(LINK, b);
    b.addEdge(LINK, z);
    x.addEdge(LINK, x);
    x.addEdge("alt", x);
    a.addEdge("alt", z);
    z.addEdge(LINK, foreign);
    foreign.addEdge(LINK, x);
    x.addEdge(LINK, m);
    y.addEdge(LINK, n);
    z.addEdge("alt", m);
    m.addEdge(LINK, a);
    m.addEdge("alt", a);
    m.addEdge("alt", foreign);
    n.addEdge("alt", b);
    foreign.addEdge("alt", b);
    b.addEdge("alt", foreign);
    a.addEdge("alt", m);
    a.addEdge("third", a);
    b.addEdge("third", b);
    foreign.addEdge("third", a);
    m.addEdge("third", foreign);
    x.addEdge("third", a);
    foreign.addEdge("fourth", a);
    b.addEdge("fourth", b);
    z.addEdge(LINK, deleted);
    graph.tx().commit();
    var deletedId = deleted.id();
    deleted.remove();
    graph.tx().commit();
    return new Paths(a.id(), b.id(), foreign.id(), deletedId, x.id(), y.id(), z.id());
  }

  private static List<GraphTraversal<Vertex, Vertex>> widerPathSamples() {
    return List.of(__.in(LINK).out("alt"), __.out(LINK).in("alt"), __.out(LINK).both("alt"),
        __.both(LINK).both("alt"), __.out(LINK).out("alt").out("third"),
        __.in(LINK).both("alt").out("third").out("fourth"),
        __.out(LINK).barrier(10).out("alt"));
  }

  private static List<GraphTraversal<Vertex, Vertex>> basePaths() {
    return List.of(__.in(LINK), __.both(LINK), __.out(LINK).out("alt"));
  }

  private static List<GraphTraversal<Vertex, Vertex>> newPaths() {
    var paths = new ArrayList<>(basePaths());
    paths.addAll(widerPathSamples());
    paths.add(__.out(LINK).out(LINK).out(LINK));
    paths.add(__.both(LINK).out("alt"));
    return paths;
  }

  private static GraphTraversal<Vertex, Vertex> pathQuery(GraphTraversalSource source,
      GraphTraversal<Vertex, Vertex> path, boolean filter, Object rid) {
    var traversal = source.V().hasLabel(CONTACT);
    var child = path.asAdmin().clone().hasId(rid);
    return (filter ? traversal.filter(child) : traversal.where(child)).order().by(EMAIL);
  }

  private static void assertWarm(Traversal.Admin<?, ?> traversal,
      InternalExecutionPlan template, GremlinPlanCache cache, AtomicInteger builds) {
    var hits = cache.getTranslationHits();
    var misses = cache.getTranslationMisses();
    var before = builds.get();
    var counters = new GremlinShapeBuffer.Counters();
    GremlinShapeBuffer.startCounting(counters);
    YTDBMatchPlanStep<?, ?> boundary;
    try {
      boundary = plan(traversal);
    } finally {
      GremlinShapeBuffer.stopCounting();
    }
    assertThat(boundary.getPlan()).isSameAs(template);
    assertThat(cache.getTranslationHits()).isEqualTo(hits + 1);
    assertThat(cache.getTranslationMisses()).isEqualTo(misses);
    assertThat(builds).hasValue(before);
    assertThat(counters.emissions).isOne();
    // A detached child uses the full extractor once. A literal retry cannot reuse the template.
    assertThat(counters.fallbacks).isOne();
    assertThat(counters.extractions).isOne();
  }

  @Test
  public void newWhereAndFilterPathsRebindAndMatchLiteralAndNativeRows() {
    var f = seedPaths();
    var a = (RID) f.a();
    var missing = new RecordId(a.getCollectionId(), Long.MAX_VALUE);
    var source = graph.traversal();
    var reference = literal(graph);
    var cache = GremlinPlanCache.instance(db(graph));
    var support = new TranslatorEquivalenceSupport(() -> db(graph));
    var builds = new AtomicInteger();
    cache.beforeUncachedPlanning = (inputs, context) -> builds.incrementAndGet();
    try {
      var paths = newPaths();
      for (int i = 0; i < paths.size(); i++) {
        var path = paths.get(i);
        for (boolean filter : List.of(false, true)) {
          var changed = pathQuery(reference, path, filter, f.b()).asAdmin();
          plan(changed);
          var expectedChanged = ids(changed.toList());
          var operands = i < 3 ? List.of(f.a(), missing, f.deleted(), f.foreign(), f.self())
              : List.of(f.a());
          for (var rid : operands) {
            cache.invalidate();
            var cold = pathQuery(source, path, filter, rid).asAdmin();
            var template = plan(cold).getPlan();
            var literal = pathQuery(reference, path, filter, rid).asAdmin();
            plan(literal);
            var rows = ids(cold.toList());
            assertThat(rows).as("%s with %s", path, rid).isEqualTo(ids(literal.toList()));
            if (i == 1 && rid.equals(f.self())) {
              assertThat(rows).containsExactly(f.self());
            }

            var warm = pathQuery(source, path, filter, f.b()).asAdmin();
            assertWarm(warm, template, cache, builds);
            assertThat(ids(warm.toList())).as("%s rebinding %s to %s", path, rid, f.b())
                .isEqualTo(expectedChanged).isNotEqualTo(rows);
            var rebound = pathQuery(source, path, filter, rid).asAdmin();
            assertWarm(rebound, template, cache, builds);
            assertThat(ids(rebound.toList())).isEqualTo(rows);
            for (var operand : List.of(rid, f.b())) {
              support.assertEquivalent(path + " at " + operand,
                  TranslatorEquivalenceSupport.Recognition.RECOGNIZED,
                  TranslatorEquivalenceSupport.Cardinality.MAY_BE_EMPTY,
                  result -> result.stream().map(row -> ((Element) row).id().toString()).toList(),
                  () -> pathQuery(reference, path, filter, operand));
            }
          }
        }
      }
    } finally {
      cache.beforeUncachedPlanning = null;
    }
  }

  @Test
  public void directionLabelOrderAndLengthHaveSeparateTranslationEntries() {
    var f = seedPaths();
    var strategy = GremlinToMatchStrategy.withTranslationCache(true);
    var source = graph.traversal().withStrategies(strategy);
    var keys = new HashSet<GremlinShapeKey>();
    var templates = new HashSet<InternalExecutionPlan>();
    var cache = GremlinPlanCache.instance(db(graph));
    strategy.extractionObserver = extraction -> {
      assertThat(extraction.encoder().linkTarget()).isNotNull();
      assertThat(keys.add(extraction.key())).isTrue();
    };
    var paths = List.<GraphTraversal<Vertex, Vertex>>of(__.out(LINK), __.in(LINK), __.both(LINK),
        __.in("alt"), __.out(LINK).out("alt"), __.out("alt").out(LINK), __.out(LINK).out(LINK),
        __.out(LINK, "alt").out("alt"), __.in(LINK).out("alt"), __.out(LINK).in("alt"),
        __.out(LINK).out("alt").out("third"), __.out(LINK).out("third").out("alt"),
        __.in(LINK).both("alt").out("third").out("fourth"),
        __.in(LINK).both("alt").out("third").in("fourth"));
    var rows = List.of(List.of(f.self(), f.z()), List.of(f.self(), f.y()),
        List.of(f.self(), f.y(), f.z()), List.of(f.z()), List.of(f.self()),
        List.of(f.self(), f.z()), List.of(f.self()), List.of(f.self(), f.z()),
        List.of(), List.of(f.self()), List.of(f.self(), f.y()), List.of(),
        List.of(f.self(), f.y()), List.of());
    for (int i = 0; i < paths.size(); i++) {
      var traversal = pathQuery(source, paths.get(i), false, f.a()).asAdmin();
      var misses = cache.getTranslationMisses();
      assertThat(templates.add(plan(traversal).getPlan())).isTrue();
      assertThat(cache.getTranslationMisses()).isEqualTo(misses + 1);
      assertThat(ids(traversal.toList())).as("%s", paths.get(i)).isEqualTo(rows.get(i));
    }
    var barrier = pathQuery(source, __.out(LINK).barrier(10).out("alt"), false, f.a()).asAdmin();
    var misses = cache.getTranslationMisses();
    // The physical plan can ignore the barrier. The translation key must retain it.
    plan(barrier);
    assertThat(cache.getTranslationMisses()).isEqualTo(misses + 1);
    assertThat(ids(barrier.toList())).containsExactly(f.self());
    assertThat(keys).hasSize(paths.size() + 1).allMatch(cache::containsTranslation);
  }

  @Test
  public void newPathsReuseWarmTemplatesWithHiddenTargetsAndMiddleVertices() throws Exception {
    var f = seedPaths();
    var admin = db(graph);
    // Each wider sample reaches both endpoints from this contact through the hidden user.
    var contact = contact("restricted", true);
    var hidden = graph.addVertex(T.label, USER, "login", "hidden");
    var visible = graph.addVertex(T.label, "OtherTarget");
    contact.addEdge(LINK, hidden);
    hidden.addEdge(LINK, contact);
    hidden.addEdge("alt", hidden);
    hidden.addEdge("third", hidden);
    hidden.addEdge("fourth", hidden);
    hidden.addEdge("alt", visible);
    visible.addEdge("alt", hidden);
    hidden.addEdge("third", visible);
    hidden.addEdge("fourth", visible);
    var security = admin.getSharedContext().getSecurity();
    var policy = security.createSecurityPolicy(admin, "hidePathVertices");
    policy.setActive(true);
    policy.setReadRule("login = 'visible'");
    security.saveSecurityPolicy(admin, policy);
    security.setSecurityPolicy(admin, security.getRole(admin, "reader"), "database.class." + USER,
        policy);
    graph.tx().commit();
    var base = basePaths();
    var paths = new ArrayList<>(base);
    paths.addAll(widerPathSamples());
    var templates = new ArrayList<InternalExecutionPlan>();
    for (int i = 0; i < paths.size(); i++) {
      var path = paths.get(i);
      var cold = pathQuery(graph.traversal(), path, false, f.b()).asAdmin();
      templates.add(plan(cold).getPlan());
      assertThat(cold.toList()).isNotEmpty();
      if (i >= base.size()) {
        for (var rid : List.of(hidden.id(), visible.id())) {
          assertThat(ids(pathQuery(graph.traversal(), path, false, rid).toList()))
              .as("admin rows for %s at %s", path, rid).containsExactly(contact.id());
        }
      }
    }
    graph.tx().rollback();
    var config = getBaseConfiguration();
    config.setProperty(YTDBGraphFactory.CONFIG_USER_NAME, readerUser);
    config.setProperty(YTDBGraphFactory.CONFIG_USER_PWD, readerPassword);
    config.setProperty(YTDBGraphFactory.CONFIG_CREATE_IF_NOT_EXISTS, false);
    try (var reader = (YTDBGraph) GraphFactory.open(config)) {
      var cache = GremlinPlanCache.instance(db(reader));
      var builds = new AtomicInteger();
      cache.beforeUncachedPlanning = (inputs, context) -> builds.incrementAndGet();
      try {
        for (int i = 0; i < paths.size(); i++) {
          var path = paths.get(i);
          var operands = new ArrayList<>(List.of(f.a()));
          if (i >= 2) {
            operands.add(f.foreign());
          }
          if (i >= base.size()) {
            operands.addAll(List.of(hidden.id(), visible.id()));
          }
          for (var rid : operands) {
            var bound = pathQuery(reader.traversal(), path, false, rid).asAdmin();
            var reference = pathQuery(literal(reader), path, false, rid).asAdmin();
            assertWarm(bound, templates.get(i), cache, builds);
            plan(reference);
            assertThat(outcome(bound)).as("%s at %s", path, rid).isEqualTo(outcome(reference));
            reader.tx().rollback();
          }
        }
      } finally {
        cache.beforeUncachedPlanning = null;
      }
    }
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

  /**
   * Two link-target filters bind one RID each. A later run reuses that translation and still
   * applies each RID to its own filter when the values trade places or are equal. The rows match
   * the literal translation and native Gremlin.
   */
  @Test
  public void severalLinkTargetFiltersShareOneTemplateAndKeepEachRid() {
    db(graph).createVertexClass(CONTACT);
    db(graph).createVertexClass(USER);
    db(graph).createEdgeClass(LINK);
    db(graph).createEdgeClass("alt");
    var userA = graph.addVertex(T.label, USER, "login", "alice");
    var userB = graph.addVertex(T.label, USER, "login", "bob");
    var onlyA = contact("only-a", true);
    onlyA.addEdge(LINK, userA);
    onlyA.addEdge("alt", userA);
    var split = contact("split", true);
    split.addEdge(LINK, userA);
    split.addEdge("alt", userB);
    var onlyB = contact("only-b", true);
    onlyB.addEdge(LINK, userB);
    onlyB.addEdge("alt", userB);
    var swapped = contact("swapped", true);
    swapped.addEdge(LINK, userB);
    swapped.addEdge("alt", userA);
    var both = contact("both", true);
    both.addEdge(LINK, userA);
    both.addEdge(LINK, userB);
    graph.tx().commit();
    var a = userA.id();
    var b = userB.id();

    var strategy = GremlinToMatchStrategy.withTranslationCache(true);
    var source = graph.traversal().withStrategies(strategy);
    var cache = GremlinPlanCache.instance(db(graph));
    var expected = new AtomicReference<List<Object>>();
    strategy.extractionObserver = extraction -> {
      assertThat(extraction.encoder().linkTargets()).hasSize(2);
      var bound = extraction.bindings();
      var expectedRids = expected.get();
      // Slot keys are the filter order. Map.copyOf does not keep that order in values().
      assertThat(bound).hasSize(expectedRids.size());
      for (int i = 0; i < expectedRids.size(); i++) {
        assertThat(bound).containsEntry(i, expectedRids.get(i));
      }
    };
    try {
      expected.set(List.of(a, b));
      var cold = twoTargetQuery(source, LINK, "alt", a, b);
      var template = plan(cold.asAdmin()).getPlan();
      assertLinkRows(cold, LINK, "alt", a, b, split.id());

      var hits = cache.getTranslationHits();
      var misses = cache.getTranslationMisses();
      expected.set(List.of(b, a));
      var roleSwap = twoTargetQuery(source, LINK, "alt", b, a);
      assertThat(plan(roleSwap.asAdmin()).getPlan()).isSameAs(template);
      assertLinkRows(roleSwap, LINK, "alt", b, a, swapped.id());
      expected.set(List.of(a, a));
      var sameValue = twoTargetQuery(source, LINK, "alt", a, a);
      assertThat(plan(sameValue.asAdmin()).getPlan()).isSameAs(template);
      assertLinkRows(sameValue, LINK, "alt", a, a, onlyA.id());
      assertThat(cache.getTranslationHits()).isEqualTo(hits + 2);
      assertThat(cache.getTranslationMisses()).isEqualTo(misses);

      // The same edge label is a separate shape. Equal values still occupy two slots.
      expected.set(List.of(a, b));
      var sameLabel = twoTargetQuery(source, LINK, LINK, a, b);
      var sameLabelPlan = plan(sameLabel.asAdmin()).getPlan();
      assertLinkRows(sameLabel, LINK, LINK, a, b, both.id());
      hits = cache.getTranslationHits();
      misses = cache.getTranslationMisses();
      expected.set(List.of(a, a));
      var repeated = twoTargetQuery(source, LINK, LINK, a, a);
      assertThat(plan(repeated.asAdmin()).getPlan()).isSameAs(sameLabelPlan);
      assertLinkRows(repeated, LINK, LINK, a, a);
      assertThat(cache.getTranslationHits()).isEqualTo(hits + 1);
      assertThat(cache.getTranslationMisses()).isEqualTo(misses);
    } finally {
      strategy.extractionObserver = null;
    }
  }

  private static GraphTraversal<Vertex, Vertex> twoTargetQuery(GraphTraversalSource source,
      String firstLabel, String secondLabel, Object firstRid, Object secondRid) {
    return source.V().hasLabel(CONTACT).where(__.out(firstLabel).hasId(firstRid))
        .where(__.out(secondLabel).hasId(secondRid)).order().by(EMAIL);
  }

  private void assertLinkRows(GraphTraversal<Vertex, Vertex> translated, String firstLabel,
      String secondLabel, Object firstRid, Object secondRid, Object... expectedIds) {
    var rows = ids(translated.toList());
    var nativeRows = ids(twoTargetQuery(
        graph.traversal().withoutStrategies(GremlinToMatchStrategy.class), firstLabel,
        secondLabel, firstRid, secondRid).toList());
    var literalRows = ids(twoTargetQuery(literal(graph), firstLabel, secondLabel, firstRid,
        secondRid).toList());
    assertThat(rows).containsExactlyElementsOf(nativeRows).containsExactlyElementsOf(literalRows);
    if (expectedIds.length > 0) {
      assertThat(rows).containsExactly(expectedIds);
    }
  }

  /**
   * A link-target filter inside {@code and}, {@code or} or {@code not} binds its RID. A later
   * run reuses that translation. The rows match the literal translation and native Gremlin,
   * including a contact with no link, a contact with several targets, and parallel links.
   */
  @Test
  public void connectiveLinkTargetFiltersShareOneTemplateAndMatchNativeRows() {
    db(graph).createVertexClass(CONTACT);
    db(graph).createVertexClass(USER);
    db(graph).createEdgeClass(LINK);
    db(graph).createEdgeClass("alt");
    var userA = graph.addVertex(T.label, USER, "login", "alice");
    var userB = graph.addVertex(T.label, USER, "login", "bob");
    var noLink = contact("no-link", true);
    var several = contact("several", true);
    several.addEdge(LINK, userA);
    several.addEdge(LINK, userB);
    several.addEdge("alt", userB);
    var parallel = contact("parallel", true);
    parallel.addEdge(LINK, userA);
    parallel.addEdge(LINK, userA);
    parallel.addEdge("alt", userA);
    var split = contact("split", true);
    split.addEdge(LINK, userA);
    split.addEdge("alt", userB);
    var onlyB = contact("only-b", true);
    onlyB.addEdge(LINK, userB);
    onlyB.addEdge("alt", userB);
    graph.tx().commit();
    var a = userA.id();
    var b = userB.id();

    var source = graph.traversal();
    var cache = GremlinPlanCache.instance(db(graph));
    assertConnectiveReuse(source, cache, connectiveQuery(source, "and", a, b),
        connectiveQuery(source, "and", b, a), "and", a, b);
    assertConnectiveReuse(source, cache, connectiveQuery(source, "or", a, b),
        connectiveQuery(source, "or", b, a), "or", a, b);
    assertConnectiveReuse(source, cache, notQuery(source, a), notQuery(source, b), "not", a, b);

    // not keeps a contact only when no outgoing LINK reaches the RID.
    assertThat(ids(notQuery(source, a).toList())).containsExactly(noLink.id(), onlyB.id());
    assertThat(ids(notQuery(source, a).toList())).doesNotContain(several.id(), parallel.id(),
        split.id());
  }

  private void assertConnectiveReuse(GraphTraversalSource source, GremlinPlanCache cache,
      GraphTraversal<Vertex, Vertex> cold, GraphTraversal<Vertex, Vertex> warm, String form,
      Object firstRid, Object secondRid) {
    var template = plan(cold.asAdmin()).getPlan();
    assertConnectiveRows(cold, form, firstRid, secondRid);
    var hits = cache.getTranslationHits();
    var misses = cache.getTranslationMisses();
    assertThat(plan(warm.asAdmin()).getPlan()).as(form).isSameAs(template);
    assertConnectiveRows(warm, form, secondRid, firstRid);
    assertThat(cache.getTranslationHits()).as(form).isEqualTo(hits + 1);
    assertThat(cache.getTranslationMisses()).as(form).isEqualTo(misses);
  }

  private static GraphTraversal<Vertex, Vertex> connectiveQuery(GraphTraversalSource source,
      String form, Object linkRid, Object altRid) {
    var arms = __.and(__.out(LINK).hasId(linkRid), __.out("alt").hasId(altRid));
    if (form.equals("or")) {
      arms = __.or(__.out(LINK).hasId(linkRid), __.out("alt").hasId(altRid));
    }
    return source.V().hasLabel(CONTACT).where(arms).order().by(EMAIL);
  }

  private static GraphTraversal<Vertex, Vertex> notQuery(GraphTraversalSource source, Object rid) {
    return source.V().hasLabel(CONTACT).not(__.out(LINK).hasId(rid)).order().by(EMAIL);
  }

  private void assertConnectiveRows(GraphTraversal<Vertex, Vertex> translated, String form,
      Object linkRid, Object altRid) {
    var rows = ids(translated.toList());
    GraphTraversal<Vertex, Vertex> nativeQuery;
    GraphTraversal<Vertex, Vertex> literalQuery;
    if (form.equals("not")) {
      nativeQuery = notQuery(
          graph.traversal().withoutStrategies(GremlinToMatchStrategy.class), linkRid);
      literalQuery = notQuery(literal(graph), linkRid);
    } else {
      nativeQuery = connectiveQuery(
          graph.traversal().withoutStrategies(GremlinToMatchStrategy.class), form, linkRid,
          altRid);
      literalQuery = connectiveQuery(literal(graph), form, linkRid, altRid);
    }
    assertThat(rows).as(form).containsExactlyElementsOf(ids(nativeQuery.toList()))
        .containsExactlyElementsOf(ids(literalQuery.toList()));
  }

  /**
   * A reader who cannot see the link target still gets the same rows as native Gremlin, and the
   * warm plan from the admin run is reused.
   */
  @Test
  public void readerKeepsNativeRowsForAConnectiveLinkTargetFilter() throws Exception {
    db(graph).createVertexClass(CONTACT);
    db(graph).createVertexClass(USER);
    db(graph).createEdgeClass(LINK);
    db(graph).createEdgeClass("alt");
    var hidden = graph.addVertex(T.label, USER, "login", "alice");
    var visible = graph.addVertex(T.label, USER, "login", "bob");
    var linked = contact("linked", true);
    linked.addEdge(LINK, hidden);
    var other = contact("other", true);
    other.addEdge(LINK, visible);
    var admin = db(graph);
    var security = admin.getSharedContext().getSecurity();
    var policy = security.createSecurityPolicy(admin, "hideConnectiveTarget");
    policy.setActive(true);
    policy.setReadRule("login = 'bob'");
    security.saveSecurityPolicy(admin, policy);
    security.setSecurityPolicy(admin, security.getRole(admin, "reader"), "database.class." + USER,
        policy);
    graph.tx().commit();
    var cold = notQuery(graph.traversal(), hidden.id());
    var template = plan(cold.asAdmin()).getPlan();
    cold.toList();
    graph.tx().rollback();
    var config = getBaseConfiguration();
    config.setProperty(YTDBGraphFactory.CONFIG_USER_NAME, readerUser);
    config.setProperty(YTDBGraphFactory.CONFIG_USER_PWD, readerPassword);
    config.setProperty(YTDBGraphFactory.CONFIG_CREATE_IF_NOT_EXISTS, false);
    try (var reader = (YTDBGraph) GraphFactory.open(config)) {
      var bound = notQuery(reader.traversal(), hidden.id());
      assertThat(plan(bound.asAdmin()).getPlan()).isSameAs(template);
      assertReaderRows(bound, notQuery(literal(reader), hidden.id()),
          notQuery(reader.traversal().withoutStrategies(GremlinToMatchStrategy.class),
              hidden.id()));
      var andBound = connectiveQuery(reader.traversal(), "and", hidden.id(), visible.id());
      plan(andBound.asAdmin());
      assertReaderRows(andBound,
          connectiveQuery(literal(reader), "and", hidden.id(), visible.id()),
          connectiveQuery(reader.traversal().withoutStrategies(GremlinToMatchStrategy.class),
              "and", hidden.id(), visible.id()));
      var orBound = connectiveQuery(reader.traversal(), "or", hidden.id(), visible.id());
      plan(orBound.asAdmin());
      assertReaderRows(orBound,
          connectiveQuery(literal(reader), "or", hidden.id(), visible.id()),
          connectiveQuery(reader.traversal().withoutStrategies(GremlinToMatchStrategy.class),
              "or", hidden.id(), visible.id()));
      reader.tx().rollback();
    }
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
    var customHop = __.<Vertex>start();
    customHop.asAdmin().addStep(
        new VertexStep<Vertex>(customHop.asAdmin(), Vertex.class, Direction.OUT, LINK) {
        });
    for (var traversal : List.of(
        source.V().where(customHop.hasId(f.a())),
        source.V().where(__.out(LINK).hasId(f.a(), f.b())),
        source.V().where(__.out(LINK).hasId(P.within(f.a()))),
        source.V().where(__.out(LINK).hasId(P.neq(f.a()))),
        textId,
        source.V().where(__.out(LINK).has(T.id, P.eq(null))),
        source.V().where(__.out(LINK).has(T.id, P.eq(vertex))),
        source.V().where(__.out(LINK).hasId(temp.id())),
        source.V().not(__.where(a.clone())),
        source.V().where(__.outE(LINK).hasId(f.edge())),
        source.V().where(__.out(LINK).hasLabel(USER).out(LINK).hasId(f.a())),
        source.V().where(__.out(LINK).out(LINK).hasLabel(USER).hasId(f.a())),
        source.V().where(__.out(LINK).out(LINK).hasId(f.a()).limit(1)),
        source.V().filter(__.out(LINK).out(LINK).barrier(10).as("barrier").hasId(f.a())),
        source.V().where(__.out(" ").out(LINK).hasId(f.a())),
        source.V().where(__.out(LINK).out(" ").hasId(f.a())),
        source.V().where(__.out((String) null).out(LINK).hasId(f.a())),
        source.V().where(__.out(LINK).out((String) null).hasId(f.a())),
        source.V().where(__.out().out(LINK).hasId(f.a())),
        source.V().where(__.out(LINK).out().hasId(f.a())),
        source.V().where(__.out(LINK).out(" ").out(LINK).hasId(f.a())),
        source.V().where(__.out(LINK).out((String) null).out(LINK).hasId(f.a())),
        source.V().where(__.out(LINK).out().out(LINK).hasId(f.a())),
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
      assertThat(extraction.bindings()).as(admin.toString()).isEmpty();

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

  private static void assertReaderRows(GraphTraversal<Vertex, Vertex> bound,
      GraphTraversal<Vertex, Vertex> literal, GraphTraversal<Vertex, Vertex> nativeQuery) {
    var rows = ids(bound.toList());
    assertThat(rows).containsExactlyElementsOf(ids(literal.toList()))
        .containsExactlyElementsOf(ids(nativeQuery.toList()));
  }

  private static Object outcome(Traversal.Admin<?, Vertex> traversal) {
    try {
      return ids(traversal.toList());
    } catch (RuntimeException e) {
      return e.getClass();
    }
  }
}
