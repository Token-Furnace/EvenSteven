package org.evensteven.phone.ring

import org.evensteven.phone.ui.ring.LineOccupancy
import org.evensteven.phone.ui.ring.RingTransport
import org.evensteven.phone.ui.ring.LineOccupancy.ENGAGED
import org.evensteven.phone.ui.ring.LineOccupancy.FREE
import org.evensteven.phone.ui.ring.LineOccupancy.PARKED
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #844: who is heard, and how, for every mix of ringing, live and held SIM and SIP calls. */
class RingArbiterTest {
    private enum class S { NONE, RINGING, TALKING, HELD }

    private var arbiter = RingArbiter()
    private val levels = mutableMapOf<String, Int>()
    private var audio = PhoneAudio()
    private val screened = mutableSetOf<String>()

    private fun call(owner: String, state: S) = RingCall(
        owner = owner,
        transport = if (owner.startsWith("sim")) RingTransport.CELLULAR else RingTransport.SIP,
        accountKey = owner,
        lineLabel = owner,
        ringing = state == S.RINGING,
        occupancy = when (state) {
            S.TALKING -> ENGAGED
            S.HELD -> PARKED
            S.NONE, S.RINGING -> FREE
        },
        screenedSilent = owner in screened,
    )

    /** What is heard: "FULL sim1", "WAIT sim1" or null. */
    private fun heard(vararg calls: Pair<String, S>): String? =
        arbiter.decide(calls.filter { it.second != S.NONE }.map { call(it.first, it.second) }, audio) { it, _ ->
            levels[it.owner] ?: 2
        }.sound?.let { (if (it.callWaiting) "WAIT " else "FULL ") + it.call.owner }

    // ---- the sequences found in review of #921

    @Test
    fun aHeldSipCallThatHangsUpNeverStartsTheFullRingWhileTheUserTalksOnTheOther() {
        assertEquals("WAIT sim1", heard("sip1" to S.HELD, "sip2" to S.TALKING, "sim1" to S.RINGING))
        // sip1 hangs up; sip2 is promoted, and is seen in both places for a moment.
        assertEquals("WAIT sim1", heard("sip2" to S.TALKING, "sip2" to S.TALKING, "sim1" to S.RINGING))
        assertEquals("WAIT sim1", heard("sip2" to S.TALKING, "sim1" to S.RINGING))
    }

    @Test
    fun decliningTheSimCallLetsTheSipCallRing() {
        assertEquals("FULL sip1", heard("sip1" to S.RINGING))
        assertEquals("FULL sim1", heard("sip1" to S.RINGING, "sim1" to S.RINGING))
        arbiter.declined("sim1")
        // Telecom still reports the declined call as ringing.
        assertEquals("FULL sip1", heard("sip1" to S.RINGING, "sim1" to S.RINGING))
        assertEquals("FULL sip1", heard("sip1" to S.RINGING))
    }

    @Test
    fun aSipCallOnlyWaitsWhileTheUserTalksOnASimCall() {
        heard("sip1" to S.RINGING, "sim1" to S.RINGING)
        arbiter.answered("sim1")
        assertEquals("WAIT sip1", heard("sip1" to S.RINGING, "sim1" to S.RINGING))
        assertEquals("WAIT sip1", heard("sip1" to S.RINGING, "sim1" to S.TALKING))
        assertEquals("WAIT sim2", heard("sip1" to S.RINGING, "sim1" to S.TALKING, "sim2" to S.RINGING))
        assertEquals("WAIT sip1", heard("sip1" to S.RINGING, "sim1" to S.TALKING))
        assertEquals("FULL sip1", heard("sip1" to S.RINGING))
    }

    @Test
    fun anActiveSipCallParkedByTheArrivingSimCallKeepsItWaiting() {
        assertEquals("WAIT sim1", heard("sip1" to S.TALKING, "sim1" to S.RINGING))
        assertEquals("WAIT sim1", heard("sip1" to S.HELD, "sim1" to S.RINGING))
        assertEquals("FULL sim1", heard("sim1" to S.RINGING))
    }

    @Test
    fun aCallParkedBeforeTheRingBeganDoesNotHoldItBack() {
        assertNull(heard("sip1" to S.TALKING))
        assertNull(heard("sip1" to S.HELD))
        assertEquals("FULL sim1", heard("sip1" to S.HELD, "sim1" to S.RINGING))
    }

