package com.jetbrains.youtrackdb.internal.core.gremlin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.jetbrains.youtrackdb.api.exception.RecordNotFoundException;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.exception.DatabaseException;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaShared;
import com.jetbrains.youtrackdb.internal.core.metadata.security.PropertyAccess;
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import org.apache.tinkerpop.gremlin.structure.Edge;
import org.apache.tinkerpop.gremlin.structure.Element;
import org.apache.tinkerpop.gremlin.structure.Property;
import org.apache.tinkerpop.gremlin.structure.Transaction;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.junit.Test;
import org.junit.function.ThrowingRunnable;

public class YTDBElementReadParityTest extends GraphBaseTest {

  @Test
  public void propertyReadsPreserveNameRulesAndExceptionOrder() {
    var vertex = (YTDBVertexImpl) graph.addVertex();
    var edge = (YTDBEdgeImpl) vertex.addEdge("E", vertex);
    for (var owner : List.of(vertex, edge)) {
      for (var key : Arrays.asList(null, "", "@rid", "@bad:key")) {
        assertAbsent(owner, key);
      }
      assertReadFailure(owner, " \t", IllegalArgumentException.class, "Name is empty");
      for (var key : List.of("x:y", "a,b", "a;b", "a b", "a=b")) {
        assertReadFailure(owner, key, IllegalArgumentException.class,
            "Invalid property name '" + key);
      }
      assertReadFailure(owner, "7:x", IllegalArgumentException.class, "Invalid property name '7:x");
      assertReadFailure(owner, "7x", DatabaseException.class, badInitial("7x"));
      assertReadFailure(owner, " x", DatabaseException.class, badInitial(" x"));
      for (var key : List.of("plain", "_x9", "name-", "éclair", "name ", "In", "Out")) {
        owner.property(key, key);
        assertPresent(owner, key, key);
      }
      raw(owner).setPropertyInternal("~meta", "metadata");
      assertPresent(owner, "~meta", "metadata");
      assertFalse(owner.keys().contains("~meta"));
    }
    for (var key : List.of("in_Friend", "out_Friend")) {
      assertReadFailure(vertex, key, IllegalArgumentException.class, booked(key));
      assertReadFailure(vertex, key + ":", IllegalArgumentException.class,
          "Invalid property name '" + key + ":");
      edge.property(key, key);
      assertPresent(edge, key, key);
    }
    for (var key : List.of("in", "out")) {
      vertex.property(key, key);
      assertPresent(vertex, key, key);
      assertAbsent(edge, key);
      assertFailure(IllegalArgumentException.class, booked(key), () -> raw(edge).getProperty(key));
    }
  }

  @Test
  public void trailingSpaceIsStoredAndReadAsPartOfTheKey() {
    for (var owner : owners()) {
      owner.property("name", 7);
      owner.property("name ", 8);
      assertTrue(owner.keys().containsAll(Set.of("name", "name ")));
      assertEquals("name ", owner.property("name ").key());
      assertEquals("name ", only(owner.properties("name ")).key());
      assertPresent(owner, "name", 7);
      assertPresent(owner, "name ", 8);
    }
  }

  @Test
  public void absentDeniedAndNullValuesKeepTheirDistinctPresence() {
    for (var owner : owners()) {
      owner.property("storedNull", null);
      owner.property("denied", 42);
      raw(owner).propertyAccess = new PropertyAccess(Set.of("denied"));
      assertPresent(owner, "storedNull", null);
      assertAbsent(owner, "absent");
      assertAbsent(owner, "denied");
    }
  }

  @Test
  public void wrappingKeepsTopLevelLinksAndLeavesContainerEntriesAsIdentifiers() {
    var owners = owners();
    for (var owner : owners) {
      for (var target : owners) {
        owner.property("link", target.id());
        owner.property("links", List.of(target.id()));
        var entity = raw(owner);
        // A raw RID here proves that property construction, not the record getter, does the wrap.
        entity.setLazyLoad(false);
        assertTrue(entity.getPropertyAndType("link").value() instanceof RID);
        var expectedKind = target instanceof Vertex ? Vertex.class : Edge.class;
        for (var value : Arrays.asList(owner.property("link").value(), owner.value("link"),
            only(owner.properties("link")).value(), only(owner.values("link")))) {
          assertTrue("Top-level RID must be wrapped", expectedKind.isInstance(value));
          assertEquals(target.id(), ((Element) value).id());
        }
        assertPresent(owner, "links", List.of(target.id()));
      }
    }
    var target = (YTDBVertexImpl) graph.addVertex();
    for (var owner : owners) {
      owner.property("missingLink", target.id());
    }
    graph.tx().commit();
    target.remove();
    for (var owner : owners) {
      assertPresent(owner, "missingLink", null);
    }
  }

