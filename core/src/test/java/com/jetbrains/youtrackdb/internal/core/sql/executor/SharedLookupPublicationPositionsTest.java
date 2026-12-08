package com.jetbrains.youtrackdb.internal.core.sql.executor;

import static net.bytebuddy.matcher.ElementMatchers.isAbstract;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import com.jetbrains.youtrackdb.internal.BaseMemoryInternalDatabase;
import com.jetbrains.youtrackdb.internal.SequentialTest;
import com.jetbrains.youtrackdb.internal.core.command.BasicCommandContext;
import com.jetbrains.youtrackdb.internal.core.index.Index;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass;
import com.jetbrains.youtrackdb.internal.core.sql.SQLEngine;
import com.jetbrains.youtrackdb.internal.core.sql.parser.LocalResultSet;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLAndBlock;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLBinaryCondition;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLBooleanExpression;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLIdentifier;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLLimit;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLOrBlock;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLSelectStatement;
import com.jetbrains.youtrackdb.internal.core.sql.parser.SimpleNode;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.dynamic.scaffold.subclass.ConstructorStrategy;
import net.bytebuddy.implementation.StubMethod;
import org.junit.Test;
import org.junit.experimental.categories.Category;
import org.objenesis.ObjenesisStd;

@Category(SequentialTest.class)
public class SharedLookupPublicationPositionsTest extends BaseMemoryInternalDatabase {

  private static final ObjenesisStd INSTANCES = new ObjenesisStd();

  // These receivers never execute. Generate inert subclasses without changing the mock maker
  // used by other tests in the same JVM.
  private static final ClassValue<Class<?>> SUBCLASSES = new ClassValue<>() {
    @Override
    protected Class<?> computeValue(Class<?> type) {
      return new ByteBuddy().subclass(type, ConstructorStrategy.Default.NO_CONSTRUCTORS)
          .method(isAbstract()).intercept(StubMethod.INSTANCE)
          .make().load(type.getClassLoader()).getLoaded();
    }
  };

  private enum Policy {
    REJECT, PRESERVE, NORMALIZE, OUTSIDE, DERIVED
  }

  private interface Slot {

    Object read(Object root) throws ReflectiveOperationException;
  }

