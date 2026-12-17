#!/usr/bin/env python3
"""Check CI runner placement and test pipeline contracts."""

import argparse
from contextlib import contextmanager
import copy
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import shutil
import subprocess
import tempfile

import yaml

ROOT = Path(__file__).parents[2]
WORKFLOW_DIR = Path(".github/workflows")
X64 = "ubuntu-latest-8-cores-x64-public"
ARM = "ubuntu-24.04-8-cores-arm64-public"
WINDOWS = "windows-latest-8-cores-x64-public"
ALLOWED_RUNNERS = {X64, ARM, WINDOWS}
PIPELINE = "maven-pipeline.yml"
NIGHTLY = "maven-integration-tests-pipeline.yml"
PUSH_EVENT = "github.event_name == 'push'"
PUSH_TIMEOUT = "${{ " + PUSH_EVENT + " && 540 || 360 }}"
PUSH_LIMIT = re.compile(
    r"\$\{\{\s*" + re.escape(PUSH_EVENT) + r"\s*&&\s*([1-9][0-9]*)"
    r"\s*\|\|\s*([1-9][0-9]*)\s*\}\}",
)
UNIT_SUCCESS = "Record Push Unit Success"
UNIT_OUTPUTS = {
    f"unit-jdk-{java}": "${{ matrix.java == '" + java + "' && steps.unit-phase.outputs.passed || '' }}"
    for java in ("21", "25")
}
PUSH_IT_GUARD = "success() && " + PUSH_EVENT + " && github.ref == 'refs/heads/develop'"
PUSH_IT_GATE = "success() && steps.push-integration.outcome == 'success'"
PUSH_IT = "Run Push Integration Tests"
PUSH_GATE = "Gate Push Integration Test Results"
HETZNER = ["self-hosted", "type-cpx42", "image-x86-system-ubuntu-24.04", "in-nbg1-fsn1-hel1"]
HETZNER_JOBS = {"test-linux", "integration-tests", "test-small-cache-linux"}
COVERAGE_PROFILE = "${{ github.event_name != 'merge_group' && ',coverage' || '' }}"
UNIT_OPTIONS = (
    "-Dmaven.test.failure.ignore=true -Dyoutrackdb.test.env=ci "
    "-P docker-images${COVERAGE_PROFILE} -Ddocker.platforms=linux/amd64"
)
DATA_GUARD = "!cancelled() && github.event_name != 'merge_group' && matrix.java == '21' && "
PR_ONLY = "github.event_name == 'pull_request'"
DEVELOP_PUSH = (
    "github.event_name == 'push' && github.ref == 'refs/heads/develop' && "
    "needs.detect-changes.outputs.should_build == 'true'"
)
SAVE_COUNTS_IF = (
    "always() && !cancelled() && " + DEVELOP_PUSH + " && "
    "needs.test-linux.outputs.unit-jdk-21 == 'true' && "
    "needs.test-linux.outputs.unit-jdk-25 == 'true'"
)
MERGE_NEEDS = {"test-linux", "test-windows", "integration-arm-windows"}
MERGE_IF = (
    "success() && (github.event_name == 'schedule' || "
    "(github.event_name == 'workflow_dispatch' && inputs.merge_to_main))"
)
EVENT_SHA = "${{ github.sha }}"
NIGHTLY_CHECKOUTS = {
    **dict.fromkeys(MERGE_NEEDS | {"check-changes", "deploy", "update-youtrack"}, EVENT_SHA),
    "merge-to-main": "refs/heads/main",
}
REF_CHECK = "Require the develop branch"
MERGE_STEP = "Verify history and fast-forward main"
DEPLOY_CHECK = "Verify the tested commit is in develop"
PUBLISH = "Maven deploy"
ACTION_EXPRESSION = re.compile(r"\$\{\{\s*(.*?)\s*\}\}", re.DOTALL)
FETCH_DEVELOP = "git fetch --no-tags origin refs/heads/develop"
MAIN_IN_DEVELOP = "! git merge-base --is-ancestor HEAD FETCH_HEAD"
TESTED_IN_DEVELOP = '! git merge-base --is-ancestor "$TESTED_SHA" FETCH_HEAD'
MAIN_CONTAINS_TESTED = 'git merge-base --is-ancestor "$TESTED_SHA" HEAD'
MERGE_TESTED = 'git merge --ff-only "$TESTED_SHA"'
PUSH_TESTED = 'git push origin "$TESTED_SHA:refs/heads/main"'
NIGHTLY_TRIGGERS = {
    "schedule": [{"cron": "0 1 * * *"}],
    "workflow_dispatch": {
        "inputs": {
            "merge_to_main": {
                "description": "Move main to the tested commit after all tests pass.",
                "type": "boolean",
                "default": False,
            },
        },
    },
}
# PyYAML loads the unquoted workflow key "on" as True.
NIGHTLY_KEYS = {"name", True, "concurrency", "permissions", "jobs"}
# Review each job in full against the promotion rules before updating its digest.
NIGHTLY_JOB_DIGESTS = {
    "merge-to-main": "847e1ec969168744a2aed18b426deb5869c857c881f1afec348376a0d19f52f3",
    "deploy": "24030911e8089e1ad4667703b8f14eec4803d0d073f9c9ab35d76dd35b46758a",
}
NIGHTLY_SOURCE_SHA256 = "a91effdf1f2388b362f7bdedacb90dda9579cf04bed7ea609002b284a42ad69f"
NIGHTLY_SOURCE_CHANGED = "nightly workflow source changed: SHA-256"
NIGHTLY_USES_MISMATCH = "nightly workflow source uses lines do not match parsed steps in order"
# Printable ASCII without space after the first @ stays in the plain YAML scalar
# or causes a YAML parse error.
NIGHTLY_USES_LINE = re.compile(
    rb"( +(?:- )?uses: ([A-Za-z0-9_-][A-Za-z0-9_.-]*(?:/[A-Za-z0-9_.-]+)+)@)"
    rb"([!-~]+)(?: # v([0-9A-Za-z.-]+))?"
)
# The step pins give specific diagnostics for scripts and step order.
PINNED_PROMOTION_STEPS = yaml.safe_load(r"""
merge-to-main:
  - name: Mint GitHub App token
  - name: Checkout Source Code
  - name: Configure Git
    run: |
      git config user.name "github-actions[bot]"
      git config user.email "github-actions[bot]@users.noreply.github.com"
  - name: Verify history and fast-forward main
    shell: bash
    env:
      TESTED_SHA: ${{ github.sha }}
    run: |
      git fetch --no-tags origin refs/heads/develop

      if ! git merge-base --is-ancestor HEAD FETCH_HEAD; then
        echo "::error::Current develop history does not contain main."
        exit 1
      fi
      if ! git merge-base --is-ancestor "$TESTED_SHA" FETCH_HEAD; then
        echo "::error::Current develop history does not contain the tested commit."
        exit 1
      fi
      if git merge-base --is-ancestor "$TESTED_SHA" HEAD; then
        echo "Main already contains the tested commit. No update needed."
        exit 0
      fi

      git merge --ff-only "$TESTED_SHA"
      git push origin "$TESTED_SHA:refs/heads/main"
deploy:
  - name: Checkout Source Code
  - name: Set Short SHA and Timestamp
    id: vars
    run: |
      echo "sha_short=$(git rev-parse --short HEAD)" >> $GITHUB_OUTPUT
      echo "timestamp=$(date -u +'%Y%m%d.%H%M%S')" >> $GITHUB_OUTPUT
  - name: Set up JDK 21 settings
  - name: Verify the tested commit is in develop
    shell: bash
    env:
      TESTED_SHA: ${{ github.sha }}
    run: |
      git fetch --no-tags origin refs/heads/develop
      if ! git merge-base --is-ancestor "$TESTED_SHA" FETCH_HEAD; then
        echo "::error::Current develop history does not contain the tested commit."
        exit 1
      fi
  - name: Maven deploy
    run: |
      ./mvnw -s .github/workflows/settings.xml clean deploy -Dchangelist=-dev-SNAPSHOT -DskipTests -Dspotless.check.skip=true -B
      ./mvnw -s .github/workflows/settings.xml clean deploy -Dchangelist=-dev-SNAPSHOT -Dsha1=-${{ steps.vars.outputs.timestamp }}-${{ steps.vars.outputs.sha_short }} -DskipTests=true -Dspotless.check.skip=true -B
    env:
      MAVEN_USERNAME: ${{ secrets.MAVEN_CENTRAL_USERNAME }}
      MAVEN_PASSWORD: ${{ secrets.MAVEN_CENTRAL_TOKEN }}
      MAVEN_MIRROR_USERNAME: ${{ secrets.MAVEN_MIRROR_USERNAME }}
      MAVEN_MIRROR_PASSWORD: ${{ secrets.MAVEN_MIRROR_PASSWORD }}
  - name: Annotate deployed versions
""")
CI_NEEDS = ["detect-changes", "integration-tests", "test-linux", "coverage-gate", "test-count-gate"]
EXCLUDED_WORKFLOWS = {
    "jmh-alerter-tests.yml",
    "ldbc-jmh-compare.yml",
    "ldbc-jmh-nightly.yml",
}
BOUNDARY_PATHS = [
    ".github/workflows/jmh-alerter-tests.yml",
    ".github/workflows/ldbc-jmh-nightly.yml",
    ".github/workflows/maven-mirror",
    ".github/workflows/testflows-orchestrator.pkr.hcl",
    ".github/workflows/testflows-orchestrator",
]
RUNNER_REPLACEMENTS = {
    "ubuntu-latest": X64,
    "ubuntu-24.04-arm": ARM,
    "windows-latest": WINDOWS,
}
TEST_WORKFLOW = "runner-migration-contract-tests.yml"
DEPLOY_IF = "success()"
UPDATE_YOUTRACK_IF = (
    "success() && "
    "(github.event_name == 'push' || github.event_name == 'schedule') && "
    "needs.check-changes.outputs.last_success_sha != '' && "
    "needs.check-changes.outputs.last_success_sha != github.sha"
)


def assert_true(condition, message):
    if not condition:
        raise AssertionError(message)


def load_workflow(root, name):
    with (root / WORKFLOW_DIR / name).open() as stream:
        return yaml.safe_load(stream)


def active_workflows(root):
    workflows = root / WORKFLOW_DIR
    return sorted(
        path.name
        for pattern in ("*.yml", "*.yaml")
        for path in workflows.glob(pattern)
        if path.name not in EXCLUDED_WORKFLOWS
    )


def matrix_values(job, expression):
    prefix = "${{ matrix."
    assert_true(expression.startswith(prefix) and expression.endswith(" }}"),
                f"unsupported runs-on expression: {expression}")
    keys = expression[len(prefix):-3].split(".")
    matrix = job.get("strategy", {}).get("matrix", {})
    values = []
    if len(keys) == 1:
        direct = matrix.get(keys[0], [])
        if isinstance(direct, list):
            values.extend(direct)
        for entry in matrix.get("include", []):
            if keys[0] in entry:
                values.append(entry[keys[0]])
    else:
        entries = list(matrix.get(keys[0], []))
        entries.extend(entry[keys[0]] for entry in matrix.get("include", []) if keys[0] in entry)
        for value in entries:
            for key in keys[1:]:
                assert_true(isinstance(value, dict) and key in value,
                            f"cannot resolve nested runs-on expression: {expression}")
                value = value[key]
            values.append(value)
    assert_true(values, f"runs-on expression has no matrix values: {expression}")
    return values


def resolved_runners(job):
    runner = job["runs-on"]
    if isinstance(runner, str) and runner.startswith("${{"):
        return matrix_values(job, runner)
    return [runner]


def notification_step(job):
    return next(step for step in job["steps"] if "zulip" in step.get("uses", ""))


def named_step(job, name):
    steps = [step for step in job["steps"] if step.get("name") == name]
    assert_true(len(steps) == 1, f"expected one step named {name}")
    return steps[0]


def status_predicate(result):
    return (
        f'if [[ "${result}" != "success" \\\n'
        f'  && ( "$EVENT_NAME" == "pull_request" || "${result}" != "skipped" ) ]]; then'
    )


def check_shell_exit(command, env, expected, label):
    # These checks use shell builtins. Do not pass runner variables or search for commands.
    result = subprocess.run(
        [shutil.which("bash"), "--noprofile", "--norc", "-r", "-e", "-o", "pipefail", "-s"],
        input=command, text=True, env={"PATH": "", **env}, capture_output=True, timeout=5,
    )
    assert_true(result.returncode == expected,
                f"{label}: expected exit {expected}, got {result.returncode} for {env}.\n"
                f"Standard error:\n{result.stderr.rstrip() or '(empty)'}")


