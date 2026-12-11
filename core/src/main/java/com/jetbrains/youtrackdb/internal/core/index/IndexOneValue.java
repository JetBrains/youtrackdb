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
import com.jetbrains.youtrackdb.internal.core.index.iterator.PureTxBetweenIndexBackwardSpliterator;
import com.jetbrains.youtrackdb.internal.core.index.iterator.PureTxBetweenIndexForwardSpliterator;
import com.jetbrains.youtrackdb.internal.core.storage.Storage;
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransaction;
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransactionImpl;
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransactionIndexChanges;
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransactionIndexChanges.OPERATION;
import java.util.Collection;
import java.util.Comparator;
import java.util.Iterator;
import java.util.Objects;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/**
 * Abstract Index implementation that allows only one value for a key.
 */
public abstract class IndexOneValue extends IndexAbstract {

  public IndexOneValue(@Nullable RID identity, @Nonnull FrontendTransactionImpl transaction,
      @Nonnull Storage storage) {
    super(identity, transaction, storage);
  }

  public IndexOneValue(@Nonnull Storage storage) {
    super(storage);
  }

  @Nullable @Deprecated
  @Override
  public Object get(DatabaseSessionEmbedded session, Object key) {
    final Iterator<RID> iterator;
    try (var stream = getRids(session, key)) {
      iterator = stream.iterator();
      if (iterator.hasNext()) {
        return iterator.next();
      }
    }

    return null;
  }

  @Override
  public Stream<RID> getRidsIgnoreTx(DatabaseSessionEmbedded session, Object key) {
    return getRidsIgnoreTx(session, key, true);
  }

