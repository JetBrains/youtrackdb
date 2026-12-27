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

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.common.comparator.DefaultComparator;
import com.jetbrains.youtrackdb.internal.common.concur.lock.ThreadInterruptedException;
import com.jetbrains.youtrackdb.internal.common.log.LogManager;
import com.jetbrains.youtrackdb.internal.common.serialization.types.BinarySerializer;
import com.jetbrains.youtrackdb.internal.common.serialization.types.LongSerializer;
import com.jetbrains.youtrackdb.internal.common.serialization.types.ShortSerializer;
import com.jetbrains.youtrackdb.internal.common.util.RawPair;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.exception.BaseException;
import com.jetbrains.youtrackdb.internal.core.exception.StorageException;
import com.jetbrains.youtrackdb.internal.core.exception.TooBigIndexKeyException;
import com.jetbrains.youtrackdb.internal.core.id.SnapshotMarkerRID;
import com.jetbrains.youtrackdb.internal.core.id.TombstoneRID;
import com.jetbrains.youtrackdb.internal.core.index.CompositeKey;
import com.jetbrains.youtrackdb.internal.core.index.IndexesSnapshot;
import com.jetbrains.youtrackdb.internal.core.index.comparator.AlwaysGreaterKey;
import com.jetbrains.youtrackdb.internal.core.index.comparator.AlwaysLessKey;
import com.jetbrains.youtrackdb.internal.core.index.engine.IndexEngineValidator;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal;
import com.jetbrains.youtrackdb.internal.core.serialization.serializer.binary.BinarySerializerFactory;
import com.jetbrains.youtrackdb.internal.core.storage.cache.AbstractWriteCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.CacheEntry;
import com.jetbrains.youtrackdb.internal.core.storage.cache.OptimisticReadFailedException;
import com.jetbrains.youtrackdb.internal.core.storage.cache.OptimisticReadScope;
import com.jetbrains.youtrackdb.internal.core.storage.cache.RefillOutcomeCounters;
import com.jetbrains.youtrackdb.internal.core.storage.cache.RefillOutcomeCounters.Outcome;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileIdentity;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileNames;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileRole;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.base.StorageComponent;
import com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.CellBTreeSingleValue;
import com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3.BTreeFileStates.Snapshot;
import com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3.BTreeFileStates.State;
import com.jetbrains.youtrackdb.internal.core.storage.memory.DirectMemoryOnlyDiskCache;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntList;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedList;
import java.util.List;
import java.util.Optional;
import java.util.Spliterator;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/**
 * This is implementation which is based on B+-tree implementation threaded tree. The main
 * differences are:
 *
 * <ol>
 *   <li>Buckets are not compacted/removed if they are empty after deletion of item. They reused
 *       later when new items are added.
 *   <li>All non-leaf buckets have links to neighbor buckets which contain keys which are less/more
 *       than keys contained in current bucket
 * </ol>
 * <p>
 * There is support of null values for keys, but values itself cannot be null. Null keys support is
 * switched off by default if null keys are supported value which is related to null key will be
 * stored in separate file which has only one page. Buckets/pages for usual (non-null) key-value
 * entries can be considered as sorted array. The first bytes of page contains such auxiliary
 * information as size of entries contained in bucket, links to neighbors which contain entries with
 * keys less/more than keys in current bucket. The next bytes contain sorted array of entries. Array
 * itself is split on two parts. First part is growing from start to end, and second part is growing
 * from end to start. First part is array of offsets to real key-value entries which are stored in
 * second part of array which grows from end to start. This array of offsets is sorted by accessing
 * order according to key value. So we can use binary search to find requested key. When new
 * key-value pair is added we append binary presentation of this pair to the second part of array
 * which grows from end of page to start, remember value of offset for this pair, and find proper
 * position of this offset inside of first part of array. Such approach allows to minimize amount of
 * memory involved in performing of operations and as result speed up data processing.
 *
 * @since 8/7/13
 */
public final class BTree<K> extends StorageComponent implements CellBTreeSingleValue<K> {

  private static final int REFILL_PAGE_LIMIT = 8;
  static final int SPLITERATOR_CACHE_SIZE =
      GlobalConfiguration.INDEX_CURSOR_PREFETCH_SIZE.getValueAsInteger();
  static final int HISTOGRAM_REFILL_ENTRY_LIMIT = 1_000;
  // Cached per-instance in create()/load() instead of reading from
  // GlobalConfiguration on every put(). Cannot be a static final because
  // the value depends on DISK_CACHE_PAGE_SIZE which is set by
  // AbstractStorage.checkPageSizeAndRelatedParametersInGlobalConfiguration()
  // after class loading.
  private volatile int maxKeySize;
  private volatile int keySizeMargin;
  private static final AlwaysLessKey ALWAYS_LESS_KEY = new AlwaysLessKey();
  private static final AlwaysGreaterKey ALWAYS_GREATER_KEY = new AlwaysGreaterKey();

  private static final int MAX_PATH_LENGTH =
      GlobalConfiguration.BTREE_MAX_DEPTH.getValueAsInteger();

  private static final int ENTRY_POINT_INDEX = 0;
  private static final long ROOT_INDEX = 1;
  final Comparator<? super K> comparator = DefaultComparator.INSTANCE;

  private final String nullFileExtension;
  private volatile long fileId;
  private volatile long nullBucketFileId = -1;
  private BTreeFileStates.Binding fileStates;
  private boolean creatorHandle;
  private volatile int keySize;
  private volatile BinarySerializer<K> keySerializer;
  private final BinarySerializerFactory serializerFactory;
  private volatile PropertyTypeInternal[] keyTypes;

  // Cached, never-reused file base id for lock-free snapshot queries during GC.
  // Set by the owning index engine via setHistoryFileBaseId().
  // -1 means not set (GC conservatively preserves snapshot markers).
  private volatile long historyFileBaseId = -1;

  // Whether this tree is a multi-value engine's dedicated null-key tree. Explicit identity set
  // by the owning engine via setNullTree() — the component name is a file key
  // (ie_<fileBaseId>$null) and must not be parsed for identity. False for single-value trees,
  // the config b-tree, and any other non-engine use.
  private volatile boolean nullTree;

  public enum FormatPolicy {
    EAGER_PAGES, LAZY_PAGES
  }

  private final FormatPolicy formatPolicy;
  private final boolean lockedRefills;

  public BTree(
      @Nonnull final String name,
      final String dataFileExtension,
      final String nullFileExtension,
      final AbstractStorage storage) {
    this(name, dataFileExtension, nullFileExtension, FormatPolicy.EAGER_PAGES, storage);
  }

  public BTree(String name, String dataFileExtension, String nullFileExtension,
      FormatPolicy formatPolicy, AbstractStorage storage) {
    super(storage, name, dataFileExtension, name + dataFileExtension, true);
    this.formatPolicy = formatPolicy;
    this.lockedRefills = false;
    this.dataIdentity = null;
    this.nullIdentity = null;
    acquireExclusiveLock();
    try {
      this.nullFileExtension = nullFileExtension;
      serializerFactory = storage.getComponentsFactory().binarySerializerFactory;
    } finally {
      releaseExclusiveLock();
    }
  }

  public BTree(
      @Nonnull final String name,
      final String dataFileExtension,
      final String nullFileExtension,
      final AbstractStorage storage, BinarySerializerFactory serializerFactory) {
    this(name, dataFileExtension, nullFileExtension, storage, serializerFactory, null, null);
  }

  // A tree has exactly two page files: data and the null bucket.
  private final @Nullable PageFileIdentity dataIdentity;
  private final @Nullable PageFileIdentity nullIdentity;

  /** Supports bootstrap before the storage component factory exists. */
  public BTree(String name, String dataFileExtension, String nullFileExtension,
      AbstractStorage storage, BinarySerializerFactory serializerFactory,
      PageFileIdentity dataIdentity, PageFileIdentity nullIdentity) {
    this(name, dataFileExtension, nullFileExtension, storage, serializerFactory,
        dataIdentity, nullIdentity, FormatPolicy.EAGER_PAGES);
  }

  public BTree(String name, String dataFileExtension, String nullFileExtension,
      AbstractStorage storage, BinarySerializerFactory serializerFactory,
      PageFileIdentity dataIdentity, PageFileIdentity nullIdentity, FormatPolicy formatPolicy) {
    this(name, dataFileExtension, nullFileExtension, storage, serializerFactory, dataIdentity,
        nullIdentity, formatPolicy, false);
  }

  public BTree(String name, String dataFileExtension, String nullFileExtension,
      AbstractStorage storage, BinarySerializerFactory serializerFactory,
      PageFileIdentity dataIdentity, PageFileIdentity nullIdentity, FormatPolicy formatPolicy,
      boolean lockedRefills) {
    super(storage, name, dataFileExtension,
        dataIdentity == null ? name + dataFileExtension : PageFileNames.layout28(dataIdentity),
        true);
    validateTreeIdentities(storage, dataFileExtension, nullFileExtension, dataIdentity,
        nullIdentity);
    this.nullFileExtension = nullFileExtension;
    this.dataIdentity = dataIdentity;
    this.nullIdentity = nullIdentity;
    this.formatPolicy = formatPolicy;
    this.lockedRefills = lockedRefills;
    acquireExclusiveLock();
    try {
      this.serializerFactory = serializerFactory;
    } finally {
      releaseExclusiveLock();
    }
  }

  public FormatPolicy getFormatPolicy() {
    return formatPolicy;
  }

  private static void validateTreeIdentities(AbstractStorage storage,
      String dataExtension, String nullExtension, PageFileIdentity data, PageFileIdentity bucket) {
    validateIdentity(storage, dataExtension, data,
        PageFileRole.PROPERTY_DATA, PageFileRole.INDEX_DATA, PageFileRole.NULL_KEY_DATA);
    if (data == null && bucket == null) {
      return;
    }
    if (data == null || bucket == null) {
      throw new IllegalArgumentException("Expected tree data and null-bucket roles");
    }
    var expected = switch (data.role()) {
      case PROPERTY_DATA -> PageFileRole.PROPERTY_NULL_BUCKET;
      case INDEX_DATA -> PageFileRole.INDEX_NULL_BUCKET;
      case NULL_KEY_DATA -> PageFileRole.NULL_KEY_NULL_BUCKET;
      default -> throw new IllegalArgumentException("Expected tree data role");
    };
    if (bucket.role() != expected || bucket.kind() != data.kind()
        || bucket.componentId() != data.componentId()
        || !nullExtension.equals(bucket.role().layout27Extension())) {
      throw new IllegalArgumentException("Expected matching tree null-bucket owner and role");
    }
  }

  /**
   * Sets the cached history file base id for this BTree, used during tombstone GC to
   * perform lock-free snapshot queries via
   * {@link AbstractStorage#hasActiveIndexSnapshotEntriesById}.
   * Must be called by the owning index engine after construction.
   */
  @Override
  public void setHistoryFileBaseId(long fileBaseId) {
    this.historyFileBaseId = fileBaseId;
  }

  @Override
  public void setNullTree(final boolean nullTree) {
    this.nullTree = nullTree;
  }

  @Override
  public void create(
      @Nonnull final AtomicOperation atomicOperation,
      final BinarySerializer<K> keySerializer,
      final PropertyTypeInternal[] keyTypes,
      final int keySize) {
    assert keySerializer != null;

    executeInsideComponentOperation(
        atomicOperation,
        operation -> {
          acquireExclusiveLock();
          try {
            this.keySize = keySize;
            this.maxKeySize =
                GlobalConfiguration.BTREE_MAX_KEY_SIZE.getValueAsInteger();
            if (keyTypes != null) {
              this.keyTypes = Arrays.copyOf(keyTypes, keyTypes.length);
            } else {
              this.keyTypes = null;
            }

            this.keySerializer = keySerializer;
            boolean reserve = formatPolicy == FormatPolicy.LAZY_PAGES
                && checkCreationFiles(operation);
            fileId = addFile(atomicOperation, getFullName(), dataIdentity);
            nullBucketFileId =
                addFile(atomicOperation, getName() + nullFileExtension, nullIdentity);
            if (reserve) {
              fileStates = atomicOperationsManager.getBTreeFileStates()
                  .reserve(atomicOperation, fileId, nullBucketFileId);
              creatorHandle = true;
            } else {
              bindFileStates(atomicOperation);
              initializeDataFile(atomicOperation);
              initializeNullBucketFile(atomicOperation);
              if (formatPolicy == FormatPolicy.LAZY_PAGES) {
                atomicOperationsManager.getBTreeFileStates()
                    .rememberEagerCreation(operation, fileId, nullBucketFileId);
              }
            }
          } finally {
            releaseExclusiveLock();
          }
        });
  }

  private void initializeDataFile(AtomicOperation operation) throws IOException {
    try (var entry = allocatePageForWrite(operation, fileId, ENTRY_POINT_INDEX)) {
      new CellBTreeSingleValueEntryPointV3<K>(entry).init();
    }
    try (var entry = allocatePageForWrite(operation, fileId, ROOT_INDEX)) {
      new CellBTreeSingleValueBucketV3<K>(entry).init(true);
    }
  }

  private void initializeNullBucketFile(AtomicOperation operation) throws IOException {
    try (var entry = allocatePageForWrite(operation, nullBucketFileId, 0)) {
      new CellBTreeSingleValueV3NullBucket(entry).init();
    }
  }

  @Override
  @Nullable public RID get(K key, @Nonnull AtomicOperation atomicOperation) {
    try {
      if (key != null) {
        final var preprocessedKey =
            keySerializer.preprocess(serializerFactory, key, (Object[]) keyTypes);
        final var serializedKey =
            keySerializer.serializeNativeAsWhole(
                serializerFactory, preprocessedKey, (Object[]) keyTypes);

        if (isUninitialised(atomicOperation, false)) {
          return null;
        }
        return executeOptimisticStorageRead(
            atomicOperation,
            () -> getOptimistic(atomicOperation, serializedKey),
            () -> getPinned(atomicOperation, preprocessedKey, serializedKey));
      } else {
        if (isUninitialised(atomicOperation, true)) {
          return null;
        }
        return executeOptimisticStorageRead(
            atomicOperation,
            () -> getNullKeyOptimistic(atomicOperation),
            () -> getNullKeyPinned(atomicOperation));
      }
    } catch (final IOException e) {
      throw BaseException.wrapException(
          new CellBTreeSingleValueV3Exception(
              "Error during retrieving  of sbtree with name " + getName(), this),
          e, storage.getName());
    }
  }

  /**
   * Optimistic path for non-null key get: traverses the B-tree using loadPageOptimistic()
   * with per-level stamp validation, then reads the value from the leaf page.
   */
  @Nullable private RID getOptimistic(
      final AtomicOperation atomicOperation,
      final byte[] serializedKey) {
    final var scope = atomicOperation.getOptimisticReadScope();
    var pageIndex = ROOT_INDEX;

    var depth = 0;
    while (true) {
      depth++;
      if (depth > MAX_PATH_LENGTH) {
        // Under the optimistic path, a concurrent tree restructuring could cause
        // transient depth overflow from following stale pointers. Fall back to the
        // pinned path which will either find the key or report genuine corruption.
        throw OptimisticReadFailedException.INSTANCE;
      }

      final var pageView = loadPageOptimistic(atomicOperation, fileId, pageIndex);
      final var bucket = new CellBTreeSingleValueBucketV3<K>(pageView);
      final var index = bucket.find(serializedKey, keySerializer, serializerFactory);

      if (bucket.isLeaf()) {
        if (index < 0) {
          return null;
        }
        return bucket.getValue(index, keySerializer, serializerFactory);
      }

      // Internal node: follow child pointer, then validate the stamp to catch writes or frame-pool reuse
      // before chasing a potentially stale page index.
      if (index >= 0) {
        pageIndex = bucket.getRight(index);
      } else {
        final var insertionIndex = -index - 1;
        if (insertionIndex >= bucket.size()) {
          pageIndex = bucket.getRight(insertionIndex - 1);
        } else {
          pageIndex = bucket.getLeft(insertionIndex);
        }
      }
      scope.validateLastOrThrow();
    }
  }

  /**
   * CAS-pinned fallback path for non-null key get: uses loadPageForRead() with
   * try-with-resources as before.
   */
  @Nullable private RID getPinned(
      final AtomicOperation atomicOperation,
      final K key, final byte[] serializedKey) throws IOException {
    final var bucketSearchResult =
        findBucketSerialized(key, serializedKey, atomicOperation);
    if (bucketSearchResult.getItemIndex() < 0) {
      return null;
    }

    final var pageIndex = bucketSearchResult.getPageIndex();

    try (final var keyBucketCacheEntry =
        loadPageForRead(atomicOperation, fileId, pageIndex)) {
      final var keyBucket =
          new CellBTreeSingleValueBucketV3<K>(keyBucketCacheEntry);
      return keyBucket.getValue(bucketSearchResult.getItemIndex(), keySerializer,
          serializerFactory);
    }
  }

  /** Optimistic path for null-key get. */
  @Nullable private RID getNullKeyOptimistic(final AtomicOperation atomicOperation) {
    final var pageView = loadPageOptimistic(atomicOperation, nullBucketFileId, 0);
    final var nullBucket = new CellBTreeSingleValueV3NullBucket(pageView);
    return nullBucket.getValue();
  }

  /** CAS-pinned fallback path for null-key get. */
  @Nullable private RID getNullKeyPinned(
      final AtomicOperation atomicOperation) throws IOException {
    try (final var nullBucketCacheEntry =
        loadPageForRead(atomicOperation, nullBucketFileId, 0)) {
      final var nullBucket =
          new CellBTreeSingleValueV3NullBucket(nullBucketCacheEntry);
      return nullBucket.getValue();
    }
  }

  @Override
  @Nullable public RID getVisible(K key, IndexesSnapshot snapshot,
      @Nonnull AtomicOperation atomicOperation) {
    assert key instanceof CompositeKey
        : "getVisible() requires CompositeKey, got " + (key == null ? "null" : key.getClass());
    // If the key has fewer user elements than the index expects (e.g., raw null
    // passed for a composite index becomes CompositeKey(null) with 1 element,
    // but a 2-field composite index expects 2 user elements), no entry can match.
    // Composite indexes have no "null key" concept — only composite keys with
    // individually-null fields.
    final var userKeyElements = ((CompositeKey) key).getKeys().size();
    if (userKeyElements < keySize - 1) {
      return null;
    }
    try {
      // Build a search key padded with Long.MIN_VALUE as the version component.
      // This ensures the serialized key has the full number of elements that
      // IndexMultiValuKeySerializer expects, and Long.MIN_VALUE guarantees the
      // search key sorts before any real versioned entry with the same user-key
      // prefix. bucket.find() will return a negative insertion point at the first
      // entry with the matching prefix.
      final var searchKey = buildSearchKey(key);
      final var preprocessedKey =
          keySerializer.preprocess(serializerFactory, searchKey, (Object[]) keyTypes);
      final var serializedKey =
          keySerializer.serializeNativeAsWhole(
              serializerFactory, preprocessedKey, (Object[]) keyTypes);

      final var opsSnapshot = atomicOperation.getAtomicOperationsSnapshot();
      final var snapshotTs = opsSnapshot.snapshotTs();
      final var inProgressVersions = opsSnapshot.inProgressTxs();

      if (isUninitialised(atomicOperation, false)) {
        return null;
      }
      return executeOptimisticStorageRead(
          atomicOperation,
          () -> getVisibleOptimistic(
              atomicOperation, preprocessedKey, serializedKey, snapshot,
              snapshotTs, inProgressVersions),
          () -> getVisiblePinned(
              atomicOperation, preprocessedKey, serializedKey, snapshot,
              snapshotTs, inProgressVersions));
    } catch (final IOException e) {
      throw BaseException.wrapException(
          new CellBTreeSingleValueV3Exception(
              "Error during getVisible of sbtree with name " + getName(), this),
          e, storage.getName());
    }
  }

