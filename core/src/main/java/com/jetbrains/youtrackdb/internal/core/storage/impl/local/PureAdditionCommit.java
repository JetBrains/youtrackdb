package com.jetbrains.youtrackdb.internal.core.storage.impl.local;

import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.serialization.serializer.record.binary.RecordSerializerBinaryV1;
import com.jetbrains.youtrackdb.internal.core.storage.cache.AbstractWriteCache;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.ridbag.LinkBagPointer;
import com.jetbrains.youtrackdb.internal.core.tx.PureAdditionCandidate;
import java.util.HashMap;
import java.util.Map;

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

  private static final class VertexWrite {

    private final RID rid;
    private final long replacedVersion;
    private final Map<Tree, Map<RID, Expected>> bags = new HashMap<>();
    private boolean valid = true;

    private VertexWrite(RID rid, long replacedVersion) {
      this.rid = rid;
      this.replacedVersion = replacedVersion;
    }
  }

  private final Map<RID, VertexWrite> vertices = new HashMap<>();
  private final Map<Tree, VertexWrite> owners = new HashMap<>();

  void confirmRecord(RID rid, long version, PureAdditionCandidate candidate,
      byte[] before, byte[] prepared) {
    var oldFields = RecordSerializerBinaryV1.readFieldSlices(candidate.schema(), before);
    var newFields = RecordSerializerBinaryV1.readFieldSlices(candidate.schema(), prepared);
    if (oldFields == null || newFields == null || oldFields.size() != newFields.size()) {
      return;
    }

    var write = new VertexWrite(rid, version);
    int matched = 0;
    // Compare headers in serialized order without comparing offsets, which bag growth can shift.
    var newEntries = newFields.entrySet().iterator();
    for (var field : oldFields.entrySet()) {
      var newField = newEntries.next();
      if (!field.getKey().equals(newField.getKey())) {
        return;
      }
      var oldSlice = field.getValue();
      var newSlice = newField.getValue();
      var oldBag = oldSlice.externalBag(before);
      var changed = candidate.bags().get(field.getKey());
      Map<RID, Expected> expected = Map.of();
      if (changed == null) {
        if (!oldSlice.sameValue(before, newSlice, prepared)) {
          return;
        }
      } else {
        var newBag = newSlice.externalBag(prepared);
        if (oldBag == null || newBag == null || !oldSlice.sameHeaderIdentity(newSlice)
            || oldBag.size() < 0
            || !changed.pointer().equals(oldBag.pointer())
            || !changed.pointer().equals(newBag.pointer())
            || (long) oldBag.size() + changed.additions().size() != newBag.size()) {
          return;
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
        return;
      }
    }
    if (matched != candidate.bags().size()) {
      return;
    }

    vertices.put(write.rid, write);
    for (var pointer : write.bags.keySet()) {
      var previous = owners.put(pointer, write);
      if (previous != null) {
        previous.valid = false;
        write.valid = false;
      }
    }
  }

  boolean watches(LinkBagPointer pointer) {
    return pointer != null && owners.containsKey(Tree.of(pointer));
  }

  void observe(LinkBagPointer pointer, RID primary, RID secondary, int count, boolean inserted) {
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

  void stage(AbstractStorage storage, AtomicOperation operation) {
    for (var write : vertices.values()) {
      if (write.valid && write.bags.values().stream().allMatch(Map::isEmpty)) {
        storage.stagePureAddition(operation, write.rid, write.replacedVersion,
            operation.getCommitTs());
      }
    }
  }
}
