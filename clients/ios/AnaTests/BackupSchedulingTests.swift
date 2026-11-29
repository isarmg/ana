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

    @MainActor func testPendingForegroundRunDoesNotCrossCredentialChanges() async throws {
        let old = account()
        var new = old
        let device = try XCTUnwrap(old.active?.device)
        new.signIn(AccountSession(device: device, bearerToken: "replacement-token"))
        defer { cleanUp(old) }
        let started = expectation(description: "old account started")
        var release: CheckedContinuation<Void, Never>?
        defer { release?.resume() }
        var generations: [Int] = []
        var runs: [BackupRun] = []
        let coordinator = BackupCoordinator(accounts: old, backupWork: { coordinator, run in
            generations.append(coordinator.gallerySyncIdentity.generation)
            runs.append(run)
            guard runs.count == 1 else { return }
            await withCheckedContinuation { continuation in
                release = continuation
                started.fulfill()
            }
        }, replaceBackgroundRequest: { _ in })

        let foreground = Task { await coordinator.runBackup() }
        await fulfillment(of: [started], timeout: 2)
        await coordinator.runBackup(automatic: true)
        coordinator.applyAccountState(new)
        await coordinator.runBackup()
        release?.resume()
        release = nil
        await foreground.value

        XCTAssertEqual(coordinator.profile, old.profile)
        XCTAssertEqual(generations, [0, 1])
        XCTAssertEqual(runs, [.manual, .manual])
        await coordinator.refreshTransfers().value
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
