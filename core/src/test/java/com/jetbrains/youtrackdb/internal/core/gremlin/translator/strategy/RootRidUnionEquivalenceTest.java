package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.jetbrains.youtrackdb.api.config.OrderByNullsPlacement;
import com.jetbrains.youtrackdb.api.gremlin.tokens.YTDBQueryConfigParam;
import com.jetbrains.youtrackdb.internal.core.command.BasicCommandContext;
import com.jetbrains.youtrackdb.internal.core.db.record.record.DBRecord;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RecordHook;
import com.jetbrains.youtrackdb.internal.core.exception.SecurityException;
import com.jetbrains.youtrackdb.internal.core.gremlin.GraphBaseTest;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraph;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraphFactory;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBTransaction;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.MultiPlanMatchStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.step.sideeffect.YTDBGraphStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.optimization.YTDBGraphStepStrategy;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.optimization.YTDBOrderCollationStrategy;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.optimization.YTDBOrderNullsStrategy;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.optimization.YTDBOrderRidTieBreakStrategy;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.optimization.YTDBStandardOrderSemanticsStrategy;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.metadata.security.Role;
import com.jetbrains.youtrackdb.internal.core.metadata.security.Rule;
import com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.RuntimeRidStartPlanningException;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.RuntimeRidStartStep;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.apache.tinkerpop.gremlin.process.traversal.Order;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversalSource;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__;
import org.apache.tinkerpop.gremlin.process.traversal.step.branch.UnionStep;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.optimization.ProductiveByStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.verification.LambdaRestrictionStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.verification.VerificationException;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.structure.util.GraphFactory;
import org.junit.Test;

public class RootRidUnionEquivalenceTest extends GraphBaseTest {

  @Test
  public void sortsOnlyTheLeftArmAndKeepsTheFirstFullIdentifier() {
    var user = graph.addVertex(T.label, "JPUser");
    var empty = graph.addVertex(T.label, "JPUser");
    var a = group(20);
    var b = group(20);
    var right = group(1);
    var missingKey = graph.addVertex(T.label, "JPBaseUserGroup");
    user.addEdge("groups_link", b);
    user.addEdge("groups_link", a);
    user.addEdge("groups_link", b);
    user.addEdge("groups_link", missingKey);
    graph.tx().commit();

    var sorted = ((RID) a.id()).compareTo((RID) b.id()) < 0 ? List.of(a.id(), b.id())
        : List.of(b.id(), a.id());
    parity(graph.traversal(), user.id(), right.id(), true,
        missingKey.id(), sorted.getFirst(), sorted.getLast(), right.id());
    parity(graph.traversal(), user.id(), a.id(), true,
        missingKey.id(), sorted.getFirst(), sorted.getLast());
    parity(graph.traversal(), empty.id(), right.id(), true, right.id());
    var rightRid = (RID) right.id();
    var missingRight = new RecordId(rightRid.getCollectionId(), rightRid.getCollectionPosition()
        + 100);
    parity(graph.traversal(), user.id(), missingRight, true,
        missingKey.id(), sorted.getFirst(), sorted.getLast());
  }

  @Test
  public void ordersDistinctLeftKeysBeforeConsideringRecordIdentifiers() {
    var user = graph.addVertex(T.label, "JPUser");
    var a = group(10);
    var b = group(20);
    var right = group(30);
    user.addEdge("groups_link", a);
    user.addEdge("groups_link", b);
    graph.tx().commit();

    var low = ((RID) a.id()).compareTo((RID) b.id()) < 0 ? a : b;
    var high = low == a ? b : a;
    graph.vertices(low.id()).next().property("localEntityId", 100);
    graph.tx().commit();
    parity(graph.traversal(), user.id(), right.id(), true, high.id(), low.id(), right.id());
  }

