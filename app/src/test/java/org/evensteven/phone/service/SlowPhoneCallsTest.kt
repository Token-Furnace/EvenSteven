package org.evensteven.phone.service

import java.util.concurrent.CopyOnWriteArrayList
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.CaptionDirection
import org.evensteven.phone.model.CaptionKind
import org.evensteven.phone.model.CaptionSegment
import org.evensteven.phone.model.CaptionSpeed
import org.evensteven.phone.model.ClosedTranscript
import org.evensteven.phone.model.ConferenceLeg
import org.evensteven.phone.model.LocalHoldState
import org.evensteven.phone.model.SideCaptions
import org.evensteven.phone.model.SlowPhoneCaptions
import org.evensteven.phone.model.TranscriptMeta
import org.evensteven.phone.model.UnifiedCallInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** #834: which call saves the own side, what the call screen may promise, and who deletes the audio. */
class SlowPhoneCallsTest {

    private class Saved(val callKey: String) : NearAudioWriter {
        var discarded = false
        val rows = mutableListOf<Long>()
        override fun append(tMs: Long, samples: ShortArray) = Unit
        override fun bind(callRowId: Long) = Unit
        override fun commit(callRowId: Long) {
            rows += callRowId
        }
        override fun discard() {
            discarded = true
        }
    }

    private var choice = SlowPhoneCaptions.ASK
    private val opened = CopyOnWriteArrayList<Saved>()
    private val calls = SlowPhoneCalls({ choice }, { key, _ -> Saved(key).also { opened += it } })

    private fun shown(callKey: String) = calls.plans.value[callKey]

    @Test
    fun `before an answer nothing is opened and the question is asked`() {
        calls.begin("a", CaptionSpeed.SLOW)
        assertEquals(SideCaptions.NONE, calls.wanted("a")?.near)
        assertTrue(shown("a")!!.ask)
        assertTrue(opened.isEmpty())
    }

    @Test
    fun `option 1 is only promised while audio is really being saved`() {
        choice = SlowPhoneCaptions.MY_SIDE_LATER
        calls.begin("a", CaptionSpeed.SLOW)
        assertEquals(SideCaptions.SAVE_FOR_LATER, calls.wanted("a")?.near)
        assertEquals(SideCaptions.NONE, shown("a")?.near)
        calls.onSaving("a", CaptionDirection.NEAR, true)
        assertEquals(SideCaptions.SAVE_FOR_LATER, shown("a")?.near)
        calls.onSaving("a", CaptionDirection.NEAR, false)
        assertEquals(SideCaptions.NONE, shown("a")?.near)
    }

    @Test
    fun `theirs later is only promised while the other side is really being saved`() {
        choice = SlowPhoneCaptions.THEIR_SIDE_LATER
        calls.begin("a", CaptionSpeed.SLOW)
        assertEquals(SideCaptions.SAVE_FOR_LATER, calls.wanted("a")?.far)
        assertEquals(SideCaptions.LIVE, calls.wanted("a")?.near)
        assertEquals(SideCaptions.NONE, shown("a")?.far)
        calls.onSaving("a", CaptionDirection.FAR, true)
        assertEquals(SideCaptions.SAVE_FOR_LATER, shown("a")?.far)
        // A late stop of the side saved before a switch changes nothing here.
        calls.onSaving("a", CaptionDirection.NEAR, false)
        assertEquals(SideCaptions.SAVE_FOR_LATER, shown("a")?.far)
        calls.onSaving("a", CaptionDirection.FAR, false)
        assertEquals(SideCaptions.NONE, shown("a")?.far)
    }

    @Test
    fun `my side only is live without saving, and a switch of the saved side repromises`() {
        choice = SlowPhoneCaptions.MY_SIDE_ONLY
        calls.begin("a", CaptionSpeed.SLOW)
        assertEquals(SideCaptions.LIVE, shown("a")?.near)
        assertEquals(SideCaptions.NONE, shown("a")?.far)
        assertNull(shown("a")?.savedSide)
        choice = SlowPhoneCaptions.THEIR_SIDE_LATER
        calls.onChoiceChanged()
        assertEquals(SideCaptions.NONE, shown("a")?.far)
        calls.onSaving("a", CaptionDirection.FAR, true)
        assertEquals(SideCaptions.SAVE_FOR_LATER, shown("a")?.far)
        assertEquals(CaptionDirection.FAR, shown("a")?.savedSide)
    }

