import Foundation
import Photos
import UIKit

@MainActor final class PhotoThumbnailRequest {
    typealias Completion = @Sendable (Result<Data?, Error>) -> Void

    private let cancelRequest: (PHImageRequestID) -> Void
    private var id: PHImageRequestID?
    private var continuation: CheckedContinuation<Data?, Error>?

    private init(cancel: @escaping (PHImageRequestID) -> Void) { cancelRequest = cancel }

    static func load(for asset: PHAsset) async throws -> Data? {
        let options = PHImageRequestOptions()
        options.isNetworkAccessAllowed = true
        options.deliveryMode = .highQualityFormat
        let manager = PHImageManager.default()
        return try await load(start: { completed in
            manager.requestImage(for: asset, targetSize: CGSize(width: 512, height: 512),
                contentMode: .aspectFit, options: options) { image, info in
                if info?[PHImageCancelledKey] as? Bool == true { completed(.failure(CancellationError())); return }
                if info?[PHImageResultIsDegradedKey] as? Bool == true { return }
                if let error = info?[PHImageErrorKey] as? Error { completed(.failure(error)) }
                else { completed(.success(image?.jpegData(compressionQuality: 0.82))) }
            }
        }, cancel: { manager.cancelImageRequest($0) })
    }

    static func load(start: (@escaping Completion) -> PHImageRequestID,
        cancel: @escaping (PHImageRequestID) -> Void) async throws -> Data? {
        let request = PhotoThumbnailRequest(cancel: cancel)
        let image: Data? = try await withTaskCancellationHandler {
            try Task.checkCancellation()
            return try await withCheckedThrowingContinuation { continuation in
                request.continuation = continuation
                request.id = start { result in
                    // Complete on the same actor that registers the request ID,
                    // including when PhotoKit calls back inline.
                    Task { @MainActor in request.finish(result) }
                }
            }
        } onCancel: {
            Task { @MainActor in request.cancel() }
        }
        try Task.checkCancellation()
        return image
    }

    private func cancel() {
        if let id { cancelRequest(id) }
        finish(.failure(CancellationError()))
    }

    private func finish(_ result: Result<Data?, Error>) {
        let waiter = continuation
        continuation = nil
        id = nil
        waiter?.resume(with: result)
    }
}