  /**
   * Looks up a visible value for a statistics build. The guard may throw to refuse the read.
   * The shared lock orders the guard and the pinned lookup against tree deletion.
   */
  @Nullable public RID getVisibleForHistogram(K key, IndexesSnapshot snapshot,
      @Nonnull AtomicOperation atomicOperation, Runnable readGuard) {
    acquireSharedLock();
    try {
      readGuard.run();
      assert key instanceof CompositeKey;
      if (((CompositeKey) key).getKeys().size() < keySize - 1) {
        return null;
      }
      final var preprocessedKey =
          keySerializer.preprocess(serializerFactory, buildSearchKey(key), (Object[]) keyTypes);
      final var serializedKey = keySerializer.serializeNativeAsWhole(
          serializerFactory, preprocessedKey, (Object[]) keyTypes);
      final var opsSnapshot = atomicOperation.getAtomicOperationsSnapshot();
      final var snapshotTs = opsSnapshot.snapshotTs();
      final var inProgressVersions = opsSnapshot.inProgressTxs();
      if (isUninitialised(atomicOperation, false)) {
        return null;
      }
      return getVisiblePinnedForHistogram(atomicOperation, preprocessedKey, serializedKey,
          snapshot, snapshotTs, inProgressVersions);
    } catch (final IOException e) {
      throw BaseException.wrapException(
          new CellBTreeSingleValueV3Exception(
              "Error during getVisible of sbtree with name " + getName(), this),
          e, storage.getName());
    } finally {
      releaseSharedLock();
    }
  }

  @Nullable private RID getVisiblePinnedForHistogram(AtomicOperation atomicOperation,
      K prefixKey, byte[] serializedKey, IndexesSnapshot snapshot, long snapshotTs,
      LongOpenHashSet inProgressVersions) throws IOException {
    final var search = findBucketSerialized(prefixKey, serializedKey, atomicOperation);
    var pageIndex = search.getPageIndex();
    var foundIndex = search.getItemIndex();
    while (pageIndex >= 0) {
      try (final var cacheEntry = loadPageForRead(atomicOperation, fileId, pageIndex)) {
        final var bucket = new CellBTreeSingleValueBucketV3<K>(cacheEntry);
        try {
          // Request the scanner's exhaustion signal, as the optimistic reader does.
          // A null result then proves that the key prefix has ended.
          return scanLeafForVisible(bucket, foundIndex, prefixKey, snapshot, snapshotTs,
              inProgressVersions, true);
        } catch (final OptimisticReadFailedException exhausted) {
          pageIndex = (int) bucket.getRightSibling();
          foundIndex = Integer.MIN_VALUE;
        }
      }
    }
    return null;
  }

  /**
   * Builds a search key by padding to {@code keySize} with {@code Long.MIN_VALUE}.
   * Used by {@link #getVisible} where the caller supplies all user-key elements
   * and only the version element is missing.
   */
  @SuppressWarnings("unchecked")
  private K buildSearchKey(K prefixKey) {
    if (prefixKey instanceof CompositeKey compositeKey) {
      var fullKey = new CompositeKey(compositeKey);
      // Pad with Long.MIN_VALUE for each missing key element
      var itemsToAdd = keySize - fullKey.getKeys().size();
      for (var i = 0; i < itemsToAdd; i++) {
        fullKey.addKey(Long.MIN_VALUE);
      }
      return (K) fullKey;
    }
    return prefixKey;
  }

  /**
   * Optimistic path for getVisible: descends to the leaf page using loadPageOptimistic(),
   * then scans entries with prefix matching and inline visibility check. If the leaf page
   * is exhausted without finding a visible entry, falls through to pinned path (which
   * can follow right siblings for cross-page entries).
   */
  @Nullable private RID getVisibleOptimistic(
      final AtomicOperation atomicOperation,
      final K prefixKey,
      final byte[] serializedKey,
      final IndexesSnapshot snapshot,
      final long snapshotTs,
      final LongOpenHashSet inProgressVersions) {
    final var scope = atomicOperation.getOptimisticReadScope();
    var pageIndex = ROOT_INDEX;

    var depth = 0;
    while (true) {
      depth++;
      if (depth > MAX_PATH_LENGTH) {
        throw OptimisticReadFailedException.INSTANCE;
      }

      final var pageView = loadPageOptimistic(atomicOperation, fileId, pageIndex);
      final var bucket = new CellBTreeSingleValueBucketV3<K>(pageView);
      final var index = bucket.find(serializedKey, keySerializer, serializerFactory);

      if (bucket.isLeaf()) {
        return scanLeafForVisible(
            bucket, index, prefixKey, snapshot,
            snapshotTs, inProgressVersions, true);
      }

      if (index >= 0) {
        pageIndex = bucket.getRight(index);
      } else {
        final var insertionIndex = -index - 1;
        if (insertionIndex >= bucket.size()) {
          pageIndex = bucket.getRight(insertionIndex - 1);
        } else {
          pageIndex = bucket.getLeft(insertionIndex);
        }
      }
      scope.validateLastOrThrow();
    }
  }

  /**
   * Pinned fallback path for getVisible: uses loadPageForRead() with try-with-resources.
   * Follows right sibling pointers for cross-page entries.
   */
  @Nullable private RID getVisiblePinned(
      final AtomicOperation atomicOperation,
      final K prefixKey, final byte[] serializedKey,
      final IndexesSnapshot snapshot,
      final long snapshotTs,
      final LongOpenHashSet inProgressVersions) throws IOException {
    final var bucketSearchResult =
        findBucketSerialized(prefixKey, serializedKey, atomicOperation);

    var pageIndex = bucketSearchResult.getPageIndex();
    var foundIndex = bucketSearchResult.getItemIndex();

    while (true) {
      try (final var cacheEntry =
          loadPageForRead(atomicOperation, fileId, pageIndex)) {
        final var bucket = new CellBTreeSingleValueBucketV3<K>(cacheEntry);

        final var result = scanLeafForVisible(
            bucket, foundIndex, prefixKey, snapshot,
            snapshotTs, inProgressVersions, false);
        if (result != null) {
          return result;
        }

        // Leaf exhausted — follow right sibling for cross-page entries
        final var rightSibling = bucket.getRightSibling();
        if (rightSibling < 0) {
          return null;
        }
        pageIndex = (int) rightSibling;
        // On the next page, scan from the start
        foundIndex = Integer.MIN_VALUE;
      }
    }
  }

  @Override
  public Stream<RID> getVisibleStream(K key, IndexesSnapshot snapshot,
      @Nonnull AtomicOperation atomicOperation) {
    assert key instanceof CompositeKey
        : "getVisibleStream() requires CompositeKey, got "
            + (key == null ? "null" : key.getClass());
    final var preprocessedKey =
        keySerializer.preprocess(serializerFactory, key, (Object[]) keyTypes);
    @SuppressWarnings("unchecked")
    var entryStream =
        (Stream<RawPair<CompositeKey, RID>>) (Stream<?>) iterateEntriesBetween(
            preprocessedKey, true, preprocessedKey, true, true, atomicOperation);
    return snapshot.visibilityFilterValues(atomicOperation, entryStream);
  }

  /**
   * Scans leaf entries forward from the found index for the first visible entry matching
   * the user-key prefix.
   *
   * <p>The search key is the user key padded with {@code Long.MIN_VALUE}, which sorts before
   * any real versioned entry. So {@code bucket.find()} typically returns a negative insertion
   * point at the first version entry. In the rare case of an exact match (a real entry has
   * version {@code Long.MIN_VALUE}), the found index points directly at a matching entry.
   *
   * <p>Prefix matching uses {@link #userKeyPrefixMatches}, which compares all CompositeKey
   * elements except the last (version) element. This correctly identifies entries belonging
   * to the same user key regardless of their version values.
   *
   * @param bucket the leaf bucket to scan
   * @param foundIndex the result of bucket.find() — positive if exact match, negative
   *     (-(insertionPoint)-1) if not found. Use Integer.MIN_VALUE to scan from index 0
   *     (for continuation pages in pinned path).
   * @param prefixKey the preprocessed search key (user key + Long.MIN_VALUE) for
   *     forward prefix-match checks
   * @param snapshot the indexes snapshot for visibility checks
   * @param snapshotTs the reader's snapshot timestamp (upper visibility bound,
   *     matching {@code AtomicOperationsSnapshot.snapshotTs()})
   * @param inProgressVersions set of in-progress transaction versions
   * @param optimistic if true, throw OptimisticReadFailedException when leaf is exhausted
   *     instead of returning null (to fall through to pinned path for cross-page entries)
   * @return the first visible RID, or null if no visible entry found on this page
   */
  @Nullable private RID scanLeafForVisible(
      final CellBTreeSingleValueBucketV3<K> bucket,
      final int foundIndex,
      final K prefixKey,
      final IndexesSnapshot snapshot,
      final long snapshotTs,
      final LongOpenHashSet inProgressVersions,
      final boolean optimistic) {
    final var bucketSize = bucket.size();

    if (bucketSize == 0) {
      if (optimistic) {
        throw OptimisticReadFailedException.INSTANCE;
      }
      return null;
    }

    int startIndex;
    if (foundIndex == Integer.MIN_VALUE) {
      // Continuation page in pinned path: start from index 0
      startIndex = 0;
    } else if (foundIndex >= 0) {
      // Exact match (rare: entry with version Long.MIN_VALUE exists).
      // Start directly from this entry.
      startIndex = foundIndex;
    } else {
      // Negative: insertion point. The first entry with the prefix (if any)
      // is at the insertion point index.
      startIndex = -foundIndex - 1;
      if (startIndex >= bucketSize) {
        // All entries on this page sort before the search key — no match here
        if (optimistic) {
          throw OptimisticReadFailedException.INSTANCE;
        }
        return null;
      }
    }

    // Extract the user-key prefix elements (all except the last version element)
    // once before the loop to avoid repeated getKeys() / UnmodifiableList wrapper
    // allocations per entry.
    final var searchPrefixKeys = ((CompositeKey) prefixKey).getKeys();
    final var prefixLen = searchPrefixKeys.size() - 1;

    // Scan forward from startIndex applying visibility
    for (var i = startIndex; i < bucketSize; i++) {
      final var entry = bucket.getEntry(i, keySerializer, serializerFactory);

      // Check if entry still matches the user-key prefix (all elements except
      // the last version element). If the prefix differs, we've passed the range.
      final var entryComposite = (CompositeKey) entry.key;
      if (!userKeyPrefixMatches(searchPrefixKeys, prefixLen, entryComposite)) {
        return null;
      }

      final var rid = entry.value;
      final var visibleRid = snapshot.checkVisibility(
          entryComposite, rid, snapshotTs, inProgressVersions);
      if (visibleRid != null) {
        return visibleRid;
      }
    }

    // Leaf exhausted without finding a visible entry
    if (optimistic) {
      // Versions may span to right sibling — fall through to pinned path
      throw OptimisticReadFailedException.INSTANCE;
    }
    return null;
  }

  /**
   * Checks whether the entry's CompositeKey shares the same user-key prefix as the
   * pre-extracted search key elements. The prefix is all elements except the last
   * (version) element.
   *
   * @param searchPrefixKeys the search key's element list (pre-extracted to avoid
   *     repeated {@code getKeys()} allocations in the scan loop)
   * @param prefixLen the number of user-key elements to compare
   *     ({@code searchPrefixKeys.size() - 1})
   * @param entryComposite the entry's CompositeKey to check against
   */
  private static boolean userKeyPrefixMatches(
      List<?> searchPrefixKeys, int prefixLen,
      CompositeKey entryComposite) {
    var entryKeys = entryComposite.getKeys();
    if (entryKeys.size() - 1 != prefixLen) {
      return false;
    }
    for (var i = 0; i < prefixLen; i++) {
      var cmp = DefaultComparator.INSTANCE.compare(
          searchPrefixKeys.get(i), entryKeys.get(i));
      if (cmp != 0) {
        return false;
      }
    }
    return true;
  }

  /** Applies the tree's write-key preprocessing before comparison with a histogram cursor. */
  public K preprocessHistogramKey(K physicalKey) {
    return preprocessWriteKey(physicalKey);
  }

  private K preprocessWriteKey(K key) {
    return keySerializer.preprocess(serializerFactory, key, (Object[]) keyTypes);
  }

  @Override
  public boolean put(@Nonnull final AtomicOperation atomicOperation,
      final K key, final RID value) {
    return update(atomicOperation, key, value, null) > 0;
  }

  @Override
  public int validatedPut(
      @Nonnull AtomicOperation atomicOperation,
      final K key,
      final RID value,
      final IndexEngineValidator<K, RID> validator) {
    return update(atomicOperation, key, value, validator);
  }

  private int update(
      @Nonnull final AtomicOperation atomicOperation,
      final K k,
      final RID rid,
      final IndexEngineValidator<K, RID> validator) {
    return calculateInsideComponentOperation(
        atomicOperation,
        operation -> {
          acquireExclusiveLock();
          try {
            var key = k;
            var value = rid;

            if (key != null) {
              key = preprocessWriteKey(key);
              final var serializedKey =
                  keySerializer.serializeNativeAsWhole(serializerFactory, key, (Object[]) keyTypes);
              // The RID allowance belongs only to the active prefix rule. Read the recorded
              // limit fresh, as index-level key preparation does.
              // Configuration trees have no margin and must not read their own configuration
              // while its write lock is held.
              int margin = keySizeMargin > 0 && storage.getRecordedMaxIndexKeySize() > 0
                  ? keySizeMargin : 0;
              if (maxKeySize > 0 && serializedKey.length > (long) maxKeySize + margin) {
                // The display name (the index's logical name), not the internal ie_<fileBaseId>
                // component stem — this exception is user-facing.
                throw new TooBigIndexKeyException(storage.getName(),
                    "Key size is more than allowed for index '" + getDisplayName()
                        + "', operation was canceled. Current key size "
                        + serializedKey.length
                        + ", allowed  "
                        + maxKeySize,
                    getDisplayName());
              }
              var firstWrite = prepareFirstWrite(atomicOperation, false);
              var entryValidator = validator;
              if (firstWrite instanceof BTreeFileStates.PrivateFirstWrite) {
                if (entryValidator != null) {
                  var result = entryValidator.validate(key, null, value);
                  if (result == IndexEngineValidator.IGNORE) {
                    return -1;
                  }
                  value = (RID) result;
                  entryValidator = null;
                }
                // The validator can put into this tree. Search its new pages if it did.
                if (!atomicOperation.hasChangesForPage(fileId, ENTRY_POINT_INDEX)) {
                  return insertFirstDataEntry(atomicOperation, serializedKey,
                      serializeValue(value));
                }
              } else if (firstWrite instanceof BTreeFileStates.Claim claim) {
                return putFirstDataEntry(atomicOperation, claim, key, serializedKey, value,
                    entryValidator);
              }
              var bucketSearchResult =
                  findBucketForUpdate(key, serializedKey, atomicOperation);

              var keyBucketCacheEntry =
                  loadPageForWrite(
                      atomicOperation, fileId, bucketSearchResult.getLastPathItem(), true);
              var keyBucket =
                  new CellBTreeSingleValueBucketV3<K>(keyBucketCacheEntry);
              final byte[] oldRawValue;
              if (bucketSearchResult.getItemIndex() > -1) {
                oldRawValue =
                    keyBucket.getRawValue(bucketSearchResult.getItemIndex(), keySerializer,
                        serializerFactory);
              } else {
                oldRawValue = null;
              }
              final RID oldValue;
              if (oldRawValue == null) {
                oldValue = null;
              } else {
                final int collectionId = ShortSerializer.INSTANCE.deserializeNative(oldRawValue, 0);
                final var collectionPosition =
                    LongSerializer.deserializeNative(
                        oldRawValue, ShortSerializer.SHORT_SIZE);
                oldValue = CellBTreeSingleValueBucketV3.decodeRID(collectionId, collectionPosition);
              }

              if (entryValidator != null) {
                var failure = true; // assuming validation throws by default
                var ignored = false;

                try {

                  final var result = entryValidator.validate(key, oldValue, value);
                  if (result == IndexEngineValidator.IGNORE) {
                    ignored = true;
                    failure = false;
                    return -1;
                  }

                  value = (RID) result;
                  failure = false;
                } finally {
                  if (failure || ignored) {
                    keyBucketCacheEntry.close();
                  }
                }
              }

              final var serializedValue = serializeValue(value);

              int insertionIndex;
              final int sizeDiff;
              if (bucketSearchResult.getItemIndex() >= 0) {
                // Key already exists — this is an update, not an insert.
                assert oldRawValue != null;

                if (oldRawValue.length == serializedValue.length) {
                  keyBucket.updateValue(
                      bucketSearchResult.getItemIndex(), serializedValue, serializedKey.length);
                  keyBucketCacheEntry.close();
                  return 0; // update, not insert
                } else {
                  keyBucket.removeLeafEntry(bucketSearchResult.getItemIndex(), serializedKey);
                  insertionIndex = bucketSearchResult.getItemIndex();
                  sizeDiff = 0;
                }
              } else {
                insertionIndex = -bucketSearchResult.getItemIndex() - 1;
                sizeDiff = 1;
              }

              // GC flag: attempt tombstone filtering at most once per insert.
              // If GC frees enough space, the retry succeeds without splitting.
              // If not, the normal split proceeds on the already-filtered bucket.
              boolean gcAttempted = false;

              while (!keyBucket.addLeafEntry(insertionIndex, serializedKey, serializedValue)) {
                // Attempt tombstone GC before splitting — removes tombstones
                // below the global LWM and demotes stale SnapshotMarkerRIDs.
                if (!gcAttempted) {
                  gcAttempted = true;
                  int removedCount =
                      filterAndRebuildBucket(keyBucket);
                  if (removedCount > 0) {
                    updateSize(-removedCount, atomicOperation);
                    // Re-derive insertion index — bucket contents shifted after GC.
                    insertionIndex =
                        -keyBucket.find(
                            serializedKey, keySerializer, serializerFactory) - 1;
                    assert insertionIndex >= 0
                        : "Insertion index must be non-negative after GC, got "
                            + insertionIndex;
                    continue;
                  }
                }

                bucketSearchResult =
                    splitBucket(
                        keyBucket,
                        keyBucketCacheEntry,
                        bucketSearchResult.getPath(),
                        bucketSearchResult.getInsertionIndexes(),
                        insertionIndex,
                        atomicOperation);

                insertionIndex = bucketSearchResult.getItemIndex();

                final var pageIndex = bucketSearchResult.getLastPathItem();

                if (pageIndex != keyBucketCacheEntry.getPageIndex()) {
                  keyBucketCacheEntry.close();

                  keyBucketCacheEntry = loadPageForWrite(atomicOperation, fileId, pageIndex, true);
                }

                //noinspection ObjectAllocationInLoop
                keyBucket = new CellBTreeSingleValueBucketV3<>(keyBucketCacheEntry);
              }

              keyBucketCacheEntry.close();

              if (sizeDiff != 0) {
                updateSize(sizeDiff, atomicOperation);
              }
              // sizeDiff == 1 means a new key was inserted;
              // sizeDiff == 0 means a value was updated (remove + re-insert).
              return sizeDiff;
            } else {
              var firstWrite = prepareFirstWrite(atomicOperation, true);
              if (firstWrite instanceof BTreeFileStates.PrivateFirstWrite) {
                return putFirstPrivateNullEntry(atomicOperation, value, validator);
              }
              if (firstWrite instanceof BTreeFileStates.Claim claim) {
                return putFirstNullEntry(atomicOperation, claim, value, validator);
              }
              return writeNullEntry(atomicOperation, value, validator);
            }
          } finally {
            releaseExclusiveLock();
          }
        });
  }

