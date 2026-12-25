package org.evensteven.phone.scamcallcheck

import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckEngine
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckListener
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckLookup
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * ES-PEI23 ENGINE queue-cancel acceptance (board 07:04Z finding 2) against a
 * LOCAL slow fake server only (127.0.0.1) - never the real provider, no egress.
 * Made-up numbers only (555 fiction range); never real caller numbers.
 */
class ScamCallCheckQueueCancelTest {

    private class Capture : ScamCallCheckListener {
        val results = mutableListOf<String>()
        val unavailable = mutableListOf<String>()
        override fun onLookupResult(callId: String, lookup: ScamCallCheckLookup) { results.add(callId) }
        override fun onLookupUnavailable(callId: String) { unavailable.add(callId) }
    }

    @Test
    fun `queued behind slow first end before fetch zero transmission second`() {
        val accepts = AtomicInteger()
        val firstDone = CountDownLatch(1)
        val socket = ServerSocket()
        socket.bind(java.net.InetSocketAddress("127.0.0.1", 0))
        val port = socket.localPort
        val thread = Thread {
            while (!socket.isClosed) {
                val client: Socket = try { socket.accept() } catch (e: Exception) { return@Thread }
                accepts.incrementAndGet()
                try {
                    val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.UTF_8))
                    reader.readLine()
                    Thread.sleep(800) // slow first lookup holds the executor
                    val body = """{"phoneNumber":{"e164":"+12025550143","digits":"12025550143"},"risk":{"level":"suspicious"},"community":{"reportCount":7}}"""
                    val bytes = body.toByteArray(Charsets.UTF_8)
                    val out = client.getOutputStream()
                    out.write("HTTP/1.1 200 Reason\r\nContent-Length: ${bytes.size}\r\n\r\n".toByteArray(Charsets.UTF_8))
                    out.write(bytes)
                    out.flush()
                    client.close()
                    firstDone.countDown()
                } catch (e: Exception) { }
            }
        }
        thread.isDaemon = true
        thread.start()

        val transport = ScamCallCheckHttpTransport(baseUrl = "http://127.0.0.1:$port")
        val engine = ScamCallCheckEngine(transport = transport, transmission = { true }, logCategory = {})
        val cap1 = Capture()
        val cap2 = Capture()
        engine.startLookup("call-slow-1", "12025550143", cap1, { true })
        // second call queued behind the slow first; ends before its fetch runs
        engine.startLookup("call-slow-2", "12025550144", cap2, { false })
        engine.endCall("call-slow-2", 0L)
        firstDone.await(5, TimeUnit.SECONDS)
        Thread.sleep(300)
        socket.close()
        thread.join(2_000)
        assertEquals(1, accepts.get()) // revoked/ended second: zero transmission
        engine.endCall("call-slow-1", 0L)
    }
}
