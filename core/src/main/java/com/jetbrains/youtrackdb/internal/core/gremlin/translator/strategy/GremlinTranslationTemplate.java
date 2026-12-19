package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.BoundaryOutputType;
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.ResultShaping;
import com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.FixedEndMatchRequest;
import com.jetbrains.youtrackdb.internal.core.sql.executor.match.PlainPlanDecision;
import java.util.List;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import org.apache.tinkerpop.gremlin.structure.Element;

/**
 * Cached outcome of a Gremlin-to-MATCH walk, keyed by {@link GremlinStepWalker#extractShape}. A hit
 * skips the walker: {@link Decline} returns from {@code apply} immediately for non-list shapes.
 * {@link Translate} can keep native execution on a plain non-list hit or splice the stored template
 * with this invocation's harvested bindings. A list hit requires fresh admission and binding proof.
 *
 * <p>The cache wraps each outcome in an identity holder with its generation. The plan template
 * is the closed copy {@link GremlinPlanCache} already stores. The boundary step must not execute
 * or close it; it copies on first {@code openArming()}. The shared decline sentinel is only a
 * payload: each publication gets a distinct holder for guarded removal.
 */
sealed interface GremlinTranslationTemplate {

  /** Two detached templates in execution order. Each uses its own local binding at slot zero. */
  record RootRidUnion(InternalExecutionPlan left, InternalExecutionPlan right)
      implements GremlinTranslationTemplate {
  }

  /** Shared decline payload; the cache gives each publication its own holder. */
  Decline DECLINE = new Decline();

  /** Complete private preparation. A null translation is a deterministic native refusal. */
  record Candidate(int extent, PrivatePrefixDiscovery.Reason reason, Translate translation)
      implements GremlinTranslationTemplate {
  }

  /** The walker declined this shape; {@code apply} returns without mutating the traversal. */
  record Decline() implements GremlinTranslationTemplate {
  }

  /**
   * A recognised single-plan translation. The shaping contains no deferred property operands.
   * The slot count and each contribution's gate, fold mode and ordered roles must agree before
   * rebinding the template with this invocation's MATCH and native-filter operands.
   * A list descriptor describes the slot without retaining its identifiers or binding.
   * A fixed-end request describes a children-link exclusion build without retaining the parent.
   */
  record Translate(
      @Nonnull InternalExecutionPlan planTemplate,
      @Nonnull String boundaryAlias,
      @Nonnull BoundaryOutputType outputType,
      @Nonnull Class<? extends Element> returnClass,
      @Nonnull ResultShaping shaping,
      int bindingCount,
      @Nonnull List<HasBindingContext.Contribution> hasContributions,
      @Nonnull PlainPlanDecision decision,
      int runtimeRidSlot,
      @Nullable FixedEndMatchRequest fixedEndRequest,
      @Nullable RuntimeRidStart runtimeRidList)
      implements GremlinTranslationTemplate {

    Translate(InternalExecutionPlan planTemplate, String boundaryAlias,
        BoundaryOutputType outputType, Class<? extends Element> returnClass,
        ResultShaping shaping, int bindingCount,
        List<HasBindingContext.Contribution> hasContributions, PlainPlanDecision decision,
        int runtimeRidSlot) {
      this(planTemplate, boundaryAlias, outputType, returnClass, shaping, bindingCount,
          hasContributions, decision, runtimeRidSlot, null, null);
    }

    Translate(InternalExecutionPlan planTemplate, String boundaryAlias,
        BoundaryOutputType outputType, Class<? extends Element> returnClass,
        ResultShaping shaping, int bindingCount,
        List<HasBindingContext.Contribution> hasContributions, PlainPlanDecision decision) {
      this(planTemplate, boundaryAlias, outputType, returnClass, shaping, bindingCount,
          hasContributions, decision, -1);
    }
  }
}