  @Test
  public void freshReadsReloadButDeferredIteratorsKeepTheirOriginalOwner() {
    var owners = owners();
    for (var owner : owners) {
      owner.property("name", 7);
    }
    graph.tx().commit();
    for (var owner : owners) {
      assertPresent(owner, "name", 7);
      var resolved = raw(owner);
      var props = owner.properties("name");
      var values = owner.values("name");
      graph.tx().commit();
      var message = "Record " + owner.id()
          + " is not bound to the current session. Please bind record to the database session"
          + " by calling : Transaction.load(record) before using it.\r\n\tDB Name=\""
          + databaseName + "\"";
      assertFailure(DatabaseException.class, message, props::hasNext);
      assertFailure(DatabaseException.class, message, values::hasNext);
      assertPresent(owner, "name", 7);
      assertNotSame("Fresh reads must use an entity bound to the active transaction", resolved,
          raw(owner));
    }
  }

  @Test
  public void keyedPropertiesAdmitOnceAtConstructionAndNotDuringConsumption() {
    assertIteratorAdmission("properties(keys)", owner -> owner.properties("name"));
  }

  @Test
  public void keyedValuesAdmitOnceAtConstructionAndNotDuringConsumption() {
    assertIteratorAdmission("values(keys)", owner -> owner.values("name"));
  }

  private void assertIteratorAdmission(String method, Function<YTDBElementImpl, Iterator<?>> read) {
    var owners = owners();
    var tx = graph.tx();
    for (var owner : owners) {
      owner.property("name", 7);
      var operation = (owner instanceof Vertex ? "Vertex " : "Edge ") + method;
      var admissions = new int[1];
      tx.onReadWrite(current -> admissions[0]++);
      try {
        var iterator = read.apply(owner);
        assertEquals(operation + " must admit once at construction", 1, admissions[0]);
        var item = only(iterator);
        assertEquals(Integer.valueOf(7), item instanceof Property<?> prop ? prop.value() : item);
        assertEquals(operation + " must not admit during consumption", 1, admissions[0]);
      } finally {
        tx.onReadWrite(Transaction.READ_WRITE_BEHAVIOR.AUTO);
      }
    }
  }

  @Test
  public void ordinaryNamesKeepListenerRestrictionDuringDeferredConsumption() {
    var tx = ((YTDBGraphInternal) graph).tx();
    for (var owner : owners()) {
      var props = owner.properties("name");
      var values = owner.values("name");
      var session = tx.getDatabaseSession();
      session.beginCommitOutcomeListenerDispatch();
      try {
        var message = "Cannot use the committing session from a write-commit outcome listener";
        assertReadFailure(owner, "name", IllegalStateException.class, message);
        assertFailure(IllegalStateException.class, message, props::hasNext);
        assertFailure(IllegalStateException.class, message, values::hasNext);
      } finally {
        session.endCommitOutcomeListenerDispatch();
      }
    }
  }

  @Test
  public void deletedOwnerAndOppositeKindFailBeforeIgnoredNameFiltering() {
    var owners = owners();
    graph.tx().commit();
    var internal = (YTDBGraphInternal) graph;
    assertReadFailure(new YTDBVertexImpl(internal, owners.get(1).id()), "@rid",
        IllegalStateException.class, "Entity is not a vertex");
    assertReadFailure(new YTDBEdgeImpl(internal, owners.getFirst().id()), "@rid",
        DatabaseException.class, "Entity is not an edge");
    for (var owner : owners.reversed()) {
      owner.remove();
      assertReadFailure(owner, "@rid", RecordNotFoundException.class, null);
    }
  }

  @Test
  public void manualAdmissionPrecedesFilteringAndCustomAdmissionCanOpenTheSession() {
    var owners = owners();
    for (var owner : owners) {
      owner.property("name", 7);
    }
    var tx = graph.tx();
    tx.commit();
    tx.onReadWrite(Transaction.READ_WRITE_BEHAVIOR.MANUAL);
    try {
      for (var owner : owners) {
        assertReadFailure(owner, "@rid", IllegalStateException.class,
            "Open a transaction before attempting to read/write the transaction");
        assertFailure(IllegalStateException.class, "Transaction is not active", () -> raw(owner));
      }
      tx.onReadWrite(current -> {
        if (!current.isOpen()) {
          current.open();
        }
      });
      for (var owner : owners) {
        assertEquals(Integer.valueOf(7), owner.value("name"));
        tx.commit();
      }
    } finally {
      tx.onReadWrite(Transaction.READ_WRITE_BEHAVIOR.AUTO);
    }
  }

