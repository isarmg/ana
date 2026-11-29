import CoreFoundation
import Foundation
import CryptoKit

// Keep the existing local gallery directory used before login.
func signedOutProfileKey() -> String {
    "b3aba28d35866a66799b23731f20096d5837e799b6b8933a433e3d7b34c7b524"
}

func deviceProfileKey(server: String, deviceId: UUID) -> String {
    let normalized = server.trimmingCharacters(in: .whitespacesAndNewlines).trimmingCharacters(in: CharacterSet(charactersIn: "/"))
    return SHA256.hash(data: Data("ana-instance-v1\n\(normalized)\n\(deviceId.uuidString.lowercased())".utf8))
        .map { String(format: "%02x", $0) }.joined()
}

struct TransferBatch: Identifiable {
    let id: String
    let count: Int
    let complete: Int
    let cancelled: Bool
    let items: [[String: Any]]

    var isCompleted: Bool { count > 0 && complete == count }
}

// The native JSON rows are immutable snapshots, handed from one reader to the UI actor.
struct TransferPresentationUpdate: @unchecked Sendable {
    let revision: String
    let batches: [TransferBatch]
    let photos: [UploadPhoto]
}

final class TransferStore: @unchecked Sendable {
    static func bindAccount(server: String, accountId: UUID, deviceId: UUID,
                            open: (String) throws -> TransferStore = { try TransferStore(profile: $0) }) throws -> (profile: String, store: TransferStore) {
        let profile = deviceProfileKey(server: server, deviceId: deviceId)
        let target = try open(profile)
        let binding: [String: Any]?
        do { binding = try target.client.transfer(["op": "binding"]) as? [String: Any] }
        catch { throw ClientFailure.message("读取本地账户绑定失败：\(error.localizedDescription)") }
        let matches = binding == nil || ((binding?["server"] as? String) == server &&
            (binding?["account_id"] as? String).flatMap(UUID.init(uuidString:)) == accountId &&
            (binding?["device_id"] as? String).flatMap(UUID.init(uuidString:)) == deviceId)
        guard matches else { throw ClientFailure.message("服务器、账户或设备与本地备份记录不符。原备份队列已保留") }
        do {
            try target.client.transfer(["op": "bind", "server": server,
                "account_id": accountId.uuidString, "device_id": deviceId.uuidString])
        } catch { throw ClientFailure.message("服务器认证成功，但本地绑定失败：\(error.localizedDescription)") }
        return (profile, target)
    }

    // Catalog availability is staged across multiple native commands. Keep the
    // entire scan (or incremental patch) exclusive, not just each SQL call.
    private let catalogMutationLock = NSLock()
    func withCatalogMutation<T>(_ body: () throws -> T) throws -> T {
        catalogMutationLock.lock()
        defer { catalogMutationLock.unlock() }
        try Task.checkCancellation()
        return try body()
    }

