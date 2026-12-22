package org.evensteven.phone.service.mlkit

/**
 * One recognition session over a [LegPipeReadEnd] (#834, DESIGN-D 4.3).
 *
 * Implemented over ML Kit's `SpeechRecognizer` in full builds, faked in tests.
 * [start][RecognitionSessionFactory.start] takes ownership of the read end;
 * [close] releases it, the collector and the recognizer exactly once.
 */
interface RecognitionSession {
    /** Asks the recognizer to stop; the collector may still deliver a final. Idempotent. */
    fun stop()

    /** Releases everything: collector cancelled, read end and recognizer closed. Idempotent. */
    fun close()
}

fun interface RecognitionSessionFactory {
    /**
     * Starts a session reading [readEnd]. [onEvent] runs on the collector
     * thread until the flow ends; [onFlowEnded] fires exactly once after it.
     * Never throws.
     */
    fun start(
        readEnd: LegPipeReadEnd,
        onEvent: (RecognitionEvent) -> Unit,
        onFlowEnded: () -> Unit,
    ): RecognitionSession
}
