package org.evensteven.phone.messaging

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.ServerSocket
import java.net.SocketException
import kotlin.concurrent.thread

/**
 * J4b pins for the relay port: token removal mid-flight must surface
 * an explicit refusal (never the uncertain no-answer retry loop, never
 * a silent success), the outgoing body must be byte-identical to the
 * authored text with the dedup reference travelling only in its own
 * field, and status names must never be upgraded to delivered.
 *
 * The unusable-config expectation is the J4b fix in
 * RelayMessagePort.send: on origin/main a cleared token threw inside
 * request() and was caught as NoAnswer.
 */
class RelayMessagePortJ4bTest {

    private val token = "t".repeat(40)
    private val server = ServerSocket(0)
    private val requests = mutableListOf<String>()
    @Volatile private var code = 200
    @Volatile private var body = ByteArray(0)
    private lateinit var serving: Thread
    private val goodPort = RelayMessagePort(
        MessageRelayConfig("http://127.0.0.1:${server.localPort}/", token), lineDidNorthAmerican = true,
    )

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

    private fun message(ref: String = "relay-out:j4b-1", text: String = "hi") =
        ProviderOutgoing(ref, "2265550199", text, emptyList())

    // Token removal mid-flight: production rebuilds the port per
    // deliver() from the stored config, so a cleared token arrives as
    // an unusable config. Nothing may be sent and the outcome must be
    // an explicit REFUSED, not NoAnswer (which retriesNoAnswer would
    // repeat forever with a credential that no longer exists).
    @Test
    fun `a cleared token refuses explicitly and sends nothing`() {
        val cleared = RelayMessagePort(
            MessageRelayConfig("http://127.0.0.1:${server.localPort}/", "")
        )
        val short = RelayMessagePort(
            MessageRelayConfig("http://127.0.0.1:${server.localPort}/", "short")
        )

        assertEquals(
            ProviderSendOutcome.Answered(ProviderStatus.REFUSED, ProviderSendAttempts.RELAY_REFUSED),
            cleared.send(message()),
        )
        assertEquals(
            ProviderSendOutcome.Answered(ProviderStatus.REFUSED, ProviderSendAttempts.RELAY_REFUSED),
            short.send(message(ref = "relay-out:j4b-2")),
        )
        assertTrue("nothing may leave the phone", requests.isEmpty())
    }

    @Test
    fun `send works before removal and refuses after the token is cleared`() {
        body = """{"status": "accepted"}""".toByteArray()
        assertEquals(
            ProviderSendOutcome.Answered(ProviderStatus.ACCEPTED),
            goodPort.send(message()),
        )
        assertEquals(1, requests.size)

        val afterRemoval = RelayMessagePort(
            MessageRelayConfig("http://127.0.0.1:${server.localPort}/", "")
        )
        assertEquals(
            ProviderSendOutcome.Answered(ProviderStatus.REFUSED, ProviderSendAttempts.RELAY_REFUSED),
            afterRemoval.send(message(ref = "relay-out:j4b-3")),
        )
        assertEquals(1, requests.size)
    }

    // Steve case 1: the outgoing body is byte-identical to the authored
    // text at the purest available seam (RelayMessageJson.outgoing).
    // The dedup reference is its own JSON field; it is never appended
    // to, or hidden inside, the text.
    @Test
    fun `outgoing text is byte identical and carries no appended marker`() {
        val authored = "  leading and trailing  \nsecond \"quoted\" \\ line" +
            " emoji \uD83D\uDE00 zwsp\u200B end "
        val json = JSONObject(
            RelayMessageJson.outgoing(
                ProviderOutgoing("relay-out:j4b-marker", "2265550199", authored, emptyList())
            )
        )

        assertEquals(authored, json.getString("text"))
        assertEquals(authored.toByteArray(Charsets.UTF_8).toList(), json.getString("text").toByteArray(Charsets.UTF_8).toList())
        assertEquals("relay-out:j4b-marker", json.getString("ref"))
        assertFalse(
            "the dedup reference must not appear inside the text",
            json.getString("text").contains("relay-out:j4b-marker"),
        )
        assertEquals(
            setOf("ref", "to", "text", "media"),
            json.keys().asSequence().toSet(),
        )
    }

    // Honest status mapping: only the relay's explicit "delivered"
    // becomes DELIVERED. An "undelivered" or unrecognised name stays
    // uncertain/pending, never a delivered claim. (The relay itself
    // reports carrier "undelivered" as "unknown", then "refused"; see the J4b python
    // suite for that path.)
    @Test
    fun `only an explicit delivered name maps to delivered`() {
        assertEquals(ProviderStatus.DELIVERED, RelayMessageJson.status("delivered"))
        assertEquals(ProviderStatus.ACCEPTED, RelayMessageJson.status("accepted"))
        assertEquals(ProviderStatus.UNKNOWN, RelayMessageJson.status("unknown"))
        assertEquals(ProviderStatus.REFUSED, RelayMessageJson.status("refused"))
        assertEquals(ProviderStatus.PENDING, RelayMessageJson.status("undelivered"))
        assertEquals(ProviderStatus.PENDING, RelayMessageJson.status("something new"))
        assertEquals(ProviderStatus.PENDING, RelayMessageJson.status(""))
    }

    @Test
    fun `a refused fetch keeps the outcome unavailable rather than empty`() {
        code = 401
        assertEquals(ProviderFetch.Unavailable("http_401"), goodPort.fetch(""))
    }
}
