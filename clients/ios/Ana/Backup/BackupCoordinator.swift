import BackgroundTasks
import Foundation
import Photos

enum BackupRun: Equatable {
    case manual, foregroundAutomatic, background

    var scansAutomatically: Bool { self != .manual }

    func checkUploadBudget(_ processed: Int) throws {
        if self == .background && processed >= 60 { throw CoordinatorFailure.windowComplete }
    }
}

@MainActor
final class BackupCoordinator: ObservableObject {
    typealias BackupWork = @MainActor (BackupCoordinator, BackupRun) async throws -> Void
    typealias BackgroundRequest = @MainActor (BackupPreferences?) -> Void
    private typealias CredentialScope = (profile: String, generation: Int)

    static let shared = BackupCoordinator()
    @Published private var accounts: AccountState
    var serverURL: String { accounts.lastServer }
    var username: String { accounts.lastUsername }
    var isLoggedIn: Bool { accounts.active != nil }
    var profile: String { accounts.profile }

    @Published var status = "请配置备份账户，或选择要备份的媒体"
    @Published private var backupTask: Task<Bool, Never>?
    var running: Bool { backupTask != nil }
    @Published private(set) var backupPreferences: BackupPreferences
    @Published var albums: [PhotoAlbum] = []
    @Published var showingTrash = false
    @Published var remoteTags: [RemoteTag] = []
    @Published var remoteAlbums: [RemoteAlbum] = []
    @Published var selectedRemoteAlbum: UUID?
    @Published var newTagName = ""
    @Published var cloudFilters = CloudFilters()
    @Published var galleryDiscovery = PhotoDiscovery.timeline
    @Published var remoteDevices: [RemoteDevice] = []
    @Published var duplicateGroups: [DuplicateGroup] = []
    @Published var favoritesOnly = false
    @Published private var galleryPages = CloudGalleryPagination()
    var remoteAssets: [RemoteAsset] { galleryPages.assets }
    var galleryToday: Date { galleryPages.day }
    var libraryLoading: Bool { galleryPages.isLoading }
    var galleryRefreshPending: Bool { galleryPages.refreshPending }
    var libraryError: String? { galleryPages.error }
    var nextCursor: String? { galleryPages.cursor }
    var libraryMetadataTask: Task<Void, Never>? { galleryPages.metadataTask }
    @Published private var downloadQueue = DownloadQueue()
    var downloads: [DownloadTransfer] { downloadQueue.transfers }
    @Published var batches: [TransferBatch] = []
    @Published var uploadPhotos: [UploadPhoto] = []
    @Published var uploadProgress: [String: Double] = [:]
    @Published var uploadRate = TransferRate()
    @Published var downloadRate = TransferRate()
    @Published private(set) var library: RemoteLibrary?
    private var uploader: BackgroundUploader?
    private var downloadTask: Task<Void, Never>?
    private var stores: [String: TransferStore] = [:]
    private var transferPresentationRevision: String?
    private var transferRefreshTask: Task<Void, Never>?
    private var transferRefreshPending = false
    private var credentialGeneration = 0
    private var activeUploadJobID: String?
    private var pendingForegroundRun: BackupRun?
    private let backupWork: BackupWork
    private let replaceBackgroundRequest: BackgroundRequest
    private var credentialIdentity: CredentialScope { (profile, credentialGeneration) }

    private func isCurrent(_ scope: CredentialScope) -> Bool {
        !Task.isCancelled && scope == credentialIdentity
    }

