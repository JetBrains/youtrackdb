package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration;
import com.jetbrains.youtrackdb.internal.core.command.BasicCommandContext;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded;
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded.PartialQueryStartup;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.BoundaryOutputType;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.ResultShaping;
import com.jetbrains.youtrackdb.internal.core.metadata.PrivatePreparationSchemaScope;
import com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.structure.Element;

/** Prepares owned candidate plans without changing the step list. */
final class PrivateCandidatePreparation {

  /**
   * Closed cut-admission evidence for unforced preparation. An applicable valid Declaration
   * supplies exact private cut-admission evidence instead of this set's membership. It does not
   * replace enablement, structural, safety or security checks. Unforced cache identity includes
   * this policy, while declared preparation bypasses shared caches.
   */
  record Policy(Set<Integer> cuts) {
    Policy {
      cuts = Set.copyOf(cuts);
    }

  }

  /**
   * Caller-held invocation context, also suitable for delayed preparation. Root identity is
   * intentional: clones, children and unrelated preparations must not inherit forcing.
   * expectedShape is the complete length-prefixed structural extraction key, not its hash.
   */
  record Declaration(Traversal.Admin<?, ?> root, String expectedShape, int cut) {
    Declaration {
      java.util.Objects.requireNonNull(root);
      java.util.Objects.requireNonNull(expectedShape);
    }
  }

  record CandidateKey(String namespace, Policy policy, boolean oneBulk, boolean sourceState,
      long timeout, GremlinShapeKey shape) {
  }

  record Boundary(String alias, BoundaryOutputType outputType,
      Class<? extends Element> returnClass, ResultShaping shaping) {
  }

  static final class Prepared implements AutoCloseable {

    private final @Nullable Traversal.Admin<?, ?> root;
    private final PrivatePrefixDiscovery.Reason reason;
    private final int extent;
    private final boolean cacheHit;
    private final Map<Object, Object> bindings;
    private final @Nullable Boundary boundary;
    private final int admissionVisits;
    private @Nullable InternalExecutionPlan plan;
    private @Nullable PartialQueryStartup startup;

    Prepared(@Nullable Traversal.Admin<?, ?> root, PrivatePrefixDiscovery.Reason reason, int extent,
        boolean cacheHit, Map<Object, Object> bindings, @Nullable Boundary boundary,
        @Nullable InternalExecutionPlan plan, int admissionVisits) {
      this.root = root;
      this.reason = reason;
      this.extent = extent;
      this.cacheHit = cacheHit;
      this.bindings = bindings;
      this.boundary = boundary;
      this.plan = plan;
      this.admissionVisits = admissionVisits;
    }

    @Nullable Traversal.Admin<?, ?> root() {
      return root;
    }

    PrivatePrefixDiscovery.Reason reason() {
      return reason;
    }

    int extent() {
      return extent;
    }

    boolean cacheHit() {
      return cacheHit;
    }

    Map<Object, Object> bindings() {
      return bindings;
    }

    @Nullable Boundary boundary() {
      return boundary;
    }

    @Nullable ResultShaping shaping() {
      return boundary == null ? null : boundary.shaping();
    }

    @Nullable InternalExecutionPlan plan() {
      return plan;
    }

    int admissionVisits() {
      return admissionVisits;
    }

    @Nullable PartialQueryStartup startup() {
      return startup;
    }

    @Nullable InternalExecutionPlan takePlan() {
      var owned = plan;
      plan = null;
      return owned;
    }

    @Override
    public void close() {
      var owned = takePlan();
      if (owned != null) {
        owned.close();
      }
    }
  }

  private final PrivatePrefixDiscovery discovery;

  PrivateCandidatePreparation(PrivatePrefixDiscovery discovery) {
    this.discovery = discovery;
  }

  Prepared prepare(Traversal.Admin<?, ?> traversal, Policy policy) {
    return prepare(traversal, policy, null);
  }

  Prepared prepare(Traversal.Admin<?, ?> traversal, Policy policy,
      @Nullable Declaration declaration) {
    var applicable = declaration != null && declaration.root() == traversal && traversal.isRoot()
        ? declaration : null;
    var safety = QuerySafetyAdmission.prepare(traversal);
    if (safety == null || safety.reason() != QuerySafetyAdmission.Reason.SAFE) {
      return refusal(PrivatePrefixDiscovery.Reason.SAFETY_VETO, false);
    }
    var session = GremlinToMatchStrategy.resolveSessionIfEnabled(traversal);
    if (session == null) {
      return refusal(PrivatePrefixDiscovery.Reason.DISABLED, false);
    }
    var configuration = session.getConfiguration();
    boolean partialEnabled = configuration != null && configuration.getValueAsBoolean(
        GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_PARTIAL_ENABLED);
    if (!partialEnabled && applicable != null) {
      return refusal(PrivatePrefixDiscovery.Reason.PARTIAL_DISABLED, false);
    }
    return prepareAdmitted(traversal, policy, applicable, safety, session, partialEnabled);
  }

