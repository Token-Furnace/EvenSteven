package org.evensteven.phone.ui.settings

import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.BUILT_IN_TAILSCALE_OFFLINE_DETAIL
import org.evensteven.phone.model.PathProfile
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.isBuiltInTailscaleOffline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #365: the default path of a line. A saved choice always wins;
 * only a new line follows the built-in Tailscale enabled state.
 * Also hosts the issue #752 built-in-offline classifier matrix
 * ([builtInOfflineActionMatchesOnlyTheExactRefusal]).
 */
class SipAccountTailnetDefaultsTest {

    private val line = SipAccount(displayName = "a", username = "a", password = "", domain = "sip.example.test")

    @Test
    fun newLineFollowsTheBuiltInTailscaleSetting() {
        assertEquals(PathProfile.TAILNET_ID, defaultPathId(null, embeddedTailscaleEnabled = true))
        assertEquals(PathProfile.DIRECT_ID, defaultPathId(null, embeddedTailscaleEnabled = false))
    }

    @Test
    fun existingLineIsNeverMovedByOpeningTheEditor() {
        listOf(true, false).forEach { on ->
            listOf(PathProfile.DIRECT_ID, PathProfile.TAILNET_ID, "saved").forEach {
                assertEquals(it, defaultPathId(line.copy(pathProfileId = it), on))
            }
        }
    }

    @Test
    fun presetNeverLeavesASavedPath() {
        assertEquals("saved", pathIdForPreset("saved", needsTailscale = true))
        assertEquals(PathProfile.TAILNET_ID, pathIdForPreset(PathProfile.DIRECT_ID, needsTailscale = true))
        assertEquals(PathProfile.DIRECT_ID, pathIdForPreset(PathProfile.TAILNET_ID, needsTailscale = false))
    }

    @Test
    fun builtInOfflineActionMatchesOnlyTheExactRefusal() {
        // Issue #752: the one-tap remedy keys on the exact gate refusal
        // detail + UNREGISTERED state — nothing broader (a REGISTERED
        // or ERROR line must never offer to flip the built-in switch).
        assertTrue(
            AccountStatus("a", RegistrationState.UNREGISTERED, BUILT_IN_TAILSCALE_OFFLINE_DETAIL)
                .isBuiltInTailscaleOffline()
        )
        assertFalse(
            AccountStatus("a", RegistrationState.REGISTERED, BUILT_IN_TAILSCALE_OFFLINE_DETAIL)
                .isBuiltInTailscaleOffline()
        )
        assertFalse(
            AccountStatus("a", RegistrationState.ERROR, BUILT_IN_TAILSCALE_OFFLINE_DETAIL)
                .isBuiltInTailscaleOffline()
        )
        assertFalse(
            AccountStatus("a", RegistrationState.UNREGISTERED, "Signaling proxy unavailable")
                .isBuiltInTailscaleOffline()
        )
        assertFalse(
            AccountStatus("a", RegistrationState.UNREGISTERED, "")
                .isBuiltInTailscaleOffline()
        )
    }
}
