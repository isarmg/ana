#!/usr/bin/env python3
"""Source-backed thumbnail/preview control-flow regressions; no mobile SDK.

Extract the production thumbnail error handlers, evaluate their continuation
policy against deterministic request outcomes, and verify the primary request is
outside that handler. This is not Kotlin/Swift compilation, network execution,
or native UI testing. --before-dir runs against saved pre-fix source snapshots.
"""
import argparse
from pathlib import Path
import re
import unittest

parser = argparse.ArgumentParser()
parser.add_argument('--root', type=Path, default=Path(__file__).resolve().parents[2])
parser.add_argument('--before-dir', type=Path)
args, remaining = parser.parse_known_args()
cancel_handler = r'catch \(e: (?:kotlinx\.coroutines\.)?CancellationException\)\s*\{\s*throw e\s*\}'


def block(source, marker):
    start = source.index('{', source.index(marker)) + 1
    depth = 1
    for end in range(start, len(source)):
        depth += (source[end] == '{') - (source[end] == '}')
        if not depth:
            return source[start:end]
    raise AssertionError(f'Unclosed source block: {marker}')


class Contract:
    def __init__(self, platform):
        self.platform = platform
        production = args.root / ('clients/ios/Ana/Gallery/Cloud/CloudImage.swift' if platform == 'ios'
                                 else 'clients/android/app/src/main/java/org/sarmg/ana/gallery/cloud/RemoteImage.kt')
        path = (args.before_dir / f'before-{platform}.{production.suffix[1:]}' if args.before_dir else production)
        self.source = path.read_text()
        if platform == 'ios':
            view = block(self.source, 'struct CloudImage: View')
            self.thumbnail = block(view, 'if let thumbnail = asset.thumbnail')
            assert view.index('resource: primary, preview: true') > view.index(self.thumbnail) + len(self.thumbnail)
            handler = block(self.thumbnail, '} catch') if '} catch' in self.thumbnail else ''
            match = re.search(r'if (.*?)\s*\{\s*throw error', handler, re.S)
            self.condition = match.group(1).strip() if match else None
        else:
            view = block(self.source, 'internal fun RemoteImage(')
            self.view = view
            guard = re.search(r'if \((.*?)\) (?:thumbnail|asset.resources.firstOrNull \{ it.role == "thumbnail" \})\?\.let', view)
            assert guard, 'Missing progressive-thumbnail guard'
            self.progressive_guard = guard.group(1)
            assert 'if (resource != null && api != null)' in view
            preview_mode = re.search(r'val loadPreview = ([^\n]+)', view)
            if preview_mode:
                library = production.with_name('RemoteLibrary.kt').read_text()
                assert re.search(r'val original: .*firstOrNull \{ it.role == "primary" \}\s*'
                                 r'\?: resources.firstOrNull \{ it.role != "thumbnail" \}', library)
                assert 'if (loadPreview) asset.original else thumbnail' in view
                self.progressive_guard = self.progressive_guard.replace('loadPreview', preview_mode.group(1))
            else:
                assert 'asset.resources.firstOrNull { it.role != "thumbnail" }' in view
                assert 'if (preview && asset.mediaKind != "video") asset.resources.firstOrNull { it.role == "primary" }' in view
            self.thumbnail = block(view, 'thumbnail?.let' if 'thumbnail?.let' in view else '}?.let')
            mode = 'loadPreview' if preview_mode else 'preview'
            self.primary_request = f'RemoteImageCache.load(context, api, profile, resource, {mode})'
            assert view.index(self.primary_request) > view.index(self.thumbnail) + len(self.thumbnail)
            self.condition = None

    def continues(self, *, preview=True, video=False, primary=True, cancelled=False):
        if self.platform == 'android':
            guard = self.progressive_guard.replace('asset.mediaKind != "video"', 'not video').replace('&&', ' and ')
            assert re.fullmatch(r'[a-z\s]+', guard), guard
            eligible = eval(guard, {'__builtins__': {}}, dict(preview=preview, video=video))
            if not eligible or not primary:
                return False  # No progressive-placeholder path on these screens.
            if cancelled:
                return 'catch' in self.thumbnail and not re.search(cancel_handler, self.thumbnail)
            return bool(re.search(r'catch \(_: Exception\)\s*\{\s*\}', self.thumbnail))
        if self.condition is None:
            return False  # Thumbnail failure reaches the enclosing view catch.
        condition = self.condition.replace('asset.mediaKind == "video"', 'video')
        condition = condition.replace('asset.primary == nil', 'missing_primary')
        condition = condition.replace('Task.isCancelled', 'cancelled').replace('error is CancellationError', 'cancelled')
        condition = condition.replace('!preview', 'not preview').replace('||', ' or ')
        assert re.fullmatch(r'[a-z_\s]+', condition), condition
        return not eval(condition, {'__builtins__': {}}, dict(preview=preview, video=video, missing_primary=not primary, cancelled=cancelled))

    def run(self, thumbnail='ok', full='ok', **state):
        calls, image = [], None
        if thumbnail != 'absent':
            calls.append('thumbnail')
            if thumbnail == 'ok':
                image = 'thumbnail'
            elif not self.continues(cancelled=thumbnail == 'cancelled', **state):
                return calls, image
        calls.append('primary-preview')
        if full == 'ok':
            image = 'primary'
        elif self.platform == 'android' and full == 'empty' and 'if (loaded != null) bitmap = loaded' not in self.view:
            image = None
        return calls, image


