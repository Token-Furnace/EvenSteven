package org.evensteven.phone.data

import java.nio.file.Files
import java.sql.Connection
import java.sql.DriverManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * #833 cellular failure persistence store shape: the real companion schema and
 * the bounded-keep trim, executed against a JDBC sqlite mirror (the repository
 * itself is an Android SQLiteOpenHelper this JVM harness cannot instantiate).
 */
class CallFailuresStoreTest {

    private var path: java.nio.file.Path? = null
    private var connection: Connection? = null

    @Before
    fun setUp() {
        Class.forName("org.sqlite.JDBC")
        path = Files.createTempFile("call-failures", ".db")
        connection = DriverManager.getConnection("jdbc:sqlite:${path!!}").also { conn ->
            conn.createStatement().use { stmt -> stmt.execute(UnifiedCallLogRepository.CALL_FAILURES_SCHEMA) }
        }
    }

    @After
    fun tearDown() {
        runCatching { connection?.close() }
        connection = null
        path?.let { runCatching { Files.deleteIfExists(it) } }
    }

    private fun db(): Connection = checkNotNull(connection)

    private fun count(): Int =
        db().createStatement().use { stmt ->
            stmt.executeQuery("SELECT COUNT(*) FROM call_failures").use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }

    @Test
    fun schemaAcceptsCellularCaptureWithoutTransportAndTrimsToNewestFifty() {
        db().createStatement().use { stmt ->
            (1..60).forEach { i ->
                stmt.execute(
                    "INSERT INTO call_failures (ended_at_ms, chain_json) VALUES" +
                        " (${1_700_000_000_000L + i}, '{\"v\":1,\"telecomCode\":$i}')"
                )
            }
        }
        assertEquals(60, count())
        db().createStatement().use { stmt -> stmt.execute(UnifiedCallLogRepository.CALL_FAILURES_TRIM) }
        assertEquals(50, count())
        val kept = db().createStatement().use { stmt ->
            stmt.executeQuery("SELECT id FROM call_failures ORDER BY id").use { rs ->
                buildList { while (rs.next()) add(rs.getLong(1)) }
            }
        }
        assertEquals((11L..60L).toList(), kept)
        // transport kept its CELLULAR default on every stored row.
        val transports = db().createStatement().use { stmt ->
            stmt.executeQuery("SELECT DISTINCT transport FROM call_failures").use { rs ->
                buildList {
                    while (rs.next()) add(rs.getString(1))
                }
            }
        }
        assertEquals(listOf("CELLULAR"), transports)
    }
}