  @Test
  public void translatesBothAscendingIdTieBreakSpellingsButKeepsDescendingNative() {
    var user = graph.addVertex(T.label, "JPUser");
    var a = group(10);
    var b = group(10);
    var c = group(10);
    var right = group(30);
    user.addEdge("groups_link", c);
    user.addEdge("groups_link", b);
    user.addEdge("groups_link", a);
    graph.tx().commit();

    var linked = List.of(a, b, c).stream().map(v -> (RID) v.id()).sorted().toList();
    var low = linked.getFirst();
    var middle = linked.get(1);
    var high = linked.getLast();
    // The property puts the lowest identifier last. The other two groups tie.
    graph.vertices(low).next().property("localEntityId", 20);
    graph.tx().commit();

    var source = graph.traversal();
    parity(source, s -> s.union(left(user.id(), "JPUser").by(T.id), right(right.id())).dedup(),
        true, middle, high, low, right.id());
    parity(source, s -> s.union(left(user.id(), "JPUser").by(T.id, Order.asc), right(right.id()))
        .dedup(), true, middle, high, low, right.id());
    parity(source, s -> s.union(left(user.id(), "JPUser").by(T.id, Order.desc), right(right.id()))
        .dedup(), false, high, middle, low, right.id());
  }

  @Test
  public void reusesBothPlansWhenTheTwoOperandsExchangeRoles() {
    var a = group(1);
    var b = group(2);
    var x = group(3);
    var y = group(4);
    a.addEdge("groups_link", x);
    b.addEdge("groups_link", y);
    graph.tx().commit();

    var builds = new AtomicInteger();
    var cache = GremlinPlanCache.instance(session);
    cache.beforeUncachedPlanning = (inputs, context) -> builds.incrementAndGet();
    Function<GraphTraversalSource, GraphTraversal<?, Vertex>> first =
        source -> source.union(left(a.id(), "JPBaseUserGroup"), right(b.id())).dedup();
    Function<GraphTraversalSource, GraphTraversal<?, Vertex>> second =
        source -> source.union(left(b.id(), "JPBaseUserGroup"), right(a.id())).dedup();
    try {
      parity(graph.traversal(), first, true, x.id(), b.id());
      assertThat(builds.get()).isEqualTo(2);
      parity(graph.traversal(), second, true, y.id(), a.id());
      assertThat(builds.get()).isEqualTo(2);
    } finally {
      cache.beforeUncachedPlanning = null;
    }
  }

  @Test
  public void currentTransactionAddsAndRemovesRowsButDoesNotBindTemporaryStarts() {
    var user = graph.addVertex(T.label, "JPUser");
    var deleted = group(11);
    var right = group(22);
    user.addEdge("groups_link", deleted);
    graph.tx().commit();
    parity(graph.traversal(), user.id(), right.id(), true, deleted.id(), right.id());

    var temporary = group(10);
    var activeUser = graph.vertices(user.id()).next();
    activeUser.addEdge("groups_link", temporary);
    graph.vertices(deleted.id()).next().remove();
    parity(graph.traversal(), user.id(), right.id(), true, temporary.id(), right.id());
    parity(graph.traversal(), user.id(), temporary.id(), false, temporary.id());
    graph.vertices(right.id()).next().remove();
    parity(graph.traversal(), user.id(), right.id(), true, temporary.id());
    graph.vertices(user.id()).next().remove();
    parity(graph.traversal(), user.id(), right.id(), true);
  }

  @Test
  public void subclassStartsUseTheCurrentPolymorphismSetting() {
    var user = graph.addVertex(T.label, "JPUser");
    var group = group(5);
    user.addEdge("groups_link", group);
    graph.tx().commit();
    session.executeInTx(transaction -> session.getSchema().createClass("DerivedGroup",
        session.getSchema().getClass("JPBaseUserGroup")));
    var sub = graph.addVertex(T.label, "DerivedGroup");
    graph.tx().commit();

    parity(graph.traversal().with(YTDBQueryConfigParam.polymorphicQuery, true),
        user.id(), sub.id(), true, group.id(), sub.id());
    parity(graph.traversal().with(YTDBQueryConfigParam.polymorphicQuery, false),
        user.id(), sub.id(), false, group.id());
  }

