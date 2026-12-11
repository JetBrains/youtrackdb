package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import static org.assertj.core.api.Assertions.assertThat;

import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.AliasPropertyPresence;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.OrderedExpandSliceListShapingOp;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.ResultShaping;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.TailListShapingOp;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.MatchPlanInputs;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.PatternNode;
import com.jetbrains.youtrackdb.internal.core.sql.parser.ParseException;
import com.jetbrains.youtrackdb.internal.core.sql.parser.Pattern;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLMatchStatement;
import com.jetbrains.youtrackdb.internal.core.sql.parser.YouTrackDBSql;
import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.Map;
import org.apache.tinkerpop.gremlin.process.traversal.P;
import org.apache.tinkerpop.gremlin.process.traversal.step.util.HasContainer;
import org.apache.tinkerpop.gremlin.structure.Direction;
import org.apache.tinkerpop.gremlin.structure.T;
import org.junit.Test;

/**
 * Low-level fingerprint regression tests for planner-visible distinctions that are easier to pin on
 * raw {@link MatchPlanInputs} than through a full Gremlin traversal. Covers fields that Gremlin
 * currently leaves at defaults but the planner still reads — so a future front-end setting them
 * cannot collide with today's empty/default shapes.
 */
public class GremlinPlanFingerprintTest {

  /** Identical executable presence checks with different origins cannot share a plan template. */
  @Test
  public void promotedPresence_copiesKeepDistinctFingerprint() {
    var where =
        new com.jetbrains.youtrackdb.internal.core.sql.executor.match.builder.MatchWhereBuilder();
    var ordinary = where.wrap(where.and(where.isDefined("other"), where.isDefined("k")));
    var promoted = ordinary.copy();
    var plainInputs = MatchPlanInputs.builder(patternWithAlias("a"))
        .aliasFilters(java.util.Map.of("a", ordinary)).build();
    var markedInputs = MatchPlanInputs.builder(patternWithAlias("a"))
        .aliasFilters(java.util.Map.of("a", promoted))
        .promotedPresenceKeys(java.util.Map.of("a", java.util.Set.of("k"))).build();
    var fingerprint = GremlinPlanFingerprint.fingerprint(markedInputs, ResultShaping.NONE);
    assertThat(fingerprint).isNotEqualTo(
        GremlinPlanFingerprint.fingerprint(plainInputs, ResultShaping.NONE));
    assertThat(GremlinPlanFingerprint.fingerprint(MatchPlanInputs.builder(patternWithAlias("a"))
        .aliasFilters(java.util.Map.of("a", promoted.copy()))
        .promotedPresenceKeys(markedInputs.promotedPresenceKeys()).build(), ResultShaping.NONE))
        .isEqualTo(fingerprint);
  }

  /** Map and key iteration order cannot split the single promotion-origin fingerprint token. */
  @Test
  public void promotedPresence_usesOneDeterministicToken() {
    var left = new java.util.LinkedHashMap<String, java.util.Set<String>>();
    left.put("b", new java.util.LinkedHashSet<>(List.of("x", "k")));
    left.put("a", java.util.Set.of("q"));
    var right = new java.util.LinkedHashMap<String, java.util.Set<String>>();
    right.put("a", java.util.Set.of("q"));
    right.put("b", new java.util.LinkedHashSet<>(List.of("k", "x")));
    var inputs = MatchPlanInputs.builder(new Pattern()).promotedPresenceKeys(left).build();
    left.clear();
    var fingerprint = GremlinPlanFingerprint.fingerprint(inputs, ResultShaping.NONE);
    assertThat(fingerprint.split("\\|promotedPresence=", -1)).hasSize(2);
    assertThat(fingerprint).isEqualTo(GremlinPlanFingerprint.fingerprint(
        MatchPlanInputs.builder(new Pattern()).promotedPresenceKeys(right).build(),
        ResultShaping.NONE));
  }

  /** Alias and hierarchy iteration order cannot split equivalent comparison contracts. */
  @Test
  public void comparisonClasses_useDeterministicAliasAndClassOrder() {
    var first = new java.util.LinkedHashMap<String, List<String>>();
    first.put("b", List.of("Child", "Parent"));
    first.put("a", List.of("Other"));
    var second = new java.util.LinkedHashMap<String, List<String>>();
    second.put("a", List.of("Other"));
    second.put("b", List.of("Parent", "Child"));
    var left = MatchPlanInputs.builder(new Pattern()).orderCollationClasses(first).build();
    var right = MatchPlanInputs.builder(new Pattern()).orderCollationClasses(second).build();
    assertThat(GremlinPlanFingerprint.fingerprint(left, ResultShaping.NONE))
        .isEqualTo(GremlinPlanFingerprint.fingerprint(right, ResultShaping.NONE));
  }

  /**
   * Nested projections are carried in {@link MatchPlanInputs#returnNestedProjections()} and affect
   * the planner's output shaping. Two MATCH inputs that differ only in the nested projection must
   * not share a Gremlin plan-cache fingerprint.
   */
  @Test
  public void nestedProjections_distinguishFingerprint() {
    var withName = parse("MATCH {class: V, as: a} RETURN a:{name}");
    var withSurname = parse("MATCH {class: V, as: a} RETURN a:{surname}");

    var fpName = fingerprintForProjection(withName);
    var fpSurname = fingerprintForProjection(withSurname);

    assertThat(fpName).isNotEqualTo(fpSurname);
  }

