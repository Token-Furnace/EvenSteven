package org.evensteven.phone.service

import org.evensteven.phone.sip.EngineChoiceParser
import org.evensteven.phone.sip.SipEngineKind

/**
 * Read-only SIP engine choice state for the settings sheet (issue #47).
 *
 * [available] are the kinds this build's injected factory registry can
 * construct, [active] is the kind of the running engine, [requested] is the
 * parsed persisted choice (null when absent or unknown) and [error] is the
 * existing localized unavailable/construction message. Never carries the raw
 * stored value or throwable text.
 */
data class SipEngineSettingsState(
    val available: List<SipEngineKind>,
    val active: SipEngineKind? = null,
    val requested: SipEngineKind? = null,
    val error: String? = null,
) {
    /**
     * A persisted choice differs from the running engine. The coordinator
     * applies it when no call is active; while one is, it stays deferred.
     */
    val switchPending: Boolean
        get() = requested != null && active != null && requested != active

    companion object {
        /** Pure mapping from persisted raw + coordinator state; no Android. */
        fun of(
            raw: String?,
            active: SipEngineKind?,
            available: Set<SipEngineKind>,
            error: String?,
        ): SipEngineSettingsState = SipEngineSettingsState(
            // Enum declaration order is stable and puts the bundled default
            // engine first; a Set from the factory map has no order of its own.
            available = available.sorted(),
            active = active,
            requested = EngineChoiceParser.parse(raw),
            error = error,
        )
    }
}
