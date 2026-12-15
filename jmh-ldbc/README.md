# YouTrackDB LDBC JMH Benchmarks

JMH microbenchmarks for YouTrackDB based on the [LDBC Social Network Benchmark (SNB)](https://ldbcouncil.org/benchmarks/snb/) Interactive workload. Each benchmark method executes a single LDBC read query using YouTrackDB's SQL engine (MATCH queries).

## Queries

The benchmark covers 20 read-only queries from the LDBC SNB Interactive v1 specification:

| Query | Description |
|-------|-------------|
| IS1 | Person profile lookup |
| IS2 | Recent messages of a person |
| IS3 | Friends of a person |
| IS4 | Content of a message |
| IS5 | Creator of a message |
| IS6 | Forum of a message |
| IS7 | Replies to a message |
| IC1 | Transitive friends with a certain first name (3-hop KNOWS) |
| IC2 | Recent messages by friends |
| IC3 | Friends/FoF who posted in two given countries |
| IC4 | New topics — tags on friends' posts in a time window |
| IC5 | New groups — forums joined by friends/FoF after a date |
| IC6 | Tag co-occurrence on friends' posts |
| IC7 | Recent likers of a person's messages |
| IC8 | Recent replies to a person's messages |
| IC9 | Recent messages by friends and friends-of-friends |
| IC10 | Friend recommendation based on common interests |
| IC11 | Job referral — friends/FoF working in a country |
| IC12 | Expert search — friends' comments on posts in a tag class hierarchy |
| IC13 | Shortest path between two persons |

## Benchmark Classes

Benchmarks are split into 6 tiers based on SF 1 throughput characteristics. With [curated parameters](#parameter-curation) eliminating parameter-dependent variance, shorter measurement iterations are sufficient. The tier split is tuned so that all 40 benchmarks (20 queries × 2 suites) achieve score-error < 7% on CCX33:

| Tier | Base Class | Queries | Forks | Warmup | Measurement | ST ops/s |
|------|-----------|---------|-------|--------|-------------|----------|
| IS-ultra-fast | `LdbcISUltraFastBenchmarkBase` | IS1, IS3-IS6, IC13 | 5 | 1×5s | 3×10s | >2,700 |
| IS-noisy | `LdbcISBenchmarkBase` | IS2, IS7, IC8 | 10 | 3×5s | 3×10s | 400-2,700 |
| IC | `LdbcICBenchmarkBase` | IC2, IC7, IC11 | 3 | 1×10s | 5×20s | 17-215 |
| IC-slow | `LdbcICSlowBenchmarkBase` | IC1, IC4, IC6, IC9, IC12 | 3 | 1×30s | 5×30s | 1-21 |
| IC-ultra-slow | `LdbcICUltraSlowBenchmarkBase` | IC3, IC5, IC10 | 5 | 1×60s | 3×120s | <0.2 |

Each tier has single-threaded and multi-threaded concrete classes:

- **`LdbcSingleThreadISUltraFastBenchmark`** / **`LdbcMultiThreadISUltraFastBenchmark`** — IS-ultra-fast tier
- **`LdbcSingleThreadISBenchmark`** / **`LdbcMultiThreadISBenchmark`** — IS-noisy tier
- **`LdbcSingleThreadICBenchmark`** / **`LdbcMultiThreadICBenchmark`** — IC tier
- **`LdbcSingleThreadICSlowBenchmark`** / **`LdbcMultiThreadICSlowBenchmark`** — IC-slow tier
- **`LdbcSingleThreadICUltraSlowBenchmark`** / **`LdbcMultiThreadICUltraSlowBenchmark`** — IC-ultra-slow tier

Multi-threaded classes use `@Threads(Threads.MAX)` (one thread per available processor).

## Persistent-start Gremlin workloads

The `gremlin_rid*` methods start from a stored record identifier (RID).
Each method rotates Person starts in a fixed order.
Some methods use `g.V(rid)`.
Others use `g.V().hasId(rid)`.
Unit tests check both spellings against native Gremlin.

The five methods measure one-hop link walks:
- `gremlin_ridCount` counts Person neighbors reached through KNOWS.
- `gremlin_ridValues` reads their firstName values.
- `gremlin_ridOrder` returns them in id order without a row limit.
- `gremlin_ridFirstNameCount` counts those with a selected firstName.
- `gremlin_ridWorkFromCount` counts employers reached through WORK_AT for a selected workFrom year.

Count and order use `g.V(rid)`.
Values, first-name count and employment count use `g.V().hasId(rid)`.

A translation entry stores a reusable plan template.
Its cache key identifies the traversal structure and the runtime types of its values.
A runtime RID plan reads the current RID from a parameter instead of storing a fixed RID.
Template reuse means that calls with different RIDs use the same plan object.
Each method reuses one entry as starts and values of the same type rotate.

Only `gremlin_rid*` methods prepare RID feeds.
A feed is the sequence of inputs used by a method.
Setup checks native results, runtime RID plans and template reuse.
It also checks the traversals selected by the benchmark methods.
Result checks preserve duplicate rows and the full sequence for ordered results.
Setup rejects feeds without distinct starts or distinct filter values.
The first-name feed requires a selective name that occurs at most ten times in the data.
Setup uses curated starts first.
It adds candidates ranked by outgoing KNOWS edge count, with id as the tie-breaker.

An arm is one value of the `translatorEnabled` parameter.
The `translatorEnabled=false` arm runs native Gremlin without translation.
The `true` arm runs the translator.

New methods have no base score in the comparison job.
A row marked new is not a speedup over the base revision.
The two arms compare cached translation with native execution at the head revision.
They do not compare cached and uncached translation.
The job report is informational.
It does not replace the required user decisions before merge.

WORK_AT has low outgoing degree in the inspected data.
Setup checks the loaded data rather than assuming fixed population counts.
Dispatch `LDBC JMH Benchmark Compare` from `develop`.
Set `queries=gremlin` and `gremlin_arms=both`.
Enter the pull request number of the change under test.

## Execution Time

Fork count and iteration length vary by tier to achieve stable results within a reasonable time budget. Parameter curation significantly reduces total runtime compared to the random-sampling approach.

| Suite | Benchmarks | Approx. Time per mode (SF 1) |
|-------|-----------|------------------------------|
| IS-ultra-fast (ST or MT) | 6 | ~18 min |
| IS-noisy (ST or MT) | 3 | ~23 min |
| IC (ST or MT) | 3 | ~16 min |
| IC-slow (ST or MT) | 5 | ~33 min |
| IC-ultra-slow (ST or MT) | 3 | ~54 min |
| **All suites (ST + MT)** | 40 | **~7-8 hours** |
| First run from CSV (includes DB init + factor tables) | — | adds ~25 min (SF 1) |

## Pull request and commit comparison workflow

A pull request head is its captured commit.
A SHA is a full 40-character commit identifier.
A Gremlin arm is one setting of the translator-enabled benchmark parameter.
The enabled arm permits MATCH translation but does not force it. A supported traversal runs
natively when its complete physical plan and boundary pass the plain-plan rule.
Cache-eligible equality index starts can pass with a native-equivalent source proof.
Each cold call proves access with its values and stores only the immutable routing decision
in the translation entry. A later write in the same generation replaces the resident decision.
Publication returns the resident decision after the write. Warm calls reuse that decision
until another publication or metadata invalidation.
Uncached index starts keep MATCH. Exact per-value reverses around at most one fold are neutral.
Ordered pages remain a MATCH witness. Translator-enabled does not force plain shapes into MATCH.
A filtered streaming scan or hop followed by a root slice keeps MATCH. The rule also keeps
single-hop RID-start plans in MATCH. Translation telemetry separates rule-native choices
from successful translations, capability declines, and errors. All four ratio metrics use
the same attempts denominator.
An attestation is a signed statement that identifies the trusted validator workflow.

Dispatch `LDBC JMH Benchmark Compare` from `develop`.
Provide exactly one pull request number or one same-repository commit SHA.
Choose 8 or 32 dedicated vCPUs for manual runs. Omitted reusable-call input defaults to 8.
The fixed profiles are CCX33 with 32 GB memory and CCX53 with 128 GB memory.
A dedicated vCPU is a reserved processor thread, not proof of a separate physical CPU core.

Pull requests use their merge-base as the baseline.
Commit comparisons use the first parent and reject root or foreign commits.
Commit comparisons never publish pull request completion or comments.

Fork pull requests require a maintainer approval for the exact captured head.
A later push does not cancel that running comparison.
Different pull request and SHA targets use separate non-cancelling concurrency groups.

Filters accept case-insensitive comma-separated `IS1`-`IS7`, `IC1`-`IC13`, and `gremlin`.
Whitespace around commas is ignored.
Empty tokens, unknown identifiers, internal whitespace, and metacharacters are rejected.

Each query identifier selects its SQL methods and linked Gremlin methods.
The `gremlin` token also selects translator-only methods.
An empty filter runs the LDBC suite with the fixed exclusions.
Both `on` and `both` Gremlin arm values remain available.

A trusted job retrieves canonical data without running target code.
The selected benchmark server receives data without dataset or signing credentials.
It runs baseline and target revisions sequentially with the same 4 GB Java heap.
Run summaries and comparison reports disclose the requested size and resolved fixed label.
That disclosure records requested configuration. It does not attest physical hardware placement.

A fresh trusted validator checks complete per-commit inventories and result parameters.
Only a full production-arm pull request run creates signed completion.
The exact completion JSON and portable Sigstore bundle are stored in one bounded comment.
That record remains verifiable after result artifacts or hosted attestations expire.
Performance regressions remain informational.

Both runner profiles qualify for full pull request completion under the same rules.
The runner choice does not alter the signed completion v3 schema.
Reusable callers may pass `runner_cores` as `8` or `32`. Omission selects `8`.
Future reusable callers must grant `contents: read`, `actions: read`, `id-token: write`,
`attestations: write`, `artifact-metadata: write`, and `pull-requests: write` to the called
workflow.
Automatic core Java enforcement and `[no-benchmarks]` support require a later change.

## Focused index operations

Use the [two-step JMH launcher](#two-steps-package--dskiptests-then-java--jar) to build the jar
and set `LDBC_JAVA_OPTS` and `LDBC_JAR`. Then select only the focused index cases:

```bash
mkdir -p "$PWD/jmh-ldbc/target/index-tmp"
java "${LDBC_JAVA_OPTS[@]}" "-Djava.io.tmpdir=$PWD/jmh-ldbc/target/index-tmp" \
    -jar "$LDBC_JAR" '.*\.index\.IndexOperationsBenchmark\..*'
```

These cases need no LDBC data. Put the temporary directory on the disk you want to measure.
Each database contains an 8,192-entry multi-value index.
The null-key lookup searches the empty second tree.
The range visits 128 entries across several cursor fetches.
The populated point lookup rotates through the seeded keys.
The no-index case times an entire empty atomic operation.
Each write iteration rebuilds the 8,192-row fixture before timing starts.
One shot rewrites keys 0 through 1,023 in 32 commits of 32 rewrites each.
The score reports time per shot, not per commit.
Use single-shot mode and a batch size of one to reset the fixture between shots.

## Manual page-lock runs

Page-lock benchmarks measure storage locking in `com.jetbrains.youtrackdb.benchmarks.pagelock` and its subpackages.
Run them only by hand. The nightly and pull request comparison workflows exclude this package.
The project measures these benchmarks by hand in a forked Java virtual machine (JVM), a separate process.
The nightly cache-warming step uses no forked JVM, which these benchmarks reject.

These are controlled throughput comparisons, not proof for production workloads.
See the [protocol reference](../docs-internal/storage/page-set-lock.md) for locking and counter meanings.
Use one fixed Java Development Kit (JDK) version and the same machine for both sides of each pair.
Run one benchmark process at a time. Build the two sides one after the other.

### Prepare two builds

Use separate working copies for the branch and a chosen develop commit.
The develop copy must receive the branch benchmark sources and benchmark module `pom.xml`.
Do not copy branch core sources. Record the core commit before copying benchmark files.
Set these absolute paths to your working copies and an output directory outside both copies:

```bash
BRANCH=/path/to/branch
DEVELOP=/path/to/develop
OUT=/path/to/page-lock-results
mkdir -p "$OUT"
git -C "$BRANCH" rev-parse HEAD > "$OUT/branch-core.txt"
git -C "$DEVELOP" rev-parse HEAD > "$OUT/develop-core.txt"
cp -R "$BRANCH/jmh-ldbc/src/." "$DEVELOP/jmh-ldbc/src/"
cp "$BRANCH/jmh-ldbc/pom.xml" "$DEVELOP/jmh-ldbc/pom.xml"
(cd "$BRANCH" && ./mvnw -pl jmh-ldbc -am package -DskipTests)
(cd "$DEVELOP" && ./mvnw -pl jmh-ldbc -am package -DskipTests)
sha256sum "$BRANCH/jmh-ldbc/target/youtrackdb-jmh-ldbc-0.5.0-SNAPSHOT.jar" \
  > "$OUT/branch-jar.sha256"
sha256sum "$DEVELOP/jmh-ldbc/target/youtrackdb-jmh-ldbc-0.5.0-SNAPSHOT.jar" \
  > "$OUT/develop-jar.sha256"
```

Set the Bash array `LDBC_JAVA_OPTS` as shown under
[Two steps](#two-steps-package--dskiptests-then-java--jar).
Use that array for seed preparation and every run.
No LDBC dataset is needed for these page-lock cases.

The develop seed commands require `-Dpagelock.expectUnavailable=true` in `SEED_ARGS`.
The develop measurement commands require `-jvmArgsAppend -Dpagelock.expectUnavailable=true` in `SIDE_ARGS`.
Seed commands run Java directly.
Measurement commands use Java Microbenchmark Harness (JMH) to start forked JVMs.

Absent develop counters must show `not available`, never zero.
A partial or unexpected counter interface fails setup.

### Prepare seeds for each side

Select one side at a time. Keep its data outside both working copies:

```bash
SIDE=branch                         # Change to develop for the other side.
BUILD="$BRANCH"                     # Use "$DEVELOP" for develop.
JAR="$BUILD/jmh-ldbc/target/youtrackdb-jmh-ldbc-0.5.0-SNAPSHOT.jar"
DATA="$OUT/data-$SIDE"
mkdir -p "$DATA"
SEED_ARGS=()
SIDE_ARGS=()
# For develop only, set both arrays:
# SEED_ARGS=(-Dpagelock.expectUnavailable=true)
# SIDE_ARGS=(-jvmArgsAppend -Dpagelock.expectUnavailable=true)
PKG=com.jetbrains.youtrackdb.benchmarks.pagelock
java "${LDBC_JAVA_OPTS[@]}" "${SEED_ARGS[@]}" -cp "$JAR" "$PKG.RecordWorkload" "$DATA/seeds" 1 1024
java "${LDBC_JAVA_OPTS[@]}" "${SEED_ARGS[@]}" -cp "$JAR" "$PKG.RecordWorkload" "$DATA/seeds" 4 1024
java "${LDBC_JAVA_OPTS[@]}" "${SEED_ARGS[@]}" -cp "$JAR" "$PKG.NearLimitWorkload" \
  "$DATA/seeds" 4 4096 20 8 1024 1.0
```

`RecordWorkload` takes `seed-root writers commit-limit`.
It prepares the full record dataset used by both normal and small-cache cases.
`NearLimitWorkload` takes `seed-root writers buffer-MiB write-percent page-KiB commit-limit pin-percent`.
Run these entry points before measurement, separately for each side's jar.

Reader seeds are created by `PageLockBenchmarkState` during trial setup, outside measured time.
Each reader trial uses a disposable copy. The first sanity run can prepare its seed.

### Writer cases

Choose `METHOD` and `BUFFER` from this table. The method selects the writer thread count.

| Case | METHOD | BUFFER (MiB) | Writers |
|---|---|---|---|
| W3 | `singleRecords1` | 1024 | 1 |
| W4 | `singleRecords4` | 1024 | 4 |
| W2 | `nearLimit4` | 4096 | 4 |
| S1 | `smallCache1` | 80 | 1 |
| S4 | `smallCache4` | 80 | 4 |

The writer benchmark default of `pinPercent` is 4.
These commands explicitly use 1.0, the engine default.
The small-cache methods enforce an 80 MiB total cache with a 64 MiB read cache.
Do not override `recordCount` for a comparison.

```bash
METHOD=singleRecords1
BUFFER=1024
FLAGS=(-f 1 -foe true -wi 3 -w 5s -i 5 -r 10s)
# For a short sanity run instead:
# FLAGS=(-f 1 -foe true -wi 1 -w 2s -i 1 -r 3s)
STEM="$OUT/pair-0-$SIDE-$METHOD"
CMD=(java "${LDBC_JAVA_OPTS[@]}" -jar "$JAR" "WriterBenchmark[.]$METHOD$"
  -p seedRoot="$DATA/seeds" -p runRoot="$DATA/runs"
  -p bufferMiB="$BUFFER" -p writeCachePercent=20 -p pageKiB=8
  -p commitLimit=1024 -p pinPercent=1.0 -p recordCount=262144
  "${FLAGS[@]}" -rf json -rff "$STEM.json" "${SIDE_ARGS[@]}")
```

### Reader cases

Use `ReaderWriterBenchmark.pages` with one writer and three readers (`-tg 1,3`).
Run each pattern with both `PAGES=1` and `PAGES=32`.

`DISJOINT` reads different pages of the writer component.
`SHARED` reads pages that the writer changes in that component.
`DIFFERENT` reads a separate component.
`sharedPages=-1` means all reader pages overlap for `SHARED`, not a negative overlap count.
The other patterns have no overlap.

Match the process page size to the recorded size of a prebuilt database or backup.
The default is 4-kilobyte (KB) pages. A comparison against a run that uses 8 KB pages
measures different storage page sizes unless you pin the same size for both runs.

```bash
PATTERN=DISJOINT                    # Also SHARED and DIFFERENT.
PAGES=1                            # Also 32.
STEM="$OUT/pair-0-$SIDE-$PATTERN-$PAGES"
CMD=(java "${LDBC_JAVA_OPTS[@]}"
  -Dpagelock.data="$DATA/reader"
  -Dyoutrackdb.storage.diskCache.bufferSize=1024
  -Dyoutrackdb.storage.diskCache.writeCachePart=20
  -Dyoutrackdb.storage.diskCache.pageSize=8
  -Dyoutrackdb.storage.diskCache.commitPageLimit=1024
  -Dyoutrackdb.storage.diskCache.commitPinBudgetPercent=1.0
  -jar "$JAR" 'ReaderWriterBenchmark[.]pages$' -tg 1,3
  -p pattern="$PATTERN" -p pagesPerRead="$PAGES" -p pagesPerCommit=64 -p sharedPages=-1
  "${FLAGS[@]}" -rf json -rff "$STEM.json" "${SIDE_ARGS[@]}")
```

### Execute and validate a pair

Execute the selected `CMD` after each template. Save the exact command and exit status:

```bash
printf '%q ' "${CMD[@]}" > "$STEM.command"
printf '\n' >> "$STEM.command"
sha256sum "$JAR" > "$STEM.sha256"
grep -m1 'model name' /proc/cpuinfo > "$STEM.processor"
"${CMD[@]}" > "$STEM.output" 2>&1
RC=$?
printf '%s\n' "$RC" > "$STEM.exit-status"
```

Keep the JSON result file, complete output, exact command, jar checksum, processor model, and exit status.
Use a new `STEM` for every run. Do not overwrite an invalid run.

First run short sanity checks on both sides. Then use the full flags for comparisons.
For zero-based even pairs, run branch then develop. For odd pairs, run develop then branch.
Change `SIDE`, `BUILD`, `JAR`, `DATA`, `SEED_ARGS`, and `SIDE_ARGS` together before building the other side's command.

Both runs of a pair must use the same case and machine.

A branch run is valid only when at least 99 percent of its measured mutating commits use `PAGE_SET`.
Exclude `ZERO_CHANGE` from the denominator.
`IterationCounters` sums measured commit deltas, not warmup deltas.
Writer trial teardown calls `WriterRunValidity.finish()` and rejects a lower aggregate share or no mutating commits.
The writer failure record also retains unexpected errors from warmup, operations, setup, and cleanup.

Reader trials print shares but do not enforce the aggregate threshold at teardown.
For readers, sum the `commit.PAGE_SET` values in `PAGELOCK` lines whose `phase` is `MEASUREMENT`.
Divide by the sum of all `commit.*` values except `commit.ZERO_CHANGE` in those same lines.
Reject a zero denominator or a share below the threshold.
`PAGELOCK` lines in the saved output include each iteration's `pageSetShare` and counter values.

The develop side reports unavailable shares and does not apply the branch share check.

Any unexpected error makes a run invalid. `-foe true` makes JMH fail on benchmark errors.
Require exit status 0 and a result file, then check output and the branch share.
Report invalid runs with their records. Never replace one silently.

## Prerequisites

- **JDK 21+**
- **LDBC dataset** in CsvCompositeMergeForeign format — see [Dataset](#dataset) section for how to obtain it.

## Quick Start (Maven)

Build everything from source, then launch JMH. Choose the single-command Maven profile or
build the uber-jar and launch Java separately. Run the commands below from the repository root.

### Single command (recommended): `verify -P bench`

The `bench` Maven profile binds `exec:exec` to the `verify` phase in `jmh-ldbc`, so
packaging and launch happen automatically.
The Maven launcher excludes the seven `gremlin_bulking` benchmarks by default.
This exclusion also applies to benchmark lists and LDBC JMH compare runs.
Clear it with `-Djmh.defaultExcludes=` to include these benchmarks.
Direct `java -jar` runs do not use this Maven default.
The comparison workflow excludes `LdbcSingleThreadBothEBenchmark`.
The nightly workflow excludes that class and the whole `LdbcGremlinTranslatorBenchmark`
class. Both workflows also exclude the `com.jetbrains.youtrackdb.benchmarks.pagelock`
package when it is present. These exclusions apply to each workflow's warmup, inventory
listing when used, and measured run.

```bash
# Run the default benchmarks (compiles core + jmh-ldbc, then launches JMH)
./mvnw -pl jmh-ldbc -am verify -P bench -DskipTests

# Run only single-threaded benchmarks (~22 min)
./mvnw -pl jmh-ldbc -am verify -P bench -DskipTests -Djmh.args="LdbcSingleThread.*"

# Run a specific query (~1 min)
./mvnw -pl jmh-ldbc -am verify -P bench -DskipTests -Djmh.args=".*ic1_transitiveFriends"

# Quick smoke test: 1 warmup, 1 measurement, 1s each
./mvnw -pl jmh-ldbc -am verify -P bench -DskipTests \
    -Djmh.args=".*is1_personProfile -f 1 -wi 1 -i 1 -r 1s"

# List the default benchmarks without running them
./mvnw -pl jmh-ldbc -am verify -P bench -DskipTests -Djmh.args="-l"

# Run the bulking benchmarks
./mvnw -pl jmh-ldbc -am verify -P bench -DskipTests \
    -Djmh.args="gremlin_bulking" -Djmh.defaultExcludes=
```

### Two steps: `package -DskipTests`, then `java -jar`

The `package` phase builds the relocated dependency classes and the benchmark uber-jar.
Build without tests, then launch JMH separately:

```bash
# Build the benchmark jar and its dependencies
./mvnw -pl jmh-ldbc -am package -DskipTests

# Match the Maven launcher: 4 GB heap and all required module access flags.
# Explicit paths keep the same module-local data directories when Java runs from the repo root.
LDBC_JAVA_OPTS=(
    -Xms4g -Xmx4g
    --add-opens=java.base/java.lang=ALL-UNNAMED
    --add-opens=java.base/java.lang.reflect=ALL-UNNAMED
    --add-opens=java.base/java.lang.invoke=ALL-UNNAMED
    --add-opens=java.base/java.io=ALL-UNNAMED
    --add-opens=java.base/java.nio=ALL-UNNAMED
    --add-opens=java.base/java.util=ALL-UNNAMED
    --add-opens=java.base/java.util.concurrent=ALL-UNNAMED
    --add-opens=java.base/java.util.concurrent.atomic=ALL-UNNAMED
    --add-opens=java.base/java.net=ALL-UNNAMED
    --add-opens=java.base/sun.nio.cs=ALL-UNNAMED
    --add-opens=java.base/sun.security.x509=ALL-UNNAMED
    --add-opens=jdk.unsupported/sun.misc=ALL-UNNAMED
    -Dldbc.dataset.path=jmh-ldbc/target/ldbc-dataset/sf1
    -Dldbc.db.path=jmh-ldbc/target/ldbc-bench-db
)

# Select the main jar without release source or Javadoc classifiers.
LDBC_JAR=$(find jmh-ldbc/target -maxdepth 1 -type f \
    -name 'youtrackdb-jmh-ldbc-*.jar' ! -name '*-sources.jar' ! -name '*-javadoc.jar')

# Run all benchmarks
java "${LDBC_JAVA_OPTS[@]}" -jar "$LDBC_JAR"

# Pass JMH options as separate arguments after the jar path
java "${LDBC_JAVA_OPTS[@]}" -jar "$LDBC_JAR" "LdbcSingleThread.*" -f 1 -wi 2 -i 3

# List benchmarks without running them or loading a dataset
java "${LDBC_JAVA_OPTS[@]}" -jar "$LDBC_JAR" -l
```

The array syntax requires Bash. Keep both variable definitions and Java commands in the same shell.
`LDBC_JAR` must identify one main jar. If `target` contains multiple artifact versions, set
`LDBC_JAR` to the specific main jar path you want to run.
The Maven profile configures heap and module access flags automatically. The two-step route
passes the equivalent settings through `LDBC_JAVA_OPTS`. Override dataset or database paths
with additional `-D` options before `-jar`.

### First Run

On the first run, the benchmark setup phase will:
1. Check for an existing database at `./target/ldbc-bench-db` or the path set by
   `-Dldbc.db.path`. Reuse it and skip steps 2 and 3 if its page size matches the process.
   Stop if the sizes differ.
2. If no database exists, look for the LDBC CSV dataset at `./target/ldbc-dataset/sf1`
   or the path set by `-Dldbc.dataset.path`. Obtain the dataset first. See [Dataset](#dataset).
3. Create a YouTrackDB database, create the LDBC schema from `ldbc-schema.sql` (vertex/edge classes + indexes), and load all CSV data (~3.6M records for SF 1, ~21 min on CCX33).
4. Run **parameter curation** — compute factor tables from the loaded data (friend counts, FoF/FoFoF counts, name frequencies, etc.), apply gap-based grouping to select entities with similar query difficulty, and generate 500 per-query parameter tuples. Factor tables are cached to `factor-tables.json` alongside the DB so they are computed only once.

Subsequent runs with the matching page size reuse the existing database and cached factor
tables (~2s startup). The default process uses 4 KB pages. If an existing database uses
8 KB pages, setup fails with a page-size error. It does not fall back to loading the CSV
dataset.

To reuse an 8 KB database, use the [two-step launcher](#two-steps-package--dskiptests-then-java--jar).
Pass the size before `-jar` so Java Microbenchmark Harness (JMH) passes it to the trial process:

```bash
java "${LDBC_JAVA_OPTS[@]}" -Dyoutrackdb.storage.diskCache.pageSize=8 -jar "$LDBC_JAR" "LdbcSingleThread.*"
```

To rebuild at 4 KB, leave the page-size property unset and point
`-Dldbc.db.path` to a fresh directory. The benchmark loads the dataset into that directory.
For a binary backup, see [Database Tool](#database-tool) before restoring.

## Running via Uber-Jar

The shade plugin produces a self-contained jar for CI or standalone use.
Build it and define `LDBC_JAVA_OPTS` and `LDBC_JAR` as shown in
[Two steps](#two-steps-package--dskiptests-then-java--jar).
From the repository root, use the same shell for these commands:

```bash
# Run all benchmarks
java "${LDBC_JAVA_OPTS[@]}" -jar "$LDBC_JAR"

# Run a subset
java "${LDBC_JAVA_OPTS[@]}" -jar "$LDBC_JAR" "LdbcSingleThread.*"

# Override thread count
java "${LDBC_JAVA_OPTS[@]}" -jar "$LDBC_JAR" -t 16 "LdbcMultiThread.*"

# JSON result file for post-processing
java "${LDBC_JAVA_OPTS[@]}" -jar "$LDBC_JAR" -rf json -rff results.json
```

## Database Tool

The `LdbcDatabaseTool` utility supports export/import and backup/restore operations on the benchmark database. This is useful for pre-building a database snapshot to share or for migrating between machines.

```bash
# Build classpath (run from jmh-ldbc/ directory after compile)
CP="target/classes:$(mvn dependency:build-classpath -DincludeScope=runtime \
    -Dmdep.outputFile=/dev/stdout -q)"

# Export database to gzipped JSON (~47 MB, ~11s)
java -cp "$CP" com.jetbrains.youtrackdb.benchmarks.ldbc.LdbcDatabaseTool export ./target/ldbc-export

# Import database from JSON export (~8 min)
java -cp "$CP" com.jetbrains.youtrackdb.benchmarks.ldbc.LdbcDatabaseTool import ./target/ldbc-export.gz ./target/new-db

# Binary backup (~182 MB, ~20s)
java -cp "$CP" com.jetbrains.youtrackdb.benchmarks.ldbc.LdbcDatabaseTool backup ./target/ldbc-backup
```

Before restoring, confirm that the backup page size matches the tool process. The default
is 4 KB. For a backup made at 8 KB, set `-Dyoutrackdb.storage.diskCache.pageSize=8` on the
tool Java command line.

**Use a fresh target directory.** The tool removes an existing `ldbc_benchmark` database
in the target directory before it tries to restore. The existing database can be lost
even if the tool then refuses the restore. A refusal leaves the backup unchanged.
You can retry from that backup with the matching page size.

```bash
# Restore an 8 KB binary backup into a fresh directory
java -Dyoutrackdb.storage.diskCache.pageSize=8 -cp "$CP" \
    com.jetbrains.youtrackdb.benchmarks.ldbc.LdbcDatabaseTool restore ./target/ldbc-backup ./target/restored-db
```

## Parameter Curation

Query parameters are **curated** rather than randomly sampled, following the approach from the [LDBC SNB parameter generation](https://github.com/ldbc/ldbc_snb_interactive_v2_driver/tree/main/paramgen) framework. This eliminates parameter-dependent throughput variance — the main source of benchmark noise.

### Why curation matters

Different persons have vastly different KNOWS neighborhoods (10 friends vs 500 friends). A random `personId` can make IC1 run in 0.1s or 5s. Without curation, extremely long measurement iterations (60-300s) and many forks (5-10) are needed to average out this parameter sensitivity, resulting in ~10 hour total runtime.

With curation, all parameter sets produce similar query difficulty, so shorter iterations suffice.

### How it works

The `ParameterCurator` class implements a 3-step pipeline:

1. **Factor table computation** — For each entity type, compute the metric that drives query difficulty:

   | Factor | Metric | Used by |
   |--------|--------|---------|
   | Person friend count | `out('KNOWS').size()` | IC4, IC7, IC8, IC11, IC13 |
   | Person FoF count | 2-hop KNOWS count | IC2, IC3, IC5, IC6, IC9, IC10, IC12 |
   | Person FoFoF count | 3-hop KNOWS count | IC1 |
   | First name frequency | `count(*) GROUP BY firstName` | IC1 |
   | Creation day message count | Messages per day | IC3, IC4, IC9 |
   | Tag person count | `in('HAS_INTEREST').size()` | IC6 |
   | IC4 oldPost count | Friends' posts before startDate | IC4 (NOT-pattern cost) |

   Factor tables are cached to `factor-tables.json` alongside the database, so the expensive 2/3-hop traversals are computed only once.

2. **Gap-based grouping** — For each factor table:
   - Sort entities by the metric
   - Filter out trivially small values
   - Walk sorted values; start a new group when consecutive difference exceeds a threshold
   - Among qualifying groups (≥ N members), pick the one with the lowest standard deviation

   This selects a pool of entities that all have similar query difficulty. If the official LDBC thresholds are too strict for the current scale factor, the algorithm auto-escalates (threshold × 2, × 3, ... up to × 100) until a qualifying group is found.

3. **Per-query parameter generation** — Cross-join curated pools to produce 500 parameter tuples per query. Each query uses its own dedicated parameter array instead of drawing from shared pools:

   | Query | Person pool | Secondary pool |
   |-------|------------|----------------|
   | IC1 | FoFoF-selected | first names |
   | IC3 | FoF-selected | country pairs × dates |
   | IC4 | friends-selected | dates |
   | IC6 | FoF-selected | tags |
   | IC9 | FoF-selected | dates |
   | IC12 | FoF-selected | tag classes |
   | IS1-7 | friends-selected | messages |

### Canonical curated parameters

**Critical**: All benchmark runs — CI comparisons, nightly baselines, and local profiling — **must use the same curated parameters**. The canonical parameter files are the sole source of truth, stored in Hetzner S3 as separate objects and downloaded before each run. They must never be regenerated independently.

- **S3 keys**: `ldbc/curated-params-v3.json`, `ldbc/factor-tables.json`
- **S3 bucket**: `bench-cache`
- **Install location**: `jmh-ldbc/target/ldbc-bench-db/curated-params-v3.json` and `factor-tables.json`
- **Credentials**: stored as GitHub repository secrets `HETZNER_S3_ACCESS_KEY`, `HETZNER_S3_SECRET_KEY`, `HETZNER_S3_ENDPOINT`

**Why this matters**: The `ParameterCurator` samples 200 (person, date) pairs from a `friendsSelected × dates` cross-product using stride-based sampling. The stride depends on iteration order of `friendsSelected`, which comes from database query results. Any code change that affects internal data structure ordering (hash maps, indexes, etc.) changes the iteration order, causing different pairs to be sampled. For IC4 in particular, different pairs can have vastly different "old post counts" (the NOT-pattern cost factor), leading to **up to 7x throughput differences** between runs that should be identical. This was discovered when a cache layer change produced a spurious +586% IC4 "improvement" in CI that did not reproduce with shared parameters.

**Regeneration is blocked by default.** If canonical curated params are missing from the DB directory, the benchmark fails with an `IllegalStateException` directing you to download them from S3. This prevents accidental parameter desync between runs.

**To regenerate canonical parameters** (only when the curation algorithm itself changes):
1. Build from develop: `./mvnw -pl jmh-ldbc -am package -DskipTests`
2. Ensure a database exists at `jmh-ldbc/target/ldbc-bench-db` (load from CSV if needed)
3. Delete existing params: `rm -f jmh-ldbc/target/ldbc-bench-db/curated-params-v3.json jmh-ldbc/target/ldbc-bench-db/factor-tables.json`
4. Run with the generation flag enabled: `java -jar jmh-ldbc/target/youtrackdb-jmh-ldbc-*.jar "LdbcSingleThread.*ic5_newGroups" -f 1 -wi 0 -i 1 -r 1s -t 1 -jvmArgsAppend "-Dldbc.allow.param.generation=true"` (note: `-f 1` is required — with `-f 0` JMH runs in-process and `-jvmArgsAppend` is ignored, so the flag never reaches `ParameterCurator`)
5. Upload the new files to S3: `ldbc/curated-params-v3.json` and `ldbc/factor-tables.json`

### Per-query parameter access

Each `@Benchmark` method accesses its own curated parameters via typed accessors on `LdbcBenchmarkState`:

```java
// Before (shared random pool):
state.personId(i)      // same pool for all queries
state.firstName(i)     // independent of personId

// After (per-query curated tuples):
state.ic1PersonId(i)   // person from FoFoF-selected pool
state.ic1FirstName(i)  // name paired with that person
```

## Configuration

The benchmarks turn off the record cache and reject a database whose saved setting turns it on.

All settings are JVM system properties. For the uber-jar, add `-D` options before `-jar`.
Use the heap and module access settings from [Two steps](#two-steps-package--dskiptests-then-java--jar).

| Property | Default | Description |
|----------|---------|-------------|
| `ldbc.dataset.path` | `./target/ldbc-dataset/sf1` | Path to the LDBC dataset root (must contain `static/` and `dynamic/` subdirectories). Only needed on first run when no database exists yet. |
| `ldbc.db.path` | `./target/ldbc-bench-db` | Directory where the YouTrackDB database is stored. If a database already exists here, CSV loading is skipped. |
| `ldbc.scale.factor` | `1` | Scale factor (used in default dataset path). |
| `ldbc.batch.size` | `1000` | Batch size for CSV data loading. |
| `ldbc.allow.param.generation` | `false` | When `true`, allows regeneration of curated parameters if cached files are missing or stale (factor tables newer than curated params). Without this flag, missing/stale params cause a hard failure. Only set when intentionally regenerating canonical parameters. |

Example with a custom dataset path or smaller scale factor:

```bash
# Use SF 0.1 for quick local testing
./mvnw -pl jmh-ldbc -am verify -P bench -DskipTests \
    -Dldbc.scale.factor=0.1

# Use an existing database from a custom path
./mvnw -pl jmh-ldbc -am verify -P bench -DskipTests \
    -Dldbc.db.path=/data/ldbc-bench-db

# Uber-jar with custom dataset
java "${LDBC_JAVA_OPTS[@]}" -Dldbc.dataset.path=/data/ldbc/sf1 -jar "$LDBC_JAR"
```

## Dataset

The benchmark uses the LDBC SNB Interactive dataset in **CsvCompositeMergeForeign** format (datagen v1.0.0). In this format, 1-to-N relationships are embedded as foreign key columns in entity CSV files (e.g., `Person` CSV contains a `LocationCityId` column), while N-to-M relationships are in separate edge files.

**Important**: The dataset format must be CsvCompositeMergeForeign. Other formats (CsvComposite, CsvBasic, etc.) have different column layouts and are **not compatible** with the benchmark loaders.

SF 1 (default) contains:

| Entity | Count |
|--------|-------|
| Person | 10,621 |
| Post | 1,192,944 |
| Comment | 2,391,709 |
| Forum | ~130K |
| Tag | 16,080 |
| Organisation | 7,955 |
| Place | 1,460 |
| **Total messages** | **~3.58M** |

SF 0.1 (for quick local testing) is also available — see below.

The dataset is loaded into YouTrackDB with the full LDBC schema: 15 vertex classes, 15 edge classes, and 21 indexes.

### Obtaining the dataset

There are two ways to set up the benchmark database:

#### Option 1: Download CSV dataset from S3 and load fresh (recommended)

Download the raw CSV dataset and let the benchmark load it into a new database. This is the standard setup path used by all CI workflows.

- **SF 1 CSV**: `ldbc/ldbc-sf1-composite-merged-fk.tar.zst` (~196 MB, loads in ~21 min on CCX33)
- **SF 0.1 CSV**: `ldbc/ldbc-sf0.1-composite-merged-fk.tar.zst` (~19 MB, loads in ~30s)

```bash
# Download SF 1 CSV dataset
aws s3 cp s3://bench-cache/ldbc/ldbc-sf1-composite-merged-fk.tar.zst /tmp/dataset.tar.zst \
    --endpoint-url "$HETZNER_S3_ENDPOINT"

# Extract to the expected location
mkdir -p jmh-ldbc/target/ldbc-dataset/sf1
cd jmh-ldbc/target/ldbc-dataset/sf1
zstd -d /tmp/dataset.tar.zst -o /tmp/dataset.tar
tar xf /tmp/dataset.tar
rm -f /tmp/dataset.tar.zst /tmp/dataset.tar
```

Or using Python `boto3`:
```python
import boto3
s3 = boto3.client("s3",
    endpoint_url=HETZNER_S3_ENDPOINT,
    aws_access_key_id=HETZNER_S3_ACCESS_KEY,
    aws_secret_access_key=HETZNER_S3_SECRET_KEY)
s3.download_file("bench-cache",
    "ldbc/ldbc-sf1-composite-merged-fk.tar.zst",
    "/tmp/dataset.tar.zst")
```

#### Option 2: Generate using LDBC datagen Docker image

If you don't have access to the Hetzner S3 credentials, generate the dataset locally using the official [LDBC datagen](https://github.com/ldbc/ldbc_snb_datagen_spark) Docker image:

```bash
# Generate SF 1 dataset in CsvCompositeMergeForeign format
docker run --rm \
    -v "$(pwd)/jmh-ldbc/target/ldbc-dataset/sf1:/out" \
    ldbc/datagen-standalone:latest \
    --scale-factor 1 \
    --mode raw \
    --format CsvCompositeMergeForeign \
    --epoch-millis

# Verify the expected structure
ls jmh-ldbc/target/ldbc-dataset/sf1/static/   # Place, Tag, Organisation, ...
ls jmh-ldbc/target/ldbc-dataset/sf1/dynamic/  # Person, Post, Comment, Forum, ...
```

The generated dataset directory must contain `static/` and `dynamic/` subdirectories. Entity files should contain foreign key columns (e.g., `Person` should have `LocationCityId`, `Post` should have `CreatorPersonId`, `ContainerForumId`, etc.).

> **Note**: The SURF Data Repository (`repository.surfsara.nl`) hosts LDBC datasets on tape storage. It provides the CsvComposite format (v0.3.5), **not** CsvCompositeMergeForeign. Do not use SURF datasets with this benchmark — the column layouts are incompatible.

## Archived generated gate replay

`PartialBenchmarkCatalogue.load()` contains 366 additional archived A forms and 1,830 bindings.
Each graph keeps its own 122 forms. The archive supplies the other 38 archived gate identities
and 12 separate bare-limit counterparts per graph. Selection uses archived declines or
zero router sample cache hits, not measured speed. Families retain their terminal names.
`generated-gate-provenance.json` pins the source files and external answer witnesses.
Archived answers use physical RIDs and a lossy encoding. They are provenance, not typed oracles.

Create an empty database, then call `new PartialGeneratedFixture(n, 20261020L, distribution)`
and `populate(g, batch)` without an active transaction. Use `fixture::rid` with
`form.traversal(g, parameter, fixture::rid)`. Logical ids resolve in the replay database.
The archived regimes are 20,000 uniform, 20,000 skewed and 200,000 skewed vertices.
The fixture preserves the generic label topology, properties and class-local indexes.
Archive decline and bypass flags do not prove current admission, cache behavior or benefit.
Full-scale typed results and prepared-cut checks require the untimed SF1 correctness check
on the timing server.

## Archived B native controls

`PartialBenchmarkCatalogue.loadLdbc()` declares all 43 existing Gremlin benchmarks, including
seven G6 forms, and the seven G7 bodies in `PartialTraversalShapes`. The three existing
IS4, IS7 and IC1 controls retain their benchmark identities. `ldbc-archive.json` preserves
all 215 archived C cases from each fork, including bindings rendered in the original query.
Its rendered-answer digests and row counts are historical provenance, not typed expectations
or current engagement. Digests use compact UTF-8 JSON arrays with non-ASCII characters unescaped.
`ldbc-provenance.json` pins source bytes and the canonical curated-parameter digest.

Feed names in `ldbc-gate.json` name exact `LdbcBenchmarkState` (`state`) and `TranslatorArm`
(`arm`) accessors. `arm.personId` and `arm.messageId` resolve only the first 64 canonical
Person and Message candidates and skip missing records. The Person RID feed resolves those
same Person ids. `arm.placeName` resolves locations independently and retains the empty-string
fallback. Canonical arrays have their own lengths, currently 500. Archived slots are only five.
Do not conflate these populations or regenerate the curated file.

Legacy IC2 uses canonical `state.ic2PersonId/ic2MaxDate`. IC2-limit and IC9 share the derived
64-entry pool. Seed search tries IC2 slots 0–31, then IC9 slots 0–31, and takes the first Person
with a nonempty friend-message date range. `derivedDate` declares its exact interpolation.
IC3 and IC4 windows end exactly 2,592,000,000 milliseconds after their canonical start.
G7 recent messages use the IC2-limit pool. Moderator and distinct-forum count use IC5 Person
ids. Tag counts use IC6 Person ids. The cycle uses resolved Person ids. Full IC5 uses
`ic5PersonId/ic5Date`. Known endpoint uses paired IC13 ids.

`LdbcForm.traversal` binds those declarations through a caller-supplied feed resolver.
Capture exact resolved feed values and typed SF1 answers during the untimed SF1 correctness check
on the timing server.
No SF1 capture, prefix-payload capture or completed correctness freeze is supplied here.
`PartialResultComparison` compares all populations through the same `Expected` contract.
It preserves scalar types, token keys, absent versus null values, nested-list order and row
multiplicity. Root order is explicitly sequence or multiset. The caller supplies immutable
logical element keys. Parallel edges need distinct keys. Physical RIDs are not answer keys.
B archive answers have an explicit adapter. A and C require typed captures, not string parsing.

Install benchmark-only `PartialPreparedShapeProbe` alongside the ordinary translator strategy for
an untimed declaration pass. It captures the root immediately before MATCH selection and
before native provider folding. Immutable structural snapshots retain typed bindings and full
Date milliseconds. Unsupported identity operands are refused rather than stringified.
Declarations are per binding. Invocation-owned observation uses the production recognisers
without wrappers and records root dispatch history, including units before a later decline.
This history is independent of strategy gates and is not proof of a safe cut. A walker preflight
refusal records no units. Only root steps count, starting with the source as step one.
Boundaries include transparent steps consumed by the unit, but not those skipped by the next
unit's lookahead. Child and synthetic union-fork walks emit no events. Callback failures propagate.
The declaration rejects typed identity drift, boundary drift and cuts inside a unit.
Capture actual shapes, cuts and refused cuts during the untimed SF1 correctness check on the timing server.
This probe does not install a partial plan, prove suffix safety,
prove a prefix open or establish partial engagement. Keep baseline arms free of forced MATCH.
Cold, warm, uncacheable, PF-6 and execution witnesses use the correctness runner below.

### Internal two-arm correctness runner

Required local runner verification uses an immutable baseline core jar. Missing baseline input
fails the tests when `partial.requireBaselineCore=true`. Without that property, only baseline-dependent
tests skip. All current-core and standalone CLI refusal checks still run.

```bash
./mvnw -pl jmh-ldbc -am package \
  -Dtest='com.jetbrains.youtrackdb.benchmarks.ldbc.PartialBaselineRunnerTest,com.jetbrains.youtrackdb.benchmarks.ldbc.PartialRunnerInventoryTest' \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dpartial.baselineCore="$BASELINE_CORE_JAR" -Dpartial.requireBaselineCore=true
```

`PartialBaselineRunner` is a correctness-only process harness, not a JMH entry point.
Its `Workload` provider resolves cases and exact tagged feeds once in the parent.
Children receive that request and must use its feeds without resolving them again.
A provider supplies a traversal source, query construction, logical element keys and cleanup.
The catalogue provider enumerates all 366 A identities with five archived slots, all 32 B
identities, and all 50 C identities with 64 resolved slots. Its 5,062 bindings require 30,372
arm/regime items. Catalogue requests are checked against this full inventory, not a caller subset.

The existing runner compares typed results for every catalogue query across two arms.
The native arm uses current code with the translator off.
The baseline arm uses `6f180c31ee` with the translator on.

Before timing, run an untimed SF1 correctness check on the timing server.
That check adds a third arm using current code with partial translation and the translator on.
Compare its typed results with both existing arms for every catalogue query before any timing.
A difference stops timing for that query.

Keep the query set, parameters, feed rules and declared cuts fixed in code and tests before timing.
This check records cache-regime evidence and the PF-6 obligation.
The catalogue check requires no separate SF1 capture or committed freeze data.

Build the current checkout with `./mvnw package -DskipTests`. Build the unchanged baseline
in a separate detached worktree at `6f180c31ee4de9ddd61e88267efc65f5d03289f5`.
For each arm, construct a classpath with its core jar first, current `jmh-ldbc/target/classes`
and unshaded dependency jars. Do not include the shaded benchmark jar or a second core.
The loaded core manifest must identify the exact expected build. Neither arm permits
`FORCE_MATCH_FOR_TESTS`. The native arm disables translation. The baseline keeps its router
for eligible members.
Record-identifier-bearing and lambda-bearing members run whole-native in both arms. Their declarations refuse
all cuts, and the capture records the explicit whole-native reason.

Use a disposable existing embedded SF1 database copy at `DB_ROOT/ldbc_benchmark`.
The runner refuses a missing database and never loads data or regenerates parameters.
Place canonical `curated-params-v3.json` and `factor-tables.json` in `INPUT_DIR`.
The curated SHA-256 must be
`a32c482c97899ddafe90dbe9635e4ac9732fa5c19feec90c732767ac73212f18`.
Set `FACTOR_SHA256` to the independently verified canonical factor-table SHA-256.
Both actual hashes and the three catalogue hashes enter the capture.
The first 64 canonical candidates feed separate resolved Person, Message and place pools.
Canonical query arrays cycle at their own lengths. IC2-limit and IC9 share the derived
64-slot date pool. Archived A slots never index those pools.
This command runs only the two-arm part of the untimed SF1 check on the timing server.
The third-arm comparisons must land before any timing.

```bash
JAVA_OPENS=()
for package in java.lang java.lang.reflect java.lang.invoke java.io java.nio java.util \
  java.util.concurrent java.util.concurrent.atomic java.net sun.nio.cs sun.security.x509; do
  JAVA_OPENS+=("--add-opens=java.base/$package=ALL-UNNAMED")
done
JAVA_OPENS+=("--add-opens=jdk.unsupported/sun.misc=ALL-UNNAMED")
java "${JAVA_OPENS[@]}" -ea -Xmx1g \
  -Dyoutrackdb.security.createDefaultUsers=false \
  -Dyoutrackdb.storage.diskCache.bufferSize=128 \
  -cp "$CURRENT_CP" com.jetbrains.youtrackdb.benchmarks.ldbc.PartialBaselineRunner \
  capture "$DB_ROOT" "$INPUT_DIR" "$FACTOR_SHA256" "$CURRENT_CP" "$BASELINE_CP" \
  scratch capture.json request.json "$CURRENT_CORE_REVISION" &&
java -cp "$CURRENT_CP" com.jetbrains.youtrackdb.benchmarks.ldbc.PartialBaselineRunner \
  check capture.json request.json
```

The catalogue command runs each arm sequentially in a separate JVM with a 24-hour child timeout.
The generic `run` command uses a two-hour timeout. A and B fixtures are disposable and
populated one graph at a time. Children replay the parent's exact typed feeds. A nonzero exit
means a failed child, timeout, malformed or partial capture, missing inventory, unexpected
result difference or publication failure. A failed capture keeps the previous file. Capture runs the full request check before publication,
so the separate `check` command is optional.
The output stores typed answers and feeds, loaded revisions, counter-delta cache evidence,
router outcome witnesses and current-core prepared declarations. Each regime invalidates
first. WARM primes the exact query. UNCACHEABLE uses an observed schema-transaction veto
and rolls back that transaction. Native execution observes no translation-cache lookups.
Other shapes can also bypass or miss in WARM. The recorded observation is authoritative,
not the regime name. Schema vetoes and zero-lookup bypasses have explicit reasons.
Cuts remain `declared-not-validated`. Refused cuts retain reasons.
Only an explicitly reviewed case may permit the known hasLabel step-label baseline difference.
A permitted difference is recorded evidence only.
That query remains excluded from timing until the user reviews it.
All other native-versus-baseline or within-arm regime differences fail capture.

`PartialBenchmarkCatalogue.loadWhere()` pins 32 B cases with logical bindings and answers.
Both index variants retain q5, H and U2 separately. Indexed U1 is an archived bypass.
Its no-index counterpart is retained, but is not marked as a bypass. Each variant also
has `CONTROL-warm-native` (`g.V().hasLabel("Category")`) and `LONG-late-seeded-fold`.
The provenance resource pins the original harness and both forks' result files.

Create an empty database with no active transaction, then call
`new PartialWhereFixture().populate(g)`. This creates 1,000 categories, 1,000 users and
100,000 each of Article, JPEmailContact and OrderedItem, with original properties,
links, skew, singletons and missing target. Use `fixture.traversal(g, form)`.
After indexed replay, call `fixture.dropIndexes(g)`. Category.uid remains indexed.
Population restores the process-wide collection-count setting even on failure.
Run setup serially and close the caller-owned traversal source and manager on failure.
Physical archive RIDs never substitute for replay-local category or user ids.

LONG starts at Category uid `u997`, performs twelve
`.in("category_link").out("category_link")` pairs, then `.fold(0,(n,v)->n+1)`.
The singleton bounds every hop to one result. Its answer is Integer 1 and its
whole-traversal classification is decline at the seeded FoldStep. Tests require the
entire prefix to translate, and require CONTROL to take native routing on an actual
translation-cache hit. These are untimed checks, not performance evidence.
Full-scale typed comparisons, prepared-cut declarations and baseline execution require
the untimed SF1 correctness check on the timing server.
No completed correctness check or benchmark freeze is supplied here.

## Project Structure

```
jmh-ldbc/
  pom.xml
  README.md
  src/main/java/.../ldbc/
    LdbcBenchmarkState.java            # @State — DB lifecycle, data loading, curated param access
    ParameterCurator.java              # Factor tables, gap-based grouping, per-query param gen
    LdbcQuerySql.java                  # Loads SQL query strings from classpath resources
    LdbcISUltraFastBenchmarkBase.java  # IS-ultra-fast: IS1,IS3-6,IC13 (5f, 1×5s, 3×10s)
    LdbcISBenchmarkBase.java           # IS-noisy: IS2,IS7,IC8 (10f, 3×5s, 3×10s)
    LdbcICBenchmarkBase.java           # IC: IC2,IC7,IC11 (5f, 3×5s, 5×10s)
    LdbcICSlowBenchmarkBase.java       # IC-slow: IC1,4,6,9,12 (5f, 3×10s, 5×10s)
    LdbcICUltraSlowBenchmarkBase.java  # IC-ultra-slow: IC3,5,10 (5f, 1×60s, 3×120s)
    LdbcSingleThread{ISUltraFast,IS,IC,ICSlow,ICUltraSlow}Benchmark.java  # @Threads(1)
    LdbcMultiThread{ISUltraFast,IS,IC,ICSlow,ICUltraSlow}Benchmark.java   # @Threads(MAX)
    LdbcDatabaseTool.java              # CLI for export/import/backup/restore operations
    LdbcExplainTool.java               # EXPLAIN/PROFILE for all queries
  src/main/resources/
    ldbc-schema.sql                    # DDL: vertex/edge classes, properties, indexes
    ldbc-queries/
      IS1.sql .. IS7.sql               # Interactive Short queries (YouTrackDB MATCH SQL)
      IC1.sql .. IC13.sql              # Interactive Complex queries (YouTrackDB MATCH SQL)
      IC4-oldpost-count.sql            # IC4 curation factor query (NOT-pattern cost)
    log4j2.xml                         # Logging configuration
```

### SQL file conventions

- **Schema DDL** (`ldbc-schema.sql`) contains one statement per line, terminated by `;`.
  Comments use `--` (stripped by the Java loader before parsing).
- **Query files** (`ldbc-queries/*.sql`) each contain a single multi-line query.
  Comments use `/* ... */` C-style syntax, which is natively supported by the
  YouTrackDB SQL parser. Do **not** use `--` in query files — the parser treats
  `--` as the decrement operator.
