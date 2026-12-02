package org.sarmg.ana

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class StagedMediaTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun thumbnailUsesOriginalBytesBeforeTheQueueDiscardsADuplicate() {
        val original = files.newFile().apply { writeText("original bytes") }
        val thumbnail = files.newFile()
        val staged = StagedMedia(original)

        staged.use {
            it.submit(
                createThumbnail = { source -> thumbnail.apply { writeText(source.readText()) } },
                queueOriginal = { source -> assertTrue(source.delete()) },
                queueThumbnail = { file ->
                    assertFalse(original.exists())
                    assertEquals("original bytes", file.readText())
                    assertEquals(14L, it.originalSize)
                    true
                },
            )
        }

        assertTrue(staged.hasQueuedResources)
        assertTrue(thumbnail.exists())
    }

    @Test fun thumbnailFailureKeepsTheAcceptedOriginal() {
        val original = files.newFile()
        val staged = StagedMedia(original)
        val failure = assertThrows(IOException::class.java) {
            staged.use {
                it.submit(
                    createThumbnail = { throw IOException("Thumbnail unavailable") },
                    queueOriginal = { source -> assertEquals(original, source) },
                    queueThumbnail = { error("The failed thumbnail must not reach the queue") },
                )
            }
        }

        assertEquals("Thumbnail unavailable", failure.message)
        assertTrue(staged.hasQueuedResources)
        assertTrue(original.exists())
    }

    @Test fun linkedResourcesLeaveNeitherNewCopyBehind() {
        val original = files.newFile()
        val thumbnail = files.newFile()
        val staged = StagedMedia(original)

        staged.use {
            it.submit(createThumbnail = { thumbnail }, queueOriginal = null, queueThumbnail = { false })
        }

        assertFalse(staged.hasQueuedResources)
        assertFalse(original.exists())
        assertFalse(thumbnail.exists())
    }

    @Test fun cancellationBeforeQueueAcceptanceRemovesBothStagedFiles() {
        val original = files.newFile()
        val thumbnail = files.newFile()
        val staged = StagedMedia(original)
        assertThrows(CancellationException::class.java) {
            staged.use {
                it.submit(
                    createThumbnail = { thumbnail },
                    queueOriginal = { throw CancellationException("Account changed") },
                    queueThumbnail = { error("The cancelled thumbnail must not reach the queue") },
                )
            }
        }

        assertFalse(staged.hasQueuedResources)
        assertFalse(original.exists())
        assertFalse(thumbnail.exists())
    }
}
