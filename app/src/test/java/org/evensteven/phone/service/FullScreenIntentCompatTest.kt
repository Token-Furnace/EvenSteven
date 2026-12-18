package org.evensteven.phone.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Pins the pure API-34 full-screen-intent gate used by both incoming-call
 * notification paths. 34 is UPSIDE_DOWN_CAKE, from which the platform can deny FSI.
 */
class FullScreenIntentCompatTest {

    @Test
    fun shouldSetFullScreenIntent_belowApi34_rawFalse_true() {
        assertTrue(shouldSetFullScreenIntent(sdkInt = 33, canUseFullScreenIntentRaw = false))
    }

    @Test
    fun shouldSetFullScreenIntent_belowApi34_rawTrue_true() {
        assertTrue(shouldSetFullScreenIntent(sdkInt = 33, canUseFullScreenIntentRaw = true))
    }

    @Test
    fun shouldSetFullScreenIntent_atApi34_rawFalse_false() {
        assertFalse(shouldSetFullScreenIntent(sdkInt = 34, canUseFullScreenIntentRaw = false))
    }

    @Test
    fun shouldSetFullScreenIntent_atApi34_rawTrue_true() {
        assertTrue(shouldSetFullScreenIntent(sdkInt = 34, canUseFullScreenIntentRaw = true))
    }

    @Test
    fun shouldSetFullScreenIntent_aboveApi34_rawFalse_false() {
        assertFalse(shouldSetFullScreenIntent(sdkInt = 36, canUseFullScreenIntentRaw = false))
    }

    @Test
    fun incomingPresentation_canFsiTrue_unlocked_fullScreen() {
        assertEquals(
            IncomingPresentation.FULL_SCREEN,
            incomingPresentation(canFsi = true, isKeyguardLocked = false)
        )
    }

    @Test
    fun incomingPresentation_canFsiTrue_locked_fullScreen() {
        assertEquals(
            IncomingPresentation.FULL_SCREEN,
            incomingPresentation(canFsi = true, isKeyguardLocked = true)
        )
    }

    @Test
    fun incomingPresentation_canFsiFalse_unlocked_notification() {
        assertEquals(
            IncomingPresentation.NOTIFICATION,
            incomingPresentation(canFsi = false, isKeyguardLocked = false)
        )
    }

    @Test
    fun incomingPresentation_canFsiFalse_locked_notification() {
        assertEquals(
            IncomingPresentation.NOTIFICATION,
            incomingPresentation(canFsi = false, isKeyguardLocked = true)
        )
    }

    @Test
    fun incomingPresentationMatrix_belowApi34_alwaysFullScreen() {
        // Below the FSI gate canFsi is always true, regardless of raw permission or keyguard.
        for (sdkInt in listOf(33)) {
            for (raw in listOf(false, true)) {
                for (locked in listOf(false, true)) {
                    assertEquals(
                        "sdk=$sdkInt raw=$raw locked=$locked",
                        IncomingPresentation.FULL_SCREEN,
                        decisionFor(sdkInt, raw, locked)
                    )
                }
            }
        }
    }

    @Test
    fun incomingPresentationMatrix_atApi34_rawDenied_notification() {
        for (locked in listOf(false, true)) {
            assertEquals(
                "locked=$locked",
                IncomingPresentation.NOTIFICATION,
                decisionFor(sdkInt = 34, raw = false, isKeyguardLocked = locked)
            )
        }
    }

    @Test
    fun incomingPresentationMatrix_atApi34_rawAllowed_fullScreen() {
        for (locked in listOf(false, true)) {
            assertEquals(
                "locked=$locked",
                IncomingPresentation.FULL_SCREEN,
                decisionFor(sdkInt = 34, raw = true, isKeyguardLocked = locked)
            )
        }
    }

    @Test
    fun incomingPresentationMatrix_aboveApi34_rawDenied_notification() {
        for (locked in listOf(false, true)) {
            assertEquals(
                "locked=$locked",
                IncomingPresentation.NOTIFICATION,
                decisionFor(sdkInt = 36, raw = false, isKeyguardLocked = locked)
            )
        }
    }

    @Test
    fun incomingPresentationMatrix_aboveApi34_rawAllowed_fullScreen() {
        for (locked in listOf(false, true)) {
            assertEquals(
                "locked=$locked",
                IncomingPresentation.FULL_SCREEN,
                decisionFor(sdkInt = 36, raw = true, isKeyguardLocked = locked)
            )
        }
    }

    // locked x screenOff x canFsi, fully pinned for incoming calls. Direct
    // launch is the FSI-equivalent presentation: allowed with FSI, or when
    // unlocked and interactive; locked/screen-off without FSI uses the
    // notification instead.
    @Test
    fun shouldLaunchDirectActivity_incomingFullMatrix_pinned() {
        for (locked in listOf(false, true)) {
            for (screenOff in listOf(false, true)) {
                assertTrue(
                    "canFsi=true locked=$locked screenOff=$screenOff",
                    shouldLaunchDirectActivity(
                        isIncoming = true, canFsi = true,
                        isLocked = locked, isScreenOff = screenOff
                    )
                )
            }
        }
        assertTrue(shouldLaunchDirectActivity(true, false, isLocked = false, isScreenOff = false))
        assertFalse(shouldLaunchDirectActivity(true, false, isLocked = true, isScreenOff = false))
        assertFalse(shouldLaunchDirectActivity(true, false, isLocked = false, isScreenOff = true))
        assertFalse(shouldLaunchDirectActivity(true, false, isLocked = true, isScreenOff = true))
    }