  /**
   * A plain return and a nested-projection return must not collide even when the return item itself
   * is the same identifier.
   */
  @Test
  public void plainReturn_and_nestedProjection_distinguishFingerprint() {
    var plain = parse("MATCH {class: V, as: a} RETURN a");
    var nested = parse("MATCH {class: V, as: a} RETURN a:{name}");

    var fpPlain = fingerprintForProjection(plain);
    var fpNested = fingerprintForProjection(nested);

    assertThat(fpPlain).isNotEqualTo(fpNested);
  }

  /**
   * {@code PatternNode.optional} changes whether a missing hop drops the row. Required vs optional
   * on the same alias topology must not share a fingerprint.
   */
  @Test
  public void optionalNode_distinguishesFingerprint() {
    var required = patternWithOptional("friend", false);
    var optional = patternWithOptional("friend", true);

    assertThat(GremlinPlanFingerprint.fingerprint(required, ResultShaping.NONE))
        .isNotEqualTo(GremlinPlanFingerprint.fingerprint(optional, ResultShaping.NONE));
  }

  /**
   * Positive {@code matchExpressions} are planner inputs even when the pattern graph is empty.
   * Two different expression lists must not collide.
   */
  @Test
  public void matchExpressions_distinguishFingerprint() {
    var knows = parse("MATCH {class: V, as: a}.out('knows'){as: b} RETURN a");
    var likes = parse("MATCH {class: V, as: a}.out('likes'){as: b} RETURN a");

    var fpKnows =
        MatchPlanInputs.builder(new Pattern())
            .matchExpressions(knows.getMatchExpressions())
            .returnItems(knows.getReturnItems())
            .returnAliases(knows.getReturnAliases())
            .returnNestedProjections(knows.getReturnNestedProjections())
            .build();
    var fpLikes =
        MatchPlanInputs.builder(new Pattern())
            .matchExpressions(likes.getMatchExpressions())
            .returnItems(likes.getReturnItems())
            .returnAliases(likes.getReturnAliases())
            .returnNestedProjections(likes.getReturnNestedProjections())
            .build();

    assertThat(GremlinPlanFingerprint.fingerprint(fpKnows, ResultShaping.NONE))
        .isNotEqualTo(GremlinPlanFingerprint.fingerprint(fpLikes, ResultShaping.NONE));
  }

  /** A positive detached check and a negative check of the same chain need different cache keys. */
  @Test
  public void existsAndNotSameChain_haveDifferentFingerprint() {
    var expression = parse("MATCH {class: V, as: a}, NOT {as: a}.out('link'){as: b} RETURN a")
        .getNotMatchExpressions();
    var positive = MatchPlanInputs.builder(patternWithAlias("a"))
        .existsMatchExpressions(expression).build();
    var negative = MatchPlanInputs.builder(patternWithAlias("a"))
        .notMatchExpressions(expression).build();
    assertDistinct("exists versus NOT", positive, negative);
  }

  /** Both input-rewrite paths retain the detached check instead of dropping the filter. */
  @Test
  public void countAndUnionRewrites_preserveExistsInput() {
    var statement = parse("MATCH {class: V, as: a}, NOT {as: a}.out('link'){as: b} RETURN a");
    var inputs = MatchPlanInputs.builder(patternWithAlias("a"))
        .existsMatchExpressions(statement.getNotMatchExpressions())
        .returnItems(statement.getReturnItems())
        .returnAliases(statement.getReturnAliases())
        .returnNestedProjections(statement.getReturnNestedProjections())
        .build();

    var tree = new com.jetbrains.youtrackdb.internal.core.sql.executor.match.MatchBooleanCheck.Or(
        List.of(
            new com.jetbrains.youtrackdb.internal.core.sql.executor.match.MatchBooleanCheck.Probe(
                statement.getNotMatchExpressions().getFirst())));
    inputs = inputs.toBuilder().booleanCheck(tree).build();
    assertThat(PostConcatSupport.rewriteToCountStar(inputs).booleanCheck()).isSameAs(tree);
    assertThat(UnionStepRecogniser.rewriteReturnAlias(inputs, "a", "b").booleanCheck())
        .isSameAs(tree);
    assertThat(PostConcatSupport.rewriteToCountStar(inputs).existsMatchExpressions())
        .hasSize(1);
    assertThat(UnionStepRecogniser.rewriteReturnAlias(inputs, "a", "b")
        .existsMatchExpressions()).hasSize(1);
  }

