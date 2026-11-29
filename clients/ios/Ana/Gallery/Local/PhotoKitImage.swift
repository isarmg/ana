import Photos
import SwiftUI
import UIKit

struct PhotoKitImage: View {
    let id: String
    let preview: Bool
    var onTap: (() -> Void)? = nil
    var thumbnailSize: CGFloat = 300
    var modified: Int64 = 0
    @State private var image: UIImage?
    @State private var request: PHImageRequestID?
    @State private var identity = UUID()
    private var manager: PHImageManager { preview ? PHImageManager.default() : PhotoKitThumbnails.shared.manager }
    var body: some View {
        Group {
            if let image {
                if preview { ZoomablePhoto(image: image, onTap: onTap) } else { Image(uiImage: image).resizable().scaledToFill() }
            } else if preview { Color.black.onTapGesture { onTap?() } }
            else { Color(uiColor: .secondarySystemBackground).overlay { Image(systemName: "photo").foregroundStyle(.tertiary) } }
        }
        .task(id: "\(id)-\(modified)-\(preview)-\(thumbnailSize)") {
            if let request { manager.cancelImageRequest(request) }
            identity = UUID(); let generation = identity
            image = nil
            guard let asset = PHAsset.fetchAssets(withLocalIdentifiers: [id], options: nil).firstObject else { return }
            let options = preview ? PHImageRequestOptions() : PhotoKitThumbnails.options()
            if preview { options.deliveryMode = .opportunistic; options.isNetworkAccessAllowed = true }
            let size = preview ? CGFloat(2048) : PhotoKitThumbnails.size(thumbnailSize)
            request = manager.requestImage(for: asset, targetSize: CGSize(width: size, height: size),
                contentMode: preview ? .aspectFit : .aspectFill, options: options) { value, _ in
                DispatchQueue.main.async { if generation == identity { image = value } }
            }
        }
        .onDisappear { identity = UUID(); if let request { manager.cancelImageRequest(request) }; request = nil; image = nil }
    }
}
