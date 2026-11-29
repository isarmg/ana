import SwiftUI
import UIKit

struct PhotoViewerScreen: View {
    let initial: RemoteAsset
    let onClose: () -> Void
    @EnvironmentObject private var coordinator: BackupCoordinator
    @State private var selected: UUID?
    @State private var confirmingRestore = false
    @State private var addingTag = false
    @State private var tagError: String?
    @State private var confirmingDelete = false
    private var current: RemoteAsset? { coordinator.remoteAssets.first { $0.id == (selected ?? initial.id) } }
    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea().onTapGesture(perform: onClose)
            TabView(selection: $selected) {
                ForEach(coordinator.remoteAssets) { asset in
                    Group {
                        if asset.mediaKind == "video", let library = coordinator.library, let primary = asset.primary {
                            ZStack(alignment: .top) {
                                CloudVideo(library: library, resource: primary, active: (selected ?? initial.id) == asset.id)
                                HStack {
                                    Button("关闭", action: onClose)
                                    Spacer()
                                    Menu { assetActions(asset) } label: { Image(systemName: "ellipsis.circle") }
                                        .accessibilityLabel("视频操作")
                                }
                                .foregroundStyle(.white).padding()
                            }
                        } else {
                            CloudImage(asset: asset, library: coordinator.library, profile: coordinator.profile,
                                preview: true, onTap: onClose)
                                .accessibilityLabel("照片预览")
                                .accessibilityAction(named: "关闭照片", onClose)
                                .contextMenu { assetActions(asset) }
                        }
                    }
                    .tag(Optional(asset.id))
                }
            }
            .tabViewStyle(.page(indexDisplayMode: .never))
        }
        .accessibilityIdentifier("cloud.preview")
        .statusBarHidden()
        .persistentSystemOverlays(.hidden)
        .alert("仅保存主资源到手机？", isPresented: $confirmingRestore) {
            Button("保存主资源") { if let asset = current { coordinator.enqueueDownloads([asset]) } }
            Button("取消", role: .cancel) { }
        } message: { Text("只保存主要照片或视频；Live Photo 伴随视频、RAW 配对和其他附属原件不会恢复为完整资产。") }
        .alert("添加标签", isPresented: $addingTag) {
            TextField("标签名称", text: $coordinator.newTagName)
            Button("取消", role: .cancel) {}
            Button("添加") { if let asset = current { Task {
                if await coordinator.addTag(asset) { onClose() }
                else { tagError = coordinator.status }
            } } }
                .disabled(coordinator.newTagName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
        }
        .alert("添加标签失败", isPresented: Binding(get: { tagError != nil }, set: { if !$0 { tagError = nil } })) {
            Button("重试") { tagError = nil; addingTag = true }
            Button("取消", role: .cancel) { tagError = nil }
        } message: { Text(tagError ?? "") }
        .confirmationDialog("永久删除照片？", isPresented: $confirmingDelete, titleVisibility: .visible) {
            Button("永久删除", role: .destructive) {
                if let asset = current { Task { await coordinator.deletePermanently(asset); onClose() } }
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("此操作无法撤销。服务器可能在后台继续回收未引用的文件。")
        }.onAppear { selected = initial.id }
    }
    @ViewBuilder private func assetActions(_ asset: RemoteAsset) -> some View {
        Button("保存到手机") { confirmingRestore = true }
        if let place = asset.captureLocation {
            Button("拍摄地点 \(place.label(precision: 4))") { place.openInMaps() }
        }
        Button(asset.favorite ? "取消收藏" : "收藏") { Task { await coordinator.toggleFavorite(asset); onClose() } }
        Button(asset.archived ? "取消归档" : "归档") { Task { await coordinator.toggleArchived(asset); onClose() } }
        Button(asset.tagNames.count < RemoteAsset.maximumTags ? "添加标签" : "标签已达上限（16个）") {
            coordinator.newTagName = ""; addingTag = true
        }.disabled(asset.tagNames.count >= RemoteAsset.maximumTags)
        ForEach(asset.tagNames, id: \.self) { name in
            Button("移除标签：\(name)") { Task { await coordinator.removeTag(name, from: asset); onClose() } }
        }
        Button(asset.isTrashed ? "恢复照片" : "移入回收站") { Task { await coordinator.toggleTrash(asset); onClose() } }
        if asset.isTrashed { Button("永久删除", role: .destructive) { confirmingDelete = true } }
    }
}
