package org.evensteven.phone.ui.dialpad

import org.evensteven.phone.R
import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.DeviceContact
import org.evensteven.phone.model.DialpadCallButtonMode
import org.evensteven.phone.model.LineTransportKind
import org.evensteven.phone.model.ListTapBehavior
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.SimServiceState
import org.evensteven.phone.model.SipLineDescriptor
import org.evensteven.phone.model.resolveLegacy
import org.evensteven.phone.routing.CallRouter
import org.evensteven.phone.routing.EmergencyNumberDetector
import org.evensteven.phone.routing.SipTarget

/**
 * Pure dialpad call-decision logic extracted from `DialpadSheet`.
 *
 * Every precedence and quirk below preserves the previous Compose behaviour exactly,
 * including: the IME-Go handler ignoring `ALWAYS_ASK`/`sessionPickedLine` and the
 * emergency override, the dual SIM button label ignoring `sessionPickedLine`, and
 * dual-button enablement testing the *untrimmed* raw number for blankness.
 *
 * One deliberate hardening differs from the old single-button handler: for an
 * emergency-forced call the line id is the *validated* selected SIM
 * (`selectedSim?.id`, or null when there is none) instead of the raw
 * `selectedLineId`. The `CallRouter` emergency outcome is identical either way,
 * because the router re-validates and forces the emergency SIM route itself;
 * a stale raw id can no longer leak through as a supposed SIP/stale line.
 */

/** Result of resolving the persisted selected line against the currently available lines. */
data class ResolvedDialpadLines(
    val selectedSim: SimLineDescriptor?,
    val selectedSip: SipLineDescriptor?,
    val hasValidSelectedLine: Boolean,
    val hasStaleSelection: Boolean
)

/**
 * Resolves [selectedLineId] against [lines] exactly as `DialpadSheet` did:
 * the selected SIM is found among all SIMs, and the selected SIP must be an
 * *enabled* SIP whose id matches (a disabled SIP is not selected).
 * [ResolvedDialpadLines.hasStaleSelection] is true when an id is set but
 * neither line resolves.
 */
fun resolveDialpadLines(
    lines: AvailableLinesSnapshot,
    selectedLineId: CallLineId?
): ResolvedDialpadLines {
    val selectedSim = (selectedLineId as? CallLineId.Sim)?.let { lines.findSim(it) }
    val selectedSip = (selectedLineId as? CallLineId.Sip)?.let { id ->
        lines.enabledSips.firstOrNull { it.id == id }
    }
    val hasValidSelectedLine = selectedSim != null || selectedSip != null
    return ResolvedDialpadLines(
        selectedSim = selectedSim,
        selectedSip = selectedSip,
        hasValidSelectedLine = hasValidSelectedLine,
        hasStaleSelection = selectedLineId != null && !hasValidSelectedLine
    )
}

/**
 * Emergency test preserved from `DialpadSheet`: the emergency candidate extracted
 * from [number] by `CallRouter.extractEmergencyCandidate` must be non-empty and
 * accepted by [emergencyDetector].
 */
fun dialpadIsEmergency(number: String, emergencyDetector: EmergencyNumberDetector): Boolean {
    val candidate = CallRouter.extractEmergencyCandidate(number)
    return candidate.isNotEmpty() && emergencyDetector.isEmergencyNumber(candidate)
}

/**
 * True when a SIP-looking number is entered in SELECTED_LINE mode with a SIM
 * selected, so the dialpad must prompt for a SIP line instead of placing the call.
 */
fun dialpadSipNeedsLine(
    callButtonMode: DialpadCallButtonMode,
    selectedSim: SimLineDescriptor?,
    isSipLikeInput: Boolean
): Boolean =
    callButtonMode == DialpadCallButtonMode.SELECTED_LINE &&
        selectedSim != null &&
        isSipLikeInput

/** The emergency-override notice is shown iff the number is an emergency number forced
 * via SIM while a SIP line is selected. */
fun showDialpadEmergencyOverride(
    isEmergencyNumber: Boolean,
    forceEmergencyViaSim: Boolean,
    selectedSip: SipLineDescriptor?
): Boolean = isEmergencyNumber && forceEmergencyViaSim && selectedSip != null

/** True iff isEmergency && !hasUsableCellular && noSimLineIsSip:
 * the picked internet line (SIP) will be used for the emergency call. */
