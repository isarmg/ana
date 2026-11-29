#!/usr/bin/env python3
import copy
import hashlib
import importlib.util
import os
from pathlib import Path
import stat
import tempfile
import tomllib
import unittest
import zipfile

ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location('release_ci', ROOT / 'scripts/release/check-release-ci.py')
ci = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ci)
SHA = 'a' * 40
REPO = 'isarmg/ana'


def run(run_id=10, **changes):
    return dict(id=run_id, head_sha=SHA, event='push', status='completed',
                conclusion='success', run_attempt=1,
                head_repository={'full_name': REPO}) | changes


class ReleaseCITests(unittest.TestCase):
    def check(self, runs=None, jobs=None, current=None):
        runs = [run()] if runs is None else runs
        jobs = [dict(name=name, status='completed', conclusion='success')
                for name in sorted(ci.REQUIRED_JOBS)] if jobs is None else jobs
        calls = []

        def get(path):
            calls.append(path)
            if '/workflows/' in path:
                self.assertIn('head_sha=' + SHA, path)
                self.assertNotIn('status=success', path)
                return {'workflow_runs': copy.deepcopy(runs)}
            if '/jobs?' in path:
                self.assertIn('filter=latest', path)
                page = int(path.rsplit('page=', 1)[1])
                return {'jobs': copy.deepcopy(jobs[(page - 1) * 100:page * 100])}
            return copy.deepcopy(current or max(runs, key=lambda item: item['id']))

        result = ci.require_ci(get, REPO, SHA)
        return result, calls

    def test_exact_commit_complete_run_succeeds(self):
        self.assertEqual(self.check()[0], 10)

    def test_no_run_wrong_sha_pr_and_foreign_repository_fail(self):
        for candidate in ([], [run(head_sha='b' * 40)], [run(event='pull_request')],
                          [run(head_repository={'full_name': 'fork/ana'})]):
            with self.subTest(candidate=candidate), self.assertRaises(ValueError):
                self.check(runs=candidate)

    def test_newer_failure_or_pending_run_cannot_borrow_old_success(self):
        for status, conclusion in [('completed', 'failure'), ('completed', 'cancelled'),
                                   ('completed', 'skipped'), ('in_progress', None)]:
            with self.subTest(conclusion=conclusion), self.assertRaises(ValueError):
                self.check(runs=[run(), run(11, status=status, conclusion=conclusion)])

    def test_required_jobs_must_all_execute_successfully(self):
        good = [dict(name=name, status='completed', conclusion='success')
                for name in sorted(ci.REQUIRED_JOBS)]
        for name in ci.REQUIRED_JOBS:
            for conclusion in ('skipped', 'cancelled', 'failure', None):
                jobs = copy.deepcopy(good)
                next(job for job in jobs if job['name'] == name)['conclusion'] = conclusion
                with self.subTest(name=name, conclusion=conclusion), self.assertRaises(ValueError):
                    self.check(jobs=jobs)
            with self.assertRaises(ValueError):
                self.check(jobs=[job for job in good if job['name'] != name])

    def test_jobs_are_paginated(self):
        extra = [dict(name='other-' + str(i), status='completed', conclusion='success') for i in range(100)]
        required = [dict(name=name, status='completed', conclusion='success') for name in ci.REQUIRED_JOBS]
        _, calls = self.check(jobs=extra + required)
        self.assertTrue(any('page=2' in path for path in calls))

    def test_concurrent_rerun_or_changed_head_is_rejected(self):
        for current in [run(run_attempt=2), run(status='in_progress', conclusion=None), run(head_sha='b' * 40)]:
            with self.subTest(current=current), self.assertRaises(ValueError):
                self.check(current=current)

    def test_release_depends_on_ci_and_all_checkouts_use_immutable_sha(self):
        release = (ROOT / '.github/workflows/release.yml').read_text()
        validate = release.split('  validate:', 1)[1].split('\n  android:', 1)[0]
        self.assertIn('actions: read', validate)
        self.assertIn('fetch-tags: true', validate)
        self.assertIn('python3 scripts/release/check-release-ci.py --sha "$(git rev-parse HEAD)"', validate)
        self.assertIn('needs: validate', release.split('\n  android:', 1)[1].split('\n  ios:', 1)[0])
        self.assertIn('needs: validate', release.split('\n  ios:', 1)[1].split('\n  publish:', 1)[0])
        self.assertEqual(release.count('ref: ${{ github.sha }}'), 4)
        self.assertNotIn('ref: ${{ env.RELEASE_TAG }}', release)

    def test_ios_release_only_builds_the_device_slice(self):
        release = (ROOT / '.github/workflows/release.yml').read_text()
        ios = release.split('\n  ios:', 1)[1].split('\n  publish:', 1)[0]
        self.assertIn('targets: aarch64-apple-ios\n', ios)
        self.assertNotIn('aarch64-apple-ios-sim', ios)
        self.assertIn('run: ./scripts/build-ios-rust.sh device\n', ios)
        self.assertNotIn('run: ./scripts/build-ios-rust.sh\n', ios)

    def test_release_manifest_accepts_the_product_identity(self):
        path = ROOT / 'tools/release-support/scripts/release_manifest.py'
        spec = importlib.util.spec_from_file_location('delivery_manifest', path)
        manifest = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(manifest)
        product = tomllib.loads((ROOT / 'ana-client.toml').read_text())['product_id']
        version = tomllib.loads((ROOT / 'Cargo.toml').read_text())['workspace']['package']['version']
        self.assertEqual(manifest.identity(product, version, SHA, 'aarch64-apple-ios')['product'], product)


class ReleaseBinaryTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        path = ROOT / 'tools/release-support/scripts/release_sbom.py'
        spec = importlib.util.spec_from_file_location('release_binary', path)
        cls.inventory = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(cls.inventory)

    # A Java 8 class with this_class = Example, super_class = Object and no members.
    class_bytes = bytes.fromhex(
        'cafebabe0000003400050100074578616d706c650700010100106a6176612f6c616e672f4f626a656374'
        '0700030021000200040000000000000000'
    )

    @unittest.skipIf(os.name == 'nt', 'creating physical symlinks may require administrator privileges')
    def test_release_tree_rejects_file_and_directory_symlinks(self):
        with tempfile.TemporaryDirectory() as directory:
            stage = Path(directory).resolve()
            (stage / 'subdir').mkdir()
            (stage / 'subdir' / 'payload').write_bytes(b'payload')
            alias = stage / 'alias'
            for target in ('subdir/payload', 'subdir'):
                with self.subTest(target=target):
                    alias.symlink_to(target, target_is_directory=target == 'subdir')
                    with self.assertRaisesRegex(ValueError, 'does not permit package symbolic links'):
                        self.inventory.files(stage)
                    alias.unlink()

    def test_runtime_archive_entry_cannot_be_a_symbolic_link(self):
        with tempfile.TemporaryDirectory() as directory:
            stage = Path(directory).resolve()
            package = stage / 'app.apk'
            entry = zipfile.ZipInfo('lib/arm64-v8a/libana_mobile.so')
            entry.create_system = 3
            entry.external_attr = (stat.S_IFLNK | 0o777) << 16
            target = b'other-library.so'
            with zipfile.ZipFile(package, 'w') as archive:
                archive.writestr(entry, target)
            with self.assertRaisesRegex(ValueError, 'archive entry is not a bounded regular file'):
                self.inventory.verify_file({'path': package.name, 'archive_entry': entry.filename,
                    'sha256': hashlib.sha256(target).hexdigest()}, stage, self.inventory.files(stage))

    def test_classfile_with_binary_suffix_does_not_require_native_coverage(self):
        with tempfile.TemporaryDirectory() as directory:
            stage = Path(directory)
            standalone = stage / 'DebugProbesKt.bin'
            standalone.write_bytes(self.class_bytes)
            self.assertIsNone(self.inventory.import_requirements(standalone))
            package = stage / 'app.apk'
            with zipfile.ZipFile(package, 'w', compression=zipfile.ZIP_DEFLATED) as archive:
                archive.writestr(standalone.name, self.class_bytes)
            self.assertEqual(self.inventory.archived_import_requirements(
                stage, package.name, set(), self.inventory.digest(package)), [])

    def test_native_and_malformed_ambiguous_payloads_require_archive_coverage(self):
        fat_macho = bytes.fromhex('cafebabe000000010100000c000000000000001c0000002000000000cffaedfe') + bytes(28)
        for name, contents in (
            ('universal.bin', fat_macho),
            ('truncated.bin', self.class_bytes[:-1]),
            ('trailing-bytes.bin', self.class_bytes + b'payload'),
            ('native-disguised.class', b'\x7fELF'),
        ):
            with self.subTest(name=name), tempfile.TemporaryDirectory() as directory:
                stage = Path(directory)
                package = stage / 'app.apk'
                with zipfile.ZipFile(package, 'w', compression=zipfile.ZIP_DEFLATED) as archive:
                    archive.writestr(name, contents)
                with self.assertRaisesRegex(ValueError, 'embedded native binary is not bound'):
                    self.inventory.archived_import_requirements(stage, package.name, set(), self.inventory.digest(package))


if __name__ == '__main__':
    unittest.main()
