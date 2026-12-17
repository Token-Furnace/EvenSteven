package org.evensteven.phone.sip

import java.util.Locale

/**
 * Which SIP engine a stored choice requests (issue #47).
 *
 * Pure selection only: no Android imports, no factory, no construction
 * (in the style of BundledFeatures). The caller owns the factory and
 * passes the actually-available kinds in; this file never claims an
 * engine is available on its own. [Selection.Unavailable] carries only a
 * sanitized category ([SelectionUnavailableReason]) — never the raw
 * stored value, which must not reach logs or UI-bound text.
 */
enum class SipEngineKind {
    LINPHONE,
    BARESIP,
}

/** Sanitized refusal categories. Names are safe to log; stored values are not. */
enum class SelectionUnavailableReason {
    /** Present value is blank, null, or names no known kind. */
    UNKNOWN_VALUE,

    /** Known kind (or the absent default) is not in the available set. */
    NOT_AVAILABLE,
}

sealed class Selection {
    data class Selected(val kind: SipEngineKind) : Selection()
    data class Unavailable(val reason: SelectionUnavailableReason) : Selection()
}

object EngineSelection {

    /**
     * The single kind constant for the engine bundled today. It lives
     * here because the kind enum lives here, and the coordinator builds
     * its available set and absent default from it. BARESIP joins the
     * available set only together with a real port and factory.
     */
    val currentKind: SipEngineKind = SipEngineKind.LINPHONE

    /** Lowercase log token for [kind] (e.g. `linphone`); derived, never hand-written. */
    fun logToken(kind: SipEngineKind): String = kind.name.lowercase(Locale.ROOT)

    /**
     * Resolve a stored choice without ever substituting another engine.
     *
     * - Absent (`rawPresent` false): [absentDefault] if it is available,
     *   otherwise Unavailable(NOT_AVAILABLE).
     * - Present: the value is trimmed and uppercased. Blank/null and
     *   unknown values are Unavailable(UNKNOWN_VALUE) — never the absent
     *   default. A known kind is Selected only when available, else
     *   Unavailable(NOT_AVAILABLE).
     */
    fun resolve(
        rawPresent: Boolean,
        raw: String?,
        available: Set<SipEngineKind>,
        absentDefault: SipEngineKind?,
    ): Selection {
        if (!rawPresent) {
            return if (absentDefault != null && absentDefault in available) {
                Selection.Selected(absentDefault)
            } else {
                Selection.Unavailable(SelectionUnavailableReason.NOT_AVAILABLE)
            }
        }
        val normalized = raw?.trim()?.uppercase(Locale.ROOT)
        if (normalized.isNullOrBlank()) {
            return Selection.Unavailable(SelectionUnavailableReason.UNKNOWN_VALUE)
        }
        val kind = SipEngineKind.entries.firstOrNull { it.name == normalized }
            ?: return Selection.Unavailable(SelectionUnavailableReason.UNKNOWN_VALUE)
        return if (kind in available) {
            Selection.Selected(kind)
        } else {
            Selection.Unavailable(SelectionUnavailableReason.NOT_AVAILABLE)
        }
    }
}
