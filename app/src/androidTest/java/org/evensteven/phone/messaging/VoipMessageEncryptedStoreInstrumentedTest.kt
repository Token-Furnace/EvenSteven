package org.evensteven.phone.messaging

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.data.MergedSeqKey
import org.evensteven.phone.eventlog.messages.VoipMessagesDatabase
import org.evensteven.phone.eventlog.messages.VoipMessagesKeyManager
import org.evensteven.phone.model.VoipMessageStatus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * #851 Store B instrumented proofs for the encrypted VoIP message store.
 *
 * OWED RUN: this lane has no device or emulator, so the class is written and
 * compiled but not executed here. Everything that can be tested on the host
 * JVM is covered by plain unit tests; this covers what needs a real Android
 * runtime (SQLCipher native library + Android Keystore).
 *
 * Isolation: the repository is bound to a redirected [ContextWrapper]
 * (noBackupFilesDir / filesDir / database dir), so no test touches the real
 * message database. The Keystore-wrapped key preference is saved before each
 * test and restored afterwards; the Keystore alias itself is never deleted.
 * All message bodies and numbers are made-up fixtures.
 */
@RunWith(AndroidJUnit4::class)
class VoipMessageEncryptedStoreInstrumentedTest {

    private lateinit var base: Context
    private lateinit var context: RedirectedContext
    private lateinit var root: File
    private lateinit var prefs: SharedPreferences
    private var savedWrappedKey: String? = null
    private var savedQuarantineMarker: Boolean = false
    private val opened = mutableListOf<VoipMessageRepository>()

    @Before
    fun setUp() {
        base = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        root = File(base.cacheDir, "voip-encrypted-${System.nanoTime()}").apply { mkdirs() }
        context = RedirectedContext(base, root)
        prefs = base.getSharedPreferences(VoipMessagesKeyManager.PREFS_NAME, Context.MODE_PRIVATE)
        savedWrappedKey = prefs.getString(VoipMessagesKeyManager.PREF_WRAPPED_KEY, null)
        savedQuarantineMarker = prefs.getBoolean(VoipMessagesKeyManager.PREF_QUARANTINED, false)
    }

    @After
    fun tearDown() {
        opened.forEach { runCatching { it.close() } }
        opened.clear()
        prefs.edit().apply {
            if (savedWrappedKey == null) remove(VoipMessagesKeyManager.PREF_WRAPPED_KEY)
            else putString(VoipMessagesKeyManager.PREF_WRAPPED_KEY, savedWrappedKey)
            if (savedQuarantineMarker) putBoolean(VoipMessagesKeyManager.PREF_QUARANTINED, true)
            else remove(VoipMessagesKeyManager.PREF_QUARANTINED)
        }.commit()
        root.deleteRecursively()
    }

    private fun repository(): VoipMessageRepository =
        VoipMessageRepository(context).also { opened.add(it) }

    private fun databaseFile(): File = VoipMessagesDatabase.databaseFile(context)

    private fun readAllStoreBytes(): ByteArray {
        val dir = databaseFile().parentFile!!
        return dir.listFiles().orEmpty().filter { it.isFile }.map { it.readBytes() }
            .fold(ByteArray(0)) { acc, bytes -> acc + bytes }
    }

    private fun containsAscii(haystack: ByteArray, needle: String): Boolean {
        val n = needle.toByteArray(Charsets.UTF_8)
        if (n.isEmpty() || haystack.size < n.size) return false
        outer@ for (i in 0..haystack.size - n.size) {
            for (j in n.indices) if (haystack[i + j] != n[j]) continue@outer
            return true
        }
        return false
    }

