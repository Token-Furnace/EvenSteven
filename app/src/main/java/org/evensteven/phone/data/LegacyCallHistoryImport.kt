package org.evensteven.phone.data

import java.security.MessageDigest

/** The few SQL operations the import needs; Android, SQLCipher and JDBC (tests) implement it. */
interface ImportSql {
    fun exec(sql: String, vararg args: Any?)

    /** INTEGER columns arrive as Long, TEXT as String, NULL as null. */
    fun forEachRow(sql: String, block: (List<Any?>) -> Unit)
}

/** Why an import was refused. [message] never contains row data. */
class LegacyImportException(message: String) : Exception(message)

/**
 * Copies the pre-#851 plaintext call history (`evensteven.db`, any version) into
 * the encrypted store and proves the copy, all inside ONE transaction that the
 * caller owns. A crash or exception therefore leaves the store as it was, and a
 * later run starts over without duplicates.
 *
 * Old versions differ only by what they lack, so tables and columns are looked
 * up, not derived from `user_version` (lab builds reused version numbers):
 * v1 calls + favorites, v2 caller_labels, v3 name_source, v4 merged_call_seq,
 * v5 transcripts, v6 cause (some v5 lab builds had it too, with call_failures),
 * v7 screened_calls. Data this code does not know refuses the import instead of
 * being dropped silently.
 *
 * Usually the store is empty and rows keep their ids. If calls were recorded
 * after an earlier failed import, those newer rows move ABOVE the old ids: id is
 * the primary display order (#609), so old calls must stay below newer ones.
 *
 * Pure JVM so every old version is tested against real SQLite.
 */
object LegacyCallHistoryImport {

    /** [defaults]: columns that some old versions lack, with the SQL value to use then. */
    private class Table(
        val name: String,
        val key: String,
        val columns: List<String>,
        val defaults: Map<String, String> = emptyMap(),
        /** Rows a foreign key would reject; nothing can display them. */
        val filter: String? = null,
    )

    private const val HAS_CALL = "call_id IN (SELECT id FROM sip_call_logs)"

    private val CALLS = Table(
        "sip_call_logs", "id",
        listOf(
            "id", "remote_number", "remote_name", "account_id", "account_label",
            "direction", "timestamp_ms", "duration_sec", "name_source", "cause", "video",
        ),
        defaults = mapOf("name_source" to "'UNKNOWN'", "cause" to "NULL", "video" to "0"),
    )
    private val TRANSCRIPT_META = Table(
        "sip_call_transcript_meta", "call_id",
        listOf(
            "call_id", "requested", "actual", "fallback_reason", "evidence",
            "rtf_summary", "gap_count", "segment_count", "truncated",
        ),
        filter = HAS_CALL,
    )
    private val TRANSCRIPT_SEGMENTS = Table(
        "sip_call_transcript_segments", "call_id",
        listOf("call_id", "seq", "direction", "kind", "text", "t_ms", "end_ms"),
        filter = HAS_CALL,
    )
    private val MERGED_SEQ = Table("merged_call_seq", "seq", listOf("source", "source_id", "seq"))
    private val SCREENED = Table("screened_calls", "id", listOf("id", "transport", "timestamp_ms", "reason"))
    private val FAILURES = Table("call_failures", "id", listOf("id", "ended_at_ms", "chain_json", "transport"))
    private val FAVORITES = Table("favorites", "id", listOf("id", "name", "number", "pinned_line_key"))
    private val LABELS = Table("caller_labels", "number_key", listOf("number_key", "label", "updated_ms"))

    private val ALL = listOf(
        CALLS, TRANSCRIPT_META, TRANSCRIPT_SEGMENTS, MERGED_SEQ, SCREENED, FAILURES, FAVORITES, LABELS,
    )

