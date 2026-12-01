package org.sarmg.ana

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal fun cloudFixture(index: Int): RemoteAsset = RemoteAsset("fixture-$index",
    LocalDate.of(2026, if (index < 36) 6 else 5, 1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
    if (index % 2 == 0) "photo" else "video", false, false, false, emptyList(), emptyList())

internal fun isolatedConfig(context: Context): SecureConfig {
    val prefix = "sync-test-${UUID.randomUUID()}-"
    return SecureConfig(context, prefix)
}

@RunWith(AndroidJUnit4::class)
class CloudGalleryInstrumentedTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private class Pages(private val secondPage: CompletableDeferred<Unit>? = null, private val repeatAssets: Boolean = false) : CloudGallerySource {
        val requests = AtomicInteger()
        override suspend fun page(cursor: String?, trash: Boolean, favorite: Boolean, album: String?, filters: CloudFilters): RemoteLibrary.Page {
            requests.incrementAndGet()
            if (cursor != null && secondPage != null) withContext(NonCancellable) { secondPage.await() }
            val all = (0 until 54).map(::cloudFixture).filter { filters.kind == null || it.mediaKind == filters.kind }
            val offset = cursor?.toInt() ?: 0
            val items = all.drop(offset).take(18)
            val received = if (!repeatAssets) items else buildList {
                if (offset > 0) add(all[offset - 1].copy(favorite = true))
                addAll(items)
                items.firstOrNull()?.let { add(it.copy(favorite = true)) }
            }
            return RemoteLibrary.Page(received, (offset + items.size).takeIf { it < all.size }?.toString())
        }
    }
    private fun show(source: CloudGallerySource, download: (List<RemoteAsset>) -> Unit = {}) {
        context.getSharedPreferences("gallery_ui", Context.MODE_PRIVATE).edit().putInt("columns", 3).commit()
        compose.setContent { AppTheme { Scaffold { padding -> Box(Modifier.fillMaxSize().padding(padding)) {
            CloudGalleryScreen(context, "cloud-test", source, onConfigFailure = { error(it) }) { values ->
                download(values)
                values.distinctBy { it.id }.size
            }
        } } } }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("cloud.photo.fixture-0").fetchSemanticsNodes().isNotEmpty() }
    }
    private fun screenshot(name: String) {
        compose.waitForIdle()
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        Thread.sleep(100) // Allow the emulator compositor to present the verified native dialog frame.
        val dir = File(context.filesDir, "layout-screenshots").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot().compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
    @Test fun allSelectionDownloadsEveryPageAndToolbarStaysFixed() {
        val pages = Pages(repeatAssets = true); var downloaded = emptyList<RemoteAsset>()
        show(pages) { downloaded = it }
        val before = compose.onNodeWithTag("cloud.filter").fetchSemanticsNode().boundsInRoot
        compose.onNodeWithTag("cloud.select").performClick()
        compose.onNodeWithTag("cloud.select-all").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("已选 54 项").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(pages.requests.get() >= 3)
        val all = compose.onNodeWithTag("cloud.select-all").fetchSemanticsNode().boundsInRoot
        val cancel = compose.onNodeWithTag("cloud.cancel").fetchSemanticsNode().boundsInRoot
        assertTrue(all.left > before.right && cancel.left > all.left)
        assertEquals(before.height, compose.onNodeWithTag("cloud.filter").fetchSemanticsNode().boundsInRoot.height)
        compose.onNodeWithTag("cloud.grid").performTouchInput { swipeUp() }
        assertEquals(before.top, compose.onNodeWithTag("cloud.filter").fetchSemanticsNode().boundsInRoot.top)
        compose.onNodeWithTag("cloud.month.2026-06 UTC").assertIsNotDisplayed()
        screenshot("cloud-selection-scrolled")
        compose.onNodeWithTag("cloud.download").performClick()
        compose.onNodeWithText("保存主资源").performClick()
        compose.runOnIdle { assertEquals((0 until 54).map(::cloudFixture), downloaded) }
        compose.onNodeWithTag("cloud.select").assertIsDisplayed()
        compose.onNodeWithTag("cloud.selection-count").assertDoesNotExist()
        compose.onNodeWithText("视图").assertDoesNotExist()
        compose.onNodeWithTag("cloud.grid").performScrollToNode(hasTestTag("cloud.download-notice"))
        compose.onNodeWithTag("cloud.download-notice").assertTextEquals("已加入下载：54 项")
    }
    @Test fun timelineLabelsOnlyTheExactMissingCaptureDateAsUnknown() {
        val missing = -62_135_769_600_000L
        val source = object : CloudGallerySource {
            override suspend fun page(cursor: String?, trash: Boolean, favorite: Boolean,
                album: String?, filters: CloudFilters) = RemoteLibrary.Page(listOf(cloudFixture(0),
                cloudFixture(1).copy(createdAtMs = missing + 1), cloudFixture(2).copy(createdAtMs = missing)), null)
        }
        val preferences = context.getSharedPreferences("gallery_ui", Context.MODE_PRIVATE)
        val byDay = preferences.getBoolean("timeline_by_day", false)
        try {
            preferences.edit().putBoolean("timeline_by_day", false).commit()
            show(source)
            fun checkSection(title: String) {
                val tag = "cloud.month.$title"
                compose.onNodeWithTag("cloud.grid").performScrollToNode(hasTestTag(tag))
                compose.onNodeWithTag(tag).assertIsDisplayed()
            }
            checkSection("0000-12 UTC")
            checkSection("拍摄时间未知")
            compose.onNodeWithText("更多").performClick()
            compose.onNodeWithText("时间线按天").performClick()
            checkSection("0000-12-30 UTC")
            checkSection("拍摄时间未知")
        } finally {
            preferences.edit().putBoolean("timeline_by_day", byDay).commit()
        }
    }
    @Test fun monthSelectionLoadsRemainingPagesAndFiltersResetSelection() {
        val pages = Pages(repeatAssets = true); show(pages)
        compose.onNodeWithTag("cloud.select").performClick()
        compose.onNodeWithTag("cloud.month-all.2026-06 UTC").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("已选 36 项").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("cloud.filter").performClick()
        compose.onNodeWithText("类型").performClick()
        compose.onNodeWithText("照片", useUnmergedTree = true).performClick()
        compose.onNodeWithText("已选 0 项").assertIsDisplayed()
        compose.onNodeWithTag("cloud.select-all").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("已选 27 项").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("cloud.cancel").performClick()
        compose.onNodeWithTag("cloud.filter").performClick()
        compose.onNodeWithText("日期").performClick()
        compose.onNodeWithText("自定日期范围…").performClick()
        compose.onNodeWithText("日期范围").assertIsDisplayed()
        compose.onNodeWithText("应用").assertIsNotEnabled()
        screenshot("native-date-range")
        compose.onNodeWithText("取消").performClick()
        compose.onNodeWithText("日期范围").assertDoesNotExist()
    }
    @Test fun selectAllRetriesFailedContinuationWithoutDroppingExistingSelection() {
        val online = AtomicBoolean(false)
        val continuations = AtomicInteger()
        val source = object : CloudGallerySource {
            override suspend fun page(cursor: String?, trash: Boolean, favorite: Boolean,
                album: String?, filters: CloudFilters): RemoteLibrary.Page {
                if (cursor == null) return RemoteLibrary.Page((0 until 90).map(::cloudFixture), "next")
                assertEquals("next", cursor)
                continuations.incrementAndGet()
                if (!online.get()) throw java.io.IOException("fixture continuation timed out")
                return RemoteLibrary.Page(listOf(cloudFixture(90)), null)
            }
        }
        show(source)
        compose.onNodeWithTag("cloud.select").performClick()
        compose.onNodeWithTag("cloud.photo.fixture-0").performClick()
        compose.onNodeWithTag("cloud.select-all").performClick()
        compose.onNodeWithText("fixture continuation timed out").assertIsDisplayed()
        compose.onNodeWithText("已选 1 项").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(1, continuations.get())
            online.set(true)
        }

        compose.onNodeWithTag("cloud.select-all").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("已选 91 项").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("fixture continuation timed out").assertDoesNotExist()
        assertEquals(2, continuations.get())
    }

    @Test fun cancelledAllSelectionCannotReappearAfterLatePage() {
        val gate = CompletableDeferred<Unit>(); val pages = Pages(gate); show(pages)
        compose.onNodeWithTag("cloud.select").performClick()
        compose.onNodeWithTag("cloud.select-all").performClick()
        compose.waitUntil(10_000) { pages.requests.get() >= 2 }
        compose.onNodeWithTag("cloud.filter").assertIsNotEnabled()
        compose.onNodeWithTag("cloud.photo.fixture-0").performClick()
        compose.onNodeWithTag("cloud.cancel").performClick()
        compose.runOnIdle { gate.complete(Unit) }
        compose.waitForIdle()
        compose.onNodeWithTag("cloud.select").assertIsDisplayed()
        compose.onNodeWithTag("cloud.selection-count").assertDoesNotExist()
        compose.onNodeWithTag("cloud.select").performClick()
        compose.onNodeWithText("已选 0 项").assertIsDisplayed()
    }
    @Test fun committedSyncChangeRefreshesWhenPreviewClosesEvenIfNextPageFails() {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val requests = AtomicInteger()
        val source = object : CloudGallerySource {
            // Empty resource fixtures never issue image/video network requests.
            override val api = BackupApi("https://fixture.invalid", "fixture-token")
            override suspend fun page(cursor: String?, trash: Boolean, favorite: Boolean,
                album: String?, filters: CloudFilters): RemoteLibrary.Page {
                requests.incrementAndGet()
                return RemoteLibrary.Page(listOf(cloudFixture(0)), null)
            }
            override suspend fun synchronize(onChange: suspend () -> Unit) {
                entered.complete(Unit)
                release.await()
                onChange()
                finished.complete(Unit)
                throw java.io.IOException("fixture connection interrupted")
            }
        }
        show(source)
        // Wait for the real 30-second idle-sync timer, then hold its result.
        compose.waitUntil(40_000) { entered.isCompleted }
        compose.onNodeWithTag("cloud.photo.fixture-0").performClick()
        val preview = compose.onNodeWithContentDescription("照片预览，点按关闭，双指缩放")
        preview.assertIsDisplayed()
        val before = requests.get()
        compose.runOnIdle { release.complete(Unit) }
        compose.waitUntil(5_000) { finished.isCompleted }
        compose.waitForIdle()
        preview.assertIsDisplayed()
        compose.runOnIdle { assertEquals(before, requests.get()) }
        preview.performClick()
        compose.waitUntil(5_000) { requests.get() > before }
        compose.onNodeWithTag("cloud.photo.fixture-0").assertIsDisplayed()
        compose.runOnIdle { assertEquals(before + 1, requests.get()) }
    }

    @Test fun pullRefreshUpdatesAlbumAndDeviceOptions() {
        val version = AtomicInteger(0)
        val albumReads = AtomicInteger()
        val deviceReads = AtomicInteger()
        val source = object : CloudGallerySource {
            override suspend fun page(cursor: String?, trash: Boolean, favorite: Boolean,
                album: String?, filters: CloudFilters) = RemoteLibrary.Page(listOf(cloudFixture(0)), null)
            override suspend fun albums(): List<Pair<String, String>> {
                albumReads.incrementAndGet()
                return listOf("album" to if (version.get() == 0) "Old album" else "Renamed album")
            }
            override suspend fun devices(): List<Pair<String, String>> {
                deviceReads.incrementAndGet()
                return listOf("device" to if (version.get() == 0) "Old phone" else "Renamed phone")
            }
        }
        show(source)
        compose.waitUntil(5_000) { albumReads.get() >= 1 && deviceReads.get() >= 1 }
        // Initial composition and ON_RESUME can both load metadata. Establish the
        // idle baseline instead of assuming the activity has loaded exactly once.
        val before = compose.runOnIdle {
            version.set(1)
            albumReads.get() to deviceReads.get()
        }
        compose.onNodeWithTag("cloud.grid").performTouchInput { swipeDown() }
        compose.waitUntil(5_000) { albumReads.get() > before.first && deviceReads.get() > before.second }
        compose.onNodeWithTag("cloud.filter").performClick()
        compose.onNodeWithText("相册").performClick()
        compose.onNodeWithText("Renamed album").assertIsDisplayed()
        compose.onNodeWithText("Old album").assertDoesNotExist()
        compose.onNodeWithText("全部相册").performClick()
        compose.onNodeWithTag("cloud.filter").performClick()
        compose.onNodeWithText("设备").performClick()
        compose.onNodeWithText("Renamed phone").assertIsDisplayed()
        compose.onNodeWithText("Old phone").assertDoesNotExist()
    }

    @Test fun pullRefreshRecoversAlbumOptionsAfterOptionalFailure() {
        val albumsAvailable = AtomicBoolean(false)
        val albumReads = AtomicInteger()
        val deviceReads = AtomicInteger()
        val source = object : CloudGallerySource {
            override suspend fun page(cursor: String?, trash: Boolean, favorite: Boolean,
                album: String?, filters: CloudFilters) = RemoteLibrary.Page(listOf(cloudFixture(0)), null)
            override suspend fun albums(): List<Pair<String, String>> {
                albumReads.incrementAndGet()
                // Every initial/resume load fails until this test enables recovery.
                if (!albumsAvailable.get()) error("temporary album failure")
                return listOf("album" to "Recovered album")
            }
            override suspend fun devices(): List<Pair<String, String>> {
                deviceReads.incrementAndGet()
                return listOf("device" to "Available phone")
            }
        }
        show(source)
        compose.waitUntil(5_000) { albumReads.get() >= 1 && deviceReads.get() >= 1 }
        compose.onNodeWithTag("cloud.photo.fixture-0").assertIsDisplayed()
        compose.onNodeWithText("云端图库加载失败").assertDoesNotExist()
        val before = compose.runOnIdle {
            albumsAvailable.set(true)
            albumReads.get() to deviceReads.get()
        }
        compose.onNodeWithTag("cloud.grid").performTouchInput { swipeDown() }
        compose.waitUntil(5_000) { albumReads.get() > before.first && deviceReads.get() > before.second }
        compose.onNodeWithTag("cloud.filter").performClick()
        compose.onNodeWithText("相册").performClick()
        compose.onNodeWithText("Recovered album").assertIsDisplayed()
    }

    @Test fun repeatedServerCursorDoesNotReplaceCachedPage() {
        val responseNumber = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val number = responseNumber.getAndIncrement()
            val body = when (number) {
                0 -> """{"items":[],"next_cursor":null}"""
                1 -> """{"items":[],"next_cursor":"page-2"}"""
                else -> """{"message":"Offline"}"""
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(if (number < 2) 200 else 503).message("Gallery fixture")
                .body(body.toResponseBody()).build()
        }.build()
        val profile = deviceProfileKey("https://backup.example.test", UUID.randomUUID().toString())
        val api = BackupApi("https://backup.example.test", "fixture-token", client)
        // Keep this simulated account's native database out of the real app data root.
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "cloud-page-").toFile()
        val isolated = object : ContextWrapper(context) {
            override fun getDataDir(): File = root
        }
        fun page() = GalleryCache.page(isolated, profile, api, "page-2",
            trash = false, favorite = false, album = null, filters = CloudFilters())

        try {
            val handle = TransferStore.open(isolated, profile).handle
            try {
                assertFalse(page().cached)
                repeat(2) {
                    val cached = page()
                    assertTrue(cached.cached)
                    assertNull(cached.nextCursor)
                }
            } finally {
                NativeBridgeV1.close(handle)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun queuedDownloadSurvivesLeavingCloudComposition() {
        val profile = "view-queue-${UUID.randomUUID()}"
        val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val gate = CompletableDeferred<Unit>()
        val queue = SessionDownloadQueue(workerScope) { _, transfer, checkCurrent ->
            gate.await(); checkCurrent(); DownloadTransfers.update(transfer, phase = "已保存到手机")
        }
        val pages = Pages()
        var showingCloud by mutableStateOf(true)
        try {
            compose.setContent { AppTheme {
                if (showingCloud) CloudGalleryScreen(context, profile, pages, onConfigFailure = { error(it) }) { values ->
                    val added = queue.enqueue(profile, values, current = { true })
                    showingCloud = false
                    added
                } else Text("另一页面")
            } }
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("cloud.photo.fixture-0").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("cloud.select").performClick()
            compose.onNodeWithTag("cloud.photo.fixture-0").performClick()
            compose.onNodeWithTag("cloud.download").performClick()
        compose.onNodeWithText("保存主资源").performClick()
            compose.onNodeWithText("另一页面").assertIsDisplayed()
            compose.runOnIdle { gate.complete(Unit) }
            compose.waitUntil(5000) { DownloadTransfers.rows.value.any { it.profile == profile && it.isCompleted } }
        } finally { queue.cancelPending(); workerScope.cancel(); DownloadTransfers.rows.value = DownloadTransfers.rows.value.filterNot { it.profile == profile } }
    }

    @Test fun failedWriteFromClosedPreviewLeavesNextPreviewDraftUnchanged() {
        val started = AtomicBoolean(false)
        val release = CountDownLatch(1)
        val failure = "fixture favorite request interrupted"
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            assertEquals("PATCH", chain.request().method)
            assertEquals("/v1/assets/fixture-0", chain.request().url.encodedPath)
            started.set(true)
            check(release.await(15, TimeUnit.SECONDS)) { "fixture did not release the request" }
            throw IOException(failure)
        }.build()
        val source = object : CloudGallerySource {
            override val api = BackupApi("https://backup.example.test", "fixture-token", client)
            override suspend fun page(cursor: String?, trash: Boolean, favorite: Boolean,
                album: String?, filters: CloudFilters) = RemoteLibrary.Page(listOf(cloudFixture(0), cloudFixture(2)), null)
        }
        try {
            show(source)
            val preview = compose.onNodeWithContentDescription("照片预览，点按关闭，双指缩放")
            compose.onNodeWithTag("cloud.photo.fixture-0").performClick()
            preview.performTouchInput { longClick() }
            compose.onNodeWithText("收藏").performClick()
            compose.waitUntil(5_000) { started.get() }

            preview.performClick()
            compose.onNodeWithTag("cloud.photo.fixture-2").performClick()
            preview.performTouchInput { longClick() }
            compose.onNodeWithText("添加标签").performClick()
            compose.onNode(hasSetTextAction()).performTextInput("second-draft")
            release.countDown()

            compose.waitUntil(5_000) { compose.onAllNodesWithText(failure).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("操作失败").assertDoesNotExist()
            compose.onNode(hasSetTextAction()).assertTextContains("second-draft")
            compose.onNodeWithText("取消").performClick()
            preview.assertIsDisplayed()
            preview.performClick()
            compose.onNodeWithText(failure).assertIsDisplayed()
        } finally { release.countDown() }
    }

    @Test fun tagLimitErrorIsVisibleInsidePreviewAndRetryKeepsInput() {
        val fixture = cloudFixture(0).copy(tagNames = (1..15).map { "tag-$it" })
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val listing = request.method == "GET"
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(if (listing) 200 else 400).message("Tag fixture")
                .body((if (listing) """[{"tag_id":"existing","name":"newtag"}]"""
                    else """{"code":"bad_request","message":"asset cannot have more than 16 tags","retryable":false}""").toResponseBody()).build()
        }.build()
        val source = object : CloudGallerySource {
            override val api = BackupApi("https://backup.example.test", "fixture-token", client)
            override suspend fun page(cursor: String?, trash: Boolean, favorite: Boolean,
                album: String?, filters: CloudFilters) = RemoteLibrary.Page(listOf(fixture), null)
        }
        show(source)
        compose.onNodeWithTag("cloud.photo.fixture-0").performClick()
        val preview = compose.onNodeWithContentDescription("照片预览，点按关闭，双指缩放")
        preview.performTouchInput { longClick() }
        compose.onNodeWithText("添加标签").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("newtag")
        compose.onNodeWithText("添加", useUnmergedTree = true).performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("操作失败").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("每项媒体最多添加16个标签，请先移除一个标签").assertIsDisplayed()
        compose.onNodeWithText("知道了").performClick()
        preview.assertIsDisplayed()
        preview.performTouchInput { longClick() }
        compose.onNodeWithText("添加标签").performClick()
        compose.onNode(hasSetTextAction()).assertTextContains("newtag")
    }

}
