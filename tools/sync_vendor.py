#!/usr/bin/env python3
"""Refresh or verify the locked Cargo source included with Ana."""

import argparse
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import tomllib

ROOT = Path(__file__).resolve().parents[1]
REGISTRY = "registry+https://github.com/rust-lang/crates.io-index"

# These paths are specific to the reviewed crate releases. They contain
# upstream tests or the SQLCipher bindings, which Ana does not enable.
OMIT = {
    "tracing-0.1.44": ("test-macros/tests",),
    "libsqlite3-sys-0.39.1": ("sqlcipher",),
    "sqlx-0.9.1": ("tests",),
}
NOTICE = re.compile(r"^(?:licen[cs]e|copying|notice|unlicense)(?:[._-].*)?$", re.I)


def locked_packages():
    lock = tomllib.loads((ROOT / "Cargo.lock").read_text(encoding="utf-8"))
    packages = {}
    for package in lock["package"]:
        if "source" not in package:
            continue
        if package["source"] != REGISTRY or "checksum" not in package:
            raise ValueError("Cargo.lock contains an unsupported package source")
        key = f"{package['name']}-{package['version']}"
        if key in packages:
            raise ValueError(f"Cargo.lock repeats {key}")
        packages[key] = package
    return packages


def paths_and_hashes(directory):
    files = {}
    for path in directory.rglob("*"):
        if path.is_symlink():
            raise ValueError(f"unexpected link in vendored source: {path}")
        if path.is_dir():
            continue
        if not path.is_file():
            raise ValueError(f"unexpected non-file in vendored source: {path}")
        name = path.relative_to(directory).as_posix()
        if name != ".cargo-checksum.json":
            with path.open("rb") as source:
                files[name] = hashlib.file_digest(source, "sha256").hexdigest()
    return files


def inspect_vendor(directory):
    packages = locked_packages()
    entries = {path.name: path for path in directory.iterdir()}
    if directory.is_symlink() or entries.keys() != packages.keys():
        raise ValueError("vendor contents do not match Cargo.lock")

    inventory = []
    for key, path in sorted(entries.items()):
        if path.is_symlink() or not path.is_dir():
            raise ValueError(f"expected a vendored package directory: {path}")
        checksum_path = path / ".cargo-checksum.json"
        if checksum_path.is_symlink() or not checksum_path.is_file():
            raise ValueError(f"missing physical Cargo checksum in {key}")
        checksum = json.loads(checksum_path.read_bytes())
        package = packages[key]
        if checksum.get("package") != package["checksum"]:
            raise ValueError(f"{key} archive checksum differs from Cargo.lock")
        if paths_and_hashes(path) != checksum.get("files"):
            raise ValueError(f"{key} file contents differ from its Cargo checksum")
        manifest = tomllib.loads((path / "Cargo.toml").read_text(encoding="utf-8"))["package"]
        identity = {field: package[field] for field in ("name", "version")}
        if any(manifest[field] != value for field, value in identity.items()):
            raise ValueError(f"{key} Cargo package identity differs")
        license_name = manifest.get("license") or manifest.get("license-file")
        if not license_name:
            raise ValueError(f"{key} lacks Cargo license metadata")
        omitted = list(OMIT.get(key, ()))
        if any((path / item).exists() for item in omitted):
            raise ValueError(f"{key} still contains a reviewed exclusion")
        inventory.append(identity | {
            "license": license_name, "sha256": package["checksum"], "omitted": omitted,
        })
    return inventory


def verify_notices(directory, inventory):
    notices = ROOT / "vendor-notices"
    records = tomllib.loads((notices / "SOURCES.toml").read_text(encoding="utf-8"))["license"]
    missing = set()
    for package in inventory:
        key = f"{package['name']}-{package['version']}"
        crate = directory / key
        manifest = tomllib.loads((crate / "Cargo.toml").read_text(encoding="utf-8"))["package"]
        declared = manifest.get("license-file")
        has_notice = (
            bool(declared and (crate / declared).is_file())
            or any(NOTICE.fullmatch(path.name) or path.name == "LICENSES" for path in crate.iterdir())
            # r-efi's README identifies AUTHORS as its copyright and MIT grant.
            or (key == "r-efi-6.0.0" and (crate / "AUTHORS").is_file())
        )
        if not has_notice:
            missing.add(key)

    if {item["package"] for item in records} != missing:
        raise ValueError("supplemental license sources do not match crates missing notice texts")
    actual = paths_and_hashes(notices)
    actual.pop("SOURCES.toml")
    expected = {f"{item['package']}/{item['file']}": item["sha256"] for item in records}
    if actual != expected or len(records) != len(expected):
        raise ValueError("supplemental license text or checksum changed")


def check():
    recorded = tomllib.loads((ROOT / "VENDOR.toml").read_text(encoding="utf-8"))
    directory = ROOT / "vendor"
    inventory = inspect_vendor(directory)
    if recorded != {"package": inventory}:
        raise ValueError("VENDOR.toml differs from the lock and vendored sources")
    verify_notices(directory, inventory)
    config = tomllib.loads((ROOT / ".cargo/config.toml").read_text(encoding="utf-8"))["source"]
    if config["crates-io"]["replace-with"] != "vendored-sources" or config["vendored-sources"]["directory"] != "vendor":
        raise ValueError("Cargo does not use the checked-in dependency source")
    print(f"Verified {len(recorded['package'])} locked Cargo packages")


def sync():
    with tempfile.TemporaryDirectory(prefix=".vendor-refresh-", dir=ROOT) as temporary:
        temporary = Path(temporary)
        staged = temporary / "vendor"
        subprocess.run(
            ["cargo", "vendor", "--locked", "--versioned-dirs", str(staged)],
            cwd=ROOT, check=True, stdout=subprocess.DEVNULL,
        )
        for name, omissions in OMIT.items():
            directory = staged / name
            if not directory.exists():
                continue
            path = directory / ".cargo-checksum.json"
            catalog = json.loads(path.read_bytes())
            for omission in omissions:
                shutil.rmtree(directory / omission)
                prefix = omission + "/"
                catalog["files"] = {
                    file: digest for file, digest in catalog["files"].items() if not file.startswith(prefix)
                }
            path.write_text(json.dumps(catalog, sort_keys=True, separators=(",", ":")) + "\n", encoding="utf-8")

        inventory = inspect_vendor(staged)
        verify_notices(staged, inventory)
        listing = temporary / "VENDOR.toml"
        rows = ["# Generated by tools/sync_vendor.py from Cargo.lock and verified source."]
        for package in inventory:
            rows.append("\n[[package]]")
            rows.extend(f"{field} = {json.dumps(value, ensure_ascii=False)}" for field, value in package.items())
        listing.write_text("\n".join(rows) + "\n", encoding="utf-8")
        current = ROOT / "vendor"
        previous = temporary / "previous-vendor"
        if current.exists():
            current.rename(previous)
        try:
            staged.rename(current)
            listing.replace(ROOT / "VENDOR.toml")
        except OSError:
            if current.exists():
                current.rename(staged)
            if previous.exists():
                previous.rename(current)
            raise
    check()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="verify source against Cargo.lock without contacting a registry")
    (check if parser.parse_args().check else sync)()


if __name__ == "__main__":
    main()
