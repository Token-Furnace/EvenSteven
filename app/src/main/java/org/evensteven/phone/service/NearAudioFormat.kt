package org.evensteven.phone.service

import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * File format of a saved own side (#834): a header, then frames that are each
 * encrypted and authenticated with AES-256-GCM (NIST SP 800-38D). An app kill
 * therefore loses at most the frame being filled.
 *
 * Every file has its own key, derived from the store key and the random salt in
 * the header, so the frame number can be the nonce without ever repeating under
 * one key. The nonce and the authenticated header, number and type make a frame
 * that was changed, reordered, dropped or taken from another file unreadable. A
 * missing end shows by the missing [END] frame.
 */
internal object NearAudioFormat {
    const val SAMPLE_RATE = 16_000
    const val FRAME_SAMPLES = SAMPLE_RATE

    const val AUDIO = 1
    const val GAP = 2
    const val END = 3

    val MAGIC = byteArrayOf('E'.code.toByte(), 'S'.code.toByte(), 'N'.code.toByte(), 'A'.code.toByte(), 1)
    const val SALT_BYTES = 32
    val HEADER_BYTES = MAGIC.size + SALT_BYTES
    const val TAG_BYTES = 16

    /** Length and type in front of the encrypted part. */
    const val PREFIX_BYTES = 5
    const val MAX_SEALED_BYTES = Long.SIZE_BYTES + FRAME_SAMPLES * Short.SIZE_BYTES + TAG_BYTES
    const val MAX_FRAME_BYTES = PREFIX_BYTES + MAX_SEALED_BYTES

    fun fileKey(storeKey: ByteArray, header: ByteArray): SecretKeySpec {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(storeKey, "HmacSHA256"))
        return SecretKeySpec(mac.doFinal(header), "AES")
    }

    fun cipher(mode: Int, key: SecretKeySpec, header: ByteArray, index: Int, type: Int): Cipher {
        val nonce = ByteBuffer.allocate(12).putInt(0).putLong(index.toLong()).array()
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(TAG_BYTES * 8, nonce))
            updateAAD(header)
            updateAAD(ByteBuffer.allocate(8).putInt(index).putInt(type).array())
        }
    }
}

/** Appends frames. A failed write leaves the file as it was before that frame. Not thread-safe. */
internal class NearAudioFileWriter(file: File, storeKey: ByteArray) : Closeable {
    private val header = NearAudioFormat.MAGIC +
        ByteArray(NearAudioFormat.SALT_BYTES).also { SecureRandom().nextBytes(it) }
    private val key = NearAudioFormat.fileKey(storeKey, header)
    private val out = RandomAccessFile(file, "rw")
    private var index = 0

    init {
        try {
            out.setLength(0)
            out.write(header)
        } catch (e: IOException) {
            out.close()
            throw e
        }
    }

    fun audio(tMs: Long, samples: ShortArray, count: Int) {
        val plain = ByteBuffer.allocate(Long.SIZE_BYTES + count * Short.SIZE_BYTES).putLong(tMs)
        plain.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(samples, 0, count)
        frame(NearAudioFormat.AUDIO, plain.array())
    }

    fun gap(fromMs: Long, toMs: Long) =
        frame(NearAudioFormat.GAP, ByteBuffer.allocate(16).putLong(fromMs).putLong(toMs).array())

    fun end() {
        frame(NearAudioFormat.END, ByteArray(0))
        out.fd.sync()
    }

    private fun frame(type: Int, plain: ByteArray) {
        val sealed = NearAudioFormat.cipher(Cipher.ENCRYPT_MODE, key, header, index, type).doFinal(plain)
        val frame = ByteBuffer.allocate(NearAudioFormat.PREFIX_BYTES + sealed.size)
            .putInt(sealed.size).put(type.toByte()).put(sealed)
        val start = out.filePointer
        try {
            out.write(frame.array())
        } catch (e: IOException) {
            out.setLength(start)
            out.seek(start)
            throw e
        }
        index += 1
    }

    override fun close() = out.close()
}

/** The file was changed, or is not one of ours: nothing after this point can be trusted. */
internal class NearAudioDamaged(why: String) : IOException(why)

internal sealed interface NearAudioFrame {
    class Audio(val tMs: Long, val samples: ShortArray) : NearAudioFrame {
        val endMs: Long get() = tMs + samples.size * 1000L / NearAudioFormat.SAMPLE_RATE
    }

    class Gap(val tMs: Long, val endMs: Long) : NearAudioFrame
}

/**
 * Reads the frames in order. [closedProperly] says that the writer finished
 * this file, so that a missing end is damage and not an app kill.
 */
internal class NearAudioFileReader(
    file: File,
    storeKey: ByteArray,
    private val closedProperly: Boolean,
) : Closeable {
    private val input = DataInputStream(file.inputStream().buffered())
    private val header = ByteArray(NearAudioFormat.HEADER_BYTES)
    private val key: SecretKeySpec
    private var index = 0
    private var ended = false

    /** The app died while writing: the last moments are missing. */
    var cutShort = false
        private set

    init {
        try {
            try {
                input.readFully(header)
            } catch (_: EOFException) {
                throw NearAudioDamaged("no header")
            }
            if (!header.copyOf(NearAudioFormat.MAGIC.size).contentEquals(NearAudioFormat.MAGIC)) {
                throw NearAudioDamaged("unknown header")
            }
            key = NearAudioFormat.fileKey(storeKey, header)
        } catch (e: IOException) {
            input.close()
            throw e
        }
    }

    /** Null at the end. */
    fun next(): NearAudioFrame? {
        if (ended) return null
        val type: Int
        val sealed: ByteArray
        try {
            val size = input.readInt()
            type = input.readUnsignedByte()
            if (size !in NearAudioFormat.TAG_BYTES..NearAudioFormat.MAX_SEALED_BYTES) {
                throw NearAudioDamaged("frame size")
            }
            sealed = ByteArray(size).also(input::readFully)
        } catch (_: EOFException) {
            if (closedProperly) throw NearAudioDamaged("end is missing")
            cutShort = true
            ended = true
            return null
        }
        val plain = try {
            ByteBuffer.wrap(
                NearAudioFormat.cipher(Cipher.DECRYPT_MODE, key, header, index, type).doFinal(sealed),
            )
        } catch (_: GeneralSecurityException) {
            throw NearAudioDamaged("frame $index")
        }
        index += 1
        return when (type) {
            NearAudioFormat.AUDIO -> {
                val tMs = plain.long
                val pcm = plain.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                NearAudioFrame.Audio(tMs, ShortArray(pcm.remaining()).also { pcm.get(it) })
            }
            NearAudioFormat.GAP -> NearAudioFrame.Gap(plain.long, plain.long)
            NearAudioFormat.END -> {
                ended = true
                if (input.read() != -1) throw NearAudioDamaged("data after the end")
                null
            }
            else -> throw NearAudioDamaged("frame type")
        }
    }

    override fun close() = input.close()
}
