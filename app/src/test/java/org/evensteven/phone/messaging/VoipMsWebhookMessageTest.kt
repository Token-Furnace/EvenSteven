package org.evensteven.phone.messaging

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.time.Instant

class VoipMsWebhookMessageTest {

    private val line = "+12265550100"

    private fun webhook(): JSONObject = JSONObject().put(
        "data",
        JSONObject()
            .put("event_type", "message.received")
            .put(
                "payload",
                JSONObject()
                    .put("id", 1160000001L)
                    .put("from", JSONObject().put("phone_number", "+15195550001"))
                    .put("to", JSONArray().put(JSONObject().put("phone_number", "+12265550100")))
                    .put("text", "Hello")
                    .put("type", "SMS")
                    .put("received_at", "2026-12-19T17:17:00Z")
                    .put("media", JSONArray()),
            ),
    )

    private fun data(root: JSONObject): JSONObject = root.getJSONObject("data")
    private fun payload(root: JSONObject): JSONObject = data(root).getJSONObject("payload")

    private fun media(urls: List<String>): JSONArray =
        JSONArray(urls.map { JSONObject().put("url", it) })

    private fun rejected(root: JSONObject, reason: VoipMsWebhook.Reason, lineNumber: String = line) {
        val body = root.toString()
        assertEquals(VoipMsWebhook.Result.Rejected(reason), VoipMsWebhook.check(body, lineNumber))
        assertNull(VoipMsWebhook.parse(body, lineNumber))
    }

    @Test
    fun `genuine post is accepted with relaying id prefix and no media`() {
        val body = webhook().toString()
        val accepted = VoipMsWebhook.check(body, "2265550100") as VoipMsWebhook.Result.Accepted
        val incoming = accepted.incoming
        assertEquals("mailbox:1160000001", incoming.providerId)
        assertEquals("+15195550001", incoming.peer)
        assertEquals(Instant.parse("2026-12-19T17:17:00Z").toEpochMilli(), incoming.timestampMs)
        assertEquals("Hello", incoming.text)
        assertTrue(incoming.media.isEmpty())
        assertEquals(incoming, VoipMsWebhook.parse(body, "2265550100"))
    }

    @Test
    fun `string id and up to three valid voip ms links are accepted`() {
        val root = webhook()
        payload(root).put("id", "000123")
        payload(root).put(
            "media",
            media(
                listOf(
                    "https://voip.ms/media/one.jpg",
                    "https://voip.ms/media/two.png",
                    "https://voip.ms/media/three.bin",
                ),
            ),
        )
        val incoming = VoipMsWebhook.parse(root.toString(), line)!!
        assertEquals("mailbox:000123", incoming.providerId)
        assertEquals(
            listOf(
                ProviderMediaRef("https://voip.ms/media/one.jpg", "image/jpeg"),
                ProviderMediaRef("https://voip.ms/media/two.png", "image/png"),
                ProviderMediaRef("https://voip.ms/media/three.bin", "application/octet-stream"),
            ),
            incoming.media,
        )
    }

    @Test
    fun `text accents quotes euro emoji and newlines come through unchanged`() {
        val text = "Café «déjà» — 5 € 😀 \"quoted\" \\ slash\nsecond line"
        val root = webhook()
        payload(root).put("text", text)
        assertEquals(text, VoipMsWebhook.parse(root.toString(), line)?.text)
    }

    @Test
    fun `number forms with plus one eleven or ten digits match the line`() {
        for ((lineNumber, toNumber) in listOf(
            "+12265550100" to "+12265550100",
            "12265550100" to "2265550100",
            "2265550100" to "+12265550100",
            "2265550100" to "12265550100",
        )) {
            val root = webhook()
            payload(root).put("to", JSONArray().put(JSONObject().put("phone_number", toNumber)))
            val incoming = VoipMsWebhook.parse(root.toString(), lineNumber)
            assertEquals("$lineNumber -> $toNumber", "mailbox:1160000001", incoming?.providerId)
            assertEquals("+15195550001", incoming?.peer)
        }
    }

