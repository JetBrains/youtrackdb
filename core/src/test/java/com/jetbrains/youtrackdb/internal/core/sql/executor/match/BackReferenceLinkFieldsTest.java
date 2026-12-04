package com.jetbrains.youtrackdb.internal.core.sql.executor.match;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.DbTestBase;
import com.jetbrains.youtrackdb.internal.SequentialTest;
import com.jetbrains.youtrackdb.internal.core.command.BasicCommandContext;
import com.jetbrains.youtrackdb.internal.core.db.record.record.Direction;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.db.record.record.Vertex;
import com.jetbrains.youtrackdb.internal.core.query.Result;
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl;
import com.jetbrains.youtrackdb.internal.core.sql.executor.RidFilterDescriptor;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLExpression;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLMatchPathItem;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.After;
import org.junit.Test;
import org.junit.experimental.categories.Category;

/** Database-backed checks of the plain MATCH lookup, independent of planner admission. */
@Category(SequentialTest.class)
public class BackReferenceLinkFieldsTest extends DbTestBase {

  private final Object savedCap = GlobalConfiguration.QUERY_PREFILTER_MAX_RIDSET_SIZE.getValue();

  @After
  public void restoreLimits() {
    GlobalConfiguration.QUERY_PREFILTER_MAX_RIDSET_SIZE.setValue(savedCap);
  }

  /** Required-target MATCH queries must retain every subclass neighbor and apply the filter. */
  @Test
  public void realMatchSubclassOut() {
    checkQuery("out", "L", "L2", "L3");
  }

  @Test
  public void realMatchMixedOut() {
    checkQuery("out", "L", "L", "L3");
  }

  @Test
  public void realMatchSubclassIn() {
    checkQuery("in", "L", "L2", "L3");
  }

  @Test
  public void realMatchBothOneSideAbsent() {
    checkQuery("both", "L", "L2", "L3");
  }

  @Test
  public void realMatchBaseE() {
    checkQuery("out", "E", "L2", "L3");
  }

  private void checkQuery(String direction, String label, String... classes) {
    var savedThreshold = GlobalConfiguration.QUERY_MATCH_HASH_JOIN_THRESHOLD.getValue();
    GlobalConfiguration.QUERY_MATCH_HASH_JOIN_THRESHOLD.setValue(0L);
    try {
      schema();
      session.execute("create class F extends E").close();
      session.begin();
      var anchor = session.newVertex("V");
      var source = session.newVertex("V");
      session.newRegularEdge("F", anchor, source);
      session.newRegularEdge("L3", session.newVertex("V"), anchor).delete();
      var expected = new java.util.HashSet<RID>();
      for (int i = 0; i < 100; i++) {
        var candidate = session.newVertex("V");
        session.newRegularEdge("H", source, candidate);
        if (i < 60) {
          expected.add(candidate.getIdentity());
          if (direction.equals("in")) {
            session.newRegularEdge(classes[i % classes.length], anchor, candidate);
          } else {
            session.newRegularEdge(classes[i % classes.length], candidate, anchor);
          }
        }
      }
      String query = "match {rid: " + anchor.getIdentity()
          + ", as:a}.out('F'){as:s}.out('H'){as:c}."
          + direction + "('" + label + "'){as:z, where:(@rid = $matched.a.@rid)} return c";
      try (var result = session.query(query)) {
        var actual = new java.util.HashSet<RID>();
        for (var row : result.toList()) {
          actual.add(com.jetbrains.youtrackdb.internal.core.sql.executor.TraversalPreFilterHelper
              .toRid(row.getProperty("c")));
        }
        assertEquals(expected, actual);
        var plan = result.getExecutionPlan();
        assertTrue(plan.prettyPrint(0, 2), plan.getSteps().stream()
            .filter(MatchStep.class::isInstance).map(MatchStep.class::cast)
            .anyMatch(step -> step.edge.getPreFilterAppliedCount() > 0));
      }
      session.rollback();
    } finally {
      GlobalConfiguration.QUERY_MATCH_HASH_JOIN_THRESHOLD.setValue(savedThreshold);
    }
  }

  private static final String ANCHOR_RID = "@rid = $matched.a.@rid";
  private static final int NEIGHBORS = 400;
  private static final int LINKED = 30;

  /** NL2: Optional both() must keep candidates that have no link to the anchor. */
  @Test
  public void optionalBothKeepsUnlinkedCandidates() {
    checkOptionalTarget("both('J')", ANCHOR_RID, "J");
  }

  /** NL2: Optional out() with subclass-only links must keep unlinked candidates too. */
  @Test
  public void optionalOutKeepsUnlinkedCandidates() {
    // A second RID comparison excludes the correlated optional hash join without using recursion.
    checkOptionalTarget("out('L')", ANCHOR_RID + " and @rid <> $matched.s.@rid", "L2");
  }

  private void checkOptionalTarget(String hop, String condition, String linkClass) {
    schema();
    session.execute("create class F extends E").close();
    session.execute("create class J extends E").close();
    session.begin();
    var anchor = namedVertex("anchor");
    var source = namedVertex("s0");
    session.newRegularEdge("F", anchor, source);
    var expected = new ArrayList<String>();
    for (int i = 0; i < NEIGHBORS; i++) {
      var candidate = "h0_" + i;
      var vertex = namedVertex(candidate);
      session.newRegularEdge("H", source, vertex);
      if (i < LINKED) {
        session.newRegularEdge(linkClass, vertex, anchor);
      }
      expected.add("s0/" + candidate + "/" + (i < LINKED ? "anchor" : "null"));
    }
    var query = startAt(anchor.getIdentity()) + ".out('H'){as:c}." + hop
        + "{as:t,optional:true,where:(" + condition + ")}" + ROW_PROJECTION;
    checkRejectedLookup(query, expected, MatchStep.class, OptionalMatchStep.class, true);
  }

  /** NL3: outV() after outE() tests the source endpoint, not the destination. */
  @Test
  public void sameEndpointKeepsOutgoingSubclassEdges() {
    schema();
    session.execute("create class F extends E").close();
    session.execute("create class K extends E").close();
    session.execute("create class K2 extends K").close();
    session.begin();
    var anchor = namedVertex("anchor");
    session.newRegularEdge("F", anchor, anchor);
    for (int i = 0; i < NEIGHBORS; i++) {
      var candidate = namedVertex("k" + i);
      session.newRegularEdge("K2", anchor, candidate).setProperty("name", "e" + i);
      if (i < LINKED) {
        // The old lookup reads these incoming edges, none of which P can emit.
        session.newRegularEdge("K2", candidate, anchor);
      }
    }
    var query = startAt(anchor.getIdentity()) + ".outE('K'){as:c}.outV()"
        + "{as:t,where:(" + ANCHOR_RID + ")}" + ROW_PROJECTION;
    var expected = IntStream.range(0, NEIGHBORS)
        .mapToObj(i -> "anchor/e" + i + "/anchor").toList();
    checkRejectedLookup(query, expected, MatchStep.class, MatchStep.class, true);
  }

