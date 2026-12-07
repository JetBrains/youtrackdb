package com.jetbrains.youtrackdb.internal.core.gremlin.translator.step;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.Assert.assertThrows;

import com.jetbrains.youtrackdb.api.gremlin.tokens.YTDBQueryConfigParam;
import com.jetbrains.youtrackdb.internal.core.gremlin.GraphBaseTest;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraphInternal;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.GremlinToMatchStrategy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.tinkerpop.gremlin.process.traversal.Order;
import org.apache.tinkerpop.gremlin.process.traversal.P;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.Traverser;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__;
import org.apache.tinkerpop.gremlin.process.traversal.step.GValue;
import org.apache.tinkerpop.gremlin.process.traversal.step.util.BulkSet;
import org.apache.tinkerpop.gremlin.process.traversal.util.TraversalInterruptedException;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.junit.Before;
import org.junit.Test;

public class YTDBChildrenLinkExclusionStepTest extends GraphBaseTest {

  private static final String KEY = "excluded";
  private Vertex parent;
  private Vertex late;
  private Vertex early;
  private Vertex first;
  private Vertex second;
  private Vertex third;
  private Vertex fourth;

  @Before
  public void seed() {
    session.createVertexClass("Parent");
    session.createVertexClass("Child");
    var target = session.createVertexClass("Target");
    session.getMetadata().getSchema().createClass("Subtarget", target);
    session.createEdgeClass("ParentLink");
    session.createEdgeClass("TargetLink");
    parent = graph.addVertex(T.label, "Parent");
    late = graph.addVertex(T.label, "Child", "rank", 2);
    early = graph.addVertex(T.label, "Child", "rank", 1);
    first = graph.addVertex(T.label, "Target");
    second = graph.addVertex(T.label, "Target");
    third = graph.addVertex(T.label, "Target");
    fourth = graph.addVertex(T.label, "Subtarget");
    graph.tx().commit();
  }

  @Test
  public void emptyPrefixAndChildrenWithoutTargetsBothReturnTheWholeClass() {
    assertParity(List.of(first, second, third, fourth), List.of());
    linkChildren();
    assertParity(List.of(first, second, third, fourth), List.of());
  }

  @Test
  public void sortedChildrenSetBatchOrderAndRepeatedTargetsHaveCountOne() {
    linkChildren();
    late.addEdge("TargetLink", first);
    late.addEdge("TargetLink", second);
    early.addEdge("TargetLink", second);
    third.addEdge("TargetLink", early);
    graph.tx().commit();
    assertParity(List.of(third, fourth), List.of(entry(second, 1), entry(first, 1)));
  }

  @Test
  public void subclassesAreScannedAndExcludedWithTheSamePolymorphicRule() {
    linkChildren();
    late.addEdge("TargetLink", fourth);
    var survivingSubclass = graph.addVertex(T.label, "Subtarget");
    graph.tx().commit();
    assertParity(List.of(first, second, third, survivingSubclass), List.of(entry(fourth, 1)));
    var exactLabel = snapshot(nativeTail(false));
    assertThat(exactLabel.rows()).containsExactlyInAnyOrder(first.id(), second.id(), third.id());
    assertThat(snapshot(fused(false))).isEqualTo(exactLabel);
  }

  @Test
  public void scanAndExpansionSeePendingCreationsDeletionsAndLinks() {
    linkChildren();
    var pending = graph.addVertex(T.label, "Target");
    third.remove();
    early.addEdge("TargetLink", second);
    assertParity(List.of(first, pending, fourth), List.of(entry(second, 1)));
  }

  @Test
  public void resetAfterFullReadDeduplicatesAgainAndIncrementsExistingCounts() {
    repeatedTarget();
    var expected = nativeTail(true);
    var actual = fused(true);
    for (long count : List.of(1L, 2L)) {
      assertThat(snapshot(actual)).isEqualTo(snapshot(expected));
      assertThat(entries(actual)).containsExactly(entry(second, count));
      expected.reset();
      actual.reset();
    }
  }

  @Test
  public void cloneBeforeDemandAndCloneAfterFullReadMatchNative() {
    repeatedTarget();
    for (boolean afterRead : List.of(false, true)) {
      var expected = nativeTail(true);
      var actual = fused(true);
      if (afterRead) {
        assertThat(snapshot(actual)).isEqualTo(snapshot(expected));
      }
      var expectedClone = expected.clone();
      var actualClone = actual.clone();
      assertThat(snapshot(actualClone)).isEqualTo(snapshot(expectedClone));
      if (afterRead) {
        assertThat(collection(actualClone)).isSameAs(collection(actual));
        assertThat(entries(actual)).containsExactly(entry(second, 2));
        assertThat(entries(actual)).isEqualTo(entries(expected));
        assertThat(activeScans()).isEmpty();
      } else {
        assertThat(snapshot(actual)).isEqualTo(snapshot(expected));
      }
    }
  }

