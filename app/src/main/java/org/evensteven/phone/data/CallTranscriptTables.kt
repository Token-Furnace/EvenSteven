package org.evensteven.phone.data

import org.evensteven.phone.model.CaptionDirection
import org.evensteven.phone.model.CaptionKind
import org.evensteven.phone.model.CaptionSegment
import org.evensteven.phone.model.ClosedTranscript
import org.evensteven.phone.model.NearWriteUp
import org.evensteven.phone.model.TranscriptMeta
import org.evensteven.phone.model.WriteUpFailure
import org.evensteven.phone.model.WriteUpInfo

/** The little SQL the transcript tables need, so that unit tests run the same statements on a plain SQLite. */
interface HistorySql {
    fun exec(sql: String, vararg args: Any?)
    fun <T> query(sql: String, vararg args: Any, row: (HistoryRow) -> T): List<T>
    fun <T> transaction(block: () -> T): T
}

interface HistoryRow {
    fun text(column: Int): String?
    fun long(column: Int): Long?
}

/** One saved side that still has to be written up (#834). */
data class PendingNearAudio(
    val callId: Long,
    val audioId: String,
    val attempts: Int,
    /** First frame of the audio file that is not in the transcript yet. */
    val nextFrame: Int,
    /** Call time up to which the saved side is in the transcript. */
    val resumeMs: Long,
    /** Call time at which the audio ends; null when the app died before the file was closed. */
    val endMs: Long?,
    val createdMs: Long,
    /** Which side of the call this audio belongs to; rows from before this column are NEAR. */
    val side: CaptionDirection = CaptionDirection.NEAR,
)

/**
 * Transcripts of saved calls and the queue of own sides still to be written up
 * (#834). Text, progress and state change in one transaction, so an app kill can
 * neither lose a written-up part nor add it twice. The caller serializes writes.
 */
class CallTranscriptTables(private val sql: HistorySql) {

    fun read(callId: Long): ClosedTranscript? {
        val meta = sql.query(
            "SELECT requested, actual, fallback_reason, evidence, rtf_summary," +
                " gap_count, segment_count, truncated FROM sip_call_transcript_meta WHERE call_id = ?",
            callId,
        ) {
            TranscriptMeta(
                requested = it.text(0),
                actual = it.text(1),
                fallbackReason = it.text(2),
                evidence = it.text(3),
                rtfSummary = it.text(4),
                gapCount = it.long(5)?.toInt() ?: 0,
                segmentCount = it.long(6)?.toInt() ?: 0,
                truncated = it.long(7) != 0L,
                nearWriteUp = state(callId),
            )
        }.firstOrNull() ?: return null
        val segments = sql.query(
            "SELECT seq, direction, kind, text, t_ms, end_ms FROM sip_call_transcript_segments" +
                " WHERE call_id = ? ORDER BY t_ms, seq",
            callId,
        ) { row ->
            val direction = CaptionDirection.entries.firstOrNull { it.name == row.text(1) }
            val kind = CaptionKind.entries.firstOrNull { it.name == row.text(2) }
            if (direction == null || kind == null) return@query null
            CaptionSegment(
                seq = row.long(0) ?: 0L,
                direction = direction,
                kind = kind,
                text = row.text(3).orEmpty(),
                tMs = row.long(4) ?: 0L,
                endMs = row.long(5) ?: 0L,
            )
        }.filterNotNull()
        return ClosedTranscript(segments, meta)
    }

    /**
     * Adds the transcript made during the call. The write-up of the saved side can
     * have been faster: its lines (in that side's direction) are kept and merged
     * by time, and the `near_write_up` row keeps naming that side.
     */
    fun attach(callId: Long, transcript: ClosedTranscript) = sql.transaction {
        if (!callExists(callId)) return@transaction
        val writtenUp = read(callId)
        write(
            callId,
            if (writtenUp == null) {
                transcript
            } else {
                TranscriptSanitizer.mergeNear(
                    transcript.copy(
                        meta = transcript.meta.copy(
                            truncated = transcript.meta.truncated || writtenUp.meta.truncated,
                        ),
                    ),
                    writtenUp.segments,
                )
            },
        )
    }

    private fun write(callId: Long, transcript: ClosedTranscript) {
        val meta = transcript.meta
        sql.exec("DELETE FROM sip_call_transcript_segments WHERE call_id = ?", callId)
        sql.exec(
            "INSERT OR REPLACE INTO sip_call_transcript_meta (call_id, requested, actual, fallback_reason," +
                " evidence, rtf_summary, gap_count, segment_count, truncated) VALUES (?,?,?,?,?,?,?,?,?)",
            callId, meta.requested, meta.actual, meta.fallbackReason, meta.evidence, meta.rtfSummary,
            meta.gapCount, transcript.segments.size, if (meta.truncated) 1 else 0,
        )
        // A violating segment fails the whole transcript; the call row is
        // already stored (DESIGN-C 6.2 atomicity).
        for (segment in transcript.segments) {
            sql.exec(
                "INSERT INTO sip_call_transcript_segments (call_id, seq, direction, kind, text, t_ms, end_ms)" +
                    " VALUES (?,?,?,?,?,?,?)",
                callId, segment.seq, segment.direction.name, segment.kind.name, segment.text,
                segment.tMs, segment.endMs,
            )
        }
    }

