import BackgroundTasks
import Foundation
import Photos

struct DownloadTransfer: Identifiable {
    let id: UUID
    let name: String
    let total: Int64
    var bytes: Int64
    var phase: String
    var asset: RemoteAsset? = nil

    var isCompleted: Bool { phase == "已保存到手机" }
}

struct BackupPreferences: Equatable {
    var autoBackup = false
    var wifiOnly = true
    var chargingOnly = false
    var backupPhotos = true
    var backupVideos = true
    var selectedAlbumIds: Set<String> = []

    var hasMediaTypes: Bool { backupPhotos || backupVideos }

    static func load(profile: String) -> Self {
        let values = MobileContractV1.preferences.dictionary(forKey: storageKey(profile: profile)) ?? [:]
        return Self(autoBackup: values["auto_backup"] as? Bool ?? false,
            wifiOnly: values["wifi_only"] as? Bool ?? true, chargingOnly: values["charging_only"] as? Bool ?? false,
            backupPhotos: values["backup_photos"] as? Bool ?? true, backupVideos: values["backup_videos"] as? Bool ?? true,
            selectedAlbumIds: Set(values["selected_album_ids"] as? [String] ?? []))
    }

    fileprivate func save(profile: String) {
        MobileContractV1.preferences.set([
            "auto_backup": autoBackup, "wifi_only": wifiOnly, "charging_only": chargingOnly,
            "backup_photos": backupPhotos, "backup_videos": backupVideos, "selected_album_ids": selectedAlbumIds.sorted()
        ] as [String: Any], forKey: Self.storageKey(profile: profile))
    }

    private static func storageKey(profile: String) -> String { "account-backup-settings-v1.\(profile)" }
}

enum BackupRun: Equatable {
    case manual, foregroundAutomatic, background

    var scansAutomatically: Bool { self != .manual }

    func checkUploadBudget(_ processed: Int) throws {
        if self == .background && processed >= 60 { throw CoordinatorFailure.windowComplete }
    }
}

struct CloudGalleryQuery: Equatable {
    let discovery: PhotoDiscovery
    let filters: CloudFilters
    let album: UUID?
    let favorite: Bool
    let trash: Bool
}

struct CloudGalleryPageScope: Equatable {
    let generation: Int
    let query: CloudGalleryQuery
}

@MainActor
final class BackupCoordinator: ObservableObject {
    typealias BackupWork = @MainActor (BackupCoordinator, BackupRun) async throws -> Void
    typealias BackgroundRequest = @MainActor (BackupPreferences?) -> Void

    static let shared = BackupCoordinator()
    @Published private var accounts: AccountState
    var serverURL: String { accounts.lastServer }
    var username: String { accounts.lastUsername }
    var isLoggedIn: Bool { accounts.active != nil }
    var profile: String { accounts.profile }

