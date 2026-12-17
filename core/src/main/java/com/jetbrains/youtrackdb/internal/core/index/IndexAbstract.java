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
package com.jetbrains.youtrackdb.internal.core.index;

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.api.exception.RecordDuplicatedException;
import com.jetbrains.youtrackdb.api.exception.RecordNotFoundException;
import com.jetbrains.youtrackdb.internal.common.concur.lock.OneEntryPerKeyLockManager;
import com.jetbrains.youtrackdb.internal.common.concur.lock.PartitionedLockManager;
import com.jetbrains.youtrackdb.internal.common.listener.ProgressListener;
import com.jetbrains.youtrackdb.internal.common.log.LogManager;
import com.jetbrains.youtrackdb.internal.common.util.RawPair;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.record.record.Entity;
import com.jetbrains.youtrackdb.internal.core.db.record.record.Identifiable;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.exception.BaseException;
import com.jetbrains.youtrackdb.internal.core.exception.CommandExecutionException;
import com.jetbrains.youtrackdb.internal.core.exception.ConfigurationException;
import com.jetbrains.youtrackdb.internal.core.exception.IndexBuildOwnerRejectedException;
import com.jetbrains.youtrackdb.internal.core.exception.InvalidIndexEngineIdException;
import com.jetbrains.youtrackdb.internal.core.exception.StaleIndexEngineException;
import com.jetbrains.youtrackdb.internal.core.id.ChangeableIdentity;
import com.jetbrains.youtrackdb.internal.core.id.IdentityChangeListener;
import com.jetbrains.youtrackdb.internal.core.id.RecordIdInternal;
import com.jetbrains.youtrackdb.internal.core.index.comparator.AlwaysGreaterKey;
import com.jetbrains.youtrackdb.internal.core.index.comparator.AlwaysLessKey;
import com.jetbrains.youtrackdb.internal.core.index.engine.BaseIndexEngine;
import com.jetbrains.youtrackdb.internal.core.index.engine.EquiDepthHistogram;
import com.jetbrains.youtrackdb.internal.core.index.engine.HistogramSnapshot;
import com.jetbrains.youtrackdb.internal.core.index.engine.IndexEngineReference;
import com.jetbrains.youtrackdb.internal.core.index.engine.IndexStatistics;
import com.jetbrains.youtrackdb.internal.core.index.engine.v1.BTreeIndexEngine;
import com.jetbrains.youtrackdb.internal.core.index.lifecycle.IndexBuildState;
import com.jetbrains.youtrackdb.internal.core.index.lifecycle.IndexLifecycle;
import com.jetbrains.youtrackdb.internal.core.index.lifecycle.IndexLifecycleCell;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal;
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityHelper;
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl;
import com.jetbrains.youtrackdb.internal.core.storage.Storage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransaction;
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransactionImpl;
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransactionIndexChanges.OPERATION;
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransactionIndexChangesPerKey;
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransactionIndexChangesPerKey.TransactionIndexEntry;
import com.jetbrains.youtrackdb.internal.core.tx.Transaction;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.stream.Stream;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/**
 * Handles indexing when records change. The underlying lock manager for keys can be the
 * {@link PartitionedLockManager}, the default one, or the {@link OneEntryPerKeyLockManager} in case
 * of distributed. This is to avoid deadlock situation between nodes where keys have the same hash
 * code.
 */
public abstract class IndexAbstract implements Index {

  private static final AlwaysLessKey ALWAYS_LESS_KEY = new AlwaysLessKey();
  private static final AlwaysGreaterKey ALWAYS_GREATER_KEY = new AlwaysGreaterKey();

  private static final String CONFIG_COLLECTIONS = "collections";

  private final AtomicBoolean keyShorteningWarned = new AtomicBoolean();

  @Nonnull
  protected final AbstractStorage storage;
  @Nonnull
  private final ReentrantReadWriteLock rwLock = new ReentrantReadWriteLock();

  @Nonnull
  private final AtomicReference<IndexHandleState> handleState =
      new AtomicReference<>(IndexHandleState.EMPTY);
  @Nonnull
  private final IdentityChangeListener identityChangeListener = new DescriptorIdentityListener();
  @Nonnull
  private final AtomicReference<ChangeableIdentity> identitySubscription = new AtomicReference<>();

  @Nonnull
  protected Set<String> collectionsToIndex = new HashSet<>();
  // Volatile: the class-rename re-association swaps this reference on a LIVE, already
  // published index (installReassociatedMetadataAtCommit), and getName()/getDefinition()/
  // getMetadata() read it lock-free — without volatile those readers have no happens-before edge
  // to the write-locked swap and could observe IndexMetadata's non-final fields (version,
  // metadata) stale through a racing read of the new reference.
  @Nullable protected volatile IndexMetadata im;

  public IndexAbstract(@Nullable RID identity,
      @Nonnull FrontendTransactionImpl transaction, @Nonnull final Storage storage) {
    acquireExclusiveLock();
    try {
      if (identity == null || !identity.isPersistent()) {
        throw new IllegalStateException(
            "RID passed to index is not persistent and can not be used to load metadata");
      }
      handleState.set(new IndexHandleState(-1, null, immutableIdentity(identity), null));
      this.storage = (AbstractStorage) storage;

      load(transaction);
    } finally {
      releaseExclusiveLock();
    }
  }

  public IndexAbstract(@Nonnull final Storage storage) {
    acquireExclusiveLock();
    try {
      this.storage = (AbstractStorage) storage;
    } finally {
      releaseExclusiveLock();
    }
  }

  public static IndexMetadata loadMetadataFromMap(Transaction transaction,
      final Map<String, ?> config) {
    return loadMetadataInternal(transaction,
        config,
        (String) config.get(CONFIG_TYPE),
        (String) config.get(ALGORITHM));
  }

  public static IndexMetadata loadMetadataInternal(
      Transaction transaction, final Map<String, ?> config,
      final String type,
      final String algorithm) {
    final var indexName = (String) config.get(CONFIG_NAME);

    @SuppressWarnings("unchecked")
    final var indexDefinitionEntity = (Map<String, Object>) config.get(
        INDEX_DEFINITION);
    IndexDefinition loadedIndexDefinition = null;
    if (indexDefinitionEntity != null) {
      try {
        final var indexDefClassName = (String) config.get(INDEX_DEFINITION_CLASS);
        final var indexDefClass = Class.forName(indexDefClassName);
        loadedIndexDefinition =
            (IndexDefinition) indexDefClass.getDeclaredConstructor().newInstance();
        loadedIndexDefinition.fromMap(indexDefinitionEntity);

      } catch (final ClassNotFoundException
          | IllegalAccessException
          | InstantiationException
          | InvocationTargetException
          | NoSuchMethodException e) {
        throw BaseException.wrapException(
            new IndexException(transaction.getDatabaseSession(),
                "Error during deserialization of index definition"),
            e,
            transaction.getDatabaseSession());
      }
    }

    @SuppressWarnings("unchecked")
    var collections = (Set<String>) config.get(CONFIG_COLLECTIONS);
    final var indexVersion =
        config.get(INDEX_VERSION) == null
            ? 1
            : (Integer) config.get(INDEX_VERSION);

    @SuppressWarnings("unchecked")
    var metadataEntity = (Map<String, Object>) config.get(METADATA);
    IndexMetadataValidator.validate(metadataEntity);
    return new IndexMetadata(
        indexName,
        loadedIndexDefinition,
        collections,
        type,
        algorithm,
        indexVersion, metadataEntity);
  }

  /**
   * Creates the index.
   */
  @Override
  public Index create(
      FrontendTransaction transaction, final IndexMetadata indexMetadata) {
    acquireExclusiveLock();
    try {
      this.im = indexMetadata;

      var collectionsToIndex = indexMetadata.getCollectionsToIndex();
      if (collectionsToIndex != null) {
        this.collectionsToIndex = new HashSet<>(collectionsToIndex);
      } else {
        this.collectionsToIndex = new HashSet<>();
      }

      Map<String, String> engineProperties = new HashMap<>();
      indexMetadata.setVersion(im.getVersion());
      final var engineIdentifier = storage.addIndexEngine(indexMetadata, engineProperties);
      assert engineIdentifier >= 0;
      publishEngine(engineIdentifier);

      onIndexEngineChange(transaction.getDatabaseSession(), state());

      save(transaction);
      attachDescriptorIdentityLocked();
    } catch (Exception e) {
      LogManager.instance().error(this, "Exception during index '%s' creation", e, im.getName());
      // index is created inside of storage
      if (state().hasEngine()) {
        doDelete(transaction);
      }
      throw BaseException.wrapException(
          new IndexException(transaction.getDatabaseSession(),
              "Cannot create the index '" + im.getName() + "'"),
          e,
          transaction.getDatabaseSession());
    } finally {
      releaseExclusiveLock();
    }

    return this;
  }

  @Override
  public void markDeferred(final IndexMetadata indexMetadata) {
    acquireExclusiveLock();
    try {
      // A transaction-deferred create records the definition without an engine. The carrier keeps
      // its engine identifier at minus one until commit builds and registers the engine. Value
      // lookups and size return empty results for this never-built shape. Other engine-backed reads
      // remain unsupported until commit publishes the engine-bearing carrier.
      this.im = indexMetadata;
      var deferredCollections = indexMetadata.getCollectionsToIndex();
      this.collectionsToIndex =
          deferredCollections != null ? new HashSet<>(deferredCollections) : new HashSet<>();
    } finally {
      releaseExclusiveLock();
    }
  }

