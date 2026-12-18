package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.AliasPropertyPresence;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.ListShapingOp;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.OrderedExpandSliceListShapingOp;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.OrderedHopStage;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.ResultShaping;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.TailListShapingOp;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.MatchBooleanCheck;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.MatchPlanInputs;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.PatternNode;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLMatchExpression;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLMatchPathItem;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLWhereClause;
import java.util.AbstractMap;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import javax.annotation.Nonnull;

/**
 * Synthesises a value-independent fingerprint from post-walk {@link MatchPlanInputs} for the
 * {@link GremlinPlanCache}. The key enumerates every planner-visible field on the record: positive
 * pattern topology (including per-node {@code optional}), alias classes, runtime RID starts,
 * alias filters, positive {@code matchExpressions}, detached NOT and exists expressions,
 * return projection (items / aliases / nested
 * projections), result-shaping ({@code GROUP BY} / {@code ORDER BY} / {@code UNWIND} / {@code LIMIT}
 * / {@code SKIP} / {@code DISTINCT}), and return-mode flags ({@code $elements} / {@code $paths} /
 * {@code $patterns} / {@code $pathElements}). It never uses {@link
 * com.jetbrains.youtrackdb.internal.core.sql.parser.SQLMatchStatement#toGenericStatement()}, which
 * omits {@code notMatchExpressions}. Detached NOT and exists checks use synthetic slot markers
 * so reordered predicates cannot bind the outer value to the child or vice versa. Structural tokens
 * (class names, {@code ~label}, RIDs, type-guard literals) stay verbatim so distinct labels and NOT
 * shapes do not collide. Limit / skip literals stay in the key (they are not positional slots), so
 * {@code limit(2)} and {@code limit(5)} cannot share a cached plan.
 *
 * <p><b>Every variable-length token is length-prefixed</b> ({@code len:content}) through {@link
 * #appendToken} / {@link #appendRendered}. The key is shared across sessions on one database and
 * carries untrusted identifiers (property keys, {@code as} / {@code select} labels, {@code
 * hasLabel} classes), so a raw concatenation with fixed delimiters ({@code [ ] : ; -> AS}) would
 * let a crafted identifier embedding those delimiters reproduce another walk's key and be served
 * its cached plan. Length-prefixing makes each token self-delimiting, so no combination of
 * user strings can forge a collision. Section markers ({@code P:} / {@code ;E:} / {@code ;F:} / …)
 * stay as fixed separators between the length-prefixed runs.
 */
final class GremlinPlanFingerprint {

  private static final Map<Object, Object> NO_PARAMS = Collections.emptyMap();

  private GremlinPlanFingerprint() {
    // Static utility — no instances.
  }

  /**
   * Initial buffer size for one key. The pre-size stayed at 256 characters while the boundary
   * shaping sections were added, and a six-column {@code select().by()} key measures well past
   * that, so every build grew the array two or three times. The key is built twice on a
   * translation-cache miss and not at all on a hit.
   *
   * <p>The value covers the widest key measured, which
   * {@code GremlinPlanFingerprintTest.sixColumnSelectFingerprintFitsThePreSizedBuffer} pins, with
   * room for a wider pattern above it. It is visible for that test to assert against, so the
   * bound is checked rather than assumed.
   */
  static final int INITIAL_KEY_CAPACITY = 1024;

  /**
   * Builds the cache key from {@code inputs} and the boundary {@link ResultShaping} the plan step
   * applies. Callers must pass the pre-plan {@link MatchPlanInputs} snapshot while
   * {@code aliasFilters} is still insertion-ordered. {@link MatchPlanInputs} alone omits post-plan
   * projection flags and property keys ({@code values(k)} reads the key from shaping, not RETURN),
   * so two walks with identical MATCH clauses but different shaping must not collide.
   */
  static String fingerprint(@Nonnull MatchPlanInputs inputs, @Nonnull ResultShaping shaping) {
    var sb = new StringBuilder(INITIAL_KEY_CAPACITY);
    appendPattern(sb, inputs);
    appendOrderCollationClasses(sb, inputs.orderCollationClasses());
    appendAliasFilters(sb, inputs.aliasFilters());
    sb.append("|promotedPresence=");
    inputs.promotedPresenceKeys().entrySet().stream().sorted(Map.Entry.comparingByKey())
        .forEach(entry -> {
          appendToken(sb, entry.getKey());
          entry.getValue().stream().sorted().forEach(key -> appendToken(sb, key));
          sb.append(';');
        });
    appendMatchExpressions(sb, inputs.matchExpressions());
    appendNotExpressions(sb, inputs.notMatchExpressions());
    appendExistsExpressions(sb, inputs.existsMatchExpressions());
    if (inputs.booleanCheck() != null) {
      sb.append(";B:");
      appendBooleanCheck(sb, inputs.booleanCheck());
    }
    appendReturnProjection(sb, inputs);
    appendResultShaping(sb, inputs);
    appendReturnModes(sb, inputs);
    appendBoundaryShaping(sb, shaping);
    appendRuntimeRidStarts(sb, inputs);
    return sb.toString();
  }

