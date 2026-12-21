package org.evensteven.phone.ui.components

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PROVIDER-REJECT calls/video slice: unit tests for the reusable provider-issue
 * presentation (spec CORRECTION) on call-refusal surfaces.
 *
 * Pure catalogue/placeholder tests run on JVM; popup/sheet seam strings and the
 * voip.ms-classifier attribution gates are source pins (no Android runtime in
 * host tests; precedent InCallStrictErrorSurfaceTest).
 */
class ProviderRejectCallsTest {

    private fun source(vararg candidates: String): String =
        candidates.map { File(it) }.firstOrNull { it.exists() }?.readText()
            ?: error("source file not found: ${candidates.first()}")

    private val dialog: String get() = source(
        "src/main/java/org/evensteven/phone/ui/components/LinePickerDialog.kt",
        "app/src/main/java/org/evensteven/phone/ui/components/LinePickerDialog.kt"
    )

    private val sheet: String get() = source(
        "src/main/java/org/evensteven/phone/ui/components/ProviderIssueSheet.kt",
        "app/src/main/java/org/evensteven/phone/ui/components/ProviderIssueSheet.kt"
    )

    private val coordinator: String get() = source(
        "src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt",
        "app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"
    )

    private val card: String get() = source(
        "src/main/java/org/evensteven/phone/ui/settings/SettingsLinesSections.kt",
        "app/src/main/java/org/evensteven/phone/ui/settings/SettingsLinesSections.kt"
    )

    // ---------------------------------------------------------------- catalogue

    @Test
    fun catalogue_parsesShippedRows_withProviderWhereAndResNames() {
        val json = """
            {"issues":[
              {"id":"call_refused","provider":"voip.ms","where":"popup","whatRes":"provider_issue_call_refused_what","supportRes":"provider_issue_call_refused_support","resultsAnchor":null},
              {"id":"video_redial","provider":"voip.ms","where":"redial","whatRes":"provider_issue_video_redial_what","supportRes":"provider_issue_call_refused_support","resultsAnchor":""}
            ]}
        """.trimIndent()
        val rows = ProviderIssueCatalogue.parse(json)
        assertEquals(2, rows.size)
        assertEquals("call_refused", rows[0].id)
        assertEquals("voip.ms", rows[0].provider)
        assertEquals("popup", rows[0].where)
        assertEquals("provider_issue_call_refused_what", rows[0].whatResName)
        assertEquals("provider_issue_call_refused_support", rows[0].supportResName)
        assertNull(rows[0].resultsAnchor)
        assertEquals("video_redial", rows[1].id)
        assertNull(rows[1].resultsAnchor) // blank anchor -> null
        val found = ProviderIssueCatalogue.rowById(rows, "video_redial")
        assertEquals("video_redial", found?.id)
        assertNull(ProviderIssueCatalogue.rowById(rows, "missing_id")) // missing id handled
    }

    @Test
    fun catalogue_emptyIssues_yieldsEmptyList() {
        assertTrue(ProviderIssueCatalogue.parse("{}").isEmpty())
    }

    // ------------------------------------------------------------ placeholders

    @Test
    fun fillPlaceholders_fillsNamedPlaceholders_keepsUnknownAndNoSecrets() {
        val filled = fillPlaceholders(
            "Exact error: {error}&#10;Call id: {call_id}&#10;UTC: {utc}",
            mapOf("error" to "488 Not Acceptable Here", "call_id" to "call-1", "utc" to "2026-12-21 05:30:00 UTC")
        )
        assertTrue(filled.contains("488 Not Acceptable Here"))
        assertTrue(filled.contains("call-1"))
        assertTrue(filled.contains("2026-12-21 05:30:00 UTC"))
        // unknown placeholder stays as written (missing id handled)
        assertTrue(fillPlaceholders("{missing}", mapOf("error" to "x")).contains("{missing}"))
    }

    // ------------------------------------------------- popup / sheet seam strings

    @Test
    fun strictRouteDialog_exposesProviderRefusalSeam_withAttributionAndInfoButton() {
        assertTrue(dialog.contains("providerRefusal: ProviderIssue? = null"))
        assertTrue(dialog.contains("R.string.provider_refusal_attribution"))
        assertTrue(dialog.contains("ProviderIssueInfoButton("))
        assertTrue(dialog.contains("provider_issue_info_strict_dialog"))
        assertTrue(dialog.contains("ProviderIssueSheet("))
        // title/removal untouched (#750): fixed title res + dismiss-only close kept
        assertTrue(dialog.contains("route_error_title"))
        assertTrue(dialog.contains("R.string.close"))
    }

    @Test
    fun providerIssueSheet_rendersSpecSheetItems_withCopySeams() {
        assertTrue(sheet.contains("R.string.provider_issue_words_header"))
        assertTrue(sheet.contains("R.string.provider_issue_support_header"))
        assertTrue(sheet.contains("R.string.provider_issue_copy_button"))
        assertTrue(sheet.contains("R.string.provider_issue_limitation"))
        assertTrue(sheet.contains("R.string.provider_issue_ticket_line"))
        assertTrue(sheet.contains("R.string.provider_issue_test_results"))
        assertTrue(sheet.contains("R.string.messages_copied"))
        assertTrue(sheet.contains("ClipData.newPlainText"))
        assertTrue(sheet.contains("Icons.Rounded.Info"))
    }

    @Test
    fun activities_passRefusalIntoDialog_consumingTogether() {
        val main = source(
            "src/main/java/org/evensteven/phone/ui/MainActivity.kt",
            "app/src/main/java/org/evensteven/phone/ui/MainActivity.kt"
        )
        val incall = source(
            "src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt",
            "app/src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt"
        )
        assertTrue(main.contains("providerRefusal = strictRefusal"))
        assertTrue(incall.contains("providerRefusal = strictRefusal"))
        assertTrue(coordinator.contains("lastStrictRefusal"))
        assertTrue(coordinator.contains("fun consumeStrictError()"))
    }

    // ------------------------------------- voip.ms classifier attribution gates

    @Test
    fun callRefusalIssue_gatesOnVoipMsClassifier_onlyVoipMsRendersAttribution() {
        assertTrue(coordinator.contains("isAudioOnlyProviderDomain(account.domain)"))
        assertTrue(coordinator.contains("\"voip.ms\""))
        assertTrue(coordinator.contains("ProviderPreset.VOIP_MS.brandName"))
        assertTrue(coordinator.contains("rowId = \"call_refused\""))
        assertTrue(coordinator.contains("rowId = \"video_redial\""))
        // unknown provider: helper returns null before any provider-named string
        val before = coordinator.substringAfter("fun callRefusalIssue").substringBefore("ProviderIssue(")
        assertTrue(before.contains("return null"))
    }

    @Test
    fun registrationCard_attributionOnlyWhereProviderSpecific_unknownProviderNoAttribution() {
        assertTrue(card.contains("isAudioOnlyProviderDomain(acc.domain)"))
        assertTrue(card.contains("return null"))
        assertTrue(card.contains("R.string.provider_refusal_attribution"))
        assertTrue(card.contains("provider_issue_info_registration_card"))
        // clock-skew TLS detail excluded (generic cert refusal stays plain)
        assertTrue(card.contains("CertDateClockSkew.isClockSkewText(detail)"))
    }
}
