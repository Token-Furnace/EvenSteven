package org.evensteven.phone.data

import org.evensteven.phone.screening.SmsScreeningConfig

/**
 * Pure encode/decode for [SmsScreeningConfig] persisted as plain settings keys.
 *
 * Keys (all optional; absent/wrong-type -> defaults):
 * - sms_screening_enabled (Boolean, default false)
 * - sms_screening_reject_unknown (Boolean, default false)
 * - sms_screening_reject_withheld (Boolean, default false)
 * - sms_screening_foreign_prefixes (String, comma-joined trimmed non-blank, default empty)
 * - sms_screening_explicit_deny (String, comma-joined trimmed non-blank, default empty)
 * - sms_screening_explicit_allow (String, comma-joined trimmed non-blank, default empty)
 * - sms_screening_keyword_rules (String, comma-joined "pattern|action" entries, default empty)
 *
 * Isolation: keys are independent from call screening keys (screening_*).
 * Flipping [sms_screening_enabled] never unblocks call screening and vice versa.
 *
 * Wrong-type values fall back to defaults (no cross-type coercion), matching
 * neighboring settings tolerance. The feature is fail-open by default: disabled
 * and no rules unless explicitly enabled.
 */
object SmsScreeningConfigCodec {

    const val KEY_ENABLED = "sms_screening_enabled"
    const val KEY_REJECT_UNKNOWN = "sms_screening_reject_unknown"
    const val KEY_REJECT_WITHHELD = "sms_screening_reject_withheld"
    const val KEY_FOREIGN_PREFIXES = "sms_screening_foreign_prefixes"
    const val KEY_EXPLICIT_DENY = "sms_screening_explicit_deny"
    const val KEY_EXPLICIT_ALLOW = "sms_screening_explicit_allow"
    const val KEY_KEYWORD_RULES = "sms_screening_keyword_rules"

    fun decode(map: Map<String, Any?>): SmsScreeningConfig {
        return SmsScreeningConfig(
            enabled = map[KEY_ENABLED] as? Boolean ?: false,
            rejectUnknown = map[KEY_REJECT_UNKNOWN] as? Boolean ?: false,
            rejectWithheld = map[KEY_REJECT_WITHHELD] as? Boolean ?: false,
            foreignPrefixes = decodeStringSet(map[KEY_FOREIGN_PREFIXES]),
            explicitDeny = decodeStringSet(map[KEY_EXPLICIT_DENY]),
            explicitAllow = decodeStringSet(map[KEY_EXPLICIT_ALLOW]),
            keywordRules = decodeKeywordRules(map[KEY_KEYWORD_RULES]),
        )
    }

    fun encode(config: SmsScreeningConfig): Map<String, Any?> {
        return linkedMapOf(
            KEY_ENABLED to config.enabled,
            KEY_REJECT_UNKNOWN to config.rejectUnknown,
            KEY_REJECT_WITHHELD to config.rejectWithheld,
            KEY_FOREIGN_PREFIXES to encodeStringSet(config.foreignPrefixes),
            KEY_EXPLICIT_DENY to encodeStringSet(config.explicitDeny),
            KEY_EXPLICIT_ALLOW to encodeStringSet(config.explicitAllow),
            KEY_KEYWORD_RULES to encodeKeywordRules(config.keywordRules),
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

    private fun decodeKeywordRules(value: Any?): Set<String> {
        val raw = value as? String ?: return emptySet()
        if (raw.isBlank()) return emptySet()
        return raw.split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    private fun encodeKeywordRules(rules: Set<String>): String {
        return rules
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(",")
    }
}