    // ---- answered, silenced, quiet lines

    @Test
    fun theUsersSilenceHoldsForEveryRingingCallButNotForALaterOne() {
        heard("sip1" to S.RINGING, "sim1" to S.RINGING)
        arbiter.silenceRinging()
        assertNull(heard("sip1" to S.RINGING, "sim1" to S.RINGING))
        assertNull(heard("sip1" to S.RINGING))
        assertEquals("FULL sim2", heard("sip1" to S.RINGING, "sim2" to S.RINGING))
    }

    @Test
    fun aSilencedCallStaysQuietWhenAnotherCallEnds() {
        heard("sip1" to S.TALKING, "sim1" to S.RINGING)
        arbiter.silenceRinging()
        assertNull(heard("sip1" to S.TALKING, "sim1" to S.RINGING))
        assertNull(heard("sim1" to S.RINGING))
    }

    @Test
    fun aCallThatDoesNotRingCannotBeAnsweredOrDeclinedHere() {
        heard("sim1" to S.TALKING)
        arbiter.declined("sim1")
        arbiter.answered("sip1")
        assertFalse(arbiter.isRinging("sip1"))
        assertEquals("WAIT sip1", heard("sim1" to S.TALKING, "sip1" to S.RINGING))
        assertTrue(arbiter.isRinging("sip1"))
        assertEquals("FULL sip1", heard("sip1" to S.RINGING))
    }

    @Test
    fun aWeakerAlertNeverTakesTheRingFromAStrongerOne() {
        listOf(2 to 1, 2 to 0, 1 to 0).forEach { (sip, sim) ->
            arbiter = RingArbiter()
            levels += mapOf("sip1" to sip, "sim1" to sim)
            assertEquals("FULL sip1", heard("sip1" to S.RINGING))
            assertEquals("FULL sip1", heard("sip1" to S.RINGING, "sim1" to S.RINGING))
            // Alone it is still the one to alert.
            assertEquals("FULL sim1", heard("sim1" to S.RINGING))
        }
        levels += mapOf("sip1" to 1, "sim1" to 1)
        assertEquals("FULL sip1", heard("sim1" to S.RINGING, "sip1" to S.RINGING))
    }

    // ---- calls of other apps

    private val otherAppsMode = PhoneAudio(CallAudioMode.COMMUNICATION)
    private val otherAppsVoice = PhoneAudio(CallAudioMode.COMMUNICATION, voiceStream = true)

    @Test
    fun aCallInAnotherAppTurnsTheRingIntoAWaitingTone() {
        audio = otherAppsMode
        assertEquals("WAIT sim1", heard("sim1" to S.RINGING))
        audio = PhoneAudio()
        assertEquals("FULL sim1", heard("sim1" to S.RINGING))
        // It begins while our call rings.
        audio = otherAppsMode
        assertEquals("WAIT sim1", heard("sim1" to S.RINGING))
    }

    @Test
    fun anotherAppsCallIsNoticedAlthoughTelecomShowsRinging() {
        audio = PhoneAudio(CallAudioMode.RINGING)
        assertEquals("FULL sim1", heard("sim1" to S.RINGING))
        audio = PhoneAudio(CallAudioMode.RINGING, voiceStream = true)
        assertEquals("WAIT sim1", heard("sim1" to S.RINGING))
    }

    @Test
    fun besideOurParkedCallOnlyAVoiceStreamShowsAnotherAppsCall() {
        audio = otherAppsMode
        assertEquals("FULL sim1", heard("sip1" to S.HELD, "sim1" to S.RINGING))
        audio = otherAppsVoice
        assertEquals("WAIT sim1", heard("sip1" to S.HELD, "sim1" to S.RINGING))
        // That call is over (VoiceStreamHold bridges its short gaps): nobody talks any more.
        audio = otherAppsMode
        assertEquals("FULL sim1", heard("sip1" to S.HELD, "sim1" to S.RINGING))
    }

