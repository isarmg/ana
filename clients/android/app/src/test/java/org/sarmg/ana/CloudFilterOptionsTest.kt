package org.sarmg.ana

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.Closeable
import java.io.IOException

class CloudFilterOptionsTest {
    private class Source(private val option: suspend (String) -> String = { "Updated $it" }) : CloudGallerySource {
        val photoRequests = mutableListOf<String?>()
        val optionRequests = mutableListOf<String>()

        override suspend fun page(cursor: String?, trash: Boolean, favorite: Boolean,
            album: String?, filters: CloudFilters): RemoteLibrary.Page {
            photoRequests += cursor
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
        val options = CloudFilterOptions(scope)
        val photos = mutableListOf<String>()
        var generation = 0

        suspend fun load(source: Source, cursor: String? = null) {
            val requestGeneration = generation
            options.loadPage(source, firstPage = cursor == null, isCurrent = { requestGeneration == generation }, fetch = {
                page(cursor, trash = false, favorite = false, album = null, filters = CloudFilters())
            }) { page -> photos += page.items.map(RemoteAsset::id) }
        }

        fun labels() = (options.albums + options.devices + options.tags).toMap()
        override fun close() = scope.cancel()
    }

    @Test fun initialAndNextPhotoPagesPublishWhileFilterOptionsArePending() = runBlocking {
        Fixture().use { fixture ->
            val album = CompletableDeferred<String>()
            val device = CompletableDeferred<String>()
            val source = Source { kind ->
                assertEquals("first", fixture.photos.firstOrNull())
                when (kind) {
                    "albums" -> album.await()
                    "devices" -> device.await()
                    else -> "New tag"
                }
            }

            withTimeout(5_000) {
                fixture.load(source)
                assertEquals(listOf("first"), fixture.photos)
                fixture.load(source, cursor = "next")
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
            fixture.load(Source { "Old $it" })
            val source = Source {
                if (it == unavailable) throw IOException("Unavailable: $it")
                "New $it"
            }

            fixture.load(source)

            assertEquals(kinds, source.optionRequests)
            assertEquals(kinds.associateWith { if (it == unavailable) "Old $it" else "New $it" }, fixture.labels())
            assertEquals(listOf("first", "first"), fixture.photos)
        }
    }

    @Test fun choicesFromAReplacedQueryCannotOverwriteNewerChoices() = runBlocking {
        Fixture().use { fixture ->
            val oldAlbum = CompletableDeferred<String>()
            val old = Source { if (it == "albums") oldAlbum.await() else "Obsolete $it" }
            fixture.load(old)
            assertEquals(listOf("albums"), old.optionRequests)

            fixture.generation++
            val current = Source()
            fixture.load(current)
            val expected = mapOf("albums" to "Updated albums", "devices" to "Updated devices", "tags" to "Updated tags")
            assertEquals(expected, fixture.labels())
            oldAlbum.complete("Obsolete albums")

            assertEquals(expected, fixture.labels())
            assertEquals(listOf("albums"), old.optionRequests)
        }
    }

    @Test fun aPageFailureDoesNotStartFilterRequests() = runBlocking {
        Fixture().use { fixture ->
            val source = Source()
            try {
                fixture.options.loadPage(source, firstPage = true, isCurrent = { true }, fetch = {
                    throw IOException("Photo page failed")
                }) { fail("Failed pages must not publish") }
                fail("The page error must reach the gallery")
            } catch (failure: IOException) {
                assertEquals("Photo page failed", failure.message)
            }
            assertTrue(source.optionRequests.isEmpty())
        }
    }
}