fun emergencyWillUsePickedInternetLine(
    isEmergency: Boolean,
    hasUsableCellular: Boolean,
    noSimLineIsSip: Boolean
): Boolean = isEmergency && !hasUsableCellular && noSimLineIsSip

/**
 * The resolved-SIP preview to show under the number, or null to show none.
 * Preserved exactly: the preview SIP (`selectedSip`, else the single enabled SIP)
 * must resolve [number] in its domain to a `Resolved` whose uri differs from the
 * trimmed number, the call must not be emergency-forced, and either a SIP is
 * explicitly selected or (in SIM_AND_SIP mode) the input looks SIP-like.
 */
fun dialpadResolvedPreviewToShow(
    number: String,
    callButtonMode: DialpadCallButtonMode,
    selectedSip: SipLineDescriptor?,
    enabledSips: List<SipLineDescriptor>,
    isSipLikeInput: Boolean,
    isEmergencyForced: Boolean
): SipTarget.Result.Resolved? {
    val previewSip = selectedSip ?: enabledSips.singleOrNull()
    if (previewSip == null || number.isBlank()) return null
    val resolvedPreview = (SipTarget.resolve(number, previewSip.domain) as? SipTarget.Result.Resolved)
        ?.takeIf { it.uri != number.trim() }
        ?: return null
    if (isEmergencyForced) return null
    if (selectedSip == null &&
        !(callButtonMode == DialpadCallButtonMode.SIM_AND_SIP && isSipLikeInput)
    ) {
        return null
    }
    return resolvedPreview
}

/** Empty-state message for the line menu, when shown. */
enum class DialpadLineMenuEmptyMessage {
    SIP_URI_NEEDS_SIP_LINE,
    NO_LINES_AVAILABLE
}

/** Section visibility model for the line-selection menu. */
data class DialpadLineMenuModel(
    val showSimSection: Boolean,
    val showDivider: Boolean,
    val showSipSection: Boolean,
    val emptyMessage: DialpadLineMenuEmptyMessage?
)

/**
 * Line-menu sections preserved from `DialpadSheet`: the SIM section is hidden in
 * SIP-only menus, the divider needs both sections' lines present, and the empty
 * message appears only when there are no enabled SIPs and (SIP-only menu or no SIMs).
 */
fun dialpadLineMenuModel(
    sipOnly: Boolean,
    lines: AvailableLinesSnapshot
): DialpadLineMenuModel {
    val enabledSips = lines.enabledSips
    val emptyMessage = if (enabledSips.isEmpty() && (sipOnly || lines.sims.isEmpty())) {
        if (sipOnly) {
            DialpadLineMenuEmptyMessage.SIP_URI_NEEDS_SIP_LINE
        } else {
            DialpadLineMenuEmptyMessage.NO_LINES_AVAILABLE
        }
    } else {
        null
    }
    return DialpadLineMenuModel(
        showSimSection = !sipOnly && lines.sims.isNotEmpty(),
        showDivider = !sipOnly && lines.sims.isNotEmpty() && enabledSips.isNotEmpty(),
        showSipSection = enabledSips.isNotEmpty(),
        emptyMessage = emptyMessage
    )
}

/** Which transport the top selector pill represents. */
enum class DialpadSelectorKind {
    NO_VALID_LINE,
    SIM,
    SIP
}

/** Selector kind for [resolved]: a selected SIM wins, then a selected SIP, else no valid line. */
fun dialpadSelectorKind(resolved: ResolvedDialpadLines): DialpadSelectorKind = when {
    resolved.selectedSim != null -> DialpadSelectorKind.SIM
    resolved.selectedSip != null -> DialpadSelectorKind.SIP
    else -> DialpadSelectorKind.NO_VALID_LINE
}

/**
 * Whether dialling must ask which line to use: `ALWAYS_ASK` tap behaviour, no line
 * picked this session, and not emergency-forced.
 */
fun dialpadAskOnDial(
    listTapBehavior: ListTapBehavior,
    sessionPickedLine: Boolean,
    isEmergencyForced: Boolean
): Boolean =
    listTapBehavior == ListTapBehavior.ALWAYS_ASK &&
        !sessionPickedLine &&
        !isEmergencyForced

/** Outcome decided for a dialpad call action; the UI layer performs it. */
sealed interface DialAction {

    /** Place the call now on [lineId] (null means the router picks, e.g. emergency). */
    data class PlaceCall(
        val number: String,
        val lineId: CallLineId?,
        val displayName: String,
        val withVideo: Boolean
    ) : DialAction

