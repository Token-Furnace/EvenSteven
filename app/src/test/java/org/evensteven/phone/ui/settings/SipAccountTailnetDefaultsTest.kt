package org.evensteven.phone.ui.settings

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #365: the per-account relay switch default. A saved choice always wins;
 * only a new account (null) follows the built-in Tailscale enabled state.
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
}
