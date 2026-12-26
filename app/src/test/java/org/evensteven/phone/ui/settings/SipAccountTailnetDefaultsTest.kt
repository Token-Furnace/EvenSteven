package org.evensteven.phone.ui.settings

import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.BUILT_IN_TAILSCALE_OFFLINE_DETAIL
import org.evensteven.phone.model.NetworkPath
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.isBuiltInTailscaleOffline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #365: the default network path of a line. A saved choice always wins;
 * only a new account (null) follows the built-in Tailscale enabled state.
 * Also hosts the issue #752 built-in-offline classifier matrix
 * ([builtInOfflineActionMatchesOnlyTheExactRefusal]).
 */
class SipAccountTailnetDefaultsTest {

    @Test
    fun newLineFollowsTheBuiltInTailscaleSetting() {
        assertEquals(NetworkPath.TAILSCALE, initialNetworkPath(null, embeddedTailscaleEnabled = true))
        assertEquals(NetworkPath.DIRECT, initialNetworkPath(null, embeddedTailscaleEnabled = false))
    }

    @Test
    fun openingTheEditorNeverMovesAStoredLine() {
        NetworkPath.entries.forEach { path ->
            listOf(true, false).forEach { assertEquals(path, initialNetworkPath(path, it)) }
        }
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
