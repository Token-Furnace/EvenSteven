package org.evensteven.phone.messaging

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import kotlin.concurrent.thread

class NtfyMailboxPortTest {

    private val line = "+12265550100"

    /** Plain HTTP over a socket: com.sun.net.httpserver is not on Android's unit-test classpath. */
    private class FakeServer(host: String = "127.0.0.1") : AutoCloseable {
        private val socket = ServerSocket(0, 50, InetAddress.getByName(host))
        val requests: MutableList<String> = Collections.synchronizedList(mutableListOf())
        @Volatile var page: ByteArray = ByteArray(0)
        @Volatile var attachment: ByteArray = ByteArray(0)
        val port: Int = socket.localPort
        val baseUrl: String = "http://$host:$port"
        val topicUrl: String get() = "$baseUrl/topic"

        init {
            thread(isDaemon = true) {
                while (!socket.isClosed) {
                    val client = runCatching { socket.accept() }.getOrNull() ?: break
                    runCatching { client.use { answer(it) } }
                }
            }
        }

        private fun answer(client: Socket) {
            val reader = client.getInputStream().bufferedReader(Charsets.ISO_8859_1)
            val target = reader.readLine().split(' ')[1]
            while (!reader.readLine().isNullOrEmpty()) Unit // headers
            requests += target
            val (status, body) = when (target.substringBefore('?')) {
                "/topic/json" -> "200 OK" to page
                "/topic/att" -> "200 OK" to attachment
                "/redirect" -> "302 Found\r\nLocation: /target" to ByteArray(0)
                "/target" -> "200 OK" to "target".toByteArray()
                else -> "404 Not Found" to ByteArray(0)
            }
            client.getOutputStream().apply {
                write("HTTP/1.1 $status\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                write(body)
                flush()
            }
        }

        override fun close() = socket.close()
    }

    private val servers = mutableListOf<FakeServer>()
    private fun server(): FakeServer = FakeServer().also { servers += it }

    @After
    fun stopServers() {
        servers.forEach { runCatching { it.close() } }
        servers.clear()
    }

    private fun webhook(id: Any = 1160000001L): JSONObject = JSONObject().put(
        "data",
        JSONObject()
            .put("event_type", "message.received")
            .put(
                "payload",
                JSONObject()
                    .put("id", id)
                    .put("from", JSONObject().put("phone_number", "+15195550001"))
                    .put("to", JSONArray().put(JSONObject().put("phone_number", "+12265550100")))
                    .put("text", "Hello")
                    .put("type", "SMS")
                    .put("received_at", "2026-12-19T17:17:00Z")
                    .put("media", JSONArray()),
            ),
    )

    private fun freqPayload(root: JSONObject): JSONObject =
        root.getJSONObject("data").getJSONObject("payload")

    private fun freqData(root: JSONObject): JSONObject = root.getJSONObject("data")

    private fun ntfyLine(
        id: String?,
        event: String = "message",
        body: String? = null,
        attachment: JSONObject? = null,
    ): String {
        val entry = JSONObject().put("time", 1L).put("event", event).put("topic", "topic")
        if (id != null) entry.put("id", id)
        if (body != null) entry.put("message", body)
        if (attachment != null) entry.put("attachment", attachment)
        return entry.toString()
    }

    private fun pageOf(vararg lines: String): ByteArray =
        (lines.joinToString("\n") + "\n").toByteArray(Charsets.UTF_8)

    @Test
    fun `empty topic returns empty page and asks since all`() {
        val server = server()
        val port = NtfyMailboxPort(server.topicUrl, line)
        val page = port.fetch("") as ProviderFetch.Page
        assertTrue(page.incoming.isEmpty())
        assertTrue(page.statuses.isEmpty())
        assertEquals("", page.cursor)
        assertFalse(page.more)
        assertEquals(listOf("/topic/json?poll=1&since=all"), server.requests)
    }

