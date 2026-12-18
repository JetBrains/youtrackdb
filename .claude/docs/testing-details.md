# Testing Details

Reference material for testing infrastructure beyond the core rules in `CLAUDE.md` § Testing. Load on demand.

## Unit Tests

A developer machine runs only the test-gate set, the reactor modules containing changed files.
The pull request build runs the whole unit suite. Follow
`docs-internal/dev-workflow/track-development.md` for gate timing and disk-mode scope.

- **Core and server**: JUnit 4 with `surefire-junit47` runner
- **Tests module**: JUnit 5 with JUnit Platform Suite (`EmbeddedTestSuite`). Tests share a single database instance and execute in a fixed class/method order via `@SelectClasses` and `@Order` annotations
- **Test utilities**: `test-commons` module provides shared base classes (`TestBuilder`, `TestFactory`, `ConcurrentTestHelper`)

## Integration Tests

- The pull request pipeline activates the Maven profile for integration tests.
- A developer machine never runs integration tests. Follow `docs-internal/dev-workflow/track-development.md`.
- The profile uses the Maven Failsafe plugin in `core`, `server`, and `embedded` modules.
  It runs tests in Java virtual machines (JVMs).
- The Maven property `it.storage.callFsync` controls storage file synchronization (fsync) in
  these JVMs. It defaults to `true`.
- After a build-relevant push to `develop`, the pull request workflow runs the Linux x86 unit
  tests and then the integration tests of all modules. It uses Java Development Kit (JDK)
  versions 21 and 25 on Hetzner servers.
- The nightly build runs on the schedule or on a manual start. It runs disk-mode unit tests and
  integration tests on Linux x86, Linux Arm and Windows for both JDK versions.
  A scheduled run skips tests if an earlier scheduled run passed for the same commit.
- The nightly Linux x86 jobs, pull request integration runs, `develop` push integration phase
  and small-cache job pass `-Dit.storage.callFsync=false`. The flag only changes Failsafe
  processes.
- The nightly Linux Arm and Windows jobs pass `-Dyoutrackdb.storage.callFsync=false`. The flag
  disables fsync by default for unit tests and integration tests.
- The write-ahead log (WAL) retention test enables fsync in its own database configuration.
  Local builds and production keep fsync enabled by default.

## TinkerPop Cucumber Feature Tests

- The TinkerPop Cucumber scenario suite covers Gremlin compliance (~1900 scenarios).
- On a developer machine, run it only in modules in the test-gate set.
- Present in both `core` (`YTDBGraphFeatureTest`) and `embedded` (`EmbeddedGraphFeatureTest`) modules
- **`core`**: runs by default with `mvn test` (always included)
- **`embedded`**: runs by default with `mvn test` (always included)
- Uses Cucumber-JUnit runner with Guice DI; graph datasets (MODERN, CLASSIC, CREW, GRATEFUL, SINK) are loaded once per JVM via static initializers
- Requires `-Xms4096m -Xmx4096m` heap for the GRATEFUL dataset

## Docker Tests

- Module: `docker-tests`, requires `docker-images` Maven profile
- Uses Testcontainers to run server and console Docker images
- Debug containers: set `-Dytdb.testcontainer.debug.container=true`

## Benchmarks

- **LDBC SNB benchmarks** in `jmh-ldbc/` — 20 read queries (IS1-IS7, IC1-IC13) using YouTrackDB SQL, with single-threaded and multi-threaded (one thread per available processor) suites. Run via `./mvnw -pl jmh-ldbc -am verify -P bench -DskipTests` (single command). For two steps, run `./mvnw -pl jmh-ldbc -am package -DskipTests`, then `java "${LDBC_JAVA_OPTS[@]}" -jar "$LDBC_JAR" <jmh args>` from the repository root. Define the Bash variables `LDBC_JAVA_OPTS` and `LDBC_JAR` from `jmh-ldbc/README.md` first. They preserve the 4 GB heap, module access flags and module-local dataset paths, and select the main jar without release classifiers.
- **Manual write benchmark** in `jmh-manual/` — busy, quiet and idle disk databases in one embedded instance. See `jmh-manual/README.md` for commands, parameters and output.
- [Cached SQL lookup benchmark](../../core/src/test/java/com/jetbrains/youtrackdb/internal/core/sql/executor/cached-sql-lookup-benchmark.md)
- Legacy JMH benchmarks in `tests/src/test/java/.../benchmarks/`

## Common Test JVM Properties

Tests configure YouTrackDB-specific system properties in `<argLine>`:
- `-Dyoutrackdb.storage.diskCache.bufferSize=4096`
- `-Dyoutrackdb.security.createDefaultUsers=false`
- `-Dyoutrackdb.storage.diskCache.checksumMode=StoreAndThrow`
- `-Dyoutrackdb.memory.directMemory.trackMode=true`