def check_status_decisions(command):
    success, skipped = "success", "skipped"
    for event, skip_reason in (
        ("pull_request", "draft"), ("merge_group", "merge-group"),
        ("push", "push"), ("workflow_dispatch", ""),
    ):
        defaults = dict(EVENT_NAME=event, DETECT_RESULT=success, SHOULD_BUILD="true",
                        RUN_INTEGRATION_TESTS="false" if skip_reason else "true",
                        INTEGRATION_SKIP_REASON=skip_reason,
                        INTEGRATION_RESULT=skipped if skip_reason else success,
                        LINUX_RESULT=success, COVERAGE_RESULT=success, TEST_COUNT_RESULT=success)
        cases = [(0, {})]
        for key in ("DETECT_RESULT", "LINUX_RESULT", "COVERAGE_RESULT", "TEST_COUNT_RESULT"):
            for result in ("failure", "cancelled", skipped):
                allowed = (event != "pull_request" and result == skipped
                           and key in ("COVERAGE_RESULT", "TEST_COUNT_RESULT"))
                cases.append((0 if allowed else 1, {key: result}))
        if event != "pull_request":
            cases.append((0, dict(COVERAGE_RESULT=skipped, TEST_COUNT_RESULT=skipped)))
        else:
            cases.append((0, dict(RUN_INTEGRATION_TESTS="true", INTEGRATION_RESULT=success)))
        if event in ("pull_request", "workflow_dispatch"):
            for result in (success, "failure", "cancelled", skipped):
                cases.append((int(result != success), dict(RUN_INTEGRATION_TESTS="true",
                                                           INTEGRATION_SKIP_REASON="",
                                                           INTEGRATION_RESULT=result)))
        for expected, changes in cases:
            check_shell_exit(command, defaults | changes, expected, "CI Status decision")

    no_build = defaults | dict(EVENT_NAME="pull_request", SHOULD_BUILD="false",
                               LINUX_RESULT=skipped, COVERAGE_RESULT=skipped, TEST_COUNT_RESULT=skipped)
    for reason in ("draft", "no-it-tests", "markdown-only", "no-java-changes",
                   "no-it-modules", "push", "merge-group", "unknown", ""):
        env = no_build | dict(RUN_INTEGRATION_TESTS="false",
                              INTEGRATION_RESULT=skipped, INTEGRATION_SKIP_REASON=reason)
        check_shell_exit(command, env, int(reason in ("unknown", "")), "CI Status decision")
    for decision, result, expected in (
        ("true", success, 0), ("true", skipped, 1), ("true", "failure", 1),
        ("true", "cancelled", 1), ("false", success, 1), ("false", "failure", 1),
        ("false", "cancelled", 1), ("", skipped, 1),
    ):
        env = no_build | dict(RUN_INTEGRATION_TESTS=decision, INTEGRATION_RESULT=result,
                              INTEGRATION_SKIP_REASON="markdown-only")
        check_shell_exit(command, env, expected, "CI Status decision")


def check_ci_status(job):
    status = named_step(job, "Check results")
    assert_true(job["needs"] == CI_NEEDS and job["if"] == "always()",
                "CI Status required dependencies or guard changed")
    assert_true("WINDOWS_RESULT" not in status["env"] and
                status["env"]["EVENT_NAME"] == "${{ github.event_name }}",
                "CI Status must use the event name without a Windows result")
    assert_true("if" not in status and not any(s.get("continue-on-error") for s in (job, status))
                and status.get("shell", "bash") == "bash",
                "CI Status Check results must run and fail the job on error")
    for key, source in {
        "DETECT_RESULT": "detect-changes.result",
        "SHOULD_BUILD": "detect-changes.outputs.should_build",
        "RUN_INTEGRATION_TESTS": "detect-changes.outputs.run_integration_tests",
        "INTEGRATION_SKIP_REASON": "detect-changes.outputs.integration_skip_reason",
        "INTEGRATION_RESULT": "integration-tests.result",
        "LINUX_RESULT": "test-linux.result",
        "COVERAGE_RESULT": "coverage-gate.result",
        "TEST_COUNT_RESULT": "test-count-gate.result",
    }.items():
        assert_true(status["env"].get(key) == "${{ needs." + source + " }}",
                    f"CI Status {key} must bind to needs.{source}")
    for result, label in (("COVERAGE_RESULT", "Coverage"), ("TEST_COUNT_RESULT", "Test count")):
        gate_check = (status_predicate(result) + "\n"
                      f'  echo "{label} gate did not succeed (result: ${result})"\n'
                      '  exit 1\nfi\n')
        assert_true(gate_check in status["run"],
                    f"CI Status must require {result} success for a pull request build")
    check_status_decisions(status["run"])


def check_artifact_readers(jobs, linux):
    readers = {}
    for job_name, artifact, label, path, condition, needs in (
        ("coverage-gate", "coverage-data", "Coverage Data", ".coverage/reports/", PR_ONLY, ["test-linux"]),
        ("test-count-gate", "test-counts", "Test Counts", "/tmp/test-counts.json", PR_ONLY, ["test-linux"]),
        ("save-test-counts", "test-counts", "Test Counts", "/tmp/test-counts.json",
         SAVE_COUNTS_IF, ["detect-changes", "test-linux"]),
    ):
        job = jobs[job_name]
        assert_true(job["if"] == condition and job["needs"] == needs
                    and not job.get("continue-on-error"),
                    f"{job_name} must run only when its artifact is produced")
        upload = named_step(linux, "Upload " + label)
        download = named_step(job, "Download " + label)
        assert_true(upload["with"]["name"] == download["with"]["name"] == artifact and
                    upload["with"]["path"] == path and upload["with"]["if-no-files-found"] == "error",
                    f"{job_name} must read the matching artifact")
        readers[job_name] = download
        assert_true(download.get("uses", "").startswith("actions/download-artifact@")
                    and "if" not in download and not download.get("continue-on-error"),
                    f"{job_name} must download {artifact} after successful unit tests")
        directory = ".coverage/reports" if artifact == "coverage-data" else "/tmp/test-counts"
        assert_true(download["with"] == {"name": artifact, "path": directory},
                    f"{job_name} must download {artifact} to {directory}")

    # A download without a literal name can also request a unit artifact.
    for job_name, job in jobs.items():
        for step in job.get("steps", []):
            if step.get("uses", "").startswith("actions/download-artifact@"):
                artifact = step.get("with", {}).get("name", "")
                if not artifact or "${{" in artifact or artifact in ("coverage-data", "test-counts"):
                    assert_true(step is readers.get(job_name),
                                f"{job_name} has an unchecked unit artifact download. Add the new "
                                "reader, its events, and its paths to the checked reader list in "
                                "runner-migration-contract-test.py.")

    for job_name, label, script, command_matches in (
        ("coverage-gate", "Coverage", "coverage-gate.py",
         lambda run: shlex.split(run) == [
             "python3", ".github/scripts/coverage-gate.py", "--line-threshold", "85",
             "--branch-threshold", "70", "--compare-branch",
             "origin/${{ github.event.pull_request.base.ref }}",
             "--coverage-dir", ".coverage/reports", "--output-md", "/tmp/coverage-gate.md",
         ]),
        ("test-count-gate", "Test Count", "test-count-gate.py",
         lambda run: " ".join(run.split()) ==
         "ARGS=( --baseline /tmp/test-counts-baseline.json "
         "--current /tmp/test-counts/test-counts.json --tolerance 5 "
         "--output-md /tmp/test-count-gate.md ) "
         'if [[ "${{ steps.bypass.outputs.skip }}" == "true" ]]; then '
         'ARGS+=(--skip) fi python3 .github/scripts/test-count-gate.py "${ARGS[@]}"'),
    ):
        job = jobs[job_name]
        gate = named_step(job, f"Run {label} Gate")
        enforce = named_step(job, f"Enforce {label} Gate")
        command = gate.get("run", "").replace("\\\n", " ")
        assert_true(gate.get("id") == "gate" and "if" not in gate
                    and gate.get("continue-on-error") is True
                    and command_matches(command),
                    f"{job_name} must run {script} on the downloaded data")
        assert_true(job["steps"].index(readers[job_name]) < job["steps"].index(gate)
                    < job["steps"].index(enforce)
                    and enforce.get("if") == "always() && steps.gate.outcome == 'failure'"
                    and not enforce.get("continue-on-error"),
                    f"{job_name} must fail the job when its gate fails")
        for head in ("repository", "fork"):
            check_shell_exit(enforce["run"], dict(EVENT_NAME="pull_request",
                             HEAD_REPOSITORY=head, CURRENT_REPOSITORY="repository"), 1,
                             f"{job_name} must fail the job when its gate fails")

    save = named_step(jobs["save-test-counts"], "Save to Git Notes")
    command = save.get("run", "").replace("\\\n", " ")
    assert_true(jobs["save-test-counts"]["steps"].index(readers["save-test-counts"])
                < jobs["save-test-counts"]["steps"].index(save)
                and re.search(r"^git notes --ref=test-counts add -f\s+"
                              r"-F /tmp/test-counts/test-counts\.json HEAD$", command, re.MULTILINE),
                "save-test-counts must save the downloaded counts")


def check_unit_pipeline(pipeline):
    jobs = pipeline["jobs"]
    linux = jobs["test-linux"]
    assert_true(linux["strategy"]["matrix"] ==
                {"arch": ["x86"], "java": ["21", "25"], "distribution": ["temurin"]},
                "unit matrix must contain only Linux x86 with Temurin 21 and 25")
    assert_true(HETZNER_JOBS <= jobs.keys(), "required Hetzner job missing")
    assert_true(linux["needs"] == ["detect-changes"] and
                linux["if"] == "needs.detect-changes.outputs.should_build == 'true'",
                "unit legs must run whenever the pipeline builds")
    assert_true(pipeline[True] == {
        "pull_request": {"types": ["opened", "synchronize", "reopened", "ready_for_review"]},
        "merge_group": {"types": ["checks_requested"]},
        "push": {"branches": ["develop"]}, "workflow_dispatch": None,
    }, "unit pipeline triggers changed")

    java = named_step(linux, "Set up JDK ${{ matrix.java }}")
    test = named_step(linux, "Run Unit Tests")
    assert_true(java.get("uses", "").startswith("actions/setup-java@")
                and java["with"].get("java-version") == "${{ matrix.java }}"
                and java["with"].get("distribution") == "${{ matrix.distribution }}"
                and java["with"].get("architecture") == "x64"
                and "if" not in java and not java.get("continue-on-error")
                and linux["steps"].index(java) < linux["steps"].index(test),
                "unit JDK setup must use the x64 matrix version and distribution")
    assert_true("if" not in test and not test.get("continue-on-error")
                and not linux.get("continue-on-error"),
                "Run Unit Tests must run whenever the unit job runs and fail on error")
    assert_true(test["env"].get("COVERAGE_PROFILE") == COVERAGE_PROFILE,
                "coverage profile must be active except in merge queue")
    assert_true(test.get("id") == "tests" and
                test["run"].strip() == "./mvnw $MAVEN_SETTINGS clean package -B " + UNIT_OPTIONS,
                "unit Maven command must use disk mode, Docker images and event coverage")
    gate = named_step(linux, "Gate Unit Test Results")
    assert_true(linux["steps"].index(test) < linux["steps"].index(gate)
                and gate.get("if") == "success()" and not gate.get("continue-on-error")
                and shlex.split(gate.get("run", "")) == [
                    "${{ steps.python.outputs.python-path }}", ".github/scripts/test-failure-gate.py",
                    "--root", "${{ github.workspace }}", "--require", "surefire",
                ], "Gate Unit Test Results must enforce Surefire reports after Maven succeeds")
    for name, producer in (("Upload Coverage Data", "tests"), ("Collect Test Counts", "tests"),
                           ("Upload Test Counts", "counts")):
        step = named_step(linux, name)
        assert_true(step.get("if") == DATA_GUARD + f"steps.{producer}.outcome == 'success'",
                    f"{name} must run on JDK 21 outside merge queue after its producer")
        producer_step = test if producer == "tests" else named_step(linux, "Collect Test Counts")
        assert_true(linux["steps"].index(producer_step) < linux["steps"].index(step),
                    f"{name} must follow its producer")
        assert_true(not step.get("continue-on-error"), f"{name} must fail on error")
        if name.startswith("Upload"):
            assert_true(step.get("uses", "").startswith("actions/upload-artifact@"),
                        f"{name} must use the upload-artifact action")
    counts = named_step(linux, "Collect Test Counts")
    assert_true(counts.get("id") == "counts" and counts["run"] ==
                "python3 .github/scripts/collect-test-counts.py --output /tmp/test-counts.json",
                "test count producer must write the uploaded file")

    check_push_integration(linux, test, gate)
    check_artifact_readers(jobs, linux)
    notification_tail = ("github.event_name == 'push' && "
                         "contains(fromJSON(vars.MAIN_BRANCHES), github.ref_name)")
    builds = "needs.detect-changes.outputs.should_build == 'true' && "
    for name, guard in (
        ("notify-failure", "failure() && " + builds + notification_tail),
        ("notify-fixed", "always() && " + builds
         + "!contains(needs.*.result, 'failure') && !contains(needs.*.result, 'cancelled') && "
         + notification_tail),
    ):
        assert_true(jobs[name]["needs"] == ["detect-changes", "test-linux"],
                    f"{name} dependencies changed")
        condition = jobs[name].get("if")
        assert_true(isinstance(condition, str) and " ".join(condition.split()) == guard,
                    f"{name} event or result guard changed")
    assert_true(notification_step(jobs["notify-fixed"]).get("if") ==
                "steps.previous_run.outputs.previous_conclusion == 'failure'",
                "notify-fixed must report recovery from a failed run")
    check_ci_status(jobs["ci-status"])


