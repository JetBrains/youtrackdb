<!-- workflow-sha: d2dfcc2d44fabd3ac76c5fd7620f1e6013675ad9 -->
# Gremlin-to-MATCH Translator — Design

## Overview

The translator turns the pattern-matching subset of a TinkerPop traversal
into the same in-memory IR that the YouTrackDB SQL parser produces for `MATCH`
statements (`Pattern` + `aliasClasses` + `aliasFilters` + projection
metadata, packaged into a new `MatchPlanInputs` record) and feeds it
directly to `MatchExecutionPlanner` through its additive
constructor `MatchExecutionPlanner(MatchPlanInputs)`. The translator generates no SQL text.
The shared `createExecutionPlan` pipeline chooses MATCH access paths.
It appends the projection, order and limit chain through
`SelectExecutionPlanner.handleProjectionsBlock`. The `GremlinToMatchStrategy` class
implements TinkerPop's `ProviderOptimizationStrategy`. The strategy must recognize the
whole traversal before replacing it with a boundary step such as `YTDBMatchPlanStep`.
It can recognize the traversal step by step or as a complete shape.
Otherwise the native TinkerPop pipeline handles the traversal (D3 all-or-nothing).

A **hybrid** alternative — translating only the longest contiguous prefix
of recognized steps and letting an unrecognized suffix continue natively
over the boundary's emitted traversers — was considered and rejected. It
required cross-boundary output-type negotiation (every native step that
could follow the prefix expects a different payload shape), cross-boundary
label propagation (`as("a")` inside the prefix has to remain reachable for
a downstream `select("a")`), and special-case handling for `path()` —
each surface introducing its own bag of edge cases without proportional
benefit at Phase 1's small recognized set. The all-or-nothing rule
forecloses every one of those problems by removing the boundary as a
splice point. Broader Gremlin coverage instead lands incrementally as
later phases extend the recognized set track by track.

The IR construction is factored into a new shared package
(`internal/core/sql/executor/match/builder/`) consumed by both the new translator and
the existing GQL front-end. GQL is migrated onto the shared builders in the
same Phase 1. Its observable behavior is unchanged.

The design has four moving parts:

1. **Strategy** — the entry point. Idempotent. Runs **before** all three
   pre-existing YTDB half-measure strategies (`YTDBGraphStepStrategy`,
   `YTDBGraphCountStrategy`, `YTDBGraphMatchStepStrategy`). Ordering is
   established the canonical TinkerPop way: each half-measure strategy
   lists `GremlinToMatchStrategy` in its own `applyPrior()` set, so
   TinkerPop's topological sort runs us first. `GremlinToMatchStrategy`
   itself declares `applyPrior() = {}` and `applyPost() = {}`. It still
   runs **after** TinkerPop's structural folders (`IncidentToAdjacentStrategy`,
   `ConnectiveStrategy`, `LazyBarrierStrategy`) so the recognizers see
   the post-fold shapes the table below describes. Walks the step list,
   decides yes/no for the whole traversal, and on yes replaces the
   entire step list with `YTDBMatchPlanStep`. **The old half-measure
   strategies become a fallback path**: when the Gremlin-to-MATCH
   strategy declines, the original step list is preserved verbatim and
   `YTDBGraphStepStrategy` / `YTDBGraphCountStrategy` /
   `YTDBGraphMatchStepStrategy` see it next — they keep delivering
   today's behavior for queries the new translator does not yet cover. The new strategy is therefore additive: every recognized
   shape gains MATCH's planner. Every unrecognized shape is at least as
   well-served as before. Class-count is no longer a decline-on-purpose
   case: `count()` is translated like any other aggregate, and the
   single-class fast path is served by a shared engine-level count
   short-circuit that Phase 1 adds to `MatchExecutionPlanner` (see
   "Aggregation barrier semantics"). `YTDBGraphCountStrategy` stays in the
   fallback set (reordered after the translator, not removed) for the
   count shapes the translator does not yet emit (multi-label,
   non-polymorphic) and for any count-bearing traversal that declines for
   an unrecognized step elsewhere.
2. **Translator** — a `GremlinStepWalker` that iterates
   `Traversal.getSteps()` and, for each step, looks up its runtime
   class in a `Map<Class<? extends Step>, StepRecogniser>` registry.
   The matching recognizer (or none, declining the whole traversal)
   contributes to a shared `WalkerContext` accumulator (pattern builder,
   alias maps, return-projection lists, boundary metadata, anonymous-alias
   generator). Concrete recognizers ship per-track: `StartStepRecogniser`
   (Track 2), `VertexStepRecogniser` and `NoOpBarrierRecogniser` (Track 3),
   `HasStepRecogniser` family (Track 4), and so on through Track 6. The
   walker is recognizer-agnostic — adding a track is "register one more
   recognizer", with no change to the walker, the strategy, or the boundary
   step.
3. **Shared MATCH IR builders** — `MatchPatternBuilder`, `MatchWhereBuilder`,
   `MatchLiteralBuilder`. Pure helpers around the existing IR classes that
   recognizers call to assemble their contribution. The same builders
   replace inline IR construction in `GqlMatchStatement.buildPlan`,
   `GqlMatchStatement.buildWhereClause` (the static helper called by
   `GqlMatchVisitor`), and `GqlMatchStatement.toLiteral`. Gremlin predicate
   values reach `MatchWhereBuilder` already wrapped as parameter slots by
   `WalkerContext.bindParam` (see "Parameter binding"). `toLiteral` embeds
   a literal only for GQL match-filter values and for structural constants.
4. **Boundary step** — `YTDBMatchPlanStep`, plus the `MultiPlanMatchStep`
   subclass for `union(...)` concatenation (Track 6). Each holds one or
   N `SelectExecutionPlan`s and a configured output type. Emits TinkerPop
   `Traverser`s by iterating the plan(s) `ExecutionStream` (via
   `hasNext(ctx)` / `next(ctx)`) and projecting each `Result` into the
   configured payload type.

## Scope: recognized step set

The translator recognizes the Gremlin steps and complete traversal shapes below.
A step that neither a step rule nor a whole-traversal rule accepts makes the strategy
decline the traversal. The native run then uses the Gremlin steps instead of a MATCH plan.

