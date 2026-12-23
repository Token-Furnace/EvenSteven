package org.evensteven.phone.data

import org.evensteven.phone.model.PathProfile
import org.evensteven.phone.model.PathProfiles
import org.evensteven.phone.model.TurnRelayTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PathProfileRecordsTest {
    private val relay = PathProfile(
        "r1", "Hotel", proxyHost = "p.example.test", proxyPort = 443, proxyUsername = "u", proxyPassword = "pp",
        proxyAuthRequired = true, proxyTls = true, turnHost = "t.example.test", turnPort = null,
        turnUsername = "tu", turnPassword = "tp", turnRealm = "x", turnTransport = TurnRelayTransport.TCP,
    )

    @Test fun `stored text comes back the same`() {
        val paths = PathProfiles(listOf(relay), mapOf("a" to "r1", "b" to PathProfile.DIRECT_ID))
        assertEquals(paths, PathProfileRecords.decode(PathProfileRecords.encode(paths)))
    }

    @Test fun `backup without credentials has no passwords`() {
        val text = PathProfileRecords.encodeProfiles(listOf(relay), secrets = false).toString()
        assertFalse("\"pp\"" in text || "\"tp\"" in text)
    }

    @Test fun `kept passwords do not follow a changed server`() {
        val blank = relay.copy(proxyPassword = "", turnPassword = "")
        assertEquals(listOf(relay), PathProfileRecords.keepSecrets(listOf(blank), listOf(relay)))
        val moved = PathProfileRecords.keepSecrets(listOf(blank.copy(proxyHost = "evil.example.test")), listOf(relay))
        assertEquals("", moved.single().proxyPassword)
        assertEquals("tp", moved.single().turnPassword)
    }

    @Test fun `built-in id or broken text is refused`() {
        val fake = PathProfileRecords.encodeProfiles(listOf(relay.copy(id = PathProfile.DIRECT_ID)))
        assertTrue(runCatching { PathProfileRecords.decodeProfiles(fake) }.isFailure)
        assertTrue(runCatching { PathProfileRecords.decode("{}") }.isFailure)
    }
}
