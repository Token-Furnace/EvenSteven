package org.evensteven.remotecontrol

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Adversarial (robustness) tests for the #489 W1 loopback transport pipeline/server.
 *
 * These are NEW tests only; RemoteControlTransportTest.kt is untouched. The Ed25519
 * fixture and the client frame helpers mirror RemoteControlTransportTest.kt but are
 * copied privately here so the existing fixture cannot drift under these tests.
 *
 * Server-side facts these tests pin down (see branch feat/issue489-transport-local):
 *  - FrameReadResult.FrameTooLarge / EmptyFrame / TruncatedFrame / EndOfStream all
 *    break that connection loop; only Ok continues the connection.
 *  - The pipeline never throws; malformed JSON -> INVALID_PAYLOAD, handler Error with
 *    a non-schema code -> INTERNAL with the handler message preserved, and a handler
 *    that throws any Throwable -> INTERNAL "handler failed".
 *  - Guard/pipeline/idempotency/nonces/audit are in-memory per instance; a new
 *    pipeline+guard re-executes an identical envelope even if the nonce is a replay
 *    for the old instance UNLESS a persisted handled-command store is wired (#854):
 *    with a store, a restart seeds the ledgers and the identical envelope is refused
 *    inside the TTL (case 9 flipped), while the default no-store seam keeps the old
 *    in-memory re-execute-once semantics for tests that construct the guard directly.
 */
class RemoteControlTransportAdversarialTest {

    private val servers = mutableListOf<RemoteControlLoopbackServer>()

    @After
    fun tearDown() {
        for (s in servers) {
            try { s.stop() } catch (_: Throwable) {}
        }
        servers.clear()
    }

    // ------------------------------------------------------------------
    // Fixture (mirrors RemoteControlTransportTest.makeFixture / signEnvelope)
    // ------------------------------------------------------------------

    private class Fixture(
        val keyId: String,
        val privateKey: PrivateKey,
        val publicKeyX509: ByteArray,
        val clock: AtomicLong,
        val maxSkewMs: Long,
    ) {
        val verifier: Ed25519SignatureVerifier =
            Ed25519SignatureVerifier(mapOf(keyId to publicKeyX509))

        fun newGuard(
            nonceTtlMs: Long = 120_000L,
            idempotencyTtlMs: Long = 300_000L,
        ): RemoteControlEnvelopeGuard =
            RemoteControlEnvelopeGuard(
                verifier = verifier,
                clockMs = { clock.get() },
                maxSkewMs = maxSkewMs,
                nonceTtlMs = nonceTtlMs,
                idempotencyTtlMs = idempotencyTtlMs,
            )
    }

    private fun makeFixture(maxSkewMs: Long = 60_000L): Fixture {
        val kpg = KeyPairGenerator.getInstance("Ed25519")
        val kp = kpg.generateKeyPair()
        return Fixture(
            keyId = "key-1",
            privateKey = kp.private,
            publicKeyX509 = kp.public.encoded,
            clock = AtomicLong(1_700_000_000_000L),
            maxSkewMs = maxSkewMs,
        )
    }

    private fun signEnvelope(
        fx: Fixture,
        requestId: String = "req-1",
        timestampMs: Long = fx.clock.get(),
        nonce: String = "nonce-1",
        action: String = "ping",
        targetNumber: String? = "+15550199",
        payloadCanonicalJson: String = "{\"source\":\"test\"}",
    ): RemoteControlEnvelope {
        val unsigned = RemoteControlEnvelope(
            requestId = requestId,
            timestampMs = timestampMs,
            nonce = nonce,
            keyId = fx.keyId,
            action = action,
            targetNumber = targetNumber,
            payloadCanonicalJson = payloadCanonicalJson,
            signatureBase64 = "",
        )
        val sig = Signature.getInstance("Ed25519")
        sig.initSign(fx.privateKey)
        sig.update(unsigned.canonicalSigningPayload())
        return unsigned.copy(signatureBase64 = Base64.getEncoder().encodeToString(sig.sign()))
    }

    private fun newPipeline(
        fx: Fixture,
        guard: RemoteControlEnvelopeGuard,
        audit: RemoteControlAuditRingBuffer,
        handler: RemoteControlRequestHandler,
        clockMs: () -> Long = { fx.clock.get() },
        enabled: () -> Boolean = { true },
        responseCacheTtlMs: Long = 300_000L,
    ): RemoteControlPipeline =
        RemoteControlPipeline(
            guard = guard,
            audit = audit,
            handler = handler,
            transport = RemoteControlTransport.ADB_LOOPBACK,
            peerLabel = "adversarial-peer",
            enabled = enabled,
            clockMs = clockMs,
            responseCacheTtlMs = responseCacheTtlMs,
        )

    private fun startServer(pipeline: RemoteControlPipeline): RemoteControlLoopbackServer {
        val s = RemoteControlLoopbackServer(pipeline, port = 0)
        assertTrue("loopback server failed to start", s.start())
        servers.add(s)
        return s
    }

    // ------------------------------------------------------------------
    // Client helpers (mirror sendFrame/readFrame from RemoteControlTransportTest)
    // ------------------------------------------------------------------

    private sealed class ReadResult {
        data class Frame(val bytes: ByteArray) : ReadResult()
        object Eof : ReadResult()
    }

    private fun frameWithPayload(payload: ByteArray): ByteArray {
        val frame = ByteArray(4 + payload.size)
        frame[0] = ((payload.size shr 24) and 0xFF).toByte()
        frame[1] = ((payload.size shr 16) and 0xFF).toByte()
        frame[2] = ((payload.size shr 8) and 0xFF).toByte()
        frame[3] = (payload.size and 0xFF).toByte()
        System.arraycopy(payload, 0, frame, 4, payload.size)
        return frame
    }

    private fun sendFrame(out: OutputStream, payload: ByteArray) {
        val frame = frameWithPayload(payload)
        out.write(frame, 0, frame.size)
        out.flush()
    }

    /** Reads one frame; returns Eof if the server closed the connection. */
    private fun readFrameOrEof(socket: Socket): ReadResult {
        val input = socket.getInputStream()
        val header = ByteArray(4)
        val headerRead = readFullyOrEof(input, header)
        if (headerRead == 0) return ReadResult.Eof
        if (headerRead < 4) throw AssertionError("partial frame header: $headerRead of 4 bytes")
        val size = ((header[0].toInt() and 0xFF) shl 24) or
            ((header[1].toInt() and 0xFF) shl 16) or
            ((header[2].toInt() and 0xFF) shl 8) or
            (header[3].toInt() and 0xFF)
        if (size == 0) return ReadResult.Frame(ByteArray(0))
        val payload = ByteArray(size)
        val payloadRead = readFullyOrEof(input, payload)
        if (payloadRead < size) throw AssertionError("truncated response frame: $payloadRead of $size")
        return ReadResult.Frame(payload)
    }

    /** Like readFrameOrEof but a socket reset/close also counts as Eof (no hang). */
    private fun readFrameOrEofLenient(socket: Socket): ReadResult =
        try {
            readFrameOrEof(socket)
        } catch (_: SocketException) {
            ReadResult.Eof
        }

    private fun readFullyOrEof(input: InputStream, buf: ByteArray): Int {
        var off = 0
        while (off < buf.size) {
            val n = try {
                input.read(buf, off, buf.size - off)
            } catch (_: SocketTimeoutException) {
                throw AssertionError("socket timed out waiting for bytes ($off/${buf.size})")
            }
            if (n < 0) return off
            off += n
        }
        return off
    }

    private fun readFrame(socket: Socket): ByteArray =
        when (val r = readFrameOrEof(socket)) {
            is ReadResult.Frame -> r.bytes
            ReadResult.Eof -> throw AssertionError("unexpected EOF while reading a response frame")
        }

    private fun request(port: Int, payload: ByteArray): ByteArray {
        val s = Socket("127.0.0.1", port)
        try {
            s.soTimeout = 10_000
            sendFrame(s.getOutputStream(), payload)
            return readFrame(s)
        } finally {
            try { s.close() } catch (_: Throwable) {}
        }
    }

    /**
     * Polls [block] until it returns non-null, bounded by [timeoutMs]; returns
     * null on expiry so the caller fails the test instead of waiting forever.
     */
    private fun <T> pollUntil(timeoutMs: Long, block: () -> T?): T? {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            val v = try { block() } catch (_: Throwable) { null }
            if (v != null) return v
            if (System.nanoTime() >= deadline) return null
            Thread.sleep(20)
        }
    }

    private fun str(bytes: ByteArray): String = String(bytes, Charsets.UTF_8)

    /** Minimal extractor for a top-level string field in the pipeline's flat response. */
    private fun jsonStringField(json: String, key: String): String? {
        val marker = "\"$key\""
        val idx = json.indexOf(marker)
        if (idx < 0) return null
        var i = idx + marker.length
        while (i < json.length && json[i] != ':') i++
        if (i >= json.length) return null
        i++
        while (i < json.length && json[i].isWhitespace()) i++
        if (i >= json.length || json[i] != '"') return null
        i++
        val sb = StringBuilder()
        while (i < json.length) {
            val c = json[i]
            when {
                c == '"' -> return sb.toString()
                c == '\\' -> {
                    i++
                    if (i >= json.length) return null
                    when (json[i]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (i + 4 >= json.length) return null
                            sb.append(Integer.parseInt(json.substring(i + 1, i + 5), 16))
                            i += 4
                        }
                        else -> sb.append(json[i])
                    }
                }
                else -> sb.append(c)
            }
            i++
        }
        return null
    }

    private fun frameHeader(declaredLen: Long): ByteArray = byteArrayOf(
        ((declaredLen shr 24) and 0xFF).toByte(),
        ((declaredLen shr 16) and 0xFF).toByte(),
        ((declaredLen shr 8) and 0xFF).toByte(),
        (declaredLen and 0xFF).toByte(),
    )

    // ------------------------------------------------------------------
    // 1. Slow-loris: 2 of 4 header bytes, pause, rest + payload
    // ------------------------------------------------------------------

    @Test(timeout = 20_000)
    fun slowLorisPartialHeaderThenCompleteFrameGetsNormalResponse() {
        val fx = makeFixture()
        val counter = AtomicInteger()
        val handler = RemoteControlRequestHandler {
            counter.incrementAndGet()
            RemoteControlHandlerResult.Result("{\"pong\":true}")
        }
        val server = startServer(newPipeline(fx, fx.newGuard(), RemoteControlAuditRingBuffer(), handler))

        val env = signEnvelope(fx, requestId = "slowloris-1", nonce = "slow-nonce-1")
        val frame = frameWithPayload(RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8))

        Socket("127.0.0.1", server.boundPort).use { s ->
            s.soTimeout = 10_000
            val out = s.getOutputStream()
            out.write(frame, 0, 2) // first 2 of 4 header bytes only
            out.flush()
            // Intentional slow-client pacing (the adversarial input itself): a
            // latch/poll cannot create the mid-frame pause, and the gap is far
            // under the server's 30 s read timeout, so a bounded pacing sleep
            // keeps the split-read scenario without a hang risk.
            Thread.sleep(300)
            out.write(frame, 2, frame.size - 2) // rest of header + payload
            out.flush()

            val json = str(readFrame(s))
            assertTrue("slow-loris frame should get a normal success response, got: $json", json.contains("\"result\""))
            assertTrue(json.contains("pong"))
            assertEquals(1, counter.get())

            // server alive on the SAME connection: a second frame must still work
            val env2 = signEnvelope(fx, requestId = "slowloris-2", nonce = "slow-nonce-2")
            sendFrame(out, RemoteControlEnvelopeJson.encode(env2).toByteArray(Charsets.UTF_8))
            val json2 = str(readFrame(s))
            assertTrue("server should still answer after slow-loris frame, got: $json2", json2.contains("\"result\""))
            assertEquals(2, counter.get())
        }
        assertTrue("server should still be running", server.isRunning)
    }

    // ------------------------------------------------------------------
    // 2. Partial frame then abrupt close mid-payload; next client works
    // ------------------------------------------------------------------

    @Test(timeout = 20_000)
    fun partialFrameThenAbruptCloseMidPayloadThenNextClientWorks() {
        val fx = makeFixture()
        val counter = AtomicInteger()
        val handler = RemoteControlRequestHandler {
            counter.incrementAndGet()
            RemoteControlHandlerResult.Result("{\"pong\":true}")
        }
        val server = startServer(newPipeline(fx, fx.newGuard(), RemoteControlAuditRingBuffer(), handler))

        // First connection: header + 10 payload bytes, then abruptly close.
        Socket("127.0.0.1", server.boundPort).use { s ->
            s.soTimeout = 5_000
            val env = signEnvelope(fx, requestId = "trunc-1", nonce = "trunc-nonce-1")
            val frame = frameWithPayload(RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8))
            val out = s.getOutputStream()
            out.write(frame, 0, 4 + 10)
            out.flush()
            try { s.setSoLinger(true, 0) } catch (_: Throwable) {} // abrupt RST-style close
            s.close()
        }

        // Next client on a new connection must be served normally. Instead of a
        // fixed cleanup sleep, poll until the server serves the next client
        // (bounded); expiry fails the test.
        val env2 = signEnvelope(fx, requestId = "trunc-2", nonce = "trunc-nonce-2")
        val json = str(
            pollUntil<ByteArray>(10_000L) {
                try {
                    request(server.boundPort, RemoteControlEnvelopeJson.encode(env2).toByteArray(Charsets.UTF_8))
                } catch (_: Throwable) {
                    null
                }
            } ?: throw AssertionError("next client after truncated frame was not served within 10s"),
        )
        assertTrue("next client after truncated frame should get a normal response, got: $json", json.contains("\"result\""))
        assertEquals(1, counter.get())
        assertTrue("server should still be running", server.isRunning)
    }

    // ------------------------------------------------------------------
    // 3. Random 1 KiB as a frame payload: structured INVALID_PAYLOAD or EOF,
    //    and the next connection must work.
    // ------------------------------------------------------------------

    @Test(timeout = 20_000)
    fun garbageOneKiBPayloadIsRejectedStructuredOrEofAndNextConnectionWorks() {
        val fx = makeFixture()
        val counter = AtomicInteger()
        val handler = RemoteControlRequestHandler {
            counter.incrementAndGet()
            RemoteControlHandlerResult.Result("{\"pong\":true}")
        }
        val server = startServer(newPipeline(fx, fx.newGuard(), RemoteControlAuditRingBuffer(), handler))

        val rnd = java.util.Random(489)
        val garbage = ByteArray(1024) { (rnd.nextInt() and 0xFF).toByte() }

        Socket("127.0.0.1", server.boundPort).use { s ->
            s.soTimeout = 10_000
            sendFrame(s.getOutputStream(), garbage)
            when (val r = readFrameOrEofLenient(s)) {
                is ReadResult.Frame -> {
                    val json = str(r.bytes)
                    assertEquals(
                        "garbage frame payload should yield INVALID_PAYLOAD (or EOF), got: $json",
                        "INVALID_PAYLOAD",
                        jsonStringField(json, "code"),
                    )
                    assertNull("malformed payload response should have null requestId", jsonStringField(json, "requestId"))
                }
                ReadResult.Eof -> { /* documented alternative: connection closed */ }
            }
        }

        // Both branches must leave the server usable by a fresh connection.
        val env = signEnvelope(fx, requestId = "garbage-next", nonce = "garbage-next-nonce")
        val json = str(request(server.boundPort, RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8)))
        assertTrue("next connection after garbage payload should succeed, got: $json", json.contains("\"result\""))
        assertEquals(1, counter.get())
        assertTrue("server should still be running", server.isRunning)
    }

    // ------------------------------------------------------------------
    // 4. Header declares 0xFFFFFFFF -> immediate close, no OOM/hang, next conn works
    // ------------------------------------------------------------------

    @Test(timeout = 20_000)
    fun headerDeclares0xFFFFFFFFClosesQuicklyAndNextConnectionWorks() {
        val fx = makeFixture()
        val counter = AtomicInteger()
        val handler = RemoteControlRequestHandler {
            counter.incrementAndGet()
            RemoteControlHandlerResult.Result("{\"pong\":true}")
        }
        val server = startServer(newPipeline(fx, fx.newGuard(), RemoteControlAuditRingBuffer(), handler))

        Socket("127.0.0.1", server.boundPort).use { s ->
            s.soTimeout = 5_000
            val out = s.getOutputStream()
            out.write(frameHeader(0xFFFFFFFFuL.toLong()), 0, 4)
            out.flush()
            val closed = readFrameOrEofLenient(s) is ReadResult.Eof
            assertTrue("server should close the connection on 0xFFFFFFFF header (no hang/OOM), got closed=$closed", closed)
        }

        val env = signEnvelope(fx, requestId = "after-ffff", nonce = "after-ffff-nonce")
        val json = str(request(server.boundPort, RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8)))
        assertTrue("next connection after 0xFFFFFFFF header should succeed, got: $json", json.contains("\"result\""))
        assertEquals(1, counter.get())
        assertTrue("server should still be running", server.isRunning)
    }

    // ------------------------------------------------------------------
    // 5. Header declares exactly 1 MiB + 1 then nothing -> FrameTooLarge path,
    //    no 1 MiB+1 allocation, next conn works.
    // ------------------------------------------------------------------

    @Test(timeout = 20_000)
    fun headerDeclaresOneMiBPlusOneThenNothingClosesAndNextConnectionWorks() {
        val fx = makeFixture()
        val counter = AtomicInteger()
        val handler = RemoteControlRequestHandler {
            counter.incrementAndGet()
            RemoteControlHandlerResult.Result("{\"pong\":true}")
        }
        val server = startServer(newPipeline(fx, fx.newGuard(), RemoteControlAuditRingBuffer(), handler))

        val tooLarge = RemoteControlFrameCodec.DEFAULT_MAX_FRAME_BYTES.toLong() + 1L
        Socket("127.0.0.1", server.boundPort).use { s ->
            s.soTimeout = 5_000
            val out = s.getOutputStream()
            out.write(frameHeader(tooLarge), 0, 4)
            out.flush() // deliberately no payload
            val closed = readFrameOrEofLenient(s) is ReadResult.Eof
            assertTrue("server should close on 1 MiB+1 header via FrameTooLarge, got closed=$closed", closed)
        }

        val env = signEnvelope(fx, requestId = "after-1mib1", nonce = "after-1mib1-nonce")
        val json = str(request(server.boundPort, RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8)))
        assertTrue("next connection after 1 MiB+1 header should succeed, got: $json", json.contains("\"result\""))
        assertEquals(1, counter.get())
        assertTrue("server should still be running", server.isRunning)
    }

    // ------------------------------------------------------------------
    // 6. Concurrent hammer: 16 threads x 10 requests, each on its own connection.
    // ------------------------------------------------------------------

    @Test(timeout = 60_000)
    fun concurrentHammer16ThreadsX10AllSucceedAndCountsMatch() {
        val fx = makeFixture()
        val counter = AtomicInteger()
        val handler = RemoteControlRequestHandler {
            counter.incrementAndGet()
            RemoteControlHandlerResult.Result("{\"pong\":true}")
        }
        val audit = RemoteControlAuditRingBuffer()
        val server = startServer(newPipeline(fx, fx.newGuard(), audit, handler))

        val threads = 16
        val perThread = 10
        val total = threads * perThread
        val errors = ConcurrentLinkedQueue<Throwable>()
        val pool: ExecutorService = Executors.newFixedThreadPool(threads)
        val futures: List<Future<Boolean>> = (0 until threads).map { t ->
            pool.submit(Callable {
                try {
                    for (i in 0 until perThread) {
                        val env = signEnvelope(
                            fx,
                            requestId = "hammer-$t-$i",
                            nonce = "hammer-nonce-$t-$i",
                            action = "session.status",
                            payloadCanonicalJson = "{\"cmd\":\"status\",\"i\":$i}",
                        )
                        val json = str(request(server.boundPort, RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8)))
                        if (!json.contains("\"result\"")) throw AssertionError("hammer $t/$i got: $json")
                    }
                    true
                } catch (e: Throwable) {
                    errors.add(e)
                    false
                }
            })
        }
        val allOk = try {
            futures.all { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        assertTrue("all hammer tasks should succeed; errors=$errors", allOk && errors.isEmpty())

        assertEquals("handler counter should equal request total", total, counter.get())
        val counts = audit.countsByOutcome()
        assertEquals(
            "audit ACCEPTED should equal request total",
            total.toLong(),
            counts[RemoteControlAuditOutcome.ACCEPTED] ?: 0L,
        )
        assertEquals("audit totalRecorded should equal request total", total.toLong(), audit.totalRecorded)
        assertTrue("server should still be running", server.isRunning)
    }

    // ------------------------------------------------------------------
    // 7. Same connection, 50 sequential requests: framing stays in sync.
    // ------------------------------------------------------------------

    @Test(timeout = 30_000)
    fun sameConnectionFiftySequentialRequestsKeepFramingInSync() {
        val fx = makeFixture()
        val counter = AtomicInteger()
        val handler = RemoteControlRequestHandler {
            counter.incrementAndGet()
            RemoteControlHandlerResult.Result("{\"pong\":true}")
        }
        val server = startServer(newPipeline(fx, fx.newGuard(), RemoteControlAuditRingBuffer(), handler))

        Socket("127.0.0.1", server.boundPort).use { s ->
            s.soTimeout = 10_000
            val out = s.getOutputStream()
            for (i in 0 until 50) {
                val env = signEnvelope(fx, requestId = "seq-$i", nonce = "seq-nonce-$i")
                sendFrame(out, RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8))
                val json = str(readFrame(s))
                assertTrue("sequential request $i failed: $json", json.contains("\"result\""))
            }
            assertEquals("handler counter should be 50", 50, counter.get())
        }
        assertTrue("server should still be running", server.isRunning)
    }

    // ------------------------------------------------------------------
    // 8. Clock skew boundaries with maxSkewMs = 60_000 (as RemoteControlAppServer).
    //    Guard and pipeline share the same fake clock.
    // ------------------------------------------------------------------

    @Test(timeout = 20_000)
    fun clockSkewBoundariesAroundPipeline60s() {
        val fx = makeFixture(maxSkewMs = 60_000L)
        val now = fx.clock.get()
        val counter = AtomicInteger()
        val handler = RemoteControlRequestHandler {
            counter.incrementAndGet()
            RemoteControlHandlerResult.Result("{\"pong\":true}")
        }
        val audit = RemoteControlAuditRingBuffer()
        // RemoteControlAppServer constructs the guard with maxSkewMs=60_000 and lets
        // both clocks default to the system clock. Here both are wired to the same
        // fake clock so the boundary is deterministic. The pipeline clock does not
        // drive skew; the guard clock does.
        val guard = fx.newGuard()
        val server = startServer(newPipeline(fx, guard, audit, handler, clockMs = { fx.clock.get() }))

        // now + 59_999 -> inside the +/-60s window
        val before = signEnvelope(fx, requestId = "skew-59999", timestampMs = now + 59_999, nonce = "skew-nonce-59999")
        val jsonBefore = str(request(server.boundPort, RemoteControlEnvelopeJson.encode(before).toByteArray(Charsets.UTF_8)))
        assertTrue("now+59999 should be accepted, got: $jsonBefore", jsonBefore.contains("\"result\""))
        assertEquals(1, counter.get())

        // exactly +60_000 is inclusive (boundary)
        val exact = signEnvelope(fx, requestId = "skew-60000", timestampMs = now + 60_000, nonce = "skew-nonce-60000")
        val jsonExact = str(request(server.boundPort, RemoteControlEnvelopeJson.encode(exact).toByteArray(Charsets.UTF_8)))
        assertTrue("now+60000 should be accepted (inclusive boundary), got: $jsonExact", jsonExact.contains("\"result\""))
        assertEquals(2, counter.get())

        // now + 60_001 -> outside the window -> STALE_TIMESTAMP, handler not called
        val beyond = signEnvelope(fx, requestId = "skew-60001", timestampMs = now + 60_001, nonce = "skew-nonce-60001")
        val jsonBeyond = str(request(server.boundPort, RemoteControlEnvelopeJson.encode(beyond).toByteArray(Charsets.UTF_8)))
        assertEquals("now+60001 should be STALE_TIMESTAMP", "STALE_TIMESTAMP", jsonStringField(jsonBeyond, "code"))
        assertEquals("rejected skew request must not run the handler", 2, counter.get())

        // symmetric past-side boundary: now - 60_001 also rejected
        val past = signEnvelope(fx, requestId = "skew-neg60001", timestampMs = now - 60_001, nonce = "skew-nonce-neg60001")
        val jsonPast = str(request(server.boundPort, RemoteControlEnvelopeJson.encode(past).toByteArray(Charsets.UTF_8)))
        assertEquals("now-60001 should be STALE_TIMESTAMP", "STALE_TIMESTAMP", jsonStringField(jsonPast, "code"))
        assertEquals("rejected past-skew request must not run the handler", 2, counter.get())
        assertTrue("server should still be running", server.isRunning)
    }

    // ------------------------------------------------------------------
    // 9. Restart semantics WITH the persisted handled-command store (#854): the
    //    identical envelope is REFUSED after a restart (ledger seeded from the
    //    store), handler runs exactly once. Nonce-only replay -> REPLAY_REFUSED.
    // ------------------------------------------------------------------

    @Test(timeout = 30_000)
    fun restartWithPersistedLedgerRefusesIdenticalEnvelope() {
        val fx = makeFixture()
        val counter = AtomicInteger()
        val handler = RemoteControlRequestHandler {
            counter.incrementAndGet()
            RemoteControlHandlerResult.Result("{\"restarts\":true}")
        }
        val env = signEnvelope(fx, requestId = "restart-1", nonce = "restart-nonce-1")
        val bytes = RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8)

        val storeFile = File(java.nio.file.Files.createTempDirectory("rc854-ledger").toFile(), "ledger.txt")
        val store = TestFileStore(storeFile)

        fun seededGuard(): RemoteControlEnvelopeGuard = RemoteControlEnvelopeGuard(
            verifier = fx.verifier,
            clockMs = { fx.clock.get() },
            maxSkewMs = fx.maxSkewMs,
            nonceTtlMs = 120_000L,
            idempotencyTtlMs = 300_000L,
            handledCommandStore = store,
        )

        // Instance A: guard + audit + pipeline + server, store wired.
        val auditA = RemoteControlAuditRingBuffer()
        val serverA = startServer(newPipeline(fx, seededGuard(), auditA, handler))
        val jsonA = str(request(serverA.boundPort, bytes))
        assertTrue("instance A should accept the envelope, got: $jsonA", jsonA.contains("\"result\""))
        assertEquals(1, counter.get())
        assertEquals("instance A ACCEPTED", 1L, auditA.countsByOutcome()[RemoteControlAuditOutcome.ACCEPTED] ?: 0L)
        assertTrue("ledger must be persisted on accept", storeFile.isFile && storeFile.length() > 0)
        serverA.stop()

        // Simulated app restart: NEW guard seeded from the store (same key material,
        // shared handler counter). The envelope is byte-identical.
        val auditB = RemoteControlAuditRingBuffer()
        val serverB = startServer(newPipeline(fx, seededGuard(), auditB, handler))
        val jsonB = str(request(serverB.boundPort, bytes))
        assertTrue(
            "restart with persisted ledger must refuse the identical envelope, got: $jsonB",
            !jsonB.contains("\"result\""),
        )
        assertEquals(
            "cross-restart duplicate without cached reply must be REPLAY_REFUSED (#854), got: $jsonB",
            "REPLAY_REFUSED",
            jsonStringField(jsonB, "code"),
        )
        assertEquals("handler must run exactly once across restart", 1, counter.get())
        assertEquals(
            "instance B must not ACCEPT the replay",
            0L,
            auditB.countsByOutcome()[RemoteControlAuditOutcome.ACCEPTED] ?: 0L,
        )
        assertTrue("new server should be running", serverB.isRunning)

        // Nonce-only replay (same nonce, different requestId) -> REPLAY_REFUSED.
        val envNonceReplay = signEnvelope(
            fx,
            requestId = "restart-2",
            nonce = "restart-nonce-1",
        )
        val jsonC = str(request(serverB.boundPort, RemoteControlEnvelopeJson.encode(envNonceReplay).toByteArray(Charsets.UTF_8)))
        assertEquals("nonce replay across restart must be REPLAY_REFUSED", "REPLAY_REFUSED", jsonStringField(jsonC, "code"))
        assertEquals("handler must still run exactly once", 1, counter.get())
        serverB.stop()
    }

    // ------------------------------------------------------------------
    // 10. Handler result > 1 MiB -> writeFrame throws -> conn closed, server alive.
    // ------------------------------------------------------------------

    @Test(timeout = 30_000)
    fun handlerResultOverOneMiBClosesConnAndServerServesNextRequest() {
        val fx = makeFixture()
        val counter = AtomicInteger()
        val bigJson = "{\"pad\":\"" + "x".repeat(RemoteControlFrameCodec.DEFAULT_MAX_FRAME_BYTES + 64) + "\"}"
        val handler = RemoteControlRequestHandler { ctx ->
            counter.incrementAndGet()
            if (ctx.envelope.requestId == "big-1") RemoteControlHandlerResult.Result(bigJson)
            else RemoteControlHandlerResult.Result("{\"small\":true}")
        }
        val server = startServer(newPipeline(fx, fx.newGuard(), RemoteControlAuditRingBuffer(), handler))

        val bigEnv = signEnvelope(fx, requestId = "big-1", nonce = "big-nonce-1")
        Socket("127.0.0.1", server.boundPort).use { s ->
            s.soTimeout = 10_000
            sendFrame(s.getOutputStream(), RemoteControlEnvelopeJson.encode(bigEnv).toByteArray(Charsets.UTF_8))
            // writeFrame throws before writing the oversized response; the conn loop
            // breaks and closes the socket.
            assertTrue(
                "oversized handler result should close the connection (EOF), got: ${readFrameOrEofLenient(s)}",
                readFrameOrEofLenient(s) is ReadResult.Eof,
            )
        }
        assertTrue("server should still be running after oversize write", server.isRunning)

        val smallEnv = signEnvelope(fx, requestId = "small-2", nonce = "small-nonce-2")
        val json = str(request(server.boundPort, RemoteControlEnvelopeJson.encode(smallEnv).toByteArray(Charsets.UTF_8)))
        assertTrue("next request after oversize result should succeed, got: $json", json.contains("\"small\":true"))
        assertEquals(2, counter.get())
    }

    // ------------------------------------------------------------------
    // 11. UTF-8 multibyte (emoji/CJK) delivered one byte at a time.
    // ------------------------------------------------------------------

    @Test(timeout = 30_000)
    fun utf8MultibyteSplitOneByteAtATimeIsAcceptedAndCorrect() {
        val fx = makeFixture()
        val counter = AtomicInteger()
        val captured = AtomicReference<String>()
        val payload = "{\"msg\":\"héllo ☃ 🚀 你好\",\"emoji\":\"😀\",\"cjk\":\"世界\"}"
        val handler = RemoteControlRequestHandler { ctx ->
            counter.incrementAndGet()
            captured.set(ctx.envelope.payloadCanonicalJson)
            RemoteControlHandlerResult.Result("{\"utf8\":true}")
        }
        val server = startServer(newPipeline(fx, fx.newGuard(), RemoteControlAuditRingBuffer(), handler))

        val env = signEnvelope(fx, requestId = "utf-1", nonce = "utf-nonce-1", payloadCanonicalJson = payload)
        val frame = frameWithPayload(RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8))

        Socket("127.0.0.1", server.boundPort).use { s ->
            s.soTimeout = 20_000
            val out = s.getOutputStream()
            for (b in frame) {
                out.write(b.toInt() and 0xFF)
                out.flush()
                // Pacing sleep keeps one byte per TCP write/segment (the
                // adversarial input); total pacing is frame.size ms, far under
                // the server's 30 s read timeout and the test's 30 s timeout.
                Thread.sleep(1)
            }
            val json = str(readFrame(s))
            assertTrue("UTF-8 frame should be accepted, got: $json", json.contains("\"result\""))
            assertTrue(json.contains("\"utf8\":true"))
        }
        assertEquals("handler must receive the exact UTF-8 payload", payload, captured.get())
        assertEquals(1, counter.get())
        assertTrue("server should still be running", server.isRunning)
    }

    // ------------------------------------------------------------------
    // 12. Duplicate JSON keys in the wire text: validly signed over the fields,
    //     but the decoder must reject before dispatch.
    // ------------------------------------------------------------------

    @Test(timeout = 20_000)
    fun duplicateJsonKeysInWireTextAreRejectedBeforeHandler() {
        val fx = makeFixture()
        val counter = AtomicInteger()
        val handler = RemoteControlRequestHandler {
            counter.incrementAndGet()
            RemoteControlHandlerResult.Result("{\"should\":false}")
        }
        val server = startServer(newPipeline(fx, fx.newGuard(), RemoteControlAuditRingBuffer(), handler))

        val env = signEnvelope(fx, requestId = "dup-req", nonce = "dup-nonce")
        val encoded = RemoteControlEnvelopeJson.encode(env)
        // Signature covers the envelope FIELDS (canonicalSigningPayload), not this
        // wire text. Add a duplicate key; the strict decoder must reject it.
        val duplicateWire = encoded.dropLast(1) + ",\"requestId\":\"dup-req\"}"
        assertTrue("duplicate key must actually be present", duplicateWire != encoded)

        val json = str(request(server.boundPort, duplicateWire.toByteArray(Charsets.UTF_8)))
        assertEquals("duplicate keys must be INVALID_PAYLOAD", "INVALID_PAYLOAD", jsonStringField(json, "code"))
        assertNull("malformed response should have null requestId", jsonStringField(json, "requestId"))
        assertEquals("handler must not run for duplicate keys", 0, counter.get())
        assertTrue("server should still be running", server.isRunning)
    }

    // ------------------------------------------------------------------
    // 13. timestampMs as a JSON float (1.0 style) must be rejected strictly.
    // ------------------------------------------------------------------

    @Test(timeout = 20_000)
    fun floatTimestampTextIsRejectedByStrictDecoder() {
        val fx = makeFixture()
        val counter = AtomicInteger()
        val handler = RemoteControlRequestHandler {
            counter.incrementAndGet()
            RemoteControlHandlerResult.Result("{\"should\":false}")
        }
        val server = startServer(newPipeline(fx, fx.newGuard(), RemoteControlAuditRingBuffer(), handler))

        val ts = fx.clock.get()
        val env = signEnvelope(fx, requestId = "float-ts", timestampMs = ts, nonce = "float-ts-nonce")
        val encoded = RemoteControlEnvelopeJson.encode(env)
        // Signature is over the Long timestamp; the wire text is deliberately a float.
        val floatWire = encoded.replace("\"timestampMs\":$ts", "\"timestampMs\":$ts.0")
        assertTrue("wire must actually contain a fractional timestamp", floatWire != encoded)

        val json = str(request(server.boundPort, floatWire.toByteArray(Charsets.UTF_8)))
        assertEquals("timestampMs 1.0-style float must be INVALID_PAYLOAD", "INVALID_PAYLOAD", jsonStringField(json, "code"))
        assertEquals("handler must not run for float timestamp", 0, counter.get())
        assertTrue("server should still be running", server.isRunning)
    }

    // ------------------------------------------------------------------
    // 14. Handler returns Error with non-schema code "weird" -> INTERNAL,
    //     message preserved.
    // ------------------------------------------------------------------

    @Test(timeout = 20_000)
    fun handlerErrorWithNonSchemaCodeIsSanitizedToInternalWithMessagePreserved() {
        val fx = makeFixture()
        val counter = AtomicInteger()
        val audit = RemoteControlAuditRingBuffer()
        val handler = RemoteControlRequestHandler {
            counter.incrementAndGet()
            RemoteControlHandlerResult.Error("weird", "weird-detail")
        }
        val server = startServer(newPipeline(fx, fx.newGuard(), audit, handler))

        val env = signEnvelope(fx, requestId = "weird-1", nonce = "weird-nonce-1")
        val json = str(request(server.boundPort, RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8)))
        assertFalse("handler Error must not return a result field", json.contains("\"result\""))
        assertEquals("non-schema handler code must sanitize to INTERNAL", "INTERNAL", jsonStringField(json, "code"))
        assertEquals("handler message must be preserved", "weird-detail", jsonStringField(json, "message"))
        assertEquals(1, counter.get())
        assertEquals("accepted handler Error is still audited ACCEPTED", 1L, audit.countsByOutcome()[RemoteControlAuditOutcome.ACCEPTED] ?: 0L)
        assertTrue("server should still be running", server.isRunning)
    }

    // ------------------------------------------------------------------
    // Additional adversarial cases (beyond the 14 required).
    // ------------------------------------------------------------------

    @Test(timeout = 20_000)
    fun handlerThrowingJavaLangErrorIsInternalWithGenericMessage() {
        val fx = makeFixture()
        val counter = AtomicInteger()
        val handler = RemoteControlRequestHandler {
            counter.incrementAndGet()
            throw Error("boom")
        }
        val server = startServer(newPipeline(fx, fx.newGuard(), RemoteControlAuditRingBuffer(), handler))

        val env = signEnvelope(fx, requestId = "throw-error", nonce = "throw-error-nonce")
        val json = str(request(server.boundPort, RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8)))
        assertEquals("thrown java.lang.Error must sanitize to INTERNAL", "INTERNAL", jsonStringField(json, "code"))
        assertEquals(
            "pipeline catch-all replaces the thrown message",
            "handler failed",
            jsonStringField(json, "message"),
        )
        assertEquals(1, counter.get())
        assertTrue("server should still be running", server.isRunning)
    }

    @Test(timeout = 20_000)
    fun zeroLengthFrameClosesConnAndServerServesNextConnection() {
        val fx = makeFixture()
        val counter = AtomicInteger()
        val handler = RemoteControlRequestHandler {
            counter.incrementAndGet()
            RemoteControlHandlerResult.Result("{\"pong\":true}")
        }
        val server = startServer(newPipeline(fx, fx.newGuard(), RemoteControlAuditRingBuffer(), handler))

        Socket("127.0.0.1", server.boundPort).use { s ->
            s.soTimeout = 5_000
            val out = s.getOutputStream()
            out.write(frameHeader(0L), 0, 4) // empty frame -> EmptyFrame -> close
            out.flush()
            assertTrue(
                "server should close the connection on a zero-length frame, got: ${readFrameOrEofLenient(s)}",
                readFrameOrEofLenient(s) is ReadResult.Eof,
            )
        }

        val env = signEnvelope(fx, requestId = "after-empty", nonce = "after-empty-nonce")
        val json = str(request(server.boundPort, RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8)))
        assertTrue("next connection after zero-length frame should succeed, got: $json", json.contains("\"result\""))
        assertEquals(1, counter.get())
        assertTrue("server should still be running", server.isRunning)
    }

    // ------------------------------------------------------------------
    // #854 ledger store: TTL-expired records dropped on load -> the same
    // identifiers are re-acceptable after expiry (legitimate per TTL semantics).
    // ------------------------------------------------------------------

    @Test(timeout = 20_000)
    fun ttlExpiredLedgerRecordsDroppedOnLoadAllowReacceptAfterExpiry() {
        val fx = makeFixture(maxSkewMs = 60_000L)
        val storeFile = File(java.nio.file.Files.createTempDirectory("rc854-ledger").toFile(), "ledger-b.txt")
        val store = TestFileStore(storeFile)
        fun seededGuard(): RemoteControlEnvelopeGuard = RemoteControlEnvelopeGuard(
            verifier = fx.verifier,
            clockMs = { fx.clock.get() },
            maxSkewMs = fx.maxSkewMs,
            nonceTtlMs = 120_000L,
            idempotencyTtlMs = 300_000L,
            handledCommandStore = store,
        )

        val guardA = seededGuard()
        val e1 = signEnvelope(fx, requestId = "exp-1", nonce = "exp-nonce-1")
        assertTrue("first accept must succeed", guardA.evaluate(e1) is GuardOutcome.Accepted)

        // Advance the wall clock past both TTLs (120s nonce, 300s idem).
        fx.clock.set(fx.clock.get() + 400_000L)
        val e1b = signEnvelope(fx, requestId = "exp-1", nonce = "exp-nonce-1")

        val guardB = seededGuard()
        val out = guardB.evaluate(e1b)
        assertTrue(
            "expired ledger records must be dropped on load so the request re-executes, got: $out",
            out is GuardOutcome.Accepted,
        )
    }

    // ------------------------------------------------------------------
    // #854 TTL margin: app-like wiring (nonceTtlMs=150s at maxSkewMs=60s). The sender
    // stamps ts at accept+60s (skew inclusive <= accepted), so a byte-identical replay
    // stays skew-valid until now <= ts+60s = accept+120s; the ledger expires it at
    // accept+nonceTtlMs with inclusive <= eviction. At the skew-valid extreme the
    // replay must still be refused cross-restart (expiry inclusive <= vs skew strict <
    // boundary race; 150s keeps 30s margin over the 120s worst-case window).
    // ------------------------------------------------------------------

    @Test(timeout = 20_000)
    fun ttlMarginReplayAtAcceptPlusTwoSkewStillRefusedCrossRestart() {
        val fx = makeFixture(maxSkewMs = 60_000L)
        val storeFile = File(java.nio.file.Files.createTempDirectory("rc854-ledger").toFile(), "ledger-m.txt")
        val store = TestFileStore(storeFile)
        fun seededGuard(): RemoteControlEnvelopeGuard = RemoteControlEnvelopeGuard(
            verifier = fx.verifier,
            clockMs = { fx.clock.get() },
            maxSkewMs = 60_000L,
            nonceTtlMs = 150_000L,
            idempotencyTtlMs = 300_000L,
            handledCommandStore = store,
        )
        val acceptAt = fx.clock.get()
        val e1 = signEnvelope(fx, requestId = "margin-1", timestampMs = acceptAt + 60_000L, nonce = "margin-nonce-1")
        val guardA = seededGuard()
        val outA = guardA.evaluate(e1)
        assertTrue(
            "max-future timestamp at the inclusive skew boundary must be accepted, got: $outA",
            outA is GuardOutcome.Accepted,
        )

        // Replay at accept+2*maxSkewMs exactly: skew now exactly -60s (inclusive) so the
        // envelope reaches the ledger instead of STALE_TIMESTAMP; the seeded records
        // (expire accept+150s) must refuse it cross-restart instead of re-executing.
        fx.clock.set(acceptAt + 120_000L)
        val guardB = seededGuard()
        val replay = guardB.evaluate(e1)
        assertTrue(
            "byte-identical replay at accept+2*maxSkewMs must be refused cross-restart, got: $replay",
            replay is GuardOutcome.DuplicateIdempotent,
        )
        val eNonce = signEnvelope(fx, requestId = "margin-2", timestampMs = acceptAt + 60_000L, nonce = "margin-nonce-1")
        val nonceReplay = guardB.evaluate(eNonce)
        assertTrue(
            "nonce-only replay at accept+2*maxSkewMs must be refused, got: $nonceReplay",
            nonceReplay is GuardOutcome.RejectedNonceReplay,
        )

        // Margin inside the window: accept+119s keeps skew -59s (valid) and the ledger
        // must still refuse both replays.
        fx.clock.set(acceptAt + 119_000L)
        val guardC = seededGuard()
        val replayC = guardC.evaluate(e1)
        assertTrue(
            "byte-identical replay at accept+119s must be refused cross-restart, got: $replayC",
            replayC is GuardOutcome.DuplicateIdempotent,
        )
        val nonceReplayC = guardC.evaluate(eNonce)
        assertTrue(
            "nonce-only replay at accept+119s must be refused, got: $nonceReplayC",
            nonceReplayC is GuardOutcome.RejectedNonceReplay,
        )
    }

    // ------------------------------------------------------------------
    // #854 ledger store fail-closed: a corrupt/unreadable store file latches the
    // guard refuse-accepts for ANY envelope (construction still never throws),
    // while missing / truly empty files are legitimate boots that proceed empty.
    // ------------------------------------------------------------------

    @Test(timeout = 20_000)
    fun corruptStoreFileLatchesGuardRefuseAcceptsWithoutCrash() {
        val fx = makeFixture()
        val storeFile = File(java.nio.file.Files.createTempDirectory("rc854-ledger").toFile(), "ledger-c.txt")
        val store = TestFileStore(storeFile)
        fun seededGuard(): RemoteControlEnvelopeGuard = RemoteControlEnvelopeGuard(
            verifier = fx.verifier,
            clockMs = { fx.clock.get() },
            maxSkewMs = fx.maxSkewMs,
            handledCommandStore = store,
        )

        storeFile.writeText("NOT-A-LEDGER {{{ garbage \u0000\u0001 broken")
        val guardCorrupt = seededGuard() // must not throw; latches fail-closed
        val e1 = signEnvelope(fx, requestId = "corrupt-1", nonce = "corrupt-nonce-1")
        val out1 = guardCorrupt.evaluate(e1)
        assertTrue(
            "corrupt store must refuse accepts (valid envelope), got: $out1",
            out1 is GuardOutcome.RejectedStoreUnavailable,
        )
        // ANY envelope: structurally invalid ones are refused by the latch first.
        val garbage = RemoteControlEnvelope("", 0L, "", "", "", null, "", "")
        val out2 = guardCorrupt.evaluate(garbage)
        assertTrue(
            "corrupt store must refuse accepts (any envelope), got: $out2",
            out2 is GuardOutcome.RejectedStoreUnavailable,
        )
        // Truncated JSON (a real ledger body cut mid-record) is corrupt too.
        storeFile.writeText("{\"records\":[{\"kind\":\"nonce\",\"keyId\":\"k\",\"id\":\"n\",\"fi")
        val guardTruncated = seededGuard()
        val out3 = guardTruncated.evaluate(e1.copy(requestId = "corrupt-2", nonce = "corrupt-nonce-2"))
        assertTrue(
            "truncated ledger must refuse accepts, got: $out3",
            out3 is GuardOutcome.RejectedStoreUnavailable,
        )
        // Whitespace-only text is corrupt (the canonical empty ledger is {"records":[]}).
        storeFile.writeText("   \n\t\n")
        val guardWhitespace = seededGuard()
        val out4 = guardWhitespace.evaluate(e1.copy(requestId = "corrupt-3", nonce = "corrupt-nonce-3"))
        assertTrue(
            "whitespace-only ledger must refuse accepts, got: $out4",
            out4 is GuardOutcome.RejectedStoreUnavailable,
        )
    }

    @Test(timeout = 20_000)
    fun corruptStoreLatchedPipelineRefusesWireAndServerStaysUp() {
        val fx = makeFixture()
        val counter = AtomicInteger()
        val handler = RemoteControlRequestHandler {
            counter.incrementAndGet()
            RemoteControlHandlerResult.Result("{\"pong\":true}")
        }
        val storeFile = File(java.nio.file.Files.createTempDirectory("rc854-ledger").toFile(), "ledger-w.txt")
        val store = TestFileStore(storeFile)
        storeFile.writeText("CORRUPT \u0000 ledger")
        val guard = RemoteControlEnvelopeGuard(
            verifier = fx.verifier,
            clockMs = { fx.clock.get() },
            maxSkewMs = fx.maxSkewMs,
            handledCommandStore = store,
        )
        val audit = RemoteControlAuditRingBuffer()
        val server = startServer(newPipeline(fx, guard, audit, handler))
        assertTrue("server must still bind and stay up on a corrupt ledger", server.isRunning)

        val env = signEnvelope(fx, requestId = "store-down-1", nonce = "store-down-nonce-1")
        val json = str(request(server.boundPort, RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8)))
        assertEquals("corrupt store must refuse with INTERNAL wire code", "INTERNAL", jsonStringField(json, "code"))
        assertEquals(
            "corrupt store refusal message",
            "handled-ledger store unavailable; accepts refused",
            jsonStringField(json, "message"),
        )
        assertTrue("retryable=false on store refusal, got: $json", json.contains("\"retryable\":false"))
        assertEquals("handler must never run while the store is unavailable", 0, counter.get())
        assertEquals(
            "audit must record REJECTED_STORE_UNAVAILABLE",
            1L,
            audit.countsByOutcome()[RemoteControlAuditOutcome.REJECTED_STORE_UNAVAILABLE] ?: 0L,
        )
        // A structurally invalid envelope is refused by the latch too (no INVALID_PAYLOAD).
        val garbage = str(request(server.boundPort, "not json at all".toByteArray(Charsets.UTF_8)))
        assertEquals("malformed wire still decodes before the guard latch", "INVALID_PAYLOAD", jsonStringField(garbage, "code"))
        assertTrue("server should still be running", server.isRunning)
    }

    @Test(timeout = 20_000)
    fun emptyAndMissingStoreFileSeedEmptyLedgerAndProceed() {
        val fx = makeFixture()
        val storeFile = File(java.nio.file.Files.createTempDirectory("rc854-ledger").toFile(), "ledger-e.txt")
        val store = TestFileStore(storeFile)
        fun seededGuard(): RemoteControlEnvelopeGuard = RemoteControlEnvelopeGuard(
            verifier = fx.verifier,
            clockMs = { fx.clock.get() },
            maxSkewMs = fx.maxSkewMs,
            handledCommandStore = store,
        )

        storeFile.writeText("")
        val guardEmpty = seededGuard() // must not throw on empty file
        val e2 = signEnvelope(fx, requestId = "empty-1", nonce = "empty-nonce-1")
        assertTrue("empty store must seed empty ledger and accept fresh requests", guardEmpty.evaluate(e2) is GuardOutcome.Accepted)

        storeFile.delete()
        val guardMissing = seededGuard() // missing file: legitimate boot, proceed empty
        val e3 = signEnvelope(fx, requestId = "missing-1", nonce = "missing-nonce-1")
        assertTrue("missing store must seed empty ledger and accept fresh requests", guardMissing.evaluate(e3) is GuardOutcome.Accepted)
    }

    // ------------------------------------------------------------------
    // #854 app-wiring restart (pipeline level): RemoteControlAppServer.start()
    // needs android.util.Log, which host-side unit tests stub, so the app
    // lifecycle (start -> stop -> start over the same filesDir/store) is
    // exercised here with app-like wiring (nonceTtlMs=150s at maxSkewMs=60s)
    // over the same store seam (:637 pattern). Limitation noted: the app
    // object's bind/log path itself is source-pinned in RemoteControlAppServerTest.
    // ------------------------------------------------------------------

    @Test(timeout = 30_000)
    fun appWiringRestartRefusesByteIdenticalReplayWithReplayRefusedHandlerOnceAndLedgerExists() {
        val fx = makeFixture(maxSkewMs = 60_000L)
        val counter = AtomicInteger()
        val handler = RemoteControlRequestHandler {
            counter.incrementAndGet()
            RemoteControlHandlerResult.Result("{\"restarts\":true}")
        }
        val env = signEnvelope(fx, requestId = "app-restart-1", nonce = "app-restart-nonce-1")
        val bytes = RemoteControlEnvelopeJson.encode(env).toByteArray(Charsets.UTF_8)

        val storeFile = File(java.nio.file.Files.createTempDirectory("rc854-ledger").toFile(), "ledger-app.txt")
        val store = TestFileStore(storeFile)
        fun seededPipeline(): RemoteControlPipeline {
            val guard = RemoteControlEnvelopeGuard(
                verifier = fx.verifier,
                clockMs = { fx.clock.get() },
                maxSkewMs = 60_000L,
                nonceTtlMs = 150_000L,
                idempotencyTtlMs = 300_000L,
                handledCommandStore = store,
            )
            return newPipeline(fx, guard, RemoteControlAuditRingBuffer(), handler)
        }

        val serverA = startServer(seededPipeline())
        val jsonA = str(request(serverA.boundPort, bytes))
        assertTrue("instance A should accept the envelope, got: $jsonA", jsonA.contains("\"result\""))
        assertEquals(1, counter.get())
        assertTrue("ledger must be persisted on accept", storeFile.isFile && storeFile.length() > 0)
        serverA.stop()

        // Restart over the same store: byte-identical resend inside the skew window.
        val serverB = startServer(seededPipeline())
        val jsonB = str(request(serverB.boundPort, bytes))
        assertEquals(
            "cross-restart byte-identical replay must be REPLAY_REFUSED (#854), got: $jsonB",
            "REPLAY_REFUSED",
            jsonStringField(jsonB, "code"),
        )
        assertEquals(
            "cross-restart refusal message",
            "duplicate request across restart; cached reply unavailable",
            jsonStringField(jsonB, "message"),
        )
        assertEquals("handler must run exactly once across restart", 1, counter.get())
        assertTrue("ledger file must still exist after restart", storeFile.isFile && storeFile.length() > 0)
        assertTrue("new server should be running", serverB.isRunning)
        serverB.stop()
    }

    // ------------------------------------------------------------------
    // #854 cross-key restart independence: the ledger is per (keyId, identifier),
    // so the same requestId under a second enrolled key stays independent across a
    // restart (and the same nonce string under another key is not a replay).
    // ------------------------------------------------------------------

    @Test(timeout = 20_000)
    fun crossKeyRestartIndependenceSameRequestIdTwoKeys() {
        val fx = makeFixture()
        val kpg2 = KeyPairGenerator.getInstance("Ed25519")
        val kp2 = kpg2.generateKeyPair()
        val verifierBoth = Ed25519SignatureVerifier(
            mapOf(fx.keyId to fx.publicKeyX509, "key-2" to kp2.public.encoded),
        )
        fun signAs(keyId: String, private: java.security.PrivateKey, requestId: String, nonce: String): RemoteControlEnvelope {
            val unsigned = RemoteControlEnvelope(
                requestId = requestId,
                timestampMs = fx.clock.get(),
                nonce = nonce,
                keyId = keyId,
                action = "ping",
                targetNumber = "+15550199",
                payloadCanonicalJson = "{\"source\":\"cross-key\"}",
                signatureBase64 = "",
            )
            val sig = java.security.Signature.getInstance("Ed25519")
            sig.initSign(private)
            sig.update(unsigned.canonicalSigningPayload())
            return unsigned.copy(signatureBase64 = java.util.Base64.getEncoder().encodeToString(sig.sign()))
        }
        val storeFile = File(java.nio.file.Files.createTempDirectory("rc854-ledger").toFile(), "ledger-ck.txt")
        val store = TestFileStore(storeFile)
        fun seededGuard(): RemoteControlEnvelopeGuard = RemoteControlEnvelopeGuard(
            verifier = verifierBoth,
            clockMs = { fx.clock.get() },
            maxSkewMs = fx.maxSkewMs,
            nonceTtlMs = 150_000L,
            handledCommandStore = store,
        )

        val envA = signAs(fx.keyId, fx.privateKey, "shared-req", "shared-nonce")
        val guardA = seededGuard()
        assertTrue("key-1 accept must succeed", guardA.evaluate(envA) is GuardOutcome.Accepted)

        val guardB = seededGuard() // restart: seeded from the store
        val envB = signAs("key-2", kp2.private, "shared-req", "key2-nonce")
        val outB = guardB.evaluate(envB)
        assertTrue(
            "same requestId under key-2 must stay independent across restart, got: $outB",
            outB is GuardOutcome.Accepted,
        )
        val envB2 = signAs("key-2", kp2.private, "key2-other-req", "shared-nonce")
        val outB2 = guardB.evaluate(envB2)
        assertTrue(
            "same nonce string under key-2 must not be a cross-key replay, got: $outB2",
            outB2 is GuardOutcome.Accepted,
        )
        val replayA = guardB.evaluate(envA)
        assertTrue(
            "key-1 replay of the handled requestId must still be refused, got: $replayA",
            replayA is GuardOutcome.DuplicateIdempotent,
        )
    }

    // ------------------------------------------------------------------
    // #854 clock-jump seed clamp: a backward wall jump at seed must not extend the
    // seeded replay window beyond the configured TTL (remaining clamped to <= TTL).
    // ------------------------------------------------------------------

    @Test(timeout = 20_000)
    fun backwardWallJumpSeedClampKeepsSeededRemainingWithinTtl() {
        val fx = makeFixture()
        val acceptAll = RemoteControlSignatureVerifier { _, _, _ -> true }
        val storeFile = File(java.nio.file.Files.createTempDirectory("rc854-ledger").toFile(), "ledger-clamp.txt")
        val store = TestFileStore(storeFile)
        val recordExpiresAt = fx.clock.get() + 1_000_000L // far future when stamped normally
        storeFile.writeText(
            "nonce\tkey-1\tclamp-nonce\t-\t$recordExpiresAt\n" +
                "idem\tkey-1\tclamp-req\t-\t$recordExpiresAt\n",
        )

        var wall = fx.clock.get() - 800_000L // backward jump: naive remaining would be 1.8M ms
        var mono = 5_000_000L
        val guard = RemoteControlEnvelopeGuard(
            verifier = acceptAll,
            clockMs = { wall },
            maxSkewMs = 30_000L,
            nonceTtlMs = 120_000L,
            idempotencyTtlMs = 120_000L,
            elapsedMs = { mono },
            handledCommandStore = store,
        )
        val replayEnv = RemoteControlEnvelope("other-req", wall, "clamp-nonce", "key-1", "ping", null, "{}", "sig")
        val outArmed = guard.evaluate(replayEnv)
        assertTrue(
            "seeded nonce must still be armed inside the clamped TTL, got: $outArmed",
            outArmed is GuardOutcome.RejectedNonceReplay,
        )
        val conflictEnv = RemoteControlEnvelope("clamp-req", wall, "other-nonce", "key-1", "ping", null, "{}", "sig")
        val conflictArmed = guard.evaluate(conflictEnv)
        assertTrue(
            "seeded idem must still be armed inside the clamped TTL, got: $conflictArmed",
            conflictArmed is GuardOutcome.IdempotencyConflict,
        )

        // Real (monotonic) time passes the clamped TTL (120s); wall stays jumped back.
        mono += 125_000L
        val outExpired = guard.evaluate(replayEnv.copy(requestId = "other-req-2", nonce = "clamp-nonce"))
        assertTrue(
            "seeded nonce must expire at <= the clamped TTL despite the backward wall jump, got: $outExpired",
            outExpired is GuardOutcome.Accepted,
        )
        val conflictExpired = guard.evaluate(
            RemoteControlEnvelope("clamp-req-2", wall, "other-nonce-2", "key-1", "ping", null, "{}", "sig"),
        )
        assertTrue(
            "seeded idem must expire at <= the clamped TTL despite the backward wall jump, got: $conflictExpired",
            conflictExpired is GuardOutcome.Accepted,
        )
    }
}

