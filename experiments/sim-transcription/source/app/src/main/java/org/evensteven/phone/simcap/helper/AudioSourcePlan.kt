package org.evensteven.phone.simcap.helper

/**
 * Chooses which android.media.MediaRecorder.AudioSource ids the helper records.
 * Ids are the platform constants VOICE_UPLINK=2, VOICE_DOWNLINK=3, VOICE_CALL=4
 * (https://developer.android.com/reference/android/media/MediaRecorder.AudioSource);
 * recording them needs CAPTURE_AUDIO_OUTPUT, which the shell uid holds
 * (device evidence: RESULT-shell-capture.md).
 *
 * Preference: separate DOWNLINK (far end) + UPLINK (near end) so captions are
 * labelled by side; if only one separate source opens, keep it and report the
 * missing side; if neither opens, VOICE_CALL (one mixed stream, side MIX).
 */
object AudioSourcePlan {
    const val VOICE_UPLINK = 2
    const val VOICE_DOWNLINK = 3
    const val VOICE_CALL = 4

    const val MASK_DOWN = 1
    const val MASK_UP = 2
    const val MASK_MIX = 4

    /** Opens a source; returns true when the AudioRecord initialised AND started. Must not throw. */
    fun interface Opener { fun open(source: Int): Boolean }

    data class Selection(val sources: List<Int>, val notes: List<String>) {
        val mask: Int get() = sources.fold(0) { m, s ->
            m or when (s) { VOICE_DOWNLINK -> MASK_DOWN; VOICE_UPLINK -> MASK_UP; else -> MASK_MIX }
        }
        val ok: Boolean get() = sources.isNotEmpty()
    }

    fun select(opener: Opener, closer: (Int) -> Unit = {}): Selection {
        val notes = ArrayList<String>()
        val opened = ArrayList<Int>()
        for (s in intArrayOf(VOICE_DOWNLINK, VOICE_UPLINK)) {
            if (safe(opener, s)) opened += s else notes += "${name(s)} unavailable"
        }
        if (opened.isNotEmpty()) return Selection(opened, notes)
        if (safe(opener, VOICE_CALL)) return Selection(listOf(VOICE_CALL), notes + "fell back to VOICE_CALL mix (no side labels)")
        return Selection(emptyList(), notes + "VOICE_CALL unavailable")
    }

    /**
     * Runtime fallback: when separate sources deliver only digital silence for
     * the whole probe window but VOICE_CALL has not been tried yet, switch to it.
     */
    fun nextAfterSilence(current: Selection): Int? =
        if (VOICE_CALL !in current.sources) VOICE_CALL else null

    fun name(s: Int) = when (s) { VOICE_UPLINK -> "VOICE_UPLINK"; VOICE_DOWNLINK -> "VOICE_DOWNLINK"; VOICE_CALL -> "VOICE_CALL"; else -> "source$s" }

    fun sideOf(s: Int): Side = when (s) { VOICE_DOWNLINK -> Side.FAR; VOICE_UPLINK -> Side.NEAR; else -> Side.MIX }

    private fun safe(o: Opener, s: Int) = try { o.open(s) } catch (_: Throwable) { false }
}
