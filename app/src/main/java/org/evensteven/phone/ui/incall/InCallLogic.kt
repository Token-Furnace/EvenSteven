package org.evensteven.phone.ui.incall

import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.PeerIdentity
import org.evensteven.phone.model.SecondaryCallInfo
import org.evensteven.phone.model.SipFailureText
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.model.UnifiedCallState
import org.evensteven.phone.model.VideoFailure
import org.evensteven.phone.sip.CauseChain
import org.evensteven.phone.sip.isFailureClass
import java.util.Locale

/**
 * Pure in-call UI predicates and helpers extracted from InCallActivity.
 *
 * No Android or Compose dependencies: Compose state (remember/LaunchedEffect) and
 * platform calls (WakeLock, coordinator) stay in the activity and wire these results.
 * Semantics mirror the original inline expressions exactly, including quirks noted
 * per-function. Primitive-argument overloads are the core API; UnifiedCallInfo
 * overloads are thin delegations for convenient wiring.
 *
 * [InCallLogic] at the end of this file is a facade over these top-level functions
 * matching the call-site shapes already used in InCallActivity/InCallScreen
 * (see its KDoc for the two deliberate differences).
 */

/** Phases during which the proximity lock may engage (original LaunchedEffect set). */
val PROXIMITY_LOCK_PHASES: Set<CallPhase> = setOf(
    CallPhase.DIALING,
    CallPhase.RINGING,
    CallPhase.INCOMING,
    CallPhase.CONNECTING,
    CallPhase.ACTIVE,
    CallPhase.ON_HOLD
)

/** Phases where the avatar pulsing ring animates (original inline set). */
val PULSING_PHASES: Set<CallPhase> = setOf(
    CallPhase.DIALING,
    CallPhase.RINGING,
    CallPhase.INCOMING,
    CallPhase.CONNECTING
)

// ---------------------------------------------------------------------------
// Proximity lock
// ---------------------------------------------------------------------------

/**
 * Smart proximity lock: earpiece route only, live phase only (see
 * [PROXIMITY_LOCK_PHASES]), and never while the video call flag is set or the
 * DTMF keypad is open. A null phase/route never locks.
 */
fun shouldLockProximity(
    phase: CallPhase?,
    audioRoute: AudioRoute?,
    isVideoCall: Boolean,
    showKeypad: Boolean
): Boolean =
    !showKeypad &&
        !isVideoCall &&
        audioRoute == AudioRoute.EARPIECE &&
        phase in PROXIMITY_LOCK_PHASES

/** Null call never locks; otherwise delegates to the primitive predicate. */
fun shouldLockProximity(call: UnifiedCallInfo?, showKeypad: Boolean): Boolean =
    call != null &&
        shouldLockProximity(call.phase, call.audioRoute, call.isVideoCall, showKeypad)

// ---------------------------------------------------------------------------
// Video stage
// ---------------------------------------------------------------------------

/**
 * Full-screen remote video stage: SIP only, never during the incoming phase, and
 * only when local or remote video is enabled. A null transport/phase never shows.
 */
fun shouldShowVideoStage(
    transportType: CallTransportType?,
    phase: CallPhase?,
    localVideoEnabled: Boolean,
    remoteVideoEnabled: Boolean
): Boolean =
    transportType == CallTransportType.SIP &&
        phase != null &&
        phase != CallPhase.INCOMING &&
        (localVideoEnabled || remoteVideoEnabled)

/** Null call never shows the stage; otherwise delegates to the primitive predicate. */
fun shouldShowVideoStage(call: UnifiedCallInfo?): Boolean =
    call != null &&
        shouldShowVideoStage(
            call.transportType,
            call.phase,
            call.localVideoEnabled,
            call.remoteVideoEnabled
        )

/** Local PiP preview: shown only on a live video stage with local video on and the own picture not hidden. */
fun shouldShowLocalVideoPip(showVideoStage: Boolean, localVideoEnabled: Boolean, selfViewVisible: Boolean = true): Boolean =
    showVideoStage && localVideoEnabled && selfViewVisible

/**
 * #1360: video captions render only when the reducer says captions are
 * visible AND the user has not turned captions off from the controls.
 */
fun shouldShowVideoCaptions(captionsEnabled: Boolean, captionsVisible: Boolean): Boolean =
    captionsEnabled && captionsVisible

/** Null call never shows the PiP; otherwise stage predicate plus local video flag plus own-picture visibility. */
fun shouldShowLocalVideoPip(call: UnifiedCallInfo?): Boolean =
    call != null && shouldShowVideoStage(call) && call.localVideoEnabled && call.selfViewVisible

/**
 * Issue #631: the remote picture is live only while remote video is
 * negotiated and the call is not on hold. A held call or a peer that turned
 * video off sends no more frames, so the last received frame would otherwise
 * stay frozen on screen (privacy). This extends the existing
 * [UnifiedCallInfo.remoteVideoEnabled] and [UnifiedCallInfo.isOnHold]
 * derivation instead of adding a parallel state machine; the engine already
 * folds the negotiated direction (SendRecv/RecvOnly = remote on) into
 * [UnifiedCallInfo.remoteVideoEnabled].
 */
fun remoteVideoActive(remoteVideoEnabled: Boolean, onHold: Boolean): Boolean =
    remoteVideoEnabled && !onHold

/** Null call has no live remote picture; otherwise delegates to the primitive form. */
fun remoteVideoActive(call: UnifiedCallInfo?): Boolean =
    call != null && remoteVideoActive(call.remoteVideoEnabled, call.isOnHold)

/**
 * Issue #631: the remote video surface may be composed (and bound to the
 * engine) only while [remoteVideoActive] on a [shouldShowVideoStage] call.
 * When false the surface must be hidden/covered in the same composition, so
 * no stale frame survives.
 */
fun shouldShowRemoteVideoSurface(call: UnifiedCallInfo?): Boolean =
    call != null && shouldShowVideoStage(call) && remoteVideoActive(call)

/**
 * Issue #631: avatar + "video is off" placeholder shown over the stage while
 * the remote picture is not live (remote video off or call on hold) but the
 * call still has a video stage (e.g. local video is on).
 */
fun shouldShowRemoteVideoOffPlaceholder(call: UnifiedCallInfo?): Boolean =
    call != null && shouldShowVideoStage(call) && !remoteVideoActive(call)

/**
 * The front/back camera-switch tile is offered only when the local camera is
 * sending and the engine can switch to another device (a second real camera or
 * an engine-reported capability). [canSwitchCamera] is false when there is no
 * second device or the engine reports no switch capability. Hold is checked by
 * the call overload, because [localVideoEnabled] stays true on a held call. SIP-only gating stays at the
 * call site (the tile is only composed inside the SIP control deck), so this
 * predicate stays transport-neutral like [shouldShowLocalVideoPip].
 */
fun shouldShowSwitchCameraTile(localVideoEnabled: Boolean, canSwitchCamera: Boolean): Boolean =
    localVideoEnabled && canSwitchCamera

/** Null or held call never offers a flip; otherwise delegates to the primitive form. */
fun shouldShowSwitchCameraTile(call: UnifiedCallInfo?): Boolean =
    call != null && !call.isOnHold &&
        shouldShowSwitchCameraTile(call.localVideoEnabled, call.canSwitchCamera)

// ---------------------------------------------------------------------------
// Video overlay: identity scrim + control auto-hide (media slice)
// ---------------------------------------------------------------------------

/**
 * Alpha of the black scrim behind the caller identity while the full-screen
 * video stage is shown. Worst case is white text over a pure white video
 * frame: the scrim composites the background to (1 - alpha) * 255 = 97,
 * whose relative luminance leaves ~6.2:1 against white (WCAG AA needs 4.5).
 * The UI and the contrast test share this constant so the value cannot drift.
 */
const val VIDEO_HEADER_SCRIM_ALPHA: Float = 0.62f

/** Idle time before the video-call control deck auto-hides. */
const val CONTROLS_AUTO_HIDE_MS: Long = 4_000L

/** Duration of the slow fade-out once the control deck auto-hides. */
const val CONTROLS_FADE_OUT_MS: Int = 1_000

/** Duration of the quick fade-in when the control deck comes back. */
const val CONTROLS_FADE_IN_MS: Int = 150

/**
 * The caller identity is drawn white on the dark scrim exactly while the
 * video stage is shown; audio calls keep the theme's onSurface palette.
 */
fun headerOnVideoScrim(showVideoStage: Boolean): Boolean = showVideoStage

/**
 * Any active accessibility aid disables auto-hide: TalkBack touch
 * exploration or any other enabled accessibility service (switch access,
 * magnification with controls, ...). A control deck that vanishes for a
 * screen-reader user is a trap, so both signals are honoured.
 */
fun accessibilityEnabledForAutoHide(
    touchExplorationEnabled: Boolean,
    accessibilityServiceEnabled: Boolean
): Boolean = touchExplorationEnabled || accessibilityServiceEnabled