    @Test
    fun `one message is delivered and the next fetch asks since its ntfy id`() {
        val server = server()
        server.page = pageOf(ntfyLine("n1", body = webhook().toString()))
        val port = NtfyMailboxPort(server.topicUrl, line)
        val first = port.fetch("") as ProviderFetch.Page
        val incoming = first.incoming.single()
        assertEquals("mailbox:1160000001", incoming.providerId)
        assertEquals("+15195550001", incoming.peer)
        assertEquals("Hello", incoming.text)
        assertEquals("n1", first.cursor)
        assertTrue(first.statuses.isEmpty())

        server.page = pageOf(ntfyLine("n2", body = webhook(1160000002L).toString()))
        val second = port.fetch(first.cursor) as ProviderFetch.Page
        assertEquals("mailbox:1160000002", second.incoming.single().providerId)
        assertEquals("n2", second.cursor)
        assertEquals(
            listOf("/topic/json?poll=1&since=all", "/topic/json?poll=1&since=n1"),
            server.requests,
        )
    }

    @Test
    fun `open and keepalive lines are ignored and do not move the cursor`() {
        val server = server()
        server.page = pageOf(
            ntfyLine("open1", event = "open"),
            ntfyLine(null, event = "keepalive"),
        )
        val port = NtfyMailboxPort(server.topicUrl, line)
        val page = port.fetch("keep-me") as ProviderFetch.Page
        assertTrue(page.incoming.isEmpty())
        assertTrue(page.statuses.isEmpty())
        assertEquals("keep-me", page.cursor)
        assertTrue(port.skipCounts().isEmpty())
    }

    @Test
    fun `forged posts of every class are skipped while a genuine one is delivered and cursor passes all`() {
        val forged = mutableListOf<String>()

        val wrongEvent = webhook()
        freqData(wrongEvent).put("event_type", "message.sent")
        forged += wrongEvent.toString()

        val wrongTo = webhook()
        freqPayload(wrongTo).put("to", JSONArray().put(JSONObject().put("phone_number", "+15195550001")))
        forged += wrongTo.toString()

        val badId = webhook()
        freqPayload(badId).put("id", "12ab34")
        forged += badId.toString()

        val noFrom = webhook()
        freqPayload(noFrom).remove("from")
        forged += noFrom.toString()

        for (link in listOf(
            "https://evil.example/media/x",
            "http://voip.ms/media/x",
            "https://voip.ms@evil.example/media/x",
            "https://voip.ms.evil.example/media/x",
            "https://voip.ms:8443/media/x",
            "https://voip.ms/other/x",
        )) {
            val badLink = webhook()
            freqPayload(badLink).put("media", JSONArray().put(JSONObject().put("url", link)))
            forged += badLink.toString()
        }

        val fourMedia = webhook()
        freqPayload(fourMedia).put(
            "media",
            JSONArray((0 until 4).map { JSONObject().put("url", "https://voip.ms/media/$it.jpg") }),
        )
        forged += fourMedia.toString()

        val longText = webhook()
        freqPayload(longText).put("text", "a".repeat(2049 * 4))
        forged += longText.toString()

        val nestedWrong = webhook()
        freqPayload(nestedWrong).put("text", 5)
        forged += nestedWrong.toString()

        forged += "not json at all"
        forged += "[]"

        val lines = mutableListOf<String>()
        lines += "{broken ntfy line"
        lines += ntfyLine("f1", body = forged.first())
        lines += ntfyLine("g1", body = webhook(1160000099L).toString())
        for ((index, body) in forged.drop(1).withIndex()) {
            lines += ntfyLine("f${index + 2}", body = body)
        }
        val server = server()
        server.page = pageOf(*lines.toTypedArray())
        val port = NtfyMailboxPort(server.topicUrl, line)
        val page = port.fetch("") as ProviderFetch.Page
        assertEquals(listOf("mailbox:1160000099"), page.incoming.map { it.providerId })
        assertEquals("f${forged.size}", page.cursor)
        assertEquals(forged.size + 1, port.skipCounts().values.sum())
        assertEquals(1, port.skipCounts()["rejected_wrong_event"])
        assertEquals(1, port.skipCounts()["rejected_to_mismatch"])
        assertEquals(1, port.skipCounts()["rejected_id_invalid"])
        assertEquals(1, port.skipCounts()["rejected_from_missing"])
        assertEquals(6, port.skipCounts()["rejected_media_invalid"])
        assertEquals(1, port.skipCounts()["rejected_too_many_media"])
        assertEquals(1, port.skipCounts()["rejected_text_too_large"])
        assertEquals(1, port.skipCounts()["rejected_wrong_shape"])
        assertEquals(1, port.skipCounts()["line_not_json"])
        assertEquals(2, port.skipCounts()["rejected_not_json"])
    }

