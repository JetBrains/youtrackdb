package com.jetbrains.youtrackdb.internal.core.gremlin.translator.step;

import com.jetbrains.youtrackdb.internal.core.command.CommandContext;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded.PartialQueryRegistration;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded.PartialQueryStartup;
import com.jetbrains.youtrackdb.internal.core.db.record.record.Entity;
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBEdgeImpl;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraphInternal;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBVertexImpl;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass;
import com.jetbrains.youtrackdb.internal.core.query.Result;
import com.jetbrains.youtrackdb.internal.core.query.StreamQueryHandle;
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl;
import com.jetbrains.youtrackdb.internal.core.sql.executor.ResultInternal;
import com.jetbrains.youtrackdb.internal.core.sql.executor.SelectExecutionPlan;
import com.jetbrains.youtrackdb.internal.core.sql.executor.resultset.ExecutionStream;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import org.apache.tinkerpop.gremlin.process.traversal.Step;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.Traverser;
import org.apache.tinkerpop.gremlin.process.traversal.step.util.AbstractStep;
import org.apache.tinkerpop.gremlin.process.traversal.traverser.TraverserRequirement;
import org.apache.tinkerpop.gremlin.process.traversal.util.FastNoSuchElementException;
import org.apache.tinkerpop.gremlin.structure.Direction;
import org.apache.tinkerpop.gremlin.structure.Edge;
import org.apache.tinkerpop.gremlin.structure.Element;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.structure.util.StringFactory;

/**
 * Shared base for the boundary steps that bridge a compiled YTDB MATCH plan to TinkerPop's
 * traverser-driven iteration. When the Gremlin-to-MATCH strategy recognises a traversal end-to-end
 * it replaces the entire step list with a single boundary step; translation is all-or-nothing, so a
 * boundary step is always the traversal's only step.
 *
 * <p>This base owns the parts that are the same whether the boundary reads one plan or several: the
 * single-{@link ExecutionStream} open / drain / close primitives, the per-arming row projection (the
 * graph is injected per arming, never captured at construction, so a re-armed or cloned step always
 * projects against the graph resolved for the current pass), the {@link ResultShaping} read, and
 * {@link AutoCloseable}. The single-vs-N-plan orchestration — which plan(s) supply the stream, how
 * the plan is rewound, and how the plan(s) are closed — is delegated to the concrete subclasses
 * through the {@link #planContext()} / {@link #rewindPlan(CommandContext)} / {@link
 * #startPlanStream()} / {@link #closePlan()} hooks. {@code YTDBMatchPlanStep} is the single-plan
 * concrete form; a multi-plan form reuses the same lifecycle without re-implementing it.
 *
 * <p>The step extends {@link AbstractStep} directly, mirroring the fork's own element-emitting start
 * steps ({@code AddVertexStartStep}, {@code AddEdgeStartStep}). It is deliberately <em>not</em> a
 * {@code GraphStep}: it carries none of that class's id / has-container / {@code Configuring}
 * surface, and staying off the {@code GraphStep} hierarchy keeps {@code YTDBGraphStepStrategy}'s
 * rebuild loop from ever folding the boundary into a {@code YTDBGraphStep}.
 *
 * <h2>Lifecycle</h2>
 * <ul>
 *   <li><b>Construction:</b> the strategy builds the plan and constructs the step. No execution
 *       work runs yet.
 *   <li><b>Iteration:</b> the first {@link #processNextStart()} opens the plan's {@link
 *       ExecutionStream} via {@link #openArming()}. It rebinds the plan's context to the session
 *       active on the current (iteration) thread first — the plan may have been compiled on a
 *       different thread, and YTDB record reads require the session active on the reading thread.
 *       Each subsequent call pulls one {@link Result} row, projects it per {@link
 *       BoundaryOutputType}, and generates a traverser. Wrapping goes through {@link YTDBVertexImpl}
 *       so downstream native steps see TinkerPop element types.
 *   <li><b>Exhaustion:</b> when the stream runs dry the arming's <em>stream</em> is closed but the
 *       plan is kept open, so a {@link #reset()} + reopen can rewind and re-run it — a closed {@link
 *       SelectExecutionPlan} cannot be restarted at all (its steps' close guard is sticky), which is
 *       why re-arming from a closed plan has to copy it instead of rewinding it (see {@link
 *       #replaceClosedPlanWithCopy()}). The plan itself is closed by the {@link #close()} TinkerPop
 *       fires on exhaustion (via {@code DefaultTraversal.hasNext()} closing the traversal through
 *       {@code CloseableIterator.closeIterator} once the boundary signals no more rows).
 *   <li><b>Iteration failure:</b> when iterating it throws, the stream <em>and</em> the plan are
 *       released immediately before the exception propagates. TinkerPop auto-closes the traversal
 *       only on normal exhaustion, never on a thrown exception, so deferring the plan close would
 *       leak the cursor. The iteration failure stays the primary exception; a release failure is
 *       attached with {@code addSuppressed}.
 *   <li><b>Close:</b> {@link #close()} (which TinkerPop invokes on exhaustion and on early
 *       termination — e.g. a downstream limit cuts iteration short — via {@code Traversal.close()}
 *       closing every {@link AutoCloseable} step) closes the stream first, then the plan. It is
 *       idempotent.
 *   <li><b>Reset:</b> {@link #reset()} re-arms the step for a fresh pass on the same instance. It
 *       does not close the open stream directly (see the field notes); the next open closes a
 *       lingering cursor and rewinds the plan.
 *   <li><b>Reset after close:</b> a closed step re-arms too, by <em>replacing</em> the plan instead
 *       of rewinding it — see {@link #replaceClosedPlanWithCopy()}. Most re-iterations take this
 *       path: {@code toList()} closes the traversal in a {@code finally}, so every {@code
 *       traversal.toList(); admin.reset(); traversal.toList()} sequence arrives closed. A close
 *       that reached CLOSED_UNSTARTED is the exception: it released nothing, so the re-arm starts
 *       the original plan rather than a copy of it. An installed partial root cannot reset.
 *       A failed start already closed the plan, so it re-arms through the copy path.
 * </ul>
 *
 * <h2>The whole state machine</h2>
 * The prose above and the per-constant Javadoc each describe a slice. This table is the machine in
 * one place; when the two disagree, the enum constants are authoritative.
 *
 * <table border="1">
 *   <caption>State transitions and their effect on the plan</caption>
 *   <tr><th>From</th><th>Trigger</th><th>To</th><th>Effect on the plan</th></tr>
 *   <tr><td>NEW</td><td>open</td><td>OPEN</td><td>started, not rewound (it is pristine)</td></tr>
 *   <tr><td>NEW</td><td>close before first use, installed private partial</td><td>CLOSED</td><td>
 *       pristine plan released</td></tr>
 *   <tr><td>NEW</td><td>other close before open</td><td>CLOSED_UNSTARTED</td><td>nothing released</td></tr>
 *   <tr><td>NEW</td><td>start threw</td><td>CLOSED</td><td>released by the failure handler</td></tr>
 *   <tr><td>OPEN</td><td>stream drained</td><td>DRAINED</td><td>cursor closed, plan left open</td></tr>
 *   <tr><td>OPEN / DRAINED</td><td>{@code reset()}</td><td>REARMED</td><td>untouched; the next open rewinds</td></tr>
 *   <tr><td>OPEN / DRAINED</td><td>{@code close()}</td><td>CLOSED</td><td>stream and plan released</td></tr>
 *   <tr><td>REARMED</td><td>open</td><td>OPEN</td><td>rewound in place, fresh registration</td></tr>
 *   <tr><td>REARMED</td><td>registry close</td><td>REARMED_AFTER_CLOSE</td><td>old execution released, reset preserved</td></tr>
 *   <tr><td>REARMED</td><td>explicit close</td><td>CLOSED</td><td>old execution released, reset cancelled</td></tr>
 *   <tr><td>CLOSED</td><td>{@code reset()}</td><td>REARMED_AFTER_CLOSE</td><td>still closed; the copy is deferred</td></tr>
 *   <tr><td>CLOSED_UNSTARTED</td><td>{@code reset()}</td><td>NEW</td><td>untouched, still pristine</td></tr>
 *   <tr><td>REARMED_AFTER_CLOSE</td><td>open</td><td>OPEN</td><td>replaced by a fresh copy, then started</td></tr>
 * </table>
 *
 * <p>CLOSED, CLOSED_UNSTARTED and DRAINED all end {@link #processNextStart()} immediately. The two
 * CLOSED states make {@link #close()} a no-op; DRAINED does not, because it still holds an open plan.
 *
 * <h2>Which plan object an observer sees</h2>
 * The two re-arm paths install different plan objects — a rewind keeps the same plan, a re-arm
 * after close swaps in a copy — so the plan a subclass accessor exposes ({@code
 * YTDBMatchPlanStep.getPlan()}, {@code MultiPlanMatchStep.getPlans()}) is not stable across a step's
 * whole life. The contract those accessors carry, and the reason the swap is deferred to the next
 * open rather than done inside {@link #reset()}, is: <b>an observer reading the plan at any point
 * from the start of a pass to the {@link #close()} that ends it sees the plan object that produced
 * that pass's rows.</b> {@code YTDBQueryMetricsStep} reads the plan from inside the listener
 * callback it fires on close, so this is what makes the reported execution plan belong to the run
 * being reported. Between a {@link #reset()} and the next open the accessor still returns the
 * previous pass's plan, which is the same window in which the step has produced no new rows to
 * attribute.
 *
 * @param <S> upstream traverser type (always {@code Object} for a start step)
 * @param <E> emitted payload type ({@link Vertex} for {@link BoundaryOutputType#ELEMENT}; Map /
 *            scalar / value for the other output types — the Element bound is historical for the
 *            ELEMENT path and is unchecked-cast for non-element payloads)
 */
