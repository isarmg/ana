import Foundation

/// A single calendar for media grouping, date selection and display.
enum UTCDate {
    static let timeZone = TimeZone(secondsFromGMT: 0)!
    static let calendar: Calendar = {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = timeZone
        return calendar
    }()

    // Stored Unix milliseconds for the uploader's Date.distantPast fallback.
    private static let missingPhotoKitCaptureMillis: Int64 = -62_135_769_600_000
    static func cloudCaptureDate(_ millis: Int64) -> Date? {
        guard millis != missingPhotoKitCaptureMillis else { return nil }
        return Date(timeIntervalSince1970: Double(millis) / 1000)
    }

    static func dayLabel(_ date: Date) -> String {
        let components = calendar.dateComponents([.year, .month, .day], from: date)
        guard let year = components.year, let month = components.month, let day = components.day else { return "— UTC" }
        return String(format: "%04d-%02d-%02d UTC", year, month, day)
    }

    static func monthLabel(_ date: Date) -> String {
        let components = calendar.dateComponents([.year, .month], from: date)
        guard let year = components.year, let month = components.month else { return "— UTC" }
        return String(format: "%04d-%02d UTC", year, month)
    }
}
