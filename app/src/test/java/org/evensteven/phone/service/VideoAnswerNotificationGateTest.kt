package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #1262/#750 Part B (Steve rule: the button should not exist): the
 * incoming-call notification's Answer-with-video action is absent when the
 * line cannot do video — video permission pinned off at INVITE, the account
 * persisted videoEnabled=false after a refused video invite (#1312
 * split-source-of-truth), or the line pinned audio-only — and present for a
 * capable line with an incoming video offer. The service needs an Android
 * runtime to build the notification, so the gate wiring is pinned from source
 * (precedent: FullScreenIntentCompatTest and VideoAccountSwitchTest); the
 * action itself is absent exactly when the gated [answerVideoIntent] is null
 * and every addAction site skips it.
 */
class VideoAnswerNotificationGateTest {

    private fun source(): String = listOf(
        File("src/main/java/org/evensteven/phone/service/SipForegroundService.kt"),
        File("app/src/main/java/org/evensteven/phone/service/SipForegroundService.kt")
    ).first { it.exists() }.readText()

    @Test
    fun videoOffOrAudioOnlyPinned_makesAnswerVideoIntentNull() {
        val source = source()
        assertTrue(
            "gate reads the INVITE-pinned video permission, the live account read and the audio-only verdict",
            source.contains("call.videoEnabled && accountVideoLive &&")
        )
        assertTrue(
            "the persisted refusal (account videoEnabled=false) still hides the video answer action",
            source.contains("(call.pinnedAudioOnlyProvider ?: domainAudioOnly) != true")
        )
        assertTrue(
            "the live account read defaults on when the account is missing",
            source.contains(".let { EvenStevenApp.instance.sipAccountRepository.getAccount(it) }?.videoEnabled ?: true")
        )
        assertTrue(
            "a null pin keeps the live domain read for legacy and account-only lines",
            source.contains("SipCallTransitions::isAudioOnlyProviderDomain")
        )
        assertTrue(
            "the video answer intent is null unless the line can do video",
            source.contains("if (lineCanDoVideo) {")
        )
        assertTrue(
            "no incoming video offer means no video answer action either",
            source.contains("val answerVideoIntent = if (call.incomingVideoOffer) {")
        )
        assertTrue(
            "an incapable line still yields a null intent inside the offer branch",
            source.contains("} else {\n                    null\n                }")
        )
    }

    @Test
    fun everyAddActionSiteSkipsTheGatedIntent() {
        val source = source()
        val callStyle = source.substringAfter("CallStyle.forIncomingCall")
        assertTrue(
            "CallStyle notification adds the video answer action only through the gated intent",
            callStyle.contains("answerVideoIntent?.let {")
        )
        val fallback = source.substringAfter("fallback = NotificationCompat.Builder")
        assertTrue(
            "fallback notification adds the video answer action only through the gated intent",
            fallback.contains("answerVideoIntent?.let {")
        )
        assertTrue(
            "fallback keeps the offer condition around the gated action",
            fallback.contains("if (call.incomingVideoOffer) {")
        )
    }

    @Test
    fun capableLineStillCarriesTheVideoAnswerAction() {
        val source = source()
        assertTrue(
            "the video answer action uses the answer-with-video string and broadcast action",
            source.contains("context.getString(R.string.answer_with_video)")
        )
        assertTrue(
            "the action keeps per-call data URI and request code 4",
            source.contains("ACTION_ANSWER_WITH_VIDEO")
        )
        val videoIntent = source.substringAfter("val answerVideoIntent").substringBefore("val caller")
        assertTrue("the capable video answer intent keeps the per-call data URI", videoIntent.contains("Uri.parse(sipActionUri(call.callId))"))
        assertTrue("the capable video answer intent uses broadcast request code 4", videoIntent.contains("\n                        4,"))
        assertTrue(
            "the live account read feeds the same gate for a switch back on",
            source.contains("val accountVideoLive = (call.lineId as? CallLineId.Sip)?.accountId")
        )
    }
}
