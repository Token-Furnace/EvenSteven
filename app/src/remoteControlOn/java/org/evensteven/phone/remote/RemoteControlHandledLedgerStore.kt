package org.evensteven.phone.remote

import android.util.Log
import org.evensteven.remotecontrol.HandledCommandKind
import org.evensteven.remotecontrol.HandledCommandRecord
import org.evensteven.remotecontrol.HandledCommandStore
import org.evensteven.remotecontrol.HandledCommandStoreUnavailableException
import java.io.File
import java.io.FileOutputStream

/**
 * #854 file-backed handled-command ledger store: identifiers only, never reply
 * bytes (replies can embed screen PII). Canonical file:
 *   filesDir/remote-control/handled-ledger.json
 *   {"records":[{"kind":"nonce","keyId":"...","id":"...","fingerprintDigest":"...|null","expiresAtWallMs":123}]}
 *
 * Write path is atomic tmp + fsync + rename (precedent: authorized_keys.json
 * provisioning, RemoteControlKeyStore.kt:20-21) with owner-only 0600-style
 * permissions where the platform File API allows; a crash mid-write can only
 * lose the tmp file, never corrupt the ledger (rename is atomic on the same
 * directory/filesystem).
 *
 * Fail-closed load (#854): a MISSING or truly EMPTY (0-byte) ledger file is a
 * legitimate boot state and loads as empty; anything the strict parser cannot
 * prove intact (truncated JSON, whitespace-only text, unknown record fields,
 * IO error other than a raced deletion) throws
 * [org.evensteven.remotecontrol.HandledCommandStoreUnavailableException] instead
 * of degrading to empty. The guard catches it at seed time and refuses accepts
 * until the file is repaired and the process restarts, so startServer still
 * never crashes on a bad ledger — it binds and refuses instead.
 */
class RemoteControlHandledLedgerStore(private val filesDir: File) : HandledCommandStore {

    private val jsonFile: File = File(File(filesDir, DIR_NAME), JSON_FILE_NAME)

    /** Host-side-unit-test-safe log: android.util.Log stubs throw off-device (#854). */
    private fun logw(message: String) {
        runCatching { Log.w(TAG, message) }
    }

    override fun loadRecords(): List<HandledCommandRecord> {
        // Absent file: legitimate boot, proceed empty (#854). A raced deletion
        // between isFile and read is ENOENT: same legitimate-empty outcome.
        if (!jsonFile.isFile) return emptyList()
        val text: String
        try {
            text = jsonFile.readText()
        } catch (_: java.io.FileNotFoundException) {
            return emptyList()
        } catch (e: Throwable) {
            logw("handled_ledger_read result=fail-unavailable file=${jsonFile.name}")
            throw HandledCommandStoreUnavailableException("handled ledger read failed", e)
        }
        // Truly empty (0-byte) file: legitimate boot state, proceed empty (#854).
        if (text.isEmpty()) return emptyList()
        // Whitespace-only text is NOT empty: the canonical empty ledger is
        // {"records":[]}, so anything non-empty the strict parser cannot prove
        // intact is corrupt and refuses instead of seeding a silent empty ledger.
        if (text.isBlank()) {
            logw("handled_ledger_parse result=fail-unavailable reason=whitespace_only file=${jsonFile.name}")
            throw HandledCommandStoreUnavailableException("handled ledger file is whitespace-only")
        }
        try {
            return parseLedger(text)
        } catch (e: HandledCommandStoreUnavailableException) {
            logw("handled_ledger_parse result=fail-unavailable file=${jsonFile.name}")
            throw e
        } catch (e: Throwable) {
            logw("handled_ledger_parse result=fail-unavailable file=${jsonFile.name}")
            throw HandledCommandStoreUnavailableException("handled ledger parse failed", e)
        }
    }

