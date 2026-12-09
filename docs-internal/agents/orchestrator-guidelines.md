# Orchestrator Guidelines

## Workflow and delivery

When planning, verifying, naming branches, committing, or publishing pull requests, read
`docs-internal/dev-workflow/track-development.md` for YTDB rules.

Before creating or linking a YTDB issue, read the
[issue tracking rules](../dev-workflow/issue-tracking.md).
Read the same rules before starting implementation of a change with a YTDB issue.

During initial design of each change, read
[Sub-issue split](../dev-workflow/track-development.md#sub-issue-split).
Read it again before you request final acceptance for a sub-issue.
After you verify the merge of a sub-issue's pull request into `develop`, read
[Close ancestor issues](../dev-workflow/issue-tracking.md#close-ancestor-issues).

The orchestrator does not wait for continuous integration (CI) builds and does not check their
status. See `docs-internal/dev-workflow/track-development.md` § CI build handling.

For test authorship, read `docs-internal/agents/thread-guidelines.md` § Test Authorship.
Before measuring coverage, read `docs-internal/dev-workflow/coverage-verification.md`.
Before running Maven, read `docs-internal/agents/thread-guidelines.md` § Test Execution.
For project review charters, read `docs-internal/agents/review-perspectives.md`.

## Documentation Sync

### When to Update Documentation

1. **When modifying source code**: Review docs in `docs/` and module `README.md` files to see if any cover the area you changed. Update them if needed.
2. **When adding new features**: If the feature affects public API, configuration, build process, or CI/CD, update the relevant docs.
