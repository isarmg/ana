package org.sarmg.ana

import android.content.ContentUris
import android.content.Context
import android.database.Cursor
import android.graphics.Bitmap
import android.media.ThumbnailUtils
import android.net.Uri
import android.provider.MediaStore
import android.util.Size
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.coroutineContext

data class ScanOptions(
    val includePhotos: Boolean,
    val includeVideos: Boolean,
    val cameraOnly: Boolean,
    val selectedAlbumIds: Set<String> = emptySet(),
    val maxItems: Int = 40,
)

data class ScanResult(
    val discovered: Int,
    val discoveredBytes: Long,
    val skipped: Int,
    val limitReached: Boolean,
    val libraryStable: Boolean,
    val albums: Map<String, ScannedAlbum>,
    val error: String? = null,
)

data class ScannedAlbum(val name: String, val sourceAssetIds: Set<String>)

internal data class MediaSourceVersion(val modifiedMs: Long, val generation: Long) {
    fun requireUnchanged(context: Context, uri: Uri) {
        context.contentResolver.query(uri, columns, null, null, null)?.use {
            check(read(it) == this) { "媒体在准备期间发生变化，请重试" }
        } ?: error("无法确认媒体版本，请重试")
    }

    companion object {
        private val columns = arrayOf(MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.GENERATION_MODIFIED)

        fun read(cursor: Cursor): MediaSourceVersion {
            check(cursor.moveToFirst()) { "所选媒体已不可访问，请重新选择" }
            val modifiedColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
            val generationColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.GENERATION_MODIFIED)
            check(!cursor.isNull(modifiedColumn) && !cursor.isNull(generationColumn)) {
                "无法读取媒体版本，请重试"
            }
            return MediaSourceVersion(cursor.getLong(modifiedColumn) * 1000L, cursor.getLong(generationColumn))
        }
    }
}

