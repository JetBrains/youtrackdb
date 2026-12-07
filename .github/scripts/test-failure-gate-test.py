#!/usr/bin/env python3
"""Stand-alone tests for test-failure-gate.py."""

import io
import os
import pathlib
import runpy
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

_DEFAULT_SCRIPT = pathlib.Path(__file__).with_name("test-failure-gate.py")
_SCRIPT = pathlib.Path(os.environ.get("TEST_FAILURE_GATE_SCRIPT", _DEFAULT_SCRIPT)).resolve()
_failures = []


def check(name, condition):
    if condition:
        print(f"  PASS  {name}")
    else:
        print(f"  FAIL  {name}")
        _failures.append(name)


def write_raw_report(root, kind, content, name="ExampleSuite", module_path="module"):
    report_dir = root / module_path / "target" / f"{kind}-reports"
    report_dir.mkdir(parents=True, exist_ok=True)
    report = report_dir / f"TEST-{name}.xml"
    report.write_text(content, encoding="utf-8")
    return report


def write_report(
    root,
    kind,
    name="ExampleSuite",
    tests=1,
    failures=0,
    errors=0,
    skipped=0,
    module_path="module",
):
    content = (
        f'<testsuite name="{name}" tests="{tests}" failures="{failures}" '
        f'errors="{errors}" skipped="{skipped}"></testsuite>'
    )
    return write_raw_report(root, kind, content, name, module_path)


def write_it_source(root, module_path, name="ExampleIT.java"):
    source = root / module_path / "src" / "test" / "java" / name
    source.parent.mkdir(parents=True, exist_ok=True)
    source.write_text("// Integration test fixture.\n", encoding="utf-8")
    return source


def mark_module_built(root, module_path):
    (root / module_path / "target").mkdir(parents=True, exist_ok=True)


def run_gate(
    cwd, *arguments, scan_root=None, include_root=True, summary=None, encoding="utf-8"
):
    command = [sys.executable, str(_SCRIPT)]
    if include_root:
        command.extend(("--root", str(scan_root or cwd)))
    command.extend(arguments)
    env = os.environ.copy()
    env.pop("GITHUB_STEP_SUMMARY", None)
    if summary is not None:
        env["GITHUB_STEP_SUMMARY"] = str(summary)
    env["PYTHONIOENCODING"] = encoding
    return subprocess.run(
        command,
        cwd=cwd,
        capture_output=True,
        encoding=encoding,
        check=False,
        env=env,
    )


def test_allowed_missing_module_suppresses_only_named_module():
    """An allowance suppresses one module while another missing module still fails."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        for module in ("allowed/module", "missing/module", "reporting/module"):
            write_it_source(root, module)
            mark_module_built(root, module)
        write_report(root, "failsafe", module_path="reporting/module")
        result = run_gate(
            root,
            "--require",
            "failsafe",
            "--allow-missing-module",
            "allowed/module",
        )
        check("unallowed missing module exits non-zero", result.returncode != 0)
        check("unallowed missing module is named", "missing/module" in result.stdout)
        check("allowed missing module is omitted", "allowed/module" not in result.stdout)


def test_both_expected_modules_report():
    """Two expected modules pass when both produce required reports."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        for module in ("first", "second"):
            write_it_source(root, module)
            write_report(root, "failsafe", module_path=module)
        result = run_gate(root, "--require", "failsafe")
        check("two reporting expected modules exit zero", result.returncode == 0)
        check("two reporting modules contribute tests", "2 test(s)" in result.stdout)


def test_both_kinds_required_with_one_present():
    """Comma-separated requirements fail when only one report kind exists."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        write_report(root, "surefire")
        result = run_gate(root, "--require", "failsafe,surefire")
        check("one of two kinds exits non-zero", result.returncode != 0)
        check("missing member identifies failsafe", "::error::No failsafe" in result.stdout)


def test_clean_passing_report_set():
    """Clean reports for both required kinds pass and print verified counts."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        write_report(root, "failsafe", name="IntegrationSuite", tests=2)
        write_report(root, "surefire", name="UnitSuite", tests=3)
        result = run_gate(root, "--require", "failsafe", "--require", "surefire")
        check("clean report set exits zero", result.returncode == 0)
        check("clean report set prints counts", "5 test(s)" in result.stdout)


def test_deeply_nested_report():
    """Recursive scanning finds reports below several module directory levels."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        write_report(
            root,
            "failsafe",
            name="DeepSuite",
            tests=2,
            module_path="outer/inner/module",
        )
        result = run_gate(root, "--require", "failsafe")
        check("deeply nested report exits zero", result.returncode == 0)
        check("deeply nested report contributes counts", "2 test(s)" in result.stdout)


def test_expected_module_missing_non_required_kind():
    """A missing expected Failsafe module passes when only Surefire is required."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        write_it_source(root, "integration-only")
        mark_module_built(root, "integration-only")
        write_report(root, "surefire", module_path="unit")
        result = run_gate(root, "--require", "surefire")
        check("non-required missing module exits zero", result.returncode == 0)
        check(
            "non-required kind emits no missing error",
            "missing for expected" not in result.stdout,
        )


def test_expected_module_without_required_report():
    """An expected module without required reports fails and names that module."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        write_it_source(root, "missing")
        mark_module_built(root, "missing")
        write_it_source(root, "reporting")
        write_report(root, "failsafe", module_path="reporting")
        result = run_gate(root, "--require", "failsafe")
        check("missing expected module exits non-zero", result.returncode != 0)
        check("missing expected module is named", "expected module(s): missing" in result.stdout)


def test_failing_optional_kind():
    """Every discovered report controls success even when its kind is not required."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        write_report(root, "failsafe", name="PassingIntegration")
        write_report(root, "surefire", name="FailingUnit", failures=1)
        result = run_gate(root, "--require", "failsafe")
        check("failing optional kind exits non-zero", result.returncode != 0)
        check("failing optional kind names suite", "::error::Suite FailingUnit" in result.stdout)