  /** Boolean topology, leaf roles, slot identity and aliases cannot collide in the plan cache. */
  @Test
  public void booleanTreeFingerprintEncodesTopologyAndSlots() {
    var statement = parse("MATCH {class: V, as: a, where:(name = ?)}, "
        + "NOT {as:a}.out('link'){as:b, where:(tag = ?)} RETURN a");
    var filter =
        new com.jetbrains.youtrackdb.internal.core.sql.executor.match.MatchBooleanCheck.Filter(
            "a", statement.getMatchExpressions().getFirst().getOrigin().getFilter());
    var probe =
        new com.jetbrains.youtrackdb.internal.core.sql.executor.match.MatchBooleanCheck.Probe(
            statement.getNotMatchExpressions().getFirst());
    var seen = new java.util.HashSet<String>();
    var variants = List.of(
        new com.jetbrains.youtrackdb.internal.core.sql.executor.match.MatchBooleanCheck.Or(
            List.of(filter, probe)),
        new com.jetbrains.youtrackdb.internal.core.sql.executor.match.MatchBooleanCheck.And(
            List.of(filter, probe)),
        new com.jetbrains.youtrackdb.internal.core.sql.executor.match.MatchBooleanCheck.Or(
            List.of(probe, filter)),
        new com.jetbrains.youtrackdb.internal.core.sql.executor.match.MatchBooleanCheck.Not(probe),
        filter, probe,
        new com.jetbrains.youtrackdb.internal.core.sql.executor.match.MatchBooleanCheck.Filter(
            "a]P:", filter.condition()));
    for (var tree : variants) {
      var inputs = MatchPlanInputs.builder(patternWithAlias("a")).booleanCheck(tree).build();
      assertThat(seen.add(GremlinPlanFingerprint.fingerprint(inputs, ResultShaping.NONE))).isTrue();
    }
    var fingerprint =
        GremlinPlanFingerprint.fingerprint(MatchPlanInputs.builder(patternWithAlias("a"))
            .booleanCheck(variants.getFirst()).build(), ResultShaping.NONE);
    assertThat(fingerprint).contains("$g2m_slot_0$", "$g2m_slot_1$");
    var swapped = parse("MATCH {as:a}.out('link'){as:b, where:(tag = ?)}, "
        + "{class: V, as: x, where:(name = ?)} RETURN a");
    var swappedFilter =
        new com.jetbrains.youtrackdb.internal.core.sql.executor.match.MatchBooleanCheck.Filter(
            "a", swapped.getMatchExpressions().get(1).getOrigin().getFilter());
    assertThat(GremlinPlanFingerprint.fingerprint(MatchPlanInputs.builder(patternWithAlias("a"))
        .booleanCheck(swappedFilter).build(), ResultShaping.NONE))
        .isNotEqualTo(
            GremlinPlanFingerprint.fingerprint(MatchPlanInputs.builder(patternWithAlias("a"))
                .booleanCheck(filter).build(), ResultShaping.NONE));
  }

  /** Direct-count alias, key and productive rules are structural even on identical raw inputs. */
  @Test
  public void propertyCountingContractDistinguishesFingerprint() {
    var inputs = MatchPlanInputs.builder(patternWithAlias("a")).returnPaths(true).build();
    var plain = ResultShaping.NONE.withAccumulateMap(true);
    var seen = new java.util.HashSet<String>();
    var plainFingerprint = GremlinPlanFingerprint.fingerprint(inputs, plain);
    assertThat(plainFingerprint).doesNotContain(";PC:");
    seen.add(plainFingerprint);
    for (var counting : List.of(
        new com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.PropertyGroupCount(
            "a", "p", false),
        new com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.PropertyGroupCount(
            "a", "p", true),
        new com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.PropertyGroupCount(
            "b", "p", false),
        new com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.PropertyGroupCount(
            "a", "p]1:q", false))) {
      assertThat(seen.add(GremlinPlanFingerprint.fingerprint(inputs,
          plain.withPropertyGroupCount(counting)))).isTrue();
    }
  }

  /** Explicit null placement in ORDER BY distinguishes the built-plan cache fingerprint. */
  @Test
  public void orderByNullPlacement_distinguishesFingerprint() {
    var nullsFirst =
        parse("MATCH {class: V, as: a} RETURN a ORDER BY a.name ASC NULLS FIRST");
    var nullsLast =
        parse("MATCH {class: V, as: a} RETURN a ORDER BY a.name ASC NULLS LAST");

    assertThat(fingerprintFromStatementClauses(nullsFirst))
        .isNotEqualTo(fingerprintFromStatementClauses(nullsLast));
  }

  /** UNWIND expands collections; present vs absent must not share a fingerprint. */
  @Test
  public void unwind_distinguishesFingerprint() {
    var withUnwind = parse("MATCH {class: V, as: a} RETURN a.name AS x UNWIND x");
    var withoutUnwind = parse("MATCH {class: V, as: a} RETURN a.name AS x");

    assertThat(fingerprintFromStatementClauses(withUnwind))
        .isNotEqualTo(fingerprintFromStatementClauses(withoutUnwind));
  }

  /**
   * Return-mode flags select different planner projection paths. {@code RETURN a} and {@code
   * RETURN $paths} must not share a fingerprint.
   */
  @Test
  public void returnPathsMode_distinguishesFingerprint() {
    var items = parse("MATCH {class: V, as: a} RETURN a");
    var paths = parse("MATCH {class: V, as: a} RETURN $paths");

    assertThat(fingerprintFromStatementClauses(items))
        .isNotEqualTo(fingerprintFromStatementClauses(paths));
  }

  /** {@code RETURN $elements} vs plain item return must not collide. */
  @Test
  public void returnElementsMode_distinguishesFingerprint() {
    var items = parse("MATCH {class: V, as: a} RETURN a");
    var elements = parse("MATCH {class: V, as: a} RETURN $elements");

    assertThat(fingerprintFromStatementClauses(items))
        .isNotEqualTo(fingerprintFromStatementClauses(elements));
  }

