package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.core.command.CommandContext;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.gremlin.GraphBaseTest;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.YTDBStrategyUtil;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import org.apache.tinkerpop.gremlin.process.traversal.P;
import org.apache.tinkerpop.gremlin.process.traversal.Pop;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__;
import org.apache.tinkerpop.gremlin.process.traversal.lambda.ValueTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.step.ByModulating;
import org.apache.tinkerpop.gremlin.structure.T;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;

/** Preparation-only cache tests never install a partial execution boundary. */
public class PrivateCandidatePreparationTest extends GraphBaseTest {

  // Frozen structural tokens include settings, root count, operands and labels. These constants
  // are not computed with the resolver under test. Values used as bindings remain separate.
  private static final String DECLARED_HEADER = "poly:1:1elv:1:0oim:1:1pb:1:-T:1:";
  private static final String DECLARED_SOURCE =
      "S:65:org.apache.tinkerpop.gremlin.process.traversal.step.map.GraphStepL:0:"
          + "gv:1:1ids:1:0hc:1:0";
  private static final String DECLARED_LABEL =
      "S:66:org.apache.tinkerpop.gremlin.process.traversal.step.filter.HasStepL:0:"
          + "H:1:13:labbi:56:org.apache.tinkerpop.gremlin.process.traversal.Compare$12:eq"
          + "sc:16:java.lang.String15:CandidatePerson";
  private static final String DECLARED_HOP =
      "S:66:org.apache.tinkerpop.gremlin.process.traversal.step.map.VertexStepL:0:"
          + "dir:3:OUTre:1:0el:1:14:candidateKnows";
  private static final String DECLARED_LIMIT =
      "S:74:org.apache.tinkerpop.gremlin.process.traversal.step.filter.RangeGlobalStepL:0:"
          + "lo:1:0hi:1:2";
  private static final String DECLARED_FULL =
      DECLARED_HEADER + "4" + DECLARED_SOURCE + DECLARED_LABEL + DECLARED_HOP + DECLARED_LIMIT;

  private Traversal.Admin<?, ?> declaredRoot() {
    return graph.traversal().V().hasLabel("CandidatePerson")
        .out("candidateKnows").limit(2).asAdmin();
  }

  private PrivateCandidatePreparation.Declaration declaration(Traversal.Admin<?, ?> root,
      String shape, int cut) {
    return new PrivateCandidatePreparation.Declaration(root, shape, cut);
  }

  private Traversal.Admin<?, ?> declaredCountRoot() {
    return graph.traversal().V().hasLabel("CandidatePerson")
        .out("candidateKnows").count().asAdmin();
  }

