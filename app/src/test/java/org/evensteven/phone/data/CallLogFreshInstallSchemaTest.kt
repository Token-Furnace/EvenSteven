package org.evensteven.phone.data

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.sql.Connection
import java.sql.DriverManager

/**
 * Runs the real `UnifiedCallLogRepository.onCreate` statements against SQLite, then checks that an
 * upgrade from every earlier schema version ends in the same tables as a fresh install.
 */
class CallLogFreshInstallSchemaTest {

    private val source = listOf("app/src/main/java", "src/main/java")
        .map { File(it, "org/evensteven/phone/data/UnifiedCallLogRepository.kt") }
        .first { it.isFile }.readText()

    private val version = Regex("DB_VERSION = (\\d+)").find(source)!!.groupValues[1].toInt()

    /** `onCreate` in order: literal SQL, and the schema constants it names. */
    private val onCreate: List<String> = run {
        val body = source.substringAfter("override fun onCreate(db: SQLiteDatabase) {")
            .substringBefore("override fun onConfigure")
        val found = Regex("execSQL\\(\\s*(?:\"{3}(.*?)\"{3}|(\\w+)\\))", RegexOption.DOT_MATCHES_ALL)
            .findAll(body).map { it.groupValues[1].ifEmpty { constant(it.groupValues[2]) } }.toList()
        assertEquals("a statement this test cannot read", body.split("execSQL(").size - 1, found.size)
        found
    }

    private fun constant(name: String): String =
        Regex("val $name = \"{3}(.*?)\"{3}", RegexOption.DOT_MATCHES_ALL).find(source)!!.groupValues[1]

    private fun <T> database(block: (Connection) -> T): T =
        DriverManager.getConnection("jdbc:sqlite::memory:").use(block)

    private fun Connection.run(sql: String) = createStatement().use { it.execute(sql) }

    private fun Connection.schema(): Map<String, List<String>> {
        val tables = createStatement().use { st ->
            st.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name").use { r ->
                buildList { while (r.next()) add(r.getString(1)) }
            }
        }
        return tables.associateWith { table ->
            createStatement().use { st ->
                st.executeQuery("PRAGMA table_info($table)").use { r ->
                    buildList { while (r.next()) add((2..6).joinToString("|") { r.getString(it).orEmpty() }) }
                }
            }
        }
    }

    private val v1 = listOf(
        "CREATE TABLE sip_call_logs (id INTEGER PRIMARY KEY AUTOINCREMENT, remote_number TEXT NOT NULL, " +
            "remote_name TEXT NOT NULL, account_id TEXT NOT NULL, account_label TEXT NOT NULL, " +
            "direction TEXT NOT NULL, timestamp_ms INTEGER NOT NULL, duration_sec INTEGER NOT NULL)",
        "CREATE TABLE favorites (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, " +
            "number TEXT NOT NULL, pinned_line_key TEXT NOT NULL)",
    )

    @Test
    fun everyEarlierVersionUpgradesToTheFreshInstallSchema() {
        val fresh = database { db -> onCreate.forEach { db.run(it) }; db.schema() }
        for (old in 1 until version) {
            val upgraded = database { db ->
                v1.forEach { db.run(it) }
                migrateCallLog(1, old, UnifiedCallLogRepository.CALL_LOG_MIGRATIONS) { db.run(it) }
                migrateCallLog(old, version, UnifiedCallLogRepository.CALL_LOG_MIGRATIONS) { db.run(it) }
                db.schema()
            }
            assertEquals("upgrade from version $old", fresh, upgraded)
        }
    }
}