  /**
   * Each return-mode flag is independent: flipping only {@code returnPatterns} must change the
   * fingerprint even when return-item lists stay empty/default.
   */
  @Test
  public void returnPatternsFlag_alone_distinguishesFingerprint() {
    var base =
        MatchPlanInputs.builder(new Pattern()).returnPatterns(false).build();
    var patterns =
        MatchPlanInputs.builder(new Pattern()).returnPatterns(true).build();

    assertThat(GremlinPlanFingerprint.fingerprint(base, ResultShaping.NONE))
        .isNotEqualTo(GremlinPlanFingerprint.fingerprint(patterns, ResultShaping.NONE));
  }

  /** Same for {@code returnPathElements}. */
  @Test
  public void returnPathElementsFlag_alone_distinguishesFingerprint() {
    var base =
        MatchPlanInputs.builder(new Pattern()).returnPathElements(false).build();
    var pathElements =
        MatchPlanInputs.builder(new Pattern()).returnPathElements(true).build();

    assertThat(GremlinPlanFingerprint.fingerprint(base, ResultShaping.NONE))
        .isNotEqualTo(GremlinPlanFingerprint.fingerprint(pathElements, ResultShaping.NONE));
  }

  /**
   * Sweep: each planner-visible {@link MatchPlanInputs} distinction that the fingerprint claims to
   * cover must actually change the key when flipped in isolation. Catches a future edit that drops a
   * section while leaving the Javadoc claiming full coverage.
   */
  @Test
  public void everyCoveredField_inIsolation_changesFingerprint() {
    assertDistinct(
        "optional node",
        patternWithOptional("n", false),
        patternWithOptional("n", true));

    var knows = parse("MATCH {class: V, as: a}.out('knows'){as: b} RETURN a");
    var likes = parse("MATCH {class: V, as: a}.out('likes'){as: b} RETURN a");
    assertDistinct(
        "matchExpressions",
        MatchPlanInputs.builder(new Pattern())
            .matchExpressions(knows.getMatchExpressions())
            .returnItems(knows.getReturnItems())
            .returnAliases(knows.getReturnAliases())
            .returnNestedProjections(knows.getReturnNestedProjections())
            .build(),
        MatchPlanInputs.builder(new Pattern())
            .matchExpressions(likes.getMatchExpressions())
            .returnItems(likes.getReturnItems())
            .returnAliases(likes.getReturnAliases())
            .returnNestedProjections(likes.getReturnNestedProjections())
            .build());

    var withNot =
        parse("MATCH {class: V, as: a}, NOT {as: a}.out('knows'){as: b} RETURN a");
    var withoutNot = parse("MATCH {class: V, as: a} RETURN a");
    assertDistinct(
        "notMatchExpressions",
        fingerprintInputsFromClauses(withNot),
        fingerprintInputsFromClauses(withoutNot));

    assertDistinct(
        "unwind",
        fingerprintInputsFromClauses(
            parse("MATCH {class: V, as: a} RETURN a.name AS x UNWIND x")),
        fingerprintInputsFromClauses(
            parse("MATCH {class: V, as: a} RETURN a.name AS x")));

    assertDistinct(
        "returnDistinct",
        MatchPlanInputs.builder(new Pattern()).returnDistinct(false).build(),
        MatchPlanInputs.builder(new Pattern()).returnDistinct(true).build());

    assertDistinct(
        "returnElements",
        MatchPlanInputs.builder(new Pattern()).returnElements(false).build(),
        MatchPlanInputs.builder(new Pattern()).returnElements(true).build());
    assertDistinct(
        "returnPaths",
        MatchPlanInputs.builder(new Pattern()).returnPaths(false).build(),
        MatchPlanInputs.builder(new Pattern()).returnPaths(true).build());
    assertDistinct(
        "returnPatterns",
        MatchPlanInputs.builder(new Pattern()).returnPatterns(false).build(),
        MatchPlanInputs.builder(new Pattern()).returnPatterns(true).build());
    assertDistinct(
        "returnPathElements",
        MatchPlanInputs.builder(new Pattern()).returnPathElements(false).build(),
        MatchPlanInputs.builder(new Pattern()).returnPathElements(true).build());

    var plain = parse("MATCH {class: V, as: a} RETURN a");
    var nested = parse("MATCH {class: V, as: a} RETURN a:{name}");
    assertDistinct(
        "returnNestedProjections",
        fingerprintInputsFromProjection(plain),
        fingerprintInputsFromProjection(nested));

    var limit2 = parse("MATCH {class: V, as: a} RETURN a LIMIT 2");
    var limit5 = parse("MATCH {class: V, as: a} RETURN a LIMIT 5");
    assertDistinct(
        "limit",
        fingerprintInputsFromClauses(limit2),
        fingerprintInputsFromClauses(limit5));

    var skip1 = parse("MATCH {class: V, as: a} RETURN a SKIP 1");
    var skip2 = parse("MATCH {class: V, as: a} RETURN a SKIP 2");
    assertDistinct(
        "skip",
        fingerprintInputsFromClauses(skip1),
        fingerprintInputsFromClauses(skip2));

    var personClass =
        MatchPlanInputs.builder(patternWithAlias("a"))
            .aliasClasses(java.util.Map.of("a", "Person"))
            .build();
    var companyClass =
        MatchPlanInputs.builder(patternWithAlias("a"))
            .aliasClasses(java.util.Map.of("a", "Company"))
            .build();
    assertDistinct("aliasClasses", personClass, companyClass);
  }