  @Test
  public void eachPlannedPositionHasOneCheckedCopyPolicy() throws Exception {
    var otherClass = "Other PositionRow";
    for (var name : List.of("PositionRow", otherClass)) {
      var type = session.getMetadata().getSchema().createClass(name);
      type.createProperty("code", PropertyType.STRING);
      var indexName = name.equals("PositionRow") ? "PositionRow.code" : "OtherPositionRow.code";
      type.createIndex(indexName, SchemaClass.INDEX_TYPE.UNIQUE, "code");
    }
    var schema = session.getMetadata().getSchema();
    schema.createClass("PositionChild", schema.getClass(otherClass));
    var conditionReader = SQLSelectStatement.class.getDeclaredMethod("lookupCondition");
    conditionReader.setAccessible(true);
    session.begin();
    session.newEntity("PositionRow").setProperty("code", "a");
    session.newEntity("PositionChild").setProperty("code", "a");
    session.commit();
    session.begin();
    var counts = new int[Policy.values().length];
    var witnesses = new HashMap<String, Set<Object>>();
    var preserved = new ArrayList<PreservedPosition>();
    for (var tail : List.of(
        "PositionRow WHERE code = 'a'",
        "PositionRow WHERE code = :code LIMIT 1",
        "PositionRow WHERE code = ? LIMIT :n",
        "`PositionRow` WHERE code = 'a' LIMIT :`limit\\u005cu0041`",
        "PositionRow WHERE code = ? LIMIT ?",
        "PositionRow WHERE code = :code LIMIT ?",
        "`Other PositionRow` WHERE code = 'a' LIMIT ?",
        "`Other PositionRow` WHERE code = 'a' LIMIT 2L")) {
      var sql = "SELECT FROM " + tail;
      var statement = (SQLSelectStatement) SQLEngine.parse(sql, session);
      var ctx = new BasicCommandContext();
      ctx.setDatabaseSession(session);
      ctx.setInputParameters(
          Map.of("code", "a", "n", 1, 0, tail.contains("= 'a'") ? 1 : "a", 1, 1));
      var plan = (SelectExecutionPlan) new SelectExecutionPlanner(statement)
          .createExecutionPlan(ctx, false, false);
      var fixture = new Fixture(plan, statement, ctx, conditionReader);
      assertNotNull(sql, fixture.bind(plan));
      statement.createExecutionPlan(ctx, false).close();
      var warm = statement.createExecutionPlan(ctx, false);
      try (var rows = new LocalResultSet(session, warm)) {
        assertEquals(sql, SharedLookupPlan.class, warm.getClass());
        assertEquals(sql, List.of("a"), rows.toList().stream()
            .map(row -> row.<String>getProperty("code")).toList());
      }
      separatePredicates(plan);
      assertNotNull(sql, fixture.bind(plan));
      counts[Policy.REJECT.ordinal()]++;
      assertNull(fixture.bind((SelectExecutionPlan) subclassWithFields(plan)));
      visit(fixture, root -> root, plan, "plan", counts, preserved);
      visit(fixture, root -> root, warm, "run", counts, preserved);
      countSharedSourcePositions(warm, counts);
    }
    for (var position : preserved) {
      witnesses.computeIfAbsent(position.key, key -> new HashSet<>()).add(position.value);
    }
    for (var position : preserved) {
      var values = witnesses.get(position.key);
      var alternative = values.stream().filter(value -> !position.value.equals(value))
          .findFirst()
          .orElseThrow(() -> new AssertionError("Missing SQL witness: " + position.key));
      position.check(alternative);
    }
    session.rollback();
    assertEquals("Classified and reject positions", List.of(3887, 1570),
        List.of(Arrays.stream(counts).sum(), counts[Policy.REJECT.ordinal()]));
  }

  private static void countSharedSourcePositions(InternalExecutionPlan run, int[] counts)
      throws ReflectiveOperationException {
    var field = SharedLookupPlan.class.getDeclaredField("template");
    field.setAccessible(true);
    var scan = ((SelectExecutionPlan) field.get(run)).steps.getFirst();
    assertEquals(FetchFromIndexStep.SharedEqualityStep.class, scan.getClass());
    for (var derived : scan.getClass().getDeclaredFields()) {
      var key = scan.getClass().getSimpleName() + "." + derived.getName();
      var policy = policy(key, "run.template.steps[0]");
      assertEquals(Policy.DERIVED, policy);
      counts[policy.ordinal()]++;
    }
  }

  private record Fixture(SelectExecutionPlan plan, SQLSelectStatement source,
      BasicCommandContext ctx, Method reader) {

    InternalExecutionPlan bind(SelectExecutionPlan candidate) throws Exception {
      var equality = (SQLBinaryCondition) reader.invoke(source);
      if (equality == null) {
        return null;
      }
      var target = source.getTarget().getItem().getIdentifier();
      var binder = SharedLookupPlan.prepare(candidate, target, "code", equality, source.getLimit());
      return binder == null ? null : binder.apply(ctx);
    }
  }

