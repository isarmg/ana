package org.sarmg.ana

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.time.LocalDate
import java.time.ZoneOffset

internal data class CloudGalleryQuery(
    val trash: Boolean,
    val favorites: Boolean,
    val album: String?,
    val mode: PhotoDiscovery,
    val filters: CloudFilters,
)

/** Main-thread owner of page publication for scrolling, refresh, and Select All. */
internal class CloudGalleryPagination(
    private val source: CloudGallerySource,
    val options: CloudFilterOptions,
    private val utcDate: () -> LocalDate = { LocalDate.now(ZoneOffset.UTC) },
) {
    private val pages = mutableStateListOf<RemoteAsset>()
    val assets: List<RemoteAsset> get() = pages
    private val assetIds = HashSet<String>()
    private val seenCursors = HashSet<String>()
    private var generation = 0
    private var activeQuery: CloudGalleryQuery? = null
    private var inFlight by mutableStateOf<CompletableDeferred<Unit>?>(null)

    var cursor by mutableStateOf<String?>(null)
        private set
    var started by mutableStateOf(false)
        private set
    val loading: Boolean get() = inFlight != null
    var today by mutableStateOf(utcDate())
        private set
    var loadError by mutableStateOf<String?>(null)
        private set
    var notice by mutableStateOf("")

    fun snapshot(): List<RemoteAsset> = pages.toList()

    suspend fun load(query: CloudGalleryQuery, reset: Boolean): Boolean {
        if (!reset && (loading || cursor == null || activeQuery != query)) return false
        if (reset) {
            generation++
            activeQuery = query
            pages.clear()
            assetIds.clear()
            seenCursors.clear()
            cursor = null
            started = false
            loadError = null
            today = utcDate()
        }
        val stamp = generation
        val request = CompletableDeferred<Unit>()
        val previous = inFlight
        inFlight = request
        // A replacement query owns the gallery even while an older fetch is finishing.
        previous?.complete(Unit)
        try {
            val page = source.page(cursor, query.trash, query.favorites, query.album, query.mode.filters(query.filters, today))
            currentCoroutineContext().ensureActive()
            if (stamp != generation) return false
            check(page.nextCursor == null || seenCursors.add(page.nextCursor)) { "分页游标重复，请重试" }
            pages.addAll(page.items.filter { assetIds.add(it.id) })
            cursor = page.nextCursor
            started = true
            loadError = null
            notice = if (page.cached) "正在显示离线缓存" else ""
            if (reset) options.refresh(source) { stamp == generation }
            return true
        } catch (error: CancellationException) {
            throw error
        } catch (error: ConfigStorageException) {
            throw error
        } catch (error: Exception) {
            if (stamp == generation) {
                loadError = error.message ?: "加载失败"
                notice = loadError.orEmpty()
            }
            return false
        } finally {
            if (inFlight === request) inFlight = null
            request.complete(Unit)
        }
    }

    suspend fun loadRemaining(query: CloudGalleryQuery): Boolean {
        val stamp = generation
        while (stamp == generation) {
            val request = inFlight ?: break
            request.await()
        }
        if (stamp != generation || (started && activeQuery != query)) return false
        if (!started && !load(query, reset = true)) return false
        while (cursor != null) {
            if (!load(query, reset = false)) return false
        }
        return true
    }
}
