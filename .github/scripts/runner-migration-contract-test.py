#!/usr/bin/env python3
"""Check CI runner placement and test pipeline contracts."""

import argparse
import copy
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
PUSH_TIMEOUT = "${{ " + PUSH_EVENT + " && 480 || 360 }}"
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
MERGE_IF = "success() && github.event_name != 'workflow_dispatch'"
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
    "needs.check-changes.outputs.last_success_sha != needs.check-changes.outputs.current_sha"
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
                "test-linux must allow 480 minutes on pushes and 360 on other events")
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
            check_job_timeout(job, 480 if required_runner else 360, f"{name}:{job_name}")

    pipeline = load_workflow(root, PIPELINE)
    check_unit_pipeline(pipeline)
    integration = load_workflow(root, NIGHTLY)
    assert_true(integration[True] == {
        "workflow_dispatch": None, "schedule": [{"cron": "0 1 * * *"}],
    }, "nightly workflow must run only on schedule or manual start")
    merge = integration["jobs"]["merge-to-main"]
    assert_true(set(merge.get("needs", [])) == MERGE_NEEDS,
                "nightly merge must wait for all three test jobs")
    assert_true(merge.get("if") == MERGE_IF,
                "nightly merge requires success and excludes manual starts")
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
        ("nightly push trigger restored", NIGHTLY, "  workflow_dispatch:\n",
         "  workflow_dispatch:\n  push:\n    branches: [develop]\n",
         "nightly workflow must run only on schedule or manual start"),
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
    ])
    merge_needs = "    needs: [ test-linux, test-windows, integration-arm-windows ]\n"
    merge_guard = f"    if: {MERGE_IF}\n"
    merge_anchor = "  merge-to-main:\n    name: Merge develop into main\n"
    for dependency in sorted(MERGE_NEEDS):
        reduced = merge_needs.replace(f"{dependency}, ", "").replace(f", {dependency}", "")
        mutations.append((f"nightly merge does not wait for {dependency}", NIGHTLY,
                          merge_anchor + merge_needs, merge_anchor + reduced,
                          "nightly merge must wait for all three test jobs"))
    mutations.append(("nightly merge allows manual starts", NIGHTLY,
                      merge_anchor + merge_needs + merge_guard,
                      merge_anchor + merge_needs + "    if: success()\n",
                      "nightly merge requires success and excludes manual starts"))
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

    for job, cap in (("test-linux", 480), ("detect-changes", 360)):
        first = "${{ " + PUSH_EVENT + f" && {cap + 1} || {cap} }}}}"
        second = "${{ " + PUSH_EVENT + f" && {cap} || {cap + 1} }}}}"
        for timeout in (cap + 1, first, second):
            check(f"{job} exceeds timeout cap with {timeout}", f"job timeout exceeds {cap} minutes",
                  lambda jobs: jobs[job].update({"timeout-minutes": timeout}))
    check("unknown job timeout expression", "unsupported job timeout expression",
          lambda jobs: jobs["detect-changes"].update({"timeout-minutes": "${{ vars.TIMEOUT }}"}))
    check("non-push test-linux timeout extended", "test-linux must allow 480 minutes on pushes",
          lambda jobs: jobs["test-linux"].update({"timeout-minutes": 480}))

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
