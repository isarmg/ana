import XCTest

@testable import Ana

final class BackupSchedulingTests: XCTestCase {
    @MainActor func testForegroundProcessesSixtyAndLargerBatchesWithoutAutomaticBackup() async {
        for available in [60, 61] {
            let state = account()
            defer { cleanUp(state) }
            var uploaded = 0
            let coordinator = BackupCoordinator(accounts: state, backupWork: { _, run in
                XCTAssertEqual(run, .manual)
                for index in 0..<available {
                    try run.checkUploadBudget(index)
                    uploaded += 1
                }
                try run.checkUploadBudget(uploaded)
            }, replaceBackgroundRequest: { _ in XCTFail("Manual work should not require system scheduling") })

            XCTAssertFalse(coordinator.backupPreferences.autoBackup)
            await coordinator.runBackup()
            XCTAssertEqual(uploaded, available)
            XCTAssertEqual(coordinator.status, "")
            XCTAssertFalse(coordinator.running)
            await coordinator.refreshTransfers().value
        }
    }

    @MainActor func testBackgroundCompletesItsWindowAndArmsTheNextRequest() async {
        let state = account()
        defer { cleanUp(state) }
        var uploaded = 0
        var requests: [BackupPreferences?] = []
        let coordinator = BackupCoordinator(accounts: state, backupWork: { _, run in
            XCTAssertEqual(run, .background)
            XCTAssertEqual(requests.count, 1)
            for index in 0..<61 {
                try run.checkUploadBudget(index)
                uploaded += 1
            }
        }, replaceBackgroundRequest: { requests.append($0) })
        enableAutomaticBackup(coordinator)
        requests.removeAll()

        let completed = await coordinator.runScheduledBackup()

        XCTAssertTrue(completed)
        XCTAssertEqual(uploaded, 60)
        XCTAssertEqual(coordinator.status, "")
        XCTAssertEqual(requests, [coordinator.backupPreferences])
        await coordinator.refreshTransfers().value
    }

    @MainActor func testOverlappingSystemDeliveryRearmsWithoutStartingASecondRun() async {
        let state = account()
        defer { cleanUp(state) }
        let started = expectation(description: "foreground started")
        var release: CheckedContinuation<Void, Never>?
        defer { release?.resume() }
        var runs: [BackupRun] = []
        var requests: [BackupPreferences?] = []
        let coordinator = BackupCoordinator(accounts: state, backupWork: { _, run in
            runs.append(run)
            guard runs.count == 1 else { return }
            await withCheckedContinuation { continuation in
                release = continuation
                started.fulfill()
            }
        }, replaceBackgroundRequest: { requests.append($0) })
        enableAutomaticBackup(coordinator)
        requests.removeAll()

        let foreground = Task { await coordinator.runBackup() }
        await fulfillment(of: [started], timeout: 2)
        let completed = await coordinator.runScheduledBackup()
        XCTAssertTrue(completed)
        XCTAssertEqual(requests, [coordinator.backupPreferences])
        XCTAssertEqual(runs, [.manual])
        release?.resume()
        release = nil
        await foreground.value
        XCTAssertEqual(runs, [.manual])
        await coordinator.refreshTransfers().value
    }

