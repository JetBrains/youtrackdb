package com.jetbrains.youtrackdb.internal.core.storage.impl.local;

import com.jetbrains.youtrackdb.api.exception.ConcurrentModificationException;
import com.jetbrains.youtrackdb.internal.core.db.record.RecordOperation;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaImmutableClass;
import com.jetbrains.youtrackdb.internal.core.serialization.serializer.record.binary.RecordSerializerBinaryV1;
import com.jetbrains.youtrackdb.internal.core.storage.cache.AbstractWriteCache;
import com.jetbrains.youtrackdb.internal.core.storage.collection.v2.PaginatedCollectionV2;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.RecordSerializationContext;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.RecordSerializationContext.TreeWriteObserver;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.RecordSerializationOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.ridbag.LinkBagPointer;
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransactionImpl;
import com.jetbrains.youtrackdb.internal.core.tx.PureAdditionCandidate;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import javax.annotation.Nullable;

/** Confirms the record and tree writes for each candidate vertex in one atomic operation. */
final class PureAdditionCommit {

  private record Tree(int fileId, long bagId) {

    static Tree of(LinkBagPointer pointer) {
      // The tree manager resolves files by internal ID, not by the full cache file ID.
      return new Tree(AbstractWriteCache.extractFileId(pointer.fileId()), pointer.linkBagId());
    }
  }

  private record Expected(RID opposite, int count) {
  }

  private record Merge(String storageName, PaginatedCollectionV2 collection, long readVersion,
      byte recordType, byte[] content) {
  }

  private static final class VertexWrite {

    private final RID rid;
    private final long replacedVersion;
    private final Map<Tree, Map<RID, Expected>> bags = new HashMap<>();
    private boolean valid = true;
    private Merge merge;

    private ConcurrentModificationException conflict() {
      // Deferred conflicts occur outside doUpdateRecord and its conflict meter.
      merge.collection().meters().conflict().record();
      return new ConcurrentModificationException(merge.storageName(), rid, replacedVersion,
          merge.readVersion(), RecordOperation.UPDATED);
    }

    private VertexWrite(RID rid, long replacedVersion) {
      this.rid = rid;
      this.replacedVersion = replacedVersion;
    }
  }

  private final Map<RID, VertexWrite> vertices = new HashMap<>();
  private final Map<Tree, VertexWrite> owners = new HashMap<>();
  private final TreeWriteObserver ordinaryObserver = this::observe;
  private Map<RecordSerializationOperation, VertexWrite> mergeOperations;
  private VertexWrite firstMerge;

  void confirmRecord(RID rid, long version, PureAdditionCandidate candidate,
      byte[] before, byte[] prepared) {
    var write = compareRecord(rid, version, candidate, before, prepared);
    if (write != null) {
      enroll(write);
    }
  }

  @Nullable private static VertexWrite compareRecord(RID rid, long version,
      PureAdditionCandidate candidate, byte[] before, byte[] prepared) {
    var oldFields = RecordSerializerBinaryV1.readFieldSlices(candidate.schema(), before);
    var newFields = RecordSerializerBinaryV1.readFieldSlices(candidate.schema(), prepared);
    if (oldFields == null || newFields == null || oldFields.size() != newFields.size()) {
      return null;
    }

    var write = new VertexWrite(rid, version);
    int matched = 0;
    // Compare headers in serialized order without comparing offsets, which bag growth can shift.
    var newEntries = newFields.entrySet().iterator();
    for (var field : oldFields.entrySet()) {
      var newField = newEntries.next();
      if (!field.getKey().equals(newField.getKey())) {
        return null;
      }
      var oldSlice = field.getValue();
      var newSlice = newField.getValue();
      var oldBag = oldSlice.externalBag(before);
      var changed = candidate.bags().get(field.getKey());
      Map<RID, Expected> expected = Map.of();
      if (changed == null) {
        if (!oldSlice.sameValue(before, newSlice, prepared)) {
          return null;
        }
      } else {
        var newBag = newSlice.externalBag(prepared);
        if (oldBag == null || newBag == null || !oldSlice.sameHeaderIdentity(newSlice)
            || oldBag.size() < 0
            || !changed.pointer().equals(oldBag.pointer())
            || !changed.pointer().equals(newBag.pointer())
            || (long) oldBag.size() + changed.additions().size() != newBag.size()) {
          return null;
        }
        matched++;
        expected = new HashMap<>();
        for (var addition : changed.additions()) {
          var previous = expected.get(addition.edge());
          int count = previous == null ? 1 : previous.count() + 1;
          expected.put(addition.edge(), new Expected(addition.opposite(), count));
        }
      }
      if (oldBag != null && write.bags.put(Tree.of(oldBag.pointer()), expected) != null) {
        return null;
      }
    }
    return matched == candidate.bags().size() ? write : null;
  }

