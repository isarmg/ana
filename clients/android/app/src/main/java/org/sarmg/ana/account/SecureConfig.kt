package org.sarmg.ana

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

class SecureConfig internal constructor(context: Context, name: String) {
    constructor(context: Context) : this(context, MobileContractV1.PREFERENCES_FILE)
    private val store = try { androidConfigStore(context, name) }
        catch (failure: Exception) { throw ConfigStorageException("无法打开应用私有配置目录，请检查存储状态", failure) }

    init { store.read { } }

    data class Connection(val server: String, val username: String, val token: String,
        val accountId: String, val deviceId: String, val profile: String)

    data class RememberedDevice(val server: String, val accountId: String, val deviceId: String)

    data class BackupPreferences(val auto: Boolean, val wifi: Boolean, val charging: Boolean,
        val photos: Boolean, val videos: Boolean, val camera: Boolean, val albums: Set<String>)
    data class SettingsSnapshot(val connection: Connection, val preferences: BackupPreferences)
    internal data class BackupPreferenceUpdate(val preferences: BackupPreferences, val constraintsChanged: Boolean)

    private fun albums(values: ConfigValues): Set<String> = try {
        val array = JSONArray(values.string("selected_album_ids", "[]"))
        buildSet { for (index in 0 until array.length()) add(array.getString(index)) }
    } catch (failure: Exception) { throw ConfigStorageException("本地相册配置无效，原数据已保留", failure) }

    private fun backupPreferences(values: ConfigValues): BackupPreferences =
        try {
            BackupPreferences(values.boolean("auto_backup", false), values.boolean("wifi_only", true),
                values.boolean("charging_only", false), values.boolean("backup_medias", true),
                values.boolean("backup_videos", true), values.boolean("camera_only", true), albums(values))
        } catch (failure: ConfigStorageException) { throw failure }
        catch (failure: Exception) { throw ConfigStorageException("本地备份设置无效，原数据已保留", failure) }

    fun settingsSnapshot(): SettingsSnapshot = store.read {
        SettingsSnapshot(connection(it), backupPreferences(it))
    }

    private fun profile(values: ConfigValues): String =
        if (values.string(MobileContractV1.TOKEN_KEY).isBlank()) signedOutProfileKey()
        else values.string("queue_profile", signedOutProfileKey())

    private fun connection(values: ConfigValues): Connection =
        Connection(values.string("server_url"), values.string("account_username_v1"), values.string(MobileContractV1.TOKEN_KEY),
            values.string("account_id"), values.string("device_id"), profile(values))

    val profile: String get() = store.read(::profile)
    fun connection(): Connection = store.read(::connection)

    private fun accountKey(server: String, username: String): String {
        val origin = BackupApi.serverOrigin(server)
        return "${origin.scheme}://${origin.host}:${origin.port}\n${username.lowercase(Locale.ROOT)}"
    }

    private fun deviceHistory(values: ConfigValues) = JSONObject(values.string("account_devices_v1", "{}"))

    private fun rememberDevice(history: JSONObject, username: String, device: RememberedDevice) {
        if (device.server.isBlank() || device.accountId.isBlank() || device.deviceId.isBlank()) return
        history.put(accountKey(device.server, username), JSONObject().put("server", device.server)
            .put("account_id", device.accountId).put("device_id", device.deviceId))
    }

    fun rememberedDevice(server: String, username: String): RememberedDevice? = store.read { values ->
        val entry = deviceHistory(values).optJSONObject(accountKey(server, username))
        entry?.let { RememberedDevice(it.getString("server"), it.getString("account_id"), it.getString("device_id")) }
    }

    // Carry retired status fields with their original profile when opening existing configuration.
    private val backupKeys = listOf("auto_backup", "wifi_only", "charging_only", "backup_medias", "backup_videos",
        "camera_only", "selected_album_ids", "backup_state",
        "backup_message", "last_run_at", "last_success_at", "last_discovered", "last_completed", "last_failed",
        "last_uploaded_bytes", "current_item")

    private fun switchBackupSettings(values: ConfigValues, nextProfile: String) {
        val previous = profile(values)
        if (previous == nextProfile) return
        val history = JSONObject(values.string("account_backup_settings_v1", "{}"))
        val current = JSONObject()
        val next = history.optJSONObject(nextProfile)
        for (key in backupKeys) {
            values.entries[key]?.let { current.put(key, it) }
            if (next != null && next.has(key)) values.set(key, next.getString(key)) else values.remove(key)
        }
        history.put(previous, current)
        history.remove(nextProfile)
        values.set("account_backup_settings_v1", history.toString())
    }

    fun saveAuthenticatedConnection(expected: Connection, server: String, username: String,
        api: BackupApi, token: String, storageProfile: String) = store.update { values ->
        check(connection(values) == expected) { "账户已改变，请重新登录" }
        check(token.isNotBlank()) { "服务器没有返回有效登录凭据" }
        require(storageProfile.matches(Regex("[0-9a-f]{64}")))
        val history = deviceHistory(values)
        rememberDevice(history, username, RememberedDevice(server, api.accountId, api.deviceId))
        values.set("account_devices_v1", history.toString())
        switchBackupSettings(values, storageProfile)
        values.set("queue_profile", storageProfile)
        values.set("server_url", server)
        values.set("account_username_v1", username)
        values.set("account_id", api.accountId)
        values.set("device_id", api.deviceId)
        values.set(MobileContractV1.TOKEN_KEY, token)
    }

    fun logout(expected: Connection? = null) = store.update {
        check(expected == null || connection(it) == expected) { "账户已改变，请重新操作" }
        switchBackupSettings(it, signedOutProfileKey())
        it.remove(MobileContractV1.TOKEN_KEY)
        it.remove("queue_profile")
        it.remove("account_id")
        it.remove("device_id")
    }
    fun verifyWritable() = store.update { it.set("storage_verified", true) }

    internal fun updateBackupPreferences(expected: Connection, change: (BackupPreferences) -> BackupPreferences): BackupPreferenceUpdate = store.update {
        check(connection(it) == expected) { "账户已改变，请重新操作" }
        val previous = backupPreferences(it)
        val preferences = change(previous)
        it.set("auto_backup", preferences.auto)
        it.set("wifi_only", preferences.wifi)
        it.set("charging_only", preferences.charging)
        it.set("backup_medias", preferences.photos)
        it.set("backup_videos", preferences.videos)
        it.set("camera_only", preferences.camera)
        val array = JSONArray()
        preferences.albums.sorted().forEach(array::put)
        it.set("selected_album_ids", array.toString())
        BackupPreferenceUpdate(preferences, preferences.wifi != previous.wifi || preferences.charging != previous.charging)
    }
}