    private func requireCurrent(_ scope: CredentialScope) throws {
        guard isCurrent(scope) else { throw CancellationError() }
    }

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
        transferPresentationRevision = nil
        transferRefreshPending = false
        transferRefreshTask?.cancel(); transferRefreshTask = nil
        pendingForegroundRun = nil
        backupTask?.cancel()
        galleryPages.reset()
        uploader?.cancel(); uploader = nil
        downloadTask?.cancel(); downloadTask = nil
        downloadQueue = DownloadQueue()
        uploadProgress = [:]; activeUploadJobID = nil
        uploadRate.reset(); downloadRate.reset()
        uploadPhotos = []
        library = nil; remoteAlbums = []; remoteTags = []; duplicateGroups = []; selectedRemoteAlbum = nil; batches = []
        showingTrash = false; favoritesOnly = false; cloudFilters = CloudFilters(); remoteDevices = []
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
        let identity = credentialIdentity
        let previous = accounts.rememberedDevice(for: credentials)
        let response = try await credentials.authenticate(previousDevice: previous?.deviceId)
        try requireCurrent(identity)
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
        let latest = await Task.detached(priority: .userInitiated) { PhotoScanner().albums() }.value
        guard !Task.isCancelled else { return }
        albums = latest
    }
    func setAlbum(_ id: String, enabled: Bool) {
        var updated = backupPreferences
        if enabled { updated.selectedAlbumIds.insert(id) } else { updated.selectedAlbumIds.remove(id) }
        updateBackupPreferences(updated)
    }
    @discardableResult
    func refreshTransfers() -> Task<Void, Never> {
        if let transferRefreshTask {
            // A write can land between the last page and publication. Check once more
            // for requests that arrive while the current read is in flight.
            transferRefreshPending = true
            return transferRefreshTask
        }
        let identity = credentialIdentity
        let task = Task {
            defer { if identity == credentialIdentity { transferRefreshTask = nil } }
            repeat {
                guard isCurrent(identity) else { return }
                transferRefreshPending = false
                do {
                    let cache = try store()
                    let known = transferPresentationRevision
                    let reader = Task.detached(priority: .utility) { try cache.presentationUpdate(knownRevision: known) }
                    let update = try await withTaskCancellationHandler {
                        try await reader.value
                    } onCancel: {
                        reader.cancel()
                    }
                    guard isCurrent(identity) else { return }
                    if let update {
                        batches = update.batches
                        uploadPhotos = update.photos
                        transferPresentationRevision = update.revision
                    }
                } catch {
                    guard isCurrent(identity) else { return }
                    status = error.localizedDescription
                }
            } while transferRefreshPending
        }
        transferRefreshTask = task
        return task
    }
    func clearCompletedUploads() {
        let completed = batches.filter(\.isCompleted)
        guard !completed.isEmpty else { return }
        do {
            let cache = try store()
            for batch in completed {
                do { try cache.clearCompletedBatch(batch.id) }
                catch { status = error.localizedDescription }
            }
            refreshTransfers()
        } catch { status = error.localizedDescription }
    }
    func clearCompletedDownloads() {
        downloadQueue.clearCompleted()
    }
    func changeBatch(_ id: String, retry: Bool) async {
        let identity = credentialIdentity
        do {
            try store().client.transfer(["op": retry ? "retry_batch" : "cancel_batch", "batch_id": id])
            await refreshTransfers().value
            if retry && isCurrent(identity) { await runBackup() }
        } catch { status = error.localizedDescription }
    }

    var cloudGalleryQuery: CloudGalleryQuery {
        CloudGalleryQuery(discovery: showingTrash ? .timeline : galleryDiscovery, filters: cloudFilters,
            album: selectedRemoteAlbum, favorite: favoritesOnly, trash: showingTrash)
    }

    var cloudGalleryPageScope: CloudGalleryPageScope {
        galleryPages.scope(for: cloudGalleryQuery)
    }

    private func isCurrentPage(_ scope: CloudGalleryPageScope) -> Bool {
        !Task.isCancelled && galleryPages.includes(scope, query: cloudGalleryQuery)
    }

    func refreshLibrary(preservingLoadedDepth: Bool = false) async {
        guard !Task.isCancelled else { return }
        let today = UTCDate.calendar.startOfDay(for: Date())
        let (scope, pageLimit) = galleryPages.begin(query: cloudGalleryQuery, day: today,
            preservingDepth: preservingLoadedDepth)
        guard await startLibraryPage(in: scope, cursor: nil).value else { return }
        while galleryPages.loadedCount < pageLimit {
            guard await loadLibraryPage(in: scope) else { return }
        }
    }

    @discardableResult
    func loadLibraryPage(in scope: CloudGalleryPageScope) async -> Bool {
        guard isCurrentPage(scope) else { return false }
        let task: Task<Bool, Never>
        if let current = galleryPages.pageTask { task = current }
        else if let cursor = nextCursor { task = startLibraryPage(in: scope, cursor: cursor) }
        else { return false }
        let loaded = await task.value
        return loaded && isCurrentPage(scope)
    }

    private func startLibraryPage(in scope: CloudGalleryPageScope, cursor: String?) -> Task<Bool, Never> {
        let task = Task { await fetchLibraryPage(in: scope, cursor: cursor) }
        galleryPages.pageTask = task
        return task
    }

    private func fetchLibraryPage(in scope: CloudGalleryPageScope, cursor: String?) async -> Bool {
        defer { galleryPages.finishPage(in: scope) }
        guard isCurrentPage(scope) else { return false }
        let query = scope.query
        let filters = query.discovery.filters(query.filters, today: galleryToday)
        let cacheStore = try? store()
        do {
            let connection = try remoteLibrary()
            let page = try await connection.loadTimelinePage(cursor: cursor, trashed: query.trash,
                favorite: query.favorite, albumId: query.album, filters: filters, store: cacheStore)
            guard isCurrentPage(scope) else { return false }
            try galleryPages.append(page)
            status = "\(page.cached ? "离线缓存 · " : "")已加载 \(remoteAssets.count) 项云端媒体"
            if cursor == nil {
                galleryPages.metadataTask = Task { [weak self] in
                    guard let self else { return }
                    await self.loadLibraryMetadata(in: scope, connection: connection)
                }
            }
            return true
        } catch {
            if isCurrentPage(scope) {
                let message = error.localizedDescription
                galleryPages.fail(message)
                status = message
            }
            return false
        }
    }

    private func loadLibraryMetadata(in scope: CloudGalleryPageScope, connection: RemoteLibrary) async {
        defer { galleryPages.finishMetadata(in: scope) }
        guard isCurrentPage(scope) else { return }
        let albums = try? await connection.albums()
        guard isCurrentPage(scope) else { return }
        if let albums { remoteAlbums = albums }
        let tags = try? await connection.tags()
        guard isCurrentPage(scope) else { return }
        if let tags { remoteTags = tags }
    }

    var gallerySyncIdentity: (profile: String, generation: Int) { credentialIdentity }
    func recordGalleryChanges(_ changed: Bool, for identity: (profile: String, generation: Int)) {
        guard changed, identity == credentialIdentity else { return }
        // This invalidates the account's current query, not the query active when sync began.
        galleryPages.markRefreshPending()
    }
    func refreshSynchronizedGallery(when ready: Bool, refresh: () async -> Void) async {
        guard galleryPages.takeRefresh(when: ready) else { return }
        await refresh()
    }
    func synchronizeGallery() async {
        let requestIdentity = gallerySyncIdentity
        let identity = requestIdentity.profile
        guard let connection = library, let cache = try? store() else { return }
        do {
            let devices: [[String: Any]]?
            do {
                devices = try await connection.json("/v1/devices") as? [[String: Any]]
            } catch RemoteLibraryError.httpStatus(let status) where status == 401 || status == 403 {
                throw RemoteLibraryError.httpStatus(status)
            } catch {
                // Keep the previous device choices when only the options request failed.
                devices = nil
            }
            guard isCurrent(requestIdentity) else { return }
            if let devices {
                remoteDevices = devices.compactMap { row in
                    guard let id = row["device_id"] as? String, let name = row["name"] as? String else { return nil }
                    return RemoteDevice(id: id, name: name)
                }
            }
            _ = try await GallerySynchronizer.shared.synchronize(library: connection, store: cache, profile: identity) {
                self.recordGalleryChanges(true, for: requestIdentity)
            }
        } catch { if isCurrent(requestIdentity) { status = "图库缓存待同步：\(error.localizedDescription)" } }
    }
    func enqueueLocal(_ descriptors: [String]) async {
        let identity = credentialIdentity
        do {
            let cache = try store()
            for start in stride(from: 0, to: descriptors.count, by: 1000) {
                let items = descriptors[start..<min(start + 1000, descriptors.count)].map { ["id": UUID().uuidString, "source": $0] }
                try cache.client.transfer(["op": "create_batch", "id": UUID().uuidString, "items": items])
            }
            await refreshTransfers().value
            guard isCurrent(identity) else { return }
            await runBackup()
        } catch { status = error.localizedDescription }
    }
    func enqueueDownloads(_ assets: [RemoteAsset]) {
        let added = downloadQueue.enqueue(assets)
        guard added > 0 else { return }
        status = "已加入下载：\(added) 项"
        if downloadTask == nil {
            let identity = credentialIdentity
            downloadTask = Task { await drainDownloads(for: identity) }
        }
    }
    private func drainDownloads(for identity: CredentialScope) async {
        guard isCurrent(identity) else { return }
        func checkCurrent() throws { try requireCurrent(identity) }
        downloadRate.start()
        defer {
            if identity == credentialIdentity {
                downloadTask = nil; downloadRate.reset()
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
            while true {
                try checkCurrent()
                guard let transfer = downloadQueue.startNext() else { break }
                let id = transfer.id
                do {
                    let filename = try await connection.restoreToPhotos(asset: transfer.asset) { [weak self] bytes in
                        Task { @MainActor in
                            guard let self, self.credentialIdentity == identity else { return }
                            let received = self.downloadQueue.recordProgress(for: id, received: bytes)
                            if received > 0 { self.downloadRate.record(bytes: received) }
                        }
                    }
                    try checkCurrent()
                    completed += 1
                    status = "已保存到手机：\(filename)"
                    downloadQueue.finish(id, with: .saved)
                } catch {
                    try checkCurrent()
                    failed += 1
                    let failure = DownloadTransfer.Outcome.failed(error.localizedDescription)
                    status = failure.label
                    downloadQueue.finish(id, with: failure)
                }
            }
            status = failed == 0 ? "已保存 \(completed) 项到手机相册" : "下载完成：已保存 \(completed) 项，\(failed) 项失败，请在“传输”中查看"
        } catch {
            if identity == credentialIdentity {
                let reason = error.localizedDescription
                status = DownloadTransfer.Outcome.failed(reason).label
                downloadQueue.failOutstanding(reason)
            }
        }
    }
    @discardableResult
    private func updateGallery(_ operation: (RemoteLibrary) async throws -> Void) async -> Bool {
        let identity = gallerySyncIdentity
        do {
            let connection = try remoteLibrary()
            guard isCurrent(identity) else { return false }
            try await operation(connection)
            guard isCurrent(identity) else { return false }
            await refreshLibrary()
            return identity == gallerySyncIdentity
        } catch {
            if isCurrent(identity) { status = error.localizedDescription }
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
            guard isCurrent(identity) else { return }
            duplicateGroups = groups
            status = duplicateGroups.isEmpty ? "没有检测到重复项" : "检测到 \(duplicateGroups.count) 组重复项"
        } catch { if isCurrent(identity) { status = error.localizedDescription } }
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
    func runBackup(automatic: Bool = false) async {
        pendingForegroundRun = automatic ? .foregroundAutomatic : (pendingForegroundRun ?? .manual)
        _ = await startPendingForegroundRun()?.value
    }

    @discardableResult
    private func startPendingForegroundRun() -> Task<Bool, Never>? {
        guard !running, pendingForegroundRun != nil else { return nil }
        return startBackup { [self] in
            while !Task.isCancelled, let run = pendingForegroundRun {
                pendingForegroundRun = nil
                _ = await performBackupRun(run)
            }
            return !Task.isCancelled
        }
    }

    func runScheduledBackup() async -> Bool {
        // The delivered request has been consumed. Arm its successor before work can expire or overlap.
        let eligible = scheduleBackgroundRun()
        guard !Task.isCancelled else { return false }
        guard eligible, !running else { return true }
        let task = startBackup { await self.performBackupRun(.background) }
        return await withTaskCancellationHandler {
            await task.value
        } onCancel: {
            task.cancel()
        }
    }

    private func startBackup(_ work: @escaping @MainActor () async -> Bool) -> Task<Bool, Never> {
        let task = Task {
            defer { finishBackupRun() }
            guard !Task.isCancelled else { return false }
            return await work()
        }
        backupTask = task
        return task
    }

    private func finishBackupRun() {
        backupTask = nil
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
            try requireCurrent(identity)
            status = ""
            return true
        } catch CoordinatorFailure.windowComplete {
            // Hitting the background window is a successful checkpoint, even if the final job used it up exactly.
            guard isCurrent(identity) else { return false }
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
        let identity = credentialIdentity
        let store = try store()
        let connection = try remoteLibrary()
        try requireCurrent(identity)
        let upload = uploader ?? BackgroundUploader(client: store.client, serverURL: connection.serverURL, token: connection.token,
            wifiOnly: backupPreferences.wifiOnly)
        uploader = upload
        let queue = BackupQueueDrain(store: store, run: run)
        func checkCurrent() throws { try requireCurrent(identity) }
        func drain() async throws {
            try await queue.drain(checkCurrent: checkCurrent, submit: { job in
                status = "正在上传：\(job.request.filename)"
                activeUploadJobID = job.jobId; uploadProgress = [:]
                refreshTransfers()
                try await upload.submit(job, transferredBytes: { [weak self] bytes in
                    Task { @MainActor in
                        guard let self, self.isCurrentUpload(job.jobId, scope: identity) else { return }
                        self.uploadRate.record(bytes: bytes)
                    }
                }) { [weak self] progress in
                    Task { @MainActor in
                        guard let self, self.isCurrentUpload(job.jobId, scope: identity) else { return }
                        self.uploadProgress[job.request.sourceAssetId] = progress
                    }
                }
            }) {
                guard isCurrent(identity) else { return }
                activeUploadJobID = nil; uploadProgress = [:]
                refreshTransfers()
            }
        }
        try await drain()
        try await SelectedMedia.preparePendingUploads(store: store, checkCurrent: checkCurrent, drain: drain)
        let preferences = backupPreferences
        if run.scansAutomatically && preferences.autoBackup {
            try checkCurrent()
            let access = PHPhotoLibrary.authorizationStatus(for: .readWrite)
            guard access == .authorized || access == .limited else { throw CoordinatorFailure.message("自动扫描需要重新授权访问") }
            let selected = preferences.selectedAlbumIds
            guard !selected.isEmpty else { throw CoordinatorFailure.message("请在设置中选择自动备份相册") }
            guard preferences.hasMediaTypes else { throw CoordinatorFailure.message("请在设置中选择自动备份媒体类型") }
            let membership = try await PhotoScanner().scan(store: store, selectedAlbumIds: selected,
                includePhotos: preferences.backupPhotos, includeVideos: preferences.backupVideos, drain: drain)
            for (id, album) in membership {
                try checkCurrent()
                try await upload.syncAlbum(id: id, name: album.name, assetIds: album.assetIds,
                    replaceMembers: access == .authorized)
            }
        }
        try await drain()
        try checkCurrent()
    }

    private func isCurrentUpload(_ jobID: String, scope: CredentialScope) -> Bool {
        activeUploadJobID == jobID && isCurrent(scope)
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
