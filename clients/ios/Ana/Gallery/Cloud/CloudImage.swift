import SwiftUI
import UIKit

struct CloudImage: View {
    let asset: RemoteAsset
    let library: RemoteLibrary?
    let profile: String
    let preview: Bool
    var onTap: (() -> Void)? = nil
    var showPlaceholderMessage = true
    @State private var image: UIImage?
    @State private var message = "暂无预览"
    private var resourceIdentity: String {
        "\(profile)-\(library != nil)-\(asset.thumbnail?.cacheIdentity ?? "")-\(preview ? asset.primary?.cacheIdentity ?? "" : "")-\(preview)"
    }
    var body: some View {
        Group {
            if let image {
                if preview { ZoomablePhoto(image: image, onTap: onTap) }
                else { Image(uiImage: image).resizable().scaledToFill() }
            } else if preview { Color.black.onTapGesture { onTap?() } }
            else if showPlaceholderMessage { Text(message).frame(maxWidth: .infinity, minHeight: 90).background(.quaternary) }
            else { Color(uiColor: .secondarySystemBackground).overlay { Image(systemName: "photo").foregroundStyle(.tertiary) } }
        }
        .task(id: resourceIdentity) {
            image = nil
            message = "暂无预览"
            guard let library else { return }
            do {
                if let thumbnail = asset.thumbnail {
                    do {
                        image = try await RemoteImageCache.shared.image(library: library, profile: profile, resource: thumbnail, preview: false)
                    } catch {
                        // Only the progressive placeholder may fail independently.
                        // Grid/video thumbnails still surface their own errors.
                        if !preview || asset.mediaKind == "video" || asset.primary == nil || Task.isCancelled || error is CancellationError {
                            throw error
                        }
                    }
                }
                if preview && asset.mediaKind != "video", let primary = asset.primary {
                    image = try await RemoteImageCache.shared.image(library: library, profile: profile, resource: primary, preview: true)
                }
                if asset.mediaKind == "video" { message = "视频" }
            } catch { if !Task.isCancelled { message = error.localizedDescription } }
        }
    }
}