    @MainActor func testRetryHandoffOutlivesTheExpiringBackgroundTask() async throws {
        let state = account()
        defer { cleanUp(state) }
        let backgroundStarted = expectation(description: "background started")
        let manualStarted = expectation(description: "manual retry started separately")
        var requests: [BackupPreferences?] = []
        let coordinator = BackupCoordinator(accounts: state, backupWork: { _, run in
            switch run {
            case .background:
                XCTAssertEqual(requests.count, 1)
                backgroundStarted.fulfill()
                try await Task.sleep(for: .seconds(60))
            case .manual:
                XCTAssertFalse(Task.isCancelled)
                manualStarted.fulfill()
            case .foregroundAutomatic:
                XCTFail("An explicit retry should not start another automatic scan")
            }
        }, replaceBackgroundRequest: { requests.append($0) })
        enableAutomaticBackup(coordinator)
        requests.removeAll()
        let store = try coordinator.store()
        let batch = UUID().uuidString
        let item = UUID().uuidString
        try store.client.transfer(["op": "create_batch", "id": batch, "items": [["id": item, "source": "fixture"]]])
        try store.setItem(batch: batch, item: item, state: "blocked")

        let background = Task { await coordinator.runScheduledBackup() }
        defer { background.cancel() }
        await fulfillment(of: [backgroundStarted], timeout: 2)
        await coordinator.changeBatch(batch, retry: true)
        XCTAssertEqual(try store.nextPendingUpload()?.item, item)
        background.cancel()
        let completed = await background.value

        XCTAssertFalse(completed)
        XCTAssertEqual(requests, [coordinator.backupPreferences])
        await fulfillment(of: [manualStarted], timeout: 2)
        XCTAssertFalse(coordinator.running)
        await coordinator.refreshTransfers().value
    }

    @MainActor func testReplacingCredentialsCancelsBackupAndStartsOnlyFreshWork() async throws {
        for initial in [BackupRun.manual, .background] {
            let old = account()
            var new = old
            let device = try XCTUnwrap(old.active?.device)
            new.signIn(AccountSession(device: device, bearerToken: "replacement-token"))
            defer { cleanUp(old) }
            let started = expectation(description: "old backup started")
            let interrupted = expectation(description: "old backup wait was cancelled")
            let replacement = expectation(description: "new backup started")
            var generations: [Int] = []
            var runs: [BackupRun] = []
            let coordinator = BackupCoordinator(accounts: old, backupWork: { coordinator, run in
                generations.append(coordinator.gallerySyncIdentity.generation)
                runs.append(run)
                if runs.count == 1 {
                    started.fulfill()
                    do { try await Task.sleep(for: .seconds(8)) }
                    catch is CancellationError {
                        interrupted.fulfill()
                        throw CancellationError()
                    }
                    XCTFail("Replacing credentials should interrupt the old wait")
                } else {
                    XCTAssertFalse(Task.isCancelled)
                    replacement.fulfill()
                }
            }, replaceBackgroundRequest: { _ in })
            if initial == .background { enableAutomaticBackup(coordinator) }

            let oldWork = Task {
                if initial == .background {
                    let completed = await coordinator.runScheduledBackup()
                    XCTAssertFalse(completed)
                } else {
                    await coordinator.runBackup()
                }
            }
            await fulfillment(of: [started], timeout: 2)
            await coordinator.runBackup(automatic: true)
            coordinator.applyAccountState(new)
            await coordinator.runBackup()
            await fulfillment(of: [interrupted, replacement], timeout: 2)
            await oldWork.value

            XCTAssertEqual(coordinator.profile, old.profile)
            XCTAssertEqual(generations, [0, 1])
            XCTAssertEqual(runs, [initial, .manual])
            await coordinator.refreshTransfers().value
        }
    }

    @MainActor func testCancelledInFlightUploadRecordsRetryBeforePropagating() async throws {
        let state = account()
        defer { cleanUp(state) }
        let store = try TransferStore(profile: state.profile)
        let batch = try stageUploads(["cancelled"], in: store)
        let drain = BackupQueueDrain(store: store, run: .manual)
        var interrupted: PreparedJob?

        do {
            try await drain.drain(checkCurrent: {}, submit: { job in
                interrupted = job
                try store.client.transfer(["op": "mark_uploading", "job_id": job.jobId])
                throw CancellationError()
            }, settled: { XCTFail("Cancellation must stop the run") })
            XCTFail("Expected upload cancellation")
        } catch is CancellationError {}

        let job = try XCTUnwrap(interrupted)
        let update = try XCTUnwrap(store.presentationUpdate(knownRevision: nil))
        XCTAssertEqual(update.batches.first?.items.first?["upload_error"] as? String, CancellationError().localizedDescription)
        XCTAssertEqual(try store.client.transfer(["op": "has_pending_upload"]) as? Bool, true)

        try store.client.transfer(["op": "retry_batch", "batch_id": batch])
        let retried = try XCTUnwrap(store.client.next(stagingRoot: store.staging.path))
        XCTAssertEqual(retried.jobId, job.jobId)
        XCTAssertEqual(retried.generationId, job.generationId)
    }

