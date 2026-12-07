package com.jetbrains.youtrackdb.internal.core.gremlin.translator.step;

import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.step.sideeffect.YTDBGraphStep;
import java.util.Iterator;
import java.util.Objects;
import java.util.Set;
import org.apache.tinkerpop.gremlin.process.traversal.Contains;
import org.apache.tinkerpop.gremlin.process.traversal.Operator;
import org.apache.tinkerpop.gremlin.process.traversal.P;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.Traverser;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.GraphStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.util.AbstractStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.util.BulkSet;
import org.apache.tinkerpop.gremlin.process.traversal.step.util.HasContainer;
import org.apache.tinkerpop.gremlin.process.traversal.traverser.TraverserRequirement;
import org.apache.tinkerpop.gremlin.process.traversal.util.EmptyTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.util.FastNoSuchElementException;
import org.apache.tinkerpop.gremlin.process.traversal.util.TraversalInterruptedException;
import org.apache.tinkerpop.gremlin.structure.Direction;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.structure.util.CloseableIterator;
import org.apache.tinkerpop.gremlin.util.function.BulkSetSupplier;

/**
 * Replaces out, dedup, aggregate, fold and a class scan with a without filter. The host is an
 * embedded YouTrackDB traversal ending in this step. Its sorted input carries vertices. The
 * constructor takes one outgoing edge label, the resolved aggregate key from either spelling of
 * without, one scan label, and the native choice of whether to include subclasses.
 *
 * <p>The key names only an unseeded side effect with the default aggregate reducer. Callers may
 * replace its value during iteration. The traversal uses no sacks, path history or step labels.
 * The step opens its scan after strategies run. No strategy may add filters or other steps to
 * the replaced expansion or scan. This includes subgraph filters.
 */
public final class YTDBChildrenLinkExclusionStep extends AbstractStep<Vertex, Vertex>
    implements AutoCloseable {

  private final String edgeLabel;
  private final String key;
  private final String scanLabel;
  private final boolean polymorphic;
  private boolean started;
  private BulkSet<Vertex> batch;
  private transient Iterator<Vertex> scan;

  public YTDBChildrenLinkExclusionStep(
      Traversal.Admin<?, ?> traversal, String edgeLabel, String key, String scanLabel,
      boolean polymorphic) {
    super(traversal);
    this.edgeLabel = Objects.requireNonNull(edgeLabel);
    this.key = Objects.requireNonNull(key);
    this.scanLabel = Objects.requireNonNull(scanLabel);
    this.polymorphic = polymorphic;
    traversal.getSideEffects().registerIfAbsent(key, BulkSetSupplier.instance()::get,
        Operator.addAll);
  }

  @Override
  public Set<TraverserRequirement> getRequirements() {
    return Set.of(TraverserRequirement.OBJECT, TraverserRequirement.SIDE_EFFECTS);
  }

  @Override
  protected Traverser.Admin<Vertex> processNextStart() {
    try {
      if (!started) {
        collectExclusions();
        scan = new ClassScan(traversal, scanLabel, polymorphic).open();
        started = true;
      }
      while (scan != null && scan.hasNext()) {
        if (Thread.interrupted()) {
          throw new TraversalInterruptedException();
        }
        var candidate = scan.next();
        if (isOutside(candidate, traversal.getSideEffects().get(key))) {
          return traversal.getTraverserGenerator().generate(candidate, this, 1L);
        }
      }
      close();
    } catch (TraversalInterruptedException interrupted) {
      // Keep the pending batch or open scan so the next pull can continue.
      throw interrupted;
    } catch (RuntimeException | Error failure) {
      closeOnFailure(failure);
      throw failure;
    }
    throw FastNoSuchElementException.instance();
  }

  private void collectExclusions() {
    var effects = traversal.getSideEffects();
    if (batch == null) {
      if (effects.getReducer(key) != Operator.addAll) {
        throw new IllegalStateException(
            "The exclusion step requires the default aggregate reducer");
      }
      batch = new BulkSet<>();
    }
    while (starts.hasNext()) {
      var targets = starts.next().get().vertices(Direction.OUT, edgeLabel);
      try {
        targets.forEachRemaining(target -> {
          if (!batch.contains(target)) {
            batch.add(target);
          }
        });
      } finally {
        CloseableIterator.closeIterator(targets);
      }
    }
    if (!batch.isEmpty()) {
      effects.add(key, batch);
    }
    batch = null;
  }

  @SuppressWarnings("unchecked")
  private static boolean isOutside(Vertex candidate, Object value) {
    if (value instanceof BulkSet<?> bulkSet) {
      if (bulkSet.isEmpty()) {
        return true;
      }
      if (bulkSet.getAllContainedElementsClass() == candidate.getClass()) {
        // The native predicate copies the stream, which emits only positive counts.
        return ((BulkSet<Vertex>) bulkSet).get(candidate) <= 0;
      }
    }
    // Other values can contain Gremlin variables. Keep the native P conversion for those.
    return P.test(Contains.without, value).test(candidate);
  }

  private void closeOnFailure(Throwable failure) {
    try {
      close();
    } catch (RuntimeException | Error releaseFailure) {
      if (releaseFailure != failure) {
        failure.addSuppressed(releaseFailure);
      }
    }
  }

  @Override
  public void close() {
    started = true;
    batch = null;
    var owned = scan;
    scan = null;
    CloseableIterator.closeIterator(owned);
  }

  @Override
  public void reset() {
    if (traversal == EmptyTraversal.instance()) {
      // AbstractStep.clone calls reset on a shallow copy detached from its traversal.
      scan = null;
    } else {
      close();
    }
    super.reset();
    batch = null;
    started = false;
  }

  /** Opens the native label-folded query without creating a traverser for every candidate. */
  private static final class ClassScan extends YTDBGraphStep<Object, Vertex> {

    private ClassScan(Traversal.Admin<?, ?> traversal, String label, boolean polymorphic) {
      super(new GraphStep<>(traversal, Vertex.class, false));
      addHasContainer(new HasContainer(T.label.getAccessor(), P.eq(label)));
      setPolymorphic(polymorphic);
    }

    private Iterator<Vertex> open() {
      return iteratorSupplier.get();
    }
  }
}
