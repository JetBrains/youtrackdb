# Release Notes

Behavioral changes that affect an existing deployment. Read the entry for every version
between your current version and your target version.

## Unreleased

### Record IDs after a collection drop

A record ID contains a collection ID and a position. A collection holds records.
With this feature, the database never issues the same record ID twice in committed operations.
This guarantee assumes you do not restore an older backup or downgrade the database.
The database can issue a position again if the operation that issued it rolls back.

Existing databases do not need a migration for this feature.
All existing collections keep their record IDs.
A logical export and import does not preserve record IDs.
The import assigns new record IDs to the records that it creates.
If the import updates an existing record in the target database, that record keeps its record ID.

The database keeps one minimum position for new collections across restarts.
The value starts at 0 and can only rise.
New collections start at 0 until the first drop of a collection that issued a position.
Deleted records and reserved positions count as issued.
A drop raises the minimum position if needed to exceed every position the collection issued.

The start position of a collection equals the minimum position when the database creates it.
The start position never changes for that collection.

For example, collection 12 issues positions 0 through 99 before you drop it.
If the next collection reuses collection ID 12, its first record has position 100 or higher.
Here is what happens if you use a stale record ID from that drop, such as `#12:7`:

- A read reports "record not found".
- An existence check answers no.
- An update fails in the same way as an update of a missing record.
- A delete changes nothing.

If you supply a position below the start position of a collection, the create fails.
It writes nothing.

Only a drop that raises the minimum position raises the start position of later collections.
A position can exceed 32 bits.
Compact encodings of links use more bytes for large positions.
No setting disables this feature.

The last valid position is 9,223,372,036,854,775,806.
That value is one below the largest signed 64-bit number.
An allocation beyond it fails with an error that names the collection.
The failure does not stop the storage.
The database rolls back the transaction that requested the allocation.
Other transactions continue, including allocation in collections with positions left.

Before a restore or a downgrade, consider these limits:

- A restore of an older backup restores its earlier minimum position.
  The database can issue record IDs that it issued after the backup.
- The database does not know about drops that occurred before this feature.
  A stale record ID from one of those drops can still identify a later record.
- An older version that supports the storage format still cannot open the database
  if any collection has a start position above 0.
  If no such collection exists, this feature does not prevent the older version from opening it.
  That version ignores the minimum position, even if it is above 0.
  Its drops do not raise the minimum position. Its new collections start at 0.
  An application with a stale record ID can then read, change, or delete a later record.

### Partial Gremlin-to-MATCH translation

The embedded translator tries full translation first. If full translation declines,
an eligible generated local `V()` traversal can run a MATCH prefix followed by native Gremlin.
Both `youtrackdb.query.gremlin.toMatchTranslator.enabled` and
`youtrackdb.query.gremlin.toMatchTranslator.partial.enabled` default to `true`.
Turning the first setting off bypasses both modes. Turning only the second off leaves full
translation available. When a database has no override for a setting, the check uses the live
global value.

For an idle, uninstalled generated local `V()` root, reset is allowed when that pool name
has no storage registered in this manager and the calling graph holds no session, or when
the registered database is ready and either switch is off. A database that was opened and
later unloaded qualifies again. Reset samples the full switch first and reads the partial
switch only if full is on. These reads are sequential, not atomic. Preparation samples its
own settings when it runs, even if reset previously succeeded. A root with an installed
partial plan refuses reset even if a switch is now off or the database is no longer
registered. Reset also refuses when a registered database is not ready, when open or close
is still in progress, or when it cannot read the needed live settings without waiting.
The check uses the pool's exact name. It does not look for the same files under another
name. Build a fresh traversal to retry.

### Storage record cache

YouTrackDB maintains an in-memory record cache for each storage.
The cache is on by default and uses an approximate limit of 256 mebibytes per storage.
Items expire about 10 minutes after their last store.
Database sessions do not read from the cache.
See how to [configure the cache](storage-record-cache.md).

### Concurrent edge additions merge by default

