import Foundation
import Photos

enum StorageEncoding: String, Codable {
    case plainV1 = "plain-v1"
}

struct RemoteResource: Decodable, Identifiable {
    private struct Digest: Decodable {
        let value: String

        init(from decoder: Decoder) throws {
            let container = try decoder.singleValueContainer()
            let value = try container.decode(String.self)
            guard value.utf8.count == 64,
                value.utf8.allSatisfy({ (48...57).contains($0) || (97...102).contains($0) }) else {
                throw DecodingError.dataCorruptedError(in: container,
                    debugDescription: "Expected a 64-character lowercase BLAKE3 digest")
            }
            self.value = value
        }
    }

    let resourceId: UUID
    let role: String
    let filename: String
    let mimeType: String
    let contentSize: UInt64
    let storageEncoding: StorageEncoding
    let contentPath: String
    let metadata: JSONValue?
    private let contentBlake3: Digest

    var id: UUID { resourceId }
    var contentDigest: String { contentBlake3.value }
    var cacheIdentity: String { "\(id)-\(contentDigest)" }
    var contentETag: String { "\"\(contentDigest)\"" }

    func acceptsETag(_ etag: String?, preview: Bool) -> Bool {
        preview ? etag?.hasSuffix(":\(contentDigest):preview1600-v1\"") == true : etag == contentETag
    }
}

struct RemoteAsset: Decodable, Identifiable {
    static let maximumTags = 16
    let assetId: UUID
    let sourceAssetId: String
    let mediaKind: String
    let sourceCreatedAtMs: Int64
    let favorite: Bool
    let archived: Bool
    let trashedAtMs: Int64?
    let tagNames: [String]
    let resources: [RemoteResource]

    var id: UUID { assetId }
    var isTrashed: Bool { trashedAtMs != nil }
    var primary: RemoteResource? {
        resources.first(where: { $0.role == "primary" })
            ?? resources.first(where: { $0.role != "thumbnail" })
    }
    var thumbnail: RemoteResource? { resources.first(where: { $0.role == "thumbnail" }) }
}

struct TimelinePage: Decodable {
    let items: [RemoteAsset]
    let nextCursor: String?
    var cached = false
    enum CodingKeys: String, CodingKey { case items, nextCursor }
}

struct DuplicateGroup: Decodable, Identifiable {
    let contentBlake3: String
    let contentSize: UInt64
    let assets: [RemoteAsset]
    var id: String { contentBlake3 }
}

private struct ResourceIntegrity: Decodable {
    let resourceId: UUID
    let contentSize: UInt64
    let contentBlake3: String
    let contentPath: String
    let storageEncoding: StorageEncoding
}

struct RemoteLibrary {
    let serverURL: URL
    let token: String
    var session = SecureSession.shared

    private let decoder: JSONDecoder = {
        let value = JSONDecoder()
        value.keyDecodingStrategy = .convertFromSnakeCase
        return value
    }()

    func loadTimelinePage(cursor: String? = nil, trashed: Bool = false, favorite: Bool = false, albumId: UUID? = nil, filters: CloudFilters = CloudFilters(), store: TransferStore? = nil) async throws -> TimelinePage {
        var components = URLComponents(url: serverURL.appending(path: "/v1/timeline"), resolvingAgainstBaseURL: false)
        components?.queryItems = [URLQueryItem(name: "trashed", value: trashed ? "true" : "false"),
            URLQueryItem(name: "limit", value: "100"), cursor.map { URLQueryItem(name: "cursor", value: $0) },
            favorite ? URLQueryItem(name: "favorite", value: "true") : nil,
            albumId.map { URLQueryItem(name: "album_id", value: $0.uuidString) }].compactMap { $0 }
        components?.queryItems?.append(contentsOf: filters.queryItems)
        let key = components?.queryItems?.filter { $0.name != "cursor" }.map { "\($0.name)=\($0.value ?? "")" }.joined(separator: "&") ?? ""
        guard let url = components?.url else { throw RemoteLibraryError.invalidURL }
        let observedState = try? store?.gallery(["op": "state"])
        do {
            let (data, response) = try await session.data(for: authorized(url: url, method: "GET"))
            try requireSuccess(response)
            let page = try decoder.decode(TimelinePage.self, from: data)
            guard page.nextCursor == nil || page.nextCursor != cursor else { throw RemoteLibraryError.invalidCursor }
            try Task.checkCancellation()
            if let store, let observedState, let raw = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                let items = raw["items"] {
                // A local cache write failure must not hide a valid server page.
                _ = try? store.gallery(["op": "save_page", "query_key": key, "cursor": cursor as Any? ?? NSNull(),
                    "items": items, "next_cursor": raw["next_cursor"] ?? NSNull(),
                    "expected_state": ["state": observedState]])
            }
            return page
        } catch {
            try Task.checkCancellation()
            guard let raw = try store?.gallery(["op": "read_page", "query_key": key, "cursor": cursor as Any? ?? NSNull()]) as? [String: Any] else { throw error }
            var page = try decoder.decode(TimelinePage.self, from: JSONSerialization.data(withJSONObject: raw))
            page.cached = true
            return page
        }
    }

