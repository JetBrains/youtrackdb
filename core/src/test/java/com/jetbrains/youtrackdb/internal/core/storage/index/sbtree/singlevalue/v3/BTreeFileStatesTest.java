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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.withSettings;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.exception.StorageException;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.index.CompositeKey;
import com.jetbrains.youtrackdb.internal.core.index.IndexesSnapshot;
import com.jetbrains.youtrackdb.internal.core.index.engine.v1.BTreeSingleValueIndexEngine;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal;
import com.jetbrains.youtrackdb.internal.core.serialization.serializer.binary.impl.index.IndexMultiValuKeySerializer;
import com.jetbrains.youtrackdb.internal.core.storage.cache.ReadCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.WriteCache;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationTestBridge;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsManager;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsTable;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.base.StorageComponent;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.AbstractPageWALRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.LogSequenceNumber;
import com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3.BTreeFileStates.State;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.AdditionalAnswers;

public class BTreeFileStatesTest {

  private static final String NAME = "stateTree";
  private static final String DATA = NAME + ".sbt";
  private static final String BUCKET = NAME + ".nbt";
  private static final PropertyTypeInternal[] TYPES = {
      PropertyTypeInternal.STRING, PropertyTypeInternal.LONG
  };
  private static final CompositeKey KEY = new CompositeKey("key", 1L);
  private static final RecordId VALUE = new RecordId(7, 11);
  private static final RecordId PRIVATE_VALUE = new RecordId(7, 22);

  @Rule
  public final TemporaryFolder directory = new TemporaryFolder();

  private YouTrackDBImpl db;
  private AbstractStorage storage;
  private AtomicOperationsManager operations;
  private ReadCache originalReads;
  private ReadCache reads;
  private boolean discardAfterUncertainApply;

  @Before
  public void openDiskDatabase() throws Exception {
    db = (YouTrackDBImpl) YourTracks.instance(directory.newFolder().getPath());
    db.create("fileStates", DatabaseType.DISK, "admin", "admin", "admin");
    try (var session = db.open("fileStates", "admin", "admin")) {
      storage = session.getStorage();
    }
    operations = storage.getAtomicOperationsManager();
    originalReads = storage.getReadCache();
    // Delegate to the real cache. Observe attempts before the cache can return a hit or miss.
    reads = mock(ReadCache.class,
        withSettings().defaultAnswer(AdditionalAnswers.delegatesTo(originalReads)));
    replaceCache(AbstractStorage.class, storage, reads);
    replaceCache(AtomicOperationsManager.class, operations, reads);
  }

  @After
  public void closeDatabase() throws Exception {
    if (originalReads != null) {
      replaceCache(AtomicOperationsManager.class, operations, originalReads);
      replaceCache(AbstractStorage.class, storage, originalReads);
    }
    if (db != null) {
      try {
        // An uncertain apply intentionally leaves the table entry in progress. Discard the
        // fixture instead of asking normal close to checkpoint that entry.
        if (discardAfterUncertainApply) {
          storage.delete();
        }
      } finally {
        db.close();
      }
    }
  }

  @Test
  public void endpointsDiscoverOnlyTheirDataFileBeforeAnyOrdinaryRead() throws Exception {
    for (Endpoint endpoint : Endpoint.values()) {
      var ids = createEmptyFiles();
      var tree = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
      operations.executeInsideAtomicOperation(op -> {
        var observed = observedOperation(op);
        for (boolean cold : new boolean[] {true, false}) {
          clearInvocations(reads, observed);
          assertThat(endpoint.read(tree, observed)).as(endpoint.name()).isNull();
          verify(observed).hasChangesForPage(ids[0], 0);
          verify(observed, never()).getOptimisticReadScope();
          verify(observed, never()).loadPageForRead(anyLong(), anyLong());
          if (cold) {
            verifyNoOrdinaryReads(ids[0]);
            verifySilentProbes(ids[0], 1);
          } else {
            verifyNoReadAttempts(ids[0]);
          }
          verifyNoReadAttempts(ids[1]);
        }
        tree.delete(op);
      });
    }
  }

  @Test
  public void populatedEndpointsReturnKeysAndVisibleValueInBothFormats() throws Exception {
    for (var policy : BTree.FormatPolicy.values()) {
      var tree = createPopulatedTree(policy);
      operations.executeInsideAtomicOperation(op -> {
        assertThat(tree.firstKey(op)).isEqualTo(KEY);
        var token = policy == BTree.FormatPolicy.LAZY_PAGES ? observeDataToken(tree) : null;
        clearInvocations(reads);
        for (var endpoint : Endpoint.values()) {
          var expected = switch (endpoint) {
            case FIRST, LAST, HISTOGRAM_FIRST -> KEY;
            case HISTOGRAM_VISIBLE -> VALUE;
            case FREE_PAGES -> null;
          };
          assertThat(endpoint.read(tree, op)).as(endpoint.name()).isEqualTo(expected);
          if (token != null) {
            verify(token).state();
            clearInvocations(token);
          }
        }
        verify(reads, never()).silentLoadForRead(eq(tree.getFileId()), anyInt(), any(),
            anyBoolean());
        tree.delete(op);
      });
    }
  }

  private enum Endpoint {
    FIRST, LAST, HISTOGRAM_FIRST, HISTOGRAM_VISIBLE, FREE_PAGES;

    Object read(BTree<CompositeKey> tree, AtomicOperation op) {
      return switch (this) {
        case FIRST -> tree.firstKey(op);
        case LAST -> tree.lastKey(op);
        case HISTOGRAM_FIRST -> tree.firstKeyForHistogram(op, () -> {
        });
        case HISTOGRAM_VISIBLE ->
            tree.getVisibleForHistogram(new CompositeKey("key"), snapshot(), op, () -> {
            });
        case FREE_PAGES -> {
          tree.assertFreePages(op);
          yield null;
        }
      };
    }
  }

  @Test
  public void allCursorFactoriesDeferDiscoveryUntilFetchAndEndOnAnEmptyBatch() throws Exception {
    for (var cursor : Cursor.values()) {
      var ids = createEmptyFiles();
      var tree = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
      operations.executeInsideAtomicOperation(op -> {
        var observed = observedOperation(op);
        for (boolean cold : new boolean[] {true, false}) {
          clearInvocations(reads, observed);
          try (var stream = cursor.open(tree, observed, () -> {
          })) {
            var entries = stream.spliterator();
            verifyNoReadAttempts(ids[0]);
            verifyNoReadAttempts(ids[1]);
            verify(observed, never()).hasChangesForPage(anyLong(), anyLong());

            assertThat(entries.tryAdvance(ignored -> {
              throw new AssertionError("Unexpected entry from " + cursor);
            })).as(cursor.name()).isFalse();
            verify(observed).hasChangesForPage(ids[0], 0);
            if (cold) {
              verifyNoOrdinaryReads(ids[0]);
              verifySilentProbes(ids[0], 1);
            } else {
              verifyNoReadAttempts(ids[0]);
            }
            verifyNoReadAttempts(ids[1]);

            clearInvocations(observed, reads);
            assertThat(entries.tryAdvance(ignored -> {
            })).isFalse();
            verifyNoInteractions(observed, reads);
          }
        }
        tree.delete(op);
      });
    }
  }

  @Test
  public void cursorCreatedBeforePutSeesThePutAndChecksStateOncePerRealFetch() throws Exception {
    var tree = newTree(BTree.FormatPolicy.LAZY_PAGES, storage);
    operations.executeInsideAtomicOperation(
        op -> tree.create(op, new IndexMultiValuKeySerializer(), TYPES, TYPES.length));
    // Warm the committed token before wrapping it so the spy counts only ordinary state reads.
    operations.executeInsideAtomicOperation(op -> assertThat(tree.firstKey(op)).isNull());
    var files = binding(tree);
    var token = mock(BTreeFileStates.File.class,
        withSettings().defaultAnswer(AdditionalAnswers.delegatesTo(files.data())));
    field(BTree.class, "fileStates").set(tree,
        new BTreeFileStates.Binding(token, files.nullBucket()));

    int batch = GlobalConfiguration.INDEX_CURSOR_PREFETCH_SIZE.getValueAsInteger();
    operations.executeInsideAtomicOperation(op -> {
      clearInvocations(token, reads);
      try (var asc = tree.iterateEntriesMajor(KEY, true, true, op);
          var desc =
              tree.iterateEntriesMinor(new CompositeKey("key", (long) batch), true, false, op)) {
        var forward = asc.spliterator();
        var backward = desc.spliterator();
        verifyNoInteractions(token, reads);
        for (int row = 0; row <= batch; row++) {
          tree.put(op, new CompositeKey("key", (long) row), new RecordId(7, row));
        }
        for (int row = 0; row < batch; row++) {
          int expected = row;
          assertThat(forward.tryAdvance(
              entry -> assertThat(entry.second()).isEqualTo(new RecordId(7, expected + 1))))
              .isTrue();
          assertThat(backward.tryAdvance(
              entry -> assertThat(entry.second()).isEqualTo(new RecordId(7, batch - expected))))
              .isTrue();
        }
        verify(token, times(2)).state();
        assertThat(
            backward.tryAdvance(entry -> assertThat(entry.second()).isEqualTo(new RecordId(7, 0))))
            .isTrue();
        verify(token, times(3)).state();
        assertThat(forward.tryAdvance(ignored -> {
        })).isFalse();
        verify(token, times(4)).state();
      }

      clearInvocations(token);
      var guardCalls = new AtomicInteger();
      var retired = new IllegalStateException("read retired during refill");
      try (var guarded = tree.iterateEntriesMajorForHistogram(KEY, true, op, () -> {
        int previousCalls = guardCalls.getAndIncrement();
        verify(token, times(previousCalls)).state();
        if (previousCalls == 1) {
          throw retired;
        }
      })) {
        var cursor = guarded.spliterator();
        for (int row = 0; row < batch; row++) {
          int expected = row;
          assertThat(cursor.tryAdvance(
              entry -> assertThat(entry.second()).isEqualTo(new RecordId(7, expected + 1))))
              .isTrue();
        }
        assertThatThrownBy(() -> cursor.tryAdvance(ignored -> {
        })).isSameAs(retired);
        assertThat(guardCalls.get()).isEqualTo(2);
        verify(token).state();
      }
    });
  }

