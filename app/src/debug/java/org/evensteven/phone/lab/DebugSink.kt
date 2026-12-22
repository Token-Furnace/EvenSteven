package org.evensteven.phone.lab

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import java.io.File
import kotlin.math.PI
import kotlin.math.sin

/**
 * "Debug sink" row of the in-call route picker: #845 lab file audio, switched
 * on during the call instead of armed over adb before it. Offered only for an
 * outgoing SIP call to the PBX echo test. Files move over adb with
 * `scripts/lab-wav-verify.sh push|pull`; the app opens no socket for this.
 *
 * The release source set has a stub with the same functions, so none of this
 * is compiled into a release build (scripts/check_lab_absent.py checks it).
 */
object DebugSink {
    const val SOURCE_NAME = "debug-sink-source.wav"
    const val RECORD_NAME = "debug-sink-downlink.wav"
    private const val ACCOUNT_LABEL = "debug-sink"
    private const val RATE = 8_000

    fun offered(callId: String): Boolean = DebugSinkPort.current?.canSwitch(callId) == true

    /** Called before another route is applied; does nothing when the sink is off. */
    fun leave(callId: String) {
        DebugSinkPort.current?.switchOff(callId)
    }

    /** The pushed source WAV, or a generated tone when none (or a broken one) is there. */
    fun config(filesDir: File): LabAudioConfig {
        val dir = File(filesDir, LabWav.LAB_DIR).apply { mkdirs() }.canonicalFile
        val source = File(dir, SOURCE_NAME)
        if (LabWav.durationMs(source) == null) source.writeBytes(testTone())
        return LabAudioConfig(
            accountId = ACCOUNT_LABEL,
            sourcePath = source.path,
            loop = true,
            recordPath = File(dir, RECORD_NAME).path,
        )
    }

    /** Three seconds of 440 Hz in uneven bursts, so a recording can be aligned with it. */
    internal fun testTone(): ByteArray {
        val samples = RATE * 3
        val data = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val ms = i * 1000 / RATE
            val on = ms in 0..299 || ms in 500..1299 || ms in 1800..2199
            val value = if (on) (sin(2 * PI * 440 * i / RATE) * 11_000).toInt() else 0
            data[2 * i] = value.toByte()
            data[2 * i + 1] = (value shr 8).toByte()
        }
        return LabWav.wavHeader(dataSize = data.size, rate = RATE, channels = 1, bits = 16) + data
    }

    @Composable
    fun Row(callId: String, active: Boolean, onDone: () -> Unit) {
        val filesDir = LocalContext.current.filesDir
        val shape = RoundedCornerShape(14.dp)
        Surface(
            shape = shape,
            color = if (active) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerHigh
            },
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape)
                .clickable {
                    if (!active) DebugSinkPort.current?.switchOn(callId, config(filesDir))
                    onDone()
                }
                .testTag("incall_audio_route_option_debug_sink")
        ) {
            Text(
                text = "Debug sink (WAV file)",
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)
            )
        }
    }
}
