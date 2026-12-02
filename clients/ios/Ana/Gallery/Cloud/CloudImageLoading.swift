@MainActor
func loadCloudImage<Resource, Image>(thumbnail: Resource?, preview: Resource?,
    fetch: @MainActor (Resource, Bool) async throws -> Image,
    display: @MainActor (Image) -> Void) async throws {
    if let thumbnail {
        do {
            display(try await fetch(thumbnail, false))
        } catch {
            guard preview != nil, !Task.isCancelled, !(error is CancellationError) else { throw error }
        }
    }
    if let preview {
        try Task.checkCancellation()
        display(try await fetch(preview, true))
    }
}
