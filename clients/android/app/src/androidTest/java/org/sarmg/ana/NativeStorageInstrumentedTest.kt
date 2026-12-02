package org.sarmg.ana

import android.content.ContentUris
import android.content.ContentValues
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.net.Uri
import android.provider.MediaStore
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.UUID

/** Actual JNI and Android sandbox: no mocked native results or production data. */
@RunWith(AndroidJUnit4::class)
class NativeStorageInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var root: File

    @Before fun setUp() {
        root = File(context.dataDir.canonicalFile, "native-test-${UUID.randomUUID()}")
        Os.mkdir(root.path, 0x1c0)
    }

    @After fun tearDown() {
        // Tests unlink their synthetic symlinks before deleting this isolated fixture.
        Os.chmod(root.path, 0x1c0)
        root.deleteRecursively()
    }

    private fun storage(dataRoot: File = root): NativeStorage.Paths =
        NativeStorage.prepare(object : ContextWrapper(context) {
            override fun getDataDir(): File = dataRoot
        })

    private fun open(paths: NativeStorage.Paths): Long = NativeBridgeV1.open(
        paths.database.path,
        MobileContractV1.putIdentity(JSONObject()).put("part_size", 16).toString(),
    )

    @Test fun automaticScanCollectsAlbumMembersDespiteIndividualPreparationFailure() = runBlocking {
        val resolver = context.contentResolver
        val album = "AnaScan-${UUID.randomUUID()}"
        val photos = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val videos = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val inserted = mutableListOf<Uri>()
        val paths = storage()
        val handle = open(paths)
        val scanner = MediaScanner(context)

        fun insert(collection: Uri, name: String, mime: String, write: (OutputStream) -> Unit): Uri {
            val uri = requireNotNull(resolver.insert(collection, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/$album")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }))
            inserted += uri
            requireNotNull(resolver.openOutputStream(uri)).use(write)
            assertEquals(1, resolver.update(uri, ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }, null, null))
            return uri
        }

        fun photo(name: String) = insert(photos, name, "image/png") { output ->
            val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
            try { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) }
            finally { bitmap.recycle() }
        }

        fun mergedId(collection: Uri, uri: Uri): String = ContentUris.withAppendedId(collection, ContentUris.parseId(uri)).toString()

        fun queueExisting(id: String, kind: String, mime: String) {
            val columns = arrayOf(MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.SIZE)
            val (modified, size) = requireNotNull(resolver.query(Uri.parse(id), columns, null, null, null)).use {
                check(it.moveToFirst() && !it.isNull(0))
                val size = if (it.isNull(1)) 1L else it.getLong(1).coerceAtLeast(1L)
                (it.getLong(0) * 1_000L) to size
            }
            val file = File(root, "queued-$kind")
            // A queued record only needs the provider's reported version and size for this scan.
            RandomAccessFile(file, "rw").use { it.setLength(size) }
            Os.chmod(file.path, 0x180)
            TransferStore.enqueueResource(handle, id, id, kind, "primary", file, file.name, mime, modified, modified, JSONObject(), false)
            TransferStore.enqueueResource(handle, id, "$id#thumbnail-v1", kind, "thumbnail", file, file.name, "image/jpeg",
                modified, modified, JSONObject(), false)
        }

        try {
            val photo = photo("scan.png")
            val excluded = photo("excluded.png")
            val video = insert(videos, "scan.mp4", "video/mp4") { output ->
                InstrumentationRegistry.getInstrumentation().context.assets.open("video-preview.mp4").use { it.copyTo(output) }
            }
            val bucket = requireNotNull(resolver.query(photo, arrayOf(MediaStore.MediaColumns.BUCKET_ID), null, null, null)).use {
                check(it.moveToFirst())
                requireNotNull(it.getString(0))
            }
            val photoId = mergedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, photo)
            val videoId = mergedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, video)
            queueExisting(photoId, "photo", "image/png")
            queueExisting(videoId, "video", "video/mp4")
            TransferStore.gallery(handle, "exclude", JSONObject()
                .put("source_id", mergedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, excluded)).put("excluded", true))

            val options = ScanOptions(true, true, false, setOf(bucket))
            val result = scanner.scan(handle, paths.staging, options,
                checkCurrent = { error("Previously queued media entered staging") },
                drain = { error("Previously queued media created new upload work") })
            assertNull(result.collectionError)
            assertFalse(result.limitReached)
            assertEquals(setOf(bucket), result.albums.keys)
            val scanned = result.albums.getValue(bucket)
            assertEquals(album, scanned.name)
            assertEquals(listOf(photoId, videoId), scanned.sourceAssetIds.toList())

            val unavailableUri = photo("unavailable.png")
            val unavailable = mergedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, unavailableUri)
            var checks = 0
            val partial = scanner.scan(handle, paths.staging, options, checkCurrent = {
                if (++checks == 2) throw IOException("Fixture staging unavailable")
            }, drain = { error("Unprepared media entered upload queue") })
            assertEquals(2, checks)
            assertNull(partial.collectionError)
            assertEquals(setOf(photoId, videoId, unavailable), partial.albums.getValue(bucket).sourceAssetIds)

            // An automatic scan can reclaim a source already queued by a cancelled manual batch.
            // The native queue keeps the original file and discards the redundant new copy.
            val batch = UUID.randomUUID().toString()
            val source = JSONObject().put("uri", unavailable).put("source_id", unavailable)
            val item = JSONObject().put("id", "selection").put("source", source.toString())
            TransferStore.command(handle, "create_batch", JSONObject().put("id", batch)
                .put("items", JSONArray().put(item)))
            val columns = arrayOf(MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.GENERATION_MODIFIED)
            val version = requireNotNull(resolver.query(unavailableUri, columns, null, null, null)).use(MediaSourceVersion::read)
            val thumbnailId = "$unavailable#thumbnail-v1"
            SelectedMedia.prepare(context, handle, paths.staging, batch, item, checkCurrent = {})
            assertFalse(NativeBridgeV1.needs(handle, unavailable, unavailable, version.modifiedMs))
            assertFalse(NativeBridgeV1.needs(handle, unavailable, thumbnailId, version.modifiedMs))
            TransferStore.command(handle, "cancel_batch", JSONObject().put("batch_id", batch))
            assertTrue(NativeBridgeV1.needs(handle, unavailable, unavailable, version.modifiedMs))

            scanner.scan(handle, paths.staging, options, checkCurrent = {}, drain = {})

            assertFalse(NativeBridgeV1.needs(handle, unavailable, unavailable, version.modifiedMs))
            assertFalse(NativeBridgeV1.needs(handle, unavailable, thumbnailId, version.modifiedMs))
        } finally {
            NativeBridgeV1.close(handle)
            inserted.forEach { resolver.delete(it, null, null) }
        }
    }

    @Test fun gallerySourceIdsCrossPageBoundariesAndKeepCommittedVisibility() {
        val handle = open(storage())
        fun item(source: String, kind: String) = JSONObject().put("source_id", source).put("name", "fixture")
            .put("media_kind", kind).put("album_id", "fixture").put("created_ms", 1).put("modified_ms", 1)
            .put("size", 1).put("descriptor", "{}")
        try {
            val photos = (0 until 1000).map { "content://media/external/images/media/$it" }
            val video = "content://media/external/video/media/1"
            val retained = photos.first()
            val removed = photos.last()
            val newVideo = "content://media/external/video/media/2"
            for (page in photos.chunked(200)) {
                TransferStore.gallery(handle, "patch_catalog", JSONObject().put("items", JSONArray(page.map { item(it, "photo") }))
                    .put("removed_source_ids", JSONArray()))
            }
            assertEquals(photos.toSet(), LocalCatalog.availableIds(handle))
            TransferStore.gallery(handle, "patch_catalog", JSONObject().put("items", JSONArray().put(item(video, "video")))
                .put("removed_source_ids", JSONArray()))
            TransferStore.gallery(handle, "exclude", JSONObject().put("source_id", removed).put("excluded", true))
            val committed = (photos + video).toSet()
            assertEquals(committed, LocalCatalog.availableIds(handle))

            TransferStore.gallery(handle, "begin_catalog")
            TransferStore.gallery(handle, "catalog", JSONObject().put("items", JSONArray()
                .put(item(retained, "photo")).put(item(newVideo, "video"))))
            assertEquals(committed, LocalCatalog.availableIds(handle))
            TransferStore.gallery(handle, "finish_catalog")
            assertEquals(setOf(retained, newVideo), LocalCatalog.availableIds(handle))
            assertEquals(true, TransferStore.gallery(handle, "is_excluded", JSONObject().put("source_id", removed)))
        } finally { NativeBridgeV1.close(handle) }
    }

    @Test fun galleryDirectoryCrossesNativePageBoundaryAndRefreshesFilteredDetails() = runBlocking {
        val paths = storage()
        val handle = open(paths)
        try {
            val total = 16_003
            catalog(handle, total)
            val expected = (0 until total).reversed().map { "media-$it" }
            val directory = checkNotNull(LocalCatalog.directory(handle, null, null, false))
            assertEquals(expected, directory.entries.map { it.id })
            assertEquals(total - 1, directory.positions["media-0"])
            assertEquals(directory.entries, directory.days.values.flatten())
            val visibleIds = listOf("media-16002", "media-16000", "media-0")
            val details = LocalCatalog.items(handle, visibleIds + "missing")
            assertEquals(visibleIds, details.map { it.getString("source_id") })
            assertTrue(details.all { it.getString("backup_state") == "unknown" })

            val backed = "media-6"
            val source = File(root, "gallery-fixture.mp4").apply { writeText("fixture"); Os.chmod(path, 0x180) }
            TransferStore.command(handle, "bind", JSONObject().put("server", "https://backup.example.com")
                .put("account_id", UUID.randomUUID().toString()).put("device_id", UUID.randomUUID().toString()))
            TransferStore.gallery(handle, "declare_resources", JSONObject().put("source_id", backed)
                .put("modified_ms", 6_000).put("originals", 1))
            TransferStore.enqueueResource(handle, backed, "original", "video", "primary", source, source.name,
                "video/mp4", 6_000, 6_000, JSONObject(), false)
            val job = MobileContractV1.requireEnvelope(NativeBridgeV1.next(handle, paths.staging.path)).getJSONObject("value")
            val receipt = JSONObject(job.getJSONObject("request").toString())
                .put("asset_id", UUID.randomUUID().toString()).put("resource_id", UUID.randomUUID().toString())
            TransferStore.receipt(handle, job, receipt)
            assertEquals("complete", LocalCatalog.items(handle, listOf(backed)).single().getString("backup_state"))

            val expectedVideos = (0 until total).reversed().filter { it % 6 == 0 }.map { "media-$it" }
            val allVideos = checkNotNull(LocalCatalog.directory(handle, "a", "video", false))
            assertEquals(expectedVideos, allVideos.entries.map { it.id })
            val videos = checkNotNull(LocalCatalog.directory(handle, "a", "video", true))
            assertTrue(videos.entries.all { it.kind == "video" })
            assertEquals(expectedVideos - backed, videos.entries.map { it.id })

            TransferStore.gallery(handle, "patch_catalog", JSONObject().put("items", JSONArray())
                .put("removed_source_ids", JSONArray().put("media-0")))
            val refreshed = checkNotNull(LocalCatalog.directory(handle, null, null, false))
            assertEquals(expected.dropLast(1), refreshed.entries.map { it.id })
            assertTrue(LocalCatalog.items(handle, listOf("media-0")).isEmpty())
        } finally { NativeBridgeV1.close(handle) }
    }

    @Test fun galleryDirectoryPreservesOversizedRowsAndNativeTieOrder() = runBlocking {
        val handle = open(storage())
        fun item(id: String, name: String, time: Long) = JSONObject().put("source_id", id).put("name", name)
            .put("media_kind", "photo").put("album_id", "a").put("created_ms", time).put("modified_ms", 1)
            .put("size", 1).put("descriptor", "{}")
        fun patch(vararg items: JSONObject) {
            TransferStore.gallery(handle, "patch_catalog", JSONObject().put("items", JSONArray(items.toList()))
                .put("removed_source_ids", JSONArray()))
        }
        try {
            val name = "开头" + "x".repeat(8 * 1024 * 1024) + "结尾📸"
            val bmp = "\uE000"
            val supplementary = "\uD800\uDC00"
            patch(item(supplementary, "historical", 1), item(bmp, "historical", 1), item("a", name, 1))

            val page = TransferStore.gallery(handle, "local_index_page", JSONObject().put("unbacked", false)) as JSONObject
            val next = JSONObject().put("unbacked", false).put("revision", page.getString("revision"))
            if (page.has("next")) next.put("after", page.getLong("next"))
            patch(item("new", "newest", 86_400_000L))
            val stale = TransferStore.gallery(handle, "local_index_page", next) as JSONObject
            assertTrue(stale.getBoolean("stale"))
            assertFalse(stale.has("rows"))

            val updated = checkNotNull(LocalCatalog.directory(handle, null, null, false))
            assertEquals(listOf("new", "a", bmp, supplementary), updated.entries.map { it.id })
            assertEquals(listOf("day-1970-01-02", "new", "day-1970-01-01", "a", bmp, supplementary),
                updated.grid.map { it.key })
            assertEquals(mapOf("new" to 0, "a" to 1, bmp to 2, supplementary to 3), updated.positions)
            assertEquals(listOf("1970-01-02", "1970-01-01"), updated.days.keys.toList())
            assertEquals(listOf(listOf("new"), listOf("a", bmp, supplementary)),
                updated.days.values.map { entries -> entries.map { it.id } })
            assertTrue("The oversized row name must remain exact", name == updated.entries[1].name)
        } finally { NativeBridgeV1.close(handle) }
    }

    private fun catalog(handle: Long, count: Int) {
        TransferStore.gallery(handle, "begin_catalog")
        (0 until count).chunked(200).forEach { indices ->
            val items = indices.map { index ->
                JSONObject().put("source_id", "media-$index").put("name", "media-$index")
                    .put("media_kind", if (index % 3 == 0) "video" else "photo")
                    .put("album_id", if (index % 2 == 0) "a" else "b")
                    .put("created_ms", index * 1000L).put("modified_ms", index * 1000L)
                    .put("size", 0).put("descriptor", "{}")
            }
            TransferStore.gallery(handle, "catalog", JSONObject().put("items", JSONArray(items)))
        }
        TransferStore.gallery(handle, "finish_catalog")
    }

    @Test fun prepareUploadAndReopenActualDatabase() {
        val paths = storage()
        val source = File(root, "source.jpg")
        val sourceId = "fixture-asset"
        val resourceId = "fixture-resource"
        val bytes = ByteArray(39) { it.toByte() }
        source.writeBytes(bytes)
        Os.chmod(source.path, 0x180)
        val input = MobileContractV1.putIdentity(JSONObject())
            .put("source_asset_id", sourceId)
            .put("source_resource_id", resourceId)
            .put("media_kind", "photo")
            .put("role", "primary")
            .put("file_path", source.path)
            .put("filename", "source.jpg")
            .put("mime_type", "image/jpeg")
            .put("source_created_at_ms", 1)
            .put("modified_ms", 1)
            .put("source_size", source.length())
            .put("metadata_json", JSONObject.NULL)
            .put("remove_source_after_prepare", false)
        // Model shared Android ancestors: traversal is allowed but listing is not.
        Os.chmod(root.path, 0x49) // 0111
        val server = "https://backup.example.com"
        val account = UUID.randomUUID().toString()
        val device = UUID.randomUUID().toString()
        fun hasPendingUpload(handle: Long) = TransferStore.command(handle, "has_pending_upload") as Boolean
        fun backupState(handle: Long) = LocalCatalog.items(handle, listOf(sourceId)).single().getString("backup_state")
        val handle = open(paths)
        val (prepared, receipt) = try {
            TransferStore.command(handle, "bind", JSONObject().put("server", server)
                .put("account_id", account).put("device_id", device))
            val item = JSONObject().put("source_id", sourceId).put("name", source.name).put("media_kind", "photo")
                .put("album_id", "fixture").put("created_ms", 1).put("modified_ms", 1)
                .put("size", bytes.size).put("descriptor", "{}")
            TransferStore.gallery(handle, "patch_catalog", JSONObject().put("items", JSONArray().put(item))
                .put("removed_source_ids", JSONArray()))
            TransferStore.gallery(handle, "declare_resources", JSONObject().put("source_id", sourceId)
                .put("modified_ms", 1).put("originals", 1))
            assertFalse(hasPendingUpload(handle))
            MobileContractV1.requireEnvelope(NativeBridgeV1.enqueue(handle, input.toString()))
            assertTrue(hasPendingUpload(handle))
            val job = MobileContractV1.requireEnvelope(NativeBridgeV1.next(handle, paths.staging.path))
                .getJSONObject("value")
            val jobId = job.getString("job_id")
            val parts = job.getJSONArray("local_parts")
            assertEquals(3, parts.length())
            val reconstructed = (0 until parts.length()).flatMap { index ->
                File(parts.getJSONObject(index).getString("path")).readBytes().toList()
            }.toByteArray()
            assertArrayEquals(bytes, reconstructed)
            assertTrue(hasPendingUpload(handle))
            TransferStore.command(handle, "mark_uploading", JSONObject().put("job_id", jobId))
            assertEquals("uploading", backupState(handle))
            assertFalse(hasPendingUpload(handle))
            val manifest = JSONObject(job.getJSONObject("request").toString())
                .put("asset_id", UUID.randomUUID().toString()).put("resource_id", UUID.randomUUID().toString())
            TransferStore.receipt(handle, job, manifest)
            job to manifest
        } finally {
            NativeBridgeV1.close(handle)
        }
        val reopened = open(storage())
        try {
            assertFalse(NativeBridgeV1.needs(reopened, sourceId, resourceId, 1))
            val binding = TransferStore.command(reopened, "binding") as JSONObject
            assertEquals(server, binding.getString("server"))
            assertEquals(account, binding.getString("account_id"))
            assertEquals(device, binding.getString("device_id"))
            TransferStore.receipt(reopened, prepared, receipt)
            assertEquals("complete", backupState(reopened))
            assertFalse(hasPendingUpload(reopened))
            assertTrue(MobileContractV1.requireEnvelope(NativeBridgeV1.next(reopened, paths.staging.path)).isNull("value"))
        } finally {
            NativeBridgeV1.close(reopened)
        }
    }

    @Test fun deviceSessionRefreshReusesQueueAndIdentityDriftFailsClosed(): Unit = runBlocking {
        val isolated = object : ContextWrapper(context) { override fun getDataDir(): File = root }
        val server = "https://backup.example.com"
        val account = UUID.randomUUID().toString()
        val device = UUID.randomUUID().toString()
        val handles = mutableSetOf<Long>()
        fun bind(accountId: String = account): TransferStore.Session = TransferStore.bindAccount(
            isolated, server, accountId, device
        ).also { handles += it.handle }
        try {
            val original = bind()
            val batch = UUID.randomUUID().toString()
            TransferStore.command(original.handle, "create_batch", JSONObject().put("id", batch)
                .put("items", org.json.JSONArray().put(JSONObject().put("id", "selected").put("source", "local-photo"))))
            val repaired = bind()
            assertEquals(original.profile, repaired.profile)
            val retained = checkNotNull(TransferStore.presentationUpdate(repaired.handle, null)).presentation
            assertEquals(batch, retained.batches.single().id)
            assertEquals(account, (TransferStore.command(original.handle, "binding") as JSONObject).getString("account_id"))
            assertThrows(IllegalStateException::class.java) { bind(UUID.randomUUID().toString()) }
        } finally { handles.forEach { NativeBridgeV1.close(it) } }
    }

    @Test fun completedBatchCleanupPreservesSharedJobsAndReceiptsAfterReopen() = runBlocking {
        val paths = storage()
        val source = File(root, "cleanup.jpg").apply { writeText("12345678"); Os.chmod(path, 0x180) }
        var handle = open(paths)
        val first = UUID.randomUUID().toString(); val other = UUID.randomUUID().toString()
        fun batch(id: String) { TransferStore.command(handle, "create_batch", JSONObject().put("id", id)
            .put("items", org.json.JSONArray().put(JSONObject().put("id", "selected").put("source", "fixture")))) }
        fun enqueue(id: String) { TransferStore.enqueueResource(handle, "cleanup-asset", "original", "photo", "primary", source,
            "cleanup.jpg", "image/jpeg", 1, 1, JSONObject(), false, id, "selected") }
        try {
            batch(first); enqueue(first)
            assertThrows(Exception::class.java) { TransferStore.clearCompletedBatch(handle, first) }
            val job = MobileContractV1.requireEnvelope(NativeBridgeV1.next(handle, paths.staging.path)).getJSONObject("value")
            TransferStore.command(handle, "bind", JSONObject().put("server", "https://backup.example.com")
                .put("account_id", UUID.randomUUID().toString()).put("device_id", UUID.randomUUID().toString()))
            val receipt = JSONObject().put("op", "receipt").put("job_id", job.getString("job_id"))
                .put("asset_id", UUID.randomUUID().toString()).put("resource_id", UUID.randomUUID().toString())
                .put("content_blake3", job.getJSONObject("request").getString("content_blake3"))
            TransferStore.command(handle, "receipt", receipt)
            TransferStore.setItem(handle, first, "selected", "queued")
            batch(other); enqueue(other); TransferStore.setItem(handle, other, "selected", "queued")
            TransferStore.clearCompletedBatch(handle, first)
            assertEquals("12345678", source.readText())
            NativeBridgeV1.close(handle); handle = open(paths)
            val retained = checkNotNull(TransferStore.presentationUpdate(handle, null)).presentation.batches.single()
            assertEquals(other, retained.id)
            assertEquals(1, retained.complete)
            assertFalse(NativeBridgeV1.needs(handle, "cleanup-asset", "original", 1))
            // Replaying the matching receipt after reopening proves cleanup retained it and its job.
            TransferStore.command(handle, "receipt", receipt)
            val afterReplay = checkNotNull(TransferStore.presentationUpdate(handle, null)).presentation
            assertTrue(afterReplay.photos.none { it.batchId == first })
        } finally { NativeBridgeV1.close(handle) }
    }

    @Test fun pendingQueueIsFifoAndIncludesSelectionsAddedWhilePreparing() = runBlocking {
        val paths = storage(); val handle = open(paths)
        fun create(): String = UUID.randomUUID().toString().also { id ->
            TransferStore.command(handle, "create_batch", JSONObject().put("id", id)
                .put("items", org.json.JSONArray().put(JSONObject().put("id", "selected").put("source", "fixture"))))
        }
        fun next() = TransferStore.command(handle, "next_pending_item") as? JSONObject
        try {
            val first = create(); val second = create()
            assertEquals(first, next()!!.getString("batch_id"))
            TransferStore.setItem(handle, first, "selected", "blocked", "fixture preparation failure")
            val added = create()
            assertEquals(second, next()!!.getString("batch_id"))
            TransferStore.command(handle, "cancel_batch", JSONObject().put("batch_id", second))
            assertEquals(added, next()!!.getString("batch_id"))
            TransferStore.setItem(handle, added, "selected", "queued")
            assertNull(next())
            val presentation = checkNotNull(TransferStore.presentationUpdate(handle, null)).presentation
            assertTrue(presentation.photos.none { it.batchId == null })
        } finally { NativeBridgeV1.close(handle) }
    }

    @Test fun transferPresentationSkipsUnchangedPollsAndPicksUpCommittedChanges() = runBlocking {
        val handle = open(storage())
        try {
            val empty = checkNotNull(TransferStore.presentationUpdate(handle, null))
            assertTrue(empty.presentation.photos.isEmpty())
            assertNull(TransferStore.presentationUpdate(handle, empty.revision))

            val batch = UUID.randomUUID().toString()
            TransferStore.command(handle, "create_batch", JSONObject().put("id", batch)
                .put("items", JSONArray().put(JSONObject().put("id", "selection").put("source", "fixture"))))
            val created = checkNotNull(TransferStore.presentationUpdate(handle, empty.revision))
            assertNotEquals(empty.revision, created.revision)
            assertEquals(batch, created.presentation.batches.single().id)
            assertEquals("$batch.selection", created.presentation.photos.single().id)
            assertNull(TransferStore.presentationUpdate(handle, created.revision))

            TransferStore.command(handle, "cancel_batch", JSONObject().put("batch_id", batch))
            val cancelled = checkNotNull(TransferStore.presentationUpdate(handle, created.revision))
            assertTrue(cancelled.presentation.batches.single().cancelled)
            assertTrue(cancelled.presentation.photos.isEmpty())
        } finally { NativeBridgeV1.close(handle) }
    }

    @Test fun transferPresentationReassemblesOversizedRowsAndFencesLaterPages() = runBlocking {
        val handle = open(storage())
        try {
            val batch = UUID.randomUUID().toString()
            TransferStore.command(handle, "create_batch", JSONObject().put("id", batch).put("items", JSONArray().apply {
                for (id in listOf("first", "large", "last")) put(JSONObject().put("id", id).put("source", "fixture"))
            }))
            val error = "开头" + "x".repeat(8 * 1024 * 1024) + "结尾📸"
            TransferStore.setItem(handle, batch, "large", "blocked", error)

            val firstPage = TransferStore.command(handle, "presentation_snapshot_if_changed") as JSONObject
            val firstCursor = firstPage.getString("next_cursor")
            val firstBatch = firstPage.getJSONObject("snapshot").getJSONArray("batches").getJSONObject(0)
            assertEquals(batch, firstBatch.getString("id"))
            TransferStore.setItem(handle, batch, "last", "blocked", "读取期间发生修改")
            val stale = TransferStore.command(handle, "presentation_snapshot_if_changed", JSONObject().put("cursor", firstCursor)) as JSONObject
            assertTrue(stale.getBoolean("stale"))
            assertFalse(stale.has("snapshot"))

            val assembled = checkNotNull(TransferStore.presentationUpdate(handle, null))
            val photos = assembled.presentation.photos
            assertEquals(listOf("$batch.first", "$batch.large", "$batch.last"), photos.map { it.id })
            assertTrue("The full fragmented row must retain its exact error", error == photos[1].error)
            assertEquals("读取期间发生修改", photos[2].error)
            assertNull(TransferStore.presentationUpdate(handle, assembled.revision))
        } finally { NativeBridgeV1.close(handle) }
    }

    @Test fun resolvesOnlySystemProvidedRootAlias() {
        val alias = File(root, "system-root-alias")
        Os.symlink(root.path, alias.path)
        try {
            val paths = storage(alias)
            assertEquals(root.path, paths.database.parentFile!!.parent)
            val handle = open(paths)
            NativeBridgeV1.close(handle)
        } finally {
            Files.delete(alias.toPath())
        }
    }

    @Test fun repairsOwnedStagingPermissionsWithoutLosingFiles() {
        val paths = storage()
        val retained = File(paths.staging, "retained")
        retained.writeText("unchanged")
        Os.chmod(paths.staging.path, 0x1ed) // Existing owned staging directory with permissive mode.
        storage()
        assertEquals(0x1c0, Os.stat(paths.staging.path).st_mode and 0x1ff)
        assertEquals("unchanged", retained.readText())
    }

    @Test fun refusesChildDirectoryLinks() {
        val target = File(root, "target")
        Os.mkdir(target.path, 0x1ed)
        // Android's restrictive process umask can turn mkdir(0755) into 0700.
        // Establish the fixture explicitly before proving rejection does not chmod it.
        Os.chmod(target.path, 0x1ed)
        val link = File(root, "databases")
        Os.symlink(target.path, link.path)
        try {
            assertThrows(Exception::class.java) { storage() }
            assertEquals(0x1ed, Os.stat(target.path).st_mode and 0x1ff)
        } finally {
            Files.delete(link.toPath())
        }
    }

    @Test fun refusesDatabaseFileLinksWithoutChangingTarget() {
        val paths = storage()
        val target = File(root, "untouched")
        target.writeText("do not modify")
        Os.symlink(target.path, paths.database.path)
        try {
            assertThrows(RuntimeException::class.java) { open(paths) }
            assertEquals("do not modify", target.readText())
        } finally {
            Files.delete(paths.database.toPath())
        }
    }
}
