import Combine
import Foundation
import Photos
import os

struct LocalPhotoChanges: @unchecked Sendable {
    let updated: [PHAsset]
    let removed: [String]
    let fullScan: Bool
    let albumsChanged: Bool
}
final class LocalPhotoLibraryChanges: NSObject, ObservableObject, PHPhotoLibraryChangeObserver {
    @Published var revision = 0
    private static let log = Logger(subsystem: "org.sarmg.ana", category: "PhotoLibraryChanges")
    @MainActor private var assets: PHFetchResult<PHAsset>?
    @MainActor private var collections: PHFetchResult<PHAssetCollection>?
    @MainActor private var libraryAlbums: PHFetchResult<PHAssetCollection>?
    @MainActor private var updated: [String: PHAsset] = [:]
    @MainActor private var removed: Set<String> = []
    @MainActor private var fullScan = false
    @MainActor private var albumsChanged = false
    override init() { super.init(); PHPhotoLibrary.shared().register(self) }
    deinit { PHPhotoLibrary.shared().unregisterChangeObserver(self) }
    // Cached directory readiness does not imply this observer has fetch results.
    // Idempotence preserves pending changes when another load is already queued.
    @MainActor func ensureTracking() -> Bool {
        guard assets == nil else { return false }
        assets = PHAsset.fetchAssets(with: LocalCatalog.fetchOptions())
        collections = PHAssetCollection.fetchAssetCollections(with: .album, subtype: .any, options: nil)
        libraryAlbums = PHAssetCollection.fetchAssetCollections(with: .smartAlbum, subtype: .smartAlbumUserLibrary, options: nil)
        Self.log.info("photo tracking initialized with \(self.assets?.count ?? 0) assets")
        return true
    }
    @MainActor func takeChanges() -> LocalPhotoChanges {
        let result = LocalPhotoChanges(updated: Array(updated.values), removed: Array(removed), fullScan: fullScan, albumsChanged: albumsChanged)
        updated = [:]; removed = []; fullScan = false; albumsChanged = false
        return result
    }
    @MainActor func requireFullScan() { fullScan = true }
    func photoLibraryDidChange(_ changeInstance: PHChange) {
        Task { @MainActor [weak self] in
            guard let self else { return }
            var changed = false
            if let assets, let details = changeInstance.changeDetails(for: assets) {
                self.assets = details.fetchResultAfterChanges
                if details.hasIncrementalChanges {
                    for asset in details.removedObjects { removed.insert(asset.localIdentifier); updated.removeValue(forKey: asset.localIdentifier) }
                    for asset in details.insertedObjects + details.changedObjects { updated[asset.localIdentifier] = asset; removed.remove(asset.localIdentifier) }
                } else { fullScan = true }
                changed = true
            }
            if let collections, let details = changeInstance.changeDetails(for: collections) {
                self.collections = details.fetchResultAfterChanges; albumsChanged = true; changed = true
            }
            if let libraryAlbums, let details = changeInstance.changeDetails(for: libraryAlbums) {
                self.libraryAlbums = details.fetchResultAfterChanges; albumsChanged = true; changed = true
            }
            Self.log.info("photo change matched \(changed), updated \(self.updated.count), removed \(self.removed.count), full scan \(self.fullScan)")
            if changed { revision += 1 }
        }
    }
}
