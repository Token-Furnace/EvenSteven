package org.evensteven.phone.service

import java.io.File
import java.nio.file.Files
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import org.evensteven.phone.data.CallHistorySchema
import org.evensteven.phone.data.CallTranscriptTables
import org.evensteven.phone.data.HistoryRow
import org.evensteven.phone.data.HistorySql
import org.evensteven.phone.data.NearWriteUpQueue
import org.evensteven.phone.data.PendingNearAudio
import org.evensteven.phone.model.CaptionDirection
import org.evensteven.phone.model.CaptionKind
import org.evensteven.phone.model.CaptionSegment
import org.evensteven.phone.model.ClosedTranscript
import org.evensteven.phone.model.NearWriteUp
import org.evensteven.phone.model.WriteUpFailure
import org.evensteven.phone.model.WriteUpInfo

/** The shipped SQL on a plain SQLite. */
internal class JdbcHistorySql(private val db: Connection) : HistorySql {
    private var depth = 0

    private fun PreparedStatement.bind(args: Array<out Any?>) =
        apply { args.forEachIndexed { i, value -> setObject(i + 1, value) } }

    override fun exec(sql: String, vararg args: Any?) {
        db.prepareStatement(sql).use { it.bind(args).executeUpdate() }
    }

    override fun <T> query(sql: String, vararg args: Any, row: (HistoryRow) -> T): List<T> =
        db.prepareStatement(sql).use { statement ->
            statement.bind(args).executeQuery().use { result ->
                val current = JdbcRow(result)
                buildList { while (result.next()) add(row(current)) }
            }
        }

    override fun <T> transaction(block: () -> T): T {
        if (depth > 0) return block()
        depth++
        db.autoCommit = false
        try {
            return block().also { db.commit() }
        } catch (e: Throwable) {
            db.rollback()
            throw e
        } finally {
            db.autoCommit = true
            depth--
        }
    }

    private class JdbcRow(private val result: ResultSet) : HistoryRow {
        override fun text(column: Int): String? = result.getString(column + 1)
        override fun long(column: Int): Long? = result.getLong(column + 1).takeUnless { result.wasNull() }
    }
}

/** Everything of the write-up except Android: history, files, key, clock, heat, calls and engine. */
internal class NearWriteUpFixture : AutoCloseable {
    private val root: File = Files.createTempDirectory("near-audio").toFile()
    val dir = File(root, "nearaudio")
    private val db: Connection = DriverManager.getConnection("jdbc:sqlite:${File(root, "history.db")}").also { conn ->
        conn.createStatement().use { statement ->
            statement.execute("PRAGMA foreign_keys = ON")
            (CallHistorySchema.CREATE_ALL + CallHistorySchema.NEAR_WRITE_UP).forEach(statement::execute)
        }
    }
    val sql = JdbcHistorySql(db)
    val tables = CallTranscriptTables(sql)

    /** Thrown by the next change of the history, after or before it was made: the app dies there. */
    var dieBefore: String? = null
    var dieAfter: String? = null
    var historyReadable = true

    val queue = object : NearWriteUpQueue {
        private fun <T> step(name: String, block: () -> T): T {
            if (dieBefore == name) throw Killed()
            return block().also { if (dieAfter == name) throw Killed() }
        }

        override fun pending() = if (historyReadable) tables.pending() else null
        override fun bind(callId: Long, audioId: String, startMs: Long, nowMs: Long, side: CaptionDirection) =
            step("bind") { tables.bind(callId, audioId, startMs, nowMs, side) }
        override fun seal(callId: Long, endMs: Long) = step("seal") { tables.seal(callId, endMs) }
        override fun setAttempts(callId: Long, attempts: Int) = tables.setAttempts(callId, attempts)
        override fun addPart(
            from: PendingNearAudio,
            nextFrame: Int,
            resumeMs: Long,
            segments: List<CaptionSegment>,
            last: Boolean,
        ) = step("addPart") { tables.addPart(from, nextFrame, resumeMs, segments, last) }
        override fun giveUp(callId: Long, failure: WriteUpFailure?) =
            step("giveUp") { tables.giveUp(callId, failure) }
        override fun forget(callId: Long) = step("forget") { tables.forget(callId) }
    }

