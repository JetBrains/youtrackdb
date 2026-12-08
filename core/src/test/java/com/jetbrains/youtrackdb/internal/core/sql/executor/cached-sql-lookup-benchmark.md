# Cached SQL lookup benchmark

The Java Microbenchmark Harness (JMH) measures average time per operation in nanoseconds.
One operation calls plain SQL with a prepared map of named parameters.
It drains the result into the JMH blackhole and closes the result set.
The operation does not include creation of the map or opening a database session.

## Cells and modes

| Cell | SQL | Expected first step |
| --- | --- | --- |
| `FOUND` | `SELECT FROM LookupPoint WHERE k = :k LIMIT 1` | Read `LookupPoint_k` |
| `MISSING` | `SELECT FROM LookupPoint WHERE k = :k LIMIT 1` | Read `LookupPoint_k` |
| `SCAN` | `SELECT FROM LookupScan WHERE k = :k LIMIT 1` | Scan the class |
| `RANGE` | `SELECT FROM LookupPoint WHERE k >= :lo AND k < :hi LIMIT 1` | Read `LookupPoint_k` |
| `COMPOSITE` | `SELECT FROM LookupPair WHERE a = :a AND b = :b LIMIT 1` | Read `LookupPair_ab` |
| `EXTRA` | `SELECT FROM LookupPoint WHERE k = :k AND marker = :m LIMIT 1` | Read `LookupPoint_k` |

Each fork rotates over four prepared inputs. The point and pair classes each contain 1,024 rows.
A missing key lies between stored keys. The scan class has four rows and no index.
Each range selects one stored key. The composite equality binds both index properties.

`MEMORY` is the primary mode. It holds one read-only transaction open on memory storage.
`DISK` holds one read-only transaction open on disk storage after warming each input.
`FRESH_TX` uses memory storage and times a new read-only transaction for each lookup.
It includes transaction start and rollback on the same open session.

Setup disables the transaction result cache before opening the session.
It checks the opened storage kind and requires a non-null string binding for each point lookup.
It warms the plan and data by running the measured operation on each input.
After each operation, setup checks that the original read-only transaction remains open in
`MEMORY` and `DISK` and that no transaction remains open in `FRESH_TX`.
Setup then checks each input for one plan cache hit and no transaction result cache.
It checks the first plan step and verifies the name, uniqueness and ordered properties of each
selected index.

Each query must return one row with the expected key, except `MISSING`, which must return none.
With the expected route set to `CANDIDATE`, found and missing must use `SharedLookupPlan`.
All other cases must use `SelectExecutionPlan`.
A check failure stops the run before measurement.

## Run one revision

Use the launcher to run one combination. Running the class directly with no JMH parameters
would run all 36 combinations.
The launcher needs Bash 4.4 or newer, `python3`, and `java` from JDK 21 or newer on `PATH`.
Run from the root of the revision that supplies the classes.
Set `launcher` to the absolute path of `run-cached-sql-lookup-benchmark.sh`.

Replace the example `scratch` path with an absolute path to a private folder.
For `DISK`, use a local disk filesystem, not a memory-backed filesystem.
Set `TMPDIR` and `JAVA_TOOL_OPTIONS` so both Java processes use a private temporary directory.
Run serially because launcher processes that use the same temporary directory share the JMH lock.

```bash
scratch=/absolute/path/to/private/folder
export TMPDIR="$scratch/tmp"
mkdir -p "$TMPDIR" "$scratch/results"
export JAVA_TOOL_OPTIONS="-Djava.io.tmpdir=$TMPDIR"
./mvnw -pl core -am package dependency:build-classpath -DskipTests \
  -Dmdep.includeScope=test -Dmdep.outputFile=target/cached-sql-lookup.classpath
export BENCH_CLASSPATH="core/target/test-classes:core/target/classes:$(<core/target/cached-sql-lookup.classpath)"
bash "$launcher" FOUND MEMORY BASE "$scratch/results/base.json" \
  -wi 8 -w 2s -i 8 -r 2s -prof gc
```

Use `CANDIDATE` instead of `BASE` for the revision with shared lookups.
The launcher takes `CELL MODE ROUTE OUTPUT.json` followed by JMH settings.
It accepts `-wi`, `-w`, `-i`, `-r`, `-prof`, `-v`, `-to` and `-jvmArgsAppend`.
With no `BENCH_CLASSPATH`, it resolves test dependencies and prepends reactor outputs.

The launcher uses the core virtual machine access flags. The default heap is 4 GiB and the default disk
cache is 128 MiB. You can override them with `-jvmArgsAppend`.
Use the same settings for both revisions.

Use a distinct result path for each run and accept its JSON only after exit status 0.
A successful run overwrites its result file. A setup failure exits with status 1 and leaves
a new file empty or an existing file unchanged. Invalid launcher arguments exit with status 2.

Set the processor affinity outside the script if needed. The fork inherits it.
A short smoke run checks validity only. Do not compare its scores.

## Compare revisions

Use separate clean clones. Build the same benchmark source in every clone. Check its hash.
Copy only the Java source into the base clone. Run the same launcher from each clone root.
Check that each class path uses only the matching revision for reactor code.

Use a quiet host. Pin the Java version and virtual machine options.
Do not use a coverage agent. Use the same profiler and processor affinity on both sides.

Keep all JSON and logs. Do not drop slow forks.
Before pairing results, verify the requested cell, mode and route in the JSON parameters.
Use `primaryMetric.score` in `ns/op` for each ratio.

Run two separate clean builds of base revision `b4da7e8c61d5cb7f590fecd43ffab141330ef29e` first.
For each primary cell, run 12 adjacent pairs with one fork per build in each pair.
Balance the order so that each build runs first in six pairs.
Compute the ratio of the second build label over the first build label, regardless of run order.

Report the median and the range from the third to tenth of the 12 sorted ratios for each cell.
Require each such range to lie inside `(1/1.03, 1.03)` to resolve three percent.
If it does not, report the result as not conclusive and let the user decide.

Repeat with the candidate and the base. Divide candidate by base in every pair.
The limit is 0.85 for each of found and missing and 1.03 for each control.

A cell meets its limit if the whole range is at or below it.
A range entirely above the limit fails. A range across the limit is not conclusive.
All six primary cells must meet their limits for the comparison to pass.

For warm disk and fresh transactions, report found and missing without a threshold.
