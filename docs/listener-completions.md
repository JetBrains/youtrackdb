# Completion listener values

Core provides query and write-commit listener interfaces in
`com.jetbrains.youtrackdb.internal.common.profiler.monitoring`.
These interfaces are internal, not part of the supported public Java API.
Callbacks run synchronously. Slow listeners delay the calling operation.

## Process-wide registration

Trusted code can register query and write-commit listeners through `YourTracks`.
The registration and removal methods take the internal listener types.
These methods have the same support level as those interfaces.

Registration controls selection. It does not yet enable global callback delivery.
Selection does not filter by database or user.
When delivery is available, a global listener can observe every database and user in the process.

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

A query without a transaction has a `null` transaction tracking identifier.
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
