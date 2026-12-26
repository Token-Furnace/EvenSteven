package org.evensteven.phone.ui.incall

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #49 leg-b follow-up: the camera-permission-gated video action must survive a
 * NON-rotation activity recreation.
 *
 * Rotation is pinned no-recreate by the manifest + InCallRotationLockTest, but
 * any other config change (night mode, font scale, locale, hardware keyboard),
 * or a system destroy/restore while the permission dialog is up, recreates
 * InCallActivity. A plain `remember` pendingVideoAction is dropped there and
 * the granted permission result would silently do nothing. The action itself
 * is a lambda (not saveable), so the activity must save a [PendingVideoRequest]
 * (call identity + action discriminator) through a custom Saver and rebuild the
 * action on restore.
 *
 * JVM source pin (precedent: InCallRotationLockTest): InCallActivity needs an
 * Android runtime and this module only ships JUnit for host tests.
 */
class InCallPendingVideoRecreationPinTest {

    private val incall: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt")
    ).first { it.exists() }.readText()

    @Test
    fun pendingVideoAction_isSaveableAcrossRecreation() {
        assertTrue(
            "pendingVideoAction must survive activity recreation via rememberSaveable",
            incall.contains("var pendingVideoAction by rememberSaveable(")
        )
        assertFalse(
            "a plain remember{} drops the deferred action on non-rotation recreation",
            incall.contains("var pendingVideoAction by remember {")
        )
    }

    @Test
    fun pendingVideoAction_saverSavesRequestNotLambda() {
        assertTrue(
            "the Saver must persist the call-bound PendingVideoRequest encoding",
            incall.contains("PendingVideoRequest.decode(") && incall.contains(".encode()")
        )
    }

    @Test
    fun pendingVideoAction_stillGuardsTheCallBeforeDispatch() {
        assertTrue(
            "a restored action must only run for the call it was requested for",
            incall.contains("canRunFor(") || incall.contains("InCallLogic.isCurrentCall(")
        )
    }

    @Test
    fun permissionDeniedPath_stillExplainsItself() {
        assertTrue(
            "a denied camera permission must still surface its message",
            incall.contains("in_call_camera_permission_denied")
        )
    }

    /** Without this the call keeps ringing after "Answer with video" + deny. */
    @Test
    fun permissionDeniedPath_answersWithAudio() {
        val denied = incall.substringAfter("} else if (!granted && pending != null) {")
            .substringBefore("fun runWithCameraPermission")
        assertTrue(
            "a denied CAMERA on the video answer must still answer, audio only",
            denied.contains("pending.answersWithAudioOnDenial(") &&
                denied.contains("answerCurrentOrById(") &&
                denied.contains("withVideo = false")
        )
    }

    /** Android answers a second request with "denied" while the first prompt is still open. */
    @Test
    fun secondTapWhilePromptIsOpen_asksOnlyOnce() {
        val request = incall.substringAfter("fun runWithCameraPermission")
            .substringBefore("LaunchedEffect(primary)")
        val guard = request.indexOf("if (pendingVideoAction?.canRunFor(call.callId, call.transportType) == true) return")
        assertTrue("a pending request must be checked first", guard >= 0)
        assertTrue(guard < request.indexOf("cameraPermissionLauncher.launch("))
    }
}