    @MainActor func testSupersededUploadIsRecordedAndLaterJobIsStillAttempted() async throws {
        let state = account()
        defer { cleanUp(state) }
        let store = try TransferStore(profile: state.profile)
        _ = try stageUploads(["first", "second"], in: store)
        let drain = BackupQueueDrain(store: store, run: .manual)
        var attempted: [String] = []
        var settled = 0
        try await drain.drain(checkCurrent: {}, submit: { job in
            attempted.append(job.request.sourceAssetId)
            if attempted.count == 1 { throw UploadFailure.superseded }
            throw CoordinatorFailure.message("fixture rejection")
        }, settled: { settled += 1 })

        XCTAssertEqual(Set(attempted), ["first", "second"])
        XCTAssertEqual(settled, 2)
        let update = try XCTUnwrap(store.presentationUpdate(knownRevision: nil))
        let errors = update.batches.flatMap(\.items).reduce(into: [String: String]()) { errors, item in
            if let id = item["id"] as? String, let error = item["upload_error"] as? String { errors[id] = error }
        }
        let superseded = try XCTUnwrap(attempted.first)
        let later = try XCTUnwrap(attempted.dropFirst().first)
        XCTAssertEqual(errors[superseded], "upload_superseded")
        XCTAssertEqual(errors[later], "fixture rejection")
        XCTAssertEqual(try store.client.transfer(["op": "has_pending_upload"]) as? Bool, false)
    }

    private func stageUploads(_ items: [String], in store: TransferStore) throws -> String {
        let batch = UUID().uuidString
        try store.client.transfer(["op": "create_batch", "id": batch,
            "items": items.map { ["id": $0, "source": "fixture"] }])
        for item in items {
            let source = store.staging.appendingPathComponent("sources").appendingPathComponent(item)
            let bytes = Data("fixture \(item)".utf8)
            try bytes.write(to: source)
            try store.client.enqueue(EnqueueInput(product: MobileContractV1.product,
                applicationVersion: MobileContractV1.applicationVersion, revision: MobileContractV1.revision,
                stateEpoch: MobileContractV1.stateEpoch, sourceAssetId: item, sourceResourceId: "original",
                mediaKind: "photo", role: "primary", filePath: source.path, filename: "\(item).jpg", mimeType: "image/jpeg",
                sourceCreatedAtMs: 1, modifiedMs: 1, sourceSize: UInt64(bytes.count), metadataJson: nil,
                removeSourceAfterPrepare: true, batchId: batch, batchItemId: item))
        }
        return batch
    }

    private func account() -> AccountState {
        let device = AccountDevice(server: "https://scheduling-test.invalid", username: "fixture",
            accountId: UUID(), deviceId: UUID())
        var state = AccountState()
        state.signIn(AccountSession(device: device, bearerToken: "fixture-token"))
        return state
    }

    @MainActor private func enableAutomaticBackup(_ coordinator: BackupCoordinator) {
        var preferences = coordinator.backupPreferences
        preferences.autoBackup = true
        preferences.selectedAlbumIds = ["fixture-album"]
        coordinator.updateBackupPreferences(preferences)
    }

    private func cleanUp(_ state: AccountState) {
        MobileContractV1.preferences.removeObject(forKey: "account-backup-settings-v1.\(state.profile)")
        if let support = try? FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask,
            appropriateFor: nil, create: false) {
            try? FileManager.default.removeItem(at: support.appendingPathComponent(state.profile))
        }
    }
}