  @Test
  public void wrongClassAndNonvertexStartsKeepNativeLabelAndErrorSemantics() {
    var user = graph.addVertex(T.label, "JPUser");
    var target = group(1);
    var edge = user.addEdge("groups_link", target);
    graph.tx().commit();
    parity(graph.traversal(), target.id(), target.id(), false, target.id());
    parity(graph.traversal(), user.id(), user.id(), false, target.id());
    var source = graph.traversal();
    assertRoute(source.union(left(user.id(), "JPUser"),
        __.V(target.id()).hasLabel("NoSuchGroup")).dedup(), false);
    assertRoute(source.union(left(user.id(), "JPUser"),
        __.V(target.id()).hasLabel("jpbaseusergroup")).dedup(), false);
    // No class owns the collection of this persistent identifier.
    assertRoute(query(source, user.id(), new RecordId(30_000, 0)), false);

    var withStrategy = query(graph.traversal(), user.id(), edge.id());
    var nativeQuery = query(nativeSource(graph.traversal()), user.id(), edge.id());
    assertRoute(withStrategy, false);
    assertRoute(nativeQuery, false);
    var actual = withStrategy.asAdmin();
    var nativeRun = nativeQuery.asAdmin();
    assertThat(actual.next().id()).isEqualTo(target.id());
    assertThat(nativeRun.next().id()).isEqualTo(target.id());
    var expected = catchThrowable(nativeRun::hasNext);
    assertThat(expected).isNotNull();
    assertThat(catchThrowable(actual::hasNext))
        .isExactlyInstanceOf(expected.getClass()).hasMessage(expected.getMessage());
  }

  @Test
  public void otherUnionFormsStayNativeWithoutShapeExtractionOrPlanning() {
    var user = graph.addVertex(T.label, "JPUser");
    var group = group(1);
    user.addEdge("groups_link", group);
    graph.tx().commit();
    var u = user.id();
    var g = group.id();
    var cache = GremlinPlanCache.instance(session);
    var builds = new AtomicInteger();
    cache.beforeUncachedPlanning = (inputs, context) -> builds.incrementAndGet();
    var strategy = GremlinToMatchStrategy.withTranslationCache(true);
    var extractions = new AtomicInteger();
    strategy.extractionObserver = extraction -> extractions.incrementAndGet();
    try {
      var source = nativeSource(graph.traversal()).withStrategies(strategy);
      var refused = List.of(
          source.union(left(u, "JPUser"), right(g), right(g)).dedup(),
          source.union(__.V(u).hasLabel("JPUser").out("groups_link"), right(g)).dedup(),
          source.union(__.V(u).hasLabel("JPUser").out("groups_link")
              .order().by("localEntityId", Order.desc), right(g)).dedup(),
          source.union(left(u, "JPUser").has("localEntityId", 1), right(g)).dedup(),
          source.union(left(u, "JPUser").limit(1), right(g)).dedup(),
          source.union(left(u, "JPUser").union(__.identity(), __.identity()), right(g)).dedup(),
          source.union(left(u, "JPUser"), right(g)).dedup().by(T.id),
          source.union(left(u, "JPUser"), right(g)).dedup().limit(2),
          source.union(left(u, "JPUser"), __.V(g).has("localEntityId", 1)).dedup(),
          source.union(left(u, "JPUser"), __.V(g, u).hasLabel("JPBaseUserGroup")).dedup(),
          source.union(left(u, "JPUser"), right(g.toString())).dedup(),
          source.union(__.V(u).hasLabel("JPUser").in("groups_link")
              .order().by("localEntityId", Order.asc), right(g)).dedup(),
          source.union(__.V(u).hasLabel("JPUser").out()
              .order().by("localEntityId", Order.asc), right(g)).dedup(),
          query(source.withoutStrategies(YTDBOrderRidTieBreakStrategy.class), u, g));
      for (var traversal : refused) {
        assertRoute(traversal, false);
      }
      assertThat(extractions.get()).isZero();
      assertThat(builds.get()).isZero();
    } finally {
      cache.beforeUncachedPlanning = null;
    }
  }

  @Test
  public void disabledBoundStartsKeepBothBranchesNative() {
    var user = graph.addVertex(T.label, "JPUser");
    var target = group(1);
    user.addEdge("groups_link", target);
    graph.tx().commit();
    var cache = GremlinPlanCache.instance(session);
    cache.setRuntimeRidStartEnabled(false);
    try {
      parity(graph.traversal(), user.id(), target.id(), false, target.id());
    } finally {
      cache.setRuntimeRidStartEnabled(true);
    }
  }