  private int writeNullEntry(AtomicOperation operation, RID value,
      @Nullable IndexEngineValidator<K, RID> validator) throws IOException {
    int sizeDiff;
    try (var entry = loadPageForWrite(operation, nullBucketFileId, 0, true)) {
      var bucket = new CellBTreeSingleValueV3NullBucket(entry);
      var oldValue = bucket.getValue();
      if (validator != null
          && validator.validate(null, oldValue, value) == IndexEngineValidator.IGNORE) {
        return -1;
      }
      sizeDiff = oldValue == null ? 1 : 0;
      bucket.setValue(value);
    }
    updateSize(sizeDiff, operation);
    return sizeDiff;
  }

  private int putFirstPrivateNullEntry(AtomicOperation operation, RID value,
      @Nullable IndexEngineValidator<K, RID> validator) throws IOException {
    if (validator != null) {
      var oldValue = operation.hasChangesForPage(nullBucketFileId, ENTRY_POINT_INDEX)
          ? getNullKeyPinned(operation) : null;
      if (validator.validate(null, oldValue, value) == IndexEngineValidator.IGNORE) {
        return -1;
      }
    }

    // Recheck each file after validation. A nested put can initialize either path.
    boolean initializeData = !operation.hasChangesForPage(fileId, ENTRY_POINT_INDEX);
    boolean initializeBucket = !operation.hasChangesForPage(nullBucketFileId, ENTRY_POINT_INDEX);
    if (!initializeData && !initializeBucket) {
      return writeNullEntry(operation, value, null);
    }
    try {
      if (initializeData) {
        initializeDataFile(operation);
      }
      if (initializeBucket) {
        initializeNullBucketFile(operation);
      }
      return writeNullEntry(operation, value, null);
    } catch (Throwable failure) {
      operation.rollbackInProgress();
      throw failure;
    }
  }

  private static byte[] serializeValue(RID value) {
    var bytes = new byte[ShortSerializer.SHORT_SIZE + LongSerializer.LONG_SIZE];
    ShortSerializer.INSTANCE.serializeNative((short) value.getCollectionId(), bytes, 0);
    LongSerializer.serializeNative(value.getCollectionPosition(), bytes,
        ShortSerializer.SHORT_SIZE);
    return bytes;
  }

  private @Nullable BTreeFileStates.FirstWrite prepareFirstWrite(AtomicOperation operation,
      boolean rawNull) {
    if (formatPolicy != FormatPolicy.LAZY_PAGES) {
      return null;
    }

    var files = requireFileStates(false);
    var snapshot = files.data().snapshot();
    var data = files.data().state(snapshot);
    var bucket = rawNull ? files.nullBucket().state(snapshot) : null;
    boolean initializePrivate = checkPutFile(operation, snapshot, files.data(), data);
    if (rawNull) {
      initializePrivate |= checkPutFile(operation, snapshot, files.nullBucket(), bucket);
    }
    if (initializePrivate) {
      return BTreeFileStates.PrivateFirstWrite.INSTANCE;
    }
    boolean checkData = mayInitialize(operation, files.data(), data);
    boolean checkBucket = mayInitialize(operation, files.nullBucket(), bucket);
    if (!checkData && !checkBucket) {
      return null;
    }

    synchronized (files.data().pair()) {
      snapshot = files.snapshot();
      data = snapshot.state(files.data());
      bucket = rawNull ? snapshot.state(files.nullBucket()) : null;
      checkPutFile(operation, snapshot, files.data(), data);
      if (rawNull) {
        checkPutFile(operation, snapshot, files.nullBucket(), bucket);
      }
      boolean initializeData = checkData && needsInitialization(files.data(), data);
      boolean initializeBucket = checkBucket && needsInitialization(files.nullBucket(), bucket);
      return initializeData || initializeBucket
          ? files.claimInitialization(operation, initializeData, initializeBucket) : null;
    }
  }

  private boolean checkPutFile(AtomicOperation operation, @Nullable Snapshot snapshot,
      BTreeFileStates.File file, @Nullable State state) {
    rejectInDoubt(state, file.bucket());
    if (state == null && isEmptyWithoutSlot(operation, snapshot, file)) {
      if (snapshot.isCreating()) {
        return true;
      }
      throw unavailableFile(file.bucket());
    }
    return false;
  }

  private static boolean mayInitialize(AtomicOperation operation, BTreeFileStates.File file,
      @Nullable State state) {
    return (state == State.UNKNOWN || state == State.UNINITIALISED) && operation.isActive()
        && !operation.hasChangesForPage(file.id(), ENTRY_POINT_INDEX);
  }

  private boolean needsInitialization(BTreeFileStates.File file, @Nullable State state) {
    if (state == State.UNKNOWN) {
      state = discoverFileState(file);
      file.remember(state);
    }
    if (state != State.UNINITIALISED) {
      return false;
    }
    if (file.isClaimed()) {
      throw new CellBTreeSingleValueV3Exception(
          "B-tree file already has a first writer: " + physicalFileName(file.bucket()), this);
    }
    return true;
  }

  private void probeFirstWrite(BTreeFileStates.Claim claim) {
    // Memory storage can reuse the blank frames that remain after a rollback.
    if (!(writeCache instanceof DirectMemoryOnlyDiskCache)) {
      if (claim.initializesData()) {
        rejectCommittedFirstPage(fileId, false);
      }
      if (claim.initializesBucket()) {
        rejectCommittedFirstPage(nullBucketFileId, true);
      }
    }
  }

  private void rejectCommittedFirstPage(long id, boolean bucket) {
    // The atomic operation's extent can hide committed pages after a same-name re-add.
    var page = readCache.silentLoadForRead(id, ENTRY_POINT_INDEX, writeCache, true);
    if (page != null) {
      readCache.releaseFromRead(page);
      throw new CellBTreeSingleValueV3Exception(
          "Uninitialised B-tree file already has a committed page: " + physicalFileName(bucket),
          this);
    }
  }

  private int putFirstDataEntry(AtomicOperation operation, BTreeFileStates.Claim claim,
      K key, byte[] serializedKey, RID value, @Nullable IndexEngineValidator<K, RID> validator)
      throws IOException {
    try (claim) {
      probeFirstWrite(claim);
      if (validator != null) {
        var result = validator.validate(key, null, value);
        if (result == IndexEngineValidator.IGNORE) {
          return -1;
        }
        value = (RID) result;
      }
      var serializedValue = serializeValue(value);
      claim.register();
      return insertFirstDataEntry(operation, serializedKey, serializedValue);
    }
  }

  private int insertFirstDataEntry(AtomicOperation operation, byte[] serializedKey,
      byte[] serializedValue) throws IOException {
    try {
      initializeDataFile(operation);
      try (var root = loadPageForWrite(operation, fileId, ROOT_INDEX, true)) {
        // The root is a new empty leaf. There is nothing to search or redistribute.
        var bucket = new CellBTreeSingleValueBucketV3<K>(root);
        if (!bucket.addLeafEntry(0, serializedKey, serializedValue)) {
          throw new CellBTreeSingleValueV3Exception(
              "First entry does not fit in the root of B-tree file: " + physicalFileName(false),
              this);
        }
      }
      updateSize(1, operation);
      return 1;
    } catch (Throwable failure) {
      operation.rollbackInProgress();
      throw failure;
    }
  }

  private int putFirstNullEntry(AtomicOperation operation, BTreeFileStates.Claim claim,
      RID value, @Nullable IndexEngineValidator<K, RID> validator) throws IOException {
    try (claim) {
      probeFirstWrite(claim);
      // In a mixed pair the live bucket supplies the old value without taking a write overlay.
      var oldValue = claim.initializesBucket() ? null : getNullKeyPinned(operation);
      if (validator != null
          && validator.validate(null, oldValue, value) == IndexEngineValidator.IGNORE) {
        return -1;
      }
      claim.register();
      try {
        if (claim.initializesData()) {
          initializeDataFile(operation);
        }
        if (claim.initializesBucket()) {
          initializeNullBucketFile(operation);
        }
        try (var entry = loadPageForWrite(operation, nullBucketFileId, 0, true)) {
          new CellBTreeSingleValueV3NullBucket(entry).setValue(value);
        }
        int sizeDiff = oldValue == null ? 1 : 0;
        updateSize(sizeDiff, operation);
        return sizeDiff;
      } catch (Throwable failure) {
        operation.rollbackInProgress();
        throw failure;
      }
    }
  }

  @Override
  public void close() {
    acquireExclusiveLock();
    try {
      readCache.closeFile(fileId, true, writeCache);
      readCache.closeFile(nullBucketFileId, true, writeCache);
    } finally {
      releaseExclusiveLock();
    }
  }

  @Override
  public void delete(@Nonnull final AtomicOperation atomicOperation) {
    executeInsideComponentOperation(
        atomicOperation,
        operation -> {
          acquireExclusiveLock();
          try {
            deleteFile(atomicOperation, fileId, dataIdentity);
            deleteFile(atomicOperation, nullBucketFileId, nullIdentity);
          } finally {
            releaseExclusiveLock();
          }
        });
  }

  /**
   * Returns the disk-cache file id of this BTree's primary data file. Used by the
   * recovery-time orphan-truncation pass to iterate the four EP-equipped storage
   * components polymorphically; the three sibling components
   * ({@code SharedLinkBagBTree}, {@code CollectionPositionMapV2},
   * {@code PaginatedCollectionV2}) expose the same accessor.
   */
  @Override
  public long getFileId() {
    return fileId;
  }

  @Override
  protected boolean allowsPagelessOrphanCheck() {
    return formatPolicy == FormatPolicy.LAZY_PAGES;
  }

  @Override
  protected int readLogicalPageCountFromEntryPoint(@Nonnull final AtomicOperation atomicOperation)
      throws IOException {
    try (final var entryPointCacheEntry =
        loadPageForRead(atomicOperation, fileId, ENTRY_POINT_INDEX)) {
      final var entryPoint =
          new CellBTreeSingleValueEntryPointV3<K>(entryPointCacheEntry);
      return entryPoint.getPagesSize();
    }
  }

  @Override
  protected String getComponentTypeName() {
    return "BTree";
  }

  @Override
  protected String getLogicalCountFieldName() {
    // The entry point stores the highest occupied data-page index in pagesSize.
    // initializeDataFile creates the root at index 1 and seeds pagesSize to 1.
    return "pagesSize";
  }

  @Override
  public void load(
      final String name,
      final int keySize,
      final PropertyTypeInternal[] keyTypes,
      final BinarySerializer<K> keySerializer, @Nonnull AtomicOperation atomicOperation) {
    acquireExclusiveLock();
    try {
      fileId = openFile(atomicOperation, getFullName(), dataIdentity);
      nullBucketFileId = openFile(atomicOperation, name + nullFileExtension, nullIdentity);
      bindFileStates(atomicOperation);

      this.keySize = keySize;
      this.maxKeySize =
          GlobalConfiguration.BTREE_MAX_KEY_SIZE.getValueAsInteger();
      this.keyTypes = keyTypes;
      this.keySerializer = keySerializer;
    } catch (final IOException e) {
      throw BaseException.wrapException(
          new CellBTreeSingleValueV3Exception("Exception during loading of sbtree " + name, this),
          e, storage.getName());
    } finally {
      releaseExclusiveLock();
    }
  }

  private boolean checkCreationFiles(AtomicOperation operation) {
    var data = writeCache.registeredFileId(physicalFileName(false));
    var bucket = writeCache.registeredFileId(physicalFileName(true));
    checkCreationId(operation, data, dataIdentity, false);
    checkCreationId(operation, bucket, nullIdentity, true);
    // A committed file deleted by this operation stays positively registered until apply.
    boolean reuseData = data != null && data > 0;
    boolean reuseBucket = bucket != null && bucket > 0;
    if (reuseData != reuseBucket) {
      throw rejectCreation(operation, reuseData, "Cannot create a mixed B-tree pair");
    }
    return !reuseData;
  }

  private void checkCreationId(AtomicOperation operation, @Nullable Integer registered,
      @Nullable PageFileIdentity identity, boolean bucket) {
    if (registered != null || identity != null) {
      int internalId = identity == null ? Math.abs(registered) : identity.internalId();
      long id = AbstractWriteCache.composeFileId(writeCache.getId(), internalId);
      if (atomicOperationsManager.getBTreeFileStates().createdBy(operation, id)) {
        throw rejectCreation(operation, bucket, "B-tree file already used by this operation");
      }
    }
  }

  private CellBTreeSingleValueV3Exception rejectCreation(AtomicOperation operation, boolean bucket,
      String reason) {
    // A caught rejection must not commit the earlier deletion or its pending page changes.
    operation.rollbackInProgress();
    return new CellBTreeSingleValueV3Exception(reason + ": " + physicalFileName(bucket), this);
  }

  private void bindFileStates(AtomicOperation operation) {
    if (formatPolicy == FormatPolicy.LAZY_PAGES) {
      fileStates = atomicOperationsManager.getBTreeFileStates()
          .bind(operation, fileId, nullBucketFileId);
      creatorHandle = fileStates.isCreationOwner(operation);
    }
  }

  private boolean isUninitialised(AtomicOperation operation, boolean bucket) {
    if (formatPolicy != FormatPolicy.LAZY_PAGES) {
      return false;
    }

    var files = requireFileStates(bucket);
    var file = files.file(bucket);
    var snapshot = file.snapshot();
    var state = file.state(snapshot);
    if (state == null) {
      return isEmptyWithoutSlot(operation, snapshot, file);
    }
    rejectInDoubt(state, file.bucket());
    if (state == State.UNKNOWN) {
      if (!operation.isActive() || operation.hasChangesForPage(file.id(), ENTRY_POINT_INDEX)) {
        return false;
      }
      acquireSharedLock();
      try {
        synchronized (file.pair()) {
          snapshot = file.snapshot();
          state = file.state(snapshot);
          if (state == null) {
            return isEmptyWithoutSlot(operation, snapshot, file);
          }
          rejectInDoubt(state, file.bucket());
          if (state == State.UNKNOWN) {
            state = discoverFileState(file);
            file.remember(state);
          }
          return state == State.UNINITIALISED;
        }
      } finally {
        releaseSharedLock();
      }
    }
    return state == State.UNINITIALISED && operation.isActive()
        && !operation.hasChangesForPage(file.id(), 0);
  }

  private BTreeFileStates.Binding requireFileStates(boolean bucket) {
    var files = fileStates;
    if (files == null) {
      throw unavailableFile(bucket);
    }
    return files;
  }

  private boolean isEmptyWithoutSlot(AtomicOperation operation, Snapshot snapshot,
      BTreeFileStates.File file) {
    if (creatorHandle) {
      if (snapshot.isCreationRolledBack()) {
        return true;
      }
      if (snapshot.isCreating() && fileStates.isCreationOwner(operation) && operation.isActive()) {
        return !operation.hasChangesForPage(file.id(), ENTRY_POINT_INDEX);
      }
    }
    throw unavailableFile(file.bucket());
  }

  private CellBTreeSingleValueV3Exception unavailableFile(boolean bucket) {
    return new CellBTreeSingleValueV3Exception(
        "B-tree file has no usable state: " + physicalFileName(bucket), this);
  }

  private void rejectInDoubt(@Nullable State state, boolean bucket) {
    if (state == State.IN_DOUBT) {
      throw new CellBTreeSingleValueV3Exception(
          "B-tree file is in doubt: " + physicalFileName(bucket), this);
    }
  }

  private String physicalFileName(boolean bucket) {
    if (!bucket) {
      return dataIdentity == null ? getFullName() : PageFileNames.layout28(dataIdentity);
    }
    return nullIdentity == null ? getName() + nullFileExtension
        : PageFileNames.layout28(nullIdentity);
  }

  /**
   * Classifies the data file under the disk lifecycle lock before any engine count read.
   * Removes all pages only if page 0 is present and its pagesSize field is zero.
   */
  public void checkDataFileAtOpen(AtomicOperation operation, String indexName) {
    if (formatPolicy != FormatPolicy.LAZY_PAGES) {
      return;
    }

    var file = requireFileStates(false).file(false);
    var observed = physicalSize(operation, fileId, PhysicalReadIntent.DEFENSIVE_PRESENCE) == 0
        ? null : readFileState(file);
    // A verified read can report damage and return a page. Stop if storage latched the error.
    storage.checkErrorState();
    if (observed == State.UNINITIALISED) {
      // readFileState has released both the lock and pin before the cache purges the file.
      var fileName = writeCache.nativeFileNameById(fileId);
      try {
        readCache.shrinkFile(fileId, 0, writeCache);
      } catch (IOException | RuntimeException cause) {
        var failure = new StorageException(storage.getName(),
            "The check could not complete page removal for file '" + fileName
                + "' of index '" + indexName + "'.");
        failure.initCause(cause);
        throw failure;
      }
      rememberOpenState(file, State.UNINITIALISED);
      LogManager.instance().warn(this, storage.getName(),
          "Removed all pages from file '%s' of index '%s'."
              + " No entries remain in this file. Other files of the index can still hold entries."
              + " If the index held entries before this check, rebuild the index"
              + " before the next incremental backup.",
          fileName, indexName);
    } else {
      rememberOpenState(file, observed == null ? State.UNINITIALISED : observed);
    }
  }

  private static void rememberOpenState(BTreeFileStates.File file, State state) {
    synchronized (file.pair()) {
      file.remember(state);
    }
  }

