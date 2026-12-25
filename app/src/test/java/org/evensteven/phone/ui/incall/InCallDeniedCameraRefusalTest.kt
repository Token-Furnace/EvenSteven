package org.evensteven.phone.ui.incall

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #750 Part B follow-up (G2): CAMERA refused while ACCEPTING the remote
 * video upgrade request must send the refusal - the request (the remote video
 * re-INVITE) is answered instead of left ringing unanswered while the banner
 * cleared. The granted branch runs the accept; the denial branch must refuse.
 *
 * InCallActivity needs an Android runtime, so the wiring is pinned from source
 * (precedent: InCallPendingVideoRecreationPinTest).
 */
class InCallDeniedCameraRefusalTest {

    private val incall: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt")
    ).first { it.exists() }.readText()

    private val pending: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/incall/InCallPendingVideo.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/incall/InCallPendingVideo.kt")
    ).first { it.exists() }.readText()

    @Test
    fun deniedCameraWhileAcceptingRemoteUpgrade_sendsTheRefusal() {
        val denied = incall.substringAfter("} else if (!granted && pending != null) {")
            .substringBefore("fun runWithCameraPermission")
        assertTrue(
            "a denied CAMERA on the remote-upgrade accept must send the refusal",
            denied.contains("respondToRemoteVideoUpgrade(false)")
        )
        assertTrue(
            "the refusal must be the remote-upgrade action's denial branch",
            denied.contains("refusesRemoteUpgradeOnDenial(")
        )
    }

    @Test
    fun deniedCameraRefusal_staysGuardedByTheStaleCallCheck() {
        val denied = incall.substringAfter("} else if (!granted && pending != null) {")
            .substringBefore("fun runWithCameraPermission")
        assertTrue(
            "the refusal must only run while the request still identifies the current call",
            denied.contains("refusesRemoteUpgradeOnDenial(current.callId, current.transportType)")
        )
    }

    @Test
    fun deniedCameraRefusal_helperDeclaresRemoteUpgradeOnly() {
        assertTrue(
            "the denial helper must exist on the pending request",
            pending.contains("refusesRemoteUpgradeOnDenial(")
        )
        val helper = pending.substringAfter("fun refusesRemoteUpgradeOnDenial(")
            .take(400)
        assertTrue(
            "the helper must be the ACCEPT_REMOTE_UPGRADE action",
            helper.contains("ACCEPT_REMOTE_UPGRADE")
        )
        assertTrue(
            "the helper must reuse the stale-call guard",
            helper.contains("canRunFor(")
        )
    }

    @Test
    fun deniedCamera_answerWithVideoStillAnswersAudioOnly() {
        val denied = incall.substringAfter("} else if (!granted && pending != null) {")
            .substringBefore("fun runWithCameraPermission")
        assertTrue(
            "the video answer denial must keep answering audio only",
            denied.contains("pending.answersWithAudioOnDenial(") &&
                denied.contains("answerCurrentOrById(") &&
                denied.contains("withVideo = false")
        )
        assertTrue(
            "the denied camera message must stay",
            incall.contains("in_call_camera_permission_denied")
        )
    }
}
