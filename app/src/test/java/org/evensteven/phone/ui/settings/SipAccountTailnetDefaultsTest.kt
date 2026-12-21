package org.evensteven.phone.ui.settings

import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.BUILT_IN_TAILSCALE_OFFLINE_DETAIL
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.isBuiltInTailscaleOffline
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #365: the per-account relay switch default. A saved choice always wins;
 * only a new account (null) follows the built-in Tailscale enabled state.
 * Also hosts the issue #752 built-in-offline classifier matrix
 * ([builtInOfflineActionMatchesOnlyTheExactRefusal]).
 */
class SipAccountTailnetDefaultsTest {

    @Test
    fun newAccountDefaultsToRelayWhenEmbeddedTailscaleEnabled() {
        assertTrue(defaultUseEmbeddedTailscale(saved = null, embeddedTailscaleEnabled = true))
    }

    @Test
    fun newAccountStaysDirectWhenEmbeddedTailscaleDisabled() {
        assertFalse(defaultUseEmbeddedTailscale(saved = null, embeddedTailscaleEnabled = false))
    }

    @Test
    fun existingDirectAccountIsNotSilentlyReRouted() {
        assertFalse(defaultUseEmbeddedTailscale(saved = false, embeddedTailscaleEnabled = true))
    }

    @Test
    fun existingRelayAccountKeepsRelayEvenWhenNodeDisabled() {
        // Keeping the saved true is deliberate: syncAccounts then refuses
        // fail-closed with "Built-in Tailscale offline" instead of silently
        // downgrading the account to a direct connection.
        assertTrue(defaultUseEmbeddedTailscale(saved = true, embeddedTailscaleEnabled = false))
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
