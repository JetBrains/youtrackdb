package com.jetbrains.youtrackdb.internal.core.storage.impl.local;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import com.jetbrains.youtrackdb.api.DatabaseType;
import com.jetbrains.youtrackdb.api.exception.HighLevelException;
import com.jetbrains.youtrackdb.internal.DbTestBase;
import com.jetbrains.youtrackdb.internal.common.concur.NeedRetryException;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.exception.IndexBuildOwnerRejectedException;
import com.jetbrains.youtrackdb.internal.core.exception.StaleIndexEngineException;
import com.jetbrains.youtrackdb.internal.core.index.IndexAbstract;
import com.jetbrains.youtrackdb.internal.core.index.IndexAbstract.BuildIdentity;
import com.jetbrains.youtrackdb.internal.core.index.engine.BaseIndexEngine;
import com.jetbrains.youtrackdb.internal.core.index.engine.IndexEngineReference;
import com.jetbrains.youtrackdb.internal.core.index.engine.V1IndexEngine;
import com.jetbrains.youtrackdb.internal.core.index.lifecycle.IndexBuildState;
import com.jetbrains.youtrackdb.internal.core.index.lifecycle.IndexLifecycle;
import com.jetbrains.youtrackdb.internal.core.index.lifecycle.IndexLifecycleCell;
import com.jetbrains.youtrackdb.internal.core.index.lifecycle.IndexLifecycleRegistry;
import com.jetbrains.youtrackdb.internal.core.index.lifecycle.IndexLifecycleSnapshot;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass;
import com.jetbrains.youtrackdb.internal.core.storage.StorageCollection;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.StorageLineageIdentity;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation.CommitResult;
import java.io.IOException;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** Exercises builder admission with real atomic operations and observed engine writes. */
public class IndexBuildAdmissionTest {

  private static final String CHUNK_KEY = "chunk";
  private final String dbName = "builder-admission-" + UUID.randomUUID();
  private YouTrackDBImpl manager;
  private DatabaseSessionEmbedded db;
  private AbstractStorage storage;
  private StorageCollection collection;
  private IndexAbstract index;
  private IndexAbstract replacement;
  private V1IndexEngine oldEngine;
  private V1IndexEngine newEngine;
  private RID seed;
  private IndexLifecycleSnapshot initial;
  private BuildIdentity expected;
  private Set<IndexLifecycle> permitted;
  private AtomicReference<Object> carrier;
  private Object originalCarrier;
  private final AtomicReference<CommitResult> chunkResult = new AtomicReference<>();

  @Before
  public void setUp() throws Exception {
    var testEnv = System.getProperty("youtrackdb.test.env", "memory");
    var dbType =
        List.of("ci", "release").contains(testEnv) ? DatabaseType.DISK : DatabaseType.MEMORY;
    manager = DbTestBase.createYTDBManagerAndDb(dbName, dbType, getClass());
    db = manager.open(dbName, "admin", DbTestBase.ADMIN_PASSWORD);
    storage = (AbstractStorage) db.getStorage();

    var cls = db.createClass("Builder");
    cls.createProperty("a", PropertyType.STRING);
    cls.createProperty("b", PropertyType.STRING);
    cls.createIndex("A", SchemaClass.INDEX_TYPE.NOTUNIQUE, "a");
    cls.createIndex("B", SchemaClass.INDEX_TYPE.NOTUNIQUE, "b");
    var indexManager = db.getSharedContext().getIndexManager();
    index = (IndexAbstract) indexManager.getIndex("A");
    replacement = (IndexAbstract) indexManager.getIndex("B");
    seed = db.computeInTx(tx -> {
      var row = tx.newEntity("Builder");
      row.setProperty("a", "old-seed");
      row.setProperty("b", "new-seed");
      return row.getIdentity();
    });
    var collections =
        IndexBuildAdmissionTest.<StorageCollection>storageList(storage, "collections");
    collection = collections.get(seed.getCollectionId());
    carrier = carrier(index);
    originalCarrier = carrier.get();
    initial = cell(index).snapshot();
    expected = new BuildIdentity(index.getIdentity(), initial.buildState().buildIncarnation());
    permitted = Set.of(initial.lifecycle());
    oldEngine = observeEngine(index);
    newEngine = observeEngine(replacement);
  }

  @After
  public void tearDown() {
    if (manager == null) {
      return;
    }
    try {
      if (db != null) {
        db.close();
      }
    } finally {
      try {
        manager.drop(dbName);
      } finally {
        manager.close();
      }
    }
  }