| Category | Gremlin step or traversal | MATCH IR target | Implementation |
|---|---|---|---|
| Vertex source | `g.V()` | `Pattern` with single node, default class `V` | Track 2 |
| Vertex source | `g.V(id)` | as above + `aliasRids[boundary] = SQLRid(id)` | Track 2 |
| Vertex source | `g.V(id1, id2, …)` | as above + `aliasFilters[boundary] = WHERE @rid IN [...]` | Track 2 |
| Edge traversal | `out(label)` / `in(label)` | `addEdge(from, to, OUT/IN, label)` + `addNode(to, "V", null, false)` | Track 3 |
| Edge traversal | `both(label)` | `addEdge(..., BOTH, label)` | Track 3 |
| Edge traversal | `outE(L).inV()` / `inE(L).outV()` (adjacent) | folded by TinkerPop's `IncidentToAdjacentStrategy` to `out(L)` / `in(L)` before our strategy fires; recognizer sees the folded shape | Track 3 |
| Edge traversal | `bothE(L).otherV()` (adjacent) | folded by `IncidentToAdjacentStrategy` to `both(L)` | Track 3 |
| Edge filtering | `outE(L).has(filter)*.inV()` / `inE(L).has(filter)*.outV()` / `bothE(L).has(filter)*.otherV()` (one or more `has(...)` between the edge step and its paired vertex hop) | `EdgeStepRecogniser` peek-ahead collects every adjacent `HasStep` into the edge's filter slot via `SQLMatchPathItem.filter`; the edge gets a translator-minted anonymous alias (`$g2m_edge_N`). Predicates inside the `has(...)` chain follow the same translation table as node-side filters. | Track 3 |
| Filtering | `has(key)` (presence form, single key argument) | `aliasFilters` `key IS DEFINED` via `MatchWhereBuilder.isDefined`. Recognised by **`TraversalFilterStepRecogniser`** (Case A — `__.values(key)` desugar), NOT `HasStepRecogniser`: TinkerPop 3.8.1's DSL encodes bare `has(key)` as `TraversalFilterStep(__.values(key))`, mirror of `hasNot(key)`'s `NotStep(__.values(key))` desugar handled by `NotFilterStepRecogniser`. The operators (`SQLIsDefinedCondition` / `SQLIsNotDefinedCondition`) already exist in YTDB SQL — see "Phase 1 dependency: `IS DEFINED` / `IS NOT DEFINED` operators". `has(key, value)` and `has(key, predicate)` stay on `HasStepRecogniser`. | Track 4 |
| Filtering | `has(key, value)` | `aliasFilters` `key = value` | Track 4 |
| Filtering | `has(key, predicate)` | `aliasFilters` predicate (per "Predicate translation" below) | Track 4 |
| Filtering | `has(label, key, value)` | `aliasClasses[a] = label` + `aliasFilters` `key = value` | Track 4 |
| Filtering | `hasLabel(label)` | folded by `YTDBGraphStepStrategy` into start-step `hasContainers`; `aliasClasses[a] = label` | Track 4 |
| Filtering | `hasLabel(L1, L2, …)` | re-type boundary to the least common vertex ancestor of `{L1,L2,…}` when that ancestor is stricter than `V`; `@class IN` over the named labels (polymorphic: subclass closure). Disjoint trees under `V` keep the `V` root and the IN filter alone. | Track 4 |
| Filtering | `hasId(id)` (single) | `aliasRids[a] = SQLRid(id)` | Track 4 |
| Filtering | `hasId(id1, id2, …)` (multi) | `aliasFilters[a] = WHERE @rid IN [...]` | Track 4 |
| Filtering | `hasNot(key)` | `aliasFilters[a]` `key IS NOT DEFINED` via `MatchWhereBuilder.isNotDefined`. Recognised by **`NotFilterStepRecogniser`** (Case A — `__.values(key)` desugar wrapped in `NotStep`), mirror of `has(key)` handled by `TraversalFilterStepRecogniser`. NOT `IS NULL` — would over-match against properties stored with literal `null` value (TP wrapper keeps those visible as `Property.isPresent() == true`). See "Phase 1 dependency: `IS DEFINED` / `IS NOT DEFINED` operators". | Track 4 |
| Predicate ops | `Compare.eq` / `neq` / `gt` / `gte` / `lt` / `lte` | `SQLBinaryCondition` + corresponding operator | Track 4 |
| Predicate ops | `Contains.within` / `Contains.without` | `SQLInCondition` / `SQLNotInCondition` | Track 4 |
| Predicate ops | `P.between(lo, hi)` | `AND(>=lo, <hi)` — Gremlin's `between` is right-exclusive `[lo, hi)`; YTDB's `SQLBetweenCondition` is closed `[lo, hi]`, so we cannot use it directly | Track 4 |
| Predicate ops | `P.inside(lo, hi)` | `AND(GT lo, LT hi)` | Track 4 |
| Predicate ops | `P.outside(lo, hi)` | `OR(LT lo, GT hi)` | Track 4 |
| Predicate ops | `Text.containing` / `notContaining` (and the equivalent `TextP.containing` / `TextP.notContaining`) | `SQLContainsTextCondition` / `NOT(...)` | Track 4 |
| Logical filters | `AndStep` (`ConnectiveStrategy` form) | Pure-filter children add mandatory boundary filters. Allowed vertex-hop children add flat detached exists checks. Captured flat checks stay flat and child trees pass through whole. An enclosing OR or NOT captures these contributions as one conjunction. Unsupported children decline the whole AND. | Track 4 |
| Logical filters | `OrStep` (`ConnectiveStrategy` form) | Pure-boundary children compose with `MatchWhereBuilder.or(...)` in the boundary WHERE. Hop, exists or detached NOT arms produce a scoped boolean tree. Each arm contains all its filters and checks. Unsupported detached paths or child projections decline the whole OR. | Track 4 |
| Logical filters | `NotStep` | Pure-boundary children use `MatchWhereBuilder.not(...)` in the boundary WHERE. An allowed vertex-hop child adds a flat `notMatchExpressions` entry. A tree-bearing child becomes tree NOT over its complete conjunction. Nested captured checks without a tree-bearing OR and unsupported detached paths decline. | Track 4 |
| Logical filters | `WhereTraversalStep` / `TraversalFilterStep` | Ordinary `where(traversal)` uses `TraversalFilterStep`. Pure filters merge into the boundary filter. Allowed vertex-hop children add detached checks to `existsMatchExpressions`. The `WhereTraversalStep` accept path is currently unreachable. | Track 4 |
| Logical filters | `WherePredicateStep` (`where(P.eq("a"))`) | `WHERE` referencing `$matched.<label>` | Track 4 |
| Step labels | `as(label)` | propagated to most recent `SQLMatchFilter.alias` via `MatchPatternBuilder.alias(...)` | Track 5 |
| Dedup | `dedup()` (no labels) | `info.distinct = true` → `DistinctExecutionStep` | Track 5 |
| Dedup | `dedup(labels...)` | projection over labels + DISTINCT | Track 5 |
| Dedup | `values(k).dedup()` / `valueMap(…).dedup()` | payload identity via `DedupPayloadListShapingOp`; `dedup().by` and prior-label `dedup(a)` decline | Track 5 |
| Projection | `select(label)` | `$matched.<label>` projection (single column) | Track 5 |
| Projection | `select(l1, l2, …)` | multi-column `$matched.*` projection | Track 5 |
| Projection | `select(labels...).by(<recognized by-shape>)` | per-label by-modulator applied to the projected value (one `by(...)` per label, applied in order) | Track 5 |
| Projection | `values(keys...)` | property-extraction projection on current alias (vertex or edge) | Track 5 |
| Projection | `valueMap(keys...)` | nested-map projection (vertex or edge; no Direction endpoints) | Track 5 |
| Projection | `elementMap(keys...)` | keyed map with id/label tokens; edge form also emits `Direction.IN`/`OUT` endpoint maps; keyless form declines | Track 5 |
| Projection | `project(keys...).by(<recognized by-shape>)` | composite map; one `by(...)` per key, applied positionally (TinkerPop semantics) | Track 5 |
| Order | `order().by(key, Order.asc/desc)` | `SQLOrderBy`; missing sort keys remain by default; standard order semantics add `IS DEFINED` (`Order.shuffle` declines) | Track 5 |
| Order | `order().by(<recognized by-shape>, Order.asc/desc)` | by-modulator unwrapped to a field/identity reference, then `SQLOrderBy`; property-key modulators use the order presence policy | Track 5 |
| Pagination | `limit(n)` | `SQLLimit(n)` | Track 5 |
| Pagination | `skip(n)` | `SQLSkip(n)` | Track 5 |
| Pagination | `range(low, high)` | `SQLSkip(low) + SQLLimit(high - low)` | Track 5 |
| Aggregation | `count()` | `RETURN count(*)` (output type `SCALAR`); single-class polymorphic class-count (`g.V()/g.E()[.hasLabel(label)].count()`) routes through the shared engine count short-circuit (`CountFromClassStep`); multi-label and non-polymorphic counts decline to the `YTDBGraphCountStrategy` fallback (see "Aggregation barrier semantics") | Track 5 |
| Aggregation | `sum/min/max/mean(field)` | `RETURN sum(field)` etc. (output type `SCALAR`) | Track 5 |
| Aggregation | `group()` / `group().by(<recognized by-shape>)` (key only) | `GROUP BY` + projection of element-identity list (output type `MAP`) | Track 5 |
| Aggregation | `group().by(<key>).by(<recognized value-side by-shape>)` | second `by(...)` is the value-side accumulator — `__.count()` → `count(*)`, `__.fold()` → `list($currentMatch)`, `__.values(k).count()` → `count(currentAlias.k)`; anything else declines | Track 5 |
| Aggregation | `groupCount()` | `GROUP BY` + `count(*)` (shorthand for `group().by(...).by(__.count())`) | Track 5 |
| Union | `union(traversal...)` (children agree on output type) | one `SelectExecutionPlan` per child, concatenated by `MultiPlanMatchStep` | Track 6 |
| List shaping | `fold()` (terminator) | materialize entire result stream into a single `List<E>`; boundary output type `LIST` (see "List-shaping terminators") | Track 6 |
| List shaping | `unfold()` (terminator after a list-projecting step) | per-`Result` flat-map: if the boundary's projected value is `Iterator`/`Iterable`/`Map`/array, emit one traverser per element; else emit the value unchanged (TP `UnfoldStep.flatMap` semantics) | Track 6 |
| List shaping | `reverse()` (terminator) | per-traverser value transform: `String` → `StringBuilder.reverse().toString()`; `Iterable`/`Iterator`/array → `IteratorUtils.asList` + `Collections.reverse`; else unchanged (TP 3.8 `ReverseStep.map` semantics — NOT stream-order reverse) | Track 6 |
| Pagination | `tail(n)` (terminator) | bounded ring buffer in boundary step: drains the entire input stream keeping the last `n` rows in arrival order, then emits them in arrival order (matches TP `TailGlobalStep` — distinct from `ORDER BY ... LIMIT`, which uses value order) | Track 6 |
| Exclusion | [Exact children-link exclusion traversal](#children-link-exclusion) | `FixedEndMatchRequest` for a candidate scan and one [detached NOT pattern](#requested-match-plan) | `ChildrenExclusion` |

**Transparent steps in the ordinary walker.** `LazyBarrierStrategy` may insert a `NoOpBarrierStep`
between recognized steps. A barrier with positive capacity is transparent to
the step cursor and does not break multi-hop recognition. `barrier(0)` has no
capacity and emits no rows. It reaches normal dispatch and the translation
declines.

## Class Design

```mermaid
classDiagram
    direction TB

    class TraversalStrategy_ProviderOptimizationStrategy {
        <<TinkerPop interface>>
        +apply(Traversal.Admin)
        +applyPrior() Set~Class~
        +applyPost() Set~Class~
    }

    class GremlinToMatchStrategy {
        -INSTANCE GremlinToMatchStrategy
        +apply(Traversal.Admin) void
        +applyPrior() Set~Class~
        +applyPost() Set~Class~
        +instance() GremlinToMatchStrategy
    }

    class GremlinStepWalker {
        -recognizers Map~Class~Step~, StepRecogniser~
        +walk(Traversal.Admin) Optional~MatchPlanInputs~
    }
    class StepRecogniser {
        <<interface>>
        +recognize(Step, WalkerContext) boolean
    }
    class WalkerContext {
        +traversal Traversal.Admin
        +patternBuilder MatchPatternBuilder
        +anonAliasGenerator AnonAliasGenerator
        +anonEdgeAliasGenerator AnonAliasGenerator
        +aliasFilters Map
        +aliasRids Map
        +edgeFilters Map
        +boundParams Map
        +returnItems List
        +returnAliases List
        +returnNestedProjections List
        +boundaryAlias String
        +outputType BoundaryOutputType
        +returnClass Class
        +stepIndex int
        +rebindBoundaryProjection(alias) void
        +bindParam(Object) SQLExpression
    }
    class StartStepRecogniser {
        <<Track 2>>
        +recognize(Step, ctx) boolean
    }
    class VertexStepRecogniser {
        <<Track 3>>
        +recognize(Step, ctx) boolean
    }
    class NoOpBarrierRecogniser {
        <<Track 3 — transparent>>
        +recognize(Step, ctx) boolean
    }
    class HasStepRecogniser {
        <<Track 4>>
        +recognize(Step, ctx) boolean
    }
    class FutureRecognisers {
        <<Tracks 4-6>>
        Logical (And, Or, NotStep with internal branch)
        Dedup, Projection, Order, Pagination
        Aggregation, Union
    }
    class AnonAliasGenerator {
        -counter int
        +next() String
        +isReserved(String) boolean$
    }

    StepRecogniser <|.. StartStepRecogniser
    StepRecogniser <|.. VertexStepRecogniser
    StepRecogniser <|.. NoOpBarrierRecogniser
    StepRecogniser <|.. HasStepRecogniser
    StepRecogniser <|.. FutureRecognisers

    class MatchPatternBuilder {
        +addNode(alias, className, where, optional)
        +addEdge(from, to, dir, label, edgeAlias, edgeFilter, while_, maxDepth)
        +build() PatternIR
    }
    class MatchWhereBuilder {
        +eq(field, value) SQLBooleanExpression
        +op(field, op, value) SQLBooleanExpression
        +in(field, list) SQLBooleanExpression
        +between(field, lo, hi) SQLBooleanExpression
        +containsText(field, sub) SQLBooleanExpression
        +startsWith(field, prefix) SQLBooleanExpression
        +endsWith(field, suffix) SQLBooleanExpression
        +matchesRegex(field, pattern) SQLBooleanExpression
        +and(...) SQLBooleanExpression
        +or(...) SQLBooleanExpression
        +not(SQLBooleanExpression) SQLBooleanExpression
        +wrap(SQLBooleanExpression) SQLWhereClause
    }
    class MatchLiteralBuilder {
        +toLiteral(Object) SQLExpression
    }

    class PatternIR {
        <<value>>
        +pattern Pattern
        +aliasClasses Map
        +aliasFilters Map
    }

    class YTDBMatchPlanStep {
        -plan SelectExecutionPlan
        -outputType BoundaryOutputType
        +processNextStart() Traverser
    }
    class MultiPlanMatchStep {
        -plans List~SelectExecutionPlan~
        -outputType BoundaryOutputType
        +processNextStart() Traverser
    }
    YTDBMatchPlanStep <|-- MultiPlanMatchStep : "Track 6 — union concatenation"

    class MatchExecutionPlanner {
        <<existing, +1 additive ctor>>
        +createExecutionPlan(ctx, prof, useCache) InternalExecutionPlan
        +new(MatchPlanInputs)$ "ADDITIVE: 3 existing ctors preserved"
    }
    class MatchPlanInputs {
        <<record, NEW>>
        +pattern Pattern
        +aliasClasses Map
        +aliasFilters Map
        +aliasRids Map
        +matchExpressions List
        +notMatchExpressions List
        +existsMatchExpressions List
        +returnItems List
        +returnAliases List
        +returnNestedProjections List
        +groupBy SQLGroupBy
        +orderBy SQLOrderBy
        +unwind SQLUnwind
        +limit SQLLimit
        +skip SQLSkip
        +returnDistinct boolean
        +returnElements boolean
        +returnPaths boolean
        +returnPatterns boolean
        +returnPathElements boolean
    }
    class SelectExecutionPlanner {
        <<existing, unchanged>>
        +handleProjectionsBlock(plan, info, ctx, prof)$ void
    }
    class GqlMatchStatement {
        <<existing, refactored>>
        -buildPlan(ctx) GqlExecutionPlan
    }

    TraversalStrategy_ProviderOptimizationStrategy <|.. GremlinToMatchStrategy
    GremlinToMatchStrategy --> GremlinStepWalker : drives
    GremlinStepWalker --> StepRecogniser : dispatches each step
    GremlinStepWalker --> WalkerContext : creates per walk
    StepRecogniser --> WalkerContext : mutates on claim
    WalkerContext --> MatchPatternBuilder : holds
    WalkerContext --> AnonAliasGenerator : holds
    StepRecogniser --> MatchWhereBuilder : uses (predicate / filter recognizers)
    StepRecogniser --> MatchLiteralBuilder : uses (predicate / projection recognizers)
    MatchPatternBuilder --> PatternIR : produces
    GremlinStepWalker --> MatchPlanInputs : builds from ctx
    GremlinToMatchStrategy --> MatchExecutionPlanner : new(MatchPlanInputs).createPlan
    MatchExecutionPlanner --> SelectExecutionPlanner : handleProjectionsBlock (internal)
    GremlinToMatchStrategy --> YTDBMatchPlanStep : creates
    GqlMatchStatement --> MatchPatternBuilder : uses (after refactor)
    GqlMatchStatement --> MatchWhereBuilder : uses (after refactor)
    GqlMatchStatement --> MatchLiteralBuilder : uses (after refactor)
```

The diagram shows three layers:

- **Strategy + translator** (`GremlinToMatchStrategy`, `GremlinStepWalker`,
  `WalkerContext`, and the registry of `StepRecogniser` implementations) —
  TinkerPop side, owns the step iteration and decision-making.
- **Shared MATCH IR builders** (`MatchPatternBuilder`, `MatchWhereBuilder`,
  `MatchLiteralBuilder`) — language-agnostic IR construction. Both the new
  translator and the refactored `GqlMatchStatement` consume them.
- **Existing engine** (`MatchExecutionPlanner`, `SelectExecutionPlanner`,
  the IR classes themselves) — preserved. The only modification is
  **one** new public constructor `MatchExecutionPlanner(MatchPlanInputs)`
  (additive — does not alter the two existing constructors). The
  `handleProjectionsBlock` static helper is invoked by the planner
  internally. The translator does not call it directly.

`PatternIR` is a small value class returned by `MatchPatternBuilder.build()`
encapsulating the three IR pieces the planner expects, so callers do not have
to assemble them from separate getters.

### Recogniser dispatch: `Map<Class<? extends Step>, StepRecogniser>` from day one

The walker stores recognizers in a
`Map<Class<? extends Step>, StepRecogniser>` keyed on the step's runtime
class. For each step the walker calls `map.get(step.getClass())`. If
the result is non-null, the recognizer owns the step. If the lookup
returns `null` — i.e. TinkerPop handed us a `Step` subclass nobody
registered for — the walker treats it as unrecognized and declines the
whole traversal under D3.

**Safe failure on unknown subclasses.** `step.getClass()` returns the
**concrete** runtime class, not any superclass. A future TinkerPop
release introducing `BespokeHasStep extends HasStep` would yield
`map.get(BespokeHasStep.class) → null` and decline cleanly, instead of
silently routing through the generic `HasStep` recognizer via an
`instanceof` near-miss. The decline is the **safe** outcome — the
native TinkerPop pipeline takes over and behavior is preserved. A
quiet acceptance via the parent recognizer would risk wrong IR for a
step shape we never validated. The same property covers YTDB-specific
subclasses we maintain in-tree, e.g. `YTDBHasLabelStep extends HasStep`:
its concrete `getClass()` routes it to `HasLabelStepRecogniser`
deterministically, without an ordering invariant between the two
recognizers.

**One map entry per Step class — variants handled inside the
recognizer.** Each recognizer is responsible for every variant of its
step class internally. `VertexStepRecogniser` covers OUT / IN / BOTH.
`HasStepRecogniser` unpacks `HasContainer`s for property and predicate
shapes.

`NotStepRecogniser` first handles the `hasNot(key)` presence form.
For a logical NOT, it walks the child through `GremlinStepWalker.subWalk`.
A child with a boolean tree from `or()` adds a `MatchBooleanCheck.Not`.
The NOT negates the complete child conjunction, including captured boundary
filters, flat detached checks and the child tree. A pure-filter child without
captured checks adds a negated expression to `aliasFilters[boundaryAlias]`.
An allowed vertex-hop child without captured checks adds a detached
`SQLMatchExpression` to `notMatchExpressions`.

The shared `DetachedChildGrammar` checks children that need detached checks before the
sub-walk commits them. Two recognizers for the same step class trigger a
duplicate-key assertion.

**No-mutation-on-decline discipline.** Every recognizer follows
validate-then-commit: cheap rejection checks first
(`instanceof`, precondition), then compute the translation as a pure
function over `ctx`, only then mutate `ctx` and return `true`. This
keeps internal branches (e.g. `NotStepRecogniser`'s filter-vs-pattern
fork) and shared adapters (e.g. `SubTraversalPredicateAdapter` used
inside the filter branch) free of partial-write hazards. The map
dispatch does not strictly require this discipline at the walker
level — `map.get` returns one recognizer and the walker never tries a
sibling on the same step — but a recognizer that branches internally
still needs it, so the contract stays as a per-recognizer
unit-test invariant
(`SubTraversalPredicateAdapterTest.decline_doesNotCommitPartialStateToOuterContext`
is the canonical example).

**Parallel-track ergonomics.** Each track's PR adds one map entry
under a freshly-imported `Step` subclass — there is no shared key
space to coordinate, so two tracks landing in parallel cannot
conflict by definition (different classes → different keys). The
duplicate-key assertion catches the rare same-class-different-recognizer
case at unit-test time.

`YTDBMatchPlanStep` is the boundary that bridges the YTDB execution stream
back to TinkerPop's traverser-driven model. It carries the configured
output type because the original traversal's terminal step dictates what
TinkerPop's downstream consumers (`.toList()`, `.iterate()`, …) expect.

## Workflow

The diagram shows the ordinary step-by-step path.
When a step fails the initial admission check, the strategy can instead test the
[whole-traversal children-link exclusion rule](#children-link-exclusion).
That rule produces a `FixedEndMatchRequest` rather than walking each step.

```mermaid
sequenceDiagram
    participant Client
    participant TP as TinkerPop traversal
    participant Strat as GremlinToMatchStrategy
    participant Walker as GremlinStepWalker
    participant Recog as StepRecogniser (registry)
    participant Ctx as WalkerContext
    participant Build as Shared builders
    participant MEP as MatchExecutionPlanner
    participant SEP as SelectExecutionPlanner
    participant Step as YTDBMatchPlanStep
    participant Stream as ExecutionStream

    Client->>TP: g.V().has(..).out(..).toList()
    TP->>Strat: applyStrategies()
    Strat->>Strat: idempotency check (find YTDBMatchPlanStep)
    alt fresh traversal
        Strat->>Walker: walk(traversal)
        Walker->>Walker: pre-flight (reserved-prefix label scan)
        loop for each step in traversal
            Walker->>Recog: recognize(step, ctx) [Map.get(step.getClass())]
            alt some recognizer claims
                Recog->>Build: addNode / addEdge / where via shared builders
                Build-->>Recog: SQLMatch* / SQLWhereClause
                Recog->>Ctx: mutate (boundaryAlias, returnItems, …)
                Recog-->>Walker: true
            else no recognizer claims
                Recog-->>Walker: false from every recognizer
                Walker-->>Strat: Optional.empty() — ordinary walk declines
            end
        end
        alt every step recognized
            Walker->>Walker: build MatchPlanInputs from ctx
            Walker-->>Strat: MatchPlanInputs (Pattern + alias maps + return/order/limit)
            Strat->>MEP: new(MatchPlanInputs)
            Strat->>MEP: createExecutionPlan(ctx, prof, useCache=true)
            Note over MEP,SEP: planner internally calls<br/>SEP.handleProjectionsBlock<br/>with populated info
            MEP->>SEP: handleProjectionsBlock(plan, info, ctx, prof)
            SEP-->>MEP: plan with projection / order / limit / etc.
            MEP-->>Strat: SelectExecutionPlan
            Strat->>TP: replaceAllSteps with YTDBMatchPlanStep(plan, outputType)
        else declined (above)
            Note over Strat: native pipeline handles it
        end
    else already translated
        Note over Strat: no-op
    end
    TP-->>Client: traversal ready

    Client->>TP: iterator.next()
    TP->>Step: processNextStart()
    Step->>Stream: hasNext(ctx)
    Stream-->>Step: true
    Step->>Stream: next(ctx)
    Stream-->>Step: Result row
    Step->>Step: project(row, outputType)
    Step-->>TP: Traverser(payload)
    TP-->>Client: result
```

TinkerPop applies strategies once per traversal lifecycle.
The translator ignores a traversal that already has a MATCH boundary.
The ordinary walker converts a TinkerPop step list to a `MatchPlanInputs` record.
That record feeds the `MatchExecutionPlanner(MatchPlanInputs)` constructor (D2).
The planner's shared `createExecutionPlan` chooses MATCH access paths.
It internally invokes `SelectExecutionPlanner.handleProjectionsBlock` (the
call site is inside `MatchExecutionPlanner.createExecutionPlan`, right
after the pattern is finalized) with the fully populated info,
producing the projection / order / limit / skip / group-by / distinct
chain. The strategy does **not** call `handleProjectionsBlock` separately.
A separate call would append the projection steps twice.
Under D3 all-or-nothing, the strategy replaces the whole step list with a boundary
such as `YTDBMatchPlanStep`.
If neither the ordinary path nor the whole-traversal rule recognizes the prepared
traversal, the translator leaves its steps in place for the native pipeline.

The execution phase is straightforward: TinkerPop iterates as usual. The
boundary step pulls one row at a time from `ExecutionStream`, projects
into the configured TinkerPop payload type (Vertex, Edge, Map, value, scalar),
and emits a `Traverser` to whichever caller drives `.toList()` /
`.iterate()` / etc. There are no native steps after the boundary —
`YTDBMatchPlanStep` is the only step in a translated traversal.

## Boundary step output types

Under D3 all-or-nothing the boundary step is the only step in a translated
traversal — it terminates the chain. The TinkerPop payload it emits is
determined by the original traversal's terminal step (the last step in the
input list). The translator pins this on construction via a
`BoundaryOutputType` enum that the boundary step reads at
`processNextStart` time:

| Terminal step                          | `BoundaryOutputType` | Boundary emits |
|---|---|---|
| `g.V()` / vertex hop (Tracks 2–3)      | `ELEMENT`            | TinkerPop `Vertex` |
| `select(label)` / `select(l1, l2, …)` / `valueMap(…)` / `elementMap(…)` / `project(…)` (Track 5) | `MAP` | `Map<String, Object>` |
| `values(key)` single-key (Track 5)     | `SINGLE_VALUE`       | property value |
| `count` / `sum` / `min` / `max` / `mean` (Track 5) | `SCALAR`     | aggregate value |
| `group` / `groupCount` (Track 5)       | `MAP`                | aggregated `Map<K, V>` |
| `fold` (Track 6)                      | `LIST`               | single traverser carrying `List<E>` materialized from the entire result stream |

`unfold`, `reverse`, and `tail` (Track 6) do **not** introduce new
`BoundaryOutputType` values — they post-process whatever upstream
output type the boundary already carries. `unfold` flat-maps each
emitted traverser's projected value. `reverse` per-traverser-transforms
the projected value. `tail` ring-buffers the upstream stream and
re-emits the last `n` rows. Each post-processor is recogniser-pinned
at translation time and the boundary step selects it via a small set
of post-process flags (`unfoldOutput`, `reverseOutput`,
`tailLimit: int?`) — distinct from `dropNullRows`, which is row-level
filtering rather than re-shaping.

Phase 1 ships all five output types — `ELEMENT` from Track 3 (vertex
hops), `MAP` and `SINGLE_VALUE` from Track 5 (projections), `SCALAR`
plus `MAP` from Track 5 (aggregations), and `LIST` from Track 6
(`fold` — see "List-shaping terminators"). Each track pins the output
type
for the terminal step it adds to the recognized set. Track 3 is the
first track that wires a boundary step at all — so the temporal
sequencing is "Track 3 supplies `ELEMENT`, and subsequent tracks supply their
variants" — but every output type is part of Phase 1. The boundary
step's `processNextStart` switches on the `BoundaryOutputType` and
projects each `Result` row accordingly.

There is no cross-boundary output-type negotiation — under all-or-nothing
no native step consumes the boundary's output, so the boundary picks its
payload type from the original traversal's terminal step alone. There is
also no cross-boundary label propagation: TinkerPop `as("a")` labels are
captured as `SQLMatchFilter.alias` inside the MATCH execution, are
projected into the result row when a terminator step (`select`, `project`,
…) references them explicitly, and have no other consumer because no
native step exists past the boundary.

**`path()` is unrecognized in Phase 1.** TinkerPop's `path()` requires
per-step traverser history — every traverser carries a `Path` accumulating
bindings at each visited step. MATCH produces final result rows, not path
histories. Reconstructing a `Path` in the boundary step would materialize
records the user did not ask for. Under D3 all-or-nothing any traversal
containing `path()` is unrecognized and runs natively unmodified. Precise
translation of `path()` is Phase 2 territory.

## List-shaping terminators (Track 6)

`fold`, `unfold`, `reverse`, and `tail` are list-shaping terminators
that the boundary step handles directly when they appear last.
For example, the ordinary walker declines `g.V().fold().unfold().has(...)`.
The [children-link exclusion rule](#children-link-exclusion) recognizes a complete
shape with `fold().flatMap(...)`. It replaces both steps as part of one MATCH plan.
For list-shaping terminators, the recogniser walks back from the terminator: a list-
shaping step may follow any other recognised terminator (vertex hop,
projection, aggregate, group) or sit on its own at the end of the
chain. The recogniser pins both the upstream boundary configuration
(output type + dropNullRows + Track 5 value-level omission rule) and
the post-process flags introduced by the list-shaping step.

**`fold()` — `BoundaryOutputType.LIST`.** TinkerPop semantics
(`FoldStep`): drain the upstream stream, collect every traverser's
value into a `List<E>`, emit a single traverser carrying that list.
Translation: the recogniser sets `outputType = LIST` on the boundary
step. `processNextStart` pulls all upstream `Result` rows, projects
each one through the existing per-output-type logic (vertex /
property / map), appends to an internal `ArrayList`, and on stream
exhaustion emits one traverser carrying the list. Empty input yields
a single traverser carrying an empty list — matching `FoldStep`'s
empty-input behavior (NOT TP's modern `sum`/`min`/`mean` "no
traverser" rule, because `fold` always emits exactly one traverser, even on
empty input). The `dropNullRows` flag composes naturally: a `fold`
applied after an aggregate with `dropNullRows = true` first drops
null cells (per Track 5 aggregate semantics), then folds the
remaining values. If all aggregates drop the row, the fold emits an
empty list. Streaming → batch is intentional: TinkerPop's `fold` has
the same characteristic, so this matches semantics, not just shape.

**`unfold()` — flat-map post-processor.** TinkerPop semantics
(`UnfoldStep.flatMap`): for each input traverser, if the carried
value is `Iterator`, return it. For `Iterable`, return `.iterator()`.
For `Map`, return `entrySet().iterator()`. For an array, return its element
iterator. Otherwise return `IteratorUtils.of(value)`, a single-element
iterator that preserves the value. Translation: the recogniser sets
`unfoldOutput = true` on the boundary step. `processNextStart`
intercepts each upstream emission, calls a small `unfold(value)`
helper that mirrors `UnfoldStep.flatMap`, and emits one traverser per
returned element. The upstream output type is preserved (the boundary
still carries `ELEMENT` / `MAP` / `SINGLE_VALUE` / `LIST`). `unfold`
only expands per-emission cardinality. Common Phase 1 use case:
`g.V().values("phones").unfold()` against a multi-valued `phones`
property — the `SINGLE_VALUE` projection emits a `List<String>` per
vertex. `unfold` expands each list into one traverser per phone
number.

**`reverse()` — per-traverser value transform.** TinkerPop semantics
(`ReverseStep.map` in TP 3.7+): operates on the value inside the
**current traverser**, NOT on stream order. `String` → reversed
string via `new StringBuilder(s).reverse().toString()`.
For `Iterable`, `Iterator` or an array, use `IteratorUtils.asList(o)` then
`Collections.reverse(list)` and return the list. Other values remain unchanged.
Translation: the recogniser sets `reverseOutput = true` on the
boundary step. `processNextStart` applies a `reverse(value)` helper
mirroring `ReverseStep.map` to the projected value before emitting
the traverser. Stream order is untouched. Common Phase 1 use:
`g.V().values("name").reverse()` (reverse each name string).
`reverse` composes with `unfold`: applying `reverse` after `unfold`
reverses each unfolded value (probably a no-op for scalar values).
Applying `unfold` after `reverse` unfolds the reversed list. The
recogniser preserves the declared order — there is no automatic
re-ordering.

**`tail(n)` — bounded ring buffer.** TinkerPop semantics
(`TailGlobalStep`): keep the **last `n`** traversers in arrival order,
drop the rest. Distinct from `ORDER BY … LIMIT`: tail uses arrival
order, not value order, so a `tail(3)` on a stream where the last
three rows arrived "X", "Y", "Z" emits exactly those three in that
order — independent of how X/Y/Z compare under any sort key.
Translation: the recogniser sets `tailLimit = n` on the boundary
step. `processNextStart` drains the entire upstream stream into a
bounded `ArrayDeque<E>` of capacity `n` (`pollFirst` on overflow),
then emits the deque's contents in `pollFirst` order on stream
exhaustion. Streaming → batch is unavoidable: `tail` cannot know the
last `n` rows without seeing all of them. `n = 0` emits nothing
(matches TP). `n < 0` declines (matches TP's
`IllegalArgumentException` contract — under D3 we decline rather
than throw to preserve the native fallback). `tail` composes with
`fold` only if `tail` is upstream of `fold` (semantic order: keep
last n then fold) — since both are terminators, this composition is
**not** expressible in Phase 1 (only one terminator per translated
traversal). Mid-stream `tail` (e.g. `g.V().tail(3).out()`) declines
under D3 all-or-nothing.

**Phase 1 composition rules.** At most one **terminator** list-shaping
step (`fold` / `tail`) appears in a translated traversal, immediately
after the prior terminator (vertex hop / projection / aggregate /
group / union). It may optionally be combined with post-processor
list-shaping steps (`reverse` / `unfold`) which transform the
terminator's output without producing a separate result stream. Two
list-shaping steps in sequence are accepted only when the composition
preserves single-terminator-with-post-processing semantics:
`fold().unfold()` is a no-op (collect then expand) but is rejected
because two terminators violate the single-boundary rule.
`reverse().unfold()` and `unfold().reverse()` are accepted as
post-processor chains and the recogniser sets both flags. The
boundary step applies post-processors in **declared order**: tail →
fold/unfold/reverse in their original order. There is no automatic
re-ordering. The recogniser fails the composition if the declared
order cannot be reproduced (e.g. `fold().tail(3)` would require a
two-phase boundary which Phase 1 does not implement — Phase 1
declines this shape).

**Track 5 commitment: absent vs null-valued properties in `MAP` /
`SINGLE_VALUE` output.** YTDB's record layer distinguishes *absent*
(property does not exist on the entity) from *null-valued* (property
exists with literal `null` value). andrii0lomakin confirmed in PR
#1038 review that the team intentionally keeps this distinction (does
**not** unify the two states at the storage layer). The YTDB TP
wrapper preserves the distinction too: `YTDBElementImpl.readFromEntity`
(`core/.../gremlin/YTDBElementImpl.java:128-139`) calls
`EntityImpl.getPropertyAndType(key)`, which returns `null` only when
the property is absent (`EntityImpl.java:488-491` —
`entry == null || !entry.exists()`). A null-valued property returns
a non-null `ValueAndType` wrapper carrying `value=null` and the
declared `type`. The wrapper then either returns `propFactory.empty()`
(absent → TP `Property.isPresent() == false`) or constructs a real
`YTDBProperty` with `value=null` and a non-null `key` (null-valued →
TP `Property.isPresent() == true`).

Native TinkerPop projections therefore see the two states **differently**:

| Vertex state | `vertex.property("foo")` | `valueMap()` includes "foo"? | `values("foo")` emits? |
|---|---|---|---|
| `foo` absent | `VertexProperty.empty()` | NO | NO traverser |
| `foo` set to literal `null` | `YTDBProperty(key="foo", value=null)` — `isPresent() == true` | YES, with `[null]` (or wrapped accordingly) | YES, one traverser carrying `null` |
| `foo` set to non-null value `v` | `YTDBProperty(key="foo", value=v)` — `isPresent() == true` | YES, with `[v]` | YES, one traverser carrying `v` |

YTDB MATCH projects `alias.key` through `Result.getProperty`, which
returns `null` for both absent **and** null-valued properties (the
query-layer accessor does collapse the two states even though the
record layer keeps them distinct — see `BasicResult.getProperty` and
`ResultInternal.java:460-476`). Without compensation, a MATCH
projection would over-collapse and emit `{foo: null}` for both states
where native emits `{foo: [null]}` for the present-but-null case and
omits the key entirely for the absent case.

**Track 5 MUST distinguish the two states at the projection layer**
to preserve TP-equivalent output:

- `valueMap(keys…)` / `elementMap(…)`: query the entity (not just
  `Result.getProperty`) so the projection knows whether the property
  is absent or present-with-null. Use `EntityImpl.hasProperty(key)`
  (already exposed via the `Entity` view of the matched alias) to
  classify: absent → omit the key from the projected map. Present
  (including value=null) → include the key with its value. Regression
  tests MUST pin: (a) vertex with `foo` set to null surfaces as a map
  with `foo` entry carrying `null` (matching native), (b) vertex with
  `foo` absent surfaces as a map without the `foo` key.
- `values(key)` (single-key): native emits one traverser per **present**
  property occurrence, including those with value=null. Track 5 sets
  the boundary post-processor to drop only the **absent** rows (via
  `hasProperty(key)` check), letting null-valued rows through with
  the null traverser-value. This is **not** the existing `dropNullRows`
  flag (which checks the projected value for null). It is a new
  `dropOnAbsent` flag that queries the entity layer for presence.
- `select(label)` / `select(labels…).by("key")` /
  `project(keys…).by("key")`: an absent property makes the modulator's
  `TraversalProduct` nonproductive. An absent nonproductive select key
  drops the row. An absent productive select key emits `null`.
  Present-with-null bindings also emit `null`. Phase 1 only emits
  `select`/`project` against aliases the recogniser binds during
  translation. Track 5 uses `hasProperty(key)` to distinguish absence
  from a present property whose value is `null`.

This commitment is **load-bearing**: without the entity-layer presence
check, MATCH projections silently merge two states that TP keeps
separate, producing a different multiset on data with literal-null
properties. Track 5 owns the implementation. The `IS DEFINED` /
`IS NOT DEFINED` operators added in Track 1 (see "Phase 1
dependency") share the same underlying entity-presence check, so the
two tracks coordinate on the helper.

## Phase 1 dependency: `IS DEFINED` / `IS NOT DEFINED` operators

Track 4's `has(key)` / `hasNot(key)` mappings require a YTDB SQL
operator that distinguishes *absent* (property does not exist on the
record) from *present-with-null-value* (property exists, value is
literal `null`). The existing `IS NULL` / `IS NOT NULL` operators
only inspect the projected value — they cannot see the record-layer
state — so a `WHERE foo IS NULL` filter over-matches against
vertices that have `foo` set to `null` (which TP `hasNot` would not
match, because TP `Property.isPresent()` returns `true` for null-
valued YTDB properties — see "Track 5 commitment" above for the
wrapper-level evidence). lpld raised this on the PR #1038 review at
line 95 ("`prop IS NULL` and `hasNot(prop)` are not equivalent").
andrii0lomakin confirmed the team's "do not unify" position. lpld
followed up with the suggestion to introduce `IS DEFINED` /
`IS NOT DEFINED` operators.

**The operators already exist in YTDB SQL.** Auditing the codebase
during PR #1038 review surfaced that `core/src/main/grammar/YouTrackDBSql.jjt`
already has `IsDefinedCondition` / `IsNotDefinedCondition` productions
(lines 2897-2913: `Expression() <IS> <DEFINED>` / `Expression() <IS> <NOT>
<DEFINED>`), with matching AST classes
`core/src/main/java/com/jetbrains/youtrackdb/internal/core/sql/parser/SQLIsDefinedCondition.java`
and `SQLIsNotDefinedCondition.java`. Their `evaluate(Identifiable, ctx)`
and `evaluate(Result, ctx)` routes call `expression.isDefinedFor(...)` —
the entity-presence primitive that distinguishes absent from
null-valued at the record layer, exactly what Track 4 / Track 5 need.
`isIndexAware` returns `false` because presence predicates cannot use value-keyed indexes.

**Phase 1 adopts these existing operators.** No grammar edit, no new
AST classes, no new evaluator — only `MatchWhereBuilder` factory
methods wrapping the existing AST nodes for the Gremlin translator
to call. The earlier design draft prescribed adding the operators
from scratch. The audit shortcut shrinks Track 1's scope substantially.

**Scope of the integration** (owned by Track 1, the shared MATCH IR
builder track):

1. **`MatchWhereBuilder.isDefined(String field)` factory** that
   constructs an `SQLIsDefinedCondition`, wires the `SQLExpression`
   child to point at `field` on the boundary alias, and returns it
   as a `SQLBooleanExpression`. Parallel `isNotDefined(String field)`
   wraps `SQLIsNotDefinedCondition`.
2. **Builder-level unit tests** pinning round-trip behavior:
   `builder.isDefined("foo")` renders to `"foo is defined"`,
   `isNotDefined("foo")` renders to `"foo is not defined"`. The
   existing parser and evaluator are already exercised by SQL-side
   tests, so Track 1 does not need to re-test them — only the builder
   wrappers.
3. **GQL exposure unchanged.** GQL's MATCH grammar consumes the same
   `YouTrackDBSql.jjt` parser as YTDB SQL, so the operators are
   already reachable via raw SQL strings (and have been for as long
   as the grammar productions existed). GQL refactor onto the shared
   builder does not need to add `isDefined` / `isNotDefined` callers
   unless a specific GQL feature requires them.

The integration is **the only Track 1 surface change beyond the
shared-builder package itself**. It does not modify
`MatchExecutionPlanner`, the grammar, the AST layer, or any
evaluator — only the builder package gains two new factory methods.

## Predicate translation

`GremlinPredicateAdapter` is the chokepoint between TinkerPop's predicate
algebra and `SQLBooleanExpression`. The mapping is mostly mechanical, but
several edge cases require care.

**`has` step variants.** Gremlin has multiple `has*` step shapes. The
recognizer unpacks each `HasContainer` (the per-key predicate carrier
inside a `HasStep`) and routes:

- `has(key, value)` → `HasContainer{key, P.eq(value)}` → `aliasFilters[a]`
  with `WHERE a.key = value`.
- `has(key, P.gt(10))` → `HasContainer{key, P}` → predicate adapter
  produces the `SQLBinaryCondition(a.key, GT, 10)`.
- `has(label, key, value)` → two `HasContainer`s (`T.label = label` plus
  the property predicate) → class lands on `aliasClasses[a]`, predicate
  on `aliasFilters[a]`.
- `hasLabel(label)` → `HasContainer{T.label, label}`. In practice
  `YTDBGraphStepStrategy` folds adjacent `hasLabel(...)` into the start
  step's `hasContainers` before our strategy fires. The start-step
  recognizer sees it there and pins `aliasClasses[a] = label`. A
  non-folded `hasLabel` step elsewhere routes through the same
  `aliasClasses[a]` slot.
- `hasLabel(L1, L2, …)` → one `~label` within-container. Re-types the
  boundary to the least common vertex ancestor of the named classes when
  that ancestor is stricter than `V`, and contributes `@class IN [...]`
  (polymorphic mode expands each label's subclass closure first).
- `hasId(id)` (single) → `HasContainer{T.id, id}` → `aliasRids[a]` (the
  planner's single-RID fast path that resolves to `SELECT FROM #X:Y`).
- `hasId(id1, id2, …)` (multi) → `aliasFilters[a]` `WHERE @rid IN [...]`
  (same routing the start step uses for `g.V(id1, id2, …)` because
  `aliasRids` is single-RID-per-alias by SQL grammar).
- `hasNot(key)` → `key IS NOT DEFINED` predicate via the new operator
  (Track 1 — see "Phase 1 dependency: `IS DEFINED` / `IS NOT DEFINED`
  operators" and the dedicated paragraph below).

Multiple HasContainers on the same `HasStep` AND together via
`MatchWhereBuilder.and(...)` before merging into the alias's
`aliasFilters` slot.

**Compare predicates** (`Compare.eq/neq/gt/gte/lt/lte`) map 1:1 to YTDB
operators:

| TinkerPop | YTDB |
|---|---|
| `Compare.eq` | `SQLEqualsOperator` |
| `Compare.neq` | `SQLNeOperator` |
| `Compare.gt` | `SQLGtOperator` |
| `Compare.gte` | `SQLGeOperator` |
| `Compare.lt` | `SQLLtOperator` |
| `Compare.lte` | `SQLLeOperator` |

**NULL and collection comparison semantics.** TinkerPop and YTDB diverge
on a few corner cases that the recognizer must intercept. The truth
table below was verified against `gremlin-core-3.8.1` (which routes
`Compare.eq` through `GremlinValueComparator.COMPARABILITY.equals` —
classifies operands by `Type` priority enum so `Number` and `List` are
incomparable) and against
`core/.../sql/operator/QueryOperatorEquals.java` (lines 63-69 auto-unbox
a singleton collection against a scalar, while lines 71-73 short-circuit
`null` operands to `false`). `SQLNeOperator` is defined as
`!QueryOperatorEquals.equals(...)`, which inverts the null result and
keeps the singleton-unbox path.

| Predicate | Field value | TinkerPop | YTDB raw | Diverges? |
|---|---|---|---|---|
| `P.eq(null)` | `null` | TRUE | FALSE | **yes** — TP keeps, YTDB drops |
| `P.eq(null)` | non-null | FALSE | FALSE | no |
| `P.neq(null)` | `null` | FALSE | TRUE | **yes** — TP drops, YTDB keeps |
| `P.neq(null)` | non-null | TRUE | TRUE | no |
| `P.eq([a])` (size 1) | scalar `a` | FALSE (type mismatch) | TRUE (singleton unboxed) | **yes** |
| `P.eq([a])` (size 1) | list `[a]` | TRUE | TRUE | no |
| `P.eq([a, b])` (size ≥2) | any | structural | structural | no |
| `P.eq([])` (size 0) | any | typically FALSE | typically FALSE | no |
| `P.neq([a])` (size 1) | scalar `a` | TRUE | FALSE | **yes** |
| `Contains.within([a])` | scalar `a` | TRUE | TRUE | no |

The auto-unbox branch in `QueryOperatorEquals.equals` (lines 63-69) is
guarded by `col.size() == 1` AND `the other operand is not a
Collection` — so it fires only for the **singleton-collection-vs-scalar**
shape. Non-singleton collection literals (`[a, b]`, `[]`) fall through
to `iLeft.equals(right)` which is Java `List.equals` — structural and
order-sensitive, matching the structural list-equality `COMPARABILITY`
uses internally for `Iterable` operands on the TinkerPop side. Both
engines agree on every non-singleton row above.

Recognizer rules that close the divergence:

- **`P.eq(null)` / `P.neq(null)`**: rewrite to `field IS NULL` /
  `field IS NOT NULL`. The `IS NULL` predicate is a three-valued check
  that returns the boolean Gremlin expects: TRUE when the field is null
  (for `eq`) or non-null (for `neq`), FALSE otherwise. Without the
  rewrite, `field = null` and `field != null` would route through
  `QueryOperatorEquals.equals(..., null, ...)` which returns FALSE for
  both branches, producing the wrong boolean in exactly one subcase per
  predicate (rows with `field = null`).
- **`P.eq(Collection)` / `P.neq(Collection)`** — **narrow decline by
  collection size** (Phase 1):
  - `coll.size() == 1` (singleton literal): **decline under D3
    all-or-nothing**. This is the only configuration where the auto-
    unbox in `QueryOperatorEquals.java:63-69` fires, and we cannot
    distinguish at translation time whether the field will be scalar
    or collection-typed at runtime (schema-less / mixed-mode classes
    can hold either). Native TinkerPop evaluates the predicate
    against the in-memory traverser and gets the right answer.
  - `coll.size() != 1` (empty literal or multi-element literal):
    translate normally to `field = listLiteral` / `field != listLiteral`.
    Both engines fall through to `iLeft.equals(right)` / Java
    `List.equals` (YTDB) and the structural list-equality `COMPARABILITY`
    uses internally for `Iterable` operands (TP) — both are structural
    and order-sensitive, same result.
  - Phase 2 narrows the decline further with **schema-aware rewrite**
    when the field's `PropertyType` is statically known:
    - `STRING` / `INTEGER` / `LONG` / `DOUBLE` / ... (scalar types) +
      `P.eq([a])` → emit literal `false` (TP returns FALSE for
      scalar-vs-list, so the predicate is a known-false filter).
    - `STRING` / scalar + `P.neq([a])` → emit literal `true`.
    - `EMBEDDEDLIST` / `LINKLIST` / `EMBEDDEDSET` / `LINKSET` (collection
      types) + `P.eq([a])` → emit `field = listLiteral` (both engines
      structural, no unbox).
    - Schema-less (no `PropertyType` on the property) → fall back to
      Phase 1 decline.
    The schema-aware rewrite hooks the same path Phase 2 will need
    for other type-aware optimizations (typed index lookup, RID
    range narrowing for collection-typed properties), so it lands
    naturally with that work — not as a one-off.
  This rule applies whether the value comes from `P.eq(coll)` directly
  or from a one-element argument list — the BiPredicate is still
  `Compare.eq`.
- **`Contains.within(coll)` / `Contains.without(coll)`**: keep the
  current translation to `SQLInCondition` / `SQLNotInCondition`.
  `Contains.within.test(a, [a])` checks membership (`a in [a]` →
  TRUE), and YTDB's `SQLInCondition` also tests membership — same
  semantics, no auto-unbox path involved. Single-element collection
  arguments are handled correctly without rewrite.

A Phase 1 regression-test pin in Track 4 (Cucumber feature or unit
test on the recogniser) MUST cover:
- `eq(null)` and `neq(null)` against a null-valued property — assert
  the translated MATCH returns the same multiset as native.
- `eq([a])` and `neq([a])` (size-1 literal) against a scalar property
  equal to `a` — assert the recogniser declines and Phase 1 falls back
  to native.
- `eq([a, b])` (size-2 literal) against a list-typed property equal to
  `[a, b]` — assert the translated MATCH returns the same multiset
  (translation path, not decline).
- `eq([])` (empty literal) against any property — assert the translated
  MATCH returns the same multiset (translation path, not decline).

Phase 2 adds schema-aware rewrite tests for the typed-property
configurations once the schema-aware rewrite path lands.

**Contains predicates**: `Contains.within` → `SQLInCondition` with the
`SQLCollection` populated from the predicate's value (which is always a
`Collection`). `Contains.without` → `SQLNotInCondition`.

**Composite `P` instances** (`P.and(p1, p2)`, `P.or(p1, p2)`, `P.not(p)`)
recurse: each child predicate is translated independently, then composed
via `MatchWhereBuilder.and/or/not`. This makes `P.inside` and `P.outside`
straightforward — they translate to `AND(>lo, <hi)` and `OR(<lo, >hi)`
respectively (note both are strict on both ends — Gremlin's `inside`
and `outside` are open intervals).

`P.between(lo, hi)` is the one composite where naïve composition would
go wrong: Gremlin's `between` is **right-exclusive** `[lo, hi)`
(matches `x >= lo AND x < hi`), but YTDB's `SQLBetweenCondition` is the
SQL-standard **closed** interval `[lo, hi]` (matches `x >= lo AND x <= hi`).
A direct translation to `SQLBetweenCondition` would over-match by one
boundary value on the high end, returning a different multiset from
the native pipeline. The recognizer therefore translates `P.between`
to `AND(>=lo, <hi)` — two `SQLBinaryCondition`s composed by
`MatchWhereBuilder.and(...)` — and **never** emits a
`SQLBetweenCondition`. The `MatchWhereBuilder.between(...)` factory
is reserved for callers (GQL) that already enforce the closed-interval
semantics. The Gremlin path does not call it.

**`TextP` predicates** (the modern TinkerPop entry point for string
predicates: `TextP.containing`, `TextP.startingWith`, `TextP.endingWith`,
their `not*` variants, plus `TextP.regex` / `TextP.notRegex` on newer
TinkerPop). All translate in Phase 1:

| Predicate | YTDB target |
|---|---|
| `TextP.containing(sub)` | `SQLContainsTextCondition(field, sub)` |
| `TextP.notContaining(sub)` | `NOT(SQLContainsTextCondition(field, sub))` |
| `TextP.startingWith(p)` | range `field >= p AND field < p⁺` via `MatchWhereBuilder.startsWith` |
| `TextP.notStartingWith(p)` | `NOT(field >= p AND field < p⁺)` |
| `TextP.endingWith(s)` | `SQLEndsWithCondition(field, s)` via `MatchWhereBuilder.endsWith` |
| `TextP.notEndingWith(s)` | `NOT(SQLEndsWithCondition(field, s))` |
| `TextP.regex(r)` | `SQLMatchesCondition(field, r)` in find mode via `MatchWhereBuilder.matchesRegex` |
| `TextP.notRegex(r)` | `NOT(SQLMatchesCondition(field, r))` in find mode |

`SQLContainsTextCondition` evaluates via `String.indexOf(sub) > -1` after
applying the field collate to both operands, so the substring search
matches TinkerPop's `TextP.containing` on the `default` collation and
follows the property collation otherwise (see the collation note below).
All of these targets are String-only. For a non-String
field the recognizer declines and under D3 all-or-nothing the whole
traversal declines. The legacy `Text` algebra (pre-TextP) routes through
the same translation by sharing the same `BiPredicate` instances inside
`P`.

**Why not `LIKE`.** The obvious target for prefix and suffix would be
`SQLLikeOperator`, but it diverges from TinkerPop on two axes and is not
used here. Its engine `QueryHelper.like` lowercases both operands
(`QueryHelper.java:39-40`), so `LIKE` is unconditionally case-insensitive
and ignores the property collation, whereas the range form below respects
it (case-sensitive on the `default` collation, as `TextP.startingWith` is
by default). It also rewrites a user's literal `%` / `?` into
wildcards with no escape path (`QueryHelper.java:55-56`), so a prefix
like `"50%"` silently becomes a pattern. And `LIKE` is never index-aware:
`SQLBinaryCondition.findIndex` wires only `=`, contains-key, and range
operators, and `SQLLikeOperator.isRangeOperator()` is `false`, so even a
case-sensitive `LIKE` would full-scan.

**`startingWith` → range (index-aware, collation-respecting).** A prefix
match is a half-open range: `startingWith(p)` selects exactly the strings
in `[p, p⁺)`, where `p⁺` is `p` with its last code point incremented.
`MatchWhereBuilder.startsWith` emits `field >= p AND field < p⁺`, two
range conditions. Range operators are index-aware
(`SQLBinaryCondition.java:668`, gated by `allowsRangeQueries()`), so a
B-tree index on the field turns this into a prefix range scan, the
high-value optimization.

The range **respects the property collation** rather than forcing
case-sensitivity. `SQLBinaryCondition` applies the field's collate to both
operands (`SQLBinaryCondition.java:101-107`) and the index is ordered by
that same collate, so the prefix match follows whatever case rule the
property declares: case-sensitive on the `default` collation (matching
`TextP.startingWith`'s default Gremlin semantics), case-insensitive on a
property declared `ci`. Schema-level collation is a deliberate extension
of the Gremlin spec: every property is `default` / case-sensitive unless
it opts into `ci`, so the spec semantics hold by default and `ci` matching
is the intended behavior when a property declares it. This is consistent
with `between` / `inside` / `outside`, which decompose into the same
collation-aware range conditions, and with `eq` / `gt` / …, which native
Gremlin already routes through collation-aware SQL. The translator does
**not** need to read the collation to choose a comparison mode. The engine
applies it at evaluation and index-lookup time. Respecting the collation
rather than declining on it also keeps the index optimization on `ci`
properties: a `ci`-ordered index runs a `ci` prefix range scan, so
`startingWith` is index-accelerated on every collation, not only
`default`. A strict case-sensitive rule would have declined on `ci` and
forfeited the index there, exactly the case the review flagged as a
critical optimization.

The recognizer still reads the schema only to confirm a declared String
property. It **declines** when the class is schema-less or the property is
undeclared (type unknown), or when `p` is empty (the upper bound `p⁺` is
undefined for an empty prefix), falling back to the native pipeline as
today.

**`endingWith` / `containing` → collation-aware full-scan filters.
`regex` → case-sensitive full-scan filter.** A suffix, substring, or regex
is not a contiguous range, so none can use an index. All three evaluate as
filters during the scan, the same cost the native pipeline pays. They
translate in Phase 1 to avoid the D3 trigger: declining one string
predicate would decline the **whole** traversal to the native
left-to-right pipeline, forfeiting MATCH's cost-based scheduling, prefetch,
and hash anti-joins on every other hop. `endingWith` needs a new AST node
`SQLEndsWithCondition`. `regex` needs a find-mode flag on
`SQLMatchesCondition` (`Matcher.find()`, TinkerPop's partial-match
semantic, instead of `matches()` whole-string). Neither exists in YTDB
today (see decision D-TEXT-OPS in the plan). Both report
`isIndexAware() == false`.

`endingWith` and `containing` **respect the property collation**, like the
range predicates: `SQLEndsWithCondition` and the existing
`SQLContainsTextCondition` apply the field collate to both operands before
`String.endsWith` / `String.indexOf`, so they match case-sensitively on
the `default` collation (TinkerPop's default) and case-insensitively on a
property declared `ci`. The collate runs at evaluation time on each
scanned record rather than through an index. The resulting case rule is
the one `eq` / `gt` / `startingWith` already apply. Because
`SQLContainsTextCondition` is the existing `CONTAINSTEXT` operator, adding
the collate transform also makes SQL `CONTAINSTEXT` collation-aware: a
no-op on the `default` collation (case-sensitive, unchanged) and
case-insensitive on `ci` properties, matching how `=` / `LIKE` already
treat `ci`. `regex` stays case-sensitive on every property because
collate-transforming a regex pattern would change its meaning (lowercasing
`[A-Z]` is a different expression), so `SQLMatchesCondition` compares
directly and is collation-blind.

**Custom user predicates** — TinkerPop allows users to extend `P<T>` with
their own `BiPredicate`. We cannot translate arbitrary code. Detection: if
`P.getBiPredicate()` is not an instance of `Compare`, `Contains`, `Text`, or
a recognized YTDB-side predicate, decline.

**`hasNot(key)` and `has(key)` (bare presence forms)**: both desugar to
`__.values(key)` sub-traversals inside different wrapper steps —
`hasNot(key)` becomes `NotStep(__.values(key))`, `has(key)` becomes
`TraversalFilterStep(__.values(key))`. Neither lands on `HasStep`, so
both bypass `HasStepRecogniser` (which handles `has(key, value)` and
`has(key, predicate)` only). `NotFilterStepRecogniser` Case A and
`TraversalFilterStepRecogniser` Case A detect the desugar shape
(`__.values` extracted from the sub-traversal's single property key)
and emit `key IS NOT DEFINED` / `key IS DEFINED` respectively via
`MatchWhereBuilder.isNotDefined` / `isDefined` — wrappers around the
pre-existing `SQLIsNotDefinedCondition` / `SQLIsDefinedCondition` AST
nodes (D-IS-DEFINED). **Not** `IS NULL` / `IS NOT NULL`: TP
`hasNot(key)` returns false for properties stored with literal `null`
value (because YTDB's TP wrapper exposes them as `isPresent() == true`),
whereas `IS NULL` would match them — the two operators only agree on
absent properties, not on the null-valued case.

## by-modulator translation

`by(...)` is TinkerPop's uniform modulator — the same modulator attaches
to `order()`, `select(...)`, `dedup(...)`, `group()`, and `project(...)`.
Each modulator slot independently accepts one of several argument
shapes. The translator recognizes a fixed set of those shapes
(call them **recognized by-shapes**) and reuses the same unwrap logic
across every modulator-bearing step. Shapes the translator cannot map
to a field / identity / accumulator reference decline under D3.

**Key-side by-shapes (used by `order`, `select`, `dedup`, `group` key,
`project`).** These resolve to either a property reference or an
element-identity token on the currently-bound alias:

| Shape | Translation | Notes |
|---|---|---|
| `by("propertyKey")` | `currentAlias.propertyKey` | string-key form, simplest |
| `by(T.id)` | `currentAlias.@rid` | element ID |
| `by(T.label)` | `currentAlias.@class` | element class |
| `by(__.values("propertyKey"))` | unwrapped to `currentAlias.propertyKey` | same target as the string-key form |
| `by(__.id())` | unwrapped to `currentAlias.@rid` | same target as `T.id` |
| `by(__.label())` | unwrapped to `currentAlias.@class` | same target as `T.label` |
| `by(Order.asc / Order.desc)` | sort direction on `order()` only | comparator modulator, not a key |
| `by(__.values(k).count())`, `by(__.out(L).count())`, anything carrying edges or aggregates | decline under D3 | requires nested sub-query support — Phase 2 |
| `by(lambda)` / `by(<custom Comparator>)` | decline under D3 | arbitrary user code, untranslatable |
| `by(Order.shuffle)` | decline under D3 | no MATCH equivalent |

**Value-side by-shapes (used by `group().by(<key>).by(<value>)` only).**
TinkerPop's two-arity `group().by(<key>).by(<value>)` form lets the
second modulator name the accumulator. Recognized accumulators are:

| Shape | Translation |
|---|---|
| `by(__.count())` | `count(*)` over the group |
| `by(__.fold())` | `list($currentMatch)` — list of elements in the group (matches the no-by `group()` default) |
| `by(__.values(k).count())` | `count(currentAlias.k)` |
| `by(__.values(k).sum())` / `min` / `max` / `mean` | `sum(currentAlias.k)` / `min` / `max` / `mean(currentAlias.k)` — same drop-on-null-row policy as the boundary's scalar aggregates (see "Aggregation barrier semantics") |
| anything else (lambdas, nested groups, custom accumulators) | decline under D3 |

**Recognition flow.** A modulator-bearing recognizer (`OrderGlobalStep`,
`SelectStep`, `DedupGlobalStep`, `GroupStep`, `ProjectStep`) walks each
`by(...)` slot in order, calls the shared `ByModulatorTranslator` helper
to resolve the shape to either a field-access AST or a decline
sentinel, and merges the result into its step-specific output
(`SQLOrderBy` entry, `SQLProjectionItem`, group-key expression, …).
The helper lives in the shared `match.builder/` package so all five
modulator-bearing recognizers reuse the same dispatch — adding a new
recognized shape lands in one file, not five.

**Edge cases.**

- *No-by form*. `order()` without `by` sorts by element identity
  (`@rid`). `group()` without `by` groups by element identity and
  accumulates with `__.fold()`. `dedup()` without `by` and without
  labels dedups full rows. These match the existing per-step
  default-handling rules and need no by-modulator support.
- *Per-label by-count mismatch*. TinkerPop allows fewer `by(...)`
  modulators than labels — extras cycle. The translator declines on
  cycle: each label must have its own explicit `by(...)` slot. This is
  a deliberate Phase 1 restriction. Equivalence is tested per-label.
- *Group-entry `Column` modulators*. After `groupCount().unfold()`,
  direct `by(Column.values)` / `by(Column.keys)` sort entry rows.
  Nested shapes such as `by(__.order().by(Column.values))` decline —
  walking into them would sort by the column alone while native compares
  whole map entries.
- *Multi-label select over an edge alias*. MATCH stores edge cells as
  RIDs. Bare `select(e, v)` marks edge labels in `ResultShaping.edgeMapKeys`
  so projection wraps a TinkerPop `Edge` rather than a vertex.
- *Sub-traversal carrying side-effects*. Any `by(__.aggregate(...))`,
  `by(__.sack(...))`, or `by(...)` whose sub-traversal contains a
  side-effect step declines whole — side effects have no MATCH
  analogue.

## Edge filtering in non-adjacent chains

TinkerPop's `IncidentToAdjacentStrategy` only folds the adjacent
`outE(L).inV()` (and analogue) shape. Insert anything between the edge
step and its paired vertex hop — most commonly a `has(...)` filtering
the edge itself — and the fold does not fire. The traversal arrives at
our strategy as three or more separate steps:

```
g.V("p:1").outE("KNOWS").has("creationDate", P.lte(maxDate)).inV()
//
//  After IncidentToAdjacentStrategy (no fold):
//    [GraphStep, VertexStep(outE, KNOWS), HasStep(creationDate), EdgeVertexStep(inV)]
```

The `outE(L)`/`inE(L)`/`bothE(L)` step survives, the `has(...)` filters
the **edge** (not the current alias), and the closing `inV()`/`outV()`/
`otherV()` step jumps to the target vertex. This shape is common — LDBC
IC2 ("most recent messages of friends") uses it to filter knows-edges
by creation date.

**`EdgeStepRecogniser` handles this with peek-ahead.** When the walker
reaches an `outE(L)` (or `inE(L)`/`bothE(L)`), the recognizer:

1. Mints an anonymous edge alias `$g2m_edge_N` from the per-walk
   counter. The alias is internal — Phase 1 never exposes it to the
   user, and the `$` prefix is already reserved (see "Anonymous alias
   generation"), so no collision with user labels.
2. Peeks at successive steps from `ctx.stepIndex + 1`. For each
   adjacent `HasStep`, translates its `HasContainer`s through the same
   predicate adapter that handles node-side filters and AND-merges the
   result into `ctx.edgeFilters[$g2m_edge_N]`.
3. Stops peeking when it sees `EdgeVertexStep(inV/outV)` (closing the
   `out`/`in` shape) or the `VertexStep(otherV)` form (closing the
   `both` shape). Consumes that closing step too, minting a fresh
   anonymous **vertex** alias `$g2m_anon_M` for the target.
4. Calls `MatchPatternBuilder.addEdge(fromAlias, $g2m_anon_M,
   direction, L, $g2m_edge_N, accumulatedEdgeFilter)`. The builder
   parks the edge alias and filter on the `SQLMatchPathItem.filter`
   slot — **the IR already supports edge-side filters**, so no
   executor or planner change is needed.
5. Advances `ctx.stepIndex` past every consumed step (the edge step,
   the chain of `has` steps, the closing vertex step) so the walker's
   outer loop resumes at the next step beyond the chain.

The peek terminates and the recognizer declines if it encounters:

- A non-`HasStep` between the edge step and the closing vertex step
  (e.g. `outE(L).order().by(...)` — an order modulator on edges).
- No closing `EdgeVertexStep` / `otherV`-form `VertexStep` at all
  (the edge step is a terminal — that case falls under
  "Edge-returning terminals" in Out-of-scope. D3 declines the whole
  traversal).
- An `as(label)` on the edge step (the user-facing edge alias case —
  Out-of-scope until Track 5 grows an edge-side label propagation).

`HasStep`s that filter the **target vertex** (after the closing
`inV()`/`outV()`/`otherV()`) are not consumed by the edge recognizer —
the walker continues, the next step is a `HasStep` against the new
boundary alias ($g2m_anon_M), and the regular `HasStepRecogniser`
claims it as a node-side filter. This is the same separation TinkerPop
makes: pre-`inV` `has` → edge filter, post-`inV` `has` → target-vertex
filter.

Walker mechanics: peek-ahead is the first multi-step claim in the
recogniser registry. The walker loop is index-driven so a recognizer
can consume N steps in one call (`ctx.stepIndex += N` instead of the
single-step default `++`). See D10 in the implementation plan for the
mechanic.

## Parameter binding

The translator binds predicate values as runtime parameters and keeps
the plan cache keyed on query *shape*, not on the values. A traversal
like `g.V().hasLabel("Post").has("id", x)` issued with thousands of
distinct `x` resolves to one cached plan, with `x` supplied per call.
This is the contract YQL parameterised queries already honour:
`YqlExecutionPlanCache` keys on the statement text
(`SELECT FROM Post WHERE id = ?`) and resolves the `?` from the command
context at execution.

Gremlin lets users supply values two ways:

1. **Inline literal** — `g.V().has("age", P.gt(30))`. The literal `30`
   sits inside the `P` instance attached to the `HasContainer`.
2. **Bindings** — `g.with("threshold", 30).V().has("age", P.gt("threshold"))`.
   TinkerPop resolves the binding to `30` before `applyStrategies()`
   runs, so the recognizer sees a plain `P.gt(30)`.

Both forms reach the recognizer as a resolved value, and both are
handled identically: the recognizer does **not** embed the value. It
routes the value through the walker context's bind helper, which
allocates the next positional slot (`SQLPositionalParameter`), records
`value` in a per-walk parameter map keyed by slot number, and returns a
slot-bearing `SQLExpression`. The built `Pattern` carries `?`
placeholders where the values were. The shared
`MatchLiteralBuilder.toLiteral` stays the literal converter for GQL and
for genuinely structural constants. Gremlin predicate values no longer
flow through it.

**What binds, what stays in the key.** The split mirrors YQL:

- **Bound, out of the key**: predicate comparison values — the
  right-hand side of `has(key, value)`, `P.eq/gt/lt/between/within(...)`.
  These carry the high cardinality that would otherwise thrash the cache.
- **In the key**: structural tokens such as class/label names
  (`"Post"`), property keys (`"id"`), edge labels, traversal direction,
  and the step shape itself. They select the index and the plan, so they
  must distinguish one cached plan from another, and they are
  low-cardinality, so keeping them in the key costs little.

A direct child of a root `where` or `filter` can bind one persistent target record ID (RID)
as `@rid IN [?]` when it ends with an equality test on that RID. The path can have one or
more `out`, `in` or `both` vertex hops in any combination, with no limit on length.
Each hop must have at least one label, with no blank or null label. Only an exact,
unlabeled `NoOpBarrierStep` with positive capacity may appear as an extra step. If a
barrier is present, the detached child grammar must accept the path. The traversal must
have no other ID operand or runtime RID start.

An eligible root lookup binds its RID as a runtime start. A traversal with a literal RID
skips the plan cache. Bound RIDs do not enter the cache keys.

`SQLPositionalParameter.toGenericStatement` renders a bound value as a
placeholder. `GremlinPlanFingerprint` builds the `GremlinPlanCache` key from
the MATCH intermediate representation (IR) and result shape. Structural
names stay in the key. Bound values do not. Its `;N:` section renders
`notMatchExpressions` with synthetic values that identify each parameter
slot. Its `;X:` section does the same for `existsMatchExpressions`.
Reordering predicates can change which slot a detached check reads. The
slot-specific markers keep those plans separate without putting actual
values in the key. The cache avoids a repeated planner pass
(`estimateRootEntries`, topological sort, cost model).

**Execution.** The terminating boundary step installs the per-walk
parameter map into the command context with `ctx.setInputParameters(map)`
before driving the cached plan. Each slot then resolves its value
through `SQLPositionalParameter.getValue(params)` (which reads
`params.get(paramNumber)`) at run time, exactly as a YQL `?` does.
Translation running at strategy-application time does not force
inlining: the YQL parser likewise builds its parameterised statement
before execution and resolves values afterwards.

**Custom Bindings instances.** TinkerPop allows a custom `Bindings`
resolver. By the time the strategy fires the resolver has already
produced resolved values, so the recognizer sees literals. If a resolver
yields a non-literal object (e.g. a lazy `Supplier`) the bind helper
cannot turn it into a slot value and declines on its type-switch
`default ->` branch, so the whole traversal declines under D3
all-or-nothing.

**Cache invalidation.** A schema change reuses the existing YQL
plan-cache invalidation hook, so `CREATE CLASS` / `CREATE INDEX` flushes
Gremlin plans alongside SQL plans and never serves a stale plan.

## Union semantics divergence

**`optional(traversal)` is deferred to Phase 2.** TinkerPop and MATCH
disagree on the empty-sub-traversal case in a way that flips result-set
membership, not just ordering: when the sub-traversal yields zero
results, Gremlin's `OptionalStep.processNextStart()` returns the original
input traverser unchanged — its path carries the outer label but not the
inner one — and a downstream `select("a","b")` calls
`Scoping.getScopeValue("b", ...)` which fails on the missing key, so
`SelectStep` returns `EmptyTraverser.instance()` and **the row is
dropped**. MATCH's `OptionalMatchEdgeTraverser` plus
`RemoveEmptyOptionalsStep` instead **emit the row with `b: null`**. The
two outputs differ exactly on the case `optional` exists to express.
Phase 2 will design the alignment (a boundary-step filter that drops
rows whose inner alias is null, or a MATCH-level alternative pattern,
or both) and ship the recognizer then. Phase 1 declines every traversal
containing `OptionalStep` under D3 all-or-nothing, and the native
TinkerPop pipeline handles it unchanged.

**`union(traversals…)`.** TinkerPop semantics: for each input traverser,
concatenate the outputs of all child traversals. MATCH `splitDisjointPatterns`
joins disconnected patterns via **cartesian product** — not the same.
We translate union by treating each child as a standalone translation
target: build an independent `SelectExecutionPlan` per child, place all
plans into a `MultiPlanMatchStep` (a variant of `YTDBMatchPlanStep` that
holds N plans and iterates them in order), and emit the concatenation. All
children must agree on output type. If any child fails to translate or
disagrees on type, the union step is unrecognized and under D3
all-or-nothing the entire enclosing traversal declines.

After a recognized union the walker also accepts reductions over the combined
multiset: `count`, `dedup`, `order` (an in-memory sort of the drained
concatenation), and `limit`/`range`/`skip` followed immediately by `count`.
The slice steps need that `count` because children emit rows in a different
order than the native pipeline, so only the slice's size matches. Any other
step after the union declines, and a `union` nested inside a child declines
the whole union.

The decision to keep union as concatenation rather than cartesian is
strict: violating it would silently change result semantics, and that
violates the "Cucumber suite stays green" invariant.

## Logical filter steps with sub-traversals

`AndStep`, `OrStep`, and `NotStep` hold child traversals. Ordinary
`where(traversal)` and `filter(traversal)` use `TraversalFilterStep` in this
fork. `WherePredicateStep` handles label comparisons. These step-level
filters differ from boolean predicates inside a single `has(...)` step.
`GremlinStepWalker.subWalk` visits every child step with a
`SubTraversalPredicateAdapter`. The adapter captures filters, hops, and
detached checks without adding them to the outer walk. Each recognizer
commits only an accepted child.

### Detached child grammar

`DetachedChildGrammar` checks a child when `needsCheck` finds a vertex hop,
an independent `GraphStep` source, a `ProjectStep`, or such a step inside a
nested child. `accepts` admits linear chains of `VertexStep`,
`VertexStepPlaceholder`, `EdgeVertexStep`, and `EdgeOtherVertexStep` hops.
It also admits `HasStep`, positive-capacity `NoOpBarrierStep`, supported
`TraversalFilterStep` children and supported `NotStep` children.
`AndStep` and `OrStep` children qualify when every arm passes the same grammar. A plain `dedup()`, a
positive zero-offset `limit(n)`, a one-key `values(key)` or
`properties(key)`, and `where(P.eq(label))` can appear only at the end.
The limit must have `n > 0`. A labelled hop declines when a child or outer
step reads its label, since a detached check cannot publish that binding.
Labels on other child steps also decline.

The grammar declines independent `V()` sources, `project(...)` and other
map payloads, `union` branches, a child-local `skip`
or `range` with a nonzero offset, `limit(0)`, and a nonterminal slice.
A child that ends in `count()`, `group()`, or `groupCount()` after a hop,
filter, or nested check also declines. These reductions can yield a value
when the checked input is empty. `GremlinStepWalker.subWalk` checks the
captured limit and skip clauses after dispatch. A supported child step
outside the grammar can therefore still decline in a detached check.
For example, `where(V().out("l"))` declines. An unsupported step anywhere
in a child declines the whole enclosing traversal under D3.

`SubTraversalPredicateAdapter.boundaryClassName` uses the local class of a
child hop target for its predicates. It uses the parent class only while
the child filters the original boundary. A target must not inherit the
origin's class.

### Positive checks in `AndStep` and `TraversalFilterStep`

`ConnectiveStepSupport` merges pure-filter children into the boundary
`WHERE` clause. It forwards detached NOT and exists checks from nested
conjunctive filters. A captured boolean tree also passes through these wrappers.
An `AndStep` forwards child trees whole and keeps sibling filters mandatory.
Its detached checks retain the flat lists, including beside a tree-bearing child.
An enclosing OR or NOT captures these contributions as one scoped conjunction.
For each allowed linear hop child of `AndStep`, it
adds one `SQLMatchExpression` to `MatchPlanInputs.existsMatchExpressions`.
`TraversalFilterStep` uses the same rule for `where(traversal)` and
`filter(traversal)`.

A detached positive exists check keeps each outer row once if the child has any match.
The retained branch chooses between `FilterExistsMatchPatternStep` and `HashJoinMatchStep` in `SEMI_JOIN` mode.
An eligible known-endpoint target branch instead supplies candidate sources and retains per-row checks.
The per-row probe stops at the first match. Neither path adds hop targets
to the positive pattern or multiplies the outer row.

Thus `where(out("l").has("k", v))`
adds one exists check. `and(out("a"), out("b"))` adds two checks, and both
must match. Pure-filter arms can occur alongside hop arms.

A detached hop check needs an origin alias already in the positive pattern.
The origin cannot have child-local filters or a child-local class change.
`ConnectiveStepSupport.detachedExists` also declines a hop child that
captures another NOT or exists check. Each captured edge must belong to
the linear detached expression. After an exists check, a later positive
hop declines in `GremlinStepWalker.dispatchAll`. A later `union` declines
in `UnionStepRecogniser`. Neither shape can move the check to a different
point in the positive pattern.

### Known-endpoint starts in the MATCH executor

Consider `g.V().hasLabel("Person").where(out("MemberOf").hasId(target))`.
The translator emits a detached positive check, not a join that multiplies rows.
The MATCH executor can use the known target record identifier (RID) to discover candidate source RIDs.
This is execution behavior, not a proposed translator rewrite.
The translator's pattern shape and detached checks remain unchanged.

Eligibility requires the source alias at the first step of one connected positive pattern.
Its built start must be a plain class scan that has not been loaded in advance.
Source indexes, RID-list starts, source prefetch, optional parts, negations and alternative checks exclude this target start.
`ORDER BY` does not widen eligibility.
Multi-hop vertex paths, middle filters, canonical edge-filter pairs and finite `IN` target collections can qualify.

RID resolution retains the forward comparison's meaning.
A longer equality collection does not become several targets.

A *candidate superset* contains every possible matching source, but can contain extras.
Reverse discovery supplies this superset, not proof of the check.
Candidates still receive normal class checks and source filters.
A *per-row probe* checks one incoming row and stops on the first matching path.
Every detached EXISTS and NOT on the target branch uses a per-row probe at its retained position.
The eligible check also runs its normal forward recheck.

This branch builds no detached hash.
Candidate RIDs are deduplicated and sorted by storage collection identifier, then signed record position.
Lazy secured loads skip unreadable candidates and continue.
Transaction-local records receive class-scan read checks.
The normal explicit-order sort, projection and paging remain after the choice.
The optional transaction result cache is an exception to detached scan-order parity.
Each translation mode retains its own secured behavior for hidden targets and edge-list policies.

The target estimate must win on full work and first-row work by the fixed margin of two.
A caller reading one row without `LIMIT` still has unknown demand.
Multiple path items or more than eight input targets use the source-path estimate as a discovery budget.
An edge-record pair also uses that budget.
Exhaustion discards the attempt before any row and runs the retained branch.
The bound is not an unconditional comparison with actual source work under wrong estimates.

Security gates require visible targets and readable source and subclass storage collections.
Relevant edge-list read policies require fallback.
Discovery checks the actual adjacency storage form of each target and middle record it reads.
A stored list cannot qualify merely because its schema declares a link bag.
All required storage checks complete before any row.

Recoverable failures in guarded target-only preparation run the retained query.
Interrupts, executor timeouts, inactive or closed sessions and transaction loss remain errors.
Branch startup and consumption remain outside this guard.

Checks run only on source records the chosen path reads.
A skipped source record can therefore have an error that never appears on the target path.
Read-policy side effects and cache fills from a failed attempt are not undone.

A positive traversal without a detached check keeps the root chosen by the MATCH scheduler.
Its rows retain matching-edge multiplicity.
Detached target discovery never replaces a source-index path.

EXPLAIN shows retained alternatives, while PROFILE shows the selected path and reason.
Detached counters include secured candidates and source records read.
After a budget switch, output omits reverse edge reads and target loads rather than publishing allowance-dependent values.
Class statistics can include hidden records and affect path choice.
The wrapper does not publish its work allowance.

See [Chapter 13](../../../yql-internals-book/chapters/13-hash-joins.md#finding-sources-from-a-known-endpoint) for eligibility, budgets and security.
See [Chapter 16 §16.9](../../../yql-internals-book/chapters/16-reading-explain.md#169-observing-known-endpoint-choices) for exact plan fields.

### Children-link exclusion

The YouTrack entity query layer (DNQ) submits the following Gremlin traversal.
The input `parentRid` is one record identifier (RID).
The input `prop` names the child sort property.
The input `key` names the aggregate side effect.

```java
g.V(parentRid).hasLabel(A).in(e1).hasLabel(B).order().by(prop, Order.asc)
    .out(e2).dedup().aggregate(key).fold()
    .flatMap(__.V().hasLabel(C).where(P.without(key)))
```

#### Admission

The rule inspects the prepared step list when `GremlinToMatchStrategy` runs.
Earlier strategies can change the submitted steps. On a default traversal source,
`YTDBOrderRidTieBreakStrategy` runs before the translator. It appends an ascending RID
comparison to the example's ascending property comparison.
The rule requires this pair with no wrapper around either comparison.

The call above must prepare to these ten root steps in order:
`GraphStep`, `HasStep`, `VertexStep`, `HasStep`, `OrderGlobalStep`, `VertexStep`,
`DedupGlobalStep`, `AggregateStep`, `FoldStep`, and `TraversalFlatMapStep`.
The candidate traversal inside `flatMap` must contain only `GraphStep`, `HasStep`,
and `WherePredicateStep`, in that order. Both vertex starts and both hops must
have no step parameters. The candidate start must have no identifiers.
The starts, hops, and class filters must use the concrete step classes listed here.

`A`, `B`, and `C` name vertex classes. Each `HasStep` must compare the label to
one literal string by equality, without using a predicate parameter.
Each hop must use the direction shown and one literal edge label.
`A`, `B`, and both edge labels must be nonblank. The candidate name has a separate
character rule below.

The fold uses the default list seed and reducer.
The deduplication and aggregation use no modulators.
The candidate `where` has no start key or child traversal.
Its only *scope key*, the name it uses to look up the exclusion collection, must
match the aggregate key. The predicate must be a singleton `without` on that same key.

An extra step that remains at the translator position, including a trailing step,
prevents translation. A suffix that an earlier strategy removes does not prevent a match on the remaining steps.
For example, `IdentityRemovalStrategy` removes a trailing unlabelled `identity()`.
The translator then sees the ten root steps listed above and installs the MATCH boundary.
The boundary returns the same rows as the native Gremlin steps in this case
(`ChildrenExclusionTranslationTest#unlabelledTrailingIdentityIsRemovedBeforeTranslation`).

**Declines.** The rule leaves the Gremlin steps in place for these cases:

- The prepared shape differs from the required form. Examples include extra candidate
  filters, `where(P.within(key))` for intersection, or a different scope key.
- The traversal has non-reserved step labels, requires path history, or carries a sack.
  A sack is a value attached to an individual traverser.
  Using the aggregate key as a step label also stays native.
- The sort lacks the plain comparator pair, or the rule cannot prove the handling of
  missing sort keys. Dropping mode needs a strategy that already enabled filtering
  or the provider's scheduled `YTDBStandardOrderSemanticsStrategy` to enable it.
- The caller registers the aggregate key with `withSideEffect` or stores a value
  under it, even an empty collection. The rule requires `DefaultTraversalSideEffects`.
  The key must use the default bulk set supplier and reducer. A bulk set stores a
  count for each distinct value.
- The source disables subclass matching or lacks `YTDBGraphStepStrategy`.
  Only `StandardVerificationStrategy`, `ReadOnlyStrategy`, `ReservedKeysVerificationStrategy`,
  and `EdgeLabelVerificationStrategy` can verify the translated shape.
  The lambda restriction and custom verification strategies keep it native.
- The candidate name is empty or contains characters other than letters, digits, and
  underscores from the American Standard Code for Information Interchange (ASCII).
  This excludes backticks, Unicode escape sequences, blank names, and non-ASCII names.
  The storage character set must be present and valid. It must preserve printable
  ASCII when encoding and decoding it.
- A hop label starts and ends with the same quote character: a single quote, double
  quote, or backtick. MATCH strips the enclosing pair. A one-character label has no
  enclosing pair.
- The sort property starts with neither an underscore nor a character that Java's
  `Character.isLetter` accepts. The schema check rejects a colon, comma, semicolon,
  space, or equals sign in the name after trimming it. The untrimmed name must also
  avoid the adjacency prefixes `in_` and `out_`.

**Validation errors.** An explicit `orderIncludesMissingKey=true` conflicts with
`StandardOrderSemanticsStrategy`. This combination fails preparation with
`ContradictoryOrderSemanticsException` before the rule can decline.
On the root shape above, a step label that starts with `$` fails validation before recognition.
The strategy rethrows `ReservedAliasException` without counting a decline.

#### Requested MATCH plan

The translator replaces the whole traversal with one MATCH boundary.
A *detached pattern* is a NOT or EXISTS pattern of a MATCH plan.
It checks a row without adding its internal aliases to the result.
The `FixedEndMatchRequest` scans and returns class `C` with one detached NOT pattern.

The detached NOT pattern follows `in(e2)` from the candidate to class `B`.
It then follows `out(e1)` to class `A`. The last node is the *fixed end*.
The plan binds the parent RID to that node in slot zero at run time.
The [requested forward build][forward-build] starts at the fixed end and follows
those hops in reverse. It collects candidate RIDs in an exclusion set before
the plan tests any candidates.

[forward-build]: ../../../yql-internals-book/chapters/13-hash-joins.md#requested-forward-build-from-a-fixed-end

If the prepared sort drops children without `prop`, the first NOT hop checks
`prop IS DEFINED`. A visible null counts as present. If the sort keeps those
children, the hop has no presence test. The two modes use different plans.

The planner checks that all three classes exist as vertex classes when it builds the plan.
It does not exclude classes with both vertex and edge ancestry (YTDB-2003).
Cached plans follow the existing schema invalidation rules (YTDB-1897).
The name guards do not fix native class-name parsing (YTDB-2013) or MATCH edge-label
unquoting (YTDB-2014). See the [result and effect contract][exclusion-effects]
for the mixed-ancestry and native parse exceptions.

**Reuse and routing.** The rule checks admission before every template lookup.
A valid resident template hit skips planning. With the cache disabled or with
schema changes in the caller's transaction, the strategy builds an uncached plan.
A generation change makes a stale template a miss instead of allowing reuse.

The translation template uses `children-exclusion/v1` and includes the missing-key
mode, sort property, candidate class, and both ordered hops.
The execution-plan key comes from the request. Neither cache entry retains the bound RID.
Calls that differ only by parent or executing user can reuse both entries within a database.
Each run binds its own parent and builds its own set in the caller's transaction.

Set `youtrackdb.query.gremlin.toMatchTranslator.enabled` to false to disable translation.
A `FixedEndPlanningException` means the planner refused the request. The strategy
leaves the Gremlin steps in place and counts a decline. An unexpected planner runtime
exception also leaves those steps in place but counts as an error. The strategy
propagates deliberate validation errors.

The strategy counts one success when it installs the boundary. Native variants retain
their normal decline counts and validation errors. If the root keeps the candidate
traversal, the strategy still visits that child during preparation. For example,
the child can count as a separate decline or raise `ReservedAliasException`.

[exclusion-effects]: #children-link-exclusion-result-and-effect-boundaries

### `OrStep` — boundary filters and scoped detached checks

A pure-boundary OR combines its expressions with `MatchWhereBuilder.or(...)`.
This path adds one boundary WHERE and no boolean check tree.
An OR with a hop, exists check or detached NOT arm instead captures a `MatchBooleanCheck` tree.
The tree has AND, OR and NOT nodes, boundary Filter leaves and detached Probe leaves.
`ConnectiveStepSupport.booleanArm` combines every filter and check of an arm conjunctively.
The enclosing OR keeps these complete arms separate.

An arm-local property predicate never becomes a mandatory source filter.

Nested AND and OR retain their grouping at the same bound boundary.
AND nodes occur only around or inside a tree-bearing OR.
Independent mandatory checks can coexist in the flat lists.
A hop chain followed by another detached check or tree declines.
A positive hop or union after a tree also declines.
Independent graph sources, child projections and detached label publication remain unsupported.

`MatchPlanInputs.booleanCheck` carries the tree through count and union-related rewrites.
`FilterBooleanMatchStep` evaluates the tree after the positive pattern and flat checks.
It runs before projection, count, ordering, dedup and slicing.
AND and OR short-circuit in arm order.
Each Probe stops at its first matching path.

A passing row retains its original bindings and upstream multiplicity.
Multiple matching edges or arms do not multiply that row.

Each Probe uses nested evaluation or boolean hash membership under the detached eligibility rules.
A tree blocks known-endpoint starts, the direct count shortcut and single-check slice demand.
Tree checks keep every positive alias they read available until evaluation.
Cached plan copies own independent execution state and contexts.
The plan fingerprint encodes operators, grouping, aliases and positional parameter slots.
The translation shape key records traversal lengths, connective arity and connective child boundaries.

### `NotStep` — boundary negation or detached negative check

`NotStepRecogniser` handles the `hasNot(key)` presence form first. A
pure-filter logical child becomes `MatchWhereBuilder.not(...)` on the
boundary filter. A supported hop child becomes an expression in
`MatchPlanInputs.notMatchExpressions`. Its origin alias must already be
in the positive pattern and cannot carry a child-local filter or class.
A child containing a tree-bearing OR becomes a tree NOT over its complete conjunction.
The conjunction includes all child-local boundary filters and detached checks.
NOT also qualifies when that OR occurs inside a nested boolean arm.
A pure-filter `not(or(has(...), has(...)))` keeps boundary WHERE negation.
Without a tree-bearing OR, a child that captures another NOT or exists check declines. Thus
`not(out("l").dedup())` can translate, because terminal plain `dedup()`
does not change whether the child has a match. `not(where(out("l")))`
declines because its child captures an exists check.

`MatchExecutionPlanner.manageExistsPatterns` runs before `manageNotPatterns`.
Both use the [shared detached path choice](../../../yql-internals-book/chapters/13-hash-joins.md#when-the-planner-picks-a-hash-join).
Hash uses `SEMI_JOIN` for exists and `ANTI_JOIN` for NOT.
The per-row paths use `FilterExistsMatchPatternStep` and `FilterNotMatchPatternStep`.
Both filters call `DetachedMatchPatternProbe.matches`.

The probe saves the outer `$matched` value, publishes a copy of the current row,
and stops at the first match. It restores the outer value after the check.
If no outer value exists, it uses a child context instead. Hop aliases stay inside the check.
Origin-only detached hash builds also stop each origin's probe at its first match.
Distinct-key overflow returns either detached hash mode to the shared per-row probe.

`MatchExecutionPlanner.collectDownstreamAliases` retains all shared positive bindings,
not only origins. It also retains positive aliases read by check WHERE or WHILE text.
A positive-pattern branch must preserve every alias that a later detached check needs.

### `WhereTraversalStep` and `WherePredicateStep`

`WhereTraversalStepRecogniser` has a positive-filter path, but that path
is currently unreachable. TinkerPop constructs `WhereTraversalStep` with
child scope steps for its start or end label. The walker does not recognize
those scope steps. The child therefore declines. Ordinary
`where(traversal)` reaches `TraversalFilterStepRecogniser` instead. Its
pure-filter child merges into `WHERE`. Its allowed hop child adds a
detached exists check as described above.

`WherePredicateStep` handles `where(P.eq("a"))` by referring to the
bound label through `$matched.<label>`. Inside a detached child, only the
terminal equality form admitted by `DetachedChildGrammar` can use this
path. A missing outer label declines.

## Strategy idempotency

A traversal's strategy chain may be applied more than once during a session:
TinkerPop clones traversals for sub-traversal reuse, test harnesses
sometimes re-apply strategies for verification, and certain traversal
sources lazily apply on first iteration.

If `GremlinToMatchStrategy` re-translates a traversal that already contains
`YTDBMatchPlanStep`, two things go wrong: the existing plan is discarded
and a new one is built (wasted work), or the strategy fails to recognize
the boundary step as a "translatable start" and produces incorrect output.

The defense is a single early check at the top of `apply`: scan the step
list once for any `YTDBMatchPlanStep` instance. If found, return
immediately. The scan is O(N) where N is the step count — typically
single digits. The cost is negligible, the safety is absolute.

The check must scan the **entire** list, not just the start step, because
a wrapping traversal source or test harness could place additional
ordinary steps in front of a previously-translated traversal.

## Schema polymorphism

YTDB's `polymorphicQuery` flag (`OptionsStrategy` config) controls whether
class-based scans see subclasses. When `polymorphic=true`, `g.V().hasLabel("Person")`
returns instances of `Person` and all subclasses. When `polymorphic=false`,
only direct `Person` instances.

MATCH is polymorphic by default — `MATCH {class: Person, as: p}` matches
all instances of `Person` and subclasses. To express non-polymorphic, the
filter must add a `class IN [Person, ...not subclasses]` predicate, OR the
underlying engine must respect a non-polymorphic flag.

The translator reads the flag via `YTDBStrategyUtil.isPolymorphic(traversal)`
once per `apply()` call (in {@link StartStepRecogniser}, the first
recognizer to claim) and pins it on `WalkerContext.polymorphic` so every
subsequent recognizer that introduces a node alias honours the same
setting. For `polymorphic=true` (default), the translator sets
`aliasClasses[alias] = "Person"` and is done. For `polymorphic=false`,
the translator augments the alias's `where` with a `@class = '<className>'`
equality predicate (single-class shapes, e.g. bare `g.V()` or
`g.V().hasLabel("Person")`) or a `@class IN [c1, c2, …]` predicate
(multi-class shapes, e.g. `g.V().hasLabel("Person", "Place")` from Track 4
onwards) — the same pattern `YTDBGraphStep` uses today for non-polymorphic
root scans.

**Chain-target nodes inherit the same narrowing.** When a recognizer
introduces a new node alias on a multi-hop chain — `VertexStepRecogniser`
(Track 3) on each `out(label)` / `in(label)` hop, and the `hasLabel`
recognizers (Track 4) when they class-narrow an existing alias — the
recognizer reads `WalkerContext.polymorphic` and applies the same
`@class = '<className>'` augmentation as the start-step recognizer does.
Without this, a translation of `g.V().out("knows")` under
`polymorphic=false` would silently fall back to MATCH's
polymorphic-by-default behavior on the chain target while honouring
non-polymorphic on the start node — a result-set discrepancy versus the
native pipeline. The shared
{@link com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.MatchClassFilters}
helper produces the AST shape. Every chain-introducing recognizer uses
it.

**Schema-less graphs.** The translator must support the same surface
MATCH supports today, which includes schema-less graphs — every vertex
is class `V`, every edge is class `E`, and links are polymorphic. In
that regime, `g.V()` translates to a pattern node with `aliasClasses[a]
= "V"` (the default), `out(label)` adds an edge with the literal label
as its `directionLabel` and does not touch `aliasClasses`, and
`hasLabel(label)` declines only when a user-supplied label cannot be
resolved to a real class in a partially-typed graph (mixed mode). The
non-polymorphic narrowing described above is skipped for schema-less
traversals because there is no class hierarchy to narrow against.

If schema enumeration is unavailable for a class the user explicitly
named (a `hasLabel("Person")` against a graph where `Person` does not
exist), the recognizer declines and under D3 all-or-nothing the entire
traversal declines. The graph step strategy still handles the root scan
natively in that case.

## Anonymous alias generation

Multi-hop traversals introduce intermediate vertex nodes that do not
carry user-supplied `as(label)` names. The translator mints aliases for
these via a per-walk counter producing `$g2m_anon_0`, `$g2m_anon_1`, …
under the reserved prefix `$g2m_anon_`. The prefix is distinct from
GQL's `$c` and from the planner's package-private
`MatchExecutionPlanner.DEFAULT_ALIAS_PREFIX` so generator-minted aliases
cannot collide with either front-end's namespace.

**Collision policy: forbid the `$` prefix in user aliases.** We chose
the strict variant over the "generate-then-rename-on-collision" variant
because (a) the `$`-prefix space is YTDB MATCH's **convention** for
engine-internal aliases (`$matched`, `$currentMatch`, …) and the
translator's own `$g2m_anon_` family — the grammar's `<IDENTIFIER>`
production actually accepts `$foo` as a regular identifier (jjt
line 590: `IDENTIFIER : (<DOLLAR>|<LETTER>)(<PART_LETTER>)*`), so the
restriction is policy enforced by the translator, not a lexical
constraint enforced by the parser — and (b) the strict rule is one
cheap lexical check at walk-time, whereas the rename-on-collision
variant requires the walker to track every user alias before minting
any anonymous one, then re-rename downstream references when a
collision is detected — additional state and a bigger surface for
subtle bugs.

A pre-flight scan in the walker iterates every step's `Step.getLabels()`
once before dispatching to recognizers and rejects the entire traversal —
throwing a `ReservedAliasException` — if any user-supplied label starts
with `$`. This is the one case that does not fall back to native under D3:
the `$` namespace is reserved for the translator's minted `$g2m_` aliases
and YouTrackDB's query-context variables, so a user label there is
prohibited rather than silently run on the native pipeline (which accepts
the `$` label). `GremlinToMatchStrategy`'s throw-safety net re-throws this
one exception type — every other `RuntimeException` still degrades to a
native decline — so the query fails with a clear error. The pre-flight is
purely lexical (no graph access) so it is safe to run before any
recognizer-specific gate, including those that depend on the session
being resolved.

The counter is per-`WalkerContext` and resets for each new walk so the
alias sequence is deterministic per query rather than monotonic across
the JVM lifetime.

## Order, pagination, and dedup

Three terminal-row operators with straightforward MATCH equivalents:

**Order** — `OrderGlobalStep` with `by(key, Order.asc/desc)` modulators
produces a `SQLOrderBy` where each `by(...)` becomes one entry.
`Order.asc` / `Order.desc` map directly. `Order.shuffle` has no MATCH
equivalent → the recognizer declines → under D3 all-or-nothing the
entire traversal declines. Multiple `by(...)` modulators produce a
multi-key sort.

The shipped default keeps a record when its sort-key traversal produces no
value. MATCH gives the missing key a null value and keeps the record in the
sort. Standard order semantics add an `IS DEFINED` predicate for each
property-key order modulator. The predicate removes the record before ordering.

A preceding projection performs its own removal. In `values(k).order()`, the
`values(k)` step drops a record with no `k` property under either mode. The
ordering policy emits no predicate for the identity modulator in that shape.

`YTDBStrategyUtil` resolves the effective mode from configuration and any
user-supplied `StandardOrderSemanticsStrategy`. The resolver walks to the
root traversal before inspecting strategies. A child traversal has an empty
strategy list until its parent locks. Direct child inspection would miss the
user strategy.

The translation cache stores the effective mode in its existing `oim` shape
token. The effective mode already combines both inputs, so a second strategy
token would duplicate the same distinction. This token prevents a plan with
an `IS DEFINED` predicate from serving the default mode, or the reverse.

**Pagination** — `RangeGlobalStep(low, high)` is the modern TinkerPop
representation of both `limit(n)` and `skip(n)`. Translation is a
single rule: `SQLSkip(low) + SQLLimit(high - low)` when `low ≥ 0` and
`high > 0`. `limit(n)` arrives as `RangeGlobalStep(0, n)`. `skip(n)` arrives as
`RangeGlobalStep(n, Long.MAX_VALUE)` and the recognizer drops the
`SQLLimit` part for the unbounded high.

**Dedup** — `DedupGlobalStep` has two recognized forms:
- `dedup()` (no labels) → `info.distinct = true` on the
  `QueryPlanningInfo`. The planner materializes this as a
  `DistinctExecutionStep` after projection.
- `dedup(labels...)` → projection over the named labels followed by
  `DISTINCT`. If any of the named labels is not surfaced by the
  traversal's projection (`select`), the recognizer declines because
  the result would not be addressable — under D3 the entire traversal
  declines.

The planner can use a literal LIMIT plus SKIP in detached path choice.
This needs one detached check and an origin-only key. ORDER BY and dedup use the
full-input comparison. Child-local grammar restrictions remain separate from this rule.
[Chapter 13](../../../yql-internals-book/chapters/13-hash-joins.md#guards-3-and-4-upstream-size-and-cost-comparison)
describes the pass estimate, full-input fallbacks, and cached-plan behavior.

## GQL refactor and shared builders evolution

The shared MATCH IR builder package
(`internal/core/sql/executor/match/builder/`) is consumed by two front-ends from
day 1: the new Gremlin translator and `GqlMatchStatement`. The refactor of
`GqlMatchStatement` happens in Track 1 and is strictly behavior-preserving.

Today `GqlMatchStatement.buildPlan` does three things:

1. For each `SQLMatchFilter`, creates a `PatternNode`, sets its alias,
   adds it to `Pattern.aliasToNode`, populates `aliasClasses`,
   conditionally populates `aliasFilters` from the filter's inline `where`.
2. Helper `buildWhereClause(Map<String,Object>)` builds an AND-block of
   equality conditions for inline property filters.
3. Helper `toLiteral(Object)` converts Java values to `SQLExpression`.

After refactor:

1. The `for` loop calls `MatchPatternBuilder.addNode(alias, className, where, false)`.
   Edge construction (zero today in GQL, but inevitable later) is a
   one-line `addEdge(...)` per hop.
2. `buildWhereClause` is replaced by a chain of
   `MatchWhereBuilder.eq(field, MatchLiteralBuilder.toLiteral(value))`
   followed by `whereBuilder.and(...).wrap()`.
3. `toLiteral` becomes a one-line delegate: `return MatchLiteralBuilder.toLiteral(value);`.

Functional changes: zero. `GqlMatchStatement`'s public API is unchanged.
Its tests must pass with the same assertions.

The shared builders are designed for both today's GQL needs (single-node
patterns, equality-only filters) and the translator's full needs (chains,
edges, full predicate algebra, optional, NOT). The API contracts are
captured in the builder Javadoc. Implementations are pure functions over
the IR classes. New operations can be added without breaking existing
callers.

When GQL eventually adds edges, predicates, or projections, the shared
builders will already support them — no further refactor of the shared
layer needed.

## Aggregation barrier semantics

TinkerPop aggregates (`count`, `sum`, `min`, `max`, `mean`, `group`,
`groupCount`) are **barrier steps**: they consume the entire upstream
traverser stream and emit one (or in `group`, one keyed) result. MATCH
aggregates over a `SQLProjection` with `SQLGroupBy` in the
`QueryPlanningInfo`. The shapes differ in two ways.

**Single aggregate (`count`, `sum`, etc.) without group.** TinkerPop emits
exactly one traverser carrying the aggregate value. We translate to
`info.projection = SQLProjection([count(*) | sum(field) | …])`,
`info.groupBy = null`, and the boundary output type is `SCALAR`. The
boundary step pulls exactly one `Result` from the plan and emits one
`Traverser` carrying its scalar value.

**`count()` translates to `count(*)` and rides a shared engine count
short-circuit.** Phase 1 gives `count()` one path across all three
front-ends instead of three. The recognizer translates a bare or
label-only count (`g.V().count()`, `g.E().count()`,
`g.V().hasLabel(label).count()`) to `RETURN count(*)` over a single-node
pattern, like any other aggregate. The fast path then lives in the
engine. The single-class recognition that SELECT already runs
(`SelectExecutionPlanner.handleHardwiredCountOnClass` and
`handleHardwiredCountOnClassUsingIndex`) is factored into a shared helper
and invoked by `MatchExecutionPlanner` as well, after `buildPatterns` and
before the scan-building phases. A single-node `count(*)` with no edges,
no extra filter, and no security policy on the class becomes
`CountFromClassStep`. A single indexed-equality filter becomes
`CountFromIndexWithKeyStep`. SQL has this today. GQL `MATCH … RETURN
count(*)` and the translated Gremlin count get it in Phase 1 from the
same helper. This is the realization of the review point that class-count
belongs in the MATCH engine, not in a front-end strategy.

**Cost and semantics are identical on every front-end, because the
primitive is the same.** `CountFromClassStep` reads
`session.countClass(name, true)`. Since YTDB-609 (#791) that is a
snapshot-isolated, per-record-visibility scan of the cluster position map
(`PaginatedCollectionV2.doGetEntries`), adjusted for the transaction's
pending creates and deletes. It is exact and O(N), but O(N)-light: it
walks the position map (status plus version per slot) and emits one row,
never deserializing a record body and never running the per-record
`FetchFromClass → CountStep` pipeline. That constant-factor win over the
generic aggregate is why the dedicated step is worth keeping even though
it is no longer O(1). The Gremlin step `YTDBClassCountStep` reads the same
`countClass`, so routing Gremlin count through the engine changes neither
the cost class nor the result. The earlier rationale (declining preserves
an O(1), non-snapshot-isolated count) no longer holds: the fast path
stopped being O(1) and non-SI at YTDB-609, when count became the
visibility scan.

**`YTDBGraphCountStrategy` stays as a reordered fallback, not removed.**
Under D3, a count traversal the translator cannot recognize keeps all its steps.
`YTDBGraphCountStrategy` is the only count optimizer on that native path.
It runs after the translator and catches three residual cases. First, multi-label counts
(`hasLabel("A","B").count()`), which sum across classes while
`CountFromClassStep` is single-class. Second, non-polymorphic counts,
which `countClass(name, false)` serves directly but the single-class
short-circuit does not. Third, any count-bearing traversal the translator
declined for an unrecognized step elsewhere. Removing the strategy could
only regress these native paths. Keeping it costs nothing, because it
fires only on the two-step counts the translator leaves behind. As
translator coverage grows (multi-label, the polymorphism flag), its live
cases shrink, but it remains the native-path backstop.

**Plan cache is unaffected.** `CountFromClassStep.canBeCached()` returns
false, since the count changes between executions, so a MATCH plan ending
in it is not cached. SELECT already behaves this way, and it sidesteps the
plan-cache concern for this shape.

**The genuine O(1) count stays detached (Phase 2).** A true O(1) count
does exist: `approximateCountClass` reads a volatile per-cluster counter
(`getApproximateRecordsCount`), O(1) but not snapshot-isolated, since it
reflects the latest committed state plus the current transaction rather
than the reader's MVCC snapshot. Detached known-endpoint decisions use approximate class counts only as cost signals.
Exposing the count short-circuit is an explicit, opt-in accuracy-versus-cost
decision that belongs in the engine and applies uniformly to SQL, GQL, and
Gremlin: a mode on the count short-circuit, not a property of one
front-end's step. Phase 1 leaves it detached exactly as it is now. Phase 2
wires it in with the non-SI tradeoff stated at the call surface.

**Non-fast-path counts** (a property-filtered count without a usable
index, a multi-hop count, or a grouped count) translate to `count(*)` and
run the generic aggregate. The cost is O(N)-heavy there regardless, as
today.

**Empty input.** TinkerPop's `count` of an empty stream emits `0L` (a
single traverser). `sum`/`min`/`max`/`mean` of an empty stream emit
**nothing** in modern TinkerPop. MATCH's behavior is the same for
`count` (returns one row with `0`) but emits a row with a **null** cell
for the other aggregates. The two are observably different on the empty
case: a Gremlin consumer that calls `.tryNext()` expects `Optional.empty()`,
while a translated traversal would hand it a traverser carrying `null`.

The boundary step closes the gap with a single `dropNullRows` flag set
by the recognizer at translation time. The flag is a recognizer-side
decision per output type and terminal step:

- `sum`/`min`/`max`/`mean` (Track 5 `SCALAR`) → `true`
- `values(key)` single-key (Track 5 `SINGLE_VALUE`) → `true` (matches
  native `values`, which emits no traverser for absent / null-valued
  properties)
- `count`, `group`, `groupCount`, `ELEMENT`, `MAP` → `false`

The boundary step itself does not know aggregate names — it only knows
"drop rows whose primary value is null". `processNextStart` loops over
the stream, skipping a `Result` whose `boundaryAlias`-keyed value is
`null` when `dropNullRows` is set, and returns the next non-null row
(or signals exhaustion if the stream drains). `dropNullRows = false`
for `MAP` does **not** mean MATCH null cells reach the consumer
verbatim — `dropNullRows` is a *row-level* drop (skip the entire
`Result`), while *value-level* null filtering (omitting null-valued
entries from a projected map) happens inside Track 5's `MAP` /
`SINGLE_VALUE` projection logic per the "Track 5 commitment" section
above. The two layers compose: Track 5 aggregates emit one
`Result` per row and use `dropNullRows` to drop empty-input rows.
Track 5 projections emit one `Result` per matched row and use the
value-level omission rule to make their `Map<String, Object>` payload
match native `valueMap` / `elementMap` set membership. We verify in
tests that both layers behave per-aggregate / per-projection.

A single boolean is enough for Phase 1's four drop-on-null aggregates.
If Phase 2 introduces custom aggregates with finer-grained empty-input
policies (e.g. an aggregate that returns a sentinel value), the flag
evolves into a small enum or a `Predicate<Result> skipRow` without
touching the boundary's iteration logic — only the recognizer-side
configuration changes.

**Group with `by(key)`.** TinkerPop emits one map keyed by group keys.
We translate to `info.groupBy = SQLGroupBy(currentAlias.key)`,
`info.projection = SQLProjection([currentAlias.key, list(currentAlias) |
count(*) | …])`. The boundary output type is `MAP`. The boundary step
pulls all `Result` rows, accumulates them into one `LinkedHashMap`, and
emits one `Traverser`.

**Aggregates referring to property-extraction steps**
(`g.V().values("age").mean()` style): the prior `values("age")` step
must be visible to the aggregator. We resolve this during walker
post-processing: when the walker sees an aggregate step, it checks
whether the immediately preceding step was a `PropertiesStep` and
re-points the aggregate at the property's IR field-access expression
rather than the bare current alias. If the preceding step is anything
else, the aggregate works on the full element identity (TinkerPop
default behavior — typically only meaningful for `count` and `group`).

## Boundary-step lifecycle

`YTDBMatchPlanStep` (and its `MultiPlanMatchStep` subclass for `union`)
holds a compiled `SelectExecutionPlan` and lazily drives an
`ExecutionStream` per traversal iteration. Because the boundary step is
the only step in a translated traversal, its lifetime equals the
traversal's lifetime — opening and closing happens at well-defined
moments.

**Stream open.** The `ExecutionStream` is started lazily on the first
`processNextStart()` call (i.e. the first time the client asks for a
traverser). Strategy compilation (`apply()`) builds the plan but does
not start its execution stream. This matches TinkerPop's lazy-traversal
contract — `g.V().out("knows")` does not query the database until
`.toList()` / `.iterator()` / `.hasNext()` is called.

**Stream close.** The boundary step is `AutoCloseable` and closes its
stream when:
1. **The stream is exhausted** — `stream.hasNext(ctx)` returns false.
   the boundary calls `stream.close()` immediately.
2. **The traversal is closed** — TinkerPop calls `Traversal.close()`,
   which propagates `close()` to every step including the boundary.
   the boundary closes the stream and the plan.
3. **A `RuntimeException` propagates from the stream** — the boundary
   wraps the iteration in try-with-resources semantics. Any exception
   triggers stream close before re-throwing.

A traversal abandoned mid-iteration (the client never calls `.next()`
again, never calls `.close()`) is the only path that leaks the stream.
TinkerPop's standard usage drives `close()` via `try-with-resources`
around `Traversal`, so this is rare. The boundary step's resource hold
matches `MatchExecutionPlanStep`'s today (the SQL `MATCH` runtime has
the same risk class).

**Plan reuse on `clone()`.** TinkerPop clones traversals for
sub-traversal reuse and parallel execution. The boundary step's
`clone()` gives the clone its own deep `plan.copy()` taken against an
**isolated child `CommandContext`** — a fresh `BasicCommandContext`
parented to the original plan's context — and resets the clone's
per-arming state so it opens a fresh `ExecutionStream` on first
`processNextStart`. The child owns its own unsynchronised `$current` /
`$matched` / statistics maps, so the original and the clone iterate
independently with no shared per-run state, mirroring
`HashJoinMatchStep`'s build-side isolation.

*Isolation invariant (revisit in later tracks).* The isolation holds
only while the parent (template) context stays **free of per-run
variables**. A child write propagates up to the parent only for a key
the parent already holds (`BasicCommandContext.setVariable` /
`setSystemVariable`), so as long as the template context carries no
`$current` / `$matched` / alias / `LET` bindings, each clone writes
those to its own child map and concurrent clones never touch the shared
parent. Track 2's single-node `g.V()` pattern seeds no such variables,
so the invariant holds. A later track that seeds alias or `LET`
variables onto the plan's context at **build** time would break it — the
shared parent would then be written concurrently through its
unsynchronised maps. That track must copy against a detached
(parent-less) context, or assert the template context stays free of
per-run variables, before it relies on clone isolation.

### `MultiPlanMatchStep` (union concatenation)

`MultiPlanMatchStep` extends `YTDBMatchPlanStep` for `union(t1, t2, …)`.
It holds a `List<SelectExecutionPlan>` instead of one plan, plus an
index into the list:

- **Plan iteration.** The first `processNextStart` opens
  `plans[0].start()`. Subsequent calls drive that stream until exhausted,
  then advance to `plans[1].start()`, and so on. Plan N+1 is only
  started after plan N is fully drained — never both alive simultaneously.
- **Post-concatenation reductions.** Optional `PostConcatOp` stages
  (`count`, `limit`/`range`/`skip`, `dedup`, `order`) run once over the
  concatenated stream after the child plans combine. `order` sorts the
  drained multiset in memory. A positional slice still requires an
  immediate following `count()` (see `RangeGlobalStepRecogniser`).
- **Memory.** Only the *currently-iterating* `ExecutionStream` is alive.
  the list of compiled plans (one per child traversal) is alive for the
  boundary step's lifetime. Memory cost = number of compiled plans, not
  number of in-flight streams. Post-concat `order` additionally buffers
  the full concatenation before emitting.
- **Exception propagation.** If `plans[N]` throws mid-iteration, the
  current stream closes, the boundary re-throws, and `plans[N+1..]` are
  never started. The native fallback was already foregone at translation
  time (translation succeeded for every child or the union step was
  declined whole), so the caller sees the runtime error directly.
- **Output type.** All children must agree on output type at translation
  time. `MultiPlanMatchStep` carries one shared `BoundaryOutputType`.
  Mismatched types make the union unrecognized → traversal declines
  under D3 all-or-nothing.

## Observable behavior changes

A *multiset* records each result element and its number of occurrences.
Positive traversal tests compare result multisets without requiring the same natural order.
Detached known-endpoint checks retain their scan-order contract unless the optional transaction result cache applies.

**Result ordering may change.** Native Gremlin executes left-to-right:
the first `g.V()` step iterates the cluster scan in storage order, then
each subsequent step processes traversers in the order they arrive.
MATCH's cost-based planner picks the most selective alias as the
starting node and topologically sorts the rest. For a chain like
`g.V().has("name", "Alice").out("knows")`, native Gremlin scans every
vertex then filters. MATCH (with an index on `name`) starts from the
single Alice node and walks her edges. Same result set, completely
different traversal order.

If a user relied on the natively-determined order, the translated
result can differ. The fix is to add an explicit `order().by(...)` —
which was always the right approach if order mattered. We pin
multiset equivalence with `EdgeTraversalEquivalenceTest` for positive paths.
Detached known-endpoint checks additionally retain source scan order before explicit sorting and paging.

**`.explain()` surfaces the translation.** `YTDBMatchPlanStep` overrides
`toString()` to render a one-line marker —
`YTDBMatchPlanStep(<alias>,<outputType>)`. So `traversal.explain()` on a
translated traversal shows the native step chain collapsed to that single
boundary step, while a declined traversal shows its native step boxes
unchanged. The marker identifies translation, not equivalence of execution effects.
The marker lets an operator see at a glance that a query was translated, and
it is the assertion vehicle the per-track end-to-end tests use to pin which
shapes translate and which decline
(`GremlinToMatchSmokeTest#explainReflectsTranslation`). It stays deliberately
concise and does not inline the MATCH plan tree
(`SelectExecutionPlan.prettyPrint(0, 2)`), which remains reachable through
`YTDBMatchPlanStep#getPlan()` and YQL's existing EXPLAIN tooling.

**Profiling (`profile()`) declines.** TinkerPop's `profile()` step is
unrecognized in Phase 1 — any traversal containing it declines and runs
natively. Users profiling Gremlin queries see the native pipeline as
they do today. Profiling translated traversals (i.e. profiling MATCH
plan execution) requires either Phase 2 `profile()` recognition or
falls under YQL's existing EXPLAIN/profile tooling.

### Children-link exclusion: result and effect boundaries

A *native run* executes the Gremlin steps. A *translated run* executes the MATCH plan
that replaces them.

**Results.** Both runs return the same vertices subject to the exceptions in this contract.
The translated run emits each surviving vertex once, in native class-scan order.
It uses the same subclass matching rule. It sees the caller's uncommitted changes.
It preserves the filtering of children in both missing-key modes.
An empty exclusion set leaves the class scan unchanged.

These result rules apply to all parent sizes and to restricted readers.
They do not cover classes with both vertex and edge ancestry (YTDB-2003).
The native statement cache can reuse a parse from an earlier storage character set
(YTDB-2024). If that parse resolves a different class, the result guarantee does not apply.
Read hooks with effects can also change the rows, as described below.

**Reads and errors.** Use the native Gremlin run to compare restricted reads.
Ordinary MATCH NOT can raise record-not-found for a record that Gremlin skips (YTDB-1987).
The translated run converts the parent to a vertex before checking its class.
It reports the same start error for a parent that the native start rejects.

The translated run does not sort the children or compare sort values.
It does not load records linked from a sort value for sorting.
It can return rows when one of these omitted reads would fail.
For example, a linked record may belong to a collection the caller cannot read.
If several reads fail, the first reported failure can differ.

The translated run propagates errors from its own reads except where Gremlin skips
records as missing. A presence test can decode the stored value.

Record read hooks with effects can observe fewer reads or a different read order.
With such hooks, the translated run can return different rows or cause different effects.

**Caller-visible state.** Reset and clone behave as a fresh native traversal prepared
with the same settings. They do not retain the exclusion set from a prior execution.
The translated run does not populate the aggregate collection. A caller that reads
the aggregate key after the run finds an empty collection.

Equivalence does not cover changes through the traversal's administrative interface
before or during execution. Examples include setting an aggregate value after preparation,
injecting starting elements, or replacing the start record source.
Equivalence also does not cover later custom strategies that inspect the native steps.
The rule declines verification strategies outside its allowed set.

## Test strategy

Two complementary test patterns verify correctness, applied at every
recognizer-adding track (Tracks 2-6):

**Translator-on / translator-off equivalence.** A parameterised JUnit
fixture (`EdgeTraversalEquivalenceTest`, born in Track 3 Step 3) runs
each Gremlin shape twice — once with
`QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED=false` (native pipeline)
and once with `=true` (translated). Each case carries a `RECOGNIZED`
or `DECLINED` marker. Two assertions per case:

1. **Result-multiset equality** — the two runs return the same elements
   the same number of times, regardless of order. Translation is
   semantics-preserving by construction. This is the load-bearing
   correctness check.
2. **Boundary-step engagement** — `RECOGNIZED` cases must contain a
   `YTDBMatchPlanStep` after `applyStrategies()`. `DECLINED` cases must
   not. Without this assertion, a regression that silently declined
   every shape would still pass the equality check (via native fallback
   on both sides) — the engagement assertion is what surfaces "we
   stopped translating but tests pretend we still are".

The fixture is parameterised so each track adds rows for its shapes
without rewriting the harness. The fixture seeds a small graph
(Person/Place vertices, Knows/Likes/Follows edges) that exercises
multi-hop chains, multi-edge cardinality, and multi-label `hasLabel`.

**TinkerPop Cucumber feature suite.** ~1900 scenarios from upstream
TinkerPop, run via `YTDBGraphFeatureTest` (in `core`) and
`EmbeddedGraphFeatureTest` (in `embedded`). Each track must keep this
suite green. Track 6 runs the full suite at the end of Phase 1 to
catch any cross-track regression that slipped past per-track checks.

**Recogniser unit tests.** Each recognizer ships its own focused unit
tests covering the decline cascade (every gate fires and returns false
without mutating context) and the successful-claim mutation pattern
(context fields populated correctly). These run in milliseconds and
catch regressions before the slower equivalence tests.

## Reused execution steps

The translator produces input that the existing `MatchExecutionPlanner`
turns into a `SelectExecutionPlan` over shared MATCH execution steps.
Detached positive checks use per-row filters or a retained hash semi-join.
Known-endpoint target branches use only per-row checks:

| Class | Role |
|---|---|
| `MatchFirstStep` | Initialises the first alias's binding |
| `MatchStep` | Traverses one edge (one path-item hop) |
| `OptionalMatchStep` | Optional edge traversal (alias may be null) |
| `FilterNotMatchPatternStep` | Per-row detached NOT filter |
| `FilterExistsMatchPatternStep` | Per-row detached exists filter |
| `HashJoinMatchStep` | Hash path for detached NOT, exists, and eligible positive-pattern branches |
| `DetachedMatchPatternProbe` | Shared early-stop probe for per-row checks and detached hash overflow |
| `KnownEndpointExistsStep` | Runtime choice between retained source-class and target-candidate branches |
| `KnownEndpointSourceStep` | Secured candidate loads in scan order and source-read counting |
| `CartesianProductStep` | Joins disjoint patterns |
| `ReturnMatchElementsStep` | Returns matched elements (`returnElements`) |
| `ReturnMatchPathsStep` | Returns paths (`returnPaths`) |
| `ReturnMatchPatternsStep` | Returns patterns (`returnPatterns`) |
| `ReturnMatchPathElementsStep` | Returns path elements (`returnPathElements`) |
| `ProjectionCalculationStep` | Evaluates RETURN projections |
| `DistinctExecutionStep` | DISTINCT |
| `OrderByStep` | ORDER BY |
| `SkipExecutionStep` | SKIP |
| `LimitExecutionStep` | LIMIT |

The translator enters the MATCH planner through the public constructor
`MatchExecutionPlanner(MatchPlanInputs)` (D2).
It accepts a record of post-parse fields and uses the shared `createExecutionPlan` pipeline.
Known-endpoint choices belong to that shared executor, not to the translator. The three pre-existing
constructors stay unchanged. The `Pattern` / `PatternNode` /
`PatternEdge` classes plus the parser-level AST classes
(`SQLMatchExpression`, `SQLMatchPathItem`, `SQLMatchFilter`,
`SQLMatchFilterItem`, the boolean expression hierarchy) are constructed
programmatically by the shared builders, but the classes themselves are
not modified.

## Out of scope (Phase 2+)

The translator declines (under D3 all-or-nothing) any traversal that
contains a step from the categories below. These were deliberately
carved out of Phase 1 either because the step has no MATCH equivalent,
requires execution-model changes, or warrants a dedicated design effort.

| Category | Steps | Why out | Phase 2 path |
|---|---|---|---|
| Optional sub-traversal | `optional(traversal)` | Gremlin drops the row when the sub-traversal yields nothing; MATCH emits the row with the inner alias `null`. The two outputs differ on the case `optional` exists to express. | Drop-on-null filter at the boundary step, or a MATCH-level alternative pattern, or both — designed in Phase 2 |
| Nested NOT without a tree-bearing OR | `not(where(out(L)))`, `not(not(out(L)))` | Nested detached checks need a supported boolean scope. Only wrappers around a tree-bearing OR provide that scope. | Keep native execution. |
| Variable-depth traversal | `repeat().until(...)`, `repeat().times(n)` | MATCH `WHILE` / `maxDepth` requires careful translation of the loop condition + termination semantics | Map `until` → `whileCondition`, `times` → `maxDepth` on `SQLMatchPathItem` |
| Stateful side-effects | `sack()`, `store()`, and `aggregate()` outside [children-link exclusion](#children-link-exclusion) | MATCH does not provide Gremlin traverser state | Stay native |
| Lambda steps | TinkerPop lambda steps (`map(λ)`, `filter(λ)`, `sideEffect(λ)`, …) | Arbitrary user code is untranslatable | Stay native; potentially inline simple Gremlin expression lambdas later |
| Subgraph extraction | `subgraph(label)` | Not a pattern match | Stay native |
| Path manipulation | `simplePath()`, `cyclicPath()`, advanced `path()` | Per-traverser path history isn't materialized by MATCH | `returnPaths = true` / `returnPathElements = true` on `MatchPlanInputs` covers basic `path()`; `simplePath` / `cyclicPath` need extra checks |
| Imperative branching | `choose(traversal).option(...)` | Branch-on-traverser has no MATCH equivalent | Stay native or future per-row branch construct |
| Custom DSL steps | `executeInTx()`, `computeInTx()` | Execution-model concerns, not a query shape | Stay native |
| Edge-returning terminals | bare `outE(L)` / `inE(L)` / `bothE(L)` without a closing vertex hop or `select` | Edge hops that close with `inV`/`outV`/`otherV` and `outE(…).as(e)….select(e)` translate and emit `Edge`. A bare edge terminal with no select still declines. | Accept bare edge terminals when projection is complete. |
| User-facing edge alias (residue) | edge `as(e)` without a later `select(e)` that projects the edge | Bound edge aliases used by `select(e)` translate. Labels that never project as edges stay internal. | — |
| Mid-traversal list-shaping (residue) | `fold().unfold().has(...)` and other unsupported uses | The translator admits the `groupCount().unfold()` entry path and the `fold().flatMap(...)` of [children-link exclusion](#children-link-exclusion). Other mid-chain list-shapers decline. | Per-step recognise-or-decline for remaining list-shapers. |
| `groupCount().unfold().limit(n)` without `order()` | entry-mode slice with no total order | Native `HashMap` iteration order and MATCH first-seen order cut different entry sets. `unfold().order().by(…).limit(n)` translates. | — |

**Type-keyed recognizer dispatch ships in Phase 1** (see "Recogniser
dispatch" in Class Design). No follow-up migration is queued for
Phase 2.

**Cross-query plan caching is Phase 1**, not Phase 2. The cache keys
on the value-independent traversal shape. Predicate values are bound as
parameter slots rather than folded into the key (see "Parameter
binding"), so one plan serves every parameter value without thrashing
the cache. Track 6 measures end-to-end perf with cache enabled.

**The unified exact `count(*)` path is Phase 1. Approximate count is
Phase 2.** Phase 1 ships the shared engine count short-circuit on the
MATCH planner, so SQL, GQL, and translated Gremlin class-count all run the
same exact, snapshot-isolated `CountFromClassStep` (see "Aggregation
barrier semantics"). The genuinely O(1), non-snapshot-isolated
`approximateCountClass` primitive stays detached from query execution as
it is today. Wiring it in as an opt-in count mode is Phase 2.

**Phase 2 step-list audit.** Phase 2 opens with a sweep of the full
TinkerPop step reference (https://tinkerpop.apache.org/docs/current/reference/),
classifying every step into one of: *(a)* candidate for translation
(produce a recognizer), *(b)* permanent decline (stays native — lambda
steps, sack(), store(), subgraph(), …), *(c)* needs design effort
(optional, path manipulation, repeat(), choose()). The table above
captures the Phase 1 decisions. The audit fills in the long tail
before any Phase 2 implementation track lands.