    @Test
    fun `duplicate payload id twice in one page collapses to one incoming`() {
        val server = server()
        val body = webhook().toString()
        server.page = pageOf(ntfyLine("n1", body = body), ntfyLine("n2", body = body))
        val port = NtfyMailboxPort(server.topicUrl, line)
        val page = port.fetch("") as ProviderFetch.Page
        assertEquals(1, page.incoming.size)
        assertEquals("mailbox:1160000001", page.incoming.single().providerId)
        assertEquals("n2", page.cursor)
        assertEquals(1, port.skipCounts()["duplicate"])
    }

    @Test
    fun `same text with different ids is two legitimate messages never deduped by text`() {
        val first = webhook(1160000111L).toString()
        val second = webhook(1160000222L).toString()
        val server2 = server()
        server2.page = pageOf(ntfyLine("n1", body = first), ntfyLine("n2", body = second))
        val port2 = NtfyMailboxPort(server2.topicUrl, line)
        val page = port2.fetch("") as ProviderFetch.Page
        assertEquals(2, page.incoming.size)
        assertEquals(setOf("mailbox:1160000111", "mailbox:1160000222"), page.incoming.map { it.providerId }.toSet())
    }

    @Test
    fun `same inbound id replayed with changed timestamp stays one incoming`() {
        val body = webhook().toString()
        val w = webhook()
        w.getJSONObject("data").put("received_at", "2026-12-20T08:00:00Z")
        val later = w.toString()
        val server3 = server()
        server3.page = pageOf(ntfyLine("n1", body = body), ntfyLine("n2", body = later.toString()))
        val port3 = NtfyMailboxPort(server3.topicUrl, line)
        val page = port3.fetch("") as ProviderFetch.Page
        assertEquals(1, page.incoming.size)
        assertEquals("mailbox:1160000001", page.incoming.single().providerId)
    }

    @Test
    fun `attachment body is fetched from the same ntfy server and parses identically`() {
        val server = server()
        val body = webhook().toString().toByteArray(Charsets.UTF_8)
        server.attachment = body
        val attachment = JSONObject()
            .put("name", "body.json")
            .put("url", server.baseUrl + "/topic/att")
            .put("size", body.size)
        server.page = pageOf(ntfyLine("n1", body = "triggered", attachment = attachment))
        val port = NtfyMailboxPort(server.topicUrl, line)
        val page = port.fetch("") as ProviderFetch.Page
        val expected = VoipMsWebhook.parse(String(body, Charsets.UTF_8), line)
        assertNotNull(expected)
        assertEquals(listOf(expected), page.incoming)
        assertEquals("n1", page.cursor)
        assertTrue(server.requests.any { it == "/topic/att" })
    }

