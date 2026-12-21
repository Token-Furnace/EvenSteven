package org.evensteven.phone.service.mlkit

/**
 * One leg pipe (#834, DESIGN-D 4.1/4.4): the read end goes to the recognizer
 * (`AudioSource.fromPfd` owns it), the write end stays ours.
 *
 * A discontinuity is a STREAM BOUNDARY: [LegPipeWriteEnd.close] signals EOF,
 * the reader flushes its last segment, and the coordinator opens a fresh pipe
 * for post-gap audio. Interfaces keep `ParcelFileDescriptor` out of the state
 * machine so tests can fake a pipe.
 */
interface LegPipeReadEnd

interface LegPipeWriteEnd {
    /**
     * Writes all [bytes]; returns the number accepted, or a value < 0 when the
     * reader is gone. May block while the pipe is full - the drain thread is
     * the only caller, never the audio thread.
     */
    fun write(bytes: ByteArray): Int

    /** Signals EOF to the reader. Idempotent, safe from any thread. */
    fun close()

    fun isClosed(): Boolean
}

interface LegPipe {
    val readEnd: LegPipeReadEnd
    val writeEnd: LegPipeWriteEnd
}

/** Creates one pipe per recognition stream. */
fun interface LegPipeFactory {
    fun create(): LegPipe
}
