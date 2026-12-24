package org.evensteven.phone.messaging

import java.io.File
import org.junit.Assert.assertTrue

/** The SQL of `VoipMessageDao` as it is in the source, for tests that run it in a plain SQLite. */
internal object VoipMessageDaoSql {

    val source: String = listOf(
        File("../eventlog/src/main/kotlin/org/evensteven/phone/eventlog/messages/VoipMessageDao.kt"),
        File("eventlog/src/main/kotlin/org/evensteven/phone/eventlog/messages/VoipMessageDao.kt"),
    ).first { it.exists() }.readText()

    /** The live SQL of one DAO method, read from the @Query annotation source. */
    fun of(funName: String): String {
        val funIdx = source.indexOf("fun $funName(")
        assertTrue("DAO method $funName missing", funIdx >= 0)
        val start = source.lastIndexOf("@Query(", funIdx)
        assertTrue("@Query for $funName missing", start >= 0)
        var i = start + "@Query(".length
        var depth = 1
        val out = StringBuilder()
        while (i < source.length && depth > 0) {
            when {
                source.startsWith("\"\"\"", i) -> {
                    val end = source.indexOf("\"\"\"", i + 3)
                    out.append(source.substring(i + 3, end))
                    i = end + 3
                }
                source[i] == '"' -> {
                    var j = i + 1
                    while (j < source.length && source[j] != '"') {
                        if (source[j] == '\\') j++ // our queries carry no escapes, but stay honest
                        out.append(source[j])
                        j++
                    }
                    i = j + 1
                }
                source[i] == '(' -> { depth++; i++ }
                source[i] == ')' -> { depth--; i++ }
                else -> i++
            }
        }
        val sql = out.toString().trim()
        assertTrue("$funName SQL must not be empty", sql.isNotEmpty())
        return sql
    }

    /** Binds the named Room parameters for the mirror (strings quoted, numbers raw). */
    fun bind(sql: String, params: Map<String, String>): String =
        Regex(":([A-Za-z_]+)").replace(sql) { m ->
            params[m.groupValues[1]] ?: error("no mirror binding for ${m.value}")
        }
}
