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

package com.jetbrains.youtrackdb.internal.core.tx;

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.api.exception.RecordNotFoundException;
import com.jetbrains.youtrackdb.internal.common.log.LogManager;
import com.jetbrains.youtrackdb.internal.common.profiler.Ticker;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.GlobalMetricsListeners;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.QueryMonitoringMode;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.TransactionMetricsListener;
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.TransactionMonitoringSettings;
import com.jetbrains.youtrackdb.internal.core.YouTrackDBEnginesManager;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.record.RecordOperation;
import com.jetbrains.youtrackdb.internal.core.db.record.record.Blob;
import com.jetbrains.youtrackdb.internal.core.db.record.record.DBRecord;
import com.jetbrains.youtrackdb.internal.core.db.record.record.Edge;
import com.jetbrains.youtrackdb.internal.core.db.record.record.EmbeddedEntity;
import com.jetbrains.youtrackdb.internal.core.db.record.record.Entity;
import com.jetbrains.youtrackdb.internal.core.db.record.record.Identifiable;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.db.record.record.Vertex;
import com.jetbrains.youtrackdb.internal.core.exception.BaseException;
import com.jetbrains.youtrackdb.internal.core.exception.CommandExecutionException;
import com.jetbrains.youtrackdb.internal.core.exception.CommandSQLParsingException;
import com.jetbrains.youtrackdb.internal.core.exception.CommandScriptException;
import com.jetbrains.youtrackdb.internal.core.exception.DatabaseException;
import com.jetbrains.youtrackdb.internal.core.exception.TransactionException;
import com.jetbrains.youtrackdb.internal.core.id.ChangeableIdentity;
import com.jetbrains.youtrackdb.internal.core.id.ChangeableRecordId;
import com.jetbrains.youtrackdb.internal.core.id.IdentityChangeListener;
import com.jetbrains.youtrackdb.internal.core.id.RecordIdInternal;
import com.jetbrains.youtrackdb.internal.core.index.ClassIndexManager;
import com.jetbrains.youtrackdb.internal.core.index.CompositeKey;
import com.jetbrains.youtrackdb.internal.core.index.Index;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass;
import com.jetbrains.youtrackdb.internal.core.metadata.security.Role;
import com.jetbrains.youtrackdb.internal.core.metadata.security.Rule;
import com.jetbrains.youtrackdb.internal.core.query.ResultSet;
import com.jetbrains.youtrackdb.internal.core.record.RecordAbstract;
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl;
import com.jetbrains.youtrackdb.internal.core.serialization.serializer.record.RecordSerializer;
import com.jetbrains.youtrackdb.internal.core.sql.executor.cache.QueryCacheMetrics;
import com.jetbrains.youtrackdb.internal.core.sql.executor.cache.QueryResultCache;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.RecordSerializationContext;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransactionIndexChanges.OPERATION;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Stream;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;