    @Test
    fun `to list matches when this line is not the first entry`() {
        val root = webhook()
        payload(root).put(
            "to",
            JSONArray()
                .put(JSONObject().put("phone_number", "+15195550001"))
                .put(JSONObject().put("phone_number", "2265550100")),
        )
        assertEquals("mailbox:1160000001", VoipMsWebhook.parse(root.toString(), "+12265550100")?.providerId)
    }

    @Test
    fun `event type other than message received is rejected`() {
        val sent = webhook()
        data(sent).put("event_type", "message.sent")
        rejected(sent, VoipMsWebhook.Reason.WRONG_EVENT)
        val missing = webhook()
        data(missing).remove("event_type")
        rejected(missing, VoipMsWebhook.Reason.WRONG_EVENT)
        val number = webhook()
        data(number).put("event_type", 5)
        rejected(number, VoipMsWebhook.Reason.WRONG_EVENT)
    }

    @Test
    fun `to another number or empty list is rejected`() {
        val other = webhook()
        payload(other).put("to", JSONArray().put(JSONObject().put("phone_number", "+15195550001")))
        rejected(other, VoipMsWebhook.Reason.TO_MISMATCH)
        val empty = webhook()
        payload(empty).put("to", JSONArray())
        rejected(empty, VoipMsWebhook.Reason.TO_MISMATCH)
        val missing = webhook()
        payload(missing).remove("to")
        rejected(missing, VoipMsWebhook.Reason.WRONG_SHAPE)
    }

    @Test
    fun `id must be one to twenty digits as number or string`() {
        val cases = listOf<Any>(
            "12ab34",
            "-5",
            "",
            "1".repeat(21),
            -5L,
            5.5,
            BigInteger("1".repeat(21)),
        )
        for (bad in cases) {
            val root = webhook()
            payload(root).put("id", bad)
            rejected(root, VoipMsWebhook.Reason.ID_INVALID)
        }
        val missing = webhook()
        payload(missing).remove("id")
        rejected(missing, VoipMsWebhook.Reason.ID_INVALID)
        val boolean = webhook()
        payload(boolean).put("id", true)
        rejected(boolean, VoipMsWebhook.Reason.ID_INVALID)
    }

    @Test
    fun `missing or blank from is rejected`() {
        val missing = webhook()
        payload(missing).remove("from")
        rejected(missing, VoipMsWebhook.Reason.FROM_MISSING)
        val blank = webhook()
        payload(blank).put("from", JSONObject().put("phone_number", "  "))
        rejected(blank, VoipMsWebhook.Reason.FROM_MISSING)
        val wrongType = webhook()
        payload(wrongType).put("from", JSONObject().put("phone_number", 15195550001L))
        rejected(wrongType, VoipMsWebhook.Reason.FROM_MISSING)
        val notObject = webhook()
        payload(notObject).put("from", "+15195550001")
        rejected(notObject, VoipMsWebhook.Reason.FROM_MISSING)
    }

