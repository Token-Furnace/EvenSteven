package org.evensteven.phone.spamlist

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import org.evensteven.phone.ui.settings.onEachResume
import org.junit.Assert.assertEquals
import org.junit.Test

/** The spam list rows read contacts access again each time Settings resumes. */
class SpamListResumeTest {
    private val owner = object : LifecycleOwner {
        val registry: LifecycleRegistry = LifecycleRegistry.createUnsafe(this)
        override val lifecycle: Lifecycle get() = registry
    }

    @Test fun runsOnEveryResumeUntilStopped() {
        var reads = 0
        val stop = onEachResume(owner.lifecycle) { reads++ }
        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        assertEquals(2, reads)
        stop()
        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        assertEquals(2, reads)
    }
}