  @Test
  public void cloneWhileOpenStartsItsOwnScanAndDoesNotCloseTheOriginal() throws Exception {
    repeatedTarget();
    var baseline = snapshot(nativeTail(true));
    try (var actual = fused(true)) {
      assertThat(actual.next().id()).isEqualTo(baseline.rows().getFirst());
      var originalScan = activeScans().getFirst();
      try (var copy = actual.clone()) {
        assertThat(activeScans()).containsExactly(originalScan);
        assertThat(copy.next().id()).isEqualTo(baseline.rows().getFirst());
        assertThat(activeScans()).hasSize(2).contains(originalScan);
        assertThat(ids(copy.toList()))
            .isEqualTo(baseline.rows().subList(1, baseline.rows().size()));
      }
      assertThat(activeScans()).containsExactly(originalScan);
      assertThat(ids(actual.toList()))
          .isEqualTo(baseline.rows().subList(1, baseline.rows().size()));
      assertThat(entries(actual)).containsExactly(entry(second, 2));
    }
    assertThat(activeScans()).isEmpty();
  }

  @Test
  public void replacingTheCollectionBetweenPullsChangesMembership() throws Exception {
    var order = nativeTail(true).toList();
    linkChildren();
    early.addEdge("TargetLink", order.getLast());
    graph.tx().commit();
    try (var expected = nativeTail(true); var actual = fused(true)) {
      assertThat(actual.next().id()).isEqualTo(expected.next().id())
          .isEqualTo(order.getFirst().id());
      assertThat(entries(actual)).isEqualTo(entries(expected))
          .containsExactly(entry(order.getLast(), 1));
      var replacement = List.of(GValue.of("replacement", order.get(1)));
      expected.getSideEffects().set(KEY, replacement);
      actual.getSideEffects().set(KEY, replacement);
      assertThat(ids(actual.toList())).isEqualTo(ids(expected.toList()))
          .containsExactlyElementsOf(ids(order.subList(2, order.size())));
      assertThat(collection(actual)).isSameAs(replacement);
    }
  }

  @Test
  public void nonpositiveCountsInLiveBulkSetDoNotExcludeVertices() throws Exception {
    var order = nativeTail(true).toList();
    try (var expected = nativeTail(true); var actual = fused(true)) {
      assertThat(actual.next().id()).isEqualTo(expected.next().id())
          .isEqualTo(order.getFirst().id());
      var replacement = new BulkSet<Vertex>();
      replacement.add(order.get(1), 0L);
      replacement.add(order.get(2), -1L);
      replacement.add(order.getLast(), 1L);
      expected.getSideEffects().set(KEY, replacement);
      actual.getSideEffects().set(KEY, replacement);
      assertThat(ids(actual.toList())).isEqualTo(ids(expected.toList()))
          .containsExactlyElementsOf(ids(order.subList(1, 3)));
      assertThat(collection(actual)).isSameAs(replacement);
    }
  }

  @Test
  public void aggregateStaysEmptyUntilTheSortedInputIsDrained() {
    repeatedTarget();
    var nativeSamples = new ArrayList<List<Map.Entry<Object, Long>>>();
    var fusedSamples = new ArrayList<List<Map.Entry<Object, Long>>>();
    var expected = nativeTail(prefix(true).sideEffect(
        traverser -> sampleSecondChild(traverser, nativeSamples)));
    var actual = fused(prefix(true).sideEffect(
        traverser -> sampleSecondChild(traverser, fusedSamples)), true);
    assertThat(snapshot(actual)).isEqualTo(snapshot(expected));
    assertThat(nativeSamples).containsExactly(List.of());
    assertThat(fusedSamples).isEqualTo(nativeSamples);
    assertThat(entries(actual)).containsExactly(entry(second, 1));
  }

  @Test
  public void firstDemandOpensScanAndPartialCloseReleasesIt() throws Exception {
    repeatedTarget();
    var expected = snapshot(nativeTail(true));
    try (var actual = fused(true)) {
      assertThat(actual.getSideEffects().exists(KEY)).isTrue();
      actual.applyStrategies();
      assertThat(entries(actual)).isEmpty();
      assertThat(activeScans()).isEmpty();
      assertThat(actual.next().id()).isEqualTo(expected.rows().getFirst());
      assertThat(entries(actual)).isEqualTo(expected.entries());
      assertThat(activeScans()).hasSize(1);
    }
    assertThat(activeScans()).isEmpty();
  }

