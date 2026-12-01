package org.sarmg.ana

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException

@Composable
internal fun RemoteImage(context: Context, api: BackupApi?, profile: String, asset: RemoteAsset, preview: Boolean, modifier: Modifier, showPlaceholderMessage: Boolean = true) {
    val thumbnail = asset.resources.firstOrNull { it.role == "thumbnail" }
    val loadPreview = preview && asset.mediaKind != "video"
    val resource = if (loadPreview) asset.original else thumbnail
    var bitmap by remember(profile, resource?.cacheIdentity, thumbnail?.cacheIdentity, loadPreview) { mutableStateOf<Bitmap?>(null) }
    var error by remember(profile, resource?.cacheIdentity, thumbnail?.cacheIdentity, loadPreview) { mutableStateOf("") }
    LaunchedEffect(profile, resource?.cacheIdentity, thumbnail?.cacheIdentity, loadPreview, api) {
        if (resource != null && api != null) {
            try {
                if (loadPreview) thumbnail?.let {
                    // A thumbnail is only a progressive placeholder. Its failure
                    // must not prevent loading the independently stored preview.
                    try { bitmap = RemoteImageCache.load(context, api, profile, it, false) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { }
                }
                val loaded = RemoteImageCache.load(context, api, profile, resource, loadPreview)
                if (loaded != null) bitmap = loaded
            }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "图片加载失败" }
        }
    }
    Box(modifier) {
        bitmap?.let { Image(it.asImageBitmap(), asset.resources.firstOrNull()?.filename,
            Modifier.fillMaxSize(), contentScale = if (preview) ContentScale.Fit else ContentScale.Crop) }
        if (bitmap == null && !preview) {
            if (showPlaceholderMessage) Text(if (error.isNotBlank()) error else if (asset.mediaKind == "video") "视频封面" else "暂无预览")
            else Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
                Icon(painterResource(R.drawable.ic_photo_library), contentDescription = "暂无预览", modifier = Modifier.size(24.dp))
            }
        }
    }
}
