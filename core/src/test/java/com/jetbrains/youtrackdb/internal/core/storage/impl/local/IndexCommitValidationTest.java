package com.jetbrains.youtrackdb.internal.core.storage.impl.local;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.api.exception.HighLevelException;
import com.jetbrains.youtrackdb.internal.DbTestBase;
import com.jetbrains.youtrackdb.internal.common.concur.NeedRetryException;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.db.record.record.DBRecord;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RecordHookAbstract;
import com.jetbrains.youtrackdb.internal.core.exception.IndexEngineReplacedException;
import com.jetbrains.youtrackdb.internal.core.exception.StaleIndexEngineException;
import com.jetbrains.youtrackdb.internal.core.id.RecordId;
import com.jetbrains.youtrackdb.internal.core.index.ClassIndexManager;
import com.jetbrains.youtrackdb.internal.core.index.CompositeKey;
import com.jetbrains.youtrackdb.internal.core.index.IndexAbstract;
import com.jetbrains.youtrackdb.internal.core.index.engine.BaseIndexEngine;
import com.jetbrains.youtrackdb.internal.core.index.engine.IndexEngineReference;
import com.jetbrains.youtrackdb.internal.core.index.engine.MultiValueIndexEngine;
import com.jetbrains.youtrackdb.internal.core.index.engine.SingleValueIndexEngine;
import com.jetbrains.youtrackdb.internal.core.index.engine.V1IndexEngine;
import com.jetbrains.youtrackdb.internal.core.index.lifecycle.IndexLifecycleCell;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass;
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl;
import com.jetbrains.youtrackdb.internal.core.storage.RawBuffer;
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransactionIndexChanges.OPERATION;
import java.lang.reflect.InvocationTargetException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.Mockito;

/** Deterministic writer interleavings at the post-record, pre-index apply boundary. */
public class IndexCommitValidationTest {

  private final String dbName = "writer-validation-" + UUID.randomUUID();
  private YouTrackDBImpl manager;
  private DatabaseSessionEmbedded db;
  private AbstractStorage storage;
  private IndexAbstract a;
  private IndexAbstract b;

  @Before
  public void before() {
    var testEnv = System.getProperty("youtrackdb.test.env", "memory");
    var dbType =
        List.of("ci", "release").contains(testEnv) ? DatabaseType.DISK : DatabaseType.MEMORY;
    manager = DbTestBase.createYTDBManagerAndDb(dbName, dbType, getClass());
    db = manager.open(dbName, "admin", DbTestBase.ADMIN_PASSWORD);
    storage = (AbstractStorage) db.getStorage();
  }

  @After
  public void after() {
    db.close();
    manager.drop(dbName);
    manager.close();
  }

  private void indexes(SchemaClass.INDEX_TYPE type) {
    indexes(type, type);
  }

  private void indexes(SchemaClass.INDEX_TYPE typeA, SchemaClass.INDEX_TYPE typeB) {
    var cls = db.createClass("Writer");
    cls.createProperty("a", PropertyType.STRING);
    cls.createProperty("b", PropertyType.STRING);
    cls.createIndex("A", typeA, "a");
    cls.createIndex("B", typeB, "b");
    a = (IndexAbstract) db.getSharedContext().getIndexManager().getIndex("A");
    b = (IndexAbstract) db.getSharedContext().getIndexManager().getIndex("B");
  }

  /** All constructor shapes and copy construction retain retry/high-level type, context and cause. */
  @Test
  public void staleExceptionPreservesRetryContractContextAndCause() {
    var messageOnly = new StaleIndexEngineException("stale");
    var named = new StaleIndexEngineException(dbName, "stale");
    var session = new StaleIndexEngineException(db, "stale");
    var nullSession = new StaleIndexEngineException((DatabaseSessionEmbedded) null, "stale");
    assertThat(messageOnly.getDbName()).isNull();
    assertThat(nullSession.getDbName()).isNull();
    assertThat(session.getDbName()).isEqualTo(dbName);
    named.setComponentName("index-owner");
    var cause = new IllegalStateException("generation changed");
    named.initCause(cause);
    var copy = new StaleIndexEngineException(named);
    assertThat(copy).isInstanceOf(NeedRetryException.class).isInstanceOf(HighLevelException.class);
    assertThat(copy.getDbName()).isEqualTo(dbName);
    assertThat(copy.getMessage()).contains("stale", "index-owner", dbName);
    assertThat(copy.getCause()).isSameAs(cause);
    storage.moveToErrorStateIfNeeded(copy);
    assertThat(storage.getStatus().name()).isEqualTo("OPEN");
  }

  /** Packed CLEAR applies to a nonzero slot/API, then writes null/non-null keys on that binding. */
  @Test
  public void uniqueClearAndLaterKeysLeaveNeighborUnchanged() throws Exception {
    successfulClear(SchemaClass.INDEX_TYPE.UNIQUE);
  }

  /** Multi-value bound dispatch retains duplicate-key values and RID-specific remove semantics. */
  @Test
  public void multiValueClearAndLaterKeysLeaveNeighborUnchanged() throws Exception {
    successfulClear(SchemaClass.INDEX_TYPE.NOTUNIQUE);
    var first = new RecordId(7, 10);
    var second = new RecordId(7, 11);
    db.begin();
    stageWithRefresh(a, OPERATION.PUT, "shared", first);
    stageWithRefresh(a, OPERATION.PUT, "shared", second);
    stageWithRefresh(a, OPERATION.REMOVE, "new", first);
    stageWithRefresh(a, OPERATION.REMOVE, null, first);
    db.commit();
    assertThat(rids(a, "shared")).containsExactlyInAnyOrder(first, second);
    assertThat(rids(a, "new")).isEmpty();
    assertThat(rids(a, null)).isEmpty();
    db.begin();
    stageWithRefresh(a, OPERATION.REMOVE, "shared", first);
    db.commit();
    assertThat(rids(a, "shared")).containsExactly(second);
  }

