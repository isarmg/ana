#!/usr/bin/env python3
"""Exercise real Gradle metadata aliases and the pinned Maven byte validator."""
import hashlib
import io
import json
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
import urllib.error
import zipfile
from unittest.mock import patch

import importlib.util

ROOT = Path(__file__).resolve().parents[1]


def archive(name, body):
    return archive_files({name: body})


def archive_files(files):
    output = io.BytesIO()
    with zipfile.ZipFile(output, "w") as value:
        for name, body in files.items():
            value.writestr(name, body)
    return output.getvalue()


class AndroidRuntimeExportTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.temporary = tempfile.TemporaryDirectory(prefix="ana-gradle-export-test-")
        cls.addClassCleanup(cls.temporary.cleanup)
        cls.root = Path(cls.temporary.name).resolve(strict=True)
        spec = importlib.util.spec_from_file_location(
            "ana_export_test_inventory", ROOT / "scripts" / "release-inventory.py")
        cls.common = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(cls.common)
        cls.environment = cls.common.clean_environment()
        cls.enterClassContext(cls.common.release_tools())
        import gradle_sbom
        cls.producer = gradle_sbom
        cls.repository = "https://runtime.example.invalid/maven/"
        cls.coordinate = "org.ana.fixture:runtime-kmp:1.0.0"
        cls.native_entry = "arm64-v8a/libfixture.so"
        cls.native_bytes = b"\x7fELFfixture native member"
        cls.originals = {
            "runtime-kmp-1.0.0.aar": archive_files({
                "classes.jar": archive("Runtime.class", b"fixture class"),
                "jni/" + cls.native_entry: cls.native_bytes,
                "jni/x86_64/libfixture.so": b"\x7fELFfixture for another ABI",
            }),
            "runtime-kmp-1.0.0-features.jar": archive("Feature.class", b"fixture feature\r\n\x1a"),
        }
        cls.sources = {cls.repository + "org/ana/fixture/runtime-kmp/1.0.0/" + name: body
                       for name, body in cls.originals.items()}
        published = cls.root / "repository" / "org/ana/fixture/runtime-kmp/1.0.0"
        published.mkdir(parents=True)
        files = []
        for local, remote in [("runtime.aar", "runtime-kmp-1.0.0.aar"),
                              ("feature.jar", "runtime-kmp-1.0.0-features.jar")]:
            body = cls.originals[remote]
            (published / remote).write_bytes(body)
            files.append({"name": local, "url": remote, "size": len(body),
                          "sha256": hashlib.sha256(body).hexdigest()})
        metadata = {"formatVersion": "1.1",
                    "component": {"group": "org.ana.fixture", "module": "runtime-kmp", "version": "1.0.0"},
                    "variants": [{"name": "androidRuntimeElements-published",
                                  "attributes": {"org.gradle.usage": "java-runtime"}, "files": files}]}
        (published / "runtime-kmp-1.0.0.module").write_text(json.dumps(metadata))
        pom = (
            "<project><!-- do_not_remove: published-with-gradle-metadata -->"
            "<modelVersion>4.0.0</modelVersion><groupId>org.ana.fixture</groupId>"
            "<artifactId>runtime-kmp</artifactId><version>1.0.0</version><packaging>aar</packaging>"
            "<licenses><license><name>Fixture License</name>"
            "<url>https://runtime.example.invalid/LICENSE</url></license></licenses></project>")
        (published / "runtime-kmp-1.0.0.pom").write_text(pom)
        cls.sources[cls.repository + "org/ana/fixture/runtime-kmp/1.0.0/runtime-kmp-1.0.0.pom"] = pom.encode()
        cls.sources["https://runtime.example.invalid/LICENSE"] = b"Published runtime license"
        (cls.root / "settings.gradle").write_text(
            "dependencyResolutionManagement { repositories { maven { url = uri('repository') } } }\n"
            "rootProject.name='android-runtime-source-fixture'\ninclude(':app')\n")
        app = cls.root / "app"
        app.mkdir()
        (app / "build.gradle").write_text(
            "configurations { releaseRuntimeClasspath { canBeResolved=true; canBeConsumed=false; "
            "attributes { attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage, 'java-runtime')) } } }\n"
            "dependencies { releaseRuntimeClasspath 'org.ana.fixture:runtime-kmp:1.0.0' }\n")
        gradle = shutil.which("gradle")
        if gradle is None:
            raise RuntimeError("The real Gradle runtime is required for Android source inventory tests")
        result = subprocess.run(
            [gradle, "--no-daemon", "--offline", "-p", str(cls.root), "-I",
             str(ROOT / "scripts" / "export-android-runtime.gradle"),
             "-PanaRuntimeExport=" + str(cls.root / "export.json"), ":app:exportAnaRuntimeInventory"],
            env=cls.environment, stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=180)
        if result.returncode:
            raise RuntimeError("Real Gradle resolution failed:\n" + result.stdout + result.stderr)
        cls.export = json.loads((cls.root / "export.json").read_text())
        cls.component = cls.export["components"][0]

    def download(self, url, maximum):
        if url not in self.sources:
            raise urllib.error.HTTPError(url, 404, "missing fixture source", {}, None)
        value = self.sources[url]
        self.assertLessEqual(len(value), maximum)
        return value

    def test_real_metadata_aliases_and_classifier_bind_exact_published_bytes(self):
        self.assertEqual(self.export["configuration"], "releaseRuntimeClasspath")
        self.assertEqual([item["id"] for item in self.export["components"]], [self.coordinate])
        self.assertEqual(self.export["root"]["dependencies"], [self.coordinate])
        self.assertEqual({item["filename"] for item in self.component["artifacts"]}, set(self.originals))
        self.assertEqual({Path(item["path"]).name for item in self.component["artifacts"]},
                         {"runtime.aar", "feature.jar"})
        for artifact in self.component["artifacts"]:
            with self.subTest(filename=artifact["filename"]):
                original = self.originals[artifact["filename"]]
                self.assertEqual(Path(artifact["path"]).read_bytes(), original)
                self.assertEqual(artifact["sha256"], hashlib.sha256(original).hexdigest())
                raw, url, repository = self.producer.upstream_artifact(
                    self.component, artifact, [self.repository], self.download)
                self.assertEqual(raw, original)
                self.assertEqual(url, self.repository + "org/ana/fixture/runtime-kmp/1.0.0/" + artifact["filename"])
                self.assertEqual(repository, self.repository)

    def test_cache_filename_unknown_source_and_wrong_upstream_bytes_remain_rejected(self):
        for original in self.component["artifacts"]:
            with self.subTest(filename=original["filename"]):
                for filename in [Path(original["path"]).name, "absent-1.0.0.aar"]:
                    with self.assertRaisesRegex(ValueError, "no declared Maven repository"):
                        self.producer.upstream_artifact(
                            self.component, {**original, "filename": filename}, [self.repository], self.download)
                with self.assertRaisesRegex(ValueError, "no declared Maven repository"):
                    self.producer.upstream_artifact(self.component, original, [self.repository],
                                                    lambda url, maximum: b"different upstream bytes")
                with self.assertRaisesRegex(ValueError, "changed before inventory"):
                    self.producer.upstream_artifact(self.component, {**original, "sha256": "0" * 64},
                                                    [self.repository], self.download)

    def test_media3_receipt_matches_exact_packaged_font_bytes(self):
        producer = self.producer
        font = b"reviewed Roboto subset fixture"
        font_sha = hashlib.sha256(font).hexdigest()
        source = archive(producer.MEDIA3_FONT_ENTRY, font)
        with tempfile.TemporaryDirectory() as temporary, patch.object(producer, "MEDIA3_FONT_SHA256", font_sha):
            stage = Path(temporary).resolve()
            apk = stage / "ana.apk"
            packaged_entry = "res/a.ttf"
            apk.write_bytes(archive(packaged_entry, font))
            notice = b"Reviewed publisher license fixture"
            license_path = "LICENSE.txt"
            (stage / license_path).write_bytes(notice)
            licenses = [{"name": "Apache-2.0", "path": license_path, "sha256": hashlib.sha256(notice).hexdigest()}]

            receipt = producer.media3_font_receipt(source, licenses, [apk])
            self.assertEqual(receipt["files"], [{"path": apk.name, "archive_entry": packaged_entry, "sha256": font_sha}])
            self.assertEqual(receipt["licenses"], licenses)
            self.assertEqual(receipt["source"], {"url": producer.MEDIA3_FONT_SOURCE, "sha256": font_sha})
            self.assertEqual(receipt["dependencies"], ["pkg:maven/androidx.media3/media3-ui@1.9.2"])

            changed = font.replace(b"reviewed", b"modified")
            apk.write_bytes(archive(packaged_entry, changed))
            self.assertIsNone(producer.media3_font_receipt(source, licenses, [apk]))
            with self.assertRaisesRegex(ValueError, "font differs from its reviewed source"):
                producer.media3_font_receipt(archive(producer.MEDIA3_FONT_ENTRY, changed), licenses, [apk])

    def test_packaged_native_library_is_bound_to_verified_aar_and_license(self):
        export = {**self.export, "repositories": [self.repository]}
        for suffix, prefix in [("apk", "lib/"), ("aab", "base/lib/")]:
            with self.subTest(suffix=suffix), tempfile.TemporaryDirectory() as temporary:
                stage = Path(temporary)
                package = stage / ("ana." + suffix)
                native = prefix + self.native_entry
                package.write_bytes(archive_files({native: self.native_bytes,
                    prefix + "arm64-v8a/libana_mobile.so": b"\x7fELFdistinct Cargo runtime"}))
                _, receipts = self.producer.produce(export, stage, "ana", "1.0.0", "a" * 40,
                    packages=[package], download=self.download)
                receipt, = receipts
                source = self.component["artifacts"]
                aar = next(item for item in source if item["filename"].endswith(".aar"))
                self.assertEqual(receipt["source"]["sha256"], aar["sha256"])
                self.assertTrue(receipt["source"]["url"].endswith("/" + aar["filename"]))
                self.assertEqual(receipt["dependencies"], ["pkg:maven/org.ana.fixture/runtime-kmp@1.0.0"])
                self.assertEqual(receipt["files"], [{"path": package.name, "archive_entry": native,
                    "sha256": hashlib.sha256(self.native_bytes).hexdigest()}])
                license_, = receipt["licenses"]
                self.assertEqual((stage / license_["path"]).read_bytes(), b"Published runtime license")

    def test_packaged_native_library_requires_matching_path_and_bytes(self):
        export = {**self.export, "repositories": [self.repository]}
        for entry, body in [(self.native_entry, self.native_bytes + b"tampered"),
                            ("arm64-v8a/libunknown.so", self.native_bytes)]:
            with self.subTest(entry=entry), tempfile.TemporaryDirectory() as temporary:
                stage = Path(temporary)
                apk = stage / "ana.apk"
                apk.write_bytes(archive("lib/" + entry, body))
                with self.assertRaisesRegex(ValueError, "no byte-identical member in a verified runtime AAR"):
                    self.producer.produce(export, stage, "ana", "1.0.0", "a" * 40,
                        packages=[apk], download=self.download)

    def test_bundled_runtime_checks_exact_file_identity_and_bytes(self):
        spec = importlib.util.spec_from_file_location("ana_bundle_check",
            ROOT / "scripts" / "check-android-runtime-inventory.py")
        verifier = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(verifier)
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary).resolve()
            directory = root / "bundle"
            directory.mkdir()
            (directory / "README.md").write_text("fixture bundle")
            component = self.component
            original = component["artifacts"][0]
            name = "central/org/ana/fixture/runtime-kmp/1.0.0/" + original["filename"]
            artifact = directory / name
            artifact.parent.mkdir(parents=True)
            payload = self.originals[original["filename"]]
            artifact.write_bytes(payload)
            (directory / "VENDOR.sha256").write_text(original["sha256"] + "  " + name + "\n")
            tracked = verifier.bundled_files(directory)
            selected = {**original, "path": str(artifact)}
            document = {**self.export, "components": [{**component, "artifacts": [selected]}]}
            verifier.verify_bundled_runtime(document, tracked)

            outside = root / "same-bytes.jar"
            outside.write_bytes(payload)
            selected["path"] = str(outside)
            verifier.verify_bundled_runtime(document, tracked)
            outside.write_bytes(payload + b"unexpected cached bytes")
            with self.assertRaisesRegex(ValueError, "bundled artifact does not match its published identity"):
                verifier.verify_bundled_runtime(document, tracked)

            artifact.write_bytes(payload + b"unexpected edit")
            with self.assertRaisesRegex(ValueError, "bundle checksum does not match"):
                verifier.bundled_files(directory)


if __name__ == "__main__":
    unittest.main()
