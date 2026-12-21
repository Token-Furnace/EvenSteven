package org.evensteven.phone.service.mlkit

/**
 * Structured error record, one JSON line per event (#834, DESIGN-D 3).
 *
 * It NEVER carries transcript text: only the category, the SDK error code, the
 * verbatim SDK message and the recorded versions. Written to a debug sink or
 * file by [MlKitErrorSink], not to logcat (logcat stays category-only).
 */
data class MlKitErrorRecord(
    val tsMs: Long,
    val leg: String,
    val mode: MlKitMode,
    val checkStatus: MlKitFeatureStatus,
    val errorType: String,
    val errorCode: String?,
    val message: String,
    val retryDelayMs: Long,
    val aicoreVersion: String? = null,
    val speechServicesVersion: String? = null,
    val geminiNanoVersion: String? = null,
) {
    /** Deterministic single-line JSON (hand-rolled: no JSON dependency in the core). */
    fun toJsonLine(): String = buildString {
        append('{')
        append("\"ts_ms\":").append(tsMs)
        append(",\"leg\":\"").append(leg.jsonEscaped()).append('"')
        append(",\"mode\":\"").append(mode.label.jsonEscaped()).append('"')
        append(",\"check_status\":").append(checkStatus.sdkValue)
        append(",\"error_type\":\"").append(errorType.jsonEscaped()).append('"')
        append(",\"error_code\":").append(errorCode.jsonQuotedOrNull())
        append(",\"message\":\"").append(message.jsonEscaped()).append('"')
        append(",\"retry_delay_ms\":").append(retryDelayMs)
        append(",\"aicore_version\":").append(aicoreVersion.jsonQuotedOrNull())
        append(",\"speech_services_version\":").append(speechServicesVersion.jsonQuotedOrNull())
        append(",\"gemini_nano_version\":").append(geminiNanoVersion.jsonQuotedOrNull())
        append('}')
    }

    private fun String.jsonEscaped(): String = buildString(length) {
        for (c in this@jsonEscaped) {
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c.code < 0x20) append("\\u%04x".format(c.code)) else append(c)
            }
        }
    }

    private fun String?.jsonQuotedOrNull(): String =
        if (this == null) "null" else "\"" + jsonEscaped() + "\""
}

/** Where structured error records go (a debug file in full builds, a list in tests). */
fun interface MlKitErrorSink {
    fun record(record: MlKitErrorRecord)
}
