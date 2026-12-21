package org.evensteven.phone.simcap

import org.evensteven.phone.simcap.captions.*
import org.evensteven.phone.simcap.helper.*
import org.evensteven.phone.sip.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executor
import org.evensteven.phone.simcap.WirelessDebugKeeper.Decision as D

class SimCaptionControllerTest {
    private val direct = Executor { it.run() }

    private class FakeBackend : CaptureBackend {
        var starts = 0; var stops = 0; var mixRequests = 0; var fail: Throwable? = null
        var sink: CaptureBackend.Sink? = null
        override fun start(sink: CaptureBackend.Sink): CaptureBackend.Handle {
            starts++; fail?.let { throw it }; this.sink = sink
            return object : CaptureBackend.Handle { override fun stop() { stops++ }; override fun requestMix() { mixRequests++ } }
        }
    }
    private class FakeRec(val text: String = "words", val avail: String? = null) : UtteranceRecognizer {
        override fun availability() = avail
        override fun transcribe(pcm16k: ShortArray) = text
    }

    private class Env(val enabled: Boolean = true, rec: FakeRec = FakeRec(), val clock: LongArray = longArrayOf(0)) {
        val be = FakeBackend(); val store = CaptionStore(clock = { 0 })
        val statuses = ArrayList<CaptionStatus>(); var on = enabled
        val c = SimCaptionController({ on }, be, { l -> TranscriptionEngine(listOf(ChunkedAsrTranscriber(TranscriptionBackendId.WHISPER_CPP, rec, l)), l) },
            store, Executor { it.run() }, clockMs = { clock[0] }, silenceWarnMs = 3000, onStatus = { statuses += it })
        fun frame(f: ByteArray) { be.sink!!.onFrame(FrameDecoder().feed(f).single()) }
        fun speech(side: Side, ms: Int = 1000) {
            val n = 16000 * ms / 1000
            frame(HelperProtocol.pcm(side, ShortArray(n) { if (it % 40 < 20) 5000 else -5000 }))
            frame(HelperProtocol.pcm(side, ShortArray(16000)))
        }
    }

    @Test fun offByDefaultNeverTouchesTheBackend() {
        val e = Env(enabled = false)
        assertEquals(CaptionStatus.Off, e.c.status)
        e.c.onCallState("a", CallPhaseEvent.ACTIVE)
        assertEquals(0, e.be.starts); assertEquals(CaptionStatus.Off, e.c.status)
    }

    @Test fun activeStartsEndedStops() {
        val e = Env()
        e.c.onCallState("a", CallPhaseEvent.ACTIVE)
        assertEquals(1, e.be.starts); assertEquals(CaptionStatus.Connecting, e.c.status); assertTrue(e.c.status.indicatorOn)
        e.frame(HelperProtocol.hello(16000, 3))
        assertTrue(e.c.status is CaptionStatus.Capturing); assertTrue(e.c.status.indicatorOn)
        e.c.onCallState("a", CallPhaseEvent.ENDED)
        assertEquals(1, e.be.stops); assertEquals(CaptionStatus.Idle, e.c.status); assertFalse(e.c.status.indicatorOn)
    }

    @Test fun secondCallAndHoldDoNotRestartAndLastEndStops() {
        val e = Env()
        e.c.onCallState("a", CallPhaseEvent.ACTIVE); e.c.onCallState("a", CallPhaseEvent.HELD)
        e.c.onCallState("b", CallPhaseEvent.ACTIVE)
        assertEquals(1, e.be.starts)
        e.c.onCallState("a", CallPhaseEvent.ENDED); assertEquals(0, e.be.stops)
        e.c.onCallState("b", CallPhaseEvent.ENDED); assertEquals(1, e.be.stops)
    }

    @Test fun ringingAloneNeverStarts() {
        val e = Env(); e.c.onCallState("a", CallPhaseEvent.ENDED); assertEquals(0, e.be.starts)
    }

    @Test fun captionsAreLabelledBySide() {
        val e = Env()
        e.c.onCallState("a", CallPhaseEvent.ACTIVE); e.frame(HelperProtocol.hello(16000, 3))
        e.speech(Side.FAR); e.speech(Side.NEAR)
        assertEquals(listOf(Speaker.FAR, Speaker.NEAR), e.store.snapshot().map { it.speaker })
        e.c.onCallState("a", CallPhaseEvent.ENDED)
    }

    @Test fun mixSourceIsLabelledBoth() {
        val e = Env()
        e.c.onCallState("a", CallPhaseEvent.ACTIVE); e.frame(HelperProtocol.hello(16000, AudioSourcePlan.MASK_MIX))
        e.speech(Side.MIX)
        assertEquals(Speaker.BOTH, e.store.snapshot().single().speaker)
    }