public class FrontendTransactionImpl implements
    IdentityChangeListener, FrontendTransaction {

  @Nonnull
  protected DatabaseSessionEmbedded session;
  // Volatile: the pool-teardown skip detection reads the status from a foreign thread
  // (status == COMMITTING && storageTxThreadId != current thread), and the reads must see the
  // last tx-boundary write in synchronization order — a plain read could observe a stale
  // COMMITTING left over from a prior transaction on this reused object and false-skip. The
  // volatile status write is also the owner's "commit-completion published" half of the Dekker
  // completer handshake (owner writes status, then reads the teardown-intent mark; the pool
  // writes the mark, then re-reads the status).
  protected volatile TXSTATUS status = TXSTATUS.INVALID;

  protected final HashMap<RecordIdInternal, RecordOperation> recordOperations = new HashMap<>();
  private final IdentityHashMap<RecordIdInternal, RecordOperation> recordOperationsIdentityMap =
      new IdentityHashMap<>();
  protected final TreeSet<RecordIdInternal> recordsInTransaction = new TreeSet<>();

  protected final HashMap<RecordIdInternal, RecordOperation> operationsBetweenCallbacks =
      new HashMap<>();
  private final IdentityHashMap<RecordIdInternal,
      RecordOperation> operationsBetweenCallbacksIdentityMap =
          new IdentityHashMap<>();
  private final ArrayList<RecordOperation> operationsForCallbackIteration = new ArrayList<>();

  protected HashMap<RecordIdInternal,
      List<FrontendTransactionRecordIndexOperation>> recordIndexOperations =
          new HashMap<>();
  private final IdentityHashMap<RecordIdInternal,
      List<FrontendTransactionRecordIndexOperation>> recordIndexOperationsIdentityMap =
          new IdentityHashMap<>();

  protected HashMap<String, FrontendTransactionIndexChanges> indexEntries = new HashMap<>();

  protected final HashMap<RecordIdInternal, RecordIdInternal> originalChangedRecordIdMap =
      new HashMap<>();

  protected long id;
  protected int newRecordsPositionsGenerator = -2;
  private final HashMap<String, Object> userData = new HashMap<>();

  private boolean callbacksInProgress = false;
  private boolean beforeCallBacksInProgress = false;

  protected int txStartCounter;
  private final boolean readOnly;
  // Null means no outer begin has completed, even if the registry itself is empty.
  private @Nullable GlobalMetricsListeners.Snapshot globalListenerSnapshot;
  private TransactionMonitoringSettings monitoring = TransactionMonitoringSettings.EMPTY;
  private boolean recordLevelSecurityConditionRan;

  // Monotonic mutation counter. Incremented on every addRecordOperation call (new record or
  // collapse-update of an existing op), so it advances even when the collapse path leaves
  // recordOperations.size() unchanged. The tx-result cache stamps an entry's populateMutationVersion
  // from this value and filters operations by version > that stamp. Transient state with no on-disk
  // footprint; it is never reset (unlike cacheCodeDepth), so a reused transaction object keeps
  // incrementing. That is harmless because the cache is per-transaction (cleared at tx end) and every
  // version comparison is relative to a stamp taken within the same transaction.
  private long mutationVersion;

  // Re-entrancy depth for the tx-result cache lookup-and-view scope. The session brackets the
  // whole cache lookup-and-view path with enter/exit, so a query() issued from inside that scope
  // (e.g. a user-defined function in a WHERE clause) observes depth > 0 and bypasses the cache,
  // falling back to uncached execution. This is the sole re-entrancy guard: it brackets lookup,
  // delta build, and view construction, so a nested query() rejects before lookup runs a second
  // time. Transient per-tx owner-thread-only state with no on-disk footprint; resets to 0 with the
  // transaction.
  private int cacheCodeDepth;

  // The per-transaction query-result cache. Lazily created on first access only when the
  // youtrackdb.query.txResultCache.enabled flag is set; stays null for the whole transaction when the
  // flag is off, which is the zero-behaviour-change compatibility floor. Transient per-tx state with
  // no on-disk footprint; cleared on begin (fresh tx) and on every tx-end path (commit/rollback/close).
  @Nullable private QueryResultCache queryResultCache;

  // Latches the per-transaction "is the cache enabled?" decision so the disabled path costs a single
  // boolean read after the first access instead of re-reading the global config flag on every query().
  // false until getQueryResultCache() first resolves the flag; once true, queryResultCache is either the
  // live cache (enabled) or stays null forever (disabled). Reset on fresh-tx begin so a config toggle
  // between transactions on a reused object is observed. Transient owner-thread-only state.
  private boolean cacheResolved;

  private final RecordSerializationContext recordSerializationContext =
      new RecordSerializationContext();
  private AtomicOperation atomicOperation;

  // Only bulk-query closure is deferred through the remaining transaction cleanup.
  private Throwable queryCloseFailure;

  // Thread that called startStorageTx() and incremented the per-thread activeTxCount.
  // Pool shutdown may close a session from a different thread than the one that began the tx;
  // in that case tsMin belongs to the originating thread's TsMinHolder and must not be reset.
  // Volatile for the same reason as status: the pool-teardown skip detection compares it against
  // the pool thread's own id from a foreign thread.
  private volatile long storageTxThreadId;

  /**
   * Asserts that the current thread is the one that started this transaction. All transactional
   * operations (begin, commit, read, write, delete) must happen on the originating thread.
   *
   * <p>Excluded from this check: {@link #close()} and {@link #rollbackInternal()}, which may
   * be called cross-thread during pool shutdown ({@code DatabaseSessionEmbeddedPooled.realClose}).
   */
  private void assertOnOwningThread() {
    assert storageTxThreadId == 0
        || storageTxThreadId == Thread.currentThread().threadId()
        : "Transaction used from thread " + Thread.currentThread().threadId()
            + " but was started on thread " + storageTxThreadId;
  }

  /**
   * Whether this transaction is mid-commit on a thread other than the caller's — the
   * skip-protocol detection a pool teardown runs before tearing down a checked-out session.
   * Both fields are volatile, so a foreign reader sees the last tx-boundary writes; the residual
   * TOCTOU is the accepted one (late-skip = the commit already finished, the owner's completer or
   * the pool's re-validation fall-through handles teardown; late-rollback = today's behavior).
   */
  public boolean isCommittingOnForeignThread() {
    return status == TXSTATUS.COMMITTING
        && storageTxThreadId != 0
        && storageTxThreadId != Thread.currentThread().threadId();
  }

  public FrontendTransactionImpl(final DatabaseSessionEmbedded iDatabase) {
    this(iDatabase, false);
  }

  public FrontendTransactionImpl(@Nonnull final DatabaseSessionEmbedded session, boolean readOnly) {
    this.session = session;
    this.id = ThreadLocalRandom.current().nextLong(Long.MAX_VALUE);
    this.readOnly = readOnly;
  }

  public FrontendTransactionImpl(@Nonnull final DatabaseSessionEmbedded session, long txId,
      boolean readOnly) {
    this.session = session;
    this.id = txId;
    this.readOnly = readOnly;
  }

  protected FrontendTransactionImpl(@Nonnull final DatabaseSessionEmbedded session, long id) {
    this.session = session;
    this.id = id;
    readOnly = false;
  }

  @Override
  public int beginInternal() {
    assertOnOwningThread();
    if (txStartCounter < 0) {
      throw new TransactionException(session, "Invalid value of TX counter: " + txStartCounter);
    }
    if (callbacksInProgress) {
      throw new TransactionException(session,
          "Callback processing is in progress. Cannot start a new transaction.");
    }

    if (txStartCounter == 0) {
      // Commit callbacks can re-enter at depth zero while the outer capture is still live.
      var listenerSnapshot = globalListenerSnapshot;
      if (listenerSnapshot == null) {
        listenerSnapshot = GlobalMetricsListeners.snapshot();
      }
      recordLevelSecurityConditionRan = false;
      status = TXSTATUS.BEGUN;

      session.transactionMeters()
          .totalTransactions()
          .record();
      var localCache = session.getLocalCache();
      localCache.unloadNotModifiedRecords();
      localCache.clear();

      var storage = session.getStorage();
      atomicOperation = storage.startStorageTx();
      storageTxThreadId = Thread.currentThread().threadId();

      // Wipe any cache state carried over from a prior transaction on this reused transaction object.
      // Placed inside the txStartCounter == 0 guard so a nested begin() (counter already positive)
      // does not clear a cache populated by the live outer transaction. The re-entrancy depth counter
      // is reset too: it is within-tx scope with no meaning across the tx boundary, and a view that was
      // abandoned (GC'd before close) or stranded by a mid-iteration exception in a prior transaction
      // could otherwise leave it above zero and silently disable the cache for this reused object. The
      // resolved-flag latch is dropped so the enabled decision is re-made for the fresh transaction.
      if (queryResultCache != null) {
        queryResultCache.clear();
      }
      cacheCodeDepth = 0;
      cacheResolved = false;
      globalListenerSnapshot = listenerSnapshot;
    } else {
      if (status == TXSTATUS.ROLLED_BACK || status == TXSTATUS.ROLLBACKING) {
        throw new RollbackException(
            "Impossible to start a new transaction because the current was rolled back");
      }
    }

    txStartCounter++;

    assert status == TXSTATUS.BEGUN
        : "Transaction status must be BEGUN after beginInternal, but was " + status;
    assert txStartCounter > 0
        : "txStartCounter must be positive after begin, but was " + txStartCounter;
    assert atomicOperation != null
        : "atomicOperation must be initialized after begin";

    return txStartCounter;
  }

  /// Returns the listener membership from outer begin until close.
  /// Close resets the selection to the empty snapshot.
  /// Keep the returned reference before close if you need the membership afterward.
  @Nonnull
  public GlobalMetricsListeners.Snapshot globalListenerSnapshot() {
    return globalListenerSnapshot == null ? GlobalMetricsListeners.EMPTY : globalListenerSnapshot;
  }

  @Override
  public TransactionMonitoringSettings monitoringSettings() {
    return monitoring;
  }

  /// Attaches the wrapper's settings to this open frontend until frontend close.
  /// The wrapper retains its completed settings through Gremlin status notification and teardown.
  public void setMonitoringSettings(TransactionMonitoringSettings settings) {
    monitoring = settings;
  }

  @Override
  public String getFallbackTrackingId() {
    return Long.toString(id);
  }

  @Override
  public Map<RID, RID> commitInternal() {

    assertOnOwningThread();
    checkTransactionValid();

    if (status == TXSTATUS.ROLLED_BACK || status == TXSTATUS.ROLLBACKING) {
      if (status == TXSTATUS.ROLLBACKING) {
        rollbackInternal();
      }

      throw new RollbackException(
          "Given transaction was rolled back, and thus cannot be committed.");
    }

    if (txStartCounter < 0) {
      throw new TransactionException(session.getDatabaseName(),
          "Invalid value of tx counter: " + txStartCounter);
    }
    if (txStartCounter == 1) {
      preProcessRecordsAndExecuteCallCallbacks();
    }
    txStartCounter--;

    if (txStartCounter == 0) {
      return doCommit();
    } else {
      if (txStartCounter < 0) {
        throw new TransactionException(session,
            "Transaction was committed more times than it was started.");
      }
    }

    return null;
  }

  @Override
  public RecordAbstract getRecord(final RID rid) {
    assertOnOwningThread();
    final var e = getRecordEntry(rid);
    if (e != null) {
      if (e.type == RecordOperation.DELETED) {
        return null;
      } else {
        assert e.record.getSession() == session;
        return e.record;
      }
    }
    return null;
  }

  @Override
  public void clearIndexEntries() {
    indexEntries.clear();
    recordIndexOperations.clear();
  }

  @Override
  public List<String> getInvolvedIndexes() {
    List<String> list = null;
    for (var indexName : indexEntries.keySet()) {
      if (list == null) {
        list = new ArrayList<>();
      }
      list.add(indexName);
    }
    return list;
  }

  @Override
  public Map<String, FrontendTransactionIndexChanges> getIndexOperations() {
    return indexEntries;
  }

  @Override
  public FrontendTransactionIndexChanges getIndexChangesInternal(final String indexName) {
    return getIndexChanges(indexName);
  }

  @Override
  public void addIndexEntry(
      final Index index,
      final String iIndexName,
      final OPERATION iOperation,
      final Object key,
      final Identifiable value) {
    index.refreshForFreshWork(this);
    stageIndexEntry(index, iIndexName, iOperation, key, value);
  }

  @Override
  public void stageIndexEntry(
      final Index index,
      final String iIndexName,
      final OPERATION iOperation,
      final Object key,
      final Identifiable value) {
    // index changes are tracked on server in case of client-server deployment
    assert session.getStorage() instanceof AbstractStorage;

    try {
      var indexEntry = indexEntries.get(iIndexName);
      if (indexEntry == null) {
        indexEntry = new FrontendTransactionIndexChanges(index);
        indexEntries.put(iIndexName, indexEntry);
      }

      if (iOperation == OPERATION.CLEAR) {
        indexEntry.setCleared();
      } else {
        var changes = indexEntry.getChangesPerKey(key);
        changes.add(value, iOperation);

        if (changes.key == key
            && key instanceof ChangeableIdentity changeableIdentity
            && changeableIdentity.canChangeIdentity()) {
          changeableIdentity.addIdentityChangeListener(indexEntry);
        }

        if (value == null) {
          return;
        }

        var transactionIndexOperations =
            recordIndexOperations.get((RecordIdInternal) value.getIdentity());

        if (transactionIndexOperations == null) {
          transactionIndexOperations = new ArrayList<>();
          recordIndexOperations.put(((RecordIdInternal) value.getIdentity()).copy(),
              transactionIndexOperations);
        }

        transactionIndexOperations.add(
            new FrontendTransactionRecordIndexOperation(iIndexName, key, iOperation));
      }
    } catch (Exception e) {
      rollbackInternal();
      throw e;
    }
  }

  /**
   * Buffer sizes index changes to be flushed at commit time.
   */
  @Override
  public FrontendTransactionIndexChanges getIndexChanges(final String iIndexName) {
    return indexEntries.get(iIndexName);
  }

  @Override
  public int amountOfNestedTxs() {
    return txStartCounter;
  }

  @Override
  public void rollbackInternal() {
    var closeFailure = rollbackInternalAndGetCloseFailure();
    if (closeFailure instanceof Error error) {
      throw error;
    }
    if (closeFailure instanceof RuntimeException failure) {
      throw failure;
    }
  }

  /** Completes every nesting level when session teardown leaves rollback unfinished. */
  public void finishRollbackForSessionClose() {
    txStartCounter = 0;
    // ROLLBACKING skips the before-rollback work that can already have failed. The common close
    // boundary still clears records, releases the storage operation and runs completion callbacks.
    rollbackInternal();
  }

  // Returns only the deferred bulk-close failure. Listener and other cleanup failures escape.
  private @Nullable Throwable rollbackInternalAndGetCloseFailure() {
    if (txStartCounter < 0) {
      throw new TransactionException(session, "Invalid value of TX counter");
    }

    switch (status) {
      case ROLLBACKING -> {
        //do nothing
      }
      case ROLLED_BACK -> {
        throw new IllegalStateException("Transaction is already rolled back");
      }
      case BEGUN, COMMITTING -> {
        status = TXSTATUS.ROLLBACKING;

        if (isWriteTransaction()) {
          session.transactionMeters()
              .writeRollbackTransactions()
              .record();
        }

        //There are could be exceptions during session opening
        // that will force to rollback of txs started during this process.
        //Session is active only if it is opened successfully.
        if (session.isActiveOnCurrentThread()) {
          session.beforeRollbackOperations();
        }

        invalidateChangesInCacheDuringRollback();
        clear(false);
      }
      case INVALID, COMPLETED -> {
        throw new IllegalStateException("Transaction is in invalid state: " + status);
      }
      default -> {
        throw new IllegalStateException("Transaction is in unknown state: " + status);
      }
    }

    if (txStartCounter > 0) {
      txStartCounter--;
    }

    if (txStartCounter == 0) {
      Throwable closeFailure = null;
      try {
        close();
        status = TXSTATUS.ROLLED_BACK;
      } catch (RuntimeException | Error failure) {
        // closeInternal sets ROLLED_BACK only after cleanup completes with a bulk-close failure.
        // An unrelated cleanup failure stays immediate and does not run the completion callbacks.
        if (status != TXSTATUS.ROLLED_BACK) {
          throw failure;
        }
        closeFailure = failure;
      }

      try {
        assert atomicOperation == null
            : "atomicOperation must be null after rollback close";
        assert recordOperations.isEmpty()
            : "recordOperations must be cleared after rollback, but had "
                + recordOperations.size() + " entries";

        // Rollbacks during session opening can finish before the session becomes active.
        if (session.isActiveOnCurrentThread()) {
          session.afterRollbackOperations();
        }
      } catch (RuntimeException | Error failure) {
        if (closeFailure != null && closeFailure != failure) {
          failure.addSuppressed(closeFailure);
        }
        throw failure;
      }
      return closeFailure;
    }
    return null;
  }

  private void invalidateChangesInCacheDuringRollback() {
    for (final var v : recordOperations.values()) {
      final var rec = v.record;
      rec.unsetDirty();
      rec.unload();
    }

    var localCache = session.getLocalCache();
    localCache.unloadRecords();
    localCache.clear();
  }

  @Override
  public boolean exists(@Nonnull RID rid) {
    return session.exists(this, rid);
  }

  public void checkRecordLookupState(DatabaseSessionEmbedded caller) {
    if (caller != session) {
      throw new IllegalArgumentException("Transaction belongs to another database session");
    }
    assertOnOwningThread();
    checkTransactionValid();
  }

  @Override
  public @Nonnull RecordAbstract loadRecord(RID rid) {
    assertOnOwningThread();
    checkTransactionValid();

    if (isDeletedInTx(rid)) {
      throw new RecordNotFoundException(session, rid);
    }
    final var txRecord = getRecord(rid);
    if (txRecord != null) {
      return txRecord;
    }

    // DELEGATE TO THE STORAGE, NO TOMBSTONES SUPPORT IN TX MODE
    var record = session.executeReadRecord((RecordIdInternal) rid, null, true);

    assert record.getSession() == session
        : "Loaded record's session must match the transaction's session. Record: " + rid;

    return record;
  }

  @Override
  public void deleteRecord(final RecordAbstract record) {
    assertOnOwningThread();

    assert record.getSession() == session
        : "Deleted record's session must match the transaction's session. Record: "
            + record.getIdentity();

    try {
      addRecordOperation(record, RecordOperation.DELETED);
      //execute it here because after this operation record will be unloaded
      preProcessRecordsAndExecuteCallCallbacks();
    } catch (Exception e) {
      rollbackInternal();
      throw e;
    }
  }

  @Override
  public String toString() {
    return "FrontendTransactionOptimistic [id="
        + id
        + ", status="
        + status
        + ", recEntries="
        + recordOperations.size()
        + ", idxEntries="
        + indexEntries.size()
        + ']';
  }

  @Override
  public void setStatus(final TXSTATUS iStatus) {
    status = iStatus;
  }

  @Override
  @SuppressWarnings("ReferenceEquality") // Intentional identity checks: same record/txEntry instance
  public void addRecordOperation(RecordAbstract record, byte status) {
    assertOnOwningThread();
    if (readOnly) {
      throw new DatabaseException(session, "Transaction is read-only");
    }

    RecordOperation txEntry;
    try {
      if (record.isUnloaded()) {
        throw new DatabaseException(session,
            "Record "
                + record
                + " is not bound to session, please call "
                + Transaction.class.getSimpleName()
                + ".load(record) before changing it");
      }
      if (record.isEmbedded()) {
        throw new DatabaseException(session,
            "Record "
                + record
                + " is embedded and can not added to list of records to be saved");
      }
      checkTransactionValid();
      var rid = record.getIdentity();

      if (rid.getCollectionId() == RID.COLLECTION_ID_INVALID) {
        var collectionId = session.assignAndCheckCollection(record);
        if (rid instanceof ChangeableRecordId changeableRecordId) {
          changeableRecordId.setCollectionAndPosition(collectionId, newRecordsPositionsGenerator--);
        } else {
          throw new DatabaseException(session,
              "Provided record is not new and its identity can not be changed");
        }
      } else if (!rid.isValidPosition()) {
        if (rid instanceof ChangeableRecordId changeableRecordId) {
          changeableRecordId.setCollectionPosition(newRecordsPositionsGenerator--);
        } else {
          throw new DatabaseException(session,
              "Provided record is not new and its identity can not be changed");
        }
      }

      txEntry = getRecordEntry(rid);
      try {
        if (txEntry == null) {
          if (rid.isTemporary() && status == RecordOperation.UPDATED) {
            throw new IllegalStateException(
                "Temporary records can not be added to the transaction");
          }

          if (record.txEntry != null) {
            throw new TransactionException(session,
                "Record is already in transaction with different associated transaction entry");
          }

          txEntry = new RecordOperation(record, status);
          record.txEntry = txEntry;

          recordOperations.put(record.getIdentity(), txEntry);
          recordsInTransaction.add(record.getIdentity());

          // Stamp the new operation with the next mutation version. The increment lives inside the
          // outer rollback try, so an increment preceding an early throw is benign: rollback ends
          // the tx and the cache is cleared, discarding the stamp.
          txEntry.version = ++mutationVersion;

          if (rid instanceof ChangeableIdentity changeableIdentity
              && changeableIdentity.canChangeIdentity()) {
            changeableIdentity.addIdentityChangeListener(this);
          }
        } else {
          if (txEntry.record != record) {
            final var desc = switch (record) {
              case Entity entity -> entity.getSchemaClassName();
              case Blob ignored -> "BLOB";
              default -> record.getClass().getSimpleName(); // in case we extend our hierarchy
            };
            throw new TransactionException(session,
                "Found record in transaction with the same RID but different instance: " +
                    desc + " " + record.getIdentity());
          }
          if (record.txEntry != txEntry) {
            throw new TransactionException(session,
                "Record is already in transaction with different associated transaction entry");
          }

          switch (txEntry.type) {
            case RecordOperation.UPDATED -> {
              if (status == RecordOperation.DELETED) {
                txEntry.type = RecordOperation.DELETED;
              } else if (status == RecordOperation.CREATED) {
                throw new IllegalStateException(
                    "Invalid operation, record can not be created as it is already updated");
              }
            }
            case RecordOperation.DELETED ->
                throw new IllegalStateException(
                    "Invalid operation, record can not be updated, created or deleted"
                        + " as it is already deleted");
            case RecordOperation.CREATED -> {
              if (status == RecordOperation.DELETED) {
                txEntry.type = RecordOperation.DELETED;
              } else if (status == RecordOperation.CREATED) {
                throw new IllegalStateException(
                    "Invalid operation, record can not be created as it is already created");
              }
            }
          }

          // Re-stamp the collapsed operation so version always reflects the latest mutation for
          // this RID, even when the collapse leaves recordOperations.size() unchanged (e.g.
          // UPDATED -> DELETED). The cache's version > populateMutationVersion filter depends on
          // this being the timestamp of the most recent change, not the first.
          txEntry.version = ++mutationVersion;
        }
      } catch (final Exception e) {
        throw BaseException.wrapException(
            new DatabaseException(session,
                "Error on execution of operation on record " + record.getIdentity()),
            e, session);
      }

      assert txEntry.recordBeforeCallBackDirtyCounter <= record.getDirtyCounter();
      if (txEntry.recordBeforeCallBackDirtyCounter < record.getDirtyCounter()) {
        operationsBetweenCallbacks.put(record.getIdentity(), txEntry);
      }
    } catch (Exception e) {
      rollbackInternal();
      throw e;
    }

  }

  // Override only on a single test transaction. Production always uses the engine ticker.
  Ticker ticker() {
    return YouTrackDBEnginesManager.instance().getTicker();
  }

  private Map<RID, RID> doCommit() {
    if (status == TXSTATUS.ROLLED_BACK || status == TXSTATUS.ROLLBACKING) {
      if (status == TXSTATUS.ROLLBACKING) {
        rollbackInternal();
      }

      throw new RollbackException(
          "Given transaction was rolled back, and thus cannot be committed.");
    }

    var result = new HashMap<RID, RID>(originalChangedRecordIdMap.size());
    var write = isWriteTransaction();
    var monitor = write ? startCommitMonitoring() : null;
    status = TXSTATUS.COMMITTING;
    if (write) {
      try {
        session.internalCommit(this);
      } catch (Exception failure) {
        // Rollback and its cleanup precede failure timing and delivery.
        var closeFailure = rollbackInternalAndGetCloseFailure();
        if (closeFailure != null && failure != closeFailure) {
          failure.addSuppressed(closeFailure);
        }
        if (monitor != null) {
          try {
            notifyCommitListeners(monitor, failure);
          } catch (Error reportingFailure) {
            suppressIfPossible(reportingFailure, failure);
            throw reportingFailure;
          }
        }
        throw failure;
      }
    }

    // Storage returned. No reporting or after-commit failure may initiate rollback here.
    Throwable postCommitFailure = null;
    try {
      if (monitor != null) {
        notifyCommitListeners(monitor, null);
      }
      if (write) {
        try {
          result.putAll(originalChangedRecordIdMap);
          session.transactionMeters().writeTransactions().record();
          session.afterCommitOperations(result);
        } catch (Exception | LinkageError | AssertionError failure) {
          try {
            LogManager.instance().error(this,
                "After-commit work failed with %s", null, failure.getClass().getName());
          } catch (VirtualMachineError | ThreadDeath reportingFailure) {
            suppressIfPossible(reportingFailure, failure);
            throw reportingFailure;
          } catch (Throwable loggingFailure) {
            // A recoverable diagnostic failure does not change the caller's success.
          }
        }
      }
    } catch (RuntimeException | Error failure) {
      postCommitFailure = failure;
      throw failure;
    } finally {
      try {
        close();
        status = TXSTATUS.COMPLETED;
      } catch (RuntimeException | Error closeFailure) {
        if (postCommitFailure == null) {
          throw closeFailure;
        }
        suppressIfPossible(postCommitFailure, closeFailure);
      }
    }

    assert txStartCounter == 0
        : "txStartCounter must be 0 after successful commit, but was " + txStartCounter;
    assert atomicOperation == null
        : "atomicOperation must be null after close";

    return result;
  }

  private static void suppressIfPossible(Throwable primary, Throwable secondary) {
    if (primary != secondary) {
      try {
        primary.addSuppressed(secondary);
      } catch (Throwable ignored) {
        // Suppression is best effort, even if the VM cannot allocate the exception list.
      }
    }
  }

  private @Nullable CommitMonitor startCommitMonitoring() {
    var globals = globalListenerSnapshot().transactionListeners();
    var settings = monitoringSettings();
    if (globals.isEmpty() && !settings.hasTransactionListeners()) {
      return null;
    }
    return captureCommitMonitor(globals, settings);
  }

  private CommitMonitor captureCommitMonitor(List<TransactionMetricsListener> globals,
      TransactionMonitoringSettings settings) {
    var mode = settings.mode();
    var explicitId = settings.getExplicitTrackingId();
    var details = new CommitDetails(explicitId != null ? explicitId : getFallbackTrackingId(),
        explicitId);
    var locals = settings.transactionListeners();
    if (mode == QueryMonitoringMode.LIGHTWEIGHT) {
      var clock = ticker();
      return new CommitMonitor(globals, locals, details, mode,
          clock.approximateCurrentTimeMillis(), clock.approximateNanoTime());
    }
    return new CommitMonitor(globals, locals, details, mode,
        System.currentTimeMillis(), System.nanoTime());
  }

  private void notifyCommitListeners(CommitMonitor monitor, @Nullable Exception cause) {
    var endNanos = monitor.mode() == QueryMonitoringMode.LIGHTWEIGHT
        ? ticker().approximateNanoTime() : System.nanoTime();
    var durationNanos = endNanos - monitor.startNanos();
    session.beginCommitOutcomeListenerDispatch();
    try {
      notifyCommitListeners(monitor.globals(), monitor, durationNanos, cause);
      notifyCommitListeners(monitor.locals(), monitor, durationNanos, cause);
    } finally {
      session.endCommitOutcomeListenerDispatch();
    }
  }

  private void notifyCommitListeners(List<TransactionMetricsListener> listeners,
      CommitMonitor monitor, long durationNanos, @Nullable Exception cause) {
    for (var listener : listeners) {
      try {
        if (cause == null) {
          listener.writeTransactionCommitted(monitor.details(), monitor.startMillis(),
              durationNanos);
        } else {
          listener.writeTransactionFailed(monitor.details(), monitor.startMillis(), durationNanos,
              cause);
        }
      } catch (Exception | LinkageError | AssertionError failure) {
        try {
          // The throwable can contain operation data. The log needs only class names.
          LogManager.instance().error(this, "Write-commit listener %s failed with %s", null,
              listener.getClass().getName(), failure.getClass().getName());
        } catch (VirtualMachineError | ThreadDeath fatal) {
          throw fatal;
        } catch (Throwable loggingFailure) {
          // A diagnostic failure must not interrupt delivery.
        }
      }
    }
  }

  private record CommitMonitor(List<TransactionMetricsListener> globals,
      List<TransactionMetricsListener> locals, CommitDetails details, QueryMonitoringMode mode,
      long startMillis, long startNanos) {
  }

  private record CommitDetails(String getTransactionTrackingId,
      @Nullable String getExplicitTrackingId)
      implements TransactionMetricsListener.TransactionDetails {
  }

  @Override
  public boolean isScheduledForCallbackProcessing(RecordIdInternal rid) {
    if (operationsBetweenCallbacks.containsKey(rid)) {
      return true;
    }

    for (var operation : operationsForCallbackIteration) {
      if (operation.record.getIdentity().equals(rid)) {
        return true;
      }
    }

    return false;
  }

  @Override
  public void preProcessRecordsAndExecuteCallCallbacks() {
    if (beforeCallBacksInProgress) {
      throw new IllegalStateException(
          "Callback processing is in progress, if you trigger this operation"
              + " in beforeCallBackXXX trigger please move it to the afterCallBackXXX trigger.");
    }

    if (operationsBetweenCallbacks.isEmpty()) {
      return;
    }

    ArrayList<RecordIdInternal> newDeletedRecords = null;
    callbacksInProgress = true;
    try {
      var serializer = session.getSerializer();
      while (!operationsBetweenCallbacks.isEmpty()) {
        var recordOperationsToCallback = operationsBetweenCallbacks.values();
        operationsForCallbackIteration.clear();

        for (var recordOperationToCallback : recordOperationsToCallback) {
          var dirtyCounter = recordOperationToCallback.record.getDirtyCounter();
          assert dirtyCounter >= recordOperationToCallback.recordBeforeCallBackDirtyCounter;

          if (recordOperationToCallback.recordBeforeCallBackDirtyCounter < dirtyCounter) {
            operationsForCallbackIteration.add(recordOperationToCallback);
          }
        }

        beforeCallBacksInProgress = true;
        try {
          operationsBetweenCallbacks.clear();

          operationsForCallbackIteration.sort(
              Comparator.<RecordOperation>comparingInt(recordOperation -> recordOperation.type)
                  .reversed());

          for (var recordOperation : operationsForCallbackIteration) {
            //operations are processed and deleted from the map
            preProcessRecordOperationAndExecuteBeforeCallbacks(recordOperation, serializer);

            if (recordOperation.type == RecordOperation.DELETED
                && recordOperation.record.getIdentity().isNew()) {
              if (newDeletedRecords == null) {
                newDeletedRecords = new ArrayList<>();
              }

              newDeletedRecords.add(recordOperation.getRecordId());
            }
          }
        } finally {
          beforeCallBacksInProgress = false;
        }

        var postCallBackOperations = new ArrayList<>(operationsForCallbackIteration);
        operationsForCallbackIteration.clear();

        for (var recordOperation : postCallBackOperations) {
          callAfterCallbacks(recordOperation);
        }
      }
    } finally {
      callbacksInProgress = false;
    }

    if (newDeletedRecords != null) {
      for (var recordId : newDeletedRecords) {
        recordOperations.remove(recordId);
        recordsInTransaction.remove(recordId);

        if (recordId instanceof ChangeableIdentity changeableIdentity) {
          changeableIdentity.removeIdentityChangeListener(this);
        }
      }
    }

    assert operationsForCallbackIteration.isEmpty();
  }

  @Override
  public boolean isCallBackProcessingInProgress() {
    return beforeCallBacksInProgress;
  }

  private void preProcessRecordOperationAndExecuteBeforeCallbacks(RecordOperation recordOperation,
      RecordSerializer serializer) {
    var record = recordOperation.record;
    var collectionName = session.getCollectionNameById(record.getIdentity().getCollectionId());

    if (recordOperation.type == RecordOperation.CREATED
        || recordOperation.type == RecordOperation.UPDATED) {
      String className = null;
      EntityImpl entityImpl = null;
      if (recordOperation.record instanceof EntityImpl entity) {
        entityImpl = entity;
        className = entity.getSchemaClassName();
        if (recordOperation.recordBeforeCallBackDirtyCounter != record.getDirtyCounter()) {
          entity.checkClass(session);
          entity.checkAllMultiValuesAreTrackedVersions();

          if (recordOperation.type == RecordOperation.CREATED) {
            if (className != null) {
              session.checkSecurity(Rule.ResourceGeneric.CLASS, Role.PERMISSION_CREATE,
                  className);
            }
          } else {
            // UPDATE: CHECK ACCESS ON SCHEMA CLASS NAME (IF ANY)
            if (className != null) {
              session.checkSecurity(Rule.ResourceGeneric.CLASS, Role.PERMISSION_UPDATE,
                  className);
            }
          }
        }

        entity.recordSerializer = serializer;
      }

      recordOperation.record.processingInCallback = true;
      try {
        if (recordOperation.type == RecordOperation.CREATED) {
          if (recordOperation.recordBeforeCallBackDirtyCounter == 0) {
            if (className != null) {
              ClassIndexManager.checkIndexesAfterCreate(entityImpl, this);
            }
            session.beforeCreateOperations(record, collectionName);
          } else {
            if (className != null) {
              ClassIndexManager.checkIndexesAfterUpdate(entityImpl, this);
            }
            session.beforeUpdateOperations(record, collectionName);
          }
        } else {
          if (className != null) {
            ClassIndexManager.checkIndexesAfterUpdate(entityImpl, this);
          }
          session.beforeUpdateOperations(record, collectionName);
        }
      } finally {
        recordOperation.record.processingInCallback = false;
      }

    } else if (recordOperation.type == RecordOperation.DELETED) {
      String className = null;
      EntityImpl entityImpl = null;

      if (recordOperation.record instanceof EntityImpl entity) {
        entityImpl = entity;
        className = entity.getSchemaClassName();
        entity.checkClass(session);

        if (className != null) {
          session.checkSecurity(Rule.ResourceGeneric.CLASS, Role.PERMISSION_DELETE,
              className);
        }
      }

      recordOperation.record.processingInCallback = true;
      try {
        if (className != null) {
          ClassIndexManager.checkIndexesAfterDelete(entityImpl, this);
        }
        session.beforeDeleteOperations(record, collectionName);
      } finally {
        recordOperation.record.processingInCallback = false;
      }

    } else {
      throw new IllegalStateException(
          "Invalid record operation type " + recordOperation.type);
    }

    if (record instanceof EntityImpl entity) {
      entity.clearTrackData();
    }

    recordOperation.recordBeforeCallBackDirtyCounter = record.getDirtyCounter();
  }

  private void callAfterCallbacks(RecordOperation recordOperation) {
    var record = recordOperation.record;

    switch (recordOperation.type) {
      case RecordOperation.CREATED -> {
        if (recordOperation.recordPostCallBackDirtyCounter == 0) {
          session.afterCreateOperations(record);
        } else {
          session.afterUpdateOperations(record);
        }
      }
      case RecordOperation.UPDATED -> session.afterUpdateOperations(record);
      case RecordOperation.DELETED -> session.afterDeleteOperations(record);
    }

    recordOperation.recordPostCallBackDirtyCounter = record.getDirtyCounter();
  }

  @Override
  public void close() {
    try {
      closeInternal();
    } finally {
      // Owner-as-completer for the pool-teardown skip, strictly AFTER the transaction's own
      // close (the mutex was released by closeInternal's finally, so the completer's own release
      // pass is a no-op via the atomic claim). Runs on both the commit and rollback outcomes
      // (close() is the common boundary) and is throw-isolated inside, so a deferred-teardown
      // failure can never mask the commit outcome. A tx-close reached from inside internalClose's
      // own rollback is filtered by the session's in-progress guard.
      session.completeDeferredTeardownAfterTxClose();
    }
  }

  private void closeInternal() {
    try {
      var finalStatus = status == TXSTATUS.COMMITTING ? TXSTATUS.COMPLETED
          : status == TXSTATUS.ROLLBACKING ? TXSTATUS.ROLLED_BACK : TXSTATUS.INVALID;
      Throwable clearFailure = null;
      try {
        try {
          clear(finalStatus == TXSTATUS.COMPLETED);
        } catch (RuntimeException | Error failure) {
          if (finalStatus != TXSTATUS.COMPLETED) {
            throw failure;
          }
          // Finish closing a committed transaction even if its record or cache cleanup failed.
          clearFailure = failure;
        }

        if (atomicOperation != null) {
          try {
            atomicOperation.deactivate();
            if (storageTxThreadId == Thread.currentThread().threadId()) {
              session.getStorage().resetTsMin();
            }
          } finally {
            // Ensure atomicOperation is always nulled even if deactivate() or
            // resetTsMin() throws. Without this, a secondary rollbackInternal()
            // call (triggered by close-listeners in
            // DatabaseSessionEmbedded.internalClose() after the exception is
            // caught at its rollback() call) would observe a stale non-null
            // atomicOperation.
            atomicOperation = null;
            storageTxThreadId = 0;
          }
        }
        session.setNoTxMode();
        status = TXSTATUS.INVALID;
      } catch (RuntimeException | Error failure) {
        if (clearFailure != null) {
          suppressIfPossible(failure, clearFailure);
        }
        throw failure;
      } finally {
        if (finalStatus == TXSTATUS.COMPLETED) {
          // Do not let session commit recovery roll back a write whose storage commit returned.
          status = finalStatus;
        }
        // Outermost transaction frame is now closed (close() is reached only at the base nesting
        // level, from both the commit and the rollback paths, so this fires exactly once per
        // transaction). If this transaction engaged the metadata-write mutex on its first schema/index
        // write, release the permit now. The release sits in a finally so a throw from the teardown
        // above (clear() or the atomicOperation.deactivate()/resetTsMin() block, whose inner finally
        // only nulls atomicOperation and does not swallow the throwable) cannot strand the single
        // permit and freeze every later schema writer. The release is a no-op when nothing was
        // engaged and races any foreign teardown's release pass safely: all releasers funnel through
        // the session-level atomic ordinal claim, and the mutex's (session, ordinal) CAS is the
        // second belt, so the permit is never double-released.
        session.releaseMetadataWriteMutexForTx();
      }
      var failure = clearFailure != null ? clearFailure : queryCloseFailure;
      if (failure != null) {
        // Commit/rollback callers cannot set their final status after a thrown close failure.
        status = finalStatus;
        if (failure instanceof Error error) {
          throw error;
        }
        throw (RuntimeException) failure;
      }
    } catch (RuntimeException | Error failure) {
      if (queryCloseFailure != null && queryCloseFailure != failure) {
        failure.addSuppressed(queryCloseFailure);
      }
      throw failure;
    } finally {
      globalListenerSnapshot = null;
      monitoring = TransactionMonitoringSettings.EMPTY;
      // A later cleanup failure must not leave a bulk failure for a subsequent close.
      queryCloseFailure = null;
    }
  }

  private void clear(boolean committed) {
    try {
      session.closeActiveQueries();
    } catch (RuntimeException | Error failure) {
      if (queryCloseFailure == null) {
        queryCloseFailure = failure;
      } else if (queryCloseFailure != failure) {
        queryCloseFailure.addSuppressed(failure);
      }
    }

    Throwable cacheFailure = null;
    try {
      // Tx-end cache sink: drop every cached entry and close its paused stream. Runs after
      // closeActiveQueries() has already closed the consumer-facing views, so a view's stream may
      // already be closed; the entry's stream is the shared IdempotentExecutionStream wrapper, whose
      // second close is a no-op, so this closes each underlying stream exactly once. Idempotent: a
      // second clear() (e.g. close after rollback) finds an empty cache.
      if (queryResultCache != null) {
        try {
          queryResultCache.clear();
        } catch (RuntimeException | Error failure) {
          if (!committed) {
            throw failure;
          }
          // Record cleanup does not need the query cache. Finish it before reporting the failure.
          cacheFailure = failure;
        }
      }

      final var dbCache = session.getLocalCache();
      for (var txEntry : recordOperations.values()) {
        var record = txEntry.record;

        if (!record.isUnloaded()) {
          if (record instanceof EntityImpl entity) {
            entity.clearTransactionTrackData();
          }

          record.txEntry = null;
          record.unsetDirty();
          record.unload();
        }
      }

      dbCache.unloadRecords();
      dbCache.clear();

      clearUnfinishedChanges();

      recordSerializationContext.clear();
    } catch (RuntimeException | Error failure) {
      if (cacheFailure != null) {
        suppressIfPossible(failure, cacheFailure);
      }
      // Rollback also calls clear before closeInternal, so retire the query failure on error.
      try {
        if (queryCloseFailure != null && queryCloseFailure != failure) {
          failure.addSuppressed(queryCloseFailure);
        }
      } finally {
        queryCloseFailure = null;
      }
      throw failure;
    }
    // closeInternal finishes storage and session cleanup before propagating the cache failure.
    if (cacheFailure instanceof Error error) {
      throw error;
    }
    if (cacheFailure != null) {
      throw (RuntimeException) cacheFailure;
    }
  }

  private void clearUnfinishedChanges() {
    recordOperations.clear();
    recordsInTransaction.clear();
    indexEntries.clear();
    recordIndexOperations.clear();

    newRecordsPositionsGenerator = -2;

    userData.clear();
  }

  @Override
  public boolean assertIdentityChangedAfterCommit(final RecordIdInternal oldRid,
      final RecordIdInternal newRid) {
    if (oldRid.equals(newRid))
    // NO CHANGE, IGNORE IT
    {
      return true;
    }
    final var database = session;
    final var indexManager = database.getSharedContext().getIndexManager();
    for (var entry : indexEntries.entrySet()) {
      final var index = indexManager.getIndex(entry.getKey());
      if (index == null) {
        throw new TransactionException(session,
            "Cannot find index '" + entry.getValue() + "' while committing transaction");
      }

      final var fieldRidDependencies = getIndexFieldRidDependencies(index);
      if (!isIndexMayDependOnRids(fieldRidDependencies)) {
        continue;
      }

      final var indexChanges = entry.getValue();
      for (final var keyChanges : indexChanges.changesPerKey.values()) {
        assert !isIndexKeyMayDependOnRid(keyChanges.key, oldRid, fieldRidDependencies)
            : "Index key " + keyChanges.key
                + " may depend on RID " + oldRid
                + ", but it was not updated during record update. Index: "
                + index.getName()
                + ", key: "
                + keyChanges.key;
      }
    }

    // Update the identity.
    final var rec = getRecordEntry(oldRid);
    assert rec != null : "Record ID " + oldRid
        + " was not found in the transaction, but it was expected to be found. Record : "
        + oldRid;
    if (!rec.record.getIdentity().equals(newRid)) {
      final var recordId = rec.record.getIdentity();

      assert false : "Record ID " + recordId
          + " was not updated during record update, but it was expected to be updated. Record : "
          + rec.record;
    }

    // Update the indexes.
    final var transactionIndexOperations = recordIndexOperations.get(rec.getRecordId());
    if (transactionIndexOperations != null) {
      for (final var indexOperation : transactionIndexOperations) {
        var indexEntryChanges = indexEntries.get(indexOperation.index);
        if (indexEntryChanges == null) {
          continue;
        }
        final FrontendTransactionIndexChangesPerKey keyChanges;
        if (indexOperation.key == null) {
          keyChanges = indexEntryChanges.nullKeyChanges;
        } else {
          keyChanges = indexEntryChanges.changesPerKey.get(indexOperation.key);
        }
        if (keyChanges != null) {
          assertChangesHaveOldIdentity(indexOperation.index, oldRid, keyChanges);
        }
      }
    }

    return true;
  }

  private static void assertChangesHaveOldIdentity(String indexName,
      RID oldRid, FrontendTransactionIndexChangesPerKey changesPerKey) {
    if (changesPerKey == null) {
      return;
    }

    for (final var indexEntry : changesPerKey.getEntriesAsList()) {
      assert !indexEntry.getValue().getIdentity().equals(oldRid)
          : "Index entry " + indexEntry.getValue()
              + " may depend on RID " + oldRid
              + ", but it was not updated during record update. Index: "
              + indexName
              + ", key: "
              + changesPerKey.key;
    }
  }

  @Override
  public void setCustomData(String iName, Object iValue) {
    userData.put(iName, iValue);
  }

  @Override
  public Object getCustomData(String iName) {
    return userData.get(iName);
  }

  @Nullable private static Dependency[] getIndexFieldRidDependencies(Index index) {
    final var definition = index.getDefinition();

    if (definition == null) { // type for untyped index is still not resolved
      return null;
    }

    final var types = definition.getTypes();
    final var dependencies = new Dependency[types.length];

    for (var i = 0; i < types.length; ++i) {
      dependencies[i] = getTypeRidDependency(types[i]);
    }

    return dependencies;
  }

  private static boolean isIndexMayDependOnRids(Dependency[] fieldDependencies) {
    if (fieldDependencies == null) {
      return true;
    }

    for (var dependency : fieldDependencies) {
      switch (dependency) {
        case Unknown, Yes -> {
          return true;
        }
        case No -> {
          // do nothing
        }
      }
    }

    return false;
  }

  private static boolean isIndexKeyMayDependOnRid(
      Object key, RID rid, Dependency[] keyDependencies) {
    if (key instanceof CompositeKey compositeKey) {
      final var subKeys = compositeKey.getKeys();
      for (var i = 0; i < subKeys.size(); ++i) {
        if (isIndexKeyMayDependOnRid(
            subKeys.get(i), rid, keyDependencies == null ? null : keyDependencies[i])) {
          return true;
        }
      }
      return false;
    }

    return isIndexKeyMayDependOnRid(key, rid, keyDependencies == null ? null : keyDependencies[0]);
  }

  private static boolean isIndexKeyMayDependOnRid(Object key, RID rid, Dependency dependency) {
    if (dependency == Dependency.No) {
      return false;
    }

    if (key instanceof Identifiable) {
      return key.equals(rid);
    }

    return dependency == Dependency.Unknown || dependency == null;
  }

  private static Dependency getTypeRidDependency(PropertyTypeInternal type) {
    // fallback to the safest variant, just in case
    return switch (type) {
      case EMBEDDED, LINK -> Dependency.Yes;
      case LINKLIST, LINKSET, LINKMAP, LINKBAG, EMBEDDEDLIST, EMBEDDEDSET, EMBEDDEDMAP ->
          // under normal conditions, collection field type is already resolved to its
          // component type
          throw new IllegalStateException("Collection field type is not allowed here");
      default -> // all other primitive types which doesn't depend on rids
          Dependency.No;
    };
  }

  @Override
  public void onBeforeIdentityChange(Object source) {
    var rid = (RecordIdInternal) source;

    var recordOperation = recordOperations.remove(rid);

    if (recordOperation != null) {
      recordOperationsIdentityMap.put(rid, recordOperation);
      var removed = originalChangedRecordIdMap.put(rid.copy(), rid);

      if (removed != null) {
        throw new IllegalStateException("RecordId " + rid
            + " was already changed in the transaction. Old RID: " + removed);
      }

      recordsInTransaction.remove(rid);
    }

    recordOperation = operationsBetweenCallbacks.remove(rid);
    if (recordOperation != null) {
      operationsBetweenCallbacksIdentityMap.put(rid, recordOperation);
    }

    var recordIndexOperation = recordIndexOperations.remove(rid);
    if (recordIndexOperation != null) {
      recordIndexOperationsIdentityMap.put(rid, recordIndexOperation);
    }
  }

  @Override
  public void onAfterIdentityChange(Object source) {
    var rid = (RecordIdInternal) source;

    var recordOperation = recordOperationsIdentityMap.remove(rid);
    if (recordOperation != null) {
      recordOperations.put(rid, recordOperation);
      recordsInTransaction.add(rid);
    }

    recordOperation = operationsBetweenCallbacksIdentityMap.remove(rid);
    if (recordOperation != null) {
      operationsBetweenCallbacks.put(rid, recordOperation);
    }

    var recordIndexOperation = recordIndexOperationsIdentityMap.remove(rid);
    if (recordIndexOperation != null) {
      recordIndexOperations.put(rid, recordIndexOperation);
    }
  }

  @Override
  @Nullable public RecordIdInternal getNextRidInCollection(
      @Nonnull RecordIdInternal rid,
      long upperBoundExclusive) {
    final var collectionId = rid.getCollectionId();
    while (true) {
      var result = recordsInTransaction.higher(rid);

      if (result == null ||
          result.getCollectionId() != collectionId ||
          result.getCollectionPosition() >= upperBoundExclusive) {
        return null;
      }

      final var record = getRecordEntry(result);

      if (record != null && record.type == RecordOperation.DELETED) {
        rid = result;
        continue;
      }
      return result;
    }
  }

  @Override
  @Nullable public RecordIdInternal getPreviousRidInCollection(
      @Nonnull RecordIdInternal rid,
      long lowerBoundInclusive) {
    final var collectionId = rid.getCollectionId();

    while (true) {
      var result = recordsInTransaction.lower(rid);

      if (result == null ||
          result.getCollectionId() != collectionId ||
          result.getCollectionPosition() < lowerBoundInclusive) {
        return null;
      }

      final var record = getRecordEntry(result);
      if (record != null && record.type == RecordOperation.DELETED) {
        rid = result;
        continue;
      }

      return result;
    }
  }

  @Override
  public boolean isDeletedInTx(@Nonnull RID rid) {
    var txEntry = getRecordEntry(rid);
    return txEntry != null && txEntry.type == RecordOperation.DELETED;
  }

  public AtomicOperation getAtomicOperation() {
    return atomicOperation;
  }

  private enum Dependency {
    Unknown, Yes, No
  }

  protected void checkTransactionValid() {
    if (status == TXSTATUS.INVALID) {
      throw new TransactionException(session,
          "Invalid state of the transaction. The transaction must be begun.");
    }
  }

  @Override
  public long getId() {
    return id;
  }

  /**
   * Returns the current monotonic mutation version for this transaction. Advances on every {@link
   * #addRecordOperation(RecordAbstract, byte)} call, including collapse-update paths that mutate an
   * existing operation in place. The tx-result cache stamps a cached entry's populate version from
   * this value so it can later filter out mutations the entry already observed.
   */
  public long getMutationVersion() {
    return mutationVersion;
  }

  /**
   * Enters the tx-result cache lookup-and-view scope, bumping the re-entrancy depth counter. The
   * session calls this before consulting the cache and pairs it with {@link #exitCacheCode()} in a
   * finally. A nested {@code query()} issued while inside this scope sees {@link #getCacheCodeDepth()}
   * greater than zero and bypasses the cache. Owner-thread-only, like every other mutation-path
   * method.
   */
  public void enterCacheCode() {
    assertOnOwningThread();
    cacheCodeDepth++;
  }

  /**
   * Leaves the tx-result cache lookup-and-view scope, decrementing the re-entrancy depth counter. The
   * decrement is floored at zero so an unbalanced exit cannot drive the counter negative and wrongly
   * re-enable the cache for a still-nested caller. Paired with {@link #enterCacheCode()} in a finally.
   */
  public void exitCacheCode() {
    assertOnOwningThread();
    exitCacheCodeUnchecked();
  }

  /**
   * Decrements the cache-code re-entrancy depth without asserting the owning thread, the floored-at-zero
   * primitive that {@link #exitCacheCode()} delegates to after its owner-thread assert. Kept as a
   * separate unchecked entry point for any future cross-thread cleanup that must lower a counter with no
   * meaning past tx end; the decrement is floored at zero, so an off-thread call is harmless. The view's
   * per-row guard ({@code CachedResultSetView.hasNext}) runs only on the owning thread, so it uses the
   * checked {@link #exitCacheCode()}.
   */
  public void exitCacheCodeUnchecked() {
    if (cacheCodeDepth > 0) {
      cacheCodeDepth--;
    }
  }

  /**
   * The current re-entrancy depth of the tx-result cache lookup-and-view scope. Greater than zero
   * means a cache code path is already on the stack, so a re-entrant {@code query()} must bypass the
   * cache.
   */
  public int getCacheCodeDepth() {
    return cacheCodeDepth;
  }

  /**
   * Returns this transaction's query-result cache, lazily creating it on first access when the {@code
   * youtrackdb.query.txResultCache.enabled} flag is set. Returns {@code null} when the flag is off, so
   * the session's caller treats a null cache as "feature disabled" and runs the ordinary uncached
   * query path: the cache field is never allocated and no behaviour changes. The flag is resolved once
   * per transaction (latched on first access) for both the enabled and the disabled outcome, so a later
   * call costs one boolean read; toggling the flag mid-transaction does not retroactively create or
   * drop the cache.
   */
  @Nullable public QueryResultCache getQueryResultCache() {
    if (cacheResolved) {
      // The enabled/disabled decision was already made for this transaction: return the live cache
      // (enabled) or null (disabled) on a single boolean read, with no repeat config lookup.
      return queryResultCache;
    }
    cacheResolved = true;
    if (GlobalConfiguration.QUERY_TX_RESULT_CACHE_ENABLED.getValueAsBoolean()) {
      queryResultCache = new QueryResultCache(new QueryCacheMetrics());
    }
    return queryResultCache;
  }

  @Override
  public void clearRecordEntries() {
  }

  public void restore() {
  }

  @Override
  public int getEntryCount() {
    return recordOperations.size();
  }

  @Override
  public Collection<RecordOperation> getCurrentRecordEntries() {
    return recordOperations.values();
  }

  @Override
  public Collection<RecordOperation> getRecordOperationsInternal() {
    return recordOperations.values();
  }

  boolean hasTrackedIndexWrites(RID rid) {
    return recordIndexOperations.containsKey(rid);
  }

  @Override
  public RecordOperation getRecordEntry(RID rid) {
    assert rid instanceof RecordIdInternal;
    var operation = recordOperations.get(rid);

    if (operation == null) {
      var changedRid = originalChangedRecordIdMap.get(rid);
      if (changedRid != null) {
        operation = recordOperations.get(changedRid);
      }
    }

    return operation;
  }

  public void markRecordLevelSecurityCondition() {
    recordLevelSecurityConditionRan = true;
  }

  public boolean hasRunRecordLevelSecurityCondition() {
    return recordLevelSecurityConditionRan;
  }

  public int getTxStartCounter() {
    return txStartCounter;
  }

  @Override
  public boolean isActive() {
    return status != TXSTATUS.INVALID
        && status != TXSTATUS.COMPLETED
        && status != TXSTATUS.ROLLED_BACK;
  }

  @Override
  public TXSTATUS getStatus() {
    return status;
  }

  @Override
  @Nonnull
  public final DatabaseSessionEmbedded getDatabaseSession() {
    session.checkCommitOutcomeListenerAccess();
    return session;
  }

  @Override
  public void setSession(@Nonnull DatabaseSessionEmbedded session) {
    this.session = session;
  }

  @Nonnull
  @Override
  public Entity loadEntity(RID id) throws DatabaseException, RecordNotFoundException {
    checkIfActive();
    return session.loadEntity(id);
  }

  @Nonnull
  @Override
  public Entity loadEntity(Identifiable identifiable)
      throws DatabaseException, RecordNotFoundException {
    checkIfActive();

    if (identifiable instanceof Entity entity) {
      if (entity.isEmbedded()) {
        return entity;
      }
      if (entity.isNotBound(session)) {
        return loadEntity(entity.getIdentity());
      }

      return entity;
    } else if (identifiable instanceof DBRecord) {
      throw new DatabaseException(session, "Record " + identifiable + "is not an entity.");
    }

    return session.loadEntity(identifiable.getIdentity());
  }

  @Nullable @Override
  public Entity loadEntityOrNull(Identifiable identifiable) throws DatabaseException {
    checkIfActive();
    if (identifiable instanceof Entity entity) {
      if (entity.isNotBound(session)) {
        return loadEntityOrNull(entity.getIdentity());
      }
      return entity;
    } else if (identifiable instanceof DBRecord) {
      throw new DatabaseException(session, "Record " + identifiable + "is not an entity.");
    }

    try {
      return session.loadEntity(identifiable.getIdentity());
    } catch (RecordNotFoundException e) {
      return null;
    }
  }

  @Nullable @Override
  public Entity loadEntityOrNull(RID id) throws DatabaseException {
    checkIfActive();
    try {
      return session.loadEntity(id);
    } catch (RecordNotFoundException e) {
      return null;
    }
  }

  @Nonnull
  @Override
  public Vertex loadVertex(RID id) throws DatabaseException, RecordNotFoundException {
    checkIfActive();
    return session.loadVertex(id);
  }

  @Nullable @Override
  public Vertex loadVertexOrNull(RID id) throws RecordNotFoundException {
    checkIfActive();
    try {
      return session.loadVertex(id);
    } catch (RecordNotFoundException e) {
      return null;
    }
  }

  @Nonnull
  @Override
  public Vertex loadVertex(Identifiable identifiable)
      throws DatabaseException, RecordNotFoundException {
    checkIfActive();
    if (identifiable instanceof Vertex vertex) {
      if (vertex.isNotBound(session)) {
        return loadVertex(vertex.getIdentity());
      }

      return vertex;
    } else if (identifiable instanceof DBRecord) {
      throw new DatabaseException(session, "Record " + identifiable + "is not a vertex.");
    }

    return session.loadVertex(identifiable.getIdentity());
  }

  @Nullable @Override
  public Vertex loadVertexOrNull(Identifiable identifiable) throws RecordNotFoundException {
    checkIfActive();
    if (identifiable instanceof Vertex vertex) {
      if (vertex.isNotBound(session)) {
        return loadVertexOrNull(vertex.getIdentity());
      }
      return vertex;
    } else if (identifiable instanceof DBRecord) {
      throw new DatabaseException(session, "Record " + identifiable + "is not a vertex.");
    }

    try {
      return session.loadVertex(identifiable.getIdentity());
    } catch (RecordNotFoundException e) {
      return null;
    }

  }

  @Nonnull
  @Override
  public Edge loadEdge(@Nonnull RID id) throws DatabaseException, RecordNotFoundException {
    checkIfActive();
    return session.loadEdge(id);
  }

  @Nullable @Override
  public Edge loadEdgeOrNull(@Nonnull RID id) throws DatabaseException {
    checkIfActive();
    try {
      return session.loadEdge(id);
    } catch (RecordNotFoundException e) {
      return null;
    }
  }

  @Nonnull
  @Override
  public Edge loadEdge(@Nonnull Identifiable id)
      throws DatabaseException, RecordNotFoundException {
    checkIfActive();
    if (id instanceof Edge edge) {
      if (edge.isNotBound(session)) {
        return loadEdge(edge.getIdentity());
      }

      return edge;
    } else if (id instanceof DBRecord) {
      throw new DatabaseException(session, "Record " + id + "is not an edge.");
    }

    return session.loadEdge(id.getIdentity());
  }

  @Override
  public Edge loadEdgeOrNull(@Nonnull Identifiable id) throws DatabaseException {
    checkIfActive();
    if (id instanceof Edge edge) {
      if (edge.isNotBound(session)) {
        return loadEdgeOrNull(edge.getIdentity());
      }
      return edge;
    } else if (id instanceof DBRecord) {
      throw new DatabaseException(session, "Record " + id + "is not an edge.");
    }

    try {
      return session.loadEdge(id.getIdentity());
    } catch (RecordNotFoundException e) {
      return null;
    }
  }

  @Nonnull
  @Override
  public Blob loadBlob(@Nonnull RID id) throws DatabaseException, RecordNotFoundException {
    checkIfActive();
    return session.loadBlob(id);
  }

  @Nullable @Override
  public Blob loadBlobOrNull(@Nonnull RID id) throws DatabaseException, RecordNotFoundException {
    checkIfActive();
    try {
      return session.loadBlob(id);
    } catch (RecordNotFoundException e) {
      return null;
    }
  }

  @Nonnull
  @Override
  public Blob loadBlob(@Nonnull Identifiable id) throws DatabaseException, RecordNotFoundException {
    checkIfActive();
    if (id instanceof Blob blob) {
      if (blob.isNotBound(session)) {
        return loadBlob(blob.getIdentity());
      }
      return blob;
    } else if (id instanceof DBRecord) {
      throw new DatabaseException(session, "Record " + id + "is not a blob.");
    }

    return session.loadBlob(id.getIdentity());
  }

  @Override
  public Blob loadBlobOrNull(@Nonnull Identifiable id) throws DatabaseException {
    checkIfActive();
    if (id instanceof Blob blob) {
      if (blob.isNotBound(session)) {
        return loadBlobOrNull(blob.getIdentity());
      }

      return blob;
    } else if (id instanceof DBRecord) {
      throw new DatabaseException(session, "Record " + id + "is not a blob.");
    }

    try {
      return session.loadBlob(id.getIdentity());
    } catch (RecordNotFoundException e) {
      return null;
    }

  }

  @Override
  public Blob newBlob(@Nonnull byte[] bytes) {
    checkIfActive();
    return session.newBlob(bytes);
  }

  @Override
  public Blob newBlob() {
    checkIfActive();
    return session.newBlob();
  }

  @Override
  public Entity newEntity(String className) {
    checkIfActive();
    return session.newEntity(className);
  }

  @Override
  public Entity newEntity(SchemaClass cls) {
    checkIfActive();
    return session.newEntity(cls);
  }

  @Override
  public Entity newEntity() {
    checkIfActive();
    return session.newEntity();
  }

  @Override
  public EmbeddedEntity newEmbeddedEntity(SchemaClass schemaClass) {
    checkIfActive();
    return session.newEmbeddedEntity(schemaClass);
  }

  @Override
  public EmbeddedEntity newEmbeddedEntity(String schemaClass) {
    checkIfActive();
    return session.newEmbeddedEntity(schemaClass);
  }

  @Override
  public EmbeddedEntity newEmbeddedEntity() {
    checkIfActive();
    return session.newEmbeddedEntity();
  }

  @SuppressWarnings("TypeParameterUnusedInFormals")
  @Override
  public <T extends DBRecord> T createOrLoadRecordFromJson(String json) {
    checkIfActive();
    return session.createOrLoadRecordFromJson(json);
  }

  @Override
  public Entity createOrLoadEntityFromJson(String json) {
    checkIfActive();
    return session.createOrLoadEntityFromJson(json);
  }

  @Override
  public Edge newEdge(Vertex from, Vertex to, SchemaClass type) {
    checkIfActive();
    return session.newEdge(from, to, type);
  }

  @Override
  public Edge newEdge(Vertex from, Vertex to, String type) {
    checkIfActive();
    return session.newEdge(from, to, type);
  }

  @Override
  public Vertex newVertex(SchemaClass type) {
    checkIfActive();
    return session.newVertex(type);
  }

  @Override
  public Vertex newVertex(String type) {
    checkIfActive();
    return session.newVertex(type);
  }

  @Override
  public Edge newEdge(Vertex from, Vertex to) {
    checkIfActive();
    return session.newEdge(from, to);
  }

  @Nonnull
  @SuppressWarnings("TypeParameterUnusedInFormals")
  @Override
  public <RET extends DBRecord> RET load(RID recordId) {
    checkIfActive();
    return session.load(recordId);
  }

  @Nullable @SuppressWarnings("TypeParameterUnusedInFormals")
  @Override
  public <RET extends DBRecord> RET loadOrNull(RID recordId) {
    checkIfActive();
    return session.loadOrNull(recordId);
  }

  @Nonnull
  @SuppressWarnings("TypeParameterUnusedInFormals")
  @Override
  public <RET extends DBRecord> RET load(Identifiable identifiable) {
    checkIfActive();

    if (identifiable instanceof DBRecord record) {
      if (record instanceof Entity entity && entity.isEmbedded()) {
        //noinspection unchecked
        return (RET) record;
      }
      if (record.isNotBound(session)) {
        return load(record.getIdentity());
      }
      //noinspection unchecked
      return (RET) record;
    }

    return session.load(identifiable.getIdentity());
  }

  @Nullable @SuppressWarnings("TypeParameterUnusedInFormals")
  @Override
  public <RET extends DBRecord> RET loadOrNull(Identifiable identifiable) {
    checkIfActive();
    if (identifiable instanceof DBRecord record) {
      //noinspection unchecked
      return (RET) record;
    }

    return session.loadOrNull(identifiable.getIdentity());
  }

  @Override
  public void delete(@Nonnull DBRecord record) {
    checkIfActive();
    session.delete(record);
  }

  @Override
  public Map<RID, RID> commit() throws TransactionException {
    checkIfActive();
    return session.commit();
  }

  @Override
  public void rollback() throws TransactionException {
    checkIfActive();
    session.rollback();
  }

  @Override
  public ResultSet query(String query, Object... args)
      throws CommandSQLParsingException, CommandExecutionException {
    checkIfActive();
    return session.query(query, args);
  }

  @Override
  public ResultSet query(String query, @SuppressWarnings("rawtypes") Map args)
      throws CommandSQLParsingException, CommandExecutionException {
    checkIfActive();
    return session.query(query, args);
  }

  @Override
  public ResultSet execute(String query, Object... args)
      throws CommandSQLParsingException, CommandExecutionException {
    checkIfActive();
    return session.execute(query, args);
  }

  @Override
  public ResultSet execute(String query, @SuppressWarnings("rawtypes") Map args)
      throws CommandSQLParsingException, CommandExecutionException {
    checkIfActive();
    return session.execute(query, args);
  }

  @Override
  public void command(String query, Object... args)
      throws CommandSQLParsingException, CommandExecutionException {
    checkIfActive();
    session.command(query, args);
  }

  @Override
  public void command(String query, @SuppressWarnings("rawtypes") Map args)
      throws CommandSQLParsingException, CommandExecutionException {
    checkIfActive();
    session.command(query, args);
  }

  @Override
  public ResultSet computeScript(String language, String script, Object... args)
      throws CommandExecutionException, CommandScriptException {
    session.checkCommitOutcomeListenerAccess();
    return session.computeScript(language, script, args);
  }

  @Override
  public ResultSet computeScript(String language, String script, Map<String, ?> args)
      throws CommandExecutionException, CommandScriptException {
    session.checkCommitOutcomeListenerAccess();
    return session.computeScript(language, script, args);
  }

  private void checkIfActive() {
    session.checkCommitOutcomeListenerAccess();
    requireActiveHandle();
  }

  private void requireActiveHandle() {
    if (!isActive()) {
      throw new TransactionException(session,
          "Transaction is not active and can not be used.");
    }
  }

  @Override
  public @Nonnull Stream<com.jetbrains.youtrackdb.internal.core.tx.RecordOperation>
      getRecordOperations() {
    checkIfActive();
    return getRecordOperationsInternal().stream()
        .map(recordOperation -> switch (recordOperation.type) {
          case RecordOperation.CREATED ->
              new com.jetbrains.youtrackdb.internal.core.tx.RecordOperation(recordOperation.record,
                  RecordOperationType.CREATED);
          case RecordOperation.UPDATED ->
              new com.jetbrains.youtrackdb.internal.core.tx.RecordOperation(recordOperation.record,
                  RecordOperationType.UPDATED);
          case RecordOperation.DELETED ->
              new com.jetbrains.youtrackdb.internal.core.tx.RecordOperation(recordOperation.record,
                  RecordOperationType.DELETED);
          default -> throw new IllegalStateException("Unexpected value: " + recordOperation.type);
        });
  }

  @Override
  public int getRecordOperationsCount() {
    checkIfActive();
    return getRecordOperationsInternal().size();
  }

  @Override
  public int activeTxCount() {
    requireActiveHandle();
    return amountOfNestedTxs();
  }

  @Override
  public @Nonnull RecordSerializationContext getRecordSerializationContext() {
    return recordSerializationContext;
  }

  private boolean isWriteTransaction() {
    // A schema-only transaction (for example a class create with no record writes) enrols no
    // record or index operations, because the tx-local schema mutation defers its persistence to
    // commit-time reconciliation. The presence of a tx-local schema state is the write signal for
    // that case, so the commit reaches storage.commit and the schema change is not dropped.
    return !recordOperations.isEmpty()
        || !indexEntries.isEmpty()
        || getCustomData(DatabaseSessionEmbedded.TX_SCHEMA_STATE_KEY) != null;
  }

  public static long generateTxId() {
    return ThreadLocalRandom.current().nextLong(Long.MAX_VALUE);
  }

}
