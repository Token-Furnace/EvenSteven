package org.evensteven.phone.messaging

import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * #609 clock-jump reproduction for the VoIP ordering sites:
 * [VoipMessageRepository.queryMessages] displayed thread order and
 * [VoipMessageRepository.refreshConversations] conversation preview selection.
 *
 * `VoipMessageRepository` is an Android `SQLiteOpenHelper`, so this JVM
 * module's tests cannot instantiate it (the instrumented reopen test in
 * `androidTest` is the existing precedent for direct repository coverage).
 * Following CallLogOrdering609Test / CarrierOrderingSqlMirror609Test, the
 * live ORDER BY / preview-selection clauses are read from the repository
 * source and executed against a JDBC sqlite mirror of the real `voip_messages`
 * schema; the pins follow the producer code instead of a stale copy.
 *
 * Expected #609 behaviour: display/preview order is insertion (arrival) order,
 * wall timestamp display-only. A backward wall-clock jump between two arrivals
 * must not reorder them or steal the preview from the last-inserted row.
 */
class VoipMessageOrdering609Test {

    private val source: String = listOf(
        File("src/main/java/org/evensteven/phone/messaging/VoipMessageRepository.kt"),
        File("app/src/main/java/org/evensteven/phone/messaging/VoipMessageRepository.kt")
    ).first { it.exists() }.readText()

    /**
     * Live `orderBy` argument of the `db.query(...)` call inside
     * `queryMessages`, e.g. `rowid DESC`. Scoped to the `queryMessages` body
     * so the conversation-list SQL in `refreshConversations` cannot be picked
     * up by mistake.
     */
    private val queryOrderBy: String by lazy {
        val section = source
            .substringAfter("private fun queryMessages")
            .substringBefore("override fun deleteMessage")
        Regex("""\"([^\"]+)\"\s*,\s*limit\.toString\(\)""".trimMargin())
            .find(section)?.groupValues?.get(1)?.trim()
            ?: error("queryMessages must pass an ORDER BY string literal to db.query")
    }

    /**
     * Live `refreshConversations` preview SELECT, source-pinned: the full
     * `val sql = """...""".trimIndent()` block read from `refreshConversations`
     * with `$TABLE_MESSAGES` substituted, executed against the mirror to pick
     * each thread's preview row (latest inserted = highest rowid per thread).
     */
    private val refreshPreviewSql: String by lazy {
        val raw = Regex("val sql = \"\"\"([\\s\\S]*?)\"\"\"\\s*\\.trimIndent\\(\\)")
            .find(source)?.groupValues?.get(1)
            ?: error("refreshConversations sql block missing")
        raw.replace("${'$'}TABLE_MESSAGES", "voip_messages")
    }

    private var connection: Connection? = null

    @Before
    fun setUp() {
        Class.forName("org.sqlite.JDBC")
        connection = DriverManager.getConnection("jdbc:sqlite::memory:")
        connection!!.createStatement().use { stmt ->
            // Mirror of MessageDbHelper.onCreate (VoipMessageRepository.kt):
            // TEXT PRIMARY KEY `id` is not WITHOUT ROWID, so SQLite assigns
            // an implicit rowid in insertion order, as on Android.
            stmt.execute(
                """
                CREATE TABLE voip_messages (
                    id TEXT PRIMARY KEY,
                    thread_key TEXT NOT NULL,
                    account_id TEXT NOT NULL,
                    remote_address TEXT NOT NULL,
                    remote_display_name TEXT NOT NULL,
                    body TEXT NOT NULL,
                    direction TEXT NOT NULL,
                    status TEXT NOT NULL,
                    transport TEXT NOT NULL,
                    timestamp_ms INTEGER NOT NULL,
                    is_read INTEGER NOT NULL DEFAULT 0,
                    error_detail TEXT NOT NULL DEFAULT ''
                )
                """.trimIndent()
            )
            stmt.execute(
                "CREATE INDEX idx_voip_msg_thread_ts ON voip_messages(thread_key, timestamp_ms)"
            )
        }
    }

    @After
    fun tearDown() {
        runCatching { connection?.close() }
        connection = null
    }

    private fun db(): Connection = checkNotNull(connection)

    /** Inserts one row into [threadKey]'s thread, in call (insertion) order. */
    private fun insert(id: String, threadKey: String, timestampMs: Long) {
        db().prepareStatement(
            "INSERT INTO voip_messages (id, thread_key, account_id, remote_address," +
                " remote_display_name, body, direction, status, transport, timestamp_ms," +
                " is_read, error_detail) VALUES (?, ?, 'acc-1', '100@pbx.local'," +
                " 'Peer 100', ?, 'INCOMING', 'RECEIVED', 'SIP_SIMPLE', ?, 0, '')"
        ).use { stmt ->
            stmt.setString(1, id)
            stmt.setString(2, threadKey)
            stmt.setString(3, "body-$id")
            stmt.setLong(4, timestampMs)
            stmt.executeUpdate()
        }
    }