  private void successfulClear(SchemaClass.INDEX_TYPE type) throws Exception {
    indexes(type);
    var first = new RecordId(7, 10);
    db.begin();
    stageWithRefresh(a, OPERATION.PUT, "old", first);
    stageWithRefresh(a, OPERATION.PUT, null, first);
    stageWithRefresh(b, OPERATION.PUT, "neighbor", first);
    stageWithRefresh(b, OPERATION.PUT, null, first);
    db.commit();
    var reference = a.engineSnapshot().engineReference();
    assertThat(reference.slot()).isGreaterThan(0);
    assertThat(reference.apiVersion()).isEqualTo(1);
    db.begin();
    stageWithRefresh(a, OPERATION.CLEAR, null, null);
    stageWithRefresh(a, OPERATION.PUT, "new", first);
    stageWithRefresh(a, OPERATION.PUT, null, first);
    db.commit();
    assertThat(rids(a, "old")).isEmpty();
    assertThat(rids(a, "new")).containsExactly(first);
    assertThat(rids(a, null)).containsExactly(first);
    assertThat(rids(b, "neighbor")).containsExactly(first);
    assertThat(rids(b, null)).containsExactly(first);
    db.begin();
    stageWithRefresh(a, OPERATION.REMOVE, "new", null);
    if (type == SchemaClass.INDEX_TYPE.NOTUNIQUE) {
      // Key-only removal is not a multi-value operation. Use the RID-specific path instead.
      db.rollback();
      db.begin();
      stageWithRefresh(a, OPERATION.REMOVE, "new", first);
    }
    db.commit();
    assertThat(rids(a, "new")).isEmpty();
  }

  /** B becomes stale after locking. Admission preserves A and reader history. */
  @Test
  public void staleSecondIndexRejectsBeforeFirstClearAndRollsBackRecords() throws Exception {
    indexes(SchemaClass.INDEX_TYPE.UNIQUE);
    var rid = db.computeInTx(tx -> {
      var row = tx.newEntity("Writer");
      row.setProperty("a", "old");
      row.setProperty("b", "replacement-entry");
      return row.getIdentity();
    });
    try (var reader = manager.open(dbName, "admin", DbTestBase.ADMIN_PASSWORD)) {
      reader.begin();
      db.activateOnCurrentThread();
      db.executeInTx(tx -> tx.loadEntity(rid).setProperty("a", "current"));
      var history = snapshotMap("sharedIndexesSnapshot");
      assertThat(history).isNotEmpty();
      var visibility = snapshotMap("indexesSnapshotVisibilityIndex");
      var engines = engines();
      var slot = b.engineSnapshot().engineReference().slot();
      var original = engines.get(slot);
      var replacement = spy(original);
      var originalReference = original.getEngineReference();
      var reference = new IndexEngineReference(slot, originalReference.apiVersion(),
          originalReference.generation() + 1);
      reference.bindOwner(b.getIdentity());
      Mockito.doReturn(reference).when(replacement).getEngineReference();
      db.begin();
      stageWithRefresh(a, OPERATION.CLEAR, null, null);
      var row = db.getActiveTransaction().loadEntity(rid);
      row.setProperty("b", "rejected-write");
      txBoundary(() -> {
        assertThat(b.engineSnapshot().engineReference()).isSameAs(originalReference);
        engines.set(slot, replacement);
      });
      try {
        assertThatThrownBy(db::commit).isExactlyInstanceOf(StaleIndexEngineException.class)
            .isInstanceOf(NeedRetryException.class);
        assertThat(snapshotMap("sharedIndexesSnapshot")).containsAllEntriesOf(history);
        assertThat(snapshotMap("indexesSnapshotVisibilityIndex")).containsAllEntriesOf(visibility);
        assertThat(db.getTransactionInternal().isActive()).isFalse();
        assertThat(rids(a, "current")).containsExactly(rid);
        // The replacement shares durable pages with the old engine but carries a new generation.
        db.begin();
        try (var entries =
            ((V1IndexEngine) replacement)
                .get("replacement-entry", db.getActiveTransaction().getAtomicOperation())) {
          assertThat(entries.toList()).containsExactly(rid);
        }
        db.rollback();
        Mockito.verify(replacement, Mockito.never()).clear(any(), any());
      } finally {
        engines.set(slot, original);
      }
      assertThat(rids(b, "replacement-entry")).containsExactly(rid);
      assertThat(rids(b, "rejected-write")).isEmpty();
      db.executeInTx(tx -> assertThat(tx.loadEntity(rid).<String>getProperty("b"))
          .isEqualTo("replacement-entry"));
      db.executeInTx(tx -> tx.loadEntity(rid).setProperty("b", "later-valid"));
      assertThat(rids(b, "later-valid")).containsExactly(rid);
      reader.activateOnCurrentThread();
      assertThat(a.getRids(reader, "old").toList()).containsExactly(rid);
      reader.rollback();
      db.activateOnCurrentThread();
    }
    assertThat(storage.getStatus().name()).isEqualTo("OPEN");
  }

  @Test
  public void plainCommitRejectsStaleSelectionWithoutResolvingAvailableOwnerOrReplaying()
      throws Exception {
    indexes(SchemaClass.INDEX_TYPE.UNIQUE);
    var guarded = withoutOwnerRecovery(a);
    var observedStorage = spy(storage);
    // Observe direct storage calls as well as calls through the index recovery helper.
    var storageField = IndexAbstract.class.getDeclaredField("storage");
    storageField.setAccessible(true);
    storageField.set(guarded, observedStorage);
    var snapshot = a.engineSnapshot();
    var rid = db.computeInTx(tx -> {
      var row = tx.newEntity("Writer");
      row.setProperty("a", "old");
      return row.getIdentity();
    });
    db.begin();
    stageWithRefresh(guarded, OPERATION.CLEAR, null, null);
    db.getActiveTransaction().loadEntity(rid).setProperty("a", "rejected");
    makeReferenceStale(a, a.getIdentity());
    var staleCarrier = carrier(a).get();
    assertThat(storage.resolveIndexEngineByOwner(a.getIdentity()).engineReference())
        .isSameAs(snapshot.engineReference());

    assertThatThrownBy(db::commit).isExactlyInstanceOf(StaleIndexEngineException.class)
        .isInstanceOf(NeedRetryException.class)
        .hasCauseInstanceOf(IndexEngineReplacedException.class)
        .satisfies(error -> assertThat(((StaleIndexEngineException) error).getDbName())
            .isEqualTo(dbName));
    assertThat(carrier(a).get()).isSameAs(staleCarrier);
    assertNoOwnerRecovery(guarded);
    Mockito.verify(observedStorage, Mockito.never()).resolveIndexEngineByOwner(any());
    Mockito.verify(observedStorage, Mockito.never()).resolveIndexEngineByOwnerWithStateLock(any());
    Mockito.verify(observedStorage, Mockito.never()).findIndexEngineForFreshWork(any());
    assertThat(db.getTransactionInternal().isActive()).isFalse();
    assertThat(storage.getStatus().name()).isEqualTo("OPEN");

    db.executeInTx(tx -> {
      var row = tx.loadEntity(rid);
      assertThat(row.<String>getProperty("a")).isEqualTo("old");
      row.setProperty("a", "later");
    });
    assertThat(rids(a, "old")).isEmpty();
    assertThat(rids(a, "rejected")).isEmpty();
    assertThat(rids(a, "later")).containsExactly(rid);
  }

