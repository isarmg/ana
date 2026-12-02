import XCTest
@testable import Ana

final class LocalGalleryTests: XCTestCase {
    @MainActor func testPhotoTrackingSchedulesInitialReconciliationAndPreservesPendingWork() {
        let observer = LocalPhotoLibraryChanges()
        XCTAssertTrue(observer.ensureTracking())
        XCTAssertTrue(observer.takeChanges().fullScan)
        XCTAssertFalse(observer.ensureTracking())
        XCTAssertFalse(observer.takeChanges().fullScan)

        observer.requireFullScan()
        XCTAssertFalse(observer.ensureTracking())
        XCTAssertTrue(observer.takeChanges().fullScan)
    }

    func testCatalogSessionsSerializeScanAndPatchThroughFinish() throws {
        try withCatalog(count: 2) { store in
            let staged = DispatchSemaphore(value: 0)
            let release = DispatchSemaphore(value: 0)
            let secondEntered = DispatchSemaphore(value: 0)
            let firstDone = expectation(description: "first catalog finished")
            let secondDone = expectation(description: "second catalog and patch finished")
            let item: [String: Any] = ["source_id": Self.id(0), "name": "replacement",
                "media_kind": "photo", "album_id": "latest", "created_ms": 0,
                "modified_ms": 0, "size": 0, "descriptor": "{}"]
            DispatchQueue.global().async {
                defer { firstDone.fulfill() }
                do {
                    try store.withCatalogMutation {
                        try store.gallery(["op": "begin_catalog"])
                        try store.gallery(["op": "catalog", "items": [item]])
                        staged.signal()
                        guard release.wait(timeout: .now() + 5) == .success else {
                            XCTFail("test did not release first scan"); return
                        }
                        try store.gallery(["op": "finish_catalog"])
                    }
                } catch { XCTFail("first scan: \(error)") }
            }
            XCTAssertEqual(staged.wait(timeout: .now() + 5), .success)
            DispatchQueue.global().async {
                defer { secondDone.fulfill() }
                do {
                    try store.withCatalogMutation {
                        secondEntered.signal()
                        try store.gallery(["op": "begin_catalog"])
                        try store.gallery(["op": "catalog", "items": [item]])
                        try store.gallery(["op": "finish_catalog"])
                    }
                    let visible = try LocalCatalog.index(store: store, kind: nil, unbacked: false)
                    XCTAssertEqual(visible.entries.map(\.id), [Self.id(0)])
                    try store.withCatalogMutation {
                        try store.gallery(["op": "patch_catalog", "items": [],
                                           "removed_source_ids": [Self.id(0)]])
                    }
                } catch { XCTFail("second scan: \(error)") }
            }
            // A second whole session cannot reset the first scan's staged rows.
            XCTAssertEqual(secondEntered.wait(timeout: .now() + 0.1), .timedOut)
            release.signal()
            wait(for: [firstDone, secondDone], timeout: 10)
            XCTAssertEqual(secondEntered.wait(timeout: .now() + 1), .success)
            XCTAssertTrue(try LocalCatalog.index(store: store, kind: nil, unbacked: false).entries.isEmpty)
        }
    }

    func testCancelledCatalogWaiterDoesNotWriteAndReleasesLock() throws {
        try withCatalog(count: 2) { store in
            let holding = DispatchSemaphore(value: 0)
            let release = DispatchSemaphore(value: 0)
            let started = DispatchSemaphore(value: 0)
            let holderDone = expectation(description: "holder released")
            let cancelledDone = expectation(description: "cancelled waiter stopped")
            DispatchQueue.global().async {
                defer { holderDone.fulfill() }
                do {
                    try store.withCatalogMutation {
                        holding.signal()
                        XCTAssertEqual(release.wait(timeout: .now() + 5), .success)
                    }
                } catch { XCTFail("holder: \(error)") }
            }
            XCTAssertEqual(holding.wait(timeout: .now() + 5), .success)
            let worker = Task.detached {
                defer { cancelledDone.fulfill() }
                started.signal()
                do {
                    try store.withCatalogMutation { XCTFail("cancelled waiter must not write") }
                    XCTFail("expected cancellation")
                } catch is CancellationError {
                } catch { XCTFail("unexpected error: \(error)") }
            }
            XCTAssertEqual(started.wait(timeout: .now() + 5), .success)
            worker.cancel()
            release.signal()
            wait(for: [holderDone, cancelledDone], timeout: 10)
            let count = try store.withCatalogMutation {
                try LocalCatalog.index(store: store, kind: nil, unbacked: false).entries.count
            }
            XCTAssertEqual(count, 2)
        }
    }

