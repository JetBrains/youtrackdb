package com.jetbrains.youtrackdb.internal.core.storage.impl.local;

import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.stream.IntStream;
import javax.annotation.Nullable;

/**
 * In-memory proof of consecutive pure edge additions. Writers hold the record's commit locks.
 *
 * <p>A sweep removes an entry no later than the first sweep after its publication whose boundary
 * exceeds both its end version and the largest end version published before it in its partition.
 */
public final class PureAdditionRanges {

  public record Range(long start, long end) {
  }

  public record Addition(RID rid, long replacedVersion, long commitTimestamp) {
    public Addition {
      // Store an immutable key independent of the session's record identifier.
      rid = RID.of(rid.getCollectionId(), rid.getCollectionPosition());
      if (!rid.isPersistent() || commitTimestamp <= replacedVersion) {
        throw new IllegalArgumentException(
            "A pure addition requires a persistent RID and a newer version");
      }
    }
  }

  private record Entry(Range range, long evictionFence) {
  }

  private static final int SHARD_COUNT = 16;
  private final List<LinkedHashMap<RID, Entry>> shards = IntStream.range(0, SHARD_COUNT)
      .mapToObj(i -> new LinkedHashMap<RID, Entry>()).toList();

  // The sweep publishes its table boundary before it reads any reader holders.
  volatile long captureFloor = Long.MIN_VALUE;

  private LinkedHashMap<RID, Entry> shard(RID rid) {
    return shards.get(rid.hashCode() & (SHARD_COUNT - 1));
  }

  @Nullable public Range get(RID rid) {
    var shard = shard(rid);
    synchronized (shard) {
      var entry = shard.get(rid);
      return entry == null ? null : entry.range();
    }
  }

  public void publish(Addition addition) {
    var shard = shard(addition.rid());
    synchronized (shard) {
      var previous = shard.get(addition.rid());
      var range = new Range(
          previous != null && previous.range().end() == addition.replacedVersion()
              ? previous.range().start() : addition.replacedVersion(),
          addition.commitTimestamp());
      var tail = shard.lastEntry();
      // Publication order can differ from timestamp order. Keep the eviction fences ordered.
      long fence =
          tail == null ? range.end() : Math.max(range.end(), tail.getValue().evictionFence());
      shard.putLast(addition.rid(), new Entry(range, fence));
    }
  }

  /** Discards a range that no longer describes the current record. Call under the commit locks. */
  public void discardIfStale(RID rid, long currentVersion) {
    var range = get(rid);
    if (range != null && range.end() != currentVersion) {
      removeIfSame(rid, range);
    }
  }

  void removeIfSame(RID rid, Range range) {
    var shard = shard(rid);
    synchronized (shard) {
      var entry = shard.get(rid);
      if (entry != null && entry.range() == range) {
        shard.remove(rid);
      }
    }
  }

  /** Invalidates a proof after publication fails. Call under the record's commit locks. */
  public void forget(RID rid) {
    var shard = shard(rid);
    synchronized (shard) {
      shard.remove(rid);
    }
  }

  boolean isEmpty() {
    return shards.stream().allMatch(shard -> {
      synchronized (shard) {
        return shard.isEmpty();
      }
    });
  }

  void evictBefore(long boundary) {
    for (var shard : shards) {
      while (true) {
        java.util.Map.Entry<RID, Entry> first;
        synchronized (shard) {
          first = shard.firstEntry();
        }
        if (first == null || first.getValue().evictionFence() >= boundary) {
          break;
        }
        removeIfSame(first.getKey(), first.getValue().range());
      }
    }
  }

  void clear() {
    for (var shard : shards) {
      synchronized (shard) {
        shard.clear();
      }
    }
  }
}
