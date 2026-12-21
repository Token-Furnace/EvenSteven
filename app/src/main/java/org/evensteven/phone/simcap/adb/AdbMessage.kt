package org.evensteven.phone.simcap.adb

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * ADB transport message (AOSP packages/modules/adb/protocol.md, adb.h):
 * 24-byte little-endian header {command, arg0, arg1, data_length, data_check, magic=command^0xffffffff}
 * followed by data_length payload bytes.
 */
class AdbMessage(val command: Int, val arg0: Int, val arg1: Int, val data: ByteArray = ByteArray(0)) {
    override fun toString() = "AdbMessage(${commandName(command)} $arg0 $arg1 len=${data.size})"

    companion object {
        const val A_SYNC = 0x434e5953
        const val A_CNXN = 0x4e584e43
        const val A_AUTH = 0x48545541
        const val A_OPEN = 0x4e45504f
        const val A_OKAY = 0x59414b4f
        const val A_CLSE = 0x45534c43
        const val A_WRTE = 0x45545257
        const val A_STLS = 0x534c5453

        const val VERSION = 0x01000000
        const val VERSION_SKIP_CHECKSUM = 0x01000001
        const val STLS_VERSION = 0x01000000
        /** Max payload we advertise; adbd may lower it in its CNXN reply. */
        const val MAX_PAYLOAD = 1024 * 1024
        const val HEADER_SIZE = 24

        fun commandName(c: Int) = when (c) {
            A_SYNC -> "SYNC"; A_CNXN -> "CNXN"; A_AUTH -> "AUTH"; A_OPEN -> "OPEN"
            A_OKAY -> "OKAY"; A_CLSE -> "CLSE"; A_WRTE -> "WRTE"; A_STLS -> "STLS"
            else -> "0x" + Integer.toHexString(c)
        }

        fun checksum(data: ByteArray): Int {
            var s = 0
            for (b in data) s += b.toInt() and 0xff
            return s
        }

        fun encode(m: AdbMessage, withChecksum: Boolean = true): ByteArray {
            val bb = ByteBuffer.allocate(HEADER_SIZE + m.data.size).order(ByteOrder.LITTLE_ENDIAN)
            bb.putInt(m.command).putInt(m.arg0).putInt(m.arg1).putInt(m.data.size)
                .putInt(if (withChecksum) checksum(m.data) else 0).putInt(m.command xor -1)
            bb.put(m.data)
            return bb.array()
        }

        /** Reads one message. Validates magic, size cap, and the checksum when it is non-zero. */
        fun read(input: InputStream, maxPayload: Int = MAX_PAYLOAD): AdbMessage {
            val h = ByteBuffer.wrap(PairingProtocol.readFully(input, HEADER_SIZE)).order(ByteOrder.LITTLE_ENDIAN)
            val cmd = h.int; val a0 = h.int; val a1 = h.int
            val len = h.int; val chk = h.int; val magic = h.int
            if (magic != (cmd xor -1)) throw IOException("bad adb magic for ${commandName(cmd)}")
            if (len < 0 || len > maxPayload) throw IOException("adb payload $len exceeds $maxPayload")
            val data = if (len == 0) ByteArray(0) else PairingProtocol.readFully(input, len)
            if (chk != 0 && chk != checksum(data)) throw IOException("bad adb checksum")
            return AdbMessage(cmd, a0, a1, data)
        }

        fun write(out: OutputStream, m: AdbMessage, withChecksum: Boolean = true) {
            out.write(encode(m, withChecksum))
            out.flush()
        }
    }
}
