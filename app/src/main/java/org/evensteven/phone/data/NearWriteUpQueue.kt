package org.evensteven.phone.data

/**
 * Own sides an older version saved during a call (#834, #1280): the queue of
 * calls whose write-up is given up when this version first starts. Kept with
 * the call history so that deleting a call also ends it. See
 * [CallTranscriptTables] for what each step promises. Blocking.
 */
interface NearWriteUpQueue {
    /** Oldest first; null when the history cannot be read right now. */
    fun pending(): List<PendingNearAudio>?

    fun giveUp(callId: Long)
}
