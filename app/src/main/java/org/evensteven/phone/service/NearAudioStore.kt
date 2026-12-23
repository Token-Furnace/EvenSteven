package org.evensteven.phone.service

import org.evensteven.phone.model.CaptionDirection

/**
 * One side of a call, kept only until it is written up (#834).
 *
 * This is a recording: open one only when the plan says
 * [org.evensteven.phone.model.SideCaptions.SAVE_FOR_LATER] for [side]. Audio is
 * encrypted before it reaches the disk and is deleted once written up, when
 * the write-up gives up or is cancelled, when the call row is deleted, and
 * when it has no call row.
 */
interface NearAudioStore {
    /** Null when it cannot be stored safely (no key, no space); the call goes on without it. */
    fun open(callKey: String, side: CaptionDirection): NearAudioWriter?
}

interface NearAudioWriter {
    /** 16 kHz mono. [tMs] is the time since call connect of the first sample. Drain thread only. */
    fun append(tMs: Long, samples: ShortArray)

    /**
     * The call row exists but audio may still be coming in: tie the two together
     * now, so that an app kill before [commit] does not lose the audio.
     */
    fun bind(callRowId: Long) {}

    /** Call ended and its row exists: queue the write-up for [callRowId]. */
    fun commit(callRowId: Long)

    /** Delete the audio now. Safe to call more than once and after a failed [append]. */
    fun discard()
}
