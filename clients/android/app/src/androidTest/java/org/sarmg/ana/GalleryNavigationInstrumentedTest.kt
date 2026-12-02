package org.sarmg.ana

import android.app.UiAutomation
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.lifecycle.Lifecycle
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.ExternalResource
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class GalleryNavigationInstrumentedTest {
    @get:Rule(order = 0) val preferences = object : ExternalResource() {
        override fun before() {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val target = instrumentation.targetContext
            for (permission in MediaAccess.permissions(includePartial = false)) {
                instrumentation.uiAutomation.grantRuntimePermission(target.packageName, permission)
            }
            target.getSharedPreferences("gallery_ui", Context.MODE_PRIVATE)
                .edit().putInt("columns", 3).commit()
        }
    }
    @get:Rule(order = 1) val compose = createAndroidComposeRule<MainActivity>()
    private val context get() = compose.activity
    private val photos = mutableListOf<Uri>()

    @Before fun seedGallery() {
        repeat(40) { photos += insertPhoto(it) }
        try {
            compose.waitUntil(30_000) {
                compose.onAllNodes(hasTestTagPrefix("gallery.photo.")).fetchSemanticsNodes().isNotEmpty()
            }
        } catch (failure: Throwable) {
            // Add diagnostics without replacing a layout exception with a polling timeout.
            runCatching {
                // The collection overload defaults to depth zero, which hides the gallery's
                // count, loading/error state, selected tab and all of its media nodes.
                compose.onAllNodes(isRoot(), useUnmergedTree = true)
                    .printToLog("AnaGallerySeedFailure", maxDepth = Int.MAX_VALUE)
            }
                .onFailure { failure.addSuppressed(it) }
            runCatching {
                val target = context
                val profile = SecureConfig(target).profile
                val handle = TransferStore.open(target, profile).handle
                val nativeCount = LocalCatalog.availableIds(handle).size
                val mediaCounts = listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
                    .map { collection ->
                        target.contentResolver.query(collection, arrayOf(MediaStore.MediaColumns._ID), null, null, null)
                            ?.use { it.count } ?: -1
                    }
                // Counts and booleans only: do not log account, path or credential values.
                Log.d("AnaGallerySeedFailure", "lifecycle=${compose.activityRule.scenario.state}; " +
                    "fullMediaAccess=${LocalCatalog.hasFullAccess(target)}; " +
                    "nativeCatalogCount=$nativeCount; mediaStoreCounts=$mediaCounts; fixtureCount=${photos.size}")
            }
                .onFailure { failure.addSuppressed(it) }
            throw failure
        }
        compose.waitUntil(30_000) { compose.onNodeWithTag("gallery.filter").isEnabled() }
    }

    private fun insertPhoto(index: Int, album: String = "AnaLayoutTest"): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "layout-test-$index-${UUID.randomUUID()}.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/$album")
            put(MediaStore.Images.Media.DATE_TAKEN, if (index >= 1000) 1_800_000_000_000L else 1_750_000_000_000L + index * 86_400_000L)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = context.contentResolver.insert(collection, values)!!
        val bitmap = Bitmap.createBitmap(160, 160, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.rgb(40 + index % 150, 90, 170))
        context.contentResolver.openOutputStream(uri)!!.use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        context.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        return uri
    }

    @After fun clearFixtures() { photos.forEach { context.contentResolver.delete(it, null, null) } }

    private fun screenshot(name: String) {
        compose.waitForIdle()
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        Thread.sleep(100)
        val dir = File(context.filesDir, "layout-screenshots").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot().compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun controlsStayFixedAndSelectionActionsAreOnRight() {
        val filter = compose.onNodeWithTag("gallery.filter").fetchSemanticsNode().boundsInRoot
        compose.onNodeWithTag("gallery.select").performClick()
        val all = compose.onNodeWithTag("gallery.select-all").fetchSemanticsNode().boundsInRoot
        val cancel = compose.onNodeWithTag("gallery.cancel").fetchSemanticsNode().boundsInRoot
        assertEquals(filter.height, compose.onNodeWithTag("gallery.filter").fetchSemanticsNode().boundsInRoot.height)
        assertTrue(all.left > filter.right && cancel.left > all.left)
        assertEquals(filter.top, all.top)
        assertEquals(filter.top, cancel.top)
        val date = compose.onAllNodes(hasTestTagPrefix("gallery.date.")).fetchSemanticsNodes().first().config[androidx.compose.ui.semantics.SemanticsProperties.TestTag]
        compose.onNodeWithTag("gallery.grid").performTouchInput { swipeUp() }
        compose.onNodeWithTag("gallery.filter").assertIsDisplayed()
        assertEquals(filter.top, compose.onNodeWithTag("gallery.filter").fetchSemanticsNode().boundsInRoot.top)
        compose.onNodeWithTag(date).assertIsNotDisplayed()
        screenshot("local-selection-scrolled")
        compose.onNodeWithText("添加").assertDoesNotExist()
        compose.onNodeWithText("保存备份偏好").assertDoesNotExist()
    }

    @Test fun pinchResizesPhotosAndPreviewUsesWholeScreen() {
        val originalWidth = firstPhoto().fetchSemanticsNode().boundsInRoot.width
        pinch(2f)
        val enlargedWidth = firstPhoto().fetchSemanticsNode().boundsInRoot.width
        assertTrue(enlargedWidth > originalWidth)
        screenshot("local-enlarged")
        pinch(0.3f)
        assertTrue(firstPhoto().fetchSemanticsNode().boundsInRoot.width < enlargedWidth)
        repeat(3) { pinch(0.3f) }
        val minimumWidth = firstPhoto().fetchSemanticsNode().boundsInRoot.width
        assertTrue(minimumWidth < originalWidth)
        pinch(0.3f)
        assertEquals(minimumWidth, firstPhoto().fetchSemanticsNode().boundsInRoot.width, 1f)
        screenshot("local-reduced")
        repeat(3) { pinch(4f) }
        val maximumWidth = firstPhoto().fetchSemanticsNode().boundsInRoot.width
        assertTrue(maximumWidth > originalWidth * 2.5f)
        pinch(2f)
        assertEquals(maximumWidth, firstPhoto().fetchSemanticsNode().boundsInRoot.width, 1f)
        firstPhoto().performClick()
        compose.onNodeWithContentDescription("照片预览，点按关闭，双指缩放").assertIsDisplayed()
        screenshot("full-screen-photo")
    }

    @Test fun rotatingPhotoPreviewKeepsThePhotoAndGalleryPosition() {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        fun rotate(rotation: Int, orientation: Int) {
            assertTrue(automation.setRotation(rotation))
            compose.waitUntil(10_000) { context.resources.configuration.orientation == orientation }
        }
        try {
            rotate(UiAutomation.ROTATION_FREEZE_0, Configuration.ORIENTATION_PORTRAIT)
            val uri = photos[19]
            val tag = galleryTag(uri, MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
            val name = requireNotNull(context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                null, null, null)).use { cursor ->
                assertTrue(cursor.moveToFirst()); cursor.getString(0)
            }
            val frame = hasContentDescription("照片预览，点按关闭，双指缩放")
            val image = hasContentDescription(name) and hasAnyAncestor(frame)
            val grid = compose.onNodeWithTag("gallery.grid")
            grid.performScrollToKey(tag.removePrefix("gallery.photo."))
            fun scrollPosition(): Float {
                val range = grid.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
                return compose.runOnIdle { range.value() }
            }
            val portrait = grid.fetchSemanticsNode().boundsInRoot
            val anchor = scrollPosition()
            assertTrue(anchor > 0f)
            compose.onNodeWithTag(tag).assertIsDisplayed().performClick()
            compose.waitUntil(10_000) {
                compose.onAllNodes(image, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            pinch(2f, compose.onNode(frame))

            rotate(UiAutomation.ROTATION_FREEZE_90, Configuration.ORIENTATION_LANDSCAPE)
            compose.waitUntil(10_000) {
                compose.onAllNodes(frame).fetchSemanticsNodes().any { it.boundsInRoot.width > it.boundsInRoot.height }
            }
            compose.onNode(image, useUnmergedTree = true).assertIsDisplayed()
            compose.onNode(frame).performClick().assertDoesNotExist()
            val activity = context
            try {
                // Compose can remove the dialog node before Android returns focus to the activity window.
                compose.waitUntil(5_000) {
                    compose.runOnIdle {
                        activity.lifecycle.currentState == Lifecycle.State.RESUMED && activity.hasWindowFocus()
                    }
                }
                val landscape = grid.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertTrue("Expected the gallery itself to relayout in landscape: $portrait -> $landscape",
                    landscape.width > portrait.width && landscape.height < portrait.height)
                // The estimated scroll distance changes when the grid reflows; the same media key must be visible.
                assertTrue("Gallery reset to the start", scrollPosition() > 0f)
                compose.onNodeWithTag(tag).assertIsDisplayed()
                compose.onNodeWithTag(galleryTag(photos.last(), MediaStore.Images.Media.EXTERNAL_CONTENT_URI)).assertIsNotDisplayed()
            } catch (failure: Throwable) {
                runCatching {
                    val focused = compose.runOnIdle { activity.hasWindowFocus() }
                    val target = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().map { it.boundsInRoot }
                    val tiles = compose.onAllNodes(hasTestTagPrefix("gallery.photo.")).fetchSemanticsNodes().take(12).map {
                        "${it.config.getOrNull(SemanticsProperties.TestTag)} ${it.boundsInRoot}"
                    }
                    Log.d("AnaRotationReturn", "focus=$focused; anchor=$anchor; target=$tag $target; tiles=$tiles")
                    Log.d("AnaRotationReturn", "grid=${grid.fetchSemanticsNode().boundsInRoot}; scroll=${scrollPosition()}")
                }.onFailure { failure.addSuppressed(it) }
                throw failure
            }
        } finally {
            try { rotate(UiAutomation.ROTATION_FREEZE_0, Configuration.ORIENTATION_PORTRAIT) }
            finally { automation.setRotation(UiAutomation.ROTATION_UNFREEZE) }
        }
    }

    @Test fun openPhotoPreviewUsesRefreshedMediaStoreDisplayName() {
        val uri = photos.last()
        val tag = galleryTag(uri, MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
        val resolver = context.contentResolver
        fun providerName() = requireNotNull(resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
            null, null, null)).use { cursor ->
            assertTrue(cursor.moveToFirst())
            cursor.getString(0)
        }
        val previewFrame = hasContentDescription("照片预览，点按关闭，双指缩放")
        fun previewNamed(name: String) = hasContentDescription(name) and hasAnyAncestor(previewFrame)

        val before = providerName()
        compose.onNodeWithTag("gallery.grid").performScrollToNode(hasTestTag(tag))
        compose.onNodeWithTag(tag).performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodes(previewNamed(before), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }

        val renamed = "renamed-preview-${UUID.randomUUID()}.png"
        assertEquals(1, resolver.update(uri, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, renamed)
        }, null, null))
        assertEquals(renamed, providerName())
        val updatedTile = hasTestTag(tag) and hasContentDescription("照片，$renamed")
        compose.waitUntil(30_000) {
            compose.onAllNodes(updatedTile, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitUntil(10_000) {
            compose.onAllNodes(previewNamed(renamed), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNode(previewFrame).assertIsDisplayed()
        compose.onNode(previewNamed(before), useUnmergedTree = true).assertDoesNotExist()
    }

    private fun firstPhoto(): SemanticsNodeInteraction = compose.onAllNodes(hasTestTagPrefix("gallery.photo.")).onFirst()

    @Test fun videoOpensFullScreenPausedAndSupportsSeekingSpeedAndBackupSelection() {
        val name = "video-preview-${UUID.randomUUID()}.mp4"
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = context.contentResolver.insert(collection, ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/AnaLayoutTest")
            put(MediaStore.Video.Media.DATE_TAKEN, 1_900_000_000_000L)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        })!!
        photos += uri
        InstrumentationRegistry.getInstrumentation().context.assets.open("video-preview.mp4").use { input ->
            context.contentResolver.openOutputStream(uri)!!.use { output -> input.copyTo(output) }
        }
        context.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
        // Lazy grids compose visible rows only; wait for catalog refresh before locating the video.
        compose.waitUntil(30_000) { compose.onAllNodesWithText("共 41 项").fetchSemanticsNodes().isNotEmpty() }
        val tag = galleryTag(uri, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
        compose.onNodeWithTag("gallery.grid").performScrollToNode(hasTestTag(tag))
        compose.onNodeWithTag(tag).assertIsDisplayed().performClick()
        compose.waitUntil(15_000) { compose.onAllNodesWithContentDescription("播放").fetchSemanticsNodes().isNotEmpty() }
        val viewport = compose.onNodeWithTag("video.preview").fetchSemanticsNode().boundsInRoot
        assertEquals(context.resources.displayMetrics.widthPixels.toFloat(), viewport.width, 1f)
        assertEquals(context.resources.displayMetrics.heightPixels.toFloat(), viewport.height, 1f)
        compose.onNodeWithText(name).assertDoesNotExist()
        compose.onNodeWithText("状态待确认").assertDoesNotExist()
        compose.onNodeWithText("不再自动备份此项目").assertDoesNotExist()
        compose.onNodeWithTag("video.progress").assertIsDisplayed()
        compose.onNodeWithTag("video.speed").performClick()
        compose.onNodeWithText("1.5×").performClick()
        compose.onNodeWithTag("video.speed").assertTextContains("1.5×")
        // Changing speed while paused must not start playback.
        compose.onNodeWithContentDescription("播放").assertIsDisplayed()
        val progress = compose.onNodeWithTag("video.progress")
        progress.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { set -> assertTrue(set(6_000f)) }
        compose.waitUntil(5_000) {
            progress.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.ProgressBarRangeInfo].current >= 5_500f
        }
        screenshot("video-fullscreen-paused")
        compose.onNodeWithContentDescription("播放").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription("暂停").fetchSemanticsNodes().isNotEmpty() }
        compose.waitUntil(5_000) {
            progress.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.ProgressBarRangeInfo].current > 6_500f
        }
        compose.onNodeWithContentDescription("暂停").performClick()
        compose.onNodeWithTag("video.backup").performClick()
        compose.onNodeWithTag("video.backup").assertTextContains("已选择")
        compose.onNodeWithContentDescription("播放").performClick()
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription("播放").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("video.close").performClick()
        compose.onNodeWithTag("video.preview").assertDoesNotExist()
        compose.onNodeWithTag("gallery.grid").performScrollToIndex(0)
        compose.onNodeWithText("已选 1 项").assertIsDisplayed()
        compose.onNodeWithTag("gallery.cancel").performClick()
        compose.onNodeWithText("已选 1 项").assertDoesNotExist()
        compose.onNodeWithTag("gallery.select").assertIsDisplayed().performClick()
        compose.onNodeWithText("已选 0 项").assertIsDisplayed()
    }

    private fun pinch(scale: Float, target: SemanticsNodeInteraction = compose.onNodeWithTag("gallery.grid")) {
        target.performTouchInput {
            val midpoint = center
            val distance = 80f
            down(0, midpoint - Offset(distance, 0f)); down(1, midpoint + Offset(distance, 0f))
            for (step in 1..12) {
                val delta = distance * (1f + (scale - 1f) * step / 12f)
                moveTo(0, midpoint - Offset(delta, 0f), delayMillis = 16)
                moveTo(1, midpoint + Offset(delta, 0f), delayMillis = 16)
            }
            up(0); up(1)
        }
        compose.waitForIdle()
    }

    @Test fun nativeLoginAndImmediateSettingsRemainReachable() {
        compose.onNodeWithTag("gallery.backup").performClick()
        val field = compose.onNodeWithTag("account.server").fetchSemanticsNode().boundsInRoot
        val cancel = compose.onNodeWithTag("account.cancel").fetchSemanticsNode().boundsInRoot
        val submit = compose.onNodeWithTag("account.submit").fetchSemanticsNode().boundsInRoot
        assertEquals(cancel.width, submit.width, 1f)
        assertEquals(cancel.top, submit.top)
        assertEquals(field.left, cancel.left, 1f)
        assertEquals(field.right, submit.right, 1f)
        screenshot("native-login-default")
        compose.onNodeWithTag("account.server").assertIsDisplayed().performTextInput("http://example.com/library")
        compose.onNodeWithTag("account.username").performTextInput("test-user")
        compose.onNodeWithTag("account.password").performTextInput("test-password")
        compose.onNodeWithTag("account.submit").performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("请输入 HTTP 或 HTTPS 服务器根地址，例如 https://backup.example.com").fetchSemanticsNodes().isNotEmpty()
        }
        screenshot("native-login")
        compose.onNodeWithTag("account.cancel").performClick()
        compose.onNodeWithText("设置").performClick()
        compose.onNodeWithText("保存备份偏好").assertDoesNotExist()
        compose.onNodeWithText("登录 / 切换账户").assertDoesNotExist()
        compose.onNodeWithText("尚未登录").performClick()
        compose.onNodeWithTag("account.cancel").performClick()
        val before = SecureConfig(context).settingsSnapshot().preferences.charging
        // The native switch is the third toggle in the preference list.
        compose.onAllNodes(isToggleable())[2].performClick()
        assertEquals(!before, SecureConfig(context).settingsSnapshot().preferences.charging)
        compose.onNodeWithText("本地").performClick()
        compose.onNodeWithText("设置").performClick()
        assertEquals(!before, SecureConfig(context).settingsSnapshot().preferences.charging)
        compose.onAllNodes(isToggleable())[2].performClick()
        compose.onNodeWithText("仅相机目录").assertDoesNotExist()
        compose.onNodeWithTag("settings.list").performScrollToNode(hasText("自动备份相册"))
        compose.onNodeWithText("自动备份相册").performClick()
        compose.onNodeWithTag("settings.list").performScrollToNode(hasText("仅相机目录"))
        compose.onNodeWithText("仅相机目录").assertIsDisplayed()
        val cameraOnly = SecureConfig(context).settingsSnapshot().preferences.camera
        val cameraSwitch = compose.onNode(hasText("仅相机目录") and isToggleable())
        if (cameraOnly) cameraSwitch.performClick()
        try {
            // Expanding starts the real MediaStore read without pressing refresh.
            compose.waitUntil(10_000) {
                compose.onAllNodesWithText("AnaLayoutTest", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            val extraAlbum = "AnaSettingsTest-${UUID.randomUUID()}"
            photos += insertPhoto(41, extraAlbum)
            compose.onNodeWithTag("settings.list").performScrollToNode(hasText("选择可访问的相册"))
            compose.onNodeWithText("选择可访问的相册").performClick()
            compose.waitUntil(10_000) {
                compose.onAllNodesWithText(extraAlbum, substring = true).fetchSemanticsNodes().isNotEmpty()
            }
        } finally {
            if (cameraOnly) {
                compose.onNodeWithTag("settings.list").performScrollToNode(hasText("仅相机目录"))
                cameraSwitch.performClick()
            }
        }
        compose.onNodeWithTag("settings.list").performScrollToNode(hasText("自动备份相册"))
        compose.onNodeWithText("自动备份相册").performClick()
        compose.onNodeWithText("仅相机目录").assertDoesNotExist()
        compose.onNodeWithTag("settings.list").performScrollToIndex(0)
        compose.onNodeWithText("照片权限设置").assertIsDisplayed()
        screenshot("settings")
        compose.onNodeWithText("照片权限设置").performClick()
        compose.waitUntil(10_000) {
            InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow?.packageName?.toString() == "com.android.settings"
        }
        // Leave the external Settings activity before this test disposes its own activity.
        assertTrue(InstrumentationRegistry.getInstrumentation().uiAutomation.performGlobalAction(
            android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
        compose.waitUntil(10_000) {
            InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow?.packageName?.toString() == context.packageName &&
                compose.activityRule.scenario.state == Lifecycle.State.RESUMED
        }
        compose.onNodeWithTag("settings.list").assertIsDisplayed()
        compose.onNodeWithText("本地").performClick()
        compose.onNodeWithTag("gallery.grid").assertIsDisplayed()
    }

    @Test fun mediaStoreChangesAutomaticallyRefreshGallery() {
        compose.waitUntil(30_000) { compose.onAllNodesWithText("共 40 项").fetchSemanticsNodes().isNotEmpty() }
        val uri = insertPhoto(50); photos += uri
        compose.waitUntil(30_000) { compose.onAllNodesWithText("共 41 项").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, context.contentResolver.delete(uri, null, null))
        photos.remove(uri)
        compose.waitUntil(30_000) { compose.onAllNodesWithText("共 40 项").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun completeDirectoryScrollsPastPageBoundariesAndKeepsPositionAcrossRefresh() {
        repeat(321) { photos += insertPhoto(1000 + it) }
        compose.waitUntil(30_000) { compose.onAllNodesWithText("共 361 项").fetchSemanticsNodes().isNotEmpty() }
        compose.waitUntil(30_000) { compose.onNodeWithTag("gallery.filter").isEnabled() }
        compose.onNodeWithText("加载更多").assertDoesNotExist()
        val oldest = galleryTag(photos.first(), MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
        compose.onNodeWithTag("gallery.grid").performScrollToNode(hasTestTag(oldest))
        compose.onNodeWithTag(oldest).assertIsDisplayed()
        val position = compose.onNodeWithTag(oldest).fetchSemanticsNode().boundsInRoot.top
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitUntil(30_000) { compose.onNodeWithTag("gallery.filter").isEnabled() }
        compose.onNodeWithTag(oldest).assertIsDisplayed()
        assertEquals(position, compose.onNodeWithTag(oldest).fetchSemanticsNode().boundsInRoot.top, 2f)
        photos += insertPhoto(1400)
        compose.waitUntil(30_000) { compose.onNodeWithTag("gallery.filter").isEnabled() }
        compose.onNodeWithTag(oldest).assertIsDisplayed()
        compose.onNodeWithTag("gallery.grid").performScrollToIndex(0)
        compose.waitUntil(30_000) { compose.onAllNodesWithText("共 362 项").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("gallery.select").performClick()
        compose.onNodeWithTag("gallery.select-all").performClick()
        compose.waitUntil(30_000) { compose.onAllNodesWithText("已选 362 项").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("加载更多").assertDoesNotExist()
    }

    private fun galleryTag(inserted: Uri, collection: Uri): String =
        "gallery.photo.${ContentUris.withAppendedId(collection, ContentUris.parseId(inserted))}"

    private fun hasTestTagPrefix(prefix: String) = SemanticsMatcher("tag starts with $prefix") {
        it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.TestTag)?.startsWith(prefix) == true
    }
    private fun SemanticsNodeInteraction.isEnabled(): Boolean =
        fetchSemanticsNode().config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Disabled) == null
}
