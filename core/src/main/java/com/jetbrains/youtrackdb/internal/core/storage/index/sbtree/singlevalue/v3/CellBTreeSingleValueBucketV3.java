/*
 *
 *
 *  *
 *  *  Licensed under the Apache License, Version 2.0 (the "License");
 *  *  you may not use this file except in compliance with the License.
 *  *  You may obtain a copy of the License at
 *  *
 *  *       http://www.apache.org/licenses/LICENSE-2.0
 *  *
 *  *  Unless required by applicable law or agreed to in writing, software
 *  *  distributed under the License is distributed on an "AS IS" BASIS,
 *  *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  *  See the License for the specific language governing permissions and
 *  *  limitations under the License.
 *  *
 *
 *
 */

package com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3;

import com.jetbrains.youtrackdb.internal.common.comparator.DefaultComparator;
import com.jetbrains.youtrackdb.internal.common.serialization.types.BinarySerializer;
import com.jetbrains.youtrackdb.internal.common.serialization.types.ByteSerializer;
import com.jetbrains.youtrackdb.internal.common.serialization.types.IntegerSerializer;
import com.jetbrains.youtrackdb.internal.common.serialization.types.LongSerializer;
import com.jetbrains.youtrackdb.internal.common.serialization.types.ShortSerializer;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.id.SnapshotMarkerRID;
import com.jetbrains.youtrackdb.internal.core.id.TombstoneRID;
import com.jetbrains.youtrackdb.internal.core.serialization.serializer.binary.BinarySerializerFactory;
import com.jetbrains.youtrackdb.internal.core.storage.cache.CacheEntry;
import com.jetbrains.youtrackdb.internal.core.storage.cache.OptimisticReadFailedException;
import com.jetbrains.youtrackdb.internal.core.storage.cache.OptimisticReadScope;
import com.jetbrains.youtrackdb.internal.core.storage.cache.PageView;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.CacheEntryChanges;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.base.DurablePage;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * A durable page bucket for the v3 cell-based B-tree that maps single keys to single RID values.
 *
 * @since 8/7/13
 */
public final class CellBTreeSingleValueBucketV3<K> extends DurablePage {

  private static final int RID_SIZE = ShortSerializer.SHORT_SIZE + LongSerializer.LONG_SIZE;

  private static final int FREE_POINTER_OFFSET = NEXT_FREE_POSITION;
  private static final int SIZE_OFFSET = FREE_POINTER_OFFSET + IntegerSerializer.INT_SIZE;
  private static final int IS_LEAF_OFFSET = SIZE_OFFSET + IntegerSerializer.INT_SIZE;
  private static final int LEFT_SIBLING_OFFSET = IS_LEAF_OFFSET + ByteSerializer.BYTE_SIZE;
  private static final int RIGHT_SIBLING_OFFSET = LEFT_SIBLING_OFFSET + LongSerializer.LONG_SIZE;

  private static final int NEXT_FREE_LIST_PAGE_OFFSET = NEXT_FREE_POSITION;

  private static final int POSITIONS_ARRAY_OFFSET =
      RIGHT_SIBLING_OFFSET + LongSerializer.LONG_SIZE;

  private final Comparator<? super K> comparator = DefaultComparator.INSTANCE;

  public CellBTreeSingleValueBucketV3(final CacheEntry cacheEntry) {
    super(cacheEntry);
  }

  public CellBTreeSingleValueBucketV3(final PageView pageView) {
    super(pageView);
  }

  // Keep only header fields and the current entry, not a copy of the page.
  static final class CursorPage {

    // The serializers use fixed-size metadata to size a key. The small prefix also
    // covers formats that store more than one length field.
    private static final int KEY_SIZE_PREFIX = 32;

    private ByteBuffer bytes = ByteBuffer.allocate(KEY_SIZE_PREFIX).order(ByteOrder.nativeOrder());
    int size;
    boolean leaf;
    private int free;
    private long sibling;
    private int length;

    void readHeader(ByteBuffer source, OptimisticReadScope scope, boolean forward) {
      int capturedFree = source.getInt(FREE_POINTER_OFFSET);
      int capturedSize = source.getInt(SIZE_OFFSET);
      byte type = source.get(IS_LEAF_OFFSET);
      long link = source.getLong(forward ? RIGHT_SIBLING_OFFSET : LEFT_SIBLING_OFFSET);
      if (capturedFree < POSITIONS_ARRAY_OFFSET || capturedFree > source.limit()
          || capturedSize < 0
          || capturedSize > (capturedFree - POSITIONS_ARRAY_OFFSET) / Integer.BYTES
          || (type != 0 && type != 1)) {
        throw OptimisticReadFailedException.INSTANCE;
      }
      scope.validateLastOrThrow();
      free = capturedFree;
      size = capturedSize;
      leaf = type == 1;
      sibling = link;
    }

