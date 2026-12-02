import XCTest
@testable import Ana

final class CloudImageLoadingTests: XCTestCase {
    private enum Failure: Error, Equatable { case timeout, http, preview }

    @MainActor
    private final class Requests {
        private let small: Result<String, Error>
        private let full: Result<String, Error>
        private(set) var calls = [String]()
        private(set) var shown = [String]()

        init(small: Result<String, Error> = .success("thumbnail"), full: Result<String, Error> = .success("full")) {
            self.small = small
            self.full = full
        }

        func load(thumbnail: String? = "small", preview: String? = "original") async throws {
            try await loadCloudImage(thumbnail: thumbnail, preview: preview, fetch: { item, isFull in
                self.calls.append("\(item):\(isFull)")
                return try (isFull ? self.full : self.small).get()
            }, display: { self.shown.append($0) })
        }
    }

    @MainActor func testThumbnailTimeoutAndHttpErrorBothAllowThePreview() async throws {
        for error in [Failure.timeout, .http] {
            let requests = Requests(small: .failure(error))
            try await requests.load()
            XCTAssertEqual(requests.calls, ["small:false", "original:true"])
            XCTAssertEqual(requests.shown, ["full"])
        }
    }

    @MainActor func testCancellationDoesNotStartThePrimary() async {
        let requests = Requests(small: .failure(CancellationError()))
        do {
            try await requests.load()
            XCTFail("Expected cancellation")
        } catch { XCTAssertTrue(error is CancellationError) }
        XCTAssertEqual(requests.calls, ["small:false"])
        XCTAssertTrue(requests.shown.isEmpty)
    }

    @MainActor func testPreviewReplacesTheThumbnail() async throws {
        let requests = Requests()
        try await requests.load()
        XCTAssertEqual(requests.shown, ["thumbnail", "full"])
    }

    @MainActor func testPreviewFailureKeepsTheThumbnailAndReportsTheError() async {
        let requests = Requests(full: .failure(Failure.preview))
        do {
            try await requests.load()
            XCTFail("Expected the preview error")
        } catch { XCTAssertEqual(error as? Failure, .preview) }
        XCTAssertEqual(requests.shown, ["thumbnail"])
    }

    @MainActor func testBothFailuresLeaveThePlaceholderAndReportThePrimaryError() async {
        let requests = Requests(small: .failure(Failure.timeout), full: .failure(Failure.preview))
        do {
            try await requests.load()
            XCTFail("Expected the preview error")
        } catch { XCTAssertEqual(error as? Failure, .preview) }
        XCTAssertTrue(requests.shown.isEmpty)
    }

    @MainActor func testMissingThumbnailRequestsOnlyThePreview() async throws {
        let requests = Requests()
        try await requests.load(thumbnail: nil)
        XCTAssertEqual(requests.calls, ["original:true"])
        XCTAssertEqual(requests.shown, ["full"])
    }

    @MainActor func testThumbnailOnlyFailureReachesTheCaller() async {
        let requests = Requests(small: .failure(Failure.http))
        do {
            try await requests.load(preview: nil)
            XCTFail("Expected the thumbnail error")
        } catch { XCTAssertEqual(error as? Failure, .http) }
        XCTAssertEqual(requests.calls, ["small:false"])
    }
}
