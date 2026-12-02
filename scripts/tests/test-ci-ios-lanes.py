#!/usr/bin/env python3
"""Exercise slice builds, the exact aggregate shell, and full test wiring."""
import importlib.util
import itertools
import sys
import os
from pathlib import Path
import plistlib
import re
import shutil
import subprocess
import tempfile
import unittest
from unittest import mock

ROOT = Path(__file__).resolve().parents[2]
WORKFLOW = (ROOT / '.github/workflows/build.yml').read_text()


def job(name):
    return re.search(r'^  ' + name + r':\n(.*?)(?=^  \w+:\n|\Z)',
                     WORKFLOW, re.M | re.S).group(1)


class SliceTests(unittest.TestCase):
    def run_build(self, *args, failure='0', version='1.0.5', simulator_ci=False):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            (root / 'VERSION').write_text(version + '\n')
            (root / 'scripts').mkdir()
            (root / 'bin').mkdir()
            headers = root / 'crates/mobile-ffi/include'
            headers.mkdir(parents=True)
            for name in ['ana_ffi_v1.h', 'module.modulemap']:
                (headers / name).write_text(name)
            script = root / 'scripts/build-ios-rust.sh'
            shutil.copyfile(ROOT / 'scripts/build-ios-rust.sh', script)
            for name in ['cargo', 'xcodebuild']:
                command = root / 'bin' / name
                command.write_text('#!/bin/bash\n'
                                   'printf "%s\\n" "$(basename "$0"):$*" >> "$PROBE_LOG"\n'
                                   'if [[ "$(basename "$0")" == cargo ]]; then exit "$FAIL_CARGO"; fi\n')
                command.chmod(0o755)
            log = root / 'calls'
            env = dict(os.environ, PATH=str(root / 'bin') + os.pathsep + os.environ['PATH'],
                       PROBE_LOG=str(log), FAIL_CARGO=failure)
            env.pop('ANA_IOS_SIMULATOR_CI', None)
            if simulator_ci:
                env['ANA_IOS_SIMULATOR_CI'] = '1'
            result = subprocess.run(['bash', str(script), *args], env=env,
                                    capture_output=True, text=True, timeout=5)
            config = root / 'clients/ios/Vendor/AnaVersion.xcconfig'
            return result.returncode, log.read_text() if log.exists() else '', config.read_text() if config.exists() else None

    def test_each_slice_builds_and_packages_only_its_target(self):
        for mode, target in [('device', 'aarch64-apple-ios'),
                             ('simulator', 'aarch64-apple-ios-sim')]:
            with self.subTest(mode=mode):
                code, log, config = self.run_build(mode)
                self.assertEqual(code, 0)
                self.assertEqual(config, 'MARKETING_VERSION = 1.0.5\nCURRENT_PROJECT_VERSION = 1000005\n')
                lines = log.splitlines()
                self.assertEqual(lines[0], 'cargo:build -p ana-mobile --release --locked --target ' + target)
                self.assertEqual(len(lines), 2)
                self.assertEqual(lines[1].count('-library '), 1)
                self.assertIn('target/' + target + '/release/libana_mobile.a', lines[1])
                self.assertIn('-create-xcframework', lines[1])

    def test_default_and_explicit_all_keep_both_slices(self):
        for args in [(), ('all',)]:
            code, log, _ = self.run_build(*args)
            self.assertEqual(code, 0)
            self.assertEqual(log.count('cargo:build'), 2)
            self.assertEqual(log.count('-library '), 2)

    def test_simulator_ci_optimization_does_not_change_device_release_build(self):
        code, log, _ = self.run_build('all', simulator_ci=True)
        self.assertEqual(code, 0)
        self.assertEqual([line for line in log.splitlines() if line.startswith('cargo:')], [
            'cargo:build -p ana-mobile --release --locked --target aarch64-apple-ios',
            'cargo:build -p ana-mobile --release --locked --target aarch64-apple-ios-sim '
            '--config profile.release.package.ana-core.opt-level=1 '
            '--config profile.release.package.ana-mobile.opt-level=1',
        ])

    def test_invalid_arguments_fail_before_build(self):
        for args in [('invalid',), ('device', 'extra')]:
            code, log, _ = self.run_build(*args)
            self.assertNotEqual(code, 0)
            self.assertEqual(log, '')

    def test_build_failure_stops_packaging(self):
        code, log, config = self.run_build('device', failure='7')
        self.assertEqual(code, 7)
        self.assertNotIn('xcodebuild:', log)
        self.assertIsNone(config)

    def test_version_changes_flow_into_both_xcode_build_configurations(self):
        code, _, config = self.run_build('device', version='2.19.83')
        self.assertEqual(code, 0)
        self.assertEqual(config, 'MARKETING_VERSION = 2.19.83\nCURRENT_PROJECT_VERSION = 2019083\n')
        project = (ROOT / 'clients/ios/project.yml').read_text()
        self.assertIn('configFiles:\n  Debug: Vendor/AnaVersion.xcconfig\n  Release: Vendor/AnaVersion.xcconfig\n', project)

    def test_invalid_version_stops_before_rust_build(self):
        for version in ['1.2', '1.002.3', '1.1000.3', '2148.0.0']:
            with self.subTest(version=version):
                code, log, config = self.run_build('device', version=version)
                self.assertEqual(code, 2)
                self.assertEqual(log, '')
                self.assertIsNone(config)