    @Test
    fun `a bad media link is not kept and does not lose the text`() {
        val good = "https://voip.ms/media/good.jpg"
        val badLinks = listOf(
            "https://evil.example/media/x",
            "http://voip.ms/media/x",
            "https://voip.ms@evil.example/media/x",
            "https://voip.ms.evil.example/media/x",
            "https://voip.ms:8443/media/x",
            "https://voip.ms:443/media/x",
            "https://voip.ms/other/x",
            "https://voip.ms/media/../other",
            "https://voip.ms/media/%2e%2e/other",
            "https://voip.ms/media/x/.%2E/other",
            "https://voip.ms/media/..%2fother",
            "https://voip.ms/media/..%5cother",
            "https://voip.ms/media\\x",
            "https://voip.ms\\@evil.example/media/x",
            "//voip.ms/media/x",
            "ftp://voip.ms/media/x",
        )
        for (bad in badLinks) {
            val root = webhook()
            payload(root).put("media", media(listOf(good, bad)))
            val incoming = VoipMsWebhook.parse(root.toString(), line)!!
            assertEquals("Hello", incoming.text)
            assertEquals(bad, listOf(good, VoipMsWebhook.REFUSED_LINK), incoming.media.map { it.ref })
        }
        val missingUrl = webhook()
        payload(missingUrl).put("media", JSONArray().put(JSONObject().put("name", "x")))
        assertEquals(listOf(VoipMsWebhook.REFUSED_LINK), VoipMsWebhook.parse(missingUrl.toString(), line)?.media?.map { it.ref })
        val notObject = webhook()
        payload(notObject).put("media", JSONArray().put(JSONObject().put("url", 5)))
        assertFalse(VoipMsWebhook.isAllowedMediaUrl(VoipMsWebhook.REFUSED_LINK))
        assertEquals(listOf(VoipMsWebhook.REFUSED_LINK), VoipMsWebhook.parse(notObject.toString(), line)?.media?.map { it.ref })
    }

    @Test
    fun `media path exactly under media and host case is accepted`() {
        val root = webhook()
        payload(root).put("media", media(listOf("https://VOIP.MS/media/x.jpg")))
        assertEquals("https://VOIP.MS/media/x.jpg", VoipMsWebhook.parse(root.toString(), line)?.media?.single()?.ref)
    }

    @Test
    fun `media query and fragment are not forbidden`() {
        val withQuery = "https://voip.ms/media/x.jpg?token=1"
        val withFragment = "https://voip.ms/media/x.jpg#frag"
        val both = "https://voip.ms/media/x.jpg?token=1&exp=2#frag"
        assertTrue(VoipMsWebhook.isAllowedMediaUrl(withQuery))
        assertTrue(VoipMsWebhook.isAllowedMediaUrl(withFragment))
        assertTrue(VoipMsWebhook.isAllowedMediaUrl(both))
        val root = webhook()
        payload(root).put("media", media(listOf(withQuery, withFragment, both)))
        val incoming = VoipMsWebhook.parse(root.toString(), line)!!
        assertEquals(listOf(withQuery, withFragment, both), incoming.media.map { it.ref })
    }

    @Test
    fun `more pictures than can be sent are all received`() {
        val root = webhook()
        payload(root).put("media", media(List(4) { "https://voip.ms/media/$it.jpg" }))
        assertEquals(List(4) { "https://voip.ms/media/$it.jpg" }, VoipMsWebhook.parse(root.toString(), line)?.media?.map { it.ref })
    }

    @Test
    fun `a long text is received whole`() {
        for (text in listOf("a".repeat(8193), "€".repeat(2731), "a".repeat(60_000))) {
            val root = webhook()
            payload(root).put("text", text)
            assertEquals(text, VoipMsWebhook.parse(root.toString(), line)?.text)
        }
    }

    @Test
    fun `body over 64 kb is rejected before parsing`() {
        val body = webhook().toString() + " ".repeat(65537)
        assertTrue(body.toByteArray(Charsets.UTF_8).size > 65536)
        assertEquals(VoipMsWebhook.Result.Rejected(VoipMsWebhook.Reason.BODY_TOO_LARGE), VoipMsWebhook.check(body, line))
    }

    @Test
    fun `not json and json arrays are rejected without an exception`() {
        for (body in listOf("", "not json", "<html></html>", "{", "null", "[]", "[{}]", "{\"data\":}")) {
            assertEquals(body, VoipMsWebhook.Result.Rejected(VoipMsWebhook.Reason.NOT_JSON), VoipMsWebhook.check(body, line))
            assertNull(VoipMsWebhook.parse(body, line))
        }
    }