    func testCompleteDirectoryAndVisibleDetailsAcrossNativePages() throws {
        let count = 16_003
        try withCatalog(count: count) { store in
            let expected = (0..<count).reversed().map(Self.id)
            var pages = 0
            let directory = try LocalCatalog.index(store: store, kind: nil, unbacked: false) { store, command in
                pages += 1
                return try store.gallery(command)
            }
            XCTAssertEqual(pages, 2)
            XCTAssertEqual(directory.entries.map(\.id), expected)
            XCTAssertEqual(directory.sections.flatMap { directory.entries(in: $0) }.map(\.id), expected)
            XCTAssertEqual(directory.positions[Self.id(0)], count - 1)
            let detailIDs = [Self.id(count - 1), Self.id(15_999), Self.id(0)]
            let rows = try LocalCatalog.items(store: store, ids: detailIDs + ["missing"])
            XCTAssertEqual(Set(rows.map(\.id)), Set(detailIDs))
            XCTAssertTrue(rows.allSatisfy { $0.state == "unknown" })
            let members = (0..<count).filter { $0.isMultiple(of: 2) }.map(Self.id)
            let videos = try LocalCatalog.index(store: store, kind: "video", unbacked: true, memberIDs: members)
            XCTAssertEqual(videos.entries.map(\.id), (0..<count).reversed().filter { $0.isMultiple(of: 6) }.map(Self.id))
            XCTAssertTrue(videos.entries.allSatisfy { $0.kind == "video" })
        }
    }

    func testDirectorySectionsGroupSeparatedUTCDaysAndPreserveAbsolutePositions() throws {
        let input: [(String, Int64)] = [
            ("epoch", 0), ("before", -1), ("next-z", 86_400_000),
            ("same-day", 86_399_999), ("next-a", 86_400_000),
        ]
        let entries = try input.map { id, created in
            try XCTUnwrap(LocalGalleryEntry(["source_id": id, "created_ms": created], calendar: UTCDate.calendar))
        }
        let directory = LocalGalleryDirectory(entries: entries)

        XCTAssertEqual(directory.sections.map { UTCDate.dayLabel($0.id) }, ["1970-01-02 UTC", "1970-01-01 UTC", "1969-12-31 UTC"])
        XCTAssertEqual(directory.sections.map { directory.entries(in: $0).map(\.id) },
            [["next-z", "next-a"], ["epoch", "same-day"], ["before"]])
        XCTAssertEqual(directory.entries.map(\.id), input.map { $0.0 })
        XCTAssertEqual(directory.positions, ["epoch": 0, "before": 1, "next-z": 2, "same-day": 3, "next-a": 4])
        XCTAssertTrue(LocalGalleryDirectory().sections.isEmpty)
    }

    func testAlbumMembershipCanOverlapAndChangesWithoutRewritingTheCatalog() throws {
        try withCatalog(count: 2_011, created: { Int64($0 / 3) * 1000 }) { store in
            let members = Array(500..<2_011) + Array(0..<501)
            let original = try LocalCatalog.index(store: store, kind: nil, unbacked: false)
            let large = try LocalCatalog.index(store: store, kind: nil, unbacked: true,
                memberIDs: members.map(Self.id) + ["missing"])
            XCTAssertEqual(large.entries.map(\.id), original.entries.map(\.id))
            XCTAssertEqual(large.entries.first?.id, Self.id(2_010))
            XCTAssertEqual(large.entries.dropFirst().first?.id, Self.id(2_007))

            let other = try LocalCatalog.index(store: store, kind: "video", unbacked: false,
                memberIDs: [3, 501, 500, 1_002].map(Self.id))
            XCTAssertEqual(other.entries.map(\.id), [1_002, 501, 3].map(Self.id))
            let updated = try LocalCatalog.index(store: store, kind: "video", unbacked: false,
                memberIDs: [3, 500, 1_002, 1_500].map(Self.id))
            XCTAssertEqual(updated.entries.map(\.id), [1_500, 1_002, 3].map(Self.id))
            XCTAssertTrue(try LocalCatalog.index(store: store, kind: nil, unbacked: false, memberIDs: []).entries.isEmpty)
            // The legacy persisted Android-style album association is never rewritten by iOS filtering.
            let storedIDs = [2_007, 2_001].map(Self.id)
            let stored = try XCTUnwrap(store.gallery(["op": "local_items", "source_ids": storedIDs]) as? [[String: Any]])
            XCTAssertEqual(stored.compactMap { $0["source_id"] as? String }, storedIDs)
            XCTAssertEqual(stored.compactMap { $0["album_id"] as? String }, ["b", "b"])
        }
    }

