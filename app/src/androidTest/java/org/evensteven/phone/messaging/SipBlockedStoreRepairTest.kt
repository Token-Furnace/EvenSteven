package org.evensteven.phone.messaging

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.eventlog.messages.VoipMessagesDatabase
import org.evensteven.phone.eventlog.messages.VoipMessagesKeyManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * ES-SMS23 repair F residual behavior proofs at the production seam: the
 * blocked SIP text store is recoverable under contention/failure, audits
 * BLOCKED only after a CONFIRMED store, never silently loses or falsely
 * audits, and the blocked folder surfaces the entries with their REAL account
 * and sender attribution. Made-up 555 fixtures only; no real numbers.
 */
@RunWith(AndroidJUnit4::class)
class SipBlockedStoreRepairTest {

    private lateinit var base: Context
    private lateinit var context: Context
    private lateinit var root: File
    private lateinit var prefs: SharedPreferences
    private val opened = mutableListOf<VoipMessageRepository>()

    @Before
    fun setUp() {
        base = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        root = File(base.cacheDir, "sip-blocked-repair-${System.nanoTime()}").apply { mkdirs() }
        context = Redirected(base, root)
        prefs = base.getSharedPreferences(VoipMessagesKeyManager.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        base.getSharedPreferences("evensteven_sip_blocked_audit", Context.MODE_PRIVATE).edit()
            .remove("entry_m-contention").remove("entry_m-permanent")
            .remove("entry_m-a1").remove("entry_m-b1").apply()
    }

    @After
    fun tearDown() {
        opened.forEach { runCatching { it.close() } }
        opened.clear()
        root.deleteRecursively()
    }

    private fun repository(): VoipMessageRepository = VoipMessageRepository(context).also { opened.add(it) }

    private class Redirected(base: Context, private val dir: File) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getNoBackupFilesDir(): File = File(dir, "no-backup").apply { mkdirs() }
        override fun getFilesDir(): File = File(dir, "files").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(dir, "databases").apply { mkdirs() }.resolve(name)
    }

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

    private fun blocked(accountId: String, messageId: String, sender: String, body: String) = IncomingSipText(
        accountId = accountId, messageId = messageId, remoteAddress = sender,
        remoteDisplayName = "", body = body, receivedAtMs = 1_800_000_000_000L,
    )

    private fun auditPrefs(): SharedPreferences =
        base.getSharedPreferences("evensteven_sip_blocked_audit", Context.MODE_PRIVATE)

    private fun rowId(accountId: String, messageId: String) = SipMessageIntake.rowId(accountId, messageId)

    @Test
    fun contentionDiskFullRetriesThenQueueFlushStoresOnceAuditOnceAfterStore() {
        val repo = repository()
        fillDisk(repo)
        val text = blocked("acc1", "m-contention", "5551001", "fixture blocked body one")
        assertEquals(
            "bounded retries under a full disk end in the durable queue, never a silent false",
            VoipMessageRepository.BlockedStoreResult.QueuedForRetry,
            repo.storeBlockedSipText(text, "SPAM_LIST"),
        )
        assertNullRow(repo, "acc1", "m-contention")
        assertFalse(
            "no BLOCKED audit before any store",
            auditPrefs().contains("entry_m-contention"),
        )
        assertTrue(
            "the blocked text is durably queued",
            File(root, "no-backup/sip_blocked_spool").listFiles().orEmpty().isNotEmpty(),
        )
        freeDisk(repo)
        repo.writeUnsaved()
        val row = repo.getMessage(rowId("acc1", "m-contention"))
        assertNotNull("queued blocked text stored once by the flush", row)
        assertEquals("5551001", row?.remoteAddress)
        assertEquals("acc1", row?.accountId)
        assertEquals("fixture blocked body one", row?.body)
        assertEquals(SIP_BLOCKED_THREAD_KEY, row?.threadKey)
        assertEquals(
            "stored once",
            1,
            repo.getMessagesForThread(SIP_BLOCKED_THREAD_KEY).count { it.id == rowId("acc1", "m-contention") },
        )
        val entry = auditPrefs().getString("entry_m-contention", "")
        assertTrue("BLOCKED audit exactly after the store", entry?.contains("BLOCKED") == true)
        assertTrue("line-attributed", entry?.contains("sip:acc1") == true)
    }

