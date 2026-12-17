package com.jetbrains.youtrackdb.internal.core.storage.impl.local;

/** A version and its shared values. The holder must not retain pages, sessions or entities. */
public record StorageRecordCacheEntry(long version, byte type,
    SharedRecordValues sharedValues, int weight) implements StorageRecordCache.Item {

  public StorageRecordCacheEntry {
    // Cover the holder's charge even when the supplied weight is too low.
    weight = Math.max(Math.addExact(StorageRecordCache.BASE_ENTRY_WEIGHT,
        sharedValues.chargedWeight()), weight);
  }
}