  private record PreservedPosition(Fixture fixture, Object owner, Field field, Slot slot,
      String path, String key, Object value) {

    void check(Object alternative) throws Exception {
      // Verify parity on the SQL-built value even when it cannot vary independently.
      probe(fixture, owner, field, slot, path, Policy.PRESERVE, value);
      switch (key) {
        case "GetValueFromIndexEntryStep.filterCollectionIds" -> {
          probe(fixture, owner, field, slot, path, Policy.REJECT, alternative);
          probe(fixture, owner, field, slot, path, Policy.REJECT, null);
          probe(fixture, owner, field, slot, path, Policy.REJECT, new IntArrayList());
          probe(fixture, owner, field, slot, path, Policy.REJECT, new IntArrayList() {
            @Override
            public int[] toIntArray() {
              throw new AssertionError("Check the list class before reading it");
            }
          });
        }
        case "SQLNamedParameter.paramNumber", "SQLPositionalParameter.paramNumber" -> {
          // Each slot has another SQL witness. The positional slot can also be in use by
          // WHERE in this fixture, so execution parity uses each witness's own bindings.
        }
        case "SQLNamedParameter.paramName" -> {
          probe(fixture, owner, field, slot, path, Policy.REJECT, null);
          probe(fixture, owner, field, slot, path, Policy.REJECT, "a b");
          probe(fixture, owner, field, slot, path, Policy.PRESERVE, alternative);
        }
        case "SQLIdentifier.quoted" -> {
          var id = (SQLIdentifier) owner;
          var policy = id.getStringValue().contains(" ") ? Policy.REJECT : Policy.PRESERVE;
          probe(fixture, owner, field, slot, path, policy, alternative);
        }
        case "SQLInteger.value" -> probe(fixture, owner, field, slot, path, Policy.PRESERVE,
            alternative);
        default -> throw new AssertionError("Missing PRESERVE probe: " + key);
      }
    }
  }

  // A condition can appear in several roles in the original graph. Give each role its own
  // predicate so that a bad occurrence cannot be masked by another rejection.
  private static void separatePredicates(SelectExecutionPlan plan) {
    var scan = (FetchFromIndexStep) plan.steps.getFirst();
    var desc = scan.getDesc();
    scan.desc = new IndexSearchDescriptor(desc.getIndex(), detached(desc.getKeyCondition()), null,
        detached(desc.getRemainingCondition()));
    var where = ((FilterStep) plan.steps.get(2)).getWhereClause();
    where.setBaseExpression(detached(where.getBaseExpression()));
  }

  private static SQLBooleanExpression detached(SQLBooleanExpression expression) {
    return switch (expression) {
      case SQLBinaryCondition equality -> SQLSelectStatement.copyLookupEquality(equality);
      case SQLAndBlock and -> {
        var copy = new SQLAndBlock(-1);
        copy.addSubBlock(detached(and.getSubBlocks().getFirst()));
        yield copy;
      }
      case SQLOrBlock or -> {
        var copy = new SQLOrBlock(-1);
        copy.addSubBlock(detached(or.getSubBlocks().getFirst()));
        yield copy;
      }
      default -> throw new AssertionError(expression);
    };
  }

