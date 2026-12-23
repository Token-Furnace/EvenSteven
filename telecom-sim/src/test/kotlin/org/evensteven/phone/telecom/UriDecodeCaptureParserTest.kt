package org.evensteven.phone.telecom

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

/**
 * Parser-mechanics test against the provisional emulator rehearsal capture
 * (emulator-5594, API 36). Values asserted here pin the PARSER (row counts,
 * hash integrity, field decoding), never Uri.decode ground truth: emulator
 * captures are not pinnable per the ORACLE2 decision rule.
 */
class UriDecodeCaptureParserTest {

    private fun loadFixture(): ByteArray {
        val input = javaClass.getResourceAsStream("/uri-decode-oracle-fixture/rehearsal-emulator.tsv")
        requireNotNull(input) { "fixture resource missing" }
        return input.use { it.readBytes() }
    }

    @Test
    fun fixtureBytesMatchRecordedHash() {
        val digest = MessageDigest.getInstance("SHA-256").digest(loadFixture())
            .joinToString("") { "%02x".format(it) }
        assertEquals(
            "559e93916e44b75d4c7af28610a3162721a426d8c5d0e44a3c84fc33de0d736a",
            digest,
        )
    }

    @Test
    fun parsesProvenanceAndClassifiesEmulator() {
        val (prov, _) = UriDecodeCaptureParser.parse(
            loadFixture().toString(Charsets.UTF_8)
        )
        assertEquals("36", prov.sdk)
        assertEquals("Google", prov.manufacturer)
        assertEquals(54, prov.vectors)
        assertEquals(null, prov.appSha)
        assertTrue(prov.isEmulatorCapture)
    }

    @Test
    fun parsesAllRowsWithSpotValues() {
        val (_, rows) = UriDecodeCaptureParser.parse(
            loadFixture().toString(Charsets.UTF_8)
        )
        assertEquals(54, rows.size)
        fun decoded(label: String): String =
            (rows.getValue(label) as UriDecodeOracleRow.Decoded).value
        assertEquals("+", decoded("P3"))
        assertEquals("+", decoded("P16"))
        assertEquals("\u0000", decoded("P23"))
        assertEquals("%20", decoded("P37"))
        assertEquals("112", decoded("P47"))
        assertEquals(1, decoded("P44").length)
        assertEquals(0xD800, decoded("P44")[0].code)
        assertEquals("A".repeat(10_000), decoded("P43"))
        assertTrue(rows.values.none { it is UriDecodeOracleRow.Failed })
    }
}