  /**
   * Appends a variable-length token as {@code len:content} so any delimiter characters inside
   * {@code token} cannot merge with or split from adjacent tokens. Injectivity, not readability, is
   * the goal — the key is never parsed back, only compared.
   */
  private static void appendToken(StringBuilder sb, String token) {
    sb.append(token.length()).append(':').append(token);
  }

  /**
   * Renders {@code render} into a scratch buffer and appends the result as one length-prefixed
   * token, so an AST fragment (a filter, a projection item, a NOT expression) that emits
   * user-controlled identifiers cannot forge a collision through embedded delimiters.
   */
  private static void appendRendered(StringBuilder sb, Consumer<StringBuilder> render) {
    var scratch = new StringBuilder();
    render.accept(scratch);
    appendToken(sb, scratch.toString());
  }

  private static void appendOrderCollationClasses(StringBuilder sb,
      Map<String, List<String>> classes) {
    if (classes.isEmpty()) {
      return;
    }
    sb.append(";OC:");
    // Schema enumeration and map insertion order do not change the comparison contract.
    for (var entry : new java.util.TreeMap<>(classes).entrySet()) {
      appendToken(sb, entry.getKey());
      sb.append(entry.getValue().size()).append('[');
      entry.getValue().stream().sorted().forEach(name -> appendToken(sb, name));
      sb.append(']');
    }
  }

  /** Keep descriptor-free keys byte-for-byte unchanged while separating bound start shapes. */
  private static void appendRuntimeRidStarts(StringBuilder sb, MatchPlanInputs inputs) {
    if (inputs.runtimeRidStarts().isEmpty()) {
      return;
    }
    sb.append(";RS:");
    // A map's iteration order need not be stable across independent translations.
    for (var entry : new TreeMap<>(inputs.runtimeRidStarts()).entrySet()) {
      appendToken(sb, entry.getKey());
      appendToken(sb, entry.getValue().aliasClass());
      var start = entry.getValue();
      var slot = Integer.toString(start.parameterSlot());
      appendToken(sb, start.listLength() == 0 ? slot : slot + ":" + start.listLength());
    }
  }

  private static void appendPattern(StringBuilder sb, MatchPlanInputs inputs) {
    sb.append("P:");
    var pattern = inputs.pattern();
    var aliasClasses = inputs.aliasClasses();
    for (var entry : pattern.aliasToNode.entrySet()) {
      appendToken(sb, entry.getKey());
      var cls = aliasClasses.get(entry.getKey());
      appendToken(sb, cls == null ? "" : cls);
      // optional:true changes scheduler / null-row behaviour; omitting it would let a required
      // hop and an optional hop share a plan.
      sb.append(entry.getValue().optional ? '1' : '0');
    }
    sb.append(";E:");
    for (PatternNode node : pattern.aliasToNode.values()) {
      for (var edge : node.out) {
        appendToken(sb, edge.out.alias);
        appendToken(sb, edge.in.alias);
        appendRendered(sb, scratch -> appendPathItemStructural(scratch, edge.item));
      }
    }
  }

  /** Renders a path item with edge labels and direction verbatim (not collapsed to {@code ?}). */
  private static void appendPathItemStructural(StringBuilder sb, SQLMatchPathItem item) {
    item.toString(NO_PARAMS, sb);
  }

  private static void appendMatchExpressionStructural(StringBuilder sb, SQLMatchExpression expr) {
    expr.toString(NO_PARAMS, sb);
  }

