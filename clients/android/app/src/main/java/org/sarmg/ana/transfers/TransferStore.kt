package org.sarmg.ana

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

// Keep the existing local gallery directory used before login.
internal fun signedOutProfileKey(): String =
    "b3aba28d35866a66799b23731f20096d5837e799b6b8933a433e3d7b34c7b524"

internal fun deviceProfileKey(server: String, deviceId: String): String = MessageDigest.getInstance("SHA-256")
    .digest("ana-instance-v1\n${server.trim().trimEnd('/')}\n${java.util.UUID.fromString(deviceId)}".toByteArray())
    .joinToString("") { "%02x".format(it) }

/** One native handle per profile in this process. Reopening must not reset a live upload. */
internal object TransferStore {
    data class Session(val handle: Long, val paths: NativeStorage.Paths, val profile: String)
    data class Batch(val id: String, val count: Int, val complete: Int, val cancelled: Boolean) {
        val isCompleted get() = count > 0 && complete == count
    }
    data class Presentation(val batches: List<Batch>, val photos: List<UploadPhoto>)
    data class VersionedPresentation(val revision: String, val presentation: Presentation)
    private val sessions = mutableMapOf<String, Session>()

    @Synchronized fun open(context: Context, profile: String): Session = sessions.getOrPut(profile) {
        val paths = NativeStorage.prepare(context, profile)
        val handle = try { NativeBridgeV1.open(paths.database.path,
            MobileContractV1.putIdentity(JSONObject()).put("part_size", 16 * 1024 * 1024).toString()) }
        catch (error: Exception) { throw IllegalStateException("打开手机备份数据库失败：${error.message}", error) }
        check(handle != 0L) { "无法打开备份记录" }
        Session(handle, paths, profile)
    }

    /** A refreshed device session reopens its queue; confirm both the account and device. */
    fun bindAccount(context: Context, server: String, accountId: String, deviceId: String): Session {
        val target = open(context, deviceProfileKey(server, deviceId))
        val binding = try { command(target.handle, "binding") as? JSONObject }
        catch (error: Exception) { throw IllegalStateException("读取本地账户绑定失败：${error.message}", error) }
        check(binding == null || (binding.getString("server") == server &&
            java.util.UUID.fromString(binding.getString("account_id")) == java.util.UUID.fromString(accountId) &&
            java.util.UUID.fromString(binding.getString("device_id")) == java.util.UUID.fromString(deviceId))) {
            "服务器、账户或设备与本地备份记录不符。原备份队列已保留"
        }
        try { bind(target.handle, server, accountId, deviceId) }
        catch (error: Exception) { throw IllegalStateException("服务器认证成功，但本地绑定失败：${error.message}", error) }
        return target
    }

    fun bind(handle: Long, server: String, accountId: String, deviceId: String) {
        command(handle, "bind", JSONObject().put("server", server)
            .put("account_id", accountId).put("device_id", deviceId))
    }

    fun enqueueResource(
        handle: Long,
        sourceAssetId: String,
        sourceResourceId: String,
        mediaKind: String,
        role: String,
        file: File,
        filename: String,
        mimeType: String,
        createdMs: Long,
        modifiedMs: Long,
        metadata: JSONObject,
        removeSource: Boolean,
        batch: String? = null,
        item: String? = null,
    ) {
        val input = MobileContractV1.putIdentity(JSONObject())
            .put("source_asset_id", sourceAssetId)
            .put("source_resource_id", sourceResourceId)
            .put("media_kind", mediaKind)
            .put("role", role)
            .put("file_path", file.absolutePath)
            .put("filename", filename)
            .put("mime_type", mimeType)
            .put("source_created_at_ms", createdMs)
            .put("modified_ms", modifiedMs)
            .put("source_size", file.length())
            .put("metadata_json", metadata.toString())
            .put("remove_source_after_prepare", removeSource)
            .put("batch_id", batch ?: JSONObject.NULL).put("batch_item_id", item ?: JSONObject.NULL)
        MobileContractV1.requireEnvelope(NativeBridgeV1.enqueue(handle, input.toString()))
    }

    fun command(handle: Long, op: String, fields: JSONObject = JSONObject()): Any? {
        fields.put("op", op)
        return MobileContractV1.requireEnvelope(NativeBridgeV1.transfer(handle,
            MobileContractV1.putIdentity(JSONObject()).put("command", fields).toString())).opt("value")
    }
    fun gallery(handle: Long, op: String, fields: JSONObject = JSONObject()): Any? =
        command(handle, "gallery", JSONObject().put("command", fields.put("op", op)))
    fun clearCompletedBatch(handle: Long, batch: String) {
        command(handle, "clear_completed_batch", JSONObject().put("batch_id", batch))
    }

