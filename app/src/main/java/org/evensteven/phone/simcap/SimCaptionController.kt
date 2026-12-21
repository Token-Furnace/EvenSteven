package org.evensteven.phone.simcap

import org.evensteven.phone.simcap.captions.CaptionStore
import org.evensteven.phone.simcap.captions.toTapDirection
import org.evensteven.phone.simcap.helper.AudioSourcePlan
import org.evensteven.phone.simcap.helper.FrameType
import org.evensteven.phone.simcap.helper.HelperFrame
import org.evensteven.phone.simcap.helper.Side
import org.evensteven.phone.sip.TranscriptionBackendId
import org.evensteven.phone.sip.TranscriptionEngine
import org.evensteven.phone.sip.TranscriptionListener
import org.evensteven.phone.sip.PcmTapDirection
import org.evensteven.phone.sip.UnavailableReason
import java.util.concurrent.Executor

enum class CallPhaseEvent { ACTIVE, HELD, ENDED }

/** User-visible state; also drives the mandatory "transcribing" indicator ([indicatorOn]). */
sealed interface CaptionStatus {
    data object Off : CaptionStatus
    data object Idle : CaptionStatus
    data object Connecting : CaptionStatus
    data class Capturing(val sourceMask: Int, val sampleRate: Int) : CaptionStatus
    /** Capture runs but a side delivers only digital silence (Wi-Fi Calling / blocked source). */
    data class Silent(val sides: Set<Side>) : CaptionStatus
    data class Failed(val reason: String) : CaptionStatus

    val indicatorOn: Boolean get() = this is Connecting || this is Capturing || this is Silent
}

/** Stream of frames from the privileged helper. */
interface CaptureBackend {
    interface Sink { fun onFrame(frame: HelperFrame); fun onClosed(error: Throwable?) }
    interface Handle {
        fun stop()
        /** Ask the helper to drop to the VOICE_CALL mix source. */
        fun requestMix()
    }
    /** Connects and launches the helper; throws with a user-readable message on failure. */
    fun start(sink: Sink): Handle
}

/**
 * Call-state-driven lifecycle: the first ACTIVE cellular call starts one
 * capture session, the end of the last one stops it. Off by default
 * ([enabled] false = never touches the backend). Nothing is persisted.
 * All entry points are serialized on [executor].
 */
