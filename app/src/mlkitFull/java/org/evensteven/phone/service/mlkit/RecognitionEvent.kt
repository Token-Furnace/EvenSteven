package org.evensteven.phone.service.mlkit

/**
 * Neutral recognition event (#834, DESIGN-D 4.3): mirrors
 * `SpeechRecognizerResponse` without the Google type so the leg state machine
 * is unit-testable on the JVM and the ML Kit adapter is the only file that
 * imports the SDK.
 *
 * Text events carry recognized text (never logged); [Error] carries the
 * category/code/message the SDK reported, verbatim, for the structured error
 * record.
 */
sealed interface RecognitionEvent {
    data class Partial(val text: String) : RecognitionEvent
    data class Final(val text: String) : RecognitionEvent
    data class AudioLevel(val level: Int) : RecognitionEvent
    data object Completed : RecognitionEvent

    /** Events this build has no contract surface for; counted, never acted on. */
    data object Ignored : RecognitionEvent

    data class Error(
        val category: String,
        val errorCode: Int? = null,
        val message: String = "",
        val retryDelayMs: Long = 0L,
        val retryable: Boolean = false,
    ) : RecognitionEvent
}
