struct LocalGalleryLoadState {
    enum Refresh: Equatable {
        case read, scan
    }

    struct Ticket: Equatable {
        fileprivate let generation: Int
        let profile: String
    }

    enum Completion: Equatable {
        case finished, refresh(Refresh)
    }

    private(set) var isBusy = false
    private var visibleProfile: String?
    private var generation = 0
    private var queued: Refresh?

    @discardableResult
    mutating func appear(profile: String) -> Bool {
        let switchedProfile = visibleProfile != nil && visibleProfile != profile
        if switchedProfile { retireWork() }
        visibleProfile = profile
        return switchedProfile
    }

    mutating func disappear() {
        visibleProfile = nil
        retireWork()
    }

    private mutating func retireWork() {
        generation += 1
        isBusy = false
        queued = nil
    }

    mutating func begin(profile: String) -> Ticket? {
        guard visibleProfile == profile, !isBusy else { return nil }
        isBusy = true
        return Ticket(generation: generation, profile: profile)
    }

    mutating func request(_ refresh: Refresh, profile: String) -> Ticket? {
        guard visibleProfile == profile else { return nil }
        if isBusy {
            queue(refresh)
            return nil
        }
        return begin(profile: profile)
    }

    mutating func queue(_ refresh: Refresh = .read) {
        if queued != .scan { queued = refresh }
    }

    func isCurrent(_ ticket: Ticket, profile: String) -> Bool {
        visibleProfile == profile && ticket.generation == generation && ticket.profile == profile
    }

    mutating func finish(_ ticket: Ticket, profile: String) -> Completion? {
        guard isCurrent(ticket, profile: profile) else { return nil }
        isBusy = false
        let completion = queued.map(Completion.refresh) ?? .finished
        queued = nil
        return completion
    }
}

/// Reads a safe cached snapshot early only when first showing a fully authorized query.
struct LocalGalleryReadPlan {
    enum Reconciliation: Equatable {
        case retired, unchanged, changed
    }

    private let hasFullAccess: Bool
    private let isDisplayingQuery: Bool

    init(hasFullAccess: Bool, isDisplayingQuery: Bool) {
        self.hasFullAccess = hasFullAccess
        self.isDisplayingQuery = isDisplayingQuery
    }

    @MainActor
    func run(read: @MainActor () async throws -> Void, clear: @MainActor () -> Void,
        reconcile: @MainActor () async throws -> Reconciliation) async rethrows {
        let readsCache = hasFullAccess && !isDisplayingQuery
        if readsCache {
            try await read()
        } else if !hasFullAccess {
            clear()
        }
        // A retired reconciliation has no directory to publish.
        let result = try await reconcile()
        guard result != .retired else { return }
        if result == .changed || !readsCache { try await read() }
    }
}