    /** Emulator proof, row E2: the engine's hold beep plays for about 5 s as call audio. */
    @Test
    fun ourOwnHoldBeepHoldsTheRingBackOnlyWhileItPlays() {
        listOf(CallAudioMode.COMMUNICATION, CallAudioMode.RINGING).forEach { mode ->
            arbiter = RingArbiter()
            val hold = VoiceStreamHold()
            fun ring(live: Boolean, atMs: Long): String? {
                audio = PhoneAudio(mode, voiceStream = hold.talking(live, atMs))
                return heard("sip1" to S.HELD, "sim1" to S.RINGING)
            }
            audio = PhoneAudio(CallAudioMode.COMMUNICATION, voiceStream = hold.talking(live = true, nowMs = 0))
            assertNull(heard("sip1" to S.TALKING))
            assertNull(heard("sip1" to S.HELD))
            assertEquals("$mode", "WAIT sim1", ring(live = true, atMs = 1_000))
            assertEquals("$mode", "WAIT sim1", ring(live = true, atMs = 5_000))
            assertEquals("$mode", "WAIT sim1", ring(live = false, atMs = 6_500))
            assertEquals("$mode", "FULL sim1", ring(live = false, atMs = 7_000))
            assertEquals("$mode", "FULL sim1", ring(live = false, atMs = 7_500))
        }
    }

    /** The same beep when the app parked the SIP call for this ring: the user is still listening. */
    @Test
    fun theHoldBeepOfACallTheUserListensToDoesNotEndTheWaiting() {
        audio = otherAppsVoice
        assertEquals("WAIT sim1", heard("sip1" to S.TALKING, "sim1" to S.RINGING))
        assertEquals("WAIT sim1", heard("sip1" to S.HELD, "sim1" to S.RINGING))
        audio = otherAppsMode
        assertEquals("WAIT sim1", heard("sip1" to S.HELD, "sim1" to S.RINGING))
    }

    @Test
    fun aWaitingSipCallRingsWhenTheLiveOneEndsAlthoughTheEngineKeepsTheMode() {
        audio = otherAppsVoice
        assertEquals("WAIT sip2", heard("sip1" to S.TALKING, "sip2" to S.RINGING))
        audio = otherAppsMode
        assertEquals("FULL sip2", heard("sip2" to S.RINGING))
        assertEquals("FULL sip2", heard("sip2" to S.RINGING))
        // Once the engine let go of the mode, the next one is another app's.
        audio = PhoneAudio()
        assertEquals("FULL sip2", heard("sip2" to S.RINGING))
        audio = otherAppsMode
        assertEquals("WAIT sip2", heard("sip2" to S.RINGING))
    }

    @Test
    fun aSipCallThatArrivesBeforeTheEngineLetsGoOfTheModeRingsInFull() {
        audio = otherAppsMode
        assertNull(heard("sip1" to S.TALKING))
        assertNull(heard()) // sip1 is gone, the engine still has the mode.
        // The new call is the engine's reason to keep it: it never lets go while sip2 rings.
        repeat(3) { assertEquals("FULL sip2", heard("sip2" to S.RINGING)) }
        // Somebody talking in another app still counts.
        audio = otherAppsVoice
        assertEquals("WAIT sip2", heard("sip2" to S.RINGING))
        audio = otherAppsMode
        assertEquals("FULL sip2", heard("sip2" to S.RINGING))
    }

    @Test
    fun theModeOfAnEndedSipCallIsWatchedUntilTheEngineLetsGo() {
        fun awaits(vararg calls: Pair<String, S>) =
            arbiter.decide(calls.map { call(it.first, it.second) }, audio) { _, _ -> 2 }.awaitsSipRelease
        audio = otherAppsMode
        assertFalse(awaits()) // Another app's from the start.
        assertFalse(awaits("sip1" to S.TALKING))
        assertTrue(awaits())
        assertTrue(awaits())
        audio = PhoneAudio()
        assertFalse(awaits())
        // Much later: another app's call, not yet connected, so without a voice stream.
        audio = otherAppsMode
        assertFalse(awaits())
        assertEquals("WAIT sip2", heard("sip2" to S.RINGING))
        assertEquals("WAIT sip2", heard("sip2" to S.RINGING))
    }

    @Test
    fun aSimCallInBetweenDoesNotMakeTheEnginesModeAnotherApps() {
        listOf(S.RINGING to CallAudioMode.RINGING, S.TALKING to CallAudioMode.CELLULAR).forEach { (sim, mode) ->
            arbiter = RingArbiter()
            audio = otherAppsMode
            heard("sip1" to S.TALKING)
            assertEquals("FULL sip2", heard("sip2" to S.RINGING))
            audio = PhoneAudio(mode)
            heard("sip2" to S.RINGING, "sim1" to sim)
            audio = otherAppsMode
            assertEquals("$sim", "FULL sip2", heard("sip2" to S.RINGING))
        }
    }