  /** An empty input keeps develop's descriptor-free encoding, including the EXISTS marker. */
  @Test
  public void noRuntimeStart_keepsLegacyFingerprintBytes() {
    assertThat(GremlinPlanFingerprint.fingerprint(
        MatchPlanInputs.builder(new Pattern()).build(), ResultShaping.NONE))
        .isEqualTo("P:;E:;F:|promotedPresence=;M:;N:;X:;R:;G:;O:;U:;L:;S:;D:false;RM:0000"
            + ";BS:00000000;PK:;AP:;MO:;RI:;EK:;RD:;OS:;LS:");
  }

  /**
   * A populated input without a runtime start has develop's pinned descriptor-free cache key.
   * Alias classes and the return item populate planner-visible sections of the key.
   */
  @Test
  public void populatedInputWithoutRuntimeStart_keepsLegacyFingerprintBytes() {
    var statement = parse("MATCH {class: V, as: a} RETURN a");
    var inputs = MatchPlanInputs.builder(patternWithAlias("a"))
        .aliasClasses(Map.of("a", "Person"))
        .returnItems(statement.getReturnItems())
        .returnAliases(statement.getReturnAliases())
        .returnNestedProjections(statement.getReturnNestedProjections())
        .build();

    assertThat(GremlinPlanFingerprint.fingerprint(inputs, ResultShaping.NONE))
        .isEqualTo("P:1:a6:Person0;E:;F:|promotedPresence=;M:;N:;X:;R:1:a--;G:;O:;U:;L:;S:;D:false"
            + ";RM:0000;BS:00000000;PK:;AP:;MO:;RI:;EK:;RD:;OS:;LS:");
  }

  @Test
  public void ordinaryAndRuntimeStartKeysMatchTrackStartBytes() {
    var sql = parse("MATCH {class: V, as:a, where:(score > ?)}.out('Edge'){as:b}, "
        + "NOT {as:a}.in('Other'){as:c, where:(kind = ?)} RETURN b SKIP ?");
    var positive = sql.getMatchExpressions().getFirst();
    var pattern = new Pattern();
    pattern.addExpression(positive);
    var input = MatchPlanInputs.builder(pattern).aliasClasses(Map.of("a", "V"))
        .aliasFilters(Map.of("a", positive.getOrigin().getFilter()))
        .matchExpressions(sql.getMatchExpressions())
        .notMatchExpressions(sql.getNotMatchExpressions())
        .returnItems(sql.getReturnItems()).returnAliases(sql.getReturnAliases())
        .returnNestedProjections(sql.getReturnNestedProjections()).skip(sql.getSkip()).build();
    var withLimit = parse("MATCH {as:a} RETURN a LIMIT 7").getLimit();
    assertThat(GremlinPlanFingerprint.fingerprint(input.toBuilder().limit(withLimit).build(),
        ResultShaping.NONE)).contains(";L:8: LIMIT 7;");
    // Full ordinary key sampled from the fingerprint renderer at 3925cf0d21.
    var expected = "P:1:a1:V01:b0:0;E:1:a1:b19:.out(\"Edge\"){as: b};F:1:a12:score > null"
        + "|promotedPresence=;M:59:{class: V, as: a, where: (score > null)}.out(\"Edge\"){as: b}"
        + ";N:58:{as: a}.in(\"Other\"){as: c, where: (kind = \"$g2m_slot_1$\")};X:;R:1:b--"
        + ";G:;O:;U:;L:;S:10: SKIP null;D:false;RM:0000;BS:00000000;PK:;AP:;MO:;RI:;EK:;RD:;OS:;LS:";
    assertThat(GremlinPlanFingerprint.fingerprint(input, ResultShaping.NONE)).isEqualTo(expected);
    var runtimeStart = input.toBuilder()
        .runtimeRidStarts(Map.of("a", new RuntimeRidStart("a", "V", 3))).build();
    assertThat(GremlinPlanFingerprint.fingerprint(runtimeStart, ResultShaping.NONE))
        .isEqualTo(expected + ";RS:1:a1:V1:3");
  }

  /** The descriptor adds a collision-safe section and does not encode a bound RID value. */
  @Test
  public void runtimeStart_distinguishesPresenceSlotClassAndAlias() {
    var pattern = new Pattern();
    var base = MatchPlanInputs.builder(pattern).build();
    var first = withStart(pattern, "a", "V", 0);
    assertDistinct("descriptor presence", base, first);
    assertDistinct("descriptor slot", first, withStart(pattern, "a", "V", 1));
    assertDistinct("descriptor class", first, withStart(pattern, "a", "E", 0));
    assertDistinct("descriptor alias", first, withStart(pattern, "b", "V", 0));
    assertThat(GremlinPlanFingerprint.fingerprint(first, ResultShaping.NONE))
        .endsWith(";RS:1:a1:V1:0");
  }

  /** Length prefixes prevent a delimiter embedded in a descriptor field forging another key. */
  @Test
  public void runtimeStart_embeddedDelimitersDoNotCollide() {
    var pattern = new Pattern();
    assertDistinct("descriptor token boundaries",
        withStart(pattern, "a1:V", "x", 0),
        withStart(pattern, "a", "1:V1:x", 0));
  }