    /**
     * Displayed (oldest-first) thread order: the live `queryMessages`
     * ORDER BY with the default thread limit, reversed as
     * `getMessagesForThread` reverses it for display.
     */
    private fun displayedThreadOrder(threadKey: String): List<String> {
        val newestFirst = mutableListOf<String>()
        db().prepareStatement(
            "SELECT id FROM voip_messages WHERE thread_key = ? ORDER BY $queryOrderBy LIMIT 200"
        ).use { stmt ->
            stmt.setString(1, threadKey)
            stmt.executeQuery().use { rs ->
                while (rs.next()) newestFirst.add(rs.getString(1))
            }
        }
        return newestFirst.asReversed()
    }

    /**
     * Preview row's `body` for a thread per the live `refreshConversations`
     * selection (latest inserted = highest rowid per thread, newest first
     * overall). Column 1 = thread_key, column 5 = body (see SELECT list).
     */
    private fun previewBody(threadKey: String): String? {
        db().prepareStatement(refreshPreviewSql).use { stmt ->
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    if (rs.getString(1) == threadKey) {
                        return rs.getString(5)
                    }
                }
            }
        }
        return null
    }

    @Test
    fun displayedThreadOrderStaysInsertionOrderAfterBackwardClockJump() {
        val t = 1_700_000_000_000L
        // A arrives first, stamped at wall t. The wall clock then jumps
        // backward by 141s before B arrives, so B is inserted second but
        // stamped with the older wall time t - 141s.
        insert(id = "A", threadKey = "thread-1", timestampMs = t)
        insert(id = "B", threadKey = "thread-1", timestampMs = t - 141_000L)

        // Display must stay in insertion order A-before-B (#609); sorting
        // by wall timestamp instead reorders the thread to B-before-A.
        assertEquals(listOf("A", "B"), displayedThreadOrder("thread-1"))
    }

    @Test
    fun displayedThreadOrderStaysInsertionOrderAfterForwardClockJump() {
        val t = 1_700_000_000_000L
        // Control: a forward jump (wall stamps increase with arrival)
        // already agrees with insertion order and must keep doing so.
        insert(id = "A", threadKey = "thread-1", timestampMs = t - 141_000L)
        insert(id = "B", threadKey = "thread-1", timestampMs = t)

        assertEquals(listOf("A", "B"), displayedThreadOrder("thread-1"))
    }

    @Test
    fun displayedThreadOrderStaysInsertionOrderForEqualWallTimestamps() {
        val t = 1_700_000_000_000L
        // Control: equal wall timestamps are already tie-broken by rowid
        // (insert order) and must stay A-before-B.
        insert(id = "A", threadKey = "thread-1", timestampMs = t)
        insert(id = "B", threadKey = "thread-1", timestampMs = t)

        assertEquals(listOf("A", "B"), displayedThreadOrder("thread-1"))
    }

    @Test
    fun previewSelectionPicksLastInsertedAfterBackwardClockJump() {
        val t = 1_700_000_000_000L
        // A arrives first stamped at wall t; the clock jumps backward before
        // B arrives (inserted second, stamped older t - 141s). The preview
        // must be B (last inserted) even though its wall timestamp is older.
        insert(id = "A", threadKey = "thread-1", timestampMs = t)
        insert(id = "B", threadKey = "thread-1", timestampMs = t - 141_000L)

        assertEquals("body-B", previewBody("thread-1"))
    }

    /** A fresh install runs every statement of `onCreate`; one that SQLite refuses crashes the app at launch. */
    @Test
    fun freshInstallSchemaIsAcceptedBySqlite() {
        val names = mapOf("\$TABLE_MESSAGES" to "voip_messages")
        val body = source.substringAfter("override fun onCreate(db: SQLiteDatabase) {")
            .substringBefore("override fun onUpgrade")
        val statements = Regex("execSQL\\(\\s*(?:\"{3}(.*?)\"{3}|\"([^\"]+)\")", RegexOption.DOT_MATCHES_ALL)
            .findAll(body)
            .map { m -> m.groupValues[1].ifEmpty { m.groupValues[2] } }
            .map { sql -> names.entries.fold(sql) { acc, (k, v) -> acc.replace(k, v) } }
            .toList()
        // The seq table comes from the CONVERSATION_SEQ_SCHEMA constant, not a
        // string literal: resolve it from source the same way and execute it too,
        // so every onCreate statement (including the constant) is accepted.
        val seqNames = mapOf("\$TABLE_CONVERSATION_SEQ" to "merged_conv_seq")
        assertTrue(source.contains("private val CONVERSATION_SEQ_SCHEMA = \"\"\""))
        assertTrue(body.contains("db.execSQL(CONVERSATION_SEQ_SCHEMA)"))
        val seqSchema = source
            .substringAfter("private val CONVERSATION_SEQ_SCHEMA = \"\"\"")
            .substringBefore("\"\"\".trimIndent()")
            .let { sql -> seqNames.entries.fold(sql) { acc, (k, v) -> acc.replace(k, v) } }
        val allStatements = statements + seqSchema
        assertEquals(4, allStatements.size)
        DriverManager.getConnection("jdbc:sqlite::memory:").use { fresh ->
            fresh.createStatement().use { st -> allStatements.forEach { st.executeUpdate(it) } }
        }
    }
}
