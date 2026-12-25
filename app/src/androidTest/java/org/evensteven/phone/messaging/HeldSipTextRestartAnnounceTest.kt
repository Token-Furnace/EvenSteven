package org.evensteven.phone.messaging

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.eventlog.messages.VoipMessagesKeyManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * #950: an incoming SIP text spooled while the app died in between is stored
 * by the next start but must still be announced — the notice is the only way
 * the text reaches the user, because the server was already told that it
 * arrived (RFC 3428 section 4) and does not come again.
 *
 * Death is simulated at the spool seam: the held file is written exactly as
 * [VoipMessageRepository.receiveSipText] spooling leaves it, then a fresh
 * repository over the same redirected storage plays the next start (copying
 * the isolation pattern of [VoipMessageEncryptedStoreInstrumentedTest]). On
 * main without the fix this test does not compile (no held-announce hook);
 * with the fix the start buffers the announce until the app wires it and
 * [VoipMessageRepository.flushPendingHeldAnnounces] delivers it once.
 * All numbers below are made-up fixtures.
 */
@RunWith(AndroidJUnit4::class)
class HeldSipTextRestartAnnounceTest {

    private lateinit var base: Context
    private lateinit var context: RedirectedContext
    private lateinit var root: File
    private lateinit var prefs: SharedPreferences
    private var savedPrefs: Map<String, *> = emptyMap<String, Any>()
    private val opened = mutableListOf<VoipMessageRepository>()

    @Before
    fun setUp() {
        base = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        root = File(base.cacheDir, "voip-950-${System.nanoTime()}").apply { mkdirs() }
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

    private val spoolDir get() = File(context.noBackupFilesDir, "sip_spool")

    private fun sip(messageId: String, body: String, receivedAtMs: Long) = IncomingSipText(
        accountId = "acc",
        messageId = messageId,
        remoteAddress = "200@pbx.example",
        remoteDisplayName = "Peer",
        body = body,
        receivedAtMs = receivedAtMs,
    )

    @Test
    fun aTextSpooledWhileTheAppDiedIsAnnouncedByTheNextStart() {
        // The text was spooled by the previous process, before the store could
        // take it, and that process died before announcing it.
        val text = sip("1", "hello from the far end", receivedAtMs = System.currentTimeMillis() - 60_000)
        val rowId = SipMessageIntake.rowId(text.accountId, text.messageId)
        assertTrue("held on disk", SipTextSpool(spoolDir).put(rowId, text))

        // The next start: constructing the repository drains the spool and
        // stores the text, but nobody is wired to announce yet.
        val reopened = repository()
        assertNotNull("the held text is stored by the restart", reopened.getMessage(rowId))

        val recorded = mutableListOf<Pair<String, SipTextKept>>()
        // A flush before wiring keeps the buffered announce.
        reopened.flushPendingHeldAnnounces()
        assertEquals("nothing delivered while unwired", emptyList<Pair<String, SipTextKept>>(), recorded.toList())

        reopened.onHeldTextAnnounce = { message, kept -> recorded += message.id to kept }
        reopened.flushPendingHeldAnnounces()
        assertEquals(
            "the restart announced the held text exactly once",
            listOf(rowId to SipTextKept.STORED),
            recorded.toList(),
        )

        // Flushing again must not announce twice (no duplicate notice).
        reopened.flushPendingHeldAnnounces()
        assertEquals(1, recorded.size)
        assertTrue("spool drained", SipTextSpool(spoolDir).all().isEmpty())
    }

    @Test
    fun aLiveTextIsAnnouncedByItsOwnCallbackNotTheHeldHook() {
        val repo = repository()
        val heldCalls = mutableListOf<Pair<String, SipTextKept>>()
        repo.onHeldTextAnnounce = { message, kept -> heldCalls += message.id to kept }

        val live = mutableListOf<Pair<String, SipTextKept>>()
        val text = sip("2", "arrived while running", receivedAtMs = System.currentTimeMillis())
        repo.receiveSipText(text) { message, kept -> live += message.id to kept }

        val rowId = SipMessageIntake.rowId(text.accountId, text.messageId)
        assertEquals("announced once by its own callback", listOf(rowId to SipTextKept.STORED), live.toList())
        assertEquals("the restart hook stays silent for live texts", emptyList<Pair<String, SipTextKept>>(), heldCalls.toList())
        assertNotNull(repo.getMessage(rowId))
    }

    private class RedirectedContext(base: Context, private val dir: File) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getNoBackupFilesDir(): File = File(dir, "no-backup").apply { mkdirs() }
        override fun getFilesDir(): File = File(dir, "files").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(dir, "databases").apply { mkdirs() }.resolve(name)
    }
}