  /**
   * Writes this deferred (transaction-created) handle's metadata record into the commit transaction,
   * so the record joins the commit working set before it is gathered. The commit-window counterpart
   * of the {@link #save(FrontendTransaction)} the non-transactional {@link #create} path runs, kept
   * package-visible so {@link IndexManagerEmbedded} can persist the index entity for a tx-created
   * index without going through the {@code stateLock}-taking {@code create} path. Called by the index
   * manager at commit, before the working set is gathered and before the engine is built (the record
   * carries only metadata, no engine dependency); {@link #buildEngineAtCommit} builds the engine
   * after the record apply has assigned persistent RIDs.
   */
  void saveRecordAtCommit(final FrontendTransaction transaction) {
    acquireExclusiveLock();
    try {
      save(transaction);
    } finally {
      releaseExclusiveLock();
    }
  }

  /** Links the descriptor to its lifecycle record before the atomic record apply. */
  void linkLifecycleRecordAtCommit(FrontendTransaction transaction, RID lifecycleIdentity) {
    var descriptor = transaction.loadEntity(state().descriptorIdentity());
    var existing = descriptor.getLink(Index.LIFECYCLE_RECORD);
    if (existing != null) {
      throw new IllegalStateException("Index descriptor already has a lifecycle record link");
    }
    descriptor.setLink(Index.LIFECYCLE_RECORD, lifecycleIdentity);
  }

  /**
   * Builds the replacement {@link IndexMetadata} of the commit-only class-rename re-association: a private
   * copy of this index's metadata whose definition (recursing composites) carries
   * {@code newClassName}. The copy's definition is rebuilt through the same reflective
   * {@code toMap}/{@code fromMap} round trip the loader uses, so no reader-visible object is
   * mutated — the shared definition stays untouched until the commit publishes the replacement
   * wholesale, which is what keeps lock-free readers from ever seeing a torn {@code className}.
   */
  IndexMetadata buildClassReassociatedMetadata(
      final DatabaseSessionEmbedded session, final String newClassName) {
    acquireSharedLock();
    try {
      final var definition = im.getIndexDefinition();
      IndexDefinition replacementDefinition = null;
      if (definition != null) {
        try {
          replacementDefinition =
              definition.getClass().getDeclaredConstructor().newInstance();
          replacementDefinition.fromMap(definition.toMap(session));
        } catch (final ReflectiveOperationException e) {
          throw BaseException.wrapException(
              new IndexException(session,
                  "Error while re-associating index '" + im.getName()
                      + "' with renamed class '" + newClassName + "'"),
              e, session);
        }
        replacementDefinition.setClassName(newClassName);
      }
      return new IndexMetadata(
          im.getName(),
          replacementDefinition,
          new HashSet<>(collectionsToIndex),
          im.getType(),
          im.getAlgorithm(),
          im.getVersion(),
          im.getMetadata());
    } finally {
      releaseSharedLock();
    }
  }

  /**
   * Writes this committed index's metadata record from the given replacement metadata into the
   * commit transaction (the durable half of the class-rename re-association, run in the enroll
   * phase so the record joins the working set). The in-memory metadata is NOT touched here — a
   * failed commit's record write reverts with the rolled-back atomic operation and there is then
   * nothing in memory to undo; the in-memory swap happens in the publish phase
   * ({@link #installReassociatedMetadataAtCommit}) only after {@code commitChanges} succeeded.
   */
  void reassociateClassRecordAtCommit(
      final FrontendTransaction transaction, final IndexMetadata replacement) {
    acquireExclusiveLock();
    try {
      saveFrom(replacement, transaction);
    } finally {
      releaseExclusiveLock();
    }
  }

  /**
   * Installs the replacement metadata built by {@link #buildClassReassociatedMetadata} — the
   * in-memory half of the rename re-association, run in the publish phase after the records are
   * durable. A single reference swap of a never-shared, fully-built object: readers observe
   * either the old metadata (old class name, fully consistent) or the new one, never a torn mix.
   */
  void installReassociatedMetadataAtCommit(final IndexMetadata replacement) {
    acquireExclusiveLock();
    try {
      this.im = replacement;
    } finally {
      releaseExclusiveLock();
    }
  }

  /**
   * Re-associates a transaction-private DEFERRED handle's definition with a same-transaction class
   * rename, in place: the handle is reachable only by the owning transaction — no concurrent
   * reader exists to observe the write, so no replacement copy is needed. Called EAGERLY from
   * {@link IndexOverlay#recordClassRenamed} at each rename event, which is what keeps a handle
   * created at a mid-chain name (or under a recycled name, or across a swap-shaped rename)
   * attached to the right class: at the moment a rename runs, exactly the handles naming the old
   * name belong to the class being renamed.
   */
  void reassociateDeferredClassName(
      final String oldClassName, final String newClassName) {
    acquireExclusiveLock();
    try {
      final var definition = im == null ? null : im.getIndexDefinition();
      if (definition != null && oldClassName.equals(definition.getClassName())) {
        definition.setClassName(newClassName);
      }
    } finally {
      releaseExclusiveLock();
    }
  }

  /**
   * Adds a collection to this committed index's in-memory membership and re-writes its metadata
   * record into the commit transaction (the commit-time membership persistence, run in the enroll
   * phase so the record joins the working set). No emptiness check and no {@code stateLock} — the
   * caller holds the index-manager write lock and {@code stateLock.writeLock()} in the commit window.
   * The mutation is eager (mirroring how {@link IndexManagerEmbedded#enrollReconciledIndexRecords}
   * enrolls other index records before {@code commitChanges}) and reverted on a failed commit through
   * {@link #removeCollectionInMemoryAtCommit}. Returns {@code true} when the collection was actually
   * added, so the caller can record it for the failure-path revert.
   */
  boolean addCollectionRecordAtCommit(
      final FrontendTransaction transaction, final String collectionName) {
    acquireExclusiveLock();
    try {
      if (!collectionsToIndex.add(collectionName)) {
        return false;
      }
      try {
        save(transaction);
      } catch (final RuntimeException | Error e) {
        // The shared in-memory set is mutated before the record write, but the caller records the
        // failure-path revert entry only after this method returns true. A save that throws (for
        // example a record-load failure) would otherwise leave the eager add in place with no
        // revert entry reachable, so the shared committed membership would diverge from the
        // rolled-back record write. Revert locally and rethrow.
        collectionsToIndex.remove(collectionName);
        throw e;
      }
      return true;
    } finally {
      releaseExclusiveLock();
    }
  }

  /**
   * Removes a collection from this committed index's in-memory membership and re-writes its metadata
   * record into the commit transaction (the remove side of the commit-time membership persistence).
   * No emptiness check and no {@code stateLock}, for the same reason as
   * {@link #addCollectionRecordAtCommit}. Returns {@code true} when the collection was actually
   * removed.
   */
  boolean removeCollectionRecordAtCommit(
      final FrontendTransaction transaction, final String collectionName) {
    acquireExclusiveLock();
    try {
      if (!collectionsToIndex.remove(collectionName)) {
        return false;
      }
      try {
        save(transaction);
      } catch (final RuntimeException | Error e) {
        // The mirror of the add-side revert: restore the eagerly-removed collection when the
        // record write throws, so no unrecorded mutation survives on the shared committed index.
        collectionsToIndex.add(collectionName);
        throw e;
      }
      return true;
    } finally {
      releaseExclusiveLock();
    }
  }

  /**
   * Reverts an in-memory membership add applied by {@link #addCollectionRecordAtCommit} on a failed
   * commit, without touching the record (the failed commit's record write reverts with the atomic
   * operation). Package-visible for {@link IndexManagerEmbedded}'s failure-path membership revert.
   */
  void removeCollectionInMemoryAtCommit(final String collectionName) {
    acquireExclusiveLock();
    try {
      collectionsToIndex.remove(collectionName);
    } finally {
      releaseExclusiveLock();
    }
  }

  /**
   * Folds a collection-membership ripple into this deferred (transaction-created, unregistered)
   * handle's covered-collection set — e.g. a subclass created under the indexed class in the same
   * transaction, whose collection the commit-built index must cover. Only the live
   * {@code collectionsToIndex} set is mutated: every commit phase reads it (the v1 emptiness
   * bound, the population scan's coverage set, and the enroll-phase record write), while the
   * deferred metadata's create-time collection snapshot is not re-read after {@link #markDeferred}
   * and intentionally stays untouched. The folded name comes from the same shared resolver the
   * create-time coverage uses, so the commit re-resolves it exactly like a create-time covered
   * collection. Only a PROVISIONAL (same-tx-created) collection's carried name is
   * shape-guaranteed ({@code c_<counter>}); a committed collection's name may be arbitrary — the
   * public API accepts custom names and a database import recreates the source's names verbatim
   * — so no name-shape assumption is made here.
   *
   * <p>Fail-loud guard: a null or blank name means the caller folded an unresolved collection (a
   * resolver miss), which would otherwise persist a null placeholder into the committed index's
   * covered set at commit — the silent-corruption family the tx-schema hardening rejects loudly
   * everywhere. An {@code IllegalArgumentException}, not a bare assert: production runs with
   * assertions disabled.
   */
  void addCollectionToDeferred(final String collectionName) {
    if (collectionName == null || collectionName.isBlank()) {
      throw new IllegalArgumentException(
          "a collection folded into deferred index '" + getName()
              + "' must carry a resolved, non-blank name; got '" + collectionName + "'");
    }
    acquireExclusiveLock();
    try {
      collectionsToIndex.add(collectionName);
    } finally {
      releaseExclusiveLock();
    }
  }