  /** OS-1: The optional source of a reversed J must keep all null result rows. */
  @Test
  public void optionalSourceOfReversedHopKeepsNullRows() {
    var anchor = recursionGraph();
    var query = reversedHopQuery(anchor, true);
    var expected = IntStream.range(0, 3).boxed()
        .flatMap(i -> Collections.nCopies(NEIGHBORS, "s" + i + "/null/null").stream())
        .toList();
    checkRejectedLookup(query, expected, OptionalMatchStep.class, OptionalMatchStep.class, false);
  }

  /** A depth-two P must reach valid grandchildren behind unlinked neighbors. */
  @Test
  public void depthTwoKeepsGrandchildren() {
    var anchor = recursionGraph();
    var expected = depthOneRows("h");
    expected.addAll(List.of("s0/g0/anchor", "s1/g1/anchor"));
    checkRejectedLookup(recursionQuery(anchor, "out('H')", ",maxDepth:2"), expected,
        MatchStep.class, MatchStep.class, true);
  }

  /** WHILE is not eligible even when the ordinary traversal stops after one hop. */
  @Test
  public void whileWithDepthOneDoesNotAttachLookup() {
    var anchor = recursionGraph();
    checkRejectedLookup(recursionQuery(anchor, "out('H')", ",while:(true),maxDepth:1"),
        depthOneRows("h"), MatchStep.class, MatchStep.class, true);
  }

  /** Forward out() at depth one keeps the matching start and direct neighbors. */
  @Test
  public void depthOneOutKeepsLookup() {
    var anchor = recursionGraph();
    checkAppliedLookup(recursionQuery(anchor, "out('H')", ",maxDepth:1"),
        depthOneRows("h"), true, 3, "L");
  }

  /** Written in() at depth one also keeps the matching start and direct neighbors. */
  @Test
  public void depthOneInKeepsLookup() {
    var anchor = recursionGraph();
    checkAppliedLookup(recursionQuery(anchor, "in('I')", ",maxDepth:1"),
        depthOneRows("i"), true, 2, "L");
  }

  /** The depth-one lookup preserves the original depth and path of retained rows. */
  @Test
  public void depthOneMetadataKeepsLookup() {
    var anchor = recursionGraph();
    var expected = depthOneRows("h").stream().map(row -> {
      var name = row.split("/")[1];
      return row + (name.equals("s0") ? "/0/[]" : "/1/[" + fixtureIds.get(name) + "]");
    }).toList();
    var query = recursionQuery(anchor, "out('H')", ",maxDepth:1,depthAlias:d,pathAlias:p");
    checkAppliedLookup(query + ", d as depth, p as path", expected, true, 3, "L");
  }

  /** A non-mutating depth-one target condition still tests the start and each retained neighbor. */
  @Test
  public void depthOneTargetConditionKeepsLookup() {
    var anchor = recursionGraph();
    var query = recursionQuery(anchor, "out('H')",
        ",maxDepth:1,where:(name in ['s0','h0_0','h1_1','h0_30','h1_30'])");
    checkAppliedLookup(query,
        List.of("s0/h0_0/anchor", "s0/s0/anchor", "s1/h1_1/anchor"), true, 3, "L");
  }

  /** Reversing J into a required target keeps the normalized vertex lookup. */
  @Test
  public void requiredReversedHopKeepsLookup() {
    var anchor = recursionGraph();
    var expected = depthOneRows("h");
    expected.removeFirst();
    checkAppliedLookup(reversedHopQuery(anchor, false), expected, false, 3, "L");
  }

  /** Both directions in J contribute neighbors to the attached lookup. */
  @Test
  public void requiredBothKeepsLookup() {
    var anchor = recursionGraph();
    session.newRegularEdge("L2", session.load(anchor), session.load(fixtureIds.get("h0_30")));
    var expected = depthOneRows("h");
    expected.removeFirst();
    expected.add("s0/h0_30/anchor");
    checkAppliedLookup(recursionQuery(anchor, "out('H')", "").replace(".out('L')", ".both('L')"),
        expected, true, 3, "L");
  }

  /** A vertex hop with an inner-quoted label keeps exact rows and applies P's lookup. */
  @Test
  public void innerQuotedVertexHopKeepsLookup() {
    var anchor = recursionGraph();
    session.newRegularEdge("L2", session.load(anchor), session.load(fixtureIds.get("h0_30")));
    var expected = depthOneRows("h");
    expected.removeFirst();
    expected.add("s0/h0_30/anchor");
    var query = recursionQuery(anchor, "out('H')", "").replace(".out('L')", ".both(\"'L'\")");
    checkInnerQuotedLabelLookup(query, expected, 3);
  }

  /** Forward outE enforces its inner-quoted label and applies P's edge RID lookup. */
  @Test
  public void innerQuotedProducerKeepsPairedLookup() {
    var fixture = pairedEdgeGraph(true);
    // The explicit class keeps class inference separate from lookup admission.
    var query = startAt(fixture.anchor()) + ".outE(\"'L'\"){as:c,class:L}"
        + ".inV(){as:t,where:(" + ANCHOR_RID + ")}" + ROW_PROJECTION;
    checkInnerQuotedLabelLookup(query, fixture.rows(), 1);
  }

  private void checkInnerQuotedLabelLookup(String query, List<String> expected,
      int expectedApplications) {
    var threshold = GlobalConfiguration.QUERY_MATCH_HASH_JOIN_THRESHOLD;
    var minBag = GlobalConfiguration.QUERY_PREFILTER_MIN_LINKBAG_SIZE;
    var savedThreshold = threshold.getValue();
    var savedMinimum = minBag.getValue();
    try {
      threshold.setValue(0L);
      minBag.setValue(Integer.MAX_VALUE);
      var disabled = runPlainMatch(query, MatchStep.class, MatchStep.class, true);
      assertEquals("prefilter disabled", 0, disabled.applied());
      assertRows("prefilter disabled", expected, disabled.rows());

      minBag.setValue(savedMinimum);
      var active = runPlainMatch(query, MatchStep.class, MatchStep.class, true);
      assertRows("prefilter enabled", disabled.rows(), active.rows());
      assertEquals(query, expectedApplications, active.applied());
      assertTrue(query, active.descriptor() instanceof RidFilterDescriptor.EdgeRidLookup);
      assertEquals("L", ((RidFilterDescriptor.EdgeRidLookup) active.descriptor()).edgeClassName());
    } finally {
      threshold.setValue(savedThreshold);
      minBag.setValue(savedMinimum);
      session.rollback();
    }
  }

