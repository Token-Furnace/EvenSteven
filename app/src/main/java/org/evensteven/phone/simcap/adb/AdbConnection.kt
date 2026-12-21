package org.evensteven.phone.simcap.adb

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Plain socket the connection runs over; [upgradeToTls] swaps in the TLS-wrapped streams after A_STLS. */
interface AdbTransport {
    var input: InputStream
    var output: OutputStream
    /** Run the client TLS handshake with the paired adb key; replace [input]/[output]. */
    fun upgradeToTls()
    fun close()
}

/**
 * Client side of an adb transport to the handset's own adbd (wireless debugging,
 * already paired: the TLS client certificate is the credential, so no A_AUTH
 * RSA exchange happens). Flow per AOSP protocol.md "TLS":
 *   -> CNXN(version, maxdata, "host::")
 *   <- STLS(version)         (adbd asks for TLS; if CNXN arrives instead the key is not authorised)
 *   -> STLS(version) ; TLS handshake
 *   <- CNXN(... features)
 * Then streams: -> OPEN(local, 0, "exec:cmd\0") <- OKAY(remote, local) <- WRTE... -> OKAY.
 */
class AdbConnection(private val transport: AdbTransport) {
    var maxPayload = AdbMessage.MAX_PAYLOAD; private set
    var banner: String = ""; private set
    private var skipChecksum = false
    private var nextLocalId = 1

    fun connect() {
        send(AdbMessage(AdbMessage.A_CNXN, AdbMessage.VERSION, AdbMessage.MAX_PAYLOAD, "host::\u0000".toByteArray()))
        var reply = AdbMessage.read(transport.input)
        when (reply.command) {
            AdbMessage.A_STLS -> {
                send(AdbMessage(AdbMessage.A_STLS, AdbMessage.STLS_VERSION, 0))
                transport.upgradeToTls()
                reply = AdbMessage.read(transport.input)
            }
            AdbMessage.A_AUTH -> throw AdbNotPairedException("adbd demanded legacy AUTH: this key is not paired")
        }
        if (reply.command != AdbMessage.A_CNXN) throw IOException("expected CNXN got ${reply}")
        maxPayload = minOf(reply.arg1, AdbMessage.MAX_PAYLOAD).coerceAtLeast(4096)
        skipChecksum = reply.arg0 >= AdbMessage.VERSION_SKIP_CHECKSUM
        banner = String(reply.data, Charsets.UTF_8).trimEnd('\u0000')
    }

    private fun send(m: AdbMessage) = AdbMessage.write(transport.output, m, withChecksum = !skipChecksum)

    /** Opens `service` (e.g. "exec:..."), returns a stream whose reads yield WRTE payloads until CLSE. */
    fun open(service: String): AdbStream {
        val local = nextLocalId++
        send(AdbMessage(AdbMessage.A_OPEN, local, 0, (service + "\u0000").toByteArray()))
        val ok = AdbMessage.read(transport.input, maxPayload)
        if (ok.command == AdbMessage.A_CLSE) throw IOException("service refused: $service")
        if (ok.command != AdbMessage.A_OKAY || ok.arg1 != local) throw IOException("expected OKAY got $ok")
        return AdbStream(local, ok.arg0)
    }

    inner class AdbStream(private val local: Int, private val remote: Int) {
        var closed = false; private set

        /** Next payload from the service, or null on clean close. */
        fun readChunk(): ByteArray? {
            while (true) {
                val m = AdbMessage.read(transport.input, maxPayload)
                when (m.command) {
                    AdbMessage.A_WRTE -> {
                        if (m.arg1 != local) continue
                        send(AdbMessage(AdbMessage.A_OKAY, local, remote))
                        return m.data
                    }
                    AdbMessage.A_CLSE -> { closed = true; return null }
                    AdbMessage.A_OKAY -> Unit
                    else -> throw IOException("unexpected $m")
                }
            }
        }

        fun write(data: ByteArray) {
            var o = 0
            while (o < data.size) {
                val n = minOf(maxPayload, data.size - o)
                send(AdbMessage(AdbMessage.A_WRTE, local, remote, data.copyOfRange(o, o + n)))
                o += n
            }
        }

        fun close() {
            if (closed) return
            closed = true
            runCatching { send(AdbMessage(AdbMessage.A_CLSE, local, remote)) }
        }
    }

    fun close() = transport.close()
}

class AdbNotPairedException(msg: String) : IOException(msg)
