import SwiftUI
import UIKit

private struct RemoteGalleryGroup: Identifiable {
    let id: String
    let title: String
    var location: CaptureLocation? = nil
    let assets: [RemoteAsset]
}

struct CloudGalleryScreen: View {
    let isActive: Bool
    @EnvironmentObject private var coordinator: BackupCoordinator
    @Environment(\.scenePhase) private var scenePhase
    @State private var preview: RemoteAsset?
    @State private var selectedAssetIds = Set<UUID>()
    @State private var isSelecting = false
    @State private var selectionTask: Task<Void, Never>?
    @State private var selectionGeneration = 0
    @State private var restoreSelection: [RemoteAsset] = []
    @State private var showDateRange = false
    @State private var dateRangeError = ""
    @State private var showDuplicates = false
    @State private var startDate = Date().addingTimeInterval(-30 * 86400)
    @State private var endDate = Date().addingTimeInterval(86400)
    @AppStorage("gallery_grid_columns") private var gridColumns = 3
    @AppStorage("gallery_timeline_by_day") private var timelineByDay = false
    @State private var pinchStartColumns: Int?
    @GestureState private var isPinching = false
    private var displayedColumns: Int { min(8, max(1, gridColumns)) }
    private var selectingAll: Bool { selectionTask != nil }
    private var query: CloudGalleryQuery { coordinator.cloudGalleryQuery }
    private var mode: PhotoDiscovery { query.discovery }
    private func captureDate(_ asset: RemoteAsset) -> Date? {
        UTCDate.cloudCaptureDate(asset.sourceCreatedAtMs)
    }
    private func groupKey(_ asset: RemoteAsset) -> String {
        if mode == .places { return asset.captureLocation?.label() ?? "" }
        let component: Calendar.Component = mode == .timeline && timelineByDay ? .day : .month
        guard let date = captureDate(asset) else { return "unknown-capture-time" }
        let start = UTCDate.calendar.dateInterval(of: component, for: date)?.start ?? .distantPast
        return String(Int(start.timeIntervalSince1970))
    }
    private var galleryGroups: [RemoteGalleryGroup] {
        let groups = Dictionary(grouping: coordinator.remoteAssets, by: groupKey)
        return groups.compactMap { key, assets -> RemoteGalleryGroup? in
            guard !key.isEmpty, let first = assets.first else { return nil }
            if mode == .places {
                return RemoteGalleryGroup(id: key, title: key, location: first.captureLocation, assets: assets)
            }
            guard let date = captureDate(first) else {
                return RemoteGalleryGroup(id: key, title: "拍摄时间未知", assets: assets)
            }
            let label = mode == .timeline && timelineByDay ? UTCDate.dayLabel(date) : UTCDate.monthLabel(date)
            return RemoteGalleryGroup(id: key, title: mode == .memories ? "\(label) · 往年本月" : label, assets: assets)
        }.sorted { first, second in
            (first.assets[0].sourceCreatedAtMs, first.id) > (second.assets[0].sourceCreatedAtMs, second.id)
        }
    }
    private var canRefreshSynchronizedGallery: Bool {
        isActive && scenePhase == .active && preview == nil && !isSelecting && !coordinator.libraryLoading
    }
    private var hasFilters: Bool {
        coordinator.favoritesOnly || coordinator.selectedRemoteAlbum != nil || coordinator.cloudFilters != CloudFilters()
    }
    private var emptyTitle: String {
        if coordinator.libraryError != nil { return "云端图库加载失败" }
        if coordinator.showingTrash { return "回收站为空" }
        if hasFilters { return "没有符合条件的照片" }
        switch mode {
        case .timeline: return "云端还没有照片"
        case .memories: return "往年这个月没有备份的照片或视频"
        case .places: return "云端媒体还没有拍摄地点"
        }
    }
    private var emptyMessage: String {
        if let error = coordinator.libraryError { return error }
        if coordinator.showingTrash { return "已移入回收站的媒体会显示在这里。" }
        if hasFilters { return "清除筛选后查看全部云端媒体。" }
        switch mode {
        case .timeline: return "从本地图库选择照片，开始备份。"
        case .memories: return "这里会按年份展示往年本月拍摄的媒体。"
        case .places: return "包含拍摄坐标的新备份会显示在这里。"
        }
    }
    private var discoveryPicker: some View {
        Picker("浏览云端图库", selection: $coordinator.galleryDiscovery) {
            ForEach(PhotoDiscovery.allCases, id: \.self) { page in Text(page.rawValue).tag(page) }
        }
        .pickerStyle(.segmented)
        .disabled(selectingAll)
        .accessibilityIdentifier("cloud.mode")
    }
    private var selectionGroupLabel: String {
        if mode == .places { return "选择此地点的全部照片" }
        if mode == .timeline && timelineByDay { return "选择此日期的全部照片" }
        return "选择此月份的全部照片"
    }
    private var galleryGrid: some View {
        LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 3), count: displayedColumns),
            alignment: .leading, spacing: 3) {
            ForEach(galleryGroups) { group in
                Section {
                    ForEach(group.assets) { asset in cloudTile(asset) }
                } header: {
                    HStack {
                        Text(group.title)
                            .font(.subheadline.bold())
                            .accessibilityIdentifier("cloud.date.\(group.id)")
                        Spacer()
                        if isSelecting {
                            Button("全选") { selectAll(group: group.id) }
                                .disabled(selectingAll)
                                .accessibilityLabel(selectionGroupLabel)
                        } else if let place = group.location {
                            Button("地图") { place.openInMaps() }
                        }
                    }.padding(.vertical, 10).background(Color(uiColor: .systemBackground))
                }
            }
        }
        .accessibilityIdentifier("cloud.grid")
    }
    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                if coordinator.showingTrash { Label("回收站", systemImage: "trash").font(.headline) }
                else { discoveryPicker }
                HStack(alignment: .firstTextBaseline) {
                    Text("已载入 \(coordinator.remoteAssets.count) 项\(coordinator.nextCursor == nil ? "" : "，可继续加载")")
                        .font(.subheadline.weight(.medium))
                    Spacer()
                    if coordinator.status.hasPrefix("已加入下载") {
                        Text(coordinator.status).font(.caption).foregroundStyle(.secondary)
                    }
                    if hasFilters { Button("清除筛选") { clearFilters() }.font(.subheadline) }
                }
                if !coordinator.status.isEmpty && !coordinator.status.hasPrefix("已加载 ") &&
                    !coordinator.status.hasPrefix("已加入下载") &&
                    !coordinator.status.hasPrefix("已保存") && !coordinator.status.hasPrefix("下载完成：") &&
                    (coordinator.libraryError == nil || !coordinator.remoteAssets.isEmpty) {
                    Text(coordinator.status).font(.caption).foregroundStyle(.secondary)
                }
                if coordinator.libraryLoading { ProgressView().frame(maxWidth: .infinity) }
                if coordinator.remoteAssets.isEmpty && !coordinator.libraryLoading {
                    GalleryEmptyState(title: emptyTitle, message: emptyMessage,
                        icon: coordinator.libraryError == nil && coordinator.showingTrash ? "trash" : "cloud")
                    if coordinator.libraryError != nil || coordinator.showingTrash || hasFilters {
                        Button(coordinator.libraryError != nil ? "重试" : coordinator.showingTrash ? "返回全部照片" : "清除筛选") {
                            if coordinator.libraryError != nil { Task { await coordinator.refreshLibrary() } }
                            else { clearFilters(returnFromTrash: coordinator.showingTrash) }
                        }.buttonStyle(.borderedProminent).frame(maxWidth: .infinity)
                    }
                }
                galleryGrid
                if coordinator.nextCursor != nil {
                    Button("加载更多") {
                        let scope = coordinator.cloudGalleryPageScope
                        Task { await coordinator.loadLibraryPage(in: scope) }
                    }
                    .disabled(coordinator.libraryLoading || selectingAll).frame(maxWidth: .infinity)
                    .accessibilityIdentifier("cloud.load-more")
                }
            }.padding(.horizontal, 16).padding(.top, 64).padding(.bottom, 12)
        }
        .accessibilityIdentifier("cloud.scroll")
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
        .safeAreaInset(edge: .bottom, spacing: 0) {
            if isSelecting {
                HStack {
                    Text("已选 \(selectedAssetIds.count) 项").font(.subheadline.bold())
                    Spacer()
                    if !selectedAssetIds.isEmpty {
                        Button("清空选择") { resetSelection(ending: false) }.font(.subheadline)
                    }
                }.padding(.horizontal, 16).padding(.vertical, 12)
            }
        }
        .refreshable { resetSelection(); await coordinator.refreshLibrary() }
        .sheet(isPresented: $showDuplicates) {
            NavigationStack {
                List {
                    if coordinator.duplicateGroups.isEmpty && !coordinator.libraryLoading {
                        Text("没有检测到内容相同的媒体。")
                    }
                    ForEach(Array(coordinator.duplicateGroups.enumerated()), id: \.element.id) { index, group in
                        Section("第 \(index + 1) 组 · \(group.assets.count) 项 · \(group.contentSize) 字节") {
                            ForEach(group.assets) { asset in
                                Text(asset.primary?.filename ?? asset.sourceAssetId)
                            }
                        }
                    }
                }
                .navigationTitle("重复项")
                .toolbar { ToolbarItem(placement: .confirmationAction) { Button("完成") { showDuplicates = false } } }
            }
        }
        .task(id: isActive ? coordinator.gallerySyncIdentity.generation : nil) {
            resetSelection()
            guard isActive else { return }
            if coordinator.remoteAssets.isEmpty && !coordinator.libraryLoading { await coordinator.refreshLibrary() }
            while !Task.isCancelled {
                if isActive && scenePhase == .active && preview == nil && !isSelecting { await coordinator.synchronizeGallery() }
                do { try await Task.sleep(for: .seconds(30)) } catch { break }
            }
        }
        .onChange(of: canRefreshSynchronizedGallery && coordinator.galleryRefreshPending, initial: true) { _, ready in
            // An unstructured UI action survives its own pending/loading state changes.
            if ready { Task {
                await coordinator.refreshSynchronizedGallery(when: canRefreshSynchronizedGallery) {
                    await coordinator.refreshLibrary(preservingLoadedDepth: true)
                }
            } }
        }
        .onChange(of: query) { old, new in
            resetSelection(ending: old.discovery != new.discovery || old.trash != new.trash)
            Task { await coordinator.refreshLibrary() }
        }
        .alert("仅保存主资源到手机？", isPresented: Binding(get: { !restoreSelection.isEmpty }, set: { if !$0 { restoreSelection = [] } })) {
            Button("保存主资源") { let values = restoreSelection; restoreSelection = []; coordinator.enqueueDownloads(values); resetSelection() }
            Button("取消", role: .cancel) { restoreSelection = [] }
        } message: {
            Text("每项只保存主要照片或视频；Live Photo 伴随视频、RAW 配对和其他附属原件不会恢复为完整资产。")
        }
        .onChange(of: scenePhase) { _, phase in
            if isActive && phase == .active && preview == nil && !isSelecting { Task { await coordinator.synchronizeGallery() } }
        }
        .fullScreenCover(item: Binding(get: { preview }, set: { setPreview($0) })) { asset in
            PhotoViewerScreen(initial: asset, onClose: { setPreview(nil) }).environmentObject(coordinator)
        }
        .onChange(of: coordinator.gallerySyncIdentity.generation) { _, _ in resetSelection(); setPreview(nil) }
        .onDisappear { resetSelection() }
    }
    private var galleryToolbar: some View {
        HStack(spacing: 8) {
            Menu { filterControls } label: { Text("筛选") }
                .disabled(selectingAll)
                .accessibilityIdentifier("cloud.filter")
                .popover(isPresented: $showDateRange, arrowEdge: .top) {
                    dateRangeControls.presentationCompactAdaptation(.popover)
                }
            Spacer(minLength: 0)
            Button(action: downloadSelection) { Text("下载") }
                .disabled(selectingAll || coordinator.remoteAssets.isEmpty || (isSelecting && selectedAssetIds.isEmpty))
                .accessibilityIdentifier("cloud.download")
            if isSelecting {
                Button { selectAll() } label: { Text("全选") }
                    .disabled(selectingAll).accessibilityIdentifier("cloud.select-all")
                Button { resetSelection() } label: { Text("取消") }
                    .accessibilityIdentifier("cloud.cancel-selection")
            } else {
                Menu {
                    if mode == .timeline && !coordinator.showingTrash {
                        Button(timelineByDay ? "时间线按月" : "时间线按天") { timelineByDay.toggle() }
                    }
                    Button(coordinator.showingTrash ? "返回全部照片" : "打开回收站") {
                        coordinator.showingTrash.toggle()
                    }
                    Button("查看重复项") {
                        showDuplicates = true
                        Task { await coordinator.loadDuplicateGroups() }
                    }
                } label: { Text("更多") }
                    .accessibilityLabel("图库选项").accessibilityIdentifier("cloud.options")
                Button { isSelecting = true } label: { Text("选择") }
                    .disabled(coordinator.remoteAssets.isEmpty).accessibilityIdentifier("cloud.select")
            }
        }.buttonStyle(.glass).controlSize(.regular)
    }
    private func cloudTile(_ asset: RemoteAsset) -> some View {
        Color.clear.aspectRatio(1, contentMode: .fit).overlay {
            GeometryReader { proxy in
                CloudImage(asset: asset, library: coordinator.library, profile: coordinator.profile, preview: false)
                    .frame(width: proxy.size.width, height: proxy.size.height).clipped()
                    .contentShape(Rectangle()).onTapGesture { openOrSelect(asset) }
                    .onLongPressGesture {
                        isSelecting = true
                        if !selectedAssetIds.contains(asset.id) { toggleSelection(asset) }
                    }
            }
        }
        .clipShape(AppShapes.photo)
        .overlay(alignment: .bottomLeading) {
            if asset.mediaKind == "video" {
                Image(systemName: "video.fill").font(.caption).foregroundStyle(.white)
                    .padding(6).background(.black.opacity(0.55), in: Capsule()).padding(5)
            }
        }
        .overlay(alignment: .topTrailing) {
            if isSelecting {
                GeometryReader { proxy in
                    GallerySelectionButton(selected: selectedAssetIds.contains(asset.id), name: asset.primary?.filename ?? "媒体",
                        action: { toggleSelection(asset) }, size: min(44, max(24, proxy.size.width * 0.8)),
                        accessibilityID: "cloud.select.\(asset.id)")
                        .disabled(selectingAll)
                        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topTrailing)
                }
            }
        }
        .overlay(alignment: .topLeading) {
            if mode == .memories, let date = captureDate(asset), UTCDate.calendar.component(.day, from: date) ==
                UTCDate.calendar.component(.day, from: coordinator.galleryToday) {
                Text("往年今日").font(.caption2).foregroundStyle(.white)
                    .padding(.horizontal, 7).padding(.vertical, 3)
                    .background(.black.opacity(0.6), in: Capsule()).padding(5)
                    .allowsHitTesting(false)
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityLabel("\(asset.mediaKind == "video" ? "视频" : "照片")，\(asset.primary?.filename ?? "未命名媒体")")
        .accessibilityAddTraits(.isButton)
        .accessibilityAction { openOrSelect(asset) }
        .accessibilityIdentifier("cloud.tile.\(asset.id)")
    }
    private func openOrSelect(_ asset: RemoteAsset) {
        if isSelecting { toggleSelection(asset) } else { setPreview(asset) }
    }
    private func toggleSelection(_ asset: RemoteAsset) {
        guard !selectingAll else { return }
        if selectedAssetIds.remove(asset.id) == nil { selectedAssetIds.insert(asset.id) }
    }
    private func resetSelection(ending: Bool = true) {
        selectionGeneration += 1
        selectionTask?.cancel(); selectionTask = nil
        selectedAssetIds = []; restoreSelection = []
        if ending { isSelecting = false }
    }
    @MainActor private func selectAll(group: String? = nil) {
        guard isSelecting, !selectingAll else { return }
        let generation = selectionGeneration
        let scope = coordinator.cloudGalleryPageScope
        selectionTask = Task {
            defer { if generation == selectionGeneration { selectionTask = nil } }
            var selectedThrough = 0
            while !Task.isCancelled, generation == selectionGeneration, isSelecting,
                scope == coordinator.cloudGalleryPageScope {
                let newAssets = coordinator.remoteAssets.dropFirst(selectedThrough)
                selectedAssetIds.formUnion(newAssets.lazy.filter { group == nil || groupKey($0) == group }.map(\.id))
                selectedThrough = coordinator.remoteAssets.count
                // This joins any in-flight page and returns false at the end or on failure.
                guard await coordinator.loadLibraryPage(in: scope) else { return }
            }
        }
    }
    private func downloadSelection() {
        guard isSelecting else { isSelecting = true; return }
        let assets = coordinator.remoteAssets.filter { selectedAssetIds.contains($0.id) }
        guard !assets.isEmpty else { return }
        restoreSelection = assets
    }
    private func updateGridScale(_ scale: CGFloat) {
        if pinchStartColumns == nil { pinchStartColumns = displayedColumns }
        guard let startingColumns = pinchStartColumns else { return }
        let columns = min(8, max(1, Int((CGFloat(startingColumns) / max(0.05, scale)).rounded())))
        if columns != gridColumns {
            withAnimation(.easeOut(duration: 0.12)) { gridColumns = columns }
        }
    }
    private func setPreview(_ asset: RemoteAsset?) {
        var transaction = Transaction()
        transaction.disablesAnimations = true
        withTransaction(transaction) { preview = asset }
    }
    private func clearFilters(returnFromTrash: Bool = false) {
        resetSelection(ending: false)
        coordinator.favoritesOnly = false
        coordinator.selectedRemoteAlbum = nil
        coordinator.cloudFilters = CloudFilters()
        if returnFromTrash { coordinator.showingTrash = false }
    }
    private var filterControls: some View {
        Group {
            Picker("相册", selection: $coordinator.selectedRemoteAlbum) {
                Text("全部相册").tag(Optional<UUID>.none)
                ForEach(coordinator.remoteAlbums) { album in Text(album.name).tag(Optional(album.id)) }
            }
            Picker("类型", selection: $coordinator.cloudFilters.kind) {
                Text("照片和视频").tag(Optional<String>.none)
                Text("照片").tag(Optional("photo")); Text("视频").tag(Optional("video"))
            }
            Picker("设备", selection: $coordinator.cloudFilters.device) {
                Text("全部设备").tag(Optional<String>.none)
                ForEach(coordinator.remoteDevices) { Text($0.name).tag(Optional($0.id)) }
            }
            Picker("归档", selection: $coordinator.cloudFilters.archived) {
                Text("全部归档状态").tag(Optional<Bool>.none)
                Text("未归档").tag(Optional(false)); Text("已归档").tag(Optional(true))
            }
            Picker("标签", selection: $coordinator.cloudFilters.tag) {
                Text("全部标签").tag(Optional<String>.none)
                ForEach(coordinator.remoteTags) { tag in Text(tag.name).tag(Optional(tag.id.uuidString)) }
            }
            Toggle("仅收藏", isOn: $coordinator.favoritesOnly)
            Menu("日期") {
                Button("全部日期") {
                    var filters = coordinator.cloudFilters
                    filters.from = nil; filters.to = nil
                    coordinator.cloudFilters = filters
                }
                Button("自定日期范围…") {
                    if let from = coordinator.cloudFilters.from { startDate = Date(timeIntervalSince1970: Double(from) / 1000) }
                    if let to = coordinator.cloudFilters.to { endDate = Date(timeIntervalSince1970: Double(to) / 1000) }
                    dateRangeError = ""
                    showDateRange = true
                }
            }
        }
    }
    private var dateRangeControls: some View {
        VStack(alignment: .leading, spacing: 16) {
            Text("日期范围").font(.headline)
            DatePicker("开始日期", selection: $startDate, displayedComponents: .date)
                .datePickerStyle(.compact)
            DatePicker("结束日期（不含）", selection: $endDate, displayedComponents: .date)
                .datePickerStyle(.compact)
            if !dateRangeError.isEmpty { Text(dateRangeError).font(.footnote).foregroundStyle(.red) }
            HStack {
                Button("取消") { showDateRange = false }.buttonStyle(.glass)
                Spacer()
                Button("应用") {
                    let start = UTCDate.calendar.startOfDay(for: startDate)
                    let end = UTCDate.calendar.startOfDay(for: endDate)
                    guard start < end else { dateRangeError = "结束日期应晚于开始日期"; return }
                    var filters = coordinator.cloudFilters
                    filters.from = Int64(start.timeIntervalSince1970 * 1000)
                    filters.to = Int64(end.timeIntervalSince1970 * 1000)
                    coordinator.cloudFilters = filters
                    showDateRange = false
                }.buttonStyle(.glassProminent)
            }
        }.padding(20).frame(width: 320)
            .environment(\.calendar, UTCDate.calendar)
            .environment(\.timeZone, UTCDate.timeZone)
            .accessibilityIdentifier("cloud.date-range")
    }

}
