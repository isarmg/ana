import XCTest

@testable import Ana

final class RemoteImageCacheTests: XCTestCase {
    func testDiskUsageAccountsForInsertionsAndKeepsTheNewFileOnPressure() throws {
        let manager = FileManager.default
        let root = manager.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try manager.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? manager.removeItem(at: root) }

        func write(_ name: String, bytes: Int, modified: TimeInterval) throws -> URL {
            let file = root.appendingPathComponent(name)
            try Data(repeating: 0, count: bytes).write(to: file)
            try manager.setAttributes([.modificationDate: Date(timeIntervalSince1970: modified)], ofItemAtPath: file.path)
            return file
        }

        let oldest = try write("oldest", bytes: 4, modified: 10)
        let recent = try write("recent", bytes: 4, modified: 20)
        var usage = RemoteImageDiskUsage()
        XCTAssertTrue(usage.mayExceed(10))
        try usage.trim(root: root, maximum: 10)
        XCTAssertFalse(usage.mayExceed(10))

        let warm = try write("warm", bytes: 1, modified: 30)
        usage.recordInsertion(bytes: 1)
        XCTAssertFalse(usage.mayExceed(10))

        let inserted = try write("inserted", bytes: 4, modified: 1)
        usage.recordInsertion(bytes: 4)
        XCTAssertTrue(usage.mayExceed(10))
        try usage.trim(root: root, maximum: 10, keeping: inserted)
        XCTAssertFalse(manager.fileExists(atPath: oldest.path))
        for file in [recent, warm, inserted] { XCTAssertTrue(manager.fileExists(atPath: file.path)) }
        XCTAssertTrue(usage.mayExceed(8))
        XCTAssertFalse(usage.mayExceed(9))

        // A system purge can only make the remembered bound conservative.
        try manager.removeItem(at: recent)
        XCTAssertTrue(usage.mayExceed(5))
        try usage.trim(root: root, maximum: 5)
        XCTAssertFalse(usage.mayExceed(5))
        try usage.trim(root: root, maximum: 4)
        XCTAssertFalse(manager.fileExists(atPath: inserted.path))
        XCTAssertTrue(manager.fileExists(atPath: warm.path))

        try usage.clear(root: root)
        XCTAssertFalse(manager.fileExists(atPath: root.path))
        XCTAssertFalse(usage.mayExceed(0))
        try usage.clear(root: root)
        XCTAssertTrue(usage.mayExceed(0))
    }
}
