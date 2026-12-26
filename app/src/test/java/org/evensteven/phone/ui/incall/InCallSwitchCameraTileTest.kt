package org.evensteven.phone.ui.incall

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #529 front/back camera-switch tile: source-presence + wiring pins (host-side,
 * no Robolectric/Compose UI test infra in this repo).
 *
 * Two pin layers, honestly labeled (same split as InCallLandscapeOnHoldTest):
 *  - pure-logic pins on [InCallLogic.shouldShowSwitchCameraTile] (also pinned in
 *    InCallRegressionTest);
 *  - source-presence pins proving the tile is composed with the #489 testTag
 *    shape (`incall_switch_camera_tile`), its label comes from
 *    R.string.switch_camera, it sits inside the SIP control deck, its tap is
 *    wired to [InCallActivity.onSwitchCamera] →
 *    [UnifiedCallCoordinator.switchSipCamera] → [SipEngine.switchCamera], and
 *    each engine's switch mechanism is present and honest (enumeration for
 *    Linphone; closed/!video/Unsupported/Error all surface false for baresip,
 *    never a silent no-op).
 *
 * The instrumented two-camera proof (tile present in a uiautomator dump, tap
 * flips the capture device, remote side sees the preview change) is owed to
 * the device lane and is not run here.
 */
class InCallSwitchCameraTileTest {