  /** Resolve each positional parameter to a synthetic, slot-specific value while rendering.
   * Actual values never enter the key. The marker is quoted by SQLPositionalParameter, so it
   * remains distinguishable from SQL syntax and other slot numbers. */
  private static final Map<Object, Object> SLOT_MARKERS = new AbstractMap<>() {
    @Override
    public Object get(Object key) {
      return key instanceof Integer slot ? "$g2m_slot_" + slot + "$" : null;
    }

    @Override
    public Set<Entry<Object, Object>> entrySet() {
      return Set.of();
    }
  };

  /**
   * Appends each alias filter, rendered with {@code toString(NO_PARAMS, …)} rather than
   * {@code toGenericStatement}, for the same reason limit / skip below use it: an alias filter can
   * carry a literal that is part of the plan's <em>shape</em> rather than a rebindable value, and
   * {@code toGenericStatement} collapses every literal — including those — to {@code ?}.
   *
   * <p>The per-record range type guard is the case that forces it. It emits
   * {@code key.type() IN ['STRING']} with the comparability-block names as inline string literals,
   * so under {@code toGenericStatement} a guard naming {@code STRING} and a guard naming
   * {@code BOOLEAN} both render as {@code IN [?]} and produce a byte-identical key. The second
   * traversal to compile would then be served the first one's cached plan, guard included, and
   * answer a different row set. Only the {@code ;F:} section is exposed — {@code ;E:} already
   * renders bound path items verbatim — so an edge-free pattern (a root-level {@code not(…)} or
   * {@code or(…)} arm, a filter behind a barrier) is where the collision lands.
   *
   * <p>Value-independence is preserved. Every production comparison value binds through
   * {@code ParamSink} into an {@link
   * com.jetbrains.youtrackdb.internal.core.sql.parser.SQLPositionalParameter}, which renders as
   * {@code null} under an empty parameter map, so two traversals differing only in a bound value
   * still share one key and still share one plan.
   */
  private static void appendAliasFilters(StringBuilder sb,
      Map<String, SQLWhereClause> aliasFilters) {
    sb.append(";F:");
    for (var entry : aliasFilters.entrySet()) {
      appendToken(sb, entry.getKey());
      appendRendered(sb, scratch -> entry.getValue().toString(NO_PARAMS, scratch));
    }
  }

  private static void appendNotExpressions(StringBuilder sb,
      List<SQLMatchExpression> notExprs) {
    sb.append(";N:");
    for (var notExpr : notExprs) {
      appendRendered(sb, scratch -> notExpr.toString(SLOT_MARKERS, scratch));
    }
  }

  private static void appendExistsExpressions(StringBuilder sb,
      List<SQLMatchExpression> existsExprs) {
    sb.append(";X:");
    for (var expression : existsExprs) {
      appendRendered(sb, scratch -> expression.toString(SLOT_MARKERS, scratch));
    }
  }

  /**
   * Positive MATCH expression list. Gremlin today leaves this empty and builds {@link
   * MatchPlanInputs#pattern()} directly; SQL still carries the expressions. Fingerprinting them
   * keeps two inputs that differ only in {@code matchExpressions} from sharing a plan if a future
   * front-end sets them without regenerating an equivalent pattern topology.
   */
  private static void appendMatchExpressions(StringBuilder sb,
      List<SQLMatchExpression> matchExprs) {
    sb.append(";M:");
    for (var expr : matchExprs) {
      appendRendered(sb, scratch -> appendMatchExpressionStructural(scratch, expr));
    }
  }

  /** Counts delimit child sequences and length prefixes delimit every rendered leaf. */
  private static void appendBooleanCheck(StringBuilder sb, MatchBooleanCheck check) {
    switch (check) {
      case MatchBooleanCheck.And and -> {
        sb.append('A').append(and.children().size()).append(':');
        and.children().forEach(child -> appendBooleanCheck(sb, child));
      }
      case MatchBooleanCheck.Or or -> {
        sb.append('O').append(or.children().size()).append(':');
        or.children().forEach(child -> appendBooleanCheck(sb, child));
      }
      case MatchBooleanCheck.Not not -> {
        sb.append('N');
        appendBooleanCheck(sb, not.child());
      }
      case MatchBooleanCheck.Filter filter -> {
        sb.append('F');
        appendToken(sb, filter.alias());
        appendRendered(sb, scratch -> filter.condition().toString(SLOT_MARKERS, scratch));
      }
      case MatchBooleanCheck.Probe probe -> {
        sb.append('P');
        appendRendered(sb, scratch -> probe.expression().toString(SLOT_MARKERS, scratch));
      }
    }
  }