/** Auto-hide applies only on the video stage and never with a11y active. */
fun autoHideEligible(showVideoStage: Boolean, a11yEnabled: Boolean): Boolean =
    showVideoStage && !a11yEnabled

/**
 * Modes that must keep the control deck composed (ccpump defect on #636):
 * an open DTMF keypad (its tile is the only close control) and a held call
 * (the Resume tile is the only way back). Hiding either traps the UI state
 * even though a stage tap recovers it.
 */
fun autoHideSuppressedByMode(keypadVisible: Boolean, callOnHold: Boolean): Boolean =
    keypadVisible || callOnHold

/**
 * Effective visibility of the auto-hideable part of the control deck
 * (everything except the always-visible mute and hangup). Outside an
 * auto-hide-eligible call the deck is always shown; on an eligible one it
 * follows the interaction timer.
 */
fun controlsPanelVisible(
    showVideoStage: Boolean,
    a11yEnabled: Boolean,
    controlsVisible: Boolean,
    keypadVisible: Boolean = false,
    callOnHold: Boolean = false
): Boolean = !autoHideEligible(showVideoStage, a11yEnabled) ||
    controlsVisible ||
    autoHideSuppressedByMode(keypadVisible, callOnHold)

// ---------------------------------------------------------------------------
// Avatar
// ---------------------------------------------------------------------------

/** True when the avatar pulsing ring animates for [phase]; null never pulses. */
fun isPulsing(phase: CallPhase?): Boolean = phase in PULSING_PHASES

/** Null call never pulses; otherwise delegates to the primitive predicate. */
fun isPulsing(call: UnifiedCallInfo?): Boolean =
    call != null && isPulsing(call.phase)

/**
 * Whether [remoteName] must not yield a letter initial: blank after trimming,
 * a SIP/SIPS URI, anything containing '@', or a label with no letter at all
 * (e.g. a bare number). Exact original avatar logic.
 */
fun looksLikeSipUriOrNumber(remoteName: String?): Boolean {
    val displayLabel = remoteName?.trim().orEmpty()
    return displayLabel.isBlank() ||
        displayLabel.startsWith("sip:", ignoreCase = true) ||
        displayLabel.startsWith("sips:", ignoreCase = true) ||
        displayLabel.contains('@') ||
        displayLabel.none { it.isLetter() }
}

/**
 * First letter of the trimmed [remoteName], uppercased, or null when
 * [looksLikeSipUriOrNumber] (caller then falls back to a person icon).
 * Note the original uses remoteName only, never the remote number.
 */
fun avatarInitial(remoteName: String?): String? =
    if (looksLikeSipUriOrNumber(remoteName)) {
        null
    } else {
        remoteName?.trim()?.firstOrNull { it.isLetter() }?.uppercaseChar()?.toString()
    }

/** Avatar initial for a call (its remoteName); null call yields null. */
fun avatarInitialForCall(call: UnifiedCallInfo?): String? =
    call?.let { avatarInitial(it.remoteName) }

// ---------------------------------------------------------------------------
// Caller source label (issue #37 A3, staged)
// ---------------------------------------------------------------------------

/**
 * Whether a caller-name source label may be shown for a call (issue #37 A3).
 *
 * STAGED ONLY: no UI calls this yet, and it changes no behaviour. A later
 * wiring change consumes it (in-call first; see the A3 audit) by passing
 * [presentationAllowsName] as `showName` from
 * `presentationAllowsIdentity(...)` in model/CallerPresentation.kt (issue
 * #29) — the single policy place. Do not re-derive it from the resolved
 * name/number text and do not substitute `showNumber` or `allowLookup`: a
 * RESTRICTED/PAYPHONE *name* presentation hides the label even when the
 * number may show (and vice versa), so only `showName` matches the name
 * whose provenance the label describes.
 *
 * Visible only for sources with a meaningful, human-checkable provenance:
 * [CallerNameSource.CONTACT] (saved contact), [CallerNameSource.NETWORK]
 * (caller-supplied CNAP, explicitly not verified) and
 * [CallerNameSource.SIP_FROM] (SIP From display name). Every other source
 * is hidden even when the name may show:
 * [CallerNameSource.SYSTEM_CACHED] (recents cache; Android does not expose
 * its provenance), [CallerNameSource.NUMBER] (the label would merely repeat
 * the number), [CallerNameSource.CONFERENCE] (synthetic conference label)
 * and [CallerNameSource.UNKNOWN] (including the both-fields-gated collapse).
 * When [presentationAllowsName] is false the result is false for every
 * source — fail closed even if an upstream path populated a source without
 * gating it. Future [CallerNameSource] values are likewise hidden until
 * deliberately added here.
 *
 * Personal labels from A2 are not a [CallerNameSource] and are deliberately
 * not handled here; whether a personal label replaces or annotates the
 * source label is a maintainer decision for that work, not for this staging.
 */
fun callerSourceLabelVisible(source: CallerNameSource, presentationAllowsName: Boolean): Boolean =
    presentationAllowsName &&
        (source == CallerNameSource.CONTACT ||
            source == CallerNameSource.NETWORK ||
            source == CallerNameSource.SIP_FROM)

/** Null call never shows a source label; otherwise delegates to the primitive predicate. */
fun callerSourceLabelVisible(call: UnifiedCallInfo?, presentationAllowsName: Boolean): Boolean =
    call != null && callerSourceLabelVisible(call.nameSource, presentationAllowsName)

/**
 * Icon-only caller-source badge for the live in-call summary (issue #37 badge
 * slice). [NUMBER] stands for a dialed-number/hash identity, not a name.
 */
enum class CallerSourceBadge { CONTACT, NETWORK, NUMBER }

/**
 * Badge for the source of [call]'s displayed name, or null when none may show.
 *
 * Gated by [callerSourceLabelVisible] exactly: a null call, a disallowed name
 * presentation, or any source that predicate hides yields null. Mapping:
 * [CallerNameSource.CONTACT] -> [CallerSourceBadge.CONTACT],
 * [CallerNameSource.NETWORK] -> [CallerSourceBadge.NETWORK],
 * [CallerNameSource.NUMBER] -> [CallerSourceBadge.NUMBER]; UNKNOWN, CONFERENCE
 * and every other source map to null. Note [callerSourceLabelVisible]
 * currently hides NUMBER (a text label would merely repeat the number), so a
 * NUMBER source renders no badge today; keeping the mapping here makes the
 * badge follow the label policy automatically if that policy changes.
 * NETWORK is caller-supplied (CNAP) and must never be presented as a
 * verified contact: it gets its own badge and icon.
 */
fun callerSourceBadge(call: UnifiedCallInfo?, presentationAllowsName: Boolean): CallerSourceBadge? {
    if (call == null || !callerSourceLabelVisible(call, presentationAllowsName)) return null
    return when (call.nameSource) {
        CallerNameSource.CONTACT -> CallerSourceBadge.CONTACT
        CallerNameSource.NETWORK -> CallerSourceBadge.NETWORK
        CallerNameSource.NUMBER -> CallerSourceBadge.NUMBER
        CallerNameSource.UNKNOWN,
        CallerNameSource.CONFERENCE,
        CallerNameSource.BUILT_IN -> null
        // SIP_FROM, SYSTEM_CACHED and future values: fail closed until
        // deliberately classified here.
        else -> null
    }
}

/**
 * Saved-contact badge for an internet (SIP) leg whose title already comes
 * from the user's own contacts (#37).
 *
 * A SIP leg carries no carrier presentation tier, so its call model never
 * resolves a saved contact into [CallerNameSource.CONTACT]; the saved name
 * is overlaid at draw time ([CallPeerUi.contactNameOf]) and
 * [PeerIdentity.number] is non-null exactly when that overlay hit: the
 * title is the saved contact and its number rides beside it. This badge
 * says so with the same CONTACT provenance as a cellular saved contact,
 * gated by the same label policy ([callerSourceLabelVisible]) so a name the
 * presentation disallows never gets a badge, and it never fires when no
 * saved contact resolved (a caller-supplied SIP From name stays fail-closed
 * unbadged, never presented as verified).
 */
fun sipSavedContactBadge(
    call: UnifiedCallInfo?,
    peer: PeerIdentity?,
    presentationAllowsName: Boolean
): CallerSourceBadge? {
    if (call == null || peer == null) return null
    if (call.transportType != CallTransportType.SIP) return null
    // A merged internet conference is named by its conference label like a
    // cellular one (cellular always resolves CONFERENCE, which badges
    // nothing); the saved-contact badge must not ride beside it.
    if (call.isConference) return null
    // Fail closed: no saved-contact overlay, no badge.
    if (peer.number == null) return null
    // The badge says the title came from the user's own contacts. On a live
    // SIP leg only SIP_FROM/NUMBER/UNKNOWN can reach this fallback (CONTACT
    // is already badged upstream, and any other source must stay fail
    // closed rather than badge a name whose provenance is not the overlay).
    if (call.nameSource != CallerNameSource.SIP_FROM &&
        call.nameSource != CallerNameSource.NUMBER &&
        call.nameSource != CallerNameSource.UNKNOWN
    ) return null
    if (!callerSourceLabelVisible(CallerNameSource.CONTACT, presentationAllowsName)) return null
    return CallerSourceBadge.CONTACT
}

