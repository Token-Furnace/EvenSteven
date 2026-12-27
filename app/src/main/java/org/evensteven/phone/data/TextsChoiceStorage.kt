package org.evensteven.phone.data

/** Per-list Texts-channel choice for incoming SMS. Default is OFF everywhere. */
enum class TextsChoice {
    OFF,
    WARN,
    MOVE_TO_BLOCKED;

    companion object {
        fun default(): TextsChoice = OFF
    }
}

private const val TEXTS_PREFS_LOG_TAG = "EvenStevenSettings"

internal const val TEXTS_ALL_DEFAULT_KEY: String = "sms_texts_all_default"
private const val TEXTS_CHOICE_PREFIX: String = "sms_texts_choice_"

internal fun textsChoiceKey(listId: String): String = TEXTS_CHOICE_PREFIX + listId

internal fun isTextsChoiceKey(key: String): Boolean =
    key == TEXTS_ALL_DEFAULT_KEY || key.startsWith(TEXTS_CHOICE_PREFIX)

/** Device-only keys are excluded from backup; texts choices are user choices and must travel. */
internal fun isDeviceOnlyTextsKey(key: String): Boolean = false

/** String enum value: valid name -> choice; wrong type, unknown value or null -> null = malformed. */
internal fun parseTextsValue(raw: Any?): TextsChoice? =
    if (raw is String) TextsChoice.entries.firstOrNull { it.name == raw } else null

/** Category-only malformed read log; a logging failure never escapes the read. */
private fun logTextsPrefsMalformed(category: String) {
    try {
        android.util.Log.w(TEXTS_PREFS_LOG_TAG, "TEXTS_PREFS $category")
    } catch (_: Throwable) {
        // never escapes
    }
}

/**
 * Resolve effective Texts choice for [listId].
 * Precedence: per-list cell > all-lines default > OFF.
 * Absent key falls through. A key that exists but holds a wrong type, unknown value, or null is
 * malformed -> explicit OFF fail-closed and stops the chain. Never throws on wrong-type values.
 */
internal fun resolveTextsChoice(values: Map<String, Any?>, listId: String?): TextsChoice =
    runCatching {
        if (!listId.isNullOrEmpty()) {
            val perKey = textsChoiceKey(listId)
            if (values.containsKey(perKey)) {
                return@runCatching parseTextsValue(values[perKey]) ?: TextsChoice.OFF
            }
        }
        if (values.containsKey(TEXTS_ALL_DEFAULT_KEY)) {
            return@runCatching parseTextsValue(values[TEXTS_ALL_DEFAULT_KEY]) ?: TextsChoice.OFF
        }
        TextsChoice.OFF
    }.onFailure { logTextsPrefsMalformed("category=resolve_failed") }.getOrDefault(TextsChoice.OFF)

/** Normalize a staged texts value: valid enum name or OFF. Never raw/unverified. */
internal fun stagedTextsValue(raw: Any?): String = parseTextsValue(raw)?.name ?: TextsChoice.OFF.name

/**
 * Export texts-choice keys from a prefs snapshot as a normalized map (string values only).
 * Only texts keys are included; malformed values are normalized to OFF (fail-closed).
 */
internal fun exportTextsChoiceMap(values: Map<String, Any?>): Map<String, Any?> {
    val out = linkedMapOf<String, Any?>()
    for ((k, v) in values) {
        if (!isTextsChoiceKey(k)) continue
        out[k] = stagedTextsValue(v)
    }
    return out
}

/**
 * Import texts-choice keys from a backup map. Only texts keys are accepted; wrong type / unknown
 * value / null -> OFF fail-closed per key. Never throws.
 */
internal fun importTextsChoiceMap(values: Map<String, Any?>): Map<String, Any?> {
    val out = linkedMapOf<String, Any?>()
    for ((k, v) in values) {
        if (!isTextsChoiceKey(k)) continue
        out[k] = stagedTextsValue(v)
    }
    return out
}

/**
 * Remap file texts-choice keys after spam-list restore.
 * - all-lines default key is preserved as-is (normalized).
 * - per-list keys are remapped using [restoredIds] (old list id -> new list id).
 * - keys whose list id cannot be mapped are dropped (no leak to wrong list); absence => OFF default.
 * - malformed values become OFF (fail-closed), never crash.
 *
 * [fileTexts] should contain only the file's own texts keys (not local unrelated keys).
 */
internal fun remapTextsChoiceKeys(
    fileTexts: Map<String, Any?>,
    restoredIds: Map<String, String>,
): Map<String, Any?> {
    val out = linkedMapOf<String, Any?>()
    for ((k, raw) in fileTexts) {
        if (!isTextsChoiceKey(k)) continue
        if (k == TEXTS_ALL_DEFAULT_KEY) {
            out[k] = stagedTextsValue(raw)
            continue
        }
        val oldId = k.removePrefix(TEXTS_CHOICE_PREFIX)
        val newId = restoredIds[oldId] ?: continue
        out[textsChoiceKey(newId)] = stagedTextsValue(raw)
    }
    return out
}
