package org.sarmg.ana

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class SessionDownloadQueueTest {
    @Test fun synchronousWorkerCanDrainAgainAfterBecomingIdle() {
        val profile = "synchronous-download-fixture"
        val asset = RemoteAsset("photo", 0, "photo", false, false, false, emptyList(), emptyList())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val queue = SessionDownloadQueue(scope) { _, transfer, checkCurrent ->
            checkCurrent()
            DownloadTransfers.update(transfer, phase = "已保存到手机")
        }
        try {
            repeat(2) {
                assertEquals(1, queue.enqueue(profile, listOf(asset), current = { true }))
            }
            val rows = DownloadTransfers.rows.value.filter { it.profile == profile }
            assertEquals(2, rows.size)
            assertTrue(rows.all { it.isCompleted })
        } finally {
            queue.cancelPending()
            scope.cancel()
            DownloadTransfers.rows.value = DownloadTransfers.rows.value.filterNot { it.profile == profile }
        }
    }

    @Test fun reselectingFailedDownloadQueuesRetryWhilePreviousAttemptCleansUp() = runBlocking {
        val profile = "download-cleanup-fixture"
        val asset = RemoteAsset("photo", 0, "photo", false, false, false, emptyList(), emptyList())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val cleanup = CompletableDeferred<Unit>()
        val saved = CompletableDeferred<Unit>()
        var attempts = 0
        val queue = SessionDownloadQueue(scope) { _, transfer, checkCurrent ->
            if (attempts++ == 0) {
                val failure = IOException("fixture connection interrupted")
                // RemoteLibrary reports a failed restore before removing its temporary files.
                DownloadTransfers.fail(transfer, failure)
                cleanup.await()
                throw failure
            }
            checkCurrent()
            DownloadTransfers.update(transfer, phase = "已保存到手机")
            saved.complete(Unit)
        }
        fun row() = DownloadTransfers.rows.value.single { it.profile == profile }
        fun enqueue() = queue.enqueue(profile, listOf(asset), current = { true })
        try {
            assertEquals(1, enqueue())
            val failed = row()
            assertTrue(failed.canRetry)
            assertEquals(1, enqueue())
            assertEquals(0, enqueue())
            val retry = row()
            assertNotEquals(failed.id, retry.id)
            assertEquals("等待下载", retry.phase)
            assertEquals(1, attempts)

            cleanup.complete(Unit)
            withTimeout(5000) { saved.await() }
            assertEquals(2, attempts)
            assertEquals(retry.id, row().id)
            assertTrue(row().isCompleted)
        } finally {
            queue.cancelPending()
            scope.cancel()
            DownloadTransfers.rows.value = DownloadTransfers.rows.value.filterNot { it.profile == profile }
        }
    }
}
