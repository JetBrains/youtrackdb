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

package com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3;

import com.jetbrains.youtrackdb.internal.core.storage.cache.WriteCache;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation.CommitResult;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.atomicoperations.AtomicOperation.CommitResultCallback;
import com.jetbrains.youtrackdb.internal.core.storage.memory.DirectMemoryOnlyDiskCache;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import javax.annotation.Nullable;

/**
 * The two physical files of a B-tree share one state snapshot and one discovery monitor.
 *
 * <p>A file without a slot is pending or released. Its reads use the existing page path without
 * discovery. A slot with state {@link State#UNKNOWN} allows discovery from committed pages.
 */
public final class BTreeFileStates {

  enum State {
    UNKNOWN, UNINITIALISED, INITIALISED, IN_DOUBT
  }

  record Binding(File data, File nullBucket) {

    File file(boolean bucket) {
      return bucket ? nullBucket : data;
    }

    Snapshot snapshot() {
      return data.pair.snapshot;
    }

    Claim claimInitialization(AtomicOperation operation, boolean initializeData,
        boolean initializeBucket) {
      var pair = data.pair;
      assert Thread.holdsLock(pair);
      var current = pair.snapshot;
      var dataSlot = initializeData ? current.uninitialisedSlot(data) : null;
      var bucketSlot = initializeBucket ? current.uninitialisedSlot(nullBucket) : null;
      var ticket = current.ownedInitialization(data, operation);
      if (ticket == null) {
        ticket = current.ownedInitialization(nullBucket, operation);
      }
      if (ticket == null) {
        ticket = pair.new Initialization(operation);
      }
      return pair.new Claim(ticket, dataSlot, bucketSlot);
    }
  }

  record File(long id, BTreeFileStates pair, boolean bucket) {

    @Nullable State state() {
      return pair.snapshot.state(this);
    }

    boolean isClaimed() {
      assert Thread.holdsLock(pair);
      var slot = pair.snapshot.slot(this);
      return slot != null && slot.owner != null;
    }

    void remember(State state) {
      assert Thread.holdsLock(pair);
      assert state() == State.UNKNOWN;
      pair.snapshot = pair.snapshot.with(bucket, new Slot(this, state));
    }
  }

  private static final class Slot {

    private final File file;
    private final State state;
    // Only accessed under the pair monitor. Readers use only the immutable state.
    private @Nullable Initialization owner;

    private Slot(File file, State state) {
      this.file = file;
      this.state = state;
    }
  }

  static final class Snapshot {

    private static final Snapshot EMPTY = new Snapshot(null, null, null, null);

    // Set before publication only. A result reserves its combined snapshot before applying pages.
    private @Nullable Slot data;
    private @Nullable Slot nullBucket;
    private @Nullable Snapshot dataOnly;
    private @Nullable Snapshot bucketOnly;

    private Snapshot(@Nullable Slot data, @Nullable Slot nullBucket,
        @Nullable Snapshot dataOnly, @Nullable Snapshot bucketOnly) {
      this.data = data;
      this.nullBucket = nullBucket;
      this.dataOnly = dataOnly;
      this.bucketOnly = bucketOnly;
    }

    @Nullable State state(File file) {
      var slot = slot(file);
      return slot == null ? null : slot.state;
    }

    private @Nullable Slot slot(File file) {
      var slot = file.bucket ? nullBucket : data;
      return slot != null && slot.file == file ? slot : null;
    }

    private @Nullable Initialization ownedInitialization(File file, AtomicOperation operation) {
      var slot = slot(file);
      var owner = slot == null ? null : slot.owner;
      return owner != null && owner.operation == operation && owner.isEnrolled(slot) ? owner : null;
    }

    private Slot uninitialisedSlot(File file) {
      var slot = slot(file);
      if (slot == null || slot.state != State.UNINITIALISED || slot.owner != null) {
        throw new IllegalStateException("B-tree file is not bound and uninitialised: " + file.id);
      }
      return slot;
    }

    Snapshot with(boolean bucket, Slot slot) {
      // Build the one-file views now so uncertain apply can release either slot without
      // allocating. Reuse the sibling view when its state is unchanged.
      if (bucket) {
        var newBucketOnly = new Snapshot(null, slot, null, null);
        return data == null ? newBucketOnly : new Snapshot(data, slot,
            dataOnly == null ? this : dataOnly, newBucketOnly);
      }
      var newDataOnly = new Snapshot(slot, null, null, null);
      return nullBucket == null ? newDataOnly : new Snapshot(slot, nullBucket,
          newDataOnly, bucketOnly == null ? this : bucketOnly);
    }