/**
 * #854 test-only file-backed [HandledCommandStore] (tab-separated lines; "-" = absent digest).
 * Fail-closed load contract (#854): missing or truly empty file -> empty list; anything
 * unparseable throws [HandledCommandStoreUnavailableException] instead of skipping lines.
 */
private class TestFileStore(private val file: File) : HandledCommandStore {
    override fun loadRecords(): List<HandledCommandRecord> {
        if (!file.isFile) return emptyList()
        val text: String
        try {
            text = file.readText()
        } catch (_: java.io.FileNotFoundException) {
            return emptyList()
        } catch (e: Throwable) {
            throw HandledCommandStoreUnavailableException("test store read failed", e)
        }
        if (text.isEmpty()) return emptyList()
        if (text.isBlank()) throw HandledCommandStoreUnavailableException("test store whitespace-only")
        val out = ArrayList<HandledCommandRecord>()
        for (line in text.lineSequence()) {
            // Blank separators (e.g. the trailing newline saveRecords writes) are
            // skipped; a whole-file whitespace-only ledger stays corrupt above.
            if (line.isBlank()) continue
            val parts = line.split('\t')
            if (parts.size != 5) throw HandledCommandStoreUnavailableException("test store bad line")
            val kind = when (parts[0]) {
                "nonce" -> HandledCommandKind.NONCE
                "idem" -> HandledCommandKind.IDEM
                else -> throw HandledCommandStoreUnavailableException("test store bad kind")
            }
            val expires = parts[4].toLongOrNull()
                ?: throw HandledCommandStoreUnavailableException("test store bad expiry")
            val digest = if (parts[3] == "-") null else parts[3]
            out += HandledCommandRecord(kind, parts[1], parts[2], digest, expires)
        }
        return out
    }

    override fun saveRecords(records: List<HandledCommandRecord>) {
        val sb = StringBuilder()
        for (r in records) {
            sb.append(r.kind.name.lowercase()).append('\t')
                .append(r.keyId).append('\t')
                .append(r.id).append('\t')
                .append(r.fingerprintDigest ?: "-").append('\t')
                .append(r.expiresAtWallMs).append('\n')
        }
        val tmp = File(file.absolutePath + ".tmp")
        tmp.writeText(sb.toString())
        if (!tmp.renameTo(file)) throw IllegalStateException("ledger rename failed")
    }
}
