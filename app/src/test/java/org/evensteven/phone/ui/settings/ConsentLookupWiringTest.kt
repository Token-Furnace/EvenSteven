package org.evensteven.phone.ui.settings

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source-presence wiring pins for the consent controls (ES-PEI23 consent UI
 * slice; no Compose UI test infra in this module). Proves the surface is
 * composed in the settings sheet behind its own item, the callbacks are the
 * sheet's consent params, MainActivity persists through the replace-all seam
 * with the read-only [ScreeningActions.with] contract, and every control is
 * tagged for #489 remote refs.
 */
class ConsentLookupWiringTest {

    private fun src(rel: String): String = listOf(
        File("src/main/java/org/evensteven/phone/ui/settings/$rel"),
        File("app/src/main/java/org/evensteven/phone/ui/settings/$rel")
    ).first { it.exists() }.readText()

    @Test
    fun `surface composed in the settings sheet behind the consent item`() {
        val sheet = src("LinesAndSettingsSheet.kt")
        assertTrue(sheet.contains("item(key = \"consent_lookup\""))
        assertTrue(sheet.contains("ConsentLookupSurface("))
        assertTrue(sheet.contains("onAllLinesChoice = onSetConsentLookupAll"))
        assertTrue(sheet.contains("onLineChoice = onSetConsentLookupLine"))
        assertTrue(sheet.contains("consentLookupLines(simInventory, sipAccounts)"))
        assertTrue(sheet.contains("onSetConsentLookupAll: (CallAction) -> Unit"))
        assertTrue(sheet.contains("onSetConsentLookupLine: (line: String, action: CallAction?) -> Unit"))
    }

    @Test
    fun `surface renders all lines row per line rows and the editor reset`() {
        val surface = src("ConsentLookupSurface.kt")
        assertTrue(surface.contains("consent_all_lines"))
        assertTrue(surface.contains("consent_set_per_line"))
        assertTrue(surface.contains("consent_same_as_all"))
        assertTrue(surface.contains("consent_line_prev"))
        assertTrue(surface.contains("consent_line_next"))
        assertTrue(surface.contains("onLineChoice(line.key, null)"))
        assertTrue(surface.contains("onAllLinesChoice(CallAction.WARN)"))
        assertTrue(surface.contains("onAllLinesChoice(CallAction.OFF)"))
    }

    @Test
    fun `controls tagged for remote refs`() {
        val surface = src("ConsentLookupSurface.kt")
        for (tag in listOf("consent_all_off", "consent_all_warn", "consent_set_per_line",
                "consent_line_off", "consent_line_warn", "consent_line_inherit",
                "consent_line_prev", "consent_line_next", "consent_line_close")) {
            assertTrue("missing tag $tag", surface.contains("testTag(\"$tag\")"))
        }
    }

    @Test
    fun `main activity persists through the replace-all seam with the with contract`() {
        val main = listOf(
            File("src/main/java/org/evensteven/phone/ui/MainActivity.kt"),
            File("app/src/main/java/org/evensteven/phone/ui/MainActivity.kt")
        ).first { it.exists() }.readText()
        assertTrue(main.contains("onSetConsentLookupAll = { action ->"))
        assertTrue(main.contains("onSetConsentLookupLine = { line, action ->"))
        assertTrue(main.contains("withAllLinesLookupChoice("))
        assertTrue(main.contains("withLineLookupChoice("))
        assertTrue(main.contains("setScreeningConfig("))
    }

    @Test
    fun `logic file mirrors the engine well-formed gate and write contract`() {
        val logic = src("ConsentLookupLogic.kt")
        assertTrue(logic.contains("RingAccountKeys.SIM_UNKNOWN"))
        assertTrue(logic.contains("actions.with(ScreeningActions.ALL_LINES, scamCallCheckLookup, action)"))
        assertTrue(logic.contains("actions.with(line, scamCallCheckLookup, action)"))
        assertTrue(logic.contains("CallRule.lookup(\"scamcallcheck\")"))
    }

    @Test
    fun `wording strings present in base resources`() {
        val base = listOf(
            File("src/main/res/values/strings.xml"),
            File("app/src/main/res/values/strings.xml")
        ).first { it.exists() }.readText()
        for (key in listOf("consent_lookup_title", "consent_lookup_subtitle", "consent_lookup_terms",
                "consent_all_lines", "consent_choice_off", "consent_choice_warn",
                "consent_same_as_all", "consent_set_per_line", "consent_master_off_note",
                "consent_line_dialog_title", "consent_line_prev", "consent_line_next")) {
            assertTrue("missing $key", base.contains("name=\"$key\""))
        }
    }
}