    /** Emulator proof, rows D and factA2: MODE_IN_CALL while the SIM call still rings. */
    @Test
    fun aSimCallRingsInFullOnceTheSipCallBesideItEndsAlthoughTelecomShowsACall() {
        audio = otherAppsVoice
        assertEquals("WAIT sim1", heard("sip1" to S.TALKING, "sim1" to S.RINGING))
        audio = PhoneAudio(CallAudioMode.CELLULAR)
        assertEquals("WAIT sim1", heard("sip1" to S.HELD, "sim1" to S.RINGING))
        assertEquals("FULL sim1", heard("sim1" to S.RINGING))
        // The user takes it: Telecom's mode is the same, the answer tells the difference.
        arbiter.answered("sim1")
        assertEquals("WAIT sim2", heard("sim1" to S.RINGING, "sim2" to S.RINGING))
    }

    @Test
    fun aGapInAnotherAppsVoiceDoesNotEndItsCallButSilenceDoes() {
        val hold = VoiceStreamHold()
        fun ring(live: Boolean, atMs: Long): String? {
            audio = PhoneAudio(CallAudioMode.RINGING, voiceStream = hold.talking(live, atMs))
            return heard("sim1" to S.RINGING)
        }
        assertEquals("WAIT sim1", ring(live = true, atMs = 10_000))
        assertEquals("WAIT sim1", ring(live = false, atMs = 10_500))
        assertEquals("WAIT sim1", ring(live = false, atMs = 11_500))
        assertEquals("WAIT sim1", ring(live = true, atMs = 11_900))
        assertEquals("WAIT sim1", ring(live = false, atMs = 13_899))
        assertEquals("FULL sim1", ring(live = false, atMs = 13_900))
        assertFalse(VoiceStreamHold().talking(live = false, nowMs = 0))
    }

    /** Emulator proof, rows 5 and 6: the engine's tone after a call is no other call. */
    @Test
    fun aSignalToneIsOursOnlyShortlyAfterAnAnsweredSipCallEnded() {
        fun call(owner: String, occupancy: LineOccupancy, transport: RingTransport = RingTransport.SIP) =
            RingCall(owner, transport, owner, owner, ringing = occupancy == LineOccupancy.FREE, occupancy = occupancy)
        val sim = call("sim1", LineOccupancy.FREE, RingTransport.CELLULAR)
        val live = call("sip1", LineOccupancy.ENGAGED)
        val parked = call("sip1", LineOccupancy.PARKED)

        val tone = EngineEndTone()
        assertFalse(tone.mayPlay(listOf(live), 0))
        assertFalse(tone.mayPlay(listOf(parked, sim), 1_000))
        assertTrue(tone.mayPlay(listOf(sim), 9_000))
        assertTrue(tone.mayPlay(listOf(sim), 10_999))
        assertFalse(tone.mayPlay(listOf(sim), 11_000))

        // One of two calls ends while the other goes on.
        val two = EngineEndTone()
        assertFalse(two.mayPlay(listOf(live, call("sip2", LineOccupancy.PARKED)), 0))
        assertTrue(two.mayPlay(listOf(call("sip2", LineOccupancy.PARKED)), 100))

        // A caller who gives up and a SIM call that ends leave no such tone.
        val other = EngineEndTone()
        assertFalse(other.mayPlay(listOf(call("sip1", LineOccupancy.FREE)), 0))
        assertFalse(other.mayPlay(listOf(call("sim2", LineOccupancy.ENGAGED, RingTransport.CELLULAR)), 100))
        assertFalse(other.mayPlay(emptyList(), 200))
    }

