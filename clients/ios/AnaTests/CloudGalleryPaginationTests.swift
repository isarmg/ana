import XCTest

@testable import Ana

final class CloudGalleryPaginationTests: XCTestCase {
    @MainActor func testPendingFirstPageIsSharedAndFurtherPagesRequireAnotherRequest() async throws {
        let gate = PendingTimelineRequest(started: expectation(description: "first page requested"))
        let waiting = expectation(description: "second caller entered")
        let first = UUID(), second = UUID(), third = UUID()
        let requests = TimelineRequests()
        let (coordinator, _, cleanup) = try fixture { request in
            requests.record(request.cursor)
            switch request.cursor {
            case nil: gate.pause(request)
            case .some("second"): request.send([first, second, second], next: "third", sourcePrefix: "next-")
            case .some("third"): request.send([third], next: nil)
            default:
                XCTFail("Unexpected cursor \(String(describing: request.cursor))")
                request.send([], next: nil)
            }
        }
        defer { cleanup() }

        let refresh = Task { await coordinator.refreshLibrary() }
        await fulfillment(of: [gate.started], timeout: 5)
        let scope = coordinator.cloudGalleryPageScope
        let joiner = Task {
            waiting.fulfill()
            return await coordinator.loadLibraryPage(in: scope)
        }
        await fulfillment(of: [waiting], timeout: 5)
        try gate.finish([first], next: "second")
        await refresh.value
        let joined = await joiner.value

        XCTAssertTrue(joined)
        XCTAssertEqual(requests.cursors, [nil])
        XCTAssertEqual(coordinator.remoteAssets.map(\.id), [first])
        XCTAssertEqual(coordinator.nextCursor, "second")
        XCTAssertFalse(coordinator.libraryLoading)

        while await coordinator.loadLibraryPage(in: scope) { }
        XCTAssertEqual(requests.cursors, [nil, "second", "third"])
        XCTAssertEqual(coordinator.remoteAssets.map(\.id), [first, second, third])
        XCTAssertEqual(coordinator.remoteAssets.map(\.sourceAssetId), [first.uuidString, "next-\(second.uuidString)", third.uuidString])
        XCTAssertNil(coordinator.nextCursor)
    }

    @MainActor func testSyncRefreshRestoresOnlyPreviouslyLoadedPages() async throws {
        let first = UUID(), second = UUID(), third = UUID()
        let requests = TimelineRequests()
        let (coordinator, _, cleanup) = try fixture { request in
            requests.record(request.cursor)
            switch request.cursor {
            case nil: request.send([first], next: "second")
            case .some("second"): request.send([second], next: "third")
            case .some("third"): request.send([third], next: "unvisited")
            default:
                XCTFail("Automatic refresh must not load a previously unseen page")
                request.send([], next: nil)
            }
        }
        defer { cleanup() }

        await coordinator.refreshLibrary()
        let scope = coordinator.cloudGalleryPageScope
        for _ in 0..<2 {
            let loaded = await coordinator.loadLibraryPage(in: scope)
            XCTAssertTrue(loaded)
        }
        coordinator.recordGalleryChanges(true, for: coordinator.gallerySyncIdentity)
        await coordinator.refreshSynchronizedGallery(when: true) {
            await coordinator.refreshLibrary(preservingLoadedDepth: true)
        }

        XCTAssertEqual(requests.cursors, [nil, "second", "third", nil, "second", "third"])
        XCTAssertEqual(coordinator.remoteAssets.map(\.id), [first, second, third])
        XCTAssertEqual(coordinator.nextCursor, "unvisited")

        // A changed query must not inherit the previously loaded page count.
        coordinator.favoritesOnly = true
        await coordinator.refreshLibrary(preservingLoadedDepth: true)
        XCTAssertEqual(requests.cursors, [nil, "second", "third", nil, "second", "third", nil])

        let next = await coordinator.loadLibraryPage(in: coordinator.cloudGalleryPageScope)
        XCTAssertTrue(next)
        await coordinator.refreshLibrary()
        XCTAssertEqual(requests.cursors, [nil, "second", "third", nil, "second", "third", nil, "second", nil])
        XCTAssertEqual(coordinator.remoteAssets.map(\.id), [first])
    }

