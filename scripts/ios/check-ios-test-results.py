#!/usr/bin/env python3
"""Require an actual, complete, nonempty XCTest result, without fixed counts."""
import argparse
import json
from pathlib import Path
import subprocess
import sys


def validate(summary):
    if not isinstance(summary, dict):
        raise ValueError('XCTest summary must be an object')
    counts = {}
    for key in ('totalTestCount', 'passedTests', 'failedTests', 'skippedTests'):
        value = summary.get(key)
        if type(value) is not int or value < 0:
            raise ValueError(f'XCTest summary has no valid {key}: {value!r}')
        counts[key] = value
    if summary.get('result') != 'Passed':
        raise ValueError(f"XCTest run did not pass: {summary.get('result')!r}")
    if counts['totalTestCount'] == 0:
        raise ValueError('XCTest run executed no tests')
    if counts['failedTests'] or counts['skippedTests']:
        raise ValueError(f'XCTest run contains failed/skipped tests: {counts}')
    if counts['passedTests'] != counts['totalTestCount']:
        raise ValueError(f'XCTest run has missing or non-passing results: {counts}')
    # Expected failures still represent unverified behavior, not a green gate.
    expected = summary.get('expectedFailures', 0)
    if type(expected) is not int or expected != 0:
        raise ValueError(f'XCTest run contains expected failures: {expected!r}')
    return counts['passedTests']


def test_identifier(identifier, suite=None):
    if not isinstance(identifier, str) or not identifier:
        raise ValueError(f"Invalid XCTest test identifier: {identifier!r}")
    identifier = identifier.removeprefix("AnaUITests/").removeprefix("AnaUITests.").removesuffix("()")
    if "/" not in identifier and isinstance(suite, str):
        identifier = f"{suite.removeprefix('AnaUITests.')}/{identifier}"
    if len(identifier.split("/")) != 2:
        raise ValueError(f"Expected an XCTest class and method: {identifier!r}")
    return identifier


def passed_test_identifiers(report):
    passed = set()

    def visit(nodes, is_ui_bundle=False, suite=None):
        for node in nodes:
            kind = node.get("nodeType")
            if kind == "Test Case":
                if not is_ui_bundle:
                    raise ValueError("An iOS UI shard executed a test outside AnaUITests")
                identifier = test_identifier(node.get("nodeIdentifier"), suite)
                if node.get("result") != "Passed" or identifier in passed:
                    raise ValueError(f"Non-passing or duplicate XCTest result: {identifier}")
                passed.add(identifier)
            else:
                current_bundle = is_ui_bundle
                if kind in ("UI test bundle", "Unit test bundle"):
                    current_bundle = kind == "UI test bundle" and node.get("name") in ("AnaUITests", "AnaUITests.xctest")
                current_suite = node.get("name") if kind == "Test Suite" else suite
                visit(node.get("children", []), current_bundle, current_suite)

    visit(report["testNodes"])
    return passed


def report_json(bundle, detail):
    return subprocess.run(
        ['xcrun', 'xcresulttool', 'get', 'test-results', detail, '--path', str(bundle)],
        check=True, capture_output=True, text=True, timeout=60).stdout


def check(bundle, selection=None):
    if not bundle.is_dir():
        raise ValueError(f'XCTest result bundle is missing: {bundle}')
    # Emit the actual report so rejected results remain diagnosable in CI logs.
    summary = report_json(bundle, "summary")
    print(summary, flush=True)
    count = validate(json.loads(summary))
    if selection is not None:
        if not isinstance(selection, dict) or selection.keys() not in ({"include"}, {"exclude"}):
            raise ValueError("An iOS UI shard must define either inclusion or exclusion tests")
        selected = next(iter(selection.values()))
        if not isinstance(selected, list) or not selected:
            raise ValueError("An iOS UI shard has no test filters")
        identifiers = {test_identifier(test) for test in selected}
        actual = passed_test_identifiers(json.loads(report_json(bundle, "tests")))
        if len(actual) != count:
            raise ValueError(f"XCTest summary reported {count} tests but detailed results contained {len(actual)}")
        if "include" in selection and identifiers != actual:
            raise ValueError(f"Unexpected XCTest results, missing: {sorted(identifiers - actual)}, "
                             f"unselected: {sorted(actual - identifiers)}")
        if "exclude" in selection and (overlap := identifiers & actual):
            raise ValueError(f"The gallery shard executed navigation tests: {sorted(overlap)}")
    return count


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('bundle', type=Path)
    parser.add_argument('--test-selection', type=Path)
    args = parser.parse_args()
    try:
        selection = json.loads(args.test_selection.read_text()) if args.test_selection else None
        if args.test_selection and selection is None:
            raise ValueError("An iOS UI shard has no test selection")
        passed = check(args.bundle, selection)
    except (ValueError, OSError, subprocess.SubprocessError) as error:
        print(f'iOS result verification failed: {error}', file=sys.stderr)
        if isinstance(error, subprocess.CalledProcessError) and error.stderr:
            print(error.stderr, file=sys.stderr)
        return 1
    print(f'iOS result verified: {passed} passed; no skipped or failed tests')
    return 0


if __name__ == '__main__':
    sys.exit(main())