  @Nullable Prepared prepareOrdered(Traversal.Admin<?, ?> traversal,
      DatabaseSessionEmbedded session, long generation, GremlinStepWalker.WalkInputs inputs,
      GremlinShapeExtractor.Extraction extraction, boolean eligible,
      @Nullable GremlinPlanCache.Entry<GremlinTranslationTemplate> resident,
      @Nullable java.util.TreeSet<Integer> completions, boolean reuseOnly) {
    var startup = session.capturePartialQueryStartup();
    try (var scope = PrivatePreparationSchemaScope.open(session)) {
      if (PrivatePreparationSchemaScope.schemaFor(session) != inputs.schema()) {
        // Do not retain a cut proved across two schema views.
        return null;
      }
      var prepared = reuseOnly
          ? reuse(traversal, session, extraction,
              (GremlinTranslationTemplate.Candidate) resident.value, inputs, null)
          : prepareOrderedCold(traversal, session, generation, inputs, extraction,
              eligible, resident, completions);
      if (prepared != null) {
        scope.onReleaseFailure(prepared::close);
        if (reuseOnly && GremlinPlanCache.instance(session).getGeneration() != generation) {
          prepared.close();
          return null;
        }
        if (prepared.plan() != null) {
          prepared.startup = startup;
        }
      }
      return prepared;
    }
  }

  private Prepared prepareOrderedCold(Traversal.Admin<?, ?> traversal,
      DatabaseSessionEmbedded session, long generation, GremlinStepWalker.WalkInputs inputs,
      GremlinShapeExtractor.Extraction extraction, boolean eligible,
      @Nullable GremlinPlanCache.Entry<GremlinTranslationTemplate> rejected,
      @Nullable java.util.TreeSet<Integer> completions) {
    var admission = new SuffixAdmissionFacts(traversal);
    var outcome = discovery.discover(traversal, cut -> true, session,
        inputs, false,
        null, admission, true, completions);
    return finish(traversal, session, generation, inputs, extraction, eligible, rejected,
        admission, outcome, eligible ? extraction.key() : null, true);
  }

  private Prepared prepareAdmitted(Traversal.Admin<?, ?> traversal, Policy policy,
      @Nullable Declaration applicable, QuerySafetyAdmission.Result safety,
      DatabaseSessionEmbedded session, boolean partialEnabled) {
    // Capture before planning or cache reuse. Neither a resident nor installation selects
    // the transaction that will execute this invocation.
    var startup = partialEnabled ? session.capturePartialQueryStartup() : null;
    var cache = GremlinPlanCache.instance(session);
    long generation = cache.getGeneration();
    try (var scope = PrivatePreparationSchemaScope.open(session)) {
      var prepared = prepareCaptured(traversal, policy, safety, session, cache, generation,
          applicable, partialEnabled);
      scope.onReleaseFailure(prepared::close);
      if (prepared.plan() != null && prepared.extent() < traversal.getSteps().size()) {
        prepared.startup = java.util.Objects.requireNonNull(startup);
      }
      return prepared;
    }
  }

  private static void closeAfterFailure(Prepared prepared, Throwable failure) {
    try {
      prepared.close();
    } catch (RuntimeException | Error closeFailure) {
      failure.addSuppressed(closeFailure);
    }
  }