def check_push_integration(linux, unit, unit_gate):
    assert_true(linux.get("timeout-minutes") == PUSH_TIMEOUT,
                "test-linux must allow 540 minutes on pushes and 360 on other events")
    test = named_step(linux, PUSH_IT)
    gate = named_step(linux, PUSH_GATE)
    assert_true(test.get("if") == PUSH_IT_GUARD and not test.get("continue-on-error")
                and test.get("id") == "push-integration",
                "push integration tests must run only on successful develop pushes and fail on error")
    steps = linux["steps"]
    for name in (unit_gate["name"], "Upload Coverage Data", "Collect Test Counts", "Upload Test Counts"):
        assert_true(steps.index(named_step(linux, name)) < steps.index(test),
                    f"push integration tests must follow {name}")
    assert_true(test.get("run", "").strip() ==
                "./mvnw -s .github/workflows/settings.xml verify -B "
                "-Dmaven.test.failure.ignore=true -DskipUnitTests -Dyoutrackdb.test.env=ci "
                "-Dit.storage.callFsync=false -P ci-integration-tests",
                "push integration command must keep unit reports and run only Failsafe tests")
    assert_true(steps.index(test) < steps.index(gate) and gate.get("if") == PUSH_IT_GATE
                and not gate.get("continue-on-error")
                and shlex.split(gate.get("run", "")) == [
                    "${{ steps.python.outputs.python-path }}", ".github/scripts/test-failure-gate.py",
                    "--root", "${{ github.workspace }}", "--require", "failsafe",
                ], "push integration gate must require Failsafe reports after Maven succeeds")

    marker = named_step(linux, UNIT_SUCCESS)
    assert_true(steps.index(marker) + 1 == steps.index(test)
                and steps.index(marker) > steps.index(named_step(linux, "Upload Test Counts"))
                and marker.get("if") == PUSH_IT_GUARD and marker.get("id") == "unit-phase"
                and not marker.get("continue-on-error")
                and marker.get("run") == "printf 'passed=true\\n' >> \"$GITHUB_OUTPUT\"",
                "unit marker must record success immediately before push integration")
    assert_true(linux.get("outputs") == UNIT_OUTPUTS,
                "test-linux must expose a distinct unit success output for each JDK")
    assert_true(linux["strategy"].get("fail-fast") is False,
                "an integration failure must not cancel another unit phase")

    unit_limit = PUSH_LIMIT.fullmatch(str(unit.get("timeout-minutes", "")))
    assert_true(unit_limit is not None and unit_limit[2] == "360",
                "unit Maven step needs a push limit and a 360-minute fallback")
    integration_limit = test.get("timeout-minutes")
    assert_true(type(integration_limit) is int and integration_limit > 0,
                "push integration Maven step needs a positive limit")
    job_limit = int(PUSH_LIMIT.fullmatch(linux["timeout-minutes"])[1])
    assert_true(int(unit_limit[1]) + integration_limit + 30 <= job_limit,
                "push Maven limits must leave at least 30 minutes in the job")
    assert_true(all("timeout-minutes" not in step for step in steps
                    if step is not unit and step is not test),
                "only Maven steps may set a timeout in test-linux")


def check_job_timeout(job, cap, label):
    timeout = job.get("timeout-minutes", 360)
    if isinstance(timeout, str):
        # Accept only a numeric conditional with known outcomes. Reject unknown expressions.
        match = PUSH_LIMIT.fullmatch(timeout)
        assert_true(match is not None, f"unsupported job timeout expression: {label}")
        limits = tuple(map(int, match.groups()))
    else:
        assert_true(type(timeout) is int and timeout > 0, f"invalid job timeout: {label}")
        limits = (timeout,)
    assert_true(max(limits) <= cap, f"job timeout exceeds {cap} minutes: {label}")


def checkout_steps(job):
    return [step for step in job["steps"] if step.get("uses", "").startswith("actions/checkout@")]


def check_nightly_promotion(jobs):
    for name, job in jobs.items():
        checkouts = checkout_steps(job)
        refs = [step.get("with", {}).get("ref") for step in checkouts]
        expected = [NIGHTLY_CHECKOUTS[name]] if name in NIGHTLY_CHECKOUTS else []
        assert_true(refs == expected, f"nightly checkout reference changed: {name}")
        assert_true(all("if" not in step for step in checkouts),
                    f"nightly checkout must have no condition: {name}")

    check_changes = jobs["check-changes"]
    assert_true("if" not in check_changes, "nightly check-changes job must have no condition")
    first = check_changes["steps"][0]
    assert_true(first.get("name") == REF_CHECK and "if" not in first
                and not first.get("continue-on-error"),
                "nightly ref check must run first and fail the job on error")
    for event in ("schedule", "workflow_dispatch"):
        for ref in ("refs/heads/develop", "refs/heads/topic", "refs/heads/Develop",
                    "refs/tags/develop"):
            check_shell_exit(first["run"], {"GITHUB_REF": ref, "GITHUB_EVENT_NAME": event},
                             0 if ref == "refs/heads/develop" else 1, "nightly ref check")

    assert_true(check_changes.get("outputs", {}).get("last_success_sha")
                == "${{ steps.check.outputs.last_success_sha }}",
                "nightly last_success_sha job output must come from the check step")
    update = named_step(jobs["update-youtrack"], "Mark fixed issues in YouTrack")
    assert_true(update.get("env", {}).get("TO_SHA") == EVENT_SHA,
                "nightly YouTrack TO_SHA must use the tested commit")
    assert_true(update.get("env", {}).get("FROM_SHA")
                == "${{ needs.check-changes.outputs.last_success_sha }}",
                "nightly YouTrack FROM_SHA must use the last successful commit")

    deploy = jobs["deploy"]
    verification = named_step(deploy, DEPLOY_CHECK)
    assert_true(deploy["steps"].index(verification) + 1
                == deploy["steps"].index(named_step(deploy, PUBLISH)),
                "nightly deploy must verify develop history immediately before publishing")
    for name, step in (("merge", named_step(jobs["merge-to-main"], MERGE_STEP)),
                       ("deploy", verification)):
        assert_true("if" not in step and not step.get("continue-on-error")
                    and step.get("shell") == "bash"
                    and step.get("env", {}).get("TESTED_SHA") == EVENT_SHA,
                    f"nightly {name} must run unconditionally in Bash with the tested SHA "
                    "and fail on error")
    check_nightly_git(named_step(jobs["merge-to-main"], MERGE_STEP)["run"], "merge")
    check_nightly_git(verification["run"], "deploy")
    check_nightly_deploy_commit(deploy)
    check_nightly_step_pins(jobs)


def normalize_run(run):
    return "\n".join(line.rstrip() for line in run.split("\n")).strip("\n")


def check_nightly_step_pins(jobs):
    advice = ("Review the edit against the promotion rules and update the pinned text "
              "in runner-migration-contract-test.py in the same change.")
    for job, expected_steps in PINNED_PROMOTION_STEPS.items():
        actual_steps = jobs[job]["steps"]
        assert_true([step.get("name") for step in actual_steps]
                    == [step["name"] for step in expected_steps],
                    f"nightly {job} pinned step order changed. {advice}")
        for actual, expected in zip(actual_steps, expected_steps):
            if "run" in expected:
                run = actual.get("run")
                assert_true(isinstance(run, str)
                            and dict(actual, run=normalize_run(run))
                            == dict(expected, run=normalize_run(expected["run"])),
                            f"nightly {job} pinned step changed: {expected['name']}. {advice}")


def canonical_promotion_job(job):
    canonical = copy.deepcopy(job)
    for step in canonical["steps"]:
        if isinstance(step.get("uses"), str):
            step["uses"] = step["uses"].split("@", 1)[0]
        if isinstance(step.get("run"), str):
            step["run"] = normalize_run(step["run"])
    return canonical


def check_nightly_job_pins(jobs):
    for name, expected in NIGHTLY_JOB_DIGESTS.items():
        job = jobs[name]
        serialized = json.dumps(canonical_promotion_job(job), sort_keys=True)
        digest = hashlib.sha256(serialized.encode("utf-8")).hexdigest()
        # A version bump may change the ref but must not remove it.
        assert_true(digest == expected and all(
            "uses" not in step or step["uses"].partition("@")[2] for step in job["steps"]
        ), f"nightly {name} pinned job changed: SHA-256 {digest}. "
           "Review the edit against the promotion rules and update the digest constant "
           "in runner-migration-contract-test.py in the same change.")


def canonical_nightly_source(raw):
    # Split only on LF so every byte outside version slots survives the join.
    lines = raw.split(b"\n")
    identities = []
    for index, line in enumerate(lines):
        match = NIGHTLY_USES_LINE.fullmatch(line)
        if match:
            lines[index] = match[1]
            identities.append(match[2])
    return b"\n".join(lines), identities


def check_nightly_source_pin(raw, jobs):
    canonical, identities = canonical_nightly_source(raw)
    # A matching line inside a block scalar is not a step.
    parsed_identities = []
    for job in jobs.values():
        for step in job.get("steps", []):
            if "uses" in step:
                action = step["uses"]
                assert_true(isinstance(action, str), NIGHTLY_USES_MISMATCH)
                parsed_identities.append(action.partition("@")[0].encode("utf-8"))
    assert_true(identities == parsed_identities, NIGHTLY_USES_MISMATCH)

    digest = hashlib.sha256(canonical).hexdigest()
    assert_true(digest == NIGHTLY_SOURCE_SHA256,
                f"{NIGHTLY_SOURCE_CHANGED} {digest}. "
                f"Review the diff of {NIGHTLY} and then update NIGHTLY_SOURCE_SHA256 "
                "in runner-migration-contract-test.py.")


@contextmanager
def nightly_git_fixture():
    with tempfile.TemporaryDirectory() as directory:
        root = Path(directory)
        local, remote = root / "local", root / "remote.git"
        env = {"PATH": os.environ.get("PATH", os.defpath),
               "HOME": directory, "GIT_CONFIG_NOSYSTEM": "1", "LC_ALL": "C"}

        def git(repo, *args):
            result = subprocess.run(["git", "-C", str(repo), *args], env=env,
                                    capture_output=True, text=True, check=True, timeout=15)
            return result.stdout.strip()

        def commit(parent, name):
            git(local, "checkout", "-q", "--detach", parent)
            git(local, "commit", "-q", "--allow-empty", "-m", name)
            return git(local, "rev-parse", "HEAD")

        git(root, "init", "-q", "--initial-branch=main", str(local))
        git(root, "init", "-q", "--bare", "--initial-branch=main", str(remote))
        git(local, "config", "user.name", "Contract Test")
        git(local, "config", "user.email", "contract@example.invalid")
        git(local, "remote", "add", "origin", str(remote))
        git(local, "commit", "-q", "--allow-empty", "-m", "base")
        base = git(local, "rev-parse", "HEAD")
        tested = commit(base, "tested")
        newer = commit(tested, "newer develop")
        other = commit(base, "other history")
        git(local, "merge", "-q", "--no-ff", "-m", "join histories", newer)
        joined = git(local, "rev-parse", "HEAD")
        env["TESTED_SHA"] = tested
        yield git, local, remote, env, commit, (base, tested, newer, other, joined)


def run_nightly_step(run, local, env):
    return subprocess.run(["bash", "--noprofile", "--norc", "-eo", "pipefail", "-c", run],
                          cwd=local, env=env, capture_output=True, text=True, timeout=15)


def check_nightly_git(run, job, *, show_cases=False):
    with nightly_git_fixture() as (git, local, remote, env, commit, history):
        base, tested, newer, other, joined = history

        def exercise(case, main, develop, expected_main, *, reject=False,
                     error="", live_main=None, unchanged_head=False, tag=None, release=None):
            refs = [f"{live_main or main}:refs/heads/main", f"{develop or ''}:refs/heads/develop"]
            if tag is not None:
                refs.append(f"{tag}:refs/tags/develop")
            if release is not None:
                refs.append(f"{release}:refs/heads/release")
            git(local, "push", "-q", "--force", "origin", *refs)
            # Seed stale history with the opposite answer to the tested ancestry check.
            stale = other if develop in (tested, newer, joined) else newer
            git(local, "update-ref", "refs/remotes/origin/develop", stale)
            (local / ".git/FETCH_HEAD").write_text(f"{stale}\t\tstale develop\n")
            if job == "merge":
                git(local, "checkout", "-q", "-B", "main", main)
            else:
                git(local, "checkout", "-q", "--detach", tested)
            result = run_nightly_step(run, local, env)
            prefix = f"nightly {job}, {case}"
            assert_true(git(remote, "rev-parse", "refs/heads/main") == expected_main,
                        f"{prefix}: unexpected remote main")
            assert_true((result.returncode != 0 if reject else result.returncode == 0),
                        f"{prefix}: expected {'failure' if reject else 'success'}, "
                        f"got exit {result.returncode}\n{result.stdout}{result.stderr}")
            assert_true(not error or error in result.stdout + result.stderr,
                        f"{prefix}: missing refusal: {error}")
            if job == "deploy" or not reject or unchanged_head:
                expected_head = tested if job == "deploy" else main if reject else expected_main
                assert_true(git(local, "rev-parse", "HEAD") == expected_head,
                            f"{prefix}: unexpected local HEAD")
            if show_cases:
                print(f"{prefix}: passed (exit {result.returncode})")

        if job == "merge":
            exercise("main behind tested SHA", base, newer, tested)
            exercise("main behind tested SHA at develop tip", base, tested, tested)
            exercise("main equals tested SHA", tested, newer, tested)
            exercise("main ahead of tested SHA", newer, newer, newer)
            exercise("main outside develop", other, newer, other, reject=True,
                     error="Current develop history does not contain main.")
            exercise("tested SHA outside develop", base, other, base, reject=True)
            exercise("main equals excluded tested SHA", tested, other, tested, reject=True)
            diverged = commit(tested, "main diverged after tested commit")
            exercise("main contains tested SHA but diverged from develop", diverged, newer,
                     diverged, reject=True, error="Current develop history does not contain main.")
            exercise("main and tested SHA diverged within develop", other, joined, other,
                     reject=True, unchanged_head=True)
            exercise("remote main advanced after checkout", base, newer, other,
                     reject=True, live_main=other)
        else:
            exercise("tested SHA in develop", base, newer, base)
            exercise("tested SHA outside develop", base, other, base, reject=True)
        exercise("develop exists only as a tag", base, None, base, reject=True, tag=newer)
        exercise("develop branch excludes tested SHA despite matching tag", base, other, base,
                 reject=True, tag=newer)
        exercise("develop branch missing with release and develop tag", base, None, base,
                 reject=True, tag=newer, release=newer)


