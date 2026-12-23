package org.evensteven.phone.ui.settings

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #598 audit cell E: the three clock-skew render seams (call route
 * error, message-gate refusal, settings line status) must render through the
 * shared CertDateClockSkew helpers instead of inline clock-skew logic
 * drifting apart.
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
    fun callAndMessageSeamsRenderClockSkewThroughSharedHelper() {
        assertEquals(
            "both refusal seams (route error, message gate) must render via CertDateClockSkew.clockSkewDetailSuffix",
            2,
            coordinator.split("clockSkewDetailSuffix(").size - 1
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
