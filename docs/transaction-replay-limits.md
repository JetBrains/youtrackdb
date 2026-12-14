# When transactions replay after a stale index error

A stale index error means that an index handle cannot use its expected index engine.
The handle identifies the index in memory.
The engine stores and updates its entries.
The failed transaction cannot resume or repeat its commit preparation.
A retry must start a new transaction.
Replay means running the transaction body again, including the commands that prepare its changes.

A Structured Query Language (SQL) block with `COMMIT RETRY` can replay its body.
The number after `RETRY` limits the total attempts.
When attempts run out, `ELSE CONTINUE` gives the block an empty result.
`ELSE FAIL` or no `ELSE` reports the last error.

If `ELSE` has a body, it runs once.
An explicit `RETURN` in that body supplies the block result regardless of the failure choice.
Without `RETURN`, `AND CONTINUE` gives an empty result, while `AND FAIL` or the default reports the last error.

Scheduled functions allow up to ten attempts to save the status at the start of a run.
If all attempts fail, the scheduler logs the error and skips that run.
Retries can run out while a rebuild replaces an index engine.
They can also run out while a legacy drop removes an index outside a transaction.
Nested retry limits multiply when one retry loop runs another.

## Decide whether to retry

Only replay a body that is safe to run again.
In particular, check whether it can repeat an external effect or a commit that already saved its changes.

- **Deprecated function execution.** `Function.execute(DatabaseSessionEmbedded, Map<Object, Object>)`
  tries the whole function body up to ten times on retryable errors.
  It reports the tenth error if all attempts fail.
  Other function entry points run the body once per call.
  Replay can repeat earlier commits made by the body.
- **Plain session commit or commit with monitoring.** A commit has no body to replay.
  The application receives the error.
- **Embedded helpers.** `executeInTx` and `computeInTx` run a body inside the application and commit once.
  Add a retry loop with a fixed limit around the helper if the body is safe to replay.
- **Nested transactions.** A transaction that starts inside an active transaction cannot replay on its own.
  A nested SQL retry can roll back work that the inner body cannot recreate.
- **Direct Gremlin commit and Gremlin helpers.** Gremlin is a graph traversal language.
  Neither path replays traversals. The helpers report commit failures to the caller.
- **Storage commit with record identities allocated in advance.**
  Prepared changes and allocated identities do not provide a body to replay.
- **Commit that also applies schema changes.** The commit can fill an index created in that transaction.
  No internal replay occurs. Retry from the application only if the schema changes are safe to repeat.
- **Explicit index commands.** `PUT` adds an entry. `REMOVE` removes an entry. `CLEAR` removes all entries.
  Replaying record changes does not recreate these commands.
  A retry must find the intended index and issue the commands again.
- **Batches from an iterator or stream.** The same limit applies when the rebuild fills an index in batches.
  The database cannot replay input it has already read. Earlier batches may already be saved.
- **Transactions with callbacks or listeners.** These run application code at specific points in a transaction.
  Check that repeated calls cannot duplicate external effects.
- **Scheduled function body and save of the final status.** The scheduler does not retry a stale commit in either step.
- **Failure after saving the commit or failure with an unknown outcome.**
  Do not use stale index retry for these failures. The commit may already be saved.
- **Remote Gremlin transactions.** The driver submits the commit once and reports any failure to the caller.
  It does not resubmit the commit or the traversals.
  The application can retry in a new transaction if the commit is known to have failed and replay is safe.