def test_malformed_xml_file():
    """Malformed Extensible Markup Language content causes a parsing failure."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        report = write_report(root, "surefire")
        report.write_text("not xml", encoding="utf-8")
        result = run_gate(root, "--require", "surefire")
        check("malformed XML exits non-zero", result.returncode != 0)
        check("malformed XML emits annotation", "::error::Unable to parse" in result.stdout)


def test_missing_attribute_with_nested_failure():
    """A nested failure fails when its suite omits aggregate count attributes."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        content = (
            '<testsuite name="NestedFailure">'
            '<testcase name="fails"><failure message="boom"/></testcase>'
            '</testsuite>'
        )
        write_raw_report(root, "failsafe", content, name="NestedFailure")
        result = run_gate(root, "--require", "failsafe")
        check("nested failure without count exits non-zero", result.returncode != 0)
        check("nested failure is counted", "1 failure(s)" in result.stdout)


def test_missing_attribute_with_nested_error():
    """A nested error fails when its suite omits aggregate count attributes."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        content = (
            '<testsuite name="NestedError">'
            '<testcase name="errors"><error message="boom"/></testcase>'
            '</testsuite>'
        )
        write_raw_report(root, "surefire", content, name="NestedError")
        result = run_gate(root, "--require", "surefire")
        check("nested error without count exits non-zero", result.returncode != 0)
        check("nested error is counted", "1 error(s)" in result.stdout)


def test_nested_expected_module_identity():
    """A deeply nested expected module uses its full relative path as identity."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        write_it_source(root, "plugins/nested/module")
        mark_module_built(root, "plugins/nested/module")
        write_it_source(root, "reporting")
        write_report(root, "failsafe", module_path="reporting")
        result = run_gate(root, "--require", "failsafe")
        check("nested missing module exits non-zero", result.returncode != 0)
        check("nested missing module keeps identity", "plugins/nested/module" in result.stdout)


def test_non_numeric_attribute_with_nested_error():
    """A non-numeric aggregate remains invalid when a nested error exists."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        content = (
            '<testsuite name="InvalidCount" tests="1" errors="many">'
            '<testcase name="errors"><error message="boom"/></testcase>'
            '</testsuite>'
        )
        write_raw_report(root, "surefire", content, name="InvalidCount")
        result = run_gate(root, "--require", "surefire")
        check("non-numeric count exits non-zero", result.returncode != 0)
        check("non-numeric count emits annotation", "::error::Unable to parse" in result.stdout)


def test_report_with_errors():
    """A positive error count fails and names the affected suite."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        write_report(root, "surefire", name="ErrorSuite", errors=2)
        result = run_gate(root, "--require", "surefire")
        check("error count exits non-zero", result.returncode != 0)
        check("error annotation names suite", "::error::Suite ErrorSuite" in result.stdout)


def test_report_with_failures():
    """A positive failure count fails and names the affected suite."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        write_report(root, "failsafe", name="FailingSuite", failures=1)
        result = run_gate(root, "--require", "failsafe")
        check("failure count exits non-zero", result.returncode != 0)
        check("failure annotation names suite", "::error::Suite FailingSuite" in result.stdout)


def test_required_kind_absent():
    """A required kind with no files fails and identifies that kind."""
    with tempfile.TemporaryDirectory() as directory:
        result = run_gate(directory, "--require", "failsafe")
        check("absent kind exits non-zero", result.returncode != 0)
        check("absent kind annotation identifies failsafe", "::error::No failsafe" in result.stdout)


def test_required_kind_skipped_tests_only():
    """An expected Failsafe module fails when every declared test is skipped."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        write_it_source(root, "module")
        write_report(
            root,
            "failsafe",
            name="RequiredSkippedSuite",
            tests=3,
            skipped=3,
        )
        result = run_gate(root, "--require", "failsafe")
        check("required skipped-only suite fails", result.returncode == 1)
        check("required skipped-only module is named",
              "no non-skipped tests for expected module(s): module" in result.stdout)
        check("required skipped-only suite prints counts", "3 skipped" in result.stdout)


def test_required_kind_with_zero_tests():
    """A required kind fails when its reports collectively declare zero tests."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        write_report(root, "failsafe", name="EmptyIntegration", tests=0)
        result = run_gate(root, "--require", "failsafe")
        check("required zero-test kind exits non-zero", result.returncode != 0)
        check(
            "required zero-test kind emits annotation",
            "::error::Required failsafe reports contained zero tests." in result.stdout,
        )


def test_skipped_tests_only():
    """A suite containing only skipped tests passes with no failures or errors."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        write_report(root, "surefire", name="SkippedSuite", tests=4, skipped=4)
        result = run_gate(root, "--require", "surefire")
        check("skipped-only suite exits zero", result.returncode == 0)
        check("skipped-only suite prints skipped count", "4 skipped" in result.stdout)


def test_testsuites_wrapper():
    """A testsuites wrapper exposes every nested suite and its aggregate counts."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        content = (
            '<testsuites>'
            '<testsuite name="PassingSuite" tests="2" failures="0" errors="0"/>'
            '<testsuite name="WrappedFailure" tests="1" failures="1" errors="0"/>'
            '</testsuites>'
        )
        write_raw_report(root, "failsafe", content, name="WrappedSuites")
        result = run_gate(root, "--require", "failsafe")
        check("wrapped failing suite exits non-zero", result.returncode != 0)
        check("wrapped failing suite is named", "::error::Suite WrappedFailure" in result.stdout)


def test_truncated_xml_file():
    """A truncated report causes a parsing failure instead of a warning."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        report = write_report(root, "failsafe")
        report.write_text('<testsuite name="CutOff" tests="1">', encoding="utf-8")
        result = run_gate(root, "--require", "failsafe")
        check("truncated XML exits non-zero", result.returncode != 0)
        check("truncated XML emits annotation", "::error::Unable to parse" in result.stdout)


