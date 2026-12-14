# Completion listener values

Core provides query and write-commit listener interfaces in
`com.jetbrains.youtrackdb.internal.common.profiler.monitoring`.
These interfaces are internal, not part of the supported public Java API.
Callbacks run synchronously. Slow listeners delay the calling operation.

## Process-wide registration

Trusted code can register query and write-commit listeners through `YourTracks`.
The registration and removal methods take the internal listener types.
These methods have the same support level as those interfaces.

Process-wide query listeners receive embedded Gremlin query completions.
Process-wide write-commit listeners receive outer write-commit outcomes.
Selection does not filter by database or user.
A process-wide listener can observe every database and user in the process.

The registry keeps listeners in registration order.
It compares objects by identity, not by equality.
Registering the same object again leaves its position unchanged.
Removing and registering it again places it last.
Each registration or removal takes effect as one change.
The method returns true only if it changes membership.

The outer transaction captures both listener lists at begin.
Nested work and implicit reads in that transaction keep the same lists.
Removal does not revoke a selection already taken.
Changes to the registry apply to the next transaction that begins.

For SQL work without a transaction, the selection contract reads the registry once at entry.
It selects only query listeners and has no transaction tracking identifier.
A later begin does not replace the operation's selection.
SQL does not yet use this contract.

Listeners must handle concurrent calls from different sessions.
Synchronous callbacks run on the calling thread.
Registration does not allow concurrent use of one transaction.

## Embedded Gremlin transaction settings

Use `withQueryListener` and `withTransactionListener` on the Gremlin transaction to add listeners.
These methods have the same support level as the internal listener interfaces.
Each kind of listener runs in insertion order.
Adding the same object again leaves its position unchanged.
Two distinct objects stay in the list even when they compare equal.

Configure the Gremlin transaction before open or while it is open.
The frontend transaction is the underlying session transaction.
It exposes the settings until it closes, then returns shared empty settings.
A Gremlin status callback can read the completed settings from the Gremlin transaction object.
That object retains them through status notification and teardown.
A status callback that opens a transaction starts with fresh settings.

The guarantee covers transactions that the object from `g.tx()` opens and completes.
A transaction started directly on the session starts with shared empty settings.
For example, a script passed to `g.yql()` can roll back and start a replacement.
Put the YouTrackDB Query Language (YQL) transaction statements inside a block such as `IF`.
The replacement receives the settings when the Gremlin transaction object next configures it,
reads its monitoring settings, or completes it.

`withTrackingId` stores an explicit tracking identifier.
Query and commit details report the effective identifier through `getTransactionTrackingId()`.
The effective identifier is the explicit value if set.
Otherwise it is the frontend transaction's numeric identifier.

The metrics strategy checks for query listeners before installing a step.
It checks the captured registry and configured listeners when a transaction is open.
Before open, it checks the live registry and listeners configured for the next transaction.
A sole query listener of `QueryMetricsListener.NO_OP` does not enable monitoring.
If monitoring is enabled, the metrics strategy uses the same inspection open as other
traversal strategies. It calls the configured read-write behavior if the transaction is closed.
If that behavior leaves the transaction closed, the strategy still installs the step.
If the behavior throws, strategy application stops.

Outside a transaction helper, an inspection open does not mark the transaction as caller-active.
A standalone schema command commits an open inspection transaction first.
Commit status callbacks run before the schema command executes.
Inside a helper such as `computeInTx`, a strategy open creates a caller transaction.
A later schema command joins that caller session.
Adding the first listener after strategy application does not add a metrics step.

At first advance, the step selects the active transaction's captured process-wide listeners
in registration order, followed by its configured listeners in insertion order.
Registration through `YourTracks` and `withQueryListener` is independent, so registering the same
object in both scopes yields two calls.
Without an active transaction, the step selects process-wide listeners from one live registry read.
It then selects the listeners visible on the Gremlin transaction object.
In that case, the effective identifier is `null`.