  private Stream<RID> getRidsIgnoreTx(DatabaseSessionEmbedded session, Object key,
      boolean ascending) {
    key = getCollatingValue(key);

    acquireSharedLock();
    Stream<RID> stream;
    try {
      if (isNeverBuilt(state())) {
        // Unbuilt, transaction-deferred index: no engine yet, so a value lookup finds nothing.
        // Returning an empty stream keeps get()/getRids() on a deferred handle NPE-free and
        // consistent with size() == 0, rather than passing indexId = -1 into the storage engine.
        return Stream.empty();
      }
      var current = engineStateForRead();
      var recoveryAttempts = 0;
      while (true) {
        try {
          var transaction = session.getActiveTransaction();
          stream =
              storage.getIndexValues(current.engineIdentifier(), current.engineReference(), key,
                  transaction.getAtomicOperation(), ascending);
          stream = IndexStreamSecurityDecorator.decorateRidStream(this, stream, session);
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
    return stream;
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
    key = getCollatingValue(key);

    var stream = getRidsIgnoreTx(session, key, ascending);

    final var indexChanges =
        session.getTransactionInternal().getIndexChangesInternal(getName());
    if (indexChanges == null) {
      return stream;
    }

    RID rid;
    if (!indexChanges.cleared) {
      // BEGIN FROM THE UNDERLYING RESULT SET
      rid = stream.findFirst().orElse(null);
    } else {
      rid = null;
    }

    final var txIndexEntry = calculateTxIndexEntryCollated(key, rid, indexChanges);
    if (txIndexEntry == null) {
      return Stream.empty();
    }

    return IndexStreamSecurityDecorator.decorateRidStream(this, Stream.of(txIndexEntry.second()),
        session);
  }

  @Override
  public Stream<RawPair<Object, RID>> streamEntries(DatabaseSessionEmbedded session,
      Collection<?> keys, boolean ascSortOrder) {
    final var sortedKeys =
        RequestedIndexKeys.distinctSorted(keys, this::getCollatingValue, ascSortOrder);

    var transaction = session.getActiveTransaction();
    var stream =
        IndexStreamSecurityDecorator.decorateStream(
            this,
            sortedKeys.stream()
                .flatMap(
                    (key) -> {
                      // streamEntries has already collated this requested key.
                      final var collatedKey = key;
                      acquireSharedLock();
                      try {
                        var current = engineStateForRead();
                        var recoveryAttempts = 0;
                        while (true) {
                          try {
                            return storage
                                .getIndexValues(
                                    current.engineIdentifier(), current.engineReference(),
                                    collatedKey, transaction.getAtomicOperation())
                                .map((rid) -> new RawPair<>(collatedKey, rid));
                          } catch (InvalidIndexEngineIdException ignore) {
                            if (++recoveryAttempts >= 3) {
                              throw new StaleIndexEngineException(
                                  storage.getName(),
                                  "Index '" + getName()
                                      + "' remained stale after owner-bound recovery for"
                                      + " descriptor " + current.descriptorIdentity());
                            }
                            current = resolveOwnedEngine();
                          }
                        }
                      } finally {
                        releaseSharedLock();
                      }
                    })
                .filter(Objects::nonNull),
            session);
    final var indexChanges =
        session.getTransactionInternal().getIndexChangesInternal(getName());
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
            .map((key) -> calculateTxIndexEntryCollated(key, null, indexChanges))
            .filter(Objects::nonNull)
            .sorted(keyComparator);

    if (indexChanges.cleared) {
      return IndexStreamSecurityDecorator.decorateStream(this, txStream, session);
    }

    return IndexStreamSecurityDecorator.decorateStream(
        this, mergeTxAndBackedStreams(indexChanges, txStream, stream, ascSortOrder, true), session);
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
                      current.engineIdentifier(), current.engineReference(),
                      fromKey, fromInclusive, toKey, toInclusive, ascOrder, null,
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
              new PureTxBetweenIndexForwardSpliterator(
                  this, fromKey, fromInclusive, toKey, toInclusive, indexChanges),
              false);
    } else {
      txStream =
          StreamSupport.stream(
              new PureTxBetweenIndexBackwardSpliterator(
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
                      fromKey, fromInclusive, ascOrder, null,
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
              new PureTxBetweenIndexForwardSpliterator(
                  this, fromKey, fromInclusive, lastKey, true, indexChanges),
              false);
    } else {
      txStream =
          StreamSupport.stream(
              new PureTxBetweenIndexBackwardSpliterator(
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
                      current.engineIdentifier(), current.engineReference(), toKey, toInclusive,
                      ascOrder,
                      null, transaction.getAtomicOperation()),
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
              new PureTxBetweenIndexForwardSpliterator(
                  this, firstKey, true, toKey, toInclusive, indexChanges),
              false);
    } else {
      txStream =
          StreamSupport.stream(
              new PureTxBetweenIndexBackwardSpliterator(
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
  public long size(DatabaseSessionEmbedded session) {
    acquireSharedLock();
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
          return storage.getIndexSize(current.engineIdentifier(), current.engineReference(), null,
              transaction.getAtomicOperation());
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
                      null,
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
            new PureTxBetweenIndexForwardSpliterator(this, null, true, null, true, indexChanges),
            false);
    if (indexChanges.cleared) {
      return IndexStreamSecurityDecorator.decorateStream(this, txStream, session);
    }

    return IndexStreamSecurityDecorator.decorateStream(
        this, mergeTxAndBackedStreams(indexChanges, txStream, stream, true), session);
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
                      null,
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
            new PureTxBetweenIndexBackwardSpliterator(this, null, true, null, true, indexChanges),
            false);
    if (indexChanges.cleared) {
      return IndexStreamSecurityDecorator.decorateStream(this, txStream, session);
    }

    return IndexStreamSecurityDecorator.decorateStream(
        this, mergeTxAndBackedStreams(indexChanges, txStream, stream, false), session);
  }

  @Override
  public boolean isUnique() {
    return true;
  }

  @Nullable public RawPair<Object, RID> calculateTxIndexEntry(
      Object key, final RID backendValue, final FrontendTransactionIndexChanges indexChanges) {
    return calculateTxIndexEntryCollated(getCollatingValue(key), backendValue, indexChanges);
  }

  @Nullable private RawPair<Object, RID> calculateTxIndexEntryCollated(
      Object key, final RID backendValue, FrontendTransactionIndexChanges indexChanges) {
    return calculateTxIndexEntryCollated(key, backendValue, indexChanges, true);
  }

  @Nullable private RawPair<Object, RID> calculateTxIndexEntryCollated(
      Object key, RID backendValue, FrontendTransactionIndexChanges indexChanges,
      boolean includePendingInsertion) {
    var holder = backendValue;
    RID insertion = null;
    final var changesPerKey = key == null ? indexChanges.nullKeyChanges
        : indexChanges.changesPerKey.get(key);
    if (changesPerKey != null) {
      for (var entry : changesPerKey.getEntriesAsList()) {
        var value = entry.getValue();
        if (entry.getOperation() == OPERATION.PUT) {
          insertion = value.getIdentity();
        } else if (value == null) {
          holder = null;
          insertion = null;
        } else if (value.getIdentity().equals(holder)) {
          holder = null;
        }
      }
    }

    RID result = holder;
    if (insertion != null) {
      // When merging, suppress pending insertions owned by the other stream.
      if (includePendingInsertion) {
        result = insertion;
      } else {
        result = null;
      }
    }
    return result == null ? null : new RawPair<>(key, result);
  }

  private Stream<RawPair<Object, RID>> mergeTxAndBackedStreams(
      FrontendTransactionIndexChanges indexChanges,
      Stream<RawPair<Object, RID>> txStream,
      Stream<RawPair<Object, RID>> backedStream,
      boolean ascSortOrder) {
    return mergeTxAndBackedStreams(indexChanges, txStream, backedStream, ascSortOrder, false);
  }

  private Stream<RawPair<Object, RID>> mergeTxAndBackedStreams(
      FrontendTransactionIndexChanges indexChanges,
      Stream<RawPair<Object, RID>> txStream,
      Stream<RawPair<Object, RID>> backedStream,
      boolean ascSortOrder, boolean requestedKeys) {
    Comparator<RawPair<Object, RID>> comparator;
    if (ascSortOrder) {
      comparator = AscComparator.INSTANCE;
    } else {
      comparator = DescComparator.INSTANCE;
    }

    return Streams.mergeSortedSpliterators(
        txStream,
        backedStream
            .map(
                (entry) -> {
                  // Range iterators walk only ordinary changes. A stored null row
                  // owns the null-key result unless this is a requested-key scan.
                  var backedRowOwnsNullKeyResult = !requestedKeys && entry.first() == null;
                  var collatedKey =
                      requestedKeys ? entry.first() : getCollatingValue(entry.first());
                  return calculateTxIndexEntryCollated(
                      collatedKey, entry.second(), indexChanges, backedRowOwnsNullKeyResult);
                })
            .filter(Objects::nonNull),
        comparator);
  }

  @Override
  public IndexOneValue put(FrontendTransaction transaction, Object key,
      final Identifiable value) {
    refreshForFreshWork(transaction);
    stagePut(transaction, key, value);
    return this;
  }

  @Override
  public void stagePut(FrontendTransaction transaction, Object key, Identifiable value) {
    final var rid = (RecordIdInternal) value.getIdentity();

    if (!rid.isValidPosition()) {
      if (!(value instanceof DBRecord)) {
        throw new IllegalArgumentException(
            "Cannot store non persistent RID as index value for key '" + key + "'");
      }
    }
    key = getCollatingValue(key);

    transaction.stageIndexEntry(
        this, super.getName(), FrontendTransactionIndexChanges.OPERATION.PUT, key, rid);
  }
}