/**
 * Whether [info]'s caller-name presentation allows the name to show
 * (issue #29/#30), carried on [UnifiedCallInfo.callerNameAllowsName] from
 * `presentationAllowsIdentity(...).showName`. Fail-closed: a null call
 * never allows the name. Callers pass this as `presentationAllowsName` to
 * the badge/label predicates and the photo decode, instead of deriving it
 * from the displayed name/number text.
 */
fun callerNameAllowsNameFor(info: UnifiedCallInfo?): Boolean =
    info?.callerNameAllowsName ?: false

// ---------------------------------------------------------------------------
// Audio route
// ---------------------------------------------------------------------------

/**
 * Two-route cycle from the original tile click: SPEAKER goes to EARPIECE and
 * every other current route (EARPIECE, BLUETOOTH, WIRED_HEADSET) goes to SPEAKER.
 */
fun nextAudioRoute(current: AudioRoute): AudioRoute =
    if (current == AudioRoute.SPEAKER) AudioRoute.EARPIECE else AudioRoute.SPEAKER

/**
 * #1165: offered-aware tile cycle. Never cycles TO a route the device
 * does not offer (e.g. EARPIECE on an earpiece-less device would stick
 * the tile on "Phone" while sound stays on the loudspeaker): stay on
 * the current route when offered, else SPEAKER when offered, else the
 * legacy next. Null [offeredRoutes] keeps the legacy cycle.
 */
fun nextAudioRoute(current: AudioRoute, offeredRoutes: Set<AudioRoute>?): AudioRoute {
    val next = nextAudioRoute(current)
    if (offeredRoutes == null || next in offeredRoutes) return next
    return if (current in offeredRoutes) current
    else AudioRoute.SPEAKER.takeIf { it in offeredRoutes } ?: next
}

/** More than two available routes need the picker dialog instead of cycling. */
fun needsAudioRouteDialog(availableRoutes: Collection<AudioRoute>): Boolean =
    availableRoutes.size > 2

/** Count form of [needsAudioRouteDialog]. */
fun needsAudioRouteDialog(availableRouteCount: Int): Boolean =
    availableRouteCount > 2

/**
 * What the in-call UI may show for the audio route (issue #56 slice B).
 * [primary] is the playback route to display, [capture] the microphone route
 * only when it differs from [primary], [mismatch] when a confirmed value
 * contradicts the request, and [pending] when a requested playback route has
 * not been confirmed or observed yet (the tile then says so via its
 * stateDescription, #56 slice 2).
 */
data class ReportedRouteDisplay(
    val primary: AudioRoute,
    val capture: AudioRoute?,
    val mismatch: Boolean,
    val pending: Boolean = false,
    // #831 acceptance 1.2: engine report unavailable while Android's
    // actual playback route demonstrably differs from the wanted
    // route — the switch did not take; the tile says so explicitly
    // instead of pending forever.
    val switchFailed: Boolean = false
)

/**
 * Settle window for a stale actual-route observation (#56 slice 6). An actual
 * sample older than this is expired: the display falls back to the
 * engine-confirmed/requested values as if no observation existed.
 *
 * Grounding: the engine-side Bluetooth settlement is bounded by the sound-device
 * refresh interval (1500 ms) plus exactly one delayed retry of at most the same
 * interval (BluetoothRetryPolicy.REFRESH_INTERVAL_MS / retryDelayMs), i.e. up
 * to ~3000 ms worst case, and SCO/communication-device settle takes a few
 * seconds on top; 10 s leaves margin for device variance while bounding how
 * long a stale override can mask the engine-requested route. The same app
 * already uses 10 s as a user-facing settle bound (CallPlacementGuard.PENDING_EXPIRY_MS).
 * Device-latency tuning is still owed; this is a const policy, not a setting.
 */
const val ACTUAL_ROUTE_SETTLE_WINDOW_MS: Long = 10_000L

/**
 * Grace window for a fresh engine confirmation to beat a pre-switch actual
 * sample (#831 D2 rule B). The engine-report -> Telecom/UI echo latency
 * measured on the #831 log is +0.04 ... +0.83 s (mean ~0.35 s), so 2 s leaves
 * margin for device variance while staying well below the 10 s settle window:
 * an actual sample older than this grace cannot claim "just switched" against a
 * newer confirmed report. Device-latency tuning is still owed; const policy.
 */
const val ACTUAL_ROUTE_CONFIRM_GRACE_MS: Long = 2_000L

/**
 * Whether an actual-route observation of age [ageMs] has outlived its settle
 * window (#56 slice 6). Pure policy: null age (legacy unstamped observation)
 * never expires, a negative age (clock skew; now precedes the stamp) is treated
 * fresh, and expiry is strict `ageMs > windowMs` so the boundary age exactly
 * equal to the window is NOT expired.
 */
fun actualOverrideExpired(ageMs: Long?, windowMs: Long = ACTUAL_ROUTE_SETTLE_WINDOW_MS): Boolean =
    ageMs != null && ageMs > windowMs

/**
 * Pure display selection over an engine route report (issue #56).
 *
 * A confirmed playback route wins over the [requested] one; without one the
 * requested route is shown and, with neither, [legacyFallback] (the legacy
 * [UnifiedCallInfo.audioRoute] field). The capture route is surfaced only when
 * confirmed and different from [primary] (e.g. headset output with the handset
 * microphone). [mismatch] is true when any confirmed value is present and
 * differs from [requested] — a null request cannot match a confirmation. With
 * both confirmed values null nothing is confirmed, so the request/fallback is
 * shown without a mismatch.
 *
 * [actualPlayback]/[actualCapture] are the routes sampled from Android device
 * state (#56). When a side has actual data it replaces the engine-confirmed
 * value for that side only; a null actual side keeps the engine value. The
 * engine-confirmed parameters (and [UnifiedCallInfo] fields) stay in place.
 *
 * [actualAgeMs] is the age of the newest actual-routes emission that reached
 * the coordinator callback (#56 slice 6); the provider dedupes same-value
 * resamples before invoking it, so those do not renew the stamp — null when
 * unstamped. Once it outlives [ACTUAL_ROUTE_SETTLE_WINDOW_MS] both
 * actual sides are expired: treated as null EVERYWHERE in this function —
 * selection, the pending predicate's actual check and the mismatch sides all
 * run on the effective (unexpired) values, so the display falls back to the
 * engine-confirmed/requested/legacy chain exactly as if no observation existed
 * and expiry never blanks the display. Consequences pinned by tests: an expired
 * actual side differing from [requested] does NOT mark [mismatch] (the effective
 * side is the fallback), and an expired actual no longer satisfies the pending
 * predicate's actual check (a request still in flight against stale
 * engine-confirmed values stays pending). Both sides share the single age: one
 * expired emission expires capture-only and playback-only observations alike.
 * Expiry is lazy: it takes effect on the next recomposition/display recompute;
 * a proactive timer expiry is a follow-up if device evidence shows it is
 * needed.
 *
 * [pending] (#56 slice 2) is the playback-route request still in flight: a
 * route was requested ([requested] != null), the DISPLAYED [primary] differs
 * from the requested playback route, and neither the actual playback nor the
 * engine-confirmed playback equals the request. Derived from the override
 * chain above: actual wins over confirmed, confirmed wins over the request
 * for display, so a request counts as applied only when one of those sides
 * reports it. Consequences pinned by tests: no request (null) is never
 * pending; actual == requested is not pending even when the stale
 * confirmation contradicts it; confirmed == requested is not pending even
 * when a stale actual observation overrides the display; a request shown
 * against stale confirmed/actual sides (the route change has not settled) is
 * pending. Capture-side differences alone never set [pending]: the tile is
 * playback-only (capture surfaces separately in the route dialog), so a
 * microphone contradiction marks [mismatch] but not a pending playback
 * request. [mismatch] keeps its own semantics and is not a subset or
 * superset of [pending].
 *
 * #831 D2 rules on top of the #56 chain: [engineReportUnavailable] (true when
 * the newest ACCEPTED engine report published UNAVAILABLE, playback == null &&
 * capture == null) together with a stuck Bluetooth actual against a non-Bluetooth
 * request blocks that actual (rule A): the request is shown as [pending]
 * instead of the Bluetooth device Android still reports, capture side mirrored
 * where the structure already mirrors it. [confirmedAtMs]/[actualAtMs] are the
 * monotonic stamps of the newest accepted report and of the actual-routes
 * emission; when the confirmed report is NEWER than the actual sample and the
 * observation is still inside [ACTUAL_ROUTE_CONFIRM_GRACE_MS] while differing
 * from the confirmation, the stale pre-switch actual does not override it
 * (rule B) — a genuine actual change (sample newer than the confirmation, or
 * past the grace) keeps the existing actual-wins behaviour. #831-followup
 * Q1 extends rule B to the unavailable case using [requestedAtMs] as the
 * stamp (explicit Bluetooth tap, fresh pre-tap EARPIECE sample blocked,
 * request shown pending); Q2 makes rule A detection read the raw actual so
 * lazy expiry past [ACTUAL_ROUTE_SETTLE_WINDOW_MS] still shows pending in
 * both age directions. All new parameters default to the legacy behaviour;
 * null/false leaves every existing case byte-identical.
 */