    let client: RustClient
    let staging: URL
    init(profile: String) throws {
        let systemSupport = try FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask,
            appropriateFor: nil, create: true)
        let support = try BackupDirectory.canonicalSystemDirectory(systemSupport)
            .appendingPathComponent(profile, isDirectory: true)
        try FileManager.default.createDirectory(at: support, withIntermediateDirectories: true,
            attributes: [.posixPermissions: 0o700])
        do { client = try RustClient(databasePath: support.appendingPathComponent(MobileContractV1.databaseFilename).path) }
        catch { throw ClientFailure.message("打开手机备份数据库失败：\(error.localizedDescription)") }
        staging = support.appendingPathComponent(MobileContractV1.stagingDirectory, isDirectory: true)
        try FileManager.default.createDirectory(at: staging.appendingPathComponent("sources"), withIntermediateDirectories: true,
            attributes: [.posixPermissions: 0o700])
    }
    @discardableResult
    func gallery(_ command: [String: Any]) throws -> Any {
        try client.transfer(["op": "gallery", "command": command])
    }

    func presentationUpdate(knownRevision: String?) throws -> TransferPresentationUpdate? {
        let invalid = ClientFailure.message("本地传输列表结构无效")
        var revision: String?
        var cursor: String?
        var seenCursors = Set<String>()
        var summaries: [[String: Any]] = []
        var items: [[String: Any]] = []
        var automatic: [UploadPhoto] = []
        var fragmentSection: String?
        var fragmentBytes = Data()
        repeat {
            try Task.checkCancellation()
            var command: [String: Any] = ["op": "presentation_snapshot_if_changed"]
            if let cursor { command["cursor"] = cursor }
            else if let knownRevision { command["known_revision"] = knownRevision }
            guard let update = try client.transfer(command) as? [String: Any],
                let token = update["revision"] as? String, !token.isEmpty else { throw invalid }
            try Task.checkCancellation()
            if let stale = update["stale"] {
                guard jsonBool(stale) == true, update.count == 2 else { throw invalid }
                return nil
            }
            guard let value = update["snapshot"] else {
                guard cursor == nil, token == knownRevision, update.count == 1 else { throw invalid }
                return nil
            }
            guard revision == nil || revision == token,
                let page = value as? [String: Any],
                let pageBatches = page["batches"] as? [[String: Any]], cursor == nil || pageBatches.isEmpty,
                let pageItems = page["items"] as? [[String: Any]],
                let pageAutomatic = page["automatic_uploads"] as? [[String: Any]] else { throw invalid }
            revision = token
            summaries += pageBatches
            if let next = update["next_cursor"] {
                guard let next = next as? String, !next.isEmpty, seenCursors.insert(next).inserted else { throw invalid }
                cursor = next
            } else { cursor = nil }
            if let raw = update["fragment"] {
                guard cursor != nil, pageItems.isEmpty, pageAutomatic.isEmpty,
                    let fragment = raw as? [String: Any],
                    let section = fragment["section"] as? String, section == "items" || section == "automatic_uploads",
                    fragmentSection == nil || fragmentSection == section,
                    let last = jsonBool(fragment["last"]),
                    let encoded = fragment["data"] as? String,
                    let bytes = Data(base64Encoded: encoded), !bytes.isEmpty,
                    bytes.count <= 4 * 1024 * 1024 else { throw invalid }
                fragmentSection = section
                fragmentBytes.append(bytes)
                if last {
                    guard let row = try JSONSerialization.jsonObject(with: fragmentBytes) as? [String: Any] else { throw invalid }
                    if section == "items" { items.append(row) }
                    else { automatic += try automaticPhotos([row]) }
                    fragmentSection = nil
                    fragmentBytes = Data()
                }
            } else {
                guard fragmentSection == nil else { throw invalid }
                items += pageItems
                automatic += try automaticPhotos(pageAutomatic)
            }
        } while cursor != nil
        guard fragmentSection == nil, let revision else { throw invalid }
        try Task.checkCancellation()
        let byBatch = try Dictionary(grouping: items) { item in
            guard let id = item["batch_id"] as? String else { throw invalid }
            return id
        }
        let batches = try decodeBatches(summaries) { byBatch[$0] ?? [] }
        return TransferPresentationUpdate(revision: revision, batches: batches,
            photos: automatic + UploadPhoto.photos(in: batches))
    }

    private func jsonBool(_ value: Any?) -> Bool? {
        guard let number = value as? NSNumber, CFGetTypeID(number) == CFBooleanGetTypeID() else { return nil }
        return number.boolValue
    }

    func batches() throws -> [TransferBatch] {
        guard let rows = try client.transfer(["op": "batches"]) as? [[String: Any]] else {
            throw ClientFailure.message("本地传输列表结构无效")
        }
        // The native history is newest first; preparation and presentation use FIFO order.
        return try decodeBatches(Array(rows.reversed())) { id in
            guard let items = try client.transfer(["op": "items", "batch_id": id]) as? [[String: Any]] else {
                throw ClientFailure.message("本地传输项目结构无效")
            }
            return items
        }
    }

    private func decodeBatches(_ rows: [[String: Any]], items: (String) throws -> [[String: Any]]) throws -> [TransferBatch] {
        try rows.map { row in
            guard let id = row["id"] as? String, let count = row["items"] as? Int,
                let complete = row["complete"] as? Int, let cancelled = row["cancelled"] as? Bool,
                count >= 0, complete >= 0, complete <= count else {
                throw ClientFailure.message("本地传输批次结构无效")
            }
            let batchItems = try (cancelled ? [] : items(id))
            return TransferBatch(id: id, count: count, complete: complete,
                cancelled: cancelled, items: batchItems)
        }
    }
    func setItem(batch: String, item: String, state: String, error: String? = nil) throws {
        try client.transfer(["op": "set_item", "batch_id": batch, "item_id": item,
            "state": state, "error": error as Any? ?? NSNull()])
    }
    func clearCompletedBatch(_ id: String) throws {
        try client.transfer(["op": "clear_completed_batch", "batch_id": id])
    }
    private func automaticPhotos(_ rows: [[String: Any]]) throws -> [UploadPhoto] {
        try rows.map { row in
            guard let asset = row["asset"] as? String, let modified = row["modified_ms"] as? Int64 else {
                throw ClientFailure.message("自动上传项目结构无效")
            }
            return UploadPhoto(id: "automatic.\(asset).\(modified)", batchID: nil,
                name: row["name"] as? String ?? "媒体", source: .photoKit(asset), item: row)
        }
    }
    func batchActive(_ id: String) throws -> Bool {
        guard let active = jsonBool(try client.transfer(["op": "batch_active", "batch_id": id])) else {
            throw ClientFailure.message("本地传输批次状态无效")
        }
        return active
    }

    func nextPendingUpload() throws -> (batch: String, item: String, source: String)? {
        let value = try client.transfer(["op": "next_pending_item"])
        if value is NSNull { return nil }
        guard let row = value as? [String: Any], let batch = row["batch_id"] as? String,
            let item = row["id"] as? String, let source = row["source"] as? String else {
            throw ClientFailure.message("待上传项目结构无效")
        }
        return (batch, item, source)
    }
    func link(batch: String?, item: String?, asset: String, resource: String, modified: Int64) throws -> Bool {
        guard let batch, let item else { return !(try client.needs(asset: asset, resource: resource, modifiedMs: modified)) }
        return (try client.transfer(["op": "link_resource", "batch_id": batch, "item_id": item,
            "asset": asset, "resource": resource, "modified_ms": modified]) as? Bool) ?? false
    }
}
