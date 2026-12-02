import Foundation

struct CloudGalleryPagination {
    private(set) var assets: [RemoteAsset] = []
    private(set) var day = UTCDate.calendar.startOfDay(for: Date())
    private(set) var cursor: String?
    private(set) var error: String?
    private(set) var refreshPending = false
    private(set) var loadedCount = 0
    var pageTask: Task<Bool, Never>?
    var metadataTask: Task<Void, Never>?
    var isLoading: Bool { pageTask != nil }

    private var generation = 0
    private var loadedScope: CloudGalleryPageScope?
    private var seenCursors = Set<String>()
    private var seenAssets = Set<UUID>()

    func scope(for query: CloudGalleryQuery) -> CloudGalleryPageScope {
        CloudGalleryPageScope(generation: generation, query: query)
    }

    func includes(_ scope: CloudGalleryPageScope, query: CloudGalleryQuery) -> Bool {
        loadedScope == scope && scope.query == query
    }

    mutating func reset() {
        generation += 1
        pageTask?.cancel()
        metadataTask?.cancel()
        pageTask = nil
        metadataTask = nil
        loadedScope = nil
        loadedCount = 0
        seenCursors = []
        seenAssets = []
        assets = []
        cursor = nil
        error = nil
        refreshPending = false
    }

    mutating func begin(query: CloudGalleryQuery, day: Date, preservingDepth: Bool) -> (CloudGalleryPageScope, Int) {
        let preserve = preservingDepth && loadedScope == scope(for: query) &&
            query.discovery.filters(query.filters, today: self.day) == query.discovery.filters(query.filters, today: day)
        let limit = preserve ? max(1, loadedCount) : 1
        reset()
        self.day = day
        let scope = scope(for: query)
        loadedScope = scope
        return (scope, limit)
    }

    mutating func append(_ page: TimelinePage) throws {
        if let next = page.nextCursor, !seenCursors.insert(next).inserted { throw RemoteLibraryError.invalidCursor }
        let additions = page.items.filter { seenAssets.insert($0.id).inserted }
        if !additions.isEmpty { assets.append(contentsOf: additions) }
        cursor = page.nextCursor
        if cursor == nil { seenAssets = [] }
        loadedCount += 1
        error = nil
    }

    mutating func fail(_ message: String) { error = message }

    mutating func finishPage(in scope: CloudGalleryPageScope) {
        if scope == loadedScope { pageTask = nil }
    }

    mutating func finishMetadata(in scope: CloudGalleryPageScope) {
        if scope == loadedScope { metadataTask = nil }
    }

    mutating func markRefreshPending() { refreshPending = true }

    mutating func takeRefresh(when ready: Bool) -> Bool {
        guard ready, !isLoading, refreshPending else { return false }
        refreshPending = false
        return true
    }
}
