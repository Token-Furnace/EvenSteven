package org.evensteven.phone.lab

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.service.UnifiedCallCoordinator
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * #831 lab tool, DEBUG manifest only: an adb command takes or releases the
 * Bluetooth headset's call audio (the HFP SCO link) during a live call and
 * reports how long the Bluetooth stack needed.
 *
 * ```
 * adb shell am broadcast --receiver-foreground \
 *   -n org.evensteven.phone/.lab.HeadsetSwitchReceiver \
 *   --es command take|release|status [--es mac AA:BB:CC:DD:EE:FF]
 * adb logcat -s EvenStevenHeadsetSwitch
 * ```
 *
 * The answer is JSON in the broadcast result (`result=1` ok, `result=0` not).
 * The log also has one line per event during the switch, see
 * [HeadsetSwitchTelemetry]; Bluetooth addresses are shortened there.
 * The route request is the one the in-call Bluetooth and Phone buttons make.
 * That button cannot name a headset, so `mac` selects which headset is
 * watched; if Android moves the audio to another one, `take` fails.
 * Run `status` once first: it connects the headset profile, which would
 * otherwise be part of the first measured time.
 */
class HeadsetSwitchReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val arrived = SystemClock.elapsedRealtimeNanos()
        val pending = goAsync()
        val app = context.applicationContext as EvenStevenApp
        val word = intent.getStringExtra(EXTRA_COMMAND)
        val mac = intent.getStringExtra(EXTRA_MAC)
        thread(name = "headset-switch") {
            try {
                val reply = answer(app, word, mac, arrived)
                    .copy(totalMs = HeadsetSwitch.millis(arrived, SystemClock.elapsedRealtimeNanos()))
                val json = reply.toJson()
                Log.i(TAG, HeadsetSwitch.maskMacs(json))
                pending.setResult(if (reply.ok) 1 else 0, json, null)
            } finally {
                pending.finish()
            }
        }
    }

    private fun answer(app: EvenStevenApp, word: String?, mac: String?, arrived: Long): HeadsetSwitchReply {
        val command = HeadsetSwitch.Command.parse(word)
            ?: return HeadsetSwitchReply(word, error = "use --es command take, release or status")
        // Two requests at once would measure each other's change.
        if (!busy.compareAndSet(false, true)) return HeadsetSwitchReply(word, error = "another request is running")
        val telemetry = command.route?.let { HeadsetSwitchTelemetry.start(app, command.word, arrived) }
        return try {
            run(app, command, mac, arrived, telemetry)
        } catch (e: Exception) {
            HeadsetSwitchReply(word, error = e.toString())
        } finally {
            telemetry?.finishSoon()
            busy.set(false)
        }
    }

    @SuppressLint("MissingPermission") // checked first
    private fun run(
        app: EvenStevenApp,
        command: HeadsetSwitch.Command,
        mac: String?,
        arrived: Long,
        telemetry: HeadsetSwitchTelemetry?,
    ): HeadsetSwitchReply {
        val deadline = arrived + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS)
        var reply = HeadsetSwitchReply(command.word)
        if (Build.VERSION.SDK_INT >= 31 &&
            app.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            return reply.copy(error = "BLUETOOTH_CONNECT not granted")
        }
        val coordinator = app.callCoordinator
        val call = coordinator.callState.value.primaryCall
        reply = reply.copy(callPhase = call?.phase?.name)
        val headset = HeadsetProfile.await(app, deadline)
            ?: return reply.copy(error = "headset profile not available (Bluetooth off?)")
        val connected = headset.connectedDevices
        val address = when (val pick = HeadsetSwitch.pick(connected.map { it.address }, mac)) {
            is HeadsetSwitch.Pick.Refused -> return reply.copy(error = pick.error)
            is HeadsetSwitch.Pick.Device -> pick.address
        }
        val device = connected.first { it.address == address }
        reply = reply.copy(device = address)
        telemetry?.watch(headset, device)

        val route = command.route ?: return reply.copy(sco = headset.isAudioConnected(device))
        HeadsetSwitch.callRefusal(call?.phase)?.let { return reply.copy(error = it) }
        val callId = call?.callId
        val take = command == HeadsetSwitch.Command.TAKE

        // Requested even when SCO is already right: the app's own route may still differ.
        reply = reply.copy(already = headset.isAudioConnected(device) == take)
        requestRoute(coordinator, callId, route, deadline)?.let { return reply.copy(error = it) }
        val requestedAt = SystemClock.elapsedRealtimeNanos()
        reply = reply.copy(requestedMs = HeadsetSwitch.millis(arrived, requestedAt))
        telemetry?.event("requested", mapOf("route" to route.name), requestedAt)

        while (headset.isAudioConnected(device) != take) {
            if (coordinator.callState.value.primaryCall?.callId != callId) return reply.copy(error = CALL_ENDED)
            if (SystemClock.elapsedRealtimeNanos() >= deadline) {
                return reply.copy(error = timeoutError(headset, device, connected))
            }
            HeadsetProfile.waitForChange(POLL_MS)
        }
        val changedAt = SystemClock.elapsedRealtimeNanos()
        val changed = HeadsetSwitch.millis(arrived, changedAt)
        telemetry?.event("sco_reached", mapOf("sco_connected" to take), changedAt)
        // SCO also drops when the call or the headset goes away; that is not a measured release.
        return when {
            coordinator.callState.value.primaryCall?.callId != callId -> reply.copy(error = CALL_ENDED)
            headset.getConnectionState(device) != BluetoothProfile.STATE_CONNECTED ->
                reply.copy(error = "headset disconnected during the switch")
            else -> reply.copy(changedMs = changed)
        }
    }

    /** Presses the route button on the main thread, where the UI does it. Returns an error or null. */
    private fun requestRoute(
        coordinator: UnifiedCallCoordinator,
        callId: String?,
        route: AudioRoute,
        deadline: Long,
    ): String? {
        var error: String? = "the app's main thread did not answer in time"
        val done = CountDownLatch(1)
        val press = Runnable {
            error = try {
                if (coordinator.callState.value.primaryCall?.callId != callId) {
                    CALL_ENDED
                } else {
                    val before = coordinator.lastStrictError.value
                    coordinator.selectAudioRoute(route)
                    // The coordinator reports a refused Bluetooth route only through this dialog state.
                    coordinator.lastStrictError.value?.takeIf { it !== before }?.message
                }
            } catch (e: Exception) {
                e.toString()
            }
            done.countDown()
        }
        val main = Handler(Looper.getMainLooper())
        main.post(press)
        if (!done.await(deadline - SystemClock.elapsedRealtimeNanos(), TimeUnit.NANOSECONDS)) {
            main.removeCallbacks(press) // never switch after the answer was sent
            return "the app's main thread did not answer in time"
        }
        return error
    }

    @SuppressLint("MissingPermission")
    private fun timeoutError(headset: BluetoothHeadset, device: BluetoothDevice, connected: List<BluetoothDevice>): String {
        val other = connected.firstOrNull { it != device && headset.isAudioConnected(it) }
        return "timeout: SCO did not change" + (other?.let { "; audio is on ${it.address}" } ?: "")
    }

    /** The process-wide headset profile connection, opened by the first command and kept. */
    private object HeadsetProfile {
        private val lock = Object()
        private var opened = false
        private var headset: BluetoothHeadset? = null

        fun await(context: Context, deadline: Long): BluetoothHeadset? = synchronized(lock) {
            if (!opened) opened = open(context)
            val limit = minOf(deadline, SystemClock.elapsedRealtimeNanos() + TimeUnit.SECONDS.toNanos(2))
            while (opened && headset == null && SystemClock.elapsedRealtimeNanos() < limit) lock.wait(POLL_MS)
            headset
        }

        /** Wakes on the stack's broadcast; the short limit covers a late one. */
        fun waitForChange(millis: Long) = synchronized(lock) { lock.wait(millis) }

        private fun open(context: Context): Boolean {
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return false
            val listener = object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) = update(proxy as BluetoothHeadset)
                override fun onServiceDisconnected(profile: Int) = update(null)
            }
            if (!adapter.getProfileProxy(context, listener, BluetoothProfile.HEADSET)) return false
            val changed = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (isInitialStickyBroadcast) return // the state before this command
                    if (intent.action == BluetoothHeadset.ACTION_AUDIO_STATE_CHANGED) {
                        synchronized(lock) { lock.notifyAll() }
                        HeadsetSwitchTelemetry.current?.event(
                            "bt_sco_broadcast",
                            mapOf(
                                "state" to intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1),
                                "previous" to intent.getIntExtra(BluetoothProfile.EXTRA_PREVIOUS_STATE, -1),
                            ),
                        )
                    } else {
                        HeadsetSwitchTelemetry.current?.event(
                            "audio_sco_broadcast",
                            mapOf("state" to intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1)),
                        )
                    }
                }
            }
            ContextCompat.registerReceiver(
                context,
                changed,
                IntentFilter(BluetoothHeadset.ACTION_AUDIO_STATE_CHANGED).apply {
                    addAction(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
                },
                ContextCompat.RECEIVER_EXPORTED,
            )
            return true
        }

        private fun update(proxy: BluetoothHeadset?) = synchronized(lock) {
            headset = proxy
            lock.notifyAll()
        }
    }

    internal companion object {
        const val TAG = "EvenStevenHeadsetSwitch"
        private const val EXTRA_COMMAND = "command"
        private const val EXTRA_MAC = "mac"
        private const val CALL_ENDED = "the call ended or changed during the switch"

        /** Below the 10 s a foreground broadcast may take. */
        private const val TIMEOUT_MS = 6_000L
        private const val POLL_MS = 10L
        private val busy = AtomicBoolean(false)
    }
}
