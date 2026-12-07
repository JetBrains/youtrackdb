package com.jetbrains.youtrackdb.internal.core.gremlin.translator.step;

import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.YTDBQueryMetricsStep;
import java.util.NoSuchElementException;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.Traverser;
import org.apache.tinkerpop.gremlin.process.traversal.step.util.AbstractStep;
import org.apache.tinkerpop.gremlin.process.traversal.util.DefaultTraversal.PartialPullStep;
import org.apache.tinkerpop.gremlin.process.traversal.util.FastNoSuchElementException;
import org.apache.tinkerpop.gremlin.structure.util.CloseableIterator;

/**
 * Owns synchronous pulls of a retained mixed-query suffix and releases its exact boundary.
 * This component supports explicit close between pulls and reentry during release.
 */
public final class MixedQueryOwnerStep<E> extends AbstractStep<E, E> implements AutoCloseable {

  private volatile YTDBMatchPlanStep<?, ?> boundary;
  private boolean prepared;
  private IllegalStateException preparationRefusal;
  private boolean pulling;
  private boolean ended;
  private YTDBMatchPlanStep<?, ?> releaseOnReturn;
  // Only the pull adapter uses this remainder. Direct terminals pull the native suffix.
  private Traverser.Admin<E> held;

  public MixedQueryOwnerStep(Traversal.Admin<?, E> traversal, YTDBMatchPlanStep<?, ?> boundary) {
    super(traversal);
    bindBoundary(boundary);
  }

  /** Binds a fresh owner to the exact first step of its own root. */
  public void bindBoundary(YTDBMatchPlanStep<?, ?> boundary) {
    var root = getTraversal();
    if (this.boundary != null || boundary.getTraversal() != root
        || root.getStartStep() != boundary || !boundary.isMixedBoundary()) {
      throw new IllegalArgumentException("Expected a mixed boundary on the same traversal");
    }
    this.boundary = boundary;
    boundary.attachPartialOwner(this);
  }

  /** Creates the exact scalar dispatch without opening either pull path. */
  public PartialPullStep<E> newPullStep() {
    return new PullStep();
  }

  /** Enables both pull paths after dispatch is staged and the children are locked. */
  public synchronized void completePreparation() {
    if (preparationRefusal != null) {
      throw preparationRefusal;
    }
    prepared = true;
  }

  private final class PullStep extends PartialPullStep<E> {

    private PullStep() {
      super(MixedQueryOwnerStep.this.getTraversal());
    }

    @Override
    public boolean hasNext() {
      synchronized (MixedQueryOwnerStep.this) {
        if (held != null) {
          checkLive();
          return true;
        }
      }
      return MixedQueryOwnerStep.this.hasNext() && boundary != null;
    }

    @Override
    public E nextScalar() {
      return claimResult(true).get();
    }

    @Override
    protected IllegalStateException preparationRefusal() {
      synchronized (MixedQueryOwnerStep.this) {
        return preparationRefusal;
      }
    }

    @Override
    public Traverser.Admin<E> next() {
      return processNextStart();
    }

    @Override
    protected Traverser.Admin<E> processNextStart() {
      return claimResult(false);
    }
  }

  private Traverser.Admin<E> claimResult(boolean scalar) {
    synchronized (this) {
      if (held != null) {
        return transfer(held, scalar);
      }
    }
    // Native pulls can call back into query close. Reserve the result only after the pull returns.
    var result = next();
    synchronized (this) {
      return transfer(result, scalar);
    }
  }

  // Called with the owner monitor held. Transfer wins here, or close has already invalidated it.
  private Traverser.Admin<E> transfer(Traverser.Admin<E> result, boolean scalar) {
    checkLive();
    if (boundary == null) {
      throw FastNoSuchElementException.instance();
    }
    if (scalar) {
      long remaining = result.bulk() - 1L;
      result.setBulk(remaining);
      held = remaining > 0L ? result : null;
    } else {
      held = null;
    }
    return result;
  }

  private void checkLive() {
    if (ended) {
      throw new IllegalStateException(
          "The original transaction for the partial MATCH is not active");
    }
    if (!prepared) {
      // Root locking exposes scalar dispatch before child lock callbacks have completed.
      if (preparationRefusal == null) {
        preparationRefusal = new IllegalStateException(
            "A read was attempted before the mixed query was ready."
                + " This traversal cannot finish preparation. Use a fresh traversal.");
      }
      throw preparationRefusal;
    }
    if (boundary != null) {
      boundary.requireLivePartialOwnership();
    }
  }

  private synchronized boolean enterPull() {
    checkLive();
    if (boundary == null) {
      return false;
    }
    if (pulling) {
      throw new IllegalStateException("A mixed query pull is already in progress");
    }
    pulling = true;
    return true;
  }

