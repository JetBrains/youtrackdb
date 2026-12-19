package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import static com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.PrivatePrefixDiscovery.Reason.LABEL_SCOPE;
import static com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.PrivatePrefixDiscovery.Reason.LOST_EQUALITY_STATE;
import static com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.PrivatePrefixDiscovery.Reason.MAP_OUTPUT;
import static com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.PrivatePrefixDiscovery.Reason.NATIVE_MAP_SCOPE;
import static com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.PrivatePrefixDiscovery.Reason.OPAQUE_SUFFIX;
import static com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.PrivatePrefixDiscovery.Reason.OPAQUE_VALUE_BYPASS;
import static com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.PrivatePrefixDiscovery.Reason.PREFIX_POSITION;
import static com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.PrivatePrefixDiscovery.Reason.PREFIX_SORT;
import static com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.PrivatePrefixDiscovery.Reason.PROPERTY_OUTPUT;
import static com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.PrivatePrefixDiscovery.Reason.UNSUPPORTED_OUTPUT;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import javax.annotation.Nullable;
import org.apache.tinkerpop.gremlin.process.traversal.Compare;
import org.apache.tinkerpop.gremlin.process.traversal.Pop;
import org.apache.tinkerpop.gremlin.process.traversal.Step;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.lambda.AbstractLambdaTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.lambda.IdentityTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.lambda.TokenTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.lambda.ValueTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.step.PathProcessor;
import org.apache.tinkerpop.gremlin.process.traversal.step.Scoping;
import org.apache.tinkerpop.gremlin.process.traversal.step.TraversalParent;
import org.apache.tinkerpop.gremlin.process.traversal.step.branch.OptionalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.AndStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.FilterStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.HasStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.NotStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.OrStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.PathFilterStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.TraversalFilterStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.WherePredicateStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.CountGlobalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.EdgeOtherVertexStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.EdgeVertexStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.ElementMapStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.GraphStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.GroupCountStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.GroupStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.MatchStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.MaxGlobalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.MeanGlobalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.MinGlobalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.NoOpBarrierStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.ProjectStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.PropertiesStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.PropertyMapStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.SelectOneStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.SelectStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.SumGlobalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.TraversalSelectStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.VertexStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.VertexStepContract;
import org.apache.tinkerpop.gremlin.process.traversal.step.sideEffect.IdentityStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.util.EmptyStep;
import org.apache.tinkerpop.gremlin.process.traversal.traverser.TraverserRequirement;
import org.apache.tinkerpop.gremlin.structure.PropertyType;

/** Indexes every proper root cut without rescanning either half for each candidate. */
final class SuffixAdmissionFacts {

  private final PrivatePrefixDiscovery.Reason[] reasons;
  private final PrivatePrefixDiscovery.Reason[] outputRefusals;
  private final String signature;
  private int visits;
  private boolean lambdaBypass;

  private enum Output {
    ELEMENT(null), UNKNOWN(null), MAP(MAP_OUTPUT), PROPERTY(null), NON_ELEMENT(
        UNSUPPORTED_OUTPUT), MAP_CARRIER(MAP_OUTPUT);

    @Nullable final PrivatePrefixDiscovery.Reason refusal;

    Output(@Nullable PrivatePrefixDiscovery.Reason refusal) {
      this.refusal = refusal;
    }
  }

  private static final class Unit {

    final List<String> reads = new ArrayList<>();
    final List<String> labels = new ArrayList<>();
    boolean sort;
    boolean merge;
    boolean nativeMapScope;
    @Nullable PrivatePrefixDiscovery.Reason suffixReason;
  }

  private record PrefixValue(Output output, boolean elementProof) {
  }

  /** Share inherited evidence with children without copying names at each nesting level. */
  private static final class PrefixNames {

    final Set<String> elementLabels = new HashSet<>();
    final List<String> addedLabels = new ArrayList<>();

    void label(String name) {
      if (elementLabels.add(name)) {
        addedLabels.add(name);
      }
    }

    void restore(int labels) {
      while (addedLabels.size() > labels) {
        elementLabels.remove(addedLabels.removeLast());
      }
    }
  }