    /** A SIM call during a WhatsApp call, with our SIP call parked before or by it. */
    @Test
    fun anotherAppsCallBesideOurParkedSipCallNeverGetsTheFullRing() {
        listOf(CallAudioMode.RINGING, CallAudioMode.COMMUNICATION, CallAudioMode.CELLULAR, CallAudioMode.NONE)
            .forEach { mode ->
                arbiter = RingArbiter()
                audio = otherAppsVoice
                assertNull(heard("sip1" to S.HELD))
                audio = PhoneAudio(mode, voiceStream = true)
                assertEquals("$mode", "WAIT sim1", heard("sip1" to S.HELD, "sim1" to S.RINGING))
                // The parked call hangs up, the other app talks on.
                audio = PhoneAudio(mode, voiceStream = true)
                assertEquals("$mode", "WAIT sim1", heard("sim1" to S.RINGING))
            }
    }

    @Test
    fun androidsRingerIsKeptQuietForSilencedAndScreenedCallsUntilTheyAreAnswered() {
        fun unanswered() = arbiter.decide(listOf(call("sim1", S.RINGING))) { _, _ -> 2 }.unanswered.map { it.owner }
        assertEquals(listOf("sim1"), unanswered())
        arbiter.silenceRinging()
        assertEquals(listOf("sim1"), unanswered())
        screened += "sim1"
        assertEquals(listOf("sim1"), unanswered())
        arbiter.answered("sim1")
        assertEquals(emptyList<String>(), unanswered())
    }

    @Test
    fun aCallScreenedAsSilentNeverRingsButCountsOnceAnswered() {
        screened += "sim1"
        assertNull(heard("sim1" to S.RINGING))
        assertEquals("FULL sip1", heard("sim1" to S.RINGING, "sip1" to S.RINGING))
        arbiter.answered("sim1")
        assertEquals("WAIT sip1", heard("sim1" to S.RINGING, "sip1" to S.RINGING))
    }

    @Test
    fun androidsRingerIsKeptQuietForAScreenedCallUnlessItRingsForAWantedOne() {
        // Before Android 13 it rings for the default SIM lines itself.
        fun toSilence(vararg owners: String, androidRings: Boolean): String? {
            heard() // Each case starts with nothing ringing.
            return arbiter.decide(owners.map { call(it, S.RINGING) }) { _, _ -> 2 }
                .simCallToSilence { androidRings && it.transport == RingTransport.CELLULAR }?.owner
        }
        assertNull(toSilence("sip1", androidRings = false))
        assertEquals("sim1", toSilence("sip1", "sim1", androidRings = false))
        assertNull(toSilence("sim1", androidRings = true))
        screened += "sim1"
        assertNull(toSilence("sim2", "sim1", androidRings = true))
        assertEquals("sim1", toSilence("sim1", "sip1", androidRings = true))
        assertEquals("sim1", toSilence("sim1", androidRings = true))
    }

    @Test
    fun theAppRingsForASimCallThatAndroidDoesNotRingForBecauseASipCallRangFirst() {
        // Before Android 13 it rings for the default SIM lines itself, but only for the first ringing call.
        fun android(vararg owners: String) = arbiter.decide(owners.map { call(it, S.RINGING) }) { _, _ -> 2 }
            .let { verdict ->
                val left = { call: RingCall -> call.transport == RingTransport.CELLULAR }
                verdict.sound?.call?.owner to verdict.sound?.call?.let { verdict.rungByAndroid(it, left) }
            }
        screened += "sip1"
        android("sip1")
        assertEquals("sim1" to false, android("sip1", "sim1"))
        assertEquals("still the app's after the SIP call ended", "sim1" to false, android("sim1"))
        assertEquals("sim2" to false, android("sim1", "sim2"))
        android()
        assertEquals("sim1" to true, android("sim1"))
        assertEquals("sim1" to true, android("sim1", "sip1"))
        assertEquals("sim2" to true, android("sim1", "sip1", "sim2"))
        android()
        screened += "sim1"
        android("sim1")
        assertEquals("sim2" to false, android("sim1", "sim2"))
    }

    @Test
    fun aSimCallRingsInFullBesideASilencedSipCall() {
        screened += "sip1"
        assertNull(heard("sip1" to S.RINGING))
        assertEquals("FULL sim1", heard("sip1" to S.RINGING, "sim1" to S.RINGING))
        assertNull(heard("sip1" to S.RINGING))
    }

    // ---- every combination

    /** Every state of two SIM calls and two SIP legs. */
    private val everyState: List<Map<String, S>> = S.entries.flatMap { a ->
        S.entries.flatMap { b ->
            S.entries.flatMap { c ->
                S.entries.map { d -> mapOf("sim1" to a, "sim2" to b, "sip1" to c, "sip2" to d) }
            }
        }
    }