  @Test
  public void secondPlanningRefusalReleasesThePrivateLeftPlanAndKeepsTheWholeUnion() {
    var user = graph.addVertex(T.label, "JPUser");
    var group = group(1);
    user.addEdge("groups_link", group);
    graph.tx().commit();
    var leftPlan = mock(InternalExecutionPlan.class);
    var builds = new AtomicInteger();
    var strategy = new GremlinToMatchStrategy(GremlinToMatchTranslator::translate,
        (db, child, scope) -> {
          if (builds.incrementAndGet() == 1) {
            when(leftPlan.getContext()).thenReturn(new BasicCommandContext(db));
            return new GremlinPlanCache.Entry<>(leftPlan, scope.generation);
          }
          throw new RuntimeRidStartPlanningException("right branch planning refused");
        });
    var source = nativeSource(graph.traversal()).withStrategies(strategy);
    parity(source, user.id(), group.id(), false, group.id());
    assertThat(builds.get()).isEqualTo(2);
    verify(leftPlan).close();
  }

  @Test
  public void generationChangeBetweenBuildsPreventsHandoverAndClosesBothCopies() {
    var user = graph.addVertex(T.label, "JPUser");
    var group = group(1);
    user.addEdge("groups_link", group);
    graph.tx().commit();
    var left = mock(InternalExecutionPlan.class);
    var right = mock(InternalExecutionPlan.class);
    var builds = new AtomicInteger();
    var strategy = new GremlinToMatchStrategy(GremlinToMatchTranslator::translate,
        (db, child, scope) -> {
          var plan = builds.incrementAndGet() == 1 ? left : right;
          when(plan.getContext()).thenReturn(new BasicCommandContext(db));
          if (plan == right) {
            GremlinPlanCache.instance(db).invalidate();
          }
          return new GremlinPlanCache.Entry<>(plan, scope.generation);
        });
    parity(nativeSource(graph.traversal()).withStrategies(strategy),
        user.id(), group.id(), false, group.id());
    assertThat(builds.get()).isEqualTo(2);
    verify(left).close();
    verify(right).close();
  }

  @Test
  public void lambdaRestrictionStillVerifiesTheOrderBeforeIteration() {
    var user = graph.addVertex(T.label, "JPUser");
    var linked = graph.addVertex(T.label, "JPBaseUserGroup", "lambdaRank", 1);
    var right = group(2);
    user.addEdge("groups_link", linked);
    graph.tx().commit();

    var source = graph.traversal().withStrategies(LambdaRestrictionStrategy.instance())
        .withoutStrategies(ProductiveByStrategy.class);
    var nativeQuery = sortedUnion(nativeSource(source), user.id(), right.id(), "lambdaRank");
    var expected = catchThrowable(nativeQuery.asAdmin()::applyStrategies);
    assertThat(expected).isInstanceOf(VerificationException.class);
    var actual = sortedUnion(source, user.id(), right.id(), "lambdaRank");
    assertThat(catchThrowable(actual.asAdmin()::applyStrategies))
        .isExactlyInstanceOf(expected.getClass()).hasMessage(expected.getMessage());
    assertThat(actual.asAdmin().getStartStep()).isInstanceOf(UnionStep.class);
  }

  @Test
  public void metadataSortKeyStaysAbsentAndTheWholeUnionStaysNative() {
    var user = graph.addVertex(T.label, "JPUser");
    var a = group(1);
    var b = group(2);
    var right = group(3);
    user.addEdge("groups_link", a);
    user.addEdge("groups_link", b);
    graph.tx().commit();
    var low = ((RID) a.id()).compareTo((RID) b.id()) < 0 ? a : b;
    var high = low == a ? b : a;
    graph.vertices(low.id()).next().property("localEntityId", 42);
    graph.tx().commit();
    var tx = (YTDBTransaction) graph.tx();
    tx.readWrite();
    tx.getDatabaseSession().getLocalCache().clear();

    var source = graph.traversal().with(YTDBQueryConfigParam.orderIncludesMissingKey, true);
    assertNativeParity(source, s -> sortedUnion(s, user.id(), right.id(), "@version"),
        low.id(), high.id(), right.id());
  }