def check_nightly_deploy_commit(deploy, *, show_cases=False):
    steps = deploy["steps"]
    checkout_index = steps.index(checkout_steps(deploy)[0])
    publish_index = steps.index(named_step(deploy, PUBLISH))
    with nightly_git_fixture() as (git, local, _remote, env, _commit, history):
        base, tested, newer, *_ = history
        git(local, "push", "-q", "origin",
            f"{base}:refs/heads/main", f"{newer}:refs/heads/develop")
        git(local, "checkout", "-q", "--detach", tested)
        calls = local.parent / "maven-commits"
        env.update(GITHUB_OUTPUT=str(local.parent / "github-output"), MAVEN_COMMITS=str(calls))
        Path(env["GITHUB_OUTPUT"]).touch()
        wrapper = local / "mvnw"
        wrapper.write_text('#!/bin/sh\ngit rev-parse HEAD >> "$MAVEN_COMMITS"\n')
        wrapper.chmod(0o755)

        # Each step gets its own shell. Git and file changes survive between steps.
        for step in steps[checkout_index + 1:publish_index + 1]:
            if "run" not in step or "uses" in step:
                continue
            run = ACTION_EXPRESSION.sub(
                lambda match: tested if match[1] == "github.sha" else "dummy", step["run"])
            result = run_nightly_step(run, local, env)
            assert_true(result.returncode == 0,
                        f"nightly deploy replay: {step.get('name')} exited {result.returncode}\n"
                        f"{result.stdout}{result.stderr}")
        built = calls.read_text().splitlines() if calls.exists() else []
        assert_true(built, "nightly deploy replay: Maven did not run")
        for index, sha in enumerate(built, 1):
            assert_true(sha == tested,
                        f"nightly deploy replay: Maven call {index} "
                        "did not build the tested commit")
        if show_cases:
            print(f"nightly deploy replay: all {len(built)} Maven calls built the tested commit")


def check_normal(root=ROOT):
    workflows = root / WORKFLOW_DIR
    assert_true(not (workflows / "ci-failure-fix-agent.yml").exists(),
                "repair workflow remains")
    active_text = "\n".join((workflows / name).read_text() for name in active_workflows(root))
    for forbidden in ("ci-failure-fix-agent.yml", "Dispatch CI Fix Agent", "macos-latest"):
        assert_true(forbidden not in active_text, f"active reference remains: {forbidden}")

    for name in active_workflows(root):
        document = load_workflow(root, name)
        if name == PIPELINE:
            assert_true("test-windows" not in document["jobs"], "Windows job in the unit pipeline")
        for job_name, job in document.get("jobs", {}).items():
            required_runner = name == PIPELINE and job_name in HETZNER_JOBS
            if required_runner:
                assert_true("uses" not in job and "runs-on" in job,
                            f"{job_name} must be an ordinary job with exact Hetzner labels")
            if "uses" in job:
                assert_true("runs-on" not in job,
                            f"reusable workflow caller declares runs-on: {name}:{job_name}")
                continue
            assert_true("runs-on" in job, f"job has no runs-on: {name}:{job_name}")
            if required_runner:
                runners = job["runs-on"]
                assert_true(not isinstance(runners, list) or not any(
                    str(label).lower().startswith("volume-") for label in runners
                ), f"persistent volume requested by {job_name}")
                assert_true(isinstance(runners, list) and sorted(map(str, runners)) == sorted(HETZNER),
                            f"exact Hetzner labels required for {job_name}")
            else:
                for runner in resolved_runners(job):
                    assert_true(isinstance(runner, str) and runner in ALLOWED_RUNNERS,
                                f"unapproved runner in {name}:{job_name}: {runner}")
                    assert_true(name != PIPELINE or runner == X64,
                                f"{name}:{job_name} must use the hosted Linux x64 runner")
            if name == PIPELINE and job_name == "test-linux":
                timeout_cap = 540
            elif required_runner:
                timeout_cap = 480
            else:
                timeout_cap = 360
            check_job_timeout(job, timeout_cap, f"{name}:{job_name}")

    pipeline = load_workflow(root, PIPELINE)
    check_unit_pipeline(pipeline)
    integration = load_workflow(root, NIGHTLY)
    triggers = integration[True]
    assert_true(set(triggers) == {"workflow_dispatch", "schedule"}
                and triggers["schedule"] == [{"cron": "0 1 * * *"}],
                "nightly workflow must run only on schedule or manual start")
    inputs = (triggers["workflow_dispatch"] or {}).get("inputs", {})
    option = inputs.get("merge_to_main", {})
    assert_true(option.get("type") == "boolean" and option.get("default") is False,
                "nightly merge option must be boolean and off by default")
    merge = integration["jobs"]["merge-to-main"]
    assert_true(set(merge.get("needs", [])) == MERGE_NEEDS,
                "nightly merge must wait for all three test jobs")
    assert_true(" ".join(merge.get("if", "").split()) == MERGE_IF,
                "nightly merge requires success and a schedule or an opted-in manual run")
    assert_true(integration["permissions"]["actions"] == "read",
                "integration actions read permission missing")
    check_run = next(
        step["run"] for step in integration["jobs"]["check-changes"]["steps"]
        if step.get("id") == "check"
    )
    for event in ("push", "schedule"):
        assert_true(check_run.count(f"--event {event}") == 1,
                    f"last success lookup must filter {event} on the server")
    for flag in ("--branch develop", "--status success", "--limit 1",
                 "--json headSha,createdAt"):
        assert_true(check_run.count(flag) == 2,
                    f"last success lookup must use {flag} for both events")
    assert_true(check_run.count('--workflow "Java CI/CD Integration Tests Pipeline"') == 2,
                "last success lookup must use this workflow for both events")
    assert_true("sort_by(.createdAt) | last | .headSha // \"\"" in check_run,
                "last success lookup must select the latest run and allow an empty history")
    assert_true(check_run.index('if [[ "${{ github.event_name }}" == "workflow_dispatch" ]]')
                < check_run.index("--event push"),
                "manual dispatch must force a run before last success lookup")
    assert_true(integration["jobs"]["deploy"]["if"] == DEPLOY_IF,
                "deploy must run after successful tests on every trigger")
    check_nightly_promotion(integration["jobs"])
    update_if = " ".join(integration["jobs"]["update-youtrack"]["if"].split())
    assert_true(update_if == UPDATE_YOUTRACK_IF,
                "YouTrack updates require a successful push or schedule and a nonempty range")
    small_cache = pipeline["jobs"]["test-small-cache-linux"]
    assert_true(small_cache["permissions"] == {"contents": "read", "checks": "write"},
                "small-cache check publication permissions changed")
    small_cache_command = next(
        step["run"] for step in small_cache["steps"]
        if step.get("name") == "Run Small Cache Integration Tests"
    )
    assert_true("small-cache-it" in small_cache_command,
                "small-cache Maven profile was removed")
    small_cache_notice = next(
        step for step in small_cache["steps"]
        if step.get("name") == "Send Zulip notification on failure"
    )
    assert_true(small_cache_notice.get("if") == "failure()",
                "small-cache failure guard changed")

    for document in (pipeline, integration):
        job = document["jobs"]["notify-failure"]
        assert_true(job.get("permissions") == {},
                    "notification job must not inherit workflow token permissions")
        notification = notification_step(job)
        content = notification["with"]["content"]
        assert_true("View Run Logs" in content, "failure notification lacks run link")
        assert_true("Manual investigation" in content, "manual repair message missing")
        assert_true(notification["with"]["to"] == "ytdb", "notification stream changed")
        assert_true(notification["with"]["topic"] == "ci status",
                    "notification topic changed")

    contract_workflow = load_workflow(root, TEST_WORKFLOW)
    test_steps = contract_workflow["jobs"]["contract-tests"]["steps"]
    commands = "\n".join(str(step.get("run", "")) for step in test_steps)
    assert_true("runner-migration-contract-test.py --self-test" in commands,
                "normal CI does not run contract tests and negative controls")

    assert_true(triggers == NIGHTLY_TRIGGERS, "nightly trigger mapping changed")
    assert_true(set(integration) == NIGHTLY_KEYS, "nightly top-level keys changed")
    check_nightly_job_pins(integration["jobs"])
    check_nightly_source_pin((root / WORKFLOW_DIR / NIGHTLY).read_bytes(), integration["jobs"])


def git_output(root, *args):
    return subprocess.check_output(["git", "-C", str(root), *args])


def baseline_workflow(root, base, name):
    return yaml.safe_load(git_output(root, "show", f"{base}:{WORKFLOW_DIR / name}"))


def normalize_runners(value):
    if isinstance(value, dict):
        return {key: normalize_runners(item) for key, item in value.items()}
    if isinstance(value, list):
        if "self-hosted" in value:
            return X64
        return [normalize_runners(item) for item in value]
    return RUNNER_REPLACEMENTS.get(value, value)


def command_map(document):
    commands = {}
    for job_name, job in document.get("jobs", {}).items():
        if job_name == "test-macos":
            continue
        for index, step in enumerate(job.get("steps", [])):
            if step.get("name") == "Dispatch CI Fix Agent" or "run" not in step:
                continue
            key = (job_name, step.get("name", f"step-{index}"))
            commands[key] = step["run"]
    return commands


def remove_macos_status_handling(step):
    result = copy.deepcopy(step)
    result["env"].pop("MACOS_RESULT")
    macos_block = (
        "# macOS is non-blocking during soak period: we wait for it\n"
        "# (it's in needs:) and log its result, but do not fail\n"
        "# ci-status on a macOS-only regression. The notify-failure\n"
        "# job observes test-macos separately and still alerts.\n"
        'echo "macOS result (non-blocking during soak): $MACOS_RESULT"\n'
    )
    assert_true(result["run"].count(macos_block) == 1,
                "baseline macOS status block is missing or ambiguous")
    result["run"] = result["run"].replace(macos_block, "")
    return result


def assert_boundary_unchanged(root, base, paths=BOUNDARY_PATHS):
    result = subprocess.run(
        ["git", "-C", str(root), "diff", "--quiet", base, "--", *paths],
        check=False,
    )
    assert_true(result.returncode == 0,
                "benchmark or shared provisioning boundary changed from explicit base")
    untracked = git_output(
        root, "ls-files", "--others", "--exclude-standard", "--", *paths
    ).decode().strip()
    assert_true(not untracked,
                f"untracked benchmark or shared provisioning file remains: {untracked}")


UNIT_BASELINE_INCLUDES = {
    "x86": dict(arch="x86", runs_on=X64, java_arch="x64", docker_platform="linux/amd64",
                mvn_opts=UNIT_OPTIONS.replace("${COVERAGE_PROFILE}", ",coverage")),
    "arm": dict(arch="arm", runs_on=ARM, java_arch="aarch64", docker_platform="linux/arm64/v8",
                mvn_opts="-Dmaven.test.failure.ignore=true -P docker-images "
                         "-Ddocker.platforms=linux/arm64/v8"),
}


def migrate_unit_pipeline(document):
    """Apply the approved unit pipeline changes to a pre-track baseline."""
    jobs = document["jobs"]
    linux = jobs["test-linux"]
    matrix = linux["strategy"]["matrix"]
    includes = matrix.get("include")
    # Validate the entries before dropping them from the comparison.
    assert_true(isinstance(includes, list) and len(includes) == len(UNIT_BASELINE_INCLUDES)
                and all(isinstance(entry, dict) and entry.get("arch") in ("x86", "arm")
                        for entry in includes)
                and {entry.get("arch"): normalize_runners(entry) for entry in includes}
                == UNIT_BASELINE_INCLUDES,
                "unexpected unit baseline matrix include entries")
    x86 = next(entry for entry in matrix.pop("include") if entry["arch"] == "x86")
    del jobs["test-windows"]
    for job_name in ("ci-status", "save-test-counts", "notify-failure", "notify-fixed"):
        jobs[job_name]["needs"].remove("test-windows")

    matrix["arch"].remove("arm")
    named_step(linux, "Set up JDK ${{ matrix.java }}")["with"]["architecture"] = x86["java_arch"]
    test = named_step(linux, "Run Unit Tests")
    options = x86["mvn_opts"].replace("docker-images,coverage", "docker-images${COVERAGE_PROFILE}")
    test["run"] = test["run"].replace("${{ matrix.mvn_opts }}", options)
    test["env"]["COVERAGE_PROFILE"] = COVERAGE_PROFILE
    named_step(linux, "Collect Test Counts")["id"] = "counts"
    for name, source in (("Upload Coverage Data", "tests"), ("Collect Test Counts", "tests"),
                         ("Upload Test Counts", "counts")):
        named_step(linux, name)["if"] = DATA_GUARD + f"steps.{source}.outcome == 'success'"

    status = named_step(jobs["ci-status"], "Check results")
    del status["env"]["WINDOWS_RESULT"]
    status["env"]["EVENT_NAME"] = "${{ github.event_name }}"
    before = (
        'if [[ "$LINUX_RESULT" != "success" ]] || \\\n'
        '   [[ "$WINDOWS_RESULT" != "success" ]]; then\n'
        '  echo "Not all required jobs succeeded" \\\n'
        '    "(linux=$LINUX_RESULT, windows=$WINDOWS_RESULT)"'
    )
    status["run"] = status["run"].replace(before,
        'if [[ "$LINUX_RESULT" != "success" ]]; then\n'
        '  echo "Linux unit tests did not succeed (result: $LINUX_RESULT)"')
    status["run"] = status["run"].replace(
        '# coverage-gate and test-count-gate only run on PRs;\n'
        '# on push events their result is "skipped", which is acceptable.',
        "# A pull request build requires both gates to succeed.")
    for result in ("COVERAGE_RESULT", "TEST_COUNT_RESULT"):
        status["run"] = status["run"].replace(
            f'if [[ "${result}" != "success" && "${result}" != "skipped" ]]; then',
            status_predicate(result))


