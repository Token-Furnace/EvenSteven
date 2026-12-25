package org.evensteven.phone.diagnostics

import android.graphics.SurfaceTexture
import android.os.SystemClock
import android.view.TextureView
import java.lang.ref.WeakReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.SipCallStatsSnapshot
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.rcseam.EvenStevenStats
import org.evensteven.phone.rcseam.EvenStevenFpsSignal
import org.evensteven.phone.rcseam.EvenStevenRunningAgain
import org.evensteven.phone.rcseam.EvenStevenNoFrame
import org.evensteven.phone.rcseam.EvenStevenFirstFrame
import org.evensteven.phone.rcseam.EvenStevenEvent
import org.evensteven.phone.rcseam.EvenStevenEventDispatcher
import org.evensteven.phone.rcseam.EvenStevenFrameSignal
import org.evensteven.phone.rcseam.EvenStevenFrameStream
import org.evensteven.phone.rcseam.EvenStevenFrameWatchdog

/**
 * #489 T3: live-call figures stream + runtime call-mode switch.
 *
 * One 500 ms loop in the coordinator's existing Main scope drives two cadences:
 *  - [EvenStevenStats] every 1 s while a SIP call is in a non-idle phase
 *    (figures from the existing `getCallStats` path; a field the engine cannot
 *    report stays null, never a fabricated zero);
 *  - [EvenStevenFrameWatchdog.tick] every 500 ms, only while video is active,
 *    so the 2 s no-frame rule is detected on the first check after it elapses.
 *
 * One app, one build: the stream exists in every variant and [EvenStevenEventStreamGate]
 * is a pure runtime switch - the persisted master switch, OFF by default,
 * consulted before every emission, so flipping the switch off mid-call silences
 * the stream within one tick. Nothing is compile-time-gated; a build with the
 * switch off emits nothing because the gate is off, not because of the variant.
 */

/** Single source of truth for "may the debug stream emit right now": the runtime master switch. */
internal object EvenStevenEventStreamGate {
    /**
     * OFF by default and the only decision: the persisted switch decides,
     * in every variant. There is deliberately no build-type term: one app,
     * one build, runtime debug mode.
     */
    fun enabled(prefEnabled: Boolean): Boolean = prefEnabled
}

/** Which call phases keep the figures ticker running. */
internal object EvenStevenCallPhasePolicy {
    /** Non-idle phases stream; IDLE/ENDED/DISCONNECTING stop the ticker. */
    fun isStreamPhase(phase: CallPhase): Boolean = when (phase) {
        CallPhase.IDLE, CallPhase.ENDED, CallPhase.DISCONNECTING -> false
        else -> true
    }
}

/**
 * Engine-neutral inputs for one Stats line that do not come from
 * [SipCallStatsSnapshot] (they live on the call model or the engine binding).
 * Everything is already a non-personal token or a plain figure; account/line
 * labels are deliberately absent - the Stats schema has no account field.
 */
internal data class EvenStevenStatsContext(
    val engine: String? = null,
    val durationSec: Long? = null,
    val muted: Boolean? = null,
    val audioRoute: String? = null,
    val videoDirection: String? = null,
    val cameraFacing: String? = null,
    val cameraWidth: Int? = null,
    val cameraHeight: Int? = null,
    val framesSent: Long? = null,
    val framesShown: Long? = null,
    val videoFpsSent: Float? = null,
    val videoFpsShown: Float? = null,
)

/**
 * Pure [SipCallStatsSnapshot] -> [EvenStevenStats] mapping, extracted so
 * the JVM unit tests can pin null preservation without Android.
 *
 * Rules:
 *  - snapshot null (port absent / baresip today) leaves every media field null;
 *  - blank codec strings become null (unknown, not "");
 *  - figures that no pinned engine can produce (frames, fps, keyframe
 *    requests) stay null until a real source exists;
 *  - engine/route labels are allowlisted tokens (enum-like, lowercased), so no
 *    free text can ever ride in through them.
 */
internal object EvenStevenCallStatsMapper {

