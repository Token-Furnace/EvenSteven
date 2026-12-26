package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #827 GAP 1 - target file: app/src/test/java/org/evensteven/phone/service/
 * IncomingRingWaitingToneWiringTest.kt (new; sits beside IncomingRingWiringTest.kt).
 *
 * The acceptance audit gap: nothing asserts that
 * IncomingRingController.startWaitingTone() actually plays
 * ToneGenerator TONE_SUP_CALL_WAITING end-to-end in the #827 scenario (active SIP
 * call + ringing SIM call -> arbiter decides WAIT -> controller plays the
 * call-waiting tone). RingArbiterTest (app/src/test/java/org/evensteven/phone/ring/
 * RingArbiterTest.kt) pins the arbiter decision and ui/src/test/java/org/evensteven/
 * phone/ui/ring/RingSettingsTest.kt pins RingPolicy.playsCallWaitingTone; the
 * controller wiring between them is only source-order pinned in
 * IncomingRingWiringTest.kt, never the tone itself.
 *
 * Host JVM: no Robolectric in this repo, and android.jar stubs throw on call
 * (SDK android-35 android/media/ToneGenerator.<init> bytecode: throw
 * RuntimeException("Stub!")), so ToneGenerator cannot be constructed on the host
 * and startWaitingTone() cannot be executed end-to-end here. The minimal repo-style
 * test is therefore a source pin of the exact tone wiring (precedent:
 * IncomingRingWiringTest.kt, CrossTransportCoordinatorOrderingTest.kt). UNVERIFIED:
 * whether AGP's mockable android.jar throws on constructors as well; either way the
 * constructor is inside runCatching and returns false, so a behavioural host test
 * would pin only the failure path.
 */
class IncomingRingWaitingToneWiringTest {

    private val controller: String = listOf(
        File("src/main/java/org/evensteven/phone/service/IncomingRingController.kt"),
        File("app/src/main/java/org/evensteven/phone/service/IncomingRingController.kt")
    ).first { it.exists() }.readText()

    private fun section(start: String, end: String): String =
        controller.substringAfter(start).substringBefore(end)

    // -- the call-waiting branch of startLocked, in order --------------------

    @Test
    fun theWaitingToneIsStartedOnlyForACallWaitingDecisionAfterThePlatformRingCheck() {
        val start = section("private fun startLocked(sound: RingSound, rungByAndroid: Boolean) {", "private fun alertLocked(")
        // The platform-ring owner is decided first: a call left to Android never
        // gets our waiting tone (Telecom rings it itself).
        val platform = start.substringBefore("if (sound.callWaiting) {")
        assertTrue("rungByAndroid early return must precede the waiting-tone branch", platform.contains("if (rungByAndroid) {"))
        assertTrue(platform.contains("return"))
        val waiting = start.substringAfter("if (sound.callWaiting) {").substringBefore("\n        }")
        // Policy gate first, tone second: a silent/vibrate-only line short-circuits
        // before any ToneGenerator is constructed (RingSettingsTest pins the policy).
        assertTrue(
            "playsCallWaitingTone must gate the tone constructor",
            waiting.contains("RingPolicy.playsCallWaitingTone(settings) && startWaitingTone()")
        )
        assertTrue(
            "the branch must report tone_started",
            waiting.contains("tone_started=" + '$' + "started")
        )
    }

    @Test
    fun ownerIsWaitingTracksTheDecisionSoWaitingToFullRestartsTheAlert() {
        val startLocked = section("private fun startLocked(sound: RingSound, rungByAndroid: Boolean) {", "private fun alertLocked(")
        assertTrue("ownerIsWaiting must follow sound.callWaiting", startLocked.contains("ownerIsWaiting = sound.callWaiting"))
        val sync = section("fun sync() {", "\n    }")
        assertTrue(
            "a WAIT->FULL change must stop before start (unchanged covers callWaiting)",
            sync.contains("ownerIsWaiting == (sound?.callWaiting ?: false)")
        )
        assertTrue(
            "startLocked must receive the platform decision",
            sync.contains("startLocked(sound, decision.rungByAndroid(sound.call, ::leftToPlatform))")
        )
    }

    // -- startWaitingTone itself ---------------------------------------------

    @Test
    fun startWaitingToneConstructsTheVoiceCallGeneratorAndPlaysTheSupervisoryWaitingTone() {
        val tone = section("private fun startWaitingTone(): Boolean = runCatching {", "\n    }")
        assertTrue(
            "generator must stream STREAM_VOICE_CALL at WAITING_TONE_VOLUME",
            tone.contains("val generator = ToneGenerator(AudioManager.STREAM_VOICE_CALL, WAITING_TONE_VOLUME)")
        )
        assertTrue(
            "the held generator must be the field before startTone, so stopLocked can release it",
            tone.indexOf("waitingTone = generator") < tone.indexOf("generator.startTone(")
        )
        assertTrue(
            "the supervisory call-waiting tone constant must be played",
            tone.contains("generator.startTone(ToneGenerator.TONE_SUP_CALL_WAITING)")
        )
        val failure = section("private fun startWaitingTone(): Boolean = runCatching {", "private fun playTone(")
        assertTrue("a refused generator must report false, never throw", failure.contains(".getOrElse {"))
        assertTrue(failure.contains("ring_waiting_tone_failed category="))
        assertFalse("no release inside startWaitingTone", failure.contains("generator.release()"))
    }

    @Test
    fun theWaitingToneVolumeIsSixtyUnderTheLiveCallsVoice() {
        val companion = section("companion object {", "\n    }")
        assertTrue(companion.contains("private const val WAITING_TONE_VOLUME = 60"))
    }

    // -- release pairing in stopLocked ---------------------------------------

    @Test
    fun stopLockedReleasesTheWaitingToneOffTheMainThreadBeforeDroppingIt() {
        val stop = section("private fun stopLocked() {", "\n    }")
        assertTrue(
            "release must run on the cached pool so a slow release cannot block the next tone",
            stop.contains("waitingTone?.let { tone -> toneReleases.execute { runCatching { tone.release() } } }")
        )
        assertTrue(
            "the field must clear after the release is queued",
            stop.indexOf("waitingTone = null") > stop.indexOf("toneReleases.execute")
        )
        assertTrue("ownerIsWaiting must clear with the owner", stop.contains("ownerIsWaiting = false"))
    }
}