  @Test
  public void recordCreateUpdateAndDeleteRefreshBeforeDerivingIndexWork() {
    indexes(SchemaClass.INDEX_TYPE.UNIQUE);
    var reference = a.engineSnapshot().engineReference();
    makeReferenceStale(a, a.getIdentity());
    var rid = db.computeInTx(tx -> {
      var row = tx.newEntity("Writer");
      row.setProperty("a", "old");
      return row.getIdentity();
    });
    assertThat(a.engineSnapshot().engineReference()).isSameAs(reference);
    makeReferenceStale(a, a.getIdentity());
    db.executeInTx(tx -> tx.loadEntity(rid).setProperty("a", "new"));
    assertThat(rids(a, "old")).isEmpty();
    assertThat(rids(a, "new")).containsExactly(rid);
    makeReferenceStale(a, a.getIdentity());
    db.executeInTx(tx -> tx.loadEntity(rid).delete());
    assertThat(a.engineSnapshot().engineReference()).isSameAs(reference);
    assertThat(rids(a, "new")).isEmpty();
  }

  @Test
  public void staleCompositeIndexRefreshesDuringRecordUpdate() {
    var cls = db.createClass("Writer");
    cls.createProperty("a", PropertyType.STRING);
    cls.createProperty("b", PropertyType.STRING);
    cls.createIndex("A", SchemaClass.INDEX_TYPE.UNIQUE, "a", "b");
    a = (IndexAbstract) db.getSharedContext().getIndexManager().getIndex("A");
    var reference = a.engineSnapshot().engineReference();
    var rid = db.computeInTx(tx -> {
      var row = tx.newEntity("Writer");
      row.setProperty("a", "old");
      row.setProperty("b", "same");
      return row.getIdentity();
    });

    makeReferenceStale(a, a.getIdentity());
    db.executeInTx(tx -> tx.loadEntity(rid).setProperty("a", "new"));

    assertThat(a.engineSnapshot().engineReference()).isSameAs(reference);
    assertThat(rids(a, new CompositeKey("old", "same"))).isEmpty();
    assertThat(rids(a, new CompositeKey("new", "same"))).containsExactly(rid);
  }

  @Test
  public void recordCreateWithValidReferenceSkipsAmbiguousOwnerLookup() throws Exception {
    indexes(SchemaClass.INDEX_TYPE.UNIQUE);
    var reference = a.engineSnapshot().engineReference();
    var engines = engines();
    var duplicate = spy(engines.get(reference.slot()));
    // An owner scan would consult this second registration and find the same owner twice.
    engines.add(duplicate);
    RID rid;
    try {
      rid = db.computeInTx(tx -> {
        var row = tx.newEntity("Writer");
        row.setProperty("a", "created");
        return row.getIdentity();
      });
      Mockito.verify(duplicate, Mockito.never()).getEngineReference();
    } finally {
      engines.removeLast();
    }
    assertThat(a.engineSnapshot().engineReference()).isSameAs(reference);
    assertThat(rids(a, "created")).containsExactly(rid);
  }

  @Test
  public void explicitPutWithValidReferenceSkipsAmbiguousOwnerLookup() throws Exception {
    indexes(SchemaClass.INDEX_TYPE.UNIQUE, SchemaClass.INDEX_TYPE.NOTUNIQUE);
    var rid = new RecordId(7, 21);
    var reference = a.engineSnapshot().engineReference();
    var valid = carrier(a).get();
    var engines = engines();
    // A valid reference check must succeed even when an owner lookup would be ambiguous.
    engines.add(engines.get(reference.slot()));
    db.begin();
    try {
      a.put(db.getActiveTransaction(), "key", rid);
    } finally {
      engines.removeLast();
    }
    assertThat(carrier(a).get()).isSameAs(valid);
    db.rollback();
  }

  @Test
  public void explicitClearDoesNotRefreshAfterPutHasStagedWork() {
    indexes(SchemaClass.INDEX_TYPE.UNIQUE);
    db.begin();
    a.put(db.getActiveTransaction(), "key", new RecordId(7, 21));
    makeReferenceStale(a, a.getIdentity());
    var stale = carrier(a).get();
    stageWithRefresh(a, OPERATION.CLEAR, null, null);
    assertThat(carrier(a).get()).isSameAs(stale);
    db.rollback();
  }

  @Test
  public void freshExplicitPutRefreshes() {
    assertExplicitOperationRefreshes(OPERATION.PUT);
  }

  @Test
  public void freshExplicitRemoveRefreshes() {
    assertExplicitOperationRefreshes(OPERATION.REMOVE);
  }

  @Test
  public void freshExplicitClearRefreshes() {
    assertExplicitOperationRefreshes(OPERATION.CLEAR);
  }

  private void assertExplicitOperationRefreshes(OPERATION operation) {
    indexes(SchemaClass.INDEX_TYPE.UNIQUE, SchemaClass.INDEX_TYPE.NOTUNIQUE);
    var rid = new RecordId(7, 21);
    for (var index : List.of(a, b)) {
      var expected = index.engineSnapshot().engineReference();
      makeReferenceStale(index, index.getIdentity());
      db.begin();
      var tx = db.getActiveTransaction();
      switch (operation) {
        case PUT -> index.put(tx, "key", rid);
        case REMOVE -> index.remove(tx, "key", rid);
        case CLEAR -> stageWithRefresh(index, operation, null, null);
      }
      assertThat(index.engineSnapshot().engineReference()).isSameAs(expected);
      db.rollback();
    }
  }

