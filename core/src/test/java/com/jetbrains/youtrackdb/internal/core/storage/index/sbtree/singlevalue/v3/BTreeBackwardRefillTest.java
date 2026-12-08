package com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YouTrackDB.LocalUserCredential;
import com.jetbrains.youtrackdb.api.YouTrackDB.PredefinedLocalRole;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.SequentialTest;
import com.jetbrains.youtrackdb.internal.common.function.TxConsumer;
import com.jetbrains.youtrackdb.internal.common.serialization.types.UTF8Serializer;
import com.jetbrains.youtrackdb.internal.common.util.RawPair;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.storage.cache.ApplyPhaseEpoch;
import com.jetbrains.youtrackdb.internal.core.storage.cache.RefillOutcomeCounters;
import com.jetbrains.youtrackdb.internal.core.storage.cache.RefillOutcomeCounters.Outcome;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsManager;
import com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3.BTree.CursorContinuation;
import com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3.BTree.FormatPolicy;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Spliterator;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.experimental.categories.Category;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

@Category(SequentialTest.class)
@RunWith(Parameterized.class)
public class BTreeBackwardRefillTest {

  private static final int BATCH =
      GlobalConfiguration.INDEX_CURSOR_PREFETCH_SIZE.getValueAsInteger();
  private static final String NAME = "refill";
  private static final String DATA = NAME + ".sbt";
  private static final String BUCKET = NAME + ".nbt";

  @Parameterized.Parameters(name = "{0}")
  public static FormatPolicy[] policies() {
    return FormatPolicy.values();
  }

  @Rule
  public TemporaryFolder folder = new TemporaryFolder();

  private final FormatPolicy policy;
  private YouTrackDBImpl database;
  private AbstractStorage storage;
  private AtomicOperationsManager operations;
  private BTree<String> tree;

  public BTreeBackwardRefillTest(FormatPolicy policy) {
    this.policy = policy;
  }

  @Before
  public void createDiskTree() throws Exception {
    database = (YouTrackDBImpl) YourTracks.instance(folder.getRoot().getAbsolutePath());
    database.create("refills", DatabaseType.DISK,
        new LocalUserCredential("admin", "admin", PredefinedLocalRole.ADMIN));
    try (var session = database.open("refills", "admin", "admin")) {
      storage = session.getStorage();
    }
    operations = storage.getAtomicOperationsManager();
    tree = newTree();
    operations
        .executeInsideAtomicOperation(op -> tree.create(op, UTF8Serializer.INSTANCE, null, 1));
  }

  @After
  public void closeDatabase() {
    if (database != null) {
      database.close();
    }
  }

  private BTree<String> newTree() {
    return new BTree<>(NAME, ".sbt", ".nbt", policy, storage);
  }

  @Test
  public void coldBackwardContinuationReplaysWithoutLoadingDuringTheOptimisticAttempt()
      throws Exception {
    populate(240, 40);
    ColdRefillTestSupport.assertColdContinuation(storage, this::newTree, NAME, false, 240, BATCH,
        i -> key(i, 40));
  }

  @Test
  public void seekTableMatchesFixtureRowsAndLockedContinuationsInEveryBatch() throws Exception {
    int rows = 240;
    int padding = 40;
    populate(rows, padding);
    // Use the fixture keys in descending order without asking either cursor where to start.
    var fixture = IntStream.range(0, rows)
        .map(i -> rows - 1 - i)
        .mapToObj(i -> new RawPair<String, RID>(key(i, padding), new RecordId(5, i)))
        .toList();
    var middleUpper = key(200, padding);
    var middleLower = key(50, padding);
    var smallest = key(0, padding);
    operations.executeInsideAtomicOperation(op -> {
      for (String upper : new String[] {smallest, null, middleUpper, middleUpper + "x"}) {
        for (String lower : new String[] {null, middleLower, middleLower + "x"}) {
          for (boolean includeUpper : new boolean[] {false, true}) {
            for (boolean includeLower : new boolean[] {false, true}) {
              var expected = fixture.stream().filter(row -> {
                var key = row.first();
                return (upper == null || key.compareTo(upper) < 0
                    || includeUpper && key.equals(upper))
                    && (lower == null || key.compareTo(lower) > 0
                        || includeLower && key.equals(lower));
              }).toList();
              var locked = new SpliteratorBackward<>(tree, lower, upper, includeLower,
                  includeUpper, op, true);
              var optimistic = new SpliteratorBackward<>(tree, lower, upper, includeLower,
                  includeUpper, op);
              var actual = compareRefills(locked, optimistic, Outcome.SUCCESS);
              assertEquals("lower=" + lower + " (inclusive=" + includeLower + "), upper=" + upper
                  + " (inclusive=" + includeUpper + ")", expected, actual);
            }
          }
        }
      }
    });
  }