def migrate_expected_document(old, new, name):
    expected = copy.deepcopy(old)
    if name == "maven-pipeline.yml" and "test-macos" in expected["jobs"]:
        # Older baselines need the migration transform; newer ones already have it.
        del expected["jobs"]["test-macos"]
        for job_name in ("ci-status", "notify-failure"):
            needs = expected["jobs"][job_name]["needs"]
            expected["jobs"][job_name]["needs"] = [
                dependency for dependency in needs if dependency != "test-macos"
            ]
        old_status = expected["jobs"]["ci-status"]["steps"]
        status_index = next(
            i for i, step in enumerate(old_status) if step.get("name") == "Check results"
        )
        old_status[status_index] = remove_macos_status_handling(old_status[status_index])
        permissions = expected["jobs"]["test-small-cache-linux"]["permissions"]
        permissions.pop("actions")
    if name == "maven-integration-tests-pipeline.yml":
        expected["permissions"]["actions"] = "read"
        # This track changes the lookup command and two guards, not runner migration.
        # check_normal pins their lasting contract, including both event filters.
        old_check = next(
            step for step in expected["jobs"]["check-changes"]["steps"]
            if step.get("id") == "check"
        )
        new_check = next(
            step for step in new["jobs"]["check-changes"]["steps"]
            if step.get("id") == "check"
        )
        old_check["run"] = new_check["run"]
        expected["jobs"]["deploy"]["if"] = DEPLOY_IF
        expected["jobs"]["update-youtrack"]["if"] = new["jobs"]["update-youtrack"]["if"]

    if name == PIPELINE and "test-windows" in expected["jobs"]:
        migrate_unit_pipeline(expected)

    for job_name, job in expected.get("jobs", {}).items():
        runner = job.get("runs-on")
        if name == PIPELINE and job_name in HETZNER_JOBS:
            job["runs-on"] = HETZNER
        elif runner == "windows-latest":
            job["runs-on"] = WINDOWS
        elif runner == "ubuntu-24.04-arm":
            job["runs-on"] = ARM
        elif runner == "ubuntu-latest" or isinstance(runner, list):
            job["runs-on"] = X64
        if "strategy" in job and "matrix" in job["strategy"]:
            job["strategy"]["matrix"] = normalize_runners(job["strategy"]["matrix"])
        if isinstance(job.get("timeout-minutes"), int) and job["timeout-minutes"] > 360:
            job["timeout-minutes"] = 360
        job["steps"] = [
            step for step in job.get("steps", [])
            if step.get("name") != "Dispatch CI Fix Agent"
        ]
        if job_name == "notify-failure":
            job["permissions"] = {}
            expected_notice = notification_step(job)
            current_notice = notification_step(new["jobs"][job_name])
            expected_notice["with"]["content"] = current_notice["with"]["content"]
    return expected


def assert_workflow_preserved(old, new, name):
    assert_true("test-macos" not in new["jobs"], "macOS job was not deleted")
    expected = migrate_expected_document(old, new, name)
    for job_name, expected_job in expected.get("jobs", {}).items():
        assert_true(job_name in new["jobs"], f"baseline job was removed: {name}:{job_name}")
        expected_matrix = expected_job.get("strategy", {}).get("matrix")
        new_matrix = new["jobs"][job_name].get("strategy", {}).get("matrix")
        assert_true(expected_matrix == new_matrix,
                    f"matrix or architecture behavior changed: {name}:{job_name}")
    assert_true(command_map(expected) == command_map(new),
                f"run commands changed outside approved removals: {name}")
    assert_true(expected == new,
                f"workflow changed outside approved migration fields: {name}")


def check_baseline(base, root=ROOT):
    assert_boundary_unchanged(root, base)

    for name in active_workflows(root):
        if name == TEST_WORKFLOW:
            continue
        try:
            old = baseline_workflow(root, base, name)
        except subprocess.CalledProcessError:
            continue
        new = load_workflow(root, name)
        assert_workflow_preserved(old, new, name)


def expect_failure(action, description, reason):
    try:
        action()
    except AssertionError as error:
        assert_true(reason in str(error), f"{description} failed for the wrong reason: {error}")
        print(f"{description}: {error}")
        return
    raise AssertionError(f"negative control did not fail: {description}")


def mutate_copy(mutator):
    temporary = tempfile.TemporaryDirectory()
    root = Path(temporary.name)
    shutil.copytree(ROOT / ".github", root / ".github")
    mutator(root)
    return temporary, root


def replace_once(path, old, new):
    text = path.read_text()
    assert_true(text.count(old) >= 1, f"mutation target missing: {old}")
    path.write_text(text.replace(old, new, 1))


def committed_boundary_negative_control(relative_path):
    with tempfile.TemporaryDirectory() as directory:
        root = Path(directory)
        subprocess.run(["git", "init", "-q", str(root)], check=True)
        path = root / relative_path
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("baseline\n")
        subprocess.run(["git", "-C", str(root), "add", "."], check=True)
        subprocess.run(
            ["git", "-C", str(root), "-c", "user.name=Contract Test",
             "-c", "user.email=contract@example.invalid", "commit", "-qm", "baseline"],
            check=True,
        )
        base = git_output(root, "rev-parse", "HEAD").decode().strip()
        path.write_text("baseline\ncommitted mutation\n")
        subprocess.run(["git", "-C", str(root), "add", "."], check=True)
        subprocess.run(
            ["git", "-C", str(root), "-c", "user.name=Contract Test",
             "-c", "user.email=contract@example.invalid", "commit", "-qm", "mutation"],
            check=True,
        )
        expect_failure(
            lambda: assert_boundary_unchanged(root, base, [relative_path]),
            f"committed boundary mutation: {relative_path}",
            "benchmark or shared provisioning boundary changed from explicit base",
        )


def baseline_fixture_with_macos(current):
    old = copy.deepcopy(current)
    old["jobs"]["test-macos"] = {}
    for job_name in ("ci-status", "notify-failure"):
        old["jobs"][job_name]["needs"].append("test-macos")
    old["jobs"]["test-small-cache-linux"]["permissions"]["actions"] = "write"

    status = next(
        step for step in old["jobs"]["ci-status"]["steps"]
        if step.get("name") == "Check results"
    )
    status["env"]["MACOS_RESULT"] = "${{ needs.test-macos.result }}"
    marker = 'if [[ "$LINUX_RESULT" != "success" ]]; then\n'
    macos_block = (
        "# macOS is non-blocking during soak period: we wait for it\n"
        "# (it's in needs:) and log its result, but do not fail\n"
        "# ci-status on a macOS-only regression. The notify-failure\n"
        "# job observes test-macos separately and still alerts.\n"
        'echo "macOS result (non-blocking during soak): $MACOS_RESULT"\n'
    )
    assert_true(status["run"].count(marker) == 1,
                "current status predicate is missing or ambiguous")
    status["run"] = status["run"].replace(marker, macos_block + marker)
    return old


def check_negative_controls():
    mutations = [
        ("notifier runner typo", "youtrack-notifier-tests.yml", X64,
         "ubuntu-latest-8-core-x64-public", "unapproved runner in youtrack-notifier-tests.yml:unit-tests"),
        ("integration matrix runner typo", "maven-integration-tests-pipeline.yml", ARM,
         "ubuntu-24.04-8-core-arm64-public",
         "unapproved runner in maven-integration-tests-pipeline.yml:test-linux"),
        ("x64 coverage removal", PIPELINE, COVERAGE_PROFILE, "${{ '' }}",
         "coverage profile must be active except in merge queue"),
        ("notification permission inheritance", "maven-pipeline.yml", "    permissions: {}\n",
         "", "notification job must not inherit workflow token permissions"),
    ]
    mutations.extend([
        ("nightly push trigger restored", NIGHTLY, "  schedule:\n",
         "  push:\n    branches: [develop]\n  schedule:\n",
         "nightly workflow must run only on schedule or manual start"),
        ("nightly merge defaults to on", NIGHTLY, "        default: false\n",
         "        default: true\n", "nightly merge option must be boolean and off by default"),
        ("schedule lookup replaced by dispatch", "maven-integration-tests-pipeline.yml",
         "--event schedule", "--event workflow_dispatch",
         "last success lookup must filter schedule on the server"),
        ("lookup window enlarged", "maven-integration-tests-pipeline.yml",
         "--event push --status success --limit 1", "--event push --status success --limit 20",
         "last success lookup must use --limit 1 for both events"),
        ("lookup ordered by SHA", "maven-integration-tests-pipeline.yml",
         "sort_by(.createdAt)", "sort_by(.headSha)",
         "last success lookup must select the latest run and allow an empty history"),
        ("nightly deploy excluded", "maven-integration-tests-pipeline.yml",
         "    if: success()\n    runs-on: ubuntu-latest-8-cores-x64-public\n"
         "    # The timestamped coordinate",
         "    if: success() && github.event_name != 'schedule'\n"
         "    runs-on: ubuntu-latest-8-cores-x64-public\n"
         "    # The timestamped coordinate", "deploy must run after successful tests on every trigger"),
        ("nightly YouTrack update excluded", "maven-integration-tests-pipeline.yml",
         "(github.event_name == 'push' || github.event_name == 'schedule') &&",
         "github.event_name == 'push' &&",
         "YouTrack updates require a successful push or schedule and a nonempty range"),
        ("nightly YouTrack guard reads the old producer output", NIGHTLY,
         "needs.check-changes.outputs.last_success_sha != github.sha",
         "needs.check-changes.outputs.last_success_sha != needs.check-changes.outputs.current_sha",
         "YouTrack updates require a successful push or schedule and a nonempty range"),
    ])
    merge_needs = "    needs: [ test-linux, test-windows, integration-arm-windows ]\n"
    merge_anchor = "  merge-to-main:\n    name: Fast-forward main to the tested commit\n"
    for dependency in sorted(MERGE_NEEDS):
        reduced = merge_needs.replace(f"{dependency}, ", "").replace(f", {dependency}", "")
        mutations.append((f"nightly merge does not wait for {dependency}", NIGHTLY,
                          merge_anchor + merge_needs, merge_anchor + reduced,
                          "nightly merge must wait for all three test jobs"))
    mutations.append(("nightly merge allows manual starts without opt-in", NIGHTLY,
                      "github.event_name == 'workflow_dispatch' && inputs.merge_to_main",
                      "github.event_name == 'workflow_dispatch'",
                      "nightly merge requires success and a schedule or an opted-in manual run"))
    for description, name, old, new, reason in mutations:
        temporary, root = mutate_copy(
            lambda fixture, n=name, before=old, after=new: replace_once(
                fixture / WORKFLOW_DIR / n, before, after
            )
        )
        try:
            expect_failure(lambda: check_normal(root), description, reason)
        finally:
            temporary.cleanup()

    temporary, root = mutate_copy(
        lambda fixture: (fixture / WORKFLOW_DIR / "invalid-runner.yaml").write_text(
            "name: Invalid runner fixture\non: push\njobs:\n"
            "  invalid-runner:\n    runs-on: self-hosted\n    steps: []\n"
        )
    )
    try:
        expect_failure(lambda: check_normal(root), ".yaml workflow runner typo",
                       "unapproved runner in invalid-runner.yaml:invalid-runner")
    finally:
        temporary.cleanup()

    temporary, root = mutate_copy(
        lambda fixture: (fixture / WORKFLOW_DIR / "reusable-caller.yml").write_text(
            "name: Reusable caller fixture\non: workflow_dispatch\njobs:\n"
            "  call:\n    uses: owner/repository/.github/workflows/called.yml@main\n"
        )
    )
    try:
        check_normal(root)
        replace_once(
            root / WORKFLOW_DIR / "reusable-caller.yml",
            "    uses: owner/repository/.github/workflows/called.yml@main\n",
            "    steps: []\n",
        )
        expect_failure(
            lambda: check_normal(root),
            "ordinary job without runs-on after reusable caller mutation",
            "job has no runs-on: reusable-caller.yml:call",
        )
    finally:
        temporary.cleanup()

    check_nightly_negative_controls()
    check_nightly_document_controls()
    check_nightly_source_controls()
    check_unit_negative_controls()
    check_review_negative_controls()

    # Exercise the explicit baseline comparator, not only lasting fixed-value checks.
    old = baseline_fixture_with_macos(load_workflow(ROOT, "maven-pipeline.yml"))
    mutations = [
        ("Linux result predicate removal",
         '[[ "$LINUX_RESULT" != "success" ]]', "false"),
        ("coverage result predicate removal", status_predicate("COVERAGE_RESULT"), "if false; then"),
    ]
    for description, before, after in mutations:
        mutated = load_workflow(ROOT, "maven-pipeline.yml")
        status = next(
            step for step in mutated["jobs"]["ci-status"]["steps"]
            if step.get("name") == "Check results"
        )
        assert_true(status["run"].count(before) == 1,
                    f"status mutation target is missing or ambiguous: {description}")
        status["run"] = status["run"].replace(before, after, 1)
        expect_failure(
            lambda document=mutated: assert_workflow_preserved(
                old, document, "maven-pipeline.yml"
            ),
            description,
            "run commands changed outside approved removals",
        )

    mutated = load_workflow(ROOT, "maven-pipeline.yml")
    test = named_step(mutated["jobs"]["test-linux"], "Run Unit Tests")
    test["env"]["COVERAGE_PROFILE"] = "${{ '' }}"
    expect_failure(
        lambda: assert_workflow_preserved(old, mutated, "maven-pipeline.yml"),
        "baseline comparison after x64 coverage removal",
        "workflow changed outside approved migration fields",
    )
    mutated = load_workflow(ROOT, PIPELINE)
    mutated["jobs"]["test-linux"]["strategy"]["matrix"]["java"].remove("25")
    expect_failure(lambda: assert_workflow_preserved(old, mutated, PIPELINE),
                   "baseline matrix comparison after JDK 25 removal",
                   "matrix or architecture behavior changed")

    committed_boundary_negative_control(".github/workflows/ldbc-jmh-compare.yml")
    committed_boundary_negative_control(
        ".github/workflows/testflows-orchestrator/scripts/setup.sh"
    )


