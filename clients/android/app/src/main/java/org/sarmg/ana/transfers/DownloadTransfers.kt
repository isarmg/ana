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
    @Synchronized fun start(profile: String, asset: RemoteAsset): String {
        val entry = entryForAsset(profile, asset, "正在下载")
        append(profile, listOf(entry))
        return entry.id
    }
    @Synchronized fun start(profile: String, name: String, total: Long, phase: String = "正在下载", asset: RemoteAsset? = null): String {
        val entry = Entry(UUID.randomUUID().toString(), profile, name, 0, total, phase, asset)
        append(profile, listOf(entry))
        return entry.id
    }
    @Synchronized fun enqueue(profile: String, assets: List<RemoteAsset>): List<String> {
        if (assets.isEmpty()) return emptyList()
        val entries = assets.map { entryForAsset(profile, it, "等待下载") }
        append(profile, entries)
        return entries.map(Entry::id)
    }
    private fun entryForAsset(profile: String, asset: RemoteAsset, phase: String): Entry {
        val original = asset.original
        return Entry(UUID.randomUUID().toString(), profile, original?.filename ?: "媒体", 0,
            original?.contentSize ?: 0, phase, asset)
    }
    private fun append(profile: String, entries: List<Entry>) {
        // An explicit retry replaces its stale failure in the pending grid.
        val replacedAssets = entries.mapNotNull { it.asset?.id }.toHashSet()
        rows.value = rows.value.filterNot {
            it.profile == profile && it.canRetry && it.asset?.id in replacedAssets
        } + entries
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
    fun cancelPending(id: String) = cancelPending(setOf(id))
    @Synchronized fun cancelPending(ids: Set<String>) {
        if (ids.isEmpty()) return
        // Once publishing starts, let the MediaStore operation report its outcome.
        rows.value = rows.value.map { row ->
            if (row.id in ids && row.phase != PUBLISHING && !row.isCompleted && !row.canRetry) {
                row.copy(phase = "已取消")
            } else row
        }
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
