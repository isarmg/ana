package org.sarmg.ana

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal suspend fun <Resource, Image> loadRemoteImage(
    resource: Resource, thumbnail: Resource?, preview: Boolean,
    fetch: suspend (Resource, Boolean) -> Image?, display: (Image?) -> Unit,
) {
    if (preview && thumbnail != null) {
        try {
            display(fetch(thumbnail, false))
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // The primary preview can load even when its placeholder fails.
        }
    }
    currentCoroutineContext().ensureActive()
    fetch(resource, preview)?.let(display)
}
