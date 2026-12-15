package com.jetbrains.youtrackdb.internal.core.gremlin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.jetbrains.youtrackdb.internal.core.db.record.record.Edge;
import com.jetbrains.youtrackdb.internal.core.db.record.record.Vertex;
import com.jetbrains.youtrackdb.internal.core.exception.DatabaseException;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaShared;
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.tinkerpop.gremlin.structure.Element;
import org.junit.Test;

public class YTDBElementReadChecksTest extends GraphBaseTest {

  @Test
  public void immediateReadsResolveOnceExceptForTopLevelRidWrapping() {
    var vertex = (YTDBVertexImpl) graph.addVertex();
    var edge = (YTDBEdgeImpl) vertex.addEdge("E", vertex);
    for (var owner : List.of(vertex, edge)) {
      owner.property("name", 7);
      owner.property("storedNull", null);
      owner.property("link", vertex.id());
      var entity = (EntityImpl) owner.getRawEntity();
      entity.setLazyLoad(false);
      var graph = mock(YTDBGraphInternal.class);
      var tx = spy(((YTDBGraphInternal) this.graph).tx());
      when(graph.tx()).thenReturn(tx);
      var element = wrap(graph, entity);
      for (var key : List.of("name", "storedNull", "absent", "link")) {
        clearInvocations(graph, tx);
        var property = element.property(key);
        switch (key) {
          case "name" -> assertEquals(Integer.valueOf(7), property.value());
          case "storedNull" -> {
            assertTrue(property.isPresent());
            assertNull(property.value());
          }
          case "absent" -> assertFalse(property.isPresent());
          case "link" -> assertEquals(vertex.id(), ((Element) property.value()).id());
          default -> throw new AssertionError(key);
        }
        var rid = key.equals("link");
        assertEquals("Graph transaction lookups for " + key, rid ? 2 : 1, calls(graph, "tx"));
        assertEquals("Session lookups for " + key, rid ? 2 : 1, calls(tx, "getDatabaseSession"));
        assertEquals("Read admissions for " + key, 1, calls(tx, "readWrite"));
        var order = inOrder(graph, tx);
        order.verify(graph).tx();
        order.verify(tx).readWrite();
        order.verify(tx).getDatabaseSession();
        if (rid) {
          order.verify(graph).tx();
          order.verify(tx).getDatabaseSession();
        }
      }
    }
  }

  @Test
  public void ridWrappingUsesTheTransactionSelectedAfterReadingTheValue() {
    var vertex = (YTDBVertexImpl) graph.addVertex();
    vertex.property("link", vertex.id());
    var entity = spy((EntityImpl) vertex.getRawEntity());
    entity.setLazyLoad(false);
    var rawValueRead = new AtomicBoolean();
    doAnswer(call -> {
      var value = (EntityImpl.ValueAndType<?>) call.callRealMethod();
      assertTrue("A top-level RID must reach property construction",
          value.value() instanceof com.jetbrains.youtrackdb.internal.core.db.record.record.RID);
      rawValueRead.set(true);
      return value;
    }).when(entity).getPropertyAndType("link");
    var graph = mock(YTDBGraphInternal.class);
    var rawTx = ((YTDBGraphInternal) this.graph).tx();
    var readTx = spy(rawTx);
    var wrapTx = mock(YTDBTransaction.class);
    when(wrapTx.getDatabaseSession()).thenReturn(rawTx.getDatabaseSession());
    when(graph.tx()).thenAnswer(call -> rawValueRead.get() ? wrapTx : readTx);
    clearInvocations(wrapTx);
    var link = wrap(graph, entity).<Element>value("link");
    assertEquals(vertex.id(), link.id());
    verify(wrapTx).getDatabaseSession();
    verify(wrapTx, never()).readWrite();
  }

  @Test
  public void commonNamesSkipLegacyValidationAndLateMissesRunItOnce() {
    var vertex = (YTDBVertexImpl) graph.addVertex();
    var edge = (YTDBEdgeImpl) vertex.addEdge("E", vertex);
    for (var owner : List.of(vertex, edge)) {
      owner.property("name", 7);
      owner.property("name-", 8);
      owner.property("name.last", 9);
      owner.property("éclair", 10);
      owner.property("name ", 11);
      try (var schema = mockStatic(SchemaShared.class, CALLS_REAL_METHODS)) {
        assertEquals(Integer.valueOf(7), owner.value("name"));
        schema.verify(() -> SchemaShared.checkPropertyNameIfValid("name"), never());

        assertEquals(Integer.valueOf(8), owner.value("name-"));
        schema.verify(() -> SchemaShared.checkPropertyNameIfValid("name-"), never());

        assertEquals(Integer.valueOf(9), owner.value("name.last"));
        schema.verify(() -> SchemaShared.checkPropertyNameIfValid("name.last"), never());

        assertEquals(Integer.valueOf(10), owner.value("éclair"));
        schema.verify(() -> SchemaShared.checkPropertyNameIfValid("éclair"), never());

        assertEquals(Integer.valueOf(11), owner.value("name "));
        schema.verify(() -> SchemaShared.checkPropertyNameIfValid("name "));
        schema.verifyNoMoreInteractions();
      }
    }
  }

  @Test
  public void ordinaryNamesReadWithoutReservedNameSchemaClassification() {
    var vertex = (YTDBVertexImpl) graph.addVertex();
    var edge = (YTDBEdgeImpl) vertex.addEdge("E", vertex);
    var graph = (YTDBGraphInternal) this.graph;
    var session = graph.tx().getDatabaseSession();
    for (var owner : List.of(vertex, edge)) {
      owner.property("plain", 7);
      var entity = spy((EntityImpl) owner.getRawEntity());
      var element = wrap(graph, entity);
      assertEquals(Integer.valueOf(7), element.value("plain"));
      verify(entity, never()).isEdge();
      verify(entity, never()).getImmutableSchemaClass(session);
    }
  }

  @Test
  public void ordinaryDeferredReadChecksBindingBeforeItEntersTheRecordGetter() {
    var vertex = (YTDBVertexImpl) graph.addVertex();
    var edge = (YTDBEdgeImpl) vertex.addEdge("E", vertex);
    for (var owner : List.of(vertex, edge)) {
      var entity = spy((EntityImpl) owner.getRawEntity());
      var element = wrap((YTDBGraphInternal) graph, entity);
      var values = element.values("name");
      var failure = new DatabaseException("Reserved-name guard must check binding first");
      doThrow(failure).when(entity).checkForBinding();
      assertSame(failure, assertThrows(failure.getMessage(), DatabaseException.class,
          values::hasNext));
      verify(entity, never()).getPropertyAndType("name");
    }
  }

  private static YTDBElementImpl wrap(YTDBGraphInternal graph, EntityImpl entity) {
    return entity instanceof Vertex vertex ? new YTDBVertexImpl(graph, vertex)
        : new YTDBEdgeImpl(graph, (Edge) entity);
  }

  private static long calls(Object mock, String name) {
    return mockingDetails(mock).getInvocations().stream()
        .filter(call -> call.getMethod().getName().equals(name)).count();
  }
}
