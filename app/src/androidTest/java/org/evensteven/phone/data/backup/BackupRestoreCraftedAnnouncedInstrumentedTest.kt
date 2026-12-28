package org.evensteven.phone.data.backup

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.model.ThemeMode
import org.evensteven.phone.model.VoipMessageTransport
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.charset.StandardCharsets

/**
 * Issue #987 repair R2: a crafted `announced` value in the texts part must fail the whole restore
 * DAMAGED before any write — settings included — because the part is validated before anything is
 * applied. FAKE ids only; the seeded id and setting are restored afterwards.
 */
@RunWith(AndroidJUnit4::class)
class BackupRestoreCraftedAnnouncedInstrumentedTest {

    private val app get() = EvenStevenApp.instance
    private val phrase = "crafted-passphrase-987-horse"
    private val id = "fixture-987-crafted-1"
    private val account = "crafted-987-line"

    @Before
    fun setUp() {
        app.voipMessageRepository.deleteMessage(id)
    }

    @After
    fun tearDown() {
        app.voipMessageRepository.deleteMessage(id)
        runCatching { app.settingsRepository.setThemeMode(ThemeMode.LIGHT) }
    }

    private fun craftedBackup(announced: Any): ByteArray {
        val made = runBlocking { SettingsBackupManager.forApp(app).createBackup(phrase.toCharArray()) }
        val payload = SettingsBackupCodec.decrypt(made, phrase.toCharArray())
        val messages = payload.getJSONObject(SettingsBackupCodec.MESSAGES_FIELD)
        val rows = messages.getJSONArray("rows")
        rows.getJSONObject(0).put("announced", announced)
        return SettingsBackupCodec.encrypt(payload, phrase.toCharArray())
    }

    @Test
    fun craftedAnnouncedRefusesWholeRestoreBeforeAnyWrite() {
        app.settingsRepository.setThemeMode(ThemeMode.DARK)
        app.voipMessageRepository.recordIncoming(
            accountId = account, remoteAddress = "crafted@pbx.example.invalid",
            remoteDisplayName = "Crafted Peer", body = "fixture crafted", transport = VoipMessageTransport.SIP_SIMPLE,
            externalId = id, timestampMs = 1_700_000_000_000L, isRead = false,
        )
        val backup = craftedBackup("x")

        // The settings moved on after the backup was made; a refused restore must not touch them.
        app.settingsRepository.setThemeMode(ThemeMode.LIGHT)
        try {
            runBlocking { SettingsBackupManager.forApp(app).restore(backup, phrase.toCharArray()) }
            throw AssertionError("crafted announced must refuse the restore")
        } catch (e: BackupException) {
            assertEquals(BackupFailure.DAMAGED, e.failure)
        }
        assertEquals("settings must be untouched", ThemeMode.LIGHT, app.settingsRepository.current.themeMode)
        assertEquals("fixture crafted", app.voipMessageRepository.getMessage(id)?.body)
        assertFalse(app.voipMessageRepository.isSendAttemptStarted(id))
    }
}