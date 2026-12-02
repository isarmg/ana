package org.sarmg.ana

import android.content.Context
import android.graphics.Bitmap
import android.media.ThumbnailUtils
import android.net.Uri
import android.util.Size
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.UUID

/** Owns staged files until the native upload queue accepts them. */
internal class StagedMedia(private val original: File) : Closeable {
    val originalSize = original.length()
    private var thumbnail: File? = null
    private var originalQueued = false
    private var thumbnailQueued = false

    val hasQueuedResources: Boolean get() = originalQueued || thumbnailQueued

    fun submit(
        createThumbnail: (File) -> File?,
        queueOriginal: ((File) -> Unit)?,
        queueThumbnail: (File) -> Boolean,
    ) {
        try {
            // Native deduplication can delete the staged original during enqueue.
            thumbnail = createThumbnail(original)
        } finally {
            // Original backup can proceed even when thumbnail generation fails.
            queueOriginal?.let {
                it(original)
                originalQueued = true
            }
        }
        thumbnail?.let { file -> thumbnailQueued = queueThumbnail(file) }
    }

    override fun close() {
        if (!thumbnailQueued) thumbnail?.delete()
        if (!originalQueued) original.delete()
    }

    companion object {
        fun sourceDirectory(staging: File): File =
            File(staging, "sources").also { check(it.mkdirs() || it.isDirectory) }

        fun stage(context: Context, uri: Uri, version: MediaSourceVersion, sourceDir: File,
            reportedSize: Long? = null, checkCurrent: () -> Unit): StagedMedia {
            val output = File(sourceDir, UUID.randomUUID().toString())
            try {
                copySource(context, uri, output, reportedSize, checkCurrent)
                version.requireUnchanged(context, uri)
                return StagedMedia(output)
            } catch (failure: Throwable) {
                output.delete()
                throw failure
            }
        }

        private fun copySource(context: Context, uri: Uri, output: File, reportedSize: Long?, checkCurrent: () -> Unit) {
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

        fun createThumbnail(source: File, mediaKind: String, sourceDir: File): File? {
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
    }
}