  /**
   * The remove mirror of {@link #addCollectionToDeferred}: a same-tx detach (or subclass drop)
   * takes the collection back out of the deferred handle's covered set before the commit builds
   * the engine. Guarded like the add side — a null/blank name is a resolver miss that must fail
   * loudly instead of silently no-opping against a set that never contained it.
   */
  void removeCollectionFromDeferred(final String collectionName) {
    if (collectionName == null || collectionName.isBlank()) {
      throw new IllegalArgumentException(
          "a collection removed from deferred index '" + getName()
              + "' must carry a resolved, non-blank name; got '" + collectionName + "'");
    }
    acquireExclusiveLock();
    try {
      collectionsToIndex.remove(collectionName);
    } finally {
      releaseExclusiveLock();
    }
  }

  /**
   * Restores an in-memory membership remove applied by {@link #removeCollectionRecordAtCommit} on a
   * failed commit, without touching the record. Package-visible for the failure-path revert.
   */
  void addCollectionInMemoryAtCommit(final String collectionName) {
    acquireExclusiveLock();
    try {
      collectionsToIndex.add(collectionName);
    } finally {
      releaseExclusiveLock();
    }
  }

  /**
   * Deletes this committed index's metadata record inside the commit transaction, so the record
   * deletion joins the commit working set. The commit-window counterpart of the record-delete half of
   * {@link #doDelete(FrontendTransaction)}, split out so the drop's engine deletion (which must run
   * lock-free inside the window) and shared-map removal (deferred past {@code commitChanges}) happen
   * in their own phases. Unlike {@code doDelete} it takes no {@code stateLock} and starts no nested
   * transaction: it only enrols the index entity's deletion into the in-flight commit transaction.
   * Called by {@link IndexManagerEmbedded} in the enroll phase; the engine is deleted in the build
   * phase and the shared registry entry removed in the publish phase.
   */
  void deleteRecordAtCommit(final FrontendTransaction transaction) {
    acquireExclusiveLock();
    try {
      final var descriptorIdentity = state().descriptorIdentity();
      if (descriptorIdentity != null) {
        deleteDescriptorAndLifecycle(transaction, descriptorIdentity);
      }
    } finally {
      releaseExclusiveLock();
    }
  }

  /**
   * Builds this deferred (transaction-created) handle's storage engine inside the schema-carry commit
   * window and binds the handle to it, so the handle stops being deferred and becomes a real,
   * query-usable index. Called by {@link IndexManagerEmbedded} at commit, after reconciliation has
   * created the source collections and after the record apply, with {@code stateLock.writeLock()}
   * held and the commit window open. It creates the engine through the storage's commit-window
   * primitive (which allocates a commit-local engine id and buffers the engine files as WAL-reverted
   * intent), publishes that engine in the handle carrier, and wires the engine.
   *
   * <p>The engine is created but not yet populated; {@link IndexManagerEmbedded} runs the final-state
   * re-derivation that feeds the transaction's own records into it right after this returns.
   *
   * @param transaction     the in-flight commit transaction.
   * @param atomicOperation the in-flight commit atomic operation.
   * @param createdEngineExternalIds the plan's created-engine id list; the published engine id is
   *                        recorded here before the engine is wired, so the failure-path undo can
   *                        revert it even when the wiring throws.
   */
  void buildEngineAtCommit(
      final FrontendTransactionImpl transaction, final AtomicOperation atomicOperation,
      final List<Integer> createdEngineExternalIds)
      throws IOException {
    acquireExclusiveLock();
    try {
      final Map<String, String> engineProperties = new HashMap<>();
      final var engineIdentifier =
          storage.createIndexEngineInCommitWindow(im, engineProperties, atomicOperation);
      assert engineIdentifier >= 0;
      publishEngine(engineIdentifier);
      // Record the published id before wiring the engine: the in-memory registries already carry
      // it, and onIndexEngineChange can fail with an exception the build loop's
      // InvalidIndexEngineIdException catch does not cover. The failure-path undo reverts exactly
      // the recorded ids, so recording only after a fully-successful build would leave such a
      // failure's engine behind as a phantom registration no revert arm ever removes.
      createdEngineExternalIds.add(engineIdentifier);
      bindEngineOwnerBeforeLifecyclePublication();
      onIndexEngineChange(transaction.getDatabaseSession(), state());
    } finally {
      releaseExclusiveLock();
    }
  }

  /** Resolves this handle through its durable descriptor owner. */
  protected final IndexHandleState resolveOwnedEngine() {
    return resolveOwnedEngine(false);
  }

  IndexHandleState resolveOwnedEngineWithStateLock() {
    return resolveOwnedEngine(true);
  }

  private IndexHandleState resolveOwnedEngine(boolean stateLockHeld) {
    return resolveOwnedEngine(state(), stateLockHeld);
  }

  private IndexHandleState resolveOwnedEngine(IndexHandleState expected, boolean stateLockHeld) {
    final var descriptorIdentity = expected.descriptorIdentity();
    if (descriptorIdentity == null || !descriptorIdentity.isPersistent()) {
      throw new StaleIndexEngineException(
          storage.getName(),
          "Cannot recover index '" + getName() + "': the handle has no durable owner");
    }

    final AbstractStorage.ResolvedIndexEngine resolved;
    try {
      resolved = stateLockHeld
          ? storage.resolveIndexEngineByOwnerWithStateLock(descriptorIdentity)
          : storage.resolveIndexEngineByOwner(descriptorIdentity);
    } catch (StaleIndexEngineException exception) {
      final var stale = new StaleIndexEngineException(
          storage.getName(),
          "Cannot recover index '" + getName() + "' for descriptor " + descriptorIdentity
              + ": no registered engine has that owner");
      stale.initCause(exception);
      throw stale;
    }

    return publishResolvedEngine(expected, resolved);
  }

  private IndexHandleState publishResolvedEngine(IndexHandleState expected,
      AbstractStorage.ResolvedIndexEngine resolved) {
    final var latest = state();
    final var replacement = new IndexHandleState(
        resolved.engineIdentifier(), resolved.engineReference(), expected.descriptorIdentity(),
        latest.lifecycleCell());
    if (handleState.compareAndSet(expected, replacement)) {
      return replacement;
    }
    return state();
  }

  protected final IndexHandleState state() {
    return handleState.get();
  }

  protected final boolean isNeverBuilt(IndexHandleState current) {
    if (current.hasEngine()) {
      return false;
    }
    if (current.isDurablyIdentified()) {
      throw new StaleIndexEngineException(
          storage.getName(),
          "Index '" + getName() + "' has no engine for descriptor "
              + current.descriptorIdentity());
    }
    return true;
  }

  protected final IndexHandleState engineStateForRead() {
    final var current = state();
    if (isNeverBuilt(current)) {
      throw new StaleIndexEngineException(
          storage.getName(), "Index '" + getName() + "' has not built its engine yet");
    }
    return current;
  }

  void setHandleStateForTest(
      int engineIdentifier, @Nullable RID descriptorIdentity) {
    handleState.set(new IndexHandleState(engineIdentifier, null, descriptorIdentity, null));
  }

  void setEngineIdentifierForTest(int engineIdentifier) {
    updateState(current -> new IndexHandleState(
        engineIdentifier, null, current.descriptorIdentity(), current.lifecycleCell()));
  }

  void setDescriptorIdentityForTest(@Nullable RID descriptorIdentity) {
    updateState(current -> new IndexHandleState(
        current.engineIdentifier(), current.engineReference(), descriptorIdentity,
        descriptorIdentity != null && descriptorIdentity.equals(current.descriptorIdentity())
            ? current.lifecycleCell()
            : null));
  }

  public EngineSnapshot engineSnapshot() {
    final var current = state();
    return new EngineSnapshot(current.engineIdentifier(), current.engineReference());
  }

  public record EngineSnapshot(
      int engineIdentifier, @Nullable IndexEngineReference engineReference) {
  }

  @FunctionalInterface
  protected interface StateOperation<T> {

    T apply(IndexHandleState current) throws InvalidIndexEngineIdException;
  }

  protected final <T> T withOwnedEngine(StateOperation<T> operation) {
    var current = state();
    for (var attempt = 0; attempt < 3; attempt++) {
      if (!current.hasEngine()) {
        if (isNeverBuilt(current)) {
          throw new StaleIndexEngineException(
              storage.getName(), "Index '" + getName() + "' has not built its engine yet");
        }
      }
      try {
        return operation.apply(current);
      } catch (InvalidIndexEngineIdException exception) {
        if (attempt == 2) {
          throw staleAfterOwnerRecovery(current);
        }
        final var resolved = resolveOwnedEngine();
        if (resolved == current) {
          throw staleAfterOwnerRecovery(current);
        }
        current = resolved;
      }
    }
    throw new AssertionError("Unreachable index engine retry state");
  }

  @Override
  public final void refreshForFreshWork(FrontendTransaction transaction) {
    // Do not refresh a handle after this transaction has staged work for its name.
    if (transaction.getIndexChanges(getName()) != null) {
      return;
    }
    final var current = state();
    final var reference = current.engineReference();
    if (reference == null || !current.isDurablyIdentified()
        || !current.descriptorIdentity().equals(reference.ownerDescriptorIdentity())) {
      return;
    }
    try {
      storage.getIndexEngine(current.engineIdentifier(), reference);
    } catch (InvalidIndexEngineIdException exception) {
      // Use the checked descriptor even if another thread has since published a new state.
      final var resolved = storage.findIndexEngineForFreshWork(current.descriptorIdentity());
      if (resolved == null) {
        // Commit rejects a stale handle only if this transaction stages work for it.
        return;
      }
      publishResolvedEngine(current, resolved);
    }
  }

