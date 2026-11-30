import Combine
import XCTest

@testable import Ana

final class TransferPresentationTests: XCTestCase {
  func testResourceVersionDistinguishesSameSizeEditsAndValidatesMediaResponse() throws {
    let id = UUID()
    let before = String(repeating: "a", count: 64)
    let after = String(repeating: "b", count: 64)
    let previous = try resource(id: id, digest: before)
    let current = try resource(id: id, digest: after)
    let account = UUID().uuidString.lowercased()
    let content = "\"\(after)\""
    let preview = "\"\(account):\(after):preview1600-v1\""
    XCTAssertNotEqual(previous.cacheIdentity, current.cacheIdentity)
    XCTAssertEqual(current.contentETag, content)
    XCTAssertTrue(current.acceptsETag(content, preview: false))
    XCTAssertTrue(current.acceptsETag(preview, preview: true))
    XCTAssertFalse(current.acceptsETag(previous.contentETag, preview: false))
    XCTAssertFalse(current.acceptsETag(preview, preview: false))
    XCTAssertFalse(current.acceptsETag(content, preview: true))
    XCTAssertFalse(current.acceptsETag("\"\(account):\(before):preview1600-v1\"", preview: true))
    XCTAssertFalse(current.acceptsETag(nil, preview: false))
    XCTAssertFalse(current.acceptsETag(nil, preview: true))
  }

  func testResourceDecodeRejectsMissingAndInvalidDigests() {
    XCTAssertThrowsError(try resource(digest: nil))
    let malformed: [Any] = [
      NSNull(), 42, "", String(repeating: "a", count: 63), String(repeating: "a", count: 65),
      String(repeating: "A", count: 64), String(repeating: "a", count: 63) + "/", String(repeating: "ａ", count: 64),
    ]
    for digest in malformed { XCTAssertThrowsError(try resource(digest: digest)) }
  }

  private func resource(id: UUID = UUID(), size: UInt64 = 42, digest: Any?) throws -> RemoteResource {
    var payload: [String: Any] = [
      "resource_id": id.uuidString, "role": "primary", "filename": "one.jpg", "mime_type": "image/jpeg",
      "content_size": size, "storage_encoding": "plain-v1", "manifest_path": "/v1/resources/\(id)",
      "content_path": "/v1/resources/\(id)/content", "metadata": NSNull(),
    ]
    payload["content_blake3"] = digest
    let decoder = JSONDecoder()
    decoder.keyDecodingStrategy = .convertFromSnakeCase
    return try decoder.decode(RemoteResource.self, from: JSONSerialization.data(withJSONObject: payload))
  }