  /** OC and RS remain independent, ordered, length-prefixed and enumeration invariant. */
  @Test
  public void comparisonClassesAndRuntimeStartsRetainIndependentFingerprintSections() {
    var starts = new java.util.LinkedHashMap<String, RuntimeRidStart>();
    starts.put("z;RS:", new RuntimeRidStart("z;RS:", "V:;", 7));
    starts.put("a", new RuntimeRidStart("a", "Person", 3));
    var classes = new java.util.LinkedHashMap<String, List<String>>();
    classes.put("z;OC:", List.of("B;", "A:"));
    classes.put("a", List.of("Person"));
    var input = MatchPlanInputs.builder(new Pattern()).runtimeRidStarts(starts)
        .orderCollationClasses(classes).build();
    var key = GremlinPlanFingerprint.fingerprint(input, ResultShaping.NONE);
    assertThat(key.indexOf(";OC:")).isLessThan(key.indexOf(";RS:"));
    assertThat(key).contains(";OC:", ";RS:");
    var reverseStarts = new java.util.LinkedHashMap<String, RuntimeRidStart>();
    reverseStarts.put("a", starts.get("a"));
    reverseStarts.put("z;RS:", starts.get("z;RS:"));
    assertThat(GremlinPlanFingerprint.fingerprint(input.toBuilder()
        .runtimeRidStarts(reverseStarts)
        .orderCollationClasses(Map.of("a", List.of("Person"), "z;OC:", List.of("A:", "B;")))
        .build(), ResultShaping.NONE)).isEqualTo(key);
    for (var start : List.of(new RuntimeRidStart("b", "Person", 3),
        new RuntimeRidStart("a", "Other", 3), new RuntimeRidStart("a", "Person", 4))) {
      var changed = new java.util.LinkedHashMap<>(starts);
      changed.remove("a");
      changed.put(start.alias(), start);
      assertDistinct("runtime descriptor with OC", input,
          input.toBuilder().runtimeRidStarts(changed).build());
    }
    var changedClasses = new java.util.LinkedHashMap<>(classes);
    changedClasses.put("a", List.of("Other"));
    assertDistinct("comparison classes with RS", input,
        input.toBuilder().orderCollationClasses(changedClasses).build());
    assertDistinct("OC section presence", input,
        input.toBuilder().orderCollationClasses(Map.of()).build());
    assertDistinct("RS section presence", input,
        input.toBuilder().runtimeRidStarts(Map.of()).build());
  }

  @Test
  public void listLengthAndScalarBindingHaveDistinctFingerprints() {
    var scalar = withStart(new Pattern(), "a", "V", 0);
    var one = scalar.toBuilder().runtimeRidStarts(Map.of("a",
        RuntimeRidStart.forList("a", "V", 0, 1))).build();
    var two = scalar.toBuilder().runtimeRidStarts(Map.of("a",
        RuntimeRidStart.forList("a", "V", 0, 2))).build();
    assertDistinct("binding form", scalar, one);
    assertDistinct("list length", one, two);
  }

  private static MatchPlanInputs withStart(Pattern pattern, String alias, String cls, int slot) {
    return MatchPlanInputs.builder(pattern)
        .runtimeRidStarts(Map.of(alias, new RuntimeRidStart(alias, cls, slot)))
        .build();
  }

  private static void assertDistinct(String field, MatchPlanInputs left, MatchPlanInputs right) {
    assertThat(GremlinPlanFingerprint.fingerprint(left, ResultShaping.NONE))
        .as("fingerprints must differ when only %s changes", field)
        .isNotEqualTo(GremlinPlanFingerprint.fingerprint(right, ResultShaping.NONE));
  }

  private static Pattern patternWithAlias(String alias) {
    var pattern = new Pattern();
    var node = new PatternNode();
    node.alias = alias;
    pattern.aliasToNode.put(alias, node);
    return pattern;
  }

  /**
   * PF10: the fingerprint buffer must be pre-sized for the widest key the translator builds.
   *
   * <p>This test MEASURES that key rather than assuming it. The shape is a six-column
   * {@code select().by()}: a three-alias pattern, six RETURN columns, six presence entries and
   * six emit columns. The assertions state that the key passes the old pre-size and fits the
   * new one, so a later key section that pushes it past the buffer fails here instead of
   * silently reintroducing the array copies.
   */
  @Test
  public void sixColumnSelectFingerprintFitsThePreSizedBuffer() {
    var statement = parse(
        "MATCH {class: Person, as: p}.out('KNOWS'){as: f}"
            + ".in('HAS_CREATOR'){class: Message, as: m}"
            + " RETURN f.id as personId, f.firstName as firstName,"
            + " f.lastName as lastName, m.id as messageId,"
            + " m.content as messageContent, m.creationDate as messageCreationDate");
    var presences = List.of(
        new AliasPropertyPresence("$g2m_pe_$g2m_v1", "id", "personId"),
        new AliasPropertyPresence("$g2m_pe_$g2m_v1", "firstName", "firstName"),
        new AliasPropertyPresence("$g2m_pe_$g2m_v1", "lastName", "lastName"),
        new AliasPropertyPresence("$g2m_pe_$g2m_v2", "id", "messageId"),
        new AliasPropertyPresence("$g2m_pe_$g2m_v2", "content", "messageContent"),
        new AliasPropertyPresence("$g2m_pe_$g2m_v2", "creationDate", "messageCreationDate"));
    var shaping = ResultShaping.NONE
        .withDropOnAbsent(true)
        .withAliasPropertyPresences(presences)
        .withMapEmitColumnOrder(List.of(
            "personId", "firstName", "lastName",
            "messageId", "messageContent", "messageCreationDate"));

    var key = GremlinPlanFingerprint.fingerprint(
        fingerprintInputsFromProjection(statement), shaping);

    assertThat(key.length())
        .as("the six-column select key runs past the old 256-character pre-size")
        .isGreaterThan(256);
    assertThat(key.length())
        .as("and it must fit the pre-size, or every build pays array copies again")
        .isLessThanOrEqualTo(GremlinPlanFingerprint.INITIAL_KEY_CAPACITY);
  }

