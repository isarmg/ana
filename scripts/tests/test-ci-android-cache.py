#!/usr/bin/env python3
"""Source guards for CI-only compiler caching; real cache hits need Android CI."""
from pathlib import Path
import re
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
WORKFLOW = (ROOT / '.github/workflows/build.yml').read_text()
APP = (ROOT / 'clients/android/app/build.gradle.kts').read_text()
EMULATOR = (ROOT / 'scripts/android/test-android-emulator.sh').read_text()
EMULATOR_RUNNER = ['bash', 'scripts/android/test-android-emulator.sh']
NATIVE_BUNDLE = ['bash', 'scripts/android/emulator-native.sh']


class CompilationCacheTests(unittest.TestCase):
    def test_cache_policy_is_opt_in_and_compilation_only(self):
        # Keep the entire small policy gated; no changes to ordinary/release builds.
        policy = APP[APP.index('if (providers.gradleProperty("anaCiCompilationCache")'):]
        self.assertTrue(policy.startswith(
            'if (providers.gradleProperty("anaCiCompilationCache").orNull == "true") {'))
        self.assertEqual(policy.count('{'), policy.count('}'))
        allowlist = policy.split('val cachedCompilationTasks = setOf(', 1)[1].split(')', 1)[0]
        self.assertEqual(set(re.findall(r'"([^"]+)"', allowlist)), {
            'compileDebugKotlin', 'compileDebugUnitTestKotlin', 'compileDebugAndroidTestKotlin',
            'compileDebugJavaWithJavac', 'compileDebugUnitTestJavaWithJavac',
            'compileDebugAndroidTestJavaWithJavac',
        })
        self.assertIn('''    tasks.configureEach {
        if (name !in cachedCompilationTasks) {
            outputs.doNotCacheIf("CI caches only debug Kotlin/Java compilation") { true }
        }
    }
    tasks.withType<Test>().configureEach {
        outputs.upToDateWhen { false }
    }
}''', policy)
        self.assertIn('import org.gradle.api.tasks.testing.Test', APP)
        self.assertEqual(APP.count('doNotCacheIf'), 1)
        self.assertEqual(APP.count('upToDateWhen'), 1)
        self.assertNotIn('outputs.cacheIf', APP)  # Never force compiler cacheability.

    def test_only_unit_assemble_invocation_opts_in(self):
        self.assertIn('run: gradle -p clients/android --build-cache '
                      '-PanaCiCompilationCache=true testDebugUnitTest '
                      'assembleDebug assembleDebugAndroidTest', WORKFLOW)
        self.assertEqual(WORKFLOW.count('--build-cache'), 1)
        self.assertEqual(WORKFLOW.count('-PanaCiCompilationCache=true'), 1)
        self.assertIn('cache-provider: basic', WORKFLOW)
        for path in [ROOT / 'clients/android/gradle.properties',
                     ROOT / '.github/workflows/release.yml']:
            source = path.read_text()
            self.assertNotIn('org.gradle.caching', source)
            self.assertNotIn('anaCiCompilationCache', source)
        self.assertIn('run: python3 scripts/tests/test-ci-android-cache.py',
                      WORKFLOW.split('\n  android_build:', 1)[0])

    def test_runtime_audit_and_full_emulator_suite_stay_uncached(self):
        audit = WORKFLOW.split('Verify actual Android release runtime sources before compiling', 1)[1]
        audit = audit.split('      - uses:', 1)[0]
        self.assertIn(':app:exportAnaRuntimeInventory', audit)
        self.assertIn('scripts/release/check-android-runtime-inventory.py --export', audit)
        for source in [audit, EMULATOR]:
            self.assertNotIn('--build-cache', source)
            self.assertNotIn('anaCiCompilationCache', source)
        self.assertIn('gradle -p clients/android -PanaEmulatorTests=true '
                      'connectedDebugAndroidTest', EMULATOR)
        self.assertNotIn('android.testInstrumentationRunnerArguments', EMULATOR)
        matrix = WORKFLOW.split('\n  android_emulator:', 1)[1].split('\n  android:', 1)[0]
        self.assertIn('fail-fast: false', matrix)
        self.assertIn('api: [30, 36, 37]', matrix)
        self.assertIn('run: bash scripts/android/test-android-emulator.sh "$API"', matrix)
        self.assertIn('name: ana-android-test-results-api-${{ matrix.api }}-${{ github.run_attempt }}', matrix)
        aggregate = WORKFLOW.split('\n  android:', 1)[1].split('\n  ios_simulator:', 1)[0]
        self.assertIn('name: Android APK', aggregate)
        self.assertIn('needs: [android_build, android_emulator]', aggregate)
        self.assertIn('if: ${{ always() }}', aggregate)
        self.assertIn('BUILD_RESULT: ${{ needs.android_build.result }}', aggregate)
        self.assertIn('DEVICE_RESULT: ${{ needs.android_emulator.result }}', aggregate)
        self.assertIn('run: test "$BUILD_RESULT" = success && test "$DEVICE_RESULT" = success', aggregate)
        methods = sum(len(re.findall(r'@Test\b', path.read_text())) for path in
                      (ROOT / 'clients/android/app/src/androidTest').rglob('*.kt'))
        self.assertGreaterEqual(methods, 58)

    def test_arm64_apk_is_uploaded_before_x86_native_rebuild(self):
        markers = ['cargo ndk --platform 30 -t arm64-v8a', '--build-cache -PanaCiCompilationCache=true',
                   'name: ana-android-debug', 'cargo ndk --platform 30 -t x86_64',
                   'bash scripts/android/test-android-emulator.sh']
        positions = [WORKFLOW.index(marker) for marker in markers]
        self.assertEqual(positions, sorted(positions))
        self.assertIn('cargo ndk --platform 30 -t x86_64 -o "$bundle"', WORKFLOW)

    def test_emulators_fetch_the_native_library_from_their_build(self):
        build, matrix = WORKFLOW.split('\n  android_build:', 1)[1].split('\n  android_emulator:', 1)
        matrix = matrix.split('\n  android:', 1)[0]
        self.assertIn('emulator_native: ${{ steps.upload_emulator_native.outputs.artifact-id }}', build)
        self.assertIn('artifact-ids: ${{ needs.android_build.outputs.emulator_native }}', matrix)
        self.assertIn('digest-mismatch: error', matrix)
        for job in (build, matrix):
            self.assertIn('ref: ${{ github.sha }}', job)

    def test_kvm_runner_selects_the_exact_system_image(self):
        for api, platform in [('30', '30'), ('36', '36'), ('37', '37.0')]:
            output = subprocess.check_output([*EMULATOR_RUNNER, api, '--system-image'], cwd=ROOT, text=True)
            self.assertEqual(output.strip(), f'system-images;android-{platform};google_apis;x86_64')
        self.assertNotEqual(subprocess.run([*EMULATOR_RUNNER, '33', '--system-image'],
                                          cwd=ROOT, capture_output=True).returncode, 0)

    def test_native_artifact_checks_commit_and_bytes_before_installation(self):
        with tempfile.TemporaryDirectory(prefix='ana-android-emulator-native-') as temporary:
            root = Path(temporary)
            bundle, destination = root / 'bundle', root / 'jniLibs'
            library = Path('x86_64/libana_mobile.so')
            (bundle / library).parent.mkdir(parents=True)
            (bundle / library).write_bytes(b'fixture library')
            subprocess.run([*NATIVE_BUNDLE, 'record', bundle], cwd=ROOT, check=True)
            install = [*NATIVE_BUNDLE, 'install', bundle, destination]
            subprocess.run(install, cwd=ROOT, check=True)
            self.assertEqual((destination / library).read_bytes(), b'fixture library')

            commit_path = bundle / 'SOURCE_COMMIT'
            commit = commit_path.read_text()
            commit_path.write_text('0' * 40 + '\n')
            bad_commit = subprocess.run(install, cwd=ROOT, capture_output=True, text=True)
            self.assertNotEqual(bad_commit.returncode, 0)
            self.assertIn('different commit', bad_commit.stderr)
            commit_path.write_text(commit)
            (bundle / library).write_bytes(b'modified library')
            bad_hash = subprocess.run(install, cwd=ROOT, capture_output=True, text=True)
            self.assertNotEqual(bad_hash.returncode, 0)
            self.assertIn('checksum does not match', bad_hash.stderr)
            self.assertEqual((destination / library).read_bytes(), b'fixture library')


if __name__ == '__main__':
    unittest.main()