  private static void visit(Fixture fixture, Slot parent, Object object, String path,
      int[] counts, List<PreservedPosition> preserved) throws Exception {
    // The plan traversal already classifies the inherited fields.
    var stop = object instanceof SharedLookupPlan ? SelectExecutionPlan.class : Object.class;
    for (var owner = object.getClass(); owner != stop; owner = owner.getSuperclass()) {
      for (var field : owner.getDeclaredFields()) {
        if (Modifier.isStatic(field.getModifiers())) {
          continue;
        }
        field.setAccessible(true);
        var at = path + "." + field.getName();
        Slot slot = root -> field.get(parent.read(root));
        var value = field.get(object);
        var key = owner.getSimpleName() + "." + field.getName();
        var policy = policy(key, path);
        counts[policy.ordinal()]++;
        switch (policy) {
          case REJECT -> {
            if (key.equals("SelectExecutionPlan.steps")
                || key.equals("SQLOrBlock.subBlocks") || key.equals("SQLAndBlock.subBlocks")) {
              probe(fixture, object, field, slot, at, policy, List.of());
              var entries = (List<?>) value;
              for (int i = 0; i < entries.size(); i++) {
                int index = i;
                var child = entries.get(i);
                var childPath = at + "[" + i + "]";
                counts[Policy.REJECT.ordinal()]++;
                if (key.equals("SelectExecutionPlan.steps")) {
                  probeStepSubclass(fixture, i, childPath);
                } else {
                  var changed = new ArrayList<Object>(entries);
                  changed.set(i, Modifier.isFinal(child.getClass().getModifiers())
                      ? null : subclass(child.getClass()));
                  probe(fixture, object, field, slot, childPath, policy, changed);
                }
                visit(fixture, root -> ((List<?>) slot.read(root)).get(index), child,
                    childPath, counts, preserved);
              }
              continue;
            }
            if (key.startsWith("OrderReport.")) {
              // Record fields cannot be set reflectively. Replace the report one flag at a time.
              var reportField = SelectExecutionPlan.class.getDeclaredField("orderReport");
              reportField.setAccessible(true);
              var changed = new SelectExecutionPlan.OrderReport(key.endsWith("fullOrderCovered"),
                  key.endsWith("ridOrderWithinEqualKeys"));
              probe(fixture, fixture.plan, reportField, slot, at, policy, changed);
            } else {
              probe(fixture, object, field, slot, at, policy, rejection(field, value));
            }
            if (key.equals("FilterStep.timeoutMillis")) {
              probe(fixture, object, field, slot, at, policy, 1L);
            } else if (value instanceof SQLLimit limit) {
              probe(fixture, object, field, slot, at, policy, null);
              probe(fixture, object, field, slot, at, policy, limit.copy());
            } else if (key.equals("FilterByClassStep.identifier")) {
              probe(fixture, object, field, slot, at, policy,
                  SQLSelectStatement.copyLookupIdentifier((SQLIdentifier) value));
            }
          }
          case PRESERVE ->
              preserved.add(new PreservedPosition(fixture, object, field, slot, at, key, value));
          case NORMALIZE ->
              probe(fixture, object, field, slot, at, policy, normalizedProbe(key));
          case OUTSIDE -> {
            // Run context is rebound and parser bookkeeping is not part of parity.
            // Metadata stays on the same live index. Visit the definition as proof evidence.
            if (key.equals("IndexSearchDescriptor.index")) {
              var index = (Index) value;
              var definition = index.getDefinition();
              var changed = subclass(definition.getClass());
              var substitute = Proxy.newProxyInstance(Index.class.getClassLoader(),
                  new Class<?>[] {Index.class},
                  (proxy, method, args) -> method.getName().equals("getDefinition") ? changed
                      : method.invoke(index, args));
              counts[Policy.REJECT.ordinal()]++;
              probe(fixture, object, field, slot, at + ".definition", Policy.REJECT, substitute);
              visit(fixture, root -> ((Index) slot.read(root)).getDefinition(), definition,
                  at + ".definition", counts, preserved);
            }
            continue;
          }
          case DERIVED -> {
            // Eligibility is computed solely from the checked identifier name.
            continue;
          }
        }
        if (value != null
            && (value instanceof SimpleNode
                || key.equals("FetchFromIndexStep.desc")
                || key.equals("SelectExecutionPlan.orderReport"))) {
          visit(fixture, slot, value, at, counts, preserved);
        }
      }
    }
  }