  /**
   * {@code ;AP:} encodes each alias-property presence. Two selects that differ only in the
   * presence property key (same entity column and map key) must not share a fingerprint.
   */
  @Test
  public void aliasPropertyPresence_distinguishesFingerprint() {
    var inputs = MatchPlanInputs.builder(new Pattern()).build();
    var byName = ResultShaping.NONE.withAliasPropertyPresences(List.of(
        new AliasPropertyPresence("$g2m_pe_$g2m_v0", "name", "v")));
    var byAge = ResultShaping.NONE.withAliasPropertyPresences(List.of(
        new AliasPropertyPresence("$g2m_pe_$g2m_v0", "age", "v")));

    assertThat(GremlinPlanFingerprint.fingerprint(inputs, byName))
        .as(";AP: must encode the presence property key")
        .isNotEqualTo(GremlinPlanFingerprint.fingerprint(inputs, byAge));
  }

  /** Filtering and productive presences have different projection behavior. */
  @Test
  public void aliasPropertyPresenceDropMode_distinguishesFingerprint() {
    var inputs = MatchPlanInputs.builder(new Pattern()).build();
    var filtering = ResultShaping.NONE.withAliasPropertyPresences(List.of(
        new AliasPropertyPresence("$g2m_pe_$g2m_v0", "name", "v", true)));
    var productive = ResultShaping.NONE.withAliasPropertyPresences(List.of(
        new AliasPropertyPresence("$g2m_pe_$g2m_v0", "name", "v", false)));

    assertThat(GremlinPlanFingerprint.fingerprint(inputs, filtering))
        .as(";AP: must encode whether absence drops the row")
        .isNotEqualTo(GremlinPlanFingerprint.fingerprint(inputs, productive));
  }

  /**
   * {@code ;MO:} encodes map emit column order. Swapping emit column order with identical
   * presence entries must change the fingerprint.
   */
  @Test
  public void mapEmitColumnOrder_distinguishesFingerprint() {
    var inputs = MatchPlanInputs.builder(new Pattern()).build();
    var nameFirst = ResultShaping.NONE.withMapEmitColumnOrder(List.of("name", "age"));
    var ageFirst = ResultShaping.NONE.withMapEmitColumnOrder(List.of("age", "name"));

    assertThat(GremlinPlanFingerprint.fingerprint(inputs, nameFirst))
        .as(";MO: must encode emit column order")
        .isNotEqualTo(GremlinPlanFingerprint.fingerprint(inputs, ageFirst));
  }

  /**
   * {@code ;EK:} encodes edge map keys. A multi-label select that wraps one label as an edge must
   * not share a plan-cache fingerprint with a vertex-only map of the same labels.
   */
  @Test
  public void edgeMapKeys_distinguishesFingerprint() {
    var inputs = MatchPlanInputs.builder(new Pattern()).build();
    var withEdge = ResultShaping.NONE
        .withMapEmitColumnOrder(List.of("e", "v"))
        .withEdgeMapKeys(List.of("e"));
    var vertexOnly = ResultShaping.NONE.withMapEmitColumnOrder(List.of("e", "v"));

    assertThat(GremlinPlanFingerprint.fingerprint(inputs, withEdge))
        .as(";EK: must encode edgeMapKeys")
        .isNotEqualTo(GremlinPlanFingerprint.fingerprint(inputs, vertexOnly));
  }

  /**
   * {@code ;RD:} encodes a prior-label row-dedup alias. Two shapings that differ only in that alias
   * must not share a plan-cache fingerprint.
   */
  @Test
  public void rowDedupAlias_distinguishesFingerprint() {
    var inputs = MatchPlanInputs.builder(new Pattern()).build();
    var byA = ResultShaping.NONE.withRowDedupAlias("$g2m_a");
    var byB = ResultShaping.NONE.withRowDedupAlias("$g2m_b");

    assertThat(GremlinPlanFingerprint.fingerprint(inputs, byA))
        .as(";RD: must encode rowDedupAlias")
        .isNotEqualTo(GremlinPlanFingerprint.fingerprint(inputs, byB));
    assertThat(GremlinPlanFingerprint.fingerprint(inputs, byA))
        .as("null rowDedupAlias must differ from a set alias")
        .isNotEqualTo(GremlinPlanFingerprint.fingerprint(inputs, ResultShaping.NONE));
  }

  /**
   * {@code ;LS:} encodes TailListShapingOp's limit. {@code tail(2)} and {@code tail(5)} share a
   * class name, so omitting the limit would let them collide on one plan-cache entry.
   */
  @Test
  public void tailListShapingLimit_distinguishesFingerprint() {
    var inputs = MatchPlanInputs.builder(new Pattern()).build();
    var tail2 = ResultShaping.NONE.withListShapingOps(List.of(new TailListShapingOp(2)));
    var tail5 = ResultShaping.NONE.withListShapingOps(List.of(new TailListShapingOp(5)));

    assertThat(GremlinPlanFingerprint.fingerprint(inputs, tail2))
        .as(";LS: must encode TailListShapingOp.limit()")
        .isNotEqualTo(GremlinPlanFingerprint.fingerprint(inputs, tail5));
  }

