package org.evensteven.phone.screening

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

class PhoneBlockClientTest {

    private val token = "pbk_live_SUPERSECRET_1234567890"

    private class FakeHttpConnection(
        url: URL,
        private val code: Int,
        private val body: String? = null,
        private val headers: Map<String, String> = emptyMap(),
        private val throwOnConnect: Boolean = false,
        private val throwOnResponseCode: Boolean = false,
    ) : HttpURLConnection(url) {
        val requestHeaders: MutableMap<String, String> = linkedMapOf()
        var method: String? = null
        var disconnected = false

        override fun connect() {
            connected = true
            if (throwOnConnect) throw IOException("connect failed for $url")
        }

        override fun disconnect() {
            disconnected = true
        }

        override fun usingProxy(): Boolean = false

        override fun setRequestMethod(method: String) {
            this.method = method
            super.setRequestMethod(method)
        }

        override fun getResponseCode(): Int {
            if (throwOnResponseCode) throw IOException("socket reset")
            return code
        }

        override fun getInputStream(): InputStream = (body ?: "").byteInputStream(Charsets.UTF_8)

        override fun getErrorStream(): InputStream? = body?.byteInputStream(Charsets.UTF_8)

        override fun setRequestProperty(key: String, value: String) {
            requestHeaders[key] = value
        }

        override fun getRequestProperty(key: String): String? = requestHeaders[key]

        override fun getHeaderField(name: String?): String? = if (name == null) null else headers[name]
    }

    private fun runClient(
        code: Int = 200,
        body: String? = null,
        headers: Map<String, String> = emptyMap(),
        throwOnConnect: Boolean = false,
        throwOnResponseCode: Boolean = false,
        throwOnOpen: Boolean = false,
        baseUrl: String = PhoneBlockClient.DEFAULT_BASE_URL,
    ): Triple<PhoneBlockClient.Result, FakeHttpConnection?, String> {
        var conn: FakeHttpConnection? = null
        val client = PhoneBlockClient(baseUrl = baseUrl) { url ->
            if (throwOnOpen) throw IOException("dns failure for $token")
            FakeHttpConnection(
                url = URL(url),
                code = code,
                body = body,
                headers = headers,
                throwOnConnect = throwOnConnect,
                throwOnResponseCode = throwOnResponseCode,
            ).also { conn = it }
        }
        val result = client.verifyKey(token)
        return Triple(result, conn, token)
    }

    @Test
    fun `plain ok 200 success`() {
        val (result, conn, _) = runClient(
            code = 200,
            body = "ok",
        )
        assertTrue(result is PhoneBlockClient.Result.Ok)
        val ok = result as PhoneBlockClient.Result.Ok
        assertTrue(ok.authenticated)
        assertNull(ok.userName)

        val c = conn!!
        assertEquals("GET", c.method)
        assertEquals("Bearer $token", c.requestHeaders["Authorization"])
        assertEquals("application/json", c.requestHeaders["Accept"])
        assertEquals("EvenSteven/1.0.0 (Android)", c.requestHeaders["User-Agent"])
        assertEquals(10_000, c.connectTimeout)
        assertEquals(10_000, c.readTimeout)
        assertFalse(c.instanceFollowRedirects)
        assertTrue(c.url.toString().endsWith("/api/test"))
        assertTrue(c.disconnected)
    }

    @Test
    fun `whitespace around ok is accepted`() {
        val (result, _, _) = runClient(code = 200, body = "  ok\n")
        assertTrue(result is PhoneBlockClient.Result.Ok)
        assertNull((result as PhoneBlockClient.Result.Ok).userName)
    }

    @Test
    fun `401 is invalid`() {
        val (result, conn, _) = runClient(code = 401, body = "Please provide login credentials.")
        assertEquals(PhoneBlockClient.Result.Invalid, result)
        assertTrue(conn!!.disconnected)
    }

    @Test
    fun `429 returns backoff note without exposing secrets`() {
        val (result, _, _) = runClient(
            code = 429,
            body = "slow down",
            headers = mapOf("Retry-After" to "30"),
        )
        assertTrue(result is PhoneBlockClient.Result.Error)
        val msg = (result as PhoneBlockClient.Result.Error).message
        assertTrue(msg.contains("30 seconds"))
        assertFalse(msg.contains(token))
        assertFalse(msg.contains("pbk_live"))
        assertFalse(msg.contains("Bearer"))
    }

