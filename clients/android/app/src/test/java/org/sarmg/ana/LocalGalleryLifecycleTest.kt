package org.sarmg.ana

import androidx.lifecycle.Lifecycle.Event
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import org.junit.Assert.assertEquals
import org.junit.Test

class LocalGalleryLifecycleTest {
    private class Owner : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this)
    }

    @Test fun galleryObserverSkipsRegistrationReplayAndRefreshesOnActualResume() {
        for (alreadyResumed in listOf(false, true)) {
            val owner = Owner()
            val lifecycle = owner.lifecycle
            lifecycle.handleLifecycleEvent(Event.ON_CREATE)
            lifecycle.handleLifecycleEvent(Event.ON_START)
            if (alreadyResumed) lifecycle.handleLifecycleEvent(Event.ON_RESUME)

            var refreshes = 0
            val observer = observeGalleryResumes(lifecycle) { refreshes++ }
            assertEquals(0, refreshes)
            if (alreadyResumed) lifecycle.handleLifecycleEvent(Event.ON_PAUSE)
            lifecycle.handleLifecycleEvent(Event.ON_RESUME)
            assertEquals(1, refreshes)

            owner.lifecycle.removeObserver(observer)
            lifecycle.handleLifecycleEvent(Event.ON_PAUSE)
            lifecycle.handleLifecycleEvent(Event.ON_RESUME)
            assertEquals(1, refreshes)
        }
    }
}
