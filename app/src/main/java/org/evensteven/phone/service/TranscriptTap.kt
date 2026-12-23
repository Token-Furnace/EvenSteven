package org.evensteven.phone.service

import android.util.Log
import org.evensteven.phone.sip.PcmChunk
import org.evensteven.phone.sip.PcmChunkSink
import org.evensteven.phone.sip.PcmTapDirection
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap

/**
 * NPU-transcript spike sink above the engine port: per-direction PCM tap that
 * writes 16 kHz mono 16-bit WAV files into app-private storage while enabled.
 *
 * Debug aid: consumes the 16 kHz drain of the per-leg tap queue ([PcmChunkSink])
 * and turns it into WAVs, so the captured audio can be inspected offline. The
 * queue does the resampling; the WAV header is therefore honestly 16 kHz.
 * Filenames carry only the call token and the direction label (letters,
 * underscores and hyphens only - no numbers, no remote identity), never call
 * content. When [enabled] is false every entry point is inert: no files, no
 * directories, no I/O of any kind.
 */
class TranscriptTap(
    private val storageDir: File,
    private val enabled: () -> Boolean,
) : PcmChunkSink {

    private val startedCalls = ConcurrentHashMap.newKeySet<String>()
    private val writers = ConcurrentHashMap<String, TapWriter>()

    fun tapStarted(callKey: String) {
        if (!enabled()) return
        startedCalls.add(callKey)
    }

    override fun onChunk(chunk: PcmChunk) {
        if (!enabled()) return
        if (!startedCalls.contains(chunk.callKey)) return
        if (chunk.sampleCount == 0) return
        val key = keyOf(chunk.callKey, chunk.direction)
        var writer = writers[key]
        if (writer == null) {
            writer = LiveWriter.open(storageDir, chunk.callKey, chunk.direction) ?: DeadWriter
            writers[key] = writer
        }
        writer.write(chunk.samples)
    }

    fun tapStopped(callKey: String) {
        startedCalls.remove(callKey)
        PcmTapDirection.values().forEach { direction ->
            writers.remove(keyOf(callKey, direction))?.close()
        }
    }

    private fun keyOf(callKey: String, direction: PcmTapDirection): String =
        "$callKey\u0001${direction.name}"

    private interface TapWriter {
        fun write(samples: ShortArray)
        fun close()
    }

    private object DeadWriter : TapWriter {
        override fun write(samples: ShortArray) = Unit
        override fun close() = Unit
    }

    private class LiveWriter private constructor(
        private val file: File,
        private val out: FileOutputStream,
    ) : TapWriter {
        private var dataSize = 0
        private val lock = Any()

        override fun write(samples: ShortArray) {
            val buffer = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            samples.forEach { buffer.putShort(it) }
            synchronized(lock) {
                runCatching {
                    out.write(buffer.array())
                    out.flush()
                    dataSize += samples.size * 2
                }.onFailure { err ->
                    Log.w(TAG, "tap write failed category=" + err.javaClass.simpleName)
                }
            }
        }

        override fun close() {
            runCatching { out.close() }.onFailure { err ->
                Log.w(TAG, "tap close failed category=" + err.javaClass.simpleName)
            }
            // Close the WAV header on stop: patch RIFF/data sizes so the file
            // stays a readable WAV even though frames kept arriving until end.
            runCatching {
                RandomAccessFile(file, "rw").use { raf ->
                    raf.seek(4)
                    raf.write(intBytes(36 + dataSize))
                    raf.seek(40)
                    raf.write(intBytes(dataSize))
                }
            }.onFailure { err ->
                Log.w(TAG, "tap header failed category=" + err.javaClass.simpleName)
            }
        }

        companion object {
            private fun intBytes(value: Int): ByteArray =
                ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()

            fun open(storageDir: File, callKey: String, direction: PcmTapDirection): LiveWriter? {
                val name = sanitizeCallToken(callKey) + "-" + directionLabel(direction) + ".wav"
                val file = File(storageDir, name)
                return runCatching {
                    storageDir.mkdirs()
                    val out = FileOutputStream(file)
                    out.write(wavHeader())
                    out.flush()
                    LiveWriter(file, out)
                }.onFailure { err ->
                    Log.w(TAG, "tap open failed category=" + err.javaClass.simpleName)
                    null
                }.getOrNull()
            }

            private fun wavHeader(): ByteArray {
                val sampleRate = 16000
                val channels = 1
                val bitsPerSample = 16
                val blockAlign = channels * bitsPerSample / 8
                val byteRate = sampleRate * blockAlign
                val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
                header.put("RIFF".toByteArray(Charsets.US_ASCII))
                header.putInt(0) // riff size, patched on stop
                header.put("WAVE".toByteArray(Charsets.US_ASCII))
                header.put("fmt ".toByteArray(Charsets.US_ASCII))
                header.putInt(16)
                header.putShort(1) // PCM
                header.putShort(channels.toShort())
                header.putInt(sampleRate)
                header.putInt(byteRate)
                header.putShort(blockAlign.toShort())
                header.putShort(bitsPerSample.toShort())
                header.put("data".toByteArray(Charsets.US_ASCII))
                header.putInt(0) // data size, patched on stop
                return header.array()
            }

            private fun directionLabel(direction: PcmTapDirection): String = when (direction) {
                PcmTapDirection.NEAR -> "near"
                PcmTapDirection.FAR -> "far"
            }

            private fun sanitizeCallToken(callKey: String): String {
                val kept = callKey.filter { c -> c.isLetter() || c == '-' || c == '_' }
                return kept.ifEmpty { "call" }
            }
        }
    }

    companion object {
        private const val TAG = "TranscriptTap"
    }
}