    /** An Error, so that no `catch (e: Exception)` of the code under test survives it. */
    class Killed : Error()

    var key: ByteArray? = ByteArray(32) { it.toByte() }
    var now = 1_000_000L
    var free = Long.MAX_VALUE
    var maxBytes = NearAudioFiles.MAX_BYTES
    var inCall = false
    var hot = false
    var batteryLow = false
    var queued = 0
    var engine: NearWriteUpEngine? = EchoEngine()

    var files = newFiles()
    var runner = newRunner()

    private fun newFiles() = NearAudioFiles(
        dir = dir, key = { key }, queue = queue, nowMs = { now }, freeBytes = { free }, maxBytes = maxBytes,
        onQueued = { queued++ },
    )

    private fun newRunner() = NearWriteUpRunner(
        files = files,
        queue = queue,
        engine = { engine },
        inCall = { inCall },
        hot = { hot },
        batteryLow = { batteryLow },
        nowMs = { now },
    )

    /** The process is gone: only the disk is left. */
    fun restart() {
        dieBefore = null
        dieAfter = null
        files = newFiles()
        runner = newRunner()
        files.sweep()
    }

    fun addCall(): Long {
        sql.exec(
            "INSERT INTO sip_call_logs (remote_number, remote_name, account_id, account_label, direction," +
                " timestamp_ms, duration_sec) VALUES ('+15550100', 'Pat', 'a', 'A', 'INCOMING', 1, 60)",
        )
        return sql.query("SELECT MAX(id) FROM sip_call_logs") { it.long(0)!! }.single()
    }

    fun deleteCall(id: Long) = sql.exec("DELETE FROM sip_call_logs WHERE id = ?", id)

    /** One second per number, all samples of a second having that value. */
    fun NearAudioWriter.speak(vararg seconds: Int, fromMs: Long = 0) = seconds.forEachIndexed { i, value ->
        append(fromMs + i * 1000L, ShortArray(NearAudioFormat.SAMPLE_RATE) { value.toShort() })
    }

    /** A call with saved audio that waits for its write-up. */
    fun savedCall(
        vararg seconds: Int,
        far: ClosedTranscript? = null,
        side: CaptionDirection = CaptionDirection.NEAR,
    ): Long {
        val writer = checkNotNull(files.open("call", side))
        writer.speak(*seconds)
        val id = addCall()
        far?.let { tables.attach(id, it) }
        writer.commit(id)
        return id
    }

    fun audio(): List<File> = dir.listFiles().orEmpty().toList()
    fun state(id: Long) = tables.states()[id]?.state ?: NearWriteUp.NONE
    fun info(id: Long): WriteUpInfo = tables.states()[id] ?: WriteUpInfo(NearWriteUp.NONE)

    /** The cancel of [NearWriteUps.cancel], on the same steps the runner uses. */
    fun cancel(id: Long) = runner.cancel(id)
    fun lines(id: Long): List<String> = tables.read(id)?.segments.orEmpty().map {
        val text = if (it.kind == CaptionKind.GAP) "gap-${it.endMs}" else it.text
        "${it.direction} ${it.tMs} $text"
    }

    override fun close() {
        db.close()
        root.deleteRecursively()
    }

    companion object {
        fun far(tMs: Long, text: String) =
            CaptionSegment(0, CaptionDirection.FAR, CaptionKind.FINAL, text, tMs)

        fun farGap(tMs: Long, endMs: Long) =
            CaptionSegment(0, CaptionDirection.FAR, CaptionKind.GAP, "", tMs, endMs)
    }
}

/** Writes each second as "w<value>"; [onSecond] runs before each one. */
internal class EchoEngine(private val onSecond: (Int) -> Unit = {}) : NearWriteUpEngine {
    val heard = mutableListOf<Int>()

    override fun transcribe(audio: Sequence<TimedPcm>, cancelled: () -> Boolean): WriteUpResult {
        val lines = mutableListOf<WriteUpLine>()
        for (pcm in audio) {
            val value = pcm.samples.first().toInt()
            onSecond(value)
            if (cancelled()) return WriteUpResult.Cancelled
            heard += value
            lines += WriteUpLine(pcm.tMs, "w$value")
        }
        return WriteUpResult.Done(lines)
    }
}
