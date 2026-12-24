package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** #819/#825: a camera flip must attach our own picture again, and only that one. */
class VideoWindowBinderTest {
    private val calls = mutableListOf<String>()
    private var failOn: String? = null
    private val binder = VideoWindowBinder(
        setRemote = { record("remote=$it") },
        setPreview = { record("preview=$it") }
    )

    private fun record(call: String) {
        calls += call
        if (call == failOn) error("native window")
    }

    @Test
    fun rebindClearsThenRestoresThePreviewAndLeavesTheRemotePictureAlone() {
        binder.bind("R", "P")
        calls.clear()
        binder.rebindPreview()
        assertEquals(listOf("preview=null", "preview=P"), calls)
    }

    @Test
    fun rebindDoesNothingAfterScreenReleasedItsViews() {
        binder.bind("R", "P")
        binder.bind(null, null)
        calls.clear()
        binder.rebindPreview()
        assertEquals(emptyList<String>(), calls)
    }

    @Test
    fun failedClearStillRestoresThePreview() {
        binder.bind("R", "P")
        calls.clear()
        failOn = "preview=null"
        assertTrue(runCatching { binder.rebindPreview() }.isFailure)
        assertEquals(listOf("preview=null", "preview=P"), calls)
    }

    @Test
    fun failedRemoteViewStillBindsThePreview() {
        failOn = "remote=R"
        assertTrue(runCatching { binder.bind("R", "P") }.isFailure)
        assertEquals(listOf("remote=R", "preview=P"), calls)
    }
}
