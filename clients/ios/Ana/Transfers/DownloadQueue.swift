import Foundation

struct DownloadTransfer: Identifiable {
    enum Outcome: Equatable {
        case saved, failed(String)

        var label: String {
            switch self {
            case .saved: "已保存到手机"
            case .failed(let reason): "下载失败：\(reason)"
            }
        }
    }

    enum State: Equatable {
        case waiting, downloading, finished(Outcome)
    }

    let id = UUID()
    let asset: RemoteAsset
    let name: String
    let total: Int64
    fileprivate(set) var bytes: Int64 = 0
    fileprivate(set) var state = State.waiting

    init(asset: RemoteAsset) {
        self.asset = asset
        let primary = asset.primary
        name = primary?.filename ?? "媒体"
        total = Int64(clamping: primary?.contentSize ?? 0)
    }

    var isCompleted: Bool { state == .finished(.saved) }

    var phase: String {
        switch state {
        case .waiting: "等待下载"
        case .downloading: "正在下载"
        case .finished(let outcome): outcome.label
        }
    }
}

struct DownloadQueue {
    private(set) var transfers: [DownloadTransfer] = []
    private var waitingCount = 0
    private var outstandingAssetIDs = Set<UUID>()

    // Waiting rows form a suffix. Its predecessor is either active or history.
    private var waitingStart: Int { transfers.count - waitingCount }
    private var activeIndex: Int? {
        let candidate = waitingStart - 1
        guard transfers.indices.contains(candidate), transfers[candidate].state == .downloading else { return nil }
        return candidate
    }

    @discardableResult
    mutating func enqueue(_ assets: [RemoteAsset]) -> Int {
        let accepted = assets.filter { outstandingAssetIDs.insert($0.id).inserted }
        guard !accepted.isEmpty else { return 0 }
        let acceptedIDs = Set(accepted.map(\.id))
        transfers.removeAll { row in
            guard acceptedIDs.contains(row.asset.id) else { return false }
            if case .finished(.failed) = row.state { return true }
            return false
        }
        transfers.append(contentsOf: accepted.map { DownloadTransfer(asset: $0) })
        waitingCount += accepted.count
        return accepted.count
    }

    mutating func startNext() -> DownloadTransfer? {
        guard waitingCount > 0, activeIndex == nil else { return nil }
        let index = waitingStart
        transfers[index].state = .downloading
        waitingCount -= 1
        return transfers[index]
    }

    mutating func recordProgress(for id: UUID, received: Int64) -> Int64 {
        guard let index = activeIndex, transfers[index].id == id, received > transfers[index].bytes else { return 0 }
        let delta = received - transfers[index].bytes
        transfers[index].bytes = received
        return delta
    }

    mutating func finish(_ id: UUID, with outcome: DownloadTransfer.Outcome) {
        guard let index = activeIndex, transfers[index].id == id else { return }
        transfers[index].state = .finished(outcome)
        if outcome == .saved { transfers[index].bytes = transfers[index].total }
        outstandingAssetIDs.remove(transfers[index].asset.id)
    }

    mutating func failOutstanding(_ reason: String) {
        let start = activeIndex ?? waitingStart
        for index in start..<transfers.count { transfers[index].state = .finished(.failed(reason)) }
        waitingCount = 0
        outstandingAssetIDs.removeAll()
    }

    mutating func clearCompleted() {
        transfers.removeAll { $0.isCompleted }
    }
}
