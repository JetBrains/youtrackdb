package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import static org.assertj.core.api.Assertions.assertThat;

import com.jetbrains.youtrackdb.internal.core.gremlin.GraphBaseTest;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.YTDBMatchPlanStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.YTDBStrategyUtil;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass.INDEX_TYPE;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import org.apache.tinkerpop.gremlin.process.traversal.Order;
import org.apache.tinkerpop.gremlin.process.traversal.P;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversalSource;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.CoalesceStep;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.junit.Before;
import org.junit.Test;

/**
 * Production routes for the frozen element catalogue on a local graph. A sort in the prefix stays
 * native. An identifier lookup with no hop stays native until a declared cut installs through
 * the same mixed installer. A hop before optional is not plain, so that control installs. Rows
 * always match translator-off.
 */
public class PartialCatalogueEvidenceTest extends GraphBaseTest {

  private static final Date MAX_DATE = new Date(106);

  @Before
  public void seedCatalogue() {
    var person = session.createVertexClass("Person");
    person.createProperty("id", PropertyType.LONG).createIndex(INDEX_TYPE.UNIQUE);
    person.createProperty("firstName", PropertyType.STRING);
    session.createVertexClass("Organisation").createProperty("id", PropertyType.LONG);
    var message = session.createVertexClass("Message");
    message.createProperty("id", PropertyType.LONG).createIndex(INDEX_TYPE.UNIQUE);
    message.createProperty("content", PropertyType.STRING);
    message.createProperty("imageFile", PropertyType.STRING);
    message.createProperty("creationDate", PropertyType.DATETIME);
    session.createClass("Post", "Message");
    session.createVertexClass("Forum").createProperty("id", PropertyType.LONG);
    session.createEdgeClass("KNOWS");
    session.createEdgeClass("HAS_CREATOR");
    session.createEdgeClass("HAS_MODERATOR");
    session.createEdgeClass("CONTAINER_OF");
    session.createEdgeClass("WORK_AT");

    var ada = person(90, "Ada");
    var bea = person(91, "Bea");
    var cy = person(92, "Cy");
    person(93, "Dee");
    var org = graph.addVertex(T.label, "Organisation", "id", 500L);
    ada.addEdge("WORK_AT", org);
    bea.addEdge("WORK_AT", org);
    ada.addEdge("KNOWS", bea);
    ada.addEdge("KNOWS", cy);
    bea.addEdge("KNOWS", cy);
    cy.addEdge("KNOWS", ada);

    var post101 = post(101, "text-101", null, 101, bea);
    var post102 = post(102, "text-102", null, 102, cy);
    var post104 = post(104, "text-104", null, 104, bea);
    post(105, "text-105", "image-105", 105, bea);
    forum(200, bea, post101, post102);
    forum(201, bea, post102);
    forum(202, null, post104);
    graph.tx().commit();
    GremlinPlanCache.instance(session).invalidate();
  }

  /**
   * Recent friend messages sort before coalesce. That cut is refused, so production stays whole
   * native and opens no prefix. The date order and the image-over-content choice still match
   * translator-off.
   */
  @Test
  public void recentFriendMessagesStayNative() {
    assertRoute("recent-friend-messages",
        source -> source.V().hasLabel("Person").has("id", 90L)
            .out("KNOWS").in("HAS_CREATOR").hasLabel("Message")
            .has("creationDate", P.lt(MAX_DATE))
            .order().by("creationDate", Order.desc).by("id", Order.asc).limit(20)
            .coalesce(__.values("imageFile"), __.values("content")),
        List.of("image-105", "text-104", "text-102", "text-101"), false, true);
  }

  /**
   * Distinct forums keep one row per forum. Optional emits the forum when it has no moderator,
   * and a shared moderator keeps both occurrences. Production installs the prefix.
   */
  @Test
  public void distinctForumsWithModeratorInstallThePrefix() {
    assertRoute("distinct-forums", source -> forums(source, 90L).dedup()
        .optional(__.out("HAS_MODERATOR")).<Object>values("id"),
        List.<Object>of(91L, 91L, 202L), true, false);
  }

  /** The same forums, counted after dedup. An empty person stays an empty count. */
  @Test
  public void distinctForumCountInstallsThePrefix() {
    assertRoute("forum-count", source -> forums(source, 90L).dedup().count(), List.of(3L), true,
        false);
    assertRoute("forum-count-empty", source -> forums(source, 93L).dedup().count(), List.of(0L),
        true, false);
  }