  private static void appendReturnProjection(StringBuilder sb, MatchPlanInputs inputs) {
    sb.append(";R:");
    var items = inputs.returnItems();
    var aliases = inputs.returnAliases();
    var nestedProjections = inputs.returnNestedProjections();
    for (int i = 0; i < items.size(); i++) {
      var item = items.get(i);
      var alias = aliases.get(i);
      var nestedProjection = nestedProjections.get(i);
      appendRendered(sb, item::toGenericStatement);
      // Mark alias presence with a fixed byte, then length-prefix the alias itself, so a null alias
      // and an empty-string alias stay distinct and an alias embedding delimiters cannot merge with
      // the next item.
      if (alias == null) {
        sb.append('-');
      } else {
        sb.append('+');
        appendRendered(sb, alias::toGenericStatement);
      }
      // Nested projections are planner-visible output shape, stored parallel to the return item.
      // Omitting them would let `RETURN a` and `RETURN a:{name}` (or two different nested
      // projections on the same item) share a cached plan key even though the planner carries the
      // projection structure through MatchPlanInputs.
      if (nestedProjection == null) {
        sb.append('-');
      } else {
        sb.append('+');
        appendRendered(sb, nestedProjection::toGenericStatement);
      }
    }
  }

  /**
   * Appends Track 6 result-shaping clauses. Limit / skip use {@code toString} (not
   * {@code toGenericStatement}): {@link com.jetbrains.youtrackdb.internal.core.sql.parser.SQLNumber}
   * collapses every integer to {@code ?}, which would let {@code limit(2)} and {@code limit(5)}
   * collide. Group / order / unwind keep {@code toGenericStatement} — their discriminators are
   * property names, directions, and explicit null placements, not rebound literals.
   */
  private static void appendResultShaping(StringBuilder sb, MatchPlanInputs inputs) {
    sb.append(";G:");
    if (inputs.groupBy() != null) {
      appendRendered(sb, scratch -> inputs.groupBy().toGenericStatement(scratch));
    }
    sb.append(";O:");
    if (inputs.orderBy() != null) {
      appendRendered(sb, scratch -> inputs.orderBy().toGenericStatement(scratch));
    }
    sb.append(";U:");
    if (inputs.unwind() != null) {
      appendRendered(sb, scratch -> inputs.unwind().toGenericStatement(scratch));
    }
    sb.append(";L:");
    if (inputs.limit() != null) {
      appendRendered(sb, scratch -> inputs.limit().toString(NO_PARAMS, scratch));
    }
    sb.append(";S:");
    if (inputs.skip() != null) {
      appendRendered(sb, scratch -> inputs.skip().toString(NO_PARAMS, scratch));
    }
    sb.append(";D:").append(inputs.returnDistinct());
  }

  /**
   * Return-mode flags ({@code RETURN $elements} / {@code $paths} / {@code $patterns} /
   * {@code $pathElements}). These select different planner projection paths; omitting them would
   * let e.g. {@code RETURN a} and {@code RETURN $paths} collide when both happen to carry empty
   * return-item lists after normalisation.
   */
  private static void appendReturnModes(StringBuilder sb, MatchPlanInputs inputs) {
    sb.append(";RM:")
        .append(inputs.returnElements() ? '1' : '0')
        .append(inputs.returnPaths() ? '1' : '0')
        .append(inputs.returnPatterns() ? '1' : '0')
        .append(inputs.returnPathElements() ? '1' : '0');
  }