  private State discoverFileState(BTreeFileStates.File file) {
    var state = readFileState(file);
    return state == null ? State.UNINITIALISED : state;
  }

  @Nullable private State readFileState(BTreeFileStates.File file) {
    var page = readCache.silentLoadForRead(file.id(), ENTRY_POINT_INDEX, writeCache, true);
    if (page == null) {
      return null;
    }

    try {
      var stamp = page.acquireSharedLock();
      try {
        return file.bucket() || new CellBTreeSingleValueEntryPointV3<K>(page).getPagesSize() != 0
            ? State.INITIALISED : State.UNINITIALISED;
      } finally {
        page.releaseSharedLock(stamp);
      }
    } finally {
      readCache.releaseFromRead(page);
    }
  }

  @Override
  public long size(@Nonnull AtomicOperation atomicOperation) {
    try {
      if (isUninitialised(atomicOperation, false)) {
        return 0;
      }
      return executeOptimisticStorageRead(
          atomicOperation,
          () -> {
            final var pageView =
                loadPageOptimistic(atomicOperation, fileId, ENTRY_POINT_INDEX);
            final var entryPoint =
                new CellBTreeSingleValueEntryPointV3<K>(pageView);
            return entryPoint.getTreeSize();
          },
          () -> {
            try (final var entryPointCacheEntry =
                loadPageForRead(atomicOperation, fileId, ENTRY_POINT_INDEX)) {
              final var entryPoint =
                  new CellBTreeSingleValueEntryPointV3<K>(entryPointCacheEntry);
              return entryPoint.getTreeSize();
            }
          });
    } catch (final IOException e) {
      throw BaseException.wrapException(
          new CellBTreeSingleValueV3Exception(
              "Error during retrieving of size of index " + getName(), this),
          e, storage.getName());
    }
  }

  @Override
  public long getApproximateEntriesCount(@Nonnull AtomicOperation atomicOperation) {
    try {
      if (isUninitialised(atomicOperation, false)) {
        return 0;
      }
      return executeOptimisticStorageRead(
          atomicOperation,
          () -> {
            final var pageView =
                loadPageOptimistic(atomicOperation, fileId, ENTRY_POINT_INDEX);
            final var entryPoint =
                new CellBTreeSingleValueEntryPointV3<K>(pageView);
            return entryPoint.getApproximateEntriesCount();
          },
          () -> {
            try (final var entryPointCacheEntry =
                loadPageForRead(atomicOperation, fileId, ENTRY_POINT_INDEX)) {
              final var entryPoint =
                  new CellBTreeSingleValueEntryPointV3<K>(entryPointCacheEntry);
              return entryPoint.getApproximateEntriesCount();
            }
          });
    } catch (final IOException e) {
      throw BaseException.wrapException(
          new CellBTreeSingleValueV3Exception(
              "Error during retrieving approximate entries count of index "
                  + getName(),
              this),
          e, storage.getName());
    }
  }

  @Override
  public void setApproximateEntriesCount(
      @Nonnull AtomicOperation atomicOperation, long count) {
    assert count >= 0
        : "setApproximateEntriesCount called with negative count: " + count;
    executeInsideComponentOperation(
        atomicOperation,
        operation -> {
          if (skipApproximateCountWrite(operation, count)) {
            return;
          }
          try (final var entryPointCacheEntry =
              loadPageForWrite(
                  atomicOperation, fileId, ENTRY_POINT_INDEX, true)) {
            final var entryPoint =
                new CellBTreeSingleValueEntryPointV3<K>(entryPointCacheEntry);
            entryPoint.setApproximateEntriesCount(count);
          }
        });
  }

  @Override
  public void addToApproximateEntriesCount(
      @Nonnull AtomicOperation atomicOperation, long delta) {
    executeInsideComponentOperation(
        atomicOperation,
        operation -> {
          if (skipApproximateCountWrite(operation, delta)) {
            return;
          }
          try (final var entryPointCacheEntry =
              loadPageForWrite(
                  atomicOperation, fileId, ENTRY_POINT_INDEX, true)) {
            final var entryPoint =
                new CellBTreeSingleValueEntryPointV3<K>(entryPointCacheEntry);
            long updated = entryPoint.getApproximateEntriesCount() + delta;
            assert updated >= 0
                : "approximateEntriesCount underflow: current="
                    + entryPoint.getApproximateEntriesCount()
                    + " delta=" + delta;
            entryPoint.setApproximateEntriesCount(updated);
          }
        });
  }

  private boolean skipApproximateCountWrite(AtomicOperation operation, long value) {
    if (!isUninitialised(operation, false)) {
      return false;
    }
    if (value != 0) {
      throw new CellBTreeSingleValueV3Exception(
          "Cannot write approximate entry count value " + value
              + " to uninitialised B-tree " + getName() + ".",
          this);
    }
    return true;
  }

  /**
   * Enables the compact-RID growth allowance for one variable-length user key.
   * Non-unique engines call this on creation and load, before publishing the tree.
   */
  public void configureKeySizeMargin(PropertyTypeInternal[] userKeyTypes) {
    keySizeMargin = userKeyTypes != null && userKeyTypes.length == 1
        && (userKeyTypes[0] == PropertyTypeInternal.STRING
            || userKeyTypes[0] == PropertyTypeInternal.BINARY) ? Long.BYTES : 0;
  }

  @Override
  public RID remove(@Nonnull final AtomicOperation atomicOperation, final K key) {
    return calculateInsideComponentOperation(
        atomicOperation,
        operation -> {
          acquireExclusiveLock();
          try {
            if (key != null) {
              final RID removedValue;

              final var bucketSearchResult =
                  findBucketForRemove(key, atomicOperation);
              if (bucketSearchResult.isPresent()) {
                final var removeSearchResult = bucketSearchResult.get();

                final byte[] rawValue;
                try (final var keyBucketCacheEntry =
                    loadPageForWrite(
                        atomicOperation, fileId, removeSearchResult.getLeafPageIndex(), true)) {
                  final var keyBucket =
                      new CellBTreeSingleValueBucketV3<K>(keyBucketCacheEntry);
                  rawValue =
                      keyBucket.getRawValue(
                          removeSearchResult.getLeafEntryPageIndex(), keySerializer,
                          serializerFactory);
                  final var serializedKey =
                      keyBucket.getRawKey(
                          removeSearchResult.getLeafEntryPageIndex(), keySerializer,
                          serializerFactory);
                  keyBucket.removeLeafEntry(
                      removeSearchResult.getLeafEntryPageIndex(), serializedKey);
                  updateSize(-1, atomicOperation);

                  final int collectionId = ShortSerializer.INSTANCE.deserializeNative(rawValue, 0);
                  final var collectionPosition =
                      LongSerializer.deserializeNative(
                          rawValue, ShortSerializer.SHORT_SIZE);

                  removedValue =
                      CellBTreeSingleValueBucketV3.decodeRID(collectionId, collectionPosition);
                }
              } else {
                return null;
              }

              return removedValue;
            } else {
              return removeNullKey(atomicOperation);
            }
          } finally {
            releaseExclusiveLock();
          }
        });
  }

  /**
   * Balance leaf node after item deletion. If the node reaches the minimal size, it will be merged
   * with its sibling. If the sibling is also too small, the parent node will be merged as well. It
   * is planned to be used in the future in periodic B-Tree GC.
   */
  @SuppressWarnings("unused")
  private boolean balanceLeafNodeAfterItemDelete(
      final AtomicOperation atomicOperation,
      final RemoveSearchResult removeSearchResult,
      final CellBTreeSingleValueBucketV3<K> keyBucket)
      throws IOException {
    final var parentItem =
        removeSearchResult.getPath().getLast();

    try (final var parentCacheEntry =
        loadPageForWrite(atomicOperation, fileId, parentItem.getPageIndex(), true)) {
      final var parentBucket =
          new CellBTreeSingleValueBucketV3<K>(parentCacheEntry);

      if (parentItem.isLeftChild()) {
        final var rightSiblingPageIndex = parentBucket.getRight(parentItem.getIndexInsidePage());

        // merge with left sibling
        try (final var rightSiblingEntry =
            loadPageForWrite(atomicOperation, fileId, rightSiblingPageIndex, true)) {
          final var rightSiblingBucket =
              new CellBTreeSingleValueBucketV3<K>(rightSiblingEntry);
          final var success =
              deleteFromNonLeafNode(atomicOperation, parentBucket, removeSearchResult.getPath());

          if (success) {
            final var leftSiblingIndex = keyBucket.getLeftSibling();
            assert rightSiblingBucket.getLeftSibling() == keyBucket.getCacheEntry().getPageIndex();

            rightSiblingBucket.setLeftSibling(leftSiblingIndex);

            if (leftSiblingIndex > 0) {
              try (final var leftSiblingEntry =
                  loadPageForWrite(atomicOperation, fileId, leftSiblingIndex, true)) {
                final var leftSiblingBucket =
                    new CellBTreeSingleValueBucketV3<K>(leftSiblingEntry);

                leftSiblingBucket.setRightSibling(rightSiblingPageIndex);
              }
            }

            return true;
          }

          return false;
        }
      }

      final var leftSiblingPageIndex = parentBucket.getLeft(parentItem.getIndexInsidePage());
      try (final var leftSiblingEntry =
          loadPageForWrite(atomicOperation, fileId, leftSiblingPageIndex, true)) {
        // merge with right sibling
        final var leftSiblingBucket =
            new CellBTreeSingleValueBucketV3<K>(leftSiblingEntry);
        final var success =
            deleteFromNonLeafNode(atomicOperation, parentBucket, removeSearchResult.getPath());

        if (success) {
          final var rightSiblingIndex = keyBucket.getRightSibling();

          assert leftSiblingBucket.getRightSibling() == keyBucket.getCacheEntry().getPageIndex();
          leftSiblingBucket.setRightSibling(rightSiblingIndex);

          if (rightSiblingIndex > 0) {
            try (final var rightSiblingEntry =
                loadPageForWrite(atomicOperation, fileId, rightSiblingIndex, true)) {
              final var rightSibling =
                  new CellBTreeSingleValueBucketV3<K>(rightSiblingEntry);
              rightSibling.setLeftSibling(leftSiblingPageIndex);
            }
          }

          return true;
        }

        return false;
      }
    }
  }

  private boolean deleteFromNonLeafNode(
      final AtomicOperation atomicOperation,
      final CellBTreeSingleValueBucketV3<K> bucket,
      final List<RemovalPathItem> path)
      throws IOException {
    final var bucketSize = bucket.size();
    assert bucketSize > 0;

    // currently processed node is a root node
    if (path.size() == 1) {
      if (bucketSize == 1) {
        return false;
      }
    }

    final var currentItem = path.getLast();

    if (bucketSize > 1) {
      bucket.removeNonLeafEntry(
          currentItem.getIndexInsidePage(), currentItem.isLeftChild(), keySerializer,
          serializerFactory);

      return true;
    }

    final var parentItem = path.get(path.size() - 2);

    try (final var parentCacheEntry =
        loadPageForWrite(atomicOperation, fileId, parentItem.getPageIndex(), true)) {
      final var parentBucket =
          new CellBTreeSingleValueBucketV3<K>(parentCacheEntry);

      final int orphanPointer;
      if (currentItem.isLeftChild()) {
        orphanPointer = bucket.getRight(currentItem.getIndexInsidePage());
      } else {
        orphanPointer = bucket.getLeft(currentItem.getIndexInsidePage());
      }

      if (parentItem.isLeftChild()) {
        final var rightSiblingPageIndex = parentBucket.getRight(parentItem.getIndexInsidePage());
        try (final var rightSiblingEntry =
            loadPageForWrite(atomicOperation, fileId, rightSiblingPageIndex, true)) {
          final var rightSiblingBucket =
              new CellBTreeSingleValueBucketV3<K>(rightSiblingEntry);

          final var rightSiblingBucketSize = rightSiblingBucket.size();
          if (rightSiblingBucketSize > 1) {
            return rotateNoneLeafLeftAndRemoveItem(
                parentItem, parentBucket, bucket, rightSiblingBucket, orphanPointer);
          } else if (rightSiblingBucketSize == 1) {
            return mergeNoneLeafWithRightSiblingAndRemoveItem(
                atomicOperation,
                parentItem,
                parentBucket,
                bucket,
                rightSiblingBucket,
                orphanPointer,
                path);
          }

          return false;
        }
      } else {
        final var leftSiblingPageIndex = parentBucket.getLeft(parentItem.getIndexInsidePage());
        try (final var leftSiblingEntry =
            loadPageForWrite(atomicOperation, fileId, leftSiblingPageIndex, true)) {
          final var leftSiblingBucket =
              new CellBTreeSingleValueBucketV3<K>(leftSiblingEntry);
          assert !leftSiblingBucket.isEmpty();

          final var leftSiblingBucketSize = leftSiblingBucket.size();
          if (leftSiblingBucketSize > 1) {
            return rotateNoneLeafRightAndRemoveItem(
                parentItem, parentBucket, bucket, leftSiblingBucket, orphanPointer);
          } else if (leftSiblingBucketSize == 1) {
            return mergeNoneLeafWithLeftSiblingAndRemoveItem(
                atomicOperation,
                parentItem,
                parentBucket,
                bucket,
                leftSiblingBucket,
                orphanPointer,
                path);
          }

          return false;
        }
      }
    }
  }

  private boolean rotateNoneLeafRightAndRemoveItem(
      final RemovalPathItem parentItem,
      final CellBTreeSingleValueBucketV3<K> parentBucket,
      final CellBTreeSingleValueBucketV3<K> bucket,
      final CellBTreeSingleValueBucketV3<K> leftSibling,
      final int orhanPointer) {
    if (bucket.size() != 1 || leftSibling.size() <= 1) {
      throw new CellBTreeSingleValueV3Exception("BTree is broken", this);
    }

    final var bucketKey = parentBucket.getRawKey(parentItem.getIndexInsidePage(), keySerializer,
        serializerFactory);
    final var leftSiblingSize = leftSibling.size();

    final var separatorKey = leftSibling.getRawKey(leftSiblingSize - 1, keySerializer,
        serializerFactory);

    if (!parentBucket.updateKey(parentItem.getIndexInsidePage(), separatorKey, keySerializer,
        serializerFactory)) {
      return false;
    }

    final var bucketLeft = leftSibling.getRight(leftSiblingSize - 1);

    leftSibling.removeNonLeafEntry(leftSiblingSize - 1, false, keySerializer, serializerFactory);

    bucket.removeNonLeafEntry(0, true, keySerializer, serializerFactory);

    final var result = bucket.addNonLeafEntry(0, bucketLeft, orhanPointer, bucketKey);
    assert result;

    return true;
  }

  private boolean rotateNoneLeafLeftAndRemoveItem(
      final RemovalPathItem parentItem,
      final CellBTreeSingleValueBucketV3<K> parentBucket,
      final CellBTreeSingleValueBucketV3<K> bucket,
      final CellBTreeSingleValueBucketV3<K> rightSibling,
      final int orphanPointer) {
    if (bucket.size() != 1 || rightSibling.size() <= 1) {
      throw new CellBTreeSingleValueV3Exception("BTree is broken", this);
    }

    final var bucketKey = parentBucket.getRawKey(parentItem.getIndexInsidePage(), keySerializer,
        serializerFactory);

    final var separatorKey = rightSibling.getRawKey(0, keySerializer, serializerFactory);

    if (!parentBucket.updateKey(parentItem.getIndexInsidePage(), separatorKey, keySerializer,
        serializerFactory)) {
      return false;
    }

    final var bucketRight = rightSibling.getLeft(0);
    bucket.removeNonLeafEntry(0, true, keySerializer, serializerFactory);

    final var result = bucket.addNonLeafEntry(0, orphanPointer, bucketRight, bucketKey);
    assert result;

    rightSibling.removeNonLeafEntry(0, true, keySerializer, serializerFactory);

    return true;
  }

  private boolean mergeNoneLeafWithRightSiblingAndRemoveItem(
      final AtomicOperation atomicOperation,
      final RemovalPathItem parentItem,
      final CellBTreeSingleValueBucketV3<K> parentBucket,
      final CellBTreeSingleValueBucketV3<K> bucket,
      final CellBTreeSingleValueBucketV3<K> rightSibling,
      final int orphanPointer,
      final List<RemovalPathItem> path)
      throws IOException {

    if (rightSibling.size() != 1 || bucket.size() != 1) {
      throw new CellBTreeSingleValueV3Exception("BTree is broken", this);
    }

    final var key = parentBucket.getRawKey(parentItem.getIndexInsidePage(), keySerializer,
        serializerFactory);
    final var success =
        deleteFromNonLeafNode(atomicOperation, parentBucket, path.subList(0, path.size() - 1));

    if (success) {
      final var rightChild = rightSibling.getLeft(0);

      final var result = rightSibling.addNonLeafEntry(0, orphanPointer, rightChild, key);
      assert result;

      addToFreeList(atomicOperation, bucket.getCacheEntry().getPageIndex());

      return true;
    }

    return false;
  }

  private boolean mergeNoneLeafWithLeftSiblingAndRemoveItem(
      final AtomicOperation atomicOperation,
      final RemovalPathItem parentItem,
      final CellBTreeSingleValueBucketV3<K> parentBucket,
      final CellBTreeSingleValueBucketV3<K> bucket,
      final CellBTreeSingleValueBucketV3<K> leftSibling,
      final int orphanPointer,
      final List<RemovalPathItem> path)
      throws IOException {

    if (leftSibling.size() != 1 || bucket.size() != 1) {
      throw new CellBTreeSingleValueV3Exception("BTree is broken", this);
    }

    final var key = parentBucket.getRawKey(parentItem.getIndexInsidePage(), keySerializer,
        serializerFactory);

    final var success =
        deleteFromNonLeafNode(atomicOperation, parentBucket, path.subList(0, path.size() - 1));

    if (success) {
      final var leftChild = leftSibling.getRight(0);
      final var result = leftSibling.addNonLeafEntry(1, leftChild, orphanPointer, key);
      assert result;

      addToFreeList(atomicOperation, bucket.getCacheEntry().getPageIndex());

      return true;
    }

    return false;
  }

  private void removePagesStoredInFreeList(
      AtomicOperation atomicOperation, IntOpenHashSet pages, int filledUpTo) throws IOException {
    final int freeListHead;

    try (final var entryCacheEntry =
        loadPageForRead(atomicOperation, fileId, ENTRY_POINT_INDEX)) {
      final var entryPoint =
          new CellBTreeSingleValueEntryPointV3<K>(entryCacheEntry);
      assert entryPoint.getPagesSize() == filledUpTo - 1;
      freeListHead = entryPoint.getFreeListHead();
    }

    var freePageIndex = freeListHead;
    while (freePageIndex >= 0) {
      pages.remove(freePageIndex);

      try (final var cacheEntry = loadPageForRead(atomicOperation, fileId, freePageIndex)) {
        final var bucket =
            new CellBTreeSingleValueBucketV3<K>(cacheEntry);
        freePageIndex = bucket.getNextFreeListPage();
        pages.remove(freePageIndex);
      }
    }
  }

