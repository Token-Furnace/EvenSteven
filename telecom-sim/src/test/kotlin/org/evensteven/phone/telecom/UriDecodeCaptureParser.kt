package org.evensteven.phone.telecom

import java.security.MessageDigest

/**
 * Parser for UriDecodeProbeTest capture artifacts (ORACLE2 §3.3/§4.2.1).
 * Test-source only: the future decodeNumber pin test parses pinned
 * PHYSICAL captures through this. The committed emulator rehearsal
 * fixture exercises parser mechanics only - its values are provisional
 * and must never be pinned as expected decode outputs.
 */
internal data class UriDecodeCaptureProvenance(
    val sdk: String?,
    val release: String?,
    val manufacturer: String?,
    val model: String?,
    val hardware: String?,
    val fingerprint: String?,
    val date: String?,
    val appSha: String?,
    val vectors: Int?,
) {
    /** Emulator captures are provisional (decision rule: physical pins only). */
    val isEmulatorCapture: Boolean
        get() {
            val hw = hardware.orEmpty().lowercase()
            val ident = listOf(fingerprint.orEmpty(), model.orEmpty(), hardware.orEmpty())
                .joinToString(" ").lowercase()
            return EMULATOR_HARDWARE.any { it in hw } ||
                EMULATOR_IDENT.any { it in ident }
        }

    private companion object {
        val EMULATOR_HARDWARE = listOf("goldfish", "ranchu", "cuttlefish", "emu64", "emulator", "vbox", "virtual")
        val EMULATOR_IDENT = listOf("sdk_gphone", "emulator", "emu64", "generic", "android_sdk")
    }
}

internal sealed interface UriDecodeOracleRow {
    data class Decoded(val label: String, val value: String) : UriDecodeOracleRow
    data class Failed(val label: String, val exceptionClass: String) : UriDecodeOracleRow
}

internal object UriDecodeCaptureParser {

    fun parse(text: String): Pair<UriDecodeCaptureProvenance, Map<String, UriDecodeOracleRow>> {
        val lines = text.lines().filter { it.isNotEmpty() }
        require(lines.isNotEmpty() && lines[0].startsWith("# URI_DECODE_CAPTURE_PROVENANCE")) {
            "capture artifact missing provenance header"
        }
        val provenance = parseProvenance(lines[0])
        val rows = linkedMapOf<String, UriDecodeOracleRow>()
        for (line in lines.drop(1)) {
            val (label, row) = parseRow(line)
            require(rows.put(label, row) == null) { "duplicate capture row label=$label" }
        }
        return provenance to rows
    }

    private fun parseProvenance(header: String): UriDecodeCaptureProvenance {
        fun field(key: String): String? =
            Regex("""(?:^| )""" + Regex.escape(key) + """=(\S+)""").find(header)?.groupValues?.get(1)
        return UriDecodeCaptureProvenance(
            sdk = field("sdk"),
            release = field("release"),
            manufacturer = field("manufacturer"),
            model = field("model"),
            hardware = field("hardware"),
            fingerprint = field("fingerprint"),
            date = field("date"),
            appSha = field("appSha"),
            vectors = field("vectors")?.toIntOrNull(),
        )
    }

    private fun parseRow(line: String): Pair<String, UriDecodeOracleRow> {
        val label = Regex("""label=(\S+)""").find(line)?.groupValues?.get(1)
            ?: error("capture row without label: ${line.take(120)}")
        val resultAt = line.indexOf(" result=")
        require(resultAt >= 0) { "$label: capture row without result=" }
        val result = line.substring(resultAt + " result=".length).substringBefore(" ")
        return when (result) {
            "EXCEPTION" -> {
                val exc = Regex("""exceptionClass=(\S+)""").find(line)?.groupValues?.get(1)
                    ?: error("$label: EXCEPTION row without exceptionClass")
                label to UriDecodeOracleRow.Failed(label, exc)
            }
            "OK" -> label to UriDecodeOracleRow.Decoded(label, decodeValue(label, line))
            else -> error("$label: unknown result=$result")
        }
    }

    private fun decodeValue(label: String, line: String): String {
        if (label == "P43") return decodeP43(line)
        val cpsText = Regex("""decodedCps=\[([^\]]*)\]""").find(line)?.groupValues?.get(1)
            ?: error("$label: OK row without decodedCps")
        if (cpsText.isEmpty()) return ""
        return cpsText.split(",").joinToString("") { token ->
            val cp = token.trim().removePrefix("U+").toInt(16)
            require(cp in 0..0x10FFFF) { "$label: codepoint out of range: $token" }
            StringBuilder().appendCodePoint(cp).toString()
        }
    }

    private fun decodeP43(line: String): String {
        val cpsField = Regex("""decodedCps=\[(.+?)\](?: |$|])""").find(line)?.groupValues?.get(1)
            ?: error("P43: OK row without decodedCps")
        val expectedSha = Regex("""sha256=([0-9a-fA-F]+)""").find(cpsField)?.groupValues?.get(1)
            ?: error("P43: decodedCps without sha256")
        val escStart = line.indexOf("decodedEsc=") + "decodedEsc=".length
        var esc = line.substring(escStart)
        val tailAt = esc.lastIndexOf(" inputSha256=")
        if (tailAt >= 0) esc = esc.substring(0, tailAt)
        val decoded = unescape(esc) ?: error("P43: decodedEsc does not unescape")
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(decoded.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        require(digest == expectedSha) { "P43: decoded sha256 mismatch with decodedEsc" }
        return decoded
    }

    /** Inverse of the probe's escape(): \\, \n, \r, \t, \uXXXX; else literal. */
    private fun unescape(s: String): String? {
        val out = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c != '\\') {
                out.append(c)
                i++
                continue
            }
            if (i + 1 >= s.length) return null
            when (s[i + 1]) {
                '\\' -> { out.append('\\'); i += 2 }
                'n' -> { out.append('\n'); i += 2 }
                'r' -> { out.append('\r'); i += 2 }
                't' -> { out.append('\t'); i += 2 }
                'u' -> {
                    if (i + 6 > s.length) return null
                    val hex = s.substring(i + 2, i + 6)
                    if (hex.any { it !in "0123456789abcdefABCDEF" }) return null
                    out.append(hex.toInt(16).toChar())
                    i += 6
                }
                else -> return null
            }
        }
        return out.toString()
    }
}
