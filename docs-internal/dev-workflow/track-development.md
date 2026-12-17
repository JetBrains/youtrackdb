# Track-Based Development: YTDB Deltas

This document carries YTDB-specific workflow rules. Draft pull request publishing is enabled in
`.pi/slate.json`.

## Base branch

The default development branch is `develop`, not `main`.
The `main` branch delivers artifacts. A scheduled nightly run can advance `main` only to the
commit that passed every test job in that run. A manual run can do the same only when the
person starting it enables `merge_to_main`. The option is off by default.
The merge job fails without updating `main` if current `develop` history lacks the tested commit.

## Branch, title, and template conventions

- Before naming a branch, ask the user whether this change has a YTDB issue. Reuse an
  applicable prior answer. An issue number is optional. With an issue, start the branch name
  with `YTDB-<number>`, as in `YTDB-123-short-name`. CI adds the issue prefix to the PR title.
  Without an issue, CI leaves the title unchanged. Individual commit subjects need no issue number.
- For a change tied to a sub-issue, use only that sub-issue's ID when you name the branch.
  Use only that ID in the title of the pull request. Use only that ID in the merge commit title
  and the first line of the commit body. Never include an ancestor's ID in any of them.
  For a merge commit in GitHub's default format, the nightly build reads that line and can set
  an issue named there to `Fixed`. This can close an ancestor without the goal check or the
  user's confirmation.
- Before starting implementation of a change with a YTDB issue, read the
  [issue tracking rules](issue-tracking.md).
- For other changes tied to multiple issues, list all issue IDs in the title. Separate them
  with commas and wrap them in square brackets: `[YTDB-123, YTDB-456] <summary>`.
- Pull requests merge into `develop` with a merge commit. Branches may contain merge commits,
  for example a merge of `develop`. No CI check rejects them.
- Use `--force-with-lease`, never `--force`, for force pushes.
- The PR description uses `.github/pull_request_template.md`.
- Add `[no-test-number-check]` to the PR title only for intentional test refactorings that
  restructure or consolidate tests without reducing coverage. The test count gate runs but bypasses
  the count comparison.

## Sub-issue split

