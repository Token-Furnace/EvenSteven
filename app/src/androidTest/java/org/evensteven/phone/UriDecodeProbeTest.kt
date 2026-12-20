package org.evensteven.phone

import android.net.Uri
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.util.Locale

/**
 * Capture-only oracle probe for `android.net.Uri.decode` parity (#17).
 *
 * This test makes NO assertions about decode outputs. It feeds every probe
 * vector (ORACLE2 section 2, P1-P49) to the platform `Uri.decode`, records
 * the result (or the thrown exception) with unconditional codepoint/length
 * fields (P43 input/output summarized by length+sha256+head/tail codepoints),
 * writes the table to the app-specific external files dir as
 * `uri-decode-capture.tsv` (primary channel; the instrumentation status
 * bundle truncates long AssertionError messages - found in rehearsal), and
 * also throws it as a deliberate [AssertionError]. The committed pin (a
 * later slice) is derived mechanically from that raw capture artifact +
 * its SHA-256 sidecar - never from hand-typed guesses.
 *
 * Run (physical device per ORACLE2 decision rule; bare `gradle`, no gradlew
 * exists on a fresh clone):
 *   gradle :app:connectedDebugAndroidTest \
 *     -Pandroid.testInstrumentationRunnerArguments.class=org.evensteven.phone.UriDecodeProbeTest
 *
 * Expected to FAIL with the capture table in the AssertionError message.
 *
 * Provenance note: the header carries runtime device/API fields plus the
 * capture instant. The app git SHA cannot be known to the test at runtime;
 * the pin step records it in the committed artifact (before hashing, see
 * ORACLE2 section 3.3 workflow step 2).
 */
@RunWith(AndroidJUnit4::class)
class UriDecodeProbeTest {

    // Each vector: (label, input). Ground truth = Uri.decode(input) on the
    // device under test. P43 input is built, not literal (30,000 chars).
    private val vectors: List<Pair<String, String>> = listOf(
        "P1" to "%20",
        "P2" to "%40",
        "P3" to "%2B",
        "P4" to "%23",
        "P5" to "%2A",
        "P6" to "%2C",
        "P7" to "%3B",
        "P8" to "%25",
        "P9" to "%2b",
        "P10" to "%E2%82%AC",
        "P11" to "%C3%A9",
        "P12" to "%2",
        "P13" to "%GG",
        "P14" to "555%",
        "P15" to "%zz",
        "P16" to "+",
        "P17a" to "+49 89 123456",
        "P17b" to "Café",
        "P18" to "",
        "P19" to "%2B44%2G%20",
        "P20" to "%u20AC",
        "P21" to "%FF",
        "P22" to "%C3%28",
        "P23" to "%00",
        "P24" to "%0A",
        "P25" to "%0D",
        "P26" to "%09",
        "P27" to "%7F",
        "P28" to "%C2%80",
        "P29" to "%E2%82",
        "P30" to "%FF%FF",
        "P31" to "%E2%82%28",
        "P32" to "%C0%80",
        "P33" to "%ED%A0%80",
        "P34" to "%F4%90%80%80",
        "P35" to "%F0%9F%98%80",
        "P36" to "\uD83D\uDE00", // literal U+1F600 (surrogate pair in UTF-16)
        "P37" to "%2520",
        "P38" to "%%2B",
        "P39" to "%G2",
        "P40" to "%2G",
        "P41" to "%aF",
        "P42" to "%31",
        "P43" to "%41".repeat(10_000),
        "P44" to "\uD800", // literal unpaired surrogate
        // P44b is a capture superset row (not in the P1-P49 spec table); the
        // pin parser must accept the extra label or drop it explicitly.
        "P44b" to "\uD800A",
        "P45a" to " 5551234",
        "P45b" to "5551234 ",
        "P45c" to " 5551234 ",
        "P45d" to "%205551234%20",
        "P46" to "%E2%80%AE",
        "P47" to "%31%31%32",
        "P48" to "\\n", // literal backslash + n (two chars)
        "P49" to "A\\%0A", // literal A, literal backslash, then encoded LF
    )

    private fun cps(s: String): String =
        s.codePoints().toArray().joinToString(",") { "U+%04X".format(it) }