  /**
   * The cycle closes on the labelled start before optional. Production leaves that traversal
   * native: a cut before the closing test would drop the label. The workplace id still matches
   * translator-off, including the empty person.
   */
  @Test
  public void mutualFriendCycleStaysNative() {
    assertRoute("cycle", source -> source.V().hasLabel("Person").has("id", 90L).as("start")
        .out("KNOWS").out("KNOWS").out("KNOWS").where(P.eq("start"))
        .optional(__.out("WORK_AT")).values("id"), List.of(500L), false, false);
    assertRoute("cycle-self", source -> source.V().hasLabel("Person").has("id", 92L).as("start")
        .out("KNOWS").out("KNOWS").out("KNOWS").where(P.eq("start"))
        .optional(__.out("WORK_AT")).values("id"), List.of(92L), false, false);
    assertRoute("cycle-empty", source -> source.V().hasLabel("Person").has("id", 93L).as("start")
        .out("KNOWS").out("KNOWS").out("KNOWS").where(P.eq("start"))
        .optional(__.out("WORK_AT")).values("id"), List.of(), false, false);
  }

  /**
   * The endpoint filter is a property test, not a record-id start. Production does not classify
   * that prefix as plain: it installs a mixed plan. A missing endpoint adds no fallback row.
   */
  @Test
  public void knownEndVertexInstallsInsteadOfStayingPlain() {
    assertRoute("known-end", source -> source.V().hasLabel("Person").has("id", 90L)
        .out("KNOWS").has("id", 91L).optional(__.out("WORK_AT")).values("id"),
        List.of(500L), true, false);
    assertRoute("known-end-self", source -> source.V().hasLabel("Person").has("id", 90L)
        .out("KNOWS").has("id", 92L).optional(__.out("WORK_AT")).values("id"),
        List.of(92L), true, false);
    assertRoute("known-end-missing", source -> source.V().hasLabel("Person").has("id", 90L)
        .out("KNOWS").has("id", 93L).optional(__.out("WORK_AT")).values("id"),
        List.of(), true, false);
  }

  /**
   * IS4 is an identifier lookup plus coalesce. That prefix is plain, so production stays native.
   * A declared cut at coalesce installs through the mixed installer and returns the image.
   * IS7 adds a creator hop before optional. That hop is not plain, so production installs the
   * prefix itself and the friend name matches translator-off.
   */
  @Test
  public void plainIdentifierStaysNativeUntilTheDeclaredCutInstalls() throws Exception {
    assertDeclared("is4", source -> source.V().hasLabel("Message").has("id", 105L)
        .coalesce(__.values("imageFile"), __.values("content")),
        List.of("image-105"), CoalesceStep.class);
    assertRoute("is7", source -> source.V().hasLabel("Message").has("id", 101L)
        .out("HAS_CREATOR").optional(__.out("KNOWS")).values("firstName"),
        List.of("Cy"), true, true);
  }

  /**
   * A cheap identifier plus coalesce stays native. The first call publishes that planless
   * decision. The next call must not encode the shape again, and it still returns the image.
   */
  @Test
  public void warmPlainCoalesceDoesNotReencode() throws Exception {
    var firstWork = new ArrayList<GremlinTranslationMetrics.Work>();
    var first = graph.traversal().V().hasLabel("Message").has("id", 105L)
        .coalesce(__.values("imageFile"), __.values("content"));
    try (var observation = GremlinTranslationMetrics.observeWork(firstWork::add)) {
      first.asAdmin().applyStrategies();
    }
    assertThat(first.asAdmin().getStartStep()).isNotInstanceOf(YTDBMatchPlanStep.class);
    assertThat(firstWork).contains(GremlinTranslationMetrics.Work.EXTRACT);

    var secondWork = new ArrayList<GremlinTranslationMetrics.Work>();
    var second = graph.traversal().V().hasLabel("Message").has("id", 105L)
        .coalesce(__.values("imageFile"), __.values("content"));
    try (var observation = GremlinTranslationMetrics.observeWork(secondWork::add)) {
      second.asAdmin().applyStrategies();
    }
    assertThat(second.asAdmin().getStartStep()).isNotInstanceOf(YTDBMatchPlanStep.class);
    // The warm hit still counts the translation resident; it must not re-extract the shape.
    assertThat(secondWork).as("planless native reuse skips shape encoding")
        .containsExactly(GremlinTranslationMetrics.Work.LOOKUP);
    assertThat(second.toList()).containsExactly("image-105");
  }