def check_nightly_negative_controls():
    jobs = load_workflow(ROOT, NIGHTLY)["jobs"]
    for name in sorted(NIGHTLY_CHECKOUTS.keys() | {"notify-fixed"}):
        mutated = copy.deepcopy(jobs)
        if name == "notify-fixed":
            mutated[name]["steps"].insert(0, {"uses": "actions/checkout@v7"})
        else:
            checkout_steps(mutated[name])[0]["with"]["ref"] = {
                "merge-to-main": "main",
                "update-youtrack": "${{ needs.check-changes.outputs.current_sha }}",
            }.get(name, "develop")
        expect_failure(lambda: check_nightly_promotion(mutated), f"nightly checkout changed in {name}",
                       f"nightly checkout reference changed: {name}")

    for name in sorted(NIGHTLY_CHECKOUTS):
        mutated = copy.deepcopy(jobs)
        checkout_steps(mutated[name])[0]["if"] = False
        expect_failure(lambda: check_nightly_promotion(mutated), f"disabled checkout in {name}",
                       f"nightly checkout must have no condition: {name}")
    for name, step, reason in (
        ("check-changes", REF_CHECK, "nightly ref check must run first"),
        ("merge-to-main", MERGE_STEP, "nightly merge must run unconditionally"),
        ("deploy", DEPLOY_CHECK, "nightly deploy must run unconditionally"),
    ):
        mutated = copy.deepcopy(jobs)
        named_step(mutated[name], step)["if"] = False
        expect_failure(lambda: check_nightly_promotion(mutated), f"disabled step: {step}", reason)

    mutated = copy.deepcopy(jobs)
    mutated["check-changes"]["if"] = "github.ref == 'refs/heads/develop'"
    expect_failure(lambda: check_nightly_promotion(mutated), "conditional check-changes job",
                   "nightly check-changes job must have no condition")

    mutated = copy.deepcopy(jobs)
    update = named_step(mutated["update-youtrack"], "Mark fixed issues in YouTrack")
    update["env"]["TO_SHA"] = "${{ needs.check-changes.outputs.current_sha }}"
    expect_failure(lambda: check_nightly_promotion(mutated), "YouTrack TO_SHA uses producer output",
                   "nightly YouTrack TO_SHA must use the tested commit")

    mutated = copy.deepcopy(jobs)
    named_step(mutated["update-youtrack"], "Mark fixed issues in YouTrack")["env"]["FROM_SHA"] = EVENT_SHA
    expect_failure(lambda: check_nightly_promotion(mutated), "YouTrack FROM_SHA uses the tested commit",
                   "nightly YouTrack FROM_SHA must use the last successful commit")

    mutated = copy.deepcopy(jobs)
    mutated["check-changes"]["outputs"]["last_success_sha"] = EVENT_SHA
    expect_failure(lambda: check_nightly_promotion(mutated), "last_success_sha bypasses the check step",
                   "nightly last_success_sha job output must come from the check step")

    mutated = copy.deepcopy(jobs)
    first_steps = mutated["check-changes"]["steps"]
    first_steps[0], first_steps[1] = first_steps[1], first_steps[0]
    expect_failure(lambda: check_nightly_promotion(mutated), "nightly checkout before ref check",
                   "nightly ref check must run first and fail the job on error")

    mutated = copy.deepcopy(jobs)
    deploy_steps = mutated["deploy"]["steps"]
    deploy_steps.append(deploy_steps.pop(deploy_steps.index(named_step(mutated["deploy"], DEPLOY_CHECK))))
    expect_failure(lambda: check_nightly_promotion(mutated), "nightly history check after deploy",
                   "nightly deploy must verify develop history immediately before publishing")

    for job, step, description, old, new, reason in (
        ("check-changes", REF_CHECK, "ref check runs only on manual starts", "if [",
         'if [ "$GITHUB_EVENT_NAME" = workflow_dispatch ] && [', "nightly ref check: expected exit 1"),
        ("check-changes", REF_CHECK, "ref check accepts case variants",
         'if [ "$GITHUB_REF" != refs/heads/develop ]; then',
         'if [ "${GITHUB_REF,,}" != refs/heads/develop ]; then', "refs/heads/Develop"),
        ("check-changes", REF_CHECK, "ref check accepts a tag named develop",
         '"$GITHUB_REF" != refs/heads/develop', '"${GITHUB_REF##*/}" != develop', "refs/tags/develop"),
    ):
        mutated = copy.deepcopy(jobs)
        command = named_step(mutated[job], step)
        assert_true(command["run"].count(old) == 1, f"invalid mutation target: {description}")
        command["run"] = command["run"].replace(old, new, 1)
        expect_failure(lambda: check_nightly_promotion(mutated), description, reason)
    check_nightly_git_negative_controls(jobs)
    check_nightly_deploy_negative_controls(jobs["deploy"])
    check_nightly_step_pin_negative_controls(jobs)


def check_nightly_step_pin_negative_controls(jobs):
    for job, name, old, new in (
        ("merge-to-main", "Configure Git", "git config user.name", "git config --local user.name"),
        ("merge-to-main", MERGE_STEP, "git merge --ff-only", "git merge --no-edit --ff-only"),
        ("deploy", "Set Short SHA and Timestamp", 'echo "sha_short=',
         '# Record the inputs for the deployed version.\necho "sha_short='),
        ("deploy", DEPLOY_CHECK, "exit 1", "exit 2"),
        ("deploy", PUBLISH, " -B", " --batch-mode"),
    ):
        mutated = copy.deepcopy(jobs)
        step = named_step(mutated[job], name)
        assert_true(old in step["run"], f"invalid mutation target: {name}")
        step["run"] = step["run"].replace(old, new, 1)
        expect_failure(lambda: check_nightly_promotion(mutated), f"{name}: edited run",
                       f"nightly {job} pinned step changed: {name}")

    mutated = copy.deepcopy(jobs)
    named_step(mutated["deploy"], DEPLOY_CHECK)["continue-on-error"] = True
    expect_failure(lambda: check_nightly_promotion(mutated), "deploy history allows failure",
                   "nightly deploy must run unconditionally in Bash with the tested SHA "
                   "and fail on error")

    mutated = copy.deepcopy(jobs)
    named_step(mutated["merge-to-main"], "Configure Git")["env"] = {"EXTRA": "1"}
    expect_failure(lambda: check_nightly_promotion(mutated), "Git configuration gains env",
                   "nightly merge-to-main pinned step changed: Configure Git")

    for job in ("merge-to-main", "deploy"):
        mutated = copy.deepcopy(jobs)
        mutated[job]["steps"].insert(2, {"name": "Extra step", "run": "true"})
        expect_failure(lambda: check_nightly_promotion(mutated), f"{job}: inserted step",
                       f"nightly {job} pinned step order changed")

    mutated = copy.deepcopy(jobs)
    mutated["deploy"]["steps"].pop()
    expect_failure(lambda: check_nightly_promotion(mutated), "deploy: removed annotation",
                   "nightly deploy pinned step order changed")

    mutated = copy.deepcopy(jobs)
    steps = mutated["merge-to-main"]["steps"]
    steps[2], steps[3] = steps[3], steps[2]
    expect_failure(lambda: check_nightly_promotion(mutated), "merge-to-main: reordered run steps",
                   "nightly merge-to-main pinned step order changed")

    mutated = copy.deepcopy(jobs)
    step = named_step(mutated["deploy"], PUBLISH)
    step["run"] = ('if [ "${RUNNER_OS:-}" = Linux ]; then\n'
                   '  git checkout --detach FETCH_HEAD\nfi\n' + step["run"])
    expect_failure(lambda: check_nightly_promotion(mutated), "deploy changes checkout on Linux",
                   "nightly deploy pinned step changed: Maven deploy")


def replace_unique_bytes(raw, old, new):
    assert_true(raw.count(old) == 1, f"expected one source mutation target: {old!r}")
    return raw.replace(old, new)


def nightly_action_line(raw, identity):
    matches = [match for line in raw.split(b"\n")
               if (match := NIGHTLY_USES_LINE.fullmatch(line)) and match[2] == identity]
    assert_true(len(matches) == 1, f"expected one source action line for {identity!r}")
    return matches[0]


def bump_nightly_action(match):
    version = b"v99" if match[3] != b"v99" else b"v98"
    return match[1] + version + match[0][match.end(3):]


def check_nightly_raw_control(description, candidate, reason=None):
    temporary, root = mutate_copy(
        lambda fixture: (fixture / WORKFLOW_DIR / NIGHTLY).write_bytes(candidate)
    )
    with temporary:
        if reason:
            expect_failure(lambda: check_normal(root), description, reason)
        else:
            check_normal(root)
            print(f"{description}: passed")


def check_nightly_document_controls():
    original = load_workflow(ROOT, NIGHTLY)
    raw = (ROOT / WORKFLOW_DIR / NIGHTLY).read_bytes()

    def check(description, edit, reason):
        def mutate(root):
            document = copy.deepcopy(original)
            edit(document)
            (root / WORKFLOW_DIR / NIGHTLY).write_text(yaml.safe_dump(document, sort_keys=False))

        temporary, root = mutate_copy(mutate)
        with temporary:
            expect_failure(lambda: check_normal(root), description, reason)

    def replace_action(document, job, name, run):
        step = named_step(document["jobs"][job], name)
        step.clear()
        step.update(name=name, run=run)

    for job, name, run, input_name, value in (
        ("merge-to-main", "Mint GitHub App token", "true", "permission-contents", "read"),
        ("deploy", "Set up JDK 21 settings",
         'if [ "${RUNNER_OS:-}" = Linux ]; then\n  git checkout --detach origin/develop\nfi\n',
         "java-version", "25"),
    ):
        reason = f"nightly {job} pinned job changed: SHA-256"
        check(f"{job}: same-name run replaces {name}",
              lambda document: replace_action(document, job, name, run), reason)
        check(f"{job}: changed {name} input {input_name}",
              lambda document: named_step(document["jobs"][job], name)["with"].update(
                  {input_name: value}), reason)
        check(f"{job}: job-level working directory",
              lambda document: document["jobs"][job].update(
                  defaults={"run": {"working-directory": ".github"}}), reason)
        next_job = "deploy" if job == "merge-to-main" else "update-youtrack"
        start = raw.index(f"\n  {job}:\n".encode("ascii"))
        end = raw.index(f"\n  {next_job}:\n".encode("ascii"), start)
        job_source = raw[start:end]
        checkout = nightly_action_line(job_source, b"actions/checkout")
        changed = replace_unique_bytes(job_source, checkout[0], bump_nightly_action(checkout))
        check_nightly_raw_control(f"{job}: checkout version bumped",
                                  replace_unique_bytes(raw, job_source, changed))

    check("deploy: job-level TESTED_SHA",
          lambda document: document["jobs"]["deploy"].update(env={"TESTED_SHA": "develop"}),
          "nightly deploy pinned job changed: SHA-256")
    check("nightly workflow-level working directory",
          lambda document: document.update(defaults={"run": {"working-directory": ".github"}}),
          "nightly top-level keys changed")
    check("nightly workflow-level env",
          lambda document: document.update(env={"TESTED_SHA": "develop"}),
          "nightly top-level keys changed")
    check("nightly added required dispatch input",
          lambda document: document[True]["workflow_dispatch"]["inputs"].update(
              extra={"type": "string", "required": True}), "nightly trigger mapping changed")
    setup_header = b"      - name: Set up JDK 21 settings\n"
    setup_line = raw.partition(setup_header)[2].partition(b"\n")[0]
    setup = nightly_action_line(setup_line, b"actions/setup-java")
    check_nightly_raw_control("deploy: setup-java version bumped", replace_unique_bytes(
        raw, setup_header + setup[0], setup_header + bump_nightly_action(setup)))

    run = (b'          echo "sha_short=$(git rev-parse --short HEAD)" >> $GITHUB_OUTPUT\n'
           b'          echo "timestamp=$(date -u +\'%Y%m%d.%H%M%S\')" >> $GITHUB_OUTPUT\n')
    padded = b"\n" + run.replace(b"\n", b"  \n") + b"\n"
    check_nightly_raw_control("deploy: changed run whitespace",
                              replace_unique_bytes(raw, run, padded), NIGHTLY_SOURCE_CHANGED)