    func testDirectoryPaginatesBeyondTheNativeLimitAndKeepsDateAndBinaryIDOrder() throws {
        try withCatalog(count: 0) { store in
            let name = String(repeating: "x", count: 6 * 1024 * 1024)
            for (id, created) in [("a", 1000), ("A", 1000), ("é", 2000)] {
                let row: [String: Any] = ["source_id": id, "name": name, "media_kind": "photo", "album_id": "",
                    "created_ms": created, "modified_ms": created + 1, "size": 0, "descriptor": "{}"]
                try store.gallery(["op": "patch_catalog", "items": [row], "removed_source_ids": []])
            }
            var pages = 0
            let directory = try LocalCatalog.index(store: store, kind: nil, unbacked: false) { store, command in
                pages += 1
                return try store.gallery(command)
            }
            XCTAssertGreaterThan(pages, 1)
            XCTAssertEqual(directory.entries.map(\.id), ["é", "A", "a"])
            XCTAssertEqual(directory.entries.map(\.modified), [2001, 1001, 1001])
            XCTAssertTrue(directory.entries.allSatisfy { $0.name == name })
        }
    }

    func testDirectoryDiscardsPagesWhenTheRevisionChangesBetweenMembershipChunks() throws {
        try withCatalog(count: 1_001) { store in
            let members = (0...1_000).map(Self.id)
            var revision: String?
            var wrote = false
            XCTAssertThrowsError(try LocalCatalog.index(store: store, kind: nil, unbacked: false, memberIDs: members) { store, command in
                if let revision {
                    XCTAssertEqual(command["revision"] as? String, revision)
                    if command["source_ids"] as? [String] == [members[1_000]] {
                        XCTAssertNil(command["after"])
                        wrote = true
                        try store.gallery(["op": "patch_catalog", "items": [], "removed_source_ids": [members[0]]])
                    }
                }
                let response = try store.gallery(command)
                if revision == nil { revision = (response as? [String: Any])?["revision"] as? String }
                return response
            }) { error in
                guard let indexError = error as? LocalCatalog.IndexError, case .stale = indexError else {
                    return XCTFail("Unexpected error: \(error)")
                }
            }
            XCTAssertTrue(wrote)
            let current = try LocalCatalog.index(store: store, kind: nil, unbacked: false, memberIDs: members)
            XCTAssertEqual(current.entries.map(\.id), Array(members.dropFirst().reversed()))
        }
    }

    func testDirectoryRepeatsItsFiltersAfterAPinOnlyResponse() throws {
        try withCatalog(count: 0) { store in
            var calls = 0
            let result = try LocalCatalog.index(store: store, kind: "video", unbacked: true, memberIDs: ["one"]) { _, command in
                calls += 1
                XCTAssertEqual(command["op"] as? String, "local_index_page")
                XCTAssertEqual(command["media_kind"] as? String, "video")
                XCTAssertEqual(command["unbacked"] as? Bool, true)
                XCTAssertEqual(command["source_ids"] as? [String], ["one"])
                XCTAssertNil(command["after"])
                if calls == 1 {
                    XCTAssertNil(command["revision"])
                    return ["revision": "pin"]
                }
                XCTAssertEqual(command["revision"] as? String, "pin")
                return ["rows": [[String: Any]]()]
            }
            XCTAssertEqual(calls, 2)
            XCTAssertTrue(result.entries.isEmpty)
        }
    }

