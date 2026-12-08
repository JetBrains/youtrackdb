package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import com.jetbrains.youtrackdb.internal.common.io.IOUtils;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.lambda.RecordIdSortKeyTraversal;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.YTDBStrategyUtil.TranslationSettings;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.optimization.YTDBGraphStepStrategy;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.optimization.YTDBStandardOrderSemanticsStrategy;
import com.jetbrains.youtrackdb.internal.core.id.ChangeableRecordId;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaShared;
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.FixedEndMatchRequest;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.FixedEndMatchRequest.Direction;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.FixedEndMatchRequest.Hop;
import java.io.UnsupportedEncodingException;
import java.util.List;
import java.util.Set;
import java.util.function.BinaryOperator;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import javax.annotation.Nullable;
import org.apache.tinkerpop.gremlin.process.traversal.Compare;
import org.apache.tinkerpop.gremlin.process.traversal.Contains;
import org.apache.tinkerpop.gremlin.process.traversal.Operator;
import org.apache.tinkerpop.gremlin.process.traversal.Order;
import org.apache.tinkerpop.gremlin.process.traversal.P;
import org.apache.tinkerpop.gremlin.process.traversal.Step;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.TraversalSideEffects;
import org.apache.tinkerpop.gremlin.process.traversal.TraversalStrategy.VerificationStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.lambda.ValueTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.DedupGlobalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.HasStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.WherePredicateStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.FoldStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.GraphStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.OrderGlobalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.TraversalFlatMapStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.VertexStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.sideEffect.AggregateStep;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.decoration.SideEffectStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.verification.EdgeLabelVerificationStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.verification.ReadOnlyStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.verification.ReservedKeysVerificationStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.verification.StandardVerificationStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.traverser.TraverserRequirement;
import org.apache.tinkerpop.gremlin.process.traversal.util.DefaultTraversalSideEffects;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.util.function.BulkSetSupplier;

/** Proves the shape and native semantics before the strategy can consult a template. */
record ChildrenExclusion(FixedEndMatchRequest request, Object parent, String sortProperty) {

  // The shape is OLTP and read-only, sets no properties, and labels every vertex hop.
  private static final Set<Class<?>> SAFE_VERIFIERS = Set.of(StandardVerificationStrategy.class,
      ReadOnlyStrategy.class, ReservedKeysVerificationStrategy.class,
      EdgeLabelVerificationStrategy.class);

  private static final Pattern CANDIDATE_NAME = Pattern.compile("[A-Za-z0-9_]+");
  private static final String PRINTABLE_ASCII =
      " !\"#$%&'()*+,-./0123456789:;<=>?@ABCDEFGHIJKLMNOPQRSTUVWXYZ[\\]^_`"
          + "abcdefghijklmnopqrstuvwxyz{|}~";

  static boolean couldMatch(Traversal.Admin<?, ?> traversal) {
    var steps = traversal.getSteps();
    return traversal.isRoot() && steps.size() == 10
        && steps.get(0) instanceof GraphStep<?, ?>
        && steps.get(1) instanceof HasStep<?>
        && steps.get(2) instanceof VertexStep<?>
        && steps.get(3) instanceof HasStep<?>
        && steps.get(4) instanceof OrderGlobalStep<?, ?>
        && steps.get(5) instanceof VertexStep<?>
        && steps.get(6) instanceof DedupGlobalStep<?>
        && steps.get(7) instanceof AggregateStep<?>
        && steps.get(8) instanceof FoldStep<?, ?>
        && steps.get(9) instanceof TraversalFlatMapStep<?, ?>;
  }

