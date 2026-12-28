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
        @Volatile var attachmentStatus: String = "200 OK"
        /** Like ntfy: `since=<id>` answers the entries after that id, an unknown id or `all` everything. */
        @Volatile var backlog: List<Pair<String, String>>? = null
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
                "/topic/json" -> "200 OK" to (backlog?.let { after(it, target.substringAfter("since=")) } ?: page)
                "/topic/att" -> attachmentStatus to attachment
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

        private fun after(entries: List<Pair<String, String>>, since: String): ByteArray =
            entries.drop(entries.indexOfFirst { it.first == since } + 1)
                .joinToString("") { it.second + "\n" }.toByteArray(Charsets.UTF_8)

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
    fun `without the line's own number nothing is read or passed`() {
        val server = server()
        server.page = pageOf(ntfyLine("n1", body = webhook().toString()))
        for (user in listOf("", "123456_phone")) {
            assertEquals(
                ProviderFetch.Unavailable("mailbox_line_number_missing"),
                NtfyMailboxPort(server.topicUrl, user).fetch("n0"),
            )
        }
        assertTrue(server.requests.isEmpty())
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
    fun `forged posts are skipped or shown unreadable while a genuine one is delivered and cursor passes all`() {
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
        // #1142: posts that look like texts for this line but cannot be read
        // (bad id, no sender, wrong shape, not JSON, a non-JSON ntfy line)
        // are shown as unreadable rows; wrong-event and other-number posts
        // stay skipped silently. The genuine text is delivered as before.
        assertEquals(
            listOf(true, false, true, true, true, true, true),
            page.incoming.map { it.unreadable },
        )
        assertEquals("mailbox:1160000099", page.incoming[1].providerId)
        assertEquals(
            listOf("mailbox-unreadable:f3", "mailbox-unreadable:f4", "mailbox-unreadable:f5", "mailbox-unreadable:f6", "mailbox-unreadable:f7"),
            page.incoming.drop(2).map { it.providerId },
        )
        assertEquals("f${forged.size}", page.cursor)
        assertEquals(forged.size + 1, port.skipCounts().values.sum())
        assertEquals(1, port.skipCounts()["rejected_wrong_event"])
        assertEquals(1, port.skipCounts()["rejected_to_mismatch"])
        assertEquals(1, port.skipCounts()["rejected_id_invalid"])
        assertEquals(1, port.skipCounts()["rejected_from_missing"])
        assertEquals(1, port.skipCounts()["rejected_wrong_shape"])
        assertEquals(1, port.skipCounts()["line_not_json"])
        assertEquals(2, port.skipCounts()["rejected_not_json"])
    }

    @Test
    fun `a message event without a text field is shown unreadable, not skipped`() {
        // #1142: a renamed field in the server format must not make texts vanish.
        val server = server()
        server.page = pageOf(ntfyLine("n1"), ntfyLine("n2", body = webhook(2L).toString()))
        val port = NtfyMailboxPort(server.topicUrl, line)
        val page = port.fetch("") as ProviderFetch.Page
        assertEquals(listOf("mailbox-unreadable:n1", "mailbox:2"), page.incoming.map { it.providerId })
        assertEquals(listOf(true, false), page.incoming.map { it.unreadable })
        assertEquals("n2", page.cursor)
        assertEquals(1, port.skipCounts()["message_missing"])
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
        assertEquals(listOf(true, true, true), page.incoming.map { it.unreadable })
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
        assertTrue(first.incoming.single().unreadable)
        assertEquals("n1", first.cursor)
        assertFalse(server.requests.any { it == "/topic/att" })
        assertEquals(1, port.skipCounts()["attachment_too_large"])

        server.attachment = ByteArray(65537) { 'a'.code.toByte() }
        val lyingSize = JSONObject()
            .put("url", server.baseUrl + "/topic/att")
            .put("size", 100)
        server.page = pageOf(ntfyLine("n2", body = "triggered", attachment = lyingSize))
        val second = port.fetch("n1") as ProviderFetch.Page
        assertTrue(second.incoming.single().unreadable)
        assertEquals("n2", second.cursor)
        assertEquals(2, port.skipCounts()["attachment_too_large"])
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

    // #925: no text may be lost silently.

    private val now = 1_800_000_000L

    private fun attachmentLine(server: FakeServer, id: String, expires: Long = now + 3 * 3600): String {
        val attachment = JSONObject().put("url", server.baseUrl + "/topic/att").put("size", 100).put("expires", expires)
        return JSONObject(ntfyLine(id, body = "triggered", attachment = attachment)).put("time", now).toString()
    }

    private class MemoryStore : ProviderMessageStore {
        override fun announce(message: ProviderIncoming) = Unit
        var saved = ""
        var done = false
        val texts = LinkedHashMap<String, ProviderIncoming>()
        var mediaAsked = 0
        override fun cursor() = saved
        override fun saveCursor(cursor: String) { saved = cursor }
        override fun historyDone() = done
        override fun markHistoryDone() { done = true }
        override fun addIncoming(message: ProviderIncoming, firstSync: Boolean) =
            texts.putIfAbsent(message.providerId, message) == null
        override fun status(clientRef: String) = null
        override fun setStatus(clientRef: String, status: org.evensteven.phone.model.VoipMessageStatus, errorDetail: String) = Unit
        override fun unanswered() = emptyList<ProviderOutgoing>()
        override fun missingMedia() = emptyList<ProviderMediaRef>().also { mediaAsked++ }
        override fun saveMedia(ref: String, bytes: ByteArray) = Unit
    }

    @Test
    fun `a long text, many pictures and a foreign link still arrive`() {
        val server = server()
        val longText = webhook(1L).also { freqPayload(it).put("text", "a".repeat(9_000)) }
        val fourPictures = webhook(2L).also { root ->
            freqPayload(root).put("media", JSONArray((0 until 4).map { JSONObject().put("url", "https://voip.ms/media/$it.jpg") }))
        }
        val foreignLink = webhook(3L).also {
            freqPayload(it).put("media", JSONArray().put(JSONObject().put("url", "https://evil.example/media/x")))
        }
        server.page = pageOf(
            ntfyLine("n1", body = longText.toString()),
            ntfyLine("n2", body = fourPictures.toString()),
            ntfyLine("n3", body = foreignLink.toString()),
        )
        val port = NtfyMailboxPort(server.topicUrl, line)
        val page = port.fetch("") as ProviderFetch.Page
        assertEquals(listOf("mailbox:1", "mailbox:2", "mailbox:3"), page.incoming.map { it.providerId })
        assertEquals(listOf(9_000, 5, 5), page.incoming.map { it.text.length })
        assertEquals(listOf(0, 4, 1), page.incoming.map { it.media.size })
        assertTrue(port.skipCounts().isEmpty())
        assertNull("the foreign link is never fetched", port.media(page.incoming.last().media.single().ref))
    }

    @Test
    fun `a post too large to look into is shown as unreadable`() {
        val server = server()
        server.page = pageOf(
            ntfyLine("n1", body = webhook(1L).toString() + " ".repeat(65_537)),
            ntfyLine("n2", body = webhook(2L).toString()),
        )
        val page = NtfyMailboxPort(server.topicUrl, line).fetch("") as ProviderFetch.Page
        assertEquals(listOf("mailbox-unreadable:n1", "mailbox:2"), page.incoming.map { it.providerId })
        assertEquals("n2", page.cursor)
    }

    @Test
    fun `an attachment that fails once does not hold back later texts in the page`() {
        for (failure in listOf("500 Internal Server Error", "503 Service Unavailable", "429 Too Many Requests", "401 Unauthorized", "403 Forbidden")) {
            val server = server()
            server.attachment = webhook(2L).toString().toByteArray()
            server.attachmentStatus = failure
            server.backlog = listOf(
                "n1" to ntfyLine("n1", body = webhook(1L).toString()),
                "n2" to attachmentLine(server, "n2"),
                "n3" to ntfyLine("n3", body = webhook(3L).toString()),
            )
            val port = NtfyMailboxPort(server.topicUrl, line, nowSeconds = { now })
            val store = MemoryStore()
            val first = ProviderMessageSync(port, store).run()
            assertNull(first.unavailable)
            assertEquals("pictures of stored texts are still fetched", 1, store.mediaAsked)
            // Later texts in the same page are delivered on the first fetch; the cursor stays
            // before the held entry so the next poll re-fetches from it.
            assertEquals("n1", store.saved)
            assertEquals(listOf("mailbox:1", "mailbox:3"), store.texts.keys.toList())
            assertEquals(1, port.skipCounts()["attachment_unreachable"])

            // Still failing: nothing moves, nothing is shown twice.
            assertTrue(ProviderMessageSync(port, store).run().added.isEmpty())
            assertEquals("n1", store.saved)
            assertEquals(listOf("mailbox:1", "mailbox:3"), store.texts.keys.toList())

            server.attachmentStatus = "200 OK"
            // What waited is announced as new, not stored silently as read history.
            assertEquals(listOf("mailbox:2"), ProviderMessageSync(port, store).run().added.map { it.providerId })
            assertEquals(listOf("mailbox:1", "mailbox:3", "mailbox:2"), store.texts.keys.toList())
            assertEquals("n3", store.saved)
            assertTrue(store.texts.values.none { it.unreadable })
        }
    }

    @Test
    fun `an attachment that is gone is passed and shown as unreadable once`() {
        for (failure in listOf("404 Not Found", "410 Gone")) {
            val server = server()
            server.attachmentStatus = failure
            server.page = pageOf(attachmentLine(server, "n1"), ntfyLine("n2", body = webhook(2L).toString()))
            val port = NtfyMailboxPort(server.topicUrl, line, nowSeconds = { now })
            val page = port.fetch("") as ProviderFetch.Page
            assertEquals("n2", page.cursor)
            assertEquals(listOf("mailbox-unreadable:n1", "mailbox:2"), page.incoming.map { it.providerId })
            assertEquals(listOf(true, false), page.incoming.map { it.unreadable })
            assertEquals(now * 1000, page.incoming.first().timestampMs)
        }
    }

    @Test
    fun `an attachment that keeps failing after the server dropped it no longer blocks the mailbox`() {
        val server = server()
        server.attachmentStatus = "500 Internal Server Error"
        server.page = pageOf(attachmentLine(server, "n1", expires = now + 60), ntfyLine("n2", body = webhook(2L).toString()))
        var clock = now
        val port = NtfyMailboxPort(server.topicUrl, line, nowSeconds = { clock })
        // The held entry does not hold back later texts: n2 is delivered on the same fetch,
        // and the cursor stays before the held entry so the next poll re-fetches from it.
        val first = port.fetch("") as ProviderFetch.Page
        assertEquals(listOf("mailbox:2"), first.incoming.map { it.providerId })
        assertEquals("", first.cursor)
        assertFalse(first.more)

        // Still failing: held again, nothing new.
        clock = now + 100
        val second = port.fetch("") as ProviderFetch.Page
        assertEquals(listOf("mailbox:2"), second.incoming.map { it.providerId })
        assertEquals("", second.cursor)

        // After the attachment must be gone, the held entry becomes unreadable and the cursor advances.
        clock = now + 60 + NtfyMailboxPort.ATTACHMENT_GRACE_SECONDS + 1
        val page = port.fetch("") as ProviderFetch.Page
        assertEquals(listOf(true, false), page.incoming.map { it.unreadable })
        assertEquals("n2", page.cursor)
    }

    @Test
    fun `a backlog over 4 MiB arrives completely over several fetches`() {
        val server = server()
        val filler = "x".repeat(4_000)
        val count = 2_500
        server.backlog = (1..count).map { n ->
            val entry = JSONObject(ntfyLine("n$n", body = webhook(n.toLong()).toString())).put("title", filler)
            "n$n" to entry.toString()
        }
        val store = MemoryStore()
        val result = ProviderMessageSync(NtfyMailboxPort(server.topicUrl, line), store).run()
        assertNull(result.unavailable)
        assertEquals((1..count).map { "mailbox:$it" }, store.texts.keys.toList())
        assertEquals("n$count", store.saved)
        assertTrue(store.done)
        assertEquals(3, server.requests.size)
    }

    @Test
    fun `a page that breaks off keeps its complete entries and continues after them`() {
        val whole = pageOf(ntfyLine("n1", body = webhook(1L).toString()), ntfyLine("n2", body = webhook(2L).toString()))
        val port = NtfyMailboxPort("https://ntfy.example/topic", line, object : MailboxHttp {
            override fun get(url: String, maxBytes: Int): ByteArray? = null
            override fun read(url: String, maxBytes: Int): MailboxAnswer =
                MailboxAnswer.Partial(whole.copyOf(whole.size - 5), overLimit = false)
        })
        val page = port.fetch("") as ProviderFetch.Page
        assertEquals(listOf("mailbox:1"), page.incoming.map { it.providerId })
        assertEquals("n1", page.cursor)
        assertTrue(page.more)
        assertTrue(port.skipCounts().isEmpty())
    }

    @Test
    fun `a partial page without one complete entry is unavailable and never ends the history`() {
        val port = NtfyMailboxPort("https://ntfy.example/topic", line, object : MailboxHttp {
            override fun get(url: String, maxBytes: Int): ByteArray? = null
            override fun read(url: String, maxBytes: Int): MailboxAnswer =
                MailboxAnswer.Partial("{\"id\"".toByteArray(), overLimit = false)
        })
        assertEquals(ProviderFetch.Unavailable("mailbox_unreachable"), port.fetch("c0"))
    }

    @Test
    fun `an answer shorter than announced is partial`() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { socket ->
            thread(isDaemon = true) {
                socket.accept().use { client ->
                    val reader = client.getInputStream().bufferedReader()
                    while (!reader.readLine().isNullOrEmpty()) Unit
                    client.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\nabc".toByteArray())
                }
            }
            val answer = UrlConnectionMailboxHttp.read("http://127.0.0.1:${socket.localPort}/x", 1024)
            assertEquals("abc", String((answer as MailboxAnswer.Partial).bytes))
            assertFalse(answer.overLimit)
        }
    }

    @Test
    fun `texts for another number are reported and those for this one are still read`() {
        val server = server()
        server.page = pageOf(ntfyLine("n1", body = webhook(1L).toString()), ntfyLine("n2", body = webhook(2L).toString()))
        val wrong = NtfyMailboxPort(server.topicUrl, "2265550199").fetch("") as ProviderFetch.Page
        assertTrue(wrong.otherNumber)
        assertTrue(wrong.incoming.isEmpty())
        val right = NtfyMailboxPort(server.topicUrl, line).fetch("") as ProviderFetch.Page
        assertFalse(right.otherNumber)
        assertEquals(2, right.incoming.size)
    }

    @Test
    fun `a text without its own time gets the time of its mailbox entry`() {
        val server = server()
        val undated = webhook().also { freqPayload(it).remove("received_at") }
        server.page = pageOf(JSONObject(ntfyLine("n1", body = undated.toString())).put("time", 1_766_000_000L).toString())
        val page = NtfyMailboxPort(server.topicUrl, line).fetch("") as ProviderFetch.Page
        assertEquals(1_766_000_000_000L, page.incoming.single().timestampMs)
    }
}
