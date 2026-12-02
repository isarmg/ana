import XCTest
@testable import Ana

final class BackgroundUploaderCancellationTests: XCTestCase {
    private func uploader(wifiOnly: Bool = true, sessionConfiguration: URLSessionConfiguration? = nil,
        serverURL: URL = URL(string: "https://127.0.0.1:1")!) throws -> BackgroundUploader {
        let temporary = FileManager.default.temporaryDirectory.appendingPathComponent("cancel-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: temporary, withIntermediateDirectories: false)
        addTeardownBlock { try? FileManager.default.removeItem(at: temporary) }
        let root = try BackupDirectory.canonicalSystemDirectory(temporary)
        let client = try RustClient(databasePath: root.appendingPathComponent(MobileContractV1.databaseFilename).path)
        return BackgroundUploader(client: client, serverURL: serverURL,
            token: "fixture-token", wifiOnly: wifiOnly, sessionConfiguration: sessionConfiguration)
    }

    private func preparedJob(jobId: String = UUID().uuidString) -> PreparedJob {
        return PreparedJob(product: MobileContractV1.product,
            applicationVersion: MobileContractV1.applicationVersion,
            revision: MobileContractV1.revision, stateEpoch: MobileContractV1.stateEpoch,
            jobId: jobId, generationId: UUID().uuidString, uploadOperationHeader: "x-upload-operation",
            request: CreateUpload(sourceAssetId: "photo", sourceResourceId: "original",
                mediaKind: "photo", role: "primary", filename: "photo.jpg", mimeType: "image/jpeg",
                sourceCreatedAtMs: 0, storageEncoding: .plainV1, contentSize: 0,
                contentBlake3: String(repeating: "0", count: 64), metadata: nil, parts: []),
            localParts: [])
    }

    func testCreateRequestPreservesDecodedGenerationAcrossRetries() throws {
        let upload = try uploader()
        defer { upload.cancel() }
        let original = preparedJob()
        let encoder = JSONEncoder()
        encoder.keyEncodingStrategy = .convertToSnakeCase
        let encoded = try encoder.encode(original)
        let fields = try XCTUnwrap(JSONSerialization.jsonObject(with: encoded) as? [String: Any])
        XCTAssertEqual(fields["generation_id"] as? String, original.generationId)
        XCTAssertEqual(fields["upload_operation_header"] as? String, "x-upload-operation")
        let decoder = JSONDecoder()
        decoder.keyDecodingStrategy = .convertFromSnakeCase
        let restored = try decoder.decode(PreparedJob.self, from: encoded)
        for job in [original, restored] {
            let request = try upload.createUploadRequest(job)
            XCTAssertEqual(request.httpMethod, "POST")
            XCTAssertEqual(request.url?.path, "/v1/uploads")
            XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), "Bearer fixture-token")
            XCTAssertEqual(request.value(forHTTPHeaderField: "Content-Type"), "application/json")
            XCTAssertEqual(request.value(forHTTPHeaderField: "X-Upload-Operation"), original.generationId)
            let body = try XCTUnwrap(request.httpBody)
            let manifest = try decoder.decode(CreateUpload.self, from: body)
            XCTAssertEqual(manifest.contentBlake3, original.request.contentBlake3)
            let bodyFields = try XCTUnwrap(JSONSerialization.jsonObject(with: body) as? [String: Any])
            XCTAssertNil(bodyFields["generation_id"])
        }
        XCTAssertNotEqual(try upload.createUploadRequest(preparedJob(jobId: original.jobId))
            .value(forHTTPHeaderField: "X-Upload-Operation"), original.generationId)
    }

    func testCreateBindsHeaderNameSuppliedByRust() throws {
        let upload = try uploader()
        defer { upload.cancel() }
        let encoder = JSONEncoder()
        encoder.keyEncodingStrategy = .convertToSnakeCase
        var fields = try XCTUnwrap(JSONSerialization.jsonObject(with: encoder.encode(preparedJob())) as? [String: Any])
        fields["upload_operation_header"] = "X-Fixture-Operation"
        let decoder = JSONDecoder()
        decoder.keyDecodingStrategy = .convertFromSnakeCase
        let job = try decoder.decode(PreparedJob.self, from: JSONSerialization.data(withJSONObject: fields))
        let request = try upload.createUploadRequest(job)
        XCTAssertEqual(request.value(forHTTPHeaderField: "X-Fixture-Operation"), job.generationId)
        XCTAssertNil(request.value(forHTTPHeaderField: "X-Upload-Operation"))
    }

    func testUploadControlRequestRespectsCellularPreference() throws {
        for wifiOnly in [true, false] {
            let upload = try uploader(wifiOnly: wifiOnly)
            defer { upload.cancel() }
            XCTAssertEqual(try upload.createUploadRequest(preparedJob()).allowsCellularAccess, !wifiOnly)
        }
    }

    func testMissingUploadHTTPMetadataFailsDecoding() throws {
        let encoder = JSONEncoder()
        encoder.keyEncodingStrategy = .convertToSnakeCase
        var fields = try XCTUnwrap(JSONSerialization.jsonObject(with: encoder.encode(preparedJob())) as? [String: Any])
        fields.removeValue(forKey: "upload_operation_header")
        let decoder = JSONDecoder()
        decoder.keyDecodingStrategy = .convertFromSnakeCase
        XCTAssertThrowsError(try decoder.decode(PreparedJob.self, from: JSONSerialization.data(withJSONObject: fields)))
    }

    func testExplicitStopRejectsSubmitWithoutCancellingOwningTask() async throws {
        let upload = try uploader()
        upload.cancel()
        upload.cancel()
        XCTAssertFalse(Task.isCancelled)
        // No queue row is necessary: cancellation must win before reading the
        // old account's queue or starting another credential-bearing request.
        let job = preparedJob()
        do {
            try await upload.submit(job)
            XCTFail("A stopped uploader must reject new work")
        } catch is CancellationError {
            XCTAssertFalse(Task.isCancelled)
        } catch { XCTFail("Expected uploader cancellation, got \(error)") }
    }

    func testCancelledBatchReturnsRetryableInactiveUpload() async throws {
        let profile = UUID().uuidString
        let store = try TransferStore(profile: profile)
        defer { try? FileManager.default.removeItem(at: store.staging.deletingLastPathComponent()) }
        let batch = UUID().uuidString
        let item = "photo"
        try store.client.transfer(["op": "create_batch", "id": batch, "items": [["id": item, "source": "fixture"]]])
        let source = store.staging.appendingPathComponent("sources").appendingPathComponent(item)
        let bytes = Data("fixture bytes".utf8)
        try bytes.write(to: source)
        try store.client.enqueue(EnqueueInput(product: MobileContractV1.product,
            applicationVersion: MobileContractV1.applicationVersion, revision: MobileContractV1.revision,
            stateEpoch: MobileContractV1.stateEpoch, sourceAssetId: item, sourceResourceId: "original",
            mediaKind: "photo", role: "primary", filePath: source.path, filename: "photo.jpg", mimeType: "image/jpeg",
            sourceCreatedAtMs: 1, modifiedMs: 1, sourceSize: UInt64(bytes.count), metadataJson: nil,
            removeSourceAfterPrepare: true, batchId: batch, batchItemId: item))
        let job = try XCTUnwrap(store.client.next(stagingRoot: store.staging.path))
        try store.client.transfer(["op": "cancel_batch", "batch_id": batch])
        let upload = BackgroundUploader(client: store.client, serverURL: URL(string: "https://127.0.0.1:1")!,
            token: "fixture-token", wifiOnly: true)
        defer { upload.cancel() }
        do {
            try await upload.submit(job)
            XCTFail("A job owned only by a cancelled batch must reject upload")
        } catch {
            XCTAssertTrue(error is InactiveUpload)
            XCTAssertTrue(UploadHTTPFailure.policy(for: error).retryable)
            XCTAssertFalse(Task.isCancelled)
        }
    }

    func testExplicitStopRejectsNewAlbumWrites() async throws {
        let upload = try uploader()
        upload.cancel()
        XCTAssertFalse(Task.isCancelled)
        do {
            try await upload.syncAlbum(id: "album", name: "Camera", assetIds: [], replaceMembers: true)
            XCTFail("A stopped uploader must not replace the old account's album")
        } catch is CancellationError {
            XCTAssertFalse(Task.isCancelled)
        } catch { XCTFail("Expected uploader cancellation, got \(error)") }
    }

    func testExplicitStopCancelsInFlightAlbumWrite() async throws {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [UploadURLProtocol.self]
        let upload = try uploader(sessionConfiguration: configuration,
            serverURL: URL(string: "https://upload-part.example.test")!)
        defer { upload.cancel() }

        let started = expectation(description: "album request started")
        let stopped = expectation(description: "transport cancelled the album request")
        let finished = expectation(description: "awaiting task handled uploader cancellation")
        UploadURLProtocol.onStart = { started.fulfill() }
        UploadURLProtocol.onStop = { stopped.fulfill() }
        defer { UploadURLProtocol.onStart = nil; UploadURLProtocol.onStop = nil }
        let operation = Task {
            defer { finished.fulfill() }
            do {
                try await upload.syncAlbum(id: "album", name: "Camera", assetIds: [], replaceMembers: true)
                XCTFail("A pending album request must stop when its uploader stops")
            } catch is CancellationError {
                XCTAssertFalse(Task.isCancelled)
            } catch { XCTFail("Expected uploader cancellation, got \(error)") }
        }
        defer { operation.cancel() }
        await fulfillment(of: [started], timeout: 5)
        upload.cancel()
        await fulfillment(of: [stopped, finished], timeout: 5)
    }

    func testCancellingInFlightPartLeavesUploaderAvailable() async throws {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [UploadURLProtocol.self]
        let upload = try uploader(sessionConfiguration: configuration)
        defer { upload.cancel() }
        let file = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try Data("fixture part".utf8).write(to: file)
        defer { try? FileManager.default.removeItem(at: file) }

        let started = expectation(description: "upload request started")
        let finished = expectation(description: "awaiting task received cancellation")
        UploadURLProtocol.onStart = { started.fulfill() }
        defer { UploadURLProtocol.onStart = nil }
        var request = URLRequest(url: URL(string: "https://upload-part.example.test/hold")!)
        request.httpMethod = "PUT"
        let heldRequest = request
        let operation = Task {
            defer { finished.fulfill() }
            do {
                try await upload.uploadPart(heldRequest, file: file) { _ in }
                XCTFail("The pending part must be cancelled")
            } catch is CancellationError {
            } catch { XCTFail("Expected task cancellation, got \(error)") }
        }
        await fulfillment(of: [started], timeout: 5)
        operation.cancel()
        await fulfillment(of: [finished], timeout: 5)

        request.url = URL(string: "https://upload-part.example.test/retry")!
        try await upload.uploadPart(request, file: file) { _ in }
    }
}

private final class UploadURLProtocol: URLProtocol {
    static var onStart: (() -> Void)?
    static var onStop: (() -> Void)?

    override class func canInit(with request: URLRequest) -> Bool { request.url?.host == "upload-part.example.test" }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        guard let url = request.url else { return }
        if url.path == "/hold" || url.path == "/v1/albums" {
            Self.onStart?()
            return
        }
        let response = HTTPURLResponse(url: url, statusCode: 204, httpVersion: "HTTP/1.1", headerFields: nil)!
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocolDidFinishLoading(self)
    }

    override func stopLoading() {
        if request.url?.path == "/v1/albums" { Self.onStop?() }
    }
}