  static @Nullable ChildrenExclusion recognize(Traversal.Admin<?, ?> traversal,
      TranslationEnvironment environment, TranslationSettings settings) {
    GremlinShapeBuffer.count(counters -> counters.stepWalks++);
    var steps = traversal.getSteps();
    if (!settings.polymorphic() || !unlabelled(steps)
        || !vertexStart(steps.get(0), true)
        || !(steps.get(4) instanceof OrderGlobalStep<?, ?> order)
        || !(steps.get(6) instanceof DedupGlobalStep<?> dedup)
        || !dedup.getScopeKeys().isEmpty() || !dedup.getLocalChildren().isEmpty()
        || !(steps.get(7) instanceof AggregateStep<?> aggregate)
        || !aggregate.getLocalChildren().isEmpty()
        || !(steps.get(8) instanceof FoldStep<?, ?> fold) || !fold.isPlainListFold()) {
      return null;
    }
    var ids = ((GraphStep<?, ?>) steps.getFirst()).getIds();
    if (ids.length != 1 || !(ids[0] instanceof RecordId || ids[0] instanceof ChangeableRecordId)) {
      return null;
    }
    var a = label(steps.get(1));
    var e1 = edge(steps.get(2), org.apache.tinkerpop.gremlin.structure.Direction.IN);
    var b = label(steps.get(3));
    var e2 = edge(steps.get(5), org.apache.tinkerpop.gremlin.structure.Direction.OUT);
    var key = aggregate.getSideEffectKey();
    var c = candidate((TraversalFlatMapStep<?, ?>) steps.getLast(), key);
    var sortProperty = sortProperty(order);
    if (a == null || a.isBlank() || b == null || b.isBlank() || e1 == null || e2 == null
        || c == null || sortProperty == null || !namesAgree(c, e1, e2, sortProperty)) {
      return null;
    }

    // The provider strategy can turn filtering on after this strategy visits the traversal.
    // An explicit standard strategy must already have set the flag.
    boolean keep = settings.orderIncludesMissingKey();
    boolean filtering = order.isFilteringUnproductiveTraversers();
    if ((keep && filtering) || (!keep && !filtering && (environment.references().standard
        || traversal.getStrategies().getStrategy(YTDBStandardOrderSemanticsStrategy.class)
            .isEmpty()))) {
      return null;
    }
    if (!strategiesAgree(traversal, key) || !sideEffectsArePlain(traversal, key)
        || !scanCharsetPreservesAscii(environment.session().getStorage().getCharset())) {
      return null;
    }
    return new ChildrenExclusion(new FixedEndMatchRequest(c, List.of(
        new Hop(Direction.IN, e2, b, keep ? null : sortProperty),
        new Hop(Direction.OUT, e1, a, null)), 0), ids[0], sortProperty);
  }

  @SuppressWarnings("rawtypes")
  private static boolean unlabelled(List<Step> steps) {
    for (var step : steps) {
      if (!step.getLabels().isEmpty()) {
        return false;
      }
    }
    return true;
  }

  private static boolean vertexStart(Step<?, ?> step, boolean start) {
    if (step.getClass() != GraphStep.class) {
      return false;
    }
    var graph = (GraphStep<?, ?>) step;
    return graph.isStartStep() == start && graph.returnsVertex()
        && graph.getParameters().isEmpty() && graph.getIds() != null;
  }

  private static @Nullable String label(Step<?, ?> step) {
    if (step.getClass() != HasStep.class) {
      return null;
    }
    var containers = ((HasStep<?>) step).getHasContainers();
    if (containers.size() != 1) {
      return null;
    }
    var has = containers.getFirst();
    var p = has.getPredicate();
    return T.label.getAccessor().equals(has.getKey()) && p.getClass() == P.class
        && p.getBiPredicate() == Compare.eq && !p.isParameterized()
        && p.getValue() instanceof String name ? name : null;
  }

  private static @Nullable String edge(Step<?, ?> step,
      org.apache.tinkerpop.gremlin.structure.Direction direction) {
    if (step.getClass() != VertexStep.class) {
      return null;
    }
    var hop = (VertexStep<?>) step;
    var labels = hop.getEdgeLabels();
    return hop.returnsVertex() && hop.getParameters().isEmpty() && hop.getDirection() == direction
        && labels.length == 1 && labels[0] != null && !labels[0].isBlank() ? labels[0] : null;
  }

  private static @Nullable String candidate(TraversalFlatMapStep<?, ?> flatMap, String key) {
    var steps = flatMap.getLocalChildren().getFirst().getSteps();
    if (steps.size() != 3 || !unlabelled(steps) || !vertexStart(steps.getFirst(), false)
        || ((GraphStep<?, ?>) steps.getFirst()).getIds().length != 0
        || !(steps.getLast() instanceof WherePredicateStep<?> where)
        || where.getStartKey().isPresent() || !where.getLocalChildren().isEmpty()) {
      return null;
    }
    var p = where.getPredicate().orElse(null);
    return p != null && where.getScopeKeys().equals(Set.of(key)) && plainExclusionPredicate(p, key)
        ? label(steps.get(1)) : null;
  }

