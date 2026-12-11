package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.BoundaryOutputType;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.MultiPlanMatchStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.PostConcatOp;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.ResultShaping;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.RuntimeRidStartEligibility.OrderProductivity;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.lambda.RecordIdSortKeyTraversal;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.YTDBStrategyUtil.TranslationSettings;
import com.jetbrains.youtrackdb.internal.core.id.ChangeableRecordId;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.ImmutableSchema;
import com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.builder.MatchProjectionBuilder;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;
import org.apache.tinkerpop.gremlin.process.traversal.Order;
import org.apache.tinkerpop.gremlin.process.traversal.Pick;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.DefaultGraphTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.lambda.ConstantTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.lambda.ValueTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.step.branch.UnionStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.DedupGlobalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.HasStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.GraphStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.OrderGlobalStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.VertexStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.VertexStepContract;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.VertexStepPlaceholder;
import org.apache.tinkerpop.gremlin.process.traversal.step.util.ComputerAwareStep;
import org.apache.tinkerpop.gremlin.process.traversal.util.TraversalHelper;
import org.apache.tinkerpop.gremlin.structure.Direction;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.structure.Vertex;

/** Recognises the ordered pair of single-record starts at the head of a traversal. */
record RootRidUnionRecogniser(Traversal.Admin<?, ?> left, Traversal.Admin<?, ?> right,
    String property, OrderProductivity productivity) {

  private static final String OUTPUT = "$g2m_root_union_result";
  private static final List<PostConcatOp> DEDUP = List.of(new PostConcatOp.Dedup());

  @SuppressWarnings({"rawtypes", "unchecked"})
  static void splice(Traversal.Admin<?, ?> root, List<InternalExecutionPlan> plans) {
    var boundary = new MultiPlanMatchStep(root, Vertex.class, plans, OUTPUT,
        BoundaryOutputType.ELEMENT, ResultShaping.NONE, DEDUP);
    TraversalHelper.removeAllSteps(root);
    root.addStep(boundary);
  }

  // This type describes only OUT, ascending property then ascending RID, and plain dedup.
  // Its ordered label fields distinguish the two binding roles.
  record Key(String leftLabel, String rightLabel, String link, String property,
      TranslationSettings settings, boolean edgeVerification,
      OrderProductivity productivity) {
  }

  record Operands(RecordId left, RecordId right) {
  }

  static @Nullable RootRidUnionRecogniser recognise(
      Traversal.Admin<?, ?> root, UnionStep<?, ?> union) {
    var steps = root.getSteps();
    var choices = union.getTraversalPickOptions();
    var arms = choices.get(Pick.any);
    if (!root.isRoot() || !union.isStart() || union.getClass() != UnionStep.class
        || steps.size() != 2 || choices.size() != 1 || arms == null || arms.size() != 2
        || !union.getTraversalOptions().isEmpty()
        || !(steps.getLast() instanceof DedupGlobalStep<?> dedup)
        || !dedup.getScopeKeys().isEmpty() || !dedup.getLocalChildren().isEmpty()
        || !union.getLabels().isEmpty() || !dedup.getLabels().isEmpty()) {
      return null;
    }
    var left = arms.getFirst();
    var right = arms.getLast();
    if (left.getSteps().size() != 5 || right.getSteps().size() != 3
        || !(left.getSteps().get(3) instanceof OrderGlobalStep<?, ?> order)
        || order.getClass() != OrderGlobalStep.class || order.getLimit() != Long.MAX_VALUE) {
      return null;
    }
    var keys = order.getComparators();
    if (keys.size() != 2 || !Order.asc.equals(keys.getFirst().getValue1())
        || keys.getLast().getValue0().getClass() != RecordIdSortKeyTraversal.class) {
      return null;
    }
    var productivity = RuntimeRidStartEligibility.checkedOrderProductivity(root, order);
    if (productivity == null || !plainArm(left, union) || !plainArm(right, union)) {
      return null;
    }
    var property = ((ValueTraversal<?, ?>) keys.getFirst().getValue0()).getPropertyKey();
    // Native vertices hide names starting with @. MATCH can resolve them as metadata.
    if (property == null || property.isBlank() || property.startsWith("@")) {
      return null;
    }
    var hop = left.getSteps().get(2);
    if ((hop.getClass() != VertexStep.class && hop.getClass() != VertexStepPlaceholder.class)
        || !(hop instanceof VertexStepContract<?> vertex) || !vertex.returnsVertex()
        || vertex.getDirection() != Direction.OUT || vertex.getEdgeLabels().length != 1
        || vertex.getEdgeLabels()[0].isBlank()) {
      return null;
    }
    if (!(union.getBranchTraversal() instanceof ConstantTraversal<?, ?> selector)
        || selector.getBypassTraversal() != null || selector.next() != Pick.any) {
      return null;
    }
    return new RootRidUnionRecogniser(left, right, property, productivity);
  }

  private static boolean plainArm(Traversal.Admin<?, ?> arm, UnionStep<?, ?> union) {
    var steps = arm.getSteps();
    var head = steps.getFirst();
    if (arm.getParent() != union || head.getClass() != GraphStep.class
        || steps.getLast().getClass() != ComputerAwareStep.EndStep.class
        || steps.get(1).getClass() != HasStep.class) {
      return false;
    }
    for (var step : steps) {
      if (!step.getLabels().isEmpty() || step.getTraversal() != arm) {
        return false;
      }
    }
    var start = (GraphStep<?, ?>) head;
    var ids = start.getIds();
    var containers = ((HasStep<?>) steps.get(1)).getHasContainers();
    if (start.isStartStep() || !start.returnsVertex() || ids.length != 1
        || !(ids[0] instanceof RecordId || ids[0] instanceof ChangeableRecordId)
        || containers.size() != 1) {
      return false;
    }
    var label = containers.getFirst();
    return RuntimeRidStartEligibility.plainContainer(label)
        && T.label.getAccessor().equals(label.getKey())
        && RuntimeRidStartEligibility.labelEquality(label);
  }

  Key key(TranslationEnvironment environment, TranslationSettings settings) {
    var hop = (VertexStepContract<?>) left.getSteps().get(2);
    return new Key(label(left), label(right), hop.getEdgeLabels()[0], property,
        settings, environment.edgeLabelVerification(), productivity);
  }

  @Nullable Operands checkOperands(TranslationEnvironment environment, TranslationSettings settings) {
    var schema = environment.session().getMetadata().getImmutableSchemaSnapshot();
    if (schema == null) {
      return null;
    }
    var leftRid = checkedRid(left, schema, settings.polymorphic());
    var rightRid = checkedRid(right, schema, settings.polymorphic());
    return leftRid == null || rightRid == null ? null : new Operands(leftRid, rightRid);
  }

  @Nullable GremlinToMatchTranslator.TranslationResult translate(
      Traversal.Admin<?, ?> root, TranslationEnvironment environment,
      TranslationSettings settings, Operands operands) {
    // Only the left order step consults productive keys. Its identifier tie-break has no property.
    // Supply just the captured rule for that property to the walker.
    Set<String> keys = switch (productivity) {
      case ABSENT -> null;
      case DECLARED_PRESENT -> Set.of(property);
      case WRAPPED -> Set.of();
    };
    var walkEnvironment = new TranslationEnvironment(environment.session(),
        environment.edgeLabelVerification(), keys, environment.references());
    var first = walk(left, operands.left(), root, walkEnvironment, settings);
    var second = walk(right, operands.right(), root, walkEnvironment, settings);
    if (first == null || second == null) {
      return null;
    }
    return GremlinToMatchTranslator.TranslationResult.multiPlan(List.of(first, second),
        DEDUP, OUTPUT, BoundaryOutputType.ELEMENT, Vertex.class,
        ResultShaping.NONE);
  }

  private static @Nullable RecordId checkedRid(Traversal.Admin<?, ?> arm, ImmutableSchema schema,
      boolean polymorphic) {
    var id = ((GraphStep<?, ?>) arm.getStartStep()).getIds()[0];
    var rid = new RecordId(id instanceof ChangeableRecordId changeable
        ? changeable.copy() : (RecordId) id);
    if (!rid.isPersistent()) {
      return null;
    }
    var name = label(arm);
    int collection = rid.getCollectionId();
    var owner = schema.getClassByCollectionId(collection);
    var target = schema.getClassInternal(name);
    // Native label predicates compare class names, not schema lookup names or aliases.
    if (owner == null || !owner.isVertexType() || target == null
        || !target.getName().equals(name)) {
      return null;
    }
    // The snapshot indexes inherited collections without walking the class hierarchy.
    var matches = polymorphic ? target.hasPolymorphicCollectionId(collection)
        : target.hasCollectionId(collection);
    return matches ? rid : null;
  }

  private static String label(Traversal.Admin<?, ?> arm) {
    var label = ((HasStep<?>) arm.getSteps().get(1)).getHasContainers().getFirst();
    return (String) label.getPredicate().getValue();
  }

  private static @Nullable GremlinToMatchTranslator.TranslationResult.ChildPlan walk(
      Traversal.Admin<?, ?> arm,
      RecordId rid, Traversal.Admin<?, ?> root, TranslationEnvironment environment,
      TranslationSettings settings) {
    // Walk a detached copy without the union's end marker. Keep the root settings for both arms.
    var copy = new DefaultGraphTraversal<>(root.getGraph().orElseThrow());
    copy.setStrategies(root.getStrategies());
    var steps = arm.getSteps();
    for (int i = 0; i < steps.size() - 1; i++) {
      copy.addStep(steps.get(i).clone());
    }
    var start = new RuntimeRidStartEligibility.EligibleStart(
        (GraphStep<?, ?>) copy.getStartStep(), null, rid);
    var child = GremlinStepWalker.production().walk(copy, GremlinStepWalker.NO_CHILD_SCOPE,
        settings.orderIncludesMissingKey(), settings.nullPlacements(), settings.polymorphic(), true,
        start, environment, null);
    if (child == null || child.inputs() == null || !child.cacheEligible()
        || !ResultShaping.NONE.equals(child.shaping())
        || !Map.of(0, rid).equals(child.inputParameters())) {
      return null;
    }
    // Change only the result column. The bound source keeps its original alias and local slot.
    var inputs = child.inputs().toBuilder()
        .returnAliases(List.of(MatchProjectionBuilder.columnAlias(OUTPUT))).build();
    return new GremlinToMatchTranslator.TranslationResult.ChildPlan(inputs, child.inputParameters(),
        true);
  }
}