class SeedTimingTests(unittest.TestCase):
    def run_seed(self, fail='', mode=None, fail_reset='', simulator_ready=''):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            (root / 'bin').mkdir()
            assets = root / 'clients/android/app/src/androidTest/assets'
            assets.mkdir(parents=True)
            (assets / 'video-preview.mp4').write_bytes(b'test-video')
            command = root / 'bin/xcrun'
            command.write_text('''#!/usr/bin/env python3
import json, os, sys
from pathlib import Path
args = sys.argv[1:]
with open(os.environ['PROBE_LOG'], 'a') as log:
    log.write(json.dumps(args) + "\\n")
if args[:4] == ['simctl', 'list', 'devices', 'booted']:
    print(json.dumps({'devices': {'test': [{'udid': 'test-device'}]}}))
if args[:2] == ['simctl', 'addmedia'] and any('gallery-page-' in arg for arg in args):
    sys.exit(7 if Path(args[3]).name == os.environ['FAIL_IMPORT'] else 0)
if args[:2] == ['simctl', 'privacy'] and os.environ['FAIL_RESET']:
    sys.exit(9)
''')
            command.chmod(0o755)
            log = root / 'calls'
            env = dict(os.environ, PATH=str(root / 'bin') + os.pathsep + os.environ['PATH'],
                       RUNNER_TEMP=str(root), PROBE_LOG=str(log), FAIL_IMPORT=fail, FAIL_RESET=fail_reset,
                       ANA_IOS_SIMULATOR_READY=simulator_ready)
            result = subprocess.run(['bash', str(ROOT / 'scripts/seed-ios-ui.sh'), 'test-device'] + ([mode] if mode else []),
                                    cwd=root, env=env, capture_output=True, text=True, timeout=15)
            import json
            calls = [json.loads(line) for line in log.read_text().splitlines()] if log.exists() else []
            return result, calls

    def fixture_imports(self, calls):
        return [[Path(p).name for p in call[3:]] for call in calls if call[:2] == ['simctl', 'addmedia']]

    def gallery_batches(self):
        pages = ['gallery-page-%03d.png' % i for i in range(1, 302)]
        return [pages[start:start + 50] for start in range(0, len(pages), 50)]

    def assert_fixture_import_order(self, calls, mode='all'):
        photos = ['layout-photo-%d.png' % i for i in range(8, 0, -1)]
        layout = [[photo] for photo in photos] if mode == 'all' else [photos]
        gallery = [] if mode == 'light' else self.gallery_batches()
        self.assertEqual(self.fixture_imports(calls), [
            *gallery, ['layout-video.mp4'], *layout,
        ])

    def test_timing_preserves_all_inputs_and_import_order(self):
        result, calls = self.run_seed()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assert_fixture_import_order(calls)
        for phase in ['generate-photos', 'bootstatus',
                      *['import-gallery-pages-%d' % i for i in range(1, 8)], 'import-video',
                      'reset-photos-privacy', *['import-photo-%d' % i for i in range(8, 0, -1)]]:
            self.assertRegex(result.stdout, 'iOS fixture phase ' + phase + r' finished after \d+s: exit 0')

    def test_media_mode_keeps_exact_imports_without_reset(self):
        result, calls = self.run_seed(mode='media')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assert_fixture_import_order(calls, mode='media')
        self.assertFalse(any(call[:2] == ['simctl', 'privacy'] for call in calls))

    def test_light_mode_imports_only_video_and_layout_to_the_ready_simulator(self):
        result, calls = self.run_seed(mode='light', simulator_ready='1')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assert_fixture_import_order(calls, mode='light')
        self.assertEqual([call[:2] for call in calls], [['simctl', 'addmedia']] * 2)

    def test_reset_mode_never_imports_or_boots(self):
        for failure, exit_code in [('', 0), ('yes', 9)]:
            with self.subTest(exit_code=exit_code):
                result, calls = self.run_seed(mode='reset', fail_reset=failure)
                self.assertEqual(result.returncode, exit_code, result.stderr)
                self.assertEqual(calls, [['simctl', 'privacy', 'test-device', 'reset', 'photos']])
                self.assertIn(f'exit {exit_code}', result.stdout)
                self.assertNotIn('generate-photos', result.stdout)

    def test_unknown_mode_fails_before_simulator_access(self):
        result, calls = self.run_seed(mode='invalid')
        self.assertEqual(result.returncode, 2)
        self.assertEqual(calls, [])

    def test_import_failure_reports_status_and_stops_remaining_phases(self):
        for mode in ('all', 'media'):
            with self.subTest(mode=mode):
                result, calls = self.run_seed(fail='gallery-page-051.png', mode=mode)
                self.assertEqual(result.returncode, 7)
                self.assertRegex(result.stdout, r'import-gallery-pages-2 finished after \d+s: exit 7')
                self.assertEqual(self.fixture_imports(calls), self.gallery_batches()[:2])
                self.assertNotIn('import-video started', result.stdout)


