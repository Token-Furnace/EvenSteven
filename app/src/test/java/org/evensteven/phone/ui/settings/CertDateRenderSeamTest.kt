package org.evensteven.phone.ui.settings

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #598 audit cell E: clock-skew render seams must not drift apart.
 * The call route-error seam and the settings line render through the
 * shared CertDateClockSkew helpers; the message gate was restructured
 * upstream (#864 raw-category rework) to its own two-line form
 * (wrong-text + raw account state), pinned here in its upstream shape.
 *
 * Host source-presence pins in the InCallSwitchCameraTileTest pattern (no
 * Robolectric/Compose UI test infra in this repo): the seams need an Android
 * runtime to execute, so the host tests pin the wiring in source.
 */
class CertDateRenderSeamTest {

    private val coordinator: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    private val settings: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/settings/SettingsLinesSections.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/settings/SettingsLinesSections.kt")
    ).first { it.exists() }.readText()

    @Test
    fun callSeamRendersClockSkewThroughSharedHelper() {
        assertEquals(
            "route-error seam must render via CertDateClockSkew.clockSkewDetailSuffix (message gate has its own upstream form, pinned below)",
            1,
            coordinator.split("clockSkewDetailSuffix(").size - 1
        )
    }

    @Test
    fun messageGateStillRendersClockSkewHintInUpstreamForm() {
        assertTrue(
            "message gate must keep the raw-category rendering for the account state",
            coordinator.contains("SipCallGuards.rawAccountState(gate.state, gate.detail)")
        )
        assertTrue(
            "date-shaped message-gate detail must still render the cert_date_wrong hint",
            coordinator.contains("CertDateClockSkew.isClockSkewText(gate.detail)")
        )
    }

    @Test
    fun settingsDateBranchRendersClockSkewLabelBeforeTailscaleRemedy() {
        assertTrue(
            "settings status must render the clock-skew label via CertDateClockSkew.clockSkewLabel",
            settings.contains("clockSkewLabel(")
        )
        assertTrue(
            "date branch must precede the turn_on_builtin_tailscale remedy",
            settings.indexOf("clockSkewLabel") < settings.indexOf("turn_on_builtin_tailscale")
        )
    }
}
