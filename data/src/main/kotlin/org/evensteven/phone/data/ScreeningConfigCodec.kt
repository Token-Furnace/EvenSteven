package org.evensteven.phone.data

import org.evensteven.phone.screening.ScreeningConfig

/**
 * Pure encode/decode for [ScreeningConfig] persisted as plain settings keys.
 *
 * Keys (all optional; absent/wrong-type -> defaults):
 * - screening_enabled (Boolean, default false)
 * - screening_reject_unknown (Boolean, default false)
 * - screening_reject_withheld (Boolean, default false)
 * - screening_foreign_prefixes (String, comma-joined trimmed non-blank, default empty)
 * - screening_explicit_deny (String, comma-joined trimmed non-blank, default empty)
 * - screening_explicit_allow (String, comma-joined trimmed non-blank, default empty)
 *
 * Wrong-type values fall back to defaults (no cross-type coercion), matching
 * neighboring settings tolerance. The feature is fail-open by default: disabled
 * and no rules unless explicitly enabled.
 */
object ScreeningConfigCodec {

    const val KEY_ENABLED = "screening_enabled"
    const val KEY_REJECT_UNKNOWN = "screening_reject_unknown"
    const val KEY_REJECT_WITHHELD = "screening_reject_withheld"
    const val KEY_FOREIGN_PREFIXES = "screening_foreign_prefixes"
    const val KEY_EXPLICIT_DENY = "screening_explicit_deny"
    const val KEY_EXPLICIT_ALLOW = "screening_explicit_allow"
    const val KEY_ALLOWED_COUNTRIES = "screening_allowed_countries"
    const val KEY_REJECT_SCAM_CODES = "screening_reject_scam_codes"
    const val KEY_SCAM_CODE_EXCEPTIONS = "screening_scam_code_exceptions"

    fun decode(map: Map<String, Any?>): ScreeningConfig {
        return ScreeningConfig(
            enabled = map[KEY_ENABLED] as? Boolean ?: false,
            rejectUnknown = map[KEY_REJECT_UNKNOWN] as? Boolean ?: false,
            rejectWithheld = map[KEY_REJECT_WITHHELD] as? Boolean ?: false,
            foreignPrefixes = decodeStringSet(map[KEY_FOREIGN_PREFIXES]),
            explicitDeny = decodeStringSet(map[KEY_EXPLICIT_DENY]),
            explicitAllow = decodeStringSet(map[KEY_EXPLICIT_ALLOW]),
            allowedCountries = decodeStringSet(map[KEY_ALLOWED_COUNTRIES]),
            rejectScamCodes = map[KEY_REJECT_SCAM_CODES] as? Boolean ?: false,
            scamCodeExceptions = decodeStringSet(map[KEY_SCAM_CODE_EXCEPTIONS]),
        )
    }

    fun encode(config: ScreeningConfig): Map<String, Any?> {
        return linkedMapOf(
            KEY_ENABLED to config.enabled,
            KEY_REJECT_UNKNOWN to config.rejectUnknown,
            KEY_REJECT_WITHHELD to config.rejectWithheld,
            KEY_FOREIGN_PREFIXES to encodeStringSet(config.foreignPrefixes),
            KEY_EXPLICIT_DENY to encodeStringSet(config.explicitDeny),
            KEY_EXPLICIT_ALLOW to encodeStringSet(config.explicitAllow),
            KEY_ALLOWED_COUNTRIES to encodeStringSet(config.allowedCountries),
            KEY_REJECT_SCAM_CODES to config.rejectScamCodes,
            KEY_SCAM_CODE_EXCEPTIONS to encodeStringSet(config.scamCodeExceptions),
        )
    }

    private fun decodeStringSet(value: Any?): Set<String> {
        val raw = value as? String ?: return emptySet()
        if (raw.isBlank()) return emptySet()
        return raw.split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    private fun encodeStringSet(values: Set<String>): String {
        return values
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(",")
    }
}
