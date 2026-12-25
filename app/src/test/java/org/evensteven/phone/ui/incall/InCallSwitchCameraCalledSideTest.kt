package org.evensteven.phone.ui.incall

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #529 called-side flip: the Flip tap decision for "called side, only a SIP call".
 *
 * Host-side source-presence pins (no Robolectric/Compose UI test infra in this repo),
 * same split as InCallSwitchCameraTileTest: the tap must reach
 * [UnifiedCallCoordinator.switchSipCamera] whenever the rendered call IS the SIP
 * call - the called side, only a SIP call, included - while a null primary or a
 * cellular-primary swap must not flip a camera on a leg the user is not looking at
 * (decision class of the video toggle's disable branch, transport made explicit).
 */
class InCallSwitchCameraCalledSideTest {

    private val activity: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt")
    ).first { it.exists() }.readText()

    private fun lambdaBody(): String {
        val start = activity.indexOf("onSwitchCamera = {")
        val end = activity.indexOf("onBindVideoWindows", start)
        return if (start >= 0 && end > start) activity.substring(start, end) else ""
    }

    private fun assertBefore(container: String, first: String, second: String, label: String) {
        val firstAt = container.indexOf(first)
        val secondAt = container.indexOf(second)
        assertTrue("$label: missing '$first'", firstAt >= 0)
        assertTrue("$label: missing '$second'", secondAt >= 0)
        assertTrue("$label: '$first' must precede '$second'", firstAt < secondAt)
    }

    @Test
    fun switchCameraTap_calledSide_onlyASipCall_reachesCoordinator() {
        val body = lambdaBody()
        assertTrue("onSwitchCamera lambda missing", activity.contains("onSwitchCamera = {"))
        // Called side, only a SIP call: the rendered call is SIP, so the tap must
        // reach the coordinator whatever else moved (primary swap of transports
        // aside) - the coordinator call is behind the guards, never dropped for
        // the SIP-only called side.
        assertTrue(
            "called-side SIP-only tap must reach switchSipCamera()",
            body.contains("app.callCoordinator.switchSipCamera()")
        )
        // The null-primary guard is kept (same class as onVerifyZrtp/onToggleVideo).
        assertTrue(
            "null-primary guard missing",
            body.contains("current != null")
        )
        // The mis-fire guard: only a rendered SIP call flips; a cellular primary
        // (or any non-SIP rendered call) must not reach the coordinator.
        assertTrue(
            "SIP transport guard missing before the coordinator call",
            body.contains("CallTransportType.SIP")
        )
        assertBefore(
            body,
            "CallTransportType.SIP",
            "app.callCoordinator.switchSipCamera()",
            "the SIP transport check must gate the coordinator call"
        )
        assertBefore(
            body,
            "current != null",
            "app.callCoordinator.switchSipCamera()",
            "the null guard must gate the coordinator call"
        )
    }

    @Test
    fun switchCameraTap_cellularPrimary_doesNotReachCoordinator() {
        val body = lambdaBody()
        // The rendered call being non-SIP (cellular primary swap) must not fire
        // the flip: the guard text exists and the coordinator call sits inside
        // the guarded branch.
        assertTrue("SIP transport guard missing", body.contains("current.transportType == CallTransportType.SIP"))
        // Nothing outside the guarded branch calls the coordinator: the lambda
        // body between the guard line and the coordinator call contains no other
        // unconditional switchSipCamera invocation.
        val guardAt = body.indexOf("current.transportType == CallTransportType.SIP")
        val callAt = body.indexOf("app.callCoordinator.switchSipCamera()")
        assertTrue("guard must precede the coordinator call", guardAt >= 0 && callAt > guardAt)
        assertFalse(
            "coordinator call must not appear before the SIP guard",
            body.substring(0, guardAt).contains("app.callCoordinator.switchSipCamera()")
        )
    }
}