  void assertFreePages(AtomicOperation atomicOperation) {
    assert atomicOperation != null;
    try {
      if (isUninitialised(atomicOperation, false)) {
        return;
      }
      executeOptimisticStorageRead(
          atomicOperation,
          () -> doAssertFreePages(atomicOperation),
          () -> doAssertFreePages(atomicOperation));
    } catch (final IOException e) {
      throw BaseException.wrapException(
          new CellBTreeSingleValueV3Exception(
              "Error during checking  of btree with name " + getName(), this),
          e, storage.getName());
    }
  }

  private void doAssertFreePages(AtomicOperation atomicOperation) throws IOException {
    final var pages = new IntOpenHashSet();
    // -ea assertion path only (called from assertFreePages). Read the logical
    // page-count horizon from the entry point so the bound matches what the
    // allocator publishes via setPagesSize, rather than the cache's physical
    // filledUpTo which can transiently include speculative cross-tx pages.
    final int upperBound;
    try (final var entryPointCacheEntry =
        loadPageForRead(atomicOperation, fileId, ENTRY_POINT_INDEX)) {
      final var entryPoint =
          new CellBTreeSingleValueEntryPointV3<K>(entryPointCacheEntry);
      upperBound = entryPoint.getPagesSize() + 1;
    }

    for (var i = 2; i < upperBound; i++) {
      pages.add(i);
    }

    removeUsedPages((int) ROOT_INDEX, pages, atomicOperation);
    removePagesStoredInFreeList(atomicOperation, pages, upperBound);

    assert pages.isEmpty();
  }

  private void removeUsedPages(
      final int pageIndex, final IntOpenHashSet pages, final AtomicOperation atomicOperation)
      throws IOException {

    try (final var cacheEntry = loadPageForRead(atomicOperation, fileId, pageIndex)) {
      final var bucket = new CellBTreeSingleValueBucketV3<K>(cacheEntry);
      if (bucket.isLeaf()) {
        return;
      }

      final var bucketSize = bucket.size();
      final var pagesToExplore = new IntArrayList(bucketSize);

      if (bucketSize > 0) {
        final var leftPage = bucket.getLeft(0);
        pages.remove(leftPage);
        pagesToExplore.add(leftPage);

        for (var i = 0; i < bucketSize; i++) {
          final var rightPage = bucket.getRight(i);
          pages.remove(rightPage);
          pagesToExplore.add(rightPage);
        }
      }

      for (var i = 0; i < pagesToExplore.size(); i++) {
        var pageToExplore = pagesToExplore.getInt(i);
        removeUsedPages(pageToExplore, pages, atomicOperation);
      }
    }
  }

  private void addToFreeList(AtomicOperation atomicOperation, int pageIndex) throws IOException {
    try (final var cacheEntry =
        loadPageForWrite(atomicOperation, fileId, pageIndex, true)) {
      final var bucket = new CellBTreeSingleValueBucketV3<K>(cacheEntry);

      try (final var entryPointEntry =
          loadPageForWrite(atomicOperation, fileId, ENTRY_POINT_INDEX, true)) {

        final var entryPoint =
            new CellBTreeSingleValueEntryPointV3<K>(entryPointEntry);

        final var freeListHead = entryPoint.getFreeListHead();
        entryPoint.setFreeListHead(pageIndex);
        bucket.setNextFreeListPage(freeListHead);
      }
    }
  }

  private RID removeNullKey(AtomicOperation operation) throws IOException {
    if (formatPolicy != FormatPolicy.LAZY_PAGES) {
      var removedValue = removeNullBucket(operation, null);
      if (removedValue != null) {
        updateSize(-1, operation);
      }
      return removedValue;
    }

    var files = requireFileStates(true);
    var snapshot = files.snapshot();
    var data = snapshot.state(files.data());
    var bucket = snapshot.state(files.nullBucket());
    rejectInDoubt(data, false);
    rejectInDoubt(bucket, true);
    boolean coldBucket = bucket == State.UNKNOWN;
    if (coldBucket) {
      synchronized (files.nullBucket().pair()) {
        var current = files.snapshot();
        bucket = current.state(files.nullBucket());
        rejectInDoubt(bucket, true);
        if (isEmptyForNullRemoval(operation, current, files.nullBucket(), bucket)) {
          return null;
        }
      }
    } else if (isEmptyForNullRemoval(operation, snapshot, files.nullBucket(), bucket)) {
      return null;
    }

    var removedValue = removeNullBucket(operation, data == null ? snapshot : null);
    if (removedValue == null) {
      return null;
    }
    // The caller holds the component and tree locks. Resolve cold data only after the
    // bucket page has been released so the pair monitor never nests inside its page lock.
    boolean emptyData;
    if (coldBucket || data == State.UNKNOWN) {
      synchronized (files.data().pair()) {
        snapshot = files.snapshot();
        data = snapshot.state(files.data());
        rejectInDoubt(data, false);
        emptyData = isEmptyForNullRemoval(operation, snapshot, files.data(), data);
      }
    } else {
      emptyData = isEmptyForNullRemoval(operation, snapshot, files.data(), data);
    }
    if (!emptyData) {
      updateSize(-1, operation);
    }
    return removedValue;
  }

  private boolean isEmptyForNullRemoval(AtomicOperation operation, Snapshot snapshot,
      BTreeFileStates.File file, @Nullable State state) {
    if (state == null) {
      return isEmptyWithoutSlot(operation, snapshot, file);
    }
    if ((state != State.UNKNOWN && state != State.UNINITIALISED) || !operation.isActive()
        || operation.hasChangesForPage(file.id(), ENTRY_POINT_INDEX)) {
      return false;
    }
    if (state == State.UNKNOWN) {
      state = discoverFileState(file);
      file.remember(state);
    }
    return state == State.UNINITIALISED;
  }

  private RID removeNullBucket(AtomicOperation atomicOperation, @Nullable Snapshot missingData)
      throws IOException {
    try (final var nullCacheEntry =
        loadPageForWrite(atomicOperation, nullBucketFileId, 0, true)) {
      final var nullBucket =
          new CellBTreeSingleValueV3NullBucket(nullCacheEntry);
      var removedValue = nullBucket.getValue();
      if (removedValue != null) {
        // A nonempty bucket can require a size update in the data file.
        if (missingData != null) {
          isEmptyWithoutSlot(atomicOperation, missingData, fileStates.data());
        }
        nullBucket.removeValue();
      }
      return removedValue;
    }
  }

  @Override
  public Stream<RawPair<K, RID>> iterateEntriesMinor(
      final K key, final boolean inclusive, final boolean ascSortOrder,
      @Nonnull AtomicOperation atomicOperation) {
    try {
      return executeOptimisticStorageRead(
          atomicOperation,
          () -> doIterateEntriesMinor(key, inclusive, ascSortOrder, atomicOperation),
          () -> doIterateEntriesMinor(key, inclusive, ascSortOrder, atomicOperation));
    } catch (final IOException e) {
      throw BaseException.wrapException(
          new CellBTreeSingleValueV3Exception(
              "Error during iteration of sbtree with name " + getName(), this),
          e, storage.getName());
    }
  }

  private Stream<RawPair<K, RID>> doIterateEntriesMinor(
      final K key, final boolean inclusive, final boolean ascSortOrder,
      @Nonnull AtomicOperation atomicOperation) {
    if (!ascSortOrder) {
      return StreamSupport.stream(
          iterateEntriesMinorDesc(key, inclusive, atomicOperation), false);
    }
    return StreamSupport.stream(
        iterateEntriesMinorAsc(key, inclusive, atomicOperation), false);
  }

  @Override
  public Stream<RawPair<K, RID>> iterateEntriesMajor(
      final K key, final boolean inclusive, final boolean ascSortOrder,
      @Nonnull AtomicOperation atomicOperation) {
    try {
      return executeOptimisticStorageRead(
          atomicOperation,
          () -> doIterateEntriesMajor(key, inclusive, ascSortOrder, atomicOperation),
          () -> doIterateEntriesMajor(key, inclusive, ascSortOrder, atomicOperation));
    } catch (final IOException e) {
      throw BaseException.wrapException(
          new CellBTreeSingleValueV3Exception(
              "Error during iteration of sbtree with name " + getName(), this),
          e, storage.getName());
    }
  }

  private Stream<RawPair<K, RID>> doIterateEntriesMajor(
      final K key, final boolean inclusive, final boolean ascSortOrder,
      @Nonnull AtomicOperation atomicOperation) {
    if (ascSortOrder) {
      return StreamSupport.stream(
          iterateEntriesMajorAsc(key, inclusive, atomicOperation), false);
    }
    return StreamSupport.stream(
        iterateEntriesMajorDesc(key, inclusive, atomicOperation), false);
  }

  @Override
  @Nullable public K firstKey(@Nonnull AtomicOperation atomicOperation) {
    assert atomicOperation != null;
    try {
      if (isUninitialised(atomicOperation, false)) {
        return null;
      }
      return executeOptimisticStorageRead(
          atomicOperation,
          () -> doFirstKey(atomicOperation),
          () -> doFirstKey(atomicOperation));
    } catch (final IOException e) {
      throw BaseException.wrapException(
          new CellBTreeSingleValueV3Exception(
              "Error during finding first key in sbtree [" + getName() + "]", this),
          e, storage.getName());
    }
  }

  /**
   * Probes the first key for a statistics build. Run the guard even if the tree is empty.
   */
  @Nullable public K firstKeyForHistogram(
      @Nonnull AtomicOperation atomicOperation, Runnable readGuard) {
    acquireSharedLock();
    try {
      readGuard.run();
      if (isUninitialised(atomicOperation, false)) {
        return null;
      }
      return doFirstKey(atomicOperation);
    } catch (final IOException e) {
      throw BaseException.wrapException(
          new CellBTreeSingleValueV3Exception(
              "Error during finding first key in sbtree [" + getName() + "]", this),
          e, storage.getName());
    } finally {
      releaseSharedLock();
    }
  }

  @Nullable private K doFirstKey(@Nonnull AtomicOperation atomicOperation) throws IOException {
    final var searchResult = firstItem(atomicOperation);
    if (searchResult.isEmpty()) {
      return null;
    }

    final var result = searchResult.get();

    try (final var cacheEntry =
        loadPageForRead(atomicOperation, fileId, result.getPageIndex())) {
      final var bucket =
          new CellBTreeSingleValueBucketV3<K>(cacheEntry);
      return bucket.getKey(
          result.getItemIndex(), keySerializer, serializerFactory);
    }
  }

  @Override
  @Nullable public K lastKey(@Nonnull AtomicOperation atomicOperation) {
    assert atomicOperation != null;
    try {
      if (isUninitialised(atomicOperation, false)) {
        return null;
      }
      return executeOptimisticStorageRead(
          atomicOperation,
          () -> doLastKey(atomicOperation),
          () -> doLastKey(atomicOperation));
    } catch (final IOException e) {
      throw BaseException.wrapException(
          new CellBTreeSingleValueV3Exception(
              "Error during finding last key in sbtree [" + getName() + "]", this),
          e, storage.getName());
    }
  }

  @Nullable private K doLastKey(@Nonnull AtomicOperation atomicOperation) throws IOException {
    final var searchResult = lastItem(atomicOperation);
    if (searchResult.isEmpty()) {
      return null;
    }

    final var result = searchResult.get();
    try (final var cacheEntry =
        loadPageForRead(atomicOperation, fileId, result.getPageIndex())) {
      final var bucket =
          new CellBTreeSingleValueBucketV3<K>(cacheEntry);
      return bucket.getKey(
          result.getItemIndex(), keySerializer, serializerFactory);
    }
  }

  @Override
  public Stream<K> keyStream(@Nonnull AtomicOperation atomicOperation) {
    try {
      return executeOptimisticStorageRead(
          atomicOperation,
          () -> doKeyStream(atomicOperation),
          () -> doKeyStream(atomicOperation));
    } catch (final IOException e) {
      throw BaseException.wrapException(
          new CellBTreeSingleValueV3Exception(
              "Error during key stream of sbtree with name " + getName(), this),
          e, storage.getName());
    }
  }

  private Stream<K> doKeyStream(@Nonnull AtomicOperation atomicOperation) {
    return StreamSupport.stream(
        new SpliteratorForward<>(this, null, null,
            false, false, atomicOperation),
        false)
        .map(RawPair::first);
  }

  @Override
  public Stream<RawPair<K, RID>> allEntries(@Nonnull AtomicOperation atomicOperation) {
    try {
      return executeOptimisticStorageRead(
          atomicOperation,
          () -> doAllEntries(atomicOperation),
          () -> doAllEntries(atomicOperation));
    } catch (final IOException e) {
      throw BaseException.wrapException(
          new CellBTreeSingleValueV3Exception(
              "Error during iteration of sbtree with name " + getName(), this),
          e, storage.getName());
    }
  }

  private Stream<RawPair<K, RID>> doAllEntries(@Nonnull AtomicOperation atomicOperation) {
    return StreamSupport.stream(
        new SpliteratorForward<>(this, null, null, false,
            false, atomicOperation),
        false);
  }

  @Override
  public Stream<RawPair<K, RID>> iterateEntriesBetween(
      final K keyFrom,
      final boolean fromInclusive,
      final K keyTo,
      final boolean toInclusive,
      final boolean ascSortOrder, @Nonnull AtomicOperation atomicOperation) {
    try {
      return executeOptimisticStorageRead(
          atomicOperation,
          () -> doIterateEntriesBetween(keyFrom, fromInclusive, keyTo, toInclusive,
              ascSortOrder, atomicOperation),
          () -> doIterateEntriesBetween(keyFrom, fromInclusive, keyTo, toInclusive,
              ascSortOrder, atomicOperation));
    } catch (final IOException e) {
      throw BaseException.wrapException(
          new CellBTreeSingleValueV3Exception(
              "Error during iteration of sbtree with name " + getName(), this),
          e, storage.getName());
    }
  }

  private Stream<RawPair<K, RID>> doIterateEntriesBetween(
      final K keyFrom, final boolean fromInclusive,
      final K keyTo, final boolean toInclusive,
      final boolean ascSortOrder, @Nonnull AtomicOperation atomicOperation) {
    if (ascSortOrder) {
      return StreamSupport.stream(
          iterateEntriesBetweenAscOrder(keyFrom, fromInclusive, keyTo, toInclusive,
              atomicOperation),
          false);
    } else {
      return StreamSupport.stream(
          iterateEntriesBetweenDescOrder(keyFrom, fromInclusive, keyTo, toInclusive,
              atomicOperation),
          false);
    }
  }

  /**
   * Acquires exclusive lock in the active atomic operation running on the current thread for this
   * SB-tree.
   */
  @Override
  public void acquireAtomicExclusiveLock(@Nonnull AtomicOperation atomicOperation) {
    atomicOperationsManager.acquireExclusiveLockTillOperationComplete(atomicOperation, this);
  }

  private void updateSize(final long diffSize, final AtomicOperation atomicOperation)
      throws IOException {
    try (final var entryPointCacheEntry =
        loadPageForWrite(atomicOperation, fileId, ENTRY_POINT_INDEX, true)) {
      final var entryPoint =
          new CellBTreeSingleValueEntryPointV3<K>(entryPointCacheEntry);
      entryPoint.setTreeSize(entryPoint.getTreeSize() + diffSize);
    }
  }

  private Spliterator<RawPair<K, RID>> iterateEntriesMinorDesc(K key, final boolean inclusive,
      AtomicOperation atomicOperation) {
    key = keySerializer.preprocess(serializerFactory, key, (Object[]) keyTypes);
    key = enhanceCompositeKeyMinorDesc(key, inclusive);

    return new SpliteratorBackward<>(this, null, key, false, inclusive, atomicOperation);
  }

  private Spliterator<RawPair<K, RID>> iterateEntriesMinorAsc(K key, final boolean inclusive,
      AtomicOperation atomicOperation) {
    key = keySerializer.preprocess(serializerFactory, key, (Object[]) keyTypes);
    key = enhanceCompositeKeyMinorAsc(key, inclusive);

    return new SpliteratorForward<>(this, null, key, false,
        inclusive, atomicOperation);
  }

  private K enhanceCompositeKeyMinorDesc(K key, final boolean inclusive) {
    final PartialSearchMode partialSearchMode;
    if (inclusive) {
      partialSearchMode = PartialSearchMode.HIGHEST_BOUNDARY;
    } else {
      partialSearchMode = PartialSearchMode.LOWEST_BOUNDARY;
    }

    key = enhanceCompositeKey(key, partialSearchMode);
    return key;
  }

  private K enhanceCompositeKeyMinorAsc(K key, final boolean inclusive) {
    final PartialSearchMode partialSearchMode;
    if (inclusive) {
      partialSearchMode = PartialSearchMode.HIGHEST_BOUNDARY;
    } else {
      partialSearchMode = PartialSearchMode.LOWEST_BOUNDARY;
    }

    key = enhanceCompositeKey(key, partialSearchMode);
    return key;
  }

  private Spliterator<RawPair<K, RID>> iterateEntriesMajorAsc(K key, final boolean inclusive,
      AtomicOperation atomicOperation) {
    key = keySerializer.preprocess(serializerFactory, key, (Object[]) keyTypes);
    key = enhanceCompositeKeyMajorAsc(key, inclusive);

    return new SpliteratorForward<>(this, key, null, inclusive, false,
        atomicOperation);
  }

  @Override
  public Stream<RawPair<K, RID>> iterateEntriesMajorLocked(
      K key, boolean inclusive, boolean ascSortOrder, AtomicOperation op) {
    if (!ascSortOrder) {
      return StreamSupport.stream(iterateEntriesMajorDesc(key, inclusive, op, true), false);
    }
    return iterateEntriesMajorAscLocked(key, inclusive, op, SPLITERATOR_CACHE_SIZE);
  }

  @Override
  public Stream<RawPair<K, RID>> iterateEntriesMajorLockedForHistogram(
      K key, boolean inclusive, AtomicOperation op) {
    return iterateEntriesMajorAscLocked(key, inclusive, op, HISTOGRAM_REFILL_ENTRY_LIMIT);
  }

  @Override
  public Stream<RawPair<K, RID>> scanForHistogram(AtomicOperation op, HistogramScan scan) {
    return StreamSupport.stream(new SpliteratorForward.Histogram<>(this, op, scan), false);
  }

  private Stream<RawPair<K, RID>> iterateEntriesMajorAscLocked(
      K key, boolean inclusive, AtomicOperation op, int refillEntryLimit) {
    key = keySerializer.preprocess(serializerFactory, key, (Object[]) keyTypes);
    return StreamSupport.stream(new SpliteratorForward<>(this,
        enhanceCompositeKeyMajorAsc(key, inclusive), null, inclusive, false, op, true,
        refillEntryLimit), false);
  }