    private int entryOffset(ByteBuffer source, OptimisticReadScope scope, int slot) {
      if (slot < 0 || slot >= size) {
        throw OptimisticReadFailedException.INSTANCE;
      }
      int offset = source.getInt(POSITIONS_ARRAY_OFFSET + slot * Integer.BYTES);
      int overhead = leaf ? RID_SIZE : 2 * Integer.BYTES;
      if (offset < free || offset >= source.limit() - overhead) {
        throw OptimisticReadFailedException.INSTANCE;
      }
      scope.validateLastOrThrow();
      return offset;
    }

    int child(ByteBuffer source, OptimisticReadScope scope, int slot, boolean right) {
      int offset = entryOffset(source, scope, slot);
      int child = source.getInt(offset + (right ? Integer.BYTES : 0));
      scope.validateLastOrThrow();
      return child;
    }

    long sibling() {
      return sibling;
    }

    void readKey(ByteBuffer source, OptimisticReadScope scope, int slot,
        BinarySerializer<?> serializer, BinarySerializerFactory factory) {
      int offset = entryOffset(source, scope, slot) + (leaf ? 0 : 2 * Integer.BYTES);
      int trailing = leaf ? RID_SIZE : 0;
      int maxLength = source.limit() - offset - trailing;
      int keyLength;
      if (serializer.isFixedLength()) {
        keyLength = serializer.getFixedLength();
      } else {
        int prefix = Math.min(KEY_SIZE_PREFIX, maxLength);
        bytes.limit(prefix);
        bytes.put(0, source, offset, prefix);
        scope.validateLastOrThrow();
        keyLength = serializer.getObjectSizeInByteBuffer(factory, 0, bytes);
      }
      if (keyLength <= 0 || keyLength > maxLength) {
        throw OptimisticReadFailedException.INSTANCE;
      }
      int total = keyLength + trailing;
      if (bytes.capacity() < total) {
        bytes = ByteBuffer.allocate(total).order(ByteOrder.nativeOrder());
      }
      bytes.limit(total);
      bytes.put(0, source, offset, total);
      scope.validateLastOrThrow();
      length = keyLength;
    }

    <K> K key(BinarySerializer<K> serializer, BinarySerializerFactory factory) {
      return serializer.deserializeFromByteBufferObject(factory, 0, bytes);
    }

    boolean matches(byte[] anchor) {
      return Arrays.equals(bytes.array(), 0, length, anchor, 0, anchor.length);
    }

    byte[] anchor() {
      return Arrays.copyOf(bytes.array(), length);
    }

    RID value() {
      return decodeRID(bytes.getShort(length), bytes.getLong(length + Short.BYTES));
    }
  }

  public void switchBucketType() {
    if (!isEmpty()) {
      throw new IllegalStateException(
          "Type of bucket can be changed only bucket if bucket is empty");
    }

    final var isLeaf = isLeaf();
    if (isLeaf) {
      setByteValue(IS_LEAF_OFFSET, (byte) 0);
    } else {
      setByteValue(IS_LEAF_OFFSET, (byte) 1);
    }

    var cacheEntry = getCacheEntry();
    if (cacheEntry instanceof CacheEntryChanges cec) {
      cec.registerPageOperation(
          new BTreeSVBucketV3SwitchBucketTypeOp(
              cacheEntry.getPageIndex(), cacheEntry.getFileId(),
              0, cec.getInitialLSN()));
    }
  }

  public void init(boolean isLeaf) {
    setFreePointer(MAX_PAGE_SIZE_BYTES);
    setSize(0);

    setByteValue(IS_LEAF_OFFSET, (byte) (isLeaf ? 1 : 0));
    setLongValue(LEFT_SIBLING_OFFSET, -1);
    setLongValue(RIGHT_SIBLING_OFFSET, -1);

    var cacheEntry = getCacheEntry();
    if (cacheEntry instanceof CacheEntryChanges cec) {
      cec.registerPageOperation(
          new BTreeSVBucketV3InitOp(
              cacheEntry.getPageIndex(), cacheEntry.getFileId(),
              0, cec.getInitialLSN(), isLeaf));
    }
  }

  public boolean isEmpty() {
    return size() == 0;
  }

