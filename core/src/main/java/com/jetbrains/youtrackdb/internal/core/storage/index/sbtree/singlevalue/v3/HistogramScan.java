package com.jetbrains.youtrackdb.internal.core.storage.index.sbtree.singlevalue.v3;

import com.jetbrains.youtrackdb.internal.common.comparator.DefaultComparator;
import com.jetbrains.youtrackdb.internal.core.index.CompositeKey;
import javax.annotation.Nullable;

/** Tracks how far a histogram rebuild has copied the physical index rows. */
public final class HistogramScan {

  /** A null identity denotes a scan that has not started or has finished. */
  public record Position(@Nullable CompositeKey identity, boolean finished) {

    /** Treat the returned identity and its field values as read-only. */
    @Override
    public @Nullable CompositeKey identity() {
      return identity == null ? null : new CompositeKey(identity.getKeys());
    }

    public boolean positioned() {
      return identity != null;
    }

    /**
     * Compares the preprocessed write key to the version-free position in tree order.
     * CompositeKey compares only the common prefix, so a trailing version does not affect
     * the result.
     */
    public boolean includes(CompositeKey writeKey) {
      assert identity != null : "Only a positioned scan compares identities";
      return DefaultComparator.INSTANCE.compare(writeKey, identity) <= 0;
    }
  }

  private static final Position NOT_STARTED = new Position(null, false);
  private static final Position FINISHED = new Position(null, true);

  private final Runnable readGuard;
  private volatile Position position = NOT_STARTED;

  public HistogramScan(Runnable readGuard) {
    this.readGuard = readGuard;
  }

  public Position position() {
    return position;
  }

  // Only the cursor uses the stored identity directly. It does not mutate it.
  @Nullable CompositeKey resumeIdentity() {
    return position.identity;
  }

  void checkReadAllowed() {
    readGuard.run();
  }

  // The caller holds the tree lock. The last field is the version, not part of the identity.
  void advance(CompositeKey lastKey) {
    var fields = lastKey.getKeys();
    position = new Position(new CompositeKey(fields.subList(0, fields.size() - 1)), false);
  }

  void finish() {
    position = FINISHED;
  }
}
