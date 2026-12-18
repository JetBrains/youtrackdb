package com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.mock;

import com.jetbrains.youtrackdb.internal.common.serialization.types.UTF8Serializer;
import com.jetbrains.youtrackdb.internal.common.util.RawPair;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.storage.cache.OptimisticReadScope;
import com.jetbrains.youtrackdb.internal.core.storage.cache.ReadCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.RefillOutcomeCounters;
import com.jetbrains.youtrackdb.internal.core.storage.cache.RefillOutcomeCounters.Outcome;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Spliterator;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import java.util.stream.IntStream;

final class ColdRefillTestSupport {
  private final List<Long> misses = new ArrayList<>();
  private final List<String> attemptLoads = new ArrayList<>();
  private final List<Long> replayLoads = new ArrayList<>();
  private OptimisticReadScope observedAttempt;

  static void assertColdContinuation(AbstractStorage storage, Supplier<BTree<String>> newTree,
      String name, boolean ascending, int rows, int batchSize, IntFunction<String> keyAtRow)
      throws Exception {
    var probe = new ColdRefillTestSupport();
    var operations = storage.getAtomicOperationsManager();
    var cache = storage.getReadCache();
    var observingCache = probe.observe(cache);
    // As in PageSetPausedReaderTest, install the same cache for the tree and its operations.
    var storageField = AbstractStorage.class.getDeclaredField("readCache");
    var managerField = AtomicOperationsManager.class.getDeclaredField("readCache");
    storageField.setAccessible(true);
    managerField.setAccessible(true);
    storageField.set(storage, observingCache);
    try {
      managerField.set(operations, observingCache);
      var tree = newTree.get();
      operations.executeInsideAtomicOperation(op -> {
        tree.load(name, 1, null, UTF8Serializer.INSTANCE, op);
        var forward = ascending ? new SpliteratorForward<>(tree, null, null, true, true, op) : null;
        var backward =
            ascending ? null : new SpliteratorBackward<>(tree, null, null, true, true, op);
        Spliterator<RawPair<String, RID>> cursor = ascending ? forward : backward;
        var successes = RefillOutcomeCounters.count(Outcome.SUCCESS);
        var first = readBatch(cursor, batchSize);
        assertEquals(successes + 1, RefillOutcomeCounters.count(Outcome.SUCCESS));
        var hint = ascending ? forward.getContinuation() : backward.getContinuation();
        assertNotNull(hint);

        // Remove real cache entries between refills without changing the file or the cursor.
        long page = hint.pageIndex();
        assertNotNull(cache.getCacheEntryOptimistic(tree.getFileId(), page));
        cache.clear();
        assertNull(cache.getCacheEntryOptimistic(tree.getFileId(), page));

        var before = Outcome.values();
        var counts = new long[before.length];
        for (var outcome : before) {
          counts[outcome.ordinal()] = RefillOutcomeCounters.count(outcome);
        }
        probe.observedAttempt = op.getOptimisticReadScope();
        var replay = readBatch(cursor, batchSize);
        probe.observedAttempt = null;

        assertEquals("page lookups that missed during the attempt", List.of(page), probe.misses);
        assertEquals("loads inside the optimistic attempt", List.of(), probe.attemptLoads);
        assertTrue("locked replay loads the missing page", probe.replayLoads.contains(page));
        // The page lookup fails with LOOKUP_MISS, classified as FALLBACK_VALIDATION.
        for (var outcome : before) {
          assertEquals(outcome.name(), outcome == Outcome.FALLBACK_VALIDATION ? 1 : 0,
              RefillOutcomeCounters.count(outcome) - counts[outcome.ordinal()]);
        }
        var following = readBatch(cursor, batchSize);
        assertBatch(first, 0, batchSize, rows, ascending, keyAtRow);
        assertBatch(replay, batchSize, batchSize, rows, ascending, keyAtRow);
        assertBatch(following, batchSize * 2, batchSize, rows, ascending, keyAtRow);
      });
    } finally {
      managerField.set(operations, cache);
      storageField.set(storage, cache);
    }
  }

  private ReadCache observe(ReadCache cache) {
    var delegate = delegatesTo(cache);
    return mock(ReadCache.class, invocation -> {
      var method = invocation.getMethod().getName();
      if (observedAttempt == null) {
        return delegate.answer(invocation);
      }
      boolean active = observedAttempt.isAttemptActive();
      if (method.equals("loadForRead") || method.equals("silentLoadForRead")
          || method.equals("loadOrAddForWrite")) {
        if (active) {
          attemptLoads.add(method);
        } else {
          replayLoads.add(((Number) invocation.getArgument(1)).longValue());
        }
      }
      var result = delegate.answer(invocation);
      if (active && method.equals("getCacheEntryOptimistic") && result == null) {
        misses.add(((Number) invocation.getArgument(1)).longValue());
      }
      return result;
    });
  }

  private static void assertBatch(List<RawPair<String, RID>> actual, int offset, int batchSize,
      int rows, boolean ascending, IntFunction<String> keyAtRow) {
    var expected = IntStream.range(offset, offset + batchSize)
        .map(i -> ascending ? i : rows - 1 - i)
        .mapToObj(row -> new RawPair<String, RID>(keyAtRow.apply(row), new RecordId(5, row)))
        .toList();
    assertEquals(expected, actual);
  }

  private static List<RawPair<String, RID>> readBatch(Spliterator<RawPair<String, RID>> cursor,
      int batchSize) {
    var rows = new ArrayList<RawPair<String, RID>>();
    for (int i = 0; i < batchSize && cursor.tryAdvance(rows::add); i++) {
      // Collect only this batch so an extra refill cannot hide the outcome under test.
    }
    return rows;
  }
}