def test_failsafe_recognised_source_names_create_expectations():
    """Each recognised IT name alone requires a report from its built module."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        names = ("ITStartsWith.java", "EndsWithIT.java", "EndsWithITCase.java",
                 "ExampleIntegrateTest.java")
        for index, name in enumerate(names):
            module = f"missing-{index}"
            write_it_source(root, module, name=name)
            mark_module_built(root, module)
        write_report(root, "failsafe", module_path="reporting")
        result = run_gate(root, "--require", "failsafe")
        check("recognised Failsafe names exit non-zero", result.returncode != 0)
        for index, name in enumerate(names):
            check(f"{name} creates an expectation", f"missing-{index}" in result.stdout)


def test_failsafe_source_names_are_case_sensitive():
    """Case variants of the IT patterns do not require reports from built modules."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        names = ("IteratorUtilsTest.java", "Suffixit.java", "SuffixITcase.java",
                 "ExampleIntegratetest.java", "ExampleIT.JAVA")
        for index, name in enumerate(names):
            module = f"case-variant-{index}"
            write_it_source(root, module, name=name)
            mark_module_built(root, module)
        write_it_source(root, "reporting")
        write_report(root, "failsafe", module_path="reporting")
        result = run_gate(root, "--require", "failsafe")
        check("case variants do not create expectations", result.returncode == 0)
        check("case variants do not emit an error", "::error::" not in result.stdout)


def test_integrate_test_only_module_reports():
    """An IntegrateTest-only module needs its own report and cannot hide a failure."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        module = "copied/module"
        write_it_source(root, module, name="WebSocketClientBehaviorIntegrateTest.java")
        mark_module_built(root, module)
        write_report(root, "failsafe", module_path="reporting")
        result = run_gate(root, "--require", "failsafe")
        check("missing IntegrateTest module exits non-zero", result.returncode == 1)
        check("missing IntegrateTest module is named",
              "expected module(s): copied/module" in result.stdout)
        write_report(root, "failsafe", module_path=module)
        result = run_gate(root, "--require", "failsafe")
        check("reporting IntegrateTest module exits zero", result.returncode == 0)
        check("both modules contribute tests", "2 test(s)" in result.stdout)
        write_report(root, "failsafe", module_path=module,
                     name="FailingIntegrateTest", failures=1)
        result = run_gate(root, "--require", "failsafe")
        check("failing IntegrateTest module exits non-zero", result.returncode == 1)
        check("failing IntegrateTest suite is named",
              "::error::Suite FailingIntegrateTest" in result.stdout)


def test_integration_source_directory_creates_no_expectation():
    """A directory with an integration test name does not require a report."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        source = root / "directory-only" / "src" / "test" / "java" / "LooksLikeIT.java"
        source.mkdir(parents=True)
        mark_module_built(root, "directory-only")
        write_report(root, "failsafe", module_path="reporting")
        result = run_gate(root, "--require", "failsafe")
        check("integration-style directory exits zero", result.returncode == 0)
        check("directory module has no missing error", "expected module" not in result.stdout)


def test_integration_source_under_target_creates_no_expectation():
    """A generated integration source under target does not require another report."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        module = "copied/target/generated"
        write_it_source(root, module, name="GeneratedIT.java")
        mark_module_built(root, module)
        write_report(root, "failsafe", module_path="reporting")
        result = run_gate(root, "--require", "failsafe")
        check("generated integration source exits zero", result.returncode == 0)
        check("generated module has no missing error", "expected module" not in result.stdout)


def test_integration_source_without_target_creates_no_expectation():
    """An unbuilt module with an integration source does not require a report."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        write_it_source(root, "unbuilt")
        write_report(root, "failsafe", module_path="reporting")
        result = run_gate(root, "--require", "failsafe")
        check("unbuilt integration module exits zero", result.returncode == 0)
        check("unbuilt module has no missing error", "expected module" not in result.stdout)


def test_it_named_resource_creates_no_expectation():
    """An integration-style file under test resources does not require a report."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        resource = root / "resources-only" / "src" / "test" / "resources" / "FakeIT.java"
        resource.parent.mkdir(parents=True)
        resource.write_text("not a Java source\n", encoding="utf-8")
        mark_module_built(root, "resources-only")
        write_report(root, "failsafe", module_path="reporting")
        result = run_gate(root, "--require", "failsafe")
        check("integration-style resource exits zero", result.returncode == 0)
        check("resource module has no missing error", "expected module" not in result.stdout)


def test_missing_root_option():
    """The command fails clearly when the required scan root option is absent."""
    with tempfile.TemporaryDirectory() as directory:
        result = run_gate(directory, "--require", "failsafe", include_root=False)
        check("missing root exits non-zero", result.returncode != 0)
        check("missing root names required option", "--root" in result.stderr)


def test_non_directory_root():
    """The command rejects a scan root that names a regular file."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        file_path = root / "report-root.txt"
        file_path.write_text("not a directory\n", encoding="utf-8")
        result = run_gate(root, "--require", "failsafe", scan_root=file_path)
        check("file root exits non-zero", result.returncode != 0)
        check("file root explains directory requirement", "not a directory" in result.stderr)


