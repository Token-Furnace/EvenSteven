package org.evensteven.phone.scamcallcheck

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * ES-PEI23 ENGINE: mock HTTP synthetic tests for ScamCallCheckHttpTransport
 * against a LOCAL fake server only (127.0.0.1 ServerSocket) - never the real
 * provider, no network egress. Made-up numbers only (555 fiction range).
 */
class ScamCallCheckHttpTransportTest {

    private class FakeServer(
        val port: Int,
        val hits: MutableList<String>,
        val headerLines: MutableList<String>,
        private val socket: ServerSocket,
        private val thread: Thread,
    ) {
        fun stop() {
            socket.close()
            thread.join(2_000)
        }
    }

    private fun fakeServer(body: String, code: Int = 200, redirect: String? = null): FakeServer {
        val hits = mutableListOf<String>()
        val headerLines = mutableListOf<String>()
        val socket = ServerSocket()
        socket.bind(java.net.InetSocketAddress("127.0.0.1", 0))
        val port = socket.localPort
        val thread = Thread {
            while (!socket.isClosed) {
                val client: Socket = try {
                    socket.accept()
                } catch (e: Exception) {
                    return@Thread
                }
                try {
                    val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.UTF_8))
                    val requestLine = reader.readLine() ?: continue
                    hits.add(requestLine)
                    var line = reader.readLine()
                    while (line != null && line.isNotBlank()) {
                        headerLines.add(line)
                        line = reader.readLine()
                    }
                    val out = client.getOutputStream()
                    if (redirect != null) {
                        out.write("HTTP/1.1 302 Found\r\nLocation: $redirect\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.UTF_8))
                    } else {
                        val bytes = body.toByteArray(Charsets.UTF_8)
                        out.write("HTTP/1.1 $code Reason\r\nContent-Length: ${bytes.size}\r\n\r\n".toByteArray(Charsets.UTF_8))
                        out.write(bytes)
                    }
                    out.flush()
                    client.close()
                } catch (e: Exception) {
                }
            }
        }
        thread.isDaemon = true
        thread.start()
        return FakeServer(port, hits, headerLines, socket, thread)
    }

    private fun oneShot(port: Int, digits: String, recheck: () -> Boolean = { true }): Pair<Int, String?> {
        val latch = CountDownLatch(1)
        var code = -1
        var b: String? = null
        val transport = ScamCallCheckHttpTransport("http://127.0.0.1:$port")
        transport.get(digits, { c, body ->
            code = c
            b = body
            latch.countDown()
        }, recheck)
        assertTrue(latch.await(10, TimeUnit.SECONDS))
        return code to b
    }

    @Test fun `get path digits only no query`() {
        val srv = fakeServer("""{"risk":{"level":"suspicious"}}""")
        try {
            val (code, b) = oneShot(srv.port, "12025550143")
            assertEquals(200, code)
            assertTrue(b?.contains("suspicious") == true)
            assertEquals(1, srv.hits.size)
            assertTrue(srv.hits[0].startsWith("GET /api/number/12025550143 "))
        } finally {
            srv.stop()
        }
    }

    @Test fun `no custom headers set by the adapter`() {
        val srv = fakeServer("{}")
        try {
            oneShot(srv.port, "12025550143")
            assertEquals(1, srv.hits.size)
            val bad = srv.headerLines.filter {
                val name = it.substringBefore(':').trim()
                name.equals("Authorization", ignoreCase = true) ||
                    name.equals("X-API-Key", ignoreCase = true)
            }
            assertTrue("custom auth headers sent: $bad", bad.isEmpty())
            // Android's default User-Agent would name the phone model.
            assertEquals(
                listOf("EvenSteven (Android)"),
                srv.headerLines.filter { it.startsWith("User-Agent:", ignoreCase = true) }.map { it.substringAfter(':').trim() }
            )
        } finally {
            srv.stop()
        }
    }

    @Test fun `a listener that throws does not end the lookup thread`() {
        val srv = fakeServer("{}")
        val uncaught = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught.set(e) }
        try {
            val transport = ScamCallCheckHttpTransport("http://127.0.0.1:${srv.port}")
            transport.get("12025550143", { _, _ -> throw IllegalStateException("test") }) { true }
            val second = java.util.concurrent.CountDownLatch(1)
            transport.get("12025550143", { _, _ -> second.countDown() }) { true }
            assertTrue(second.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(null, uncaught.get())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before)
            srv.stop()
        }
    }

    @Test fun `http error codes unavailable without body parse`() {
        for (code in listOf(400, 404, 500)) {
            val srv = fakeServer("""{"error":"x"}""", code = code)
            try {
                val (c, b) = oneShot(srv.port, "12025550143")
                assertEquals(code, c)
                assertNull(b)
                assertEquals(1, srv.hits.size)
            } finally {
                srv.stop()
            }
        }
    }

    @Test fun `connection refused unavailable exactly once`() {
        val probe = ServerSocket()
        probe.bind(java.net.InetSocketAddress("127.0.0.1", 0))
        val port = probe.localPort
        probe.close()
        val latch = CountDownLatch(1)
        var calls = 0
        val transport = ScamCallCheckHttpTransport("http://127.0.0.1:$port")
        transport.get("12025550143", { _, _ ->
            calls++
            latch.countDown()
        }, { true })
        assertTrue(latch.await(10, TimeUnit.SECONDS))
        assertEquals(1, calls)
    }

    @Test fun `hostile digits never reach the server`() {
        val srv = fakeServer("{}")
        try {
            val (c, _) = oneShot(srv.port, "12025550143#report")
            assertEquals(400, c)
            assertEquals(0, srv.hits.size)
        } finally {
            srv.stop()
        }
    }

    @Test fun `redirect not followed digits stay local`() {
        val srv = fakeServer("{}", redirect = "http://evil.example.invalid/x")
        try {
            val (c, _) = oneShot(srv.port, "12025550143")
            assertEquals(302, c)
            assertEquals(1, srv.hits.size)
        } finally {
            srv.stop()
        }
    }

    @Test fun `oversized body unavailable bounded`() {
        val big = "x".repeat(200_000)
        val srv = fakeServer(big)
        try {
            val (c, b) = oneShot(srv.port, "12025550143")
            assertTrue(c == -1 || c != 200)
            assertNull(b)
        } finally {
            srv.stop()
        }
    }

    @Test fun `recheck false immediately before GET zero transmission exactly once`() {
        val srv = fakeServer("{}")
        try {
            val latch = CountDownLatch(1)
            var calls = 0
            val transport = ScamCallCheckHttpTransport("http://127.0.0.1:${srv.port}")
            transport.get("12025550143", { _, _ ->
                calls++
                latch.countDown()
            }, { false })
            assertTrue(latch.await(10, TimeUnit.SECONDS))
            assertEquals(1, calls)
            Thread.sleep(200)
            assertEquals(0, srv.hits.size)
        } finally {
            srv.stop()
        }
    }

    @Test fun `an Error while fetching is an unavailable lookup and not a crash`() {
        val latch = CountDownLatch(1)
        var code = 0
        ScamCallCheckHttpTransport("http://127.0.0.1:1").get("12025550143", { c, _ ->
            code = c
            latch.countDown()
        }, { throw OutOfMemoryError("synthetic") })
        assertTrue("the answer must still be reported", latch.await(10, TimeUnit.SECONDS))
        assertEquals(-1, code)
    }

    @Test fun `onResponse exactly once from any thread`() {
        val srv = fakeServer("{}")
        try {
            val latch = CountDownLatch(1)
            val calls = java.util.concurrent.atomic.AtomicInteger()
            val transport = ScamCallCheckHttpTransport("http://127.0.0.1:${srv.port}")
            val t = Thread {
                transport.get("12025550143", { _, _ ->
                    calls.incrementAndGet()
                    latch.countDown()
                }, { true })
            }.apply { isDaemon = true }
            t.start()
            assertTrue(latch.await(10, TimeUnit.SECONDS))
            t.join(5_000)
            Thread.sleep(100)
            assertEquals(1, calls.get())
            assertEquals(1, srv.hits.size)
        } finally {
            srv.stop()
        }
    }
}
