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
  }

  record File(long id, BTreeFileStates pair, boolean bucket) {

    @Nullable State state() {
      var current = pair.snapshot.slot(bucket);
      return current != null && current.file == this ? current.state : null;
    }

    void remember(State state) {
      assert Thread.holdsLock(pair);
      assert state() == State.UNKNOWN;
      pair.snapshot = pair.snapshot.with(bucket, new Slot(this, state));
    }
  }

  private record Slot(File file, State state) {

  }

  private static final class Snapshot {

    private static final Snapshot EMPTY = new Snapshot(null, null, null, null);

    private final @Nullable Slot data;
    private final @Nullable Slot nullBucket;
    private final @Nullable Snapshot dataOnly;
    private final @Nullable Snapshot bucketOnly;

    private Snapshot(@Nullable Slot data, @Nullable Slot nullBucket,
        @Nullable Snapshot dataOnly, @Nullable Snapshot bucketOnly) {
      this.data = data;
      this.nullBucket = nullBucket;
      this.dataOnly = dataOnly;
      this.bucketOnly = bucketOnly;
    }

    @Nullable Slot slot(boolean bucket) {
      return bucket ? nullBucket : data;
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