fun reportedRouteDisplay(
    requested: AudioRoute?,
    confirmedPlayback: AudioRoute?,
    confirmedCapture: AudioRoute?,
    legacyFallback: AudioRoute,
    actualPlayback: AudioRoute? = null,
    actualCapture: AudioRoute? = null,
    actualAgeMs: Long? = null,
    confirmedAtMs: Long? = null,
    requestedAtMs: Long? = null,
    engineReportUnavailable: Boolean = false,
    actualAtMs: Long? = null,
    bluetoothChoiceFailed: Boolean = false,
    // #1165: routes the device actually offers (playback); null keeps the
    // legacy display byte-identical. When EARPIECE is absent from the
    // set, EARPIECE actual samples are suppressed and EARPIECE is never
    // shown as primary (no earpiece hardware to play on).
    offeredRoutes: Set<AudioRoute>? = null
): ReportedRouteDisplay {
    // #56 slice 6: stale actual observations expire after the settle window;
    // expired sides are treated as null everywhere below (selection, pending,
    // mismatch) so the display falls back to the engine chain as if no
    // observation existed. Expiry never blanks the display.
    val actualExpired = actualOverrideExpired(actualAgeMs)
    var effectiveActualPlayback = if (actualExpired) null else actualPlayback
    var effectiveActualCapture = if (actualExpired) null else actualCapture
    // #1165: an EARPIECE actual sample on a device with no earpiece
    // playback is the framework comm-device default, not the playing
    // route (the SDK stream can be on the loudspeaker while the comm
    // device still reads earpiece) — never let it win the display.
    val earpieceUnoffered = offeredRoutes != null && AudioRoute.EARPIECE !in offeredRoutes
    if (earpieceUnoffered) {
        if (effectiveActualPlayback == AudioRoute.EARPIECE) effectiveActualPlayback = null
        if (effectiveActualCapture == AudioRoute.EARPIECE) effectiveActualCapture = null
    }
    // #831 D2 rule A (UNAVAILABLE guard): while the engine published
    // UNAVAILABLE (or nothing is confirmed at all against a live request) the
    // engine truth is absent, so a stuck Bluetooth actual must not win: show
    // the request as pending instead of the Bluetooth device Android still
    // reports. The capture side mirrors the playback side exactly where the
    // existing structure already mirrors it (same guard, same BT value).
    // #831-followup Q2: blocked detection reads the RAW actual (before lazy
    // expiry nulls it), so an expired stuck-Bluetooth actual against a
    // non-Bluetooth request still marks the display pending. Previously
    // detection ran on the effective (already-expired-null) value, so past
    // the settle window the request rendered as settled (pending=false)
    // with no indication the Bluetooth actual was ever blocked — silently
    // wrong and unbounded, in both directions of the age check.
    val reportUnavailable = engineReportUnavailable ||
        (confirmedPlayback == null && confirmedCapture == null && requested != null)
    val ruleABtPlaybackBlocked = reportUnavailable &&
        actualPlayback == AudioRoute.BLUETOOTH &&
        requested != AudioRoute.BLUETOOTH
    if (ruleABtPlaybackBlocked) effectiveActualPlayback = null
    val ruleABtCaptureBlocked = reportUnavailable &&
        actualCapture == AudioRoute.BLUETOOTH &&
        requested != AudioRoute.BLUETOOTH
    if (ruleABtCaptureBlocked) effectiveActualCapture = null
    // #831 D2 rule B (stale actual vs fresh confirmed): a pre-switch actual
    // sample must not override a confirmed report that is newer than the
    // sample itself, while the observation is still inside the confirmation
    // grace. Genuine actual changes (sample newer than the confirmation, or
    // past the grace) keep the existing actual-wins behaviour; nothing here
    // flips the precedence blanket.
    val ruleBStalePlayback = confirmedPlayback != null &&
        effectiveActualPlayback != null &&
        effectiveActualPlayback != confirmedPlayback &&
        confirmedAtMs != null &&
        actualAtMs != null &&
        confirmedAtMs > actualAtMs &&
        actualAgeMs != null &&
        // #1344: the grace cap is gone — a pre-switch sample older than the
        // newest confirmation never wins, whatever its age (the 2 s grace let
        // the old observation win again from 2 s until settle-window expiry).
        actualAgeMs <= ACTUAL_ROUTE_SETTLE_WINDOW_MS
    if (ruleBStalePlayback) effectiveActualPlayback = null
    // #831-followup Q1 (rule B request-stamp extension): rule B above cannot
    // fire on an honest UNAVAILABLE report — there is no confirmed playback
    // (and may be no confirmed stamp) to be newer than the sample. An
    // explicit Bluetooth tap is the newest intent, so when the report is
    // unavailable, nothing is confirmed, and a fresh EARPIECE actual sample
    // predates the request (requestedAtMs > actualAtMs, still inside the
    // confirm grace), that pre-switch sample must not win: block it exactly
    // like rule B, show the Bluetooth request as pending. A sample newer
    // than the request, past the grace, or with no request stamp keeps the
    // existing actual-wins behaviour byte-identical.
    val ruleBRequestStalePlayback = confirmedPlayback == null &&
        reportUnavailable &&
        requested == AudioRoute.BLUETOOTH &&
        effectiveActualPlayback == AudioRoute.EARPIECE &&
        requestedAtMs != null &&
        actualAtMs != null &&
        requestedAtMs > actualAtMs &&
        actualAgeMs != null &&
        // #1344: same cap removal — a pre-request sample older than the
        // newest request never wins, whatever its age.
        actualAgeMs <= ACTUAL_ROUTE_SETTLE_WINDOW_MS
    if (ruleBRequestStalePlayback) effectiveActualPlayback = null
    // #831 acceptance 1.2 (user-visible failure): report unavailable and
    // Android's RAW actual playback (pre-expiry, per the Q2 pattern) is
    // a different route than wanted — the switch did not take.
    // #831-followup (Codex review): the same raw mismatch also holds
    // during the NORMAL pending interval (a fresh request still
    // settling, e.g. the Bluetooth audio hold awaiting SCO up to its
    // limit), when flagging failure contradicts the pending display.
    // Suppress while the request is younger than the confirm grace,
    // measured on the elapsedRealtime stamps (now ~= actualAtMs +
    // actualAgeMs, same clock base as requestedAtMs); stamp-less
    // legacy calls keep the immediate flag byte-identical.
    val requestAgeMs = if (requestedAtMs != null && actualAtMs != null && actualAgeMs != null) {
        (actualAtMs + actualAgeMs) - requestedAtMs
    } else {
        null
    }
    // Or the system took back the user's Bluetooth choice, so that wanted and actual
    // agree again (BluetoothChoiceWatch).
    val switchFailed = bluetoothChoiceFailed || reportUnavailable && requested != null &&
        actualPlayback != null && actualPlayback != requested &&
        (requestAgeMs == null || requestAgeMs > ACTUAL_ROUTE_CONFIRM_GRACE_MS)
    val playback = effectiveActualPlayback ?: confirmedPlayback
    val capture = effectiveActualCapture ?: confirmedCapture
    if (playback == null && capture == null) {
        // Nothing is confirmed or observed: the request itself is shown (or
        // the legacy fallback with no request), so the displayed playback
        // route equals the request whenever one exists - never pending
        // (#831 D2 rule A: when the stuck-Bluetooth actual was blocked above
        // this branch is exactly the unavailable state, so the request is
        // pending "Waiting for route", not settled).
        return ReportedRouteDisplay(
            // #1165: never show EARPIECE as primary on a device that
            // does not offer it — fall to SPEAKER when offered.
            primary = if (earpieceUnoffered &&
                (requested ?: legacyFallback) == AudioRoute.EARPIECE &&
                AudioRoute.SPEAKER in offeredRoutes!!
            ) {
                AudioRoute.SPEAKER
            } else {
                requested ?: legacyFallback
            },
            capture = null,
            mismatch = false,
            // Rule A (incl. Q2 expired detection) and Q1 request-stamp
            // extension both show the blocked request as pending here.
            pending = ruleABtPlaybackBlocked || ruleBRequestStalePlayback,
            switchFailed = switchFailed
        )
    }
    val primaryRaw = playback ?: requested ?: legacyFallback
    // #831 D2 rule A: the blocked stuck-Bluetooth actual must not win even
    // against a still-standing confirmation; the request (or legacy fallback)
    // is the display truth while the engine report is unavailable.
    val primaryAfterRuleA = if (ruleABtPlaybackBlocked) requested ?: legacyFallback else primaryRaw
    // #1165: mirror of the null-null guard for the derived primary.
    val primary = if (earpieceUnoffered && primaryAfterRuleA == AudioRoute.EARPIECE &&
        AudioRoute.SPEAKER in offeredRoutes!!
    ) {
        AudioRoute.SPEAKER
    } else {
        primaryAfterRuleA
    }
    // Playback-only pending request (#56 slice 2): requested, shown
    // differently, and neither actual nor confirmed playback reports the
    // requested route as applied. Capture sides are deliberately excluded
    // (see the function KDoc) because the tile displays playback only.
    val pending = requested != null &&
        primary != requested &&
        effectiveActualPlayback != requested &&
        confirmedPlayback != requested
    // #831 D2 rule A: the unavailable guard shows the request as pending.
    // Q1's request-stamp extension does the same in its branch.
    val pendingShown = ruleABtPlaybackBlocked || ruleBRequestStalePlayback || pending
    return ReportedRouteDisplay(
        primary = primary,
        capture = capture?.takeIf { it != primary },
        mismatch = (playback != null && playback != requested) ||
            (capture != null && capture != requested),
        pending = pendingShown,
        switchFailed = switchFailed
    )
}

