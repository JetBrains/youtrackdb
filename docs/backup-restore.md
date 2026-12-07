# Backup and Restore (Operator Guide)

This page describes the binary backup files of YouTrackDB. It covers supported backups,
older-backup migration, restore admission, and temporary disk space.

Export and import of a JavaScript Object Notation (JSON) dump is a different procedure.
See [Database Migration Procedure](operator-migration-procedure.md) for that procedure.

## Backup units and backup chains

One backup writes one **backup unit** file with the `.ibu` extension. A **full backup**
starts a chain. Each later **incremental backup** appends one unit to that chain. A restore
replays the full backup and each following increment from the same database.

Each unit carries a small **backup header** at its tail. The header records the database
identifier as a universally unique identifier (UUID). It also records the unit position,
covered log range, and full content hash code. Versions 4 through 8 have a metadata
checksum and a force-barrier flag. The flag states whether the writer made the payload
durable before it wrote the tail.

The **storage layout** describes how the database stores its files. New backups of a
layout 27 database use backup format version 7. New backups of a layout 28 database
use backup format version 8. See [Backup version and layout compatibility](#backup-version-and-layout-compatibility).

Versions 7 and 8 have the same header fields and the same 126-byte tail size.
Both record the page size and optional **continuity** fields. Continuity identifies
tracker history with a tracker UUID and a generation UUID.
The changed-page tracker records which pages changed.
A generation groups those tracked changes.

An output with a force capability records the generation selected for consumption.
The tracker consumes that generation only after output and tracker completion are durable.
An unfinished earlier generation makes either kind of output record absent continuity.
Absent continuity uses zero identifier slots.

The metadata checksum protects the continuity fields.
The full content hash also protects them.
These fields do not change restore admission.

A matching pair alone does not prove that tracker history is safe to use after startup.

### Page selection and full reads

A **candidate** is a page that the changed-page tracker marks as possibly changed.
A **full read** reads all current pages instead of only candidates.
A full read is not a new full backup.
An incremental backup still appends one unit to its chain.

Page selection needs trusted tracker history and a matching continuity pair at the chain head.
The pair contains the tracker identifier and generation identifier.
Historical heads without a pair use a full read.
Older heads also use a full read when their pair does not match.
An older head from custom output can share the current pair and select candidates.
That output keeps the previous completion and merges marks back instead of consuming them.

The writer checks trust before page selection and again before copying the write-ahead log (WAL).
Trust loss before the first check makes the whole request use a full read.
Any trust loss between the checks fails a selected request, even when it has no candidates.
Mark allocation failure, checkpoint save failure and mark merge failure can each cause trust loss.
The tracker merges the selected marks back into active history.

The retained failed output has no tail.
Later extension and restore refuse that output.
An operator must resolve it before the next backup can extend the chain.
See [Unreadable backup output needs an operator decision](#unreadable-backup-output-needs-an-operator-decision).

The **inventory snapshot** lists the files that the unit will copy.
A file adopted after that snapshot is absent from the unit.
Adoption means registering existing file content with the storage.
Pages changed between the chain head and the unit end can then be missing from the chain.
Full reads have the same limitation.
Adoption between the two trust checks fails a selected request instead of completing it.

Non-durable files do not keep their changes in the WAL.
They always use a full read.
Page selection does not repair missing non-durable data.
Selection reduces page reads but does not guarantee a faster backup.
Scattered reads can be slower than a sequential full read.

Custom output without a force capability records the previous completed continuity pair,
or absent continuity when no pair exists. The tracker merges the pending generation back
into active history instead of consuming it.
Such output can select candidates only after a durable completion from force-capable output exists.
Deployments that use only output without force capability always read all pages.
The force-barrier flag does not certify that the final flush or close succeeded.

An output with a force capability can make preceding bytes and the file length durable.
The writer flushes the payload and padding before the first force call.
After writing and flushing the tail, it calls that capability a second time.
Complete-unit durability requires both a successful second force and successful close.
An output without this capability has no such durability guarantee.

Local file output also forces the file during close.
Local directory synchronization remains best effort.
An input/output error during directory synchronization does not fail the backup.
A successful local backup therefore does not strictly guarantee durable publication of
its new file name.

An incremental backup checks the chain before adding a unit. If the input supplier can read
the tail, it can check metadata without reading the full payload for versions 4 through 8.
When the supplier provides a complete tail, extension refuses layout 28 with versions 3 through 7
before a full read. It also refuses layout 27 with version 8 before a full read.
For other pairs in versions 3 through 8, extension reads a candidate for the chain head in full
if it has no force-barrier flag. This includes units with a layout that this build does not accept.

For a supported pair, a newest unit with a valid metadata checksum and a present force-barrier
flag needs only the metadata check. A newest unit in version 3 or without the flag needs a full
content hash check. So does a unit with a failed metadata checksum.

A unit below the chain head needs only header admission.
With a tail-read supplier, extension reads only its tail. This includes a version 3 unit
below a head in any version from 4 through 7 on layout 27.
Without tail reads, the supplier reads the complete unit, but admission still skips the
full content hash check when the metadata is valid. An unreadable tail stops extension.

Restore accepts a unit only if its full content hash matches. For versions 4 through 8,
the metadata checksum must also match. Extension can admit a unit from its header alone.
That check does not detect payload damage.

## Run a backup or restore

Java applications use these public entry points:

- Call `YTDBGraphTraversalSource.fullBackup(Path)` to create a full backup.
- Call `YTDBGraphTraversalSource.backup(Path)` to create or extend an incremental chain.
- Call `YouTrackDB.restore(databaseName, path)` to create a database from a backup chain.
- Call `YouTrackDB.restartInterruptedRestore(...)` to restart an interrupted restore.
  This last entry point supports embedded connections only.

Server clients can call the `ytdbFullBackup` and `ytdbIncrementalBackup` Gremlin services.
Each service accepts a string `path` parameter. These service paths refer to the server host.

The `YouTrackDB.restore(...)` overloads also support remote connections. A remote restore path
refers to the server host.

## The header records the database format and creation completion evidence

A backup header of this release also records two semantic values:

- The **database format** identifies the storage features and on-disk storage layout.
  This build creates storage layout 27 by default and accepts exactly layouts 27 and 28.
  Layout 28 is test-selected only. Both layouts use a three-level free-space map. To use a database or backup
  with storage layout 25 or 26, export the database with the older YouTrackDB version.
  Import that export with the new YouTrackDB version. Direct open and restore are not supported.
- The **creation completion evidence** states that creation of the backed-up database finished.

Both values are admission conditions. Every selected unit must carry the supported database
format and accepted creation completion evidence. A restore refuses a different database format,
even when the chain content would otherwise fit this release.

The header evidence does not replace the final restore checks. After replay, the restore checks
that the restored database finished its creation. The restore writes all restored data to disk
before the database becomes available.

## Choose the restore page size

The process uses 4-kilobyte (KB) pages by default and fixes the size at startup.
All units in a restore chain must match the process page size.

- **Recorded size:** Versions 7 and 8 record the page size in each unit. Use that size.
  For an 8 KB chain, set `-Dyoutrackdb.storage.diskCache.pageSize=8` on the Java command
  line and restart before restoring.
- **Independently confirmed size:** Versions 3 through 6 do not record a size.
  Admission assumes 8 KB for these units. Set 8 KB only if independent evidence, such as
  the source configuration, confirms that the backup used 8 KB. If the backup used another
  size, keep the chain intact. Restore a copy with a compatible earlier YouTrackDB release
  at the original size. Then [export and import](operator-migration-procedure.md#convert-to-a-different-page-size).
- **Unknown size:** Stop. The assumed 8 KB is not proof. With the wrong size, a backup can
  pass admission and fail during replay. Failed replay leaves the target in the interrupted
  restore state.

A page-size refusal creates no fresh restore target and does not change database contents.
On restart of an interrupted restore, checking the target can create an empty lock file
before the refusal.

## Backup version and layout compatibility

Restore and incremental backup accept these combinations of storage layout and backup format version:

| Storage layout | Accepted backup format versions | Version used for new backups |
| --- | --- | --- |
| 27 | 3 through 7 | 7 |
| 28 | 8 | 8 |

All units in a chain must use the same storage layout. To extend a chain, its layout
must match the layout of the open database. A layout 27 chain can contain
units in different supported backup format versions. Extension does not rewrite existing
units. Keep a copy of the layout 27 chain before extending it if you need to use a build
that cannot read version 7.

This build cannot restore or extend a layout 28 chain that contains a version 7 unit.
A build without version 8 support cannot read a version 8 unit.

Versions 1 and 2 lack the database format and creation completion evidence. This build
reports an error for an unknown backup format version or an unsupported combination of
version and layout. It keeps every source unit in place, even if a unit has a failed
content hash check:

- A restore of that chain fails.
- An incremental backup refuses to extend that chain.
- A restart of an interrupted restore from that chain fails.

Keep any refused layout 28 chain that contains a version 7 unit. Restore a copy with a
build that supports the pair, such as the build that wrote it.

If the source database is available to the current build, take a new full backup to
start a compatible chain. Create it in a new, empty directory. Use
`YTDBGraphTraversalSource.fullBackup(Path)` or the `ytdbFullBackup` service. Keep the old
directory unchanged until the new chain is complete.

A full backup replaces every unit for its database in the target directory, including
units with an unknown format version. The new, empty directory protects the old chain from
that overwrite behavior. A build older than format version 3 can remove a newest unit
that it cannot validate. This includes versions 3 through 8. Do not extend a
newer chain with such a build. Use a new, empty directory.

## Unreadable backup output needs an operator decision

A failed backup call does not prove that its output is absent or unusable for restore.
A final flush, force, or close failure can leave a complete unit.
The writer keeps that output. It does not rewrite its tail or automatically delete it.
Tracker completion stays unchanged when output publication fails.
Normal chain admission checks decide whether a later extension can use it.
A later extension can admit a unit whose backup call failed.
That admission does not prove its durability.
Retrying does not automatically force the old unit.

A crash during a backup write can leave output without a readable header. An incremental
extension cannot classify that output. It preserves the file and refuses to extend the chain.

Inspect the file before changing it. After confirming that it is interrupted output, move it
outside the backup directory or remove it. Then call `YTDBGraphTraversalSource.backup(Path)` or
the `ytdbIncrementalBackup` service again.

You can instead create a full backup in a new, empty directory. This option leaves the existing
chain unchanged.

The chain head is the newest admitted unit. An incremental backup can remove a unit above
the head only if it recognizes the unit as incomplete output. The full content hash check
must also fail. Recognition requires an accepted version and layout combination.
If no unit is admitted, the backup can remove recognized incomplete output before it
writes a new full unit. Removal starts only after inspection of all units succeeds.

A failed metadata checksum alone never allows removal. An incremental extension never
removes an unclassifiable file. It leaves unclassifiable output from a process or host crash
for the operator.

A full backup replaces `.ibu` files with this database's UUID prefix in its target directory.
It replaces these files even when their headers are unreadable.

## Tracker completion warnings

A backup can succeed with a warning when tracker completion cannot be saved.
The tracker keeps history unavailable for trusted use until it can prove that history is safe.
A later backup reads all pages. A failed attempt to invalidate tracker history never permits
removal of WAL files.

## Restore admission runs before every target change

A restore performs its checks in this order:

1. It checks the database name, target directory, target existence, reserved prefixes, and
   expected database identifier. These checks do not read the backup source or change a file.
2. It copies each selected unit to a temporary file during admission. Each unit must have
   a matching full content hash, a supported version and layout combination, and a
   compatible page size. Versions 4 through 8 also require a matching metadata checksum.
   When admission refuses a unit, restore stops without inspecting later units.
3. It creates the target, replays only the temporary copies, performs final checks, and makes
   the database available.

A fresh restore refuses a database name that already exists. YouTrackDB does not support an
in-place restore. Use a new name, or explicitly drop an unwanted target before a fresh restore.

An unsupported chain therefore leaves no fresh restore target. Source changes after preparation
do not affect the prepared copies or replay.

Preparation does not hold a snapshot lock on the source directory. A concurrent backup can
rotate or remove a unit that preparation already listed. The restore then fails before changing
the target. Retry the restore after that backup finishes.

A concurrent unfinished unit can also fail selection or validation. Retry the restore after the
backup finishes or after resolving the unfinished file.

## File lengths in version 8

A **file entry** is the part of a backup unit for one database page file.
Each version 8 file entry stores the file's **logical length** in bytes after the file
identifier and before the page records. The logical length includes allocated pages
that the database has not yet written to disk. The writer uses this length to limit
which pages it copies. Version 7 file entries do not store a length.

During replay of a version 8 unit, restore checks each stored file length. The length
in bytes must be a nonnegative multiple of the page size.

Restore checks each page index before writing the page. The page index starts at zero.
It must be less than the stored length divided by the page size. It must also be at
most 2,147,483,647.

After restore writes the page records for a version 8 file entry, it removes all pages
at or beyond the stored length. Restore never extends a file to the stored length.
A file can be shorter than its stored length.
A stored length of zero is valid. Restore keeps that file with no pages before WAL replay.

Restore removes the pages before it replays the same unit's WAL. The unit's length check
does not remove pages that its WAL adds. A later unit applies its own stored length.

An invalid length, an invalid page index, or a failure to remove pages stops restore.
The cause of the restore error names the backup unit and the file.

## Restarting an interrupted restore

An interrupted restore leaves a target in the restore-in-progress state. That target accepts no
session. Two actions resolve such a target:

- Drop the target and restore again.
- Call `YouTrackDB.restartInterruptedRestore(...)` for that target through an embedded connection.

A restart deletes the interrupted target and restores the named backup into the same name. It
validates the complete chain before deletion. It also repeats target eligibility immediately
before deletion. A restart therefore refuses a healthy database without deleting it.

## Temporary disk space and cleanup

A restore needs temporary space for the complete selected chain. An interrupted-restore restart
needs that space beside the interrupted target because preparation happens before deletion.

The temporary files use the host temporary directory. Insufficient temporary space fails the
restore and leaves the target unchanged.

YouTrackDB attempts cleanup when each restore request ends. A preparation-phase failure uses
suppressing cleanup. A cleanup failure is attached to that preparation failure as a suppressed
failure.

After preparation returns, ordinary cleanup applies to target refusal, replay failure, and
successful activation. A cleanup failure only logs a warning that names the temporary path. It
never changes the restore result. The operator must remove that directory manually.

A process or host crash can also leave a temporary directory. YouTrackDB performs no automatic
reclamation of that directory. The operator must remove it manually.
