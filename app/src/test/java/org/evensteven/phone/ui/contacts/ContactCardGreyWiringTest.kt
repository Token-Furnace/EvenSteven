package org.evensteven.phone.ui.contacts

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #750 seat (contacts card, voice): wiring guards for the grey/reason rule.
 *
 * The rule itself (which lines can place a call, and why) is enforced against
 * the real DialpadDecision by ContactCardGreyRuleTest; this file pins the
 * wiring: ContactActionCircle gained enabled/reason, the default Call circle is
 * enabled from the dual rule with a reason, the SIM/SIP row clickables are
 * gated and grey with a reason line, and the host passes the live emergency
 * detector. Video buttons are out of scope (#1312 uiapi) and must stay untouched.
 *
 * Source-wiring style per RecentsCallCardWiringTest; pure JVM, no Android/Compose.
 */
class ContactCardGreyWiringTest {

    private fun source(path: String): String {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.first { it.exists() }.readText()
    }

    private val cardSource = source("src/main/java/org/evensteven/phone/ui/contacts/ContactCardSheet.kt")
    private val hostSource = source("src/main/java/org/evensteven/phone/ui/MainActivity.kt")

    @Test
    fun contactActionCircleGainsEnabledReasonAndGreyNoOpClick() {
        assertTrue(
            "ContactActionCircle gains enabled",
            cardSource.contains("enabled: Boolean = true")
        )
        assertTrue(
            "ContactActionCircle gains reason",
            cardSource.contains("reason: String? = null")
        )
        assertTrue(
            "disabled circle uses clickable(enabled = enabled) so a tap is a no-op",
            cardSource.contains("clickable(enabled = enabled")
        )
        assertTrue(
            "reason renders as a second line",
            cardSource.contains("if (reason != null)")
        )
        assertTrue(
            "reason caps at two lines",
            Regex("maxLines\\s*=\\s*2").containsMatchIn(cardSource)
        )
    }

    @Test
    fun defaultCallCircleIsEnabledFromDualRuleWithReason() {
        val callCircleAt = cardSource.indexOf("icon = Icons.Rounded.Call")
        assertTrue("default Call circle exists", callCircleAt >= 0)
        val onClickAt = cardSource.indexOf("onClick = { onCallDefault(primary) }", callCircleAt)
        assertTrue("default Call circle is wired", onClickAt > callCircleAt)
        val block = cardSource.substring(callCircleAt, onClickAt + "onClick = { onCallDefault(primary) }".length)
        assertTrue(
            "default Call uses the dual-rule helper",
            block.contains("ContactCardAvailability.defaultCall(") ||
                cardSource.contains("ContactCardAvailability.defaultCall(")
        )
        assertTrue(
            "default Call passes enabled = defaultCall.enabled",
            block.contains("enabled = defaultCall.enabled")
        )
        assertTrue(
            "default Call passes a reason",
            block.contains("reason = contactLineReason(defaultCall.reason)")
        )
    }

    @Test
    fun simAndSipRowsAreGatedWithGreyAndReason() {
        assertTrue(
            "SIM row clickable is gated",
            Regex("clickable\\(\\s*enabled = lineEnabled").containsMatchIn(cardSource)
        )
        assertTrue(
            "SIM row click is guarded",
            cardSource.contains("onClick = { if (lineEnabled) onCallViaLine(sim.lineId, primary) }")
        )
        assertTrue(
            "SIM row has a reason line",
            cardSource.contains("val lineReason = contactLineReason(lineAvailability)")
        )
        assertTrue(
            "SIP row clickable is gated",
            Regex("clickable\\(\\s*enabled = sipEnabled").containsMatchIn(cardSource)
        )
        assertTrue(
            "SIP row click is guarded",
            cardSource.contains("onClick = { if (sipEnabled) onCallViaLine(sip.lineId, primary) }")
        )
        assertTrue(
            "SIP row has a reason line",
            cardSource.contains("val sipReason = contactLineReason(sipAvailability)")
        )
        assertFalse(
            "no ungated SIM row click remains",
            cardSource.contains(".clickable { onCallViaLine")
        )
        assertFalse(
            "no ungated SIP row click remains",
            cardSource.contains("clickable(onClick = { onCallViaLine")
        )
    }

    @Test
    fun hostPassesLiveLinesAndEmergencyDetector() {
        assertTrue(
            "host passes the live available-lines snapshot",
            hostSource.contains("lines = availableLines")
        )
        assertTrue(
            "host passes the emergency detector",
            hostSource.contains("emergencyDetector = app.callCoordinator.emergencyDetector")
        )
        assertTrue(
            "card declares the emergency detector parameter",
            cardSource.contains("emergencyDetector: EmergencyNumberDetector")
        )
    }

    @Test
    fun reasonUsesTheDialpadStringTemplates() {
        for (template in listOf(
            "R.string.dialpad_line_offline",
            "R.string.dialpad_sim_no_service",
            "R.string.dialpad_sim_airplane",
            "R.string.dialpad_sim_absent"
        )) {
            assertTrue(
                "card must reuse the dialpad reason template $template",
                cardSource.contains(template)
            )
        }
    }

    @Test
    fun videoButtonsAreUntouched() {
        // #1312 uiapi owns video; the contacts card must not gain or change video buttons.
        assertFalse("no Videocam icon in the contacts card", cardSource.contains("Videocam"))
        assertFalse("no withVideo plumbing in the contacts card", cardSource.contains("withVideo"))
    }
}
