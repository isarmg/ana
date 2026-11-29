import Foundation
import Photos
import os

struct LocalMedia: Identifiable {
    let id: String
    let name: String
    let kind: String
    let created: Int64
    let modified: Int64
    let descriptor: String
    let state: String
    let excluded: Bool
    init?(_ raw: [String: Any]) {
        guard let id = raw["source_id"] as? String, let descriptor = raw["descriptor"] as? String else { return nil }
        self.id = id; self.descriptor = descriptor
        name = raw["name"] as? String ?? "媒体"; kind = raw["media_kind"] as? String ?? "photo"
        modified = (raw["modified_ms"] as? Int64) ?? 0
        created = (raw["created_ms"] as? Int64) ?? 0; state = (raw["backup_state"] as? String) ?? "unknown"
        excluded = (raw["excluded"] as? Bool) ?? false
    }
    var day: Date { UTCDate.calendar.startOfDay(for: Date(timeIntervalSince1970: Double(created) / 1000)) }
    var status: String {
        switch state {
        case "complete": "已备份"
        case "original_complete": "原件完成，缩略图待重试"
        case "queued": "排队中"
        case "uploading": "上传中"
        case "failed": "备份失败"
        default: "状态待确认"
        }
    }
    var statusSymbol: String? {
        switch state {
        case "complete": "checkmark.circle.fill"
        case "original_complete": "exclamationmark.triangle.fill"
        case "queued", "uploading": "arrow.up.circle.fill"
        case "failed": "exclamationmark.triangle.fill"
        default: nil
        }
    }
}
struct LocalCatalogPage {
    let rows: [LocalMedia]
    let hasMore: Bool
}

enum LocalCatalog {
    enum IndexError: Error { case stale }
    private enum IndexContinuation { case pin, after(Int64), done }

