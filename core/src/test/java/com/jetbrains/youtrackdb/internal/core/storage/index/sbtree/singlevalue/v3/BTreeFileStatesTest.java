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
import static org.assertj.core.api.Assertions.catchThrowable;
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
import com.jetbrains.youtrackdb.internal.common.concur.lock.ScalableRWLock;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.exception.CommonStorageComponentException;
import com.jetbrains.youtrackdb.internal.core.exception.StorageException;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.index.CompositeKey;
import com.jetbrains.youtrackdb.internal.core.index.IndexesSnapshot;
import com.jetbrains.youtrackdb.internal.core.index.engine.IndexCountDelta;
import com.jetbrains.youtrackdb.internal.core.index.engine.v1.BTreeSingleValueIndexEngine;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal;
import com.jetbrains.youtrackdb.internal.core.serialization.serializer.binary.impl.index.IndexMultiValuKeySerializer;
import com.jetbrains.youtrackdb.internal.core.storage.cache.AbstractWriteCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.ReadCache;
import com.jetbrains.youtrackdb.internal.core.storage.cache.RefillOutcomeCounters;
import com.jetbrains.youtrackdb.internal.core.storage.cache.RefillOutcomeCounters.Outcome;
import com.jetbrains.youtrackdb.internal.core.storage.cache.WriteCache;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.StorageBirthTestSupport;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileIdentity;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileNames;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileRole;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation.CommitResult;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation.CommitResultCallback;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationTestBridge;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsManager;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsTable;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.base.StorageComponent;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.AbstractPageWALRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.AtomicUnitEndRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.FileCreatedWALRecord;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.LogSequenceNumber;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.OperationUnitBodyRecord;
import com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3.BTreeFileStates.State;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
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
    observeDiskCache();
  }

  private void observeDiskCache() throws Exception {
    observeDiskCache("fileStates");
  }

  private void observeDiskCache(String database) throws Exception {
    try (var session = db.open(database, "admin", "admin")) {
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
            verify(token).snapshot();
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
    operations.executeInsideAtomicOperation(op -> {
      tree.create(op, new IndexMultiValuKeySerializer(), TYPES, TYPES.length);
      // Leave an empty root so later writes do not take the shared first-write path.
      assertThat(tree.put(op, KEY, VALUE)).isTrue();
      assertThat(tree.remove(op, KEY)).isEqualTo(VALUE);
    });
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
        // Each put decides the data file state once. Count cursor decisions separately.
        verify(token, times(batch + 1)).snapshot();
        clearInvocations(token);
        for (int row = 0; row < batch; row++) {
          int expected = row;
          assertThat(forward.tryAdvance(
              entry -> assertThat(entry.second()).isEqualTo(new RecordId(7, expected + 1))))
              .isTrue();
          assertThat(backward.tryAdvance(
              entry -> assertThat(entry.second()).isEqualTo(new RecordId(7, batch - expected))))
              .isTrue();
        }
        verify(token, times(2)).snapshot();
        assertThat(
            backward.tryAdvance(entry -> assertThat(entry.second()).isEqualTo(new RecordId(7, 0))))
            .isTrue();
        verify(token, times(3)).snapshot();
        assertThat(forward.tryAdvance(ignored -> {
        })).isFalse();
        verify(token, times(4)).snapshot();
      }

      clearInvocations(token);
      var guardCalls = new AtomicInteger();
      var retired = new IllegalStateException("read retired during refill");
      try (var guarded = tree.iterateEntriesMajorForHistogram(KEY, true, op, () -> {
        int previousCalls = guardCalls.getAndIncrement();
        verify(token, times(previousCalls)).snapshot();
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
        verify(token).snapshot();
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
    doReturn(false).when(reads).supportsOptimisticReads();
    var realToken = binding(tree).data();
    var token = observeDataToken(tree);
    doAnswer(call -> {
      assertThat(tree.isSharedOwner()).as("cursor state decision holds the shared lock").isTrue();
      return realToken.snapshot();
    }).when(token).snapshot();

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
            verify(token).snapshot();
            return op.loadPageForRead(call.getArgument(0), call.getArgument(1));
          }).when(observed).loadPageForRead(eq(tree.getFileId()), anyLong());
          int expected = ascending ? batch : 0;
          long before = RefillOutcomeCounters.count(Outcome.LOCKED_UNSUPPORTED_CACHE);
          assertThat(cursor
              .tryAdvance(entry -> assertThat(entry.second()).isEqualTo(new RecordId(7, expected))))
              .isTrue();
          assertThat(RefillOutcomeCounters.count(Outcome.LOCKED_UNSUPPORTED_CACHE) - before)
              .isEqualTo(ascending ? 1L : 0L);
          verify(token).snapshot();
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
        order.verify(token, times(call == 0 ? 2 : 1)).snapshot();
        verify(token, times(call == 0 ? 2 : 1)).snapshot();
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
  public void coldRawNullRemovalOfEmptyBucketLeavesDataUnknown() throws Exception {
    assertColdRawNullRemovalOfEmptyBucket(false);
  }

  @Test
  public void coldRawNullRemovalOfEmptyBucketSkipsFailingDataProbe() throws Exception {
    assertColdRawNullRemovalOfEmptyBucket(true);
  }

  private void assertColdRawNullRemovalOfEmptyBucket(boolean failProbe) throws Exception {
    var created = newTree(BTree.FormatPolicy.LAZY_PAGES, storage);
    operations.executeInsideAtomicOperation(
        op -> created.create(op, new IndexMultiValuKeySerializer(), TYPES, TYPES.length));
    var tree = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    var files = binding(tree);
    assertThat(PairStates.capture(files)).isEqualTo(new PairStates(State.UNKNOWN, State.UNKNOWN));
    long id = tree.getFileId();
    if (failProbe) {
      doThrow(new IllegalArgumentException("data probe failed"))
          .when(reads).silentLoadForRead(id, 0, storage.getWriteCache(), true);
    }
    clearInvocations(reads);
    operations.executeInsideAtomicOperation(op -> {
      var observed = observedOperation(op);
      assertThat(tree.remove(observed, null)).isNull();
      verifyNoReadAttempts(id);
      assertNoDataOverlay(observed, op, id);
      verifySilentProbes(files.nullBucket().id(), 1);
      assertThat(files.data().state()).isEqualTo(State.UNKNOWN);
    });
  }

  @Test
  public void coldRawNullRemovalWithValueDiscoversDataAndDecrementsSize() throws Exception {
    createPopulatedTree(BTree.FormatPolicy.LAZY_PAGES);
    var tree = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    var files = binding(tree);
    assertThat(PairStates.capture(files)).isEqualTo(new PairStates(State.UNKNOWN, State.UNKNOWN));
    clearInvocations(reads);
    operations.executeInsideAtomicOperation(op -> {
      var observed = observedOperation(op);
      // Observe the bucket write load before discovery changes the data state.
      doAnswer(call -> {
        assertThat(Thread.holdsLock(files.nullBucket().pair())).isFalse();
        assertThat(files.data().state()).isEqualTo(State.UNKNOWN);
        return op.loadPageForWrite(files.nullBucket().id(), 0, 1, true);
      }).when(observed).loadPageForWrite(files.nullBucket().id(), 0, 1, true);
      assertThat(tree.remove(observed, null)).isEqualTo(VALUE);
      verify(observed).loadPageForWrite(files.nullBucket().id(), 0, 1, true);
      verifySilentProbes(tree.getFileId(), 1);
      assertThat(files.data().state()).isEqualTo(State.INITIALISED);
      assertThat(tree.size(op)).isOne();
    });
  }

  @Test
  public void warmRawNullRemovalReadsOnePairSnapshotAndDecrementsSize() throws Exception {
    var tree = createPopulatedTree(BTree.FormatPolicy.LAZY_PAGES);
    // Load a bound handle after the fixture files have been committed.
    var lazy = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    operations.executeInsideAtomicOperation(op -> {
      assertThat(lazy.size(op)).isEqualTo(2);
      assertThat(lazy.get(null, op)).isEqualTo(VALUE);
    });
    var bound = binding(lazy);
    var observed = mock(BTreeFileStates.Binding.class,
        withSettings().defaultAnswer(AdditionalAnswers.delegatesTo(bound)));
    field(BTree.class, "fileStates").set(lazy, observed);
    operations.executeInsideAtomicOperation(op -> {
      var operation = observedOperation(op);
      assertThat(lazy.remove(operation, null)).isEqualTo(VALUE);
      verify(observed).snapshot();
      verify(operation, never()).hasChangesForPage(anyLong(), anyLong());
      verify(operation).loadPageForWrite(tree.getFileId(), 0, 1, true);
      assertThat(lazy.size(op)).isOne();
    });
  }

  @Test
  public void warmPutDoesNoExtentCheckMembershipProbeOrRegistration() throws Exception {
    createPopulatedTree(BTree.FormatPolicy.LAZY_PAGES);
    var tree = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    operations.executeInsideAtomicOperation(op -> {
      assertThat(tree.get(KEY, op)).isEqualTo(VALUE);
      assertThat(tree.get(null, op)).isEqualTo(VALUE);
    });
    for (var key : new CompositeKey[] {KEY, null}) {
      clearInvocations(reads);
      operations.executeInsideAtomicOperation(op -> {
        var observed = observedOperation(op);
        assertThat(tree.put(observed, key, PRIVATE_VALUE)).isFalse();
        verify(observed, never()).filledUpTo(anyLong());
        verify(observed, never()).hasChangesForPage(anyLong(), anyLong());
        verify(observed, never()).registerCommitResult(anyLong(), any());
        verify(observed, never()).allocatePageForWrite(anyLong(), anyLong());
        verify(reads, never()).silentLoadForRead(anyLong(), anyInt(), any(), anyBoolean());
      });
    }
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
      assertMixedNullRemoval(tree, op);
    });
  }

  @Test
  public void coldMixedNullRemovalDoesNotTouchAbsentDataPages() throws Exception {
    var tree = mixedTreeWithoutDataPages();
    assertThat(binding(tree).data().state()).isEqualTo(State.UNKNOWN);
    operations.executeInsideAtomicOperation(op -> {
      // Cold discovery can probe page zero once. The write must not reach ordinary page access.
      var observed = observedOperation(op);
      assertThat(tree.remove(observed, null)).isEqualTo(VALUE);
      verifySilentProbes(tree.getFileId(), 1);
      verifyNoOrdinaryReads(tree.getFileId());
      assertNoDataOverlay(observed, op, tree.getFileId());
      assertThat(tree.get(null, op)).isNull();
      assertThat(tree.size(op)).isZero();
    });
    assertThat(binding(tree).data().state()).isEqualTo(State.UNINITIALISED);
  }

  @Test
  public void warmMixedNullRemovalDoesNotAttemptAnyDataPage() throws Exception {
    var tree = mixedTreeWithoutDataPages();
    operations.executeInsideAtomicOperation(op -> assertThat(tree.size(op)).isZero());
    operations.executeInsideAtomicOperation(op -> assertMixedNullRemoval(tree, op));
    assertThat(binding(tree).data().state()).isEqualTo(State.UNINITIALISED);
  }

  @Test
  public void mixedNullRemovalDoesNotTouchDataAppliedBeforeFirstWriteResult() throws Exception {
    var tree = mixedTreeWithoutDataPages();
    var observer = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    operations.executeInsideAtomicOperation(op -> {
      assertThat(observer.size(op)).isZero();
      assertThat(observer.get(null, op)).isEqualTo(VALUE);
    });
    var applied = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var callbackFailure = new AtomicReference<Throwable>();
    var writer = new FutureTask<Void>(() -> {
      operations.executeInsideAtomicOperation(op -> {
        long sentinel = op.addFile("before-data-result");
        op.registerCommitResult(sentinel, (id, result) -> {
          applied.countDown();
          try {
            await(release);
          } catch (Throwable failure) {
            callbackFailure.set(failure);
          }
        });
        assertThat(tree.put(op, KEY, VALUE)).isTrue();
      });
      return null;
    });
    Thread.ofPlatform().daemon().start(writer);
    try {
      await(applied);
      assertThat(storage.getWriteCache().getFilledUpTo(tree.getFileId())).isEqualTo(2);
      assertThat(binding(observer).data().state()).isEqualTo(State.UNINITIALISED);
      operations.executeInsideAtomicOperation(op -> assertMixedNullRemoval(observer, op));
    } finally {
      release.countDown();
      writer.get(20, TimeUnit.SECONDS);
    }
    assertThat(callbackFailure.get()).isNull();
    operations.executeInsideAtomicOperation(op -> {
      assertThat(observer.get(null, op)).isNull();
      assertThat(observer.size(op)).isOne();
    });
  }

  private BTree<CompositeKey> mixedTreeWithoutDataPages() throws IOException {
    var oldTree = createPopulatedTree(BTree.FormatPolicy.LAZY_PAGES);
    operations.executeInsideAtomicOperation(op -> op.deleteFile(oldTree.getFileId()));
    operations.executeInsideAtomicOperation(op -> op.addFile(DATA));
    return loadedTree(BTree.FormatPolicy.LAZY_PAGES);
  }

  private void assertMixedNullRemoval(BTree<CompositeKey> tree, AtomicOperation op)
      throws Exception {
    var observed = observedOperation(op);
    clearInvocations(reads);
    assertThat(tree.remove(observed, null)).isEqualTo(VALUE);
    verifyNoReadAttempts(tree.getFileId());
    assertNoDataOverlay(observed, op, tree.getFileId());
    assertThat(tree.size(op)).isZero();
    assertThat(tree.get(null, op)).isNull();
  }

  private static void assertNoDataOverlay(AtomicOperation observed, AtomicOperation op, long data)
      throws Exception {
    verify(observed, never()).loadPageForRead(eq(data), anyLong());
    verify(observed, never()).loadPageForWrite(eq(data), anyLong(), anyInt(), anyBoolean());
    verify(observed, never()).allocatePageForWrite(eq(data), anyLong());
    assertThat(op.hasChangesForPage(data, 0)).isFalse();
    var changes = (Map<?, ?>) field(op.getClass(), "fileChanges").get(op);
    assertThat(changes.containsKey(data)).as("no overlay for the data file").isFalse();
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
  public void createdPageFreePairPublishesUnknownAndSupportsLaterFirstWrite() throws Exception {
    var creator = newTree(BTree.FormatPolicy.LAZY_PAGES, storage);
    var loader = newTree(BTree.FormatPolicy.LAZY_PAGES, storage);
    var before = storage.getWALInstance().end();
    operations.executeInsideAtomicOperation(op -> {
      creator.create(op, new IndexMultiValuKeySerializer(), TYPES, TYPES.length);
      load(loader, op);
      assertThat(binding(loader)).isSameAs(binding(creator));
      assertEmptyCreatorView(creator, op);
      assertEmptyCreatorView(loader, op);
      for (var file : List.of(binding(loader).data(), binding(loader).nullBucket())) {
        assertThat(op.filledUpTo(file.id())).isZero();
        assertThat(op.hasChangesForPage(file.id(), 0)).isFalse();
      }
    });

    var files = binding(creator);
    var data = files.data().id();
    var bucket = files.nullBucket().id();
    var cache = storage.getWriteCache();
    assertThat(cache.fileIdByName(DATA)).isEqualTo(data);
    assertThat(cache.fileIdByName(BUCKET)).isEqualTo(bucket);
    assertThat(cache.getFilledUpTo(data)).isZero();
    assertThat(cache.getFilledUpTo(bucket)).isZero();
    assertThat(pageWalSince(before, data, bucket)).isEmpty();
    assertThat(storage.getWALInstance().next(before, 128).stream()
        .filter(FileCreatedWALRecord.class::isInstance)
        .map(FileCreatedWALRecord.class::cast)
        .map(FileCreatedWALRecord::getFileId)
        .filter(id -> id == data || id == bucket))
        .containsExactlyInAnyOrder(data, bucket);
    assertThat(PairStates.capture(files)).isEqualTo(new PairStates(State.UNKNOWN, State.UNKNOWN));
    operations.executeInsideAtomicOperation(op -> {
      clearInvocations(reads);
      assertThat(loader.get(KEY, op)).isNull();
      assertThat(creator.get(null, op)).isNull();
      verifySilentProbes(data, 1);
      verifySilentProbes(bucket, 1);
    });
    operations.executeInsideAtomicOperation(op -> {
      assertThat(creator.put(op, KEY, VALUE)).isTrue();
      assertThat(loader.get(KEY, op)).isEqualTo(VALUE);
    });
    operations.executeInsideAtomicOperation(op -> {
      assertThat(loader.put(op, null, PRIVATE_VALUE)).isTrue();
      assertThat(creator.get(null, op)).isEqualTo(PRIVATE_VALUE);
    });
    assertThat(PairStates.capture(files))
        .isEqualTo(new PairStates(State.INITIALISED, State.INITIALISED));
  }

  @Test
  public void ignoredCreatorPutLeavesNoPrivatePagesAndNestedPutReusesItsRoot() throws Exception {
    var tree = newTree(BTree.FormatPolicy.LAZY_PAGES, storage);
    var other = newTree(BTree.FormatPolicy.LAZY_PAGES, storage);
    var nestedKey = new CompositeKey("key", 2L);
    var calls = new AtomicInteger();
    operations.executeInsideAtomicOperation(op -> {
      tree.create(op, new IndexMultiValuKeySerializer(), TYPES, TYPES.length);
      load(other, op);
      var files = binding(tree);
      var data = files.data().id();
      var bucket = files.nullBucket().id();
      assertThat(tree.validatedPut(op, KEY, VALUE, (key, old, value) -> {
        assertThat(old).isNull();
        assertThat(op.hasChangesForPage(data, 0)).isFalse();
        return com.jetbrains.youtrackdb.internal.core.index.engine.IndexEngineValidator.IGNORE;
      })).isEqualTo(-1);
      assertThat(op.filledUpTo(data)).isZero();
      assertThat(op.filledUpTo(bucket)).isZero();

      try (var cursor = other.iterateEntriesMajor(KEY, true, true, op)) {
        assertThat(tree.validatedPut(op, KEY, VALUE, (key, old, value) -> {
          assertThat(calls.incrementAndGet()).isOne();
          assertThat(old).isNull();
          assertThat(op.hasChangesForPage(data, 0)).isFalse();
          assertThat(tree.put(op, nestedKey, PRIVATE_VALUE)).isTrue();
          return value;
        })).isOne();
        assertThat(cursor.map(entry -> entry.second()).toList()).containsExactly(VALUE,
            PRIVATE_VALUE);
      }
      assertThat(calls.get()).isOne();
      assertThat(op.filledUpTo(data)).isEqualTo(2);
      assertThat(op.filledUpTo(bucket)).isZero();
      assertThat(other.size(op)).isEqualTo(2);
      assertThat(other.get(nestedKey, op)).isEqualTo(PRIVATE_VALUE);
      assertThat(PairStates.capture(files)).isEqualTo(new PairStates(null, null));
      assertThat(field(op.getClass(), "commitResultCallbacks").get(op)).isNull();
      verifyNoReadAttempts(bucket);
      verify(reads, never()).silentLoadForRead(eq(data), anyInt(), any(), anyBoolean());
    });
    operations.executeInsideAtomicOperation(op -> {
      assertThat(other.get(KEY, op)).isEqualTo(VALUE);
      assertThat(tree.get(nestedKey, op)).isEqualTo(PRIVATE_VALUE);
    });
  }

  @Test
  public void firstCreatorRawNullPutInitializesBothFilesWithoutAResultCallback() throws Exception {
    var tree = newTree(BTree.FormatPolicy.LAZY_PAGES, storage);
    operations.executeInsideAtomicOperation(op -> {
      tree.create(op, new IndexMultiValuKeySerializer(), TYPES, TYPES.length);
      var files = binding(tree);
      var data = files.data().id();
      var bucket = files.nullBucket().id();
      assertThat(tree.validatedPut(op, null, VALUE, (key, old, value) -> {
        assertThat(old).isNull();
        assertThat(op.hasChangesForPage(data, 0)).isFalse();
        assertThat(op.hasChangesForPage(bucket, 0)).isFalse();
        return PRIVATE_VALUE;
      })).isOne();
      assertThat(op.filledUpTo(data)).isEqualTo(2);
      assertThat(op.filledUpTo(bucket)).isOne();
      assertThat(tree.get(null, op)).isEqualTo(VALUE);
      assertThat(tree.size(op)).isOne();
      assertThat(field(op.getClass(), "commitResultCallbacks").get(op)).isNull();
      verify(reads, never()).silentLoadForRead(eq(data), anyInt(), any(), anyBoolean());
      verify(reads, never()).silentLoadForRead(eq(bucket), anyInt(), any(), anyBoolean());
    });
  }

  @Test
  public void nestedCreatorRawNullPutKeepsTheRootAndDoesNotCountTheReplacementTwice()
      throws Exception {
    var tree = newTree(BTree.FormatPolicy.LAZY_PAGES, storage);
    var calls = new AtomicInteger();
    operations.executeInsideAtomicOperation(op -> {
      tree.create(op, new IndexMultiValuKeySerializer(), TYPES, TYPES.length);
      assertThat(tree.validatedPut(op, null, VALUE, (key, old, value) -> {
        assertThat(calls.incrementAndGet()).isOne();
        assertThat(old).isNull();
        assertThat(tree.put(op, null, PRIVATE_VALUE)).isTrue();
        assertThat(tree.put(op, KEY, PRIVATE_VALUE)).isTrue();
        return value;
      })).isZero();
      assertThat(tree.size(op)).isEqualTo(2);
      assertThat(tree.get(null, op)).isEqualTo(VALUE);
      assertThat(tree.get(KEY, op)).isEqualTo(PRIVATE_VALUE);
      assertThat(calls.get()).isOne();
    });
  }

  @Test
  public void rejectedOversizedRootAfterCreatorStartsInitializationForcesRollback()
      throws Exception {
    var tree = newTree(BTree.FormatPolicy.LAZY_PAGES, storage);
    var cache = storage.getWriteCache();
    int pageSize = GlobalConfiguration.DISK_CACHE_PAGE_SIZE.getValueAsInteger() * 1024;
    operations.executeInsideAtomicOperation(op -> {
      tree.create(op, new IndexMultiValuKeySerializer(), TYPES, TYPES.length);
      // Reach the physical-fit failure after the normal key-size check.
      field(BTree.class, "maxKeySize").setInt(tree, 0);
      var oversized = new CompositeKey("x".repeat(pageSize), 1L);
      assertNamedPutFailure(() -> tree.put(op, oversized, VALUE),
          "First entry does not fit in the root", DATA);
      assertThat(op.hasChangesForPage(tree.getFileId(), 1)).isTrue();
      assertThat(op.isRollbackInProgress()).isTrue();
    });
    assertCompletedEmptyCreation(tree);
    assertThat(cache.exists(DATA)).isFalse();
    assertThat(cache.exists(BUCKET)).isFalse();
  }

  @Test
  public void replacementOfRegisteredFilesInitializesWithoutExposingTheOldEntries()
      throws Exception {
    var original = createPopulatedTree(BTree.FormatPolicy.LAZY_PAGES);
    var replacement = newTree(BTree.FormatPolicy.LAZY_PAGES, storage);
    operations.executeInsideAtomicOperation(op -> {
      assertThat(original.get(KEY, op)).isEqualTo(VALUE);
      assertThat(original.get(null, op)).isEqualTo(VALUE);
      original.delete(op);
      replacement.create(op, new IndexMultiValuKeySerializer(), TYPES, TYPES.length);
      var files = binding(replacement);
      assertThat(files.isCreationOwner(op)).isFalse();
      assertThat(files.data().id()).isEqualTo(original.getFileId());
      assertThat(op.hasChangesForPage(files.data().id(), 1)).isTrue();
      assertThat(op.hasChangesForPage(files.nullBucket().id(), 0)).isTrue();
      assertThat(replacement.get(KEY, op)).isNull();
      assertThat(replacement.get(null, op)).isNull();
      assertThat(replacement.size(op)).isZero();
    });
    operations.executeInsideAtomicOperation(op -> assertThat(replacement.size(op)).isZero());
  }

  @Test
  public void mixedCreationRejectsBeforeChangingTheOperationInEitherOrder() throws Exception {
    assertMixedCreationRejected(false);
    operations.executeInsideAtomicOperation(op -> op.deleteFile(op.loadFile(DATA)));
    assertMixedCreationRejected(true);
  }

  private void assertMixedCreationRejected(boolean committedBucket) throws Exception {
    String committed = committedBucket ? BUCKET : DATA;
    String fresh = committedBucket ? DATA : BUCKET;
    long committedId = operations.calculateInsideAtomicOperation(op -> op.addFile(committed));
    var registry = observingRegistry();
    var before = storage.getWALInstance().end();
    withRegistry(registry, () -> operations.executeInsideAtomicOperation(op -> {
      op.deleteFile(committedId);
      var tree = newTree(BTree.FormatPolicy.LAZY_PAGES, storage);
      var observed = observedOperation(op);
      assertNamedCreationFailure(tree, observed, fresh, "mixed");
      assertThat(op.isRollbackInProgress()).isTrue();
      assertThat(op.isFileExists(committed)).isFalse();
      assertThat(op.isFileExists(fresh)).isFalse();
      verifyNoWriteAttempts(observed);
      verify(registry, never()).reserve(any(), anyLong(), anyLong());
      assertThat(binding(tree)).isNull();
    }));
    assertThat(storage.getWriteCache().exists(committed)).isTrue();
    assertThat(storage.getWriteCache().exists(fresh)).isFalse();
    assertThat(pageWalSince(before, committedId, committedId)).isEmpty();
  }

  @Test
  public void cancelledPopulatedCreationCannotReuseBothIdsOrCommitItsRedo() throws Exception {
    assertRepeatedCreationRejected(".sbt", ".nbt", DATA, true);
  }

  @Test
  public void cancelledPopulatedCreationCannotShareDataOrBucketIdWithAnotherPair()
      throws Exception {
    assertRepeatedCreationRejected(".sbt", ".other", DATA, true);
    assertRepeatedCreationRejected(".other", ".nbt", BUCKET, true);
  }

  @Test
  public void liveCreationCannotShareDataOrBucketIdWithAnotherPair() throws Exception {
    assertRepeatedCreationRejected(".sbt", ".other", DATA, false);
    assertRepeatedCreationRejected(".other", ".nbt", BUCKET, false);
  }

  private void assertRepeatedCreationRejected(String dataExt, String bucketExt, String shared,
      boolean cancel) throws Exception {
    var original = newTree(BTree.FormatPolicy.LAZY_PAGES, storage);
    var other = new BTree<CompositeKey>(NAME, dataExt, bucketExt,
        BTree.FormatPolicy.LAZY_PAGES, storage);
    var registry = observingRegistry();
    var wal = storage.getWALInstance();
    var before = wal.end();
    var beforeRejection = new AtomicReference<LogSequenceNumber>();
    var unit = new AtomicLong();
    withRegistry(registry, () -> operations.executeInsideAtomicOperation(op -> {
      populateNewTree(original, op);
      unit.set(op.getCommitTs());
      var files = binding(original);
      if (cancel) {
        original.delete(op);
      }
      clearInvocations(registry);
      beforeRejection.set(wal.end());
      assertNamedCreationFailure(other, op, shared, "already used");
      assertThat(op.isRollbackInProgress()).isTrue();
      assertThat(binding(other)).isNull();
      assertThat(binding(original)).isSameAs(files);
      assertThat(files.snapshot().isCreating()).isTrue();
      verify(registry, never()).reserve(any(), anyLong(), anyLong());
      var sibling = NAME + (shared.equals(DATA) ? bucketExt : dataExt);
      if (!sibling.equals(DATA) && !sibling.equals(BUCKET)) {
        assertThat(op.isFileExists(sibling)).isFalse();
      }
    }));
    assertCompletedEmptyCreation(original);
    assertThat(storage.getWriteCache().exists(DATA)).isFalse();
    assertThat(storage.getWriteCache().exists(BUCKET)).isFalse();
    // The first writes can append redo before rollback. The rejection must append no
    // file or page records of its own, and no successful end can make the earlier redo replayable.
    wal.flush();
    assertThat(wal.next(beforeRejection.get(), 128))
        .noneMatch(record -> record instanceof OperationUnitBodyRecord body
            && body.getOperationUnitId() == unit.get()
            && (body instanceof FileCreatedWALRecord || body instanceof AbstractPageWALRecord));
    assertThat(wal.next(before, 128)).noneMatch(record -> record instanceof AtomicUnitEndRecord end
        && end.getOperationUnitId() == unit.get()
        && !end.isRollback());
  }

  private static void assertNamedCreationFailure(BTree<CompositeKey> tree, AtomicOperation op,
      String name, String detail) {
    assertThatThrownBy(
        () -> tree.create(op, new IndexMultiValuKeySerializer(), TYPES, TYPES.length))
        .satisfiesAnyOf(failure -> assertThat(failure)
            .isInstanceOf(CellBTreeSingleValueV3Exception.class)
            .hasMessageContaining(name).hasMessageContaining(detail),
            failure -> assertThat(failure.getCause())
                .isInstanceOf(CellBTreeSingleValueV3Exception.class)
                .hasMessageContaining(name).hasMessageContaining(detail));
  }

  @Test
  public void manyDistinctCreationsInOneOperationPublishTheirOwnPages() throws Exception {
    var trees = new ArrayList<BTree<CompositeKey>>();
    operations.executeInsideAtomicOperation(op -> {
      for (int i = 0; i < 64; i++) {
        var tree = new BTree<CompositeKey>(NAME + i, ".sbt", ".nbt",
            BTree.FormatPolicy.LAZY_PAGES, storage);
        populateNewTree(tree, op);
        trees.add(tree);
      }
    });
    operations.executeInsideAtomicOperation(op -> {
      for (var tree : trees) {
        assertThat(tree.get(KEY, op)).isEqualTo(VALUE);
        assertThat(tree.get(null, op)).isEqualTo(VALUE);
      }
    });
  }

  @Test
  public void cancellingAnEagerReplacementDoesNotPermitASecondCreationInTheSameOperation()
      throws Exception {
    var original = createPopulatedTree(BTree.FormatPolicy.LAZY_PAGES);
    var replacement = newTree(BTree.FormatPolicy.LAZY_PAGES, storage);
    operations.executeInsideAtomicOperation(op -> {
      original.delete(op);
      replacement.create(op, new IndexMultiValuKeySerializer(), TYPES, TYPES.length);
      assertThat(replacement.size(op)).isZero();
      replacement.delete(op);
      var repeated = newTree(BTree.FormatPolicy.LAZY_PAGES, storage);
      assertNamedCreationFailure(repeated, op, DATA, "already used");
      assertThat(op.isRollbackInProgress()).isTrue();
    });
    operations
        .executeInsideAtomicOperation(op -> assertThat(original.get(KEY, op)).isEqualTo(VALUE));
  }

  @Test
  public void activeEmptyCreatorMakesNoOperationPageReadAttempts() throws Exception {
    var creator = newTree(BTree.FormatPolicy.LAZY_PAGES, storage);
    operations.executeInsideAtomicOperation(op -> {
      var observed = observedOperation(op);
      // Reserve and read through the same operation object. The observer delegates all work.
      var files = operations.getBTreeFileStates()
          .reserve(observed, op.addFile(DATA), op.addFile(BUCKET));
      load(creator, observed);
      assertThat(binding(creator)).isSameAs(files);
      assertEmptyCreatorView(creator, observed);
      verifyNoOperationReads(observed, files);
      op.rollbackInProgress();
    });
  }

  private static void verifyNoOperationReads(AtomicOperation observed,
      BTreeFileStates.Binding files) throws IOException {
    verify(observed, never()).loadPageForRead(eq(files.data().id()), anyLong());
    verify(observed, never()).loadPageForRead(eq(files.nullBucket().id()), anyLong());
  }

  @Test
  public void activeOwnerLoadsRawReservedFilesAsEmptyWithoutProbing() throws Exception {
    var creator = newTree(BTree.FormatPolicy.LAZY_PAGES, storage);
    operations.executeInsideAtomicOperation(op -> {
      long data = op.addFile(DATA);
      long bucket = op.addFile(BUCKET);
      var files = operations.getBTreeFileStates().reserve(op, data, bucket);
      load(creator, op);
      assertThat(binding(creator)).isSameAs(files);
      assertThat(op.hasChangesForPage(data, 0)).isFalse();
      assertThat(op.hasChangesForPage(bucket, 0)).isFalse();
      assertEmptyCreatorView(creator, op);
      assertThat(op.hasChangesForPage(data, 0)).isFalse();
      assertThat(op.hasChangesForPage(bucket, 0)).isFalse();
      // A raw booking holds no tree lock. A foreign write reaches the guard directly.
      operations.executeInsideAtomicOperation(other -> {
        clearInvocations(reads);
        assertUnavailable(() -> creator.get(KEY, other), DATA);
        assertUnavailable(() -> creator.get(null, other), BUCKET);
        assertUnavailable(() -> creator.put(other, KEY, VALUE), DATA);
        assertUnavailable(() -> creator.put(other, null, VALUE), DATA);
        verifyNoReadAttempts(data);
        verifyNoReadAttempts(bucket);
      });
      op.rollbackInProgress();
    });
  }

  private void assertEmptyCreatorView(BTree<CompositeKey> tree, AtomicOperation op)
      throws Exception {
    var files = binding(tree);
    clearInvocations(reads);
    assertThat(tree.get(KEY, op)).isNull();
    assertThat(tree.get(null, op)).isNull();
    assertThat(tree.getVisible(new CompositeKey("key"), snapshot(), op)).isNull();
    assertThat(tree.getVisibleForHistogram(new CompositeKey("key"), snapshot(), op, () -> {
    })).isNull();
    tree.assertFreePages(op);
    assertThat(tree.size(op)).isZero();
    assertThat(tree.getApproximateEntriesCount(op)).isZero();
    tree.setApproximateEntriesCount(op, 0);
    tree.addToApproximateEntriesCount(op, 0);
    assertCountWriteFailure(() -> tree.setApproximateEntriesCount(op, 1), 1);
    assertCountWriteFailure(() -> tree.addToApproximateEntriesCount(op, 1), 1);
    assertThat(tree.remove(op, KEY)).isNull();
    assertThat(tree.remove(op, null)).isNull();
    for (var endpoint : Endpoint.values()) {
      assertThat(endpoint.read(tree, op)).isNull();
    }
    for (var cursor : Cursor.values()) {
      try (var stream = cursor.open(tree, op, () -> {
      })) {
        assertThat(stream.spliterator().tryAdvance(ignored -> {
          throw new AssertionError("Unexpected entry from " + cursor);
        })).isFalse();
      }
    }
    verifyNoReadAttempts(files.data().id());
    verifyNoReadAttempts(files.nullBucket().id());
  }

  @Test
  public void privateCreatorReadsItsSentinelAndRollbackDropsBothPendingBindings()
      throws Exception {
    var creator = newTree(BTree.FormatPolicy.LAZY_PAGES, storage);
    var loader = newTree(BTree.FormatPolicy.LAZY_PAGES, storage);
    operations.executeInsideAtomicOperation(op -> {
      populateNewTree(creator, op);
      load(loader, op);
      assertThat(binding(loader).data()).isSameAs(binding(creator).data());
      assertThat(binding(loader).nullBucket()).isSameAs(binding(creator).nullBucket());
      clearInvocations(reads);
      assertThat(loader.get(KEY, op)).isEqualTo(VALUE);
      assertThat(creator.get(null, op)).isEqualTo(VALUE);
      verify(reads, never()).silentLoadForRead(anyLong(), anyInt(), any(), anyBoolean());
      assertThat(binding(creator).data().state()).isNull();
      assertThat(binding(loader).nullBucket().state()).isNull();
      op.rollbackInProgress();
    });
    var old = binding(creator);
    assertThat(boundTokens()).doesNotContainKeys(old.data().id(), old.nullBucket().id());
    assertCompletedEmptyCreation(creator);
    assertCompletedEmptyCreation(loader);
    assertThat(storage.getWriteCache().exists(DATA)).isFalse();
    assertThat(storage.getWriteCache().exists(BUCKET)).isFalse();
    operations.getBTreeFileStates().invalidate(old.data().id());
    assertCompletedEmptyCreation(creator);

    var ids = createEmptyFiles();
    assertThat(ids).containsExactly(old.data().id(), old.nullBucket().id());
    assertThat(storage.getWriteCache().getFilledUpTo(ids[0])).isZero();
    assertThat(storage.getWriteCache().getFilledUpTo(ids[1])).isZero();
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
    assertCompletedEmptyCreation(creator);
  }

  private void assertCompletedEmptyCreation(BTree<CompositeKey> creator) throws IOException {
    operations.executeInsideAtomicOperation(op -> {
      assertEmptyCreatorView(creator, op);
      assertUnavailable(() -> creator.put(op, KEY, VALUE), DATA);
      assertUnavailable(() -> creator.put(op, null, VALUE), DATA);
    });
  }

  @Test
  public void oneCreateReceiptDoesNotPublishEitherFileOfThePrivatelyFilledPair() throws Exception {
    assertPrivateCreateReceipts(null);
  }

  @Test
  public void mixedCreateReceiptsPublishOnlyTheKeptFileInEitherOrder() throws Exception {
    assertPrivateCreateReceipts(false);
    operations.executeInsideAtomicOperation(op -> op.deleteFile(op.loadFile(BUCKET)));
    assertPrivateCreateReceipts(true);
  }

  private void assertPrivateCreateReceipts(Boolean cancelBucket) throws Exception {
    var tree = newTree(BTree.FormatPolicy.LAZY_PAGES, storage);
    var delegate = operations.getBTreeFileStates();
    var registry = observingRegistry();
    var reports = new ArrayList<PairStates>();
    var presentAtFirstReceipt = new AtomicReference<List<Boolean>>();
    var readerAtFirstReceipt = new AtomicReference<FutureTask<Void>>();
    try (var writer = new WriterScope()) {
      var op = writer.operation;
      populateNewTree(tree, op);
      var files = binding(tree);
      var loader = newTree(BTree.FormatPolicy.LAZY_PAGES, storage);
      load(loader, op);
      if (cancelBucket != null) {
        op.deleteFile(files.file(cancelBucket).id());
      }
      var alias = binding(loader);
      doAnswer(call -> {
        delegate.finishCreate(op, call.getArgument(1), call.getArgument(2));
        reports.add(PairStates.capture(alias));
        if (reports.size() == 1) {
          var tokens = boundTokens(delegate);
          presentAtFirstReceipt.set(List.of(tokens.containsKey(files.data().id()),
              tokens.containsKey(files.nullBucket().id())));
          var reader = new FutureTask<Void>(() -> {
            var readerOperation = operations.startAtomicOperation();
            try {
              var observed = observedOperation(readerOperation);
              clearInvocations(reads);
              assertUnavailable(() -> loader.get(KEY, observed), DATA);
              assertUnavailable(() -> loader.get(null, observed), BUCKET);
              verifyNoOperationReads(observed, files);
              verifyNoReadAttempts(files.data().id());
              verifyNoReadAttempts(files.nullBucket().id());
            } finally {
              readerOperation.deactivate();
            }
            return null;
          });
          readerAtFirstReceipt.set(reader);
          Thread.ofPlatform().daemon().start(reader);
          try {
            reader.get(20, TimeUnit.SECONDS);
          } catch (java.util.concurrent.ExecutionException failure) {
            // Check the reader result outside receipt delivery.
          }
        }
        return null;
      }).when(registry).finishCreate(eq(op), anyLong(), anyBoolean());
      withRegistry(registry, writer::end);
      assertThat(readerAtFirstReceipt.get()).isNotNull();
      readerAtFirstReceipt.get().get(20, TimeUnit.SECONDS);
      var expected = new PairStates(Boolean.FALSE.equals(cancelBucket) ? null : State.UNKNOWN,
          Boolean.TRUE.equals(cancelBucket) ? null : State.UNKNOWN);
      assertThat(reports).containsExactly(new PairStates(null, null), expected);
      assertThat(presentAtFirstReceipt.get()).containsExactly(false, false);
      assertThat(PairStates.capture(files)).isEqualTo(expected);
      assertThat(storage.getWriteCache().exists(DATA)).isEqualTo(expected.data() != null);
      assertThat(storage.getWriteCache().exists(BUCKET)).isEqualTo(expected.bucket() != null);
      operations.executeInsideAtomicOperation(reader -> {
        clearInvocations(reads);
        boolean bucket = expected.data() == null;
        assertThat(tree.get(bucket ? null : KEY, reader)).isEqualTo(VALUE);
        if (cancelBucket != null) {
          assertUnavailable(() -> tree.get(bucket ? KEY : null, reader), bucket ? DATA : BUCKET);
        }
        verifySilentProbes(files.file(bucket).id(), 1);
        verifyNoReadAttempts(files.file(!bucket).id());
      });
    }
  }

  @Test
  public void rollbackBeforeApplyCannotSettleAnotherOperationWithTheSameBookedIds()
      throws Exception {
    assertOverlappingReservations(false, false);
  }

  @Test
  public void losingReservationRollbackKeepsTheWinnerBinding() throws Exception {
    assertOverlappingReservations(true, false);
  }

  @Test
  public void failedSecondCreateReceiptInvalidatesByIdWithoutRemovingTheOtherReservation()
      throws Exception {
    assertOverlappingReservations(true, true);
  }

  private void assertOverlappingReservations(boolean firstApplies, boolean failReport)
      throws Exception {
    // Direct bookings bypass the tree's transaction-length component lock.
    var delegate = operations.getBTreeFileStates();
    var registry = observingRegistry();
    try (var first = new WriterScope(); var second = new WriterScope()) {
      long data = first.operation.addFile(DATA);
      long bucket = first.operation.addFile(BUCKET);
      assertThat(second.operation.addFile(DATA)).isEqualTo(data);
      assertThat(second.operation.addFile(BUCKET)).isEqualTo(bucket);
      // Put the losing reservation first so routing by file ID alone selects the wrong owner.
      var pairB = delegate.reserve(second.operation, data, bucket);
      var pairA = delegate.reserve(first.operation, data, bucket);
      assertThat(pairA).isNotEqualTo(pairB);
      var empty = new PairStates(null, null);
      var unknown = new PairStates(State.UNKNOWN, State.UNKNOWN);
      if (failReport) {
        doThrow(new IllegalStateException("Second creation receipt failed"))
            .when(registry).finishCreate(first.operation, bucket, true);
      }
      if (!firstApplies) {
        first.operation.rollbackInProgress();
      }
      withRegistry(registry, first::end);
      if (failReport) {
        verify(registry).invalidate(data);
        verify(registry).invalidate(bucket);
      }
      assertThat(PairStates.capture(pairA))
          .isEqualTo(firstApplies && !failReport ? unknown : empty);
      assertThat(PairStates.capture(pairB)).isEqualTo(empty);
      assertThat(delegate.bind(second.operation, data, bucket)).isSameAs(pairB);
      if (firstApplies) {
        second.operation.rollbackInProgress();
      }
      second.end();
      assertThat(PairStates.capture(pairA))
          .isEqualTo(firstApplies && !failReport ? unknown : empty);
      assertThat(PairStates.capture(pairB)).isEqualTo(firstApplies ? empty : unknown);
      var finalFiles = binding(loadedTree(BTree.FormatPolicy.LAZY_PAGES));
      if (!failReport) {
        assertThat(finalFiles).isEqualTo(firstApplies ? pairA : pairB);
      } else {
        assertThat(finalFiles).isNotEqualTo(pairA).isNotEqualTo(pairB);
      }
      assertThat(storage.getWriteCache().exists(DATA)).isTrue();
      assertThat(storage.getWriteCache().exists(BUCKET)).isTrue();
    }
  }

  @Test
  public void laterLeafOverlayReturnsPrivateValueAndDiscoversCommittedEntryPoint()
      throws Exception {
    var tree = createPopulatedTree(BTree.FormatPolicy.LAZY_PAGES);
    var other = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    var eager = loadedTree(BTree.FormatPolicy.EAGER_PAGES);
    var id = tree.getFileId();

    operations.executeInsideAtomicOperation(op -> {
      // Install just the leaf overlay without discovering the lazy handle's entry point.
      eager.put(op, KEY, PRIVATE_VALUE);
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
    assertThat(binding(writer)).isEqualTo(binding(retained));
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
  public void acceptedDataPutCreatesOnlyDataPagesAndAllWriterReadsSeeThem() throws Exception {
    var ids = createEmptyFiles();
    var tree = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    var files = binding(tree);
    operations.executeInsideAtomicOperation(op -> {
      var observed = observedOperation(op);
      try (var cursor = tree.allEntries(observed)) {
        var calls = new AtomicInteger();
        assertThat(tree.validatedPut(observed, KEY, VALUE, (key, old, value) -> {
          calls.incrementAndGet();
          assertThat(key).isEqualTo(KEY);
          assertThat(old).isNull();
          assertThat(Thread.holdsLock(files.data().pair())).isFalse();
          assertThat(op.hasChangesForPage(ids[0], 0)).isFalse();
          return PRIVATE_VALUE;
        })).isOne();
        assertThat(calls.get()).isOne();
        var ordered = inOrder(observed);
        ordered.verify(observed).registerCommitResult(eq(ids[0]), any());
        ordered.verify(observed).allocatePageForWrite(ids[0], 0);
        ordered.verify(observed).allocatePageForWrite(ids[0], 1);
        verify(observed, never()).allocatePageForWrite(eq(ids[1]), anyLong());
        verify(observed, never()).registerCommitResult(eq(ids[1]), any());
        assertThat(files.data().state()).isEqualTo(State.UNINITIALISED);
        assertThat(files.nullBucket().state()).isEqualTo(State.UNKNOWN);

        assertThat(tree.get(KEY, observed)).isEqualTo(PRIVATE_VALUE);
        assertThat(tree.getVisible(new CompositeKey("key"), snapshot(), observed))
            .isEqualTo(PRIVATE_VALUE);
        assertThat(cursor.map(entry -> entry.second()).toList()).containsExactly(PRIVATE_VALUE);
        assertThat(tree.size(observed)).isOne();
        assertThat(tree.firstKey(observed)).isEqualTo(KEY);
        assertThat(tree.lastKey(observed)).isEqualTo(KEY);
        assertThat(tree.firstKeyForHistogram(observed, () -> {
        })).isEqualTo(KEY);
        assertThat(tree.getVisibleForHistogram(new CompositeKey("key"), snapshot(), observed,
            () -> {
            })).isEqualTo(PRIVATE_VALUE);
        clearInvocations(observed);
        tree.assertFreePages(observed);
        verify(observed, atLeastOnce()).loadPageForRead(ids[0], 0);
        verify(observed, atLeastOnce()).loadPageForRead(ids[0], 1);
        try (var samples = Cursor.HISTOGRAM.open(tree, observed, () -> {
        })) {
          assertThat(samples.count()).isOne();
        }
        assertThat(tree.getApproximateEntriesCount(observed)).isZero();
        tree.setApproximateEntriesCount(observed, 4);
        tree.addToApproximateEntriesCount(observed, 2);
        assertThat(tree.getApproximateEntriesCount(observed)).isEqualTo(6);

        clearInvocations(observed, reads);
        assertThat(tree.put(observed, KEY, VALUE)).isFalse();
        verify(observed).hasChangesForPage(ids[0], 0);
        verify(observed, never()).registerCommitResult(anyLong(), any());
        verify(observed, never()).allocatePageForWrite(anyLong(), anyLong());
        verifySilentProbes(ids[0], 0);
        assertThat(tree.get(KEY, observed)).isEqualTo(VALUE);
        assertThat(tree.remove(observed, KEY)).isEqualTo(VALUE);
        assertThat(tree.size(observed)).isZero();
        assertThat(tree.put(observed, KEY, VALUE)).isTrue();
      }
    });
    assertThat(files.data().state()).isEqualTo(State.INITIALISED);
    var other = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    operations.executeInsideAtomicOperation(op -> {
      assertThat(other.get(KEY, op)).isEqualTo(VALUE);
      assertThat(other.getApproximateEntriesCount(op)).isEqualTo(6);
      assertThat(other.get(null, op)).isNull();
    });
  }

  @Test
  public void firstPutAndLastRemovalCommitAnEmptyTreeThatCanBeRediscovered() throws Exception {
    var tree = emptyDiscoveredTree();
    operations.executeInsideAtomicOperation(op -> {
      assertThat(tree.put(op, KEY, VALUE)).isTrue();
      assertThat(tree.remove(op, KEY)).isEqualTo(VALUE);
    });
    assertThat(binding(tree).data().state()).isEqualTo(State.INITIALISED);
    operations.getBTreeFileStates().clear();
    var fresh = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    assertThat(binding(fresh).data().state()).isEqualTo(State.UNKNOWN);
    operations.executeInsideAtomicOperation(op -> {
      var observed = observedOperation(op);
      assertThat(fresh.firstKey(observed)).isNull();
      verify(observed, atLeastOnce()).loadPageForRead(tree.getFileId(), 1);
      assertThat(fresh.size(op)).isZero();
    });
    assertThat(binding(fresh).data().state()).isEqualTo(State.INITIALISED);
  }

  @Test
  public void ignoredAndThrowingValidatorsLeaveNoOverlayWalRegistrationOrClaim() throws Exception {
    var tree = emptyDiscoveredTree();
    var other = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    var files = binding(tree);
    long data = files.data().id();
    long bucket = files.nullBucket().id();
    var start = storage.getWALInstance().end();
    var failure = new IllegalArgumentException("validator refused the first write");
    operations.executeInsideAtomicOperation(op -> {
      var observed = observedOperation(op);
      var calls = new AtomicInteger();
      assertThat(tree.validatedPut(observed, KEY, VALUE, (key, old, value) -> {
        assertThat(old).isNull();
        calls.incrementAndGet();
        return com.jetbrains.youtrackdb.internal.core.index.engine.IndexEngineValidator.IGNORE;
      })).isEqualTo(-1);
      assertThatThrownBy(() -> tree.validatedPut(observed, null, VALUE, (key, old, value) -> {
        assertThat(old).isNull();
        calls.incrementAndGet();
        throw failure;
      })).cause().isSameAs(failure);
      assertThat(calls.get()).isEqualTo(2);
      assertThat(op.hasChangesForPage(data, 0)).isFalse();
      assertThat(op.hasChangesForPage(bucket, 0)).isFalse();
      verifyNoWriteAttempts(observed);
      verify(observed, never()).registerCommitResult(anyLong(), any());
    });
    assertThat(pageWalSince(start, data, bucket)).isEmpty();
    operations.executeInsideAtomicOperation(op -> assertThat(other.put(op, null, VALUE)).isTrue());
  }

  @Test
  public void firstRawNullPutAllocatesDataBeforeBucketAndRetainsNullValidatorSemantics()
      throws Exception {
    var ids = createEmptyFiles();
    var tree = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    var files = binding(tree);
    operations.executeInsideAtomicOperation(op -> {
      var observed = observedOperation(op);
      var calls = new AtomicInteger();
      assertThat(tree.validatedPut(observed, null, VALUE, (key, old, value) -> {
        assertThat(old).isNull();
        assertThat(key).isNull();
        assertThat(Thread.holdsLock(files.data().pair())).isFalse();
        assertThat(op.hasChangesForPage(ids[0], 0)).isFalse();
        assertThat(op.hasChangesForPage(ids[1], 0)).isFalse();
        calls.incrementAndGet();
        return PRIVATE_VALUE;
      })).isOne();
      assertThat(calls.get()).isOne();
      var order = inOrder(observed);
      order.verify(observed).allocatePageForWrite(ids[0], 0);
      order.verify(observed).allocatePageForWrite(ids[0], 1);
      order.verify(observed).allocatePageForWrite(ids[1], 0);
      assertThat(tree.get(null, observed)).isEqualTo(VALUE);
      assertThat(tree.put(observed, null, PRIVATE_VALUE)).isFalse();
      verify(observed).registerCommitResult(eq(ids[0]), any());
      verify(observed).registerCommitResult(eq(ids[1]), any());
      assertThat(tree.remove(observed, null)).isEqualTo(PRIVATE_VALUE);
      assertThat(tree.size(observed)).isZero();
    });
    assertThat(binding(tree).data().state()).isEqualTo(State.INITIALISED);
    assertThat(binding(tree).nullBucket().state()).isEqualTo(State.INITIALISED);
    var other = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    operations.executeInsideAtomicOperation(op -> {
      assertThat(other.get(null, op)).isNull();
      assertThat(other.size(op)).isZero();
      assertThat(other.put(op, null, PRIVATE_VALUE)).isTrue();
    });
  }

  @Test
  public void mixedRawNullValidationUsesTheBucketValueAndReplacementKeepsZeroSize()
      throws Exception {
    var oldTree = createPopulatedTree(BTree.FormatPolicy.LAZY_PAGES);
    operations.executeInsideAtomicOperation(op -> op.deleteFile(oldTree.getFileId()));
    long id = operations.calculateInsideAtomicOperation(op -> op.addFile(DATA));
    var tree = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    var files = binding(tree);
    operations.executeInsideAtomicOperation(op -> {
      var observed = observedOperation(op);
      var calls = new AtomicInteger();
      assertThat(tree.validatedPut(observed, null, PRIVATE_VALUE, (key, old, value) -> {
        calls.incrementAndGet();
        assertThat(old).isEqualTo(VALUE);
        assertThat(Thread.holdsLock(files.data().pair())).isFalse();
        return com.jetbrains.youtrackdb.internal.core.index.engine.IndexEngineValidator.IGNORE;
      })).isEqualTo(-1);
      assertThat(calls.get()).isOne();
      verifyNoWriteAttempts(observed);
      verify(observed, never()).registerCommitResult(anyLong(), any());
      assertThat(op.hasChangesForPage(id, 0)).isFalse();
      assertThat(tree.size(op)).isZero();
      assertThat(tree.get(null, op)).isEqualTo(VALUE);
    });
    operations.executeInsideAtomicOperation(op -> {
      var calls = new AtomicInteger();
      assertThat(tree.validatedPut(op, null, PRIVATE_VALUE, (key, old, value) -> {
        calls.incrementAndGet();
        assertThat(old).isEqualTo(VALUE);
        assertThat(Thread.holdsLock(files.data().pair())).isFalse();
        return value;
      })).isZero();
      assertThat(calls.get()).isOne();
      assertThat(tree.get(null, op)).isEqualTo(PRIVATE_VALUE);
      assertThat(tree.size(op)).isZero();
      assertThat(files.data().state()).isEqualTo(State.UNINITIALISED);
    });
    assertThat(files.data().state()).isEqualTo(State.INITIALISED);
  }

  @Test
  public void committedZeroMarkerCannotBeHiddenByPrivateReaddExtent() throws Exception {
    treeWithZeroDataMarker();
    operations.getBTreeFileStates().clear();
    var tree = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    var files = binding(tree);
    readEmptyTree(false, tree);
    clearInvocations(reads);
    operations.executeInsideAtomicOperation(op -> {
      var observed = observedOperation(op);
      long id = files.data().id();
      op.deleteFile(id);
      assertThat(op.addFile(DATA)).isEqualTo(id);
      assertThat(op.filledUpTo(id)).isZero();
      for (int attempt = 0; attempt < 2; attempt++) {
        assertNamedPutFailure(() -> tree.put(observed, KEY, VALUE), "committed page", DATA);
        assertThat(op.hasChangesForPage(id, 0)).isFalse();
        assertThat(tree.size(op)).isZero();
      }
      verifyNoWriteAttempts(observed);
      verify(observed, never()).registerCommitResult(anyLong(), any());
      verifySilentProbes(id, 2);
      verifyNoOrdinaryReads(id);
      op.rollbackInProgress();
    });
    assertThat(files.data().state()).isEqualTo(State.UNINITIALISED);
  }

  @Test
  public void reopenedZeroMarkerReadsEmptyAndRefusesToAllocateOverCommittedPage()
      throws Exception {
    treeWithZeroDataMarker();
    replaceCache(AtomicOperationsManager.class, operations, originalReads);
    replaceCache(AbstractStorage.class, storage, originalReads);
    db.internal.forceDatabaseClose("fileStates");
    observeDiskCache();
    var tree = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    var files = binding(tree);
    assertThat(files.data().state()).isEqualTo(State.UNKNOWN);
    readEmptyTree(false, tree);
    assertThat(files.data().state()).isEqualTo(State.UNINITIALISED);

    clearInvocations(reads);
    operations.executeInsideAtomicOperation(op -> {
      var observed = observedOperation(op);
      assertNamedPutFailure(() -> tree.put(observed, KEY, VALUE), "committed page", DATA);
      assertThat(tree.get(KEY, observed)).isNull();
      verifyNoWriteAttempts(observed);
      verify(observed, never()).registerCommitResult(anyLong(), any());
      verifySilentProbes(files.data().id(), 1);
      verifyNoOrdinaryReads(files.data().id());
      verifyNoReadAttempts(files.nullBucket().id());
    });
  }

  @Test
  public void layout29FirstWriteDiagnosticsNameTheOpenedDataFile() throws Exception {
    assertThat(storage.getStorageFormat()).isEqualTo(StorageFormat.LAYOUT_29);
    assertFirstWriteDiagnostics(null, null);
  }

  @Test
  public void layout30FirstWriteDiagnosticsNameTheOpenedDataFile() throws Exception {
    String database = "layout30Diagnostics";
    try (var ignored = StorageBirthTestSupport.selectBirthFormat(
        db, database, StorageFormat.LAYOUT_30)) {
      db.create(database, DatabaseType.DISK, "admin", "admin", "admin");
    }
    replaceCache(AtomicOperationsManager.class, operations, originalReads);
    replaceCache(AbstractStorage.class, storage, originalReads);
    observeDiskCache(database);
    assertFirstWriteDiagnostics(new PageFileIdentity(PageFileRole.INDEX_DATA, 9000),
        new PageFileIdentity(PageFileRole.INDEX_NULL_BUCKET, 9000));
  }

  private void assertFirstWriteDiagnostics(PageFileIdentity data, PageFileIdentity bucket)
      throws Exception {
    var tree = diagnosticTree(data, bucket);
    withStorageWriteLock(() -> operations.executeInsideAtomicOperation(
        op -> tree.create(op, new IndexMultiValuKeySerializer(), TYPES, TYPES.length)));
    var observer = diagnosticTree(data, bucket);
    operations.executeInsideAtomicOperation(op -> load(observer, op));
    String markerName = storage.getWriteCache().fileNameById(observer.getFileId());
    operations.executeInsideAtomicOperation(op -> {
      updateEntryPoint(op, tree.getFileId(), entry -> entry.setPagesSize(0));
    });
    operations.executeInsideAtomicOperation(op -> assertNamedPutFailure(
        () -> observer.put(op, KEY, VALUE), "committed page", markerName));

    operations.executeInsideAtomicOperation(tree::delete);
    // A new layout-30 owner has a fresh identity.
    var emptyData = data == null ? null : new PageFileIdentity(data.role(), data.componentId() + 1);
    var emptyBucket =
        bucket == null ? null : new PageFileIdentity(bucket.role(), bucket.componentId() + 1);
    withStorageWriteLock(() -> operations.executeInsideAtomicOperation(op -> {
      if (emptyData == null) {
        op.addFile(DATA);
        op.addFile(BUCKET);
      } else {
        for (var identity : List.of(emptyData, emptyBucket)) {
          op.addFile(PageFileNames.layout28(identity),
              AbstractWriteCache.composeFileId(storage.getWriteCache().getId(),
                  identity.internalId()),
              false, false);
        }
      }
    }));
    var writer = diagnosticTree(emptyData, emptyBucket);
    var contender = diagnosticTree(emptyData, emptyBucket);
    operations.executeInsideAtomicOperation(op -> {
      load(writer, op);
      load(contender, op);
    });
    String openedName = storage.getWriteCache().fileNameById(contender.getFileId());
    try (var scope = new WriterScope()) {
      assertThat(writer.put(scope.operation, KEY, VALUE)).isTrue();
      assertContenderRejectedOnAnotherThread(contender, KEY, openedName);
      failDuringApply(scope, 2);
    }
    operations.executeInsideAtomicOperation(
        op -> assertInDoubt(() -> contender.firstKey(op), openedName));
  }

  private void withStorageWriteLock(CheckedAction action) throws Exception {
    var lock = (ScalableRWLock) field(AbstractStorage.class, "stateLock").get(storage);
    lock.writeLock().lock();
    try {
      action.run();
    } finally {
      lock.writeLock().unlock();
    }
  }

  private BTree<CompositeKey> diagnosticTree(PageFileIdentity data, PageFileIdentity bucket) {
    return data == null ? newTree(BTree.FormatPolicy.LAZY_PAGES, storage)
        : new BTree<>(NAME, ".cbt", ".nbt", storage,
            storage.getComponentsFactory().binarySerializerFactory, data, bucket,
            BTree.FormatPolicy.LAZY_PAGES);
  }

  @Test
  public void failedClaimProbeLeavesNoRegistrationAndAnotherHandleCanWrite() throws Exception {
    var tree = emptyDiscoveredTree();
    var other = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    var id = tree.getFileId();
    var failure = new IllegalArgumentException("physical probe failed");
    doThrow(failure).doAnswer(call -> originalReads.silentLoadForRead(id, 0,
        storage.getWriteCache(), true)).when(reads).silentLoadForRead(
            id, 0, storage.getWriteCache(), true);
    operations.executeInsideAtomicOperation(op -> {
      var observed = observedOperation(op);
      assertThatThrownBy(() -> tree.put(observed, KEY, VALUE)).cause().isSameAs(failure);
      verifyNoWriteAttempts(observed);
      verify(observed, never()).registerCommitResult(anyLong(), any());
      assertThat(tree.get(KEY, observed)).isNull();
      assertThat(binding(tree).data().state()).isEqualTo(State.UNINITIALISED);
    });
    operations.executeInsideAtomicOperation(op -> assertThat(other.put(op, KEY, VALUE)).isTrue());
  }

  @Test
  public void failuresWhileUpdatingSizeAfterFirstEntryForceRollbackAndPreserveThrowable()
      throws Exception {
    var ids = createEmptyFiles();
    var checked = new IOException("entry-point write failed");
    var error = new LinkageError("entry-point write failed");
    var tree = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    var other = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    var files = binding(other);
    for (var key : new CompositeKey[] {KEY, null}) {
      for (var failure : new Throwable[] {checked, error}) {
        var before = storage.getWALInstance().end();
        var sizeLoads = new AtomicInteger();
        try (var scope = new WriterScope()) {
          var writer = scope.operation;
          var observed = observedOperation(writer);
          doAnswer(call -> {
            assertThat(tree.get(key, writer)).isEqualTo(VALUE);
            sizeLoads.incrementAndGet();
            throw failure;
          }).when(observed).loadPageForWrite(ids[0], 0, 1, true);
          IndexCountDelta.accumulate(writer, Integer.MAX_VALUE, 1, false);
          var deltas = writer.getIndexCountDeltas();
          var thrown = catchThrowable(() -> tree.put(observed, key, VALUE));
          assertThat(sizeLoads.get()).isOne();
          assertThat(writer.isRollbackInProgress()).isTrue();
          assertFirstWriteFailure(thrown, failure);
          scope.end();
          assertThat(deltas.isPersisted()).isFalse();
        }
        assertThat(pageWalSince(before, ids)).isEmpty();
        assertThat(storage.getWriteCache().getFilledUpTo(ids[0])).isZero();
        assertThat(storage.getWriteCache().getFilledUpTo(ids[1])).isZero();
        assertThat(files.data().state()).isEqualTo(State.UNINITIALISED);
        readEmptyTree(key == null, other);
      }
    }
    operations.executeInsideAtomicOperation(op -> assertThat(other.put(op, null, VALUE)).isTrue());
  }

  @Test
  public void rootAllocationFailuresAfterPrivatePageZeroForceRollbackAndPreserveThrowable()
      throws Exception {
    var ids = createEmptyFiles();
    var tree = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    var other = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    var files = binding(other);
    for (var key : new CompositeKey[] {KEY, null}) {
      for (var failure : new Throwable[] {new IOException("root allocation failed"),
          new LinkageError("root allocation failed")}) {
        var before = storage.getWALInstance().end();
        try (var scope = new WriterScope()) {
          var writer = scope.operation;
          var observed = observedOperation(writer);
          doAnswer(call -> {
            assertThat(writer.hasChangesForPage(ids[0], 0)).isTrue();
            assertThat(writer.hasChangesForPage(ids[0], 1)).isFalse();
            throw failure;
          }).when(observed).allocatePageForWrite(ids[0], 1);
          IndexCountDelta.accumulate(writer, Integer.MAX_VALUE, 1, false);
          var deltas = writer.getIndexCountDeltas();
          var thrown = catchThrowable(() -> tree.put(observed, key, VALUE));
          verify(observed).allocatePageForWrite(ids[0], 1);
          assertFirstWriteFailure(thrown, failure);
          assertThat(writer.isRollbackInProgress()).isTrue();
          scope.end();
          assertThat(deltas.isPersisted()).isFalse();
        }
        assertThat(pageWalSince(before, ids)).isEmpty();
        assertThat(storage.getWriteCache().getFilledUpTo(ids[0])).isZero();
        assertThat(storage.getWriteCache().getFilledUpTo(ids[1])).isZero();
        assertThat(files.data().state()).isEqualTo(State.UNINITIALISED);
        readEmptyTree(key == null, other);
      }
    }
    operations.executeInsideAtomicOperation(op -> assertThat(other.put(op, null, VALUE)).isTrue());
    operations.executeInsideAtomicOperation(op -> {
      assertThat(other.get(null, op)).isEqualTo(VALUE);
      assertThat(other.size(op)).isOne();
    });
  }

  private static void assertFirstWriteFailure(Throwable thrown, Throwable injected) {
    if (injected instanceof IOException) {
      assertThat(thrown).isExactlyInstanceOf(CommonStorageComponentException.class);
      assertThat(thrown.getCause()).isSameAs(injected);
    } else {
      assertThat(thrown).isSameAs(injected);
    }
  }

  @Test
  public void oversizedFirstKeyFailsBeforeClaimDiscoveryOrValidation() throws Exception {
    var ids = createEmptyFiles();
    var tree = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    field(BTree.class, "maxKeySize").setInt(tree, 1);
    clearInvocations(reads);
    operations.executeInsideAtomicOperation(op -> {
      var observed = observedOperation(op);
      assertThatThrownBy(() -> tree.validatedPut(observed, KEY, VALUE, (key, old, value) -> {
        throw new AssertionError("Size rejection precedes validation");
      })).hasMessageContaining("Key size");
      verifyNoWriteAttempts(observed);
      verify(observed, never()).registerCommitResult(anyLong(), any());
    });
    verifyNoReadAttempts(ids[0]);
    assertThat(binding(tree).data().state()).isEqualTo(State.UNKNOWN);
  }

  @Test
  public void failedSecondRegistrationKeepsTheEnrolledClaimUntilRollback()
      throws Exception {
    var tree = emptyDiscoveredTree();
    var other = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    var files = binding(tree);
    var failure = new IllegalStateException("second registration refused");
    try (var scope = new WriterScope()) {
      var writer = scope.operation;
      var observed = observedOperation(writer);
      doThrow(failure).when(observed).registerCommitResult(eq(files.nullBucket().id()), any());
      assertThatThrownBy(() -> tree.put(observed, null, VALUE)).cause().isSameAs(failure);
      verifyNoWriteAttempts(observed);
      assertThat(writer.isRollbackInProgress()).isTrue();
      assertThat(writer.filledUpTo(files.data().id())).isZero();
      assertThat(writer.filledUpTo(files.nullBucket().id())).isZero();
      assertContenderRejectedOnAnotherThread(other, KEY, DATA);
      scope.end();
    }
    assertThat(files.data().state()).isEqualTo(State.UNINITIALISED);
    assertThat(files.nullBucket().state()).isEqualTo(State.UNINITIALISED);
    operations.executeInsideAtomicOperation(op -> assertThat(other.put(op, null, VALUE)).isTrue());
  }

  @Test
  public void allocationRefusalAfterRegistrationKeepsDataClaimUntilRollback() throws Exception {
    var tree = emptyDiscoveredTree();
    var other = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    var settlement = new AtomicReference<CommitResult>();
    try (var scope = new WriterScope()) {
      var writer = scope.operation;
      var id = tree.getFileId();
      writer.releasePageFromWrite(writer.allocatePageForWrite(id, 1));
      var observed = captureCommitResults(writer, (callback, file, result) -> {
        callback.accept(file, result);
        settlement.set(result);
      });
      assertThatThrownBy(() -> tree.put(observed, KEY, VALUE))
          .isExactlyInstanceOf(CommonStorageComponentException.class);
      verify(observed).registerCommitResult(eq(id), any());
      verify(observed).allocatePageForWrite(id, 0);
      assertThat(writer.hasChangesForPage(id, 0)).isFalse();
      assertThat(writer.isRollbackInProgress()).isTrue();
      assertContenderRejectedOnAnotherThread(other, KEY, DATA);
      scope.end();
    }
    assertThat(settlement.get()).isEqualTo(CommitResult.ROLLED_BACK);
    operations.executeInsideAtomicOperation(op -> assertThat(other.put(op, KEY, VALUE)).isTrue());
  }

  private void assertContenderRejectedOnAnotherThread(BTree<CompositeKey> other,
      CompositeKey key, String name) throws Exception {
    var contender = new FutureTask<Void>(() -> {
      assertContenderRejected(other, key, name);
      return null;
    });
    Thread.ofPlatform().daemon().start(contender);
    contender.get(20, TimeUnit.SECONDS);
  }

  private void assertContenderRejected(BTree<CompositeKey> other, CompositeKey key, String name)
      throws IOException {
    try (var scope = new WriterScope()) {
      var observed = observedOperation(scope.operation);
      assertNamedPutFailure(() -> other.put(observed, key, VALUE), "first writer", name);
      verifyNoWriteAttempts(observed);
      verify(observed, never()).registerCommitResult(anyLong(), any());
    }
  }

  @Test
  public void firstNullWriterExcludesAnotherHandleWhileTentativeAndRegistered() throws Exception {
    var tree = emptyDiscoveredTree();
    var other = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    operations.executeInsideAtomicOperation(op -> assertThat(tree.put(op, KEY, VALUE)).isTrue());
    var validating = new CountDownLatch(1);
    var register = new CountDownLatch(1);
    var registered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var writer = new FutureTask<Void>(() -> {
      try (var scope = new WriterScope()) {
        assertThat(tree.validatedPut(scope.operation, null, VALUE, (key, old, value) -> {
          validating.countDown();
          awaitUninterrupted(register);
          return value;
        })).isOne();
        registered.countDown();
        await(release);
      }
      return null;
    });
    Thread.ofPlatform().daemon().start(writer);
    try {
      await(validating);
      assertContenderRejected(other, null, BUCKET);
      register.countDown();
      await(registered);
      assertContenderRejected(other, null, BUCKET);
    } finally {
      register.countDown();
      release.countDown();
      writer.get(20, TimeUnit.SECONDS);
    }
    operations.executeInsideAtomicOperation(op -> assertThat(other.put(op, null, VALUE)).isTrue());
  }

  private static void awaitUninterrupted(CountDownLatch latch) {
    try {
      await(latch);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  @Test
  public void tentativeClaimRejectsAnotherHandleWhileValidatorRunsAndIgnoreReleasesIt()
      throws Exception {
    var tree = emptyDiscoveredTree();
    var other = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    var validating = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var task = new FutureTask<Void>(() -> {
      operations.executeInsideAtomicOperation(op -> {
        assertThat(tree.validatedPut(op, KEY, VALUE, (key, old, value) -> {
          validating.countDown();
          try {
            await(release);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
          }
          return com.jetbrains.youtrackdb.internal.core.index.engine.IndexEngineValidator.IGNORE;
        })).isEqualTo(-1);
      });
      return null;
    });
    Thread.ofPlatform().daemon().start(task);
    try {
      await(validating);
      clearInvocations(reads);
      operations.executeInsideAtomicOperation(op -> {
        var observed = observedOperation(op);
        assertThat(other.get(KEY, observed)).isNull();
        assertNamedPutFailure(() -> other.put(observed, KEY, VALUE), "first writer", DATA);
        verifyNoWriteAttempts(observed);
        verify(observed, never()).registerCommitResult(anyLong(), any());
      });
      verifyNoReadAttempts(tree.getFileId());
    } finally {
      release.countDown();
      task.get(20, TimeUnit.SECONDS);
    }
    operations.executeInsideAtomicOperation(op -> assertThat(other.put(op, KEY, VALUE)).isTrue());
  }

  @Test
  public void memoryFirstWriteRollbackKeepsLogicalEmptyStateAndRetryWorks() throws Exception {
    db.create("memoryFirstWrite", DatabaseType.MEMORY, "admin", "admin", "admin");
    try (var session = db.open("memoryFirstWrite", "admin", "admin")) {
      var memory = session.getStorage();
      var manager = memory.getAtomicOperationsManager();
      var tree = newTree(BTree.FormatPolicy.LAZY_PAGES, memory);
      manager.executeInsideAtomicOperation(op -> {
        op.addFile(DATA);
        op.addFile(BUCKET);
      });
      manager.executeInsideAtomicOperation(op -> load(tree, op));
      manager.executeInsideAtomicOperation(op -> {
        assertThat(tree.put(op, null, VALUE)).isTrue();
        assertThat(tree.get(null, op)).isEqualTo(VALUE);
        op.rollbackInProgress();
      });
      manager.executeInsideAtomicOperation(op -> {
        assertThat(tree.get(null, op)).isNull();
        assertThat(tree.size(op)).isZero();
        assertThat(tree.put(op, null, PRIVATE_VALUE)).isTrue();
      });
      manager.executeInsideAtomicOperation(op -> {
        assertThat(tree.get(null, op)).isEqualTo(PRIVATE_VALUE);
        assertThat(tree.size(op)).isOne();
      });
    }
  }

  @Test
  public void firstWriteThenPhysicalDeleteSettlesBeforeDetachingBothFiles() throws Exception {
    var tree = emptyDiscoveredTree();
    var files = binding(tree);
    var settlement = new AtomicReference<PairStates>();
    var outcome = new AtomicReference<CommitResult>();
    var callbackFailure = new AtomicReference<Throwable>();
    operations.executeInsideAtomicOperation(op -> {
      var observed = observeSettlementFailures(op, callbackFailure);
      assertThat(tree.put(observed, null, VALUE)).isTrue();
      tree.delete(op);
      long sentinel = op.addFile("observe-before-file-detach");
      op.registerCommitResult(sentinel, (id, result) -> {
        settlement.set(PairStates.capture(files));
        outcome.set(result);
      });
    });
    assertThat(callbackFailure.get()).isNull();
    assertThat(outcome.get()).isEqualTo(CommitResult.APPLIED);
    assertThat(settlement.get()).isEqualTo(PairStates.INITIALISED);
    assertThat(files.data().state()).isNull();
    assertThat(files.nullBucket().state()).isNull();
    assertThat(boundTokens()).doesNotContainKeys(files.data().id(), files.nullBucket().id());
  }

  @Test
  public void bothSlotsStayEmptyAfterPageApplyUntilOneResultPublishesThem() throws Exception {
    var tree = emptyDiscoveredTree();
    var observer = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    var files = binding(tree);
    var observerFiles = binding(observer);
    var applied = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var firstDelivery = new AtomicReference<PairStates>();
    var firstSnapshot = new AtomicReference<BTreeFileStates.Snapshot>();
    var callbackFailure = new AtomicReference<Throwable>();
    var writerTask = new FutureTask<Void>(() -> {
      try (var scope = new WriterScope()) {
        var writer = scope.operation;
        long beforeId = writer.addFile("before-first-write-result");
        long betweenId = writer.addFile("between-first-write-results");
        writer.registerCommitResult(beforeId, (fileId, result) -> {
          // Failure before END still delivers rollback to the test sentinels.
          if (result == CommitResult.APPLIED) {
            applied.countDown();
            try {
              awaitUninterrupted(release);
            } catch (Throwable failure) {
              callbackFailure.compareAndSet(null, failure);
              throw failure;
            }
          }
        });
        var observed = observeSettlementFailures(writer, callbackFailure);
        assertThat(tree.put(observed, KEY, VALUE)).isTrue();
        writer.registerCommitResult(betweenId, (fileId, result) -> {
          var snapshot = observerFiles.snapshot();
          firstSnapshot.set(snapshot);
          firstDelivery.set(PairStates.capture(observerFiles, snapshot));
        });
        assertThat(tree.put(observed, null, VALUE)).isTrue();
        scope.end();
      }
      return null;
    });
    Thread.ofPlatform().daemon().start(writerTask);
    try {
      await(applied);
      // The result delivery has started, so the pages are already shared.
      assertThat(storage.getWriteCache().getFilledUpTo(files.data().id())).isEqualTo(2);
      assertThat(storage.getWriteCache().getFilledUpTo(files.nullBucket().id())).isEqualTo(1);
      assertThat(PairStates.capture(observerFiles)).isEqualTo(PairStates.UNINITIALISED);
      clearInvocations(reads);
      operations.executeInsideAtomicOperation(op -> {
        assertThat(observer.size(op)).isZero();
        assertThat(observer.get(null, op)).isNull();
        assertThat(observer.get(null, op)).isNull();
        assertThat(observer.size(op)).isZero();
      });
      assertContenderRejected(observer, null, DATA);
      verifyNoReadAttempts(files.data().id());
      verifyNoReadAttempts(files.nullBucket().id());
      assertThat(PairStates.capture(observerFiles)).isEqualTo(PairStates.UNINITIALISED);
    } finally {
      release.countDown();
      writerTask.get(20, TimeUnit.SECONDS);
    }
    assertThat(callbackFailure.get()).isNull();
    assertThat(firstDelivery.get()).isEqualTo(PairStates.INITIALISED);
    var after = observerFiles.snapshot();
    assertThat(PairStates.capture(observerFiles, after)).isEqualTo(PairStates.INITIALISED);
    assertThat(after).isSameAs(firstSnapshot.get());
    operations.executeInsideAtomicOperation(op -> {
      assertThat(observer.get(null, op)).isEqualTo(VALUE);
      assertThat(observer.get(KEY, op)).isEqualTo(VALUE);
      assertThat(observer.size(op)).isEqualTo(2);
    });
  }

  private record PairStates(State data, State bucket) {
    private static final PairStates INITIALISED =
        new PairStates(State.INITIALISED, State.INITIALISED);
    private static final PairStates UNINITIALISED =
        new PairStates(State.UNINITIALISED, State.UNINITIALISED);

    private static PairStates capture(BTreeFileStates.Binding files) {
      return capture(files, files.snapshot());
    }

    private static PairStates capture(BTreeFileStates.Binding files,
        BTreeFileStates.Snapshot snapshot) {
      return new PairStates(snapshot.state(files.data()), snapshot.state(files.nullBucket()));
    }
  }

  private static AtomicOperation observeSettlementFailures(AtomicOperation op,
      AtomicReference<Throwable> callbackFailure) {
    return captureCommitResults(op, (callback, file, result) -> {
      try {
        callback.accept(file, result);
      } catch (Throwable failure) {
        callbackFailure.compareAndSet(null, failure);
        throw failure;
      }
    });
  }

  @Test
  public void rollbackFlagWithoutCallerErrorKeepsEmptySnapshotAndAllowsNewResult()
      throws Exception {
    var tree = emptyDiscoveredTree();
    var files = binding(tree);
    var empty = files.snapshot();
    try (var scope = new WriterScope()) {
      assertThat(tree.put(scope.operation, null, VALUE)).isTrue();
      scope.operation.rollbackInProgress();
      scope.end();
    }
    assertThat(files.snapshot()).isSameAs(empty);

    try (var scope = new WriterScope()) {
      assertThat(tree.put(scope.operation, KEY, VALUE)).isTrue();
      scope.operation.rollbackInProgress();
      scope.end();
    }
    assertThat(files.snapshot()).isSameAs(empty);

    var other = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    operations.executeInsideAtomicOperation(op -> assertThat(other.put(op, KEY, VALUE)).isTrue());
    assertThat(files.data().state()).isEqualTo(State.INITIALISED);
    assertThat(files.nullBucket().state()).isEqualTo(State.UNINITIALISED);
    clearInvocations(reads);
    operations.executeInsideAtomicOperation(op -> {
      assertThat(tree.size(op)).isOne();
      assertThat(tree.get(null, op)).isNull();
    });
    verifyNoReadAttempts(files.nullBucket().id());
  }

  @Test
  public void failedDataApplyFencesPageAccessButNotShortKeysBufferedEntriesOrLifecycle()
      throws Exception {
    var tree = emptyDiscoveredTree();
    var files = binding(tree);
    try (var scope = new WriterScope(); var stream = tree.allEntries(scope.operation)) {
      var writer = scope.operation;
      assertThat(tree.put(writer, KEY, VALUE)).isTrue();
      assertThat(tree.put(writer, new CompositeKey("key", 2L), PRIVATE_VALUE)).isTrue();
      var buffered = stream.spliterator();
      assertThat(buffered.tryAdvance(entry -> assertThat(entry.second()).isEqualTo(VALUE)))
          .isTrue();
      failDuringApply(scope, 2);
      clearInvocations(reads);
      assertThat(buffered.tryAdvance(entry -> assertThat(entry.second()).isEqualTo(PRIVATE_VALUE)))
          .isTrue();
      verifyNoReadAttempts(files.data().id());
    }

    var observer = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    assertThat(PairStates.capture(binding(observer)))
        .isEqualTo(new PairStates(State.IN_DOUBT, State.UNINITIALISED));
    clearInvocations(reads);
    try (var scope = new WriterScope()) {
      var next = observedOperation(scope.operation);
      assertThat(observer.get(null, next)).isNull();
      assertThat(observer.getVisible(new CompositeKey(), snapshot(), next)).isNull();
      assertThat(observer.getVisibleForHistogram(new CompositeKey(), snapshot(), next, () -> {
      })).isNull();
      assertInDoubt(() -> observer.get(KEY, next), DATA);
      assertInDoubt(() -> observer.getVisible(new CompositeKey("key"), snapshot(), next), DATA);
      assertInDoubt(() -> observer.size(next), DATA);
      assertInDoubt(() -> observer.put(next, KEY, VALUE), DATA);
      assertInDoubt(() -> observer.put(next, null, VALUE), DATA);
      assertInDoubt(() -> observer.remove(next, KEY), DATA);
      assertInDoubt(() -> observer.remove(next, null), DATA);
      assertInDoubt(() -> observer.firstKey(next), DATA);
      assertInDoubt(() -> observer.lastKey(next), DATA);
      assertInDoubt(() -> observer.getApproximateEntriesCount(next), DATA);
      assertInDoubt(() -> observer.setApproximateEntriesCount(next, 0), DATA);
      assertInDoubt(() -> observer.addToApproximateEntriesCount(next, 0), DATA);
      assertInDoubt(() -> observer.firstKeyForHistogram(next, () -> {
      }), DATA);
      assertInDoubt(() -> observer.getVisibleForHistogram(new CompositeKey("key"), snapshot(),
          next, () -> {
          }), DATA);
      assertInDoubt(() -> observer.assertFreePages(next), DATA);
      for (var kind : List.of(Cursor.MAJOR_ASC, Cursor.MAJOR_DESC, Cursor.HISTOGRAM)) {
        try (var stream = kind.open(observer, next, () -> {
        })) {
          assertInDoubt(() -> stream.spliterator().tryAdvance(entry -> {
          }), DATA);
        }
      }
      assertNoGuardedPageAttempts(next, files);
    }
    observer.close();
    var fresh = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    operations.executeInsideAtomicOperation(fresh::delete);
    assertThat(storage.getWriteCache().exists(files.data().id())).isFalse();
    assertThat(files.data().state()).isNull();
  }

  @Test
  public void failedBucketApplyFencesRawNullAccessAfterLaterBindButLeavesDataReadable()
      throws Exception {
    var tree = emptyDiscoveredTree();
    operations.executeInsideAtomicOperation(op -> assertThat(tree.put(op, KEY, VALUE)).isTrue());
    try (var scope = new WriterScope()) {
      assertThat(tree.put(scope.operation, null, PRIVATE_VALUE)).isTrue();
      failDuringApply(scope, 1);
    }

    var observer = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    var files = binding(observer);
    assertThat(PairStates.capture(files))
        .isEqualTo(new PairStates(State.INITIALISED, State.IN_DOUBT));
    clearInvocations(reads);
    try (var scope = new WriterScope()) {
      var next = observedOperation(scope.operation);
      assertInDoubt(() -> observer.get(null, next), BUCKET);
      assertInDoubt(() -> observer.put(next, null, VALUE), BUCKET);
      assertInDoubt(() -> observer.remove(next, null), BUCKET);
      assertNoGuardedPageAttempts(next, files);
      assertThat(observer.get(KEY, next)).isEqualTo(VALUE);
    }
  }

  @Test
  public void pairedApplyFailurePublishesBothSlotsInDoubtAtFirstDelivery() throws Exception {
    var tree = emptyDiscoveredTree();
    var files = binding(tree);
    var atDelivery = new AtomicReference<PairStates>();
    try (var scope = new WriterScope()) {
      var op = scope.operation;
      long sentinel = op.addFile("observe-between-uncertain-results");
      assertThat(tree.put(op, KEY, VALUE)).isTrue();
      op.registerCommitResult(sentinel, (id, result) -> atDelivery.set(PairStates.capture(files)));
      assertThat(tree.put(op, null, PRIVATE_VALUE)).isTrue();
      failDuringApply(scope, 2);
    }
    var expected = new PairStates(State.IN_DOUBT, State.IN_DOUBT);
    assertThat(atDelivery.get()).isEqualTo(expected);
    assertThat(PairStates.capture(binding(loadedTree(BTree.FormatPolicy.LAZY_PAGES))))
        .isEqualTo(expected);
  }

  private void failDuringApply(WriterScope scope, int failureAttempt) {
    var failure = new IllegalStateException("Page apply stopped");
    var attempts = new AtomicInteger();
    installBeforePageApply(scope.operation, file -> {
      if (attempts.incrementAndGet() == failureAttempt) {
        throw failure;
      }
    });
    discardAfterUncertainApply = true;
    assertThatThrownBy(scope::end).isSameAs(failure);
    assertThat(attempts.get()).isEqualTo(failureAttempt);
  }

  private void assertNoGuardedPageAttempts(AtomicOperation observed, BTreeFileStates.Binding files)
      throws IOException {
    verify(observed, never()).loadPageForRead(anyLong(), anyLong());
    verifyNoWriteAttempts(observed);
    verifyNoReadAttempts(files.data().id());
    verifyNoReadAttempts(files.nullBucket().id());
  }

  @Test
  public void registeredResultDoesNotOverwriteAReboundSlot() throws Exception {
    var tree = emptyDiscoveredTree();
    var files = binding(tree);
    try (var scope = new WriterScope()) {
      assertThat(tree.put(scope.operation, null, VALUE)).isTrue();
      // Simulate a registry reset between registration and settlement. The live slot has
      // the same file token but a new state lifetime. Leave that slot to discovery.
      operations.getBTreeFileStates().readded(files.data().id());
      scope.end();
    }
    assertThat(files.data().state()).isEqualTo(State.UNKNOWN);
    assertThat(files.nullBucket().state()).isEqualTo(State.INITIALISED);
  }

  private static void assertNamedPutFailure(Runnable put, String detail, String name) {
    assertThatThrownBy(put::run).cause().isInstanceOf(CellBTreeSingleValueV3Exception.class)
        .hasMessageContaining(detail).hasMessageContaining(name);
  }

  private static void assertUnavailable(Runnable access, String name) {
    assertThatThrownBy(access::run).satisfiesAnyOf(
        failure -> assertThat(failure).isInstanceOf(CellBTreeSingleValueV3Exception.class)
            .hasMessageStartingWith("B-tree file has no usable state: " + name),
        failure -> assertThat(failure.getCause())
            .isInstanceOf(CellBTreeSingleValueV3Exception.class)
            .hasMessageStartingWith("B-tree file has no usable state: " + name));
  }

  private void assertUnavailableDataRead(BTree<CompositeKey> tree, long id) throws IOException {
    var reader = operations.startAtomicOperation();
    try {
      clearInvocations(reads);
      assertUnavailable(() -> tree.size(reader), DATA);
      verifyNoReadAttempts(id);
    } finally {
      reader.deactivate();
    }
  }

  private static void assertInDoubt(Runnable access, String name) {
    assertThatThrownBy(access::run).satisfiesAnyOf(
        failure -> assertThat(failure).isInstanceOf(CellBTreeSingleValueV3Exception.class)
            .hasMessageStartingWith("B-tree file is in doubt: " + name),
        failure -> assertThat(failure.getCause())
            .isInstanceOf(CellBTreeSingleValueV3Exception.class)
            .hasMessageStartingWith("B-tree file is in doubt: " + name));
  }

  private BTree<CompositeKey> emptyDiscoveredTree() throws IOException {
    createEmptyFiles();
    var tree = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    readEmptyTree(false, tree);
    readEmptyTree(true, tree);
    return tree;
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
    assertUnavailableDataRead(retained, ids[0]);
  }

  @Test
  public void uncertainDeletionBeforePhysicalApplyDoesNotReattachRetainedHandle()
      throws Exception {
    var ids = createEmptyFiles();
    var retained = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    readEmptyTree(false, retained);
    var failure = new IllegalStateException("Deletion failed before physical apply");
    doThrow(failure).when(reads).deleteFile(ids[0], storage.getWriteCache());
    try (var scope = new WriterScope()) {
      scope.operation.deleteFile(ids[0]);
      discardAfterUncertainApply = true;
      assertThatThrownBy(scope::end).isSameAs(failure);
    }
    assertThat(storage.getWriteCache().exists(DATA)).isTrue();
    assertUnavailableDataRead(retained, ids[0]);
    var fresh = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    assertThat(binding(fresh).data()).isNotSameAs(binding(retained).data());
    operations.executeInsideAtomicOperation(op -> {
      assertThat(fresh.put(op, KEY, VALUE)).isTrue();
      clearInvocations(reads);
      assertUnavailable(() -> retained.get(KEY, op), DATA);
      verifyNoReadAttempts(ids[0]);
      assertThat(fresh.get(KEY, op)).isEqualTo(VALUE);
    });
    assertUnavailableDataRead(retained, ids[0]);
  }

  @Test
  public void uncertainDeletionReleasesAnInDoubtFileWithoutUnfencingItsHandles()
      throws Exception {
    var tree = emptyDiscoveredTree();
    try (var firstWriter = new WriterScope()) {
      assertThat(tree.put(firstWriter.operation, KEY, VALUE)).isTrue();
      failDuringApply(firstWriter, 2);
    }
    var observer = loadedTree(BTree.FormatPolicy.LAZY_PAGES);
    var file = binding(observer).data();
    assertThat(file.state()).isEqualTo(State.IN_DOUBT);
    var failure = new IllegalStateException("In-doubt file deletion failed");
    doThrow(failure).when(reads).deleteFile(file.id(), storage.getWriteCache());
    try (var deleting = new WriterScope()) {
      deleting.operation.deleteFile(file.id());
      assertThatThrownBy(deleting::end).isSameAs(failure);
    }
    assertThat(file.state()).isNull();
    assertUnavailableDataRead(tree, file.id());
    assertUnavailableDataRead(observer, file.id());
  }

  @Test
  public void failedIndexRemovalKeepsRegisteredEngineAndRejectedWritePoisonsStorage()
      throws Exception {
    try (var session = db.open("fileStates", "admin", "admin")) {
      session.execute("create class ReleasedIndex").close();
      session.execute("create property ReleasedIndex.label STRING").close();
      session.execute("create index ReleasedIndex.label on ReleasedIndex (label) UNIQUE")
          .close();
      var index = session.getSharedContext().getIndexManager().getIndex("ReleasedIndex.label");
      int indexId = index.getIndexId();
      var engine = storage.getIndexEngine(indexId);
      var tree = engineTree(indexId);
      long id = tree.getFileId();
      String name = storage.getWriteCache().fileNameById(id);
      var fault = new IllegalStateException("Index deletion failed before physical removal");
      doThrow(fault).when(reads).deleteFile(id, storage.getWriteCache());
      discardAfterUncertainApply = true;
      assertThatThrownBy(() -> storage.deleteIndexEngine(indexId)).isSameAs(fault);
      assertThat(storage.getIndexEngine(indexId)).isSameAs(engine);
      assertThat(binding(tree).data().state()).isNull();
      storage.checkErrorState();

      var reader = operations.startAtomicOperation();
      try {
        clearInvocations(reads);
        assertUnavailable(() -> tree.get(KEY, reader), name);
        verifyNoReadAttempts(id);
      } finally {
        reader.deactivate();
      }
      storage.checkErrorState();
      session.begin();
      session.newEntity("ReleasedIndex").setProperty("label", "blocked");
      assertUnavailable(session::commit, name);
      assertThatThrownBy(storage::checkErrorState).hasMessageContaining("re-open the storage");
    }
  }

  @Test
  public void failedApplyLeavesCreatorRejectingWithoutGuardingCloseOrFileDelete()
      throws Exception {
    var tree = newTree(BTree.FormatPolicy.LAZY_PAGES, storage);
    var failure = new IllegalStateException("Creator page apply failed");
    try (var scope = new WriterScope()) {
      populateNewTree(tree, scope.operation);
      installBeforePageApply(scope.operation, ignored -> {
        throw failure;
      });
      discardAfterUncertainApply = true;
      assertThatThrownBy(scope::end).isSameAs(failure);
    }
    var files = binding(tree);
    assertUnavailableDataRead(tree, files.data().id());
    assertThat(PairStates.capture(files)).isEqualTo(new PairStates(null, null));
    tree.close();
    operations.executeInsideAtomicOperation(op -> {
      clearInvocations(reads);
      assertUnavailable(() -> tree.put(op, KEY, VALUE), DATA);
      tree.delete(op);
      verifyNoReadAttempts(files.data().id());
      verifyNoReadAttempts(files.nullBucket().id());
    });
    assertThat(storage.getWriteCache().exists(DATA)).isFalse();
    assertThat(storage.getWriteCache().exists(BUCKET)).isFalse();
  }

  @Test
  public void interruptedFallbackReleasesOnlyItsDeliveredFileAcrossTwoTrees() throws Exception {
    var first = newTree(BTree.FormatPolicy.LAZY_PAGES, storage);
    var second = new BTree<CompositeKey>("secondTree", ".sbt", ".nbt",
        BTree.FormatPolicy.LAZY_PAGES, storage);
    var registry = observingRegistry();
    try (var scope = new WriterScope()) {
      var op = scope.operation;
      populateNewTree(first, op);
      populateNewTree(second, op);
      var published = binding(first);
      var pending = binding(second);
      doThrow(new IllegalStateException("Second tree report failed"))
          .when(registry).finishCreate(op, pending.nullBucket().id(), true);
      doThrow(new IllegalStateException("Fallback stopped"))
          .when(registry).invalidate(published.nullBucket().id());
      withRegistry(registry, scope::end);
      var order = inOrder(registry);
      order.verify(registry).finishCreate(op, published.data().id(), true);
      order.verify(registry).finishCreate(op, published.nullBucket().id(), true);
      order.verify(registry).finishCreate(op, pending.data().id(), true);
      order.verify(registry).finishCreate(op, pending.nullBucket().id(), true);
      order.verify(registry).invalidate(published.data().id());
      order.verify(registry).invalidate(published.nullBucket().id());
      assertThat(PairStates.capture(published)).isEqualTo(new PairStates(null, State.UNKNOWN));
      assertThat(PairStates.capture(pending)).isEqualTo(new PairStates(null, null));
      operations.executeInsideAtomicOperation(reader -> {
        clearInvocations(reads);
        assertUnavailable(() -> first.get(KEY, reader), DATA);
        assertUnavailable(() -> second.get(KEY, reader), "secondTree.sbt");
        assertUnavailable(() -> second.get(null, reader), "secondTree.nbt");
        assertThat(first.get(null, reader)).isEqualTo(VALUE);
        assertUnavailable(() -> first.remove(reader, null), DATA);
        assertThat(first.get(null, reader)).isEqualTo(VALUE);
        verifyNoReadAttempts(published.data().id());
        verifyNoReadAttempts(pending.data().id());
        verifyNoReadAttempts(pending.nullBucket().id());
        verifySilentProbes(published.nullBucket().id(), 1);
      });
    }
  }

  @Test
  public void partiallyReportedMultiValueIndexKeepsItsMainKeyRoute() throws Exception {
    try (var session = db.open("fileStates", "admin", "admin")) {
      session.execute("create class ReportedIndex").close();
      session.execute("create property ReportedIndex.label STRING").close();
      var registry = observingRegistry();
      var delegate = operations.getBTreeFileStates();
      var reported = new ArrayList<Long>();
      doAnswer(call -> {
        long id = call.getArgument(1);
        var name = storage.getWriteCache().fileNameById(id);
        if (name.endsWith(".cbt") || name.endsWith(".nbt")) {
          reported.add(id);
          if (reported.size() == 4) {
            throw new IllegalStateException("Final tree receipt failed");
          }
        }
        delegate.finishCreate(call.getArgument(0), id, call.getArgument(2));
        return null;
      }).when(registry).finishCreate(any(), anyLong(), eq(true));
      doThrow(new IllegalStateException("Fallback stopped before release"))
          .when(registry).invalidate(anyLong());
      withRegistry(registry, () -> session.execute(
          "create index ReportedIndex.label on ReportedIndex (label) NOTUNIQUE").close());
      var index = session.getSharedContext().getIndexManager().getIndex("ReportedIndex.label");
      var engine =
          (com.jetbrains.youtrackdb.internal.core.index.engine.v1.BTreeMultiValueIndexEngine) storage
              .getIndexEngine(index.getIndexId());
      var main = (BTree<?>) field(engine.getClass(), "svTree").get(engine);
      var nulls = (BTree<?>) field(engine.getClass(), "nullTree").get(engine);
      var mainFiles = binding(main);
      var nullFiles = binding(nulls);
      assertThat(reported).containsExactly(mainFiles.data().id(), mainFiles.nullBucket().id(),
          nullFiles.data().id(), nullFiles.nullBucket().id());
      var nullName = storage.getWriteCache().fileNameById(nullFiles.data().id());
      operations.executeInsideAtomicOperation(op -> {
        clearInvocations(reads);
        try (var entries = engine.get("missing", op)) {
          assertThat(entries.toList()).isEmpty();
        }
        assertUnavailable(() -> engine.get(null, op).close(), nullName);
        verifyNoReadAttempts(nullFiles.data().id());
        verifyNoReadAttempts(nullFiles.nullBucket().id());
      });
    }
  }

  @Test
  public void interruptedFallbackLeavesNoStrongApplyingOwner() throws Exception {
    var tree = newTree(BTree.FormatPolicy.LAZY_PAGES, storage);
    var delegate = operations.getBTreeFileStates();
    var registry = observingRegistry();
    try (var scope = new WriterScope()) {
      var writer = scope.operation;
      populateNewTree(tree, writer);
      var files = binding(tree);
      long data = files.data().id();
      long bucket = files.nullBucket().id();
      var reader = operations.startAtomicOperation();
      try {
        assertThat(delegate.bind(reader, data, bucket)).isSameAs(files);
      } finally {
        reader.deactivate();
      }
      doThrow(new IllegalStateException("Second creation receipt failed"))
          .when(registry).finishCreate(writer, bucket, true);
      doThrow(new IllegalStateException("Second invalidation failed"))
          .when(registry).invalidate(bucket);

      withRegistry(registry, scope::end);

      var order = inOrder(registry);
      order.verify(registry).finishCreate(writer, data, true);
      order.verify(registry).finishCreate(writer, bucket, true);
      order.verify(registry).invalidate(data);
      order.verify(registry).invalidate(bucket);
      assertThat(writer.isActive()).isFalse();
      assertThat(storage.getWriteCache().exists(DATA)).isTrue();
      assertThat(storage.getWriteCache().exists(BUCKET)).isTrue();
      assertThat(PairStates.capture(files)).isEqualTo(new PairStates(null, null));
      clearInvocations(reads);
      assertUnavailable(() -> tree.get(KEY, writer), DATA);
      verifyNoReadAttempts(data);
      assertUnavailableDataRead(tree, data);

      // Inspect the remaining marker instead of depending on GC timing.
      var markers = (Long2ObjectOpenHashMap<?>) field(BTreeFileStates.Registry.class,
          "applyingCreates").get(delegate);
      assertThat(markers.containsKey(data)).isFalse();
      var marker = markers.get(bucket);
      assertThat(marker).isExactlyInstanceOf(WeakReference.class);
      var reference = (WeakReference<?>) marker;
      assertThat(reference.get()).isSameAs(writer);

      operations.executeInsideAtomicOperation(op -> {
        // An intact marker still identifies the pending pair even after apply deactivates it.
        assertThat(delegate.bind(op, data, bucket)).isSameAs(files);
        // Simulate collection. The ID still fences discovery but cannot select the pair.
        reference.clear();
        var fresh = delegate.bind(op, data, bucket);
        assertThat(fresh).isNotEqualTo(files);
        assertThat(PairStates.capture(fresh)).isEqualTo(new PairStates(State.UNKNOWN, null));
      });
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
    assertUnavailableDataRead(retained, file.id());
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
    assertUnavailableDataRead(retained, ids[0]);
  }

  @Test
  public void foreignHandleCannotDiscoverInstalledFilesUntilCreationApplies() throws Exception {
    // The eager creating operation has no reservation. Cache presence is not a result.
    assertForeignHandleRejectsUntilReport(BTree.FormatPolicy.EAGER_PAGES);
  }

  @Test
  public void foreignHandleCannotReadPrivateCreatorEntriesDuringPageApply() throws Exception {
    assertForeignHandleRejectsUntilReport(BTree.FormatPolicy.LAZY_PAGES);
  }

  private void assertForeignHandleRejectsUntilReport(BTree.FormatPolicy writerPolicy)
      throws Exception {
    var writerTree = newTree(writerPolicy, storage);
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
        assertUnavailable(() -> foreign.get(dataFirst ? KEY : null, op),
            dataFirst ? DATA : BUCKET);
        var files = binding(foreign);
        assertThat(files.data().state()).isNull();
        assertThat(files.nullBucket().state()).isNull();
        verifyNoReadAttempts(files.data().id());
        verifyNoReadAttempts(files.nullBucket().id());
      });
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
    operations.executeInsideAtomicOperation(op -> {
      clearInvocations(reads);
      assertUnavailable(() -> retained.get(KEY, op), DATA);
      assertUnavailable(() -> retained.get(null, op), BUCKET);
      assertUnavailable(() -> retained.getVisible(new CompositeKey("key"), snapshot(), op), DATA);
      assertUnavailable(() -> retained.size(op), DATA);
      assertUnavailable(() -> retained.getApproximateEntriesCount(op), DATA);
      assertUnavailable(() -> retained.setApproximateEntriesCount(op, 0), DATA);
      assertUnavailable(() -> retained.addToApproximateEntriesCount(op, 0), DATA);
      assertUnavailable(() -> retained.remove(op, KEY), DATA);
      assertUnavailable(() -> retained.remove(op, null), BUCKET);
      assertUnavailable(() -> retained.put(op, KEY, VALUE), DATA);
      assertUnavailable(() -> retained.put(op, null, VALUE), DATA);
      for (var endpoint : Endpoint.values()) {
        assertUnavailable(() -> endpoint.read(retained, op), DATA);
      }
      for (var cursor : Cursor.values()) {
        try (var stream = cursor.open(retained, op, () -> {
        })) {
          assertUnavailable(() -> stream.spliterator().tryAdvance(ignored -> {
          }), DATA);
        }
      }
      verifyNoReadAttempts(ids[0]);
      verifyNoReadAttempts(ids[1]);
    });
  }

  @Test
  public void releasingDataLeavesBufferedEntriesAndRejectsTheNextFetch() throws Exception {
    var tree = createPopulatedTree(BTree.FormatPolicy.LAZY_PAGES);
    var id = tree.getFileId();
    operations.executeInsideAtomicOperation(
        op -> tree.put(op, new CompositeKey("key", 2L), PRIVATE_VALUE));
    var reader = operations.startAtomicOperation();
    try (var stream = tree.allEntries(reader)) {
      var cursor = stream.spliterator();
      assertThat(cursor.tryAdvance(entry -> assertThat(entry.second()).isEqualTo(VALUE))).isTrue();
      operations.executeInsideAtomicOperation(tree::delete);
      clearInvocations(reads);
      assertThat(tree.getVisible(new CompositeKey(), snapshot(), reader)).isNull();
      assertThat(cursor.tryAdvance(entry -> assertThat(entry.second()).isEqualTo(PRIVATE_VALUE)))
          .isTrue();
      assertUnavailable(() -> cursor.tryAdvance(ignored -> {
      }), DATA);
      verifyNoReadAttempts(id);
    } finally {
      reader.deactivate();
    }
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
    var tree = newTree(BTree.FormatPolicy.EAGER_PAGES, storage);
    operations.executeInsideAtomicOperation(op -> {
      tree.create(op, new IndexMultiValuKeySerializer(), TYPES, TYPES.length);
      assertThat(op.filledUpTo(tree.getFileId())).isEqualTo(2);
      assertThat(op.filledUpTo(op.loadFile(BUCKET))).isOne();
      tree.put(op, KEY, VALUE);
      tree.put(op, null, VALUE);
    });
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
      clearInvocations(reads);
      assertUnavailable(() -> tree.get(KEY, op), DATA);
      verifyNoReadAttempts(id);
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

  @Test
  public void memoryCachePresenceDoesNotPublishPendingRolledBackOrPartlyReportedFiles()
      throws Exception {
    db.create("memoryState", DatabaseType.MEMORY, "admin", "admin", "admin");
    try (var session = db.open("memoryState", "admin", "admin")) {
      var memory = session.getStorage();
      var manager = memory.getAtomicOperationsManager();
      var registry = manager.getBTreeFileStates();
      var observed = mock(BTreeFileStates.Registry.class,
          withSettings().defaultAnswer(AdditionalAnswers.delegatesTo(registry)));
      for (boolean failReport : new boolean[] {false, true}) {
        var creator = newTree(BTree.FormatPolicy.LAZY_PAGES, memory);
        var writer = manager.startAtomicOperation();
        manager.startToApplyOperations(writer);
        populateNewTree(creator, writer);
        var files = binding(creator);
        var foreign = newTree(BTree.FormatPolicy.LAZY_PAGES, memory);
        manager.executeInsideAtomicOperation(reader -> {
          load(foreign, reader);
          assertUnavailable(() -> foreign.get(KEY, reader), DATA);
        });
        writer.rollbackInProgress();
        if (failReport) {
          doThrow(new IllegalStateException("Rollback report stopped after first receipt"))
              .when(observed).finishCreate(writer, files.nullBucket().id(), false);
        }
        var registryField = field(AtomicOperationsManager.class, "btreeFileStates");
        registryField.set(manager, observed);
        try {
          manager.endAtomicOperation(writer, null);
        } finally {
          registryField.set(manager, registry);
        }
        assertThat(memory.getWriteCache().exists(DATA)).isTrue();
        assertThat(memory.getWriteCache().exists(BUCKET)).isTrue();
        var later = newTree(BTree.FormatPolicy.LAZY_PAGES, memory);
        manager.executeInsideAtomicOperation(reader -> {
          load(later, reader);
          assertThat(PairStates.capture(binding(later))).isEqualTo(new PairStates(null, null));
          assertUnavailable(() -> foreign.get(KEY, reader), DATA);
          assertUnavailable(() -> later.get(KEY, reader), DATA);
          if (failReport) {
            assertUnavailable(() -> creator.get(KEY, reader), DATA);
            assertUnavailable(() -> creator.put(reader, KEY, VALUE), DATA);
          } else {
            assertThat(creator.size(reader)).isZero();
            assertThat(creator.get(KEY, reader)).isNull();
          }
          creator.close();
          creator.delete(reader);
        });
      }
    }
  }

  @Test
  public void physicalMemoryReopenBindsEmptyAndPopulatedIndexes() throws Exception {
    assertPhysicalReopenBindsIndexes(DatabaseType.MEMORY);
  }

  @Test
  public void physicalDiskReopenBindsEmptyAndPopulatedIndexes() throws Exception {
    assertPhysicalReopenBindsIndexes(DatabaseType.DISK);
  }

  private void assertPhysicalReopenBindsIndexes(DatabaseType type) throws Exception {
    db.create("reopenStates", type, "admin", "admin", "admin");
    AbstractStorage owner;
    int emptyId;
    int populatedId;
    try (var session = db.open("reopenStates", "admin", "admin")) {
      session.execute("create class ReopenState").close();
      session.execute("create property ReopenState.empty STRING").close();
      session.execute("create property ReopenState.populated STRING").close();
      session.execute("create index ReopenState.empty on ReopenState (empty) UNIQUE").close();
      session.execute("create index ReopenState.populated on ReopenState (populated) UNIQUE")
          .close();
      var indexManager = session.getSharedContext().getIndexManager();
      emptyId = indexManager.getIndex("ReopenState.empty").getIndexId();
      populatedId = indexManager.getIndex("ReopenState.populated").getIndexId();
      owner = session.getStorage();
    }
    var empty = engineTree(owner, emptyId);
    var populated = engineTree(owner, populatedId);
    assertThat(empty.getFormatPolicy()).isEqualTo(BTree.FormatPolicy.LAZY_PAGES);
    assertThat(populated.getFormatPolicy()).isEqualTo(BTree.FormatPolicy.LAZY_PAGES);
    var before = owner.getAtomicOperationsManager();
    before.executeInsideAtomicOperation(op -> populated.put(op, KEY, VALUE));
    owner.close(null, true);
    assertThat(binding(populated).data().state()).isNull();
    assertThat(binding(empty).data().state()).isNull();
    owner.open(new com.jetbrains.youtrackdb.internal.core.config.ContextConfiguration());

    var after = owner.getAtomicOperationsManager();
    assertThat(after).isNotSameAs(before);
    var openedEmpty = engineTree(owner, emptyId);
    var openedPopulated = engineTree(owner, populatedId);
    assertThat(binding(openedEmpty).data()).isNotSameAs(binding(empty).data());
    assertThat(binding(openedPopulated).data()).isNotSameAs(binding(populated).data());
    after.executeInsideAtomicOperation(op -> {
      assertThat(openedEmpty.get(KEY, op)).isNull();
      assertThat(openedEmpty.size(op)).isZero();
      assertThat(openedPopulated.get(KEY, op)).isEqualTo(VALUE);
      openedEmpty.put(op, KEY, PRIVATE_VALUE);
    });
    after.executeInsideAtomicOperation(op -> {
      assertThat(openedEmpty.get(KEY, op)).isEqualTo(PRIVATE_VALUE);
      assertThat(openedPopulated.get(KEY, op)).isEqualTo(VALUE);
    });
  }

  private BTree<CompositeKey> engineTree(int indexId) throws Exception {
    return engineTree(storage, indexId);
  }

  @SuppressWarnings("unchecked")
  private static BTree<CompositeKey> engineTree(AbstractStorage owner, int indexId)
      throws Exception {
    var engine = owner.getIndexEngine(indexId);
    assertThat(engine).isInstanceOf(BTreeSingleValueIndexEngine.class);
    return (BTree<CompositeKey>) field(BTreeSingleValueIndexEngine.class, "sbTree").get(engine);
  }

  private final class WriterScope implements AutoCloseable {

    private final AtomicOperation operation = startWriter();
    private boolean ended;

    private void end() throws IOException {
      ended = true;
      operations.endAtomicOperation(operation, null);
    }

    @Override
    public void close() throws IOException {
      if (!ended) {
        operation.rollbackInProgress();
        end();
      }
    }
  }

  private interface SettlementObserver {
    void deliver(CommitResultCallback callback, long file, CommitResult result);
  }

  private static AtomicOperation captureCommitResults(AtomicOperation operation,
      SettlementObserver observer) {
    var observed = observedOperation(operation);
    doAnswer(call -> {
      long id = call.getArgument(0);
      CommitResultCallback callback = call.getArgument(1);
      operation.registerCommitResult(id,
          (file, result) -> observer.deliver(callback, file, result));
      return null;
    }).when(observed).registerCommitResult(anyLong(), any());
    return observed;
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
