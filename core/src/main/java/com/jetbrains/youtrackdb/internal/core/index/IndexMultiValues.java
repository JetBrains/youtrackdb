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

import com.jetbrains.youtrackdb.internal.common.stream.Streams;
import com.jetbrains.youtrackdb.internal.common.util.RawPair;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.record.record.DBRecord;
import com.jetbrains.youtrackdb.internal.core.db.record.record.Identifiable;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.exception.InvalidIndexEngineIdException;
import com.jetbrains.youtrackdb.internal.core.exception.StaleIndexEngineException;
import com.jetbrains.youtrackdb.internal.core.id.RecordIdInternal;
import com.jetbrains.youtrackdb.internal.core.index.comparator.AscComparator;
import com.jetbrains.youtrackdb.internal.core.index.comparator.DescComparator;
import com.jetbrains.youtrackdb.internal.core.index.iterator.PureTxMultiValueBetweenIndexBackwardSplititerator;
import com.jetbrains.youtrackdb.internal.core.index.iterator.PureTxMultiValueBetweenIndexForwardSpliterator;
import com.jetbrains.youtrackdb.internal.core.index.multivalue.MultiValuesTransformer;
import com.jetbrains.youtrackdb.internal.core.storage.Storage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransaction;
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransactionImpl;
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransactionIndexChanges;
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransactionIndexChanges.OPERATION;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/**
 * Abstract index implementation that supports multi-values for the same key.
 */
public abstract class IndexMultiValues extends IndexAbstract {

  public IndexMultiValues(@Nullable RID identity, @Nonnull FrontendTransactionImpl transaction,
      @Nonnull Storage storage) {
    super(identity, transaction, storage);
  }

  public IndexMultiValues(@Nonnull Storage storage) {
    super(storage);
  }

  @Deprecated
  @Override
  public Collection<RID> get(DatabaseSessionEmbedded session, Object key) {
    final List<RID> rids;
    try (var stream = getRids(session, key)) {
      rids = stream.collect(Collectors.toList());
    }
    return rids;
  }

  @Override
  public Stream<RID> getRidsIgnoreTx(DatabaseSessionEmbedded session, Object key) {
    return getRidsIgnoreTx(session, key, true);
  }

  private Stream<RID> getRidsIgnoreTx(DatabaseSessionEmbedded session, Object key,
      boolean ascending) {
    final var collatedKey = getCollatingValue(key);
    Stream<RID> backedStream;
    acquireSharedLock();
    try {
      if (isNeverBuilt(state())) {
        // Unbuilt, transaction-deferred index: no engine yet, so a value lookup finds nothing.
        // Returning an empty stream keeps get()/getRids() on a deferred handle NPE-free and
        // consistent with size() == 0, rather than passing indexId = -1 into the storage engine.
        return Stream.empty();
      }
      Stream<RID> stream;
      var current = engineStateForRead();
      var recoveryAttempts = 0;
      while (true) {
        try {
          var transaction = session.getActiveTransaction();
          stream = storage.getIndexValues(current.engineIdentifier(), current.engineReference(),
              collatedKey,
              transaction.getAtomicOperation(), ascending);
          backedStream = IndexStreamSecurityDecorator.decorateRidStream(this, stream, session);
          break;
        } catch (InvalidIndexEngineIdException ignore) {
          if (++recoveryAttempts >= 3) {
            throw new StaleIndexEngineException(
                storage.getName(),
                "Index '" + getName() + "' remained stale after owner-bound recovery for"
                    + " descriptor " + current.descriptorIdentity());
          }
          current = resolveOwnedEngine();
        }
      }
    } finally {
      releaseSharedLock();
    }
    return backedStream;
  }

  @Override
  public Stream<RID> getRids(DatabaseSessionEmbedded session, Object key) {
    return getRids(session, key, true);
  }

  @Override
  public Stream<RID> getNullKeyRids(DatabaseSessionEmbedded session, boolean ascending) {
    return getRids(session, null, ascending);
  }