    func json(_ path: String) async throws -> Any {
        let (data, response) = try await session.data(for: authorized(url: SecureSession.resolve(path, base: serverURL), method: "GET"))
        try requireSuccess(response)
        return try JSONSerialization.jsonObject(with: data)
    }
    func previewFile(_ resource: RemoteResource) async throws -> URL {
        let request = try authorized(url: SecureSession.resolve("/v1/resources/\(resource.id)/preview", base: serverURL), method: "GET")
        return try await BoundedDownload.fetch(request, maximum: 8 * 1024 * 1024,
            acceptETag: { resource.acceptsETag($0, preview: true) })
    }

    func albums() async throws -> [RemoteAlbum] {
        try await get("/v1/albums")
    }

    func imageFile(_ resource: RemoteResource, maximum: Int64) async throws -> URL {
        let request = try authorized(url: SecureSession.resolve(resource.contentPath, base: serverURL), method: "GET")
        return try await BoundedDownload.fetch(request, maximum: maximum,
            acceptETag: { resource.acceptsETag($0, preview: false) })
    }

    func tags() async throws -> [RemoteTag] {
        try await get("/v1/tags")
    }

    func setFavorite(asset: RemoteAsset, value: Bool) async throws {
        try await send(path: "/v1/assets/\(asset.assetId)", method: "PATCH", body: ["favorite": value])
    }

    func setArchived(asset: RemoteAsset, value: Bool) async throws {
        try await send(path: "/v1/assets/\(asset.assetId)", method: "PATCH", body: ["archived": value])
    }

    func addTag(named rawName: String, to asset: RemoteAsset) async throws {
        let name = rawName.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !name.isEmpty else { return }
        guard asset.tagNames.contains(name) || asset.tagNames.count < RemoteAsset.maximumTags else {
            throw RemoteLibraryError.server("每项媒体最多添加16个标签，请先移除一个标签")
        }
        let tags = try await self.tags()
        let tag: RemoteTag
        if let existing = tags.first(where: { $0.name == name }) {
            tag = existing
        } else {
            let data = try await mutate(path: "/v1/tags", method: "POST", body: ["name": name])
            tag = try decoder.decode(RemoteTag.self, from: data)
        }
        try await send(path: "/v1/tags/\(tag.tagId)/assets/\(asset.assetId)", method: "POST")
    }

    func removeTag(named name: String, from asset: RemoteAsset) async throws {
        let tags = try await self.tags()
        guard let tag = tags.first(where: { $0.name == name }) else {
            throw RemoteLibraryError.server("标签不存在")
        }
        try await send(path: "/v1/tags/\(tag.tagId)/assets/\(asset.assetId)", method: "DELETE")
    }

    func duplicateGroups() async throws -> [DuplicateGroup] {
        try await get("/v1/duplicates")
    }

    func trash(asset: RemoteAsset) async throws {
        try await send(path: "/v1/assets/\(asset.assetId)/trash", method: "POST")
    }

    func restoreFromTrash(asset: RemoteAsset) async throws {
        try await send(path: "/v1/assets/\(asset.assetId)/restore", method: "POST")
    }

    func deletePermanently(asset: RemoteAsset) async throws {
        guard asset.isTrashed else { throw RemoteLibraryError.server("只能永久删除回收站中的照片") }
        try await send(path: "/v1/assets/\(asset.assetId)", method: "DELETE")
    }

