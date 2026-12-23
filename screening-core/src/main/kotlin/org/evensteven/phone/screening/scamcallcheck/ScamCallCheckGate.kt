package org.evensteven.phone.screening.scamcallcheck

/**
 * ScamCallCheck transmission gate (ES-PEI23, superseding decision: prod gate =
 * the opt-in switch itself; lab/test-only gating concept REMOVED).
 *
 * EXACT GATE (stated): automatic transmission fires only when the line's
 * lookup consent resolves [LineLookupConsent.ENABLED] from the per-line Calls
 * owner's model (claude-screening actionFor(line, lookup:scamcallcheck);
 * provider master gate off = no lookup anywhere; line cell; 'all' cell;
 * lookup cell default OFF => off by default).
 *
 * UNKNOWN LINE fail-closed (ownership resolution (2)): line identity
 * unresolvable OR consent state unclear => NEVER SEND lookup; the call
 * proceeds normally and no warning surface appears. null/OFF consent both
 * refuse; only ENABLED transmits.
 *
 * Per-line consent state owner: claude-screening (ScreeningActions.kt
 * actionFor(line, lookup:scamcallcheck), rule cell default OFF). Defensive
 * read: owner file/keys absent in base => consent resolves null => off, no
 * compile dependency on unmerged code; integration owner wires both sides.
 */
enum class LineLookupConsent { ENABLED, OFF }

object ScamCallCheckGate {

    /**
     * Consent comes from the per-line Calls owner's model only (claude-screening
     * actionFor(line, lookup:scamcallcheck), cell default OFF; provider master
     * gate off = no lookup anywhere; line cell; all cell). PEI23 consumes; no
     * duplicate global prefs toggle fork. Off/unset/unknown => no send.
     */
    fun transmissionAllowed(lineConsent: LineLookupConsent?): Boolean =
        lineConsent == LineLookupConsent.ENABLED
}