  private void publishEngine(int engineIdentifier) {
    final var engineReference = storage.getIndexEngineReference(engineIdentifier);
    updateState(current -> new IndexHandleState(
        engineIdentifier, engineReference, current.descriptorIdentity(), current.lifecycleCell()));
  }

  private void publishReplacementEngineAndClearIdentity(int engineIdentifier) {
    final var engineReference = storage.getIndexEngineReference(engineIdentifier);
    updateState(current -> new IndexHandleState(engineIdentifier, engineReference, null, null));
  }

  private void publishEngineDetached(boolean releaseLifecycle) {
    updateState(current -> new IndexHandleState(
        -1, null, current.descriptorIdentity(), releaseLifecycle ? null : current.lifecycleCell()));
  }

  private void publishDescriptorIdentity(RID descriptorIdentity) {
    final RID publishedIdentity = descriptorIdentity.isPersistent()
        ? immutableIdentity(descriptorIdentity)
        : descriptorIdentity;
    updateState(current -> {
      final var existing = current.descriptorIdentity();
      if (existing != null && existing.isPersistent()) {
        if (existing.equals(publishedIdentity) && !(existing instanceof ChangeableIdentity)) {
          return current;
        }
        if (current.lifecycleCell() != null || !publishedIdentity.isPersistent()) {
          throw new IllegalStateException("A live durable descriptor identity cannot be replaced");
        }
      }
      return new IndexHandleState(
          current.engineIdentifier(), current.engineReference(), publishedIdentity,
          current.lifecycleCell());
    });
    if (!descriptorIdentity.isPersistent() && descriptorIdentity instanceof ChangeableIdentity id) {
      identitySubscription.set(id);
      id.addIdentityChangeListener(identityChangeListener);
    }
  }

  private void updateState(java.util.function.UnaryOperator<IndexHandleState> update) {
    while (true) {
      final var current = state();
      final var replacement = update.apply(current);
      if (replacement == current || handleState.compareAndSet(current, replacement)) {
        return;
      }
    }
  }

  private static RID immutableIdentity(RID identity) {
    return ((RecordIdInternal) identity).copy();
  }

  private void load(FrontendTransactionImpl transaction) {
    var entity = transaction.loadEntity(state().descriptorIdentity());
    final var indexMetadata = loadMetadata(transaction, entity.toMap(false));

    this.im = indexMetadata;
    collectionsToIndex.clear();

    collectionsToIndex.addAll(indexMetadata.getCollectionsToIndex());
    var engineIdentifier = storage.loadIndexEngine(im.getName());

    if (engineIdentifier == -1) {
      Map<String, String> engineProperties = new HashMap<>();
      engineIdentifier = storage.loadExternalIndexEngine(indexMetadata, engineProperties,
          transaction.getAtomicOperation());
    }

    if (engineIdentifier == -1) {
      throw new IllegalStateException("Index " + im.getName() + " can not be loaded");
    }

    publishEngine(engineIdentifier);
    attachDescriptorIdentityLocked();
    onIndexEngineChange(transaction.getDatabaseSession(), state());
  }

  private void bindEngineOwnerBeforeLifecyclePublication() {
    var current = state();
    var descriptorIdentity = current.descriptorIdentity();
    if (descriptorIdentity == null || !descriptorIdentity.isPersistent()) {
      throw new IllegalStateException("Index engine owner requires a durable descriptor identity");
    }
    var durableIdentity = immutableIdentity(descriptorIdentity);
    var boundReference =
        storage.attachIndexEngineOwner(
            current.engineIdentifier(), durableIdentity, current.engineReference());
    handleState.set(
        new IndexHandleState(
            current.engineIdentifier(), boundReference, durableIdentity, null));
  }

  void attachDescriptorIdentity() {
    acquireExclusiveLock();
    try {
      attachDescriptorIdentityLocked();
    } finally {
      releaseExclusiveLock();
    }
  }

  private void attachDescriptorIdentityLocked() {
    if (!rwLock.isWriteLockedByCurrentThread()) {
      throw new IllegalStateException("Index identity attachment requires the handle write lock");
    }

    while (true) {
      final var current = state();
      final var descriptorIdentity = current.descriptorIdentity();
      if (descriptorIdentity == null || !descriptorIdentity.isPersistent()
          || !current.hasEngine()) {
        return;
      }

      final var durableIdentity = immutableIdentity(descriptorIdentity);
      final var boundReference = storage.attachIndexEngineOwner(
          current.engineIdentifier(), durableIdentity, current.engineReference());
      final var lifecycleCell = storage.getOrCreateIndexLifecycle(durableIdentity);
      final var replacement = new IndexHandleState(
          current.engineIdentifier(), boundReference, durableIdentity, lifecycleCell);
      if (replacement.equals(current) || handleState.compareAndSet(current, replacement)) {
        cancelDescriptorIdentitySubscription();
        return;
      }
    }
  }

  private void cancelDescriptorIdentitySubscription() {
    final var subscription = identitySubscription.getAndSet(null);
    if (subscription != null) {
      subscription.removeIdentityChangeListener(identityChangeListener);
    }
  }

  @Nullable IndexLifecycleCell getLifecycleCell() {
    return state().lifecycleCell();
  }

  @Nullable IndexEngineReference getEngineReference() {
    return state().engineReference();
  }

  void removeLifecycleRegistration() {
    acquireExclusiveLock();
    try {
      final var current = state();
      final var descriptorIdentity = current.descriptorIdentity();
      if (descriptorIdentity != null && descriptorIdentity.isPersistent()) {
        storage.removeIndexLifecycle(descriptorIdentity);
      }
      publishEngineDetached(true);
    } finally {
      releaseExclusiveLock();
    }
  }

  void removeLifecycleRegistrationIfDetached() {
    if (!state().hasEngine()) {
      removeLifecycleRegistration();
    }
  }

  private final class DescriptorIdentityListener implements IdentityChangeListener {

    @Override
    public void onBeforeIdentityChange(Object source) {
    }

    @Override
    public void onAfterIdentityChange(Object source) {
      if (source instanceof RID descriptorIdentity && descriptorIdentity.isPersistent()) {
        publishDescriptorIdentity(descriptorIdentity);
      }
    }
  }

  @Override
  public IndexMetadata loadMetadata(FrontendTransaction transaction,
      final Map<String, Object> config) {
    return loadMetadataInternal(transaction,
        config, (String) config.get(CONFIG_TYPE), (String) config.get(ALGORITHM));
  }

  /**
   * {@inheritDoc}
   */
  @Override
  public long rebuild(DatabaseSessionEmbedded session) {
    return rebuild(session, new IndexRebuildOutputListener(this));
  }

  @Override
  public void close() {
  }

  @Override
  @Deprecated
  public long getRebuildVersion() {
    return 0;
  }

  /**
   * @return Indicates whether index is rebuilding at the moment.
   * @see #getRebuildVersion()
   */
  @Override
  @Deprecated
  public boolean isRebuilding() {
    return false;
  }

  /**
   * {@inheritDoc}
   */
  @Override
  public long rebuild(DatabaseSessionEmbedded session,
      final ProgressListener progressListener) {
    try {
      return rebuildAndFill(session, progressListener);
    } finally {
      invalidatePlansAfterFill(session);
    }
  }

  private long rebuildAndFill(DatabaseSessionEmbedded session,
      final ProgressListener progressListener) {
    long entitiesIndexed;

    acquireExclusiveLock();
    try {
      try {
        if (state().hasEngine()) {
          session.executeInTxInternal(transaction -> {
            // Same explicit unlink + suppressed tracker as delete(): the old index record may
            // be bag-less (commit-created), so the tracked deletion arm cannot auto-clean the
            // manager's CONFIG_INDEXES link — the rebuild would otherwise leave a dangling
            // link to the deleted record next to the fresh record it links below. The same
            // CQ17 precision as delete() applies: the suppression relies on deleteRecord's
            // synchronous before-deletion checks.
            final var priorLinkConsistency = session.isLinkConsistencyEnabled();
            session.disableLinkConsistencyCheck();
            try {
              final var descriptorIdentity = state().descriptorIdentity();
              if (descriptorIdentity != null) {
                session.getSharedContext().getIndexManager()
                    .unlinkIndexRecord(transaction, descriptorIdentity);
              }
              doDelete(transaction);
            } finally {
              if (priorLinkConsistency) {
                session.enableLinkConsistencyCheck();
              }
            }
          });
        }
      } catch (Exception e) {
        LogManager.instance().error(this, "Error during index '%s' delete", e, im.getName());
      }

      final var oldDescriptorIdentity = state().descriptorIdentity();
      if (oldDescriptorIdentity != null) {
        storage.removeIndexLifecycle(oldDescriptorIdentity);
      }
      publishEngineDetached(true);

      Map<String, String> engineProperties = new HashMap<>();
      final var engineIdentifier = storage.addIndexEngine(im, engineProperties);
      // The replacement and identity clear are one publication. A failed add leaves the stale
      // durable identity visible, so reads fail closed instead of returning an empty result.
      publishReplacementEngineAndClearIdentity(engineIdentifier);

      onIndexEngineChange(session, state());

      // The old metadata entity was deleted by doDelete() above. save() now creates a fresh entity
      // and registers it in the IndexManager's CONFIG_INDEXES link set, so the index survives crash
      // and WAL replay.
      session.executeInTxInternal(tx -> {
        save(tx);
        storage.registerTopLevelIndexLifecycle(tx, getIdentity());
        session.getSharedContext().getIndexManager()
            .addIndexInternal(session, tx, this, true);
      });
      attachDescriptorIdentityLocked();
    } catch (Exception e) {
      try {
        final var current = state();
        if (current.hasEngine()) {
          storage.clearIndex(current.engineIdentifier(), current.engineReference());
        }
      } catch (Exception e2) {
        LogManager.instance().error(this, "Error during index rebuild", e2);
        // IGNORE EXCEPTION: IF THE REBUILD WAS LAUNCHED IN CASE OF RID INVALID CLEAR ALWAYS GOES IN
        // ERROR
      }

      throw BaseException.wrapException(
          new IndexException(session,
              "Error on rebuilding the index for collections: " + collectionsToIndex),
          e, session);
    } finally {
      releaseExclusiveLock();
    }

    // Enable bulk-load mode on the histogram manager to suppress per-put
    // delta accumulation during fillIndex(). The post-fill buildHistogram()
    // computes all statistics from scratch (exact NDV, accurate frequencies).
    setBulkLoading(true);
    try {
      entitiesIndexed = fillIndex(session, progressListener, false);
    } finally {
      // Always disable bulk-load mode, even on failure, to avoid
      // permanently suppressing delta accumulation if the engine survives.
      setBulkLoading(false);
    }

    buildHistogramAfterFill();

    return entitiesIndexed;
  }

