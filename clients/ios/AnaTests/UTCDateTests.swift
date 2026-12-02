import XCTest
@testable import Ana

final class UTCDateTests: XCTestCase {
    func testGroupingAndLabelsUseUtcAcrossDayAndMonthBoundaries() {
        let instant = ISO8601DateFormatter().date(from: "2026-10-01T00:30:00Z")!
        let day = UTCDate.calendar.startOfDay(for: instant)
        XCTAssertEqual(UTCDate.dayLabel(day), "2026-10-01 UTC")
        XCTAssertEqual(UTCDate.monthLabel(instant), "2026-10 UTC")
        XCTAssertEqual(UTCDate.calendar.component(.hour, from: day), 0)
        XCTAssertEqual(UTCDate.calendar.timeZone.secondsFromGMT(for: instant), 0)
    }

    func testCloudCaptureDateDistinguishesOnlyTheExactPhotoKitMarker() {
        let missing: Int64 = -62_135_769_600_000
        XCTAssertEqual(Int64(Date.distantPast.timeIntervalSince1970 * 1000), missing)
        XCTAssertNil(UTCDate.cloudCaptureDate(missing))
        for millis in [missing - 1, missing + 1, -1, 0] {
            XCTAssertEqual(UTCDate.cloudCaptureDate(millis), Date(timeIntervalSince1970: Double(millis) / 1000))
        }
    }

    func testCaptureMetadataUsesTheStoredLibraryValues() throws {
        let millis: Int64 = 1_655_550_123_456
        let asset = RemoteAsset(assetId: UUID(), sourceAssetId: "edited-photo", mediaKind: "photo",
            sourceCreatedAtMs: millis, favorite: false, archived: false, trashedAtMs: nil, tagNames: [],
            resources: [try resource(role: "thumbnail", latitude: 1, longitude: 2),
                        try resource(role: "primary", latitude: 35.68, longitude: 139.69)])
        XCTAssertEqual(asset.captureDate, Date(timeIntervalSince1970: 1_655_550_123.456))
        let location = try XCTUnwrap(asset.captureLocation?.location)
        XCTAssertEqual(location.coordinate.latitude, 35.68, accuracy: 0.000_001)
        XCTAssertEqual(location.coordinate.longitude, 139.69, accuracy: 0.000_001)
    }

    func testUnknownDateAndInvalidCoordinatesStayUnset() throws {
        let asset = RemoteAsset(assetId: UUID(), sourceAssetId: "unknown-capture", mediaKind: "video",
            sourceCreatedAtMs: -62_135_769_600_000, favorite: false, archived: false, trashedAtMs: nil, tagNames: [],
            resources: [try resource(role: "primary", latitude: 91, longitude: 0)])
        XCTAssertNil(asset.captureDate)
        XCTAssertNil(asset.captureLocation)
    }

    private func resource(role: String, latitude: Double, longitude: Double) throws -> RemoteResource {
        let id = UUID()
        let values: [String: Any] = [
            "resource_id": id.uuidString, "role": role, "filename": "fixture.jpg", "mime_type": "image/jpeg",
            "content_size": 0, "storage_encoding": "plain-v1", "content_path": "/v1/resources/\(id)/content",
            "content_blake3": String(repeating: "0", count: 64),
            "metadata": ["capture_latitude": latitude, "capture_longitude": longitude],
        ]
        let decoder = JSONDecoder()
        decoder.keyDecodingStrategy = .convertFromSnakeCase
        return try decoder.decode(RemoteResource.self, from: JSONSerialization.data(withJSONObject: values))
    }

    func testDateFilterDaysRemainTwentyFourHours() {
        let date = ISO8601DateFormatter().date(from: "2026-03-08T12:30:00Z")!
        let start = UTCDate.calendar.startOfDay(for: date)
        let end = UTCDate.calendar.date(byAdding: .day, value: 1, to: start)!
        XCTAssertEqual(end.timeIntervalSince(start), 86_400)
    }
}
