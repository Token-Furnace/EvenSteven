package org.evensteven.phone.ui.settings

import android.net.Uri
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.core.app.ActivityOptionsCompat
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.ThemeMode
import org.evensteven.phone.ring.AccountRingSettings
import org.evensteven.phone.ring.RingAccountKeys
import org.evensteven.phone.ring.RingTone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * Issue #22: the ordinary-user flows through the real settings backup UI, with only the system file
 * picker replaced by a fake registry that answers with a file in the app cache. FAKE credentials only.
 * Back up with a passphrase, wipe, restore: wrong passphrase refused with nothing changed, right one restores.
 */
class SettingsBackupRestoreFlowTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app get() = EvenStevenApp.instance
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var target: File
    private val fakeKey = "tskey-auth-FAKEFAKE-fakefakefake"
    private val fakePass = "FAKE-line-password-1234"
    private val ringKey = RingAccountKeys.sip("flow-line")
    private val ring = AccountRingSettings(tone = RingTone.Preinstalled("content://media/internal/audio/media/7"), vibrate = true)
    private val phrase = "correct horse battery staple 42"

    private class FakePicker(var uri: Uri?) : ActivityResultRegistry() {
        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
            @Suppress("UNCHECKED_CAST")
            dispatchResult(requestCode, uri as O)
        }
    }

    @Before
    fun setUp() {
        target = File(ctx.cacheDir, "settings-flow-test.evensteven-backup").also { it.delete() }
        seed()
    }

    @After
    fun tearDown() {
        wipe()
        target.delete()
    }

    private fun seed() {
        app.sipAccountRepository.saveAccount(
            SipAccount(id = "flow-line", displayName = "Flow Test", username = "1000", password = fakePass, domain = "pbx.example.invalid", enabled = false)
        )
        app.sipAccountRepository.setTailscaleAuthKey(fakeKey)
        app.sipAccountRepository.setVoipMsDid("flow-line", "9025550100")
        app.ringSettingsRepository.set(ringKey, ring)
        app.settingsRepository.setThemeMode(ThemeMode.DARK)
        app.settingsRepository.setEmbeddedTailscaleConfig("flow-host", "https://headscale.example.invalid")
    }

    private fun wipe() {
        app.sipAccountRepository.deleteAccount("flow-line")
        app.sipAccountRepository.setTailscaleAuthKey("")
        app.sipAccountRepository.setVoipMsDid("flow-line", null)
        app.ringSettingsRepository.reset(ringKey)
        app.settingsRepository.setThemeMode(ThemeMode.LIGHT)
        app.settingsRepository.setEmbeddedTailscaleConfig("evensteven", "")
    }

    private fun show(picker: FakePicker) {
        composeRule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides object : ActivityResultRegistryOwner {
                override val activityResultRegistry: ActivityResultRegistry = picker
            }) { MaterialTheme { SettingsBackupSection() } }
        }
    }

    @Test
    fun backupSaveIsDisabledUntilPassphrasesMatch() {
        show(FakePicker(Uri.fromFile(target)))
        composeRule.onNodeWithTag(BackupTags.BACKUP_ROW).performClick()
        composeRule.onNodeWithTag(BackupTags.SAVE).assertIsNotEnabled()
        composeRule.onNodeWithTag(BackupTags.PASSPHRASE).performTextInput(phrase)
        composeRule.onNodeWithTag(BackupTags.PASSPHRASE_CONFIRM).performTextInput("something else entirely")
        composeRule.onNodeWithTag(BackupTags.SAVE).assertIsNotEnabled()
        assertFalse(target.exists())
    }

    @Test
    fun fullCycle() {
        show(FakePicker(Uri.fromFile(target)))
        composeRule.onNodeWithTag(BackupTags.BACKUP_ROW).performClick()
        composeRule.onNodeWithTag(BackupTags.PASSPHRASE).performTextInput(phrase)
        composeRule.onNodeWithTag(BackupTags.PASSPHRASE_CONFIRM).performTextInput(phrase)
        composeRule.onNodeWithTag(BackupTags.SAVE).assertIsEnabled().performClick()
        composeRule.waitUntil(15_000) { target.exists() && target.length() > 0 && nodeExists(BackupTags.RESULT) }
        composeRule.onNodeWithTag(BackupTags.DONE).performClick()

        val text = target.readText()
        assertFalse("no plaintext line password in file", text.contains(fakePass))
        assertFalse("no plaintext auth key in file", text.contains(fakeKey))
        assertFalse("no plaintext host in file", text.contains("flow-host"))

        wipe()
        assertTrue(app.sipAccountRepository.getAccounts().none { it.id == "flow-line" })

        // Restore with the wrong passphrase: refused, nothing changed.
        composeRule.onNodeWithTag(BackupTags.RESTORE_ROW).performClick()
        composeRule.waitUntil(15_000) { nodeExists(BackupTags.RESTORE_PASSPHRASE) }
        composeRule.onNodeWithTag(BackupTags.RESTORE_PASSPHRASE).performTextInput("not the passphrase")
        composeRule.onNodeWithTag(BackupTags.RESTORE_GO).performClick()
        composeRule.waitUntil(15_000) { nodeExists(BackupTags.ERROR) }
        assertTrue(app.sipAccountRepository.getAccounts().none { it.id == "flow-line" })
        assertEquals("", app.sipAccountRepository.getTailscaleAuthKey())
        assertEquals(ThemeMode.LIGHT, app.settingsRepository.current.themeMode)

        // Right passphrase: everything is back. (Replace, not append: the dialog keeps the wrong
        // attempt in the field, as a user would need to select-all or retype it themselves.)
        composeRule.onNodeWithTag(BackupTags.RESTORE_PASSPHRASE).performTextReplacement(phrase)
        composeRule.onNodeWithTag(BackupTags.RESTORE_GO).performClick()
        composeRule.waitUntil(30_000) { nodeExists(BackupTags.RESULT) }
        val line = app.sipAccountRepository.getAccount("flow-line")
        assertEquals(fakePass, line?.password)
        assertEquals("pbx.example.invalid", line?.domain)
        assertEquals(fakeKey, app.sipAccountRepository.getTailscaleAuthKey())
        assertEquals("9025550100", app.sipAccountRepository.getVoipMsDid("flow-line"))
        assertEquals(ring, app.ringSettingsRepository.get(ringKey))
        assertEquals(ThemeMode.DARK, app.settingsRepository.current.themeMode)
        assertEquals("flow-host", app.settingsRepository.current.embeddedTailscaleHostname)
        assertEquals("https://headscale.example.invalid", app.settingsRepository.current.embeddedTailscaleControlUrl)
        composeRule.onNodeWithTag(BackupTags.DONE).performClick()
    }

    @Test
    fun damagedAndNewerFilesGetPlainMessagesAndChangeNothing() {
        show(FakePicker(Uri.fromFile(target)))
        target.writeText("""{"format":"evensteven-settings-backup","version":99,"encrypted":true}""")
        composeRule.onNodeWithTag(BackupTags.RESTORE_ROW).performClick()
        composeRule.waitUntil(15_000) { nodeExists(BackupTags.ERROR) }
        composeRule.onNodeWithTag(BackupTags.ERROR).assertExists()
        composeRule.onNodeWithTag(BackupTags.DONE).performClick()
        assertTrue(app.sipAccountRepository.getAccounts().any { it.id == "flow-line" })
        assertEquals(ThemeMode.DARK, app.settingsRepository.current.themeMode)
    }

    private fun nodeExists(tag: String): Boolean =
        composeRule.onAllNodes(androidx.compose.ui.test.hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()
}
