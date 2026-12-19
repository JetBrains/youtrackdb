package com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy;

/**
 * A translation-cache key a test may retain so it can observe hashing. Production shapes use
 * {@link GremlinShapeKey}. Identity equality keeps two probes distinct; a subclass that overrides
 * {@link #hashCode()} must keep that hash stable across calls.
 */
class RetainedProbeKey {
}
