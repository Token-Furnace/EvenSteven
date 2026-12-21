package org.evensteven.phone.simcap

import android.content.Context
import org.evensteven.phone.simcap.adb.AdbConnection
import org.evensteven.phone.simcap.adb.AdbNotPairedException
import org.evensteven.phone.simcap.adb.WirelessDebugPairing
import org.evensteven.phone.simcap.helper.CaptureHelperMain
import org.evensteven.phone.simcap.helper.FrameDecoder

/**
 * Launches [CaptureHelperMain] as shell uid over the app's own adb connection
 * and relays its frames. The adb `exec:` stream is binary-clean (no pty) and
 * authenticated by TLS, so no extra socket/port or token is exposed; closing
 * the stream (or the connection dying) stops the helper.
 */
class AdbHelperBackend(
    private val context: Context,
    private val pairing: WirelessDebugPairing,
    private val lastPort: () -> Int?,
    private val savePort: (Int) -> Unit,
    private val beforeConnect: () -> Unit = {},
) : CaptureBackend {

    override fun start(sink: CaptureBackend.Sink): CaptureBackend.Handle {
        beforeConnect()
        val conn = connect()
        val apk = context.applicationInfo.sourceDir
        val cmd = "exec:CLASSPATH=$apk app_process /system/bin --nice-name=es-simcap " + CaptureHelperMain::class.java.name
        val stream = try { conn.open(cmd) } catch (t: Throwable) { conn.close(); throw t }
        val thread = Thread({
            var err: Throwable? = null
            try {
                val dec = FrameDecoder()
                while (true) {
                    val chunk = stream.readChunk() ?: break
                    dec.feed(chunk).forEach(sink::onFrame)
                }
            } catch (t: Throwable) { err = t }
            runCatching { conn.close() }
            sink.onClosed(err)
        }, "simcap-reader").apply { isDaemon = true; start() }
        return object : CaptureBackend.Handle {
            override fun requestMix() { runCatching { stream.write(byteArrayOf('M'.code.toByte())) } }
            override fun stop() {
                runCatching { stream.write(byteArrayOf('Q'.code.toByte())) }
                runCatching { stream.close() }
                runCatching { conn.close() }
                thread.interrupt()
            }
        }
    }

    private fun connect(): AdbConnection {
        val cached = lastPort()
        if (cached != null) runCatching { return pairing.connect(cached) }.onFailure { if (it is AdbNotPairedException) throw it }
        val port = pairing.discoverConnectPort()
            ?: throw java.io.IOException("Wireless debugging is off or not on a trusted Wi-Fi network (no adb connect service found)")
        savePort(port)
        return pairing.connect(port)
    }
}