    func testMemoriesDepthIsResetOnlyWhenTheEffectiveDatesChange() throws {
        let calendar = UTCDate.calendar
        let firstDay = try XCTUnwrap(calendar.date(from: DateComponents(year: 2026, month: 2, day: 27)))
        let nextDay = firstDay.addingTimeInterval(86_400)
        let nextMonth = nextDay.addingTimeInterval(86_400)
        let query = CloudGalleryQuery(discovery: .memories, filters: CloudFilters(), album: nil,
            favorite: false, trash: false)
        var pages = CloudGalleryPagination()
        for (day, expectedDepth) in [(firstDay, 1), (nextDay, 2), (nextMonth, 1)] {
            let (scope, depth) = pages.begin(query: query, day: day, preservingDepth: true)
            XCTAssertEqual(depth, expectedDepth)
            XCTAssertTrue(pages.includes(scope, query: query))
            try pages.append(TimelinePage(items: [], nextCursor: "second"))
            try pages.append(TimelinePage(items: [], nextCursor: nil))
        }
    }

    @MainActor func testRepeatedCursorDoesNotPublishRejectedPage() async throws {
        let first = UUID(), second = UUID(), invalid = UUID()
        let (coordinator, _, cleanup) = try fixture { request in
            switch request.cursor {
            case nil: request.send([first], next: "second")
            case .some("second"): request.send([second], next: "third")
            case .some("third"): request.send([invalid], next: "second")
            default: XCTFail("Unexpected cursor"); request.send([], next: nil)
            }
        }
        defer { cleanup() }
        await coordinator.refreshLibrary()
        let scope = coordinator.cloudGalleryPageScope
        let accepted = await coordinator.loadLibraryPage(in: scope)
        let rejected = await coordinator.loadLibraryPage(in: scope)
        XCTAssertTrue(accepted)
        XCTAssertFalse(rejected)
        XCTAssertEqual(coordinator.remoteAssets.map(\.id), [first, second])
        XCTAssertEqual(coordinator.nextCursor, "third")
        XCTAssertEqual(coordinator.libraryError, RemoteLibraryError.invalidCursor.localizedDescription)
        XCTAssertFalse(coordinator.libraryLoading)
    }

    @MainActor func testReplacingQueryCancelsOldPageAndRejectsItsScope() async throws {
        let initial = UUID(), replacement = UUID()
        let started = expectation(description: "old cursor requested")
        let finished = expectation(description: "old page waiter released")
        let requests = TimelineRequests()
        let (coordinator, _, cleanup) = try fixture { request in
            requests.record(request.cursor)
            if request.queryValue("favorite") == "true" {
                request.send([replacement], next: nil)
            } else if request.cursor == nil {
                request.send([initial], next: "old-cursor")
            } else {
                started.fulfill()
            }
        }
        defer { cleanup() }
        await coordinator.refreshLibrary()
        let oldScope = coordinator.cloudGalleryPageScope
        let old = Task {
            let loaded = await coordinator.loadLibraryPage(in: oldScope)
            XCTAssertFalse(loaded)
            finished.fulfill()
        }
        defer { old.cancel() }
        await fulfillment(of: [started], timeout: 5)

        coordinator.favoritesOnly = true
        let rejected = expectation(description: "outdated scope rejected before refresh")
        let staleRequest = Task {
            let loaded = await coordinator.loadLibraryPage(in: oldScope)
            XCTAssertFalse(loaded)
            rejected.fulfill()
        }
        defer { staleRequest.cancel() }
        await fulfillment(of: [rejected], timeout: 5)
        await coordinator.refreshLibrary()
        await fulfillment(of: [finished], timeout: 5)

        XCTAssertEqual(requests.cursors, [nil, "old-cursor", nil])
        XCTAssertEqual(coordinator.remoteAssets.map(\.id), [replacement])
        XCTAssertFalse(coordinator.libraryLoading)
        XCTAssertNil(coordinator.libraryError)
    }

