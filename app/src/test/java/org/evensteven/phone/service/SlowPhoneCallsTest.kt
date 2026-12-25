package org.evensteven.phone.service

import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.CaptionDirection
import org.evensteven.phone.model.CaptionKind
import org.evensteven.phone.model.CaptionSegment
import org.evensteven.phone.model.CaptionSpeed
import org.evensteven.phone.model.ClosedTranscript
import org.evensteven.phone.model.ConferenceLeg
import org.evensteven.phone.model.LocalHoldState
import org.evensteven.phone.model.NearCaptions
import org.evensteven.phone.model.SlowPhoneCaptions
import org.evensteven.phone.model.TranscriptMeta
import org.evensteven.phone.model.UnifiedCallInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #834: which call is captioned how on a slow phone. */
class SlowPhoneCallsTest {

    private var choice = SlowPhoneCaptions.ASK
    private val calls = SlowPhoneCalls({ choice })

    private fun shown(callKey: String) = calls.plans.value[callKey]

    @Test
    fun `before an answer the question is asked`() {
        calls.begin("a", CaptionSpeed.SLOW)
        assertEquals(NearCaptions.NONE, calls.wanted("a")?.near)
        assertTrue(shown("a")!!.ask)
    }

    @Test
    fun `falling behind asks, and the answer counts for the same call`() {
        calls.begin("a", CaptionSpeed.UNKNOWN)
        assertEquals(NearCaptions.LIVE, shown("a")?.near)
        calls.onFellBehind("a")
        assertTrue(shown("a")!!.ask)
        assertEquals(NearCaptions.NONE, calls.wanted("a")?.near)
        choice = SlowPhoneCaptions.OTHER_PERSON_ONLY
        calls.onChoiceChanged()
        assertEquals(NearCaptions.NONE, calls.wanted("a")?.near)
        assertFalse(shown("a")!!.ask)
    }

    @Test
    fun `late signals of an ended call bring nothing back`() {
        calls.begin("a", CaptionSpeed.SLOW)
        calls.end("a")
        calls.onFellBehind("a")
        assertNull(shown("a"))
        assertNull(calls.wanted("a"))
    }

    @Test
    fun `falling behind counts once per call and only for that call`() {
        calls.begin("a", CaptionSpeed.FAST)
        calls.begin("b", CaptionSpeed.FAST)
        assertTrue(calls.onFellBehind("a"))
        assertFalse(calls.onFellBehind("a"))
        assertFalse(calls.onFellBehind("gone"))
        assertEquals(NearCaptions.LIVE, shown("b")?.near)
    }

    @Test
    fun `only a long enough call with both sides live shows that the phone keeps up`() {
        fun call(near: Int, far: Int, engine: String = "MOONSHINE") = ClosedTranscript(
            segments = (List(near) { CaptionDirection.NEAR } + List(far) { CaptionDirection.FAR })
                .mapIndexed { i, side -> CaptionSegment(i.toLong(), side, CaptionKind.FINAL, "word", i * 1_000L) },
            meta = TranscriptMeta(actual = engine),
        )
        val enough = SlowPhoneCalls.KEPT_UP_MIN_CAPTIONS
        assertTrue(SlowPhoneCalls.showsKeptUp(call(enough, enough)))
        assertFalse(SlowPhoneCalls.showsKeptUp(call(enough - 1, enough)))
        assertFalse(SlowPhoneCalls.showsKeptUp(call(enough, 0)))
        assertFalse(SlowPhoneCalls.showsKeptUp(call(enough, enough, engine = "MLKIT_BASIC")))
        assertFalse(SlowPhoneCalls.showsKeptUp(null))

        calls.begin("a", CaptionSpeed.UNKNOWN)
        assertTrue(calls.bothLive("a"))
        calls.onFellBehind("a")
        assertFalse(calls.bothLive("a"))
        assertFalse(calls.bothLive("gone"))
    }

    @Test
    fun `a resume from one side does not end the hold of the other`() {
        val call = call(CallPhase.ON_HOLD)
        assertTrue(SlowPhoneCalls.paused(false, call.copy(localHold = LocalHoldState.HELD)))
        assertTrue(SlowPhoneCalls.paused(false, call.copy(remoteHold = true)))
        assertTrue(SlowPhoneCalls.paused(true, call.copy(phase = CallPhase.ACTIVE)))
        assertFalse(SlowPhoneCalls.paused(false, call.copy(phase = CallPhase.ACTIVE)))
    }

    @Test
    fun `captions never start in a conference`() {
        val call = call(CallPhase.ACTIVE)
        assertTrue(SlowPhoneCalls.mayStart("a", call))
        assertTrue(SlowPhoneCalls.mayStart("a", null))
        val conference = call.copy(isConference = true, conferenceLegs = listOf(ConferenceLeg("b")))
        assertFalse(SlowPhoneCalls.mayStart("a", conference))
        assertFalse(SlowPhoneCalls.mayStart("b", conference))
        assertTrue("another call that rings", SlowPhoneCalls.mayStart("c", conference))
    }

    private fun call(phase: CallPhase) = UnifiedCallInfo(
        callId = "a",
        transportType = CallTransportType.SIP,
        lineId = null,
        lineLabel = "",
        remoteNumber = "",
        remoteName = "",
        isIncoming = false,
        phase = phase,
    )
}
