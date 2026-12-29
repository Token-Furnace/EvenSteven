package org.evensteven.phone.data.backup

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.data.TextsChoice
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.ThemeMode
import org.evensteven.phone.ui.ring.AccountRingSettings
import org.evensteven.phone.ui.ring.RingAccountKeys
import org.evensteven.phone.ui.ring.RingTone
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Issue #1518: the backup popup lets the user pick WHAT goes in the backup. Every subset file
 * restores: only the chosen parts come back, and what the file does not carry is left alone.
 * FAKE data only; every seeded id is wiped before and after.
 */
@RunWith(AndroidJUnit4::class)
class BackupRestoreSubsetsInstrumentedTest {

    private val app get() = EvenStevenApp.instance
    private val phrase = "subset-round-trip-1518-staple"
    private val lineId = "subset-1518-line"
    private val fakePass = "FAKE-subset-password-1518"
    private val ringKey = RingAccountKeys.sip(lineId)
    private val ring = AccountRingSettings(tone = RingTone.Preinstalled("content://media/internal/audio/media/7"), vibrate = true)

    @Before
    fun setUp() {
        wipe()
    }

    @After
    fun tearDown() {
        wipe()
    }

    private fun seed() {
        app.sipAccountRepository.saveAccount(
            SipAccount(id = lineId, displayName = "Subset", username = "1000",
                password = fakePass, domain = "pbx.example.invalid", enabled = false)
        )
        app.settingsRepository.setThemeMode(ThemeMode.DARK)
        app.ringSettingsRepository.set(ringKey, ring)
    }

    private fun wipe() {
        runCatching { app.sipAccountRepository.deleteAccount(lineId) }
        app.settingsRepository.setThemeMode(ThemeMode.LIGHT)
        app.ringSettingsRepository.reset(ringKey)
    }

    private fun payloadOf(file: ByteArray): JSONObject =
        SettingsBackupCodec.decrypt(file, phrase.toCharArray())

    private fun subset(settings: Boolean = false, accounts: Boolean = false, secrets: Boolean = false,
                       texts: Boolean = false, pictures: Boolean = false, ring: Boolean = false,
                       spamLists: Boolean = false, simNames: Boolean = false,
                       tailscaleSignIn: Boolean = false) = BackupSelection(
        settings = settings, accounts = accounts, secrets = secrets, texts = texts, pictures = pictures,
        ring = ring, spamLists = spamLists, simNames = simNames, tailscaleSignIn = tailscaleSignIn,
    )

    @Test
    fun fullDefaultSelectionStillCarriesEveryPart() {
        seed()
        val file = runBlocking { SettingsBackupManager.forApp(app).createBackup(phrase.toCharArray()) }
        val payload = payloadOf(file)
        assertTrue(payload.has("prefs"))
        assertTrue(payload.has("sip"))
        assertTrue(payload.has("ring"))
        assertTrue(payload.has("spamLists"))
        assertTrue(payload.has("simNames"))
        assertFalse(payload.has(SettingsBackupCodec.NODE_STATE_FIELD)) // no sign-in on the test device
    }

    @Test
    fun settingsOnlySubsetRestoresSettingsAndLeavesLines() {
        seed()
        val file = runBlocking {
            SettingsBackupManager.forApp(app).createBackup(phrase.toCharArray(), subset(settings = true))
        }
        val payload = payloadOf(file)
        assertTrue(payload.has("prefs"))
        assertFalse(payload.has("sip"))
        assertFalse(payload.has("ring"))
        wipe()
        val summary = runBlocking { SettingsBackupManager.forApp(app).restore(file, phrase.toCharArray()) }
        assertEquals(ThemeMode.DARK, app.settingsRepository.current.themeMode)
        assertNull(summary.lines)
        assertTrue(app.sipAccountRepository.getAccounts().none { it.id == lineId })
    }