    private fun heard(state: Map<String, S>) = heard(*state.toList().toTypedArray())

    @Test
    fun everyCombinationArrivingFromIdle() = everyState.forEach { state ->
        arbiter = RingArbiter()
        val sound = heard(state)
        when {
            S.RINGING !in state.values -> assertNull("$state", sound)
            S.TALKING in state.values -> assertTrue("$state $sound", sound!!.startsWith("WAIT"))
            else -> assertTrue("$state $sound", sound!!.startsWith("FULL"))
        }
        if (sound != null) assertEquals("$state", S.RINGING, state[sound.substringAfter(' ')])
    }

    @Test
    fun everyChangeBetweenAnyTwoCombinations() = everyState.forEach { before ->
        everyState.forEach { after ->
            arbiter = RingArbiter()
            val first = heard(before)
            val sound = heard(after)
            val label = "$before -> $after: $sound"
            val expected = when {
                S.RINGING !in after.values -> null
                S.TALKING in after.values -> "WAIT"
                S.HELD in after.values && first?.startsWith("WAIT") == true -> "WAIT"
                else -> "FULL"
            }
            assertEquals(label, expected, sound?.substringBefore(' '))
        }
    }

    @Test
    fun answeringAnyRingingCallNeverLeavesAFullRing() = everyState.forEach { state ->
        state.filterValues { it == S.RINGING }.keys.forEach { answered ->
            arbiter = RingArbiter()
            heard(state)
            arbiter.answered(answered)
            val others = state.count { it.value == S.RINGING } - 1
            // Before and after the platform reports the call as answered.
            listOf(state, state + (answered to S.TALKING), state + (answered to S.HELD)).forEach { next ->
                val sound = heard(next)
                assertEquals("$next $sound", if (others == 0) null else "WAIT", sound?.substringBefore(' '))
                assertFalse("$next", sound?.endsWith(answered) == true)
            }
        }
    }

    @Test
    fun decliningAnyRingingCallLeavesTheOthersAsTheyWouldBeWithoutIt() = everyState.forEach { state ->
        state.filterValues { it == S.RINGING }.keys.forEach { declined ->
            arbiter = RingArbiter()
            heard(state)
            arbiter.declined(declined)
            val stillReported = heard(state)
            val gone = heard(state + (declined to S.NONE))
            assertEquals("$state", gone, stillReported)
            arbiter = RingArbiter()
            assertEquals("$state", heard(state + (declined to S.NONE)), gone)
        }
    }

    private val everyAudio = CallAudioMode.entries.flatMap { listOf(PhoneAudio(it, false), PhoneAudio(it, true)) }

    /**
     * The whole table of the pure function: every state of two SIM and two SIP
     * calls, with every audio mode, voice stream and memory of the ring before.
     */
    @Test
    fun noCombinationRingsAtTheEarAndNoneIsHeldBackWithoutAReason() = everyState.forEach { state ->
        val calls = state.filterValues { it != S.NONE }.map { (owner, s) -> call(owner, s) }
        val sipCall = listOf("sip1", "sip2").any { state[it] == S.TALKING || state[it] == S.HELD }
        val simCall = listOf("sim1", "sim2").any { state[it] != S.NONE }
        everyAudio.forEach { audio ->
            for (wasWaiting in listOf(false, true)) for (sipMode in listOf(false, true)) {
                val memory = RingMemory(
                    ringing = state.filterValues { it == S.RINGING }.keys,
                    userOnCall = wasWaiting,
                    sipMode = sipMode,
                )
                val sound = decideRing(calls, audio, memory) { _, _ -> 2 }.sound
                val label = "$state $audio $memory: $sound"
                val atTheEar = S.TALKING in state.values || audio.voiceStream ||
                    (S.HELD in state.values && wasWaiting) ||
                    (audio.mode == CallAudioMode.COMMUNICATION && !sipCall && !sipMode) ||
                    (audio.mode == CallAudioMode.CELLULAR && !simCall)
                if (S.RINGING !in state.values) {
                    assertNull(label, sound)
                } else {
                    assertEquals(label, atTheEar, sound?.callWaiting)
                    assertEquals(label, S.RINGING, state[sound?.call?.owner])
                }
            }
        }
    }
}