def test_nonexistent_root():
    """The command rejects a scan root path that does not exist."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        result = run_gate(root, "--require", "failsafe", scan_root=root / "missing")
        check("nonexistent root exits non-zero", result.returncode != 0)
        check("nonexistent root explains absence", "does not exist" in result.stderr)


def test_root_controls_scan_from_different_working_directory():
    """The explicit root produces the same failure from another working directory."""
    with tempfile.TemporaryDirectory() as directory:
        fixture = pathlib.Path(directory)
        root = fixture / "scan-root"
        other_cwd = fixture / "other-cwd"
        root.mkdir()
        other_cwd.mkdir()
        write_it_source(root, "missing")
        mark_module_built(root, "missing")
        write_report(root, "failsafe", module_path="reporting")

        from_root = run_gate(root, "--require", "failsafe")
        from_other = run_gate(other_cwd, "--require", "failsafe", scan_root=root)
        check("root-controlled scans both fail", from_root.returncode == from_other.returncode == 1)
        check(
            "root-controlled scans name module",
            "expected module(s): missing" in from_other.stdout,
        )
        check("root-controlled scan output matches", from_root.stdout == from_other.stdout)


def test_selected_modules_require_each_report():
    """A selected module without a report fails despite a dependency and peer reporting."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        write_it_source(root, "dependency")
        mark_module_built(root, "dependency")
        write_report(root, "failsafe", module_path="selected-a")
        result = run_gate(root, "--require", "failsafe",
                          "--expected-modules", "selected-a,selected-b")
        check("missing selected module fails", result.returncode != 0)
        check("missing selected module named", "expected module(s): selected-b" in result.stdout)
        check("dependency is not expected", "dependency" not in result.stdout)
        write_report(root, "failsafe", module_path="selected-b")
        result = run_gate(root, "--require", "failsafe",
                          "--expected-modules", "selected-a,selected-b")
        check("both selected modules pass", result.returncode == 0)


def test_selected_modules_preserve_failure_checks():
    """A selected list never masks failure, malformed XML or a zero-test report set."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        report = write_report(root, "failsafe", module_path="selected", failures=1)
        args = ("--require", "failsafe", "--expected-modules", "selected")
        result = run_gate(root, *args)
        check("selected suite failure fails", result.returncode != 0)
        report.write_text("invalid xml", encoding="utf-8")
        result = run_gate(root, *args)
        check("selected malformed report fails", result.returncode != 0)
        write_report(root, "failsafe", module_path="selected", tests=0)
        result = run_gate(root, *args)
        check("selected zero-test report fails", result.returncode != 0)
        write_report(root, "surefire", module_path="dependency", errors=1)
        write_report(root, "failsafe", module_path="selected")
        result = run_gate(root, *args)
        check("optional report failure still fails", result.returncode != 0)


def test_expected_failsafe_module_requires_executions_with_passing_peer():
    """Selected and inferred modules must execute tests even when a peer passes."""
    for mode in ("selected", "inferred"):
        for scenario, tests, skipped, expected_code in (
            ("zero", 0, 0, 1),
            ("all-skipped", 25, 25, 1),
            ("some-skipped", 3, 2, 0),
        ):
            with tempfile.TemporaryDirectory() as directory:
                root = pathlib.Path(directory)
                for module in ("gremlin-driver", "gremlin-server"):
                    write_it_source(root, module, name="ExampleIntegrateTest.java")
                write_report(root, "failsafe", module_path="gremlin-server")
                write_report(root, "failsafe", module_path="gremlin-driver",
                             tests=tests, skipped=skipped)
                args = ("--expected-modules", "gremlin-driver,gremlin-server")
                result = run_gate(root, "--require", "failsafe",
                                  *(args if mode == "selected" else ()))
                label = f"{mode} {scenario} module with passing peer"
                check(f"{label} exit code", result.returncode == expected_code)
                if expected_code:
                    check(f"{label} is named",
                          "no non-skipped tests for expected module(s): gremlin-driver."
                          in result.stdout)
                else:
                    check(f"{label} emits no error", "::error::" not in result.stdout)


def test_expected_failsafe_module_aggregates_executions_across_suites():
    """One executing suite satisfies a module even when another suite is all skipped."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        write_it_source(root, "module")
        write_report(root, "failsafe", name="SkippedSuite", tests=2, skipped=2)
        write_report(root, "failsafe", name="ExecutingSuite")
        result = run_gate(root, "--require", "failsafe")
        check("partially skipped module passes across suites", result.returncode == 0)


def test_expected_failsafe_failure_and_error_count_as_executions():
    """Failed and errored tests fail through suite errors, not a missing execution error."""
    for outcome in ("failures", "errors"):
        with tempfile.TemporaryDirectory() as directory:
            root = pathlib.Path(directory)
            write_it_source(root, "module")
            write_report(root, "failsafe", **{outcome: 1})
            result = run_gate(root, "--require", "failsafe")
            check(f"executed {outcome} still fails", result.returncode == 1)
            check(f"executed {outcome} names suite", "::error::Suite" in result.stdout)
            check(f"executed {outcome} is not idle",
                  "no non-skipped tests" not in result.stdout)


def test_allow_missing_module_does_not_allow_skipped_only_reports():
    """A missing-report allowance does not excuse an expected module that skips all tests."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        write_it_source(root, "module")
        write_report(root, "failsafe", tests=1, skipped=1)
        result = run_gate(root, "--require", "failsafe",
                          "--allow-missing-module", "module")
        check("allowed missing module with idle reports fails", result.returncode == 1)
        check("allowed missing idle module is named",
              "no non-skipped tests for expected module(s): module" in result.stdout)


def test_surefire_zero_test_module_with_passing_peer_stays_allowed():
    """Surefire keeps its report-kind total rule without per-module execution checks."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        write_report(root, "surefire", module_path="empty", tests=0)
        write_report(root, "surefire", module_path="passing")
        result = run_gate(root, "--require", "surefire")
        check("Surefire zero-test module with passing peer passes", result.returncode == 0)


