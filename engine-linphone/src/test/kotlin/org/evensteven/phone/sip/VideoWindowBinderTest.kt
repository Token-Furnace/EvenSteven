package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** #819/#825: a camera flip must attach the video views again. */
class VideoWindowBinderTest {
    private val calls = mutableListOf<String>()
    private val binder = VideoWindowBinder(
        setRemote = { calls += "remote=$it" },
        setPreview = { calls += "preview=$it" }
    )

    @Test
    fun rebindClearsThenRestoresBothViews() {
        binder.bind("R", "P")
        calls.clear()
        binder.rebind()
        assertEquals(listOf("remote=null", "remote=R", "preview=null", "preview=P"), calls)
    }

    @Test
    fun rebindLeavesHiddenRemoteViewUnbound() {
        binder.bind(null, "P")
        calls.clear()
        binder.rebind()
        assertEquals(listOf("preview=null", "preview=P"), calls)
    }

    @Test
    fun rebindDoesNothingAfterScreenReleasedItsViews() {
        binder.bind("R", "P")
        binder.bind(null, null)
        calls.clear()
        binder.rebind()
        assertEquals(emptyList<String>(), calls)
    }

    @Test
    fun failedClearStillRestoresThatViewAndRebindsTheOther() {
        var failClear = false
        val failing = VideoWindowBinder(
            setRemote = {
                calls += "remote=$it"
                if (failClear && it == null) error("native window")
            },
            setPreview = { calls += "preview=$it" }
        )
        failing.bind("R", "P")
        calls.clear()
        failClear = true
        assertTrue(runCatching { failing.rebind() }.isFailure)
        assertEquals(listOf("remote=null", "remote=R", "preview=null", "preview=P"), calls)
    }
}
