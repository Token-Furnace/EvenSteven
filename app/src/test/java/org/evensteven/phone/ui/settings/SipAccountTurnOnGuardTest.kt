package org.evensteven.phone.ui.settings

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #752: the SIP card's "Turn on Built-in Tailscale" action must
 * take the exact same enable path as the Network card switch —
 * `onToggleEmbeddedTailscale(true)` at the sheet, which the host
 * wires to persist the preference and start the embedded manager
 * (resync follows from the bridge running callback). The card must
 * also gate the action on the exact built-in-offline refusal with
 * the preference actually off, and carry the catalogued testTag.
 *
 * Host source guard in the SipAccountDeleteConfirmGuardTest pattern:
 * the card needs a Compose/Android runtime; the behavioral click-path
 * test lives in androidTest (SipAccountCardTurnOnTailscaleTest).
 */
class SipAccountTurnOnGuardTest {

    private fun source(path: String): String {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.first { it.exists() }.readText()
    }

    private val cardSource: String = source(
        "src/main/java/org/evensteven/phone/ui/settings/SettingsLinesSections.kt"
    )
    private val sheetSource: String = source(
        "src/main/java/org/evensteven/phone/ui/settings/LinesAndSettingsSheet.kt"
    )

    @Test
    fun sheetWiresCardActionToSwitchOnPathWithRealPref() {
        assertTrue(
            "card action must call the sheet switch callback with true",
            sheetSource.contains("onTurnOnBuiltInTailscale = { onToggleEmbeddedTailscale(true) }")
        )
        assertTrue(
            "card must receive the real embedded preference, not a constant",
            sheetSource.contains("builtInTailscaleEnabled = settings.embeddedTailscaleEnabled")
        )
    }

    @Test
    fun cardGatesActionOnExactRefusalAndPrefOff() {
        assertTrue(
            "action requires the exact built-in-offline refusal classification",
            cardSource.contains("status?.isBuiltInTailscaleOffline() == true")
        )
        assertTrue(
            "action requires the built-in preference to be off",
            cardSource.contains("!builtInTailscaleEnabled")
        )
        assertTrue(
            "action requires an enabled line (disabled lines stay muted, #546)",
            cardSource.contains("acc.enabled && !builtInTailscaleEnabled")
        )
    }

    @Test
    fun cardActionCarriesCataloguedTag() {
        assertTrue(
            "testTag must equal the catalog entry id (settings_sip_turn_on_builtin_tailscale)",
            cardSource.contains(".testTag(\"settings_sip_turn_on_builtin_tailscale\")")
        )
        assertTrue(
            "action must render the localized remedy string",
            cardSource.contains("R.string.turn_on_builtin_tailscale")
        )
    }
}
