package org.evensteven.phone.ui.settings

import org.evensteven.phone.R
import org.evensteven.phone.data.ringAccountKey
import org.evensteven.phone.ui.ring.RingAccountKeys
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.ScreeningActions

/** One line the consent controls can govern. [key] is the ring-settings line key. */
internal data class ConsentLookupLine(val key: String, val label: String)

/** The lookup rule every consent cell governs: ScamCallCheck. */
internal val scamCallCheckLookup: CallRule
    get() = CallRule.lookup("scamcallcheck")

/**
 * Mirror of the engine's well-formed line-key gate (fail-closed): the UI offers
 * a control only for a well-formed key, exactly the keys the engine can ever
 * resolve. Unknown (`sim:unknown`), malformed keys and physical-slot keys
 * (`sim-slot:<n>`, which the engine's consent never resolves) get no control.
 */
internal fun lineKeyWellFormed(key: String?): Boolean {
    val id = key?.takeIf { it.isNotBlank() } ?: return false
    if (id == RingAccountKeys.SIM_UNKNOWN) return false
    if (id.startsWith(RingAccountKeys.SIM_SLOT_PREFIX)) return false // slot keys never resolve consent
    val wellFormed = when {
        id.startsWith(RingAccountKeys.SIP_PREFIX) && id.length > RingAccountKeys.SIP_PREFIX.length -> {
            val r = id.substring(RingAccountKeys.SIP_PREFIX.length)
            r.isNotEmpty() && r.all { c -> c.isLetterOrDigit() || c in "._-" }
        }
        id.startsWith(RingAccountKeys.SIM_PREFIX) && id.length > RingAccountKeys.SIM_PREFIX.length -> {
            val r = id.substring(RingAccountKeys.SIM_PREFIX.length)
            r.isNotEmpty() && r.all { it.isDigit() } && r == r.toIntOrNull()?.toString() && (r.toIntOrNull() ?: -1) >= 0
        }
        id.startsWith(RingAccountKeys.SIM_HANDLE_PREFIX) && id.length > RingAccountKeys.SIM_HANDLE_PREFIX.length -> {
            val r = id.substring(RingAccountKeys.SIM_HANDLE_PREFIX.length)
            r.isNotEmpty() && r.all { c -> c.isLetterOrDigit() || c in "._-" }
        }
        else -> false
    }
    return wellFormed
}

/**
 * The all-lines choice as displayed: OFF when no cell stands there (the lookup
 * default) or the cell holds anything but Off/Warn, which this UI never writes.
 */
internal fun allLinesLookupChoice(actions: ScreeningActions): CallAction =
    actions.choices[ScreeningActions.ALL_LINES]?.get(scamCallCheckLookup)
        ?.takeIf { it == CallAction.OFF || it == CallAction.WARN } ?: CallAction.OFF

/**
 * The line's own cell: null when unset (or holding anything but Off/Warn, which
 * this UI never writes), so the line inherits the all-lines default.
 */
internal fun lineLookupOverride(actions: ScreeningActions, line: String): CallAction? =
    actions.choices[line]?.get(scamCallCheckLookup)?.takeIf { it == CallAction.OFF || it == CallAction.WARN }

/** What actually applies to the line: its own cell, else all lines, else the lookup default OFF. */
internal fun effectiveLineLookup(actions: ScreeningActions, line: String): CallAction =
    actions.actionFor(line, scamCallCheckLookup)

/** Write contract: the all-lines choice, OFF or WARN (the model caps a lookup at WARN). */
internal fun withAllLinesLookupChoice(actions: ScreeningActions, action: CallAction): ScreeningActions =
    actions.with(ScreeningActions.ALL_LINES, scamCallCheckLookup, action)

/** Write contract: a line's own choice; null unsets the cell so the line inherits again. */
internal fun withLineLookupChoice(actions: ScreeningActions, line: String, action: CallAction?): ScreeningActions =
    actions.with(line, scamCallCheckLookup, action)

/** The choice the per-line editor offers: Off, Warn, or inherit from all lines. */
internal sealed class LineLookupEditorChoice {
    data object Off : LineLookupEditorChoice()
    data object Warn : LineLookupEditorChoice()
    data object SameAsAllLines : LineLookupEditorChoice()

    fun actionOrNull(): CallAction? = when (this) {
        Off -> CallAction.OFF
        Warn -> CallAction.WARN
        SameAsAllLines -> null
    }
}

/** Which editor choice the store currently says for [line]. */
internal fun editorChoiceFor(actions: ScreeningActions, line: String): LineLookupEditorChoice {
    val cell = actions.choices[line]?.get(scamCallCheckLookup)
    return when (cell) {
        CallAction.OFF -> LineLookupEditorChoice.Off
        CallAction.WARN -> LineLookupEditorChoice.Warn
        null -> LineLookupEditorChoice.SameAsAllLines
        // A corrupt cell (anything but Off/Warn) behaves fail-closed OFF; the
        // editor shows Off until the user chooses again (ES-PEI23 obs4 repair).
        else -> LineLookupEditorChoice.Off
    }
}

/** What a line row's summary says: its own Off/Warn choice, or inherit. */
internal enum class LineLookupSummary { OFF, WARN, INHERIT }

/** One row's summary: the override when set, else the inherit marker. */
internal fun lineLookupSummary(actions: ScreeningActions, line: String): LineLookupSummary {
    val cell = actions.choices[line]?.get(scamCallCheckLookup)
    return when (cell) {
        CallAction.OFF -> LineLookupSummary.OFF
        CallAction.WARN -> LineLookupSummary.WARN
        null -> LineLookupSummary.INHERIT
        // A cell holding anything else is corrupt: the model caps a lookup at
        // WARN, so behaviour is fail-closed OFF however all lines read. Never
        // claim inherit (ES-PEI23 obs4 repair: summary accurate post-restore).
        else -> LineLookupSummary.OFF
    }
}

internal fun LineLookupSummary.res(): Int = when (this) {
    LineLookupSummary.OFF -> R.string.consent_choice_off
    LineLookupSummary.WARN -> R.string.consent_choice_warn
    LineLookupSummary.INHERIT -> R.string.consent_same_as_all
}

/**
 * The lines the consent controls list, in settings order: SIM lines first,
 * then SIP accounts. A line whose key is unknown or malformed gets no control
 * (the engine fails closed for it regardless), so it is left out entirely.
 * A SIM line is keyed by its subscription id, else its SIM handle id — never
 * the physical slot — so consent stays the SIM's own line across SIM swaps
 * (ES-PEI23 obs4 repair).
 */
internal fun consentLookupLines(
    simInventory: org.evensteven.phone.data.SimInventory,
    sipAccounts: List<org.evensteven.phone.model.SipAccount>
): List<ConsentLookupLine> =
    simInventory.bindings.mapNotNull { bound ->
        val key = org.evensteven.phone.ui.ring.RingAccountKeys.consentSim(
            bound.subscriptionId, bound.descriptor.id.handleId
        )
        key.takeIf(::lineKeyWellFormed)?.let { ConsentLookupLine(it, bound.descriptor.effectiveLabel) }
    } + sipAccounts.mapNotNull { acc ->
        val key = org.evensteven.phone.ui.ring.RingAccountKeys.sip(acc.id)
        key.takeIf(::lineKeyWellFormed)?.let { ConsentLookupLine(it, acc.effectiveLabel) }
    }