  public int find(final K key, final BinarySerializer<K> keySerializer,
      BinarySerializerFactory serializerFactory) {
    var low = 0;
    var high = size() - 1;

    while (low <= high) {
      final var mid = (low + high) >>> 1;
      final var midVal = getKey(mid, keySerializer, serializerFactory);
      final var cmp = comparator.compare(midVal, key);

      if (cmp < 0) {
        low = mid + 1;
      } else if (cmp > 0) {
        high = mid - 1;
      } else {
        return mid; // key found
      }
    }

    return -(low + 1); // key not found.
  }

  /**
   * Binary search using a pre-serialized search key, comparing directly in the page buffer
   * without deserializing on-page keys. Eliminates object allocation during search.
   */
  public int find(final byte[] serializedKey, final BinarySerializer<K> keySerializer,
      BinarySerializerFactory serializerFactory) {
    var low = 0;
    var high = size() - 1;

    while (low <= high) {
      final var mid = (low + high) >>> 1;
      var entryPosition = getPointer(mid);

      if (!isLeaf()) {
        entryPosition += 2 * IntegerSerializer.INT_SIZE;
      }

      final var cmp = compareKeyInDirectMemory(
          keySerializer, serializerFactory, entryPosition, serializedKey, 0);

      if (cmp < 0) {
        low = mid + 1;
      } else if (cmp > 0) {
        high = mid - 1;
      } else {
        return mid;
      }
    }

    return -(low + 1);
  }

  public int removeLeafEntry(final int entryIndex, byte[] key) {
    final var entryPosition = getPointer(entryIndex);

    final int entrySize;
    if (isLeaf()) {
      entrySize = key.length + RID_SIZE;
    } else {
      throw new IllegalStateException("Remove is applies to leaf buckets only");
    }

    var pointers = getPointers();
    var size = pointers.length;
    var startChanging = size;
    if (entryIndex < size - 1) {
      for (var i = entryIndex + 1; i < size; i++) {
        if (pointers[i] < entryPosition) {
          pointers[i] += entrySize;
        }
      }
      setPointersOffset(entryIndex, pointers, entryIndex + 1);
      startChanging = entryIndex;
    }
    for (var i = 0; i < startChanging; i++) {
      if (pointers[i] < entryPosition) {
        setPointer(i, pointers[i] + entrySize);
      }
    }
    size--;
    setSize(size);

    final var freePointer = getFreePointer();
    if (size > 0 && entryPosition > freePointer) {
      moveData(freePointer, freePointer + entrySize, entryPosition - freePointer);
    }

    setFreePointer(freePointer + entrySize);

    var cacheEntry = getCacheEntry();
    if (cacheEntry instanceof CacheEntryChanges cec) {
      cec.registerPageOperation(
          new BTreeSVBucketV3RemoveLeafEntryOp(
              cacheEntry.getPageIndex(), cacheEntry.getFileId(),
              0, cec.getInitialLSN(), entryIndex, key));
    }

    return size;
  }

  private int getSize() {
    return getIntValue(SIZE_OFFSET);
  }

  public int removeNonLeafEntry(
      final int entryIndex,
      boolean removeLeftChildPointer,
      final BinarySerializer<K> keySerializer, BinarySerializerFactory serializerFactory) {
    if (isLeaf()) {
      throw new IllegalStateException("Remove is applied to non-leaf buckets only");
    }

    final var entryPosition = getPointer(entryIndex);
    final var keySize =
        getObjectSizeInDirectMemory(keySerializer, serializerFactory,
            entryPosition + 2 * IntegerSerializer.INT_SIZE);
    final var key = getBinaryValue(entryPosition + 2 * IntegerSerializer.INT_SIZE, keySize);

    return removeNonLeafEntry(entryIndex, key, removeLeftChildPointer);
  }