  @Override
  public boolean hasNext() {
    if (!enterPull()) {
      return false;
    }
    Throwable primary = null;
    try {
      var more = getPreviousStep().hasNext();
      synchronized (this) {
        checkLive();
      }
      if (!more) {
        close();
      }
      return more;
    } catch (RuntimeException | Error failure) {
      primary = failure;
      releaseAfterPullFailure(failure);
      throw failure;
    } finally {
      finishPull(primary);
    }
  }

  @Override
  public Traverser.Admin<E> next() {
    // Use the native suffix's lookahead and return its traverser without adding another buffer.
    return processNextStart();
  }

  @Override
  protected Traverser.Admin<E> processNextStart() {
    if (!enterPull()) {
      throw FastNoSuchElementException.instance();
    }
    Throwable primary = null;
    try {
      var result = getPreviousStep().next();
      synchronized (this) {
        checkLive();
        if (boundary == null) {
          throw FastNoSuchElementException.instance();
        }
        return result;
      }
    } catch (RuntimeException | Error failure) {
      primary = failure;
      releaseAfterPullFailure(failure);
      throw failure;
    } finally {
      finishPull(primary);
    }
  }

  void endTransaction() {
    YTDBMatchPlanStep<?, ?> owned;
    synchronized (this) {
      ended = true;
      held = null;
      owned = boundary;
      boundary = null;
      if (pulling) {
        releaseOnReturn = owned;
        return;
      }
    }
    releaseAtEnd(owned);
  }

  private void finishPull(Throwable primary) {
    YTDBMatchPlanStep<?, ?> owned;
    synchronized (this) {
      pulling = false;
      owned = releaseOnReturn;
      releaseOnReturn = null;
    }
    try {
      releaseAtEnd(owned);
    } catch (RuntimeException | Error cleanup) {
      if (primary == null || primary instanceof NoSuchElementException) {
        throw cleanup;
      }
      if (primary != cleanup) {
        primary.addSuppressed(cleanup);
      }
    }
  }

  private void releaseAtEnd(YTDBMatchPlanStep<?, ?> owned) {
    if (owned == null) {
      return;
    }
    boolean started = owned.isExecutionPlanBound();
    Throwable first = null;
    try {
      owned.close();
    } catch (RuntimeException | Error failure) {
      first = failure;
    }
    if (started) {
      // Close retained steps through their normal path, without changing the root's closed flag.
      for (var step : getTraversal().getSteps()) {
        // Metrics observes terminal close. Registry release must not call its listener.
        if (step != owned && step != this && !(step instanceof YTDBQueryMetricsStep<?>)) {
          try {
            CloseableIterator.closeIterator(step);
          } catch (RuntimeException | Error failure) {
            if (first == null) {
              first = failure;
            } else if (failure instanceof Error && !(first instanceof Error)) {
              failure.addSuppressed(first);
              first = failure;
            } else if (first != failure) {
              first.addSuppressed(failure);
            }
          }
        }
      }
    }
    if (first instanceof Error error) {
      throw error;
    }
    if (first instanceof RuntimeException failure) {
      throw failure;
    }
  }

  @Override
  public void close() {
    try {
      release();
    } catch (NoSuchElementException failure) {
      // Gremlin can interpret this exception as iteration completion.
      throw new IllegalStateException("Could not close the mixed query", failure);
    }
  }

  private void releaseAfterPullFailure(Throwable failure) {
    // Before the plan starts, a live original can retry the rejected startup callback.
    var owned = boundary;
    if (owned != null && owned.takeRetryableStartupFailure(failure)) {
      return;
    }
    if (failure instanceof NoSuchElementException) {
      // Keep the native exhaustion signal unless release itself fails.
      close();
      return;
    }
    try {
      release();
    } catch (RuntimeException | Error cleanup) {
      if (cleanup != failure) {
        failure.addSuppressed(cleanup);
      }
    }
  }

  private void release() {
    YTDBMatchPlanStep<?, ?> owned;
    synchronized (this) {
      // Retire the held result with the boundary, before cleanup can reenter the owner.
      held = null;
      owned = boundary;
      boundary = null;
    }
    if (owned != null) {
      owned.close();
    }
  }

  @Override
  public MixedQueryOwnerStep<E> clone() {
    var clone = (MixedQueryOwnerStep<E>) super.clone();
    // Traversal preparation binds a copied owner only after verifying its own boundary.
    clone.boundary = null;
    clone.prepared = false;
    clone.preparationRefusal = null;
    clone.held = null;
    clone.pulling = false;
    clone.ended = false;
    clone.releaseOnReturn = null;
    return clone;
  }
}
