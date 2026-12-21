package com.jetbrains.youtrackdb.internal.core.index.engine.v1;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.YourTracks;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.index.CompositeKey;
import com.jetbrains.youtrackdb.internal.core.index.Indexes;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass;
import com.jetbrains.youtrackdb.internal.core.storage.config.CollectionBasedStorageConfiguration;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.StorageBirthTestSupport;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageFormat;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.CellBTreeSingleValue;
import com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3.BTree;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Tests for {@link BTreeIndexEngine#persistCountDelta(AtomicOperation, long, long)}.
 *
 * <p>Verifies that single-value engine forwards the full totalDelta to its
 * single tree, and multi-value engine correctly splits the delta across svTree
 * (non-null entries) and nullTree (null entries).
 */
public class BTreeEnginePersistCountDeltaTest {

  @Rule
  public final TemporaryFolder directory = new TemporaryFolder();

  @Test
  public void loadedPageFreeEngineFindsACursorMissAndPersistsFirstPutCountInHookA()
      throws Exception {
    String database = "firstEngineWrite";
    String indexName = "FirstWriteItem.name";
    try (var db = (YouTrackDBImpl) YourTracks.instance(directory.newFolder().getPath())) {
      try (var layout =
          StorageBirthTestSupport.selectBirthFormat(db, database, StorageFormat.LAYOUT_29)) {
        db.create(database, DatabaseType.DISK, "admin", "admin", "admin");
      }
      try (var session = db.open(database, "admin", "admin")) {
        session.execute("create class FirstWriteItem").close();
        session.execute("create property FirstWriteItem.name STRING").close();
        session.execute("create index " + indexName + " on FirstWriteItem (name) UNIQUE").close();
        var storage = session.getStorage();
        var index = session.getSharedContext().getIndexManager().getIndex(indexName);
        var engine = (BTreeSingleValueIndexEngine) storage.getIndexEngine(index.getIndexId());
        var manager = storage.getAtomicOperationsManager();
        var configField = AbstractStorage.class.getDeclaredField("configuration");
        configField.setAccessible(true);
        var config = (CollectionBasedStorageConfiguration) configField.get(storage);
        var treeField = BTreeSingleValueIndexEngine.class.getDeclaredField("sbTree");
        treeField.setAccessible(true);
        var tree = (BTree<?>) treeField.get(engine);
        assertThat(tree.getFormatPolicy()).isEqualTo(BTree.FormatPolicy.LAZY_PAGES);
        assertThat(storage.getWriteCache().getFilledUpTo(tree.getFileId())).isZero();
        manager.executeInsideAtomicOperation(
            op -> engine.load(config.getIndexEngine(indexName, -1, op), op));
        var rid = new RecordId(7, 11);
        var writer = manager.startAtomicOperation();
        manager.startToApplyOperations(writer);
        try {
          assertThat(tree.size(writer)).isZero();
          assertThat(engine.validatedPut(writer, "new", rid, (key, old, value) -> {
            throw new AssertionError("Unique engine validates only a cursor hit");
          })).isTrue();
          assertThat(tree.getApproximateEntriesCount(writer)).isZero();
          assertThat(writer.getIndexCountDeltas().isPersisted()).isFalse();
        } catch (Throwable failure) {
          manager.endAtomicOperation(writer, failure);
          throw failure;
        }
        var deltas = writer.getIndexCountDeltas();
        manager.endAtomicOperation(writer, null);
        assertThat(deltas.isPersisted()).isTrue();
        manager.executeInsideAtomicOperation(op -> {
          assertThat(tree.getApproximateEntriesCount(op)).isOne();
          try (var entries = engine.get("new", op)) {
            assertThat(entries.toList()).containsExactly(rid);
          }
        });
      }
    }
  }

  @Test
  public void creatingUniqueEngineLoadsEmptyAndPersistsItsPrivatePutInHookA() throws Exception {
    assertCreatingEngineLoadAndHookA(SchemaClass.INDEX_TYPE.UNIQUE, "value", "sbTree");
  }

  @Test
  public void creatingMultiValueEngineLoadsEmptyAndPersistsItsPrivateNullPutInHookA()
      throws Exception {
    assertCreatingEngineLoadAndHookA(SchemaClass.INDEX_TYPE.NOTUNIQUE, null, "nullTree");
  }

  private void assertCreatingEngineLoadAndHookA(SchemaClass.INDEX_TYPE type, String key,
      String treeName) throws Exception {
    String database = "creatingEngine";
    String indexName = "CreatingEngine.name";
    var rid = new RecordId(7, 11);
    try (var db = (YouTrackDBImpl) YourTracks.instance(directory.newFolder().getPath())) {
      db.create(database, DatabaseType.DISK, "admin", "admin", "admin");
      try (var session = db.open(database, "admin", "admin")) {
        var cls = session.createClass("CreatingEngine");
        cls.createProperty("name", PropertyType.STRING);
        var storage = session.getStorage();
        var configuration = AbstractStorage.class.getDeclaredField("configuration");
        configuration.setAccessible(true);
        var config = (CollectionBasedStorageConfiguration) configuration.get(storage);
        storage.setPostEngineBuildTestHook(() -> {
          try {
            var op = session.getActiveTransaction().getAtomicOperation();
            var engine =
                (BTreeIndexEngine) storage.getIndexEngine(storage.loadIndexEngine(indexName));
            var engineData = config.getIndexEngine(indexName, -1, op);
            var alias = (BTreeIndexEngine) Indexes.createIndexEngine(storage, engineData);
            alias.load(engineData, op);
            var tree = tree(engine, treeName);
            assertThat(tree.getFormatPolicy()).isEqualTo(BTree.FormatPolicy.LAZY_PAGES);
            assertThat(alias.getTotalCount(op)).isZero();
            assertThat(alias.getNullCount(op)).isZero();
            try (var entries = alias.get(key, op)) {
              assertThat(entries.toList()).isEmpty();
            }
            engine.clear(storage, op);
            assertThat(op.filledUpTo(tree.getFileId())).isZero();
            assertThat(engine.put(op, key, rid)).isTrue();
            assertThat(tree.getApproximateEntriesCount(op)).isZero();
            assertThat(op.getIndexCountDeltas().isPersisted()).isFalse();
            // Versioned engine reads use the transaction's read timestamp. The raw tree
            // view proves that the independently loaded handle sees the private pages.
            assertThat(tree(alias, treeName).size(op)).isOne();
          } catch (Exception e) {
            throw new AssertionError(e);
          }
        });
        try {
          session.executeInTx(tx -> cls.createIndex(indexName, type, "name"));
        } finally {
          storage.setPostEngineBuildTestHook(null);
        }
        var engine = (BTreeIndexEngine) storage.getIndexEngine(storage.loadIndexEngine(indexName));
        var tree = tree(engine, treeName);
        var manager = storage.getAtomicOperationsManager();
        manager.executeInsideAtomicOperation(op -> {
          assertThat(tree.getApproximateEntriesCount(op)).isOne();
          try (var entries = engine.get(key, op)) {
            assertThat(entries.toList()).containsExactly(rid);
          }
          if (engine instanceof BTreeSingleValueIndexEngine single) {
            assertThat(single.remove(op, key)).isTrue();
          } else {
            assertThat(((BTreeMultiValueIndexEngine) engine).remove(op, key, rid)).isTrue();
          }
        });
        manager.executeInsideAtomicOperation(op -> {
          assertThat(tree.getApproximateEntriesCount(op)).isZero();
          try (var entries = engine.get(key, op)) {
            assertThat(entries.toList()).isEmpty();
          }
        });

        var emptyName = "CreatingEngine.empty";
        cls.createIndex(emptyName, type, "name");
        var empty = (BTreeIndexEngine) storage.getIndexEngine(storage.loadIndexEngine(emptyName));
        var emptyTree = tree(empty, treeName);
        assertThat(storage.getWriteCache().getFilledUpTo(emptyTree.getFileId())).isZero();
        session.execute("drop index " + emptyName).close();
        assertThat(storage.loadIndexEngine(emptyName)).isNegative();
        assertThat(storage.getWriteCache().exists(emptyTree.getFileId())).isFalse();
      }
    }
  }

  @Test
  public void uniqueCommitHoldsTreeLockDuringLiveEntryLookup() throws Exception {
    assertCommitLookupHoldsEngineLocks(SchemaClass.INDEX_TYPE.UNIQUE, "sbTree");
  }

  @Test
  public void nonUniqueCommitHoldsBothTreeLocksDuringLiveEntryLookup() throws Exception {
    assertCommitLookupHoldsEngineLocks(SchemaClass.INDEX_TYPE.NOTUNIQUE, "svTree", "nullTree");
  }

  @SuppressWarnings("unchecked")
  private void assertCommitLookupHoldsEngineLocks(SchemaClass.INDEX_TYPE type, String lookupTree,
      String... otherTrees) throws Exception {
    var database = "lockedIndexWrite";
    var indexName = "LockedItem.name";
    try (var db = (YouTrackDBImpl) YourTracks.instance(directory.newFolder().getPath())) {
      db.create(database, DatabaseType.MEMORY, "admin", "admin", "admin");
      try (var session = db.open(database, "admin", "admin")) {
        var cls = session.createClass("LockedItem");
        cls.createProperty("name", PropertyType.STRING);
        cls.createIndex(indexName, type, "name");
        var storage = session.getStorage();
        var engine = (BTreeIndexEngine) storage.getIndexEngine(storage.loadIndexEngine(indexName));
        var real = (BTree<CompositeKey>) tree(engine, lookupTree);
        var lockNames = new String[otherTrees.length + 1];
        lockNames[0] = real.getLockName();
        for (int i = 0; i < otherTrees.length; i++) {
          lockNames[i + 1] = tree(engine, otherTrees[i]).getLockName();
        }

        // Inspect the real commit operation at the prefix read before any tree write can lock it.
        CellBTreeSingleValue<CompositeKey> observed =
            mock(CellBTreeSingleValue.class, delegatesTo(real));
        doAnswer(call -> {
          AtomicOperation op = call.getArgument(5);
          assertThat(op.getCommitTs()).isPositive();
          for (var lockName : lockNames) {
            assertThat(op.lockedObjectMode(lockName)).as(lockName)
                .isEqualTo(AtomicOperation.ComponentLockMode.EXCLUSIVE);
          }
          return real.iterateEntriesBetween(call.getArgument(0), true, call.getArgument(2),
              true, true, op);
        }).when(observed).iterateEntriesBetween(any(), eq(true), any(), eq(true), eq(true), any());

        var field = engine.getClass().getDeclaredField(lookupTree);
        field.setAccessible(true);
        field.set(engine, observed);
        try {
          session.executeInTx(tx -> session.newEntity("LockedItem").setProperty("name", "value"));
          verify(observed).iterateEntriesBetween(any(), eq(true), any(), eq(true), eq(true), any());
        } finally {
          field.set(engine, real);
        }
      }
    }
  }

  private static BTree<?> tree(BTreeIndexEngine engine, String name) throws Exception {
    var field = engine.getClass().getDeclaredField(name);
    field.setAccessible(true);
    return (BTree<?>) field.get(engine);
  }

  // ═══════════════════════════════════════════════════════════════════════
  // Single-value engine
  // ═══════════════════════════════════════════════════════════════════════

  /**
   * Single-value engine applies the full totalDelta to sbTree. The nullDelta
   * is ignored because null and non-null entries share the same BTree.
   */
  @Test
  public void singleValue_persistCountDelta_forwardsFullDeltaToSbTree() {
    var f = new SingleValueFixture();

    f.engine.persistCountDelta(f.op, 10, 1);

    // Full totalDelta (10) forwarded to sbTree, nullDelta (1) is ignored
    verify(f.sbTree).addToApproximateEntriesCount(f.op, 10);
    verifyNoMoreInteractions(f.sbTree);
  }

  /**
   * Single-value engine correctly handles negative totalDelta (removals
   * exceeding additions in a transaction).
   */
  @Test
  public void singleValue_persistCountDelta_handlesNegativeDelta() {
    var f = new SingleValueFixture();

    // nullDelta (2) should be ignored — sbTree still gets -3, not -5
    f.engine.persistCountDelta(f.op, -3, 2);

    verify(f.sbTree).addToApproximateEntriesCount(f.op, -3);
    verifyNoMoreInteractions(f.sbTree);
  }

  /**
   * Single-value engine skips page write when totalDelta is zero (no net
   * change in a transaction, e.g. equal additions and removals).
   */
  @Test
  public void singleValue_persistCountDelta_skipsZeroDelta() {
    var f = new SingleValueFixture();

    // totalDelta=0 → no page write; nullDelta=3 is also ignored
    f.engine.persistCountDelta(f.op, 0, 3);

    verifyNoMoreInteractions(f.sbTree);
  }

  // ═══════════════════════════════════════════════════════════════════════
  // Multi-value engine
  // ═══════════════════════════════════════════════════════════════════════

  /**
   * Multi-value engine splits delta: svTree gets (totalDelta - nullDelta) for
   * non-null entries, nullTree gets nullDelta for null entries.
   */
  @Test
  public void multiValue_persistCountDelta_splitsDeltaAcrossTrees() {
    var f = new MultiValueFixture();

    f.engine.persistCountDelta(f.op, 10, 3);

    // svTree: 10 - 3 = 7 non-null entries
    verify(f.svTree).addToApproximateEntriesCount(f.op, 7);
    // nullTree: 3 null entries
    verify(f.nullTree).addToApproximateEntriesCount(f.op, 3);
    verifyNoMoreInteractions(f.svTree, f.nullTree);
  }

  /**
   * Multi-value engine handles all-null delta (totalDelta equals nullDelta):
   * svTree page write skipped (nonNullDelta=0), nullTree gets the full delta.
   */
  @Test
  public void multiValue_persistCountDelta_allNullEntries() {
    var f = new MultiValueFixture();

    f.engine.persistCountDelta(f.op, 5, 5);

    // nonNullDelta = 5 - 5 = 0 → svTree page write skipped
    verify(f.nullTree).addToApproximateEntriesCount(f.op, 5);
    verifyNoMoreInteractions(f.svTree, f.nullTree);
  }

  /**
   * Multi-value engine handles no-null delta (nullDelta is 0): svTree gets
   * the full totalDelta, nullTree page write skipped.
   */
  @Test
  public void multiValue_persistCountDelta_noNullEntries() {
    var f = new MultiValueFixture();

    f.engine.persistCountDelta(f.op, 8, 0);

    verify(f.svTree).addToApproximateEntriesCount(f.op, 8);
    // nullDelta = 0 → nullTree page write skipped
    verifyNoMoreInteractions(f.svTree, f.nullTree);
  }

  /**
   * Multi-value engine handles negative deltas (removals in a transaction).
   */
  @Test
  public void multiValue_persistCountDelta_handlesNegativeDeltas() {
    var f = new MultiValueFixture();

    f.engine.persistCountDelta(f.op, -4, -1);

    // svTree: -4 - (-1) = -3
    verify(f.svTree).addToApproximateEntriesCount(f.op, -3);
    // nullTree: -1
    verify(f.nullTree).addToApproximateEntriesCount(f.op, -1);
    verifyNoMoreInteractions(f.svTree, f.nullTree);
  }

  /**
   * Multi-value engine skips page writes when both deltas are zero.
   */
  @Test
  public void multiValue_persistCountDelta_skipsZeroDeltas() {
    var f = new MultiValueFixture();

    f.engine.persistCountDelta(f.op, 0, 0);

    // Both nonNullDelta (0-0=0) and nullDelta (0) are zero → no page writes
    verifyNoMoreInteractions(f.svTree, f.nullTree);
  }

  /**
   * Multi-value engine: nullDelta exceeds totalDelta, resulting in a negative
   * non-null delta to svTree. This occurs when a transaction removes more
   * non-null entries than it adds while also adding null entries.
   */
  @Test
  public void multiValue_persistCountDelta_nullDeltaExceedsTotalDelta() {
    var f = new MultiValueFixture();

    f.engine.persistCountDelta(f.op, 2, 5);

    // svTree: 2 - 5 = -3 (non-null entries decreased)
    verify(f.svTree).addToApproximateEntriesCount(f.op, -3);
    // nullTree: 5
    verify(f.nullTree).addToApproximateEntriesCount(f.op, 5);
    verifyNoMoreInteractions(f.svTree, f.nullTree);
  }

  // ═══════════════════════════════════════════════════════════════════════
  // Fixtures — delegated to BTreeEngineTestFixtures
  // ═══════════════════════════════════════════════════════════════════════

  private static class SingleValueFixture
      extends BTreeEngineTestFixtures.SingleValueFixture {
  }

  private static class MultiValueFixture
      extends BTreeEngineTestFixtures.MultiValueFixture {
  }
}