    override fun saveRecords(records: List<HandledCommandRecord>) {
        val dir = jsonFile.parentFile ?: return
        runCatching { dir.mkdirs() }
        if (!dir.isDirectory) {
            Log.w(TAG, "handled_ledger_write result=fail-no_dir")
            return
        }
        // Defensive bound: the guard caps ledgers at maxNonceEntries+maxIdempotencyEntries
        // records; never serialize beyond MAX_SERIALIZED even if caps were raised.
        val bounded = if (records.size > MAX_SERIALIZED) {
            Log.w(TAG, "handled_ledger_write result=truncated size=${records.size}")
            records.takeLast(MAX_SERIALIZED)
        } else records
        val payload = renderLedger(bounded).toByteArray(Charsets.UTF_8)
        val tmp = File(dir, JSON_FILE_NAME + ".tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(payload)
                out.flush()
                out.channel.force(true) // fsync before rename
            }
            // Owner-only 0600-style: clear every class first, then grant owner rw.
            tmp.setReadable(false, false)
            tmp.setReadable(true, true)
            tmp.setWritable(false, false)
            tmp.setWritable(true, true)
            tmp.setExecutable(false, false)
            if (!tmp.renameTo(jsonFile)) {
                Log.w(TAG, "handled_ledger_write result=fail-rename")
                tmp.delete()
                return
            }
            // Best-effort owner-only permissions on the renamed ledger file.
            runCatching {
                jsonFile.setReadable(false, false)
                jsonFile.setReadable(true, true)
                jsonFile.setWritable(false, false)
                jsonFile.setWritable(true, true)
                jsonFile.setExecutable(false, false)
            }
        } catch (_: Throwable) {
            Log.w(TAG, "handled_ledger_write result=fail-best_effort")
            runCatching { tmp.delete() }
        }
    }

    // ------------------------------------------------------------------
    // Minimal strict JSON for exactly this schema (dependency-free, mirrors
    // RemoteControlKeyStore.JsonScanner style; org.json is test-only in app).
    // ------------------------------------------------------------------

    private fun renderLedger(records: List<HandledCommandRecord>): String {
        val sb = StringBuilder()
        sb.append("{\"records\":[")
        var first = true
        for (r in records) {
            if (!first) sb.append(',')
            first = false
            sb.append("{\"kind\":\"").append(r.kind.name.lowercase()).append('"')
            sb.append(",\"keyId\":").append(quote(r.keyId))
            sb.append(",\"id\":").append(quote(r.id))
            r.fingerprintDigest?.let { sb.append(",\"fingerprintDigest\":").append(quote(it)) }
                ?: sb.append(",\"fingerprintDigest\":null")
            sb.append(",\"expiresAtWallMs\":").append(r.expiresAtWallMs)
            sb.append('}')
        }
        sb.append("]}")
        return sb.toString()
    }

    private fun quote(value: String): String {
        val sb = StringBuilder(value.length + 2)
        sb.append('"')
        for (c in value) {
            when {
                c == '"' -> sb.append("\\\"")
                c == '\\' -> sb.append("\\\\")
                c == '\b' -> sb.append("\\b")
                c == '\u000C' -> sb.append("\\f")
                c == '\n' -> sb.append("\\n")
                c == '\r' -> sb.append("\\r")
                c == '\t' -> sb.append("\\t")
                c < ' ' -> {
                    sb.append("\\u00")
                    sb.append(HEX[(c.code shr 4) and 0xF])
                    sb.append(HEX[c.code and 0xF])
                }
                else -> sb.append(c)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    private fun parseLedger(text: String): List<HandledCommandRecord> {
        val s = LedgerScanner(text)
        // Fail-closed (#854): every structural failure is CORRUPT and throws instead
        // of degrading to an empty ledger; only a fully proven intact document
        // (including the canonical empty ledger {"records":[]}) returns.
        if (!s.expect('{')) throw parseFailed(s)
        if (!s.expectKey("records")) throw parseFailed(s)
        if (!s.expect(':')) throw parseFailed(s)
        if (!s.expect('[')) throw parseFailed(s)
        val out = ArrayList<HandledCommandRecord>()
        s.skipWs()
        if (s.peek() == ']') {
            s.expect(']')
            if (!s.expect('}')) throw parseFailed(s)
            if (!s.atEnd()) throw parseFailed(s)
            return out // legitimately empty ledger, proven intact
        }
        while (true) {
            val rec = parseRecord(s) ?: throw parseFailed(s)
            out += rec
            s.skipWs()
            if (s.expect(']')) {
                if (!s.expect('}')) throw parseFailed(s)
                if (!s.atEnd()) throw parseFailed(s)
                return out
            }
            if (!s.expect(',')) throw parseFailed(s)
        }
    }

    private fun parseFailed(s: LedgerScanner): HandledCommandStoreUnavailableException =
        HandledCommandStoreUnavailableException("handled ledger parse failed at offset ${s.i}")

    private fun parseRecord(s: LedgerScanner): HandledCommandRecord? {
        if (!s.expect('{')) return null
        var kind: HandledCommandKind? = null
        var keyId: String? = null
        var id: String? = null
        var digest: String? = null
        var expires: Long? = null
        s.skipWs()
        if (s.peek() == '}') return null
        val seenFields = HashSet<String>()
        while (true) {
            val key = s.parseKey() ?: return null
            if (!seenFields.add(key)) return null // duplicate field: corrupt
            s.skipWs()
            if (!s.expect(':')) return null
            s.skipWs()
            when (key) {
                "kind" -> {
                    val k = s.parseString() ?: return null
                    kind = HandledCommandKind.entries.firstOrNull { it.name.lowercase() == k }
                        ?: return null
                }
                "keyId" -> keyId = s.parseString() ?: return null
                "id" -> id = s.parseString() ?: return null
                "fingerprintDigest" -> {
                    s.skipWs()
                    digest = if (s.peek() == 'n') { if (!s.consumeLiteral("null")) return null; null }
                    else s.parseString() ?: return null
                }
                "expiresAtWallMs" -> expires = s.parseLong() ?: return null
                else -> return null
            }
            s.skipWs()
            if (s.expect('}')) break
            if (!s.expect(',')) return null
        }
        val k = kind ?: return null
        val kv = keyId ?: return null
        val rv = id ?: return null
        val ev = expires ?: return null
        return HandledCommandRecord(k, kv, rv, digest, ev)
    }

    private class LedgerScanner(private val s: String) {
        var i = 0
        fun skipWs() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun atEnd(): Boolean { skipWs(); return i >= s.length }
        fun peek(): Char = if (i < s.length) s[i] else '\u0000'
        fun expect(c: Char): Boolean {
            skipWs()
            if (i < s.length && s[i] == c) { i++; return true }
            return false
        }
        fun expectKey(key: String): Boolean {
            skipWs()
            if (!consumeLiteral("\"")) return false
            val start = i
            while (i < s.length && s[i] != '"') i++
            if (i >= s.length) return false
            val got = s.substring(start, i)
            i++ // closing quote
            return got == key
        }
        fun parseKey(): String? {
            skipWs()
            if (!consumeLiteral("\"")) return null
            val start = i
            while (i < s.length && s[i] != '"') i++
            if (i >= s.length) return null
            val got = s.substring(start, i)
            i++
            return got
        }
        fun parseString(): String? {
            skipWs()
            if (!consumeLiteral("\"")) return null
            val sb = StringBuilder()
            while (true) {
                if (i >= s.length) return null
                val c = s[i++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> {
                        if (i >= s.length) return null
                        when (val e = s[i++]) {
                            '"', '\\', '/' -> sb.append(e)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (i + 4 > s.length) return null
                                sb.append(s.substring(i, i + 4).toInt(16).toChar())
                                i += 4
                            }
                            else -> return null
                        }
                    }
                    else -> {
                        if (c.code <= 0x1F) return null
                        sb.append(c)
                    }
                }
            }
        }
        fun parseLong(): Long? {
            skipWs()
            val start = i
            if (i < s.length && s[i] == '-') i++
            val ds = i
            while (i < s.length && s[i].isDigit()) i++
            if (i == ds) return null
            return s.substring(start, i).toLongOrNull()
        }
        fun consumeLiteral(lit: String): Boolean {
            if (s.regionMatches(i, lit, 0, lit.length)) { i += lit.length; return true }
            return false
        }
    }

    companion object {
        private const val TAG = "RemoteControlHandledLedger"
        const val JSON_FILE_NAME = "handled-ledger.json"
        const val DIR_NAME = "remote-control"
        const val MAX_SERIALIZED: Int = 100_000
        private val HEX = "0123456789abcdef".toCharArray()
    }
}
