package com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.common.function.TxConsumer;
import com.jetbrains.youtrackdb.internal.common.io.FileUtils;
import com.jetbrains.youtrackdb.internal.common.serialization.types.UTF8Serializer;
import com.jetbrains.youtrackdb.internal.common.util.RawPair;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.index.CompositeKey;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal;
import com.jetbrains.youtrackdb.internal.core.serialization.serializer.binary.impl.index.IndexMultiValuKeySerializer;
import com.jetbrains.youtrackdb.internal.core.storage.cache.RefillOutcomeCounters;
import com.jetbrains.youtrackdb.internal.core.storage.cache.RefillOutcomeCounters.Outcome;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperationsManager;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Spliterator;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Tests for BTree public read methods: get (optimistic path), firstKey, lastKey,
 * iterateEntriesMinor, iterateEntriesMajor, iterateEntriesBetween, keyStream,
 * allEntries, and assertFreePages.
 *
 * <p>Uses DISK storage so the optimistic read paths through LockFreeReadCache
 * can be exercised. Data is written in one atomic operation and read in separate
 * atomic operations.
 */
public class BTreeReadMethodsTest {

  private static final int ENTRY_COUNT = 10;

  private AtomicOperationsManager atomicOperationsManager;
  private BTree<String> tree;
  private YouTrackDBImpl youTrackDB;
  private String dbName;
  private String buildDirectory;
  private Thread writerThread;

  @Before
  public void before() throws Exception {
    buildDirectory =
        System.getProperty("buildDirectory", ".")
            + File.separator
            + BTreeReadMethodsTest.class.getSimpleName();

    dbName = "btreeReadMethodsTest";
    var dbDirectory = new File(buildDirectory, dbName);
    FileUtils.deleteRecursively(dbDirectory);

    youTrackDB = (YouTrackDBImpl) YourTracks.instance(buildDirectory);
    youTrackDB.create(dbName, DatabaseType.DISK, "admin", "admin", "admin");

    AbstractStorage storage;
    try (var session = youTrackDB.open(dbName, "admin", "admin")) {
      storage = session.getStorage();
    }
    tree = new BTree<>("readMethodsTree", ".sbt", ".nbt", storage);
    atomicOperationsManager = storage.getAtomicOperationsManager();
    atomicOperationsManager.executeInsideAtomicOperation(
        atomicOperation -> tree.create(atomicOperation, UTF8Serializer.INSTANCE, null, 1));
  }