    @Test
    fun `falling behind asks, and the answer counts for the same call`() {
        calls.begin("a", CaptionSpeed.UNKNOWN)
        assertEquals(SideCaptions.LIVE, shown("a")?.near)
        calls.onFellBehind("a")
        assertTrue(shown("a")!!.ask)
        assertEquals(SideCaptions.NONE, calls.wanted("a")?.near)
        choice = SlowPhoneCaptions.MY_SIDE_LATER
        calls.onChoiceChanged()
        assertEquals(SideCaptions.SAVE_FOR_LATER, calls.wanted("a")?.near)
        assertFalse(shown("a")!!.ask)
    }

    @Test
    fun `deleting the saved audio stops saving until the user chooses again`() {
        choice = SlowPhoneCaptions.MY_SIDE_LATER
        calls.begin("a", CaptionSpeed.SLOW)
        calls.onSaving("a", CaptionDirection.NEAR, true)
        calls.stopSaving()
        assertEquals(SideCaptions.NONE, calls.wanted("a")?.near)
        assertEquals(SideCaptions.NONE, shown("a")?.near)
        calls.onChoiceChanged()
        assertEquals(SideCaptions.SAVE_FOR_LATER, calls.wanted("a")?.near)
        assertEquals("not promised before it is saved again", SideCaptions.NONE, shown("a")?.near)
    }

    @Test
    fun `each call row gets the audio of its own call, once`() {
        val a = calls.begin("a", CaptionSpeed.SLOW)
        val b = calls.begin("b", CaptionSpeed.SLOW)
        assertTrue(a.startSaving() && b.startSaving())
        calls.end("a")
        assertNull(shown("a"))
        assertSame(a, calls.takeAudio("a"))
        assertNull(calls.takeAudio("a"))
        a.commit(7)
        assertEquals(listOf(7L), opened.single { it.callKey == "a" }.rows)
        assertTrue(opened.single { it.callKey == "b" }.rows.isEmpty())
    }

    @Test
    fun `audio without a call row is deleted, claimed and newer audio is not`() {
        calls.begin("a", CaptionSpeed.SLOW).startSaving()
        calls.begin("b", CaptionSpeed.SLOW).startSaving()
        val unclaimed = calls.unclaimedAudio()
        calls.takeAudio("a")
        calls.begin("c", CaptionSpeed.SLOW).startSaving()
        calls.discardUnclaimed(unclaimed)
        assertEquals(listOf("b"), opened.filter { it.discarded }.map { it.callKey })
    }

    @Test
    fun `late signals of an ended call bring nothing back`() {
        calls.begin("a", CaptionSpeed.SLOW)
        calls.end("a")
        calls.onSaving("a", CaptionDirection.NEAR, true)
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
        assertEquals(SideCaptions.LIVE, shown("b")?.near)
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
    fun `captions, and with them saving, never start in a conference`() {
        val call = call(CallPhase.ACTIVE)
        assertTrue(SlowPhoneCalls.mayStart("a", call))
        assertTrue(SlowPhoneCalls.mayStart("a", null))
        val conference = call.copy(isConference = true, conferenceLegs = listOf(ConferenceLeg("b")))
        assertFalse(SlowPhoneCalls.mayStart("a", conference))
        assertFalse(SlowPhoneCalls.mayStart("b", conference))
        assertTrue("another call that rings", SlowPhoneCalls.mayStart("c", conference))
        // Whichever side the choice would save, a conference leg may not start.
        for (choice in SlowPhoneCaptions.entries) {
            assertFalse(
                "$choice",
                SlowPhoneCalls.mayStart("b", conference),
            )
        }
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