  public int removeNonLeafEntry(
      final int entryIndex, final byte[] key, boolean removeLeftChildPointer) {
    if (isLeaf()) {
      throw new IllegalStateException("Remove is applied to non-leaf buckets only");
    }

    final var entryPosition = getPointer(entryIndex);
    final var entrySize = key.length + 2 * IntegerSerializer.INT_SIZE;

    final var leftChild = getIntValue(entryPosition);
    final var rightChild = getIntValue(entryPosition + IntegerSerializer.INT_SIZE);

    var pointers = getPointers();
    var size = pointers.length;
    var startChanging = size;
    if (entryIndex < size - 1) {
      for (var i = entryIndex + 1; i < size; i++) {
        if (pointers[i] < entryPosition) {
          pointers[i] += entrySize;
        }
      }
      setPointersOffset(entryIndex, pointers, entryIndex + 1);
      startChanging = entryIndex;
    }
    for (var i = 0; i < startChanging; i++) {
      if (pointers[i] < entryPosition) {
        setPointer(i, pointers[i] + entrySize);
      }
    }
    size--;
    setSize(size);

    final var freePointer = getFreePointer();
    if (size > 0 && entryPosition > freePointer) {
      moveData(freePointer, freePointer + entrySize, entryPosition - freePointer);
    }

    setFreePointer(freePointer + entrySize);

    if (size > 0) {
      final var childPointer = removeLeftChildPointer ? rightChild : leftChild;

      if (entryIndex > 0) {
        final var prevEntryPosition = getPointer(entryIndex - 1);
        setIntValue(prevEntryPosition + IntegerSerializer.INT_SIZE, childPointer);
      }
      if (entryIndex < size) {
        final var nextEntryPosition = getPointer(entryIndex);
        setIntValue(nextEntryPosition, childPointer);
      }
    }

    // Register in byte[] overload only (not the serializer convenience overload)
    // to avoid double-registration per T5-5/R1/R15.
    var cacheEntry = getCacheEntry();
    if (cacheEntry instanceof CacheEntryChanges cec) {
      cec.registerPageOperation(
          new BTreeSVBucketV3RemoveNonLeafEntryOp(
              cacheEntry.getPageIndex(), cacheEntry.getFileId(),
              0, cec.getInitialLSN(), entryIndex, key, removeLeftChildPointer));
    }

    return size;
  }

  public int[] getPointers() {
    var size = getSize();
    return getIntArray(POSITIONS_ARRAY_OFFSET, size);
  }

  public void setPointersOffset(int position, int[] pointers, int pointersOffset) {
    setIntArray(
        POSITIONS_ARRAY_OFFSET + position * IntegerSerializer.INT_SIZE, pointers, pointersOffset);
  }

  public int size() {
    return getSize();
  }

  public CellBTreeSingleValueEntryV3<K> getEntry(
      final int entryIndex, final BinarySerializer<K> keySerializer,
      BinarySerializerFactory serializerFactory) {
    var entryPosition = getPointer(entryIndex);

    if (isLeaf()) {
      final K key;

      key = deserializeFromDirectMemory(keySerializer, serializerFactory, entryPosition);

      entryPosition += getObjectSizeInDirectMemory(keySerializer, serializerFactory, entryPosition);

      final int collectionId = getShortValue(entryPosition);
      final var collectionPosition = getLongValue(entryPosition + ShortSerializer.SHORT_SIZE);

      var ridValue = decodeRID(collectionId, collectionPosition);
      return new CellBTreeSingleValueEntryV3<>(-1, -1, key, ridValue);
    } else {
      final var leftChild = getIntValue(entryPosition);
      entryPosition += IntegerSerializer.INT_SIZE;

      final var rightChild = getIntValue(entryPosition);
      entryPosition += IntegerSerializer.INT_SIZE;

      final var key = deserializeFromDirectMemory(keySerializer, serializerFactory, entryPosition);

      return new CellBTreeSingleValueEntryV3<>(leftChild, rightChild, key, null);
    }
  }

  // Invariant: live RecordId values stored in the B-tree index always have non-negative
  // collectionId and non-negative collectionPosition. Temporary RIDs (negative position)
  // and invalid RIDs (collectionId = -1) must never reach the index. The encoding uses
  // negative collectionId for TombstoneRID and negative collectionPosition for
  // SnapshotMarkerRID, which would collide with negative-valued live RIDs if the
  // invariant were violated.
  static RID decodeRID(int collectionId, long collectionPosition) {
    if (collectionId < 0) {
      // TombstoneRID — decode the shifted collectionId (0 → -1, 1 → -2, etc.)
      int decodedId = -(collectionId + 1);
      assert decodedId >= 0
          : "TombstoneRID decoded collectionId overflow: raw=" + collectionId;
      return new TombstoneRID(decodedId, collectionPosition);
    } else if (collectionPosition < 0) {
      // SnapshotMarkerRID — decode the shifted position
      long decodedPos = -(collectionPosition + 1);
      assert decodedPos >= 0
          : "SnapshotMarkerRID decoded collectionPosition overflow: raw="
              + collectionPosition;
      return new SnapshotMarkerRID(collectionId, decodedPos);
    } else {
      // Normal RID
      return new RecordId(collectionId, collectionPosition);
    }
  }

  public int getLeft(final int entryIndex) {
    assert !isLeaf();

    final var entryPosition = getPointer(entryIndex);

    return getIntValue(entryPosition);
  }

