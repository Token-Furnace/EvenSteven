package org.evensteven.phone.scamcheck

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ES-PEI23 source-presence wiring pins (JVM, no Compose runtime in this
 * module): the chip gate, lifecycle wiring, notification slots, settings row
 * and opt-in default-off, pinned in source exactly where the risk lives.
 */
class ScamCallCheckWiringTest {

    private fun occurrences(haystack: String, needle: String): Int {
        var count = 0
        var from = 0
        while (true) {
            val at = haystack.indexOf(needle, from)
            if (at < 0) break
            count++
            from = at + needle.length
        }
        return count
    }

    private fun src(rel: String): String = listOf(
        File("src/main/java/$rel"),
        File("app/src/main/java/$rel")
    ).first { it.exists() }.readText()

    private fun res(rel: String): String = listOf(
        File("src/main/res/$rel"),
        File("app/src/main/res/$rel")
    ).first { it.exists() }.readText()

    @Test
    fun chip_gatedOnVerdictAndPhaseOnlyWhileRinging() {
        val screen = src("org/evensteven/phone/ui/incall/InCallScreen.kt")
        assertTrue(screen.contains("ScamCallCheckSurface.chipVisible(call.scamVerdict, call.phase)"))
        assertTrue(screen.contains("ScamCallCheckChip(call = call)"))
        // Answer/end leave INCOMING: the phase inside chipVisible clears at once.
        // Compact landscape skips the visual chip but keeps the accessible
        // warning contentDescription, zero-size, without displacing controls.
        assertTrue(screen.contains("compactIncoming"))
        assertTrue(screen.contains("scamCheckWarningContentDescription(call)"))
        assertTrue(screen.contains(".size(0.dp)"))
        assertTrue(screen.contains("contentDescription = warningDesc"))
    }

    @Test
    fun compactLandscapeAccessibleWarningTextEquivalent() {
        val desc = src("org/evensteven/phone/ui/incall/ScamCallCheckWarningDesc.kt")
        assertTrue(desc.contains("stringResource(R.string.scam_call_check_headline)"))
        assertTrue(desc.contains("pluralStringResource(R.plurals.scam_call_check_reports, count, count)"))
        assertTrue(desc.contains("stringResource(R.string.scam_call_check_attribution)"))
        assertTrue(desc.contains("joinToString"))
        assertTrue(desc.contains("count != null && count > 0"))
    }

    @Test
    fun chip_threeLinesAndAttributionBranches() {
        val chip = src("org/evensteven/phone/ui/incall/ScamCallCheckChip.kt")
        assertTrue(chip.contains("testTag(\"incoming_scam_check_warning\")"))
        assertTrue(chip.contains("stringResource(R.string.scam_call_check_headline)"))
        assertTrue(chip.contains("testTag(\"scam_check_headline\")"))
        // count line only for a positive actual count; zero/absent omit (no plural call under a null/zero gate)
        val code = chip.substringAfter("fun ScamCallCheckChip")
        val gate = code.substringBefore("pluralStringResource(R.plurals.scam_call_check_reports")
        assertTrue(gate.contains("count != null && count > 0"))
        assertTrue(chip.contains("pluralStringResource(R.plurals.scam_call_check_reports, count, count)"))
        assertTrue(chip.contains("testTag(\"scam_check_reports\")"))
        val attribution = chip.substringAfter("scam_call_check_attribution")
        assertTrue(chip.contains("stringResource(R.string.scam_call_check_attribution)"))
        // tappable only in the validated branch; exactly one clickable in the chip
        assertTrue(chip.contains(".clickable {"))
        assertTrue(occurrences(chip, ".clickable {") == 1)
        assertTrue(chip.contains("browser.openUri(canonical)"))
        assertTrue(chip.contains("runCatching"))
        assertTrue(chip.contains("EvenStevenEvents.press(InCallTags.SCAM_CHECK_ATTRIBUTION)"))
        // attribution rendered in both branches (plain text when invalid); the
        // plain branch carries its own unique tag (duplicate-tag rule)
        assertTrue(occurrences(chip, "testTag(\"scam_check_attribution\")") == 1)
        assertTrue(chip.contains("testTag(\"scam_check_attribution_plain\")"))
    }

    @Test
    fun canonicalValidationWiredBeforeTap() {
        val surface = src("org/evensteven/phone/scamcheck/ScamCallCheckSurface.kt")
        assertTrue(surface.contains("uri.scheme?.lowercase() != \"https\""))
        assertTrue(surface.contains("uri.host?.lowercase() != ATTRIBUTION_HOST"))
        assertTrue(surface.contains("const val ATTRIBUTION_HOST = \"scamcallcheck.com\""))
    }

    @Test
    fun lifecycle_callIdBoundDiscards() {
        val cellular = src("org/evensteven/phone/telecom/CellularCallManager.kt")
        assertTrue(cellular.contains("primary?.callId != callId || primary.phase != CallPhase.INCOMING"))
        assertTrue(cellular.contains("scamVerdicts[callId] = verdict"))
        assertTrue(cellular.contains("scamVerdicts.remove(callKey)"))
        assertTrue(cellular.contains("scamVerdict = scamVerdicts[id]?.takeIf { phase == CallPhase.INCOMING }"))
        val coord = src("org/evensteven/phone/service/UnifiedCallCoordinator.kt")
        assertTrue(coord.contains("primary?.callId != callId || primary.phase != CallPhase.INCOMING) return false"))
        assertTrue(coord.contains("primary.copy(scamVerdict = verdict)"))
        assertTrue(coord.contains("showIncomingCallNotification(appContext, updated)"))
    }

    @Test
    fun notificationSlotsCarryAttribution() {
        val cellular = src("org/evensteven/phone/telecom/CellularCallManager.kt")
        assertTrue(occurrences(cellular, "scamLine ?: body") == 2)
        val sip = src("org/evensteven/phone/service/SipForegroundService.kt")
        assertTrue(sip.contains("scamLine ?: withScreeningNotice("))
        assertTrue(sip.contains("R.string.incoming_call_sip_line_number"))
        assertTrue(sip.contains("scamLine ?: withScreeningNotice("))
        val surface = src("org/evensteven/phone/scamcheck/ScamCallCheckSurface.kt")
        assertTrue(surface.contains("context.getString(R.string.scam_call_check_notification)"))
        assertTrue(surface.contains("chipVisible(info.scamVerdict, info.phase)"))
    }

    @Test
    fun attributionVisibleWhereverResultShown() {
        val values = res("values/strings.xml")
        assertTrue(values.contains("scamcallcheck.com"))
        assertTrue(values.contains("name=\"scam_call_check_notification\""))
        val notif = values.substringAfter("scam_call_check_notification\"").substringBefore("</string>")
        assertTrue(notif.contains("scamcallcheck.com"))
        val subtitle = values.substringAfter("consent_lookup_subtitle\"").substringBefore("</string>")
        assertTrue(subtitle.contains("scamcallcheck.com"))
    }

    @Test
    fun consentControlOwnershipPins() {
        // Per 02:07 split + inspection 04:53: no parallel global toggle fork -
        // the consent control the engine reads is claude-screening per-line
        // Calls UI/storage; PEI23 UI delta carries no setScamCallCheckOptIn writer.
        val main = src("org/evensteven/phone/ui/MainActivity.kt")
        org.junit.Assert.assertFalse(main.contains("setScamCallCheckOptIn"))
        val repo = src("org/evensteven/phone/data/SettingsRepository.kt")
        org.junit.Assert.assertFalse(repo.contains("setScamCallCheckOptIn"))
    }
}
