package org.sarmg.ana

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class GallerySyncInstrumentedTest {
    @Test fun resourceSummaryRequiresAStringWithTheCurrentDigestFormat() {
        val asset = summary(UUID.randomUUID().toString())
        val resource = JSONObject().put("resource_id", UUID.randomUUID().toString())
            .put("role", "primary").put("filename", "fixture.jpg").put("mime_type", "image/jpeg")
            .put("content_path", "/fixture-content").put("content_size", 1).put("storage_encoding", "plain-v1")
        asset.put("resources", JSONArray().put(resource))
        assertThrows(IllegalStateException::class.java) { RemoteLibrary.parseAsset(asset) }
        for (invalid in listOf(JSONObject.NULL, 123)) {
            resource.put("content_blake3", invalid)
            assertThrows(IllegalStateException::class.java) { RemoteLibrary.parseAsset(asset) }
        }
        resource.put("content_blake3", "A".repeat(64))
        assertThrows(IllegalArgumentException::class.java) { RemoteLibrary.parseAsset(asset) }
        val digest = "a".repeat(64)
        resource.put("content_blake3", digest)
        assertEquals(digest, RemoteLibrary.parseAsset(asset).resources.single().contentBlake3)
    }

    @Test fun syncRequestsOneExpandedPagePerCursor() = runBlocking {
        withStore { context, profile, handle ->
            val asset = UUID.randomUUID().toString()
            val removed = UUID.randomUUID().toString()
            val tag = UUID.randomUUID().toString()
            val cursors = mutableListOf<Long>()
            val api = syncApi { after ->
                cursors += after
                when (after) {
                    0L -> page(3, true, JSONObject().put(asset, summary(asset)),
                        event(1, asset), event(2, tag, "tag"), event(3, asset))
                    3L -> page(4, false, JSONObject().put(removed, JSONObject.NULL), event(4, removed))
                    else -> error("Unexpected sync cursor: $after")
                }
            }

            val notified = mutableListOf<Long>()
            GalleryCache.synchronize(context, profile, api) { notified += sequence(handle) }
            assertEquals(listOf(3L, 4L), notified)
            assertEquals(listOf(0L, 3L), cursors)
            assertEquals(4L, sequence(handle))
        }
    }

    @Test fun missingAssetLeavesTheCommittedCursorAndIsRetried() = runBlocking {
        withStore { context, profile, handle ->
            val asset = UUID.randomUUID().toString()
            val cursors = mutableListOf<Long>()
            val api = syncApi { after ->
                cursors += after
                when (cursors.size) {
                    1 -> page(1, true, JSONObject().put(asset, summary(asset)), event(1, asset))
                    2 -> page(2, false, JSONObject(), event(2, asset))
                    3 -> page(2, false, JSONObject().put(asset, JSONObject.NULL), event(2, asset))
                    else -> error("Unexpected sync request")
                }
            }

            val failure = runCatching { GalleryCache.synchronize(context, profile, api) {} }.exceptionOrNull()
            assertEquals(RuntimeException::class.java, failure?.javaClass)
            assertEquals("native status 3: operation failed", failure?.message)
            assertEquals(1L, sequence(handle))
            GalleryCache.synchronize(context, profile, api) {}
            assertEquals(2L, sequence(handle))
            assertEquals(listOf(0L, 1L, 1L), cursors)
        }
    }

    @Test fun transportFailureAfterCommittedPageStillNotifiesGallery() = runBlocking {
        withStore { context, profile, handle ->
            val asset = UUID.randomUUID().toString()
            val cursors = mutableListOf<Long>()
            val api = syncApi { after ->
                cursors += after
                when (cursors.size) {
                    1 -> page(1, true, JSONObject().put(asset, summary(asset)), event(1, asset))
                    2 -> throw IOException("fixture connection interrupted")
                    3 -> page(1, false, JSONObject())
                    else -> error("Unexpected sync request")
                }
            }

            val notified = mutableListOf<Long>()
            suspend fun sync() = GalleryCache.synchronize(context, profile, api) { notified += sequence(handle) }
            val failure = runCatching { sync() }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertEquals(1L, sequence(handle))
            assertEquals(listOf(1L), notified)

            sync()
            assertEquals(listOf(1L), notified)
            assertEquals(listOf(0L, 1L, 1L), cursors)
        }
    }

    private suspend fun withStore(run: suspend (Context, String, Long) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "cloud-sync-").toFile()
        val isolated = object : ContextWrapper(context) {
            override fun getDataDir(): File = root
        }
        val profile = deviceProfileKey("https://backup.example.test", UUID.randomUUID().toString())
        try {
            val handle = TransferStore.open(isolated, profile).handle
            try {
                TransferStore.gallery(handle, "begin_snapshot", JSONObject().put("sequence", 0))
                TransferStore.gallery(handle, "snapshot_page", JSONObject()
                    .put("cursor", JSONObject.NULL).put("items", JSONArray()).put("next_cursor", JSONObject.NULL))
                run(isolated, profile, handle)
            } finally {
                NativeBridgeV1.close(handle)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun syncApi(response: (Long) -> JSONObject): BackupApi {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("GET", request.method)
            assertEquals("/v1/sync", request.url.encodedPath)
            assertEquals("true", request.url.queryParameter("include_assets"))
            val body = response(checkNotNull(request.url.queryParameter("after")).toLong())
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("Gallery fixture").body(body.toString().toResponseBody()).build()
        }.build()
        return BackupApi("https://backup.example.test", "fixture-token", client)
    }

    private fun sequence(handle: Long): Long = (TransferStore.gallery(handle, "state") as JSONObject)
        .getLong("sequence")

    private fun event(sequence: Long, id: String, kind: String = "asset") = JSONObject()
        .put("sequence", sequence).put("entity_kind", kind).put("entity_id", id)
        .put("operation", "upsert").put("changed_at_ms", sequence)

    private fun summary(id: String) = JSONObject()
        .put("asset_id", id).put("source_asset_id", "fixture").put("media_kind", "photo")
        .put("source_created_at_ms", 1).put("favorite", false).put("archived", false)
        .put("trashed_at_ms", JSONObject.NULL).put("tag_names", JSONArray()).put("resources", JSONArray())

    private fun page(next: Long, hasMore: Boolean, assets: JSONObject, vararg events: JSONObject) =
        JSONObject().put("next_sequence", next).put("has_more", hasMore)
            .put("assets", assets).put("events", JSONArray(events.toList()))
}