class PhotoFixtureWriterTests(unittest.TestCase):
    def setUp(self):
        spec = importlib.util.spec_from_file_location("ui", ROOT / 'scripts/ios/test-ios-ui.py')
        self.ui = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(self.ui)

    def test_only_the_simulator_test_runner_receives_add_only_access(self):
        ui = self.ui
        with tempfile.TemporaryDirectory() as temporary:
            runner = Path(temporary)
            info_path = runner / 'Info.plist'
            runner_id = 'org.sarmg.ana.uitests.xctrunner'
            info_path.write_bytes(plistlib.dumps({'CFBundleIdentifier': 'org.sarmg.ana'}))
            with mock.patch.object(ui.subprocess, 'run') as run:
                with self.assertRaises(ValueError):
                    ui.prepare_fixture_writer('test-device', runner)
                run.assert_not_called()
            self.assertNotIn('NSPhotoLibraryAddUsageDescription', plistlib.loads(info_path.read_bytes()))

            info_path.write_bytes(plistlib.dumps({'CFBundleIdentifier': runner_id}))
            with mock.patch.object(ui.subprocess, 'run') as run:
                ui.prepare_fixture_writer('test-device', runner)
            sign, install, grant = [call.args[0] for call in run.call_args_list]
            self.assertEqual(sign[0], 'codesign')
            self.assertIn('--preserve-metadata=identifier,entitlements,flags,requirements', sign)
            self.assertEqual(sign[-1], str(runner))
            self.assertEqual(install, ['xcrun', 'simctl', 'install', 'test-device', str(runner)])
            self.assertEqual(grant, ['xcrun', 'simctl', 'privacy', 'test-device', 'grant', 'photos-add', runner_id])
            info = plistlib.loads(info_path.read_bytes())
            self.assertIn('NSPhotoLibraryAddUsageDescription', info)
            self.assertNotIn('NSPhotoLibraryUsageDescription', info)

    def test_shards_use_complementary_xcode_filters_without_mixing_precedence(self):
        ui = self.ui
        navigation, include = ui.test_filters('navigation')
        gallery, exclude = ui.test_filters('gallery')
        self.assertEqual(navigation, ['-only-testing:' + test for test in include['include']])
        self.assertEqual(gallery, ['-skip-testing:AnaTests',
                                   *['-skip-testing:' + test for test in exclude['exclude']]])
        self.assertEqual(include['include'], exclude['exclude'])
        self.assertTrue(include['include'])
        self.assertNotIn('AnaUITests/NavigationTests/testLoginRemainsReachableFromGalleryAndSettings', include['include'])
        self.assertNotIn('AnaUITests/NavigationTests/testGalleryAutoRefreshesAfterSystemPhotoLibraryChanges', include['include'])
        self.assertEqual(ui.test_filters(None), (['-only-testing:AnaUITests'], None))

    def test_navigation_uses_xcode_install_without_preparing_the_fixture_writer(self):
        ui = self.ui
        with tempfile.TemporaryDirectory() as temporary:
            result = Path(temporary) / 'TestResults.xcresult'
            for shard in ([], ['gallery'], ['navigation']):
                with self.subTest(shard=shard):
                    argv = ['test-ios-ui.py', 'test-device', str(result), *shard]
                    with mock.patch.object(sys, 'argv', argv), \
                         mock.patch.object(ui, 'prepare_fixture_writer') as prepare_writer, \
                         mock.patch.object(ui.subprocess, 'run') as run, mock.patch('builtins.print'):
                        run.return_value.returncode = 9
                        self.assertEqual(ui.main(), 9)
                    if shard == ['navigation']:
                        prepare_writer.assert_not_called()
                    else:
                        prepare_writer.assert_called_once_with(
                            'test-device', Path('clients/ios/DerivedData/Build/Products/Debug-iphonesimulator/AnaUITests-Runner.app'))
                    run.assert_called_once()
                    command = run.call_args.args[0]
                    self.assertEqual(command[0], 'xcodebuild')
                    self.assertEqual(command[-1], 'test-without-building')


