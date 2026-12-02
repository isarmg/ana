package org.sarmg.ana

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Main-thread gallery selection and preview, including requests waiting for catalog details. */
internal class LocalGalleryInteractions<T>(private val id: (T) -> String) {
    var values by mutableStateOf<Map<String, T>>(emptyMap())
        private set
    var active by mutableStateOf(false)
        private set
    var preview by mutableStateOf<T?>(null)
        private set
    var generation = 0
        private set
    private var entryGeneration = 0
    private var previewGeneration = 0

    fun enterSelection() { active = true }

    fun invalidateEntries() { entryGeneration++ }

    fun closePreview() {
        previewGeneration++
        preview = null
    }

    fun reset() {
        generation++
        invalidateEntries()
        values = emptyMap()
        active = false
    }

    fun toggle(value: T) {
        enterSelection()
        generation++
        val key = id(value)
        values = if (key in values) values - key else values + (key to value)
    }

    fun retain(sources: Set<String>) {
        values = values.filterKeys { it in sources }
        if (preview?.let { id(it) !in sources } == true) closePreview()
    }

    fun openEntry(
        scope: CoroutineScope,
        select: Boolean,
        isCurrent: () -> Boolean,
        read: suspend () -> T,
        onFailure: (Exception) -> Unit,
    ): Job {
        // Preview taps replace one another; independent selection taps may all finish.
        if (select) {
            enterSelection()
            generation++
        } else {
            previewGeneration++
        }
        val request = entryGeneration
        val previewRequest = previewGeneration
        fun canPublish() = request == entryGeneration &&
            (select || (previewRequest == previewGeneration && !active)) && isCurrent()
        return scope.launch {
            try {
                val row = read()
                ensureActive()
                if (canPublish()) {
                    if (select) toggle(row) else preview = row
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                if (canPublish()) onFailure(e)
            }
        }
    }

    suspend fun selectScope(isCurrentQuery: () -> Boolean, read: suspend () -> List<T>) {
        if (!active) return
        val request = generation
        val chosen = read()
        currentCoroutineContext().ensureActive()
        if (active && request == generation && isCurrentQuery()) {
            values = values + chosen.associateBy(id)
        }
    }

    suspend fun submit(
        io: CoroutineDispatcher,
        persist: (List<T>) -> Unit,
        schedule: () -> Unit,
        onSubmitted: () -> Unit,
    ) {
        val request = generation
        val selectedRows = values.values.toList()
        withContext(io) {
            persist(selectedRows)
            schedule()
        }
        // Once persisted, the batch still runs if the user cancels or builds a new selection.
        if (request == generation) {
            reset()
            onSubmitted()
        }
    }
}