  func testRateUsesRecentBytesAndDecaysWhenTransferStalls() {
    var rate = TransferRate()
    XCTAssertFalse(rate.hasRecordedBytes)
    XCTAssertEqual(rate.bytesPerSecond(at: 100), 0)
    rate.start(at: 100)
    XCTAssertFalse(rate.hasRecordedBytes)
    rate.record(bytes: 1_000, at: 100.5)
    rate.record(bytes: 1_000, at: 101)
    XCTAssertTrue(rate.hasRecordedBytes)
    XCTAssertEqual(rate.bytesPerSecond(at: 101), 2_000, accuracy: 0.001)
    XCTAssertEqual(rate.bytesPerSecond(at: 102.5), 500, accuracy: 0.001)
    XCTAssertEqual(rate.bytesPerSecond(at: 103), 0)
    rate.reset()
    rate.record(bytes: 10_000, at: 104)
    XCTAssertFalse(rate.hasRecordedBytes)
    XCTAssertEqual(rate.bytesPerSecond(at: 105), 0)
  }
  func testRateKeepsARecentWindowAcrossPartsAndIgnoresInvalidSamples() {
    var rate = TransferRate()
    rate.start(at: 0)
    for index in 1...24 { rate.record(bytes: 1_000, at: Double(index) / 4) }
    XCTAssertEqual(rate.bytesPerSecond(at: 6), 4_000, accuracy: 0.001)
    rate.record(bytes: 1_000, at: 6)
    XCTAssertEqual(rate.bytesPerSecond(at: 6), 4_500, accuracy: 0.001)
    rate.record(bytes: -100, at: 6)
    rate.record(bytes: 100, at: .nan)
    XCTAssertEqual(rate.bytesPerSecond(at: 6), 4_500, accuracy: 0.001)
    XCTAssertEqual(rate.bytesPerSecond(at: .infinity), 0)
  }
  func testRateFormattingUsesReadableUnits() {
    XCTAssertEqual(TransferRate.formatted(0), "0 KB/s")
    XCTAssertEqual(TransferRate.formatted(-1), "0 KB/s")
    XCTAssertEqual(TransferRate.formatted(.infinity), "0 KB/s")
    XCTAssertEqual(TransferRate.formatted(1_200), "1.2 KB/s")
    XCTAssertEqual(TransferRate.formatted(1_250_000), "1.2 MB/s")
    XCTAssertEqual(TransferRate.formatted(2_400_000_000), "2.4 GB/s")
  }
  @MainActor func testChangingAccountClearsBothTransferRates() {
    let coordinator = BackupCoordinator()
    coordinator.uploadRate.start(at: 100)
    coordinator.downloadRate.start(at: 100)
    coordinator.uploadRate.record(bytes: 10_000, at: 101)
    coordinator.downloadRate.record(bytes: 20_000, at: 101)
    XCTAssertGreaterThan(coordinator.uploadRate.bytesPerSecond(at: 101), 0)
    XCTAssertGreaterThan(coordinator.downloadRate.bytesPerSecond(at: 101), 0)
    coordinator.applyAccountState(AccountState())
    XCTAssertFalse(coordinator.uploadRate.hasRecordedBytes)
    XCTAssertFalse(coordinator.downloadRate.hasRecordedBytes)
    XCTAssertEqual(coordinator.uploadRate.bytesPerSecond(at: 101), 0)
    XCTAssertEqual(coordinator.downloadRate.bytesPerSecond(at: 101), 0)
  }
  func testOldAndNewTransfersContributeToTheSameProgress() {
    let old = UploadPhoto(
      id: "old", batchID: "first", name: "old", source: .photoKit("old"),
      item: ["state": "queued", "resources": 2, "complete": 2])
    let new = UploadPhoto(
      id: "new", batchID: "second", name: "new", source: .photoKit("new"),
      item: ["state": "queued", "resources": 2, "complete": 0])
    XCTAssertEqual(TransferProgress.upload([old]), 1)
    XCTAssertEqual(TransferProgress.upload([old, new]), 0.5)
    XCTAssertEqual(TransferProgress.upload([old, new], active: ["new": 0.5]), 0.625)
    let oldDownload = DownloadTransfer(
      id: UUID(), name: "old", total: 100, bytes: 100, phase: "已保存到手机")
    let newDownload = DownloadTransfer(id: UUID(), name: "new", total: 300, bytes: 0, phase: "等待下载")
    XCTAssertEqual(TransferProgress.download([oldDownload]), 1)
    XCTAssertEqual(TransferProgress.download([oldDownload, newDownload]), 0.25)
    var current = newDownload
    current.bytes = 150
    current.phase = "正在下载"
    XCTAssertEqual(TransferProgress.download([oldDownload, current]), 0.625)
  }
  @MainActor func testAddingUploadsDuringAnExistingRunImmediatelyAccumulatesPhotosInOrder()
    async throws
  {
    let device = AccountDevice(server: "https://queue-test.invalid", username: "fixture", accountId: UUID(), deviceId: UUID())
    var state = AccountState()
    state.signIn(AccountSession(device: device, bearerToken: "fixture-token"))
    let started = expectation(description: "initial backup started")
    var release: CheckedContinuation<Void, Never>?
    var runs: [BackupRun] = []
    var coordinator: BackupCoordinator? = BackupCoordinator(accounts: state, backupWork: { _, run in
      runs.append(run)
      if runs.count == 1 {
        await withCheckedContinuation { continuation in
          release = continuation
          started.fulfill()
        }
      }
    })
    let profile = coordinator!.profile
    let support = try FileManager.default.url(
      for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
    defer {
      release?.resume()
      coordinator = nil
      try? FileManager.default.removeItem(at: support.appendingPathComponent(profile))
    }
    func descriptor(_ id: String) throws -> String {
      String(
        decoding: try JSONSerialization.data(withJSONObject: [
          "kind": "photokit", "id": id, "name": id,
        ]), as: UTF8.self)
    }
    let initial = Task { await coordinator!.runBackup(automatic: true) }
    await fulfillment(of: [started], timeout: 2)
    await coordinator!.enqueueLocal(try [descriptor("first"), descriptor("second")])
    XCTAssertEqual(coordinator!.uploadPhotos.map(\.name), ["first", "second"])
    await coordinator!.enqueueLocal(try [descriptor("third")])
    XCTAssertEqual(coordinator!.uploadPhotos.map(\.name), ["first", "second", "third"])
    XCTAssertEqual(coordinator!.batches.count, 2)
    XCTAssertEqual(
      try coordinator!.store().nextPendingUpload()?.item,
      coordinator!.batches[0].items[0]["id"] as? String)
    release?.resume()
    release = nil
    await initial.value
    await coordinator!.refreshTransfers().value
    XCTAssertEqual(runs, [.foregroundAutomatic, .manual])
  }
  @MainActor func testAddingDownloadsAccumulatesPhotosInOrderAndRetainsOldProgress() {
    let coordinator = BackupCoordinator()
    defer { coordinator.applyAccountState(AccountState()) }
    func asset(_ name: String) -> RemoteAsset {
      RemoteAsset(
        assetId: UUID(), sourceAssetId: name, mediaKind: "photo", sourceCreatedAtMs: 0,
        favorite: false, archived: false, trashedAtMs: nil, tagNames: [], resources: [])
    }
    let first = asset("first")
    let second = asset("second")
    let third = asset("third")
    coordinator.enqueueDownloads([first, second])
    coordinator.downloads[0].phase = "已保存到手机"
    coordinator.downloads[0].bytes = coordinator.downloads[0].total
    coordinator.enqueueDownloads([third])
    XCTAssertEqual(
      coordinator.downloads.compactMap { $0.asset?.id }, [first.id, second.id, third.id])
    XCTAssertTrue(coordinator.downloads[0].isCompleted)
    XCTAssertEqual(TransferProgress.download(coordinator.downloads), 1.0 / 3, accuracy: 0.001)
  }
  @MainActor func testReselectingFailedDownloadReplacesPendingTileAndCompletesProgress() throws {
    let coordinator = BackupCoordinator()
    defer { coordinator.applyAccountState(AccountState()) }
    let asset = RemoteAsset(assetId: UUID(), sourceAssetId: "retry", mediaKind: "photo",
      sourceCreatedAtMs: 0, favorite: false, archived: false, trashedAtMs: nil, tagNames: [],
      resources: [try resource(size: 100, digest: String(repeating: "b", count: 64))])
    let failed = DownloadTransfer(id: UUID(), name: "one.jpg", total: 100, bytes: 50,
      phase: "下载失败：fixture", asset: asset)
    coordinator.downloads = [failed]
    coordinator.enqueueDownloads([asset])
    XCTAssertEqual(coordinator.downloads.count, 1)
    XCTAssertNotEqual(coordinator.downloads[0].id, failed.id)
    XCTAssertEqual(coordinator.downloads[0].bytes, 0)
    coordinator.enqueueDownloads([asset])
    XCTAssertEqual(coordinator.downloads.count, 1)
    coordinator.downloads[0].bytes = 100
    coordinator.downloads[0].phase = "已保存到手机"
    XCTAssertTrue(coordinator.downloads.filter { !$0.isCompleted }.isEmpty)
    XCTAssertEqual(TransferProgress.download(coordinator.downloads), 1)
    coordinator.clearCompletedDownloads()
    XCTAssertTrue(coordinator.downloads.isEmpty)
  }
  @MainActor func testDownloadRetryPreservesUnrelatedFailuresAndCompletedHistory() {
    for phase in ["下载失败：fixture", "已取消"] {
      let coordinator = BackupCoordinator()
      defer { coordinator.applyAccountState(AccountState()) }
      func asset(_ name: String) -> RemoteAsset {
        RemoteAsset(assetId: UUID(), sourceAssetId: name, mediaKind: "photo", sourceCreatedAtMs: 0,
          favorite: false, archived: false, trashedAtMs: nil, tagNames: [], resources: [])
      }
      let one = asset("one"), other = asset("other")
      let old = DownloadTransfer(id: UUID(), name: "one", total: 100, bytes: 50, phase: phase, asset: one)
      let saved = DownloadTransfer(id: UUID(), name: "one", total: 100, bytes: 100, phase: "已保存到手机", asset: one)
      let unrelated = DownloadTransfer(id: UUID(), name: "other", total: 100, bytes: 50, phase: phase, asset: other)
      let unknown = DownloadTransfer(id: UUID(), name: "unknown", total: 100, bytes: 50, phase: phase)
      coordinator.downloads = [old, saved, unrelated, unknown]
      coordinator.enqueueDownloads([one])
      XCTAssertEqual(coordinator.downloads.dropLast().map(\.id), [saved.id, unrelated.id, unknown.id])
      XCTAssertEqual(coordinator.downloads.last?.bytes, 0)
      XCTAssertFalse(coordinator.downloads.contains { $0.id == old.id })
      coordinator.applyAccountState(AccountState())
      XCTAssertTrue(coordinator.downloads.isEmpty)
    }
  }
  func testPhotosKeepQueueOrderAndResourcesDoNotCreateDuplicateTiles() throws {
    func item(_ id: String) throws -> [String: Any] {
      let descriptor = try JSONSerialization.data(withJSONObject: [
        "kind": "photokit", "id": id, "name": "\(id).jpg",
      ])
      return [
        "id": id, "source": String(decoding: descriptor, as: UTF8.self), "state": "queued",
        "resources": 3, "complete": 1,
      ]
    }
    let first = TransferBatch(
      id: "first", count: 2, complete: 0, cancelled: false, items: try [item("one"), item("two")])
    let second = TransferBatch(
      id: "second", count: 1, complete: 0, cancelled: false, items: try [item("three")])
    let cancelled = TransferBatch(
      id: "cancelled", count: 1, complete: 0, cancelled: true, items: try [item("four")])
    let photos = UploadPhoto.photos(in: [first, second, cancelled])
    XCTAssertEqual(photos.map(\.name), ["one.jpg", "two.jpg", "three.jpg"])
    if case .photoKit(let id) = photos[0].source {
      XCTAssertEqual(id, "one")
    } else {
      XCTFail("A PhotoKit descriptor must retain its asset identifier")
    }
    XCTAssertEqual(
      TransferGrid.rows(photos, columns: 2).flatMap(\.items).map(\.id), photos.map(\.id))
    XCTAssertEqual(
      TransferGrid.rows(photos, columns: 8).flatMap(\.items).map(\.id), photos.map(\.id))
  }
  func testUploadProgressIncludesCurrentResourceAndWaitsForPreparation() {
    let pending = UploadPhoto(
      id: "one", batchID: "batch", name: "one", source: .photoKit("one"),
      item: ["state": "pending", "resources": 1, "complete": 1, "originals_expected": 2])
    XCTAssertFalse(pending.isCompleted)
    XCTAssertEqual(pending.progress, 1.0 / 3, accuracy: 0.001)
    XCTAssertEqual(TransferProgress.upload([pending], active: ["one": 0.5]), 0.5, accuracy: 0.001)
    let done = UploadPhoto(
      id: "two", batchID: "batch", name: "two", source: .photoKit("two"),
      item: ["state": "queued", "resources": 2, "complete": 2])
    XCTAssertEqual(
      TransferProgress.upload([pending, done], active: ["one": 0.5]), 0.75, accuracy: 0.001)
    let blocked = UploadPhoto(
      id: "blocked", batchID: "batch", name: "blocked", source: .unavailable,
      item: ["state": "blocked", "resources": 2, "complete": 2])
    XCTAssertFalse(blocked.isCompleted)
    XCTAssertLessThan(blocked.progress, 1)
  }
  func testDownloadProgressUsesBytesWithoutTreatingVerificationFailureAsComplete() {
    let saved = DownloadTransfer(id: UUID(), name: "one", total: 100, bytes: 100, phase: "已保存到手机")
    let ongoing = DownloadTransfer(id: UUID(), name: "two", total: 300, bytes: 100, phase: "正在下载")
    XCTAssertEqual(TransferProgress.download([saved, ongoing]), 0.5, accuracy: 0.001)
    let failed = DownloadTransfer(
      id: UUID(), name: "failed", total: 100, bytes: 100, phase: "下载失败：校验失败")
    XCTAssertLessThan(TransferProgress.download([failed]), 1)
    XCTAssertEqual(TransferProgress.download([]), 0)
  }
  func testPinchRangeAndGridRows() {
    XCTAssertEqual(TransferGrid.columns(start: 3, scale: 2), 2)
    XCTAssertEqual(TransferGrid.columns(start: 3, scale: 0.5), 6)
    XCTAssertEqual(TransferGrid.columns(start: 3, scale: 20), 1)
    XCTAssertEqual(TransferGrid.columns(start: 3, scale: 0.01), 8)
    XCTAssertEqual(TransferGrid.columns(start: 3, scale: .nan), 3)
    XCTAssertTrue(TransferGrid.rows([DownloadTransfer](), columns: 3).isEmpty)
  }
  @MainActor func testClearingOnlyRemovesCompletedDownloads() {
    let coordinator = BackupCoordinator()
    let saved = DownloadTransfer(id: UUID(), name: "saved", total: 10, bytes: 10, phase: "已保存到手机")
    let pending = DownloadTransfer(id: UUID(), name: "pending", total: 10, bytes: 0, phase: "等待下载")
    coordinator.downloads = [saved, pending]
    coordinator.clearCompletedDownloads()
    XCTAssertEqual(coordinator.downloads.map(\.id), [pending.id])
    coordinator.clearCompletedDownloads()
    XCTAssertEqual(coordinator.downloads.map(\.id), [pending.id])
  }
  func testStoreKeepsFIFOOrderAcrossReopen() throws {
    let profile = "transfer-order-\(UUID().uuidString)"
    let support = try FileManager.default.url(
      for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
    defer { try? FileManager.default.removeItem(at: support.appendingPathComponent(profile)) }
    let ids = (0..<3).map { _ in UUID().uuidString }
    try autoreleasepool {
      let store = try TransferStore(profile: profile)
      for id in ids {
        try store.client.transfer([
          "op": "create_batch", "id": id, "items": [["id": "selected", "source": "{}"]],
        ])
      }
      let update = try XCTUnwrap(store.presentationUpdate(knownRevision: nil))
      XCTAssertEqual(update.batches.map(\.id), ids)
      try store.client.transfer(["op": "cancel_batch", "batch_id": ids[1]])
    }
    let reopened = try TransferStore(profile: profile)
    let update = try XCTUnwrap(reopened.presentationUpdate(knownRevision: nil))
    XCTAssertEqual(update.batches.map(\.id), ids)
    XCTAssertEqual(update.batches.map(\.cancelled), [false, true, false])
    XCTAssertEqual(update.batches.map(\.count), [1, 1, 1])
    XCTAssertEqual(update.batches.map { $0.items.count }, [1, 0, 1])
    XCTAssertEqual(update.photos.compactMap(\.batchID), [ids[0], ids[2]])
  }

  @MainActor func testConditionalRefreshDetectsClientAndExternalWritesAndResetsOnCredentials() async throws {
    let device = AccountDevice(server: "https://transfer-refresh.test", username: "fixture",
      accountId: UUID(), deviceId: UUID())
    var accounts = AccountState()
    accounts.signIn(AccountSession(device: device, bearerToken: "first"))
    let coordinator = BackupCoordinator(accounts: accounts, replaceBackgroundRequest: { _ in })
    let profile = coordinator.profile
    let support = try FileManager.default.url(
      for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
    defer { try? FileManager.default.removeItem(at: support.appendingPathComponent(profile)) }
    func addBatch(_ name: String, store: TransferStore) throws {
      let source = "{\"kind\":\"photokit\",\"id\":\"\(name)\",\"name\":\"\(name)\"}"
      try store.client.transfer(["op": "create_batch", "id": UUID().uuidString,
        "items": [["id": name, "source": source]]])
    }

    await coordinator.refreshTransfers().value
    var publications: [[String]] = []
    let observation = coordinator.$uploadPhotos.dropFirst().sink { publications.append($0.map(\.name)) }
    defer { observation.cancel() }
    await coordinator.refreshTransfers().value
    XCTAssertTrue(publications.isEmpty)

    let store = try coordinator.store()
    try addBatch("same-client", store: store)
    await coordinator.refreshTransfers().value
    XCTAssertEqual(publications, [["same-client"]])

    let external = try TransferStore(profile: profile)
    try addBatch("other-client", store: external)
    await coordinator.refreshTransfers().value
    XCTAssertEqual(publications, [["same-client"], ["same-client", "other-client"]])

    await coordinator.refreshTransfers().value
    XCTAssertEqual(publications.count, 2, "An explicit check also skips unchanged snapshots")

    let oldRefresh = coordinator.refreshTransfers()
    accounts.signIn(AccountSession(device: device, bearerToken: "replacement"))
    coordinator.applyAccountState(accounts)
    await oldRefresh.value
    XCTAssertTrue(coordinator.uploadPhotos.isEmpty)
    XCTAssertTrue(try coordinator.store() === store)
    await coordinator.refreshTransfers().value
    XCTAssertEqual(coordinator.uploadPhotos.map(\.name), ["same-client", "other-client"])
  }

  func testConditionalRefreshPagesOrdinaryRowsAndRejectsAStaleCursor() throws {
    let profile = "transfer-paged-\(UUID().uuidString)"
    let support = try FileManager.default.url(
      for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
    defer { try? FileManager.default.removeItem(at: support.appendingPathComponent(profile)) }
    let store = try TransferStore(profile: profile)
    let padding = String(repeating: " ", count: 4 * 1024 * 1024)
    let first = UUID().uuidString
    let second = UUID().uuidString
    for (id, name) in [(first, "first"), (second, "second")] {
      let source = "{\"kind\":\"photokit\",\"id\":\"\(name)\",\"name\":\"\(name)\"}" + padding
      try store.client.transfer(["op": "create_batch", "id": id,
        "items": [["id": name, "source": source]]])
    }
    let raw = try XCTUnwrap(store.client.transfer(["op": "presentation_snapshot_if_changed"]) as? [String: Any])
    let cursor = try XCTUnwrap(raw["next_cursor"] as? String)
    XCTAssertNil(raw["fragment"])
    let update = try XCTUnwrap(store.presentationUpdate(knownRevision: nil))
    XCTAssertEqual(update.batches.map(\.id), [first, second])
    XCTAssertEqual(update.photos.map(\.name), ["first", "second"])
    XCTAssertNil(try store.presentationUpdate(knownRevision: update.revision))

    let external = try TransferStore(profile: profile)
    try external.setItem(batch: second, item: "second", state: "blocked", error: "fixture write")
    let stale = try XCTUnwrap(store.client.transfer([
      "op": "presentation_snapshot_if_changed", "cursor": cursor,
    ]) as? [String: Any])
    XCTAssertEqual(stale["stale"] as? Bool, true)
    XCTAssertNil(stale["snapshot"])
    let changed = try XCTUnwrap(store.presentationUpdate(knownRevision: update.revision))
    XCTAssertNotEqual(changed.revision, update.revision)
    XCTAssertEqual(changed.photos.map(\.name), ["first", "second"])
    XCTAssertEqual(changed.photos.map(\.error), [nil, "fixture write"])
  }

  func testConditionalRefreshReassemblesOneRowLargerThanTheNativeResponseLimit() throws {
    let profile = "transfer-fragment-\(UUID().uuidString)"
    let support = try FileManager.default.url(
      for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
    defer { try? FileManager.default.removeItem(at: support.appendingPathComponent(profile)) }
    let store = try TransferStore(profile: profile)
    let id = UUID().uuidString
    let source = "{\"kind\":\"photokit\",\"id\":\"large\",\"name\":\"原片\"}"
      + String(repeating: " ", count: 9 * 1024 * 1024)
    let message = String(repeating: "e", count: 9 * 1024 * 1024) + "失败"
    try store.client.transfer(["op": "create_batch", "id": id, "items": [["id": "large", "source": source]]])
    try store.setItem(batch: id, item: "large", state: "blocked", error: message)

    let update = try XCTUnwrap(store.presentationUpdate(knownRevision: nil))
    XCTAssertEqual(update.batches.map(\.id), [id])
    XCTAssertEqual(update.photos.map(\.name), ["原片"])
    XCTAssertEqual(update.photos.first?.state, "blocked")
    XCTAssertTrue(update.photos.first?.error == message)
    XCTAssertTrue(update.batches.first?.items.first?["source"] as? String == source)
    XCTAssertNil(try store.presentationUpdate(knownRevision: update.revision))
  }
}