  /**
   * Encode extra proof inputs alongside the existing class, child, label and recogniser tokens.
   * Do not run the proof here. A valid cache hit already carries the resulting disposition.
   */
  static void contributeShape(Step<?, ?> step, GremlinShapeEncoder encoder) {
    if (step instanceof Scoping scoping) {
      encoder.appendStringSeq("scope", new java.util.TreeSet<>(scoping.getScopeKeys()));
      encoder.appendToken("scopeReader", Boolean.toString(provedReader(step)));
    } else if (step instanceof PathFilterStep<?>) {
      // Mutable scope bounds are not covered by the ordinary extraction.
      encoder.markIncomplete();
    }
    if (step instanceof PathProcessor path) {
      encoder.appendToken("prunes", Boolean.toString(path.getKeepLabels() != null));
    }
    if (step instanceof GraphStep<?, ?> graph) {
      encoder.appendToken("source", graph.isStartStep() + ":"
          + (graph.getPreviousStep().getClass() == EmptyStep.class) + ":"
          + graph.hasBuiltInIteratorSupplier() + ":" + (graph.getIds().length > 0));
    }
    if (step instanceof org.apache.tinkerpop.gremlin.process.traversal.step.HasContainerHolder<?,
        ?> holder) {
      encoder.appendToken("ids", Boolean.toString(holder.getHasContainers().stream().anyMatch(
          has -> org.apache.tinkerpop.gremlin.structure.T.id.getAccessor().equals(has.getKey()))));
    }
    if (step instanceof NoOpBarrierStep<?> barrier) {
      encoder.appendToken("bulk", Boolean.toString(barrier.hasBuiltInBuffer()));
    }
    if (!(step instanceof TraversalParent) && SuffixAdmission.KINDS.containsKey(step.getClass())) {
      var requirements = step.getRequirements();
      encoder.appendToken("requirements", requirements.contains(TraverserRequirement.PATH) + ":"
          + requirements.contains(TraverserRequirement.LABELED_PATH) + ":"
          + requirements.contains(TraverserRequirement.SACK));
    }
  }

  SuffixAdmissionFacts(Traversal.Admin<?, ?> traversal) {
    var steps = traversal.getSteps();
    int size = steps.size();
    reasons = new PrivatePrefixDiscovery.Reason[size + 1];
    var units = new Unit[size];
    var labelStarts = new HashMap<String, Integer>();
    int[] conflictEnds = new int[size + 1];
    var names = new PrefixNames();
    outputRefusals = new PrivatePrefixDiscovery.Reason[size + 1];
    var value = new PrefixValue(Output.UNKNOWN, false);
    PrivatePrefixDiscovery.Reason prefixReason = null;
    for (int i = 0; i < size; i++) {
      var unit = new Unit();
      units[i] = unit;
      var step = steps.get(i);
      value = scanStep(step, unit, true, false, value, names);
      if (unit.nativeMapScope) {
        prefixReason = first(prefixReason, NATIVE_MAP_SCOPE);
      }
      for (String name : unit.reads) {
        Integer start = labelStarts.get(name);
        if (start != null) {
          // This read conflicts for every cut from the first definition through the read's unit.
          conflictEnds[start] = i;
        }
      }
      for (String label : unit.labels) {
        labelStarts.putIfAbsent(label, i + 1);
      }
      var output = value.output();
      if (unit.sort) {
        prefixReason = first(prefixReason, PREFIX_SORT);
      }
      if (SuffixAdmission.position(step)) {
        prefixReason = first(prefixReason, PREFIX_POSITION);
      }
      // Terminal properties() is a structural veto even without a recognised boundary.
      reasons[i + 1] = first(prefixReason, output == Output.PROPERTY ? PROPERTY_OUTPUT : null);
      outputRefusals[i + 1] = output.refusal;
    }
    int conflictEnd = 0;
    for (int cut = 1; cut < size; cut++) {
      conflictEnd = Math.max(conflictEnd, conflictEnds[cut]);
      if (cut <= conflictEnd) {
        reasons[cut] = first(reasons[cut], LABEL_SCOPE);
      }
    }
    int firstLabel = labelStarts.values().stream().mapToInt(Integer::intValue).min().orElse(size);
    PrivatePrefixDiscovery.Reason suffixReason = null;
    boolean merge = false;
    for (int cut = size - 1; cut > 0; cut--) {
      suffixReason = first(units[cut].suffixReason, suffixReason);
      merge |= units[cut].merge;
      reasons[cut] = lambdaBypass ? OPAQUE_VALUE_BYPASS : first(reasons[cut],
          first(merge && cut >= firstLabel ? LOST_EQUALITY_STATE : null,
              first(suffixReason, outputRefusals[cut])));
    }
    // Store only structural dispositions. Cache identity need not contain traversal names.
    var encoded = new StringBuilder(size);
    for (int cut = 1; cut < size; cut++) {
      var reason = reasons[cut];
      encoded.append(reason == null ? '-' : (char) ('A' + reason.ordinal()));
    }
    signature = encoded.toString();
  }

