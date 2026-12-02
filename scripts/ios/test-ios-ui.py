#!/usr/bin/env python3
"""Run native UI tests with an add-only PhotoKit fixture writer."""
import argparse
import json
from pathlib import Path
import plistlib
import subprocess
import sys


FIXTURE_RUNNER_ID = "org.sarmg.ana.uitests.xctrunner"
NAVIGATION_TESTS = {
    "AnaUITests/NavigationTests/testGalleryPinchChangesPhotoSizeAndRespectsLimits",
    "AnaUITests/NavigationTests/testPhotoPermissionsRemainReachableOnlyInSettings",
    "AnaUITests/NavigationTests/testSettingsSwitchesPersistImmediately",
    "AnaUITests/NavigationTests/testTransfersStartWithTwoCollapsedCapsules",
    "AnaUITests/NavigationTests/testVideoOpensFullScreenPausedAndSupportsSeekingSpeedAndBackupSelection",
}


def select_tests(enumeration, shard):
    if enumeration.get("errors"):
        raise ValueError(f"Xcode reported test enumeration errors: {enumeration['errors']}")
    discovered = {}
    for plan in enumeration["values"]:
        for test in plan.get("disabledTests", []):
            if test["identifier"].startswith("AnaUITests/"):
                raise ValueError(f"Disabled UI test: {test['identifier']}")
        for test in plan["enabledTests"]:
            identifier = test["identifier"]
            key = identifier.removesuffix("()")
            if not key.startswith("AnaUITests/") or key in discovered:
                raise ValueError(f"Unexpected or duplicate UI test: {identifier}")
            discovered[key] = identifier
    if missing := NAVIGATION_TESTS - discovered.keys():
        raise ValueError(f"Xcode did not discover navigation tests: {sorted(missing)}")
    selected = NAVIGATION_TESTS if shard == "navigation" else discovered.keys() - NAVIGATION_TESTS
    if not selected:
        raise ValueError(f"No tests discovered for {shard}")
    return [discovered[key] for key in sorted(selected)]


def prepare_fixture_writer(simulator, runner):
    info_path = runner / "Info.plist"
    with info_path.open("rb") as stream:
        info = plistlib.load(stream)
    if info.get("CFBundleIdentifier") != FIXTURE_RUNNER_ID:
        raise ValueError("The PhotoKit fixture writer must be the simulator UI test runner")
    # Xcode generates the runner app separately from the embedded test bundle.
    info["NSPhotoLibraryAddUsageDescription"] = "Adds one synthetic photo for the Ana gallery UI test."
    with info_path.open("wb") as stream:
        plistlib.dump(info, stream)
    subprocess.run([
        "codesign", "--force", "--sign", "-", "--timestamp=none", "--generate-entitlement-der",
        "--preserve-metadata=identifier,entitlements,flags,requirements", str(runner),
    ], check=True, timeout=120)
    subprocess.run(["xcrun", "simctl", "install", simulator, str(runner)], check=True, timeout=120)
    subprocess.run([
        "xcrun", "simctl", "privacy", simulator, "grant", "photos-add", FIXTURE_RUNNER_ID,
    ], check=True, timeout=120)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("simulator")
    parser.add_argument("result_bundle", type=Path)
    parser.add_argument("shard", choices=("gallery", "navigation"), nargs="?")
    args = parser.parse_args()
    derived_data = Path("clients/ios/DerivedData")
    runner = derived_data / "Build/Products/Debug-iphonesimulator/AnaUITests-Runner.app"
    command = [
        "xcodebuild", "-project", "clients/ios/Ana.xcodeproj",
        "-scheme", "Ana", "-sdk", "iphonesimulator",
        "-destination", f"id={args.simulator}",
        "-derivedDataPath", str(derived_data),
    ]
    selectors = ["-only-testing:AnaUITests"]
    if args.shard:
        inventory = args.result_bundle.with_suffix(".enumerated.json")
        subprocess.run(command + selectors + [
            "-enumerate-tests", "-test-enumeration-style", "flat", "-test-enumeration-format", "json",
            "-test-enumeration-output-path", str(inventory), "test-without-building",
        ], check=True)
        tests = select_tests(json.loads(inventory.read_text()), args.shard)
        args.result_bundle.with_suffix(".tests.json").write_text(json.dumps(tests) + "\n")
        print(f"{args.shard} will run {len(tests)} UI tests: {', '.join(tests)}", flush=True)
        selectors = [f"-only-testing:{test}" for test in tests]
    prepare_fixture_writer(args.simulator, runner)
    return subprocess.run(command + selectors + [
        "-resultBundlePath", str(args.result_bundle), "-collect-test-diagnostics", "never",
        "-parallel-testing-enabled", "NO", "test-without-building",
    ]).returncode


if __name__ == "__main__":
    sys.exit(main())