  /**
   * Sets bulk-loading mode on the histogram manager for this index's engine.
   * In bulk-loading mode, onPut/onRemove are no-ops — avoiding O(N log B)
   * overhead from N individual findBucket() calls during population.
   */
  private void setBulkLoading(boolean bulkLoading) {
    boolean recovered = false;
    while (true) {
      try {
        var engine = storage.getIndexEngine(engineIdentifierForRebuildTail());
        if (engine instanceof BTreeIndexEngine btreeEngine) {
          var mgr = btreeEngine.getHistogramManager();
          if (mgr != null) {
            mgr.setBulkLoading(bulkLoading);
          }
        }
        break;
      } catch (InvalidIndexEngineIdException ignore) {
        if (recovered) {
          throw staleAfterOwnerRecovery();
        }
        resolveOwnedEngine();
        recovered = true;
      }
    }
  }

  /**
   * Builds the initial histogram after fillIndex() completes. Runs the
   * build inside a standalone atomic operation so that
   * {@code startToApplyOperations} is called before any B-tree component
   * operations (which generate PageOperation WAL records and trigger
   * {@code flushPendingOperations}).
   *
   * <p>Using {@code executeInsideAtomicOperation} rather than
   * {@code executeInTxInternal} is deliberate: the latter defers
   * {@code startToApplyOperations} until the commit phase, but the
   * B-tree writes inside {@code buildInitialHistogram} happen immediately
   * and require a valid commit timestamp for WAL record emission.
   */
  private int engineIdentifierForRebuildTail() {
    final var current = state();
    if (!current.hasEngine()) {
      throw new StaleIndexEngineException(
          storage.getName(), "Index '" + getName() + "' became detached during rebuild");
    }
    return current.engineIdentifier();
  }

  private void buildHistogramAfterFill() {
    boolean recovered = false;
    while (true) {
      try {
        // Keep state protection through atomic completion, including the post-commit hooks.
        storage.callIndexEngine(true, engineIdentifierForRebuildTail(), engine -> {
          if (engine instanceof BTreeIndexEngine btreeEngine) {
            if (btreeEngine.getHistogramManager() != null) {
              try {
                storage.getAtomicOperationsManager()
                    .executeInsideAtomicOperation(btreeEngine::buildInitialHistogram);
              } catch (IOException | RuntimeException e) {
                // Histogram build failure must not fail the index rebuild.
                // The histogram will be built lazily on the next rebalance.
                LogManager.instance().warn(
                    IndexAbstract.this,
                    "Failed to build initial histogram for index '%s'",
                    e, im.getName());
              }
            }
          }
          return null;
        });
        break;
      } catch (InvalidIndexEngineIdException ignore) {
        if (recovered) {
          throw staleAfterOwnerRecovery();
        }
        resolveOwnedEngine();
        recovered = true;
      }
    }
  }

  public long fillIndex(DatabaseSessionEmbedded session,
      ProgressListener progressListener) {
    return fillIndex(session, progressListener, true);
  }

  private long fillIndex(DatabaseSessionEmbedded session,
      ProgressListener progressListener, boolean invalidate) {
    long entitiesIndexed;
    acquireSharedLock();
    try {
      entitiesIndexed = doFillIndex(session, progressListener);
    } catch (final Exception e) {
      LogManager.instance().error(this, "Error during index rebuild", e);
      var clearSucceeded = false;
      try {
        final var current = state();
        if (current.hasEngine()) {
          storage.clearIndex(current.engineIdentifier(), current.engineReference());
          clearSucceeded = true;
        }
      } catch (Exception e2) {
        LogManager.instance().error(this,
            "Error during clearIndex after failed rebuild of index '%s' (id=%d)",
            e2, im.getName(), state().engineIdentifier());
        // IGNORE EXCEPTION: IF THE REBUILD WAS LAUNCHED IN CASE OF RID INVALID CLEAR ALWAYS GOES IN
        // ERROR
      }
      LogManager.instance().info(this,
          "fillIndex failed for '%s' (id=%d): clearIndex %s. Cause: %s",
          im.getName(), state().engineIdentifier(),
          clearSucceeded ? "succeeded" : "FAILED or skipped",
          e.getClass().getSimpleName());

      throw BaseException.wrapException(
          new IndexException(session,
              "Error on rebuilding the index for collections: " + collectionsToIndex),
          e, session);
    } finally {
      releaseSharedLock();
      if (invalidate) {
        invalidatePlansAfterFill(session);
      }
    }
    return entitiesIndexed;
  }

  /** Reuse metadata generations so late publications from the fill interval are rejected too. */
  private void invalidatePlansAfterFill(DatabaseSessionEmbedded session) {
    var shared = session.getSharedContext();
    for (var listener : shared.browseListeners()) {
      try {
        listener.onIndexManagerUpdate(session, session.getDatabaseName(), shared.getIndexManager());
      } catch (Exception failure) {
        LogManager.instance().error(this, "Error notifying index fill completion", failure);
      }
    }
  }

  private long doFillIndex(DatabaseSessionEmbedded session,
      final ProgressListener iProgressListener) {
    long entitiesIndexed = 0;
    try {
      long entityNum = 0;
      long entitiesTotal = 0;

      for (final var collection : collectionsToIndex) {
        entitiesTotal += storage.getApproximateRecordsCount(
            storage.getCollectionIdByName(collection));
      }

      if (iProgressListener != null) {
        iProgressListener.onBegin(this, entitiesTotal, true);
      }

      if (entitiesTotal > 0) {
        // INDEX ALL COLLECTIONS
        for (final var collectionName : collectionsToIndex) {
          final var metrics =
              indexCollection(session, collectionName, iProgressListener, entityNum,
                  entitiesIndexed, entitiesTotal);
          entityNum = metrics[0];
          entitiesIndexed = metrics[1];
        }
      }

      if (iProgressListener != null) {
        iProgressListener.onCompletition(session, this, true);
      }
    } catch (final RuntimeException e) {
      if (iProgressListener != null) {
        iProgressListener.onCompletition(session, this, false);
      }
      throw e;
    }
    return entitiesIndexed;
  }

  @Override
  public boolean doRemove(DatabaseSessionEmbedded session, AbstractStorage storage,
      Object key, RID rid)
      throws InvalidIndexEngineIdException {
    if (!isUnique()) {
      return doRemove(storage, key, session);
    }
    var tx = session.getActiveTransaction();
    return withOwnedEngine(current -> storage.removeUniqueIndexEntry(
        current.engineIdentifier(), current.engineReference(), key, rid, tx.getAtomicOperation()));
  }

  @Override
  public boolean remove(FrontendTransaction transaction, Object key, final Identifiable rid) {
    refreshForFreshWork(transaction);
    return stageRemoveIfApplicable(transaction, key, rid);
  }

  @Override
  public boolean remove(FrontendTransaction transaction, Object key) {
    return remove(transaction, key, null);
  }

  @Override
  public final void stageRemove(FrontendTransaction transaction, Object key, Identifiable rid) {
    stageRemoveIfApplicable(transaction, key, rid);
  }

  private boolean stageRemoveIfApplicable(FrontendTransaction transaction, Object key,
      Identifiable rid) {
    key = getCollatingValue(key);
    if (rid != null && isUnique()) {
      var definition = getDefinition();
      var keySize = key instanceof CompositeKey compositeKey ? compositeKey.getKeys().size() : 1;
      // Keys of different lengths can share a transaction bucket when their common fields match.
      if (definition != null && keySize != definition.getParamCount()) {
        return false;
      }
    }
    transaction.stageIndexEntry(this, getName(), OPERATION.REMOVE, key, rid);
    return true;
  }

  @Override
  public boolean doRemove(AbstractStorage storage, Object key,
      DatabaseSessionEmbedded session)
      throws InvalidIndexEngineIdException {
    var tx = session.getActiveTransaction();
    return withOwnedEngine(current -> storage.removeKeyFromIndex(
        current.engineIdentifier(), current.engineReference(), key, tx.getAtomicOperation()));
  }