  /**
   * Friend names are fully recognised. Partial stays on, and the result is still one ordinary
   * MATCH step rather than a mixed boundary or a native suffix.
   */
  @Test
  public void recognisedFriendNamesStayOnTheOrdinaryMatchPath() {
    var root = graph.traversal().V().hasLabel("Person").has("id", 90L).out("KNOWS")
        .values("firstName").asAdmin();
    root.applyStrategies();
    assertThat(root.getStartStep()).isInstanceOf(YTDBMatchPlanStep.class);
    var boundary = (YTDBMatchPlanStep<?, ?>) root.getStartStep();
    assertThat(boundary.isMixedBoundary()).isFalse();
    assertThat(root.toList()).containsExactlyInAnyOrder("Bea", "Cy");
  }

  private Vertex person(long id, String firstName) {
    return graph.addVertex(T.label, "Person", "id", id, "firstName", firstName);
  }

  private Vertex post(long id, String content, String image, long date, Vertex creator) {
    var created = graph.addVertex(T.label, "Post", "id", id, "content", content,
        "creationDate", new Date(date));
    if (image != null) {
      created.property("imageFile", image);
    }
    created.addEdge("HAS_CREATOR", creator);
    return created;
  }

  private void forum(long id, Vertex moderator, Vertex... posts) {
    var created = graph.addVertex(T.label, "Forum", "id", id);
    if (moderator != null) {
      created.addEdge("HAS_MODERATOR", moderator);
    }
    for (var contained : posts) {
      created.addEdge("CONTAINER_OF", contained);
    }
  }

  private GraphTraversal<Vertex, ?> forums(GraphTraversalSource source, long personId) {
    return source.V().hasLabel("Person").has("id", personId)
        .out("KNOWS").in("HAS_CREATOR").hasLabel("Post").in("CONTAINER_OF");
  }

  private <T> void assertRoute(String name,
      Function<GraphTraversalSource, GraphTraversal<?, T>> query, List<T> expected,
      boolean mixed, boolean ordered) {
    var oracle = query.apply(graph.traversal().withoutStrategies(GremlinToMatchStrategy.class));
    if (ordered) {
      assertThat(oracle.toList()).as(name).containsExactlyElementsOf(expected);
    } else {
      assertThat(oracle.toList()).as(name).containsExactlyInAnyOrderElementsOf(expected);
    }
    var root = query.apply(graph.traversal()).asAdmin();
    root.applyStrategies();
    var start = root.getStartStep();
    boolean installed =
        start instanceof YTDBMatchPlanStep<?, ?> boundary && boundary.isMixedBoundary();
    assertThat(installed).as(name).isEqualTo(mixed);
    if (installed) {
      var boundary = (YTDBMatchPlanStep<?, ?>) start;
      assertThat(boundary.getPlan().getContext().getDatabaseSession()).as(name)
          .isSameAs(YTDBStrategyUtil.resolveYtdbSession(root));
    }
    if (ordered) {
      assertThat(root.toList()).as(name).containsExactlyElementsOf(expected);
    } else {
      assertThat(root.toList()).as(name).containsExactlyInAnyOrderElementsOf(expected);
    }
  }

  private <T> void assertDeclared(String name,
      Function<GraphTraversalSource, GraphTraversal<?, T>> query, List<T> expected,
      Class<?> suffix) throws Exception {
    assertRoute(name + "-production", query, expected, false, true);
    var root = query.apply(graph.traversal()).asAdmin();
    int cut = 0;
    while (cut < root.getSteps().size() && !suffix.isInstance(root.getSteps().get(cut))) {
      cut++;
    }
    assertThat(cut).as(name).isBetween(1, root.getSteps().size() - 1);
    var session = YTDBStrategyUtil.resolveYtdbSession(root);
    var inputs = GremlinStepWalker.WalkInputs.capture(root);
    var shape = GremlinShapeExtractor.extractPartial(GremlinStepWalker.PRODUCTION_RECOGNISERS,
        GremlinStepWalker.TRANSPARENT_STEPS, root, session, inputs);
    assertThat(shape.complete()).as(name).isTrue();
    var declaration =
        new PrivateCandidatePreparation.Declaration(root, shape.key().toString(), cut);
    try (var prepared = new PrivateCandidatePreparation(new PrivatePrefixDiscovery()).prepare(
        root, new PrivateCandidatePreparation.Policy(Set.of()), declaration)) {
      assertThat(prepared.reason()).as(name).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
      assertThat(prepared.extent()).as(name).isEqualTo(cut);
      assertThat(MixedMatchInstallation.install(root, prepared)).as(name)
          .isEqualTo(MixedMatchInstallation.Result.INSTALLED);
    }
    assertThat(root.getStartStep()).as(name).isInstanceOf(YTDBMatchPlanStep.class);
    assertThat(((YTDBMatchPlanStep<?, ?>) root.getStartStep()).isMixedBoundary()).as(name).isTrue();
    assertThat(root.toList()).as(name).containsExactlyInAnyOrderElementsOf(expected);
  }
}