    static let pageSize = 150
    static func fetchOptions() -> PHFetchOptions {
        let options = PHFetchOptions()
        // iOS 27 fetches original names with the assets, without per-asset
        // resource enumeration. Backup still resolves the actual resources.
        options.prefetchAssetExtendedMetadata = true
        return options
    }
    private static let log = Logger(subsystem: "org.sarmg.ana", category: "LocalCatalog")
    static func scan(store: TransferStore) throws -> [PhotoAlbum] {
        return try store.withCatalogMutation {
            let authorization = PHPhotoLibrary.authorizationStatus(for: .readWrite)
            log.info("catalog authorization \(authorization.rawValue)")
            guard authorization == .authorized || authorization == .limited else {
                throw CoordinatorFailure.message("需要重新授权访问本地照片")
            }
            try Task.checkCancellation()
            log.info("catalog begin")
            try store.gallery(["op": "begin_catalog"])
            log.info("catalog database ready")
            let fetch = PHAsset.fetchAssets(with: fetchOptions())
            log.info("catalog fetched \(fetch.count) assets")
            var page: [[String: Any]] = []
#if DEBUG
            var enumerationSeconds = 0.0
            var filenameSeconds = 0.0
            log.debug("catalog asset enumeration and filename metadata lookup started")
#endif
            for index in 0..<fetch.count {
                try Task.checkCancellation()
#if DEBUG
                let enumerationStarted = ProcessInfo.processInfo.systemUptime
#endif
                let asset = fetch.object(at: index)
#if DEBUG
                enumerationSeconds += ProcessInfo.processInfo.systemUptime - enumerationStarted
#endif
                guard asset.mediaType == .image || asset.mediaType == .video else { continue }
#if DEBUG
                let filenameStarted = ProcessInfo.processInfo.systemUptime
#endif
                let name = asset.extendedMetadata.originalFilename ?? "媒体"
#if DEBUG
                filenameSeconds += ProcessInfo.processInfo.systemUptime - filenameStarted
                if (index + 1) % 50 == 0 || index + 1 == fetch.count {
                    log.debug("catalog progress \(index + 1, privacy: .public)/\(fetch.count, privacy: .public); enumeration \(enumerationSeconds, privacy: .public)s; filename metadata \(filenameSeconds, privacy: .public)s")
                }
#endif
                let descriptor = try JSONSerialization.data(withJSONObject: ["kind": "photokit", "id": asset.localIdentifier, "name": name])
                page.append(["source_id": asset.localIdentifier, "name": name, "media_kind": asset.mediaType == .video ? "video" : "photo",
                    "album_id": "",
                    "created_ms": Int64((asset.creationDate ?? .distantPast).timeIntervalSince1970 * 1000),
                    "modified_ms": Int64((asset.modificationDate ?? asset.creationDate ?? .distantPast).timeIntervalSince1970 * 1000),
                    "size": 0, "descriptor": String(decoding: descriptor, as: UTF8.self)])
                if page.count == 200 {
#if DEBUG
                    let writeStarted = ProcessInfo.processInfo.systemUptime
                    log.debug("catalog batch write started: \(page.count, privacy: .public) rows")
#endif
                    try store.gallery(["op": "catalog", "items": page])
#if DEBUG
                    log.debug("catalog batch write finished after \(ProcessInfo.processInfo.systemUptime - writeStarted, privacy: .public)s")
#endif
                    page.removeAll(keepingCapacity: true)
                }
            }
            if !page.isEmpty {
#if DEBUG
                let writeStarted = ProcessInfo.processInfo.systemUptime
                log.debug("catalog batch write started: \(page.count, privacy: .public) rows")
#endif
                try store.gallery(["op": "catalog", "items": page])
#if DEBUG
                log.debug("catalog batch write finished after \(ProcessInfo.processInfo.systemUptime - writeStarted, privacy: .public)s")
#endif
            }
            log.info("catalog stored; reading albums")
            let albums = PhotoScanner().albums()
            try Task.checkCancellation()
            try store.gallery(["op": "finish_catalog"])
            log.info("catalog finished with \(albums.count) albums")
            return albums
        }
    }
    static func index(store: TransferStore, kind: String?, unbacked: Bool,
        memberIDs: [String]? = nil,
        read: (TransferStore, [String: Any]) throws -> Any = { try $0.gallery($1) }) throws -> LocalGalleryDirectory {
        try Task.checkCancellation()
        let calendar = UTCDate.calendar
        let invalid = CoordinatorFailure.message("本地图库目录无效，请重试")
        var revision: String?
        var entries: [LocalGalleryEntry] = []
        func appendPages(_ ids: ArraySlice<String>? = nil) throws {
            var query: [String: Any] = ["op": "local_index_page",
                "media_kind": kind as Any? ?? NSNull(), "unbacked": unbacked]
            if let ids { query["source_ids"] = Array(ids) }
            var cursors = Set<Int64>()
            while true {
                try Task.checkCancellation()
                query["revision"] = revision
                // Release bridged JSON objects at each page boundary, including for very large libraries.
                let next: IndexContinuation = try autoreleasepool {
                    guard let response = try read(store, query) as? [String: Any] else { throw invalid }
                    if let stale = response["stale"] {
                        guard stale as? Bool == true, response.count == 1 else { throw invalid }
                        throw IndexError.stale
                    }
                    if revision == nil {
                        guard let pin = response["revision"] as? String, !pin.isEmpty else { throw invalid }
                        revision = pin
                        // A singleton near the ABI limit uses a separate first response for the pin.
                        if response.count == 1 { return .pin }
                    } else if response["revision"] != nil { throw invalid }
                    guard let rows = response["rows"] as? [[String: Any]] else { throw invalid }
                    for raw in rows {
                        guard let entry = LocalGalleryEntry(raw, calendar: calendar) else { throw invalid }
                        entries.append(entry)
                    }
                    guard let rawNext = response["next"] else { return .done }
                    guard let locator = rawNext as? Int64, cursors.insert(locator).inserted else { throw invalid }
                    return .after(locator)
                }
                try Task.checkCancellation()
                switch next {
                case .pin: continue
                case .after(let locator): query["after"] = locator
                case .done: return
                }
            }
        }
        if let memberIDs {
            var seen = Set<String>()
            let uniqueIDs = memberIDs.filter { seen.insert($0).inserted }
            let batchSize = 1000
            for start in stride(from: 0, to: uniqueIDs.count, by: batchSize) {
                try appendPages(uniqueIDs[start..<min(start + batchSize, uniqueIDs.count)])
            }
            // Restore the date and binary ID order across independently ordered membership chunks.
            entries.sort { first, second in
                if first.created != second.created { return first.created > second.created }
                return first.id.utf8.lexicographicallyPrecedes(second.id.utf8)
            }
        } else {
            try appendPages()
            // Swift's stable sort preserves SQLite's binary ID order on date ties.
            entries.sort { $0.created > $1.created }
        }
        try Task.checkCancellation()
        return LocalGalleryDirectory(entries: entries)
    }
    static func availableIDs(store: TransferStore, ids: Set<String>) throws -> Set<String> {
        let requested = Array(ids)
        let batchSize = 1000
        var available = Set<String>()
        for start in stride(from: 0, to: requested.count, by: batchSize) {
            try Task.checkCancellation()
            let batch = Array(requested[start..<min(start + batchSize, requested.count)])
            guard let found = try store.gallery(["op": "local_available_ids", "source_ids": batch]) as? [String] else {
                throw CoordinatorFailure.message("本地图库可用项目无效，请重试")
            }
            available.formUnion(found)
        }
        return available
    }
    static func items(store: TransferStore, ids: [String]) throws -> [LocalMedia] {
        guard !ids.isEmpty else { return [] }
        guard ids.count <= 1000, let rows = try store.gallery(["op": "local_items", "source_ids": ids]) as? [[String: Any]] else {
            throw CoordinatorFailure.message("本地图库详情无效，请重试")
        }
        return rows.compactMap(LocalMedia.init)
    }
    static func patch(store: TransferStore, change: LocalPhotoChanges) throws {
        return try store.withCatalogMutation {
            for offset in stride(from: 0, to: change.removed.count, by: 200) {
                try Task.checkCancellation()
                try store.gallery(["op": "patch_catalog", "items": [], "removed_source_ids": Array(change.removed[offset..<min(offset + 200, change.removed.count)])])
            }
            var items: [[String: Any]] = []
            for asset in change.updated {
                try Task.checkCancellation()
                guard asset.mediaType == .image || asset.mediaType == .video else { continue }
                let name = asset.extendedMetadata.originalFilename ?? "媒体"
                let descriptor = try JSONSerialization.data(withJSONObject: ["kind": "photokit", "id": asset.localIdentifier, "name": name])
                items.append(["source_id": asset.localIdentifier, "name": name, "media_kind": asset.mediaType == .video ? "video" : "photo",
                    "album_id": "",
                    "created_ms": Int64((asset.creationDate ?? .distantPast).timeIntervalSince1970 * 1000),
                    "modified_ms": Int64((asset.modificationDate ?? asset.creationDate ?? .distantPast).timeIntervalSince1970 * 1000),
                    "size": 0, "descriptor": String(decoding: descriptor, as: UTF8.self)])
                if items.count == 200 { try store.gallery(["op": "patch_catalog", "items": items, "removed_source_ids": []]); items.removeAll(keepingCapacity: true) }
            }
            if !items.isEmpty { try store.gallery(["op": "patch_catalog", "items": items, "removed_source_ids": []]) }
        }
    }
    static func page(store: TransferStore, album: String?, kind: String?, unbacked: Bool, offset: Int,
        limit: Int = pageSize) throws -> [LocalMedia] {
        guard let raw = try store.gallery(["op": "local_page", "album": album as Any? ?? NSNull(),
            "media_kind": kind as Any? ?? NSNull(), "unbacked": unbacked, "offset": offset, "limit": limit]) as? [[String: Any]] else {
            throw CoordinatorFailure.message("本地图库分页数据无效，请重试")
        }
        return raw.compactMap(LocalMedia.init)
    }

    static func window(store: TransferStore, album: String?, kind: String?, unbacked: Bool,
        offset: Int = 0, count: Int = pageSize) throws -> LocalCatalogPage {
        var rows: [LocalMedia] = []
        let capacity = max(1, count)
        while rows.count < capacity {
            try Task.checkCancellation()
            let limit = min(pageSize, capacity - rows.count)
            // One extra row determines whether another page actually exists.
            let fetched = try page(store: store, album: album, kind: kind, unbacked: unbacked,
                offset: offset + rows.count, limit: limit + 1)
            rows.append(contentsOf: fetched.prefix(limit))
            if fetched.count <= limit { return LocalCatalogPage(rows: rows, hasMore: false) }
        }
        return LocalCatalogPage(rows: rows, hasMore: true)
    }
}