  @Override
  public Index delete(FrontendTransaction transaction) {
    acquireExclusiveLock();

    try {
      var session = transaction.getDatabaseSession();
      // The index record is structural: its link maintenance is explicit, not tracker-driven.
      // An index record created by a commit-time schema write carries no back-reference bag
      // (the schema-carry commit serializes with the link tracker suppressed), so the tracked
      // deletion arm can neither auto-clean the manager's CONFIG_INDEXES link nor validate the
      // missing bag — it would either leave the link dangling or throw. Unlink explicitly and
      // run the delete with the tracker suppressed, mirroring the commit-time drop half
      // (enrollReconciledIndexRecords). PRECISION (review CQ17): the suppression works only
      // because FrontendTransactionImpl.deleteRecord runs the before-deletion link checks
      // SYNCHRONOUSLY at the delete call — the window closes when this method returns, before
      // the enclosing transaction commits; a refactor deferring those callbacks to commit time
      // must move the suppression with them. Capture-and-restore preserves an outer disabled
      // window (e.g. an import).
      final var priorLinkConsistency = session.isLinkConsistencyEnabled();
      session.disableLinkConsistencyCheck();
      try {
        final var descriptorIdentity = state().descriptorIdentity();
        if (descriptorIdentity != null) {
          session.getSharedContext().getIndexManager()
              .unlinkIndexRecord(transaction, descriptorIdentity);
        }
        doDelete(transaction);
      } finally {
        if (priorLinkConsistency) {
          session.enableLinkConsistencyCheck();
        }
      }
      // REMOVE THE INDEX ALSO FROM CLASS MAP
      session.getSharedContext().getIndexManager()
          .removeClassPropertyIndex(session, this);

      return this;
    } finally {
      releaseExclusiveLock();
    }
  }

  protected void doDelete(FrontendTransaction transaction) {
    final var initial = state();
    if (!initial.hasEngine()) {
      isNeverBuilt(initial);
      return;
    }

    boolean recovered = false;
    while (true) {
      try {
        try {
          clearAllEntries(transaction.getDatabaseSession());
        } catch (IndexEngineException e) {
          throw e;
        } catch (RuntimeException e) {
          LogManager.instance().error(this, "Error Dropping Index %s", e, getName());
          // Just log errors of removing keys while dropping and keep dropping
        }

        final var current = state();
        storage.deleteIndexEngine(current.engineIdentifier(), current.engineReference());
        publishEngineDetached(false);
        break;
      } catch (InvalidIndexEngineIdException ignore) {
        if (recovered) {
          throw staleAfterOwnerRecovery();
        }
        resolveOwnedEngine();
        recovered = true;
      }
    }

    final var descriptorIdentity = state().descriptorIdentity();
    if (descriptorIdentity != null) {
      deleteDescriptorAndLifecycle(transaction, descriptorIdentity);
    }
  }

  /** Enrolls the descriptor and linked lifecycle deletion in one transaction. */
  private static void deleteDescriptorAndLifecycle(
      FrontendTransaction transaction, RID descriptorIdentity) {
    var descriptor = transaction.loadEntity(descriptorIdentity);
    var lifecycleIdentity = descriptor.getLink(Index.LIFECYCLE_RECORD);
    if (lifecycleIdentity != null) {
      try {
        transaction.loadRecord(lifecycleIdentity).delete();
      } catch (RecordNotFoundException ignored) {
        // A dangling lifecycle link already has no lifecycle record to delete.
      }
      descriptor.setLink(Index.LIFECYCLE_RECORD, null);
    }
    descriptor.delete();
  }

  private void clearAllEntries(DatabaseSessionEmbedded session) {
    FrontendTransaction transaction = null;
    if (session.isTxActive()) {
      transaction = session.getTransactionInternal();
    }

    try (var containsStream = stream(session)) {
      if (containsStream.findAny().isEmpty()) {
        return;
      }
    }

    try (var deletionSession = session.copy()) {
      var batchSize =
          deletionSession.getConfiguration().getValueAsInteger(GlobalConfiguration.TX_BATCH_SIZE);

      var lastIndexEntry = deletionSession.computeInTxInternal(deletionTx -> {
        RawPair<Object, RID> indexEntry = null;
        try (var indexStream = stream(deletionSession)) {
          var indexIterator = indexStream.iterator();

          for (var i = 0; i < batchSize && indexIterator.hasNext(); i++) {
            indexEntry = indexIterator.next();
            stageRemove(deletionTx, indexEntry.first(), indexEntry.second());
          }

          if (indexIterator.hasNext()) {
            return indexEntry;
          } else {
            return null;
          }
        }
      });

      while (lastIndexEntry != null) {
        var lEntry = lastIndexEntry;
        lastIndexEntry = deletionSession.computeInTxInternal(deletionTx -> {
          try (var indexStream = streamEntriesMajor(deletionSession, lEntry.first(), true, true)) {
            var indexIterator = indexStream.iterator();

            RawPair<Object, RID> indexEntry = null;
            for (var i = 0; i < batchSize && indexIterator.hasNext(); i++) {
              indexEntry = indexIterator.next();
              stageRemove(deletionTx, indexEntry.first(), indexEntry.second());
            }

            if (indexIterator.hasNext()) {
              return indexEntry;
            } else {
              return null;
            }
          }
        });
      }
    } catch (Exception e) {
      if (transaction != null) {
        transaction.rollback();
        throw e;
      }
    }
  }

  @Override
  public String getName() {
    return im.getName();
  }

  @Override
  public String getType() {
    return im.getType();
  }

  @Override
  public String getAlgorithm() {
    acquireSharedLock();
    try {
      return im.getAlgorithm();
    } finally {
      releaseSharedLock();
    }
  }

  @Override
  public String toString() {
    acquireSharedLock();
    try {
      return im.getName();
    } finally {
      releaseSharedLock();
    }
  }

  @Override
  public Set<String> getCollections() {
    acquireSharedLock();
    try {
      return Collections.unmodifiableSet(collectionsToIndex);
    } finally {
      releaseSharedLock();
    }
  }

  @Override
  public IndexAbstract addCollection(FrontendTransaction transaction, final String collectionName,
      boolean requireEmpty) {
    acquireExclusiveLock();
    try {
      var session = transaction.getDatabaseSession();
      if (collectionsToIndex.add(collectionName)) {

        if (requireEmpty) {
          // INDEX SINGLE COLLECTION — O(1) emptiness check via iterator
          try (var iter = session.browseCollection(collectionName)) {
            if (iter.hasNext()) {
              throw new IndexException("Collection " + collectionName
                  + " is not empty. Please remove all records from it before adding to index");
            }
          }
        }

        save(transaction);
      }
      return this;
    } finally {
      releaseExclusiveLock();
    }
  }

  @Override
  public void removeCollection(FrontendTransaction transaction, String collectionName) {
    acquireExclusiveLock();
    try {
      var session = transaction.getDatabaseSession();
      // O(1) emptiness check via iterator
      try (var iter = session.browseCollection(collectionName)) {
        if (iter.hasNext()) {
          throw new IndexException("Collection " + collectionName
              + " is not empty. Please remove all records from it before removing it from index");
        }
      }

      if (collectionsToIndex.remove(collectionName)) {
        save(transaction);
      }
    } finally {
      releaseExclusiveLock();
    }
  }

  @Override
  public int getVersion() {
    return im.getVersion();
  }

  private void save(FrontendTransaction transaction) {
    saveFrom(im, transaction);
  }

  /**
   * The record-serialization body of {@link #save}, parameterized on the metadata to serialize so
   * the class-rename re-association can write the record from a replacement metadata object
   * WITHOUT installing it in memory first (the record write must revert with a failed commit
   * while the in-memory install is deferred to the publish phase).
   *
   * <p>PINNED: the collection set is deliberately serialized from the live
   * {@code collectionsToIndex} FIELD, not from {@code source} — the field is the authoritative
   * membership carrier, and the commit's enroll ordering (membership saves before the rename
   * re-association) relies on exactly this: the re-association's final record write picks up the
   * membership mutations the earlier loops applied to the field, so neither write clobbers the
   * other's axis.
   */
  private void saveFrom(final IndexMetadata source, FrontendTransaction transaction) {
    Entity entity;
    final var descriptorIdentity = state().descriptorIdentity();
    if (descriptorIdentity == null) {
      entity = transaction.getDatabaseSession().newInternalInstance();
    } else {
      entity = transaction.loadEntity(descriptorIdentity);
    }

    entity.setString(CONFIG_TYPE, source.getType());
    entity.setString(CONFIG_NAME, source.getName());
    entity.setInt(INDEX_VERSION, source.getVersion());

    if (source.getIndexDefinition() != null) {
      final var indexDefEntity = source.getIndexDefinition()
          .toMap(transaction.getDatabaseSession());
      entity.setEmbeddedMap(INDEX_DEFINITION, indexDefEntity);
      entity.setString(INDEX_DEFINITION_CLASS, source.getIndexDefinition().getClass().getName());
    }

    var session = transaction.getDatabaseSession();
    entity.setEmbeddedSet(CONFIG_COLLECTIONS, session.newEmbeddedSet(collectionsToIndex));
    entity.setString(ALGORITHM, source.getAlgorithm());

    if (source.getMetadata() != null) {
      entity.setEmbeddedMap(METADATA, session.newEmbeddedMap(source.getMetadata()));
    }

    publishDescriptorIdentity(entity.getIdentity());
  }