  @Test
  public void unchangedRefillsUseOnlyTheHintAndAnyRequiredLeftSiblingWithoutPins()
      throws Exception {
    populate(240, 40);
    operations.executeInsideAtomicOperation(op -> {
      long id = tree.getFileId();
      var leaf = rightmostLeaf(op);
      int size;
      long left;
      try (var entry = op.loadPageForRead(id, leaf)) {
        var bucket = new CellBTreeSingleValueBucketV3<String>(entry);
        size = bucket.size();
        left = bucket.getLeftSibling();
      }
      assertTrue(size >= 2 * BATCH && left > 1);
      for (int remaining : new int[] {BATCH, 2 * BATCH}) {
        var reader = spy(op);
        var pages = new ArrayList<Long>();
        var pagesReadUnderTreeLock = new ArrayList<Long>();
        doAnswer(call -> {
          long page = call.getArgument(1);
          boolean underTreeLock = tree.isSharedOwner() || tree.isExclusiveOwner();
          var changed = call.callRealMethod();
          pages.add(page);
          if (underTreeLock) {
            pagesReadUnderTreeLock.add(page);
          }
          return changed;
        }).when(reader).hasChangesForPage(eq(id), anyLong());
        var upper = key(240 - size + remaining - 1, 40);
        var optimistic = new SpliteratorBackward<>(tree, null, upper, true, true, reader);
        var locked = new SpliteratorBackward<>(tree, null, upper, true, true, op, true);
        compareBatch(locked, optimistic, Outcome.SUCCESS);
        assertFalse("first refill page visits", pages.isEmpty());
        pages.clear();
        compareBatch(locked, optimistic, Outcome.SUCCESS);
        assertEquals(remaining == BATCH ? List.of(leaf, left) : List.of(leaf), pages);
        assertEquals("optimistic pages read under a tree lock", List.of(), pagesReadUnderTreeLock);
        verify(reader, never()).loadPageForRead(eq(id), anyLong());
      }
    });
  }

  @Test
  public void changedLeftSiblingReplaysWithoutPublishingAndThenReturnsToOptimisticMode()
      throws Exception {
    populate(240, 40);
    operations.executeInsideAtomicOperation(op -> {
      long leaf = rightmostLeaf(op);
      int size;
      try (var entry = op.loadPageForRead(tree.getFileId(), leaf)) {
        size = new CellBTreeSingleValueBucketV3<String>(entry).size();
      }
      // The first refill ends at slot zero of the rightmost leaf.
      var upper = key(240 - size + BATCH - 1, 40);
      var reader = spy(op);
      var scope = spy(op.getOptimisticReadScope());
      doReturn(scope).when(reader).getOptimisticReadScope();
      var optimistic = new SpliteratorBackward<>(tree, null, upper, true, true, reader);
      var locked = new SpliteratorBackward<>(tree, null, upper, true, true, op, true);
      compareBatch(locked, optimistic, Outcome.SUCCESS);
      var before = optimistic.getContinuation();
      assertEquals(-1, before.itemIndex());
      record ValidationObservation(CursorContinuation continuation, int pages) {
      }
      var observations = new ArrayList<ValidationObservation>();
      doAnswer(call -> {
        var observation = new ValidationObservation(optimistic.getContinuation(), scope.count());
        var left = scope.getFrame(1);
        long stamp = left.acquireExclusiveLock();
        left.releaseExclusiveLock(stamp);
        observations.add(observation);
        return call.callRealMethod();
      }).doCallRealMethod().when(scope).validateOrThrow();
      compareBatch(locked, optimistic, Outcome.FALLBACK_VALIDATION);
      assertEquals("left sibling stamp injection count", 1, observations.size());
      assertSame(before, observations.getFirst().continuation());
      assertEquals("pages read before validation", 2, observations.getFirst().pages());
      compareBatch(locked, optimistic, Outcome.SUCCESS);
    });
  }

  @Test
  public void splitOfLeftSiblingChangesTheAlreadyReadRightLinkAndReplaysFirstBatch()
      throws Exception {
    int rows = 40;
    int padding = 500;
    populate(rows, padding);
    // If the writer waits on a reader lock, unwind the reader operation before joining it.
    try (var writer = Executors.newSingleThreadExecutor()) {
      operations.executeInsideAtomicOperation(op -> assertSplitReplaysFirstBatch(op, writer));
    }
  }