    /**
     * Place the line's voicemail: [number] is `voicemail:` for a SIM line (Android
     * supplies the carrier number) or the SIP account's voicemail number.
     */
    data class PlaceVoicemailCall(
        val number: String,
        val lineId: CallLineId,
        val displayName: String
    ) : DialAction

    /** Show why voicemail cannot be called; never a silent no-op (issue #1461). */
    data class ShowVoicemailMessage(val messageRes: Int, val label: String = "") : DialAction

    /** Ask the user to pick a line, optionally restricted to [filterKind]. */
    data class AskLine(
        val number: String,
        val displayName: String,
        val filterKind: LineTransportKind?,
        val withVideo: Boolean
    ) : DialAction

    /** Open the line menu, restricted to SIP lines when [sipOnly]. */
    data class OpenLineMenu(val sipOnly: Boolean) : DialAction

    /** Do nothing (e.g. blank number). */
    data object None : DialAction
}

/**
 * Everything a decide function needs. Functions trim [rawNumber] internally
 * (blank trimmed input decides [DialAction.None]) and derive the display name
 * via [dialDisplayName] from [quickMatches].
 */
data class DialpadActionInput(
    val rawNumber: String,
    val lines: AvailableLinesSnapshot,
    val resolved: ResolvedDialpadLines,
    val callButtonMode: DialpadCallButtonMode,
    val isSipLikeInput: Boolean,
    val isEmergencyNumber: Boolean,
    val forceEmergencyViaSim: Boolean,
    val listTapBehavior: ListTapBehavior,
    val sessionPickedLine: Boolean,
    val quickMatches: List<DeviceContact> = emptyList(),
)

private val DialpadActionInput.isEmergencyForced: Boolean
    get() = isEmergencyNumber && forceEmergencyViaSim

private val DialpadActionInput.askOnDial: Boolean
    get() = dialpadAskOnDial(listTapBehavior, sessionPickedLine, isEmergencyForced)

/** The validated selected line id (selected SIM first, then selected SIP), or null. */
private val ResolvedDialpadLines.validatedLineId: CallLineId?
    get() = selectedSim?.id ?: selectedSip?.id

/**
 * Single (SELECTED_LINE mode) call button decision, precedence preserved exactly:
 * blank → None; SIP-needs-line → SIP-only line menu; ask-on-dial → ask (SIP-filtered
 * for SIP-like input); no valid line and not emergency-forced → line menu
 * (SIP-only for SIP-like input); emergency-forced → place via the validated selected
 * SIM id or null (the deliberate hardening described at the top of this file);
 * otherwise place via the validated selected line id.
 */
fun decideSingleCall(input: DialpadActionInput): DialAction {
    val trimmed = input.rawNumber.trim()
    if (trimmed.isEmpty()) return DialAction.None
    val displayName = dialDisplayName(trimmed, input.quickMatches)
    val sipNeedsLine = dialpadSipNeedsLine(
        callButtonMode = input.callButtonMode,
        selectedSim = input.resolved.selectedSim,
        isSipLikeInput = input.isSipLikeInput
    )
    return when {
        sipNeedsLine -> DialAction.OpenLineMenu(sipOnly = true)
        input.askOnDial -> DialAction.AskLine(
            number = trimmed,
            displayName = displayName,
            filterKind = if (input.isSipLikeInput) LineTransportKind.SIP else null,
            withVideo = false
        )
        !input.resolved.hasValidSelectedLine && !input.isEmergencyForced -> DialAction.OpenLineMenu(
            sipOnly = input.isSipLikeInput
        )
        input.isEmergencyForced -> DialAction.PlaceCall(
            number = trimmed,
            lineId = input.resolved.selectedSim?.id,
            displayName = displayName,
            withVideo = false
        )
        else -> DialAction.PlaceCall(
            number = trimmed,
            lineId = input.resolved.validatedLineId,
            displayName = displayName,
            withVideo = false
        )
    }
}

/**
 * Dedicated Audio/Video buttons for an explicitly selected SIP line.
 * Precedence preserved: blank → None; ask-on-dial → ask via SIP; a selected SIP →
 * place via it; otherwise None. There is no emergency branch (these buttons are
 * hidden for emergency numbers).
 */