// ---------------------------------------------------------------------------
// Call timer
// ---------------------------------------------------------------------------

/** Original timer refresh interval used by the LaunchedEffect delay. */
const val CALL_TIMER_TICK_MS: Long = 500L

/** The elapsed timer ticks only for ACTIVE/ON_HOLD with a positive connect time. */
fun shouldTickCallTimer(phase: CallPhase?, connectedAtMs: Long): Boolean =
    connectedAtMs > 0L && (phase == CallPhase.ACTIVE || phase == CallPhase.ON_HOLD)

/**
 * Elapsed whole seconds since [connectedAtMs], coerced to be non-negative.
 * A non-positive connect time yields 0. Callers gate the phase themselves or
 * use the phase-aware overload.
 */
fun elapsedSeconds(connectedAtMs: Long, nowMs: Long): Long {
    if (connectedAtMs <= 0L) return 0L
    return ((nowMs - connectedAtMs) / 1000L).coerceAtLeast(0L)
}

/** Phase-aware elapsed seconds: 0 unless [shouldTickCallTimer] holds. */
fun elapsedSeconds(phase: CallPhase?, connectedAtMs: Long, nowMs: Long): Long =
    if (shouldTickCallTimer(phase, connectedAtMs)) {
        elapsedSeconds(connectedAtMs, nowMs)
    } else {
        0L
    }

/**
 * Monotonic-aware elapsed whole seconds (#606). When the monotonic stamp
 * [connectedElapsedMs] is present the diff [elapsedNowMs - connectedElapsedMs]
 * is wall-jump immune; otherwise the legacy wall diff [nowMs - connectedAtMs]
 * runs exactly as before. A non-positive connect time yields 0, matching the
 * other overloads. When the monotonic now precedes the stamp (uptime reset /
 * reboot) the wall diff is used instead of freezing at 0.
 */
fun elapsedSeconds(
    connectedAtMs: Long,
    connectedElapsedMs: Long,
    nowMs: Long,
    elapsedNowMs: Long
): Long {
    if (connectedAtMs <= 0L) return 0L
    if (connectedElapsedMs > 0L) {
        if (elapsedNowMs < connectedElapsedMs) {
            return ((nowMs - connectedAtMs) / 1000L).coerceAtLeast(0L)
        }
        return ((elapsedNowMs - connectedElapsedMs) / 1000L).coerceAtLeast(0L)
    }
    return ((nowMs - connectedAtMs) / 1000L).coerceAtLeast(0L)
}

/**
 * Original duration format: "%d:%02d:%02d" once hours are positive,
 * otherwise "%02d:%02d", always Locale.US. Arithmetic is preserved exactly
 * (e.g. negative input is not normalized; elapsedSeconds already coerces).
 */
fun formatDuration(totalSeconds: Long): String {
    val hrs = totalSeconds / 3600
    val mins = (totalSeconds % 3600) / 60
    val rem = totalSeconds % 60
    return if (hrs > 0) {
        String.format(Locale.US, "%d:%02d:%02d", hrs, mins, rem)
    } else {
        String.format(Locale.US, "%02d:%02d", mins, rem)
    }
}

// ---------------------------------------------------------------------------
// Incoming-call controls / banners
// ---------------------------------------------------------------------------

/** Incoming phase swaps the control deck for the answer/decline controls. */
fun isIncomingControlsVisible(phase: CallPhase?): Boolean =
    phase == CallPhase.INCOMING

/**
 * #678 landscape incoming: window heights at or above this (dp) keep the
 * spacious incoming layout; anything shorter compacts it so the full-screen
 * Answer/Decline controls stay on-screen. Landscape-only; portrait always
 * keeps the spacious layout regardless of height.
 */
const val COMPACT_INCOMING_MAX_WINDOW_HEIGHT_DP = 520f

/**
 * #678 landscape incoming: the incoming presentation compacts when the window
 * is landscape and short ([windowHeightDp] below the threshold) or the user's
 * font scale crowds the short axis. Portrait (landscape = false) never compacts,
 * so portrait behavior is unchanged at any height or font scale.
 */
fun compactIncomingPresentation(
    landscape: Boolean,
    windowHeightDp: Float,
    fontScale: Float
): Boolean =
    landscape && (windowHeightDp < COMPACT_INCOMING_MAX_WINDOW_HEIGHT_DP || fontScale >= 1.2f)

/** Secondary/held-call banner is shown exactly when a secondary call exists. */
fun showsSecondaryBanner(secondary: SecondaryCallInfo?): Boolean =
    secondary != null

/**
 * #827: a SIM call ringing beside a live SIP call is shown as the call-waiting
 * card over the SIP call (caller, SIM label, Answer/Reject) instead of the
 * generic secondary banner. Answering parks SIP; rejecting or the caller
 * giving up leaves SIP untouched. A held SIP primary is not live, so the
 * ringing SIM call keeps the screen then (composer keeps it primary) and no
 * card is needed.
 */
fun showsSimCallWaitingCard(
    primaryTransport: CallTransportType?,
    primaryPhase: CallPhase?,
    secondary: SecondaryCallInfo?,
): Boolean =
    secondary != null &&
        secondary.transportType == CallTransportType.CELLULAR &&
        (secondary.phase == CallPhase.INCOMING || secondary.phase == CallPhase.RINGING) &&
        primaryTransport == CallTransportType.SIP &&
            primaryPhase == CallPhase.ACTIVE

/**
 * #1050: Swap is offered while the secondary leg is not ringing. While
 * BOTH legs ring it stays available in flip-only mode (it changes which
 * call Answer/Decline act on; the planner never holds/resumes then).
 * Null [primaryPhase] keeps the legacy INCOMING-hidden rule (a RINGING
 * secondary beside an unknown-phase primary is now hidden too — the
 * planner would no-op it anyway).
 */
fun canSwapWith(secondary: SecondaryCallInfo, primaryPhase: CallPhase? = null): Boolean {
    val secondaryRinging = secondary.phase == CallPhase.INCOMING || secondary.phase == CallPhase.RINGING
    if (!secondaryRinging) return true
    val primaryRinging = primaryPhase == CallPhase.INCOMING || primaryPhase == CallPhase.RINGING
    return primaryRinging
}

/**
 * "Answer with video" button on the incoming screen: SIP, INCOMING phase and a
 * remote video offer. (The original evaluated this inside the INCOMING branch.)
 */
fun shouldShowAnswerWithVideo(
    transportType: CallTransportType?,
    phase: CallPhase?,
    incomingVideoOffer: Boolean
): Boolean =
    phase == CallPhase.INCOMING &&
        transportType == CallTransportType.SIP &&
        incomingVideoOffer

/** Null call never shows the button; otherwise delegates to the primitive predicate. */
fun shouldShowAnswerWithVideo(call: UnifiedCallInfo?): Boolean =
    call != null &&
        shouldShowAnswerWithVideo(call.transportType, call.phase, call.incomingVideoOffer)

/** Video-upgrade banner during an active SIP audio call with a remote offer. */
fun shouldShowIncomingVideoUpgradeBanner(
    transportType: CallTransportType?,
    phase: CallPhase?,
    incomingVideoOffer: Boolean
): Boolean =
    transportType == CallTransportType.SIP &&
        phase == CallPhase.ACTIVE &&
        incomingVideoOffer

/** Null call never shows the banner; otherwise delegates to the primitive predicate. */
fun shouldShowIncomingVideoUpgradeBanner(call: UnifiedCallInfo?): Boolean =
    call != null &&
        shouldShowIncomingVideoUpgradeBanner(
            call.transportType,
            call.phase,
            call.incomingVideoOffer
        )

/**
 * Video-failure banner (media item b): a live SIP call carrying an
 * engine-reported camera/display failure or a rejected video upgrade.
 * ENDED/IDLE never show it; clearing on recovery is done upstream by
 * SipCallTransitions so the predicate stays purely presentational.
 */
