#!/usr/bin/env python3
"""Fail a workflow when required Maven test reports are missing or unsuccessful."""

import argparse
from fnmatch import fnmatchcase
import pathlib
import sys
import xml.etree.ElementTree as ET

REPORT_PATTERNS = {
    "failsafe": "**/target/failsafe-reports/TEST-*.xml",
    "surefire": "**/target/surefire-reports/TEST-*.xml",
}
COUNT_ATTRIBUTES = ("tests", "failures", "errors", "skipped")
# Every module, including copied TinkerPop modules, uses these four IT source patterns.
EXPECTED_TEST_PATTERNS = {
    "failsafe": (
        "**/src/test/java/**/IT*.java",
        "**/src/test/java/**/*IT.java",
        "**/src/test/java/**/*ITCase.java",
        "**/src/test/java/**/*IntegrateTest.java",
    ),
}


def workflow_error(message):
    """Emit a GitHub Actions error annotation."""
    message = str(message).replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")
    print(f"::error::{message}")


def required_kinds(values):
    """Expand repeated and comma-separated report kind arguments."""
    kinds = []
    for value in values:
        for kind in value.split(","):
            kind = kind.strip().lower()
            if kind not in REPORT_PATTERNS:
                raise argparse.ArgumentTypeError(
                    f"unknown report kind '{kind}'. Choose failsafe or surefire"
                )
            if kind not in kinds:
                kinds.append(kind)
    if not kinds:
        raise argparse.ArgumentTypeError("at least one report kind is required")
    return kinds


def suite_elements(root):
    """Return every suite represented by a report document."""
    if root.tag == "testsuite":
        return [root]
    if root.tag == "testsuites":
        return list(root.iter("testsuite"))
    raise ValueError(f"unexpected root element <{root.tag}>")


def module_identity(module_dir, root):
    """Return a stable module identity relative to the scan root."""
    relative = module_dir.relative_to(root)
    return relative.as_posix() if relative.parts else "."


def expected_modules(root, kind):
    """Find built modules that contain integration test sources."""
    patterns = EXPECTED_TEST_PATTERNS.get(kind)
    if patterns is None:
        return set()

    # Failsafe matches class names case-sensitively even when Windows globbing does not.
    names = tuple(pattern.rsplit("/", 1)[-1] for pattern in patterns)
    modules = set()
    for test_source in root.glob("**/src/test/java/**/*"):
        if not any(fnmatchcase(test_source.name, name) for name in names):
            continue
        if not test_source.is_file():
            continue
        relative = test_source.relative_to(root)
        parts = relative.parts
        if "target" in parts:
            continue
        for index in range(len(parts) - 2):
            if parts[index : index + 3] == ("src", "test", "java"):
                module_dir = root.joinpath(*parts[:index])
                # A stale target from an earlier local build can create a false expectation.
                # Continuous integration checkout removes untracked directories before each run.
                if module_dir.joinpath("target").is_dir():
                    modules.add(module_identity(module_dir, root))
                break
    return modules


def report_module(path, root):
    """Identify the module from the directory containing the report target."""
    target_dir = path.parent.parent
    if target_dir.name != "target":
        raise ValueError(f"report is not below a target directory: {path}")
    return module_identity(target_dir.parent, root)


def parse_report(path):
    """Parse one report and return its suites with validated counts."""
    root = ET.parse(path).getroot()
    suites = []
    for suite in suite_elements(root):
        counts = {}
        for attribute in COUNT_ATTRIBUTES:
            raw_value = suite.get(attribute, "0")
            value = int(raw_value)
            if value < 0:
                raise ValueError(f"negative {attribute} count '{raw_value}'")
            counts[attribute] = value

        # Report writers normally provide aggregate attributes.
        # Nested elements keep the gate safe when those aggregates are incomplete.
        counts["failures"] = max(
            counts["failures"], sum(1 for _ in suite.iter("failure"))
        )
        counts["errors"] = max(
            counts["errors"], sum(1 for _ in suite.iter("error"))
        )
        suites.append((suite.get("name") or str(path), counts))
    if not suites:
        raise ValueError("report contains no test suites")
    return suites


