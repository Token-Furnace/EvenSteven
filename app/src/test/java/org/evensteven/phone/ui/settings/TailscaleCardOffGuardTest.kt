package org.evensteven.phone.ui.settings

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #751 source pins: the Built-in Tailscale card must bind the pure
 * derivation with the real embedded-enabled preference, render the OFF
 * states, and never render the system-VPN Connected path or address as the
 * built-in node's status. The Lab6012 line-status honesty path stays intact.
 */
class TailscaleCardOffGuardTest {

    private fun source(path: String): String {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.first { it.exists() }.readText()
    }

    private val networkSections: String = source(
        "src/main/java/org/evensteven/phone/ui/settings/SettingsNetworkSections.kt"
    )
    private val sectionLogic: String = source(
        "src/main/java/org/evensteven/phone/ui/settings/SettingsSectionLogic.kt"
    )
    private val sheet: String = source(
        "src/main/java/org/evensteven/phone/ui/settings/LinesAndSettingsSheet.kt"
    )
    private val linesSections: String = source(
        "src/main/java/org/evensteven/phone/ui/settings/SettingsLinesSections.kt"
    )

    @Test
    fun sheetFeedsRealEmbeddedPrefIntoCardState() {
        assertTrue(
            "card state must receive settings.embeddedTailscaleEnabled",
            sheet.contains("embeddedEnabled = settings.embeddedTailscaleEnabled")
        )
    }

    @Test
    fun cardBindsDerivationToEmbeddedEnabledAndSystemVpnPresence() {
        assertTrue(
            "card derivation call must pass state.embeddedEnabled",
            networkSections.contains("embeddedEnabled = state.embeddedEnabled")
        )
        assertTrue(
            "card derivation call must pass state.systemConnected as system VPN presence",
            networkSections.contains("systemVpnPresent = state.systemConnected")
        )
    }

    @Test
    fun cardNeverRendersSystemConnectedOrSystemAddressAsBuiltInStatus() {
        assertFalse(
            "built-in card must not render R.string.tailscale_connected (system address leak)",
            networkSections.contains("R.string.tailscale_connected")
        )
        assertFalse(
            "SYSTEM_CONNECTED kind must be gone from the card",
            networkSections.contains("SYSTEM_CONNECTED")
        )
        assertFalse(
            "SYSTEM_CONNECTED kind must be gone from derivation",
            sectionLogic.contains("SYSTEM_CONNECTED")
        )
        assertFalse(
            "card status dot/icon must not turn green from systemConnected alone",
            networkSections.contains("state.systemConnected ->")
        )
    }

    @Test
    fun cardRendersOffStatesFromDerivation() {
        assertTrue(
            "OFF_SYSTEM_VPN must map to the new honest string",
            networkSections.contains("EmbeddedTailscaleStatusTextKind.OFF_SYSTEM_VPN") &&
                networkSections.contains("R.string.ts_embedded_off_system_vpn")
        )
        assertTrue(
            "OFF must reuse the existing off string",
            networkSections.contains("EmbeddedTailscaleStatusTextKind.OFF ->") &&
                networkSections.contains("R.string.access_state_off")
        )
    }

    @Test
    fun lab6012LineHonestyPathStaysIntact() {
        assertTrue(
            "Lab6012 built-in-offline refusal classification must remain untouched",
            linesSections.contains("status?.isBuiltInTailscaleOffline() == true")
        )
    }
}