  private void assertSplitReplaysFirstBatch(AtomicOperation op, ExecutorService writer)
      throws IOException {
    long id = tree.getFileId();
    long right = rightmostLeaf(op);
    long oldLeft;
    String upper;
    try (var entry = op.loadPageForRead(id, right)) {
      var bucket = new CellBTreeSingleValueBucketV3<String>(entry);
      oldLeft = bucket.getLeftSibling();
      upper = bucket.getKey(0, UTF8Serializer.INSTANCE, null);
    }
    String leftKey;
    try (var entry = op.loadPageForRead(id, oldLeft)) {
      var bucket = new CellBTreeSingleValueBucketV3<String>(entry);
      leftKey = bucket.getKey(bucket.size() - 1, UTF8Serializer.INSTANCE, null);
    }
    record SplitObservation(CursorContinuation continuation, boolean cacheEmpty,
        boolean rightStampValid, long newLeft) {
    }
    var observations = new ArrayList<SplitObservation>();
    var splitFailure = new AtomicReference<Exception>();
    var reader = spy(op);
    var scope = op.getOptimisticReadScope();
    var visited = new ArrayList<Long>();
    var optimistic = new SpliteratorBackward<>(tree, null, upper, true, true, reader);
    doAnswer(call -> {
      long page = call.getArgument(1);
      if (page == oldLeft && !visited.isEmpty() && visited.getLast() == right) {
        var rightFrame = scope.getFrame(scope.count() - 1);
        long rightStamp = scope.getStamp(scope.count() - 1);
        var continuation = optimistic.getContinuation();
        boolean cacheEmpty = optimistic.getDataCache().isEmpty();
        var split = writer.submit(() -> {
          operations.executeInsideAtomicOperation(write -> {
            for (int i = 0; i < 16; i++) {
              tree.put(write, leftKey + key(i, 0), new RecordId(6, i));
            }
          });
          return null;
        });
        try {
          split.get(2, TimeUnit.MINUTES);
        } catch (Exception failure) {
          splitFailure.set(failure);
          throw new IllegalStateException(failure);
        }
        boolean rightStampValid = rightFrame.validate(rightStamp);
        try (var entry = op.loadPageForRead(id, right)) {
          var bucket = new CellBTreeSingleValueBucketV3<String>(entry);
          observations.add(new SplitObservation(continuation, cacheEmpty, rightStampValid,
              bucket.getLeftSibling()));
        }
      }
      var changed = call.callRealMethod();
      visited.add(page);
      return changed;
    }).when(reader).hasChangesForPage(eq(id), anyLong());
    var before = counts();
    List<RawPair<String, RID>> actual;
    try {
      actual = take(optimistic, BATCH);
    } finally {
      // The optimistic attempt can catch the hook failure and replay. Report it here regardless.
      var failure = splitFailure.get();
      if (failure instanceof TimeoutException) {
        throw new AssertionError("Left sibling split did not commit within two minutes. "
            + "The refill may be holding a tree lock.", failure);
      } else if (failure != null) {
        throw new AssertionError("Left sibling split did not commit", failure);
      }
    }
    assertRefill(before, Outcome.FALLBACK_VALIDATION);
    assertTrue(visited.contains(oldLeft));
    assertEquals("left sibling split injection count", 1, observations.size());
    var observation = observations.getFirst();
    assertNull(observation.continuation());
    assertTrue(observation.cacheEmpty());
    assertFalse(observation.rightStampValid());
    assertNotEquals(oldLeft, observation.newLeft());
    var locked = new SpliteratorBackward<>(tree, null, upper, true, true, op, true);
    assertEquals(take(locked, BATCH), actual);
    assertTrue(actual.stream().anyMatch(entry -> entry.first().startsWith(leftKey)));
    assertContinuation(locked, optimistic);
  }

  @Test
  public void committedAnchorDeletionReseeksAtItsInsertionPoint() throws Exception {
    populate(2 * BATCH, 0);
    operations.executeInsideAtomicOperation(op -> {
      var locked = new SpliteratorBackward<>(tree, null, null, true, true, op, true);
      var optimistic = cursor(tree, op);
      compareBatch(locked, optimistic, Outcome.SUCCESS);
      commit(writer -> tree.remove(writer, key(BATCH, 0)));
      compareBatch(locked, optimistic, Outcome.SUCCESS);
      compareBatch(locked, optimistic, Outcome.SUCCESS);
    });
  }

  @Test
  public void ownSlotShiftReplaysBelowTheOriginalAnchor() throws Exception {
    populate(2 * BATCH, 0);
    operations.executeInsideAtomicOperation(op -> {
      var locked = new SpliteratorBackward<>(tree, null, null, true, true, op, true);
      var optimistic = cursor(tree, op);
      compareBatch(locked, optimistic, Outcome.SUCCESS);
      try (var write = op.loadPageForWrite(tree.getFileId(), 1, 1, true)) {
        var bucket = new CellBTreeSingleValueBucketV3<String>(write);
        bucket.removeLeafEntry(0, bucket.getRawKey(0, UTF8Serializer.INSTANCE, null));
      }
      assertFalse(tree.isExclusiveOwner());
      var expected = take(locked, BATCH - 1);
      var before = counts();
      assertEquals(expected, take(optimistic, BATCH - 1));
      assertRefill(before, Outcome.FALLBACK_LOCAL_CHANGES);
      assertContinuation(locked, optimistic);
      op.rollbackInProgress();
    });
  }

