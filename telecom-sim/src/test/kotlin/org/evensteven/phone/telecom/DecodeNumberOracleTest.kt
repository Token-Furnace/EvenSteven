package org.evensteven.phone.telecom

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins [decodeNumber] to the committed Uri.decode capture artifacts
 * (physical S20/API33 + S25/API37, scripts/check_uri_decode_oracle.py):
 * every row of each capture must decode exactly as captured on device.
 * Inputs are reconstructed from the captured inputCps (P43 is the
 * documented length+hash summary form, input "%41" x 10000); expected
 * outputs come from the capture parser, not from hand-typed values.
 */
class DecodeNumberOracleTest {

    private fun loadInputs(text: String): Map<String, String> {
        val inputs = mutableMapOf<String, String>()
        val labelRe = Regex("""label=(\S+)""")
        val cpsRe = Regex("""inputCps=\[([^\]]*)\]""")
        for (line in text.lineSequence()) {
            val label = labelRe.find(line)?.groupValues?.get(1) ?: continue
            if (label == "P43") {
                inputs[label] = "%41".repeat(10_000)
                continue
            }
            val cpsText = cpsRe.find(line)?.groupValues?.get(1)
                ?: error("$label: no inputCps in pinned capture")
            val input = StringBuilder()
            if (cpsText.isNotEmpty()) {
                for (token in cpsText.split(",")) {
                    input.appendCodePoint(token.trim().removePrefix("U+").toInt(16))
                }
            }
            inputs[label] = input.toString()
        }
        return inputs
    }

    private fun checkArtifact(resource: String, expectedSdk: String) {
        val stream = javaClass.getResourceAsStream(resource)
        assertNotNull("missing pinned capture $resource", stream)
        val text = stream!!.readBytes().decodeToString()
        val (provenance, rows) = UriDecodeCaptureParser.parse(text)
        assertEquals(expectedSdk, provenance.sdk)
        assertEquals(54, rows.size)
        val inputs = loadInputs(text)
        assertEquals(rows.keys, inputs.keys)
        for ((label, row) in rows) {
            assertTrue("$label: expected Decoded row, got $row", row is UriDecodeOracleRow.Decoded)
            val expected = (row as UriDecodeOracleRow.Decoded).value
            assertEquals("$label", expected, decodeNumber(inputs.getValue(label)))
        }
    }

    @Test
    fun decodeNumberMatchesPinnedS20Api33Capture() {
        checkArtifact("/uri-decode-oracle/capture-s20-api33.tsv", "33")
    }

    @Test
    fun decodeNumberMatchesPinnedS25Api37Capture() {
        checkArtifact("/uri-decode-oracle/capture-s25-api37.tsv", "37")
    }
}