  @Test
  public void missingEdgeValueStillAdmitsEndpointAndLabelReadsForItsExceptionText() {
    var vertex = graph.addVertex();
    var edge = vertex.addEdge("E", vertex);
    var rendered = edge.toString();
    var tx = graph.tx();
    var admissions = new int[1];
    tx.onReadWrite(current -> admissions[0]++);
    try {
      var failure = assertThrows(IllegalStateException.class, () -> edge.value("missing"));
      assertEquals(IllegalStateException.class, failure.getClass());
      assertTrue(failure.getMessage(), failure.getMessage().contains(rendered));
      assertEquals("Read, two endpoint reads and lookups, and one label", 6, admissions[0]);
      var endpointFailure = new IllegalArgumentException("endpoint admission stopped");
      admissions[0] = 0;
      tx.onReadWrite(current -> {
        if (++admissions[0] == 2) {
          throw endpointFailure;
        }
      });
      assertEquals(endpointFailure,
          assertThrows(IllegalArgumentException.class, () -> edge.value("missing")));
    } finally {
      tx.onReadWrite(Transaction.READ_WRITE_BEHAVIOR.AUTO);
    }
  }

  @Test
  public void validatedWritesMatchTheLegacyLexicalAndRecordRules() {
    for (var owner : owners()) {
      var entity = raw(owner);
      for (int code = 0; code <= 0x17f; code++) {
        char ch = (char) code;
        for (var key : List.of(ch + "ab", "a" + ch + "b", "ab" + ch)) {
          assertWriteOutcome(owner, entity, key);
        }
      }
      for (var key : List.of("in", "out", "in_Friend", "out_Friend:", "~bad:name", "λ", "a中",
          "name ")) {
        assertWriteOutcome(owner, entity, key);
      }
      entity.setPropertyAndReturnType("name", 8);
      assertTrue(entity.getPropertyNames().containsAll(List.of("name", "name ")));
      assertEquals(Integer.valueOf(7), entity.getProperty("name "));
      assertEquals(Integer.valueOf(8), entity.getProperty("name"));
    }
  }

  private static void assertWriteOutcome(YTDBElementImpl owner, EntityImpl entity, String key) {
    RuntimeException expected = null;
    try {
      if (owner instanceof Edge && (key.equals("in") || key.equals("out"))) {
        throw new IllegalArgumentException(booked(key));
      }
      if (SchemaShared.checkPropertyNameIfValid(key) != null) {
        throw new IllegalArgumentException("Invalid property name '" + key);
      }
      if (key.charAt(0) != '_' && !Character.isLetter(key.charAt(0))) {
        throw new DatabaseException(badInitial(key));
      }
      if (owner instanceof Vertex && (key.startsWith("in_") || key.startsWith("out_"))) {
        throw new IllegalArgumentException(booked(key));
      }
    } catch (RuntimeException exception) {
      expected = exception;
    }
    if (expected == null) {
      entity.setPropertyAndReturnType(key, 7);
      assertEquals(key, Integer.valueOf(7), entity.getProperty(key));
    } else {
      assertFailure(expected.getClass(), expected.getMessage(),
          () -> entity.setPropertyAndReturnType(key, 7));
    }
  }

  private List<YTDBElementImpl> owners() {
    var vertex = (YTDBVertexImpl) graph.addVertex();
    return List.of(vertex, (YTDBEdgeImpl) vertex.addEdge("E", vertex));
  }

  private static EntityImpl raw(YTDBElementImpl owner) {
    return (EntityImpl) owner.getRawEntity();
  }

  private static String badInitial(String name) {
    return "Property name has to start with a letter or underscore, provided " + name;
  }

  private static String booked(String name) {
    return "Property name " + name + " is booked as a name that can be used to manage edges.";
  }

  private static <T> T only(Iterator<T> values) {
    assertTrue(values.hasNext());
    var value = values.next();
    assertFalse(values.hasNext());
    return value;
  }

  private static void assertPresent(Element owner, String key, Object expected) {
    var property = owner.property(key);
    assertTrue(key, property.isPresent());
    assertEquals(key, expected, property.value());
    assertEquals(key, expected, owner.value(key));
    var iterated = only(owner.properties(key));
    assertTrue(key, iterated.isPresent());
    assertEquals(key, expected, iterated.value());
    assertEquals(key, expected, only(owner.values(key)));
  }

  private static void assertAbsent(Element owner, String key) {
    var property = owner.property(key);
    assertFalse(property.isPresent());
    assertFalse(owner.properties(key).hasNext());
    assertFalse(owner.values(key).hasNext());
    assertFailure(IllegalStateException.class, null, property::value);
    assertFailure(IllegalStateException.class, null, () -> owner.value(key));
  }

  private static void assertReadFailure(Element owner, String key,
      Class<? extends RuntimeException> type, String message) {
    assertFailure(type, message, () -> owner.property(key));
    assertFailure(type, message, () -> owner.value(key));
    assertFailure(type, message, () -> owner.properties(key).hasNext());
    assertFailure(type, message, () -> owner.values(key).hasNext());
  }

  private static void assertFailure(Class<? extends RuntimeException> type, String message,
      ThrowingRunnable call) {
    var failure = assertThrows(message, type, call);
    assertEquals(message, type, failure.getClass());
    if (message != null) {
      assertEquals(message, failure.getMessage());
    }
  }
}