  boolean prepareMerge(String storageName, PaginatedCollectionV2 collection, RID rid,
      long readVersion, long currentVersion, byte recordType, PureAdditionCandidate candidate,
      byte[] before, byte[] prepared, byte[] current, RecordSerializationContext queue,
      int checkpoint) {
    var write = compareRecord(rid, currentVersion, candidate, before, prepared);
    if (write == null) {
      return false;
    }
    var fields = RecordSerializerBinaryV1.readFieldSlices(candidate.schema(), current);
    if (fields == null || !(candidate.schema().getClassByCollectionId(
        rid.getCollectionId()) instanceof SchemaImmutableClass vertexClass)) {
      return false;
    }

    var sizes = new HashMap<String, Integer>();
    for (var changed : candidate.bags().entrySet()) {
      var field = fields.get(changed.getKey());
      var bag = field == null ? null : field.externalBag(current);
      if (bag == null || bag.size() < 0 || !bag.pointer().equals(changed.getValue().pointer())) {
        return false;
      }
      // The queue must insert exactly these counters. Count occurrences, not distinct keys.
      long size = (long) bag.size() + changed.getValue().additions().size();
      // Skip the superclass walk on a miss, but keep its precedence on a hit.
      var property = vertexClass.getPropertiesMap().containsKey(changed.getKey())
          ? vertexClass.getPropertyInternal(changed.getKey()) : null;
      if (size > Integer.MAX_VALUE || (property != null
          && (size < bagSizeLimit(property.getMin(), 0)
              || size > bagSizeLimit(property.getMax(), Integer.MAX_VALUE)))) {
        return false;
      }
      sizes.put(changed.getKey(), (int) size);
    }
    var merged = RecordSerializerBinaryV1.rewriteBagSizes(current, fields, sizes);
    write.merge = new Merge(storageName, collection, readVersion, recordType, merged);
    if (firstMerge == null) {
      firstMerge = write;
      mergeOperations = new IdentityHashMap<>();
    }
    queue.forEachSince(checkpoint, operation -> mergeOperations.put(operation, write));
    enroll(write);
    return true;
  }

  private static int bagSizeLimit(String bound, int fallback) {
    // Use the same conversion as LINKBAG validation. An empty bound means no limit.
    var limit = PropertyTypeInternal.convert(null, bound, Integer.class);
    return limit == null ? fallback : limit;
  }

  private void enroll(VertexWrite write) {
    vertices.put(write.rid, write);
    for (var pointer : write.bags.keySet()) {
      var previous = owners.put(pointer, write);
      if (previous != null) {
        previous.valid = false;
        write.valid = false;
      }
    }
  }

  @Nullable TreeWriteObserver observer(RecordSerializationOperation operation,
      @Nullable LinkBagPointer pointer) {
    if (pointer == null) {
      return null;
    }
    var tree = Tree.of(pointer);
    var owner = owners.get(tree);
    var origin = mergeOperations == null ? null : mergeOperations.get(operation);
    if (origin == null && (owner == null || owner.merge == null)) {
      return owner == null ? null : ordinaryObserver;
    }

    // A provisional merge can use only the expected effects from its own serialization.
    return new TreeWriteObserver() {
      @Override
      public void beforeWrite(LinkBagPointer pointer, RID primary, RID secondary, int count) {
        if (owner == null || owner != origin || !owner.valid) {
          throw (origin == null ? owner : origin).conflict();
        }
        var bag = owner.bags.get(tree);
        var expected = primary == null || bag.isEmpty() ? null : bag.get(primary);
        if (expected == null || expected.count() != count
            || !expected.opposite().equals(secondary)) {
          throw owner.conflict();
        }
      }

      @Override
      public void observe(LinkBagPointer pointer, RID primary, RID secondary, int count,
          boolean inserted) {
        if (!inserted) {
          throw owner.conflict();
        }
        PureAdditionCommit.this.observe(pointer, primary, secondary, count, true);
      }
    };
  }

  private void observe(LinkBagPointer pointer, RID primary, RID secondary, int count,
      boolean inserted) {
    if (pointer == null) {
      return;
    }
    var tree = Tree.of(pointer);
    var write = owners.get(tree);
    if (write == null || !write.valid) {
      return;
    }
    // A replacement, removal, or unexpected key is not a pure addition. Empty queued updates
    // never reach this method. A delete has no primary key and invalidates the entire vertex.
    var bag = write.bags.get(tree);
    if (!inserted || bag.isEmpty()) {
      write.valid = false;
      return;
    }
    var expected = bag.remove(primary);
    write.valid = expected != null && expected.count() == count
        && expected.opposite().equals(secondary);
  }

  void rejectUnknownIfMerging() {
    if (firstMerge != null) {
      throw firstMerge.conflict();
    }
  }

  void rejectSecurityConditionIfMerging(FrontendTransactionImpl transaction) {
    if (firstMerge != null && transaction.hasRunRecordLevelSecurityCondition()) {
      throw firstMerge.conflict();
    }
  }

  void finish(AbstractStorage storage, AtomicOperation operation) {
    for (var write : vertices.values()) {
      if (!write.valid || !write.bags.values().stream().allMatch(Map::isEmpty)) {
        if (write.merge != null) {
          throw write.conflict();
        }
        continue;
      }
      if (write.merge != null) {
        var merge = write.merge;
        var type = merge.recordType();
        merge.collection().updateRecord(write.rid.getCollectionPosition(), merge.content(),
            type, operation);
        storage.stageRecordCacheWrite(operation, write.rid, type, false, true);
      }
      storage.stagePureAddition(operation, write.rid, write.replacedVersion,
          operation.getCommitTs());
    }
  }
}
