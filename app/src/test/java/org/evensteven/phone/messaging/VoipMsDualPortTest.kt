package org.evensteven.phone.messaging

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * Issue #738 D2: one line that has both the voip.ms 3CX direct token and a
 * message relay. Every server here is a loopback [ServerSocket] on 127.0.0.1;
 * there is no real network and no voip.ms, and the tokens are fake.
 */
class VoipMsDualPortTest {

    /** A loopback HTTP server that records every request it receives. */
    private class FakeServer {
        private val socket = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))
        val requests = CopyOnWriteArrayList<String>()
        @Volatile var code = 200
        @Volatile var body = ByteArray(0)
        @Volatile var hangMs = 0L

        val url: String get() = "http://127.0.0.1:${socket.localPort}"

        fun start() {
            thread(isDaemon = true) {
                try {
                    while (true) socket.accept().use { client ->
                        val input = client.getInputStream()
                        val head = StringBuilder()
                        while (!head.endsWith("\r\n\r\n")) head.append(input.read().toChar())
                        val size = Regex("Content-Length: (\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0
                        requests += head.toString() + String(input.readNBytes(size))
                        if (hangMs > 0) Thread.sleep(hangMs)
                        client.getOutputStream().run {
                            write("HTTP/1.1 $code X\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            write(body)
                            flush()
                        }
                    }
                } catch (_: IOException) {
                    // closed by the test, or the client hung up after its timeout
                }
            }
        }

        fun stop() = socket.close()
    }

    // Fake tokens only: the direct one is the voip.ms shape, the relay one is >= 32 characters.
    private val directToken = "tok-" + "d".repeat(40)
    private val relayToken = "tok-" + "r".repeat(40)
    private val direct = FakeServer()
    private val relay = FakeServer()

    private val config = VoipMsDirectConfig(directToken, "2265550100")
    private val directPort = VoipMsDirectPort(
        config,
        endpoint = "${direct.url}/api/3cx/msg",
        readTimeoutMs = 500,
    )
    private val relayPort = RelayMessagePort(MessageRelayConfig("${relay.url}/", relayToken), lineDidNorthAmerican = true)
    private val port = VoipMsDualPort(config, directPort, relayPort)

    init {
        direct.start()
        relay.start()
    }

    @After
    fun stop() {
        direct.stop()
        relay.stop()
    }

    /** Recorded answer shapes from voip.ms' 3CX address (numbers and ids replaced). */
    private val accepted = """{"data": {"id": 1160000001, "eventType": "message.sent",
        |"payload": {"id": 1160000001, "to": {"phone_number": "5195550001", "status": "sent"}, "medias": [], "type": "SMS"}}}""".trimMargin()
    private val refused = """{"data":{"eventType":"message.sending_failed","payload":{"status":"failed"}}}"""
    private val relayAccepted = """{"status": "accepted"}"""

    private fun message(
        ref: String = "relay-out:1",
        peer: String = "2265550199",
        text: String = "hi",
        media: List<ProviderMedia> = emptyList(),
    ) = ProviderOutgoing(ref, peer, text, media)

    @Test
    fun `fetch, media and wake go to the relay only`() {
        relay.body = """{"messages": [], "statuses": [], "cursor": "c1", "more": false}""".toByteArray()
        assertEquals(ProviderFetch.Page(emptyList(), emptyList(), "c1", false), port.fetch(""))
        relay.body = byteArrayOf(9, 8)
        assertArrayEquals(byteArrayOf(9, 8), port.media("11185577/0"))
        relay.body = ByteArray(0)
        assertTrue(port.wakeAt("https://push.example/x"))
        assertEquals(3, relay.requests.size)
        assertTrue(relay.requests[0].startsWith("GET /v1/messages?after= "))
        assertTrue(relay.requests[0].contains("Authorization: Bearer $relayToken"))
        assertTrue(relay.requests[1].startsWith("GET /v1/media/11185577/0 "))
        assertTrue(relay.requests[2].startsWith("POST /v1/push "))
        assertTrue("the direct address has no fetch side at all", direct.requests.isEmpty())
    }

    @Test
    fun `a serveable send posts once to direct with the token and the voip ms shape`() {
        direct.body = accepted.toByteArray()
        assertEquals(ProviderSendOutcome.Answered(ProviderStatus.ACCEPTED), port.send(message()))
        val sent = direct.requests.single()
        assertTrue(sent.startsWith("POST /api/3cx/msg "))
        assertTrue(sent.contains("Authorization: Bearer $directToken"))
        assertTrue(sent.contains("Content-Type: application/json"))
        val json = JSONObject(sent.substringAfter("\r\n\r\n"))
        assertEquals("+12265550100", json.getString("from"))
        assertEquals("+12265550199", json.getString("to"))
        assertEquals("hi", json.getString("text"))
        assertFalse(json.has("media_urls"))
        assertTrue("the relay must stay untouched", relay.requests.isEmpty())
    }

    @Test
    fun `a message the direct address cannot serve goes to the relay`() {
        relay.body = relayAccepted.toByteArray()
        val big = ByteArray(1_300_001)
        val cases = listOf(
            message(text = "x".repeat(161)) to "text without picture over 160",
            message(text = "x".repeat(2049), media = listOf(ProviderMedia("image/jpeg", byteArrayOf(1)))) to "text with picture over 2048",
            message(peer = "+441632960961") to "foreign number",
            message(media = List(4) { ProviderMedia("image/jpeg", byteArrayOf(1)) }) to "four pictures",
            message(media = listOf(ProviderMedia("image/jpeg", big))) to "one picture over 1300 kB",
            message(media = listOf(ProviderMedia("image/jpeg", ByteArray(700_000)), ProviderMedia("image/png", ByteArray(700_000)))) to "pictures over 1.2 MB together",
            message(media = listOf(ProviderMedia("image/webp", byteArrayOf(1)))) to "webp",
            message(media = listOf(ProviderMedia("video/quicktime", byteArrayOf(1)))) to "quicktime",
        )
        cases.forEachIndexed { i, (m, why) ->
            assertEquals(why, ProviderSendOutcome.Answered(ProviderStatus.ACCEPTED), port.send(m.copy(clientRef = "relay-out:r$i")))
        }
        assertEquals(cases.size, relay.requests.size)
        assertTrue("nothing may reach the direct address", direct.requests.isEmpty())
    }

    @Test
    fun `a wordless refusal from direct gets the interim wording and is not re-routed`() {
        direct.body = refused.toByteArray()
        // #738 D5: the direct port now names its wordless refusal.
        assertEquals(ProviderSendOutcome.Answered(ProviderStatus.REFUSED, VoipMsDirectPort.REFUSED_NO_REASON), port.send(message()))
        assertEquals(1, direct.requests.size)
        assertTrue("a refusal must not fall back to the relay and send the text twice", relay.requests.isEmpty())
    }

    @Test
    fun `a repeat of the same clientRef posts once because the held direct port remembers it`() {
        direct.body = accepted.toByteArray()
        val first = port.send(message(ref = "relay-out:same"))
        assertEquals(ProviderSendOutcome.Answered(ProviderStatus.ACCEPTED), first)
        assertEquals(first, port.send(message(ref = "relay-out:same", peer = "2265550200", text = "different")))
        assertEquals("one reference is one request", 1, direct.requests.size)
        assertTrue(relay.requests.isEmpty())
    }

    @Test
    fun `the dedupe belongs to the instance, which is why the service holds one`() {
        direct.body = accepted.toByteArray()
        val other = VoipMsDualPort(
            config,
            VoipMsDirectPort(config, endpoint = "${direct.url}/api/3cx/msg", readTimeoutMs = 500),
            relayPort,
        )
        assertEquals(ProviderSendOutcome.Answered(ProviderStatus.ACCEPTED), port.send(message(ref = "relay-out:twice")))
        assertEquals(ProviderSendOutcome.Answered(ProviderStatus.ACCEPTED), other.send(message(ref = "relay-out:twice")))
        assertEquals("a new instance cannot know the old one's references", 2, direct.requests.size)
    }

    @Test
    fun `a direct no answer is reported and never retried by the composite`() {
        direct.hangMs = 2_000
        direct.body = accepted.toByteArray()
        val ref = "relay-out:timeout"
        assertEquals(ProviderSendOutcome.NoAnswer, port.send(message(ref = ref)))
        assertEquals(ProviderSendOutcome.NoAnswer, port.send(message(ref = ref)))
        assertEquals(1, direct.requests.size)
        assertTrue("a no answer must never be retried over the relay", relay.requests.isEmpty())
    }

    @Test
    fun `the composite never promises a no answer retry`() {
        assertFalse(port.retriesNoAnswer)
        assertFalse("the direct route is the reason", directPort.retriesNoAnswer)
    }

    @Test
    fun `an unusable direct config sends over the relay`() {
        relay.body = relayAccepted.toByteArray()
        val blank = VoipMsDirectPort(VoipMsDirectConfig("", "2265550100"), endpoint = "${direct.url}/api/3cx/msg")
        val relayOnly = VoipMsDualPort(VoipMsDirectConfig("", "2265550100"), blank, relayPort)
        assertEquals(ProviderSendOutcome.Answered(ProviderStatus.ACCEPTED), relayOnly.send(message()))
        assertEquals(1, relay.requests.size)
        assertTrue(direct.requests.isEmpty())
    }

    @Test
    fun `the messages direct can serve still go direct`() {
        direct.body = accepted.toByteArray()
        val okay = listOf(
            message(text = "x".repeat(160)),
            message(text = "x".repeat(2048), media = listOf(ProviderMedia("image/jpeg", byteArrayOf(1)))),
            message(media = List(3) { ProviderMedia("image/gif", byteArrayOf(1)) }),
            message(media = listOf(ProviderMedia("audio/mp3", byteArrayOf(1)))),
            message(media = listOf(ProviderMedia("IMAGE/JPEG", byteArrayOf(1)))),
        )
        okay.forEachIndexed { i, m ->
            assertEquals("$m", ProviderSendOutcome.Answered(ProviderStatus.ACCEPTED), port.send(m.copy(clientRef = "relay-out:ok$i")))
        }
        assertEquals(okay.size, direct.requests.size)
        assertTrue(relay.requests.isEmpty())
    }

    @Test
    fun `a relay answer is reported as the relay said`() {
        relay.body = relayAccepted.toByteArray()
        assertEquals(ProviderSendOutcome.Answered(ProviderStatus.ACCEPTED), port.send(message(ref = "relay-out:a", text = "x".repeat(161))))
        relay.code = 422
        // #1145 signature 4: relay refusals carry a category reason so the
        // bubble can say why in plain words (never a reasonless failure).
        assertEquals(
            ProviderSendOutcome.Answered(ProviderStatus.REFUSED, ProviderSendAttempts.RELAY_REFUSED),
            port.send(message(ref = "relay-out:b", text = "x".repeat(161))),
        )
        relay.code = 502
        assertEquals(ProviderSendOutcome.NoAnswer, port.send(message(ref = "relay-out:c", text = "x".repeat(161))))
        assertTrue(direct.requests.isEmpty())
    }

    @Test
    fun `the composite is not a VoipMsDirectPort so the deliver switch cannot reroute it`() {
        // ProviderMessageService.deliver tests `port is VoipMsDirectPort && body > 160 && pictures.isEmpty()`
        // before handing over to the relay. The composite must not match that type test: its own
        // send() already routes (and a refused direct answer must not be sent again over the relay).
        // Class-identity assertions avoid statically-useless `is` checks under warnings-as-errors.
        assertNotEquals(VoipMsDirectPort::class, port::class)
        assertEquals(VoipMsDirectPort::class, directPort::class)
    }

    @Test
    fun `the composite prints no token or number`() {
        val text = port.toString()
        assertFalse(text.contains(directToken))
        assertFalse(text.contains(relayToken))
        assertFalse(text.contains("2265550100"))
    }
}