  @Test
  public void withoutGraphStepFoldingTheConcreteLabelStillRejectsSubclassStarts() {
    var user = graph.addVertex(T.label, "JPUser");
    group(1);
    graph.tx().commit();
    session.executeInTx(transaction -> session.getSchema().createClass("DerivedGroup",
        session.getSchema().getClass("JPBaseUserGroup")));
    var sub = graph.addVertex(T.label, "DerivedGroup");
    graph.tx().commit();

    var source = graph.traversal().withoutStrategies(YTDBGraphStepStrategy.class)
        .with(YTDBQueryConfigParam.polymorphicQuery, true);
    assertNativeParity(source, s -> query(s, user.id(), sub.id()));
  }

  @Test
  public void withoutNullPlacementStrategyTheUnionKeepsNativeMissingKeyOrder() {
    var user = graph.addVertex(T.label, "JPUser");
    var missing = graph.addVertex(T.label, "JPBaseUserGroup");
    var keyed = group(1);
    var right = group(2);
    user.addEdge("groups_link", missing);
    user.addEdge("groups_link", keyed);
    graph.tx().commit();

    var source = graph.traversal().withoutStrategies(YTDBOrderNullsStrategy.class)
        .with(YTDBQueryConfigParam.orderIncludesMissingKey, true)
        .with(YTDBQueryConfigParam.orderByNullsPlacementAsc, OrderByNullsPlacement.LAST);
    assertNativeParity(source, s -> query(s, user.id(), right.id()),
        missing.id(), keyed.id(), right.id());
  }

  @Test
  public void missingOrderStrategiesKeepTheWholeUnionNative() {
    var user = graph.addVertex(T.label, "JPUser");
    var linked = group(1);
    var right = group(2);
    user.addEdge("groups_link", linked);
    graph.tx().commit();

    var source = graph.traversal();
    parity(source.withoutStrategies(YTDBStandardOrderSemanticsStrategy.class),
        user.id(), right.id(), false, linked.id(), right.id());
    parity(source.withoutStrategies(YTDBOrderCollationStrategy.class),
        user.id(), right.id(), false, linked.id(), right.id());
  }

  @Test
  public void reportsCleanupFailureAndStillExecutesTheWholeUnionNatively() {
    var user = graph.addVertex(T.label, "JPUser");
    var group = group(1);
    user.addEdge("groups_link", group);
    graph.tx().commit();
    var leftPlan = mock(InternalExecutionPlan.class);
    doThrow(new IllegalStateException("left close failed")).when(leftPlan).close();
    var builds = new AtomicInteger();
    var strategy = new GremlinToMatchStrategy(GremlinToMatchTranslator::translate,
        (db, child, scope) -> {
          if (builds.incrementAndGet() == 1) {
            when(leftPlan.getContext()).thenReturn(new BasicCommandContext(db));
            return new GremlinPlanCache.Entry<>(leftPlan, scope.generation);
          }
          throw new RuntimeRidStartPlanningException("right branch planning refused");
        });
    var metrics = GremlinTranslationMetrics.of(session);
    var errors = metrics.getErrors();

    parity(nativeSource(graph.traversal()).withStrategies(strategy),
        user.id(), group.id(), false, group.id());
    assertThat(builds.get()).isEqualTo(2);
    verify(leftPlan).close();
    assertThat(metrics.getErrors()).isEqualTo(errors + 1);
  }

