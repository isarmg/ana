package org.sarmg.ana

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** UI and page selection use the same filter snapshot, including pages not visible yet. */
internal interface CloudGallerySource {
    val api: BackupApi? get() = null
    suspend fun page(cursor: String?, trash: Boolean, favorite: Boolean, album: String?, filters: CloudFilters): RemoteLibrary.Page
    suspend fun albums(): List<Pair<String, String>> = emptyList()
    suspend fun devices(): List<Pair<String, String>> = emptyList()
    suspend fun tags(): List<Pair<String, String>> = emptyList()
    suspend fun synchronize(onChange: suspend () -> Unit) {}
}

internal class AccountCloudGallerySource(private val context: Context, private val config: SecureConfig,
    private val credentials: SecureConfig.Connection) : CloudGallerySource {
    private val profile = credentials.profile
    override val api = BackupApi(credentials.server, credentials.token)

    private fun verifyConnection() {
        val current = config.connection()
        check(current.token.isNotBlank() && current == credentials) { "账户已退出或切换" }
    }

    override suspend fun page(cursor: String?, trash: Boolean, favorite: Boolean, album: String?, filters: CloudFilters) = withContext(Dispatchers.IO) {
        verifyConnection()
        val handle = TransferStore.open(context, profile).handle
        TransferStore.command(handle, "bind", org.json.JSONObject().put("server", credentials.server)
            .put("account_id", credentials.accountId).put("device_id", credentials.deviceId))
        GalleryCache.page(context, profile, api, cursor, trash, favorite, album, filters)
    }
    override suspend fun albums() = withContext(Dispatchers.IO) {
        val rows = api.listAlbums()
        (0 until rows.length()).map { rows.getJSONObject(it).let { r -> r.getString("album_id") to r.getString("name") } }
    }
    override suspend fun devices() = withContext(Dispatchers.IO) {
        val rows = api.devices()
        (0 until rows.length()).map { rows.getJSONObject(it).let { r -> r.getString("device_id") to r.getString("name") } }
    }
    override suspend fun tags() = withContext(Dispatchers.IO) {
        val rows = api.listTags()
        (0 until rows.length()).map { rows.getJSONObject(it).let { r -> r.getString("tag_id") to r.getString("name") } }
    }
    override suspend fun synchronize(onChange: suspend () -> Unit) = withContext(Dispatchers.IO) {
        verifyConnection()
        GalleryCache.synchronize(context, profile, api, onChange)
    }
}
