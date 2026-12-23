package org.evensteven.phone.messaging

import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import org.evensteven.phone.model.VoipMessageTransport
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * #950: a text stored before the process stopped is still announced afterwards.
 * The repository is an Android SQLiteOpenHelper, so as in
 * VoipMessageOrdering609Test its column and query run on a JDBC sqlite mirror,
 * and the wiring is pinned from the source.
 */
class PendingAnnouncements950Test {
    private fun source(path: String): String = listOf(
        File("src/main/java/org/evensteven/phone/$path"),
        File("app/src/main/java/org/evensteven/phone/$path")
    ).first { it.exists() }.readText()

    private lateinit var db: Connection

    @Before
    fun setUp() {
        Class.forName("org.sqlite.JDBC")
        db = DriverManager.getConnection("jdbc:sqlite::memory:")
    }

    @After
    fun tearDown() = db.close()

    private fun run(sql: String) {
        db.createStatement().use { it.execute(sql) }
    }

    private fun owed(): List<String> = db.createStatement().use { statement ->
        statement.executeQuery("SELECT id FROM m WHERE ${PendingAnnouncements.WHERE} ORDER BY rowid")
            .use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
    }

    @Test
    fun upgradedDatabaseOwesOnlyTextsStoredAsOwedAndStillUnread() {
        run("CREATE TABLE m (id TEXT PRIMARY KEY, is_read INTEGER NOT NULL DEFAULT 0)")
        run("INSERT INTO m (id) VALUES ('before-upgrade')")
        run("ALTER TABLE m ADD COLUMN ${PendingAnnouncements.COLUMN} ${PendingAnnouncements.COLUMN_DEFINITION}")
        assertEquals(emptyList<String>(), owed())

        run("INSERT INTO m (id, ${PendingAnnouncements.COLUMN}) VALUES ('lost', 1)")
        run("INSERT INTO m (id, is_read, ${PendingAnnouncements.COLUMN}) VALUES ('seen', 1, 1)")
        assertEquals(listOf("lost"), owed())

        run("UPDATE m SET ${PendingAnnouncements.COLUMN} = 0 WHERE id = 'lost'")
        assertEquals(emptyList<String>(), owed())
    }

    @Test
    fun onlyUnreadSipTextsAreOwed() {
        assertTrue(PendingAnnouncements.isOwed(VoipMessageTransport.SIP_SIMPLE, isRead = false))
        assertFalse(PendingAnnouncements.isOwed(VoipMessageTransport.SIP_SIMPLE, isRead = true))
    }

    @Test
    fun startupAnnouncesAndTheMarkIsClearedAfterTheNotification() {
        val repository = source("messaging/VoipMessageRepository.kt")
        assertTrue("announcePending = PendingAnnouncements.isOwed(transport, isRead)" in repository)
        assertTrue("callCoordinator.announceUnannouncedMessages()" in source("EvenStevenApp.kt"))
        val announce = source("service/UnifiedCallCoordinator.kt")
            .substringAfter("fun announceIncomingMessage(")
            .substringBefore("fun announceUnannouncedMessages")
        assertTrue("markAnnounced(saved.id)" in announce)
        assertTrue(
            announce.indexOf("showIncomingMessageNotification") <
                announce.indexOf("markAnnounced(saved.id)")
        )
    }
}