class PreviewFallback(unittest.TestCase):
    def each(self):
        for platform in ('android', 'ios'):
            yield platform, Contract(platform)

    def test_independent_thumbnail_timeout_still_requests_preview(self):
        for platform, contract in self.each():
            with self.subTest(platform=platform):
                self.assertEqual((['thumbnail', 'primary-preview'], 'primary'), contract.run(thumbnail='timeout'))

    def test_thumbnail_http_failure_still_requests_preview(self):
        for platform, contract in self.each():
            with self.subTest(platform=platform):
                self.assertEqual((['thumbnail', 'primary-preview'], 'primary'), contract.run(thumbnail='http-error'))

    def test_thumbnail_cancel_does_not_start_full_request(self):
        for platform, contract in self.each():
            with self.subTest(platform=platform):
                self.assertEqual((['thumbnail'], None), contract.run(thumbnail='cancelled'))

    def test_android_outer_handler_propagates_cancellation_without_ui_error(self):
        contract = Contract('android')
        tail = contract.view.split(contract.primary_request, 1)[1]
        self.assertRegex(tail, cancel_handler + r'\s*catch \(e: Exception\)')

    def test_normal_progressive_preview(self):
        for platform, contract in self.each():
            with self.subTest(platform=platform):
                self.assertEqual((['thumbnail', 'primary-preview'], 'primary'), contract.run())

    def test_full_failure_keeps_successful_thumbnail(self):
        for platform, contract in self.each():
            with self.subTest(platform=platform):
                self.assertEqual((['thumbnail', 'primary-preview'], 'thumbnail'), contract.run(full='error'))

    def test_android_undecodable_full_preview_keeps_successful_thumbnail(self):
        self.assertEqual((['thumbnail', 'primary-preview'], 'thumbnail'), Contract('android').run(full='empty'))

    def test_both_fail_leave_placeholder(self):
        for platform, contract in self.each():
            with self.subTest(platform=platform):
                self.assertEqual((['thumbnail', 'primary-preview'], None), contract.run(thumbnail='timeout', full='error'))

    def test_absent_thumbnail_does_not_block_primary(self):
        for platform, contract in self.each():
            with self.subTest(platform=platform):
                self.assertEqual((['primary-preview'], 'primary'), contract.run(thumbnail='absent'))

    def test_grid_video_and_missing_primary_errors_are_not_suppressed(self):
        for platform, contract in self.each():
            for state in ({'preview': False}, {'video': True}, {'primary': False}):
                with self.subTest(platform=platform, state=state):
                    self.assertFalse(contract.continues(**state))


unittest.main(argv=[__file__, *remaining])