  @Test
  public void populatedCursorRefillsReadStateUnderSharedHoldBeforeLoadingSavedPage()
      throws Exception {
    var tree = createPopulatedTree(BTree.FormatPolicy.LAZY_PAGES);
    int batch = GlobalConfiguration.INDEX_CURSOR_PREFETCH_SIZE.getValueAsInteger();
    operations.executeInsideAtomicOperation(op -> {
      for (int row = 0; row <= batch; row++) {
        tree.put(op, new CompositeKey("row", (long) row), new RecordId(7, row));
      }
    });
    var start = new CompositeKey("row", 0L);
    var end = new CompositeKey("row", (long) batch);
    operations.executeInsideAtomicOperation(op -> assertThat(tree.firstKey(op)).isEqualTo(KEY));
    var realToken = binding(tree).data();
    var token = observeDataToken(tree);
    doAnswer(call -> {
      assertThat(tree.isSharedOwner()).as("cursor state decision holds the shared lock").isTrue();
      return realToken.state();
    }).when(token).state();

    operations.executeInsideAtomicOperation(op -> {
      for (boolean ascending : new boolean[] {true, false}) {
        var observed = observedOperation(op);
        try (var stream = tree.iterateEntriesBetween(start, true, end, true, ascending, observed)) {
          var cursor = stream.spliterator();
          for (int row = 0; row < batch; row++) {
            int expected = ascending ? row : batch - row;
            assertThat(cursor.tryAdvance(
                entry -> assertThat(entry.second()).isEqualTo(new RecordId(7, expected)))).isTrue();
          }
          clearInvocations(token, observed);
          // Sample at the load boundary so an early load cannot hide behind a later one.
          doAnswer(call -> {
            verify(token).state();
            return op.loadPageForRead(call.getArgument(0), call.getArgument(1));
          }).when(observed).loadPageForRead(eq(tree.getFileId()), anyLong());
          int expected = ascending ? batch : 0;
          assertThat(cursor
              .tryAdvance(entry -> assertThat(entry.second()).isEqualTo(new RecordId(7, expected))))
              .isTrue();
          verify(token).state();
          verify(observed, atLeastOnce())
              .loadPageForRead(eq(tree.getFileId()), anyLong());
          clearInvocations(token);
        }
      }
    });
  }

  private enum Cursor {
    VISIBLE, KEYS, ALL, MINOR_ASC, MINOR_DESC, MAJOR_ASC, MAJOR_DESC, BETWEEN_ASC, BETWEEN_DESC, HISTOGRAM;

    Stream<?> open(BTree<CompositeKey> tree, AtomicOperation op, Runnable guard) {
      return switch (this) {
        case VISIBLE -> tree.getVisibleStream(new CompositeKey("key"), snapshot(), op);
        case KEYS -> tree.keyStream(op);
        case ALL -> tree.allEntries(op);
        case MINOR_ASC -> tree.iterateEntriesMinor(KEY, true, true, op);
        case MINOR_DESC -> tree.iterateEntriesMinor(KEY, true, false, op);
        case MAJOR_ASC -> tree.iterateEntriesMajor(KEY, true, true, op);
        case MAJOR_DESC -> tree.iterateEntriesMajor(KEY, true, false, op);
        case BETWEEN_ASC -> tree.iterateEntriesBetween(KEY, true, KEY, true, true, op);
        case BETWEEN_DESC -> tree.iterateEntriesBetween(KEY, true, KEY, true, false, op);
        case HISTOGRAM -> tree.iterateEntriesMajorForHistogram(KEY, true, op, guard);
      };
    }
  }

  @Test
  public void histogramGuardRefusesAnEmptyReadBeforeAnyDiscoveryAndStillRunsOnWarmEmpty()
      throws Exception {
    var ids = createEmptyFiles();
    var tree = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    operations.executeInsideAtomicOperation(op -> {
      var rejected = new IllegalStateException("read retired");
      Runnable refuse = () -> {
        throw rejected;
      };
      for (boolean cold : new boolean[] {true, false}) {
        clearInvocations(reads);
        assertThatThrownBy(() -> tree.firstKeyForHistogram(op, refuse)).isSameAs(rejected);
        assertThatThrownBy(
            () -> tree.getVisibleForHistogram(new CompositeKey("key"), snapshot(), op, refuse))
            .isSameAs(rejected);
        assertThatThrownBy(() -> Cursor.HISTOGRAM.open(tree, op, refuse).count())
            .isSameAs(rejected);
        var guardRuns = new AtomicInteger();
        assertThat(tree.getVisibleForHistogram(new CompositeKey(), snapshot(), op,
            guardRuns::incrementAndGet)).isNull();
        assertThat(guardRuns.get()).isEqualTo(1);
        verifyNoReadAttempts(ids[0]);
        verifyNoReadAttempts(ids[1]);
        assertThat(binding(tree).data().state())
            .isEqualTo(cold ? State.UNKNOWN : State.UNINITIALISED);
        assertThat(tree.firstKeyForHistogram(op, guardRuns::incrementAndGet)).isNull();
        assertThat(Cursor.HISTOGRAM.open(tree, op, guardRuns::incrementAndGet).count()).isZero();
        assertThat(guardRuns.get()).isEqualTo(3);
      }
    });
  }

  @Test
  public void histogramLookupCapturesSnapshotBeforeColdAndWarmStateDecisions() throws Exception {
    createEmptyFiles();
    var tree = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    var token = observeDataToken(tree);
    operations.executeInsideAtomicOperation(op -> {
      var observed = observedOperation(op);
      for (int call = 0; call < 2; call++) {
        clearInvocations(token, observed);
        assertThat(Endpoint.HISTOGRAM_VISIBLE.read(tree, observed)).isNull();
        var order = inOrder(observed, token);
        order.verify(observed).getAtomicOperationsSnapshot();
        order.verify(token, times(call == 0 ? 2 : 1)).state();
        verify(token, times(call == 0 ? 2 : 1)).state();
      }
    });
  }

  @Test
  public void remainingReadsKeepTheInactiveAndPendingDeletionFailures() throws Exception {
    var ids = createEmptyFiles();
    var tree = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    var eager = loadedTree(BTree.FormatPolicy.EAGER_PAGES);
    var closed = operations.calculateInsideAtomicOperation(op -> {
      assertThat(tree.firstKey(op)).isNull();
      return op;
    });
    assertSameReadFailure(() -> eager.firstKey(closed), () -> tree.firstKey(closed));
    operations.executeInsideAtomicOperation(op -> {
      op.deleteFile(ids[0]);
      clearInvocations(reads);
      assertThatThrownBy(() -> tree.firstKey(op)).hasMessageContaining("is deleted");
      var deleted = "File with id " + ids[0] + " is deleted.";
      assertThatThrownBy(() -> tree.remove(op, KEY)).rootCause().hasMessageStartingWith(deleted);
      assertThatThrownBy(() -> tree.setApproximateEntriesCount(op, 0)).rootCause()
          .hasMessageStartingWith(deleted);
      assertThatThrownBy(() -> tree.addToApproximateEntriesCount(op, 0)).rootCause()
          .hasMessageStartingWith(deleted);
      assertThatThrownBy(() -> tree.addToApproximateEntriesCount(op, 1)).rootCause()
          .hasMessageStartingWith(deleted);
      verifyNoReadAttempts(ids[0]);
      op.rollbackInProgress();
    });
  }

  @Test
  public void removalSerializesBeforeDiscoveryEvenForAnEmptyTree() throws Exception {
    var ids = createEmptyFiles();
    var tree = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    operations.executeInsideAtomicOperation(op -> {
      clearInvocations(reads);
      var invalid = new CompositeKey("key", new Object());
      assertThatThrownBy(() -> tree.remove(op, invalid)).isInstanceOf(RuntimeException.class);
      verifyNoReadAttempts(ids[0]);
      verifyNoReadAttempts(ids[1]);
      assertThat(binding(tree).data().state()).isEqualTo(State.UNKNOWN);
    });
  }

  @Test
  public void privatePagesRemainUsableForEndpointsRemovalAndCounts() throws Exception {
    var tree = newTree(BTree.FormatPolicy.LAZY_PAGES, storage);
    operations.executeInsideAtomicOperation(op -> {
      populateNewTree(tree, op);
      clearInvocations(reads);
      assertThat(tree.firstKey(op)).isEqualTo(KEY);
      tree.setApproximateEntriesCount(op, 15);
      tree.addToApproximateEntriesCount(op, -2);
      assertThat(tree.getApproximateEntriesCount(op)).isEqualTo(13);
      assertThat(tree.remove(op, KEY)).isEqualTo(VALUE);
      assertThat(tree.remove(op, null)).isEqualTo(VALUE);
      verifyNoReadAttempts(tree.getFileId());
    });
  }

  @Test
  public void rawNullRemovalUsesTheBucketEvenWhenDataIsInitialised() throws Exception {
    var tree = createPopulatedTree(BTree.FormatPolicy.EAGER_PAGES);
    var id = tree.getFileId();
    operations.executeInsideAtomicOperation(op -> op.deleteFile(op.loadFile(BUCKET)));
    long emptyBucket = operations.calculateInsideAtomicOperation(op -> op.addFile(BUCKET));
    var lazy = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    operations.executeInsideAtomicOperation(op -> {
      var observed = observedOperation(op);
      assertThat(lazy.firstKey(op)).isEqualTo(KEY);
      clearInvocations(reads);
      assertThat(lazy.remove(observed, null)).isNull();
      verifyNoOrdinaryReads(emptyBucket);
      verifySilentProbes(emptyBucket, 1);
      verifyNoReadAttempts(id);
      verifyNoWriteAttempts(observed);
      assertThat(lazy.size(op)).isEqualTo(2);
    });
  }

