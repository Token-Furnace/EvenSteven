package org.evensteven.phone.messaging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom
import java.util.Base64
import kotlin.math.log2

class MailboxTopicTest {

    @Test
    fun `new topic carries 128 random bits in url safe fixed length form`() {
        val random = SecureRandom()
        val topics = List(50) { MailboxTopic.newTopic(random) }
        for (topic in topics) {
            assertEquals(22, topic.length)
            assertTrue(topic, topic.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' })
            assertEquals(16, Base64.getUrlDecoder().decode(topic).size)
            assertTrue(topic.length * log2(64.0) >= 128.0)
        }
        assertNotEquals(topics[0], topics[1])
    }

    @Test
    fun `two separate calls differ`() {
        val a = MailboxTopic.newTopic(SecureRandom())
        val b = MailboxTopic.newTopic(SecureRandom())
        assertNotEquals(a, b)
    }

    @Test
    fun `url accepts only a bare https server and joins the topic`() {
        val topic = "Abc_123-xyz"
        assertEquals("https://ntfy.sh/$topic", MailboxTopic.url("https://ntfy.sh", topic))
        assertEquals("https://ntfy.sh:8443/$topic", MailboxTopic.url("https://ntfy.sh:8443", topic))
        assertEquals("https://ntfy.sh:443/$topic", MailboxTopic.url("https://ntfy.sh:443", topic))
        assertEquals("https://ntfy.example/$topic", MailboxTopic.url("https://NTFY.example", topic))
    }

    @Test
    fun `url rejects servers with path query fragment userinfo or other scheme`() {
        val topic = "Abc_123-xyz"
        val badServers = listOf(
            "",
            "not a url",
            "ntfy.sh",
            "http://ntfy.sh",
            "ftp://ntfy.sh",
            "https://",
            "https://ntfy.sh/",
            "https://ntfy.sh/sub",
            "https://ntfy.sh?x=1",
            "https://ntfy.sh/?x=1",
            "https://ntfy.sh#frag",
            "https://user@ntfy.sh",
            "https://user:pass@ntfy.sh",
            "https://ntfy.sh:99999",
            "https://ntfy.sh\\@evil.example",
            "https://ntfy.sh\n",
            " https://ntfy.sh",
        )
        for (server in badServers) {
            assertNull(server, MailboxTopic.url(server, topic))
        }
    }

    @Test
    fun `url rejects unusable topic names`() {
        for (topic in listOf("", "a/b", "a?b", "a#b", "a b", "a.b", "x".repeat(65))) {
            assertNull(topic, MailboxTopic.url("https://ntfy.sh", topic))
        }
        assertNotNull(MailboxTopic.url("https://ntfy.sh", MailboxTopic.newTopic(SecureRandom())))
    }

    @Test
    fun `generated address round trips through the port constructor`() {
        val random = SecureRandom()
        val topic = MailboxTopic.newTopic(random)
        val address = MailboxTopic.url("https://ntfy.example", topic)
        assertNotNull(address)
        assertTrue(address!!.startsWith("https://ntfy.example/"))
        assertFalse(address.contains('?'))
        val polled = mutableListOf<String>()
        val port = NtfyMailboxPort(address, "+12265550100", object : MailboxHttp {
            override fun get(url: String, maxBytes: Int): ByteArray? {
                polled += url
                return null
            }
        })
        port.fetch("")
        assertTrue("the port constructor must accept the generated address and poll it", polled.isNotEmpty())
        assertTrue(polled.toString(), polled.first().contains("/json?poll=1&since=all"))
    }
}