    /**
     * Imports and verifies. Returns old rows per table (safe to log).
     * [skipCalls]: the user cleared the call history while the old file was
     * still waiting, so only favorites and labels may come back.
     */
    fun run(legacy: ImportSql, store: ImportSql, skipCalls: Boolean = false): Map<String, Long> {
        val present = legacyTables(legacy)
        if (present.isEmpty()) return emptyMap() // created, but never written
        checkReadable(legacy, present)

        // Parent and child ids change in separate statements below. SQLite
        // switches this pragma off again at COMMIT or ROLLBACK, so it cannot
        // leak into later writes on the same connection.
        store.exec("PRAGMA defer_foreign_keys = ON")
        val counts = LinkedHashMap<String, Long>()
        fun has(table: Table) = table.name in present

        if (!skipCalls) {
            pruneStoreOrphans(store)
            val callLimit = makeRoom(legacy, store, CALLS) { by ->
                store.exec("UPDATE sip_call_transcript_meta SET call_id = call_id + $by")
                store.exec("UPDATE sip_call_transcript_segments SET call_id = call_id + $by")
                store.exec(
                    "UPDATE merged_call_seq SET source_id = source_id + $by WHERE source = ?",
                    MergedSeqOrdering.SOURCE_SIP_CALL,
                )
            }
            for (table in listOf(CALLS, TRANSCRIPT_META, TRANSCRIPT_SEGMENTS).filter(::has)) {
                counts[table.name] = copyAndVerify(legacy, store, table, callLimit)
            }
            if (has(MERGED_SEQ) && legacy.long("SELECT COUNT(*) FROM merged_call_seq") > 0) {
                val seqLimit = makeRoom(legacy, store, MERGED_SEQ) {}
                // A system-log call known to both keeps its older position.
                counts[MERGED_SEQ.name] = copyAndVerify(legacy, store, MERGED_SEQ, seqLimit) { row ->
                    store.exec("DELETE FROM merged_call_seq WHERE source = ? AND source_id = ?", row[0], row[1])
                }
            } else {
                // No old order to keep: the next refresh orders old and new calls together.
                store.exec("DELETE FROM merged_call_seq")
            }
            for (table in listOf(SCREENED, FAILURES).filter(::has)) {
                val limit = makeRoom(legacy, store, table) {}
                counts[table.name] = copyAndVerify(legacy, store, table, limit)
            }
        }
        if (has(FAVORITES)) counts[FAVORITES.name] = importFavorites(legacy, store)
        if (has(LABELS)) counts[LABELS.name] = importLabels(legacy, store)
        return counts
    }

    /**
     * Store rows that reference a call id which no longer exists can never be
     * displayed. They would also collide with the old ids the import brings
     * back: a transcript PK failure, a deferred-FK failure at commit, or - worse -
     * an orphan silently adopted by an unrelated imported call. Same rule as
     * the old-side filter ([HAS_CALL]); only undisplayable rows are removed.
     */
    private fun pruneStoreOrphans(store: ImportSql) {
        for (table in listOf(TRANSCRIPT_META, TRANSCRIPT_SEGMENTS)) {
            store.exec("DELETE FROM ${table.name} WHERE call_id NOT IN (SELECT id FROM sip_call_logs)")
        }
        store.exec(
            "DELETE FROM merged_call_seq WHERE source = ? AND source_id NOT IN (SELECT id FROM sip_call_logs)",
            MergedSeqOrdering.SOURCE_SIP_CALL,
        )
    }

    private fun legacyTables(legacy: ImportSql): Set<String> {
        val names = LinkedHashSet<String>()
        legacy.forEachRow(
            "SELECT name FROM sqlite_master WHERE type = 'table'" +
                " AND name NOT LIKE 'sqlite\\_%' ESCAPE '\\' AND name <> 'android_metadata'",
        ) { names.add(it[0] as String) }
        return names
    }

    private fun checkReadable(legacy: ImportSql, present: Set<String>) {
        var health: Any? = null
        legacy.forEachRow("PRAGMA quick_check(1)") { health = it[0] }
        if (health != "ok") throw LegacyImportException("old database is damaged")
        if (CALLS.name !in present) throw LegacyImportException("no call table")
        for (name in present) {
            val table = ALL.firstOrNull { it.name == name }
            if (table == null) {
                if (legacy.long("SELECT COUNT(*) FROM ${quoted(name)}") > 0) {
                    throw LegacyImportException("unknown table with data")
                }
                continue
            }
            val columns = columnsOf(legacy, name)
            if ((table.columns - columns - table.defaults.keys).isNotEmpty()) {
                throw LegacyImportException("$name lacks a column")
            }
            for (extra in columns - table.columns.toSet()) {
                if (legacy.long("SELECT COUNT(*) FROM $name WHERE ${quoted(extra)} IS NOT NULL") > 0) {
                    throw LegacyImportException("$name has an unknown column with data")
                }
            }
        }
    }

    /**
     * Moves rows already in the store above every id the old database ever used,
     * and returns that limit: afterwards key <= limit means "imported".
     */
    private fun makeRoom(legacy: ImportSql, store: ImportSql, table: Table, moveReferences: (Long) -> Unit): Long {
        val limit = maxOf(highestKey(legacy, table), highestKey(store, table))
        if (store.long("SELECT COUNT(*) FROM ${table.name}") > 0) {
            store.exec("UPDATE ${table.name} SET ${table.key} = ${table.key} + $limit")
            moveReferences(limit)
        }
        raiseSequence(store, table, limit)
        return limit
    }