  public int getRight(final int entryIndex) {
    assert !isLeaf();

    final var entryPosition = getPointer(entryIndex);

    return getIntValue(entryPosition + IntegerSerializer.INT_SIZE);
  }

  public byte[] getRawEntry(final int entryIndex, final BinarySerializer<K> keySerializer,
      BinarySerializerFactory serializerFactory) {
    var entryPosition = getPointer(entryIndex);
    final var startEntryPosition = entryPosition;

    if (isLeaf()) {
      final var keySize = getObjectSizeInDirectMemory(keySerializer, serializerFactory,
          entryPosition);

      return getBinaryValue(startEntryPosition, keySize + RID_SIZE);
    } else {
      entryPosition += 2 * IntegerSerializer.INT_SIZE;

      final var keySize = getObjectSizeInDirectMemory(keySerializer, serializerFactory,
          entryPosition);

      return getBinaryValue(startEntryPosition, keySize + 2 * IntegerSerializer.INT_SIZE);
    }
  }

  /**
   * Obtains the value stored under the given entry index in this bucket.
   *
   * @param entryIndex        the value entry index.
   * @param serializerFactory the factory used to determine serialized object sizes
   * @return the obtained value.
   */
  public RID getValue(final int entryIndex, final BinarySerializer<K> keySerializer,
      BinarySerializerFactory serializerFactory) {
    assert isLeaf();

    var entryPosition = getPointer(entryIndex);

    // skip key
    entryPosition += getObjectSizeInDirectMemory(keySerializer, serializerFactory, entryPosition);

    final int collectionId = getShortValue(entryPosition);
    final var collectionPosition = getLongValue(entryPosition + ShortSerializer.SHORT_SIZE);

    return decodeRID(collectionId, collectionPosition);
  }

  byte[] getRawValue(final int entryIndex, final BinarySerializer<K> keySerializer,
      BinarySerializerFactory serializerFactory) {
    assert isLeaf();
    assert entryIndex < getSize();

    var entryPosition = getPointer(entryIndex);

    // skip key
    entryPosition += getObjectSizeInDirectMemory(keySerializer, serializerFactory, entryPosition);

    return getBinaryValue(entryPosition, RID_SIZE);
  }

  public K getKey(final int index, final BinarySerializer<K> keySerializer,
      BinarySerializerFactory serializerFactory) {
    assert index < getSize();
    var entryPosition = getPointer(index);

    if (!isLeaf()) {
      entryPosition += 2 * IntegerSerializer.INT_SIZE;
    }

    return deserializeFromDirectMemory(keySerializer, serializerFactory, entryPosition);
  }

  private int getPointer(final int index) {
    return getIntValue(index * IntegerSerializer.INT_SIZE + POSITIONS_ARRAY_OFFSET);
  }

  public byte[] getRawKey(final int index, final BinarySerializer<K> keySerializer,
      BinarySerializerFactory serializerFactory) {
    var entryPosition = getPointer(index);

    if (!isLeaf()) {
      entryPosition += 2 * IntegerSerializer.INT_SIZE;
    }

    final var keyLen = getObjectSizeInDirectMemory(keySerializer, serializerFactory, entryPosition);
    return getBinaryValue(entryPosition, keyLen);
  }

  public boolean isLeaf() {
    return getByteValue(IS_LEAF_OFFSET) > 0;
  }

  public void addAll(final List<byte[]> rawEntries, final BinarySerializer<K> keySerializer) {
    final var currentSize = size();
    for (var i = 0; i < rawEntries.size(); i++) {
      appendRawEntry(i + currentSize, rawEntries.get(i));
    }

    var newSize = rawEntries.size() + currentSize;
    setSize(newSize);

    assert getFreePointer()
        >= POSITIONS_ARRAY_OFFSET + newSize * IntegerSerializer.INT_SIZE
        : "addAll: free pointer " + getFreePointer()
            + " overflows positions array end at "
            + (POSITIONS_ARRAY_OFFSET + newSize * IntegerSerializer.INT_SIZE);

    var cacheEntry = getCacheEntry();
    if (cacheEntry instanceof CacheEntryChanges cec) {
      cec.registerPageOperation(
          new BTreeSVBucketV3AddAllOp(
              cacheEntry.getPageIndex(), cacheEntry.getFileId(),
              0, cec.getInitialLSN(), rawEntries));
    }
  }