def main(argv=None):
    parser = argparse.ArgumentParser(
        description="Verify required Surefire and Failsafe XML reports"
    )
    parser.add_argument(
        "--root",
        required=True,
        type=pathlib.Path,
        metavar="DIRECTORY",
        help="Directory where report and module scanning starts.",
    )
    parser.add_argument(
        "--require",
        action="append",
        required=True,
        metavar="KIND",
        help="Required report kind. Repeat it or use commas for failsafe and surefire.",
    )
    parser.add_argument(
        "--expected-modules",
        metavar="MODULES",
        help="Comma-separated required Failsafe modules instead of inferred built modules.",
    )
    parser.add_argument(
        "--require-failsafe-classes",
        metavar="CLASSES",
        help="Require a non-skipped Failsafe test in each comma-separated qualified class.",
    )
    parser.add_argument(
        "--allow-missing-module",
        action="append",
        default=[],
        metavar="MODULE",
        help="Allow one expected module to omit reports. Repeat for more modules.",
    )
    args = parser.parse_args(argv)
    if not args.root.exists():
        parser.error(f"scan root does not exist: {args.root}")
    if not args.root.is_dir():
        parser.error(f"scan root is not a directory: {args.root}")

    try:
        kinds = required_kinds(args.require)
    except argparse.ArgumentTypeError as error:
        parser.error(str(error))
    if args.expected_modules is not None:
        if "failsafe" not in kinds:
            parser.error("--expected-modules requires failsafe")
        selected = args.expected_modules.split(",")
        if any(not name or name.strip() != name for name in selected):
            parser.error("--expected-modules requires nonempty module names")
        if len(selected) != len(set(selected)):
            parser.error("--expected-modules contains duplicate module names")

    missing_classes = None
    if args.require_failsafe_classes is not None:
        if "failsafe" not in kinds:
            parser.error("--require-failsafe-classes requires failsafe")
        classes = args.require_failsafe_classes.split(",")
        if any(not all(part.isidentifier() for part in name.split(".")) or "." not in name
               for name in classes):
            parser.error("--require-failsafe-classes requires qualified class names")
        missing_classes = set(classes)

    totals = {attribute: 0 for attribute in COUNT_ATTRIBUTES}
    report_total = 0
    suite_total = 0
    failed = False
    failing_suites = []
    tests_by_kind = {kind: 0 for kind in REPORT_PATTERNS}
    parse_failed_by_kind = {kind: False for kind in REPORT_PATTERNS}
    executed_by_module = {}

    root = args.root.resolve()
    reports_by_kind = {
        kind: sorted(root.glob(pattern))
        for kind, pattern in REPORT_PATTERNS.items()
    }
    for kind in kinds:
        if not reports_by_kind[kind]:
            workflow_error(f"No {kind} test reports were found.")
            failed = True

    # Required kinds control presence checks, while every discovered report controls success.
    for kind, paths in reports_by_kind.items():
        if paths:
            print(f"Found {len(paths)} {kind} report file(s).")
        report_total += len(paths)
        for path in paths:
            try:
                suites = parse_report(path)
            except (ET.ParseError, OSError, ValueError) as error:
                workflow_error(f"Unable to parse {path}: {error}")
                parse_failed_by_kind[kind] = True
                failed = True
                continue

            suite_total += len(suites)
            for suite_name, counts in suites:
                tests_by_kind[kind] += counts["tests"]
                if kind == "failsafe":
                    module = report_module(path, root)
                    # Count executions across all suites in one module, not across peers.
                    # Failures and errors are executions. Only skipped tests are excluded.
                    executed = max(0, counts["tests"] - counts["skipped"])
                    executed_by_module[module] = executed_by_module.get(module, 0) + executed
                    if executed and missing_classes:
                        missing_classes.discard(suite_name)
                for attribute, value in counts.items():
                    totals[attribute] += value
                if counts["failures"] > 0 or counts["errors"] > 0:
                    failing_suites.append(
                        (suite_name, path, counts["failures"], counts["errors"])
                    )

    allowed_missing_modules = set(args.allow_missing_module)
    for kind in kinds:
        if (
            reports_by_kind[kind]
            and not parse_failed_by_kind[kind]
            and tests_by_kind[kind] == 0
        ):
            workflow_error(f"Required {kind} reports contained zero tests.")
            failed = True

        reporting_modules = {
            report_module(path, root) for path in reports_by_kind[kind]
        }
        # Selected PR runs must not expect reports from dependency-only installs.
        # Default inference stays unchanged for nightly and other callers.
        expected = (
            set(selected)
            if kind == "failsafe" and args.expected_modules is not None
            else expected_modules(root, kind)
        )
        missing_modules = sorted(expected - reporting_modules - allowed_missing_modules)
        if missing_modules:
            workflow_error(
                f"Required {kind} reports are missing for expected module(s): "
                f"{', '.join(missing_modules)}."
            )
            failed = True

        if kind == "failsafe":
            idle_modules = sorted(
                module for module in expected & reporting_modules
                if executed_by_module.get(module, 0) == 0
            )
            if idle_modules:
                workflow_error(
                    "Required failsafe reports contained no non-skipped tests for "
                    f"expected module(s): {', '.join(idle_modules)}."
                )
                failed = True

    if missing_classes:
        workflow_error(
            f"No non-skipped Failsafe tests ran in required class(es): "
            f"{', '.join(sorted(missing_classes))}."
        )
        failed = True

    if failing_suites:
        failed = True
        for suite_name, path, failures, errors in failing_suites:
            workflow_error(
                f"Suite {suite_name} in {path} reported "
                f"{failures} failure(s) and {errors} error(s)."
            )

    print(
        f"Verified {report_total} report file(s) and {suite_total} suite(s): "
        f"{totals['tests']} test(s), {totals['failures']} failure(s), "
        f"{totals['errors']} error(s), and {totals['skipped']} skipped."
    )
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
