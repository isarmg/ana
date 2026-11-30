import XCTest
import AnaRust
@testable import Ana

final class RustClientABITests: XCTestCase {
    func testImportedHeaderMatchesNativeLibraryAndErrorsAreExplicit() {
        XCTAssertEqual(ana_ffi_abi_revision(), UInt32(XCSC_FFI_ABI_REVISION))
        var output = XcscFfiResultV1()
        XCTAssertEqual(ana_stats_v1(0, &output), Int32(XCSC_FFI_INVALID_HANDLE))
        XCTAssertEqual(output.status, Int32(XCSC_FFI_INVALID_HANDLE))
        XCTAssertEqual(output.value, 0)
        XCTAssertGreaterThan(output.bytes.length, 0)
        XCTAssertEqual(xcsc_ffi_result_free_v1(&output), Int32(XCSC_FFI_OK))
        XCTAssertNil(output.bytes.data)
        XCTAssertEqual(output.bytes.length, 0)
        XCTAssertEqual(xcsc_ffi_result_free_v1(&output), Int32(XCSC_FFI_OK))
    }

    func testSystemVarAliasResolvesBeforeNativeDatabaseOpen() throws {
        let temporary = FileManager.default.temporaryDirectory.appendingPathComponent("alias-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: temporary, withIntermediateDirectories: false)
        defer { try? FileManager.default.removeItem(at: temporary) }
        let canonical = try BackupDirectory.canonicalSystemDirectory(temporary)
        // Force an actual symlink even when the simulator's container has no /var.
        let alias = temporary.appendingPathComponent("system-alias")
        let destination = temporary.appendingPathComponent("support")
        try FileManager.default.createDirectory(at: destination, withIntermediateDirectories: false)
        try FileManager.default.createSymbolicLink(at: alias, withDestinationURL: destination)
        let resolved = try BackupDirectory.canonicalSystemDirectory(alias)
        XCTAssertEqual(resolved.path, canonical.appendingPathComponent("support").path)
        let db = resolved.appendingPathComponent(MobileContractV1.databaseFilename).path
        try autoreleasepool {
            let client = try RustClient(databasePath: db)
            let update = try XCTUnwrap(client.transfer(["op": "presentation_snapshot_if_changed"]) as? [String: Any])
            let snapshot = try XCTUnwrap(update["snapshot"] as? [String: Any])
            let batches = try XCTUnwrap(snapshot["batches"] as? [[String: Any]])
            XCTAssertTrue(batches.isEmpty)
        }
        _ = try RustClient(databasePath: db)
        // Product-owned aliases are still rejected instead of silently resolved.
        XCTAssertThrowsError(try RustClient(databasePath: alias.appendingPathComponent(MobileContractV1.databaseFilename).path))
    }

    func testNativeFailureDescriptionIsVisible() {
        XCTAssertEqual(ClientFailure.message("备份记录暂时不可用").localizedDescription, "备份记录暂时不可用")
    }

    func testGalleryCursorRetainsFullIntegerPrecision() throws {
        let temporary = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: temporary, withIntermediateDirectories: false)
        defer { try? FileManager.default.removeItem(at: temporary) }
        let root = try BackupDirectory.canonicalSystemDirectory(temporary)
        let client = try RustClient(databasePath: root.appendingPathComponent(MobileContractV1.databaseFilename).path)
        let sequence: Int64 = 9_007_199_254_740_993
        try client.transfer(["op": "gallery", "command": ["op": "begin_snapshot", "sequence": sequence]])
        let state = try client.transfer(["op": "gallery", "command": ["op": "state"]]) as? [String: Any]
        XCTAssertEqual(state?["sequence"] as? Int64, sequence)
    }

    func testDeviceSessionRefreshReusesQueueAndIdentityDriftFailsClosed() throws {
        let server = "https://backup.example.com"
        let account = UUID(), replacement = UUID(), device = UUID()
        var profiles = Set<String>()
        defer {
            if let support = try? FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask,
                appropriateFor: nil, create: false) {
                for profile in profiles { try? FileManager.default.removeItem(at: support.appendingPathComponent(profile)) }
            }
        }
        try autoreleasepool {
            var stores: [String: TransferStore] = [:]
            func bind(accountId: UUID = account) throws -> (profile: String, store: TransferStore) {
                try TransferStore.bindAccount(server: server, accountId: accountId, deviceId: device) { key in
                    profiles.insert(key)
                    if let value = stores[key] { return value }
                    let value = try TransferStore(profile: key); stores[key] = value; return value
                }
            }
            let original = try bind()
            let batch = UUID().uuidString
            try original.store.client.transfer(["op": "create_batch", "id": batch,
                "items": [["id": "selected", "source": "local-photo"]]])
            let repaired = try bind()
            XCTAssertEqual(original.profile, repaired.profile)
            let update = try XCTUnwrap(repaired.store.presentationUpdate(knownRevision: nil))
            XCTAssertEqual(update.batches.map(\.id), [batch])
            let binding = try original.store.client.transfer(["op": "binding"]) as? [String: Any]
            XCTAssertEqual((binding?["account_id"] as? String).flatMap(UUID.init(uuidString:)), account)
            XCTAssertThrowsError(try bind(accountId: replacement))
        }
    }

    func testRustClientUsesLengthDelimitedUnicodeAndClosesBeforeReopen() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("ffi-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: false)
        defer { try? FileManager.default.removeItem(at: root) }
        let path = root.appendingPathComponent(MobileContractV1.databaseFilename).path
        var client: RustClient? = try RustClient(databasePath: path)
        XCTAssertTrue(try XCTUnwrap(client).needs(asset: "中文😀", resource: "resource", modifiedMs: 1))
        client = nil
        let reopened = try RustClient(databasePath: path)
        XCTAssertTrue(try reopened.needs(asset: "中文😀", resource: "resource", modifiedMs: 1))
        XCTAssertThrowsError(try RustClient(databasePath: root.appendingPathComponent("wrong.sqlite").path))
    }
}
