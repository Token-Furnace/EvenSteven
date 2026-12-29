package org.evensteven.phone.voicemail

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class VoicemailOutput { EARPIECE, SPEAKER, BLUETOOTH, HEADSET }

/** What is loaded now, by [SavedVoicemail.key]. [key] is null when nothing is. */
data class Playback(
    val key: String? = null,
    val playing: Boolean = false,
    val positionMs: Int = 0,
    val durationMs: Int = 0,
    /** The message that could not be played, until something else is. */
    val failed: String? = null,
    val output: VoicemailOutput = VoicemailOutput.EARPIECE,
    val outputs: List<VoicemailOutput> = listOf(VoicemailOutput.EARPIECE),
)

/**
 * Plays one message at a time. Private by default: a connected headset, otherwise the earpiece. The
 * loudspeaker is used only when the user asks for it, and only until the screen is closed. Main thread only.
 */
class VoicemailPlayer(context: Context) {
    private val app = context.applicationContext
    private val audio = app.getSystemService(AudioManager::class.java)
    private val timer = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var onEnd: (Boolean) -> Unit = {}
    private var chosen: VoicemailOutput? = null
    private var resumeAfterFocus = false

    private val mutable = MutableStateFlow(Playback())
    val state: StateFlow<Playback> = mutable.asStateFlow()

    // The screen goes dark at the ear, as in a call; a cheek must not press Delete.
    private val nearEar = app.getSystemService(PowerManager::class.java).let { power ->
        if (!power.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) null
        else power.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "EvenSteven:voicemail").apply { setReferenceCounted(false) }
    }

    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(ATTRIBUTES)
        .setOnAudioFocusChangeListener({ change ->
            when (change) {
                AudioManager.AUDIOFOCUS_GAIN -> if (resumeAfterFocus) resume()
                AudioManager.AUDIOFOCUS_LOSS -> pause()
                else -> if (state.value.playing) { pause(); resumeAfterFocus = true }
            }
        }, timer)
        .build()

    /** A headset that is unplugged or switched off must not send the message to the room. */
    private val unplugged = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            pause()
            chosen = null
            refreshOutputs()
        }
    }
    private val devices = object : android.media.AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) = refreshOutputs()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) = refreshOutputs()
    }

    init {
        app.registerReceiver(unplugged, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        audio.registerAudioDeviceCallback(devices, timer)
        refreshOutputs()
    }

    /** Starts [file] at [fromMs]; [onEnd] says true when it was played to its end, false when it cannot be played. */
    fun play(key: String, file: File?, fromMs: Int = 0, onEnd: (ok: Boolean) -> Unit) {
        stop()
        this.onEnd = onEnd
        if (file == null) return failed(key)
        val next = MediaPlayer()
        player = next
        try {
            next.setAudioAttributes(ATTRIBUTES)
            next.setDataSource(file.path)
            next.setOnCompletionListener {
                stop()
                onEnd(true)
            }
            next.setOnErrorListener { _, what, extra ->
                Log.w(TAG, "playback error $what/$extra")
                failed(key)
                true
            }
            next.prepare()
            if (!route(next)) error("output not available")
            if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) error("sound is in use")
            if (fromMs > 0) next.seekTo(fromMs.toLong(), MediaPlayer.SEEK_CLOSEST)
            next.start()
            mutable.value = state.value.copy(
                key = key, playing = true, positionMs = fromMs, durationMs = next.duration.coerceAtLeast(0), failed = null,
            )
            tick()
            Log.i(TAG, "playing ${next.duration} ms from $fromMs, output ${state.value.output}")
        } catch (e: Exception) {
            Log.w(TAG, "playback failed: ${e.javaClass.simpleName}")
            failed(key)
        }
    }

    fun pause() {
        resumeAfterFocus = false
        val current = player ?: return
        if (!state.value.playing) return
        current.pause()
        timer.removeCallbacks(ticker)
        nearEar?.release()
        mutable.value = state.value.copy(playing = false, positionMs = current.currentPosition)
    }

    fun resume() {
        val current = player ?: return
        if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return
        resumeAfterFocus = false
        current.start()
        mutable.value = state.value.copy(playing = true)
        tick()
    }

    fun seekTo(ms: Int) {
        val current = player ?: return
        current.seekTo(ms.toLong(), MediaPlayer.SEEK_CLOSEST)
        mutable.value = state.value.copy(positionMs = ms)
    }

    /** Moves the sound, also while playing, without starting again. */
    fun useOutput(output: VoicemailOutput) {
        chosen = output
        refreshOutputs()
        nearEarFollows()
    }

    fun stop() {
        timer.removeCallbacks(ticker)
        nearEar?.release()
        resumeAfterFocus = false
        val had = player != null
        player?.release()
        player = null
        if (had) audio.abandonAudioFocusRequest(focus)
        mutable.value = state.value.copy(key = null, playing = false, positionMs = 0, durationMs = 0, failed = null)
    }

    /** The screen is gone for good. */
    fun close() {
        stop()
        runCatching { app.unregisterReceiver(unplugged) }
        audio.unregisterAudioDeviceCallback(devices)
    }

    private fun failed(key: String) {
        val tell = onEnd
        stop()
        mutable.value = state.value.copy(failed = key)
        tell(false)
    }

    private val ticker = Runnable { tick() }

    private fun tick() {
        val current = player ?: return
        nearEarFollows()
        mutable.value = state.value.copy(positionMs = current.currentPosition)
        timer.removeCallbacks(ticker)
        timer.postDelayed(ticker, TICK_MS)
    }

    @android.annotation.SuppressLint("WakelockTimeout") // Released on pause, stop and every other output.
    private fun nearEarFollows() {
        val wanted = state.value.playing && state.value.output == VoicemailOutput.EARPIECE
        if (wanted) nearEar?.acquire() else nearEar?.release()
    }

    private fun refreshOutputs() {
        val connected = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).mapNotNull { outputOf(it.type) }.toSet()
        val list = VoicemailOutput.entries.filter { it in connected }
        val output = chosen?.takeIf { it in connected } ?: defaultOutput(connected)
        mutable.value = state.value.copy(output = output, outputs = list)
        player?.let { if (!route(it)) pause() }
    }

    private fun route(target: MediaPlayer): Boolean {
        val wanted = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { outputOf(it.type) == state.value.output }
        // A phone without an earpiece (a tablet) has only its loudspeaker; then Android chooses.
        return wanted == null || target.setPreferredDevice(wanted)
    }

    internal companion object {
        private const val TAG = "EsVoicemail"
        private const val TICK_MS = 100L
        private val ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        fun outputOf(type: Int): VoicemailOutput? = when (type) {
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> VoicemailOutput.EARPIECE
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> VoicemailOutput.SPEAKER
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET -> VoicemailOutput.BLUETOOTH
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            -> VoicemailOutput.HEADSET
            else -> null
        }

        /** Never the loudspeaker unasked, unless the device has nothing else. */
        fun defaultOutput(connected: Set<VoicemailOutput>): VoicemailOutput =
            listOf(VoicemailOutput.HEADSET, VoicemailOutput.BLUETOOTH, VoicemailOutput.EARPIECE)
                .firstOrNull { it in connected } ?: VoicemailOutput.SPEAKER
    }
}