  private Prepared prepareCaptured(Traversal.Admin<?, ?> traversal, Policy policy,
      QuerySafetyAdmission.Result safety, DatabaseSessionEmbedded session,
      GremlinPlanCache cache, long generation,
      @Nullable Declaration declaration, boolean partialEnabled) {
    var inputs = GremlinStepWalker.WalkInputs.capture(traversal);
    if (inputs.polymorphic() == null || inputs.nulls() == null) {
      return refusal(PrivatePrefixDiscovery.Reason.COMPLETE_NATIVE, false);
    }
    var extraction = GremlinShapeExtractor.extractPartial(
        GremlinStepWalker.PRODUCTION_RECOGNISERS, GremlinStepWalker.TRANSPARENT_STEPS,
        traversal, session, inputs);
    if (declaration != null) {
      if (PartialSourceState.repeat(traversal)) {
        return refusal(PrivatePrefixDiscovery.Reason.REPEAT, false);
      }
      var reason = !declaration.expectedShape().equals(extraction.key().toString())
          ? PrivatePrefixDiscovery.Reason.DECLARED_SHAPE
          : declaration.cut() < 1 || declaration.cut() >= traversal.getSteps().size()
              ? PrivatePrefixDiscovery.Reason.DECLARED_DOMAIN
              : new PartialCutRules(traversal.getSteps()).multiPlan(declaration.cut())
                  ? PrivatePrefixDiscovery.Reason.MULTI_PLAN
                  : !extraction.complete() ? PrivatePrefixDiscovery.Reason.DECLARED_SHAPE : null;
      if (reason != null) {
        return refusal(reason, false);
      }
    }
    var admission = new SuffixAdmissionFacts(traversal);
    var key = new CandidateKey("private-candidate-v2:" + admission.signature(), policy,
        safety.oneBulk(), PartialSourceState.configured(traversal),
        inputs.commandTimeout(), extraction.key());
    boolean eligible = declaration == null && traversal.isRoot()
        && !PartialSourceState.repeat(traversal) && session.getTxSchemaState() == null
        && cache.isEnabled() && extraction.complete();
    GremlinPlanCache.Entry<GremlinTranslationTemplate> rejected = null;
    if (eligible) {
      GremlinStepWalker.rejectReservedPrefixLabels(traversal.getSteps());
      var resident = cache.getTranslationEntry(key, session, generation);
      if (resident != null && cache.getGeneration() == generation
          && resident.value instanceof GremlinTranslationTemplate.Candidate candidate) {
        if (!partialEnabled && candidate.translation() != null && candidate.extent() > 0
            && candidate.extent() < traversal.getSteps().size()) {
          // Keep the signed resident for a later enabled invocation, without binding or copying it.
          return refusal(PrivatePrefixDiscovery.Reason.PARTIAL_DISABLED, true, visits(admission));
        }
        // Published planless residents already declined full preparation with partial enabled.
        // They stay native in either mode. Their reasons need not identify where full declined.
        var reused = reuse(traversal, session, extraction, candidate, inputs, admission);
        if (reused != null) {
          if (cache.getGeneration() == generation) {
            return reused;
          }
          reused.close();
        }
        rejected = resident;
      }
    }
    var outcome = discovery.discover(traversal, policy.cuts()::contains, session, inputs,
        true, declaration == null ? null : declaration.cut(), admission, partialEnabled);
    return finish(traversal, session, generation, inputs, extraction, eligible, rejected,
        admission, outcome, key, partialEnabled);
  }

  private Prepared finish(Traversal.Admin<?, ?> traversal, DatabaseSessionEmbedded session,
      long generation, GremlinStepWalker.WalkInputs inputs,
      GremlinShapeExtractor.Extraction extraction, boolean eligible,
      @Nullable GremlinPlanCache.Entry<GremlinTranslationTemplate> rejected,
      SuffixAdmissionFacts admission, PrivatePrefixDiscovery.Outcome outcome,
      @Nullable Object key, boolean partialEnabled) {
    if (outcome.plan() == null) {
      // A full-only refusal does not establish that an enabled invocation would stay native.
      if (eligible && partialEnabled
          && outcome.reason() != PrivatePrefixDiscovery.Reason.PLAN_BUILD_FAILURE
          && outcome.reason() != PrivatePrefixDiscovery.Reason.FULL_SUPPORTED) {
        GremlinPlanCache.putTranslation(key,
            new GremlinTranslationTemplate.Candidate(-1, outcome.reason(), null),
            session, generation, rejected);
        var stored = GremlinPlanCache.instance(session).peekTranslation(key);
        // Remember only a resident that actually stayed planless. A concurrent plan
        // must still be found by the ordered encoding on the next call.
        if (stored instanceof GremlinTranslationTemplate.Candidate resident
            && resident.translation() == null
            && GremlinPlanCache.instance(session).getGeneration() == generation) {
          PlanlessNativeDecisions.remember(session, traversal, key);
        }
      }
      return refusal(outcome.reason(), false, admission.visits());
    }
    Prepared invocation = null;
    GremlinTranslationTemplate.Candidate publication = null;
    try {
      try (outcome) {
        var translation = outcome.translation();
        var prefix = prefix(traversal, extraction, outcome.cut(), inputs);
        boolean agrees = prefix.bindings().size() == translation.inputParameters().size()
            && GremlinToMatchStrategy.matchingLayout(prefix.hasContributions(),
                translation.hasContributions())
            && prefix.propertyMapBulkingCapacity()
                == translation.shaping().propertyMapBulkingCapacity()
            && OrderedFilterBinding.fromExtraction(translation.shaping(), prefix) != null;
        if (eligible && agrees && translation.cacheEligible() && outcome.plan().canBeCached()) {
          // Never publish the private prepared plan or its bound planning context.
          var template = copy(outcome.plan(), new BasicCommandContext(session));
          template.close();
          if (template.canBeCached()) {
            var translate = new GremlinTranslationTemplate.Translate(template,
                translation.boundaryAlias(), translation.outputType(), translation.returnClass(),
                OrderedFilterBinding.unbound(translation.shaping()),
                translation.inputParameters().size(), translation.hasContributions(),
                outcome.decision());
            publication = new GremlinTranslationTemplate.Candidate(
                outcome.cut(), outcome.reason(), translate);
          }
        }
        // A publication loser uses its own complete outcome. It never mixes winner fields.
        GremlinTranslationMetrics.work(GremlinTranslationMetrics.Work.BIND);
        var context = new BasicCommandContext(session);
        context.setInputParameters(translation.inputParameters());
        invocation =
            new Prepared(traversal, outcome.reason(), outcome.cut(), false,
                translation.inputParameters(), new Boundary(translation.boundaryAlias(),
                    translation.outputType(), translation.returnClass(),
                    OrderedFilterBinding.fresh(translation.shaping())),
                copy(outcome.plan(), context),
                admission.visits());
      }
      // Original cleanup and every initialized copy precede cold publication.
      if (publication != null) {
        GremlinPlanCache.putTranslation(key, publication, session, generation, rejected);
      }
      return invocation;
    } catch (RuntimeException | Error failure) {
      if (invocation != null) {
        closeAfterFailure(invocation, failure);
      }
      throw failure;
    }
  }

