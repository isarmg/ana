package org.sarmg.ana

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RemoteImageDiskCacheTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun warmWritesSkipScansAndPressureUsesCurrentDiskAge() {
        val root = temporary.newFolder("cache")
        val first = gallery(root, "first")
        val second = gallery(root, "second")
        val a = file(first, "a", 30, 1_000)
        val b = file(second, "b", 30, 2_000)
        val part = file(first, "request.part", 150, 1_000)
        val unrelated = file(root, "unrelated", 150, 1_000)
        var scans = 0
        val disk = RemoteImageDiskCache { directory ->
            if (directory == root) scans++
            directory.listFiles()
        }

        disk.trim(root, 100)
        assertEquals(1, scans)
        val c = file(first, "c", 10, 2_000)
        disk.added(root, c.length())
        disk.trim(root, 100, keep = c)
        disk.trim(root, 110)
        assertEquals(1, scans)

        // The OS can delete a file without notifying the process.
        assertTrue(c.delete())
        val d = file(second, "d", 35, 3_000)
        disk.added(root, d.length())
        disk.trim(root, 100, keep = d)
        assertEquals(2, scans)
        assertTrue(a.exists() && b.exists() && d.exists())

        assertTrue(a.setLastModified(4_000))
        val e = file(first, "e", 20, 500)
        disk.added(root, e.length())
        disk.trim(root, 100, keep = e)
        assertEquals(3, scans)
        assertFalse(b.exists())
        assertTrue(a.exists() && d.exists() && e.exists())

        disk.remove(root, d)
        assertFalse(d.exists())
        disk.trim(root, 55)
        assertEquals(3, scans)
        disk.trim(root, 30)
        assertEquals(4, scans)
        assertFalse(e.exists())
        assertTrue(a.exists() && part.exists() && unrelated.exists())
    }

    @Test fun incompleteListingsClearAndChangingRootsInvalidateTheEstimate() {
        val root = temporary.newFolder("cache")
        val first = gallery(root, "first")
        val second = gallery(root, "second")
        val a = file(first, "a", 50, 1_000)
        val b = file(second, "b", 40, 2_000)
        var unavailable: File? = second
        var scans = 0
        val disk = RemoteImageDiskCache { directory ->
            if (directory == root) scans++
            if (directory == unavailable) null else directory.listFiles()
        }

        disk.trim(root, 40)
        assertEquals(1, scans)
        assertTrue(a.exists() && b.exists())
        unavailable = null
        disk.trim(root, 40)
        assertEquals(2, scans)
        assertFalse(a.exists())
        assertTrue(b.exists())

        unavailable = root
        disk.clear(root)
        assertTrue(b.exists())
        unavailable = null
        disk.trim(root, 40)
        assertEquals(4, scans)
        assertTrue(b.exists())

        disk.clear(root)
        assertFalse(first.exists() || second.exists())
        disk.trim(root, 40)
        assertEquals(6, scans)

        val unknownLength = file(gallery(root, "third"), "unknown-length", 41, 1_000)
        disk.added(root, 0)
        disk.trim(root, 40)
        assertEquals(7, scans)
        assertFalse(unknownLength.exists())

        val otherRoot = temporary.newFolder("other-cache")
        val other = file(gallery(otherRoot, "first"), "a", 1, 1_000)
        disk.trim(otherRoot, 0)
        assertFalse(other.exists())
    }

    private fun gallery(root: File, profile: String) = File(root, "gallery-$profile").apply { check(mkdir()) }

    private fun file(directory: File, name: String, bytes: Int, modified: Long) = File(directory, name).apply {
        writeBytes(ByteArray(bytes))
        check(setLastModified(modified))
    }
}