  /**
   * Creates a forward cursor for a statistics build. The guard runs under the shared lock at
   * the first fetch and every refill, but not while the cursor returns buffered entries.
   */
  public Stream<RawPair<K, RID>> iterateEntriesMajorForHistogram(
      K key, boolean inclusive, @Nonnull AtomicOperation atomicOperation, Runnable readGuard) {
    key = keySerializer.preprocess(serializerFactory, key, (Object[]) keyTypes);
    key = enhanceCompositeKeyMajorAsc(key, inclusive);
    return StreamSupport.stream(
        new SpliteratorForward.Guarded<>(this, key, inclusive, atomicOperation, readGuard), false);
  }

  private Spliterator<RawPair<K, RID>> iterateEntriesMajorDesc(K key, final boolean inclusive,
      AtomicOperation atomicOperation) {
    return iterateEntriesMajorDesc(key, inclusive, atomicOperation, false);
  }

  private Spliterator<RawPair<K, RID>> iterateEntriesMajorDesc(K key, boolean inclusive,
      AtomicOperation atomicOperation, boolean lockedScan) {
    key = keySerializer.preprocess(serializerFactory, key, (Object[]) keyTypes);
    key = enhanceCompositeKeyMajorDesc(key, inclusive);

    return new SpliteratorBackward<>(this, key, null, inclusive, false,
        atomicOperation, lockedScan);
  }

  private K enhanceCompositeKeyMajorAsc(K key, final boolean inclusive) {
    final PartialSearchMode partialSearchMode;
    if (inclusive) {
      partialSearchMode = PartialSearchMode.LOWEST_BOUNDARY;
    } else {
      partialSearchMode = PartialSearchMode.HIGHEST_BOUNDARY;
    }

    key = enhanceCompositeKey(key, partialSearchMode);
    return key;
  }

  private K enhanceCompositeKeyMajorDesc(K key, final boolean inclusive) {
    final PartialSearchMode partialSearchMode;
    if (inclusive) {
      partialSearchMode = PartialSearchMode.LOWEST_BOUNDARY;
    } else {
      partialSearchMode = PartialSearchMode.HIGHEST_BOUNDARY;
    }

    key = enhanceCompositeKey(key, partialSearchMode);
    return key;
  }

  private Optional<BucketSearchResult> firstItem(final AtomicOperation atomicOperation)
      throws IOException {
    final var path = new LinkedList<PagePathItemUnit>();

    var bucketIndex = ROOT_INDEX;

    var cacheEntry = loadPageForRead(atomicOperation, fileId, bucketIndex);
    var itemIndex = 0;
    try {
      var bucket = new CellBTreeSingleValueBucketV3<K>(cacheEntry);

      while (true) {
        if (!bucket.isLeaf()) {
          if (bucket.isEmpty() || itemIndex > bucket.size()) {
            if (!path.isEmpty()) {
              final var pagePathItemUnit = path.removeLast();

              bucketIndex = pagePathItemUnit.getPageIndex();
              itemIndex = pagePathItemUnit.getItemIndex() + 1;
            } else {
              return Optional.empty();
            }
          } else {
            //noinspection ObjectAllocationInLoop
            path.add(new PagePathItemUnit(bucketIndex, itemIndex));

            if (itemIndex < bucket.size()) {
              bucketIndex = bucket.getLeft(itemIndex);
            } else {
              bucketIndex = bucket.getRight(itemIndex - 1);
            }

            itemIndex = 0;
          }
        } else {
          if (bucket.isEmpty()) {
            if (!path.isEmpty()) {
              final var pagePathItemUnit = path.removeLast();

              bucketIndex = pagePathItemUnit.getPageIndex();
              itemIndex = pagePathItemUnit.getItemIndex() + 1;
            } else {
              return Optional.empty();
            }
          } else {
            return Optional.of(new BucketSearchResult(0, bucketIndex));
          }
        }

        cacheEntry.close();

        cacheEntry = loadPageForRead(atomicOperation, fileId, bucketIndex);
        //noinspection ObjectAllocationInLoop
        bucket = new CellBTreeSingleValueBucketV3<>(cacheEntry);
      }
    } finally {
      cacheEntry.close();
    }
  }

  private Optional<BucketSearchResult> lastItem(final AtomicOperation atomicOperation)
      throws IOException {
    final var path = new LinkedList<PagePathItemUnit>();

    var bucketIndex = ROOT_INDEX;

    var cacheEntry = loadPageForRead(atomicOperation, fileId, bucketIndex);

    var bucket = new CellBTreeSingleValueBucketV3<K>(cacheEntry);

    var itemIndex = bucket.size() - 1;
    try {
      while (true) {
        if (!bucket.isLeaf()) {
          if (itemIndex < -1) {
            if (!path.isEmpty()) {
              final var pagePathItemUnit = path.removeLast();

              bucketIndex = pagePathItemUnit.getPageIndex();
              itemIndex = pagePathItemUnit.getItemIndex() - 1;
            } else {
              return Optional.empty();
            }
          } else {
            //noinspection ObjectAllocationInLoop
            path.add(new PagePathItemUnit(bucketIndex, itemIndex));

            if (itemIndex > -1) {
              bucketIndex = bucket.getRight(itemIndex);
            } else {
              bucketIndex = bucket.getLeft(0);
            }

            itemIndex = CellBTreeSingleValueBucketV3.MAX_PAGE_SIZE_BYTES + 1;
          }
        } else {
          if (bucket.isEmpty()) {
            if (!path.isEmpty()) {
              final var pagePathItemUnit = path.removeLast();

              bucketIndex = pagePathItemUnit.getPageIndex();
              itemIndex = pagePathItemUnit.getItemIndex() - 1;
            } else {
              return Optional.empty();
            }
          } else {
            return Optional.of(new BucketSearchResult(bucket.size() - 1, bucketIndex));
          }
        }

        cacheEntry.close();

        cacheEntry = loadPageForRead(atomicOperation, fileId, bucketIndex);

        //noinspection ObjectAllocationInLoop
        bucket = new CellBTreeSingleValueBucketV3<>(cacheEntry);
        if (itemIndex == CellBTreeSingleValueBucketV3.MAX_PAGE_SIZE_BYTES + 1) {
          itemIndex = bucket.size() - 1;
        }
      }
    } finally {
      cacheEntry.close();
    }
  }

  private Spliterator<RawPair<K, RID>> iterateEntriesBetweenAscOrder(
      K keyFrom, final boolean fromInclusive, K keyTo, final boolean toInclusive,
      AtomicOperation atomicOperation) {
    keyFrom = keySerializer.preprocess(serializerFactory, keyFrom, (Object[]) keyTypes);
    keyTo = keySerializer.preprocess(serializerFactory, keyTo, (Object[]) keyTypes);

    keyFrom = enhanceFromCompositeKeyBetweenAsc(keyFrom, fromInclusive);
    keyTo = enhanceToCompositeKeyBetweenAsc(keyTo, toInclusive);

    return new SpliteratorForward<>(this, keyFrom, keyTo, fromInclusive, toInclusive,
        atomicOperation);
  }

  private Spliterator<RawPair<K, RID>> iterateEntriesBetweenDescOrder(
      K keyFrom, final boolean fromInclusive, K keyTo, final boolean toInclusive,
      AtomicOperation atomicOperation) {
    keyFrom = keySerializer.preprocess(serializerFactory, keyFrom, (Object[]) keyTypes);
    keyTo = keySerializer.preprocess(serializerFactory, keyTo, (Object[]) keyTypes);

    keyFrom = enhanceFromCompositeKeyBetweenDesc(keyFrom, fromInclusive);
    keyTo = enhanceToCompositeKeyBetweenDesc(keyTo, toInclusive);

    return new SpliteratorBackward<>(this, keyFrom, keyTo, fromInclusive, toInclusive,
        atomicOperation);
  }

  private K enhanceToCompositeKeyBetweenAsc(K keyTo, final boolean toInclusive) {
    final PartialSearchMode partialSearchModeTo;
    if (toInclusive) {
      partialSearchModeTo = PartialSearchMode.HIGHEST_BOUNDARY;
    } else {
      partialSearchModeTo = PartialSearchMode.LOWEST_BOUNDARY;
    }

    keyTo = enhanceCompositeKey(keyTo, partialSearchModeTo);
    return keyTo;
  }

  private K enhanceFromCompositeKeyBetweenAsc(K keyFrom, final boolean fromInclusive) {
    final PartialSearchMode partialSearchModeFrom;
    if (fromInclusive) {
      partialSearchModeFrom = PartialSearchMode.LOWEST_BOUNDARY;
    } else {
      partialSearchModeFrom = PartialSearchMode.HIGHEST_BOUNDARY;
    }

    keyFrom = enhanceCompositeKey(keyFrom, partialSearchModeFrom);
    return keyFrom;
  }

  private K enhanceToCompositeKeyBetweenDesc(K keyTo, final boolean toInclusive) {
    final PartialSearchMode partialSearchModeTo;
    if (toInclusive) {
      partialSearchModeTo = PartialSearchMode.HIGHEST_BOUNDARY;
    } else {
      partialSearchModeTo = PartialSearchMode.LOWEST_BOUNDARY;
    }

    keyTo = enhanceCompositeKey(keyTo, partialSearchModeTo);
    return keyTo;
  }

  private K enhanceFromCompositeKeyBetweenDesc(K keyFrom, final boolean fromInclusive) {
    final PartialSearchMode partialSearchModeFrom;
    if (fromInclusive) {
      partialSearchModeFrom = PartialSearchMode.LOWEST_BOUNDARY;
    } else {
      partialSearchModeFrom = PartialSearchMode.HIGHEST_BOUNDARY;
    }

    keyFrom = enhanceCompositeKey(keyFrom, partialSearchModeFrom);
    return keyFrom;
  }

  private UpdateBucketSearchResult splitBucket(
      final CellBTreeSingleValueBucketV3<K> bucketToSplit,
      final CacheEntry entryToSplit,
      final LongList path,
      final IntList itemPointers,
      final int keyIndex,
      final AtomicOperation atomicOperation)
      throws IOException {
    final var splitLeaf = bucketToSplit.isLeaf();
    final var bucketSize = bucketToSplit.size();

    final var indexToSplit = bucketSize >>> 1;
    final var separationKey = bucketToSplit.getKey(indexToSplit, keySerializer, serializerFactory);
    final List<byte[]> rightEntries = new ArrayList<>(indexToSplit);

    final var startRightIndex = splitLeaf ? indexToSplit : indexToSplit + 1;
    if (startRightIndex == 0) {
      throw new CellBTreeSingleValueV3Exception("Left part of bucket is empty", this);
    }

    for (var i = startRightIndex; i < bucketSize; i++) {
      rightEntries.add(bucketToSplit.getRawEntry(i, keySerializer, serializerFactory));
    }

    if (rightEntries.isEmpty()) {
      throw new CellBTreeSingleValueV3Exception("Right part of bucket is empty", this);
    }

    if (entryToSplit.getPageIndex() != ROOT_INDEX) {
      return splitNonRootBucket(
          path,
          itemPointers,
          keyIndex,
          entryToSplit.getPageIndex(),
          bucketToSplit,
          splitLeaf,
          indexToSplit,
          separationKey,
          rightEntries,
          atomicOperation);
    } else {
      return splitRootBucket(
          keyIndex,
          entryToSplit,
          bucketToSplit,
          splitLeaf,
          indexToSplit,
          separationKey,
          rightEntries,
          atomicOperation);
    }
  }

  private UpdateBucketSearchResult splitNonRootBucket(
      final LongList path,
      final IntList itemPointers,
      final int keyIndex,
      final long pageIndex,
      final CellBTreeSingleValueBucketV3<K> bucketToSplit,
      final boolean splitLeaf,
      final int indexToSplit,
      final K separationKey,
      final List<byte[]> rightEntries,
      final AtomicOperation atomicOperation)
      throws IOException {

    final var rightBucketEntry = allocateNewPage(atomicOperation);
    try (rightBucketEntry) {
      final var newRightBucket =
          new CellBTreeSingleValueBucketV3<K>(rightBucketEntry);
      newRightBucket.init(splitLeaf);
      newRightBucket.addAll(rightEntries, keySerializer);

      bucketToSplit.shrink(indexToSplit, keySerializer, serializerFactory);

      if (splitLeaf) {
        final var rightSiblingPageIndex = bucketToSplit.getRightSibling();

        newRightBucket.setRightSibling(rightSiblingPageIndex);
        newRightBucket.setLeftSibling(pageIndex);

        bucketToSplit.setRightSibling(rightBucketEntry.getPageIndex());

        if (rightSiblingPageIndex >= 0) {
          try (final var rightSiblingBucketEntry =
              loadPageForWrite(atomicOperation, fileId, rightSiblingPageIndex, true)) {
            final var rightSiblingBucket =
                new CellBTreeSingleValueBucketV3<K>(rightSiblingBucketEntry);
            rightSiblingBucket.setLeftSibling(rightBucketEntry.getPageIndex());
          }
        }
      }
      var parentIndex = path.getLong(path.size() - 2);
      var parentCacheEntry = loadPageForWrite(atomicOperation, fileId, parentIndex, true);
      try {
        var parentBucket =
            new CellBTreeSingleValueBucketV3<K>(parentCacheEntry);
        var insertionIndex = itemPointers.getInt(itemPointers.size() - 2);
        var currentPath = path.subList(0, path.size() - 1);
        var currentIndex = itemPointers.subList(0, itemPointers.size() - 1);
        while (!parentBucket.addNonLeafEntry(
            insertionIndex,
            (int) pageIndex,
            rightBucketEntry.getPageIndex(),
            keySerializer.serializeNativeAsWhole(serializerFactory, separationKey,
                (Object[]) keyTypes))) {
          final var bucketSearchResult =
              splitBucket(
                  parentBucket,
                  parentCacheEntry,
                  currentPath,
                  currentIndex,
                  insertionIndex,
                  atomicOperation);

          parentIndex = bucketSearchResult.getLastPathItem();
          insertionIndex = bucketSearchResult.getItemIndex();
          currentPath = bucketSearchResult.getPath();
          currentIndex = bucketSearchResult.getInsertionIndexes();

          if (parentIndex != parentCacheEntry.getPageIndex()) {
            parentCacheEntry.close();

            parentCacheEntry = loadPageForWrite(atomicOperation, fileId, parentIndex, true);
          }

          //noinspection ObjectAllocationInLoop
          parentBucket = new CellBTreeSingleValueBucketV3<>(parentCacheEntry);
        }

      } finally {
        parentCacheEntry.close();
      }
    }

    final var resultPath = new LongArrayList(path.subList(0, path.size() - 1));
    final var resultItemPointers =
        new IntArrayList(itemPointers.subList(0, itemPointers.size() - 1));

    if (keyIndex <= indexToSplit) {
      resultPath.add(pageIndex);
      resultItemPointers.add(keyIndex);

      return new UpdateBucketSearchResult(resultItemPointers, resultPath, keyIndex);
    }

    final var parentIndex = resultItemPointers.size() - 1;
    resultItemPointers.set(parentIndex, resultItemPointers.getInt(parentIndex) + 1);
    resultPath.add(rightBucketEntry.getPageIndex());

    if (splitLeaf) {
      resultItemPointers.add(keyIndex - indexToSplit);
      return new UpdateBucketSearchResult(resultItemPointers, resultPath, keyIndex - indexToSplit);
    }

    resultItemPointers.add(keyIndex - indexToSplit - 1);
    return new UpdateBucketSearchResult(
        resultItemPointers, resultPath, keyIndex - indexToSplit - 1);
  }

  private CacheEntry allocateNewPage(AtomicOperation atomicOperation) throws IOException {
    final CacheEntry rightBucketEntry;
    try (final var entryPointCacheEntry =
        loadPageForWrite(atomicOperation, fileId, ENTRY_POINT_INDEX, true)) {
      final var entryPoint =
          new CellBTreeSingleValueEntryPointV3<K>(entryPointCacheEntry);
      final var freeListHead = entryPoint.getFreeListHead();
      if (freeListHead > -1) {
        rightBucketEntry = loadPageForWrite(atomicOperation, fileId, freeListHead, false);

        if (rightBucketEntry == null) {
          throw new CellBTreeSingleValueV3Exception(
              "Page that supposed to be in free list of BTree was not found. Page index : "
                  + freeListHead + ", file id : " + fileId,
              this);
        }

        final CellBTreeSingleValueBucketV3<?> bucket =
            new CellBTreeSingleValueBucketV3<>(rightBucketEntry);
        entryPoint.setFreeListHead(bucket.getNextFreeListPage());
      } else {
        // allocatePageForWrite registers a fresh overlay for any new pageIndex at
        // or above the in-progress allocation floor (the entry-point write lock
        // plus the monotonic pagesSize bookkeeping keep entryPoint.pagesSize + 1
        // above the floor here), so the per-component pre-probe that previously
        // discriminated between "reuse the next pre-allocated pageIndex when
        // filledUpTo is ahead of pagesSize" and "extend the file via addPage" is
        // no longer required. The new pageIndex is dictated by the logical size
        // bookkeeping carried on the entry point. A partial-replay orphan
        // (physical extent ahead of logical pagesSize after a crash) would
        // surface as a hard IllegalStateException from the AO allocator-only
        // guard rather than silent reuse; end-to-end recovery coverage lives in
        // the integration regression test.
        final var newPageIndex = entryPoint.getPagesSize() + 1;
        rightBucketEntry =
            allocatePageForWrite(atomicOperation, fileId, newPageIndex);
        entryPoint.setPagesSize(newPageIndex);
      }
    }

    return rightBucketEntry;
  }

  private UpdateBucketSearchResult splitRootBucket(
      final int keyIndex,
      final CacheEntry bucketEntry,
      CellBTreeSingleValueBucketV3<K> bucketToSplit,
      final boolean splitLeaf,
      final int indexToSplit,
      final K separationKey,
      final List<byte[]> rightEntries,
      final AtomicOperation atomicOperation)
      throws IOException {
    final List<byte[]> leftEntries = new ArrayList<>(indexToSplit);

    for (var i = 0; i < indexToSplit; i++) {
      leftEntries.add(bucketToSplit.getRawEntry(i, keySerializer, serializerFactory));
    }

    final CacheEntry leftBucketEntry;
    final CacheEntry rightBucketEntry;

    leftBucketEntry = allocateNewPage(atomicOperation);
    rightBucketEntry = allocateNewPage(atomicOperation);

    try {
      final var newLeftBucket =
          new CellBTreeSingleValueBucketV3<K>(leftBucketEntry);
      newLeftBucket.init(splitLeaf);
      newLeftBucket.addAll(leftEntries, keySerializer);

      if (splitLeaf) {
        newLeftBucket.setRightSibling(rightBucketEntry.getPageIndex());
      }

    } finally {
      leftBucketEntry.close();
    }

    try {
      final var newRightBucket =
          new CellBTreeSingleValueBucketV3<K>(rightBucketEntry);
      newRightBucket.init(splitLeaf);
      newRightBucket.addAll(rightEntries, keySerializer);

      if (splitLeaf) {
        newRightBucket.setLeftSibling(leftBucketEntry.getPageIndex());
      }
    } finally {
      rightBucketEntry.close();
    }

    bucketToSplit = new CellBTreeSingleValueBucketV3<>(bucketEntry);
    bucketToSplit.shrink(0, keySerializer, serializerFactory);
    if (splitLeaf) {
      bucketToSplit.switchBucketType();
    }
    bucketToSplit.addNonLeafEntry(
        0,
        leftBucketEntry.getPageIndex(),
        rightBucketEntry.getPageIndex(),
        keySerializer.serializeNativeAsWhole(serializerFactory, separationKey,
            (Object[]) keyTypes));

    final var resultPath = new LongArrayList(8);
    resultPath.add(ROOT_INDEX);

    final var itemPointers = new IntArrayList(8);

    if (keyIndex <= indexToSplit) {
      itemPointers.add(-1);
      itemPointers.add(keyIndex);

      resultPath.add(leftBucketEntry.getPageIndex());
      return new UpdateBucketSearchResult(itemPointers, resultPath, keyIndex);
    }

    resultPath.add(rightBucketEntry.getPageIndex());
    itemPointers.add(0);

    if (splitLeaf) {
      itemPointers.add(keyIndex - indexToSplit);
      return new UpdateBucketSearchResult(itemPointers, resultPath, keyIndex - indexToSplit);
    }

    itemPointers.add(keyIndex - indexToSplit - 1);
    return new UpdateBucketSearchResult(itemPointers, resultPath, keyIndex - indexToSplit - 1);
  }