  private Stream<RID> getRids(DatabaseSessionEmbedded session, Object key, boolean ascending) {
    final var collatedKey = getCollatingValue(key);
    var backedStream = getRidsIgnoreTx(session, key, ascending);
    final var indexChanges =
        session.getTransactionInternal().getIndexChangesInternal(getName());
    if (indexChanges == null) {
      return backedStream;
    }
    var txChanges = calculateTxValue(collatedKey, indexChanges);
    if (txChanges == null) {
      txChanges = Collections.emptySet();
    }
    return IndexStreamSecurityDecorator.decorateRidStream(
        this,
        Stream.concat(
            backedStream
                .map((rid) -> calculateTxIndexEntry(collatedKey, rid, indexChanges))
                .filter(Objects::nonNull)
                .map(RawPair::second),
            txChanges.stream().map(Identifiable::getIdentity)),
        session);
  }

  @Override
  public IndexMultiValues put(FrontendTransaction transaction, Object key,
      final Identifiable singleValue) {
    refreshForFreshWork(transaction);
    stagePut(transaction, key, singleValue);
    return this;
  }

  @Override
  public void stagePut(FrontendTransaction transaction, Object key, Identifiable singleValue) {
    final var rid = (RecordIdInternal) singleValue.getIdentity();

    if (!rid.isValidPosition()) {
      if (!(singleValue instanceof DBRecord)) {
        throw new IllegalArgumentException(
            "Cannot store non persistent RID as index value for key '" + key + "'");
      }
    }

    key = getCollatingValue(key);

    transaction.stageIndexEntry(
        this, super.getName(), FrontendTransactionIndexChanges.OPERATION.PUT, key, singleValue);
  }

  @Override
  public void doPut(DatabaseSessionEmbedded session, AbstractStorage storage,
      Object key,
      RID rid)
      throws InvalidIndexEngineIdException {
    var transaction = session.getActiveTransaction();
    withOwnedEngine(current -> {
      storage.putRidIndexEntry(
          current.engineIdentifier(), current.engineReference(), key, rid,
          transaction.getAtomicOperation());
      return null;
    });
  }

  @Override
  public boolean doRemove(DatabaseSessionEmbedded session, AbstractStorage storage,
      Object key, RID rid)
      throws InvalidIndexEngineIdException {
    var transaction = session.getActiveTransaction();
    return withOwnedEngine(current -> storage.removeRidIndexEntry(
        current.engineIdentifier(), current.engineReference(), key, rid,
        transaction.getAtomicOperation()));
  }

  @Override
  public void doPut(AbstractStorage storage, CommitBinding binding, Object key, RID rid,
      AtomicOperation operation) {
    storage.putRidIndexEntry(binding.engine(), key, rid, operation);
  }

  @Override
  public boolean doRemove(AbstractStorage storage, CommitBinding binding, Object key, RID rid,
      AtomicOperation operation) {
    return storage.removeRidIndexEntry(binding.engine(), key, rid, operation);
  }

  @Override
  public Stream<RawPair<Object, RID>> streamEntriesBetween(
      DatabaseSessionEmbedded session, Object fromKey, boolean fromInclusive, Object toKey,
      boolean toInclusive, boolean ascOrder) {
    var lowerBound = prepareLowerBound(fromKey, fromInclusive);
    fromKey = lowerBound.key();
    fromInclusive = lowerBound.inclusive();
    toKey = collateOnly(toKey);
    Stream<RawPair<Object, RID>> stream;
    acquireSharedLock();
    try {
      var current = engineStateForRead();
      var recoveryAttempts = 0;
      while (true) {
        try {
          var transaction = session.getActiveTransaction();
          stream =
              IndexStreamSecurityDecorator.decorateStream(
                  this,
                  storage.iterateIndexEntriesBetween(
                      current.engineIdentifier(),
                      current.engineReference(),
                      fromKey,
                      fromInclusive,
                      toKey,
                      toInclusive, ascOrder, MultiValuesTransformer.INSTANCE,
                      transaction.getAtomicOperation()),
                  session);
          break;
        } catch (InvalidIndexEngineIdException ignore) {
          if (++recoveryAttempts >= 3) {
            throw new StaleIndexEngineException(
                storage.getName(),
                "Index '" + getName() + "' remained stale after owner-bound recovery for"
                    + " descriptor " + current.descriptorIdentity());
          }
          current = resolveOwnedEngine();
        }
      }
    } finally {
      releaseSharedLock();
    }

    final var indexChanges =
        session.getTransactionInternal().getIndexChangesInternal(getName());
    if (indexChanges == null) {
      return stream;
    }

    final Stream<RawPair<Object, RID>> txStream;
    if (ascOrder) {
      txStream =
          StreamSupport.stream(
              new PureTxMultiValueBetweenIndexForwardSpliterator(
                  this, fromKey, fromInclusive, toKey, toInclusive, indexChanges),
              false);
    } else {
      txStream =
          StreamSupport.stream(
              new PureTxMultiValueBetweenIndexBackwardSplititerator(
                  this, fromKey, fromInclusive, toKey, toInclusive, indexChanges),
              false);
    }

    if (indexChanges.cleared) {
      return IndexStreamSecurityDecorator.decorateStream(this, txStream, session);
    }

    return IndexStreamSecurityDecorator.decorateStream(
        this, mergeTxAndBackedStreams(indexChanges, txStream, stream, ascOrder), session);
  }