    private fun callExists(callId: Long) =
        sql.query("SELECT 1 FROM sip_call_logs WHERE id = ?", callId) { true }.isNotEmpty()

    private fun state(callId: Long): NearWriteUp =
        sql.query("SELECT state FROM near_write_up WHERE call_id = ?", callId) { stateOf(it.text(0)) }
            .firstOrNull() ?: NearWriteUp.NONE

    private fun stateOf(raw: String?) = NearWriteUp.entries.firstOrNull { it.name == raw } ?: NearWriteUp.NONE

    private fun sideOf(raw: String?) =
        CaptionDirection.entries.firstOrNull { it.name == raw } ?: CaptionDirection.NEAR

    private fun failureOf(raw: String?) = WriteUpFailure.entries.firstOrNull { it.name == raw }

    fun states(): Map<Long, WriteUpInfo> =
        sql.query("SELECT call_id, state, side, failure FROM near_write_up") {
            (it.long(0) ?: 0L) to WriteUpInfo(
                state = stateOf(it.text(1)),
                side = sideOf(it.text(2)),
                failure = failureOf(it.text(3)),
            )
        }.toMap()

    /** Oldest first. */
    fun pending(): List<PendingNearAudio> = sql.query(
        "SELECT call_id, audio_id, attempts, next_frame, resume_ms, end_ms, created_ms, side FROM near_write_up" +
            " WHERE state = 'PENDING' ORDER BY call_id",
    ) {
        PendingNearAudio(
            callId = it.long(0) ?: 0L,
            audioId = it.text(1).orEmpty(),
            attempts = it.long(2)?.toInt() ?: 0,
            nextFrame = it.long(3)?.toInt() ?: 0,
            resumeMs = it.long(4) ?: 0L,
            endMs = it.long(5),
            createdMs = it.long(6) ?: 0L,
            side = sideOf(it.text(7)),
        )
    }

    private fun pending(callId: Long) = pending().firstOrNull { it.callId == callId }

    /** False when the call row is gone: the audio must be deleted then. */
    fun bind(
        callId: Long,
        audioId: String,
        startMs: Long,
        nowMs: Long,
        side: CaptionDirection = CaptionDirection.NEAR,
    ): Boolean = sql.transaction {
        if (!callExists(callId)) return@transaction false
        sql.exec(
            "INSERT OR IGNORE INTO near_write_up (call_id, state, audio_id, resume_ms, created_ms, side)" +
                " VALUES (?, 'PENDING', ?, ?, ?, ?)",
            callId, audioId, startMs, nowMs, side.name,
        )
        pending(callId)?.audioId == audioId
    }

    fun seal(callId: Long, endMs: Long) =
        sql.exec("UPDATE near_write_up SET end_ms = ? WHERE call_id = ? AND state = 'PENDING'", endMs, callId)

    fun setAttempts(callId: Long, attempts: Int) =
        sql.exec("UPDATE near_write_up SET attempts = ? WHERE call_id = ? AND state = 'PENDING'", attempts, callId)

    /**
     * Saves one written-up part. False, and nothing changes, when that part is
     * already saved or the call or its audio was deleted meanwhile.
     */
    fun addPart(
        from: PendingNearAudio,
        nextFrame: Int,
        resumeMs: Long,
        segments: List<CaptionSegment>,
        last: Boolean,
    ): Boolean = sql.transaction {
        val now = pending(from.callId)
        if (now == null || now.audioId != from.audioId || now.nextFrame != from.nextFrame) return@transaction false
        merge(from.callId, segments)
        sql.exec(
            "UPDATE near_write_up SET next_frame = ?, resume_ms = ?, attempts = 0 WHERE call_id = ?",
            nextFrame, resumeMs, from.callId,
        )
        if (last) finish(from.callId, NearWriteUp.DONE)
        true
    }

    /** The rest cannot be written up: say so in the state and as a GAP where the text is missing. */
    fun giveUp(callId: Long, failure: WriteUpFailure? = null) = sql.transaction {
        val entry = pending(callId) ?: return@transaction
        merge(callId, listOf(missing(entry)))
        finish(callId, NearWriteUp.FAILED, failure)
    }

    /** Nothing was recorded, or the user deleted the saved audio: no write-up any more. */
    fun forget(callId: Long) = sql.transaction {
        val entry = pending(callId) ?: return@transaction
        if ((entry.endMs ?: 0L) > entry.resumeMs && read(callId) != null) merge(callId, listOf(missing(entry)))
        sql.exec("DELETE FROM near_write_up WHERE call_id = ?", callId)
    }

    private fun missing(entry: PendingNearAudio): CaptionSegment {
        val endMs = maxOf(entry.resumeMs, entry.endMs ?: 0L)
        return CaptionSegment(0, entry.side, CaptionKind.GAP, "", entry.resumeMs, endMs)
    }

    private fun merge(callId: Long, segments: List<CaptionSegment>) {
        val saved = read(callId)
        val merged = TranscriptSanitizer.mergeNear(saved ?: ClosedTranscript(), segments)
        if (saved != null || merged.segments.isNotEmpty()) write(callId, merged)
    }

    private fun finish(callId: Long, state: NearWriteUp, failure: WriteUpFailure? = null) =
        sql.exec(
            "UPDATE near_write_up SET state = ?, audio_id = NULL, failure = ? WHERE call_id = ?",
            state.name, failure?.name, callId,
        )
}