    fun map(
        snapshot: SipCallStatsSnapshot?,
        context: EvenStevenStatsContext,
    ): EvenStevenStats = EvenStevenStats(
        tMono = 0L,
        tWall = 0L,
        screen = EvenStevenCallEventStream.SCREEN,
        engine = token(context.engine),
        durationSec = context.durationSec,
        muted = context.muted,
        audioRoute = token(context.audioRoute),
        videoDirection = token(context.videoDirection),
        videoCodec = textOrNull(snapshot?.videoCodec),
        audioCodec = textOrNull(snapshot?.audioCodec),
        // Engine frame counters do not exist in the pinned SDKs; the
        // frame watchdog (texture cadence) is the real source when present.
        framesSent = snapshot?.framesSent ?: context.framesSent,
        framesShown = snapshot?.framesShown ?: context.framesShown,
        videoFpsSent = snapshot?.videoFpsSent ?: context.videoFpsSent,
        videoFpsShown = snapshot?.videoFpsShown ?: context.videoFpsShown,
        // Aggregate bitrate/cumulative loss come from the snapshot fields
        // the engines populate; the max-of-directions fallback only applies
        // when no aggregate was reported. Never conflate loss RATE with loss COUNT.
        bitrateKbps = snapshot?.bitrateKbps ?: snapshot?.let { maxOf(it.downloadKbps, it.uploadKbps) },
        packetLoss = snapshot?.packetLoss,
        keyframeRequests = null,
        jitterMs = snapshot?.jitterMs,
        delayMs = snapshot?.roundTripMs,
        cameraFacing = token(context.cameraFacing),
        cameraWidth = context.cameraWidth,
        cameraHeight = context.cameraHeight,
    )

    /**
     * Call duration in whole seconds, or null before the call connected
     * ([connectedAtMs] 0). Clamped at 0 for clock skew.
     */
    fun durationSeconds(connectedAtMs: Long, nowWallMs: Long): Long? =
        if (connectedAtMs <= 0L) null else ((nowWallMs - connectedAtMs) / 1000L).coerceAtLeast(0L)