fun decideSelectedSipCall(input: DialpadActionInput, withVideo: Boolean): DialAction {
    val trimmed = input.rawNumber.trim()
    if (trimmed.isEmpty()) return DialAction.None
    val displayName = dialDisplayName(trimmed, input.quickMatches)
    val selectedSip = input.resolved.selectedSip
    // Issue #1262: never start video on a line that cannot do video; the button
    // is hidden anyway, this clamps any other caller that asks for video.
    val video = withVideo && (selectedSip?.canOfferVideo() ?: false)
    return when {
        input.askOnDial -> DialAction.AskLine(
            number = trimmed,
            displayName = displayName,
            filterKind = LineTransportKind.SIP,
            withVideo = video
        )
        selectedSip != null -> DialAction.PlaceCall(
            number = trimmed,
            lineId = selectedSip.id,
            displayName = displayName,
            withVideo = video
        )
        else -> DialAction.None
    }
}

/**
 * Dual-mode "Call via SIP" decision, precedence preserved exactly: blank → None;
 * a single enabled SIP places the call even under `ALWAYS_ASK`; a selected SIP
 * places the call when the tap behaviour is not `ALWAYS_ASK` or a line was picked
 * this session; any enabled SIPs → ask via SIP; otherwise None.
 */
fun decideDualSipCall(input: DialpadActionInput, withVideo: Boolean): DialAction {
    val trimmed = input.rawNumber.trim()
    if (trimmed.isEmpty()) return DialAction.None
    val displayName = dialDisplayName(trimmed, input.quickMatches)
    val enabledSips = input.lines.enabledSips
    val selectedSip = input.resolved.selectedSip
    return when {
        enabledSips.size == 1 -> DialAction.PlaceCall(
            number = trimmed,
            lineId = enabledSips.first().id,
            displayName = displayName,
            withVideo = withVideo && enabledSips.first().canOfferVideo()
        )
        selectedSip != null &&
            (input.listTapBehavior != ListTapBehavior.ALWAYS_ASK || input.sessionPickedLine) ->
            DialAction.PlaceCall(
                number = trimmed,
                lineId = selectedSip.id,
                displayName = displayName,
                withVideo = withVideo && selectedSip.canOfferVideo()
            )
        enabledSips.isNotEmpty() -> DialAction.AskLine(
            number = trimmed,
            displayName = displayName,
            filterKind = LineTransportKind.SIP,
            withVideo = withVideo && enabledSips.any { it.canOfferVideo() }
        )
        else -> DialAction.None
    }
}

/**
 * Dual-mode "Call via SIM" decision, precedence preserved exactly: blank → None;
 * emergency-forced → place via the validated selected SIM id or null; a single SIM
 * → place via it; a selected SIM places the call when the tap behaviour is not
 * `ALWAYS_ASK` or a line was picked this session; any SIMs → ask via SIM; an
 * emergency number with no SIM → router with no line; otherwise None.
 */
fun decideDualSimCall(input: DialpadActionInput): DialAction {
    val trimmed = input.rawNumber.trim()
    if (trimmed.isEmpty()) return DialAction.None
    val displayName = dialDisplayName(trimmed, input.quickMatches)
    val sims = input.lines.sims
    val selectedSim = input.resolved.selectedSim
    return when {
        input.isEmergencyForced -> DialAction.PlaceCall(
            number = trimmed,
            lineId = selectedSim?.id,
            displayName = displayName,
            withVideo = false
        )
        sims.size == 1 -> DialAction.PlaceCall(
            number = trimmed,
            lineId = sims.first().id,
            displayName = displayName,
            withVideo = false
        )
        selectedSim != null &&
            (input.listTapBehavior != ListTapBehavior.ALWAYS_ASK || input.sessionPickedLine) ->
            DialAction.PlaceCall(
                number = trimmed,
                lineId = selectedSim.id,
                displayName = displayName,
                withVideo = false
            )
        sims.isNotEmpty() -> DialAction.AskLine(
            number = trimmed,
            displayName = displayName,
            filterKind = LineTransportKind.SIM,
            withVideo = false
        )
        // The button is never greyed for an emergency number, so the tap must act:
        // the router refuses with a visible reason ("no line"), never silently.
        input.isEmergencyNumber -> DialAction.PlaceCall(
            number = trimmed,
            lineId = null,
            displayName = displayName,
            withVideo = false
        )
        else -> DialAction.None
    }
}