  @Test
  public void resetReleasesPartialScanAndExhaustionReleasesTheNextOne() throws Exception {
    repeatedTarget();
    try (var expected = nativeTail(true); var actual = fused(true)) {
      assertThat(actual.next().id()).isEqualTo(expected.next().id());
      assertThat(entries(actual)).isEqualTo(entries(expected));
      // Close the native run so only the fused scan remains in the registry.
      expected.close();
      expected.reset();
      assertThat(activeScans()).hasSize(1);
      actual.reset();
      assertThat(activeScans()).isEmpty();
      var rows = new ArrayList<>();
      while (actual.hasNext()) {
        rows.add(actual.next().id());
      }
      assertThat(rows).isEqualTo(ids(expected.toList()));
      assertThat(entries(actual)).isEqualTo(entries(expected));
      assertThat(activeScans()).isEmpty();
    }
  }

  @Test
  public void predicateFailureReleasesAnAlreadyOpenScan() throws Exception {
    repeatedTarget();
    try (var expected = nativeTail(true); var actual = fused(true)) {
      assertThat(actual.next().id()).isEqualTo(expected.next().id());
      assertThat(entries(actual)).isEqualTo(entries(expected));
      var scans = activeScans();
      assertThat(scans).hasSize(2);
      expected.getSideEffects().set(KEY, "not a collection");
      actual.getSideEffects().set(KEY, "not a collection");
      assertThrows(ClassCastException.class, actual::next);
      assertThat(activeScans()).hasSize(1).isSubsetOf(scans);
      assertThrows(ClassCastException.class, expected::next);
    }
    assertThat(activeScans()).isEmpty();
  }

  @Test
  public void interruptedFirstHasNextCanRetryWithoutReset() throws Exception {
    assertInterruptedFirstPullCanRetry(true);
  }

  @Test
  public void interruptedFirstNextCanRetryWithoutReset() throws Exception {
    assertInterruptedFirstPullCanRetry(false);
  }

  @Test
  public void interruptedOpenScanContinuesAndCloseReleasesIt() throws Exception {
    var rowCount = nativeTail(true).toList().size();
    try (var expected = nativeTail(true); var actual = fused(true)) {
      assertThat(actual.next().id()).isEqualTo(expected.next().id());
      assertThat(entries(actual)).isEqualTo(entries(expected));
      var scans = activeScans();
      assertThat(scans).hasSize(2);
      interruptPull(expected::hasNext);
      interruptPull(actual::hasNext);
      assertThat(activeScans()).containsExactlyInAnyOrderElementsOf(scans);
      assertThat(ids(actual.next(rowCount - 1))).isEqualTo(ids(expected.next(rowCount - 1)))
          .hasSize(rowCount - 1);
      assertThat(entries(actual)).isEqualTo(entries(expected));
      assertThat(activeScans()).containsExactlyInAnyOrderElementsOf(scans);
    }
    assertThat(activeScans()).isEmpty();
  }

  @Test
  public void interruptedInputDrainCanRetryWithTheSameNativeResults() throws Exception {
    linkChildren();
    late.addEdge("TargetLink", second);
    graph.tx().commit();
    try (var expected = nativeTail(prefix(true).sideEffect(this::interruptOnFirstChild));
        var actual = fused(prefix(true).sideEffect(this::interruptOnFirstChild), true)) {
      assertInputDrainInterrupted(expected);
      assertInputDrainInterrupted(actual);
      assertThat(snapshot(actual)).isEqualTo(snapshot(expected));
      assertThat(entries(actual)).containsExactly(entry(second, 1));
    }
  }

  @Test
  public void interruptedInputDrainKeepsDistinctTargetsWithoutPublishingEarly() throws Exception {
    linkChildren();
    early.addEdge("TargetLink", first);
    late.addEdge("TargetLink", second);
    graph.tx().commit();
    var expected = snapshot(nativeTail(true));
    try (var actual = fused(prefix(true).sideEffect(this::interruptOnFirstChild), true)) {
      assertInputDrainInterrupted(actual);
      assertThat(snapshot(actual)).isEqualTo(expected);
      assertThat(entries(actual)).containsExactly(entry(first, 1), entry(second, 1));
    }
  }

  private void interruptOnFirstChild(Traverser<Vertex> traverser) {
    if (traverser.get().equals(early)) {
      Thread.currentThread().interrupt();
    }
  }

  private void assertInputDrainInterrupted(Traversal.Admin<?, Vertex> traversal) {
    try {
      assertThrows(TraversalInterruptedException.class, traversal::hasNext);
      assertThat(entries(traversal)).isEmpty();
      assertThat(activeScans()).isEmpty();
    } finally {
      Thread.interrupted();
    }
  }