  @Override
  public Stream<RawPair<Object, RID>> streamEntriesMajor(
      DatabaseSessionEmbedded session, Object fromKey, boolean fromInclusive, boolean ascOrder) {
    var lowerBound = prepareLowerBound(fromKey, fromInclusive);
    fromKey = lowerBound.key();
    fromInclusive = lowerBound.inclusive();
    Stream<RawPair<Object, RID>> stream;
    acquireSharedLock();
    try {
      var current = engineStateForRead();
      var recoveryAttempts = 0;
      while (true) {
        try {
          var transaction = session.getActiveTransaction();
          stream =
              IndexStreamSecurityDecorator.decorateStream(
                  this,
                  storage.iterateIndexEntriesMajor(
                      current.engineIdentifier(), current.engineReference(),
                      fromKey, fromInclusive, ascOrder, MultiValuesTransformer.INSTANCE,
                      transaction.getAtomicOperation()),
                  session);
          break;
        } catch (InvalidIndexEngineIdException ignore) {
          if (++recoveryAttempts >= 3) {
            throw new StaleIndexEngineException(
                storage.getName(),
                "Index '" + getName() + "' remained stale after owner-bound recovery for"
                    + " descriptor " + current.descriptorIdentity());
          }
          current = resolveOwnedEngine();
        }
      }
    } finally {
      releaseSharedLock();
    }

    final var indexChanges =
        session.getTransactionInternal().getIndexChangesInternal(getName());
    if (indexChanges == null) {
      return stream;
    }

    final Stream<RawPair<Object, RID>> txStream;

    final var lastKey = indexChanges.getLastKey();
    if (ascOrder) {
      txStream =
          StreamSupport.stream(
              new PureTxMultiValueBetweenIndexForwardSpliterator(
                  this, fromKey, fromInclusive, lastKey, true, indexChanges),
              false);
    } else {
      txStream =
          StreamSupport.stream(
              new PureTxMultiValueBetweenIndexBackwardSplititerator(
                  this, fromKey, fromInclusive, lastKey, true, indexChanges),
              false);
    }

    if (indexChanges.cleared) {
      return IndexStreamSecurityDecorator.decorateStream(this, txStream, session);
    }

    return IndexStreamSecurityDecorator.decorateStream(
        this, mergeTxAndBackedStreams(indexChanges, txStream, stream, ascOrder), session);
  }