    func testAvailableIDsKeepOnlyVisibleCatalogRowsAcrossBatches() throws {
        try withCatalog(count: 2_011) { store in
            let removed = [Self.id(0), Self.id(1000), Self.id(2010)]
            let excluded = Self.id(2)
            let visible = Set((0..<2_011).map(Self.id)).subtracting(removed)
            let selected = visible.union(removed).union(["missing"])
            try store.gallery(["op": "patch_catalog", "items": [], "removed_source_ids": removed])
            try store.gallery(["op": "exclude", "source_id": excluded, "excluded": true])

            XCTAssertEqual(try LocalCatalog.availableIDs(store: store, ids: selected), visible)
            XCTAssertTrue(try LocalCatalog.availableIDs(store: store, ids: []).isEmpty)

            let retained = Self.id(1)
            let staged = "staged"
            let rows: [[String: Any]] = [retained, staged].map {
                ["source_id": $0, "name": $0, "media_kind": "photo", "album_id": "a",
                 "created_ms": 0, "modified_ms": 0, "size": 0, "descriptor": "{}"]
            }
            let requested: Set<String> = [retained, staged, removed[0]]
            try store.gallery(["op": "begin_catalog"])
            try store.gallery(["op": "catalog", "items": rows])
            XCTAssertEqual(try LocalCatalog.availableIDs(store: store, ids: requested), [retained])
            try store.gallery(["op": "finish_catalog"])
            XCTAssertEqual(try LocalCatalog.availableIDs(store: store, ids: requested), [retained, staged])
        }
    }

    @MainActor
    func testCloudChangesRefreshCurrentAlbumWithoutReinstatingPreviousQuery() async {
        let coordinator = BackupCoordinator()
        let identity = coordinator.gallerySyncIdentity
        let oldAlbum = UUID(), currentAlbum = UUID()
        coordinator.selectedRemoteAlbum = oldAlbum
        coordinator.recordGalleryChanges(true, for: identity)
        coordinator.selectedRemoteAlbum = currentAlbum
        var refreshedAlbums: [UUID?] = []
        await coordinator.refreshSynchronizedGallery(when: true) {
            refreshedAlbums.append(coordinator.selectedRemoteAlbum)
        }
        // A same-account sync may commit after the newer query was already loaded.
        coordinator.recordGalleryChanges(true, for: identity)
        await coordinator.refreshSynchronizedGallery(when: true) {
            refreshedAlbums.append(coordinator.selectedRemoteAlbum)
        }
        XCTAssertEqual(refreshedAlbums, [currentAlbum, currentAlbum])
        XCTAssertEqual(coordinator.selectedRemoteAlbum, currentAlbum)
    }

    @MainActor
    func testOldAccountOrCredentialGenerationCannotRequestCloudRefresh() async {
        let coordinator = BackupCoordinator()
        let identity = coordinator.gallerySyncIdentity
        coordinator.recordGalleryChanges(true, for: (identity.profile + "-different", identity.generation))
        coordinator.recordGalleryChanges(true, for: (identity.profile, identity.generation - 1))
        var refreshes = 0
        await coordinator.refreshSynchronizedGallery(when: true) { refreshes += 1 }
        XCTAssertFalse(coordinator.galleryRefreshPending)
        XCTAssertEqual(refreshes, 0)
        coordinator.recordGalleryChanges(true, for: identity)
        await coordinator.refreshSynchronizedGallery(when: true) { refreshes += 1 }
        XCTAssertEqual(refreshes, 1)
    }

