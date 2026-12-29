package org.evensteven.phone.messaging

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.eventlog.messages.VoipMessagesKeyManager
import org.evensteven.phone.model.VoipConversation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * #747 Messages-list preview wiring: [VoipConversation.lastMessagePreview] derives
 * from the assembled message when the latest-inserted row is a piece of a
 * completed counter-join set, and keeps the individual piece with its counter
 * while the set is incomplete (issue comment 8117872742: complete vs incomplete
 * controls). Pure store wiring; the join rule itself is
 * [org.evensteven.phone.service.JoinNotificationPolicy.notificationBody].
 *
 * Isolation pattern copied from [VoipMessageEncryptedStoreInstrumentedTest].
 */
@RunWith(AndroidJUnit4::class)
class CounterJoinListPreviewInstrumentedTest {

    private lateinit var base: Context
    private lateinit var context: RedirectedContext
    private lateinit var root: File
    private lateinit var prefs: SharedPreferences
    private var savedPrefs: Map<String, *> = emptyMap<String, Any>()
    private val opened = mutableListOf<VoipMessageRepository>()

    @Before
    fun setUp() {
        base = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        root = File(base.cacheDir, "voip-747-preview-${System.nanoTime()}").apply { mkdirs() }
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

    private fun piece(
        repo: VoipMessageRepository,
        remoteAddress: String,
        payload: String,
        n: Int,
        m: Int,
        timestampMs: Long
    ) = repo.recordIncoming(
        accountId = "acc",
        remoteAddress = remoteAddress,
        remoteDisplayName = "Peer",
        body = payload + " ($n/$m)",
        timestampMs = timestampMs,
        externalId = "piece-$n-$m-${System.nanoTime()}"
    )

    private fun conversationOf(repo: VoipMessageRepository, threadKey: String): VoipConversation =
        repo.conversations.value.single { it.threadKey == threadKey }

    // ------------------------------------------------ complete set control

    @Test
    fun completeSetDerivesPreviewFromAssembledMessage() {
        val repo = repository()
        val remote = "200@pbx.example"
        val first = piece(repo, remote, "Alpha", 1, 3, 1_000L)
        assertEquals(
            "while incomplete the latest piece keeps its counter",
            "Alpha (1/3)",
            conversationOf(repo, first.threadKey).lastMessagePreview
        )
        val second = piece(repo, remote, " beta", 2, 3, 2_000L)
        assertEquals(
            "while incomplete the latest piece keeps its counter",
            " beta (2/3)",
            conversationOf(repo, second.threadKey).lastMessagePreview
        )
        piece(repo, remote, " gamma", 3, 3, 3_000L)
        assertEquals(
            "a completed set derives the list preview from the assembled message",
            "Alpha beta gamma",
            conversationOf(repo, first.threadKey).lastMessagePreview
        )
    }

    @Test
    fun completeSetPreviewSurvivesRefreshWithoutNewRow() {
        val repo = repository()
        val remote = "200@pbx.example"
        val first = piece(repo, remote, "Alpha", 1, 3, 1_000L)
        piece(repo, remote, " beta", 2, 3, 2_000L)
        piece(repo, remote, " gamma", 3, 3, 3_000L)
        assertEquals("Alpha beta gamma", conversationOf(repo, first.threadKey).lastMessagePreview)
        repo.markThreadRead(first.threadKey)
        assertEquals(
            "a refresh without a new row keeps the assembled preview",
            "Alpha beta gamma",
            conversationOf(repo, first.threadKey).lastMessagePreview
        )
    }

    // ---------------------------------------------- incomplete set control

    @Test
    fun incompleteSetKeepsIndividualPieceWithCounter() {
        val repo = repository()
        val remote = "201@pbx.example"
        val first = piece(repo, remote, "Alpha", 1, 3, 1_000L)
        val second = piece(repo, remote, " beta", 2, 3, 2_000L)
        assertEquals(" beta (2/3)", conversationOf(repo, second.threadKey).lastMessagePreview)
        repo.markThreadRead(second.threadKey)
        assertEquals(
            "an incomplete set keeps the individual piece with its counter",
            " beta (2/3)",
            conversationOf(repo, second.threadKey).lastMessagePreview
        )
    }

    @Test
    fun incompleteSetMissingMiddleKeepsLatestPieceWithCounter() {
        val repo = repository()
        val remote = "202@pbx.example"
        val first = piece(repo, remote, "Alpha", 1, 3, 1_000L)
        piece(repo, remote, " gamma", 3, 3, 3_000L)
        assertEquals(
            "the latest piece of an incomplete set keeps its counter",
            " gamma (3/3)",
            conversationOf(repo, first.threadKey).lastMessagePreview
        )
    }

    // ---------------------------------------------- neighbour rows untouched

    @Test
    fun normalMessageAfterJoinKeepsItsOwnPreview() {
        val repo = repository()
        val remote = "203@pbx.example"
        val first = piece(repo, remote, "Alpha", 1, 2, 1_000L)
        piece(repo, remote, " beta", 2, 2, 2_000L)
        assertEquals("Alpha beta", conversationOf(repo, first.threadKey).lastMessagePreview)
        val reply = repo.recordOutgoing(
            accountId = "acc",
            remoteAddress = remote,
            remoteDisplayName = "Peer",
            body = "hello back",
            status = org.evensteven.phone.model.VoipMessageStatus.SENT
        )
        assertEquals(
            "a normal message after the join keeps its own preview",
            "hello back",
            conversationOf(repo, reply.threadKey).lastMessagePreview
        )
    }

    /** Binds the repository to a scratch directory instead of the app's real data. */
    private class RedirectedContext(base: Context, private val dir: File) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getNoBackupFilesDir(): File = File(dir, "no-backup").apply { mkdirs() }
        override fun getFilesDir(): File = File(dir, "files").apply { mkdirs() }
        override fun getDatabasePath(name: String): File = File(dir, "databases").apply { mkdirs() }.resolve(name)
    }
}