  /**
   * Boundary row-projection shaping read by {@link
   * com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.AbstractMatchPlanStep}. Omitted
   * from {@link MatchPlanInputs} but planner-visible: {@code values("x")} and {@code values("x]")}
   * share the same RETURN entity column yet differ in {@code presencePropertyKeys}.
   */
  private static void appendBoundaryShaping(StringBuilder sb, ResultShaping shaping) {
    sb.append(";BS:")
        .append(shaping.dropNullRows() ? '1' : '0')
        .append(shaping.dropOnAbsent() ? '1' : '0')
        .append(shaping.wrapMapValuesInLists() ? '1' : '0')
        .append(shaping.accumulateMap() ? '1' : '0')
        .append(shaping.unwrapSingletonMap() ? '1' : '0')
        .append(shaping.elementMapTokens() ? '1' : '0')
        .append(shaping.emitGroupEntries() ? '1' : '0')
        .append(shaping.emptyBarrier() ? '1' : '0');
    if (shaping.propertyMapBulkingCapacity() > 0) {
      sb.append(";PMB:").append(shaping.propertyMapBulkingCapacity());
    }
    var counting = shaping.propertyGroupCount();
    if (counting != null) {
      // Other shapes retain their established fingerprint, including pinned cache contracts.
      sb.append(";PC:");
      appendToken(sb, counting.alias());
      appendToken(sb, counting.propertyKey());
      sb.append(counting.includeMissing() ? '1' : '0');
    }
    sb.append(";PK:");
    for (var key : shaping.presencePropertyKeys()) {
      appendToken(sb, key);
    }
    sb.append(";AP:");
    for (AliasPropertyPresence presence : shaping.aliasPropertyPresences()) {
      appendToken(sb, presence.entityColumnAlias());
      appendToken(sb, presence.propertyKey());
      appendToken(sb, presence.mapKey());
      sb.append(presence.dropOnAbsent() ? '1' : '0');
    }
    sb.append(";MO:");
    for (var column : shaping.mapEmitColumnOrder()) {
      appendToken(sb, column);
    }
    sb.append(";RI:");
    for (var key : shaping.recordIdMapKeys()) {
      appendToken(sb, key);
    }
    sb.append(";EK:");
    for (var key : shaping.edgeMapKeys()) {
      appendToken(sb, key);
    }
    sb.append(";RD:");
    if (shaping.rowDedupAlias() != null) {
      appendToken(sb, shaping.rowDedupAlias());
    }
    sb.append(";OS:");
    for (var column : shaping.orderedSourceKeyColumns()) {
      appendToken(sb, column);
    }
    sb.append(";LS:");
    for (ListShapingOp op : shaping.listShapingOps()) {
      // Class name alone collides tail(2) with tail(5). ListShapingOp has no fingerprint hook, so
      // parameterised ops contribute here by instanceof until one is added.
      if (op instanceof TailListShapingOp tail) {
        appendToken(sb, op.getClass().getName() + ":" + tail.limit());
      } else if (op instanceof OrderedExpandSliceListShapingOp expand) {
        appendToken(sb, op.getClass().getName());
        for (var stage : expand.stages()) {
          switch (stage) {
            case OrderedHopStage.SourceMerge merge -> appendToken(sb,
                "merge:" + merge.key() + ":" + merge.sackGated() + ":" + merge.preOrderSplits());
            case OrderedHopStage.Project project -> appendToken(sb, "project:" + project.splits());
            case OrderedHopStage.Expand hop -> {
              appendToken(sb, "expand:" + hop.direction());
              appendToken(sb, java.util.Arrays.toString(hop.edgeLabels()));
            }
            case OrderedHopStage.Filter filter -> {
              appendToken(sb, "filter:" + filter.polymorphic());
              appendToken(sb, Integer.toString(filter.containers().size()));
              for (var container : filter.containers()) {
                appendToken(sb, container.getKey());
                appendToken(sb, GremlinShapeEncoder.predicateStructure(container.getPredicate(),
                    org.apache.tinkerpop.gremlin.structure.T.label.getAccessor()
                        .equals(container.getKey())));
              }
            }
            case OrderedHopStage.Barrier barrier -> appendToken(sb,
                "barrier:" + barrier.maxSize() + ":" + barrier.key()
                    + ":" + barrier.pathIndexes() + ":" + barrier.sackGated());
            case OrderedHopStage.Slice slice -> {
              appendToken(sb, "slice:" + slice.skip());
              appendToken(sb, Long.toString(slice.limit()));
            }
            case OrderedHopStage.Values values -> {
              appendToken(sb, "values");
              appendToken(sb, values.propertyKey());
            }
          }
        }
      } else {
        appendToken(sb, op.getClass().getName());
      }
    }
  }
}
