package org.sarmg.ana

import android.content.ContentUris
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.MediaStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.io.File
import kotlin.coroutines.coroutineContext

data class ScanOptions(
    val includePhotos: Boolean,
    val includeVideos: Boolean,
    val cameraOnly: Boolean,
    val selectedAlbumIds: Set<String> = emptySet(),
    val maxItems: Int = 40,
) {
    internal fun withAccess(access: MediaAccess): ScanOptions = copy(
        includePhotos = includePhotos && access.allows(photos = true, videos = false),
        includeVideos = includeVideos && access.allows(photos = false, videos = true),
    )
}

data class ScanResult(
    val limitReached: Boolean,
    val libraryStable: Boolean,
    val albums: Map<String, ScannedAlbum>,
    val collectionError: String? = null,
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
    suspend fun scan(handle: Long, stagingRoot: File, options: ScanOptions,
        checkCurrent: () -> Unit, drain: suspend () -> Unit): ScanResult {
        val sourceDir = StagedMedia.sourceDirectory(stagingRoot)
        var stagedAssets = 0
        var failure: String? = null
        val albums = mutableMapOf<String, MutableAlbum>()
        val generation = if (options.cameraOnly) null else mediaGeneration()
        val collections = buildList {
            if (options.includePhotos) add(MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "photo")
            if (options.includeVideos) add(MediaStore.Video.Media.EXTERNAL_CONTENT_URI to "video")
        }
        for ((collection, kind) in collections) {
            if (stagedAssets >= options.maxItems) break
            val result = scanCollection(
                handle,
                collection,
                kind,
                sourceDir,
                options,
                albums,
                options.maxItems - stagedAssets,
                checkCurrent,
                drain,
            )
            stagedAssets += result.stagedAssets
            failure = failure ?: result.error
        }
        return ScanResult(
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
        albums: MutableMap<String, MutableAlbum>,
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
        var stagedAssets = 0
        var failure: String? = null
        try {
            val cursor = context.contentResolver.query(
                collection,
                projection.toTypedArray(),
                null,
                null,
                "${MediaStore.MediaColumns.DATE_ADDED} ASC",
            ) ?: return CollectionResult(0, "无法读取系统媒体库，请稍后重试")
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
                val needsPrimary = if (sourceSize == null) NativeBridgeV1.needs(handle, sourceId, sourceId, modifiedMs)
                    else NativeBridgeV1.needsWithSize(handle, sourceId, sourceId, modifiedMs, sourceSize)
                val needsThumbnail = NativeBridgeV1.needs(handle, sourceId, thumbnailId, modifiedMs)
                if (!needsPrimary && !needsThumbnail) continue
                checkCurrent()
                var staged: StagedMedia? = null
                try {
                    check(!cursor.isNull(modifiedColumn) && !cursor.isNull(generationColumn)) { "无法读取媒体版本，请重试" }
                    val version = MediaSourceVersion(modifiedMs, cursor.getLong(generationColumn))
                    val operation = coroutineContext
                    val prepared = StagedMedia.stage(context, uri, version, sourceDir) {
                        operation.ensureActive()
                        checkCurrent()
                    }
                    staged = prepared
                    prepared.use {
                        // MediaStore.SIZE can lag behind the bytes that will actually be queued.
                        val queuePrimary = needsPrimary && NativeBridgeV1.needsWithSize(
                            handle, sourceId, sourceId, modifiedMs, prepared.originalSize,
                        )
                        // A same-second source size change also invalidates the old thumbnail.
                        if (!queuePrimary && !needsThumbnail) return@use
                        val filename = cursor.getString(nameColumn) ?: "media"
                        prepared.submit(
                            createThumbnail = { StagedMedia.createThumbnail(it, mediaKind, sourceDir) },
                            queueOriginal = if (queuePrimary) { output ->
                                val metadata = JSONObject()
                                    .put("android_uri", sourceId)
                                    .put("display_name", cursor.getString(nameColumn))
                                    .put("bucket_name", bucketName ?: JSONObject.NULL)
                                    .put("relative_path", relativePath ?: JSONObject.NULL)
                                    .put("date_modified_ms", modifiedMs)
                                readCaptureLocation(context, uri, output, mediaKind)?.putIn(metadata)
                                operation.ensureActive()
                                checkCurrent()
                                TransferStore.enqueueResource(handle, sourceId, sourceId, mediaKind, "primary", output, filename,
                                    cursor.getString(mimeColumn) ?: "application/octet-stream", createdMs, modifiedMs, metadata, true)
                            } else null,
                            queueThumbnail = { thumbnail ->
                                operation.ensureActive()
                                checkCurrent()
                                val queue = queuePrimary || NativeBridgeV1.needsWithSize(handle, sourceId, thumbnailId,
                                    modifiedMs, thumbnail.length())
                                if (queue) TransferStore.enqueueResource(handle, sourceId, thumbnailId, mediaKind, "thumbnail", thumbnail,
                                    "$filename.thumbnail.jpg", "image/jpeg", createdMs, modifiedMs,
                                    JSONObject().put("thumbnail_of", sourceId).put("source_size", prepared.originalSize), true)
                                queue
                            },
                        )
                    }
                } catch (error: Exception) {
                    if (error is CancellationException || error is ConfigStorageException) throw error
                    // The album member was identified before staging. A file that could not
                    // be prepared is still eligible for a later scan.
                }
                if (staged?.hasQueuedResources == true) {
                    stagedAssets++
                    drain()
                }
            }
        }
        } catch (error: SecurityException) {
            failure = "需要重新授权访问照片或视频"
        }
        return CollectionResult(stagedAssets, failure)
    }

    private fun isCameraMedia(bucketName: String?, relativePath: String?): Boolean {
        if (relativePath?.replace('\\', '/')?.startsWith("DCIM/", ignoreCase = true) == true) return true
        return bucketName.equals("Camera", ignoreCase = true)
    }

    private data class MutableAlbum(val name: String, val sourceAssetIds: MutableSet<String> = mutableSetOf())
    private data class CollectionResult(
        val stagedAssets: Int,
        val error: String?,
    )
}