  @After
  public void after() {
    boolean interrupted = Thread.interrupted();
    try {
      // The reader's atomic operation has unwound, so the writer can finish before drop.
      while (writerThread != null && writerThread.isAlive()) {
        try {
          writerThread.join();
        } catch (InterruptedException e) {
          interrupted = true;
        }
      }
      youTrackDB.drop(dbName);
      youTrackDB.close();
      FileUtils.deleteRecursively(new File(buildDirectory));
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /**
   * Populates the tree with ENTRY_COUNT entries (keys "key00".."key09",
   * values RID(i%32000, i)) in a separate atomic operation.
   */
  private void populateTree() throws Exception {
    atomicOperationsManager.executeInsideAtomicOperation(atomicOperation -> {
      for (int i = 0; i < ENTRY_COUNT; i++) {
        var key = String.format("key%02d", i);
        tree.put(atomicOperation, key, new RecordId(i % 32000, i));
      }
    });
  }

  /**
   * Warms the read cache by reading all entries through the pinned path,
   * so the next read in a new atomic operation can exercise the optimistic path.
   */
  private void warmReadCache() throws Exception {
    atomicOperationsManager.executeInsideAtomicOperation(atomicOperation -> {
      for (int i = 0; i < ENTRY_COUNT; i++) {
        tree.get(String.format("key%02d", i), atomicOperation);
      }
    });
  }

  // ---- get (optimistic path) ----

  @Test
  public void testGetExistingKeyOptimistic() throws Exception {
    // After warming cache, get() should find the key via the optimistic path.
    populateTree();
    warmReadCache();

    atomicOperationsManager.executeInsideAtomicOperation(atomicOperation -> {
      var result = tree.get("key05", atomicOperation);
      assertThat(result).isNotNull();
      assertThat(result.getCollectionId()).isEqualTo(5);
      assertThat(result.getCollectionPosition()).isEqualTo(5);
    });
  }

  @Test
  public void testGetNonExistingKeyOptimistic() throws Exception {
    // After warming cache, get() should return null for a missing key.
    populateTree();
    warmReadCache();

    atomicOperationsManager.executeInsideAtomicOperation(atomicOperation -> {
      var result = tree.get("nonexistent", atomicOperation);
      assertThat(result).isNull();
    });
  }

  @Test
  public void testGetNullKeyOptimistic() throws Exception {
    // Test the null-key optimistic path. Insert a null-key value, warm cache, read.
    atomicOperationsManager.executeInsideAtomicOperation(atomicOperation -> {
      tree.put(atomicOperation, null, new RecordId(1, 42));
    });

    // Warm cache for null key page
    atomicOperationsManager.executeInsideAtomicOperation(atomicOperation -> {
      tree.get(null, atomicOperation);
    });

    // Second read should use optimistic path
    atomicOperationsManager.executeInsideAtomicOperation(atomicOperation -> {
      var result = tree.get(null, atomicOperation);
      assertThat(result).isNotNull();
      assertThat(result.getCollectionPosition()).isEqualTo(42);
    });
  }

  @Test
  public void testGetNullKeyWhenEmpty() throws Exception {
    // get(null) should return null when no null key exists.
    atomicOperationsManager.executeInsideAtomicOperation(atomicOperation -> {
      var result = tree.get(null, atomicOperation);
      assertThat(result).isNull();
    });
  }

  // ---- firstKey / lastKey ----

  @Test
  public void testFirstKeyOnEmptyTree() throws Exception {
    atomicOperationsManager.executeInsideAtomicOperation(atomicOperation -> {
      assertThat(tree.firstKey(atomicOperation)).isNull();
    });
  }

  @Test
  public void testFirstKeyReturnsSmallestKey() throws Exception {
    populateTree();

    atomicOperationsManager.executeInsideAtomicOperation(atomicOperation -> {
      var result = tree.firstKey(atomicOperation);
      assertThat(result).isEqualTo("key00");
    });
  }

  @Test
  public void testLastKeyOnEmptyTree() throws Exception {
    atomicOperationsManager.executeInsideAtomicOperation(atomicOperation -> {
      assertThat(tree.lastKey(atomicOperation)).isNull();
    });
  }

  @Test
  public void testLastKeyReturnsLargestKey() throws Exception {
    populateTree();

    atomicOperationsManager.executeInsideAtomicOperation(atomicOperation -> {
      var result = tree.lastKey(atomicOperation);
      assertThat(result).isEqualTo("key09");
    });
  }

  // ---- iterateEntriesMinor ----

  @Test
  public void testIterateEntriesMinorAscending() throws Exception {
    // Entries with key < "key05", ascending order.
    populateTree();

    atomicOperationsManager.executeInsideAtomicOperation(atomicOperation -> {
      var entries = tree.iterateEntriesMinor("key05", false, true, atomicOperation)
          .collect(Collectors.toList());
      // keys: key00, key01, key02, key03, key04
      assertThat(entries).hasSize(5);
      assertThat(entries.get(0).first()).isEqualTo("key00");
      assertThat(entries.get(4).first()).isEqualTo("key04");
    });
  }

  @Test
  public void testIterateEntriesMinorDescending() throws Exception {
    // Entries with key <= "key05", descending order.
    populateTree();

    atomicOperationsManager.executeInsideAtomicOperation(atomicOperation -> {
      var entries = tree.iterateEntriesMinor("key05", true, false, atomicOperation)
          .collect(Collectors.toList());
      // keys: key05, key04, key03, key02, key01, key00
      assertThat(entries).hasSize(6);
      assertThat(entries.get(0).first()).isEqualTo("key05");
      assertThat(entries.get(5).first()).isEqualTo("key00");
    });
  }

  // ---- iterateEntriesMajor ----

  @Test
  public void testIterateEntriesMajorAscending() throws Exception {
    // Entries with key > "key05", ascending order.
    populateTree();

    atomicOperationsManager.executeInsideAtomicOperation(atomicOperation -> {
      var entries = tree.iterateEntriesMajor("key05", false, true, atomicOperation)
          .collect(Collectors.toList());
      // keys: key06, key07, key08, key09
      assertThat(entries).hasSize(4);
      assertThat(entries.get(0).first()).isEqualTo("key06");
      assertThat(entries.get(3).first()).isEqualTo("key09");
    });
  }

  @Test
  public void testIterateEntriesMajorDescending() throws Exception {
    // Entries with key >= "key05", descending order.
    populateTree();

    atomicOperationsManager.executeInsideAtomicOperation(atomicOperation -> {
      var entries = tree.iterateEntriesMajor("key05", true, false, atomicOperation)
          .collect(Collectors.toList());
      // keys: key09, key08, key07, key06, key05
      assertThat(entries).hasSize(5);
      assertThat(entries.get(0).first()).isEqualTo("key09");
      assertThat(entries.get(4).first()).isEqualTo("key05");
    });
  }

  // ---- iterateEntriesBetween ----

  @Test
  public void testIterateEntriesBetweenAscending() throws Exception {
    populateTree();

    atomicOperationsManager.executeInsideAtomicOperation(atomicOperation -> {
      var entries = tree.iterateEntriesBetween(
          "key02", true, "key07", true, true, atomicOperation)
          .collect(Collectors.toList());
      assertThat(entries).hasSize(6);
      assertThat(entries.get(0).first()).isEqualTo("key02");
      assertThat(entries.get(5).first()).isEqualTo("key07");
    });
  }

  @Test
  public void testIterateEntriesBetweenDescending() throws Exception {
    populateTree();

    atomicOperationsManager.executeInsideAtomicOperation(atomicOperation -> {
      var entries = tree.iterateEntriesBetween(
          "key02", true, "key07", true, false, atomicOperation)
          .collect(Collectors.toList());
      assertThat(entries).hasSize(6);
      assertThat(entries.get(0).first()).isEqualTo("key07");
      assertThat(entries.get(5).first()).isEqualTo("key02");
    });
  }

  // ---- keyStream / allEntries ----

  @Test
  public void testKeyStream() throws Exception {
    populateTree();

    atomicOperationsManager.executeInsideAtomicOperation(atomicOperation -> {
      var keys = tree.keyStream(atomicOperation).collect(Collectors.toList());
      assertThat(keys).hasSize(ENTRY_COUNT);
      assertThat(keys.get(0)).isEqualTo("key00");
      assertThat(keys.get(ENTRY_COUNT - 1)).isEqualTo("key09");
    });
  }

  @Test
  public void testAllEntries() throws Exception {
    populateTree();

    atomicOperationsManager.executeInsideAtomicOperation(atomicOperation -> {
      var entries = tree.allEntries(atomicOperation).collect(Collectors.toList());
      assertThat(entries).hasSize(ENTRY_COUNT);
      assertThat(entries.get(0).first()).isEqualTo("key00");
      assertThat(entries.get(0).second().getCollectionPosition()).isEqualTo(0);
    });
  }

  @Test
  public void forwardRemovalBeforeSlotDoesNotSkipNextKey() throws Exception {
    assertContinuesAfterOwnWrite(true, false);
  }

  @Test
  public void backwardRemovalBeforeSlotDoesNotRepeatAnchor() throws Exception {
    assertContinuesAfterOwnWrite(false, false);
  }

  @Test
  public void forwardInsertBeforeSlotDoesNotRepeatAnchor() throws Exception {
    assertContinuesAfterOwnWrite(true, true);
  }

  @Test
  public void backwardInsertBeforeSlotDoesNotSkipNextKey() throws Exception {
    assertContinuesAfterOwnWrite(false, true);
  }

  private void assertContinuesAfterOwnWrite(boolean forward, boolean insert) throws Exception {
    int batch = GlobalConfiguration.INDEX_CURSOR_PREFETCH_SIZE.getValueAsInteger();
    var keys = cursorKeys(batch + 2, forward);
    atomicOperationsManager.executeInsideAtomicOperation(op -> {
      for (String key : keys) {
        tree.put(op, key, new RecordId(1, 1));
      }
    });
    // Edit the lowest slots in physical order. Both directions index the page in that order.
    var actual = atomicOperationsManager.calculateInsideAtomicOperation(op -> {
      var cursor = tree.iterateEntriesBetween(null, false, null, false, forward, op).spliterator();
      assertThat(takeKeys(cursor, batch)).containsExactlyElementsOf(keys.subList(0, batch));

      if (insert) {
        tree.put(op, cursorKey(0), new RecordId(1, 2));
      } else {
        assertThat(tree.remove(op, cursorKey(1))).isNotNull();
      }

      return takeKeys(cursor, batch + 1);
    });

    var expected = new ArrayList<>(keys.subList(batch, keys.size()));
    if (!forward) {
      if (insert) {
        expected.add(cursorKey(0));
      } else {
        expected.removeLast();
      }
    }
    assertThat(actual)
        .as("continuation after own %s (%s)", insert ? "insert" : "removal",
            forward ? "forward" : "backward")
        .containsExactlyElementsOf(expected);
  }

  private static String cursorKey(int i) {
    return String.format(Locale.ROOT, "%06d", i);
  }

  private static List<String> cursorKeys(int size, boolean forward) {
    return IntStream.range(0, size)
        .mapToObj(i -> cursorKey(2 * (forward ? i : size - 1 - i) + 1))
        .toList();
  }

  private static <K> List<K> takeKeys(Spliterator<? extends RawPair<K, ?>> cursor, int limit) {
    var keys = new ArrayList<K>();
    while (keys.size() < limit && cursor.tryAdvance(pair -> keys.add(pair.first()))) {
      // Consume no more than the requested number of entries.
    }
    return keys;
  }

  @Test
  public void continuationReflectsCommittedEditsOnBothSidesOfTheAnchor() throws Exception {
    int batch = GlobalConfiguration.INDEX_CURSOR_PREFETCH_SIZE.getValueAsInteger();
    putCursorKeys(cursorKeys(batch + 2, true));
    for (boolean forward : new boolean[] {true, false}) {
      var keys = cursorKeys(batch + 2, forward);
      int anchor = Integer.parseInt(keys.get(batch - 1));
      String before = cursorKey(anchor + (forward ? -1 : 1));
      String after = cursorKey(anchor + (forward ? 1 : -1));
      String afterSavedSlot = cursorKey(anchor + (forward ? 3 : -3));
      for (String edited : List.of(before, after, afterSavedSlot, cursorKey(anchor))) {
        boolean removeAnchor = edited.equals(cursorKey(anchor));
        atomicOperationsManager.executeInsideAtomicOperation(op -> {
          var cursor = tree.iterateEntriesBetween(null, false, null, false, forward, op)
              .spliterator();
          assertThat(takeKeys(cursor, batch)).containsExactlyElementsOf(keys.subList(0, batch));
          commitOnAnotherThread(writer -> {
            if (removeAnchor) {
              assertThat(tree.remove(writer, edited)).isNotNull();
            } else {
              tree.put(writer, edited, new RecordId(1, 1));
            }
          });
          var expected = new ArrayList<>(keys.subList(batch, keys.size()));
          if (edited.equals(after)) {
            expected.addFirst(after);
          } else if (edited.equals(afterSavedSlot)) {
            expected.add(1, afterSavedSlot);
          }
          assertThat(takeKeys(cursor, batch + 1)).as("edit %s, forward %s", edited, forward)
              .containsExactlyElementsOf(expected);
        });
        atomicOperationsManager.executeInsideAtomicOperation(op -> {
          if (removeAnchor) {
            tree.put(op, edited, new RecordId(1, 1));
          } else {
            tree.remove(op, edited);
          }
        });
      }
    }
  }

  @Test
  public void bothCursorsReseekAfterTheirRememberedRootLeafSplits() throws Exception {
    int batch = GlobalConfiguration.INDEX_CURSOR_PREFETCH_SIZE.getValueAsInteger();
    var keys = cursorKeys(batch + 1, true);
    putCursorKeys(keys);
    atomicOperationsManager.executeInsideAtomicOperation(op -> {
      var forward = new SpliteratorForward<>(tree, null, null, false, false, op);
      var backward = new SpliteratorBackward<>(tree, null, null, false, false, op);
      assertThat(takeKeys(forward, batch)).containsExactlyElementsOf(keys.subList(0, batch));
      assertThat(takeKeys(backward, batch)).hasSize(batch);
      assertThat(forward.getPageIndex()).isEqualTo(1);
      assertThat(backward.getPageIndex()).isEqualTo(1);
      commitOnAnotherThread(writer -> {
        for (int i = 0; i < 1024; i++) {
          tree.put(writer, "z" + cursorKey(i), new RecordId(1, 1));
        }
      });
      try (var root = op.loadPageForRead(tree.getFileId(), 1)) {
        assertThat(new CellBTreeSingleValueBucketV3<String>(root).isLeaf()).isFalse();
      }
      assertThat(takeKeys(forward, 2)).containsExactly(keys.getLast(), "z" + cursorKey(0));
      assertThat(takeKeys(backward, 2)).containsExactly(keys.getFirst());
    });
  }

  @Test
  public void unchangedRefillsVisitOnlyTheAnchorLeafAndAnyRequiredSibling() throws Exception {
    int batch = GlobalConfiguration.INDEX_CURSOR_PREFETCH_SIZE.getValueAsInteger();
    var ascending = cursorKeys(1024, true);
    putCursorKeys(ascending);
    atomicOperationsManager.executeInsideAtomicOperation(op -> {
      var pages = new ArrayList<Long>();
      var reader = mock(AtomicOperation.class, delegatesTo(op));
      doAnswer(call -> {
        long page = call.getArgument(1);
        pages.add(page);
        return op.loadPageForRead(tree.getFileId(), page);
      }).when(reader).loadPageForRead(eq(tree.getFileId()), anyLong());
      for (boolean forward : new boolean[] {true, false}) {
        long page = 1;
        while (true) {
          try (var entry = op.loadPageForRead(tree.getFileId(), page)) {
            var bucket = new CellBTreeSingleValueBucketV3<String>(entry);
            if (bucket.isLeaf()) {
              assertThat(page).isNotEqualTo(1);
              assertThat(bucket.size()).isGreaterThanOrEqualTo(2 * batch);
              var sibling = forward ? bucket.getRightSibling() : bucket.getLeftSibling();
              assertThat(sibling).isPositive();
              for (int batchesOnLeaf : new int[] {1, 2}) {
                int start = bucket.size() - batchesOnLeaf * batch;
                var keys = forward ? ascending : ascending.reversed();
                String first = keys.get(start);
                var cursor = (forward ? tree.iterateEntriesMajorLocked(first, true, true, reader)
                    : tree.iterateEntriesBetween(null, true, first, true, false, reader))
                    .spliterator();
                assertThat(takeKeys(cursor, batch))
                    .containsExactlyElementsOf(keys.subList(start, start + batch));
                pages.clear();
                long before = RefillOutcomeCounters.count(Outcome.LOCKED_SCAN_POLICY);
                assertThat(takeKeys(cursor, batch))
                    .containsExactlyElementsOf(keys.subList(start + batch, start + 2 * batch));
                assertThat(RefillOutcomeCounters.count(Outcome.LOCKED_SCAN_POLICY) - before)
                    .isEqualTo(forward ? 1L : 0L);
                assertThat(pages).containsExactlyElementsOf(
                    batchesOnLeaf == 1 ? List.of(page, sibling) : List.of(page));
              }
              break;
            }
            page = forward ? bucket.getLeft(0) : bucket.getRight(bucket.size() - 1);
          }
        }
      }
    });
  }

  @Test
  public void fullBatchEndsCleanlyInBothDirections() throws Exception {
    int batch = GlobalConfiguration.INDEX_CURSOR_PREFETCH_SIZE.getValueAsInteger();
    putCursorKeys(cursorKeys(batch, true));
    atomicOperationsManager.executeInsideAtomicOperation(op -> {
      for (boolean forward : new boolean[] {true, false}) {
        var cursor =
            tree.iterateEntriesBetween(null, false, null, false, forward, op).spliterator();
        assertThat(takeKeys(cursor, batch)).containsExactlyElementsOf(cursorKeys(batch, forward));
        assertThat(takeKeys(cursor, 1)).isEmpty();
        assertThat(takeKeys(cursor, 1)).isEmpty();
      }
    });
  }

  @Test
  public void compositePrefixContinuationReseeksTheFullRidAndVersionKey() throws Exception {
    int batch = GlobalConfiguration.INDEX_CURSOR_PREFETCH_SIZE.getValueAsInteger();
    try (var session = youTrackDB.open(dbName, "admin", "admin")) {
      var composite = new BTree<CompositeKey>("prefixTree", ".sbt", ".nbt", session.getStorage());
      var keys = IntStream.range(0, batch + 2)
          .mapToObj(i -> new CompositeKey("prefix", new RecordId(1, i / 3), (long) (i % 3)))
          .toList();
      atomicOperationsManager.executeInsideAtomicOperation(op -> {
        composite.create(op, new IndexMultiValuKeySerializer(), new PropertyTypeInternal[] {
            PropertyTypeInternal.STRING, PropertyTypeInternal.LINK, PropertyTypeInternal.LONG}, 3);
        for (var key : keys) {
          composite.put(op, key, new RecordId(1, 1));
        }
        composite.put(op, new CompositeKey("next", new RecordId(1, 0), 0L), new RecordId(1, 1));
        var prefix = new CompositeKey("prefix");
        for (boolean forward : new boolean[] {true, false}) {
          var ordered = forward ? keys : keys.reversed();
          var cursor = composite.iterateEntriesBetween(prefix, true, prefix, true, forward, op)
              .spliterator();
          assertThat(takeKeys(cursor, batch)).containsExactlyElementsOf(ordered.subList(0, batch));
          var anchor = ordered.get(batch - 1);
          assertThat(composite.remove(op, anchor)).isNotNull();
          assertThat(takeKeys(cursor, batch)).containsExactlyElementsOf(
              ordered.subList(batch, ordered.size()));
          composite.put(op, anchor, new RecordId(1, 1));
        }
      });
    }
  }

  @Test
  public void forwardContinuationIgnoresMutationOfDeliveredCompositeKey() throws Exception {
    assertContinuationIgnoresDeliveredKeyMutation(true, false);
  }

  @Test
  public void backwardContinuationIgnoresMutationOfDeliveredCompositeKey() throws Exception {
    assertContinuationIgnoresDeliveredKeyMutation(false, false);
  }

  @Test
  public void forwardContinuationIgnoresMutationOfDeliveredDateComponent() throws Exception {
    assertContinuationIgnoresDeliveredKeyMutation(true, true);
  }

  private void assertContinuationIgnoresDeliveredKeyMutation(boolean forward,
      boolean mutateDate) throws Exception {
    int batch = GlobalConfiguration.INDEX_CURSOR_PREFETCH_SIZE.getValueAsInteger();
    try (var session = youTrackDB.open(dbName, "admin", "admin")) {
      var composite = new BTree<CompositeKey>("mutableKeyTree", ".sbt", ".nbt",
          session.getStorage());
      var keys = IntStream.range(0, batch + 2)
          .mapToObj(i -> new CompositeKey(new Date(i), new RecordId(1, 0), 0L))
          .toList();
      atomicOperationsManager.executeInsideAtomicOperation(op -> {
        composite.create(op, new IndexMultiValuKeySerializer(), new PropertyTypeInternal[] {
            PropertyTypeInternal.DATETIME, PropertyTypeInternal.LINK, PropertyTypeInternal.LONG},
            3);
        for (var key : keys) {
          composite.put(op, key, new RecordId(1, 1));
        }
        var ordered = forward ? keys : keys.reversed();
        var cursor =
            composite.iterateEntriesBetween(null, false, null, false, forward, op).spliterator();
        var delivered = takeKeys(cursor, batch);
        assertThat(delivered).containsExactlyElementsOf(ordered.subList(0, batch));
        long outsideRange = forward ? keys.size() : -1;
        var anchor = delivered.getLast();
        if (mutateDate) {
          ((Date) anchor.getKeys().getFirst()).setTime(outsideRange);
        } else {
          anchor.reset();
          anchor.addKey(new Date(outsideRange));
          anchor.addKey(new RecordId(1, 0));
          anchor.addKey(0L);
        }
        assertThat(takeKeys(cursor, batch + 1)).as("remaining keys after delivered key mutation")
            .containsExactlyElementsOf(ordered.subList(batch, ordered.size()));
      });
    }
  }

  @Test
  public void forwardFirstRefillRetryIncludesEntryCopiedBeforeSiblingLoadFailure()
      throws Exception {
    assertFirstRefillRetriesFromInitialBound(true);
  }

  @Test
  public void backwardFirstRefillRetryIncludesEntryCopiedBeforeSiblingLoadFailure()
      throws Exception {
    assertFirstRefillRetriesFromInitialBound(false);
  }

  private void assertFirstRefillRetriesFromInitialBound(boolean forward) throws Exception {
    var ascending = cursorKeys(1024, true);
    putCursorKeys(ascending);
    atomicOperationsManager.executeInsideAtomicOperation(op -> {
      var keys = forward ? ascending : ascending.reversed();
      long page = 1;
      while (true) {
        try (var entry = op.loadPageForRead(tree.getFileId(), page)) {
          var bucket = new CellBTreeSingleValueBucketV3<String>(entry);
          if (bucket.isLeaf()) {
            int start = bucket.size() - 1;
            long sibling = forward ? bucket.getRightSibling() : bucket.getLeftSibling();
            assertThat(sibling).isPositive();
            var reader = mock(AtomicOperation.class, delegatesTo(op));
            var failure = new IOException("first sibling load");
            doAnswer(call -> {
              throw failure;
            }).doAnswer(call -> op.loadPageForRead(tree.getFileId(), sibling))
                .when(reader).loadPageForRead(eq(tree.getFileId()), eq(sibling));
            String first = keys.get(start);
            var cursor = (forward ? tree.iterateEntriesMajorLocked(first, true, true, reader)
                : tree.iterateEntriesBetween(null, true, first, true, false, reader)).spliterator();
            long before = RefillOutcomeCounters.count(Outcome.LOCKED_SCAN_POLICY);
            var delivered = new ArrayList<String>();
            assertThatThrownBy(() -> cursor.tryAdvance(pair -> delivered.add(pair.first())))
                .hasCause(failure);
            assertThat(RefillOutcomeCounters.count(Outcome.LOCKED_SCAN_POLICY) - before)
                .isEqualTo(forward ? 1L : 0L);
            assertThat(delivered).isEmpty();
            assertThat(takeKeys(cursor, keys.size() + 1)).as("keys after failed first refill")
                .containsExactlyElementsOf(keys.subList(start, keys.size()));
            return;
          }
          page = forward ? bucket.getLeft(0) : bucket.getRight(bucket.size() - 1);
        }
      }
    });
  }

  private void putCursorKeys(List<String> keys) throws Exception {
    atomicOperationsManager.executeInsideAtomicOperation(op -> {
      for (String key : keys) {
        tree.put(op, key, new RecordId(1, 1));
      }
    });
  }

  private void commitOnAnotherThread(TxConsumer edit) throws Exception {
    var committed = new FutureTask<>(() -> {
      atomicOperationsManager.executeInsideAtomicOperation(edit);
      return null;
    });
    writerThread = Thread.ofVirtual().start(committed);
    try {
      committed.get(30, TimeUnit.SECONDS);
      writerThread.join();
      writerThread = null;
    } catch (InterruptedException e) {
      committed.cancel(true);
      Thread.currentThread().interrupt();
      throw e;
    } catch (TimeoutException e) {
      committed.cancel(true);
      throw e;
    }
  }

  // ---- assertFreePages ----

  @Test
  public void testAssertFreePagesOnPopulatedTree() throws Exception {
    // assertFreePages should not throw on a valid tree with no orphaned pages.
    populateTree();

    atomicOperationsManager.executeInsideAtomicOperation(atomicOperation -> {
      tree.assertFreePages(atomicOperation);
      // Verify the tree is actually populated to confirm assertFreePages
      // ran against a non-trivial tree.
      var entries = tree.allEntries(atomicOperation).collect(Collectors.toList());
      assertThat(entries).hasSize(ENTRY_COUNT);
    });
  }

  @Test
  public void testAssertFreePagesAfterInsertAndDelete() throws Exception {
    // After inserting and deleting entries, free pages should still be consistent.
    populateTree();

    // Delete some entries
    atomicOperationsManager.executeInsideAtomicOperation(atomicOperation -> {
      for (int i = 0; i < 5; i++) {
        tree.remove(atomicOperation, String.format("key%02d", i));
      }
    });

    atomicOperationsManager.executeInsideAtomicOperation(atomicOperation -> {
      tree.assertFreePages(atomicOperation);
      // Verify remaining entries to confirm the tree state is non-trivial.
      var entries = tree.allEntries(atomicOperation).collect(Collectors.toList());
      assertThat(entries).hasSize(ENTRY_COUNT - 5);
    });
  }
}
