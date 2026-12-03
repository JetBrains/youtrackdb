package com.jetbrains.youtrackdb.internal.core.tx;

import com.jetbrains.youtrackdb.internal.core.db.record.MultiValueChangeEvent.ChangeType;
import com.jetbrains.youtrackdb.internal.core.db.record.RecordOperation;
import com.jetbrains.youtrackdb.internal.core.db.record.record.Direction;
import com.jetbrains.youtrackdb.internal.core.db.record.record.Identifiable;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.db.record.record.Vertex;
import com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.ImmutableSchema;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaImmutableClass;
import com.jetbrains.youtrackdb.internal.core.record.impl.EdgeEntityImpl;
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl;
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl;
import com.jetbrains.youtrackdb.internal.core.storage.ridbag.LinkBagPointer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.annotation.Nullable;

/** Session evidence for a vertex update that may consist only of new edges. */
public record PureAdditionCandidate(ImmutableSchema schema, Map<String, Bag> bags) {

  public record Entry(RID edge, RID opposite) {
  }

  public record Bag(LinkBagPointer pointer, List<Entry> additions) {
  }

  @Nullable public static PureAdditionCandidate select(
      FrontendTransactionImpl tx, VertexEntityImpl vertex) {
    var session = tx.getDatabaseSession();
    var schema = session.getMetadata().getImmutableSchemaSnapshot();
    if (schema == null) {
      return null;
    }

    Map<String, Bag> bags = null;
    for (var field : vertex.getRawEntries()) {
      var entry = field.getValue();
      if (!entry.isTxExists() || entry.isTxCreated() || entry.isTxChanged()) {
        return null;
      }
      if (!entry.isTxTrackedModified()) {
        continue;
      }

      var name = field.getKey();
      if (!VertexEntityImpl.isEdgeProperty(name)
          || !(entry.value instanceof LinkBag bag) || bag.isEmbedded()) {
        return null;
      }
      var pointer = bag.getPointer();
      var timeline = bag.getTransactionTimeLine();
      if (pointer == null || !pointer.isValid() || timeline == null
          || timeline.getMultiValueChangeEvents().isEmpty()) {
        return null;
      }

      var direction = VertexEntityImpl.isInEdgeProperty(name) ? Direction.IN : Direction.OUT;
      var additions = new ArrayList<Entry>();
      for (var change : timeline.getMultiValueChangeEvents()) {
        if (change.getChangeType() != ChangeType.ADD
            || !matchesEdge(tx, schema, vertex, name, direction, change.getKey(),
                change.getValue())) {
          return null;
        }
        // Keep the live identifiers. Commit assigns persistent positions to new records later.
        additions.add(new Entry(change.getKey(), change.getValue()));
      }
      if (bags == null) {
        bags = new HashMap<>();
      }
      bags.put(name, new Bag(pointer, additions));
    }

    if (bags == null) {
      return null;
    }

    // A pinned snapshot can predate a rename or index change. Do not combine it with
    // a lookup in the live index manager. Schema transactions use their own overlay.
    if (session.getTxSchemaState() == null
        && !session.getSharedContext().getSchema().isCurrentSnapshot(schema)) {
      return null;
    }
    var vertexClass = storedClass(schema, vertex);
    if (vertexClass == null) {
      return null;
    }
    // Index callbacks also use the snapshot's distinct raw indexes, including inherited
    // ones. A write tracked before this snapshot still prevents a proof.
    if (tx.hasTrackedIndexWrites(vertex.getIdentity())) {
      return null;
    }
    for (var index : vertexClass.getRawIndexes()) {
      var definition = index.getDefinition();
      if (definition == null) {
        return null;
      }
      // An index can use the bag as a non-leading component of a composite key.
      for (var name : definition.getProperties()) {
        if (bags.containsKey(name)) {
          return null;
        }
      }
    }
    return new PureAdditionCandidate(schema, bags);
  }

  // A root record's collection identifies its stored class.
  @Nullable private static SchemaImmutableClass storedClass(ImmutableSchema schema,
      EntityImpl record) {
    var stored = schema.getClassByCollectionId(record.getIdentity().getCollectionId());
    return stored instanceof SchemaImmutableClass cls
        && cls == schema.getClassInternal(record.getSchemaClassName()) ? cls : null;
  }

  private static boolean matchesEdge(FrontendTransactionImpl tx, ImmutableSchema schema,
      VertexEntityImpl vertex, String field, Direction direction, RID edgeId, RID opposite) {
    if (edgeId == null || opposite == null) {
      return false;
    }
    var operation = tx.getRecordEntry(edgeId);
    if (operation == null || operation.type != RecordOperation.CREATED
        || !(operation.record instanceof EdgeEntityImpl edge) || !edge.isDirty()
        || storedClass(schema, edge) == null
        || !field.equals(Vertex.getEdgeLinkFieldName(direction, edge.getSchemaClassName()))) {
      return false;
    }
    var out = edge.getPropertyInternal(EdgeEntityImpl.DIRECTION_OUT, false);
    var in = edge.getPropertyInternal(EdgeEntityImpl.DIRECTION_IN, false);
    return out instanceof Identifiable from && in instanceof Identifiable to
        && vertex.getIdentity().equals((direction == Direction.OUT ? from : to).getIdentity())
        && opposite.equals((direction == Direction.OUT ? to : from).getIdentity());
  }
}
