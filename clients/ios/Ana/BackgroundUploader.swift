import Foundation
import UIKit

private struct CreateUploadResponse: Decodable {
    let disposition: String
    let uploadId: String?
    let resourceId: String?
    let missingParts: [UInt32]
}

private struct UploadReceiptManifest: Decodable {
    let resourceId: UUID
    let assetId: UUID
    let sourceAssetId: String
    let sourceResourceId: String
    let contentSize: UInt64
    let contentBlake3: String
    let storageEncoding: StorageEncoding
}

struct LoginResponse: Decodable {
    let bearerToken: String
    let accountId: UUID
    let deviceId: UUID
}

final class BackgroundUploader: NoRedirectDelegate, URLSessionDataDelegate, @unchecked Sendable {
    private final class PartTransfer {
        let operation: UUID
        let task: URLSessionUploadTask
        let completion: CheckedContinuation<Void, Error>
        let progress: (Int64) -> Void
        var errorBody = Data()
        var lastProgressUpdate: TimeInterval = 0

        init(operation: UUID, task: URLSessionUploadTask, completion: CheckedContinuation<Void, Error>,
            progress: @escaping (Int64) -> Void) {
            self.operation = operation
            self.task = task
            self.completion = completion
            self.progress = progress
        }
    }

    private let client: RustClient
    private let serverURL: URL
    private let token: String
    private var session: URLSession!
    private let lock = NSLock()
    private var transfers: [Int: PartTransfer] = [:]

    private var cancelled = false

    func cancel() {
        lock.lock()
        guard !cancelled else {
            lock.unlock()
            return
        }
        cancelled = true
        let pending = Array(transfers.values)
        transfers.removeAll()
        lock.unlock()
        session.invalidateAndCancel()
        for transfer in pending { transfer.completion.resume(throwing: CancellationError()) }
    }

    private func checkCancellation() throws {
        try Task.checkCancellation()
        lock.lock()
        let stopped = cancelled
        lock.unlock()
        guard !stopped else { throw CancellationError() }
    }
    private let decoder: JSONDecoder = {
        let value = JSONDecoder()
        value.keyDecodingStrategy = .convertFromSnakeCase
        return value
    }()
    private let encoder: JSONEncoder = {
        let value = JSONEncoder()
        value.keyEncodingStrategy = .convertToSnakeCase
        return value
    }()

    init(client: RustClient, serverURL: URL, token: String, profile: String, wifiOnly: Bool,
        sessionConfiguration: URLSessionConfiguration? = nil) {
        self.client = client
        self.serverURL = serverURL
        self.token = token
        super.init()
        let configuration = sessionConfiguration ??
            URLSessionConfiguration.background(withIdentifier: MobileContractV1.uploadSession + "." + profile)
        if sessionConfiguration == nil { configuration.sessionSendsLaunchEvents = true }
        configuration.isDiscretionary = false
        configuration.allowsCellularAccess = !wifiOnly
        configuration.waitsForConnectivity = true
        session = URLSession(configuration: configuration, delegate: self, delegateQueue: nil)
    }

    func submit(_ job: PreparedJob, transferredBytes: @escaping (Int64) -> Void = { _ in },
        progress: @escaping (Double) -> Void = { _ in }) async throws {
        progress(0)
        try ensureActive(jobId: job.jobId)
        let request = try createUploadRequest(job)
        let (data, response) = try await SecureSession.shared.data(for: request)
        try UploadHTTPFailure.requireSuccess(response, data: data)
        let created = try decoder.decode(CreateUploadResponse.self, from: data)
        try ensureActive(jobId: job.jobId)
        if created.disposition == "complete" {
            guard let resource = created.resourceId else { throw UploadFailure.invalidResponse }
            let (manifest, response) = try await SecureSession.shared.data(for: authorized(path: "/v1/resources/\(resource)", method: "GET"))
            try UploadHTTPFailure.requireSuccess(response, data: manifest)
            try saveReceipt(job: job, data: manifest, expectedResourceId: resource)
            progress(1)
            return
        }
        guard created.disposition == "upload" else { throw UploadFailure.invalidResponse }
        guard let uploadId = created.uploadId else { throw UploadFailure.invalidResponse }
        try client.markUpload(job: job.jobId, upload: uploadId)
        let localParts = Dictionary(uniqueKeysWithValues: job.localParts.map { ($0.index, $0.path) })
        if created.missingParts.isEmpty {
            try await finish(job: job, uploadId: uploadId)
            progress(1)
            return
        }
        let missing = Set(created.missingParts)
        var confirmedBytes = job.request.parts.filter { !missing.contains($0.index) }.reduce(0.0) { $0 + Double($1.size) }
        let total = max(1, Double(job.request.contentSize))
        progress(min(0.99, confirmedBytes / total))
        for index in created.missingParts {
            guard let path = localParts[index] else { throw UploadFailure.missingPart(index) }
            try ensureActive(jobId: job.jobId)
            var partRequest = authorized(path: "/v1/uploads/\(uploadId)/parts/\(index)", method: "PUT")
            partRequest.setValue("application/octet-stream", forHTTPHeaderField: "Content-Type")
            let baseline = confirmedBytes
            var lastSent: Int64 = 0
            try await uploadPart(partRequest, file: URL(fileURLWithPath: path),
                description: "\(job.jobId)|\(uploadId)|\(index)") { sent in
                let current = max(0, sent)
                let delta = current >= lastSent ? current - lastSent : current
                lastSent = current
                transferredBytes(delta)
                progress(min(0.99, (baseline + Double(current)) / total))
            }
            try ensureActive(jobId: job.jobId)
            try client.markPart(job: job.jobId, index: index)
            confirmedBytes += Double(job.request.parts.first(where: { $0.index == index })?.size ?? 0)
        }
        try await finish(job: job, uploadId: uploadId)
        progress(1)
    }

