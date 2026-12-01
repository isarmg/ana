import Foundation
import Photos

enum SelectedMedia {
    @MainActor
    static func preparePendingUploads(store: TransferStore, checkCurrent: () throws -> Void,
        drain: () async throws -> Void) async throws {
        // Re-read after each photo so additions during an upload join this same FIFO queue.
        while let item = try store.nextPendingUpload() {
            try checkCurrent()
            do {
                guard let descriptor = try JSONSerialization.jsonObject(with: Data(item.source.utf8)) as? [String: Any] else {
                    throw CoordinatorFailure.message("本地传输项目来源无效")
                }
                try await prepare(descriptor, store: store, batch: item.batch, item: item.item, drain: drain)
            } catch is InactiveUpload {
                continue
            } catch CoordinatorFailure.windowComplete {
                // A run-wide budget is not an asset failure. Keep this item pending so
                // the next run links completed originals and prepares the remainder.
                throw CoordinatorFailure.windowComplete
            } catch {
                if UploadHTTPFailure.policy(for: error).retryable { throw error }
                try store.setItem(batch: item.batch, item: item.item, state: "blocked", error: error.localizedDescription)
            }
        }
    }

    private static func prepare(_ descriptor: [String: Any], store: TransferStore, batch: String, item: String,
        drain: () async throws -> Void) async throws {
        guard descriptor["kind"] as? String == "photokit", let id = descriptor["id"] as? String,
            let asset = PHAsset.fetchAssets(withLocalIdentifiers: [id], options: nil).firstObject else {
            throw CoordinatorFailure.message("需要重新授权访问此图库资产")
        }
        _ = try await PhotoScanner().enqueue(asset: asset, store: store, batch: batch, item: item, drain: drain)
        try store.setItem(batch: batch, item: item, state: "queued")
    }
}