  @Test
  public void rawNullRemovalReportsPendingDeletionOfRememberedEmptyBucket() throws Exception {
    var ids = createEmptyFiles();
    var tree = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    operations.executeInsideAtomicOperation(op -> {
      assertThat(tree.get(null, op)).isNull();
      assertThat(binding(tree).nullBucket().state()).isEqualTo(State.UNINITIALISED);
      op.deleteFile(ids[1]);
      var observed = observedOperation(op);
      clearInvocations(reads);
      assertThatThrownBy(() -> tree.remove(observed, null)).rootCause()
          .hasMessageStartingWith("File with id " + ids[1] + " is deleted.");
      verifyNoReadAttempts(ids[0]);
      verifyNoReadAttempts(ids[1]);
      verify(observed, never()).allocatePageForWrite(anyLong(), anyLong());
      // The public page-change query also returns true for deletions.
      var changes = (Map<?, ?>) field(op.getClass(), "fileChanges").get(op);
      assertThat(changes.containsKey(ids[1])).as("no bucket overlay after deletion").isFalse();
      op.rollbackInProgress();
    });
  }

  @Test
  public void rawNullRemovalIgnoresZeroDataMarker() throws Exception {
    var tree = treeWithZeroDataMarker();
    operations.executeInsideAtomicOperation(op -> {
      assertThat(tree.firstKey(op)).isNull();
      assertThat(tree.get(null, op)).isEqualTo(VALUE);
      assertThat(tree.remove(op, null)).isEqualTo(VALUE);
      assertThat(tree.get(null, op)).isNull();
    });
  }

  @Test
  public void bothEmptyRemovalsAndZeroCountWritesLeaveNoOverlayOrPageWal() throws Exception {
    var ids = createEmptyFiles();
    var tree = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    var wal = storage.getWALInstance();
    var before = wal.end();
    for (boolean cold : new boolean[] {true, false}) {
      operations.executeInsideAtomicOperation(op -> {
        var observed = observedOperation(op);
        clearInvocations(reads);
        assertThat(tree.remove(observed, KEY)).isNull();
        assertThat(tree.remove(observed, null)).isNull();
        tree.setApproximateEntriesCount(observed, 0);
        tree.addToApproximateEntriesCount(observed, 0);
        verifyNoWriteAttempts(observed);
        for (long id : ids) {
          assertThat(op.hasChangesForPage(id, 0)).isFalse();
          assertThat(op.hasChangesForPage(id, 1)).isFalse();
          if (cold) {
            verifyNoOrdinaryReads(id);
            verifySilentProbes(id, 1);
          } else {
            verifyNoReadAttempts(id);
          }
        }
      });
    }
    assertThat(pageWalSince(before, ids)).isEmpty();
    for (long id : ids) {
      assertThat(storage.getWriteCache().getFilledUpTo(id)).isZero();
    }
  }

  @Test
  public void coldAbsoluteZeroCountOnPageFreeDataDoesNotWrite() throws Exception {
    checkColdZeroCountOnPageFreeData(ZeroCount.ABSOLUTE);
  }

  @Test
  public void coldZeroCountDeltaOnPageFreeDataDoesNotWrite() throws Exception {
    checkColdZeroCountOnPageFreeData(ZeroCount.DELTA);
  }

  private void checkColdZeroCountOnPageFreeData(ZeroCount writer) throws Exception {
    var ids = createEmptyFiles();
    var tree = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    var before = storage.getWALInstance().end();
    operations.executeInsideAtomicOperation(op -> {
      var observed = observedOperation(op);
      assertThat(binding(tree).data().state()).isEqualTo(State.UNKNOWN);
      clearInvocations(reads);
      writer.write(tree, observed);
      verifyEmptyDataAccess(observed, ids[0], ids[1], true);
      for (long id : ids) {
        assertThat(op.hasChangesForPage(id, 0)).isFalse();
        assertThat(op.hasChangesForPage(id, 1)).isFalse();
      }
    });
    assertThat(pageWalSince(before, ids)).isEmpty();
    assertThat(storage.getWriteCache().getFilledUpTo(ids[0])).isZero();
  }

  @Test
  public void coldAbsoluteZeroCountOnPopulatedDataResetsSeededCount() throws Exception {
    checkColdZeroCountOnPopulatedData(ZeroCount.ABSOLUTE, 0);
  }

  @Test
  public void coldZeroCountDeltaOnPopulatedDataKeepsSeededCount() throws Exception {
    checkColdZeroCountOnPopulatedData(ZeroCount.DELTA, 7);
  }

  private void checkColdZeroCountOnPopulatedData(ZeroCount writer, long expected) throws Exception {
    var tree = createPopulatedTree(BTree.FormatPolicy.LAZY_PAGES);
    long id = tree.getFileId();
    operations.executeInsideAtomicOperation(
        op -> updateEntryPoint(op, id, entry -> entry.setApproximateEntriesCount(7)));
    operations.executeInsideAtomicOperation(op -> {
      var observed = observedOperation(op);
      assertThat(binding(tree).data().state()).isEqualTo(State.UNKNOWN);
      clearInvocations(reads);
      writer.write(tree, observed);
      verifySilentProbes(id, 1);
      verify(observed).loadPageForWrite(id, 0, 1, true);
      assertThat(tree.getApproximateEntriesCount(op)).isEqualTo(expected);
    });
  }

  private enum ZeroCount {
    ABSOLUTE, DELTA;

    void write(BTree<CompositeKey> tree, AtomicOperation op) {
      switch (this) {
        case ABSOLUTE -> tree.setApproximateEntriesCount(op, 0);
        case DELTA -> tree.addToApproximateEntriesCount(op, 0);
      }
    }
  }

  @Test
  public void nonzeroCountWritesRejectBeforeWriteLoadButRetainAbsoluteArgumentCheck()
      throws Exception {
    var ids = createEmptyFiles();
    var tree = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    operations.executeInsideAtomicOperation(op -> {
      var observed = observedOperation(op);
      clearInvocations(reads);
      assertThatThrownBy(() -> tree.setApproximateEntriesCount(observed, -2))
          .isInstanceOf(AssertionError.class).hasMessageContaining("negative count");
      verifyNoReadAttempts(ids[0]);

      assertCountWriteFailure(() -> tree.setApproximateEntriesCount(observed, 19), 19);
      verifyNoOrdinaryReads(ids[0]);
      verifySilentProbes(ids[0], 1);
      clearInvocations(reads);
      assertCountWriteFailure(() -> tree.addToApproximateEntriesCount(observed, -11), -11);
      assertCountWriteFailure(() -> tree.addToApproximateEntriesCount(observed, 3), 3);
      verifyNoReadAttempts(ids[0]);
      verifyNoReadAttempts(ids[1]);
      verifyNoWriteAttempts(observed);
    });
  }

  @Test
  public void populatedCountAndRemovalControlsChangePagesAndLogTheChanges() throws Exception {
    for (var policy : BTree.FormatPolicy.values()) {
      var tree = createPopulatedTree(policy);
      var ids = operations
          .calculateInsideAtomicOperation(op -> new long[] {tree.getFileId(), op.loadFile(BUCKET)});
      var before = storage.getWALInstance().end();
      operations.executeInsideAtomicOperation(op -> {
        var observed = observedOperation(op);
        tree.setApproximateEntriesCount(observed, 7);
        tree.addToApproximateEntriesCount(observed, 4);
        assertThat(tree.getApproximateEntriesCount(op)).isEqualTo(11);
        tree.addToApproximateEntriesCount(observed, 0);
        assertThat(tree.getApproximateEntriesCount(op)).isEqualTo(11);
        tree.setApproximateEntriesCount(observed, 0);
        verify(observed, times(4)).loadPageForWrite(ids[0], 0, 1, true);
        assertThat(tree.getApproximateEntriesCount(op)).isZero();
        assertThat(tree.remove(op, KEY)).isEqualTo(VALUE);
        assertThat(tree.remove(op, null)).isEqualTo(VALUE);
        assertThat(tree.size(op)).isZero();
      });
      assertThat(pageWalSince(before, ids)).contains(ids[0], ids[1]);
      operations.executeInsideAtomicOperation(tree::delete);
    }
  }

  @Test
  public void lazyRecoverySkipReadsNoPageOrStateAndRunsSiblingHookOnRealZeroExtent()
      throws Exception {
    checkLazyRecoverySkipOnRealZeroExtent(false);
  }

  @Test
  public void lazyRecoverySkipIgnoresRememberedEmptyStateOnRealZeroExtent() throws Exception {
    checkLazyRecoverySkipOnRealZeroExtent(true);
  }

  private void checkLazyRecoverySkipOnRealZeroExtent(boolean warm) throws Exception {
    var ids = createEmptyFiles();
    var siblings = new AtomicInteger();
    var tree = spy(loadedTree(BTree.FormatPolicy.LAZY_PAGES));
    var hook = StorageComponent.class.getDeclaredMethod("verifyAndTruncateOrphansSiblings",
        AtomicOperation.class, ReadCache.class, WriteCache.class);
    hook.setAccessible(true);
    var stubbing = doAnswer(call -> {
      verifyNoReadAttempts(ids[0]);
      siblings.incrementAndGet();
      return null;
    }).when(tree);
    hook.invoke(stubbing, any(AtomicOperation.class), eq(reads), eq(storage.getWriteCache()));
    var token = observeDataToken(tree);
    operations.executeInsideAtomicOperation(op -> {
      if (warm) {
        assertThat(tree.firstKey(op)).isNull();
      }
      var expectedState = warm ? State.UNINITIALISED : State.UNKNOWN;
      assertThat(token.state()).isEqualTo(expectedState);
      var observed = observedOperation(op);
      clearInvocations(reads, token);
      tree.verifyAndTruncateOrphans(observed, reads, storage.getWriteCache());
      verify(observed).filledUpTo(ids[0]);
      verify(observed, never()).loadPageForRead(anyLong(), anyLong());
      verify(reads, never()).shrinkFile(anyLong(), anyLong(), any());
      verifyNoReadAttempts(ids[0]);
      verifyNoReadAttempts(ids[1]);
      verifyNoInteractions(token);
      var filesAfterTrim = binding(tree);
      assertThat(filesAfterTrim).as("file-state binding after trim").isNotNull();
      assertThat(filesAfterTrim.data().state()).isEqualTo(expectedState);
      assertThat(siblings.get()).isEqualTo(1);
    });
    assertThat(storage.getWriteCache().getFilledUpTo(ids[0])).isZero();
  }

