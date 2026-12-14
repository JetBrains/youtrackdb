package com.jetbrains.youtrackdb.internal.core.storage.impl.local;

import java.util.concurrent.ConcurrentMap;

/** A version and its shared values. The holder must not retain pages, sessions or entities. */
public record StorageRecordCacheEntry(long version, byte type,
    ConcurrentMap<String, Object> sharedValues, int weight) implements StorageRecordCache.Item {

  public StorageRecordCacheEntry {
    // Include even an entry with no shared values in the weight budget.
    weight = Math.max(1, weight);
  }
}
