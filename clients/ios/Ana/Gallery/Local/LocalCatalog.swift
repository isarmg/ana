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
    static let pageSize = 150
    static func fetchOptions() -> PHFetchOptions {
        let options = PHFetchOptions()
        // iOS 27 fetches original names with the assets, without per-asset
        // resource enumeration. Backup still resolves the actual resources.
        options.prefetchAssetExtendedMetadata = true
        return options
    }
    private static let log = Logger(subsystem: "org.sarmg.ana", category: "LocalCatalog")
    static func scan(store: TransferStore, album: String?) throws -> [PhotoAlbum] {
        return try store.withCatalogMutation {
            let authorization = PHPhotoLibrary.authorizationStatus(for: .readWrite)
            log.info("catalog authorization \(authorization.rawValue)")
            guard authorization == .authorized || authorization == .limited else {
                throw CoordinatorFailure.message("需要重新授权访问本地照片")
            }
            var selectedMembers = Set<String>()
            if let album {
                guard let collection = PHAssetCollection.fetchAssetCollections(withLocalIdentifiers: [album], options: nil).firstObject else {
                    throw CoordinatorFailure.message("所选相册不可访问，请重新选择")
                }
                PHAsset.fetchAssets(in: collection, options: nil).enumerateObjects { asset, _, _ in
                    selectedMembers.insert(asset.localIdentifier)
                }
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
                    "album_id": selectedMembers.contains(asset.localIdentifier) ? (album ?? "") : "",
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
    static func index(store: TransferStore, album: String?, kind: String?, unbacked: Bool) throws -> LocalGalleryDirectory {
        guard let rows = try store.gallery(["op": "local_index", "album": album as Any? ?? NSNull(),
            "media_kind": kind as Any? ?? NSNull(), "unbacked": unbacked]) as? [[String: Any]] else {
            throw CoordinatorFailure.message("本地图库目录无效，请重试")
        }
        return LocalGalleryDirectory(rows)
    }
    static func items(store: TransferStore, ids: [String]) throws -> [LocalMedia] {
        guard !ids.isEmpty else { return [] }
        guard ids.count <= 1000, let rows = try store.gallery(["op": "local_items", "source_ids": ids]) as? [[String: Any]] else {
            throw CoordinatorFailure.message("本地图库详情无效，请重试")
        }
        return rows.compactMap(LocalMedia.init)
    }
    static func patch(store: TransferStore, change: LocalPhotoChanges, album: String?) throws {
        return try store.withCatalogMutation {
            var members = Set<String>()
            if let album, let collection = PHAssetCollection.fetchAssetCollections(withLocalIdentifiers: [album], options: nil).firstObject {
                PHAsset.fetchAssets(in: collection, options: nil).enumerateObjects { asset, _, _ in members.insert(asset.localIdentifier) }
            }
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
                    "album_id": members.contains(asset.localIdentifier) ? (album ?? "") : "",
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
