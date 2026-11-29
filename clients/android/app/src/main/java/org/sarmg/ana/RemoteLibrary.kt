package org.sarmg.ana

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.io.File

data class RemoteResource(
    val id: String,
    val role: String,
    val filename: String,
    val mimeType: String,
    val contentPath: String,
    val contentSize: Long,
    val metadata: JSONObject?,
    val contentBlake3: String? = null,
) {
    val contentDigest: String? get() = contentBlake3?.takeIf(digestPattern::matches)
    val cacheIdentity: String get() = "$id-${contentDigest ?: "unversioned"}"

    fun acceptsETag(etag: String?, preview: Boolean): Boolean {
        val digest = contentDigest ?: return true
        return if (preview) etag?.endsWith(":$digest:preview1600-v1\"") == true else etag == "\"$digest\""
    }

    private companion object { val digestPattern = Regex("[0-9a-f]{64}") }
}

data class RemoteAsset(
    val id: String,
    val createdAtMs: Long,
    val mediaKind: String,
    val favorite: Boolean,
    val archived: Boolean,
    val trashed: Boolean,
    val tagNames: List<String>,
    val resources: List<RemoteResource>,
) {
    internal val original: RemoteResource? get() = resources.firstOrNull { it.role == "primary" }
        ?: resources.firstOrNull { it.role != "thumbnail" }

    companion object { const val MAX_TAGS = 16 }
}

object RemoteLibrary {
    data class Page(val items: List<RemoteAsset>, val nextCursor: String?, val cached: Boolean = false)

    suspend fun restore(context: Context, api: BackupApi, asset: RemoteAsset, profile: String,
        transferId: String? = null, checkCurrent: () -> Unit = {}): String {
        val transfer = transferId ?: DownloadTransfers.start(profile, asset)
        var temporary: File? = null
        var destination: Uri? = null
        try {
            checkCurrent()
            val resource = asset.original ?: error("该资产没有可恢复的原始资源")
            val manifest = api.manifest(resource.id)
            check(manifest.getString("resource_id") == resource.id &&
                manifest.getLong("content_size") == resource.contentSize &&
                manifest.getString("content_path") == resource.contentPath &&
                manifest.getString("storage_encoding") == "plain-v1") { "云端资源已更新，请刷新图库后重试" }
            val expectedHash = manifest.getString("content_blake3")
            check(expectedHash.matches(Regex("[0-9a-f]{64}"))) { "服务器返回无效的资源校验值" }
            check(resource.contentDigest == null || expectedHash == resource.contentDigest) { "云端资源已更新，请刷新图库后重试" }
            check(resource.contentSize >= 0 &&
                resource.contentSize <= (context.cacheDir.usableSpace - 128L * 1024 * 1024).coerceAtLeast(0)) {
                "暂存空间不足，无法验证原件"
            }
            checkCurrent()
            val downloaded = File.createTempFile("ana-restore-", ".part", context.cacheDir)
            temporary = downloaded
            downloaded.outputStream().use { output ->
                var bytes = 0L; var lastUpdate = System.nanoTime()
                api.downloadCancellable(resource.contentPath, object : java.io.FilterOutputStream(output) {
                    private fun add(count: Int) {
                        bytes += count
                        check(bytes <= resource.contentSize) { "原件下载超过预期长度" }
                        val now = System.nanoTime()
                        if (now - lastUpdate >= 100_000_000) {
                            checkCurrent()
                            DownloadTransfers.update(transfer, bytes)
                            lastUpdate = now
                        }
                    }
                    override fun write(buffer: ByteArray, off: Int, len: Int) {
                        add(len)
                        out.write(buffer, off, len)
                    }
                    override fun write(value: Int) {
                        add(1)
                        out.write(value)
                    }
                }) { resource.acceptsETag(it, preview = false) }
                check(bytes == resource.contentSize) { "原件下载长度不匹配" }
                DownloadTransfers.update(transfer, bytes)
            }
            check(NativeBridgeV1.verifyFileBlake3(downloaded.absolutePath, resource.contentSize, expectedHash)) {
                "原件校验失败，请重新下载"
            }
            checkCurrent()
            val video = resource.mimeType.startsWith("video/")
            val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
            val collection = if (video) {
                MediaStore.Video.Media.getContentUri(volume)
            } else {
                MediaStore.Images.Media.getContentUri(volume)
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, resource.filename)
                put(MediaStore.MediaColumns.MIME_TYPE, resource.mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH,
                    if (video) "Movies/ana Restored" else "Pictures/ana Restored")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            checkCurrent()
            val uri = context.contentResolver.insert(collection, values) ?: error("无法创建恢复文件")
            destination = uri
            context.contentResolver.openOutputStream(uri)?.use { output ->
                var copied = 0L
                downloaded.inputStream().use { input ->
                    val buffer = ByteArray(256 * 1024)
                    var lastCheck = System.nanoTime()
                    while (true) {
                        val now = System.nanoTime()
                        if (now - lastCheck >= 100_000_000) { checkCurrent(); lastCheck = now }
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count); copied += count
                    }
                }
                check(copied == resource.contentSize) { "写入手机的文件长度不匹配" }
            } ?: error("无法打开恢复文件")
            checkCurrent()
            if (!DownloadTransfers.beginPublishing(transfer)) throw CancellationException("下载已取消")
            check(context.contentResolver.update(uri,
                ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1) {
                "无法完成恢复文件"
            }
            destination = null
            DownloadTransfers.update(transfer, bytes = resource.contentSize, phase = "已保存到手机")
            return resource.filename
        } catch (error: Exception) {
            DownloadTransfers.fail(transfer, error)
            destination?.let { runCatching { context.contentResolver.delete(it, null, null) } }
            throw error
        } finally {
            temporary?.delete()
        }
    }

    internal fun parseAsset(value: JSONObject): RemoteAsset {
        val resources = value.getJSONArray("resources")
        return RemoteAsset(
            id = value.getString("asset_id"),
            mediaKind = value.getString("media_kind"),
            createdAtMs = value.getLong("source_created_at_ms"),
            favorite = value.getBoolean("favorite"),
            archived = value.getBoolean("archived"),
            trashed = !value.isNull("trashed_at_ms"),
            tagNames = buildList {
                val tags = value.optJSONArray("tag_names") ?: org.json.JSONArray()
                for (position in 0 until tags.length()) add(tags.getString(position))
            },
            resources = buildList {
                for (position in 0 until resources.length()) {
                    val resource = resources.getJSONObject(position)
                    check(resource.getString("storage_encoding") == "plain-v1") {
                        "服务器返回了非当前存储协议"
                    }
                    add(
                        RemoteResource(
                            id = resource.getString("resource_id"),
                            role = resource.getString("role"),
                            filename = resource.getString("filename"),
                            mimeType = resource.getString("mime_type"),
                            contentPath = resource.getString("content_path"),
                            contentSize = resource.getLong("content_size"),
                            metadata = resource.optJSONObject("metadata"),
                            contentBlake3 = resource.opt("content_blake3") as? String,
                        ),
                    )
                }
            },
        )
    }
}