class WorkflowTests(unittest.TestCase):
    def test_only_ui_shards_prepare_media_before_running_tests(self):
        simulator = job('ios_simulator_jobs')
        sequence = ['ci-ios-prepare.sh start xcodegen', 'uses: actions/cache/restore@',
                    'uses: dtolnay/rust-toolchain@', 'verify-ios-rust-toolchain.sh simulator',
                    'uses: Swatinem/rust-cache@', 'verify-ios-toolchain.sh',
                    'ci-ios-prepare.sh wait xcodegen', 'ci-ios-simulator.py start',
                    'ci-ios-prepare.sh start media', './scripts/build-ios-rust.sh simulator', 'build-for-testing',
                    'ci-ios-prepare.sh wait media', 'python3 scripts/ios/test-ios-ui.py ']
        offsets = [simulator.index(value) for value in sequence]
        self.assertEqual(offsets, sorted(offsets))
        steps = re.split(r'^      - ', simulator, flags=re.M)
        navigation_media = next(step for step in steps if 'ci-ios-prepare.sh start media' in step)
        self.assertIn("if: matrix.suite == 'navigation'", navigation_media)
        build = next(step for step in steps if 'build-for-testing' in step)
        self.assertIn('timeout-minutes: 10', build)
        self.assertNotIn('ci-ios-prepare.sh wait media', build)
        media_wait = next(step for step in steps if 'ci-ios-prepare.sh wait media' in step)
        self.assertIn('timeout-minutes: 18', media_wait)
        self.assertRegex(media_wait, r'if \[\[ "\$ANA_IOS_SUITE" == [\'"]?gallery[\'"]? \]\]')
        self.assertLess(media_wait.index('ci-ios-prepare.sh start media'), media_wait.index('ci-ios-prepare.sh wait media'))
        self.assertEqual(simulator.count('ci-ios-prepare.sh start media'), 2)
        for marker in ['ci-ios-prepare.sh wait media', 'python3 scripts/ios/test-ios-ui.py ']:
            step = next(step for step in steps if marker in step)
            self.assertIn("if: matrix.suite != 'state'", step)
        state = next(step for step in steps if '-only-testing:AnaTests ' in step)
        self.assertIn("if: matrix.suite == 'state'", state)
        self.assertLess(state.index('ci-ios-simulator.py wait'), state.index('-only-testing:AnaTests'))
        diagnostics = next(step for step in steps if 'Export iOS UI screenshots' in step)
        self.assertIn('if: always()', diagnostics)
        self.assertIn('ana-ios-media.log', diagnostics)
        self.assertIn('TestResults.tests.json', diagnostics)
        self.assertNotIn('seed-ios-ui.sh "$ANA_TEST_SIMULATOR" reset', simulator)
        self.assertIn('github.run_attempt', simulator)

    def test_aggregate_requires_both_exact_success_results(self):
        simulator_gate = job('ios_simulator')
        self.assertIn('name: iOS simulator tests\n', simulator_gate)
        self.assertIn('needs: [ios_simulator_jobs]', simulator_gate)
        self.assertIn('if: ${{ always() }}', simulator_gate)
        self.assertIn('SIMULATOR_JOB_RESULTS: ${{ needs.ios_simulator_jobs.result }}', simulator_gate)
        self.assertIn('run: test "$SIMULATOR_JOB_RESULTS" = success', simulator_gate)
        self.assertIn('suite: [state, gallery, navigation]', job('ios_simulator_jobs'))
        aggregate = job('ios')
        self.assertIn('name: iOS unsigned IPA\n', aggregate)
        self.assertIn('needs: [ios_simulator_jobs, ios_device]', aggregate)
        self.assertIn('if: ${{ always() }}', aggregate)
        self.assertIn('SIMULATOR_RESULT: ${{ needs.ios_simulator_jobs.result }}', aggregate)
        self.assertIn('DEVICE_RESULT: ${{ needs.ios_device.result }}', aggregate)
        command = aggregate.split('        run: |\n')[1]
        command = '\n'.join(line[10:] for line in command.splitlines())
        for simulator, device in itertools.product(['success', 'failure', 'cancelled', 'skipped', ''], repeat=2):
            env = dict(os.environ, SIMULATOR_RESULT=simulator, DEVICE_RESULT=device)
            result = subprocess.run(['bash', '-e', '-c', command], env=env)
            self.assertEqual(result.returncode == 0, simulator == device == 'success')

    def test_runner_allowlist_rejects_wrong_and_unreviewed_mac_jobs(self):
        mutations = [
            WORKFLOW.replace('  ios_simulator_jobs:', '  unreviewed_mac:'),
            WORKFLOW.replace('runs-on: xcode-27', 'runs-on: macos-latest', 1),
            WORKFLOW.replace('runs-on: ubuntu-24.04', 'runs-on: xcode-27', 1),
        ]
        for workflow in mutations:
            with tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary)
                shutil.copytree(ROOT / '.github/workflows', root / '.github/workflows')
                (root / '.github/workflows/build.yml').write_text(workflow)
                subprocess.run(['git', 'init', '-q', str(root)], check=True)
                subprocess.run(['git', '-C', str(root), 'add', '.github'], check=True)
                result = subprocess.run(['bash', str(ROOT / 'scripts/checks/check-workflow-supply-chain.sh')],
                                        cwd=root, capture_output=True, text=True, timeout=5)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn('workflow supply-chain check failed', result.stderr)
                self.assertRegex(result.stderr, 'reviewed xcode-27 image|must use ubuntu-24.04')

    def test_host_abi_gate_runs_once_per_os_and_cannot_be_softened(self):
        gate = 'bash scripts/tests/test-mobile-ffi-c.sh'
        simulator, device, linux = job('ios_simulator_jobs'), job('ios_device'), job('rust')
        self.assertNotIn(gate, simulator)
        self.assertEqual(device.count(gate), 1)
        self.assertEqual(linux.count(gate), 1)
        self.assertEqual(WORKFLOW.count(gate), 2)
        for lane in (device, linux):
            steps = re.split(r'^      - ', lane, flags=re.M)
            host_step = next(step for step in steps if gate in step)
            self.assertNotIn('continue-on-error', lane)
            self.assertNotRegex(host_step, r'(?m)^\s*if:')
            self.assertRegex(host_step, r'run: ' + re.escape(gate) + r'\s*\Z')
        # The retained macOS gate has no simulator/device-specific inputs.
        host_script = (ROOT / 'scripts/tests/test-mobile-ffi-c.sh').read_text()
        for unsupported in ('--target', '--features', 'ANA_TEST_SIMULATOR', 'simctl'):
            self.assertNotIn(unsupported, host_script)
        self.assertIn('CARGO_INCREMENTAL=0 cargo build --locked -p ana-mobile', host_script)
        self.assertIn('cargo build --locked -p ana-core --example sandbox_database', host_script)
        self.assertIn('sandbox-exec -f', host_script)
        self.assertNotIn('continue-on-error', job('ios'))

    def test_lanes_keep_complete_tests_and_separate_cache_writes(self):
        simulator, device = job('ios_simulator_jobs'), job('ios_device')
        for lane, mode in [(simulator, 'simulator'), (device, 'device')]:
            self.assertIn('runs-on: xcode-27', lane)
            self.assertNotIn('    needs:', lane)
            self.assertIn('./scripts/build-ios-rust.sh ' + mode, lane)
            self.assertIn('shared-key: ios27-' + mode + '-v1', lane)
            if mode == 'device':
                self.assertIn('key: ios-toolchain-v2-device-', lane)
                self.assertIn('ci-ios-prepare.sh start\n', lane)
                self.assertIn('ci-ios-prepare.sh wait\n', lane)
            else:
                self.assertIn('uses: actions/cache/restore@', lane)
                self.assertIn('uses: actions/cache/save@', lane)
                self.assertIn('key: ios-toolchain-v3-simulator-', lane)
                self.assertIn('~/.rustup/toolchains/1.100.0-aarch64-apple-darwin', lane)
                self.assertIn("if: matrix.suite == 'state' && steps.simulator_toolchain.outputs.cache-hit != 'true'", lane)
                self.assertIn("save-if: ${{ matrix.suite == 'state' }}", lane)
                self.assertIn('ci-ios-prepare.sh start xcodegen', lane)
                self.assertIn('ci-ios-prepare.sh wait xcodegen', lane)
            self.assertIn('uses: dtolnay/rust-toolchain@', lane)
            self.assertIn('toolchain: 1.100.0', lane)
            self.assertNotIn('restore-keys:', lane)
            self.assertIn('RUSTUP_TOOLCHAIN: 1.100.0', lane)
            target = 'aarch64-apple-ios-sim' if mode == 'simulator' else 'aarch64-apple-ios'
            self.assertIn('targets: ' + target + '\n', lane)
            self.assertNotIn('components:', lane)
            self.assertIn('verify-ios-rust-toolchain.sh ' + mode + '\n', lane)
            for gate in ['verify-ios-rust-toolchain.sh', 'verify-ios-toolchain.sh', 'ci-ios-prepare.sh wait']:
                self.assertIn(gate, lane)
        self.assertIn('-only-testing:AnaTests ', simulator)
        simulator_build = next(step for step in re.split(r'^      - ', simulator, flags=re.M)
                               if './scripts/build-ios-rust.sh simulator' in step)
        self.assertIn("ANA_IOS_SIMULATOR_CI: '1'", simulator_build)
        self.assertNotIn('ANA_IOS_SIMULATOR_CI', device)
        self.assertNotIn('-skip-testing:', simulator)
        self.assertIn('python3 scripts/ios/test-ios-ui.py ', simulator)
        ui_runner = (ROOT / 'scripts/ios/test-ios-ui.py').read_text()
        self.assertIn('"-only-testing:AnaUITests"', ui_runner)
        self.assertNotIn('-enumerate-tests', ui_runner)
        self.assertIn('--test-selection clients/ios/TestResults.tests.json', simulator)
        self.assertNotIn('ci-ios-simulator.py', device)
        self.assertNotIn('package-ios-ipa.py', simulator)
        self.assertIn('package-ios-ipa.py', device)
        self.assertIn('CODE_SIGNING_ALLOWED=NO', device)
        # Verify full-bundle wiring above, and actual nonempty, unskipped results
        # in CI. Test counts are observations, not a frozen source contract.
        for bundle in ('StateTestResults.xcresult', 'TestResults.xcresult'):
            self.assertIn('python3 scripts/ios/check-ios-test-results.py clients/ios/' + bundle,
                          simulator)
        self.assertIn('python3 scripts/tests/test-ci-ios-lanes.py', job('rust'))
        self.assertIn('components: rustfmt,clippy', job('rust'))
        self.assertIn('cargo fmt --all -- --check', job('rust'))
        self.assertIn('cargo clippy --workspace --all-targets --all-features --locked -- -D warnings', job('rust'))


if __name__ == '__main__':
    unittest.main()
