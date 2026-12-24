package org.evensteven.phone.data.backup

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.eventlog.KeyLoad
import org.evensteven.phone.eventlog.messages.VoipMessageRow
import org.evensteven.phone.eventlog.messages.VoipMessagesDatabase
import org.evensteven.phone.eventlog.messages.VoipMessagesKeyManager
import org.evensteven.phone.model.VoipMessageTransport
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Issue #987 repair D2/D4: restoring an older backup over live rows must keep the marks that are
 * not part of a message (send-attempt fail-closed mark, copy pairing), exactly like the repo's own
 * same-id redelivery policy in insertOrReplace. FAKE ids only; the seeded id is wiped after.
 */
@RunWith(AndroidJUnit4::class)
class BackupRestoreMarksInstrumentedTest {

    private val app get() = EvenStevenApp.instance
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val phrase = "marks-passphrase-987-horse-staple"
    private val id = "fixture-987-marks-1"
    private val account = "marks-987-line"

    @Before
    fun setUp() {
        app.voipMessageRepository.deleteMessage(id)
    }

    @After
    fun tearDown() {
        app.voipMessageRepository.deleteMessage(id)
    }

    private fun readRow(): VoipMessageRow? {
        val keyManager = VoipMessagesKeyManager(ctx)
        val loaded = keyManager.load()
        check(loaded is KeyLoad.Ready) { "message store must be ready" }
        val db = VoipMessagesDatabase.open(ctx, loaded.passphrase)
        try {
            return db.voipMessageDao().byId(id)
        } finally {
            db.close()
        }
    }

    @Test
    fun restoreKeepsLiveSendAttemptMarkAndCopyPairing() {
        app.voipMessageRepository.recordIncoming(
            accountId = account, remoteAddress = "marks@pbx.example.invalid",
            remoteDisplayName = "Marks Peer", body = "fixture marks", transport = VoipMessageTransport.SIP_SIMPLE,
            externalId = id, timestampMs = 1_700_000_000_000L, isRead = false,
        )
        val backup = runBlocking { SettingsBackupManager.forApp(app).createBackup(phrase.toCharArray()) }

        // Live marks after the backup was taken: fail-closed send attempt + expected SIP copy.
        app.voipMessageRepository.markSendAttemptStarted(id, retriesNoAnswer = true)
        app.voipMessageRepository.expectSipCopy(id)
        assertTrue(app.voipMessageRepository.isSendAttemptStarted(id))

        runBlocking { SettingsBackupManager.forApp(app).restore(backup, phrase.toCharArray()) }

        val row = readRow()
        assertEquals(2, row?.sendAttemptStarted)
        assertEquals(VoipMessageRow.COPY_EXPECTED, row?.copyId)
        assertTrue(app.voipMessageRepository.isSendAttemptStarted(id))
    }
}