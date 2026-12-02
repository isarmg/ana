package org.sarmg.ana

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.provider.MediaStore
import org.json.JSONObject
import java.io.File

internal object SelectedMedia {
    fun prepare(context: Context, handle: Long, staging: File, batch: String, item: JSONObject,
        checkCurrent: () -> Unit) {
        val descriptor = JSONObject(item.getString("source"))
        val uri = Uri.parse(descriptor.getString("uri"))
        val resolver = context.contentResolver
        var name = "media"
        var size = -1L
        // A queued selection stores an identity, not a frozen copy of the media.
        // Bind the bytes read now to the current version, never the selection-time version.
        val version = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.GENERATION_MODIFIED), null, null, null)?.use {
            val current = MediaSourceVersion.read(it)
            name = it.getString(0) ?: name
            if (!it.isNull(1)) size = it.getLong(1)
            current
        } ?: error("无法读取所选媒体版本，请重新选择")
        val modifiedMs = version.modifiedMs
        val mime = resolver.getType(uri) ?: error("无法读取媒体类型，需要重新选择")
        require(mime.startsWith("image/") || mime.startsWith("video/")) { "请选择照片或视频" }
        val sourceDir = StagedMedia.sourceDirectory(staging)
        StagedMedia.stage(context, uri, version, sourceDir, size.takeIf { it >= 0 }, checkCurrent).use { prepared ->
            val source = descriptor.getString("source_id")
            check(source.isNotBlank()) { "所选项目缺少图库来源身份" }
            checkCurrent()
            TransferStore.gallery(handle, "declare_resources", JSONObject().put("source_id", source).put("modified_ms", modifiedMs).put("originals", 1))
            var createdMs = System.currentTimeMillis()
            runCatching {
                resolver.query(uri, arrayOf("datetaken", "date_added"), null, null, null)?.use {
                    if (it.moveToFirst()) createdMs = if (!it.isNull(0) && it.getLong(0) > 0) it.getLong(0) else it.getLong(1) * 1000
                }
            }
            val kind = if (mime.startsWith("video/")) "video" else "photo"
            val itemId = item.getString("id")
            fun linked(resource: String, sourceSize: Long? = null): Boolean {
                val request = JSONObject().put("batch_id", batch).put("item_id", itemId)
                    .put("asset", source).put("resource", resource).put("modified_ms", modifiedMs)
                if (sourceSize != null) request.put("source_size", sourceSize)
                return TransferStore.command(handle, "link_resource", request) == true
            }
            val queuePrimary = !linked(source, prepared.originalSize)
            val thumbnailId = "$source#thumbnail-v1"
            if (queuePrimary || !linked(thumbnailId)) {
                prepared.submit(
                    createThumbnail = { StagedMedia.createThumbnail(it, kind, sourceDir) },
                    queueOriginal = if (queuePrimary) { output ->
                        val metadata = JSONObject()
                        readCaptureLocation(context, uri, output, kind)?.putIn(metadata)
                        checkCurrent()
                        TransferStore.enqueueResource(handle, source, source, kind, "primary", output, name, mime,
                            createdMs, modifiedMs, metadata, true, batch, itemId)
                    } else null,
                    queueThumbnail = { thumbnail ->
                        checkCurrent()
                        val queue = queuePrimary || !linked(thumbnailId, thumbnail.length())
                        if (queue) TransferStore.enqueueResource(handle, source, thumbnailId, kind, "thumbnail", thumbnail,
                            "$name.thumbnail.jpg", "image/jpeg",
                                createdMs, modifiedMs, JSONObject().put("thumbnail_of", source)
                                    .put("source_size", prepared.originalSize), true, batch, itemId)
                        queue
                    },
                )
            }
            TransferStore.setItem(handle, batch, itemId, "queued")
        }
    }
}
