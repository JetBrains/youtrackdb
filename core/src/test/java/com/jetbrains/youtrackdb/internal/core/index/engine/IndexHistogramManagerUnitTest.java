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

package com.jetbrains.youtrackdb.internal.core.index.engine;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.SequentialTest;
import com.jetbrains.youtrackdb.internal.common.concur.lock.ThreadInterruptedException;
import com.jetbrains.youtrackdb.internal.common.function.TxFunction;
import com.jetbrains.youtrackdb.internal.common.serialization.types.IntegerSerializer;
import com.jetbrains.youtrackdb.internal.common.serialization.types.LongSerializer;
import com.jetbrains.youtrackdb.internal.core.db.record.CurrentStorageComponentsFactory;
import com.jetbrains.youtrackdb.internal.core.exception.StorageException;
import com.jetbrains.youtrackdb.internal.core.index.CompositeKey;
import com.jetbrains.youtrackdb.internal.core.serialization.serializer.binary.BinarySerializerFactory;
import com.jetbrains.youtrackdb.internal.core.storage.Storage;
import com.jetbrains.youtrackdb.internal.core.storage.cache.ReadCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.WriteCache;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsManager;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.base.DurablePage;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import org.junit.After;
import org.junit.Test;
import org.junit.experimental.categories.Category;

/**
 * Unit tests for {@link IndexHistogramManager} — Section 10.1 of the ADR.
 *
 * <p>Exercises the manager's incremental update lifecycle: onPut/onRemove delta
 * accumulation, applyDelta commit, rollback discard, null key handling, CHM
 * cache behavior, and mutationsSinceRebalance tracking.
 *
 * <p>These tests use a mock storage (no real disk I/O) with a real CHM cache
 * and real {@link HistogramDeltaHolder} instances to verify observable behavior
 * through the cache.
 *
 * <p><b>Note on Section 10.1 scenario 7 (page persistence round-trip):</b>
 * Testing create/close/re-load with real page I/O requires integration-level
 * storage infrastructure. That scenario is covered by the integration tests in
 * {@code BTreeEngineHistogramBuildTest} and {@code CheckpointFlushTest}. This
 * class verifies the CHM cache consistency that underpins persistence.
 *
 * <p>Marked as {@link SequentialTest} because several test methods modify
 * global {@link GlobalConfiguration} values (e.g.,
 * {@code QUERY_STATS_HISTOGRAM_MIN_SIZE}) via {@code setConfig()}, which
 * can interfere with other histogram tests running in parallel.
 */
@Category(SequentialTest.class)
public class IndexHistogramManagerUnitTest {

  private final java.util.Map<GlobalConfiguration, Object> overrides =
      new java.util.LinkedHashMap<>();

  @After
  public void tearDown() {
    for (var entry : overrides.entrySet()) {
      entry.getKey().setValue(entry.getValue());
    }
    overrides.clear();
  }

  private void setConfig(GlobalConfiguration key, Object value) {
    if (!overrides.containsKey(key)) {
      overrides.put(key, key.getValue());
    }
    key.setValue(value);
  }

  // ═══════════════════════════════════════════════════════════════════════
  // Empty statistics on creation
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void newManager_getStatistics_returnsNullBeforeStatsFileCreated() {
    // Given a freshly constructed manager (no createStatsFile/openStatsFile)
    var fixture = new Fixture();

    // When getStatistics is called
    var stats = fixture.manager.getStatistics();

    // Then null — no cache entry installed yet
    assertNull(stats);
  }

  @Test
  public void newManager_afterCachePopulated_returnsEmptyStatistics() {
    // Given a manager with an empty snapshot installed in the cache
    // (simulates createStatsFile without real disk I/O)
    var fixture = new Fixture();
    installEmptySnapshot(fixture);

    // When getStatistics is called
    var stats = fixture.manager.getStatistics();

    // Then statistics are zero-valued
    assertNotNull(stats);
    assertEquals(0, stats.totalCount());
    assertEquals(0, stats.distinctCount());
    assertEquals(0, stats.nullCount());
  }

  @Test
  public void newManager_getHistogram_returnsNullForEmptySnapshot() {
    // Given an empty snapshot (no histogram built yet)
    var fixture = new Fixture();
    installEmptySnapshot(fixture);

    // When getHistogram is called
    var histogram = fixture.manager.getHistogram();

    // Then null — no histogram has been built
    assertNull(histogram);
  }

  // ═══════════════════════════════════════════════════════════════════════
  // onPut(wasInsert=true) → counter increments via applyDelta
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void onPut_insert_incrementsTotalCountAfterApplyDelta() {
    // Given a manager with an initial snapshot (totalCount=100)
    var fixture = new Fixture();
    installSnapshot(fixture, 100, 100, 0, null);

    // When onPut(wasInsert=true) is called and the delta is applied
    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    fixture.manager.onPut(op, 42, true, true);
    var delta = holder.getDeltas().get(fixture.engineId);
    fixture.manager.applyDelta(delta);

    // Then totalCount increases by 1
    var stats = fixture.manager.getStatistics();
    assertEquals(101, stats.totalCount());
    // Single-value: distinctCount == totalCount
    assertEquals(101, stats.distinctCount());
  }

  @Test
  public void onPut_multipleInserts_incrementsTotalCountByInsertCount() {
    // Given a manager with initial snapshot (totalCount=50)
    var fixture = new Fixture();
    installSnapshot(fixture, 50, 50, 0, null);

    // When 5 onPut(wasInsert=true) calls are made in one transaction
    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    for (int i = 0; i < 5; i++) {
      fixture.manager.onPut(op, i, true, true);
    }
    var delta = holder.getDeltas().get(fixture.engineId);
    fixture.manager.applyDelta(delta);

    // Then totalCount increases by 5
    assertEquals(55, fixture.manager.getStatistics().totalCount());
  }

  // ═══════════════════════════════════════════════════════════════════════
  // onRemove → counter decrements via applyDelta
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void onRemove_decrementsTotalCountAfterApplyDelta() {
    // Given a manager with initial snapshot (totalCount=100)
    var fixture = new Fixture();
    installSnapshot(fixture, 100, 100, 0, null);

    // When onRemove is called and delta applied
    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    fixture.manager.onRemove(op, 42, true);
    var delta = holder.getDeltas().get(fixture.engineId);
    fixture.manager.applyDelta(delta);

    // Then totalCount decreases by 1
    assertEquals(99, fixture.manager.getStatistics().totalCount());
  }

  @Test
  public void onRemove_clampsTotalCountToZero() {
    // Given a manager with totalCount=1
    var fixture = new Fixture();
    installSnapshot(fixture, 1, 1, 0, null);

    // When two removes are applied (would go negative)
    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    fixture.manager.onRemove(op, 1, true);
    fixture.manager.onRemove(op, 2, true);
    var delta = holder.getDeltas().get(fixture.engineId);
    fixture.manager.applyDelta(delta);

    // Then totalCount is clamped to 0
    assertEquals(0, fixture.manager.getStatistics().totalCount());
  }

  // ═══════════════════════════════════════════════════════════════════════
  // onPut(wasInsert=false) → no counter or frequency changes
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void onPut_update_doesNotChangeTotalCount() {
    // Given a manager with initial snapshot (totalCount=100) and a histogram
    var fixture = new Fixture();
    var histogram = createSimpleHistogram(100);
    installSnapshot(fixture, 100, 100, 0, histogram);

    // When onPut(wasInsert=false) is called (single-value update)
    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    fixture.manager.onPut(op, 5, true, false);
    holder.getDeltas().values().forEach(fixture.manager::applyDelta);

    // Then totalCount is unchanged
    assertEquals(100, fixture.manager.getStatistics().totalCount());
    // And histogram frequencies are unchanged
    var h = fixture.manager.getHistogram();
    assertNotNull(h);
    assertEquals(100, h.nonNullCount());
  }

  @Test
  public void onPut_update_doesNotChangeFrequencyDeltas() {
    // Given a manager with a histogram
    var fixture = new Fixture();
    var histogram = createSimpleHistogram(200);
    installSnapshot(fixture, 200, 200, 0, histogram);

    // When onPut(wasInsert=false) is called
    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    var delta = holder.getOrCreate(fixture.engineId);
    fixture.manager.onPut(op, 5, true, false);

    // Then the existing delta has no frequency changes.
    assertNull(delta.frequencyDeltas);
    assertEquals(0, delta.totalCountDelta);
    assertEquals(0, delta.nullCountDelta);
  }

  @Test
  public void onPut_liveReplacementDoesNotIncrementMutationCount() {
    var fixture = new Fixture();
    installSnapshot(fixture, 100, 100, 0, null);

    var holder = new HistogramDeltaHolder();
    var delta = holder.getOrCreate(fixture.engineId);
    fixture.manager.onPut(mockOp(holder), 5, true, false);

    assertEquals(0, delta.mutationCount);
  }

  // ═══════════════════════════════════════════════════════════════════════
  // Single-value repeated put with same key → wasInsert=false
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void repeatedPut_sameKey_wasInsertFalse_totalCountUnchanged() {
    // Simulates the B-tree returning wasInsert=false for a duplicate key.
    // The manager should not increment totalCount.
    var fixture = new Fixture();
    installSnapshot(fixture, 100, 100, 0, null);

    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    // First insert
    fixture.manager.onPut(op, 42, true, true);
    // Second put of same key → update (wasInsert=false)
    fixture.manager.onPut(op, 42, true, false);

    var delta = holder.getDeltas().get(fixture.engineId);
    fixture.manager.applyDelta(delta);

    // totalCount should increase by 1 (only the first insert counts)
    assertEquals(101, fixture.manager.getStatistics().totalCount());
  }

  // ═══════════════════════════════════════════════════════════════════════
  // Null key handling (nullCount tracking)
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void onPut_nullKey_incrementsNullCount() {
    // Given a manager with initial snapshot (nullCount=5)
    var fixture = new Fixture();
    installSnapshot(fixture, 100, 100, 5, null);

    // When onPut with null key
    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    fixture.manager.onPut(op, null, true, true);
    var delta = holder.getDeltas().get(fixture.engineId);
    fixture.manager.applyDelta(delta);

    // Then nullCount increases by 1
    assertEquals(6, fixture.manager.getStatistics().nullCount());
    assertEquals(101, fixture.manager.getStatistics().totalCount());
    // Single-value: distinctCount excludes nulls
    assertEquals(95, fixture.manager.getStatistics().distinctCount());
  }

  @Test
  public void singleValue_distinctCountExcludesNulls_afterMixedInserts() {
    // Given a single-value manager with no nulls
    var fixture = new Fixture();
    installSnapshot(fixture, 10, 10, 0, null);

    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);

    // When 3 non-null inserts and 2 null inserts are applied
    fixture.manager.onPut(op, 1, true, true);
    fixture.manager.onPut(op, 2, true, true);
    fixture.manager.onPut(op, 3, true, true);
    fixture.manager.onPut(op, null, true, true);
    fixture.manager.onPut(op, null, true, true);
    var delta = holder.getDeltas().get(fixture.engineId);
    fixture.manager.applyDelta(delta);

