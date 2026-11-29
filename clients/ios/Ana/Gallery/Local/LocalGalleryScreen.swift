import Photos
import SwiftUI
import UIKit

private struct LocalGalleryQuery: Equatable {
    let profile: String
    let album: String?
    let kind: String?
    let unbacked: Bool
}

struct LocalGalleryScreen: View {
    let onSubmitted: () -> Void
    let onLogin: () -> Void
    @EnvironmentObject private var coordinator: BackupCoordinator
    @Environment(\.scenePhase) private var scenePhase
    @State private var directory = LocalGalleryDirectory()
    @StateObject private var details = LocalGalleryDetails()
    @Environment(\.displayScale) private var displayScale
    @State private var scrollAnchor: String?
    @State private var authorization: PHAuthorizationStatus?
    @State private var albums: [PhotoAlbum] = []
    @State private var album: String?
    @State private var kind: String?
    @State private var unbacked = false
    @StateObject private var selection = LocalGallerySelection<LocalMedia>(id: { $0.id })
    @State private var entryGeneration = 0
    @State private var previewGeneration = 0
    @State private var preview: LocalMedia?
    @State private var videoPreview: LocalMedia?
    @AppStorage("gallery_grid_columns") private var gridColumns = 3
    @State private var pinchStartColumns: Int?
    @GestureState private var isPinching = false
    private var displayedColumns: Int { min(8, max(1, gridColumns)) }
    @State private var busy = false
    @State private var isVisible = false
    @State private var loadGeneration = 0
    @State private var catalogTask: Task<[PhotoAlbum]?, Error>?
    @State private var loadedQuery: LocalGalleryQuery?
    @State private var message = ""
    @StateObject private var photoChanges = LocalPhotoLibraryChanges()
    @State private var queuedRefresh = false
    @State private var queuedScan = false
    private var hasFilters: Bool { album != nil || kind != nil || unbacked }
    private var needsLogin: Bool { !coordinator.isLoggedIn }
    var body: some View {
        // Match each rendered section's offsets to the same backing snapshot.
        let directory = self.directory
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                HStack(alignment: .firstTextBaseline, spacing: 8) {
                    Text("共 \(directory.entries.count) 项")
                        .font(.subheadline.weight(.medium))
                        .accessibilityIdentifier("gallery.loaded-count")
                    if selection.active {
                        Text("已选 \(selection.values.count) 项").font(.caption).foregroundStyle(.secondary)
                            .accessibilityIdentifier("gallery.selected-count")
                    }
                    Spacer(minLength: 8)
                    if hasFilters { Button("清除筛选") { clearFilters() }.font(.subheadline) }
                }
                if !message.isEmpty { Text(message).font(.footnote).foregroundStyle(.red) }
                if busy && directory.entries.isEmpty {
                    ProgressView().frame(maxWidth: .infinity).accessibilityIdentifier("gallery.loading")
                }
                if directory.entries.isEmpty && !busy {
                    GalleryEmptyState(title: hasFilters ? "没有符合条件的照片" : "这里还没有照片",
                        message: hasFilters ? "清除筛选后查看全部可访问的媒体。" : "允许访问选定照片或全部照片后，在这里浏览和备份。",
                        icon: "photo.on.rectangle")
                    if hasFilters {
                        Button("清除筛选") { clearFilters() }.buttonStyle(.borderedProminent).frame(maxWidth: .infinity)
                    } else {
                        Text("请在“设置 → 照片权限设置”中授权访问照片。")
                            .font(.footnote).foregroundStyle(.secondary).frame(maxWidth: .infinity)
                    }
                }
                LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 3), count: displayedColumns),
                    alignment: .leading, spacing: 3) {
                    ForEach(directory.sections) { section in
                        let day = section.id
                        let entries = directory.entries(in: section)
                        Section {
                            ForEach(entries) { entry in localTile(entry).id(entry.id) }
                        } header: {
                            HStack {
                                Text(UTCDate.dayLabel(day)).font(.subheadline.bold())
                                    .accessibilityAddTraits(.isHeader)
                                    .accessibilityIdentifier("gallery.date.\(Int(day.timeIntervalSince1970))")
                                Spacer()
                                if selection.active {
                                    let allSelected = entries.allSatisfy { selection.values[$0.id] != nil }
                                    Button(allSelected ? "取消全选" : "全选") {
                                        Task { await selectScope(day: day, deselect: allSelected) }
                                    }.disabled(busy)
                                        .accessibilityLabel(allSelected ? "取消此日期的全选" : "选择此日期的全部照片")
                                        .accessibilityIdentifier("gallery.select-day.\(Int(day.timeIntervalSince1970))")
                                }
                            }.padding(.vertical, 10).background(Color(uiColor: .systemBackground))
                                .accessibilityElement(children: .contain)
                                .accessibilityIdentifier("gallery.section.\(Int(day.timeIntervalSince1970))")
                        }
                    }
                }
                .scrollTargetLayout()
                .accessibilityIdentifier("gallery.grid")
            }.padding(.horizontal, 16).padding(.top, 64).padding(.bottom, 12)
        }
        .scrollPosition(id: $scrollAnchor, anchor: .top)
        .accessibilityIdentifier("gallery.scroll")
        .simultaneousGesture(MagnifyGesture(minimumScaleDelta: 0.02)
            .updating($isPinching) { _, active, _ in active = true }
            .onChanged { value in updateGridScale(value.magnification) }
            .onEnded { _ in pinchStartColumns = nil })
        .onChange(of: isPinching) { _, active in
            if !active { pinchStartColumns = nil }
        }
        .overlay(alignment: .top) {
            galleryToolbar.padding(.horizontal, 16).padding(.vertical, 8)
        }
        .scrollEdgeEffectHidden(true, for: .all)
        .task(id: coordinator.profile) {
            isVisible = true
            let firstLoad = loadedQuery?.profile != coordinator.profile
            if firstLoad { resetSelection() }
            if PHPhotoLibrary.authorizationStatus(for: .readWrite) == .notDetermined {
                _ = await PHPhotoLibrary.requestAuthorization(for: .readWrite)
            }
            authorization = PHPhotoLibrary.authorizationStatus(for: .readWrite)
            await load(scan: firstLoad)
        }
        .onChange(of: photoChanges.revision) { _, _ in Task { await load() } }
        .onChange(of: scenePhase) { _, phase in
            if phase == .active {
                let status = PHPhotoLibrary.authorizationStatus(for: .readWrite)
                let changed = status != authorization || status == .limited
                authorization = status
                Task { await load(scan: changed) }
            }
        }
        .onDisappear {
            isVisible = false; loadGeneration += 1
            if catalogTask != nil { photoChanges.requireFullScan() }
            catalogTask?.cancel(); catalogTask = nil
            busy = false; queuedRefresh = false; queuedScan = false
            entryGeneration += 1; selection.invalidate(); details.stop()
        }
        .onChange(of: album) { _, _ in filtersChanged() }
        .onChange(of: kind) { _, _ in filtersChanged() }
        .onChange(of: unbacked) { _, _ in filtersChanged() }
        .fullScreenCover(item: Binding(get: { preview }, set: { setPreview($0) })) { row in
            ZStack {
                Color.black.ignoresSafeArea().onTapGesture { setPreview(nil) }
                PhotoKitImage(id: row.id, preview: true, onTap: { setPreview(nil) })
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .accessibilityLabel("照片预览")
                    .accessibilityAction(named: "关闭照片") { setPreview(nil) }
                    .contextMenu {
                        Button(selection.values[row.id] == nil ? "选择备份" : "取消选择") { selection.active = true; toggle(row); setPreview(nil) }
                        Button(row.excluded ? "恢复自动备份" : "不再自动备份此项目") {
                            do { try coordinator.store().gallery(["op": "exclude", "source_id": row.id, "excluded": !row.excluded]); setPreview(nil); Task { await load() } }
                            catch { message = error.localizedDescription }
                        }
                    }
            }
            .accessibilityIdentifier("gallery.preview")
            .statusBarHidden()
            .persistentSystemOverlays(.hidden)
        }
        .fullScreenCover(item: Binding(get: { videoPreview }, set: { setVideoPreview($0) })) { row in
            PhotoKitVideo(id: row.id, onClose: { setVideoPreview(nil) },
                backupSelected: selection.values[row.id] != nil, onBackup: { selection.active = true; toggle(row) })
                .statusBarHidden()
                .persistentSystemOverlays(.hidden)
        }
    }
    private var galleryToolbar: some View {
        HStack(spacing: 8) {
            Menu {
                Picker("相册", selection: $album) {
                    Text("全部相册").tag(Optional<String>.none)
                    ForEach(albums) { Text($0.name).tag(Optional($0.id)) }
                }
                Picker("类型", selection: $kind) {
                    Text("照片和视频").tag(Optional<String>.none)
                    Text("照片").tag(Optional("photo")); Text("视频").tag(Optional("video"))
                }
                Toggle("仅未备份 / 待确认", isOn: $unbacked)
            } label: { Text("筛选") }
                .disabled(busy).accessibilityIdentifier("gallery.filter")
            Spacer(minLength: 0)
            Button(action: submitBackup) { Text("备份") }
                .disabled(busy).accessibilityIdentifier("gallery.backup")
            if selection.active {
                Button { Task { await selectScope() } } label: { Text("全选") }
                    .disabled(busy).accessibilityIdentifier("gallery.select-all")
                Button { resetSelection() } label: { Text("取消") }
                    .accessibilityIdentifier("gallery.cancel-selection")
            } else {
                Button { selection.active = true } label: { Text("选择") }
                    .accessibilityIdentifier("gallery.select")
            }
        }.buttonStyle(.glass).controlSize(.regular)
    }
    private func setVideoPreview(_ row: LocalMedia?) {
        if row == nil { previewGeneration += 1 }
        videoPreview = row
    }
    private func setPreview(_ row: LocalMedia?) {
        if row == nil { previewGeneration += 1 }
        var transaction = Transaction()
        transaction.disablesAnimations = true
        withTransaction(transaction) { preview = row }
    }
    private func submitBackup() {
        if needsLogin { onLogin(); return }
        if selection.values.isEmpty { selection.active = true; return }
        let descriptors = selection.values.values.map(\.descriptor)
        resetSelection(); onSubmitted()
        Task { await coordinator.enqueueLocal(descriptors) }
    }
    private func updateGridScale(_ scale: CGFloat) {
        if pinchStartColumns == nil { pinchStartColumns = displayedColumns }
        guard let startingColumns = pinchStartColumns else { return }
        let columns = min(8, max(1, Int((CGFloat(startingColumns) / max(0.05, scale)).rounded())))
        if columns != gridColumns {
            withAnimation(.easeOut(duration: 0.12)) { gridColumns = columns }
        }
    }
    private func localTile(_ entry: LocalGalleryEntry) -> some View {
        let row = details.rows[entry.id]
        return Color.clear.aspectRatio(1, contentMode: .fit)
            .overlay {
                GeometryReader { proxy in
                    let pixels = PhotoKitThumbnails.size(proxy.size.width * displayScale)
                    PhotoKitImage(id: entry.id, preview: false, thumbnailSize: pixels, modified: entry.modified)
                        .frame(width: proxy.size.width, height: proxy.size.height).clipped()
                        .contentShape(Rectangle()).onTapGesture { openEntry(entry) }
                        .onLongPressGesture {
                            if selection.values[entry.id] == nil { openEntry(entry, select: true) } else { selection.active = true }
                        }
                        .onAppear { if let store = try? coordinator.store() { details.show(entry.id, directory: directory, store: store, pixels: pixels) } }
                        .onDisappear { if let store = try? coordinator.store() { details.hide(entry.id, directory: directory, store: store) } }
                        .onChange(of: pixels) { _, size in
                            if let store = try? coordinator.store() { details.show(entry.id, directory: directory, store: store, pixels: size) }
                        }
                }
            }
            .clipShape(AppShapes.photo)
            .overlay(alignment: .bottomLeading) {
                if entry.kind == "video" {
                    Image(systemName: "video.fill").font(.caption).foregroundStyle(.white)
                        .padding(6).background(.black.opacity(0.55), in: Capsule()).padding(5)
                }
            }
            .overlay(alignment: .bottomTrailing) {
                if let row, let symbol = row.statusSymbol {
                    Image(systemName: symbol).font(.caption).foregroundStyle(.white)
                        .padding(6).background(.black.opacity(0.55), in: Circle()).padding(5).accessibilityLabel(row.status)
                }
            }
            .overlay(alignment: .topLeading) {
                if row?.excluded == true {
                    Image(systemName: "slash.circle.fill").font(.caption).foregroundStyle(.white)
                        .padding(6).background(.black.opacity(0.55), in: Circle()).padding(5).accessibilityLabel("自动备份已排除")
                }
            }
            .overlay(alignment: .topTrailing) {
                if selection.active {
                    GeometryReader { proxy in
                        GallerySelectionButton(selected: selection.values[entry.id] != nil, name: entry.name,
                            action: { openEntry(entry, select: true) }, size: min(44, max(24, proxy.size.width * 0.8)))
                            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topTrailing)
                    }
                }
            }
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("media.tile.\(entry.name)")
    }
    private func openEntry(_ entry: LocalGalleryEntry, select: Bool? = nil) {
        let selecting = select ?? selection.active
        // Preview taps supersede one another; independent selection taps do not.
        if !selecting { previewGeneration += 1 }
        if selecting { selection.invalidate() }
        let previewRequest = previewGeneration
        let identity = coordinator.profile
        let generation = entryGeneration
        let query = LocalGalleryQuery(profile: identity, album: album, kind: kind, unbacked: unbacked)
        Task {
            do {
                let row = try await details.resolve(entry, store: coordinator.store())
                guard generation == entryGeneration,
                    query == LocalGalleryQuery(profile: coordinator.profile, album: album, kind: kind, unbacked: unbacked) else { return }
                if selecting { selection.active = true; toggle(row) }
                else {
                    guard previewRequest == previewGeneration, !selection.active else { return }
                    if row.kind == "video" { setVideoPreview(row) }
                    else { setPreview(row) }
                }
            } catch {
                guard generation == entryGeneration,
                    query == LocalGalleryQuery(profile: coordinator.profile, album: album, kind: kind, unbacked: unbacked),
                    selecting || (previewRequest == previewGeneration && !selection.active) else { return }
                message = error.localizedDescription
            }
        }
    }
    private func resetSelection() {
        previewGeneration += 1
        entryGeneration += 1
        selection.reset()
    }
    private func toggle(_ row: LocalMedia) {
        selection.toggle(row)
    }
    private func clearFilters() {
        album = nil; kind = nil; unbacked = false
    }
    private func filtersChanged() {
        entryGeneration += 1
        selection.invalidate()
        Task { await load() }
    }
    @MainActor private func finishLoad(generation: Int, profile: String) {
        guard isVisible, generation == loadGeneration, profile == coordinator.profile else { return }
        busy = false; catalogTask = nil
        if queuedRefresh {
            let scan = queuedScan
            queuedRefresh = false; queuedScan = false
            Task {
                guard isVisible, generation == loadGeneration, profile == coordinator.profile else { return }
                await load(scan: scan)
            }
        }
    }
    @MainActor private func load(scan: Bool = false) async {
        guard isVisible, !Task.isCancelled else { return }
        guard !busy else { queuedRefresh = true; queuedScan = queuedScan || scan; return }
        let query = LocalGalleryQuery(profile: coordinator.profile, album: album, kind: kind, unbacked: unbacked)
        busy = true
        let generation = loadGeneration
        defer { finishLoad(generation: generation, profile: query.profile) }
        func alive() -> Bool { isVisible && generation == loadGeneration && query.profile == coordinator.profile && !Task.isCancelled }
        let status = PHPhotoLibrary.authorizationStatus(for: .readWrite)
        guard status == .authorized || status == .limited else {
            directory = LocalGalleryDirectory(); details.stop(); resetSelection(); albums = []; loadedQuery = nil
            return
        }
        let startedTracking = photoChanges.ensureTracking()
        if scan || startedTracking { photoChanges.requireFullScan() }
        do {
            let store = try coordinator.store()
            func current() -> Bool { query == LocalGalleryQuery(profile: coordinator.profile, album: album, kind: kind, unbacked: unbacked) }
            func readDirectory() async throws {
                let membership = photoChanges.membership(for: query.album)
                let revision = photoChanges.revision
                let reader = Task.detached { () throws -> LocalGalleryDirectory? in
                    let memberIDs = try membership.sourceIDs()
                    for attempt in 0..<2 {
                        do {
                            return try LocalCatalog.index(store: store, kind: query.kind, unbacked: query.unbacked,
                                memberIDs: memberIDs)
                        } catch LocalCatalog.IndexError.stale {
                            if attempt == 0 { try await Task.sleep(for: .milliseconds(100)) }
                        }
                    }
                    return nil
                }
                let next = try await withTaskCancellationHandler {
                    try await reader.value
                } onCancel: { reader.cancel() }
                try Task.checkCancellation()
                guard alive() else { return }
                guard current() else { queuedRefresh = true; return }
                guard PHPhotoLibrary.authorizationStatus(for: .readWrite) == status else {
                    directory = LocalGalleryDirectory(); details.stop(); resetSelection(); loadedQuery = nil
                    queuedRefresh = true; queuedScan = true
                    return
                }
                guard (query.album == nil && status == .authorized) || revision == photoChanges.revision else {
                    queuedRefresh = true; return
                }
                guard let next else {
                    if loadedQuery != query { directory = LocalGalleryDirectory(); details.stop(); loadedQuery = nil }
                    message = "本地图库正在更新，请稍后重试"
                    return
                }
                directory = next
                if loadedQuery != query { scrollAnchor = next.entries.first?.id }
                loadedQuery = query
                details.reset(directory: next, store: store)
                message = membership.isUnavailable ? "所选相册不可访问，请重新选择" : ""
            }
            // Paint a new authorized query from disk while its catalog catches up.
            // A query already on screen can keep its directory during reconciliation.
            let readCachedDirectory = status == .authorized && loadedQuery != query
            if readCachedDirectory { try await readDirectory() }
            else if status == .limited { directory = LocalGalleryDirectory(); details.stop() }
            guard alive() else { return }
            guard current() else { queuedRefresh = true; return }
            let change = photoChanges.takeChanges()
            let full = status == .limited || change.fullScan
            let changedCatalog = full || !change.updated.isEmpty || !change.removed.isEmpty
            if changedCatalog {
                let worker = Task.detached { () throws -> [PhotoAlbum]? in
                    if full { return try LocalCatalog.scan(store: store) }
                    try LocalCatalog.patch(store: store, change: change)
                    return nil
                }
                catalogTask = worker
                let nextAlbums = try await withTaskCancellationHandler {
                    try await worker.value
                } onCancel: { worker.cancel() }
                guard alive() else { return }
                if let nextAlbums { albums = nextAlbums }
                catalogTask = nil
                if !selection.values.isEmpty {
                    let selected = Set(selection.values.keys)
                    let reader = Task.detached { try LocalCatalog.availableIDs(store: store, ids: selected) }
                    let available = try await withTaskCancellationHandler {
                        try await reader.value
                    } onCancel: { reader.cancel() }
                    guard alive() else { return }
                    selection.values = selection.values.filter { !selected.contains($0.key) || available.contains($0.key) }
                }
            }
            guard alive() else { return }
            guard current() else { queuedRefresh = true; return }
            if change.albumsChanged && !full {
                let nextAlbums = try await Task.detached { PhotoScanner().albums() }.value
                guard alive() else { return }
                albums = nextAlbums
            }
            if changedCatalog || !readCachedDirectory { try await readDirectory() }
            guard alive() else { return }
            guard current() else { queuedRefresh = true; return }
        } catch is CancellationError {
            // SwiftUI can cancel its task before onDisappear. Preserve consumed
            // changes even when that cancellation has already made alive false.
            if generation == loadGeneration, query.profile == coordinator.profile, catalogTask != nil { photoChanges.requireFullScan() }
        } catch {
            if alive() {
                if catalogTask != nil { photoChanges.requireFullScan() }
                message = error.localizedDescription
            }
        }
    }
    @MainActor private func selectScope(day: Date? = nil, deselect: Bool = false) async {
        guard selection.active, !busy else { return }
        let generation = selection.generation
        let identity = coordinator.profile
        let query = LocalGalleryQuery(profile: identity, album: album, kind: kind, unbacked: unbacked)
        let directory = self.directory
        let ids: [String]
        if let day {
            ids = directory.sections.first { $0.id == day }.map { directory.entries(in: $0).map(\.id) } ?? []
        } else {
            ids = directory.entries.map(\.id)
        }
        if deselect { for id in ids { selection.values.removeValue(forKey: id) }; return }
        busy = true
        let load = loadGeneration
        defer { finishLoad(generation: load, profile: identity) }
        do {
            let store = try coordinator.store()
            try await selection.selectScope(isCurrentQuery: {
                query == LocalGalleryQuery(profile: coordinator.profile, album: album, kind: kind, unbacked: unbacked)
            }) {
                try await Task.detached { () -> [LocalMedia] in
                    var all: [LocalMedia] = []
                    for offset in stride(from: 0, to: ids.count, by: 1000) {
                        try Task.checkCancellation()
                        all += try LocalCatalog.items(store: store, ids: Array(ids[offset..<min(ids.count, offset + 1000)]))
                    }
                    return all
                }.value
            }
        } catch is CancellationError {
        } catch {
            if selection.active, generation == selection.generation,
                query == LocalGalleryQuery(profile: coordinator.profile, album: album, kind: kind, unbacked: unbacked) {
                message = error.localizedDescription
            }
        }
    }

}
