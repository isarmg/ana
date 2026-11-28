package org.sarmg.ana

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