/**
 * Keyboard IME-Go decision, precedence (and quirks) preserved exactly: blank → None;
 * a selected SIP places the call; a single enabled SIP places SIP-like input;
 * SIP-like input asks via SIP; a selected SIM places the call; otherwise ask with
 * no transport filter. This handler deliberately ignores `ALWAYS_ASK`,
 * `sessionPickedLine`, and the emergency override, as the original did.
 */
fun decideKeyboardGoCall(input: DialpadActionInput): DialAction {
    val trimmed = input.rawNumber.trim()
    if (trimmed.isEmpty()) return DialAction.None
    val displayName = dialDisplayName(trimmed, input.quickMatches)
    val enabledSips = input.lines.enabledSips
    val selectedSip = input.resolved.selectedSip
    val selectedSim = input.resolved.selectedSim
    return when {
        selectedSip != null -> DialAction.PlaceCall(
            number = trimmed,
            lineId = selectedSip.id,
            displayName = displayName,
            withVideo = false
        )
        enabledSips.size == 1 && input.isSipLikeInput -> DialAction.PlaceCall(
            number = trimmed,
            lineId = enabledSips.first().id,
            displayName = displayName,
            withVideo = false
        )
        input.isSipLikeInput -> DialAction.AskLine(
            number = trimmed,
            displayName = displayName,
            filterKind = LineTransportKind.SIP,
            withVideo = false
        )
        selectedSim != null -> DialAction.PlaceCall(
            number = trimmed,
            lineId = selectedSim.id,
            displayName = displayName,
            withVideo = false
        )
        else -> DialAction.AskLine(
            number = trimmed,
            displayName = displayName,
            filterKind = null,
            withVideo = false
        )
    }
}

/**
 * Voicemail decision for holding `1` on an empty dial field (issue #1461): call
 * voicemail on the line the dialpad would use. A non-empty field changes nothing.
 * SIM: `voicemail:` URI with that line's phone account so Android supplies the
 * number; SIP: the account's voicemail number (issue #1462), empty = message.
 * Never a silent no-op: every blocking reason shows a message.
 */
fun decideVoicemailCall(
    fieldEmpty: Boolean,
    lines: AvailableLinesSnapshot,
    selectedLineId: CallLineId?
): DialAction {
    if (!fieldEmpty) return DialAction.None
    val resolved = resolveDialpadLines(lines, selectedLineId)
    val sim = resolved.selectedSim
    if (sim != null) {
        val avail = simLineAvailability(sim)
        if (!avail.enabled) {
            return DialAction.ShowVoicemailMessage(offlineMessageRes(avail.cause), sim.effectiveLabel)
        }
        return DialAction.PlaceVoicemailCall(
            number = "voicemail:",
            lineId = sim.id,
            displayName = ""
        )
    }
    val sip = resolved.selectedSip
    if (sip != null) {
        val number = sip.voicemailNumber.trim()
        if (number.isEmpty()) {
            return DialAction.ShowVoicemailMessage(R.string.voicemail_number_not_set, sip.effectiveLabel)
        }
        return DialAction.PlaceVoicemailCall(
            number = number,
            lineId = sip.id,
            displayName = ""
        )
    }
    return DialAction.ShowVoicemailMessage(R.string.route_err_no_line)
}

/** String resource template for a line's offline reason, exactly like the dialpad reason line. */
private fun offlineMessageRes(cause: LineUnavailableCause?): Int = when (cause) {
    LineUnavailableCause.SIM_NO_SERVICE -> R.string.dialpad_sim_no_service
    LineUnavailableCause.SIM_AIRPLANE_MODE -> R.string.dialpad_sim_airplane
    LineUnavailableCause.SIM_ABSENT -> R.string.dialpad_sim_absent
    else -> R.string.dialpad_line_offline
}

/** Enablement of the dual-mode SIM and SIP buttons. */
data class DualCallButtonState(
    val canCallSim: Boolean,
    val canCallSip: Boolean
)

/** #750 pure availability result for one dial line. */
enum class LineUnavailableCause {
    SIP_NOT_REGISTERED,
    SIM_NO_SERVICE,
    SIM_AIRPLANE_MODE,
    SIM_ABSENT
}

data class LineAvailability(
    val enabled: Boolean,
    val cause: LineUnavailableCause?,
    val label: String
)

data class DualCallAvailability(
    val sim: LineAvailability,
    val sip: LineAvailability
)