  private Optional<RemoveSearchResult> findBucketForRemove(
      final K key, final AtomicOperation atomicOperation) throws IOException {

    final var serializedKey =
        keySerializer.serializeNativeAsWhole(serializerFactory, key, (Object[]) keyTypes);
    if (isUninitialised(atomicOperation, false)) {
      return Optional.empty();
    }

    final var path = new ArrayList<RemovalPathItem>(8);

    var pageIndex = ROOT_INDEX;

    var depth = 0;
    while (true) {
      depth++;
      if (depth > MAX_PATH_LENGTH) {
        throw new CellBTreeSingleValueV3Exception(
            "We reached max level of depth of BTree but still found nothing, seems like tree is in"
                + " corrupted state. You should rebuild index related to given query."
                + " Key = "
                + key,
            this);
      }

      try (final var bucketEntry = loadPageForRead(atomicOperation, fileId, pageIndex)) {
        @SuppressWarnings("ObjectAllocationInLoop")
        final var bucket =
            new CellBTreeSingleValueBucketV3<K>(bucketEntry);

        final var index = bucket.find(serializedKey, keySerializer, serializerFactory);

        if (bucket.isLeaf()) {
          if (index < 0) {
            return Optional.empty();
          }

          return Optional.of(new RemoveSearchResult(pageIndex, index, path));
        }

        if (index >= 0) {
          path.add(new RemovalPathItem(pageIndex, index, false));

          pageIndex = bucket.getRight(index);
        } else {
          final var insertionIndex = -index - 1;
          if (insertionIndex >= bucket.size()) {
            path.add(new RemovalPathItem(pageIndex, insertionIndex - 1, false));

            pageIndex = bucket.getRight(insertionIndex - 1);
          } else {
            path.add(new RemovalPathItem(pageIndex, insertionIndex, true));

            pageIndex = bucket.getLeft(insertionIndex);
          }
        }
      }
    }
  }

  private BucketSearchResult findBucket(final K key, final AtomicOperation atomicOperation)
      throws IOException {
    var pageIndex = ROOT_INDEX;

    var depth = 0;
    while (true) {
      depth++;
      if (depth > MAX_PATH_LENGTH) {
        throw new CellBTreeSingleValueV3Exception(
            "We reached max level of depth of SBTree but still found nothing, seems like tree is in"
                + " corrupted state. You should rebuild index related to given query. Key = "
                + key,
            this);
      }

      try (final var bucketEntry = loadPageForRead(atomicOperation, fileId, pageIndex)) {
        @SuppressWarnings("ObjectAllocationInLoop")
        final var keyBucket =
            new CellBTreeSingleValueBucketV3<K>(bucketEntry);
        final var index = keyBucket.find(key, keySerializer, serializerFactory);

        if (keyBucket.isLeaf()) {
          return new BucketSearchResult(index, pageIndex);
        }

        if (index >= 0) {
          pageIndex = keyBucket.getRight(index);
        } else {
          final var insertionIndex = -index - 1;
          if (insertionIndex >= keyBucket.size()) {
            pageIndex = keyBucket.getRight(insertionIndex - 1);
          } else {
            pageIndex = keyBucket.getLeft(insertionIndex);
          }
        }
      }
    }
  }

  /**
   * Like {@link #findBucket(Object, AtomicOperation)} but uses a pre-serialized key for
   * zero-allocation in-buffer comparison during the B-tree traversal.
   */
  private BucketSearchResult findBucketSerialized(
      final K key, final byte[] serializedKey,
      final AtomicOperation atomicOperation) throws IOException {
    var pageIndex = ROOT_INDEX;

    var depth = 0;
    while (true) {
      depth++;
      if (depth > MAX_PATH_LENGTH) {
        throw new CellBTreeSingleValueV3Exception(
            "We reached max level of depth of SBTree but still found nothing, seems like tree is in"
                + " corrupted state. You should rebuild index related to given query. Key = "
                + key,
            this);
      }

      try (final var bucketEntry = loadPageForRead(atomicOperation, fileId, pageIndex)) {
        @SuppressWarnings("ObjectAllocationInLoop")
        final var keyBucket =
            new CellBTreeSingleValueBucketV3<K>(bucketEntry);
        final var index = keyBucket.find(serializedKey, keySerializer, serializerFactory);

        if (keyBucket.isLeaf()) {
          return new BucketSearchResult(index, pageIndex);
        }

        if (index >= 0) {
          pageIndex = keyBucket.getRight(index);
        } else {
          final var insertionIndex = -index - 1;
          if (insertionIndex >= keyBucket.size()) {
            pageIndex = keyBucket.getRight(insertionIndex - 1);
          } else {
            pageIndex = keyBucket.getLeft(insertionIndex);
          }
        }
      }
    }
  }

  private UpdateBucketSearchResult findBucketForUpdate(
      final K key, final byte[] serializedKey,
      final AtomicOperation atomicOperation) throws IOException {
    var pageIndex = ROOT_INDEX;

    final var path = new LongArrayList(8);
    final var itemIndexes = new IntArrayList(8);

    while (true) {
      if (path.size() > MAX_PATH_LENGTH) {
        throw new CellBTreeSingleValueV3Exception(
            "We reached max level of depth of SBTree but still found nothing, seems like tree is in"
                + " corrupted state. You should rebuild index related to given query. Key = "
                + key,
            this);
      }

      path.add(pageIndex);
      try (final var bucketEntry = loadPageForRead(atomicOperation, fileId, pageIndex)) {
        @SuppressWarnings("ObjectAllocationInLoop")
        final var keyBucket =
            new CellBTreeSingleValueBucketV3<K>(bucketEntry);
        final var index = keyBucket.find(serializedKey, keySerializer, serializerFactory);

        if (keyBucket.isLeaf()) {
          itemIndexes.add(index);
          return new UpdateBucketSearchResult(itemIndexes, path, index);
        }

        if (index >= 0) {
          pageIndex = keyBucket.getRight(index);
          itemIndexes.add(index + 1);
        } else {
          final var insertionIndex = -index - 1;

          if (insertionIndex >= keyBucket.size()) {
            pageIndex = keyBucket.getRight(insertionIndex - 1);
          } else {
            pageIndex = keyBucket.getLeft(insertionIndex);
          }

          itemIndexes.add(insertionIndex);
        }
      }
    }
  }

  private K enhanceCompositeKey(final K key, final PartialSearchMode partialSearchMode) {
    if (!(key instanceof CompositeKey compositeKey)) {
      return key;
    }

    if (!(keySize == 1
        || compositeKey.getKeys().size() == keySize
        || partialSearchMode.equals(PartialSearchMode.NONE))) {
      final var fullKey = new CompositeKey(compositeKey);
      final var itemsToAdd = keySize - fullKey.getKeys().size();

      final Comparable<?> keyItem;
      if (partialSearchMode.equals(PartialSearchMode.HIGHEST_BOUNDARY)) {
        keyItem = ALWAYS_GREATER_KEY;
      } else {
        keyItem = ALWAYS_LESS_KEY;
      }

      for (var i = 0; i < itemsToAdd; i++) {
        fullKey.addKey(keyItem);
      }

      //noinspection unchecked
      return (K) fullKey;
    }

    return key;
  }

  /**
   * Indicates search behavior in case of {@link CompositeKey} keys that have less amount of
   * internal keys are used, whether lowest or highest partially matched key should be used.
   */
  private enum PartialSearchMode {
    /**
     * Any partially matched key will be used as search result.
     */
    NONE,
    /**
     * The biggest partially matched key will be used as search result.
     */
    HIGHEST_BOUNDARY,

    /**
     * The smallest partially matched key will be used as search result.
     */
    LOWEST_BOUNDARY
  }

  void fetchBackwardNextCachePortion(SpliteratorBackward<K> iter,
      AtomicOperation atomicOperation, boolean lockedScan) {
    var outcome = tryCachePortion(iter, atomicOperation, lockedScan);
    RefillOutcomeCounters.record(outcome);
    if (outcome == Outcome.SUCCESS) {
      return;
    }
    iter.getDataCache().clear();
    iter.setCacheIterator(Collections.emptyIterator());

    try {
      fetchBackwardCachePortionInner(iter, atomicOperation);
    } catch (final IOException e) {
      throw BaseException.wrapException(
          new CellBTreeSingleValueV3Exception("Error during entity iteration", this), e,
          storage.getName());
    }
  }

  private void fetchBackwardCachePortionInner(SpliteratorBackward<K> iter,
      AtomicOperation atomicOperation) throws IOException {
    acquireSharedLock();
    try {
      doFetchBackwardCachePortion(iter, atomicOperation);
    } finally {
      releaseSharedLock();
    }
  }

  private void doFetchBackwardCachePortion(SpliteratorBackward<K> iter,
      AtomicOperation atomicOperation) throws IOException {
    if (isUninitialised(atomicOperation, false)) {
      return;
    }
    var continuation = iter.getContinuation();
    if (continuation != null && readKeysFromBucketsBackward(atomicOperation, iter,
        continuation.pageIndex(), continuation.itemIndex(), continuation.key())) {
      return;
    }
    if (continuation == null && iter.getToKey() == null) {
      var start = lastItem(atomicOperation);
      if (start.isPresent()) {
        var position = start.get();
        readKeysFromBucketsBackward(atomicOperation, iter, (int) position.getPageIndex(),
            position.getItemIndex(), null);
      }
      return;
    }

    var key = continuation == null ? iter.getToKey()
        : keySerializer.deserializeNativeObject(serializerFactory, continuation.key(), 0);
    var position = findBucket(key, atomicOperation);
    int slot = backwardStartSlot(position.getItemIndex(),
        continuation == null && iter.isToKeyInclusive());
    readKeysFromBucketsBackward(atomicOperation, iter, (int) position.getPageIndex(), slot, null);
  }

  void fetchNextForwardCachePortion(SpliteratorForward<K> iter,
      AtomicOperation atomicOperation, boolean lockedScan) {
    var outcome = tryCachePortion(iter, atomicOperation, lockedScan);
    RefillOutcomeCounters.record(outcome);
    if (outcome == Outcome.SUCCESS) {
      return;
    }
    prepareForwardCacheFetch(iter);
    try {
      fetchForwardCachePortionInner(iter, atomicOperation);
    } catch (final IOException e) {
      throw forwardFetchError(e);
    }
  }

  private Outcome tryCachePortion(RefillCursor<K> iter, AtomicOperation op,
      boolean lockedScan) {
    if (lockedScan || lockedRefills) {
      return Outcome.LOCKED_SCAN_POLICY;
    }
    if (!op.isActive()) {
      return Outcome.LOCKED_NO_ACTIVE_OPERATION;
    }
    if (!readCache.supportsOptimisticReads()) {
      return Outcome.LOCKED_UNSUPPORTED_CACHE;
    }
    var scope = op.getOptimisticReadScope();
    if (scope.isAttemptActive()) {
      return Outcome.LOCKED_NESTED_ATTEMPT;
    }
    long id = fileId;
    if (id == 0 || op.hasFileLifecycleChange(id)) {
      return Outcome.LOCKED_FILE_NOT_READY;
    }
    if (isExclusiveOwner()) {
      return Outcome.LOCKED_EXCLUSIVE_TREE_LOCK;
    }

    var binding = fileStates;
    BTreeFileStates.File file = null;
    Snapshot before = null;
    if (formatPolicy == FormatPolicy.LAZY_PAGES) {
      if (binding == null) {
        return Outcome.LOCKED_FILE_NOT_READY;
      }
      file = binding.data();
      before = file.snapshot();
      if (file.id() != id || file.state(before) != State.INITIALISED) {
        return Outcome.LOCKED_FILE_NOT_READY;
      }
    }

    scope.beginAttempt(getApplyPhaseEpoch());
    CursorContinuation next;
    try {
      next = iter.scanOptimistic(this, op, scope, id);
      scope.validateOrThrow();
      // Binding checks do not cover the apply-to-publication interval in YTDB-1915.
      if (file != null && (binding != fileStates || before != file.snapshot())) {
        return Outcome.FALLBACK_VALIDATION;
      }
      recordOptimisticAccesses(scope);
    } catch (RefillRejected rejected) {
      return rejected.outcome;
    } catch (RuntimeException | AssertionError rejected) {
      // Replay on the locked path to report errors from the actual operation view.
      return Outcome.FALLBACK_VALIDATION;
    } finally {
      scope.endAttempt();
    }

    iter.publishStagedBatch(next);
    return Outcome.SUCCESS;
  }

  private static final class RefillRejected extends RuntimeException {

    private static final RefillRejected LOCAL_CHANGES =
        new RefillRejected(Outcome.FALLBACK_LOCAL_CHANGES);
    private static final RefillRejected READ_LIMIT =
        new RefillRejected(Outcome.FALLBACK_PAGE_READ_LIMIT);

    private final Outcome outcome;

    private RefillRejected(Outcome outcome) {
      super(null, null, false, false);
      this.outcome = outcome;
    }
  }

  CursorContinuation scanForwardOptimistic(SpliteratorForward<K> iter, AtomicOperation op,
      OptimisticReadScope scope, long id) {
    var page = iter.stagingPage();
    var batch = iter.stageBatch();
    var previous = iter.getContinuation();
    var next = previous;
    long pageIndex = previous == null ? ROOT_INDEX : previous.pageIndex();
    boolean checkingHint = previous != null;
    boolean seeking = true;
    K seekKey = iter.getFromKey();
    int depth = 0;
    for (;;) {
      // Only keyed root descent counts toward the same depth limit as findBucket.
      if (!checkingHint && seeking && seekKey != null && ++depth > MAX_PATH_LENGTH) {
        throw OptimisticReadFailedException.INSTANCE;
      }
      var source = readRefillPage(op, scope, id, pageIndex);
      page.readHeader(source, scope, true);

      int slot = 0;
      if (checkingHint) {
        checkingHint = false;
        if (!matchesRefillHint(page, source, scope, previous, -1)) {
          seekKey = keySerializer.deserializeNativeObject(serializerFactory, previous.key(), 0);
          pageIndex = ROOT_INDEX;
          continue;
        }
        slot = previous.itemIndex();
        seeking = false;
      } else if (seeking) {
        int found = seekKey == null ? -1 : findRefillSlot(page, source, scope, seekKey);
        int insertion = forwardStartSlot(found, true);
        if (!page.leaf) {
          boolean right = found >= 0 || insertion == page.size;
          pageIndex = page.child(source, scope, Math.min(insertion, page.size - 1), right);
          continue;
        }
        slot = forwardStartSlot(found, previous == null && iter.isFromKeyInclusive());
        seeking = false;
      } else if (!page.leaf) {
        throw OptimisticReadFailedException.INSTANCE;
      }

      int firstSlot = slot;
      boolean reachedBound = false;
      for (; slot < page.size && batch.size() < SPLITERATOR_CACHE_SIZE; slot++) {
        page.readKey(source, scope, slot, keySerializer, serializerFactory);
        var key = page.key(keySerializer, serializerFactory);
        if (pastForwardBound(iter, key)) {
          reachedBound = true;
          break;
        }
        batch.add(new RawPair<>(key, page.value()));
      }
      if (slot != firstSlot) {
        // The bound probe overwrites the scratch holding the last accepted key.
        if (reachedBound) {
          page.readKey(source, scope, slot - 1, keySerializer, serializerFactory);
        }
        next = new CursorContinuation((int) pageIndex, slot, page.anchor());
      }
      if (reachedBound || batch.size() >= SPLITERATOR_CACHE_SIZE) {
        return next;
      }
      pageIndex = page.sibling();
      if (pageIndex == -1) {
        return next;
      }
    }
  }

  CursorContinuation scanBackwardOptimistic(SpliteratorBackward<K> iter, AtomicOperation op,
      OptimisticReadScope scope, long id) {
    var page = iter.stagingPage();
    var batch = iter.stageBatch();
    var previous = iter.getContinuation();
    var next = previous;
    long pageIndex = previous == null ? ROOT_INDEX : previous.pageIndex();
    boolean checkingHint = previous != null;
    boolean seeking = true;
    K seekKey = iter.getToKey();
    int depth = 0;
    for (;;) {
      if (!checkingHint && seeking && seekKey != null && ++depth > MAX_PATH_LENGTH) {
        throw OptimisticReadFailedException.INSTANCE;
      }
      var source = readRefillPage(op, scope, id, pageIndex);
      page.readHeader(source, scope, false);
      int slot = page.size - 1;
      if (checkingHint) {
        checkingHint = false;
        if (!matchesRefillHint(page, source, scope, previous, 1)) {
          seekKey = keySerializer.deserializeNativeObject(serializerFactory, previous.key(), 0);
          pageIndex = ROOT_INDEX;
          continue;
        }
        slot = previous.itemIndex();
        seeking = false;
      } else if (seeking) {
        if (!page.leaf) {
          if (seekKey == null) {
            pageIndex = page.child(source, scope, page.size - 1, true);
          } else {
            int found = findRefillSlot(page, source, scope, seekKey);
            int insertion = found < 0 ? -found - 1 : found;
            boolean right = found >= 0 || insertion == page.size;
            pageIndex = page.child(source, scope, Math.min(insertion, page.size - 1), right);
          }
          continue;
        }
        if (seekKey != null) {
          int found = findRefillSlot(page, source, scope, seekKey);
          slot = backwardStartSlot(found, previous == null && iter.isToKeyInclusive());
        }
        seeking = false;
      } else if (!page.leaf) {
        throw OptimisticReadFailedException.INSTANCE;
      }

      int firstSlot = slot;
      boolean reachedBound = false;
      for (; slot >= 0 && batch.size() < SPLITERATOR_CACHE_SIZE; slot--) {
        page.readKey(source, scope, slot, keySerializer, serializerFactory);
        var key = page.key(keySerializer, serializerFactory);
        if (pastBackwardBound(iter, key)) {
          reachedBound = true;
          break;
        }
        batch.add(new RawPair<>(key, page.value()));
      }
      if (slot != firstSlot) {
        if (reachedBound) {
          // The bound probe overwrote the scratch holding the last accepted key.
          page.readKey(source, scope, slot + 1, keySerializer, serializerFactory);
        }
        next = new CursorContinuation((int) pageIndex, slot, page.anchor());
      }
      if (reachedBound || batch.size() >= SPLITERATOR_CACHE_SIZE) {
        return next;
      }
      // Keep the right page in the read set. A split on the left can change this link.
      // Follow the link even when the rightmost leaf is empty.
      pageIndex = page.sibling();
      if (pageIndex == -1) {
        return next;
      }
    }
  }

