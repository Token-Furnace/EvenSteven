package org.evensteven.phone.messaging

import org.json.JSONObject
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * #1457 send guard: voip.ms ambiguous recipient sink guard. Every server here
 * is a loopback sink on 127.0.0.1 that records every request; nothing may
 * leave for a refused recipient, on any route.
 */
class VoipMsSendGuard1457Test {

    private class FakeSink {
        private val socket = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))
        val requests = CopyOnWriteArrayList<String>()
        @Volatile var code = 200
        @Volatile var body = ByteArray(0)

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
                        client.getOutputStream().run {
                            write("HTTP/1.1 $code X\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            write(body)
                            flush()
                        }
                    }
                } catch (_: IOException) {
                    // closed by the test
                }
            }
        }

        fun stop() = socket.close()
    }

    private val directToken = "tok-" + "d".repeat(40)
    private val relayToken = "tok-" + "r".repeat(40)
    private val direct = FakeSink()
    private val relay = FakeSink()
    private val accepted = """{"data": {"id": 1160000001, "eventType": "message.sent",
        |"payload": {"id": 1160000001, "to": {"phone_number": "5195550001", "status": "sent"}, "medias": [], "type": "SMS"}}}""".trimMargin()
    private val relayAccepted = """{"status": "accepted"}"""

    private val config = VoipMsDirectConfig(directToken, "2265550100")
    private fun directPort() = VoipMsDirectPort(config, endpoint = "${direct.url}/api/3cx/msg", readTimeoutMs = 500)
    private fun relayPort() = RelayMessagePort(MessageRelayConfig("${relay.url}/", relayToken), lineDidNorthAmerican = true)
    private fun dualPort(): VoipMsDualPort =
        VoipMsDualPort(config, directPort(), relayPort())

    private fun lineRelayPort(did: String): ProviderMessagePort = LinePorts(
        tokens = { emptyMap() },
        relays = { mapOf("line" to MessageRelayConfig("${relay.url}/", relayToken)) },
        topics = { emptyMap() },
        didOf = { did },
        accountOf = { SipAccount(id = it, displayName = "Line", username = "123456_phone", password = "x", domain = "voip.ms", enabled = true) },
    ).portOf("line")!!

    @After
    fun stop() {
        direct.stop(); relay.stop()
    }

    private fun picture() = ProviderMedia("image/jpeg", byteArrayOf(1, 2, 3))
    private fun longText() = "x".repeat(161)

    private fun assertRefused(outcome: ProviderSendOutcome, sink: FakeSink, other: FakeSink) {
        assertEquals(ProviderStatus.REFUSED, (outcome as ProviderSendOutcome.Answered).status)
        assertTrue("reason must be actionable and non-empty", outcome.reason.isNotBlank())
        assertTrue("direct sink must stay empty", sink.requests.isEmpty())
        assertTrue("relay sink must stay empty", other.requests.isEmpty())
    }

    private fun storedRow(target: String, history: List<String>, text: String) =
        VoipMessageFactory.outgoing(
            accountId = "line",
            remoteAddress = providerThreadAddress(target, "example.test", history),
            remoteDisplayName = "",
            body = text,
            transport = VoipMessageTransport.VOIP_SMS_GATEWAY,
            timestampMs = 1L,
            newId = { "test-row" },
        )

    @Test
    fun `older explicit conversation cannot authorize a bare ambiguous destination`() {
        direct.start(); relay.start()
        direct.body = accepted.toByteArray()
        relay.body = relayAccepted.toByteArray()
        val history = listOf("+19123456789@example.test")
        val photo = storedRow("9123456789", history, "picture")
        val text = storedRow("9123456789", history, longText())
        assertRefused(dualPort().send(providerRequest(photo, listOf(picture()))), direct, relay)
        assertRefused(relayPort().send(providerRequest(text, emptyList())), direct, relay)
        assertEquals("9123456789@example.test", photo.remoteAddress)
        assertEquals(photo.remoteAddress, text.remoteAddress)
        assertNotEquals("line|" + history.single(), text.threadKey)
    }

    @Test
    fun `older bare conversation cannot strip explicit country from pictures or long text`() {
        direct.start(); relay.start()
        direct.body = accepted.toByteArray()
        relay.body = relayAccepted.toByteArray()
        val history = listOf("9123456789@example.test")
        val photo = storedRow("+19123456789", history, "picture")
        val text = storedRow("+19123456789", history, longText())
        val pictureResult = dualPort().send(providerRequest(photo, listOf(picture())))
        val textResult = relayPort().send(providerRequest(text, emptyList()))
        assertEquals(ProviderStatus.ACCEPTED, (pictureResult as ProviderSendOutcome.Answered).status)
        assertEquals(ProviderStatus.ACCEPTED, (textResult as ProviderSendOutcome.Answered).status)
        assertEquals("+19123456789@example.test", photo.remoteAddress)
        assertEquals(photo.remoteAddress, text.remoteAddress)
        val directJson = JSONObject(direct.requests.single().substringAfter("\r\n\r\n"))
        assertEquals("+19123456789", directJson.getString("to"))
        val payload = relay.requests.single().substringAfter("\r\n\r\n")
        assertRelayAccepts(payload, "9123456789")
    }

    // Exercise the same Relay.send validation as the server. Only the final provider is fake.
    private fun assertRelayAccepts(payload: String, expected: String) {
        val scripts = listOf(java.io.File("../scripts"), java.io.File("scripts"))
            .first { it.resolve("test_voipms_mms_relay.py").isFile }
        val check = """
            import json, sys
            from test_voipms_mms_relay import DID, Provider, relay
            request = json.load(sys.stdin)
            provider = Provider()
            server = relay.Relay(":memory:", provider)
            def send(to):
                return server.send(DID, request["ref"], to, request["text"], request["media"])
            if send("+1" + sys.argv[1])[0] != 400 or provider.sent:
                sys.exit("bad control: the relay must reject +1 before sending")
            code, body = send(request["to"])
            if code != 200 or body.get("status") != "accepted":
                sys.exit("relay rejected Android JSON: " + str(code))
            if [item["dst"] for item in provider.sent] != [sys.argv[1]]:
                sys.exit("provider did not receive the intended ten digits exactly once")
        """.trimIndent()
        val process = ProcessBuilder("python3", "-B", "-c", check, expected)
            .directory(scripts).redirectErrorStream(true).start()
        process.outputStream.bufferedWriter().use { it.write(payload) }
        val output = process.inputStream.bufferedReader().use { it.readText() }
        assertEquals(output, 0, process.waitFor())
        assertEquals(expected, JSONObject(payload).getString("to"))
    }

    @Test
    fun `stored explicit recipient survives request construction for first retry and pending rows`() {
        relay.start()
        relay.body = relayAccepted.toByteArray()
        val row = storedRow("+12265550100", emptyList(), longText())
        for (did in listOf("555", "2265550100")) {
            val states = listOf(VoipMessageStatus.SENDING, VoipMessageStatus.FAILED, VoipMessageStatus.SENDING)
            for (status in states) {
                val request = providerRequest(row.copy(status = status), emptyList())
                assertEquals(status == VoipMessageStatus.FAILED, request.retry)
                val before = relay.requests.size
                val result = lineRelayPort(did).send(request)
                assertEquals(ProviderStatus.ACCEPTED, (result as ProviderSendOutcome.Answered).status)
                assertEquals(before + 1, relay.requests.size)
                val json = JSONObject(relay.requests.last().substringAfter("\r\n\r\n"))
                assertEquals("+12265550100", request.peer)
                assertEquals("2265550100", json.getString("to"))
            }
        }
        assertTrue(direct.requests.isEmpty())
    }

    @Test
    fun `formatted recipients still use an equivalent conversation on the line`() {
        val history = listOf("2265550100@example.test", "+12265550100@example.test")
        assertEquals(history.first(), providerThreadAddress("(226) 555-0100", "example.test", history))
        assertEquals(history.last(), providerThreadAddress("(+1) 226-555-0100", "example.test", history))
    }

    // ── MUST-CASE 1: ambiguous foreign shapes never leave through any route ──

    private val foreignShapes = listOf(
        "98765 43210" to "IN mobile",
        "912 345-67-89" to "RU mobile no 8",
        "55 2234 5678" to "MX",
        "532 234 5678" to "TR no 0",
        "917 234 5678" to "PH no 0",
        "321 123 4567" to "CO mobile",
        "(987) 654-3210" to "formatted parens",
        "987-654-3210" to "formatted dashes",
        "9876543210@toronto.example" to "formatted host",
        "8 912 345-67-89" to "RU with trunk",
        "0 532 234 5678" to "TR with trunk",
    )

    @Test
    fun `ambiguous foreign shapes never reach the direct sink on any route`() {
        direct.start()
        direct.body = accepted.toByteArray()
        var n = 0
        for ((peer, why) in foreignShapes) {
            val port = VoipMsDirectPort(config, endpoint = "${direct.url}/api/3cx/msg", readTimeoutMs = 500)
            val picture = port.send(ProviderOutgoing("g1457-p-$n", peer, "hi", listOf(picture())))
            assertRefused(picture, direct, relay)
            val plain = port.send(ProviderOutgoing("g1457-t-$n", peer, longText(), emptyList()))
            assertRefused(plain, direct, relay)
            val short = port.send(ProviderOutgoing("g1457-s-$n", peer, "hi", emptyList()))
            assertRefused(short, direct, relay)
            n++
        }
        assertTrue("nothing may leave", direct.requests.isEmpty())
    }

    @Test
    fun `ambiguous foreign shapes never reach the relay or dual sink`() {
        direct.start(); relay.start()
        relay.body = relayAccepted.toByteArray()
        direct.body = accepted.toByteArray()
        var n = 0
        for ((peer, why) in foreignShapes) {
            val dual = dualPort()
            val picture = dual.send(ProviderOutgoing("g1457d-p-$n", peer, "hi", listOf(picture())))
            assertRefused(picture, direct, relay)
            val long = dual.send(ProviderOutgoing("g1457d-l-$n", peer, longText(), emptyList()))
            assertRefused(long, direct, relay)
            val plain = dual.send(ProviderOutgoing("g1457d-s-$n", peer, "hi", emptyList()))
            assertRefused(plain, direct, relay)
            val rp = relayPort()
            val viaRelay = rp.send(ProviderOutgoing("g1457r-$n", peer, longText(), emptyList()))
            assertRefused(viaRelay, direct, relay)
            n++
        }
        assertTrue("direct sink must stay empty", direct.requests.isEmpty())
        assertTrue("relay sink must stay empty", relay.requests.isEmpty())
    }

    @Test
    fun `no request contains the plus one rewrite of a refused foreign shape`() {
        direct.start()
        direct.body = accepted.toByteArray()
        val port = VoipMsDirectPort(config, endpoint = "${direct.url}/api/3cx/msg", readTimeoutMs = 500)
        port.send(ProviderOutgoing("g1457-hard", "98765 43210", "hi", emptyList()))
        assertTrue(direct.requests.isEmpty())
        for (r in direct.requests) assertFalse(r.contains("+1987"))
    }

    // ── MUST-CASE 2: explicit +1 reaches exactly one correct sink ──

    @Test
    fun `explicit plus one picture sends once to direct and never to the relay`() {
        direct.start(); relay.start()
        direct.body = accepted.toByteArray()
        val dual = dualPort()
        val out = dual.send(ProviderOutgoing("g1457-e1", "+1 226 555 0100", "hi", listOf(picture())))
        assertEquals(ProviderStatus.ACCEPTED, (out as ProviderSendOutcome.Answered).status)
        assertEquals(1, direct.requests.size)
        assertTrue("relay must stay untouched", relay.requests.isEmpty())
        val json = JSONObject(direct.requests.single().substringAfter("\r\n\r\n"))
        assertEquals("+12265550100", json.getString("to"))
    }

    @Test
    fun `explicit plus one with picture and long text sends exactly once across sinks`() {
        direct.start(); relay.start()
        direct.body = accepted.toByteArray()
        relay.body = relayAccepted.toByteArray()
        val dual = dualPort()
        val out = dual.send(ProviderOutgoing("g1457-e2", "(+1) 234-567-8901", longText(), listOf(picture())))
        assertEquals(ProviderStatus.ACCEPTED, (out as ProviderSendOutcome.Answered).status)
        assertEquals(1, direct.requests.size)
        assertTrue("relay sink zero when direct can serve", relay.requests.isEmpty())
        val json = JSONObject(direct.requests.single().substringAfter("\r\n\r\n"))
        assertEquals("+12345678901", json.getString("to"))
        // A long text without a picture the direct address cannot serve goes once to the relay.
        val viaRelay = dual.send(ProviderOutgoing("g1457-e2b", "+1 226 555 0100", longText(), emptyList()))
        assertEquals(ProviderStatus.ACCEPTED, (viaRelay as ProviderSendOutcome.Answered).status)
        assertEquals("the relay took it once, direct untouched", 1, relay.requests.size)
        assertEquals(1, direct.requests.size)
    }

    @Test
    fun `explicit plus one variants keep working one thread one sink`() {
        direct.start(); relay.start()
        direct.body = accepted.toByteArray()
        val dual = dualPort()
        for ((i, peer) in listOf("+ 1 234 567 8901", "+12265550100@toronto.example").withIndex()) {
            val out = dual.send(ProviderOutgoing("g1457-e3-$i", peer, "hi", listOf(picture())))
            assertEquals(ProviderStatus.ACCEPTED, (out as ProviderSendOutcome.Answered).status)
        }
        assertEquals(2, direct.requests.size)
        assertTrue(relay.requests.isEmpty())
        val repeat = dual.send(ProviderOutgoing("g1457-e3-0", "+ 1 234 567 8901", "different", emptyList()))
        assertEquals(ProviderStatus.ACCEPTED, (repeat as ProviderSendOutcome.Answered).status)
        assertEquals("same clientRef repeat answered from cache, no second request", 2, direct.requests.size)
    }

    // ── MUST-CASE 3: legitimate supported national use with trusted context ──

    @Test
    fun `bare attributable NANP still sends once via the correct sink`() {
        direct.start(); relay.start()
        direct.body = accepted.toByteArray()
        val dual = dualPort()
        val out = dual.send(ProviderOutgoing("g1457-n1", "2265550100", "hi", emptyList()))
        assertEquals(ProviderStatus.ACCEPTED, (out as ProviderSendOutcome.Answered).status)
        assertEquals(1, direct.requests.size)
        assertTrue(relay.requests.isEmpty())
        val json = JSONObject(direct.requests.single().substringAfter("\r\n\r\n"))
        assertEquals("+12265550100", json.getString("to"))
        val out2 = dual.send(ProviderOutgoing("g1457-n2", "9025550100", "hi", emptyList()))
        assertEquals(ProviderStatus.ACCEPTED, (out2 as ProviderSendOutcome.Answered).status)
        assertEquals(2, direct.requests.size)
        assertTrue(relay.requests.isEmpty())
        val json2 = JSONObject(direct.requests[1].substringAfter("\r\n\r\n"))
        assertEquals("+19025550100", json2.getString("to"))
    }

    // ── MUST-CASE 6: absent and conflicting context refuse ──

    @Test
    fun `absent line context refuses a bare national even attributable`() {
        assertEquals(
            VoipMsDirectPort.NO_LINE_COUNTRY,
            VoipMsRecipientGuard.refusal("2265550100", lineDidNorthAmerican = false),
        )
        direct.start(); relay.start()
        relay.body = relayAccepted.toByteArray()
        val foreignDid = VoipMsDirectConfig(directToken, "555")
        val dual = VoipMsDualPort(foreignDid, VoipMsDirectPort(foreignDid, endpoint = "${direct.url}/api/3cx/msg"), relayPort())
        val out = dual.send(ProviderOutgoing("g1457-c1", "2265550100", "hi", emptyList()))
        assertEquals(ProviderStatus.REFUSED, (out as ProviderSendOutcome.Answered).status)
        assertTrue(out.reason.isNotBlank())
        assertTrue(direct.requests.isEmpty())
        assertTrue(relay.requests.isEmpty())
    }

    @Test
    fun `line port refuses bare national without a valid DID but keeps explicit plus one and valid line`() {
        relay.start()
        relay.body = relayAccepted.toByteArray()

        val unknownLine = lineRelayPort("")
        val picture = unknownLine.send(ProviderOutgoing("g1457-line-p", "2265550100", "hi", listOf(picture())))
        assertEquals(ProviderStatus.REFUSED, (picture as ProviderSendOutcome.Answered).status)
        val longText = unknownLine.send(ProviderOutgoing("g1457-line-l", "2265550100", longText(), emptyList()))
        assertEquals(ProviderStatus.REFUSED, (longText as ProviderSendOutcome.Answered).status)
        val retry = unknownLine.send(ProviderOutgoing("g1457-line-l", "2265550100", "retry", emptyList()))
        assertEquals(ProviderStatus.REFUSED, (retry as ProviderSendOutcome.Answered).status)
        assertTrue("unknown line must not reach relay", relay.requests.isEmpty())

        val invalidDidLine = lineRelayPort("555")
        val invalidDid = invalidDidLine.send(ProviderOutgoing("g1457-line-d", "2265550100", "hi", emptyList()))
        assertEquals(ProviderStatus.REFUSED, (invalidDid as ProviderSendOutcome.Answered).status)
        assertTrue("invalid DID must not establish line country", relay.requests.isEmpty())

        val explicit = unknownLine.send(ProviderOutgoing("g1457-line-e", "+12265550100", "hi", emptyList()))
        assertEquals(ProviderStatus.ACCEPTED, (explicit as ProviderSendOutcome.Answered).status)
        assertEquals(1, relay.requests.size)

        val validLine = lineRelayPort("2265550100")
        val bare = validLine.send(ProviderOutgoing("g1457-line-v", "2265550100", "hi", emptyList()))
        assertEquals(ProviderStatus.ACCEPTED, (bare as ProviderSendOutcome.Answered).status)
        assertEquals(2, relay.requests.size)
    }

    @Test
    fun `overlapping national shapes refuse with and without context`() {
        assertEquals(VoipMsDirectPort.AMBIGUOUS_COUNTRY, VoipMsRecipientGuard.refusal("9123456789"))
        assertEquals(VoipMsDirectPort.AMBIGUOUS_COUNTRY, VoipMsRecipientGuard.refusal("9172345678"))
        assertEquals(VoipMsDirectPort.UNASSIGNED_AREA, VoipMsRecipientGuard.refusal("9876543210"))
        assertEquals(VoipMsDirectPort.UNASSIGNED_AREA, VoipMsRecipientGuard.refusal("5522345678"))
        assertEquals(VoipMsDirectPort.UNASSIGNED_AREA, VoipMsRecipientGuard.refusal("5322345678"))
    }

    @Test
    fun `formatting variants of an allowed explicit plus one keep working`() {
        direct.start(); relay.start()
        direct.body = accepted.toByteArray()
        val port = directPort()
        val out = port.send(ProviderOutgoing("g1457-f1", "+1 (226) 555-0100", "hi", emptyList()))
        assertEquals(ProviderStatus.ACCEPTED, (out as ProviderSendOutcome.Answered).status)
        assertEquals(1, direct.requests.size)
    }

    // ── MUST-CASE 7: refusal idempotent across retries ──

    @Test
    fun `a refused ambiguous message re-refuses with zero new requests`() {
        direct.start(); relay.start()
        direct.body = accepted.toByteArray()
        relay.body = relayAccepted.toByteArray()
        val dual = dualPort()
        val first = dual.send(ProviderOutgoing("g1457-r1", "98765 43210", "hi", emptyList()))
        assertRefused(first, direct, relay)
        val again = dual.send(ProviderOutgoing("g1457-r1", "98765 43210", "anything", emptyList()))
        assertRefused(again, direct, relay)
        val fresh = dualPort()
        val retried = fresh.send(ProviderOutgoing("g1457-r1", "98765 43210", "resend", emptyList()))
        assertRefused(retried, direct, relay)
        assertTrue(direct.requests.isEmpty())
        assertTrue(relay.requests.isEmpty())
    }

    // ── #1668: explicit +1 with dash/dot/paren separators must be accepted ──

    private fun assertExplicitPlusOneAcceptedOnFirstSendAndRetry(peer: String, label: String) {
        // Direct picture path (first send): explicit +1 must not be refused.
        direct.start(); relay.start()
        direct.body = accepted.toByteArray()
        relay.body = relayAccepted.toByteArray()
        val dual = dualPort()
        val out = dual.send(ProviderOutgoing("g1668-p-$label", peer, "hi", listOf(picture())))
        assertEquals("picture first send $peer", ProviderStatus.ACCEPTED, (out as ProviderSendOutcome.Answered).status)
        assertEquals("direct took picture $peer", 1, direct.requests.size)
        assertTrue("relay untouched for picture $peer", relay.requests.isEmpty())
        val json = JSONObject(direct.requests.last().substringAfter("\r\n\r\n"))
        assertEquals("+19125550123", json.getString("to"))

        // Retry / resend with same clientRef: answered from cache, no second request.
        val retry = dual.send(ProviderOutgoing("g1668-p-$label", peer, "hi again", listOf(picture())))
        assertEquals("picture retry $peer", ProviderStatus.ACCEPTED, (retry as ProviderSendOutcome.Answered).status)
        assertEquals("no second direct request on retry $peer", 1, direct.requests.size)
        assertTrue("relay still untouched on retry $peer", relay.requests.isEmpty())

        // Long text via relay path (first send + retry) using stored-row request construction.
        val row = storedRow(peer, emptyList(), longText())
        for (status in listOf(VoipMessageStatus.SENDING, VoipMessageStatus.FAILED, VoipMessageStatus.SENDING)) {
            val request = providerRequest(row.copy(status = status), emptyList())
            assertEquals("FAILED means retry $peer $status", status == VoipMessageStatus.FAILED, request.retry)
            val before = relay.requests.size
            val result = lineRelayPort("2265550100").send(request)
            assertEquals("relay accepted $peer $status", ProviderStatus.ACCEPTED, (result as ProviderSendOutcome.Answered).status)
            assertEquals("one relay request per attempt $peer $status", before + 1, relay.requests.size)
            val payload = relay.requests.last().substringAfter("\r\n\r\n")
            assertEquals("+19125550123", request.peer)
            assertEquals("9125550123", JSONObject(payload).getString("to"))
        }
        // Direct sink must remain only the picture send above.
        assertEquals("direct only picture $peer", 1, direct.requests.size)
        // Fresh port instance must also accept the same explicit +1 form (real retry path).
        direct.stop(); relay.stop()
    }

    @Test
    fun `explicit plus one with dash separator accepted on first send and retry`() {
        assertExplicitPlusOneAcceptedOnFirstSendAndRetry("+1-912-555-0123", "dash")
    }

    @Test
    fun `explicit plus one with paren separator accepted on first send and retry`() {
        assertExplicitPlusOneAcceptedOnFirstSendAndRetry("+1(912)555-0123", "paren")
    }

    @Test
    fun `explicit plus one with dot separator accepted on first send and retry`() {
        assertExplicitPlusOneAcceptedOnFirstSendAndRetry("+1.912.555.0123", "dot")
    }

    @Test
    fun `separator formatted ambiguous or non-explicit numbers still refused before any send`() {
        direct.start(); relay.start()
        direct.body = accepted.toByteArray()
        relay.body = relayAccepted.toByteArray()
        // Not explicit +1: separators must not make ambiguous/foreign bare numbers acceptable.
        val mustRefuse = listOf(
            "912-345-6789",      // ambiguous overlap, no +1
            "987-654-3210",      // unassigned area, no +1
            "912.345.6789",      // ambiguous overlap, dot separated, no +1
            "(912) 345-6789",    // ambiguous overlap, parens, no +1
        )
        for ((i, peer) in mustRefuse.withIndex()) {
            val out = dualPort().send(ProviderOutgoing("g1668-bad-$i", peer, "hi", emptyList()))
            assertEquals("must refuse $peer", ProviderStatus.REFUSED, (out as ProviderSendOutcome.Answered).status)
        }
        assertTrue("direct sink must stay empty for unclear", direct.requests.isEmpty())
        assertTrue("relay sink must stay empty for unclear", relay.requests.isEmpty())
    }
}

class VoipMsSendGuardSeamSourcePinTest {
    private val source: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
    ).first { it.exists() }.readText()

    @Test
    fun `sendSipMessage refuses an ambiguous recipient before any SIP dispatch`() {
        val guard = source.indexOf("VoipMsRecipientGuard.refusal(cleanTarget)")
        assertTrue("guard present in sendSipMessage", guard >= 0)
        val sip = source.indexOf("eng.sendSipMessage(accountId, cleanTarget, cleanBody)")
        assertTrue(sip > guard)
        val pieces = source.indexOf("sendCounterJoinPieces(")
        assertTrue(pieces > guard)
    }

    @Test
    fun `counterJoinOffer offers nothing for a refused recipient`() {
        val guard = source.indexOf("VoipMsRecipientGuard.refusal(target.trim())")
        assertTrue("guard present in counterJoinOffer", guard >= 0)
        val choose = source.indexOf("ProviderSendPolicy.Way.SIP) return null", guard)
        assertTrue(choose > guard)
    }
}