def test_selected_modules_invalid_arguments():
    """Empty, malformed and irrelevant module overrides fail before scanning reports."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        write_report(root, "failsafe", module_path="selected")
        for value in ("", ",selected", "selected,", "selected,,other",
                      "selected,selected", " selected"):
            result = run_gate(root, "--require", "failsafe", "--expected-modules", value)
            check(f"reject override {value!r}", result.returncode != 0)
        result = run_gate(root, "--require", "surefire", "--expected-modules", "selected")
        check("reject override without failsafe", result.returncode != 0)
        result = run_gate(root, "--require", "failsafe", "--expected-modules")
        check("reject missing override value", result.returncode != 0)


def test_required_failsafe_classes_must_each_execute():
    """A peer, a namesake, Surefire, or a skipped report cannot satisfy class selection."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory) / "workspace with spaces"
        edge = "edge.BTreeTestIT"
        single = "single.BTreeTestIT"
        args = ("--require", "failsafe", "--expected-modules", "core",
                "--require-failsafe-classes", f"{edge},{single}")
        write_it_source(root, "dependency/module")
        mark_module_built(root, "dependency/module")
        write_report(root, "failsafe", name=edge, module_path="core")
        write_report(root, "surefire", name=single, module_path="core")
        result = run_gate(root, *args)
        check("wrong runner or namesake does not count", result.returncode == 1)
        check("missing class is named", f"required class(es): {single}." in result.stdout)
        write_report(root, "failsafe", name=single, skipped=1, module_path="core")
        result = run_gate(root, *args)
        check("all-skipped selected class fails", result.returncode == 1)
        check("skipped class is named", f"required class(es): {single}." in result.stdout)
        write_report(root, "failsafe", name=single, tests=2, skipped=1, module_path="core")
        check("both classes ran and dependency reports are not required",
              run_gate(root, *args).returncode == 0)


def test_required_failsafe_classes_do_not_mask_suite_failure():
    """The gate still reports a failed suite when both required classes ran."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        edge = "edge.BTreeTestIT"
        single = "single.BTreeTestIT"
        write_report(root, "failsafe", name=edge, failures=1, module_path="core")
        write_report(root, "failsafe", name=single, module_path="core")
        result = run_gate(root, "--require", "failsafe", "--expected-modules", "core",
                          "--require-failsafe-classes", f"{edge},{single}")
        check("executed required class failure exits one", result.returncode == 1)
        check("executed required class failure emits a suite annotation",
              f"::error::Suite {edge} in " in result.stdout
              and "reported 1 failure(s) and 0 error(s)." in result.stdout)
        check("failed required class counts as executed", "required class(es)" not in result.stdout)


def test_required_failsafe_classes_reject_invalid_arguments():
    """The gate rejects an empty or unqualified list and requires Failsafe."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        for kinds, classes in (("failsafe", ""), ("failsafe", "BTreeTestIT"),
                               ("failsafe", "edge.BTreeTestIT,"),
                               ("surefire", "edge.BTreeTestIT")):
            result = run_gate(root, "--require", kinds, "--require-failsafe-classes", classes)
            check(f"reject {kinds} class list {classes!r}",
                  result.returncode == 2 and "--require-failsafe-classes" in result.stderr)


def expected_summary(kinds, result, totals, entries, omitted=None):
    report = f"\n\n### Test failure gate ({kinds})\n\nResult: **{result}**.\n\n{totals}\n\n"
    if not entries:
        return report + "No failed tests were identified.\n"
    report += "Failed tests:\n\n" + "".join(f"    {entry}\n" for entry in entries)
    if omitted:
        report += f"\n{omitted}\n"
    return report


def listed_tests(result):
    return [line for line in result.stdout.splitlines()
            if line.startswith(("Failed test: ", "Failed tests omitted: "))]


def test_lists_counted_cases_from_wrapped_suites():
    """List each failed or errored method once and name its suite when it differs."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        summary = root / "summary.md"
        write_report(root, "surefire", name="UnitSuite")
        write_raw_report(root, "failsafe", """
            <testsuites>
              <testsuite name="example.FailureTest" tests="1" failures="1">
                <testcase name="checksResult" classname="example.FailureTest" time="0.1">
                  <failure message=" &#13;&#10;  First failure  &#10; next line"
                           type="AssertionError">
                    This stack trace must not be used.
                  </failure>
                  <failure message="Another failure on the same test case"/>
                  <rerunFailure message="Second failure" type="AssertionError">
                    <stackTrace>Second stack trace</stackTrace>
                  </rerunFailure>
                </testcase>
              </testsuite>
              <testsuite name="example.ErrorSuite" tests="3" errors="1" skipped="1" flakes="1">
                <testcase name="submitsInSession" classname="example.CaseTest" time="0.1">
                  <error type="IOException">
                    File in use
                    Stack trace on another line
                  </error>
                  <rerunError message="Second error" type="IOException">
                    <stackTrace>Second stack trace</stackTrace>
                  </rerunError>
                </testcase>
                <testcase name="passesOnRetry" classname="example.CaseTest" time="0.1">
                  <flakyFailure message="Initial failure" type="AssertionError">
                    <stackTrace>First stack trace</stackTrace>
                  </flakyFailure>
                  <flakyError message="Initial error" type="IOException">
                    <stackTrace>Second stack trace</stackTrace>
                  </flakyError>
                </testcase>
                <testcase name="notRun" classname="example.CaseTest" time="0">
                  <skipped/>
                </testcase>
              </testsuite>
            </testsuites>
        """)
        result = run_gate(root, "--require", "failsafe,surefire", summary=summary)
        entries = [
            "[failsafe] example.FailureTest.checksResult: failure: First failure",
            "[failsafe] example.CaseTest.submitsInSession (suite: example.ErrorSuite): "
            "error: File in use",
        ]
        totals = ("Verified 2 report file(s) and 3 suite(s): 5 test(s), "
                  "2 failure(s), 1 error(s), and 1 skipped.")
        check("wrapped reports with counted problems exit one", result.returncode == 1)
        check("log lists only counted methods and first attempts",
              listed_tests(result) == [f"Failed test: {entry}" for entry in entries])
        check("summary distinguishes failure and error and shows totals",
              summary.read_text(encoding="utf-8") ==
              expected_summary("failsafe, surefire", "Failed", totals, entries))


def test_nested_case_covers_its_parent_without_duplicating_the_entry():
    """The child owns its case while both suites contribute to the existing totals."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        summary = root / "summary.md"
        report = write_raw_report(root, "surefire", """
            <testsuites>
              <testsuite name="Parent" tests="1">
                <testsuite name="Child" tests="1">
                  <testcase classname="Child" name="m"><failure message="x"/></testcase>
                </testsuite>
              </testsuite>
            </testsuites>
        """)
        path = str(report.resolve()).replace("%", "%25")
        result = run_gate(root, "--require", "surefire", summary=summary)
        entry = "[surefire] Child.m: failure: x"
        totals = ("Verified 1 report file(s) and 2 suite(s): 2 test(s), "
                  "2 failure(s), 0 error(s), and 0 skipped.")
        expected = (
            "Found 1 surefire report file(s).\n"
            f"::error::Suite Parent in {path} reported 1 failure(s) and 0 error(s).\n"
            f"::error::Suite Child in {path} reported 1 failure(s) and 0 error(s).\n"
            f"{totals}\n"
            f"Failed test: {entry}\n"
        )
        check("nested case has one log entry and unchanged suite annotations and totals",
              (result.returncode, result.stdout, result.stderr) == (1, expected, ""))
        check("nested case has one summary entry and no parent fallback",
              summary.read_text(encoding="utf-8") ==
              expected_summary("surefire", "Failed", totals, [entry]))