    @Test
    fun accountsOnlySubsetRestoresLinesWithSecrets() {
        seed()
        val file = runBlocking {
            SettingsBackupManager.forApp(app).createBackup(phrase.toCharArray(), subset(accounts = true, secrets = true))
        }
        wipe()
        val summary = runBlocking { SettingsBackupManager.forApp(app).restore(file, phrase.toCharArray()) }
        val line = app.sipAccountRepository.getAccount(lineId)
        assertEquals(fakePass, line?.password)
        assertEquals(1, summary.lines)
        assertEquals(ThemeMode.LIGHT, app.settingsRepository.current.themeMode)
    }

    @Test
    fun secretsWithoutLinesAreLeftOutOfTheFile() {
        seed()
        val file = runBlocking {
            SettingsBackupManager.forApp(app).createBackup(phrase.toCharArray(), subset(secrets = true))
        }
        val payload = payloadOf(file)
        assertFalse(payload.has("sip"))
        wipe()
        val summary = runBlocking { SettingsBackupManager.forApp(app).restore(file, phrase.toCharArray()) }
        assertNull(summary.lines)
        assertTrue(app.sipAccountRepository.getAccounts().none { it.id == lineId })
    }

    @Test
    fun ringOnlySubsetRestoresRingSettings() {
        seed()
        val file = runBlocking {
            SettingsBackupManager.forApp(app).createBackup(phrase.toCharArray(), subset(ring = true))
        }
        wipe()
        runBlocking { SettingsBackupManager.forApp(app).restore(file, phrase.toCharArray()) }
        assertEquals(ring, app.ringSettingsRepository.get(ringKey))
    }

    @Test
    fun everythingUncheckedStillRestoresWithoutCrash() {
        seed()
        val file = runBlocking {
            SettingsBackupManager.forApp(app).createBackup(phrase.toCharArray(), subset())
        }
        val payload = payloadOf(file)
        assertFalse(payload.has("prefs"))
        assertFalse(payload.has("sip"))
        assertFalse(payload.has("ring"))
        assertFalse(payload.has("spamLists"))
        assertFalse(payload.has("simNames"))
        wipe()
        val summary = runBlocking { SettingsBackupManager.forApp(app).restore(file, phrase.toCharArray()) }
        assertNull(summary.lines)
        assertNull(summary.preferences)
        assertNull(summary.textsShown)
    }

    @Test
    fun restoreSelectionSettingsOnlyLeavesLinesUntouched() {
        seed()
        val file = runBlocking { SettingsBackupManager.forApp(app).createBackup(phrase.toCharArray()) }
        wipe()
        val summary = runBlocking {
            SettingsBackupManager.forApp(app).restore(file, phrase.toCharArray(), subset(settings = true))
        }
        assertEquals(ThemeMode.DARK, app.settingsRepository.current.themeMode)
        assertNull(summary.lines)
        assertTrue(app.sipAccountRepository.getAccounts().none { it.id == lineId })
    }

    @Test
    fun restoreSelectionNothingChosenLeavesPhoneUntouched() {
        seed()
        val file = runBlocking { SettingsBackupManager.forApp(app).createBackup(phrase.toCharArray()) }
        app.settingsRepository.setThemeMode(ThemeMode.LIGHT)
        val before = app.sipAccountRepository.getAccount(lineId)?.password
        val summary = runBlocking {
            SettingsBackupManager.forApp(app).restore(file, phrase.toCharArray(), subset())
        }
        assertEquals(before, app.sipAccountRepository.getAccount(lineId)?.password)
        assertEquals(ThemeMode.LIGHT, app.settingsRepository.current.themeMode) // untouched, not restored-over
        assertNull(summary.lines)
        assertNull(summary.preferences)
    }