    private fun escape(s: String): String = buildString {
        for (c in s) when {
            c == '\\' -> append("\\\\") // backslash itself, first
            c == '\n' -> append("\\n")
            c == '\r' -> append("\\r")
            c == '\t' -> append("\\t")
            c.code < 0x20 || c.code in 0x7F..0x9F || c.code in 0xD800..0xDFFF ->
                append("\\u%04X".format(c.code)) // NUL, C0/C1/DEL, unpaired surrogates
            else -> append(c)
        }
    }

    private fun sha256Hex(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    @Test
    fun captureUriDecodeGroundTruth() {
        // Locale.ROOT: %d must stay ASCII digits (ar/fa locales localize %d,
        // which would break mechanical parsing of the capture artifact).
        val prov = "sdk=%d release=%s manufacturer=%s model=%s hardware=%s fingerprint=%s"
            .format(Locale.ROOT, Build.VERSION.SDK_INT, Build.VERSION.RELEASE,
                Build.MANUFACTURER, Build.MODEL, Build.HARDWARE, Build.FINGERPRINT)
        val table = StringBuilder()
        table.append("# URI_DECODE_CAPTURE_PROVENANCE $prov date=${Instant.now()} vectors=${vectors.size}\n")
        for ((label, input) in vectors) {
            // P43 (30,000-char input): full input codepoint/escape dumps would
            // be ~240k chars and truncate the instrumentation channel (found
            // in emulator rehearsal, D2). Record length+sha256+head/tail
            // codepoints instead; all normal vectors keep full lists.
            val inputFields = if (label == "P43")
                "inputChars=${input.length} inputSha256=${sha256Hex(input)} " +
                    "inputCps=[len=${input.length} head=[${cps(input.take(32))}] tail=[${cps(input.takeLast(32))}]] " +
                    "inputEsc=<head32:${escape(input.take(32))} tail32:${escape(input.takeLast(32))}>"
            else
                "inputChars=${input.length} inputCps=[${cps(input)}] inputEsc=${escape(input)}"
            // Plain templates only here: inputFields contains literal '%'
            // from probe inputs and must never be parsed as a format string.
            val head = "URI_DECODE_CAPTURE label=$label $prov $inputFields"
            val row = try {
                val decoded = Uri.decode(input)
                // P43: length + hash unconditional; full codepoint list would
                // be ~10^5 chars, so record head/tail codepoints + hash
                // (the pin parser handles this label by length+hash+pattern).
                val cpsField = if (label == "P43")
                    "[len=${decoded.length} sha256=${sha256Hex(decoded)} head=[${cps(decoded.take(32))}] tail=[${cps(decoded.takeLast(32))}]] DRIVER-NOTE-FULL-LIST-OMITTED-BY-DESIGN"
                else "[${cps(decoded)}]"
                "$head result=OK decodedChars=${decoded.length} decodedCps=$cpsField decodedEsc=${escape(decoded)}" +
                    if (label == "P43") " inputSha256=${sha256Hex(input)}" else ""
            } catch (e: Throwable) {
                "$head result=EXCEPTION exceptionClass=${e.javaClass.name} " +
                    "exceptionMessageChars=${e.message.orEmpty().length} " +
                    "exceptionMessageCps=[${cps(e.message.orEmpty())}] exceptionMessageEsc=${escape(e.message.orEmpty())}"
            }
            table.append(row).append('\n')
            android.util.Log.d("URI_DECODE_ORACLE", row) // secondary; AssertionError below is the channel
        }
        // Primary channel: write the full table to the app-specific external
        // files dir (pullable via adb without binder/status size truncation;
        // rehearsal on emulator-5594 showed the AssertionError channel alone
        // truncates ~197KB in). Best-effort: failure here must not lose the
        // AssertionError channel below.
        try {
            val dir = InstrumentationRegistry.getInstrumentation().targetContext
                .getExternalFilesDir(null)
            if (dir != null) File(dir, "uri-decode-capture.tsv").writeText(table.toString())
        } catch (t: Throwable) {
            android.util.Log.d("URI_DECODE_ORACLE", "file-write failed: ${t.javaClass.name}")
        }
        // Secondary channel: deliberate failure carrying the table into the test report.
        throw AssertionError(table.toString())
    }
}