  private static void assertCountWriteFailure(Runnable write, long value) {
    assertThatThrownBy(write::run).hasRootCauseInstanceOf(CellBTreeSingleValueV3Exception.class)
        .rootCause().hasMessageStartingWith("Cannot write approximate entry count value " + value
            + " to uninitialised B-tree " + NAME + ".");
  }

  private List<Long> pageWalSince(LogSequenceNumber start, long... ids) throws IOException {
    var wal = storage.getWALInstance();
    var fileIds = new ArrayList<Long>();
    wal.flush();
    var records = wal.next(start, 128);
    while (!records.isEmpty()) {
      for (var record : records) {
        if (record instanceof AbstractPageWALRecord page
            && (page.getFileId() == ids[0] || page.getFileId() == ids[1])) {
          fileIds.add(page.getFileId());
        }
      }
      records = wal.next(records.getLast().getLsn(), 128);
    }
    return fileIds;
  }

  private static AtomicOperation observedOperation(AtomicOperation operation) {
    return mock(AtomicOperation.class,
        withSettings().defaultAnswer(AdditionalAnswers.delegatesTo(operation)));
  }

  private static void verifyNoWriteAttempts(AtomicOperation operation) throws IOException {
    verify(operation, never()).loadPageForWrite(anyLong(), anyLong(), anyInt(), anyBoolean());
    verify(operation, never()).allocatePageForWrite(anyLong(), anyLong());
  }

  @Test
  public void fiveRememberedEmptyReadsDoNotAttemptAnyPageLoad() throws Exception {
    var ids = createEmptyFiles();
    var tree = loadedTree(BTree.FormatPolicy.LAZY_PAGES);

    operations.executeInsideAtomicOperation(op -> {
      clearInvocations(reads);
      assertThat(tree.getVisible(new CompositeKey(), snapshot(), op)).isNull();
      verifyNoReadAttempts(ids[0]);
      assertThat(binding(tree).data().state()).isEqualTo(State.UNKNOWN);

      assertThat(tree.get(KEY, op)).isNull();
      verifySilentProbes(ids[0], 1);
      assertThat(binding(tree).nullBucket().state()).isEqualTo(State.UNKNOWN);
      assertThat(tree.get(null, op)).isNull();
      verifySilentProbes(ids[1], 1);
      verifyNoOrdinaryReads(ids[0]);
      verifyNoOrdinaryReads(ids[1]);
    });

    var replacement = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    assertThat(binding(replacement).data()).isSameAs(binding(tree).data());
    assertThat(binding(replacement).nullBucket()).isSameAs(binding(tree).nullBucket());
    operations.executeInsideAtomicOperation(op -> {
      clearInvocations(reads);
      assertThat(replacement.get(KEY, op)).isNull();
      assertThat(replacement.get(null, op)).isNull();
      assertThat(replacement.getVisible(new CompositeKey("key"), snapshot(), op)).isNull();
      assertThat(replacement.size(op)).isZero();
      assertThat(replacement.getApproximateEntriesCount(op)).isZero();
      verifyNoReadAttempts(ids[0]);
      verifyNoReadAttempts(ids[1]);
    });
    assertThat(storage.getWriteCache().exists(ids[0])).isTrue();
    assertThat(storage.getWriteCache().exists(ids[1])).isTrue();
    assertThat(storage.getWriteCache().getFilledUpTo(ids[0])).isZero();
    assertThat(storage.getWriteCache().getFilledUpTo(ids[1])).isZero();
  }

  @Test
  public void committedZeroMarkerDecidesDataEvenWithPagesAndDoesNotChangeNullState()
      throws Exception {
    var tree = createPopulatedTree(BTree.FormatPolicy.LAZY_PAGES);
    var files = binding(tree);
    operations.executeInsideAtomicOperation(op -> updateEntryPoint(op, tree.getFileId(),
        entry -> entry.setPagesSize(0)));

    operations.executeInsideAtomicOperation(op -> {
      clearInvocations(reads);
      assertThat(tree.size(op)).isZero();
      assertThat(tree.get(KEY, op)).isNull();
      assertThat(files.data().state()).isEqualTo(State.UNINITIALISED);
      assertThat(files.nullBucket().state()).isEqualTo(State.UNKNOWN);
      verifySilentProbes(tree.getFileId(), 1);
      verifyNoOrdinaryReads(tree.getFileId());

      assertThat(tree.get(null, op)).isEqualTo(VALUE);
      assertThat(files.nullBucket().state()).isEqualTo(State.INITIALISED);
      assertThat(files.data().state()).isEqualTo(State.UNINITIALISED);
    });
  }

  @Test
  public void remainingDataAccessesHonorCommittedZeroMarkerWithPopulatedRoot() throws Exception {
    for (var endpoint : Endpoint.values()) {
      checkZeroMarkerAccess((tree, op) -> {
        assertThat(endpoint.read(tree, op)).as(endpoint.name()).isNull();
        verify(op, never()).getOptimisticReadScope();
      });
    }
    for (var cursor : List.of(Cursor.MAJOR_ASC, Cursor.MINOR_DESC)) {
      checkZeroMarkerAccess((tree, op) -> {
        try (var stream = cursor.open(tree, op, () -> {
        })) {
          assertThat(stream.count()).as(cursor.name()).isZero();
        }
      });
    }
    checkZeroMarkerAccess((tree, op) -> assertThat(tree.remove(op, KEY)).isNull());
    for (var writer : ZeroCount.values()) {
      checkZeroMarkerAccess(writer::write);
    }
  }

  private void checkZeroMarkerAccess(
      BiConsumer<BTree<CompositeKey>, AtomicOperation> access) throws Exception {
    var tree = treeWithZeroDataMarker();
    long id = tree.getFileId();
    long bucketId = binding(tree).nullBucket().id();
    assertThat(storage.getWriteCache().getFilledUpTo(id)).isGreaterThan(1);
    var before = storage.getWALInstance().end();
    operations.executeInsideAtomicOperation(op -> {
      var observed = observedOperation(op);
      assertThat(binding(tree).data().state()).isEqualTo(State.UNKNOWN);
      for (boolean cold : new boolean[] {true, false}) {
        clearInvocations(reads, observed);
        access.accept(tree, observed);
        verifyEmptyDataAccess(observed, id, bucketId, cold);
        assertThat(op.hasChangesForPage(id, 0)).isFalse();
        assertThat(op.hasChangesForPage(id, 1)).isFalse();
      }
    });
    assertThat(pageWalSince(before, id, bucketId)).isEmpty();
    operations.executeInsideAtomicOperation(tree::delete);
  }

  private BTree<CompositeKey> treeWithZeroDataMarker() throws IOException {
    var tree = createPopulatedTree(BTree.FormatPolicy.LAZY_PAGES);
    operations.executeInsideAtomicOperation(op -> updateEntryPoint(op, tree.getFileId(),
        entry -> entry.setPagesSize(0)));
    return tree;
  }

  private void verifyEmptyDataAccess(AtomicOperation observed, long id, long bucketId, boolean cold)
      throws IOException {
    verify(observed, never()).loadPageForRead(anyLong(), anyLong());
    verifyNoWriteAttempts(observed);
    verifyNoOrdinaryReads(id);
    verifySilentProbes(id, cold ? 1 : 0);
    verifyNoReadAttempts(bucketId);
  }

  @Test
  public void throwingProbeLeavesStateUnknownAndAnotherHandleRetries() throws Exception {
    var tree = createPopulatedTree(BTree.FormatPolicy.LAZY_PAGES);
    var other = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    var id = tree.getFileId();
    operations.executeInsideAtomicOperation(op -> updateEntryPoint(op, id,
        entry -> entry.setPagesSize(2)));
    var failure = new StorageException(storage.getName(), "Cannot read committed page");
    failure.initCause(new IOException("Disk read failed"));
    doThrow(failure).doAnswer(call -> originalReads.silentLoadForRead(id, 0,
        storage.getWriteCache(), true)).when(reads).silentLoadForRead(
            id, 0, storage.getWriteCache(), true);

    operations.executeInsideAtomicOperation(op -> {
      assertThatThrownBy(() -> tree.size(op)).isSameAs(failure);
      assertThat(binding(other).data().state()).isEqualTo(State.UNKNOWN);
      assertThat(other.size(op)).isEqualTo(2);
      assertThat(binding(tree).data().state()).isEqualTo(State.INITIALISED);
      verifySilentProbes(id, 2);
    });
  }

  @Test
  public void committedEmptyFileRemainsEmptyWithOnlyPrivatePageOne() throws Exception {
    var ids = createEmptyFiles();
    var tree = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    operations.executeInsideAtomicOperation(op -> {
      var privatePage = op.allocatePageForWrite(ids[0], 1);
      op.releasePageFromWrite(privatePage);
      assertThat(op.filledUpTo(ids[0])).isEqualTo(2);
      assertThat(op.hasChangesForPage(ids[0], 0)).isFalse();
      assertThat(op.hasChangesForPage(ids[0], 1)).isTrue();
      var observed = observedOperation(op);
      assertThat(tree.size(observed)).isZero();
      assertThat(binding(tree).data().state()).isEqualTo(State.UNINITIALISED);
      verify(observed, never()).loadPageForRead(anyLong(), anyLong());
      verifyNoOrdinaryReads(ids[0]);
      verifySilentProbes(ids[0], 1);
      op.rollbackInProgress();
    });
    assertThat(storage.getWriteCache().getFilledUpTo(ids[0])).isZero();
  }

