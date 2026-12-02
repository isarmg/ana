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

    fun refresh(source: CloudGallerySource, isCurrent: () -> Boolean) = scope.launch {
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