    @Test
    fun permanentQueueFailureRetainedVisibleFailureNoFalseBlockedAudit() {
        val repo = repository()
        fillDisk(repo)
        val field = VoipMessageRepository::class.java.getDeclaredField("blockedSpool").apply { isAccessible = true }
        val real = field.get(repo)
        field.set(repo, permanentSpool())
        try {
            val text = blocked("acc1", "m-permanent", "5551002", "fixture blocked body two")
            assertEquals(
                VoipMessageRepository.BlockedStoreResult.Failed,
                repo.storeBlockedSipText(text, "SPAM_LIST"),
            )
            assertNullRow(repo, "acc1", "m-permanent")
            assertFalse(
                "permanent failure must never audit BLOCKED",
                auditPrefs().contains("entry_m-permanent"),
            )
            repo.auditBlockedStoreFailed("acc1", "SPAM_LIST", "m-permanent")
            val entry = auditPrefs().getString("entry_m-permanent", "")
            assertTrue("store failure audited distinctly", entry?.contains("STORE_FAILED") == true)
            assertTrue("never a false BLOCKED audit", entry?.contains("BLOCKED") == false)
            assertTrue("line-attributed", entry?.contains("sip:acc1") == true)
        } finally {
            field.set(repo, real)
        }
        freeDisk(repo)
        repo.writeUnsaved()
        assertNotNull("memory-retained blocked text stored by the retry", repo.getMessage(rowId("acc1", "m-permanent")))
    }

    @Test
    fun blockedFolderSurfacesCorrectSenderBothAccounts() {
        val repo = repository()
        assertEquals(
            VoipMessageRepository.BlockedStoreResult.Confirmed,
            repo.storeBlockedSipText(blocked("acc1", "m-a1", "5551001", "body alpha"), "SPAM_LIST"),
        )
        assertEquals(
            VoipMessageRepository.BlockedStoreResult.Confirmed,
            repo.storeBlockedSipText(blocked("acc2", "m-b1", "5551002", "body beta"), "SPAM_LIST"),
        )
        val folder = repo.conversations.value.find { it.threadKey == SIP_BLOCKED_THREAD_KEY }
        assertNotNull("blocked folder conversation surfaces", folder)
        val messages = repo.getMessagesForThread(SIP_BLOCKED_THREAD_KEY)
        assertEquals(2, messages.size)
        val bySender = messages.groupBy { it.remoteAddress }
        assertEquals("5551001", bySender.keys.first { it == "5551001" })
        val alpha = messages.first { it.body == "body alpha" }
        assertEquals("acc1", alpha.accountId)
        assertEquals("5551001", alpha.remoteAddress)
        val beta = messages.first { it.body == "body beta" }
        assertEquals("acc2", beta.accountId)
        assertEquals("5551002", beta.remoteAddress)
        val dump = messages.joinToString("|") { "${it.accountId}:${it.remoteAddress}:${it.body}" }
        assertTrue("blocked UI-relevant state dump shows sender and body of both accounts", dump.contains("acc1:5551001:body alpha"))
        assertTrue(dump.contains("acc2:5551002:body beta"))
    }

    private fun assertNullRow(repo: VoipMessageRepository, accountId: String, messageId: String) {
        assertTrue(repo.getMessage(rowId(accountId, messageId)) == null)
    }

    private fun permanentSpool(): SipTextSpool {
        val dir = File(root, "blocked-spool-ro").apply { mkdirs(); setWritable(false) }
        return SipTextSpool(dir)
    }

    companion object {
        private const val SIP_KEY = "sip:blocked"
    }
}