  @Test
  public void changedDescriptorRejectsBeforeEitherEngineReceivesAPut() throws Exception {
    // Preserve a valid registration and match the incarnation so only the descriptor differs.
    var replacementCell = cell(replacement);
    var snapshot = replacementCell.snapshot();
    assertThat(snapshot.lifecycle()).isEqualTo(initial.lifecycle());
    updateBuild(replacementCell, snapshot, expected.buildIncarnation(),
        snapshot.buildState().completedUnits());

    carrier.set(carrier(replacement).get());
    try {
      assertOwnerRejected();
    } finally {
      carrier.set(originalCarrier);
    }
    assertSeedsUnchangedAndLaterCommitSucceeds();
  }

  @Test
  public void changedIncarnationRejectsWithSameDescriptorAndState() {
    updateBuild(cell(index), initial, UUID.randomUUID(), initial.buildState().completedUnits());
    assertOwnerRejected();
    assertSeedsUnchangedAndLaterCommitSucceeds();
  }

  @Test
  public void missingOwnerRejectsWhenBothCarrierAndRegistryLackACell() throws Exception {
    publishWithCell(null);
    storage.removeIndexLifecycle(index.getIdentity());
    try {
      assertOwnerRejected();
    } finally {
      restoreOwner();
    }
    assertSeedsUnchangedAndLaterCommitSucceeds();
  }

  @Test
  public void retiredRegisteredCellRejectsWithUnchangedEngine() throws Exception {
    var retired = cell(index);
    var retire = IndexLifecycleCell.class.getDeclaredMethod("retire");
    retire.setAccessible(true);
    retire.invoke(retired);
    assertThat(cell(index)).isSameAs(retired);
    try {
      assertOwnerRejected();
    } finally {
      restoreOwner();
    }
    assertSeedsUnchangedAndLaterCommitSucceeds();
  }

  @Test
  public void unmappedCellRejectsEvenThoughItsSnapshotStillExists() throws Exception {
    var unmapped = cell(index);
    storage.removeIndexLifecycle(index.getIdentity());
    assertThat(unmapped.snapshot()).isSameAs(initial);
    try {
      assertOwnerRejected();
    } finally {
      restoreOwner();
    }
    assertSeedsUnchangedAndLaterCommitSucceeds();
  }

  @Test
  public void lifecyclePublishedAfterUnmappingDoesNotAdmitTheBuild() throws Exception {
    var unmapped = cell(index);
    permitted = Set.of(IndexLifecycle.MAINTAINED);
    updateBuild(unmapped, initial, IndexLifecycle.EXISTS, expected.buildIncarnation(),
        initial.buildState().completedUnits());
    var exists = unmapped.snapshot();
    var descriptor = index.getIdentity();
    var registryField = AbstractStorage.class.getDeclaredField("indexLifecycleRegistry");
    registryField.setAccessible(true);
    var registry = (IndexLifecycleRegistry) registryField.get(storage);
    var lineageField = IndexLifecycleRegistry.class.getDeclaredField("currentLineage");
    lineageField.setAccessible(true);
    @SuppressWarnings("unchecked")
    var currentLineage = (Supplier<StorageLineageIdentity>) lineageField.get(registry);

    // The registry asks for the lineage after reading the registration. Unmap the cell
    // there and publish the qualifying state before the lookup returns its captured cell.
    Supplier<StorageLineageIdentity> unmapAndPublish = () -> {
      storage.removeIndexLifecycle(descriptor);
      updateBuild(unmapped, exists, IndexLifecycle.MAINTAINED, expected.buildIncarnation(),
          exists.buildState().completedUnits());
      return currentLineage.get();
    };
    lineageField.set(registry, unmapAndPublish);
    try {
      assertOwnerRejected();
      assertThat(unmapped.snapshot().lifecycle()).isEqualTo(IndexLifecycle.MAINTAINED);
      assertThat(storage.getIndexLifecycle(descriptor)).isNull();
    } finally {
      lineageField.set(registry, currentLineage);
      restoreOwner();
    }
    assertSeedsUnchangedAndLaterCommitSucceeds();
  }

