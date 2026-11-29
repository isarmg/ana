#!/usr/bin/env python3
"""Run native UI tests with an add-only PhotoKit fixture writer."""
from pathlib import Path
import plistlib
import subprocess
import sys


FIXTURE_RUNNER_ID = "org.sarmg.ana.uitests.xctrunner"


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
    simulator, result_bundle = sys.argv[1:]
    derived_data = Path("clients/ios/DerivedData")
    runner = derived_data / "Build/Products/Debug-iphonesimulator/AnaUITests-Runner.app"
    prepare_fixture_writer(simulator, runner)
    command = [
        "xcodebuild", "-project", "clients/ios/Ana.xcodeproj",
        "-scheme", "Ana", "-sdk", "iphonesimulator",
        "-destination", f"id={simulator}",
        "-derivedDataPath", str(derived_data),
        "-only-testing:AnaUITests", "-resultBundlePath", result_bundle,
        "-collect-test-diagnostics", "never", "-parallel-testing-enabled", "NO", "test-without-building",
    ]
    return subprocess.run(command).returncode


if __name__ == "__main__":
    sys.exit(main())