    @Test
    fun restoreSelectionSecretsUnpickedKeepsPhonePasswords() {
        seed()
        val file = runBlocking { SettingsBackupManager.forApp(app).createBackup(phrase.toCharArray()) }
        // Distinguishable negative control: change the local password AFTER the file was made,
        // so an incorrectly restored credential (the file's fakePass) would overwrite it.
        val changed = "CHANGED-local-1518-pass"
        app.sipAccountRepository.saveAccount(app.sipAccountRepository.getAccount(lineId)!!.copy(password = changed))
        val summary = runBlocking {
            SettingsBackupManager.forApp(app).restore(file, phrase.toCharArray(), subset(accounts = true))
        }
        assertEquals(changed, app.sipAccountRepository.getAccount(lineId)?.password)
        assertFalse(summary.credentialsIncluded)
        assertFalse(summary.tailscaleSignIn)
        assertNull(summary.textsShown)
    }

    @Test
    fun restoreSelectionSecretsPickedOverwritesChangedLocalPassword() {
        seed()
        val file = runBlocking { SettingsBackupManager.forApp(app).createBackup(phrase.toCharArray()) }
        val changed = "CHANGED-local-1518-pass"
        app.sipAccountRepository.saveAccount(app.sipAccountRepository.getAccount(lineId)!!.copy(password = changed))
        val summary = runBlocking {
            SettingsBackupManager.forApp(app).restore(file, phrase.toCharArray(), subset(accounts = true, secrets = true))
        }
        assertEquals(fakePass, app.sipAccountRepository.getAccount(lineId)?.password)
        assertTrue(summary.credentialsIncluded)
    }

    @Test
    fun restoreSelectionSecretsWithoutLinesLeavesPhoneUntouched() {
        seed()
        val file = runBlocking { SettingsBackupManager.forApp(app).createBackup(phrase.toCharArray()) }
        val changed = "CHANGED-local-1518-pass"
        app.sipAccountRepository.saveAccount(app.sipAccountRepository.getAccount(lineId)!!.copy(password = changed))
        val summary = runBlocking {
            SettingsBackupManager.forApp(app).restore(file, phrase.toCharArray(), subset(secrets = true))
        }
        assertEquals(changed, app.sipAccountRepository.getAccount(lineId)?.password)
        assertNull(summary.lines)
        assertFalse(summary.credentialsIncluded)
        assertFalse(summary.tailscaleSignIn)
    }

    @Test
    fun restoreSettingsOffSpamTextsOnLeavesTextsChoiceUntouched() {
        seed()
        app.settingsRepository.setAllLineDefaultTextsChoice(TextsChoice.WARN)
        val file = runBlocking { SettingsBackupManager.forApp(app).createBackup(phrase.toCharArray()) }
        app.settingsRepository.setAllLineDefaultTextsChoice(TextsChoice.OFF)
        val summary = runBlocking {
            SettingsBackupManager.forApp(app).restore(file, phrase.toCharArray(), subset(spamLists = true, texts = true))
        }
        assertEquals(TextsChoice.OFF, app.settingsRepository.allLineDefaultTextsChoice())
        assertNull(summary.preferences)
    }

    @Test
    fun oldBackupMadeBeforeThisChangeStillRestores() {
        seed()
        val made = runBlocking { SettingsBackupManager.forApp(app).createBackup(phrase.toCharArray()) }
        val payload = SettingsBackupCodec.decrypt(made, phrase.toCharArray())
        payload.remove("ring")
        payload.remove("spamLists")
        val oldStyle = SettingsBackupCodec.encrypt(payload, phrase.toCharArray())
        wipe()
        val summary = runBlocking { SettingsBackupManager.forApp(app).restore(oldStyle, phrase.toCharArray()) }
        assertEquals(1, summary.lines)
        assertEquals(fakePass, app.sipAccountRepository.getAccount(lineId)?.password)
        assertEquals(ThemeMode.DARK, app.settingsRepository.current.themeMode)
    }

    @Test
    fun plainBackupStillLeavesProtectedPartsOut() {
        seed()
        val file = runBlocking {
            SettingsBackupManager.forApp(app).createBackup(null, subset(texts = true, pictures = true))
        }
        val payload = payloadOf(file)
        assertFalse(payload.has(SettingsBackupCodec.MESSAGES_FIELD))
        assertFalse(payload.has(SettingsBackupCodec.PICTURES_FIELD))
        assertFalse(payload.has("simNames"))
    }
}
