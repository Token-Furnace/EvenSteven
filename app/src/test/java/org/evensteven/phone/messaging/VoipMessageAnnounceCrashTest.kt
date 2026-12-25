package org.evensteven.phone.messaging

import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * #950 failing-first: the relay crashes between storing an incoming SIP text and announcing it;
 * the notification must still go out exactly once after the restart sweep over the same store.
 *
 * The host JVM cannot instantiate `VoipMessageRepository` (Room, precedent `VoipMessageOrdering609Test`),
 * so the crash-between is simulated where it lives: the store side is the live sweep SQL of
 * `VoipMessageDao` against a mirror of schema v4 — rows exactly as a crash between store and announce
 * leaves them (stored, `announced = 0`, unread) — and the announce side is pinned in the repository
 * source: the notice is delivered through the existing decide path exactly once, and the sweep runs at
 * startup and on every store reopen.
 */
class VoipMessageAnnounceCrashTest {

    private val repositorySource: String = listOf(
        File("src/main/java/org/evensteven/phone/messaging/VoipMessageRepository.kt"),
        File("app/src/main/java/org/evensteven/phone/messaging/VoipMessageRepository.kt")
    ).first { it.exists() }.readText()

    private var connection: Connection? = null

    @Before
    fun setUp() {
        Class.forName("org.sqlite.JDBC")
        connection = DriverManager.getConnection("jdbc:sqlite::memory:")
        connection!!.createStatement().use { st ->
            st.execute(
                """
                CREATE TABLE voip_messages (
                    id TEXT NOT NULL PRIMARY KEY,
                    thread_key TEXT NOT NULL,
                    account_id TEXT NOT NULL,
                    remote_address TEXT NOT NULL,
                    remote_display_name TEXT NOT NULL,
                    body TEXT NOT NULL,
                    direction TEXT NOT NULL,
                    status TEXT NOT NULL,
                    transport TEXT NOT NULL,
                    timestamp_ms INTEGER NOT NULL,
                    is_read INTEGER NOT NULL,
                    error_detail TEXT NOT NULL,
                    send_attempt_started INTEGER NOT NULL DEFAULT 0,
                    copy_id TEXT,
                    announced INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent()
            )
            st.execute("CREATE INDEX idx_voip_msg_thread_ts ON voip_messages(thread_key, timestamp_ms)")
        }
    }

    @After
    fun tearDown() {
        connection?.close()
    }

    private fun conn(): Connection = connection!!

    private fun insert(id: String, thread: String = "t-$id", direction: String = "INCOMING", transport: String = "SIP_SIMPLE", announced: Boolean = false) {
        conn().createStatement().use { st ->
            st.execute(
                "INSERT INTO voip_messages VALUES ('$id','$thread','acc-1','100@pbx.example','Peer'," +
                    "'fixture $id','$direction','RECEIVED','$transport',1000,0,'',0,NULL,${if (announced) 1 else 0})"
            )
        }
    }

    private fun ids(column: Int = 1): List<String> =
        conn().createStatement().use { st ->
            st.executeQuery("SELECT id FROM voip_messages ORDER BY rowid").use { rs ->
                buildList { while (rs.next()) add(rs.getString(1)) }
            }
        }

    @Test
    fun crashBetweenStoreAndAnnounceLeavesExactlyTheVictimsForTheSweep() {
        insert("victim-old")
        insert("already-noticed", announced = true)
        insert("provider-row", transport = "VOIP_SMS_GATEWAY")
        insert("outgoing-row", direction = "OUTGOING")
        insert("victim-new")

        val sql = VoipMessageDaoSql.bind(VoipMessageDaoSql.of("unannouncedIncomingSip"), mapOf("limit" to "200"))
        val rows = conn().createStatement().use { st ->
            st.executeQuery(sql).use { rs ->
                buildList { while (rs.next()) add(rs.getString(1)) }
            }
        }
        assertEquals("only the unannounced incoming SIP texts, oldest first", listOf("victim-old", "victim-new"), rows)
    }

    @Test
    fun theSweepSpendsEachIntentExactlyOnce() {
        insert("victim")
        val select = VoipMessageDaoSql.bind(VoipMessageDaoSql.of("unannouncedIncomingSip"), mapOf("limit" to "200"))
        val mark = VoipMessageDaoSql.bind(VoipMessageDaoSql.of("markAnnounced"), mapOf("id" to "'victim'"))

        conn().createStatement().use { st ->
            st.executeQuery(select).use { rs -> assertTrue("the victim is owed", rs.next()) }
            st.executeUpdate(mark)
        }
        conn().createStatement().use { st ->
            st.executeQuery(select).use { rs -> assertFalse("spent exactly once", rs.next()) }
        }
    }

    @Test
    fun theLiveIntakeSpendsTheIntentRightAfterItsNotice() {
        val window = repositorySource.substringAfter("result?.let { announce(it.first, it.second) }")
        assertTrue(
            "the notice went out, so the announce intent must be spent at once",
            window.contains("result?.let { noteAnnounceFired(it.first.id, it.second) }")
        )
        val held = repositorySource.substringAfter("unannounced.remove(rowId)?.invoke(sipMessage(text, rowId, remote), SipTextKept.HELD)")
        assertTrue(
            "a held notice for a rowless text must be remembered, not re-announced when its row lands",
            held.contains("noteAnnounceFired(rowId, SipTextKept.HELD)")
        )
    }

    @Test
    fun theStartupSweepAnnouncesEachVictimOnceThroughTheDecidePath() {
        val sweep = repositorySource.substringAfter("fun announcePendingAnnounces()").substringBefore("\n    }")
        assertTrue("the sweep defers until the decide path is wired", sweep.contains("pendingAnnounceSink ?: return"))
        assertTrue("a closed store defers too (#936 reopen)", sweep.contains("if (dao == null) return"))
        val sinkAt = sweep.indexOf("sink(message)")
        val markAt = sweep.indexOf("markAnnounced(row.id)")
        assertTrue("the decide path runs before the intent is spent", sinkAt >= 0 && markAt > sinkAt)
        assertTrue("a throwing decide path leaves the intent for the next sweep", sweep.contains("isSuccess"))
        val startBlock = repositorySource.substringAfter("private fun start(").substringBefore("\n    }")
        assertTrue("startup sweeps", startBlock.contains("announcePendingAnnounces()"))
        val retryBlock = repositorySource.substringAfter("fun retry() {").substringBefore("\n    }")
        assertTrue("the retry that stores held texts sweeps too", retryBlock.contains("announcePendingAnnounces()"))
    }

    @Test
    fun theAppWiresTheDecidePathIntoTheSweep() {
        val app = listOf(
            File("src/main/java/org/evensteven/phone/EvenStevenApp.kt"),
            File("app/src/main/java/org/evensteven/phone/EvenStevenApp.kt")
        ).first { it.exists() }.readText()
        val wiring = app.substringAfter("callCoordinator = UnifiedCallCoordinator(")
        assertTrue("the sweep announces through the existing decide path", wiring.contains("pendingAnnounceSink = { message -> callCoordinator.announceIncomingMessage(message) }"))
        assertTrue("the sweep runs once the decide path exists", wiring.contains("announcePendingAnnounces()"))
    }
}
