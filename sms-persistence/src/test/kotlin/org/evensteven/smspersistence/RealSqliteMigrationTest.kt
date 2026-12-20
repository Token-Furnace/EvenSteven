package org.evensteven.smspersistence

import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.util.Collections
import java.util.concurrent.CyclicBarrier
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * Real SQLite migration tests: an existing pre-provider schema is opened for
 * the first time by two connections at once. The upgrade must be idempotent
 * and must preserve legacy data. Uses sqlite-jdbc.
 */
class RealSqliteMigrationTest {
    private lateinit var path: Path
    private val connections = Collections.synchronizedList(mutableListOf<Connection>())

    private val legacySchema = """
        CREATE TABLE inbound_sms (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            subscription_id INTEGER NOT NULL,
            sender TEXT NOT NULL,
            reference INTEGER NOT NULL,
            body TEXT NOT NULL,
            received_at INTEGER NOT NULL,
            unread INTEGER NOT NULL DEFAULT 1,
            UNIQUE (subscription_id, sender, reference)
        )"""

    @Before
    fun setUp() {
        path = Files.createTempFile("sms-legacy", ".db")
    }

    @After
    fun tearDown() {
        connections.forEach { runCatching { it.close() } }
        connections.clear()
        Files.deleteIfExists(path)
    }

    private fun connection(): Connection =
        DriverManager.getConnection("jdbc:sqlite:$path").also { connection ->
            connection.createStatement().use { statement ->
                statement.execute("PRAGMA busy_timeout = 5000")
            }
            connections += connection
        }

    private fun store(): SqliteSmsStore = SqliteSmsStore(JdbcSqlDatabase(connection()))

    private fun legacyDatabase() {
        val connection = DriverManager.getConnection("jdbc:sqlite:$path")
        connection.createStatement().use { statement ->
            statement.execute(legacySchema)
            statement.execute(
                "INSERT INTO inbound_sms (subscription_id, sender, reference," +
                    " body, received_at, unread) VALUES" +
                    " (1, '+100', 1, 'legacy-1', 20, 1)")
            statement.execute(
                "INSERT INTO inbound_sms (subscription_id, sender, reference," +
                    " body, received_at, unread) VALUES" +
                    " (2, '+200', 2, 'legacy-2', 10, 1)")
        }
        connection.close()
    }

    @Test
    fun concurrentFirstOpenUpgradesLegacySchemaAndPreservesData() {
        legacyDatabase()
        val barrier = CyclicBarrier(2)
        val stores = Collections.synchronizedList(mutableListOf<SqliteSmsStore>())
        val threads = (0 until 2).map {
            thread {
                barrier.await()
                stores.add(store())
            }
        }
        threads.forEach { it.join(10_000); check(!it.isAlive) }
        assertEquals(2, stores.size) // both openers succeeded
        val store = stores.first()
        assertEquals(2, store.count()) // legacy rows preserved
        val rows = store.unread()
        assertEquals(listOf("legacy-1", "legacy-2"), rows.map { it.message.body })
        assertEquals(listOf(1L, 2L), rows.map { it.id }) // arrival ids keep order across the legacy backward wall jump
        assertEquals(listOf(0L, 0L), rows.map { it.message.generation })
        assertEquals(listOf<Long?>(null, null), rows.map { it.message.providerId })
    }

    @Test
    fun reopenAfterMigrationIsIdempotent() {
        legacyDatabase()
        store().insert(StoredMessage(1, "+100", 3, "new", 30L, 0L))
        // process death between migration and later work, then reopen
        connections.forEach { it.close() }
        connections.clear()
        val reopened = store()
        assertEquals(3, reopened.count())
        assertEquals(1, reopened.unread().count { it.message.reference == 3 })
    }

    @Test
    fun recycledReferenceDoesNotSilentlyDropTheNextMessage() {
        legacyDatabase()
        val inbox = store()
        val next = StoredMessage(1, "+100", 1, "different", 100L, generation = 100L)
        assertEquals(InsertResult.INSERTED, inbox.insert(next))
        assertEquals(InsertResult.DUPLICATE, inbox.insert(next))
        assertEquals(3, store().count())
    }

    @Test
    fun openingInsideAnotherTransactionNeverCommitsItsRows() {
        legacyDatabase()
        val c = connection()
        c.autoCommit = false
        c.createStatement().use { it.execute("DELETE FROM inbound_sms") }
        try {
            SqliteSmsStore(JdbcSqlDatabase(c))
        } catch (_: IllegalStateException) {
            // Refusing a nested transaction is also safe.
        }
        c.rollback()
        c.autoCommit = true
        assertEquals(2, store().count())
    }

    @Test
    fun migrationPreservesHighWaterMarkWhenHistoryWasCleared() {
        legacyDatabase()
        connection().createStatement().use { it.execute("DELETE FROM inbound_sms") }
        val inbox = store()
        inbox.insert(StoredMessage(1, "+100", 1, "new", 100L))
        assertEquals(3L, inbox.unread().single().id)
    }

    @Test
    fun unknownLegacyColumnsAreNotDiscarded() {
        legacyDatabase()
        val db = connection()
        db.createStatement().use { it.execute("ALTER TABLE inbound_sms ADD COLUMN extra TEXT") }
        org.junit.Assert.assertThrows(IllegalStateException::class.java) { store() }
        db.createStatement().use { statement ->
            statement.executeQuery("SELECT COUNT(*) FROM inbound_sms WHERE extra IS NULL").use {
                check(it.next())
                assertEquals(2, it.getInt(1))
            }
        }
    }
}
