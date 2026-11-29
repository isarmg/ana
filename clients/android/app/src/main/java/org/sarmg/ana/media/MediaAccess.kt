package org.sarmg.ana

import android.Manifest.permission
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

internal data class MediaAccess(val photos: Boolean, val videos: Boolean, val selected: Boolean) {
    val any: Boolean get() = photos || videos || selected

    fun allows(photos: Boolean, videos: Boolean, allowPartial: Boolean = true): Boolean =
        (allowPartial && selected) || ((!photos || this.photos) && (!videos || this.videos))

    companion object {
        @SuppressLint("InlinedApi") // Production passes the device SDK; tests supply explicit API levels.
        fun permissions(sdk: Int = Build.VERSION.SDK_INT, includePartial: Boolean = true): Array<String> = when {
            sdk < Build.VERSION_CODES.TIRAMISU -> arrayOf(permission.READ_EXTERNAL_STORAGE)
            sdk >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && includePartial ->
                arrayOf(permission.READ_MEDIA_IMAGES, permission.READ_MEDIA_VIDEO, permission.READ_MEDIA_VISUAL_USER_SELECTED)
            else -> arrayOf(permission.READ_MEDIA_IMAGES, permission.READ_MEDIA_VIDEO)
        }

        @SuppressLint("InlinedApi") // Requests are already filtered by SDK; these names are compared as strings.
        fun resolve(sdk: Int, granted: (String) -> Boolean): MediaAccess {
            val allowed = permissions(sdk).filter(granted).toSet()
            val legacy = permission.READ_EXTERNAL_STORAGE in allowed
            return MediaAccess(
                photos = legacy || permission.READ_MEDIA_IMAGES in allowed,
                videos = legacy || permission.READ_MEDIA_VIDEO in allowed,
                selected = permission.READ_MEDIA_VISUAL_USER_SELECTED in allowed,
            )
        }

        fun read(context: Context): MediaAccess = resolve(Build.VERSION.SDK_INT) {
            context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        }

        fun hasAccess(context: Context, photos: Boolean, videos: Boolean, allowPartial: Boolean = true): Boolean =
            read(context).allows(photos, videos, allowPartial)
    }
}