  private static Policy policy(String key, String path) {
    return switch (key) {
      case "SharedLookupPlan.template", "SharedLookupPlan.target",
          "SharedLookupPlan.genericStatementSource",
          "SelectExecutionPlan.ctx", "AbstractExecutionStep.ctx",
          "SimpleNode.parent", "SimpleNode.children", "SimpleNode.id", "SimpleNode.value",
          "SimpleNode.parser", "SimpleNode.firstToken", "SimpleNode.lastToken",
          "IndexSearchDescriptor.index", "PropertyIndexDefinition.className",
          "PropertyIndexDefinition.keyType", "AbstractIndexDefinition.collate",
          "AbstractIndexDefinition.nullValuesIgnored" -> Policy.OUTSIDE;
      case "SQLSuffixIdentifier.getPropertyFirstEligibility",
          "SharedEqualityStep.operand" -> Policy.DERIVED;
      case "SelectExecutionPlan.lastStep", "SelectExecutionPlan.genericStatement",
          "AbstractExecutionStep.alreadyClosed", "FetchFromIndexStep.beforeRangeLookup" ->
          Policy.NORMALIZE;
      case "GetValueFromIndexEntryStep.filterCollectionIds", "SQLInteger.value" -> Policy.PRESERVE;
      case "SQLIdentifier.quoted" -> path.equals("plan.steps[3].identifier")
          ? Policy.PRESERVE : Policy.REJECT;
      case "SQLNamedParameter.paramNumber", "SQLNamedParameter.paramName",
          "SQLPositionalParameter.paramNumber" -> path.startsWith("plan.steps[4].limit")
              ? Policy.PRESERVE : Policy.REJECT;
      case "SelectExecutionPlan.orderReport", "OrderReport.fullOrderCovered",
          "OrderReport.ridOrderWithinEqualKeys", "FetchFromIndexStep.orderAsc",
          "FetchFromIndexStep.nullsFirst", "FilterStep.timeoutMillis",
          "SelectExecutionPlan.location", "SelectExecutionPlan.statement",
          "SelectExecutionPlan.steps", "AbstractExecutionStep.prev", "AbstractExecutionStep.next",
          "AbstractExecutionStep.profilingEnabled", "FetchFromIndexStep.desc",
          "IndexSearchDescriptor.keyCondition", "IndexSearchDescriptor.additionalRangeCondition",
          "IndexSearchDescriptor.remainingCondition", "PropertyIndexDefinition.field",
          "FilterStep.whereClause", "FilterByClassStep.identifier", "FilterByClassStep.className",
          "LimitExecutionStep.limit", "LimitExecutionStep.negativeIsUnbounded",
          "SQLWhereClause.baseExpression", "SQLWhereClause.flattened",
          "SQLOrBlock.subBlocks", "SQLAndBlock.subBlocks", "SQLBinaryCondition.left",
          "SQLBinaryCondition.right", "SQLBinaryCondition.operator",
          "SQLEqualsOperator.doubleEquals",
          "SQLExpression.singleQuotes", "SQLExpression.doubleQuotes", "SQLExpression.isNull",
          "SQLExpression.rid", "SQLExpression.mathExpression",
          "SQLExpression.arrayConcatExpression", "SQLExpression.json",
          "SQLExpression.booleanExpression", "SQLExpression.booleanValue",
          "SQLExpression.literalValue", "SQLMathExpression.childExpressions",
          "SQLMathExpression.operators", "SQLBaseExpression.number", "SQLBaseExpression.identifier",
          "SQLBaseExpression.inputParam", "SQLBaseExpression.string", "SQLBaseExpression.modifier",
          "SQLBaseIdentifier.levelZero", "SQLBaseIdentifier.suffix",
          "SQLSuffixIdentifier.identifier",
          "SQLSuffixIdentifier.recordAttribute", "SQLSuffixIdentifier.star", "SQLIdentifier.value",
          "SQLIdentifier.internalAlias", "SQLLimit.num", "SQLLimit.inputParam" -> Policy.REJECT;
      default -> throw new AssertionError("Unclassified field: " + path + " " + key);
    };
  }

  private static Object rejection(Field field, Object value) {
    var type = field.getType();
    if (type == String.class) {
      return "'other'";
    }
    if (type == boolean.class || type == Boolean.class) {
      return !Boolean.TRUE.equals(value);
    }
    if (type == List.class) {
      return List.of();
    }
    if (type == Object.class) {
      return "literal";
    }
    if (type == int.class) {
      return (int) value + 1;
    }
    if (type == long.class) {
      return 0L;
    }
    if (value != null) {
      return Modifier.isFinal(value.getClass().getModifiers()) ? null : subclass(value.getClass());
    }
    return Modifier.isAbstract(type.getModifiers()) ? subclass(type) : INSTANCES.newInstance(type);
  }

