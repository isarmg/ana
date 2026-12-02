import XCTest
@testable import Ana

@MainActor final class PhotoThumbnailRequestTests: XCTestCase {
    func testCancellationDoesNotWaitForPhotoKitAndIgnoresLateCompletion() async throws {
        let started = expectation(description: "PhotoKit thumbnail requested")
        let stopped = expectation(description: "PhotoKit request cancelled")
        let finished = expectation(description: "thumbnail await returned")
        var complete: PhotoThumbnailRequest.Completion?
        let load = Task {
            defer { finished.fulfill() }
            return try await PhotoThumbnailRequest.load(start: {
                complete = $0
                started.fulfill()
                return 17
            }, cancel: { id in
                XCTAssertEqual(id, 17)
                stopped.fulfill()
            })
        }
        defer { load.cancel() }
        await fulfillment(of: [started], timeout: 2)

        load.cancel()
        await fulfillment(of: [stopped, finished], timeout: 2)
        let callback = try XCTUnwrap(complete)
        callback(.success(Data("late thumbnail".utf8)))
        do {
            _ = try await load.value
            XCTFail("An expired backup should not wait for the thumbnail")
        } catch is CancellationError {}
    }

    func testInlineCompletionReturnsDataWithoutCancellingPhotoKit() async throws {
        let image = Data("thumbnail".utf8)
        let loaded = try await PhotoThumbnailRequest.load(start: {
            $0(.success(image))
            return 17
        }, cancel: { _ in XCTFail("A successful thumbnail should not be cancelled") })
        XCTAssertEqual(loaded, image)
    }

    func testAlreadyCancelledTaskDoesNotStartPhotoKit() async throws {
        let load = Task {
            try await PhotoThumbnailRequest.load(start: { _ in
                XCTFail("A cancelled backup should not request another thumbnail")
                return 17
            }, cancel: { _ in XCTFail("No PhotoKit request was made") })
        }
        load.cancel()
        do {
            _ = try await load.value
            XCTFail("Expected cancellation")
        } catch is CancellationError {}
    }
}
