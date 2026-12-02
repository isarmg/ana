#!/usr/bin/env python3
"""Check PhotoKit lifecycle wiring and release log privacy.

Ordering and persisted-state behavior run in the native iOS and Android suites.
"""
import argparse
from pathlib import Path
import re
import unittest

parser = argparse.ArgumentParser()
parser.add_argument('--root', type=Path, default=Path(__file__).resolve().parents[2])
args, remaining = parser.parse_known_args()
GALLERY = args.root / 'clients/ios/Ana/Gallery/Local'


def body(source, marker):
    start = source.index('{', source.index(marker)) + 1
    depth = 1
    for index in range(start, len(source)):
        if source[index] == '{':
            depth += 1
        elif source[index] == '}':
            depth -= 1
            if depth == 0:
                return source[start:index]
    raise AssertionError(f'Unclosed Swift block for {marker}')


class GalleryBoundaryTests(unittest.TestCase):
    def setUp(self):
        self.screen = (GALLERY / 'LocalGalleryScreen.swift').read_text()
        self.catalog = (GALLERY / 'LocalCatalog.swift').read_text()

    def test_photo_tracking_starts_after_the_permission_check(self):
        load = body(self.screen, 'private func load(scan:')
        self.assertLess(
            load.index('guard status == .authorized || status == .limited'),
            load.index('photoChanges.ensureTracking()'),
        )

    def test_album_membership_is_scoped_and_revalidated(self):
        directory = body(self.screen, 'func readDirectory()')
        self.assertIn('membership(for: query.album)', directory)
        self.assertIn('memberIDs: memberIDs', directory)
        self.assertIn('revision == photoChanges.revision', directory)
        observer = (GALLERY / 'LocalPhotoLibraryChanges.swift').read_text()
        changes = body(observer, 'if let albumAssets, let details = changeInstance.changeDetails(for: albumAssets)')
        self.assertIn('details.fetchResultAfterChanges', changes)

    def test_gallery_callbacks_invalidate_requests_when_their_scope_ends(self):
        for callback in ('.onDisappear {\n            loadState.disappear()', 'func filtersChanged'):
            with self.subTest(callback=callback):
                self.assertIn('entryRequests.invalidateEntries()', body(self.screen, callback))

    def test_cancelled_catalog_worker_triggers_reconciliation(self):
        load = body(self.screen, 'private func load(scan:')
        self.assertIn('onCancel: { worker.cancel() }', load)
        self.assertIn('photoChanges.requireFullScan()', body(load, 'catch is CancellationError'))
        for operation in ('scan', 'patch'):
            with self.subTest(operation=operation):
                self.assertIn('store.withCatalogMutation', body(self.catalog, f'static func {operation}(store:'))

    def test_catalog_logs_are_debug_only_and_exclude_media_identifiers(self):
        scan = body(self.catalog, 'static func scan(store:')
        release = re.sub(r'#if DEBUG\n.*?#endif\n', '', scan, flags=re.S)
        self.assertNotIn('log.debug', release)
        self.assertNotIn('systemUptime', release)
        for line in scan.splitlines():
            if 'log.debug' in line:
                self.assertEqual(line.count('\\('), line.count('privacy: .public'))
                for sensitive in ('localIdentifier', 'originalFilename', 'descriptor', 'name)', 'path'):
                    self.assertNotIn(sensitive, line)


if __name__ == '__main__':
    unittest.main(argv=[__file__, *remaining])