  @Test
  public void explicitClearCannotAdoptSameNameEngineOwnedByAnotherDescriptor() {
    indexes(SchemaClass.INDEX_TYPE.UNIQUE);
    var valid = carrier(a).get();
    var rid = new RecordId(7, 21);
    db.executeInTx(tx -> stageWithRefresh(a, OPERATION.PUT, "preserved", rid));
    makeReferenceStale(a, new RecordId(9, 99));
    var stale = carrier(a).get();
    try {
      db.begin();
      stageWithRefresh(a, OPERATION.CLEAR, null, null);
      assertThat(carrier(a).get()).isSameAs(stale);
      assertThatThrownBy(db::commit).isExactlyInstanceOf(StaleIndexEngineException.class)
          .hasCauseInstanceOf(IndexEngineReplacedException.class);
      assertThat(carrier(a).get()).isSameAs(stale);
    } finally {
      carrier(a).set(valid);
    }
    assertThat(rids(a, "preserved")).containsExactly(rid);
  }

  @Test
  public void deferredAndUnattachedHandlesSkipRefresh() {
    indexes(SchemaClass.INDEX_TYPE.UNIQUE);
    var rid = db.computeInTx(tx -> {
      var row = tx.newEntity("Writer");
      row.setProperty("a", "key");
      return row.getIdentity();
    });
    var snapshot = a.engineSnapshot();
    var owner = a.getIdentity();
    var valid = carrier(a).get();
    for (var id : List.of(-1, snapshot.engineIdentifier())) {
      var unattached = id < 0 ? null : new IndexEngineReference(snapshot.engineReference().slot(),
          snapshot.engineReference().apiVersion(), snapshot.engineReference().generation() + 1);
      publish(a, id, unattached, id < 0 ? null : owner);
      var state = carrier(a).get();
      db.begin();
      var tx = db.getActiveTransaction();
      a.put(tx, "key", rid);
      assertThat(carrier(a).get()).isSameAs(state);
      db.rollback();
      db.begin();
      var recordTx = db.getActiveTransaction();
      ClassIndexManager.checkIndexesAfterCreate((EntityImpl) recordTx.loadEntity(rid), recordTx);
      assertThat(carrier(a).get()).isSameAs(state);
      db.rollback();
    }
    carrier(a).set(valid);
  }

  @Test
  public void rebuildPutStagingDoesNotRefresh() {
    indexes(SchemaClass.INDEX_TYPE.UNIQUE);
    var rid = db.computeInTx(tx -> {
      var row = tx.newEntity("Writer");
      row.setProperty("a", "key");
      return row.getIdentity();
    });
    makeReferenceStale(a, a.getIdentity());
    var stale = carrier(a).get();
    db.begin();
    var tx = db.getActiveTransaction();
    ClassIndexManager.reIndex(tx, (EntityImpl) tx.loadEntity(rid), a);
    assertThat(tx.getIndexChanges("A")).isNotNull();
    assertThat(carrier(a).get()).isSameAs(stale);
    assertThatThrownBy(db::commit).isExactlyInstanceOf(StaleIndexEngineException.class)
        .hasCauseInstanceOf(IndexEngineReplacedException.class);
  }

  @Test
  public void populatedRebuildStagesBothCleanupBatchesWithoutRefreshing() {
    indexes(SchemaClass.INDEX_TYPE.UNIQUE, SchemaClass.INDEX_TYPE.NOTUNIQUE);
    db.getConfiguration().setValue(GlobalConfiguration.TX_BATCH_SIZE, 1);
    db.executeInTx(tx -> {
      tx.newEntity("Writer").setProperty("a", "first");
      tx.newEntity("Writer").setProperty("a", "second");
    });
    var rebuilt = spy(a);
    assertThat(rebuilt.rebuild(db)).isEqualTo(2);
    // One entry per batch exercises both the initial and continuation loops.
    Mockito.verify(rebuilt).stageRemove(any(), Mockito.eq("first"), any());
    Mockito.verify(rebuilt).stageRemove(any(), Mockito.eq("second"), any());
    Mockito.verify(rebuilt, Mockito.never()).refreshForFreshWork(any());
    assertThat(rids(rebuilt, "first")).hasSize(1);
    assertThat(rids(rebuilt, "second")).hasSize(1);
  }

  @Test
  public void constantQuerySucceedsWithPendingRecordAndMissingIndexOwner() {
    indexes(SchemaClass.INDEX_TYPE.UNIQUE);
    var valid = carrier(a).get();
    makeReferenceStale(a, new RecordId(9, 99));
    var stale = carrier(a).get();
    try {
      db.begin();
      db.newEntity("Writer").setProperty("a", "pending");
      try (var result = db.query("SELECT 1 AS answer")) {
        assertThat(result.toList()).singleElement()
            .satisfies(row -> assertThat(row.<Integer>getProperty("answer")).isEqualTo(1));
      }
      assertThat(db.getActiveTransaction().getIndexChanges("A")).isNotNull();
      assertThat(carrier(a).get()).isSameAs(stale);
      assertThatThrownBy(db::commit).isExactlyInstanceOf(StaleIndexEngineException.class);
    } finally {
      carrier(a).set(valid);
    }
    assertThat(rids(a, "pending")).isEmpty();
  }

  @Test
  public void commitSucceedsWhenStaleIndexIgnoresTheNullKey() {
    var cls = db.createClass("Writer");
    cls.createProperty("a", PropertyType.LINK);
    db.execute("CREATE INDEX A ON Writer (a) UNIQUE METADATA {ignoreNullValues: true}").close();
    a = (IndexAbstract) db.getSharedContext().getIndexManager().getIndex("A");
    var valid = carrier(a).get();
    makeReferenceStale(a, new RecordId(9, 99));
    var stale = carrier(a).get();
    try {
      var rid = db.computeInTx(tx -> tx.newEntity("Writer").getIdentity());
      assertThat(carrier(a).get()).isSameAs(stale);
      db.executeInTx(tx -> assertThat(tx.loadEntity(rid).<Object>getProperty("a")).isNull());
    } finally {
      carrier(a).set(valid);
    }
    assertThat(rids(a, null)).isEmpty();
  }