def test_distinct_cases_with_identical_labels_are_both_listed():
    """A different XML suite with the same class and method adds a second entry."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        summary = root / "summary.md"
        suite = (
            '<testsuite name="Duplicate" tests="1">'
            '<testcase classname="Duplicate" name="same"><error message="x"/></testcase>'
            '</testsuite>'
        )
        write_raw_report(root, "surefire", f"<testsuites>{suite}{suite}</testsuites>")
        result = run_gate(root, "--require", "surefire", summary=summary)
        entries = ["[surefire] Duplicate.same: error: x"] * 2
        totals = ("Verified 1 report file(s) and 2 suite(s): 2 test(s), "
                  "0 failure(s), 2 error(s), and 0 skipped.")
        check("distinct cases with equal labels give two log entries",
              result.returncode == 1 and
              listed_tests(result) == [f"Failed test: {entry}" for entry in entries])
        check("distinct cases with equal labels give two summary entries",
              summary.read_text(encoding="utf-8") ==
              expected_summary("surefire", "Failed", totals, entries))


def test_parser_returns_counts_and_bounded_text_without_xml():
    """Passing and failing reports return only count rows, capped entries, and omissions."""
    parse_report = runpy.run_path(str(_SCRIPT))["parse_report"]
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        passing = write_report(root, "surefire", name="Passing")
        failures = '<testcase name="m"><failure message="x"/></testcase>' * 70
        failing = write_raw_report(
            root, "surefire",
            f'<testsuite name="Failing" tests="70">{failures}</testsuite>'
        )

        def contains_xml(value):
            if isinstance(value, (tuple, list, dict)):
                children = value.items() if isinstance(value, dict) else value
                return any(contains_xml(child) for child in children)
            return isinstance(value, ET.Element)

        passing_result = parse_report(passing, "surefire", 50)
        failing_result = parse_report(failing, "surefire", 50)
        check("parser returns no XML even for a passing report", not contains_xml(passing_result))
        check("parser returns no XML even for a failing report", not contains_xml(failing_result))
        check("one large failing suite returns at most 50 entries and the rest as a count",
              failing_result == (
                  [("Failing", {"tests": 70, "failures": 70, "errors": 0, "skipped": 0})],
                  ["[surefire] Failing.m: failure: x"] * 50, 20,
              ))


def test_reports_a_suite_when_no_test_case_can_be_identified():
    """Attribute-only counts and suite-level errors each get a fallback entry."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        summary = root / "summary.md"
        write_raw_report(root, "surefire", """
            <testsuites>
              <testsuite name="AggregateSuite" tests="2" failures="2">
                <testcase name="notIdentifiable" classname="example.CaseTest"/>
              </testsuite>
              <testsuite name="SetupSuite" tests="1">
                <error message="Suite setup failed"/>
              </testsuite>
            </testsuites>
        """)
        result = run_gate(root, "--require", "surefire", summary=summary)
        entries = [
            "[surefire] AggregateSuite: failure: The report names no test case.",
            "[surefire] SetupSuite: error: The report names no test case.",
        ]
        totals = ("Verified 1 report file(s) and 2 suite(s): 3 test(s), "
                  "2 failure(s), 1 error(s), and 0 skipped.")
        check("suite-level errors and aggregate failures exit one", result.returncode == 1)
        check("log identifies both suites without inventing methods",
              listed_tests(result) == [f"Failed test: {entry}" for entry in entries])
        check("summary identifies both suites without inventing methods",
              summary.read_text(encoding="utf-8") ==
              expected_summary("surefire", "Failed", totals, entries))