  /** A built plan with exact labels cannot reuse an otherwise identical polymorphic op. */
  @Test
  public void orderedExpandPolymorphism_distinguishesBuiltPlanFingerprint() {
    var inputs = MatchPlanInputs.builder(new Pattern()).build();
    var labels = List.of(new HasContainer(T.label.getAccessor(), P.eq("Parent")));
    var exact = new OrderedExpandSliceListShapingOp(
        Direction.OUT, new String[] {"knows"}, 0, 1, null, labels, false);
    var polymorphic = new OrderedExpandSliceListShapingOp(
        Direction.OUT, new String[] {"knows"}, 0, 1, null, labels, true);
    assertThat(GremlinPlanFingerprint.fingerprint(
        inputs, ResultShaping.NONE.withListShapingOps(List.of(exact))))
        .isNotEqualTo(GremlinPlanFingerprint.fingerprint(
            inputs, ResultShaping.NONE.withListShapingOps(List.of(polymorphic))));
  }

  /** A barrier between HasSteps changes the op's built-plan cache identity. */
  @Test
  public void orderedExpandLabelGroups_distinguishBuiltPlanFingerprint() {
    var inputs = MatchPlanInputs.builder(new Pattern()).build();
    var labels = List.of(new HasContainer(T.label.getAccessor(), P.eq("Parent")),
        new HasContainer(T.label.getAccessor(), P.eq("Other")));
    var folded = new OrderedExpandSliceListShapingOp(
        Direction.OUT, null, 0, 1, null, labels, List.of(2), false);
    var separated = new OrderedExpandSliceListShapingOp(
        Direction.OUT, null, 0, 1, null, labels, List.of(1, 1), false);
    assertThat(GremlinPlanFingerprint.fingerprint(
        inputs, ResultShaping.NONE.withListShapingOps(List.of(folded))))
        .isNotEqualTo(GremlinPlanFingerprint.fingerprint(
            inputs, ResultShaping.NONE.withListShapingOps(List.of(separated))));
  }

  /**
   * {@code emptyBarrier} must enter the fingerprint: map-mode {@code groupCount().limit(1)} (keep
   * map) and {@code groupCount().skip(1)} (drop map) share RETURN/GROUP BY text and would otherwise
   * collide in the plan cache.
   */
  @Test
  public void emptyBarrier_distinguishesFingerprint() {
    var inputs = MatchPlanInputs.builder(new Pattern()).build();
    var keep = ResultShaping.NONE.withAccumulateMap(true);
    var drop = keep.withEmptyBarrier(true);

    assertThat(GremlinPlanFingerprint.fingerprint(inputs, keep))
        .as(";BS: emptyBarrier bit must separate keep-map from drop-map shaping")
        .isNotEqualTo(GremlinPlanFingerprint.fingerprint(inputs, drop));
  }

  private static MatchPlanInputs patternWithOptional(String alias, boolean optional) {
    var pattern = new Pattern();
    var node = new PatternNode();
    node.alias = alias;
    node.optional = optional;
    pattern.aliasToNode.put(alias, node);
    return MatchPlanInputs.builder(pattern).build();
  }

  private static String fingerprintForProjection(SQLMatchStatement statement) {
    return GremlinPlanFingerprint.fingerprint(
        fingerprintInputsFromProjection(statement), ResultShaping.NONE);
  }

  private static MatchPlanInputs fingerprintInputsFromProjection(SQLMatchStatement statement) {
    return MatchPlanInputs.builder(new Pattern())
        .returnItems(statement.getReturnItems())
        .returnAliases(statement.getReturnAliases())
        .returnNestedProjections(statement.getReturnNestedProjections())
        .build();
  }

  /**
   * Builds inputs from the statement's clause fields (expressions, unwind, return modes) without
   * running the planner's pattern-build pass — enough to pin clause-level distinctions.
   */
  private static String fingerprintFromStatementClauses(SQLMatchStatement statement) {
    return GremlinPlanFingerprint.fingerprint(
        fingerprintInputsFromClauses(statement), ResultShaping.NONE);
  }

  private static MatchPlanInputs fingerprintInputsFromClauses(SQLMatchStatement statement) {
    return MatchPlanInputs.builder(new Pattern())
        .matchExpressions(statement.getMatchExpressions())
        .notMatchExpressions(statement.getNotMatchExpressions())
        .returnItems(statement.getReturnItems())
        .returnAliases(statement.getReturnAliases())
        .returnNestedProjections(statement.getReturnNestedProjections())
        .groupBy(statement.getGroupBy())
        .orderBy(statement.getOrderBy())
        .unwind(statement.getUnwind())
        .limit(statement.getLimit())
        .skip(statement.getSkip())
        .returnDistinct(statement.isReturnDistinct())
        .returnElements(statement.returnsElements())
        .returnPaths(statement.returnsPaths())
        .returnPatterns(statement.returnsPatterns())
        .returnPathElements(statement.returnsPathElements())
        .build();
  }

  private static SQLMatchStatement parse(String query) {
    try {
      var parser = new YouTrackDBSql(new ByteArrayInputStream(query.getBytes()));
      return (SQLMatchStatement) parser.parse();
    } catch (ParseException e) {
      throw new RuntimeException("Failed to parse MATCH statement: " + query, e);
    }
  }
}