  @Test
  public void deletePreprocessesPendingUpdateButCommitRejectsItsStaleIndexWork() {
    indexes(SchemaClass.INDEX_TYPE.UNIQUE);
    db.createClass("Other");
    var rid = db.computeInTx(tx -> {
      var row = tx.newEntity("Writer");
      row.setProperty("a", "old");
      return row.getIdentity();
    });
    var otherRid = db.computeInTx(tx -> tx.newEntity("Other").getIdentity());
    var valid = carrier(a).get();
    makeReferenceStale(a, new RecordId(9, 99));
    var stale = carrier(a).get();
    try {
      db.begin();
      var tx = db.getActiveTransaction();
      tx.loadEntity(rid).setProperty("a", "rejected");
      tx.loadEntity(otherRid).delete();
      assertThat(tx.getIndexChanges("A")).isNotNull();
      assertThat(carrier(a).get()).isSameAs(stale);
      assertThatThrownBy(db::commit).isExactlyInstanceOf(StaleIndexEngineException.class);
    } finally {
      carrier(a).set(valid);
    }
    db.executeInTx(tx -> {
      assertThat(tx.loadEntity(rid).<String>getProperty("a")).isEqualTo("old");
      assertThat(tx.loadEntity(otherRid)).isNotNull();
    });
    assertThat(rids(a, "old")).containsExactly(rid);
    assertThat(rids(a, "rejected")).isEmpty();
    db.executeInTx(tx -> tx.loadEntity(rid).setProperty("a", "later"));
    assertThat(rids(a, "later")).containsExactly(rid);
  }

  @Test
  public void deletePreprocessesPendingUpdateDespiteAmbiguousOwnerButCommitRejectsIndexWork()
      throws Exception {
    indexes(SchemaClass.INDEX_TYPE.UNIQUE);
    db.createClass("Other");
    var rid = db.computeInTx(tx -> {
      var row = tx.newEntity("Writer");
      row.setProperty("a", "old");
      return row.getIdentity();
    });
    var otherRid = db.computeInTx(tx -> tx.newEntity("Other").getIdentity());
    withAmbiguousOwnerForStaleIndex(() -> {
      var stale = carrier(a).get();
      db.begin();
      var tx = db.getActiveTransaction();
      tx.loadEntity(rid).setProperty("a", "rejected");
      tx.loadEntity(otherRid).delete();
      assertThat(tx.getIndexChanges("A")).isNotNull();
      assertThat(carrier(a).get()).isSameAs(stale);
      assertThatThrownBy(db::commit).isExactlyInstanceOf(StaleIndexEngineException.class)
          .isInstanceOf(NeedRetryException.class);
    });
    db.executeInTx(tx -> {
      assertThat(tx.loadEntity(rid).<String>getProperty("a")).isEqualTo("old");
      assertThat(tx.loadEntity(otherRid)).isNotNull();
    });
    assertThat(rids(a, "old")).containsExactly(rid);
    assertThat(rids(a, "rejected")).isEmpty();
    db.executeInTx(tx -> tx.loadEntity(rid).setProperty("a", "later"));
    assertThat(rids(a, "old")).isEmpty();
    assertThat(rids(a, "later")).containsExactly(rid);
  }

  @Test
  public void constantQuerySucceedsWithPendingRecordAndAmbiguousIndexOwner() throws Exception {
    indexes(SchemaClass.INDEX_TYPE.UNIQUE);
    withAmbiguousOwnerForStaleIndex(() -> {
      var stale = carrier(a).get();
      db.begin();
      db.newEntity("Writer").setProperty("a", "pending");
      try (var result = db.query("SELECT 1 AS answer")) {
        assertThat(result.toList()).singleElement()
            .satisfies(row -> assertThat(row.<Integer>getProperty("answer")).isEqualTo(1));
      }
      assertThat(db.getActiveTransaction().getIndexChanges("A")).isNotNull();
      assertThat(carrier(a).get()).isSameAs(stale);
      db.rollback();
    });
    assertThat(rids(a, "pending")).isEmpty();
  }

  private void withAmbiguousOwnerForStaleIndex(Runnable exercise) throws Exception {
    var valid = carrier(a).get();
    var engines = engines();
    var duplicate = spy(engines.get(a.engineSnapshot().engineReference().slot()));
    engines.add(duplicate);
    try {
      makeReferenceStale(a, a.getIdentity());
      exercise.run();
    } finally {
      engines.removeLast();
      carrier(a).set(valid);
    }
  }

  @Test
  public void sqlRetryRerunsFreshBodyAfterAStaleFirstCommit() {
    indexes(SchemaClass.INDEX_TYPE.UNIQUE);
    var attempts = new AtomicInteger();
    var original = a.engineSnapshot().engineReference();
    var hook = new RecordHookAbstract() {
      @Override
      public void onBeforeRecordCreate(DBRecord record) {
        assertThat(db.getActiveTransaction().getIndexChanges("A")).isNotNull();
        if (attempts.incrementAndGet() == 1) {
          makeReferenceStale(a, a.getIdentity());
        } else {
          assertThat(a.engineSnapshot().engineReference()).isSameAs(original);
        }
      }
    };
    db.registerHook(hook);
    try (var result = db.computeScript("SQL", """
        LET $attempt = 0;
        BEGIN;
        LET $attempt = $attempt + 1;
        INSERT INTO Writer SET a = $attempt.asString();
        COMMIT RETRY 2;
        """)) {
      result.toList();
    } finally {
      db.unregisterHook(hook);
    }
    assertThat(attempts).hasValue(2);
    assertThat(rids(a, "1")).isEmpty();
    assertThat(rids(a, "2")).hasSize(1);
    db.executeInTx(tx -> {
      try (var rows = db.query("SELECT FROM Writer")) {
        assertThat(rows.toList()).singleElement()
            .satisfies(row -> assertThat(row.<String>getProperty("a")).isEqualTo("2"));
      }
    });
  }

  private static void makeReferenceStale(IndexAbstract index, RID owner) {
    var snapshot = index.engineSnapshot();
    var reference = snapshot.engineReference();
    var stale = new IndexEngineReference(reference.slot(), reference.apiVersion(),
        reference.generation() + 1);
    stale.bindOwner(owner);
    publish(index, snapshot.engineIdentifier(), stale, owner);
  }