  /**
   * Interprets transaction index changes for a certain key. Override it to customize index
   * behaviour on interpreting index changes. This may be viewed as an optimization, but in some
   * cases this is a requirement. For example, if you put multiple values under the same key during
   * the transaction for single-valued/unique index, but remove all of them except one before
   * commit, there is no point in throwing {@link RecordDuplicatedException} while applying index
   * changes.
   *
   * @param changes the changes to interpret.
   * @return the interpreted index key changes.
   */
  @Override
  public Iterable<TransactionIndexEntry> interpretTxKeyChanges(
      FrontendTransactionIndexChangesPerKey changes) {
    return changes.getEntriesAsList();
  }

  @Override
  public Map<String, Object> getConfiguration(DatabaseSessionEmbedded session) {
    acquireSharedLock();
    try {
      var map = new HashMap<String, Object>();
      map.put(CONFIG_TYPE, im.getType());
      map.put(CONFIG_NAME, im.getName());
      map.put(INDEX_VERSION, im.getVersion());

      if (im.getIndexDefinition() != null) {
        final var indexDefEntity = im.getIndexDefinition().toMap(session);
        map.put(INDEX_DEFINITION, indexDefEntity);
        map.put(INDEX_DEFINITION_CLASS, im.getIndexDefinition().getClass().getName());
      }

      map.put(CONFIG_COLLECTIONS, session.newEmbeddedSet(collectionsToIndex));
      map.put(ALGORITHM, im.getAlgorithm());

      if (im.getMetadata() != null) {
        map.put(METADATA, session.newEmbeddedMap(im.getMetadata()));
      }

      map.put(EntityHelper.ATTRIBUTE_RID, state().descriptorIdentity());
      return map;
    } finally {
      releaseSharedLock();
    }
  }

  @Override
  public Map<String, Object> getMetadata() {
    return im.getMetadata();
  }

  @Override
  public boolean isUnique() {
    return false;
  }

  @Override
  public boolean isAutomatic() {
    acquireSharedLock();
    try {
      return im.getIndexDefinition() != null && im.getIndexDefinition().getClassName() != null;
    } finally {
      releaseSharedLock();
    }
  }

  @Override
  public PropertyTypeInternal[] getKeyTypes() {
    acquireSharedLock();
    try {
      if (im.getIndexDefinition() == null) {
        return null;
      }

      return im.getIndexDefinition().getTypes();
    } finally {
      releaseSharedLock();
    }
  }

  @Override
  public Stream<Object> keyStream(@Nonnull AtomicOperation operation) {
    acquireSharedLock();
    try {
      return withOwnedEngine(current -> storage.getIndexKeyStream(
          current.engineIdentifier(), current.engineReference(), operation));
    } finally {
      releaseSharedLock();
    }
  }

  @Override
  public IndexDefinition getDefinition() {
    return im.getIndexDefinition();
  }

  @Override
  public boolean equals(final Object o) {
    acquireSharedLock();
    try {
      if (this == o) {
        return true;
      }
      if (!(o instanceof IndexAbstract that)) {
        return false;
      }

      return im.getName().equals(that.im.getName());
    } finally {
      releaseSharedLock();
    }
  }

  @Override
  public int hashCode() {
    acquireSharedLock();
    try {
      return im.getName().hashCode();
    } finally {
      releaseSharedLock();
    }
  }

  @Override
  public int getIndexId() {
    return state().engineIdentifier();
  }

  @Override
  public String getDatabaseName() {
    return storage.getName();
  }

  @Override
  public Object getCollatingValue(final Object key) {
    return shortenKey(collateOnly(key), keyPrefixLength());
  }

  protected Object collateOnly(final Object key) {
    if (key != null && im.getIndexDefinition() != null) {
      return im.getIndexDefinition().getCollate().transform(key);
    }
    return key;
  }

  @Override
  public int keyPrefixLength() {
    var definition = im.getIndexDefinition();
    return IndexKeyShortener.prefixLength(
        definition == null ? null : definition.getTypes(), isUnique(),
        storage.getRecordedMaxIndexKeySize());
  }

  private Object shortenKey(Object key, int prefixLength) {
    var prepared = IndexKeyShortener.shorten(key, prefixLength);
    if (prepared != key && keyShorteningWarned.compareAndSet(false, true)) {
      LogManager.instance().warn(this,
          "Index '%s' shortens oversized keys. Index results can be approximate.", getName());
    }
    return prepared;
  }

  protected record LowerBound(Object key, boolean inclusive) {
  }

  protected LowerBound prepareLowerBound(Object key, boolean inclusive) {
    var collated = collateOnly(key);
    int prefixLength = keyPrefixLength();
    return new LowerBound(
        IndexKeyShortener.lowerBoundKey(shortenKey(collated, prefixLength), prefixLength),
        IndexKeyShortener.inclusiveLowerBound(collated, prefixLength, inclusive));
  }

  @Override
  public int compareTo(Index index) {
    acquireSharedLock();
    try {
      final var name = index.getName();
      return this.im.getName().compareTo(name);
    } finally {
      releaseSharedLock();
    }
  }

  @Override
  public BaseIndexEngine acquireAtomicExclusiveLock(AtomicOperation atomicOperation) {
    assert storage.callerOwnsStateProtection();
    final var current = state();
    final BaseIndexEngine engine;
    try {
      if (current.engineReference() == null) {
        throw new InvalidIndexEngineIdException("The handle has no engine reference");
      }
      engine = storage.getIndexEngineWithStateLock(
          current.engineIdentifier(), current.engineReference());
    } catch (InvalidIndexEngineIdException exception) {
      final var stale = new StaleIndexEngineException(storage.getName(),
          "Cannot lock stale engine for index '" + getName() + "' and descriptor "
              + current.descriptorIdentity());
      stale.initCause(exception);
      throw stale;
    }
    engine.acquireAtomicExclusiveLock(atomicOperation);
    return engine;
  }

  /** A short-lived apply binding. It is not a preprocessing identity token. */
  public record CommitBinding(int engineIdentifier, BaseIndexEngine engine) {
  }

  /** Reads one live fused carrier and resolves it without lock reentry or owner recovery. */
  public final CommitBinding bindForCommitWithStateLock(AbstractStorage storage) {
    assert storage.callerOwnsStateProtection();
    final var current = state();
    return new CommitBinding(current.engineIdentifier(), bindEngineWithStateLock(storage, current));
  }

  /** Identifies a build by its durable descriptor and the UUID for this build of that descriptor. */
  public record BuildIdentity(RID descriptorIdentity, UUID buildIncarnation) {

    public BuildIdentity {
      descriptorIdentity = immutableIdentity(descriptorIdentity);
      Objects.requireNonNull(buildIncarnation, "buildIncarnation");
    }
  }

  /**
   * Checks builder ownership immediately before engine locking. The caller holds the storage
   * state read lock and the collection locks in collection ID order. Keep that protection
   * while locking and writing to the returned engine. Do not resolve the handle again.
   *
   * <p>This check does not serialize lifecycle changes with engine writes.
   */
  public final BaseIndexEngine bindForBuildWithStateLock(AbstractStorage storage,
      BuildIdentity expected, Set<IndexLifecycle> permittedStates) {
    assert storage.callerOwnsStateProtection();
    final var current = state();
    final var descriptor = current.descriptorIdentity();
    final var cell = current.lifecycleCell();
    if (!expected.descriptorIdentity().equals(descriptor)) {
      throw new IndexBuildOwnerRejectedException(storage.getName(),
          "Index build descriptor changed for index '" + getName() + "'");
    }
    if (cell == null) {
      throw new IndexBuildOwnerRejectedException(storage.getName(),
          "No registered build owner for index '" + getName() + "'");
    }

    final IndexBuildState build;
    try {
      build = cell.snapshot().buildState();
    } catch (IllegalStateException retired) {
      throw new IndexBuildOwnerRejectedException(storage.getName(),
          "Build owner retired for index '" + getName() + "'");
    }
    // Check registration after the snapshot. A fresh registration never reinstalls a removed
    // cell, so a match proves that the cell was still registered when we read its snapshot.
    if (this.storage.getIndexLifecycle(descriptor) != cell) {
      throw new IndexBuildOwnerRejectedException(storage.getName(),
          "No registered build owner for index '" + getName() + "'");
    }
    if (!expected.buildIncarnation().equals(build.buildIncarnation())) {
      throw new IndexBuildOwnerRejectedException(storage.getName(),
          "Build incarnation changed for index '" + getName() + "'");
    }
    if (!permittedStates.contains(build.lifecycle())) {
      throw new IndexBuildOwnerRejectedException(storage.getName(),
          "Build state " + build.lifecycle() + " is not permitted for index '" + getName() + "'");
    }
    return bindEngineWithStateLock(storage, current);
  }

  private BaseIndexEngine bindEngineWithStateLock(AbstractStorage storage,
      IndexHandleState current) {
    validateEngineOwnership(storage, current);
    final var reference = current.engineReference();
    final var descriptor = current.descriptorIdentity();
    try {
      final var engine = storage.getIndexEngineWithStateLock(
          current.engineIdentifier(), reference);
      // Reference identity also enforces the generation. Check the registered engine's slot/API
      // independently so a torn registration cannot pass through a coherent handle.
      if (engine.getId() != reference.slot()
          || engine.getEngineAPIVersion() != reference.apiVersion()) {
        throw new StaleIndexEngineException(storage.getName(),
            "Engine slot or API changed for index '" + getName() + "'");
      }
      return engine;
    } catch (InvalidIndexEngineIdException exception) {
      final var stale = new StaleIndexEngineException(storage.getName(),
          "Engine became stale for index '" + getName() + "' and descriptor " + descriptor);
      stale.initCause(exception);
      throw stale;
    }
  }

