package org.evensteven.phone.lab

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.CallPhase
import java.util.UUID
import kotlin.concurrent.thread

/**
 * #1460 stage-1 automatic observer (debug only): one observer for the lifetime
 * of calls, started by the debug Application after onCreate. It never uses the
 * adb watch command.
 *
 * Anchors come from the app, not from the broadcast:
 *  - route request = the call's Bluetooth requested/actual route transition,
 *    correlated with the coordinator's real request stamp when it changes;
 *  - call answer = the call reaching ACTIVE / connectedElapsedMs.
 *
 * The headset/SCO broadcasts are fed to the one call that owns Bluetooth audio;
 * with two Bluetooth owners the event is not assigned to a single tracker, so a
 * second call cannot inherit the first's counters. The receiver is registered
 * only while at least one call is active and unregistered when the last call
 * ends (or on stop). Logs carry an opaque per-call token, never the app call
 * id, address, name or number.
 */
internal class HeadsetAudioObserver(
    private val source: CallStateSource,
    private val registrar: Registrar,
    private val timeoutNanos: Long = 10_000L * 1_000_000L,
    private val now: () -> Long = SystemClock::elapsedRealtimeNanos,
    private val log: (String) -> Unit = { line -> Log.i(TAG, line) },
    private val permissionGranted: () -> Boolean = { true },
) {
    data class CallSignal(
        val callId: String,
        val phase: CallPhase,
        val requestedRoute: AudioRoute?,
        val actualRoute: AudioRoute?,
        /** Monotonic elapsed ms at connection/answer, or null/0 when unknown. */
        val connectedElapsedMs: Long?,
        val active: Boolean,
    )

    interface CallStateSource {
        fun snapshot(): List<CallSignal>
        /** Real Bluetooth route-request stamp from the coordinator, in ns, or null. */
        val routeRequestNanos: Long?
    }

    interface Registrar {
        fun register(context: Context?, receiver: BroadcastReceiver, actions: List<String>): Boolean
        fun unregister(context: Context?, receiver: BroadcastReceiver)
    }

    private data class Tracked(
        val callId: String,
        val token: String,
        val tracker: HeadsetCallTracker,
        var lastRequestStampNanos: Long,
    )

    private val lock = Any()
    private val tracked = LinkedHashMap<String, Tracked>()
    private var receiver: BroadcastReceiver? = null
    private var registered = false
    private var running = false
    private var thread: Thread? = null
    @Volatile private var ownerCallId: String? = null

    fun startListening() {
        synchronized(lock) { if (running) return; running = true }
        thread(name = "headset-audio-observer") {
            try {
                while (true) {
                    tick()
                    Thread.sleep(50)
                }
            } catch (e: InterruptedException) {
                // stop() interrupts and joins
            }
        }
    }

    /** Polls call state, sets anchors, registers/unregisters the one receiver. */
    fun tick() {
        val signals = runCatching { source.snapshot() }.getOrElse { emptyList() }
        val active = signals.filter { it.active }
        val stamp = source.routeRequestNanos
        synchronized(lock) {
            signals.forEach { signal ->
                val existing = tracked[signal.callId]
                if (existing == null) {
                    val token = UUID.randomUUID().toString()
                    val tracker = HeadsetCallTracker(token, timeoutNanos).apply {
                        permissionGranted = permissionGranted()
                    }
                    tracked[signal.callId] = Tracked(
                        signal.callId, token, tracker,
                        lastRequestStampNanos = stamp ?: 0L,
                    )
                    if (signal.active) {
                        if (signal.phase == CallPhase.ACTIVE || (signal.connectedElapsedMs ?: 0L) != 0L) {
                            tracker.answer(
                                (signal.connectedElapsedMs?.takeIf { it != 0L }?.let { it * 1_000_000L })
                                    ?: now()
                            )
                        }
                        // A request that predates the observer is not assumed;
                        // a stamp change on a later tick supplies the real one.
                    }
                } else {
                    val tracker = existing.tracker
                    if (stamp != null && stamp > existing.lastRequestStampNanos) {
                        existing.lastRequestStampNanos = stamp
                        if (isBluetooth(signal) && tracker.requestNanos == null) {
                            tracker.request(stamp)
                        }
                    }
                    if (signal.active && signal.phase == CallPhase.ACTIVE && tracker.answerNanos == null) {
                        tracker.answer(
                            (signal.connectedElapsedMs?.takeIf { it != 0L }?.let { it * 1_000_000L })
                                ?: now()
                        )
                    }
                }
            }
            val ended = tracked.keys - active.map { it.callId }.toSet()
            ended.forEach { callId ->
                val endedCall = tracked.remove(callId) ?: return@forEach
                endedCall.tracker.finish("CALL_ENDED")
                log(
                    HeadsetAudioJson.control(
                        "call_ended", endedCall.token, now(), endedCall.tracker.permissionGranted,
                        endedCall.tracker.state.name, endedCall.tracker.reason, endedCall.tracker.lossCount,
                    )
                )
            }
            ownerCallId = when {
                active.count { isBluetooth(it) } == 1 -> active.first { isBluetooth(it) }.callId
                active.any { isBluetooth(it) } -> null // ambiguous: do not mix counters
                else -> null
            }
            if (active.isNotEmpty()) {
                if (!registered) registerLocked()
            } else if (registered) {
                unregisterLocked()
            }
            tracked.values.forEach { it.tracker.expire(now()) }
        }
    }

    private fun isBluetooth(signal: CallSignal): Boolean =
        signal.requestedRoute == AudioRoute.BLUETOOTH || signal.actualRoute == AudioRoute.BLUETOOTH

    private fun registerLocked() {
        val newReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val raw = when (intent.action) {
                    HeadsetAudioActions.HEADSET_AUDIO_STATE ->
                        HeadsetAudio.fromHeadsetState(intent.getIntExtra(HeadsetAudioActions.STATE, -1))
                    HeadsetAudioActions.SCO_AUDIO_STATE ->
                        HeadsetAudio.fromScoState(intent.getIntExtra(HeadsetAudioActions.SCO_STATE, -1))
                    else -> return
                }
                onState(raw, now())
            }
        }
        if (!registrar.register(null, newReceiver, ACTIONS)) {
            log(HeadsetAudioJson.control("register_failed", "-", now(), permissionGranted(), "UNKNOWN", "REGISTER_REFUSED"))
            return
        }
        receiver = newReceiver
        registered = true
        log(HeadsetAudioJson.control("observer_start", "-", now(), permissionGranted(), "RUNNING", null))
    }

    private fun unregisterLocked() {
        val current = receiver ?: return
        registrar.unregister(null, current)
        receiver = null
        registered = false
        log(HeadsetAudioJson.control("observer_stop", "-", now(), permissionGranted(), "IDLE", null))
    }

    /** Feeds one headset/SCO state event to the current Bluetooth owner. */
    fun onState(raw: HeadsetAudioState, atNanos: Long): HeadsetAudioEvent? {
        if (raw == HeadsetAudioState.UNKNOWN) return null
        synchronized(lock) {
            val owner = ownerCallId ?: return null
            val trackedCall = tracked[owner] ?: return null
            val event = trackedCall.tracker.onState(raw, atNanos) ?: return null
            log(HeadsetAudioJson.event(event, "headset-or-sco"))
            return event
        }
    }

    /** Test/debug seam: the live tracker for a real call id, or null. */
    internal fun trackerFor(callId: String): HeadsetCallTracker? = synchronized(lock) {
        tracked[callId]?.tracker
    }

    fun stop() {
        val finalizers = synchronized(lock) {
            running = false
            val list = tracked.values.toList()
            tracked.clear()
            list.forEach {
                it.tracker.finish("STOP")
                log(
                    HeadsetAudioJson.control(
                        "observer_stop_call", it.token, now(), it.tracker.permissionGranted,
                        it.tracker.state.name, it.tracker.reason, it.tracker.lossCount,
                    )
                )
            }
            if (registered) unregisterLocked()
            list.size
        }
        thread?.interrupt()
        thread = null
    }

    companion object {
        const val TAG = "EvenStevenHeadsetAudio"

        private val ACTIONS = listOf(
            HeadsetAudioActions.HEADSET_AUDIO_STATE,
            HeadsetAudioActions.SCO_AUDIO_STATE,
        )

        /** Real automatic wiring: coordinator call state + request stamp, app permission. */
        fun start(app: EvenStevenApp) {
            val observer = HeadsetAudioObserver(
                source = CoordinatorCallSource(app),
                registrar = SystemRegistrar(app),
                permissionGranted = { checkBluetoothPermission(app) },
            )
            observer.startListening()
        }
    }
}