    @MainActor func testSameProfileCredentialReplacementCancelsThePage() async throws {
        let started = expectation(description: "initial page requested")
        let finished = expectation(description: "initial refresh released")
        let (coordinator, accounts, cleanup) = try fixture { _ in started.fulfill() }
        defer { cleanup() }
        let refresh = Task { await coordinator.refreshLibrary(); finished.fulfill() }
        defer { refresh.cancel() }
        await fulfillment(of: [started], timeout: 5)
        let oldScope = coordinator.cloudGalleryPageScope
        var replacement = accounts
        let device = try XCTUnwrap(accounts.active?.device)
        replacement.signIn(AccountSession(device: device, bearerToken: "replacement"))

        coordinator.applyAccountState(replacement)
        await fulfillment(of: [finished], timeout: 5)

        XCTAssertEqual(coordinator.profile, accounts.profile)
        XCTAssertNotEqual(coordinator.cloudGalleryPageScope, oldScope)
        XCTAssertTrue(coordinator.remoteAssets.isEmpty)
        XCTAssertFalse(coordinator.libraryLoading)
        XCTAssertNil(coordinator.libraryError)
    }

    @MainActor func testCommittedCloudChangeWaitsForPaginationAndRefreshesOnce() async throws {
        let asset = UUID()
        let gate = PendingTimelineRequest(started: expectation(description: "continuation requested"))
        let (coordinator, _, cleanup) = try fixture { request in
            if request.cursor == nil { request.send([asset], next: "pending") }
            else { gate.pause(request) }
        }
        defer { cleanup() }
        await coordinator.refreshLibrary()
        let scope = coordinator.cloudGalleryPageScope
        let paging = Task { await coordinator.loadLibraryPage(in: scope) }
        defer { paging.cancel() }
        await fulfillment(of: [gate.started], timeout: 5)

        coordinator.recordGalleryChanges(true, for: coordinator.gallerySyncIdentity)
        coordinator.recordGalleryChanges(false, for: coordinator.gallerySyncIdentity)
        var refreshes = 0
        await coordinator.refreshSynchronizedGallery(when: true) { refreshes += 1 }
        XCTAssertEqual(refreshes, 0)
        XCTAssertTrue(coordinator.galleryRefreshPending)
        XCTAssertEqual(coordinator.remoteAssets.map(\.id), [asset])

        try gate.finish([], next: nil)
        let loaded = await paging.value
        XCTAssertTrue(loaded)
        await coordinator.refreshSynchronizedGallery(when: true) { refreshes += 1 }
        await coordinator.refreshSynchronizedGallery(when: true) { refreshes += 1 }
        XCTAssertEqual(refreshes, 1)
        XCTAssertFalse(coordinator.galleryRefreshPending)
    }

    @MainActor func testCommittedCloudChangeWaitsForPreviewOrInactiveViewToBecomeReady() async throws {
        let asset = UUID()
        let (coordinator, _, cleanup) = try fixture { $0.send([asset], next: nil) }
        defer { cleanup() }
        await coordinator.refreshLibrary()

        var refreshes = 0
        // The screen reports false while previewing, selecting, backgrounded or off-tab.
        coordinator.recordGalleryChanges(true, for: coordinator.gallerySyncIdentity)
        await coordinator.refreshSynchronizedGallery(when: false) { refreshes += 1 }
        XCTAssertTrue(coordinator.galleryRefreshPending)
        XCTAssertEqual(coordinator.remoteAssets.map(\.id), [asset])
        XCTAssertEqual(refreshes, 0)
        await coordinator.refreshSynchronizedGallery(when: true) { refreshes += 1 }
        XCTAssertEqual(refreshes, 1)
    }

