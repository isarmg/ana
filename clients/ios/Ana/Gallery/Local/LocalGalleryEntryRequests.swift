struct LocalGalleryEntryRequests {
    enum Intent {
        case preview, selection
    }

    struct Request {
        fileprivate let directoryGeneration: Int
        fileprivate let previewGeneration: Int?
    }

    private var directoryGeneration = 0
    private var previewGeneration = 0

    mutating func begin(_ intent: Intent) -> Request {
        switch intent {
        case .preview:
            previewGeneration += 1
            return Request(directoryGeneration: directoryGeneration, previewGeneration: previewGeneration)
        case .selection:
            return Request(directoryGeneration: directoryGeneration, previewGeneration: nil)
        }
    }

    mutating func invalidateEntries() { directoryGeneration += 1 }
    mutating func dismissPreview() { previewGeneration += 1 }

    func accepts(_ request: Request, selecting: Bool) -> Bool {
        guard request.directoryGeneration == directoryGeneration else { return false }
        guard let preview = request.previewGeneration else { return true }
        return preview == previewGeneration && !selecting
    }
}
