package org.evensteven.phone.ui.incall

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1616 source-presence pins (host-side, no Robolectric/Compose UI test infra
 * in this repo): hiding the own picture must hide only the small picture -
 * the preview view stays mounted and bound, so the engine keeps its preview
 * window and the camera keeps sending video to the other person.
 *
 * Seams pinned here:
 *  - the own-picture PiP is composed whenever local video is on, hidden or
 *    not: [VideoCallOverlay] must not unmount [SelfView] (and with it the
 *    preview AndroidView whose release unbinds the engine's preview window)
 *    just because the picture is hidden;
 *  - while hidden the PiP draws nothing, flips no camera, drags nothing and
 *    announces nothing;
 *  - the preview view is still released when local video goes off or the
 *    screen ends, so the camera closes exactly as before (#1616 check: Video
 *    off / call end).
 */
class HideOwnPictureKeepsSendingVideoTest {

    private val screen: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/incall/VideoCallScreen.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/incall/VideoCallScreen.kt")
    ).first { it.exists() }.readText()

    /** The PiP call site: everything up to the first SelfView( call. */
    private val pipCallSite: String = screen.substringBefore("SelfView(")

    private fun selfViewBody(): String {
        val start = screen.indexOf("private fun SelfView(")
        val end = screen.indexOf("\n}", start)
        return if (start >= 0 && end > start) screen.substring(start, end) else ""
    }

    @Test
    fun hidingMustNotUnmountTheOwnPicturePreviewView() {
        // #1616: the old gate unmounted SelfView (and its preview TextureView)
        // on hide; the release unbinds the engine's preview window and the
        // camera stopped sending. The PiP must be composed whenever local
        // video is on, hidden or not, and handed the visibility instead.
        assertTrue(
            "the own-picture PiP must be composed whenever local video is on",
            pipCallSite.contains("if (call.localVideoEnabled) {")
        )
        assertFalse(
            "the PiP must not be unmounted when the own picture is hidden",
            screen.contains("localVideoEnabled && selfViewVisible")
        )
        assertTrue(
            "the hidden PiP must be told it is hidden, not removed",
            screen.contains("visible = selfViewVisible")
        )
    }

    @Test
    fun hiddenOwnPictureDrawsNothingFlipsNothingAndDragsNothing() {
        val body = selfViewBody()
        assertTrue("hidden PiP must draw nothing", body.contains(".alpha(if (visible) 1f else 0f)"))
        assertTrue(
            "hidden PiP must not flip the camera",
            body.contains("enabled = visible && InCallLogic.shouldShowSwitchCameraTile(call)")
        )
        assertTrue("hidden PiP must not drag", body.contains("if (!visible) return@pointerInput"))
        assertTrue(
            "showing again must re-arm the drag on the mounted preview",
            body.contains(".pointerInput(visible)")
        )
        assertTrue(
            "hidden PiP must not announce itself to accessibility",
            body.contains("if (visible) { contentDescription = label }")
        )
    }

    @Test
    fun previewViewStillReleasedWhenLocalVideoOffOrScreenEnds() {
        // #1616 check: the camera must still close when Video is turned off
        // or the call ends - the release seam stays on the view's lifecycle.
        assertTrue(
            "the preview view release must stay wired to the engine unbind",
            screen.contains("onRelease = { onPreviewView(null) }")
        )
        assertTrue(
            "the preview view must still be handed to the binder on mount",
            screen.contains("TextureView(ctx).also(onPreviewView)")
        )
    }
}