  @Test
  public void differentRegisteredCellRejectsWithMatchingBuildState() throws Exception {
    var descriptor = index.getIdentity();
    var original = cell(index);
    storage.removeIndexLifecycle(descriptor);
    try {
      var registered = storage.publishInitialIndexLifecycle(descriptor, initial);
      assertThat(registered).isNotSameAs(original);
      assertThat(original.snapshot()).isSameAs(registered.snapshot());
      assertOwnerRejected();
    } finally {
      restoreOwner();
    }
    assertSeedsUnchangedAndLaterCommitSucceeds();
  }

  @Test
  public void stateOutsidePermittedSetRejectsWithMatchingIdentity() {
    var otherStates = EnumSet.allOf(IndexLifecycle.class);
    otherStates.remove(initial.lifecycle());
    permitted = otherStates;
    assertOwnerRejected();
    assertSeedsUnchangedAndLaterCommitSucceeds();
  }

  @Test
  public void replacementGenerationIsRetryableWithMatchingBuildOwner() {
    var reference = oldEngine.getEngineReference();
    var newer = new IndexEngineReference(reference.slot(), reference.apiVersion(),
        reference.generation() + 1);
    newer.bindOwner(index.getIdentity());
    doReturn(newer).when(oldEngine).getEngineReference();
    try {
      assertEngineRejected();
    } finally {
      doReturn(reference).when(oldEngine).getEngineReference();
    }
    assertSeedsUnchangedAndLaterCommitSucceeds();
  }

  @Test
  public void differentEngineReferenceWithEqualFieldsIsRetryable() {
    var reference = oldEngine.getEngineReference();
    var copy = new IndexEngineReference(reference.slot(), reference.apiVersion(),
        reference.generation());
    copy.bindOwner(reference.ownerDescriptorIdentity());
    doReturn(copy).when(oldEngine).getEngineReference();
    try {
      assertEngineRejected();
    } finally {
      doReturn(reference).when(oldEngine).getEngineReference();
    }
    assertSeedsUnchangedAndLaterCommitSucceeds();
  }

  @Test
  public void wrongReportedEngineSlotWithMatchingReferenceIsRetryable() {
    var slot = oldEngine.getEngineReference().slot();
    doReturn(slot + 1).when(oldEngine).getId();
    try {
      assertEngineRejected();
    } finally {
      doReturn(slot).when(oldEngine).getId();
    }
    assertSeedsUnchangedAndLaterCommitSucceeds();
  }

  @Test
  public void progressChangeWithSameIdentityAndStateAdmitsTheWrite() throws IOException {
    updateBuild(cell(index), initial, expected.buildIncarnation(),
        initial.buildState().completedUnits() + 1);
    runChunk(() -> {
    });
    assertThat(chunkResult.get()).isEqualTo(CommitResult.APPLIED);
    assertThat(rids(index, CHUNK_KEY)).containsExactly(seed);
    verify(oldEngine).put(any(), eq(CHUNK_KEY), eq(seed));
    verify(newEngine, never()).put(any(), any(), any());
  }

  @Test
  public void matchingIdentityLocksAndWritesToBindingEvenAfterHandleChanges() throws Exception {
    var changedCarrier = carrier(replacement).get();
    try {
      runChunk(() -> carrier.set(changedCarrier));
    } finally {
      carrier.set(originalCarrier);
    }
    var order = inOrder(oldEngine);
    order.verify(oldEngine).acquireAtomicExclusiveLock(any());
    order.verify(oldEngine).put(any(), eq(CHUNK_KEY), eq(seed));
    verify(newEngine, never()).acquireAtomicExclusiveLock(any());
    verify(newEngine, never()).put(any(), any(), any());
    assertThat(rids(index, CHUNK_KEY)).containsExactly(seed);
    assertThat(rids(replacement, CHUNK_KEY)).isEmpty();
  }

  private void runChunk(Runnable afterBinding) throws IOException {
    storage.stateLock.readLock().lock();
    try {
      storage.getAtomicOperationsManager().executeInsideAtomicOperation(operation -> {
        collection.acquireAtomicExclusiveLock(operation);
        // Observe completion even when admission stops the operation before any engine write.
        operation.registerCommitResult(1, (fileId, result) -> chunkResult.set(result));
        var engine = index.bindForBuildWithStateLock(storage, expected, permitted);
        afterBinding.run();
        engine.acquireAtomicExclusiveLock(operation);
        storage.putRidIndexEntry(engine, CHUNK_KEY, seed, operation);
      });
    } finally {
      storage.stateLock.readLock().unlock();
    }
  }