public abstract class AbstractMatchPlanStep<S, E extends Element> extends AbstractStep<S, E>
    implements AutoCloseable {

  /**
   * RETURN aliases for {@code group} / {@code groupCount} key and value columns — must match
   * {@code GremlinAggregateAssembler.GROUP_KEY_ALIAS} / {@code GROUP_VALUE_ALIAS}.
   */
  private static final String GROUP_KEY_ALIAS = "key";

  private static final String GROUP_VALUE_ALIAS = "value";

  /** Sentinel from {@link #projectOrSkip} when the row must not emit a traverser. */
  private static final Object SKIP = new Object();

  private final Class<E> returnClass;
  private final String boundaryAlias;
  private final BoundaryOutputType outputType;
  /** Positional-parameter values for this walk ({@code ?} slots), or empty when none. */
  private final Map<Object, Object> inputParameters;

  /**
   * Boundary shaping — the row-projection settings that dictate how each MATCH row projects onto a
   * traverser (row dropping via {@code dropNullRows} / {@code dropOnAbsent}, presence-checked
   * property keys, valueMap list wrapping, group-map accumulation, singleton-map unwrapping,
   * elementMap token keys, and record-identifier emit keys) plus the ordered list-shaping ops
   * applied to the projected payload stream afterward ({@link ResultShaping#listShapingOps()},
   * empty for every traversal that has no list-shaping terminator).
   */
  private final ResultShaping shaping;

  /** {@link ResultShaping#presencePropertyKeys()} as a set, for O(1) membership checks in {@link
   *  #projectMap}. */
  private final Set<String> presenceKeySet;

  /**
   * RETURN column names that hold entities only for {@link AliasPropertyPresence} checks — stripped
   * from emitted maps the way {@link #boundaryAlias} is for {@code valueMap}.
   */
  private final Set<String> presenceEntityColumnSet;

  /**
   * {@link AliasPropertyPresence#mapKey()} → presence, for {@code select().by} emit without a
   * property RETURN column.
   */
  private final Map<String, AliasPropertyPresence> aliasPresenceByMapKey;

  /** {@link ResultShaping#recordIdMapKeys()} as a set, for the RID-versus-vertex decision. */
  private final Set<String> recordIdMapKeySet;

  /** {@link ResultShaping#edgeMapKeys()} as a set — RID cells that wrap as edges, not vertices. */
  private final Set<String> edgeMapKeySet;

  /**
   * Entity columns already resolved for the row being projected, cleared once per row. Holds at
   * most one entry per distinct entity column, so it is bounded by the projection width rather
   * than by the row count. A null value records a column that does not hold an entity. Each clone
   * receives a new map through {@link #resetLifecycleForClone()}.
   */
  private Map<String, EntityImpl> rowEntityCache = new HashMap<>();

  /**
   * Entity-column resolutions performed, read by a test through {@link #entityColumnResolutions}.
   * The count spans rows within one arming. Reset and clone start a new observation window.
   */
  private long entityColumnResolutions;

  // The current arming's open stream, or null before the first open / after close. Single source of
  // truth — there is no inherited iterator to shadow.
  private ExecutionStream openStream;

  // The current arming's shaped payload iterator: the projected rows (or the drained group map) fed
  // through the ordered list-shaping stage. Built lazily on the first pull of an arming and rebuilt
  // fresh on every (re)open; null before the first build and after the stream is released. One
  // traverser is emitted per payload this iterator yields, so a cardinality-changing op emits more
  // or fewer traversers than the source produced — the exhaustion signal is this iterator running
  // dry, not the underlying stream.
  private Iterator<Object> shapedPayloads;

  /** Private to this arming. Cached shaping stores only the capacity, never buffered rows. */
  private ElementBulkingWindow bulkingWindow;
  private long mapConstructions;

  // The graph resolved for the current arming; used to wrap projected vertices.
  private YTDBGraphInternal armingGraph;

  /**
   * The lifecycle position of the boundary step. One value replaces the four interlocking booleans
   * the step used to carry ({@code armed} / {@code everStarted} / {@code done} / {@code closed}):
   * every transition is now a single field write, and a reader tracks one state instead of a
   * quadruple whose legal combinations had to be inferred.
   */
  private enum State {
    /**
     * The plan this step holds has never been started. Reached three ways: construction,
     * {@link #reset()} before the plan ever ran, and {@link #reset()} from
     * {@link #CLOSED_UNSTARTED}. The next open starts the plan WITHOUT rewinding it — there is no
     * consumed state to rewind.
     *
     * <p><b>Invariant:</b> a NEW step's plan is pristine. Every route that closes or otherwise
     * consumes the plan MUST record a state; leaving the state NEW after closing a plan makes the
     * next open start a dead chain, which yields no rows because {@code AbstractExecutionStep}'s
     * close guard is sticky. Three sites read NEW as "pristine" and would be wrong if a fourth
     * route violated it: the rewind skip in {@link #openArming()}, {@link #close()}'s mapping to
     * {@link #CLOSED_UNSTARTED}, and {@link #reset()}'s CLOSED_UNSTARTED-to-NEW edge.
     */
    NEW,
    /** The stream is open and being iterated. */
    OPEN,
    /**
     * The stream drained and its cursor was closed, but the plan is left OPEN so a {@link #reset()}
     * + reopen can rewind and re-run it. {@link #processNextStart()} ends immediately in this state;
     * {@link #close()} closes the still-open plan.
     */
    DRAINED,
    /**
     * {@link #reset()} after at least one run that left the plan open. The next open closes any
     * cursor a partial consume left open and rewinds the plan ({@code plan.reset}) before starting
     * it.
     */
    REARMED,
    /**
     * The plan is closed — by {@link #close()}, by the terminal iteration-failure path, or by a
     * plan start that threw and released the plan on its way out. {@link #processNextStart()} ends
     * immediately and {@link #close()} is a no-op. A {@link #reset()} moves to {@link
     * #REARMED_AFTER_CLOSE} rather than reviving the closed plan.
     */
    CLOSED,
    /**
     * {@link #close()} arrived before the step ever opened, so it found nothing to release and the
     * plan is still unstarted. Iteration is terminal here exactly as in {@link #CLOSED}, but a
     * {@link #reset()} returns to {@link #NEW} rather than {@link #REARMED_AFTER_CLOSE}: the plan
     * this step holds has never run, so the next open can just start it. Folding this case into
     * {@link #CLOSED} would send it down the copy path instead, deep-copying a pristine plan (once
     * per child in the multi-plan step) and dropping the original with nothing left to close it.
     * The distinction is reachable from a caller that opens a traversal and returns before
     * iterating: {@code Traversal.close()} still closes every {@link AutoCloseable} step.
     *
     * <p>Only a {@link #NEW} step can arrive here, and {@link #NEW} is trustworthy as "the plan is
     * pristine" because both failed {@link #startPlanStream()} and retirement of an installed
     * private plan before first use record {@link #CLOSED} before releasing the plan.
     */
    CLOSED_UNSTARTED,
    /**
     * {@link #reset()} after the plan was closed. The next open cannot rewind — a closed plan's
     * steps stay closed, because {@code AbstractExecutionStep}'s close guard is sticky and {@code
     * ExecutionStepInternal.reset()} does not clear it — so it swaps in a fresh copy of the plan
     * via {@link #replaceClosedPlanWithCopy()} and starts that instead.
     */
    REARMED_AFTER_CLOSE
  }

  private State state = State.NEW;

  // A mixed boundary supplies only the current element, once per logical row.
  private final boolean mixed;

  public final boolean isMixedBoundary() {
    return mixed;
  }

  private enum FirstUse {
    PENDING, START_CLAIMED, CLOSED_BEFORE_START, RELEASE_CLAIMED
  }

  // Clones retain provenance but own a fresh first-use claim and plan.
  private @Nullable PartialQueryStartup partialStartup;
  private @Nullable AtomicReference<FirstUse> firstUse;
  private @Nullable Throwable retryableStartupFailure;
  private @Nullable PartialQueryRegistration partialRegistration;
  private @Nullable MixedQueryOwnerStep<?> partialOwner;

  /** Registers this exact plan before a traversal can pull it. */
  public final void registerPartialOwnership() {
    if (partialStartup == null) {
      return;
    }
    synchronized (this) {
      partialRegistration = partialStartup.register(this::endPartialOwnership);
      if (partialRegistration != null) {
        return;
      }
    }
    close();
  }

  final synchronized void attachPartialOwner(MixedQueryOwnerStep<?> owner) {
    partialOwner = owner;
  }

  private void endPartialOwnership() {
    MixedQueryOwnerStep<?> owner;
    synchronized (this) {
      owner = partialOwner;
    }
    if (owner == null) {
      close();
    } else {
      owner.endTransaction();
    }
  }

  final void requireLivePartialOwnership() {
    if (partialStartup != null && !partialStartup.isLive()) {
      throw new IllegalStateException(
          "The original transaction for the partial MATCH is not active");
    }
  }

  /**
   * True while the transaction captured at installation is still the session's current one.
   * A sessionless request must not roll that transaction back before the first pull.
   */
  public final boolean retainsLivePartialTransaction() {
    return partialStartup != null && partialStartup.isLive();
  }

  /** Gives the installed eager boundary ownership of its pristine plan. */
  public final void bindPartialStartup(PartialQueryStartup startup) {
    if (!mixed || partialStartup != null || state != State.NEW) {
      throw new IllegalStateException("Expected a new unbound mixed MATCH boundary");
    }
    partialStartup = java.util.Objects.requireNonNull(startup);
    firstUse = new AtomicReference<>(FirstUse.PENDING);
  }

  /** Releases a spliced boundary when traversal preparation cannot complete. */
  public final void abortMixedInstallation() {
    if (firstUse == null) {
      closePlan();
    } else {
      close();
    }
  }

  final boolean takeRetryableStartupFailure(Throwable failure) {
    boolean retryable = retryableStartupFailure == failure;
    retryableStartupFailure = null;
    return retryable;
  }

  private void requirePartialStartup(PartialQueryStartup startup) {
    if (!startup.isActive()) {
      var failure =
          new IllegalStateException("The original transaction for the partial MATCH is not active");
      if (startup.isLive()) {
        // Rejection on another thread need not retire a still-live original.
        retryableStartupFailure = failure;
      }
      throw failure;
    }
  }

  private void rememberStartupFailure(PartialQueryStartup startup, Throwable failure) {
    if (startup.isActive()) {
      retryableStartupFailure = failure;
    }
  }

  // Monitoring must not inspect a template or a copy before transaction admission and binding.
  private boolean executionPlanBound;

  public final boolean isExecutionPlanBound() {
    return executionPlanBound;
  }

  /** Bind additional plan contexts without starting their cursors. */
  protected void bindAdditionalPlanContexts(DatabaseSessionEmbedded session) {
  }

  // Strong consumer ownership keeps the handle alive in embedded weak-value registries.
  private StreamQueryHandle registration;
  private boolean planReleased;

  /**
   * Constructs a boundary base with the projection metadata shared by every boundary step.
   *
   * @param traversal       the host traversal (must not be null)
   * @param returnClass     the TinkerPop element class the step emits (currently {@link
   *                        Vertex}{@code .class})
   * @param boundaryAlias   the alias under which the matched element appears in each {@link Result}
   *                        row (must not be null)
   * @param outputType      how each row projects onto a traverser payload (must not be null)
   * @param inputParameters positional-parameter values for this walk ({@code ?} slots)
   * @param shaping         the row-projection shaping ({@link ResultShaping})
   */
  protected AbstractMatchPlanStep(
      @Nonnull Traversal.Admin<S, E> traversal,
      @Nonnull Class<E> returnClass,
      @Nonnull String boundaryAlias,
      @Nonnull BoundaryOutputType outputType,
      @Nonnull Map<Object, Object> inputParameters,
      @Nonnull ResultShaping shaping) {
    this(traversal, returnClass, boundaryAlias, outputType, inputParameters, shaping, false);
  }

  protected AbstractMatchPlanStep(
      Traversal.Admin<S, E> traversal, Class<E> returnClass, String boundaryAlias,
      BoundaryOutputType outputType, Map<Object, Object> inputParameters, ResultShaping shaping,
      boolean mixed) {
    super(traversal);
    this.mixed = mixed;
    this.returnClass = returnClass;
    this.boundaryAlias = boundaryAlias;
    this.outputType = outputType;
    this.inputParameters = Map.copyOf(inputParameters);
    this.shaping = shaping;
    this.presenceKeySet = Set.copyOf(shaping.presencePropertyKeys());
    var entityColumns = new HashSet<String>();
    var byMapKey = new LinkedHashMap<String, AliasPropertyPresence>();
    for (var presence : shaping.aliasPropertyPresences()) {
      entityColumns.add(presence.entityColumnAlias());
      byMapKey.put(presence.mapKey(), presence);
    }
    this.presenceEntityColumnSet = Set.copyOf(entityColumns);
    this.aliasPresenceByMapKey = Map.copyOf(byMapKey);
    this.recordIdMapKeySet = Set.copyOf(shaping.recordIdMapKeys());
    this.edgeMapKeySet = Set.copyOf(shaping.edgeMapKeys());
  }

  /** The proved pre-map barrier capacity, or zero for the ungrouped boundary. */
  public int getPropertyMapBulkingCapacity() {
    return shaping.propertyMapBulkingCapacity();
  }

  /** Grouped result-map allocations since reset. The ungrouped path does not count maps. */
  public long mapConstructions() {
    return mapConstructions;
  }

  @Override
  public Set<TraverserRequirement> getRequirements() {
    // Locking recomputes requirements after replacing the native steps. Without BULK the
    // object-only generator discards multiplicity even when generate receives a larger value.
    return shaping.propertyMapBulkingCapacity() > 0
        ? Set.of(TraverserRequirement.OBJECT, TraverserRequirement.BULK) : super.getRequirements();
  }

  /** The alias the step uses to look up the matched element in each row. */
  public String getBoundaryAlias() {
    return boundaryAlias;
  }

  /** The boundary output mode this step is configured for. */
  public BoundaryOutputType getOutputType() {
    return outputType;
  }

  /** The TinkerPop element class the step emits. */
  public Class<E> getReturnClass() {
    return returnClass;
  }

  /** The selected direct-count contract, or null when the general projection route is used. */
  public PropertyGroupCount getPropertyGroupCount() {
    return shaping.propertyGroupCount();
  }

  /** Whether GROUP BY rows drain into one map payload ({@code group} / {@code groupCount}). */
  protected boolean accumulatesGroupMap() {
    return shaping.accumulateMap();
  }

  /** Whether a grouping barrier must emit nothing ({@link ResultShaping#emptyBarrier()}). */
  protected boolean emptyBarrier() {
    return shaping.emptyBarrier();
  }

  /**
   * Renders a one-line marker identifying this as a translated MATCH boundary, e.g. {@code
   * YTDBMatchPlanStep(node,ELEMENT)}. Because the strategy replaces a recognised traversal's whole
   * native chain with this single step, {@code traversal.explain()} shows this marker in place of
   * the native step boxes — the visible signal that translation happened. The marker stays concise;
   * the MATCH plan tree is reachable via YQL's EXPLAIN tooling.
   */
  @Override
  public String toString() {
    return StringFactory.stepString(this, boundaryAlias, outputType);
  }

  /**
   * Pulls the next matched element as a traverser, opening the plan's stream on the first call.
   * Throws {@link FastNoSuchElementException} once the stream is exhausted, closing the arming's
   * stream as it does so; the plan stays open for a possible {@link #reset()} and is closed by the
   * {@link #close()} TinkerPop fires on exhaustion. A failure while iterating the stream closes both
   * the stream and the plan before propagating — TinkerPop does not auto-close on a thrown exception
   * — so a stream that threw part-way does not leak until traversal teardown.
   */
  @Override
  @SuppressWarnings({"unchecked", "rawtypes"})
  protected Traverser.Admin<E> processNextStart() {
    requireLivePartialOwnership();
    if (state == State.DRAINED || state == State.CLOSED || state == State.CLOSED_UNSTARTED) {
      // Exhausted or closed: no more payloads until a reset() re-arms the step.
      throw FastNoSuchElementException.instance();
    }
    if (state == State.NEW || state == State.REARMED || state == State.REARMED_AFTER_CLOSE) {
      // First open, or a reopen after reset(). openArming() rewinds the plan iff we are REARMED and
      // replaces it with a fresh copy iff we are REARMED_AFTER_CLOSE.
      openArming();
      // Registration can invoke teardown re-entrantly. Do not revive an execution it closed.
      if (state != State.OPEN) {
        throw FastNoSuchElementException.instance();
      }
    }
    try {
      if (shaping.propertyMapBulkingCapacity() > 0) {
        if (bulkingWindow == null) {
          bulkingWindow = new ElementBulkingWindow(openStream, planContext(), boundaryAlias,
              shaping.propertyMapBulkingCapacity());
        }
        if (bulkingWindow.hasNext()) {
          var row = bulkingWindow.nextRow();
          long bulk = bulkingWindow.bulk();
          mapConstructions++;
          return getTraversal().getTraverserGenerator().generate(projectOrSkip(row),
              (Step) this, bulk);
        }
        state = State.DRAINED;
        releaseStream();
        throw FastNoSuchElementException.instance();
      }
      if (shapedPayloads == null) {
        // Build the shared list-shaping stage on first pull of this arming — inside the try because
        // the group-barrier source drains the stream eagerly, and a drain failure must release the
        // plan through the terminal handler below.
        shapedPayloads = openShapedPayloads();
      }
      if (!shapedPayloads.hasNext()) {
        // The shaped stream is dry (the underlying stream is exhausted and every op has emitted all
        // it will). Close the arming's stream, keep the plan open for a possible reset + reopen.
        state = State.DRAINED;
        releaseStream();
        throw FastNoSuchElementException.instance();
      }
      var payload = shapedPayloads.next();
      if (mixed && !returnClass.isInstance(payload)) {
        throw wrongMixedElement();
      }
      return getTraversal().getTraverserGenerator().generate(payload, (Step) this, 1L);
    } catch (FastNoSuchElementException e) {
      throw e;
    } catch (RuntimeException | Error e) {
      // A failure while producing the next payload (stream hasNext / next, projection, or an op) is
      // terminal: release the stream AND the plan before propagating. TinkerPop auto-closes the
      // traversal only on normal exhaustion (DefaultTraversal.hasNext -> closeIterator), never on a
      // thrown exception, so deferring the plan close here would leak the cursor until traversal
      // teardown. The iteration failure stays primary; a release failure is attached with
      // addSuppressed. Moving to CLOSED both ends iteration and marks the plan closed, so the
      // just-closed plan is never re-run.
      state = State.CLOSED;
      try {
        releaseStreamAndClosePlan();
      } catch (RuntimeException | Error suppressed) {
        if (e != suppressed) {
          e.addSuppressed(suppressed);
        }
      }
      throw e;
    }
  }

  /**
   * Builds this arming's shaped payload iterator: the projection source (per-row for element / value
   * / map paths, or the drained group map for {@code group} / {@code groupCount}) with the ordered
   * list-shaping ops threaded through it. This is the single stage both projection paths reach, so a
   * list-shaping op composes over the group-barrier map exactly as it does over the per-row stream.
   */
  private Iterator<Object> openShapedPayloads() {
    return applyListShaping(openProjectionSource());
  }

  /**
   * Raw projection iterator before list-shaping ops. Subclasses may override — {@link
   * MultiPlanMatchStep} drains each child plan into its own map when {@code accumulateMap} is set,
   * because a concatenated GROUP BY stream would merge every union arm into one native map.
   */
  protected Iterator<Object> openProjectionSource() {
    // emptyBarrier wins over emitGroupEntries: skip(1).unfold() must stay empty even though
    // unfold clears accumulateMap and would otherwise walk every GROUP BY row as an entry.
    if (emptyBarrier()) {
      return Collections.emptyIterator();
    }
    return shaping.accumulateMap() ? accumulatedGroupMapSource() : rowProjectionSource();
  }

  /**
   * Threads the ordered list-shaping ops over {@code source}, or returns {@code source} untouched
   * when there is no op. The empty-list case is a structural bypass, not a no-op stage wrapped around
   * the source: the projection stream flows straight through, so a traversal with no list-shaping
   * terminator keeps its per-row laziness — the first pull produces the first payload without
   * draining the stream. Wrapping even an empty op chain in a collect-apply-emit stage would pass
   * every behaviour-neutral test while destroying first-result latency and bounded memory.
   */
  private Iterator<Object> applyListShaping(Iterator<Object> source) {
    var ops = shaping.listShapingOps();
    if (ops.isEmpty()) {
      return source;
    }
    var shaped = source;
    for (ListShapingOp op : ops) {
      shaped = op.apply(shaped, getTraversal().getSideEffects());
    }
    return shaped;
  }

  /**
   * A lazy iterator over the per-row projection payloads: each pull advances the underlying stream
   * to the next row that projects to a non-{@link #SKIP} payload, so {@code dropNullRows} / {@code
   * dropOnAbsent} rows are consumed but never emitted. Nulls are legitimate payloads (an unmatched
   * optional element projects to {@code null}), so emission is tracked by a separate flag rather
   * than a null sentinel.
   */
  private Iterator<Object> rowProjectionSource() {
    var ctx = planContext();
    var stream = openStream;
    return new Iterator<>() {
      private Object bufferedPayload;
      private boolean hasBuffered;

      @Override
      public boolean hasNext() {
        if (hasBuffered) {
          return true;
        }
        while (stream.hasNext(ctx)) {
          var row = stream.next(ctx);
          Object payload;
          if (!shaping.orderedSourceKeyColumns().isEmpty()) {
            var columns = shaping.orderedSourceKeyColumns();
            var source = convertMapColumn(columns.getFirst(), row.getProperty(columns.getFirst()));
            var path = new ArrayList<Object>();
            for (int i = 1; i < columns.size(); i++) {
              path.add(convertMapColumn(columns.get(i), row.getProperty(columns.get(i))));
            }
            // A source cut must count this row before select().by() can drop it.
            payload = new OrderedSourceRow(source, path, () -> {
              var projected = projectOrSkip(row);
              return new OrderedSourceRow.Projection(projected == SKIP ? null : projected,
                  projected != SKIP);
            });
          } else {
            payload = projectOrSkip(row);
          }
          if (payload != SKIP) {
            bufferedPayload = payload;
            hasBuffered = true;
            return true;
          }
        }
        return false;
      }

      @Override
      public Object next() {
        if (!hasBuffered && !hasNext()) {
          throw new NoSuchElementException();
        }
        var payload = bufferedPayload;
        bufferedPayload = null;
        hasBuffered = false;
        return payload;
      }
    };
  }

  /**
   * The group-barrier source: drains grouped projection rows or directly counts matched properties
   * into one {@link LinkedHashMap}. Native {@code group} / {@code groupCount} are barrier steps, so
   * the whole stream must be consumed before the one map emits. Eager by nature, called inside
   * {@link #processNextStart()}'s try so a drain failure releases the plan.
   */
  private Iterator<Object> accumulatedGroupMapSource() {
    if (shaping.emptyBarrier()) {
      return Collections.emptyIterator();
    }
    var ctx = planContext();
    var counting = shaping.propertyGroupCount();
    var map = counting == null ? drainGroupRowsToMap(ctx, openStream)
        : counting.drain(ctx, openStream, armingGraph);
    return List.<Object>of(map).iterator();
  }

  /**
   * Drains every GROUP BY row from {@code stream} into one map — shared by the single-plan barrier
   * and by {@link MultiPlanMatchStep}'s per-child accumulation.
   */
  protected LinkedHashMap<Object, Object> drainGroupRowsToMap(
      CommandContext ctx, ExecutionStream stream) {
    var map = new LinkedHashMap<Object, Object>();
    while (stream.hasNext(ctx)) {
      var row = stream.next(ctx);
      map.put(
          // Bare group()/groupCount() GROUP BY the element identity (@rid), and native keys the map
          // by the Vertex — so wrap the RID as a Vertex here, the same RID→Vertex conversion
          // elementMap columns use. Property / label key modulators are plain values and pass through.
          convertMapColumn(GROUP_KEY_ALIAS, row.getProperty(GROUP_KEY_ALIAS)),
          convertGroupValue(row.getProperty(GROUP_VALUE_ALIAS)));
    }
    return map;
  }

  /**
   * Opens the plan's stream for a fresh arming. Closes any stream left open by a superseded arming
   * (a reset after a partial consume), replaces the plan with a fresh copy when the previous pass
   * closed it, rebinds the plan to the thread-active session, rewinds the plan if it ran before and
   * is still open, then starts it.
   *
   * <p>The graph is resolved before {@link #startPlanStream()} so a resolution failure leaks
   * nothing: the plan has not been started. A missing graph throws {@link IllegalStateException}
   * rather than the {@link java.util.NoSuchElementException} of a bare {@code orElseThrow()} — the
   * latter is the iteration-end signal that {@link AbstractStep#hasNext()} swallows, which would
   * turn a genuine "no attached graph" bug into a silent empty result.
   */
  /**
   * Hook at the start of {@link #openArming()} so a subclass can materialise a live plan copy
   * before {@link #planContext()} is read. The single-plan step uses this to copy a shared cache
   * template on first open; the default is a no-op.
   */
  protected void preparePlanForArming() {
  }

  private void openArming() {
    var startup = partialStartup;
    var partialGraph = startup == null ? null : admitPartialFirstUse(startup);
    var graph = partialGraph == null ? resolveArmingGraph() : partialGraph;
    var tx = graph.tx();
    tx.checkCommitOutcomeListenerAccess();
    executionPlanBound = false;
    // Supersession ends the old cursor and handle, not the plan needed by live rewind.
    try {
      releaseStream();
      retireRegistration();
    } catch (RuntimeException | Error failure) {
      state = State.CLOSED;
      try {
        releaseStreamAndClosePlan();
      } catch (RuntimeException | Error cleanup) {
        if (failure != cleanup) {
          failure.addSuppressed(cleanup);
        }
      }
      throw failure;
    }
    preparePlanForArming();
    armingGraph = graph;
    if (state == State.REARMED_AFTER_CLOSE) {
      // Swap the closed plan for a fresh copy BEFORE planContext() is read below. Today the swap is
      // invisible to planContext(): both hooks copy against the closed plan's own context, so the
      // read returns the same object either way. The ordering is held anyway as a constraint on
      // future hooks: a hook that derives its own context for the copy needs the session rebind —
      // and every later use of ctx here — addressed to the context the copy actually runs against.
      replaceClosedPlanWithCopy();
      planReleased = false;
    }
    var ctx = planContext();
    // Rebind to the session active on THIS (iteration) thread before running. The plan may have
    // been compiled on another thread, and each server worker thread owns its own pooled session;
    // running against the compile-time session throws SessionNotActivatedException because YTDB
    // record reads require the session active on the reading thread. Both sessions belong to the
    // same database and share the schema/statistics the plan was compiled against, so the swap is
    // execution-safe. Unconditional (every arming): a re-iteration after reset() may run on a
    // different thread than the first pass.
    // Transaction admission has not started execution. A MANUAL-mode rejection stays retryable.
    if (startup == null) {
      tx.readWrite();
    }
    try {
      var session = startup == null ? tx.getDatabaseSession() : startup.session();
      ctx.setDatabaseSession(session);
      if (!inputParameters.isEmpty()) {
        ctx.setInputParameters(inputParameters);
      }
      bindAdditionalPlanContexts(session);
      executionPlanBound = true;
      // Only a live rearm rewinds. A closed execution uses the fresh copy installed above.
      if (state == State.REARMED) {
        rewindPlan(ctx);
      }
      requireLivePartialOwnership();
      openStream = startPlanStream();
      requireLivePartialOwnership();
      // Decorate before publishing a fully close-capable owner.
      var rowDedupAlias = shaping.rowDedupAlias();
      if (rowDedupAlias != null) {
        if (mixed) {
          openStream = openStream.map(this::validateMixedDedupRow);
        }
        openStream = PostConcatStreams.dedup(openStream, rowDedupAlias);
      }
      state = State.OPEN;
      // Installed partial plans already have one end callback for the whole execution.
      if (startup == null) {
        registration = new StreamQueryHandle(session,
            this::closeFromRegistry, this::executionDescription);
        registration.register();
      }
    } catch (RuntimeException | Error e) {
      // A partial start may have claimed cursors before throwing — release the plan before
      // propagating so nothing leaks. The original failure stays primary.
      //
      // Record CLOSED first, so a closePlan() that itself throws still leaves the state honest.
      // NEW means the plan is pristine. Leaving it NEW would let a later close() + reset()
      // try to start the same closed chain. CLOSED makes a supported reset use a copy instead.
      state = State.CLOSED;
      try {
        releaseStreamAndClosePlan();
      } catch (RuntimeException | Error suppressed) {
        if (e != suppressed) {
          e.addSuppressed(suppressed);
        }
      }
      throw e;
    }
  }

  private YTDBGraphInternal resolveArmingGraph() {
    return (YTDBGraphInternal) getTraversal().getGraph()
        .orElseThrow(() -> new IllegalStateException(
            "MATCH boundary step cannot iterate: the host traversal has no attached"
                + " graph. The boundary step is only installed on YTDB-backed"
                + " traversals, so this indicates the step was driven after being"
                + " detached from its graph."));
  }

  private YTDBGraphInternal admitPartialFirstUse(PartialQueryStartup startup) {
    if (firstUse.get() == FirstUse.CLOSED_BEFORE_START) {
      throw FastNoSuchElementException.instance();
    }
    requirePartialStartup(startup);
    var graph = resolveArmingGraph();
    var tx = graph.tx();
    if (tx.getDatabaseSession() != startup.session()) {
      throw new IllegalStateException("The graph is not using the original partial MATCH session");
    }
    requirePartialStartup(startup);
    try {
      tx.readWrite();
    } catch (NoSuchElementException failure) {
      // A startup callback failure must not look like prefix or suffix exhaustion.
      var reported = new IllegalStateException("Partial MATCH startup callback failed", failure);
      rememberStartupFailure(startup, reported);
      throw reported;
    } catch (RuntimeException | Error failure) {
      rememberStartupFailure(startup, failure);
      throw failure;
    }
    requirePartialStartup(startup);
    // No plan is touched before the claim. Explicit close can release it while the callback runs.
    if (!firstUse.compareAndSet(FirstUse.PENDING, FirstUse.START_CLAIMED)) {
      throw FastNoSuchElementException.instance();
    }
    return graph;
  }

  /**
   * Closes the current arming's stream without touching the plan. Used on normal exhaustion, where
   * the plan must stay open so a {@link #reset()} + reopen can rewind and re-run it; the plan is
   * closed later by {@link #close()}.
   */
  private void releaseStream() {
    var stream = openStream;
    openStream = null;
    armingGraph = null;
    // Drop the shaped iterator with the stream it read from — a re-arm rebuilds it against the fresh
    // stream, so a stale iterator must never outlive its source.
    shapedPayloads = null;
    bulkingWindow = null;
    if (stream != null) {
      stream.close(planContext());
    }
  }

  /**
   * Closes the current arming's stream and then the plan. The stream-close failure is the primary
   * exception; a plan-close failure is attached with {@code addSuppressed} rather than masking it.
   * Used on the terminal paths — an iteration failure and {@link #close()} — where the plan is not
   * re-run.
   */
  private void releaseStreamAndClosePlan() {
    // Explicit close can reach the boundary directly, before the owner step.
    if (firstUse != null && firstUse.getAndSet(FirstUse.RELEASE_CLAIMED)
        == FirstUse.RELEASE_CLAIMED) {
      return;
    }
    Throwable first = null;
    try {
      releaseStream();
    } catch (RuntimeException | Error failure) {
      first = failure;
    }
    try {
      if (!planReleased) {
        // Claim before calling the plan, including when its close fails.
        planReleased = true;
        closePlan();
      }
    } catch (RuntimeException | Error failure) {
      if (first == null) {
        first = failure;
      } else if (first != failure) {
        first.addSuppressed(failure);
      }
    }
    try {
      retirePartialRegistration();
      retireRegistration();
    } catch (RuntimeException | Error failure) {
      if (first == null) {
        first = failure;
      } else if (first != failure) {
        first.addSuppressed(failure);
      }
    }
    if (first instanceof Error error) {
      throw error;
    }
    if (first instanceof RuntimeException runtime) {
      throw runtime;
    }
  }

  private void retirePartialRegistration() {
    PartialQueryRegistration token;
    synchronized (this) {
      token = partialRegistration;
      partialRegistration = null;
    }
    if (token != null) {
      partialStartup.session().retirePartialQuery(token);
    }
  }

  private void retireRegistration() {
    var handle = registration;
    registration = null;
    if (handle != null) {
      handle.retire();
    }
  }

  private void closeFromRegistry() {
    if (state == State.REARMED) {
      // Transaction/session end releases the old execution, not the pending reset request.
      state = State.REARMED_AFTER_CLOSE;
      releaseStreamAndClosePlan();
    } else {
      close();
    }
  }

  /**
   * Re-arms the step for re-iteration on the same instance, honouring TinkerPop's reset contract
   * (a reset start step can be driven again). A started step whose plan is still open (OPEN or
   * DRAINED) moves to REARMED, so its next open rewinds and re-runs that plan; a CLOSED step moves
   * to REARMED_AFTER_CLOSE, so its next open runs a fresh copy of the plan instead; a NEW step that
   * never ran stays NEW, because its first open must not rewind an unstarted plan. A
   * CLOSED_UNSTARTED step — closed before it ever opened — returns to NEW for the same reason: its
   * plan has never run, so the next open starts it rather than copying it.
   *
   * <p>Neither the plan copy nor the stream close happens here — both are deferred to the next open
   * (in {@link #openArming()}), for the same reason. {@code AbstractStep.clone()} calls {@code
   * reset()} on the freshly-cloned instance while that clone still aliases THIS step's stream and
   * plan; the clone's own references are installed afterwards by the concrete step's {@code
   * clone()}. Closing the stream here would tear down the original's in-flight cursor, and copying
   * the plan here would mint a copy that the clone immediately discards and never closes. Deferring
   * both removes the hazards without a guard flag, and it is also what keeps the accessor contract
   * in the class comment ("an observer sees the plan that produced the pass's rows") true across a
   * reset that is never followed by a re-run.
   */
  @Override
  public void reset() {
    super.reset();
    // The emitted map belongs to the consumer. A shallow clone may share this iterator.
    shapedPayloads = null;
    bulkingWindow = null;
    mapConstructions = 0;
    entityColumnResolutions = 0;
    if (state == State.OPEN || state == State.DRAINED) {
      state = State.REARMED;
    } else if (state == State.CLOSED) {
      state = State.REARMED_AFTER_CLOSE;
    } else if (state == State.CLOSED_UNSTARTED) {
      state = State.NEW;
    }
  }

  /**
   * Closes the plan's resources. Called by TinkerPop on stream exhaustion and on early traversal
   * termination (both through {@code Traversal.close()}, which closes every {@link AutoCloseable}
   * step). This is where the plan is closed on the normal path: exhaustion moves the step to DRAINED
   * — stream closed, plan left open so a reset before close can re-iterate — and leaves the plan for
   * this call to close. Idempotent via the CLOSED state. Gating entry on CLOSED rather than DRAINED
   * is deliberate — DRAINED still holds an open plan, so a DRAINED-gated early return would skip the
   * plan close and leak the cursor.
   *
   * <p>The per-plan release guard prevents another plan close when a reset is cancelled before
   * reopening. Registry closure preserves a pending reset in REARMED_AFTER_CLOSE. Explicit close
   * cancels that request. Both release the old execution exactly once.
   */
  @Override
  public void close() {
    var claim = firstUse;
    if (claim != null) {
      if (claim.compareAndSet(FirstUse.PENDING, FirstUse.CLOSED_BEFORE_START)) {
        state = State.CLOSED;
        try {
          releaseStreamAndClosePlan();
        } catch (NoSuchElementException failure) {
          throw new IllegalStateException("Could not close the mixed query", failure);
        }
        return;
      }
      if (claim.get() == FirstUse.CLOSED_BEFORE_START) {
        return;
      }
    }
    if (state == State.CLOSED || state == State.CLOSED_UNSTARTED) {
      return;
    }
    if (state == State.NEW) {
      // Never opened: no stream, and a plan that has claimed nothing. Record that the close found
      // the step unstarted, so a reset() afterwards can start this plan instead of copying it.
      // A start that threw does not land here — openArming()'s handler closes the plan and records
      // CLOSED — so NEW at this point really does mean the plan is untouched.
      state = State.CLOSED_UNSTARTED;
      return;
    }
    state = State.CLOSED;
    releaseStreamAndClosePlan();
  }

  /**
   * Resets the per-arming lifecycle fields to the NEW starting state on this instance. A concrete
   * step's {@code clone()} calls this on the freshly-cloned instance after installing the clone's
   * own plan copy: the clone must drop the per-arming references {@code super.clone()} copied by
   * value (its {@code openStream} / {@code armingGraph}) and start in NEW, or a clone taken from an
   * already-closed step would be born CLOSED and never close its own fresh plan copy. Kept in the
   * base so the concrete step never needs to reach the private lifecycle fields or the {@code State}
   * enum directly.
   */
  protected final void resetLifecycleForClone() {
    executionPlanBound = false;
    retryableStartupFailure = null;
    partialRegistration = null;
    partialOwner = null;
    if (firstUse != null) {
      firstUse = new AtomicReference<>(FirstUse.PENDING);
    }
    // The shallow clone aliases the source handle. Drop it without retirement.
    this.registration = null;
    this.planReleased = false;
    this.openStream = null;
    this.armingGraph = null;
    this.shapedPayloads = null;
    this.bulkingWindow = null;
    this.mapConstructions = 0;
    this.rowEntityCache = new HashMap<>();
    this.entityColumnResolutions = 0;
    this.state = State.NEW;
  }

  /**
   * Projects one result row onto the configured output payload, or returns {@link #SKIP} when the
   * row must not emit a traverser ({@code dropOnAbsent} / {@code dropNullRows}).
   */
  private Object projectOrSkip(Result row) {
    // One row, one resolution per distinct entity column. A six-column select().by() reads two
    // distinct aliases but used to resolve one per presence entry and then again per emitted
    // column, so twelve resolutions did the work of two.
    rowEntityCache.clear();
    return switch (outputType) {
      case ELEMENT -> projectElement(row, armingGraph);
      case MAP -> shaping.emitGroupEntries() ? projectGroupEntry(row) : projectMap(row);
      case SINGLE_VALUE -> projectSingleValue(row);
      case SCALAR -> projectScalar(row);
    };
  }

  /**
   * One {@link Map.Entry} per GROUP BY row — native {@code groupCount().unfold()} (and the same
   * entry stream under post-group {@code order}/{@code limit}). Key/value conversion matches
   * {@link #accumulatedGroupMapSource}.
   */
  private Object projectGroupEntry(Result row) {
    return new AbstractMap.SimpleImmutableEntry<>(
        convertMapColumn(GROUP_KEY_ALIAS, row.getProperty(GROUP_KEY_ALIAS)),
        convertGroupValue(row.getProperty(GROUP_VALUE_ALIAS)));
  }

  /**
   * Builds a {@link Map} from RETURN columns and presence-checked keys. The boundary-entity column
   * (when present) is stripped from the emitted map and used for {@link EntityImpl#hasProperty}
   * plus property values of presence-checked keys. Alias-presence entity columns from
   * post-cardinality {@code select().by} are stripped the same way. Absent keys are omitted;
   * present-with-null keys are included.
   *
   * <p>When {@link ResultShaping#mapEmitColumnOrder()} is non-empty (valueMap / elementMap /
   * multi-label select), that list is the emit order — presence keys may appear there without a
   * matching RETURN column. Otherwise property names come from the {@link Result}.
   *
   * <p>The boundary entity is loaded only when a boundary presence-checked key needs
   * {@code hasProperty} — a bare {@code select} map has an empty boundary presence set, so it must
   * not {@code getEntity} the boundary alias. {@code select().by} loads per-alias entities from
   * stripped presence columns instead. {@code unwrapSingletonMap} emits the single column directly
   * rather than allocating a one-entry {@link LinkedHashMap} and throwing it away.
   */
  private Object projectMap(Result row) {
    if (failsAliasPropertyPresence(row)) {
      return SKIP;
    }
    // Edge elementMap needs the boundary entity for Direction.IN/OUT even when no property keys
    // were presence-checked; valueMap / vertex maps load it only for hasProperty.
    var needsEntity = !presenceKeySet.isEmpty() || isEdgeElementMap();
    var entity = needsEntity ? resolveEntity(row) : null;
    if (shaping.unwrapSingletonMap()) {
      var unwrapped = unwrapSingletonColumn(row, entity);
      if (unwrapped != BUILD_MAP) {
        return unwrapped;
      }
    }
    // Multi-label select / valueMap pins mapEmitColumnOrder so key order matches native Gremlin.
    var names =
        shaping.mapEmitColumnOrder().isEmpty()
            ? row.getPropertyNames()
            : shaping.mapEmitColumnOrder();
    var map = new LinkedHashMap<Object, Object>(Math.max(names.size(), 4));
    var endpointsInserted = false;
    for (String name : names) {
      putMapColumn(map, row, name, entity);
      // Native ElementMapStep puts IN then OUT immediately after id/label, before properties.
      if (!endpointsInserted && isEdgeElementMap() && "label".equals(name)) {
        putEdgeEndpointMaps(map, entity);
        endpointsInserted = true;
      }
    }
    if (isEdgeElementMap() && !endpointsInserted) {
      putEdgeEndpointMaps(map, entity);
    }
    return map;
  }

  /**
   * Edge {@code elementMap} only: tokens on and wrapMapValuesInLists false (elementMap). Edge
   * {@code valueMap(true,…)} keeps wrapMapValuesInLists true so it does not take this path —
   * native {@code PropertyMapStep} never emits {@link Direction#IN}/{@link Direction#OUT}.
   */
  private boolean isEdgeElementMap() {
    return Edge.class.isAssignableFrom(returnClass)
        && shaping.elementMapTokens()
        && !shaping.wrapMapValuesInLists();
  }

  /**
   * Puts {@link Direction#IN} then {@link Direction#OUT} as {@code {T.id, T.label}} maps from the
   * edge entity's endpoints — same shape as native {@code ElementMapStep#getVertexStructure}.
   */
  private void putEdgeEndpointMaps(LinkedHashMap<Object, Object> map, @Nullable EntityImpl entity) {
    if (entity == null || !entity.isEdge() || armingGraph == null) {
      return;
    }
    var edge = new YTDBEdgeImpl(armingGraph, entity.asEdge());
    map.put(Direction.IN, vertexStructureMap(edge.inVertex()));
    map.put(Direction.OUT, vertexStructureMap(edge.outVertex()));
  }

  private static LinkedHashMap<Object, Object> vertexStructureMap(@Nullable Vertex vertex) {
    var structure = new LinkedHashMap<Object, Object>(4);
    if (vertex == null) {
      return structure;
    }
    structure.put(T.id, vertex.id());
    structure.put(T.label, vertex.label());
    return structure;
  }

  /**
   * Sentinel: {@link #unwrapSingletonColumn} saw more than one emitted column, so {@link
   * #projectMap} must build the map. Distinct from a legitimate {@code null} payload.
   */
  private static final Object BUILD_MAP = new Object();

  /**
   * Native {@code SelectOneStep} shape: one non-boundary column becomes the traverser payload, not
   * a singleton map. Zero emitted columns still return an empty map (same as building-then-unwrapping
   * when every presence-checked key was absent). More than one column falls through to the map path
   * so a mis-set flag cannot drop entries.
   */
  private Object unwrapSingletonColumn(Result row, @Nullable EntityImpl entity) {
    // select().by: emit order may list a mapKey with no RETURN column — read from the entity.
    if (shaping.mapEmitColumnOrder().size() == 1) {
      var only = shaping.mapEmitColumnOrder().getFirst();
      if (aliasPresenceByMapKey.containsKey(only) || presenceKeySet.contains(only)) {
        var value = mapColumnValue(row, only, entity);
        return value == SKIP ? new LinkedHashMap<Object, Object>() : value;
      }
      // Token / projected-field select (e.g. by(T.label) after dedup): RETURN may also carry a
      // DISTINCT identity column ($g2m_pe_*). Prefer the pinned emit column over scanning every
      // RETURN name, which would otherwise see two columns and fall through to BUILD_MAP.
      if (row.getPropertyNames().contains(only)) {
        return mapColumnValue(row, only, entity);
      }
    }
    String onlyName = null;
    int emitted = 0;
    for (String name : row.getPropertyNames()) {
      if (isStrippedMapColumn(name)) {
        continue;
      }
      if (presenceKeySet.contains(name) && (entity == null || !entity.hasProperty(name))) {
        continue;
      }
      emitted++;
      if (emitted > 1) {
        return BUILD_MAP;
      }
      onlyName = name;
    }
    if (emitted == 0) {
      return new LinkedHashMap<Object, Object>();
    }
    return mapColumnValue(row, onlyName, entity);
  }

  private void putMapColumn(
      LinkedHashMap<Object, Object> map, Result row, String name, @Nullable EntityImpl entity) {
    if (isStrippedMapColumn(name)) {
      return;
    }
    var value = mapColumnValue(row, name, entity);
    if (value == SKIP) {
      return;
    }
    map.put(mapKeyForColumn(name), value);
  }

  /** Boundary / alias-presence entity columns are never part of the emitted map payload. */
  private boolean isStrippedMapColumn(String name) {
    // $g2m_pe_* identity columns (post-dedup DISTINCT keys without AliasPropertyPresence) strip
    // the same way as presence entity columns registered on the shaping.
    return name.equals(boundaryAlias)
        || presenceEntityColumnSet.contains(name)
        || name.startsWith("$g2m_pe_");
  }

  /**
   * Returns one map entry value. Row filtering already removed absent nonproductive {@code select}
   * keys that drop the row — projection then reads {@code getProperty} without a second presence
   * check that could contradict the filter (a property can disappear between those two moments).
   * An absent productive key emits {@code null}. An absent {@code project} key with
   * {@link AliasPropertyPresence#omitOnAbsent()} returns {@link #SKIP} so {@link #putMapColumn}
   * leaves that entry out of the map.
   */
  private Object mapColumnValue(Result row, String name, @Nullable EntityImpl entity) {
    var aliasPresence = aliasPresenceByMapKey.get(name);
    if (aliasPresence != null) {
      var aliasEntity = resolveEntityFromColumn(row, aliasPresence.entityColumnAlias());
      // Row filtering rejects missing filtering entities before projection.
      if (aliasEntity == null) {
        return aliasPresence.omitOnAbsent() ? SKIP : null;
      }
      // project omit-on-absent needs hasProperty; select trusts the earlier filter decision.
      if (aliasPresence.omitOnAbsent()
          && !aliasEntity.hasProperty(aliasPresence.propertyKey())) {
        return SKIP;
      }
      return convertValue(aliasEntity.getProperty(aliasPresence.propertyKey()));
    }
    if (presenceKeySet.contains(name)) {
      if (entity == null || !entity.hasProperty(name)) {
        return SKIP;
      }
      var value = convertValue(entity.getProperty(name));
      // Native edge valueMap leaves values unwrapped; the wrap flag still marks valueMap vs
      // elementMap so endpoint insertion stays elementMap-only.
      if (shaping.wrapMapValuesInLists() && !Edge.class.isAssignableFrom(returnClass)) {
        return Collections.singletonList(value);
      }
      return value;
    }
    return convertMapColumn(name, row.getProperty(name));
  }

  /**
   * Converts a non-presence MAP column. Select labels often arrive as bare {@link RID}s and must
   * become TinkerPop vertices or edges; a column read as a record-identifier token must stay a RID.
   */
  private Object convertMapColumn(String columnName, Object raw) {
    if (raw instanceof Entity entity && entity.isEdge()) {
      return new YTDBEdgeImpl(armingGraph, entity.asEdge());
    }
    if (raw instanceof RID rid) {
      if (holdsRecordIdToken(columnName)) {
        return rid;
      }
      // Multi-label select over an edge as(...) alias: MATCH stores a RID, native emits an Edge.
      if (edgeMapKeySet.contains(columnName)) {
        return new YTDBEdgeImpl(armingGraph, rid);
      }
      return new YTDBVertexImpl(armingGraph, rid);
    }
    return convertValue(raw);
  }

  /**
   * Whether this emit column carries a record identifier the traversal asked for as a token rather
   * than an element the map should surface as a vertex. Two shapes ask for one: {@code elementMap},
   * whose {@code id} column is emitted under {@code T.id}, and {@code select(label).by(T.id)},
   * whose column is emitted under the select label. Native {@code by(T.id)} evaluates
   * {@code Element.id()}, which on this engine returns a {@link RID}, so wrapping it as a vertex
   * put an element in the map where portable Gremlin puts an id.
   */
  private boolean holdsRecordIdToken(String columnName) {
    return (shaping.elementMapTokens() && "id".equals(columnName))
        || recordIdMapKeySet.contains(columnName);
  }

  private Object mapKeyForColumn(String name) {
    if (shaping.elementMapTokens()) {
      // Aliases wired by GremlinProjectionAssembler.ELEMENT_MAP_KEY_ID / _LABEL.
      if ("id".equals(name)) {
        return org.apache.tinkerpop.gremlin.structure.T.id;
      }
      if ("label".equals(name)) {
        return org.apache.tinkerpop.gremlin.structure.T.label;
      }
    }
    return name;
  }

  /**
   * Emits a single property value. With {@code dropOnAbsent}, an absent boundary property drops the
   * row. Present-with-null still emits a {@code null} traverser. An absent nonproductive select key
   * drops the row. An absent productive select key emits {@code null}.
   */
  private Object projectSingleValue(Result row) {
    if (failsAliasPropertyPresence(row)) {
      return SKIP;
    }
    if (shaping.dropOnAbsent() && !shaping.presencePropertyKeys().isEmpty()) {
      var key = shaping.presencePropertyKeys().getFirst();
      var entity = resolveEntity(row);
      if (entity == null || !entity.hasProperty(key)) {
        return SKIP;
      }
      var value = convertValue(entity.getProperty(key));
      if (shaping.dropNullRows() && value == null) {
        return SKIP;
      }
      return value;
    }
    var value = primaryProjectedValue(row);
    if (shaping.dropNullRows() && value == null) {
      return SKIP;
    }
    return value;
  }

  /**
   * Returns {@code true} when an absent nonproductive select key requires a row drop. Productive
   * keys do not drop rows.
   */
  private boolean failsAliasPropertyPresence(Result row) {
    if (!shaping.dropOnAbsent() || shaping.aliasPropertyPresences().isEmpty()) {
      return false;
    }
    for (var presence : shaping.aliasPropertyPresences()) {
      if (!presence.dropOnAbsent()) {
        continue;
      }
      var entity = resolveEntityFromColumn(row, presence.entityColumnAlias());
      if (entity == null || !entity.hasProperty(presence.propertyKey())) {
        return true;
      }
    }
    return false;
  }

  /**
   * Emits a scalar aggregate cell. {@code dropNullRows} drops the empty-input null cell for {@code
   * sum}/{@code min}/{@code max}/{@code mean}; {@code count} keeps its {@code 0}.
   */
  private Object projectScalar(Result row) {
    var value = primaryProjectedValue(row);
    if (shaping.dropNullRows() && value == null) {
      return SKIP;
    }
    return convertValue(value);
  }

  /**
   * First non-boundary RETURN column value — used for {@code SINGLE_VALUE} / {@code SCALAR} when the
   * assembler did not pin presence keys (or as a fallback).
   */
  private Object primaryProjectedValue(Result row) {
    for (String name : row.getPropertyNames()) {
      if (!isStrippedMapColumn(name)) {
        return convertValue(row.getProperty(name));
      }
    }
    return null;
  }

  private EntityImpl resolveEntity(Result row) {
    return resolveEntityFromColumn(row, boundaryAlias);
  }

  /**
   * Resolves the entity held by {@code columnAlias}, MEMOIZED FOR THE CURRENT ROW.
   *
   * <p>Every caller resolves the same handful of aliases repeatedly within one row: the row-level
   * presence check walks one presence entry at a time and the map projection then re-reads the
   * same alias for the emitted column. The cache is cleared once per row in
   * {@link #projectOrSkip}, so it holds at most one entry per distinct entity column.
   *
   * <p>An absent or wrongly-typed column caches as {@code null} too, through
   * {@code containsKey}, because re-resolving a miss costs the same map and parent-chain walk as
   * re-resolving a hit.
   */
  private EntityImpl resolveEntityFromColumn(Result row, String columnAlias) {
    if (rowEntityCache.containsKey(columnAlias)) {
      return rowEntityCache.get(columnAlias);
    }
    entityColumnResolutions++;
    var entity = row.getEntity(columnAlias);
    var resolved = entity instanceof EntityImpl entityImpl ? entityImpl : null;
    rowEntityCache.put(columnAlias, resolved);
    return resolved;
  }

  /**
   * Entity-column resolutions this step has performed since it was armed, EXPOSED FOR TESTING.
   *
   * <p>The per-row memoization above has no other observable effect: the rows, their order and
   * their values are identical with and without it. This counter is the only way a test can tell
   * that a six-column projection stopped resolving one alias twelve times.
   */
  public long entityColumnResolutions() {
    return entityColumnResolutions;
  }

  /**
   * Converts MATCH cell values into TinkerPop-facing payloads: a vertex entity becomes a {@link
   * YTDBVertexImpl} and an edge entity a {@link YTDBEdgeImpl}, nested lists are mapped recursively,
   * and RIDs stay as id objects.
   *
   * <p>Both graph kinds are wrapped because a link-typed property is a graph element on the native
   * side too. {@code YTDBPropertyImpl} wraps whatever {@code value()} returns, so native
   * {@code select("a").by(linkKey)} and {@code values(linkKey)} hand back a {@link YTDBEdgeImpl}
   * for an edge link. Returning the loaded entity instead put an internal record across the
   * TinkerPop boundary, where every other value on this path is a TinkerPop type. A non-graph
   * entity is still returned as it is, which is what the native wrapper does with one too.
   */
  private Object convertValue(Object value) {
    if (value == null) {
      return null;
    }
    if (value instanceof Vertex) {
      return value;
    }
    if (value instanceof com.jetbrains.youtrackdb.internal.core.db.record.record.Vertex ytdbVertex) {
      return new YTDBVertexImpl(armingGraph, ytdbVertex);
    }
    if (value instanceof Entity entity) {
      if (entity.isVertex()) {
        return new YTDBVertexImpl(armingGraph, entity.asVertex());
      }
      if (entity.isEdge()) {
        return new YTDBEdgeImpl(armingGraph, entity.asEdge());
      }
      return entity;
    }
    if (value instanceof List<?> list) {
      var out = new ArrayList<>(list.size());
      for (Object item : list) {
        out.add(convertValue(item));
      }
      return out;
    }
    return value;
  }

  /**
   * Group VALUE conversion for bare {@code group()} / {@code group().by(k)}: {@code list(alias)}
   * collects the grouped elements as a list of RIDs, so wrap each as a {@link YTDBVertexImpl} to
   * match native (whose group values are a list of Vertex). Count values ({@code groupCount} /
   * {@code by(__.count())}) are numbers and pass through {@link #convertValue} unchanged. Kept
   * separate from {@link #convertValue} so a link-typed {@code values(k)} / {@code valueMap(k)}
   * property (a legitimate RID) is not silently reinterpreted as a vertex.
   */
  private Object convertGroupValue(Object value) {
    if (value instanceof RID rid) {
      return new YTDBVertexImpl(armingGraph, rid);
    }
    if (value instanceof List<?> list) {
      var out = new ArrayList<>(list.size());
      for (Object item : list) {
        out.add(convertGroupValue(item));
      }
      return out;
    }
    return convertValue(value);
  }

  /**
   * Projects the matched element bound to {@link #boundaryAlias}, dispatching on {@link
   * #returnClass}: a vertex-producing prefix ({@code g.V()}, {@code .out(...)}) emits a TinkerPop
   * {@link Vertex}; an edge-producing prefix ({@code .outE(...).as(e).select(e)}, boundary pinned
   * via {@code markEdgeAlias}) emits a {@link Edge}.
   *
   * <p>Package-private so unit tests can exercise projection directly.
   */
  Object projectElement(Result row, YTDBGraphInternal graph) {
    if (Vertex.class.isAssignableFrom(returnClass)) {
      return projectVertex(row, graph);
    }
    if (Edge.class.isAssignableFrom(returnClass)) {
      return projectEdge(row, graph);
    }
    throw new IllegalStateException(
        "Boundary return class must be a Vertex or Edge subtype, but was "
            + returnClass.getName() + ".");
  }

  private Edge projectEdge(Result row, YTDBGraphInternal graph) {
    // Keep identifier-only edges lazy. Only eligible MATCH evidence takes typed access here.
    if (row instanceof ResultInternal result) {
      var retained = result.getMatchedRecord(boundaryAlias);
      if (retained != null && retained.reusableIn(row
          .getBoundedToSession()) instanceof com.jetbrains.youtrackdb.internal.core.db.record.record.Edge) {
        return new YTDBEdgeImpl(graph, row.getEdge(boundaryAlias));
      }
    }
    var raw = row.getProperty(boundaryAlias);
    if (raw instanceof Entity entity && entity.isEdge()) {
      return new YTDBEdgeImpl(graph, entity.asEdge());
    }
    if (raw instanceof RID rid) {
      if (mixed && shaping.rowDedupAlias() == null) {
        var schemaClass = collectionClass(rid, planContext());
        if (schemaClass == null || !schemaClass.isEdgeType()) {
          throw wrongMixedElement();
        }
      }
      return new YTDBEdgeImpl(graph, rid);
    }
    return null;
  }

  private Result validateMixedDedupRow(Result row, CommandContext context) {
    // Check the element before the filter can discard it. Do not resolve a duplicate record.
    Object raw = row.getProperty(boundaryAlias);
    boolean edge = Edge.class.isAssignableFrom(returnClass);
    boolean valid = switch (raw) {
      case Entity entity -> edge ? entity.isEdge() : entity.isVertex();
      case RID rid -> {
        var schemaClass = collectionClass(rid, context);
        yield schemaClass != null && (edge ? schemaClass.isEdgeType() : schemaClass.isVertexType());
      }
      case null, default -> false;
    };
    if (!valid || !returnClass.isAssignableFrom(edge ? YTDBEdgeImpl.class : YTDBVertexImpl.class)) {
      throw wrongMixedElement();
    }
    return row;
  }

  private static @Nullable SchemaClass collectionClass(RID rid, CommandContext context) {
    var session = (DatabaseSessionEmbedded) context.getDatabaseSession();
    var schema = session.getMetadata().getImmutableSchemaSnapshot();
    return schema == null ? null : schema.getClassByCollectionId(rid.getCollectionId());
  }

  private static IllegalStateException wrongMixedElement() {
    return new IllegalStateException("Mixed MATCH row lacks the expected element");
  }

  /**
   * Extracts the matched vertex from {@code row} under {@link #boundaryAlias} and wraps it as a
   * TinkerPop {@link Vertex}. Returns {@code null} when the row does not bind the alias to a vertex
   * (e.g. an optional node that did not match) — downstream native steps treat a null payload as
   * "absent", the same as any other null.
   */
  private Vertex projectVertex(Result row, YTDBGraphInternal graph) {
    var rawVertex = row.getVertex(boundaryAlias);
    if (rawVertex == null) {
      return null;
    }
    return new YTDBVertexImpl(graph, rawVertex);
  }

  // ---- Plan-seam hooks ----
  //
  // The single-vs-N-plan orchestration lives in the concrete subclass: it decides which plan
  // supplies the stream, how the plan is rewound between passes, and how the plan(s) are closed.
  // The lifecycle primitives above drive one live stream at a time through these four hooks.

  /**
   * The command context the current arming's stream iterates against and is closed against. For the
   * single-plan form this is the plan's context; a multi-plan form returns the context of the plan
   * whose stream is currently live.
   */
  protected abstract CommandContext planContext();

  /**
   * Rewinds the plan's step chain before a re-run. Called by {@link #openArming()} only when the
   * step is REARMED — a plan that already ran in a prior pass must be reset before it can execute
   * again; a first open has nothing to rewind.
   */
  protected abstract void rewindPlan(CommandContext ctx);

  /**
   * Replaces the plan this step holds with a fresh {@link
   * com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan#copy copy} of it, for
   * a re-arm after the previous pass closed the plan. Called by {@link #openArming()} only when the
   * step is REARMED_AFTER_CLOSE, and before {@link #planContext()} is read for that arming.
   *
   * <p><b>Why a copy rather than a rewind.</b> {@code AbstractExecutionStep} guards {@code close()}
   * with a private sticky flag and {@code ExecutionStepInternal.reset()} defaults to a no-op that
   * does not clear it, so {@code SelectExecutionPlan.reset(ctx)} cannot revive a closed chain. A
   * rewind-and-restart of a closed plan would run a dead step chain: the visible symptom is an empty
   * result, and the invisible one is leaked cursors. Copying rebuilds the chain from unstarted steps
   * instead.
   *
   * <p><b>Context derivation, and why it is not {@code clone()}'s.</b> Implementations copy against
   * the closed plan's OWN context rather than minting a fresh child context parented to it, which is
   * what {@code clone()} does. The two situations differ in what they must protect against.
   * {@code clone()} isolates two step instances that execute <em>concurrently</em> off one set of
   * unsynchronised per-run maps, and it can afford a child context because it runs against a
   * build-time context no pass has touched. A re-arm has one live plan at a time on one instance,
   * so there is nothing to isolate from — and by then a completed pass has seeded exactly the
   * per-run context state that {@code MultiPlanMatchStep.clone()}'s isolation assert rejects, so
   * reusing that recipe here would fire the assert under {@code -ea}. Reusing the plan's own context
   * also keeps the two re-arm paths differing in one thing only, the plan object: the REARMED path
   * rewinds in place against this same context.
   */
  protected abstract void replaceClosedPlanWithCopy();

  /**
   * Starts the plan and returns its {@link ExecutionStream}. Called by {@link #openArming()} after
   * the session rebind and any rewind; the base wraps the call so a partial start that already
   * claimed cursors is released via {@link #closePlan()} before the failure propagates.
   */
  protected abstract ExecutionStream startPlanStream();

  /**
   * Closes the underlying plan (or, for a multi-plan form, every plan it owns). Called on the
   * terminal paths — an iteration failure, a partial-start failure, and {@link #close()}.
   */
  protected abstract void closePlan();

  /** Describes the live execution without starting or closing a cached template. */
  protected abstract String executionDescription();
}
