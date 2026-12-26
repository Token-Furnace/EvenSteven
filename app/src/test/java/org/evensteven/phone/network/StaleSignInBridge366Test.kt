package org.evensteven.phone.network

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #366 stale-sign-in guards in the Go bridge
 * (tailscale-bridge/bridge.go): switching built-in Tailscale on with saved
 * state that is invalid/stale, half-finished, cleared or key-expired must
 * reach the guided sign-in instead of a dead end.
 *
 * Host source-presence pin in the CertDateRenderSeamTest file-reading
 * precedent (no Robolectric/Compose UI test infra in this repo): the wiring
 * needs the Go bridge source; the host test pins it in source.
 */
class StaleSignInBridge366Test {

    private val bridge: String = listOf(
        File("../tailscale-bridge/bridge.go"),
        File("tailscale-bridge/bridge.go"),
    ).first { it.exists() }.readText()

    @Test
    fun unreadableNodeStateIsQuarantinedBeforeStart() {
        assertTrue(
            "Start must quarantine an unreadable node state before booting tsnet",
            bridge.contains("quarantineUnreadableNodeState(stateDir)"),
        )
        assertTrue(
            "corrupt JSON must be renamed aside, never deleted blind",
            bridge.contains("renameNodeStateAside(f)"),
        )
    }

    @Test
    fun needsLoginAsksForUrlWhateverAuthKeyIsConfigured() {
        assertFalse(
            "the auth-key guard must be gone so interactive login is the recovery for an expired key",
            bridge.contains("loginURL == \"\" && srv.AuthKey == \"\""),
        )
        assertTrue(
            "NeedsLogin without a usable URL must ask for one",
            bridge.contains("if loginURL == \"\" || needsLoginURLRefresh() {"),
        )
    }

    @Test
    fun pendingLoginLinkIsRefreshedWhileScreenOpen() {
        assertTrue(
            "the refresh loop must run while the node sits in NEEDS_LOGIN",
            bridge.contains("loginURLRefreshLoop(ctx, lc, myGen, refreshStop)"),
        )
        assertTrue(
            "a shown URL opens the freshness window",
            bridge.contains("recordShownLoginURL(url)"),
        )
        assertTrue(
            "RUNNING closes the window",
            bridge.contains("noteLoginURLProgress()"),
        )
    }
}