  /** A different registered object with the same reference cannot apply work locked on the old one. */
  @Test
  public void applyEngineMustBeIdenticalToLockedEngine() throws Exception {
    indexes(SchemaClass.INDEX_TYPE.UNIQUE);
    var engines = engines();
    var slot = a.engineSnapshot().engineReference().slot();
    var locked = engines.get(slot);
    var other = spy(locked);
    db.begin();
    stageWithRefresh(a, OPERATION.CLEAR, null, null);
    txBoundary(() -> engines.set(slot, other));
    try {
      assertThatThrownBy(db::commit).isExactlyInstanceOf(StaleIndexEngineException.class)
          .hasMessageContaining("differs from locked engine");
      Mockito.verify(other, Mockito.never()).clear(any(), any());
      assertThat(a.engineSnapshot().engineReference()).isSameAs(locked.getEngineReference());
    } finally {
      engines.set(slot, locked);
    }
  }

  /** Every incomplete/foreign carrier and missing/reused registration fails before CLEAR. */
  @Test
  public void applyRejectsMissingForeignAndIncompleteOwnershipWithoutRecovery() throws Exception {
    indexes(SchemaClass.INDEX_TYPE.UNIQUE);
    var engines = engines();
    var snapshot = a.engineSnapshot();
    var engine = engines.get(snapshot.engineReference().slot());
    var oldCarrier = carrier(a).get();
    var guarded = withoutOwnerRecovery(a);
    var rid = new RecordId(7, 21);
    db.begin();
    stageWithRefresh(a, OPERATION.PUT, "preserved", rid);
    stageWithRefresh(a, OPERATION.PUT, null, rid);
    db.commit();
    var sameOwner = new IndexEngineReference(engine.getId(), 1,
        snapshot.engineReference().generation() + 1);
    sameOwner.bindOwner(a.getIdentity());
    var reusedSlot = spy(engine);
    var foreignOwner = new IndexEngineReference(engine.getId(), 1,
        snapshot.engineReference().generation() + 2);
    foreignOwner.bindOwner(b.getIdentity());
    Mockito.doReturn(foreignOwner).when(reusedSlot).getEngineReference();
    var mutations = List.<Runnable>of(
        () -> engines.set(engine.getId(), null),
        () -> engines.set(engine.getId(), reusedSlot),
        () -> publish(a, snapshot.engineIdentifier(), null, a.getIdentity()),
        () -> publish(a, snapshot.engineIdentifier(), snapshot.engineReference(), null),
        () -> publish(a, snapshot.engineIdentifier(), snapshot.engineReference(),
            new RecordId(9, 99)),
        () -> publish(a, -1, null, a.getIdentity()),
        () -> publish(a, snapshot.engineIdentifier(), sameOwner, a.getIdentity()));
    for (var mutation : mutations) {
      db.begin();
      stageWithRefresh(guarded, OPERATION.CLEAR, null, null);
      txBoundary(mutation);
      try {
        assertThatThrownBy(db::commit).isExactlyInstanceOf(StaleIndexEngineException.class);
        assertThat(db.getTransactionInternal().isActive()).isFalse();
        // A recovering dispatch would republish the valid carrier and execute CLEAR.
        if (engines.get(engine.getId()) == engine) {
          assertThat(carrier(a).get()).isNotSameAs(oldCarrier);
        }
      } finally {
        engines.set(engine.getId(), engine);
        carrier(a).set(oldCarrier);
      }
      assertThat(rids(a, "preserved")).containsExactly(rid);
      assertThat(rids(a, null)).containsExactly(rid);
    }
    assertNoOwnerRecovery(guarded);
    assertThat(storage.getStatus().name()).isEqualTo("OPEN");
  }

  /** Publication during CLEAR cannot redirect later key/null writes or either remove path. */
  @Test
  public void publicationAfterValidationDoesNotRedirectBoundDispatch() throws Exception {
    indexes(SchemaClass.INDEX_TYPE.UNIQUE);
    var engines = engines();
    var slot = a.engineSnapshot().engineReference().slot();
    var original = engines.get(slot);
    var observed = spy(original);
    var oldCarrier = carrier(a).get();
    var destination = b.engineSnapshot();
    var guarded = withoutOwnerRecovery(a);
    doAnswer(invocation -> {
      publish(a, destination.engineIdentifier(), destination.engineReference(), b.getIdentity());
      return invocation.callRealMethod();
    }).when(observed).clear(any(), any());
    engines.set(slot, observed);
    var rid = new RecordId(7, 10);
    try {
      db.begin();
      stageWithRefresh(guarded, OPERATION.CLEAR, null, null);
      stageWithRefresh(guarded, OPERATION.PUT, "kept", rid);
      stageWithRefresh(guarded, OPERATION.PUT, null, rid);
      db.commit();
      assertThat(a.getIndexId()).isEqualTo(destination.engineIdentifier());
    } finally {
      carrier(a).set(oldCarrier);
      engines.set(slot, original);
    }
    assertThat(rids(a, "kept")).containsExactly(rid);
    assertThat(rids(a, null)).containsExactly(rid);
    assertThat(rids(b, "kept")).isEmpty();
    assertThat(rids(b, null)).isEmpty();
    // Publish again during the first sorted key write. Both remove shapes must stay on A too.
    doAnswer(invocation -> {
      publish(a, destination.engineIdentifier(), destination.engineReference(), b.getIdentity());
      return invocation.callRealMethod();
    }).when((SingleValueIndexEngine) observed).validatedPut(any(), any(), any(), any());
    engines.set(slot, observed);
    try {
      db.begin();
      stageWithRefresh(guarded, OPERATION.PUT, "0-trigger", rid);
      stageWithRefresh(guarded, OPERATION.REMOVE, "kept", rid);
      stageWithRefresh(guarded, OPERATION.REMOVE, null, null);
      db.commit();
    } finally {
      carrier(a).set(oldCarrier);
      engines.set(slot, original);
    }
    assertThat(rids(a, "0-trigger")).containsExactly(rid);
    assertThat(rids(a, "kept")).isEmpty();
    assertThat(rids(a, null)).isEmpty();
    assertThat(rids(b, "0-trigger")).isEmpty();
    assertNoOwnerRecovery(guarded);
  }

  /** Publication during the first PUT cannot redirect a later multi-value non-null PUT to B. */
  @Test
  public void publicationAfterValidationDoesNotRedirectMultiValueNonNullPut() throws Exception {
    multiValuePublication(OPERATION.PUT, "later");
  }