    @MainActor func testDeferredRefreshFailureIsVisibleAndExplicitRetryIsNotSuppressed() async throws {
        let asset = UUID()
        let requests = TimelineRequests()
        let (coordinator, _, cleanup) = try fixture { request in
            requests.record(request.cursor)
            if request.queryValue("favorite") == "true" {
                request.client?.urlProtocol(request, didFailWithError: URLError(.cannotConnectToHost))
            } else { request.send([asset], next: nil) }
        }
        defer { cleanup() }
        await coordinator.refreshLibrary()
        XCTAssertEqual(coordinator.remoteAssets.map(\.id), [asset])

        coordinator.favoritesOnly = true
        coordinator.recordGalleryChanges(true, for: coordinator.gallerySyncIdentity)
        await coordinator.refreshSynchronizedGallery(when: true) { await coordinator.refreshLibrary() }
        let error = try XCTUnwrap(coordinator.libraryError)
        XCTAssertFalse(error.isEmpty)
        XCTAssertEqual(coordinator.status, error)
        XCTAssertTrue(coordinator.remoteAssets.isEmpty)
        XCTAssertFalse(coordinator.libraryLoading)
        XCTAssertFalse(coordinator.galleryRefreshPending)
        var repeated = 0
        await coordinator.refreshSynchronizedGallery(when: true) { repeated += 1 }
        XCTAssertEqual(repeated, 0, "Do not automatically retry a displayed error in a hot loop")
        await coordinator.refreshLibrary()
        XCTAssertEqual(coordinator.libraryError, error, "Explicit retry executes even without a pending sync signal")
        XCTAssertEqual(requests.cursors.count, 3)
    }

    @MainActor func testDeviceListFailureStillSynchronizesGallery() async throws {
        let failures: [(TimelineURLProtocol) -> Void] = [
            { request in request.client?.urlProtocol(request, didFailWithError: URLError(.timedOut)) },
            { request in request.client?.urlProtocol(request, didFailWithError: URLError(.networkConnectionLost)) },
            { request in request.sendJSON(Data("{}".utf8), statusCode: 503) },
            { request in request.sendJSON(Data("invalid JSON".utf8)) }
        ]
        for fail in failures {
            let tag = UUID().uuidString.lowercased()
            let (coordinator, _, cleanup) = try fixture(routeAllRequests: true) { request in
                switch request.request.url?.path {
                case "/v1/devices":
                    fail(request)
                case "/v1/sync":
                    XCTAssertEqual(request.queryValue("after"), "0")
                    request.sendJSON(Data("""
                        {"events":[{"sequence":1,"entity_kind":"tag","entity_id":"\(tag)",
                        "operation":"upsert","changed_at_ms":1}],"next_sequence":1,"has_more":false,"assets":{}}
                        """.utf8))
                default:
                    XCTFail("Unexpected gallery request")
                    request.sendJSON(Data("{}".utf8), statusCode: 500)
                }
            }
            defer { cleanup() }
            let store = try coordinator.store()
            try store.gallery(["op": "begin_snapshot", "sequence": 0])
            try store.gallery(["op": "snapshot_page", "items": [], "cursor": NSNull(), "next_cursor": NSNull()])
            coordinator.remoteDevices = [RemoteDevice(id: "existing", name: "Existing device")]

            await coordinator.synchronizeGallery()

            let state = try store.gallery(["op": "state"]) as? [String: Any]
            XCTAssertEqual(state?["sequence"] as? Int64, 1)
            XCTAssertTrue(coordinator.galleryRefreshPending)
            XCTAssertEqual(coordinator.remoteDevices.map(\.id), ["existing"])
        }
    }

    @MainActor func testDeviceListAuthorizationFailureStillStopsSynchronization() async throws {
        for status in [401, 403] {
            let (coordinator, _, cleanup) = try fixture(routeAllRequests: true) { request in
                XCTAssertEqual(request.request.url?.path, "/v1/devices")
                request.sendJSON(Data("{}".utf8), statusCode: status)
            }
            defer { cleanup() }

            await coordinator.synchronizeGallery()

            XCTAssertTrue(coordinator.status.contains("HTTP \(status)"))
            XCTAssertFalse(coordinator.galleryRefreshPending)
        }
    }