    suspend fun presentationUpdate(handle: Long, knownRevision: String?): VersionedPresentation? {
        val operation = currentCoroutineContext()
        var revision: String? = null
        var cursor: String? = null
        val seenCursors = mutableSetOf<String>()
        val batches = mutableListOf<Batch>()
        val photos = mutableListOf<UploadPhoto>()
        val manualPhotos = mutableMapOf<String, MutableList<UploadPhoto>>()
        var pendingFragment: PresentationFragment? = null

        fun addItem(row: JSONObject) {
            val batch = row.getString("batch_id")
            manualPhotos.getOrPut(batch, ::mutableListOf) += UploadPhoto.fromItem("$batch.${row.getString("id")}", batch, row)
        }
        fun addAutomatic(row: JSONObject) {
            photos += UploadPhoto.fromItem("automatic.${row.getString("asset")}.${row.getLong("modified_ms")}",
                null, row, automatic = true)
        }
        do {
            operation.ensureActive()
            val fields = JSONObject().apply {
                if (cursor != null) put("cursor", cursor) else put("known_revision", knownRevision)
            }
            val result = command(handle, "presentation_snapshot_if_changed", fields) as JSONObject
            operation.ensureActive()
            val pageRevision = result.get("revision") as String
            check(pageRevision.isNotBlank()) { "本地传输列表版本无效" }
            if (result.opt("stale") == true) return null
            if (!result.has("snapshot")) {
                check(cursor == null && pageRevision == knownRevision) { "本地传输列表缺少更新内容" }
                return null
            }
            check(revision == null || pageRevision == revision) { "本地传输列表版本在读取时改变" }
            revision = pageRevision
            val snapshot = result.getJSONObject("snapshot")
            val summaries = snapshot.getJSONArray("batches")
            check(cursor == null || summaries.length() == 0) { "本地传输列表重复提供批次" }
            for (index in 0 until summaries.length()) {
                val row = summaries.getJSONObject(index)
                batches += Batch(row.getString("id"), row.getInt("items"), row.getInt("complete"), row.getBoolean("cancelled"))
            }
            val items = snapshot.getJSONArray("items")
            val automatic = snapshot.getJSONArray("automatic_uploads")
            cursor = if (result.has("next_cursor")) result.get("next_cursor") as String else null
            cursor?.let { check(it.isNotBlank() && seenCursors.add(it)) { "本地传输列表分页游标未前进" } }

            if (result.has("fragment")) {
                check(items.length() == 0 && automatic.length() == 0 && cursor != null) { "本地传输项目分片无效" }
                val fragment = result.getJSONObject("fragment")
                val section = fragment.get("section") as String
                check(section == "items" || section == "automatic_uploads") { "本地传输项目分片类型无效" }
                val pending = pendingFragment ?: PresentationFragment(section)
                check(pending.section == section) { "本地传输项目分片顺序无效" }
                val bytes = Base64.decode(fragment.get("data") as String, Base64.DEFAULT)
                check(bytes.isNotEmpty()) { "本地传输项目分片为空" }
                pending.bytes.write(bytes)
                pendingFragment = pending
                if (fragment.get("last") as Boolean) {
                    val row = JSONObject(pending.bytes.toString(Charsets.UTF_8.name()))
                    if (section == "items") addItem(row) else addAutomatic(row)
                    pendingFragment = null
                }
            } else {
                check(pendingFragment == null) { "本地传输项目分片未完成" }
                for (index in 0 until items.length()) addItem(items.getJSONObject(index))
                for (index in 0 until automatic.length()) addAutomatic(automatic.getJSONObject(index))
            }
        } while (cursor != null)

        operation.ensureActive()
        for (batch in batches) {
            val rows = manualPhotos.remove(batch.id).orEmpty()
            check(rows.size == if (batch.cancelled) 0 else batch.count) { "本地传输批次项目数不符" }
            photos += rows
        }
        check(manualPhotos.isEmpty()) { "本地传输项目缺少所属批次" }
        return VersionedPresentation(checkNotNull(revision), Presentation(batches, photos))
    }

    private class PresentationFragment(val section: String) {
        val bytes = ByteArrayOutputStream()
    }

    fun setItem(handle: Long, batch: String, item: String, state: String, error: String? = null) {
        command(handle, "set_item", JSONObject().put("batch_id", batch).put("item_id", item)
            .put("state", state).put("error", error ?: JSONObject.NULL))
    }
    fun receipt(handle: Long, job: JSONObject, result: JSONObject, completed: JSONObject? = null) {
        val request = job.getJSONObject("request")
        check(result.getString("source_asset_id") == request.getString("source_asset_id") &&
            result.getString("source_resource_id") == request.getString("source_resource_id") &&
            result.getString("content_blake3") == request.getString("content_blake3") &&
            result.getLong("content_size") == request.getLong("content_size") &&
            result.getString("storage_encoding") == request.getString("storage_encoding")) {
            "服务器回执与上传内容不一致"
        }
        if (completed != null) {
            check(completed.getString("asset_id") == result.getString("asset_id") &&
                completed.getString("resource_id") == result.getString("resource_id")) {
                "服务器完成响应与资源清单不一致"
            }
        }
        command(handle, "receipt", JSONObject().put("job_id", job.getString("job_id"))
            .put("asset_id", result.getString("asset_id")).put("resource_id", result.getString("resource_id"))
            .put("content_blake3", request.getString("content_blake3")))
    }
}