  /** The paired outE and inV traversals retain their edge RID lookup. */
  @Test
  public void outEToInVKeepsLookup() {
    checkPairedEdgeLookup(true, true);
  }

  /** The paired inE and outV traversals retain their edge RID lookup. */
  @Test
  public void inEToOutVKeepsLookup() {
    checkPairedEdgeLookup(false, true);
  }

  /** A reversed, unlabeled inE runs as inV and uses the forward outE label. */
  @Test
  public void outEToReversedInEKeepsLookup() {
    checkPairedEdgeLookup(true, false);
  }

  /** A reversed, unlabeled outE runs as outV and uses the forward inE label. */
  @Test
  public void inEToReversedOutEKeepsLookup() {
    checkPairedEdgeLookup(false, false);
  }

  /** A dynamic outE label is evaluated at traversal time, not during lookup admission. */
  @Test
  public void dynamicProducerLabelDoesNotAttachLookup() {
    var fixture = pairedEdgeGraph(true);
    // An explicit class keeps root estimation from treating the label expression as a class.
    var query = startAt(fixture.anchor()) + ".outE(coalesce(kind,'L')){as:c,class:L}"
        + ".inV('L'){as:t,where:(" + ANCHOR_RID + ")}" + ROW_PROJECTION;
    checkRejectedLookup(query, fixture.rows(), MatchStep.class, MatchStep.class, true);
  }

  private void checkPairedEdgeLookup(boolean outbound, boolean forwardJoin) {
    var fixture = pairedEdgeGraph(outbound);
    var producer = outbound ? ".outE('L'){as:c}" : ".inE('L'){as:c}";
    var target = "{as:t,where:(" + ANCHOR_RID + ")}";
    var join = forwardJoin ? (outbound ? ".inV()" : ".outV()") + target
        : ", " + target + (outbound ? ".inE()" : ".outE()") + "{as:c}";
    checkAppliedLookup(startAt(fixture.anchor()) + producer + join + ROW_PROJECTION,
        fixture.rows(), forwardJoin, 1, "L");
  }

  private record PairedEdgeGraph(RID anchor, List<String> rows) {
  }

  private PairedEdgeGraph pairedEdgeGraph(boolean outbound) {
    schema();
    session.execute("create class F extends E").close();
    session.begin();
    var anchor = namedVertex("anchor");
    var source = namedVertex("s0");
    session.newRegularEdge("F", anchor, source);
    var expected = new ArrayList<String>();
    for (int i = 0; i < NEIGHBORS; i++) {
      var other = i < LINKED ? anchor : namedVertex("v" + i);
      var edge = outbound ? session.newRegularEdge("L2", source, other)
          : session.newRegularEdge("L2", other, source);
      edge.setProperty("name", "e" + i);
      if (i < LINKED) {
        expected.add("s0/e" + i + "/anchor");
      }
    }
    return new PairedEdgeGraph(anchor.getIdentity(), expected);
  }

  /** An optional part must not suppress or contaminate a required lookup on the same P. */
  @Test
  public void optionalPartLeavesRequiredLookup() {
    var anchor = recursionGraph();
    // Link only one of the required matches on the optional branch. The others must survive.
    session.newRegularEdge("J", session.load(fixtureIds.get("h0_0")), session.load(anchor));
    var expected = depthOneRows("h");
    expected.removeFirst();
    var rows = expected.stream()
        .map(row -> row + (row.equals("s0/h0_0/anchor") ? "/anchor" : "/null")).toList();
    var query = startAt(anchor) + ".out('H'){as:c}.out('L'){as:t,where:(" + ANCHOR_RID + ")}, "
        + "{as:c}.both('J'){as:extra,optional:true,where:(" + ANCHOR_RID + ")}"
        + ROW_PROJECTION + ", extra.name as extra";
    checkAppliedLookup(query, rows, true, 3, "L");
  }

  private void checkAppliedLookup(String query, List<String> expected, boolean forwardJoin,
      int expectedApplications, String label) {
    var setting = GlobalConfiguration.QUERY_MATCH_HASH_JOIN_THRESHOLD;
    var saved = setting.getValue();
    try {
      setting.setValue(0L);
      var run = runPlainMatch(query, MatchStep.class, MatchStep.class, forwardJoin);
      assertRows(query, expected, run.rows());
      assertEquals(query, expectedApplications, run.applied());
      assertTrue(query, run.descriptor() instanceof RidFilterDescriptor.EdgeRidLookup);
      assertEquals(label, ((RidFilterDescriptor.EdgeRidLookup) run.descriptor()).edgeClassName());
    } finally {
      setting.setValue(saved);
      session.rollback();
    }
  }

  private final Map<String, RID> fixtureIds = new HashMap<>();

  private static final String ROW_PROJECTION = " return s.name as sn, c.name as cn, t.name as tn";

  private static String startAt(RID anchor) {
    return "match {rid:" + anchor + ",as:a}.out('F'){as:s}";
  }

  private static String recursionQuery(RID anchor, String hop, String constraints) {
    return startAt(anchor) + "." + hop + "{as:c" + constraints + "}.out('L')"
        + "{as:t,where:(" + ANCHOR_RID + ")}" + ROW_PROJECTION;
  }

  private static String reversedHopQuery(RID anchor, boolean optional) {
    return startAt(anchor) + ".out('H'){as:c" + (optional ? ",optional:true" : "") + "}, "
        + "{as:t,where:(" + ANCHOR_RID + ")}.in('L'){as:c}" + ROW_PROJECTION;
  }

  private Vertex namedVertex(String name) {
    var vertex = session.newVertex("V");
    vertex.setProperty("name", name);
    fixtureIds.put(name, vertex.getIdentity());
    return vertex;
  }