class SimCaptionController(
    private val enabled: () -> Boolean,
    private val backend: CaptureBackend,
    private val engineFactory: (TranscriptionListener) -> TranscriptionEngine,
    val captions: CaptionStore,
    private val executor: Executor,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val silenceWarnMs: Long = 3_000,
    private val onStatus: (CaptionStatus) -> Unit = {},
) {
    var status: CaptionStatus = if (enabled()) CaptionStatus.Idle else CaptionStatus.Off
        private set

    private val live = HashSet<String>()      // call ids ACTIVE or HELD
    private val active = HashSet<String>()
    private var handle: CaptureBackend.Handle? = null
    private var engine: TranscriptionEngine? = null
    private var session = 0                    // guards late callbacks from a stopped session
    private var rate = 16000
    private var mask = 0
    private var mixRequested = false
    private val zeroSince = HashMap<Side, Long>()
    private val everNonZero = HashSet<Side>()
    private val unavailable = ArrayList<String>()
    private var allUnavailable = false

    fun onCallState(callId: String, phase: CallPhaseEvent) = executor.execute {
        when (phase) {
            CallPhaseEvent.ACTIVE -> { live += callId; active += callId; if (handle == null && engine == null) startSession() }
            CallPhaseEvent.HELD -> { if (callId in live) active -= callId }
            CallPhaseEvent.ENDED -> { live -= callId; active -= callId; if (live.isEmpty()) stopSession() }
        }
    }

    /** Called when the settings switch flips. */
    fun onEnabledChanged() = executor.execute {
        if (!enabled()) { stopSession(); set(CaptionStatus.Off) }
        else if (status == CaptionStatus.Off) { set(CaptionStatus.Idle); if (active.isNotEmpty()) startSession() }
    }

    private fun startSession() {
        if (!enabled()) { set(CaptionStatus.Off); return }
        val my = ++session
        captions.clear(); captions.markMixed(false)
        unavailable.clear(); zeroSince.clear(); everNonZero.clear(); mixRequested = false
        set(CaptionStatus.Connecting)
        val listener = object : TranscriptionListener {
            override fun onPartial(backend: TranscriptionBackendId, direction: PcmTapDirection, text: String) =
                captions.add(direction, text, false)
            override fun onFinal(backend: TranscriptionBackendId, direction: PcmTapDirection, text: String) =
                captions.add(direction, text, true)
            override fun onUnavailable(reason: UnavailableReason) {
                if (reason is UnavailableReason.Backend) unavailable += "${reason.backend}: ${reason.reason}"
                if (reason is UnavailableReason.AllBackends) allUnavailable = true
            }
        }
        allUnavailable = false
        val eng = engineFactory(listener)
        eng.start()
        // No recogniser: do not open the privileged capture at all.
        if (allUnavailable) {
            eng.stop()
            set(CaptionStatus.Failed("no transcription backend available: " + unavailable.joinToString("; ").ifEmpty { "none configured" }))
            return
        }
        engine = eng
        try {
            handle = backend.start(object : CaptureBackend.Sink {
                override fun onFrame(frame: HelperFrame) { executor.execute { if (my == session) handleFrame(frame) } }
                override fun onClosed(error: Throwable?) { executor.execute { if (my == session) helperClosed(error) } }
            })
        } catch (t: Throwable) {
            engine?.stop(); engine = null
            set(CaptionStatus.Failed(t.message ?: t.javaClass.simpleName))
        }
    }

    private fun handleFrame(f: HelperFrame) {
        when (f.type) {
            FrameType.HELLO -> {
                rate = f.helloRate(); mask = f.helloSources()
                captions.markMixed(mask == AudioSourcePlan.MASK_MIX)
                set(CaptionStatus.Capturing(mask, rate))
            }
            FrameType.PCM -> {
                val s = f.samples()
                trackSilence(f.side, s)
                engine?.pushPcm(f.side.toTapDirection(), s, rate)
            }
            FrameType.STATUS -> Unit
            FrameType.ERROR -> { teardown(); set(CaptionStatus.Failed(f.text())) }
            FrameType.END -> Unit
        }
    }

    private fun trackSilence(side: Side, s: ShortArray) {
        val now = clockMs()
        if (!PcmUtil.isDigitalSilence(s)) {
            everNonZero += side; zeroSince.remove(side)
            if (status is CaptionStatus.Silent && zeroSince.isEmpty()) set(CaptionStatus.Capturing(mask, rate))
            return
        }
        val since = zeroSince.getOrPut(side) { now }
        if (now - since < silenceWarnMs) return
        val silent = zeroSince.filter { now - it.value >= silenceWarnMs }.keys
        // every opened side silent and none ever spoke: try the mix once, then tell the user
        if (!mixRequested && everNonZero.isEmpty() && AudioSourcePlan.MASK_MIX and mask == 0 && silent.size >= sideCount(mask)) {
            mixRequested = true
            handle?.requestMix()
        }
        if (silent.isNotEmpty()) set(CaptionStatus.Silent(silent.toSet()))
    }

    private fun sideCount(m: Int) = Integer.bitCount(m and (AudioSourcePlan.MASK_DOWN or AudioSourcePlan.MASK_UP))

    private fun helperClosed(error: Throwable?) {
        val had = engine != null
        teardown()
        if (had && live.isNotEmpty()) set(CaptionStatus.Failed("capture helper stopped" + (error?.message?.let { ": $it" } ?: "")))
    }

    private fun stopSession() {
        session++
        teardown()
        if (status != CaptionStatus.Off && status !is CaptionStatus.Failed) set(CaptionStatus.Idle)
        else if (status is CaptionStatus.Failed) set(CaptionStatus.Idle)
    }

    private fun teardown() {
        val h = handle; handle = null
        runCatching { h?.stop() }
        val e = engine; engine = null
        runCatching { e?.stop() }
    }

    private fun set(s: CaptionStatus) {
        if (s == status) return
        status = s
        onStatus(s)
    }
}
