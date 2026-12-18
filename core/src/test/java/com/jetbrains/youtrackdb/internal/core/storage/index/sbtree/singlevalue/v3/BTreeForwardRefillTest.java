package com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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
import com.jetbrains.youtrackdb.internal.common.concur.resource.SharedResourceAbstract;
import com.jetbrains.youtrackdb.internal.common.serialization.types.UTF8Serializer;
import com.jetbrains.youtrackdb.internal.common.util.RawPair;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.index.IndexEngineTestSupport;
import com.jetbrains.youtrackdb.internal.core.index.engine.v1.BTreeMultiValueIndexEngine;
import com.jetbrains.youtrackdb.internal.core.index.engine.v1.BTreeSingleValueIndexEngine;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass;
import com.jetbrains.youtrackdb.internal.core.storage.cache.ApplyPhaseEpoch;
import com.jetbrains.youtrackdb.internal.core.storage.cache.RefillOutcomeCounters;
import com.jetbrains.youtrackdb.internal.core.storage.cache.RefillOutcomeCounters.Outcome;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsManager;
import com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3.BTree.FormatPolicy;
import java.util.ArrayList;
import java.util.List;
import java.util.Spliterator;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;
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
public class BTreeForwardRefillTest {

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

  public BTreeForwardRefillTest(FormatPolicy policy) {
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
  public void coldForwardContinuationReplaysWithoutLoadingDuringTheOptimisticAttempt()
      throws Exception {
    populate(240, 40);
    ColdRefillTestSupport.assertColdContinuation(storage, this::newTree, NAME, true, 240, BATCH,
        i -> key(i, 40));
  }

  @Test
  public void warmMultiLeafScanContinuesOnTheSavedLeafWithoutPins() throws Exception {
    populate(240, 40);
    operations.executeInsideAtomicOperation(op -> {
      long id = tree.getFileId();
      var observed = spy(op);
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
      }).when(observed).hasChangesForPage(eq(id), anyLong());
      var cursor = cursor(tree, observed);
      long[] before = counts();
      assertRows(cursor, 0, BATCH);
      assertRefill(before, Outcome.SUCCESS);
      assertTrue(pages.contains(1L));
      pages.clear();
      before = counts();
      assertRows(cursor, BATCH, BATCH * 2);
      assertRefill(before, Outcome.SUCCESS);
      assertEquals(1, pages.size());
      assertFalse(pages.contains(1L));
      before = counts();
      assertRows(cursor, BATCH * 2, 240);
      assertFalse(cursor.tryAdvance(entry -> {
      }));
      assertEquals(0, delta(before, Outcome.FALLBACK_VALIDATION));
      assertEquals(0, delta(before, Outcome.FALLBACK_PAGE_READ_LIMIT));
      assertTrue(pages.stream().distinct().count() > 1);
      assertEquals("optimistic pages read under a tree lock", List.of(), pagesReadUnderTreeLock);
      verify(observed, never()).loadPageForRead(eq(id), anyLong());
    });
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
      var invalidatedAtPageCount = new ArrayList<Integer>();
      doAnswer(call -> {
        call.callRealMethod();
        var frame = scope.getFrame(0);
        long stamp = frame.acquireExclusiveLock();
        frame.releaseExclusiveLock(stamp);
        invalidatedAtPageCount.add(scope.count());
        return null;
      }).when(scope).record(any(), anyLong(), any());
      var optimisticDecodes = new ArrayList<Integer>();
      doAnswer(call -> {
        if (scope.isAttemptActive()) {
          optimisticDecodes.add(call.getArgument(1));
        }
        return call.callRealMethod();
      }).when(serializer).deserializeFromByteBufferObject(any(), anyInt(), any());
      long[] before = counts();
      assertRows(cursor(tree, observed), 0, 1);
      assertRefill(before, Outcome.FALLBACK_VALIDATION);
      assertEquals("completed stamp injection at the first page", List.of(1),
          invalidatedAtPageCount);
      assertEquals(List.of(), optimisticDecodes);
    });
  }

  @Test
  public void pageStampChangeReplaysAndNextRefillReturnsToOptimisticMode() throws Exception {
    populate(BATCH * 3, 0);
    operations.executeInsideAtomicOperation(op -> {
      var observed = spy(op);
      var scope = spy(op.getOptimisticReadScope());
      doReturn(scope).when(observed).getOptimisticReadScope();
      var cursor = cursor(tree, observed);
      long[] before = counts();
      assertRows(cursor, 0, BATCH);
      assertRefill(before, Outcome.SUCCESS);
      var invalidatedAtPageCount = new ArrayList<Integer>();
      doAnswer(call -> {
        int pageCount = scope.count();
        var frame = scope.getFrame(0);
        long stamp = frame.acquireExclusiveLock();
        frame.releaseExclusiveLock(stamp);
        invalidatedAtPageCount.add(pageCount);
        return call.callRealMethod();
      }).doCallRealMethod().when(scope).validateOrThrow();
      before = counts();
      assertRows(cursor, BATCH, BATCH * 2);
      assertRefill(before, Outcome.FALLBACK_VALIDATION);
      assertEquals("completed stamp injection count", 1, invalidatedAtPageCount.size());
      assertTrue(invalidatedAtPageCount.getFirst() > 0);
      before = counts();
      assertRows(cursor, BATCH * 2, BATCH * 3);
      assertRefill(before, Outcome.SUCCESS);
      before = counts();
      assertFalse(cursor.tryAdvance(entry -> {
      }));
      assertRefill(before, Outcome.SUCCESS);
    });
  }

  @Test
  public void firstRefillReplaysAllRowsAfterAStagedLeafChanges() throws Exception {
    int rows = 40;
    int padding = 500;
    populate(rows, padding);
    operations.executeInsideAtomicOperation(op -> {
      var observed = spy(op);
      var scope = op.getOptimisticReadScope();
      record SiblingVisit(long page, int precedingPages) {
      }
      var injections = new ArrayList<SiblingVisit>();
      var visits = new ArrayList<Long>();
      doAnswer(call -> {
        long page = call.getArgument(1);
        int precedingPages = scope.count();
        if (injections.isEmpty() && precedingPages >= 2 && page != 1) {
          // The root and first leaf are already read. The next load is a sibling.
          var firstLeaf = scope.getFrame(precedingPages - 1);
          long stamp = firstLeaf.acquireExclusiveLock();
          firstLeaf.releaseExclusiveLock(stamp);
          injections.add(new SiblingVisit(page, precedingPages));
        }
        var changed = call.callRealMethod();
        visits.add(page);
        return changed;
      }).when(observed).hasChangesForPage(eq(tree.getFileId()), anyLong());
      var cursor = cursor(tree, observed);
      long[] before = counts();
      assertRows(cursor, 0, 1);
      assertEquals("completed staged leaf stamp injection count", 1, injections.size());
      assertTrue(visits.size() >= 3);
      assertEquals(new SiblingVisit(visits.get(2), 2), injections.getFirst());
      assertRefill(before, Outcome.FALLBACK_VALIDATION);
      assertRows(cursor, 1, rows);
      assertFalse(cursor.tryAdvance(entry -> {
      }));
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
  public void deletedAnchorResumesAtItsInsertionSlot() throws Exception {
    populate(BATCH * 2, 0);
    operations.executeInsideAtomicOperation(op -> {
      var cursor = cursor(tree, op);
      long[] before = counts();
      assertRows(cursor, 0, BATCH);
      assertRefill(before, Outcome.SUCCESS);
      try (var writer = java.util.concurrent.Executors.newSingleThreadExecutor()) {
        writer.submit(() -> operations.calculateInsideAtomicOperation(
            change -> tree.remove(change, key(BATCH - 1, 0)))).get();
      } catch (Exception e) {
        throw new AssertionError(e);
      }
      before = counts();
      assertRows(cursor, BATCH, BATCH * 2);
      assertRefill(before, Outcome.SUCCESS);
    });
  }

  @Test
  public void privateLeafChangeReplaysFromTheOriginalAnchor() throws Exception {
    populate(BATCH * 2, 0);
    operations.executeInsideAtomicOperation(op -> {
      var cursor = cursor(tree, op);
      long[] before = counts();
      assertRows(cursor, 0, BATCH);
      assertRefill(before, Outcome.SUCCESS);
      try (var write = op.loadPageForWrite(tree.getFileId(), 1, 1, true)) {
        var bucket = new CellBTreeSingleValueBucketV3<String>(write);
        bucket.removeLeafEntry(0, bucket.getRawKey(0, UTF8Serializer.INSTANCE, null));
      }
      assertFalse(tree.isExclusiveOwner());
      before = counts();
      assertRows(cursor, BATCH, BATCH * 2);
      assertRefill(before, Outcome.FALLBACK_LOCAL_CHANGES);
      op.rollbackInProgress();
    });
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
      var locked = new SpliteratorForward<>(tree, null, null, true, true, op, true);
      assertRows(locked, 0, BATCH);
      long[] before = counts();
      assertRows(cursor, 0, BATCH);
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
  public void seekTableMatchesFixtureRowsAndLockedContinuationsInEveryBatch() throws Exception {
    int rows = 4 * BATCH;
    populate(rows, 0);
    var fixture = IntStream.range(0, rows)
        .mapToObj(i -> new RawPair<String, RID>(key(i, 0), new RecordId(5, i)))
        .toList();
    var upper = key(3 * BATCH, 0);
    operations.executeInsideAtomicOperation(op -> {
      for (String lower : new String[] {null, key(3, 0), key(3, 0) + "x"}) {
        for (boolean includeLower : new boolean[] {true, false}) {
          for (boolean includeUpper : new boolean[] {true, false}) {
            assertSeek(fixture, lower, upper, includeLower, includeUpper, op, 2);
          }
        }
      }
      assertSeek(fixture, key(rows - 1, 0), null, false, true, op, 1);
    });
  }

  private void assertSeek(List<RawPair<String, RID>> fixture, String lower, String upper,
      boolean includeLower, boolean includeUpper, AtomicOperation op, int minimumRefills) {
    // Derive the ordered rows without asking either cursor where to start or stop.
    var fixtureRows = fixture.stream().filter(row -> {
      var key = row.first();
      return (lower == null || key.compareTo(lower) > 0 || includeLower && key.equals(lower))
          && (upper == null || key.compareTo(upper) < 0 || includeUpper && key.equals(upper));
    }).toList();
    var locked = new SpliteratorForward<>(tree, lower, upper, includeLower, includeUpper, op, true);
    var optimistic = new SpliteratorForward<>(tree, lower, upper, includeLower, includeUpper, op);
    var actual = new ArrayList<RawPair<String, RID>>();
    int batchSize;
    long lockedRefills = 0;
    long optimisticRefills = 0;
    do {
      long[] before = counts();
      var lockedBatch = takeBatch(locked);
      assertBatchOutcomes(before, lockedBatch.size(), Outcome.LOCKED_SCAN_POLICY);
      lockedRefills += delta(before, Outcome.LOCKED_SCAN_POLICY);
      before = counts();
      var optimisticBatch = takeBatch(optimistic);
      assertBatchOutcomes(before, optimisticBatch.size(), Outcome.SUCCESS);
      optimisticRefills += delta(before, Outcome.SUCCESS);
      assertEquals(lockedBatch, optimisticBatch);
      var expected = locked.getContinuation();
      var continuation = optimistic.getContinuation();
      if (expected == null) {
        assertNull(continuation);
      } else {
        assertEquals(expected.pageIndex(), continuation.pageIndex());
        assertEquals(expected.itemIndex(), continuation.itemIndex());
        assertArrayEquals(expected.key(), continuation.key());
      }
      actual.addAll(optimisticBatch);
      batchSize = optimisticBatch.size();
    } while (batchSize == BATCH);
    assertTrue(lockedRefills >= minimumRefills);
    assertTrue(optimisticRefills >= minimumRefills);
    assertEquals("lower=" + lower + " (inclusive=" + includeLower + "), upper=" + upper
        + " (inclusive=" + includeUpper + ")", fixtureRows, actual);
  }

  private static List<RawPair<String, RID>> takeBatch(SpliteratorForward<String> cursor) {
    var rows = new ArrayList<RawPair<String, RID>>();
    while (rows.size() < BATCH && cursor.tryAdvance(rows::add)) {
      // Collect up to one batch.
    }
    return rows;
  }

  @Test
  public void readLimitBeforeAnyEntryReplaysInsteadOfEndingTheStream() throws Exception {
    int rows = 420;
    int padding = 500;
    populate(rows, padding);
    operations.executeInsideAtomicOperation(op -> {
      for (int i = 0; i < rows - 2; i++) {
        tree.remove(op, key(i, padding));
      }
    });
    operations.executeInsideAtomicOperation(op -> {
      var cursor = cursor(tree, op);
      long[] before = counts();
      assertRows(cursor, rows - 2, rows);
      assertRefill(before, Outcome.FALLBACK_PAGE_READ_LIMIT);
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
    var locked = new SpliteratorForward<>(tree, null, null, true, true, inactive, true);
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
  public void directSingleValueClearWaitsBeforeCountingOrScanning() throws Exception {
    try (var session = database.open("refills", "admin", "admin")) {
      var type = session.createClass("ClearItem");
      type.createProperty("key", PropertyType.STRING);
      type.createIndex("clearSingle", SchemaClass.INDEX_TYPE.UNIQUE, "key");
      var indexes = session.getSharedContext().getIndexManager();
      int indexId = IndexEngineTestSupport.externalIdentifier(indexes.getIndex("clearSingle"));
      var engine = (BTreeSingleValueIndexEngine) storage.getIndexEngine(indexId);
      operations.executeInsideAtomicOperation(op -> engine.put(op, "Z", new RecordId(5, 0)));
      operations.executeInsideAtomicOperation(op -> {
        try (var keys = engine.rawKeyStreamForHistogram(op, new HistogramScan(() -> {
        }))) {
          assertEquals(List.of("Z"), keys.toList());
        }
      });

      var treeField = BTreeSingleValueIndexEngine.class.getDeclaredField("sbTree");
      treeField.setAccessible(true);
      var lockField = SharedResourceAbstract.class.getDeclaredField("rwLock");
      lockField.setAccessible(true);
      var lock = (ReentrantReadWriteLock) lockField.get(treeField.get(engine));

      var staged = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      var writer = new FutureTask<Void>(() -> {
        operations.executeInsideAtomicOperation(op -> {
          assertTrue(engine.put(op, "A", new RecordId(5, 1)));
          staged.countDown();
          try {
            assertTrue(release.await(10, TimeUnit.SECONDS));
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
          }
        });
        return null;
      });
      var clear = new FutureTask<RuntimeException>(() -> {
        try {
          storage.clearIndex(indexId);
          return null;
        } catch (RuntimeException failure) {
          return failure;
        }
      });
      var clearer = Thread.ofPlatform().daemon().unstarted(clear);
      Thread.ofPlatform().daemon().start(writer);
      try {
        assertTrue(staged.await(10, TimeUnit.SECONDS));
        clearer.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!lock.hasQueuedThread(clearer) && !clear.isDone()
            && System.nanoTime() < deadline) {
          Thread.onSpinWait();
        }
        assertTrue("Clear must wait for the staged writer", lock.hasQueuedThread(clearer));
      } finally {
        release.countDown();
        writer.get(10, TimeUnit.SECONDS);
        if (clearer.getState() != Thread.State.NEW) {
          assertNull("Clear failed", clear.get(10, TimeUnit.SECONDS));
        }
      }
      operations.executeInsideAtomicOperation(op -> {
        try (var keys = engine.rawKeyStreamForHistogram(op, new HistogramScan(() -> {
        }))) {
          assertEquals(List.of(), keys.toList());
        }
      });
    }
  }

  @Test
  public void engineHistogramSourcesAndMultiValueNullCountUseLockedRefills() throws Exception {
    try (var session = database.open("refills", "admin", "admin")) {
      var type = session.createClass("HistogramItem");
      type.createProperty("singleKey", PropertyType.STRING);
      type.createProperty("multiKey", PropertyType.STRING);
      type.createIndex("single", SchemaClass.INDEX_TYPE.UNIQUE, "singleKey");
      type.createIndex("multi", SchemaClass.INDEX_TYPE.NOTUNIQUE, "multiKey");
      session.begin();
      var item = session.newEntity("HistogramItem");
      item.setProperty("singleKey", "single value");
      item.setProperty("multiKey", "multi value");
      session.newEntity("HistogramItem");
      session.commit();

      var indexes = session.getSharedContext().getIndexManager();
      for (String name : List.of("single", "multi")) {
        int indexId = IndexEngineTestSupport.externalIdentifier(indexes.getIndex(name));
        var engine = storage.getIndexEngine(indexId);
        operations.executeInsideAtomicOperation(op -> {
          long[] before = counts();
          var scan = new HistogramScan(() -> {
          });
          try (var keys = switch (engine) {
            case BTreeSingleValueIndexEngine single -> single.rawKeyStreamForHistogram(op, scan);
            case BTreeMultiValueIndexEngine multi -> multi.rawKeyStreamForHistogram(op, scan);
            default -> throw new AssertionError(engine);
          }) {
            assertEquals(List.of(name + " value"), keys.toList());
          }
          // A short rebuild refill finds exhaustion while it still holds the tree lock.
          assertEquals(1L, delta(before, Outcome.LOCKED_SCAN_POLICY));
          assertEquals(0L, delta(before, Outcome.SUCCESS));

          if (engine instanceof BTreeMultiValueIndexEngine multi) {
            before = counts();
            multi.buildInitialHistogram(op);
            // The index is below the histogram minimum. Only the null tree is scanned.
            assertEquals(2L, delta(before, Outcome.LOCKED_SCAN_POLICY));
            assertEquals(0L, delta(before, Outcome.SUCCESS));
            assertEquals(1L, multi.getNullCount(op));
          }
        });
      }
    }
  }

  @Test
  public void guardedHistogramRefillUsesTheSharedLockEvenWithAWarmCache() throws Exception {
    populate(1, 0);
    operations.executeInsideAtomicOperation(op -> {
      long[] before = counts();
      try (var stream = tree.iterateEntriesMajorForHistogram(key(0, 0), true, op,
          () -> assertTrue(tree.isSharedOwner()))) {
        assertRows(stream.spliterator(), 0, 1);
      }
      assertRefill(before, Outcome.LOCKED_SCAN_POLICY);
    });
  }

  @Test
  public void neverOpenedEagerTreeKeepsTheLockedFailureWithoutAttemptingARead() throws Exception {
    if (policy != FormatPolicy.EAGER_PAGES) {
      return;
    }
    var unopened = newTree();
    operations.executeInsideAtomicOperation(op -> {
      var locked = new SpliteratorForward<>(unopened, null, null, true, true, op, true);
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
      var locked = new SpliteratorForward<>(tree, null, null, true, true, op, true);
      var expected = new ArrayList<RawPair<String, RID>>();
      assertTrue(locked.tryAdvance(expected::add));
      assertEquals(expected, reopenedPage);
    });
    operations.executeInsideAtomicOperation(tree::delete);
    operations.executeInsideAtomicOperation(op -> {
      var locked = new SpliteratorForward<>(tree, null, null, true, true, op, true);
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
      try (var scan = composite.iterateEntriesBetween(prefix, true, prefix, true, true, op)) {
        return scan.toList();
      }
    });
    operations.executeInsideAtomicOperation(op -> {
      var full = new com.jetbrains.youtrackdb.internal.core.index.CompositeKey("b", 0L);
      try (var warm = composite.iterateEntriesMajorLocked(full, true, true, op)) {
        assertEquals(BATCH * 4, warm.count());
      }
      long[] before = counts();
      try (var scan = composite.iterateEntriesBetween(prefix, true, prefix, true, true, op)) {
        var actual = scan.toList();
        assertEquals(expected, actual);
        assertEquals(BATCH * 2, actual.size());
        assertTrue(
            actual.stream().allMatch(entry -> entry.first().getKeys().getFirst().equals("b")));
        assertEquals(BATCH * 2, actual.stream().map(RawPair::second)
            .mapToLong(RID::getCollectionPosition).distinct().count());
      }
      assertEquals(3L, delta(before, Outcome.SUCCESS));
      assertEquals(0L, delta(before, Outcome.FALLBACK_VALIDATION));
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

  private static SpliteratorForward<String> cursor(BTree<String> tree, AtomicOperation op) {
    return new SpliteratorForward<>(tree, null, null, true, true, op);
  }

  private static void assertRows(Spliterator<RawPair<String, RID>> cursor, int from, int to) {
    for (int i = from; i < to; i++) {
      int row = i;
      assertTrue("row " + row, cursor.tryAdvance(entry -> assertEquals(new RecordId(5, row),
          entry.second())));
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

  private static void assertBatchOutcomes(long[] before, int batchSize, Outcome expected) {
    // A short nonempty batch needs a second refill to discover the end of the stream.
    assertOutcomes(before, batchSize == 0 || batchSize == BATCH ? 1 : 2, expected);
  }

  private static void assertRefill(long[] before, Outcome expected) {
    assertOutcomes(before, 1, expected);
  }

  private static void assertOutcomes(long[] before, int total, Outcome expected) {
    for (var outcome : Outcome.values()) {
      assertEquals(outcome.name(), expected == outcome ? total : 0L, delta(before, outcome));
    }
  }
}
