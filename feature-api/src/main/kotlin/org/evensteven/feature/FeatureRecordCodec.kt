package org.evensteven.feature

/**
 * Pure, strict codec for [FeatureRecord] persistence.
 *
 * Format (single line, fixed order, no free text):
 * `feature=<ENUM>|state=<ENUM>|epoch=<long>|failure=<ENUM or empty>|cleanup=<0|1>`
 *
 * [decode] is fail-closed: any malformed input returns null and never throws,
 * so callers can treat a bad stored value as absent rather than crashing or
 * constructing a partial record.
 */
object FeatureRecordCodec {
    private const val FEATURE_PREFIX = "feature="
    private const val STATE_PREFIX = "state="
    private const val EPOCH_PREFIX = "epoch="
    private const val FAILURE_PREFIX = "failure="
    private const val CLEANUP_PREFIX = "cleanup="
    private const val FIELD_COUNT = 5

    fun encode(record: FeatureRecord): String = buildString {
        append(FEATURE_PREFIX)
        append(record.feature.name)
        append('|')
        append(STATE_PREFIX)
        append(record.state.name)
        append('|')
        append(EPOCH_PREFIX)
        append(record.attemptEpoch)
        append('|')
        append(FAILURE_PREFIX)
        append(record.lastFailure?.name ?: "")
        append('|')
        append(CLEANUP_PREFIX)
        append(if (record.cleanupRequired) "1" else "0")
    }

    fun decode(value: String): FeatureRecord? {
        if (value.isBlank()) return null
        if (value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) return null

        val parts = value.split('|')
        if (parts.size != FIELD_COUNT) return null

        val featurePart = parts[0]
        val statePart = parts[1]
        val epochPart = parts[2]
        val failurePart = parts[3]
        val cleanupPart = parts[4]

        if (!featurePart.startsWith(FEATURE_PREFIX)) return null
        if (!statePart.startsWith(STATE_PREFIX)) return null
        if (!epochPart.startsWith(EPOCH_PREFIX)) return null
        if (!failurePart.startsWith(FAILURE_PREFIX)) return null
        if (!cleanupPart.startsWith(CLEANUP_PREFIX)) return null

        val featureName = featurePart.substring(FEATURE_PREFIX.length)
        val stateName = statePart.substring(STATE_PREFIX.length)
        val epochText = epochPart.substring(EPOCH_PREFIX.length)
        val failureName = failurePart.substring(FAILURE_PREFIX.length)
        val cleanupText = cleanupPart.substring(CLEANUP_PREFIX.length)

        val feature = parseEnum<OptionalFeature>(featureName) ?: return null
        val state = parseEnum<FeatureInstallState>(stateName) ?: return null
        val epoch = parseEpoch(epochText) ?: return null
        val failure = parseFailure(failureName)
        // Distinguish "valid absent failure" from "invalid failure token".
        if (failure.isInvalid) return null
        val cleanupRequired = parseCleanup(cleanupText) ?: return null

        return FeatureRecord(
            feature = feature,
            state = state,
            attemptEpoch = epoch,
            lastFailure = failure.value,
            cleanupRequired = cleanupRequired,
        )
    }

    private fun parseEpoch(text: String): Long? {
        if (text.isEmpty()) return null
        // Reject any non-digit character to stay strict (no sign, whitespace, hex).
        for (i in text.indices) {
            val c = text[i]
            if (c < '0' || c > '9') return null
        }
        val value = text.toLongOrNull() ?: return null
        if (value < 0L) return null
        return value
    }

    private data class FailureParse(val value: FeatureFailure?, val isInvalid: Boolean)

    private fun parseFailure(text: String): FailureParse {
        if (text.isEmpty()) return FailureParse(value = null, isInvalid = false)
        val parsed = parseEnum<FeatureFailure>(text)
            ?: return FailureParse(value = null, isInvalid = true)
        return FailureParse(value = parsed, isInvalid = false)
    }

    private fun parseCleanup(text: String): Boolean? = when (text) {
        "0" -> false
        "1" -> true
        else -> null
    }

    private inline fun <reified T : Enum<T>> parseEnum(name: String): T? {
        if (name.isEmpty()) return null
        // Strict exact-name match; no trim, no case folding.
        val values = enumValues<T>()
        for (i in values.indices) {
            val candidate = values[i]
            if (candidate.name == name) return candidate
        }
        return null
    }
}
