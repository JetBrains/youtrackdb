package com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3;

import com.jetbrains.youtrackdb.internal.common.util.RawPair;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.storage.cache.OptimisticReadScope;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3.BTree.CursorContinuation;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Spliterator;
import java.util.function.Consumer;
import javax.annotation.Nullable;

sealed class SpliteratorForward<K> extends BTree.RefillCursor<K>
    implements Spliterator<RawPair<K, RID>>
    permits SpliteratorForward.Guarded, SpliteratorForward.Histogram {

  private final BTree<K> btree;

  private final K fromKey;
  private final K toKey;
  private final boolean fromKeyInclusive;
  private final boolean toKeyInclusive;

  private final AtomicOperation atomicOperation;
  private final boolean lockedScan;
  private final int refillEntryLimit;
  private Iterator<RawPair<K, RID>> cacheIterator = Collections.emptyIterator();
  boolean exhausted;

  SpliteratorForward(
      BTree<K> BTree,
      final K fromKey,
      final K toKey,
      final boolean fromKeyInclusive,
      final boolean toKeyInclusive, AtomicOperation atomicOperation) {
    this(BTree, fromKey, toKey, fromKeyInclusive, toKeyInclusive, atomicOperation, false);
  }

  SpliteratorForward(BTree<K> tree, K fromKey, K toKey, boolean fromKeyInclusive,
      boolean toKeyInclusive, AtomicOperation atomicOperation, boolean lockedScan) {
    this(tree, fromKey, toKey, fromKeyInclusive, toKeyInclusive, atomicOperation, lockedScan,
        BTree.SPLITERATOR_CACHE_SIZE);
  }

  SpliteratorForward(BTree<K> tree, K fromKey, K toKey, boolean fromKeyInclusive,
      boolean toKeyInclusive, AtomicOperation atomicOperation, boolean lockedScan,
      int refillEntryLimit) {
    btree = tree;
    this.lockedScan = lockedScan;
    this.refillEntryLimit = refillEntryLimit;
    this.fromKey = fromKey;
    this.toKey = toKey;

    this.toKeyInclusive = toKeyInclusive;
    this.fromKeyInclusive = fromKeyInclusive;
    this.atomicOperation = atomicOperation;
  }

  @Override
  public boolean tryAdvance(Consumer<? super RawPair<K, RID>> action) {
    if (cacheIterator == null) {
      return false;
    }

    if (cacheIterator.hasNext()) {
      action.accept(cacheIterator.next());
      return true;
    }

    if (exhausted) {
      return false;
    }
    fetchNextCachePortion(btree, atomicOperation);

    cacheIterator = dataCache.iterator();

    if (cacheIterator.hasNext()) {
      action.accept(cacheIterator.next());
      return true;
    }

    cacheIterator = null;

    return false;
  }

  int getRefillEntryLimit() {
    return refillEntryLimit;
  }

  void fetchNextCachePortion(BTree<K> tree, AtomicOperation op) {
    tree.fetchNextForwardCachePortion(this, op, lockedScan);
  }

  @Override
  CursorContinuation scanOptimistic(BTree<K> tree, AtomicOperation op, OptimisticReadScope scope,
      long id) {
    return tree.scanForwardOptimistic(this, op, scope, id);
  }

  static final class Guarded<K> extends SpliteratorForward<K> {

    private final Runnable readGuard;

    Guarded(BTree<K> tree, K fromKey, boolean fromKeyInclusive, AtomicOperation op,
        Runnable readGuard) {
      super(tree, fromKey, null, fromKeyInclusive, false, op);
      this.readGuard = readGuard;
    }

    @Override
    void fetchNextCachePortion(BTree<K> tree, AtomicOperation op) {
      tree.fetchNextForwardCachePortionForHistogram(this, op, readGuard);
    }
  }

  static final class Histogram<K> extends SpliteratorForward<K> {

    private final HistogramScan scan;

    Histogram(BTree<K> tree, AtomicOperation op, HistogramScan scan) {
      super(tree, null, null, false, false, op, true, BTree.HISTOGRAM_REFILL_ENTRY_LIMIT);
      this.scan = scan;
    }

    @Override
    void fetchNextCachePortion(BTree<K> tree, AtomicOperation op) {
      tree.fetchNextForwardCachePortionForRebuild(this, op, scan);
    }
  }

  @Nullable @Override
  public Spliterator<RawPair<K, RID>> trySplit() {
    return null;
  }

  @Override
  public long estimateSize() {
    return Long.MAX_VALUE;
  }

  @Override
  public int characteristics() {
    return SORTED | NONNULL | ORDERED;
  }

  @Override
  public Comparator<? super RawPair<K, RID>> getComparator() {
    return (pairOne, pairTwo) -> btree.comparator.compare(pairOne.first(), pairTwo.first());
  }

  public K getFromKey() {
    return fromKey;
  }

  public K getToKey() {
    return toKey;
  }

  public boolean isFromKeyInclusive() {
    return fromKeyInclusive;
  }

  public boolean isToKeyInclusive() {
    return toKeyInclusive;
  }

  public int getPageIndex() {
    return continuation == null ? -1 : continuation.pageIndex();
  }

  List<RawPair<K, RID>> getDataCache() {
    return dataCache;
  }

  @Nullable CursorContinuation getContinuation() {
    return continuation;
  }

  void setContinuation(CursorContinuation continuation) {
    this.continuation = continuation;
  }

  public void setCacheIterator(Iterator<RawPair<K, RID>> cacheIterator) {
    this.cacheIterator = cacheIterator;
  }
}