    Snapshot without(boolean bucket) {
      if (bucket) {
        return dataOnly != null ? dataOnly : data != null ? this : EMPTY;
      }
      return bucketOnly != null ? bucketOnly : nullBucket != null ? this : EMPTY;
    }
  }

  private volatile Snapshot snapshot = Snapshot.EMPTY;

  /** Tentative slots selected by one put. Registration transfers them to the result ticket. */
  final class Claim implements AutoCloseable {

    private final Initialization ticket;
    private final @Nullable Participant data;
    private final @Nullable Participant bucket;

    private Claim(Initialization ticket, @Nullable Slot data, @Nullable Slot bucket) {
      this.ticket = ticket;
      this.data = data == null ? null : new Participant(data);
      this.bucket = bucket == null ? null : new Participant(bucket);
      // Prepare every result view before reserving any slot or registering any callback.
      if (data != null) {
        data.owner = ticket;
      }
      if (bucket != null) {
        bucket.owner = ticket;
      }
    }

    boolean initializesData() {
      return data != null;
    }

    boolean initializesBucket() {
      return bucket != null;
    }

    void register() {
      synchronized (BTreeFileStates.this) {
        if (data != null) {
          ticket.operation.registerCommitResult(data.slot.file.id, ticket);
          ticket.data = data;
        }
        if (bucket != null) {
          try {
            ticket.operation.registerCommitResult(bucket.slot.file.id, ticket);
            ticket.bucket = bucket;
          } catch (Throwable failure) {
            if (data != null) {
              // The data callback cannot be withdrawn. Prevent publication without its pages.
              ticket.operation.rollbackInProgress();
            }
            throw failure;
          }
        }
      }
    }

    @Override
    public void close() {
      synchronized (BTreeFileStates.this) {
        releaseIfTentative(data);
        releaseIfTentative(bucket);
      }
    }

    private void releaseIfTentative(@Nullable Participant participant) {
      if (participant != null && participant.slot.owner == ticket
          && !ticket.isEnrolled(participant.slot)) {
        participant.slot.owner = null;
      }
    }
  }

  private record Participant(Slot slot, Snapshot applied, Snapshot inDoubt) {

    private Participant(Slot slot) {
      this(slot,
          Snapshot.EMPTY.with(slot.file.bucket, new Slot(slot.file, State.INITIALISED)),
          Snapshot.EMPTY.with(slot.file.bucket, new Slot(slot.file, State.IN_DOUBT)));
    }

    Snapshot resultView(CommitResult result) {
      return result == CommitResult.APPLIED ? applied : inDoubt;
    }
  }

  /** Prepared result for one operation. Several file registrations may share it. */
  private final class Initialization implements CommitResultCallback {

    private final AtomicOperation operation;
    private final Snapshot combined = new Snapshot(null, null, null, null);
    private @Nullable Participant data;
    private @Nullable Participant bucket;
    private boolean settled;

    private Initialization(AtomicOperation operation) {
      this.operation = operation;
    }

    private boolean isEnrolled(Slot slot) {
      return (data != null && data.slot == slot) || (bucket != null && bucket.slot == slot);
    }

    @Override
    public void accept(long fileId, CommitResult result) {
      synchronized (BTreeFileStates.this) {
        if (settled) {
          return;
        }
        settled = true;
        if (data != null) {
          data.slot.owner = null;
        }
        if (bucket != null) {
          bucket.slot.owner = null;
        }
        if (result != CommitResult.ROLLED_BACK) {
          var current = snapshot;
          boolean replaceData = data != null && current.data == data.slot;
          boolean replaceBucket = bucket != null && current.nullBucket == bucket.slot;
          if (replaceData || replaceBucket) {
            // Keep the live sibling view. It may have changed since registration.
            var dataView = replaceData ? data.resultView(result) : current.without(true);
            var bucketView = replaceBucket ? bucket.resultView(result) : current.without(false);
            snapshot = merge(dataView, bucketView);
          }
        }
      }
    }

    private Snapshot merge(Snapshot dataView, Snapshot bucketView) {
      if (dataView == Snapshot.EMPTY) {
        return bucketView;
      }
      if (bucketView == Snapshot.EMPTY) {
        return dataView;
      }
      combined.data = dataView.data;
      combined.nullBucket = bucketView.nullBucket;
      combined.dataOnly = dataView;
      combined.bucketOnly = bucketView;
      return combined;
    }
  }

  private synchronized void attach(File file) {
    snapshot = snapshot.with(file.bucket, new Slot(file, State.UNKNOWN));
  }

  private synchronized void detach(File file) {
    if (file.state() != null) {
      snapshot = snapshot.without(file.bucket);
    }
  }

