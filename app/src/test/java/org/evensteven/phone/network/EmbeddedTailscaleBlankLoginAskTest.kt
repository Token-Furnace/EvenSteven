package org.evensteven.phone.network

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #366 blank-login-URL recovery pins (host source-presence precedent, see
 * EmbeddedTailscaleReuseProbeTest): NEEDS_LOGIN without a usable loginUrl must
 * still show a way to ask for a new sign-in address on the guided card, that
 * affordance must trigger the node re-start that re-asks control, and the
 * existing non-blank Sign in flow stays untouched.
 */
class EmbeddedTailscaleBlankLoginAskTest {

    private fun source(path: String): String {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.first { it.exists() }.readText()
    }

    private val sections: String = source(
        "src/main/java/org/evensteven/phone/ui/settings/SettingsNetworkSections.kt"
    )
    private val manager: String = source(
        "src/main/java/org/evensteven/phone/network/EmbeddedTailscaleManager.kt"
    )
    private val sheet: String = source(
        "src/main/java/org/evensteven/phone/ui/settings/LinesAndSettingsSheet.kt"
    )
    private val main: String = source(
        "src/main/java/org/evensteven/phone/ui/MainActivity.kt"
    )
    private val baseStrings: String = source("src/main/res/values/strings.xml")

    @Test
    fun blankNeedsLoginCardOffersAskForNewSignInAddress() {
        assertTrue(
            "blank NEEDS_LOGIN must render the Ask action on the guided card",
            sections.contains("embState == EmbeddedTailscaleState.NEEDS_LOGIN && state.embeddedLoginUrl.isBlank()")
        )
        assertTrue(
            "Ask action must fire the card callback",
            sections.contains("onClick = onAskNewSignInAddress")
        )
        assertTrue(
            "Ask action must carry the new label string",
            sections.contains("R.string.ts_embedded_ask_new_signin")
        )
    }

    @Test
    fun blankCaseNeverShowsDeadEmptyCardNorSignInWithoutUrl() {
        assertTrue(
            "Sign in button must stay gated on a non-blank URL (untouched non-blank flow)",
            sections.contains(
                "embState == EmbeddedTailscaleState.NEEDS_LOGIN && state.embeddedLoginUrl.isNotBlank()"
            ) && sections.contains("R.string.ts_embedded_sign_in")
        )
        assertTrue(
            "guided explainer/URL section must stay gated on a non-blank URL",
            sections.contains("R.string.ts_embedded_login_explainer")
        )
    }

    @Test
    fun askNewSignInAddressRestartsNodeInsteadOfDoingNothing() {
        assertTrue(
            "manager must expose the re-request entry point",
            manager.contains("fun askNewSignInAddress()")
        )
        assertTrue(
            "re-request must re-start the embedded node (startup re-asks control)",
            manager.contains("fun askNewSignInAddress() {\n        restartIfEnabled()\n    }")
        )
    }

    @Test
    fun sheetThreadsAskActionFromActivityIntoCard() {
        assertTrue(
            "sheet must declare the ask callback",
            sheet.contains("onAskNewSignInAddress: () -> Unit")
        )
        assertTrue(
            "sheet must feed the ask callback into the Tailscale card",
            sheet.contains("onAskNewSignInAddress = onAskNewSignInAddress")
        )
    }

    @Test
    fun activityWiresAskActionToManagerRestart() {
        assertTrue(
            "activity must bind the ask callback to the manager re-request",
            main.contains("onAskNewSignInAddress = { app.embeddedTailscaleManager.askNewSignInAddress() }")
        )
    }

    @Test
    fun askLabelStringExistsInBaseResources() {
        assertTrue(
            "Ask label must be a real resource in base values",
            baseStrings.contains("ts_embedded_ask_new_signin")
        )
        assertFalse(
            "Ask label must not be empty",
            baseStrings.contains("<string name=\"ts_embedded_ask_new_signin\"></string>")
        )
    }
}
