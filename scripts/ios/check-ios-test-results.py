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

    def visit(nodes, suite=None):
        for node in nodes:
            if node.get("nodeType") == "Test Case":
                identifier = test_identifier(node.get("nodeIdentifier"), suite)
                if node.get("result") != "Passed" or identifier in passed:
                    raise ValueError(f"Non-passing or duplicate XCTest result: {identifier}")
                passed.add(identifier)
            else:
                current_suite = node.get("name") if node.get("nodeType") == "Test Suite" else suite
                visit(node.get("children", []), current_suite)

    visit(report["testNodes"])
    return passed


def report_json(bundle, detail):
    return subprocess.run(
        ['xcrun', 'xcresulttool', 'get', 'test-results', detail, '--path', str(bundle)],
        check=True, capture_output=True, text=True, timeout=60).stdout


def check(bundle, expected_tests=None):
    if not bundle.is_dir():
        raise ValueError(f'XCTest result bundle is missing: {bundle}')
    # Emit the actual report so rejected results remain diagnosable in CI logs.
    summary = report_json(bundle, "summary")
    print(summary, flush=True)
    count = validate(json.loads(summary))
    if expected_tests is not None:
        expected = {test_identifier(test) for test in expected_tests}
        actual = passed_test_identifiers(json.loads(report_json(bundle, "tests")))
        if expected != actual or len(expected) != count:
            raise ValueError(f"Unexpected XCTest results, missing: {sorted(expected - actual)}, "
                             f"unselected: {sorted(actual - expected)}, reported count: {count}")
    return count


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('bundle', type=Path)
    parser.add_argument('--expected-tests', type=Path)
    args = parser.parse_args()
    try:
        expected = json.loads(args.expected_tests.read_text()) if args.expected_tests else None
        passed = check(args.bundle, expected)
    except (ValueError, OSError, subprocess.SubprocessError) as error:
        print(f'iOS result verification failed: {error}', file=sys.stderr)
        if isinstance(error, subprocess.CalledProcessError) and error.stderr:
            print(error.stderr, file=sys.stderr)
        return 1
    print(f'iOS result verified: {passed} passed; no skipped or failed tests')
    return 0


if __name__ == '__main__':
    sys.exit(main())