    private fun textOrNull(raw: String?): String? = raw?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * Enum-like token allowlist: lowercased `[a-z0-9_]` bounded to 24 chars.
     * Anything containing other characters (spaces, signs, digits groups from
     * a pasted label) is rejected entirely rather than partially kept.
     */
    private fun token(raw: String?): String? {
        val value = raw?.trim() ?: return null
        if (value.isEmpty() || value.length > MAX_TOKEN_LENGTH) return null
        if (!value.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' }) return null
        return value.lowercase()
    }

    private const val MAX_TOKEN_LENGTH = 24
}

/** One tick's cadence decisions; pure data so tests need no coroutine clock. */
internal data class EvenStevenTickPlan(
    val emitStats: Boolean,
    val pollWatchdog: Boolean,
)

/**
 * Timestamp-based cadence planner for the 500 ms loop: Stats every
 * [statsIntervalMs], watchdog poll every [watchdogIntervalMs] while video is
 * active. Timestamp-based (not tick-count) so a delayed tick never drifts the
 * second boundary and never double-emits.
 */
internal class EvenStevenTickPlanner(
    private val statsIntervalMs: Long = STATS_INTERVAL_MS,
    private val watchdogIntervalMs: Long = WATCHDOG_INTERVAL_MS,
) {
    private var lastStatsAtMs: Long? = null
    private var lastWatchdogAtMs: Long? = null

    fun onTick(nowMs: Long, videoActive: Boolean): EvenStevenTickPlan {
        val statsDue = lastStatsAtMs?.let { nowMs - it >= statsIntervalMs } ?: true
        if (statsDue) lastStatsAtMs = nowMs
        val watchdogDue = videoActive &&
            (lastWatchdogAtMs?.let { nowMs - it >= watchdogIntervalMs } ?: true)
        if (watchdogDue) lastWatchdogAtMs = nowMs
        return EvenStevenTickPlan(emitStats = statsDue, pollWatchdog = watchdogDue)
    }

    /** Forget the cadence (call boundary / stream disabled): next tick emits. */
    fun reset() {
        lastStatsAtMs = null
        lastWatchdogAtMs = null
    }

    companion object {
        const val STATS_INTERVAL_MS: Long = 1_000L
        const val WATCHDOG_INTERVAL_MS: Long = 500L
    }
}

/**
 * Runtime half of T3: owns the dispatcher gate, the frame watchdog and the
 * cadence planner; the coordinator supplies the loop scope and the call state.
 *
 * Threading: everything runs on the coordinator's Main scope (the SipEngine
 * port contract), including [onFrame] from TextureView callbacks.
 */
internal class EvenStevenCallEventStream(
    private val dispatcher: EvenStevenEventDispatcher,
    private val isEnabled: () -> Boolean,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val watchdog: EvenStevenFrameWatchdog = EvenStevenFrameWatchdog(),
    private val planner: EvenStevenTickPlanner = EvenStevenTickPlanner(),
) {

    /**
     * Starts/stops the 500 ms ticker with the call lifecycle: it runs while
     * [calls] (or the secondary leg) is in a non-idle phase and stops on
     * idle/ended. Reuses the caller's scope; no new thread.
     */
    fun bind(
        scope: CoroutineScope,
        calls: StateFlow<UnifiedCallInfo?>,
        secondaryCalls: StateFlow<UnifiedCallInfo?>,
        engineLabel: () -> String?,
        snapshot: (String) -> SipCallStatsSnapshot?,
    ): Job = scope.launch {
        var ticker: Job? = null
        combine(calls, secondaryCalls) { primary, secondary -> primary ?: secondary }
            .collect { info ->
                val streaming = info != null && EvenStevenCallPhasePolicy.isStreamPhase(info.phase)
                if (!streaming) {
                    ticker?.cancel()
                    ticker = null
                    watchdog.setVideoActive(false)
                    watchdog.resetAll()
                    planner.reset()
                } else if (ticker?.isActive != true) {
                    ticker = scope.launch { runTicker(calls, secondaryCalls, engineLabel, snapshot) }
                }
            }
    }

    private suspend fun runTicker(
        calls: StateFlow<UnifiedCallInfo?>,
        secondaryCalls: StateFlow<UnifiedCallInfo?>,
        engineLabel: () -> String?,
        snapshot: (String) -> SipCallStatsSnapshot?,
    ) {
        try {
            while (true) {
                val current = calls.value ?: secondaryCalls.value ?: break
                if (!EvenStevenCallPhasePolicy.isStreamPhase(current.phase)) break
                onCallTick(current, engineLabel(), snapshot)
                delay(TICK_INTERVAL_MS)
            }
        } finally {
            watchdog.setVideoActive(false)
            watchdog.resetAll()
            planner.reset()
        }
    }

    /** One loop iteration: gate consult, 1 s Stats, 500 ms watchdog poll while video is active. */
    fun onCallTick(
        info: UnifiedCallInfo,
        engineLabel: String?,
        snapshot: (String) -> SipCallStatsSnapshot?,
        nowMonoMs: Long = clock(),
        nowWallMs: Long = System.currentTimeMillis(),
    ) {
        if (!consultGate()) return
        // The stream may be switched on mid-call, after the views were bound.
        reattachRendererWindows()
        watchdog.setVideoActive(isVideoActive(info))
        val plan = planner.onTick(nowMonoMs, watchdog.isVideoActive)
        if (plan.emitStats) {
            val snap = snapshot(info.callId)
            dispatcher.stats(
                EvenStevenCallStatsMapper.map(
                    snapshot = snap,
                    context = EvenStevenStatsContext(
                        engine = engineLabel,
                        durationSec = EvenStevenCallStatsMapper.durationSeconds(info.connectedAtMs, nowWallMs),
                        muted = info.isMuted,
                        audioRoute = info.audioRoute.name,
                        videoDirection = snap?.videoDirection,
                        cameraFacing = snap?.cameraFacing,
                        cameraWidth = snap?.cameraWidth,
                        cameraHeight = snap?.cameraHeight,
                        framesSent = watchdog.frameCount(EvenStevenFrameStream.SENT).takeIf { it > 0L },
                        framesShown = watchdog.frameCount(EvenStevenFrameStream.SHOWN).takeIf { it > 0L },
                        videoFpsSent = watchdog.estimateFps(EvenStevenFrameStream.SENT, nowMonoMs),
                        videoFpsShown = watchdog.estimateFps(EvenStevenFrameStream.SHOWN, nowMonoMs),
                    ),
                ),
                screen = SCREEN,
            )
        }
        if (plan.pollWatchdog) {
            watchdog.tick(nowMonoMs).forEach(::emitFrame)
        }
    }

    private var remoteView = WeakReference<TextureView>(null)
    private var previewView = WeakReference<TextureView>(null)

    /** Renderer frame evidence (TextureView update); ignored unless enabled and video is active. */
    fun onFrame(stream: EvenStevenFrameStream, nowMonoMs: Long = clock()) {
        val enabled = isEnabled()
        dispatcher.enabled = enabled
        if (!enabled) return
        watchdog.onFrame(stream, nowMonoMs).forEach(::emitFrame)
    }

    fun setVideoActive(active: Boolean) {
        watchdog.setVideoActive(active)
    }

    /**
     * Feeds the watchdog from the in-call TextureViews (remote -> SHOWN,
     * preview -> SENT). Attached only while the stream is switched on, and
     * always after the engine has bound the same views: a TextureView has one
     * listener, and Linphone uses it to learn when the surface is ready.
     * Views are accepted as Any? so the coordinator keeps no UI type dependency.
     */
    fun attachRendererWindows(remote: Any?, preview: Any?) {
        remoteView = WeakReference(remote as? TextureView)
        previewView = WeakReference(preview as? TextureView)
        reattachRendererWindows()
    }

    /** Call after the engine bound the views again (camera flip, #819). */
    fun reattachRendererWindows() {
        if (!isEnabled()) return
        remoteView.get()?.let { countFrames(it, EvenStevenFrameStream.SHOWN) }
        previewView.get()?.let { countFrames(it, EvenStevenFrameStream.SENT) }
    }

    private fun countFrames(view: TextureView, stream: EvenStevenFrameStream) {
        val current = view.surfaceTextureListener
        if (current is FrameCountingListener) return
        view.surfaceTextureListener = FrameCountingListener(current) { onFrame(stream) }
    }

    private fun emitFrame(signal: EvenStevenFrameSignal) {
        when (signal) {
            is EvenStevenFirstFrame ->
                dispatcher.frame(signal.stream, KIND_FIRST_FRAME, screen = SCREEN)
            is EvenStevenNoFrame ->
                dispatcher.frame(signal.stream, KIND_NO_FRAME, sinceMs = signal.sinceMs, screen = SCREEN)
            is EvenStevenRunningAgain ->
                dispatcher.frame(signal.stream, KIND_RUNNING_AGAIN, screen = SCREEN)
            is EvenStevenFpsSignal ->
                dispatcher.frame(signal.stream, KIND_FPS, fps = signal.fps, screen = SCREEN)
        }
    }

    /**
     * Per-emission gate consult: writes the result into the dispatcher's
     * volatile `enabled`, so a switch flipped off mid-call silences the very
     * next emission. Disabling also parks the watchdog and cadence so a
     * re-enable starts clean instead of replaying stale frame history.
     */
    private fun consultGate(): Boolean {
        val enabled = isEnabled()
        dispatcher.enabled = enabled
        if (!enabled) {
            watchdog.setVideoActive(false)
            watchdog.resetAll()
            planner.reset()
        }
        return enabled
    }

    private fun isVideoActive(info: UnifiedCallInfo): Boolean =
        info.isVideoCall && (info.localVideoEnabled || info.remoteVideoEnabled)

    companion object {
        const val SCREEN: String = "coordinator"
        const val TICK_INTERVAL_MS: Long = 500L

        const val KIND_FIRST_FRAME: String = "first_frame"
        const val KIND_NO_FRAME: String = "no_frame_2s"
        const val KIND_RUNNING_AGAIN: String = "running_again"
        const val KIND_FPS: String = "fps"
    }
}

/**
 * Counts picture updates and passes every callback on to [engineListener].
 * Replacing the engine's listener instead would hide "surface ready" from
 * Linphone and leave the picture black (#819).
 */
internal class FrameCountingListener(
    private val engineListener: TextureView.SurfaceTextureListener?,
    private val onFrame: () -> Unit
) : TextureView.SurfaceTextureListener {
    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        engineListener?.onSurfaceTextureAvailable(surface, width, height)
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        engineListener?.onSurfaceTextureSizeChanged(surface, width, height)
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean =
        engineListener?.onSurfaceTextureDestroyed(surface) ?: true

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
        engineListener?.onSurfaceTextureUpdated(surface)
        onFrame()
    }
}
