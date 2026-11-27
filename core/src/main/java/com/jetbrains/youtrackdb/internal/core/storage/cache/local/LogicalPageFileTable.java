package com.jetbrains.youtrackdb.internal.core.storage.cache.local;

import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileIdentity;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.PageFileNames;
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.paginated.wal.LogSequenceNumber;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Layout 28 disk-cache logical inventory. Callers supply existing file or lifecycle exclusion.
 * Lookups never probe disk. Reservations, hides and deletions are session-only states.
 */
final class LogicalPageFileTable {

  enum Kind {
    LIVE, RESERVED, HIDDEN, DELETED
  }

  record State(PageFileIdentity identity, Extents extents,
      boolean diskPresent, boolean nonDurable, Kind kind, LogSequenceNumber creationLsn,
      LogSequenceNumber dropEndLsn) {

    long logicalExtent() {
      return extents.logical.get();
    }

    long diskExtent() {
      return extents.written.get();
    }
  }

  /** Growth is lock-free. Shrink requires the caller's existing file and flush exclusion. */
  static final class Extents {

    private final AtomicLong logical;
    private final AtomicLong written;

    Extents(long logical, long written) {
      this.logical = new AtomicLong(logical);
      this.written = new AtomicLong(written);
    }

    void allocateThrough(long pages) {
      logical.accumulateAndGet(pages, Math::max);
    }

    void writtenThrough(long pages) {
      written.accumulateAndGet(pages, Math::max);
    }

    void shrink(long pages) {
      logical.set(pages);
      written.accumulateAndGet(pages, Math::min);
    }
  }

  // Background writes consult this table without acquiring filesLock.
  private final Map<Integer, State> states = new ConcurrentHashMap<>();

  // Callers use WOWCache's existing filesLock. An interrupted submitter can release it before
  // executor deletion finishes, so inventory publication must also tolerate concurrent mutation.
  // Name lookups and background enumeration need no lock or copy.
  private final Map<String, Integer> liveNames = new ConcurrentHashMap<>();
  private final java.util.Set<Integer> hiddenIds = ConcurrentHashMap.newKeySet();

  private record Inventory(long version, Map<String, Integer> snapshot) {
  }

  private final AtomicReference<Inventory> inventory =
      new AtomicReference<>(new Inventory(0, Map.of()));

  Map<String, Integer> inventory() {
    var current = inventory.get();
    var snapshot = current.snapshot();
    if (snapshot == null) {
      snapshot = copyLiveNames();
      // A mutation invalidates the version even when no snapshot is cached. Never let a late
      // reader publish a copy that predates that invalidation.
      inventory.compareAndSet(current, new Inventory(current.version(), snapshot));
    }
    return snapshot;
  }

  // Separate copying from publication so tests can interleave executor deletion deterministically.
  Map<String, Integer> copyLiveNames() {
    return Map.copyOf(liveNames);
  }

  Integer fileId(String name) {
    return liveNames.get(name);
  }

  Collection<Integer> liveIds() {
    return liveNames.values();
  }

  Collection<Integer> hiddenIds() {
    return hiddenIds;
  }

  List<String> deletedFiles() {
    return states.values().stream().filter(state -> state.kind() != Kind.LIVE)
        .map(state -> PageFileNames.layout28(state.identity())).toList();
  }

  private void invalidateInventory() {
    // Mutations are constant time. Only cold inventory readers pay for an immutable copy.
    inventory.updateAndGet(current -> new Inventory(current.version() + 1, null));
  }

  static PageFileIdentity resolve(String name, int expectedId) {
    var identity = PageFileNames.parseLayout28(name).orElseThrow(
        () -> new IllegalArgumentException("Not a canonical layout 28 logical name: " + name));
    if (identity.internalId() != expectedId) {
      throw new IllegalArgumentException("Page-file name and id disagree: " + name + ", "
          + expectedId);
    }
    return identity;
  }

  void reserve(String name, int expectedId) {
    put(name, expectedId, Kind.RESERVED, null);
  }

  void delete(String name, int expectedId) {
    put(name, expectedId, Kind.DELETED, null);
  }

  void finalizeAbsentDrop(String name, int expectedId, LogSequenceNumber dropEndLsn) {
    put(name, expectedId, Kind.DELETED, dropEndLsn);
  }

  void finalizeHiddenDrop(int internalId, State hidden) {
    // Hiding already removed the name. Publish DELETED only after all hidden membership
    // cleanup so an admissible registration cannot race a later name or membership removal.
    hiddenIds.remove(internalId);
    states.put(internalId, new State(hidden.identity(), null, false, false, Kind.DELETED,
        null, hidden.dropEndLsn()));
  }

  void hide(String name, int expectedId, LogSequenceNumber dropEndLsn) {
    put(name, expectedId, Kind.HIDDEN, dropEndLsn);
  }

  void register(String name, int expectedId, boolean nonDurable) {
    register(name, expectedId, nonDurable, 0, 0, true, null, true);
  }