fun shouldShowVideoFailureBanner(
    transportType: CallTransportType?,
    phase: CallPhase?,
    videoFailure: VideoFailure?
): Boolean =
    transportType == CallTransportType.SIP &&
        videoFailure != null &&
        phase != null &&
        phase != CallPhase.IDLE &&
        phase != CallPhase.ENDED

/** Null call never shows the banner; otherwise delegates to the primitive predicate. */
fun shouldShowVideoFailureBanner(call: UnifiedCallInfo?): Boolean =
    call != null &&
        shouldShowVideoFailureBanner(call.transportType, call.phase, call.videoFailure)

/**
 * Issue #595 R4, layout per #833: optional SIP detail for the video-failure
 * banner. Only a rejected upgrade can carry one, and only when the engine
 * reason parsed to a SIP final response (main line = reason phrase as
 * received, code line = SIP code + Q.850 cause when a Reason header carried
 * it); camera and display failures stay generic.
 */
fun videoFailureBannerDetail(failure: VideoFailure?, detail: SipFailureText?): SipFailureText? =
    detail?.takeIf { failure == VideoFailure.UPGRADE_REJECTED && it.main.isNotBlank() }

/**
 * Issue #60 S1 recording-tile eligibility, staged default-off and unconsumed
 * by any UI in this change: SIP, ACTIVE, non-conference, per-call consent
 * given, engine supports recording, and RECORD_AUDIO granted. Mirrors the
 * SipCallTransitions predicate inputs without any UI state.
 */
fun recordingTileEnabled(
    transportType: CallTransportType?,
    phase: CallPhase?,
    isConference: Boolean,
    consentGiven: Boolean,
    engineSupports: Boolean,
    recordAudioGranted: Boolean
): Boolean =
    transportType == CallTransportType.SIP &&
        phase == CallPhase.ACTIVE &&
        !isConference &&
        consentGiven &&
        engineSupports &&
        recordAudioGranted

internal fun engineRecordingSupported(
    reported: Boolean,
    verifiedOnDevice: Boolean
): Boolean = reported && verifiedOnDevice

/** Null call never enables the tile; otherwise delegates to the primitive predicate. */
fun recordingTileEnabled(
    call: UnifiedCallInfo?,
    consentGiven: Boolean,
    engineSupports: Boolean,
    recordAudioGranted: Boolean
): Boolean =
    call != null &&
        recordingTileEnabled(
            call.transportType,
            call.phase,
            call.isConference,
            consentGiven,
            engineSupports,
            recordAudioGranted
        )

/**
 * #56 slice 7 Bluetooth-denial guard policy: a Bluetooth audio-route request is
 * refused unless BLUETOOTH_CONNECT is granted. On API < 31 the permission does
 * not exist (MainPermissionDecisions requests it only on 31+), so the check is
 * a no-op there, exactly matching that startup gating. Non-BT routes never
 * consult the permission. The grant flag is injected so the decision table is
 * testable without an Android runtime; the coordinator wires it from
 * ContextCompat.checkSelfPermission at tap time (never cached).
 */
fun bluetoothRoutePermitted(
    route: AudioRoute,
    sdkAtLeast31: Boolean,
    bluetoothConnectGranted: Boolean
): Boolean =
    route != AudioRoute.BLUETOOTH || !sdkAtLeast31 || bluetoothConnectGranted

// ---------------------------------------------------------------------------
// DTMF keypad gating (issue #29/#30)
// ---------------------------------------------------------------------------

/**
 * DTMF entry gate: only an ACTIVE call can take digits. Mirrors the
 * transport-side enforcement exactly (cellular requires `STATE_ACTIVE`,
 * SIP requires an active snapshot), so the keypad is enabled only while
 * every visible key can actually send. A null phase never enables.
 */
fun canSendDtmf(phase: CallPhase?): Boolean = phase == CallPhase.ACTIVE

/** Null call never sends DTMF; otherwise delegates to the primitive predicate. */
fun canSendDtmf(call: UnifiedCallInfo?): Boolean =
    call != null && canSendDtmf(call.phase)

/**
 * Effective keypad visibility: the requested [showKeypad] honoured only
 * while the call can send DTMF. A keypad left open (or restored after
 * recreation) across a phase exit — hold, disconnecting, call swap —
 * hides instead of showing dead keys.
 */
fun keypadVisible(showKeypad: Boolean, phase: CallPhase?): Boolean =
    showKeypad && canSendDtmf(phase)

// ---------------------------------------------------------------------------
// Conference participant summary (issue #59)
// ---------------------------------------------------------------------------

/** Live-leg summary for the in-call conference badge. */
data class ConferenceParticipantSummary(val liveCount: Int)

/**
 * Pure conference badge decision: null unless the call is a conference with at
 * least one leg snapshot; otherwise counts legs that have not ended. An
 * all-ended leg list still yields a summary (with liveCount 0), while an empty
 * leg list yields null so non-conference calls and leg-less calls render nothing.
 */
fun conferenceParticipantSummary(call: UnifiedCallInfo?): ConferenceParticipantSummary? {
    if (call == null || !call.isConference || call.conferenceLegs.isEmpty()) return null
    return ConferenceParticipantSummary(liveCount = call.conferenceLegs.count { !it.ended })
}

/** One conference participant row: stable leg id, resolved label (null = unknown), end eligibility. */
data class ConferenceParticipantControl(val callId: String, val label: String?, val canEnd: Boolean)

/**
 * Pure participant-control rows for a conference snapshot (issue #59):
 * one per leg, in snapshot order. Labels prefer the leg's resolved display
 * name (primary snapshot for the primary leg, secondary snapshot for the
 * secondary leg), then its remote number, else null (UI shows the localized
 * unknown label). Ended legs render disabled so their end state stays visible.
 */
fun conferenceParticipantControls(
    call: UnifiedCallInfo?,
    secondary: SecondaryCallInfo?
): List<ConferenceParticipantControl> {
    if (call == null || !call.isConference || call.conferenceLegs.isEmpty()) return emptyList()
    return call.conferenceLegs.map { leg ->
        val label = when {
            leg.callId == call.callId -> call.remoteName.ifBlank { call.remoteNumber }
            secondary != null && leg.callId == secondary.callId ->
                secondary.remoteName.ifBlank { secondary.remoteNumber }
            else -> ""
        }.ifBlank { null }
        ConferenceParticipantControl(callId = leg.callId, label = label, canEnd = !leg.ended)
    }
}

// ---------------------------------------------------------------------------
// Stale-call guard
// ---------------------------------------------------------------------------

/**
 * Id-only identity check: a captured id matches only a current id that is
 * non-blank and exactly equal.
 */
fun callIdMatches(capturedCallId: String?, currentCallId: String?): Boolean =
    !capturedCallId.isNullOrBlank() && capturedCallId == currentCallId

/**
 * Strict captured-call identity: captured id non-blank and equal, and transports
 * exactly equal (null equals only null — use [callIdMatches] for an id-only
 * wildcard-transport check). Blank/stale captures never match.
 */
fun callIdentityMatches(
    capturedCallId: String?,
    capturedTransport: CallTransportType?,
    currentCallId: String?,
    currentTransport: CallTransportType?
): Boolean =
    callIdMatches(capturedCallId, currentCallId) && capturedTransport == currentTransport

/** Runs [action] and returns its result only when the captured call is still current. */
fun <T> runIfCallMatches(
    capturedCallId: String?,
    capturedTransport: CallTransportType?,
    currentCallId: String?,
    currentTransport: CallTransportType?,
    action: () -> T
): T? =
    if (callIdentityMatches(capturedCallId, capturedTransport, currentCallId, currentTransport)) {
        action()
    } else {
        null
    }

/**
 * Guard bound to the call captured when an action (e.g. a delayed camera-permission
 * continuation) was created. [guard]/[runIfMatches] fire only while that exact call
 * is still current, so a replaced call can never receive a stale action.
 */
class StaleCallGuard(
    val capturedCallId: String?,
    val capturedTransport: CallTransportType?
) {
    constructor(call: UnifiedCallInfo?) : this(call?.callId, call?.transportType)

    fun matches(currentCallId: String?, currentTransport: CallTransportType?): Boolean =
        callIdentityMatches(capturedCallId, capturedTransport, currentCallId, currentTransport)

    fun matches(current: UnifiedCallInfo?): Boolean =
        current != null && matches(current.callId, current.transportType)

    fun matchesCallId(currentCallId: String?): Boolean =
        callIdMatches(capturedCallId, currentCallId)

    /** Invokes [action] only on a match; returns whether it fired. */
    fun guard(currentCallId: String?, currentTransport: CallTransportType?, action: () -> Unit): Boolean {
        if (!matches(currentCallId, currentTransport)) return false
        action()
        return true
    }

    /** Invokes [action] only when [current] is the captured call; returns whether it fired. */
    fun guard(current: UnifiedCallInfo?, action: () -> Unit): Boolean =
        guard(current?.callId, current?.transportType, action)

    /** Returns [action]'s result on a match, otherwise null without invoking it. */
    fun <T> runIfMatches(
        currentCallId: String?,
        currentTransport: CallTransportType?,
        action: () -> T
    ): T? =
        if (matches(currentCallId, currentTransport)) action() else null

    /** Returns [action]'s result when [current] is the captured call, otherwise null. */
    fun <T> runIfMatches(current: UnifiedCallInfo?, action: () -> T): T? =
        if (matches(current)) action() else null
}

