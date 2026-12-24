package org.evensteven.phone.messaging

import org.evensteven.phone.messaging.ProviderSendAttempts

import org.json.JSONObject
import org.junit.After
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
import java.util.Base64
import kotlin.concurrent.thread

class VoipMsDirectPortTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val token = "tok-" + "t".repeat(40)
    private val SETUP = "This line's sending token or DID number is missing or invalid."
    private val LONG = "Over 160 characters without pictures needs this line's message server, and none is paired on this line."
    // #738 D5: the same sentences #1080 (#757) already carries in VoipMsDirectPort.
    private val NUMBER = "This is not a full US or Canadian phone number. Nothing was sent."
    private val LONG_WITH_PICTURE = "This text is too long to send with a picture. Nothing was sent."
    private val PICTURES = "Too many pictures, or one is too large or of a type that cannot be sent. Nothing was sent."
    private val server = ServerSocket(0)
    private val requests = mutableListOf<String>()
    @Volatile private var code = 200
    @Volatile private var body = ByteArray(0)
    @Volatile private var hangMs = 0L
    private lateinit var serving: Thread
    private val port = VoipMsDirectPort(
        VoipMsDirectConfig(token, "2265550100"),
        endpoint = "http://127.0.0.1:${server.localPort}/api/3cx/msg",
        readTimeoutMs = 500,
    )

    /** Recorded answer shapes from voip.ms' 3CX address (numbers and ids replaced). */
    private val accepted = """{"data": {"id": 1160000001, "eventType": "message.sent",
        |"payload": {"id": 1160000001, "to": {"phone_number": "5195550001", "status": "sent"}, "medias": [], "type": "SMS"}}}""".trimMargin()

    @Before
    fun serve() {
        hangMs = 0
        serving = thread(isDaemon = true) {
            try {
                while (true) server.accept().use { socket ->
                    val input = socket.getInputStream()
                    val head = StringBuilder()
                    while (!head.endsWith("\r\n\r\n")) head.append(input.read().toChar())
                    val size = Regex("Content-Length: (\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0
                    requests += head.toString() + String(input.readNBytes(size))
                    if (hangMs > 0) Thread.sleep(hangMs)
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

    private fun message(peer: String = "2265550199", text: String = "hi", media: List<ProviderMedia> = emptyList()) =
        ProviderOutgoing("relay-out:1", peer, text, media)

    @Test
    fun `accepted means the provider took it, never delivered`() {
        body = accepted.toByteArray()
        val outcome = port.send(message())
        assertEquals(ProviderSendOutcome.Answered(ProviderStatus.ACCEPTED), outcome)
        val sent = requests.single()
        assertTrue(sent.startsWith("POST /api/3cx/msg "))
        assertTrue(sent.contains("Authorization: Bearer $token"))
        assertTrue(sent.contains("Content-Type: application/json"))
        val json = JSONObject(sent.substringAfter("\r\n\r\n"))
        assertEquals("+12265550100", json.getString("from"))
        assertEquals("+12265550199", json.getString("to"))
        assertEquals("hi", json.getString("text"))
        assertFalse(json.has("media_urls"))
    }

    @Test
    fun `outgoing body goes out exactly as typed with no markers or hidden chars`() {
        body = accepted.toByteArray()
        val typed = "Exactly typed body §42 — rule"
        port.send(message(text = typed))
        val sent = requests.single()
        val json = JSONObject(sent.substringAfter("\r\n\r\n"))
        assertEquals(typed, json.getString("text"))
        assertFalse(json.has("cid"))
        assertFalse(json.has("marker"))
        assertFalse(json.has("tracking"))
    }

    @Test
    fun `the picture rides inside the request as a data address`() {
        val bytes = byteArrayOf(1, 2, 3, 4)
        body = accepted.toByteArray()
        assertEquals(
            ProviderSendOutcome.Answered(ProviderStatus.ACCEPTED),
            port.send(message(text = "with picture", media = listOf(ProviderMedia("image/jpeg", bytes)))),
        )
        val json = JSONObject(requests.single().substringAfter("\r\n\r\n"))
        val urls = json.getJSONArray("media_urls")
        assertEquals(1, urls.length())
        assertTrue(urls.getString(0).startsWith("data:image/jpeg;base64,"))
        assertEquals(
            "AQIDBA==",
            urls.getString(0).substringAfter("base64,"),
        )
    }

    // J4b Steve case 1: the outgoing body is byte-identical to the
    // authored text (emoji, quotes, backslash, newline, authored
    // zero-width char, trailing space) and the clientRef used for
    // dedup never leaks into the text.
    @Test
    fun `the outgoing text is byte identical to the authored text`() {
        body = accepted.toByteArray()
        val authored = " hi \"there\" \\ \nemoji \uD83D\uDE00 zwsp\u200B "
        assertEquals(
            ProviderSendOutcome.Answered(ProviderStatus.ACCEPTED),
            port.send(message(text = authored).copy(clientRef = "byte-identical-ref")),
        )
        val json = JSONObject(requests.single().substringAfter("\r\n\r\n"))
        assertEquals(authored, json.getString("text"))
        assertFalse(json.getString("text").contains("byte-identical-ref"))
    }

    // J4b case 11: after a send the token is removed, a fresh port
    // built from the cleared config refuses explicitly and sends
    // nothing — no silent drop, no retry loop.
    @Test
    fun `after the token is cleared a fresh port refuses explicitly`() {
        body = accepted.toByteArray()
        assertEquals(
            ProviderSendOutcome.Answered(ProviderStatus.ACCEPTED),
            port.send(message().copy(clientRef = "token-present")),
        )
        assertEquals(1, requests.size)

        val cleared = VoipMsDirectPort(
            VoipMsDirectConfig("", "2265550100"),
            endpoint = "http://127.0.0.1:${server.localPort}/api/3cx/msg",
            readTimeoutMs = 500,
        )
        assertEquals(
            ProviderSendOutcome.Answered(ProviderStatus.REFUSED, SETUP),
            cleared.send(message(text = "again").copy(clientRef = "token-gone")),
        )
        assertEquals(1, requests.size)
    }

    @Test
    fun `refusals are read from the payload, not the http code`() {
        for (answer in listOf(
            """{"data":{"eventType":"message.sending_failed","payload":{"status":"failed"}}}""",
            """{"data":{"eventType":"message.sending_failed","payload":{"status":"sending_failed"}}}""",
            """{"data":{"eventType":"message.sending_failed"}}""",
            """{"data":{"eventType":"message.failed"}}""",
        )) {
            body = answer.toByteArray()
            assertEquals(answer, ProviderSendOutcome.Answered(ProviderStatus.REFUSED, VoipMsDirectPort.REFUSED_NO_REASON), port.send(message().copy(clientRef = clientRefSafe())))
        }
    }

    @Test
    fun `anything else is no answer, and never delivered`() {
        for (answer in listOf(
            "<html>not json</html>",
            "",
            """{"data":{}}""",
            """{"unexpected":true}""",
            """{"data":{"eventType":"message.sent","payload":{"status":"delivered"}}}""",
        )) {
            body = answer.toByteArray()
            assertEquals(answer, ProviderSendOutcome.NoAnswer, port.send(message().copy(clientRef = clientRefSafe())))
        }
        code = 502
        assertEquals(ProviderSendOutcome.NoAnswer, port.send(message().copy(clientRef = clientRefSafe())))
        code = 401
        assertEquals(ProviderSendOutcome.Answered(ProviderStatus.REFUSED, VoipMsDirectPort.REFUSED_AUTH), port.send(message().copy(clientRef = clientRefSafe())))
        code = 200
    }

    @Test
    fun `a definitive auth refusal is refused, not unknown`() {
        // J4 (S12/S13): HTTP 401/403 from voip.ms refuse the token/line
        // before the message is accepted — nothing was sent, so the
        // outcome is REFUSED (a FAILED row the user can act on), never
        // the uncertain neutral NoAnswer. A 502 and a malformed 200
        // answer stay NoAnswer: acceptance cannot be ruled out there.
        code = 401
        assertEquals(
            ProviderSendOutcome.Answered(ProviderStatus.REFUSED, VoipMsDirectPort.REFUSED_AUTH),
            port.send(message().copy(clientRef = clientRefSafe())),
        )
        code = 403
        assertEquals(
            ProviderSendOutcome.Answered(ProviderStatus.REFUSED, VoipMsDirectPort.REFUSED_AUTH),
            port.send(message().copy(clientRef = clientRefSafe())),
        )
        code = 502
        assertEquals(ProviderSendOutcome.NoAnswer, port.send(message().copy(clientRef = clientRefSafe())))
        code = 200
        body = "<html>not json</html>".toByteArray()
        assertEquals(ProviderSendOutcome.NoAnswer, port.send(message().copy(clientRef = clientRefSafe())))
    }

    @Test
    fun `every checkable limit is refused before any request leaves`() {
        val big = ByteArray(1_300_001)
        val cases = listOf(
            message(peer = "100") to "extension",
            message(peer = "1555") to "short code",
            message(peer = "+441632960961") to "foreign number",
            message(text = "x".repeat(161)) to "text without picture over 160",
            message(text = "x".repeat(159) + "😀") to "text without picture over 160 counting an emoji as two",
            message(text = "x".repeat(2049), media = listOf(ProviderMedia("image/jpeg", byteArrayOf(1)))) to "text with picture over 2048",
            message(media = List(4) { ProviderMedia("image/jpeg", byteArrayOf(1)) }) to "four pictures",
            message(media = listOf(ProviderMedia("image/jpeg", big))) to "one picture over 1300 kB",
            message(media = listOf(ProviderMedia("image/jpeg", ByteArray(700_000)), ProviderMedia("image/png", ByteArray(700_000)))) to "pictures over 1.2 MB together",
            message(media = listOf(ProviderMedia("image/webp", byteArrayOf(1)))) to "webp",
            message(media = listOf(ProviderMedia("video/quicktime", byteArrayOf(1)))) to "quicktime",
            message(media = listOf(ProviderMedia("text/jpeg", byteArrayOf(1)))) to "text with an allowed subtype",
            message(media = listOf(ProviderMedia("foo/jpg", byteArrayOf(1)))) to "unknown type with an allowed subtype",
        )
        for ((m, why) in cases) {
            // #738 D5: no local refusal may come back with an empty reason.
            val reason = when (why) {
                "extension", "short code", "foreign number" -> NUMBER
                "text without picture over 160", "text without picture over 160 counting an emoji as two" -> LONG
                "text with picture over 2048" -> LONG_WITH_PICTURE
                else -> PICTURES
            }
            val answer = port.send(m.copy(clientRef = "ref-$why")) as ProviderSendOutcome.Answered
            assertEquals(why, ProviderSendOutcome.Answered(ProviderStatus.REFUSED, reason), answer)
            // Our own check has words of its own and never blames voip.ms.
            assertTrue(why, VoipMsDirectPort.isLocalRefusal(answer.reason))
            assertFalse(why, answer.reason.contains("voip.ms"))
        }
        assertTrue("nothing may leave the phone", requests.isEmpty())
    }

    @Test
    fun `the limits that are allowed reach the provider`() {
        body = accepted.toByteArray()
        val okay = listOf(
            message(text = "x".repeat(160)),
            // String.length 160 (158 letters + one emoji): the port counts length, not bytes.
            message(text = "x".repeat(158) + "😀"),
            message(text = "x".repeat(159) + "😀", media = listOf(ProviderMedia("image/jpeg", byteArrayOf(1)))),
            message(text = "x".repeat(326), media = listOf(ProviderMedia("image/jpeg", byteArrayOf(1)))),
            message(text = "x".repeat(2048), media = listOf(ProviderMedia("image/jpeg", byteArrayOf(1)))),
            message(media = List(3) { ProviderMedia("image/gif", byteArrayOf(1)) }),
            message(media = listOf(ProviderMedia("audio/mp3", byteArrayOf(1)))),
            message(media = listOf(ProviderMedia("audio/x-wav", byteArrayOf(1)))),
            message(media = listOf(ProviderMedia("video/3gpp", byteArrayOf(1)))),
            message(media = listOf(ProviderMedia("image/pjpeg", byteArrayOf(1)))),
        )
        for (m in okay) assertEquals("$m", ProviderSendOutcome.Answered(ProviderStatus.ACCEPTED), port.send(m.copy(clientRef = "ok-${counter++}")))
        assertEquals(okay.size, requests.size)
    }

    @Test
    fun `a repeat of the same clientRef never posts twice`() {
        body = accepted.toByteArray()
        val first = port.send(message())
        assertEquals(ProviderSendOutcome.Answered(ProviderStatus.ACCEPTED), first)
        assertEquals(ProviderSendOutcome.Answered(ProviderStatus.ACCEPTED), port.send(message(text = "different")))
        assertEquals(ProviderSendOutcome.Answered(ProviderStatus.ACCEPTED), port.send(message(peer = "2265550200")))
        assertEquals(1, requests.size)
    }

    @Test
    fun `a refused message is cached too, and a repeat sends nothing`() {
        assertEquals(
            ProviderSendOutcome.Answered(ProviderStatus.REFUSED, NUMBER),
            port.send(message(peer = "100")),
        )
        assertEquals(
            ProviderSendOutcome.Answered(ProviderStatus.REFUSED, NUMBER),
            port.send(message(peer = "100", text = "anything")),
        )
        assertTrue(requests.isEmpty())
    }

    @Test
    fun `after a timeout the answer is unknown, and the repeat sends nothing again`() {
        hangMs = 2_000
        body = accepted.toByteArray()
        val ref = clientRefSafe()
        val first = port.send(message().copy(clientRef = ref))
        assertEquals(ProviderSendOutcome.NoAnswer, first)
        assertEquals(ProviderSendOutcome.NoAnswer, port.send(message().copy(clientRef = ref)))
        assertEquals(1, requests.size)
    }

    @Test
    fun `an answer that echoes too much is no answer`() {
        body = ByteArray(5_000_000)
        assertEquals(ProviderSendOutcome.NoAnswer, port.send(message().copy(clientRef = clientRefSafe())))
    }

    @Test
    fun `the token cannot fetch, media or wake`() {
        assertEquals(ProviderFetch.Unavailable("direct_no_fetch"), port.fetch(""))
        assertNull(port.media("1/0"))
        assertFalse(port.wakeAt("https://push.example/x"))
        assertTrue(requests.isEmpty())
    }

    @Test
    fun `media content types are canonicalized to a mime voip ms reads`() {
        body = accepted.toByteArray()
        assertEquals(
            ProviderSendOutcome.Answered(ProviderStatus.ACCEPTED),
            port.send(message().copy(clientRef = clientRefSafe(), media = listOf(ProviderMedia("IMAGE/JPEG", byteArrayOf(1))))),
        )
        assertEquals(
            ProviderSendOutcome.Answered(ProviderStatus.ACCEPTED),
            port.send(message().copy(clientRef = clientRefSafe(), media = listOf(ProviderMedia("jpg", byteArrayOf(2))))),
        )
        assertEquals(
            ProviderSendOutcome.Answered(ProviderStatus.ACCEPTED),
            port.send(message().copy(clientRef = clientRefSafe(), media = listOf(ProviderMedia("audio/x-wav", byteArrayOf(3))))),
        )
        val urls = requests.map { JSONObject(it.substringAfter("\r\n\r\n")).getJSONArray("media_urls").getString(0) }
        assertEquals("data:image/jpeg;base64,AQ==", urls[0])
        assertEquals("data:image/jpeg;base64,Ag==", urls[1])
        assertEquals("data:audio/wav;base64,Aw==", urls[2])
    }

    @Test
    fun `a non-positive read timeout is refused at construction`() {
        try {
            VoipMsDirectPort(VoipMsDirectConfig(token, "2265550100"), readTimeoutMs = 0)
            throw AssertionError("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
        }
        try {
            VoipMsDirectPort(VoipMsDirectConfig(token, "2265550100"), readTimeoutMs = -1)
            throw AssertionError("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun `an endpoint that is not https is refused at construction`() {
        try {
            VoipMsDirectPort(VoipMsDirectConfig(token, "2265550100"), endpoint = "http://relay.example/api/3cx/msg")
            throw AssertionError("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
        }
        VoipMsDirectPort(VoipMsDirectConfig(token, "2265550100"), endpoint = "http://127.0.0.1:1/api/3cx/msg")
    }

    @Test
    fun `the token stays out of toString`() {
        assertFalse(VoipMsDirectConfig(token, "2265550100").toString().contains(token))
        assertFalse(VoipMsDirectConfig(token, "2265550100").toString().contains("2265550100"))
    }

    @Test
    fun `an unusable config refuses without a request`() {
        val blank = VoipMsDirectPort(VoipMsDirectConfig("", "2265550100"), endpoint = "http://127.0.0.1:${server.localPort}/api/3cx/msg")
        assertEquals(ProviderSendOutcome.Answered(ProviderStatus.REFUSED, SETUP), blank.send(message().copy(clientRef = clientRefSafe())))
        val badFrom = VoipMsDirectPort(VoipMsDirectConfig(token, "555"), endpoint = "http://127.0.0.1:${server.localPort}/api/3cx/msg")
        assertEquals(ProviderSendOutcome.Answered(ProviderStatus.REFUSED, SETUP), badFrom.send(message().copy(clientRef = clientRefSafe())))
        assertTrue(requests.isEmpty())
    }

    @Test
    fun `a long text refusal names the limit and relay while a provider refusal names its missing reason`() {
        val long = message(text = "x".repeat(161)).copy(clientRef = clientRefSafe())
        assertEquals(ProviderSendOutcome.Answered(ProviderStatus.REFUSED, LONG), port.send(long))
        assertEquals(ProviderSendOutcome.Answered(ProviderStatus.REFUSED, LONG), port.send(long.copy(text = "y".repeat(161), clientRef = clientRefSafe())))
        assertTrue(requests.isEmpty())

        body = """{"data":{"eventType":"message.sending_failed","payload":{"status":"failed"}}}""".toByteArray()
        assertEquals(
            ProviderSendOutcome.Answered(ProviderStatus.REFUSED, VoipMsDirectPort.REFUSED_NO_REASON),
            port.send(message().copy(clientRef = clientRefSafe())),
        )
        assertEquals(1, requests.size)
    }

    private var counter = 0
    private fun clientRefSafe(): String = "relay-out:${++counter}"
}