  @Nullable private static Prepared reuse(Traversal.Admin<?, ?> traversal,
      DatabaseSessionEmbedded session, GremlinShapeExtractor.Extraction extraction,
      GremlinTranslationTemplate.Candidate candidate, GremlinStepWalker.WalkInputs inputs,
      @Nullable SuffixAdmissionFacts admission) {
    var translate = candidate.translation();
    if (translate == null) {
      return refusal(candidate.reason(), true, visits(admission));
    }
    int extent = candidate.extent();
    if (extent <= 0 || extent > traversal.getSteps().size()) {
      return null;
    }
    if (admission != null) {
      var rules = new PartialCutRules(traversal.getSteps());
      if (rules.splitsFold(extent) || rules.splitsOrder(extent) || rules.hasIdentifiers(extent)
          || rules.multiPlan(extent)) {
        return null;
      }
      if (extent < traversal.getSteps().size()
          && (admission.reason(extent) != null
              || SuffixAdmission.output(translate.outputType(), translate.shaping()) != null)) {
        return null;
      }
    }
    GremlinTranslationMetrics.work(GremlinTranslationMetrics.Work.BIND);
    var prefix = prefix(traversal, extraction, extent, inputs);
    if (prefix.bindings().size() != translate.bindingCount()
        || !GremlinToMatchStrategy.matchingLayout(prefix.hasContributions(),
            translate.hasContributions())
        || prefix.propertyMapBulkingCapacity()
            != translate.shaping().propertyMapBulkingCapacity()) {
      return null;
    }
    var shaping = OrderedFilterBinding.fromExtraction(translate.shaping(), prefix);
    if (shaping == null) {
      return null;
    }
    var context = new BasicCommandContext(session);
    context.setInputParameters(prefix.bindings());
    return new Prepared(traversal, candidate.reason(), extent, true, prefix.bindings(),
        new Boundary(translate.boundaryAlias(), translate.outputType(), translate.returnClass(),
            shaping),
        copy(translate.planTemplate(), context), visits(admission));
  }

  private static int visits(@Nullable SuffixAdmissionFacts admission) {
    return admission == null ? 0 : admission.visits();
  }

  private static InternalExecutionPlan copy(InternalExecutionPlan plan,
      BasicCommandContext context) {
    GremlinTranslationMetrics.work(GremlinTranslationMetrics.Work.COPY);
    return plan.copy(context);
  }

  private static GremlinShapeExtractor.Extraction prefix(Traversal.Admin<?, ?> traversal,
      GremlinShapeExtractor.Extraction extraction, int extent,
      GremlinStepWalker.WalkInputs inputs) {
    GremlinTranslationMetrics.work(GremlinTranslationMetrics.Work.RESCAN);
    var steps = traversal.getSteps().subList(0, extent);
    // These checks only read root status and step structure. No suffix clone is needed.
    var orderedExpand = new GremlinShapeExtractor.OrderedExpandEvidence();
    for (var step : steps) {
      orderedExpand.accept(step);
    }
    return extraction.prefix(extent, !orderedExpand.present(),
        PropertyMapBulkingAdmission.capacity(steps, traversal.isRoot(), inputs.permitsGrouping()));
  }

  private static Prepared refusal(PrivatePrefixDiscovery.Reason reason, boolean cacheHit) {
    return refusal(reason, cacheHit, 0);
  }

  private static Prepared refusal(PrivatePrefixDiscovery.Reason reason, boolean cacheHit,
      int admissionVisits) {
    return new Prepared(null, reason, -1, cacheHit, Map.of(), null, null, admissionVisits);
  }
}
