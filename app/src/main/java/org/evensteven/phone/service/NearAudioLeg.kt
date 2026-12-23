package org.evensteven.phone.service

/**
 * The saved own side of one call, from the first sample to the call row (#834).
 *
 * It exists for every captioned call but writes nothing until [startSaving],
 * so the call end can hand it to the call row without knowing whether audio
 * was saved. Opening takes disk and Keystore time: not on the main thread.
 */
class NearAudioLeg(private val open: () -> NearAudioWriter?) : NearAudioWriter {
    private var writer: NearAudioWriter? = null
    private var callRowId: Long? = null
    private var closed = false

    /** False when nothing can be stored; the caller must not promise a write-up then. */
    @Synchronized
    fun startSaving(): Boolean {
        if (closed) return false
        if (writer == null) {
            writer = open()?.also { opened -> callRowId?.let(opened::bind) }
        }
        return writer != null
    }

    /** The user no longer wants it: deletes what this call saved so far. */
    @Synchronized
    fun stopSaving() {
        writer?.discard()
        writer = null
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
    }

    @Synchronized
    override fun discard() {
        closed = true
        stopSaving()
    }
}