    private val screen: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/incall/InCallScreen.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/incall/InCallScreen.kt")
    ).first { it.exists() }.readText()

    private val logic: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/incall/InCallLogic.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/incall/InCallLogic.kt")
    ).first { it.exists() }.readText()

    private val activity: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt")
    ).first { it.exists() }.readText()

    private val coordinator: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    private val linphone: String = listOf(
        File("engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("../engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt")
    ).first { it.exists() }.readText()

    private val baresipEngine: String = listOf(
        File("engine-baresip/src/main/kotlin/org/evensteven/phone/sip/baresip/BaresipSipEngine.kt"),
        File("app/src/engineFull/java/org/evensteven/phone/sip/baresip/BaresipSipEngine.kt"),
        File("../engine-baresip/src/main/kotlin/org/evensteven/phone/sip/baresip/BaresipSipEngine.kt")
    ).first { it.exists() }.readText()

    private val baresipPort: String = listOf(
        File("engine-baresip/src/main/kotlin/org/evensteven/phone/sip/baresip/BaresipNativePort.kt"),
        File("app/src/engineFull/java/org/evensteven/phone/sip/baresip/BaresipNativePort.kt"),
        File("../engine-baresip/src/main/kotlin/org/evensteven/phone/sip/baresip/BaresipNativePort.kt")
    ).first { it.exists() }.readText()

    private fun assertBefore(container: String, first: String, second: String, label: String) {
        val firstAt = container.indexOf(first)
        val secondAt = container.indexOf(second)
        assertTrue("$label: missing '$first'", firstAt >= 0)
        assertTrue("$label: missing '$second'", secondAt >= 0)
        assertTrue("$label: '$first' must precede '$second'", firstAt < secondAt)
    }

    /** Body of LinphoneEngine.switchCamera(), for inspecting its mechanism. */
    private fun switchCameraBody(): String {
        val start = linphone.indexOf("override fun switchCamera(): Boolean")
        val end = linphone.indexOf("override fun canSwitchCamera(): Boolean", start)
        return if (start >= 0 && end > start) linphone.substring(start, end) else ""
    }

    // ------------------------------------------------- source-presence: tile + testTag + wiring

    @Test
    fun switchCameraTileUsesThe489TestTagShape() {
        assertTrue(
            "incall_switch_camera_tile testTag missing from the switch tile",
            screen.contains("testTag = \"incall_switch_camera_tile\"")
        )
        assertFalse(
            "the old incall_switch_camera tag must not remain (it would break catalog parity)",
            screen.contains("testTag = \"incall_switch_camera\"")
        )
    }

    @Test
    fun switchCameraTileLabelComesFromStrings() {
        // PixelControlTile passes its label as the icon contentDescription;
        // the label is the localized R.string.switch_camera.
        assertTrue(
            "switch tile label must be the localized switch_camera string",
            screen.contains("label = stringResource(R.string.switch_camera)")
        )
    }

    @Test
    fun switchCameraTileIsGatedAndInsideTheSipDeck() {
        // Composed only when the pure gate holds ...
        assertTrue(
            "shouldShowSwitchCameraTile gate missing",
            screen.contains(
                "InCallLogic.shouldShowSwitchCameraTile(call)"
            )
        )
        // ... inside the SIP control deck (controlsShown && SIP), matching the
        // Video tile's gating neighborhood and not the held-landscape scroll.
        assertBefore(
            screen,
            "if (controlsShown && call.transportType == CallTransportType.SIP) {",
            "InCallLogic.shouldShowSwitchCameraTile(",
            "tile must be composed inside the SIP control deck"
        )
        assertTrue(
            "switch tile must sit in the controls row next to the video tile",
            screen.contains("testTag = \"incall_video\"") && screen.contains("testTag = \"incall_switch_camera_tile\"")
        )
    }

    @Test
    fun switchCameraTapIsWiredThroughCoordinatorToTheEngine() {
        // The tile's onClick → onSwitchCamera() ...
        assertTrue("onSwitchCamera() call missing from the tile", screen.contains("onSwitchCamera()"))
        // ... exposed by PixelInCallScreen ...
        assertTrue("onSwitchCamera parameter missing", screen.contains("onSwitchCamera: () -> Unit,"))
        // ... implemented in the activity via the coordinator ...
        assertBefore(
            activity,
            "onSwitchCamera = {",
            "app.callCoordinator.switchSipCamera()",
            "activity must delegate the switch tap to the coordinator"
        )
        // ... which forwards to the engine (engine-neutral: any SipEngine).
        assertTrue(
            "coordinator switchSipCamera must forward to engine.switchCamera()",
            coordinator.contains("fun switchSipCamera()") &&
                coordinator.contains("engine?.switchCamera()")
        )
    }

    @Test
    fun flipIsRefusedOnHoldAndAttachesThePreviewAgain() {
        // #819: hold check, then the flip, then the frame counter goes back on.
        val flip = coordinator.substringAfter("fun switchSipCamera()").substringBefore("\n    }")
        assertBefore(flip, "isOnHold == true) return", "engine?.switchCamera()", "hold must be checked before the flip")
        assertBefore(flip, "engine?.switchCamera()", "reattachRendererWindows()", "the counter goes on after the engine bound the view")
        assertBefore(
            switchCameraBody(),
            "core.videoDevice = next",
            "videoWindows.rebindPreview()",
            "the preview must be attached again after the camera changed"
        )
    }

    @Test
    fun aStreamSwitchedOnMidCallGetsItsFrameCounter() {
        // #819: each enabled tick puts the counter on; it does nothing where one is already on.
        val tick = listOf(
            File("src/main/java/org/evensteven/phone/diagnostics/EvenStevenCallEventStream.kt"),
            File("app/src/main/java/org/evensteven/phone/diagnostics/EvenStevenCallEventStream.kt")
        ).first { it.exists() }.readText().substringAfter("fun onCallTick(").substringBefore("\n    }")
        assertBefore(tick, "if (!consultGate()) return", "reattachRendererWindows()", "only while the stream is on")
    }

    // ------------------------------------------------- source-presence: per-engine switch mechanism

    @Test
    fun linphoneSwitchesByEnumerationNotNameGuess() {
        // switchCamera() enumerates real devices and rotates core.videoDevice.
        assertTrue(
            "LinphoneEngine.switchCamera() missing",
            linphone.contains("override fun switchCamera(): Boolean")
        )
        assertTrue(
            "switchCamera must enumerate real camera devices",
            linphone.contains("val cameras = realCameraDevices()")
        )
        assertTrue(
            "switchCamera must rotate to the next video device index",
            linphone.contains("core.videoDevice = next")
        )
        assertTrue(
            "canSwitchCamera must report >= 2 real devices",
            linphone.contains("override fun canSwitchCamera(): Boolean = realCameraDevices().size >= 2")
        )
        // Honest reporting: only the INITIAL front pick uses a name substring
        // (selectPreferredFrontCamera); switching itself enumerates devices and
        // never guesses by name. Slice the switchCamera body to confirm.
        assertFalse(
            "switchCamera body must not guess front/back by name substring",
            switchCameraBody().contains("contains(\"fron")
        )
        assertTrue(
            "switchCamera body must enumerate real camera devices",
            switchCameraBody().contains("realCameraDevices()")
        )
    }

    @Test
    fun baresipSwitchSurfacesHonestlyNeverSilentNoop() {
        // The port declares the capability and the ops.
        assertTrue("port Feature.CAMERA_SWITCH missing", baresipPort.contains("CAMERA_SWITCH"))
        assertTrue("port switchCamera() missing", baresipPort.contains("fun switchCamera(): Result"))
        assertTrue("port canSwitchCamera() missing", baresipPort.contains("fun canSwitchCamera(): Boolean"))
        // The engine is honest on every failure mode: closed, no video
        // capability, port Unsupported, and port Error all return false with
        // a category-only log - never a fabricated success / silent no-op.
        assertTrue(
            "baresip switchCamera must refuse when closed",
            baresipEngine.contains("switchCamera refused: engine closed")
        )
        assertTrue(
            "baresip switchCamera must refuse without video capability",
            baresipEngine.contains("camera switch unsupported by this baresip build")
        )
        assertTrue(
            "baresip switchCamera must surface port Unsupported",
            baresipEngine.contains("camera switch unsupported: ${'$'}{result.feature}")
        )
        assertTrue(
            "baresip switchCamera must surface port Error",
            baresipEngine.contains("camera switch failed: ${'$'}{result.code}")
        )
        assertTrue(
            "baresip canSwitchCamera must be capability-gated",
            baresipEngine.contains("port.capabilities().video && port.canSwitchCamera()")
        )
    }
}
