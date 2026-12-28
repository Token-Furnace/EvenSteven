package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1569: "Answer" in the notification must open the call screen. The service needs an Android
 * runtime to build the notification, so the wiring is pinned from source (precedent:
 * VideoAnswerNotificationGateTest).
 */
class AnswerOpensCallScreenTest {

    private fun source(path: String): String = listOf(File("src/main/java/$path"), File("app/src/main/java/$path"))
        .first { it.exists() }.readText()

    private val service = source("org/evensteven/phone/service/SipForegroundService.kt")
    private val incoming = service.substringAfter("fun showIncomingCallNotification").substringBefore("fun onAppVisible")
    private val helper = service.substringAfter("private fun answerPendingIntent(")
        .substringBefore("fun showIncomingCallNotification")

    @Test
    fun unlockedOpensTheScreen_lockedAnswersWithoutThePin() {
        assertTrue(answerOpensCallScreen(isKeyguardLocked = false))
        assertFalse(answerOpensCallScreen(isKeyguardLocked = true))
    }

    @Test
    fun bothAnswerButtonsFollowTheRule() {
        assertTrue(incoming.contains("val answerOpensScreen = answerOpensCallScreen(isKeyguardLocked)"))
        assertTrue(incoming.contains("context, 1, CallActionReceiver.ACTION_ANSWER, call.callId, answerOpensScreen"))
        assertTrue(
            incoming.contains("context, 4, CallActionReceiver.ACTION_ANSWER_WITH_VIDEO, call.callId, answerOpensScreen")
        )
        assertEquals("only Decline is always a broadcast", 1, incoming.split("PendingIntent.getBroadcast(").size - 1)
    }

    @Test
    fun theScreenIsOpenedByTheButtonItself() {
        val target = helper.substringAfter("val intent = if (opensCallScreen) {").substringBefore("intent.action =")
        assertTrue(target.substringBefore("} else {").contains("Intent(context, InCallActivity::class.java)"))
        assertTrue(target.substringAfter("} else {").contains("Intent(context, CallActionReceiver::class.java)"))
        val pending = helper.substringAfter("return if (opensCallScreen) {")
        assertTrue(pending.substringBefore("} else {").contains("PendingIntent.getActivity(context, requestCode, intent, flags)"))
        assertTrue(pending.substringAfter("} else {").contains("PendingIntent.getBroadcast(context, requestCode, intent, flags)"))
        assertTrue("one identity per call", helper.contains("intent.data = Uri.parse(sipActionUri(callId))"))
        assertTrue(helper.contains("putExtra(CallActionReceiver.EXTRA_CALL_ID, callId)"))
    }

    @Test
    fun theCallScreenAnswersOnAFreshStartAndWhenItIsAlreadyOpen() {
        val screen = source("org/evensteven/phone/ui/incall/InCallActivity.kt")
        assertTrue(screen.contains("if (savedInstanceState == null) handleActionIntent(intent)"))
        assertTrue(screen.substringAfter("override fun onNewIntent").substringBefore("override fun")
            .contains("handleActionIntent(intent)"))
        val handler = screen.substringAfter("private fun handleActionIntent").substringBefore("private fun configureLockScreenFlags")
        assertTrue(handler.contains("CallActionReceiver.ACTION_ANSWER ->"))
        assertTrue(handler.contains("answerCurrentOrById(callId, transport)"))
        assertTrue(handler.contains("answerCurrentOrById(callId, transport, withVideo = true)"))
    }

    // #3: Android accepts a CallStyle notice only with a full-screen request, also when the user
    // has switched full-screen access off; the plain notice gets stacked and hides Answer.
    @Test
    fun aRingingCallAsksForFullScreenAlsoWithoutAccess_aSilencedOneNever() {
        assertTrue(incoming.contains("val requestFullScreen = !call.ringsQuietly\n"))
        assertEquals(
            "both the call-style and the plain notice",
            2,
            incoming.split("if (requestFullScreen) setFullScreenIntent(fullScreenIntent, true)").size - 1
        )
    }
}