    /** Highest key ever given out, deleted rows included (AUTOINCREMENT, never reused). */
    private fun highestKey(sql: ImportSql, table: Table): Long = maxOf(
        if (columnsOf(sql, table.name).isEmpty()) 0L
        else sql.long("SELECT COALESCE(MAX(${table.key}), 0) FROM ${table.name}"),
        sql.long("SELECT COALESCE(MAX(seq), 0) FROM sqlite_sequence WHERE name = '${table.name}'"),
    )

    private fun raiseSequence(store: ImportSql, table: Table, atLeast: Long) {
        val next = maxOf(atLeast, highestKey(store, table))
        store.exec("DELETE FROM sqlite_sequence WHERE name = ?", table.name)
        store.exec("INSERT INTO sqlite_sequence (name, seq) VALUES (?, ?)", table.name, next)
    }

    private fun copyAndVerify(
        legacy: ImportSql,
        store: ImportSql,
        table: Table,
        limit: Long,
        beforeInsert: (List<Any?>) -> Unit = {},
    ): Long {
        val available = columnsOf(legacy, table.name)
        val order = " ORDER BY ${table.key}" + if ("seq" in table.columns) ", seq" else ""
        val old = "SELECT " +
            table.columns.joinToString { if (it in available) it else table.defaults.getValue(it) } +
            " FROM ${table.name}" + (table.filter?.let { " WHERE $it" } ?: "") + order
        val insert = insertSql(table)
        legacy.forEachRow(old) { row ->
            beforeInsert(row)
            store.exec(insert, *row.toTypedArray())
        }
        val expected = digest(legacy, old)
        val actual = digest(
            store,
            "SELECT ${table.columns.joinToString()} FROM ${table.name} WHERE ${table.key} <= $limit$order",
        )
        if (expected != actual) throw LegacyImportException("${table.name}: copy differs from the original")
        return expected.first
    }

    /** Row count and SHA-256 over every value, with type and length so values cannot run together. */
    private fun digest(sql: ImportSql, query: String): Pair<Long, String> {
        val sha = MessageDigest.getInstance("SHA-256")
        var rows = 0L
        sql.forEachRow(query) { row ->
            rows++
            for (value in row) {
                val text = value?.toString().orEmpty()
                sha.update("${value?.javaClass?.simpleName}:${text.length}:$text;".toByteArray())
            }
        }
        return rows to sha.digest().joinToString("") { "%02x".format(it) }
    }

    /** A favorite the user has already added again (same number) wins over the old one. */
    private fun importFavorites(legacy: ImportSql, store: ImportSql): Long {
        val before = rows(store, FAVORITES)
        val old = rows(legacy, FAVORITES)
        val known = before.map { canonicalFavoriteNumber(it[2] as String) }.toSet()
        val wanted = old.filter { canonicalFavoriteNumber(it[2] as String) !in known }
        // Ids are only row handles here; new ones are given when some are taken.
        val keepIds = before.isEmpty()
        if (keepIds) raiseSequence(store, FAVORITES, highestKey(legacy, FAVORITES))
        wanted.forEach { store.exec(insertSql(FAVORITES), if (keepIds) it[0] else null, it[1], it[2], it[3]) }

        fun content(list: List<List<Any?>>) = list.map { it.drop(1) }.groupingBy { it }.eachCount()
        if (content(rows(store, FAVORITES)) != content(before + wanted)) {
            throw LegacyImportException("favorites: copy differs from the original")
        }
        return old.size.toLong()
    }

    /** A label the user has already set again wins over the old one. */
    private fun importLabels(legacy: ImportSql, store: ImportSql): Long {
        val before = rows(store, LABELS)
        val old = rows(legacy, LABELS)
        val known = before.map { it[0] }.toSet()
        val wanted = old.filter { it[0] !in known }
        wanted.forEach { store.exec(insertSql(LABELS), *it.toTypedArray()) }
        if (rows(store, LABELS).toSet() != (before + wanted).toSet()) {
            throw LegacyImportException("caller_labels: copy differs from the original")
        }
        return old.size.toLong()
    }

    private fun insertSql(table: Table): String =
        "INSERT INTO ${table.name} (${table.columns.joinToString()})" +
            " VALUES (${table.columns.joinToString { "?" }})"

    private fun rows(sql: ImportSql, table: Table): List<List<Any?>> = buildList {
        sql.forEachRow("SELECT ${table.columns.joinToString()} FROM ${table.name}") { add(it) }
    }

    private fun columnsOf(sql: ImportSql, table: String): List<String> = buildList {
        sql.forEachRow("PRAGMA table_info($table)") { add(it[1] as String) }
    }

    private fun quoted(name: String) = "\"" + name.replace("\"", "\"\"") + "\""

    private fun ImportSql.long(query: String): Long {
        var value = 0L
        forEachRow(query) { value = it[0] as Long }
        return value
    }
}