    @Test
    fun shouldLaunchDirectActivity_nonIncoming_neverLaunches() {
        for (canFsi in listOf(false, true)) {
            for (locked in listOf(false, true)) {
                for (screenOff in listOf(false, true)) {
                    assertFalse(
                        "canFsi=$canFsi locked=$locked screenOff=$screenOff",
                        shouldLaunchDirectActivity(
                            isIncoming = false, canFsi = canFsi,
                            isLocked = locked, isScreenOff = screenOff
                        )
                    )
                }
            }
        }
    }

    @Test
    fun fsiLaunchSuppressionReason_categories() {
        assertEquals("locked", fsiLaunchSuppressionReason(isLocked = true, isScreenOff = false))
        assertEquals("screen_off", fsiLaunchSuppressionReason(isLocked = false, isScreenOff = true))
        assertEquals("locked_screen_off", fsiLaunchSuppressionReason(isLocked = true, isScreenOff = true))
    }

    @Test
    fun shouldShowFsiExplainer_matrix() {
        assertFalse(shouldShowFsiExplainer(sdkInt = 33, canUseFsi = false, dismissed = false))
        assertTrue(shouldShowFsiExplainer(sdkInt = 34, canUseFsi = false, dismissed = false))
        assertTrue(shouldShowFsiExplainer(sdkInt = 36, canUseFsi = false, dismissed = false))
        assertFalse(shouldShowFsiExplainer(sdkInt = 34, canUseFsi = true, dismissed = false))
        assertFalse(shouldShowFsiExplainer(sdkInt = 34, canUseFsi = false, dismissed = true))
    }

    // Source-order pins: these paths need Android services, so (like
    // CellularCallLifecycleOrderingTest) the wiring is pinned on the source.
    private fun mainSource(relative: String): String = listOf(
        File("src/main/java/org/evensteven/phone/$relative"),
        File("app/src/main/java/org/evensteven/phone/$relative")
    ).first { it.exists() }.readText()

    @Test
    fun sipIncoming_postsNotificationBeforeGatedLaunch() {
        val body = mainSource("service/UnifiedCallCoordinator.kt")
            .substringAfter("fun showSipIncomingCallUi")
            .substringBefore("\n    // ---------------------------------------------------------------- SIP Call Control")
        val notify = body.indexOf("showIncomingCallNotification")
        val gate = body.indexOf("shouldLaunchDirectActivity")
        val launch = body.indexOf("launchInCallActivity()")
        assertTrue("SIP incoming must post the notification", notify >= 0)
        assertTrue("SIP incoming must gate the direct launch on the predicate", gate >= 0)
        assertTrue(
            "notification must precede the gated launch (notify=$notify gate=$gate launch=$launch)",
            notify < gate && gate < launch
        )
        assertTrue(
            "suppressed SIP launch must log the category line",
            body.contains("fgs_launch_suppressed")
        )
    }

    @Test
    fun cellularIncoming_usesPredicateAndLogsSuppression() {
        val body = mainSource("telecom/CellularCallManager.kt")
            .substringAfter("private fun launchInCallScreenIfNeeded")
            .substringBefore("\n    private fun ensureNotificationChannels")
        assertTrue(body.contains("shouldLaunchDirectActivity("))
        assertTrue(body.contains("fgs_launch_suppressed"))
        assertTrue(
            "non-incoming cellular calls keep their existing direct launch",
            body.contains("!isIncoming ||")
        )
        assertFalse(
            "the old ad-hoc locked+canFsi suppression must be gone",
            body.contains("!locked || !canFsi")
        )
    }

    @Test
    fun sipNotificationAnswerDeclineHangup_areBroadcastsWithPerCallUri() {
        val source = mainSource("service/SipForegroundService.kt")
        val answer = source.substringAfter("val answerIntent").substringBefore("val declineIntent")
        assertTrue("SIP answer must be a broadcast PendingIntent", answer.contains("PendingIntent.getBroadcast("))
        assertTrue("SIP answer must carry ACTION_ANSWER", answer.contains("ACTION_ANSWER"))
        assertTrue("SIP answer must carry the per-call SIP data URI", answer.contains("sipActionUri(call.callId)"))
        assertFalse("SIP answer must not open the activity directly", answer.contains("InCallActivity"))
        val decline = source.substringAfter("val declineIntent").substringBefore("if (Build.VERSION.SDK_INT")
        assertTrue("SIP decline must carry the per-call SIP data URI", decline.contains("sipActionUri(call.callId)"))
        val hangup = source.substringAfter("val hangupIntent").substringBefore("val service = activeInstance")
        assertTrue("SIP hangup must carry the per-call SIP data URI", hangup.contains("sipActionUri(call.callId)"))
    }

    private fun decisionFor(
        sdkInt: Int,
        raw: Boolean,
        isKeyguardLocked: Boolean
    ): IncomingPresentation =
        incomingPresentation(
            canFsi = shouldSetFullScreenIntent(sdkInt, raw),
            isKeyguardLocked = isKeyguardLocked
        )
}