  @Test
  public void failedBindOfSecondFileRegistersNeitherAndRetryChecksBoth() throws Exception {
    var ids = createEmptyFiles();
    var cache = mock(WriteCache.class);
    var failure = new StorageException(storage.getName(), "Cannot check file existence");
    doReturn(true).when(cache).exists(ids[0]);
    doThrow(failure).doReturn(true).when(cache).exists(ids[1]);
    var registry = new BTreeFileStates.Registry(cache);

    assertThatThrownBy(() -> registry.bind(ids[0], ids[1])).isSameAs(failure);
    assertThat(boundTokens(registry)).isEmpty();

    var binding = registry.bind(ids[0], ids[1]);
    verify(cache, times(2)).exists(ids[0]);
    verify(cache, times(2)).exists(ids[1]);
    assertThat(binding.data().state()).isEqualTo(State.UNKNOWN);
    assertThat(binding.nullBucket().state()).isEqualTo(State.UNKNOWN);
  }

  @Test
  public void forcedOptimisticFailureDoesNotReachEitherReadBranchOnKnownEmptyFiles()
      throws Exception {
    var ids = createEmptyFiles();
    var tree = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    operations.executeInsideAtomicOperation(op -> {
      assertThat(tree.size(op)).isZero();
      assertThat(tree.get(null, op)).isNull();
    });
    doReturn(null).when(reads).getCacheEntryOptimistic(anyLong(), anyLong());

    operations.executeInsideAtomicOperation(op -> {
      var observed = mock(AtomicOperation.class,
          withSettings().defaultAnswer(AdditionalAnswers.delegatesTo(op)));
      var actions = java.util.List.<Runnable>of(
          () -> assertThat(tree.get(KEY, observed)).isNull(),
          () -> assertThat(tree.get(null, observed)).isNull(),
          () -> assertThat(tree.getVisible(new CompositeKey("key"), snapshot(), observed)).isNull(),
          () -> assertThat(tree.size(observed)).isZero(),
          () -> assertThat(tree.getApproximateEntriesCount(observed)).isZero());
      // A speculative result would fail validation even if its callback did not load a page.
      tree.getApplyPhaseEpoch().enterApplyPhase();
      try {
        for (int i = 0; i < actions.size(); i++) {
          long id = ids[i == 1 ? 1 : 0];
          clearInvocations(observed, reads);
          actions.get(i).run();
          verify(observed).hasChangesForPage(anyLong(), anyLong());
          verify(observed).hasChangesForPage(id, 0);
          verify(observed, never()).getOptimisticReadScope();
          verify(observed, never()).loadPageForRead(anyLong(), anyLong());
          verifyNoReadAttempts(ids[0]);
          verifyNoReadAttempts(ids[1]);
        }
      } finally {
        tree.getApplyPhaseEpoch().exitApplyPhase();
      }
    });
    for (long id : ids) {
      assertThat(storage.getWriteCache().getFilledUpTo(id)).isZero();
    }
  }

  @Test
  public void populatedLazyTreeReturnsVisibleRid() throws Exception {
    var tree = createPopulatedTree(BTree.FormatPolicy.LAZY_PAGES);
    operations.executeInsideAtomicOperation(
        op -> assertThat(tree.getVisible(new CompositeKey("key"), snapshot(), op))
            .isEqualTo(VALUE));
  }

  @Test
  public void populatedLazyTreeReturnsStoredApproximateCount() throws Exception {
    var tree = createPopulatedTree(BTree.FormatPolicy.LAZY_PAGES);
    operations.executeInsideAtomicOperation(op -> tree.setApproximateEntriesCount(op, 17));
    operations.executeInsideAtomicOperation(
        op -> assertThat(tree.getApproximateEntriesCount(op)).isEqualTo(17));
  }

  @Test
  public void malformedKeyStillFailsPreparationOnRememberedEmptyTree() throws Exception {
    createEmptyFiles();
    var lazy = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    var eager = loadedTree(BTree.FormatPolicy.EAGER_PAGES);
    var oversizedKey = new CompositeKey("key", 1L, "unexpected component");
    operations.executeInsideAtomicOperation(op -> {
      assertThat(lazy.size(op)).isZero();
      clearInvocations(reads);
      assertThatThrownBy(() -> eager.get(oversizedKey, op))
          .isInstanceOf(ArrayIndexOutOfBoundsException.class);
      assertThatThrownBy(() -> lazy.get(oversizedKey, op))
          .isInstanceOf(ArrayIndexOutOfBoundsException.class);
      verifyNoReadAttempts(lazy.getFileId());
    });
  }

  @Test
  public void coldPendingDeleteDoesNotProbeAndRollbackKeepsDiscoveryAvailable() throws Exception {
    var tree = createPopulatedTree(BTree.FormatPolicy.LAZY_PAGES);
    var file = binding(tree).data();
    operations.executeInsideAtomicOperation(op -> {
      op.deleteFile(file.id());
      clearInvocations(reads);
      assertThatThrownBy(() -> tree.size(op)).hasMessageContaining("is deleted");
      verify(reads, never()).silentLoadForRead(eq(file.id()), anyInt(), any(), anyBoolean());
      assertThat(file.state()).isEqualTo(State.UNKNOWN);
      op.rollbackInProgress();
    });
    operations.executeInsideAtomicOperation(op -> {
      assertThat(tree.size(op)).isEqualTo(2);
      verifySilentProbes(file.id(), 1);
    });
  }

  @Test
  public void privateCreatorReadsItsSentinelAndRollbackDropsBothPendingBindings()
      throws Exception {
    var creator = newTree(BTree.FormatPolicy.LAZY_PAGES, storage);
    operations.executeInsideAtomicOperation(op -> {
      populateNewTree(creator, op);
      var loader = newTree(BTree.FormatPolicy.LAZY_PAGES, storage);
      load(loader, op);
      assertThat(binding(loader).data()).isSameAs(binding(creator).data());
      assertThat(binding(loader).nullBucket()).isSameAs(binding(creator).nullBucket());
      clearInvocations(reads);
      assertThat(loader.get(KEY, op)).isEqualTo(VALUE);
      assertThat(creator.get(null, op)).isEqualTo(VALUE);
      verify(reads, never()).silentLoadForRead(anyLong(), eq(0), any(), anyBoolean());
      assertThat(binding(creator).data().state()).isNull();
      assertThat(binding(loader).nullBucket().state()).isNull();
      op.rollbackInProgress();
    });
    var old = binding(creator);
    assertThat(boundTokens()).doesNotContainKeys(old.data().id(), old.nullBucket().id());

    var ids = createEmptyFiles();
    assertThat(ids).containsExactly(old.data().id(), old.nullBucket().id());
    var clean = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    assertThat(binding(clean).data()).isNotSameAs(old.data());
    operations.executeInsideAtomicOperation(op -> assertThat(clean.get(KEY, op)).isNull());
    assertThat(binding(clean).data().state()).isEqualTo(State.UNINITIALISED);
    assertThat(old.data().state()).isNull();
  }

  @Test
  public void cancelledPrivateCreationDoesNotLeaveBindingsAtSuccessfulEnd() throws Exception {
    var creator = newTree(BTree.FormatPolicy.LAZY_PAGES, storage);
    operations.executeInsideAtomicOperation(op -> {
      populateNewTree(creator, op);
      creator.delete(op);
      var files = binding(creator);
      assertThat(files.data().state()).isNull();
      assertThat(files.nullBucket().state()).isNull();
    });
    var files = binding(creator);
    assertThat(boundTokens()).doesNotContainKeys(files.data().id(), files.nullBucket().id());
  }

  @Test
  public void laterLeafOverlayReturnsPrivateValueAndDiscoversCommittedEntryPoint()
      throws Exception {
    var tree = createPopulatedTree(BTree.FormatPolicy.LAZY_PAGES);
    var other = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    var id = tree.getFileId();

    operations.executeInsideAtomicOperation(op -> {
      tree.put(op, KEY, PRIVATE_VALUE);
      assertThat(op.hasChangesForPage(id, 0)).isFalse();
      assertThat(op.hasChangesForPage(id, 1)).isTrue();
      clearInvocations(reads);
      assertThat(other.get(KEY, op)).isEqualTo(PRIVATE_VALUE);
      assertThat(binding(tree).data().state()).isEqualTo(State.INITIALISED);
      verifySilentProbes(id, 1);
      op.rollbackInProgress();
    });
    operations.executeInsideAtomicOperation(op -> {
      assertThat(tree.get(KEY, op)).isEqualTo(VALUE);
      verifySilentProbes(id, 1);
    });
  }

  @Test
  public void privateEntryPointReadDoesNotPublishEvenIfCommittedPageIsPresent() throws Exception {
    var tree = createPopulatedTree(BTree.FormatPolicy.LAZY_PAGES);
    var other = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    var id = tree.getFileId();
    operations.executeInsideAtomicOperation(op -> {
      updateEntryPoint(op, id, entry -> entry.setTreeSize(23));
      assertThat(op.hasChangesForPage(id, 0)).isTrue();
      clearInvocations(reads);
      assertThat(tree.size(op)).isEqualTo(23);
      verify(reads, never()).silentLoadForRead(id, 0, storage.getWriteCache(), true);
      assertThat(binding(other).data().state()).isEqualTo(State.UNKNOWN);
      op.rollbackInProgress();
    });
    operations.executeInsideAtomicOperation(op -> {
      assertThat(other.size(op)).isEqualTo(2);
      verifySilentProbes(id, 1);
    });
  }