    @MainActor func testAlbumRequestDoesNotHoldTheFirstOrNextPage() async throws {
        let album = PendingTimelineRequest(started: expectation(description: "album requested"))
        let first = UUID(), second = UUID(), albumId = UUID(), tagId = UUID()
        let (coordinator, _, cleanup) = try fixture(routeAllRequests: true) { request in
            switch request.request.url?.path {
            case "/v1/timeline":
                request.send([request.cursor == nil ? first : second], next: request.cursor == nil ? "second" : nil)
            case "/v1/albums": album.pause(request)
            case "/v1/tags": request.sendOption(id: tagId, name: "New tag", kind: "tag")
            default: XCTFail("Unexpected request"); request.sendJSON(Data(), statusCode: 500)
            }
        }
        defer { cleanup() }
        coordinator.remoteAlbums = [RemoteAlbum(albumId: UUID(), name: "Stored album")]
        let ready = expectation(description: "first page published")
        let refresh = Task { await coordinator.refreshLibrary(); ready.fulfill() }
        defer { refresh.cancel() }
        await fulfillment(of: [album.started, ready], timeout: 5)
        XCTAssertEqual(coordinator.remoteAssets.map(\.id), [first])
        XCTAssertEqual(coordinator.remoteAlbums.map(\.name), ["Stored album"])
        XCTAssertFalse(coordinator.libraryLoading)
        let loaded = await coordinator.loadLibraryPage(in: coordinator.cloudGalleryPageScope)
        XCTAssertTrue(loaded)
        try album.finishOption(id: albumId, name: "New album", kind: "album")
        await coordinator.libraryMetadataTask?.value
        XCTAssertEqual(coordinator.remoteAssets.map(\.id), [first, second])
        XCTAssertEqual(coordinator.remoteAlbums.map(\.id), [albumId])
        XCTAssertEqual(coordinator.remoteTags.map(\.id), [tagId])
        XCTAssertNil(coordinator.libraryError)
    }

    @MainActor func testCachedPagePublishesWhileOptionalMetadataIsStillPending() async throws {
        let album = PendingTimelineRequest(started: expectation(description: "album requested after fallback"))
        let requests = TimelineRequests()
        let asset = UUID()
        let (coordinator, _, cleanup) = try fixture(routeAllRequests: true) { request in
            switch request.request.url?.path {
            case "/v1/timeline":
                requests.record(request.cursor)
                if requests.cursors.count == 1 { request.send([asset], next: nil) }
                else { request.sendJSON(Data(), statusCode: 503) }
            case "/v1/albums" where requests.cursors.count > 1: album.pause(request)
            case "/v1/albums", "/v1/tags": request.sendJSON(Data("[]".utf8))
            default: XCTFail("Unexpected request"); request.sendJSON(Data(), statusCode: 500)
            }
        }
        defer { cleanup() }
        await coordinator.refreshLibrary()
        await coordinator.libraryMetadataTask?.value
        let ready = expectation(description: "cached page published")
        let refresh = Task { await coordinator.refreshLibrary(); ready.fulfill() }
        defer { refresh.cancel() }
        await fulfillment(of: [album.started, ready], timeout: 5)
        XCTAssertEqual(coordinator.remoteAssets.map(\.id), [asset])
        XCTAssertTrue(coordinator.status.hasPrefix("离线缓存"))
        XCTAssertFalse(coordinator.libraryLoading)
        XCTAssertNil(coordinator.libraryError)
        try album.finishOption(id: UUID(), name: "Refreshed", kind: "album")
        await coordinator.libraryMetadataTask?.value
    }

