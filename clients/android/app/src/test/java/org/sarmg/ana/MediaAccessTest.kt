package org.sarmg.ana

import android.Manifest.permission
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaAccessTest {
    @Test fun android11And12UseTheStoragePermissionForBothMediaTypes() {
        for (sdk in 30..32) {
            assertArrayEquals(arrayOf(permission.READ_EXTERNAL_STORAGE), MediaAccess.permissions(sdk))
            val access = MediaAccess.resolve(sdk) { it == permission.READ_EXTERNAL_STORAGE }
            assertTrue(access.allows(photos = true, videos = true, allowPartial = false))
            assertFalse(MediaAccess.resolve(sdk) { it == permission.READ_MEDIA_IMAGES }.any)
        }
    }

    @Test fun android13RequiresThePermissionForEachRequestedMediaType() {
        assertArrayEquals(arrayOf(permission.READ_MEDIA_IMAGES, permission.READ_MEDIA_VIDEO), MediaAccess.permissions(33))
        val access = MediaAccess.resolve(33) { it != permission.READ_MEDIA_VIDEO }
        assertTrue(access.allows(photos = true, videos = false))
        assertFalse(access.allows(photos = false, videos = true))
        assertFalse(access.allows(photos = true, videos = true))
        assertFalse(MediaAccess.resolve(33) { it == permission.READ_EXTERNAL_STORAGE }.any)
    }

    @Test fun android14SelectedMediaIsAccessibleWithoutGrantingFullAccess() {
        assertArrayEquals(arrayOf(permission.READ_MEDIA_IMAGES, permission.READ_MEDIA_VIDEO,
            permission.READ_MEDIA_VISUAL_USER_SELECTED), MediaAccess.permissions(34))
        val access = MediaAccess.resolve(34) { it == permission.READ_MEDIA_VISUAL_USER_SELECTED }
        assertTrue(access.any)
        assertTrue(access.allows(photos = true, videos = true))
        assertFalse(access.allows(photos = true, videos = true, allowPartial = false))
        assertFalse(MediaAccess.resolve(33) { it == permission.READ_MEDIA_VISUAL_USER_SELECTED }.any)
    }
}