  @Override
  public Stream<RawPair<Object, RID>> streamEntriesMinor(
      DatabaseSessionEmbedded session, Object toKey, boolean toInclusive, boolean ascOrder) {
    toKey = collateOnly(toKey);
    Stream<RawPair<Object, RID>> stream;

    acquireSharedLock();
    try {
      var current = engineStateForRead();
      var recoveryAttempts = 0;
      while (true) {
        try {
          var transaction = session.getActiveTransaction();
          stream =
              IndexStreamSecurityDecorator.decorateStream(
                  this,
                  storage.iterateIndexEntriesMinor(
                      current.engineIdentifier(), current.engineReference(),
                      toKey, toInclusive, ascOrder, MultiValuesTransformer.INSTANCE,
                      transaction.getAtomicOperation()),
                  session);
          break;
        } catch (InvalidIndexEngineIdException ignore) {
          if (++recoveryAttempts >= 3) {
            throw new StaleIndexEngineException(
                storage.getName(),
                "Index '" + getName() + "' remained stale after owner-bound recovery for"
                    + " descriptor " + current.descriptorIdentity());
          }
          current = resolveOwnedEngine();
        }
      }
    } finally {
      releaseSharedLock();
    }

    final var indexChanges =
        session.getTransactionInternal().getIndexChangesInternal(getName());
    if (indexChanges == null) {
      return stream;
    }

    final Stream<RawPair<Object, RID>> txStream;

    final var firstKey = indexChanges.getFirstKey();
    if (ascOrder) {
      txStream =
          StreamSupport.stream(
              new PureTxMultiValueBetweenIndexForwardSpliterator(
                  this, firstKey, true, toKey, toInclusive, indexChanges),
              false);
    } else {
      txStream =
          StreamSupport.stream(
              new PureTxMultiValueBetweenIndexBackwardSplititerator(
                  this, firstKey, true, toKey, toInclusive, indexChanges),
              false);
    }

    if (indexChanges.cleared) {
      return IndexStreamSecurityDecorator.decorateStream(this, txStream, session);
    }

    return IndexStreamSecurityDecorator.decorateStream(
        this, mergeTxAndBackedStreams(indexChanges, txStream, stream, ascOrder), session);
  }

  @Override
  public Stream<RawPair<Object, RID>> streamEntries(DatabaseSessionEmbedded session,
      Collection<?> keys, boolean ascSortOrder) {
    final var sortedKeys =
        RequestedIndexKeys.distinctSorted(keys, this::getCollatingValue, ascSortOrder);

    var transaction = session.getActiveTransaction();
    var atomicOperation = transaction.getAtomicOperation();

    var stream =
        IndexStreamSecurityDecorator.decorateStream(
            this, sortedKeys.stream().flatMap(key1 -> streamForKey(key1, atomicOperation)),
            session);

    final var indexChanges = session.getTransactionInternal()
        .getIndexChangesInternal(getName());
    if (indexChanges == null) {
      return stream;
    }

    Comparator<RawPair<Object, RID>> keyComparator;
    if (ascSortOrder) {
      keyComparator = AscComparator.INSTANCE;
    } else {
      keyComparator = DescComparator.INSTANCE;
    }

    final var txStream =
        sortedKeys.stream()
            .flatMap((key) -> txStramForKey(indexChanges, key))
            .filter(Objects::nonNull)
            .sorted(keyComparator);

    if (indexChanges.cleared) {
      return IndexStreamSecurityDecorator.decorateStream(this, txStream, session);
    }

    return IndexStreamSecurityDecorator.decorateStream(
        this, mergeTxAndBackedStreams(indexChanges, txStream, stream, ascSortOrder, true), session);
  }

  @Nullable private Stream<RawPair<Object, RID>> txStramForKey(
      final FrontendTransactionIndexChanges indexChanges, Object key) {
    final var result = calculateTxValue(key, indexChanges);
    if (result != null) {
      return result.stream()
          .map((rid) -> new RawPair<>(key, rid.getIdentity()));
    }
    return null;
  }

  private Stream<RawPair<Object, RID>> streamForKey(Object key,
      @Nonnull AtomicOperation atomicOperation) {
    // streamEntries has already collated this requested key.
    final var entryKey = key;
    acquireSharedLock();
    try {
      var current = engineStateForRead();
      var recoveryAttempts = 0;
      while (true) {
        try {
          return storage
              .getIndexValues(current.engineIdentifier(), current.engineReference(), key,
                  atomicOperation)
              .map((rid) -> new RawPair<>(entryKey, rid));
        } catch (InvalidIndexEngineIdException ignore) {
          if (++recoveryAttempts >= 3) {
            throw new StaleIndexEngineException(
                storage.getName(),
                "Index '" + getName() + "' remained stale after owner-bound recovery for"
                    + " descriptor " + current.descriptorIdentity());
          }
          current = resolveOwnedEngine();
        }
      }
    } finally {
      releaseSharedLock();
    }
  }

