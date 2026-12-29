package org.evensteven.phone.voicemail

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Decodes a carrier recording (AMR, AMR-WB or WAV) into a 16-bit PCM WAV file, the only form the
 * speech engine reads, with [LEAD_MS] of silence before it. Uses Android's own decoders; nothing leaves
 * the phone.
 */
internal object VoicemailAudio {
    /**
     * The speech engine needs a moment before the first word. Without it a message that begins to speak at
     * once lost or bent it: "Repaper boats" for "Three paper boats" (22 real messages, 2026-12-29).
     */
    const val LEAD_MS = 1_000

    private const val WAIT_US = 10_000L
    private const val STALL_MS = 10_000L

    @Throws(IOException::class)
    fun toWav(source: File, target: File) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(source.path)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IOException("no audio track")
            extractor.selectTrack(track)
            val input = extractor.getTrackFormat(track)
            codec = MediaCodec.createDecoderByType(input.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(input, null, null, 0)
            codec.start()
            RandomAccessFile(target, "rw").use { out ->
                out.setLength(0)
                out.write(ByteArray(HEADER_BYTES))
                val format = drain(extractor, codec, input, out)
                val bytes = (out.length() - HEADER_BYTES).toInt()
                out.seek(0)
                out.write(header(format.first, format.second, bytes))
            }
        } catch (e: RuntimeException) {
            // MediaCodec reports damaged input with several unchecked exceptions.
            throw IOException("not decoded: ${e.javaClass.simpleName}", e)
        } finally {
            runCatching { codec?.stop() }
            codec?.release()
            extractor.release()
        }
    }

    /** Writes every decoded frame to [out]; returns sample rate and channel count. */
    private fun drain(
        extractor: MediaExtractor,
        codec: MediaCodec,
        input: MediaFormat,
        out: RandomAccessFile,
    ): Pair<Int, Int> {
        var rate = input.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = input.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val info = MediaCodec.BufferInfo()
        var allSent = false
        var progressAt = System.nanoTime()
        while (true) {
            if (!allSent) {
                val slot = codec.dequeueInputBuffer(WAIT_US)
                if (slot >= 0) {
                    val size = extractor.readSampleData(codec.getInputBuffer(slot)!!, 0)
                    if (size < 0) {
                        codec.queueInputBuffer(slot, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        allSent = true
                    } else {
                        codec.queueInputBuffer(slot, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                    progressAt = System.nanoTime()
                }
            }
            val slot = codec.dequeueOutputBuffer(info, WAIT_US)
            if (slot == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                rate = codec.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                channels = codec.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else if (slot >= 0) {
                val bytes = ByteArray(info.size)
                codec.getOutputBuffer(slot)!!.apply { position(info.offset) }.get(bytes)
                // Only now is the real sample rate certain.
                if (out.filePointer == HEADER_BYTES.toLong()) out.write(ByteArray(rate * LEAD_MS / 1000 * channels * 2))
                out.write(bytes)
                codec.releaseOutputBuffer(slot, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return rate to channels
                progressAt = System.nanoTime()
            }
            if ((System.nanoTime() - progressAt) / 1_000_000 > STALL_MS) throw IOException("decoder stopped answering")
        }
    }

    private const val HEADER_BYTES = 44

    /** RIFF/WAVE header for 16-bit PCM. */
    internal fun header(rate: Int, channels: Int, dataBytes: Int): ByteArray =
        ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()).putInt(36 + dataBytes).put("WAVEfmt ".toByteArray()).putInt(16)
            putShort(1).putShort(channels.toShort()).putInt(rate).putInt(rate * channels * 2)
            putShort((channels * 2).toShort()).putShort(16)
            put("data".toByteArray()).putInt(dataBytes)
        }.array()
}
