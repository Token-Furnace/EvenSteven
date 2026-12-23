package org.evensteven.phone.service.mlkit

import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.speechrecognition.SpeechRecognizerResponse

/**
 * ML Kit response -> [RecognitionEvent] mapping (#834, DESIGN-D 4.3). The only
 * place that touches the SDK response types; everything downstream is neutral
 * and unit-testable.
 */
internal fun SpeechRecognizerResponse.toRecognitionEvent(): RecognitionEvent = when (this) {
    is SpeechRecognizerResponse.PartialTextResponse -> RecognitionEvent.Partial(text)
    is SpeechRecognizerResponse.FinalTextResponse -> RecognitionEvent.Final(text)
    is SpeechRecognizerResponse.AudioLevelResponse -> RecognitionEvent.AudioLevel(audioLevel)
    is SpeechRecognizerResponse.CompletedResponse -> RecognitionEvent.Completed
    is SpeechRecognizerResponse.ErrorResponse -> e.toRecognitionEvent()
    else -> RecognitionEvent.Ignored
}

internal fun GenAiException.toRecognitionEvent(): RecognitionEvent.Error {
    val code = errorCode
    val category = MlKitErrorCodes.categoryOf(code)
    val retryDelay = runCatching { retryDelay.toMillis() }.getOrDefault(0L)
    return RecognitionEvent.Error(
        category = category,
        errorCode = code,
        message = message ?: "",
        retryDelayMs = retryDelay,
        retryable = category == MlKitErrorCodes.CATEGORY_BUSY,
    )
}

/**
 * Error-code categories (DESIGN-D 3): a short stable token per SDK ErrorCode.
 * Codes without a dedicated token keep their numeric value, so nothing is
 * paraphrased into a category that is not really known.
 */
object MlKitErrorCodes {
    const val CATEGORY_BUSY: String = "BUSY"

    fun categoryOf(code: Int): String = when (code) {
        GenAiException.ErrorCode.BUSY -> CATEGORY_BUSY
        GenAiException.ErrorCode.BACKGROUND_USE_BLOCKED -> "BACKGROUND_USE_BLOCKED"
        GenAiException.ErrorCode.PER_APP_BATTERY_USE_QUOTA_EXCEEDED -> "PER_APP_BATTERY_USE_QUOTA_EXCEEDED"
        GenAiException.ErrorCode.NOT_AVAILABLE -> "NOT_AVAILABLE"
        GenAiException.ErrorCode.FEATURE_NOT_FOUND -> "FEATURE_NOT_FOUND"
        GenAiException.ErrorCode.AICORE_INCOMPATIBLE -> "AICORE_INCOMPATIBLE"
        GenAiException.ErrorCode.AUDIO_BUFFER_OVERFLOW -> "AUDIO_BUFFER_OVERFLOW"
        GenAiException.ErrorCode.NOT_ENOUGH_DISK_SPACE -> "NOT_ENOUGH_DISK_SPACE"
        GenAiException.ErrorCode.NEEDS_SYSTEM_UPDATE -> "NEEDS_SYSTEM_UPDATE"
        else -> "ERROR_$code"
    }
}