  private static boolean plainExclusionPredicate(P<?> p, String key) {
    // P.equals checks the literal collection's size before comparing elements. Only copy the
    // value after it proves the singleton, since getValue also distinguishes a scalar from a list.
    return p.getClass() == P.class && (Object) p.getBiPredicate() == Contains.without
        && p.equals(P.without(key)) && p.getValue() instanceof List<?> keys
        && keys.size() == 1 && key.equals(keys.getFirst());
  }

  private static @Nullable String sortProperty(OrderGlobalStep<?, ?> order) {
    var comparators = order.getComparators();
    if (comparators.size() != 2
        || !(comparators.getFirst().getValue0() instanceof ValueTraversal<?, ?> value)
        || value.getClass() != ValueTraversal.class || value.getBypassTraversal() != null
        || !Order.asc.equals(comparators.getFirst().getValue1())
        || !(comparators.getLast().getValue0() instanceof RecordIdSortKeyTraversal<?> rid)
        || rid.getBypassTraversal() != null
        || !Order.asc.equals(comparators.getLast().getValue1())) {
      return null;
    }
    return value.getPropertyKey();
  }

  private static boolean strategiesAgree(Traversal.Admin<?, ?> traversal, String key) {
    boolean hasProviderLabels = false;
    for (var strategy : traversal.getStrategies()) {
      hasProviderLabels |= strategy instanceof YTDBGraphStepStrategy;
      if (strategy instanceof SideEffectStrategy registered && registered.contains(key)) {
        return false;
      }
      // Verification sees the replacement step, not the steps it would normally check.
      if (strategy.getTraversalCategory() == VerificationStrategy.class
          && !SAFE_VERIFIERS.contains(strategy.getClass())) {
        return false;
      }
    }
    return hasProviderLabels;
  }

  private static boolean sideEffectsArePlain(Traversal.Admin<?, ?> traversal, String key) {
    var sideEffects = traversal.getSideEffects();
    if (sideEffects.getClass() != DefaultTraversalSideEffects.class) {
      return false;
    }
    var requirements = traversal.getTraverserRequirements();
    return sideEffects.exists(key)
        && (Object) sideEffects.getSupplier(key) instanceof BulkSetSupplier<?>
        && (Object) sideEffects.getReducer(key) == Operator.addAll
        && !requirements.contains(TraverserRequirement.SACK)
        && !requirements.contains(TraverserRequirement.PATH)
        && !requirements.contains(TraverserRequirement.LABELED_PATH)
        && !hasStoredValue(sideEffects, key);
  }

  private static boolean hasStoredValue(TraversalSideEffects source, String key) {
    // mergeInto calls set only for stored entries and never invokes the registered suppliers.
    var probe = new StoredValueProbe(key);
    source.mergeInto(probe);
    return probe.present;
  }

  private static final class StoredValueProbe extends DefaultTraversalSideEffects {

    private final String key;
    private boolean present;

    private StoredValueProbe(String key) {
      this.key = key;
    }

    @Override
    public <V> void registerIfAbsent(String name, Supplier<V> supplier, BinaryOperator<V> reducer) {
      // Ignore registrations. Only the set callback reports a stored entry.
    }

    @Override
    public void set(String name, Object value) {
      present |= key.equals(name);
    }
  }

  private static boolean namesAgree(String candidate, String e1, String e2, String property) {
    // Native can reuse a statement parsed under another charset. Use only simple ASCII candidate
    // names so the native SQL identifier and the MATCH class name agree.
    char first = property.isEmpty() ? '\0' : property.charAt(0);
    return e1.equals(IOUtils.getStringContent(e1)) && e2.equals(IOUtils.getStringContent(e2))
        && CANDIDATE_NAME.matcher(candidate).matches()
        && (first == '_' || Character.isLetter(first))
        && SchemaShared.checkPropertyNameIfValid(property) == null
        && !VertexEntityImpl.isEdgeProperty(property);
  }

  private static boolean scanCharsetPreservesAscii(String charset) {
    // The storage configuration can hold null. Do not pass it to the encoding APIs.
    if (charset == null) {
      return false;
    }

    // The native scan parses SQL through the storage charset. Check the SQL text as well as
    // the identifier alphabet. Some encoders accept characters that decode to different ones.
    try {
      return PRINTABLE_ASCII.equals(new String(PRINTABLE_ASCII.getBytes(charset), charset));
    } catch (UnsupportedEncodingException | UnsupportedOperationException e) {
      return false;
    }
  }
}
