package org.sarmg.ana

import android.content.Context
import org.json.JSONObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Every field is a server-side filter, included in the persisted query identity. */
data class CloudFilters(val kind: String? = null, val from: Long? = null, val to: Long? = null, val device: String? = null,
    val archived: Boolean? = null, val tag: String? = null, val captureMonth: Int? = null,
    val captureBefore: Long? = null, val hasLocation: Boolean? = null) {
    fun params(): Map<String, String> = buildMap {
        kind?.let { put("media_kind", it) }; from?.let { put("from_ms", it.toString()) }
        to?.let { put("to_ms", it.toString()) }; device?.let { put("device_id", it) }
        archived?.let { put("archived", it.toString()) }; tag?.let { put("tag_id", it) }
        captureMonth?.let { put("capture_month", it.toString()) }
        captureBefore?.let { put("capture_before_ms", it.toString()) }
        hasLocation?.let { put("has_location", it.toString()) }
    }
}
internal object GalleryCache {
    fun page(context: Context, profile: String, api: BackupApi, cursor: String?, trash: Boolean, favorite: Boolean,
        album: String?, filters: CloudFilters): RemoteLibrary.Page {
        val handle = TransferStore.open(context, profile).handle
        val key = JSONObject().put("trash", trash).put("favorite", favorite).put("album", album ?: JSONObject.NULL)
            .put("filters", JSONObject(filters.params())).toString()
        val fields = JSONObject().put("query_key", key).put("cursor", cursor ?: JSONObject.NULL)
        return try {
            val observedState = TransferStore.gallery(handle, "state") ?: JSONObject.NULL
            val page = api.timeline(cursor, trash, favorite, album, filters)
            val result = parsePage(page, cursor, cached = false)
            TransferStore.gallery(handle, "save_page", JSONObject(fields.toString()).put("items", page.getJSONArray("items"))
                .put("expected_state", JSONObject().put("state", observedState))
                .put("next_cursor", page.opt("next_cursor") ?: JSONObject.NULL))
            result
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            val page = TransferStore.gallery(handle, "read_page", fields) as? JSONObject ?: throw error
            parsePage(page, cursor, cached = true)
        }
    }

    private fun parsePage(page: JSONObject, cursor: String?, cached: Boolean): RemoteLibrary.Page {
        val items = page.getJSONArray("items")
        val next = page.optString("next_cursor").takeIf { it.isNotEmpty() && it != "null" }
        check(next == null || next != cursor) { "分页游标重复" }
        return RemoteLibrary.Page((0 until items.length()).map { RemoteLibrary.parseAsset(items.getJSONObject(it)) }, next, cached)
    }

    // Snapshot captures its watermark BEFORE walking stable UUIDs. Events after that watermark
    // reconcile inserts behind the cursor, updates and deletes. Each page survives process death.
    suspend fun synchronize(context: Context, profile: String, api: BackupApi,
        onChange: suspend () -> Unit) {
        val h = TransferStore.open(context, profile).handle
        var state = (TransferStore.gallery(h, "state") as? JSONObject) ?: run {
            val head = api.get("/v1/sync/head")
            check(head.getString("snapshot_protocol") == "watermark-before-uuid-walk-v1")
            TransferStore.gallery(h, "begin_snapshot", JSONObject().put("sequence", head.getLong("sequence")))
            TransferStore.gallery(h, "state") as JSONObject
        }
        repeat(10) {
            currentCoroutineContext().ensureActive()
            if (!state.getBoolean("snapshot_complete")) {
                val cursor = state.optString("snapshot_cursor").takeIf { it.isNotEmpty() && it != "null" }
                val page = api.get("/v1/library/snapshot?limit=100" + (cursor?.let { "&cursor=$it" } ?: ""))
                TransferStore.gallery(h, "snapshot_page", JSONObject().put("cursor", cursor ?: JSONObject.NULL)
                    .put("items", page.getJSONArray("items")).put("next_cursor", page.opt("next_cursor") ?: JSONObject.NULL))
            } else {
                val sequence = state.getLong("sequence")
                val page = api.sync(sequence)
                val hasMore = page.get("has_more") as? Boolean ?: error("服务器返回无效的图库同步分页状态")
                val hasEvents = page.getJSONArray("events").length() > 0
                currentCoroutineContext().ensureActive()
                TransferStore.gallery(h, "apply_sync_page",
                    JSONObject().put("expected_sequence", sequence).put("page", page))
                // Later requests can fail after this page already advanced the cache.
                if (hasEvents) onChange()
                if (!hasMore) return
            }
            state = TransferStore.gallery(h, "state") as JSONObject
        }
    }
}
