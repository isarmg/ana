package org.sarmg.ana

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.UUID

/** Active-session download observations; interrupted saves clean their pending MediaStore row. */
internal object DownloadTransfers {
    private const val PUBLISHING = "正在保存"

    data class Entry(val id: String, val profile: String, val name: String, val bytes: Long, val total: Long, val phase: String, val asset: RemoteAsset? = null) {
        val isCompleted get() = phase == "已保存到手机"
        val canRetry get() = phase == "已取消" || phase.startsWith("下载失败：")
    }
    val rows = MutableStateFlow<List<Entry>>(emptyList())
    fun start(profile: String, asset: RemoteAsset, waiting: Boolean = false): String {
        val resource = asset.original
        return start(profile, resource?.filename ?: "媒体", resource?.contentSize ?: 0,
            if (waiting) "等待下载" else "正在下载", asset)
    }
    @Synchronized fun start(profile: String, name: String, total: Long, phase: String = "正在下载", asset: RemoteAsset? = null): String {
        val id = UUID.randomUUID().toString()
        // An explicit retry replaces its stale failure in the pending grid.
        rows.value = rows.value.filterNot {
            asset != null && it.profile == profile && it.asset?.id == asset.id && it.canRetry
        } + Entry(id, profile, name, 0, total, phase, asset)
        return id
    }
    @Synchronized fun update(id: String, bytes: Long? = null, phase: String? = null) {
        val previous = rows.value.firstOrNull { it.id == id } ?: return
        if (previous.isCompleted || previous.canRetry) return
        val received = if (bytes == null) previous.bytes else maxOf(previous.bytes, bytes)
        if (bytes != null && previous.phase == "正在下载" && (phase == null || phase == "正在下载")) {
            TransferTelemetry.downloads.received(previous.profile, id, received - previous.bytes,
                received.toDouble() / previous.total.coerceAtLeast(1))
        }
        rows.value = rows.value.map { if (it.id == id) it.copy(bytes = received, phase = phase ?: it.phase) else it }
    }
    @Synchronized fun beginPublishing(id: String): Boolean {
        val row = rows.value.firstOrNull { it.id == id } ?: return false
        if (row.isCompleted || row.canRetry || row.phase == PUBLISHING) return false
        update(id, phase = PUBLISHING)
        return true
    }
    @Synchronized fun cancelPending(id: String) {
        val row = rows.value.firstOrNull { it.id == id } ?: return
        // Once publishing starts, let the MediaStore operation report its outcome.
        if (row.phase != PUBLISHING) update(id, phase = "已取消")
    }
    fun fail(id: String, error: Exception) {
        val phase = if (error is CancellationException) "已取消"
            else "下载失败：${error.message ?: "未知错误"}"
        update(id, phase = phase)
    }
    @Synchronized fun clearAllCompleted(profile: String) {
        rows.value = rows.value.filterNot { it.profile == profile && it.isCompleted }
    }
}