    @Test
    fun messagesAreEncryptedAtRestAndSurviveReopen() {
        val body = "fixture body hello encrypted"
        val address = "fixture-address-100@pbx.example"
        val first = repository()
        val incoming = first.recordIncoming(
            accountId = "acc-fixture",
            remoteAddress = address,
            remoteDisplayName = "Fixture Peer",
            body = body,
            externalId = "fixture-in-1",
            timestampMs = 1_700_000_000_000,
        )
        val outgoing = first.recordOutgoing(
            accountId = "acc-fixture",
            remoteAddress = address,
            remoteDisplayName = "Fixture Peer",
            body = "fixture reply",
            externalId = "fixture-out-1",
            timestampMs = 1_700_000_000_100,
        )
        first.updateStatus(outgoing.id, VoipMessageStatus.SENT)
        first.close()

        val raw = readAllStoreBytes()
        assertTrue("encrypted store file must exist", databaseFile().isFile)
        assertFalse(
            "SQLCipher must hide the SQLite header",
            raw.copyOf(16).contentEquals("SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)),
        )
        assertFalse("message body must not appear in plaintext", containsAscii(raw, body))
        assertFalse("remote address must not appear in plaintext", containsAscii(raw, address))

        val second = repository()
        assertEquals(2, second.conversations.value.size)
        val thread = second.getMessagesForThread(incoming.threadKey)
        assertEquals(listOf("fixture-in-1", "fixture-out-1"), thread.map { it.id })
        assertEquals(body, thread.first().body)
        assertEquals(VoipMessageStatus.SENT, thread.last().status)
    }

    @Test
    fun missingWrappedKeyQuarantinesInsteadOfSilentlyResetting() {
        val first = repository()
        first.recordIncoming(
            accountId = "acc-fixture",
            remoteAddress = "100@pbx.example",
            remoteDisplayName = "Peer",
            body = "fixture body",
            externalId = "fixture-in-1",
        )
        first.close()
        assertTrue("database must exist before the key loss", databaseFile().isFile)

        // Simulate key loss: the wrapped blob is gone while data exists.
        prefs.edit().remove(VoipMessagesKeyManager.PREF_WRAPPED_KEY).commit()
        val second = repository()
        assertEquals(VoipMessageStoreState.QUARANTINED, second.storeState.value)
        assertTrue("reads must be empty", second.getMessagesForThread("anything").isEmpty())
        assertTrue("conversation list must be empty", second.conversations.value.isEmpty())
        assertFalse("the database must be set aside, not deleted", databaseFile().exists())
        assertTrue(
            "set-aside copies must be kept",
            databaseFile().parentFile!!.listFiles().orEmpty().any { it.name.contains(".quarantine-") },
        )
        // A write is refused: it returns the constructed message but stores nothing.
        second.recordIncoming(
            accountId = "acc-fixture",
            remoteAddress = "100@pbx.example",
            remoteDisplayName = "Peer",
            body = "fixture refused",
            externalId = "fixture-in-2",
        )
        assertTrue(second.conversations.value.isEmpty())

        // A restart must not reinterpret the (still present) key as a fresh start.
        second.close()
        val third = repository()
        assertEquals(VoipMessageStoreState.QUARANTINED, third.storeState.value)
        assertFalse("no fresh empty database may be created", databaseFile().exists())
    }

    @Test
    fun legacyPlaintextStoreIsDeletedNotImported() {
        val legacy = context.getDatabasePath("evensteven_voip_messages.db")
        legacy.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(legacy, null).use { db ->
            db.execSQL(
                "CREATE TABLE voip_messages (id TEXT PRIMARY KEY, thread_key TEXT NOT NULL, " +
                    "account_id TEXT NOT NULL, remote_address TEXT NOT NULL, remote_display_name TEXT NOT NULL, " +
                    "body TEXT NOT NULL, direction TEXT NOT NULL, status TEXT NOT NULL, transport TEXT NOT NULL, " +
                    "timestamp_ms INTEGER NOT NULL, is_read INTEGER NOT NULL DEFAULT 0, error_detail TEXT NOT NULL DEFAULT '')"
            )
            db.execSQL(
                "INSERT INTO voip_messages VALUES ('legacy-1','t','acc','100@pbx.example','Peer','old body'," +
                    "'INCOMING','RECEIVED','SIP_SIMPLE',1700000000000,0,'')"
            )
        }
        val media = File(context.filesDir, "provider_media/fixture-message").apply { mkdirs() }
        File(media, "0.data").writeBytes(byteArrayOf(1, 2, 3))
        assertTrue(legacy.isFile)

        val repo = repository()
        assertFalse("the legacy plaintext database must be deleted", legacy.exists())
        assertFalse("its media files must be deleted", media.exists())
        assertTrue("nothing may be imported", repo.getMessagesForThread("t").isEmpty())
        assertTrue(repo.conversations.value.isEmpty())
    }

    @Test
    fun orderingKeepsInsertOrderTiebreakAndLatestPreview() {
        val repo = repository()
        val ts = 1_700_000_000_000
        val a = repo.recordIncoming("acc", "100@pbx.example", "Peer", "fixture A", externalId = "a", timestampMs = ts)
        repo.recordIncoming("acc", "100@pbx.example", "Peer", "fixture B", externalId = "b", timestampMs = ts)
        repo.recordIncoming("acc", "100@pbx.example", "Peer", "fixture C", externalId = "c", timestampMs = ts)

        // Oldest first in the thread, newest-inserted first with a LIMIT.
        assertEquals(listOf("a", "b", "c"), repo.getMessagesForThread(a.threadKey).map { it.id })
        assertEquals(listOf("b", "c"), repo.getMessagesForThread(a.threadKey, limit = 2).map { it.id })

        // Same-id redelivery keeps the original rowid: the preview stays C.
        repo.recordIncoming("acc", "100@pbx.example", "Peer", "fixture A again", externalId = "a", timestampMs = ts)
        val conversation = repo.conversations.value.single()
        assertEquals("c", conversation.lastMessageId)
        assertEquals("fixture C", conversation.lastMessagePreview)
    }

    @Test
    fun statusSemanticsNeverFakeSentAndReconcileOnRestart() {
        val repo = repository()
        val sent = repo.recordOutgoing("acc", "100@pbx.example", "Peer", "fixture 1", externalId = "out-1")
        repo.updateStatus(sent.id, VoipMessageStatus.SENT)
        repo.updateStatus(sent.id, VoipMessageStatus.FAILED, "SIP 500 late")
        assertEquals("a settled SENT is never overwritten", VoipMessageStatus.SENT, repo.getMessage(sent.id)!!.status)

        val unconfirmed = repo.recordOutgoing("acc", "100@pbx.example", "Peer", "fixture 2", externalId = "out-2")
        repo.updateStatus(unconfirmed.id, VoipMessageStatus.UNKNOWN)
        assertEquals(VoipMessageStatus.UNKNOWN, repo.getMessage(unconfirmed.id)!!.status)

        repo.recordOutgoing("acc", "100@pbx.example", "Peer", "fixture 3", externalId = "out-3")
        repo.close()
        val reopened = repository()
        assertEquals(
            "an interrupted SIP send reconciles to UNKNOWN, never SENT",
            VoipMessageStatus.UNKNOWN,
            reopened.getMessage("out-3")!!.status,
        )
    }

    @Test
    fun unopenableDatabaseStaysQuarantinedAfterRestart() {
        val first = repository()
        first.recordIncoming(
            accountId = "acc-fixture",
            remoteAddress = "100@pbx.example",
            remoteDisplayName = "Peer",
            body = "fixture body",
            externalId = "fixture-in-1",
        )
        first.close()
        // Corrupt the encrypted file but keep the wrapped key valid.
        databaseFile().writeBytes(ByteArray(4096) { 0x42 })

        val second = repository()
        assertEquals(VoipMessageStoreState.QUARANTINED, second.storeState.value)
        second.close()

        // Restart: the still-valid key must not be treated as permission to start fresh.
        val third = repository()
        assertEquals(VoipMessageStoreState.QUARANTINED, third.storeState.value)
        assertTrue(third.conversations.value.isEmpty())
        assertFalse("no fresh empty database may be created", databaseFile().exists())
        assertTrue(
            "set-aside copies must be kept for explicit reset",
            databaseFile().parentFile!!.listFiles().orEmpty().any { it.name.contains(".quarantine-") },
        )
    }

    @Test
    fun mergedConversationSeqsAreStableAndPruned() {
        val repo = repository()
        val keys = listOf(MergedSeqKey("voip", "m1"), MergedSeqKey("carrier", "c1"))
        val first = repo.assignMergedConversationSeqs(keys)
        assertEquals(keys.toSet(), first.keys)
        assertEquals(first, repo.assignMergedConversationSeqs(keys))
        assertNotNull(repo.assignMergedConversationSeqs(keys + MergedSeqKey("voip", "m2"))[MergedSeqKey("voip", "m2")])
        assertNull(repo.assignMergedConversationSeqs(keys)[MergedSeqKey("voip", "m2")])
    }

    /** Binds the repository to a scratch directory instead of the app's real data. */
    private class RedirectedContext(base: Context, private val dir: File) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getNoBackupFilesDir(): File = File(dir, "no-backup").apply { mkdirs() }
        override fun getFilesDir(): File = File(dir, "files").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(dir, "databases").apply { mkdirs() }.resolve(name)
    }
}
