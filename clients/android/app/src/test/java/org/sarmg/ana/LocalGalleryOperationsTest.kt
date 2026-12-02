package org.sarmg.ana

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LocalGalleryOperationsTest {
    @Test fun deferredRefreshesCoalesceAndScanTakesPriority() = runBlocking {
        for ((requests, expected) in listOf(listOf(false, false) to false, listOf(false, true, false) to true)) {
            val operations = LocalGalleryOperations()
            val finish = CompletableDeferred<Unit>()
            val refreshed = mutableListOf<Boolean>()
            val operation = operations.run(this, refresh = {
                assertFalse(operations.busy)
                assertFalse(operations.hasPendingScan)
                refreshed += it
            }) { finish.await() }
            assertTrue(operations.busy)
            requests.forEach(operations::deferRefresh)
            assertEquals(expected, operations.hasPendingScan)
            assertTrue(refreshed.isEmpty())
            finish.complete(Unit)
            operation.join()
            assertEquals(listOf(expected), refreshed)
            assertFalse(operations.busy)

            operations.run(this, refresh = { fail("pending refresh already ran") }) {}.join()
        }
    }

    @Test fun cancellingAnOperationClearsBusyAndDropsDeferredRefresh() = runBlocking {
        val operations = LocalGalleryOperations()
        val operation = operations.run(this, refresh = { fail("cancelled owner cannot refresh") }) {
            awaitCancellation()
        }
        operations.deferRefresh(scan = true)
        operation.cancelAndJoin()
        assertFalse(operations.busy)
        assertFalse(operations.hasPendingScan)
    }
}