  void register(String name, int expectedId, boolean nonDurable, long logicalExtent,
      long diskExtent, boolean diskPresent) {
    register(name, expectedId, nonDurable, logicalExtent, diskExtent, diskPresent, null);
  }

  void register(String name, int expectedId, boolean nonDurable, long logicalExtent,
      long diskExtent, boolean diskPresent, LogSequenceNumber creationLsn) {
    register(name, expectedId, nonDurable, logicalExtent, diskExtent, diskPresent, creationLsn,
        false);
  }

  private void register(String name, int expectedId, boolean nonDurable, long logicalExtent,
      long diskExtent, boolean diskPresent, LogSequenceNumber creationLsn,
      boolean metadataOnly) {
    var identity = resolve(name, expectedId);
    states.compute(expectedId, (key, previous) -> {
      requireNotHidden(expectedId, previous);
      boolean refresh = previous != null && previous.kind() == Kind.LIVE;
      var extents = refresh ? previous.extents() : new Extents(logicalExtent, diskExtent);
      // Metadata refresh and completion share this atomic update. Preserve published disk
      // presence on refresh. Only an explicit refresh can add disk presence.
      boolean publishedDiskPresent = diskPresent;
      if (refresh) {
        publishedDiskPresent = previous.diskPresent() || (!metadataOnly && diskPresent);
      }
      return new State(identity, extents, publishedDiskPresent,
          nonDurable, Kind.LIVE, refresh ? previous.creationLsn() : creationLsn, null);
    });
    if (liveNames.put(name, expectedId) == null) {
      invalidateInventory();
    }
  }

  /** Extents identity is a lifetime token, not a snapshot of mutable metadata or growth. */
  boolean isCurrent(int internalId, Extents token) {
    var current = live(internalId);
    return current != null && current.extents() == token;
  }

  /**
   * Caller proves that every page below completedPrefix is initialized and orders lifecycle
   * changes from the pre-creation token check through completion. Growth needs no exclusion.
   * This is not a maximum-page-written API and must never be supplied a prefix with holes.
   */
  boolean publishCompleted(int internalId, Extents token, long completedPrefix) {
    return publishCompleted(internalId, token, completedPrefix, () -> {
    });
  }

  // The hook lets tests pause after reading current state while the atomic update is held.
  boolean publishCompleted(int internalId, Extents token, long completedPrefix,
      Runnable afterRead) {
    var published = new boolean[1];
    states.computeIfPresent(internalId, (key, current) -> {
      if (current.kind() != Kind.LIVE || current.extents() != token) {
        return current;
      }
      afterRead.run();
      token.writtenThrough(completedPrefix);
      published[0] = true;
      return new State(current.identity(), token, true, current.nonDurable(), Kind.LIVE,
          current.creationLsn(), null);
    });
    return published[0];
  }

  private void put(String name, int expectedId, Kind kind, LogSequenceNumber dropEndLsn) {
    var identity = resolve(name, expectedId);
    states.compute(expectedId, (key, current) -> {
      if (kind == Kind.RESERVED) {
        requireNotHidden(expectedId, current);
      }
      return new State(identity, null, false, false, kind, null, dropEndLsn);
    });
    if (kind == Kind.HIDDEN) {
      hiddenIds.add(expectedId);
    } else {
      hiddenIds.remove(expectedId);
    }
    if (liveNames.remove(name, expectedId)) {
      invalidateInventory();
    }
  }

  // Remove session membership without changing the physical file.
  void forget(int internalId) {
    var previous = states.remove(internalId);
    hiddenIds.remove(internalId);
    if (previous != null) {
      liveNames.remove(PageFileNames.layout28(previous.identity()));
      invalidateInventory();
    }
  }

  State live(String name, int expectedId) {
    resolve(name, expectedId);
    return live(expectedId);
  }

  State state(int internalId) {
    return states.get(internalId);
  }

  State live(int internalId) {
    var state = states.get(internalId);
    return state != null && state.kind() == Kind.LIVE ? state : null;
  }

  State reservation(int internalId) {
    var state = states.get(internalId);
    return state != null && state.kind() == Kind.RESERVED ? state : null;
  }

  // Identity comparison prevents a late owner from removing a replacement reservation or LIVE.
  void releaseReservation(int internalId, State owned) {
    states.computeIfPresent(internalId, (key, current) -> current == owned ? null : current);
  }

  boolean reserved(int internalId) {
    var state = states.get(internalId);
    return state != null && state.kind() == Kind.RESERVED;
  }

  State hidden(int internalId) {
    var state = states.get(internalId);
    return state != null && state.kind() == Kind.HIDDEN ? state : null;
  }

  private static void requireNotHidden(int internalId, State state) {
    if (state != null && state.kind() == Kind.HIDDEN) {
      throw new IllegalStateException("Page file is hidden: " + internalId);
    }
  }

  boolean deleted(int internalId) {
    var state = states.get(internalId);
    return state != null && (state.kind() == Kind.DELETED || state.kind() == Kind.HIDDEN);
  }

  void clear() {
    states.clear();
    liveNames.clear();
    hiddenIds.clear();
    invalidateInventory();
  }
}