    @Test
    fun `nested wrong types are rejected`() {
        val dataString = JSONObject().put("data", "x")
        rejected(dataString, VoipMsWebhook.Reason.WRONG_SHAPE)
        val dataArray = JSONObject().put("data", JSONArray())
        rejected(dataArray, VoipMsWebhook.Reason.WRONG_SHAPE)
        rejected(JSONObject(), VoipMsWebhook.Reason.WRONG_SHAPE)
        val payloadString = webhook()
        data(payloadString).put("payload", "x")
        rejected(payloadString, VoipMsWebhook.Reason.WRONG_SHAPE)
        val payloadArray = webhook()
        data(payloadArray).put("payload", JSONArray())
        rejected(payloadArray, VoipMsWebhook.Reason.WRONG_SHAPE)
        val toString = webhook()
        payload(toString).put("to", "+12265550100")
        rejected(toString, VoipMsWebhook.Reason.WRONG_SHAPE)
        val toEntryNumber = webhook()
        payload(toEntryNumber).put("to", JSONArray().put(JSONObject().put("phone_number", 2265550100L)))
        rejected(toEntryNumber, VoipMsWebhook.Reason.TO_MISMATCH)
        val textNumber = webhook()
        payload(textNumber).put("text", 5)
        rejected(textNumber, VoipMsWebhook.Reason.WRONG_SHAPE)
        val textArray = webhook()
        payload(textArray).put("text", JSONArray())
        rejected(textArray, VoipMsWebhook.Reason.WRONG_SHAPE)
        val mediaString = webhook()
        payload(mediaString).put("media", "https://voip.ms/media/x")
        rejected(mediaString, VoipMsWebhook.Reason.WRONG_SHAPE)
        val mediaEntryString = webhook()
        payload(mediaEntryString).put("media", JSONArray().put("https://voip.ms/media/x"))
        assertEquals(listOf(VoipMsWebhook.REFUSED_LINK), VoipMsWebhook.parse(mediaEntryString.toString(), line)?.media?.map { it.ref })
        val mediaStringUrl = webhook()
        payload(mediaStringUrl).put("media", JSONArray().put(JSONObject().put("url", 5)))
        assertEquals(listOf(VoipMsWebhook.REFUSED_LINK), VoipMsWebhook.parse(mediaStringUrl.toString(), line)?.media?.map { it.ref })
    }

    @Test
    fun `missing or wrong typed optional fields do not throw`() {
        val minimal = webhook()
        payload(minimal).remove("text")
        payload(minimal).remove("media")
        payload(minimal).remove("received_at")
        payload(minimal).remove("type")
        data(minimal).put("other", JSONArray())
        val incoming = VoipMsWebhook.parse(minimal.toString(), line)!!
        assertEquals("", incoming.text)
        assertEquals(0L, incoming.timestampMs)
        assertTrue(incoming.media.isEmpty())
        val wrongReceived = webhook()
        payload(wrongReceived).put("received_at", listOf(1, 2))
        assertEquals(0L, VoipMsWebhook.parse(wrongReceived.toString(), line)?.timestampMs)
        val noZone = webhook()
        payload(noZone).put("received_at", "2026-12-19T17:17:00")
        assertEquals(Instant.parse("2026-12-19T17:17:00Z").toEpochMilli(), VoipMsWebhook.parse(noZone.toString(), line)?.timestampMs)
        val offset = webhook()
        payload(offset).put("received_at", "2026-12-19T19:17:00+02:00")
        assertEquals(Instant.parse("2026-12-19T17:17:00Z").toEpochMilli(), VoipMsWebhook.parse(offset.toString(), line)?.timestampMs)
    }

    @Test
    fun `every type but MMS may also come by SIP`() {
        fun maybe(change: (JSONObject) -> Unit) =
            VoipMsWebhook.parse(webhook().also { change(payload(it)) }.toString(), line)!!.maybeAlsoBySip
        assertTrue(maybe { })
        assertTrue(maybe { it.remove("type") })
        assertFalse(maybe { it.put("type", "MMS") })
        assertFalse(maybe { it.put("media", media(listOf("https://voip.ms/media/a.jpg"))) })
    }
}