A transaction can fail if it tries to write a record based on an older version than
the current one. This failure is a version conflict. Concurrent edge additions to the
same existing vertex can now merge instead. See the
[merge conditions](getting-started.md#9-transactions).

The `youtrackdb.storage.mergeConcurrentEdgeAdditions` setting defaults to `true`.
YouTrackDB reads it when it opens or creates the database storage. Opening another session on
already open storage does not change the value. YouTrackDB does not save the value.
`ALTER DATABASE` cannot change it.

Set the option to `false` to keep version conflicts for concurrent edge additions:

- For embedded use, create a `BaseConfiguration` from Apache Commons Configuration.
  Call `configuration.setProperty("youtrackdb.storage.mergeConcurrentEdgeAdditions", false)`.
  Pass it to `YourTracks.instance(path, configuration)` when you create the manager,
  before it opens or creates the database. If a manager is already open for that path,
  `YourTracks.instance` reuses it and ignores the new configuration.
  Set the value before the manager creates any in-memory database. Closing the manager
  deletes its in-memory databases.
- For a server, set the key to `false` in the `properties` map in `youtrackdb-server.yaml`.
- To set the default for the Java process, use
  `-Dyoutrackdb.storage.mergeConcurrentEdgeAdditions=false` on the Java command line.
  An explicit value in the embedded or server configuration takes precedence.

With merging enabled, two transactions can read the same edge count and both add an edge.
Code might rely on a version conflict to enforce a count limit or to assign the next position
from the count. Set the option to `false` if the code relies on that conflict.
A merge still respects schema size limits on each link bag. Each limit covers edges of one
class in one direction.

### Storage defaults to 4 KB pages

A process with no page-size setting uses 4-kilobyte (KB) pages.
The default maximum index key size is 1,228 bytes at 4 KB and 2,457 bytes at 8 KB.

A 4 KB process refuses to open an 8 KB database or restore an 8 KB backup.
To keep using those files, set `-Dyoutrackdb.storage.diskCache.pageSize=8` on the Java
command line and restart. Use 8 KB only if you know the source used 8 KB.
To change the page size, [export and import](operator-migration-procedure.md#convert-to-a-different-page-size).
For backups without a recorded size, see [Choose the restore page size](backup-restore.md#choose-the-restore-page-size).

A server or container exits with status 1 before it listens if it tries to open an 8 KB
database at startup while using 4 KB pages. This includes the system database, `OSystem`.
Set the Java property through `JAVA_OPTS` for the server script. In the Docker launch
command, add `-e JAVA_OPTS=-Dyoutrackdb.storage.diskCache.pageSize=8` before the image name.
The `properties` map in `youtrackdb-server.yaml` cannot set the process page size. Remove
any page-size entry from that map or make it match the process size.

An explicit `youtrackdb.btree.maxKeySize` must not exceed 30% of the page size, rounded
down to a whole byte. For example, a value of 2,000 prevents database creation and open
at 4 KB. To keep that limit, set the process page size to 8 KB. To create a database
at 4 KB, set a limit of at most 1,228 bytes instead. To open an existing database, match
both its page size and its recorded key limit. If you created it with a custom limit,
set the same `youtrackdb.btree.maxKeySize` on every open.

### Non-index ORDER BY evaluates keys on first demand

The non-index `ORDER BY` sort step stores keys only for items with a modifier or an edge lookup.
It computes each stored variant at most once per row, when a comparison first needs it.
A variant comes from a row field or from metadata.

Cheap items keep direct reads on each comparison. Other row-comparison callers continue to compare
rows directly. Unused keys are not evaluated. A single-row sort evaluates no key.

**Who is affected.** Keys with side effects, such as sequence methods, or mutable context
reads, such as `$current`, run fewer times and in first-demand order. Their values and result
order can change. Stable keys do not depend on evaluation order, side effects or mutable
context. Their order, collation, null placement and direction are unchanged.
See [ORDER BY evaluation](yql/YQL-Query.md#order-by) for the variant selection rule.

### Gremlin property ordering shares the MATCH class rule

Gremlin `order().by(key)` uses the label class or the common ancestor of several labels.
Without a label filter, a supported hop uses the edge LINK schema to choose the collation class.
Label filters take precedence over LINK declarations.
Native and translated `values(key).order()` also use this rule for the extracted property's
collation, at vertex starts and after hops. They preserve extracted values and configured null
placement. Their order can change when the resolved declaration differs from the previous fallback.
A following slice can return different values. Missing properties still emit no value.

**Who is affected.** Queries whose resolved class declares a different collation from the
previous fallback can return records in a different order. This applies to native and translated
Gremlin execution. A following `range` or `limit` can return different records.
The change can select a declared collation or restore default comparison.
Aliases reached through `select` keep the hierarchy fallback.
Hand-written MATCH and GQL queries keep their class rules and ordering.

### Disk page-set commit settings

Two process-wide settings control page-set commits for disk storage:
- `youtrackdb.storage.diskCache.commitPageLimit` limits changed pages per commit.
  The default is 1024 pages. The valid range is 1 to 2147483647.
  Its environment variable is `YOUTRACKDB_DISK_CACHE_COMMIT_PAGE_LIMIT`.
- `youtrackdb.storage.diskCache.commitPinBudgetPercent` sets the shared pin budget as a
  decimal percent of read-cache pages. The default is 1.0. The valid range is 0 to 15
  inclusive. NaN and infinity are not valid.
  Its environment variable is `YOUTRACKDB_DISK_CACHE_COMMIT_PIN_BUDGET_PERCENT`.

The budget rounds down to whole pages. The effective commit limit is the smaller of
the page limit and the budget. A zero budget turns the page-set protocol off.
A positive percent that rounds down to zero pages also turns it off and logs a startup
warning with the setting, percent and cache page count. An invalid value stops engine startup.

Set these values for the whole Java process through system properties or environment
variables. The engine reads them once at startup. They are not changeable at runtime.
A value in a per-database-factory `YouTrackDBConfig` has no effect.
The in-memory engine does not use these settings, but embedded startup also starts the disk
engine and validates them.

A large budget can keep the cache above its configured size while pages stay pinned.
The frame pool can keep freed memory. The automatic cache size leaves little free memory,
so choose a large budget only when the server has enough memory.

### Storage format 25 requires export and import

Storage format 25 persists link-collection allocation state. The state prevents identifier reuse after an empty live collection survives a restart.

YouTrackDB rejects databases from storage format 24 and earlier. Export the database with the YouTrackDB release that created it. Then import the dump with this version.

Follow the [database migration procedure](operator-migration-procedure.md). No automatic or in-place migration exists.

### ORDER BY null placement is configurable

YouTrackDB now accepts `NULLS FIRST` and `NULLS LAST` on each YouTrackDB Query Language
(YQL) `ORDER BY` sort item.
The clause controls one item and comes before its optional `COLLATE` clause.

**Who is affected.** Queries that need a null order other than the shipped direction-specific
placement can now request it. Existing queries keep their prior results under the shipped values.
Ascending order ships with nulls first. Descending order ships with nulls last.

**How to configure the server.** Set `youtrackdb.query.orderBy.nullsPlacementAsc` or
`youtrackdb.query.orderBy.nullsPlacementDesc` to `FIRST` or `LAST`. Set these keys as Java
system properties at startup:

```
-Dyoutrackdb.query.orderBy.nullsPlacementAsc=LAST
-Dyoutrackdb.query.orderBy.nullsPlacementDesc=FIRST
```

An explicit YQL clause wins over the setting for that sort item. The values take effect when
YouTrackDB reads the properties at startup.

**How to configure one Gremlin traversal.** Use the public application programming interface
(API) parameters `YTDBQueryConfigParam.orderByNullsPlacementAsc` and
`YTDBQueryConfigParam.orderByNullsPlacementDesc`. Both parameters declare `String` values and
accept `FIRST` or `LAST` without case sensitivity.

```java
graph.traversal()
    .with(YTDBQueryConfigParam.orderByNullsPlacementAsc, "LAST")
    .with(YTDBQueryConfigParam.orderByNullsPlacementDesc, "FIRST");
```

The per-query parameters override the corresponding server settings and shipped values.
Caller-supplied comparators retain their own null handling. `Order.shuffle` is unchanged.

### Gremlin order by keeps a record that lacks the ordered property

A global-scope Gremlin `order()` step used to drop a record that carries no value for the
ordered property. That drop acted as a filter. It now keeps the record and sorts it as a
null key, the way the YouTrackDB Query Language (YQL) sorts a missing column.

**Who is affected.** Any query of the form `order().by(key)` over records where the key is
absent on some of them. Such a query returns MORE ROWS after the upgrade. A count after an
order returns a larger number. A `limit` after an order can return different records.

**Why the change.** The Gremlin result and the YQL result for the same sort disagreed. One
dropped the record and the other kept it. The two now agree.

**Nothing else changed.** A local-scope order, a `select` modulator, a `values` step, a
`group` modulator and a `dedup` modulator all keep their current filtering behavior.

**How to restore the old behavior.** Set
`youtrackdb.query.gremlin.orderIncludesMissingKey` to `false`. A deployment can set the
value without recompiling, through a Java system property at startup.

```
-Dyoutrackdb.query.gremlin.orderIncludesMissingKey=false
```

One traversal source can also opt out through the public application programming
interface (API) constant `YTDBQueryConfigParam.orderIncludesMissingKey`.

```java
graph.traversal().with(YTDBQueryConfigParam.orderIncludesMissingKey, false);
```

`StandardOrderSemanticsStrategy` also selects standard order semantics for one traversal source.
Do not combine the strategy with an explicit `orderIncludesMissingKey=true` option.
YouTrackDB rejects that contradiction.

An explicit per-traversal option has the highest precedence. The strategy ranks next.
A database configuration ranks below both traversal routes and above the global setting.

**Known limitation.** Under the including default, an ordered query can lose duplicate
rows. Three conditions must hold together. Several source records reach one target over a
hop, the order key carries an index, and the order applies to that target. The loss affects
the translated path only, and it drops duplicates rather than whole records. The limitation
stands in this version, and a later version repairs it. The
[Gremlin order by guide](gremlin-order-by.md) states the conditions and the workarounds.

**No detection tool exists.** Nothing reports which of your queries change their result.
Review every query that orders by a property which some records do not carry.
