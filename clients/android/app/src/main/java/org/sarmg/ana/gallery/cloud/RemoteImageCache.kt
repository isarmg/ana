package org.sarmg.ana

import android.content.Context
import android.graphics.Bitmap
import android.util.LruCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

internal object RemoteImageCache {
    private val requests = Semaphore(3)
    private val diskLock = Any()
    private val disk = RemoteImageDiskCache()
    @Volatile
    private var generation = 0L
    private val idPattern = Regex("[0-9a-fA-F-]{36}")
    private const val THUMBNAIL_BUDGET = 8L * 1024 * 1024
    private val memory = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }

    suspend fun setLimit(context: Context, mib: Int) {
        val value = mib.coerceIn(64, 1024)
        context.getSharedPreferences("gallery-cache", 0).edit().putInt("limit_mib", value).apply()
        withContext(Dispatchers.IO) { synchronized(diskLock) { disk.trim(context.cacheDir, budget(context)) } }
    }

    fun limit(context: Context): Int = context.getSharedPreferences("gallery-cache", 0)
        .getInt("limit_mib", 256).coerceIn(64, 1024)

    private fun budget(context: Context): Long = limit(context) * 1024L * 1024

    fun clear(context: Context) = synchronized(diskLock) {
        generation++
        memory.evictAll()
        disk.clear(context.cacheDir)
    }

    suspend fun load(context: Context, api: BackupApi, profile: String, resource: RemoteResource, preview: Boolean): Bitmap? {
        // Capture the generation before queuing without waiting for disk work on the caller's thread.
        val stamp = generation
        return requests.withPermit {
            withContext(Dispatchers.IO) {
                fun checkCache() { if (stamp != generation) throw CancellationException("浏览缓存已清空") }
                val suffix = if (preview) "preview-v1" else "thumbnail"
                val filename = "${resource.cacheIdentity}-$suffix"
                val key = "$profile/$filename"
                require(idPattern.matches(resource.id))
                val cacheRoot = context.cacheDir
                val root = File(cacheRoot, "gallery-$profile")
                val file = File(root, filename)
                synchronized(diskLock) {
                    checkCache()
                    memory.get(key)?.let { return@withContext it }
                    check(root.mkdirs() || root.isDirectory) { "无法创建浏览缓存" }
                }
                var downloaded = false
                if (!file.exists()) {
                    val temporary = File(root, "${UUID.randomUUID()}.part")
                    try {
                        if (!preview || !downloadPreview(api, resource, temporary)) {
                            val limit = if (preview) budget(context) else THUMBNAIL_BUDGET
                            require(resource.contentSize in 0..limit) { "原件过大，使用保存到手机下载" }
                            download(api, resource, temporary, limit, preview = false)
                        }
                        synchronized(diskLock) {
                            checkCache()
                            if (!file.exists()) {
                                val bytes = temporary.length()
                                check(bytes <= budget(context)) { "图片超过缓存上限" }
                                check(temporary.renameTo(file)) { "无法保存预览缓存" }
                                disk.added(cacheRoot, bytes)
                                downloaded = true
                            }
                        }
                    } finally { temporary.delete() }
                }
                val bitmap = MediaBitmapDecoder.decode(if (preview) 2048 else 512) { file.inputStream() }
                synchronized(diskLock) {
                    checkCache()
                    if (bitmap == null) {
                        disk.remove(cacheRoot, file)
                        return@withContext null
                    }
                    file.setLastModified(System.currentTimeMillis())
                    memory.put(key, bitmap)
                    if (downloaded) disk.trim(cacheRoot, budget(context), keep = file)
                }
                bitmap
            }
        }
    }

    private suspend fun downloadPreview(api: BackupApi, resource: RemoteResource, file: File): Boolean = try {
        download(api, resource, file, THUMBNAIL_BUDGET, preview = true)
        true
    } catch (error: CancellationException) { throw error }
    catch (_: Exception) { file.delete(); false }

    private suspend fun download(api: BackupApi, resource: RemoteResource, file: File, maximum: Long, preview: Boolean) {
        val path = if (preview) "/v1/resources/${resource.id}/preview" else resource.contentPath
        file.outputStream().use { output ->
            api.downloadCancellable(path, object : FilterOutputStream(output) {
                private var bytes = 0L
                override fun write(buffer: ByteArray, offset: Int, length: Int) {
                    bytes += length
                    check(bytes <= maximum) { "图片超过缓存上限" }
                    out.write(buffer, offset, length)
                }
                override fun write(value: Int) {
                    check(++bytes <= maximum) { "图片超过缓存上限" }
                    out.write(value)
                }
            }) { etag -> resource.acceptsETag(etag, preview) }
        }
    }
}

/** Access under the image cache lock. System cache deletion can only lower the on-disk total. */
internal class RemoteImageDiskCache(private val listFiles: (File) -> Array<File>? = File::listFiles) {
    private class Entry(val file: File, val bytes: Long, val modified: Long)

    private var root: File? = null
    private var upperBound: Long? = null

    private fun useRoot(cacheRoot: File) {
        if (root == cacheRoot) return
        root = cacheRoot
        upperBound = null
    }

    fun added(cacheRoot: File, bytes: Long) {
        useRoot(cacheRoot)
        // File.length() can also report zero when metadata was unavailable.
        upperBound = if (bytes > 0L) upperBound?.plus(bytes) else null
    }

    fun remove(cacheRoot: File, file: File) {
        useRoot(cacheRoot)
        val bytes = file.length()
        if (file.delete()) upperBound = upperBound?.minus(bytes)
    }

    fun clear(cacheRoot: File) {
        useRoot(cacheRoot)
        upperBound = null
        listFiles(cacheRoot)?.forEach {
            if (it.name.startsWith("gallery-") && it.isDirectory) it.deleteRecursively()
        }
    }

    fun trim(cacheRoot: File, maximum: Long, keep: File? = null) {
        useRoot(cacheRoot)
        if (upperBound?.let { it <= maximum } == true) return

        // A partial listing cannot establish a bound or identify the oldest files.
        upperBound = null
        val directories = listFiles(cacheRoot) ?: return
        val files = mutableListOf<Entry>()
        var size = 0L
        try {
            for (directory in directories) {
                if (!directory.name.startsWith("gallery-") || attributes(directory)?.isDirectory != true) continue
                val listed = listFiles(directory) ?: return
                for (file in listed) {
                    if (file.extension == "part") continue
                    val metadata = attributes(file) ?: continue
                    if (!metadata.isRegularFile) continue
                    val bytes = metadata.size()
                    files += Entry(file, bytes, metadata.lastModifiedTime().toMillis())
                    size += bytes
                }
            }
        } catch (_: IOException) {
            return
        }
        if (size > maximum) {
            files.sortBy(Entry::modified)
            for (old in files) {
                if (size <= maximum) break
                if (old.file == keep) continue
                if (old.file.delete()) size -= old.bytes
            }
        }
        upperBound = size
    }

    private fun attributes(file: File): BasicFileAttributes? = try {
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
    } catch (_: NoSuchFileException) {
        null
    }
}