  private ByteBuffer readRefillPage(AtomicOperation op, OptimisticReadScope scope,
      long id, long pageIndex) {
    if (scope.count() == REFILL_PAGE_LIMIT) {
      throw RefillRejected.READ_LIMIT;
    }
    if (pageIndex < ROOT_INDEX || pageIndex > Integer.MAX_VALUE) {
      throw OptimisticReadFailedException.INSTANCE;
    }
    if (op.hasChangesForPage(id, pageIndex)) {
      throw RefillRejected.LOCAL_CHANGES;
    }
    return recordOptimisticPage(scope, id, pageIndex);
  }

  private boolean matchesRefillHint(CellBTreeSingleValueBucketV3.CursorPage page,
      ByteBuffer source, OptimisticReadScope scope, CursorContinuation previous, int anchorOffset) {
    int anchorSlot = previous.itemIndex() + anchorOffset;
    if (!page.leaf || anchorSlot < 0 || anchorSlot >= page.size) {
      return false;
    }
    page.readKey(source, scope, anchorSlot, keySerializer, serializerFactory);
    return page.matches(previous.key());
  }

  private int findRefillSlot(CellBTreeSingleValueBucketV3.CursorPage page,
      ByteBuffer source, OptimisticReadScope scope, K seekKey) {
    int low = 0;
    int high = page.size - 1;
    while (low <= high) {
      int mid = (low + high) >>> 1;
      page.readKey(source, scope, mid, keySerializer, serializerFactory);
      var key = page.key(keySerializer, serializerFactory);
      int cmp = comparator.compare(key, seekKey);
      if (cmp < 0) {
        low = mid + 1;
      } else if (cmp > 0) {
        high = mid - 1;
      } else {
        return mid;
      }
    }
    return -low - 1;
  }

  private static int forwardStartSlot(int found, boolean inclusive) {
    return found < 0 ? -found - 1 : inclusive ? found : found + 1;
  }

  private static int backwardStartSlot(int found, boolean inclusive) {
    return found < 0 ? -found - 2 : inclusive ? found : found - 1;
  }

  private boolean pastBackwardBound(SpliteratorBackward<K> iter, K key) {
    if (iter.getFromKey() == null) {
      return false;
    }
    int cmp = comparator.compare(key, iter.getFromKey());
    return iter.isFromKeyInclusive() ? cmp < 0 : cmp <= 0;
  }

  private boolean pastForwardBound(SpliteratorForward<K> iter, K key) {
    if (iter.getToKey() == null) {
      return false;
    }
    int cmp = comparator.compare(key, iter.getToKey());
    return iter.isToKeyInclusive() ? cmp > 0 : cmp >= 0;
  }

  void fetchNextForwardCachePortionForHistogram(SpliteratorForward<K> iter,
      AtomicOperation atomicOperation, Runnable readGuard) {
    RefillOutcomeCounters.record(Outcome.LOCKED_SCAN_POLICY);
    acquireSharedLock();
    try {
      readGuard.run();
      prepareForwardCacheFetch(iter);
      doFetchForwardCachePortion(iter, atomicOperation, null);
    } catch (final IOException e) {
      throw forwardFetchError(e);
    } finally {
      releaseSharedLock();
    }
  }

  void fetchNextForwardCachePortionForRebuild(SpliteratorForward<K> iter,
      AtomicOperation op, HistogramScan scan) {
    RefillOutcomeCounters.record(Outcome.LOCKED_SCAN_POLICY);
    prepareForwardCacheFetch(iter);
    try {
      acquireSharedLock(scan::checkReadAllowed);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw BaseException.wrapException(new ThreadInterruptedException(
          "Interrupted while waiting for a histogram refill"), e, storage.getName());
    }
    try {
      scan.checkReadAllowed();
      doFetchForwardCachePortion(iter, op, scan.resumeIdentity());
      var rows = iter.getDataCache();
      // An unbounded refill ends early only if it reaches the end of the tree.
      if (rows.size() < iter.getRefillEntryLimit()) {
        scan.finish();
        iter.exhausted = true;
      } else {
        scan.advance((CompositeKey) rows.getLast().first());
      }
    } catch (IOException e) {
      throw forwardFetchError(e);
    } finally {
      releaseSharedLock();
    }
  }

  private void prepareForwardCacheFetch(SpliteratorForward<K> iter) {
    iter.getDataCache().clear();
    iter.setCacheIterator(Collections.emptyIterator());
  }

  private RuntimeException forwardFetchError(IOException e) {
    return BaseException.wrapException(
        new CellBTreeSingleValueV3Exception(
            "Error during entity iteration", BTree.this),
        e, storage.getName());
  }

  private void fetchForwardCachePortionInner(SpliteratorForward<K> iter,
      AtomicOperation atomicOperation) throws IOException {
    acquireSharedLock();
    try {
      doFetchForwardCachePortion(iter, atomicOperation, null);
    } finally {
      releaseSharedLock();
    }
  }

  private void doFetchForwardCachePortion(SpliteratorForward<K> iter,
      AtomicOperation atomicOperation, @Nullable CompositeKey lastIdentity) throws IOException {
    if (isUninitialised(atomicOperation, false)) {
      return;
    }
    var continuation = iter.getContinuation();
    // A matching anchor is still the only physical row for its identity in a versioned
    // index. Its next slot is therefore past the whole identity, not just past this version.
    if (continuation != null && readKeysFromBucketsForward(atomicOperation, iter,
        continuation.pageIndex(), continuation.itemIndex(), continuation.key())) {
      return;
    }
    if (continuation == null && iter.getFromKey() == null) {
      var start = firstItem(atomicOperation);
      if (start.isPresent()) {
        var position = start.get();
        readKeysFromBucketsForward(atomicOperation, iter, (int) position.getPageIndex(),
            position.getItemIndex(), null);
      }
      return;
    }

    final K key;
    if (lastIdentity != null) {
      // Seek exclusively past every possible version of this full identity.
      @SuppressWarnings("unchecked")
      K upperCut = (K) new CompositeKey(lastIdentity, Long.MAX_VALUE);
      key = upperCut;
    } else {
      key = continuation == null ? iter.getFromKey()
          : keySerializer.deserializeNativeObject(serializerFactory, continuation.key(), 0);
    }
    var position = findBucket(key, atomicOperation);
    int itemIndex = forwardStartSlot(position.getItemIndex(),
        continuation == null && iter.isFromKeyInclusive());
    readKeysFromBucketsForward(atomicOperation, iter, (int) position.getPageIndex(), itemIndex,
        null);
  }

  abstract static class RefillCursor<K> {

    @Nullable CursorContinuation continuation;
    List<RawPair<K, RID>> dataCache = new ArrayList<>();
    private List<RawPair<K, RID>> stagedBatch;
    private CellBTreeSingleValueBucketV3.CursorPage stagingPage;

    abstract CursorContinuation scanOptimistic(BTree<K> tree, AtomicOperation op,
        OptimisticReadScope scope, long id);

    List<RawPair<K, RID>> stageBatch() {
      if (stagedBatch == null) {
        stagedBatch = new ArrayList<>();
      } else {
        stagedBatch.clear();
      }
      return stagedBatch;
    }

    CellBTreeSingleValueBucketV3.CursorPage stagingPage() {
      if (stagingPage == null) {
        stagingPage = new CellBTreeSingleValueBucketV3.CursorPage();
      }
      return stagingPage;
    }

    void publishStagedBatch(CursorContinuation next) {
      var previous = dataCache;
      dataCache = stagedBatch;
      stagedBatch = previous;
      continuation = next;
    }
  }

  // The position and the private snapshot are published together after a successful refill.
  record CursorContinuation(int pageIndex, int itemIndex, byte[] key) {
  }

  // Only a leaf with the stored anchor directly adjacent to the saved slot proves continuation.
  // Different encodings of comparator-equal keys can only cause a root search.
  private boolean matchesContinuation(CellBTreeSingleValueBucketV3<K> bucket, int anchorIndex,
      byte[] lastKey) {
    return bucket.isLeaf() && anchorIndex >= 0 && anchorIndex < bucket.size()
        && Arrays.equals(bucket.getRawKey(anchorIndex, keySerializer, serializerFactory), lastKey);
  }

  private boolean readKeysFromBucketsForward(AtomicOperation atomicOperation,
      SpliteratorForward<K> iter, int pageIndex, int itemIndex, @Nullable byte[] lastKey)
      throws IOException {
    CursorContinuation next = null;
    var cache = iter.getDataCache();
    int refillEntryLimit = iter.getRefillEntryLimit();
    do {
      try (var cacheEntry = loadPageForRead(atomicOperation, fileId, pageIndex)) {
        var bucket = new CellBTreeSingleValueBucketV3<K>(cacheEntry);
        if (lastKey != null && !matchesContinuation(bucket, itemIndex - 1, lastKey)) {
          return false;
        }
        lastKey = null;
        int bucketSize = bucket.size();
        int startIndex = itemIndex;
        boolean reachedBound = false;
        for (; itemIndex < bucketSize && cache.size() < refillEntryLimit; itemIndex++) {
          @SuppressWarnings("ObjectAllocationInLoop")
          var entry = bucket.getEntry(itemIndex, keySerializer, serializerFactory);
          if (pastForwardBound(iter, entry.key)) {
            reachedBound = true;
            break;
          }

          //noinspection ObjectAllocationInLoop
          cache.add(new RawPair<>(entry.key, entry.value));
        }
        // Keep the hint on the leaf that supplied the last key, even across empty siblings.
        if (itemIndex != startIndex) {
          //noinspection ObjectAllocationInLoop
          next = new CursorContinuation(pageIndex, itemIndex,
              bucket.getRawKey(itemIndex - 1, keySerializer, serializerFactory));
        }
        if (reachedBound || cache.size() >= refillEntryLimit) {
          break;
        }
        pageIndex = (int) bucket.getRightSibling();
      }
      itemIndex = 0;
    } while (pageIndex >= 0);
    if (next != null) {
      iter.setContinuation(next);
    }
    return true;
  }

  private boolean readKeysFromBucketsBackward(AtomicOperation atomicOperation,
      SpliteratorBackward<K> iter, int pageIndex, int itemIndex, @Nullable byte[] lastKey)
      throws IOException {
    CursorContinuation next = null;
    boolean enteringSibling = false;
    var cache = iter.getDataCache();
    do {
      try (var cacheEntry = loadPageForRead(atomicOperation, fileId, pageIndex)) {
        var bucket = new CellBTreeSingleValueBucketV3<K>(cacheEntry);
        if (lastKey != null && !matchesContinuation(bucket, itemIndex + 1, lastKey)) {
          return false;
        }
        lastKey = null;
        if (enteringSibling) {
          itemIndex = bucket.size() - 1;
        }
        int startIndex = itemIndex;
        boolean reachedBound = false;
        for (; itemIndex >= 0 && cache.size() < SPLITERATOR_CACHE_SIZE; itemIndex--) {
          @SuppressWarnings("ObjectAllocationInLoop")
          var entry = bucket.getEntry(itemIndex, keySerializer, serializerFactory);
          if (iter.getFromKey() != null) {
            int comparison = comparator.compare(entry.key, iter.getFromKey());
            if (iter.isFromKeyInclusive() ? comparison < 0 : comparison <= 0) {
              reachedBound = true;
              break;
            }
          }

          //noinspection ObjectAllocationInLoop
          cache.add(new RawPair<>(entry.key, entry.value));
        }
        // Keep the hint on the leaf that supplied the last key, even across empty siblings.
        if (itemIndex != startIndex) {
          //noinspection ObjectAllocationInLoop
          next = new CursorContinuation(pageIndex, itemIndex,
              bucket.getRawKey(itemIndex + 1, keySerializer, serializerFactory));
        }
        if (reachedBound || cache.size() >= SPLITERATOR_CACHE_SIZE) {
          break;
        }
        pageIndex = (int) bucket.getLeftSibling();
      }
      enteringSibling = true;
    } while (pageIndex >= 0);
    if (next != null) {
      iter.setContinuation(next);
    }
    return true;
  }

  // ---- Tombstone GC helpers (used during leaf page split) ----

  /**
   * Extracts the version from a CompositeKey — always the last element.
   * Returns -1 if the key is not a versioned CompositeKey (empty keys,
   * non-Long last element, or non-CompositeKey).
   */
  private static long extractVersion(Object key) {
    if (key instanceof CompositeKey compositeKey) {
      final var keys = compositeKey.getKeys();
      if (!keys.isEmpty() && keys.getLast() instanceof Long v) {
        return v;
      }
    }
    return -1;
  }

  /**
   * Checks whether any active snapshot entries exist for the given
   * user-key prefix, using the cached {@link #historyFileBaseId} for a lock-free
   * lookup. Falls back to {@code true} (safe: never demotes) if the
   * history file base id was not set.
   *
   * @param isNullTree pre-computed flag for null-tree detection
   */
  private boolean hasActiveSnapshotEntries(
      CompositeKey compositeKey, boolean isNullTree, long lwm) {
    if (historyFileBaseId < 0) {
      // History file base id not set — conservatively assume active entries exist,
      // so markers are not demoted.
      return true;
    }
    var allKeys = compositeKey.getKeys();
    var userKeyPrefix = new CompositeKey(
        allKeys.subList(0, allKeys.size() - 1));
    return storage.hasActiveIndexSnapshotEntriesById(
        historyFileBaseId, isNullTree, userKeyPrefix, lwm);
  }

  /**
   * Filters removable tombstones from a leaf bucket and rebuilds it in-place
   * with only the surviving entries. Stale {@link SnapshotMarkerRID} entries
   * are demoted to plain {@code RecordId} directly on the page.
   *
   * <p>Uses a single scan that classifies each entry's value type from raw
   * bytes (zero RID allocations for plain entries), then deserializes the
   * key only for tombstones and markers that need version checking. The LWM
   * is computed lazily on the first tombstone/marker encountered.
   *
   * <p>A tombstone is removable when:
   * <ol>
   *   <li>Its value is a {@link TombstoneRID}</li>
   *   <li>Its version (last CompositeKey element) is strictly below LWM</li>
   * </ol>
   *
   * <p>A {@link SnapshotMarkerRID} is demotable when:
   * <ol>
   *   <li>Its version is strictly below LWM</li>
   *   <li>No snapshot entries with version >= LWM exist for the same
   *       user-key prefix</li>
   * </ol>
   *
   * @return the number of entries removed (tombstones deleted); demotions
   *     do not change the count
   */
  private int filterAndRebuildBucket(
      final CellBTreeSingleValueBucketV3<K> keyBucket) {
    assert keyBucket.isLeaf() : "GC must only run on leaf buckets";

    // Single pass: classify entries from raw bytes, deserialize keys only
    // for tombstones/markers. LWM is computed lazily on first candidate.
    final int bucketSize = keyBucket.size();
    assert bucketSize > 0 : "filterAndRebuildBucket called on empty bucket";
    long lwm = -1;
    boolean isNullTree = false;
    IntList tombstoneIndices = null;

    for (int i = 0; i < bucketSize; i++) {
      final var type =
          keyBucket.classifyValueType(i, keySerializer, serializerFactory);
      if (type == CellBTreeSingleValueBucketV3.ValueType.PLAIN) {
        continue;
      }

      // Compute LWM lazily on first tombstone/marker encountered.
      if (lwm < 0) {
        lwm = storage.computeGlobalLowWaterMark();
        assert lwm >= 0 : "Global LWM must be non-negative, got " + lwm;
        // Explicit identity declared by the owning engine (setNullTree), never inferred from
        // the component name. The null tree's name does still end in $null, but that is the
        // engine's private file-key convention (ie_<fileBaseId>$null), not an identity contract:
        // before the file-key change the name embedded the user-chosen index name, where '$' is
        // legal, so the old getName().endsWith("$null") parse misclassified the MAIN tree of an
        // index literally named "*$null". Owner-declared identity also survives any future change
        // to the file-key scheme.
        isNullTree = nullTree;
      }

      final var key = keyBucket.getKey(i, keySerializer, serializerFactory);
      final long version = extractVersion(key);
      if (version < 0 || version >= lwm) {
        continue;
      }

      if (type == CellBTreeSingleValueBucketV3.ValueType.TOMBSTONE) {
        if (tombstoneIndices == null) {
          tombstoneIndices = new IntArrayList();
        }
        tombstoneIndices.add(i);
      } else {
        // MARKER — demote if no active snapshot entries exist
        if (key instanceof CompositeKey compositeKey
            && !hasActiveSnapshotEntries(compositeKey, isNullTree, lwm)) {
          // Demotion registers no page operation. The survivor append or split logs its bytes.
          keyBucket.demoteSnapshotMarkerValue(
              i, keySerializer, serializerFactory);
        }
      }
    }

    if (tombstoneIndices == null) {
      // No tombstones to remove. Demotions (if any) were applied in-place
      // and don't free space, so no rebuild needed.
      return 0;
    }

    // Second pass: rebuild the bucket without the removed tombstones.
    final int removedCount = tombstoneIndices.size();
    final var tombstoneSet = new IntOpenHashSet(tombstoneIndices);
    final List<byte[]> survivors = new ArrayList<>(bucketSize - removedCount);
    for (int i = 0; i < bucketSize; i++) {
      if (!tombstoneSet.contains(i)) {
        survivors.add(
            keyBucket.getRawEntry(i, keySerializer, serializerFactory));
      }
    }

    assert removedCount + survivors.size() == bucketSize
        : "Partition invariant violated: removed (" + removedCount
            + ") + survivors (" + survivors.size()
            + ") != original size (" + bucketSize + ")";
    assert survivors.size() <= bucketSize
        : "Survivors (" + survivors.size()
            + ") cannot exceed original bucket size (" + bucketSize + ")";

    keyBucket.shrink(0, keySerializer, serializerFactory);
    assert keyBucket.size() == 0
        : "Bucket must be empty after shrink to zero, got " + keyBucket.size();
    keyBucket.addAll(survivors, keySerializer);
    assert keyBucket.size() == survivors.size()
        : "Bucket size after rebuild (" + keyBucket.size()
            + ") must equal survivor count (" + survivors.size() + ")";

    return removedCount;
  }
}
