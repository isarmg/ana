package org.sarmg.ana

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Serializes gallery operations and coalesces refreshes that arrive while one runs. */
internal class LocalGalleryOperations {
    var busy by mutableStateOf(false)
        private set
    private var pendingScan: Boolean? = null
    val hasPendingScan: Boolean get() = pendingScan == true

    fun deferRefresh(scan: Boolean) {
        pendingScan = scan || hasPendingScan
    }

    fun run(scope: CoroutineScope, refresh: (Boolean) -> Unit, work: suspend CoroutineScope.() -> Unit): Job {
        busy = true
        return scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                ensureActive()
                work()
            } finally {
                busy = false
                val scan = pendingScan
                pendingScan = null
                if (isActive && scan != null) refresh(scan)
            }
        }
    }
}