  @Test
  public void budgetExhaustionAcrossEmptyRightLeavesDoesNotPublishEndOfData() throws Exception {
    removeLargest(420, 2);
    operations.executeInsideAtomicOperation(op -> {
      var locked = new SpliteratorBackward<>(tree, null, null, true, true, op, true);
      var reader = spy(op);
      var pages = new ArrayList<Long>();
      doAnswer(call -> {
        long page = call.getArgument(1);
        var changed = call.callRealMethod();
        pages.add(page);
        return changed;
      }).when(reader).hasChangesForPage(eq(tree.getFileId()), anyLong());
      var optimistic = cursor(tree, reader);
      var expected = take(locked, 2);
      var before = counts();
      assertEquals(expected, take(optimistic, 2));
      assertRefill(before, Outcome.FALLBACK_PAGE_READ_LIMIT);
      assertContinuation(locked, optimistic);
      assertEquals(8, pages.size());
      assertEquals(-1, optimistic.getContinuation().itemIndex());
    });
  }

  @Test
  public void emptyRightmostLeafCanReachTheNonemptyLeftSibling() throws Exception {
    removeLargest(20, 6);
    operations.executeInsideAtomicOperation(op -> {
      try (var entry = op.loadPageForRead(tree.getFileId(), rightmostLeaf(op))) {
        assertEquals(0, new CellBTreeSingleValueBucketV3<String>(entry).size());
      }
      var locked = new SpliteratorBackward<>(tree, null, null, true, true, op, true);
      var optimistic = cursor(tree, op);
      compareRefills(locked, optimistic, Outcome.SUCCESS);
      assertTrue(optimistic.getContinuation() != null);
    });
  }

  @Test
  public void fullBatchHasOneTerminalRefillAndThenNoMoreReads() throws Exception {
    populate(BATCH, 0);
    operations.executeInsideAtomicOperation(op -> {
      var locked = new SpliteratorBackward<>(tree, null, null, true, true, op, true);
      var optimistic = cursor(tree, op);
      assertEquals(BATCH, compareBatch(locked, optimistic, Outcome.SUCCESS).size());
      assertEquals(0, compareBatch(locked, optimistic, Outcome.SUCCESS).size());
      var before = counts();
      assertEquals(List.of(), take(optimistic, 1));
      assertOutcomes(before, 0, Outcome.SUCCESS);
    });
  }

  @Test
  public void configurationPolicyAndDescendingHistogramFactoryStayLocked() throws Exception {
    var configuration = new BTree<String>("properties", ".sbt", ".nbt", storage, null, null, null,
        FormatPolicy.EAGER_PAGES, true);
    operations.executeInsideAtomicOperation(op -> {
      configuration.create(op, UTF8Serializer.INSTANCE, null, 1);
      configuration.put(op, key(0, 0), new RecordId(5, 0));
    });
    populate(1, 0);
    operations.executeInsideAtomicOperation(op -> {
      var before = counts();
      try (var scan = configuration.iterateEntriesMinor(null, true, false, op)) {
        assertRows(scan.spliterator(), 0, 1);
      }
      assertRefill(before, Outcome.LOCKED_SCAN_POLICY);
      before = counts();
      try (var scan = tree.iterateEntriesMajorLocked(key(0, 0), true, false, op)) {
        assertRows(scan.spliterator(), 0, 1);
      }
      assertRefill(before, Outcome.LOCKED_SCAN_POLICY);
    });
  }

  private void removeLargest(int rows, int keep) throws Exception {
    populate(rows, 500);
    operations.executeInsideAtomicOperation(op -> {
      for (int i = keep; i < rows; i++) {
        tree.remove(op, key(i, 500));
      }
    });
  }

  private long rightmostLeaf(AtomicOperation op) throws IOException {
    long index = 1;
    for (;;) {
      try (var entry = op.loadPageForRead(tree.getFileId(), index)) {
        var bucket = new CellBTreeSingleValueBucketV3<String>(entry);
        if (bucket.isLeaf()) {
          return index;
        }
        index = bucket.getRight(bucket.size() - 1);
      }
    }
  }

  private void commit(TxConsumer action) {
    try (var writer = Executors.newSingleThreadExecutor()) {
      writer.submit(() -> {
        operations.executeInsideAtomicOperation(action);
        return null;
      }).get();
    } catch (Exception e) {
      throw new AssertionError(e);
    }
  }

  private static List<RawPair<String, RID>> compareRefills(SpliteratorBackward<String> locked,
      SpliteratorBackward<String> optimistic, Outcome expectedOutcome) {
    var rows = new ArrayList<RawPair<String, RID>>();
    List<RawPair<String, RID>> batch;
    do {
      batch = compareBatch(locked, optimistic, expectedOutcome);
      rows.addAll(batch);
      // A short batch already drove both cursors to end of stream.
    } while (batch.size() == BATCH);
    return rows;
  }