fun sipLineAvailability(sip: SipLineDescriptor): LineAvailability =
    if (sip.enabled && sip.registrationState == RegistrationState.REGISTERED) {
        LineAvailability(enabled = true, cause = null, label = sip.effectiveLabel)
    } else {
        LineAvailability(
            enabled = false,
            cause = LineUnavailableCause.SIP_NOT_REGISTERED,
            label = sip.effectiveLabel
        )
    }

fun simLineAvailability(sim: SimLineDescriptor): LineAvailability = when (sim.serviceState) {
    SimServiceState.IN_SERVICE,
    SimServiceState.UNKNOWN -> LineAvailability(true, null, sim.effectiveLabel)
    SimServiceState.OUT_OF_SERVICE ->
        LineAvailability(false, LineUnavailableCause.SIM_NO_SERVICE, sim.effectiveLabel)
    SimServiceState.AIRPLANE_MODE ->
        LineAvailability(false, LineUnavailableCause.SIM_AIRPLANE_MODE, sim.effectiveLabel)
    SimServiceState.SIM_ABSENT ->
        LineAvailability(false, LineUnavailableCause.SIM_ABSENT, sim.effectiveLabel)
}

fun selectedLineAvailability(
    selectedLineId: CallLineId?,
    lines: AvailableLinesSnapshot,
    fallbackLabel: String = ""
): LineAvailability? = when (selectedLineId) {
    null -> null
    is CallLineId.Sim ->
        lines.findSim(selectedLineId)?.let(::simLineAvailability)
            ?: LineAvailability(false, LineUnavailableCause.SIM_ABSENT, fallbackLabel)
    is CallLineId.LegacySim -> {
        val resolved = resolveLegacy(selectedLineId, lines.sims.map { it.id })
        resolved?.let(lines::findSim)?.let(::simLineAvailability)
            ?: LineAvailability(false, LineUnavailableCause.SIM_ABSENT, fallbackLabel)
    }
    is CallLineId.Sip ->
        lines.findSip(selectedLineId)?.let(::sipLineAvailability)
            ?: LineAvailability(false, LineUnavailableCause.SIP_NOT_REGISTERED, fallbackLabel)
}

fun dialpadDualAvailability(
    lines: AvailableLinesSnapshot,
    selectedSim: SimLineDescriptor? = null,
    selectedSip: SipLineDescriptor? = null
): DualCallAvailability {
    // Judge the line a tap would use: the only line, else the selected one. With
    // neither, the button opens the picker, so any usable line enables it.
    val directSim = lines.sims.singleOrNull() ?: selectedSim
    val directSip = lines.enabledSips.singleOrNull() ?: selectedSip
    val sim = directSim?.let(::simLineAvailability)
        ?: lines.sims.firstOrNull { simLineAvailability(it).enabled }
            ?.let(::simLineAvailability)
        ?: lines.sims.firstOrNull()?.let(::simLineAvailability)
        ?: LineAvailability(false, LineUnavailableCause.SIM_ABSENT, "")
    val sip = directSip?.let(::sipLineAvailability)
        ?: lines.enabledSips.firstOrNull { sipLineAvailability(it).enabled }
            ?.let(::sipLineAvailability)
        ?: lines.enabledSips.firstOrNull()?.let(::sipLineAvailability)
        ?: LineAvailability(false, LineUnavailableCause.SIP_NOT_REGISTERED, "")
    return DualCallAvailability(sim = sim, sip = sip)
}

/** The single line whose inline reason explains the greyed call surface, or null. */
fun dialpadReasonFor(
    callButtonMode: DialpadCallButtonMode,
    selectedLineId: CallLineId?,
    selectedAvailability: LineAvailability?,
    dualAvailability: DualCallAvailability,
    isSipLikeInput: Boolean,
    isEmergencyNumber: Boolean
): LineAvailability? {
    if (isEmergencyNumber) return null
    if (callButtonMode == DialpadCallButtonMode.SIM_AND_SIP) {
        val sim = dualAvailability.sim
        val sip = dualAvailability.sip
        return when {
            isSipLikeInput && !sip.enabled -> sip
            !sim.enabled && sip.enabled -> sim
            !sip.enabled && sim.enabled -> sip
            !sip.enabled && !sim.enabled ->
                if (selectedLineId is CallLineId.Sip) sip else sim
            else -> null
        }
    }
    return selectedAvailability?.takeIf { !it.enabled }
}

