package org.evensteven.phone.data

import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.UnifiedCallRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pure-JVM regression suite for `:data`/`:core-model` number-key normalization:
 * canonical favorite keys, caller-label keys, contact-name lookup (exact +
 * last-nine suffix fallback), personal-label annotation, and sentinel handling.
 *
 * Module provenance: this file references `:data` top-level functions in this
 * package plus `:core-model` [UnifiedCallRecord]/enums and JUnit4. It references
 * NO `:screening-core`, NO `:telecom-sim`, NO `app/` and NO `android.*` symbols,
 * so it compiles and runs on `:data`'s isolated classpath
 * (implementation `:core-model`, compileOnly/test org.json, JUnit).
 *
 * Coverage is complementary to the existing data tests: SystemCallLogMapperTest
 * already pins mapper eligibility/sentinels and basic contact upgrades; this
 * file focuses on the number-key normalization matrix, the documented
 * local-vs-E.164 key gap, the last-nine fallback guard, and that personal
 * labels annotate without rewriting display name/provenance.
 */
class CallHistoryNormalizationKeyTest {

    private fun record(
        number: String,
        name: String = number,
        source: CallerNameSource = CallerNameSource.NUMBER,
    ): UnifiedCallRecord = UnifiedCallRecord(
        uniqueKey = "k:$number",
        transportType = CallTransportType.CELLULAR,
        lineId = null,
        lineLabel = "SIM",
        remoteNumber = number,
        remoteName = name,
        nameSource = source,
        direction = CallDirection.INCOMING,
        timestampMs = 1L,
        durationSec = 0L,
    )

    // --- canonicalFavoriteNumber / callerLabelKey ---

    @Test
    fun canonicalFavoriteNumber_E164AndLocalVariantsCollapseToStableDigitKeys() {
        assertEquals("15551234567", canonicalFavoriteNumber("+15551234567"))
        assertEquals("15551234567", canonicalFavoriteNumber("15551234567"))
        assertEquals("15551234567", canonicalFavoriteNumber("  +1 555 123 4567  "))
        assertEquals("15551234567", canonicalFavoriteNumber("+1-555-123-4567"))
        val localVariants = listOf("(555) 123-4567", "555.123.4567", "555-123-4567", " 5551234567 ")
        localVariants.forEach { assertEquals("5551234567", canonicalFavoriteNumber(it)) }
        // Deterministic: repeated calls are stable.
        assertEquals(canonicalFavoriteNumber("+15551234567"), canonicalFavoriteNumber("+15551234567"))
        assertEquals(canonicalFavoriteNumber("(555) 123-4567"), canonicalFavoriteNumber("555-123-4567"))
        // Documented observed gap: local 10-digit and +E.164 11-digit are NOT equal keys.
        assertNotEquals(
            "local 10-digit and +E.164 11-digit currently normalize differently",
            canonicalFavoriteNumber("(555) 123-4567"),
            canonicalFavoriteNumber("+15551234567"),
        )
        // Empty/whitespace keys are empty, never null.
        assertEquals("", canonicalFavoriteNumber(""))
        assertEquals("", canonicalFavoriteNumber("   "))
    }

    @Test
    fun callerLabelKey_equalsCanonicalFavoriteNumberAndStripsSipSchemeLowercase() {
        assertEquals(canonicalFavoriteNumber("+15551234567"), callerLabelKey("+15551234567"))
        assertEquals(callerLabelKey("(555) 123-4567"), callerLabelKey("555.123.4567"))
        assertEquals("5551234567", callerLabelKey("  (555)123-4567  "))
        // SIP: scheme stripped, address lowercased, '@' kept as the key separator.
        assertEquals("1001@10.203.63.1", callerLabelKey("SIP:1001@10.203.63.1"))
        assertEquals("alice@example.com", callerLabelKey("sips:Alice@Example.COM"))
        // Phone vs SIP keys stay distinct (no accidental cross-transport join).
        assertNotEquals(callerLabelKey("+15551234567"), callerLabelKey("sip:+15551234567@pbx.example"))
        assertEquals("", callerLabelKey(""))
        assertEquals("", callerLabelKey("   "))
    }

    // --- applyContactName: exact key and last-nine suffix fallback ---

    @Test
    fun applyContactName_formattedVariantMatchesAndUpgradesSourcePreservingNumber() {
        val lookup = mapOf("5551234567" to "Alice")
        val rec = record("(555) 123-4567", name = "(555) 123-4567")
        val out = applyContactName(rec, lookup)
        assertEquals("Alice", out.remoteName)
        assertEquals(CallerNameSource.CONTACT, out.nameSource)
        // Original display number is preserved; only name/source are upgraded.
        assertEquals("(555) 123-4567", out.remoteNumber)
        // E.164 variant in the same key space also matches.
        val e164 = applyContactName(record("+1-555-123-4567"), mapOf("15551234567" to "Bob"))
        assertEquals("Bob", e164.remoteName)
        assertEquals(CallerNameSource.CONTACT, e164.nameSource)
        assertEquals("+1-555-123-4567", e164.remoteNumber)
    }