  public void shrink(final int newSize, final BinarySerializer<K> keySerializer,
      BinarySerializerFactory serializerFactory) {
    final List<byte[]> rawEntries = new ArrayList<>(newSize);

    for (var i = 0; i < newSize; i++) {
      rawEntries.add(getRawEntry(i, keySerializer, serializerFactory));
    }

    setFreePointer(MAX_PAGE_SIZE_BYTES);

    for (var i = 0; i < newSize; i++) {
      appendRawEntry(i, rawEntries.get(i));
    }

    setSize(newSize);

    var cacheEntry = getCacheEntry();
    if (cacheEntry instanceof CacheEntryChanges cec) {
      cec.registerPageOperation(
          new BTreeSVBucketV3ShrinkOp(
              cacheEntry.getPageIndex(), cacheEntry.getFileId(),
              0, cec.getInitialLSN(), rawEntries));
    }
  }

  /**
   * Rebuilds an untracked page from the entries in the shrink record.
   * During recovery, {@link BTreeSVBucketV3ShrinkOp#redo} calls this helper.
   * Use {@link #shrink} on tracked pages.
   */
  void resetAndAddAll(List<byte[]> entries) {
    if (getCacheEntry() instanceof CacheEntryChanges) {
      throw new IllegalStateException("Cannot replay a shrink on a tracked page");
    }
    setFreePointer(MAX_PAGE_SIZE_BYTES);
    setSize(0);
    addAll(entries, null);
    assert size() == entries.size()
        : "resetAndAddAll: expected size " + entries.size() + " but got " + size();
  }

  /**
   * Classifies the value type of the entry at the given index by inspecting
   * only the raw value bytes (collectionId sign and collectionPosition sign)
   * without allocating RID objects.
   *
   * @return {@link ValueType#TOMBSTONE} if collectionId is negative,
   *     {@link ValueType#MARKER} if collectionPosition is negative,
   *     {@link ValueType#PLAIN} otherwise
   */
  public ValueType classifyValueType(
      final int entryIndex,
      final BinarySerializer<K> keySerializer,
      final BinarySerializerFactory serializerFactory) {
    assert isLeaf();
    assert entryIndex >= 0 && entryIndex < size()
        : "classifyValueType index out of bounds: " + entryIndex
            + ", size=" + size();
    var entryPosition = getPointer(entryIndex);
    entryPosition +=
        getObjectSizeInDirectMemory(keySerializer, serializerFactory, entryPosition);
    final int collectionId = getShortValue(entryPosition);
    if (collectionId < 0) {
      return ValueType.TOMBSTONE;
    }
    final long collectionPosition =
        getLongValue(entryPosition + ShortSerializer.SHORT_SIZE);
    if (collectionPosition < 0) {
      return ValueType.MARKER;
    }
    return ValueType.PLAIN;
  }

  /** Classification of a leaf entry's value without RID allocation. */
  enum ValueType {
    PLAIN, TOMBSTONE, MARKER
  }

  /**
   * Demotes a {@link SnapshotMarkerRID} value to a plain {@code RecordId}
   * in-place on the page by rewriting the encoded {@code collectionPosition}.
   *
   * <p>This write registers no page operation of its own. The survivor append or the
   * following split logs the demoted bytes.
   */
  public void demoteSnapshotMarkerValue(
      final int entryIndex,
      final BinarySerializer<K> keySerializer,
      final BinarySerializerFactory serializerFactory) {
    assert isLeaf();
    assert entryIndex >= 0 && entryIndex < size()
        : "demoteSnapshotMarkerValue index out of bounds: " + entryIndex
            + ", size=" + size();
    var entryPosition = getPointer(entryIndex);
    entryPosition +=
        getObjectSizeInDirectMemory(keySerializer, serializerFactory, entryPosition);
    final int posOffset = entryPosition + ShortSerializer.SHORT_SIZE;
    final long encodedPosition = getLongValue(posOffset);
    assert encodedPosition < 0
        : "demoteSnapshotMarkerValue called on non-marker entry:"
            + " encodedPosition=" + encodedPosition
            + " at index " + entryIndex;
    final long realPosition = -(encodedPosition + 1);
    assert realPosition >= 0
        : "Demoted position must be non-negative, got " + realPosition;
    setLongValue(posOffset, realPosition);
  }

  private void setSize(final int newSize) {
    setIntValue(SIZE_OFFSET, newSize);
  }

