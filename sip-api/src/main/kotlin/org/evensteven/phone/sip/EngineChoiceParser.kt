package org.evensteven.phone.sip

import java.util.Locale

/**
 * Pure parser for the persisted SIP engine choice (issue #47 slice B).
 *
 * Token set is derived from [SipEngineKind] enum names (the same values
 * [EngineSelection.resolve] matched against before extraction): trimmed,
 * uppercased, then compared to [SipEngineKind.name]. This preserves the
 * existing case-insensitive tolerance byte-for-byte in effect (e.g.
 * "linphone", " LINPHONE ") while accepting the canonical persisted name.
 *
 * Returns null for null/blank/unknown/garbage values. Never throws.
 */
object EngineChoiceParser {
    fun parse(raw: String?): SipEngineKind? {
        val normalized = raw?.trim()?.uppercase(Locale.ROOT)
        if (normalized.isNullOrBlank()) return null
        return SipEngineKind.entries.firstOrNull { it.name == normalized }
    }
}