  @Test
  public void strategyApplicationDoesNotReadEitherColdOperand() {
    var user = graph.addVertex(T.label, "JPUser");
    var right = group(1);
    graph.tx().commit();

    var userId = new RecordId((RID) user.id());
    var rightId = new RecordId((RID) right.id());
    var tx = (YTDBTransaction) graph.tx();
    tx.readWrite();
    var db = tx.getDatabaseSession();
    db.getLocalCache().clear();
    assertThat(db.getLocalCache().findRecord(userId)).isNull();
    assertThat(db.getLocalCache().findRecord(rightId)).isNull();
    var leftReads = new AtomicInteger();
    var rightReads = new AtomicInteger();
    RecordHook hook = new RecordHook() {
      @Override
      public void onUnregister() {
      }

      @Override
      public void onTrigger(TYPE type, DBRecord record) {
        if (type == TYPE.READ && userId.equals(record.getIdentity())) {
          leftReads.incrementAndGet();
        }
        if (type == TYPE.READ && rightId.equals(record.getIdentity())) {
          rightReads.incrementAndGet();
        }
      }
    };
    db.registerHook(hook);
    try {
      var traversal = query(graph.traversal(), userId, rightId);
      assertRoute(traversal, true);
      assertThat(leftReads.get()).isZero();
      assertThat(rightReads.get()).isZero();
      assertThat(ids(traversal)).containsExactly(rightId);
      assertThat(leftReads.get()).isPositive();
      assertThat(rightReads.get()).isPositive();
    } finally {
      db.unregisterHook(hook);
    }
  }

  @Test
  public void readerGetsTheLeftRowBeforeTheSameRightCollectionDenialOnBothRoutes()
      throws Exception {
    var operands = restrictedRightOperand(true);
    try (var reader = readerGraph()) {
      var expected = rightCollectionDenial(reader, operands, false);
      assertThat(expected).isInstanceOf(SecurityException.class);
      assertThat(rightCollectionDenial(reader, operands, true))
          .isExactlyInstanceOf(expected.getClass()).hasMessage(expected.getMessage());
    }
  }

  @Test
  public void readerGetsOnlyTheLeftRowWhenTheRightRecordIsHidden() throws Exception {
    var operands = restrictedRightOperand(false);
    try (var reader = readerGraph()) {
      var source = reader.traversal();
      parity(source, s -> restrictedRightQuery(s, operands), true, operands.linked());
    }
  }

  private Throwable rightCollectionDenial(YTDBGraph reader, RestrictedRight operands,
      boolean translated) {
    var tx = (YTDBTransaction) reader.tx();
    tx.readWrite();
    tx.getDatabaseSession().getLocalCache().clear();
    var source = reader.traversal();
    var query = restrictedRightQuery(translated ? source : nativeSource(source), operands);
    try {
      assertRoute(query, translated);
      assertThat(query.next().id()).isEqualTo(operands.linked());
      return catchThrowable(query::hasNext);
    } finally {
      tx.rollback();
    }
  }

  private record RestrictedRight(Object user, Object linked, Object right) {
  }

  private RestrictedRight restrictedRightOperand(boolean denyCollection) {
    var user = graph.addVertex(T.label, "JPUser");
    var linked = group(1);
    var right = graph.addVertex(T.label, "RestrictedRight", "name", "hidden");
    user.addEdge("groups_link", linked);
    graph.tx().commit();
    var rightId = new RecordId((RID) right.id());
    session.executeInTx(transaction -> {
      var security = session.getSharedContext().getSecurity();
      var reader = security.getRole(session, "reader");
      if (denyCollection) {
        var name = session.getCollectionNameById(rightId.getCollectionId());
        reader.grant(session, Rule.ResourceGeneric.COLLECTION, name, Role.PERMISSION_NONE);
        reader.revoke(session, Rule.ResourceGeneric.COLLECTION, name, Role.PERMISSION_READ);
        reader.save(session);
      } else {
        var policy = security.createSecurityPolicy(session, "rightRowRead");
        policy.setActive(true);
        policy.setReadRule("name = 'visible'");
        security.saveSecurityPolicy(session, policy);
        security.setSecurityPolicy(session, reader, "database.class.RestrictedRight", policy);
      }
    });
    return new RestrictedRight(user.id(), linked.id(), rightId);
  }

  private YTDBGraph readerGraph() {
    var config = getBaseConfiguration();
    config.setProperty(YTDBGraphFactory.CONFIG_USER_NAME, readerUser);
    config.setProperty(YTDBGraphFactory.CONFIG_USER_PWD, readerPassword);
    config.setProperty(YTDBGraphFactory.CONFIG_CREATE_IF_NOT_EXISTS, false);
    return (YTDBGraph) GraphFactory.open(config);
  }