    @Test
    fun `attachment on a foreign host or port is never fetched`() {
        val server = server()
        val foreign = server()
        val foreignBody = webhook().toString().toByteArray(Charsets.UTF_8)
        foreign.attachment = foreignBody
        val foreignHost = JSONObject()
            .put("url", "http://localhost:${foreign.port}/foreign")
            .put("size", foreignBody.size)
        val foreignPort = JSONObject()
            .put("url", "http://127.0.0.1:${foreign.port}/foreign")
            .put("size", foreignBody.size)
        val foreignScheme = JSONObject()
            .put("url", "https://127.0.0.1:${foreign.port}/foreign")
            .put("size", foreignBody.size)
        server.page = pageOf(
            ntfyLine("n1", body = "triggered", attachment = foreignHost),
            ntfyLine("n2", body = "triggered", attachment = foreignPort),
            ntfyLine("n3", body = "triggered", attachment = foreignScheme),
        )
        val port = NtfyMailboxPort(server.topicUrl, line)
        val page = port.fetch("") as ProviderFetch.Page
        assertTrue(page.incoming.isEmpty())
        assertEquals("n3", page.cursor)
        assertTrue("foreign server must see zero requests", foreign.requests.isEmpty())
        assertEquals(3, port.skipCounts()["attachment_foreign"])
    }

    @Test
    fun `attachment over 64 kb is refused without fetching and a lying size is still capped`() {
        val server = server()
        val body = webhook().toString().toByteArray(Charsets.UTF_8)
        server.attachment = body
        val tooBigBySize = JSONObject()
            .put("url", server.baseUrl + "/topic/att")
            .put("size", 65537)
        server.page = pageOf(ntfyLine("n1", body = "triggered", attachment = tooBigBySize))
        val port = NtfyMailboxPort(server.topicUrl, line)
        val first = port.fetch("") as ProviderFetch.Page
        assertTrue(first.incoming.isEmpty())
        assertEquals("n1", first.cursor)
        assertFalse(server.requests.any { it == "/topic/att" })
        assertEquals(1, port.skipCounts()["attachment_too_large"])

        server.attachment = ByteArray(65537) { 'a'.code.toByte() }
        val lyingSize = JSONObject()
            .put("url", server.baseUrl + "/topic/att")
            .put("size", 100)
        server.page = pageOf(ntfyLine("n2", body = "triggered", attachment = lyingSize))
        val second = port.fetch("n1") as ProviderFetch.Page
        assertTrue(second.incoming.isEmpty())
        assertEquals("n2", second.cursor)
        assertEquals(1, port.skipCounts()["attachment_unreachable"])
    }

    @Test
    fun `server down returns unavailable and keeps the cursor`() {
        // Port 1 is privileged and unused. The port of a closed test server could be
        // taken by another test running at the same time, which then answers.
        val port = NtfyMailboxPort("http://127.0.0.1:1/topic", line)
        assertEquals(ProviderFetch.Unavailable("mailbox_unreachable"), port.fetch("keep-me"))
    }

    @Test
    fun `throwing transport is unavailable never an exception`() {
        val port = NtfyMailboxPort(
            "https://ntfy.example/topic",
            line,
            object : MailboxHttp {
                override fun get(url: String, maxBytes: Int): ByteArray? = throw IllegalStateException("down")
            },
        )
        assertEquals(ProviderFetch.Unavailable("mailbox_unreachable"), port.fetch("c0"))
    }

    @Test
    fun `media fetch uses the accepted voip ms link and rechecks the host rule first`() {
        val mediaUrl = "https://voip.ms/media/photo.jpg"
        val bytes = byteArrayOf(9, 8, 7, 6)
        val calls = mutableListOf<Pair<String, Int>>()
        val port = NtfyMailboxPort(
            "https://ntfy.example/topic",
            line,
            object : MailboxHttp {
                override fun get(url: String, maxBytes: Int): ByteArray? {
                    calls += url to maxBytes
                    return if (url == mediaUrl) bytes else null
                }
            },
        )
        assertArrayEquals(bytes, port.media(mediaUrl))
        assertEquals(listOf(mediaUrl to NtfyMailboxPort.MAX_INCOMING_MEDIA_BYTES), calls)
        assertNull(port.media("http://voip.ms/media/photo.jpg"))
        assertNull(port.media("https://voip.ms.evil.example/media/photo.jpg"))
        assertNull(port.media("https://voip.ms:8443/media/photo.jpg"))
        assertNull(port.media("https://voip.ms@evil.example/media/photo.jpg"))
        assertEquals(1, calls.size)
    }