  private static Output output(Step<?, ?> step, Output previous, boolean provedSelect) {
    if (step instanceof GraphStep<?, ?> || step instanceof VertexStepContract<?>
        || step instanceof EdgeVertexStep || step instanceof EdgeOtherVertexStep) {
      return Output.ELEMENT;
    }
    if (step instanceof FilterStep<?> || step.getClass() == NoOpBarrierStep.class
        || step.getClass() == IdentityStep.class || SuffixAdmission.sort(step)
        || SuffixAdmission.position(step)) {
      return previous;
    }
    if (step instanceof SelectOneStep<?, ?> select) {
      if (!select.getLocalChildren().isEmpty()) {
        // Its scalar cell can be a map, even though recognition exposes a MAP carrier.
        return Output.MAP_CARRIER;
      }
      return provedSelect ? Output.ELEMENT : Output.UNKNOWN;
    }
    if (step instanceof PropertiesStep<?> properties) {
      return properties.getReturnType() == PropertyType.PROPERTY ? Output.PROPERTY
          : Output.NON_ELEMENT;
    }
    if (step instanceof PropertyMapStep<?, ?> || step instanceof ElementMapStep<?, ?>
        || step instanceof ProjectStep<?, ?> || step instanceof SelectStep<?, ?>
        || step instanceof GroupStep<?, ?, ?> || step instanceof GroupCountStep<?, ?>) {
      return Output.MAP;
    }
    if (step instanceof CountGlobalStep<?> || step instanceof SumGlobalStep<?>
        || step instanceof MinGlobalStep<?> || step instanceof MaxGlobalStep<?>
        || step instanceof MeanGlobalStep<?, ?>) {
      return Output.NON_ELEMENT;
    }
    // Fold, unfold and reverse shape the preceding projection. Native value facts cannot tell
    // whether that projection uses a MAP carrier, so leave the reason to the effective check.
    // Union and other unclassified producers also cannot prove an element output here.
    return Output.UNKNOWN;
  }

  /** Only these local children get the parent's current element as their input. */
  private static boolean elementChild(Class<?> type) {
    return type == TraversalFilterStep.class || type == NotStep.class
        || type == AndStep.class || type == OrStep.class;
  }

  private static boolean provedReader(Step<?, ?> step) {
    if (step.getClass() == SelectOneStep.class) {
      var select = (SelectOneStep<?, ?>) step;
      return select.getPop() == Pop.last && select.getLocalChildren().isEmpty();
    }
    if (step.getClass() == WherePredicateStep.class) {
      var where = (WherePredicateStep<?>) step;
      var predicate = where.getPredicate().orElse(null);
      if (!where.getLocalChildren().isEmpty() || predicate == null
          || predicate.getBiPredicate() != Compare.eq
          || !(predicate.getValue() instanceof String key)) {
        return false;
      }
      // Native where keeps its construction-time scope keys. MATCH reads the live operand.
      var start = where.getStartKey().orElse(null);
      var saved = where.getScopeKeys();
      return saved.contains(key) && (start == null || saved.contains(start))
          && saved.size() == (start == null || start.equals(key) ? 1 : 2);
    }
    return false;
  }

  private static boolean elementOutput(Step<?, ?> step, boolean root, boolean input,
      boolean provedRead) {
    var type = step.getClass();
    if (type == GraphStep.class) {
      var start = (GraphStep<?, ?>) step;
      return root && start.isStartStep() && start.getPreviousStep().getClass() == EmptyStep.class
          && start.hasBuiltInIteratorSupplier() && (start.returnsVertex() || start.returnsEdge());
    }
    if (!input) {
      return false;
    }
    if (type == VertexStep.class) {
      var hop = (VertexStep<?>) step;
      return hop.returnsVertex() || hop.returnsEdge();
    }
    if (type == NoOpBarrierStep.class) {
      var barrier = (NoOpBarrierStep<?>) step;
      return barrier.hasBuiltInBuffer() && barrier.getMaxBarrierSize() > 0;
    }
    return provedRead || type == EdgeVertexStep.class || type == HasStep.class
        || elementChild(type);
  }