  private static GraphTraversal<?, Vertex> restrictedRightQuery(GraphTraversalSource source,
      RestrictedRight operands) {
    return source.union(left(operands.user(), "JPUser"),
        __.V(operands.right()).hasLabel("RestrictedRight")).dedup();
  }

  private static GraphTraversal<?, Vertex> sortedUnion(GraphTraversalSource source, Object a,
      Object b, String property) {
    return source.union(__.V(a).hasLabel("JPUser").out("groups_link")
        .order().by(property, Order.asc), right(b)).dedup();
  }

  private static void assertNativeParity(GraphTraversalSource source,
      Function<GraphTraversalSource, GraphTraversal<?, Vertex>> make, Object... expected) {
    var nativeQuery = make.apply(nativeSource(source));
    var actual = make.apply(source);
    nativeQuery.asAdmin().applyStrategies();
    actual.asAdmin().applyStrategies();
    assertThat(nativeQuery.asAdmin().getStartStep()).isInstanceOf(UnionStep.class);
    assertThat(ids(nativeQuery)).containsExactly(expected);
    assertThat(ids(actual)).containsExactly(expected);
    assertThat(actual.asAdmin().getStartStep()).isInstanceOf(UnionStep.class);
  }

  private Vertex group(int key) {
    return graph.addVertex(T.label, "JPBaseUserGroup", "localEntityId", key);
  }

  private static GraphTraversal<?, Vertex> left(Object rid, String label) {
    return __.V(rid).hasLabel(label).out("groups_link").order().by("localEntityId", Order.asc);
  }

  private static GraphTraversal<?, Vertex> right(Object rid) {
    return __.V(rid).hasLabel("JPBaseUserGroup");
  }

  private static GraphTraversal<?, Vertex> query(GraphTraversalSource source, Object a, Object b) {
    return source.union(left(a, "JPUser"), right(b)).dedup();
  }

  private static GraphTraversalSource nativeSource(GraphTraversalSource source) {
    return source.withoutStrategies(GremlinToMatchStrategy.class);
  }

  private static void parity(GraphTraversalSource source, Object a, Object b, boolean translated,
      Object... expected) {
    parity(source, s -> query(s, a, b), translated, expected);
  }

  private static void parity(GraphTraversalSource source,
      Function<GraphTraversalSource, GraphTraversal<?, Vertex>> make, boolean translated,
      Object... expected) {
    var actual = make.apply(source);
    var nativeSource = nativeSource(source);
    assertThat(nativeSource.getStrategies().getStrategy(GremlinToMatchStrategy.class)).isEmpty();
    var nativeQuery = make.apply(nativeSource);
    assertRoute(actual, translated);
    assertRoute(nativeQuery, false);
    var nativeIds = ids(nativeQuery);
    assertThat(nativeIds).containsExactly(expected);
    assertThat(ids(actual)).containsExactlyElementsOf(nativeIds);
  }

  private static List<Object> ids(GraphTraversal<?, Vertex> traversal) {
    return traversal.toList().stream().map(vertex -> (Object) vertex.id()).toList();
  }

  private static void assertRoute(GraphTraversal<?, ?> traversal, boolean translated) {
    var admin = traversal.asAdmin();
    admin.applyStrategies();
    if (!translated) {
      assertThat(admin.getStartStep()).isInstanceOf(UnionStep.class);
      var union = (UnionStep<?, ?>) admin.getStartStep();
      assertThat(union.getGlobalChildren())
          .allSatisfy(child -> assertThat(child.getStartStep()).isInstanceOf(YTDBGraphStep.class));
      return;
    }
    assertThat(admin.getStartStep()).isInstanceOf(MultiPlanMatchStep.class);
    var boundary = (MultiPlanMatchStep<?, ?>) admin.getStartStep();
    assertThat(boundary.getPlans()).hasSize(2)
        .allSatisfy(plan -> assertThat(plan.getSteps()).anySatisfy(
            step -> assertThat(step).isInstanceOf(RuntimeRidStartStep.class)));
  }
}
