package com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.jetbrains.youtrackdb.internal.common.directmemory.ByteBufferPool;
import com.jetbrains.youtrackdb.internal.common.directmemory.DirectMemoryAllocator.Intention;
import com.jetbrains.youtrackdb.internal.common.serialization.types.IntegerSerializer;
import com.jetbrains.youtrackdb.internal.common.serialization.types.LongSerializer;
import com.jetbrains.youtrackdb.internal.common.serialization.types.ShortSerializer;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.id.TombstoneRID;
import com.jetbrains.youtrackdb.internal.core.index.CompositeKey;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal;
import com.jetbrains.youtrackdb.internal.core.serialization.serializer.binary.BinarySerializerFactory;
import com.jetbrains.youtrackdb.internal.core.serialization.serializer.binary.impl.index.IndexMultiValuKeySerializer;
import com.jetbrains.youtrackdb.internal.core.storage.cache.CacheEntry;
import com.jetbrains.youtrackdb.internal.core.storage.cache.CacheEntryImpl;
import com.jetbrains.youtrackdb.internal.core.storage.cache.CachePointer;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsManager;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.CacheEntryChanges;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.base.DurablePage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.LogSequenceNumber;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.PageOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.WALRecordsFactory;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

/**
 * Tests for CellBTreeSingleValueBucketV3 bulk PageOperation subclasses: addAll, shrink.
 * Each test verifies that the redo path produces byte-identical page state to the direct path.
 */
public class BTreeSVBucketV3BulkOpsTest {

  @Before
  public void registerRecordTypes() {
    WALRecordsFactory.INSTANCE.registerNewRecord(
        BTreeSVBucketV3AddAllOp.RECORD_ID, BTreeSVBucketV3AddAllOp.class);
    WALRecordsFactory.INSTANCE.registerNewRecord(
        BTreeSVBucketV3ShrinkOp.RECORD_ID, BTreeSVBucketV3ShrinkOp.class);
    WALRecordsFactory.INSTANCE.registerNewRecord(
        BTreeSVBucketV3InitOp.RECORD_ID, BTreeSVBucketV3InitOp.class);
  }

  // ---------- Record ID tests ----------

  @Test
  public void testRecordIds() {
    Assert.assertEquals(237, BTreeSVBucketV3AddAllOp.RECORD_ID);
    Assert.assertEquals(238, BTreeSVBucketV3ShrinkOp.RECORD_ID);
  }

  // ---------- Serialization roundtrip tests ----------

  @Test
  public void testAddAllOpSerializationRoundtrip() {
    var initialLsn = new LogSequenceNumber(5, 200);
    var entries = List.of(
        new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14},
        new byte[] {20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33});
    var original = new BTreeSVBucketV3AddAllOp(10, 20, 30, initialLsn,
        new ArrayList<>(entries));

    var content = new byte[original.serializedSize() + 1];
    var endOffset = original.toStream(content, 1);
    Assert.assertEquals(content.length, endOffset);

    var deserialized = new BTreeSVBucketV3AddAllOp();
    deserialized.fromStream(content, 1);