  private RID recursionGraph() {
    schema();
    session.execute("create class F extends E").close();
    session.execute("create class I extends E").close();
    session.execute("create class J extends E").close();
    session.begin();
    var anchor = namedVertex("anchor");
    for (int i = 0; i < 3; i++) {
      var start = namedVertex("s" + i);
      session.newRegularEdge("F", anchor, start);
      if (i == 0) {
        session.newRegularEdge("L2", start, anchor);
      }
      for (int n = 0; n < NEIGHBORS; n++) {
        var neighbor = namedVertex("h" + i + "_" + n);
        session.newRegularEdge("H", start, neighbor);
        if (i < 2) {
          var inbound = namedVertex("i" + i + "_" + n);
          session.newRegularEdge("I", inbound, start);
          if (n < LINKED) {
            session.newRegularEdge("L2", neighbor, anchor);
            session.newRegularEdge("L2", inbound, anchor);
          } else if (n == LINKED) {
            var grandchild = namedVertex("g" + i);
            session.newRegularEdge("H", neighbor, grandchild);
            session.newRegularEdge("L2", grandchild, anchor);
          }
        }
      }
    }
    return anchor.getIdentity();
  }

  private static ArrayList<String> depthOneRows(String prefix) {
    var rows = new ArrayList<String>();
    rows.add("s0/s0/anchor");
    for (int i = 0; i < 2; i++) {
      for (int n = 0; n < LINKED; n++) {
        rows.add("s" + i + "/" + prefix + i + "_" + n + "/anchor");
      }
    }
    return rows;
  }

  private void checkRejectedLookup(String query, List<String> expected,
      Class<? extends MatchStep> producerKind, Class<? extends MatchStep> joinKind,
      boolean forwardJoin) {
    var threshold = GlobalConfiguration.QUERY_MATCH_HASH_JOIN_THRESHOLD;
    var minBag = GlobalConfiguration.QUERY_PREFILTER_MIN_LINKBAG_SIZE;
    var savedThreshold = threshold.getValue();
    var savedMinimum = minBag.getValue();
    try {
      threshold.setValue(0L);
      minBag.setValue(Integer.MAX_VALUE);
      assertRows("prefilter disabled", expected,
          runPlainMatch(query, producerKind, joinKind, forwardJoin).rows());
      minBag.setValue(savedMinimum);
      var active = runPlainMatch(query, producerKind, joinKind, forwardJoin);
      var evidence = "applied=" + active.applied() + ", descriptor=" + active.descriptor();
      assertRows(evidence, expected, active.rows());
      assertFalse(evidence, hasBackReference(active.descriptor()));
    } finally {
      threshold.setValue(savedThreshold);
      minBag.setValue(savedMinimum);
      session.rollback();
    }
  }

  private static boolean hasBackReference(RidFilterDescriptor descriptor) {
    return descriptor instanceof RidFilterDescriptor.EdgeRidLookup
        || descriptor instanceof RidFilterDescriptor.Composite composite
            && composite.descriptors().stream()
                .anyMatch(BackReferenceLinkFieldsTest::hasBackReference);
  }

  private record PlainMatchRun(List<String> rows, RidFilterDescriptor descriptor, int applied) {
  }

  private PlainMatchRun runPlainMatch(String query, Class<? extends MatchStep> producerKind,
      Class<? extends MatchStep> joinKind, boolean forwardJoin) {
    try (var result = session.query(query)) {
      var rows = result.toList().stream().map(row -> {
        var projected = row.getProperty("sn") + "/" + row.getProperty("cn")
            + "/" + row.getProperty("tn");
        if (row.getPropertyNames().contains("depth")) {
          projected += "/" + row.getProperty("depth") + "/" + row.getProperty("path");
        }
        if (query.endsWith("extra.name as extra")) {
          projected += "/" + row.getProperty("extra");
        }
        return projected;
      }).toList();
      var plan = result.getExecutionPlan();
      var steps = plan.getSteps();
      assertFalse(plan.prettyPrint(0, 2), steps.stream()
          .anyMatch(step -> step instanceof BackRefHashJoinStep || step instanceof HashJoinMatchStep
              || step instanceof CorrelatedOptionalHashJoinStep
              || step instanceof InvertedWhileHashJoinStep
              || step instanceof IndexOrderedEdgeStep));
      var hops = steps.stream().filter(MatchStep.class::isInstance).map(MatchStep.class::cast)
          .toList();
      var composite = query.endsWith("extra.name as extra");
      assertEquals(plan.prettyPrint(0, 2), composite ? 4 : 3, hops.size());
      var producer = hops.get(1);
      var join = hops.stream().filter(hop -> "t".equals(
          hop.edge.out ? hop.edge.edge.in.alias : hop.edge.edge.out.alias))
          .findFirst().orElseThrow();
      if (composite) {
        assertEquals(1L, hops.stream().filter(OptionalMatchStep.class::isInstance).count());
      }
      assertEquals(plan.prettyPrint(0, 2), producerKind, producer.getClass());
      assertEquals(plan.prettyPrint(0, 2), joinKind, join.getClass());
      assertEquals(plan.prettyPrint(0, 2), forwardJoin, join.edge.out);
      return new PlainMatchRun(rows, producer.edge.getIntersectionDescriptor(),
          producer.edge.getPreFilterAppliedCount());
    }
  }

  private static void assertRows(String context, List<String> expected, List<String> actual) {
    assertEquals(context + ", row count", expected.size(), actual.size());
    assertEquals(context + ", rows and multiplicity", expected.stream().sorted().toList(),
        actual.stream().sorted().toList());
  }