def check_nightly_source_controls():
    raw = (ROOT / WORKFLOW_DIR / NIGHTLY).read_bytes()

    def replace(old, new):
        return replace_unique_bytes(raw, old, new)

    def check(candidate):
        check_nightly_source_pin(candidate, yaml.safe_load(candidate)["jobs"])

    setup = (b"          java-version: '21'\n          distribution: 'temurin'\n"
             b"          cache: 'maven'\n          overwrite-settings: false\n")
    integrated = (
        ("deploy: plain no", replace(setup, setup.replace(b"false", b"no"))),
        ("dispatch: plain no", replace(b"default: false\n", b"default: no\n")),
        ("top-level true key", replace(b"\non:\n", b"\ntrue: ignored\non:\n")),
    )
    for description, candidate in integrated:
        check_nightly_raw_control(f"nightly integration: {description}",
                                  candidate, NIGHTLY_SOURCE_CHANGED)

    inputs = b"    inputs:\n"
    windows_header = b"\n  test-windows:\n"
    windows_start = raw.index(windows_header)
    windows_end = raw.index(b"\n  integration-arm-windows:\n", windows_start)
    windows = raw[windows_start:windows_end]
    linux_start = raw.index(b"\n  test-linux:\n")
    moved = raw[:linux_start] + windows + raw[linux_start:windows_start] + raw[windows_end:]
    ref = b"          ref: ${{ github.sha }}\n"
    refusal = b'branch."\n            exit 1'
    output = b'echo "version=${VERSION_SHA}" >> "$GITHUB_OUTPUT"\n'
    token = nightly_action_line(raw, b"actions/create-github-app-token")
    action = token[0]
    for description, candidate in (
        *integrated,
        ("shadowed inputs", replace(inputs, inputs + b"      extra:\n"
                                    b"        type: string\n        required: true\n" + inputs)),
        ("Windows duplicate ref", replace(windows, replace_unique_bytes(
            windows, ref, b"          ref: refs/heads/main\n" + ref))),
        ("refusal U+0085", replace(refusal, refusal.replace(b"\n", b"\xc2\x85"))),
        ("deploy U+00A0", replace(output, output[:-1] + b"\xc2\xa0\n")),
        ("trailing script space", replace(output, output[:-1] + b" \n")),
        ("inter-job comment", replace(windows_header, b"\n  # Review note\n" + windows_header)),
        ("unused anchor", replace(b"  contents: write\n", b"  contents: &unused write\n")),
        ("quoted scalar", replace(b"  contents: write\n", b"  contents: 'write'\n")),
        ("CRLF", replace(b"\non:\n", b"\non:\r\n")),
        ("UTF-8 BOM", b"\xef\xbb\xbf" + raw),
        ("removed final LF", raw.removesuffix(b"\n")),
        ("moved job", moved),
        ("renamed job", replace(windows_header, b"\n  windows-tests:\n")),
        ("new job without checkout", raw + b"  extra:\n    runs-on: ubuntu-latest\n"
         b"    steps:\n      - run: true\n"),
        ("changed owner", replace(action, action.replace(b"actions/", b"another-owner/"))),
        ("changed action path", replace(action, action.replace(b"@", b"/path@", 1))),
    ):
        expect_failure(lambda: check(candidate), f"nightly source: {description}",
                       NIGHTLY_SOURCE_CHANGED)

    for description, replacement in (
        ("empty version", token[1]),
        ("local action with version", action.replace(token[2], b"./x", 1)),
        ("local action without version", b"        uses: ./x"),
        ("non-version comment", action[:token.end(3)] + b" # review note"),
        ("space after version", action + b" "),
        ("space inside version", token[1] + b"v 3"),
        ("U+00A0 inside version", token[1] + b"v\xc2\xa03"),
        ("U+00A0 after version", token[1] + b"v3\xc2\xa0"),
    ):
        expect_failure(lambda: check(replace(action, replacement)),
                       f"nightly source: {description}", NIGHTLY_USES_MISMATCH)
    # Use the original parsed jobs to isolate the source check for invalid YAML.
    jobs = yaml.safe_load(raw)["jobs"]
    for description, version in (
        ("tab inside version", b"v\t3"),
        ("tab after version", b"v3\t"),
        ("U+0085 inside version", b"v\xc2\x853"),
    ):
        candidate = replace(action, token[1] + version)
        expect_failure(lambda: check_nightly_source_pin(candidate, jobs),
                       f"nightly source: {description}", NIGHTLY_USES_MISMATCH)
    expect_failure(lambda: check(replace(output, output + b"          uses: owner/name@v1\n")),
                   "nightly source: uses line inside a script", NIGHTLY_USES_MISMATCH)

    for version in (b"release/v7", b"v7+build.1"):
        candidate = replace(action, token[1] + version + action[token.end(3):])
        check(candidate)
        check_nightly_raw_control(f"nightly integration: app token @{version.decode('ascii')}",
                                  candidate)

    report_action = nightly_action_line(raw, b"EnricoMi/publish-unit-test-result-action")
    report_line = report_action[0]
    comment = report_line[report_action.end(3):]
    sha = b"0123456789abcdef0123456789abcdef01234567"
    check(replace(report_line, report_action[1] + sha + comment))
    print("nightly source: action SHA outside promotion bumped")
    check(replace(report_line, report_action[1] + b"v3@next" + comment))
    print("nightly source: version containing a second @")

    all_bumped = b"\n".join(
        bump_nightly_action(match) if (match := NIGHTLY_USES_LINE.fullmatch(line)) else line
        for line in raw.split(b"\n")
    )
    check(all_bumped)
    print("nightly source: all action versions bumped")
    check(replace(action, bump_nightly_action(token)))
    print("nightly source: one action version bumped")
    bumped = raw
    for path in (b"", b"/windows"):
        pin = nightly_action_line(raw, b"EnricoMi/publish-unit-test-result-action" + path)
        sha = (b"2" if pin[3] == b"1" * 40 else b"1") * 40
        comment = b" # v" + (b"99.1" if pin[4] == b"99.0" else b"99.0")
        bumped = replace_unique_bytes(bumped, pin[0], pin[1] + sha + comment)
    check(bumped)
    print("nightly source: both EnricoMi SHAs and version comments bumped")


def check_nightly_deploy_negative_controls(deploy):
    for name in ("Set Short SHA and Timestamp", PUBLISH):
        for command in (
            "git checkout --detach FETCH_HEAD",
            "git -c advice.detachedHead=false switch --detach FETCH_HEAD",
            "git update-ref HEAD FETCH_HEAD",
        ):
            mutated = copy.deepcopy(deploy)
            step = named_step(mutated, name)
            # Make the newer tip available even before the history check fetches it.
            fetch = f"{FETCH_DEVELOP}\n" if name != PUBLISH else ""
            step["run"] = f"{fetch}{command}\n" + step["run"]
            expect_failure(lambda: check_nightly_deploy_commit(mutated), f"{name}: {command}",
                           "Maven call 1 did not build the tested commit")
    mutated = copy.deepcopy(deploy)
    named_step(mutated, PUBLISH)["run"] = "true\n"
    expect_failure(lambda: check_nightly_deploy_commit(mutated), "publish without Maven",
                   "nightly deploy replay: Maven did not run")

    mutated = copy.deepcopy(deploy)
    publish = named_step(mutated, PUBLISH)
    publish["run"] = publish["run"].replace("\n./mvnw", "\ngit reset --hard FETCH_HEAD\n./mvnw", 1)
    expect_failure(lambda: check_nightly_deploy_commit(mutated), "second Maven call builds newer SHA",
                   "Maven call 2 did not build the tested commit")


def check_nightly_git_negative_controls(jobs):
    merge = named_step(jobs["merge-to-main"], MERGE_STEP)["run"]
    deploy = named_step(jobs["deploy"], DEPLOY_CHECK)["run"]

    def guard(run, condition):
        # These anchors construct faults. Only the real script's effects are checked.
        match = re.search(r"^if " + re.escape(condition) + r"; then\n.*?^fi\n",
                          run, re.MULTILINE | re.DOTALL)
        assert_true(match is not None, f"invalid guard mutation target: {condition}")
        return match.group()

    main_guard = guard(merge, MAIN_IN_DEVELOP)
    tested_merge_guard = guard(merge, TESTED_IN_DEVELOP)
    tested_deploy_guard = guard(deploy, TESTED_IN_DEVELOP)
    no_op_guard = guard(merge, MAIN_CONTAINS_TESTED)
    push_tip = "git push origin FETCH_HEAD:refs/heads/main"
    fallback_to_tag = (FETCH_DEVELOP + f"\nif {TESTED_IN_DEVELOP}; then\n"
                       "  git fetch --no-tags origin refs/tags/develop || true\nfi")
    fallback_to_release = FETCH_DEVELOP + " || git fetch --no-tags origin refs/heads/release"
    for job, run, description, old, new, reason in (
        ("merge", merge, "merge rejects tested SHA at develop tip", FETCH_DEVELOP,
         FETCH_DEVELOP + '\nif [ "$(git rev-parse FETCH_HEAD)" = "$TESTED_SHA" ]; then exit 1; fi',
         "main behind tested SHA at develop tip: unexpected remote main"),
        ("merge", merge, "merge falls back to release", FETCH_DEVELOP, fallback_to_release,
         "develop branch missing with release and develop tag: unexpected remote main"),
        ("deploy", deploy, "deploy falls back to release", FETCH_DEVELOP, fallback_to_release,
         "develop branch missing with release and develop tag: expected failure, got exit 0"),
        ("merge", merge, "merge skips refresh", FETCH_DEVELOP, "true",
         "main behind tested SHA: unexpected remote main"),
        ("deploy", deploy, "deploy skips refresh", FETCH_DEVELOP, "true",
         "tested SHA in develop: expected success"),
        ("merge", merge, "merge removes main guard", main_guard, "",
         "main outside develop: missing refusal"),
        ("merge", merge, "merge removes tested SHA guard", tested_merge_guard, "",
         "tested SHA outside develop: unexpected remote main"),
        ("deploy", deploy, "deploy removes tested SHA guard", tested_deploy_guard, "",
         "tested SHA outside develop: expected failure"),
        ("merge", merge, "merge removes no-op guard", no_op_guard, "",
         "main ahead of tested SHA: expected success"),
        ("merge", merge, "merge guard does not exit", tested_merge_guard,
         tested_merge_guard.replace("exit 1", "true"),
         "tested SHA outside develop: unexpected remote main"),
        ("deploy", deploy, "deploy guard does not exit", tested_deploy_guard,
         tested_deploy_guard.replace("exit 1", "true"),
         "tested SHA outside develop: expected failure"),
        ("merge", merge, "no-op precedes history guards", merge,
         merge.replace(no_op_guard, "").replace(main_guard, no_op_guard + main_guard),
         "main equals excluded tested SHA: expected failure"),
        ("merge", merge, "main guard follows the no-op", merge,
         merge.replace(main_guard, "").replace(no_op_guard, no_op_guard + main_guard),
         "main contains tested SHA but diverged from develop: expected failure"),
        ("merge", merge, "merge fetches unqualified develop", FETCH_DEVELOP,
         FETCH_DEVELOP.replace("refs/heads/develop", "develop"),
         "develop exists only as a tag: unexpected remote main"),
        ("deploy", deploy, "deploy fetches unqualified develop", FETCH_DEVELOP,
         FETCH_DEVELOP.replace("refs/heads/develop", "develop"),
         "develop exists only as a tag: expected failure"),
        ("merge", merge, "merge falls back to develop tag on ancestry failure", FETCH_DEVELOP,
         fallback_to_tag,
         "develop branch excludes tested SHA despite matching tag: unexpected remote main"),
        ("deploy", deploy, "deploy falls back to develop tag on ancestry failure", FETCH_DEVELOP,
         fallback_to_tag,
         "develop branch excludes tested SHA despite matching tag: expected failure"),
        ("merge", merge, "merge uses origin/develop", MERGE_TESTED,
         "git merge --ff-only origin/develop", "main behind tested SHA: unexpected local HEAD"),
        ("merge", merge, "merge uses FETCH_HEAD", MERGE_TESTED,
         "git merge --ff-only FETCH_HEAD", "main behind tested SHA: unexpected local HEAD"),
        ("merge", merge, "merge pushes FETCH_HEAD", PUSH_TESTED, push_tip,
         "main behind tested SHA: unexpected remote main"),
        ("merge", merge, "merge pushes FETCH_HEAD before the tested SHA", PUSH_TESTED,
         push_tip + "\n" + PUSH_TESTED, "main behind tested SHA: unexpected remote main"),
        ("merge", merge, "merge rebinds the tested SHA", MERGE_TESTED,
         "TESTED_SHA=$(git rev-parse FETCH_HEAD)\n" + MERGE_TESTED,
         "main behind tested SHA: unexpected remote main"),
        ("merge", merge, "merge allows a non-fast-forward local merge", MERGE_TESTED,
         'git merge "$TESTED_SHA"',
         "main and tested SHA diverged within develop: unexpected local HEAD"),
        ("merge", merge, "merge forces the push", PUSH_TESTED,
         PUSH_TESTED.replace("git push", "git push --force"),
         "remote main advanced after checkout: unexpected remote main"),
        ("deploy", deploy, "deploy exits before checking history", FETCH_DEVELOP,
         FETCH_DEVELOP + "\nexit 0", "tested SHA outside develop: expected failure"),
    ):
        assert_true(run.count(old) == 1 and old != new, f"invalid mutation target: {description}")
        expect_failure(lambda: check_nightly_git(run.replace(old, new, 1), job), description,
                       f"nightly {job}, {reason}")