A rollback directly on the session can leave no active transaction when a query starts.
A query can also start in a Gremlin commit or rollback status callback before a new transaction opens.
A later begin does not change the selection or identifier.
An empty selection does not start timing. A replay after reset selects listeners again.

Close calls each selected query listener once with the same details.
An exception, linkage error or assertion error from one listener does not stop later listeners.
Other errors propagate. The log record names the listener class and failure class.
It includes no query text, parameters, exception message or cause chain.
A logging failure does not stop delivery unless it is a `VirtualMachineError` or `ThreadDeath`.
Those errors propagate.

## Write-commit delivery

Both session and Gremlin commits start measuring after commit veto checks and record preprocessing.
At that point, the commit checks whether it has a listener recipient. It reads the tracking identifier
and timing mode and starts measuring only when it has at least one recipient. It still checks
listener membership when no listener is selected. Changes that a before-commit session callback
makes to these settings affect this commit. A direct session commit with no attached settings uses
`LIGHTWEIGHT` timing.
Set the tracking identifier before the first operation if query and commit details must agree.

Delivery visits the process-wide listeners captured at outer begin first.
It then visits the attached listeners in insertion order.
Read-only commits, nested commits, begin and explicit rollback do not produce an event.

Success delivery starts when storage commit returns.
It precedes session after-commit work and transaction close.
Failure delivery starts after rollback and its cleanup.
If `SessionListener.onAfterTxRollback` throws an `Error`, such as an `AssertionError`,
the caller receives that error and failure delivery does not start.
The failed-commit duration includes time spent in session rollback callbacks.
Neither duration includes time spent in write-commit outcome listeners.

An exception, linkage error or assertion error from one listener does not stop later listeners.
The log record names only the listener class and failure class.
It includes no operation data, exception message or cause chain.
Other listener errors propagate. A logging failure stops delivery only for
`VirtualMachineError` or `ThreadDeath`.

An error that interrupts delivery after successful storage commit does not undo the write.
The transaction closes and releases the schema lock before that error propagates.
If an error interrupts failure delivery, it carries the original commit exception when suppression
is available.

If only transaction close fails, `commit()` throws the close exception after storage commits the
write and listeners receive success, without a rollback.
Do not treat this exception as proof that the write did not happen.

A commit listener runs on the thread that commits the write. The following rules apply to that
thread and to the session that commits the write.

The listener cannot start or join a transaction on that session. It cannot run a query,
execution plan, command or script. It cannot browse, load, create or delete records or check
whether a record exists. It cannot use transaction helpers, commit, roll back or close the
session.

Calls that need a bound record cannot read or change its content. Examples include property
reads, `toJSON`, reading a blob stream and `updateFromJSON`. Formatting a loaded entity with
`toString` reads its content. Comparing it with a record identifier using `equals` loads a
record. Both calls are rejected.

The listener can read state the record already holds. Examples include identity, version, the
dirty flag and the lazy loading flag (`isLazyLoad`). It can compare two records from the same
session. The rule does not cover result sets, cursors or collection values obtained before commit.

The engine does not check methods it uses only to build, fill or refresh records in memory.
Examples include `fromStream` and `setDeserializedPropertyInternal`.
A `fill` with `dirty` set to `false` also skips the check. It does not mark the record dirty.
A listener must not call these methods. They can change the object in memory but do not change
stored data.
The engine rejects `fill` with `dirty` set to `true` as a record change.

The transaction handle allows status reads. Only an active handle reports its nesting depth.
It rejects other operations, including collection
factories such as `newEmbeddedList`. The Gremlin transaction object rejects open, reopen,
read-write, commit, rollback and close. It also rejects the first advance of a query on that
session. A prepared traversal that needs neither database access nor query monitoring can
still produce a value.

A rejected call throws an `IllegalStateException` with no operation data. If the listener lets
it escape, delivery logs only the listener class and failure class. Later listeners still run.
The commit keeps its normal result.

The listener can activate the session. It can read status and monitoring settings and change
Gremlin transaction settings. Internal session methods outside the listed entries are not
covered.