  private static List<RawPair<String, RID>> compareBatch(SpliteratorBackward<String> locked,
      SpliteratorBackward<String> optimistic, Outcome expectedOutcome) {
    var expected = take(locked, BATCH);
    var before = counts();
    var actual = take(optimistic, BATCH);
    // After a short nonempty batch, take probes once more for EOF.
    assertOutcomes(before, actual.isEmpty() || actual.size() == BATCH ? 1 : 2, expectedOutcome,
        Outcome.SUCCESS);
    assertEquals(expected, actual);
    assertContinuation(locked, optimistic);
    return actual;
  }

  private static void assertContinuation(SpliteratorBackward<String> locked,
      SpliteratorBackward<String> optimistic) {
    var expected = locked.getContinuation();
    var actual = optimistic.getContinuation();
    if (expected == null) {
      assertNull(actual);
    } else {
      assertEquals(expected.pageIndex(), actual.pageIndex());
      assertEquals(expected.itemIndex(), actual.itemIndex());
      assertArrayEquals(expected.key(), actual.key());
    }
  }

  private static List<RawPair<String, RID>> take(SpliteratorBackward<String> cursor, int limit) {
    var rows = new ArrayList<RawPair<String, RID>>();
    while (rows.size() < limit && cursor.tryAdvance(rows::add)) {
      // Collect up to one refill.
    }
    return rows;
  }

  @Test
  public void invalidStampPreventsReadingTheKeyBeforeReplay() throws Exception {
    populate(1, 0);
    var field = BTree.class.getDeclaredField("keySerializer");
    field.setAccessible(true);
    var serializer = spy(UTF8Serializer.INSTANCE);
    field.set(tree, serializer);
    operations.executeInsideAtomicOperation(op -> {
      var observed = spy(op);
      var scope = spy(op.getOptimisticReadScope());
      doReturn(scope).when(observed).getOptimisticReadScope();
      var validations = new java.util.concurrent.atomic.AtomicInteger();
      var invalidatedAfter = new ArrayList<Integer>();
      doAnswer(call -> {
        call.callRealMethod();
        if (validations.incrementAndGet() == 2) {
          // The header and slot offset passed validation. Invalidate before key sizing.
          var frame = scope.getFrame(0);
          long stamp = frame.acquireExclusiveLock();
          frame.releaseExclusiveLock(stamp);
          invalidatedAfter.add(validations.get());
        }
        return null;
      }).when(scope).validateLastOrThrow();
      var interpretations = new ArrayList<String>();
      doAnswer(call -> {
        if (scope.isAttemptActive()) {
          interpretations.add("size");
        }
        return call.callRealMethod();
      }).when(serializer).getObjectSizeInByteBuffer(any(), anyInt(), any());
      doAnswer(call -> {
        if (scope.isAttemptActive()) {
          interpretations.add("decode");
        }
        return call.callRealMethod();
      }).when(serializer).deserializeFromByteBufferObject(any(), anyInt(), any());
      long[] before = counts();
      assertRows(cursor(tree, observed), 0, 1);
      assertRefill(before, Outcome.FALLBACK_VALIDATION);
      assertEquals("completed stamp injection after slot validation", List.of(2), invalidatedAfter);
      assertEquals(List.of(), interpretations);
    });
  }

  @Test
  public void memoryCacheReturnsRowsThroughTheLockedRoute() throws Exception {
    database.create("memory-refills", DatabaseType.MEMORY,
        new LocalUserCredential("admin", "admin", PredefinedLocalRole.ADMIN));
    try (var session = database.open("memory-refills", "admin", "admin")) {
      var memory = session.getStorage();
      var manager = memory.getAtomicOperationsManager();
      var memoryTree = new BTree<String>(NAME, ".sbt", ".nbt", policy, memory);
      manager.executeInsideAtomicOperation(op -> {
        memoryTree.create(op, UTF8Serializer.INSTANCE, null, 1);
        memoryTree.put(op, key(0, 0), new RecordId(5, 0));
      });
      manager.executeInsideAtomicOperation(op -> {
        long[] before = counts();
        assertRows(cursor(memoryTree, op), 0, 1);
        assertRefill(before, Outcome.LOCKED_UNSUPPORTED_CACHE);
      });
    }
  }

  @Test
  public void activeEnclosingAttemptAndExclusiveOwnerUseLockedRefills() throws Exception {
    populate(1, 0);
    operations.executeInsideAtomicOperation(op -> {
      var cursor = cursor(tree, op);
      long[] before = counts();
      var scope = op.getOptimisticReadScope();
      scope.beginAttempt(new ApplyPhaseEpoch());
      try {
        assertRows(cursor, 0, 1);
        assertRefill(before, Outcome.LOCKED_NESTED_ATTEMPT);
      } finally {
        scope.endAttempt();
      }
      operations.acquireExclusiveLockTillOperationComplete(op, tree);
      before = counts();
      assertRows(cursor(tree, op), 0, 1);
      assertRefill(before, Outcome.LOCKED_EXCLUSIVE_TREE_LOCK);
    });
  }

