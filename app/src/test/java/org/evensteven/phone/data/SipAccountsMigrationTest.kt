package org.evensteven.phone.data

import org.evensteven.phone.eventlog.accounts.SipAccountsDatabase
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.sql.Connection
import java.sql.DriverManager

/**
 * Issue #1462 acceptance 1 (Room leg): an existing account loads with the
 * voicemail field empty and nothing else changed across the v1 -> v2 upgrade.
 * Schema-driven like VoipMessagesMigrationTest; no Android runtime needed.
 */
class SipAccountsMigrationTest {

    private val schemas = "eventlog/schemas/org.evensteven.phone.eventlog.accounts.SipAccountsDatabase"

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

    private fun Connection.columns(table: String) =
        rows("SELECT name, type, \"notnull\", dflt_value, pk FROM pragma_table_info('$table')").sortedBy { it[0] }

    @Test
    fun versionOneBecomesVersionTwoAccountKeepsFieldsVoicemailEmpty() {
        create(1).use { old ->
            create(2).use { fresh ->
                val cols = old.rows("SELECT name FROM pragma_table_info('sip_accounts')")
                    .map { it[0].orEmpty() }
                val values = cols.map { name ->
                    when (name) {
                        "id" -> "'old-line-1'"
                        "display_name" -> "'Old Line'"
                        "username" -> "'alice'"
                        "password" -> "''"
                        "domain" -> "'example.invalid'"
                        "port" -> "5060"
                        "register_expiry_sec" -> "180"
                        "keep_alive_interval_sec" -> "25"
                        "enabled" -> "1"
                        "video_enabled" -> "1"
                        else -> {
                            when {
                                name.endsWith("_port") -> "NULL"
                                name.contains("password") || name.contains("username") ||
                                    name.contains("host") || name.contains("realm") ||
                                    name.contains("proxy") -> "''"
                                name.endsWith("_sec") || name.contains("count") -> "0"
                                else -> {
                                    when (name) {
                                        "caller_id_name", "auth_username", "outbound_proxy",
                                        "signaling_proxy_host", "signaling_proxy_username",
                                        "signaling_proxy_password", "turn_relay_host",
                                        "turn_relay_username", "turn_relay_password",
                                        "turn_relay_realm" -> "''"
                                        "signaling_proxy_type", "transport", "preset",
                                        "media_encryption", "media_relay_policy",
                                        "turn_relay_transport" -> "'NONE'"
                                        else -> "''"
                                    }
                                }
                            }
                        }
                    }
                }.joinToString(", ")
                old.createStatement().use {
                    it.execute("INSERT INTO sip_accounts VALUES ($values)")
                }
                val before = old.rows("SELECT * FROM sip_accounts").single()

                old.createStatement().use { it.execute(SipAccountsDatabase.ADD_VOICEMAIL_NUMBER_SQL) }

                val after = old.rows("SELECT * FROM sip_accounts").single()
                assertEquals(before.size + 1, after.size)
                assertEquals(before + "", after)
                assertEquals("", after.last())
                val freshColumns = fresh.columns("sip_accounts")
                val oldColumns = old.columns("sip_accounts")
                assertEquals(freshColumns.size, oldColumns.size)
                for (i in freshColumns.indices) {
                    assertEquals(freshColumns[i][0].orEmpty(), oldColumns[i][0].orEmpty())
                }
                assertTrue(oldColumns.any { it[0].orEmpty() == "voicemail_number" })
            }
        }
    }
}
