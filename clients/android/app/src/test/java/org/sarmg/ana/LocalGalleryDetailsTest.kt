package org.sarmg.ana

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LocalGalleryDetailsTest {
    private data class Row(val id: String)

    private fun entry(index: Int) = LocalGalleryEntry("photo-$index", "$index.jpg", "photo", 0L, 0L, "2026-01-01")

    @Test fun fullyCachedViewportTouchesRecencyWithoutReadingOrReplacingRows() = runBlocking {
        val limit = LocalGalleryDetails.LIMIT
        val preload = LocalGalleryDetails.PRELOAD
        val directory = LocalGalleryDirectory.fromOrderedEntries(List(limit + 10, ::entry))
        val requests = mutableListOf<List<String>>()
        val details = LocalGalleryDetails(Row::id) { ids ->
            requests += ids
            ids.map(::Row)
        }
        details.warm(directory, 0, limit - preload - 1)
        val firstRows = details.rows
        assertEquals(limit, firstRows.size)

        details.warm(directory, 0, 0)
        assertSame(firstRows, details.rows)
        assertSame(firstRows.getValue(entry(0).id), details.resolve(entry(0)))
        assertEquals(1, requests.size)

        val last = directory.entries.lastIndex
        details.warm(directory, last, last)
        assertEquals(directory.entries.drop(limit).map { it.id }, requests[1])
        assertEquals(limit, details.rows.size)
        assertTrue(entry(0).id in details.rows)
        assertFalse(entry(preload + 1).id in details.rows)
        val evicted = entry(preload + 1)
        assertEquals(evicted.id, details.resolve(evicted).id)
        assertEquals(listOf(evicted.id), requests.last())
    }

    @Test fun aReplacedDirectoryCannotPublishOldDetails() = runBlocking {
        val one = entry(1)
        val two = entry(2)
        val pending = CompletableDeferred<List<Row>>()
        val details = LocalGalleryDetails(Row::id) { ids ->
            if (one.id in ids) pending.await() else ids.map(::Row)
        }
        val old = LocalGalleryDirectory.fromOrderedEntries(listOf(one))
        val current = LocalGalleryDirectory.fromOrderedEntries(listOf(two))
        val request = launch(start = CoroutineStart.UNDISPATCHED) { details.warm(old, 0, 0) }
        details.clear()
        details.warm(current, 0, 0)
        pending.complete(listOf(Row(one.id)))
        request.join()
        assertEquals(setOf(two.id), details.rows.keys)
    }
}
