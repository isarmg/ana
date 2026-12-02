package org.sarmg.ana

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.io.IOException

class CloudFilterOptionsTest {
    private class Source : CloudGallerySource {
        val photoRequests = mutableListOf<String?>()
        val optionRequests = mutableListOf<String>()
        var option: suspend (String) -> String = { "Updated $it" }
        var photoFailure: IOException? = null

        override suspend fun page(cursor: String?, trash: Boolean, favorite: Boolean,
            album: String?, filters: CloudFilters): RemoteLibrary.Page {
            photoRequests += cursor
            photoFailure?.let { throw it }
            val photo = RemoteAsset(cursor ?: "first", 0L, "photo", false, false, false, emptyList(), emptyList())
            return RemoteLibrary.Page(listOf(photo), if (cursor == null) "next" else null)
        }

        private suspend fun read(kind: String): List<Pair<String, String>> {
            optionRequests += kind
            return listOf(kind to option(kind))
        }

        override suspend fun albums() = read("albums")
        override suspend fun devices() = read("devices")
        override suspend fun tags() = read("tags")
    }

    private class Fixture : Closeable {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val source = Source()
        val options = CloudFilterOptions(scope)
        val pagination = CloudGalleryPagination(source, options)
        val photos get() = pagination.assets.map(RemoteAsset::id)
        private val query = CloudGalleryQuery(false, false, null, PhotoDiscovery.TIMELINE, CloudFilters())

        suspend fun load(reset: Boolean = true) = pagination.load(query, reset)

        fun labels() = (options.albums + options.devices + options.tags).toMap()
        override fun close() = scope.cancel()
    }

    @Test fun initialAndNextPhotoPagesPublishWhileFilterOptionsArePending() = runBlocking {
        Fixture().use { fixture ->
            val album = CompletableDeferred<String>()
            val device = CompletableDeferred<String>()
            val source = fixture.source
            source.option = { kind ->
                assertEquals("first", fixture.photos.firstOrNull())
                when (kind) {
                    "albums" -> album.await()
                    "devices" -> device.await()
                    else -> "New tag"
                }
            }

            withTimeout(5_000) {
                assertTrue(fixture.load())
                assertEquals(listOf("first"), fixture.photos)
                assertTrue(fixture.load(reset = false))
            }

            assertEquals(listOf("first", "next"), fixture.photos)
            assertEquals(listOf(null, "next"), source.photoRequests)
            assertEquals(listOf("albums"), source.optionRequests)
            assertTrue(fixture.labels().isEmpty())
            album.complete("New album")
            assertEquals(mapOf("albums" to "New album"), fixture.labels())
            assertEquals(listOf("albums", "devices"), source.optionRequests)
            device.complete("New device")
            assertEquals(mapOf("albums" to "New album", "devices" to "New device", "tags" to "New tag"), fixture.labels())
        }
    }

    @Test fun eachUnavailableEndpointKeepsItsPriorChoicesAndOtherChoicesRefresh() = runBlocking {
        val kinds = listOf("albums", "devices", "tags")
        for (unavailable in kinds) Fixture().use { fixture ->
            val source = fixture.source
            source.option = { "Old $it" }
            fixture.load()
            source.optionRequests.clear()
            source.option = {
                if (it == unavailable) throw IOException("Unavailable: $it")
                "New $it"
            }

            fixture.load()

            assertEquals(kinds, source.optionRequests)
            assertEquals(kinds.associateWith { if (it == unavailable) "Old $it" else "New $it" }, fixture.labels())
            assertEquals(listOf("first"), fixture.photos)
        }
    }

    @Test fun choicesFromAReplacedQueryCannotOverwriteNewerChoices() = runBlocking {
        Fixture().use { fixture ->
            val oldAlbum = CompletableDeferred<String>()
            val source = fixture.source
            source.option = { if (it == "albums") oldAlbum.await() else "Obsolete $it" }
            fixture.load()
            assertEquals(listOf("albums"), source.optionRequests)

            source.option = { "Updated $it" }
            fixture.load()
            val expected = mapOf("albums" to "Updated albums", "devices" to "Updated devices", "tags" to "Updated tags")
            assertEquals(expected, fixture.labels())
            oldAlbum.complete("Obsolete albums")

            assertEquals(expected, fixture.labels())
            assertEquals(listOf("albums", "albums", "devices", "tags"), source.optionRequests)
        }
    }

    @Test fun aPageFailureDoesNotStartFilterRequests() = runBlocking {
        Fixture().use { fixture ->
            fixture.source.photoFailure = IOException("Photo page failed")
            assertFalse(fixture.load())
            assertEquals("Photo page failed", fixture.pagination.loadError)
            assertTrue(fixture.photos.isEmpty())
            assertTrue(fixture.source.optionRequests.isEmpty())
        }
    }
}
