package org.sarmg.ana

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class LocalGallerySelectionTest {
    private fun interactions() = LocalGalleryInteractions<String> { it }
    private fun selection() = interactions().apply { enterSelection() }

    @Test fun bulkCompletionRetainsExistingChoicesAndAllReadRows() = runBlocking {
        val state = selection()
        state.toggle("existing")
        val read = CompletableDeferred<List<String>>()
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            state.selectScope({ true }) { read.await() }
        }
        assertEquals(setOf("existing"), state.values.keys)
        read.complete(listOf("a", "b", "a"))
        worker.join()
        assertEquals(setOf("existing", "a", "b"), state.values.keys)
        assertTrue(state.active)
    }

    @Test fun cancelAndReenterRejectsLateBulkRows() = runBlocking {
        for (reenter in listOf(false, true)) {
            val state = selection()
            val read = CompletableDeferred<List<String>>()
            val worker = launch(start = CoroutineStart.UNDISPATCHED) {
                state.selectScope({ true }) { read.await() }
            }
            state.reset()
            if (reenter) state.toggle("new")
            read.complete(listOf("old"))
            worker.join()
            assertEquals(if (reenter) setOf("new") else emptySet<String>(), state.values.keys)
            assertEquals(reenter, state.active)
        }
    }

    @Test fun individualChoiceAndPendingIntentSupersedeBulkRead() = runBlocking {
        for (pending in listOf(false, true)) {
            val state = selection()
            val read = CompletableDeferred<List<String>>()
            val worker = launch(start = CoroutineStart.UNDISPATCHED) {
                state.selectScope({ true }) { read.await() }
            }
            val individual = CompletableDeferred<String>()
            val entry = if (pending) {
                state.openEntry(this, true, { true }, { individual.await() }, { throw it })
            } else {
                state.toggle("new")
                null
            }
            read.complete(listOf("old"))
            worker.join()
            assertEquals(if (pending) emptySet<String>() else setOf("new"), state.values.keys)
            individual.complete("new")
            entry?.join()
            assertEquals(setOf("new"), state.values.keys)
        }
    }

    @Test fun queryChangeRejectsLateCompletion() = runBlocking {
        val state = selection()
        var query = "photos"
        val read = CompletableDeferred<List<String>>()
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            state.selectScope({ query == "photos" }) { read.await() }
        }
        query = "videos"
        read.complete(listOf("photo"))
        worker.join()
        assertTrue(state.values.isEmpty())
    }

    @Test fun cancelledWorkerCannotCommitEvenIfReadReturnsRows() = runBlocking {
        val state = selection()
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            state.selectScope({ true }) {
                coroutineContext[kotlinx.coroutines.Job]!!.cancel()
                listOf("cancelled")
            }
        }
        worker.join()
        assertTrue(worker.isCancelled)
        assertTrue(state.values.isEmpty())
    }

    @Test fun failedReadPreservesExistingSelection() = runBlocking {
        val state = selection()
        state.toggle("existing")
        try {
            state.selectScope({ true }) { throw IllegalStateException("fixture") }
            fail("read failure must reach the screen")
        } catch (expected: IllegalStateException) {
            assertEquals("fixture", expected.message)
        }
        assertEquals(setOf("existing"), state.values.keys)
    }

    @Test fun lastPreviewTapWinsWhenDetailsFinishOutOfOrder() = runBlocking {
        val state = interactions()
        val first = CompletableDeferred<String>()
        val second = CompletableDeferred<String>()
        val old = state.openEntry(this, false, { true }, { first.await() }, { throw it })
        val latest = state.openEntry(this, false, { true }, { second.await() }, { throw it })
        second.complete("second")
        latest.join()
        first.complete("first")
        old.join()
        assertEquals("second", state.preview)
    }

    @Test fun selectionTapsCanFinishOutOfOrderAndSuppressPendingPreview() = runBlocking {
        val state = interactions()
        val preview = CompletableDeferred<String>()
        val first = CompletableDeferred<String>()
        val second = CompletableDeferred<String>()
        val previewRequest = state.openEntry(this, false, { true }, { preview.await() }, { throw it })
        val firstTap = state.openEntry(this, true, { true }, { first.await() }, { throw it })
        val secondTap = state.openEntry(this, true, { true }, { second.await() }, { throw it })
        assertTrue(state.active)
        preview.complete("preview")
        previewRequest.join()
        assertNull(state.preview)
        second.complete("second")
        secondTap.join()
        first.complete("first")
        firstTap.join()
        assertEquals(setOf("first", "second"), state.values.keys)
    }

    @Test fun closingPreviewDiscardsPendingPreviewWithoutCancellingSelection() = runBlocking {
        val state = interactions()
        val preview = CompletableDeferred<String>()
        val selection = CompletableDeferred<String>()
        val previewRequest = state.openEntry(this, false, { true }, { preview.await() }, { throw it })
        state.closePreview()
        preview.complete("old")
        previewRequest.join()
        assertNull(state.preview)

        val selectionRequest = state.openEntry(this, true, { true }, { selection.await() }, { throw it })
        state.closePreview()
        selection.complete("selected")
        selectionRequest.join()
        assertEquals(setOf("selected"), state.values.keys)
    }

    @Test fun replacementDirectoryRejectsPendingItemThatIsNoLongerVisible() = runBlocking {
        for (select in listOf(false, true)) {
            val state = interactions()
            val details = CompletableDeferred<String>()
            var visible = setOf("removed", "retained")
            val request = state.openEntry(this, select, { "removed" in visible }, { details.await() }, { throw it })
            visible = setOf("retained")
            state.retain(visible)
            details.complete("removed")
            request.join()
            assertNull(state.preview)
            assertTrue(state.values.isEmpty())
        }
    }

    @Test fun replacingQueryAndCancellingSelectionInvalidatePendingEntries() = runBlocking {
        val state = selection()
        val details = CompletableDeferred<String>()
        val old = state.openEntry(this, true, { true }, { details.await() }, { throw it })
        state.invalidateEntries()
        val request = state.openEntry(this, true, { true }, { details.await() }, { throw it })
        state.reset()
        state.toggle("new")
        details.complete("old")
        old.join()
        request.join()
        assertEquals(setOf("new"), state.values.keys)
    }

    @Test fun submissionPersistsThenSchedulesOnceOnIoBeforeResetAndNavigation() = runBlocking {
        val state = selection()
        state.toggle("first")
        state.toggle("second")
        val caller = Thread.currentThread()
        val calls = mutableListOf<String>()
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { io ->
            state.submit(io, persist = { rows ->
                assertNotSame(caller, Thread.currentThread())
                assertEquals(listOf("first", "second"), rows)
                calls += "persist"
            }, schedule = {
                assertNotSame(caller, Thread.currentThread())
                calls += "schedule"
            }, onSubmitted = {
                assertSame(caller, Thread.currentThread())
                assertFalse(state.active)
                assertTrue(state.values.isEmpty())
                calls += "navigate"
            })
        }
        assertEquals(listOf("persist", "schedule", "navigate"), calls)
    }

    @Test fun failedPersistenceDoesNotScheduleOrClearSelection() = runBlocking {
        val state = selection()
        state.toggle("selected")
        val failure = IllegalStateException("catalog unavailable")
        try {
            state.submit(kotlinx.coroutines.Dispatchers.IO, { throw failure },
                { fail("unexpected schedule") }, { fail("unexpected navigation") })
            fail("persistence failure must reach the screen")
        } catch (expected: IllegalStateException) {
            assertEquals(failure.message, expected.message)
        }
        assertEquals(setOf("selected"), state.values.keys)
        assertTrue(state.active)
    }

    @Test fun cancellingWhilePersistenceIsInFlightStillSchedulesTheSnapshot() = runBlocking {
        val state = selection()
        state.toggle("old")
        val start = CompletableDeferred<Unit>()
        val resume = CountDownLatch(1)
        val calls = mutableListOf<String>()
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { io ->
            val submission = launch {
                state.submit(io, persist = { rows ->
                    assertEquals(listOf("old"), rows)
                    calls += "persist"
                    start.complete(Unit)
                    assertTrue(resume.await(10, TimeUnit.SECONDS))
                }, schedule = { calls += "schedule" }, onSubmitted = { fail("unexpected navigation") })
            }
            start.await()
            try {
                state.reset()
                state.toggle("new")
            } finally {
                resume.countDown()
            }
            submission.join()
        }
        assertEquals(listOf("persist", "schedule"), calls)
        assertEquals(setOf("new"), state.values.keys)
        assertTrue(state.active)
    }
}