    @Test
    fun `429 without retry-after uses generic backoff note`() {
        val (result, _, _) = runClient(code = 429, body = "slow down")
        assertTrue(result is PhoneBlockClient.Result.Error)
        val msg = (result as PhoneBlockClient.Result.Error).message
        assertTrue(msg.contains("Try again later"))
        assertFalse(msg.contains(token))
    }

    @Test
    fun `network failure is reported safely`() {
        val (result, _, _) = runClient(throwOnOpen = true)
        assertTrue(result is PhoneBlockClient.Result.Network)
        val msg = (result as PhoneBlockClient.Result.Network).message
        assertEquals("Could not reach PhoneBlock.", msg)
        assertFalse(msg.contains(token))
        assertFalse(msg.contains("pbk_live"))
    }

    @Test
    fun `response code io failure is reported safely`() {
        val (result, _, _) = runClient(code = 200, body = "ok", throwOnResponseCode = true)
        assertTrue(result is PhoneBlockClient.Result.Network)
        val msg = (result as PhoneBlockClient.Result.Network).message
        assertFalse(msg.contains(token))
    }

    @Test
    fun `fail closed on malformed body`() {
        val (result, _, _) = runClient(code = 200, body = "not ok at all")
        assertTrue(result is PhoneBlockClient.Result.Error)
        val msg = (result as PhoneBlockClient.Result.Error).message
        assertEquals("PhoneBlock returned an unreadable response.", msg)
        assertFalse(msg.contains(token))
    }

    @Test
    fun `fail closed on empty body`() {
        val (result, _, _) = runClient(code = 200, body = "")
        assertTrue(result is PhoneBlockClient.Result.Error)
        val msg = (result as PhoneBlockClient.Result.Error).message
        assertEquals("PhoneBlock returned an unreadable response.", msg)
        assertFalse(msg.contains(token))
    }

    @Test
    fun `fail closed on non-ok body`() {
        val (result, _, _) = runClient(code = 200, body = "OK")
        assertTrue(result is PhoneBlockClient.Result.Error)
        val msg = (result as PhoneBlockClient.Result.Error).message
        assertEquals("PhoneBlock returned an unreadable response.", msg)
        assertFalse(msg.contains(token))
    }

    @Test
    fun `fail closed on old json success shape`() {
        val (result, _, _) = runClient(code = 200, body = """{"authenticated":true,"userName":"alice"}""")
        assertTrue(result is PhoneBlockClient.Result.Error)
    }

    @Test
    fun `server error does not expose secrets`() {
        val (result, _, _) = runClient(code = 503, body = "server down token=$token")
        assertTrue(result is PhoneBlockClient.Result.Error)
        val msg = (result as PhoneBlockClient.Result.Error).message
        assertEquals("PhoneBlock is unavailable right now.", msg)
        assertFalse(msg.contains(token))
        assertFalse(msg.contains("pbk_live"))
    }

    @Test
    fun `base url is configurable`() {
        val (result, conn, _) = runClient(
            code = 200,
            body = "ok",
            baseUrl = "https://example.test/pb/api/",
        )
        assertTrue(result is PhoneBlockClient.Result.Ok)
        assertNull((result as PhoneBlockClient.Result.Ok).userName)
        assertEquals("https://example.test/pb/api/test", conn!!.url.toString())
    }

    @Test
    fun `error messages never contain key material`() {
        val cases = listOf(
            runClient(code = 400, body = "bad").first,
            runClient(code = 403, body = "forbidden").first,
            runClient(code = 404, body = "nope").first,
            runClient(code = 500, body = "err").first,
            runClient(code = 429, body = "x", headers = mapOf("Retry-After" to "5")).first,
            runClient(throwOnOpen = true).first,
            runClient(code = 200, body = "broken").first,
            runClient(code = 200, body = "ok").first,
        )
        cases.forEach { result ->
            val text = when (result) {
                is PhoneBlockClient.Result.Ok -> result.userName.orEmpty()
                is PhoneBlockClient.Result.Invalid -> "invalid"
                is PhoneBlockClient.Result.Network -> result.message
                is PhoneBlockClient.Result.Error -> result.message
            }
            assertFalse(text.contains(token))
            assertFalse(text.contains("pbk_live"))
            assertFalse(text.contains("SUPERSECRET"))
        }
    }
}