  /** Exact forcing overrides a real plain decision, even on a fully supported longer root. */
  @Test
  public void declaredFullSupportedRootSelectsExactPlainPrefix() {
    var root = declaredCountRoot();
    var shape = partialExtraction(root).key().toString();
    var preparation = preparation(false);
    try (var normal = preparation.prepare(root, policy)) {
      assertThat(normal.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.FULL_SUPPORTED);
      assertThat(normal.extent()).isEqualTo(4);
    }
    try (var plain = preparation.prepare(graph.traversal().V().hasLabel("CandidatePerson")
        .optional(__.out("unused")).asAdmin(), policy)) {
      assertThat(plain.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.PLAIN);
      assertThat(plain.plan()).isNull();
    }
    walks.set(0);
    builds.set(0);
    try (var selected = preparation.prepare(root, policy,
        declaration(root, shape, 2))) {
      assertThat(selected.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
      assertThat(selected.extent()).isEqualTo(2);
      assertThat(selected.cacheHit()).isFalse();
      assertThat(selected.plan()).isNotNull();
      assertThat(selected.bindings()).isEmpty();
    }
    assertThat(walks).hasValue(2);
    assertThat(builds).hasValue(1);
    assertThat(TranslatorEquivalenceSupport.countBoundarySteps(root)).isZero();
  }

  /**
   * Empty and nonempty excluding policies refuse the same partial root unforced, but a matching
   * declaration supplies admission for literal cut two. Removing it restores unforced refusal.
   */
  @Test
  public void declaredAdmissionReplacesOnlyEmptyOrExcludingPolicyMembership() {
    for (var cuts : List.of(Set.<Integer>of(), Set.of(3))) {
      var excluding = new PrivateCandidatePreparation.Policy(cuts);
      // The native optional suffix prevents full-query support from masking cut admission.
      var root = graph.traversal().V().out("candidateKnows")
          .optional(__.out("unused")).asAdmin();
      assertThat(root.getSteps()).hasSize(3);
      var declared = declaration(root, partialExtraction(root).key().toString(), 2);
      try (var probe = new PublicationProbe()) {
        var prepare = probe.prepare();
        for (int invocation = 0; invocation < 2; invocation++) {
          try (var refused = prepare.prepare(root, excluding)) {
            assertThat(refused.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.CUT_ADMISSION);
            assertThat(refused.extent()).isEqualTo(-1);
            assertThat(refused.plan()).isNull();
            // Unforced refusals remain eligible for ordinary private cache reuse.
            assertThat(refused.cacheHit()).isEqualTo(invocation != 0);
          }
          org.mockito.Mockito.clearInvocations(probe.cache);
          try (var selected = prepare.prepare(root, excluding, declared)) {
            assertThat(selected.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
            assertThat(selected.extent()).isEqualTo(2);
            assertThat(selected.plan()).isNotNull();
            assertThat(selected.cacheHit()).isFalse();
            assertThat(selected.bindings()).isEmpty();
          }
          verify(probe.cache, never()).getTranslationEntry(any(Object.class), any());
          verify(probe.cache, never()).getTranslationEntry(any(Object.class), any(),
              org.mockito.ArgumentMatchers.anyLong());
          verify(probe.cache, never()).putTranslationInternal(any(Object.class), any(), any(),
              org.mockito.ArgumentMatchers.anyLong(), any());
          verify(probe.cache, never()).putTranslationInternal(any(Object.class), any(), any(),
              org.mockito.ArgumentMatchers.anyLong());
          verify(probe.cache, never()).getInternal(any(), any(), any());
          verify(probe.cache, never()).templateInternal(any(), any());
        }
      }
      try (var refused = preparation(false).prepare(root, excluding)) {
        assertThat(refused.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.CUT_ADMISSION);
        assertThat(refused.plan()).isNull();
      }
      assertThat(TranslatorEquivalenceSupport.countBoundarySteps(root)).isZero();
    }
  }

  /**
   * A valid matching declaration with either excluding policy still refuses one-bulk source state.
   * The same root refuses unforced too, while the otherwise identical normal source selects two.
   */
  @Test
  public void declaredAdmissionReplacementRetainsPairedSourceStateProtection() {
    for (var cuts : List.of(Set.<Integer>of(), Set.of(3))) {
      var excluding = new PrivateCandidatePreparation.Policy(cuts);
      var root = graph.traversal().withBulk(false).V().out("candidateKnows")
          .optional(__.out("unused")).asAdmin();
      var declared = declaration(root, partialExtraction(root).key().toString(), 2);
      var prepare = preparation(false);
      for (boolean forced : List.of(false, true)) {
        int before = builds.get();
        try (var refused = prepare.prepare(root, excluding, forced ? declared : null)) {
          assertThat(refused.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SOURCE_STATE);
          assertThat(refused.extent()).isEqualTo(-1);
          assertThat(refused.plan()).isNull();
          assertThat(refused.cacheHit()).isFalse();
        }
        assertThat(builds).hasValue(before);
      }
      var normal = graph.traversal().V().out("candidateKnows")
          .optional(__.out("unused")).asAdmin();
      try (var selected = prepare.prepare(normal, excluding,
          declaration(normal, partialExtraction(normal).key().toString(), 2))) {
        assertThat(selected.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
        assertThat(selected.extent()).isEqualTo(2);
        assertThat(selected.plan()).isNotNull();
      }
      assertThat(TranslatorEquivalenceSupport.countBoundarySteps(root)).isZero();
    }
  }

  /** Invalid declarations never consult a resident or reinterpret a full-length cut. */
  @Test
  public void declaredInvalidShapeAndStrictDomainBypassCacheAndWalker() {
    try (var probe = new PublicationProbe()) {
      var preparation = probe.prepare();
      var root = declaredRoot();
      org.mockito.Mockito.clearInvocations(probe.cache);
      for (int cut : new int[] {Integer.MIN_VALUE, -1, 0, 4, 5, Integer.MAX_VALUE}) {
        try (var refused = preparation.prepare(root, policy,
            declaration(root, DECLARED_FULL, cut))) {
          assertThat(refused.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.DECLARED_DOMAIN);
          assertThat(refused.extent()).isEqualTo(-1);
          assertThat(refused.plan()).isNull();
          assertThat(refused.cacheHit()).isFalse();
        }
      }
      try (var refused = preparation.prepare(root, policy,
          declaration(root, DECLARED_FULL + "drift", 2))) {
        assertThat(refused.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.DECLARED_SHAPE);
      }
      var single = graph.traversal().V().asAdmin();
      try (var refused = preparation.prepare(single, policy,
          declaration(single, DECLARED_HEADER + "1" + DECLARED_SOURCE, 1))) {
        assertThat(refused.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.DECLARED_DOMAIN);
      }
      verify(probe.cache, never()).getTranslationEntry(any(Object.class), any());
      verify(probe.cache, never()).getTranslationEntry(any(Object.class), any(),
          org.mockito.ArgumentMatchers.anyLong());
      verify(probe.cache, never()).putTranslationInternal(any(Object.class), any(), any(),
          org.mockito.ArgumentMatchers.anyLong(), any());
      verify(probe.cache, never()).putTranslationInternal(any(Object.class), any(), any(),
          org.mockito.ArgumentMatchers.anyLong());
      assertThat(probe.originals).isEmpty();
    }
    assertThat(walks).hasValue(0);
  }

  /** A folded source cut is terminal, even though cut two is safe and supported. */
  @Test
  public void declaredFoldedCutDoesNotTryAnotherCompletion() {
    var root = declaredRoot();
    var preparation = preparation(false);
    try (var refused = preparation.prepare(root, policy, declaration(root, DECLARED_FULL, 1))) {
      assertThat(refused.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.FOLD_CUT);
      assertThat(refused.plan()).isNull();
    }
    assertThat(walks).hasValue(1);
    assertThat(builds).hasValue(0);
  }

  /** Source-only forcing counts the source and still leaves one outer step. */
  @Test
  public void declaredSourceOnlyCutAndLostCompletionHaveDistinctOutcomes() {
    var root = graph.traversal().V().out("candidateKnows").optional(__.out("unused")).asAdmin();
    var shape = partialExtraction(root).key().toString();
    try (var result = preparation(false).prepare(root, policy, declaration(root, shape, 1))) {
      assertThat(result.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
      assertThat(result.extent()).isEqualTo(1);
    }
    // A native identity step is not a productive completed MATCH unit.
    var nativeRoot = graph.traversal().V().identity().out("candidateKnows").asAdmin();
    assertDeclaredRefusal(nativeRoot, 2, PrivatePrefixDiscovery.Reason.DECLARED_COMPLETION);
  }

  /** Root positions exclude children and include transparent and multi-step recogniser units. */
  @Test
  public void declaredTransparentAndMultiStepUnitsResolveLiteralRootPositions() {
    var transparent = graph.traversal().V().hasLabel("CandidatePerson").barrier()
        .out("candidateKnows").optional(__.out("unused")).asAdmin();
    assertThat(transparent.getSteps()).hasSize(5);
    var shape = partialExtraction(transparent).key().toString();
    try (var selected = preparation(false).prepare(transparent, policy,
        declaration(transparent, shape, 4))) {
      assertThat(selected.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
      assertThat(selected.extent()).isEqualTo(4);
    }
    var multi = graph.traversal().V().hasLabel("CandidatePerson")
        .outE("candidateKnows").inV().optional(__.has("age", 40)).asAdmin();
    assertThat(multi.getSteps()).hasSize(5);
    assertDeclaredRefusal(multi, 3, PrivatePrefixDiscovery.Reason.DECLARED_COMPLETION);
    try (var selected = preparation(false).prepare(multi, policy,
        declaration(multi, partialExtraction(multi).key().toString(), 4))) {
      assertThat(selected.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
      assertThat(selected.extent()).isEqualTo(4);
    }
  }

  /** A matching declaration and warm preparation cannot bypass structural refusals. */
  @Test
  public void structuralAdmissionAgreesAcrossPrivatePaths() {
    assertPrivatePathsRefuse(() -> graph.traversal().V().out("candidateKnows")
        .order().by("age").optional(__.out("unused")).asAdmin(), 3,
        PrivatePrefixDiscovery.Reason.PREFIX_SORT);
    assertPrivatePathsRefuse(() -> graph.traversal().V().limit(2)
        .optional(__.out("unused")).asAdmin(), 2, PrivatePrefixDiscovery.Reason.PREFIX_POSITION);
    assertPrivatePathsRefuse(() -> graph.traversal().V().out("candidateKnows")
        .optional(__.identity()).asAdmin(), 2, PrivatePrefixDiscovery.Reason.OPAQUE_SUFFIX);
    assertPrivatePathsRefuse(() -> mapThenSelect("origin"), 5,
        PrivatePrefixDiscovery.Reason.NATIVE_MAP_SCOPE);
    assertPrivatePathsRefuse(() -> mapThenSelect("age"), 5,
        PrivatePrefixDiscovery.Reason.NATIVE_MAP_SCOPE);
  }

  /** The real walker refuses before the sliced union reports its completion. */
  @Test
  public void slicedUnionRefusesWithoutCompleteExtractionOrReuse() {
    var policy = new PrivateCandidatePreparation.Policy(Set.of(3));
    var prepare = preparation(false);
    var first = slicedUnionRoot();
    var second = slicedUnionRoot();
    var exact = slicedUnionRoot();
    for (var root : List.of(first, second, exact)) {
      assertThat(partialExtraction(root).complete()).isFalse();
    }
    try (var ordinary = prepare.prepare(first, policy);
        var again = prepare.prepare(second, policy);
        var declared = prepare.prepare(exact, policy,
            declaration(exact, partialExtraction(exact).key().toString(), 3))) {
      assertThat(ordinary.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.FOLD_CUT);
      assertThat(again.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.FOLD_CUT);
      assertThat(declared.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.MULTI_PLAN);
      for (var outcome : List.of(ordinary, again, declared)) {
        assertThat(outcome.cacheHit()).isFalse();
        assertThat(outcome.plan()).isNull();
      }
    }
    assertThat(builds).hasValue(0);
  }

  /** A supplied completion cannot bypass the independent multi-plan guards. */
  @Test
  public void slicedUnionCutLoopGuardsMultiPlanWithSuppliedCompletion() {
    try (var probe = new PublicationProbe()) {
      var policy = new PrivateCandidatePreparation.Policy(Set.of(3));
      var prepare = probe.prepare((traversal, inputs, observer) -> {
        assertThat(observer).isNotNull();
        observer.accept(3);
        return null;
      });
      var exact = slicedUnionRoot();
      try (var first = prepare.prepare(slicedUnionRoot(), policy);
          var second = prepare.prepare(slicedUnionRoot(), policy);
          var declared = prepare.prepare(exact, policy,
              declaration(exact, partialExtraction(exact).key().toString(), 3))) {
        for (var outcome : List.of(first, second, declared)) {
          assertThat(outcome.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.MULTI_PLAN);
          assertThat(outcome.plan()).isNull();
        }
      }
      assertThat(probe.originals).isEmpty();
    }
  }

  private Traversal.Admin<?, ?> slicedUnionRoot() {
    return graph.traversal().V().hasLabel("CandidatePerson")
        .union(__.values("age").limit(1), __.values("age").limit(1))
        .optional(__.is(P.eq("unused"))).asAdmin();
  }

  /** A non-root traversal cannot consume a resident with identical extracted structure. */
  @Test
  public void childWithRootShapeCannotReuseCandidate() {
    var root = declaredCountRoot();
    var child = declaredCountRoot();
    var parent = graph.traversal().V().optional(__.out("candidateKnows")).asAdmin();
    QuerySafetyAdmission.prepare(parent);
    child.setParent(
        (org.apache.tinkerpop.gremlin.process.traversal.step.TraversalParent) parent.getEndStep());
    assertThat(child.isRoot()).isFalse();
    assertThat(partialExtraction(child).key()).isEqualTo(partialExtraction(root).key());
    var prepare = preparation(false);
    try (var seeded = prepare.prepare(root, policy)) {
      assertThat(seeded.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.FULL_SUPPORTED);
      assertThat(seeded.plan()).isNotNull();
    }
    try (var refused = prepare.prepare(child, policy)) {
      assertThat(List.of(refused.reason(), refused.cacheHit(), refused.plan() != null))
          .containsExactly(PrivatePrefixDiscovery.Reason.COMPLETE_NATIVE, false, false);
    }
    assertThat(builds).hasValue(1);
  }

  /** Native select resolves a property map key before the identically named path label. */
  @Test
  public void propertyValueMapScopeRefusesEveryPreparation() {
    graph.traversal().V().has("age", 40).next().property("payload", Map.of("origin", "native"));
    var config = graphSession().getConfiguration();
    config.setValue(GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED, false);
    try {
      assertThat(propertyValueMapSelect().toList()).isEqualTo(List.of("native"));
    } finally {
      config.setValue(GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED, true);
    }
    assertPathsAndReportWork(() -> propertyValueMapSelect().asAdmin(), 5,
        PrivatePrefixDiscovery.Reason.NATIVE_MAP_SCOPE);
    assertElementPrefixMatchesNative(() -> graph.traversal().V()
        .hasLabel("CandidatePerson").as("origin").out("candidateKnows")
        .select(Pop.last, "origin"), 4);

  }

  @Test
  public void prefixChildProducersRefuseMapScopeInChildrenAndModulators() {
    graph.traversal().V().has("age", 40).next().property("payload", Map.of("origin", "native"));
    var direct = graph.traversal().V().hasLabel("CandidatePerson").as("origin")
        .out("candidateKnows").filter(__.values("payload").select(Pop.last, "origin"))
        .optional(__.is("unused")).asAdmin();
    var nested = graph.traversal().V().hasLabel("CandidatePerson").as("origin")
        .out("candidateKnows").filter(__.filter(__.values("payload").select(Pop.last, "origin")))
        .optional(__.is("unused")).asAdmin();
    var modulated = graph.traversal().V().hasLabel("CandidatePerson").as("origin")
        .out("candidateKnows").project("result").by(__.values("payload").select(Pop.last, "origin"))
        .optional(__.is("unused")).asAdmin();
    var element = graph.traversal().V().hasLabel("CandidatePerson").as("origin")
        .out("candidateKnows").filter(__.out("candidateKnows").select(Pop.last, "origin"))
        .optional(__.is("unused")).asAdmin();
    assertThat(List.of(direct, nested, modulated, element))
        .extracting(root -> new SuffixAdmissionFacts(root).reason(4))
        .containsExactly(PrivatePrefixDiscovery.Reason.NATIVE_MAP_SCOPE,
            PrivatePrefixDiscovery.Reason.NATIVE_MAP_SCOPE,
            PrivatePrefixDiscovery.Reason.NATIVE_MAP_SCOPE, null);
  }

  /** Non-element child values do not enter a sibling or replace the parent's element. */
  @Test
  public void childProofDoesNotLeakAcrossSequences() {
    var overlap = graph.traversal().V().as("origin")
        .filter(__.valueMap("origin").select(Pop.last, "origin"))
        .optional(__.is("unused")).asAdmin();
    var disjoint = graph.traversal().V().as("origin")
        .filter(__.valueMap("other").select(Pop.last, "origin"))
        .optional(__.is("unused")).asAdmin();
    var sibling = graph.traversal().V().as("origin")
        .and(__.valueMap("origin"), __.select(Pop.last, "origin"))
        .optional(__.is("unused")).asAdmin();
    var outer = graph.traversal().V().as("origin").filter(__.valueMap("origin"))
        .select(Pop.last, "origin").optional(__.is("unused")).asAdmin();
    assertThat(new SuffixAdmissionFacts(overlap).reason(2))
        .isEqualTo(PrivatePrefixDiscovery.Reason.NATIVE_MAP_SCOPE);
    assertThat(new SuffixAdmissionFacts(disjoint).reason(2))
        .isEqualTo(PrivatePrefixDiscovery.Reason.NATIVE_MAP_SCOPE);
    assertThat(new SuffixAdmissionFacts(sibling).reason(2)).isNull();
    assertThat(new SuffixAdmissionFacts(outer).reason(3)).isNull();
  }

  /** A map can invalidate the proof even if it has no key matching the where label. */
  @Test
  public void disjointMapBeforePredicateWhereRefusesEveryPreparation() {
    var g = graph.traversal();
    assertPathsAndReportWork(() -> g.V().hasLabel("CandidatePerson").as("origin")
        .filter(__.valueMap("age").where(P.eq("origin")))
        .optional(__.is("unused")).asAdmin(), 3,
        PrivatePrefixDiscovery.Reason.NATIVE_MAP_SCOPE);
  }

  /** Audit unsupported readers and child slots even when other guards decline earlier. */
  @Test
  public void nativeScopeInventoryRefusesWithoutElementProof() {
    var g = graph.traversal();
    g.E().next().property("payload", Map.of("origin", "native"));
    var mapScope = PrivatePrefixDiscovery.Reason.NATIVE_MAP_SCOPE;
    var safety = PrivatePrefixDiscovery.Reason.SAFETY_VETO;
    var incomplete = PrivatePrefixDiscovery.Reason.CUT_ADMISSION;
    assertScopeRefused(() -> g.V().as("origin")
        .filter(__.valueMap("origin").select(Pop.last, "origin"))
        .optional(__.is("unused")).asAdmin(), 2, incomplete, mapScope);
    assertScopeRefused(() -> g.E().as("origin")
        .filter(__.valueMap("payload").by(__.select(Pop.last, "origin")))
        .optional(__.is("unused")).asAdmin(), 2,
        PrivatePrefixDiscovery.Reason.CAPABILITY_DECLINE, mapScope);
    assertScopeRefused(() -> g.V().as("origin")
        .filter(__.select(Pop.last, "origin").by(__.select(Pop.last, "origin")))
        .optional(__.is("unused")).asAdmin(), 2, incomplete, mapScope);
    assertScopeRefused(() -> g.V().as("origin").out("candidateKnows").as("target")
        .valueMap("origin").select(Pop.last, "target").select(Pop.last, "origin")
        .optional(__.is("unused")).asAdmin(), 5, mapScope, mapScope);
    assertScopeRefused(() -> g.V().as("origin", "other").valueMap("age")
        .select(Pop.last, "origin", "other").optional(__.is("unused")).asAdmin(),
        3, mapScope, mapScope);
    assertScopeRefused(() -> g.V().as("origin").valueMap("age")
        .where(__.as("origin").identity().as("origin")).optional(__.is("unused")).asAdmin(),
        3, safety, safety);
    assertScopeRefused(() -> g.V().as("origin").valueMap("age")
        .dedup("origin").optional(__.is("unused")).asAdmin(), 3, incomplete, mapScope);
    assertScopeRefused(() -> g.V().as("origin").valueMap("age")
        .math("origin + 1").optional(__.is("unused")).asAdmin(), 3, safety, safety);
    assertScopeRefused(() -> g.V().as("origin").valueMap("age")
        .format("%{origin}").optional(__.is("unused")).asAdmin(), 3, safety, safety);
    assertScopeRefused(() -> g.V().as("origin").valueMap("origin")
        .select(__.<org.apache.tinkerpop.gremlin.structure.Vertex>start().constant("origin"))
        .optional(__.is("unused")).asAdmin(), 3, safety, safety);
  }

  private void assertScopeRefused(Supplier<Traversal.Admin<?, ?>> root, int cut,
      PrivatePrefixDiscovery.Reason ordinaryReason, PrivatePrefixDiscovery.Reason exactReason) {
    assertThat(new SuffixAdmissionFacts(root.get()).reason(cut))
        .isEqualTo(PrivatePrefixDiscovery.Reason.NATIVE_MAP_SCOPE);
    var cutPolicy = new PrivateCandidatePreparation.Policy(Set.of(cut));
    var prepare = preparation(false);
    var exact = root.get();
    int before = builds.get();
    try (var cold = prepare.prepare(root.get(), cutPolicy);
        var warm = prepare.prepare(root.get(), cutPolicy);
        var declared = prepare.prepare(exact, cutPolicy,
            declaration(exact, partialExtraction(exact).key().toString(), cut))) {
      assertThat(List.of(cold, warm, declared))
          .extracting(PrivateCandidatePreparation.Prepared::reason)
          .containsExactly(ordinaryReason, ordinaryReason, exactReason);
      assertThat(List.of(cold, warm, declared))
          .allSatisfy(outcome -> assertThat(outcome.plan()).isNull());
    }
    assertThat(builds).hasValue(before);
  }

  /** Native execution of a second traversal can change either label of a shared predicate. */
  @Test
  public void sharedWherePredicateCannotSwitchFromOtherVertexToCurrentVertex() {
    assertChangedWhereRefuses(null, "b", "a", true);
  }

  @Test
  public void sharedWherePredicateCannotSwitchFromCurrentVertexToOtherVertex() {
    assertChangedWhereRefuses(null, "a", "b", true);
  }

  /** An explicit operand change cannot redirect a scope read, even to an already bound label. */
  @Test
  public void changedWherePredicateCannotReadAnotherBoundLabel() {
    assertChangedWhereRefuses(null, "b", "a", false);
  }

  @Test
  public void changedWherePredicateCannotReplaceLabelWithNonString() {
    assertChangedWhereRefuses(null, "a", 30, false);
  }

  /** Sharing the start key does not make a changed right-hand key equivalent. */
  @Test
  public void changedWherePredicateCannotUseStartKeyInPlaceOfSavedOperand() {
    assertChangedWhereRefuses("a", "b", "a", false);
  }

  /** Fresh predicates agree with native results with and without an explicit left-hand label. */
  @Test
  public void unchangedWherePredicatesKeepTheNativeVertex() {
    assertElementPrefixMatchesNative(() -> wherePrefix(null, P.eq("a")), 5);
    assertElementPrefixMatchesNative(() -> wherePrefix("b", P.eq("b")), 5);
  }

  private GraphTraversal<?, ?> wherePrefix(String start, P<String> predicate) {
    var path = graph.traversal().V().hasLabel("CandidatePerson").as("a")
        .out("candidateKnows").as("b").in("candidateKnows");
    return start == null ? path.where(predicate) : path.where(start, predicate);
  }

  private Traversal.Admin<?, ?> whereRoot(String start, P<String> predicate) {
    return wherePrefix(start, predicate).optional(__.out("unused")).asAdmin();
  }

  @SuppressWarnings("unchecked")
  private Traversal.Admin<?, ?> changedWhereRoot(
      String start, String saved, Object current, boolean shared) {
    var p = P.eq(saved);
    var root = whereRoot(start, p);
    if (shared) {
      graph.traversal().inject(current).as(saved).where(p).toList();
    } else {
      ((P<Object>) (P<?>) p).setValue(current);
    }
    assertThat(((P<?>) p).getValue()).isEqualTo(current);
    return root;
  }

  private void assertChangedWhereRefuses(String start, String saved, Object current,
      boolean shared) {
    int cut = 5;
    var cutPolicy = new PrivateCandidatePreparation.Policy(Set.of(cut));
    var prepare = preparation(false);
    var cache = GremlinPlanCache.instance(graphSession());
    var cold = changedWhereRoot(start, saved, current, shared);
    var facts = new SuffixAdmissionFacts(cold);
    var scopeRefusal = PrivatePrefixDiscovery.Reason.NATIVE_MAP_SCOPE;
    assertThat(facts.reason(cut)).isEqualTo(scopeRefusal);
    // Without a completed where unit, ordinary discovery never asks for this cut's facts.
    var ordinary =
        current instanceof String ? scopeRefusal : PrivatePrefixDiscovery.Reason.FOLD_CUT;
    assertWhereRefusal(prepare, cutPolicy, cold, null, ordinary);

    cache.invalidate();
    // For a string operand, the resident has the same extracted shape as the changed root.
    var seed = whereRoot(start, P.eq(current instanceof String key ? key : saved));
    var changed = changedWhereRoot(start, saved, current, shared);
    if (current instanceof String) {
      assertThat(partialExtraction(changed).key()).isEqualTo(partialExtraction(seed).key());
      assertThat(facts.signature()).isNotEqualTo(new SuffixAdmissionFacts(seed).signature());
    }
    try (var selected = prepare.prepare(seed, cutPolicy)) {
      assertThat(selected.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
      assertThat(selected.cacheHit()).isFalse();
    }
    try (var resident = prepare.prepare(seed, cutPolicy)) {
      assertThat(resident.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
      assertThat(resident.cacheHit()).isTrue();
    }
    assertWhereRefusal(prepare, cutPolicy, changed, null, ordinary);

    var exact = changedWhereRoot(start, saved, current, shared);
    assertWhereRefusal(prepare, cutPolicy, exact,
        declaration(exact, partialExtraction(exact).key().toString(), cut), scopeRefusal);
  }

  private void assertWhereRefusal(PrivateCandidatePreparation prepare,
      PrivateCandidatePreparation.Policy cutPolicy, Traversal.Admin<?, ?> root,
      PrivateCandidatePreparation.Declaration declared, PrivatePrefixDiscovery.Reason reason) {
    int before = builds.get();
    try (var outcome = prepare.prepare(root, cutPolicy, declared)) {
      assertThat(outcome.reason()).isEqualTo(reason);
      assertThat(outcome.extent()).isEqualTo(-1);
      assertThat(outcome.cacheHit()).isFalse();
      assertThat(outcome.plan()).isNull();
    }
    assertThat(builds).hasValue(before);
  }

  /** The mutual-friend catalogue cut keeps every closing path to the start vertex. */
  @Test
  public void mutualFriendCycleClosesOnTheNativeElement() {
    var g = graph.traversal();
    var first = g.V().has("age", 30).next();
    var second = g.V().has("age", 40).next();
    second.addEdge("candidateKnows", first);
    first.addEdge("candidateKnows", first);
    assertElementPrefixMatchesNative(() -> g.V().hasLabel("CandidatePerson").has("age", 30)
        .as("start").out("candidateKnows").out("candidateKnows").out("candidateKnows")
        .where(P.eq("start")), 6);
  }

  /** The proof follows an edge endpoint, a built-in barrier and value-preserving filters. */
  @Test
  public void auditedHopsBarrierAndFiltersKeepTheNativeElement() {
    var g = graph.traversal();
    assertElementPrefixMatchesNative(() -> g.V().hasLabel("CandidatePerson").as("origin")
        .outE("candidateKnows").inV().barrier().select(Pop.last, "origin"), 6);
    assertElementPrefixMatchesNative(() -> g.V().hasLabel("CandidatePerson").as("origin")
        .filter(__.has("age", P.gt(0)))
        .and(__.has("age", P.gt(0)), __.has("age", P.lt(100)))
        .or(__.has("age", 30), __.has("age", -1))
        .not(__.has("age", -1))
        .out("candidateKnows").select(Pop.last, "origin"), 8);
  }

  private void assertElementPrefixMatchesNative(Supplier<GraphTraversal<?, ?>> prefix, int cut) {
    var config = graphSession().getConfiguration();
    List<Object> nativeIds;
    config.setValue(GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED, false);
    try {
      nativeIds = prefix.get().toList().stream()
          .map(element -> ((org.apache.tinkerpop.gremlin.structure.Element) element).id())
          .toList();
    } finally {
      config.setValue(GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED, true);
    }
    assertThat(nativeIds).isNotEmpty();
    Supplier<Traversal.Admin<?, ?>> root =
        () -> prefix.get().optional(__.out("unused")).asAdmin();
    var cutPolicy = new PrivateCandidatePreparation.Policy(Set.of(cut));
    var prepare = preparation(false);
    var exact = root.get();
    assertThat(exact.getSteps()).hasSize(cut + 1);
    assertThat(new SuffixAdmissionFacts(exact).reason(cut)).isNull();
    try (var cold = prepare.prepare(root.get(), cutPolicy);
        var warm = prepare.prepare(root.get(), cutPolicy);
        var declared = prepare.prepare(exact, cutPolicy,
            declaration(exact, partialExtraction(exact).key().toString(), cut))) {
      assertThat(warm.cacheHit()).isTrue();
      assertThat(warm.boundary()).isEqualTo(cold.boundary());
      assertThat(declared.boundary()).isEqualTo(cold.boundary());
      for (var outcome : List.of(cold, warm, declared)) {
        assertThat(outcome.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
        assertThat(outcome.extent()).isEqualTo(cut);
        assertThat(outcome.plan()).isNotNull();
        assertThat(consumePrefix(outcome.plan())).containsExactlyInAnyOrderElementsOf(nativeIds);
      }
    }
  }

  private List<Object> consumePrefix(InternalExecutionPlan plan) {
    var context = plan.getContext();
    var stream = plan.start();
    var rows = new ArrayList<>();
    try {
      while (stream.hasNext(context)) {
        var row = stream.next(context);
        assertThat(row.getPropertyNames()).hasSize(1);
        var vertex = row.getVertex(row.getPropertyNames().iterator().next());
        assertThat(vertex).isNotNull();
        rows.add(vertex.getIdentity());
      }
    } finally {
      stream.close(context);
    }
    return rows;
  }

  private GraphTraversal<?, ?> propertyValueMapSelect() {
    return graph.traversal().V().hasLabel("CandidatePerson").as("origin").out("candidateKnows")
        .values("payload").select(Pop.last, "origin").optional(__.is(P.eq("unused")));
  }

  /** A token bypass is executable and must not be hidden by the modulator's token shape. */
  @Test
  public void tokenBypassInPrefixRefusesEveryPreparation() {
    var control = tokenModulatorRoot(false);
    var bypass = tokenModulatorRoot(true);
    var shape = partialExtraction(control);
    assertThat(shape.complete()).isTrue();
    assertThat(partialExtraction(bypass).complete()).isTrue();
    assertThat(partialExtraction(bypass).key()).isEqualTo(shape.key());
    assertPathsAndReportWork(() -> tokenModulatorRoot(false), 5,
        PrivatePrefixDiscovery.Reason.NATIVE_MAP_SCOPE);
    assertPathsAndReportWork(() -> tokenModulatorRoot(true), 5,
        PrivatePrefixDiscovery.Reason.OPAQUE_VALUE_BYPASS);
  }

  private Traversal.Admin<?, ?> tokenModulatorRoot(boolean bypass) {
    var query = graph.traversal().V().hasLabel("CandidatePerson").as("origin")
        .out("candidateKnows").project("other");
    var token = new org.apache.tinkerpop.gremlin.process.traversal.lambda.TokenTraversal<
        org.apache.tinkerpop.gremlin.structure.Vertex, Object>(T.label);
    if (bypass) {
      token.setBypassTraversal(
          __.<org.apache.tinkerpop.gremlin.structure.Vertex, Object>values("absent").asAdmin());
    }
    ((ByModulating) query.asAdmin().getEndStep()).modulateBy(token);
    return query.select(Pop.last, "origin").optional(__.is(P.eq("unused"))).asAdmin();
  }

  private void assertPathsAndReportWork(Supplier<Traversal.Admin<?, ?>> root, int cut,
      PrivatePrefixDiscovery.Reason reason) {
    var prepare = preparation(false);
    var policy = new PrivateCandidatePreparation.Policy(Set.of(cut));
    var exact = root.get();
    int before = builds.get();
    try (var first = prepare.prepare(root.get(), policy);
        var second = prepare.prepare(root.get(), policy);
        var declared = prepare.prepare(exact, policy,
            declaration(exact, partialExtraction(exact).key().toString(), cut))) {
      assertThat(List.of(first, second, declared))
          .extracting(outcome -> List.of(outcome.reason(), outcome.plan() != null))
          .as("ordinary, second, exact. Builds: %s", builds.get() - before)
          .containsExactly(List.of(reason, false), List.of(reason, false), List.of(reason, false));
    }
    assertThat(builds).hasValue(before);
  }

  /** A root made to look like a plain hop by unrolling cannot use its resident. */
  @Test
  public void repeatVetoPrecedesWarmReuseOfPlainHop() {
    var plain = graph.traversal().V().hasLabel("CandidatePerson").out("candidateKnows")
        .barrier(2500).optional(__.out("candidateKnows")).asAdmin();
    var repeated = graph.traversal().V().hasLabel("CandidatePerson")
        .repeat(__.out("candidateKnows")).times(1).optional(__.out("candidateKnows")).asAdmin();
    RepeatDeclineStrategy.instance().apply(repeated);
    org.apache.tinkerpop.gremlin.process.traversal.strategy.optimization.RepeatUnrollStrategy
        .instance().apply(repeated);
    assertThat(PartialSourceState.repeat(repeated)).isTrue();
    assertThat(partialExtraction(repeated).key()).isEqualTo(partialExtraction(plain).key());
    var prepare = preparation(false);
    try (var seeded = prepare.prepare(plain, policy)) {
      assertThat(seeded.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
      assertThat(seeded.cacheHit()).isFalse();
    }
    try (var second = prepare.prepare(repeated, policy)) {
      GremlinPlanCache.instance(graphSession()).invalidate();
      try (var cold = prepare.prepare(repeated, policy)) {
        assertThat(cold.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.REPEAT);
        assertThat(cold.plan()).isNull();
        assertThat(cold.cacheHit()).isFalse();
        assertThat(List.of(second.reason(), second.cacheHit(), second.plan() != null))
            .containsExactly(PrivatePrefixDiscovery.Reason.REPEAT, false, false);
      }
    }
    assertThat(builds).hasValue(1);
  }

  @Test
  public void reservedLabelDoesNotPreemptExactShapeDomainMultiPlanOrRepeatRefusals() {
    var root = graph.traversal().V().as("$reserved").out("candidateKnows")
        .optional(__.is("unused")).asAdmin();
    var shape = partialExtraction(root).key().toString();
    var union = slicedUnionRoot();
    union.getStartStep().addLabel("$reserved");
    var incomplete = graph.traversal().V().as("$reserved").out("candidateKnows")
        .path().asAdmin();
    assertThat(partialExtraction(incomplete).complete()).isFalse();

    var repeated = graph.traversal().V().as("$reserved").repeat(__.out("candidateKnows"))
        .times(1).optional(__.is("unused")).asAdmin();
    var prepare = preparation(false);
    assertThat(List.of(
        exactResult(prepare, root, "wrong", 2),
        exactResult(prepare, root, shape, 0),
        exactResult(prepare, union, partialExtraction(union).key().toString(), 3),
        exactResult(prepare, incomplete, partialExtraction(incomplete).key().toString(), 2),
        exactResult(prepare, repeated, "wrong", 2)))
        .containsExactly(PrivatePrefixDiscovery.Reason.DECLARED_SHAPE,
            PrivatePrefixDiscovery.Reason.DECLARED_DOMAIN, PrivatePrefixDiscovery.Reason.MULTI_PLAN,
            PrivatePrefixDiscovery.Reason.DECLARED_SHAPE, PrivatePrefixDiscovery.Reason.REPEAT);
    assertThatThrownBy(() -> prepare.prepare(root, policy))
        .isInstanceOf(ReservedAliasException.class);
    assertThatThrownBy(() -> prepare.prepare(root, policy, declaration(root, shape, 2)))
        .isInstanceOf(ReservedAliasException.class);
    assertThat(builds).hasValue(0);
  }

  private Object exactResult(PrivateCandidatePreparation prepare, Traversal.Admin<?, ?> root,
      String shape, int cut) {
    try (var outcome = prepare.prepare(root, policy, declaration(root, shape, cut))) {
      assertThat(outcome.plan()).isNull();
      assertThat(outcome.cacheHit()).isFalse();
      return outcome.reason();
    } catch (ReservedAliasException failure) {
      return failure.getClass().getSimpleName();
    }
  }

  @Test
  public void missingCapturedSettingsPreemptReservedAliasForOrdinaryAndExact() {
    var root = graph.traversal().V().as("$reserved").out("candidateKnows")
        .optional(__.is("unused")).asAdmin();
    var prepare = preparation(false);
    for (boolean missingPolymorphic : List.of(false, true)) {
      try (var settings = mockStatic(YTDBStrategyUtil.class, CALLS_REAL_METHODS)) {
        if (missingPolymorphic) {
          settings.when(() -> YTDBStrategyUtil.isPolymorphic(root)).thenReturn(null);
        } else {
          settings.when(() -> YTDBStrategyUtil.orderByNullsPlacements(root)).thenReturn(null);
        }
        assertThat(exactResult(prepare, root, "wrong", 2))
            .isEqualTo(PrivatePrefixDiscovery.Reason.COMPLETE_NATIVE);
        try (var outcome = prepare.prepare(root, policy)) {
          assertThat(outcome.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.COMPLETE_NATIVE);
          assertThat(outcome.plan()).isNull();
          assertThat(outcome.cacheHit()).isFalse();
        }
      }
    }
    assertThat(walks).hasValue(0);
    assertThat(builds).hasValue(0);
  }

  @Test
  public void coldOrdinaryRepeatRetainsInitialWalkButDoesNotBuild() {
    var root = graph.traversal().V().repeat(__.out("candidateKnows")).times(1)
        .optional(__.is("unused")).asAdmin();
    var prepare = preparation(false);
    try (var outcome = prepare.prepare(root, policy)) {
      assertThat(outcome.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.REPEAT);
      assertThat(outcome.plan()).isNull();
      assertThat(outcome.cacheHit()).isFalse();
    }
    assertThat(walks).hasValue(1);
    assertThat(builds).hasValue(0);
  }

  private Traversal.Admin<?, ?> mapThenSelect(String key) {
    return graph.traversal().V().hasLabel("CandidatePerson").as(key)
        .out("candidateKnows").valueMap("origin").select(Pop.last, key)
        .optional(__.is(P.eq("unused"))).asAdmin();
  }

  private void assertPrivatePathsRefuse(Supplier<Traversal.Admin<?, ?>> root, int cut,
      PrivatePrefixDiscovery.Reason reason) {
    try (var probe = new PublicationProbe()) {
      var prepare = probe.prepare();
      var policy = new PrivateCandidatePreparation.Policy(Set.of(cut));
      int before = probe.originals.size();
      try (var cold = prepare.prepare(root.get(), policy);
          var warm = prepare.prepare(root.get(), policy)) {
        assertThat(cold.reason()).isEqualTo(reason);
        assertThat(warm.reason()).isEqualTo(reason);
        assertThat(warm.plan()).isNull();
        assertThat(cold.plan()).isNull();
      }
      var exact = root.get();
      try (var declared = prepare.prepare(exact, policy,
          declaration(exact, partialExtraction(exact).key().toString(), cut))) {
        assertThat(declared.reason()).isEqualTo(reason);
        assertThat(declared.plan()).isNull();
      }
      assertThat(probe.originals).hasSize(before);
    }
  }

  private void assertDeclaredRefusal(Traversal.Admin<?, ?> root, int cut,
      PrivatePrefixDiscovery.Reason expected) {
    var prepare = preparation(false);
    int before = builds.get();
    try (var refused = prepare.prepare(root, policy,
        declaration(root, partialExtraction(root).key().toString(), cut))) {
      assertThat(refused.reason()).isEqualTo(expected);
      assertThat(refused.plan()).isNull();
      assertThat(refused.extent()).isEqualTo(-1);
      assertThat(refused.cacheHit()).isFalse();
    }
    assertThat(builds).hasValue(before);
  }

  /** Exact forcing retains source, repeat, identifier, order, safety and multi-plan vetoes. */
  @Test
  public void declaredProtectiveChecksAreNotPlainOverrides() {
    assertDeclaredRefusal(graph.traversal().withBulk(false).V().out("candidateKnows")
        .limit(2).asAdmin(), 1, PrivatePrefixDiscovery.Reason.SOURCE_STATE);
    assertDeclaredRefusal(graph.traversal().V().repeat(__.out("candidateKnows"))
        .times(2).limit(2).asAdmin(), 1, PrivatePrefixDiscovery.Reason.REPEAT);
    assertDeclaredRefusal(graph.traversal().V("#12:0").out("candidateKnows")
        .limit(2).asAdmin(), 1, PrivatePrefixDiscovery.Reason.RECORD_IDENTIFIERS);
    assertDeclaredRefusal(graph.traversal().V().hasLabel("CandidatePerson")
        .out("candidateKnows").order().by("age").limit(2).asAdmin(), 3,
        PrivatePrefixDiscovery.Reason.ORDER_CUT);
    assertDeclaredRefusal(graph.traversal().V()
        .union(__.out("candidateKnows"), __.out("candidateKnows")).limit(2).asAdmin(), 2,
        PrivatePrefixDiscovery.Reason.MULTI_PLAN);
    assertDeclaredRefusal(graph.traversal().V().out("candidateKnows").drop().asAdmin(), 1,
        PrivatePrefixDiscovery.Reason.SAFETY_VETO);
    var db = graphSession();
    db.getConfiguration().setValue(
        GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED, false);
    try {
      assertDeclaredRefusal(declaredRoot(), 2, PrivatePrefixDiscovery.Reason.DISABLED);
    } finally {
      db.getConfiguration().setValue(
          GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED, true);
    }
  }

  /** Forced work leaves both actual residents intact and preserves unforced warm work bounds. */
  @Test
  public void declaredPreparationDoesNotReadWriteOrReplaceOrdinaryAndPrivateResidents() {
    try (var probe = new PublicationProbe()) {
      var preparation = probe.prepare();
      GremlinToMatchStrategy.instance().apply(fullQuery(30));
      var ordinaryKey = GremlinStepWalker.extractShape(fullQuery(30), probe.session).key();
      var ordinary = probe.cache.getTranslationEntry(ordinaryKey, probe.session);
      assertThat(ordinary).isNotNull();
      try (var seed = preparation.prepare(query(30, 40), policy)) {
        assertThat(seed.plan()).isNotNull();
      }
      var privateKey = probe.key;
      var resident = probe.resident();
      long hits = probe.cache.getTranslationHits();
      long misses = probe.cache.getTranslationMisses();
      org.mockito.Mockito.clearInvocations(probe.cache);
      var root = declaredCountRoot();
      var shape = partialExtraction(root).key().toString();
      try (var forced = preparation.prepare(root, policy, declaration(root, shape, 2))) {
        assertThat(forced.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
      }
      verify(probe.cache, never()).getTranslationEntry(any(Object.class), any());
      verify(probe.cache, never()).getTranslationEntry(any(Object.class), any(),
          org.mockito.ArgumentMatchers.anyLong());
      verify(probe.cache, never()).putTranslationInternal(any(Object.class), any(), any(),
          org.mockito.ArgumentMatchers.anyLong(), any());
      verify(probe.cache, never()).putTranslationInternal(any(Object.class), any(), any(),
          org.mockito.ArgumentMatchers.anyLong());
      verify(probe.cache, never()).getInternal(any(), any(), any());
      verify(probe.cache, never()).templateInternal(any(), any());
      assertThat(probe.cache.getTranslationHits()).isEqualTo(hits);
      assertThat(probe.cache.getTranslationMisses()).isEqualTo(misses);
      assertThat(probe.cache.getTranslationEntry(ordinaryKey, probe.session)).isSameAs(ordinary);
      assertThat(probe.cache.getTranslationEntry(privateKey, probe.session)).isSameAs(resident);
      probe.duringWalk = () -> {
        throw new AssertionError("warm private lookup must not recognise");
      };
      probe.duringBuild = () -> {
        throw new AssertionError("warm paths must not plan");
      };
      try (var warm = preparation.prepare(query(40, 30), policy)) {
        assertThat(warm.cacheHit()).isTrue();
        assertThat(warm.bindings()).containsExactlyEntriesOf(Map.of(0, 40));
      }
      GremlinToMatchStrategy.instance().apply(fullQuery(40));
      assertThat(probe.cache.getTranslationHits()).isEqualTo(hits + 4);
    }
  }

  /** A caller-held delayed adapter survives nesting without affecting same-root unforced calls. */
  @Test
  public void declaredDelayedPreparationAndNestedExitsDoNotLeak() {
    try (var probe = new PublicationProbe()) {
      var preparation = probe.prepare();
      var root = declaredCountRoot();
      var shape = partialExtraction(root).key().toString();
      var declaration = declaration(root, shape, 2);
      Supplier<PrivateCandidatePreparation.Prepared> delayed =
          () -> preparation.prepare(root, policy, declaration);
      probe.duringWalk = () -> {
        try (var unrelated = preparation.prepare(query(40, 30), policy, declaration)) {
          assertThat(unrelated.extent()).isEqualTo(3);
        }
        try (var same = preparation.prepare(root, policy)) {
          assertThat(same.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.FULL_SUPPORTED);
        }
        try (var invalid = preparation.prepare(root, policy,
            declaration(root, shape, 4))) {
          assertThat(invalid.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.DECLARED_DOMAIN);
        }
      };
      // Iterator creation does no preparation. The retained context is consumed on first next().
      var lazy = java.util.stream.Stream.generate(delayed).limit(1).iterator();
      try (var selected = lazy.next()) {
        assertThat(selected.extent()).isEqualTo(2);
      }
      var failure = new IllegalStateException("nested recognition");
      probe.duringWalk = () -> {
        throw failure;
      };
      assertThatThrownBy(delayed::get).isSameAs(failure);
      try (var selected = delayed.get()) {
        assertThat(selected.extent()).isEqualTo(2);
      }
      var parent = graph.traversal().V().optional(__.V().out("candidateKnows")).asAdmin();
      var child = ((org.apache.tinkerpop.gremlin.process.traversal.step.TraversalParent) parent
          .getEndStep()).getLocalChildren().getFirst();
      QuerySafetyAdmission.prepare(parent);
      try (var ignored = preparation.prepare(child, policy, declaration)) {
        assertThat(ignored.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.COMPLETE_NATIVE);
      }
    }
  }

  /** One deterministic overlap keeps separate sessions and bound values in both invocation arms. */
  @Test
  public void declaredOverlapWithOrdinaryWarmPreparationKeepsBindingsAndWork() throws Exception {
    var entered = new java.util.concurrent.CountDownLatch(1);
    var release = new java.util.concurrent.CountDownLatch(1);
    var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
    var mainSession = graphSession();
    var root = query(30, 40);
    var declared = declaration(root, partialExtraction(root).key().toString(), 3);
    var forced = new PrivateCandidatePreparation(new PrivatePrefixDiscovery(
        (traversal, inputs, observer) -> {
          if (observer != null) {
            entered.countDown();
            try {
              assertThat(release.await(30, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
              throw new AssertionError(interrupted);
            }
          }
          return GremlinStepWalker.production().walkObserved(traversal, inputs, observer);
        }, GremlinToMatchStrategy::buildPlanEntry));
    var other = new Thread(() -> {
      try (var otherGraph =
          youTrackDB.cachedPool(databaseName, readerUser, readerPassword).asGraph()) {
        assertThat(entered.await(30, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        Supplier<Traversal.Admin<?, ?>> query = () -> otherGraph.traversal().V()
            .hasLabel("CandidatePerson").has("age", 40).out("candidateKnows")
            .optional(__.has("age", 30)).asAdmin();
        assertThat(YTDBStrategyUtil.resolveYtdbSession(query.get())).isNotSameAs(mainSession);
        var ordinary = preparation(false);
        try (var cold = ordinary.prepare(query.get(), policy, declared)) {
          assertThat(cold.cacheHit()).isFalse();
          assertThat(cold.bindings()).containsExactlyEntriesOf(Map.of(0, 40));
        }
        try (var warm = ordinary.prepare(query.get(), policy, declared)) {
          assertThat(warm.cacheHit()).isTrue();
          assertThat(warm.bindings()).containsExactlyEntriesOf(Map.of(0, 40));
        }
        assertThat(walks).hasValue(2);
        assertThat(builds).hasValue(1);
      } catch (Throwable thrown) {
        failure.set(thrown);
      } finally {
        release.countDown();
      }
    }, "declared-ordinary-overlap");
    other.start();
    try {
      try (var selected = forced.prepare(root, policy, declared)) {
        assertThat(selected.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
        assertThat(selected.extent()).isEqualTo(3);
        assertThat(selected.cacheHit()).isFalse();
        assertThat(selected.bindings()).containsExactlyEntriesOf(Map.of(0, 30));
        assertThat(selected.plan().getContext().getInputParameters())
            .containsExactlyEntriesOf(Map.of(0, 30));
      }
    } finally {
      release.countDown();
      other.join(30000);
    }
    assertThat(other.isAlive()).isFalse();
    assertThat(failure.get()).isNull();
  }

  /** Forced ownership uses one copy, closes its original and retains primary/suppressed failures. */
  @Test
  public void declaredPlanOwnershipAndFailures() {
    try (var probe = new PublicationProbe()) {
      var preparation = probe.prepare();
      var root = declaredCountRoot();
      var declaration = declaration(root, partialExtraction(root).key().toString(), 2);
      try (var first = preparation.prepare(root, policy, declaration);
          var second = preparation.prepare(root, policy, declaration)) {
        assertThat(first.plan()).isNotSameAs(second.plan());
        assertThat(probe.originals).hasSize(2);
        assertThat(probe.copies).hasSize(2);
        for (var original : probe.originals) {
          verify(original).close();
        }
        verify(first.plan(), never()).close();
      }
      for (var copy : probe.copies) {
        verify(copy).close();
      }
      var primary = new IllegalStateException("copy");
      var cleanup = new IllegalStateException("original close");
      probe.onOriginal = original -> {
        org.mockito.Mockito.doThrow(primary).when(original).copy(any(CommandContext.class));
        org.mockito.Mockito.doThrow(cleanup).when(original).close();
      };
      assertThatThrownBy(() -> preparation.prepare(root, policy, declaration))
          .isSameAs(primary)
          .satisfies(failure -> assertThat(failure.getSuppressed()).containsExactly(cleanup));
      try (var refused = preparation(true).prepare(root, policy, declaration)) {
        assertThat(refused.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.PLAN_BUILD_FAILURE);
        assertThat(refused.plan()).isNull();
      }
    }
  }

  private final AtomicInteger walks = new AtomicInteger();
  private final AtomicInteger builds = new AtomicInteger();
  private final PrivateCandidatePreparation.Policy policy =
      new PrivateCandidatePreparation.Policy(Set.of(1, 2, 3, 4, 5, 6));

  @Before
  public void setUpCandidateSchema() {
    var session = YTDBStrategyUtil.resolveYtdbSession(graph.traversal().V().asAdmin());
    session.getConfiguration().setValue(
        GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED, true);
    var clazz = session.createVertexClass("CandidatePerson");
    clazz.createProperty("age", PropertyType.INTEGER);
    clazz.createProperty("name", PropertyType.STRING);
    session.createEdgeClass("candidateKnows");
    var first = graph.addVertex(T.label, "CandidatePerson", "age", 30, "name", "first");
    first.addEdge("candidateKnows",
        graph.addVertex(T.label, "CandidatePerson", "age", 40, "name", "second"));
    graph.tx().commit();
    GremlinPlanCache.instance(
        YTDBStrategyUtil.resolveYtdbSession(graph.traversal().V().asAdmin())).invalidate();
  }

  @org.junit.After
  public void privatePreparationLeavesNoPinOrMarker() {
    var db = YTDBStrategyUtil.resolveYtdbSession(graph.traversal().V().asAdmin());
    assertThat(db.getMetadata().getThreadLocalSchemaSnapshotPinCount()).isZero();
    assertThat(com.jetbrains.youtrackdb.internal.core.metadata.PrivatePreparationSchemaScope
        .isActive(db)).isFalse();
  }

  /** Recognition, planning, classification and every owned copy share the entry snapshot. */
  @Test
  public void privateScopeCoversColdWarmRefusalAndExceptionalExitsWithOuterPin() {
    var db = YTDBStrategyUtil.resolveYtdbSession(query(30, 40));
    var metadata = db.getMetadata();
    for (int initialDepth = 0; initialDepth <= 1; initialDepth++) {
      if (initialDepth == 1) {
        metadata.makeThreadLocalSchemaSnapshot();
      }
      var expected = metadata.getImmutableSchemaSnapshot();
      try {
        try (var probe = new PublicationProbe()) {
          Runnable check = () -> {
            assertThat(metadata.getThreadLocalSchemaSnapshotPinCount()).isEqualTo(initialPinDepth);
            assertThat(metadata.getImmutableSchemaSnapshot()).isSameAs(expected);
            assertThat(com.jetbrains.youtrackdb.internal.core.metadata.PrivatePreparationSchemaScope
                .schemaFor(db)).isSameAs(expected);
          };
          initialPinDepth = initialDepth + 1;
          probe.duringWalk = check;
          probe.duringBuild = check;
          probe.onCopy = copy -> check.run();
          var preparation = probe.prepare();
          try (var cold = preparation.prepare(query(30, 40), policy)) {
            assertThat(cold.plan()).isNotNull();
          }
          try (var warm = preparation.prepare(query(40, 30), policy)) {
            assertThat(warm.cacheHit()).isTrue();
          }
          try (var refused = preparation.prepare(query(30, 40),
              new PrivateCandidatePreparation.Policy(Set.of()))) {
            assertThat(refused.plan()).isNull();
          }
          probe.cache.invalidate();
          var failure = new IllegalStateException("recognition failure");
          probe.duringWalk = () -> {
            check.run();
            throw failure;
          };
          assertThatThrownBy(() -> preparation.prepare(query(30, 40), policy))
              .isSameAs(failure);
        }
        assertThat(metadata.getThreadLocalSchemaSnapshotPinCount()).isEqualTo(initialDepth);
        if (initialDepth == 1) {
          assertThat(metadata.getImmutableSchemaSnapshot()).isSameAs(expected);
        }
      } finally {
        if (initialDepth == 1) {
          metadata.clearThreadLocalSchemaSnapshot();
        }
      }
    }
  }

  /**
   * Both order paths and nested union forks keep the captured LINK hierarchy after another session
   * changes its target. Fresh recognition resolves the new case-insensitive target.
   */
  @Test
  public void unionForksAndBothOrderPathsKeepCapturedLinkAndCollation() throws Exception {
    var db = YTDBStrategyUtil.resolveYtdbSession(query(30, 40));
    var source = db.createVertexClass("SnapshotSource");
    var plain = db.createVertexClass("SnapshotPlain");
    plain.createProperty("name", PropertyType.STRING);
    var collated = db.createVertexClass("SnapshotCollated");
    collated.createProperty("name", PropertyType.STRING).setCollate("ci");
    var edge = db.createEdgeClass("snapshotEdge");
    edge.getProperty("out").setLinkedClass(source);
    edge.getProperty("in").setLinkedClass(plain);
    graph.tx().commit();
    var ordinary = graph.traversal().V().hasLabel("SnapshotSource")
        .out("snapshotEdge").order().by("name").asAdmin();
    var union = graph.traversal().V().hasLabel("SnapshotSource")
        .union(__.out("snapshotEdge").order().by("name"),
            __.out("snapshotEdge").order().by("name"))
        .order().by("name").asAdmin();
    var planningDb = YTDBStrategyUtil.resolveYtdbSession(ordinary);
    try (var scope =
        com.jetbrains.youtrackdb.internal.core.metadata.PrivatePreparationSchemaScope
            .open(planningDb)) {
      var ordinaryInputs = GremlinStepWalker.WalkInputs.capture(ordinary);
      var unionInputs = GremlinStepWalker.WalkInputs.capture(union);
      assertThat(GremlinStepWalker.production().walkObserved(ordinary, ordinaryInputs, null))
          .isNotNull();
      assertThat(GremlinStepWalker.production().walkObserved(union, unionInputs, null)).isNotNull();
      var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
      var writer = new Thread(() -> {
        try (var other = youTrackDB.open(databaseName, adminUser, adminPassword)) {
          var schema = other.getMetadata().getSchema();
          schema.getClass("snapshotEdge").getProperty("in")
              .setLinkedClass(schema.getClass("SnapshotCollated"));
        } catch (Throwable thrown) {
          failure.set(thrown);
        }
      }, "private-link-writer");
      writer.start();
      writer.join(30000);
      assertThat(writer.isAlive()).isFalse();
      assertThat(failure.get()).isNull();
      var captured = GremlinStepWalker.production().walkObserved(ordinary, ordinaryInputs, null);
      assertThat(captured.inputs().orderCollationClasses().values())
          .contains(List.of("SnapshotPlain")).doesNotContain(List.of("SnapshotCollated"));
      var forked = GremlinStepWalker.production().walkObserved(union, unionInputs, null);
      assertThat(forked).isNotNull();
      assertThat(forked.childPlans()).hasSize(2);
      for (var child : forked.childPlans()) {
        assertThat(child.inputs().orderCollationClasses().values())
            .contains(List.of("SnapshotPlain")).doesNotContain(List.of("SnapshotCollated"));
      }
    }
    assertThat(GremlinStepWalker.production().walk(ordinary).inputs()
        .orderCollationClasses().values()).contains(List.of("SnapshotCollated"));
    var freshUnion = GremlinStepWalker.production().walk(union);
    assertThat(freshUnion).isNotNull();
    assertThat(freshUnion.childPlans()).hasSize(2);
    for (var child : freshUnion.childPlans()) {
      assertThat(child.inputs().orderCollationClasses().values())
          .contains(List.of("SnapshotCollated"));
    }
  }

  /** Each fork must use the captured declared type, not the live schema's replacement type. */
  @Test
  public void unionForksRetainCapturedDeclaredPropertyType() throws Exception {
    var db = YTDBStrategyUtil.resolveYtdbSession(query(30, 40));
    var traversal = graph.traversal().V().hasLabel("CandidatePerson")
        .union(
            __.has("name", org.apache.tinkerpop.gremlin.process.traversal.TextP.startingWith("f")),
            __.has("name", org.apache.tinkerpop.gremlin.process.traversal.TextP.startingWith("s")))
        .asAdmin();
    try (var scope =
        com.jetbrains.youtrackdb.internal.core.metadata.PrivatePreparationSchemaScope.open(db)) {
      var inputs = GremlinStepWalker.WalkInputs.capture(traversal);
      var baseline = GremlinStepWalker.production().walkObserved(traversal, inputs, null);
      assertThat(baseline).isNotNull();
      var expected = baseline.childPlans().stream()
          .map(child -> child.inputs().aliasFilters().toString()).toList();
      changeSchema(other -> {
        var person = other.getMetadata().getSchema().getClass("CandidatePerson");
        person.createProperty("newProperty", PropertyType.INTEGER);
        // A declared inherited string property exercises the type gate in both fork contexts.
        var parent = other.getMetadata().getSchema().createClass("NewPersonParent");
        parent.createProperty("name", PropertyType.INTEGER);
        person.dropProperty("name");
        person.addSuperClass(parent);
      });
      var captured = GremlinStepWalker.production().walkObserved(traversal, inputs, null);
      assertThat(captured).isNotNull();
      assertThat(captured.childPlans()).hasSize(2);
      for (int i = 0; i < 2; i++) {
        assertThat(captured.childPlans().get(i).inputs().aliasFilters().toString())
            .isEqualTo(expected.get(i));
      }
      var live = GremlinStepWalker.production().walk(traversal);
      assertThat(live).isNotNull();
      for (int i = 0; i < 2; i++) {
        assertThat(live.childPlans().get(i).inputs().aliasFilters().toString())
            .isNotEqualTo(expected.get(i));
      }
    }
  }

  /** Ordinary MATCH ordering resolves the captured declaration, not a later live collation. */
  @Test
  public void ordinaryOrderRetainsCapturedCollation() throws Exception {
    var traversal = graph.traversal().V().hasLabel("CandidatePerson")
        .order().by("name").asAdmin();
    var db = YTDBStrategyUtil.resolveYtdbSession(traversal);
    try (var scope =
        com.jetbrains.youtrackdb.internal.core.metadata.PrivatePreparationSchemaScope.open(db)) {
      var inputs = GremlinStepWalker.WalkInputs.capture(traversal);
      var baseline = GremlinStepWalker.production().walkObserved(traversal, inputs, null);
      assertThat(plannedCollation(db, baseline)).isEqualTo("default");
      changeSchema(other -> other.getMetadata().getSchema().getClass("CandidatePerson")
          .getProperty("name").setCollate("ci"));
      var captured = GremlinStepWalker.production().walkObserved(traversal, inputs, null);
      assertThat(plannedCollation(db, captured)).isEqualTo("default");
    }
    var fresh = GremlinStepWalker.production().walk(traversal);
    assertThat(fresh).isNotNull();
    assertThat(plannedCollation(db, fresh)).isEqualTo("ci");
  }

  private String plannedCollation(DatabaseSessionEmbedded db,
      GremlinToMatchTranslator.TranslationResult translation) throws Exception {
    var plan = GremlinToMatchStrategy.buildPlanEntry(db, translation,
        new GremlinToMatchStrategy.CacheScope(0, false, null, 0L)).value;
    try {
      return orderCollation(plan);
    } finally {
      plan.close();
    }
  }

  private String orderCollation(InternalExecutionPlan plan) throws Exception {
    var step = plan.getSteps().stream()
        .filter(com.jetbrains.youtrackdb.internal.core.sql.executor.OrderByStep.class::isInstance)
        .findFirst().orElseThrow();
    var field = step.getClass().getDeclaredField("orderBy");
    field.setAccessible(true);
    var order = (com.jetbrains.youtrackdb.internal.core.sql.parser.SQLOrderBy) field.get(step);
    var collate = order.getItems().getFirst().getDeclaredCollate();
    return collate == null ? "default" : collate.getName();
  }

  /** The post-union collation gate keeps the captured accept result after a real collation change. */
  @Test
  public void postUnionOrderRetainsCapturedUncollatedAcceptance() throws Exception {
    var db = YTDBStrategyUtil.resolveYtdbSession(query(30, 40));
    var traversal = graph.traversal().V().hasLabel("CandidatePerson")
        .union(__.has("age", 30), __.has("age", 40)).order().by("name").asAdmin();
    try (var scope =
        com.jetbrains.youtrackdb.internal.core.metadata.PrivatePreparationSchemaScope.open(db)) {
      var inputs = GremlinStepWalker.WalkInputs.capture(traversal);
      assertThat(GremlinStepWalker.production().walkObserved(traversal, inputs, null)).isNotNull();
      changeSchema(other -> other.getMetadata().getSchema().getClass("CandidatePerson")
          .getProperty("name").setCollate("ci"));
      var captured = GremlinStepWalker.production().walkObserved(traversal, inputs, null);
      assertThat(captured).isNotNull();
      assertThat(captured.postConcatOps()).anyMatch(
          com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.PostConcatOp.Order.class::isInstance);
    }
    assertThat(GremlinStepWalker.production().walk(traversal)).isNull();
  }

  private void changeSchema(java.util.function.Consumer<DatabaseSessionEmbedded> change)
      throws InterruptedException {
    var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
    var writer = new Thread(() -> {
      try (var other = youTrackDB.open(databaseName, adminUser, adminPassword)) {
        change.accept(other);
      } catch (Throwable thrown) {
        failure.set(thrown);
      }
    }, "schema-view-writer");
    writer.start();
    writer.join(30000);
    if (writer.isAlive()) {
      writer.interrupt();
      writer.join(30000);
      throw new AssertionError("schema writer timed out");
    }
    assertThat(failure.get()).isNull();
  }

  /** Private Gremlin counts build ordinary aggregates without touching the predicate engine. */
  @Test
  @SuppressWarnings({"rawtypes", "unchecked"})
  public void privateGremlinCountDefersSecurityAndKeepsScalarClassification() throws Exception {
    var count = graph.traversal().V().hasLabel("CandidatePerson").count().asAdmin();
    var db = YTDBStrategyUtil.resolveYtdbSession(count);
    var built = new AtomicInteger();
    var security = db.getSharedContext().getSecurity();
    var field = com.jetbrains.youtrackdb.internal.core.metadata.security.SecurityShared.class
        .getDeclaredField("securityPredicateCache");
    field.setAccessible(true);
    var original = field.get(security);
    var observed = spy(new java.util.concurrent.ConcurrentHashMap<>());
    field.set(security, observed);
    try (var engine = mockStatic((Class) Class.forName(
        "com.jetbrains.youtrackdb.internal.core.metadata.security.SecurityEngine"),
        CALLS_REAL_METHODS)) {
      var prepare = new PrivateCandidatePreparation(new PrivatePrefixDiscovery(
          GremlinStepWalker.production()::walkObserved, (session, translation, scope) -> {
            var plan = GremlinToMatchStrategy.buildPlanEntry(session, translation, scope).value;
            built.incrementAndGet();
            assertThat(plan.getSteps()).noneMatch(
                com.jetbrains.youtrackdb.internal.core.sql.executor.CountFromClassStep.class::isInstance);
            assertThat(PlainBoundaryClassifier.classify(plan, translation).reason())
                .isEqualTo(
                    com.jetbrains.youtrackdb.internal.core.sql.executor.match.PlainPlanDecision.Reason.BOUNDARY_SHAPE);
            return GremlinPlanCache.Entry.owned(plan, scope.generation);
          }));
      try (var candidate = prepare.prepare(count,
          new PrivateCandidatePreparation.Policy(Set.of(count.getSteps().size())))) {
        assertThat(candidate.plan()).isNotNull();
        assertThat(built).hasValue(1);
        engine.verifyNoInteractions();
        org.mockito.Mockito.verifyNoInteractions(observed);
        assertThat(com.jetbrains.youtrackdb.internal.core.metadata.PrivatePreparationSchemaScope
            .isActive(db)).isFalse();
        var context = candidate.plan().getContext();
        var stream = candidate.plan().start();
        try {
          var row = stream.next(context);
          assertThat(row.getPropertyNames()).hasSize(1);
          assertThat(
              ((Number) row.getProperty(row.getPropertyNames().iterator().next())).longValue())
              .isEqualTo(2L);
          assertThat(stream.hasNext(context)).isFalse();
        } finally {
          stream.close(context);
        }
      }
    } finally {
      field.set(security, original);
    }
    assertThat(com.jetbrains.youtrackdb.internal.core.metadata.PrivatePreparationSchemaScope
        .isActive(db)).isFalse();
  }

  /** Production union recognition never creates a marker, even with pins or another marker. */
  @Test
  public void productionUnionKeepsLiveSchemaUnderUnrelatedPinsAndMarkers() {
    var traversal = graph.traversal().V().hasLabel("CandidatePerson")
        .union(__.has("age", 30), __.has("age", 40)).asAdmin();
    var db = YTDBStrategyUtil.resolveYtdbSession(traversal);
    db.getMetadata().makeThreadLocalSchemaSnapshot();
    try (var other = youTrackDB.open(databaseName, adminUser, adminPassword)) {
      assertThat(GremlinStepWalker.production().walk(traversal)).isNotNull();
      assertThat(com.jetbrains.youtrackdb.internal.core.metadata.PrivatePreparationSchemaScope
          .isActive(db)).isFalse();
      try (var scope =
          com.jetbrains.youtrackdb.internal.core.metadata.PrivatePreparationSchemaScope
              .open(other)) {
        var result = GremlinStepWalker.production().walk(traversal);
        assertThat(result).isNotNull();
        assertThat(result.childPlans()).hasSize(2);
        assertThat(com.jetbrains.youtrackdb.internal.core.metadata.PrivatePreparationSchemaScope
            .isActive(db)).isFalse();
        assertThat(com.jetbrains.youtrackdb.internal.core.metadata.PrivatePreparationSchemaScope
            .isActive(other)).isTrue();
      }
    } finally {
      db.getMetadata().clearThreadLocalSchemaSnapshot();
    }
  }

  private int initialPinDepth;

  /**
   * A real second session adds a non-indexed subclass after key extraction. Recognition, nested
   * SELECT scans and both copies retain the old collection scope. The next preparation sees it.
   */
  @Test
  public void schemaChangeBetweenCaptureAndLookupKeepsKeyAndPlansOnOneView() throws Exception {
    try (var probe = new PublicationProbe()) {
      var metadata = probe.session.getMetadata();
      var old = metadata.getImmutableSchemaSnapshot();
      var oldIds = old.getClass("CandidatePerson").getPolymorphicCollectionIds().clone();
      try (var baseline = probe.prepare().prepare(query(30, 40), policy)) {
        assertThat(baseline.plan()).isNotNull();
      }
      var oldKey = probe.key;
      probe.cache.invalidate();
      probe.beforeLookup = () -> {
        var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        var writer = new Thread(() -> {
          try (var other = youTrackDB.open(databaseName, adminUser, adminPassword)) {
            other.getMetadata().getSchema().createClass("CandidateChild",
                other.getMetadata().getSchema().getClass("CandidatePerson"));
          } catch (Throwable thrown) {
            failure.set(thrown);
          }
        }, "private-schema-writer");
        writer.start();
        try {
          writer.join(30000);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new AssertionError(interrupted);
        }
        assertThat(writer.isAlive()).isFalse();
        assertThat(failure.get()).isNull();
        assertThat(metadata.getImmutableSchemaSnapshot()).isSameAs(old);
      };
      probe.duringWalk = () -> {
        assertThat(metadata.getImmutableSchemaSnapshot()).isSameAs(old);
        assertThat(metadata.getImmutableSchemaSnapshot().getClass("CandidateChild")).isNull();
      };
      probe.duringBuild = () -> assertThat(metadata.getImmutableSchemaSnapshot()).isSameAs(old);
      probe.onCopy = copy -> {
        assertThat(metadata.getImmutableSchemaSnapshot()).isSameAs(old);
        var nested = com.jetbrains.youtrackdb.internal.core.sql.SQLEngine
            .parse("SELECT FROM CandidatePerson", probe.session)
            .createExecutionPlanNoCache(copy.getContext(), false);
        try {
          assertScanIds(nested, oldIds);
        } finally {
          nested.close();
        }
      };
      try (var prepared = probe.prepare().prepare(query(30, 40), policy)) {
        assertThat(prepared.plan()).isNotNull();
        assertThat(assertMatchScanIds(prepared.plan().getSteps(), oldIds)).isPositive();
        assertThat(probe.key).isEqualTo(oldKey);
      }
      assertThat(metadata.getImmutableSchemaSnapshot()).isNotSameAs(old);
      assertThat(metadata.getImmutableSchemaSnapshot().getClass("CandidateChild")).isNotNull();
    }
  }

  private int assertMatchScanIds(
      List<? extends com.jetbrains.youtrackdb.internal.core.query.ExecutionStep> steps,
      int[] expected) {
    int scans = 0;
    for (var step : steps) {
      if (step instanceof com.jetbrains.youtrackdb.internal.core.sql.executor.FetchFromClassExecutionStep scan
          && scan.getClassName().equals("CandidatePerson")) {
        try {
          var ids = step.getClass().getDeclaredField("collectionIds");
          ids.setAccessible(true);
          assertThat((int[]) ids.get(step)).containsExactlyInAnyOrder(expected);
          scans++;
        } catch (ReflectiveOperationException failure) {
          throw new AssertionError(failure);
        }
      }
      scans += assertMatchScanIds(step.getSubSteps(), expected);
    }
    return scans;
  }

  private void assertScanIds(InternalExecutionPlan plan, int[] expected) {
    var scan = plan.getSteps().stream()
        .filter(
            com.jetbrains.youtrackdb.internal.core.sql.executor.FetchFromClassExecutionStep.class::isInstance)
        .findFirst().orElseThrow();
    try {
      var ids = scan.getClass().getDeclaredField("collectionIds");
      ids.setAccessible(true);
      assertThat((int[]) ids.get(scan)).containsExactlyInAnyOrder(expected);
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError(failure);
    }
  }

  /** Cold and warm private copies neither read nor replace an existing physical cache template. */
  @Test
  public void privateCopiesLeavePhysicalCacheTemplateUntouched() {
    try (var probe = new PublicationProbe()) {
      var prepare = probe.prepare();
      try (var initial = prepare.prepare(query(30, 40), policy)) {
        probe.cache.putInternal("physical-control", initial.plan(), probe.session,
            new GremlinToMatchStrategy.CacheScope(probe.cache.getGeneration(), true,
                probe.session));
      }
      var physical = GremlinPlanCache.template("physical-control", probe.session);
      assertThat(physical).isNotNull();
      org.mockito.Mockito.clearInvocations(probe.cache);
      try (var warm = prepare.prepare(query(40, 30), policy)) {
        assertThat(warm.cacheHit()).isTrue();
      }
      try (var cold = prepare.prepare(query(30, 40),
          new PrivateCandidatePreparation.Policy(Set.of(3)))) {
        assertThat(cold.cacheHit()).isFalse();
      }
      verify(probe.cache, never()).getInternal(any(), any(), any());
      verify(probe.cache, never()).templateInternal(any(), any());
      verify(probe.cache, never()).putInternal(any(), any(), any(),
          org.mockito.ArgumentMatchers.any(GremlinToMatchStrategy.CacheScope.class));
      assertThat(GremlinPlanCache.template("physical-control", probe.session)).isSameAs(physical);
    }
  }

  /** Every private failure family preserves an unrelated outer pin and its exact snapshot. */
  @Test
  public void privateFailureFamiliesRestoreOuterSnapshot() {
    var db = YTDBStrategyUtil.resolveYtdbSession(query(30, 40));
    var metadata = db.getMetadata();
    metadata.makeThreadLocalSchemaSnapshot();
    var outer = metadata.getImmutableSchemaSnapshot();
    try {
      for (int family = 0; family < 5; family++) {
        try (var probe = new PublicationProbe();
            var classifier = mockStatic(PlainBoundaryClassifier.class, CALLS_REAL_METHODS);
            var capture = mockStatic(GremlinStepWalker.WalkInputs.class, CALLS_REAL_METHODS)) {
          var failure = new IllegalStateException("private failure " + family);
          switch (family) {
            case 0 -> capture.when(() -> GremlinStepWalker.WalkInputs.capture(any()))
                .thenThrow(failure);
            case 1 -> probe.duringBuild = () -> {
              throw failure;
            };
            case 2 -> classifier.when(() -> PlainBoundaryClassifier.classify(any(), any()))
                .thenThrow(failure);
            case 3 -> probe.onCopy = copy -> {
              throw failure;
            };
            case 4 -> {
              try (var cold = probe.prepare().prepare(query(30, 40), policy)) {
                assertThat(cold.plan()).isNotNull();
              }
              var template = ((GremlinTranslationTemplate.Candidate) probe.resident().value)
                  .translation().planTemplate();
              doAnswer(call -> {
                assertThat(metadata.getThreadLocalSchemaSnapshotPinCount()).isEqualTo(2);
                assertThat(metadata.getImmutableSchemaSnapshot()).isSameAs(outer);
                throw failure;
              }).when(template).copy(any(CommandContext.class));
            }
            default -> throw new AssertionError();
          }
          if (family == 1) {
            // Discovery records a build failure as a refusal rather than propagating it.
            try (var refused = probe.prepare().prepare(query(30, 40), policy)) {
              assertThat(refused.reason())
                  .isEqualTo(PrivatePrefixDiscovery.Reason.PLAN_BUILD_FAILURE);
            }
          } else {
            assertThatThrownBy(() -> probe.prepare().prepare(query(30, 40), policy))
                .isSameAs(failure);
          }
          assertThat(metadata.getThreadLocalSchemaSnapshotPinCount()).isEqualTo(1);
          assertThat(metadata.getImmutableSchemaSnapshot()).isSameAs(outer);
          assertThat(com.jetbrains.youtrackdb.internal.core.metadata.PrivatePreparationSchemaScope
              .isActive(db)).isFalse();
        }
      }
    } finally {
      metadata.clearThreadLocalSchemaSnapshot();
    }
  }

  private PrivateCandidatePreparation preparation(boolean failBuild) {
    return new PrivateCandidatePreparation(
        new PrivatePrefixDiscovery((traversal, inputs, observer) -> {
          walks.incrementAndGet();
          return GremlinStepWalker.production().walkObserved(traversal, inputs, observer);
        }, (session, translation, scope) -> {
          builds.incrementAndGet();
          if (failBuild) {
            throw new IllegalStateException("test plan failure");
          }
          return GremlinToMatchStrategy.buildPlanEntry(session, translation, scope);
        }));
  }

  private Traversal.Admin<?, ?> query(int prefix, int suffix) {
    return graph.traversal().V().hasLabel("CandidatePerson").has("age", prefix)
        .out("candidateKnows").optional(__.has("age", suffix)).asAdmin();
  }

  /** A real retained hit binds the prefix only and skips both recognition and planning. */
  @Test
  public void warmCandidateUsesFreshPrefixValuesAndLiteralExtent() {
    var prepare = preparation(false);
    var session = YTDBStrategyUtil.resolveYtdbSession(query(30, 40));
    var cache = GremlinPlanCache.instance(session);
    long hits = cache.getTranslationHits();
    long misses = cache.getTranslationMisses();
    for (int invocation = 0; invocation < 3; invocation++) {
      int value = invocation == 1 ? 40 : 30;
      try (var candidate = prepare.prepare(query(value, 100 + invocation), policy)) {
        assertThat(candidate.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
        assertThat(candidate.extent()).isEqualTo(3);
        assertThat(candidate.cacheHit()).isEqualTo(invocation > 0);
        assertThat(candidate.bindings()).containsEntry(0, value).hasSize(1);
        assertThat(candidate.plan().getContext().getInputParameters())
            .containsEntry(0, value).hasSize(1);
      }
    }
    assertThat(walks.get()).isEqualTo(2);
    assertThat(builds.get()).isEqualTo(1);
    assertThat(cache.getTranslationHits()).isEqualTo(hits + 2);
    assertThat(cache.getTranslationMisses()).isEqualTo(misses + 1);
  }

  /** Equal extraction keys cannot reuse an admitted template across a value bypass. */
  @Test
  public void valueBypassChangesAdmissionWithoutChangingTheShapeKey() {
    try (var probe = new PublicationProbe()) {
      var ordinary = valueModulatorRoot(new ValueTraversal<>("age"));
      var bypass = valueModulatorRoot(new ValueTraversal<>("age", __.values("age").asAdmin()));
      var ordinaryShape = partialExtraction(ordinary);
      var bypassShape = partialExtraction(bypass);
      assertThat(ordinaryShape.complete()).isTrue();
      assertThat(bypassShape.complete()).isTrue();
      assertThat(bypassShape.key()).isEqualTo(ordinaryShape.key());
      assertThat(new SuffixAdmissionFacts(ordinary).reason(3)).isNull();

      var prepare = probe.prepare();
      try (var cold = prepare.prepare(ordinary, policy)) {
        assertThat(cold.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
        assertThat(cold.extent()).isEqualTo(3);
        assertThat(cold.cacheHit()).isFalse();
      }
      var admittedKey = probe.key;
      var admitted = probe.resident();
      assertThat(admitted).isNotNull();
      assertThat(probe.originals).hasSize(1);
      probe.duringBuild = () -> {
        throw new AssertionError("A bypass must not build");
      };
      try (var refused = prepare.prepare(bypass, policy)) {
        assertThat(refused.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.OPAQUE_VALUE_BYPASS);
        assertThat(refused.plan()).isNull();
        assertThat(refused.cacheHit()).isFalse();
      }
      assertThat(probe.key).isNotEqualTo(admittedKey);
      assertThat(probe.cache.getTranslationEntry(admittedKey, probe.session)).isSameAs(admitted);
      assertThat(probe.originals).hasSize(1);
    }
  }

  private Traversal.Admin<?, ?> valueModulatorRoot(ValueTraversal<?, ?> modulator) {
    var root = graph.traversal().V().has("age", 30).out("candidateKnows")
        .valueMap("age").asAdmin();
    ((ByModulating) root.getEndStep()).modulateBy(modulator);
    return root;
  }

  /** The admission contract is part of every identity, including completed native decisions. */
  @Test
  public void deterministicRefusalIsRetainedButDoesNotPoisonAnotherPolicy() {
    var prepare = preparation(false);
    var none = new PrivateCandidatePreparation.Policy(Set.of());
    for (int invocation = 0; invocation < 2; invocation++) {
      try (var candidate = prepare.prepare(query(30, 40), none)) {
        assertThat(candidate.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.FOLD_CUT);
        assertThat(candidate.extent()).isEqualTo(-1);
        assertThat(candidate.cacheHit()).isEqualTo(invocation == 1);
      }
    }
    assertThat(walks.get()).isEqualTo(1);
    assertThat(builds.get()).isZero();
    try (var candidate = prepare.prepare(query(40, 30), policy)) {
      assertThat(candidate.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
      assertThat(candidate.cacheHit()).isFalse();
    }
    assertThat(walks.get()).isEqualTo(3);
  }

  /** An actual Policy{3} resident must not admit the same partial root under Policy{}. */
  @Test
  public void selectedCutThreeAndEmptyPolicyKeepIndependentWarmResidents() {
    var prepare = preparation(false);
    var three = new PrivateCandidatePreparation.Policy(Set.of(3));
    var none = new PrivateCandidatePreparation.Policy(Set.of());
    for (int invocation = 0; invocation < 2; invocation++) {
      try (var selected = prepare.prepare(query(30 + invocation, 40), three);
          var refused = prepare.prepare(query(30 + invocation, 40), none)) {
        assertThat(selected.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
        assertThat(selected.extent()).isEqualTo(3);
        assertThat(selected.bindings()).containsEntry(0, 30 + invocation);
        assertThat(selected.cacheHit()).isEqualTo(invocation == 1);
        assertThat(refused.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.FOLD_CUT);
        assertThat(refused.plan()).isNull();
        assertThat(refused.cacheHit()).isEqualTo(invocation == 1);
      }
    }
  }

  /** A transient planner exception has an observable reason and is never a cached refusal. */
  @Test
  public void failedPlanIsRetried() {
    var prepare = preparation(true);
    for (int invocation = 0; invocation < 2; invocation++) {
      try (var candidate = prepare.prepare(query(30, 40), policy)) {
        assertThat(candidate.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.PLAN_BUILD_FAILURE);
        assertThat(candidate.cacheHit()).isFalse();
        assertThat(candidate.plan()).isNull();
      }
    }
    assertThat(walks.get()).isEqualTo(4);
    assertThat(builds.get()).isEqualTo(2);
  }

  /** Changed suffix operands must not invalidate an independent prefix binding agreement. */
  @Test
  public void suffixOnlyOrderedOperandsDoNotEnterThePrefix() {
    var prepare = preparation(false);
    for (int invocation = 0; invocation < 2; invocation++) {
      var traversal = graph.traversal().V().hasLabel("CandidatePerson").has("age", 30)
          .out("candidateKnows").optional(__.out("candidateKnows").has("age", 40 + invocation))
          .asAdmin();
      try (var candidate = prepare.prepare(traversal, policy)) {
        assertThat(candidate.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
        assertThat(candidate.extent()).isEqualTo(3);
        assertThat(candidate.bindings()).containsEntry(0, 30).hasSize(1);
        assertThat(candidate.cacheHit()).isEqualTo(invocation == 1);
      }
    }
    assertThat(walks.get()).isEqualTo(2);
    assertThat(builds.get()).isEqualTo(1);
  }

  /** Earlier scalar and sorted fixtures refuse the old proper cuts before a build. */
  @Test
  public void incompatiblePrivateFixturesKeepStructuralRefusalWitnesses() {
    assertDeclaredRefusal(declaredRoot(), 2, PrivatePrefixDiscovery.Reason.SUFFIX_ORDER);
    var source = graph.traversal();
    var scalar = source.V().hasLabel("CandidatePerson").count().is(P.gt(0L)).asAdmin();
    var ordered = source.V().hasLabel("CandidatePerson").has("age", 30).out("candidateKnows")
        .optional(__.out("unused")).order().by("age").out("candidateKnows").has("age", 40)
        .limit(2).asAdmin();
    var cuts = new PrivateCandidatePreparation.Policy(Set.of(3));
    try (var count = preparation(false).prepare(scalar, cuts);
        var sort = preparation(false).prepare(ordered, cuts)) {
      assertThat(count.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.UNSUPPORTED_OUTPUT);
      assertThat(sort.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SUFFIX_ORDER);
      assertThat(count.plan()).isNull();
      assertThat(sort.plan()).isNull();
    }
    assertThat(builds).hasValue(0);
  }

  /** Inputs on safe but unclassified steps bypass the shared cache rather than class-collide. */
  @Test
  public void unclassifiedSafeSuffixIsIncomplete() {
    var first = graph.traversal().V().out("candidateKnows").path().from("first").asAdmin();
    var second = graph.traversal().V().out("candidateKnows").path().from("second").asAdmin();
    var session = YTDBStrategyUtil.resolveYtdbSession(first);
    for (var traversal : List.of(first, second)) {
      assertThat(QuerySafetyAdmission.prepare(traversal).reason())
          .isEqualTo(QuerySafetyAdmission.Reason.SAFE);
      var inputs = GremlinStepWalker.WalkInputs.capture(traversal);
      assertThat(GremlinShapeExtractor.extractPartial(GremlinStepWalker.PRODUCTION_RECOGNISERS,
          GremlinStepWalker.TRANSPARENT_STEPS, traversal, session, inputs).complete()).isFalse();
      assertThat(GremlinStepWalker.extractShape(traversal, session).complete()).isTrue();
      try (var candidate = preparation(false).prepare(traversal, policy)) {
        assertThat(candidate.cacheHit()).isFalse();
      }
    }
    // Every stateless native encoder is explicitly tied to the closed safety list.
    for (var step : graph.traversal().V().optional(__.out("unused")).asAdmin().getSteps()) {
      if (QuerySafetyAdmission.STRUCTURAL_NATIVE.contains(step.getClass())) {
        assertThat(QuerySafetyAdmission.nativeShapeComplete(step, new GremlinShapeEncoder(null)))
            .isTrue();
      }
    }
  }

  /** Two timeout flips around planning must not retain the intermediate default in MATCH. */
  @Test
  public void timeoutFlipUsesCapturedValueOnColdAndWarmPlans() {
    var session = YTDBStrategyUtil.resolveYtdbSession(query(30, 40));
    var configuration = session.getConfiguration();
    var previous = configuration.getValueAsLong(GlobalConfiguration.COMMAND_TIMEOUT);
    configuration.setValue(GlobalConfiguration.COMMAND_TIMEOUT, 17001L);
    var prepare = new PrivateCandidatePreparation(new PrivatePrefixDiscovery(
        GremlinStepWalker.production()::walkObserved, (db, translation, scope) -> {
          assertThat(scope.commandTimeout).isEqualTo(17001L);
          configuration.setValue(GlobalConfiguration.COMMAND_TIMEOUT, 29001L);
          try {
            return GremlinToMatchStrategy.buildPlanEntry(db, translation, scope);
          } finally {
            configuration.setValue(GlobalConfiguration.COMMAND_TIMEOUT, 17001L);
          }
        }));
    try {
      // Synchronise the cache's timeout stamp before capturing the tested preparation.
      GremlinPlanCache.instance(session).getTranslationEntry("timeout-test-miss", session);
      for (int invocation = 0; invocation < 2; invocation++) {
        try (var candidate = prepare.prepare(query(30, 40), policy)) {
          assertThat(candidate.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
          assertThat(candidate.cacheHit()).isEqualTo(invocation == 1);
          assertThat(candidate.plan().prettyPrint(0, 2).toString())
              .contains("17001ms").doesNotContain("29001ms");
        }
      }
    } finally {
      configuration.setValue(GlobalConfiguration.COMMAND_TIMEOUT, previous);
    }
  }

  /** Full supported outcomes retain the whole root extent, including ordered expansion steps. */
  @Test
  public void fullOrderedCandidateRetainsWholeRootExtent() {
    var prepare = preparation(false);
    for (int invocation = 0; invocation < 2; invocation++) {
      var traversal = graph.traversal().V().hasLabel("CandidatePerson")
          .has("age", 30 + invocation).order().by("age").out("candidateKnows").limit(2)
          .asAdmin();
      try (var candidate = prepare.prepare(traversal, policy)) {
        assertThat(candidate.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.FULL_SUPPORTED);
        assertThat(candidate.extent()).isEqualTo(5);
        assertThat(candidate.cacheHit()).isEqualTo(invocation == 1);
        assertThat(candidate.bindings()).containsEntry(0, 30 + invocation).hasSize(1);
        assertThat(candidate.plan()).isNotNull();
      }
    }
    assertThat(walks.get()).isEqualTo(1);
    assertThat(builds.get()).isEqualTo(1);
  }

  /** Source slicing before expansion retains a full candidate and actually reuses its template. */
  @Test
  public void sourceSliceBeforeHopHasWarmCandidate() {
    var prepare = preparation(false);
    for (int invocation = 0; invocation < 2; invocation++) {
      var traversal = graph.traversal().V().hasLabel("CandidatePerson")
          .order().by("age").limit(2).out("candidateKnows").asAdmin();
      try (var candidate = prepare.prepare(traversal, policy)) {
        assertThat(candidate.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.FULL_SUPPORTED);
        assertThat(candidate.extent()).isEqualTo(5);
        assertThat(candidate.cacheHit()).isEqualTo(invocation == 1);
        assertThat(candidate.plan()).isNotNull();
      }
    }
    assertThat(walks.get()).isEqualTo(1);
    assertThat(builds.get()).isEqualTo(1);
  }

  /** Full-path apply captures its timeout before the real builder sees a changed live setting. */
  @Test
  public void fullStrategyUsesCapturedTimeoutWhenConfigurationFlipsBeforePlanning() {
    var traversal = graph.traversal().V().hasLabel("CandidatePerson")
        .out("candidateKnows").asAdmin();
    var session = YTDBStrategyUtil.resolveYtdbSession(traversal);
    var configuration = session.getConfiguration();
    long previous = configuration.getValueAsLong(GlobalConfiguration.COMMAND_TIMEOUT);
    configuration.setValue(GlobalConfiguration.COMMAND_TIMEOUT, 17001L);
    var planned = new AtomicInteger();
    var strategy = new GremlinToMatchStrategy(GremlinToMatchTranslator::translate,
        (db, translation, scope) -> {
          planned.incrementAndGet();
          configuration.setValue(GlobalConfiguration.COMMAND_TIMEOUT, 29001L);
          return GremlinToMatchStrategy.buildPlanEntry(db, translation, scope);
        });
    GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.set(true);
    try {
      strategy.apply(traversal);
      assertThat(planned.get()).isEqualTo(1);
      assertThat(traversal.getStartStep())
          .isInstanceOf(
              com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.YTDBMatchPlanStep.class);
      var boundary =
          (com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.YTDBMatchPlanStep<?,
              ?>) traversal.getStartStep();
      assertThat(boundary.getPlan().prettyPrint(0, 2).toString())
          .contains("17001ms").doesNotContain("29001ms");
      boundary.getPlan().close();
    } finally {
      GremlinToMatchStrategy.FORCE_MATCH_FOR_TESTS.remove();
      configuration.setValue(GlobalConfiguration.COMMAND_TIMEOUT, previous);
    }
  }

  /** Full-only extraction does not allocate private root checkpoints. */
  @Test
  public void checkpointsBelongOnlyToPartialExtraction() throws Exception {
    var traversal = query(30, 40);
    var session = YTDBStrategyUtil.resolveYtdbSession(traversal);
    var production = GremlinStepWalker.extractShape(traversal, session);
    assertThat(production.encoder().harvested()).isFalse();
    var inputs = GremlinStepWalker.WalkInputs.capture(traversal);
    var partial = GremlinShapeExtractor.extractPartial(GremlinStepWalker.PRODUCTION_RECOGNISERS,
        GremlinStepWalker.TRANSPARENT_STEPS, traversal, session, inputs);
    var harvest = GremlinShapeEncoder.class.getDeclaredField("harvest");
    harvest.setAccessible(true);
    int productionActions = ((List<?>) harvest.get(production.encoder())).size();
    int privateActions = ((List<?>) harvest.get(partial.encoder())).size();
    assertThat(privateActions - productionActions).isEqualTo(traversal.getSteps().size());
    production.bindings();
    assertThat(production.rootEnds()).isEmpty();
    assertThat(partial.rootEnds()).hasSize(4);
    assertThat(partial.encoder().harvested()).isTrue();
    assertThatThrownBy(() -> partial.rootEnds().clear())
        .isInstanceOf(UnsupportedOperationException.class);
  }

  /** No-HasStep roots keep empty deferred evidence on both cold and warm private preparation. */
  @Test
  public void noHasStepColdAndWarmPreparationKeepsEmptyPrefixEvidence() {
    var prepare = preparation(false);
    for (int invocation = 0; invocation < 2; invocation++) {
      var traversal = graph.traversal().V().out("candidateKnows").values("name").asAdmin();
      var extraction = partialExtraction(traversal);
      assertThat(extraction.encoder().harvested()).isFalse();
      assertThat(extraction.rootEnds()).hasSize(3)
          .containsOnly(new GremlinShapeExtractor.BindingEnd(0, 0, 0));
      for (int extent = 1; extent <= 3; extent++) {
        var prefix = extraction.prefix(extent, true, 0);
        assertThat(prefix.bindings()).isEmpty();
        assertThat(prefix.hasContributions()).isEmpty();
        assertThat(prefix.nativeOperands()).isEmpty();
        assertThat(prefix.rootEnds()).hasSize(extent);
      }
      try (var candidate = prepare.prepare(traversal, policy)) {
        assertThat(candidate.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.FULL_SUPPORTED);
        assertThat(candidate.cacheHit()).isEqualTo(invocation == 1);
      }
    }
  }

  /** Every root boundary freezes the completed slots, independently of prefix access order. */
  @Test
  public void deferredPrefixesKeepIndependentSnapshotsAcrossScopesAndHops() {
    for (boolean reverse : List.of(false, true)) {
      var traversal = graph.traversal().V().has("age", 11)
          .and(__.has("age", 22), __.filter(__.has("age", 33)))
          .out("candidateKnows").has("age", 44).asAdmin();
      var extraction = partialExtraction(traversal);
      assertThat(extraction.encoder().harvested()).isFalse();
      // Removing the traversal after extraction makes a second structural visit observable.
      while (!traversal.getSteps().isEmpty()) {
        traversal.removeStep(0);
      }
      assertThat(extraction.rootEnds()).hasSize(5);
      assertThat(extraction.encoder().harvested()).isTrue();
      var extents = reverse ? List.of(5, 4, 3, 2, 1) : List.of(1, 2, 3, 4, 5);
      int[] counts = {0, 1, 3, 3, 4};
      for (int extent : extents) {
        var prefix = extraction.prefix(extent, true, 0);
        int count = counts[extent - 1];
        assertThat(prefix.bindings()).hasSize(count);
        for (int slot = 0; slot < count; slot++) {
          assertThat(prefix.bindings()).containsEntry(slot, 11 * (slot + 1));
        }
        assertThat(prefix.hasContributions())
            .containsExactlyElementsOf(extraction.hasContributions().subList(0, count));
        assertThat(prefix.bindings()).isSameAs(prefix.bindings());
        assertThat(prefix.hasContributions()).isSameAs(prefix.hasContributions());
        assertThatThrownBy(() -> prefix.bindings().put(99, 99))
            .isInstanceOf(UnsupportedOperationException.class);
      }
      assertThat(extraction.bindings()).hasSize(4);
      assertThat(extraction.rootEnds()).extracting(GremlinShapeExtractor.BindingEnd::bindings)
          .containsExactly(0, 1, 3, 3, 4);
    }
    for (boolean reverse : List.of(false, true)) {
      var traversal = graph.traversal().V().order().by("age").limit(2)
          .out("candidateKnows").has("age", 30).out("candidateKnows")
          .has("age", 40).asAdmin();
      var extraction = partialExtraction(traversal);
      var first = extraction.prefix(reverse ? 7 : 5, false, 0);
      var second = extraction.prefix(reverse ? 5 : 7, false, 0);
      var shortPrefix = reverse ? second : first;
      var longPrefix = reverse ? first : second;
      // Ordered-filter operands are native values, not SQL parameter slots.
      assertThat(shortPrefix.bindings()).isEmpty();
      assertThat(longPrefix.bindings()).isEmpty();
      var firstOperand = NativeHasOperands.capture(List.of(
          new org.apache.tinkerpop.gremlin.process.traversal.step.util.HasContainer("age",
              org.apache.tinkerpop.gremlin.process.traversal.P.eq(30))));
      var secondOperand = NativeHasOperands.capture(List.of(
          new org.apache.tinkerpop.gremlin.process.traversal.step.util.HasContainer("age",
              org.apache.tinkerpop.gremlin.process.traversal.P.eq(40))));
      assertThat(shortPrefix.nativeOperands()).containsExactly(firstOperand);
      assertThat(longPrefix.nativeOperands()).containsExactly(firstOperand, secondOperand);
      assertThat(longPrefix.nativeOperands()).hasSize(2)
          .containsExactlyElementsOf(extraction.nativeOperands());
      assertThat(shortPrefix.nativeOperands()).isSameAs(shortPrefix.nativeOperands());
      assertThatThrownBy(() -> shortPrefix.nativeOperands().clear())
          .isInstanceOf(UnsupportedOperationException.class);
    }
  }

  /** A shared resident rebinds prefix values and copies its context for the current reader. */
  @Test
  public void sharedCandidateRebindsAcrossUsersWithoutSharingInvocationPlans() {
    try (var reader = youTrackDB.cachedPool(databaseName, readerUser, readerPassword).asGraph()) {
      var adminDb = graphSession();
      var readerQuery = reader.traversal().V().hasLabel("CandidatePerson").has("age", 40)
          .out("candidateKnows").optional(__.has("age", 30)).asAdmin();
      var readerDb = YTDBStrategyUtil.resolveYtdbSession(readerQuery);
      var cache = GremlinPlanCache.instance(adminDb);
      assertThat(readerDb).isNotSameAs(adminDb);
      assertThat(GremlinPlanCache.instance(readerDb)).isSameAs(cache);
      long hits = cache.getTranslationHits();
      var prepare = preparation(false);
      try (var cold = prepare.prepare(query(30, 40), policy);
          var warm = prepare.prepare(readerQuery, policy)) {
        assertThat(cold.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
        assertThat(warm.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
        assertThat(cold.extent()).isEqualTo(3);
        assertThat(warm.extent()).isEqualTo(3);
        assertThat(readerQuery.getSteps()).hasSize(4);
        assertThat(cold.cacheHit()).isFalse();
        assertThat(warm.cacheHit()).isTrue();
        assertThat(cache.getTranslationHits()).isEqualTo(hits + 1);
        assertThat(cold.bindings()).containsExactlyEntriesOf(java.util.Map.of(0, 30));
        assertThat(warm.bindings()).containsExactlyEntriesOf(java.util.Map.of(0, 40));
        assertThat(warm.plan()).isNotSameAs(cold.plan());
        assertThat(warm.plan().getContext()).isNotSameAs(cold.plan().getContext());
        assertThat(cold.plan().getContext().getDatabaseSession()).isSameAs(adminDb);
        assertThat(warm.plan().getContext().getDatabaseSession()).isSameAs(readerDb);
        assertThat(warm.plan().getContext().getInputParameters())
            .containsExactlyEntriesOf(java.util.Map.of(0, 40));
        assertThat(cold.plan().getContext().getInputParameters())
            .containsExactlyEntriesOf(java.util.Map.of(0, 30));
      }
      assertThat(walks).hasValue(2);
      assertThat(builds).hasValue(1);
    }
  }

  /**
   * Ordinary count shortcuts stay uncacheable. Private full count copies defer permission checks
   * until execution and obey each user's policy after a real warm hit.
   */
  @Test
  public void ordinaryUncacheableCountAndPrivateCrossPolicyCountHaveIndependentControls() {
    // A graph session owns an outer transaction. Commit the policy independently before readers open.
    graph.tx().commit();
    try (var writer = youTrackDB.open(databaseName, adminUser, adminPassword)) {
      writer.begin();
      var security = writer.getSharedContext().getSecurity();
      var restriction = security.createSecurityPolicy(writer, "candidateReaderAge");
      restriction.setActive(true);
      restriction.setReadRule("age = 40");
      security.saveSecurityPolicy(writer, restriction);
      security.setSecurityPolicy(writer, writer.getMetadata().getSecurity().getRole("reader"),
          "database.class.CandidatePerson", restriction);
      writer.commit();
    }
    var adminDb = graphSession();
    var context = new com.jetbrains.youtrackdb.internal.core.command.BasicCommandContext(adminDb);
    var ordinary = com.jetbrains.youtrackdb.internal.core.sql.SQLEngine.parse(
        "MATCH {class:CandidatePerson,as:v} RETURN count(*) AS n", adminDb)
        .createExecutionPlanNoCache(context, false);
    try {
      assertThat(ordinary.getSteps()).anyMatch(
          com.jetbrains.youtrackdb.internal.core.sql.executor.CountFromClassStep.class::isInstance);
      assertThat(ordinary.canBeCached()).isFalse();
      assertThat(executeScalar(ordinary)).isEqualTo(2L);
    } finally {
      ordinary.close();
    }
    try (var reader = youTrackDB.cachedPool(databaseName, readerUser, readerPassword).asGraph()) {
      var readerQuery = reader.traversal().V().hasLabel("CandidatePerson").count().asAdmin();
      var readerDb = YTDBStrategyUtil.resolveYtdbSession(readerQuery);
      assertThat(readerDb.getCurrentUser().getName(readerDb)).isEqualTo(readerUser);
      var security = readerDb.getSharedContext().getSecurity();
      var effective = security.getSecurityPolicy(readerDb,
          readerDb.getMetadata().getSecurity().getRole("reader"), "database.class.CandidatePerson");
      assertThat(effective).isNotNull();
      assertThat(effective.isActive()).isTrue();
      assertThat(effective.getReadRule()).isEqualTo("age = 40");
      // Independent permission-aware execution precedes any private count execution.
      try (var oracle = readerDb.query("SELECT FROM CandidatePerson")) {
        assertThat(oracle.stream().count()).isEqualTo(1L);
      }
      try (var oracle = adminDb.query("SELECT FROM CandidatePerson")) {
        assertThat(oracle.stream().count()).isEqualTo(2L);
      }
      var cache = GremlinPlanCache.instance(adminDb);
      assertThat(readerDb).isNotSameAs(adminDb);
      assertThat(GremlinPlanCache.instance(readerDb)).isSameAs(cache);
      cache.invalidate();
      long hits = cache.getTranslationHits();
      var cuts = new PrivateCandidatePreparation.Policy(Set.of(3));
      var prepare = preparation(false);
      try (var cold = prepare.prepare(graph.traversal().V().hasLabel("CandidatePerson").count()
          .asAdmin(), cuts);
          var warm = prepare.prepare(readerQuery, cuts)) {
        assertThat(cold.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.FULL_SUPPORTED);
        assertThat(warm.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.FULL_SUPPORTED);
        assertThat(cold.extent()).isEqualTo(3);
        assertThat(warm.extent()).isEqualTo(3);
        assertThat(readerQuery.getSteps()).hasSize(3);
        assertThat(cold.cacheHit()).isFalse();
        assertThat(warm.cacheHit()).isTrue();
        assertThat(cache.getTranslationHits()).isEqualTo(hits + 1);
        assertThat(cold.bindings()).isEmpty();
        assertThat(warm.bindings()).isEmpty();
        assertThat(warm.plan()).isNotSameAs(cold.plan());
        assertThat(cold.plan().getContext().getDatabaseSession()).isSameAs(adminDb);
        assertThat(warm.plan().getContext().getDatabaseSession()).isSameAs(readerDb);
        for (var plan : List.of(cold.plan(), warm.plan())) {
          assertThat(plan.getSteps()).noneMatch(
              com.jetbrains.youtrackdb.internal.core.sql.executor.CountFromClassStep.class::isInstance);
        }
        assertThat(com.jetbrains.youtrackdb.internal.core.metadata.PrivatePreparationSchemaScope
            .isActive(adminDb)).isFalse();
        assertThat(com.jetbrains.youtrackdb.internal.core.metadata.PrivatePreparationSchemaScope
            .isActive(readerDb)).isFalse();
        // Execute the standalone count under each invocation's session.
        assertThat(executeScalar(cold.plan())).isEqualTo(2L);
        assertThat(executeScalar(warm.plan())).isEqualTo(1L);
        try (var oracle = readerDb.query("SELECT FROM CandidatePerson")) {
          assertThat(oracle.stream().count()).isEqualTo(1L);
        }
        try (var oracle = adminDb.query("SELECT FROM CandidatePerson")) {
          assertThat(oracle.stream().count()).isEqualTo(2L);
        }
      }
      assertThat(walks).hasValue(1);
      assertThat(builds).hasValue(1);
    }
  }

  /** A proper cut shares a template, not read permissions or live plans across sessions. */
  @Test
  public void privateProperCutDefersCrossPolicyReadsToEachSession() {
    var visible = graph.traversal().V().has("age", 40).next();
    visible.addEdge("candidateKnows", visible);
    graph.tx().commit();
    try (var writer = youTrackDB.open(databaseName, adminUser, adminPassword)) {
      writer.begin();
      var security = writer.getSharedContext().getSecurity();
      var restriction = security.createSecurityPolicy(writer, "candidateReaderAge");
      restriction.setActive(true);
      restriction.setReadRule("age = 40");
      security.saveSecurityPolicy(writer, restriction);
      security.setSecurityPolicy(writer, writer.getMetadata().getSecurity().getRole("reader"),
          "database.class.CandidatePerson", restriction);
      writer.commit();
    }
    try (var reader = youTrackDB.cachedPool(databaseName, readerUser, readerPassword).asGraph()) {
      var adminRoot = graph.traversal().V().hasLabel("CandidatePerson").out("candidateKnows")
          .optional(__.has("age", 40)).asAdmin();
      var readerRoot = reader.traversal().V().hasLabel("CandidatePerson").out("candidateKnows")
          .optional(__.has("age", 40)).asAdmin();
      var adminDb = YTDBStrategyUtil.resolveYtdbSession(adminRoot);
      var readerDb = YTDBStrategyUtil.resolveYtdbSession(readerRoot);
      assertThat(readerDb).isNotSameAs(adminDb);
      assertThat(readerDb.getCurrentUser().getName(readerDb)).isEqualTo(readerUser);
      var security = readerDb.getSharedContext().getSecurity();
      var restriction = security.getSecurityPolicy(readerDb,
          readerDb.getMetadata().getSecurity().getRole("reader"), "database.class.CandidatePerson");
      assertThat(restriction.isActive()).isTrue();
      assertThat(restriction.getReadRule()).isEqualTo("age = 40");
      var cache = GremlinPlanCache.instance(adminDb);
      assertThat(GremlinPlanCache.instance(readerDb)).isSameAs(cache);
      long hits = cache.getTranslationHits();
      var prepare = preparation(false);
      var cuts = new PrivateCandidatePreparation.Policy(Set.of(3));
      try (var cold = prepare.prepare(adminRoot, cuts);
          var warm = prepare.prepare(readerRoot, cuts)) {
        assertThat(adminRoot.getSteps()).hasSize(4);
        assertThat(readerRoot.getSteps()).hasSize(4);
        for (var invocation : List.of(cold, warm)) {
          assertThat(invocation.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
          assertThat(invocation.extent()).isEqualTo(3);
          assertThat(invocation.bindings()).isEmpty();
        }
        assertThat(cold.cacheHit()).isFalse();
        assertThat(warm.cacheHit()).isTrue();
        assertThat(cache.getTranslationHits()).isEqualTo(hits + 1);
        assertThat(warm.plan()).isNotSameAs(cold.plan());
        assertThat(warm.plan().getContext()).isNotSameAs(cold.plan().getContext());
        assertThat(cold.plan().getContext().getDatabaseSession()).isSameAs(adminDb);
        assertThat(warm.plan().getContext().getDatabaseSession()).isSameAs(readerDb);
        assertThat(countPlanRows(cold.plan())).isEqualTo(2);
        assertThat(countPlanRows(warm.plan())).isEqualTo(1);
      }
      assertThat(walks).hasValue(2);
      assertThat(builds).hasValue(1);
    }
  }

  private static int countPlanRows(InternalExecutionPlan plan) {
    var context = plan.getContext();
    var stream = plan.start();
    try {
      int count = 0;
      while (stream.hasNext(context)) {
        stream.next(context);
        count++;
      }
      return count;
    } finally {
      stream.close(context);
    }
  }

  private long executeScalar(InternalExecutionPlan plan) {
    var context = plan.getContext();
    var stream = plan.start();
    try {
      var row = stream.next(context);
      assertThat(row.getPropertyNames()).hasSize(1);
      var value = (Number) row.getProperty(row.getPropertyNames().iterator().next());
      assertThat(stream.hasNext(context)).isFalse();
      return value.longValue();
    } finally {
      stream.close(context);
    }
  }

  /**
   * Count extraction, lookup, recognition and build separately. Changing policy or using the
   * production full key must not consume a candidate resident, even for the same traversal shape.
   */
  @Test
  public void operationAccountingAndPrivateFullPolicyIsolationUseActualEntries() {
    var db = graphSession();
    var cache = spy(GremlinPlanCache.instance(db));
    var extractions = new AtomicInteger();
    var lookups = new AtomicInteger();
    var keys = new ArrayList<Object>();
    org.mockito.stubbing.Answer<Object> recordLookup = call -> {
      lookups.incrementAndGet();
      keys.add(call.getArgument(0));
      return call.callRealMethod();
    };
    // Preparation looks up with the captured generation. The two-argument form reads a resident.
    doAnswer(recordLookup).when(cache).getTranslationEntry(any(Object.class), any());
    doAnswer(recordLookup).when(cache).getTranslationEntry(any(Object.class),
        any(DatabaseSessionEmbedded.class), anyLong());
    try (var caches = mockStatic(GremlinPlanCache.class, CALLS_REAL_METHODS);
        var extractor = mockStatic(GremlinShapeExtractor.class, call -> {
          if (call.getMethod().getName().equals("extractPartial")) {
            extractions.incrementAndGet();
          }
          return call.callRealMethod();
        })) {
      caches.when(() -> GremlinPlanCache.instance(db)).thenReturn(cache);
      var prepare = preparation(false);
      long hits = cache.getTranslationHits();
      for (int invocation = 0; invocation < 2; invocation++) {
        extractions.set(0);
        lookups.set(0);
        walks.set(0);
        builds.set(0);
        try (var candidate = prepare.prepare(query(30 + invocation, 40), policy)) {
          assertThat(candidate.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
          assertThat(candidate.extent()).isEqualTo(3);
          assertThat(candidate.cacheHit()).isEqualTo(invocation == 1);
          assertThat(candidate.bindings()).containsExactlyEntriesOf(
              java.util.Map.of(0, 30 + invocation));
          assertThat(extractions).hasValue(1);
          assertThat(lookups).hasValue(1);
          assertThat(walks).hasValue(invocation == 0 ? 2 : 0);
          assertThat(builds).hasValue(invocation == 0 ? 1 : 0);
        }
      }
      assertThat(cache.getTranslationHits()).isEqualTo(hits + 1);
      assertThat(keys.get(1)).isEqualTo(keys.getFirst());
      var originalKey = keys.getFirst();
      var resident = cache.getTranslationEntry(originalKey, db);
      assertThat(resident.value).isInstanceOf(GremlinTranslationTemplate.Candidate.class);
      // Same selected extent, different policy identity. The first resident remains intact.
      try (var different = prepare.prepare(query(40, 30),
          new PrivateCandidatePreparation.Policy(Set.of(3)))) {
        assertThat(different.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
        assertThat(different.extent()).isEqualTo(3);
        assertThat(different.cacheHit()).isFalse();
      }
      var otherKey = keys.getLast();
      assertThat(otherKey).isNotEqualTo(originalKey);
      assertThat(cache.containsTranslation(otherKey)).isTrue();
      assertThat(cache.getTranslationEntry(originalKey, db)).isSameAs(resident);
      var fullKeys = new ArrayList<Object>();
      var fullResidents = new ArrayList<GremlinPlanCache.Entry<GremlinTranslationTemplate>>();
      for (var fullPolicy : List.of(policy, new PrivateCandidatePreparation.Policy(Set.of(3)))) {
        try (var full = prepare.prepare(fullQuery(30), fullPolicy)) {
          assertThat(full.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.FULL_SUPPORTED);
          assertThat(full.extent()).isEqualTo(5);
          assertThat(full.cacheHit()).isFalse();
        }
        var fullKey = keys.getLast();
        fullKeys.add(fullKey);
        var fullResident = cache.getTranslationEntry(fullKey, db);
        fullResidents.add(fullResident);
        assertThat(fullResident.value)
            .isInstanceOf(GremlinTranslationTemplate.Candidate.class);
        try (var warm = prepare.prepare(fullQuery(40), fullPolicy)) {
          assertThat(warm.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.FULL_SUPPORTED);
          assertThat(warm.extent()).isEqualTo(5);
          assertThat(warm.cacheHit()).isTrue();
          assertThat(warm.bindings()).containsExactlyEntriesOf(java.util.Map.of(0, 40));
        }
      }
      assertThat(fullKeys.get(0)).isNotEqualTo(fullKeys.get(1));
      var shape = GremlinStepWalker.extractShape(fullQuery(30), db).key();
      assertThat(fullKeys).doesNotContain(shape);
      assertThat(cache.getTranslationEntry(shape, db)).isNull();
      GremlinToMatchStrategy.instance().apply(fullQuery(30));
      var ordinary = cache.getTranslationEntry(shape, db);
      assertThat(ordinary).isNotNull();
      assertThat(ordinary.value).isInstanceOf(GremlinTranslationTemplate.Translate.class);
      for (int index = 0; index < fullKeys.size(); index++) {
        assertThat(cache.getTranslationEntry(fullKeys.get(index), db))
            .isSameAs(fullResidents.get(index)).isNotSameAs(ordinary);
      }
      assertThat(cache.getTranslationEntry(originalKey, db)).isSameAs(resident);
    }
  }

  /**
   * Classification belongs to the selected original and actual boundary. Its complete immutable
   * decision survives publication and a genuine warm hit without classifying a copied plan.
   */
  @Test
  public void selectedClassificationIsReusedWithoutReclassifyingCopies() {
    try (var probe = new PublicationProbe();
        var classifier = mockStatic(PlainBoundaryClassifier.class, CALLS_REAL_METHODS)) {
      var prepare = probe.prepare();
      var decisions = new ArrayList<
          com.jetbrains.youtrackdb.internal.core.sql.executor.match.PlainPlanDecision>();
      classifier.when(() -> PlainBoundaryClassifier.classify(any(), any()))
          .thenAnswer(call -> {
            var decision =
                (com.jetbrains.youtrackdb.internal.core.sql.executor.match.PlainPlanDecision) call
                    .callRealMethod();
            decisions.add(decision);
            return decision;
          });
      try (var cold = prepare.prepare(query(30, 40), policy)) {
        assertThat(cold.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
        assertThat(cold.extent()).isEqualTo(3);
        assertThat(cold.cacheHit()).isFalse();
      }
      assertThat(decisions).hasSize(1);
      var resident = (GremlinTranslationTemplate.Candidate) probe.resident().value;
      assertThat(resident.translation().decision()).isSameAs(decisions.getFirst());
      probe.duringWalk = () -> {
        throw new AssertionError("warm candidate must not recognize");
      };
      probe.duringBuild = () -> {
        throw new AssertionError("warm candidate must not build");
      };
      var root = query(40, 30);
      var facts = new SuffixAdmissionFacts(root);
      assertThat(facts.reason(3)).isNull();
      try (var warm = prepare.prepare(root, policy)) {
        assertThat(warm.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
        assertThat(warm.extent()).isEqualTo(3);
        assertThat(warm.cacheHit()).isTrue();
        assertThat(warm.bindings()).containsExactlyEntriesOf(Map.of(0, 40));
        assertThat(warm.admissionVisits()).isEqualTo(facts.visits());
      }
      assertThat(decisions).hasSize(1);
    }
  }

  /** Every configured bypass reaches private preparation without candidate lookup or publication. */
  @Test
  public void admittedNativeFixturesReachPrivateExtractionAndBypassIncompleteInputs() {
    var fixtures = QuerySafetyAdmissionTest.nativeFixtures(() -> graph.traversal().V()
        .hasLabel("CandidatePerson").has("age", 30).out("candidateKnows"));
    for (var fixture : fixtures) {
      var traversal = fixture.traversal();
      assertThat(QuerySafetyAdmission.prepare(traversal).reason())
          .as(fixture.name()).isEqualTo(QuerySafetyAdmission.Reason.SAFE);
      assertThat(partialExtraction(traversal).complete())
          .as("private extraction of %s", fixture.name()).isEqualTo(fixture.complete());
      if (fixture.complete()) {
        continue;
      }
      try (var probe = new PublicationProbe()) {
        probe.key = null;
        org.mockito.Mockito.clearInvocations(probe.cache);
        try (var candidate = probe.prepare().prepare(traversal, policy)) {
          assertThat(candidate.reason()).as(fixture.name())
              .isNotEqualTo(PrivatePrefixDiscovery.Reason.SAFETY_VETO);
          assertThat(candidate.cacheHit()).as(fixture.name()).isFalse();
          assertThat(probe.key).as("no lookup for %s", fixture.name()).isNull();
        }
        verify(probe.cache, never()).getTranslationEntry(any(Object.class), any());
        verify(probe.cache, never()).getTranslationEntry(any(Object.class), any(),
            org.mockito.ArgumentMatchers.anyLong());
        verify(probe.cache, never()).putTranslationInternal(any(Object.class), any(), any(),
            org.mockito.ArgumentMatchers.anyLong(), any());
        verify(probe.cache, never()).putTranslationInternal(any(Object.class), any(), any(),
            org.mockito.ArgumentMatchers.anyLong());
      }
    }
  }

  /** Child properties and literals survive extraction for each single-child native parent. */
  @Test
  @SuppressWarnings({"rawtypes", "unchecked"})
  public void completeNativeParentsEncodeChildInputsAndCurrentBindings() {
    List<BiFunction<
        GraphTraversal,
        Traversal,
        GraphTraversal>> parents =
            List.of((root, child) -> root.local(child), (root, child) -> root.optional(child),
                (root, child) -> root.map(child), (root, child) -> root.flatMap(child));
    for (var parent : parents) {
      Supplier<
          GraphTraversal> root =
              () -> graph.traversal().V().hasLabel("CandidatePerson").has("age", 30)
                  .out("candidateKnows");
      var first = partialExtraction(parent.apply(root.get(), __.has("age", 40)).asAdmin());
      var literal = partialExtraction(parent.apply(root.get(), __.has("age", 50)).asAdmin());
      var property = partialExtraction(parent.apply(root.get(), __.has("name", "second"))
          .asAdmin());
      assertThat(first.complete()).isTrue();
      assertThat(literal.complete()).isTrue();
      assertThat(property.complete()).isTrue();
      assertThat(literal.key()).isEqualTo(first.key());
      assertThat(property.key()).isNotEqualTo(first.key());
      assertThat(first.bindings())
          .containsExactlyInAnyOrderEntriesOf(Map.of(0, 30, 1, 40));
      assertThat(literal.bindings())
          .containsExactlyInAnyOrderEntriesOf(Map.of(0, 30, 1, 50));
      assertThat(property.bindings()).containsExactlyInAnyOrderEntriesOf(
          Map.of(0, 30, 1, "second"));
    }
  }

  /** Coalesce identity includes every local child in order, not just its first arm. */
  @Test
  public void coalesceLaterChildOrderAndLiteralsHaveIndependentExtractionControls() {
    Supplier<
        GraphTraversal<?, ?>> root =
            () -> graph.traversal().V().hasLabel("CandidatePerson").has("age", 30)
                .out("candidateKnows");
    var first = partialExtraction(root.get().coalesce(__.has("age", 40),
        __.has("name", "first")).asAdmin());
    var literal = partialExtraction(root.get().coalesce(__.has("age", 50),
        __.has("name", "second")).asAdmin());
    var later = partialExtraction(root.get().coalesce(__.has("age", 40),
        __.has("age", 40)).asAdmin());
    var reordered = partialExtraction(root.get().coalesce(__.has("name", "first"),
        __.has("age", 40)).asAdmin());
    for (var extraction : List.of(first, literal, later, reordered)) {
      assertThat(extraction.complete()).isTrue();
    }
    assertThat(literal.key()).isEqualTo(first.key());
    assertThat(later.key()).isNotEqualTo(first.key());
    assertThat(reordered.key()).isNotEqualTo(first.key());
    assertThat(first.bindings()).containsExactlyInAnyOrderEntriesOf(
        Map.of(0, 30, 1, 40, 2, "first"));
    assertThat(literal.bindings()).containsExactlyInAnyOrderEntriesOf(
        Map.of(0, 30, 1, 50, 2, "second"));
    assertThat(later.bindings()).containsExactlyInAnyOrderEntriesOf(
        Map.of(0, 30, 1, 40, 2, 40));
    assertThat(reordered.bindings()).containsExactlyInAnyOrderEntriesOf(
        Map.of(0, 30, 1, "first", 2, 40));
    assertCandidatePair(() -> root.get().coalesce(__.values("name"), __.values("age")).asAdmin(),
        () -> root.get().coalesce(__.values("name"), __.values("name")).asAdmin(), false, true);
    assertCandidatePair(() -> root.get().coalesce(__.values("name"), __.values("age")).asAdmin(),
        () -> root.get().coalesce(__.values("age"), __.values("name")).asAdmin(), false, true);
  }

  /** Identity and internal end markers have labels. IsStep also has an operator and value type. */
  @Test
  public void completeNativeLeafInputsHavePrivateShapeControls() {
    for (String name : List.of("IdentityStep", "EndStep", "IsStep")) {
      var fixtures = QuerySafetyAdmissionTest.nativeFixtures(() -> graph.traversal().V()
          .hasLabel("CandidatePerson").has("age", 30).out("candidateKnows"));
      var fixture = fixtures.stream().filter(item -> item.name().equals(name)).findFirst()
          .orElseThrow();
      var first = partialExtraction(fixture.traversal());
      fixture.step().addLabel("nativeResult");
      var labelled = partialExtraction(fixture.traversal());
      assertThat(first.complete()).isTrue();
      assertThat(labelled.complete()).isTrue();
      assertThat(labelled.key()).as(name).isNotEqualTo(first.key());
      assertThat(first.bindings()).containsExactlyInAnyOrderEntriesOf(Map.of(0, 30));
      assertThat(labelled.bindings()).isEqualTo(first.bindings());
    }
    var gt = partialExtraction(graph.traversal().V().is(
        P.gt(1)).asAdmin());
    var literal = partialExtraction(graph.traversal().V().is(P.gt(2)).asAdmin());
    var lt = partialExtraction(graph.traversal().V().is(
        P.lt(1)).asAdmin());
    var type = partialExtraction(graph.traversal().V().is(
        P.gt(1L)).asAdmin());
    assertThat(gt.complete()).isTrue();
    assertThat(literal.complete()).isTrue();
    assertThat(literal.key()).isEqualTo(gt.key());
    assertThat(literal.bindings()).isEmpty();
    assertThat(lt.complete()).isTrue();
    assertThat(type.complete()).isTrue();
    assertThat(gt.key()).isNotEqualTo(lt.key()).isNotEqualTo(type.key());
    // Native IsStep values stay on the original suffix. They are not MATCH parameter slots.
    assertThat(gt.bindings()).isEmpty();
    assertThat(lt.bindings()).isEmpty();
    assertThat(type.bindings()).isEmpty();
  }

  /** Collision pairs reach candidate lookup, not just encoder equality or composite-key equality. */
  @Test
  public void candidateCollisionMatrixSeparatesStructureAndRebindsOnlyLiterals() {
    assertCandidatePair(() -> query(30, 40), () -> query(40, 40), true, true);
    assertCandidatePair(() -> query(30, 40), () -> query(30, 30), true, true);
    assertCandidatePair(() -> query(30, 40), () -> graph.traversal().V()
        .hasLabel("CandidatePerson").has("name", "first").out("candidateKnows")
        .optional(__.has("age", 40)).asAdmin(), false, true);
    assertCandidatePair(() -> query(30, 40), () -> graph.traversal().V()
        .hasLabel("CandidatePerson").out("candidateKnows").has("age", 30)
        .optional(__.has("age", 40)).asAdmin(), false, true);
    assertCandidatePair(() -> query(30, 40), () -> graph.traversal().V()
        .hasLabel("CandidatePerson").has("age", 30).out("candidateKnows")
        .optional(__.has("name", "first")).asAdmin(), false, true);
    assertCandidatePair(() -> query(30, 40), () -> graph.traversal().V()
        .hasLabel("CandidatePerson").has("age", 30).out("candidateKnows")
        .local(__.has("age", 40)).asAdmin(), false, true);
    assertCandidatePair(() -> query(30, 40), () -> graph.traversal().V()
        .hasLabel("CandidatePerson").has("age", 30).identity().out("candidateKnows")
        .optional(__.has("age", 40)).asAdmin(), false, true);
    assertCandidatePair(() -> query(30, 40), () -> graph.traversal().V()
        .hasLabel("CandidatePerson").has("age", 30).out("candidateKnows").fold()
        .optional(__.is(P.eq("unused"))).asAdmin(), false, true);
    assertCandidatePair(() -> query(30, 40), () -> graph.traversal().V()
        .hasLabel("CandidatePerson").has("age", 30).out("candidateKnows").path()
        .asAdmin(), false, false);
  }

  private void assertCandidatePair(java.util.function.Supplier<Traversal.Admin<?, ?>> first,
      java.util.function.Supplier<Traversal.Admin<?, ?>> second, boolean sameKey,
      boolean complete) {
    try (var probe = new PublicationProbe()) {
      var prepare = probe.prepare();
      try (var seed = prepare.prepare(first.get(), policy)) {
        assertThat(seed.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
        assertThat(seed.extent()).isEqualTo(3);
      }
      var key = probe.key;
      assertThat(probe.cache.containsTranslation(key)).isTrue();
      long hits = probe.cache.getTranslationHits();
      probe.key = null;
      var traversal = second.get();
      assertThat(partialExtraction(traversal).complete()).isEqualTo(complete);
      try (var candidate = prepare.prepare(traversal, policy)) {
        assertThat(candidate.cacheHit()).isEqualTo(sameKey);
        assertThat(probe.cache.getTranslationHits()).isEqualTo(hits + (sameKey ? 1 : 0));
        if (complete) {
          assertThat(probe.key).isNotNull();
          assertThat(probe.key.equals(key)).isEqualTo(sameKey);
        } else {
          assertThat(probe.key).as("incomplete encoding must bypass lookup").isNull();
        }
      }
      // A repeated alternate query proves retention under its own key, or complete bypass.
      hits = probe.cache.getTranslationHits();
      try (var again = prepare.prepare(second.get(), policy)) {
        assertThat(again.cacheHit()).isEqualTo(complete);
        assertThat(probe.cache.getTranslationHits()).isEqualTo(hits + (complete ? 1 : 0));
      }
    }
  }

  /** Production strategy applications never extract or construct private partial candidates. */
  @Test
  public void productionNeverDiscoversOrPublishesPartialCandidates() {
    var extractions = new AtomicInteger();
    var publications = new ArrayList<Object>();
    var templates = new ArrayList<GremlinTranslationTemplate>();
    try (var discovery = org.mockito.Mockito.mockConstruction(PrivatePrefixDiscovery.class);
        var preparations = org.mockito.Mockito.mockConstruction(PrivateCandidatePreparation.class);
        var extractor = mockStatic(GremlinShapeExtractor.class, call -> {
          if (call.getMethod().getName().equals("extractPartial")) {
            extractions.incrementAndGet();
          }
          return call.callRealMethod();
        });
        var caches = mockStatic(GremlinPlanCache.class, call -> {
          if (call.getMethod().getName().equals("putTranslation")) {
            publications.add(call.getArgument(0));
            templates.add(call.getArgument(1));
          }
          return call.callRealMethod();
        })) {
      for (int invocation = 0; invocation < 2; invocation++) {
        var partial = query(30 + invocation, 40);
        GremlinToMatchStrategy.instance().apply(partial);
        assertThat(TranslatorEquivalenceSupport.countBoundarySteps(partial)).isZero();
        GremlinToMatchStrategy.instance().apply(fullQuery(30 + invocation));
      }
      assertThat(extractions).hasValue(0);
      assertThat(discovery.constructed()).isEmpty();
      assertThat(preparations.constructed()).isEmpty();
      assertThat(publications).isNotEmpty()
          .noneMatch(PrivateCandidatePreparation.CandidateKey.class::isInstance);
      assertThat(templates).isNotEmpty()
          .allMatch(GremlinTranslationTemplate.Translate.class::isInstance);
    }
  }

  private Traversal.Admin<?, ?> fullQuery(int age) {
    return graph.traversal().V().hasLabel("CandidatePerson").has("age", age)
        .order().by("age").out("candidateKnows").limit(2).asAdmin();
  }

  /** Complete step encoding does not erase source-state refusal or its separate retained identity. */
  @Test
  public void sourceStateRefusalIsCompleteRetainedAndIsolatedFromOrdinaryResident() {
    try (var probe = new PublicationProbe()) {
      var prepare = probe.prepare();
      GremlinToMatchStrategy.instance().apply(fullQuery(30));
      var ordinaryKey = GremlinStepWalker.extractShape(fullQuery(30), probe.session).key();
      var ordinary = probe.cache.getTranslationEntry(ordinaryKey, probe.session);
      assertThat(ordinary).isNotNull();
      try (var seed = prepare.prepare(query(30, 40), policy)) {
        assertThat(seed.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
      }
      var seedKey = probe.key;
      Object refusalKey = null;
      for (int invocation = 0; invocation < 2; invocation++) {
        var traversal = graph.traversal().withBulk(false).V().hasLabel("CandidatePerson")
            .has("age", 30).out("candidateKnows").optional(__.has("age", 40)).asAdmin();
        assertThat(partialExtraction(traversal).complete()).isTrue();
        long hits = probe.cache.getTranslationHits();
        try (var refused = prepare.prepare(traversal, policy)) {
          assertThat(refused.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SOURCE_STATE);
          assertThat(refused.extent()).isEqualTo(-1);
          assertThat(refused.plan()).isNull();
          assertThat(refused.cacheHit()).isEqualTo(invocation == 1);
        }
        assertThat(probe.cache.getTranslationHits()).isEqualTo(hits + invocation);
        assertThat(probe.key).isNotEqualTo(seedKey).isNotEqualTo(ordinaryKey);
        if (invocation == 0) {
          refusalKey = probe.key;
        } else {
          assertThat(probe.key).isEqualTo(refusalKey);
        }
        assertThat(probe.cache.getTranslationEntry(ordinaryKey, probe.session)).isSameAs(ordinary);
      }
    }
  }

  /** Equal binding counts cannot equate source-folded and post-hop property contributions. */
  @Test
  public void equalBindingCountsKeepDifferentRolesAndAlternateExtents() {
    try (var probe = new PublicationProbe()) {
      var prepare = probe.prepare();
      Object firstKey = null;
      for (int invocation = 0; invocation < 4; invocation++) {
        boolean source = invocation % 2 == 0;
        int age = invocation < 2 ? 30 : 40;
        var traversal = source ? query(age, 40) : graph.traversal().V()
            .hasLabel("CandidatePerson").out("candidateKnows").has("age", age)
            .optional(__.has("age", 40)).asAdmin();
        int extent = source ? 3 : 4;
        var prefix = partialExtraction(traversal).prefix(extent, true, 0);
        assertThat(prefix.bindings()).containsExactlyEntriesOf(java.util.Map.of(0, age));
        assertThat(prefix.hasContributions()).hasSize(source ? 1 : 2);
        if (!source) {
          var label = prefix.hasContributions().getFirst();
          assertThat(label.slots()).isEmpty();
          assertThat(label.context().folded()).isTrue();
          assertThat(label.context().gateClasses()).containsExactly("CandidatePerson");
        }
        var contribution = prefix.hasContributions().getLast();
        assertThat(contribution.context().destination())
            .isEqualTo(HasBindingContext.Destination.MATCH_VERTEX);
        assertThat(contribution.context().folded()).isEqualTo(source);
        assertThat(contribution.context().gateClasses())
            .containsExactlyElementsOf(source ? List.of("CandidatePerson") : List.of());
        assertThat(contribution.slots()).hasSize(1);
        assertThat(contribution.slots().getFirst().role())
            .isEqualTo(GremlinPredicateAdapter.SlotRole.OPERAND);
        try (var candidate = prepare.prepare(traversal, policy)) {
          assertThat(candidate.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
          assertThat(candidate.extent()).isEqualTo(extent);
          assertThat(candidate.cacheHit()).isEqualTo(invocation >= 2);
          assertThat(candidate.bindings()).containsExactlyEntriesOf(prefix.bindings());
        }
        if (invocation == 0) {
          firstKey = probe.key;
        } else if (!source) {
          assertThat(probe.key).isNotEqualTo(firstKey);
        } else {
          assertThat(probe.key).isEqualTo(firstKey);
        }
      }
    }
  }

  /** A cursor-transparent barrier closes native source folding and changes the retained root cut. */
  @Test
  public void transparentBarrierSeparatesNativeFoldingAndRetainsLiteralExtent() {
    assertThat(GremlinStepWalker.TRANSPARENT_STEPS).containsExactly(
        org.apache.tinkerpop.gremlin.process.traversal.step.map.NoOpBarrierStep.class);
    try (var probe = new PublicationProbe()) {
      var prepare = probe.prepare();
      Object seedKey;
      try (var seed = prepare.prepare(query(30, 40), policy)) {
        assertThat(seed.extent()).isEqualTo(3);
        seedKey = probe.key;
      }
      for (int invocation = 0; invocation < 2; invocation++) {
        var traversal = graph.traversal().V().hasLabel("CandidatePerson").barrier()
            .has("age", 30 + invocation).out("candidateKnows")
            .optional(__.has("age", 40)).asAdmin();
        assertThat(traversal.getSteps()).hasSize(6);
        var rules = new PartialCutRules(traversal.getSteps());
        assertThat(rules.splitsFold(1)).isTrue();
        assertThat(rules.splitsFold(3)).isFalse();
        var prefix = partialExtraction(traversal).prefix(5, true, 0);
        assertThat(prefix.hasContributions()).hasSize(2);
        assertThat(prefix.hasContributions().getFirst().slots()).isEmpty();
        assertThat(prefix.hasContributions().getFirst().context().folded()).isTrue();
        assertThat(prefix.hasContributions().getLast().slots()).hasSize(1);
        assertThat(prefix.hasContributions().getLast().context().folded()).isFalse();
        try (var candidate = prepare.prepare(traversal, policy)) {
          assertThat(candidate.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
          assertThat(candidate.extent()).isEqualTo(5);
          assertThat(candidate.cacheHit()).isEqualTo(invocation == 1);
          assertThat(candidate.bindings())
              .containsExactlyEntriesOf(java.util.Map.of(0, 30 + invocation));
        }
        assertThat(probe.key).isNotEqualTo(seedKey);
        var nativeCopy = traversal.clone();
        com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.optimization.YTDBGraphStepStrategy
            .instance().apply(nativeCopy);
        var source =
            (com.jetbrains.youtrackdb.internal.core.gremlin.traversal.step.sideeffect.YTDBGraphStep<
                ?,
                ?>) nativeCopy.getStartStep();
        assertThat(source.getHasContainers()).hasSize(1);
        assertThat(nativeCopy.getSteps()).hasSize(5);
      }
    }
  }

  private DatabaseSessionEmbedded graphSession() {
    return YTDBStrategyUtil.resolveYtdbSession(graph.traversal().V().asAdmin());
  }

  private GremlinShapeExtractor.Extraction partialExtraction(Traversal.Admin<?, ?> traversal) {
    var inputs = GremlinStepWalker.WalkInputs.capture(traversal);
    return GremlinShapeExtractor.extractPartial(GremlinStepWalker.PRODUCTION_RECOGNISERS,
        GremlinStepWalker.TRANSPARENT_STEPS, traversal, graphSession(), inputs);
  }

  /** Composite equality compares every field, including colliding shapes and unordered cuts. */
  @Test
  public void candidateKeysCompareEveryFieldWithoutRendering() {
    var shape = new GremlinShapeKey(new Object[] {"Aa"});
    var collision = new GremlinShapeKey(new Object[] {"BB"});
    var base = new PrivateCandidatePreparation.CandidateKey("private", policy, false, false, 7,
        shape);
    var equalPolicy = new PrivateCandidatePreparation.Policy(
        new java.util.LinkedHashSet<>(List.of(6, 5, 4, 3, 2, 1)));
    var equal = new PrivateCandidatePreparation.CandidateKey("private", equalPolicy, false, false,
        7, new GremlinShapeKey(new Object[] {"Aa"}));
    assertThat(base).isEqualTo(equal);
    var changed = List.of(
        new PrivateCandidatePreparation.CandidateKey("other", policy, false, false, 7, shape),
        new PrivateCandidatePreparation.CandidateKey("private",
            new PrivateCandidatePreparation.Policy(Set.of(1)), false, false, 7, shape),
        new PrivateCandidatePreparation.CandidateKey("private", policy, true, false, 7, shape),
        new PrivateCandidatePreparation.CandidateKey("private", policy, false, true, 7, shape),
        new PrivateCandidatePreparation.CandidateKey("private", policy, false, false, 8, shape),
        new PrivateCandidatePreparation.CandidateKey("private", policy, false, false, 7,
            collision));
    var entries = new java.util.HashMap<PrivateCandidatePreparation.CandidateKey, Integer>();
    entries.put(base, -1);
    for (int index = 0; index < changed.size(); index++) {
      assertThat(changed.get(index)).isNotEqualTo(base);
      entries.put(changed.get(index), index);
    }
    assertThat(changed.getLast().hashCode()).isEqualTo(base.hashCode());
    assertThat(entries.get(equal)).isEqualTo(-1);
    assertThat(entries).hasSize(changed.size() + 1);
    for (int index = 0; index < changed.size(); index++) {
      assertThat(entries.get(changed.get(index))).isEqualTo(index);
    }
  }

  /** Cold publication and warm lookup must never render shape, policy or composite key text. */
  @Test
  public void warmCandidateLookupNeverRendersShapeOrPolicy() {
    var prepare = preparation(false);
    var unrenderablePolicy = spy(policy);
    org.mockito.Mockito.doThrow(new AssertionError("candidate lookup rendered the policy"))
        .when(unrenderablePolicy).toString();
    var token = new Object() {
      @Override
      public String toString() {
        throw new AssertionError("candidate lookup rendered the structural key");
      }
    };
    var key = new GremlinShapeKey(new Object[] {token});
    try (var extractor = mockStatic(GremlinShapeExtractor.class, invocation -> {
      var result = CALLS_REAL_METHODS.answer(invocation);
      if (invocation.getMethod().getName().equals("extractPartial")) {
        var shape = (GremlinShapeExtractor.Extraction) result;
        return new GremlinShapeExtractor.Extraction(key, shape.bindings(), shape.complete(),
            shape.hasContributions(), shape.nativeOperands(), shape.orderedExpandAbsent(),
            shape.propertyMapBulkingCapacity(), shape.encoder(), shape.rootEnds());
      }
      return result;
    })) {
      for (int call = 0; call < 2; call++) {
        try (var candidate = prepare.prepare(query(30 + call, 40), unrenderablePolicy)) {
          assertThat(candidate.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
          assertThat(candidate.cacheHit()).isEqualTo(call == 1);
          assertThat(candidate.bindings()).containsEntry(0, 30 + call);
        }
      }
    }
  }

  /** Captured flags govern both identity and walking even when every live resolver disagrees. */
  @Test
  public void capturedSettingsRemainAuthoritativeForExtractionAndWalking() {
    var traversal = graph.traversal().V().hasLabel("CandidatePerson")
        .order().by("age").by("age", org.apache.tinkerpop.gremlin.process.traversal.Order.desc)
        .asAdmin();
    var session = graphSession();
    var nulls = com.jetbrains.youtrackdb.internal.core.sql.ResolvedOrderByNullsPlacement.REVERSED;
    var settings = new YTDBStrategyUtil.TranslationSettings(true, nulls, false);
    var environment = new TranslationEnvironment(session, true, Set.of("age"));
    var inputs = GremlinStepWalker.WalkInputs.resolved(settings, environment,
        session.getMetadata().getImmutableSchemaSnapshot(), false, 17001);
    assertThat(inputs.polymorphic()).isFalse();
    assertThat(inputs.includesMissing()).isTrue();
    assertThat(inputs.nulls()).isEqualTo(nulls);
    assertThat(inputs.edgeVerification()).isTrue();
    assertThat(inputs.productiveKeys()).containsExactly("age");
    assertThat(inputs.permitsGrouping()).isFalse();
    assertThat(inputs.commandTimeout()).isEqualTo(17001);
    var expected = GremlinShapeExtractor.extract(GremlinStepWalker.PRODUCTION_RECOGNISERS,
        GremlinStepWalker.TRANSPARENT_STEPS, traversal, session, true, nulls, false, environment);
    try (var util = mockStatic(YTDBStrategyUtil.class, CALLS_REAL_METHODS)) {
      util.when(() -> YTDBStrategyUtil.isPolymorphic(traversal)).thenReturn(true);
      util.when(() -> YTDBStrategyUtil.orderIncludesMissingKey(traversal)).thenReturn(false);
      util.when(() -> YTDBStrategyUtil.orderByNullsPlacements(traversal)).thenReturn(
          com.jetbrains.youtrackdb.internal.core.sql.ResolvedOrderByNullsPlacement.SHIPPED);
      util.clearInvocations();
      var actual = GremlinShapeExtractor.extractPartial(GremlinStepWalker.PRODUCTION_RECOGNISERS,
          GremlinStepWalker.TRANSPARENT_STEPS, traversal, session, inputs);
      assertThat(actual.key()).isEqualTo(expected.key());
      var result = GremlinStepWalker.production().walkObserved(traversal, inputs, null);
      assertThat(result).isNotNull();
      var orderItems = result.inputs().orderBy().getItems();
      assertThat(orderItems).hasSize(2);
      for (int index = 0; index < orderItems.size(); index++) {
        var placement = inputs.nulls().forDirection(index == 0);
        assertThat(orderItems.get(index).getNullOrdering())
            .as("walked null placement for comparator %s comes from captured inputs", index)
            .isEqualTo(placement == com.jetbrains.youtrackdb.api.config.OrderByNullsPlacement.FIRST
                ? com.jetbrains.youtrackdb.internal.core.sql.parser.SQLOrderByItem.NULLS_FIRST
                : com.jetbrains.youtrackdb.internal.core.sql.parser.SQLOrderByItem.NULLS_LAST);
      }
      var filter = result.inputs().aliasFilters().get(result.boundaryAlias()).toString();
      assertThat(filter).as("captured non-polymorphic mode requires the exact class")
          .containsIgnoringCase("@class").contains("CandidatePerson");
      assertThat(filter).as("captured includesMissing mode adds no order-key presence filter")
          .doesNotContainIgnoringCase("DEFINED");
      util.verify(() -> YTDBStrategyUtil.isPolymorphic(traversal), never());
      util.verify(() -> YTDBStrategyUtil.orderIncludesMissingKey(traversal), never());
      util.verify(() -> YTDBStrategyUtil.orderByNullsPlacements(traversal), never());
    }
  }

  /**
   * Private extraction uses captured grouping permission in both disagreement directions.
   * The same eligible map boundary must also retain capacity 2500 when capture permits it.
   */
  @Test
  public void capturedGroupingControlsExtractionDespiteLivePermission() {
    for (boolean livePermitsGrouping : List.of(true, false)) {
      for (boolean capturedPermitsGrouping : List.of(false, true)) {
        var source = livePermitsGrouping ? graph.traversal() : graph.traversal().withBulk(false);
        var traversal = source.V().barrier(2500).valueMap("name").asAdmin();
        assertThat(PropertyMapBulkingAdmission.permitsGrouping(traversal))
            .isEqualTo(livePermitsGrouping);
        assertThat(PropertyMapBulkingAdmission.capacity(traversal))
            .isEqualTo(livePermitsGrouping ? 2500 : 0);
        var inputs = groupingInputs(traversal, capturedPermitsGrouping);
        var extraction = GremlinShapeExtractor.extractPartial(
            GremlinStepWalker.PRODUCTION_RECOGNISERS, GremlinStepWalker.TRANSPARENT_STEPS,
            traversal, graphSession(), inputs);
        assertThat(extraction.complete()).isTrue();
        assertThat(extraction.propertyMapBulkingCapacity())
            .as("extraction capacity with captured=%s, live=%s",
                capturedPermitsGrouping, livePermitsGrouping)
            .isEqualTo(capturedPermitsGrouping ? 2500 : 0);
        assertThat(extraction.key()).isNotNull();
        if (capturedPermitsGrouping) {
          assertThat(extraction.key().toString()).contains("pmb:4:2500");
        } else {
          assertThat(extraction.key().toString()).doesNotContain("pmb");
        }
      }
    }
  }

  /**
   * Walking independently preserves captured grouping, not a live admission reread.
   * Positive captured permission must enable the eligible boundary even when live state refuses.
   */
  @Test
  public void capturedGroupingControlsWalkingDespiteLivePermission() {
    for (boolean livePermitsGrouping : List.of(true, false)) {
      for (boolean capturedPermitsGrouping : List.of(false, true)) {
        var source = livePermitsGrouping ? graph.traversal() : graph.traversal().withBulk(false);
        var traversal = source.V().barrier(2500).valueMap("name").asAdmin();
        assertThat(PropertyMapBulkingAdmission.permitsGrouping(traversal))
            .isEqualTo(livePermitsGrouping);
        assertThat(PropertyMapBulkingAdmission.capacity(traversal))
            .isEqualTo(livePermitsGrouping ? 2500 : 0);
        var inputs = groupingInputs(traversal, capturedPermitsGrouping);
        var result = GremlinStepWalker.production().walkObserved(traversal, inputs, null);
        assertThat(result).isNotNull();
        assertThat(result.shaping().propertyMapBulkingCapacity())
            .as("walker capacity with captured=%s, live=%s",
                capturedPermitsGrouping, livePermitsGrouping)
            .isEqualTo(capturedPermitsGrouping ? 2500 : 0);
      }
    }
  }

  private GremlinStepWalker.WalkInputs groupingInputs(Traversal.Admin<?, ?> traversal,
      boolean permitsGrouping) {
    var captured = GremlinStepWalker.WalkInputs.capture(traversal);
    return new GremlinStepWalker.WalkInputs(captured.polymorphic(), captured.edgeVerification(),
        captured.schema(), captured.productiveKeys(), captured.includesMissing(), captured.nulls(),
        permitsGrouping, captured.commandTimeout());
  }

  /** Incomplete private native identity must not disable a reusable production native decline. */
  @Test
  public void strictPrivateIdentityDoesNotRestrictProductionNativeDeclines() {
    var cache = GremlinPlanCache.instance(graphSession());
    var metrics = GremlinTranslationMetrics.of(graphSession());
    long hits = cache.getTranslationHits();
    long declines = metrics.getDeclines();
    for (int call = 0; call < 2; call++) {
      var traversal = graph.traversal().V().filter(__.path().from("unbound")).asAdmin();
      assertThat(partialExtraction(traversal).complete()).isFalse();
      assertThat(GremlinStepWalker.extractShape(traversal, graphSession()).complete()).isTrue();
      try (var candidate = preparation(false).prepare(traversal.clone(), policy)) {
        assertThat(candidate.cacheHit()).isFalse();
      }
      var steps = List.copyOf(traversal.getSteps());
      GremlinToMatchStrategy.instance().apply(traversal);
      assertThat(traversal.getSteps()).containsExactlyElementsOf(steps);
      assertThat(cache.getTranslationHits()).isEqualTo(hits + call);
      assertThat(metrics.getDeclines()).isEqualTo(declines + call + 1);
    }
  }

  /** Unsafe queries and disabled translation refuse before any recognition or planning. */
  @Test
  public void admissionAndEnablementRefuseBeforeWalking() {
    var prepare = preparation(false);
    try (var candidate = prepare.prepare(graph.traversal().V().drop().asAdmin(), policy)) {
      assertThat(candidate.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SAFETY_VETO);
      assertThat(candidate.plan()).isNull();
    }
    var session = YTDBStrategyUtil.resolveYtdbSession(query(30, 40));
    session.getConfiguration().setValue(
        GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED, false);
    try {
      try (var candidate = prepare.prepare(query(30, 40), policy)) {
        assertThat(candidate.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.DISABLED);
        assertThat(candidate.plan()).isNull();
      }
    } finally {
      session.getConfiguration().setValue(
          GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED, true);
    }
    assertThat(walks.get()).isZero();
    assertThat(builds.get()).isZero();
  }

  /** Native predicate inputs use the encoder, while steps outside the safe list stay incomplete. */
  @Test
  public void nativePredicateClassificationEncodesOperatorInputs() {
    var keys = new java.util.ArrayList<String>();
    for (var predicate : List.of(org.apache.tinkerpop.gremlin.process.traversal.P.eq(30),
        org.apache.tinkerpop.gremlin.process.traversal.P.gt(30))) {
      var traversal = graph.traversal().V().is(predicate).asAdmin();
      var encoder = new GremlinShapeEncoder(null);
      assertThat(QuerySafetyAdmission.prepare(traversal).reason())
          .isEqualTo(QuerySafetyAdmission.Reason.SAFE);
      assertThat(QuerySafetyAdmission.nativeShapeComplete(traversal.getEndStep(), encoder))
          .isTrue();
      keys.add(encoder.key());
      assertThat(QuerySafetyAdmission.nativeShapeComplete(traversal.getStartStep(), encoder))
          .isFalse();
    }
    assertThat(keys.get(0)).isNotEqualTo(keys.get(1));
  }

  /** Capture the actual lookup key, so interleavings cannot accidentally exercise a cold key. */
  private final class PublicationProbe implements AutoCloseable {
    final DatabaseSessionEmbedded session = YTDBStrategyUtil.resolveYtdbSession(query(30, 40));
    final GremlinPlanCache cache = spy(new GremlinPlanCache(32));
    final MockedStatic<GremlinPlanCache> statics =
        mockStatic(GremlinPlanCache.class, CALLS_REAL_METHODS);
    final List<InternalExecutionPlan> originals = new ArrayList<>();
    final List<InternalExecutionPlan> copies = new ArrayList<>();
    Object key;
    Runnable beforeLookup = () -> {
    };
    java.util.function.Consumer<InternalExecutionPlan> onOriginal = plan -> {
    };
    java.util.function.Consumer<InternalExecutionPlan> onCopy = plan -> {
    };
    boolean translationCacheable = true;
    Runnable duringWalk = () -> {
    };
    Runnable duringBuild = () -> {
    };
    boolean cacheable = true;

    PublicationProbe() {
      statics.when(() -> GremlinPlanCache.instance(session)).thenReturn(cache);
      org.mockito.stubbing.Answer<Object> recordLookup = call -> {
        key = call.getArgument(0);
        var callback = beforeLookup;
        beforeLookup = () -> {
        };
        callback.run();
        return call.callRealMethod();
      };
      // Private preparation looks up with the captured generation. The two-argument form is what
      // the fixture itself uses to read a resident back.
      doAnswer(recordLookup).when(cache).getTranslationEntry(any(Object.class), any());
      doAnswer(recordLookup).when(cache).getTranslationEntry(any(Object.class),
          any(DatabaseSessionEmbedded.class), anyLong());
      cache.getTranslationEntry("synchronise-timeout", session);
    }

    PrivateCandidatePreparation prepare() {
      return prepare(GremlinStepWalker.production()::walkObserved);
    }

    PrivateCandidatePreparation prepare(PrivatePrefixDiscovery.Recognition recognition) {
      return new PrivateCandidatePreparation(
          new PrivatePrefixDiscovery((traversal, inputs, obs) -> {
            var callback = duringWalk;
            duringWalk = () -> {
            };
            callback.run();
            var translation = recognition.walk(traversal, inputs, obs);
            if (translation != null && !translationCacheable) {
              translation = spy(translation);
              doReturn(false).when(translation).cacheEligible();
            }
            return translation;
          }, (db, translation, scope) -> {
            duringBuild.run();
            var original = spy(GremlinToMatchStrategy.buildPlanEntry(db, translation, scope).value);
            originals.add(original);
            doReturn(cacheable).when(original).canBeCached();
            doAnswer(call -> {
              var copy = spy((InternalExecutionPlan) call.callRealMethod());
              copies.add(copy);
              onCopy.accept(copy);
              return copy;
            }).when(original).copy(any(CommandContext.class));
            onOriginal.accept(original);
            return GremlinPlanCache.Entry.owned(original, scope.generation);
          }));
    }

    GremlinPlanCache.Entry<GremlinTranslationTemplate> resident() {
      return cache.getTranslationEntry(key, session);
    }

    @Override
    public void close() {
      statics.close();
    }
  }

  /** A clear between lookup and publication forbids retaining a stale partial candidate. */
  @Test
  public void invalidationDuringPartialBuildRejectsPublicationButKeepsPrivateCopy() {
    try (var probe = new PublicationProbe()) {
      long generation = probe.cache.getGeneration();
      probe.duringBuild = probe.cache::invalidate;
      try (var own = probe.prepare().prepare(query(30, 40), policy)) {
        assertThat(own.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
        assertThat(own.cacheHit()).isFalse();
        assertThat(own.plan().getContext().getInputParameters()).containsEntry(0, 30);
        assertThat(probe.cache.getGeneration()).isGreaterThan(generation);
        assertThat(probe.resident()).isNull();
        assertThat(probe.cache.getTranslationHits()).isZero();
        verify(probe.originals.getFirst()).close();
        verify(probe.copies.getFirst()).close();
        verify(own.plan(), never()).close();
      }
      verify(probe.copies.getLast()).close();
    }
  }

  /** Timeout flips preserve the captured plan setting and separate cache identities. */
  @Test
  public void timeoutSnapshotKeysSurviveAnUnobservedRoundTrip() {
    try (var probe = new PublicationProbe()) {
      var config = probe.session.getConfiguration();
      long old = config.getValueAsLong(GlobalConfiguration.COMMAND_TIMEOUT);
      try {
        config.setValue(GlobalConfiguration.COMMAND_TIMEOUT, 17001L);
        probe.cache.getTranslationEntry("synchronise", probe.session);
        probe.duringBuild = () -> config.setValue(GlobalConfiguration.COMMAND_TIMEOUT, 29001L);
        try (var own = probe.prepare().prepare(query(30, 40), policy)) {
          assertThat(((PrivateCandidatePreparation.CandidateKey) probe.key).timeout())
              .isEqualTo(17001L);
          assertThat(probe.cache.containsTranslation(probe.key)).isTrue();
          assertThat(own.plan().prettyPrint(0, 2).toString()).contains("17001ms");
          verify(probe.originals.getLast()).close();
          verify(probe.copies.getFirst()).close();
          verify(own.plan(), never()).close();
        }
        verify(probe.copies.getLast()).close();
        // Capture T2, then restore T1 before lookup. The lazy timeout stamp stays at T1.
        probe.beforeLookup = () -> config.setValue(GlobalConfiguration.COMMAND_TIMEOUT, 17001L);
        probe.duringBuild = () -> {
        };
        try (var fresh = probe.prepare().prepare(query(40, 30), policy)) {
          assertThat(((PrivateCandidatePreparation.CandidateKey) probe.key).timeout())
              .isEqualTo(29001L);
          assertThat(fresh.cacheHit()).isFalse();
          assertThat(fresh.plan().prettyPrint(0, 2).toString()).contains("29001ms");
          verify(probe.originals.getLast()).close();
          verify(probe.copies.get(probe.copies.size() - 2)).close();
        }
        verify(probe.copies.getLast()).close();
      } finally {
        config.setValue(GlobalConfiguration.COMMAND_TIMEOUT, old);
      }
    }
  }

  /** A newer translated resident must not even be copied under the older snapshot. */
  @Test
  public void invalidationBeforeLookupRejectsNewerResident() {
    try (var probe = new PublicationProbe()) {
      try (var seed = probe.prepare().prepare(query(30, 40), policy)) {
        assertThat(seed.cacheHit()).isFalse();
      }
      var candidate = (GremlinTranslationTemplate.Candidate) probe.resident().value;
      var template = candidate.translation().planTemplate();
      probe.beforeLookup = () -> {
        probe.cache.invalidate();
        probe.cache.putTranslationInternal(probe.key, candidate,
            probe.session, probe.cache.getGeneration());
      };
      try (var own = probe.prepare().prepare(query(30, 40), policy)) {
        assertThat(own.cacheHit()).isFalse();
        assertThat(own.extent()).isEqualTo(3);
        assertThat(own.bindings()).containsEntry(0, 30);
        verify(template, never()).copy(any(CommandContext.class));
      }
    }
  }

  /** Translation eligibility and copied-template eligibility independently forbid publication. */
  @Test
  public void partialTranslationAndTemplateCacheabilityGates() {
    for (boolean translationGate : List.of(true, false)) {
      try (var probe = new PublicationProbe()) {
        probe.translationCacheable = !translationGate;
        if (!translationGate) {
          probe.onCopy = copy -> doReturn(false).when(copy).canBeCached();
        }
        try (var own = probe.prepare().prepare(query(30, 40), policy)) {
          assertThat(own.extent()).isEqualTo(3);
          assertThat(probe.resident()).isNull();
          verify(probe.originals.getLast()).close();
        }
        verify(probe.copies.getLast()).close();
        verify(probe.cache, never()).putTranslationInternal(any(Object.class), any(), any(),
            org.mockito.ArgumentMatchers.anyLong(), any());
      }
    }
  }

  /** Partial, private-full and complete-refusal losers keep their own outcome without retry. */
  @Test
  public void coldLosersKeepOwnCompleteOutcomeAndNeverRepairWinner() {
    for (int kind = 0; kind < 3; kind++) {
      try (var probe = new PublicationProbe()) {
        var winnerPlan = org.mockito.Mockito.mock(InternalExecutionPlan.class);
        var winnerTranslation =
            org.mockito.Mockito.mock(GremlinTranslationTemplate.Translate.class);
        doReturn(winnerPlan).when(winnerTranslation).planTemplate();
        doReturn(2).when(winnerTranslation).bindingCount();
        var winner = new GremlinTranslationTemplate.Candidate(1,
            PrivatePrefixDiscovery.Reason.SELECTED, winnerTranslation);
        var envelope = new java.util.concurrent.atomic.AtomicReference<
            GremlinPlanCache.Entry<GremlinTranslationTemplate>>();
        probe.duringWalk = () -> {
          probe.cache.putTranslationInternal(probe.key, winner, probe.session,
              probe.cache.getGeneration());
          envelope.set(probe.resident());
        };
        var traversal = kind == 1
            ? graph.traversal().V().hasLabel("CandidatePerson").out("candidateKnows").asAdmin()
            : query(30, 40);
        var admission = kind == 2 ? new PrivateCandidatePreparation.Policy(Set.of()) : policy;
        try (var own = probe.prepare().prepare(traversal, admission)) {
          assertThat(own.reason()).isEqualTo(kind == 0 ? PrivatePrefixDiscovery.Reason.SELECTED
              : kind == 1 ? PrivatePrefixDiscovery.Reason.FULL_SUPPORTED
                  : PrivatePrefixDiscovery.Reason.FOLD_CUT);
          assertThat(own.cacheHit()).isFalse();
          assertThat(probe.resident()).isSameAs(envelope.get());
          assertThat(probe.resident().value).isSameAs(winner);
          assertThat(winner.translation().bindingCount()).isEqualTo(2);
          verify(winnerPlan, never()).close();
          if (kind != 2) {
            assertThat(own.extent()).isEqualTo(3);
            assertThat(own.bindings()).isEqualTo(kind == 0 ? java.util.Map.of(0, 30)
                : java.util.Map.of());
            assertThat(own.shaping()).isEqualTo(
                com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.ResultShaping.NONE);
            assertThat(own.plan()).isNotSameAs(probe.originals.getFirst())
                .isNotSameAs(probe.copies.getFirst());
            verify(probe.originals.getFirst()).close();
            verify(probe.copies.getFirst()).close();
            verify(own.plan(), never()).close();
            assertPlanNames(own.plan(), "second");
          } else {
            assertThat(own.extent()).isEqualTo(-1);
            assertThat(own.bindings()).isEmpty();
            assertThat(own.shaping()).isNull();
            assertThat(own.plan()).isNull();
          }
        }
        // One production competitor publication and exactly one own private publication, with
        // no second repair.
        verify(probe.cache, times(1)).putTranslationInternal(any(Object.class), any(), any(),
            org.mockito.ArgumentMatchers.anyLong());
        verify(probe.cache, times(1)).putTranslationInternal(any(Object.class), any(), any(),
            org.mockito.ArgumentMatchers.anyLong(), any());
        assertThat(probe.cache.getTranslationHits()).isEqualTo(3);
      }
    }
  }

  /** A competing valid repair or equal-content newer envelope survives a delayed prepare repair. */
  @Test
  public void rejectedResidentCannotReplaceEqualNewerCandidateEnvelope() {
    for (boolean equalWinner : List.of(false, true)) {
      try (var probe = new PublicationProbe()) {
        var prepare = probe.prepare();
        try (var seed = prepare.prepare(query(30, 40), policy)) {
          assertThat(seed.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
        }
        var valid = (GremlinTranslationTemplate.Candidate) probe.resident().value;
        var malformed = new GremlinTranslationTemplate.Candidate(99, valid.reason(),
            valid.translation());
        probe.cache.putTranslationInternal(probe.key, malformed, probe.session,
            probe.cache.getGeneration(), probe.resident());
        var rejected = probe.resident();
        var winner = new java.util.concurrent.atomic.AtomicReference<
            GremlinPlanCache.Entry<GremlinTranslationTemplate>>();
        probe.duringWalk = () -> {
          probe.cache.putTranslationInternal(probe.key,
              new GremlinTranslationTemplate.Candidate(equalWinner ? 99 : valid.extent(),
                  valid.reason(), valid.translation()),
              probe.session, probe.cache.getGeneration(), rejected);
          winner.set(probe.resident());
          assertThat(winner.get()).isNotSameAs(rejected);
          if (equalWinner) {
            // Entries compare by identity; the envelope is equal in content only.
            assertThat(winner.get().value).isEqualTo(rejected.value);
            assertThat(winner.get().generation).isEqualTo(rejected.generation);
          }
        };
        long hits = probe.cache.getTranslationHits();
        int closes = org.mockito.Mockito.mockingDetails(valid.translation().planTemplate())
            .getInvocations().stream().filter(i -> i.getMethod().getName().equals("close"))
            .toList().size();
        try (var own = prepare.prepare(query(40, 30), policy)) {
          assertThat(own.cacheHit()).isFalse();
          assertThat(own.bindings()).containsEntry(0, 40);
          assertThat(own.extent()).isEqualTo(3);
          assertThat(probe.cache.getTranslationHits()).isEqualTo(hits + 2);
          assertThat(probe.resident()).isSameAs(winner.get());
          verify(valid.translation().planTemplate(), times(closes)).close();
          verify(probe.originals.getLast()).close();
          verify(probe.copies.get(probe.copies.size() - 2)).close();
          verify(own.plan(), never()).close();
        }
        verify(probe.copies.getLast()).close();
        // Seed, explicit rejection, competing repair and the losing repair. No second repair.
        verify(probe.cache, times(4)).putTranslationInternal(any(Object.class), any(), any(),
            org.mockito.ArgumentMatchers.anyLong(), any());
      }
    }
  }

  /** A warm copy invalidated while copying is closed before cold preparation takes over. */
  @Test
  public void invalidatedWarmCopyClosesWithoutClosingSharedTemplateAgain() {
    try (var probe = new PublicationProbe()) {
      var prepare = probe.prepare();
      try (var seed = prepare.prepare(query(30, 40), policy)) {
        assertThat(seed.cacheHit()).isFalse();
      }
      var candidate = (GremlinTranslationTemplate.Candidate) probe.resident().value;
      var template = candidate.translation().planTemplate();
      var rejectedCopy = new java.util.concurrent.atomic.AtomicReference<InternalExecutionPlan>();
      doAnswer(call -> {
        var copy = spy((InternalExecutionPlan) call.callRealMethod());
        rejectedCopy.set(copy);
        probe.cache.invalidate();
        return copy;
      }).when(template).copy(any(CommandContext.class));
      long hits = probe.cache.getTranslationHits();
      try (var own = prepare.prepare(query(40, 30), policy)) {
        assertThat(own.cacheHit()).isFalse();
        assertThat(own.bindings()).containsEntry(0, 40);
        assertThat(probe.cache.getTranslationHits()).isEqualTo(hits + 1);
        verify(rejectedCopy.get()).close();
        verify(template).close();
        assertThat(probe.resident()).isNull();
      }
    }
  }

  /** Schema-local preparations neither look up nor publish, even with an existing valid entry. */
  @Test
  public void schemaTransactionBypassesReuseAndPublication() {
    try (var probe = new PublicationProbe()) {
      var prepare = probe.prepare();
      try (var seed = prepare.prepare(query(30, 40), policy)) {
        assertThat(seed.cacheHit()).isFalse();
      }
      var resident = probe.resident();
      long hits = probe.cache.getTranslationHits();
      long misses = probe.cache.getTranslationMisses();
      assertThat(graph.tx().isOpen()).isTrue();
      probe.session.ensureTxSchemaState();
      probe.session.getMetadata().getSchema().getClass("CandidatePerson").createIndex(
          "localCandidateAge",
          com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass.INDEX_TYPE.NOTUNIQUE,
          "age");
      var overlay = probe.session.getMetadata().getImmutableSchemaSnapshot();
      assertThat(probe.session.getTxSchemaState().getIndexOverlay()
          .getTxCreatedNames()).contains("localCandidateAge");
      try {
        try (var own = prepare.prepare(query(40, 30), policy)) {
          assertThat(own.cacheHit()).isFalse();
          assertThat(own.plan()).isNotNull();
          verify(probe.originals.getLast()).close();
          verify(own.plan(), never()).close();
        }
        verify(probe.copies.getLast()).close();
        assertThat(probe.cache.getTranslationHits()).isEqualTo(hits);
        assertThat(probe.cache.getTranslationMisses()).isEqualTo(misses);
        verify(probe.cache, times(1)).putTranslationInternal(any(Object.class), any(), any(),
            org.mockito.ArgumentMatchers.anyLong(), any());
      } finally {
        graph.tx().rollback();
      }
      var freshSession = YTDBStrategyUtil.resolveYtdbSession(query(30, 40));
      assertThat(probe.cache.getTranslationEntry(probe.key, freshSession)).isSameAs(resident);
    }
  }

  /** A non-cacheable partial plan stays private, closes its original and returns a usable copy. */
  @Test
  public void nonCacheablePartialPlanNeverPublishes() {
    try (var probe = new PublicationProbe()) {
      probe.cacheable = false;
      for (int invocation = 0; invocation < 2; invocation++) {
        try (var own = probe.prepare().prepare(query(30, 40), policy)) {
          assertThat(own.cacheHit()).isFalse();
          assertThat(own.plan().getContext().getInputParameters()).containsEntry(0, 30);
          assertThat(probe.resident()).isNull();
          verify(probe.originals.getLast()).close();
          verify(own.plan(), never()).close();
        }
        verify(probe.copies.getLast()).close();
      }
      verify(probe.cache, never()).putTranslationInternal(any(Object.class), any(), any(),
          org.mockito.ArgumentMatchers.anyLong(), any());
    }
  }

  /** Closed, unbound templates survive replacement without affecting independently usable copies. */
  @Test
  public void publishedTemplateAndReturnedCopiesHaveIndependentOwnership() {
    try (var probe = new PublicationProbe()) {
      var prepare = probe.prepare();
      try (var cold = prepare.prepare(query(30, 40), policy)) {
        var resident = probe.resident();
        var candidate = (GremlinTranslationTemplate.Candidate) resident.value;
        var template = candidate.translation().planTemplate();
        assertThat(template).isNotSameAs(cold.plan()).isNotSameAs(probe.originals.getFirst());
        assertThat(template.getContext().getInputParameters()).isNullOrEmpty();
        verify(template).close();
        verify(probe.originals.getFirst()).close();
        var warmCopies = new ArrayList<InternalExecutionPlan>();
        doAnswer(call -> {
          var copy = spy((InternalExecutionPlan) call.callRealMethod());
          warmCopies.add(copy);
          return copy;
        }).when(template).copy(any(CommandContext.class));
        long hits = probe.cache.getTranslationHits();
        try (var warm = prepare.prepare(query(30, 30), policy)) {
          assertThat(warm.cacheHit()).isTrue();
          assertThat(probe.cache.getTranslationHits()).isEqualTo(hits + 1);
          assertThat(warm.plan()).isNotSameAs(template).isNotSameAs(cold.plan());
          probe.cache.putTranslationInternal(probe.key,
              new GremlinTranslationTemplate.Candidate(-1,
                  PrivatePrefixDiscovery.Reason.COMPLETE_NATIVE, null),
              probe.session, probe.cache.getGeneration(), resident);
          probe.cache.invalidate();
          // Shared templates are closed before publication, not by eviction or replacement.
          verify(template).close();
          assertThat(cold.plan().getContext().getInputParameters()).containsEntry(0, 30);
          assertThat(warm.plan().getContext().getInputParameters()).containsEntry(0, 30);
          verify(cold.plan(), never()).close();
          verify(warmCopies.getFirst(), never()).close();
          assertPlanNames(warm.plan(), "second");
        }
        verify(warmCopies.getFirst()).close();
        assertPlanNames(cold.plan(), "second");
        verify(cold.plan(), never()).close();
      }
      verify(probe.copies.getLast()).close();
    }
  }

  /** Copy failures propagate, while the original private plan is still closed by its owner. */
  @Test
  public void returnedCopyFailureStillClosesOriginal() {
    try (var probe = new PublicationProbe()) {
      var prepare = new PrivateCandidatePreparation(new PrivatePrefixDiscovery(
          GremlinStepWalker.production()::walkObserved, (db, translation, scope) -> {
            var original = spy(GremlinToMatchStrategy.buildPlanEntry(db, translation, scope).value);
            probe.originals.add(original);
            doReturn(false).when(original).canBeCached();
            doAnswer(call -> {
              throw new IllegalStateException("copy failure");
            })
                .when(original).copy(any(CommandContext.class));
            return GremlinPlanCache.Entry.owned(original, scope.generation);
          }));
      assertThatThrownBy(() -> prepare.prepare(query(30, 40), policy))
          .isInstanceOf(IllegalStateException.class).hasMessage("copy failure");
      verify(probe.originals.getFirst()).close();
      assertThat(probe.resident()).isNull();
    }
  }

  /** Fully consume and close execution streams, checking literal element properties. */
  private void assertPlanNames(InternalExecutionPlan plan, String... expected) {
    var context = plan.getContext();
    var names = new ArrayList<String>();
    var stream = plan.start();
    try {
      while (stream.hasNext(context)) {
        var row = stream.next(context);
        var element = row.getProperty("$g2m_anon_0");
        var id = ((com.jetbrains.youtrackdb.internal.core.db.record.record.Identifiable) element)
            .getIdentity();
        names.add(context.getDatabaseSession().loadEntity(id).getProperty("name"));
      }
    } finally {
      stream.close(context);
    }
    assertThat(names).containsExactlyInAnyOrder(expected);
  }

  /** Each cacheable-path failure propagates and closes the original without corrupting residency. */
  @Test
  public void cacheablePreparationFailuresPreserveOwnership() {
    for (String stage : List.of("template copy", "template close", "publication",
        "returned copy")) {
      try (var probe = new PublicationProbe()) {
        var failure = new IllegalStateException(stage);
        probe.onOriginal = original -> {
          if (stage.equals("template copy")) {
            org.mockito.Mockito.doThrow(failure).when(original).copy(any(CommandContext.class));
          } else if (stage.equals("returned copy")) {
            doAnswer(call -> {
              var template = spy((InternalExecutionPlan) call.callRealMethod());
              probe.copies.add(template);
              org.mockito.Mockito.doThrow(failure).when(original).copy(any(CommandContext.class));
              return template;
            }).when(original).copy(any(CommandContext.class));
          }
        };
        probe.onCopy = copy -> {
          if (stage.equals("template close")) {
            org.mockito.Mockito.doThrow(failure).when(copy).close();
          }
        };
        if (stage.equals("publication")) {
          org.mockito.Mockito.doThrow(failure).when(probe.cache).putTranslationInternal(
              any(Object.class), any(), any(), org.mockito.ArgumentMatchers.anyLong(), any());
        }
        assertThatThrownBy(() -> probe.prepare().prepare(query(30, 40), policy))
            .isSameAs(failure);
        verify(probe.originals.getFirst()).close();
        assertThat(probe.resident()).isNull();
        if (!probe.copies.isEmpty()) {
          verify(probe.copies.getFirst()).close();
          if (stage.equals("publication")) {
            verify(probe.copies.getLast()).close();
          }
        }
      }
    }
  }

  /** Cold and warm selected copies stay owned until release, including a failing discard. */
  @Test
  public void releaseFailureClosesSelectedInvocationBeforeRestoringMarker() {
    for (boolean warm : List.of(false, true)) {
      for (int depth = 0; depth <= 1; depth++) {
        try (var probe = new PublicationProbe()) {
          var preparation = probe.prepare();
          if (warm) {
            try (var seed = preparation.prepare(query(30, 40), policy)) {
              assertThat(seed.plan()).isNotNull();
            }
          }
          var db = spy(probe.session);
          var metadata = spy(probe.session.getMetadata());
          doReturn(metadata).when(db).getMetadata();
          probe.statics.when(() -> GremlinPlanCache.instance(db)).thenReturn(probe.cache);
          var release = new AssertionError("pin release");
          var cleanup = new IllegalStateException("invocation discard");
          var selected = new java.util.concurrent.atomic.AtomicReference<InternalExecutionPlan>();
          java.util.function.Consumer<InternalExecutionPlan> observe = copy -> {
            selected.set(copy);
            doAnswer(call -> {
              assertThat(
                  com.jetbrains.youtrackdb.internal.core.metadata.PrivatePreparationSchemaScope
                      .isActive(db))
                  .isTrue();
              throw cleanup;
            }).when(copy).close();
          };
          if (warm) {
            var template = ((GremlinTranslationTemplate.Candidate) probe.resident().value)
                .translation().planTemplate();
            doAnswer(call -> {
              var copy = spy((InternalExecutionPlan) call.callRealMethod());
              observe.accept(copy);
              return copy;
            }).when(template).copy(any(CommandContext.class));
          } else {
            probe.onCopy = copy -> {
              if (probe.copies.size() == 2) {
                observe.accept(copy);
              }
            };
          }
          if (depth == 1) {
            metadata.makeThreadLocalSchemaSnapshot();
          }
          var outer = metadata.getImmutableSchemaSnapshot();
          doAnswer(call -> {
            call.callRealMethod();
            throw release;
          }).when(metadata).clearThreadLocalSchemaSnapshot();
          try (var strategy = mockStatic(GremlinToMatchStrategy.class, CALLS_REAL_METHODS)) {
            strategy.when(() -> GremlinToMatchStrategy.resolveSessionIfEnabled(any()))
                .thenReturn(db);
            assertThatThrownBy(() -> preparation.prepare(query(40, 30), policy))
                .isSameAs(release).hasSuppressedException(cleanup);
            verify(selected.get()).close();
            assertThat(metadata.getThreadLocalSchemaSnapshotPinCount()).isEqualTo(depth);
            if (depth == 1) {
              assertThat(metadata.getImmutableSchemaSnapshot()).isSameAs(outer);
            }
            assertThat(com.jetbrains.youtrackdb.internal.core.metadata.PrivatePreparationSchemaScope
                .isActive(db)).isFalse();
          } finally {
            org.mockito.Mockito.doCallRealMethod().when(metadata).clearThreadLocalSchemaSnapshot();
            if (depth == 1) {
              metadata.clearThreadLocalSchemaSnapshot();
            }
          }
        }
      }
    }
  }

  /** A primary Error survives original cleanup failure and publishes no partially built result. */
  @Test
  public void copyErrorPreservesOriginalCloseFailureAsSuppressed() {
    try (var probe = new PublicationProbe()) {
      var primary = new AssertionError("copy error");
      var cleanup = new IllegalStateException("original close");
      probe.onOriginal = original -> {
        org.mockito.Mockito.doThrow(primary).when(original).copy(any(CommandContext.class));
        org.mockito.Mockito.doThrow(cleanup).when(original).close();
      };
      assertThatThrownBy(() -> probe.prepare().prepare(query(30, 40), policy))
          .isSameAs(primary).hasSuppressedException(cleanup);
      verify(probe.originals.getFirst()).close();
      assertThat(probe.resident()).isNull();
    }
  }

  /** Original cleanup failure discards the initialized invocation and preserves a rejected resident. */
  @Test
  public void originalCloseFailureDiscardsInvocationWithoutReplacingExistingResident() {
    try (var probe = new PublicationProbe()) {
      var preparation = probe.prepare();
      try (var seed = preparation.prepare(query(30, 40), policy)) {
        assertThat(seed.plan()).isNotNull();
      }
      var entry = probe.resident();
      var valid = (GremlinTranslationTemplate.Candidate) entry.value;
      probe.cache.putTranslationInternal(probe.key,
          new GremlinTranslationTemplate.Candidate(99, valid.reason(), valid.translation()),
          probe.session, probe.cache.getGeneration(), entry);
      var rejected = probe.resident();
      var failure = new IllegalStateException("original cleanup");
      probe.onOriginal = original -> org.mockito.Mockito.doThrow(failure).when(original).close();
      assertThatThrownBy(() -> preparation.prepare(query(40, 30), policy)).isSameAs(failure);
      assertThat(probe.resident()).isSameAs(rejected);
      for (var copy : probe.copies) {
        verify(copy).close();
      }
      verify(probe.originals.getLast()).close();
    }
  }

  /** Failed final copies never replace a rejected resident and close all completed plans. */
  @Test
  public void finalCopyFailurePreservesRejectedResident() {
    assertFailurePreservesRejectedResident(false);
  }

  /** Publication exceptions discard the initialized invocation and leave the old envelope intact. */
  @Test
  public void publicationFailurePreservesRejectedResident() {
    assertFailurePreservesRejectedResident(true);
  }

  private void assertFailurePreservesRejectedResident(boolean publication) {
    try (var probe = new PublicationProbe()) {
      var preparation = probe.prepare();
      try (var seed = preparation.prepare(query(30, 40), policy)) {
        assertThat(seed.plan()).isNotNull();
      }
      var entry = probe.resident();
      var valid = (GremlinTranslationTemplate.Candidate) entry.value;
      probe.cache.putTranslationInternal(probe.key,
          new GremlinTranslationTemplate.Candidate(99, valid.reason(), valid.translation()),
          probe.session, probe.cache.getGeneration(), entry);
      var rejected = probe.resident();
      var failure = new IllegalStateException("rejected resident failure");
      int beforeCopies = probe.copies.size();
      if (publication) {
        org.mockito.Mockito.doThrow(failure).when(probe.cache).putTranslationInternal(
            any(Object.class), any(), any(), org.mockito.ArgumentMatchers.anyLong(), any());
      } else {
        probe.onCopy = copy -> {
          if (probe.copies.size() == beforeCopies + 1) {
            org.mockito.Mockito.doThrow(failure).when(probe.originals.getLast())
                .copy(any(CommandContext.class));
          }
        };
      }
      assertThatThrownBy(() -> preparation.prepare(query(40, 30), policy)).isSameAs(failure);
      assertThat(probe.resident()).isSameAs(rejected);
      assertThat(probe.copies).hasSize(beforeCopies + (publication ? 2 : 1));
      for (var copy : probe.copies) {
        verify(copy).close();
      }
      for (var original : probe.originals) {
        verify(original).close();
      }
    }
  }

  /** A full-only miss never observes completions or leaves a negative for an enabled call. */
  @Test
  public void partialOffColdMissKeepsCapturedModeAndDoesNotPublish() {
    try (var probe = new PublicationProbe()) {
      var config = probe.session.getConfiguration();
      var flag = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_PARTIAL_ENABLED;
      boolean previous = config.getValueAsBoolean(flag);
      var observed = new ArrayList<Boolean>();
      var prepare = probe.prepare((root, inputs, observer) -> {
        observed.add(observer != null);
        return GremlinStepWalker.production().walkObserved(root, inputs, observer);
      });
      try {
        config.setValue(flag, false);
        probe.beforeLookup = () -> config.setValue(flag, true);
        long misses = probe.cache.getTranslationMisses();
        try (var off = prepare.prepare(query(30, 40), policy)) {
          assertThat(off.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.PARTIAL_DISABLED);
          assertThat(off.cacheHit()).isFalse();
          assertThat(off.plan()).isNull();
        }
        assertThat(observed).containsExactly(false);
        assertThat(probe.originals).isEmpty();
        assertThat(probe.copies).isEmpty();
        assertThat(probe.cache.getTranslationMisses()).isEqualTo(misses + 1);
        assertThat(probe.resident()).isNull();

        try (var on = prepare.prepare(query(40, 30), policy)) {
          assertThat(on.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
          assertThat(on.cacheHit()).isFalse();
          assertThat(on.bindings()).containsExactlyEntriesOf(Map.of(0, 40));
        }
        assertThat(observed).containsExactly(false, true, false);
        assertThat(probe.originals).hasSize(1);
      } finally {
        config.setValue(flag, previous);
      }
    }
  }

  /** A disabled hit retains the same resident and skips invocation binding and copying. */
  @Test
  public void partialTogglePreservesWarmResidentAndRestoresFreshBindings() {
    var extractions = new AtomicInteger();
    try (var probe = new PublicationProbe();
        var extractor = mockStatic(GremlinShapeExtractor.class, call -> {
          if (call.getMethod().getName().equals("extractPartial")) {
            extractions.incrementAndGet();
          }
          return call.callRealMethod();
        })) {
      var config = probe.session.getConfiguration();
      var flag = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_PARTIAL_ENABLED;
      boolean previous = config.getValueAsBoolean(flag);
      try {
        config.setValue(flag, true);
        var prepare = probe.prepare();
        try (var seed = prepare.prepare(query(30, 40), policy)) {
          assertThat(seed.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.SELECTED);
          var resident = probe.resident();
          var key = probe.key;
          var candidate = (GremlinTranslationTemplate.Candidate) resident.value;
          var template = candidate.translation().planTemplate();
          probe.duringWalk = () -> {
            throw new AssertionError("Warm preparation must not walk");
          };
          probe.duringBuild = () -> {
            throw new AssertionError("Warm preparation must not build");
          };
          long hits = probe.cache.getTranslationHits();
          extractions.set(0);
          config.setValue(flag, false);
          try (var off = prepare.prepare(query(40, 30), policy)) {
            assertThat(off.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.PARTIAL_DISABLED);
            assertThat(off.cacheHit()).isTrue();
            assertThat(off.bindings()).isEmpty();
            assertThat(off.plan()).isNull();
          }
          assertThat(extractions).hasValue(1);
          assertThat(probe.cache.getTranslationHits()).isEqualTo(hits + 1);
          assertThat(probe.key).isEqualTo(key);
          verify(template, never()).copy(any(CommandContext.class));
          verify(template, never()).start();
          assertThat(probe.resident()).isSameAs(resident);
          assertThat(seed.plan().getContext().getInputParameters()).containsEntry(0, 30);

          config.setValue(flag, true);
          try (var on = prepare.prepare(query(40, 30), policy)) {
            assertThat(on.cacheHit()).isTrue();
            assertThat(on.bindings()).containsExactlyEntriesOf(Map.of(0, 40));
            assertThat(on.plan()).isNotSameAs(seed.plan());
          }
          assertThat(extractions).hasValue(2);
          assertThat(probe.resident()).isSameAs(resident);
          verify(template).copy(any(CommandContext.class));
        }
      } finally {
        config.setValue(flag, previous);
      }
    }
  }

  /** Full planning and previously proved native reuse are independent of the partial switch. */
  @Test
  public void partialOffKeepsColdAndWarmFullPlansAndPlanlessHits() {
    try (var probe = new PublicationProbe()) {
      var config = probe.session.getConfiguration();
      var flag = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_PARTIAL_ENABLED;
      boolean previous = config.getValueAsBoolean(flag);
      var observed = new ArrayList<Boolean>();
      var prepare = probe.prepare((root, inputs, observer) -> {
        observed.add(observer != null);
        return GremlinStepWalker.production().walkObserved(root, inputs, observer);
      });
      var noCuts = new PrivateCandidatePreparation.Policy(Set.of());
      try {
        config.setValue(flag, true);
        try (var nativeSeed = prepare.prepare(query(30, 40), noCuts)) {
          assertThat(nativeSeed.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.FOLD_CUT);
          assertThat(nativeSeed.cacheHit()).isFalse();
        }
        var nativeResident = probe.resident();
        config.setValue(flag, false);
        try (var nativeHit = prepare.prepare(query(40, 30), noCuts)) {
          assertThat(nativeHit.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.FOLD_CUT);
          assertThat(nativeHit.cacheHit()).isTrue();
          assertThat(nativeHit.plan()).isNull();
        }
        assertThat(probe.resident()).isSameAs(nativeResident);
        for (int age : List.of(30, 40)) {
          try (var full = prepare.prepare(fullQuery(age), policy)) {
            assertThat(full.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.FULL_SUPPORTED);
            assertThat(full.cacheHit()).isEqualTo(age == 40);
            assertThat(full.plan().getContext().getInputParameters()).containsEntry(0, age);
          }
        }
        assertThat(observed).containsExactly(true, false);
        assertThat(probe.originals).hasSize(1);
      } finally {
        config.setValue(flag, previous);
      }
    }
  }

  /** An applicable declaration refuses without extraction or fallback, even on a full shape. */
  @Test
  public void disabledLazyDeclarationBypassesCacheAndGlobalDisableTakesPrecedence() {
    try (var probe = new PublicationProbe()) {
      var config = probe.session.getConfiguration();
      var partial = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_PARTIAL_ENABLED;
      var global = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED;
      boolean previousPartial = config.getValueAsBoolean(partial);
      boolean previousGlobal = config.getValueAsBoolean(global);
      var root = declaredCountRoot();
      var declaration = declaration(root, partialExtraction(root).key().toString(), 2);
      var prepare = probe.prepare();
      try (var extractor = mockStatic(GremlinShapeExtractor.class, call -> {
        throw new AssertionError("Disabled declaration must not extract");
      })) {
        config.setValue(global, true);
        config.setValue(partial, true);
        Supplier<PrivateCandidatePreparation.Prepared> delayed =
            () -> prepare.prepare(root, policy, declaration);
        org.mockito.Mockito.clearInvocations(probe.cache);
        config.setValue(partial, false);
        try (var off = delayed.get()) {
          assertThat(off.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.PARTIAL_DISABLED);
          assertThat(off.cacheHit()).isFalse();
          assertThat(off.plan()).isNull();
        }
        config.setValue(global, false);
        try (var disabled = delayed.get()) {
          assertThat(disabled.reason()).isEqualTo(PrivatePrefixDiscovery.Reason.DISABLED);
        }
        org.mockito.Mockito.verifyNoInteractions(probe.cache);
        assertThat(probe.originals).isEmpty();
        assertThat(probe.copies).isEmpty();
      } finally {
        config.setValue(partial, previousPartial);
        config.setValue(global, previousGlobal);
      }
    }
  }

  /** Captured productive keys cannot change when their source collection changes later. */
  @Test
  public void walkInputsCopyMutableSettings() {
    var keys = new java.util.HashSet<>(Set.of("name"));
    var inputs = new GremlinStepWalker.WalkInputs(true, false, null, keys, true, null, true, 0);
    keys.add("age");
    assertThat(inputs.productiveKeys()).containsExactly("name");
  }
}