  @Test
  public void rawFileReuseRejectsOldLeafDespiteUnchangedPageAndTestsLifecycleQuery()
      throws Exception {
    populate(BATCH * 2, 0);
    operations.executeInsideAtomicOperation(op -> {
      var cursor = cursor(tree, op);
      var locked = new SpliteratorBackward<>(tree, null, null, true, true, op, true);
      assertRows(locked, BATCH, 2 * BATCH);
      long[] before = counts();
      assertRows(cursor, BATCH, 2 * BATCH);
      assertRefill(before, Outcome.SUCCESS);
      long id = tree.getFileId();
      long other = op.loadFile(BUCKET);
      assertFalse(op.hasFileLifecycleChange(id));
      op.deleteFile(id);
      assertTrue(op.hasFileLifecycleChange(id));
      assertEquals(id, op.addFile(DATA));
      assertTrue(op.hasFileLifecycleChange(id));
      assertFalse(op.hasFileLifecycleChange(other));
      assertEquals(0L, op.filledUpTo(id));
      assertFalse(op.hasChangesForPage(id, 1));
      var failure = assertThrows(AssertionError.class, () -> locked.tryAdvance(entry -> {
      }));
      before = counts();
      assertThrows(failure.getClass(), () -> cursor.tryAdvance(entry -> {
      }));
      assertRefill(before, Outcome.LOCKED_FILE_NOT_READY);
      op.rollbackInProgress();
    });
  }

  @Test
  public void differentHandleRecreationUsesThePrivateView() throws Exception {
    populate(1, 0);
    operations.executeInsideAtomicOperation(op -> {
      var replacement = newTree();
      tree.delete(op);
      replacement.create(op, UTF8Serializer.INSTANCE, null, 1);
      assertEquals(tree.getFileId(), replacement.getFileId());
      assertFalse(replacement.isExclusiveOwner());
      long[] before = counts();
      assertFalse(cursor(replacement, op).tryAdvance(entry -> {
      }));
      assertRefill(before, Outcome.LOCKED_FILE_NOT_READY);
    });
  }

  @Test
  public void changedLazyBindingRejectsEvenWhenAllFramesValidate() throws Exception {
    if (policy != FormatPolicy.LAZY_PAGES) {
      return;
    }
    populate(1, 0);
    var field = BTree.class.getDeclaredField("fileStates");
    field.setAccessible(true);
    var binding = (BTreeFileStates.Binding) field.get(tree);
    var real = binding.data();
    var token = org.mockito.Mockito.mock(BTreeFileStates.File.class,
        org.mockito.AdditionalAnswers.delegatesTo(real));
    field.set(tree, new BTreeFileStates.Binding(token, binding.nullBucket()));
    operations.executeInsideAtomicOperation(op -> {
      var observed = spy(op);
      var scope = spy(op.getOptimisticReadScope());
      doReturn(scope).when(observed).getOptimisticReadScope();
      var stages = new ArrayList<String>();
      doAnswer(call -> {
        var snapshot = real.snapshot();
        stages.add("binding");
        return snapshot;
      }).when(token).snapshot();
      doAnswer(call -> {
        var changed = call.callRealMethod();
        stages.add("page");
        return changed;
      }).when(observed).hasChangesForPage(eq(tree.getFileId()), anyLong());
      doAnswer(call -> {
        call.callRealMethod();
        stages.add("validate");
        return null;
      }).when(scope).validateOrThrow();
      long[] before = counts();
      assertRows(cursor(tree, observed), 0, 1);
      assertRefill(before, Outcome.SUCCESS);
      assertEquals(List.of("binding", "page", "validate", "binding"), stages);

      stages.clear();
      doAnswer(call -> {
        call.callRealMethod();
        field.set(tree, binding);
        stages.add("replaced after validation");
        return null;
      }).when(scope).validateOrThrow();
      before = counts();
      assertRows(cursor(tree, observed), 0, 1);
      assertRefill(before, Outcome.FALLBACK_VALIDATION);
      assertEquals(List.of("binding", "page", "replaced after validation"), stages);
      assertSame(binding, field.get(tree));
    });
  }

  @Test
  public void inactiveOperationKeepsItsLockedFailure() throws Exception {
    populate(1, 0);
    var inactive = operations.calculateInsideAtomicOperation(op -> op);
    var locked = new SpliteratorBackward<>(tree, null, null, true, true, inactive, true);
    var failure = assertThrows(RuntimeException.class, () -> locked.tryAdvance(entry -> {
    }));
    var cursor = cursor(tree, inactive);
    long[] before = counts();
    assertThrows(failure.getClass(), () -> cursor.tryAdvance(entry -> {
    }));
    assertRefill(before, Outcome.LOCKED_NO_ACTIVE_OPERATION);
  }

