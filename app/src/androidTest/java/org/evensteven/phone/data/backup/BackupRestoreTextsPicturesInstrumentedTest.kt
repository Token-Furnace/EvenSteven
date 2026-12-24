package org.evensteven.phone.data.backup

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.messaging.ProviderMedia
import org.evensteven.phone.messaging.ProviderMediaStore
import org.evensteven.phone.messaging.VoipMessageThreading
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Issue #987 round trip: seed fake texts and pictures, export with a passphrase, wipe the seeded
 * stores and files, restore, and the texts and pictures come back. FAKE data only; the seeded ids
 * are wiped before and after so the device keeps nothing from this test.
 */
@RunWith(AndroidJUnit4::class)
class BackupRestoreTextsPicturesInstrumentedTest {

    private val app get() = EvenStevenApp.instance
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val phrase = "round-trip-passphrase-987-horse-staple"
    private val lineId = "flow-987-line"
    private val account = "flow-987-line"
    private val remote = "987-peer@pbx.example.invalid"
    private val threadKey = VoipMessageThreading.threadKeyOf(account, remote)
    private val incomingIds = listOf("fixture-987-in-1", "fixture-987-in-2", "fixture-987-in-3")
    private val outgoingId = "fixture-987-out-1"
    private val pictureBytes = byteArrayOf(9, 8, 7)

    private val media get() = ProviderMediaStore(File(app.filesDir, "provider_media"))

    @Before
    fun setUp() {
        incomingIds.forEach { app.voipMessageRepository.deleteMessage(it) }
        app.voipMessageRepository.deleteMessage(outgoingId)
        media.delete(outgoingId)
    }

    @After
    fun tearDown() {
        incomingIds.forEach { app.voipMessageRepository.deleteMessage(it) }
        app.voipMessageRepository.deleteMessage(outgoingId)
        media.delete(outgoingId)
        runCatching { app.sipAccountRepository.deleteAccount(lineId) }
    }

    private fun seed() {
        app.sipAccountRepository.saveAccount(
            SipAccount(id = lineId, displayName = "Round Trip", username = "1000",
                password = "FAKE-line-password-987", domain = "pbx.example.invalid", enabled = false)
        )
        incomingIds.forEachIndexed { n, id ->
            app.voipMessageRepository.recordIncoming(
                accountId = account, remoteAddress = remote, remoteDisplayName = "Round Trip Peer",
                body = "fixture text $n", transport = VoipMessageTransport.SIP_SIMPLE,
                externalId = id, timestampMs = 1_700_000_000_000L + n, isRead = false,
            )
        }
        app.voipMessageRepository.recordOutgoing(
            accountId = account, remoteAddress = remote, remoteDisplayName = "Round Trip Peer",
            body = "fixture outgoing", status = VoipMessageStatus.SENT,
            transport = VoipMessageTransport.VOIP_SMS_GATEWAY, externalId = outgoingId,
            timestampMs = 1_700_000_000_010L,
        )
        media.addOutgoing(outgoingId, account, listOf(ProviderMedia("image/jpeg", pictureBytes)))
    }

    private fun wipe() {
        app.sipAccountRepository.deleteAccount(lineId)
        incomingIds.forEach { app.voipMessageRepository.deleteMessage(it) }
        app.voipMessageRepository.deleteMessage(outgoingId)
        media.delete(outgoingId)
        assertTrue(app.voipMessageRepository.getMessagesForThread(threadKey, Int.MAX_VALUE).isEmpty())
    }

    @Test
    fun roundTripBringsTextsAndPicturesBack() {
        seed()
        val backup = runBlocking { SettingsBackupManager.forApp(app).createBackup(phrase.toCharArray()) }

        wipe()

        val summary = runBlocking { SettingsBackupManager.forApp(app).restore(backup, phrase.toCharArray()) }
        assertFalse(summary.historyFailed)
        assertEquals(4, summary.texts)
        assertEquals(1, summary.pictures)
        assertEquals(4, app.voipMessageRepository.getMessagesForThread(threadKey, Int.MAX_VALUE).size)
        val items = media.items(outgoingId)
        assertEquals(1, items.size)
        assertTrue(items.single().isReady)
        assertEquals("image/jpeg", items.single().contentType)
    }

    @Test
    fun backupWithoutTextsPartRestoresSettingsOnlyGracefully() {
        seed()
        val backup = runBlocking { SettingsBackupManager.forApp(app).createBackup(phrase.toCharArray()) }
        val payload = SettingsBackupCodec.decrypt(backup, phrase.toCharArray())
        payload.remove(SettingsBackupCodec.MESSAGES_FIELD)
        payload.remove(SettingsBackupCodec.PICTURES_FIELD)
        val oldStyle = SettingsBackupCodec.encrypt(payload, phrase.toCharArray())

        wipe()

        val summary = runBlocking { SettingsBackupManager.forApp(app).restore(oldStyle, phrase.toCharArray()) }
        assertNull(summary.texts)
        assertNull(summary.pictures)
        assertFalse(summary.historyFailed)
        assertEquals(lineId, app.sipAccountRepository.getAccount(lineId)?.id)
    }

    @Test
    fun plainBackupLeavesTextsAndPicturesOutByDesign() {
        seed()
        val backup = runBlocking { SettingsBackupManager.forApp(app).createBackup(null) }

        wipe()

        val summary = runBlocking { SettingsBackupManager.forApp(app).restore(backup, null) }
        assertNull(summary.texts)
        assertNull(summary.pictures)
        assertFalse(summary.historyFailed)
        assertTrue(app.voipMessageRepository.getMessagesForThread(threadKey, Int.MAX_VALUE).isEmpty())
        assertTrue(media.items(outgoingId).none { it.isReady })
    }
}