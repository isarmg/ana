package org.sarmg.ana

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

class RemoteImageLoadingTest {
    private class Requests(
        private val thumb: Result<String?> = Result.success("thumbnail"),
        private val full: Result<String?> = Result.success("full"),
    ) {
        val calls = mutableListOf<Pair<String, Boolean>>()
        val shown = mutableListOf<String?>()

        suspend fun load(preview: Boolean = true, thumbnail: String? = "small") =
            runCatching {
                loadRemoteImage(if (preview) "original" else "small", thumbnail, preview,
                    fetch = { item, isFull ->
                        calls += item to isFull
                        (if (isFull) full else thumb).getOrThrow()
                    }, display = { shown += it })
            }
    }

    @Test fun thumbnailTimeoutAndHttpErrorBothAllowThePreview() = runBlocking {
        for (error in listOf(SocketTimeoutException(), IOException("HTTP 404"))) {
            val requests = Requests(thumb = Result.failure(error))
            requests.load().getOrThrow()
            assertEquals(listOf("small" to false, "original" to true), requests.calls)
            assertEquals(listOf("full"), requests.shown)
        }
    }

    @Test fun cancellationDoesNotStartThePrimaryOrChangeThePlaceholder() = runBlocking {
        val requests = Requests(thumb = Result.failure(CancellationException("cancelled")))
        assertTrue(requests.load().exceptionOrNull() is CancellationException)
        assertEquals(listOf("small" to false), requests.calls)
        assertTrue(requests.shown.isEmpty())
    }

    @Test fun successfulPreviewReplacesTheThumbnail() = runBlocking {
        val requests = Requests()
        requests.load().getOrThrow()
        assertEquals(listOf("thumbnail", "full"), requests.shown)
    }

    @Test fun failureOrAnUndecodablePreviewKeepsTheThumbnail() = runBlocking {
        val error = IOException("preview failed")
        val failed = Requests(full = Result.failure(error))
        assertSame(error, failed.load().exceptionOrNull())
        assertEquals(listOf("thumbnail"), failed.shown)
        val undecodable = Requests(full = Result.success(null))
        undecodable.load().getOrThrow()
        assertEquals(listOf("thumbnail"), undecodable.shown)
    }

    @Test fun cancellationFromThePrimaryReachesTheCaller() = runBlocking {
        val error = CancellationException("preview cancelled")
        val requests = Requests(full = Result.failure(error))
        assertSame(error, requests.load().exceptionOrNull())
        assertEquals(listOf("thumbnail"), requests.shown)
    }

    @Test fun bothFailuresLeaveNoImageAndReportThePrimaryError() = runBlocking {
        val error = IOException("preview failed")
        val requests = Requests(Result.failure(SocketTimeoutException()), Result.failure(error))
        assertSame(error, requests.load().exceptionOrNull())
        assertTrue(requests.shown.isEmpty())
    }

    @Test fun missingThumbnailRequestsOnlyThePreview() = runBlocking {
        val requests = Requests()
        requests.load(thumbnail = null).getOrThrow()
        assertEquals(listOf("original" to true), requests.calls)
        assertEquals(listOf("full"), requests.shown)
    }

    @Test fun thumbnailOnlyFailureReachesTheCaller() = runBlocking {
        val error = IOException("cover failed")
        val requests = Requests(thumb = Result.failure(error))
        assertSame(error, requests.load(preview = false).exceptionOrNull())
        assertEquals(listOf("small" to false), requests.calls)
    }
}
