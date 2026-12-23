package org.evensteven.phone.data

import org.evensteven.phone.model.CaptionDirection
import org.evensteven.phone.model.CaptionSegment
import org.evensteven.phone.model.WriteUpFailure

/**
 * Sides saved during a call that still have to be written up (#834), kept
 * with the call history so that deleting a call also ends its write-up.
 * See [CallTranscriptTables] for what each step promises. Blocking.
 */
interface NearWriteUpQueue {
    /** Oldest first; null when the history cannot be read right now. */
    fun pending(): List<PendingNearAudio>?

    fun bind(callId: Long, audioId: String, startMs: Long, nowMs: Long, side: CaptionDirection): Boolean
    fun seal(callId: Long, endMs: Long)
    fun setAttempts(callId: Long, attempts: Int)
    fun addPart(
        from: PendingNearAudio,
        nextFrame: Int,
        resumeMs: Long,
        segments: List<CaptionSegment>,
        last: Boolean,
    ): Boolean

    fun giveUp(callId: Long, failure: WriteUpFailure? = null)
    fun forget(callId: Long)
}