TinkerPop status callbacks run outside this rule. When both notifications occur, the status
callback follows write-commit delivery. Session after-commit and after-rollback listeners and
record hooks also run outside the rule.

Work through another session follows the normal database rules. A schema write on the listener
thread fails if the outer transaction holds the schema lock. Do not wait for another thread to
change the schema while holding that lock. A process-wide listener receives writes that it
commits through another session. The listener must limit its own recursion.

The rule does not cover closing a graph object. Closing a graph can call a covered close method
or shut down the pool.

Avoid shutting down the pool or database from a listener. Pool shutdown closes the pool and
logs the committing session's refusal to close. The pool call returns normally. After a direct
commit, close the session that refused shutdown to release its storage resources. The closed pool
does not cause this close to fail. The session can still report its own close failure. Gremlin
closes the session for the completed transaction, not one opened for a newer transaction.

Shutdown from another thread is not rejected. Session teardown can wait until the commit ends.
Database shutdown can close sessions during delivery.

## Thresholds and tracking values

`withSlowQueryThresholdOverride` stores a nonnegative `Duration`.
An unset threshold is absent. Zero is a valid threshold, not a way to leave it unset.
The setting does not change query execution or listener delivery.

At first advance, the query fixes both tracking identifiers and the threshold override.
Transaction replacement or completion does not change these values.
`getExplicitTrackingId()` returns null when unset or when no transaction is active.

`getSlowQueryThresholdOverrideNanos()` reports the configured override in nanoseconds.
An override above the range of a signed 64-bit integer reports the largest representable value.
The query also reports the caller summary if supplied.

Commit details report the explicit identifier, or `null` when unset.
They do not expose a database name or threshold.

## Values and lifetime

`QueryDetails` and `TransactionDetails` are callback-scoped views.
Do not retain either view.
Copy owned identity strings, caller summaries, timing and outcome values during the callback.
`QueryCompletion.capture(details)` copies only these scalar query values.
It never reads query text, a plan or Context.

Producers must capture entry-bound identity and transaction choices before execution.
Completion must use that capture, not a later transaction.

For every completion value, null means that the value is not available.
A present zero is a real zero.
Check for null before reading a number as a primitive `long`.
A present row count of zero means that the query returned no rows.
A present threshold of zero is a valid override.

Start and finish are real epoch timestamps in nanoseconds.
They differ from EXACT active execution duration, which excludes consumer pauses.
The callback parameters continue to carry the measured duration.

A query that starts without a transaction has a `null` transaction tracking identifier.
The explicit tracking identifier is also absent.
Do not use `0`, an empty string or another placeholder.
With a transaction, the tracking identifier can use its numeric fallback.
Only an explicitly supplied identifier belongs in an explicit-only tracking attribute.

`CompletionOutcome` holds success or failure plus the failure class name.
On success, the error type is `null`.
When the outcome is unknown, both the outcome and the error type are `null`.
Never retain an exception, its message or its cause chain.
Never put raw query text or parameter values in a completion snapshot.

Caller summaries and identifiers are caller-owned data, not automatically sanitized text.
Consumers must apply their privacy policy before storage or export.

Live plans, lazy query text, results, transactions and Context values remain callback-scoped.
Context can contain arbitrary host objects.
It is deliberately absent from `QueryCompletion`.
Optional text and plan inspection must remain demand-driven.

## Context dependency

Core depends on `io.opentelemetry:opentelemetry-context` 1.66.0.
The root OpenTelemetry bill of materials manages this version and its
`opentelemetry-common` dependency.
Core includes no OpenTelemetry software development kit or exporter.

The embedded artifact excludes both libraries from its shaded contents.
Its published dependencies supply the original packages.
Host and core therefore share one Context class and the same Context storage.
Applications must not add another relocated copy.

Both dependencies declare the Apache License, Version 2.0.
Their Maven metadata supplies the license link.
The published jars contain no license or notice entries.
The Maven license declarations apply to both artifacts.