private object HeadsetAudioActions {
    val HEADSET_AUDIO_STATE = android.bluetooth.BluetoothHeadset.ACTION_AUDIO_STATE_CHANGED
    val SCO_AUDIO_STATE = android.media.AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED
    const val STATE = android.bluetooth.BluetoothHeadset.EXTRA_STATE
    const val SCO_STATE = android.media.AudioManager.EXTRA_SCO_AUDIO_STATE
}

private class CoordinatorCallSource(private val app: EvenStevenApp) : HeadsetAudioObserver.CallStateSource {
    override fun snapshot(): List<HeadsetAudioObserver.CallSignal> {
        val state = app.callCoordinator.callState.value
        val out = mutableListOf<HeadsetAudioObserver.CallSignal>()
        state.primaryCall?.let { out += it.toSignal() }
        state.secondaryCall?.let { out += it.toSignal() }
        return out
    }

    override val routeRequestNanos: Long?
        get() = app.callCoordinator.audioRouteRequestedAtElapsedMsStamp?.let { it * 1_000_000L }

    private fun org.evensteven.phone.model.UnifiedCallInfo.toSignal() =
        HeadsetAudioObserver.CallSignal(
            callId = callId,
            phase = phase,
            requestedRoute = requestedAudioRoute,
            actualRoute = audioRoute,
            connectedElapsedMs = connectedElapsedMs.takeIf { it != 0L },
            active = isHeadsetCallLive(phase),
        )