  private PrefixValue scanStep(Step<?, ?> step, Unit unit, boolean root, boolean insideOptional,
      PrefixValue input, PrefixNames names) {
    GremlinTranslationMetrics.work(GremlinTranslationMetrics.Work.ADMIT);
    visits++;
    var labels = GremlinStepLabels.userLabels(step);
    for (String label : labels) {
      visits++;
      unit.labels.add(label);
    }
    var type = step.getClass();
    // Dynamic select reports no static keys. Match uses path-only bindings, not map lookup.
    boolean scopeRead = type == TraversalSelectStep.class;
    boolean elementLabels = true;
    if (step instanceof Scoping scoping) {
      for (String key : scoping.getScopeKeys()) {
        readName(unit, key);
        scopeRead |= type != MatchStep.class && type != MatchStep.MatchStartStep.class
            && type != MatchStep.MatchEndStep.class;
        elementLabels &= names.elementLabels.contains(key);
      }
    } else if (type == PathFilterStep.class) {
      var filter = (PathFilterStep<?>) step;
      readName(unit, filter.getFromLabel());
      readName(unit, filter.getToLabel());
    }
    boolean provedRead = scopeRead && input.elementProof() && elementLabels && provedReader(step);
    unit.nativeMapScope |= scopeRead && !provedRead;
    unit.sort |= SuffixAdmission.sort(step);
    unit.merge |= step.getClass() == NoOpBarrierStep.class;
    unit.suffixReason = first(unit.suffixReason,
        SuffixAdmission.stepReason(step, root, insideOptional));
    if (step instanceof TraversalParent parent) {
      boolean optional = insideOptional || type == OptionalStep.class;
      boolean localProof = input.elementProof() && elementChild(type);
      parent.getLocalChildren()
          .forEach(child -> scanChild(child, unit, optional, localProof, names));
      parent.getGlobalChildren().forEach(child -> scanChild(child, unit, optional, false, names));
    } else if (SuffixAdmission.KINDS.containsKey(step.getClass())) {
      // Parent requirement access can recursively visit the same child tree again.
      var requirements = step.getRequirements();
      if (requirements.contains(TraverserRequirement.PATH)
          || requirements.contains(TraverserRequirement.LABELED_PATH)) {
        unit.suffixReason = first(unit.suffixReason, PrivatePrefixDiscovery.Reason.SUFFIX_PATH);
      }
      if (requirements.contains(TraverserRequirement.SACK)) {
        unit.suffixReason = first(unit.suffixReason, PrivatePrefixDiscovery.Reason.SUFFIX_STATE);
      }
    }
    var output = output(step, input.output(), provedRead);
    boolean proof = elementOutput(step, root, input.elementProof(), provedRead);
    if (proof) {
      labels.forEach(names::label);
    }
    // A configured path processor can discard a binding needed by a later reader.
    if (step instanceof PathProcessor path
        && path.getKeepLabels() != null) {
      proof = false;
    }
    return new PrefixValue(output, proof);
  }

  private void readName(Unit unit, @Nullable String name) {
    if (name != null) {
      visits++;
      unit.reads.add(name);
    }
  }

  private void scanChild(Traversal.Admin<?, ?> child, Unit unit, boolean insideOptional,
      boolean input, PrefixNames names) {
    if (child instanceof AbstractLambdaTraversal<?, ?> lambda) {
      visits++;
      // Any bypass is executable traversal state, not the lambda's declared operation.
      // It invalidates every proper cut, so there is no need to inspect its steps.
      lambdaBypass |= lambda.getBypassTraversal() != null;
      if (lambda instanceof ValueTraversal<?, ?>) {
        // This is a current-value key, not a path label lookup.
        visits++;
      } else if (lambda.getClass() != IdentityTraversal.class
          && lambda.getClass() != TokenTraversal.class) {
        unit.suffixReason = first(unit.suffixReason, OPAQUE_SUFFIX);
      }
      return;
    }
    int labels = names.addedLabels.size();
    var value = new PrefixValue(Output.UNKNOWN, input);
    for (Step<?, ?> step : child.getSteps()) {
      value = scanStep(step, unit, false, insideOptional, value, names);
    }
    // The child does not change the input facts of its siblings or the parent step.
    names.restore(labels);
  }

  @Nullable PrivatePrefixDiscovery.Reason reason(int cut) {
    return reasons[cut];
  }

  @Nullable PrivatePrefixDiscovery.Reason predictedOutputRefusal(int cut) {
    return outputRefusals[cut];
  }

  String signature() {
    return signature;
  }

  int visits() {
    return visits;
  }

  @Nullable private static PrivatePrefixDiscovery.Reason first(
      @Nullable PrivatePrefixDiscovery.Reason left, @Nullable PrivatePrefixDiscovery.Reason right) {
    return left != null ? left : right;
  }
}