  /** Wide directional estimates reject before iteration, but a larger forward bag builds. */
  @Test
  public void wideEstimateRejectsBeforeBuild() {
    schema();
    for (int i = 0; i < 50; i++) {
      session.execute("create class Wide" + i + " extends L").close();
    }
    session.begin();
    var anchor = session.newVertex("V");
    for (int i = 0; i < 100; i++) {
      session.newRegularEdge("Wide" + i % 50, session.newVertex("V"), anchor);
    }
    var ctx = context();
    var descriptor = org.mockito.Mockito.spy(lookup("L", "both", anchor.getIdentity(), ctx, false));
    var edge = traversal(descriptor);
    assertNull(edge.resolvePreFilter(ctx, 60));
    org.mockito.Mockito.verify(descriptor, org.mockito.Mockito.never())
        .resolve(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    for (int i = 0; i < 100; i++) {
      assertNull(edge.resolvePreFilter(ctx, 60));
    }
    assertEquals(100, edge.resolvePreFilter(ctx, 200).size());
    org.mockito.Mockito.verify(descriptor).prepare(ctx, anchor.getIdentity());
    session.rollback();
  }

  /** Rejected estimates share the 64-key bound and do not survive an execution copy. */
  @Test
  public void rejectedLookupCacheIsBoundedAndRestarted() {
    schema();
    session.begin();
    var ctx = context();
    var expression = mock(SQLExpression.class);
    var descriptor = org.mockito.Mockito.spy(
        new RidFilterDescriptor.EdgeRidLookup("L", "both", expression, false));
    var edge = traversal(descriptor);
    var anchors = new ArrayList<RID>();
    for (int i = 0; i < 65; i++) {
      var anchor = session.newVertex("V");
      var neighbor = session.newVertex("V");
      for (int j = 0; j < 100; j++) {
        session.newRegularEdge("L2", neighbor, anchor);
      }
      anchors.add(anchor.getIdentity());
      when(expression.execute((Result) null, ctx)).thenReturn(anchor.getIdentity());
      assertNull(edge.resolvePreFilter(ctx, 60));
    }
    // Key 65 is not retained. The first key still is.
    assertNull(edge.resolvePreFilter(ctx, 60));
    when(expression.execute((Result) null, ctx)).thenReturn(anchors.getFirst());
    assertNull(edge.resolvePreFilter(ctx, 60));
    org.mockito.Mockito.verify(descriptor, org.mockito.Mockito.times(66))
        .prepare(org.mockito.ArgumentMatchers.eq(ctx), org.mockito.ArgumentMatchers.any());
    // A restart reads the updated bags rather than reusing the rejected estimate.
    VertexEntityImpl first = session.getActiveTransaction().load(anchors.getFirst());
    var edges = new ArrayList<com.jetbrains.youtrackdb.internal.core.db.record.record.Edge>();
    first.getEdges(Direction.IN, "L2").forEach(edges::add);
    for (int i = 0; i < 80; i++) {
      edges.get(i).delete();
    }
    assertEquals(1, edge.copy().resolvePreFilter(ctx, 60).size());
    session.rollback();
  }

  /** The planner's edge-RID reader must retain all sixty subclass edge identities. */
  @Test
  public void realMatchEdgeRids() {
    var saved = GlobalConfiguration.QUERY_MATCH_HASH_JOIN_THRESHOLD.getValue();
    GlobalConfiguration.QUERY_MATCH_HASH_JOIN_THRESHOLD.setValue(0L);
    try {
      schema();
      session.execute("create class F extends E").close();
      session.begin();
      var anchor = session.newVertex("V");
      var source = session.newVertex("V");
      session.newRegularEdge("F", anchor, source);
      var expected = new java.util.HashSet<RID>();
      for (int i = 0; i < 100; i++) {
        var edge = session.newRegularEdge("L3", source,
            i < 60 ? anchor : session.newVertex("V"));
        if (i < 60) {
          expected.add(edge.getIdentity());
        }
      }
      String query = "match {rid:" + anchor.getIdentity()
          + ",as:a}.out('F'){as:s}.outE('L'){as:c}.inV()"
          + "{as:z,where:(@rid=$matched.a.@rid)} return c";
      try (var result = session.query(query)) {
        var actual = new java.util.HashSet<RID>();
        result.toList().forEach(row -> actual.add(
            com.jetbrains.youtrackdb.internal.core.sql.executor.TraversalPreFilterHelper
                .toRid(row.getProperty("c"))));
        assertEquals(expected, actual);
        assertTrue(result.getExecutionPlan().prettyPrint(0, 2),
            result.getExecutionPlan().getSteps().stream()
                .filter(MatchStep.class::isInstance).map(MatchStep.class::cast)
                .anyMatch(step -> step.edge.getPreFilterAppliedCount() > 0));
      }
      session.rollback();
    } finally {
      GlobalConfiguration.QUERY_MATCH_HASH_JOIN_THRESHOLD.setValue(saved);
    }
  }

  /** A cached plan built before a schema change must resolve the new hierarchy on first use. */
  @Test
  public void realCachedPlanAfterSchemaChange() {
    checkPlanLifecycle(false, false);
  }

  /** Restart must refresh a used MATCH reader after a schema change. */
  @Test
  public void realPlanResetAfterSchemaChange() {
    checkPlanLifecycle(true, false);
  }

  /** Restart must reach MATCH readers nested inside a Cartesian component. */
  @Test
  public void realCartesianResetAfterCommittedEdge() {
    checkPlanLifecycle(true, true);
  }

  private void checkPlanLifecycle(boolean runBefore, boolean cartesian) {
    var saved = GlobalConfiguration.QUERY_MATCH_HASH_JOIN_THRESHOLD.getValue();
    GlobalConfiguration.QUERY_MATCH_HASH_JOIN_THRESHOLD.setValue(0L);
    try {
      schema();
      session.execute("create class F extends E").close();
      session.execute("create class Other extends E").close();
      session.begin();
      var anchor = session.newVertex("V");
      var source = session.newVertex("V");
      session.newRegularEdge("F", anchor, source);
      var expected = new ArrayList<RID>();
      for (int i = 0; i < 100; i++) {
        var candidate = session.newVertex("V");
        session.newRegularEdge("H", source, candidate);
        if (i < 60) {
          expected.add(candidate.getIdentity());
          session.newRegularEdge(i < 30 || cartesian ? "L2" : "Other", candidate, anchor);
        }
      }
      session.commit();
      session.begin();
      String query = "match {rid:" + anchor.getIdentity()
          + ",as:a}.out('F'){as:s}.out('H'){as:c}.out('L')"
          + "{as:z,where:(@rid=$matched.a.@rid)}"
          + (cartesian ? ", {rid:" + source.getIdentity() + ",as:ind}" : "")
          + " return c";
      var ctx = context();
      var statement =
          (com.jetbrains.youtrackdb.internal.core.sql.parser.SQLMatchStatement) com.jetbrains.youtrackdb.internal.core.sql.SQLEngine
              .parse(query, session);
      var plan = statement.createExecutionPlan(ctx, false);
      if (runBefore) {
        assertPlanRows(plan, ctx, expected.subList(0, cartesian ? 60 : 30));
      }
      session.commit();
      if (cartesian) {
        session.begin();
        var candidate = session.newVertex("V");
        session.newRegularEdge("H", session.load(source.getIdentity()), candidate);
        session.newRegularEdge("L3", candidate, session.load(anchor.getIdentity()));
        expected.add(candidate.getIdentity());
        session.commit();
      } else {
        var schema = session.getMetadata().getSchema();
        schema.getClass("Other").addSuperClass(schema.getClass("L"));
      }
      session.begin();
      if (runBefore) {
        plan.reset(ctx);
      }
      assertPlanRows(plan, ctx, expected);
      assertTrue(plan.prettyPrint(0, 2), hasAppliedFilter(plan));
      session.rollback();
    } finally {
      GlobalConfiguration.QUERY_MATCH_HASH_JOIN_THRESHOLD.setValue(saved);
    }
  }

  private boolean hasAppliedFilter(
      com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan plan) {
    for (var step : plan.getSteps()) {
      if (step instanceof MatchStep match && match.edge.getPreFilterAppliedCount() > 0) {
        return true;
      }
      if (step instanceof com.jetbrains.youtrackdb.internal.core.sql.executor.CartesianProductStep) {
        try {
          var field = step.getClass().getDeclaredField("subPlans");
          field.setAccessible(true);
          for (var nested : (java.util.List<?>) field.get(step)) {
            if (hasAppliedFilter(
                (com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan) nested)) {
              return true;
            }
          }
        } catch (ReflectiveOperationException e) {
          throw new AssertionError(e);
        }
      }
    }
    return false;
  }

  private void assertPlanRows(
      com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan plan,
      BasicCommandContext ctx, java.util.List<RID> expected) {
    var actual = new java.util.HashSet<RID>();
    var stream = plan.start();
    try {
      while (stream.hasNext(ctx)) {
        actual.add(com.jetbrains.youtrackdb.internal.core.sql.executor.TraversalPreFilterHelper
            .toRid(stream.next(ctx).getProperty("c")));
      }
    } finally {
      stream.close(ctx);
    }
    assertEquals(new java.util.HashSet<>(expected), actual);
  }

  /** Every reusable SELECT container forwards reset to the MATCH sub-plan it owns. */
  @Test
  public void containersForwardReset() throws ReflectiveOperationException {
    var ctx = context();
    var nested =
        mock(com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan.class);
    var product = new com.jetbrains.youtrackdb.internal.core.sql.executor.CartesianProductStep(
        ctx, false);
    product.addSubPlan(nested);
    product.reset();
    new com.jetbrains.youtrackdb.internal.core.sql.executor.SubQueryStep(
        nested, ctx, ctx, false).reset();
    new com.jetbrains.youtrackdb.internal.core.sql.executor.ParallelExecStep(
        java.util.List.of(nested), ctx, false).reset();
    var constructor = com.jetbrains.youtrackdb.internal.core.sql.executor.GlobalLetQueryStep.class
        .getDeclaredConstructor(
            com.jetbrains.youtrackdb.internal.core.sql.parser.SQLIdentifier.class,
            com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan.class,
            com.jetbrains.youtrackdb.internal.core.command.CommandContext.class, boolean.class);
    constructor.setAccessible(true);
    constructor.newInstance(
        new com.jetbrains.youtrackdb.internal.core.sql.parser.SQLIdentifier("nested"),
        nested, ctx, false).reset();
    org.mockito.Mockito.verify(nested, org.mockito.Mockito.times(4)).reset(ctx);
  }

  private void schema() {
    session.execute("create class L extends E").close();
    session.execute("create class L2 extends L").close();
    session.execute("create class L3 extends L2").close();
    session.execute("create class H extends E").close();
  }

  private BasicCommandContext context() {
    var ctx = new BasicCommandContext();
    ctx.setDatabaseSession(session);
    return ctx;
  }

  private RidFilterDescriptor.EdgeRidLookup lookup(
      String label, String direction, RID target, BasicCommandContext ctx, boolean edges) {
    var expression = mock(SQLExpression.class);
    when(expression.execute((Result) null, ctx)).thenReturn(target);
    return new RidFilterDescriptor.EdgeRidLookup(label, direction, expression, edges);
  }

  private EdgeTraversal traversal(RidFilterDescriptor descriptor) {
    var a = new PatternNode();
    a.alias = "a";
    var b = new PatternNode();
    b.alias = "b";
    a.addEdge(new SQLMatchPathItem(-1), b);
    var edge = new EdgeTraversal(a.out.iterator().next(), true);
    edge.setIntersectionDescriptor(descriptor);
    return edge;
  }

  /**
   * Builds a real 100-entry forward bag. Sixty candidates link back to the anchor.
   * Applying the traverser's filter must retain all sixty and record actual activation.
   */
  private void check(String label, String direction, String... classes) {
    schema();
    session.begin();
    var anchor = session.newVertex("V");
    var source = session.newVertex("V");
    var expected = new ArrayList<RID>();
    for (int i = 0; i < 100; i++) {
      var candidate = session.newVertex("V");
      session.newRegularEdge("H", source, candidate);
      if (i < 60) {
        expected.add(candidate.getIdentity());
        String type = classes[i % classes.length];
        if (direction.equals("in")) {
          session.newRegularEdge(type, anchor, candidate);
        } else {
          session.newRegularEdge(type, candidate, anchor);
        }
      }
    }
    var ctx = context();
    var desc = lookup(label, direction, anchor.getIdentity(), ctx, false);
    var edge = traversal(desc);
    var traverser = new MatchEdgeTraverser(null, edge);
    var filtered = (Iterable<?>) traverser.applyPreFilter(
        source.getVertices(Direction.OUT, "H"), ctx);
    var actual = new ArrayList<RID>();
    for (var item : filtered) {
      actual.add(((VertexEntityImpl) item).getIdentity());
    }
    assertEquals(new java.util.HashSet<>(expected), new java.util.HashSet<>(actual));
    assertEquals("The real forward bag must be filtered", 1, edge.getPreFilterAppliedCount());
    assertEquals(60, edge.getPreFilterRidSetSize());
    session.rollback();
  }

  /** A missing parent bag must not hide subclass-only outgoing links. */
  @Test
  public void subclassOnlyOut() {
    check("L", "out", "L2");
  }

  /** A nonempty parent bag must not hide siblings stored in a subclass bag. */
  @Test
  public void mixedParentAndSubclassIn() {
    check("L", "in", "L", "L2");
  }

  /** Recursive expansion includes the grandchild, even with no child bag. */
  @Test
  public void severalSubclassLevels() {
    check("L", "out", "L", "L3");
  }

  /** Explicit E includes its bare-prefix bag and current schema subclasses. */
  @Test
  public void baseEdgeClass() {
    check("E", "out", "E", "L3");
  }

  /** BOTH must work with only incoming fields on the anchor. */
  @Test
  public void bothWithOutgoingSideAbsent() {
    check("L", "both", "L2", "L3");
  }

  /**
   * Duplicate directions, self-loops and parallel edges contribute entries to the cap,
   * but only distinct neighbors to the post-build ratio. The summed 129 exceeds 80.
   * Five additional incoming-only neighbors also prove that both directions are read.
   */
  @Test
  public void bothUsesDistinctCountAfterBuild() {
    schema();
    session.begin();
    var anchor = session.newVertex("V");
    for (int i = 0; i < 60; i++) {
      var neighbor = session.newVertex("V");
      session.newRegularEdge("L", anchor, neighbor);
      session.newRegularEdge("L2", neighbor, anchor);
    }
    session.newRegularEdge("L", anchor, anchor);
    session.newRegularEdge("L", anchor, anchor);
    for (int i = 0; i < 5; i++) {
      session.newRegularEdge("L3", session.newVertex("V"), anchor);
    }
    var ctx = context();
    var edge = traversal(lookup("L", "both", anchor.getIdentity(), ctx, false));
    assertEquals(66, edge.resolvePreFilter(ctx, 100).size());
    assertEquals(1, edge.getPreFilterAppliedCount());
    session.rollback();
  }

  /** Edge-mode collects all primary RIDs rather than the repeated neighbor RID. */
  @Test
  public void edgeRidModeIncludesSubclassEdges() {
    schema();
    session.begin();
    var anchor = session.newVertex("V");
    var neighbor = session.newVertex("V");
    var expected = new ArrayList<RID>();
    for (int i = 0; i < 60; i++) {
      expected.add(session.newRegularEdge(i % 2 == 0 ? "L" : "L3", neighbor, anchor)
          .getIdentity());
    }
    var ctx = context();
    var edge = traversal(lookup("L", "out", anchor.getIdentity(), ctx, true));
    var set = edge.resolvePreFilter(ctx, 100);
    assertEquals(60, set.size());
    expected.forEach(rid -> assertTrue(set.contains(rid)));
    assertEquals(1, edge.getPreFilterAppliedCount());
    session.rollback();
  }

  /** Each bag fits the cap, but their total exceeds it, so MATCH must fall back. */
  @Test
  public void aggregateCapRejectsBuild() {
    schema();
    session.begin();
    var anchor = session.newVertex("V");
    for (int i = 0; i < 60; i++) {
      session.newRegularEdge(i % 2 == 0 ? "L" : "L2", session.newVertex("V"), anchor);
    }
    var ctx = context();
    var desc = lookup("L", "out", anchor.getIdentity(), ctx, false);
    assertEquals(60, desc.estimatedSize(ctx, anchor.getIdentity()));
    GlobalConfiguration.QUERY_PREFILTER_MAX_RIDSET_SIZE.setValue(50);
    var edge = traversal(desc);
    assertNull(edge.resolvePreFilter(ctx, 100));
    assertEquals(PreFilterSkipReason.CAP_EXCEEDED, edge.getLastSkipReason());
    assertNull(desc.resolve(ctx, anchor.getIdentity()));
    session.rollback();
  }

  @Test
  public void retryAfterRatioRejectionIncludesNewSubclassField() {
    schema();
    session.begin();
    var anchor = session.newVertex("V");
    var oldNeighbor = session.newVertex("V");
    for (int i = 0; i < 100; i++) {
      session.newRegularEdge("L", oldNeighbor, anchor);
    }
    var ctx = context();
    var edge = traversal(lookup("L", "out", anchor.getIdentity(), ctx, false));
    assertNull(edge.resolvePreFilter(ctx, 60));
    assertEquals(PreFilterSkipReason.OVERLAP_RATIO_TOO_HIGH, edge.getLastSkipReason());

    var newNeighbor = session.newVertex("V");
    session.newRegularEdge("L2", newNeighbor, anchor);
    var set = edge.resolvePreFilter(ctx, 200);
    assertTrue("Retry must include the newly created subclass bag",
        set.contains(newNeighbor.getIdentity()));
    assertTrue(set.contains(oldNeighbor.getIdentity()));
    assertEquals(2, set.size());
    session.rollback();
  }

  @Test
  public void retryAfterRatioRejectionAbortsWhenExistingBagGrowsPastCap() {
    GlobalConfiguration.QUERY_PREFILTER_MAX_RIDSET_SIZE.setValue(150);
    schema();
    session.begin();
    var anchor = session.newVertex("V");
    var neighbor = session.newVertex("V");
    for (int i = 0; i < 100; i++) {
      session.newRegularEdge("L", neighbor, anchor);
    }
    var ctx = context();
    var edge = traversal(lookup("L", "out", anchor.getIdentity(), ctx, false));
    assertNull(edge.resolvePreFilter(ctx, 60));
    assertEquals(PreFilterSkipReason.OVERLAP_RATIO_TOO_HIGH, edge.getLastSkipReason());

    // All entries have the same secondary RID. Counting distinct RIDs would miss the cap.
    for (int i = 0; i < 51; i++) {
      session.newRegularEdge("L", neighbor, anchor);
    }
    assertNull("The retry must not publish a set built from more than 150 entries",
        edge.resolvePreFilter(ctx, 200));
    assertEquals(PreFilterSkipReason.BUILD_FAILED, edge.getLastSkipReason());
    assertEquals(0, edge.getPreFilterAppliedCount());
    session.rollback();
  }

  /** Pending additions and removals, including temporary RIDs, must be reflected. */
  @Test
  public void pendingTransactionEdits() {
    schema();
    session.begin();
    var anchor = session.newVertex("V");
    var removed = session.newRegularEdge("L2", session.newVertex("V"), anchor);
    removed.delete();
    var added = session.newVertex("V");
    session.newRegularEdge("L3", added, anchor);
    var ctx = context();
    var edge = traversal(lookup("L", "out", anchor.getIdentity(), ctx, false));
    var set = edge.resolvePreFilter(ctx, 100);
    assertEquals(1, set.size());
    assertTrue(set.contains(added.getIdentity()));
    assertEquals(1, edge.getPreFilterAppliedCount());
    session.rollback();
  }

  /**
   * SELECT keeps its literal bag even when a subclass has LINKLIST storage.
   * MATCH rejects the incomplete build and leaves the original condition in control.
   */
  @Test
  public void selectKeepsSingleFieldAndMatchFallsBack() throws ReflectiveOperationException {
    schema();
    session.execute("create class Anchor extends V").close();
    session.execute("create class Source extends V").close();
    session.execute("create property Anchor.in_L2 LINKLIST").close();
    session.begin();
    var anchor = session.newVertex("Anchor");
    var source = session.newVertex("Source");
    for (int i = 0; i < 100; i++) {
      var candidate = session.newVertex("V");
      session.newRegularEdge("H", source, candidate);
      if (i < 60) {
        session.newRegularEdge(i < 30 ? "L" : "L2", candidate, anchor);
      }
    }
    session.commit();
    session.begin();
    var ctx = context();
    var desc = lookup("L", "out", anchor.getIdentity(), ctx, false);
    assertEquals(-1, desc.estimatedSize(ctx, anchor.getIdentity()));
    var edge = traversal(desc);
    assertNull(edge.resolvePreFilter(ctx, 100));
    assertEquals(PreFilterSkipReason.BUILD_FAILED, edge.getLastSkipReason());
    String query = "select from (select expand(out('H')) from Source)"
        + " where out('L').@rid = " + anchor.getIdentity();
    // The literal SELECT descriptor ignores subclass fields, as tracked by YTDB-1644.
    var legacy = new RidFilterDescriptor.EdgeRidLookup(
        "L", "out", desc.targetRidExpression(), false, true);
    assertEquals("Literal SELECT bag", 30, legacy.resolve(ctx, anchor.getIdentity()).size());
    var result = session.query(query);
    var rows = result.toList();
    // The baseline query returns 60 rows. Inspect its planned reader as well as pinning rows.
    assertEquals(result.getExecutionPlan().prettyPrint(0, 2), 60, rows.size());
    var subPlanField = com.jetbrains.youtrackdb.internal.core.sql.executor.SubQueryStep.class
        .getDeclaredField("subExecutionPlan");
    subPlanField.setAccessible(true);
    var innerPlan =
        (com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan) subPlanField
            .get(result.getExecutionPlan().getSteps().getFirst());
    var expand = innerPlan.getSteps().stream()
        .filter(com.jetbrains.youtrackdb.internal.core.sql.executor.ExpandStep.class::isInstance)
        .findFirst().orElseThrow();
    var descriptorField = com.jetbrains.youtrackdb.internal.core.sql.executor.ExpandStep.class
        .getDeclaredField("ridFilterDescriptor");
    descriptorField.setAccessible(true);
    var plannedLookup = (RidFilterDescriptor) descriptorField.get(expand);
    assertEquals(30, plannedLookup.resolve(ctx, anchor.getIdentity()).size());
    assertTrue(result.getExecutionPlan().prettyPrint(0, 2).contains("rid filter: out('L')"));
    session.rollback();
  }

  /**
   * A copied SELECT plan executes the pushed-down ExpandStep. Its exact RID result
   * pins the literal parent field, not MATCH's hierarchy-aware reading.
   */
  @Test
  public void copiedSelectPlanAppliesLiteralRidFilter() {
    schema();
    session.begin();
    var anchor = session.newVertex("V");
    var expected = new java.util.HashSet<RID>();
    for (int i = 0; i < 100; i++) {
      var candidate = session.newVertex("V");
      if (i < 60) {
        session.newRegularEdge(i < 30 ? "L" : "L2", candidate, anchor);
        if (i < 30) {
          expected.add(candidate.getIdentity());
        }
      }
    }
    var ctx = context();
    String query = "select from (select expand(@rid) from V) where out('L').@rid = "
        + anchor.getIdentity();
    try (var result = session.query(query)) {
      // Direct execution retains the original WHERE. Copy rebuilds the pushed-down chain.
      assertEquals(60, result.toList().size());
      var original =
          (com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan) result
              .getExecutionPlan();
      var copied = original.copy(ctx);
      assertTrue(copied.prettyPrint(0, 2).contains("rid filter: out('L')"));
      var actual = new java.util.HashSet<RID>();
      var stream = copied.start();
      try {
        while (stream.hasNext(ctx)) {
          actual.add(stream.next(ctx).asEntity().getIdentity());
        }
      } finally {
        stream.close(ctx);
        copied.close();
      }
      // The removed outer predicate cannot produce this strict 30-of-60 subset.
      assertEquals(expected, actual);
    }
    session.rollback();
  }

  /** A lookup planned before a hierarchy change resolves the execution-time snapshot. */
  @Test
  public void schemaChangeAfterPlanning() {
    schema();
    session.execute("create class Other extends E").close();
    session.begin();
    var anchor = session.newVertex("V");
    session.newRegularEdge("Other", session.newVertex("V"), anchor);
    session.commit();
    var ctx = context();
    var edge = traversal(lookup("L", "out", anchor.getIdentity(), ctx, false));
    var schema = session.getMetadata().getSchema();
    schema.getClass("Other").addSuperClass(schema.getClass("L"));
    session.begin();
    assertEquals(1, edge.resolvePreFilter(ctx, 100).size());
    assertEquals(1, edge.getPreFilterAppliedCount());
    session.rollback();
  }

  /**
   * Planning predates a hierarchy change. A second pass on the same plain MATCH step
   * must discard its old RID set and use the new session-visible schema snapshot.
   */
  @Test
  public void restartAfterSchemaChange() {
    schema();
    session.execute("create class Other extends E").close();
    session.begin();
    var anchor = session.newVertex("V");
    var oldNeighbor = session.newVertex("V");
    var newNeighbor = session.newVertex("V");
    session.newRegularEdge("L", oldNeighbor, anchor);
    session.newRegularEdge("Other", newNeighbor, anchor);
    session.commit();
    var ctx = context();
    var desc = lookup("L", "out", anchor.getIdentity(), ctx, false);
    var step = new MatchStep(ctx, traversal(desc), false);
    session.begin();
    assertEquals(1, step.edge.resolvePreFilter(ctx, 100).size());
    session.commit();
    var schema = session.getMetadata().getSchema();
    schema.getClass("Other").addSuperClass(schema.getClass("L"));
    step.reset();
    org.junit.Assert.assertNotSame(desc, step.edge.getIntersectionDescriptor());
    session.begin();
    var set = step.edge.resolvePreFilter(ctx, 100);
    assertEquals(2, set.size());
    assertTrue(set.contains(newNeighbor.getIdentity()));
    assertEquals(1, step.edge.getPreFilterAppliedCount());
    session.rollback();
  }
}