  public boolean addLeafEntry(
      final int index, final byte[] serializedKey, final byte[] serializedValue) {
    final var entrySize = serializedKey.length + serializedValue.length;

    assert isLeaf();
    final var size = getSize();

    var freePointer = getFreePointer();
    if (doesOverflow(entrySize, 1)) {
      return false;
    }

    if (index <= size - 1) {
      shiftPointers(index, index + 1, size - index);
    }

    freePointer -= entrySize;

    setFreePointer(freePointer);
    setPointer(index, freePointer);
    setSize(size + 1);

    setBinaryValue(freePointer, serializedKey);
    setBinaryValue(freePointer + serializedKey.length, serializedValue);

    var cacheEntry = getCacheEntry();
    if (cacheEntry instanceof CacheEntryChanges cec) {
      cec.registerPageOperation(
          new BTreeSVBucketV3AddLeafEntryOp(
              cacheEntry.getPageIndex(), cacheEntry.getFileId(),
              0, cec.getInitialLSN(), index, serializedKey, serializedValue));
    }

    return true;
  }

  private void shiftPointers(final int index, final int indexTo, final int count) {
    moveData(
        POSITIONS_ARRAY_OFFSET + index * IntegerSerializer.INT_SIZE,
        POSITIONS_ARRAY_OFFSET + indexTo * IntegerSerializer.INT_SIZE,
        count * IntegerSerializer.INT_SIZE);
  }

  private int setPointer(final int index, int pointer) {
    return setIntValue(POSITIONS_ARRAY_OFFSET + index * IntegerSerializer.INT_SIZE, pointer);
  }

  private int setFreePointer(int freePointer) {
    return setIntValue(FREE_POINTER_OFFSET, freePointer);
  }

  private int getFreePointer() {
    return getIntValue(FREE_POINTER_OFFSET);
  }

  private void appendRawEntry(final int index, final byte[] rawEntry) {
    var freePointer = getFreePointer();
    freePointer -= rawEntry.length;

    setFreePointer(freePointer);
    setPointer(index, freePointer);

    setBinaryValue(freePointer, rawEntry);
  }

  public boolean addNonLeafEntry(
      final int index, final int leftChildIndex, final int newRightChildIndex, final byte[] key) {
    assert !isLeaf();

    final var keySize = key.length;

    final var entrySize = keySize + 2 * IntegerSerializer.INT_SIZE;

    var size = size();
    var freePointer = getFreePointer();
    if (doesOverflow(entrySize, 1)) {
      return false;
    }

    if (index <= size - 1) {
      shiftPointers(index, index + 1, size - index);
    }

    freePointer -= entrySize;

    setFreePointer(freePointer);
    setPointer(index, freePointer);
    setSize(size + 1);

    freePointer += setIntValue(freePointer, leftChildIndex);
    freePointer += setIntValue(freePointer, newRightChildIndex);

    setBinaryValue(freePointer, key);

    size++;

    if (size > 1) {
      if (index < size - 1) {
        final var nextEntryPosition = getPointer(index + 1);
        setIntValue(nextEntryPosition, newRightChildIndex);
      }
    }

    var cacheEntry = getCacheEntry();
    if (cacheEntry instanceof CacheEntryChanges cec) {
      cec.registerPageOperation(
          new BTreeSVBucketV3AddNonLeafEntryOp(
              cacheEntry.getPageIndex(), cacheEntry.getFileId(),
              0, cec.getInitialLSN(), index, leftChildIndex, newRightChildIndex, key));
    }

    return true;
  }

  @SuppressWarnings("BooleanMethodIsAlwaysInverted")
  public boolean updateKey(
      final int entryIndex, final byte[] key, final BinarySerializer<K> keySerializer,
      BinarySerializerFactory serializerFactory) {
    if (isLeaf()) {
      throw new IllegalStateException("Update key is applied to non-leaf buckets only");
    }

    final var entryPosition = getPointer(entryIndex);
    final var keySize =
        getObjectSizeInDirectMemory(keySerializer, serializerFactory,
            entryPosition + 2 * IntegerSerializer.INT_SIZE);

    // Capture oldKeySize before mutation for the PageOperation (T5-4/R3/R11)
    var cacheEntry = getCacheEntry();
    var result = updateKeyInternal(entryIndex, key, keySize);

    if (result && cacheEntry instanceof CacheEntryChanges cec) {
      cec.registerPageOperation(
          new BTreeSVBucketV3UpdateKeyOp(
              cacheEntry.getPageIndex(), cacheEntry.getFileId(),
              0, cec.getInitialLSN(), entryIndex, key, keySize));
    }

    return result;
  }

  /**
   * Replays updateKey during crash recovery using the captured oldKeySize, avoiding the need
   * for a serializer. Per T5-4/R3/R11.
   */
  boolean updateKeyWithOldKeySize(final int entryIndex, final byte[] key, final int oldKeySize) {
    if (isLeaf()) {
      throw new IllegalStateException("Update key is applied to non-leaf buckets only");
    }
    return updateKeyInternal(entryIndex, key, oldKeySize);
  }

