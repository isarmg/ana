package org.sarmg.ana

import android.content.ContentUris
import android.content.ContentValues
import android.graphics.Bitmap
import android.net.Uri
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class LocalGalleryRefreshInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun resumeRefreshesUnbackedMembershipAfterAReceiptWithoutMediaStoreChanges() {
        val context = compose.activity
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        for (permission in MediaAccess.permissions(includePartial = false)) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, permission)
        }
        val server = "https://fixture.example.com"
        val device = UUID.randomUUID().toString()
        val session = TransferStore.bindAccount(context, server, UUID.randomUUID().toString(), device)
        val profile = session.profile
        val handle = session.handle
        val resolver = context.contentResolver
        val file = File.createTempFile("gallery-receipt-", ".png", context.cacheDir)
        var photo: Uri? = null
        try {
            val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
            try { file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
            finally { bitmap.recycle() }
            val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val inserted = requireNotNull(resolver.insert(collection, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.DATE_TAKEN, 1_900_000_000_000L)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            })).also { photo = it }
            requireNotNull(resolver.openOutputStream(inserted)).use { output -> file.inputStream().use { it.copyTo(output) } }
            assertEquals(1, resolver.update(inserted, ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }, null, null))
            val sourceId = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, ContentUris.parseId(inserted)).toString()
            val tag = "gallery.photo.$sourceId"
            val config = isolatedConfig(context)
            val connection = config.connection().copy(profile = profile)
            compose.setContent {
                AppTheme { LocalGalleryScreen(context, config, connection, {}, {}, { error(it) }) }
            }
            val filter = hasTestTag("gallery.filter") and isEnabled()
            fun ready() = compose.onAllNodes(filter).fetchSemanticsNodes().isNotEmpty()
            fun showsPhoto() = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
            compose.waitUntil(30_000) { ready() && showsPhoto() }
            compose.onNode(filter).performClick()
            compose.onNodeWithText("仅未备份 / 待确认").performClick()
            compose.waitUntil(30_000) { ready() && showsPhoto() }
            compose.onNodeWithText("清除筛选").assertIsDisplayed()

            val scenario = compose.activityRule.scenario
            scenario.moveToState(Lifecycle.State.CREATED)
            val versionColumns = arrayOf(MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.GENERATION_MODIFIED)
            val version = requireNotNull(resolver.query(inserted, versionColumns, null, null, null))
                .use { MediaSourceVersion.read(it) }
            val media = LocalCatalog.items(handle, listOf(sourceId)).single()
            val modified = media.getLong("modified_ms")
            TransferStore.gallery(handle, "declare_resources", JSONObject().put("source_id", sourceId)
                .put("modified_ms", modified).put("originals", 1))
            MediaScanner(context).enqueue(handle, sourceId, sourceId, "photo", "primary", file, file.name,
                "image/png", media.getLong("created_ms"), modified, JSONObject(), false)
            val job = MobileContractV1.requireEnvelope(NativeBridgeV1.next(handle, session.paths.staging.path)).getJSONObject("value")
            val receipt = JSONObject(job.getJSONObject("request").toString())
                .put("asset_id", UUID.randomUUID().toString()).put("resource_id", UUID.randomUUID().toString())
            TransferStore.receipt(handle, job, receipt)
            // Other provider activity can advance the volume watermark without changing this photo.
            val reconciled = LocalCatalog.refresh(context, handle, profile)
            assertTrue(reconciled == null || sourceId in reconciled.sources)
            assertEquals("complete", LocalCatalog.items(handle, listOf(sourceId)).single().getString("backup_state"))

            scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitUntil(30_000) { ready() && !showsPhoto() }
            compose.onAllNodesWithText("清除筛选").onFirst().assertIsDisplayed()
            assertTrue(LocalCatalog.hasFullAccess(context))
            version.requireUnchanged(context, inserted)
        } finally {
            compose.activityRule.scenario.close()
            NativeBridgeV1.close(handle)
            photo?.let { resolver.delete(it, null, null) }
            file.delete()
            session.paths.database.parentFile?.deleteRecursively()
            session.paths.staging.parentFile?.deleteRecursively()
        }
    }
}