  private void validateEngineOwnership(AbstractStorage storage, IndexHandleState current) {
    final var reference = current.engineReference();
    final var descriptor = current.descriptorIdentity();
    // Reject absent engines before decoding. The slot decoder requires a nonnegative identifier.
    if (this.storage != storage || !current.hasEngine() || reference == null
        || descriptor == null || !descriptor.isPersistent()
        || !descriptor.equals(reference.ownerDescriptorIdentity())
        || reference.slot() != AbstractStorage.extractInternalId(current.engineIdentifier())
        || reference.apiVersion()
            != AbstractStorage.extractEngineAPIVersion(current.engineIdentifier())) {
      throw new StaleIndexEngineException(storage.getName(),
          "Incomplete or foreign ownership for index '" + getName() + "'");
    }
  }

  /** Commit-only dispatch. Subtypes keep their existing validation and value semantics. */
  public abstract void doPut(AbstractStorage storage, CommitBinding binding, Object key, RID rid,
      AtomicOperation operation);

  public boolean doRemove(AbstractStorage storage, CommitBinding binding, Object key, RID rid,
      AtomicOperation operation) {
    if (!isUnique()) {
      return doRemove(storage, binding, key, operation);
    }
    return storage.removeUniqueIndexEntry(binding.engine(), key, rid, operation);
  }

  public final boolean doRemove(AbstractStorage storage, CommitBinding binding, Object key,
      AtomicOperation operation) {
    return storage.removeKeyFromIndex(binding.engine(), key, operation);
  }

  @Override
  public long estimateEntryCount(DatabaseSessionEmbedded session) {
    if (isNeverBuilt(state())) {
      return -1;
    }
    var engine = withOwnedEngine(current -> storage.getIndexEngine(
        current.engineIdentifier(), current.engineReference()));
    return engine instanceof BTreeIndexEngine btreeEngine
        ? btreeEngine.getTotalCount(session.getActiveTransaction().getAtomicOperation())
        : -1;
  }

  @Nullable @Override
  public IndexStatistics getStatistics(DatabaseSessionEmbedded session) {
    return withOwnedEngine(current -> storage.getIndexEngine(
        current.engineIdentifier(), current.engineReference())).getStatistics();
  }

  @Nullable @Override
  public EquiDepthHistogram getHistogram(DatabaseSessionEmbedded session) {
    return withOwnedEngine(current -> storage.getIndexEngine(
        current.engineIdentifier(), current.engineReference())).getHistogram();
  }

  @Nullable @Override
  public HistogramSnapshot analyzeHistogram(DatabaseSessionEmbedded session) {
    final var engine = withOwnedEngine(current -> storage.getIndexEngine(
        current.engineIdentifier(), current.engineReference()));
    if (engine instanceof BTreeIndexEngine btreeEngine) {
      var manager = btreeEngine.getHistogramManager();
      if (manager != null) {
        return manager.analyzeIndex();
      }
    }
    return null;
  }

  private long[] indexCollection(
      DatabaseSessionEmbedded session, final String collectionName,
      final ProgressListener iProgressListener,
      long documentNum,
      long documentIndexed,
      long documentTotal) {
    if (im.getIndexDefinition() == null) {
      throw new ConfigurationException(
          session, "Index '"
              + im.getName()
              + "' cannot be rebuilt because has no a valid definition ("
              + im.getIndexDefinition()
              + ")");
    }

    var stat = new long[] {documentNum, documentIndexed};

    FrontendTransaction currentTransaction = null;
    if (session.isTxActive()) {
      currentTransaction = session.getTransactionInternal();
    }

    var collectionId = session.getCollectionIdByName(collectionName);
    // O(1) approximate guard — avoids starting a transaction just to check emptiness.
    // False-zero (approximate says 0 when records exist) is theoretically possible after
    // crash recovery but harmless: index rebuild is idempotent and can be retried.
    if (storage.getApproximateRecordsCount(collectionId) > 0) {
      try (var fillSession = session.copy()) {
        var collectionIterator = fillSession.browseCollection(collectionName);
        fillSession.executeInTxBatchesInternal(collectionIterator, (fillTransaction, record) -> {
          if (Thread.interrupted()) {
            throw new CommandExecutionException(session,
                "The index rebuild has been interrupted");
          }

          if (record instanceof EntityImpl entity) {
            ClassIndexManager.reIndex(fillTransaction, entity, this);
            ++stat[1];
          }

          stat[0]++;

          if (iProgressListener != null) {
            iProgressListener.onProgress(
                this, documentNum, (float) (documentNum * 100.0 / documentTotal));
          }
        });
      } catch (Exception e) {
        if (currentTransaction != null) {
          currentTransaction.rollback();
        }
        throw e;
      }
    }

    return stat;
  }

  protected void releaseExclusiveLock() {
    rwLock.writeLock().unlock();
  }

  protected void acquireExclusiveLock() {
    rwLock.writeLock().lock();
  }

  protected void releaseSharedLock() {
    rwLock.readLock().unlock();
  }

  protected void acquireSharedLock() {
    rwLock.readLock().lock();
  }

  protected void onIndexEngineChange(
      DatabaseSessionEmbedded session, IndexHandleState initialState) {
    withOwnedEngine(current -> {
      storage.callIndexEngine(
          false,
          current.engineIdentifier(),
          current.engineReference(),
          engine -> {
            engine.init(session, im);
            return null;
          });
      return null;
    });
  }

  private StaleIndexEngineException staleAfterOwnerRecovery() {
    return staleAfterOwnerRecovery(state());
  }

  private StaleIndexEngineException staleAfterOwnerRecovery(IndexHandleState current) {
    return new StaleIndexEngineException(
        storage.getName(),
        "Index '" + getName() + "' remained stale after owner-bound recovery for descriptor "
            + current.descriptorIdentity());
  }

  /**
   * Indicates search behavior in case of {@link CompositeKey} keys that have less amount of
   * internal keys are used, whether lowest or highest partially matched key should be used. Such
   * keys is allowed to use only in
   */
  public enum PartialSearchMode {
    /**
     * Any partially matched key will be used as search result.
     */
    NONE,
    /**
     * The biggest partially matched key will be used as search result.
     */
    HIGHEST_BOUNDARY,

    /**
     * The smallest partially matched key will be used as search result.
     */
    LOWEST_BOUNDARY
  }

  private static Object enhanceCompositeKey(
      Object key, PartialSearchMode partialSearchMode, IndexDefinition definition) {
    if (!(key instanceof CompositeKey compositeKey)) {
      return key;
    }

    final var keySize = definition.getParamCount();

    if (!(keySize == 1
        || compositeKey.getKeys().size() == keySize
        || partialSearchMode.equals(PartialSearchMode.NONE))) {
      final var fullKey = new CompositeKey(compositeKey);
      var itemsToAdd = keySize - fullKey.getKeys().size();

      final Comparable<?> keyItem;
      if (partialSearchMode.equals(PartialSearchMode.HIGHEST_BOUNDARY)) {
        keyItem = ALWAYS_GREATER_KEY;
      } else {
        keyItem = ALWAYS_LESS_KEY;
      }

      for (var i = 0; i < itemsToAdd; i++) {
        fullKey.addKey(keyItem);
      }

      return fullKey;
    }

    return key;
  }

  public Object enhanceToCompositeKeyBetweenAsc(Object keyTo, boolean toInclusive) {
    PartialSearchMode partialSearchModeTo;
    if (toInclusive) {
      partialSearchModeTo = PartialSearchMode.HIGHEST_BOUNDARY;
    } else {
      partialSearchModeTo = PartialSearchMode.LOWEST_BOUNDARY;
    }

    keyTo = enhanceCompositeKey(keyTo, partialSearchModeTo, getDefinition());
    return keyTo;
  }

  public Object enhanceFromCompositeKeyBetweenAsc(Object keyFrom, boolean fromInclusive) {
    PartialSearchMode partialSearchModeFrom;
    if (fromInclusive) {
      partialSearchModeFrom = PartialSearchMode.LOWEST_BOUNDARY;
    } else {
      partialSearchModeFrom = PartialSearchMode.HIGHEST_BOUNDARY;
    }

    keyFrom = enhanceCompositeKey(keyFrom, partialSearchModeFrom, getDefinition());
    return keyFrom;
  }

  public Object enhanceToCompositeKeyBetweenDesc(Object keyTo, boolean toInclusive) {
    PartialSearchMode partialSearchModeTo;
    if (toInclusive) {
      partialSearchModeTo = PartialSearchMode.HIGHEST_BOUNDARY;
    } else {
      partialSearchModeTo = PartialSearchMode.LOWEST_BOUNDARY;
    }

    keyTo = enhanceCompositeKey(keyTo, partialSearchModeTo, getDefinition());
    return keyTo;
  }

  public Object enhanceFromCompositeKeyBetweenDesc(Object keyFrom, boolean fromInclusive) {
    PartialSearchMode partialSearchModeFrom;
    if (fromInclusive) {
      partialSearchModeFrom = PartialSearchMode.LOWEST_BOUNDARY;
    } else {
      partialSearchModeFrom = PartialSearchMode.HIGHEST_BOUNDARY;
    }

    keyFrom = enhanceCompositeKey(keyFrom, partialSearchModeFrom, getDefinition());
    return keyFrom;
  }

  @Nullable @Override
  public RID getIdentity() {
    return state().descriptorIdentity();
  }
}