def test_report_caps_entries_only_above_the_limit():
    """Both outputs list at most 50 methods and report the exact number omitted."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        entries = [
            f"[surefire] CapSuite.method{i}: failure: mismatch" for i in range(50)
        ]
        for count in (50, 51):
            summary = root / f"summary-{count}.md"
            cases = "".join(
                f'<testcase name="method{i}" classname="CapSuite" time="0">'
                '<failure message="mismatch"/></testcase>' for i in range(count)
            )
            write_raw_report(root, "surefire",
                             f'<testsuite name="CapSuite" tests="{count}">{cases}</testsuite>')
            result = run_gate(root, "--require", "surefire", summary=summary)
            omitted = "Failed tests omitted: 1 (limit: 50)." if count == 51 else None
            expected_log = [f"Failed test: {entry}" for entry in entries]
            if omitted:
                expected_log.append(omitted)
            totals = (f"Verified 1 report file(s) and 1 suite(s): {count} test(s), "
                      f"{count} failure(s), 0 error(s), and 0 skipped.")
            check(f"{count} failures exit one", result.returncode == 1)
            check(f"log list at {count} failures has the exact cutoff and omission",
                  listed_tests(result) == expected_log)
            check(f"summary list at {count} failures has the exact cutoff and omission",
                  summary.read_text(encoding="utf-8") ==
                  expected_summary("surefire", "Failed", totals, entries, omitted))


def test_report_shares_entry_cap_across_suites_and_files():
    """The cap spans one suite in the first file and two in the second file."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        def suite(name, count):
            cases = "".join(
                f'<testcase name="m{i}" classname="{name}"><failure message="x"/></testcase>'
                for i in range(count)
            )
            return f'<testsuite name="{name}" tests="{count}">{cases}</testsuite>'

        write_raw_report(root, "surefire", suite("First", 30), name="A")
        entries = [
            f"[surefire] {name}.m{i}: failure: x"
            for name, count in (("First", 30), ("Second", 10), ("Third", 10))
            for i in range(count)
        ]
        for extra in (0, 1, 3):
            summary = root / f"summary-{extra}.md"
            suites = suite("Second", 10) + suite("Third", 10 + extra)
            write_raw_report(root, "surefire", f"<testsuites>{suites}</testsuites>", name="B")
            result = run_gate(root, "--require", "surefire", summary=summary)
            omitted = f"Failed tests omitted: {extra} (limit: 50)." if extra else None
            expected_log = [f"Failed test: {entry}" for entry in entries]
            if omitted:
                expected_log.append(omitted)
            totals = (f"Verified 2 report file(s) and 3 suite(s): {50 + extra} test(s), "
                      f"{50 + extra} failure(s), 0 error(s), and 0 skipped.")
            check(f"log shares the 50-entry cap across suites and files and omits {extra}",
                  result.returncode == 1 and listed_tests(result) == expected_log)
            check(f"summary shares the 50-entry cap across suites and files and omits {extra}",
                  summary.read_text(encoding="utf-8") ==
                  expected_summary("surefire", "Failed", totals, entries, omitted))


def test_missing_required_report_has_failed_summary_without_entries():
    """A missing report fails the gate and the summary even without test details."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        summary = root / "summary.md"
        result = run_gate(root, "--require", "surefire", summary=summary)
        totals = ("Verified 0 report file(s) and 0 suite(s): 0 test(s), "
                  "0 failure(s), 0 error(s), and 0 skipped.")
        check("missing report exits one without log entries",
              (result.returncode, result.stdout, result.stderr) ==
              (1, f"::error::No surefire test reports were found.\n{totals}\n", ""))
        check("missing report summary says Failed without listing entries",
              summary.read_text(encoding="utf-8") ==
              expected_summary("surefire", "Failed", totals, []))


def test_clean_summary_appends_on_each_call():
    """Two passing calls preserve existing text and each write their required kind."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        summary = root / "summary.md"
        summary.write_text("Existing summary", encoding="utf-8")
        write_report(root, "surefire", tests=3, skipped=1)
        write_report(root, "failsafe", tests=2)
        totals = ("Verified 2 report file(s) and 2 suite(s): 5 test(s), "
                  "0 failure(s), 0 error(s), and 1 skipped.")
        expected = "Existing summary"
        for kind in ("surefire", "failsafe"):
            result = run_gate(root, "--require", kind, summary=summary)
            expected += expected_summary(kind, "Passed", totals, [])
            check(f"clean {kind} gate passes without a log list",
                  result.returncode == 0 and listed_tests(result) == [])
            check(f"clean {kind} report appends the full summary",
                  summary.read_text(encoding="utf-8") == expected)


def test_unset_or_empty_summary_target_emits_no_warning():
    """Local calls keep the same stdout with an unset or empty summary target."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        write_report(root, "surefire")
        expected = (
            "Found 1 surefire report file(s).\n"
            "Verified 1 report file(s) and 1 suite(s): 1 test(s), 0 failure(s), "
            "0 error(s), and 0 skipped.\n"
        )
        for target in (None, ""):
            result = run_gate(root, "--require", "surefire", summary=target)
            check(f"summary target {target!r} needs no file or warning",
                  (result.returncode, result.stdout, result.stderr) == (0, expected, ""))


def test_unwritable_summary_warns_without_changing_exit_status():
    """A missing parent directory adds one escaped warning for either gate result."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        target = root / "missing%" / "summary.md"
        try:
            with target.open("a", encoding="utf-8"):
                raise AssertionError("missing summary directory unexpectedly exists")
        except FileNotFoundError as error:
            warning = "::warning::Unable to write test failure gate report: "
            warning += str(error).replace("%", "%25") + "\n"
        for status in (0, 1):
            write_report(root, "surefire", failures=status)
            baseline = run_gate(root, "--require", "surefire")
            result = run_gate(root, "--require", "surefire", summary=target)
            check(f"unwritable summary preserves exit {status} and adds only one warning",
                  (result.returncode, result.stdout, result.stderr) ==
                  (status, baseline.stdout + warning, ""))


