package org.evensteven.phone.service

import org.evensteven.phone.ui.seam.shouldShowFsiExplainer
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
    fun shouldLaunchDirectActivity_notificationsDenied_fallbackRegardlessOfFsi() {
        for (canFsi in listOf(false, true)) {
            assertTrue(
                "notificationsDenied=true canFsi=$canFsi",
                shouldLaunchDirectActivity(
                    isIncoming = true,
                    canFsi = canFsi,
                    isLocked = true,
                    isScreenOff = true,
                    notificationsDenied = true
                )
            )
        }

        // With notifications available, the existing FSI/visibility decision is unchanged.
        assertTrue(shouldLaunchDirectActivity(true, true, isLocked = true, isScreenOff = true))
        assertFalse(shouldLaunchDirectActivity(true, false, isLocked = true, isScreenOff = true))
        assertTrue(shouldLaunchDirectActivity(true, false, isLocked = false, isScreenOff = false))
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

    @Test
    fun sipNotificationAnswerWithVideo_areBroadcastsWithPerCallUriWhenOfferPresent() {
        val source = mainSource("service/SipForegroundService.kt")
        // Verify answerVideoIntent is conditionally created based on incomingVideoOffer.
        // Slice from the declaration, not after the condition: substringAfter the
        // full "val answerVideoIntent = if (call.incomingVideoOffer)" marker would
        // drop the condition text itself, making the assert below unsatisfiable.
        val answerVideoSection = source.substringAfter("val answerVideoIntent").substringBefore("if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)")
        assertTrue("Video answer must be conditionally built on incomingVideoOffer", answerVideoSection.contains("if (call.incomingVideoOffer)"))
        assertTrue("Video answer must be a broadcast PendingIntent", answerVideoSection.contains("PendingIntent.getBroadcast("))
        // Verify it uses request code 4 (avoids collision with answer=1, decline=2)
        assertTrue("Video answer must use request code 4", answerVideoSection.contains("4,"))
        // Verify it uses ACTION_ANSWER_WITH_VIDEO and per-call URI
        assertTrue("Video answer must use ACTION_ANSWER_WITH_VIDEO", answerVideoSection.contains("ACTION_ANSWER_WITH_VIDEO"))
        assertTrue("Video answer must carry the per-call SIP data URI", answerVideoSection.contains("sipActionUri(call.callId)"))
    }

    @Test
    fun sipNotification_addActionVideoAnswerOnApi31PlusWhenOfferPresent() {
        val source = mainSource("service/SipForegroundService.kt")
        // Verify CallStyle notification adds video action when offer present
        val callStyleSection = source.substringAfter(".setStyle(Notification.CallStyle.forIncomingCall").substringBefore("if (runCatching { nm.notify(CALL_NOTIFICATION_ID, notif) })")
        assertTrue("API31+ CallStyle notification must add video answer action when offer present", 
            callStyleSection.contains("answerVideoIntent?.let"))
        assertTrue("Video answer action on CallStyle must use addAction",
            callStyleSection.contains("addAction("))
        assertTrue("Video answer action must use answer_with_video string",
            callStyleSection.contains("R.string.answer_with_video"))
    }

    @Test
    fun sipNotification_addActionVideoAnswerOnFallbackWhenOfferPresent() {
        val source = mainSource("service/SipForegroundService.kt")
        val fallbackSection = source.substringAfter("val fallback = NotificationCompat.Builder").substringBefore("if (runCatching { nm.notify(CALL_NOTIFICATION_ID, fallback) })")
        assertTrue("Fallback notification must add video answer action when offer present",
            fallbackSection.contains("call.incomingVideoOffer"))
        assertTrue("Fallback video action must use answer_with_video string",
            fallbackSection.contains("R.string.answer_with_video"))
    }

    @Test
    fun sipActionReceiver_handlesAnswerWithVideo() {
        val source = mainSource("service/CallActionReceiver.kt")
        // Verify ACTION_ANSWER_WITH_VIDEO constant is defined
        assertTrue("CallActionReceiver must define ACTION_ANSWER_WITH_VIDEO",
            source.contains("ACTION_ANSWER_WITH_VIDEO"))
        // Verify the receiver handles ACTION_ANSWER_WITH_VIDEO and calls answerCurrentOrById with withVideo=true
        val whenBlock = source.substringAfter("when (intent.action)").substringBefore("}", source.substringAfter("when (intent.action)"))
        assertTrue("Receiver must handle ACTION_ANSWER_WITH_VIDEO in onReceive",
            whenBlock.contains("ACTION_ANSWER_WITH_VIDEO"))
        assertTrue("ACTION_ANSWER_WITH_VIDEO must call answerCurrentOrById with withVideo=true",
            whenBlock.contains("withVideo = true"))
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
