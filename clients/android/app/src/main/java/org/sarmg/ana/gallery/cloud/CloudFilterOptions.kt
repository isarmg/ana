package org.sarmg.ana

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Publishes photo pages before loading optional filter choices. */
internal class CloudFilterOptions(private val scope: CoroutineScope) {
    var albums by mutableStateOf<List<Pair<String, String>>>(emptyList())
        private set
    var devices by mutableStateOf<List<Pair<String, String>>>(emptyList())
        private set
    var tags by mutableStateOf<List<Pair<String, String>>>(emptyList())
        private set

    suspend fun loadPage(
        source: CloudGallerySource,
        firstPage: Boolean,
        isCurrent: () -> Boolean,
        fetch: suspend CloudGallerySource.() -> RemoteLibrary.Page,
        publish: (RemoteLibrary.Page) -> Unit,
    ) {
        val page = source.fetch()
        if (!isCurrent()) return
        publish(page)
        if (firstPage) scope.launch { refresh(source, isCurrent) }
    }

    private suspend fun refresh(source: CloudGallerySource, isCurrent: () -> Boolean) {
        suspend fun update(read: suspend () -> List<Pair<String, String>>, apply: (List<Pair<String, String>>) -> Unit) {
            if (!isCurrent()) return
            try {
                val options = read()
                if (isCurrent()) apply(options)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // Keep the previous options while this endpoint is unavailable.
            }
        }
        update(source::albums) { albums = it }
        update(source::devices) { devices = it }
        update(source::tags) { tags = it }
    }
}