def test_rejected_report_warning_preserves_gate_result():
    """A rejected stdout warning goes to stderr without changing the result or the log."""
    gate_main = runpy.run_path(str(_SCRIPT))["main"]

    class RejectWarning(io.StringIO):
        def write(self, text):
            if text.startswith("::warning::"):
                raise OSError("warning write rejected")
            return super().write(text)

    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        target = root / "missing%" / "summary.md"
        try:
            with target.open("a", encoding="utf-8"):
                raise AssertionError("missing summary directory unexpectedly exists")
        except FileNotFoundError as error:
            escaped = str(error).replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")
            warning = ("::warning::Unable to write test failure gate report: "
                       + escaped.replace("##[", r"##\[") + "\n")

        def invoke(stdout, stderr, summary):
            original_stdout, original_stderr = sys.stdout, sys.stderr
            original_summary = os.environ.get("GITHUB_STEP_SUMMARY")
            try:
                sys.stdout, sys.stderr = stdout, stderr
                if summary is None:
                    os.environ.pop("GITHUB_STEP_SUMMARY", None)
                else:
                    os.environ["GITHUB_STEP_SUMMARY"] = str(summary)
                result = gate_main(["--root", str(root), "--require", "surefire"])
            except OSError as error:
                result = error
            finally:
                sys.stdout, sys.stderr = original_stdout, original_stderr
                if original_summary is None:
                    os.environ.pop("GITHUB_STEP_SUMMARY", None)
                else:
                    os.environ["GITHUB_STEP_SUMMARY"] = original_summary
            return result, stdout.getvalue(), stderr.getvalue()

        for status in (0, 1):
            write_report(root, "surefire", failures=status)
            _, baseline, _ = invoke(io.StringIO(), io.StringIO(), None)
            check(f"rejected stdout warning preserves exit {status} and log and reaches stderr",
                  invoke(RejectWarning(), io.StringIO(), target) == (status, baseline, warning))
        check("rejected warnings on both streams preserve exit 1 and log",
              invoke(RejectWarning(), RejectWarning(), target) == (1, baseline, ""))


def test_summary_preserves_unicode_and_markup_while_log_stays_safe():
    """The Markdown block preserves literal text and cp1252 logs keep commands inert."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        summary = root / "summary.md"
        report = write_raw_report(root, "surefire", f"""
            <testsuite name="MessageSuite" tests="2" errors="2">
              <testcase name="showsMarkup" classname="MessageSuite" time="0">
                <error message="  # Ω &#124; &#96;&#96;&#96; &lt;x&gt; *_  "/>
              </testcase>
              <testcase name="showsCommand" classname="MessageSuite" time="0">
                <error message="::error:: ##[error] {'x' * 400}&#13;&#10;::warning:: hidden"/>
              </testcase>
            </testsuite>
        """)
        result = run_gate(root, "--require", "surefire", summary=summary, encoding="cp1252")
        entries = [
            "[surefire] MessageSuite.showsMarkup: error: # Ω | ``` <x> *_",
            "[surefire] MessageSuite.showsCommand: error: ::error:: ##[error] "
            + "x" * 377 + "...",
        ]
        totals = ("Verified 1 report file(s) and 1 suite(s): 2 test(s), "
                  "0 failure(s), 2 error(s), and 0 skipped.")
        check("non-cp1252 diagnostic preserves the failing gate result", result.returncode == 1)
        check("log keeps a fixed prefix and escapes unsupported characters and legacy commands",
              listed_tests(result) ==
              [r"Failed test: [surefire] MessageSuite.showsMarkup: error: # \u03a9 | ``` <x> *_",
               r"Failed test: [surefire] MessageSuite.showsCommand: error: ::error:: ##\[error] "
               + "x" * 377 + "..."])
        check("only the suite annotation is a workflow command",
              [line for line in result.stdout.splitlines() if line.startswith("::")] ==
              [f"::error::Suite MessageSuite in {report.resolve()}"
               " reported 0 failure(s) and 2 error(s)."])
        check("summary preserves literal markup and Unicode with the same message limit",
              summary.read_text(encoding="utf-8") ==
              expected_summary("surefire", "Failed", totals, entries))


def test_multiline_test_identity_stays_on_one_line_in_each_destination():
    """XML line separators in identities never add an unprefixed log or summary line."""
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        summary = root / "summary.md"
        report = write_raw_report(root, "surefire", """
            <testsuite name="Suite" tests="1">
              <testcase classname="Example&#13;&#10;Test" name="method&#13;&#10;second line">
                <failure message="Mismatch"/>
              </testcase>
            </testsuite>
        """)
        path = str(report.resolve()).replace("%", "%25")
        result = run_gate(root, "--require", "surefire", summary=summary)
        entry = "[surefire] Example Test.method second line (suite: Suite): failure: Mismatch"
        totals = ("Verified 1 report file(s) and 1 suite(s): 1 test(s), "
                  "1 failure(s), 0 error(s), and 0 skipped.")
        expected = (
            "Found 1 surefire report file(s).\n"
            f"::error::Suite Suite in {path} reported 1 failure(s) and 0 error(s).\n"
            f"{totals}\n"
            f"Failed test: {entry}\n"
        )
        check("complete log keeps multiline identities on the prefixed line",
              (result.returncode, result.stdout, result.stderr) == (1, expected, ""))
        check("complete summary keeps multiline identities on the indented line",
              summary.read_text(encoding="utf-8") ==
              expected_summary("surefire", "Failed", totals, [entry]))


def main():
    tests = sorted(
        (
            function
            for name, function in globals().items()
            if name.startswith("test_") and callable(function)
        ),
        key=lambda function: function.__name__,
    )
    for test in tests:
        test()
    if _failures:
        print(f"\n{len(_failures)} check(s) failed.")
        return 1
    print(f"\nAll checks passed across {len(tests)} test function(s).")
    return 0


if __name__ == "__main__":
    sys.exit(main())