    @MainActor func testOptionalMetadataFailuresPreserveExistingOptionsAndTheTimeline() async throws {
        for (albumStatus, tagStatus) in [(200, 200), (503, 200), (200, 503)] {
            let asset = UUID(), newAlbum = UUID(), newTag = UUID()
            let (coordinator, _, cleanup) = try fixture(routeAllRequests: true) { request in
                switch request.request.url?.path {
                case "/v1/timeline": request.send([asset], next: nil)
                case "/v1/albums": request.sendOption(id: newAlbum, name: "New album", kind: "album", status: albumStatus)
                case "/v1/tags": request.sendOption(id: newTag, name: "New tag", kind: "tag", status: tagStatus)
                default: XCTFail("Unexpected request"); request.sendJSON(Data(), statusCode: 500)
                }
            }
            defer { cleanup() }
            let oldAlbum = RemoteAlbum(albumId: UUID(), name: "Stored album")
            let oldTag = RemoteTag(tagId: UUID(), name: "Stored tag")
            coordinator.remoteAlbums = [oldAlbum]
            coordinator.remoteTags = [oldTag]
            await coordinator.refreshLibrary()
            await coordinator.libraryMetadataTask?.value
            XCTAssertEqual(coordinator.remoteAssets.map(\.id), [asset])
            XCTAssertEqual(coordinator.remoteAlbums.map(\.id), [albumStatus == 200 ? newAlbum : oldAlbum.id])
            XCTAssertEqual(coordinator.remoteTags.map(\.id), [tagStatus == 200 ? newTag : oldTag.id])
            XCTAssertFalse(coordinator.libraryLoading)
            XCTAssertNil(coordinator.libraryError)
        }
    }

    @MainActor func testRetiredQueryDiscardsLateOptions() async throws {
        for kind in ["album", "tag"] {
            let pending = PendingTimelineRequest(started: expectation(description: "\(kind) requested"))
            let newAlbum = UUID()
            let (coordinator, _, cleanup) = try fixture(routeAllRequests: true) { request in
                switch request.request.url?.path {
                case "/v1/timeline": request.send([UUID()], next: nil)
                case "/v1/albums" where kind == "album": pending.pause(request)
                case "/v1/albums": request.sendOption(id: newAlbum, name: "Fresh album", kind: "album")
                case "/v1/tags" where kind == "tag": pending.pause(request)
                default: XCTFail("Retired albums must not begin a tag request"); request.sendJSON(Data(), statusCode: 500)
                }
            }
            defer { cleanup() }
            let oldAlbum = RemoteAlbum(albumId: UUID(), name: "Stored album")
            let oldTag = RemoteTag(tagId: UUID(), name: "Stored tag")
            coordinator.remoteAlbums = [oldAlbum]
            coordinator.remoteTags = [oldTag]
            await coordinator.refreshLibrary()
            await fulfillment(of: [pending.started], timeout: 5)
            XCTAssertEqual(coordinator.remoteAlbums.map(\.id), [kind == "tag" ? newAlbum : oldAlbum.id])
            coordinator.favoritesOnly = true
            try pending.finishOption(id: UUID(), name: "Retired option", kind: kind)
            await coordinator.libraryMetadataTask?.value
            XCTAssertEqual(coordinator.remoteAlbums.map(\.id), [kind == "tag" ? newAlbum : oldAlbum.id])
            XCTAssertEqual(coordinator.remoteTags.map(\.id), [oldTag.id])
        }
    }

    @MainActor private func fixture(routeAllRequests: Bool = false, _ route: @escaping (TimelineURLProtocol) -> Void) throws
        -> (BackupCoordinator, AccountState, @MainActor () -> Void) {
        let host = "\(UUID().uuidString.lowercased()).timeline.example.test"
        let base = try XCTUnwrap(URL(string: "https://\(host)"))
        let device = AccountDevice(server: base.absoluteString, username: "fixture",
            accountId: UUID(), deviceId: UUID())
        var accounts = AccountState()
        accounts.signIn(AccountSession(device: device, bearerToken: "fixture"))
        let directory = try FileManager.default.url(for: .applicationSupportDirectory,
            in: .userDomainMask, appropriateFor: nil, create: true).appendingPathComponent(accounts.profile)
        TimelineURLProtocol.setRoute(route, for: host, allRequests: routeAllRequests)
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [TimelineURLProtocol.self]
        let session = URLSession(configuration: config)
        let connection = RemoteLibrary(serverURL: base, token: "fixture", session: session)
        let coordinator = BackupCoordinator(accounts: accounts, replaceBackgroundRequest: { _ in }, library: connection)
        return (coordinator, accounts, {
            coordinator.applyAccountState(AccountState())
            TimelineURLProtocol.setRoute(nil, for: host)
            try? FileManager.default.removeItem(at: directory)
        })
    }
}