    func restoreToPhotos(asset: RemoteAsset, progress: ((Int64) -> Void)? = nil) async throws -> String {
        guard let resource = asset.primary else { throw RemoteLibraryError.noPrimaryResource }
        let integrity: ResourceIntegrity = try await get("/v1/resources/\(resource.id)")
        guard integrity.resourceId == resource.id, integrity.contentSize == resource.contentSize,
            integrity.contentPath == resource.contentPath, integrity.storageEncoding == .plainV1,
            integrity.contentBlake3 == resource.contentDigest else {
            throw CoordinatorFailure.message("云端资源已更新，请刷新图库后重试")
        }
        guard let maximum = Int64(exactly: resource.contentSize) else {
            throw CoordinatorFailure.message("原件长度超过设备支持范围")
        }
        let suffix = URL(fileURLWithPath: resource.filename).pathExtension
        let temporary = FileManager.default.temporaryDirectory
            .appendingPathComponent(UUID().uuidString)
            .appendingPathExtension(suffix.isEmpty ? "bin" : suffix)
        defer { try? FileManager.default.removeItem(at: temporary) }

        let downloaded = try await BoundedDownload.fetch(authorized(
            url: SecureSession.resolve(resource.contentPath, base: serverURL), method: "GET"),
            maximum: maximum, acceptETag: { resource.acceptsETag($0, preview: false) }, progress: progress)
        defer { try? FileManager.default.removeItem(at: downloaded) }
        let actual = try downloaded.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0
        guard UInt64(actual) == resource.contentSize else { throw CoordinatorFailure.message("原件下载长度不匹配") }
        guard try RustClient.verifyFileBlake3(path: downloaded.path, expectedSize: integrity.contentSize,
            expectedHash: integrity.contentBlake3) else {
            throw CoordinatorFailure.message("原件校验失败，请重新下载")
        }
        try FileManager.default.moveItem(at: downloaded, to: temporary)
        try Task.checkCancellation()
        try await PHPhotoLibrary.shared().performChanges {
            let options = PHAssetResourceCreationOptions()
            options.originalFilename = resource.filename
            let kind: PHAssetResourceType = asset.mediaKind == "video" ? .video : .photo
            let request = PHAssetCreationRequest.forAsset()
            if let date = asset.captureDate { request.creationDate = date }
            if let place = asset.captureLocation { request.location = place.location }
            request.addResource(with: kind, fileURL: temporary, options: options)
        }
        return resource.filename
    }

    private func get<Value: Decodable>(_ path: String) async throws -> Value {
        let (data, response) = try await session.data(for: authorized(
            url: serverURL.appending(path: path), method: "GET"))
        try requireSuccess(response, data: data)
        return try decoder.decode(Value.self, from: data)
    }

    private func send(path: String, method: String, body: [String: Any] = [:]) async throws {
        _ = try await mutate(path: path, method: method, body: body)
    }

    private func mutate(path: String, method: String, body: [String: Any]) async throws -> Data {
        var request = try authorized(url: serverURL.appending(path: path), method: method)
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = try JSONSerialization.data(withJSONObject: body)
        let (data, response) = try await session.data(for: request)
        try requireSuccess(response, data: data)
        return data
    }

    private func authorized(url: URL, method: String) throws -> URLRequest {
        _ = try SecureSession.resolve(url.absoluteString, base: serverURL)
        var request = URLRequest(url: url)
        request.httpMethod = method
        request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        return request
    }

    private func requireSuccess(_ response: URLResponse, data: Data? = nil) throws {
        guard let http = response as? HTTPURLResponse else { throw RemoteLibraryError.server("服务器响应无效") }
        if http.statusCode == 400, let data,
            let body = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
            body["message"] as? String == "asset cannot have more than 16 tags" {
            throw RemoteLibraryError.server("每项媒体最多添加16个标签，请先移除一个标签")
        }
        guard (200..<300).contains(http.statusCode) else {
            throw RemoteLibraryError.httpStatus(http.statusCode)
        }
    }
}

struct RemoteTag: Decodable, Identifiable {
    let tagId: UUID
    let name: String
    var id: UUID { tagId }
}

enum RemoteLibraryError: LocalizedError {
    case invalidURL
    case invalidResponse
    case noPrimaryResource
    case invalidCursor
    case httpStatus(Int)
    case server(String)

    var errorDescription: String? {
        switch self {
        case .invalidURL: "服务器地址无效"
        case .invalidResponse: "服务器返回无效的图库数据"
        case .noPrimaryResource: "该资产没有可恢复的原始资源"
        case .invalidCursor: "服务器返回了无效的分页游标"
        case .httpStatus(let status): "服务器请求失败（HTTP \(status)）"
        case .server(let message): message.isEmpty ? "服务器请求失败" : message
        }
    }
}

struct RemoteAlbum: Decodable, Identifiable {
    let albumId: UUID
    let name: String
    var id: UUID { albumId }
}