    @MainActor
    func testFirstSyncBatchCommitsThenMalformedBatchFailsWithoutLosingRefresh() async throws {
        let profile = "gallery-sync-test-\(UUID().uuidString)"
        let support = try FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask,
            appropriateFor: nil, create: true)
        defer { try? FileManager.default.removeItem(at: support.appendingPathComponent(profile)) }
        let store = try TransferStore(profile: profile)
        try store.gallery(["op": "begin_snapshot", "sequence": Int64(0)])
        try store.gallery(["op": "snapshot_page", "cursor": NSNull(), "items": [], "next_cursor": NSNull()])
        let coordinator = BackupCoordinator()
        let identity = coordinator.gallerySyncIdentity
        let assetId = UUID().uuidString.lowercased()
        let missingAssetId = UUID().uuidString.lowercased()
        let synchronizer = GallerySynchronizer()
        do {
            _ = try await synchronizer.synchronize(store: store, profile: profile, read: { path in
                if path == "/v1/sync?after=0&limit=1000&include_assets=true" {
                    let asset: [String: Any] = ["asset_id": assetId, "source_asset_id": "fixture",
                        "media_kind": "photo", "source_created_at_ms": Int64(1), "favorite": false,
                        "archived": false, "trashed_at_ms": NSNull(), "tag_names": [], "resources": []]
                    return ["events": [Self.syncEvent(1, assetId), Self.syncEvent(2, assetId),
                        Self.syncEvent(3, missingAssetId)], "next_sequence": Int64(3), "has_more": true,
                        "assets": [assetId: asset, missingAssetId: NSNull()] as [String: Any]] as [String: Any]
                }
                if path == "/v1/sync?after=3&limit=1000&include_assets=true" {
                    return ["events": [Self.syncEvent(4, missingAssetId)], "next_sequence": Int64(4),
                        "has_more": false, "assets": [:] as [String: Any]] as [String: Any]
                }
                throw CloudSyncFixtureFailure.unexpectedRequest(path)
            }, onChange: { coordinator.recordGalleryChanges(true, for: identity) })
            XCTFail("A missing asset entry should reject the entire second page")
        } catch is ClientFailure { }
        let state = try XCTUnwrap(try store.gallery(["op": "state"]) as? [String: Any])
        XCTAssertEqual(state["sequence"] as? Int64, 3)
        XCTAssertTrue(coordinator.galleryRefreshPending)
        // Retrying an empty later page must not erase the already committed notification.
        let changed = try await synchronizer.synchronize(store: store, profile: profile, read: { path in
            guard path == "/v1/sync?after=3&limit=1000&include_assets=true" else {
                throw CloudSyncFixtureFailure.unexpectedRequest(path)
            }
            return ["events": [], "next_sequence": Int64(3), "has_more": false,
                "assets": [:] as [String: Any]] as [String: Any]
        }, onChange: { coordinator.recordGalleryChanges(true, for: identity) })
        XCTAssertFalse(changed)
        XCTAssertTrue(coordinator.galleryRefreshPending)
        var refreshes = 0
        await coordinator.refreshSynchronizedGallery(when: true) { refreshes += 1 }
        XCTAssertEqual(refreshes, 1)
    }

    private enum CloudSyncFixtureFailure: Error { case unexpectedRequest(String) }

    private static func syncEvent(_ sequence: Int64, _ id: String) -> [String: Any] {
        ["sequence": sequence, "entity_kind": "asset", "entity_id": id,
            "operation": "upsert", "changed_at_ms": sequence]
    }

    private static func id(_ index: Int) -> String { String(format: "media-%06d", index) }

    private func withCatalog(count: Int, created: (Int) -> Int64 = { Int64($0 * 1000) },
        body: (TransferStore) throws -> Void) throws {
        let profile = "local-pagination-test-\(UUID().uuidString)"
        let support = try FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask,
            appropriateFor: nil, create: true)
        defer { try? FileManager.default.removeItem(at: support.appendingPathComponent(profile)) }
        let store = try TransferStore(profile: profile)
        try store.gallery(["op": "begin_catalog"])
        for offset in stride(from: 0, to: count, by: 200) {
            let items: [[String: Any]] = (offset..<min(count, offset + 200)).map { index in
                ["source_id": Self.id(index), "name": "media-\(index)",
                 "media_kind": index.isMultiple(of: 3) ? "video" : "photo",
                 "album_id": index.isMultiple(of: 2) ? "a" : "b",
                 "created_ms": created(index), "modified_ms": Int64(index * 1000),
                 "size": 0, "descriptor": "{}"]
            }
            try store.gallery(["op": "catalog", "items": items])
        }
        try store.gallery(["op": "finish_catalog"])
        try body(store)
    }
}
