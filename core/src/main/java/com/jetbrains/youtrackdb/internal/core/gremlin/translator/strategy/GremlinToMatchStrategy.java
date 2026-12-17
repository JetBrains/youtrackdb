package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.common.log.LogManager;
import com.jetbrains.youtrackdb.internal.core.command.BasicCommandContext;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraph;
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraphEmbedded;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.AbstractMatchPlanStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.FoldListShapingOp;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.MultiPlanMatchStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.YTDBMatchPlanStep;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.YTDBStrategyUtil;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.optimization.YTDBGraphCountStrategy;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.optimization.YTDBGraphMatchStepStrategy;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.optimization.YTDBGraphStepStrategy;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.optimization.YTDBOrderCollationStrategy;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.optimization.YTDBOrderNullsStrategy;
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.strategy.optimization.YTDBStandardOrderSemanticsStrategy;
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaShared.ViewIdentity;
import com.jetbrains.youtrackdb.internal.core.sql.ResolvedOrderByNullsPlacement;
import com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan;
import com.jetbrains.youtrackdb.internal.core.sql.executor.NativeStartEvidence;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.FixedEndPlanningException;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.MatchExecutionPlanner;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.MatchPlanInputs;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.PlainPlanDecision;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.PlainPlanDecision.Reason;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.PlainPlanDecision.StartKind;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.RuntimeRidStartPlanningException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import javax.annotation.Nullable;
import org.apache.tinkerpop.gremlin.process.traversal.Step;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.TraversalStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.step.TraversalParent;
import org.apache.tinkerpop.gremlin.process.traversal.step.branch.UnionStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.map.GraphStep;
import org.apache.tinkerpop.gremlin.process.traversal.step.util.EmptyStep;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.AbstractTraversalStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.decoration.OptionsStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.verification.LambdaRestrictionStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.util.DefaultTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.util.DefaultTraversal.PartialAccess;
import org.apache.tinkerpop.gremlin.process.traversal.util.TraversalHelper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Provider-optimization strategy that rewrites a fully-recognized Gremlin traversal into a
 * YouTrackDB MATCH execution plan and replaces the traversal's entire step list with a single
 * {@link YTDBMatchPlanStep} boundary. Full translation is all-or-nothing. Only an ordered
 * generated local vertex root can continue after a capability decline to consider a MATCH prefix.
 * An installed prefix retains its native suffix. Otherwise the native TinkerPop pipeline handles
 * the decline. Plain plans use native execution on both cold and warm calls.
 *
 * <h2>Translation and routing</h2>
 *
 * <p>The whole-traversal walk is delegated to {@link GremlinToMatchTranslator#translate},
 * which drives the shared {@code GremlinStepWalker} + {@code StepRecogniser} registry.
 * An unrecognized step declines the whole traversal. A recognized single plan is classified with
 * its boundary before mutation. A plain decision keeps the native traversal. Every other decision
 * keeps MATCH. Multi-plan translations keep MATCH. The translation cache retains the immutable
 * decision with the plan, so a warm call requires no new walk, build or classification.
 * The throw-safety net preserves native execution when translation fails. Two deliberate throws
 * reach the caller, as does a failed native restoration. The first is a
 * {@link ReservedAliasException} for a prohibited user alias in the reserved {@code $} namespace. The second is a {@link ContradictoryOrderSemanticsException}
 * for incompatible order-mode instructions. The net re-throws both rather than degrading them
 * (see "Throw-safety net").
 *
 * <h2>Gating cascade</h2>
 *
 * The strategy declines (returns without mutating the traversal) when any of the following is
 * true. Roots and children without evidence capture cache generation, eligibility and timeout,
 * then resolve settings before safety and the early gates below. Children with stored evidence
 * check safety and early gates before capture and settings. Each continuing application resolves
 * settings once and reuses them for extraction and planning:
 *
 * <ol>
 *   <li><b>No YouTrackDB session / kill switch.</b> The traversal has no attached {@link
 *       YTDBGraph} (e.g. an anonymous {@code __.V()} detached traversal, or a non-YTDB graph),
 *       the session exposes no {@code ContextConfiguration} (its {@code getConfiguration()} is
 *       {@code @Nullable}), or {@link
 *       GlobalConfiguration#QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED} is {@code false} for the
 *       traversal's session. Reading the flag per-session gives operators a runtime kill-switch
 *       without a redeploy; an unresolvable configuration declines rather than throwing.</li>
 *   <li><b>Safety admission.</b> After deliberate option checks, the root inspects the whole
 *       query once and stores an immutable result. Writes, query side effects, user functions,
 *       unknown behavior and name conflicts keep the query and its descendants native. Children
 *       read the stored root result without rescanning. Missing evidence refuses child translation.
 *       Inherited ONE_BULK also keeps children native.</li>
 *   <li><b>Non-graph / non-vertex start.</b> The first step is not a vertex-emitting
 *       {@link GraphStep}, or it is an edge start ({@code g.E()}). The start-shape gate is O(1),
 *       but the root safety walk has already inspected the whole query. The check uses the plain
 *       TinkerPop {@link GraphStep}, because {@code YTDBGraphStepStrategy} runs afterwards and
 *       produces {@code YTDBGraphStep}. The translator therefore sees the plain step class.
 *       Edge starts remain unsupported.</li>
 *   <li><b>Per-traversal veto.</b> {@link RepeatDeclineStrategy#isVetoed} answers true, because
 *       {@link RepeatDeclineStrategy} marked the traversal at decoration time — it marks every
 *       traversal whose subtree was written with {@code repeat(...)}. The marker is how a decision
 *       taken before {@code RepeatUnrollStrategy} flattened the repeat survives into this pass; see
 *       that class for why the decline cannot be made here, and for why the marker is carried on
 *       the traversal's strategies <em>reference</em> without altering the list it points at.</li>
 *   <li><b>Idempotency.</b> The traversal already contains a boundary step ({@link
 *       AbstractMatchPlanStep}, either the single-plan {@link YTDBMatchPlanStep} or any other
 *       concrete boundary form) anywhere in its step list. A traversal's strategy chain can be
 *       applied more than once
 *       (clone-for-reuse, test-harness re-application, lazy first-iteration apply); leaving an
 *       already-translated traversal alone keeps rewriting deterministic and avoids discarding
 *       a built plan.</li>
 *   <li><b>No translation.</b> {@link GremlinToMatchTranslator#translate} returns {@code null}
 *       — no whole-traversal translation is available because the walker declined a step.
 *       Replacing zero steps would be a no-op, so the strategy returns.</li>
 * </ol>
 *
 * <h2>Throw-safety net</h2>
 *
 * {@code apply} runs inside {@code traversal.applyStrategies()} on every Gremlin traversal
 * compilation. YTDB registers the strategy globally for all its graph traversals. Its outer
 * {@code try} catches ordinary {@link RuntimeException} failures during translation preparation
 * and installation. Walking and plan building finish before step-list mutation (see
 * {@link #applyTranslation}). A failure before mutation leaves the native steps untouched and
 * permits native fallback. An installation failure permits fallback only after verified
 * restoration of the native traversal.
 *
 * <p>The net makes two deliberate exceptions. A {@link ReservedAliasException} is thrown by the
 * walker's reserved-prefix pre-flight when a user {@code as(...)} label sits in the reserved {@code
 * $} namespace and rejects prohibited input rather than reporting a translator failure.
 *
 * <p>A {@link ContradictoryOrderSemanticsException} rejects a per-traversal request that combines
 * {@code orderIncludesMissingKey=true} with {@code StandardOrderSemanticsStrategy}. The {@code
 * catch} re-throws both exceptions before the {@link RuntimeException} clause.
 *
 * <p>Native execution
 * would otherwise accept the reserved alias. The native fallback invokes the same order-mode
 * resolver, so it does not avoid the contradictory-order exception. Degrading either exception to
 * a decline would therefore hide a user error.
 *
 * <p>For built-in traversals, a recoverable installation {@link RuntimeException} triggers bounded
 * restoration. Restoration rebuilds the original step sequence and verifies step identity,
 * traversal ownership and previous and next links. Step ids may change. Successful verification
 * permits native fallback.
 *
 * <p>If restoration fails, the strategy throws the original installation failure instead of
 * falling back. The restoration failure stays secondary, including when it
 * is an {@link Error}. The original failure retains it as suppressed when suppression is enabled
 * and the two failures are distinct. Terminal failure does not depend on suppression.
 *
 * <p>The outer catch does not catch {@link Error}, including {@link AssertionError}. An error
 * during walking, plan building or the initial installation attempt propagates without native
 * fallback. Assertion failures must surface under {@code -ea}, not become silent declines.
 * Fatal errors and repeatedly throwing custom mutation methods carry no restoration promise.
 * The strategy never permits native fallback on an unverified traversal after installation fails.
 *
 * <h2>Strategy ordering</h2>
 *
 * The strategy declares <b>empty</b> {@link #applyPrior()} and {@link #applyPost()}. Ordering
 * relative to the three half-measure strategies is established the canonical TinkerPop way:
 * each half-measure strategy lists {@code GremlinToMatchStrategy} in its <em>own</em> {@code
 * applyPrior()}, so TinkerPop's topological sort runs this strategy first and the
 * half-measures become the decline fallback. Those half-measure {@code applyPrior()} edits and
 * the registration into the optimization chain are in place — see {@code YTDBGraphImplAbstract}
 * and each half-measure strategy's {@code applyPrior()}; this strategy only declares its own
 * (empty) ordering constraints.
 *
 * <h2>Plan caching</h2>
 *
 * Cache-eligible walks build through {@link GremlinPlanCache}, keyed by {@link
 * GremlinPlanFingerprint} on the post-walk {@link MatchPlanInputs}. A second map, keyed by
 * {@link GremlinStepWalker#extractShape} (the production recognisers' {@code contributeShape}
 * tokens plus this invocation's {@code ?} bindings), stores {@link GremlinTranslationTemplate}:
 * a hit skips the walker entirely (splice from the stored template, or return immediately on a
 * cached decline). An extraction that cannot prove completeness never reads or writes that map.
 * Successful literal RID plans bypass both caches. Approved root walks bind a runtime RID start
 * and may use both caches. An approved link filter binds its target and may also use both caches.
 * Declined RID walks may still cache their structural decline.
 * RID-free union siblings retain independent physical reuse. Schema transactions bypass both maps.
 * Generated type guards can be shared because the keys distinguish literal comparability blocks.
 * Per-walk predicate values bind as positional parameters and are installed on the boundary step
 * at execution time. Physical and translation entries retain the generation captured before
 * shape extraction or walking. Invalidation advances that generation before clearing both maps.
 * A late stale publication cannot hit or replace a newer entry. Cache-backed single-plan steps
 * copy the stored template on first open rather than during {@code apply}.
 *
 * <h2>Translation telemetry</h2>
 *
 * Outcomes that reach a translation attempt feed {@link GremlinTranslationMetrics} on the
 * database {@code SharedContext}: successes, declines (unsupported shape, edge / non-vertex start,
 * repeat veto, safety refusal or cached decline), rule-native choices, and unexpected errors. Each recording
 * also updates the matching {@link com.jetbrains.youtrackdb.internal.common.profiler.metrics.CoreMetrics}
 * success / decline / error / rule-native {@code Ratio} metrics with the same attempts denominator. Declined shapes are retained (bounded) so operators can
 * ask which step shapes or safety reasons dominate. Kill-switch / missing session and idempotent
 * re-applies (boundary already present) are not attempts — those are not coverage failures.
 *
 * <h2>Testability</h2>
 *
 * The translator and plan builder are injected as the {@link TraversalTranslator} and {@link
 * MatchPlanBuilder} seams through package-private constructors, so unit tests can drive the
 * post-gate splice path with a fixture {@link GremlinToMatchTranslator.TranslationResult} (and
 * can supply a throwing fixture to exercise the throw-safety net) without wiring a real walker.
 * Production code uses {@link #instance()}, which wires the production facade.
 */
public final class GremlinToMatchStrategy
    extends AbstractTraversalStrategy<TraversalStrategy.ProviderOptimizationStrategy>
    implements TraversalStrategy.ProviderOptimizationStrategy {

  private static final Logger LOGGER = LoggerFactory.getLogger(GremlinToMatchStrategy.class);

  // Package-private injection seam. Production always uses the planning-only builder.
  NativeStartProver nativeStartProof = NativeStartProof::prove;

  @FunctionalInterface
  interface NativeStartProver {
    NativeStartEvidence prove(
        Traversal.Admin<?, ?> traversal, DatabaseSessionEmbedded session);
  }

  // Test-only control. Production never sets it. Thread confinement keeps parallel tests isolated.
  static final ThreadLocal<Boolean> FORCE_MATCH_FOR_TESTS = new ThreadLocal<>();

  /**
   * Empty prior/post set. Ordering is expressed by the half-measure strategies naming this
   * class in their own {@code applyPrior()}, not by this strategy naming them; see the
   * class Javadoc "Strategy ordering" section. The reference to the half-measure classes is
   * kept alive through the Javadoc {@code @link}s below so the ordering contract stays
   * discoverable from here even though the sets are empty.
   *
   * @see YTDBGraphStepStrategy
   * @see YTDBGraphCountStrategy
   * @see YTDBGraphMatchStepStrategy
   */
  private static final Set<Class<? extends ProviderOptimizationStrategy>> NO_ORDERING =
      Set.of();

  /**
   * The production translator. Written as a named implementation rather than a method reference so
   * it can carry the resolved-setting overload, which is what keeps the shape key and the plan on
   * one reading of the order mode.
   */
  private static final TraversalTranslator PRODUCTION_TRANSLATOR = new TraversalTranslator() {
    @Nullable @Override
    public GremlinToMatchTranslator.TranslationResult translate(
        Traversal.Admin<?, ?> traversal, @Nullable Boolean missing,
        ResolvedOrderByNullsPlacement nulls, @Nullable Boolean polymorphic,
        TranslationEnvironment environment,
        @Nullable RuntimeRidStartEligibility.EligibleStart runtimeStart,
        @Nullable GremlinShapeEncoder.LinkTarget linkTarget) {
      return GremlinStepWalker.production().walk(traversal, GremlinStepWalker.NO_CHILD_SCOPE,
          missing, nulls, polymorphic, true, runtimeStart, environment, linkTarget);
    }

    @Nullable @Override
    public GremlinToMatchTranslator.TranslationResult translate(
        Traversal.Admin<?, ?> traversal, @Nullable Boolean orderIncludesMissingKey,
        ResolvedOrderByNullsPlacement nulls, @Nullable Boolean polymorphic,
        TranslationEnvironment environment) {
      return GremlinStepWalker.production().walk(traversal, GremlinStepWalker.NO_CHILD_SCOPE,
          orderIncludesMissingKey, nulls, polymorphic, environment);
    }

    @Nullable @Override
    public GremlinToMatchTranslator.TranslationResult translate(Traversal.Admin<?, ?> traversal) {
      return GremlinToMatchTranslator.translate(traversal);
    }

    @Nullable @Override
    public GremlinToMatchTranslator.TranslationResult translate(
        Traversal.Admin<?, ?> traversal, @Nullable Boolean orderIncludesMissingKey) {
      return GremlinToMatchTranslator.translate(traversal, orderIncludesMissingKey);
    }

    @Nullable @Override
    public GremlinToMatchTranslator.TranslationResult translate(
        Traversal.Admin<?, ?> traversal,
        @Nullable Boolean orderIncludesMissingKey,
        ResolvedOrderByNullsPlacement orderByNullsPlacements) {
      return GremlinToMatchTranslator.translate(
          traversal, orderIncludesMissingKey, orderByNullsPlacements);
    }

    @Nullable @Override
    public GremlinToMatchTranslator.TranslationResult translate(
        Traversal.Admin<?, ?> traversal,
        @Nullable Boolean orderIncludesMissingKey,
        ResolvedOrderByNullsPlacement orderByNullsPlacements,
        @Nullable Boolean polymorphic) {
      return GremlinToMatchTranslator.translate(
          traversal, orderIncludesMissingKey, orderByNullsPlacements, polymorphic);
    }

    @Nullable @Override
    public GremlinToMatchTranslator.TranslationResult translate(
        Traversal.Admin<?, ?> traversal,
        @Nullable Boolean orderIncludesMissingKey,
        ResolvedOrderByNullsPlacement orderByNullsPlacements,
        @Nullable Boolean polymorphic,
        @Nullable RuntimeRidStartEligibility.EligibleStart runtimeRidStart) {
      return GremlinToMatchTranslator.translate(traversal, orderIncludesMissingKey,
          orderByNullsPlacements, polymorphic, runtimeRidStart);
    }
  };

  private static final MatchPlanBuilder PRODUCTION_PLAN_BUILDER =
      GremlinToMatchStrategy::buildPlanEntry;

  private static final GremlinToMatchStrategy INSTANCE =
      new GremlinToMatchStrategy(PRODUCTION_TRANSLATOR, PRODUCTION_PLAN_BUILDER, true);

  private final TraversalTranslator translator;

  private final MatchPlanBuilder planBuilder;

  /**
   * When {@code true}, {@link #applyOrDecline} reads and writes {@link GremlinPlanCache}'s
   * translation map. Production {@link #instance()} enables it; test constructors leave it off so
   * a fixture translator is never skipped by a cached production walk.
   */
  private final boolean populateTranslationCache;

  private final java.util.function.Consumer<String> agreementFailure;
  @Nullable private final Runnable beforeTranslationPublication;

  /**
   * Package-private — tests construct a strategy with a fixture translator (and the production
   * plan builder). Production code goes through {@link #instance()}.
   */
  GremlinToMatchStrategy(TraversalTranslator translator) {
    this(translator, PRODUCTION_PLAN_BUILDER, false);
  }

  /**
   * Package-private — tests inject both a fixture translator and a fixture plan builder so the
   * splice path ({@link #applyTranslation}) can be exercised with a stub plan, without
   * standing up the real {@link MatchExecutionPlanner}. Production code goes through {@link
   * #instance()}, which wires the production translator and the production plan builder.
   */
  GremlinToMatchStrategy(TraversalTranslator translator, MatchPlanBuilder planBuilder) {
    this(translator, planBuilder, false);
  }

  // Package-private for tests that count real walks rather than shape-key lookup hits.
  GremlinToMatchStrategy(
      TraversalTranslator translator,
      MatchPlanBuilder planBuilder,
      boolean populateTranslationCache) {
    this(translator, planBuilder, populateTranslationCache,
        GremlinToMatchStrategy::assertAgreement);
  }

  // Fault-injection tests observe refusal and exercise the production fallback in the same call.
  GremlinToMatchStrategy(TraversalTranslator translator, MatchPlanBuilder planBuilder,
      boolean populateTranslationCache, java.util.function.Consumer<String> agreementFailure) {
    this(translator, planBuilder, populateTranslationCache, agreementFailure, null);
  }

  /** Test-only agreement and publication seams. Publication runs after agreement succeeds. */
  GremlinToMatchStrategy(TraversalTranslator translator, MatchPlanBuilder planBuilder,
      boolean populateTranslationCache, java.util.function.Consumer<String> agreementFailure,
      @Nullable Runnable beforeTranslationPublication) {
    this.beforeTranslationPublication = beforeTranslationPublication;
    this.translator = translator;
    this.planBuilder = planBuilder;
    this.populateTranslationCache = populateTranslationCache;
    this.agreementFailure = agreementFailure;
  }

  static void assertAgreement(String reason) {
    assertAgreement(reason, true);
  }

  /** Test seam bypasses only the assertion, not the production warning. */
  static void assertAgreement(String reason, boolean assertEnabled) {
    // Reasons are fixed structural descriptions. Never log bindings or predicate values.
    LOGGER.warn("Gremlin translation agreement failed");
    if (assertEnabled) {
      assert false : reason;
    }
  }

  private void reportAgreementFailure(String reason, DatabaseSessionEmbedded session) {
    GremlinTranslationMetrics.of(session).recordError(null);
    agreementFailure.accept(reason);
  }

  /** Singleton accessor — the strategy is stateless and cheap to share. */
  public static GremlinToMatchStrategy instance() {
    return INSTANCE;
  }

  // Package-private seam observes extraction through the whole strategy application.
  java.util.function.Consumer<GremlinShapeExtractor.Extraction> extractionObserver;

  // Test-only seam to change the schema view after a valid list template lookup.
  volatile Runnable afterListTranslationLookup;

  // Install these probes on isolated test strategies only.
  Runnable beforeRootUnionWalk;
  java.util.function.Consumer<GremlinTranslationTemplate.RootRidUnion> afterRootUnionCopy;

  /** Production components with translation-map routing selected by an isolated test source. */
  static GremlinToMatchStrategy withTranslationCache(boolean enabled) {
    return new GremlinToMatchStrategy(PRODUCTION_TRANSLATOR, PRODUCTION_PLAN_BUILDER, enabled);
  }

  /** Fixture arming. The provider callback is private to the concrete traversal binding. */
  static final class InactivePartial {

    static void bind(DefaultTraversal<?, ?> root, GremlinToMatchStrategy provider,
        Consumer<Traversal.Admin<?, ?>> partial) {
      PartialAccess.enablePartialPreparation(root, provider, traversal -> {
        if (traversal != root) {
          throw new IllegalStateException("Ordered provider invoked for a different root");
        }
        provider.apply(traversal, partial, false);
      });
    }
  }

  /** Bind only before the fresh generated start escapes. */
  public static void bindGeneratedVertexRoot(DefaultTraversal<?, ?> root, YTDBGraphEmbedded graph) {
    PartialAccess.bindGeneratedRoot(root, INSTANCE,
        traversal -> INSTANCE.apply(traversal, null, true), graph::checkVertexResetSettings,
        traversal -> needsOrderedPreparation(traversal));
  }

  @Override
  public void apply(Traversal.Admin<?, ?> traversal) {
    apply(traversal, null, false);
  }

  private void apply(Traversal.Admin<?, ?> traversal,
      @Nullable Consumer<Traversal.Admin<?, ?>> partial, boolean orderedRoot) {
    // Throw-safety net: the whole body runs on every Gremlin compilation and the strategy is
    // registered globally, so any recognizer/planner RuntimeException here must degrade to a
    // decline (leave the native step list untouched), never abort compilation. The catch is
    // narrowed to RuntimeException so Error and AssertionError are NOT caught — they propagate,
    // surfacing JVM errors and -ea invariant violations instead of masking them (see the class
    // Javadoc "Throw-safety net"). The mutation in applyTranslation runs only after the walk and
    // the plan build both succeed. Installation failures permit fallback only after restoration.
    PrivateCandidatePreparation.Prepared candidate = null;
    try {
      try {
        candidate = applyOrDecline(traversal, orderedRoot);
      } catch (RuntimeRidStartPlanningException refusal) {
        // No values or exception text: a refusal is expected, not a translator error.
        LOGGER
            .debug("Gremlin runtime RID start refused. Retrying once with literal uncached input.");
        retryLiteral(traversal);
      }
    } catch (FixedEndPlanningException refusal) {
      var session = YTDBStrategyUtil.resolveYtdbSession(traversal);
      if (session != null) {
        GremlinTranslationMetrics.of(session).recordDeclineTraversal(traversal);
      }
    } catch (ReservedAliasException | ContradictoryOrderSemanticsException e) {
      // Deliberate input rejections must reach the caller instead of becoming native declines.
      throw e;
    } catch (NativeRestorationFailure failure) {
      // Control flow must not depend on whether the original exception enables suppression.
      throw failure.primary;
    } catch (PartialPreparationFailure failure) {
      throw failure.primary;
    } catch (RuntimeException e) {
      // Swallow every other unchecked exception deliberately: translation is a best-effort
      // optimization. A recognizer/planner failure declines to the native pipeline, which handles the
      // traversal correctly. Rethrowing would break every Gremlin query, recognized or not. Error and
      // AssertionError are not RuntimeExceptions, so they are intentionally not caught here — a
      // JVM Error or an -ea invariant violation must surface loudly, never degrade to a silent
      // decline.
      declineOnThrow(traversal, e);
      recordTranslationError(traversal);
      return;
    }
    if (candidate != null) {
      try (var owned = candidate) {
        if (owned.reason() == PrivatePrefixDiscovery.Reason.SELECTED) {
          MixedMatchInstallation.install(traversal, owned);
        } else if (owned.reason() == PrivatePrefixDiscovery.Reason.PLAN_BUILD_FAILURE) {
          // The full decline is already counted. This records only the distinct plan-build
          // refusal, with a fixed reason and no failure text or second attempt.
          var session = YTDBStrategyUtil.resolveYtdbSession(traversal);
          if (session != null) {
            LOGGER.debug("Gremlin partial prefix declined: {}",
                GremlinTranslationMetrics.PARTIAL_PREFIX_PLAN_BUILD_REASON);
            GremlinTranslationMetrics.of(session).recordPartialPrefixPlanBuildRefusal();
          }
        }
      } catch (java.util.NoSuchElementException failure) {
        // The public iterator treats this exception as normal exhaustion.
        throw new IllegalStateException("Partial MATCH preparation failed", failure);
      }
    }
    // Only the authorized ordered callback may continue after a normal full decline.
    // Direct calls have no callback, and full translation errors never reach this check.
    // Keep installer failures outside the full translator's catch so preparation can fail closed.
    if (partial != null && !(traversal.getStartStep() instanceof AbstractMatchPlanStep<?, ?>)) {
      partial.accept(traversal);
    }
  }

  private static final PrivateCandidatePreparation PARTIAL_PREPARATION =
      new PrivateCandidatePreparation(new PrivatePrefixDiscovery());

  /** Preserve the partial preparation failure outside the full translation safety net. */
  private static final class PartialPreparationFailure extends RuntimeException {
    private final RuntimeException primary;

    PartialPreparationFailure(RuntimeException primary) {
      super(primary);
      this.primary = primary;
    }
  }

  private static boolean partialEnabled(DatabaseSessionEmbedded session) {
    return session.getConfiguration().getValueAsBoolean(
        GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_PARTIAL_ENABLED);
  }

  /**
   * The partial preparation loop is only needed when a prefix may be cut. Ineligible tails use
   * the ordinary strategy loop. The strategy itself still encodes a fully recognised shape on
   * the ordinary path until a full translation declines.
   */
  static boolean needsOrderedPreparation(Traversal.Admin<?, ?> traversal) {
    try {
      if (!orderedShape(traversal)) {
        return false;
      }
      var session = YTDBStrategyUtil.resolveYtdbSession(traversal);
      if (session == null) {
        return false;
      }
      if (partialEnabled(session)) {
        return true;
      }
      // Partial is off. The ordered callback is still required so an unrecognised tail
      // returns before the ordinary encoder. A fully recognised shape does not need it.
      return earlyGate(traversal, session, false) == EarlyGate.UNSUPPORTED
          || unsupportedAnywhere(traversal)
          || PlanlessNativeDecisions.needsOrdered(session, traversal);
    } catch (RuntimeException failure) {
      return false;
    }
  }

  /** Structural eligibility for one ordered cut. Safety bulk is checked after admission. */
  private static boolean orderedShape(Traversal.Admin<?, ?> traversal) {
    if (!traversal.isRoot() || traversal.getSteps().size() <= 1) {
      return false;
    }
    if (!(traversal.getStartStep() instanceof GraphStep<?, ?> start)
        || start.getIds().length != 0) {
      return false;
    }
    if (!SuffixAdmission.KINDS.containsKey(traversal.getSteps().getLast().getClass())) {
      return false;
    }
    return !PartialSourceState.repeat(traversal) && !PartialSourceState.configured(traversal);
  }

  /** True when this traversal or one of its children has a step the full translator cannot accept. */
  private static boolean unsupportedAnywhere(Traversal.Admin<?, ?> traversal) {
    for (var step : traversal.getSteps()) {
      if (!RootStepAdmission.admits(step)) {
        return true;
      }
      if (step instanceof TraversalParent parent) {
        for (var child : parent.getLocalChildren()) {
          if (unsupportedAnywhere(child)) {
            return true;
          }
        }
        for (var child : parent.getGlobalChildren()) {
          if (unsupportedAnywhere(child)) {
            return true;
          }
        }
      }
    }
    return false;
  }

  @Nullable private static PrivateCandidatePreparation.Prepared prepareOrdered(
      Traversal.Admin<?, ?> traversal, DatabaseSessionEmbedded session, long generation,
      GremlinStepWalker.WalkInputs inputs, GremlinShapeExtractor.Extraction extraction,
      boolean eligible, @Nullable GremlinPlanCache.Entry<GremlinTranslationTemplate> entry,
      @Nullable TreeSet<Integer> completions, boolean reuseOnly) {
    try {
      return PARTIAL_PREPARATION.prepareOrdered(traversal, session, generation, inputs, extraction,
          eligible, entry, completions, reuseOnly);
    } catch (java.util.NoSuchElementException failure) {
      throw new PartialPreparationFailure(
          new IllegalStateException("Partial MATCH preparation failed", failure));
    } catch (RuntimeException failure) {
      throw new PartialPreparationFailure(failure);
    }
  }

  /** Keep full eligibility independent of whether a declined walk can supply a prefix. */
  @Nullable private PrivateCandidatePreparation.Prepared applyOrDecline(Traversal.Admin<?, ?> traversal,
      boolean orderedRoot) {
    var session = resolveSessionIfEnabled(traversal);
    if (session == null) {
      return null;
    }
    if (!hasVertexGraphStart(traversal)
        && traversal.getStartStep() instanceof UnionStep<?, ?> union
        && applyRootRidUnion(traversal, union, session)) {
      GremlinTranslationMetrics.of(session).recordSuccess();
      return null;
    }
    var storedSafety = traversal.isRoot() ? null : QuerySafetyAdmission.stored(traversal);
    if (storedSafety != null) {
      var refusal = storedSafety.forChild();
      if (refusal != QuerySafetyAdmission.Reason.SAFE) {
        GremlinTranslationMetrics.of(session).recordDeclineSignature(refusal.signature());
        return null;
      }
      if (earlyGate(traversal, session) != EarlyGate.PASS) {
        return null;
      }
    }
    // Capture before the first settings or metadata read, including early-declined roots.
    var cache = GremlinPlanCache.instance(session);
    var generation = cache.getGeneration();
    var eligible = session.getTxSchemaState() == null && cache.isEnabled();
    long commandTimeout =
        session.getConfiguration().getValueAsLong(GlobalConfiguration.COMMAND_TIMEOUT);
    // Resolve all order settings once for this compilation. The shape key below and the walk
    // further down both read these values. Two independent reads could straddle a runtime flip
    // and file a plan built under one setting under the other setting's key, in a cache that is
    // storage-wide and outlives the session.
    var environment = TranslationEnvironment.resolve(traversal, session);
    var settings = YTDBStrategyUtil.translationSettings(
        environment.references().options, environment.references().standard, session);
    if (settings == null) {
      return null;
    }
    // Normalize a timeout flip only after settings validation, so a refused call never
    // invalidates. A children-exclusion candidate waits until recognition succeeds:
    // preparing here would bump the generation for a motif that then declines.
    // When this call's own flip is the only bump since the capture, re-capture
    // both so it can still publish; any other invalidation keeps the capture stale.
    if (!ChildrenExclusion.couldMatch(traversal)
        && cache.prepare(session) && cache.getGeneration() == generation + 1) {
      generation = cache.getGeneration();
      commandTimeout =
          session.getConfiguration().getValueAsLong(GlobalConfiguration.COMMAND_TIMEOUT);
    }
    if (storedSafety == null) {
      var safety = QuerySafetyAdmission.prepare(traversal);
      var refusal = safety == null ? QuerySafetyAdmission.Reason.MISSING_ROOT_RESULT
          : traversal.isRoot() ? safety.reason() : safety.forChild();
      if (refusal != QuerySafetyAdmission.Reason.SAFE) {
        GremlinTranslationMetrics.of(session).recordDeclineSignature(refusal.signature());
        return null;
      }
    }
    var gate = storedSafety == null ? earlyGate(traversal, session) : EarlyGate.PASS;
    if (gate == EarlyGate.REFUSED) {
      return null;
    }
    // A shape every recogniser accepts uses the ordinary encoding until a full translation
    // declines. A previous decline, or a tail the full translator cannot accept, keeps the
    // ordered snapshot so a prefix can still be cut.
    boolean orderedEligible = orderedRoot && orderedShape(traversal)
        && !QuerySafetyAdmission.stored(traversal).oneBulk();
    boolean partialOn = partialEnabled(session);
    // A root can pass while a child, such as optional inside where(), cannot. That child
    // is still a prefix cut, so it takes the ordered route on the first call.
    boolean childGap = orderedEligible && gate == EarlyGate.PASS
        && unsupportedAnywhere(traversal);
    boolean wantsOrdered = orderedEligible && (gate == EarlyGate.UNSUPPORTED || childGap
        || PlanlessNativeDecisions.needsOrdered(session, traversal));
    boolean orderedRoute = wantsOrdered && partialOn;
    @Nullable ChildrenExclusion exclusion = null;
    if (gate == EarlyGate.UNSUPPORTED) {
      // Explicit instructions are validated before a children-exclusion motif is recognised.
      var root = YTDBStrategyUtil.rootTraversal(traversal);
      var options = root.getStrategies().getStrategy(OptionsStrategy.class).orElse(null);
      YTDBStrategyUtil.explicitOrderIncludesMissingKey(options, root);
      YTDBStrategyUtil.explicitNullPlacements(options);
      YTDBStrategyUtil.explicitPolymorphic(options);
      if (ChildrenExclusion.couldMatch(traversal)) {
        exclusion = ChildrenExclusion.recognize(traversal, environment, settings);
        if (exclusion == null) {
          GremlinTranslationMetrics.of(session).recordDeclineTraversal(traversal);
          return null;
        }
        if (cache.prepare(session) && cache.getGeneration() == generation + 1) {
          generation = cache.getGeneration();
          commandTimeout =
              session.getConfiguration().getValueAsLong(GlobalConfiguration.COMMAND_TIMEOUT);
        }
      } else if (!orderedRoute) {
        return null;
      }
    }
    if (wantsOrdered && !partialOn && exclusion == null) {
      // Partial is off. The ordinary encoder is a different key and would walk a shape
      // that only the ordered route can cut. Stay native before that encoding.
      if (gate != EarlyGate.UNSUPPORTED) {
        GremlinTranslationMetrics.of(session).recordDeclineTraversal(traversal);
      }
      return null;
    }
    if (orderedRoute && PlanlessNativeDecisions.alreadyNative(session, traversal)) {
      // The previous call published a planless native resident. Re-encoding would only
      // find that same refusal. The unsupported gate already counted this call.
      if (gate != EarlyGate.UNSUPPORTED) {
        GremlinTranslationMetrics.of(session).recordDeclineTraversal(traversal);
      }
      return null;
    }
    // One snapshot for the encoding and the walk. A later read would let the two disagree.
    var inputs = orderedRoute ? GremlinStepWalker.WalkInputs.resolved(settings, environment,
        session.getMetadata().getImmutableSchemaSnapshot(),
        PropertyMapBulkingAdmission.permitsGrouping(traversal), commandTimeout) : null;
    // Runtime eligibility follows safety and the early gates, which admit only GraphStep starts.
    var runtimeStartEnabled = cache.isRuntimeRidStartEnabled();
    // ID-free buffered starts need no eligibility scan unless emission declines (for hasId).
    var evaluateRuntimeStart = !populateTranslationCache || !cache.isEnabled()
        || session.getTxSchemaState() != null
        || !(traversal.getStartStep() instanceof GraphStep<?, ?> start)
        || start.getIds().length > 0;
    var runtimeStart = runtimeStartEnabled && evaluateRuntimeStart
        ? RuntimeRidStartEligibility.evaluate(traversal, true) : null;
    if (exclusion == null && runtimeStartEnabled && eligible
        && traversal.getStartStep() instanceof GraphStep<?, ?> start) {
      int idCount = start.getIds().length;
      if (idCount >= 2 && idCount <= 128) {
        runtimeStart = RuntimeRidStartEligibility.evaluateList(
            traversal, () -> session.getMetadata().getImmutableSchemaSnapshot());
      }
    }
    boolean listStart = exclusion == null && runtimeStart != null && runtimeStart.list() != null;
    var cacheScope = new CacheScope(generation, eligible, session, commandTimeout);
    var orderIncludesMissingKey = settings.orderIncludesMissingKey();
    var orderByNullsPlacements = settings.nullPlacements();
    var polymorphic = settings.polymorphic();
    var lease = populateTranslationCache && eligible ? GremlinShapeBuffer.acquire() : null;
    try {
      GremlinShapeExtractor.Extraction extraction = null;
      GremlinShapeEncoder emitted = null;
      if (exclusion != null) {
        emitted = lease == null ? new GremlinShapeEncoder(session.getSchema())
            : new GremlinShapeEncoder(session.getSchema(), lease, null);
        emitted.appendChildrenExclusion(exclusion, orderIncludesMissingKey);
      } else if (lease == null && !orderedRoute) {
        extraction = extractShape(traversal, session, orderIncludesMissingKey,
            orderByNullsPlacements, polymorphic, environment, runtimeStart,
            eligible && translator == PRODUCTION_TRANSLATOR);
      } else {
        try {
          if (lease != null) {
            GremlinShapeBuffer.count(counters -> counters.emissions++);
          }
          emitted = orderedRoute
              ? GremlinShapeExtractor.emitOrdered(traversal, inputs, environment,
                  orderedEncoder(inputs, lease, runtimeStart, eligible))
              : GremlinShapeExtractor.emit(GremlinStepWalker.PRODUCTION_RECOGNISERS,
                  GremlinStepWalker.TRANSPARENT_STEPS, traversal, orderIncludesMissingKey,
                  orderByNullsPlacements, polymorphic, environment,
                  linkEncoder(session, lease, runtimeStart, eligible));
        } catch (GremlinShapeBuffer.Unsupported unsupported) {
          GremlinShapeBuffer.count(counters -> counters.fallbacks++);
          if (runtimeStartEnabled && !evaluateRuntimeStart) {
            runtimeStart = RuntimeRidStartEligibility.evaluate(traversal, true);
          }
          extraction = orderedRoute
              ? GremlinShapeExtractor.emitOrdered(traversal, inputs, environment,
                  orderedEncoder(inputs, null, runtimeStart, eligible)).extraction()
              : GremlinStepWalker.extractShape(traversal, session, orderIncludesMissingKey,
                  orderByNullsPlacements, polymorphic, environment, runtimeStart);
        }
      }
      var metrics = GremlinTranslationMetrics.of(session);
      if (extractionObserver != null) {
        extraction = extraction == null ? emitted.extraction() : extraction;
        extractionObserver.accept(extraction);
      }
      GremlinPlanCache.Entry<GremlinTranslationTemplate> rejected = null;
      if (populateTranslationCache && eligible
          && (emitted == null ? extraction.complete() : emitted.complete())) {
        var lookupKey = emitted == null ? extraction.lookupKey() : emitted.lookupKey();
        var entry = cache.getTranslationEntry(lookupKey, session, cacheScope);
        var cached = entry == null ? null : entry.value;
        if (cached != null && lookupKey instanceof GremlinShapeBuffer) {
          GremlinShapeBuffer.count(counters -> counters.hits++);
        }
        if (cache.getGeneration() != generation || !cache.canUse(session, cacheScope)) {
          cached = null;
        }
        // A structural decline must not suppress a RID-list plan. The list key can hold a
        // seeded decline that this query is still able to translate.
        if (!listStart && cached instanceof GremlinTranslationTemplate.Decline) {
          // This decline records a failed full translation. It must not hide a prefix
          // once partial translation is on; that discovery publishes its own resident.
          if (!(orderedRoute && partialEnabled(session))) {
            // The unsupported gate already counted this call. A cached full-translation
            // decline has not, so count it here.
            if (gate != EarlyGate.UNSUPPORTED) {
              metrics.recordDeclineTraversal(traversal);
            }
            return null;
          }
          // Let prefix discovery replace this decline. First publication would otherwise
          // keep it, and every later enabled call would walk again.
          rejected = entry;
          cached = null;
        }
        if (cached instanceof GremlinTranslationTemplate.Candidate candidate && orderedRoute) {
          // A planless resident already decided to stay native. Re-opening the schema scope
          // would repeat that refusal on every call.
          if (!partialEnabled(session) || candidate.translation() == null) {
            return null;
          }
          extraction = extraction == null ? emitted.extraction() : extraction;
          var reused = prepareOrdered(traversal, session, generation, inputs, extraction,
              true, entry, null, true);
          if (reused != null) {
            return reused;
          }
          rejected = entry;
        }
        if (cached instanceof GremlinTranslationTemplate.Translate translate) {
          // A warm plain decision needs no binding harvest. A planted decision is reusable
          // only when the role, capacity and slot already visible on the encoder agree.
          if (!listStart && translate.decision().plain()
              && !Boolean.TRUE.equals(FORCE_MATCH_FOR_TESTS.get())
              && cache.getGeneration() == generation
              && warmPlainReuse(extraction, translate)) {
            metrics.recordRuleNative();
            return null;
          }
          if (listStart) {
            var hook = afterListTranslationLookup;
            if (hook != null) {
              hook.run();
            }
          }
          extraction = extraction == null ? emitted.extraction() : extraction;
          // Reading the slot harvests deferred bindings. A list scope can go stale during that.
          int runtimeSlot = extraction.runtimeRidSlot();
          if (!listStart || cache.canUse(session, cacheScope)) {
            GremlinTranslationMetrics.work(GremlinTranslationMetrics.Work.BIND);
            var boundShaping = runtimeSlot == translate.runtimeRidSlot()
                && (!listStart
                    || matchingListHit(runtimeStart, extraction, translate, runtimeSlot))
                && extraction.bindings().size() == translate.bindingCount()
                && matchingLayout(extraction.hasContributions(), translate.hasContributions())
                && extraction.propertyMapBulkingCapacity()
                    == translate.shaping().propertyMapBulkingCapacity()
                        ? OrderedFilterBinding.fromExtraction(translate.shaping(), extraction)
                        : null;
            if (listStart && cache.canUse(session, cacheScope)) {
              if (boundShaping != null) {
                spliceFromTranslationCache(traversal, translate, extraction.bindings(),
                    boundShaping);
                metrics.recordSuccess();
                return null;
              }
              reportAgreementFailure("Translation cache binding agreement failed", session);
              retryLiteral(traversal);
              return null;
            }
            boolean sameRole = java.util.Objects.equals(
                translate.fixedEndRequest(), extraction.fixedEndRequest());
            if (!listStart && boundShaping != null && sameRole
                && cache.getGeneration() == generation) {
              spliceFromTranslationCache(traversal, translate, extraction.bindings(),
                  boundShaping);
              metrics.recordSuccess();
              return null;
            }
            // A different fixed-end role under the same coarse key is a miss. A plain decision
            // whose layout does not match is also a miss, unless this call is forced to install
            // MATCH: that path still has to report the broken layout before the fresh walk.
            if (!listStart && boundShaping == null && sameRole
                && (!translate.decision().plain()
                    || Boolean.TRUE.equals(FORCE_MATCH_FOR_TESTS.get()))) {
              reportAgreementFailure("Translation cache binding agreement failed", session);
            }
          }
        }
      }
      extraction = extraction == null ? emitted.extraction() : extraction;
      var completions = exclusion == null && orderedRoute && gate == EarlyGate.PASS
          ? new TreeSet<Integer>() : null;
      var request = extraction.fixedEndRequest();
      var translation = exclusion != null
          ? GremlinToMatchTranslator.TranslationResult.fixedEnd(
              exclusion.request(), exclusion.parent())
          : gate != EarlyGate.PASS ? null
              : completions != null
                  ? GremlinStepWalker.production().walkOrdered(traversal, inputs, environment,
                      runtimeStart, completions::add, extraction.encoder().linkTarget())
                  : translator.translate(traversal, orderIncludesMissingKey, orderByNullsPlacements,
                      polymorphic, environment, runtimeStart, extraction.encoder().linkTarget());
      if (translation == null) {
        if (!orderedRoute && orderedEligible && partialOn && gate == EarlyGate.PASS
            && exclusion == null) {
          // Ordinary translation declined. Later calls skip that attempt and cut a prefix.
          PlanlessNativeDecisions.rememberOrdered(session, traversal);
          metrics.recordDeclineTraversal(traversal);
          var orderedInputs = GremlinStepWalker.WalkInputs.resolved(settings, environment,
              session.getMetadata().getImmutableSchemaSnapshot(),
              PropertyMapBulkingAdmission.permitsGrouping(traversal), commandTimeout);
          var ordered = GremlinShapeExtractor.emitOrdered(traversal, orderedInputs, environment,
              orderedEncoder(orderedInputs, lease, runtimeStart, eligible));
          return prepareOrdered(traversal, session, generation, orderedInputs,
              ordered.extraction(), eligible && ordered.complete(), null, null, false);
        }
        if (orderedRoute && exclusion == null
            && (rejected != null || partialOn)) {
          if (gate == EarlyGate.PASS) {
            metrics.recordDeclineTraversal(traversal);
          }
          return prepareOrdered(traversal, session, generation, inputs, extraction,
              eligible && extraction.complete(), rejected, completions, false);
        }
        if (request == null && !listStart && populateTranslationCache && eligible
            && extraction.complete()) {
          // Same full-translation decline as the ordinary route, including when partial is off.
          // The next call stops on this resident instead of walking the shape again.
          GremlinPlanCache.putTranslation(
              extraction.key(), new GremlinTranslationTemplate.Decline(), session, cacheScope);
        }
        // The unsupported gate already counted this traversal. A pass that reaches here has not.
        if (gate != EarlyGate.UNSUPPORTED) {
          metrics.recordDeclineTraversal(traversal);
        }
        return null;
      }
      if ((request != null || translation.fixedEndRequest() != null)
          && (!java.util.Objects.equals(request, translation.fixedEndRequest())
              || !matchingFixedEndLayout(extraction, request.slot(),
                  translation.inputParameters().size(), translation.hasContributions()))) {
        metrics.recordDeclineTraversal(traversal);
        return null;
      }
      GremlinPlanCache.Entry<InternalExecutionPlan> listPlan = null;
      if (listStart) {
        if (!cache.canUse(session, cacheScope)) {
          retryLiteral(traversal);
          return null;
        }
        if (!matchingListStart(runtimeStart, extraction, translation)) {
          reportAgreementFailure("Cold RID list binding agreement failed", session);
          retryLiteral(traversal);
          return null;
        }
        listPlan = planBuilder.buildPlanEntry(session, translation, cacheScope);
        boolean current = false;
        try {
          current = cache.canUse(session, cacheScope);
        } finally {
          if (!current && !listPlan.sharedPlanTemplate) {
            listPlan.value.close();
          }
        }
        if (!current) {
          retryLiteral(traversal);
          return null;
        }
      }
      if (applyTranslation(traversal, session, translation, cacheScope, extraction, polymorphic,
          listPlan)) {
        metrics.recordSuccess();
      } else {
        metrics.recordRuleNative();
      }
    } finally {
      if (lease != null) {
        lease.close();
      }
    }
    return null;
  }

  private enum EarlyGate {
    PASS, REFUSED, UNSUPPORTED
  }

  /** Parent gates run after root admission, but before settings on prepared children. */
  private static EarlyGate earlyGate(Traversal.Admin<?, ?> traversal,
      DatabaseSessionEmbedded session) {
    return earlyGate(traversal, session, true);
  }

  /** {@code record} is false when the caller only needs the classification. */
  private static EarlyGate earlyGate(Traversal.Admin<?, ?> traversal,
      DatabaseSessionEmbedded session, boolean record) {
    // Start-shape gate is O(1). Already-translated traversals also fail hasVertexGraphStart
    // (start is a boundary, not a GraphStep), so check containsBoundaryStep before counting a
    // decline — re-applies must stay outside attempts. Fresh edge / non-vertex starts are product
    // gaps and count as declines; kill-switch / missing session already returned above.
    if (!hasVertexGraphStart(traversal)) {
      if (containsBoundaryStep(traversal)) {
        return EarlyGate.REFUSED;
      }
      if (record) {
        GremlinTranslationMetrics.of(session).recordDeclineTraversal(traversal);
      }
      return EarlyGate.REFUSED;
    }
    if (RepeatDeclineStrategy.isVetoed(traversal)) {
      if (record) {
        GremlinTranslationMetrics.of(session).recordDeclineTraversal(traversal);
      }
      return EarlyGate.REFUSED;
    }
    if (containsBoundaryStep(traversal)) {
      return EarlyGate.REFUSED;
    }
    if (GremlinStepWalker.hasDuplicateStepLabels(traversal)
        || GremlinStepWalker.selectCollidesWithSideEffect(traversal)) {
      if (record) {
        GremlinTranslationMetrics.of(session).recordDeclineTraversal(traversal);
      }
      return EarlyGate.REFUSED;
    }
    for (Step<?, ?> step : traversal.getSteps()) {
      if (!RootStepAdmission.admits(step)) {
        GremlinStepWalker.rejectReservedPrefixLabels(traversal.getSteps());
        // Recognition still accepts this motif. A decline here would count a plan
        // that becomes a fixed-end match, and a second decline when recognition fails.
        if (record && !ChildrenExclusion.couldMatch(traversal)) {
          GremlinTranslationMetrics.of(session).recordDeclineTraversal(traversal);
        }
        return EarlyGate.UNSUPPORTED;
      }
    }
    return EarlyGate.PASS;
  }

  private boolean applyRootRidUnion(Traversal.Admin<?, ?> traversal,
      UnionStep<?, ?> union,
      DatabaseSessionEmbedded session) {
    var shape = RootRidUnionRecogniser.recognise(traversal, union);
    if (shape == null || RepeatDeclineStrategy.isVetoed(traversal)) {
      return false;
    }
    var strategies = traversal.getStrategies();
    // Leave the original order step in place for lambda verification.
    // The plans copy native label, missing key, null placement, and collation rules.
    if (strategies.getStrategy(LambdaRestrictionStrategy.class).isPresent()
        || strategies.getStrategy(YTDBGraphStepStrategy.class).isEmpty()
        || strategies.getStrategy(YTDBStandardOrderSemanticsStrategy.class).isEmpty()
        || strategies.getStrategy(YTDBOrderNullsStrategy.class).isEmpty()
        || strategies.getStrategy(YTDBOrderCollationStrategy.class).isEmpty()) {
      return false;
    }
    var environment = TranslationEnvironment.resolve(traversal, session);
    var refs = environment.references();
    if (refs.requirements != null || refs.sack != null || !traversal.getSideEffects().isEmpty()) {
      return false;
    }
    var cache = GremlinPlanCache.instance(session);
    cache.prepare(session);
    if (!cache.isRuntimeRidStartEnabled() || session.getTxSchemaState() != null) {
      return false;
    }
    var scope = new CacheScope(cache.getInvalidationCounter(), true, session);
    var settings = YTDBStrategyUtil.translationSettings(refs.options, refs.standard, session);
    if (settings == null) {
      return false;
    }
    var operands = shape.checkOperands(environment, settings);
    if (operands == null || !cache.canUse(session, scope)) {
      return false;
    }
    var key = populateTranslationCache && cache.isEnabled() ? shape.key(environment, settings)
        : null;
    var cached = key == null ? null : cache.getTranslationInternal(key, session, scope);
    var pair = cached instanceof GremlinTranslationTemplate.RootRidUnion unionTemplate
        ? unionTemplate : null;
    List<InternalExecutionPlan> plans = null;
    try {
      if (pair != null) {
        plans = new ArrayList<>(2);
        plans.add(copySharedChild(session, pair.left(), Map.of(0, operands.left())));
        plans.add(copySharedChild(session, pair.right(), Map.of(0, operands.right())));
        if (afterRootUnionCopy != null) {
          afterRootUnionCopy.accept(pair);
        }
      } else {
        if (beforeRootUnionWalk != null) {
          beforeRootUnionWalk.run();
        }
        var translation = shape.translate(traversal, environment, settings, operands);
        if (translation == null || !cache.canUse(session, scope)) {
          return false;
        }
        List<GremlinPlanCache.Entry<InternalExecutionPlan>> entries =
            key == null ? null : new ArrayList<>(2);
        plans = buildChildPlans(session, translation, scope, entries == null ? planBuilder
            : (db, child, captured) -> {
              var entry = planBuilder.buildPlanEntry(db, child, captured);
              entries.add(entry);
              return entry;
            });
        if (entries != null) {
          var left = entries.getFirst();
          var right = entries.getLast();
          if (!isShareable(left, scope) || !isShareable(right, scope)) {
            var rejected = plans;
            plans = null;
            releaseRootUnion(rejected);
            return false;
          }
          if (cache.canUse(session, scope)) {
            GremlinPlanCache.putTranslation(key,
                new GremlinTranslationTemplate.RootRidUnion(left.value, right.value),
                session, scope);
          }
        }
      }
      if (!cache.canUse(session, scope)) {
        if (pair != null) {
          cache.discardRootUnion(key, pair);
        }
        var rejected = plans;
        plans = null;
        releaseRootUnion(rejected);
        return false;
      }
      RootRidUnionRecogniser.splice(traversal, plans);
      return true;
    } catch (RuntimeRidStartPlanningException refusal) {
      // The union stays native as a whole when either branch cannot use a bound start.
      if (plans != null) {
        closePlans(plans, refusal);
      }
      if (refusal.getSuppressed().length != 0) {
        throw new IllegalStateException("Could not release plans after a bound start refusal",
            refusal);
      }
      return false;
    } catch (RuntimeException | Error failure) {
      if (plans != null) {
        closePlans(plans, failure);
      }
      throw failure;
    }
  }

  private static boolean isShareable(GremlinPlanCache.Entry<InternalExecutionPlan> entry,
      CacheScope scope) {
    return entry.sharedPlanTemplate && entry.generation == scope.generation
        && entry.view == scope.view;
  }

  private static void releaseRootUnion(List<InternalExecutionPlan> plans) {
    var failure = new IllegalStateException("Could not release unused union plans");
    closePlans(plans, failure);
    if (failure.getSuppressed().length != 0) {
      throw failure;
    }
  }

  /**
   * Ordered emission is also the key of a shape full translation may still cache. A where-filter
   * record id has to stay a binding on that key, the same as on the ordinary encoder.
   */
  private GremlinShapeEncoder orderedEncoder(GremlinStepWalker.WalkInputs inputs,
      @Nullable GremlinShapeBuffer lease,
      @Nullable RuntimeRidStartEligibility.EligibleStart runtimeStart, boolean eligible) {
    var encoder = new GremlinShapeEncoder(inputs.schema(), lease, runtimeStart);
    encoder.admitLinkTarget = eligible && translator == PRODUCTION_TRANSLATOR;
    return encoder;
  }

  private GremlinShapeEncoder linkEncoder(
      DatabaseSessionEmbedded session, @Nullable GremlinShapeBuffer lease,
      @Nullable RuntimeRidStartEligibility.EligibleStart runtimeStart, boolean eligible) {
    var encoder = new GremlinShapeEncoder(session.getSchema(), lease, runtimeStart);
    encoder.admitLinkTarget = eligible && translator == PRODUCTION_TRANSLATOR;
    return encoder;
  }

  private static GremlinShapeExtractor.Extraction extractShape(Traversal.Admin<?, ?> traversal,
      DatabaseSessionEmbedded session, @Nullable Boolean missing,
      ResolvedOrderByNullsPlacement nulls, @Nullable Boolean polymorphic,
      TranslationEnvironment environment, @Nullable RuntimeRidStartEligibility.EligibleStart start,
      boolean eligible) {
    var encoder = new GremlinShapeEncoder(session.getSchema(), null, start);
    encoder.admitLinkTarget = eligible;
    return GremlinShapeExtractor.extract(GremlinStepWalker.PRODUCTION_RECOGNISERS,
        GremlinStepWalker.TRANSPARENT_STEPS, traversal, missing, nulls, polymorphic, environment,
        encoder);
  }

  private static boolean matchingListStart(RuntimeRidStartEligibility.EligibleStart admitted,
      GremlinShapeExtractor.Extraction extraction,
      GremlinToMatchTranslator.TranslationResult translation) {
    if (translation.isMultiPlan() || extraction.runtimeListOwner() != admitted.startStep()) {
      return false;
    }
    var alias = StartStepRecogniser.BOUNDARY_ALIAS;
    var starts = requireInputs(translation).runtimeRidStarts();
    var list = admitted.list();
    // Both routes must nominate the one binding built from the entire written sequence.
    // Equality of coordinates cannot prove that the slot belongs to this start.
    int slot = extraction.runtimeRidSlot();
    return slot >= 0 && starts.size() == 1
        && RuntimeRidStart.forList(alias, admitted.listClass(), slot, list.size())
            .equals(starts.get(alias))
        && extraction.bindings().get(slot) == list
        && translation.inputParameters().get(slot) == list;
  }

  private static boolean matchingListHit(RuntimeRidStartEligibility.EligibleStart admitted,
      GremlinShapeExtractor.Extraction extraction, GremlinTranslationTemplate.Translate template,
      int slot) {
    var list = admitted.list();
    return slot >= 0 && extraction.runtimeListOwner() == admitted.startStep()
        && RuntimeRidStart.forList(StartStepRecogniser.BOUNDARY_ALIAS, admitted.listClass(),
            slot, list.size()).equals(template.runtimeRidList())
        && extraction.bindings().get(slot) == list;
  }

  /** The complete contribution boundary, gate, fold mode and every slot role must agree. */
  static boolean matchingLayout(List<HasBindingContext.Contribution> extracted,
      List<HasBindingContext.Contribution> walked) {
    return extracted.equals(walked);
  }

  /**
   * True when a warm plain decision can be reused without collecting deferred binds.
   * An extraction that has not harvested can still reject a planted fixed-end role,
   * capacity, or slot that emission already stored. A stored slot assigned only by a
   * deferred bind is compared after harvest.
   */
  private static boolean warmPlainReuse(
      @Nullable GremlinShapeExtractor.Extraction extraction,
      GremlinTranslationTemplate.Translate translate) {
    if (extraction == null) {
      return true;
    }
    var encoder = extraction.encoder();
    if (encoder == null || encoder.harvested()) {
      return plainLayoutAgrees(extraction, translate);
    }
    if (!java.util.Objects.equals(translate.fixedEndRequest(), encoder.fixedEndRequest)) {
      return false;
    }
    if (encoder.propertyMapBulkingCapacity
        != translate.shaping().propertyMapBulkingCapacity()) {
      return false;
    }
    if (translate.runtimeRidSlot() == -1 && encoder.visibleRuntimeRidSlot() == -1) {
      return true;
    }
    return plainLayoutAgrees(extraction, translate);
  }

  /** A retained plain decision matches only the extraction that was already built for this call. */
  private static boolean plainLayoutAgrees(GremlinShapeExtractor.Extraction extraction,
      GremlinTranslationTemplate.Translate translate) {
    return extraction.runtimeRidSlot() == translate.runtimeRidSlot()
        && extraction.bindings().size() == translate.bindingCount()
        && java.util.Objects.equals(translate.fixedEndRequest(), extraction.fixedEndRequest())
        && matchingLayout(extraction.hasContributions(), translate.hasContributions())
        && extraction.propertyMapBulkingCapacity()
            == translate.shaping().propertyMapBulkingCapacity();
  }

  /** Runtime starts and harvested values must use the same positional slot on both routes. */
  static boolean matchingRuntimeRidSlot(GremlinShapeExtractor.Extraction extraction,
      MatchPlanInputs inputs) {
    var starts = inputs.runtimeRidStarts();
    return starts.isEmpty() ? extraction.runtimeRidSlot() == -1
        : starts.size() == 1 && starts.values().iterator().next().parameterSlot()
            == extraction.runtimeRidSlot();
  }

  private static boolean matchingFixedEndLayout(GremlinShapeExtractor.Extraction extraction,
      int slot, int bindingCount, List<HasBindingContext.Contribution> contributions) {
    return extraction.runtimeRidSlot() == slot && extraction.bindings().size() == bindingCount
        && extraction.bindings().containsKey(slot)
        && matchingLayout(extraction.hasContributions(), contributions)
        && extraction.propertyMapBulkingCapacity() == 0;
  }

  /** Fresh literal walk, with no lookup, publication, extraction or generation capture. */
  private void retryLiteral(Traversal.Admin<?, ?> traversal) {
    var session = resolveSessionIfEnabled(traversal);
    if (session == null) {
      return;
    }
    var translation = translator.translate(traversal,
        YTDBStrategyUtil.orderIncludesMissingKey(traversal),
        YTDBStrategyUtil.orderByNullsPlacements(traversal),
        YTDBStrategyUtil.isPolymorphic(traversal), (RuntimeRidStartEligibility.EligibleStart) null);
    if (translation == null || translation.fixedEndRequest() != null) {
      GremlinTranslationMetrics.of(session).recordDecline(stepShape(traversal));
      return;
    }
    var plan = buildPlanUncached(session, translation, null, null);
    replaceAllStepsWithBoundary(traversal, plan, translation, false);
    GremlinTranslationMetrics.of(session).recordSuccess();
  }

  /**
   * Hook for the throw-safety net so a caught exception has a single, greppable landing point.
   * Only {@link RuntimeException}s reach here — {@link Error} (including {@link AssertionError})
   * and checked exceptions are not caught by {@link #apply} and propagate. The decline itself is
   * the absence of a mutation (the traversal is already unmodified because the step-list swap
   * runs last); this hook additionally records the swallowed exception at {@code DEBUG} so an
   * operator diagnosing "why is nothing being translated?" has a signal. {@code DEBUG} rather
   * than {@code WARN} keeps a deterministic translator bug — which would otherwise log on every
   * matching traversal — from flooding the log, while staying discoverable when the level is
   * raised.
   */
  private static void declineOnThrow(Traversal.Admin<?, ?> traversal, RuntimeException cause) {
    // Log the step-class SHAPE, not traversal.toString(): the latter renders inline literal
    // predicate values (e.g. has("ssn", "...")), so logging the shape keeps sensitive query values
    // — and any newline / control characters that could forge log lines — out of the log while
    // still identifying which traversal shape declined.
    LogManager.instance()
        .debug(
            GremlinToMatchStrategy.class,
            "Gremlin-to-MATCH translation declined after an unexpected exception;"
                + " falling back to native execution for traversal shape: %s",
            LOGGER,
            cause,
            stepShape(traversal));
  }

  /**
   * Feeds {@link GremlinTranslationMetrics#recordError} when a session is still attached. The
   * throw-safety net may fire after the session gate (walk/plan throw) or, rarely, during session
   * resolution itself — missing session means we cannot attribute the error to a database, so the
   * counter is skipped and the DEBUG log in {@link #declineOnThrow} remains the sole signal.
   */
  private static void recordTranslationError(Traversal.Admin<?, ?> traversal) {
    var session = YTDBStrategyUtil.resolveYtdbSession(traversal);
    if (session == null) {
      return;
    }
    GremlinTranslationMetrics.of(session).recordError(stepShape(traversal));
  }

  /**
   * Renders the traversal as its ordered list of step class simple names, e.g. {@code [GraphStep,
   * HasStep]}. A diagnostic shape that omits the inline literal values {@code Traversal.toString()}
   * would include; see {@link #declineOnThrow}.
   */
  private static String stepShape(Traversal.Admin<?, ?> traversal) {
    var shape = new StringBuilder("[");
    var steps = traversal.getSteps();
    for (int i = 0; i < steps.size(); i++) {
      if (i > 0) {
        shape.append(", ");
      }
      shape.append(steps.get(i).getClass().getSimpleName());
    }
    return shape.append("]").toString();
  }

  /**
   * Returns the traversal's session iff a YouTrackDB graph is attached and the kill-switch is
   * on, or {@code null} to signal "decline".
   *
   * <p>Session resolution is delegated to {@link YTDBStrategyUtil#resolveYtdbSession}, which
   * returns {@code null} (never throws) on a detached, {@code EmptyGraph}, or non-YTDB traversal.
   * Reading the flag from the session's {@code ContextConfiguration} (rather than the JVM-global
   * {@link GlobalConfiguration}) lets operators — and tests — flip it per-session without mutating
   * global state. That {@code getConfiguration()} is {@code @Nullable}; a null result is treated
   * as "decline" so the kill-switch read never dereferences a null configuration.
   *
   * <p>This strategy is the only reader of the kill-switch on the translation path.
   * {@link RepeatDeclineStrategy} deliberately does not consult it, so the two cannot disagree
   * about whether the translator is on when a thread flips the flag mid-compilation; see that
   * class's "Why the kill-switch is not consulted".
   */
  @Nullable static DatabaseSessionEmbedded resolveSessionIfEnabled(
      Traversal.Admin<?, ?> traversal) {
    var session = YTDBStrategyUtil.resolveYtdbSession(traversal);
    if (session == null) {
      return null;
    }
    // getConfiguration() is @Nullable (it delegates to storage.getContextConfiguration()). A
    // null ContextConfiguration cannot be dereferenced for the flag, so treat it as "not
    // enabled" and decline explicitly rather than relying on the throw-safety net to catch an
    // NPE — declining is the safe default when the kill-switch cannot be resolved.
    var configuration = session.getConfiguration();
    if (configuration == null) {
      return null;
    }
    var enabled =
        configuration.getValueAsBoolean(
            GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED);
    return enabled ? session : null;
  }

  /**
   * Scans the entire step list and returns {@code true} as soon as a boundary step ({@link
   * AbstractMatchPlanStep}) is found (the idempotency gate). Keying on the boundary base rather
   * than the concrete {@link YTDBMatchPlanStep} detects every boundary form — the single-plan step
   * and any sibling concrete step over the same base — so a re-applied strategy leaves an
   * already-translated traversal alone regardless of which boundary form it carries. The scan
   * covers the whole list, not just the start step, because a wrapping traversal source or test
   * harness could place ordinary steps in front of a previously-translated boundary.
   */
  private static boolean containsBoundaryStep(Traversal.Admin<?, ?> traversal) {
    for (Step<?, ?> step : traversal.getSteps()) {
      if (step instanceof AbstractMatchPlanStep<?, ?>) {
        return true;
      }
    }
    return false;
  }

  /**
   * Returns {@code true} iff the traversal's start step is a vertex-emitting {@link GraphStep}.
   * Gates on the plain TinkerPop {@code GraphStep} rather than {@code YTDBGraphStep} because
   * this strategy runs before {@code YTDBGraphStepStrategy} produces the YTDB subclass; see the
   * class Javadoc "Gating cascade". {@code GraphStep.returnsVertex()} distinguishes {@code
   * g.V()} (accept) from {@code g.E()} (decline — edge starts are a later milestone).
   */
  private static boolean hasVertexGraphStart(Traversal.Admin<?, ?> traversal) {
    return traversal.getStartStep() instanceof GraphStep<?, ?> graphStep
        && graphStep.returnsVertex();
  }

  /**
   * Returns false without mutation for a proved plain single plan. Otherwise replaces the entire
   * step list with one boundary and returns true (all-or-nothing). Single-plan translations build one {@link YTDBMatchPlanStep}; multi-plan
   * translations build every child plan eagerly, install each child's parameters onto its own context,
   * and splice one {@link MultiPlanMatchStep}. The step list is swapped only after every required plan
   * exists, so a planner throw still leaves the original traversal intact.
   *
   * <p>Plan build order matters for the throw-safety net: the plan is built <em>before</em>
   * the step list is mutated, so a planner throw is caught by {@link #apply}'s net with the
   * original step list still intact. Replacement readiness precedes mutation. A recoverable
   * installation failure restores the native topology before the throw-safety net may decline.
   *
   * <p>The plan is built with caching disabled (see class Javadoc): the inherited {@code
   * statement} field on the planner stays {@code null}, which the planner accepts only when
   * {@code useCache=false}.
   */
  private boolean applyTranslation(
      Traversal.Admin<?, ?> traversal,
      DatabaseSessionEmbedded session,
      GremlinToMatchTranslator.TranslationResult translation,
      CacheScope cacheScope,
      GremlinShapeExtractor.Extraction extraction, boolean polymorphic,
      @Nullable GremlinPlanCache.Entry<InternalExecutionPlan> listPlan) {
    if (translation.isMultiPlan()) {
      var plans = buildChildPlans(session, translation, cacheScope);
      try {
        replaceAllStepsWithBoundary(traversal, plans, translation);
        return true;
      } catch (RuntimeException | Error failure) {
        closePlans(plans, failure);
        throw failure;
      }
    }
    var planned = listPlan != null ? listPlan
        : populateTranslationCache && extraction.complete()
            && planBuilder == PRODUCTION_PLAN_BUILDER
                ? buildPlanEntry(session, translation, cacheScope, true)
                : planBuilder.buildPlanEntry(session, translation, cacheScope);
    InternalExecutionPlan plan = planned.value;
    var copyOnOpen = planned.sharedPlanTemplate;
    boolean transferred = false;
    Throwable failure = null;
    try {
      // Establish retention before optional planning. A discarded proof must not repeat on
      // every call when extraction and translation disagree.
      boolean absenceAgrees = !extraction.orderedExpandAbsent()
          || !OrderedFilterBinding.hasOrderedExpand(translation.shaping());
      if (!absenceAgrees) {
        reportAgreementFailure("Ordered expand contradicts extraction absence", session);
      }
      boolean retentionEligible = populateTranslationCache
          && cacheScope.eligible
          && planned.generation == cacheScope.generation && planned.view == cacheScope.view
          && (copyOnOpen || planned.emptyClassGuard != null)
          && extraction.complete() && absenceAgrees;
      boolean bindingsAgree = false;
      if (retentionEligible) {
        bindingsAgree = (translation.fixedEndRequest() != null
            || matchingRuntimeRidSlot(extraction, requireInputs(translation)))
            && extraction.bindings().size() == translation.inputParameters().size()
            && matchingLayout(extraction.hasContributions(), translation.hasContributions())
            && extraction.propertyMapBulkingCapacity()
                == translation.shaping().propertyMapBulkingCapacity()
            && OrderedFilterBinding.fromExtraction(translation.shaping(), extraction) != null;
        if (!bindingsAgree) {
          reportAgreementFailure("Cold translation binding agreement failed", session);
        }
      }
      var decision = PlainBoundaryClassifier.classify(plan, translation);
      // The structural pass traverses the whole plan before optional native planning.
      boolean proofEligible = listPlan == null && copyOnOpen && retentionEligible && bindingsAgree
          && translation.cacheEligible() && polymorphic
          && GremlinPlanCache.instance(session).canUse(session, cacheScope);
      if (proofEligible && !decision.plain()) {
        var candidate = PlainBoundaryClassifier.classify(plan, translation, null, null, true);
        if (candidate.plain()
            && candidate.facts().startKind()
                == StartKind.INDEX) {
          try {
            var evidence = nativeStartProof.prove(traversal, session);
            var bindings = new BasicCommandContext(session);
            bindings.setInputParameters(translation.inputParameters());
            decision =
                PlainBoundaryClassifier.classify(plan, translation, evidence, bindings, false);
          } catch (ReservedAliasException | ContradictoryOrderSemanticsException e) {
            throw e;
          } catch (RuntimeException e) {
            // Record only a fixed reason. Exception messages may contain predicate values.
            GremlinTranslationMetrics.of(session).recordNativeProofError();
            LOGGER.warn("Optional native start proof failed: NATIVE_PROOF_ERROR ({})",
                e.getClass().getName());
            decision = PlainPlanDecision
                .rejected(
                    Reason.NATIVE_PROOF_ERROR,
                    null);
          }
        }
      }
      var shaping = OrderedFilterBinding.fresh(translation.shaping());
      var bound = shaping == translation.shaping() ? translation : translation.withShaping(shaping);
      boolean retainedDecision = false;
      var guard = planned.emptyClassGuard;
      if (retentionEligible && bindingsAgree
          && (guard == null || GremlinPlanCache.instance(session).canUse(session, cacheScope))) {
        if (beforeTranslationPublication != null) {
          beforeTranslationPublication.run();
        }
        // Only the translation owns this closed copy. The cold run keeps its private plan.
        var template = plan;
        if (guard != null) {
          var ctx = new BasicCommandContext(session);
          template = plan.copy(ctx);
          template.close();
          ctx.detachPlanTemplate();
        }
        var resident = GremlinPlanCache.putTranslation(
            extraction.key(),
            new GremlinTranslationTemplate.Translate(
                template,
                translation.boundaryAlias(),
                translation.outputType(),
                translation.returnClass(),
                OrderedFilterBinding.unbound(translation.shaping()),
                translation.inputParameters().size(),
                translation.hasContributions(),
                decision, extraction.runtimeRidSlot(), translation.fixedEndRequest(),
                listPlan == null ? null
                    : requireInputs(translation).runtimeRidStarts()
                        .get(StartStepRecogniser.BOUNDARY_ALIAS)),
            session, cacheScope, guard);
        // A cold empty build keeps its own routing even if an ordinary translation wins.
        if (listPlan == null && guard == null
            && resident instanceof GremlinTranslationTemplate.Translate winner
            && java.util.Objects.equals(winner.fixedEndRequest(), translation.fixedEndRequest())
            && (winner.fixedEndRequest() == null || matchingFixedEndLayout(extraction,
                winner.runtimeRidSlot(), winner.bindingCount(), winner.hasContributions()))) {

          decision = winner.decision();
          retainedDecision = true;
        }
      }
      if (GremlinPlanCache.instance(session).getGeneration() != cacheScope.generation) {
        decision = PlainPlanDecision
            .rejected(
                Reason.STALE_GENERATION,
                null);
      }
      if (decision.plain() && decision.facts().startKind() == StartKind.INDEX
          && !retainedDecision) {
        decision = PlainPlanDecision.rejected(Reason.START_ACCESS, null);
      }
      // Publish before choosing native so the next invocation can reuse the same proof and plan.
      if (listPlan == null && decision.plain()
          && !Boolean.TRUE.equals(FORCE_MATCH_FOR_TESTS.get())) {
        return false;
      }
      replaceAllStepsWithBoundary(traversal, plan, bound, copyOnOpen);
      transferred = true;
      return true;
    } catch (RuntimeException | Error e) {
      failure = e;
      throw e;
    } finally {
      // Ownership is identity-based. A shared template belongs to the cache, even on native exit.
      if (!transferred && !copyOnOpen) {
        if (failure == null) {
          plan.close();
        } else {
          closePlans(List.of(plan), failure);
        }
      }
    }
  }

  /** Cache permission and metadata stamp captured before extraction. */
  static final class CacheScope {
    final long generation;
    final boolean eligible;
    @Nullable final ViewIdentity view;
    // Captured with the generation. Null leaves the planner on the live session setting.
    @Nullable final Long commandTimeout;

    CacheScope(long generation, boolean eligible, @Nullable DatabaseSessionEmbedded session) {
      this(generation, eligible, session, null);
    }

    CacheScope(long generation, boolean eligible, @Nullable DatabaseSessionEmbedded session,
        @Nullable Long commandTimeout) {
      this.generation = generation;
      this.eligible = eligible;
      this.commandTimeout = commandTimeout;
      this.view = eligible && session != null && session.getTxSchemaState() == null
          ? readView(session) : null;
    }

    private static ViewIdentity readView(DatabaseSessionEmbedded session) {
      var metadata = session.getMetadata();
      var pinned = metadata.getPinnedSchemaSnapshot();
      return pinned == null ? metadata.getSchema().committedViewIdentity() : pinned.viewIdentity();
    }

    boolean currentView(DatabaseSessionEmbedded session) {
      if (view == null || session.getTxSchemaState() != null) {
        return false;
      }
      var pinned = session.getMetadata().getPinnedSchemaSnapshot();
      return (pinned == null || pinned.viewIdentity() == view)
          && view == session.getSharedContext().getSchema().currentViewIdentity();
    }
  }

  /**
   * Production plan builder: routes the translated {@link MatchPlanInputs} through the additive
   * {@link MatchExecutionPlanner#MatchExecutionPlanner(MatchPlanInputs) constructor} and builds
   * the plan eagerly, with the walk's positional parameters installed on the planning context so
   * root selection and IndexOrdered cost estimates see bound {@code ?} values (mirrors
   * {@code SQLMatchStatement}). Cache-eligible shapes get/put through {@link GremlinPlanCache};
   * Literal RID-bearing shapes always build uncached.
   *
   * <p>Package-private rather than private so a test can wrap it in a fixture {@link
   * MatchPlanBuilder} that parks between union children: the concurrent-invalidation guard below is
   * only observable when a second thread invalidates mid-build, and a test that reimplemented the
   * guard would pin its own copy instead of this one.
   */
  static GremlinPlanCache.Entry<InternalExecutionPlan> buildPlanEntry(
      DatabaseSessionEmbedded session,
      GremlinToMatchTranslator.TranslationResult translation, CacheScope cacheScope) {
    return buildPlanEntry(session, translation, cacheScope, false);
  }

  private static GremlinPlanCache.Entry<InternalExecutionPlan> buildPlanEntry(
      DatabaseSessionEmbedded session,
      GremlinToMatchTranslator.TranslationResult translation, CacheScope cacheScope,
      boolean reportEmptyClass) {
    assert !translation.isMultiPlan()
        : "single-plan buildPlan helper cannot build a multi-plan translation";
    var generation = cacheScope.generation;
    // The same call permission gates every physical-cache operation, including publication.
    if (!cacheScope.eligible || session.getTxSchemaState() != null
        || !translation.cacheEligible()) {
      return GremlinPlanCache.Entry.owned(
          buildPlanUncached(session, translation, cacheScope.commandTimeout, null), generation);
    }
    var request = translation.fixedEndRequest();
    var fingerprint = request == null
        ? GremlinPlanFingerprint.fingerprint(requireInputs(translation), translation.shaping())
        : request.physicalKey();
    var cache = GremlinPlanCache.instance(session);
    var cached = cache.planEntry(fingerprint, session, cacheScope);
    if (cached != null) {
      return cached;
    }
    String[] emptyClass = reportEmptyClass && cache.canUse(session, cacheScope)
        && canReportEmptyClass(translation, session) ? new String[1] : null;
    var plan = buildPlanUncached(session, translation, cacheScope.commandTimeout,
        emptyClass == null ? null : name -> emptyClass[0] = name);
    if (cache.getInvalidationCounter() == generation) {
      // Fixed-end requests have no MatchPlanInputs or runtime RID list start.
      var listStart = request == null && requireInputs(translation).runtimeRidStarts().values()
          .stream().anyMatch(start -> start.listLength() > 0);
      cache.putInternal(fingerprint, plan, session, cacheScope, listStart);
    }
    // A refused publication can still use a valid template another query stored for this key.
    var stored = cache.peekEntry(fingerprint, session, cacheScope);
    if (stored != null) {
      plan.close();
      return stored;
    }
    if (emptyClass != null && emptyClass[0] != null) {
      return new GremlinPlanCache.Entry<>(plan, generation, cacheScope.view, false, false,
          new GremlinPlanCache.EmptyClassGuard(emptyClass[0], fingerprint));
    }
    return new GremlinPlanCache.Entry<>(plan, generation);
  }

  private static boolean canReportEmptyClass(GremlinToMatchTranslator.TranslationResult translation,
      DatabaseSessionEmbedded session) {
    var inputs = translation.inputs();
    var shaping = translation.shaping();
    if (inputs == null || inputs.hasChecks() || inputs.pattern().numOfEdges != 0
        || inputs.pattern().aliasToNode.size() != 1 || inputs.aliasFilters().isEmpty()
        || OrderedFilterBinding.hasOrderedExpand(shaping)
        || shaping.propertyGroupCount() != null || shaping.accumulateMap()
        || shaping.emitGroupEntries() || inputs.groupBy() != null
        || shaping.listShapingOps().stream().anyMatch(FoldListShapingOp.class::isInstance)
        || inputs.returnItems().stream().anyMatch(item -> item.isAggregate(session))) {
      return false;
    }

    // Several label gates can share one MATCH node, including gates in separate OR arms.
    String label = null;
    for (var contribution : translation.hasContributions()) {
      for (var name : contribution.context().gateClasses()) {
        if (label != null && !label.equals(name)) {
          return false;
        }
        label = name;
      }
    }
    // Without a label gate, the planner decides from the class it actually counts.
    return true;
  }

  private List<InternalExecutionPlan> buildChildPlans(DatabaseSessionEmbedded session,
      GremlinToMatchTranslator.TranslationResult translation, CacheScope scope) {
    return buildChildPlans(session, translation, scope, planBuilder);
  }

  /**
   * Builds every child {@link InternalExecutionPlan} for a multi-plan translation inside the
   * captured schema scope, installs each child's positional
   * parameters onto that child's own context, and closes already-built children if a later child
   * throws. Each child is a single-plan translation: cache-eligible children hit {@link
   * GremlinPlanCache} under their own fingerprint. A root union also collects provenance for
   * publishing its pair of detached templates.
   */
  private static List<InternalExecutionPlan> buildChildPlans(
      DatabaseSessionEmbedded session,
      GremlinToMatchTranslator.TranslationResult translation,
      CacheScope cacheScope,
      MatchPlanBuilder builder) {
    var builtPlans = new ArrayList<InternalExecutionPlan>(translation.childPlans().size());
    try {
      for (var child : translation.childPlans()) {
        var childInputs = child.inputs();
        // Lone post-union count(): push RETURN count(*) into each child so YQL count /
        // CountFromClass / per-child GremlinPlanCache stay available; MultiPlanMatchStep sums.
        if (PostConcatSupport.isPushDownCountOnly(translation.postConcatOps())) {
          childInputs = PostConcatSupport.rewriteToCountStar(childInputs);
        }
        var childTranslation =
            GremlinToMatchTranslator.TranslationResult.singlePlan(
                childInputs,
                translation.boundaryAlias(),
                translation.outputType(),
                translation.returnClass(),
                child.parameters(),
                child.cacheEligible(),
                translation.shaping());
        var childEntry = builder.buildPlanEntry(session, childTranslation, cacheScope);
        var childPlan = childEntry.value;
        // Multi-plan boundaries own every child. Provenance survives invalidation after return.
        if (childEntry.sharedPlanTemplate) {
          childPlan = copySharedChild(session, childPlan, child.parameters());
        }
        // Track ownership before binding, which can fail on an initialized private child.
        builtPlans.add(childPlan);
        if (!child.parameters().isEmpty()) {
          childPlan.getContext().setInputParameters(child.parameters());
        }
      }
      return List.copyOf(builtPlans);
    } catch (RuntimeException | Error e) {
      closePlans(builtPlans, e);
      throw e;
    }
  }

  private static InternalExecutionPlan copySharedChild(DatabaseSessionEmbedded session,
      InternalExecutionPlan template, Map<Object, Object> parameters) {
    if (template.getContext() instanceof BasicCommandContext context
        && context.hasLocalVariableKeys()) {
      throw new IllegalStateException("Shared MATCH template context contains variable keys");
    }
    var isolated = new BasicCommandContext(session);
    isolated.setInputParameters(parameters);
    return template.copy(isolated);
  }

  /**
   * Builds a MATCH plan with the walk's positional parameters installed on the planning context —
   * the same order {@link com.jetbrains.youtrackdb.internal.core.sql.parser.SQLMatchStatement}
   * uses. Root selection and IndexOrdered cost estimates call {@code WHERE.estimate} during
   * planning; without bound {@code ?} values a UNIQUE {@code id = ?} collapses to
   * {@code classCount / 2} and a smaller mid-walk alias (e.g. Forum behind {@code IS DEFINED})
   * can win the root and full-scan. Parameters are also re-installed at execute time on the
   * boundary step; planning needs them first so the cached plan shape is the selective one.
   */
  private static InternalExecutionPlan buildPlanUncached(
      DatabaseSessionEmbedded session,
      GremlinToMatchTranslator.TranslationResult translation,
      @Nullable Long commandTimeout,
      @Nullable java.util.function.Consumer<String> emptyClass) {
    GremlinTranslationMetrics.work(GremlinTranslationMetrics.Work.BUILD);
    var ctx = new BasicCommandContext(session);
    if (commandTimeout != null) {
      ctx.setGremlinCommandTimeout(commandTimeout);
    }
    var observer = GremlinPlanCache.instance(session).beforeUncachedPlanning;
    var request = translation.fixedEndRequest();
    if (request != null) {
      // The only binding is the parent. It belongs to the execution context, not planning.
      if (observer != null) {
        observer.accept(null, ctx);
      }
      return new MatchExecutionPlanner(request).createExecutionPlan(ctx, false, false);
    }
    var inputs = requireInputs(translation);
    // Runtime starts have no planner expression that reads their slot. Keep the storing RID
    // out of the planning context while retaining ordinary parameters needed by cost estimates.
    var planningParameters = new LinkedHashMap<>(translation.inputParameters());
    for (var start : inputs.runtimeRidStarts().values()) {
      planningParameters.remove(start.parameterSlot());
    }
    if (!planningParameters.isEmpty()) {
      ctx.setInputParameters(planningParameters);
    }
    if (observer != null) {
      observer.accept(inputs, ctx);
    }
    var planner = new MatchExecutionPlanner(inputs);
    return emptyClass == null ? planner.createExecutionPlan(ctx, false, false)
        : planner.createGremlinExecutionPlan(ctx, emptyClass);
  }

  private static MatchPlanInputs requireInputs(
      GremlinToMatchTranslator.TranslationResult translation) {
    var inputs = translation.inputs();
    assert inputs != null : "single-plan translation must carry MatchPlanInputs";
    if (inputs == null) {
      throw new IllegalArgumentException(
          "Single-plan translation is missing MatchPlanInputs for boundary build.");
    }
    return inputs;
  }

  private static void closePlans(List<InternalExecutionPlan> plans, Throwable primary) {
    if (primary instanceof NativeRestorationFailure failure) {
      primary = failure.primary;
    }
    for (var plan : plans) {
      try {
        plan.close();
      } catch (RuntimeException | Error closeFailure) {
        if (closeFailure != primary) {
          primary.addSuppressed(closeFailure);
        }
      }
    }
  }

  /**
   * Removes every existing step and installs the boundary step as the traversal's sole step.
   * Raw types are unavoidable here: the strategy receives a {@link Traversal.Admin}{@code <?,
   * ?>} (the {@code TraversalStrategy} contract) but the boundary step's {@code <S, E>} type
   * variables have no concrete binding at this point, so both collapse into the same raw
   * container. {@link GremlinToMatchTranslator.TranslationResult#returnClass()} is the runtime
   * source of truth for the emitted element class.
   */
  @SuppressWarnings({"rawtypes", "unchecked"})
  private static void spliceFromTranslationCache(
      Traversal.Admin<?, ?> traversalRaw,
      GremlinTranslationTemplate.Translate cached,
      Map<Object, Object> bindings,
      com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.ResultShaping shaping) {
    GremlinTranslationMetrics.work(GremlinTranslationMetrics.Work.INSTALL);
    var boundary =
        new YTDBMatchPlanStep(
            traversalRaw,
            cached.returnClass(),
            cached.planTemplate(),
            cached.boundaryAlias(),
            cached.outputType(),
            bindings,
            shaping,
            true);
    installBoundary(traversalRaw, boundary);
  }

  /**
   * Prepares a full-query boundary before replacing the native steps.
   *
   * @param copyOnOpen when {@code true}, {@code plan} is a shared cache template copied on first
   *     open rather than owned by the step
   */
  @SuppressWarnings({"rawtypes", "unchecked"})
  private static void replaceAllStepsWithBoundary(
      Traversal.Admin<?, ?> traversalRaw,
      InternalExecutionPlan plan,
      GremlinToMatchTranslator.TranslationResult translation,
      boolean copyOnOpen) {
    var boundary =
        new YTDBMatchPlanStep(
            traversalRaw,
            translation.returnClass(),
            plan,
            translation.boundaryAlias(),
            translation.outputType(),
            translation.inputParameters(),
            translation.shaping(),
            copyOnOpen);
    installBoundary(traversalRaw, boundary);
  }

  /**
   * Multi-plan splice: replaces every step with one {@link MultiPlanMatchStep} carrying the
   * already-built child plans. The base positional-parameter map stays empty — each child's
   * parameters were installed on that child's own context in {@link #buildChildPlans}.
   */
  @SuppressWarnings({"rawtypes", "unchecked"})
  private static void replaceAllStepsWithBoundary(
      Traversal.Admin<?, ?> traversalRaw,
      List<InternalExecutionPlan> plans,
      GremlinToMatchTranslator.TranslationResult translation) {
    var boundary =
        new MultiPlanMatchStep(
            traversalRaw,
            translation.returnClass(),
            plans,
            translation.boundaryAlias(),
            translation.outputType(),
            translation.shaping(),
            translation.postConcatOps());
    installBoundary(traversalRaw, boundary);
  }

  /** Internal control signal. The public strategy rethrows the original installation failure. */
  private static final class NativeRestorationFailure extends RuntimeException {
    private final RuntimeException primary;

    NativeRestorationFailure(RuntimeException primary, Throwable restoration) {
      super("Native traversal restoration failed", primary);
      this.primary = primary;
      if (restoration != primary) {
        primary.addSuppressed(restoration);
      }
    }
  }

  /**
   * Bounded restoration for built-in traversal mutation. All replacement construction and the
   * identity snapshot finish before mutation. No query execution occurs here. Fatal errors and
   * repeatedly throwing custom mutation methods carry no restoration promise, and never permit
   * native fallback on an unverified traversal.
   */
  @SuppressWarnings({"rawtypes", "unchecked"})
  private static void installBoundary(Traversal.Admin traversal, Step boundary) {
    List<Step> original = List.copyOf(traversal.getSteps());
    try {
      TraversalHelper.removeAllSteps(traversal);
      traversal.addStep(boundary);
    } catch (RuntimeException primary) {
      try {
        TraversalHelper.removeAllSteps(traversal);
        for (var step : original) {
          traversal.addStep(step);
        }
        // addStep can change ids. Identity, traversal ownership and native links are the contract.
        if (traversal.getSteps().size() != original.size()) {
          throw new IllegalStateException("Native step count was not restored");
        }
        for (int i = 0; i < original.size(); i++) {
          var step = original.get(i);
          var previous = i == 0 ? EmptyStep.instance() : original.get(i - 1);
          var next = i + 1 == original.size() ? EmptyStep.instance() : original.get(i + 1);
          if (traversal.getSteps().get(i) != step || step.getTraversal() != traversal
              || step.getPreviousStep() != previous || step.getNextStep() != next) {
            throw new IllegalStateException("Native step relationships were not restored");
          }
        }
      } catch (RuntimeException | Error restoration) {
        throw new NativeRestorationFailure(primary, restoration);
      }
      throw primary;
    }
  }

  @Override
  public Set<Class<? extends ProviderOptimizationStrategy>> applyPrior() {
    return NO_ORDERING;
  }

  @Override
  public Set<Class<? extends ProviderOptimizationStrategy>> applyPost() {
    return NO_ORDERING;
  }

  /**
   * Injection seam for the whole-traversal translation step. Production wires {@link
   * GremlinToMatchTranslator#translate}; tests pass a fixture (or a throwing fixture for the
   * throw-safety net) without a real walker. Named rather than a bare {@code Function} so the
   * call site reads {@code translator.translate(traversal)}, and returns {@code null} to decline
   * rather than an empty {@link java.util.Optional} — the seam is package-private, so a nullable
   * return is simpler than wrapping at the single call site.
   */
  @FunctionalInterface
  interface TraversalTranslator {
    @Nullable GremlinToMatchTranslator.TranslationResult translate(Traversal.Admin<?, ?> traversal);

    /**
     * Translates with the order mode already resolved by the caller. The default
     * ignores the resolved value, which suits every fixture translator in the tests: a fixture
     * returns a fixed result and reads no setting. Production overrides it so the walk and the
     * shape key read one and the same answer.
     */
    @Nullable default GremlinToMatchTranslator.TranslationResult translate(
        Traversal.Admin<?, ?> traversal, @Nullable Boolean orderIncludesMissingKey) {
      return translate(traversal);
    }

    /** Translates with all order settings resolved by the caller. */
    @Nullable default GremlinToMatchTranslator.TranslationResult translate(
        Traversal.Admin<?, ?> traversal,
        @Nullable Boolean orderIncludesMissingKey,
        ResolvedOrderByNullsPlacement orderByNullsPlacements) {
      return translate(traversal, orderIncludesMissingKey);
    }

    /** Carries application-local session and flags. Fixture translators keep their existing seam. */
    @Nullable default GremlinToMatchTranslator.TranslationResult translate(
        Traversal.Admin<?, ?> traversal, @Nullable Boolean orderIncludesMissingKey,
        ResolvedOrderByNullsPlacement nulls, @Nullable Boolean polymorphic,
        TranslationEnvironment environment) {
      return translate(traversal, orderIncludesMissingKey, nulls, polymorphic);
    }

    @Nullable default GremlinToMatchTranslator.TranslationResult translate(
        Traversal.Admin<?, ?> traversal, @Nullable Boolean missing,
        ResolvedOrderByNullsPlacement nulls, @Nullable Boolean polymorphic,
        TranslationEnvironment environment,
        @Nullable RuntimeRidStartEligibility.EligibleStart runtimeStart,
        @Nullable GremlinShapeEncoder.LinkTarget linkTarget) {
      return translate(traversal, missing, nulls, polymorphic, environment, runtimeStart);
    }

    // Fixture translators can inspect the runtime start without handling link-target admission.
    @Nullable default GremlinToMatchTranslator.TranslationResult translate(
        Traversal.Admin<?, ?> traversal, @Nullable Boolean missing,
        ResolvedOrderByNullsPlacement nulls, @Nullable Boolean polymorphic,
        TranslationEnvironment environment,
        @Nullable RuntimeRidStartEligibility.EligibleStart runtimeStart) {
      return runtimeStart == null
          ? translate(traversal, missing, nulls, polymorphic, environment)
          : translate(traversal, missing, nulls, polymorphic, runtimeStart);
    }

    /** Translates with the strategy's resolved polymorphic setting. */
    @Nullable default GremlinToMatchTranslator.TranslationResult translate(
        Traversal.Admin<?, ?> traversal,
        @Nullable Boolean orderIncludesMissingKey,
        ResolvedOrderByNullsPlacement orderByNullsPlacements,
        @Nullable Boolean polymorphic) {
      return translate(traversal, orderIncludesMissingKey, orderByNullsPlacements);
    }

    /** Fixtures stay literal unless they explicitly implement the resolved runtime decision. */
    @Nullable default GremlinToMatchTranslator.TranslationResult translate(
        Traversal.Admin<?, ?> traversal,
        @Nullable Boolean orderIncludesMissingKey,
        ResolvedOrderByNullsPlacement orderByNullsPlacements,
        @Nullable Boolean polymorphic,
        @Nullable RuntimeRidStartEligibility.EligibleStart runtimeRidStart) {
      return translate(traversal, orderIncludesMissingKey, orderByNullsPlacements, polymorphic);
    }
  }

  /**
   * Injection seam for building the MATCH execution plan from translated inputs. Production wires
   * {@link #buildPlanEntry}; real-cache delegates preserve its holder. Private fixtures explicitly
   * return {@link GremlinPlanCache.Entry#owned} so no adapter silently drops shared provenance.
   */
  @FunctionalInterface
  interface MatchPlanBuilder {
    GremlinPlanCache.Entry<InternalExecutionPlan> buildPlanEntry(
        DatabaseSessionEmbedded session,
        GremlinToMatchTranslator.TranslationResult translation,
        CacheScope cacheScope);
  }
}