    private fun org.evensteven.phone.model.SecondaryCallInfo.toSignal() =
        HeadsetAudioObserver.CallSignal(
            callId = callId,
            phase = phase,
            // The secondary leg carries no route/connection stamps in the
            // public model; those anchors stay UNKNOWN for it, and the
            // observer never assigns it a headset event while another call
            // owns Bluetooth.
            requestedRoute = null,
            actualRoute = null,
            connectedElapsedMs = null,
            active = isHeadsetCallLive(phase),
        )

}

internal fun isHeadsetCallLive(phase: CallPhase): Boolean = when (phase) {
    CallPhase.DIALING,
    CallPhase.RINGING,
    CallPhase.INCOMING,
    CallPhase.CONNECTING,
    CallPhase.ACTIVE,
    CallPhase.ON_HOLD,
    CallPhase.DISCONNECTING,
    -> true
    else -> false
}

private class SystemRegistrar(private val context: Context?) : HeadsetAudioObserver.Registrar {
    override fun register(
        context: Context?,
        receiver: BroadcastReceiver,
        actions: List<String>,
    ): Boolean {
        val ctx = context ?: this.context ?: return false
        val filter = IntentFilter().apply { actions.forEach { addAction(it) } }
        return runCatching {
            ContextCompat.registerReceiver(ctx, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
            true
        }.getOrDefault(false)
    }

    override fun unregister(context: Context?, receiver: BroadcastReceiver) {
        val ctx = context ?: this.context ?: return
        runCatching { ctx.unregisterReceiver(receiver) }
    }
}

private fun checkBluetoothPermission(context: Context): Boolean {
    val permission = if (android.os.Build.VERSION.SDK_INT >= 31) {
        android.Manifest.permission.BLUETOOTH_CONNECT
    } else {
        android.Manifest.permission.BLUETOOTH
    }
    return context.checkSelfPermission(permission) == android.content.pm.PackageManager.PERMISSION_GRANTED
}