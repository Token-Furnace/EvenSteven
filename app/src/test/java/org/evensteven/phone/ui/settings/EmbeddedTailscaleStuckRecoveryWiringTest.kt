package org.evensteven.phone.ui.settings

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1241 stuck-Connecting recovery pins (source-presence precedent, see
 * EmbeddedTailscaleBlankLoginAskTest): the Configure dialog must keep Save
 * reachable with the keyboard up, BACK must hide the keyboard without losing
 * edits, Sign out must stay reachable while the node is starting, and the
 * clear-key Save must reach the repository so the next start runs keyless.
 */
class EmbeddedTailscaleStuckRecoveryWiringTest {

    private fun source(path: String): String {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.first { it.exists() }.readText()
    }

    private val dialogs: String = source(
        "src/main/java/org/evensteven/phone/ui/settings/SettingsDialogs.kt"
    )
    private val sheet: String = source(
        "src/main/java/org/evensteven/phone/ui/settings/LinesAndSettingsSheet.kt"
    )
    private val main: String = source(
        "src/main/java/org/evensteven/phone/ui/MainActivity.kt"
    )
    private val manager: String = source(
        "src/main/java/org/evensteven/phone/network/EmbeddedTailscaleManager.kt"
    )
    private val repo: String = source(
        "src/main/java/org/evensteven/phone/data/SipAccountRepository.kt"
    )

    @Test
    fun configureDialogKeepsSaveReachableWithKeyboardUp() {
        assertTrue(
            "dialog content must lift above the IME",
            dialogs.contains("EmbeddedTailscaleConfigDialog") &&
                dialogs.substringAfter("EmbeddedTailscaleConfigDialog").contains(".imePadding()")
        )
        assertTrue(
            "BACK with the keyboard up must hide the keyboard, not dismiss",
            dialogs.contains("BackHandler(enabled = imeShown)")
        )
        assertTrue(
            "keyboard visibility must come from the IME insets",
            dialogs.contains("WindowInsets.ime.getBottom(LocalDensity.current) > 0")
        )
    }

    @Test
    fun signOutReachableWhileNodeStarting() {
        assertTrue(
            "dialog must render Sign out beyond RUNNING",
            dialogs.contains("if (showLogout) {")
        )
        assertTrue(
            "sheet must pass Sign out visibility for every non-stopped state",
            sheet.contains("showLogout = embeddedTailscaleStatus.state != EmbeddedTailscaleState.STOPPED")
        )
        assertTrue(
            "Sign out action must keep reaching disableAndLogout",
            main.contains("onLogoutEmbeddedTailscale = {\n                app.embeddedTailscaleManager.disableAndLogout()\n            }")
        )
    }

    @Test
    fun logoutNeverClearsStoredAuthKey() {
        assertTrue(
            "logout must clear node state only",
            manager.contains("stopBridge(logout = true)") && manager.contains("stateDir.deleteRecursively()")
        )
        assertFalse(
            "logout must never wipe the keystore auth key",
            manager.substringAfter("fun logout()").substringBefore("fun restartIfEnabled").contains("setTailscaleAuthKey")
        )
    }

    @Test
    fun clearKeySaveReachesRepositoryAndRestartsKeyless() {
        assertTrue(
            "Save must persist the auth key verbatim (empty clears the row)",
            main.contains("app.sipAccountRepository.setTailscaleAuthKey(authKey)")
        )
        assertTrue(
            "Save must restart the node so the cleared key takes effect",
            main.contains("app.embeddedTailscaleManager.restartIfEnabled()")
        )
        assertTrue(
            "empty key must remove the stored row",
            repo.contains("store.setValue(KEY_TS_AUTH_KEY, trimmed.ifEmpty { null })")
        )
    }
}