/**
 * Whether the single call button (or the SIP Audio/Video pair) is enabled.
 * An emergency number is never greyed: not by line state, a refusal or a setting.
 * A button that only opens the line menu or picker is never greyed either.
 */
fun dialpadSingleCallEnabled(
    rawNumber: String,
    actionKind: DialpadSingleButtonActionKind,
    selected: LineAvailability?,
    selectedLineId: CallLineId?,
    refused: Boolean,
    refusedLineId: CallLineId?,
    isEmergencyNumber: Boolean
): Boolean = when {
    rawNumber.isBlank() -> false
    isEmergencyNumber -> true
    actionKind != DialpadSingleButtonActionKind.PLACE_CALL -> true
    refused && (refusedLineId == null || refusedLineId == selectedLineId) -> false
    else -> selected?.enabled != false
}

/**
 * Dual-mode button enablement (#750 live availability). An emergency number
 * enables the buttons whatever the line state, refusal or settings. Otherwise a
 * refusal greys only the transport that was refused (both when unknown).
 */
fun dialpadDualCallButtonState(
    rawNumber: String,
    lines: AvailableLinesSnapshot,
    isSipLikeInput: Boolean,
    isEmergencyNumber: Boolean,
    selectedSim: SimLineDescriptor? = null,
    selectedSip: SipLineDescriptor? = null,
    refused: Boolean = false,
    refusedLineId: CallLineId? = null
): DualCallButtonState {
    val dual = dialpadDualAvailability(lines, selectedSim, selectedSip)
    val simRefused = refused && refusedLineId !is CallLineId.Sip
    val sipRefused = refused && (refusedLineId == null || refusedLineId is CallLineId.Sip)
    val simUsable = isEmergencyNumber || (dual.sim.enabled && !simRefused)
    // With no enabled SIP account a tap would do nothing, even for an emergency.
    val sipUsable = if (isEmergencyNumber) {
        lines.enabledSips.isNotEmpty()
    } else {
        dual.sip.enabled && !sipRefused
    }
    return DualCallButtonState(
        canCallSim = rawNumber.isNotBlank() && !isSipLikeInput && simUsable,
        canCallSip = rawNumber.isNotBlank() && sipUsable
    )
}

/** Label shown on the dual-mode SIM button. */
sealed interface DialpadSimButtonLabel {

    /** A specific line's effective label, e.g. the only SIM or the selected SIM. */
    data class Specific(val label: String) : DialpadSimButtonLabel

    /** Generic "Call via SIM" label. */
    data object GenericCallViaSim : DialpadSimButtonLabel

    /** Emergency call label (emergency-forced). */
    data object EmergencyCall : DialpadSimButtonLabel
}

/**
 * Dual SIM button label, precedence preserved exactly: emergency-forced →
 * [DialpadSimButtonLabel.EmergencyCall]; a single SIM → its label; a selected SIM
 * under a non-`ALWAYS_ASK` tap behaviour → its label (note this rule, unlike the
 * dual SIM *decision*, deliberately does not include `sessionPickedLine`);
 * otherwise [DialpadSimButtonLabel.GenericCallViaSim].
 */
fun dialpadSimButtonLabel(
    lines: AvailableLinesSnapshot,
    selectedSim: SimLineDescriptor?,
    listTapBehavior: ListTapBehavior,
    isEmergencyForced: Boolean
): DialpadSimButtonLabel = when {
    isEmergencyForced -> DialpadSimButtonLabel.EmergencyCall
    lines.sims.size == 1 -> DialpadSimButtonLabel.Specific(lines.sims.first().effectiveLabel)
    selectedSim != null && listTapBehavior != ListTapBehavior.ALWAYS_ASK ->
        DialpadSimButtonLabel.Specific(selectedSim.effectiveLabel)
    else -> DialpadSimButtonLabel.GenericCallViaSim
}

/** Visual flavour of the single call button. */
enum class DialpadSingleButtonFlavor {
    SIP_NEEDS_LINE,
    EMERGENCY,
    ASK_LINE,
    SIM_LINE,
    SIP_LINE,
    NO_LINE
}

/** What tapping the single call button will do. */
enum class DialpadSingleButtonActionKind {
    PLACE_CALL,
    ASK_LINE,
    OPEN_LINE_MENU,
    OPEN_SIP_LINE_MENU
}

