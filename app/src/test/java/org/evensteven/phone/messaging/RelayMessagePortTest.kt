package org.evensteven.phone.messaging

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.ServerSocket
import java.net.SocketException
import kotlin.concurrent.thread

class RelayMessagePortTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val token = "t".repeat(40)
    private val server = ServerSocket(0)
    private val requests = mutableListOf<String>()
    @Volatile private var code = 200
    @Volatile private var body = ByteArray(0)
    private lateinit var serving: Thread
    private val port = RelayMessagePort(MessageRelayConfig("http://127.0.0.1:${server.localPort}/", token), lineDidNorthAmerican = true)

    /** Recorded from the relay on 2026-12-19, numbers and texts replaced. */
    private val recorded = """{"messages": [
        {"peer": "2265550199", "time": 1797661994, "text": "long text", "media": [], "id": "11185304"},
        {"peer": "2265550199", "time": 1797674542, "text": "", "media": [{"ref": "11185577/0", "type": "image/png"}], "id": "11185577"}],
        "statuses": [{"ref": "relay-out:1", "status": "delivered"}, {"ref": "relay-out:2", "status": "something new"}],
        "cursor": "ab12cd34-7", "more": true}"""

    @Before
    fun serve() {
        serving = thread(isDaemon = true) {
            try {
                while (true) server.accept().use { socket ->
                    val input = socket.getInputStream()
                    val head = StringBuilder()
                    while (!head.endsWith("\r\n\r\n")) head.append(input.read().toChar())
                    val size = Regex("Content-Length: (\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0
                    requests += head.toString() + String(input.readNBytes(size))
                    socket.getOutputStream().run {
                        write("HTTP/1.1 $code X\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(body)
                        flush()
                    }
                }
            } catch (_: SocketException) {
                // closed by the test
            }
        }
    }

    @After
    fun stop() = server.close()

    @Test
    fun `a page is read and the token is sent`() {
        body = recorded.toByteArray()
        val page = port.fetch("ab12cd34-5") as ProviderFetch.Page
        assertEquals(listOf("11185304", "11185577"), page.incoming.map { it.providerId })
        assertEquals(1797674542000L, page.incoming[1].timestampMs)
        assertEquals(ProviderMediaRef("11185577/0", "image/png"), page.incoming[1].media.single())
        assertEquals(listOf(ProviderStatus.DELIVERED, ProviderStatus.PENDING), page.statuses.map { it.status })
        assertTrue(page.more)
        assertTrue(requests.single().startsWith("GET /v1/messages?after=ab12cd34-5 "))
        assertTrue(requests.single().contains("Authorization: Bearer $token"))
    }

    @Test
    fun `errors are categories`() {
        code = 502
        assertEquals(ProviderFetch.Unavailable("http_502"), port.fetch(""))
        code = 200
        body = "<html>".toByteArray()
        assertEquals(ProviderFetch.Unavailable("bad_answer"), port.fetch(""))
        server.close()
        serving.join(10_000) // until then one more request could still be answered
        assertEquals(ProviderFetch.Unavailable("network"), port.fetch(""))
    }

    @Test
    fun `only a clear answer ends a send`() {
        val message = ProviderOutgoing("relay-out:1", "2265550199", "hi \"there\"", listOf(ProviderMedia("image/png", byteArrayOf(1, 2, 3))))
        body = """{"status": "accepted"}""".toByteArray()
        assertEquals(ProviderSendOutcome.Answered(ProviderStatus.ACCEPTED), port.send(message))
        assertTrue(requests.single().contains("\"data\":\"AQID\""))
        code = 422
        body = """{"error":"relay refused it"}""".toByteArray()
        assertEquals(ProviderSendOutcome.Answered(ProviderStatus.REFUSED, "relay refused it"), port.send(message))
        code = 502
        assertEquals(ProviderSendOutcome.NoAnswer, port.send(message))
        code = 401
        body = """{"error":"bad token"}""".toByteArray()
        // The desktop JDK drops the error body of a 401 to a streamed POST (Android keeps it),
        // so only the refusal itself can be checked here.
        assertEquals(ProviderStatus.REFUSED, (port.send(message) as ProviderSendOutcome.Answered).status)
    }

    @Test
    fun `a definitive auth refusal is refused, not unknown`() {
        // J4 (S13): 401/403 mean the relay refused the token/line before
        // looking at the message — nothing was sent downstream, so the
        // outcome is REFUSED (surfaces as a FAILED row the user can act
        // on), never the uncertain neutral NoAnswer. A 502 gateway answer
        // and a malformed 200 answer stay NoAnswer: acceptance cannot be
        // ruled out there, and REFUSED would invite a duplicate resend.
        val message = ProviderOutgoing("relay-out:401", "2265550199", "hi", emptyList())
        code = 401
        body = """{"error":"bad token"}""".toByteArray()
        assertEquals(ProviderStatus.REFUSED, (port.send(message) as ProviderSendOutcome.Answered).status)
        code = 403
        body = """{"error":"forbidden"}""".toByteArray()
        assertEquals(ProviderStatus.REFUSED, (port.send(message) as ProviderSendOutcome.Answered).status)
        code = 502
        assertEquals(ProviderSendOutcome.NoAnswer, port.send(message))
        code = 200
        body = "<html>not json</html>".toByteArray()
        assertEquals(ProviderSendOutcome.NoAnswer, port.send(message))
    }

    @Test
    fun `a refused answer carries the relay provider words verbatim`() {
        val message = ProviderOutgoing("relay-out:9", "2265550199", "hi", emptyList())
        body = """{"status": "refused", "reason": "no_login"}""".toByteArray()
        assertEquals(ProviderSendOutcome.Answered(ProviderStatus.REFUSED, "no_login"), port.send(message))
        body = """{"status": "refused", "reason": "error"}""".toByteArray()
        assertEquals(ProviderSendOutcome.Answered(ProviderStatus.REFUSED, "error"), port.send(message))
        body = """{"status": "refused"}""".toByteArray()
        assertEquals(ProviderSendOutcome.Answered(ProviderStatus.REFUSED, ""), port.send(message))
        code = 422
        body = """{"error": "too_large_or_unsupported"}""".toByteArray()
        assertEquals(ProviderSendOutcome.Answered(ProviderStatus.REFUSED, "too_large_or_unsupported"), port.send(message))
        code = 409
        body = """{"error": "ref_reused"}""".toByteArray()
        assertEquals(ProviderSendOutcome.Answered(ProviderStatus.REFUSED, "ref_reused"), port.send(message))
        code = 400
        code = 403
        body = """{"error": "forbidden_line"}""".toByteArray()
        assertEquals(ProviderSendOutcome.Answered(ProviderStatus.REFUSED, "forbidden_line"), port.send(message))
        // The desktop JDK drops the error body of a 401 to a streamed POST (Android keeps it),
        // so only the refusal itself can be checked here.
        code = 401
        body = """{"error": "unauthorized"}""".toByteArray()
        assertEquals(ProviderStatus.REFUSED, (port.send(message) as ProviderSendOutcome.Answered).status)
        code = 400
        body = """{"error": "bad_request"}""".toByteArray()
        assertEquals(ProviderSendOutcome.Answered(ProviderStatus.REFUSED, "bad_request"), port.send(message))
        code = 413
        body = ByteArray(0)
        assertEquals(ProviderSendOutcome.Answered(ProviderStatus.REFUSED, org.evensteven.phone.messaging.ProviderSendAttempts.RELAY_REFUSED), port.send(message))
    }

    @Test
    fun `media refs cannot leave their path`() {
        body = byteArrayOf(9, 8)
        assertArrayEquals(body, port.media("11185577/0"))
        assertNull(port.media("../messages"))
        assertEquals(1, requests.size)
    }

    @Test
    fun `only https or this device, and the token stays out of logs`() {
        assertTrue(MessageRelayConfig("https://relay.example", token).isUsable)
        assertFalse(MessageRelayConfig("http://relay.example", token).isUsable)
        assertFalse(MessageRelayConfig("https://relay.example", "short").isUsable)
        assertFalse(MessageRelayConfig("https://relay.example", token, "abc").isUsable)
        assertFalse(MessageRelayConfig("https://relay.example", token).toString().contains(token))
    }

    @Test
    fun `pictures are missing until their file is complete`() {
        val store = ProviderMediaStore(folder.root)
        store.add("relay:a:1", "a", listOf(ProviderMediaRef("1/0", "image/png")), nowMs = 1_000)
        assertEquals(listOf("1/0"), store.missing("a", 5_000, nowMs = 2_000).map { it.ref })
        assertTrue(store.missing("b", 5_000, nowMs = 2_000).isEmpty())
        assertTrue(store.missing("a", 5_000, nowMs = 9_000).isEmpty())
        store.save("b", "1/0", byteArrayOf(1))
        val before = store.items("relay:a:1")
        assertFalse(before.single().isReady)
        store.save("a", "1/0", byteArrayOf(1))
        assertTrue(store.items("relay:a:1").single().isReady)
        assertFalse("the screen must see a change", before == store.items("relay:a:1"))
        store.addOutgoing("relay-out:1", "a", listOf(ProviderMedia("image/png", byteArrayOf(5))))
        assertArrayEquals(byteArrayOf(5), store.outgoing("relay-out:1").single().bytes)
        store.delete("relay:a:1")
        assertTrue(store.items("relay:a:1").isEmpty())
    }

    @Test
    fun `a scanned code says where, which number and the one-time code`() {
        val offer = RelayPairingOffer.parse(" evensteven-pair:?u=https%3A%2F%2Fhome.example%2Fr-1%2F&d=2265550100&c=abcdefghijklmnopqrstuvwx\n")!!
        assertEquals(listOf("https://home.example/r-1", "home.example", "2265550100"), listOf(offer.url, offer.host, offer.number))
        assertFalse(offer.toString().contains("abcdef"))
        for (bad in listOf(
            "https://home.example",
            "evensteven-pair:?u=http%3A%2F%2Fhome.example&d=2265550100&c=abcdefghijklmnopqrstuvwx",
            "evensteven-pair:?u=https%3A%2F%2Fa%40home.example&d=2265550100&c=abcdefghijklmnopqrstuvwx",
            "evensteven-pair:?u=https%3A%2F%2Fhome.example&d=911&c=abcdefghijklmnopqrstuvwx",
            "evensteven-pair:?u=https%3A%2F%2Fhome.example&d=2265550100&c=short",
            "evensteven-pair:?u=https%3A%2F%2Fhome.example&d=2265550100",
        )) assertNull(bad, RelayPairingOffer.parse(bad))
    }

    @Test
    fun `pairing turns the code into a token, only for the number on the code`() {
        val offer = RelayPairingOffer("http://127.0.0.1:${server.localPort}", "2265550100", "abcdefghijklmnopqrstuvwx")
        body = """{"did": "2265550100", "token": "$token"}""".toByteArray()
        assertEquals(MessageRelayConfig(offer.url, token), RelayMessagePort.pair(offer))
        assertTrue(requests.single().startsWith("POST /v1/pair ") && requests.single().endsWith("""{"code":"abcdefghijklmnopqrstuvwx"}"""))
        body = """{"did": "2265550101", "token": "$token"}""".toByteArray()
        assertNull(RelayMessagePort.pair(offer))
        code = 401
        assertNull(RelayMessagePort.pair(offer))
    }

    @Test
    fun `the relay is told where to wake the phone`() {
        assertTrue(port.wakeAt("https://push.example/x"))
        assertTrue(requests.single().startsWith("POST /v1/push ") && requests.single().contains("push.example"))
        code = 502
        assertFalse(port.wakeAt(""))
    }

    @Test
    fun `the carrier's reason reaches the phone with a status and with an answer`() {
        body = """{"status": "refused", "reason": "limit_reached"}""".toByteArray()
        val message = ProviderOutgoing("relay-out:1", "2265550199", "hi", emptyList())
        assertEquals(ProviderSendOutcome.Answered(ProviderStatus.REFUSED, "limit_reached"), port.send(message))
        assertFalse(requests.last().contains("retry"))
        port.send(message.copy(retry = true))
        assertTrue(requests.last().contains("\"retry\":true"))

        val page = RelayMessageJson.page(
            """{"messages": [], "statuses": [{"ref": "r", "status": "unknown", "reason": "undelivered"}], "cursor": "a-1", "more": false}""",
        )
        assertEquals(listOf(ProviderStatusChange("r", ProviderStatus.UNKNOWN, "undelivered")), page.statuses)
    }
}