  @Test
  public void untouchedLazyTreeStaysOnTheLockedRouteWithoutADataPage() throws Exception {
    if (policy != FormatPolicy.LAZY_PAGES) {
      return;
    }
    operations.executeInsideAtomicOperation(op -> {
      long[] before = counts();
      assertFalse(cursor(tree, op).tryAdvance(entry -> {
      }));
      assertRefill(before, Outcome.LOCKED_FILE_NOT_READY);
    });
  }

  @Test
  public void privateFirstWriteIsVisibleThroughTheLockedRefill() throws Exception {
    if (policy != FormatPolicy.LAZY_PAGES) {
      return;
    }
    operations.executeInsideAtomicOperation(op -> {
      var reader = newTree();
      reader.load(NAME, 1, null, UTF8Serializer.INSTANCE, op);
      tree.put(op, key(0, 0), new RecordId(5, 0));
      assertFalse(reader.isExclusiveOwner());
      assertFalse(op.hasFileLifecycleChange(reader.getFileId()));
      long[] before = counts();
      assertRows(cursor(reader, op), 0, 1);
      assertRefill(before, Outcome.LOCKED_FILE_NOT_READY);
    });
  }

  @Test
  public void inDoubtBindingKeepsTheLockedFailure() throws Exception {
    if (policy != FormatPolicy.LAZY_PAGES) {
      return;
    }
    populate(1, 0);
    var field = BTree.class.getDeclaredField("fileStates");
    field.setAccessible(true);
    var binding = (BTreeFileStates.Binding) field.get(tree);
    var real = binding.data();
    var token = org.mockito.Mockito.mock(BTreeFileStates.File.class,
        org.mockito.AdditionalAnswers.delegatesTo(real));
    doReturn(BTreeFileStates.State.IN_DOUBT).when(token).state(real.snapshot());
    field.set(tree, new BTreeFileStates.Binding(token, binding.nullBucket()));
    operations.executeInsideAtomicOperation(op -> {
      long[] before = counts();
      var failure = assertThrows(CellBTreeSingleValueV3Exception.class,
          () -> cursor(tree, op).tryAdvance(entry -> {
          }));
      assertTrue(failure.getMessage().contains("B-tree file is in doubt"));
      assertRefill(before, Outcome.LOCKED_FILE_NOT_READY);
    });
  }

  @Test
  public void neverOpenedEagerTreeKeepsTheLockedFailureWithoutAttemptingARead() throws Exception {
    if (policy != FormatPolicy.EAGER_PAGES) {
      return;
    }
    var unopened = newTree();
    operations.executeInsideAtomicOperation(op -> {
      var locked = new SpliteratorBackward<>(unopened, null, null, true, true, op, true);
      var expected = assertThrows(RuntimeException.class, () -> locked.tryAdvance(entry -> {
      }));
      long[] before = counts();
      var failure = assertThrows(RuntimeException.class, () -> cursor(unopened, op).tryAdvance(
          entry -> {
          }));
      assertEquals(expected.getClass(), failure.getClass());
      assertEquals(expected.getMessage(), failure.getMessage());
      assertRefill(before, Outcome.LOCKED_FILE_NOT_READY);
    });
  }

  @Test
  public void closedAndDeletedEagerTreeMatchLockedAfterFallback() throws Exception {
    if (policy != FormatPolicy.EAGER_PAGES) {
      return;
    }
    populate(1, 0);
    tree.close();
    operations.executeInsideAtomicOperation(op -> {
      long[] before = counts();
      var reopenedPage = new ArrayList<RawPair<String, RID>>();
      assertTrue(cursor(tree, op).tryAdvance(reopenedPage::add));
      assertRefill(before, Outcome.FALLBACK_VALIDATION);
      var locked = new SpliteratorBackward<>(tree, null, null, true, true, op, true);
      var expected = new ArrayList<RawPair<String, RID>>();
      assertTrue(locked.tryAdvance(expected::add));
      assertEquals(expected, reopenedPage);
    });
    operations.executeInsideAtomicOperation(tree::delete);
    operations.executeInsideAtomicOperation(op -> {
      var locked = new SpliteratorBackward<>(tree, null, null, true, true, op, true);
      var expected = assertThrows(RuntimeException.class, () -> locked.tryAdvance(entry -> {
      }));
      long[] before = counts();
      var failure = assertThrows(RuntimeException.class, () -> cursor(tree, op).tryAdvance(
          entry -> {
          }));
      assertEquals(expected.getClass(), failure.getClass());
      assertEquals(expected.getMessage(), failure.getMessage());
      assertRefill(before, Outcome.FALLBACK_VALIDATION);
    });
  }