    @Test
    fun applyContactName_localAndE164DoNotCrossMatch_documentedKeyMismatch() {
        // 10-digit local vs 11-digit/+E.164 are different canonical keys today,
        // so each fails to resolve against the other's key (pinned behavior).
        val local = record("(555) 123-4567")
        val localUnchanged = applyContactName(local, mapOf("15551234567" to "Bob"))
        assertEquals("(555) 123-4567", localUnchanged.remoteNumber)
        assertEquals("(555) 123-4567", localUnchanged.remoteName)
        assertEquals(CallerNameSource.NUMBER, localUnchanged.nameSource)

        val e164 = record("+15551234567")
        val e164Unchanged = applyContactName(e164, mapOf("5551234567" to "Alice"))
        assertEquals("+15551234567", e164Unchanged.remoteNumber)
        assertEquals("+15551234567", e164Unchanged.remoteName)
        assertEquals(CallerNameSource.NUMBER, e164Unchanged.nameSource)
    }

    @Test
    fun applyContactName_suffixFallbackUsesLastNineDigits_andGuardsShortNumbers() {
        // Exact key wins over the suffix fallback.
        assertEquals(
            "Exact",
            applyContactName(record("15551234567"), mapOf("15551234567" to "Exact")).remoteName,
        )
        // 11-digit E.164 falls back to the last 9 digits ("s:<last9>").
        val suffixed = applyContactName(record("+1 (555) 123-4567"), mapOf("s:551234567" to "Bob"))
        assertEquals("Bob", suffixed.remoteName)
        assertEquals(CallerNameSource.CONTACT, suffixed.nameSource)
        // 6-digit numbers do NOT use the 9-digit suffix fallback (length guard).
        val short = applyContactName(record("123456"), mapOf("s:123456" to "Six"))
        assertEquals("123456", short.remoteName)
        assertEquals(CallerNameSource.NUMBER, short.nameSource)
        // ...but an exact 6-digit key still matches.
        assertEquals("Six", applyContactName(record("123456"), mapOf("123456" to "Six")).remoteName)
    }

    @Test
    fun applyContactName_blankOrNoMatchLeavesRecordUntouched() {
        val blank = record("", name = "Unknown")
        val blankOut = applyContactName(blank, mapOf("5551234567" to "Alice"))
        assertEquals("", blankOut.remoteNumber)
        assertEquals("Unknown", blankOut.remoteName)
        assertEquals(CallerNameSource.NUMBER, blankOut.nameSource)

        val international = record("+442079460958", name = "Intl")
        val noMatch = applyContactName(international, mapOf("5551234567" to "Alice"))
        assertEquals("+442079460958", noMatch.remoteNumber)
        assertEquals("Intl", noMatch.remoteName)
        assertEquals(CallerNameSource.NUMBER, noMatch.nameSource)
        // Empty lookup is a no-op too.
        assertEquals("Intl", applyContactName(international, emptyMap()).remoteName)
    }

    // --- applyPersonalLabel: annotation-only, eligibility-gated ---

    @Test
    fun applyPersonalLabel_isAnnotationOnlyAndRefusesBlankAndSentinelNumbers() {
        val labels = mapOf("5551234567" to "Alice", "200@pbx.example" to "PBX")
        val rec = record("(555) 123-4567", name = "Unknown", source = CallerNameSource.NUMBER)
        val labeled = applyPersonalLabel(rec, labels)
        assertEquals("Alice", labeled.personalLabel)
        // A personal label must not rewrite the display name or its provenance.
        assertEquals("Unknown", labeled.remoteName)
        assertEquals(CallerNameSource.NUMBER, labeled.nameSource)
        assertEquals("(555) 123-4567", labeled.remoteNumber)
        // SIP key: scheme stripped and lowercased before lookup.
        assertEquals("PBX", applyPersonalLabel(record("SIP:200@PBX.Example"), labels).personalLabel)
        // Sentinel and blank numbers are ineligible for labeling.
        assertNull(applyPersonalLabel(record("-2", name = "Unknown"), labels).personalLabel)
        assertNull(applyPersonalLabel(record("", name = "Unknown"), labels).personalLabel)
        // Empty map or blank label value leaves the personal label null.
        assertNull(applyPersonalLabel(rec, emptyMap()).personalLabel)
        assertNull(applyPersonalLabel(rec, mapOf("5551234567" to "   ")).personalLabel)
    }
}