  @Test
  public void sameNameReuseWithPrivateZeroExtentCannotHideEitherCommittedFile()
      throws Exception {
    var tree = createPopulatedTree(BTree.FormatPolicy.LAZY_PAGES);
    var other = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    var eager = loadedTree(BTree.FormatPolicy.EAGER_PAGES);
    var files = binding(tree);
    operations.executeInsideAtomicOperation(op -> {
      for (var file : new BTreeFileStates.File[] {files.data(), files.nullBucket()}) {
        assertThat(op.filledUpTo(file.id())).isPositive();
        op.deleteFile(file.id());
        assertThat(op.addFile(file.bucket() ? BUCKET : DATA)).isEqualTo(file.id());
        assertThat(op.filledUpTo(file.id())).isZero();
        assertThat(op.hasChangesForPage(file.id(), 0)).isFalse();
      }

      // The pinned path sees the private zero extent. Compare against its existing behaviour.
      doReturn(null).when(reads).getCacheEntryOptimistic(anyLong(), anyLong());
      assertSameReadFailure(() -> eager.size(op), () -> tree.size(op));
      assertSameReadFailure(() -> eager.get(null, op), () -> tree.get(null, op));
      assertThat(files.data().state()).isEqualTo(State.INITIALISED);
      assertThat(files.nullBucket().state()).isEqualTo(State.INITIALISED);
      op.rollbackInProgress();
    });

    operations.executeInsideAtomicOperation(op -> {
      assertThat(other.get(KEY, op)).isEqualTo(VALUE);
      assertThat(other.get(null, op)).isEqualTo(VALUE);
      assertThat(other.size(op)).isEqualTo(2);
    });
  }

  @Test
  public void coldDataReadersOfDifferentHandlesShareOneSuccessfulProbe() throws Exception {
    assertColdReadersShareOneProbe(false);
  }

  @Test
  public void coldNullBucketReadersOfDifferentHandlesShareOneSuccessfulProbe() throws Exception {
    assertColdReadersShareOneProbe(true);
  }

  private void assertColdReadersShareOneProbe(boolean bucket) throws Exception {
    var id = createEmptyFiles()[bucket ? 1 : 0];
    var first = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    var second = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var probes = new AtomicInteger();
    doAnswer(call -> {
      if (probes.incrementAndGet() == 1) {
        entered.countDown();
        await(release);
      }
      return originalReads.silentLoadForRead(id, 0, storage.getWriteCache(), true);
    }).when(reads).silentLoadForRead(id, 0, storage.getWriteCache(), true);

    var firstRead = new FutureTask<>(() -> readEmptyTree(bucket, first));
    var secondRead = new FutureTask<>(() -> readEmptyTree(bucket, second));
    var firstReader = Thread.ofPlatform().daemon().name("first-state-reader").unstarted(firstRead);
    var contender = Thread.ofPlatform().daemon().name("second-state-reader").unstarted(secondRead);
    firstReader.start();
    try {
      await(entered);
      contender.start();
      awaitContender(contender, secondRead, binding(first).data().pair());
      assertThat(probes.get()).as("silent attempts while first probe is held").isEqualTo(1);
    } finally {
      release.countDown();
      firstReader.join(TimeUnit.SECONDS.toMillis(20));
      contender.join(TimeUnit.SECONDS.toMillis(20));
      assertThat(firstReader.isAlive() || contender.isAlive()).as("both readers ended").isFalse();
    }
    assertThat(probes.get()).as("successful probe shared by both readers").isEqualTo(1);
    firstRead.get(20, TimeUnit.SECONDS);
    secondRead.get(20, TimeUnit.SECONDS);
    verifySilentProbes(id, 1);
    verifyNoOrdinaryReads(id);

    readEmptyTree(bucket, loadedTree(BTree.FormatPolicy.LAZY_PAGES));
    assertThat(probes.get()).as("probe reused by a replacement handle").isEqualTo(1);
  }

  private Void readEmptyTree(boolean bucket, BTree<CompositeKey> tree) throws IOException {
    operations.executeInsideAtomicOperation(op -> {
      if (bucket) {
        assertThat(tree.get(null, op)).isNull();
      } else {
        assertThat(tree.size(op)).isZero();
      }
    });
    return null;
  }

  @Test
  public void rolledBackDeleteKeepsTokensAndCompletedDeleteEvictsOnlyTheDeletedFile()
      throws Exception {
    var ids = createEmptyFiles();
    var tree = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    var old = binding(tree);
    operations.executeInsideAtomicOperation(op -> {
      assertThat(tree.size(op)).isZero();
      assertThat(tree.get(null, op)).isNull();
    });
    operations.executeInsideAtomicOperation(op -> {
      tree.delete(op);
      assertThatThrownBy(() -> tree.size(op)).hasMessageContaining("is deleted");
      op.rollbackInProgress();
    });
    var afterRollback = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    assertThat(binding(afterRollback).data()).isSameAs(old.data());
    assertThat(binding(afterRollback).nullBucket()).isSameAs(old.nullBucket());
    operations.executeInsideAtomicOperation(op -> {
      clearInvocations(reads);
      assertThat(afterRollback.size(op)).isZero();
      verifyNoReadAttempts(ids[0]);
      op.deleteFile(ids[0]);
    });
    assertThat(boundTokens()).doesNotContainKey(ids[0]).containsKey(ids[1]);
    assertThat(old.data().state()).isNull();
    assertThat(old.nullBucket().state()).isEqualTo(State.UNINITIALISED);

    operations.executeInsideAtomicOperation(op -> assertThat(op.addFile(DATA)).isEqualTo(ids[0]));
    var recreated = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    assertThat(binding(recreated).data()).isNotSameAs(old.data());
    assertThat(binding(recreated).nullBucket()).isSameAs(old.nullBucket());
    operations.executeInsideAtomicOperation(op -> {
      assertThat(recreated.size(op)).isZero();
      verifySilentProbes(ids[0], 1);
    });
  }

  @Test
  public void committedSameNameReplacementRefreshesRetainedAndFreshHandles() throws Exception {
    var ids = createEmptyFiles();
    var retained = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    readEmptyTree(false, retained);
    readEmptyTree(true, retained);

    var writer = newTree(BTree.FormatPolicy.LAZY_PAGES, storage);
    operations.executeInsideAtomicOperation(op -> {
      retained.delete(op);
      populateNewTree(writer, op);
    });

    assertThat(writer.getFileId()).isEqualTo(ids[0]);
    assertThat(binding(retained).data().state()).isEqualTo(State.UNKNOWN);
    assertThat(binding(retained).nullBucket().state()).isEqualTo(State.UNKNOWN);
    var fresh = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    assertThat(binding(fresh)).isEqualTo(binding(retained));
    operations.executeInsideAtomicOperation(op -> {
      clearInvocations(reads);
      assertThat(retained.get(KEY, op)).isEqualTo(VALUE);
      assertThat(fresh.get(KEY, op)).isEqualTo(VALUE);
      assertThat(fresh.get(null, op)).isEqualTo(VALUE);
      assertThat(retained.get(null, op)).isEqualTo(VALUE);
      for (long id : ids) {
        verifySilentProbes(id, 1);
      }
    });
  }

  @Test
  public void rolledBackSameNameReplacementKeepsBothRememberedEmptyStates() throws Exception {
    var ids = createEmptyFiles();
    var retained = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    readEmptyTree(false, retained);
    readEmptyTree(true, retained);

    var writer = newTree(BTree.FormatPolicy.LAZY_PAGES, storage);
    operations.executeInsideAtomicOperation(op -> {
      retained.delete(op);
      populateNewTree(writer, op);
      assertThat(writer.get(KEY, op)).isEqualTo(VALUE);
      op.rollbackInProgress();
    });

    var fresh = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    assertThat(binding(fresh)).isEqualTo(binding(retained));
    clearInvocations(reads);
    readEmptyTree(false, retained);
    readEmptyTree(true, fresh);
    for (long id : ids) {
      verifyNoReadAttempts(id);
    }
  }

  @Test
  public void uncertainApplyReleasesRememberedStateAfterPhysicalDeletion() throws Exception {
    var ids = createEmptyFiles();
    var retained = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    readEmptyTree(false, retained);
    var failure = new IllegalStateException("Page apply failed");
    var writer = startWriter();
    writer.deleteFile(ids[0]);
    populateNewTree(new BTree<>("otherTree", ".sbt", ".nbt",
        BTree.FormatPolicy.EAGER_PAGES, storage), writer);
    installBeforePageApply(writer, file -> {
      assertThat(storage.getWriteCache().exists(DATA)).isFalse();
      throw failure;
    });

    discardAfterUncertainApply = true;
    assertThatThrownBy(() -> operations.endAtomicOperation(writer, null)).isSameAs(failure);
    var file = binding(retained).data();
    assertThat(boundTokens()).doesNotContainKey(file.id());
    assertThat(file.state()).isNull();
    var reader = operations.startAtomicOperation();
    try {
      assertThatThrownBy(() -> retained.size(reader)).isInstanceOf(IllegalArgumentException.class);
    } finally {
      reader.deactivate();
    }
  }

  @Test
  public void reportFailureBeforeApplyRollsBackWithoutInstallingFiles() throws Exception {
    var tree = newTree(BTree.FormatPolicy.LAZY_PAGES, storage);
    var writer = startWriter();
    populateNewTree(tree, writer);
    long ts = writer.getCommitTs();
    var registry = observingRegistry();
    var files = binding(tree);
    var error = new OutOfMemoryError("Cannot mark new file before apply");
    doThrow(error).when(registry).beginCreate(writer, files.nullBucket().id());

    withRegistry(registry, () -> assertThatThrownBy(
        () -> operations.endAtomicOperation(writer, null)).isSameAs(error));

    var table = (AtomicOperationsTable) field(AtomicOperationsManager.class,
        "atomicOperationsTable").get(operations);
    assertThat(table.snapshotAtomicOperationTableState(ts).inProgressTxs()).doesNotContain(ts);
    assertThat(storage.getWriteCache().exists(DATA)).isFalse();
    assertThat(storage.getWriteCache().exists(BUCKET)).isFalse();
    assertThat(boundTokens()).doesNotContainKeys(files.data().id(), files.nullBucket().id());
  }