    @Published var status = "请配置备份账户，或选择要备份的媒体"
    @Published private(set) var running = false
    @Published private(set) var backupPreferences: BackupPreferences
    @Published var albums: [PhotoAlbum] = []
    @Published var remoteAssets: [RemoteAsset] = []
    @Published var showingTrash = false
    @Published var remoteTags: [RemoteTag] = []
    @Published var remoteAlbums: [RemoteAlbum] = []
    @Published var selectedRemoteAlbum: UUID?
    @Published var newTagName = ""
    @Published var cloudFilters = CloudFilters()
    @Published var galleryDiscovery = PhotoDiscovery.timeline
    @Published private(set) var galleryToday = UTCDate.calendar.startOfDay(for: Date())
    @Published var remoteDevices: [RemoteDevice] = []
    @Published var duplicateGroups: [DuplicateGroup] = []
    @Published var favoritesOnly = false
    @Published var libraryLoading = false
    @Published private(set) var galleryRefreshPending = false
    @Published var libraryError: String? = nil
    @Published var nextCursor: String?
    @Published var downloads: [DownloadTransfer] = []
    @Published var batches: [TransferBatch] = []
    @Published var uploadPhotos: [UploadPhoto] = []
    @Published var uploadProgress: [String: Double] = [:]
    @Published var uploadRate = TransferRate()
    @Published var downloadRate = TransferRate()
    @Published private(set) var library: RemoteLibrary?
    private var libraryGeneration = 0
    private var loadedLibraryScope: CloudGalleryPageScope?
    private var loadedLibraryPageCount = 0
    private var libraryPageTask: Task<Bool, Never>?
    private var seenCursors = Set<String>()
    private var uploader: BackgroundUploader?
    private var downloadQueue: [(id: UUID, asset: RemoteAsset)] = []
    private var downloadingAssetIds = Set<UUID>()
    private var downloadTask: Task<Void, Never>?
    private var stores: [String: TransferStore] = [:]
    private var credentialGeneration = 0
    private var activeUploadJobID: String?
    private var activeDownloadID: UUID?
    private var pendingForegroundRun: BackupRun?
    private let backupWork: BackupWork
    private let replaceBackgroundRequest: BackgroundRequest
    private var credentialIdentity: (profile: String, generation: Int) { (profile, credentialGeneration) }

    init(accounts: AccountState = .load(), backupWork: BackupWork? = nil,
        replaceBackgroundRequest: BackgroundRequest? = nil, library: RemoteLibrary? = nil) {
        self.accounts = accounts
        self.library = library
        self.backupPreferences = BackupPreferences.load(profile: accounts.profile)
        self.backupWork = backupWork ?? { coordinator, run in try await coordinator.executeBackup(run) }
        self.replaceBackgroundRequest = replaceBackgroundRequest ?? Self.replaceSystemBackgroundRequest
    }

    private func credentialsChanged() {
        credentialGeneration += 1
        pendingForegroundRun = nil
        galleryRefreshPending = false
        invalidateLibraryPages()
        uploader?.cancel(); uploader = nil
        downloadTask?.cancel(); downloadTask = nil
        downloadQueue = []; downloadingAssetIds = []
        uploadProgress = [:]; activeUploadJobID = nil
        activeDownloadID = nil; uploadRate.reset(); downloadRate.reset()
        uploadPhotos = []
        downloads = []; library = nil; remoteAssets = []; remoteAlbums = []; remoteTags = []; duplicateGroups = []; selectedRemoteAlbum = nil; nextCursor = nil; batches = []; libraryLoading = false; libraryError = nil
        showingTrash = false; favoritesOnly = false; cloudFilters = CloudFilters(); remoteDevices = []; seenCursors = []
    }
    func stopTransfers() { uploader?.cancel(); uploader = nil }
    func store() throws -> TransferStore {
        if let existing = stores[profile] { return existing }
        let value = try TransferStore(profile: profile)
        stores[profile] = value
        return value
    }
    func updateBackupPreferences(_ updated: BackupPreferences) {
        let previous = backupPreferences
        guard previous != updated else { return }
        updated.save(profile: profile)
        backupPreferences = updated
        if previous.wifiOnly != updated.wifiOnly { stopTransfers() }
        if updated.autoBackup && updated.selectedAlbumIds.isEmpty {
            status = "自动备份已开启，请选择自动备份相册"
        } else if updated.autoBackup && !updated.hasMediaTypes {
            status = "自动备份已开启，请至少选择一种媒体类型"
        } else {
            status = "备份偏好已生效"
        }
        scheduleBackgroundRun()
    }

    func applyAccountState(_ updated: AccountState) {
        credentialsChanged()
        accounts = updated
        backupPreferences = BackupPreferences.load(profile: updated.profile)
        scheduleBackgroundRun()
    }

    func logout() {
        var updated = accounts
        let active = updated.active
        updated.active = nil
        do {
            try updated.save()
            applyAccountState(updated)
            status = "已退出登录"
            revoke(active)
        } catch {
            status = "无法保存退出状态：\(error.localizedDescription)"
        }
    }