The orchestrator is the agent session that plans a change and delegates work to worker threads.
A sub-issue is an issue with a `subtask of` link to its parent. The
[issue tracking rules](issue-tracking.md#start-implementation) define an ancestor.

### Assess the split

Assess every change during initial design, after research. Assess it before you ask the user to
approve the solution and before you name the branch. The solution is the short plan or the
high-level design. Assess changes for issues at any level. A sub-issue from an earlier split
can itself need a split. Assess it when its own change starts.

A valid split has at least two sub-issues. Each sub-issue must be able to merge into `develop`
on its own. It must pass all checks on its own.

Estimate how many tracks you need for the whole change. The pinned version of Slate defines
tracks and counted lines in
[Track size and split](../../.pi/npm/node_modules/ytdb-slate/docs/track-workflow.md#track-size-and-split).
Slate uses about 400 counted lines per track. Five tracks are about 2,000 counted lines.

- If you need more than five tracks, a split is mandatory. Propose a valid split. If you cannot
  find one, explain why to the user. Ask how to proceed. Record that decision.

For five tracks or fewer, look for a smaller part that can merge into `develop` on its own.
Propose a valid split if at least one of these conditions applies to that part:

- The smaller part adds new value to the application by itself.
- Merging the smaller part early prevents merge conflicts with other work.

New value to the application is a change that a user of the application can observe or use.
Examples include new functionality, a corrected defect, and better performance.
A smaller part with only tests, refactoring, or documentation does not add new value to the
application.

Include the smaller part and the remaining work as separate sub-issues.
If you find no smaller part that meets these requirements, do not propose a split.

For every split, follow the steps in the next section.

Record the result in the research log as a typed `decision` entry, even if you do not propose a
split. Include your estimate. For five tracks or fewer, name the split conditions that apply.
If none applies, state that in the entry.
See Slate's [Session handoff and the research log](../../.pi/npm/node_modules/ytdb-slate/docs/track-workflow.md#session-handoff-and-the-research-log).

### Propose and create sub-issues

Propose the sub-issues, their order, and their dependencies. If the change has no YouTrackDB
(`YTDB`) issue, also propose a parent issue for the whole request. Ask the user to approve,
change, or reject the proposal. Create no issues until the user approves the proposal.
If the user rejects it, record the rejection in the research log. Continue without those sub-issues.

After approval, a worker thread creates the issues under the [issue tracking rules](issue-tracking.md).
Attach each sub-issue to the parent with `subtask of`. Link each earlier sub-issue to each sub-issue
that depends on it with `is required for`. Each sub-issue needs a self-contained description.
State its goal and scope in that description.

The sub-issues must cover every goal of the parent. Do no implementation work on the parent itself.

A feature flag is a configuration setting that keeps new behavior turned off by default.
For every split, give a sub-issue a feature flag only if behavior that the sub-issue change
introduces meets at least one of the conditions below. The feature flag controls that behavior.
For both conditions, use the code that would result from merging the sub-issue change you assess
into `develop`.

- The behavior is not compatible with the rest of that code.
- The behavior includes incomplete functionality. That functionality cannot work with the rest
  of that code without breaking existing database functionality or guarantees.

Use the same comparison for the behavior the flag controls when you decide whether to keep it.
Keep a feature flag only while at least one of these conditions holds. Remove the feature flag
in the same sub-issue change that makes both conditions false.

An approved split makes each sub-issue a separate Slate change. Each sub-issue is a complete
user request. Each needs its own solution approval, one draft pull request, and final acceptance.

Replace the current request only if the user approves the split as part of initial design.
The split must have the user's approval before the solution does. For that split, the first
sub-issue in dependency order replaces the original request for the current change.
Record the user's approval of the split in the research log as the source of that request.
The current change is complete when the first sub-issue is complete.

For this initial split, keep the current worktree and its draft pull request for the first
sub-issue. Follow the [rules above](#branch-title-and-template-conventions) for that sub-issue.
Start each later sub-issue on its own branch, created from the current `develop`.
A later sub-issue may reuse a worktree only after `slate_change close` ends the change that
used the worktree. Two open changes never share a worktree.

If a goal check leads to new sub-issues, start each one as a separate later change.
Do not reuse the current request, branch, or pull request for any of them.
Each of them follows the branch and worktree rules above for a later sub-issue.

Follow Slate's
[One draft pull request](../../.pi/npm/node_modules/ytdb-slate/docs/pr-publishing.md#one-draft-pull-request)
rule for each change. The split does not replace any Slate gate.

### Check parent goals

For a change tied to a sub-issue, read every other sub-issue of the parent before you request
final acceptance. Defer the goal check if any other sub-issue lacks a
[resolved `State`](issue-tracking.md#close-ancestor-issues). Record the deferral in a typed
`decision` entry in the research log. Name each unresolved sub-issue in that entry.

If every other sub-issue has a resolved `State`, check whether the finished sub-issues and the
current change meet every goal of the parent. A feature flag belongs to exactly the parent goals
that need behavior the flag keeps turned off. Count each of those goals as unmet while the
feature flag exists.

If any goal remains unmet, use [Propose and create sub-issues](#propose-and-create-sub-issues)
for the work that remains. For a check before final acceptance, report the result in the change
package and record it in the research log. See Slate's
[Delivery and termination](../../.pi/npm/node_modules/ytdb-slate/docs/track-workflow.md#delivery-and-termination)
for the change package and final acceptance.

Use [Close ancestor issues](issue-tracking.md#close-ancestor-issues) to report any check you
run after the merge. Apply the same rules to each higher ancestor before you close it.

## Peer review

The YTDB review charter lives in `docs-internal/agents/review-perspectives.md`.

## Pre-existing problems

Read the [issue tracking rules](issue-tracking.md) before you create or link a
YouTrackDB (YTDB) issue for a pre-existing problem.

A pre-existing problem is a defect, a failing or unreliable test, or another fault. It already
exists in the base branch state for the change. The current change did not introduce it.
The pinned Slate package calls this a pre-existing defect.

A pre-existing problem is a show-stopper if it prevents the change from meeting an approved goal.
It is also a show-stopper if it prevents the change from passing a required check. The required
checks are the compile gate, the related unit tests, the coverage gate, and required review.

Write or update tests for the new or changed behavior as part of the current change. That work
is not a pre-existing problem. See [Deferred test authorship](#deferred-test-authorship).
A fault in a related test still counts as a pre-existing problem if it exists in the base branch
state for the change.

The pinned Slate [common review policy](../../.pi/npm/node_modules/ytdb-slate/docs/review-common-policy.md)
defines three severity levels: blocker, major, and minor. A minor problem has a limited scope
and does not prevent the change from meeting its stated target. The orchestrator validates severity
under Slate's [review rules](../../.pi/npm/node_modules/ytdb-slate/docs/review-rules.md#findings-and-output).
Use the same severity scale when a worker reports a problem outside a review.

A documentation section starts at its heading and ends before the next heading of any level.
For a problem in the text under a heading, use the nearest heading above the problem.

For a pre-existing problem that is not a show-stopper, use the user's standing answers to the
Slate escalation:

- **Minor, in a part the change already modifies: “fix.”** The problem must lie in a method,
  test method, or documentation section that the change already modifies for planned work or a
  review fix. The orchestrator assigns a worker to fix the problem in the current change.
  Include any edits the fix requires, even outside that part. For example, add a regression test
  or update a link to a renamed heading. The fix must pass the same gates and reviews as the rest
  of the change. Record the finding as `fixed` after verification.
- **Every other minor problem: “waive.”** Do not fix the problem. Record the escalation disposition
  `waive` as a user waiver in the override log. Record the finding disposition `ignored`. Add an
  entry to the ignored-finding index. Keep both records only in the research log.
- **Not minor: “create a tracked issue.”** The orchestrator creates a separate YTDB issue through
  a worker thread. Do not fix the problem in the current change. The orchestrator records the
  escalation, its disposition `create a tracked issue`, and the issue in the research log.

Follow Slate's
[Confirmation gate](../../.pi/npm/node_modules/ytdb-slate/docs/track-workflow.md#confirmation-gate)
for reusing answers. Use the applicable standing answer without asking again. When an approved
high-level design exists, a fix that covers something its approved goals do not list is a scope
exception. The standing `fix` answer also selects “approve a non-goal and keep the work, with the
reason recorded” for that exception. Record that decision and its reason in the research log
before assigning the fix. Other Slate approvals and halt rules still apply.

Under either minor standing answer, the orchestrator creates no issue. Record the escalation,
its disposition, and the reason only in the research log.

For all three standing answers, follow Slate's
[Mandatory escalation set](../../.pi/npm/node_modules/ytdb-slate/docs/user-notes.md#mandatory-escalation-set)
when you record an escalation.

For a show-stopper, the orchestrator asks the user before any fix enters the current change.
The user chooses a fix, a waiver, or a tracked issue under Slate's escalation rules. Create a
separate issue only if the user chooses a tracked issue. Slate's scope and review rules also
apply. If it is unclear whether a problem is pre-existing or a show-stopper, the orchestrator
asks the user.

If the user gives a different explicit answer for a specific problem, use it for that problem.

Make each issue self-contained. State what the problem is and where it occurs. Explain why it
matters and what a fix needs. The orchestrator lists every issue created under this section in
the change package summary.

## Merge and rebase conflict resolution

Follow the pinned Slate package's `docs/track-workflow.md` § Delivery history and accounting
for branch updates and reviewed-history protection, and `docs/pr-publishing.md` for publishing.

When a merge or rebase produces conflicts in prose-heavy files, reread every resolved file from start
to end before continuing. Check the whole document, not just conflict hunks. Unchanged
paragraphs can refer to rules renamed or removed on the other side.

## Verification integration

This section is the gate reference for work inside a code track: which command gates a commit, how
the verification sets are computed, which gate runs when, and when a gate must be re-run. The
coverage measurement procedure — how to produce a coverage number, and how to tell a real pass
from a vacuous one — is in `docs-internal/dev-workflow/coverage-verification.md`.

Intermediate code-track commits reach `develop` history through the pull request's merge commit.
The compile gate runs on every applicable commit. The unit-test and coverage gate runs before
each code track's agent code review, so each reviewed track has a tested boundary without running
those gates on every intermediate commit. Re-run it before the closing event when anything but
prose lands after it. `git bisect` can stop on a branch commit that passed only the compile gate.
Do not assume that every commit in `develop` history passed unit tests and coverage checks.

### Mid-track commit gate

A commit inside a code track that changes Java or module content must pass the full-reactor
compile gate:

```bash
./mvnw package -DskipTests
```

The full reactor builds every upstream dependency and downstream consumer from the working
tree. No module compiles against an installed sibling snapshot. Do not narrow this gate with
`-pl`, `-am`, or `-amd`.

The `package` phase creates the shaded artifacts in `gremlin-shaded` and `embedded` that
consumers need. It also compiles test sources and runs Spotless and source generation.
Bare `compile` does not compile test sources.

Use `-DskipTests`, not `-Dmaven.test.skip=true`, which also skips test compilation.
A bare `package` runs unit tests, including `embedded`'s Cucumber suites.
The compile gate runs no unit tests, integration tests, or coverage checks.

**Build files that belong to no module.** The root `pom.xml`, `.mvn/jvm.config` and
`project-config/eclipse-formatter.xml` use the same full-reactor compile gate.

**No-Maven changes.** A change with no Java files and no module content — documentation, `.pi/`
configuration, prompts — carries no Maven gate at all.

### Three gate sets: compile, test, and integration

Verification scope is not one set. Carrying the compile-gate definition into a test gate
silently converts that gate into a reactor-wide test run. The three names below distinguish
each scope.

**Compile-gate set** — the full reactor. Build it with `./mvnw package -DskipTests`
so every dependency and consumer compiles against the working tree.

**Test-gate set** — only the reactor modules containing changed files. This set bounds where
local tests are picked, not which whole module suites to run.
A developer machine runs only **related tests** within this set: unit tests covering changed
production code plus unit tests changed by the same work.
Use a nonempty `-Dtest` selector for these tests. Do not run whole module suites.
For coverage when a measured module has no related test, follow
`docs-internal/dev-workflow/coverage-verification.md` § The run.
Do not add upstream or downstream modules to the test-gate set.
This rule also excludes a downstream module whose tests exercise the changed behavior.
The pull request build owns those tests.

The continuous integration (CI) unit test pipeline runs the full disk-mode unit suite for
every pull request push with build-relevant changes, including drafts. It runs unit tests only
on Linux x86 with Java Development Kit (JDK) versions 21 and 25. These jobs use temporary
self-hosted Hetzner servers.
A new push cancels the older running pipeline for the same pull request.

The ready-for-review flip starts a new run, including the full unit suite.
It does not reuse draft results. A manual workflow run also runs the full unit suite.
Markdown-only changes skip the build. Integration tests follow the rules below.

Draft CI results provide information only. No end-of-track gate or closing-event re-run
waits for them or uses them instead of local verification.
Merging still requires a green pull request.

A developer machine never runs the full unit suite in disk mode. Disk mode means starting the
run with `-Dyoutrackdb.test.env=ci`. Local disk-mode runs use only the related tests.
Local verification relies on the pull request build for wider disk-mode coverage.

A developer machine never runs an integration test. Pull request integration tests wait until
the pull request is ready for review. The pipeline skips them for drafts or Markdown-only changes.
When the changed-file list is known, it also skips them if no reactor module has both a changed
`.java` file and integration test sources. The
exact marker `[no-it-tests]` skips them when it appears in the first line of the head commit
message on a same-repository pull request.
Fork pull requests cannot use the marker.

**Integration-gate set** — the integration test classes covering the subsystems touched by the
changed files. This set names classes, not modules, because module scope alone still runs the
whole module suite.

A changed or added integration test class always belongs to the integration-gate set before any
search runs.

The two searches below apply only to main source files inside a module with a package path.
Do not pass other changed files to them. Report each other path and its potential effect for an
orchestrator decision.

Other files include a build file such as `pom.xml`, anything under `.mvn/`, a Maven wrapper, a
workflow file, or a documentation file. A root build file can change behavior in every module.
No local integration subset is trustworthy for that case. The thread reports the situation for
pull request verification.

Derive the integration-gate set with two searches for each applicable file. Use this process
for storage, write-ahead log (WAL), index, Gremlin integration, transaction handling, and any
other subsystem.

Every module, including the copied TinkerPop modules, uses the same four integration source
patterns: `IT*.java`, `*IT.java`, `*ITCase.java`, and `*IntegrateTest.java`.
The copied unit runner excludes these names, and its integration runner includes them.
Both searches, CI selection, and failure-gate inference use this set.

First, search by package proximity. These commands search the same package in the same module:

```bash
changed='<module>/src/main/java/<package>/<Class>.java'
module=${changed%%/*}
package_path=${changed#*/src/main/java/}
package_path=${package_path%/*}
test_root="$module/src/test/java"
[ ! -d "$test_root/$package_path" ] ||
  find "$test_root/$package_path" -type f \( -name 'IT*.java' -o -name '*IT.java' \
    -o -name '*ITCase.java' -o -name '*IntegrateTest.java' \) -print | sort
```

If this returns nothing, remove one trailing segment with
`package_path=${package_path%/*}` and repeat the guarded `find` command.

Second, search integration test sources for references to the changed class's simple name:

```bash
simple_name=$(basename "$changed" .java)
[ ! -d "$test_root" ] ||
  grep -Rlw --include='IT*.java' --include='*IT.java' --include='*ITCase.java' \
    --include='*IntegrateTest.java' -- "$simple_name" "$test_root" | sort
```

Combine and deduplicate both result sets. Review each candidate and include every class that
exercises the changed behavior.

For example, use `FreeSpaceMap.java` as the changed file:

```bash
changed='core/src/main/java/com/jetbrains/youtrackdb/internal/core/storage/collection/v2/FreeSpaceMap.java'
```

The package search returns:

```text
core/src/test/java/com/jetbrains/youtrackdb/internal/core/storage/collection/v2/FreeSpaceMapTestIT.java
core/src/test/java/com/jetbrains/youtrackdb/internal/core/storage/collection/v2/LocalPaginatedCollectionV2TestIT.java
```

The reference search returns:

```text
core/src/test/java/com/jetbrains/youtrackdb/internal/core/storage/collection/v2/FreeSpaceMapTestIT.java
```

When both searches return nothing, report the commands and empty results. Do not run the full
suite. Do not silently assume that integration coverage is absent.

A build file inside a reactor module puts that module in the test-gate set.
A build file belonging to no module adds no module to the test-gate set.
For example, a root `pom.xml` change requires no module test run on a developer machine.
It relies on the pull request build for tests. Its compile-gate set stays the whole reactor.
Other changed files inside modules still select those modules for the test-gate set.

The reactor order describes the full-reactor compile-gate set.
Maven resolves this order from the dependency graph, not from the module order in the root
`pom.xml`:

> youtrackdb-parent → tinkerpop-parent → gremlin-shaded → gremlin-language → gremlin-core
> → gremlin-test → tinkergraph-gremlin → gremlin-util → test-commons → gremlin-annotations
> → gremlin-groovy → gremlin-socket-server → gremlin-driver → gremlin-server → gremlin-console
> → core → driver → server → tests → embedded → examples → console → docker-tests → jmh-ldbc
> → jmh-manual

The copied modules add upstream dependencies to the graph. Maven places `gremlin-core`
before `gremlin-annotations`, which supplies the processor for `gremlin-groovy`.
Read the current Reactor Build Order from Maven when checking build dependencies.
The compile gate builds all modules in that order. Reactor order does not select test-gate
modules. Select them from the changed-file paths.

### Workflow job time limits

The Linux x86 test job on a Hetzner server allows 540 minutes on a push and 360 minutes
on other events. Every other Hetzner job in the pull request workflow has a limit of at
most 480 minutes. Other jobs covered by the runner migration contract test have a limit
of at most 360 minutes.
The contract test accepts a positive integer or the form
`${{ github.event_name == 'push' && N || M }}` with positive integers for `N` and `M`.
It checks both branches against the job limit.
Each Linux x86 test job on a `develop` push has 540 minutes. Its unit and integration steps
have 220 and 290 minutes, respectively. The other steps share the remaining job time.
On other events, the job and the unit step each have a 360-minute limit.

### End-of-track gate

At the end of each code track's implementation, and **before** its agent code review, the
full verification runs:

1. **Related unit tests** from the test-gate set, green. Run tests covering changed production
   code plus tests changed by the same work, not whole module suites.
2. **Integration tests** run in the pull request pipeline for reactor modules with a changed
   `.java` file and integration test sources when the changed-file list is known. The skip rules
   above still apply. The pipeline can miss integration-gate classes in dependent modules.
   The Failsafe report gate requires each expected module to execute at least one non-skipped
   test. Individual skipped tests are allowed when that module also executes tests.
   The test failure gate lists failed tests in the job log and the job summary.

   A developer machine never runs an integration test.
   If the integration-gate set remains uncertain, record the searches and results in the thread report. The
   orchestrator then chooses the verification path.
3. **The coverage gate** over the changed lines, at the thresholds owned by
   `docs-internal/dev-workflow/coverage-verification.md` § Shared coverage rule. **Read
   `docs-internal/dev-workflow/coverage-verification.md` and follow it before producing the
   number.** A coverage result produced without that procedure is not a gate result and must
   not be reported as one: its report-set assertion is what separates a measured pass from a
   vacuous one, and nothing in this section can tell them apart.

The full integration suite is not a gate for any proved focus area. The full integration
test suite usually takes several hours. A developer machine never runs an integration test.

The integration-gate set above selects classes that cover changed behavior. The pull
request pipeline uses a different rule. It runs all integration tests in each reactor module
with both a changed `.java` file and integration test sources. It does not add dependent modules.

A Java path outside the reactor selects no module. Other file types do not start the pull request
integration job. If the changed-file list is unknown, the pull request runs the full suite.
Manual runs run the full integration suite.

After a build-relevant push to `develop`, the pull request workflow runs unit tests before
integration tests. The integration phase runs the integration tests of all modules.
Both phases run on Linux x86 with JDK 21 and 25 on Hetzner servers.
The nightly build starts only from `develop`, on the schedule or on a manual start.
It runs unit tests and integration tests on Linux x86, Linux Arm and Windows for both JDK versions.
The deploy job publishes after every test job passes. It fails without publishing if current
`develop` history lacks the tested commit.
A scheduled run skips tests if an earlier scheduled run passed for the same commit.
Every nightly test job uses disk storage.
The runner migration contract pins the nightly workflow bytes with `NIGHTLY_SOURCE_SHA256`.
On a step `uses:` line, the version token after the first `@` may change without updating the pin.
The token must be nonempty and contain only printable ASCII with no spaces.
The optional trailing ` # v...` version comment may also change without updating the pin.

The Maven Failsafe plugin runs integration tests in Java virtual machines (JVMs).
The Maven property `it.storage.callFsync` controls storage file synchronization (fsync) in
these JVMs. It defaults to `true`, so local builds keep fsync enabled.
The nightly Linux x86 jobs, pull request integration runs, `develop` push integration phase
and small-cache job pass `-Dit.storage.callFsync=false`. This flag only changes Failsafe
processes. The nightly Linux Arm and Windows jobs pass `-Dyoutrackdb.storage.callFsync=false`
to disable fsync by default for both unit tests and integration tests. The write-ahead log (WAL)
retention test enables fsync in its own database configuration. Production keeps fsync enabled
by default.

Integration tests do not run for a draft pull request or when every changed file is a Markdown
file. A merge queue orders approved pull requests for merging. A merge group temporarily
combines changes for GitHub to test before the queue writes them to the target branch.
A merge group runs the Linux x86 unit tests when it has build-relevant changes. It measures no
coverage and runs neither the coverage gate nor the test count gate. It does not rerun
integration tests because the pull request ran them for its changed modules.
Draft CI reports the full unit suite results while worker threads implement the change.

The exact lowercase marker `[no-it-tests]` skips integration tests when it appears in the first
line of the head commit message. The marker comparison respects letter case and works only for a
pull request from the same repository. Use it only when the change cannot affect integration
tests. It is a commit-subject marker, not a pull request title tag.

GitHub applies required fork approval before any workflow job starts. The repository setting
**Approval for running fork pull request workflows from contributors** has the current API value
`all_external_contributors`. Under this policy, GitHub checks the pull request author and the
actor who triggered the event.

An external contributor is not a repository member or owner and does not belong to the JetBrains
organisation. JetBrains organisation members are not external contributors. Their workflows from
personal forks do not wait for this approval.

Verify the value with this command:

```bash
gh api repos/JetBrains/youtrackdb/actions/permissions/fork-pr-contributor-approval
```

Changing that repository setting can remove the approval control. When approval is required, the
pull request page shows **Awaiting approval**. A maintainer with write access must approve the
workflow run. Every new push starts another workflow run, and GitHub evaluates approval for that
run.

The run conditions above apply after GitHub grants approval. Fork gate failures provide details
in the job log because fork workflows cannot write pull request comments.

Gating only at the track's closing event would have reviewers reviewing unverified code; gating
only before the review would let review-fix commits land unverified. Both holes are closed by
this pre-review placement plus the re-run rule below.

**This gate applies regardless of proved focus areas, including single-track changes.**

### Re-running the gate before the track's closing event

Every code track has a **closing event**. A multi-track change closes each code track at its
marker commit, with or without draft publishing. A single-track change with a draft pull request
closes at the ready-for-review flip. Without draft publishing, a single-track change closes at
final acceptance. This boundary gives each code track a local verification trigger.
Draft CI results do not satisfy or delay this gate.

The gate must be re-run before the closing event **unless every commit landed since the gate is
provably outcome-neutral — documentation or comments only.** It is an exclusion rule rather than
an allowlist of safe paths, so build-affecting non-source files (module POMs, `.mvn/jvm.config`,
formatter configuration) are covered by construction. If you cannot show that the only thing
that changed was prose, re-run.

### Deferred test authorship

A separate test track must land before review of the affected behavior. Test work cannot move
to a follow-up issue or pull request. The coverage gate has no bypass for that debt.

### Committing, and landing red

Supply the intended commit message when dispatching a commit task.

Never commit over a red result you actually observed. Landing red is the only exception.
It requires explicit user approval in the owning research log and delivery package.
Name the failing tests and the track that will fix them. The track may close over only that
named red result. Any other observed red result still blocks the commit.

### After the flip

Any post-flip commit that touches code runs the related tests from the test-gate set before
being pushed. CI runs the full unit suite on pull request pushes that build. This includes drafts.
The coverage and test count gates run only after both Linux x86 unit test legs succeed.
`CI Status` requires both gates to succeed and fails if either unit test leg fails. Integration tests also run on ready pull requests under the skip rules above.
The local end-of-track gate and closing-event re-run remain independent of draft CI results.

### CI build handling

After any push, the orchestrator does not wait for the CI build or check its status.
It starts no worker thread to do so.
This rule covers every CI build on draft pull requests, pull requests ready for review,
and later fix pushes.

The user tells the orchestrator when a CI build fails.
The orchestrator handles that report as a fix request under the existing rules.

All local gates stay unchanged.
Merging still requires a green pull request.
The user confirms that the pull request is green before merging.

### Encouraged, never required

Run the single closest test class mid-track when a proved focus area warrants it. This can
catch a failure early. No gate depends on it.