  /** The registry belongs to one open storage. Read paths use the bound tokens directly. */
  public static final class Registry {

    private final WriteCache writeCache;
    @Nullable private final LongOpenHashSet appliedMemoryFiles;
    private final Long2ObjectOpenHashMap<File> bindings = new Long2ObjectOpenHashMap<>();
    private final Long2ObjectOpenHashMap<AtomicOperation> applyingCreates =
        new Long2ObjectOpenHashMap<>();

    public Registry(WriteCache writeCache) {
      this.writeCache = writeCache;
      appliedMemoryFiles = writeCache instanceof DirectMemoryOnlyDiskCache
          ? new LongOpenHashSet() : null;
    }

    synchronized Binding bind(long dataId, long nullId) {
      var data = bindings.get(dataId);
      var bucket = bindings.get(nullId);
      if (data != null && bucket != null) {
        assert data.pair == bucket.pair;
        return new Binding(data, bucket);
      }
      var pair = data != null ? data.pair : bucket != null ? bucket.pair : new BTreeFileStates();
      // Check both files before registering either. A failed cache check must leave no token.
      boolean attachData = data == null && isCommitted(dataId);
      boolean attachBucket = bucket == null && isCommitted(nullId);
      synchronized (pair) {
        var snapshot = pair.snapshot;
        boolean registerData = data == null;
        boolean registerBucket = bucket == null;
        if (data == null) {
          data = new File(dataId, pair, false);
          if (attachData) {
            snapshot = snapshot.with(false, new Slot(data, State.UNKNOWN));
          }
        }
        if (bucket == null) {
          bucket = new File(nullId, pair, true);
          if (attachBucket) {
            snapshot = snapshot.with(true, new Slot(bucket, State.UNKNOWN));
          }
        }
        assert data.pair == bucket.pair;
        var binding = new Binding(data, bucket);
        bindings.ensureCapacity(bindings.size() + (registerData ? 1 : 0)
            + (registerBucket ? 1 : 0) + 1);
        if (registerData) {
          bindings.put(dataId, data);
        }
        if (registerBucket) {
          bindings.put(nullId, bucket);
        }
        pair.snapshot = snapshot;
        return binding;
      }
    }

    private boolean isCommitted(long id) {
      // Disk installs files during apply. Memory installs them earlier, so only the
      // lifecycle report can tell whether a new memory file committed.
      return !applyingCreates.containsKey(id)
          && (appliedMemoryFiles != null ? appliedMemoryFiles.contains(id)
              : writeCache.exists(id));
    }

    public synchronized void beginCreate(AtomicOperation operation, long id) {
      applyingCreates.put(id, operation);
    }

    public synchronized void finishCreate(AtomicOperation operation, long id, boolean applied) {
      // A booked disk ID can be reserved again by a different operation after a rollback.
      var applying = applyingCreates.get(id);
      if (applying != null && applying != operation) {
        return;
      }
      applyingCreates.remove(id);
      if (applied) {
        if (appliedMemoryFiles != null) {
          appliedMemoryFiles.add(id);
        }
        var file = bindings.get(id);
        if (file != null && file.state() == null) {
          file.pair.attach(file);
        }
      } else {
        var file = bindings.get(id);
        if (file != null && file.state() == null) {
          bindings.remove(id);
        }
      }
    }

    public synchronized void readded(long id) {
      var file = bindings.get(id);
      if (file != null) {
        file.pair.attach(file);
      }
    }

    public synchronized void deleted(long id) {
      var file = bindings.get(id);
      if (file != null) {
        file.pair.detach(file);
        bindings.remove(id);
      }
      if (appliedMemoryFiles != null) {
        appliedMemoryFiles.remove(id);
      }
    }

    public synchronized void invalidate(long id) {
      // Removing from a hash table can shrink it. Each removal has already taken effect
      // when the table tries to allocate its smaller arrays.
      var file = bindings.get(id);
      if (file != null) {
        file.pair.detach(file);
      }
      try {
        bindings.remove(id);
      } catch (OutOfMemoryError ignored) {
      }
      try {
        applyingCreates.remove(id);
      } catch (OutOfMemoryError ignored) {
      }
      if (appliedMemoryFiles != null) {
        try {
          appliedMemoryFiles.remove(id);
        } catch (OutOfMemoryError ignored) {
        }
      }
    }

    public synchronized void clear() {
      for (var file : bindings.values()) {
        file.pair.detach(file);
      }
      bindings.clear();
      applyingCreates.clear();
      if (appliedMemoryFiles != null) {
        appliedMemoryFiles.clear();
      }
    }
  }
}