  private boolean updateKeyInternal(
      final int entryIndex, final byte[] key, final int oldKeySize) {
    final var entryPosition = getPointer(entryIndex);
    assert entryPosition + oldKeySize < MAX_PAGE_SIZE_BYTES;
    if (key.length == oldKeySize) {
      setBinaryValue(entryPosition + 2 * IntegerSerializer.INT_SIZE, key);
      return true;
    }

    var size = getSize();
    var freePointer = getFreePointer();

    if (doesOverflow(key.length - oldKeySize, 0)) {
      return false;
    }

    final var entrySize = oldKeySize + 2 * IntegerSerializer.INT_SIZE;

    final var leftChildIndex = getIntValue(entryPosition);
    final var rightChildIndex = getIntValue(entryPosition + IntegerSerializer.INT_SIZE);

    if (size > 0 && entryPosition > freePointer) {
      moveData(freePointer, freePointer + entrySize, entryPosition - freePointer);
      updatePointers(size, entryPosition, entrySize, entryIndex);
    }

    freePointer = freePointer - key.length + oldKeySize;

    setFreePointer(freePointer);
    setPointer(entryIndex, freePointer);

    freePointer += setIntValue(freePointer, leftChildIndex);
    freePointer += setIntValue(freePointer, rightChildIndex);

    setBinaryValue(freePointer, key);

    return true;
  }

  public void updateValue(final int index, final byte[] value, int keyLenght) {
    var entryPosition = getPointer(index);
    if (!isLeaf()) {
      entryPosition += 2 * IntegerSerializer.INT_SIZE;
    }
    setBinaryValue(entryPosition + keyLenght, value);

    var cacheEntry = getCacheEntry();
    if (cacheEntry instanceof CacheEntryChanges cec) {
      cec.registerPageOperation(
          new BTreeSVBucketV3UpdateValueOp(
              cacheEntry.getPageIndex(), cacheEntry.getFileId(),
              0, cec.getInitialLSN(), index, value, keyLenght));
    }
  }

  public void setLeftSibling(final long pageIndex) {
    setLongValue(LEFT_SIBLING_OFFSET, pageIndex);

    var cacheEntry = getCacheEntry();
    if (cacheEntry instanceof CacheEntryChanges cec) {
      cec.registerPageOperation(
          new BTreeSVBucketV3SetLeftSiblingOp(
              cacheEntry.getPageIndex(), cacheEntry.getFileId(),
              0, cec.getInitialLSN(), pageIndex));
    }
  }

  public long getLeftSibling() {
    return getLongValue(LEFT_SIBLING_OFFSET);
  }

  public void setRightSibling(final long pageIndex) {
    setLongValue(RIGHT_SIBLING_OFFSET, pageIndex);

    var cacheEntry = getCacheEntry();
    if (cacheEntry instanceof CacheEntryChanges cec) {
      cec.registerPageOperation(
          new BTreeSVBucketV3SetRightSiblingOp(
              cacheEntry.getPageIndex(), cacheEntry.getFileId(),
              0, cec.getInitialLSN(), pageIndex));
    }
  }

  public int getNextFreeListPage() {
    return getIntValue(NEXT_FREE_LIST_PAGE_OFFSET);
  }

  public void setNextFreeListPage(int nextFreeListPage) {
    setIntValue(NEXT_FREE_LIST_PAGE_OFFSET, nextFreeListPage);

    var cacheEntry = getCacheEntry();
    if (cacheEntry instanceof CacheEntryChanges cec) {
      cec.registerPageOperation(
          new BTreeSVBucketV3SetNextFreeListPageOp(
              cacheEntry.getPageIndex(), cacheEntry.getFileId(),
              0, cec.getInitialLSN(), nextFreeListPage));
    }
  }

  public long getRightSibling() {
    return getLongValue(RIGHT_SIBLING_OFFSET);
  }

  private void updatePointers(int size, int basePosition, int shiftSize, int toIgnore) {
    var pointers = getIntArray(POSITIONS_ARRAY_OFFSET, size);
    for (var i = 0; i < size; i++) {
      if (toIgnore == i) {
        continue;
      }
      if (pointers[i] < basePosition) {
        setPointer(i, pointers[i] + shiftSize);
      }
    }
  }

  private boolean doesOverflow(int requiredDataSpace, int requirePointerSpace) {
    var size = getSize();
    var freePointer = getFreePointer();
    return freePointer - requiredDataSpace
        < (size + requirePointerSpace) * IntegerSerializer.INT_SIZE + POSITIONS_ARRAY_OFFSET;
  }
}