  @Test
  public void deletedLazyBindingRejectsBeforeReadingAnyPage() throws Exception {
    if (policy != FormatPolicy.LAZY_PAGES) {
      return;
    }
    populate(1, 0);
    operations.executeInsideAtomicOperation(tree::delete);
    operations.executeInsideAtomicOperation(op -> {
      long[] before = counts();
      assertThrows(CellBTreeSingleValueV3Exception.class, () -> cursor(tree, op).tryAdvance(
          entry -> {
          }));
      assertRefill(before, Outcome.LOCKED_FILE_NOT_READY);
    });
  }

  @Test
  public void compositePrefixCrossesABatchBoundaryWithTheFullPhysicalAnchor() throws Exception {
    var composite = new BTree<com.jetbrains.youtrackdb.internal.core.index.CompositeKey>(
        "composite", ".sbt", ".nbt", policy, storage);
    var serializer =
        new com.jetbrains.youtrackdb.internal.core.serialization.serializer.binary.impl.index.IndexMultiValuKeySerializer();
    var types = new com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal[] {
        com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal.STRING,
        com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal.LONG
    };
    operations.executeInsideAtomicOperation(op -> {
      composite.create(op, serializer, types, types.length);
      for (var prefix : List.of("a", "b", "c")) {
        for (int i = 0; i < BATCH * 2; i++) {
          composite.put(op, new com.jetbrains.youtrackdb.internal.core.index.CompositeKey(
              prefix, (long) i), new RecordId(5, i));
        }
      }
    });
    var prefix = new com.jetbrains.youtrackdb.internal.core.index.CompositeKey("b");
    var expected = operations.calculateInsideAtomicOperation(op -> {
      composite.acquireAtomicExclusiveLock(op);
      try (var scan = composite.iterateEntriesBetween(prefix, true, prefix, true, false, op)) {
        return scan.toList();
      }
    });
    operations.executeInsideAtomicOperation(op -> {
      var full = new com.jetbrains.youtrackdb.internal.core.index.CompositeKey("b", 0L);
      try (var warm = composite.iterateEntriesMajorLocked(full, true, true, op)) {
        assertEquals(BATCH * 4, warm.count());
      }
      long[] before = counts();
      try (var scan = composite.iterateEntriesBetween(prefix, true, prefix, true, false, op)) {
        var actual = scan.toList();
        assertEquals(expected, actual);
        assertEquals(BATCH * 2, actual.size());
        assertTrue(
            actual.stream().allMatch(entry -> entry.first().getKeys().getFirst().equals("b")));
        assertEquals(BATCH * 2, actual.stream().map(RawPair::second)
            .mapToLong(RID::getCollectionPosition).distinct().count());
      }
      assertOutcomes(before, 3, Outcome.SUCCESS);
    });
  }

  private void populate(int rows, int padding) throws Exception {
    operations.executeInsideAtomicOperation(op -> {
      for (int i = 0; i < rows; i++) {
        tree.put(op, key(i, padding), new RecordId(5, i));
      }
    });
    operations.executeInsideAtomicOperation(op -> {
      try (var scan = tree.iterateEntriesMajorLocked(key(0, padding), true, true, op)) {
        assertEquals(rows, scan.count());
      }
    });
  }

  private static String key(int i, int padding) {
    return String.format(java.util.Locale.ROOT, "%06d", i) + "x".repeat(padding);
  }

  private static SpliteratorBackward<String> cursor(BTree<String> tree, AtomicOperation op) {
    return new SpliteratorBackward<>(tree, null, null, true, true, op);
  }

  private static void assertRows(Spliterator<RawPair<String, RID>> cursor, int from, int to) {
    for (int i = to - 1; i >= from; i--) {
      int row = i;
      assertTrue("row " + row, cursor.tryAdvance(entry -> {
        assertEquals(key(row, 0), entry.first());
        assertEquals(new RecordId(5, row), entry.second());
      }));
    }
  }

  private static long[] counts() {
    var values = Outcome.values();
    var result = new long[values.length];
    for (var outcome : values) {
      result[outcome.ordinal()] = RefillOutcomeCounters.count(outcome);
    }
    return result;
  }

  private static long delta(long[] before, Outcome outcome) {
    return RefillOutcomeCounters.count(outcome) - before[outcome.ordinal()];
  }

  private static void assertRefill(long[] before, Outcome expected) {
    assertOutcomes(before, 1, expected);
  }

  private static void assertOutcomes(long[] before, int total, Outcome first, Outcome remaining) {
    for (var outcome : Outcome.values()) {
      long expected = (outcome == first && total > 0 ? 1 : 0)
          + (outcome == remaining ? Math.max(0, total - 1) : 0);
      assertEquals(outcome.name(), expected, delta(before, outcome));
    }
  }

  private static void assertOutcomes(long[] before, int total, Outcome expected) {
    assertOutcomes(before, total, expected, expected);
  }
}
