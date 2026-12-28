package org.evensteven.phone.messaging

import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import org.evensteven.phone.eventlog.messages.VoipMessagesDatabase
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Each step must give exactly the exported schema of its version and keep the rows. */
class VoipMessagesMigrationTest {

    private val schemas = "eventlog/schemas/org.evensteven.phone.eventlog.messages.VoipMessagesDatabase"

    private fun create(version: Int): Connection {
        val file = listOf("../$schemas/$version.json", "$schemas/$version.json").map(::File).first { it.isFile }
        val entities = JSONObject(file.readText()).getJSONObject("database").getJSONArray("entities")
        val connection = DriverManager.getConnection("jdbc:sqlite::memory:")
        connection.createStatement().use { statement ->
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                val table = entity.getString("tableName")
                val indices = entity.optJSONArray("indices")
                val sql = listOf(entity.getString("createSql")) +
                    (0 until (indices?.length() ?: 0)).map { indices!!.getJSONObject(it).getString("createSql") }
                sql.forEach { statement.execute(it.replace("\${TABLE_NAME}", table)) }
            }
        }
        return connection
    }

    private fun Connection.rows(sql: String): List<List<String?>> = createStatement().use { statement ->
        statement.executeQuery(sql).use { result ->
            buildList {
                while (result.next()) add((1..result.metaData.columnCount).map { result.getString(it) })
            }
        }
    }

    /** Name, type, NOT NULL, default and key position of each column; the column order does not matter to Room. */
    private fun Connection.columns(table: String) =
        rows("SELECT name, type, \"notnull\", dflt_value, pk FROM pragma_table_info('$table')").sortedBy { it[0] }

    private fun Connection.indices() =
        rows("SELECT name, tbl_name, sql FROM sqlite_master WHERE type = 'index' AND sql IS NOT NULL ORDER BY name")

    @Test
    fun versionOneBecomesVersionTwoAndKeepsTheTexts() =
        migrates(1, "'m1','t1','a1','100','Peer','body','OUTGOING','SENT','SIP_MESSAGE',5,1,''",
            VoipMessagesDatabase.ADD_SEND_ATTEMPT_SQL, "send_attempt_started", "0")

    @Test
    fun versionTwoBecomesVersionThreeAndKeepsTheTexts() =
        migrates(2, "'m1','t1','a1','100','Peer','body','OUTGOING','SENT','SIP_MESSAGE',5,1,'',1",
            VoipMessagesDatabase.ADD_COPY_ID_SQL, "copy_id", null)

    @Test
    fun versionThreeBecomesVersionFourMarksOldTextsAnnouncedAndKeepsTheTexts() {
        create(3).use { old ->
            create(4).use { fresh ->
                old.createStatement().use {
                    it.execute("INSERT INTO voip_messages VALUES ('m1','t1','a1','100','Peer','body','INCOMING','RECEIVED','SIP_SIMPLE',5,0,'',1,NULL)")
                    it.execute("INSERT INTO merged_conv_seq (source, source_id) VALUES ('sip', 't1')")
                }
                old.createStatement().use { it.execute(VoipMessagesDatabase.ADD_ANNOUNCED_SQL) }
                old.createStatement().use { it.execute("UPDATE voip_messages SET announced = 1 WHERE announced = 0") }
                val before = old.rows("SELECT id, is_read, announced FROM voip_messages").single()
                assertEquals(listOf("m1", "0", "1"), before)
                val columns = old.columns("voip_messages")
                assertTrue("announced column", columns.any { it[0] == "announced" })
                assertEquals(1, old.rows("SELECT * FROM merged_conv_seq").size)
                for (table in listOf("voip_messages", "merged_conv_seq")) {
                    assertEquals(fresh.columns(table), old.columns(table))
                }
                assertEquals(fresh.indices(), old.indices())
            }
        }
    }

    private fun migrates(from: Int, row: String, step: String, newColumn: String, newValue: String?) {
        create(from).use { old ->
            create(from + 1).use { fresh ->
                old.createStatement().use {
                    it.execute("INSERT INTO voip_messages VALUES ($row)")
                    it.execute("INSERT INTO merged_conv_seq (source, source_id) VALUES ('sip', 't1')")
                }
                val before = old.rows("SELECT * FROM voip_messages").single()

                old.createStatement().use { it.execute(step) }

                assertEquals(before + newValue, old.rows("SELECT * FROM voip_messages").single())
                assertEquals(1, old.rows("SELECT * FROM merged_conv_seq").size)
                assertTrue(fresh.columns("voip_messages").any { it[0] == newColumn })
                for (table in listOf("voip_messages", "merged_conv_seq")) {
                    assertEquals(fresh.columns(table), old.columns(table))
                }
                assertEquals(fresh.indices(), old.indices())
            }
        }
    }
}
