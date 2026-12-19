package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

import static org.assertj.core.api.Assertions.assertThat;

import com.jetbrains.youtrackdb.internal.core.gremlin.GraphBaseTest;
import java.util.HashSet;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.verification.EdgeLabelVerificationStrategy;
import org.junit.Test;

public class PartialNativeStrategyDispositionsTest extends GraphBaseTest {

  /** Every embedded pass after selection and the opt-in verifier have a disposition. */
  @Test
  public void registeredLaterPassesHaveExactlyOneDisposition() {
    var classes = graph.traversal().V().asAdmin().getStrategies().toList().stream()
        .map(Object::getClass).toList();
    int selector = classes.indexOf(GremlinToMatchStrategy.class);
    assertThat(selector).isNotNegative();
    var later = new HashSet<Class<?>>(classes.subList(selector + 1, classes.size()));
    assertThat(later.add(EdgeLabelVerificationStrategy.class)).isTrue();
    assertThat(PartialNativeStrategyDispositions.PASSES.keySet())
        .containsExactlyInAnyOrderElementsOf(later);
    assertThat(PartialNativeStrategyDispositions.PASSES.values())
        .allSatisfy(entry -> assertThat(entry.reason()).isNotBlank());
  }
}
