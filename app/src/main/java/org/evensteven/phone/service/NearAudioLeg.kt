package org.evensteven.phone.service

import org.evensteven.phone.model.CaptionDirection

/**
 * The saved side of one call, from the first sample to the call row (#834).
 *
 * It exists for every captioned call but writes nothing until [startSaving],
 * so the call end can hand it to the call row without knowing whether audio
 * was saved. It carries the side being saved: saving the other side discards
 * what was saved so far, so a call never leaves two files or a mixed file.
 * Opening takes disk and Keystore time: not on the main thread.
 */
class NearAudioLeg(private val open: (CaptionDirection) -> NearAudioWriter?) : NearAudioWriter {
    private var writer: NearAudioWriter? = null
    private var side: CaptionDirection? = null
    private var callRowId: Long? = null
    private var closed = false

    /** The side currently being saved, or null when nothing is open. */
    @Synchronized
    fun savingSide(): CaptionDirection? = side.takeIf { writer != null }

    /**
     * False when nothing can be stored; the caller must not promise a write-up then.
     * Saving a different [side] than the one open discards the open file first.
     */
    @Synchronized
    fun startSaving(side: CaptionDirection = CaptionDirection.NEAR): Boolean {
        if (closed) return false
        if (writer != null && this.side != side) {
            writer?.discard()
            writer = null
            this.side = null
        }
        if (writer == null) {
            val opened = open(side) ?: return false
            writer = opened
            this.side = side
            callRowId?.let(opened::bind)
        }
        return this.side == side
    }

    /**
     * The user no longer wants it: deletes what this call saved so far.
     * With [side], only that side's file is deleted - a saver of the other
     * side may already have opened its file on the other drain thread.
     */
    @Synchronized
    fun stopSaving(side: CaptionDirection? = null) {
        if (side == null || this.side == side) {
            writer?.discard()
            writer = null
            this.side = null
        }
    }

    @Synchronized
    override fun append(tMs: Long, samples: ShortArray) {
        writer?.append(tMs, samples)
    }

    @Synchronized
    override fun bind(callRowId: Long) {
        this.callRowId = callRowId
        writer?.bind(callRowId)
    }

    @Synchronized
    override fun commit(callRowId: Long) {
        closed = true
        writer?.commit(callRowId)
        writer = null
        side = null
    }

    @Synchronized
    override fun discard() {
        closed = true
        stopSaving()
    }
}
