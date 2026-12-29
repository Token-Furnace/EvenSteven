package org.evensteven.phone.messaging

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.data.CarrierSmsHistoryMapper.BLOCKED_THREAD_KEY
import org.evensteven.phone.screening.IncomingSms
import org.evensteven.phone.screening.SipCaller
import org.evensteven.phone.screening.SmsScreeningConfig
import org.evensteven.phone.data.MergedSeqKey
import org.evensteven.phone.eventlog.KeyLoad
import org.evensteven.phone.eventlog.messages.LegacyMessagesImport
import org.evensteven.phone.eventlog.messages.VoipMessagesDatabase
import org.evensteven.phone.eventlog.messages.VoipMessagesKeyManager
import org.evensteven.phone.eventlog.messages.VoipMessagesQuarantine
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * #851 Store B instrumented proofs for the encrypted VoIP message store.
 *
 * Covers what needs a real Android runtime (SQLCipher native library and
 * Android Keystore); everything else is in plain unit tests.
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
    private var savedPrefs: Map<String, *> = emptyMap<String, Any>()
    private val opened = mutableListOf<VoipMessageRepository>()

    @Before
    fun setUp() {
        base = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        root = File(base.cacheDir, "voip-encrypted-${System.nanoTime()}").apply { mkdirs() }
        context = RedirectedContext(base, root)
        prefs = base.getSharedPreferences(VoipMessagesKeyManager.PREFS_NAME, Context.MODE_PRIVATE)
        savedPrefs = prefs.all.toMap()
        prefs.edit().clear().commit()
    }

    @After
    fun tearDown() {
        opened.forEach { runCatching { it.close() } }
        opened.clear()
        prefs.edit().clear().apply {
            savedPrefs.forEach { (name, value) ->
                when (value) {
                    is Boolean -> putBoolean(name, value)
                    is Int -> putInt(name, value)
                    else -> putString(name, value as String)
                }
            }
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
        assertEquals(1, second.conversations.value.size)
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

    private val oldFile get() = LegacyMessagesImport.oldFile(context)

    /** The table as the last plaintext release created it, one row per id, all in thread "t". */
    private fun writeOldStore(vararg ids: String?, wal: Boolean = false) {
        SQLiteDatabase.openOrCreateDatabase(oldFile, null).use { db ->
            if (wal) db.enableWriteAheadLogging()
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS voip_messages (id TEXT PRIMARY KEY, thread_key TEXT NOT NULL, " +
                    "account_id TEXT NOT NULL, remote_address TEXT NOT NULL, remote_display_name TEXT NOT NULL, " +
                    "body TEXT NOT NULL, direction TEXT NOT NULL, status TEXT NOT NULL, transport TEXT NOT NULL, " +
                    "timestamp_ms INTEGER NOT NULL, is_read INTEGER NOT NULL DEFAULT 0, error_detail TEXT NOT NULL DEFAULT '')"
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS merged_conv_seq (source TEXT NOT NULL, source_id TEXT NOT NULL, " +
                    "seq INTEGER PRIMARY KEY AUTOINCREMENT, UNIQUE(source, source_id))"
            )
            db.beginTransaction()
            ids.forEachIndexed { n, id ->
                // Falling times: only the insert order gives the right order (#609).
                db.execSQL(
                    "INSERT INTO voip_messages VALUES (?,'t','acc','100@pbx.example','Peer',?," +
                        "'INCOMING','RECEIVED','SIP_SIMPLE',?,0,'')",
                    arrayOf<Any?>(id, "body $id", 1700000000000 - n),
                )
            }
            db.setTransactionSuccessful()
            db.endTransaction()
            ids.lastOrNull()?.let { db.execSQL("INSERT INTO merged_conv_seq (source, source_id) VALUES ('voip', ?)", arrayOf(it)) }
        }
    }

    private fun idsIn(repo: VoipMessageRepository) = repo.getMessagesForThread("t", 1000).map { it.id }

    private fun storeRow(repo: VoipMessageRepository, body: String): String = repo.recordIncoming(
        accountId = "acc", remoteAddress = "200@pbx.example", remoteDisplayName = "Peer", body = body, externalId = body,
    ).threadKey

    @Test
    fun oldTextsAndPicturesSurviveTheUpdateAndTheOldFileGoes() {
        writeOldStore("m1", "m2", "m3", wal = true)
        val media = ProviderMediaStore(File(context.filesDir, "provider_media"))
        media.addOutgoing("m2", "acc", listOf(ProviderMedia("image/png", byteArrayOf(1, 2, 3))))

        repeat(3) {
            val repo = repository()
            assertEquals(VoipMessageStoreState.OK, repo.storeState.value)
            assertEquals(listOf("m1", "m2", "m3"), idsIn(repo))
            assertEquals("body m1", repo.getMessage("m1")?.body)
            assertEquals(1700000000000, repo.getMessage("m1")?.timestampMs)
            assertEquals("m3", repo.conversations.value.single().lastMessageId)
            assertEquals(3, repo.totalUnreadCount.value)
            assertEquals(1, repo.assignMergedConversationSeqs(emptyList()).size)
            repo.close()
            assertEquals(emptyList<String>(), oldFile.parentFile!!.list().orEmpty().filter { it.startsWith(oldFile.name) })
            assertTrue(byteArrayOf(1, 2, 3).contentEquals(media.outgoing("m2").single().bytes))
        }
    }

    @Test
    fun aStartKilledAfterTheCopyFinishesAtTheNextStart() {
        repository().close()
        prefs.edit().remove(VoipMessagesKeyManager.PREF_LEGACY_SETTLED).commit()
        writeOldStore("m1", "m2")
        val key = VoipMessagesKeyManager(context).load() as KeyLoad.Ready
        VoipMessagesDatabase.open(context, key.passphrase).run {
            LegacyMessagesImport.copy(oldFile, this, append = false)
            LegacyMessagesImport.copy(oldFile, this, append = false)
            close()
        }
        assertTrue("only a checked copy may remove the old file", oldFile.isFile)

        val repo = repository()
        assertEquals(listOf("m1", "m2"), idsIn(repo))
        assertFalse(oldFile.exists())
    }

    @Test
    fun aDamagedOldFileStaysAndIsImportedOnceReadable() {
        prefs.edit().remove(VoipMessagesKeyManager.PREF_LEGACY_SETTLED).commit()
        writeOldStore("m1", "m2")
        val good = oldFile.readBytes()
        val bad = ByteArray(8192) { 7 }
        oldFile.writeBytes(bad)

        val first = repository()
        assertTrue(first.isWritable)
        assertTrue(first.legacyImportPending.value)
        val newThread = storeRow(first, "new text")
        // Order numbers handed out while the old ones are missing.
        first.assignMergedConversationSeqs(listOf(MergedSeqKey("voip", "new text"), MergedSeqKey("voip", "m2")))
        first.close()
        assertTrue("a damaged file must not be changed", bad.contentEquals(oldFile.readBytes()))

        oldFile.writeBytes(good)
        val second = repository()
        assertEquals(listOf("m1", "m2"), idsIn(second))
        assertEquals("old texts go before newer ones", listOf(newThread, "t"), second.conversations.value.map { it.threadKey })
        val seqs = second.assignMergedConversationSeqs(emptyList())
        assertTrue(seqs.getValue(MergedSeqKey("voip", "m2")) < seqs.getValue(MergedSeqKey("voip", "new text")))
        assertFalse(second.legacyImportPending.value)
        assertFalse(oldFile.exists())
    }

    /** The Keystore then answers null for the key, as for a passing error or a lost key. */
    private fun hideKey() = prefs.edit().putString(VoipMessagesKeyManager.PREF_KEY_ALIAS, "synthetic_missing_alias").commit()

    private fun pretendPhoneRestart() {
        val first = prefs.getInt(VoipMessagesKeyManager.PREF_KEY_MISSING, -1)
        assertTrue("the first failure is recorded", first > 0)
        prefs.edit().putInt(VoipMessagesKeyManager.PREF_KEY_MISSING, first - 1).commit()
    }

    @Test
    fun aPassingKeystoreErrorIsRepairedByRetryAndNothingIsReset() {
        assumeTrue("from API 31 a null key is certain", Build.VERSION.SDK_INT < Build.VERSION_CODES.S)
        repository().run { storeRow(this, "kept text"); close() }
        hideKey()
        val repo = repository()
        assertEquals(VoipMessageStoreState.UNAVAILABLE, repo.storeState.value)
        assertFalse(repo.keyLost.value)
        repo.resetQuarantined()
        assertEquals("no reset before a restart", VoipMessageStoreState.UNAVAILABLE, repo.storeState.value)
        pretendPhoneRestart()
        repo.retry()
        assertTrue(repo.keyLost.value)

        prefs.edit().remove(VoipMessagesKeyManager.PREF_KEY_ALIAS).commit()
        repo.resetQuarantined()

        assertEquals(VoipMessageStoreState.OK, repo.storeState.value)
        assertFalse(repo.keyLost.value)
        assertEquals("the key came back, so the texts stay", "kept text", repo.conversations.value.single().lastMessagePreview)
        assertEquals("the first failure is forgotten", -1, prefs.getInt(VoipMessagesKeyManager.PREF_KEY_MISSING, -1))
    }

    @Test
    fun aLostKeyStartsFreshOnceAndTheOldStoreCanStillBeOpened() {
        repository().run {
            storeRow(this, "old text")
            saveProviderCursor("synthetic", NtfyMailboxPort.CURSOR_SCOPE, "17")
            markProviderHistoryDone("synthetic")
            close()
        }
        hideKey()
        val repo = repository()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            pretendPhoneRestart()
            repo.retry()
            assertTrue(repo.keyLost.value)
        }

        listOf(thread { repo.resetQuarantined() }, thread { repo.resetQuarantined() }).forEach { it.join() }

        assertEquals(VoipMessageStoreState.OK, repo.storeState.value)
        assertTrue(repo.conversations.value.isEmpty())
        assertEquals("the relay must not send the old texts again", "17", repo.providerCursor("synthetic", NtfyMailboxPort.CURSOR_SCOPE))
        assertTrue(repo.providerHistoryDone("synthetic"))
        storeRow(repo, "new text")
        repo.close()
        assertEquals("new text", repository().conversations.value.single().lastMessagePreview)
        val kept = databaseFile().parentFile!!.listFiles()!!.filter { it.name.startsWith("kept-") }
        val database = kept.single { !it.name.endsWith("-wal") && !it.name.endsWith("-shm") }
        val blob = prefs.all.entries.single { it.key.startsWith(VoipMessagesKeyManager.PREF_KEPT_KEY) }.value as String
        assertTrue(prefs.getString(VoipMessagesKeyManager.PREF_KEY_ALIAS, null)!!.startsWith(VoipMessagesKeyManager.KEY_ALIAS + "_"))

        // The old key comes back: the kept file opens with the kept wrapped key and the first alias.
        opened.forEach { it.close() }
        databaseFile().parentFile!!.listFiles()!!.filter { it.name.startsWith(databaseFile().name) }.forEach { it.delete() }
        listOf("", "-wal", "-shm").forEach { File(database.path + it).renameTo(File(databaseFile().path + it)) }
        prefs.edit().putString(VoipMessagesKeyManager.PREF_WRAPPED_KEY, blob).remove(VoipMessagesKeyManager.PREF_KEY_ALIAS).commit()
        assertEquals("old text", repository().conversations.value.single().lastMessagePreview)
    }

    @Test
    fun setAsideTextsComeBackWithRetryWhenTheKeyWorksAgain() {
        repository().run { storeRow(this, "kept text"); close() }
        val blob = prefs.getString(VoipMessagesKeyManager.PREF_WRAPPED_KEY, null)
        prefs.edit().putString(VoipMessagesKeyManager.PREF_WRAPPED_KEY, "AAAA").commit()
        val repo = repository()
        assertEquals(VoipMessageStoreState.QUARANTINED, repo.storeState.value)
        repo.retry()
        assertEquals(VoipMessageStoreState.QUARANTINED, repo.storeState.value)

        prefs.edit().putString(VoipMessagesKeyManager.PREF_WRAPPED_KEY, blob).commit()
        repo.retry()

        assertEquals(VoipMessageStoreState.OK, repo.storeState.value)
        assertEquals("kept text", repo.conversations.value.single().lastMessagePreview)
    }

    @Test
    fun aFreshStartKilledWhileTheFilesMoveNeverOpensAnEmptyStore() {
        repository().run { storeRow(this, "kept text"); close() }
        // What reset() leaves when the process dies between setting aside and keeping the files.
        VoipMessagesKeyManager(context).markQuarantined()
        VoipMessagesQuarantine.setAside(context, 0L)

        val repo = repository()
        assertEquals(VoipMessageStoreState.QUARANTINED, repo.storeState.value)
        repo.resetQuarantined()

        assertEquals("the key works, so nothing was given up", "kept text", repo.conversations.value.single().lastMessagePreview)
    }

    /** Room compares the migrated file with the current version while opening and throws on any difference. */
    @Test
    fun anEncryptedVersionOneFileIsMigratedWithItsTexts() {
        val passphrase = ByteArray(32) { (it + 1).toByte() }
        VoipMessagesDatabase.open(context, passphrase.copyOf()).close()
        val file = databaseFile()
        // Take the file back to version 1: the same tables without the new columns.
        net.zetetic.database.sqlcipher.SQLiteDatabase
            .openDatabase(file.path, passphrase.copyOf(), null, SQLiteDatabase.OPEN_READWRITE, null).use { db ->
                db.execSQL("DROP TABLE voip_messages")
                db.execSQL(
                    "CREATE TABLE voip_messages (id TEXT NOT NULL, thread_key TEXT NOT NULL, account_id TEXT NOT NULL, " +
                        "remote_address TEXT NOT NULL, remote_display_name TEXT NOT NULL, body TEXT NOT NULL, " +
                        "direction TEXT NOT NULL, status TEXT NOT NULL, transport TEXT NOT NULL, " +
                        "timestamp_ms INTEGER NOT NULL, is_read INTEGER NOT NULL, error_detail TEXT NOT NULL, PRIMARY KEY(id))",
                )
                db.execSQL("CREATE INDEX idx_voip_msg_thread_ts ON voip_messages (thread_key, timestamp_ms)")
                db.execSQL(
                    "INSERT INTO voip_messages VALUES " +
                        "('m1','t1','a1','100','Peer','kept body','OUTGOING','SENT','SIP_MESSAGE',5,1,'')",
                )
                db.version = 1
            }

        val migrated = VoipMessagesDatabase.open(context, passphrase.copyOf())
        try {
            migrated.openHelper.readableDatabase
                .query("SELECT body, send_attempt_started, copy_id FROM voip_messages").use { cursor ->
                    assertEquals(1, cursor.count)
                    assertTrue(cursor.moveToFirst())
                    assertEquals("kept body", cursor.getString(0))
                    assertEquals(0, cursor.getInt(1))
                    assertTrue(cursor.isNull(2))
                }
            assertEquals(3, migrated.openHelper.readableDatabase.version)
        } finally {
            migrated.close()
        }
    }

    @Test
    fun anOldSendAttemptMarkIsCarriedOver() {
        writeOldStore("marked", "plain")
        SQLiteDatabase.openDatabase(oldFile.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("ALTER TABLE voip_messages ADD COLUMN send_attempt_started INTEGER NOT NULL DEFAULT 0")
            it.execSQL("UPDATE voip_messages SET send_attempt_started = 1 WHERE id = 'marked'")
        }
        val repo = repository()
        assertFalse(oldFile.exists())
        assertTrue("it could go out twice", repo.isSendAttemptStarted("marked"))
        assertFalse(repo.isSendAttemptStarted("plain"))
        repo.clearSendAttemptStarted("marked")
        assertFalse(repo.isSendAttemptStarted("marked"))
    }

    @Test
    fun anOldPairOfCopiesIsCarriedOver() {
        writeOldStore("waiting", "paired", "plain")
        SQLiteDatabase.openDatabase(oldFile.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("ALTER TABLE voip_messages ADD COLUMN copy_id TEXT")
            it.execSQL("UPDATE voip_messages SET copy_id = '', transport = 'VOIP_SMS_GATEWAY' WHERE id = 'waiting'")
            it.execSQL("UPDATE voip_messages SET copy_id = 'mailbox-1' WHERE id = 'paired'")
        }
        val repo = repository()
        assertFalse(oldFile.exists())
        assertTrue(repo.isStored("acc", "mailbox-1"))
        val sip = IncomingSipText("acc", "1", "100@pbx.example", "Peer", "body waiting", 1_700_000_001_000)
        assertEquals("the mailbox brought it before the update", null, receive(repo, sip))
        assertEquals("one without its copy", true, isMailboxCopy(repo, "mailbox-2", "body plain", 1_700_000_000_000))
        assertEquals(3, idsIn(repo).size)
    }

    @Test
    fun anOlderStoreWithoutCopyIdsIsCarriedOver() {
        writeOldStore("plain")
        val repo = repository()
        assertFalse(oldFile.exists())
        assertFalse(repo.isStored("acc", "mailbox-1"))
        assertTrue(isMailboxCopy(repo, "mailbox-1", "body plain", 1_700_000_000_000))
        assertTrue(repo.isStored("acc", "mailbox-1"))
    }

    @Test
    fun aStoreFromBeforeTheConversationOrderIsCarriedOver() {
        writeOldStore("m1", "m2")
        SQLiteDatabase.openDatabase(oldFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { it.execSQL("DROP TABLE merged_conv_seq") }
        val repo = repository()
        assertFalse(oldFile.exists())
        assertEquals(listOf("m1", "m2"), idsIn(repo))
        val key = MergedSeqKey("voip", "m2")
        assertEquals(setOf(key), repo.assignMergedConversationSeqs(listOf(key)).keys)
    }

    @Test
    fun aLongHistoryIsCopiedAfterTheAppStart() {
        writeOldStore(*Array(20_000) { "m$it" })
        SQLiteDatabase.openDatabase(oldFile.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("UPDATE voip_messages SET direction='OUTGOING', status='SENDING' WHERE id='m7'")
        }
        val started = SystemClock.elapsedRealtime()
        val repo = repository()
        val startMs = SystemClock.elapsedRealtime() - started
        assertTrue("the start must not wait for the copy", repo.legacyImportPending.value)
        assertTrue("the start took $startMs ms", startMs < 3_000)

        repo.awaitFirstImport()

        assertFalse(repo.legacyImportPending.value)
        assertFalse(oldFile.exists())
        assertEquals("body m0", repo.getMessage("m0")?.body)
        assertEquals("body m19999", repo.getMessage("m19999")?.body)
        assertEquals("cut off by the update", VoipMessageStatus.UNKNOWN, repo.getMessage("m7")?.status)
    }

    /** Prints how long 20,000 texts take. */
    @Test
    fun aLongRetryDoesNotFreezeTheMainThread() {
        prefs.edit().remove(VoipMessagesKeyManager.PREF_LEGACY_SETTLED).commit()
        writeOldStore(*Array(20_000) { "m$it" })
        val good = oldFile.readBytes()
        oldFile.writeBytes(ByteArray(8192) { 7 })
        val repo = repository()
        assertTrue(repo.legacyImportPending.value)
        oldFile.writeBytes(good)

        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val started = SystemClock.elapsedRealtime()
        val retry = thread { repo.retry() }
        var importing = false
        while (!importing && retry.isAlive) instrumentation.runOnMainSync { importing = !repo.isWritable }
        assertTrue("a send on the main thread is refused during the import", importing)
        var waitedMs = 0L
        var running = false
        instrumentation.runOnMainSync {
            val before = SystemClock.elapsedRealtime()
            repo.deleteMessage("m0")
            repo.markThreadRead("t")
            waitedMs = SystemClock.elapsedRealtime() - before
            running = !repo.isWritable
        }
        assertTrue("the import must still run for this check to mean anything", running)
        assertTrue("the main thread waited $waitedMs ms", waitedMs < 200)
        retry.join()
        Log.i("EvenStevenMessages", "import of 20000 texts took ${SystemClock.elapsedRealtime() - started} ms")
        assertFalse(repo.legacyImportPending.value)

        val deadline = SystemClock.elapsedRealtime() + 10_000
        while ((repo.getMessage("m0") != null || repo.totalUnreadCount.value != 0) && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(20)
        }
        assertEquals("the delete is done after the import", null, repo.getMessage("m0"))
        assertEquals(0, repo.totalUnreadCount.value)
        assertEquals("body m1", repo.getMessage("m1")?.body)
    }

    @Test
    fun oneRowThatCannotBeCopiedKeepsTheWholeOldFile() {
        writeOldStore("m1", null, "m3")

        val repo = repository()

        assertTrue(repo.isWritable)
        assertEquals("the copy is all or nothing", emptyList<String>(), idsIn(repo))
        assertTrue(oldFile.isFile)
    }

    @Test
    fun aFileWrittenAfterARollbackIsAddedAtTheEnd() {
        writeOldStore("m1", "m2")
        repository().close()
        writeOldStore("m3")

        assertEquals(listOf("m1", "m2", "m3"), idsIn(repository()))
        assertFalse(oldFile.exists())
    }

    @Test
    fun aCheckedOldFileThatCouldNotBeRemovedDoesNotBringDeletedTextsBack() {
        writeOldStore("m1", "m2")
        val bytes = oldFile.readBytes()
        repository().run { deleteMessage("m1"); close() }
        // As if the removal had failed after the check.
        oldFile.writeBytes(bytes)
        VoipMessagesKeyManager(context).markLegacyChecked(LegacyMessagesImport.stamp(oldFile))

        val repo = repository()

        assertEquals(listOf("m2"), idsIn(repo))
        assertFalse(repo.legacyImportPending.value)
        assertFalse(oldFile.exists())
    }

    @Test
    fun aFreshStartCopiesAnOldFileThatIsStillThere() {
        writeOldStore("m1")
        val bytes = oldFile.readBytes()
        repository().close()
        oldFile.writeBytes(bytes)
        VoipMessagesKeyManager(context).markLegacyChecked(LegacyMessagesImport.stamp(oldFile))
        prefs.edit().putString(VoipMessagesKeyManager.PREF_WRAPPED_KEY, "AAAA").commit()

        val repo = repository()
        repo.resetQuarantined()

        assertEquals("the new store never had this text", listOf("m1"), idsIn(repo))
    }

    /** SQLite opens an empty file as a new database without any error. */
    @Test
    fun anEmptiedDatabaseFileIsReportedAsALoss() {
        repository().run { storeRow(this, "lost text"); close() }
        databaseFile().parentFile!!.listFiles()!!.filter { it != databaseFile() }.forEach { it.delete() }
        databaseFile().writeBytes(ByteArray(0))

        val repo = repository()

        assertEquals(VoipMessageStoreState.QUARANTINED, repo.storeState.value)
        repo.retry()
        assertEquals(VoipMessageStoreState.QUARANTINED, repo.storeState.value)
        repo.resetQuarantined()
        assertTrue(repo.isWritable)
    }

    @Test
    fun aFailedThreadMigrationDoesNotThrowAndKeepsTheTexts() {
        repository().run {
            recordIncoming(accountId = "acc", remoteAddress = "200", remoteDisplayName = "Peer", body = "kept", externalId = "kept")
            close()
        }
        val key = VoipMessagesKeyManager(context).load() as KeyLoad.Ready
        VoipMessagesDatabase.open(context, key.passphrase).run {
            openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER no_update BEFORE UPDATE ON voip_messages BEGIN SELECT RAISE(ABORT, 'synthetic'); END"
            )
            close()
        }
        val repo = repository()

        repo.migrateThreadsForAccountDomain("acc", "pbx.example")

        assertEquals(VoipMessageStoreState.OK, repo.storeState.value)
        assertEquals("kept", repo.conversations.value.single().lastMessagePreview)
    }

    /**
     * A real SQLITE_FULL: the file may not grow any more. The limit belongs to the connection that
     * writes, which a query uses only inside a transaction.
     */
    private fun limitPages(repo: VoipMessageRepository, pages: Long) {
        val field = VoipMessageRepository::class.java.getDeclaredField("database").apply { isAccessible = true }
        (field.get(repo) as VoipMessagesDatabase).openHelper.writableDatabase.run {
            beginTransaction()
            try {
                query("PRAGMA max_page_count = $pages").use { it.moveToFirst() }
                setTransactionSuccessful()
            } finally {
                endTransaction()
            }
        }
    }

    private fun fillDisk(repo: VoipMessageRepository) = limitPages(repo, 1)
    private fun freeDisk(repo: VoipMessageRepository) = limitPages(repo, 1_000_000)
    private val longText = "fixture text ".repeat(4_000)

    private fun sip(id: String, body: String) = IncomingSipText("acc", id, "200@pbx.example", "Peer", body, 1_800_000_000_000)

    private fun receive(repo: VoipMessageRepository, text: IncomingSipText): SipTextKept? {
        var kept: SipTextKept? = null
        repo.receiveSipText(text) { _, where -> kept = where }
        return kept
    }

    private val spool get() = File(context.noBackupFilesDir, "sip_spool")

    private fun heldFiles() = spool.listFiles().orEmpty().filter { it.name.endsWith(".sip") }

    private fun screeningRepository() = VoipMessageRepository(context) { address, body ->
        internetTextDecision(
            IncomingSms(SipCaller.phoneNumber(address), body = body, homeCountry = "CA"),
            SmsScreeningConfig(enabled = false, explicitDeny = setOf("+12045550199")),
            emptyList(),
        )
    }.also { opened.add(it) }

    @Test
    fun blockedSipAndMailboxRowsStayReadAndSeparateAcrossRestart() {
        val repo = screeningRepository()
        val blocked = listOf("2045550199", "+12045550199")
        for ((index, number) in blocked.withIndex()) {
            val text = sip("b$index", "private $index").copy(remoteAddress = "$number@pbx.example")
            assertEquals(null, receive(repo, text))
            assertEquals(SipTextKept.STORED, receive(repo, sip("u$index", "ordinary $index")))
        }
        val mailbox = sip("provider", "picture caption").copy(remoteAddress = blocked.last())
        storeFromMailbox(repo, "provider-picture", mailbox)
        repo.close()
        val next = screeningRepository()
        next.migrateThreadsForAccountDomain("acc", "pbx.example")
        val folder = next.getMessagesForThread(BLOCKED_THREAD_KEY)
        assertEquals(setOf("sip-in:acc:b0", "sip-in:acc:b1", "provider-picture"), folder.map { it.id }.toSet())
        assertTrue(folder.all { it.isRead })
        for (index in blocked.indices) {
            val normal = next.getMessage("sip-in:acc:u$index")!!
            assertFalse(normal.isRead)
            assertFalse(normal.threadKey == BLOCKED_THREAD_KEY)
        }
    }

    @Test
    fun busyWriterKeepsBlockedDecisionUntilStoredAndAfterRestart() {
        val repo = screeningRepository()
        val busy = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val alerts = java.util.concurrent.atomic.AtomicInteger()
        val holder = thread { repo.oneCopyAtATime { busy.countDown(); release.await(10, TimeUnit.SECONDS) } }
        val text = sip("contended", "private").copy(remoteAddress = "2045550199@pbx.example")
        try {
            assertTrue(busy.await(10, TimeUnit.SECONDS))
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                repo.receiveSipText(text) { _, _ -> alerts.incrementAndGet() }
            }
            assertTrue(SipTextSpool(spool).all().single().moveToBlocked)
            assertEquals(0, alerts.get())
        } finally {
            release.countDown()
            holder.join(10_000)
        }
        repo.oneCopyAtATime { }
        assertTrue(repo.getMessagesForThread(BLOCKED_THREAD_KEY).single().isRead)
        repo.close()
        val next = repository()
        next.pendingAnnounceSink = { alerts.incrementAndGet() }
        next.announcePendingAnnounces()
        assertEquals(text.body, next.getMessagesForThread(BLOCKED_THREAD_KEY).single().body)
        assertEquals(0, alerts.get())
    }

    @Test
    fun restartBeforeWriterFinishesUsesPersistedArrivalDecision() {
        val text = sip("spooled", "private").copy(moveToBlocked = true)
        assertTrue(SipTextSpool(spool).put("sip-in:acc:spooled", text))
        val next = repository()
        val row = next.getMessagesForThread(BLOCKED_THREAD_KEY).single()
        assertEquals("sip-in:acc:spooled", row.id)
        assertTrue(row.isRead)
        assertTrue(heldFiles().isEmpty())
    }

    @Test
    fun failedBlockedWriteAnnouncesAndReplaysNormallyAfterRestart() {
        val repo = screeningRepository()
        storeRow(repo, "before")
        fillDisk(repo)
        val text = sip("blocked-full", longText).copy(remoteAddress = "2045550199@pbx.example")
        assertEquals(SipTextKept.HELD, receive(repo, text))
        repo.close()
        val saved = screeningRepository().getMessage("sip-in:acc:blocked-full")!!
        assertEquals(longText, saved.body)
        assertFalse(saved.threadKey == BLOCKED_THREAD_KEY)
    }

    @Test
    fun aFullDiskHoldsAnIncomingTextOnDiskAndReplaysItOnce() {
        val repo = repository()
        storeRow(repo, "before")
        fillDisk(repo)

        assertEquals(SipTextKept.HELD, receive(repo, sip("1", longText)))

        assertFalse("encrypted", containsAscii(heldFiles().single().readBytes(), "fixture text"))
        assertEquals("a repeat is not announced", null, receive(repo, sip("1", longText)))
        heldFiles().single().writeBytes(ByteArray(40))
        assertEquals("a repeat replaces a broken file", SipTextKept.HELD, receive(repo, sip("1", longText)))
        repo.writeUnsaved()
        assertEquals("still full", null, repo.getMessage("sip-in:acc:1"))
        repo.close()
        // A new process: the text comes from the file.
        val next = repository()
        assertEquals(longText, next.getMessage("sip-in:acc:1")!!.body)
        assertTrue(heldFiles().isEmpty())
        assertEquals("a repeat is not announced", null, receive(next, sip("1", longText)))
    }

    @Test
    fun withoutAnyDiskATextStaysInMemoryAndSaysSo() {
        val repo = repository()
        storeRow(repo, "before")
        spool.writeText("not a folder")
        fillDisk(repo)

        assertEquals(SipTextKept.MEMORY_ONLY, receive(repo, sip("1", longText)))

        freeDisk(repo)
        repo.writeUnsaved()
        assertEquals(longText, repo.getMessage("sip-in:acc:1")!!.body)
    }

    @Test
    fun aTextThatArrivesDuringTheCopyIsOnDiskAtOnceAndStoredOnce() {
        prefs.edit().remove(VoipMessagesKeyManager.PREF_LEGACY_SETTLED).commit()
        writeOldStore(*Array(20_000) { "m$it" })
        val repo = repository()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        var importing = false
        while (!importing && repo.legacyImportPending.value) instrumentation.runOnMainSync { importing = !repo.isWritable }
        assertTrue("the copy must be running", importing)
        var kept: SipTextKept? = null
        var onDisk = 0
        instrumentation.runOnMainSync {
            kept = receive(repo, sip("1", "during the copy"))
            onDisk = heldFiles().size
        }
        assertEquals(SipTextKept.HELD, kept)
        assertEquals("on disk before the callback returned", 1, onDisk)

        repo.awaitFirstImport()
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (heldFiles().isNotEmpty() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(20)

        assertTrue(heldFiles().isEmpty())
        assertEquals("during the copy", repo.getMessage("sip-in:acc:1")!!.body)
        assertEquals("body m0", repo.getMessage("m0")?.body)
    }

    private fun isMailboxCopy(repo: VoipMessageRepository, id: String, body: String, timeMs: Long = sip("", "").receivedAtMs) =
        repo.oneCopyAtATime { repo.isSecondCopy("acc", SmsCopies.Way.MAILBOX, id, "100@pbx.example", body, timeMs) }

    /** A short text as the provider sync stores it. */
    private fun storeFromMailbox(repo: VoipMessageRepository, id: String, text: IncomingSipText) =
        repo.oneCopyAtATime { insertFromMailbox(repo, id, text) }

    /** The insert alone, for a caller that is inside [VoipMessageRepository.oneCopyAtATime] already: entering it stores held texts. */
    private fun insertFromMailbox(repo: VoipMessageRepository, id: String, text: IncomingSipText) {
        repo.recordIncoming(
            text.accountId, text.remoteAddress, "", text.body, VoipMessageTransport.VOIP_SMS_GATEWAY, id, text.receivedAtMs, false,
        )
        repo.expectSipCopy(id)
    }

    private fun sameAgain(id: String, text: IncomingSipText) = text.copy(messageId = id)

    private fun mailboxCopyOf(repo: VoipMessageRepository, id: String, text: IncomingSipText) = repo.oneCopyAtATime {
        repo.isSecondCopy(text.accountId, SmsCopies.Way.MAILBOX, id, text.remoteAddress, text.body, text.receivedAtMs)
    }

    @Test
    fun aTextFromTheMailboxAndBySipIsStoredOnceAlsoAfterReopen() {
        val text = sip("1", "Hello")
        val first = repository()
        storeFromMailbox(first, "mailbox-1", text)
        first.close()

        val second = repository()
        assertEquals("not announced again", null, receive(second, text))
        assertEquals("a repeat of it neither", null, receive(second, text))
        // An equal text sent again has its own SIP copy and is shown.
        val again = sameAgain("2", text)
        assertEquals(SipTextKept.STORED, receive(second, again))
        // Its mailbox copy is recognised, also when the mailbox is read once more.
        assertFalse(second.isStored("acc", "mailbox-2"))
        assertTrue(mailboxCopyOf(second, "mailbox-2", again))
        assertTrue(second.isStored("acc", "mailbox-2"))
        val thread = second.getMessage("mailbox-1")!!.threadKey
        assertEquals(listOf("mailbox-1", "sip-in:acc:2"), second.getMessagesForThread(thread).map { it.id })
    }

    @Test
    fun storingAMessageAgainKeepsItsPair() {
        val repo = repository()
        val text = sip("1", "Hello")
        receive(repo, text)
        assertTrue(mailboxCopyOf(repo, "mailbox-1", text))
        repo.recordIncoming("acc", text.remoteAddress, "Peer", "Hello", externalId = "sip-in:acc:1", timestampMs = text.receivedAtMs)
        assertTrue(repo.isStored("acc", "mailbox-1"))
    }

    @Test
    fun aHeldTextIsStoredBeforeItsMailboxCopyIsLookedFor() {
        val repo = repository()
        storeRow(repo, "before")
        fillDisk(repo)
        val onDisk = sip("1", longText)
        assertEquals(SipTextKept.HELD, receive(repo, onDisk))
        freeDisk(repo)
        assertTrue(mailboxCopyOf(repo, "mailbox-1", onDisk))
        assertEquals(longText, repo.getMessage("sip-in:acc:1")!!.body)
        assertTrue(heldFiles().isEmpty())
    }

    @Test
    fun aTextInMemoryIsStoredBeforeItsMailboxCopyIsLookedFor() {
        val repo = repository()
        storeRow(repo, "before")
        spool.writeText("not a folder")
        fillDisk(repo)
        val inMemory = sip("1", longText)
        assertEquals(SipTextKept.MEMORY_ONLY, receive(repo, inMemory))
        freeDisk(repo)
        assertTrue(mailboxCopyOf(repo, "mailbox-1", inMemory))
        assertEquals(longText, repo.getMessage("sip-in:acc:1")!!.body)
    }

    /** The main thread may not wait, so it cannot tell which of two equal texts is the copy. */
    @Test
    fun ofTwoEqualTextsHeldByABusyStoreOnlyTheNewOneIsStoredAndAnnounced() {
        val repo = repository()
        val text = sip("1", "Hello")
        storeFromMailbox(repo, "mailbox-1", text)
        val announced = java.util.Collections.synchronizedList(mutableListOf<Pair<String, SipTextKept>>())
        val busy = java.util.concurrent.CountDownLatch(1)
        val done = java.util.concurrent.CountDownLatch(1)
        val holder = thread { repo.oneCopyAtATime { busy.countDown(); done.await() } }
        busy.await()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            repo.receiveSipText(text) { message, kept -> announced += message.id to kept }
            repo.receiveSipText(sameAgain("2", text)) { message, kept -> announced += message.id to kept }
        }
        assertEquals("safe on the disk before the callback returned", 2, heldFiles().size)
        assertTrue("undecided", announced.isEmpty())
        done.countDown()
        holder.join()
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (heldFiles().isNotEmpty() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(20)
        repo.oneCopyAtATime { }

        val sipRows = listOf("sip-in:acc:1", "sip-in:acc:2").filter { repo.getMessage(it) != null }
        assertEquals(1, sipRows.size)
        assertEquals(listOf(sipRows.single() to SipTextKept.STORED), announced.toList())
    }

    /** Both copies of a text arrive together: the mailbox is storing it when SIP brings it to the main thread. */
    @Test
    fun aTextTheMailboxIsStoringRightNowIsNotAnnouncedAgain() {
        val repo = repository()
        val text = sip("1", "Hello")
        val announced = java.util.Collections.synchronizedList(mutableListOf<String>())
        val busy = java.util.concurrent.CountDownLatch(1)
        val asked = java.util.concurrent.CountDownLatch(1)
        // As ProviderMessageService.addIncoming: the look for a second copy comes before SIP brings the text, the insert after it.
        var second: Boolean? = null
        val mailbox = thread {
            repo.oneCopyAtATime {
                second = repo.isSecondCopy("acc", SmsCopies.Way.MAILBOX, "mailbox-1", text.remoteAddress, text.body, text.receivedAtMs)
                busy.countDown()
                asked.await(10, TimeUnit.SECONDS)
                insertFromMailbox(repo, "mailbox-1", text)
            }
        }
        assertTrue(busy.await(10, TimeUnit.SECONDS))
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            repo.receiveSipText(text) { message, _ -> announced += message.id }
        }
        assertEquals("safe on the disk before the callback returned", 1, heldFiles().size)
        asked.countDown()
        mailbox.join(10_000)
        assertFalse("the mailbox thread must have ended", mailbox.isAlive)
        assertEquals("no copy was there yet", false, second)
        // The queued decision alone must settle it; oneCopyAtATime comes only after the file is gone, to wait for a notice it may still give.
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (heldFiles().isNotEmpty() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(20)
        assertTrue("settled without another caller", heldFiles().isEmpty())
        repo.oneCopyAtATime { }
        assertTrue("announced $announced", announced.isEmpty())
        assertEquals(null, repo.getMessage("sip-in:acc:1"))
        assertEquals(text.body, repo.getMessage("mailbox-1")?.body)
    }

    @Test
    fun aFullDiskRefusesASendInsteadOfLosingItsRow() {
        val repo = repository()
        storeRow(repo, "before")
        fillDisk(repo)
        fun send(body: String) = repo.recordBeforeSending("acc", "200@pbx.example", "Peer", body, VoipMessageTransport.SIP_SIMPLE)

        assertEquals(null, send(longText))
        freeDisk(repo)
        val row = send(longText)!!
        assertEquals(VoipMessageStatus.SENDING, repo.getMessage(row.id)!!.status)
    }

    @Test
    fun aFullDiskOnTheMainThreadDoesNotStopTheApp() {
        val repo = repository()
        storeRow(repo, "before")
        fillDisk(repo)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            repo.recordIncoming("acc", "200@pbx.example", "Peer", longText, externalId = "main")
        }
        assertEquals(null, repo.getMessage("main"))
        assertEquals(VoipMessageStoreState.OK, repo.storeState.value)
    }

    @Test
    fun anEngineOutcomeFindsTheRowAlsoWhenItComesFirstOrCannotBeStoredYet() {
        val repo = repository()
        fun send() = repo.recordBeforeSending("acc", "200@pbx.example", "Peer", "fixture", VoipMessageTransport.SIP_SIMPLE)!!.id
        val early = send()
        repo.settleSipSend("engine-1", VoipMessageStatus.SENT, "")
        repo.linkEngineId("engine-1", early)
        assertEquals(VoipMessageStatus.SENT, repo.getMessage(early)!!.status)

        val refused = send()
        repo.linkEngineId("engine-2", refused)
        fillDisk(repo)
        repo.settleSipSend("engine-2", VoipMessageStatus.FAILED, longText)
        assertEquals(VoipMessageStatus.SENDING, repo.getMessage(refused)!!.status)
        freeDisk(repo)
        repo.writeUnsaved()
        assertEquals(VoipMessageStatus.FAILED, repo.getMessage(refused)!!.status)
    }

    private fun storeLongText(repo: VoipMessageRepository, id: String) = repo.recordBeforeSending(
        "acc", "200@pbx.example", "Peer", longText, VoipMessageTransport.SIP_SIMPLE,
        externalId = "cj:$id", status = VoipMessageStatus.QUEUED, errorDetail = "0 of 3 sent",
    )

    /** #747: the row of a long text shows progress, and a settled row never moves back. */
    @Test
    fun aLongTextShowsItsProgressAndKeepsItsOutcome() {
        val repo = repository()
        assertEquals("cj:a", storeLongText(repo, "a")!!.id)
        fun row() = repo.getMessage("cj:a")!!.let { it.status to it.errorDetail }
        assertEquals(VoipMessageStatus.QUEUED to "0 of 3 sent", row())
        repo.settleSipSend("cj:a", VoipMessageStatus.QUEUED, "1 of 3 sent")
        assertEquals(VoipMessageStatus.QUEUED to "1 of 3 sent", row())
        repo.settleSipSend("cj:a", VoipMessageStatus.SENDING, "2 of 3 sent")
        assertEquals(VoipMessageStatus.SENDING to "2 of 3 sent", row())
        repo.settleSipSend("cj:a", VoipMessageStatus.SENT, "")
        repo.settleSipSend("cj:a", VoipMessageStatus.QUEUED, "1 of 3 sent")
        assertEquals(VoipMessageStatus.SENT to "", row())
        assertEquals(longText, repo.getMessage("cj:a")!!.body)
    }

    /** #747: unsent pieces are certain (failed, may be sent again); a last piece on its way is not. */
    @Test
    fun afterARestartOnlyALongTextWithUnsentPiecesIsFailed() {
        repository().also { repo ->
            storeLongText(repo, "stopped")
            repo.settleSipSend("cj:stopped", VoipMessageStatus.QUEUED, "1 of 3 sent")
            storeLongText(repo, "last")
            repo.settleSipSend("cj:last", VoipMessageStatus.SENDING, "2 of 3 sent")
        }.close()

        val repo = repository()

        fun row(id: String) = repo.getMessage(id)!!.let { it.status to it.errorDetail }
        assertEquals(VoipMessageStatus.FAILED to "1 of 3 sent", row("cj:stopped"))
        assertEquals(VoipMessageStatus.UNKNOWN to "2 of 3 sent", row("cj:last"))
    }

    /** #747: older progress that waited for a full disk must not come after newer progress or the outcome. */
    @Test
    fun aFullDiskKeepsTheNewestStateOfALongText() {
        val repo = repository()
        storeLongText(repo, "a")
        fillDisk(repo)
        repo.settleSipSend("cj:a", VoipMessageStatus.QUEUED, longText)
        repo.settleSipSend("cj:a", VoipMessageStatus.SENDING, longText)
        freeDisk(repo)
        repo.writeUnsaved()
        assertEquals(VoipMessageStatus.SENDING, repo.getMessage("cj:a")!!.status)

        storeLongText(repo, "b")
        fillDisk(repo)
        repo.settleSipSend("cj:b", VoipMessageStatus.QUEUED, longText)
        freeDisk(repo)
        repo.settleSipSend("cj:b", VoipMessageStatus.SENDING, "2 of 3 sent")
        repo.writeUnsaved()
        assertEquals(VoipMessageStatus.SENDING, repo.getMessage("cj:b")!!.status)

        fillDisk(repo)
        assertEquals("not stored, so it must not leave", null, storeLongText(repo, "c"))
    }

    @Test
    fun aLostKeyLeavesTheOldFileAlone() {
        repository().close()
        writeOldStore("m1")
        prefs.edit().remove(VoipMessagesKeyManager.PREF_WRAPPED_KEY).commit()

        val repo = repository()

        assertEquals(VoipMessageStoreState.QUARANTINED, repo.storeState.value)
        assertTrue(oldFile.isFile)
    }

    @Test
    fun aMissingDatabaseIsReportedAndResetKeepsTheOldCopy() {
        repository().also { storeRow(it, "kept") }.close()
        prefs.edit().putString(VoipMessagesKeyManager.PREF_WRAPPED_KEY, "AAAA").commit()
        val repo = repository()
        assertEquals(VoipMessageStoreState.QUARANTINED, repo.storeState.value)

        repo.resetQuarantined()

        assertTrue(repo.isWritable)
        assertTrue(databaseFile().parentFile!!.list().orEmpty().any { it.startsWith("kept-") })
        repo.close()
        databaseFile().parentFile!!.listFiles().orEmpty().filter { it.name.startsWith(databaseFile().name) }.forEach { it.delete() }
        assertEquals(VoipMessageStoreState.QUARANTINED, repository().storeState.value)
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
    fun damageInsideTheFileIsReportedAndOffersAFreshStart() {
        val first = repository()
        repeat(200) { storeRow(first, "fixture body $it ".repeat(20)) }
        first.close()
        java.io.RandomAccessFile(databaseFile(), "rw").use { file ->
            val from = file.length() / 2 / 4096 * 4096
            file.seek(from)
            file.write(ByteArray((file.length() - from).toInt()) { 0x42 })
        }

        val second = repository()

        assertEquals(VoipMessageStoreState.QUARANTINED, second.storeState.value)
        assertTrue(
            databaseFile().parentFile!!.listFiles().orEmpty().any { it.name.contains(".quarantine-") && it.length() > 0 },
        )
        second.close()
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
    fun mergedConversationSeqsAreStable() {
        val repo = repository()
        val keys = listOf(MergedSeqKey("voip", "m1"), MergedSeqKey("carrier", "c1"))
        val first = repo.assignMergedConversationSeqs(keys)
        assertEquals(keys.toSet(), first.keys)
        assertEquals(first, repo.assignMergedConversationSeqs(keys))
        assertNotNull(repo.assignMergedConversationSeqs(keys + MergedSeqKey("voip", "m2"))[MergedSeqKey("voip", "m2")])
    }

    /** Binds the repository to a scratch directory instead of the app's real data. */
    private class RedirectedContext(base: Context, private val dir: File) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getNoBackupFilesDir(): File = File(dir, "no-backup").apply { mkdirs() }
        override fun getFilesDir(): File = File(dir, "files").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(dir, "databases").apply { mkdirs() }.resolve(name)
    }
}
