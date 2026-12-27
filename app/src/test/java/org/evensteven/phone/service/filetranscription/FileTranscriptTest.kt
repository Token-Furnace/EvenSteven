package org.evensteven.phone.service.filetranscription

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** File transcription (#834): WAV reading and the checks before the model is touched. Audio is generated. */
class FileTranscriptTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun wav(samples: ShortArray, rate: Int = 8_000, channels: Int = 1, bits: Int = 16, format: Int = 1): ByteArray {
        val out = ByteBuffer.allocate(44 + samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        out.put("RIFF".toByteArray()).putInt(36 + samples.size * 2).put("WAVE".toByteArray())
        out.put("fmt ".toByteArray()).putInt(16).putShort(format.toShort()).putShort(channels.toShort())
        out.putInt(rate).putInt(rate * channels * 2).putShort((channels * 2).toShort()).putShort(bits.toShort())
        out.put("data".toByteArray()).putInt(samples.size * 2)
        samples.forEach { out.putShort(it) }
        return out.array()
    }

    private fun file(bytes: ByteArray): File = folder.newFile().apply { writeBytes(bytes) }

    private val tone = ShortArray(8_000) { (8_000 * sin(it * 0.3)).toInt().toShort() }

    private fun check(
        wav: File,
        supported: Boolean = true,
        modelReady: Boolean = true,
        callActive: Boolean = false,
        hot: Boolean = false,
    ) = precheckFile(wav, supported, modelReady, callActive, hot)

    private fun failed(reason: FileTranscript.Reason) = FileTranscript.Failed(reason)

    @Test
    fun soundGoesToTheEngine() = assertNull(check(file(wav(tone))))

    @Test
    fun silenceIsNoSpeechWithoutTheEngine() {
        assertEquals(FileTranscript.NoSpeech, check(file(wav(ShortArray(8_000)))))
        assertEquals(FileTranscript.NoSpeech, check(file(wav(ShortArray(0)))))
    }

    @Test
    fun eachGateGivesItsReason() {
        val sound = file(wav(tone))
        assertEquals(failed(FileTranscript.Reason.UNSUPPORTED), check(sound, supported = false))
        assertEquals(failed(FileTranscript.Reason.MODEL_MISSING), check(sound, modelReady = false))
        assertEquals(failed(FileTranscript.Reason.BUSY), check(sound, callActive = true))
        assertEquals(failed(FileTranscript.Reason.BUSY), check(sound, hot = true))
    }

    @Test
    fun whatIsNot16BitPcmIsRefused() {
        val bad = failed(FileTranscript.Reason.BAD_AUDIO)
        assertEquals(bad, check(file("not audio".toByteArray())))
        assertEquals(bad, check(file(wav(tone, bits = 8))))
        assertEquals("mu-law", bad, check(file(wav(tone, format = 7))))
        assertEquals(bad, check(File(folder.root, "absent.wav")))
    }

    @Test
    fun stereoIsAveragedAndACutOffFileKeepsWhatIsThere() {
        val stereo = WavAudio.parse(wav(shortArrayOf(100, 300, -50, -150), channels = 2))!!
        assertArrayEquals(shortArrayOf(200, -100), stereo.samples)
        val whole = wav(shortArrayOf(1, 2, 3))
        assertArrayEquals(shortArrayOf(1, 2), WavAudio.parse(whole.copyOf(whole.size - 2))!!.samples)
    }
}