  private static Object normalizedProbe(String key) {
    return switch (key) {
      case "SelectExecutionPlan.lastStep" -> null;
      case "AbstractExecutionStep.alreadyClosed" -> true;
      case "FetchFromIndexStep.beforeRangeLookup" -> (Runnable) () -> {
        throw new AssertionError("Copies must install the default hook");
      };
      case "SelectExecutionPlan.genericStatement" -> "unused generic text";
      default -> throw new AssertionError("Missing NORMALIZE probe: " + key);
    };
  }

  private static void probeStepSubclass(Fixture fixture, int index, String path) throws Exception {
    var plan = fixture.plan;
    var original = (AbstractExecutionStep) plan.steps.get(index);
    var substitute = (AbstractExecutionStep) subclassWithFields(original);
    var prev = (AbstractExecutionStep) original.prev;
    var next = (AbstractExecutionStep) original.next;
    var lastStep = SelectExecutionPlan.class.getDeclaredField("lastStep");
    lastStep.setAccessible(true);

    // Change just the receiver type. Keep the list and all links internally consistent.
    try {
      plan.steps.set(index, substitute);
      if (prev != null) {
        prev.next = substitute;
      }
      if (next != null) {
        next.prev = substitute;
      } else {
        lastStep.set(plan, substitute);
      }
      assertNull(path, fixture.bind(plan));
    } finally {
      plan.steps.set(index, original);
      if (prev != null) {
        prev.next = original;
      }
      if (next != null) {
        next.prev = original;
      } else {
        lastStep.set(plan, original);
      }
    }
  }

  private static Object subclassWithFields(Object original) throws ReflectiveOperationException {
    var substitute = subclass(original.getClass());
    for (var type = original.getClass(); type != Object.class; type = type.getSuperclass()) {
      for (var field : type.getDeclaredFields()) {
        if (!Modifier.isStatic(field.getModifiers())) {
          field.setAccessible(true);
          field.set(substitute, field.get(original));
        }
      }
    }
    return substitute;
  }

  private static <T> T subclass(Class<T> type) {
    return type.cast(INSTANCES.newInstance(SUBCLASSES.get(type)));
  }

  private static void probe(Fixture fixture, Object owner, Field field, Slot slot, String path,
      Policy policy, Object alternate) throws Exception {
    var saved = field.get(owner);
    field.set(owner, alternate);
    try {
      var run = fixture.bind(fixture.plan);
      if (policy == Policy.REJECT) {
        assertNull(path, run);
        return;
      }
      assertNotNull(path, run);
      var ordinary = fixture.plan.copy(fixture.ctx);
      var shared = run.copy(fixture.ctx);
      var expected = slot.read(ordinary);
      var actual = slot.read(shared);
      if (field.getName().equals("lastStep")) {
        assertSame(path, ordinary.getSteps().getLast(), expected);
        assertSame(path, shared.getSteps().getLast(), actual);
      } else if (alternate instanceof Runnable) {
        ((Runnable) expected).run();
        ((Runnable) actual).run();
      } else {
        assertEquals(path, expected, actual);
        if (policy == Policy.PRESERVE) {
          assertEquals(path, slot.read(fixture.plan), actual);
          var session = fixture.ctx.getDatabaseSession();
          try (var copiedRows = new LocalResultSet(session, ordinary);
              var sharedRows = new LocalResultSet(session, run)) {
            assertEquals(path, copiedRows.toList().stream().map(r -> r.getIdentity()).toList(),
                sharedRows.toList().stream().map(r -> r.getIdentity()).toList());
          }
        }
      }
    } finally {
      field.set(owner, saved);
    }
  }
}