    private func revoke(_ session: AccountSession?) {
        guard let session, let server = try? AccountLogin.serverURL(session.device.server) else { return }
        Task { try? await BackgroundUploader.revokeSession(serverURL: server, token: session.bearerToken) }
    }

    func login(server: String, username: String, password: String) async throws {
        let credentials = try AccountLogin(server: server, username: username, password: password)
        let generation = credentialGeneration
        let previous = accounts.rememberedDevice(for: credentials)
        let response = try await credentials.authenticate(previousDevice: previous?.deviceId)
        try Task.checkCancellation()
        guard generation == credentialGeneration else { throw CancellationError() }
        let requestAddress = credentials.server.absoluteString.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        let address = previous?.accountId == response.accountId && previous?.deviceId == response.deviceId
            ? (previous?.server ?? requestAddress) : requestAddress
        let target = try TransferStore.bindAccount(server: address, accountId: response.accountId, deviceId: response.deviceId) { key in
            if let existing = self.stores[key] { return existing }
            return try TransferStore(profile: key)
        }
        let device = AccountDevice(server: address, username: credentials.username, accountId: response.accountId,
            deviceId: response.deviceId)
        var updated = accounts
        let previousSession = updated.active
        updated.signIn(AccountSession(device: device, bearerToken: response.bearerToken))
        try updated.save()
        applyAccountState(updated)
        stores[target.profile] = target.store
        library = RemoteLibrary(serverURL: credentials.server, token: response.bearerToken)
        status = "账户已登录"
        if previousSession?.bearerToken != response.bearerToken { revoke(previousSession) }
    }
    func refreshAlbums() async {
        let authorization = await PhotoScanner().requestAccess()
        guard authorization == .authorized || authorization == .limited else {
            status = "需要重新授权才能扫描本地相册；云端浏览仍可使用"; return
        }
        albums = PhotoScanner().albums()
    }
    func setAlbum(_ id: String, enabled: Bool) {
        var updated = backupPreferences
        if enabled { updated.selectedAlbumIds.insert(id) } else { updated.selectedAlbumIds.remove(id) }
        updateBackupPreferences(updated)
    }
    func refreshTransfers() {
        do {
            let snapshot = try store().presentationSnapshot()
            batches = snapshot.batches
            uploadPhotos = snapshot.photos
        }
        catch { status = error.localizedDescription }
    }
    func clearCompletedBatch(_ id: String) {
        guard batches.contains(where: { $0.id == id && $0.isCompleted }) else { return }
        do {
            try store().clearCompletedBatch(id)
            refreshTransfers()
        } catch { status = error.localizedDescription }
    }
    func clearCompletedUploads() {
        for id in batches.filter(\.isCompleted).map(\.id) { clearCompletedBatch(id) }
    }
    func clearCompletedDownloads() {
        downloads.removeAll { $0.isCompleted }
    }
    func changeBatch(_ id: String, retry: Bool) async {
        do {
            try store().client.transfer(["op": retry ? "retry_batch" : "cancel_batch", "batch_id": id])
            refreshTransfers()
            if retry { await runBackup() }
        } catch { status = error.localizedDescription }
    }

    var cloudGalleryQuery: CloudGalleryQuery {
        CloudGalleryQuery(discovery: showingTrash ? .timeline : galleryDiscovery, filters: cloudFilters,
            album: selectedRemoteAlbum, favorite: favoritesOnly, trash: showingTrash)
    }

    var cloudGalleryPageScope: CloudGalleryPageScope {
        CloudGalleryPageScope(generation: libraryGeneration, query: cloudGalleryQuery)
    }

    private func invalidateLibraryPages() {
        libraryGeneration += 1
        loadedLibraryScope = nil
        loadedLibraryPageCount = 0
        libraryPageTask?.cancel()
        libraryPageTask = nil
    }