    @Test
    fun `a received picture may be larger than the sending limit`() {
        val picture = ByteArray(ProviderSendPolicy.MAX_MEDIA_BYTES + 1)
        val port = NtfyMailboxPort(
            "https://ntfy.example/topic",
            line,
            object : MailboxHttp {
                override fun get(url: String, maxBytes: Int): ByteArray? = picture.takeIf { it.size <= maxBytes }
            },
        )
        assertArrayEquals(picture, port.media("https://voip.ms/media/photo.jpg"))
    }

    @Test
    fun `media is null on transport failure or oversized answer`() {
        val mediaUrl = "https://voip.ms/media/photo.jpg"
        val failing = NtfyMailboxPort(
            "https://ntfy.example/topic",
            line,
            object : MailboxHttp {
                override fun get(url: String, maxBytes: Int): ByteArray? = null
            },
        )
        assertNull(failing.media(mediaUrl))
        val oversized = NtfyMailboxPort(
            "https://ntfy.example/topic",
            line,
            object : MailboxHttp {
                override fun get(url: String, maxBytes: Int): ByteArray? = ByteArray(NtfyMailboxPort.MAX_INCOMING_MEDIA_BYTES + 1)
            },
        )
        assertNull(oversized.media(mediaUrl))
    }

    @Test
    fun `redirect answer 302 is not followed`() {
        val server = server()
        assertNull(UrlConnectionMailboxHttp.get(server.baseUrl + "/redirect", 1024))
        assertTrue(server.requests.any { it == "/redirect" })
        assertTrue("redirect target must not be requested", server.requests.none { it == "/target" })

        val redirecting = object : MailboxHttp {
            override fun get(url: String, maxBytes: Int): ByteArray? =
                UrlConnectionMailboxHttp.get(server.baseUrl + "/redirect", maxBytes)
        }
        val port = NtfyMailboxPort("https://ntfy.example/topic", line, redirecting)
        assertNull(port.media("https://voip.ms/media/photo.jpg"))
        assertTrue(server.requests.none { it == "/target" })
    }

    @Test
    fun `default http refuses plain http to a remote host without any request`() {
        assertNull(UrlConnectionMailboxHttp.get("http://example.invalid/topic/json", 1024))
        // 127.0.0.2 is not a local test host: the rule must refuse it before any
        // request, so a listener bound to 127.0.0.2 must never see the path. If the
        // host rule were removed the request would reach it and the test would fail.
        val remote = FakeServer("127.0.0.2").also { servers += it }
        assertNull(UrlConnectionMailboxHttp.get("${remote.baseUrl}/x", 1024))
        assertTrue("plain http to a remote host must be refused without any request", remote.requests.isEmpty())
    }

    @Test
    fun `send is refused and never retried and wake is not supported`() {
        val port = NtfyMailboxPort(
            "https://ntfy.example/topic",
            line,
            object : MailboxHttp {
                override fun get(url: String, maxBytes: Int): ByteArray? = null
            },
        )
        assertEquals(
            ProviderSendOutcome.Answered(ProviderStatus.REFUSED),
            port.send(ProviderOutgoing("ref-1", "2265550100", "hello", emptyList())),
        )
        assertFalse(port.retriesNoAnswer)
        assertFalse(port.wakeAt("https://ntfy.example/topic"))
    }

    @Test
    fun `constructor rejects unusable topic urls`() {
        for (bad in listOf(
            "http://ntfy.example/topic",
            "https://ntfy.example",
            "https://ntfy.example/",
            "https://ntfy.example/topic?x=1",
            "https://user@ntfy.example/topic",
            "not a url",
        )) {
            val failed = runCatching { NtfyMailboxPort(bad, line) }.isFailure
            assertTrue(bad, failed)
        }
    }
}
