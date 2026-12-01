import Foundation
import Photos
import UIKit
import UniformTypeIdentifiers

struct PhotoAlbum: Identifiable, Hashable {
    let id: String
    let name: String
    let count: Int
}

struct PhotoScanner {
    func requestAccess() async -> PHAuthorizationStatus {
        await PHPhotoLibrary.requestAuthorization(for: .readWrite)
    }

    func albums() -> [PhotoAlbum] {
        var result: [PhotoAlbum] = []
        let collections = PHAssetCollection.fetchAssetCollections(with: .album, subtype: .any, options: nil)
        collections.enumerateObjects { collection, _, _ in
            let count = PHAsset.fetchAssets(in: collection, options: nil).count
            result.append(PhotoAlbum(id: collection.localIdentifier, name: collection.localizedTitle ?? "未命名相册", count: count))
        }
        let smart = PHAssetCollection.fetchAssetCollections(with: .smartAlbum, subtype: .smartAlbumUserLibrary, options: nil)
        smart.enumerateObjects { collection, _, _ in
            result.append(PhotoAlbum(
                id: collection.localIdentifier,
                name: collection.localizedTitle ?? "所有照片",
                count: PHAsset.fetchAssets(in: collection, options: nil).count
            ))
        }
        return result.sorted { $0.count == $1.count ? $0.name < $1.name : $0.count > $1.count }
    }

    func scan(store: TransferStore, selectedAlbumIds: Set<String>, includePhotos: Bool, includeVideos: Bool,
        drain: () async throws -> Void) async throws -> [String: (name: String, assetIds: Set<String>)] {
        guard !selectedAlbumIds.isEmpty else { return [:] }
        let collections = PHAssetCollection.fetchAssetCollections(withLocalIdentifiers: Array(selectedAlbumIds), options: nil)
        var assetsById: [String: PHAsset] = [:]
        var membership: [String: (name: String, assetIds: Set<String>)] = [:]
        for collectionIndex in 0..<collections.count {
            try Task.checkCancellation()
            let collection = collections.object(at: collectionIndex)
            let isUserLibrary = collection.assetCollectionType == .smartAlbum &&
                collection.assetCollectionSubtype == .smartAlbumUserLibrary
            guard collection.assetCollectionType == .album || isUserLibrary else { continue }
            let assets = PHAsset.fetchAssets(in: collection, options: nil)
            var ids = Set<String>()
            for assetIndex in 0..<assets.count {
                try Task.checkCancellation()
                let asset = assets.object(at: assetIndex)
                guard asset.mediaType == .image || asset.mediaType == .video else { continue }
                ids.insert(asset.localIdentifier)
                if asset.mediaType == .image && !includePhotos { continue }
                if asset.mediaType == .video && !includeVideos { continue }
                assetsById[asset.localIdentifier] = asset
            }
            let fallbackName = isUserLibrary ? "所有照片" : "未命名相册"
            membership[collection.localIdentifier] = (collection.localizedTitle ?? fallbackName, ids)
        }
        let ordered = assetsById.values.sorted {
            ($0.creationDate ?? .distantPast) < ($1.creationDate ?? .distantPast)
        }
        var queued = 0
        for asset in ordered {
            if try store.gallery(["op": "is_excluded", "source_id": asset.localIdentifier]) as? Bool == true { continue }
            queued += try await enqueue(asset: asset, store: store, drain: drain)
            if queued >= 40 { break }
        }
        return membership
    }