  /** Publication during the first PUT cannot redirect a later multi-value null-key PUT to B. */
  @Test
  public void publicationAfterValidationDoesNotRedirectMultiValueNullPut() throws Exception {
    multiValuePublication(OPERATION.PUT, null);
  }

  /** A bound RID-specific REMOVE deletes only A's selected RID and preserves both of B's RIDs. */
  @Test
  public void publicationAfterValidationDoesNotRedirectMultiValueRidRemove() throws Exception {
    multiValuePublication(OPERATION.REMOVE, "later");
  }

  /** A bound null-key RID-specific REMOVE preserves A's other RID and both of B's null-key RIDs. */
  @Test
  public void publicationAfterValidationDoesNotRedirectMultiValueNullRidRemove() throws Exception {
    multiValuePublication(OPERATION.REMOVE, null);
  }

  private void multiValuePublication(OPERATION operation, Object key) throws Exception {
    indexes(SchemaClass.INDEX_TYPE.NOTUNIQUE);
    var first = new RecordId(7, 10);
    var second = new RecordId(7, 11);
    db.begin();
    stageWithRefresh(a, OPERATION.PUT, key, second);
    stageWithRefresh(b, OPERATION.PUT, key, second);
    if (operation == OPERATION.REMOVE) {
      // Both indexes contain the selected RID, so a redirected remove mutates B observably.
      stageWithRefresh(a, OPERATION.PUT, key, first);
      stageWithRefresh(b, OPERATION.PUT, key, first);
    }
    db.commit();
    var engines = engines();
    var slot = a.engineSnapshot().engineReference().slot();
    var original = engines.get(slot);
    var observed = spy(original);
    var oldCarrier = carrier(a).get();
    var destination = b.engineSnapshot();
    var guarded = withoutOwnerRecovery(a);
    var publications = new AtomicInteger();
    doAnswer(invocation -> {
      if ("0-trigger".equals(invocation.getArgument(1))) {
        publish(a, destination.engineIdentifier(), destination.engineReference(), b.getIdentity());
        publications.incrementAndGet();
      }
      return invocation.callRealMethod();
    }).when((MultiValueIndexEngine) observed).put(any(), any(), any());
    engines.set(slot, observed);
    try {
      db.begin();
      // Non-null keys are sorted and null keys run last, so publication precedes the tested path.
      stageWithRefresh(guarded, OPERATION.PUT, "0-trigger", first);
      stageWithRefresh(guarded, operation, key, first);
      db.commit();
      assertThat(publications.get()).isEqualTo(1);
      assertThat(a.getIndexId()).isEqualTo(destination.engineIdentifier());
    } finally {
      carrier(a).set(oldCarrier);
      engines.set(slot, original);
    }
    assertThat(rids(a, "0-trigger")).containsExactly(first);
    assertThat(rids(b, "0-trigger")).isEmpty();
    if (operation == OPERATION.PUT) {
      assertThat(rids(a, key)).containsExactlyInAnyOrder(first, second);
      assertThat(rids(b, key)).containsExactly(second);
    } else {
      assertThat(rids(a, key)).containsExactly(second);
      assertThat(rids(b, key)).containsExactlyInAnyOrder(first, second);
    }
    assertNoOwnerRecovery(guarded);
  }