  @Test
  public void reportFailureAfterApplyDoesNotSkipTableCommitOrKeepRememberedState()
      throws Exception {
    createEmptyFiles();
    var retained = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    readEmptyTree(false, retained);
    var file = binding(retained).data();
    var registry = observingRegistry();
    doThrow(new OutOfMemoryError("Cannot refresh remembered state")).when(registry)
        .readded(file.id());
    var table = (AtomicOperationsTable) field(AtomicOperationsManager.class,
        "atomicOperationsTable").get(operations);
    var writer = startWriter();
    long ts = writer.getCommitTs();
    writer.deleteFile(file.id());
    assertThat(writer.addFile(DATA)).isEqualTo(file.id());

    withRegistry(registry, () -> operations.endAtomicOperation(writer, null));

    verify(registry).readded(file.id());
    verify(registry).invalidate(file.id());
    assertThat(table.snapshotAtomicOperationTableState(ts).isEntryVisible(ts)).isTrue();
    assertThat(file.state()).isNull();
  }

  @Test
  public void reportFailureDuringUncertainApplyDoesNotReplaceApplyFailure() throws Exception {
    var ids = createEmptyFiles();
    var retained = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    readEmptyTree(false, retained);
    var registry = observingRegistry();
    var delegate = operations.getBTreeFileStates();
    doThrow(new IllegalStateException("Lifecycle report failed"))
        .doAnswer(call -> {
          delegate.invalidate(ids[0]);
          return null;
        }).when(registry).invalidate(ids[0]);
    var failure = new IllegalStateException("Page apply failed first");
    var writer = startWriter();
    writer.deleteFile(ids[0]);
    populateNewTree(new BTree<>("otherTree", ".sbt", ".nbt",
        BTree.FormatPolicy.EAGER_PAGES, storage), writer);
    installBeforePageApply(writer, file -> {
      throw failure;
    });

    discardAfterUncertainApply = true;
    withRegistry(registry, () -> assertThatThrownBy(
        () -> operations.endAtomicOperation(writer, null)).isSameAs(failure));

    verify(registry, times(2)).invalidate(ids[0]);
    assertThat(binding(retained).data().state()).isNull();
  }

  @Test
  public void foreignHandleCannotDiscoverInstalledFilesUntilCreationApplies() throws Exception {
    // The creating operation has no lazy binding. The foreign handle must not mistake
    // cache presence for successful apply when it is the first handle to bind.
    var writerTree = newTree(BTree.FormatPolicy.EAGER_PAGES, storage);
    var committed = newTree(BTree.FormatPolicy.LAZY_PAGES, storage);
    var installed = new CountDownLatch(1);
    var proceed = new CountDownLatch(1);
    var firstFile = new AtomicLong(-1);
    var commit = new FutureTask<Void>(() -> {
      operations.executeInsideAtomicOperation(op -> {
        populateNewTree(writerTree, op);
        installBeforePageApply(op, file -> {
          if (!firstFile.compareAndSet(-1, file) && firstFile.get() != file) {
            installed.countDown();
            try {
              await(proceed);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
              throw new AssertionError(e);
            }
          }
        });
      });
      operations.executeInsideAtomicOperation(op -> load(committed, op));
      return null;
    });
    var writer = Thread.ofPlatform().daemon().name("creating-tree").start(commit);
    var foreign = newTree(BTree.FormatPolicy.LAZY_PAGES, storage);
    try {
      await(installed);
      assertThat(storage.getWriteCache().exists(DATA)).isTrue();
      assertThat(storage.getWriteCache().exists(BUCKET)).isTrue();
      clearInvocations(reads);
      operations.executeInsideAtomicOperation(op -> {
        load(foreign, op);
        boolean dataFirst = firstFile.get() == writerTree.getFileId();
        assertThat(foreign.get(dataFirst ? KEY : null, op)).isEqualTo(VALUE);
        var files = binding(foreign);
        assertThat(files.data().state()).isNull();
        assertThat(files.nullBucket().state()).isNull();
      });
      verify(reads, never()).silentLoadForRead(anyLong(), anyInt(), any(), anyBoolean());
    } finally {
      proceed.countDown();
      writer.join(TimeUnit.SECONDS.toMillis(20));
      assertThat(writer.isAlive()).as("creating operation ended").isFalse();
    }
    commit.get(20, TimeUnit.SECONDS);
    assertThat(binding(foreign)).isEqualTo(binding(committed));
    var files = binding(foreign);
    assertThat(files.data().state()).isEqualTo(State.UNKNOWN);
    operations.executeInsideAtomicOperation(op -> {
      clearInvocations(reads);
      assertThat(foreign.get(KEY, op)).isEqualTo(VALUE);
      assertThat(committed.get(KEY, op)).isEqualTo(VALUE);
      verifySilentProbes(files.data().id(), 1);
    });
  }

  @Test
  public void completedTreeDeletionReleasesBothRememberedStates() throws Exception {
    var ids = createEmptyFiles();
    var retained = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    readEmptyTree(false, retained);
    readEmptyTree(true, retained);
    operations.executeInsideAtomicOperation(retained::delete);
    assertThat(boundTokens()).doesNotContainKeys(ids[0], ids[1]);
    assertThat(binding(retained).data().state()).isNull();
    assertThat(binding(retained).nullBucket().state()).isNull();
  }

  @Test
  public void deletingStorageClearsRegistryEvenWhenManagerAndTokensAreRetained() throws Exception {
    var ids = createEmptyFiles();
    var retained = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    readEmptyTree(false, retained);
    readEmptyTree(true, retained);
    assertThat(boundTokens()).containsKeys(ids[0], ids[1]);

    storage.delete();

    assertThat(boundTokens()).isEmpty();
    assertThat(binding(retained).data().state()).isNull();
    assertThat(binding(retained).nullBucket().state()).isNull();
  }

  @Test
  public void warmReadsAndCommitWithoutFileEventsDoNotTouchRegistry() throws Exception {
    var tree = createPopulatedTree(BTree.FormatPolicy.LAZY_PAGES);
    var id = tree.getFileId();
    operations.executeInsideAtomicOperation(op -> assertThat(tree.get(KEY, op)).isEqualTo(VALUE));
    var registry = observingRegistry();
    withRegistry(registry, () -> operations.executeInsideAtomicOperation(
        op -> assertThat(tree.get(KEY, op)).isEqualTo(VALUE)));
    verifyNoInteractions(registry);
    operations.executeInsideAtomicOperation(tree::delete);
    createEmptyFiles();
    var empty = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    assertThat(empty.getFileId()).isEqualTo(id);
    readEmptyTree(false, empty);
    withRegistry(registry, () -> readEmptyTree(false, empty));
    verifyNoInteractions(registry);
  }

  @Test
  public void eagerTreeRetainsReadsWithoutBindingOrProbing() throws Exception {
    var configuration = field(AbstractStorage.class, "configuration").get(storage);
    var configTree = (BTree<?>) field(configuration.getClass(), "btree").get(configuration);
    assertThat(binding(configTree)).as("storage configuration binds no state").isNull();
    assertThat(boundTokens()).doesNotContainKey(configTree.getFileId());
    var tree = createPopulatedTree(BTree.FormatPolicy.EAGER_PAGES);
    var other = loadedTree(BTree.FormatPolicy.EAGER_PAGES);
    assertThat(boundTokens()).doesNotContainKey(tree.getFileId());
    operations.executeInsideAtomicOperation(op -> {
      assertThat(other.get(KEY, op)).isEqualTo(VALUE);
      assertThat(other.get(null, op)).isEqualTo(VALUE);
      assertThat(other.size(op)).isEqualTo(2);
      verify(reads, never()).silentLoadForRead(anyLong(), eq(0), any(), anyBoolean());
    });
  }

  @Test
  public void inPlaceRestoreWithReusedIdDoesNotInheritEmptyState() throws Exception {
    var tree = createPopulatedTree(BTree.FormatPolicy.LAZY_PAGES);
    var id = tree.getFileId();
    var backup = directory.newFolder().toPath();
    storage.fullBackup(backup);
    operations.executeInsideAtomicOperation(op -> updateEntryPoint(op, id,
        entry -> entry.setPagesSize(0)));
    operations.executeInsideAtomicOperation(op -> assertThat(tree.size(op)).isZero());
    var previousToken = binding(tree).data();
    assertThat(previousToken.state()).isEqualTo(State.UNINITIALISED);

    storage.restoreFromBackup(backup, null);

    assertThat(storage.getAtomicOperationsManager()).isSameAs(operations);
    var restored = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    assertThat(restored.getFileId()).isEqualTo(id);
    assertThat(binding(restored).data()).isNotSameAs(previousToken);
    operations.executeInsideAtomicOperation(op -> {
      assertThat(restored.size(op)).isEqualTo(2);
      assertThat(restored.get(KEY, op)).isEqualTo(VALUE);
    });
  }

