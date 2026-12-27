package org.evensteven.phone.ui.settings

import android.content.Context
import android.view.KeyEvent
import android.view.inputmethod.InputMethodManager
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * #1241 keyboard-hidden Save in the Built-in Tailscale Configure dialog: with the
 * auth field focused the IME covers the bottom button row, BACK cancelled the
 * dialog (losing edits). Every check drives the real dialog on an emulator with
 * a real IME; tags follow the docs/remote-api catalog ids.
 */
class EmbeddedTailscaleConfigDialogImeSaveTest {

    @get:Rule
    val composeRule = createComposeRule()

    private var saved: Triple<String, String, String>? = null
    private var loggedOut = false
    private var dismissed = false

    private fun show(initialAuthKey: String = "", showLogout: Boolean = true) {
        composeRule.setContent {
            MaterialTheme {
                EmbeddedTailscaleConfigDialog(
                    initialHostname = "evensteven",
                    initialAuthKey = initialAuthKey,
                    initialControlUrl = "https://headscale.example.invalid",
                    showLogout = showLogout,
                    onSave = { hostname, authKey, controlUrl ->
                        saved = Triple(hostname, authKey, controlUrl)
                    },
                    onLogout = { loggedOut = true },
                    onDismiss = { dismissed = true }
                )
            }
        }
    }

    /** The emulator must really have the keyboard up before BACK is exercised. */
    private fun assertImeShown(what: String) {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        composeRule.waitUntil(5_000) {
            imm.isActive || imm.isAcceptingText()
        }
        assertTrue("IME must be up before $what", imm.isActive || imm.isAcceptingText())
    }

    @Test
    fun saveIsClickableWhileAuthFieldHasFocus() {
        show(initialAuthKey = "tskey-auth-FAKEFAKEFAKEFAKE")
        composeRule.onNodeWithTag("embedded_tailscale_auth_key_field").performClick()
        composeRule.onNodeWithTag("embedded_tailscale_auth_key_field").performTextInput("x")
        assertImeShown("Save click")
        composeRule.onNodeWithTag("embedded_tailscale_save_button").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertTrue("Save reached the host", saved != null)
        assertTrue("dialog dismissed after Save", dismissed)
    }

    @Test
    fun backWhileKeyboardUpKeepsDialogAndEdits() {
        show(initialAuthKey = "tskey-auth-FAKEFAKEFAKEFAKE")
        composeRule.onNodeWithTag("embedded_tailscale_hostname_field").performTextReplacement("edited-host")
        composeRule.onNodeWithTag("embedded_tailscale_auth_key_field").performClick()
        composeRule.onNodeWithTag("embedded_tailscale_auth_key_field").performTextInput("x")
        assertImeShown("BACK")
        // BACK with the keyboard up must hide the keyboard, not cancel the dialog.
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("embedded_tailscale_save_button").assertIsDisplayed()
        assertFalse("BACK must not dismiss the dialog while the keyboard is up", dismissed)
        composeRule.onNodeWithTag("embedded_tailscale_save_button").performClick()
        composeRule.waitForIdle()
        assertEquals("edited-host", saved?.first)
        assertTrue("edits preserved through BACK then Save", saved != null)
    }

    @Test
    fun clearKeySaveKeepsOtherFieldsAndReachesHost() {
        show(initialAuthKey = "tskey-auth-FAKEFAKEFAKEFAKE")
        composeRule.onNodeWithTag("embedded_tailscale_auth_key_field").performTextReplacement("")
        composeRule.onNodeWithTag("embedded_tailscale_save_button").performClick()
        composeRule.waitForIdle()
        assertEquals("", saved?.second)
        assertEquals("evensteven", saved?.first)
        assertEquals("https://headscale.example.invalid", saved?.third)
    }

    @Test
    fun logoutReachableWhileNodeStarting() {
        show(showLogout = true)
        composeRule.onNodeWithTag("embedded_tailscale_logout_button").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertTrue("logout reached host", loggedOut)
        assertTrue("dialog dismissed after logout", dismissed)
    }

    @Test
    fun cancelButtonLosesEditsByExplicitChoice() {
        show(initialAuthKey = "tskey-auth-FAKEFAKEFAKEFAKE")
        composeRule.onNodeWithTag("embedded_tailscale_hostname_field").performTextReplacement("discard-me")
        composeRule.onNodeWithTag("embedded_tailscale_cancel_button").performClick()
        composeRule.waitForIdle()
        assertTrue("cancel dismisses", dismissed)
        assertFalse("cancel must not save", saved != null)
    }
}