  /** With a writer already waiting, validation and dispatch must retain the caller's reader bit. */
  @Test(timeout = 30_000)
  public void waitingWriterCannotEraseReaderProtectionDuringValidationAndDispatch()
      throws Exception {
    db.activateOnCurrentThread();
    indexes(SchemaClass.INDEX_TYPE.NOTUNIQUE);
    var engines = engines();
    var slot = a.engineSnapshot().engineReference().slot();
    var original = engines.get(slot);
    var observed = spy(original);
    var checks = new AtomicInteger();
    var writer = new Thread(() -> {
      storage.stateLock.writeLock().lock();
      storage.stateLock.writeLock().unlock();
    });
    writer.setDaemon(true);
    doAnswer(invocation -> {
      assertThat(storage.stateLock.isReadLockedByCurrentThread()).isTrue();
      if (writer.isAlive()) {
        checks.incrementAndGet();
      }
      return invocation.callRealMethod();
    }).when(observed).getEngineReference();
    doAnswer(invocation -> {
      assertThat(storage.stateLock.isReadLockedByCurrentThread()).isTrue();
      checks.incrementAndGet();
      return invocation.callRealMethod();
    }).when(observed).clear(any(), any());
    doAnswer(invocation -> {
      assertThat(storage.stateLock.isReadLockedByCurrentThread()).isTrue();
      checks.incrementAndGet();
      return invocation.callRealMethod();
    }).when((MultiValueIndexEngine) observed).put(any(), any(), any());
    engines.set(slot, observed);
    try {
      db.begin();
      stageWithRefresh(a, OPERATION.CLEAR, null, null);
      stageWithRefresh(a, OPERATION.PUT, "new", new RecordId(7, 10));
      stageWithRefresh(a, OPERATION.PUT, null, new RecordId(7, 11));
      txBoundary(() -> {
        writer.start();
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!storage.stateLock.isWriteLocked() && System.nanoTime() < deadline) {
          Thread.onSpinWait();
        }
        assertThat(storage.stateLock.isWriteLocked()).isTrue();
        assertThat(storage.stateLock.isReadLockedByCurrentThread()).isTrue();
      });
      db.commit();
      assertThat(checks.get()).isGreaterThanOrEqualTo(4);
    } finally {
      engines.set(slot, original);
      writer.join(10_000);
    }
    assertThat(writer.isAlive()).isFalse();
    assertThat(rids(a, "new")).containsExactly(new RecordId(7, 10));
    assertThat(rids(a, null)).containsExactly(new RecordId(7, 11));
  }

  /** Schema reconciliation and record apply roll back on stale admission, including eager membership. */
  @Test
  public void schemaCarryApplyRejectionRestoresRegistriesMembershipLifecycleAndProvisionalState()
      throws Exception {
    indexes(SchemaClass.INDEX_TYPE.UNIQUE);
    var member = db.createClass("Member");
    var memberName = db.getCollectionNameById(member.getCollectionIds()[0]);
    var indexManager = db.getSharedContext().getIndexManager();
    indexManager.addCollectionToIndex(db, memberName, "A", false);
    var namesBefore = new HashSet<>(db.getCollectionNames());
    var membership = new HashSet<>(a.getCollections());
    var cell = storage.getIndexLifecycle(a.getIdentity());
    var lifecycle = cell.snapshot();
    var oldCarrier = carrier(a).get();
    var reached = new AtomicInteger();
    db.begin();
    var schema = db.getMetadata().getSchema();
    indexManager.removeCollectionFromIndex(db, memberName, "A");
    schema.dropClass("Member");
    var created = schema.createClass("Provisional");
    created.createProperty("name", PropertyType.STRING);
    created.createIndex("Provisional.name", SchemaClass.INDEX_TYPE.NOTUNIQUE, "name");
    var provisionalId = created.getCollectionIds()[0];
    assertThat(provisionalId).isLessThan(-1);
    var deferred = (IndexAbstract) indexManager.getIndex(db, "Provisional.name");
    assertThat(deferred).isNotNull();
    var row = db.newEntity("Provisional");
    row.setProperty("name", "undurable");
    var state = db.getTxSchemaState();
    stageWithRefresh(a, OPERATION.CLEAR, null, null);
    txBoundary(() -> {
      assertThat(storage.stateLock.isWriteLockedByCurrentThread()).isTrue();
      assertThat(a.getCollections()).doesNotContain(memberName);
      assertThat(state.getResolvedCollectionId(provisionalId)).isGreaterThanOrEqualTo(0);
      assertThat(row.getIdentity().isPersistent()).isTrue();
      assertThat(storage.readRecord(
          (com.jetbrains.youtrackdb.internal.core.id.RecordIdInternal) row.getIdentity(),
          db.getActiveTransaction().getAtomicOperation())).isInstanceOf(RawBuffer.class);
      reached.incrementAndGet();
      publish(a, -1, null, a.getIdentity());
    });
    try {
      assertThatThrownBy(db::commit).isExactlyInstanceOf(StaleIndexEngineException.class);
    } finally {
      carrier(a).set(oldCarrier);
    }
    assertThat(reached.get()).isEqualTo(1);
    assertThat(new HashSet<>(db.getCollectionNames())).isEqualTo(namesBefore);
    assertThat(a.getCollections()).containsExactlyInAnyOrderElementsOf(membership);
    assertThat(indexManager.getIndex("A")).isSameAs(a);
    assertThat(indexManager.getIndex("Provisional.name")).isNull();
    assertThat(storage.loadIndexEngine("Provisional.name")).isEqualTo(-1);
    assertThat(storage.getIndexLifecycle(a.getIdentity())).isSameAs(cell);
    assertThat(cell.snapshot()).isEqualTo(lifecycle);
    assertThat(storage.getIndexLifecycle(deferred.getIdentity())).isNull();
    assertThat(db.getTxSchemaState()).isNull();
    assertThat(db.getTransactionInternal().isActive()).isFalse();
    assertThat(storage.getCollectionIdByName(state.getProvisionalCollectionName(provisionalId)))
        .isEqualTo(-1);
    assertThat(db.getMetadata().getSchema().getClass("Member")).isNotNull();
    assertThat(db.getMetadata().getSchema().getClass("Provisional")).isNull();
    db.begin();
    var later = db.getMetadata().getSchema().createClass("AfterRejection");
    assertThat(later.getCollectionIds()[0]).isEqualTo(provisionalId);
    db.commit();
    for (var id : db.getMetadata().getSchema().getClass("AfterRejection").getCollectionIds()) {
      assertThat(id).isGreaterThanOrEqualTo(0);
    }
    assertThat(storage.getStatus().name()).isEqualTo("OPEN");
  }

  private static IndexAbstract withoutOwnerRecovery(IndexAbstract index) {
    return Mockito.mock(index.getClass(), Mockito.withSettings().spiedInstance(index)
        .defaultAnswer(invocation -> {
          if (invocation.getMethod().getName().startsWith("resolveOwnedEngine")) {
            throw new AssertionError("Apply must not recover an owner");
          }
          return invocation.callRealMethod();
        }));
  }

  private static void assertNoOwnerRecovery(IndexAbstract index) {
    assertThat(Mockito.mockingDetails(index).getInvocations()).noneMatch(
        invocation -> invocation.getMethod().getName().startsWith("resolveOwnedEngine"));
  }

  private void stageWithRefresh(IndexAbstract index, OPERATION operation, Object key, RID rid) {
    db.getActiveTransaction().addIndexEntry(index, index.getName(), operation, key, rid);
  }

  private List<RID> rids(IndexAbstract index, Object key) {
    return db.computeInTx(tx -> index.getRids(db, key).toList());
  }

  private void txBoundary(Runnable mutation) {
    // Serialization operations run after all record apply and engine selection, before index apply.
    db.getActiveTransaction().getRecordSerializationContext()
        .push((operation, ignored) -> mutation.run());
  }

  @SuppressWarnings("unchecked")
  private List<BaseIndexEngine> engines() throws Exception {
    var field = AbstractStorage.class.getDeclaredField("indexEngines");
    field.setAccessible(true);
    return (List<BaseIndexEngine>) field.get(storage);
  }

  @SuppressWarnings("unchecked")
  private Map<Object, Object> snapshotMap(String name) throws Exception {
    var field = AbstractStorage.class.getDeclaredField(name);
    field.setAccessible(true);
    return new HashMap<>((Map<Object, Object>) field.get(storage));
  }

  @SuppressWarnings("unchecked")
  private static AtomicReference<Object> carrier(IndexAbstract index) {
    try {
      var field = IndexAbstract.class.getDeclaredField("handleState");
      field.setAccessible(true);
      return (AtomicReference<Object>) field.get(index);
    } catch (ReflectiveOperationException exception) {
      throw new AssertionError(exception);
    }
  }

  private static void publish(IndexAbstract index, int id, IndexEngineReference reference,
      RID owner) {
    try {
      var state = carrier(index);
      var constructor = state.get().getClass().getDeclaredConstructor(int.class,
          IndexEngineReference.class, RID.class, IndexLifecycleCell.class);
      constructor.setAccessible(true);
      state.set(constructor.newInstance(id, reference, owner, null));
    } catch (InvocationTargetException exception) {
      throw new AssertionError(exception.getCause());
    } catch (ReflectiveOperationException exception) {
      throw new AssertionError(exception);
    }
  }
}
