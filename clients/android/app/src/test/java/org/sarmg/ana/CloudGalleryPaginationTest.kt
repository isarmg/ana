package org.sarmg.ana

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.time.LocalDate

class CloudGalleryPaginationTest {
    private data class Request(val cursor: String?, val trash: Boolean, val favorite: Boolean,
        val album: String?, val filters: CloudFilters)

    private class Source(private val fetch: suspend (Request) -> RemoteLibrary.Page) : CloudGallerySource {
        val requests = mutableListOf<Request>()
        val cursors get() = requests.map { it.cursor }

        override suspend fun page(cursor: String?, trash: Boolean, favorite: Boolean, album: String?, filters: CloudFilters): RemoteLibrary.Page {
            val request = Request(cursor, trash, favorite, album, filters)
            requests += request
            return fetch(request)
        }
    }

    private val timeline = CloudGalleryQuery(false, false, null, PhotoDiscovery.TIMELINE, CloudFilters())

    private fun page(vararg ids: String, next: String? = null, cached: Boolean = false) = RemoteLibrary.Page(
        ids.map { RemoteAsset(it, 0L, "photo", false, false, false, emptyList(), emptyList()) }, next, cached,
    )

    @Test fun selectAllWaitsForTheVisiblePageAndLoadsEachRemainingCursorOnce() = runBlocking {
        val first = CompletableDeferred<RemoteLibrary.Page>()
        val source = Source { request ->
            when (request.cursor) {
                null -> first.await()
                "second" -> page("a", "b", next = "third")
                "third" -> page("c")
                else -> error("Unexpected page: $request")
            }
        }
        val pagination = CloudGalleryPagination(source, CloudFilterOptions(this))
        val initial = async(start = CoroutineStart.UNDISPATCHED) { pagination.load(timeline, reset = true) }
        val selectAll = async(start = CoroutineStart.UNDISPATCHED) { pagination.loadRemaining(timeline) }
        assertTrue(pagination.loading)
        assertFalse(selectAll.isCompleted)
        assertFalse(pagination.load(timeline, reset = false))
        assertEquals(listOf<String?>(null), source.cursors)

        first.complete(page("a", next = "second"))
        assertTrue(initial.await())
        assertTrue(selectAll.await())
        assertEquals(listOf(null, "second", "third"), source.cursors)
        assertEquals(listOf("a", "b", "c"), pagination.assets.map { it.id })
        assertFalse(pagination.loading)
        assertNull(pagination.cursor)
    }

    @Test fun replacedQueryDropsItsWaitingSelectionAndLateReply() = runBlocking {
        for (fail in listOf(false, true)) {
            val old = CompletableDeferred<RemoteLibrary.Page>()
            val source = Source { if (it.favorite) page("current") else old.await() }
            val pagination = CloudGalleryPagination(source, CloudFilterOptions(this))
            val oldPage = async(start = CoroutineStart.UNDISPATCHED) { pagination.load(timeline, reset = true) }
            val oldSelection = async(start = CoroutineStart.UNDISPATCHED) { pagination.loadRemaining(timeline) }
            val favorite = timeline.copy(favorites = true)

            assertTrue(pagination.load(favorite, reset = true))
            assertFalse(withTimeout(5_000) { oldSelection.await() })
            assertFalse(pagination.loadRemaining(timeline))
            assertFalse(oldPage.isCompleted)
            if (fail) old.completeExceptionally(IOException("Obsolete network error"))
            else old.complete(page("obsolete", next = "obsolete-next"))
            assertFalse(oldPage.await())
            assertEquals(listOf("current"), pagination.assets.map { it.id })
            assertNull(pagination.cursor)
            assertNull(pagination.loadError)
            assertFalse(pagination.loading)
        }
    }

    @Test fun cachedRowsRetainTheirCursorAndLivePageClearsOfflineNotice() = runBlocking {
        val source = Source { if (it.cursor == null) page("cached", next = "live", cached = true) else page("live") }
        val pagination = CloudGalleryPagination(source, CloudFilterOptions(this))
        assertTrue(pagination.load(timeline, reset = true))
        assertTrue(pagination.started)
        assertEquals("正在显示离线缓存", pagination.notice)
        assertEquals("live", pagination.cursor)

        assertTrue(pagination.load(timeline, reset = false))
        assertEquals(listOf("cached", "live"), pagination.assets.map { it.id })
        assertEquals("", pagination.notice)
    }

    @Test fun aRepeatedCursorStopsSelectAllAndLeavesPageAvailableForRetry() = runBlocking {
        var repeat = true
        val source = Source { request ->
            if (request.cursor == null) page("first", next = "next")
            else if (repeat) page("invalid", next = "next")
            else page("retried")
        }
        val pagination = CloudGalleryPagination(source, CloudFilterOptions(this))
        assertTrue(pagination.load(timeline, reset = true))
        assertFalse(pagination.loadRemaining(timeline))
        assertEquals("分页游标重复，请重试", pagination.loadError)
        assertEquals("next", pagination.cursor)
        assertEquals(listOf("first"), pagination.assets.map { it.id })
        assertFalse(pagination.loading)

        repeat = false
        assertTrue(pagination.load(timeline, reset = false))
        assertEquals(listOf("first", "retried"), pagination.assets.map { it.id })
        assertNull(pagination.loadError)
    }

    @Test fun cancellingSelectAllDoesNotCancelTheIndependentVisiblePage() = runBlocking {
        val first = CompletableDeferred<RemoteLibrary.Page>()
        val source = Source { first.await() }
        val pagination = CloudGalleryPagination(source, CloudFilterOptions(this))
        val initial = async(start = CoroutineStart.UNDISPATCHED) { pagination.load(timeline, reset = true) }
        val selectAll = async(start = CoroutineStart.UNDISPATCHED) { pagination.loadRemaining(timeline) }
        selectAll.cancelAndJoin()
        assertTrue(pagination.loading)

        first.complete(page("first", next = "next"))
        assertTrue(initial.await())
        assertEquals(listOf<String?>(null), source.cursors)
        assertEquals("next", pagination.cursor)
        assertFalse(pagination.loading)
    }

    @Test fun allPagesKeepTheSelectedFiltersAndTheFirstPagesUtcDate() = runBlocking {
        var today = LocalDate.of(2025, 12, 31)
        val source = Source { if (it.cursor == null) page("first", next = "next") else page("second") }
        val pagination = CloudGalleryPagination(source, CloudFilterOptions(this)) { today }
        val query = timeline.copy(favorites = true, album = "album", mode = PhotoDiscovery.MEMORIES,
            filters = CloudFilters(kind = "video", tag = "family"))
        assertTrue(pagination.load(query, reset = true))
        today = LocalDate.of(2026, 1, 1)
        assertTrue(pagination.loadRemaining(query))
        val first = source.requests.first()
        assertEquals(first.copy(cursor = "next"), source.requests.last())
        assertEquals("video", first.filters.kind)
        assertEquals("family", first.filters.tag)
        assertEquals(12, first.filters.captureMonth)
        assertEquals("album", first.album)
        assertTrue(first.favorite)
    }
}
