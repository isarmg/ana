#!/usr/bin/env python3
"""Verify the actual Android release runtime sources before package signing."""
import argparse
import hashlib
import importlib.util
import json
from pathlib import Path, PurePosixPath
import re
import tempfile
import tomllib

ROOT = Path(__file__).resolve().parents[1]
BUNDLE = ROOT / "third-party/android-maven"
REPOSITORIES = {"google", "central"}


def common():
    spec = importlib.util.spec_from_file_location(
        "ana_runtime_inventory", ROOT / "scripts" / "release-inventory.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def unique(pairs):
    result = {}
    for name, value in pairs:
        if name in result:
            raise ValueError("runtime export repeats a JSON object field")
        result[name] = value
    return result


def file_checksum(path):
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def bundled_files(directory):
    tracked = {}
    for line in (directory / "VENDOR.sha256").read_text(encoding="utf-8").splitlines():
        checksum, separator, name = line.partition("  ")
        path = PurePosixPath(name)
        if (not re.fullmatch(r"[0-9a-f]{64}", checksum) or not separator or path.is_absolute()
                or path.as_posix() != name or ".." in path.parts or "\\" in name or name in tracked):
            raise ValueError("Android Maven bundle contains an invalid checksum entry")
        tracked[name] = checksum
    paths = {path.relative_to(directory).as_posix() for path in directory.rglob("*")
             if path.is_file() or path.is_symlink()}
    if not tracked or paths != tracked.keys() | {"VENDOR.sha256", "README.md"}:
        raise ValueError("Android Maven bundle contents differ from its checksum inventory")
    for name, checksum in tracked.items():
        path = directory / name
        if path.is_symlink() or not path.is_file():
            raise ValueError(f"Android Maven bundle member is not a regular file: {name}")
        if file_checksum(path) != checksum:
            raise ValueError(f"Android Maven bundle checksum does not match: {name}")
    return tracked


def verify_bundled_runtime(document, tracked):
    if (document["format_version"] != 1 or document["configuration"] != "releaseRuntimeClasspath"
            or not document["components"]):
        raise ValueError("expected the actual Android release runtime configuration")
    for component in document["components"]:
        group = component["group"].replace(".", "/")
        if not component["artifacts"]:
            raise ValueError(f"runtime component has no bundled artifacts: {component['id']}")
        for artifact in component["artifacts"]:
            name = PurePosixPath(group, component["name"], component["version"], artifact["filename"])
            checksum = artifact["sha256"]
            matches = [repo for repo in REPOSITORIES if tracked.get(f"{repo}/{name}") == checksum]
            # Raw Gradle module metadata can select a differently named cache
            # copy, e.g. runtime.aar. Verify that copy's bytes against the lock.
            path = Path(artifact["path"])
            if len(matches) != 1 or path.is_symlink() or not path.is_file() or file_checksum(path) != checksum:
                raise ValueError(f"bundled artifact does not match its published identity: {component['id']}")


def verify(export, local_only=False):
    module = common()
    environment = module.clean_environment()
    revision = module.run(["git", "rev-parse", "HEAD"], ROOT, environment)
    version = tomllib.loads((ROOT / "Cargo.toml").read_text())["workspace"]["package"]["version"]
    if (ROOT / "VERSION").read_text().strip() != version:
        raise ValueError("Android runtime inventory version differs from the workspace")
    with tempfile.TemporaryDirectory(prefix="ana-runtime-source-check-") as temporary, module.release_tools():
        root = Path(temporary).resolve(strict=True)
        import gradle_sbom as producer
        document = json.loads(producer.bytes_regular(export, 8 * 1024 * 1024),
                              object_pairs_hook=unique)
        directory = BUNDLE.resolve(strict=True)
        tracked = bundled_files(directory)
        verify_bundled_runtime(document, tracked)
        if local_only:
            print(f"Verified {len(document['components'])} Android runtime components and {len(tracked)} vendored files")
            return
        stage = root / "stage"
        stage.mkdir()
        bom, _ = producer.produce(document, stage, "ana", version, revision)
        components = json.loads(bom.read_text())["components"]
        print(f"Verified {len(components)} actual Android release runtime components, "
              "their original upstream bytes, and upstream license texts")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--export", required=True, type=Path)
    parser.add_argument("--local-only", action="store_true", help="Verify the bundled runtime and checksums offline")
    args = parser.parse_args()
    verify(args.export, args.local_only)


if __name__ == "__main__":
    main()