  @Nullable public static Set<Identifiable> calculateTxValue(
      final Object key, FrontendTransactionIndexChanges indexChanges) {
    final List<Identifiable> result = new ArrayList<>();
    final var changesPerKey = indexChanges.getChangesPerKey(key);
    if (changesPerKey.isEmpty()) {
      return null;
    }

    for (var entry : changesPerKey.getEntriesAsList()) {
      if (entry.getOperation() == OPERATION.REMOVE) {
        if (entry.getValue() == null) {
          result.clear();
        } else {
          result.remove(entry.getValue());
        }
      } else {
        result.add(entry.getValue());
      }
    }

    if (result.isEmpty()) {
      return null;
    }

    return new HashSet<>(result);
  }

  @Override
  public long size(DatabaseSessionEmbedded session) {
    acquireSharedLock();
    long tot;
    try {
      if (isNeverBuilt(state())) {
        // Unbuilt, transaction-deferred index: no engine yet, so it holds nothing.
        return 0;
      }
      var current = engineStateForRead();
      var recoveryAttempts = 0;
      while (true) {
        try {
          var transaction = session.getActiveTransaction();
          tot = storage.getIndexSize(current.engineIdentifier(), current.engineReference(),
              MultiValuesTransformer.INSTANCE,
              transaction.getAtomicOperation());
          break;
        } catch (InvalidIndexEngineIdException ignore) {
          if (++recoveryAttempts >= 3) {
            throw new StaleIndexEngineException(
                storage.getName(),
                "Index '" + getName() + "' remained stale after owner-bound recovery for"
                    + " descriptor " + current.descriptorIdentity());
          }
          current = resolveOwnedEngine();
        }
      }
    } finally {
      releaseSharedLock();
    }

    final var indexChanges =
        session.getTransactionInternal().getIndexChanges(getName());
    if (indexChanges != null) {
      try (var stream = stream(session)) {
        return stream.count();
      }
    }

    return tot;
  }

  @Override
  public Stream<RawPair<Object, RID>> stream(DatabaseSessionEmbedded session) {
    Stream<RawPair<Object, RID>> stream;
    acquireSharedLock();
    try {
      var current = engineStateForRead();
      var recoveryAttempts = 0;
      while (true) {
        try {
          var transaction = session.getActiveTransaction();
          stream =
              IndexStreamSecurityDecorator.decorateStream(
                  this,
                  storage.getIndexStream(current.engineIdentifier(), current.engineReference(),
                      MultiValuesTransformer.INSTANCE,
                      transaction.getAtomicOperation()),
                  session);
          break;
        } catch (InvalidIndexEngineIdException ignore) {
          if (++recoveryAttempts >= 3) {
            throw new StaleIndexEngineException(
                storage.getName(),
                "Index '" + getName() + "' remained stale after owner-bound recovery for"
                    + " descriptor " + current.descriptorIdentity());
          }
          current = resolveOwnedEngine();
        }
      }
    } finally {
      releaseSharedLock();
    }

    final var indexChanges =
        session.getTransactionInternal().getIndexChangesInternal(getName());
    if (indexChanges == null) {
      return stream;
    }

    final var txStream =
        StreamSupport.stream(
            new PureTxMultiValueBetweenIndexForwardSpliterator(
                this, null, true, null, true, indexChanges),
            false);

    if (indexChanges.cleared) {
      return IndexStreamSecurityDecorator.decorateStream(this, txStream, session);
    }

    return IndexStreamSecurityDecorator.decorateStream(
        this, mergeTxAndBackedStreams(indexChanges, txStream, stream, true), session);
  }

  private Stream<RawPair<Object, RID>> mergeTxAndBackedStreams(
      FrontendTransactionIndexChanges indexChanges,
      Stream<RawPair<Object, RID>> txStream,
      Stream<RawPair<Object, RID>> backedStream,
      boolean ascOrder) {
    return mergeTxAndBackedStreams(indexChanges, txStream, backedStream, ascOrder, false);
  }

