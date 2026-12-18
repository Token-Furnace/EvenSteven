package org.evensteven.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.evensteven.phone.push.PushConfigHelper

class PushConfigHelperTest {

    @Test
    fun normalizeNtfyServerUrl_handlesSchemeAndTrailingSlash() {
        assertEquals("https://ntfy.example.com", PushConfigHelper.normalizeNtfyServerUrl("ntfy.example.com/"))
        assertEquals("https://ntfy.sh", PushConfigHelper.normalizeNtfyServerUrl("https://ntfy.sh///"))
        assertEquals("http://100.64.0.5:8080/push", PushConfigHelper.normalizeNtfyServerUrl("http://100.64.0.5:8080/push/"))
        assertEquals("", PushConfigHelper.normalizeNtfyServerUrl("   "))
        assertEquals("", PushConfigHelper.normalizeNtfyServerUrl("ftp://ntfy.example.com"))
    }

    @Test
    fun sanitizeNtfyTopic_stripsUnsafeCharacters() {
        assertEquals("evensteven-abc_123.test", PushConfigHelper.sanitizeNtfyTopic(" evensteven-abc_123.test "))
        assertEquals("mytopic", PushConfigHelper.sanitizeNtfyTopic("my/topic?a=1&b=2"))
    }

    @Test
    fun buildDirectNtfyUrls_constructsEndpointAndSse() {
        val ep = PushConfigHelper.buildDirectNtfyEndpoint("ntfy.mybox.org/", "evensteven-123")
        val sse = PushConfigHelper.buildDirectNtfySseUrl("ntfy.mybox.org/", "evensteven-123")
        assertEquals("https://ntfy.mybox.org/evensteven-123", ep)
        assertEquals("https://ntfy.mybox.org/evensteven-123/sse", sse)
    }

    @Test
    fun buildRfc8599ContactUriParams_encodesEndpointSafely() {
        val params = PushConfigHelper.buildRfc8599ContactUriParams("https://ntfy.example.com/up123?up=1")
        assertTrue(params.startsWith("pn-provider=unifiedpush;pn-prid="))
        assertTrue(!params.contains(" "))
        assertTrue(params.contains("https%3A%2F%2Fntfy.example.com%2Fup123%3Fup%3D1"))
        assertEquals("", PushConfigHelper.buildRfc8599ContactUriParams("  "))
    }

    @Test
    fun generateRandomTopic_hasExpectedPrefixAndEntropy() {
        val t1 = PushConfigHelper.generateRandomTopic()
        val t2 = PushConfigHelper.generateRandomTopic()
        assertTrue(t1.startsWith("evensteven-"))
        assertEquals("evensteven-".length + 16, t1.length)
        assertTrue(t1 != t2)
    }
}
