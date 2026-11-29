import Foundation

struct BackupPreferences: Equatable {
    var autoBackup = false
    var wifiOnly = true
    var chargingOnly = false
    var backupPhotos = true
    var backupVideos = true
    var selectedAlbumIds: Set<String> = []

    var hasMediaTypes: Bool { backupPhotos || backupVideos }

    static func load(profile: String) -> Self {
        let values = MobileContractV1.preferences.dictionary(forKey: storageKey(profile: profile)) ?? [:]
        return Self(autoBackup: values["auto_backup"] as? Bool ?? false,
            wifiOnly: values["wifi_only"] as? Bool ?? true, chargingOnly: values["charging_only"] as? Bool ?? false,
            backupPhotos: values["backup_photos"] as? Bool ?? true, backupVideos: values["backup_videos"] as? Bool ?? true,
            selectedAlbumIds: Set(values["selected_album_ids"] as? [String] ?? []))
    }

    func save(profile: String) {
        MobileContractV1.preferences.set([
            "auto_backup": autoBackup, "wifi_only": wifiOnly, "charging_only": chargingOnly,
            "backup_photos": backupPhotos, "backup_videos": backupVideos, "selected_album_ids": selectedAlbumIds.sorted()
        ] as [String: Any], forKey: Self.storageKey(profile: profile))
    }

    private static func storageKey(profile: String) -> String { "account-backup-settings-v1.\(profile)" }
}