    @Test fun backendFailureShowsReasonAndNextCallRetries() {
        val e = Env(); e.be.fail = java.io.IOException("Wireless debugging is off")
        e.c.onCallState("a", CallPhaseEvent.ACTIVE)
        assertEquals(CaptionStatus.Failed("Wireless debugging is off"), e.c.status)
        e.c.onCallState("a", CallPhaseEvent.ENDED); e.be.fail = null
        e.c.onCallState("b", CallPhaseEvent.ACTIVE)
        assertEquals(2, e.be.starts); assertEquals(CaptionStatus.Connecting, e.c.status)
    }

    @Test fun noRecogniserMeansPrivilegedCaptureIsNeverOpened() {
        val e = Env(rec = FakeRec(avail = "native runtime not bundled"))
        e.c.onCallState("a", CallPhaseEvent.ACTIVE)
        assertEquals(0, e.be.starts)
        val st = e.c.status as CaptionStatus.Failed
        assertTrue(st.reason, st.reason.contains("native runtime not bundled"))
    }

    @Test fun helperDeathDuringCallIsSurfaced() {
        val e = Env(); e.c.onCallState("a", CallPhaseEvent.ACTIVE); e.frame(HelperProtocol.hello(16000, 3))
        e.be.sink!!.onClosed(java.io.IOException("eof"))
        assertTrue(e.c.status is CaptionStatus.Failed); assertFalse(e.c.status.indicatorOn)
    }

    @Test fun helperErrorFrameIsSurfaced() {
        val e = Env(); e.c.onCallState("a", CallPhaseEvent.ACTIVE)
        e.frame(HelperProtocol.text(FrameType.ERROR, "no call audio source opened"))
        assertEquals(CaptionStatus.Failed("no call audio source opened"), e.c.status)
    }

    @Test fun lateFramesFromAStoppedSessionAreIgnored() {
        val e = Env(); e.c.onCallState("a", CallPhaseEvent.ACTIVE); val old = e.be.sink!!
        e.c.onCallState("a", CallPhaseEvent.ENDED)
        old.onFrame(FrameDecoder().feed(HelperProtocol.hello(16000, 3)).single())
        assertEquals(CaptionStatus.Idle, e.c.status)
    }

    @Test fun digitalSilenceRequestsMixOnceThenWarns() {
        val e = Env(); e.c.onCallState("a", CallPhaseEvent.ACTIVE); e.frame(HelperProtocol.hello(16000, 3))
        val z = HelperProtocol.pcm(Side.FAR, ShortArray(320)); val zn = HelperProtocol.pcm(Side.NEAR, ShortArray(320))
        e.frame(z); e.frame(zn)
        e.clock[0] = 3500
        e.frame(z); e.frame(zn)
        assertEquals(1, e.be.mixRequests)
        assertEquals(CaptionStatus.Silent(setOf(Side.FAR, Side.NEAR)), e.c.status)
        e.frame(z); assertEquals(1, e.be.mixRequests)
        // audio appears: back to capturing
        e.frame(HelperProtocol.pcm(Side.FAR, ShortArray(320) { 100 })); e.frame(HelperProtocol.pcm(Side.NEAR, ShortArray(320) { 100 }))
        assertTrue(e.c.status is CaptionStatus.Capturing)
    }

    @Test fun silentUplinkAloneDoesNotRequestMix() {
        val e = Env(); e.c.onCallState("a", CallPhaseEvent.ACTIVE); e.frame(HelperProtocol.hello(16000, 3))
        e.frame(HelperProtocol.pcm(Side.FAR, ShortArray(320) { 100 }))
        e.frame(HelperProtocol.pcm(Side.NEAR, ShortArray(320))); e.clock[0] = 4000; e.frame(HelperProtocol.pcm(Side.NEAR, ShortArray(320)))
        assertEquals(0, e.be.mixRequests)
        assertEquals(CaptionStatus.Silent(setOf(Side.NEAR)), e.c.status)
    }

    @Test fun switchOffStopsAnActiveSession() {
        val e = Env(); e.c.onCallState("a", CallPhaseEvent.ACTIVE); e.frame(HelperProtocol.hello(16000, 3))
        e.on = false; e.c.onEnabledChanged()
        assertEquals(1, e.be.stops); assertEquals(CaptionStatus.Off, e.c.status)
    }

    @Test fun keeperDecisions() {
        assertEquals(D.NOTHING_TO_DO, WirelessDebugKeeper.decide(false, false, true, true))
        assertEquals(D.NOTHING_TO_DO, WirelessDebugKeeper.decide(true, true, true, true))
        assertEquals(D.ENABLE, WirelessDebugKeeper.decide(true, false, true, true))
        assertEquals(D.NEED_USER, WirelessDebugKeeper.decide(true, false, false, true))
        assertEquals(D.NEED_USER, WirelessDebugKeeper.decide(true, false, true, false))
        assertEquals(D.WRITE_IGNORED, WirelessDebugKeeper.verify(0))
    }
}
