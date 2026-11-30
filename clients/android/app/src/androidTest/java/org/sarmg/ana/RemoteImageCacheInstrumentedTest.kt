package org.sarmg.ana

import android.content.ContextWrapper
import android.graphics.Bitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class RemoteImageCacheInstrumentedTest {
    private val profile = UUID.randomUUID().toString()
    private val resource = RemoteResource(UUID.randomUUID().toString(), "thumbnail", "fixture.jpg",
        "image/jpeg", "/v1/resources/fixture/content", 1, null, "a".repeat(64))
    private val api = BackupApi("https://backup.example.test", "fixture", OkHttpClient.Builder().addInterceptor {
        throw IOException("Unexpected network request from image cache test")
    }.build())

    @Test fun imageLoadDoesNotBlockMainWhileClearHoldsTheDiskLock() = runBlocking {
        withCache { root ->
            val clearEntered = CountDownLatch(1)
            val releaseClear = CountDownLatch(1)
            val mainContinued = CountDownLatch(1)
            val clearingContext = context(root) {
                clearEntered.countDown()
                assertTrue("Clear was never released", releaseClear.await(20, TimeUnit.SECONDS))
            }
            val loadContext = context(root) { throw CancellationException("Main dispatch probe complete") }
            launch(Dispatchers.IO) { RemoteImageCache.clear(clearingContext) }
            try {
                assertTrue("Clear did not acquire the disk lock", clearEntered.await(5, TimeUnit.SECONDS))
                launch(Dispatchers.Main) {
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        RemoteImageCache.load(loadContext, api, profile, resource, preview = false)
                    }
                    mainContinued.countDown()
                }
                assertTrue("Image load kept Main waiting for the disk lock", mainContinued.await(5, TimeUnit.SECONDS))
            } finally {
                releaseClear.countDown()
            }
        }
    }

    @Test fun loadWithAnOldGenerationCannotRecreateClearedFiles() = runBlocking {
        withCache { root ->
            val directory = File(root, "gallery-$profile").apply { check(mkdir()) }
            File(directory, "existing-thumbnail").writeText("fixture")
            val loadEntered = CountDownLatch(1)
            val releaseLoad = CountDownLatch(1)
            val loadContext = context(root) {
                loadEntered.countDown()
                assertTrue("Image load was never released", releaseLoad.await(20, TimeUnit.SECONDS))
            }
            val loading = async(Dispatchers.IO) {
                RemoteImageCache.load(loadContext, api, profile, resource, preview = false)
            }
            try {
                assertTrue("Image load did not reach the cache root", loadEntered.await(5, TimeUnit.SECONDS))
                withContext(Dispatchers.IO) { RemoteImageCache.clear(context(root)) }
            } finally {
                releaseLoad.countDown()
            }
            val failure = runCatching { loading.await() }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertEquals("浏览缓存已清空", failure?.message)
            assertFalse(directory.exists())
        }
    }

    @Test fun obsoletePreviewFallsBackToTheMatchingOriginal() = runBlocking {
        withCache { root ->
            val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
            val encoded = ByteArrayOutputStream()
            try { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, encoded)) }
            finally { bitmap.recycle() }
            val bytes = encoded.toByteArray()
            val image = resource.copy(role = "primary", mimeType = "image/png", contentSize = bytes.size.toLong())
            val preview = "/v1/resources/${image.id}/preview"
            val requested = mutableListOf<String>()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                requested += request.url.encodedPath
                val etag = if (request.url.encodedPath == preview) "\"account:${"b".repeat(64)}:preview1600-v1\""
                    else image.originalETag
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .header("ETag", etag).body(bytes.toResponseBody()).build()
            }.build()
            val api = BackupApi("https://backup.example.test", "fixture", client)
            val result = RemoteImageCache.load(context(root), api, profile, image, preview = true)
            assertEquals(8, checkNotNull(result).width)
            assertEquals(listOf(preview, image.contentPath), requested)
        }
    }

    private suspend fun withCache(run: suspend CoroutineScope.(File) -> Unit) {
        val root = Files.createTempDirectory(targetContext.cacheDir.toPath(), "remote-image-cache-test-").toFile()
        try {
            coroutineScope { run(root) }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun context(root: File, beforeRead: () -> Unit = {}) = object : ContextWrapper(targetContext) {
        override fun getCacheDir(): File {
            beforeRead()
            return root
        }
    }

    private val targetContext get() = InstrumentationRegistry.getInstrumentation().targetContext
}
