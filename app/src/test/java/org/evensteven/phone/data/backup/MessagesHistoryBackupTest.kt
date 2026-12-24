package org.evensteven.phone.data.backup

import org.evensteven.phone.eventlog.messages.ConversationSeqRow
import org.evensteven.phone.eventlog.messages.VoipMessageRow
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * Issue #987: the texts part of a backup file rides the passphrase-protected payload only.
 * Fake rows and fake seq rows; nothing here touches a real store.
 */
class MessagesHistoryBackupTest {

    @Test
    fun rowsRoundTripThroughEncodeAndDecode() {
        val rows = fakeRows()
        val part = MessagesHistoryBackup.encode(rows, emptyList())

        assertEquals(rows, MessagesHistoryBackup.rows(part))
    }

    @Test
    fun seqsRoundTripInSeqOrder() {
        val seqs = listOf(
            ConversationSeqRow(seq = 30, source = "voip", sourceId = "late"),
            ConversationSeqRow(seq = 5, source = "voip", sourceId = "early"),
        )
        val part = MessagesHistoryBackup.encode(emptyList(), seqs)

        val decoded = MessagesHistoryBackup.seqs(part)
        assertEquals(listOf("early", "late"), decoded.map { it.sourceId })
        assertEquals("voip", decoded.first().source)
    }

    @Test
    fun emptyPartRoundTrips() {
        val part = MessagesHistoryBackup.encode(emptyList(), emptyList())
        assertTrue(MessagesHistoryBackup.rows(part).isEmpty())
        assertTrue(MessagesHistoryBackup.seqs(part).isEmpty())
    }

    @Test
    fun damagedPartIsRefusedByThrowing() {
        val part = JSONObject().put("rows", JSONObject()) // rows must be an array
        try {
            MessagesHistoryBackup.rows(part)
            fail("expected JSONException")
        } catch (_: JSONException) {
        }
        val missing = JSONObject().put("seqs", org.json.JSONArray())
        try {
            MessagesHistoryBackup.rows(missing)
            fail("expected JSONException")
        } catch (_: JSONException) {
        }
    }

    @Test
    fun plainFileWithMessagesPartIsRefusedOnWriteAndOnRead() {
        val payload = JSONObject().put(SettingsBackupCodec.MESSAGES_FIELD, MessagesHistoryBackup.encode(fakeRows(), emptyList()))
        try {
            SettingsBackupCodec.plain(payload)
            fail("plain() must refuse a payload carrying texts")
        } catch (_: IllegalArgumentException) {
        }
        val tampered = JSONObject()
            .put("format", SettingsBackupCodec.FORMAT)
            .put("version", SettingsBackupCodec.VERSION)
            .put("encrypted", false)
            .put("payload", payload)
            .toString().toByteArray(StandardCharsets.UTF_8)
        try {
            SettingsBackupCodec.decrypt(tampered, null)
            fail("a tampered plain file carrying texts must be refused")
        } catch (e: BackupException) {
            assertEquals(BackupFailure.DAMAGED, e.failure)
        }
    }

    @Test
    fun encryptedBackupCarriesTextsAndPicturesPartsWithoutNamingThemInTheClear() {
        val payload = JSONObject()
            .put("host", "sip.example.invalid")
            .put(SettingsBackupCodec.MESSAGES_FIELD, MessagesHistoryBackup.encode(fakeRows(), emptyList()))
            .put(SettingsBackupCodec.PICTURES_FIELD, JSONObject().put("ab", JSONObject()
                .put("index", Base64.getEncoder().encodeToString("{}".toByteArray()))
                .put("files", JSONObject())))
        val pass = "correct-passphrase-987"
        val file = SettingsBackupCodec.encrypt(payload, pass.toCharArray())

        val text = String(file, StandardCharsets.UTF_8)
        assertFalse("envelope must not name the texts part", text.contains(SettingsBackupCodec.MESSAGES_FIELD))
        assertFalse("envelope must not name the pictures part", text.contains(SettingsBackupCodec.PICTURES_FIELD))
        assertFalse("envelope must not leak a fake body", text.contains("fixture-body-987"))

        val restored = SettingsBackupCodec.decrypt(file, pass.toCharArray())
        assertEquals(
            MessagesHistoryBackup.rows(payload.getJSONObject(SettingsBackupCodec.MESSAGES_FIELD)),
            MessagesHistoryBackup.rows(restored.getJSONObject(SettingsBackupCodec.MESSAGES_FIELD)),
        )
        assertEquals(
            0,
            restored.getJSONObject(SettingsBackupCodec.PICTURES_FIELD).getJSONObject("ab").getJSONObject("files").length(),
        )
    }

