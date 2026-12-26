# YTDB Issue Tracking

Follow these rules for issues in the [YouTrackDB project (`YTDB`)](https://youtrack.jetbrains.com/issues/YTDB)
in YouTrack.

For agent access to YouTrack, see
[YouTrack access for worker threads](machine-local-setup.md#youtrack-access-for-worker-threads).

## Create an issue

Set `Type` to exactly one of `Bug`, `Feature`, `Performance Problem`, `Task`, or `Security Problem`.
Set `Subsystem` at creation to `storage` for storage or `YQL` for the YouTrackDB Query Language.
Leave `Subsystem` empty unless the issue clearly belongs to one of those subsystems.

## Security issue visibility

When you first publish a `Security Problem` issue, set its visibility to the group
`jetbrains-team` only. Do not add any other group or user.
Agents use `youtrack_create_issue` with `permittedGroups: ["jetbrains-team"]`.
Agents must not publish a `Security Problem` issue from a draft.
The draft publication tool cannot set visibility. The issue update tool cannot change visibility.

The visibility setting does not list every reader. YouTrack always lets the reporter read the
issue. An account with both `Read Issue` and `Override Visibility Restrictions` for `YTDB` can
also read the issue.

Read the issue back after creation. Classify the visibility check as follows:

- **Confirmed:** The group list contains only `jetbrains-team` and the user list is empty.
- **Mismatch:** Both lists are available, but the setting differs from the confirmed setting.
- **Unknown:** You cannot read the issue or either list is unavailable.

On mismatch or unknown, do not report success. Do not create a second issue. Give the issue
identifier (ID) to someone who can correct the visibility. If you are an agent, give the issue ID
to the user.

## Link issues

Attach a sub-issue to its parent only with a `subtask of` link from the sub-issue to the parent.
If one issue must finish before another, you may link the earlier issue to the later issue with
`is required for`. Do not create any other link type directly.

## Start implementation

For each YTDB issue whose implementation starts, set its `State` to `In progress`.
Set the `State` of every ancestor of that issue to `In progress` too. An ancestor is any issue
you reach by following `subtask of` links from a sub-issue to its parent and continuing to each
parent.
Report any ancestor you cannot read or update. Do not claim the whole chain is `In progress`
if you cannot read or update an ancestor.

For agents, implementation starts immediately before the first worker thread changes a file of
the repository. A write under `slate-changes/` is not such a change. That folder holds the
private working records of Slate.

## Close ancestor issues

The orchestrator is the agent session that plans a change and delegates work to worker threads.
Apply this rule after you verify that the pull request for a sub-issue merged into `develop`.
Use [After the merge](../../.pi/npm/node_modules/ytdb-slate/docs/pr-publishing.md#after-the-merge)
in the pinned Slate package for that verification.

Complete this entire step before `slate_change close`. That includes any late goal checks
and their records. Count your own merged sub-issue as finished.

A resolved `State` is a value that YouTrack marks as resolved, such as `Fixed`, `Done`,
`Obsolete`, or `Duplicate`. A merge does not change the issue's `State`.

After a successful scheduled deploy, the nightly build can set an unresolved issue to `Fixed`.
The issue ID must appear in a first-parent commit title in the range the build processes.
For a merge commit in GitHub's default format, the build reads the first line of the commit body.
GitHub fills that line with the pull request title.
Check the actual `State`. Do not assume the nightly build updated it.

Start at the parent. Read every sub-issue of the ancestor. An ancestor qualifies only if every
sub-issue has a resolved `State` or you already counted it as finished in this step.
If another merged sub-issue has no resolved `State` and does not count as finished, leave its
parent open. Tell the user which sub-issue blocks closure.

The ancestor also needs a passed [goal check](track-development.md#check-parent-goals).
Run the check now if it did not run before final acceptance. If any goal remains unmet,
propose new sub-issues as the goal check requires. Close nothing from that ancestor upward.

Stop at the first ancestor that does not qualify. Count a qualifying ancestor as finished for
the next ancestor. Repeat these checks at that ancestor.

List the ancestors that qualify. Ask the user once to confirm their closure.

For each goal check you run after the merge, report the result directly to the user. Include
it in the message that asks for closure confirmation or proposes new sub-issues. If a read or
update failure stops this step, include every goal check result from this step in the failure
report. Record each result in the research log before `slate_change close`.
Do not reopen or resend the accepted change package.

After confirmation, a worker thread sets each confirmed ancestor's `State` to `Fixed` in order
from the parent. If you cannot read an ancestor or any of its sub-issues, or cannot update an
ancestor, stop. Report that ancestor to the user. Do not claim that the chain is closed.