private final class PendingTimelineRequest {
    let started: XCTestExpectation
    private let lock = NSLock()
    private var request: TimelineURLProtocol?

    init(started: XCTestExpectation) { self.started = started }

    func pause(_ request: TimelineURLProtocol) {
        lock.lock()
        self.request = request
        lock.unlock()
        started.fulfill()
    }

    func finish(_ ids: [UUID], next: String?) throws {
        try take().send(ids, next: next)
    }

    func finishOption(id: UUID, name: String, kind: String) throws {
        try take().sendOption(id: id, name: name, kind: kind)
    }

    private func take() throws -> TimelineURLProtocol {
        lock.lock()
        let pending = request
        request = nil
        lock.unlock()
        return try XCTUnwrap(pending)
    }
}

private final class TimelineRequests {
    private let lock = NSLock()
    private var recorded: [String?] = []

    func record(_ cursor: String?) {
        lock.lock(); defer { lock.unlock() }
        recorded.append(cursor)
    }

    var cursors: [String?] {
        lock.lock(); defer { lock.unlock() }
        return recorded
    }
}

private final class TimelineURLProtocol: URLProtocol {
    private static let lock = NSLock()
    private static var routes: [String: (allRequests: Bool, action: (TimelineURLProtocol) -> Void)] = [:]
    static func setRoute(_ action: ((TimelineURLProtocol) -> Void)?, for host: String, allRequests: Bool = false) {
        lock.lock(); defer { lock.unlock() }
        routes[host] = action.map { (allRequests, $0) }
    }

    override class func canInit(with request: URLRequest) -> Bool { request.url?.host?.hasSuffix(".timeline.example.test") == true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    var cursor: String? { queryValue("cursor") }
    func queryValue(_ name: String) -> String? {
        guard let url = request.url else { return nil }
        return URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?.first { $0.name == name }?.value
    }

    override func startLoading() {
        let host = request.url?.host
        Self.lock.lock()
        let route = host.flatMap { Self.routes[$0] }
        Self.lock.unlock()
        if request.url?.path != "/v1/timeline", route?.allRequests != true {
            sendJSON(Data("[]".utf8))
            return
        }
        if let route { route.action(self) }
        else { client?.urlProtocol(self, didFailWithError: URLError(.cancelled)) }
    }

    override func stopLoading() { }

    func send(_ ids: [UUID], next: String?, sourcePrefix: String = "") {
        let items: [[String: Any]] = ids.map { id in
            ["asset_id": id.uuidString, "source_asset_id": sourcePrefix + id.uuidString, "media_kind": "photo", "source_created_at_ms": 1,
             "favorite": false, "archived": false, "trashed_at_ms": NSNull(), "tag_names": [String](), "resources": [String]()]
        }
        do {
            sendJSON(try JSONSerialization.data(withJSONObject: ["items": items, "next_cursor": next as Any? ?? NSNull()]))
        } catch { client?.urlProtocol(self, didFailWithError: error) }
    }

    func sendOption(id: UUID, name: String, kind: String, status: Int = 200) {
        do {
            let data = try JSONSerialization.data(withJSONObject: [["\(kind)_id": id.uuidString, "name": name]])
            sendJSON(data, statusCode: status)
        } catch { client?.urlProtocol(self, didFailWithError: error) }
    }

    func sendJSON(_ data: Data, statusCode: Int = 200) {
        guard let url = request.url,
            let response = HTTPURLResponse(url: url, statusCode: statusCode, httpVersion: "HTTP/1.1",
                headerFields: ["Content-Type": "application/json"]) else { return }
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: data)
        client?.urlProtocolDidFinishLoading(self)
    }
}