// ---------------------------------------------------------------------------
// InCallLogic facade (call-site shapes used by InCallActivity/InCallScreen)
// ---------------------------------------------------------------------------

/**
 * Facade matching the lead spec / InCallLogic.* call sites in the UI layer.
 * Members delegate to the canonical top-level functions above, with two
 * deliberate differences:
 * - [elapsedSeconds] here takes (nowMs, connectedAtMs); the top-level takes
 *   (connectedAtMs, nowMs). Both delegate to the same gated arithmetic.
 * - [isCurrentCall] treats a null transport on either side as a wildcard
 *   (id match suffices), unlike strict [callIdentityMatches] where null
 *   equals only null. Use [callIdMatches] for an explicit id-only check.
 */
object InCallLogic {

    /**
     * Issue #1262/#750 Part B: whether this call's line may be offered video
     * right now. Account video permission is the INVITE-pinned
     * [UnifiedCallInfo.videoEnabled] (fail-closed false without a snapshot),
     * AND the live account read [accountVideoLive]: a persisted refusal
     * (account videoEnabled=false after ONE media-rejected outgoing video
     * invite) hides video offers even when the snapshot still says enabled;
     * the audio-only-provider verdict is [UnifiedCallInfo.pinnedAudioOnlyProvider]
     * exactly like [answerIsAudioOnlyProvider]: pinned true refuses video
     * offers, pinned false wins over any live domain edit, and null (legacy
     * no-snapshot path, outgoing calls) keeps the live repository domain read
     * through [audioOnlyDomain]. The button must not exist when this is false.
     */
    fun videoOfferAllowed(
        call: UnifiedCallInfo?,
        accountVideoLive: (() -> Boolean)? = null,
        audioOnlyDomain: (() -> Boolean)? = null,
    ): Boolean {
        if (call == null || !call.videoEnabled) return false
        // #1262 split-source-of-truth fix: a persisted refusal (account
        // videoEnabled=false saved after ONE media-rejected outgoing video
        // invite) must hide video offers even when the INVITE snapshot still
        // says video-enabled; the line settings switch turns it back on.
        if (accountVideoLive?.invoke() == false) return false
        val pinned = call.pinnedAudioOnlyProvider
        if (pinned == true) return false
        if (pinned == false) return true
        return (audioOnlyDomain ?: { false }).invoke() != true
    }

    /**
     * #833: an unread failed call shows as a banner on the call screen, but not
     * while any call rings here: then only the caller and Answer/Decline show.
     */
    fun showsFailureBanner(failure: CauseChain?, state: UnifiedCallState): Boolean =
        isFailureClass(failure) && state.hasActiveCall &&
            state.primaryCall?.phase != CallPhase.INCOMING &&
            state.secondaryCall?.phase != CallPhase.INCOMING

    /**
     * #833: the banner takes height from the call screen, and End call is what
     * gets cut off when that runs out. So it may only use [spareDp], the empty
     * height the call screen measured in its present state (held call, recording,
     * captions, font size). A banner that is up has already taken its height; one
     * that is not needs [bannerDp] and some more, so it does not come and go when
     * a caption line does.
     */
    fun hasRoomForFailureBanner(
        spareDp: Float,
        bannerDp: Float,
        bannerUp: Boolean,
        showKeypad: Boolean,
        otherNotice: Boolean
    ): Boolean = !showKeypad && !otherNotice && spareDp >= if (bannerUp) 8f else bannerDp + 48f

    /** Keypad rows, exactly as originally laid out (see InCallKeypadState). */
    val DTMF_ROWS: List<List<Char>> = DTMF_KEYPAD_ROWS

    /** All DTMF keys in row-major order: 1..9, *, 0, #. */
    val DTMF_KEYS: List<Char> = DTMF_KEYPAD_ROWS.flatten()

    /** True only for characters the in-call keypad can produce: 0-9, * and #. */
    fun isValidDtmf(ch: Char): Boolean = isValidDtmfDigit(ch)

    /** Delegates to the top-level [canSendDtmf] (issue #29/#30 keypad gate). */
    fun canSendDtmf(phase: CallPhase?): Boolean =
        org.evensteven.phone.ui.incall.canSendDtmf(phase)

    /** Null call never sends DTMF; delegates to the top-level overload. */
    fun canSendDtmf(call: UnifiedCallInfo?): Boolean =
        org.evensteven.phone.ui.incall.canSendDtmf(call)

    /** Delegates to the top-level [keypadVisible]. */
    fun keypadVisible(showKeypad: Boolean, phase: CallPhase?): Boolean =
        org.evensteven.phone.ui.incall.keypadVisible(showKeypad, phase)

    /** Alias for [isValidDtmf] (test-peer proposed name). */
    fun isValidDtmfChar(ch: Char): Boolean = isValidDtmf(ch)

    /** Delegates to the top-level [#678 compactIncomingPresentation]. */
    fun compactIncomingPresentation(
        landscape: Boolean,
        windowHeightDp: Float,
        fontScale: Float
    ): Boolean =
        org.evensteven.phone.ui.incall.compactIncomingPresentation(landscape, windowHeightDp, fontScale)

    /** Delegates to the top-level [shouldLockProximity]. */
    fun shouldLockProximity(
        phase: CallPhase?,
        audioRoute: AudioRoute?,
        isVideoCall: Boolean,
        showKeypad: Boolean
    ): Boolean =
        org.evensteven.phone.ui.incall.shouldLockProximity(
            phase = phase,
            audioRoute = audioRoute,
            isVideoCall = isVideoCall,
            showKeypad = showKeypad
        )

    /** Delegates to the top-level [shouldShowVideoStage]. */
    fun showVideoStage(
        transport: CallTransportType,
        phase: CallPhase,
        localVideo: Boolean,
        remoteVideo: Boolean
    ): Boolean =
        shouldShowVideoStage(
            transportType = transport,
            phase = phase,
            localVideoEnabled = localVideo,
            remoteVideoEnabled = remoteVideo
        )

    /** Null call never shows the stage; delegates to the top-level [shouldShowVideoStage]. */
    fun showVideoStage(call: UnifiedCallInfo?): Boolean =
        call != null && shouldShowVideoStage(call)

    /** Delegates to the top-level [remoteVideoActive] (issue #631). */
    fun remoteVideoActive(call: UnifiedCallInfo?): Boolean =
        org.evensteven.phone.ui.incall.remoteVideoActive(call)

    /** Delegates to the top-level [shouldShowRemoteVideoOffPlaceholder] (issue #631). */
    fun showRemoteVideoOffPlaceholder(call: UnifiedCallInfo?): Boolean =
        org.evensteven.phone.ui.incall.shouldShowRemoteVideoOffPlaceholder(call)

    /** Delegates to the top-level [shouldShowSwitchCameraTile] (issue #529). */
    fun shouldShowSwitchCameraTile(localVideoEnabled: Boolean, canSwitchCamera: Boolean): Boolean =
        org.evensteven.phone.ui.incall.shouldShowSwitchCameraTile(
            localVideoEnabled = localVideoEnabled,
            canSwitchCamera = canSwitchCamera,
        )

    /** Delegates to the top-level [shouldShowSwitchCameraTile] call overload (issue #529). */
    fun shouldShowSwitchCameraTile(call: UnifiedCallInfo?): Boolean =
        org.evensteven.phone.ui.incall.shouldShowSwitchCameraTile(call)

    /** Alias for [showVideoStage] with nullable inputs (test-peer proposed name). */
    fun showsVideoStage(
        transport: CallTransportType?,
        phase: CallPhase?,
        localVideoEnabled: Boolean,
        remoteVideoEnabled: Boolean
    ): Boolean =
        shouldShowVideoStage(
            transportType = transport,
            phase = phase,
            localVideoEnabled = localVideoEnabled,
            remoteVideoEnabled = remoteVideoEnabled
        )

    /** Delegates to the top-level [headerOnVideoScrim] (media slice). */
    fun headerOnVideoScrim(showVideoStage: Boolean): Boolean =
        org.evensteven.phone.ui.incall.headerOnVideoScrim(showVideoStage)

    /** Delegates to the top-level [accessibilityEnabledForAutoHide] (media slice). */
    fun accessibilityEnabledForAutoHide(
        touchExplorationEnabled: Boolean,
        accessibilityServiceEnabled: Boolean
    ): Boolean =
        org.evensteven.phone.ui.incall.accessibilityEnabledForAutoHide(
            touchExplorationEnabled = touchExplorationEnabled,
            accessibilityServiceEnabled = accessibilityServiceEnabled
        )

