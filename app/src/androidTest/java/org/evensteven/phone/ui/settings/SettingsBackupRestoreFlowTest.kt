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
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.core.app.ActivityOptionsCompat
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.evensteven.phone.appseam.AppSeamBackup
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.R
import org.evensteven.phone.data.backup.SettingsBackupCodec
import org.evensteven.phone.data.backup.SettingsBackupManager
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.ThemeMode
import org.evensteven.phone.ui.ring.AccountRingSettings
import org.evensteven.phone.ui.ring.RingAccountKeys
import org.evensteven.phone.ui.ring.RingTone
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.Base64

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
            }) { MaterialTheme { SettingsBackupSection(backupSeam = AppSeamBackup) } }
        }
    }

    @Test
    fun backupSaveIsDisabledUntilPassphrasesMatch() {
        show(FakePicker(Uri.fromFile(target)))
        composeRule.onNodeWithTag(BackupTags.BACKUP_ROW).performClick()
        composeRule.waitUntil(5_000) { nodeExists(BackupTags.CONTENTS_NEXT) }
        composeRule.onNodeWithTag(BackupTags.CONTENTS_NEXT).performClick()
        composeRule.onNodeWithTag(BackupTags.SAVE).assertIsNotEnabled()
        composeRule.onNodeWithTag(BackupTags.PASSPHRASE).performTextInput(phrase)
        composeRule.onNodeWithTag(BackupTags.PASSPHRASE_CONFIRM).performTextInput("something else entirely")
        composeRule.onNodeWithTag(BackupTags.SAVE).assertIsNotEnabled()
        assertFalse(target.exists())
    }

    @Test
    fun unsupportedFavouritesAndCallHistoryCannotBeSelected() {
        show(FakePicker(Uri.fromFile(target)))
        composeRule.onNodeWithTag(BackupTags.BACKUP_ROW).performClick()
        composeRule.waitUntil(5_000) { nodeExists(BackupTags.CONTENTS_FAVOURITES) }
        composeRule.onNodeWithTag(BackupTags.CONTENTS_FAVOURITES).assertIsNotEnabled()
        composeRule.onNodeWithTag(BackupTags.CONTENTS_CALL_HISTORY).assertIsNotEnabled()
        composeRule.onNodeWithTag(BackupTags.CANCEL).performClick()

        target.writeBytes(SettingsBackupCodec.plain(
            JSONObject().put("favourites", org.json.JSONArray()).put("callHistory", org.json.JSONArray()),
        ))
        composeRule.onNodeWithTag(BackupTags.RESTORE_ROW).performClick()
        composeRule.waitUntil(10_000) { nodeExists(BackupTags.RESTORE_CONTENTS_FAVOURITES) }
        composeRule.onNodeWithTag(BackupTags.RESTORE_CONTENTS_FAVOURITES).assertIsNotEnabled()
        composeRule.onNodeWithTag(BackupTags.RESTORE_CONTENTS_CALL_HISTORY).assertIsNotEnabled()
        composeRule.onNodeWithTag(BackupTags.CANCEL).performClick()
    }

    @Test
    fun fullCycle() {
        show(FakePicker(Uri.fromFile(target)))
        composeRule.onNodeWithTag(BackupTags.BACKUP_ROW).performClick()
        composeRule.waitUntil(5_000) { nodeExists(BackupTags.CONTENTS_NEXT) }
        composeRule.onNodeWithTag(BackupTags.CONTENTS_NEXT).performClick()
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
        // A test device that is really signed in to Built-in Tailscale gets the clash warning first.
        composeRule.waitUntil(30_000) { nodeExists(BackupTags.RESULT) || nodeExists(BackupTags.RESTORE_ANYWAY) || nodeExists(BackupTags.RESTORE_CONTENTS_GO) }
        if (nodeExists(BackupTags.RESTORE_ANYWAY)) composeRule.onNodeWithTag(BackupTags.RESTORE_ANYWAY).performClick()
        composeRule.waitUntil(15_000) { nodeExists(BackupTags.RESULT) || nodeExists(BackupTags.RESTORE_CONTENTS_GO) }
        if (nodeExists(BackupTags.RESTORE_CONTENTS_GO)) composeRule.onNodeWithTag(BackupTags.RESTORE_CONTENTS_GO).performClick()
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
    fun protectedFileWithoutNodeStateRestoresWithoutExtraDialog() {
        writeProtectedBackup(nodeState = null)
        wipe()
        openProtectedBackup()
        composeRule.waitUntil(30_000) { nodeExists(BackupTags.RESULT) || nodeExists(BackupTags.RESTORE_ANYWAY) }
        assertFalse("no clash warning without a node state", nodeExists(BackupTags.RESTORE_ANYWAY))
        assertEquals(fakePass, app.sipAccountRepository.getAccount("flow-line")?.password)
        composeRule.onNodeWithTag(BackupTags.DONE).performClick()
    }

    /** Stops at the warning on purpose: going on would replace the test device's own Tailscale sign-in. */
    @Test
    fun protectedFileWithNodeStateWarnsFirstAndCancelChangesNothing() {
        writeProtectedBackup(nodeState = fakeNodeState())
        wipe()
        openProtectedBackup()
        composeRule.waitUntil(30_000) { nodeExists(BackupTags.RESULT) || nodeExists(BackupTags.RESTORE_ANYWAY) }
        composeRule.onNodeWithTag(BackupTags.RESTORE_ANYWAY).assertIsEnabled()
        assertFalse("nothing restored before the answer", nodeExists(BackupTags.RESULT))
        composeRule.onNodeWithText(ctx.getString(R.string.backup_cancel)).performClick()
        composeRule.waitUntil(5_000) { !nodeExists(BackupTags.RESTORE_ANYWAY) }
        assertFalse(nodeExists(BackupTags.RESULT))
        assertTrue(app.sipAccountRepository.getAccounts().none { it.id == "flow-line" })
        assertEquals("", app.sipAccountRepository.getTailscaleAuthKey())
        assertEquals(ThemeMode.LIGHT, app.settingsRepository.current.themeMode)
    }

    /** A real backup of the seeded app, with the node state replaced by [nodeState] or taken out. */
    private fun writeProtectedBackup(nodeState: ByteArray?) {
        val made = runBlocking { SettingsBackupManager.forApp(app).createBackup(phrase.toCharArray()) }
        val payload = SettingsBackupCodec.decrypt(made, phrase.toCharArray())
        payload.remove(SettingsBackupCodec.NODE_STATE_FIELD)
        nodeState?.let { payload.put(SettingsBackupCodec.NODE_STATE_FIELD, b64(it)) }
        target.writeBytes(SettingsBackupCodec.encrypt(payload, phrase.toCharArray()))
    }

    private fun openProtectedBackup() {
        show(FakePicker(Uri.fromFile(target)))
        composeRule.onNodeWithTag(BackupTags.RESTORE_ROW).performClick()
        composeRule.waitUntil(15_000) { nodeExists(BackupTags.RESTORE_PASSPHRASE) }
        composeRule.onNodeWithTag(BackupTags.RESTORE_PASSPHRASE).performTextInput(phrase)
        composeRule.onNodeWithTag(BackupTags.RESTORE_GO).performClick()
        composeRule.waitUntil(15_000) { nodeExists(BackupTags.RESTORE_CONTENTS_GO) || nodeExists(BackupTags.RESTORE_ANYWAY) }
        if (nodeExists(BackupTags.RESTORE_CONTENTS_GO)) composeRule.onNodeWithTag(BackupTags.RESTORE_CONTENTS_GO).performClick()
    }

    /** Signed-in node state in the real file format, with invented keys. */
    private fun fakeNodeState(): ByteArray {
        val prefs = JSONObject()
            .put("LoggedOut", false)
            .put("Config", JSONObject().put("NodeID", "nFAKE123456789").put("PrivateNodeKey", "privkey:" + "4e5f6a7b".repeat(8)))
        return JSONObject()
            .put("_machinekey", b64(("privkey:" + "0a1b2c3d".repeat(8)).toByteArray()))
            .put("_current-profile", b64("profile-0123".toByteArray()))
            .put("_profiles", b64("{}".toByteArray()))
            .put("profile-0123", b64(prefs.toString().toByteArray()))
            .toString().toByteArray()
    }

    private fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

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