    func refreshLibrary(preservingLoadedDepth: Bool = false) async {
        guard !Task.isCancelled else { return }
        let today = UTCDate.calendar.startOfDay(for: Date())
        let query = cloudGalleryQuery
        let preserveDepth = preservingLoadedDepth && loadedLibraryScope == cloudGalleryPageScope &&
            query.discovery.filters(query.filters, today: galleryToday) == query.discovery.filters(query.filters, today: today)
        let pageLimit = preserveDepth ? max(1, loadedLibraryPageCount) : 1
        invalidateLibraryPages()
        galleryRefreshPending = false
        if today != galleryToday { galleryToday = today }
        remoteAssets = []; nextCursor = nil; seenCursors = []
        libraryError = nil
        let scope = cloudGalleryPageScope
        loadedLibraryScope = scope
        guard await startLibraryPage(in: scope, cursor: nil).value else { return }
        while loadedLibraryPageCount < pageLimit {
            guard await loadLibraryPage(in: scope) else { return }
        }
    }

    @discardableResult
    func loadLibraryPage(in scope: CloudGalleryPageScope) async -> Bool {
        guard !Task.isCancelled, scope == cloudGalleryPageScope, scope == loadedLibraryScope else { return false }
        let task: Task<Bool, Never>
        if let libraryPageTask { task = libraryPageTask }
        else if let cursor = nextCursor { task = startLibraryPage(in: scope, cursor: cursor) }
        else { return false }
        let loaded = await task.value
        return loaded && !Task.isCancelled && scope == cloudGalleryPageScope
    }

    private func startLibraryPage(in scope: CloudGalleryPageScope, cursor: String?) -> Task<Bool, Never> {
        libraryLoading = true
        let task = Task { await fetchLibraryPage(in: scope, cursor: cursor) }
        libraryPageTask = task
        return task
    }

