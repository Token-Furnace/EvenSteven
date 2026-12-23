package org.evensteven.phone.ui.components

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PROVIDER-REJECT consolidated calls/video surfaces: unit tests for the reusable
 * provider-issue presentation (spec CORRECTION, slice B component API) on
 * call-refusal surfaces.
 *
 * Pure catalogue tests run on JVM; popup/sheet seam strings and the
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
        "src/main/java/org/evensteven/phone/ui/components/ProviderIssue.kt",
        "app/src/main/java/org/evensteven/phone/ui/components/ProviderIssue.kt"
    )

    private val coordinator: String get() = source(
        "src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt",
        "app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"
    )

    private val incallNotice: String get() = source(
        "src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt",
        "app/src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt"
    )

    private val card: String get() = source(
        "src/main/java/org/evensteven/phone/ui/settings/SettingsLinesSections.kt",
        "app/src/main/java/org/evensteven/phone/ui/settings/SettingsLinesSections.kt"
    )

    // ---------------------------------------------------------------- catalogue

    @Test
    fun catalogue_parsesShippedRows_withProviderWhereShowsAndAnchor() {
        val json = """
            {"issues":[
              {"id":"call_refused","provider":"voip.ms","where-shows":["outgoing-call-refused-popup"],"plainText":"p","exactWords":[],"supportMessage":"s","resultsPageAnchor":null,"triggerWhen":"t","fallbackNote":"f"},
              {"id":"video_redial","provider":"voip.ms","where-shows":["audio-redial-notice"],"plainText":"p","exactWords":[],"supportMessage":"s","resultsPageAnchor":"","triggerWhen":"t","fallbackNote":"f"}
            ]}
        """.trimIndent()
        val rows = parseProviderIssues(json)
        assertEquals(2, rows.size)
        assertEquals("call_refused", rows[0].id)
        assertEquals("voip.ms", rows[0].provider)
        assertEquals(listOf("outgoing-call-refused-popup"), rows[0].whereShows)
        assertNull(rows[0].resultsPageAnchor)
        assertEquals("video_redial", rows[1].id)
        assertNull(rows[1].resultsPageAnchor) // blank anchor -> null
        val found = providerIssueById(rows, "video_redial")
        assertEquals("video_redial", found?.id)
        assertNull(providerIssueById(rows, "missing_id")) // missing id handled
    }

    @Test
    fun catalogue_emptyIssues_yieldsEmptyList() {
        assertTrue(parseProviderIssues("{}").isEmpty())
    }

    // ------------------------------------------------- popup / sheet seam strings

    @Test
    fun strictNoticeBanner_exposesProviderRefusalSeam_withInfoButton() {
        assertTrue(incallNotice.contains("providerRefusal: ProviderIssue? = null"))
        assertTrue(incallNotice.contains("ProviderIssueInfoButton("))
        assertTrue(incallNotice.contains("provider_issue_info_incall_notice"))
        assertTrue(incallNotice.contains("ProviderIssueSheet("))
        assertTrue(incallNotice.contains("in_call_" + "${'$'}{kind}_banner"))
    }

    @Test
    fun providerIssueSheet_rendersSpecSheetItems_withCopySeams() {
        assertTrue(sheet.contains("R.string.provider_issue_limitation"))
        assertTrue(sheet.contains("R.string.provider_issue_portal_line"))
        assertTrue(sheet.contains("R.string.provider_issue_test_results"))
        assertTrue(sheet.contains("R.string.provider_issue_copied"))
        assertTrue(sheet.contains("R.string.privacy_unavailable"))
        assertTrue(sheet.contains("ClipData.newPlainText"))
        assertTrue(sheet.contains("Icons.Rounded.Info"))
        assertTrue(sheet.contains("provider_issue_copy_button"))
        assertTrue(sheet.contains("provider_issue_test_results_link"))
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
        assertTrue(main.contains("issue = refusalNow"))
        assertTrue(incall.contains("providerRefusal = strictRefusal"))
        assertTrue(coordinator.contains("lastStrictRefusal"))
        assertTrue(coordinator.contains("fun consumeStrictError()"))
    }

    // ------------------------------------- voip.ms classifier attribution gates

    @Test
    fun callRefusalIssue_gatesOnVoipMsClassifier_onlyVoipMsRendersAttribution() {
        assertTrue(coordinator.contains("isAudioOnlyProviderDomain(account.domain)"))
        assertTrue(coordinator.contains("\"voip.ms\""))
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