    @Test
    fun newerEnvelopeVersionIsRefused() {
        val payload = JSONObject().put("host", "sip.example.invalid")
        val file = SettingsBackupCodec.encrypt(payload, "passphrase-987654".toCharArray())
        val envelope = JSONObject(String(file, StandardCharsets.UTF_8))
        envelope.put("version", SettingsBackupCodec.VERSION + 1)
        try {
            SettingsBackupCodec.decrypt(envelope.toString().toByteArray(StandardCharsets.UTF_8), "passphrase-987654".toCharArray())
            fail("a newer envelope version must be refused")
        } catch (e: BackupException) {
            assertEquals(BackupFailure.NEWER_VERSION, e.failure)
        }
    }

    @Test
    fun announcedValuesAreValidatedWithThePart() {
        val row = fakeRows().first()
        val ok = JSONObject()
            .put("rows", org.json.JSONArray().put(JSONObject().put("id", row.id).put("announced", 1)))
            .put("seqs", org.json.JSONArray())
        assertEquals(mapOf(row.id to 1), MessagesHistoryBackup.backupAnnounced(ok))
        val zero = JSONObject()
            .put("rows", org.json.JSONArray().put(JSONObject().put("id", row.id).put("announced", 0)))
            .put("seqs", org.json.JSONArray())
        assertEquals(mapOf(row.id to 0), MessagesHistoryBackup.backupAnnounced(zero))
        for (bad in listOf<Any>("x", 5, -1, true)) {
            val part = JSONObject()
                .put("rows", org.json.JSONArray().put(JSONObject().put("id", row.id).put("announced", bad)))
                .put("seqs", org.json.JSONArray())
            try {
                MessagesHistoryBackup.backupAnnounced(part)
                fail("announced=$bad must be refused")
            } catch (_: JSONException) {
            }
        }
        val absent = JSONObject()
            .put("rows", org.json.JSONArray().put(JSONObject().put("id", row.id)))
            .put("seqs", org.json.JSONArray())
        assertTrue(MessagesHistoryBackup.backupAnnounced(absent).isEmpty())
    }

    private fun fakeRows(): List<VoipMessageRow> = listOf(
        VoipMessageRow(
            id = "fixture-987-one", threadKey = "thread-987", accountId = "acc-987",
            remoteAddress = "fixture@pbx.example.invalid", remoteDisplayName = "Fixture Peer",
            body = "fixture-body-987", direction = "INCOMING", status = "RECEIVED",
            transport = "SIP_SIMPLE", timestampMs = 1_700_000_000_000L, isRead = 0,
            errorDetail = "", sendAttemptStarted = 0, copyId = null,
        ),
        VoipMessageRow(
            id = "fixture-987-two", threadKey = "thread-987", accountId = "acc-987",
            remoteAddress = "fixture@pbx.example.invalid", remoteDisplayName = "Fixture Peer",
            body = "fixture reply 987", direction = "OUTGOING", status = "SENT",
            transport = "VOIP_SMS_GATEWAY", timestampMs = 1_700_000_000_001L, isRead = 1,
            errorDetail = "", sendAttemptStarted = 0, copyId = VoipMessageRow.COPY_EXPECTED,
        ),
    )
}