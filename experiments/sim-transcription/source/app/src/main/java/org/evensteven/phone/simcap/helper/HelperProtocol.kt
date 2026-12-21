package org.evensteven.phone.simcap.helper

import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Framing between the shell-uid capture helper (stdout of `app_process`, carried
 * by an adb `exec:` stream) and the app. Android-free so both sides and the unit
 * tests share it.
 *
 * Frame = magic u32 'SCP1' | type u8 | side u8 | reserved u16 | length u32 | payload (all big endian, 12 byte header).
 * HELLO payload = sampleRate u32 | sourceMask u8 (see [AudioSourcePlan]) | reserved 3 bytes.
 * PCM payload = signed 16-bit little-endian mono samples.
 * STATUS / ERROR payload = UTF-8 text. END = empty.
 */
enum class FrameType(val code: Int) { HELLO(1), PCM(2), STATUS(3), ERROR(4), END(5);
    companion object { fun of(c: Int) = entries.firstOrNull { it.code == c } }
}

/** Which party a PCM frame belongs to. DOWNLINK = far end; UPLINK = this phone's user; MIX = both (VOICE_CALL). */
enum class Side(val code: Int) { FAR(0), NEAR(1), MIX(2);
    companion object { fun of(c: Int) = entries.firstOrNull { it.code == c } }
}

class HelperFrame(val type: FrameType, val side: Side, val payload: ByteArray) {
    fun samples(): ShortArray {
        val bb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        return ShortArray(payload.size / 2) { bb.short }
    }
    fun text(): String = String(payload, Charsets.UTF_8)
    fun helloRate(): Int = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN).int
    fun helloSources(): Int = payload[4].toInt() and 0xff
}

object HelperProtocol {
    const val MAGIC = 0x53435031
    const val HEADER = 12
    const val MAX_PAYLOAD = 64 * 1024

    fun encode(type: FrameType, side: Side, payload: ByteArray): ByteArray {
        require(payload.size <= MAX_PAYLOAD)
        return ByteBuffer.allocate(HEADER + payload.size).order(ByteOrder.BIG_ENDIAN)
            .putInt(MAGIC).put(type.code.toByte()).put(side.code.toByte()).putShort(0)
            .putInt(payload.size).put(payload).array()
    }

    fun hello(sampleRate: Int, sourceMask: Int) = encode(
        FrameType.HELLO, Side.MIX,
        ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putInt(sampleRate).put(sourceMask.toByte()).array()
    )

    fun pcm(side: Side, samples: ShortArray, count: Int = samples.size): ByteArray {
        val bb = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) bb.putShort(samples[i])
        return encode(FrameType.PCM, side, bb.array())
    }

    fun text(type: FrameType, s: String) = encode(type, Side.MIX, s.toByteArray(Charsets.UTF_8))
    fun end() = encode(FrameType.END, Side.MIX, ByteArray(0))

    fun write(out: OutputStream, frame: ByteArray) { out.write(frame); out.flush() }
}

/** Incremental decoder: feed arbitrary chunks, get complete frames. Throws on a corrupt stream. */
class FrameDecoder {
    private var buf = ByteArray(0)

    fun feed(chunk: ByteArray, len: Int = chunk.size): List<HelperFrame> {
        buf += chunk.copyOf(len)
        val out = ArrayList<HelperFrame>()
        while (buf.size >= HelperProtocol.HEADER) {
            val bb = ByteBuffer.wrap(buf).order(ByteOrder.BIG_ENDIAN)
            if (bb.int != HelperProtocol.MAGIC) throw IOException("helper stream: bad magic")
            val type = FrameType.of(bb.get().toInt() and 0xff) ?: throw IOException("helper stream: bad type")
            val side = Side.of(bb.get().toInt() and 0xff) ?: throw IOException("helper stream: bad side")
            bb.short
            val n = bb.int
            if (n < 0 || n > HelperProtocol.MAX_PAYLOAD) throw IOException("helper stream: bad length $n")
            if (buf.size < HelperProtocol.HEADER + n) break
            out += HelperFrame(type, side, buf.copyOfRange(HelperProtocol.HEADER, HelperProtocol.HEADER + n))
            buf = buf.copyOfRange(HelperProtocol.HEADER + n, buf.size)
        }
        return out
    }
}