    private func fetchLibraryPage(in scope: CloudGalleryPageScope, cursor: String?) async -> Bool {
        defer {
            if scope.generation == libraryGeneration {
                libraryPageTask = nil
                libraryLoading = false
            }
        }
        guard !Task.isCancelled, scope == cloudGalleryPageScope else { return false }
        let query = scope.query
        let filters = query.discovery.filters(query.filters, today: galleryToday)
        let cacheStore = try? store()
        do {
            let connection = try remoteLibrary()
            let page = try await connection.loadTimelinePage(cursor: cursor, trashed: query.trash,
                favorite: query.favorite, albumId: query.album, filters: filters, store: cacheStore)
            guard !Task.isCancelled, scope == cloudGalleryPageScope else { return false }
            if let next = page.nextCursor, !seenCursors.insert(next).inserted { throw RemoteLibraryError.invalidCursor }
            var ids = Set(remoteAssets.map(\.id))
            remoteAssets.append(contentsOf: page.items.filter { ids.insert($0.id).inserted })
            loadedLibraryPageCount += 1
            nextCursor = page.nextCursor; libraryError = nil
            status = "\(page.cached ? "离线缓存 · " : "")已加载 \(remoteAssets.count) 项云端媒体"
            if cursor == nil { Task {
                let albums = try? await connection.albums()
                let tags = try? await connection.tags()
                guard scope == cloudGalleryPageScope else { return }
                if let albums { remoteAlbums = albums }
                if let tags { remoteTags = tags }
            } }
            return true
        } catch {
            if !Task.isCancelled, scope == cloudGalleryPageScope {
                libraryError = error.localizedDescription; status = error.localizedDescription
            }
            return false
        }
    }
    var gallerySyncIdentity: (profile: String, generation: Int) { credentialIdentity }
    func recordGalleryChanges(_ changed: Bool, for identity: (profile: String, generation: Int)) {
        guard identity == gallerySyncIdentity else { return }
        // This invalidates the account's current query, not the query active when sync began.
        galleryRefreshPending = galleryRefreshPending || changed
    }
    func refreshSynchronizedGallery(when ready: Bool, refresh: () async -> Void) async {
        guard ready, !libraryLoading, galleryRefreshPending else { return }
        galleryRefreshPending = false
        await refresh()
    }
    func synchronizeGallery() async {
        let requestIdentity = gallerySyncIdentity
        let identity = requestIdentity.profile
        guard let connection = library, let cache = try? store() else { return }
        do {
            if let values = try await connection.json("/v1/devices") as? [[String: Any]], requestIdentity == gallerySyncIdentity {
                remoteDevices = values.compactMap { row in
                    guard let id = row["device_id"] as? String, let name = row["name"] as? String else { return nil }
                    return RemoteDevice(id: id, name: name)
                }
            }
            guard requestIdentity == gallerySyncIdentity else { return }
            _ = try await GallerySynchronizer.shared.synchronize(library: connection, store: cache, profile: identity) {
                self.recordGalleryChanges(true, for: requestIdentity)
            }
        } catch { if !Task.isCancelled && requestIdentity == gallerySyncIdentity { status = "图库缓存待同步：\(error.localizedDescription)" } }
    }
    func enqueueLocal(_ descriptors: [String]) async {
        do {
            let cache = try store()
            for start in stride(from: 0, to: descriptors.count, by: 1000) {
                let items = descriptors[start..<min(start + 1000, descriptors.count)].map { ["id": UUID().uuidString, "source": $0] }
                try cache.client.transfer(["op": "create_batch", "id": UUID().uuidString, "items": items])
            }
            refreshTransfers()
            await runBackup()
        } catch { status = error.localizedDescription }
    }
    func enqueueDownloads(_ assets: [RemoteAsset]) {
        var added = 0
        for asset in assets where downloadingAssetIds.insert(asset.id).inserted {
            // An explicit retry replaces its stale failure in the pending grid.
            downloads.removeAll {
                $0.asset?.id == asset.id && ($0.phase == "已取消" || $0.phase.hasPrefix("下载失败："))
            }
            let id = UUID()
            downloadQueue.append((id: id, asset: asset))
            downloads.append(DownloadTransfer(id: id, name: asset.primary?.filename ?? "媒体",
                total: Int64(clamping: asset.primary?.contentSize ?? 0), bytes: 0, phase: "等待下载", asset: asset))
            added += 1
        }
        guard added > 0 else { return }
        status = "已加入下载：\(added) 项"
        if downloadTask == nil {
            let profile = self.profile
            let generation = credentialGeneration
            downloadTask = Task { await drainDownloads(for: profile, generation: generation) }
        }
    }
    private func drainDownloads(for identity: String, generation: Int) async {
        guard !Task.isCancelled, identity == profile, generation == credentialGeneration else { return }
        func checkCurrent() throws {
            try Task.checkCancellation()
            guard identity == profile, generation == credentialGeneration else { throw CancellationError() }
        }
        downloadRate.start()
        defer {
            if identity == profile && generation == credentialGeneration {
                downloadTask = nil; activeDownloadID = nil; downloadRate.reset()
            }
        }
        var completed = 0
        var failed = 0
        do {
            try checkCurrent()
            let authorization = await PHPhotoLibrary.requestAuthorization(for: .addOnly)
            try checkCurrent()
            guard authorization == .authorized || authorization == .limited else { throw CoordinatorFailure.message("需要保存到相册的权限") }
            let connection = try remoteLibrary()
            try checkCurrent()
            while !downloadQueue.isEmpty {
                try checkCurrent()
                let (id, asset) = downloadQueue.removeFirst()
                activeDownloadID = id
                if let index = downloads.firstIndex(where: { $0.id == id }) { downloads[index].phase = "正在下载" }
                do {
                    let filename = try await connection.restoreToPhotos(asset: asset) { [weak self] bytes in
                        Task { @MainActor in
                            guard let self, self.profile == identity, self.credentialGeneration == generation,
                                self.activeDownloadID == id,
                                let index = self.downloads.firstIndex(where: { $0.id == id }) else { return }
                            let received = max(self.downloads[index].bytes, bytes)
                            self.downloadRate.record(bytes: received - self.downloads[index].bytes)
                            self.downloads[index].bytes = received
                        }
                    }
                    try checkCurrent()
                    completed += 1
                    status = "已保存到手机：\(filename)"
                    if let index = downloads.firstIndex(where: { $0.id == id }) {
                        downloads[index].phase = "已保存到手机"
                        downloads[index].bytes = downloads[index].total
                    }
                } catch {
                    try checkCurrent()
                    failed += 1
                    status = "下载失败：\(error.localizedDescription)"
                    if let index = downloads.firstIndex(where: { $0.id == id }) { downloads[index].phase = status }
                }
                activeDownloadID = nil
                downloadingAssetIds.remove(asset.id)
            }
            status = failed == 0 ? "已保存 \(completed) 项到手机相册" : "下载完成：已保存 \(completed) 项，\(failed) 项失败，请在“传输”中查看"
        } catch {
            if identity == profile && generation == credentialGeneration {
                status = "下载失败：\(error.localizedDescription)"
                for (id, _) in downloadQueue {
                    if let index = downloads.firstIndex(where: { $0.id == id }) { downloads[index].phase = status }
                }
                downloadQueue = []; downloadingAssetIds = []
            }
        }
    }
    @discardableResult
    private func updateGallery(_ operation: (RemoteLibrary) async throws -> Void) async -> Bool {
        let identity = gallerySyncIdentity
        do {
            let connection = try remoteLibrary()
            guard identity == gallerySyncIdentity else { return false }
            try await operation(connection)
            guard !Task.isCancelled, identity == gallerySyncIdentity else { return false }
            await refreshLibrary()
            return identity == gallerySyncIdentity
        } catch {
            if !Task.isCancelled && identity == gallerySyncIdentity { status = error.localizedDescription }
            return false
        }
    }
    func toggleFavorite(_ asset: RemoteAsset) async {
        await updateGallery { try await $0.setFavorite(asset: asset, value: !asset.favorite) }
    }
    func toggleArchived(_ asset: RemoteAsset) async {
        await updateGallery { try await $0.setArchived(asset: asset, value: !asset.archived) }
    }
    func addTag(_ asset: RemoteAsset) async -> Bool {
        let name = newTagName
        return await updateGallery { try await $0.addTag(named: name, to: asset) }
    }
    func removeTag(_ name: String, from asset: RemoteAsset) async {
        await updateGallery { try await $0.removeTag(named: name, from: asset) }
    }
    func loadDuplicateGroups() async {
        let identity = gallerySyncIdentity
        do {
            let groups = try await remoteLibrary().duplicateGroups()
            guard !Task.isCancelled, identity == gallerySyncIdentity else { return }
            duplicateGroups = groups
            status = duplicateGroups.isEmpty ? "没有检测到重复项" : "检测到 \(duplicateGroups.count) 组重复项"
        } catch { if !Task.isCancelled && identity == gallerySyncIdentity { status = error.localizedDescription } }
    }
    func deletePermanently(_ asset: RemoteAsset) async {
        await updateGallery { try await $0.deletePermanently(asset: asset) }
    }
    func toggleTrash(_ asset: RemoteAsset) async {
        await updateGallery { connection in
            if asset.isTrashed { try await connection.restoreFromTrash(asset: asset) }
            else { try await connection.trash(asset: asset) }
        }
    }
    static func preparePendingUploads(store: TransferStore, checkCurrent: () throws -> Void,
        drain: () async throws -> Void) async throws {
        // Re-read after each photo so additions during an upload join this same FIFO queue.
        while let item = try store.nextPendingUpload() {
            try checkCurrent()
            do {
                guard let descriptor = try JSONSerialization.jsonObject(with: Data(item.source.utf8)) as? [String: Any] else {
                    throw CoordinatorFailure.message("本地传输项目来源无效")
                }
                try await SelectedMedia.prepare(descriptor, store: store, batch: item.batch, item: item.item, drain: drain)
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
    func runBackup(automatic: Bool = false) async {
        pendingForegroundRun = automatic ? .foregroundAutomatic : (pendingForegroundRun ?? .manual)
        await startPendingForegroundRun()?.value
    }

    @discardableResult
    private func startPendingForegroundRun() -> Task<Void, Never>? {
        guard !running, pendingForegroundRun != nil else { return nil }
        running = true
        return Task {
            defer { finishBackupRun() }
            while let run = pendingForegroundRun {
                pendingForegroundRun = nil
                _ = await performBackupRun(run)
            }
        }
    }

    func runScheduledBackup() async -> Bool {
        // The delivered request has been consumed. Arm its successor before work can expire or overlap.
        let eligible = scheduleBackgroundRun()
        guard !Task.isCancelled else { return false }
        guard eligible, !running else { return true }
        running = true
        defer { finishBackupRun() }
        return await performBackupRun(.background)
    }

    private func finishBackupRun() {
        running = false
        startPendingForegroundRun()
    }

    private func performBackupRun(_ run: BackupRun) async -> Bool {
        uploadRate.start()
        let identity = credentialIdentity
        defer {
            if identity == credentialIdentity {
                activeUploadJobID = nil; uploadProgress = [:]; uploadRate.reset(); refreshTransfers()
            }
        }
        do {
            try await backupWork(self, run)
            try Task.checkCancellation()
            guard identity == credentialIdentity else { return false }
            status = ""
            return true
        } catch CoordinatorFailure.windowComplete {
            // Hitting the background window is a successful checkpoint, even if the final job used it up exactly.
            guard !Task.isCancelled, identity == credentialIdentity else { return false }
            status = ""
            return true
        } catch is CancellationError {
            if identity == credentialIdentity { status = "传输已中断，批次仍保留" }
        } catch {
            if identity == credentialIdentity { status = "等待处理：\(error.localizedDescription)" }
        }
        return false
    }

    private func executeBackup(_ run: BackupRun) async throws {
        let identity = profile
        let generation = credentialGeneration
        let store = try store()
        let connection = try remoteLibrary()
        guard identity == profile, generation == credentialGeneration else { throw CancellationError() }
        let upload = uploader ?? BackgroundUploader(client: store.client, serverURL: connection.serverURL, token: connection.token,
            wifiOnly: backupPreferences.wifiOnly)
        uploader = upload
        var processed = 0
        func checkCurrent() throws {
            try Task.checkCancellation()
            guard identity == profile, generation == credentialGeneration else { throw CancellationError() }
        }
        func drain() async throws {
            while true {
                try checkCurrent()
                try run.checkUploadBudget(processed)
                let next = try await Task.detached(priority: .utility) {
                    try store.client.next(stagingRoot: store.staging.path)
                }.value
                guard let job = next else { break }
                do {
                    try checkCurrent()
                    status = "正在上传：\(job.request.filename)"
                    activeUploadJobID = job.jobId; uploadProgress = [:]
                    refreshTransfers()
                    try await upload.submit(job, transferredBytes: { [weak self] bytes in
                        Task { @MainActor in
                            guard let self, self.profile == identity, self.credentialGeneration == generation,
                                self.activeUploadJobID == job.jobId else { return }
                            self.uploadRate.record(bytes: bytes)
                        }
                    }) { [weak self] progress in
                        Task { @MainActor in
                            guard let self, self.profile == identity, self.credentialGeneration == generation,
                                self.activeUploadJobID == job.jobId else { return }
                            self.uploadProgress[job.request.sourceAssetId] = progress
                        }
                    }
                }
                catch {
                    // Cancellation must also release uploading state in the cached queue.
                    let superseded: Bool
                    if let uploadError = error as? UploadFailure, case .superseded = uploadError {
                        superseded = true
                    } else { superseded = false }
                    if superseded {
                        try store.client.transfer(["op": "supersede", "job_id": job.jobId])
                        processed += 1
                        refreshTransfers()
                        continue
                    }
                    let policy = UploadHTTPFailure.policy(for: error)
                    try store.client.transfer(["op": "fail_upload", "job_id": job.jobId,
                        "error": error.localizedDescription, "retryable": policy.retryable,
                        "retry_after_ms": policy.retryAfterMs as Any? ?? NSNull()])
                    if policy.retryable { throw error }
                    // A permanent rejection stays visible; later resources can continue.
                    activeUploadJobID = nil; uploadProgress = [:]
                    processed += 1
                    refreshTransfers()
                    continue
                }
                processed += 1
                activeUploadJobID = nil; uploadProgress = [:]
                refreshTransfers()
            }
        }
        try await drain()
        try await Self.preparePendingUploads(store: store, checkCurrent: checkCurrent, drain: drain)
        let preferences = backupPreferences
        if run.scansAutomatically && preferences.autoBackup {
            try checkCurrent()
            let access = PHPhotoLibrary.authorizationStatus(for: .readWrite)
            guard access == .authorized || access == .limited else { throw CoordinatorFailure.message("自动扫描需要重新授权访问") }
            let selected = preferences.selectedAlbumIds
            guard !selected.isEmpty else { throw CoordinatorFailure.message("请在设置中选择自动备份相册") }
            guard preferences.hasMediaTypes else { throw CoordinatorFailure.message("请在设置中选择自动备份媒体类型") }
            let scan = try await PhotoScanner().scan(store: store, selectedAlbumIds: selected,
                includePhotos: preferences.backupPhotos, includeVideos: preferences.backupVideos, drain: drain)
            for (id, album) in scan.albums {
                try checkCurrent()
                try await upload.syncAlbum(id: id, name: album.name, assetIds: album.assetIds,
                    replaceMembers: access == .authorized)
            }
        }
        try await drain()
        try checkCurrent()
    }

    @discardableResult
    private func scheduleBackgroundRun() -> Bool {
        let preferences = backupPreferences
        let eligible = preferences.autoBackup && isLoggedIn && !preferences.selectedAlbumIds.isEmpty && preferences.hasMediaTypes
        replaceBackgroundRequest(eligible ? preferences : nil)
        return eligible
    }

    private static func replaceSystemBackgroundRequest(_ preferences: BackupPreferences?) {
        let scheduler = BGTaskScheduler.shared
        let identifier = MobileContractV1.processingTask
        scheduler.cancel(taskRequestWithIdentifier: identifier)
        guard let preferences else { return }
        let request = BGProcessingTaskRequest(identifier: identifier)
        request.requiresNetworkConnectivity = true
        request.requiresExternalPower = preferences.chargingOnly
        request.earliestBeginDate = Date(timeIntervalSinceNow: 15 * 60)
        try? scheduler.submit(request)
    }
    private func remoteLibrary() throws -> RemoteLibrary {
        if let library { return library }
        guard let session = accounts.active, let base = try? AccountLogin.serverURL(session.device.server),
            !session.bearerToken.isEmpty else {
            throw CoordinatorFailure.message("请先使用有效的服务器地址、用户名和密码登录")
        }
        try store().client.transfer(["op": "bind", "server": session.device.server,
            "account_id": session.device.accountId.uuidString, "device_id": session.device.deviceId.uuidString])
        let connection = RemoteLibrary(serverURL: base, token: session.bearerToken)
        library = connection
        return connection
    }
}

enum CoordinatorFailure: LocalizedError {
    case message(String)
    case windowComplete
    var errorDescription: String? {
        switch self {
        case .message(let value): value
        case .windowComplete: "本轮后台处理已完成"
        }
    }
}