  private void assertInterruptedFirstPullCanRetry(boolean useHasNext) throws Exception {
    repeatedTarget();
    try (var expected = nativeTail(true); var actual = fused(true)) {
      expected.applyStrategies();
      actual.applyStrategies();
      interruptPull(useHasNext ? expected::hasNext : expected::next);
      interruptPull(useHasNext ? actual::hasNext : actual::next);
      assertThat(activeScans()).isEmpty();
      assertThat(entries(actual)).isEmpty();
      if (useHasNext) {
        assertThat(expected.hasNext()).isTrue();
        assertThat(actual.hasNext()).isTrue();
      } else {
        assertThat(actual.next().id()).isEqualTo(expected.next().id());
      }
      assertThat(snapshot(actual)).isEqualTo(snapshot(expected));
      assertThat(entries(actual)).containsExactly(entry(second, 1));
    }
  }

  private static void interruptPull(Runnable pull) {
    try {
      Thread.currentThread().interrupt();
      assertThrows(TraversalInterruptedException.class, pull::run);
    } finally {
      Thread.interrupted();
    }
  }

  private void sampleSecondChild(
      Traverser<Vertex> traverser, List<List<Map.Entry<Object, Long>>> samples) {
    if (traverser.get().equals(late)) {
      var batch = traverser.<BulkSet<Vertex>>sideEffects(KEY);
      var sample = new ArrayList<Map.Entry<Object, Long>>();
      batch.forEach((vertex, count) -> sample.add(entry(vertex, count)));
      samples.add(sample);
    }
  }

  private void linkChildren() {
    late.addEdge("ParentLink", parent);
    early.addEdge("ParentLink", parent);
  }

  private void repeatedTarget() {
    linkChildren();
    late.addEdge("TargetLink", second);
    early.addEdge("TargetLink", second);
    graph.tx().commit();
  }

  private GraphTraversal<Vertex, Vertex> prefix(boolean polymorphic) {
    return graph.traversal().withoutStrategies(GremlinToMatchStrategy.class)
        .with(YTDBQueryConfigParam.polymorphicQuery.name(), polymorphic)
        .V(parent.id()).hasLabel("Parent").in("ParentLink").hasLabel("Child")
        .order().by("rank", Order.asc);
  }

  private Traversal.Admin<?, Vertex> nativeTail(boolean polymorphic) {
    return nativeTail(prefix(polymorphic));
  }

  private Traversal.Admin<?, Vertex> nativeTail(GraphTraversal<Vertex, Vertex> input) {
    return input.out("TargetLink").dedup().aggregate(KEY).fold()
        .flatMap(__.V().hasLabel("Target").where(P.without(KEY))).asAdmin();
  }

  private Traversal.Admin<?, Vertex> fused(boolean polymorphic) {
    return fused(prefix(polymorphic), polymorphic);
  }

  private Traversal.Admin<?, Vertex> fused(
      GraphTraversal<Vertex, Vertex> input, boolean polymorphic) {
    var prefix = input.asAdmin();
    return prefix.addStep(new YTDBChildrenLinkExclusionStep(prefix, "TargetLink", KEY, "Target",
        polymorphic));
  }

  private void assertParity(List<Vertex> rows, List<Map.Entry<Object, Long>> entries) {
    var nativeRun = snapshot(nativeTail(true));
    assertThat(nativeRun.rows()).containsExactlyInAnyOrderElementsOf(ids(rows));
    assertThat(nativeRun.entries()).isEqualTo(entries);
    assertThat(snapshot(fused(true))).isEqualTo(nativeRun);
  }

  private static Snapshot snapshot(Traversal.Admin<?, Vertex> traversal) {
    return new Snapshot(ids(traversal.toList()), entries(traversal));
  }

  private static List<Object> ids(List<Vertex> vertices) {
    return vertices.stream().map(Vertex::id).toList();
  }

  private static Map.Entry<Object, Long> entry(Vertex vertex, long count) {
    return Map.entry(vertex.id(), count);
  }

  private static Object collection(Traversal.Admin<?, Vertex> traversal) {
    return traversal.getSideEffects().get(KEY);
  }

  private static List<Map.Entry<Object, Long>> entries(Traversal.Admin<?, Vertex> traversal) {
    var value = collection(traversal);
    assertThat(value).isExactlyInstanceOf(BulkSet.class);
    var result = new ArrayList<Map.Entry<Object, Long>>();
    ((BulkSet<?>) value).forEach((vertex, count) -> result.add(entry((Vertex) vertex, count)));
    return result;
  }

  private List<String> activeScans() {
    var db = ((YTDBGraphInternal) graph).tx().getDatabaseSession();
    return List.copyOf(db.getActiveQueries().keySet());
  }

  private record Snapshot(List<Object> rows, List<Map.Entry<Object, Long>> entries) {
  }
}