    func enqueue(asset: PHAsset, store: TransferStore, batch: String? = nil, item: String? = nil,
        drain: () async throws -> Void) async throws -> Int {
        let client = store.client
        let sourceRoot = store.staging.appendingPathComponent("sources", isDirectory: true)
        var queued = 0
        try Task.checkCancellation()
        let modifiedMs = Int64((asset.modificationDate ?? asset.creationDate ?? .distantPast).timeIntervalSince1970 * 1000)
        let createdMs = Int64((asset.creationDate ?? .distantPast).timeIntervalSince1970 * 1000)
        let mediaKind = asset.mediaType == .video ? "video" : "photo"
        let assetId = asset.localIdentifier

        func checkBatch() throws {
            try Task.checkCancellation()
            if let batch, try !store.batchActive(batch) { throw InactiveUpload() }
        }

        func enqueueResource(id: String, role: String, filename: String, mimeType: String, metadata: String,
            write: (URL) async throws -> UInt64) async throws {
            let output = sourceRoot.appendingPathComponent(UUID().uuidString)
            do {
                let size = try await write(output)
                try checkBatch()
                try client.enqueue(EnqueueInput(product: MobileContractV1.product,
                    applicationVersion: MobileContractV1.applicationVersion, revision: MobileContractV1.revision,
                    stateEpoch: MobileContractV1.stateEpoch, sourceAssetId: assetId, sourceResourceId: id,
                    mediaKind: mediaKind, role: role, filePath: output.path, filename: filename, mimeType: mimeType,
                    sourceCreatedAtMs: createdMs, modifiedMs: modifiedMs, sourceSize: size,
                    metadataJson: metadata, removeSourceAfterPrepare: true, batchId: batch, batchItemId: item))
            } catch {
                try? FileManager.default.removeItem(at: output)
                throw error
            }
            queued += 1
            try await drain()
        }

        var fields: [String: Any] = [
            "pixel_width": asset.pixelWidth,
            "pixel_height": asset.pixelHeight,
            "duration": asset.duration,
            "favorite": asset.isFavorite,
            "hidden": asset.isHidden,
        ]
        if let coordinate = asset.location?.coordinate,
           let place = CaptureLocation(latitude: coordinate.latitude, longitude: coordinate.longitude) {
            fields["capture_latitude"] = place.latitude
            fields["capture_longitude"] = place.longitude
        }
        let metadata = String(decoding: try JSONSerialization.data(withJSONObject: fields), as: UTF8.self)
        let resources = PHAssetResource.assetResources(for: asset)
        try store.gallery(["op": "declare_resources", "source_id": assetId, "modified_ms": modifiedMs, "originals": resources.count])
        var resourceOccurrences: [String: Int] = [:]
        for resource in resources {
            try checkBatch()
            let baseResourceId = "\(resource.type.rawValue):\(resource.originalFilename)"
            let occurrence = (resourceOccurrences[baseResourceId] ?? 0) + 1
            resourceOccurrences[baseResourceId] = occurrence
            // PhotoKit can return more than one resource with the same type and name.
            // Keep the first ID unchanged for existing backups, and give later ones
            // separate durable jobs so declared resource counts can complete.
            let resourceId = occurrence == 1 ? baseResourceId : "\(baseResourceId)#\(occurrence)"
            guard try !store.link(batch: batch, item: item, asset: assetId, resource: resourceId, modified: modifiedMs) else { continue }
            let role = resource.type == .photo || resource.type == .video ? "primary" : "resource-\(resource.type.rawValue)"
            let mimeType = UTType(resource.uniformTypeIdentifier)?.preferredMIMEType ?? "application/octet-stream"
            try await enqueueResource(id: resourceId, role: role, filename: resource.originalFilename,
                mimeType: mimeType, metadata: metadata) { output in
                try await BoundedPhotoExport(url: output).run(resource)
            }
        }
        try checkBatch()
        let thumbnailId = "\(assetId)#thumbnail-v1"
        if try !store.link(batch: batch, item: item, asset: assetId, resource: thumbnailId, modified: modifiedMs),
            let thumbnailData = try await thumbnail(for: asset) {
            let metadata = String(decoding: try JSONSerialization.data(withJSONObject: ["thumbnail_of": assetId]), as: UTF8.self)
            try await enqueueResource(id: thumbnailId, role: "thumbnail", filename: "thumbnail.jpg",
                mimeType: "image/jpeg", metadata: metadata) { output in
                try thumbnailData.write(to: output, options: .atomic)
                return UInt64(thumbnailData.count)
            }
        }
        return queued
    }

    private func thumbnail(for asset: PHAsset) async throws -> Data? {
        let options = PHImageRequestOptions()
        options.isNetworkAccessAllowed = true
        options.deliveryMode = .highQualityFormat
        return try await withCheckedThrowingContinuation { continuation in
            PHImageManager.default().requestImage(
                for: asset,
                targetSize: CGSize(width: 512, height: 512),
                contentMode: .aspectFit,
                options: options
            ) { image, info in
                if (info?[PHImageResultIsDegradedKey] as? Bool) == true { return }
                if let error = info?[PHImageErrorKey] as? Error { continuation.resume(throwing: error) }
                else { continuation.resume(returning: image?.jpegData(compressionQuality: 0.82)) }
            }
        }
    }
}