  private Stream<RawPair<Object, RID>> mergeTxAndBackedStreams(
      FrontendTransactionIndexChanges indexChanges,
      Stream<RawPair<Object, RID>> txStream,
      Stream<RawPair<Object, RID>> backedStream,
      boolean ascOrder, boolean keysCollated) {
    Comparator<RawPair<Object, RID>> keyComparator;
    if (ascOrder) {
      keyComparator = AscComparator.INSTANCE;
    } else {
      keyComparator = DescComparator.INSTANCE;
    }
    return Streams.mergeSortedSpliterators(
        txStream,
        backedStream
            .map((entry) -> keysCollated
                ? calculateTxIndexEntryCollated(entry.first(), entry.second(), indexChanges)
                : calculateTxIndexEntry(entry.first(), entry.second(), indexChanges))
            .filter(Objects::nonNull),
        keyComparator);
  }

  @Nullable private RawPair<Object, RID> calculateTxIndexEntry(
      Object key, final RID backendValue, FrontendTransactionIndexChanges indexChanges) {
    return calculateTxIndexEntryCollated(getCollatingValue(key), backendValue, indexChanges);
  }

  @Nullable private RawPair<Object, RID> calculateTxIndexEntryCollated(
      Object key, final RID backendValue, FrontendTransactionIndexChanges indexChanges) {
    final var changesPerKey = indexChanges.getChangesPerKey(key);
    if (changesPerKey.isEmpty()) {
      return new RawPair<>(key, backendValue);
    }

    var putCounter = 1;
    var txPutCounter = 0;
    for (var entry : changesPerKey.getEntriesAsList()) {
      if (entry.getOperation() == OPERATION.PUT && entry.getValue().equals(backendValue)) {
        putCounter++;
        txPutCounter++;
      } else if (entry.getOperation() == OPERATION.REMOVE) {
        if (entry.getValue() == null) {
          putCounter = 0;
          txPutCounter = 0;
        } else if (entry.getValue().equals(backendValue)) {
          if (putCounter > 0) {
            putCounter--;
          }
          if (txPutCounter > 0) {
            txPutCounter--;
          }
        }
      }
    }

    // Replay from zero as calculateTxValue does. A surviving TX addition owns this pair,
    // even when replay from the committed value also leaves it visible.
    if (putCounter <= 0 || txPutCounter > 0) {
      return null;
    }

    return new RawPair<>(key, backendValue);
  }

  @Override
  public Stream<RawPair<Object, RID>> descStream(DatabaseSessionEmbedded session) {
    Stream<RawPair<Object, RID>> stream;
    acquireSharedLock();
    try {
      var current = engineStateForRead();
      var recoveryAttempts = 0;
      while (true) {
        try {
          var transaction = session.getActiveTransaction();
          stream =
              IndexStreamSecurityDecorator.decorateStream(
                  this,
                  storage.getIndexDescStream(current.engineIdentifier(), current.engineReference(),
                      MultiValuesTransformer.INSTANCE,
                      transaction.getAtomicOperation()),
                  session);
          break;
        } catch (InvalidIndexEngineIdException ignore) {
          if (++recoveryAttempts >= 3) {
            throw new StaleIndexEngineException(
                storage.getName(),
                "Index '" + getName() + "' remained stale after owner-bound recovery for"
                    + " descriptor " + current.descriptorIdentity());
          }
          current = resolveOwnedEngine();
        }
      }
    } finally {
      releaseSharedLock();
    }

    final var indexChanges =
        session.getTransactionInternal().getIndexChangesInternal(getName());
    if (indexChanges == null) {
      return stream;
    }

    final var txStream =
        StreamSupport.stream(
            new PureTxMultiValueBetweenIndexBackwardSplititerator(
                this, null, true, null, true, indexChanges),
            false);

    if (indexChanges.cleared) {
      return IndexStreamSecurityDecorator.decorateStream(this, txStream, session);
    }

    return IndexStreamSecurityDecorator.decorateStream(
        this, mergeTxAndBackedStreams(indexChanges, txStream, stream, false), session);
  }
}