    /** Delegates to the top-level [autoHideEligible] (media slice). */
    fun autoHideEligible(showVideoStage: Boolean, a11yEnabled: Boolean): Boolean =
        org.evensteven.phone.ui.incall.autoHideEligible(showVideoStage, a11yEnabled)

    fun autoHideSuppressedByMode(keypadVisible: Boolean, callOnHold: Boolean): Boolean =
        org.evensteven.phone.ui.incall.autoHideSuppressedByMode(keypadVisible, callOnHold)

    /** Delegates to the top-level [controlsPanelVisible] (media slice). */
    fun controlsPanelVisible(
        showVideoStage: Boolean,
        a11yEnabled: Boolean,
        controlsVisible: Boolean,
        keypadVisible: Boolean = false,
        callOnHold: Boolean = false
    ): Boolean =
        org.evensteven.phone.ui.incall.controlsPanelVisible(
            showVideoStage = showVideoStage,
            a11yEnabled = a11yEnabled,
            controlsVisible = controlsVisible,
            keypadVisible = keypadVisible,
            callOnHold = callOnHold
        )

    /** Secondary/held-call banner is shown exactly when a secondary call exists. */
    fun showsSecondaryBanner(secondary: SecondaryCallInfo?): Boolean =
        org.evensteven.phone.ui.incall.showsSecondaryBanner(secondary)

    /** #827: delegates to the top-level [showsSimCallWaitingCard]. */
    fun showsSimCallWaitingCard(
        primaryTransport: CallTransportType?,
        primaryPhase: CallPhase?,
        secondary: SecondaryCallInfo?,
    ): Boolean =
        org.evensteven.phone.ui.incall.showsSimCallWaitingCard(
            primaryTransport, primaryPhase, secondary
        )

    /** Delegates to the top-level [shouldShowVideoFailureBanner] (media item b). */
    fun shouldShowVideoFailureBanner(call: UnifiedCallInfo?): Boolean =
        org.evensteven.phone.ui.incall.shouldShowVideoFailureBanner(call)

    /** Delegates to the top-level [videoFailureBannerDetail] (#595 R4/#833). */
    fun videoFailureBannerDetail(failure: VideoFailure?, detail: SipFailureText?): SipFailureText? =
        org.evensteven.phone.ui.incall.videoFailureBannerDetail(failure, detail)

    /** Delegates to the top-level [isPulsing]. */
    fun isPulsingPhase(phase: CallPhase): Boolean = isPulsing(phase)

    /** Delegates to the top-level [avatarInitial]. */
    fun avatarInitial(remoteName: String?): String? =
        org.evensteven.phone.ui.incall.avatarInitial(remoteName)

    /** Delegates to the top-level [callerSourceBadge] (issue #37 icon-only badge). */
    fun callerSourceBadge(
        call: UnifiedCallInfo?,
        presentationAllowsName: Boolean
    ): CallerSourceBadge? =
        org.evensteven.phone.ui.incall.callerSourceBadge(call, presentationAllowsName)

    /** Delegates to the top-level [sipSavedContactBadge] (#37 internet saved contact). */
    fun sipSavedContactBadge(
        call: UnifiedCallInfo?,
        peer: PeerIdentity?,
        presentationAllowsName: Boolean
    ): CallerSourceBadge? =
        org.evensteven.phone.ui.incall.sipSavedContactBadge(call, peer, presentationAllowsName)

    /** Delegates to the top-level [callerNameAllowsNameFor] (issue #29/#30). */
    fun callerNameAllowsNameFor(info: UnifiedCallInfo?): Boolean =
        org.evensteven.phone.ui.incall.callerNameAllowsNameFor(info)

    /** Delegates to the top-level [nextAudioRoute]. */
    fun nextAudioRoute(current: AudioRoute): AudioRoute =
        org.evensteven.phone.ui.incall.nextAudioRoute(current)

    /** Offered-aware tile cycle (#1165); delegates to the top-level overload. */
    fun nextAudioRoute(current: AudioRoute, offeredRoutes: Set<AudioRoute>?): AudioRoute =
        org.evensteven.phone.ui.incall.nextAudioRoute(current, offeredRoutes)

    /** Delegates to the top-level [needsAudioRouteDialog] count form. */
    fun needsAudioRouteDialog(routeCount: Int): Boolean =
        org.evensteven.phone.ui.incall.needsAudioRouteDialog(routeCount)

    /**
     * Delegates to the top-level [reportedRouteDisplay] (issue #56 slice B);
     * [actualAgeMs] threads the stamped actual-routes observation age (#56
     * slice 6) with a null default so unstamped callers keep the
     * never-expiring behaviour. The #831 D2 report/request stamps and the
     * UNAVAILABLE flag default to legacy when unstamped callers omit them.
     */
    fun reportedRouteDisplay(
        requested: AudioRoute?,
        confirmedPlayback: AudioRoute?,
        confirmedCapture: AudioRoute?,
        legacyFallback: AudioRoute,
        actualPlayback: AudioRoute? = null,
        actualCapture: AudioRoute? = null,
        actualAgeMs: Long? = null,
        confirmedAtMs: Long? = null,
        requestedAtMs: Long? = null,
        engineReportUnavailable: Boolean = false,
        actualAtMs: Long? = null,
        bluetoothChoiceFailed: Boolean = false,
        offeredRoutes: Set<AudioRoute>? = null
    ): ReportedRouteDisplay =
        org.evensteven.phone.ui.incall.reportedRouteDisplay(
            requested = requested,
            confirmedPlayback = confirmedPlayback,
            confirmedCapture = confirmedCapture,
            legacyFallback = legacyFallback,
            actualPlayback = actualPlayback,
            actualCapture = actualCapture,
            actualAgeMs = actualAgeMs,
            confirmedAtMs = confirmedAtMs,
            requestedAtMs = requestedAtMs,
            engineReportUnavailable = engineReportUnavailable,
            actualAtMs = actualAtMs,
            bluetoothChoiceFailed = bluetoothChoiceFailed,
            offeredRoutes = offeredRoutes
        )

    /** Alias for [needsAudioRouteDialog] (test-peer proposed name): count form. */
    fun shouldShowAudioRouteDialog(availableRouteCount: Int): Boolean =
        needsAudioRouteDialog(availableRouteCount)

    /** Alias for [needsAudioRouteDialog]: collection form. */
    fun shouldShowAudioRouteDialog(availableRoutes: Collection<AudioRoute>): Boolean =
        availableRoutes.size > 2

    /**
     * Elapsed seconds with (nowMs, connectedAtMs) argument order; delegates to
     * the canonical gated top-level form (connectedAtMs <= 0 yields 0, the
     * difference is coerced >= 0). The timer composable additionally gates
     * ticking on ACTIVE/ON_HOLD via shouldTickCallTimer.
     */
    fun elapsedSeconds(nowMs: Long, connectedAtMs: Long): Long =
        org.evensteven.phone.ui.incall.elapsedSeconds(
            connectedAtMs = connectedAtMs,
            nowMs = nowMs
        )

    /**
     * Monotonic-aware facade form (#606): same clock order as the member above
     * plus the monotonic stamp and its now. Delegates to the canonical
     * top-level overload; stamp-less calls keep the legacy wall diff.
     */
    fun elapsedSeconds(
        nowMs: Long,
        connectedAtMs: Long,
        connectedElapsedMs: Long,
        elapsedNowMs: Long
    ): Long =
        org.evensteven.phone.ui.incall.elapsedSeconds(
            connectedAtMs = connectedAtMs,
            connectedElapsedMs = connectedElapsedMs,
            nowMs = nowMs,
            elapsedNowMs = elapsedNowMs
        )

    /**
     * Delegates to the canonical top-level [formatDuration], preserving the
     * original arithmetic exactly (negative input is not normalized; the
     * elapsedSeconds path already coerces, so the UI timer never reaches it).
     */
    fun formatDuration(sec: Long): String =
        org.evensteven.phone.ui.incall.formatDuration(sec)

    /**
     * Wildcard-transport stale-call check: expected id must be non-blank and
     * exactly equal to the actual id; transports must agree only when both
     * sides know them (null on either side matches on id alone).
     */
    fun isCurrentCall(
        expectedId: String?,
        expectedTransport: CallTransportType?,
        actualId: String?,
        actualTransport: CallTransportType?
    ): Boolean {
        if (expectedId.isNullOrBlank()) return false
        if (expectedId != actualId) return false
        return expectedTransport == null ||
            actualTransport == null ||
            expectedTransport == actualTransport
    }

    /**
     * Stale-guarded DTMF restore for recreation: the snapshot's typed digits
     * (sanitized) only when its call id exactly equals [currentCallId];
     * a replaced call, blank/missing current id, or null snapshot yields "".
     */
    fun restoreSnapshot(snapshot: InCallSnapshot?, currentCallId: String?): String {
        if (snapshot == null || snapshot.callId != currentCallId) return ""
        return sanitizeDtmfDigits(snapshot.dtmfTyped)
    }
}
