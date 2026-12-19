/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.tinkerpop.gremlin.process.traversal.util;

import org.apache.tinkerpop.gremlin.process.computer.traversal.step.map.VertexProgramStep;
import org.apache.tinkerpop.gremlin.process.traversal.Bytecode;
import org.apache.tinkerpop.gremlin.process.traversal.GValueManager;
import org.apache.tinkerpop.gremlin.process.traversal.Step;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.TraversalSideEffects;
import org.apache.tinkerpop.gremlin.process.traversal.TraversalSource;
import org.apache.tinkerpop.gremlin.process.traversal.TraversalStrategies;
import org.apache.tinkerpop.gremlin.process.traversal.TraversalStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.Traverser;
import org.apache.tinkerpop.gremlin.process.traversal.TraverserGenerator;
import org.apache.tinkerpop.gremlin.process.traversal.step.Grouping;
import org.apache.tinkerpop.gremlin.process.traversal.step.TraversalParent;
import org.apache.tinkerpop.gremlin.process.traversal.step.util.AbstractStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.util.EmptyStep;
import org.apache.tinkerpop.gremlin.process.traversal.traverser.TraverserRequirement;
import org.apache.tinkerpop.gremlin.process.traversal.traverser.util.DefaultTraverserGeneratorFactory;
import org.apache.tinkerpop.gremlin.process.traversal.traverser.util.EmptyTraverser;
import org.apache.tinkerpop.gremlin.structure.Graph;
import org.apache.tinkerpop.gremlin.structure.util.CloseableIterator;
import org.apache.tinkerpop.gremlin.structure.util.StringFactory;
import org.apache.tinkerpop.gremlin.structure.util.empty.EmptyGraph;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * @author Marko A. Rodriguez (http://markorodriguez.com)
 */
public class DefaultTraversal<S, E> implements Traversal.Admin<S, E> {

    // Keep the serialized traversal form independent of the lock publication modifier.
    private static final long serialVersionUID = -2206494714522133509L;

    private Traverser.Admin<E> lastTraverser = EmptyTraverser.instance();
    private Step<?, E> finalEndStep = EmptyStep.instance();
    private final StepPosition stepPosition = new StepPosition();
    protected transient Graph graph;
    protected transient TraversalSource g;
    protected List<Step> steps = new ArrayList<>();
    // steps will be repeatedly retrieved from this traversal so wrap them once in an immutable list that can be reused
    protected List<Step> unmodifiableSteps = Collections.unmodifiableList(steps);
    protected TraversalParent parent = EmptyStep.instance();
    protected TraversalSideEffects sideEffects = new DefaultTraversalSideEffects();
    protected TraversalStrategies strategies;
    protected transient TraverserGenerator generator;
    protected Set<TraverserRequirement> requirements;

    // Publish scalar dispatch before a reader can skip strategy preparation.
    protected volatile boolean locked = false;
    protected boolean closed = false;
    protected Bytecode bytecode;
    protected GValueManager gValueManager;

    // Bound on the exact root before exposure. Adoption clears this after publishing retirement.
    private transient volatile PartialPreparation partialPreparation;

    /** Internal provider hook for a successfully installed partial boundary. */
    public interface PartialFinalizer {
        void attach(DefaultTraversal<?, ?> root, Step<?, ?> boundary);

        void abort(Step<?, ?> boundary);

        void verifyCopy(DefaultTraversal<?, ?> copy, Step<?, ?> original, Step<?, ?> boundary);

        /** Create dispatch without enabling pulls. */
        PartialPullStep<?> pullStep(DefaultTraversal<?, ?> root);

        /** Enable pulls after dispatch is staged and the traversal is locked. */
        void completePreparation(DefaultTraversal<?, ?> root);
    }

    /** Internal pull dispatch for an installed root. Direct terminals still use the actual tail. */
    public abstract static class PartialPullStep<E> extends AbstractStep<E, E> {
        protected PartialPullStep(final Traversal.Admin<?, ?> traversal) {
            super(traversal);
        }

        public abstract E nextScalar();
    }

    private static final class PartialPreparation {
        private final boolean adoptable;
        private final TraversalStrategy<?> provider;
        private final Consumer<Traversal.Admin<?, ?>> orderedApply;
        private final Runnable checkResetSettings;
        private final Predicate<DefaultTraversal<?, ?>> needsOrderedPreparation;
        private volatile Thread owner;
        private boolean watchChildRefusal;
        private boolean retired;
        // The owner makes lifecycle changes. A refused child operation can latch failure.
        private boolean resetting;
        private TerminalPreparation terminal;
        private boolean preparing;
        private boolean installing;
        private volatile boolean installed;
        private PartialFinalizer finalizer;
        private volatile boolean finalized;
        private Step<?, ?> boundary;
        private volatile Throwable failure;

        PartialPreparation(final boolean adoptable) {
            this(adoptable, null, null, null, null);
        }

        private PartialPreparation(final boolean adoptable, final TraversalStrategy<?> provider,
                                   final Consumer<Traversal.Admin<?, ?>> orderedApply,
                                   final Runnable checkResetSettings,
                                   final Predicate<DefaultTraversal<?, ?>> needsOrderedPreparation) {
            this.adoptable = adoptable;
            this.provider = provider;
            this.orderedApply = orderedApply;
            this.checkResetSettings = checkResetSettings;
            this.needsOrderedPreparation = needsOrderedPreparation;
        }

        void enter() {
            enter(false);
        }

        synchronized void enter(final boolean watchChildRefusal) {
            checkNotRetired();
            if (owner != null) {
                throw new IllegalStateException("Partial traversal reset or preparation is already in progress");
            }
            this.watchChildRefusal = watchChildRefusal;
            owner = Thread.currentThread();
        }

        synchronized void reserveChild() {
            checkNotRetired();
            if (installed) {
                final var refusal = new IllegalStateException(
                        "Cannot adopt an installed partial traversal. Use a fresh traversal.");
                // A child lock can catch this refusal and return normally.
                if (watchChildRefusal && !finalized && failure == null) {
                    failure = refusal;
                }
                throw refusal;
            }
            if (owner != null) {
                final var refusal = new IllegalStateException(watchChildRefusal
                        ? "Cannot adopt this partial traversal during preparation or reset. Use a fresh traversal."
                        : "Cannot adopt a busy partial traversal");
                if (watchChildRefusal && failure == null) {
                    failure = refusal;
                }
                throw refusal;
            }
            checkHealthy();
            if (!adoptable) {
                throw new IllegalStateException("Cannot adopt a private partial traversal");
            }
            owner = Thread.currentThread();
        }

        synchronized boolean changesParent(final DefaultTraversal<?, ?> child, final TraversalParent target) {
            checkNotRetired();
            return child.parent != target;
        }

        synchronized void retire() {
            retired = true;
        }

        private void checkNotRetired() {
            if (retired) {
                throw new IllegalStateException("Partial traversal binding was retired by child adoption");
            }
        }

        synchronized void finish() {
            checkHealthy();
            leave();
        }

        synchronized void leave() {
            if (owner == Thread.currentThread()) {
                watchChildRefusal = false;
                resetting = false;
                preparing = false;
                owner = null;
            }
        }

        void checkHealthy() {
            if (failure != null) {
                throw new IllegalStateException("Partial traversal failed. Use a fresh traversal.", failure);
            }
        }
    }

    /**
     * Internal built-in child operation. Reserve the exact operands before making any changes.
     * Only the caller that holds this token can retire a reserved binding at publication.
     */
    public static final class ChildAdmission implements AutoCloseable {
        private final Thread owner = Thread.currentThread();
        private IdentityHashMap<DefaultTraversal<?, ?>, PartialPreparation> claims;
        private boolean closed;

        private ChildAdmission() {
        }

        public static ChildAdmission reserve(final Traversal.Admin<?, ?>... operands) {
            final ChildAdmission admission = new ChildAdmission();
            try {
                for (final Traversal.Admin<?, ?> operand : operands) {
                    admission.reserveOperand(operand);
                }
                return admission;
            } catch (final RuntimeException | Error failure) {
                admission.close();
                throw failure;
            }
        }

        public static ChildAdmission reserveAll(final Iterable<? extends Traversal.Admin<?, ?>> operands) {
            final ChildAdmission admission = new ChildAdmission();
            try {
                for (final Traversal.Admin<?, ?> operand : operands) {
                    admission.reserveOperand(operand);
                }
                return admission;
            } catch (final RuntimeException | Error failure) {
                admission.close();
                throw failure;
            }
        }

        private void reserveOperand(final Traversal.Admin<?, ?> operand) {
            if (operand instanceof DefaultTraversal<?, ?> child) {
                final PartialPreparation partial = child.partialPreparation;
                if (partial != null) {
                    reserveBinding(child, partial);
                }
            }
        }

        private void reserveBinding(final DefaultTraversal<?, ?> child, final PartialPreparation partial) {
            if (claims == null) {
                claims = new IdentityHashMap<>();
            }
            if (!claims.containsKey(child)) {
                claims.put(child, partial);
                try {
                    partial.reserveChild();
                } catch (final RuntimeException | Error failure) {
                    claims.remove(child);
                    throw failure;
                }
            }
        }

        /** Whether built-in callers need to forward this token instead of using ordinary virtual calls. */
        public boolean hasReservations() {
            checkOwner();
            return claims != null;
        }

        /** Commit immediately before storing this operand in a built-in receiver. */
        public void publish(final Traversal.Admin<?, ?> operand) {
            retireIfReserved(operand);
        }

        /** Commit and publish a parent without handing the token to virtual callbacks. */
        public void setParent(final Traversal.Admin<?, ?> operand, final TraversalParent parent) {
            final TraversalParent target = parent == null ? EmptyStep.instance() : parent;
            if (retireIfReserved(operand)) {
                ((DefaultTraversal<?, ?>) operand).parent = target;
            } else {
                operand.setParent(parent);
            }
        }

        /** Check a forwarded operand before any edit, without committing its retirement. */
        public void checkOperand(final Traversal.Admin<?, ?> operand) {
            claimedBinding(operand);
        }

        private PartialPreparation claimedBinding(final Traversal.Admin<?, ?> operand) {
            checkOwner();
            if (operand instanceof DefaultTraversal<?, ?> child) {
                final PartialPreparation partial = child.partialPreparation;
                final PartialPreparation claim = claims == null ? null : claims.get(child);
                if (partial != claim) {
                    throw new IllegalStateException("Child operation does not own this partial traversal binding");
                }
                return claim;
            }
            return null;
        }

        private boolean retireIfReserved(final Traversal.Admin<?, ?> operand) {
            final PartialPreparation claim = claimedBinding(operand);
            if (claim == null) {
                return false;
            }
            // Keep the retired binding visible until all integration callbacks have returned.
            claim.retire();
            return true;
        }

        private void checkOwner() {
            if (closed || owner != Thread.currentThread()) {
                throw new IllegalStateException("Child operation is not active on this thread");
            }
        }

        @Override
        public void close() {
            checkOwner();
            closed = true;
            if (claims != null) {
                claims.forEach((child, claim) -> {
                    if (claim.retired) {
                        child.partialPreparation = null;
                    }
                    claim.leave();
                });
            }
        }
    }

    /** Internal handoff from a standard terminal to the concrete preparation on this root. */
    public static final class TerminalPreparation {
        private PartialPreparation partial;
        private boolean armed;

        private TerminalPreparation(final PartialPreparation partial) {
            this.partial = partial;
        }

        public void arm() {
            this.armed = true;
        }

        public void release() {
            // Concrete preparation may have consumed this token and released the claim.
            if (this.partial != null) {
                final PartialPreparation claim = this.partial;
                this.partial = null;
                claim.terminal = null;
                claim.leave();
            }
        }
    }

    /** Internal provider access to partial preparation on the supplied root. */
    public static final class PartialAccess {
        private PartialAccess() {
        }

        /** Refuse before the terminal takes cleanup ownership, even if a winner has set locked. */
        public static TerminalPreparation beginTerminalPreparation(final Traversal<?, ?> traversal) {
            if (!(traversal instanceof DefaultTraversal<?, ?> root)) {
                return null;
            }
            final PartialPreparation partial = root.partialPreparation;
            return partial == null ? null : claimTerminalPreparation(root, partial);
        }

        /** Call only on the eligible root before exposing it to callers. */
        public static void enablePartialPreparation(final DefaultTraversal<?, ?> root) {
            bind(root, new PartialPreparation(false));
        }

        /** Bind a private provider callback without changing or scanning the strategy order. */
        public static void enablePartialPreparation(final DefaultTraversal<?, ?> root,
                                                    final TraversalStrategy<?> provider,
                                                    final Consumer<Traversal.Admin<?, ?>> orderedApply) {
            bind(root, new PartialPreparation(false, provider, orderedApply, null, null));
        }

        /** Bind generated provenance with a live reset check, without running that check. */
        public static void bindGeneratedRoot(final DefaultTraversal<?, ?> root,
                                             final TraversalStrategy<?> provider,
                                             final Consumer<Traversal.Admin<?, ?>> orderedApply,
                                             final Runnable checkResetSettings) {
            bindGeneratedRoot(root, provider, orderedApply, checkResetSettings, null);
        }

        /**
         * Same binding, plus a predicate that keeps a root that cannot host a prefix on the
         * ordinary strategy loop. A null predicate always uses partial preparation.
         */
        public static void bindGeneratedRoot(final DefaultTraversal<?, ?> root,
                                             final TraversalStrategy<?> provider,
                                             final Consumer<Traversal.Admin<?, ?>> orderedApply,
                                             final Runnable checkResetSettings,
                                             final Predicate<DefaultTraversal<?, ?>> needsOrderedPreparation) {
            bind(root, new PartialPreparation(true, provider, orderedApply, checkResetSettings,
                    needsOrderedPreparation));
        }

        // Adoption fixture seam without a provider or live reset settings.
        static void enableAdoptablePreparation(final DefaultTraversal<?, ?> root) {
            bind(root, new PartialPreparation(true));
        }

        private static void bind(final DefaultTraversal<?, ?> root, final PartialPreparation partial) {
            if (!root.isRoot() || root.locked || root.partialPreparation != null) {
                throw new IllegalStateException("Partial preparation requires a fresh, unlocked root traversal");
            }
            root.partialPreparation = partial;
        }

        public static <T> T installPartial(final DefaultTraversal<?, ?> root, final Supplier<T> install,
                                           final T installedResult) {
            return installPartial(root, install, installedResult, null);
        }

        /** Records finalization only for a successful splice whose boundary is the first step. */
        public static <T> T installPartial(final DefaultTraversal<?, ?> root, final Supplier<T> install,
                                           final T installedResult, final PartialFinalizer finalizer) {
            return root.installOnRoot(install, installedResult, finalizer);
        }
    }

    private static TerminalPreparation claimTerminalPreparation(final DefaultTraversal<?, ?> root,
                                                                final PartialPreparation partial) {
        partial.enter();
        if (root.locked) {
            partial.leave();
            return null;
        }
        try {
            return partial.terminal = new TerminalPreparation(partial);
        } catch (final Error failure) {
            partial.leave();
            throw failure;
        }
    }

    private <T> T installOnRoot(final Supplier<T> install, final T installedResult,
                                final PartialFinalizer finalizer) {
        final PartialPreparation partial = this.partialPreparation;
        if (partial == null) {
            throw new IllegalStateException("Partial preparation was not enabled on this traversal");
        }
        // Same-thread ownership alone does not authorize installation.
        final boolean nested = partial.owner == Thread.currentThread();
        if (!nested) {
            partial.enter();
        }
        try {
            partial.checkHealthy();
            if ((nested && !partial.preparing) || partial.resetting || partial.installing || partial.installed) {
                throw new IllegalStateException("Partial traversal installation is already in progress or not allowed");
            }
            partial.installing = true;
            try {
                final T result = install.get();
                // Record a completed splice before preparation surfaces any caught admission refusal.
                partial.installed = result == installedResult;
                if (partial.installed && finalizer != null) {
                    partial.boundary = this.getStartStep();
                    partial.finalizer = finalizer;
                }
                return result;
            } catch (final RuntimeException | Error failure) {
                // A strategy can catch this error. Do not let it lock or execute this root.
                partial.failure = failure;
                throw failure;
            } finally {
                partial.installing = false;
            }
        } finally {
            if (!nested) {
                partial.leave();
            }
        }
    }

    private DefaultTraversal(final Graph graph, final TraversalStrategies traversalStrategies, final Bytecode bytecode) {
        this.graph = graph;
        this.strategies = traversalStrategies;
        this.bytecode = bytecode;
        this.gValueManager = new GValueManager();
        this.g = null;
    }

    public DefaultTraversal(final Graph graph) {
        this(graph, TraversalStrategies.GlobalCache.getStrategies(graph.getClass()), new Bytecode());
    }

    public DefaultTraversal(final TraversalSource traversalSource) {
        this(traversalSource.getGraph(), traversalSource.getStrategies(), traversalSource.getBytecode());
        this.g = traversalSource;
    }

    public DefaultTraversal(final TraversalSource traversalSource, final DefaultTraversal.Admin<S,E> traversal) {
        this(traversalSource.getGraph(), traversalSource.getStrategies(), traversal.getBytecode());
        this.g = traversalSource;
        steps.addAll(traversal.getSteps());
        for (Step step : traversal.getSteps()) {
            step.setTraversal(this);
        }
    }

    public DefaultTraversal() {
        this(EmptyGraph.instance(), TraversalStrategies.GlobalCache.getStrategies(EmptyGraph.class), new Bytecode());
    }

    public DefaultTraversal(final Bytecode bytecode) {
        this(EmptyGraph.instance(), TraversalStrategies.GlobalCache.getStrategies(EmptyGraph.class), bytecode);
    }

    public Bytecode getBytecode() {
        return this.bytecode;
    }

    @Override
    public GValueManager getGValueManager() {
        return this.gValueManager;
    }

    @Override
    public void setGValueManager(final GValueManager gValueManager) {
        this.gValueManager = gValueManager;
    }

    @Override
    public Traversal.Admin<S, E> asAdmin() {
        return this;
    }

    @Override
    public TraverserGenerator getTraverserGenerator() {
        if (null == this.generator)
            this.generator = isRoot() ?
                    DefaultTraverserGeneratorFactory.instance().getTraverserGenerator(this.getTraverserRequirements()) :
                    TraversalHelper.getRootTraversal(this).getTraverserGenerator();
        return this.generator;
    }

    @Override
    public void applyStrategies() throws IllegalStateException {
        final PartialPreparation partial = this.partialPreparation;
        // An installed boundary and an armed terminal still need the preparation state machine.
        // A root that cannot host a prefix uses the ordinary strategy loop.
        if (partial == null || (partial.needsOrderedPreparation != null && partial.terminal == null
                && !partial.installed && !partial.needsOrderedPreparation.test(this))) {
            this.applyStrategiesInternal(null);
        } else {
            if (partial.owner == Thread.currentThread()
                    && partial.terminal != null && partial.terminal.armed) {
                partial.terminal.partial = null;
                partial.terminal = null;
                synchronized (partial) {
                    partial.watchChildRefusal = true;
                }
            } else {
                partial.enter(true);
            }
            partial.preparing = true;
            try {
                partial.checkHealthy();
                if (this.locked) throw Traversal.Exceptions.traversalIsLocked();
                try {
                    this.applyStrategiesInternal(partial);
                    if (partial.finalizer != null) {
                        partial.checkHealthy();
                        partial.finalizer.completePreparation(this);
                        partial.finalized = true;
                    }
                    partial.finish();
                } catch (final RuntimeException | Error failure) {
                    if (partial.finalizer == null) {
                        if (partial.failure != null) {
                            this.locked = false;
                        }
                        throw failure;
                    }
                    // A lock failure can occur after locking the root but before locking its children.
                    // Keep this root on the failed preparation path, never the execution path.
                    this.locked = false;
                    // Remember the original failure. Only the first report needs the exhaustion
                    // conversion so that a batch terminal does not mistake it for completion.
                    partial.failure = failure;
                    final var reported = failure instanceof NoSuchElementException
                            ? new IllegalStateException("Partial traversal preparation failed. Use a fresh traversal.", failure)
                            : failure;
                    try {
                        partial.finalizer.abort(partial.boundary);
                    } catch (final RuntimeException | Error disposal) {
                        if (disposal != failure) {
                            reported.addSuppressed(disposal);
                        }
                    }
                    if (reported != failure) {
                        throw (IllegalStateException) reported;
                    }
                    throw failure;
                }
            } finally {
                partial.leave();
            }
        }
    }

    private void applyStrategiesInternal(final PartialPreparation partial) {
        if (this.locked) throw Traversal.Exceptions.traversalIsLocked();

        // apply strategies in order on a root traversal only or a traversal that is logically considered a root
        // for GraphComputer as a child of VertexProgramStep.
        if (isRoot() || this.getParent() instanceof VertexProgramStep) {
            if (partial == null) {
                final Iterator<TraversalStrategy<?>> strategyIterator = this.strategies.iterator();
                while (strategyIterator.hasNext()) {
                    final TraversalStrategy<?> strategy = strategyIterator.next();
                    TraversalHelper.applyTraversalRecursively(strategy::apply, this);
                }
            } else {
                for (final TraversalStrategy<?> strategy : this.strategies) {
                    // Recursive and direct calls use ordinary apply, even on the owner thread.
                    if (strategy == partial.provider && partial == this.partialPreparation
                            && partial.owner == Thread.currentThread() && isRoot()) {
                        partial.orderedApply.accept(this);
                    } else {
                        strategy.apply(this);
                    }
                    // Surface even an installation error caught by the root strategy before visiting the suffix.
                    partial.checkHealthy();
                    TraversalHelper.applyTraversalRecursively(strategy::apply, this, true);
                    partial.checkHealthy();
                }
                if (partial.finalizer != null) {
                    partial.finalizer.attach(this, partial.boundary);
                }
            }
        }

        // Grouping steps potentially have barriers. those barriers need to get reset after strategies are applied
        // or else they can old incorrect references if those barriers are rewritten by strategies.
        steps.stream().filter(s -> s instanceof Grouping).forEach(
                step -> ((Grouping<?, ?, ?>) step).resetBarrierFromValueTraversal());

        if (partial != null) {
            partial.checkHealthy();
            if (partial.finalizer != null) {
                // Scalar reads never cache the actual mixed tail. Batch terminals still use getEndStep().
                this.finalEndStep = (PartialPullStep<E>) partial.finalizer.pullStep(this);
            }
        }

        // Let a thrown lock failure escape. Consult the refusal latch only on normal return.
        this.lock();
        if (partial != null && partial.finalizer != null
                && partial.failure instanceof IllegalStateException refusal) {
            throw refusal;
        }
    }

    private void resetTraverserRequirements() {
        this.requirements = null;
        this.getTraverserRequirements();
    }

    @Override
    public Set<TraverserRequirement> getTraverserRequirements() {
        if (null == this.requirements) {
            this.requirements = EnumSet.noneOf(TraverserRequirement.class);
            for (final Step<?, ?> step : this.getSteps()) {
                this.requirements.addAll(step.getRequirements());
            }
            if (!this.requirements.contains(TraverserRequirement.LABELED_PATH) && TraversalHelper.hasLabels(this))
                this.requirements.add(TraverserRequirement.LABELED_PATH);
            if (!this.getSideEffects().keys().isEmpty())
                this.requirements.add(TraverserRequirement.SIDE_EFFECTS);
            if (null != this.getSideEffects().getSackInitialValue())
                this.requirements.add(TraverserRequirement.SACK);
            if (this.requirements.contains(TraverserRequirement.ONE_BULK))
                this.requirements.remove(TraverserRequirement.BULK);
            this.requirements = Collections.unmodifiableSet(this.requirements);
        }
        return this.requirements;
    }

    @Override
    public List<Step> getSteps() {
        return this.unmodifiableSteps;
    }

    @Override
    public Traverser.Admin<E> nextTraverser() {
        try {
            if (!this.locked) this.applyStrategies();
            if (this.lastTraverser.bulk() > 0L) {
                final Traverser.Admin<E> temp = this.lastTraverser;
                this.lastTraverser = EmptyTraverser.instance();
                return temp;
            } else {
                return this.finalEndStep.next();
            }
        } catch (final FastNoSuchElementException e) {
            throw this.isRoot() ? new NoSuchElementException() : e;
        }
    }

    private void checkClosedPreparation() {
        // A batch terminal can close the mixed traversal after preparation fails.
        final PartialPreparation partial = this.partialPreparation;
        if (partial != null && partial.finalizer != null) {
            partial.checkHealthy();
        }
    }

    @Override
    public boolean hasNext() {
        if (this.isClosed()) {
            this.checkClosedPreparation();
            return false;
        }

        if (!this.locked) this.applyStrategies();
        final boolean more = this.lastTraverser.bulk() > 0L || this.finalEndStep.hasNext();
        if (!more) CloseableIterator.closeIterator(this);
        return more;
    }

    @Override
    public E next() {
        if (this.isClosed()) {
            this.checkClosedPreparation();
            throw this.parent instanceof EmptyStep ? new NoSuchElementException() : FastNoSuchElementException.instance();
        }

        try {
            if (!this.locked) this.applyStrategies();
            if (this.lastTraverser.bulk() == 0L) {
                if (this.finalEndStep instanceof PartialPullStep<?> pull) {
                    return (E) pull.nextScalar();
                }
                this.lastTraverser = this.finalEndStep.next();
            }
            this.lastTraverser.setBulk(this.lastTraverser.bulk() - 1L);
            return this.lastTraverser.get();
        } catch (final FastNoSuchElementException e) {
            // No more elements will be produced by this traversal. Close this traversal
            // and release the resources.
            CloseableIterator.closeIterator(this);

            throw this.isRoot() ? new NoSuchElementException() : e;
        }
    }

    @Override
    public void reset() {
        final PartialPreparation partial = this.partialPreparation;
        if (partial == null) {
            this.resetSteps();
        } else {
            partial.enter(true);
            try {
                partial.checkHealthy();
                if (partial.installed) {
                    throw new IllegalStateException(
                            "A partially translated traversal cannot be reset. Rerun it on a fresh traversal from the source.");
                }
                partial.resetting = true;
                if (partial.checkResetSettings != null) {
                    partial.checkResetSettings.run();
                    partial.checkHealthy();
                }
                this.resetSteps();
                partial.finish();
            } finally {
                partial.leave();
            }
        }
    }

    private void resetSteps() {
        this.steps.forEach(Step::reset);
        this.finalEndStep.reset();
        this.lastTraverser = EmptyTraverser.instance();
        this.closed = false;
    }

    @Override
    public void addStart(final Traverser.Admin<S> start) {
        if (!this.locked) this.applyStrategies();
        if (!this.steps.isEmpty()) {
            this.steps.get(0).addStart(start);

            // match() expects that a traversal that has been iterated can continue to iterate if new starts are
            // added therefore the closed state must be reset.
            this.closed = false;
        }
    }

    @Override
    public void addStarts(final Iterator<Traverser.Admin<S>> starts) {
        if (!this.locked) this.applyStrategies();

        if (!this.steps.isEmpty()) {
            this.steps.get(0).addStarts(starts);

            // match() expects that a traversal that has been iterated can continue to iterate if new starts are
            // added therefore the closed state must be reset.
            this.closed = false;
        }
    }

    @Override
    public String toString() {
        return StringFactory.traversalString(this);
    }

    @Override
    public Step<S, ?> getStartStep() {
        return this.steps.isEmpty() ? EmptyStep.instance() : this.steps.get(0);
    }

    @Override
    public Step<?, E> getEndStep() {
        return this.steps.isEmpty() ? EmptyStep.instance() : this.steps.get(this.steps.size() - 1);
    }

    @Override
    public DefaultTraversal<S, E> clone() {
        final PartialPreparation partial = this.partialPreparation;
        if (partial != null && this.locked && partial.finalizer != null
                && !partial.finalized && partial.owner != null) {
            // The root is locked before its children. A copy cannot publish that unfinished tail.
            throw new IllegalStateException("Cannot copy a partial traversal during finalization");
        }
        try {
            final DefaultTraversal<S, E> clone = (DefaultTraversal<S, E>) super.clone();
            clone.partialPreparation = null;
            if (this.partialPreparation != null
                    && (this.partialPreparation.installed || this.partialPreparation.failure != null)) {
                // Copy only the outcome, never the in-flight reservation.
                clone.partialPreparation = new PartialPreparation(false);
                clone.partialPreparation.installed = this.partialPreparation.installed;
                clone.partialPreparation.failure = this.partialPreparation.failure;
            }
            clone.lastTraverser = EmptyTraverser.instance();
            clone.finalEndStep = EmptyStep.instance();
            clone.steps = new ArrayList<>();
            clone.unmodifiableSteps = Collections.unmodifiableList(clone.steps);
            clone.sideEffects = this.sideEffects.clone();
            clone.strategies = this.strategies;
            clone.bytecode = this.bytecode.clone();
            clone.gValueManager = this.gValueManager.clone();
            for (final Step<?, ?> step : this.steps) {
                final Step<?, ?> clonedStep = step.clone();
                clonedStep.setTraversal(clone);
                final Step previousStep = clone.steps.isEmpty() ? EmptyStep.instance() : clone.steps.get(clone.steps.size() - 1);
                clonedStep.setPreviousStep(previousStep);
                previousStep.setNextStep(clonedStep);
                clone.steps.add(clonedStep);
            }
            if (clone.partialPreparation != null && this.partialPreparation.failure == null
                    && this.partialPreparation.finalizer != null) {
                final Step<?, ?> boundary = this.partialPreparation.boundary;
                if (this.getStartStep() != boundary) {
                    throw new IllegalStateException("Cannot copy a displaced partial boundary");
                }
                final Step<?, ?> copiedBoundary = clone.getStartStep();
                this.partialPreparation.finalizer.verifyCopy(clone, boundary, copiedBoundary);
                clone.partialPreparation.boundary = copiedBoundary;
                clone.partialPreparation.finalizer = this.partialPreparation.finalizer;
                if (clone.locked) {
                    clone.finalEndStep = (PartialPullStep<E>) clone.partialPreparation.finalizer.pullStep(clone);
                    clone.partialPreparation.finalizer.completePreparation(clone);
                    clone.partialPreparation.finalized = true;
                }
            }
            if (clone.partialPreparation == null || !clone.partialPreparation.finalized) {
                clone.finalEndStep = clone.getEndStep();
            }
            clone.closed = false;
            return clone;
        } catch (final CloneNotSupportedException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    @Override
    public boolean isLocked() {
        return this.locked;
    }

    /**
     * Allow the locked property of the traversal to be directly set by those who know what they are doing. Are you
     * sure you know what you're doing?
     */
    public void setLocked(final boolean locked) {
        this.locked = locked;
    }

    @Override
    public void lock() {
        TraversalHelper.reIdSteps(stepPosition, this);

        // normalize strategies, side-effects, and Graph through children. obviously ignore the root traversal, since
        // there is no parent to draw data from and ignore stuff wrapped for GraphComputer execution and the root
        // from which to draw child data from is logically the current traversal.
        if (!isRoot() && !(parent instanceof VertexProgramStep)) {
            final TraversalParent parent = getParent();
            final Traversal.Admin parentTraversal = parent.asStep().getTraversal().asAdmin();
            this.setStrategies(parentTraversal.getStrategies());
            this.setSideEffects(parentTraversal.getSideEffects());

            // not sure why java is complaining about generics here that i have to do this??
            if (parentTraversal.getGraph().isPresent())
                this.setGraph((Graph) parentTraversal.getGraph().get());
        }

        // Preserve staged or ready scalar dispatch for the mixed tail, including on relock.
        if (!(this.finalEndStep instanceof PartialPullStep<?>)) {
            this.finalEndStep = this.getEndStep();
        }

        if (this.isRoot()) {
            resetTraverserRequirements();
        }

        // lock the parent before the children
        this.locked = true;

        // now lock all the children. since it's being called recursively here, we don't need each child to then
        // also call this recursively TINKERPOP-3100
        if (isRoot() || parent instanceof VertexProgramStep)
            TraversalHelper.applyTraversalRecursively(Admin::lock, this, true);
    }

    /**
     * Determines if the traversal has been fully iterated and resources released.
     */
    public boolean isClosed() {
        return closed;
    }

    @Override
    public void notifyClose() {
        this.closed = true;
    }

    @Override
    public void setSideEffects(final TraversalSideEffects sideEffects) {
        this.sideEffects = sideEffects;
    }

    @Override
    public TraversalSideEffects getSideEffects() {
        return this.sideEffects;
    }

    @Override
    public void setStrategies(final TraversalStrategies strategies) {
        this.strategies = strategies;
    }

    @Override
    public TraversalStrategies getStrategies() {
        return this.strategies;
    }

    @Override
    public <S2, E2> Traversal.Admin<S2, E2> addStep(final int index, final Step<?, ?> step) throws IllegalStateException {
        if (this.locked) throw Exceptions.traversalIsLocked();
        step.setId(this.stepPosition.nextXId());
        this.steps.add(index, step);
        final Step previousStep = this.steps.size() > 0 && index != 0 ? steps.get(index - 1) : null;
        final Step nextStep = this.steps.size() > index + 1 ? steps.get(index + 1) : null;
        step.setPreviousStep(null != previousStep ? previousStep : EmptyStep.instance());
        step.setNextStep(null != nextStep ? nextStep : EmptyStep.instance());
        if (null != previousStep) previousStep.setNextStep(step);
        if (null != nextStep) nextStep.setPreviousStep(step);
        step.setTraversal(this);
        return (Traversal.Admin<S2, E2>) this;
    }

    @Override
    public <S2, E2> Traversal.Admin<S2, E2> removeStep(final int index) throws IllegalStateException {
        if (this.locked) throw Exceptions.traversalIsLocked();
        final Step previousStep = this.steps.size() > 0 && index != 0 ? steps.get(index - 1) : null;
        final Step nextStep = this.steps.size() > index + 1 ? steps.get(index + 1) : null;
        this.steps.remove(index);
        if (null != previousStep) previousStep.setNextStep(null == nextStep ? EmptyStep.instance() : nextStep);
        if (null != nextStep) nextStep.setPreviousStep(null == previousStep ? EmptyStep.instance() : previousStep);
        return (Traversal.Admin<S2, E2>) this;
    }

    @Override
    public void setParent(final TraversalParent step) {
        final TraversalParent target = step == null ? EmptyStep.instance() : step;
        final PartialPreparation partial = this.partialPreparation;
        if (partial == null) {
            this.parent = target;
        } else if (partial.changesParent(this, target)) {
            try (final ChildAdmission admission = new ChildAdmission()) {
                // Carry the observed binding even if another adopter retires it before reservation.
                admission.reserveBinding(this, partial);
                admission.setParent(this, target);
            }
        }
    }

    @Override
    public TraversalParent getParent() {
        return this.parent;
    }

    @Override
    public Optional<Graph> getGraph() {
        final Optional<Graph> optionalGraph =  Optional.ofNullable(this.graph);
        if (!optionalGraph.isPresent() || optionalGraph.get() == EmptyGraph.instance()) {
            final TraversalParent parent = getParent();
            if (parent != EmptyStep.instance())
                return parent.asStep().getTraversal().getGraph();
        }
        return optionalGraph;
    }

    @Override
    public Optional<TraversalSource> getTraversalSource() {
        return Optional.ofNullable(this.g);
    }

    @Override
    public void setGraph(final Graph graph) {
        this.graph = graph;
    }

    @Override
    public boolean equals(final Object other) {
        return other != null && other.getClass().equals(this.getClass()) && this.equals(((Traversal.Admin) other));
    }

    @Override
    public int hashCode() {
        int index = 0;
        int result = this.getClass().hashCode();
        for (final Step step : this.asAdmin().getSteps()) {
            result ^= Integer.rotateLeft(step.hashCode(), index++);
        }
        return result;
    }
}