    func uploadPart(_ request: URLRequest, file: URL, description: String, progress: @escaping (Int64) -> Void) async throws {
        let operation = UUID()
        try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (completion: CheckedContinuation<Void, Error>) in
                lock.lock()
                guard !cancelled, !Task.isCancelled else {
                    lock.unlock()
                    completion.resume(throwing: CancellationError())
                    return
                }
                let task = session.uploadTask(with: request, fromFile: file)
                task.taskDescription = description
                transfers[task.taskIdentifier] = PartTransfer(operation: operation, task: task,
                    completion: completion, progress: progress)
                task.resume()
                lock.unlock()
            }
        } onCancel: {
            self.cancelPart(operation)
        }
    }

    private func cancelPart(_ operation: UUID) {
        lock.lock()
        let transfer = transfers.first { $0.value.operation == operation }.flatMap {
            transfers.removeValue(forKey: $0.key)
        }
        lock.unlock()
        guard let transfer else { return }
        transfer.task.cancel()
        transfer.completion.resume(throwing: CancellationError())
    }

    // Reuse the prepared generation for retries, including after process restart.
    func createUploadRequest(_ job: PreparedJob) throws -> URLRequest {
        var request = authorized(path: "/v1/uploads", method: "POST")
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue(job.generationId, forHTTPHeaderField: job.uploadOperationHeader)
        request.httpBody = try encoder.encode(job.request)
        return request
    }

    private func ensureActive(jobId: String) throws {
        // Control requests use SecureSession, so invalidating the background
        // part session alone cannot stop a resumed create/complete operation.
        try checkCancellation()
        guard try client.transfer(["op": "active", "job_id": jobId]) as? Bool == true else {
            throw CancellationError()
        }
    }

    func syncAlbum(id: String, name: String, assetIds: Set<String>, replaceMembers: Bool) async throws {
        try await AlbumSyncBatch.send(id: id, name: name, assetIds: assetIds, replaceMembers: replaceMembers) { body in
            try checkCancellation()
            var request = authorized(path: "/v1/albums", method: "POST")
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            request.httpBody = body
            let (data, response) = try await SecureSession.shared.data(for: request)
            try UploadHTTPFailure.requireSuccess(response, data: data)
        }
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        guard let response = dataTask.response as? HTTPURLResponse,
            !(200..<300).contains(response.statusCode) else { return }
        lock.lock(); defer { lock.unlock() }
        guard let transfer = transfers[dataTask.taskIdentifier] else { return }
        // Enough for the stable envelope; do not retain arbitrary error bodies.
        transfer.errorBody.append(data.prefix(max(0, 16 * 1024 - transfer.errorBody.count)))
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        lock.lock()
        let transfer = transfers.removeValue(forKey: task.taskIdentifier)
        lock.unlock()
        // After process termination, durable Rust work is recovered by querying server missing parts.
        guard let transfer else { return }
        do {
            if let error { throw error }
            guard let response = task.response else { throw UploadFailure.invalidResponse }
            try UploadHTTPFailure.requireSuccess(response, data: transfer.errorBody)
            transfer.completion.resume()
        } catch {
            transfer.completion.resume(throwing: error)
        }
    }
    func urlSession(_ session: URLSession, task: URLSessionTask, didSendBodyData bytesSent: Int64,
        totalBytesSent: Int64, totalBytesExpectedToSend: Int64) {
        let now = ProcessInfo.processInfo.systemUptime
        lock.lock()
        guard let transfer = transfers[task.taskIdentifier] else {
            lock.unlock()
            return
        }
        let shouldUpdate = now - transfer.lastProgressUpdate >= 0.1 ||
            (totalBytesExpectedToSend > 0 && totalBytesSent >= totalBytesExpectedToSend)
        if shouldUpdate { transfer.lastProgressUpdate = now }
        lock.unlock()
        if shouldUpdate { transfer.progress(totalBytesSent) }
    }

    private func finish(job: PreparedJob, uploadId: String) async throws {
        try ensureActive(jobId: job.jobId)
        var request = authorized(path: "/v1/uploads/\(uploadId)/complete", method: "POST")
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = Data("{}".utf8)
        let (data, response) = try await SecureSession.shared.data(for: request)
        try UploadHTTPFailure.requireSuccess(response, data: data)
        guard let completed = try JSONSerialization.jsonObject(with: data) as? [String: Any],
            let resource = completed["resource_id"] as? String,
            let asset = completed["asset_id"] as? String else { throw UploadFailure.invalidResponse }
        try ensureActive(jobId: job.jobId)
        let (manifest, manifestResponse) = try await SecureSession.shared.data(for: authorized(
            path: "/v1/resources/\(resource)", method: "GET"))
        try UploadHTTPFailure.requireSuccess(manifestResponse, data: manifest)
        try saveReceipt(job: job, data: manifest, expectedResourceId: resource, expectedAssetId: asset)
    }

    private func saveReceipt(job: PreparedJob, data: Data, expectedResourceId: String,
        expectedAssetId: String? = nil) throws {
        let receipt = try decoder.decode(UploadReceiptManifest.self, from: data)
        let matchesAsset = expectedAssetId.map { UUID(uuidString: $0) == receipt.assetId } ?? true
        guard receipt.resourceId == UUID(uuidString: expectedResourceId),
            matchesAsset,
            receipt.sourceAssetId == job.request.sourceAssetId,
            receipt.sourceResourceId == job.request.sourceResourceId,
            receipt.contentSize == job.request.contentSize,
            receipt.contentBlake3 == job.request.contentBlake3,
            receipt.storageEncoding == job.request.storageEncoding else {
            throw UploadFailure.invalidResponse
        }
        try ensureActive(jobId: job.jobId)
        try client.transfer(["op": "receipt", "job_id": job.jobId, "asset_id": receipt.assetId.uuidString,
            "resource_id": receipt.resourceId.uuidString, "content_blake3": job.request.contentBlake3])
        try client.markComplete(job: job.jobId)
    }

    private func authorized(path: String, method: String) -> URLRequest {
        var request = URLRequest(url: serverURL.appending(path: path))
        request.httpMethod = method
        request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        return request
    }

    static func login(serverURL: URL, username: String, password: String, deviceId: UUID?) async throws -> LoginResponse {
        let deviceName = await MainActor.run { UIDevice.current.name }
        let name = deviceName.unicodeScalars.filter { !CharacterSet.controlCharacters.contains($0) }
            .prefix(64).map { String($0) }.joined().trimmingCharacters(in: .whitespacesAndNewlines)
        var request = URLRequest(url: serverURL.appending(path: "/v1/auth/login"))
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        var payload = ["username": username, "password": password, "device_name": name.isEmpty ? "iOS" : name, "platform": "ios"]
        if let deviceId { payload["device_id"] = deviceId.uuidString }
        request.httpBody = try JSONSerialization.data(withJSONObject: payload)
        let (data, response) = try await SecureSession.shared.data(for: request)
        guard let http = response as? HTTPURLResponse else { throw UploadFailure.invalidResponse }
        if http.statusCode == 401 || http.statusCode == 403 {
            throw CoordinatorFailure.message("用户名或密码错误，或账户已停用")
        }
        if http.statusCode == 409 {
            throw CoordinatorFailure.message("设备登录受限，请联系管理员检查设备状态和数量")
        }
        guard (200..<300).contains(http.statusCode) else {
            throw CoordinatorFailure.message("登录失败（HTTP \(http.statusCode)），请稍后重试")
        }
        let decoder = JSONDecoder()
        decoder.keyDecodingStrategy = .convertFromSnakeCase
        return try decoder.decode(LoginResponse.self, from: data)
    }

    static func revokeSession(serverURL: URL, token: String) async throws {
        var request = URLRequest(url: serverURL.appending(path: "/v1/auth/logout"), timeoutInterval: 4)
        request.httpMethod = "POST"
        request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        _ = try await SecureSession.shared.data(for: request)
    }
}

enum UploadFailure: LocalizedError {
    case invalidResponse
    case missingPart(UInt32)
    case superseded

    var errorDescription: String? {
        switch self {
        case .invalidResponse: "服务器返回无效响应"
        case .missingPart(let index): "服务器要求的分块不存在（编号 \(index)）"
        case .superseded: "旧上传已被较新版本取代"
        }
    }
}
