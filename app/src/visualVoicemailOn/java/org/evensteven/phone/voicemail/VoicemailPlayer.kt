package org.evensteven.phone.voicemail

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.util.Log
import java.io.File

/**
 * Plays one message. Private by default: a connected headset, otherwise the earpiece. The
 * loudspeaker is used only when the user asks for it.
 */
class VoicemailPlayer(context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private var player: MediaPlayer? = null

    fun play(file: File, loudspeaker: Boolean, onEnd: (ok: Boolean) -> Unit) {
        stop()
        val outputs = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val wanted = if (loudspeaker) {
            outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        } else {
            outputs.firstOrNull { it.type in HEADSETS }
                ?: outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
        }
        val next = MediaPlayer()
        player = next
        try {
            next.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            next.setDataSource(file.path)
            if (wanted != null && !next.setPreferredDevice(wanted)) error("output not available")
            next.setOnCompletionListener { stop(); onEnd(true) }
            next.setOnErrorListener { _, what, extra ->
                Log.w(TAG, "playback error $what/$extra")
                stop()
                onEnd(false)
                true
            }
            next.prepare()
            next.start()
            Log.i(TAG, "playing ${next.duration} ms, wanted output ${wanted?.type}, used ${next.routedDevice?.type}")
        } catch (e: Exception) {
            Log.w(TAG, "playback failed: ${e.javaClass.simpleName}")
            stop()
            onEnd(false)
        }
    }

    fun stop() {
        player?.release()
        player = null
    }

    private companion object {
        const val TAG = "EsVoicemail"
        val HEADSETS = setOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET,
        )
    }
}