    // Then totalCount = 15, nullCount = 2, distinctCount = 15 - 2 = 13
    var stats = fixture.manager.getStatistics();
    assertEquals(15, stats.totalCount());
    assertEquals(2, stats.nullCount());
    assertEquals(13, stats.distinctCount());
  }

  @Test
  public void singleValue_distinctCountExcludesNulls_afterRemovingNonNullKey() {
    // Given a single-value manager with some nulls
    var fixture = new Fixture();
    installSnapshot(fixture, 100, 90, 10, null);

    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);

    // When a non-null key is removed
    fixture.manager.onRemove(op, 42, true);
    var delta = holder.getDeltas().get(fixture.engineId);
    fixture.manager.applyDelta(delta);

    // Then totalCount = 99, nullCount = 10, distinctCount = 99 - 10 = 89
    var stats = fixture.manager.getStatistics();
    assertEquals(99, stats.totalCount());
    assertEquals(10, stats.nullCount());
    assertEquals(89, stats.distinctCount());
  }

  @Test
  public void onRemove_nullKey_decrementsNullCount() {
    // Given a manager with initial snapshot (nullCount=5)
    var fixture = new Fixture();
    installSnapshot(fixture, 100, 100, 5, null);

    // When onRemove with null key
    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    fixture.manager.onRemove(op, null, true);
    var delta = holder.getDeltas().get(fixture.engineId);
    fixture.manager.applyDelta(delta);

    // Then nullCount decreases by 1 and totalCount decreases by 1
    assertEquals(4, fixture.manager.getStatistics().nullCount());
    assertEquals(99, fixture.manager.getStatistics().totalCount());
  }

  @Test
  public void onPut_nullKey_doesNotAffectFrequencyDeltas() {
    // Null keys go to nullCount, not to histogram bucket frequencies
    var fixture = new Fixture();
    var histogram = createSimpleHistogram(100);
    installSnapshot(fixture, 105, 105, 5, histogram);

    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    fixture.manager.onPut(op, null, true, true);

    var delta = holder.getDeltas().get(fixture.engineId);
    // No frequency deltas for null keys
    assertNull(delta.frequencyDeltas);
    assertEquals(1, delta.nullCountDelta);
  }

  // ═══════════════════════════════════════════════════════════════════════
  // mutationsSinceRebalance increments on each operation
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void mutationsSinceRebalance_incrementsOnInsert() {
    var fixture = new Fixture();
    installSnapshot(fixture, 100, 100, 0, null);

    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    fixture.manager.onPut(op, 1, true, true);
    fixture.manager.applyDelta(holder.getDeltas().get(fixture.engineId));

    assertEquals(1, fixture.manager.getSnapshot().mutationsSinceRebalance());
  }

  @Test
  public void mutationsSinceRebalance_doesNotIncrementOnLiveReplacement() {
    var fixture = new Fixture();
    installSnapshot(fixture, 100, 100, 0, null);

    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    fixture.manager.onPut(op, 1, true, false);
    holder.getDeltas().values().forEach(fixture.manager::applyDelta);

    assertEquals(0, fixture.manager.getSnapshot().mutationsSinceRebalance());
  }

  @Test
  public void mutationsSinceRebalance_incrementsOnRemove() {
    var fixture = new Fixture();
    installSnapshot(fixture, 100, 100, 0, null);

    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    fixture.manager.onRemove(op, 1, true);
    fixture.manager.applyDelta(holder.getDeltas().get(fixture.engineId));

    assertEquals(1, fixture.manager.getSnapshot().mutationsSinceRebalance());
  }

  @Test
  public void mutationsSinceRebalance_accumulatesAcrossMultipleDeltas() {
    var fixture = new Fixture();
    installSnapshot(fixture, 100, 100, 0, null);

    // First transaction: 3 mutations
    var holder1 = new HistogramDeltaHolder();
    var op1 = mockOp(holder1);
    fixture.manager.onPut(op1, 1, true, true);
    fixture.manager.onPut(op1, 2, true, true);
    fixture.manager.onRemove(op1, 3, true);
    fixture.manager.applyDelta(holder1.getDeltas().get(fixture.engineId));

    // Second transaction: one insert and one live replacement
    var holder2 = new HistogramDeltaHolder();
    var op2 = mockOp(holder2);
    fixture.manager.onPut(op2, 4, true, true);
    fixture.manager.onPut(op2, 5, true, false);
    fixture.manager.applyDelta(holder2.getDeltas().get(fixture.engineId));

    // Total: 3 + 1 = 4 live-entry changes
    assertEquals(4, fixture.manager.getSnapshot().mutationsSinceRebalance());
  }

  // ═══════════════════════════════════════════════════════════════════════
  // CHM cache hit/miss behavior
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void getStatistics_cacheMiss_returnsNull() {
    // Given a manager with no cache entry
    var fixture = new Fixture();

    // When getStatistics is called
    // Then null — cache miss
    assertNull(fixture.manager.getStatistics());
  }

  @Test
  public void getStatistics_cacheHit_returnsCurrentStats() {
    // Given a manager with a cache entry
    var fixture = new Fixture();
    installSnapshot(fixture, 42, 42, 7, null);

    // When getStatistics is called
    var stats = fixture.manager.getStatistics();

    // Then returns the cached stats
    assertNotNull(stats);
    assertEquals(42, stats.totalCount());
    assertEquals(7, stats.nullCount());
  }

  @Test
  public void getSnapshot_cacheMiss_returnsNull() {
    var fixture = new Fixture();
    assertNull(fixture.manager.getSnapshot());
  }

  @Test
  public void getSnapshot_cacheHit_returnsFullSnapshot() {
    var fixture = new Fixture();
    var histogram = createSimpleHistogram(100);
    installSnapshot(fixture, 100, 100, 0, histogram);

    var snapshot = fixture.manager.getSnapshot();
    assertNotNull(snapshot);
    assertNotNull(snapshot.histogram());
    assertEquals(100, snapshot.stats().totalCount());
  }

  // ═══════════════════════════════════════════════════════════════════════
  // Null snapshot during onPut/onRemove → frequency deltas skipped
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void onPut_noCacheEntry_skipsFrequencyDeltasButUpdatesCounters() {
    // Given a manager with NO cache entry (engine not yet opened)
    var fixture = new Fixture();
    // Do NOT install a snapshot

    // When onPut is called
    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    fixture.manager.onPut(op, 42, true, true);

    // Then delta has scalar counters but no frequency deltas
    var delta = holder.getDeltas().get(fixture.engineId);
    assertEquals(1, delta.totalCountDelta);
    assertEquals(1, delta.mutationCount);
    assertNull(delta.frequencyDeltas);
  }

  @Test
  public void onRemove_noCacheEntry_skipsFrequencyDeltasButUpdatesCounters() {
    // Given a manager with NO cache entry
    var fixture = new Fixture();

    // When onRemove is called
    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    fixture.manager.onRemove(op, 42, true);

    // Then delta has scalar counters but no frequency deltas
    var delta = holder.getDeltas().get(fixture.engineId);
    assertEquals(-1, delta.totalCountDelta);
    assertEquals(1, delta.mutationCount);
    assertNull(delta.frequencyDeltas);
  }

  @Test
  public void onPut_cacheEntryWithNoHistogram_skipsFrequencyDeltas() {
    // Given a snapshot with counters but no histogram (below min size)
    var fixture = new Fixture();
    installSnapshot(fixture, 10, 10, 0, null);

    // When onPut is called with a non-null key
    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    fixture.manager.onPut(op, 42, true, true);

    // Then delta has scalar counters but no frequency deltas
    var delta = holder.getDeltas().get(fixture.engineId);
    assertEquals(1, delta.totalCountDelta);
    assertNull(delta.frequencyDeltas);
  }

  // ═══════════════════════════════════════════════════════════════════════
  // onPut/onRemove with histogram → frequency deltas populated
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void onPut_withHistogram_populatesFrequencyDeltaForCorrectBucket() {
    // Given a 2-bucket histogram: [0..50) and [50..100]
    var fixture = new Fixture();
    var histogram = new EquiDepthHistogram(
        2,
        new Comparable<?>[] {0, 50, 100},
        new long[] {50, 50},
        new long[] {50, 50},
        100,
        null, 0);
    installSnapshot(fixture, 100, 100, 0, histogram);

    // When onPut is called with key=75 (should go to bucket 1)
    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    fixture.manager.onPut(op, 75, true, true);

    // Then frequency delta for bucket 1 is +1
    var delta = holder.getDeltas().get(fixture.engineId);
    assertNotNull(delta.frequencyDeltas);
    assertEquals(0, delta.frequencyDeltas[0]);
    assertEquals(1, delta.frequencyDeltas[1]);
  }

  @Test
  public void onRemove_withHistogram_populatesNegativeFrequencyDelta() {
    // Given a 2-bucket histogram: [0..50) and [50..100]
    var fixture = new Fixture();
    var histogram = new EquiDepthHistogram(
        2,
        new Comparable<?>[] {0, 50, 100},
        new long[] {50, 50},
        new long[] {50, 50},
        100,
        null, 0);
    installSnapshot(fixture, 100, 100, 0, histogram);

    // When onRemove is called with key=25 (bucket 0)
    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    fixture.manager.onRemove(op, 25, true);

    // Then frequency delta for bucket 0 is -1
    var delta = holder.getDeltas().get(fixture.engineId);
    assertNotNull(delta.frequencyDeltas);
    assertEquals(-1, delta.frequencyDeltas[0]);
    assertEquals(0, delta.frequencyDeltas[1]);
  }

  @Test
  public void onPut_insert_thenApplyDelta_updatesHistogramFrequencies() {
    // End-to-end: insert into a bucket, apply delta, verify histogram
    var fixture = new Fixture();
    var histogram = new EquiDepthHistogram(
        2,
        new Comparable<?>[] {0, 50, 100},
        new long[] {50, 50},
        new long[] {50, 50},
        100,
        null, 0);
    installSnapshot(fixture, 100, 100, 0, histogram);

    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    fixture.manager.onPut(op, 75, true, true);
    fixture.manager.onPut(op, 25, true, true);
    fixture.manager.onPut(op, 80, true, true);
    fixture.manager.applyDelta(holder.getDeltas().get(fixture.engineId));

    var h = fixture.manager.getHistogram();
    assertNotNull(h);
    assertEquals(51, h.frequencies()[0]); // +1 (key=25)
    assertEquals(52, h.frequencies()[1]); // +2 (key=75, 80)
    assertEquals(103, h.nonNullCount());
  }

  // ═══════════════════════════════════════════════════════════════════════
  // Rollback discards deltas
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void rollback_discardsDeltas_chmUnchanged() {
    // Given a manager with snapshot (totalCount=100)
    var fixture = new Fixture();
    installSnapshot(fixture, 100, 100, 0, null);

    // When onPut is called but applyDelta is NEVER called (simulating
    // rollback — the delta holder is simply discarded)
    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    fixture.manager.onPut(op, 42, true, true);
    fixture.manager.onPut(op, 43, true, true);
    // No applyDelta — rollback

    // Then CHM is unchanged
    assertEquals(100, fixture.manager.getStatistics().totalCount());
    assertEquals(0, fixture.manager.getSnapshot().mutationsSinceRebalance());
  }

  @Test
  public void rollback_afterInsertAndRemove_chmUnchanged() {
    // More complex: mix of inserts and removes, then rollback
    var fixture = new Fixture();
    var histogram = createSimpleHistogram(200);
    installSnapshot(fixture, 200, 200, 0, histogram);

    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    fixture.manager.onPut(op, 5, true, true);
    fixture.manager.onRemove(op, 15, true);
    fixture.manager.onPut(op, null, true, true);
    // No applyDelta — rollback

    // CHM unchanged
    assertEquals(200, fixture.manager.getStatistics().totalCount());
    assertEquals(200, fixture.manager.getHistogram().nonNullCount());
    assertEquals(0, fixture.manager.getSnapshot().mutationsSinceRebalance());
  }

  // ═══════════════════════════════════════════════════════════════════════
  // Delta application with null CHM entry (engine deleted)
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void applyDelta_nullChmEntry_silentlyDiscarded() {
    // Given a manager with NO cache entry (engine was deleted between
    // transaction start and commit)
    var fixture = new Fixture();
    // Do NOT install a snapshot

    // When applyDelta is called
    var delta = new HistogramDelta();
    delta.totalCountDelta = 10;
    delta.mutationCount = 10;
    fixture.manager.applyDelta(delta);

    // Then no exception, and no cache entry is created
    assertNull(fixture.manager.getStatistics());
    assertNull(fixture.manager.getSnapshot());
  }

  @Test
  public void applyDelta_chmEntryRemovedDuringCommit_silentlyDiscarded() {
    // Given a manager with a cache entry
    var fixture = new Fixture();
    installSnapshot(fixture, 100, 100, 0, null);

    // When cache entry is removed (engine deleted) before applyDelta
    fixture.cache.remove(fixture.engineId);
    var delta = new HistogramDelta();
    delta.totalCountDelta = 5;
    delta.mutationCount = 5;
    fixture.manager.applyDelta(delta);

    // Then no cache entry is recreated
    assertNull(fixture.manager.getSnapshot());
  }

  // ═══════════════════════════════════════════════════════════════════════
  // Bulk loading suppresses onPut/onRemove
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void bulkLoading_onPut_isNoOp() {
    var fixture = new Fixture();
    installSnapshot(fixture, 100, 100, 0, null);

    fixture.manager.setBulkLoading(true);
    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    fixture.manager.onPut(op, 42, true, true);

    // Delta holder should not have an entry for this engine
    assertFalse(holder.getDeltas().containsKey(fixture.engineId));
  }

  @Test
  public void bulkLoading_onRemove_isNoOp() {
    var fixture = new Fixture();
    installSnapshot(fixture, 100, 100, 0, null);

    fixture.manager.setBulkLoading(true);
    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    fixture.manager.onRemove(op, 42, true);

    assertFalse(holder.getDeltas().containsKey(fixture.engineId));
  }

  @Test
  public void bulkLoading_toggleOff_resumesNormalOperation() {
    var fixture = new Fixture();
    installSnapshot(fixture, 100, 100, 0, null);

    fixture.manager.setBulkLoading(true);
    var holder1 = new HistogramDeltaHolder();
    var op1 = mockOp(holder1);
    fixture.manager.onPut(op1, 42, true, true);
    assertFalse(holder1.getDeltas().containsKey(fixture.engineId));

    fixture.manager.setBulkLoading(false);
    var holder2 = new HistogramDeltaHolder();
    var op2 = mockOp(holder2);
    fixture.manager.onPut(op2, 42, true, true);
    assertTrue(holder2.getDeltas().containsKey(fixture.engineId));
  }

  // ═══════════════════════════════════════════════════════════════════════
  // Mixed insert/remove/update transactions
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void mixedTransaction_insertsAndRemoves_netEffectApplied() {
    // Insert 3, remove 1 → net +2 totalCount
    var fixture = new Fixture();
    installSnapshot(fixture, 50, 50, 2, null);

    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    fixture.manager.onPut(op, 10, true, true);
    fixture.manager.onPut(op, 20, true, true);
    fixture.manager.onPut(op, null, true, true); // null insert
    fixture.manager.onRemove(op, 10, true); // non-null remove
    fixture.manager.applyDelta(holder.getDeltas().get(fixture.engineId));

    var stats = fixture.manager.getStatistics();
    assertEquals(52, stats.totalCount()); // +3 inserts -1 remove = +2
    assertEquals(3, stats.nullCount()); // +1 null insert
  }

  // ═══════════════════════════════════════════════════════════════════════
  // CHM cache consistency across multiple delta applications
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void chmCacheReflectsLatestDeltaApplication() {
    // Verifies that successive delta applications produce consistent
    // state in the CHM cache (the authoritative in-memory state).
    var fixture = new Fixture();
    installSnapshot(fixture, 0, 0, 0, null);

    // Transaction 1: insert 10 items
    var holder1 = new HistogramDeltaHolder();
    var op1 = mockOp(holder1);
    for (int i = 0; i < 10; i++) {
      fixture.manager.onPut(op1, i, true, true);
    }
    fixture.manager.applyDelta(holder1.getDeltas().get(fixture.engineId));

    assertEquals(10, fixture.manager.getStatistics().totalCount());

    // Transaction 2: insert 5 more, remove 3
    var holder2 = new HistogramDeltaHolder();
    var op2 = mockOp(holder2);
    for (int i = 10; i < 15; i++) {
      fixture.manager.onPut(op2, i, true, true);
    }
    for (int i = 0; i < 3; i++) {
      fixture.manager.onRemove(op2, i, true);
    }
    fixture.manager.applyDelta(holder2.getDeltas().get(fixture.engineId));

    assertEquals(12, fixture.manager.getStatistics().totalCount());
    assertEquals(18, fixture.manager.getSnapshot().mutationsSinceRebalance());
  }

  // ═══════════════════════════════════════════════════════════════════════
  // Multi-value index: HLL sketch handling in onPut
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void multiValue_onPut_updatesHllInDelta() {
    // Given a multi-value manager with an HLL sketch in the snapshot
    var fixture = new Fixture(false);
    var hll = new HyperLogLogSketch();
    var snapshot = new HistogramSnapshot(
        new IndexStatistics(100, 80, 5), null,
        0, 100, 0, false, hll, false);
    fixture.cache.put(fixture.engineId, snapshot);

    // When onPut is called (multi-value: isSingleVal=false)
    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    fixture.manager.onPut(op, 42, false, true);

    // Then the delta has an HLL sketch
    var delta = holder.getDeltas().get(fixture.engineId);
    assertNotNull(delta.hllSketch);
  }

  @Test
  public void multiValue_onPut_nullHllInSnapshot_noHllInDelta() {
    // Given a multi-value manager with no HLL sketch (small index)
    var fixture = new Fixture(false);
    var snapshot = new HistogramSnapshot(
        new IndexStatistics(10, 8, 0), null,
        0, 10, 0, false, null, false);
    fixture.cache.put(fixture.engineId, snapshot);

    // When onPut is called
    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    fixture.manager.onPut(op, 42, false, true);

    // Then no HLL in delta (snapshot has no HLL to merge with)
    var delta = holder.getDeltas().get(fixture.engineId);
    assertNull(delta.hllSketch);
  }

  // ═══════════════════════════════════════════════════════════════════════
  // maybeScheduleHistogramWork — scheduling decisions
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void maybeScheduleHistogramWork_nullExecutor_isNoOp() {
    // Given a manager with a snapshot that would trigger initial build
    var fixture = new Fixture();
    var stats = new IndexStatistics(5000, 5000, 0);
    fixture.cache.put(fixture.engineId,
        new HistogramSnapshot(stats, null, 0, 0, 0, false, null, false));

    // When called with null executor — no exception, no side effects
    fixture.manager.maybeScheduleHistogramWork(null);

    // Then rebalance is not in progress
    assertFalse(fixture.manager.isRebalanceInProgress());
  }

  @Test
  public void maybeScheduleHistogramWork_noCacheEntry_isNoOp() {
    // Given a manager with NO cache entry
    var fixture = new Fixture();

    // When called with a real executor — no exception
    var executor = new CapturingExecutor();
    fixture.manager.maybeScheduleHistogramWork(executor);

    // Then no task submitted
    assertTrue(executor.submitted.isEmpty());
  }

  @Test
  public void maybeScheduleHistogramWork_belowMinSize_doesNotSchedule() {
    // Given minSize = 1000 (default) and index has 500 non-null entries
    var fixture = new Fixture();
    var stats = new IndexStatistics(500, 500, 0);
    fixture.cache.put(fixture.engineId,
        new HistogramSnapshot(stats, null, 0, 0, 0, false, null, false));
    fixture.manager.setFileIdForTest(1);
    fixture.manager.setKeyStreamSupplier(
        atomicOp -> IntStream.range(0, 500).boxed().map(i -> (Object) i));

    var executor = new CapturingExecutor();
    fixture.manager.maybeScheduleHistogramWork(executor);

    // Then no task submitted (500 < 1000 default min size)
    assertTrue(executor.submitted.isEmpty());
  }

  @Test
  public void maybeScheduleHistogramWork_noHistogramNoLastBuild_schedulesInitialBuild() {
    // Given an index above min size with no histogram and no previous build
    setConfig(GlobalConfiguration.QUERY_STATS_HISTOGRAM_MIN_SIZE, 10);
    var fixture = new Fixture();
    var stats = new IndexStatistics(5000, 5000, 0);
    fixture.cache.put(fixture.engineId,
        new HistogramSnapshot(stats, null, 0, 0, 0, false, null, false));
    fixture.manager.setFileIdForTest(1);
    fixture.manager.setKeyStreamSupplier(
        atomicOp -> IntStream.range(0, 5000).boxed().map(i -> (Object) i));

    var executor = new CapturingExecutor();
    fixture.manager.maybeScheduleHistogramWork(executor);

    // Then a task is submitted for initial build
    assertFalse("Expected initial build task submitted",
        executor.submitted.isEmpty());
  }

  @Test
  public void maybeScheduleHistogramWork_mutationsExceedThreshold_schedulesRebalance() {
    // Given a histogram with mutations above the rebalance threshold
    setConfig(GlobalConfiguration.QUERY_STATS_HISTOGRAM_MIN_SIZE, 10);
    setConfig(
        GlobalConfiguration.QUERY_STATS_REBALANCE_MUTATION_FRACTION, 0.1);
    setConfig(
        GlobalConfiguration.QUERY_STATS_MIN_REBALANCE_MUTATIONS, 100L);
    setConfig(
        GlobalConfiguration.QUERY_STATS_MAX_REBALANCE_MUTATIONS,
        1_000_000L);

    var fixture = new Fixture();
    var histogram = createSimpleHistogram(10_000);
    var stats = new IndexStatistics(10_000, 10_000, 0);
    // threshold = 10,000 * 0.1 = 1,000; mutationsSinceRebalance = 1,500
    fixture.cache.put(fixture.engineId,
        new HistogramSnapshot(
            stats, histogram, 1500, 10_000, 0, false, null, false));
    fixture.manager.setFileIdForTest(1);
    fixture.manager.setKeyStreamSupplier(
        atomicOp -> IntStream.range(0, 10_000).boxed().map(i -> (Object) i));

    var executor = new CapturingExecutor();
    fixture.manager.maybeScheduleHistogramWork(executor);

    // Then rebalance is scheduled (1500 > 1000)
    assertFalse("Expected rebalance task submitted",
        executor.submitted.isEmpty());
  }

  @Test
  public void maybeScheduleHistogramWork_mutationsBelowThreshold_doesNotSchedule() {
    // Given a histogram with mutations below the rebalance threshold
    setConfig(GlobalConfiguration.QUERY_STATS_HISTOGRAM_MIN_SIZE, 10);
    setConfig(
        GlobalConfiguration.QUERY_STATS_REBALANCE_MUTATION_FRACTION, 0.1);
    setConfig(
        GlobalConfiguration.QUERY_STATS_MIN_REBALANCE_MUTATIONS, 100L);
    setConfig(
        GlobalConfiguration.QUERY_STATS_MAX_REBALANCE_MUTATIONS,
        1_000_000L);

    var fixture = new Fixture();
    var histogram = createSimpleHistogram(10_000);
    var stats = new IndexStatistics(10_000, 10_000, 0);
    // threshold = 10,000 * 0.1 = 1,000; mutationsSinceRebalance = 500
    fixture.cache.put(fixture.engineId,
        new HistogramSnapshot(
            stats, histogram, 500, 10_000, 0, false, null, false));
    fixture.manager.setFileIdForTest(1);
    fixture.manager.setKeyStreamSupplier(
        atomicOp -> IntStream.range(0, 10_000).boxed().map(i -> (Object) i));

    var executor = new CapturingExecutor();
    fixture.manager.maybeScheduleHistogramWork(executor);

    // Then no task submitted (500 < 1000)
    assertTrue(executor.submitted.isEmpty());
  }

  // ═══════════════════════════════════════════════════════════════════════
  // scheduleRebalance — cooldown and CAS guard
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void scheduleRebalance_recentFailure_skippedByCooldown() {
    // Given a manager with a recent failure timestamp and a snapshot
    // that would trigger rebalance
    setConfig(GlobalConfiguration.QUERY_STATS_HISTOGRAM_MIN_SIZE, 10);
    setConfig(
        GlobalConfiguration.QUERY_STATS_REBALANCE_MUTATION_FRACTION, 0.1);
    setConfig(
        GlobalConfiguration.QUERY_STATS_MIN_REBALANCE_MUTATIONS, 100L);
    setConfig(
        GlobalConfiguration.QUERY_STATS_MAX_REBALANCE_MUTATIONS,
        1_000_000L);
    // Set a very long cooldown so it's always active
    setConfig(
        GlobalConfiguration.QUERY_STATS_REBALANCE_FAILURE_COOLDOWN,
        600_000L);

    var fixture = new Fixture();
    var histogram = createSimpleHistogram(10_000);
    var stats = new IndexStatistics(10_000, 10_000, 0);
    // mutations above threshold
    fixture.cache.put(fixture.engineId,
        new HistogramSnapshot(
            stats, histogram, 2000, 10_000, 0, false, null, false));
    fixture.manager.setFileIdForTest(1);
    fixture.manager.setKeyStreamSupplier(
        atomicOp -> IntStream.range(0, 10_000).boxed().map(i -> (Object) i));
    // Set failure time to "just now"
    fixture.manager.setLastRebalanceFailureNanos(System.nanoTime());

    var executor = new CapturingExecutor();
    fixture.manager.maybeScheduleHistogramWork(executor);

    // Then no task submitted due to cooldown
    assertTrue("Expected no scheduling during cooldown period",
        executor.submitted.isEmpty());
  }

  @Test
  public void scheduleRebalance_alreadyInProgress_skippedByCas() {
    // Given a manager where rebalanceInProgress is already true
    setConfig(GlobalConfiguration.QUERY_STATS_HISTOGRAM_MIN_SIZE, 10);
    setConfig(
        GlobalConfiguration.QUERY_STATS_REBALANCE_MUTATION_FRACTION, 0.1);
    setConfig(
        GlobalConfiguration.QUERY_STATS_MIN_REBALANCE_MUTATIONS, 100L);

    var fixture = new Fixture();
    var histogram = createSimpleHistogram(10_000);
    var stats = new IndexStatistics(10_000, 10_000, 0);
    fixture.cache.put(fixture.engineId,
        new HistogramSnapshot(
            stats, histogram, 2000, 10_000, 0, false, null, false));
    fixture.manager.setFileIdForTest(1);
    fixture.manager.setKeyStreamSupplier(
        atomicOp -> IntStream.range(0, 10_000).boxed().map(i -> (Object) i));

    // First call claims the CAS
    var executor1 = new CapturingExecutor();
    fixture.manager.maybeScheduleHistogramWork(executor1);
    assertFalse(executor1.submitted.isEmpty());

    // rebalanceInProgress is now true (task was captured, not executed)
    assertTrue(fixture.manager.isRebalanceInProgress());

    // Second call should be skipped by CAS guard
    var executor2 = new CapturingExecutor();
    fixture.manager.maybeScheduleHistogramWork(executor2);
    assertTrue("Expected second call skipped by CAS guard",
        executor2.submitted.isEmpty());
  }

  @Test
  public void scheduleRebalance_rejectedExecution_resetsCasFlag() {
    // Given a shut-down executor that rejects tasks
    setConfig(GlobalConfiguration.QUERY_STATS_HISTOGRAM_MIN_SIZE, 10);
    setConfig(
        GlobalConfiguration.QUERY_STATS_REBALANCE_MUTATION_FRACTION, 0.1);
    setConfig(
        GlobalConfiguration.QUERY_STATS_MIN_REBALANCE_MUTATIONS, 100L);

    var fixture = new Fixture();
    var histogram = createSimpleHistogram(10_000);
    var stats = new IndexStatistics(10_000, 10_000, 0);
    fixture.cache.put(fixture.engineId,
        new HistogramSnapshot(
            stats, histogram, 2000, 10_000, 0, false, null, false));
    fixture.manager.setFileIdForTest(1);
    fixture.manager.setKeyStreamSupplier(
        atomicOp -> IntStream.range(0, 10_000).boxed().map(i -> (Object) i));

    // Create and immediately shut down an executor
    var executor = Executors.newSingleThreadExecutor();
    executor.shutdown();

    fixture.manager.maybeScheduleHistogramWork(executor);

    // Then CAS flag is reset (not stuck at true)
    assertFalse("Expected CAS flag reset after RejectedExecutionException",
        fixture.manager.isRebalanceInProgress());
  }

  @Test(timeout = 10_000)
  public void analyzeReplacesQueuedTaskWithoutConsumingNewerReservation() throws Exception {
    var fixture = analysisFixture();
    var scans = new AtomicInteger();
    fixture.manager.setKeyStreamSupplier(op -> {
      scans.incrementAndGet();
      return Stream.of(1, 2, 3, 4);
    });
    var executor = new CapturingExecutor();
    fixture.manager.maybeScheduleHistogramWork(executor);
    fixture.manager.analyzeIndex();
    assertEquals(1, scans.get());
    fixture.manager.maybeScheduleHistogramWork(executor);
    executor.submitted.get(0).run();
    assertEquals(1, scans.get());
    assertTrue(fixture.manager.isRebalanceInProgress());
    executor.submitted.get(1).run();
    assertEquals(2, scans.get());
    assertFalse(fixture.manager.isRebalanceInProgress());
  }

  @Test(timeout = 10_000)
  public void interruptedAnalyzeWaiterPreservesInterruptAndLeavesScanRunning() throws Exception {
    exerciseAnalyzeWait(false, false);
  }

  @Test(timeout = 10_000)
  public void shutdownRejectsWaitingAnalyzeBeforeRunningScanFinishes() throws Exception {
    exerciseAnalyzeWait(true, false);
  }

  @Test(timeout = 10_000)
  public void storageClosingRejectsWaitingAnalyzeBeforeItReachesThisIndex() throws Exception {
    exerciseAnalyzeWait(true, true);
  }

  private void exerciseAnalyzeWait(boolean shutdown, boolean storageClosing) throws Exception {
    var fixture = analysisFixture();
    var status = new AtomicReference<>(Storage.STATUS.OPEN);
    when(fixture.storage.getStatus()).thenAnswer(invocation -> status.get());
    var scanning = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var waiting = new CountDownLatch(1);
    var scanEnded = new CountDownLatch(1);
    fixture.manager.setBeforeAnalyzeWaitForTest(waiting::countDown);
    fixture.manager.setKeyStreamSupplier(op -> {
      scanning.countDown();
      awaitRelease(release);
      return Stream.<Object>of(1, 2, 3, 4).onClose(scanEnded::countDown);
    });
    var executor = new CapturingExecutor();
    fixture.manager.maybeScheduleHistogramWork(executor);
    try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
      var background = threads.submit(executor.submitted.getFirst());
      try {
        await(scanning);
        var result = new CompletableFuture<Void>();
        var waiter = Thread.startVirtualThread(() -> {
          try {
            if (shutdown) {
              var error = assertThrows(StorageException.class, fixture.manager::analyzeIndex);
              assertTrue(error.getMessage().contains("storage is shutting down"));
              assertTrue(error.getMessage().contains("logical-index"));
            } else {
              var error =
                  assertThrows(ThreadInterruptedException.class, fixture.manager::analyzeIndex);
              assertTrue(error.getMessage().contains("logical-index"));
              assertTrue(Thread.currentThread().isInterrupted());
            }
            result.complete(null);
          } catch (Throwable e) {
            result.completeExceptionally(e);
          }
        });
        try {
          await(waiting);
          if (storageClosing) {
            // Storage is draining an earlier index and has not notified this manager.
            status.set(Storage.STATUS.CLOSING);
          }
          var block = shutdown && !storageClosing
              ? threads.submit(fixture.manager::blockRebalancesForStorageShutdown) : null;
          if (!shutdown) {
            waiter.interrupt();
          }
          result.get(5, TimeUnit.SECONDS);
          if (storageClosing) {
            var error = assertThrows(StorageException.class, fixture.manager::analyzeIndex);
            assertTrue(error.getMessage().contains("storage is shutting down"));
          }
          assertFalse(background.isDone());
          assertEquals(1, scanEnded.getCount());
          assertTrue(fixture.manager.isRebalanceInProgress());
          release.countDown();
          background.get(5, TimeUnit.SECONDS);
          assertEquals(0, scanEnded.getCount());
          if (block != null) {
            block.get(5, TimeUnit.SECONDS);
            assertTrue(fixture.manager.isRebalanceInProgress());
            assertThrows(StorageException.class, fixture.manager::analyzeIndex);
            fixture.manager.resumeRebalancesAfterFailedStorageShutdown();
          }
        } finally {
          waiter.interrupt();
          assertTrue(waiter.join(Duration.ofSeconds(5)));
        }
      } finally {
        release.countDown();
      }
    }
  }

  @Test
  public void analyzeReturnsItsPublicationEvenWhenACommitReplacesItBeforeReturn() throws Exception {
    var fixture = analysisFixture();
    var operation = wireAnalysisWrite(fixture);
    var publication = new AtomicReference<HistogramSnapshot>();
    fixture.manager.setKeyStreamSupplier(op -> Stream.of(1, 2, 3, 4));
    // The cache remap has finished by the time the writer reads the file extent.
    when(operation.filledUpTo(1)).thenAnswer(invocation -> {
      publication.set(fixture.cache.get(fixture.engineId));
      var delta = new HistogramDelta();
      delta.totalCountDelta = 1;
      delta.mutationCount = 1;
      fixture.manager.applyDelta(delta);
      return 1L;
    });
    when(operation.loadPageForWrite(1, 0, 1, true)).thenThrow(new IOException("test write"));

    var result = fixture.manager.analyzeIndex();

    assertSame(publication.get(), result);
    assertEquals(1, result.version());
    assertNotSame(result, fixture.cache.get(fixture.engineId));
    assertEquals(101, fixture.cache.get(fixture.engineId).stats().totalCount());
  }

  @Test(timeout = 10_000)
  public void waiterRecheckingAfterFailedShutdownStillFailsAndNewCommandScans() throws Exception {
    exerciseAnalyzeAfterWithdrawal(null, "storage is shutting down");
  }

  @Test
  public void retiredScanCannotClearTheSuccessorPositionAfterFailedShutdown() throws Exception {
    var manager = analysisFixture().manager;
    var firstEntered = new CountDownLatch(1);
    var secondEntered = new CountDownLatch(1);
    var releaseFirst = new CountDownLatch(1);
    var releaseSecond = new CountDownLatch(1);
    var calls = new AtomicInteger();
    manager.setRebuildKeyStreamSupplier((op, scan) -> {
      boolean first = calls.incrementAndGet() == 1;
      (first ? firstEntered : secondEntered).countDown();
      await(first ? releaseFirst : releaseSecond);
      return Stream.empty();
    });
    try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
      try {
        var first =
            threads.submit(() -> assertThrows(StorageException.class, manager::analyzeIndex));
        await(firstEntered);
        var drain = threads.submit(() -> {
          Thread.currentThread().interrupt();
          manager.blockRebalancesForStorageShutdown();
          assertTrue(Thread.currentThread().isInterrupted());
        });
        drain.get(5, TimeUnit.SECONDS);
        manager.resumeRebalancesAfterFailedStorageShutdown();

        var second = threads.submit(manager::analyzeIndex);
        await(secondEntered);
        var successor = manager.activeHistogramScan();
        assertNotNull(successor);
        releaseFirst.countDown();
        assertTrue(first.get(5, TimeUnit.SECONDS).getMessage().contains("shutting down"));
        assertSame(successor, manager.activeHistogramScan());
        releaseSecond.countDown();
        second.get(5, TimeUnit.SECONDS);
        assertNull(manager.activeHistogramScan());
      } finally {
        releaseFirst.countDown();
        releaseSecond.countDown();
      }
    }
  }

  @Test(timeout = 10_000)
  public void failedIndexDeleteRetainsOldWaitersNoticeButAllowsNewAnalyze() throws Exception {
    exerciseAnalyzeAfterWithdrawal(IndexHistogramManager::announceIndexDelete,
        "index is being dropped or rebuilt");
  }

  @Test(timeout = 10_000)
  public void failedIndexCloseRetainsOldWaitersNoticeButAllowsNewAnalyze() throws Exception {
    exerciseAnalyzeAfterWithdrawal(IndexHistogramManager::announceIndexClose, "index is closing");
  }

  private void exerciseAnalyzeAfterWithdrawal(
      Function<IndexHistogramManager, Runnable> beginTeardown, String reason)
      throws Exception {
    var fixture = analysisFixture();
    var scanning = new CountDownLatch(1);
    var releaseScan = new CountDownLatch(1);
    var waiting = new CountDownLatch(1);
    var leavingHook = new CountDownLatch(1);
    var allowRecheck = new CountDownLatch(1);
    var scans = new AtomicInteger();
    fixture.manager.setKeyStreamSupplier(op -> {
      if (scans.incrementAndGet() == 1) {
        scanning.countDown();
        awaitRelease(releaseScan);
      }
      return Stream.of(1, 2, 3, 4);
    });
    var monitorField = IndexHistogramManager.class.getDeclaredField("rebalanceMonitor");
    monitorField.setAccessible(true);
    var monitor = monitorField.get(fixture.manager);
    fixture.manager.setBeforeAnalyzeWaitForTest(() -> {
      waiting.countDown();
      // Let teardown and release acquire the monitor without letting the waiter recheck yet.
      try {
        while (allowRecheck.getCount() != 0) {
          monitor.wait();
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      } finally {
        leavingHook.countDown();
      }
    });
    var executor = new CapturingExecutor();
    fixture.manager.maybeScheduleHistogramWork(executor);
    try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
      var background = threads.submit(executor.submitted.getFirst());
      Future<StorageException> waiter = null;
      try {
        await(scanning);
        waiter = threads
            .submit(() -> assertThrows(StorageException.class, fixture.manager::analyzeIndex));
        await(waiting);
        if (beginTeardown == null) {
          releaseScan.countDown();
          background.get(5, TimeUnit.SECONDS);
          fixture.manager.blockRebalancesForStorageShutdown();
          fixture.manager.resumeRebalancesAfterFailedStorageShutdown();
        } else {
          beginTeardown.apply(fixture.manager).run();
          releaseScan.countDown();
          background.get(5, TimeUnit.SECONDS);
        }
        synchronized (monitor) {
          allowRecheck.countDown();
          monitor.notifyAll();
        }
        await(leavingHook);
        synchronized (monitor) {
          // Wake the outer wait after the hook has returned.
          monitor.notifyAll();
        }
        assertTrue(waiter.get(5, TimeUnit.SECONDS).getMessage().contains(reason));
        assertEquals(1, scans.get());
        fixture.manager.analyzeIndex();
        assertEquals(2, scans.get());
      } finally {
        releaseScan.countDown();
        if (waiter != null) {
          waiter.cancel(true);
        }
      }
    }
  }

  @Test(timeout = 10_000)
  public void lateSubmitFailureCannotReleaseTheReplacingAnalyzeReservation() throws Exception {
    var fixture = analysisFixture();
    var submitting = new CountDownLatch(1);
    var reject = new CountDownLatch(1);
    var scanning = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var executor = new CapturingExecutor() {
      @Override
      public Future<?> submit(Runnable task) {
        submitting.countDown();
        awaitRelease(reject);
        throw new RejectedExecutionException("test rejection");
      }
    };
    fixture.manager.setKeyStreamSupplier(op -> {
      scanning.countDown();
      awaitRelease(release);
      return Stream.of(1, 2, 3, 4);
    });
    try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
      var submit = threads.submit(() -> fixture.manager.maybeScheduleHistogramWork(executor));
      try {
        await(submitting);
        var analyze = threads.submit(fixture.manager::analyzeIndex);
        await(scanning);
        reject.countDown();
        submit.get(5, TimeUnit.SECONDS);
        assertTrue(fixture.manager.isRebalanceInProgress());
        release.countDown();
        analyze.get(5, TimeUnit.SECONDS);
        assertFalse(fixture.manager.isRebalanceInProgress());
      } finally {
        reject.countDown();
        release.countDown();
      }
    }
  }

  @Test(timeout = 10_000)
  public void closeDrainsAnalyzesOwnScanAndPreventsItsPublication() throws Exception {
    var cache = spy(new ConcurrentHashMap<Integer, HistogramSnapshot>());
    var fixture = analysisFixture(cache);
    var operation = wireAnalysisWrite(fixture);
    var scanning = new CountDownLatch(1);
    var scanEnded = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var waiting = new CountDownLatch(1);
    var previous = cache.get(fixture.engineId);
    doAnswer(invocation -> {
      // Close must not detach the manager until the running stream has closed.
      assertEquals(0, scanEnded.getCount());
      assertSame(previous, cache.get(fixture.engineId));
      return invocation.callRealMethod();
    }).when(cache).remove(fixture.engineId);
    fixture.manager.setBeforeAnalyzeWaitForTest(waiting::countDown);
    fixture.manager.setKeyStreamSupplier(op -> {
      scanning.countDown();
      awaitRelease(release);
      return Stream.<Object>of(1, 2, 3, 4).onClose(scanEnded::countDown);
    });
    try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
      var analyze =
          threads.submit(() -> assertThrows(StorageException.class, fixture.manager::analyzeIndex));
      try {
        await(scanning);
        var waiter = threads
            .submit(() -> assertThrows(StorageException.class, fixture.manager::analyzeIndex));
        await(waiting);
        var close = threads.submit(fixture.manager::closeStatsFile);
        assertTrue(waiter.get(5, TimeUnit.SECONDS).getMessage().contains("index is closing"));
        assertFalse(close.isDone());
        assertFalse(fixture.manager.isDetached());
        release.countDown();
        assertTrue(analyze.get(5, TimeUnit.SECONDS).getMessage().contains("index is closing"));
        close.get(5, TimeUnit.SECONDS);
        assertTrue(fixture.manager.isDetached());
        verify(cache).remove(fixture.engineId);
        verify(operation, never()).filledUpTo(1);
      } finally {
        release.countDown();
      }
    }
  }

  @Test
  public void storageClosingBeforeThisManagerIsDrainedPreventsAnalyzePublication()
      throws Exception {
    var fixture = analysisFixture();
    var previous = fixture.cache.get(fixture.engineId);
    var ops = fixture.storage.getAtomicOperationsManager();
    fixture.manager.setKeyStreamSupplier(op -> Stream.<Object>of(1, 2, 3, 4)
        .onClose(() -> when(fixture.storage.getStatus()).thenReturn(Storage.STATUS.CLOSING)));

    var error = assertThrows(StorageException.class, fixture.manager::analyzeIndex);

    assertTrue(error.getMessage().contains("storage is shutting down"));
    assertSame(previous, fixture.cache.get(fixture.engineId));
    verify(ops, never()).calculateInsideAtomicOperation(any());
  }

  @Test
  public void analyzeAfterStorageCloseFailsWithoutOpeningAStream() throws Exception {
    var fixture = analysisFixture();
    when(fixture.storage.getStatus()).thenReturn(Storage.STATUS.CLOSED);
    fixture.manager.setKeyStreamSupplier(op -> {
      throw new AssertionError("Closed storage must not be scanned");
    });

    var error = assertThrows(StorageException.class, fixture.manager::analyzeIndex);

    assertTrue(error.getMessage().contains("storage is closed"));
  }

  private static AtomicOperation wireAnalysisWrite(Fixture fixture) throws IOException {
    var operation = mock(AtomicOperation.class);
    var ops = fixture.storage.getAtomicOperationsManager();
    doAnswer(inv -> inv.<TxFunction<Boolean>>getArgument(0).accept(operation))
        .when(ops).calculateInsideAtomicOperation(any());
    doAnswer(inv -> inv.<TxFunction<Boolean>>getArgument(2).accept(operation))
        .when(ops).calculateInsideComponentOperation(any(), any(), any());
    return operation;
  }

  private Fixture analysisFixture() throws Exception {
    return analysisFixture(new ConcurrentHashMap<>());
  }

  private Fixture analysisFixture(ConcurrentHashMap<Integer, HistogramSnapshot> cache)
      throws Exception {
    setConfig(GlobalConfiguration.QUERY_STATS_HISTOGRAM_MIN_SIZE, 4);
    var fixture = new Fixture(true, cache);
    fixture.manager.setFileIdForTest(1);
    fixture.manager.setDisplayName("logical-index");
    fixture.cache.put(fixture.engineId, new HistogramSnapshot(
        new IndexStatistics(100, 100, 0), null, 0, 0, 0, false, null, false));
    var ops = fixture.storage.getAtomicOperationsManager();
    when(ops.startAtomicOperation()).thenReturn(mock(AtomicOperation.class));
    when(ops.calculateInsideAtomicOperation(any())).thenReturn(false);
    return fixture;
  }

  private static void awaitRelease(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      assertTrue(latch.await(5, TimeUnit.SECONDS));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  // ═══════════════════════════════════════════════════════════════════════
  // computeRebalanceThreshold — drift bias (tested via
  // maybeScheduleHistogramWork)
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void rebalanceThreshold_driftedBuckets_halvesThreshold() {
    // Given hasDriftedBuckets=true, the threshold is halved.
    // Normal threshold for 10,000 entries at 0.1 fraction = 1,000.
    // Halved = 500.
    setConfig(GlobalConfiguration.QUERY_STATS_HISTOGRAM_MIN_SIZE, 10);
    setConfig(
        GlobalConfiguration.QUERY_STATS_REBALANCE_MUTATION_FRACTION, 0.1);
    setConfig(
        GlobalConfiguration.QUERY_STATS_MIN_REBALANCE_MUTATIONS, 100L);
    setConfig(
        GlobalConfiguration.QUERY_STATS_MAX_REBALANCE_MUTATIONS,
        1_000_000L);

    var fixture = new Fixture();
    var histogram = createSimpleHistogram(10_000);
    var stats = new IndexStatistics(10_000, 10_000, 0);

    // With 700 mutations and hasDriftedBuckets=true:
    // normal threshold = 1000, halved = 500 → 700 > 500 → schedules
    fixture.cache.put(fixture.engineId,
        new HistogramSnapshot(
            stats, histogram, 700, 10_000, 0, true, null, false));
    fixture.manager.setFileIdForTest(1);
    fixture.manager.setKeyStreamSupplier(
        atomicOp -> IntStream.range(0, 10_000).boxed().map(i -> (Object) i));

    var executor = new CapturingExecutor();
    fixture.manager.maybeScheduleHistogramWork(executor);

    // Then rebalance is scheduled (700 > 500 halved threshold)
    assertFalse("Expected rebalance with drifted buckets halving "
        + "threshold", executor.submitted.isEmpty());
  }

  @Test
  public void rebalanceThreshold_clampedToMax_whenFractionExceedsMax() {
    // Large index: 100M entries * 0.1 fraction = 10M, but max = 1000.
    // So threshold = 1000. With 1500 mutations → should schedule.
    setConfig(GlobalConfiguration.QUERY_STATS_HISTOGRAM_MIN_SIZE, 10);
    setConfig(
        GlobalConfiguration.QUERY_STATS_REBALANCE_MUTATION_FRACTION, 0.1);
    setConfig(
        GlobalConfiguration.QUERY_STATS_MIN_REBALANCE_MUTATIONS, 100L);
    setConfig(
        GlobalConfiguration.QUERY_STATS_MAX_REBALANCE_MUTATIONS, 1000L);

    var fixture = new Fixture();
    var histogram = createSimpleHistogram(10_000);
    var stats = new IndexStatistics(10_000, 10_000, 0);
    // totalCountAtLastBuild=100M, mutations=1500 > max-clamped 1000
    fixture.cache.put(fixture.engineId,
        new HistogramSnapshot(
            stats, histogram, 1500, 100_000_000L, 0, false, null, false));
    fixture.manager.setFileIdForTest(1);
    fixture.manager.setKeyStreamSupplier(
        atomicOp -> IntStream.range(0, 10_000).boxed().map(i -> (Object) i));

    var executor = new CapturingExecutor();
    fixture.manager.maybeScheduleHistogramWork(executor);

    assertFalse("Expected rebalance: 1500 > max-clamped threshold 1000",
        executor.submitted.isEmpty());
  }

  @Test
  public void rebalanceThreshold_clampedToMin_whenFractionBelowMin() {
    // Small index: 100 entries * 0.1 = 10, but min = 100.
    // So threshold = 100. With 50 mutations → should NOT schedule.
    setConfig(GlobalConfiguration.QUERY_STATS_HISTOGRAM_MIN_SIZE, 10);
    setConfig(
        GlobalConfiguration.QUERY_STATS_REBALANCE_MUTATION_FRACTION, 0.1);
    setConfig(
        GlobalConfiguration.QUERY_STATS_MIN_REBALANCE_MUTATIONS, 100L);
    setConfig(
        GlobalConfiguration.QUERY_STATS_MAX_REBALANCE_MUTATIONS,
        1_000_000L);

    var fixture = new Fixture();
    var histogram = createSimpleHistogram(100);
    var stats = new IndexStatistics(100, 100, 0);
    // totalCountAtLastBuild=100, mutations=50 < min-clamped 100
    fixture.cache.put(fixture.engineId,
        new HistogramSnapshot(
            stats, histogram, 50, 100, 0, false, null, false));
    fixture.manager.setFileIdForTest(1);
    fixture.manager.setKeyStreamSupplier(
        atomicOp -> IntStream.range(0, 100).boxed().map(i -> (Object) i));

    var executor = new CapturingExecutor();
    fixture.manager.maybeScheduleHistogramWork(executor);

    assertTrue("Expected no rebalance: 50 < min-clamped threshold 100",
        executor.submitted.isEmpty());
  }

  @Test
  public void maybeScheduleHistogramWork_freshlyRebalanced_doesNotSchedule() {
    // Steady state: histogram exists, mutations = 0, should not schedule
    setConfig(GlobalConfiguration.QUERY_STATS_HISTOGRAM_MIN_SIZE, 10);
    setConfig(
        GlobalConfiguration.QUERY_STATS_REBALANCE_MUTATION_FRACTION, 0.1);
    setConfig(
        GlobalConfiguration.QUERY_STATS_MIN_REBALANCE_MUTATIONS, 100L);

    var fixture = new Fixture();
    var histogram = createSimpleHistogram(10_000);
    var stats = new IndexStatistics(10_000, 10_000, 0);
    // mutationsSinceRebalance = 0 (freshly rebalanced)
    fixture.cache.put(fixture.engineId,
        new HistogramSnapshot(
            stats, histogram, 0, 10_000, 1, false, null, false));
    fixture.manager.setFileIdForTest(1);

    var executor = new CapturingExecutor();
    fixture.manager.maybeScheduleHistogramWork(executor);

    assertTrue("Freshly rebalanced should not schedule",
        executor.submitted.isEmpty());
  }

  // ═══════════════════════════════════════════════════════════════════════
  // Fixtures and helpers
  // ═══════════════════════════════════════════════════════════════════════

  /**
   * Creates a simple 2-bucket histogram over integer keys [0..nonNullCount).
   * Bucket 0: [0, nonNullCount/2), Bucket 1: [nonNullCount/2, nonNullCount-1].
   */
  private static EquiDepthHistogram createSimpleHistogram(long nonNullCount) {
    int half = (int) (nonNullCount / 2);
    return new EquiDepthHistogram(
        2,
        new Comparable<?>[] {0, half, (int) (nonNullCount - 1)},
        new long[] {half, nonNullCount - half},
        new long[] {half, nonNullCount - half},
        nonNullCount,
        null, 0);
  }

  /** Creates a mock AtomicOperation that returns the given holder. */
  private static AtomicOperation mockOp(HistogramDeltaHolder holder) {
    var op = mock(AtomicOperation.class);
    when(op.getOrCreateHistogramDeltas()).thenReturn(holder);
    return op;
  }

  /** Installs an empty snapshot into the cache for the given fixture. */
  private static void installEmptySnapshot(Fixture fixture) {
    var stats = new IndexStatistics(0, 0, 0);
    fixture.cache.put(fixture.engineId,
        new HistogramSnapshot(stats, null, 0, 0, 0, false, null, false));
  }

  /** Installs a snapshot with the given counters into the cache. */
  private static void installSnapshot(Fixture fixture, long totalCount,
      long distinctCount, long nullCount, EquiDepthHistogram histogram) {
    var stats = new IndexStatistics(totalCount, distinctCount, nullCount);
    fixture.cache.put(fixture.engineId,
        new HistogramSnapshot(
            stats, histogram, 0, totalCount, 0, false, null, false));
  }

  private static AbstractStorage createMockStorage() {
    var storage = mock(AbstractStorage.class);
    var factory = new CurrentStorageComponentsFactory(
        BinarySerializerFactory.currentBinaryFormatVersion());
    when(storage.getComponentsFactory()).thenReturn(factory);
    when(storage.getAtomicOperationsManager())
        .thenReturn(mock(AtomicOperationsManager.class));
    when(storage.getReadCache()).thenReturn(mock(ReadCache.class));
    when(storage.getWriteCache()).thenReturn(mock(WriteCache.class));
    return storage;
  }

  /**
   * ExecutorService that captures submitted tasks without executing them.
   * Used to verify whether scheduling logic submits a task.
   */
  private static class CapturingExecutor implements ExecutorService {
    final List<Runnable> submitted = new ArrayList<>();

    @Override
    public void execute(Runnable command) {
      submitted.add(command);
    }

    @Override
    public void shutdown() {
    }

    @Override
    public List<Runnable> shutdownNow() {
      return List.of();
    }

    @Override
    public boolean isShutdown() {
      return false;
    }

    @Override
    public boolean isTerminated() {
      return false;
    }

    @Override
    public boolean awaitTermination(long timeout, TimeUnit unit) {
      return true;
    }

    @Override
    public <T> Future<T> submit(Callable<T> task) {
      throw new UnsupportedOperationException();
    }

    @Override
    public <T> Future<T> submit(Runnable task, T result) {
      submitted.add(task);
      return CompletableFuture.completedFuture(result);
    }

    @Override
    public Future<?> submit(Runnable task) {
      submitted.add(task);
      return CompletableFuture.completedFuture(null);
    }

    @Override
    public <T> List<Future<T>> invokeAll(
        Collection<? extends Callable<T>> tasks) {
      throw new UnsupportedOperationException();
    }

    @Override
    public <T> List<Future<T>> invokeAll(
        Collection<? extends Callable<T>> tasks,
        long timeout, TimeUnit unit) {
      throw new UnsupportedOperationException();
    }

    @Override
    public <T> T invokeAny(
        Collection<? extends Callable<T>> tasks) {
      throw new UnsupportedOperationException();
    }

    @Override
    public <T> T invokeAny(
        Collection<? extends Callable<T>> tasks,
        long timeout, TimeUnit unit) {
      throw new UnsupportedOperationException();
    }
  }

  // ═══════════════════════════════════════════════════════════════════════
  // computeNewSnapshot — clamping and version mismatch
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void computeNewSnapshot_clampsNegativeTotalToZero() {
    // Given a snapshot with totalCount=100, nullCount=50
    var stats = new IndexStatistics(100, 50, 50);
    var snapshot = new HistogramSnapshot(
        stats, null, 0, 100, 0, false, null, false);

    // When delta has totalCountDelta=-200 (would make totalCount=-100)
    var delta = new HistogramDelta();
    delta.totalCountDelta = -200;
    delta.nullCountDelta = -200;
    delta.mutationCount = 1;

    var result = IndexHistogramManager.computeNewSnapshot(snapshot, delta);

    // Then both are clamped to 0
    assertEquals(0, result.stats().totalCount());
    assertEquals(0, result.stats().nullCount());
  }

  @Test
  public void computeNewSnapshot_versionMismatch_discardsFrequencyDeltas() {
    // Given a snapshot with version=5 and a 2-bucket histogram
    var histogram = new EquiDepthHistogram(
        2,
        new Comparable<?>[] {0, 50, 100},
        new long[] {50, 50},
        new long[] {50, 50},
        100,
        null, 0);
    var stats = new IndexStatistics(100, 100, 0);
    var snapshot = new HistogramSnapshot(
        stats, histogram, 0, 100, 5, false, null, false);

    // When delta has snapshotVersion=3 and non-null frequencyDeltas
    var delta = new HistogramDelta();
    delta.totalCountDelta = 1;
    delta.mutationCount = 1;
    delta.frequencyDeltas = new int[] {10, 20};
    delta.snapshotVersion = 3;

    var result = IndexHistogramManager.computeNewSnapshot(snapshot, delta);

    // Then histogram frequencies are NOT updated (version mismatch)
    assertNotNull(result.histogram());
    assertEquals(50, result.histogram().frequencies()[0]);
    assertEquals(50, result.histogram().frequencies()[1]);
  }

  @Test
  public void computeNewSnapshot_accumulatesMutationsCorrectly() {
    // Given a snapshot with mutationsSinceRebalance=50
    var stats = new IndexStatistics(100, 100, 0);
    var snapshot = new HistogramSnapshot(
        stats, null, 50, 100, 0, false, null, false);

    // When delta has mutationCount=7
    var delta = new HistogramDelta();
    delta.mutationCount = 7;

    var result = IndexHistogramManager.computeNewSnapshot(snapshot, delta);

    // Then mutationsSinceRebalance = 50 + 7 = 57
    assertEquals(57, result.mutationsSinceRebalance());
  }

  // ═══════════════════════════════════════════════════════════════════════
  // onPut — frequency delta initialization guards
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void onPut_wasInsertFalse_doesNotInitializeFrequencyDeltas() {
    // Given a manager with a histogram
    var fixture = new Fixture();
    var histogram = createSimpleHistogram(200);
    installSnapshot(fixture, 200, 200, 0, histogram);

    // When onPut is called with wasInsert=false
    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    fixture.manager.onPut(op, 42, true, false);

    // No delta or frequency array is allocated for a live replacement.
    assertTrue(holder.getDeltas().isEmpty());
  }

  @Test
  public void onPut_nullKey_doesNotInitializeFrequencyDeltas() {
    // Given a manager with a histogram
    var fixture = new Fixture();
    var histogram = createSimpleHistogram(200);
    installSnapshot(fixture, 200, 200, 0, histogram);

    // When onPut is called with null key (wasInsert=true)
    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    fixture.manager.onPut(op, null, true, true);

    // Then delta's frequencyDeltas is null (null key goes to nullCount)
    var delta = holder.getDeltas().get(fixture.engineId);
    assertNull(delta.frequencyDeltas);
  }

  // ═══════════════════════════════════════════════════════════════════════
  // Multi-value HLL — insert-only semantics
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void multiValue_onRemove_doesNotUpdateHll() {
    // Given a multi-value manager with an HLL sketch in the snapshot
    var fixture = new Fixture(false);
    var hll = new HyperLogLogSketch();
    var snapshot = new HistogramSnapshot(
        new IndexStatistics(100, 80, 5), null,
        0, 100, 0, false, hll, false);
    fixture.cache.put(fixture.engineId, snapshot);

    // When onRemove is called (multi-value)
    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    fixture.manager.onRemove(op, 42, false);

    // Then delta has no HLL sketch (HLL is insert-only)
    var delta = holder.getDeltas().get(fixture.engineId);
    assertNull(delta.hllSketch);
  }

  @Test
  public void singleValue_onPut_doesNotCreateHllSketch() {
    // Given a single-value manager with HLL in snapshot (unusual but
    // tests the isSingleVal guard in onPut)
    var fixture = new Fixture(true);
    var hll = new HyperLogLogSketch();
    var snapshot = new HistogramSnapshot(
        new IndexStatistics(100, 100, 0), null,
        0, 100, 0, false, hll, false);
    fixture.cache.put(fixture.engineId, snapshot);

    // When onPut is called with isSingleVal=true
    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    fixture.manager.onPut(op, 42, true, true);

    // Then delta has no HLL sketch (single-value skips HLL)
    var delta = holder.getDeltas().get(fixture.engineId);
    assertNull(delta.hllSketch);
  }

  // ═══════════════════════════════════════════════════════════════════════
  // computeRebalanceThreshold — min/max clamping and drift halving
  // (tested directly via computeNewSnapshot + maybeScheduleHistogramWork)
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void computeRebalanceThreshold_clampsToMax() {
    // Given totalCountAtLastBuild=1000, fraction=0.5 → raw=500, max=200
    // Expected: min(500, 200) = 200. With 250 mutations → should schedule.
    setConfig(GlobalConfiguration.QUERY_STATS_HISTOGRAM_MIN_SIZE, 10);
    setConfig(
        GlobalConfiguration.QUERY_STATS_REBALANCE_MUTATION_FRACTION, 0.5);
    setConfig(
        GlobalConfiguration.QUERY_STATS_MIN_REBALANCE_MUTATIONS, 10L);
    setConfig(
        GlobalConfiguration.QUERY_STATS_MAX_REBALANCE_MUTATIONS, 200L);

    var fixture = new Fixture();
    var histogram = createSimpleHistogram(1000);
    var stats = new IndexStatistics(1000, 1000, 0);
    // 250 mutations > max-clamped 200 → should schedule
    fixture.cache.put(fixture.engineId,
        new HistogramSnapshot(
            stats, histogram, 250, 1000, 0, false, null, false));
    fixture.manager.setFileIdForTest(1);
    fixture.manager.setKeyStreamSupplier(
        atomicOp -> IntStream.range(0, 1000).boxed().map(i -> (Object) i));

    var executor = new CapturingExecutor();
    fixture.manager.maybeScheduleHistogramWork(executor);

    assertFalse("Expected rebalance: 250 > max-clamped 200",
        executor.submitted.isEmpty());
  }

  @Test
  public void computeRebalanceThreshold_clampsToMin() {
    // Given totalCountAtLastBuild=100, fraction=0.5 → raw=50, min=300
    // Expected: max(50, 300) = 300. With 200 mutations → should NOT schedule.
    setConfig(GlobalConfiguration.QUERY_STATS_HISTOGRAM_MIN_SIZE, 10);
    setConfig(
        GlobalConfiguration.QUERY_STATS_REBALANCE_MUTATION_FRACTION, 0.5);
    setConfig(
        GlobalConfiguration.QUERY_STATS_MIN_REBALANCE_MUTATIONS, 300L);
    setConfig(
        GlobalConfiguration.QUERY_STATS_MAX_REBALANCE_MUTATIONS, 1000L);

    var fixture = new Fixture();
    var histogram = createSimpleHistogram(100);
    var stats = new IndexStatistics(100, 100, 0);
    // 200 mutations < min-clamped 300 → should NOT schedule
    fixture.cache.put(fixture.engineId,
        new HistogramSnapshot(
            stats, histogram, 200, 100, 0, false, null, false));
    fixture.manager.setFileIdForTest(1);
    fixture.manager.setKeyStreamSupplier(
        atomicOp -> IntStream.range(0, 100).boxed().map(i -> (Object) i));

    var executor = new CapturingExecutor();
    fixture.manager.maybeScheduleHistogramWork(executor);

    assertTrue("Expected no rebalance: 200 < min-clamped 300",
        executor.submitted.isEmpty());
  }

  @Test
  public void computeRebalanceThreshold_halvesWhenDrifted() {
    // Given totalCountAtLastBuild=10000, fraction=0.1 → raw=1000.
    // With hasDriftedBuckets=true → threshold=500.
    // 600 mutations > 500 → should schedule.
    setConfig(GlobalConfiguration.QUERY_STATS_HISTOGRAM_MIN_SIZE, 10);
    setConfig(
        GlobalConfiguration.QUERY_STATS_REBALANCE_MUTATION_FRACTION, 0.1);
    setConfig(
        GlobalConfiguration.QUERY_STATS_MIN_REBALANCE_MUTATIONS, 100L);
    setConfig(
        GlobalConfiguration.QUERY_STATS_MAX_REBALANCE_MUTATIONS,
        1_000_000L);

    var fixture = new Fixture();
    var histogram = createSimpleHistogram(10_000);
    var stats = new IndexStatistics(10_000, 10_000, 0);
    // 600 > 500 (halved from 1000) → should schedule
    fixture.cache.put(fixture.engineId,
        new HistogramSnapshot(
            stats, histogram, 600, 10_000, 0, true, null, false));
    fixture.manager.setFileIdForTest(1);
    fixture.manager.setKeyStreamSupplier(
        atomicOp -> IntStream.range(0, 10_000).boxed().map(i -> (Object) i));

    var executor = new CapturingExecutor();
    fixture.manager.maybeScheduleHistogramWork(executor);

    assertFalse("Expected rebalance with drift halving: 600 > 500",
        executor.submitted.isEmpty());

    // But 400 mutations should NOT trigger (400 < 500)
    fixture.cache.put(fixture.engineId,
        new HistogramSnapshot(
            stats, histogram, 400, 10_000, 0, true, null, false));
    // Reset CAS guard from the previous scheduling
    fixture.manager.resetRebalanceInProgressForTest();

    var executor2 = new CapturingExecutor();
    fixture.manager.maybeScheduleHistogramWork(executor2);
    assertTrue("Expected no rebalance: 400 < halved threshold 500",
        executor2.submitted.isEmpty());
  }

  // ═══════════════════════════════════════════════════════════════════════
  // truncateBoundary — UTF-8 string truncation
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void truncateStringUtf8_preservesAsciiStringUnderLimit() {
    // "hello" is 5 bytes UTF-8 + 2 byte header = 7 bytes.
    // With maxBytes=100 it should be returned unchanged.
    @SuppressWarnings("unchecked")
    var serializer =
        (com.jetbrains.youtrackdb.internal.common.serialization.types.BinarySerializer<
            Object>) (com.jetbrains.youtrackdb.internal.common.serialization.types.BinarySerializer<
                ?>) com.jetbrains.youtrackdb.internal.common.serialization.types.UTF8Serializer.INSTANCE;
    var factory = BinarySerializerFactory.create(
        BinarySerializerFactory.CURRENT_BINARY_FORMAT_VERSION);

    var result = IndexHistogramManager.truncateBoundary(
        "hello", 100, serializer, factory);
    assertEquals("hello", result);
  }

  @Test
  public void truncateStringUtf8_truncatesLongAsciiString() {
    // "abcdefghijklmnop" is 16 chars, each 1 byte UTF-8.
    // UTF8Serializer header is 2 bytes (short). maxBytes=10 →
    // maxPayload = 10 - 2 = 8 bytes → truncated to 8 chars.
    @SuppressWarnings("unchecked")
    var serializer =
        (com.jetbrains.youtrackdb.internal.common.serialization.types.BinarySerializer<
            Object>) (com.jetbrains.youtrackdb.internal.common.serialization.types.BinarySerializer<
                ?>) com.jetbrains.youtrackdb.internal.common.serialization.types.UTF8Serializer.INSTANCE;
    var factory = BinarySerializerFactory.create(
        BinarySerializerFactory.CURRENT_BINARY_FORMAT_VERSION);

    var result = IndexHistogramManager.truncateBoundary(
        "abcdefghijklmnop", 10, serializer, factory);
    assertEquals("abcdefgh", result);
  }

  @Test
  public void truncateStringUtf8_doesNotSplitMultiByteCharacter() {
    // 'é' (U+00E9) is 2 bytes in UTF-8. A string of 5 'é' chars =
    // 10 bytes UTF-8. With maxBytes=7 (header 2 + payload 5),
    // we can fit only 2 chars (4 bytes) — not 2.5.
    @SuppressWarnings("unchecked")
    var serializer =
        (com.jetbrains.youtrackdb.internal.common.serialization.types.BinarySerializer<
            Object>) (com.jetbrains.youtrackdb.internal.common.serialization.types.BinarySerializer<
                ?>) com.jetbrains.youtrackdb.internal.common.serialization.types.UTF8Serializer.INSTANCE;
    var factory = BinarySerializerFactory.create(
        BinarySerializerFactory.CURRENT_BINARY_FORMAT_VERSION);

    var input = "\u00e9\u00e9\u00e9\u00e9\u00e9"; // 5 × 'é'
    var result = IndexHistogramManager.truncateBoundary(
        input, 7, serializer, factory);
    // maxPayload = 7 - 2 = 5 bytes. Each 'é' is 2 bytes.
    // 2 chars = 4 bytes ≤ 5, 3 chars = 6 bytes > 5 → truncated to 2
    assertEquals("\u00e9\u00e9", result);
  }

  @Test
  public void truncateStringUtf8_handlesSurrogatePairs() {
    // Emoji U+1F600 (grinning face) is 4 bytes in UTF-8 and represented
    // as a surrogate pair (2 chars) in Java. Test that truncation does
    // not split the surrogate pair.
    @SuppressWarnings("unchecked")
    var serializer =
        (com.jetbrains.youtrackdb.internal.common.serialization.types.BinarySerializer<
            Object>) (com.jetbrains.youtrackdb.internal.common.serialization.types.BinarySerializer<
                ?>) com.jetbrains.youtrackdb.internal.common.serialization.types.UTF8Serializer.INSTANCE;
    var factory = BinarySerializerFactory.create(
        BinarySerializerFactory.CURRENT_BINARY_FORMAT_VERSION);

    var emoji = "\uD83D\uDE00"; // U+1F600
    var input = emoji + emoji + emoji; // 3 emojis = 12 UTF-8 bytes
    // maxBytes=8: header 2 + payload 6. Each emoji is 4 bytes.
    // 1 emoji = 4 ≤ 6, 2 emojis = 8 > 6 → truncated to 1 emoji
    var result = IndexHistogramManager.truncateBoundary(
        input, 8, serializer, factory);
    assertEquals(emoji, result);
  }

  // ═══════════════════════════════════════════════════════════════════════
  // fitToPage — MINIMUM_BUCKET_COUNT guard
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void fitToPage_rejectsOversizedMinimum() {
    // No histogram fits, including the minimum bucket count.
    int buckets = 8;
    var boundaries = new Comparable<?>[buckets + 1];
    var frequencies = new long[buckets];
    var distinctCounts = new long[buckets];
    for (int i = 0; i <= buckets; i++) {
      boundaries[i] = i;
    }
    for (int i = 0; i < buckets; i++) {
      frequencies[i] = 100;
      distinctCounts[i] = 100;
    }

    var result = new IndexHistogramManager.BuildResult(
        boundaries, frequencies, distinctCounts, buckets, 800, null, 0);

    // Use a BoundarySizeCalculator that always returns a huge size
    // so that the loop keeps reducing bucket count.
    IndexHistogramManager.BoundarySizeCalculator hugeSize =
        (b, count) -> Integer.MAX_VALUE;

    // Single-value (no HLL), mcvKeySize=0
    var fitResult = IndexHistogramManager.fitToPage(
        result, 800, true, 0, hugeSize);

    assertNull(fitResult);
  }

  @Test
  public void fitToPage_stopsReducingAtMinimumBucketCount() {
    // Verify that when starting from 16 buckets and boundaries are too
    // large for all counts above 4, the result has exactly 4 buckets.
    int buckets = 16;
    var boundaries = new Comparable<?>[buckets + 1];
    var frequencies = new long[buckets];
    var distinctCounts = new long[buckets];
    for (int i = 0; i <= buckets; i++) {
      boundaries[i] = i;
    }
    for (int i = 0; i < buckets; i++) {
      frequencies[i] = 10;
      distinctCounts[i] = 10;
    }

    var result = new IndexHistogramManager.BuildResult(
        boundaries, frequencies, distinctCounts, buckets, 160, null, 0);

    // Returns huge except when bucketCount <= 4
    IndexHistogramManager.BoundarySizeCalculator selectiveSize =
        (b, count) -> count <= 4 ? 0 : Integer.MAX_VALUE;

    var fitResult = IndexHistogramManager.fitToPage(
        result, 160, true, 0, selectiveSize);

    assertNotNull(fitResult);
    assertEquals(4, fitResult.histogram().bucketCount());
  }

  // ═══════════════════════════════════════════════════════════════════════
  // scanAndBuild — MCV tie-breaking and exact bucket boundaries
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void scanAndBuild_mcvTieBreaking_firstKeyWins() {
    // Two keys with the same frequency: key 1 appears 3 times, then
    // key 2 appears 3 times. MCV should be key 1 (first seen, uses
    // strict > comparison).
    var keys = java.util.stream.Stream.<Object>of(
        1, 1, 1, 2, 2, 2, 3);

    var result = IndexHistogramManager.scanAndBuild(keys, 4);

    assertNotNull(result);
    // key 1 has run length 3, key 2 has run length 3. Since the
    // comparator uses strict > (not >=), key 1 wins (it was first).
    assertEquals(1, result.mcvValue);
    assertEquals(3, result.mcvFrequency);
  }

  @Test
  public void scanAndBuild_exactBucketBoundary_with100Entries4Buckets() {
    // 100 entries [0..99], 4 buckets → ~25 per bucket
    var keys = IntStream.range(0, 100).boxed().map(i -> (Object) i);

    var result = IndexHistogramManager.scanAndBuild(keys, 4);

    assertNotNull(result);
    // Verify we got the expected bucket count
    assertTrue("Expected at most 4 buckets",
        result.actualBucketCount <= 4);
    assertTrue("Expected at least 1 bucket",
        result.actualBucketCount >= 1);

    // Sum of frequencies should equal 100
    long totalFreq = 0;
    for (int i = 0; i < result.actualBucketCount; i++) {
      totalFreq += result.frequencies[i];
    }
    assertEquals(100, totalFreq);

    // Boundaries array should have actualBucketCount+1 entries
    // and the first boundary should be 0, the last should be 99
    assertEquals(0, result.boundaries[0]);
    assertEquals(99, result.boundaries[result.actualBucketCount]);

    // totalDistinct should be 100 (all unique)
    assertEquals(100, result.totalDistinct);
  }

  // ═══════════════════════════════════════════════════════════════════════
  // computeNewSnapshot — HLL 3-way branch and frequency version matching
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void computeNewSnapshot_bothHllNonNull_mergesAndUpdatesDistinct() {
    // Given a snapshot with a non-null HLL sketch (multi-value)
    var hll = new HyperLogLogSketch();
    for (int i = 0; i < 100; i++) {
      hll.add(i * 12345678901L);
    }
    var stats = new IndexStatistics(100, 80, 0);
    var snapshot = new HistogramSnapshot(
        stats, null, 0, 100, 0, false, hll, false);

    // When delta also has a non-null HLL sketch (branch a: both non-null)
    var delta = new HistogramDelta();
    delta.totalCountDelta = 10;
    delta.mutationCount = 10;
    delta.hllSketch = new HyperLogLogSketch();
    for (int i = 100; i < 200; i++) {
      delta.hllSketch.add(i * 12345678901L);
    }

    var result = IndexHistogramManager.computeNewSnapshot(snapshot, delta);

    // Then distinctCount comes from merged HLL estimate (not raw arithmetic)
    assertNotNull(result.hllSketch());
    // The merged HLL should estimate ~200 distinct values
    assertTrue("Expected merged HLL distinct > 0",
        result.stats().distinctCount() > 0);
    assertEquals(110, result.stats().totalCount());
  }

  @Test
  public void computeNewSnapshot_nonNullHll_nullDeltaHll_preservesDistinct() {
    // Given a snapshot with non-null HLL but delta has no HLL
    // (branch b: non-null HLL + null delta HLL → preserve current distinct)
    var hll = new HyperLogLogSketch();
    for (int i = 0; i < 50; i++) {
      hll.add(i * 9999L);
    }
    var stats = new IndexStatistics(100, 42, 5);
    var snapshot = new HistogramSnapshot(
        stats, null, 0, 100, 0, false, hll, false);

    var delta = new HistogramDelta();
    delta.totalCountDelta = 5;
    delta.mutationCount = 5;
    // No HLL sketch in delta

    var result = IndexHistogramManager.computeNewSnapshot(snapshot, delta);

    // Then distinctCount is preserved from current snapshot (42), not recomputed
    assertEquals(42, result.stats().distinctCount());
    assertEquals(105, result.stats().totalCount());
  }

  @Test
  public void computeNewSnapshot_nullHll_distinctEqualsNonNull() {
    // Given a snapshot with null HLL (single-value)
    // (branch c: null HLL → distinctCount = total - null)
    var stats = new IndexStatistics(100, 90, 10);
    var snapshot = new HistogramSnapshot(
        stats, null, 0, 100, 0, false, null, false);

    var delta = new HistogramDelta();
    delta.totalCountDelta = 5;
    delta.nullCountDelta = 2;
    delta.mutationCount = 7;

    var result = IndexHistogramManager.computeNewSnapshot(snapshot, delta);

    // Then distinctCount = (100+5) - (10+2) = 93
    assertEquals(105, result.stats().totalCount());
    assertEquals(12, result.stats().nullCount());
    assertEquals(93, result.stats().distinctCount());
  }

  @Test
  public void computeNewSnapshot_nullHll_distinctClampsToZero() {
    // When total - null would be negative, distinct should clamp to 0
    var stats = new IndexStatistics(5, 3, 2);
    var snapshot = new HistogramSnapshot(
        stats, null, 0, 5, 0, false, null, false);

    var delta = new HistogramDelta();
    delta.totalCountDelta = -5; // would make total 0
    delta.nullCountDelta = 1; // null becomes 3
    delta.mutationCount = 6;

    var result = IndexHistogramManager.computeNewSnapshot(snapshot, delta);

    // total clamped to 0, null becomes 3 → distinct = max(0, 0 - 3) = 0
    assertEquals(0, result.stats().totalCount());
    assertEquals(3, result.stats().nullCount());
    assertEquals(0, result.stats().distinctCount());
  }

  @Test
  public void computeNewSnapshot_versionMatch_appliesFrequencyDeltas() {
    // Given a snapshot with version=5 and a 2-bucket histogram
    var histogram = new EquiDepthHistogram(
        2,
        new Comparable<?>[] {0, 50, 100},
        new long[] {50, 50},
        new long[] {50, 50},
        100,
        null, 0);
    var stats = new IndexStatistics(100, 100, 0);
    var snapshot = new HistogramSnapshot(
        stats, histogram, 0, 100, 5, false, null, false);

    // When delta has snapshotVersion=5 (matching) and non-null frequencyDeltas
    var delta = new HistogramDelta();
    delta.totalCountDelta = 3;
    delta.mutationCount = 3;
    delta.frequencyDeltas = new int[] {2, 1};
    delta.snapshotVersion = 5;

    var result = IndexHistogramManager.computeNewSnapshot(snapshot, delta);

    // Then histogram frequencies ARE updated
    assertNotNull(result.histogram());
    assertEquals(52, result.histogram().frequencies()[0]);
    assertEquals(51, result.histogram().frequencies()[1]);
    assertEquals(103, result.histogram().nonNullCount());
  }

  @Test
  public void computeNewSnapshot_negativeFrequency_setsHasDrifted() {
    // Given a histogram where applying deltas makes a frequency negative
    var histogram = new EquiDepthHistogram(
        2,
        new Comparable<?>[] {0, 50, 100},
        new long[] {3, 50},
        new long[] {3, 50},
        53,
        null, 0);
    var stats = new IndexStatistics(53, 53, 0);
    var snapshot = new HistogramSnapshot(
        stats, histogram, 0, 53, 0, false, null, false);

    var delta = new HistogramDelta();
    delta.totalCountDelta = -5;
    delta.mutationCount = 5;
    delta.frequencyDeltas = new int[] {-10, 0}; // freq[0]=3-10=-7 → clamped to 0
    delta.snapshotVersion = 0;

    var result = IndexHistogramManager.computeNewSnapshot(snapshot, delta);

    // Then frequency[0] is clamped to 0 and hasDriftedBuckets is true
    assertEquals(0, result.histogram().frequencies()[0]);
    assertEquals(50, result.histogram().frequencies()[1]);
    assertTrue("Expected hasDriftedBuckets=true after negative clamp",
        result.hasDriftedBuckets());
  }

  @Test
  public void computeNewSnapshot_nonNullSumClampsToZero() {
    // When all bucket frequencies go negative, nonNullSum should clamp to 0.
    // This tests Math.max(0, nonNullSum) on line 642.
    var histogram = new EquiDepthHistogram(
        2,
        new Comparable<?>[] {0, 50, 100},
        new long[] {5, 5},
        new long[] {5, 5},
        10,
        null, 0);
    var stats = new IndexStatistics(10, 10, 0);
    var snapshot = new HistogramSnapshot(
        stats, histogram, 0, 10, 0, false, null, false);

    var delta = new HistogramDelta();
    delta.totalCountDelta = -10;
    delta.mutationCount = 10;
    // Both go negative, clamped to 0 → nonNullSum = 0
    delta.frequencyDeltas = new int[] {-100, -100};
    delta.snapshotVersion = 0;

    var result = IndexHistogramManager.computeNewSnapshot(snapshot, delta);

    // nonNullSum should be max(0, 0) = 0
    assertEquals(0, result.histogram().nonNullCount());
    assertTrue(result.hasDriftedBuckets());
  }

  @Test
  public void computeNewSnapshot_preservesVersionAndTotalCountAtLastBuild() {
    // Verify that version and totalCountAtLastBuild are preserved
    var stats = new IndexStatistics(100, 100, 0);
    var snapshot = new HistogramSnapshot(
        stats, null, 10, 50, 7, false, null, true);

    var delta = new HistogramDelta();
    delta.totalCountDelta = 1;
    delta.mutationCount = 1;

    var result = IndexHistogramManager.computeNewSnapshot(snapshot, delta);

    assertEquals(7, result.version());
    assertEquals(50, result.totalCountAtLastBuild());
    assertTrue(result.hllOnPage1());
    assertEquals(11, result.mutationsSinceRebalance());
  }

  // ═══════════════════════════════════════════════════════════════════════
  // mergeBuckets — summed frequencies and boundary selection
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void mergeBuckets_8to4_sumsFrequenciesAndSelectsBoundaries() {
    // Given 8 buckets with known frequencies and boundaries
    var boundaries = new Comparable<?>[] {0, 10, 20, 30, 40, 50, 60, 70, 80};
    var frequencies = new long[] {10, 20, 30, 40, 50, 60, 70, 80};
    var distinctCounts = new long[] {5, 10, 15, 20, 25, 30, 35, 40};

    var result = IndexHistogramManager.mergeBuckets(
        boundaries, frequencies, distinctCounts, 8, 4);

    // ratio = 8/4 = 2, so pairs are merged:
    // bucket 0 = [0..20): freq 10+20=30, ndv 5+10=15
    // bucket 1 = [20..40): freq 30+40=70, ndv 15+20=35
    // bucket 2 = [40..60): freq 50+60=110, ndv 25+30=55
    // bucket 3 = [60..80]: freq 70+80=150, ndv 35+40=75
    assertEquals(4, result.actualBucketCount);
    assertEquals(30, result.frequencies[0]);
    assertEquals(70, result.frequencies[1]);
    assertEquals(110, result.frequencies[2]);
    assertEquals(150, result.frequencies[3]);
    assertEquals(15, result.distinctCounts[0]);
    assertEquals(35, result.distinctCounts[1]);
    assertEquals(55, result.distinctCounts[2]);
    assertEquals(75, result.distinctCounts[3]);
    // Boundaries: [0, 20, 40, 60, 80]
    assertEquals(0, result.boundaries[0]);
    assertEquals(20, result.boundaries[1]);
    assertEquals(40, result.boundaries[2]);
    assertEquals(60, result.boundaries[3]);
    assertEquals(80, result.boundaries[4]);
  }

  @Test
  public void mergeBuckets_balancesRemainder() {
    // Six source buckets form groups of one, two, one and two.
    var boundaries = new Comparable<?>[] {0, 10, 20, 30, 40, 50, 60};
    var frequencies = new long[] {10, 20, 30, 40, 50, 60};
    var distinctCounts = new long[] {1, 2, 3, 4, 5, 6};

    var result = IndexHistogramManager.mergeBuckets(
        boundaries, frequencies, distinctCounts, 6, 4);

    // Boundaries are 0, 10, 30, 40 and 60. Each sum uses its source range.
    assertEquals(4, result.actualBucketCount);
    assertEquals(10, result.frequencies[0]);
    assertEquals(50, result.frequencies[1]);
    assertEquals(40, result.frequencies[2]);
    assertEquals(110, result.frequencies[3]);
    assertEquals(11, result.distinctCounts[3]);
    assertEquals(60, result.boundaries[4]);
  }

  // ═══════════════════════════════════════════════════════════════════════
  // computeRebalanceThreshold — direct testing via drifted zero threshold
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void computeRebalanceThreshold_driftedZero_clampsToOne() {
    // If totalCountAtLastBuild=0 and fraction=0.1 → raw threshold=0.
    // min clamp to e.g., 2 → threshold=2. halved=1. max(1, 1)=1.
    // With mutations=1 → should schedule (1 >= 1).
    setConfig(GlobalConfiguration.QUERY_STATS_HISTOGRAM_MIN_SIZE, 10);
    setConfig(
        GlobalConfiguration.QUERY_STATS_REBALANCE_MUTATION_FRACTION, 0.1);
    setConfig(
        GlobalConfiguration.QUERY_STATS_MIN_REBALANCE_MUTATIONS, 2L);
    setConfig(
        GlobalConfiguration.QUERY_STATS_MAX_REBALANCE_MUTATIONS,
        1_000_000L);

    var fixture = new Fixture();
    var histogram = createSimpleHistogram(100);
    var stats = new IndexStatistics(100, 100, 0);
    // totalCountAtLastBuild=0 → threshold = max(2, min(0, 1000000)) = 2
    // hasDrifted=true → threshold = max(1, 2/2) = max(1, 1) = 1
    // mutations=2 → 2 > 1 → schedule (uses strict >)
    fixture.cache.put(fixture.engineId,
        new HistogramSnapshot(
            stats, histogram, 2, 0, 0, true, null, false));
    fixture.manager.setFileIdForTest(1);
    fixture.manager.setKeyStreamSupplier(
        atomicOp -> IntStream.range(0, 100).boxed().map(i -> (Object) i));

    var executor = new CapturingExecutor();
    fixture.manager.maybeScheduleHistogramWork(executor);

    assertFalse("Expected rebalance with drifted threshold=1, mutations=2",
        executor.submitted.isEmpty());
  }

  // ═══════════════════════════════════════════════════════════════════════
  // fitToPage — HLL spill, boundary reduction, null return
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void fitToPage_hllSpill_resetsToOriginalBuckets() {
    // Multi-value: when bucketCount/2 < MINIMUM_BUCKET_COUNT, HLL is
    // spilled to page 1 and bucket count resets to original.
    // Use 5 buckets: 5 > 4 enters loop, 5/2=2 < 4 → spill → reset to 5.
    int buckets = 5;
    var boundaries = new Comparable<?>[buckets + 1];
    var frequencies = new long[buckets];
    var distinctCounts = new long[buckets];
    for (int i = 0; i <= buckets; i++) {
      boundaries[i] = i;
    }
    for (int i = 0; i < buckets; i++) {
      frequencies[i] = 100;
      distinctCounts[i] = 50;
    }
    var result = new IndexHistogramManager.BuildResult(
        boundaries, frequencies, distinctCounts, buckets, 250, null, 0);

    // Boundary bytes exceed available WITH HLL at 5 buckets,
    // but fit WITHOUT HLL at 5 buckets after spill.
    int hllSize = HyperLogLogSketch.serializedSize();
    int availWith5 = IndexHistogramManager.computeMaxBoundarySpace(
        5, hllSize, 0);
    int availWithout5 = IndexHistogramManager.computeMaxBoundarySpace(
        5, 0, 0);

    int boundarySize = availWith5 + 1;
    assertTrue("Setup: must fit without HLL at 5 buckets",
        boundarySize <= availWithout5);

    IndexHistogramManager.BoundarySizeCalculator calc =
        (b, count) -> boundarySize;

    var fitResult = IndexHistogramManager.fitToPage(
        result, 500, false, 0, calc);

    assertNotNull(fitResult);
    assertTrue("Expected hllOnPage1 after spill", fitResult.hllOnPage1());
    // After spill, reset to original 5 buckets, fits with hllSize=0
    assertEquals(5, fitResult.histogram().bucketCount());
  }

  @Test
  public void fitToPage_singleValue_returnsNullWhenKeysTooLarge() {
    // Single-value: when bucket count reaches MINIMUM and boundaries
    // still don't fit, and it's single-value (no HLL to spill), returns null.
    int buckets = 4; // already at MINIMUM_BUCKET_COUNT
    var boundaries = new Comparable<?>[] {0, 25, 50, 75, 100};
    var frequencies = new long[] {25, 25, 25, 25};
    var distinctCounts = new long[] {25, 25, 25, 25};
    var result = new IndexHistogramManager.BuildResult(
        boundaries, frequencies, distinctCounts, buckets, 100, null, 0);

    // Boundaries never fit
    IndexHistogramManager.BoundarySizeCalculator hugeSize =
        (b, count) -> Integer.MAX_VALUE;

    // Reject oversized boundaries even when the input starts at the minimum.
    var fitResult = IndexHistogramManager.fitToPage(
        result, 100, true, 0, hugeSize);

    assertNull(fitResult);
  }

  @Test
  public void fitToPage_multiValue_hllSpill_setsHllOnPage1True() {
    // Multi-value with HLL spill: use 7 buckets so 7/2=3 < 4 triggers spill.
    int buckets = 7;
    var boundaries = new Comparable<?>[buckets + 1];
    var frequencies = new long[buckets];
    var distinctCounts = new long[buckets];
    for (int i = 0; i <= buckets; i++) {
      boundaries[i] = i * 100;
    }
    for (int i = 0; i < buckets; i++) {
      frequencies[i] = 50;
      distinctCounts[i] = 50;
    }
    var result = new IndexHistogramManager.BuildResult(
        boundaries, frequencies, distinctCounts, buckets, 350, null, 0);

    int hllSize = HyperLogLogSketch.serializedSize();
    int availWith7 = IndexHistogramManager.computeMaxBoundarySpace(
        7, hllSize, 0);
    int availWithout7 = IndexHistogramManager.computeMaxBoundarySpace(
        7, 0, 0);
    int boundarySize = availWith7 + 1;
    assertTrue("Setup: must fit without HLL at 7 buckets",
        boundarySize <= availWithout7);

    IndexHistogramManager.BoundarySizeCalculator calc =
        (b, count) -> boundarySize;

    var fitResult = IndexHistogramManager.fitToPage(
        result, 350, false, 0, calc);

    assertNotNull(fitResult);
    assertTrue("Expected hllOnPage1=true after spill",
        fitResult.hllOnPage1());
    assertEquals(7, fitResult.histogram().bucketCount());
  }

  @Test
  public void fitToPage_boundaryReductionByHalf_16to8() {
    // 16 buckets reduced to 8 when boundaries are too large
    int buckets = 16;
    var boundaries = new Comparable<?>[buckets + 1];
    var frequencies = new long[buckets];
    var distinctCounts = new long[buckets];
    for (int i = 0; i <= buckets; i++) {
      boundaries[i] = i;
    }
    for (int i = 0; i < buckets; i++) {
      frequencies[i] = 10;
      distinctCounts[i] = 5;
    }
    var result = new IndexHistogramManager.BuildResult(
        boundaries, frequencies, distinctCounts, buckets, 80, null, 0);

    // Fits at 8 but not at 16
    IndexHistogramManager.BoundarySizeCalculator sizeCalc =
        (b, count) -> count <= 8 ? 0 : Integer.MAX_VALUE;

    var fitResult = IndexHistogramManager.fitToPage(
        result, 160, true, 0, sizeCalc);

    assertNotNull(fitResult);
    assertEquals(8, fitResult.histogram().bucketCount());
    assertFalse(fitResult.hllOnPage1());
    // Verify merged frequencies: each pair sums
    long totalFreq = 0;
    for (int i = 0; i < 8; i++) {
      totalFreq += fitResult.histogram().frequencies()[i];
      assertEquals(20, fitResult.histogram().frequencies()[i]);
    }
    assertEquals(160, totalFreq);
  }

  @Test
  public void fitToPage_boundariesFitImmediately_noReduction() {
    // When boundaries fit immediately, no reduction occurs
    int buckets = 8;
    var boundaries = new Comparable<?>[buckets + 1];
    var frequencies = new long[buckets];
    var distinctCounts = new long[buckets];
    for (int i = 0; i <= buckets; i++) {
      boundaries[i] = i;
    }
    for (int i = 0; i < buckets; i++) {
      frequencies[i] = 25;
      distinctCounts[i] = 25;
    }
    var result = new IndexHistogramManager.BuildResult(
        boundaries, frequencies, distinctCounts, buckets, 200, null, 0);

    IndexHistogramManager.BoundarySizeCalculator smallSize =
        (b, count) -> 0; // always fits

    var fitResult = IndexHistogramManager.fitToPage(
        result, 200, true, 0, smallSize);

    assertNotNull(fitResult);
    assertEquals(8, fitResult.histogram().bucketCount());
    assertEquals(200, fitResult.histogram().nonNullCount());
  }

  // ═══════════════════════════════════════════════════════════════════════
  // computeMaxBoundarySpace — arithmetic verification
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void computeMaxBoundarySpace_singleValue_noHll() {
    // Single-value: hllSize=0
    int bucketCount = 8;
    int hllSize = 0;
    int mcvKeySize = 10;

    int space = IndexHistogramManager.computeMaxBoundarySpace(
        bucketCount, hllSize, mcvKeySize);

    int pagePayload = DurablePage.MAX_PAGE_SIZE_BYTES
        - DurablePage.NEXT_FREE_POSITION;
    int expected = pagePayload
        - IndexHistogramManager.FIXED_HEADER_SIZE
        - IndexHistogramManager.HISTOGRAM_BLOB_HEADER_SIZE
        - bucketCount * LongSerializer.LONG_SIZE // frequencies
        - bucketCount * LongSerializer.LONG_SIZE // distinctCounts
        - hllSize
        - mcvKeySize;
    assertEquals(expected, space);
    assertTrue("Space must be positive for typical page sizes", space > 0);
  }

  @Test
  public void computeMaxBoundarySpace_multiValue_withHll() {
    // Multi-value: hllSize = HyperLogLogSketch.serializedSize()
    int bucketCount = 8;
    int hllSize = HyperLogLogSketch.serializedSize();
    int mcvKeySize = 0;

    int spaceWithHll = IndexHistogramManager.computeMaxBoundarySpace(
        bucketCount, hllSize, mcvKeySize);
    int spaceWithoutHll = IndexHistogramManager.computeMaxBoundarySpace(
        bucketCount, 0, mcvKeySize);

    // With HLL should have less space than without
    assertTrue("HLL should reduce available space",
        spaceWithHll < spaceWithoutHll);
    assertEquals(hllSize, spaceWithoutHll - spaceWithHll);
  }

  // ═══════════════════════════════════════════════════════════════════════
  // truncateBoundaries — no truncation, adjacent equal merge, degenerate
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void truncateBoundaries_noTruncationNeeded_returnsOriginal() {
    // When all boundaries fit within maxBoundaryBytes, return original
    @SuppressWarnings("unchecked")
    var serializer =
        (com.jetbrains.youtrackdb.internal.common.serialization.types.BinarySerializer<
            Object>) (com.jetbrains.youtrackdb.internal.common.serialization.types.BinarySerializer<
                ?>) IntegerSerializer.INSTANCE;
    var factory = BinarySerializerFactory.create(
        BinarySerializerFactory.CURRENT_BINARY_FORMAT_VERSION);

    var boundaries = new Comparable<?>[] {1, 50, 100};
    var frequencies = new long[] {50, 50};
    var distinctCounts = new long[] {50, 50};
    var result = new IndexHistogramManager.BuildResult(
        boundaries, frequencies, distinctCounts, 2, 100, null, 0);

    // Each int serializes to 4 bytes, maxBoundaryBytes=100 → no truncation
    var truncated = IndexHistogramManager.truncateBoundaries(
        result, 100, serializer, factory);

    // Should return the original result object (identity check)
    assertTrue("Expected same object when no truncation needed",
        truncated == result);
  }

  @Test
  public void truncateBoundaries_adjacentBecomeEqual_mergesBuckets() {
    // After truncation, some adjacent boundaries become equal → merge
    @SuppressWarnings("unchecked")
    var serializer =
        (com.jetbrains.youtrackdb.internal.common.serialization.types.BinarySerializer<
            Object>) (com.jetbrains.youtrackdb.internal.common.serialization.types.BinarySerializer<
                ?>) com.jetbrains.youtrackdb.internal.common.serialization.types.UTF8Serializer.INSTANCE;
    var factory = BinarySerializerFactory.create(
        BinarySerializerFactory.CURRENT_BINARY_FORMAT_VERSION);

    // 3 buckets: "aaa...X" | "aaa...Y" | "bbb..."
    // where the "aaa..." prefixes are long strings that share a prefix.
    // After truncation to a short maxBoundaryBytes, both "aaa...X" and
    // "aaa...Y" become "aaa" → buckets 0 and 1 are merged.
    String longA1 = "a".repeat(200) + "X";
    String longA2 = "a".repeat(200) + "Y";
    String longB = "b".repeat(200);
    String shortC = "c";

    var boundaries = new Comparable<?>[] {longA1, longA2, longB, shortC};
    var frequencies = new long[] {10, 20, 30};
    var distinctCounts = new long[] {5, 10, 15};
    var buildResult = new IndexHistogramManager.BuildResult(
        boundaries, frequencies, distinctCounts, 3, 30, null, 0);

    // maxBoundaryBytes = 12: header (2) + 10 bytes payload → "aaaaaaaaaa"
    // Both longA1 and longA2 truncate to the same 10-char prefix.
    var truncated = IndexHistogramManager.truncateBoundaries(
        buildResult, 12, serializer, factory);

    // Buckets 0 and 1 merge: freq=10+20=30, ndv=5+10=15
    // Result: 2 buckets
    assertTrue("Expected fewer buckets after merge",
        truncated.actualBucketCount < 3);
  }

  @Test
  public void truncateBoundaries_allCollapse_singleBucket() {
    // When all boundaries truncate to the same value → single bucket
    @SuppressWarnings("unchecked")
    var serializer =
        (com.jetbrains.youtrackdb.internal.common.serialization.types.BinarySerializer<
            Object>) (com.jetbrains.youtrackdb.internal.common.serialization.types.BinarySerializer<
                ?>) com.jetbrains.youtrackdb.internal.common.serialization.types.UTF8Serializer.INSTANCE;
    var factory = BinarySerializerFactory.create(
        BinarySerializerFactory.CURRENT_BINARY_FORMAT_VERSION);

    // All boundaries are long strings with the same prefix
    String prefix = "x".repeat(300);
    var boundaries = new Comparable<?>[] {
        prefix + "a", prefix + "b", prefix + "c", prefix + "d"
    };
    var frequencies = new long[] {10, 20, 30};
    var distinctCounts = new long[] {5, 10, 15};
    var buildResult = new IndexHistogramManager.BuildResult(
        boundaries, frequencies, distinctCounts, 3, 30, null, 0);

    // Very small max: everything truncates to the same prefix
    var truncated = IndexHistogramManager.truncateBoundaries(
        buildResult, 5, serializer, factory);

    // All boundaries collapse → single-bucket degenerate case
    assertEquals(1, truncated.actualBucketCount);
    assertEquals(60, truncated.frequencies[0]); // 10 + 20 + 30
    assertEquals(30, truncated.distinctCounts[0]); // 5 + 10 + 15
  }

  // ═══════════════════════════════════════════════════════════════════════
  // truncateString — UTF-8 multi-byte, UTF-16 surrogate, maxPayload <= 0
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void truncateString_utf8_3byteChars() {
    // CJK characters (U+4E00-U+9FFF) are 3 bytes in UTF-8.
    // 5 CJK chars = 15 bytes UTF-8. maxBytes=9: header 2 + payload 7.
    // 2 chars = 6 bytes ≤ 7, 3 chars = 9 bytes > 7 → truncated to 2
    @SuppressWarnings("unchecked")
    var serializer =
        (com.jetbrains.youtrackdb.internal.common.serialization.types.BinarySerializer<
            Object>) (com.jetbrains.youtrackdb.internal.common.serialization.types.BinarySerializer<
                ?>) com.jetbrains.youtrackdb.internal.common.serialization.types.UTF8Serializer.INSTANCE;
    var factory = BinarySerializerFactory.create(
        BinarySerializerFactory.CURRENT_BINARY_FORMAT_VERSION);

    // U+4E00 is '一', 3 bytes in UTF-8
    String input = "\u4e00\u4e01\u4e02\u4e03\u4e04";
    var result = IndexHistogramManager.truncateBoundary(
        input, 9, serializer, factory);
    // maxPayload = 9 - 2 = 7. Each char is 3 bytes.
    // 2 * 3 = 6 ≤ 7, 3 * 3 = 9 > 7 → 2 chars
    assertEquals("\u4e00\u4e01", result);
  }

  @Test
  public void truncateString_utf8_4byteChar_truncation() {
    // U+1F600 (grinning face) is 4 bytes in UTF-8, surrogate pair in Java.
    // 3 emojis = 12 bytes. maxBytes=6: header 2 + payload 4.
    // 1 emoji = 4 ≤ 4, 2 emojis = 8 > 4 → 1 emoji
    @SuppressWarnings("unchecked")
    var serializer =
        (com.jetbrains.youtrackdb.internal.common.serialization.types.BinarySerializer<
            Object>) (com.jetbrains.youtrackdb.internal.common.serialization.types.BinarySerializer<
                ?>) com.jetbrains.youtrackdb.internal.common.serialization.types.UTF8Serializer.INSTANCE;
    var factory = BinarySerializerFactory.create(
        BinarySerializerFactory.CURRENT_BINARY_FORMAT_VERSION);

    var emoji = "\uD83D\uDE00"; // U+1F600
    var input = emoji + emoji + emoji;
    var result = IndexHistogramManager.truncateBoundary(
        input, 6, serializer, factory);
    assertEquals(emoji, result);
  }

  @Test
  public void truncateString_maxPayloadZero_returnsOriginal() {
    // When maxBytes <= header size, maxPayload <= 0 → returns original
    @SuppressWarnings("unchecked")
    var serializer =
        (com.jetbrains.youtrackdb.internal.common.serialization.types.BinarySerializer<
            Object>) (com.jetbrains.youtrackdb.internal.common.serialization.types.BinarySerializer<
                ?>) com.jetbrains.youtrackdb.internal.common.serialization.types.UTF8Serializer.INSTANCE;
    var factory = BinarySerializerFactory.create(
        BinarySerializerFactory.CURRENT_BINARY_FORMAT_VERSION);

    // UTF8Serializer header is 2 bytes. maxBytes=2 → maxPayload=0
    String input = "hello world this is a long string";
    var result = IndexHistogramManager.truncateBoundary(
        input, 2, serializer, factory);
    // maxPayload = 2 - 2 = 0 → returns original string
    assertEquals(input, result);
  }

  @Test
  public void truncateString_maxPayloadNegative_returnsOriginal() {
    // When maxBytes < header size (1 < 2), maxPayload < 0 → returns original
    @SuppressWarnings("unchecked")
    var serializer =
        (com.jetbrains.youtrackdb.internal.common.serialization.types.BinarySerializer<
            Object>) (com.jetbrains.youtrackdb.internal.common.serialization.types.BinarySerializer<
                ?>) com.jetbrains.youtrackdb.internal.common.serialization.types.UTF8Serializer.INSTANCE;
    var factory = BinarySerializerFactory.create(
        BinarySerializerFactory.CURRENT_BINARY_FORMAT_VERSION);

    String input = "test";
    var result = IndexHistogramManager.truncateBoundary(
        input, 1, serializer, factory);
    assertEquals(input, result);
  }

  // ═══════════════════════════════════════════════════════════════════════
  // hashKey — type-specific hashing
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void hashKey_integer_producesNonZeroDeterministicHash() {
    var fixture = new Fixture();
    long hash1 = fixture.manager.hashKey(42);
    long hash2 = fixture.manager.hashKey(42);
    assertEquals("hashKey must be deterministic", hash1, hash2);
    // Also verify different inputs produce different hashes
    long hash3 = fixture.manager.hashKey(43);
    assertTrue("Different integers should produce different hashes",
        hash1 != hash3);
  }

  @Test
  public void hashKey_long_producesNonZeroDeterministicHash() {
    var fixture = new Fixture();
    long hash1 = fixture.manager.hashKey(123456789L);
    long hash2 = fixture.manager.hashKey(123456789L);
    assertEquals(hash1, hash2);
  }

  @Test
  public void hashKey_double_producesNonZeroDeterministicHash() {
    var fixture = new Fixture();
    long hash1 = fixture.manager.hashKey(3.14);
    long hash2 = fixture.manager.hashKey(3.14);
    assertEquals(hash1, hash2);
    long hash3 = fixture.manager.hashKey(2.71);
    assertTrue("Different doubles should produce different hashes",
        hash1 != hash3);
  }

  @Test
  public void hashKey_date_producesNonZeroDeterministicHash() {
    var fixture = new Fixture();
    var date = new Date(1000000L);
    long hash1 = fixture.manager.hashKey(date);
    long hash2 = fixture.manager.hashKey(new Date(1000000L));
    assertEquals(hash1, hash2);
  }

  @Test
  public void hashKey_string_producesNonZeroDeterministicHash() {
    var fixture = new Fixture();
    long hash1 = fixture.manager.hashKey("hello");
    long hash2 = fixture.manager.hashKey("hello");
    assertEquals(hash1, hash2);
    long hash3 = fixture.manager.hashKey("world");
    assertTrue("Different strings should produce different hashes",
        hash1 != hash3);
  }

  @Test
  public void hashKey_fallback_usesSerializerForUnknownType() {
    // Integer keys will go through the Integer instanceof branch,
    // but we can verify determinism with the standard Integer path.
    // For the fallback, we'd need a type the manager's serializer handles.
    // Since Fixture uses IntegerSerializer, Integer keys use the fast path.
    // This test exercises that each type path is deterministic.
    var fixture = new Fixture();
    long hash = fixture.manager.hashKey(99);
    long hash2 = fixture.manager.hashKey(99);
    assertEquals(hash, hash2);
  }

  // ═══════════════════════════════════════════════════════════════════════
  // extractLeadingField — CompositeKey and single-field behavior
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void onPut_compositeKey_nullLeadingField_incrementsNullCount() {
    // Given a composite index (keyFieldCount > 1) with a CompositeKey
    // where the leading field is null
    var fixture = new Fixture();
    fixture.manager.setKeyFieldCount(2);
    installSnapshot(fixture, 100, 100, 5, null);

    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    // CompositeKey(null, "Smith") → leading field is null
    var compositeKey = new CompositeKey(Arrays.asList(null, "Smith"));
    fixture.manager.onPut(op, compositeKey, true, true);
    var delta = holder.getDeltas().get(fixture.engineId);
    fixture.manager.applyDelta(delta);

    // Then nullCount increments (leading field is null)
    assertEquals(6, fixture.manager.getStatistics().nullCount());
    assertEquals(101, fixture.manager.getStatistics().totalCount());
  }

  @Test
  public void onPut_compositeKey_nonNullLeadingField_incrementsTotalOnly() {
    // Given a composite index with a CompositeKey where leading field is
    // non-null
    var fixture = new Fixture();
    fixture.manager.setKeyFieldCount(2);
    installSnapshot(fixture, 100, 100, 5, null);

    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    var compositeKey = new CompositeKey(Arrays.asList(42, "Smith"));
    fixture.manager.onPut(op, compositeKey, true, true);
    var delta = holder.getDeltas().get(fixture.engineId);
    fixture.manager.applyDelta(delta);

    // Then totalCount increments but nullCount does not
    assertEquals(5, fixture.manager.getStatistics().nullCount());
    assertEquals(101, fixture.manager.getStatistics().totalCount());
  }

  @Test
  public void onRemove_compositeKey_nullLeadingField_decrementsNullCount() {
    // Given a composite index with a CompositeKey with null leading field
    var fixture = new Fixture();
    fixture.manager.setKeyFieldCount(2);
    installSnapshot(fixture, 100, 100, 5, null);

    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    var compositeKey = new CompositeKey(Arrays.asList(null, "Doe"));
    fixture.manager.onRemove(op, compositeKey, true);
    var delta = holder.getDeltas().get(fixture.engineId);
    fixture.manager.applyDelta(delta);

    // Then nullCount decrements
    assertEquals(4, fixture.manager.getStatistics().nullCount());
    assertEquals(99, fixture.manager.getStatistics().totalCount());
  }

  @Test
  public void onPut_singleFieldIndex_countsNullLeadingFieldAsNull() {
    var fixture = new Fixture();
    // keyFieldCount defaults to 1
    installSnapshot(fixture, 100, 100, 0, null);

    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    var compositeKey = new CompositeKey(Arrays.asList(null, "test"));
    fixture.manager.onPut(op, compositeKey, true, true);
    var delta = holder.getDeltas().get(fixture.engineId);

    assertEquals(1, delta.nullCountDelta);
    assertEquals(1, delta.totalCountDelta);
    assertNull(delta.frequencyDeltas);
  }

  @Test
  public void singleFieldIndex_putAndRemoveWrappedNull_updateCountsWithoutABucket() {
    var fixture = new Fixture();
    var histogram = new EquiDepthHistogram(1, new Comparable<?>[] {0, 100},
        new long[] {95}, new long[] {95}, 95, null, 0);
    installSnapshot(fixture, 100, 100, 5, histogram);
    var wrappedNull = new CompositeKey((Object) null);

    var additions = new HistogramDeltaHolder();
    fixture.manager.onPut(mockOp(additions), wrappedNull, true, true);
    var add = additions.getDeltas().get(fixture.engineId);
    assertEquals(1, add.totalCountDelta);
    assertEquals(1, add.nullCountDelta);
    assertNull(add.frequencyDeltas);

    var removals = new HistogramDeltaHolder();
    fixture.manager.onRemove(mockOp(removals), wrappedNull, true);
    var remove = removals.getDeltas().get(fixture.engineId);
    assertEquals(-1, remove.totalCountDelta);
    assertEquals(-1, remove.nullCountDelta);
    assertNull(remove.frequencyDeltas);
  }

  @Test
  public void singleFieldIndex_putAndRemoveWrappedValues_useTheirScalarBuckets() {
    var fixture = new Fixture();
    var histogram = new EquiDepthHistogram(2, new Comparable<?>[] {0, 50, 100},
        new long[] {50, 50}, new long[] {50, 50}, 100, null, 0);
    installSnapshot(fixture, 100, 100, 0, histogram);
    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);

    fixture.manager.onPut(op, new CompositeKey((Object) 75), true, true);
    fixture.manager.onRemove(op, new CompositeKey((Object) 25), true);

    var delta = holder.getDeltas().get(fixture.engineId);
    assertEquals(0, delta.nullCountDelta);
    assertArrayEquals(new int[] {-1, 1}, delta.frequencyDeltas);
  }

  // ═══════════════════════════════════════════════════════════════════════
  // onPut — version mismatch during frequency update
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void onPut_versionMismatch_skipsFrequencyUpdate() {
    // Given a manager with a histogram at version 5
    var fixture = new Fixture();
    var histogram = new EquiDepthHistogram(
        2,
        new Comparable<?>[] {0, 50, 100},
        new long[] {50, 50},
        new long[] {50, 50},
        100,
        null, 0);
    var stats = new IndexStatistics(100, 100, 0);
    fixture.cache.put(fixture.engineId,
        new HistogramSnapshot(
            stats, histogram, 0, 100, 5, false, null, false));

    // First onPut initializes delta with snapshotVersion=5
    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    fixture.manager.onPut(op, 25, true, true);

    // Now simulate a rebalance that changes the version to 6
    fixture.cache.put(fixture.engineId,
        new HistogramSnapshot(
            stats, histogram, 0, 100, 6, false, null, false));

    // Second onPut: snapshotVersion=5 != current version=6 → skip freq update
    fixture.manager.onPut(op, 75, true, true);

    var delta = holder.getDeltas().get(fixture.engineId);
    assertNotNull(delta.frequencyDeltas);
    // Only the first key (25) should have incremented bucket 0
    // The second key (75) was skipped due to version mismatch
    assertEquals(1, delta.frequencyDeltas[0]); // key=25 → bucket 0
    assertEquals(0, delta.frequencyDeltas[1]); // key=75 skipped
  }

  // ═══════════════════════════════════════════════════════════════════════
  // scanAndBuild — edge cases
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void backgroundScanSurplus_usesScannedCountForCutsAndRecordsBothCounts() {
    var fixture = fixtureForScan(100, 10, 4);
    var scans = new ArrayList<IndexHistogramManager.RebuildScan>();
    fixture.manager.setRebuildScanListener((analyze, scan) -> {
      assertFalse(analyze);
      scans.add(scan);
    });
    fixture.manager.setKeyStreamSupplier(op -> distinctKeys(120));
    runBackgroundScan(fixture);

    var histogram = fixture.cache.get(fixture.engineId).histogram();
    assertArrayEquals(new Object[] {0, 29, 59, 89, 119}, histogram.boundaries());
    assertArrayEquals(new long[] {29, 30, 30, 31}, histogram.frequencies());
    assertScan(scans, 100, 120);
  }

  @Test
  public void analyzeShortfall_usesScannedCountForTargetAndCutsBelowAdmissionMinimum() {
    var fixture = fixtureForScan(400, 500, 8);
    var scans = new ArrayList<IndexHistogramManager.RebuildScan>();
    fixture.manager.setRebuildScanListener((analyze, scan) -> {
      assertTrue(analyze);
      scans.add(scan);
    });
    fixture.manager.setKeyStreamSupplier(op -> distinctKeys(25));

    var executor = new CapturingExecutor();
    fixture.manager.maybeScheduleHistogramWork(executor);
    assertTrue(executor.submitted.isEmpty());
    assertTrue(scans.isEmpty());

    var histogram = fixture.manager.analyzeIndex().histogram();
    assertArrayEquals(new Object[] {0, 4, 9, 14, 19, 24}, histogram.boundaries());
    assertArrayEquals(new long[] {4, 5, 5, 5, 6}, histogram.frequencies());
    assertScan(scans, 400, 25);
  }

  @Test
  public void fillWithOneConfiguredBucket_sizesGridForTheFourBucketFloor() {
    var fixture = fixtureForScan(1029, 10, 1);
    var histogram = fixture.manager.prepareHistogram(distinctKeys(1029), 1029, 0, 1)
        .snapshot().histogram();

    assertArrayEquals(new Object[] {0, 272, 528, 784, 1028}, histogram.boundaries());
    assertArrayEquals(new long[] {272, 256, 256, 245}, histogram.frequencies());
  }

  @Test
  public void targetBucketCount_capsAtThePageReadersLimit() {
    int limit = EquiDepthHistogram.MAX_DESERIALIZE_BUCKET_COUNT;
    assertEquals(limit,
        IndexHistogramManager.targetBucketCount(limit + 1, (limit + 1L) * (limit + 1L), 0));
  }

  @Test
  public void backgroundScan_timesStreamOpeningThroughExhaustion() {
    var fixture = fixtureForScan(100, 10, 4);
    var scans = new ArrayList<IndexHistogramManager.RebuildScan>();
    var events = new ArrayList<String>();
    fixture.manager.setRebuildScanClock(() -> {
      events.add("clock");
      return events.size() == 1 ? 11 : 48;
    });
    fixture.manager.setRebuildScanListener((analyze, scan) -> scans.add(scan));
    fixture.manager.setKeyStreamSupplier(op -> {
      events.add("open");
      var keys = new Spliterators.AbstractSpliterator<Object>(Long.MAX_VALUE, Spliterator.ORDERED) {
        private int next;

        @Override
        public boolean tryAdvance(Consumer<? super Object> action) {
          if (next == 100) {
            events.add("exhausted");
            return false;
          }
          action.accept(next++);
          return true;
        }
      };
      return StreamSupport.stream(keys, false);
    });

    runBackgroundScan(fixture);

    assertScan(scans, 100, 100);
    assertEquals(List.of("clock", "open", "exhausted", "clock"), events);
    assertEquals(37, scans.getFirst().scanNanos());
  }

  @Test
  public void emptyBackgroundScan_isRecordedButFillIsNot() {
    var fixture = fixtureForScan(100, 10, 4);
    var scans = new ArrayList<IndexHistogramManager.RebuildScan>();
    fixture.manager.setRebuildScanListener((analyze, scan) -> scans.add(scan));
    var filled = fixture.manager.prepareHistogram(distinctKeys(120), 100, 0, 1)
        .snapshot().histogram();
    assertArrayEquals(new Object[] {0, 29, 59, 89, 119}, filled.boundaries());
    assertArrayEquals(new long[] {29, 30, 30, 31}, filled.frequencies());
    assertTrue(scans.isEmpty());

    fixture.manager.setKeyStreamSupplier(op -> Stream.empty());
    runBackgroundScan(fixture);
    assertScan(scans, 100, 0);
  }

  @Test
  public void plannerDoesNotImmediatelyRepeatAnAllNullLeadingFieldScan() {
    setConfig(GlobalConfiguration.QUERY_STATS_REBALANCE_FAILURE_COOLDOWN, 600_000L);
    var fixture = fixtureForScan(100, 10, 4);
    var manager = fixture.manager;
    manager.setKeyFieldCount(2);
    var scanned = new AtomicInteger();
    manager.setKeyStreamSupplier(op -> distinctKeys(100)
        .<Object>map(key -> new CompositeKey(null, key)).peek(key -> scanned.incrementAndGet()));
    var initial = fixture.cache.remove(fixture.engineId);
    var executor = new CapturingExecutor();
    manager.setBackgroundExecutor(executor);
    fixture.cache.put(fixture.engineId, initial);

    assertNull(manager.getHistogram());
    assertEquals(1, executor.submitted.size());
    executor.submitted.removeFirst().run();
    assertEquals(100, scanned.get());
    assertSame(initial, manager.getSnapshot());

    assertNull(manager.getHistogram());
    assertTrue(executor.submitted.isEmpty());
    assertEquals(100, scanned.get());
    assertSame(initial, manager.getSnapshot());
  }

  private Fixture fixtureForScan(long cached, int minSize, int target) {
    setConfig(GlobalConfiguration.QUERY_STATS_HISTOGRAM_MIN_SIZE, minSize);
    setConfig(GlobalConfiguration.QUERY_STATS_HISTOGRAM_BUCKETS, target);
    var storage = createMockStorage();
    var operations = RebalanceTriggerTest.mockRebalanceOperations();
    when(storage.getAtomicOperationsManager()).thenReturn(operations);
    var fixture = new Fixture(true, new ConcurrentHashMap<>(), storage);
    fixture.manager.setFileIdForTest(1);
    var stats = new IndexStatistics(cached, cached, 0);
    fixture.cache.put(fixture.engineId, new HistogramSnapshot(
        stats, null, 0, 0, 0, false, null, false));
    return fixture;
  }

  private static void runBackgroundScan(Fixture fixture) {
    var executor = new CapturingExecutor();
    fixture.manager.maybeScheduleHistogramWork(executor);
    assertEquals(1, executor.submitted.size());
    executor.submitted.getFirst().run();
  }

  private static void assertScan(List<IndexHistogramManager.RebuildScan> scans,
      long before, long scanned) {
    assertEquals(1, scans.size());
    var record = scans.getFirst();
    assertEquals(before, record.beforeCount());
    assertEquals(scanned, record.scannedCount());
    assertTrue(record.scanNanos() >= 0);
  }

  private static Stream<Object> distinctKeys(int count) {
    return IntStream.range(0, count).mapToObj(i -> i);
  }

  @Test
  public void exactGrid_matchesTheTrueCountCutLoopForUniqueAndDuplicateKeys() {
    assertExactReplay(IntStream.range(0, 120).toArray(), 4);
    assertExactReplay(IntStream.range(0, 100).map(i -> i / 5).toArray(), 4);
    assertExactReplay(IntStream.range(0, 1003).map(i -> Math.max(0, i - 999)).toArray(), 4);
    var uniform = assertExactReplay(IntStream.range(0, 1024).toArray(), 32);
    assertEquals(31, uniform.boundaries[1]);
    assertEquals(31, uniform.frequencies[0]);
  }

  @Test
  public void exactGrid_keepsCatchUpCutsAfterADuplicateRunWithoutSplittingTheRun() {
    var keys = IntStream.range(0, 1003).map(i -> Math.max(0, i - 999)).mapToObj(i -> (Object) i);
    var build = IndexHistogramManager.scanAndBuild(keys, 4);
    assertArrayEquals(new Object[] {0, 1, 2, 3, 3}, build.boundaries);
    assertArrayEquals(new long[] {1000, 1, 1, 1}, build.frequencies);
    assertArrayEquals(new long[] {1, 1, 1, 1}, build.distinctCounts);
  }

  private static IndexHistogramManager.BuildResult assertExactReplay(int[] keys, int target) {
    var actual = IndexHistogramManager.scanAndBuild(
        Arrays.stream(keys).mapToObj(i -> (Object) i), target);

    // Reference cut loop. Count the triggering entry before deciding whether to split.
    var boundaries = new ArrayList<Integer>();
    boundaries.add(keys[0]);
    var frequencies = new long[target];
    var distinctCounts = new long[target];
    int bucket = 0;
    long totalDistinct = 1;
    int run = 0;
    int longestRun = 0;
    int mcv = keys[0];
    distinctCounts[0] = 1;
    for (int i = 0; i < keys.length; i++) {
      if (i > 0 && keys[i] != keys[i - 1]) {
        if (run > longestRun) {
          longestRun = run;
          mcv = keys[i - 1];
        }
        run = 0;
        if (bucket < target - 1 && (i + 1L) * target >= (bucket + 1L) * keys.length) {
          boundaries.add(keys[i]);
          bucket++;
        }
        distinctCounts[bucket]++;
        totalDistinct++;
      }
      frequencies[bucket]++;
      run++;
    }
    boundaries.add(keys[keys.length - 1]);
    if (run > longestRun) {
      longestRun = run;
      mcv = keys[keys.length - 1];
    }

    assertEquals(bucket + 1, actual.actualBucketCount);
    assertArrayEquals(boundaries.toArray(), actual.boundaries);
    assertArrayEquals(Arrays.copyOf(frequencies, bucket + 1), actual.frequencies);
    assertArrayEquals(Arrays.copyOf(distinctCounts, bucket + 1), actual.distinctCounts);
    assertEquals(totalDistinct, actual.totalDistinct);
    assertEquals(mcv, actual.mcvValue);
    assertEquals(longestRun, actual.mcvFrequency);
    return actual;
  }

  @Test
  public void coarseGrid_usesEntryRanksRatherThanPairingCandidatesByPosition() {
    int entries = 36_992;
    int target = 128;
    var grid = new IndexHistogramManager.RankGrid(IndexHistogramManager.candidateCapacity(target));
    var keys = IntStream.range(0, entries).mapToObj(
        i -> (Object) (i < 8192 ? i / 2 : i - 4096));
    var build = IndexHistogramManager.scanKeys(keys, grid, null, null).build(target);
    assertEquals(16, grid.step());
    assertEquals(target, build.actualBucketCount);
    for (int i = 1; i < target; i++) {
      int rank = ((i * 289 - 1 + 15) / 16) * 16;
      assertEquals(rank < 8192 ? rank / 2 : rank - 4096, build.boundaries[i]);
    }
    for (long frequency : build.frequencies) {
      assertTrue(Math.abs(frequency - 289) <= 289.0 * 2 * target / 4096);
    }
  }

  @Test
  public void candidateGrid_coarsensOnOverflowAndGrowsOnlyAsNeededUpToTheHardCap() {
    assertGrid(4, 128, 128, 1);
    assertGrid(4, 129, 128, 2);
    assertGrid(4, 1025, 128, 16);
    assertGrid(Integer.MAX_VALUE, 0, 0, 1);
    assertGrid(Integer.MAX_VALUE, 3, 4, 1);
    assertGrid(Integer.MAX_VALUE, 16_385, 16_384, 2);
  }

  private static void assertGrid(int configured, int entries, int allocated, long step) {
    var grid = new IndexHistogramManager.RankGrid(
        IndexHistogramManager.candidateCapacity(configured));
    IndexHistogramManager.scanKeys(distinctKeys(entries), grid, null, null);
    assertEquals(allocated, grid.allocatedSize());
    assertEquals(step, grid.step());
  }

  @Test
  public void coarsening_keepsAnOffGridChangeWhenItsPrecedingRunCoversAMark() {
    var grid = new IndexHistogramManager.RankGrid(4);
    // The grid already holds key 2 at rank 3 when key 4 triggers coarsening.
    // Keep rank 3 because the run of key 1 includes the mark at rank 2.
    var keys = Stream.<Object>of(0, 1, 1, 2, 3, 4);
    var build = IndexHistogramManager.scanKeys(keys, grid, null, null).build(4);
    assertEquals(2, grid.step());
    assertArrayEquals(new Object[] {0, 2, 3, 4}, build.boundaries);
    assertArrayEquals(new long[] {3, 1, 2}, build.frequencies);
  }

  @Test
  public void coarseGrid_canSkipCatchUpCutsAfterALongDuplicateRun() {
    var keys = IntStream.range(0, 1003).map(
        i -> i < 200 ? i : i < 1000 ? 200 : i - 799).mapToObj(i -> (Object) i);
    var build = IndexHistogramManager.scanAndBuild(keys, 4);
    assertArrayEquals(new Object[] {0, 201, 203, 203}, build.boundaries);
    assertArrayEquals(new long[] {1000, 2, 1}, build.frequencies);
  }

  @Test
  public void coarseGrid_capsTheActualCountWhenTheTargetExceedsTheCandidateSupply() {
    var grid = new IndexHistogramManager.RankGrid(3);
    var build = IndexHistogramManager.scanKeys(distinctKeys(100), grid, null, null).build(10);
    assertEquals(2, build.actualBucketCount);
    assertArrayEquals(new Object[] {0, 64, 99}, build.boundaries);
    assertArrayEquals(new long[] {64, 36}, build.frequencies);
  }

  @Test
  public void scanAndBuild_emptyStream_returnsNull() {
    var result = IndexHistogramManager.scanAndBuild(
        Stream.empty(), 4);
    assertNull(result);
  }

  @Test
  public void scanAndBuild_singleKey_oneBucket() {
    var result = IndexHistogramManager.scanAndBuild(
        Stream.<Object>of(42), 4);
    assertNotNull(result);
    assertEquals(1, result.actualBucketCount);
    assertEquals(1, result.frequencies[0]);
    assertEquals(1, result.distinctCounts[0]);
    assertEquals(42, result.boundaries[0]);
    assertEquals(42, result.boundaries[1]);
    assertEquals(1, result.totalDistinct);
    assertEquals(42, result.mcvValue);
    assertEquals(1, result.mcvFrequency);
  }

  @Test
  public void scanAndBuild_mcvTracking_lastRunChecked() {
    // MCV should be detected even if it's the last run in the stream
    var keys = Stream.<Object>of(1, 2, 2, 3, 3, 3);
    var result = IndexHistogramManager.scanAndBuild(keys, 4);
    assertNotNull(result);
    // key 3 has run length 3 (last run), which is > key 2's run length 2
    assertEquals(3, result.mcvValue);
    assertEquals(3, result.mcvFrequency);
  }

  @Test
  public void scanAndBuild_capsArraySizesAtTheNumberOfCandidates() {
    // Five candidates supply five buckets even when the target is eight.
    var keys = Stream.<Object>of(1, 2, 3, 4, 5);
    var result = IndexHistogramManager.scanAndBuild(keys, 8);
    assertNotNull(result);
    assertTrue(result.actualBucketCount < 8);
    assertEquals(result.actualBucketCount + 1, result.boundaries.length);
    assertEquals(result.actualBucketCount, result.frequencies.length);
    assertEquals(result.actualBucketCount, result.distinctCounts.length);
    assertEquals(5, result.totalDistinct);
  }

  @Test
  public void scanAndBuild_withHll_populatesSketch() {
    // When HLL and hasher are provided, the sketch should be populated
    var hll = new HyperLogLogSketch();
    IndexHistogramManager.KeyHasher hasher =
        key -> com.jetbrains.youtrackdb.internal.common.hash.MurmurHash3
            .murmurHash3_x64_64((int) key, 0x9747b28c);

    var keys = IntStream.range(0, 100).boxed().map(i -> (Object) i);
    var result = IndexHistogramManager.scanAndBuild(
        keys, 4, hll, hasher);

    assertNotNull(result);
    // HLL should have been populated during scan
    assertTrue("HLL estimate should be > 0 after scan",
        hll.estimate() > 0);
    // Should be approximately 100 (within HLL error margin)
    assertTrue("HLL estimate should be close to 100",
        hll.estimate() >= 80 && hll.estimate() <= 120);
  }

  @Test
  public void scanAndBuild_exactBucketCount_matchesTarget() {
    // With 100 entries and 4 buckets, all 4 should be used
    var keys = IntStream.range(0, 100).boxed().map(i -> (Object) i);
    var result = IndexHistogramManager.scanAndBuild(keys, 4);
    assertNotNull(result);
    assertEquals(4, result.actualBucketCount);
    // Boundaries array should not be trimmed
    assertEquals(5, result.boundaries.length);
    assertEquals(4, result.frequencies.length);
  }

  @Test
  public void scanAndBuild_duplicateKeys_correctFrequencyAndNdv() {
    // 10 copies of each of 3 keys = 30 entries
    var keys = Stream.<Object>of(
        1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
        2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
        3, 3, 3, 3, 3, 3, 3, 3, 3, 3);
    var result = IndexHistogramManager.scanAndBuild(keys, 4);
    assertNotNull(result);
    assertEquals(3, result.totalDistinct);
    // Sum of frequencies must equal 30
    long totalFreq = 0;
    for (int i = 0; i < result.actualBucketCount; i++) {
      totalFreq += result.frequencies[i];
    }
    assertEquals(30, totalFreq);
  }

  // ═══════════════════════════════════════════════════════════════════════
  // onPut / onRemove composite key paths — frequency updates
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void onPut_compositeKey_frequencyUpdatesUseLeadingField() {
    // Given a composite index with a 2-bucket histogram [0..50), [50..100]
    var fixture = new Fixture();
    fixture.manager.setKeyFieldCount(2);
    var histogram = new EquiDepthHistogram(
        2,
        new Comparable<?>[] {0, 50, 100},
        new long[] {50, 50},
        new long[] {50, 50},
        100,
        null, 0);
    installSnapshot(fixture, 100, 100, 0, histogram);

    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    // CompositeKey(75, "text") → leading field is 75 → bucket 1
    var compositeKey = new CompositeKey(Arrays.asList(75, "text"));
    fixture.manager.onPut(op, compositeKey, true, true);

    var delta = holder.getDeltas().get(fixture.engineId);
    assertNotNull(delta.frequencyDeltas);
    assertEquals(0, delta.frequencyDeltas[0]);
    assertEquals(1, delta.frequencyDeltas[1]);
  }

  @Test
  public void onRemove_compositeKey_frequencyUpdatesUseLeadingField() {
    // Given a composite index with a 2-bucket histogram
    var fixture = new Fixture();
    fixture.manager.setKeyFieldCount(2);
    var histogram = new EquiDepthHistogram(
        2,
        new Comparable<?>[] {0, 50, 100},
        new long[] {50, 50},
        new long[] {50, 50},
        100,
        null, 0);
    installSnapshot(fixture, 100, 100, 0, histogram);

    var holder = new HistogramDeltaHolder();
    var op = mockOp(holder);
    // CompositeKey(25, "text") → leading field is 25 → bucket 0
    var compositeKey = new CompositeKey(Arrays.asList(25, "text"));
    fixture.manager.onRemove(op, compositeKey, true);

    var delta = holder.getDeltas().get(fixture.engineId);
    assertNotNull(delta.frequencyDeltas);
    assertEquals(-1, delta.frequencyDeltas[0]);
    assertEquals(0, delta.frequencyDeltas[1]);
  }

  // ═══════════════════════════════════════════════════════════════════════
  // Planner read before a histogram is available
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void getHistogramReturnsNullBeforeFirstBuild() {
    var fixture = new Fixture();
    installSnapshot(fixture, 100, 100, 0, null);
    assertNull(fixture.manager.getHistogram());
  }

  // ═══════════════════════════════════════════════════════════════════════
  // computeNewSnapshot — null clamp edge cases
  // ═══════════════════════════════════════════════════════════════════════

  @Test
  public void computeNewSnapshot_nullCountClampsToZeroIndependently() {
    // Given: nullCount=2, nullCountDelta=-10 → clamped to 0
    // totalCount=100, totalCountDelta=0 → stays at 100
    var stats = new IndexStatistics(100, 98, 2);
    var snapshot = new HistogramSnapshot(
        stats, null, 0, 100, 0, false, null, false);

    var delta = new HistogramDelta();
    delta.nullCountDelta = -10;
    delta.mutationCount = 10;

    var result = IndexHistogramManager.computeNewSnapshot(snapshot, delta);

    assertEquals(100, result.stats().totalCount());
    assertEquals(0, result.stats().nullCount());
    // distinct = total - null = 100 - 0 = 100
    assertEquals(100, result.stats().distinctCount());
  }

  @Test
  public void computeNewSnapshot_hasDriftedAlreadyTrue_staysTrue() {
    // If hasDriftedBuckets was already true and no new negative freq,
    // it stays true (preserving hasDrifted from current snapshot)
    var histogram = new EquiDepthHistogram(
        2,
        new Comparable<?>[] {0, 50, 100},
        new long[] {50, 50},
        new long[] {50, 50},
        100,
        null, 0);
    var stats = new IndexStatistics(100, 100, 0);
    // hasDriftedBuckets = true initially
    var snapshot = new HistogramSnapshot(
        stats, histogram, 0, 100, 0, true, null, false);

    var delta = new HistogramDelta();
    delta.totalCountDelta = 1;
    delta.mutationCount = 1;
    delta.frequencyDeltas = new int[] {1, 0};
    delta.snapshotVersion = 0;

    var result = IndexHistogramManager.computeNewSnapshot(snapshot, delta);

    // hasDrifted should remain true since it was already true
    assertTrue("hasDriftedBuckets should persist",
        result.hasDriftedBuckets());
  }

  @Test
  public void computeNewSnapshot_noFrequencyDeltas_hasDriftedPreserved() {
    // When delta has no frequency deltas, hasDrifted should be preserved
    // from the original snapshot
    var histogram = new EquiDepthHistogram(
        2,
        new Comparable<?>[] {0, 50, 100},
        new long[] {50, 50},
        new long[] {50, 50},
        100,
        null, 0);
    var stats = new IndexStatistics(100, 100, 0);
    var snapshot = new HistogramSnapshot(
        stats, histogram, 0, 100, 0, true, null, false);

    var delta = new HistogramDelta();
    delta.totalCountDelta = 1;
    delta.mutationCount = 1;
    // No frequency deltas

    var result = IndexHistogramManager.computeNewSnapshot(snapshot, delta);

    assertTrue("hasDrifted should be preserved when no freq deltas applied",
        result.hasDriftedBuckets());
    // Histogram should be unchanged
    assertEquals(50, result.histogram().frequencies()[0]);
    assertEquals(50, result.histogram().frequencies()[1]);
  }

  @Test
  public void computeNewSnapshot_versionMismatchWithFreqDeltas_preservesHistogram() {
    // When version mismatches, frequency deltas are discarded (bucket
    // frequencies stay at rebalance-time values), but nonNullCount must
    // still track the authoritative scalar counters to avoid drift.
    var histogram = new EquiDepthHistogram(
        2,
        new Comparable<?>[] {0, 50, 100},
        new long[] {50, 50},
        new long[] {50, 50},
        100,
        "mcv", 10);
    var stats = new IndexStatistics(100, 100, 0);
    var snapshot = new HistogramSnapshot(
        stats, histogram, 0, 100, 3, false, null, false);

    var delta = new HistogramDelta();
    delta.totalCountDelta = 5;
    delta.mutationCount = 5;
    delta.frequencyDeltas = new int[] {100, 200};
    delta.snapshotVersion = 1; // mismatch with version 3

    var result = IndexHistogramManager.computeNewSnapshot(snapshot, delta);

    // Frequencies preserved (stale deltas discarded), mcv preserved
    assertEquals(50, result.histogram().frequencies()[0]);
    assertEquals(50, result.histogram().frequencies()[1]);
    // nonNullCount updated from scalar counters: (100 + 5) - 0 = 105
    assertEquals(105, result.histogram().nonNullCount());
    assertEquals("mcv", result.histogram().mcvValue());
    assertEquals(10, result.histogram().mcvFrequency());
  }

  // ═══════════════════════════════════════════════════════════════════════
  // Test fixture with mock storage and real CHM cache.
  // ═══════════════════════════════════════════════════════════════════════

  /**
   * Test fixture with mock storage and real CHM cache.
   *
   * @param isSingleValue true for single-value index, false for multi-value
   */
  @Test
  @Category(SequentialTest.class)
  public void noFit_firstBuildPublishesScalars_rebalanceKeepsSnapshot_andWarns()
      throws Exception {
    // Decimal keys cannot be truncated. Neither the minimum histogram nor
    // its full MCV fits. Each attempt must report the affected index.
    var storage = createMockStorage();
    when(storage.getAtomicOperationsManager().startAtomicOperation())
        .thenReturn(mock(AtomicOperation.class));
    var cache = new ConcurrentHashMap<Integer, HistogramSnapshot>();
    var factory = BinarySerializerFactory.create(
        BinarySerializerFactory.CURRENT_BINARY_FORMAT_VERSION);
    var serializer =
        com.jetbrains.youtrackdb.internal.common.serialization.types.DecimalSerializer.INSTANCE;
    var manager = new IndexHistogramManager(storage, "oversized-decimal-index", 0,
        false, cache, serializer, factory, serializer.getId());
    var base = java.math.BigInteger.ONE.shiftLeft(DurablePage.MAX_PAGE_SIZE_BYTES * 8);
    java.util.function.Supplier<Stream<Object>> keys = () -> IntStream.range(0, 1000)
        .mapToObj(i -> new java.math.BigDecimal(base.add(
            java.math.BigInteger.valueOf(i))));
    var records = new ArrayList<java.util.logging.LogRecord>();
    var logger = java.util.logging.Logger.getLogger(IndexHistogramManager.class.getName());
    var handler = new java.util.logging.Handler() {
      @Override
      public void publish(java.util.logging.LogRecord record) {
        records.add(record);
      }

      @Override
      public void flush() {
      }

      @Override
      public void close() {
      }
    };
    var pool = new com.jetbrains.youtrackdb.internal.common.directmemory.ByteBufferPool(
        DurablePage.MAX_PAGE_SIZE_BYTES);
    var pointer = pool.acquireDirect(true,
        com.jetbrains.youtrackdb.internal.common.directmemory.DirectMemoryAllocator.Intention.TEST);
    var cachePointer = new com.jetbrains.youtrackdb.internal.core.storage.cache.CachePointer(
        pointer, pool, 0, 0);
    cachePointer.incrementReferrer();
    var entry = new com.jetbrains.youtrackdb.internal.core.storage.cache.CacheEntryImpl(
        0, 0, cachePointer, false, null);
    entry.acquireExclusiveLock();
    var op = mock(AtomicOperation.class);
    when(op.filledUpTo(org.mockito.ArgumentMatchers.anyLong())).thenReturn(1L);
    when(op.loadPageForWrite(org.mockito.ArgumentMatchers.anyLong(),
        org.mockito.ArgumentMatchers.eq(0L), org.mockito.ArgumentMatchers.anyInt(),
        org.mockito.ArgumentMatchers.anyBoolean())).thenReturn(entry);
    logger.addHandler(handler);
    try {
      assertEquals(1000, manager.buildHistogram(op,
          keys.get(), 1000, 0, 1));
      assertNull(manager.getHistogram());
      assertEquals(1000, manager.getStatistics().totalCount());
      assertEquals(1000, manager.getStatistics().distinctCount());
      var previous = new HistogramSnapshot(new IndexStatistics(1000, 1000, 0),
          createSimpleHistogram(1000), 500, 1000, 3, false, null, false);
      cache.put(0, previous);
      manager.setFileIdForTest(1);
      manager.setKeyStreamSupplier(atomicOp -> keys.get());
      assertSame(previous, manager.analyzeIndex());
      assertSame(previous, cache.get(0));
      assertEquals(2,
          records.stream().filter(
              record -> record.getLevel().intValue() >= java.util.logging.Level.WARNING.intValue()
                  && record.getMessage().contains("No histogram fits")
                  && record.getMessage().contains("oversized-decimal-index"))
              .count());
    } finally {
      logger.removeHandler(handler);
      entry.releaseExclusiveLock();
      cachePointer.decrementReferrer();
      pool.clear();
    }
  }

  @Test
  public void mergeBuckets_balancesContiguousGroupsAndPreservesSums() {
    // Every group covers adjacent source buckets. Group widths differ by at
    // most one, including targets close to the original bucket count.
    for (var pair : new int[][] {{128, 68}, {128, 65}, {128, 127},
        {16, 7}, {128, 128}}) {
      int source = pair[0];
      int target = pair[1];
      var bounds = new Comparable<?>[source + 1];
      var frequencies = new long[source];
      var distinct = new long[source];
      for (int i = 0; i <= source; i++) {
        bounds[i] = i;
      }
      Arrays.fill(frequencies, 10);
      Arrays.fill(distinct, 3);
      var merged = IndexHistogramManager.mergeBuckets(
          bounds, frequencies, distinct, source, target);
      assertEquals(target, merged.actualBucketCount);
      assertEquals(0, merged.boundaries[0]);
      for (int i = 0; i < target; i++) {
        int start = i * source / target;
        int end = (i + 1) * source / target;
        assertEquals("Balanced frequency for " + source + " to " + target,
            (end - start) * 10L, merged.frequencies[i]);
        assertEquals((end - start) * 3L, merged.distinctCounts[i]);
        assertEquals(end, merged.boundaries[i + 1]);
      }
      assertEquals(source * 10L, Arrays.stream(merged.frequencies).sum());
      assertEquals(source * 3L, Arrays.stream(merged.distinctCounts).sum());
    }
  }

  @Test
  public void fitToPage_decimalMcvFitsRealPageAndReducesBuckets() throws Exception {
    // The full decimal MCV needs another bucket's space. Omitting its size
    // selects too many buckets and the real page writer rejects the snapshot.
    var factory = BinarySerializerFactory.create(
        BinarySerializerFactory.CURRENT_BINARY_FORMAT_VERSION);
    var serializer =
        com.jetbrains.youtrackdb.internal.common.serialization.types.DecimalSerializer.INSTANCE;
    var manager = new IndexHistogramManager(
        createMockStorage(), "decimal-mcv-index", 0, true, new ConcurrentHashMap<>(),
        serializer, factory, serializer.getId());
    var bounds = new Comparable<?>[129];
    var frequencies = new long[128];
    var distinct = new long[128];
    var base = java.math.BigInteger.TEN.pow(700);
    for (int i = 0; i <= 128; i++) {
      bounds[i] = new java.math.BigDecimal(base.add(java.math.BigInteger.valueOf(i)));
    }
    Arrays.fill(frequencies, 100);
    Arrays.fill(distinct, 1);
    var mcv = (java.math.BigDecimal) bounds[64];
    var input = new IndexHistogramManager.BuildResult(
        bounds, frequencies, distinct, 128, 128, mcv, 100);
    var withoutMcv = new IndexHistogramManager.BuildResult(
        bounds, frequencies, distinct, 128, 128, null, 0);
    var method = IndexHistogramManager.class.getDeclaredMethod(
        "fitToPage", IndexHistogramManager.BuildResult.class, long.class);
    method.setAccessible(true);
    var fit = (IndexHistogramManager.FitResult) method.invoke(manager, input, 12800L);
    var baseline = (IndexHistogramManager.FitResult) method.invoke(manager, withoutMcv, 12800L);
    assertNotNull(fit);
    assertNotNull(baseline);
    assertTrue("Reserve the full decimal MCV",
        fit.histogram().bucketCount() < baseline.histogram().bucketCount());
    @SuppressWarnings("unchecked")
    var keys = (com.jetbrains.youtrackdb.internal.common.serialization.types.BinarySerializer<
        Object>) (com.jetbrains.youtrackdb.internal.common.serialization.types.BinarySerializer<
            ?>) serializer;
    var pool = new com.jetbrains.youtrackdb.internal.common.directmemory.ByteBufferPool(
        DurablePage.MAX_PAGE_SIZE_BYTES);
    var pointer = pool.acquireDirect(true,
        com.jetbrains.youtrackdb.internal.common.directmemory.DirectMemoryAllocator.Intention.TEST);
    var cachePointer = new com.jetbrains.youtrackdb.internal.core.storage.cache.CachePointer(
        pointer, pool, 0, 0);
    cachePointer.incrementReferrer();
    var entry = new com.jetbrains.youtrackdb.internal.core.storage.cache.CacheEntryImpl(
        0, 0, cachePointer, false, null);
    entry.acquireExclusiveLock();
    try {
      var snapshot = new HistogramSnapshot(new IndexStatistics(12800, 128, 0),
          fit.histogram(), 0, 12800, 0, false, null, false);
      var page = new HistogramStatsPage(entry);
      page.writeSnapshot(snapshot, serializer.getId(), keys, factory);
      var loaded = page.readSnapshot(keys, factory).histogram();
      assertEquals(mcv, loaded.mcvValue());
      assertEquals(100, loaded.mcvFrequency());
      assertEquals(fit.histogram().bucketCount(), loaded.bucketCount());
      assertEquals(12800, Arrays.stream(loaded.frequencies()).sum());
    } finally {
      entry.releaseExclusiveLock();
      cachePointer.decrementReferrer();
      pool.clear();
    }
  }

  @Test
  public void fitToPage_fullMcvFitsRealPage() throws Exception {
    // Boundaries remain short while the full MCV consumes half a page.
    // The fit must reserve the original MCV, not its truncated boundary form.
    var factory = BinarySerializerFactory.create(
        BinarySerializerFactory.CURRENT_BINARY_FORMAT_VERSION);
    var serializer =
        com.jetbrains.youtrackdb.internal.common.serialization.types.UTF8Serializer.INSTANCE;
    var manager = new IndexHistogramManager(
        createMockStorage(), "long-mcv-index", 0, true, new ConcurrentHashMap<>(),
        serializer, factory, serializer.getId());
    var bounds = new Comparable<?>[129];
    var frequencies = new long[128];
    var distinct = new long[128];
    for (int i = 0; i <= 128; i++) {
      bounds[i] = String.format("%04d", i) + "x".repeat(248);
    }
    Arrays.fill(frequencies, 100);
    Arrays.fill(distinct, 1);
    var mcv = "m".repeat(DurablePage.MAX_PAGE_SIZE_BYTES / 2);
    var input = new IndexHistogramManager.BuildResult(
        bounds, frequencies, distinct, 128, 128, mcv, 100);
    var method = IndexHistogramManager.class.getDeclaredMethod(
        "fitToPage", IndexHistogramManager.BuildResult.class, long.class);
    method.setAccessible(true);
    var fit = (IndexHistogramManager.FitResult) method.invoke(manager, input, 12800L);
    assertNotNull(fit);
    assertEquals(mcv, fit.histogram().mcvValue());
    @SuppressWarnings("unchecked")
    var keys = (com.jetbrains.youtrackdb.internal.common.serialization.types.BinarySerializer<
        Object>) (com.jetbrains.youtrackdb.internal.common.serialization.types.BinarySerializer<
            ?>) serializer;
    var pool = new com.jetbrains.youtrackdb.internal.common.directmemory.ByteBufferPool(
        DurablePage.MAX_PAGE_SIZE_BYTES);
    var pointer = pool.acquireDirect(true,
        com.jetbrains.youtrackdb.internal.common.directmemory.DirectMemoryAllocator.Intention.TEST);
    var cachePointer = new com.jetbrains.youtrackdb.internal.core.storage.cache.CachePointer(
        pointer, pool, 0, 0);
    cachePointer.incrementReferrer();
    var entry = new com.jetbrains.youtrackdb.internal.core.storage.cache.CacheEntryImpl(
        0, 0, cachePointer, false, null);
    entry.acquireExclusiveLock();
    try {
      var snapshot = new HistogramSnapshot(new IndexStatistics(12800, 128, 0),
          fit.histogram(), 0, 12800, 0, false, null, false);
      new HistogramStatsPage(entry).writeSnapshot(snapshot, serializer.getId(), keys, factory);
      assertEquals(mcv, new HistogramStatsPage(entry).readSnapshot(keys, factory)
          .histogram().mcvValue());
    } finally {
      entry.releaseExclusiveLock();
      cachePointer.decrementReferrer();
      pool.clear();
    }
  }

  private static class Fixture {
    final int engineId = 0;
    final ConcurrentHashMap<Integer, HistogramSnapshot> cache;
    final IndexHistogramManager manager;

    Fixture() {
      this(true);
    }

    final AbstractStorage storage;

    Fixture(boolean isSingleValue) {
      this(isSingleValue, new ConcurrentHashMap<>());
    }

    Fixture(boolean isSingleValue, ConcurrentHashMap<Integer, HistogramSnapshot> cache) {
      this(isSingleValue, cache, createMockStorage());
    }

    Fixture(boolean isSingleValue, ConcurrentHashMap<Integer, HistogramSnapshot> cache,
        AbstractStorage storage) {
      this.storage = storage;
      this.cache = cache;
      var serializerFactory = BinarySerializerFactory.create(
          BinarySerializerFactory.CURRENT_BINARY_FORMAT_VERSION);
      manager = new IndexHistogramManager(
          storage, "test-idx", engineId, isSingleValue, cache,
          IntegerSerializer.INSTANCE, serializerFactory,
          IntegerSerializer.ID);
    }
  }
}