def check_unit_negative_controls():
    selector = "[" + ", ".join(HETZNER) + "]"
    for description, before, after, reason in (
        ("a: push counts excluded", "      - name: Upload Test Counts\n"
         "        uses: actions/upload-artifact@v7\n        if: >-\n"
         "          !cancelled() && github.event_name != 'merge_group' &&",
         "      - name: Upload Test Counts\n        uses: actions/upload-artifact@v7\n"
         "        if: >-\n          !cancelled() && github.event_name == 'pull_request' &&",
         "Upload Test Counts must run on JDK 21 outside merge queue after its producer"),
        ("b: merge queue coverage upload", "      - name: Upload Coverage Data\n"
         "        uses: actions/upload-artifact@v7\n        if: >-\n"
         "          !cancelled() && github.event_name != 'merge_group' &&",
         "      - name: Upload Coverage Data\n        uses: actions/upload-artifact@v7\n"
         "        if: >-\n          !cancelled() &&",
         "Upload Coverage Data must run on JDK 21 outside merge queue after its producer"),
        ("c: merge queue coverage profile", COVERAGE_PROFILE, "',coverage'",
         "coverage profile must be active except in merge queue"),
        *(("d: skipped " + result, f'( "$EVENT_NAME" == "pull_request" || "${result}" != "skipped" )',
           f'"${result}" != "skipped"', f"CI Status must require {result} success")
          for result in ("COVERAGE_RESULT", "TEST_COUNT_RESULT")),
        ("e: extra Hetzner job", f"runs-on: {X64}", f"runs-on: {selector}",
         "unapproved runner in maven-pipeline.yml:detect-changes"),
        *(("f: labels " + labels, "runs-on: [ " + ", ".join(HETZNER) + " ]", "runs-on: " + labels,
           "exact Hetzner labels required for test-linux")
          for labels in ("[self-hosted]", selector[:-1] + ", extra]")),
        ("g: persistent volume", "runs-on: [ " + ", ".join(HETZNER) + " ]",
         "runs-on: " + selector[:-1] + ", volume-cache]", "persistent volume requested by test-linux"),
        ("h: Windows job", "jobs:\n", f"jobs:\n  test-windows:\n    runs-on: {WINDOWS}\n",
         "Windows job in the unit pipeline"),
        ("h: arm leg", "arch: [ 'x86' ]", "arch: [ 'x86', 'arm' ]",
         "unit matrix must contain only Linux x86"),
        ("h: Windows dependency", "needs: [ detect-changes, integration-tests, test-linux,",
         "needs: [ detect-changes, integration-tests, test-linux, test-windows,",
         "CI Status required dependencies or guard changed"),
    ):
        temporary, root = mutate_copy(
            lambda fixture: replace_once(fixture / WORKFLOW_DIR / PIPELINE, before, after)
        )
        try:
            expect_failure(lambda: check_normal(root), description, reason)
        finally:
            temporary.cleanup()


def check_review_negative_controls():
    def check(description, reason, mutate):
        def change(fixture):
            path = fixture / WORKFLOW_DIR / PIPELINE
            document = load_workflow(fixture, PIPELINE)
            mutate(document["jobs"])
            path.write_text(yaml.safe_dump(document))

        temporary, root = mutate_copy(change)
        try:
            expect_failure(lambda: check_normal(root), description, reason)
        finally:
            temporary.cleanup()

    def mutate_step(job, name, edit):
        return lambda jobs: edit(named_step(jobs[job], name))

    def status(edit):
        return mutate_step("ci-status", "Check results", edit)

    def unit(edit):
        return mutate_step("test-linux", "Run Unit Tests", edit)

    def linux_step(name, edit):
        return mutate_step("test-linux", name, edit)

    for name in (PUSH_IT, PUSH_GATE):
        def remove(jobs):
            linux = jobs["test-linux"]
            linux["steps"].remove(named_step(linux, name))

        check(f"missing {name}", f"expected one step named {name}", remove)

    check("push integration runs on any push", "push integration tests must run only",
          linux_step(PUSH_IT, lambda step: step.update({"if": "success() && " + PUSH_EVENT})))
    check("push integration runs on any event", "push integration tests must run only",
          linux_step(PUSH_IT, lambda step: step.update({"if": "success()"})))
    check("push integration runs after unit failure", "push integration tests must run only",
          linux_step(PUSH_IT, lambda step: step.update({"if": PUSH_IT_GUARD.replace(
              "success()", "!cancelled()")})))
    for before in ("Gate Unit Test Results", "Upload Coverage Data", "Collect Test Counts",
                   "Upload Test Counts"):
        def reorder(jobs):
            linux = jobs["test-linux"]
            steps = linux["steps"]
            integration = named_step(linux, PUSH_IT)
            steps.remove(integration)
            steps.insert(steps.index(named_step(linux, before)), integration)

        check(f"push integration precedes {before}",
              f"push integration tests must follow {before}", reorder)

    for description, old, new in (
        ("repeats unit tests", "-DskipUnitTests ", ""),
        ("cleans unit reports", " verify ", " clean verify "),
        ("keeps fsync on", "-Dit.storage.callFsync=false", "-Dit.storage.callFsync=true"),
        ("adds coverage and Docker builds", "-P ci-integration-tests", "-P coverage,docker-images"),
    ):
        check(f"push integration {description}", "push integration command must keep unit reports",
              linux_step(PUSH_IT, lambda step: step.update(run=step["run"].replace(old, new))))
    check("push gate does not require Failsafe", "push integration gate must require Failsafe",
          linux_step(PUSH_GATE, lambda step: step.update(
              run=step["run"].replace("--require failsafe", "--require surefire"))))
    def gate_before_maven(jobs):
        linux = jobs["test-linux"]
        steps = linux["steps"]
        gate = named_step(linux, PUSH_GATE)
        steps.remove(gate)
        steps.insert(steps.index(named_step(linux, PUSH_IT)), gate)

    check("push gate precedes Maven", "push integration gate must require Failsafe", gate_before_maven)
    check("push gate ignores integration outcome", "push integration gate must require Failsafe",
          linux_step(PUSH_GATE, lambda step: step.update({"if": "success()"})))
    check("push gate ignores failure", "push integration gate must require Failsafe",
          linux_step(PUSH_GATE, lambda step: step.update({"continue-on-error": True})))
    check("push command ignores failure", "push integration tests must run only",
          linux_step(PUSH_IT, lambda step: step.update({"continue-on-error": True})))

    check("missing unit Maven limit", "unit Maven step needs a push limit",
          unit(lambda step: step.pop("timeout-minutes")))
    check("missing integration Maven limit", "push integration Maven step needs a positive limit",
          linux_step(PUSH_IT, lambda step: step.pop("timeout-minutes")))
    check("Maven limits leave less than 30 minutes", "push Maven limits must leave at least 30 minutes",
          linux_step(PUSH_IT, lambda step: step.update({"timeout-minutes": 291})))

    for job, cap in (("test-linux", 540), ("detect-changes", 360)):
        first = "${{ " + PUSH_EVENT + f" && {cap + 1} || {cap} }}}}"
        second = "${{ " + PUSH_EVENT + f" && {cap} || {cap + 1} }}}}"
        for timeout in (cap + 1, first, second):
            check(f"{job} exceeds timeout cap with {timeout}", f"job timeout exceeds {cap} minutes",
                  lambda jobs: jobs[job].update({"timeout-minutes": timeout}))
    check("unknown job timeout expression", "unsupported job timeout expression",
          lambda jobs: jobs["detect-changes"].update({"timeout-minutes": "${{ vars.TIMEOUT }}"}))
    check("non-push test-linux timeout extended", "test-linux must allow 540 minutes on pushes",
          lambda jobs: jobs["test-linux"].update({"timeout-minutes": 540}))

    for result, binding, source in (
        ("COVERAGE_RESULT", "success", "coverage-gate"),
        ("COVERAGE_RESULT", "${{ needs.test-count-gate.result }}", "coverage-gate"),
        ("TEST_COUNT_RESULT", "${{ needs.coverage-gate.result }}", "test-count-gate"),
    ):
        check(f"{result} bound to {binding}", f"{result} must bind to needs.{source}.result",
              status(lambda step: step["env"].update({result: binding})))
    check("early CI Status success", "CI Status decision: expected exit 1, got 0",
          status(lambda step: step.update(run="exit 0\n" + step["run"])))
    check("CI Status Linux predicate false", "CI Status decision: expected exit 1, got 0",
          status(lambda step: step.update(run=step["run"].replace(
              '[[ "$LINUX_RESULT" != "success" ]]', "false", 1))))
    check("CI Status checks required integration only when the build is skipped",
          "CI Status decision: expected exit 1, got 0",
          status(lambda step: step.update(run=step["run"].replace(
              'if [[ "$INTEGRATION_RESULT" != "success" ]]; then',
              'if [[ "$SHOULD_BUILD" == "false" && "$INTEGRATION_RESULT" != "success" ]]; then',
              1))))
    check("disabled CI Status step", "CI Status Check results must run",
          status(lambda step: step.update({"if": False})))

    for condition in (False, "github.event_name == 'merge_group'"):
        check(f"unit test condition {condition}", "Run Unit Tests must run whenever",
              unit(lambda step: step.update({"if": condition})))

    def reorder_upload(jobs):
        linux = jobs["test-linux"]
        steps = linux["steps"]
        upload = named_step(linux, "Upload Coverage Data")
        steps.remove(upload)
        steps.insert(steps.index(named_step(linux, "Run Unit Tests")), upload)

    check("coverage upload before tests", "Upload Coverage Data must follow its producer",
          reorder_upload)
    check("coverage upload action removed", "Upload Coverage Data must use the upload-artifact action",
          mutate_step("test-linux", "Upload Coverage Data", lambda step: step.pop("uses")))
    for conjunct in SAVE_COUNTS_IF.split(" && "):
        guard = " && ".join(part for part in SAVE_COUNTS_IF.split(" && ") if part != conjunct)
        check(f"baseline guard omits {conjunct}",
              "save-test-counts must run only when its artifact is produced",
              lambda jobs: jobs["save-test-counts"].update({"if": guard}))
    for output in UNIT_OUTPUTS:
        check(f"missing success output {output}", "distinct unit success output for each JDK",
              lambda jobs: jobs["test-linux"]["outputs"].pop(output))
    check("unit marker ignores unit failure", "unit marker must record success",
          linux_step(UNIT_SUCCESS, lambda step: step.update({"if": "always()"})))
    check("failed matrix leg cancels the other", "an integration failure must not cancel",
          lambda jobs: jobs["test-linux"]["strategy"].update({"fail-fast": True}))
    check("disabled baseline download", "save-test-counts must download test-counts after",
          mutate_step("save-test-counts", "Download Test Counts",
                      lambda step: step.update({"if": "${{ false }}"})))
    for job, label, path, reason in (
        ("coverage-gate", "Coverage Data", ".coverage/other", "coverage-data to .coverage/reports"),
        ("test-count-gate", "Test Counts", "/tmp/counts", "test-counts to /tmp/test-counts"),
        ("save-test-counts", "Test Counts", "/tmp/counts", "test-counts to /tmp/test-counts"),
    ):
        check(f"{job} downloads to {path}", f"{job} must download {reason}",
              mutate_step(job, "Download " + label, lambda step: step["with"].update(path=path)))
    check("merge queue reads counts", "queue-reader has an unchecked unit artifact download",
          lambda jobs: jobs.update({"queue-reader": {
              "runs-on": X64, "if": "github.event_name == 'merge_group'",
              "steps": [copy.deepcopy(named_step(jobs["save-test-counts"], "Download Test Counts"))],
          }}))
    check("coverage gate command true", "coverage-gate must run coverage-gate.py on the downloaded data",
          mutate_step("coverage-gate", "Run Coverage Gate", lambda step: step.update(run="true")))

    def integration_caller(jobs):
        integration = jobs["integration-tests"]
        jobs["integration-tests"] = {
            "needs": integration["needs"], "if": integration["if"],
            "uses": "owner/repository/.github/workflows/called.yml@main",
        }

    check("integration reusable caller", "integration-tests must be an ordinary job",
          integration_caller)
    for runner in ("self-hosted", "unapproved"):
        check(f"nested include runner {runner}", f"unapproved runner in {PIPELINE}:nested: {runner}",
              lambda jobs: jobs.update(nested={
                  "runs-on": "${{ matrix.platform.os }}",
                  "strategy": {"matrix": {"platform": [{"os": X64}],
                                          "include": [{"platform": {"os": runner}}]}},
                  "steps": [],
              }))
    for name, runner in (("windows_unit", WINDOWS), ("windows-unit", WINDOWS), ("arm-unit", ARM)):
        check(f"separate unit job {name}", f"{PIPELINE}:{name} must use the hosted Linux x64 runner",
              lambda jobs: jobs.update({name: dict(jobs["test-linux"], **{"runs-on": runner})}))

    check("JDK setup pinned to 21", "unit JDK setup must use the x64 matrix version and distribution",
          mutate_step("test-linux", "Set up JDK ${{ matrix.java }}",
                      lambda step: step["with"].update({"java-version": "21"})))
    check("unit report gate removed", "expected one step named Gate Unit Test Results",
          lambda jobs: jobs["test-linux"]["steps"].remove(
              named_step(jobs["test-linux"], "Gate Unit Test Results")))

    for name in ("notify-failure", "notify-fixed"):
        check(f"{name} disabled", f"{name} event or result guard changed",
              lambda jobs: jobs[name].update({"if": False}))
    current = load_workflow(ROOT, PIPELINE)
    baseline = copy.deepcopy(current)
    jobs = baseline["jobs"]
    jobs["test-windows"] = {"runs-on": WINDOWS}
    for name in ("ci-status", "save-test-counts", "notify-failure", "notify-fixed"):
        jobs[name]["needs"].append("test-windows")
    named_step(jobs["ci-status"], "Check results")["env"]["WINDOWS_RESULT"] = (
        "${{ needs.test-windows.result }}"
    )
    matrix = jobs["test-linux"]["strategy"]["matrix"]
    matrix["arch"].append("arm")
    matrix["include"] = list(copy.deepcopy(UNIT_BASELINE_INCLUDES).values())
    assert_workflow_preserved(baseline, current, PIPELINE)
    matrix["include"].append(dict(UNIT_BASELINE_INCLUDES["x86"], java="26"))
    expect_failure(lambda: assert_workflow_preserved(baseline, current, PIPELINE),
                   "baseline adds x86 JDK 26 include", "unexpected unit baseline matrix include entries")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--base", help="verify preservation after approved migrations from this Git ref")
    parser.add_argument("--self-test", action="store_true",
                        help="run lasting checks and their negative controls")
    arguments = parser.parse_args()

    check_normal()
    if arguments.base:
        check_baseline(arguments.base)
    if arguments.self_test:
        check_negative_controls()
    print("runner migration contract checks passed")


if __name__ == "__main__":
    main()