/** Derived state of the single (SELECTED_LINE mode) call button. */
data class DialpadSingleButtonState(
    val flavor: DialpadSingleButtonFlavor,
    val actionKind: DialpadSingleButtonActionKind,
    val canPlace: Boolean,
    val askOnDial: Boolean,
    val sipNeedsLine: Boolean,
    val showSipAudioVideoButtons: Boolean
)

/**
 * Dual-mode SIP video button visibility (issue #1262): the button may exist only
 * when the video call it starts can actually carry video on the line it would
 * use - the same line [decideDualSipCall] places on. Ask-line flows keep video
 * while any enabled SIP line can do video; the video pick then lists only the
 * capable lines, so no pick can land on a line that cannot.
 */
fun dialpadDualSipVideoAllowed(
    lines: AvailableLinesSnapshot,
    resolved: ResolvedDialpadLines,
    listTapBehavior: ListTapBehavior,
    sessionPickedLine: Boolean
): Boolean {
    val enabledSips = lines.enabledSips
    val selectedSip = resolved.selectedSip
    return when {
        enabledSips.size == 1 -> enabledSips.first().canOfferVideo()
        selectedSip != null &&
            (listTapBehavior != ListTapBehavior.ALWAYS_ASK || sessionPickedLine) ->
            selectedSip.canOfferVideo()
        enabledSips.isNotEmpty() -> enabledSips.any { it.canOfferVideo() }
        else -> false
    }
}

/**
 * Single-button state preserved exactly: flavour precedence SIP-needs-line >
 * emergency-forced > ask-on-dial > selected SIM > selected SIP > no line;
 * `canPlace` tests the *untrimmed* [rawNumber] for blankness and needs
 * ask-on-dial, a valid selected line, or emergency-forced (and never
 * SIP-needs-line); the dedicated SIP Audio/Video buttons show for a selected
 * SIP on a non-emergency number (using [isEmergencyNumber], not emergency-forced)
 * whose line can actually carry video (issue #1262: account video permission,
 * not an audio-only provider domain, no previous 488/415/606 video refusal);
 * action-kind precedence SIP-needs-line → ask-on-dial → no valid line → place.
 */
fun dialpadSingleButtonState(
    rawNumber: String,
    resolved: ResolvedDialpadLines,
    callButtonMode: DialpadCallButtonMode,
    isSipLikeInput: Boolean,
    isEmergencyNumber: Boolean,
    forceEmergencyViaSim: Boolean,
    listTapBehavior: ListTapBehavior,
    sessionPickedLine: Boolean
): DialpadSingleButtonState {
    val isEmergencyForced = isEmergencyNumber && forceEmergencyViaSim
    val askOnDial = dialpadAskOnDial(listTapBehavior, sessionPickedLine, isEmergencyForced)
    val sipNeedsLine = dialpadSipNeedsLine(callButtonMode, resolved.selectedSim, isSipLikeInput)
    val flavor = when {
        sipNeedsLine -> DialpadSingleButtonFlavor.SIP_NEEDS_LINE
        isEmergencyForced -> DialpadSingleButtonFlavor.EMERGENCY
        askOnDial -> DialpadSingleButtonFlavor.ASK_LINE
        resolved.selectedSim != null -> DialpadSingleButtonFlavor.SIM_LINE
        resolved.selectedSip != null -> DialpadSingleButtonFlavor.SIP_LINE
        else -> DialpadSingleButtonFlavor.NO_LINE
    }
    val actionKind = when {
        sipNeedsLine -> DialpadSingleButtonActionKind.OPEN_SIP_LINE_MENU
        askOnDial -> DialpadSingleButtonActionKind.ASK_LINE
        !resolved.hasValidSelectedLine && !isEmergencyForced ->
            if (isSipLikeInput) {
                DialpadSingleButtonActionKind.OPEN_SIP_LINE_MENU
            } else {
                DialpadSingleButtonActionKind.OPEN_LINE_MENU
            }
        else -> DialpadSingleButtonActionKind.PLACE_CALL
    }
    return DialpadSingleButtonState(
        flavor = flavor,
        actionKind = actionKind,
        canPlace = rawNumber.isNotBlank() &&
            !sipNeedsLine &&
            (askOnDial || resolved.hasValidSelectedLine || isEmergencyForced),
        askOnDial = askOnDial,
        sipNeedsLine = sipNeedsLine,
        showSipAudioVideoButtons = resolved.selectedSip != null && !isEmergencyNumber &&
            resolved.selectedSip.canOfferVideo()
    )
}