  @Test
  public void restoreReopensRealIndexWithoutInheritingRememberedEmptyState() throws Exception {
    int indexId;
    try (var session = db.open("fileStates", "admin", "admin")) {
      session.execute("create class RestoreItem").close();
      session.execute("create property RestoreItem.name STRING").close();
      session.execute("create index RestoreItem.name on RestoreItem (name) UNIQUE").close();
      var indexManager = session.getSharedContext().getIndexManager();
      indexId = indexManager.getIndex("RestoreItem.name").getIndexId();
    }

    var tree = engineTree(indexId);
    assertThat(tree.getFormatPolicy()).isEqualTo(BTree.FormatPolicy.LAZY_PAGES);
    var id = tree.getFileId();
    var backup = directory.newFolder().toPath();
    operations.executeInsideAtomicOperation(op -> tree.put(op, KEY, VALUE));
    storage.fullBackup(backup);

    // Give the live index a cold binding so it reads the modified marker.
    operations.getBTreeFileStates().clear();
    operations.executeInsideAtomicOperation(op -> {
      tree.load(tree.getName(), TYPES.length, TYPES, new IndexMultiValuKeySerializer(), op);
      updateEntryPoint(op, id, entry -> entry.setPagesSize(0));
    });
    readEmptyTree(false, tree);
    var empty = binding(tree).data();
    assertThat(empty.state()).isEqualTo(State.UNINITIALISED);

    storage.restoreFromBackup(backup, null);

    var reopened = engineTree(indexId);
    assertThat(reopened.getFileId()).isEqualTo(id);
    assertThat(binding(reopened).data()).isNotSameAs(empty);
    assertThat(binding(reopened).data().state()).isEqualTo(State.INITIALISED);
    operations.executeInsideAtomicOperation(op -> assertThat(reopened.get(KEY, op))
        .isEqualTo(VALUE));
  }

  @Test
  public void closingStorageReleasesTokensEvenWhenTheOldManagerIsRetained() throws Exception {
    var ids = createEmptyFiles();
    var tree = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    operations.executeInsideAtomicOperation(op -> assertThat(tree.size(op)).isZero());
    var token = binding(tree).data();
    assertThat(boundTokens()).containsKey(ids[0]);

    closeDatabase();
    originalReads = null;
    db = null;

    assertThat(storage.getAtomicOperationsManager()).isSameAs(operations);
    assertThat(boundTokens()).isEmpty();
    assertThat(token.state()).isNull();
  }

  @Test
  public void memoryTreeReadsBeforeAndAfterItsCreationApplies() throws Exception {
    db.create("memoryState", DatabaseType.MEMORY, "admin", "admin", "admin");
    try (var session = db.open("memoryState", "admin", "admin")) {
      var memory = session.getStorage();
      var manager = memory.getAtomicOperationsManager();
      var tree = newTree(BTree.FormatPolicy.LAZY_PAGES, memory);
      manager.executeInsideAtomicOperation(op -> {
        populateNewTree(tree, op);
        assertThat(tree.get(KEY, op)).isEqualTo(VALUE);
        assertThat(binding(tree).data().state()).isNull();
      });
      manager.executeInsideAtomicOperation(op -> {
        var loaded = newTree(BTree.FormatPolicy.LAZY_PAGES, memory);
        load(loaded, op);
        assertThat(loaded.get(KEY, op)).isEqualTo(VALUE);
        assertThat(loaded.firstKey(op)).isEqualTo(KEY);
        assertThat(loaded.lastKey(op)).isEqualTo(KEY);
        try (var entries = loaded.allEntries(op)) {
          assertThat(entries.map(entry -> entry.second()).toList()).containsExactly(VALUE);
        }
        assertThat(binding(loaded).data()).isSameAs(binding(tree).data());
        assertThat(binding(tree).data().state()).isEqualTo(State.INITIALISED);
      });
    }
  }

  @SuppressWarnings("unchecked")
  private BTree<CompositeKey> engineTree(int indexId) throws Exception {
    var engine = storage.getIndexEngine(indexId);
    assertThat(engine).isInstanceOf(BTreeSingleValueIndexEngine.class);
    return (BTree<CompositeKey>) field(BTreeSingleValueIndexEngine.class, "sbTree").get(engine);
  }

  private AtomicOperation startWriter() {
    var op = operations.startAtomicOperation();
    operations.startToApplyOperations(op);
    return op;
  }

  private static void installBeforePageApply(AtomicOperation operation,
      java.util.function.LongConsumer action) {
    AtomicOperationTestBridge.installPageApplyHook(operation,
        new AtomicOperationTestBridge.TestPageApplyHook() {
          @Override
          public void beforePageApply(long fileId, long pageIndex) {
            action.accept(fileId);
          }
        });
  }

  private BTreeFileStates.Registry observingRegistry() {
    return mock(BTreeFileStates.Registry.class, withSettings()
        .defaultAnswer(AdditionalAnswers.delegatesTo(operations.getBTreeFileStates())));
  }

  private void withRegistry(BTreeFileStates.Registry registry, CheckedAction action)
      throws Exception {
    var field = field(AtomicOperationsManager.class, "btreeFileStates");
    var original = field.get(operations);
    field.set(operations, registry);
    try {
      action.run();
    } finally {
      field.set(operations, original);
    }
  }

  private interface CheckedAction {
    void run() throws Exception;
  }

  private long[] createEmptyFiles() throws IOException {
    return operations.calculateInsideAtomicOperation(
        op -> new long[] {op.addFile(DATA), op.addFile(BUCKET)});
  }

  private BTree<CompositeKey> createPopulatedTree(BTree.FormatPolicy policy) throws IOException {
    var tree = newTree(policy, storage);
    operations.executeInsideAtomicOperation(op -> populateNewTree(tree, op));
    return tree;
  }

  private static void populateNewTree(BTree<CompositeKey> tree, AtomicOperation op) {
    tree.create(op, new IndexMultiValuKeySerializer(), TYPES, TYPES.length);
    tree.put(op, KEY, VALUE);
    tree.put(op, null, VALUE);
  }

  private BTree<CompositeKey> loadedTree(BTree.FormatPolicy policy) throws IOException {
    var tree = newTree(policy, storage);
    operations.executeInsideAtomicOperation(op -> load(tree, op));
    return tree;
  }

  private static BTree<CompositeKey> newTree(BTree.FormatPolicy policy, AbstractStorage owner) {
    return new BTree<>(NAME, ".sbt", ".nbt", policy, owner);
  }

  private static void load(BTree<CompositeKey> tree, AtomicOperation op) {
    tree.load(NAME, TYPES.length, TYPES, new IndexMultiValuKeySerializer(), op);
  }

  private static IndexesSnapshot snapshot() {
    return new IndexesSnapshot(new ConcurrentSkipListMap<>(),
        new ConcurrentSkipListMap<>(AbstractStorage.INDEX_SNAPSHOT_VERSION_COMPARATOR),
        new AtomicLong(), 1);
  }

  private static void updateEntryPoint(AtomicOperation op, long id,
      Consumer<CellBTreeSingleValueEntryPointV3<CompositeKey>> edit) throws IOException {
    var entry = op.loadPageForWrite(id, 0, 1, true);
    try {
      edit.accept(new CellBTreeSingleValueEntryPointV3<>(entry));
    } finally {
      op.releasePageFromWrite(entry);
    }
  }

  private void verifySilentProbes(long id, int count) throws IOException {
    verify(reads, times(count)).silentLoadForRead(eq(id), anyInt(), any(), anyBoolean());
    verify(reads, times(count)).silentLoadForRead(id, 0, storage.getWriteCache(), true);
  }

  private void verifyNoReadAttempts(long id) throws IOException {
    verifyNoOrdinaryReads(id);
    verify(reads, never()).silentLoadForRead(eq(id), anyInt(), any(), anyBoolean());
  }

  private void verifyNoOrdinaryReads(long id) throws IOException {
    verify(reads, never()).getCacheEntryOptimistic(eq(id), anyLong());
    verify(reads, never()).loadForRead(eq(id), anyLong(), any(), anyBoolean());
    verify(reads, never()).loadForRead(eq(id), anyLong(), any(), anyBoolean(), any());
  }

  private static void replaceCache(Class<?> owner, Object holder, ReadCache cache)
      throws ReflectiveOperationException {
    var field = owner.getDeclaredField("readCache");
    field.setAccessible(true);
    field.set(holder, cache);
  }

  private static BTreeFileStates.File observeDataToken(BTree<?> tree)
      throws ReflectiveOperationException {
    var files = binding(tree);
    var observed = mock(BTreeFileStates.File.class,
        withSettings().defaultAnswer(AdditionalAnswers.delegatesTo(files.data())));
    field(BTree.class, "fileStates").set(tree,
        new BTreeFileStates.Binding(observed, files.nullBucket()));
    return observed;
  }

  private static BTreeFileStates.Binding binding(BTree<?> tree)
      throws ReflectiveOperationException {
    var field = BTree.class.getDeclaredField("fileStates");
    field.setAccessible(true);
    return (BTreeFileStates.Binding) field.get(tree);
  }

  private Long2ObjectOpenHashMap<?> boundTokens() throws ReflectiveOperationException {
    return boundTokens(operations.getBTreeFileStates());
  }

  private static Long2ObjectOpenHashMap<?> boundTokens(BTreeFileStates.Registry registry)
      throws ReflectiveOperationException {
    return (Long2ObjectOpenHashMap<?>) field(BTreeFileStates.Registry.class, "bindings")
        .get(registry);
  }

  private static java.lang.reflect.Field field(Class<?> owner, String name)
      throws ReflectiveOperationException {
    var field = owner.getDeclaredField(name);
    field.setAccessible(true);
    return field;
  }

  private static void assertSameReadFailure(Runnable eager, Runnable lazy) {
    var failure = org.assertj.core.api.Assertions.catchThrowable(eager::run);
    assertThat(failure).as("existing pinned read rejects the private zero extent").isNotNull();
    assertThatThrownBy(lazy::run).isExactlyInstanceOf(failure.getClass());
  }

  private static void await(CountDownLatch latch) throws InterruptedException {
    assertTrue("timed out waiting for a cold probe", latch.await(20, TimeUnit.SECONDS));
  }

  private static void awaitContender(Thread contender, FutureTask<?> task, Object gate) {
    var monitor = ManagementFactory.getThreadMXBean();
    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (!task.isDone() && System.nanoTime() < deadline) {
      var info = monitor.getThreadInfo(contender.threadId());
      if (info != null && info.getThreadState() == Thread.State.BLOCKED
          && info.getLockInfo().getIdentityHashCode() == System.identityHashCode(gate)) {
        return;
      }
      Thread.yield();
    }
    assertThat(task.isDone()).as("contender reached the discovery gate or completed").isTrue();
  }
}