class MediaScanner(private val context: Context) {
    internal fun stageSource(uri: Uri, output: File, reportedSize: Long? = null, checkCurrent: () -> Unit) {
        // Reserve room for preparing upload chunks as well as the staged copy.
        val directory = requireNotNull(output.parentFile)
        val budget = minOf(2L * 1024 * 1024 * 1024, (directory.usableSpace - 128L * 1024 * 1024) / 2)
        check(budget > 0 && (reportedSize == null || reportedSize <= budget)) {
            "暂存空间不足；单项上限 2 GiB，请释放空间后重试"
        }
        checkCurrent()
        context.contentResolver.openInputStream(uri)?.use { input ->
            output.outputStream().use { target ->
                val buffer = ByteArray(64 * 1024)
                var copied = 0L
                var lastCheck = System.nanoTime()
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    copied += count
                    check(copied <= budget) { "媒体超过暂存预算" }
                    target.write(buffer, 0, count)
                    val now = System.nanoTime()
                    if (now - lastCheck >= 100_000_000) {
                        checkCurrent()
                        lastCheck = now
                    }
                }
            }
        } ?: error("需要重新授权访问媒体")
        checkCurrent()
    }

    suspend fun scan(handle: Long, stagingRoot: File, options: ScanOptions,
        checkCurrent: () -> Unit, drain: suspend () -> Unit): ScanResult {
        val sourceDir = File(stagingRoot, "sources").also { check(it.mkdirs() || it.isDirectory) }
        var discovered = 0
        var stagedAssets = 0
        var discoveredBytes = 0L
        var skipped = 0
        var failure: String? = null
        val albums = mutableMapOf<String, MutableAlbum>()
        val generation = if (options.cameraOnly) null else mediaGeneration()
        if (options.includePhotos) {
            val result = scanCollection(
                handle,
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                "photo",
                sourceDir,
                options,
                options.maxItems,
                checkCurrent,
                drain,
            )
            discovered += result.discovered
            stagedAssets += result.stagedAssets
            discoveredBytes += result.bytes
            skipped += result.skipped
            mergeAlbums(albums, result.albums)
            failure = failure ?: result.error
        }
        if (options.includeVideos && stagedAssets < options.maxItems) {
            val result = scanCollection(
                handle,
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                "video",
                sourceDir,
                options,
                options.maxItems - stagedAssets,
                checkCurrent,
                drain,
            )
            discovered += result.discovered
            stagedAssets += result.stagedAssets
            discoveredBytes += result.bytes
            skipped += result.skipped
            mergeAlbums(albums, result.albums)
            failure = failure ?: result.error
        }
        return ScanResult(
            discovered,
            discoveredBytes,
            skipped,
            stagedAssets >= options.maxItems,
            generation != null && generation == mediaGeneration(),
            albums.mapValues { ScannedAlbum(it.value.name, it.value.sourceAssetIds) },
            failure,
        )
    }

    private fun mediaGeneration(): Map<String, Pair<String, Long>>? = try {
        MediaStore.getExternalVolumeNames(context).associateWith { volume ->
            MediaStore.getVersion(context, volume) to MediaStore.getGeneration(context, volume)
        }.takeIf { it.isNotEmpty() }
    } catch (_: SecurityException) { null }
    catch (_: IllegalArgumentException) { null }

    private suspend fun scanCollection(
        handle: Long,
        collection: Uri,
        mediaKind: String,
        sourceDir: File,
        options: ScanOptions,
        limit: Int,
        checkCurrent: () -> Unit,
        drain: suspend () -> Unit,
    ): CollectionResult {
        val projection = mutableListOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.Images.ImageColumns.DATE_TAKEN,
            MediaStore.Images.ImageColumns.BUCKET_DISPLAY_NAME,
            MediaStore.Images.ImageColumns.BUCKET_ID,
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.GENERATION_MODIFIED,
        )
        var queued = 0
        var stagedAssets = 0
        var bytes = 0L
        var skipped = 0
        var failure: String? = null
        val albums = mutableMapOf<String, MutableAlbum>()
        try {
            val cursor = context.contentResolver.query(
                collection,
                projection.toTypedArray(),
                null,
                null,
                "${MediaStore.MediaColumns.DATE_ADDED} ASC",
            ) ?: return CollectionResult(0, 0, 0, 1, emptyMap(), "无法读取系统媒体库，请稍后重试")
            cursor.use {
            val idColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val mimeColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
            val sizeColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val modifiedColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
            val takenColumn = cursor.getColumnIndex(MediaStore.Images.ImageColumns.DATE_TAKEN)
            val createdColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
            val bucketColumn = cursor.getColumnIndex(MediaStore.Images.ImageColumns.BUCKET_DISPLAY_NAME)
            val bucketIdColumn = cursor.getColumnIndex(MediaStore.Images.ImageColumns.BUCKET_ID)
            val relativePathColumn = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
            val generationColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.GENERATION_MODIFIED)
            while (cursor.moveToNext()) {
                if (stagedAssets >= limit) break
                coroutineContext.ensureActive()
                val bucketName = if (bucketColumn >= 0) cursor.getString(bucketColumn) else null
                val bucketId = if (bucketIdColumn >= 0) cursor.getString(bucketIdColumn) else null
                val relativePath = if (relativePathColumn >= 0) cursor.getString(relativePathColumn) else null
                if (options.cameraOnly && !isCameraMedia(bucketName, relativePath)) continue
                if (!options.cameraOnly && bucketId !in options.selectedAlbumIds) continue
                val uri = ContentUris.withAppendedId(collection, cursor.getLong(idColumn))
                val sourceId = uri.toString()
                if (TransferStore.gallery(handle, "is_excluded", JSONObject().put("source_id", sourceId)) == true) continue
                val modifiedMs = cursor.getLong(modifiedColumn) * 1000L
                val createdMs = if (takenColumn >= 0 && cursor.getLong(takenColumn) > 0) cursor.getLong(takenColumn) else cursor.getLong(createdColumn) * 1000L
                val sourceSize = if (cursor.isNull(sizeColumn)) null else cursor.getLong(sizeColumn).takeIf { it > 0 }
                if (bucketId != null && bucketName != null) {
                    albums.getOrPut(bucketId) { MutableAlbum(bucketName) }.sourceAssetIds += sourceId
                }
                TransferStore.gallery(handle, "declare_resources", JSONObject().put("source_id", sourceId).put("modified_ms", modifiedMs).put("originals", 1))
                val thumbnailId = "$sourceId#thumbnail-v1"
                var needsPrimary = if (sourceSize == null) NativeBridgeV1.needs(handle, sourceId, sourceId, modifiedMs)
                    else NativeBridgeV1.needsWithSize(handle, sourceId, sourceId, modifiedMs, sourceSize)
                var needsThumbnail = NativeBridgeV1.needs(handle, sourceId, thumbnailId, modifiedMs)
                if (!needsPrimary && !needsThumbnail) continue
                checkCurrent()
                val before = queued
                val output = File(sourceDir, UUID.randomUUID().toString())
                var primaryEnqueued = false
                try {
                    check(!cursor.isNull(modifiedColumn) && !cursor.isNull(generationColumn)) { "无法读取媒体版本，请重试" }
                    val version = MediaSourceVersion(modifiedMs, cursor.getLong(generationColumn))
                    val operation = coroutineContext
                    stageSource(uri, output) {
                        operation.ensureActive()
                        checkCurrent()
                    }
                    version.requireUnchanged(context, uri)
                    // MediaStore.SIZE may lag behind the actual stream. Recheck using the bytes
                    // that will be queued, otherwise a stale size creates endless "new" work.
                    if (needsPrimary && !NativeBridgeV1.needsWithSize(handle, sourceId, sourceId,
                            modifiedMs, output.length())) {
                        needsPrimary = false
                        if (!needsThumbnail) continue
                    }
                    // A same-second source size change also invalidates the old thumbnail.
                    // MediaStore cannot distinguish same-second edits that keep both source
                    // and thumbnail byte counts unchanged; those need a content version.
                    if (needsPrimary) needsThumbnail = true
                    val metadata = JSONObject()
                        .put("android_uri", sourceId)
                        .put("display_name", cursor.getString(nameColumn))
                        .put("bucket_name", bucketName ?: JSONObject.NULL)
                        .put("relative_path", relativePath ?: JSONObject.NULL)
                        .put("date_modified_ms", modifiedMs)
                    if (needsPrimary) {
                        readCaptureLocation(context, uri, output, mediaKind)?.putIn(metadata)
                        operation.ensureActive()
                        checkCurrent()
                        enqueue(
                            handle,
                            sourceId,
                            sourceId,
                            mediaKind,
                            "primary",
                            output,
                            cursor.getString(nameColumn) ?: "media",
                            cursor.getString(mimeColumn) ?: "application/octet-stream",
                            createdMs,
                            modifiedMs,
                            metadata,
                            true,
                        )
                        primaryEnqueued = true
                        queued++
                        bytes += output.length()
                    }
                    if (needsThumbnail) {
                        createThumbnail(output, mediaKind, sourceDir)?.let { thumbnail ->
                            var thumbnailEnqueued = false
                            try {
                                operation.ensureActive()
                                checkCurrent()
                                if (needsPrimary || NativeBridgeV1.needsWithSize(handle, sourceId, thumbnailId,
                                        modifiedMs, thumbnail.length())) {
                                    enqueue(
                                        handle,
                                        sourceId,
                                        thumbnailId,
                                        mediaKind,
                                        "thumbnail",
                                        thumbnail,
                                        "${cursor.getString(nameColumn) ?: "media"}.thumbnail.jpg",
                                        "image/jpeg",
                                        createdMs,
                                        modifiedMs,
                                        JSONObject().put("thumbnail_of", sourceId)
                                            .put("source_size", output.length()),
                                        true,
                                    )
                                    thumbnailEnqueued = true
                                    queued++
                                    bytes += thumbnail.length()
                                }
                            } finally {
                                if (!thumbnailEnqueued) thumbnail.delete()
                            }
                        }
                    }
                } catch (error: Exception) {
                    if (error is CancellationException || error is ConfigStorageException) throw error
                    failure = failure ?: error.message ?: "无法准备媒体"
                    skipped++
                } finally {
                    if (!primaryEnqueued) output.delete()
                }
                if (queued != before) {
                    stagedAssets++
                    drain()
                }
            }
        }
        } catch (error: SecurityException) {
            failure = "需要重新授权访问照片或视频"
            skipped++
        }
        return CollectionResult(queued, stagedAssets, bytes, skipped, albums, failure)
    }

    private fun isCameraMedia(bucketName: String?, relativePath: String?): Boolean {
        if (relativePath?.replace('\\', '/')?.startsWith("DCIM/", ignoreCase = true) == true) return true
        return bucketName.equals("Camera", ignoreCase = true)
    }

    internal fun enqueue(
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

    internal fun createThumbnail(source: File, mediaKind: String, sourceDir: File): File? {
        val bitmap = if (mediaKind == "video") {
            try { ThumbnailUtils.createVideoThumbnail(source, Size(512, 512), null) }
            catch (_: IOException) { null }
        } else {
            MediaBitmapDecoder.decode(1024) { source.inputStream() }
        } ?: return null
        val scale = minOf(1f, 512f / maxOf(bitmap.width, bitmap.height).toFloat())
        var scaled = bitmap
        val output = File(sourceDir, "${UUID.randomUUID()}.thumbnail.jpg")
        try {
            if (scale < 1f) scaled = Bitmap.createScaledBitmap(bitmap,
                maxOf(1, (bitmap.width * scale).toInt()), maxOf(1, (bitmap.height * scale).toInt()), true)
            output.outputStream().use { check(scaled.compress(Bitmap.CompressFormat.JPEG, 82, it)) {
                "无法编码媒体缩略图"
            } }
            check(output.length() > 0) { "媒体缩略图为空" }
            return output
        } catch (error: Exception) {
            output.delete()
            throw error
        } finally {
            if (scaled !== bitmap) scaled.recycle()
            bitmap.recycle()
        }
    }

    private fun mergeAlbums(target: MutableMap<String, MutableAlbum>, source: Map<String, MutableAlbum>) {
        for ((id, album) in source) {
            target.getOrPut(id) { MutableAlbum(album.name) }.sourceAssetIds += album.sourceAssetIds
        }
    }

    private data class MutableAlbum(val name: String, val sourceAssetIds: MutableSet<String> = mutableSetOf())
    private data class CollectionResult(
        val discovered: Int,
        val stagedAssets: Int,
        val bytes: Long,
        val skipped: Int,
        val albums: Map<String, MutableAlbum>,
        val error: String?,
    )
}