  private void assertOwnerRejected() {
    var error = catchThrowable(() -> runChunk(() -> {
    }));
    assertThat(error).isExactlyInstanceOf(IndexBuildOwnerRejectedException.class)
        .isInstanceOf(HighLevelException.class)
        .isNotInstanceOf(NeedRetryException.class);
    assertRolledBackWithoutEngineWrites();
  }

  private void assertEngineRejected() {
    var error = catchThrowable(() -> runChunk(() -> {
    }));
    assertThat(error).isExactlyInstanceOf(StaleIndexEngineException.class)
        .isInstanceOf(NeedRetryException.class)
        .isInstanceOf(HighLevelException.class);
    assertThat(((StaleIndexEngineException) error).getDbName()).isEqualTo(dbName);
    assertRolledBackWithoutEngineWrites();
  }

  private void assertRolledBackWithoutEngineWrites() {
    assertThat(chunkResult.get()).isEqualTo(CommitResult.ROLLED_BACK);
    for (var engine : List.of(oldEngine, newEngine)) {
      verify(engine, never()).acquireAtomicExclusiveLock(any());
      verify(engine, never()).put(any(), any(), any());
    }
  }

  private void assertSeedsUnchangedAndLaterCommitSucceeds() {
    assertThat(storage.isInError()).isFalse();
    assertThat(rids(index, "old-seed")).containsExactly(seed);
    assertThat(rids(replacement, "new-seed")).containsExactly(seed);
    assertThat(rids(index, CHUNK_KEY)).isEmpty();
    assertThat(rids(replacement, CHUNK_KEY)).isEmpty();

    db.executeInTx(tx -> tx.loadEntity(seed).setProperty("a", "later"));
    assertThat(rids(index, "later")).containsExactly(seed);
  }

  private List<RID> rids(IndexAbstract handle, String key) {
    return db.computeInTx(tx -> handle.getRids(db, key).toList());
  }

  private IndexLifecycleCell cell(IndexAbstract handle) {
    return storage.getIndexLifecycle(handle.getIdentity());
  }

  private static void updateBuild(IndexLifecycleCell cell, IndexLifecycleSnapshot prior,
      UUID incarnation, long completedUnits) {
    updateBuild(cell, prior, prior.lifecycle(), incarnation, completedUnits);
  }

  private static void updateBuild(IndexLifecycleCell cell, IndexLifecycleSnapshot prior,
      IndexLifecycle lifecycle, UUID incarnation, long completedUnits) {
    var state = prior.buildState();
    var next = new IndexBuildState(state.formatVersion(), state.descriptorIdentity(),
        lifecycle, incarnation, state.ownerEpoch(), state.completionCut(), completedUnits,
        state.suspended(), state.failure(), state.failureMessage());
    assertThat(
        cell.compareAndSet(prior, new IndexLifecycleSnapshot(next, prior.recordVersion() + 1)))
        .isTrue();
  }

  private V1IndexEngine observeEngine(IndexAbstract handle) throws Exception {
    var engines = IndexBuildAdmissionTest.<BaseIndexEngine>storageList(storage, "indexEngines");
    var slot = handle.engineSnapshot().engineReference().slot();
    var observed = (V1IndexEngine) spy(engines.get(slot));
    engines.set(slot, observed);
    return observed;
  }

  @SuppressWarnings("unchecked")
  private static <T> List<T> storageList(AbstractStorage storage, String fieldName)
      throws Exception {
    var field = AbstractStorage.class.getDeclaredField(fieldName);
    field.setAccessible(true);
    return (List<T>) field.get(storage);
  }

  @SuppressWarnings("unchecked")
  private static AtomicReference<Object> carrier(IndexAbstract index) throws Exception {
    var field = IndexAbstract.class.getDeclaredField("handleState");
    field.setAccessible(true);
    return (AtomicReference<Object>) field.get(index);
  }

  private void restoreOwner() throws Exception {
    storage.removeIndexLifecycle(index.getIdentity());
    publishWithCell(storage.publishInitialIndexLifecycle(index.getIdentity(), initial));
  }

  private void publishWithCell(IndexLifecycleCell lifecycleCell) throws Exception {
    var constructor = originalCarrier.getClass().getDeclaredConstructor(int.class,
        IndexEngineReference.class, RID.class, IndexLifecycleCell.class);
    constructor.setAccessible(true);
    var engine = index.engineSnapshot();
    carrier.set(constructor.newInstance(
        engine.engineIdentifier(), engine.engineReference(), index.getIdentity(), lifecycleCell));
  }
}
