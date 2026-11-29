package org.sarmg.ana

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier

@Composable
internal fun PhotoViewerScreen(context: Context, api: BackupApi, profile: String, assets: List<RemoteAsset>, index: Int,
    onClose: () -> Unit, onSave: (RemoteAsset) -> Unit, onFavorite: (RemoteAsset) -> Unit,
    onAction: (RemoteAsset, String, String) -> Unit, errorMessage: String? = null, onErrorDismiss: () -> Unit = {}) {
    FullScreenPhotoDialog(onClose = onClose) {
        val pager = rememberPagerState(initialPage = index, pageCount = { assets.size })
        var menu by remember { mutableStateOf(false) }
        var addingTag by remember { mutableStateOf(false) }
        var confirmingDelete by remember { mutableStateOf(false) }
        var tag by remember { mutableStateOf("") }
        val current = assets[pager.currentPage]
        Box(Modifier.fillMaxSize()) {
            HorizontalPager(pager, Modifier.fillMaxSize(), key = { assets[it].id }) { page ->
                val asset = assets[page]
                val primary = asset.resources.firstOrNull { it.role == "primary" }
                if (asset.mediaKind == "video" && primary != null) {
                    CloudVideo(api, primary, pager.currentPage == page, Modifier.fillMaxSize())
                } else {
                    ZoomablePhotoFrame(onTap = onClose, onLongPress = { menu = true }) { imageModifier ->
                        RemoteImage(context, api, profile, asset, true, imageModifier)
                    }
                }
            }
            if (current.mediaKind == "video") {
                Row(Modifier.fillMaxWidth().align(androidx.compose.ui.Alignment.TopCenter), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(shape = AppShapes.control, onClick = onClose) { Text("关闭") }
                    TextButton(shape = AppShapes.control, onClick = { menu = true }) { Text("更多") }
                }
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, shape = AppShapes.group) {
                DropdownMenuItem(text = { Text("保存到手机") }, onClick = { menu = false; onSave(current) })
                current.captureLocation?.let { place ->
                    DropdownMenuItem(text = { Text("拍摄地点 ${place.label(4)}") },
                        onClick = { menu = false; openCaptureLocation(context, place) })
                }
                DropdownMenuItem(text = { Text(if (current.favorite) "取消收藏" else "收藏") }, onClick = { menu = false; onFavorite(current) })
                DropdownMenuItem(text = { Text(if (current.archived) "取消归档" else "归档") }, onClick = { menu = false; onAction(current, "archive", "") })
                DropdownMenuItem(text = { Text(if (current.tagNames.size < RemoteAsset.MAX_TAGS) "添加标签" else "标签已达上限（16个）") },
                    enabled = current.tagNames.size < RemoteAsset.MAX_TAGS, onClick = { menu = false; addingTag = true })
                current.tagNames.forEach { existing ->
                    DropdownMenuItem(text = { Text("移除标签：$existing") }, onClick = { menu = false; onAction(current, "remove-tag", existing) })
                }
                DropdownMenuItem(text = { Text(if (current.trashed) "恢复照片" else "移入回收站") }, onClick = { menu = false; onAction(current, "trash", "") })
                if (current.trashed) DropdownMenuItem(text = { Text("永久删除") }, onClick = { menu = false; confirmingDelete = true })
            }
            if (addingTag) AlertDialog(onDismissRequest = { addingTag = false }, shape = AppShapes.dialog, title = { Text("添加标签") },
                text = { OutlinedTextField(tag, { tag = it }, label = { Text("标签名称") }, singleLine = true) },
                confirmButton = { TextButton(shape = AppShapes.control, enabled = tag.isNotBlank(), onClick = { addingTag = false; onAction(current, "tag", tag.trim()) }) { Text("添加") } },
                dismissButton = { TextButton(shape = AppShapes.control, onClick = { addingTag = false }) { Text("取消") } })
            if (errorMessage != null) AlertDialog(onDismissRequest = onErrorDismiss, shape = AppShapes.dialog,
                title = { Text("操作失败") }, text = { Text(errorMessage) },
                confirmButton = { TextButton(shape = AppShapes.control, onClick = onErrorDismiss) { Text("知道了") } })
            if (confirmingDelete) AlertDialog(onDismissRequest = { confirmingDelete = false }, shape = AppShapes.dialog, title = { Text("永久删除照片？") },
                text = { Text("此操作无法撤销。服务器可能在后台继续回收未引用的文件。") },
                confirmButton = { TextButton(shape = AppShapes.control, onClick = { confirmingDelete = false; onAction(current, "delete", "") }) { Text("永久删除") } },
                dismissButton = { TextButton(shape = AppShapes.control, onClick = { confirmingDelete = false }) { Text("取消") } })
        }
    }
}