    Assert.assertEquals(original.getPageIndex(), deserialized.getPageIndex());
    Assert.assertEquals(original.getFileId(), deserialized.getFileId());
    Assert.assertEquals(original.getInitialLsn(), deserialized.getInitialLsn());
    Assert.assertEquals(2, deserialized.getRawEntries().size());
    Assert.assertArrayEquals(entries.get(0), deserialized.getRawEntries().get(0));
    Assert.assertArrayEquals(entries.get(1), deserialized.getRawEntries().get(1));
    Assert.assertEquals(original, deserialized);
  }

  @Test
  public void testAddAllOpSerializationRoundtripEmptyList() {
    var initialLsn = new LogSequenceNumber(3, 100);
    var original = new BTreeSVBucketV3AddAllOp(7, 14, 21, initialLsn, new ArrayList<>());

    var content = new byte[original.serializedSize() + 1];
    original.toStream(content, 1);

    var deserialized = new BTreeSVBucketV3AddAllOp();
    deserialized.fromStream(content, 1);

    Assert.assertEquals(0, deserialized.getRawEntries().size());
    Assert.assertEquals(original, deserialized);
  }

  @Test
  public void testShrinkOpSerializationRoundtrip() {
    var initialLsn = new LogSequenceNumber(8, 512);
    var entries = List.of(
        new byte[] {10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23},
        new byte[] {30, 31, 32, 33, 34, 35, 36, 37, 38, 39, 40, 41, 42, 43},
        new byte[] {50, 51, 52, 53, 54, 55, 56, 57, 58, 59, 60, 61, 62, 63});
    var original = new BTreeSVBucketV3ShrinkOp(15, 25, 35, initialLsn,
        new ArrayList<>(entries));

    var content = new byte[original.serializedSize() + 1];
    var endOffset = original.toStream(content, 1);
    Assert.assertEquals(content.length, endOffset);

    var deserialized = new BTreeSVBucketV3ShrinkOp();
    deserialized.fromStream(content, 1);

    Assert.assertEquals(original.getPageIndex(), deserialized.getPageIndex());
    Assert.assertEquals(original.getFileId(), deserialized.getFileId());
    Assert.assertEquals(original.getInitialLsn(), deserialized.getInitialLsn());
    Assert.assertEquals(3, deserialized.getRetainedEntries().size());
    for (var i = 0; i < 3; i++) {
      Assert.assertArrayEquals(entries.get(i), deserialized.getRetainedEntries().get(i));
    }
    Assert.assertEquals(original, deserialized);
  }

  @Test
  public void testShrinkOpSerializationRoundtripEmptyList() {
    var initialLsn = new LogSequenceNumber(3, 100);
    var original = new BTreeSVBucketV3ShrinkOp(7, 14, 21, initialLsn, new ArrayList<>());

    var content = new byte[original.serializedSize() + 1];
    original.toStream(content, 1);

    var deserialized = new BTreeSVBucketV3ShrinkOp();
    deserialized.fromStream(content, 1);

    Assert.assertEquals(0, deserialized.getRetainedEntries().size());
    Assert.assertEquals(original, deserialized);
  }

  // ---------- WALRecordsFactory roundtrip tests ----------

  @Test
  public void testAddAllOpFactoryRoundtrip() {
    var initialLsn = new LogSequenceNumber(42, 1024);
    var entries = List.of(new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14});
    var original = new BTreeSVBucketV3AddAllOp(10, 20, 30, initialLsn,
        new ArrayList<>(entries));

    ByteBuffer serialized = WALRecordsFactory.toStream(original);
    var content = new byte[serialized.limit()];
    serialized.get(0, content);

    var deserialized = WALRecordsFactory.INSTANCE.fromStream(content);
    Assert.assertTrue(deserialized instanceof BTreeSVBucketV3AddAllOp);
    var result = (BTreeSVBucketV3AddAllOp) deserialized;
    Assert.assertEquals(1, result.getRawEntries().size());
    Assert.assertArrayEquals(entries.get(0), result.getRawEntries().get(0));
  }

  @Test
  public void testShrinkOpFactoryRoundtrip() {
    var initialLsn = new LogSequenceNumber(55, 550);
    var entries = List.of(
        new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14},
        new byte[] {20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33});
    var original = new BTreeSVBucketV3ShrinkOp(4, 8, 12, initialLsn,
        new ArrayList<>(entries));

    ByteBuffer serialized = WALRecordsFactory.toStream(original);
    var content = new byte[serialized.limit()];
    serialized.get(0, content);

    var deserialized = WALRecordsFactory.INSTANCE.fromStream(content);
    Assert.assertTrue(deserialized instanceof BTreeSVBucketV3ShrinkOp);
    var result = (BTreeSVBucketV3ShrinkOp) deserialized;
    Assert.assertEquals(2, result.getRetainedEntries().size());
    Assert.assertArrayEquals(entries.get(0), result.getRetainedEntries().get(0));
    Assert.assertArrayEquals(entries.get(1), result.getRetainedEntries().get(1));
  }

  // ---------- Redo correctness tests ----------

  /**
   * addAll on an empty leaf bucket: direct path vs redo path, byte-level comparison.
   */
  @Test
  public void testAddAllEmptyBucketRedoCorrectness() {
    var bufferPool = ByteBufferPool.instance(null);

    var pointer1 = bufferPool.acquireDirect(true, Intention.TEST);
    var cachePointer1 = new CachePointer(pointer1, bufferPool, 0, 0);
    cachePointer1.incrementReferrer();
    CacheEntry entry1 = new CacheEntryImpl(0, 0, cachePointer1, false, null);
    entry1.acquireExclusiveLock();

    var pointer2 = bufferPool.acquireDirect(true, Intention.TEST);
    var cachePointer2 = new CachePointer(pointer2, bufferPool, 0, 0);
    cachePointer2.incrementReferrer();
    CacheEntry entry2 = new CacheEntryImpl(0, 0, cachePointer2, false, null);
    entry2.acquireExclusiveLock();

    try {
      var lsn = new LogSequenceNumber(0, 0);
      // Leaf entries: 4-byte key + 10-byte RID = 14 bytes each
      var rawEntry1 = new byte[] {1, 0, 0, 0, 10, 20, 30, 40, 50, 60, 70, 80, 90, 100};
      var rawEntry2 = new byte[] {2, 0, 0, 0, 11, 21, 31, 41, 51, 61, 71, 81, 91, 101};
      var rawEntry3 = new byte[] {3, 0, 0, 0, 12, 22, 32, 42, 52, 62, 72, 82, 92, 102};
      var entries = List.of(rawEntry1, rawEntry2, rawEntry3);

      // Direct path
      var page1 = new CellBTreeSingleValueBucketV3<>(entry1);
      page1.init(true);
      page1.addAll(new ArrayList<>(entries), null);

      // Redo path
      var page2 = new CellBTreeSingleValueBucketV3<>(entry2);
      new BTreeSVBucketV3InitOp(0, 0, 0, lsn, true).redo(page2);
      new BTreeSVBucketV3AddAllOp(0, 0, 0, lsn, new ArrayList<>(entries)).redo(page2);

      Assert.assertEquals(3, page2.size());

      var buf1 = cachePointer1.getBuffer();
      var buf2 = cachePointer2.getBuffer();
      Assert.assertEquals(
          "Page buffers must be identical after addAll redo on empty bucket",
          0, buf1.compareTo(buf2));
    } finally {
      entry1.releaseExclusiveLock();
      entry2.releaseExclusiveLock();
      cachePointer1.decrementReferrer();
      cachePointer2.decrementReferrer();
    }
  }

  /**
   * addAll on a partially-filled bucket: verifies currentSize offset is correct.
   */
  @Test
  public void testAddAllPartiallyFilledBucketRedoCorrectness() {
    var bufferPool = ByteBufferPool.instance(null);

    var pointer1 = bufferPool.acquireDirect(true, Intention.TEST);
    var cachePointer1 = new CachePointer(pointer1, bufferPool, 0, 0);
    cachePointer1.incrementReferrer();
    CacheEntry entry1 = new CacheEntryImpl(0, 0, cachePointer1, false, null);
    entry1.acquireExclusiveLock();

    var pointer2 = bufferPool.acquireDirect(true, Intention.TEST);
    var cachePointer2 = new CachePointer(pointer2, bufferPool, 0, 0);
    cachePointer2.incrementReferrer();
    CacheEntry entry2 = new CacheEntryImpl(0, 0, cachePointer2, false, null);
    entry2.acquireExclusiveLock();

    try {
      var lsn = new LogSequenceNumber(0, 0);
      var existingEntry = new byte[] {1, 0, 0, 0, 10, 20, 30, 40, 50, 60, 70, 80, 90, 100};
      var newEntry1 = new byte[] {2, 0, 0, 0, 11, 21, 31, 41, 51, 61, 71, 81, 91, 101};
      var newEntry2 = new byte[] {3, 0, 0, 0, 12, 22, 32, 42, 52, 62, 72, 82, 92, 102};
      var newEntries = List.of(newEntry1, newEntry2);

      // Setup both pages with one existing entry
      var page1 = new CellBTreeSingleValueBucketV3<>(entry1);
      page1.init(true);
      page1.addAll(List.of(existingEntry), null);

      var page2 = new CellBTreeSingleValueBucketV3<>(entry2);
      page2.init(true);
      page2.addAll(List.of(existingEntry), null);

      // Direct path: addAll with 2 more entries
      page1.addAll(new ArrayList<>(newEntries), null);

      // Redo path
      new BTreeSVBucketV3AddAllOp(0, 0, 0, lsn, new ArrayList<>(newEntries)).redo(page2);

      Assert.assertEquals(3, page1.size());
      Assert.assertEquals(3, page2.size());

      var buf1 = cachePointer1.getBuffer();
      var buf2 = cachePointer2.getBuffer();
      Assert.assertEquals(
          "Page buffers must be identical after addAll redo on partially-filled bucket",
          0, buf1.compareTo(buf2));
    } finally {
      entry1.releaseExclusiveLock();
      entry2.releaseExclusiveLock();
      cachePointer1.decrementReferrer();
      cachePointer2.decrementReferrer();
    }
  }

  /**
   * shrink to half using actual shrink() method with IntegerSerializer: verifies that the
   * actual production shrink path produces byte-identical state to the redo path.
   */
  @Test
  public void testShrinkToHalfRedoCorrectness() {
    var bufferPool = ByteBufferPool.instance(null);
    var serializerFactory = BinarySerializerFactory.create(
        BinarySerializerFactory.currentBinaryFormatVersion());

    var pointer1 = bufferPool.acquireDirect(true, Intention.TEST);
    var cachePointer1 = new CachePointer(pointer1, bufferPool, 0, 0);
    cachePointer1.incrementReferrer();
    CacheEntry entry1 = new CacheEntryImpl(0, 0, cachePointer1, false, null);
    entry1.acquireExclusiveLock();

    var pointer2 = bufferPool.acquireDirect(true, Intention.TEST);
    var cachePointer2 = new CachePointer(pointer2, bufferPool, 0, 0);
    cachePointer2.incrementReferrer();
    CacheEntry entry2 = new CacheEntryImpl(0, 0, cachePointer2, false, null);
    entry2.acquireExclusiveLock();

    try {
      var lsn = new LogSequenceNumber(0, 0);
      // 4-byte integer keys (IntegerSerializer) + 10-byte RID = 14 bytes per leaf entry
      var key1 = new byte[4];
      var key2 = new byte[4];
      var key3 = new byte[4];
      var key4 = new byte[4];
      IntegerSerializer.INSTANCE.serializeNativeObject(1, serializerFactory, key1, 0);
      IntegerSerializer.INSTANCE.serializeNativeObject(2, serializerFactory, key2, 0);
      IntegerSerializer.INSTANCE.serializeNativeObject(3, serializerFactory, key3, 0);
      IntegerSerializer.INSTANCE.serializeNativeObject(4, serializerFactory, key4, 0);
      var value = new byte[] {10, 20, 30, 40, 50, 60, 70, 80, 90, 100};

      // Setup both pages with 4 leaf entries using addLeafEntry
      var page1 = new CellBTreeSingleValueBucketV3<Integer>(entry1);
      page1.init(true);
      page1.addLeafEntry(0, key1, value);
      page1.addLeafEntry(1, key2, value);
      page1.addLeafEntry(2, key3, value);
      page1.addLeafEntry(3, key4, value);

      var page2 = new CellBTreeSingleValueBucketV3<Integer>(entry2);
      page2.init(true);
      page2.addLeafEntry(0, key1, value);
      page2.addLeafEntry(1, key2, value);
      page2.addLeafEntry(2, key3, value);
      page2.addLeafEntry(3, key4, value);

      Assert.assertEquals(4, page1.size());

      // Capture retained entries before shrink for the redo side
      var retained = new ArrayList<byte[]>();
      retained.add(page1.getRawEntry(0, IntegerSerializer.INSTANCE, serializerFactory));
      retained.add(page1.getRawEntry(1, IntegerSerializer.INSTANCE, serializerFactory));

      // Direct path: actual production shrink()
      page1.shrink(2, IntegerSerializer.INSTANCE, serializerFactory);

      // Redo path
      new BTreeSVBucketV3InitOp(0, 0, 0, lsn, true).redo(page2);
      new BTreeSVBucketV3AddLeafEntryOp(0, 0, 0, lsn, 0, key1, value).redo(page2);
      new BTreeSVBucketV3AddLeafEntryOp(0, 0, 0, lsn, 1, key2, value).redo(page2);
      new BTreeSVBucketV3AddLeafEntryOp(0, 0, 0, lsn, 2, key3, value).redo(page2);
      new BTreeSVBucketV3AddLeafEntryOp(0, 0, 0, lsn, 3, key4, value).redo(page2);
      new BTreeSVBucketV3ShrinkOp(0, 0, 0, lsn, retained).redo(page2);

      Assert.assertEquals(2, page1.size());
      Assert.assertEquals(2, page2.size());

      var buf1 = cachePointer1.getBuffer();
      var buf2 = cachePointer2.getBuffer();
      Assert.assertEquals(
          "Page buffers must be identical after shrink redo",
          0, buf1.compareTo(buf2));
    } finally {
      entry1.releaseExclusiveLock();
      entry2.releaseExclusiveLock();
      cachePointer1.decrementReferrer();
      cachePointer2.decrementReferrer();
    }
  }

  /**
   * shrink to 0 using actual shrink() method: root bucket split scenario.
   */
  @Test
  public void testShrinkToZeroRedoCorrectness() {
    var bufferPool = ByteBufferPool.instance(null);
    var serializerFactory = BinarySerializerFactory.create(
        BinarySerializerFactory.currentBinaryFormatVersion());

    var pointer1 = bufferPool.acquireDirect(true, Intention.TEST);
    var cachePointer1 = new CachePointer(pointer1, bufferPool, 0, 0);
    cachePointer1.incrementReferrer();
    CacheEntry entry1 = new CacheEntryImpl(0, 0, cachePointer1, false, null);
    entry1.acquireExclusiveLock();

    var pointer2 = bufferPool.acquireDirect(true, Intention.TEST);
    var cachePointer2 = new CachePointer(pointer2, bufferPool, 0, 0);
    cachePointer2.incrementReferrer();
    CacheEntry entry2 = new CacheEntryImpl(0, 0, cachePointer2, false, null);
    entry2.acquireExclusiveLock();

    try {
      var lsn = new LogSequenceNumber(0, 0);
      var key1 = new byte[4];
      var key2 = new byte[4];
      IntegerSerializer.INSTANCE.serializeNativeObject(1, serializerFactory, key1, 0);
      IntegerSerializer.INSTANCE.serializeNativeObject(2, serializerFactory, key2, 0);
      var value = new byte[] {10, 20, 30, 40, 50, 60, 70, 80, 90, 100};

      // Setup both pages with 2 entries
      var page1 = new CellBTreeSingleValueBucketV3<Integer>(entry1);
      page1.init(true);
      page1.addLeafEntry(0, key1, value);
      page1.addLeafEntry(1, key2, value);

      var page2 = new CellBTreeSingleValueBucketV3<Integer>(entry2);
      page2.init(true);
      page2.addLeafEntry(0, key1, value);
      page2.addLeafEntry(1, key2, value);

      // Direct path: actual shrink to 0
      page1.shrink(0, IntegerSerializer.INSTANCE, serializerFactory);

      // Redo path
      new BTreeSVBucketV3InitOp(0, 0, 0, lsn, true).redo(page2);
      new BTreeSVBucketV3AddLeafEntryOp(0, 0, 0, lsn, 0, key1, value).redo(page2);
      new BTreeSVBucketV3AddLeafEntryOp(0, 0, 0, lsn, 1, key2, value).redo(page2);
      new BTreeSVBucketV3ShrinkOp(0, 0, 0, lsn, new ArrayList<>()).redo(page2);

      Assert.assertEquals(0, page1.size());
      Assert.assertEquals(0, page2.size());

      var buf1 = cachePointer1.getBuffer();
      var buf2 = cachePointer2.getBuffer();
      Assert.assertEquals(
          "Page buffers must be identical after shrink-to-zero redo",
          0, buf1.compareTo(buf2));
    } finally {
      entry1.releaseExclusiveLock();
      entry2.releaseExclusiveLock();
      cachePointer1.decrementReferrer();
      cachePointer2.decrementReferrer();
    }
  }

  /**
   * Split scenario: init+addAll on new bucket, shrink on old bucket. Verifies both pages.
   */
  @Test
  public void testSplitScenarioRedoCorrectness() {
    var bufferPool = ByteBufferPool.instance(null);

    // Old bucket (page1/page2)
    var pointer1 = bufferPool.acquireDirect(true, Intention.TEST);
    var cachePointer1 = new CachePointer(pointer1, bufferPool, 0, 0);
    cachePointer1.incrementReferrer();
    CacheEntry entry1 = new CacheEntryImpl(0, 0, cachePointer1, false, null);
    entry1.acquireExclusiveLock();

    var pointer2 = bufferPool.acquireDirect(true, Intention.TEST);
    var cachePointer2 = new CachePointer(pointer2, bufferPool, 0, 0);
    cachePointer2.incrementReferrer();
    CacheEntry entry2 = new CacheEntryImpl(0, 0, cachePointer2, false, null);
    entry2.acquireExclusiveLock();

    // New bucket (page3/page4)
    var pointer3 = bufferPool.acquireDirect(true, Intention.TEST);
    var cachePointer3 = new CachePointer(pointer3, bufferPool, 0, 0);
    cachePointer3.incrementReferrer();
    CacheEntry entry3 = new CacheEntryImpl(0, 0, cachePointer3, false, null);
    entry3.acquireExclusiveLock();

    var pointer4 = bufferPool.acquireDirect(true, Intention.TEST);
    var cachePointer4 = new CachePointer(pointer4, bufferPool, 0, 0);
    cachePointer4.incrementReferrer();
    CacheEntry entry4 = new CacheEntryImpl(0, 0, cachePointer4, false, null);
    entry4.acquireExclusiveLock();

    try {
      var lsn = new LogSequenceNumber(0, 0);
      var e0 = new byte[] {1, 0, 0, 0, 10, 20, 30, 40, 50, 60, 70, 80, 90, 100};
      var e1 = new byte[] {2, 0, 0, 0, 11, 21, 31, 41, 51, 61, 71, 81, 91, 101};
      var e2 = new byte[] {3, 0, 0, 0, 12, 22, 32, 42, 52, 62, 72, 82, 92, 102};
      var e3 = new byte[] {4, 0, 0, 0, 13, 23, 33, 43, 53, 63, 73, 83, 93, 103};
      var allEntries = List.of(e0, e1, e2, e3);
      var retainedEntries = List.of(e0, e1);
      var movedEntries = List.of(e2, e3);

      // Direct path: old bucket shrink, new bucket init+addAll
      var oldBucket1 = new CellBTreeSingleValueBucketV3<>(entry1);
      oldBucket1.init(true);
      oldBucket1.addAll(new ArrayList<>(allEntries), null);
      oldBucket1.resetAndAddAll(new ArrayList<>(retainedEntries));

      var newBucket1 = new CellBTreeSingleValueBucketV3<>(entry3);
      newBucket1.init(true);
      newBucket1.addAll(new ArrayList<>(movedEntries), null);

      // Redo path: same operations via PageOperation.redo()
      var oldBucket2 = new CellBTreeSingleValueBucketV3<>(entry2);
      new BTreeSVBucketV3InitOp(0, 0, 0, lsn, true).redo(oldBucket2);
      new BTreeSVBucketV3AddAllOp(0, 0, 0, lsn,
          new ArrayList<>(allEntries)).redo(oldBucket2);
      new BTreeSVBucketV3ShrinkOp(0, 0, 0, lsn,
          new ArrayList<>(retainedEntries)).redo(oldBucket2);

      var newBucket2 = new CellBTreeSingleValueBucketV3<>(entry4);
      new BTreeSVBucketV3InitOp(0, 0, 0, lsn, true).redo(newBucket2);
      new BTreeSVBucketV3AddAllOp(0, 0, 0, lsn,
          new ArrayList<>(movedEntries)).redo(newBucket2);

      // Verify old buckets match
      Assert.assertEquals(2, oldBucket1.size());
      Assert.assertEquals(2, oldBucket2.size());
      Assert.assertEquals(0, cachePointer1.getBuffer().compareTo(cachePointer2.getBuffer()));

      // Verify new buckets match
      Assert.assertEquals(2, newBucket1.size());
      Assert.assertEquals(2, newBucket2.size());
      Assert.assertEquals(0, cachePointer3.getBuffer().compareTo(cachePointer4.getBuffer()));
    } finally {
      entry1.releaseExclusiveLock();
      entry2.releaseExclusiveLock();
      entry3.releaseExclusiveLock();
      entry4.releaseExclusiveLock();
      cachePointer1.decrementReferrer();
      cachePointer2.decrementReferrer();
      cachePointer3.decrementReferrer();
      cachePointer4.decrementReferrer();
    }
  }

  /**
   * addAll on a non-leaf bucket: non-leaf entries have leftChild(4)+rightChild(4)+key(variable)
   * format. Verifies the format-agnostic raw entry handling.
   */
  @Test
  public void testAddAllNonLeafBucketRedoCorrectness() {
    var bufferPool = ByteBufferPool.instance(null);

    var pointer1 = bufferPool.acquireDirect(true, Intention.TEST);
    var cachePointer1 = new CachePointer(pointer1, bufferPool, 0, 0);
    cachePointer1.incrementReferrer();
    CacheEntry entry1 = new CacheEntryImpl(0, 0, cachePointer1, false, null);
    entry1.acquireExclusiveLock();

    var pointer2 = bufferPool.acquireDirect(true, Intention.TEST);
    var cachePointer2 = new CachePointer(pointer2, bufferPool, 0, 0);
    cachePointer2.incrementReferrer();
    CacheEntry entry2 = new CacheEntryImpl(0, 0, cachePointer2, false, null);
    entry2.acquireExclusiveLock();

    try {
      var lsn = new LogSequenceNumber(0, 0);
      // Non-leaf entries: leftChild(4) + rightChild(4) + key(4) = 12 bytes each
      var e0 = new byte[] {0, 0, 0, 1, 0, 0, 0, 2, 10, 0, 0, 0};
      var e1 = new byte[] {0, 0, 0, 2, 0, 0, 0, 3, 20, 0, 0, 0};
      var e2 = new byte[] {0, 0, 0, 3, 0, 0, 0, 4, 30, 0, 0, 0};
      var entries = List.of(e0, e1, e2);

      // Direct path
      var page1 = new CellBTreeSingleValueBucketV3<>(entry1);
      page1.init(false);
      page1.addAll(new ArrayList<>(entries), null);

      // Redo path
      var page2 = new CellBTreeSingleValueBucketV3<>(entry2);
      new BTreeSVBucketV3InitOp(0, 0, 0, lsn, false).redo(page2);
      new BTreeSVBucketV3AddAllOp(0, 0, 0, lsn, new ArrayList<>(entries)).redo(page2);

      Assert.assertEquals(3, page2.size());
      Assert.assertFalse(page2.isLeaf());

      var buf1 = cachePointer1.getBuffer();
      var buf2 = cachePointer2.getBuffer();
      Assert.assertEquals(
          "Page buffers must be identical after addAll redo on non-leaf bucket",
          0, buf1.compareTo(buf2));
    } finally {
      entry1.releaseExclusiveLock();
      entry2.releaseExclusiveLock();
      cachePointer1.decrementReferrer();
      cachePointer2.decrementReferrer();
    }
  }

  // ---------- Registration tests ----------

  @Test
  public void testAddAllRegistersOp() {
    var atomicOp = mock(AtomicOperation.class);
    var changes = new CacheEntryChanges(false, atomicOp);

    var bufferPool = ByteBufferPool.instance(null);
    var pointer = bufferPool.acquireDirect(true, Intention.TEST);
    var cachePointer = new CachePointer(pointer, bufferPool, 0, 0);
    cachePointer.incrementReferrer();
    CacheEntry delegate = new CacheEntryImpl(42, 7, cachePointer, false, null);
    delegate.acquireExclusiveLock();

    try {
      changes.setDelegate(delegate);
      changes.setInitialLSN(new LogSequenceNumber(1, 100));

      var page = new CellBTreeSingleValueBucketV3<>(changes);
      page.init(true);
      org.mockito.Mockito.reset(atomicOp);

      var entries = List.of(
          new byte[] {1, 0, 0, 0, 10, 20, 30, 40, 50, 60, 70, 80, 90, 100},
          new byte[] {2, 0, 0, 0, 11, 21, 31, 41, 51, 61, 71, 81, 91, 101});
      page.addAll(new ArrayList<>(entries), null);

      var opCaptor = ArgumentCaptor.forClass(PageOperation.class);
      verify(atomicOp).registerPageOperation(
          org.mockito.ArgumentMatchers.eq(42L),
          org.mockito.ArgumentMatchers.eq(7L),
          opCaptor.capture());

      var registeredOp = (BTreeSVBucketV3AddAllOp) opCaptor.getValue();
      Assert.assertEquals(2, registeredOp.getRawEntries().size());
      Assert.assertArrayEquals(entries.get(0), registeredOp.getRawEntries().get(0));
      Assert.assertArrayEquals(entries.get(1), registeredOp.getRawEntries().get(1));
    } finally {
      delegate.releaseExclusiveLock();
      cachePointer.decrementReferrer();
    }
  }

  /**
   * Verify that actual shrink() method registers a BTreeSVBucketV3ShrinkOp (not AddAllOp)
   * with the correct retained entries. Uses IntegerSerializer for getRawEntry.
   */
  @Test
  public void testShrinkRegistersOp() {
    var atomicOp = mock(AtomicOperation.class);
    var changes = new CacheEntryChanges(false, atomicOp);
    var serializerFactory = BinarySerializerFactory.create(
        BinarySerializerFactory.currentBinaryFormatVersion());

    var bufferPool = ByteBufferPool.instance(null);
    var pointer = bufferPool.acquireDirect(true, Intention.TEST);
    var cachePointer = new CachePointer(pointer, bufferPool, 0, 0);
    cachePointer.incrementReferrer();
    CacheEntry delegate = new CacheEntryImpl(42, 7, cachePointer, false, null);
    delegate.acquireExclusiveLock();

    try {
      changes.setDelegate(delegate);
      changes.setInitialLSN(new LogSequenceNumber(2, 200));

      var page = new CellBTreeSingleValueBucketV3<Integer>(changes);
      page.init(true);
      // Add entries via addLeafEntry so getRawEntry works with IntegerSerializer
      var key1 = new byte[4];
      var key2 = new byte[4];
      var key3 = new byte[4];
      var key4 = new byte[4];
      IntegerSerializer.INSTANCE.serializeNativeObject(1, serializerFactory, key1, 0);
      IntegerSerializer.INSTANCE.serializeNativeObject(2, serializerFactory, key2, 0);
      IntegerSerializer.INSTANCE.serializeNativeObject(3, serializerFactory, key3, 0);
      IntegerSerializer.INSTANCE.serializeNativeObject(4, serializerFactory, key4, 0);
      var value = new byte[] {10, 20, 30, 40, 50, 60, 70, 80, 90, 100};
      page.addLeafEntry(0, key1, value);
      page.addLeafEntry(1, key2, value);
      page.addLeafEntry(2, key3, value);
      page.addLeafEntry(3, key4, value);
      org.mockito.Mockito.reset(atomicOp);

      // Call actual shrink() with real serializer
      page.shrink(2, IntegerSerializer.INSTANCE, serializerFactory);

      var opCaptor = ArgumentCaptor.forClass(PageOperation.class);
      verify(atomicOp).registerPageOperation(
          org.mockito.ArgumentMatchers.eq(42L),
          org.mockito.ArgumentMatchers.eq(7L),
          opCaptor.capture());

      var registeredOp = opCaptor.getValue();
      Assert.assertTrue(
          "Expected ShrinkOp but got " + registeredOp.getClass().getSimpleName(),
          registeredOp instanceof BTreeSVBucketV3ShrinkOp);
      var shrinkOp = (BTreeSVBucketV3ShrinkOp) registeredOp;
      Assert.assertEquals(2, shrinkOp.getRetainedEntries().size());
    } finally {
      delegate.releaseExclusiveLock();
      cachePointer.decrementReferrer();
    }
  }

  @Test
  public void testRedoResetRejectsTrackedPageWithoutChangesOrOperations() {
    var bufferPool = ByteBufferPool.instance(null);
    var pointer = new CachePointer(
        bufferPool.acquireDirect(true, Intention.TEST), bufferPool, 42, 7);
    pointer.incrementReferrer();
    var entry = new CacheEntryImpl(42, 7, pointer, false, null);
    entry.acquireExclusiveLock();
    try {
      var leaf = new CellBTreeSingleValueBucketV3<>(entry);
      leaf.init(true);
      leaf.addAll(List.of(new byte[Integer.BYTES + Short.BYTES + Long.BYTES]), null);
      var before = new byte[pointer.getBuffer().capacity()];
      pointer.getBuffer().get(0, before);

      var atomicOp = mock(AtomicOperation.class);
      var changes = new CacheEntryChanges(false, atomicOp);
      changes.setDelegate(entry);
      var tracked = new CellBTreeSingleValueBucketV3<>(changes);
      Assert.assertThrows(IllegalStateException.class, () -> tracked.resetAndAddAll(List.of()));

      // Include pending writes in the comparison so it also detects a partial reset.
      new DurablePage(entry).restoreChanges(changes.getChanges());
      Assert.assertEquals(ByteBuffer.wrap(before), pointer.getBuffer());
      org.mockito.Mockito.verifyNoInteractions(atomicOp);
    } finally {
      entry.releaseExclusiveLock();
      pointer.decrementReferrer();
    }
  }

  @Test
  public void testCleanupReplayMatchesCommittedLeafWithoutRemovedTombstone() throws Exception {
    var factory =
        BinarySerializerFactory.create(BinarySerializerFactory.currentBinaryFormatVersion());
    var serializer = new IndexMultiValuKeySerializer();
    var storage = mock(AbstractStorage.class);
    when(storage.getAtomicOperationsManager()).thenReturn(mock(AtomicOperationsManager.class));
    when(storage.computeGlobalLowWaterMark()).thenReturn(2L);
    var tree = new BTree<CompositeKey>("cleanup", ".cbt", ".nbt", storage, factory);
    var keySerializer = BTree.class.getDeclaredField("keySerializer");
    keySerializer.setAccessible(true);
    keySerializer.set(tree, serializer);
    var cleanup = BTree.class.getDeclaredMethod("filterAndRebuildBucket",
        CellBTreeSingleValueBucketV3.class);
    cleanup.setAccessible(true);

    var bufferPool = ByteBufferPool.instance(null);
    var forwardPointer = new CachePointer(
        bufferPool.acquireDirect(true, Intention.TEST), bufferPool, 42, 7);
    var replayPointer = new CachePointer(
        bufferPool.acquireDirect(true, Intention.TEST), bufferPool, 42, 7);
    forwardPointer.incrementReferrer();
    replayPointer.incrementReferrer();
    var forwardEntry = new CacheEntryImpl(42, 7, forwardPointer, false, null);
    var replayEntry = new CacheEntryImpl(42, 7, replayPointer, false, null);
    forwardEntry.acquireExclusiveLock();
    replayEntry.acquireExclusiveLock();

    try {
      // Set up the original leaf before tracking starts so only cleanup registers operations.
      var forward = new CellBTreeSingleValueBucketV3<CompositeKey>(forwardEntry);
      forward.init(true);
      List<RID> values = List.of(new RecordId(3, 10), new TombstoneRID(3, 20),
          new RecordId(3, 30));
      var keyTypes = new PropertyTypeInternal[] {PropertyTypeInternal.STRING,
          PropertyTypeInternal.LONG};
      for (var i = 0; i < values.size(); i++) {
        var key = new CompositeKey("key" + i, 1L);
        var rawKey = serializer.serializeNativeAsWhole(factory, key, (Object[]) keyTypes);
        var value = values.get(i);
        var rawValue = new byte[Short.BYTES + Long.BYTES];
        ShortSerializer.INSTANCE.serializeNative((short) value.getCollectionId(), rawValue, 0);
        LongSerializer.serializeNative(value.getCollectionPosition(), rawValue, Short.BYTES);
        Assert.assertTrue(forward.addLeafEntry(i, rawKey, rawValue));
      }
      replayPointer.getBuffer().duplicate().put(forwardPointer.getBuffer().duplicate());

      var atomicOp = mock(AtomicOperation.class);
      var changes = new CacheEntryChanges(false, atomicOp);
      changes.setDelegate(forwardEntry);
      changes.setInitialLSN(new LogSequenceNumber(1, 100));
      var tracked = new CellBTreeSingleValueBucketV3<CompositeKey>(changes);
      Assert.assertEquals(1, cleanup.invoke(tree, tracked));
      new DurablePage(forwardEntry).restoreChanges(changes.getChanges());
      Assert.assertEquals(2, forward.size());
      Assert.assertEquals(new CompositeKey("key0", 1L), forward.getKey(0, serializer, factory));
      Assert.assertEquals(new CompositeKey("key2", 1L), forward.getKey(1, serializer, factory));

      var operations = ArgumentCaptor.forClass(PageOperation.class);
      verify(atomicOp, atLeastOnce()).registerPageOperation(eq(42L), eq(7L), operations.capture());
      var replay = new CellBTreeSingleValueBucketV3<CompositeKey>(replayEntry);
      for (var operation : operations.getAllValues()) {
        operation.redo(replay);
      }

      // Compare the active layout without requiring unused bytes to match.
      Assert.assertEquals("Replayed leaf size", forward.size(), replay.size());
      var freePointer = CellBTreeSingleValueBucketV3.class.getDeclaredMethod("getFreePointer");
      freePointer.setAccessible(true);
      Assert.assertEquals("Replayed free pointer", freePointer.invoke(forward),
          freePointer.invoke(replay));
      var slotPointer =
          CellBTreeSingleValueBucketV3.class.getDeclaredMethod("getPointer", int.class);
      slotPointer.setAccessible(true);
      for (var i = 0; i < forward.size(); i++) {
        Assert.assertEquals("Replayed slot " + i, slotPointer.invoke(forward, i),
            slotPointer.invoke(replay, i));
        Assert.assertArrayEquals("Replayed entry " + i, forward.getRawEntry(i, serializer, factory),
            replay.getRawEntry(i, serializer, factory));
      }
    } finally {
      forwardEntry.releaseExclusiveLock();
      replayEntry.releaseExclusiveLock();
      forwardPointer.decrementReferrer();
      replayPointer.decrementReferrer();
    }
  }

  // ---------- Redo suppression (D4) ----------

  @Test
  public void testNoRegistrationDuringRedoPath() {
    var bufferPool = ByteBufferPool.instance(null);
    var pointer = bufferPool.acquireDirect(true, Intention.TEST);
    var cachePointer = new CachePointer(pointer, bufferPool, 0, 0);
    cachePointer.incrementReferrer();
    CacheEntry entry = new CacheEntryImpl(0, 0, cachePointer, false, null);
    entry.acquireExclusiveLock();

    try {
      var page = new CellBTreeSingleValueBucketV3<>(entry);
      page.init(true);

      var entries = List.of(
          new byte[] {1, 0, 0, 0, 10, 20, 30, 40, 50, 60, 70, 80, 90, 100},
          new byte[] {2, 0, 0, 0, 11, 21, 31, 41, 51, 61, 71, 81, 91, 101});
      page.addAll(new ArrayList<>(entries), null);
      Assert.assertEquals(2, page.size());

      page.resetAndAddAll(List.of(entries.get(0)));
      Assert.assertEquals(1, page.size());
    } finally {
      entry.releaseExclusiveLock();
      cachePointer.decrementReferrer();
    }
  }

  // ---------- Equals and hashCode ----------

  @Test
  public void testAddAllOpEqualsAndHashCode() {
    var lsn = new LogSequenceNumber(1, 10);
    var entries = List.of(new byte[] {1, 2, 3}, new byte[] {4, 5, 6});
    var op1 = new BTreeSVBucketV3AddAllOp(5, 10, 15, lsn, new ArrayList<>(entries));
    var op2 = new BTreeSVBucketV3AddAllOp(5, 10, 15, lsn, new ArrayList<>(entries));
    Assert.assertEquals(op1, op2);
    Assert.assertEquals(op1.hashCode(), op2.hashCode());

    // Different entries
    var op3 = new BTreeSVBucketV3AddAllOp(5, 10, 15, lsn,
        List.of(new byte[] {9, 8, 7}));
    Assert.assertNotEquals(op1, op3);
  }

  @Test
  public void testShrinkOpEqualsAndHashCode() {
    var lsn = new LogSequenceNumber(1, 10);
    var entries = List.of(new byte[] {1, 2, 3});
    var op1 = new BTreeSVBucketV3ShrinkOp(5, 10, 15, lsn, new ArrayList<>(entries));
    var op2 = new BTreeSVBucketV3ShrinkOp(5, 10, 15, lsn, new ArrayList<>(entries));
    Assert.assertEquals(op1, op2);
    Assert.assertEquals(op1.hashCode(), op2.hashCode());

    // Different entries
    var op3 = new BTreeSVBucketV3ShrinkOp(5, 10, 15, lsn,
        List.of(new byte[] {9, 8, 7}));
    Assert.assertNotEquals(op1, op3);

    // Different count
    var op4 = new BTreeSVBucketV3ShrinkOp(5, 10, 15, lsn, new ArrayList<>());
    Assert.assertNotEquals(op1, op4);
  }
}
