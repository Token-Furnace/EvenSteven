package org.evensteven.phone.telecom

import org.evensteven.phone.data.personalLabelFor
import org.evensteven.phone.data.RoleConsentStore
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.ContactsContract
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.DisconnectCause
import android.telecom.InCallService
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telecom.VideoProfile
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.evensteven.phone.service.SipCallTransitions
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.R
import org.evensteven.phone.routing.AndroidEmergencyDetector
import org.evensteven.phone.data.DialledSimNumbers
import org.evensteven.phone.data.SettingsRepository
import org.evensteven.phone.data.SimRepository
import org.evensteven.phone.data.screeningConfig
import org.evensteven.phone.model.FailedCallTarget
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.CallerPresentationDecision
import org.evensteven.phone.model.callerPresentationLabelRes
import org.evensteven.phone.model.labelKey
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.userIdFromHandleString
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.LocalHoldState
import org.evensteven.phone.model.SecondaryCallInfo
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.model.ScamCallCheckCarry
import org.evensteven.phone.model.ScamCallCheckVerdict
import org.evensteven.phone.sip.CauseChain
import org.evensteven.phone.spamlist.spamListHits
import org.evensteven.phone.spamlist.spamWarning
import org.evensteven.phone.service.CallActionReceiver
import org.evensteven.phone.service.IncomingCallUiVisibility
import org.evensteven.phone.service.IncomingPresentation
import org.evensteven.phone.service.useHeadsUpCallChannel
import org.evensteven.phone.service.canUseFullScreenIntentCompat
import org.evensteven.phone.service.fsiLaunchSuppressionReason
import org.evensteven.phone.service.incomingPresentation
import org.evensteven.phone.service.shouldLaunchDirectActivity
import org.evensteven.phone.service.CustomRingbackManager
import org.evensteven.phone.service.IncomingRingController
import org.evensteven.phone.service.NothingGlyphManager
import org.evensteven.phone.model.incomingSpamText
import org.evensteven.phone.model.screeningNotice
import org.evensteven.phone.model.withScreeningNotice
import org.evensteven.phone.data.ringAccountKey
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.CallerPresentation
import org.evensteven.phone.screening.LookupBudget
import org.evensteven.phone.screening.RejectReason
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.ScreeningDecision
import org.evensteven.phone.screening.scamcallcheck.LineLookupConsent
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckCaller
import org.evensteven.phone.scamcallcheck.ScamCallCheckLineConsent
import org.evensteven.phone.scamcallcheck.ScamCallCheckLookups
import org.evensteven.phone.service.ringsQuietly
import org.evensteven.phone.ui.ring.LineOccupancy
import org.evensteven.phone.ui.ring.RingAccountKeys
import org.evensteven.phone.ring.RingCall
import org.evensteven.phone.ring.RingSilenceEcho
import org.evensteven.phone.ui.ring.RingTransport
import org.evensteven.phone.ui.MainActivity
import org.evensteven.phone.ui.incall.InCallActivity
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors


/**
 * Manages cellular (GSM / VoLTE / VoWiFi / CDMA) calls received from Android's InCallService.
 * Strictly ignores EvenSteven's own self-managed SIP calls.
 */
/** Handle-free projection of one bound SIM line for [ringKeyForSimPure]. */
data class BindingProjection(
    val descriptorId: CallLineId.Sim,
    val handleId: String,
    val descriptorHandleId: String,
    val subscriptionId: Int?,
    val slotIndex: Int,
)

class CellularCallManager(
    private val context: Context,
    private val simRepository: SimRepository,
    private val settingsRepository: SettingsRepository,
    // #844: shared incoming-ring owner (also used by the SIP path). SIM calls
    // use it only for non-default per-account policies; Telecom rings default.
    private val incomingRing: IncomingRingController,
    private val glyphManager: NothingGlyphManager,
    private val onCallLogDirty: () -> Unit,
    // #827: called when a SIM call is answered while a SIP call may be active,
    // so the coordinator can park SIP at answer time (never at ring time).
    private val onCellularAnsweredWhileSipActive: () -> Unit,
    // Issue #59 fix 2: a refused cellular merge (no conferenceable leg,
    // no merge capability, or a Telecom call throwing) is silent today;
    // this callback lets the coordinator log that refusal category-only.
    // Defaulted so existing constructions keep compiling unchanged.
    private val onMergeRefused: () -> Unit = {},
    // Screening of a ringing call by creation time and line (null: SIM unknown).
    /** A SIP call is ringing for the user to hear. */
    private val sipRings: () -> Boolean = { false },
    private val screeningOf: (Long, String?) -> SimCallScreening = { _, _ -> SimCallScreening() },
    // Stores why a call was refused or silenced, for Recents.
    private val onScreened: (Long, RejectReason) -> Unit = { _, _ -> },
    // The user declined a quiet call: its row is no longer a silenced one.
    private val onScreenedDeclined: (Long) -> Unit = {},
    // Issue #833: a cellular call end that carries a disconnect cause is
    // reported here as a CauseChain (primitives only, never raw text). The
    // coordinator publishes it to the shared lastCallFailure slot and logs a
    // category-only line. Defaulted so existing constructions keep compiling.
    private val onCellularCallFailure: (CauseChain, FailedCallTarget?) -> Unit = { _, _ -> },
    // #1230: the SIM call transitioned ringing -> answered, whoever answered
    // it (call key, headset/car button, watch, another app through Telecom,
    // auto-answer). Telecom's answer-time mute(false) policy flip runs for
    // every answerer, so the #1207 answer-window guard must arm on this
    // platform transition too, not only in the app's own Answer funnel.
    private val onSimCallAnswered: () -> Unit = {},
    // #1230 gap B: ring-time mute-arm seeding (snapshot + muted-since-ring
    // latch) for an incoming SIM call, regardless of quiet/silent screening.
    // Seeding must exist before the answer funnel can fire, so it runs even
    // where the pause-gated callback below is skipped for quiet calls.
    private val onSimRingMuteSeed: () -> Unit = {},
    // #1230 gap A hygiene: the tracked SIM call stopped ringing without an
    // answer (declined, missed, caller hung up), so its ring-time arms never
    // reach the funnel and must not go stale until the next ring.
    private val onSimRingEnded: () -> Unit = {},
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val dtmf = CellularDtmf<Call>(
        play = { call, digit -> call.playDtmfTone(digit) },
        stop = { call -> call.stopDtmfTone() },
        schedule = { task, delay -> mainHandler.postDelayed(task, delay) },
    )
    private val lookupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var postedChannelId: String? = null
    private var quietIncoming = false

    // ES-PEI23 SIM-FOLD: ScamCallCheck lookup capture worker and per-call state.
    private val sccCaptureExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "scc-sim-capture").apply { isDaemon = true }
    }
    private val sccIdentityFutures = ConcurrentHashMap<String, CompletableFuture<org.evensteven.phone.screening.CallerIdentity>>()
    private val sccOwnership = ConcurrentHashMap<Call, String>()
    private val sccCaptureGenerations = ConcurrentHashMap<String, Pair<String, Long>>()
    private var sccCaptureNextToken: Long = 1L

    // In-memory ScamCallCheck verdicts per cellular callId (ES-PEI23), set only
    // while that same callId rings; display gates on phase so answer/end clear.
    private val scamVerdicts = mutableMapOf<String, ScamCallCheckVerdict>()
    private val scamCarries = mutableMapOf<String, ScamCallCheckCarry>()

    /** The call in the separate notification of a quiet call beside another SIM call. */
    val quietNotifiedCallId: String? get() = quietNotified?.callId
    private var quietNotified: UnifiedCallInfo? = null

    init {
        CoroutineScope(SupervisorJob() + Dispatchers.Main).launch {
            IncomingCallUiVisibility.visible.collect(::onCallScreenVisibility)
        }
        CoroutineScope(SupervisorJob() + Dispatchers.Main).launch {
            var before = PersonalLabels.all.value
            PersonalLabels.all.collect { labels ->
                val old = before
                before = labels
                // #37: a call's notice was posted without waiting for the labels.
                fun changed(info: UnifiedCallInfo) =
                    personalLabelFor(info.remoteNumber, old) != personalLabelFor(info.remoteNumber, labels)
                _snapshot.value.primary?.takeIf(::changed)?.let { postCellularNotification(it, update = true) }
                quietNotified?.takeIf(::changed)?.let {
                    postCellularNotification(it, QUIET_NOTIFICATION_ID, update = true)
                }
            }
        }
    }

    internal val binding = InCallBinding<InCallService>(::clearServiceState)
    val inCallService: InCallService? get() = binding.current

    private val calls = mutableListOf<Call>()
    private val callIds = HashMap<Call, String>()
    private val selectPhoneAccountPromptedCalls = HashSet<Call>()
    private val screened = ScreenedRinging<Call>()
    private val callbacks = HashMap<Call, Call.Callback>()
    // Per-call disconnect-cause snapshot, keyed by Call object. Populated at
    // capture time (onStateChanged/onDetailsChanged) and read by the
    // coordinator through onCellularCallFailure; entries die with the call.
    private val callDisconnectCauses = HashMap<Call, CauseChain>()
    // #833 svc-e R5 published-identity set: calls whose real chain was published.
    // Survives teardown (re-add-duplicate guard) and releaseCall (exactly-once
    // latch for late capture after retire); see NOTES.md for the judgment.
    private val publishedCallIdentities = HashSet<Call>()
    // #833 svc-e R4 capture-linger callback per tracked call: only attempts
    // real-aware capture on late callbacks after retire/removal; never refreshes
    // UI/snapshot; survives releaseCall's unregister of the main callback.
    private val captureLingerCallbacks = HashMap<Call, Call.Callback>()
    // #833 svc-e R4 bound: delayed final capture attempt per call.
    private val finalCaptureTasks = HashMap<Call, Runnable>()
    private val emergencyDetector = AndroidEmergencyDetector(context)
    private val contacts = CallContacts<Call, ResolvedContact>()
    private val builtInNames = CallContacts<Call, String>()
    // #958: name of the spam list a ringing caller is on, looked up once per call.
    private val spamWarnings = CallContacts<Call, String>()
    // Generation guard for async contact lookups: confined to the same
    // Telecom-callback/main-handler thread as the rest of this manager state.
    private val lookupGuard = CallerIdentityLookupGuard()

    // Issue #30: a contacts change only invalidates the per-call cache and
    // re-runs refreshState(), i.e. the existing display paths (snapshot and
    // notification). It adds no new identity exposure; presentation gating
    // stays with issue #29. No logging on this path.
    private var contactsObserverRegistered = false
    private val contactsRefreshTask = Runnable {
        if (calls.isEmpty()) return@Runnable
        // Issue #30: stale in-flight lookups must not repopulate the cache
        // after a contact edit/delete cleared it (a call not rebuilt by the
        // refresh below could otherwise land a pre-edit result).
        lookupGuard.invalidateAll()
        contacts.invalidateAll()
        spamWarnings.invalidateAll()
        builtInNames.invalidateAll()
        refreshState()
    }
    private val contactsObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            if (calls.isEmpty()) return
            // Coalesce sync bursts. 180 ms mirrors the handler-delay precedent
            // wired in this file: CellularDtmf's 180 ms stop scheduled via
            // mainHandler.postDelayed (CellularDtmf.kt:20, scheduled at :76).
            mainHandler.removeCallbacks(contactsRefreshTask)
            mainHandler.postDelayed(contactsRefreshTask, CONTACTS_CHANGE_COALESCE_MS)
        }
    }

    // Display snapshot only: these values are seeded locally and are NOT
    // framework truth until the first onAudioStateChanged callback arrives.
    // Telecom's CallAudioState stays authoritative; resetAudioState() restores
    // the same defaults for the next call.
    private var currentAudioRoute: AudioRoute = AudioRoute.EARPIECE
    private var availableAudioRoutes: Set<AudioRoute> = setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER)
    private var isMuted: Boolean = false

    // Per-call assert-repair bookkeeping (mirrors the per-call callIds /
    // callbacks maps): each call gets at most one framework audio repair
    // sequence, reset when the call is added or released. A clean callback
    // that needs no repair does not consume the assert, so a later transient
    // mute on the same call can still be repaired once.
    private val audioAssertedCalls = HashSet<Call>()
    // Session-wide user-mute intent (#177 residual): Telecom mute and
    // CallAudioState are service-wide, not per-Call, so any user mute toggle
    // (on or off) latches intent for the whole audio session. It is cleared
    // when the last call is released, a new session starts, or the service
    // is destroyed — never by unmuting and never keyed to whichever Call
    // happens to be primary. Prevents a future repair path from clearing an
    // intentional user mute (observation-only today; see logAudioAssertCandidate).
    private var userMuteToggledInSession = false
    private var lastLoggedAudioState: LoggedAudioState? = null
    private var droppedBindingCallbacks = 0

    private val _snapshot = MutableStateFlow(CellularCallsSnapshot())
    val snapshot: StateFlow<CellularCallsSnapshot> = _snapshot.asStateFlow()

    init {
        incomingRing.setSource(RingTransport.CELLULAR, ::ringCalls)
    }

    /**
     * #606: monotonic connect stamp per Telecom call, taken once when the call
     * connects. Every rebuild (Telecom state/details, audio, contacts, mute)
     * reuses the stored stamp so the in-call timer never resets and stays
     * wall-jump immune; the entry dies with the call (release / teardown).
     */
    private val connectedElapsedStamps = HashMap<Call, Long>()

    /**
     * #833 B2 repair: per-call incoming flag taken when the call is first
     * added (STATE_RINGING at add = incoming). Call.Details.callDirection
     * is authoritative at capture time; this tracked flag is the fallback
     * for DIRECTION_UNKNOWN, where the state at disconnect is already DISCONNECTED. Entries die with the call
     * (releaseCall) or at service teardown, like the other per-call maps.
     */
    private val incomingCallFlags = HashMap<Call, Boolean>()

    /**
     * #1230: last seen Telecom state per tracked call, for the ringing ->
     * answered transition detection that arms the platform answer funnel for
     * every answerer. Entries die with the call (releaseCall), like the other
     * per-call maps.
     */
    private val simCallPrevStates = HashMap<Call, Int>()

    /** #1230: calls whose answered transition already fired the platform funnel once. */
    private val simCallAnswerFired = HashSet<Call>()

    /**
     * #1230 gap A hygiene: tracked calls that were seen ringing. A ringing call
     * that is released without the answer funnel having fired ended without an
     * answer (declined, missed, caller hung up), so its ring-time mute arms are
     * cleared through [onSimRingEnded] instead of going stale. Entries die with
     * the call (releaseCall), like the other per-call maps.
     */
    private val simCallRangSeen = HashSet<Call>()

    /**
     * 3-layer isolation guard: ensures self-managed SIP calls can NEVER be double-handled
     * as cellular calls by EvenStevenInCallService.
     */
    fun shouldIgnoreCall(call: Call): Boolean {
        val details = call.details ?: return false
        if (details.hasProperty(Call.Details.PROPERTY_SELF_MANAGED)) return true
        val handle = details.accountHandle
        if (handle != null && handle.componentName.packageName == context.packageName) return true
        if (handle?.id == SipTelecomHelper.ACCOUNT_ID) return true
        return false
    }

    fun onCallAdded(service: InCallService, call: Call) {
        val staleBinding = !binding.owns(service)
        if (staleBinding || shouldIgnoreCall(call)) {
            droppedBindingCallbacks++
            Log.w(
                TAG,
                "onCallAdded dropped: ${if (staleBinding) "stale-binding" else "filtered-call"} " +
                    "(dropped=$droppedBindingCallbacks)"
            )
            return
        }
        ensureNotificationChannels()

        if (calls.contains(call)) return
        // Also covers emergency calls dialed outside our dial pad (lock screen, SOS).
        if (isOutgoingEmergencyCall(call)) settingsRepository.noteEmergencyCall()
        // Never in the way of the call itself.
        if (call.details?.callDirection == Call.Details.DIRECTION_OUTGOING) {
            runCatching {
                val region = simRepository.inventory.value.bindings
                    .singleOrNull { it.handle == call.details.accountHandle }?.descriptor?.homeCountry
                DialledSimNumbers.note(context, call.details.handle?.schemeSpecificPart, region = region)
            }
        }
        if (calls.isEmpty()) userMuteToggledInSession = false
        val callId = "cell_${UUID.randomUUID()}"
        calls.add(call)
        callIds[call] = callId
        sccOwnership[call] = callId // ES-PEI23 RACE-FOLD: mirror for capture workers
        incomingCallFlags[call] = call.stateCompat() == Call.STATE_RINGING // #833 B2 fallback direction
        simCallPrevStates[call] = call.stateCompat()
        // #1230 gap B: seed the ring-time mute arms (snapshot + muted-since-ring
        // latch) for every incoming SIM call regardless of quiet/silent
        // screening, BEFORE the already-answered-at-add funnel below can fire
        // (a quiet call never reaches the !quiet gate at the pause site below,
        // and refreshState's late pause re-arms after the funnel). Outgoing
        // calls never seed: the answer flip is incoming-answered only.
        if (isIncomingSimCall(call) || call.stateCompat() == Call.STATE_RINGING) onSimRingMuteSeed()
        // #1230: a call added already answered (quiet call answered on a watch
        // or headset shows up now) never saw a ringing state here: fire the
        // platform answer funnel once for it too, whoever answered it.
        detectSimCallAnswered(call, call.stateCompat(), fromAdd = true)
        audioAssertedCalls.remove(call)
        registerContactsObserver()

        val callback = object : Call.Callback() {
            private fun refreshIfCurrent() {
                if (binding.owns(service) && callbacks[call] === this) refreshState()
            }

            override fun onStateChanged(c: Call, state: Int) {
                // #895: another app placed a call with no default SIM -> Telecom
                // asks the default dialer to select a phone account. Answer it;
                // never sit on CONNECTING forever.
                if (state == Call.STATE_SELECT_PHONE_ACCOUNT &&
                    binding.owns(service) && callbacks[call] === this) {
                    handleSelectPhoneAccount(c)
                } else if (selectPhoneAccountPromptedCalls.remove(c) &&
                    isPhoneAccountSelectionHandoffState(state)) {
                    launchInCallScreenIfNeeded(isIncoming = false)
                }
                // Capture the disconnect cause before refreshState() retires
                // the call (releaseCall unregisters this callback).
                if (state == Call.STATE_DISCONNECTED &&
                    binding.owns(service) && callbacks[call] === this) {
                    c.details?.let { captureDisconnectCause(c, it) }
                }
                if (binding.owns(service) && callbacks[call] === this) {
                    detectSimCallAnswered(c, state)
                }
                refreshIfCurrent()
            }

            override fun onDetailsChanged(c: Call, details: Call.Details) {
                // Issue #30: a late-arriving or changed number arrives here.
                // Refresh the snapshot and start a lookup only when the
                // presentation gate allows identity (no new provider access).
                if (binding.owns(service) && callbacks[call] === this) {
                    // Capture a disconnect cause while the call is disconnected
                    // before refreshState() retires the call.
                    if (c.stateCompat() == Call.STATE_DISCONNECTED) {
                        captureDisconnectCause(c, details)
                    }
                    refreshState()
                    maybeStartIdentityLookup(call)
                }
            }

            override fun onChildrenChanged(c: Call, children: MutableList<Call>) {
                refreshIfCurrent()
            }

            override fun onParentChanged(c: Call, parent: Call?) {
                refreshIfCurrent()
            }

            override fun onConferenceableCallsChanged(c: Call, conferenceableCalls: MutableList<Call>) {
                refreshIfCurrent()
            }
        }
        callbacks[call] = callback
        call.registerCallback(callback)
        // #833 svc-e R4 capture-linger for tracked calls only (filtered self-managed
        // SIP never reaches here): late real-cause capture after retire/removal.
        registerCaptureLinger(call)

        val isIncoming = call.stateCompat() == Call.STATE_RINGING
        if (isIncoming) screenRingingCall(call)
        val quiet = screened.isQuiet(call)
        if (isIncoming) {
            // #844/#827: the ring decision sees the live SIP call (it stays
            // active while this SIM call rings), so the ringing call gets the
            // call-waiting tone instead of the full ring. SIP is parked only
            // when the user answers, never here.
            incomingRing.sync()
        }
        if (isIncoming && !quiet) {
            glyphManager.startIncomingRing(settingsRepository.isNothingGlyphEnabled())
        }

        refreshState()
        // Issue #30: start the initial lookup (onCallAdded was the only
        // trigger before; onDetailsChanged now covers late numbers too).
        maybeStartIdentityLookup(call)
        // #895: call may arrive already in STATE_SELECT_PHONE_ACCOUNT (no default SIM).
        val promptingForPhoneAccount = call.stateCompat() == Call.STATE_SELECT_PHONE_ACCOUNT &&
            handleSelectPhoneAccount(call)
        if (!quiet && !promptingForPhoneAccount) launchInCallScreenIfNeeded(isIncoming)
    }

    /**
     * Applies the choice of the SIM this call is on. Android's screening service
     * is not told the SIM, so it could apply only what all SIMs agree on.
     */
    private fun screenRingingCall(call: Call) {
        val createdMs = call.details?.creationTimeMillis ?: return
        val result = screeningOf(createdMs, knownSimLine(call))
        screened.add(call, result.decision)
        result.reasonToRecord?.let { onScreened(createdMs, it) }
        when (result.decision) {
            is ScreeningDecision.Reject, is ScreeningDecision.SilentReject -> call.reject(false, null)
            else -> Unit
        }
    }

    /**
     * #1230 platform answer funnel trigger: the SIM call transitioned
     * ringing -> answered, whoever answered it (call key, headset/car button,
     * watch, another app through Telecom, auto-answer). Telecom's answer-time
     * mute(false) policy flip runs for every answerer, not only the app's own
     * Answer button (AOSP Telecomm CallAudioManager.onIncomingCallAnswered:
     * "Turn off mute when a new incoming call is answered iff it's not a
     * handover." -> mute(false)), so the #1207 answer-window guard must arm
     * on this platform transition too. Fires once per call cycle; outgoing
     * calls never fire (the flip is incoming-answered only).
     */
    private fun detectSimCallAnswered(c: Call, newState: Int, fromAdd: Boolean = false) {
        val prev = simCallPrevStates[c]
        simCallPrevStates[c] = newState
        if (c.parent != null) return
        if (!isIncomingSimCall(c)) return
        // #1230 gap A hygiene: remember every tracked incoming call seen
        // ringing (at add or on a later ringing transition) so its release
        // without an answer can clear the ring-time mute arms.
        if (newState == Call.STATE_RINGING) simCallRangSeen.add(c)
        if (newState !in ANSWERED_STATES) return
        if (!fromAdd && prev != Call.STATE_RINGING) return
        if (simCallAnswerFired.add(c)) onSimCallAnswered()
    }

    private fun isIncomingSimCall(c: Call): Boolean {
        val details = c.details
        if (details != null) return captureIsIncoming(c, details)
        return incomingCallFlags[c] == true
    }

    /**
     * #1230 gap A: a tracked incoming SIM call is still ringing or unanswered
     * (not yet ACTIVE/HOLDING, not disconnected/disconnecting) — the window in
     * which a mute=true apply to the SIP primary must arm the muted-since-ring
     * latch. Reads the tracked calls directly, NOT the display snapshot: quiet
     * or silent-screened calls are filtered out of the snapshot's primary, so
     * the snapshot alone cannot see them ringing. Outgoing calls never open the
     * window: the answer flip is incoming-answered only.
     */
    fun simCallRingingOrUnanswered(): Boolean = calls.any { isRingingOrUnanswered(it) }

    /** #1230 D1: one tracked call still rings/unanswered (see [simCallRingingOrUnanswered]). */
    private fun isRingingOrUnanswered(call: Call): Boolean {
        if (call.parent != null) return false
        if (!isIncomingSimCall(call) && call.stateCompat() != Call.STATE_RINGING) return false
        val state = call.stateCompat()
        return state !in ANSWERED_STATES &&
            state != Call.STATE_DISCONNECTED && state != Call.STATE_DISCONNECTING
    }

    /**
     * #1230 D1: one tracked SIM call is answered/active (ACTIVE or HOLDING, not
     * disconnected/disconnecting) — while it lives, a service-wide
     * VoipConnection.setMuted(true) push would mute the SIM leg's mic too, so the
     * SIP re-assert must stay local and Telecom's re-push deferred until the SIM
     * call ends. Reads the tracked calls directly, NOT the display snapshot: a
     * quiet/silent-screened answered call can stay filtered out of the
     * snapshot's primary, so the snapshot alone cannot see it answered.
     * Conference children ride their parent's state and never gate alone.
     */
    fun simCallAnsweredOrActive(): Boolean = calls.any { isAnsweredOrActive(it) }

    /** #1230 D1: one tracked call is answered/active (see [simCallAnsweredOrActive]). */
    private fun isAnsweredOrActive(call: Call): Boolean {
        if (call.parent != null) return false
        val state = call.stateCompat()
        return state in ANSWERED_STATES &&
            state != Call.STATE_DISCONNECTED && state != Call.STATE_DISCONNECTING
    }

    /**
     * #1551: one tracked SIM call is engaged (dialling/connecting/active) while a
     * waiting SIP resume executes, so the resume stays dropped and SIP never talks
     * beside it. Reads the tracked calls directly, NOT the display snapshot: an
     * engaged call can sit in secondary (ringing-first primary priority picks the
     * ringing call first) or stay filtered out as quiet/hidden, so the snapshot
     * alone cannot see it engaged. Conference children ride their parent's state
     * and never gate alone; a held (ON_HOLD) leg never gates so the swap
     * confirmation itself is never blocked; ringing-only stays open (#827).
     * Off the main thread the snapshot legs are read instead: raw `calls` is
     * confined to the Telecom-callback/main-handler thread and an off-main engine
     * callback must not race Telecom's mutations mid-iteration.
     */
    fun simCallEngaged(): Boolean {
        // #1551 concurrency: raw `calls` is confined to the Telecom-callback/main
        // handler thread; an engine may invoke a listener off the main thread in
        // the residual window the repo acknowledges (onCallEnded), which would
        // race Telecom's mutations mid-iteration, so off the main thread the
        // snapshot legs are read instead - same seam the old guard used.
        if (Looper.myLooper() != Looper.getMainLooper()) {
            val primary = _snapshot.value.primary?.phase
            val secondary = _snapshot.value.secondary?.phase
            return phaseEngaged(primary) || phaseEngaged(secondary)
        }
        return calls.any { isEngaged(it) }
    }

    /** #1551: one tracked call is dialling/connecting/active (see [simCallEngaged]). */
    private fun isEngaged(call: Call): Boolean {
        if (call.parent != null) return false
        val state = call.stateCompat()
        if (state == Call.STATE_DISCONNECTED || state == Call.STATE_DISCONNECTING) return false
        return phaseEngaged(mapPhase(state))
    }

    /** #1551: engaged phases DIALING/CONNECTING/ACTIVE gate a waiting SIP resume. */
    private fun phaseEngaged(phase: CallPhase?): Boolean {
        return phase == CallPhase.DIALING || phase == CallPhase.CONNECTING || phase == CallPhase.ACTIVE
    }

    /** The SIM [call] is on, or while that is not known every SIM it may be on. */
    private fun linesOf(call: Call): Collection<String> = knownSimLine(call)?.let(::listOf)
        ?: EvenStevenApp.instance.effectiveScreeningConfig.actions
            .possibleSimLines(simRepository.inventory.value.bindings.map { it.ringAccountKey })

    /**
     * #895: handle a call waiting for phone-account selection. Chooses a SIM via
     * the pure [choosePhoneAccount] (no Android types) over call-capable SIM
     * handles, then answers Telecom. Fail-closed: on FailCall or on any error we
     * disconnect; we never silently dial on another line.
     */
    private fun handleSelectPhoneAccount(call: Call): Boolean {
        if (call !in calls || call.stateCompat() != Call.STATE_SELECT_PHONE_ACCOUNT) return false
        if (call in selectPhoneAccountPromptedCalls) return true
        val tm = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
        // Use getCallCapablePhoneAccounts() (call-capable SIM/telephony accounts).
        val handles = runCatching {
            @Suppress("MissingPermission")
            tm.getCallCapablePhoneAccounts()
        }.getOrDefault(emptyList())
        val candidates = handles.filter(::isCellularAccountHandle)
        val candidateIds = candidates.map { it.id.orEmpty() }
        val preferredId = resolvePreferredSelectAccountId(candidateIds)
        val isEmergency = isOutgoingEmergencyCall(call)
        val decision = choosePhoneAccount(
            candidateIds = candidateIds,
            preferredId = preferredId,
            isEmergency = isEmergency,
        )
        Log.i(
            TAG,
            "selectPhoneAccount decision=${decision::class.java.simpleName} " +
                "candidates=${candidateIds.size} emergency=$isEmergency"
        )
        return when (decision) {
            is SelectPhoneAccountDecision.AutoSelect -> {
                val handle = candidates.firstOrNull { it.id == decision.accountId } ?: candidates.firstOrNull()
                if (handle != null) {
                    runCatching { call.phoneAccountSelected(handle, false) }
                        .onFailure {
                            Log.w(TAG, "phoneAccountSelected failed; disconnecting", it)
                            disconnectSelectAccountFailure(call)
                        }
                } else {
                    disconnectSelectAccountFailure(call)
                }
                false
            }
            SelectPhoneAccountDecision.PromptUser -> {
                // Show MainActivity before publishing the picker request. The
                // caller skips InCallActivity until the user selects a SIM.
                selectPhoneAccountPromptedCalls.add(call)
                context.startActivity(
                    Intent(context, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    }
                )
                EvenStevenApp.instance.callCoordinator.requestSelectPhoneAccount(
                    callId = callIds[call].orEmpty(),
                    number = extractNumber(call),
                    candidateHandleIds = candidateIds,
                    onSelected = { handleId ->
                        val h = candidates.firstOrNull { it.id == handleId }
                        if (h != null && call in calls &&
                            call.stateCompat() == Call.STATE_SELECT_PHONE_ACCOUNT
                        ) {
                            runCatching { call.phoneAccountSelected(h, false) }
                                .onFailure { disconnectSelectAccountFailure(call) }
                        } else if (call in calls) {
                            disconnectSelectAccountFailure(call)
                        }
                    },
                    onDismiss = { if (call in calls) disconnectSelectAccountFailure(call) }
                )
                true
            }
            SelectPhoneAccountDecision.FailCall -> {
                disconnectSelectAccountFailure(call)
                false
            }
        }
    }

    private fun disconnectSelectAccountFailure(call: Call) {
        // android.telecom.Call.disconnect() takes no cause; fail closed by
        // disconnecting (no silent auto-dial on another line).
        runCatching { call.disconnect() }
    }

    private fun isCellularAccountHandle(handle: PhoneAccountHandle): Boolean {
        if (handle.componentName.packageName == context.packageName) return false
        if (handle.id == SipTelecomHelper.ACCOUNT_ID) return false
        val tm = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
        val account = runCatching { tm.getPhoneAccount(handle) }.getOrNull() ?: return false
        if (account.hasCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED)) return false
        val isSim = account.hasCapabilities(PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION) ||
            account.hasCapabilities(PhoneAccount.CAPABILITY_CALL_PROVIDER)
        // Exclude our SIP scheme-only accounts; accept SIM/call-provider telephony.
        val schemes = account.supportedUriSchemes
        val looksSipOnly = schemes.contains(PhoneAccount.SCHEME_SIP) && !schemes.contains(PhoneAccount.SCHEME_TEL)
        return isSim && !looksSipOnly
    }

    /**
     * Preferred account id for auto-selection: the user's selected SIM line if it
     * maps to a call-capable handle present among [candidateIds]; else null.
     */
    private fun resolvePreferredSelectAccountId(candidateIds: List<String>): String? {
        val selected = settingsRepository.current.selectedLineId as? CallLineId.Sim ?: return null
        val binding = simRepository.inventory.value.bindings.firstOrNull { it.descriptor.id == selected }
        val handleId = binding?.handle?.id
        return handleId?.takeIf { it in candidateIds }
    }

    /** Null unless the SIM itself is known: a mere handle id could miss that SIM's own choice. */
    private fun knownSimLine(call: Call): String? {
        val handle = call.details?.accountHandle ?: return null
        return simRepository.inventory.value.bindings.firstOrNull { it.handle == handle }?.ringAccountKey
    }

    fun onCallRemoved(service: InCallService, call: Call) {
        if (!binding.owns(service)) return // stale-instance ignore kept
        // #833 svc-e R3 terminal removal capture-first: attempt real capture from
        // call.details BEFORE the membership skip can lose it (under R2 deferred
        // calls stay in calls so membership holds). Never-tracked filtered
        // self-managed SIP stays silently ignored (membership in calls suffices).
        if (call in calls) captureRetiredDisconnectCause(call, call)
        runCatching {
            callIds[call]?.let { id ->
                // ES-PEI23 ENGINE RACE FIX: the ending call instance's per-call
                // capture token fences the engine endCall - a delayed end for an
                // old call whose id was reused by a new call never cancels it.
                val endedToken = sccCaptureGenerations[id]?.second ?: 0L
                ScamCallCheckLookups.endCall(id, endedToken)
                sccIdentityFutures.keys.removeIf { it.startsWith("$id|") } // ES-PEI23 SIM-FOLD memo expiry
            }
        } // ES-PEI23 call-scoped expiry
        if (call !in calls) return
        refreshState(removed = call)
    }

    /**
     * Single release path for a tracked call: unregister its callback and drop
     * its id and entry. Returns false for calls we never tracked (e.g. filtered
     * self-managed SIP), so their removal callbacks stay ignored.
     */
    private fun releaseCall(call: Call): Boolean {
        cancelFinalCaptureAttempt(call) // #833 svc-e R4: bound window ends with release.
        // #1230 gap A hygiene: a tracked incoming call that was seen ringing and
        // is released without the answer funnel having fired (declined, missed,
        // caller hung up while ringing) ends its ring without an answer: its
        // ring-time mute arms must not go stale until the next ring.
        // #1230 D1: only clear the coordinator's ring-time mute arms when NO
        // other tracked SIM call still rings/unanswered — a second ringing
        // SIM call's arms must survive this call's unanswered end.
        if (call.parent == null &&
            simCallRangSeen.contains(call) &&
            !simCallAnswerFired.contains(call) &&
            calls.none { it !== call && isRingingOrUnanswered(it) }
        ) {
            onSimRingEnded()
        }
        val callback = callbacks.remove(call) ?: return false
        val callKey = callIds[call]
        dtmf.disconnected(call)
        runCatching { call.unregisterCallback(callback) }
        calls.remove(call)
        selectPhoneAccountPromptedCalls.remove(call)
        // #895: a call that ended while its SIM question waited takes the question along.
        if (callKey != null) EvenStevenApp.instance.callCoordinator.clearSelectPhoneAccountRequest(callKey)
        if (calls.isEmpty()) userMuteToggledInSession = false
        callIds.remove(call)
        sccOwnership.remove(call) // ES-PEI23 RACE-FOLD: mirror keeps worker reads fresh
        if (callKey != null) sccCaptureGenerations.remove(callKey) // ES-PEI23 RACE-FOLD: capture generation dies with the call
        if (callKey != null) scamVerdicts.remove(callKey)
        if (callKey != null) scamCarries.remove(callKey)
        screened.remove(call)
        simCallPrevStates.remove(call)
        simCallRangSeen.remove(call)
        simCallAnswerFired.remove(call)
        callDisconnectCauses.remove(call) // #833 svc-e: per-call capture dies with the call.
        connectedElapsedStamps.remove(call)
        incomingCallFlags.remove(call)
        audioAssertedCalls.remove(call)
        // Issue #30: invalidate so any in-flight lookup for this call is stale.
        if (callKey != null) lookupGuard.invalidate(callKey)
        // Issue #29/#30: drop the cached contact with the call itself, so a
        // released call can never serve its identity/photo again.
        contacts.forget(call)
        builtInNames.forget(call)
        spamWarnings.forget(call)
        return true
    }

    // ---------------------------------------------------------------- Cause capture (#833)

    /**
     * Snapshots the disconnect cause of a disconnected cellular call into a
     * primitive-only [CauseChain] and hands it to [onCellularCallFailure].
     * Returns true only when a REAL chain was latched and published; a dummy
     * (ctor-default all-default) or null observation captures nothing (R1).
     *
     * Capture ordering: called from onStateChanged/onDetailsChanged while this
     * callback is still registered (guard `binding.owns(service) &&
     * callbacks[call] === this`), so it always runs before refreshState()
     * retires the call and releaseCall() unregisters the callback.
     *
     * Privacy: only cause codes are logged. The DisconnectCause label /
     * description / reason strings are copied into the chain as primitives for
     * the raw-chain debug view only and never appear in logcat.
     */
    private fun captureDisconnectCause(call: Call, details: android.telecom.Call.Details): Boolean {
        if (alreadyCaptured(call)) return false // #833 svc-e: exactly once per call.
        val cause = details.disconnectCause
        if (cause == null) {
            // #833 svc-e R4 belt-and-braces: null observation is not a real capture;
            // bound window lets a later cause-fill still publish before retire.
            scheduleFinalCaptureAttempt(call)
            return false
        }
        // #833 B2 repair: stamp direction + never-connected at the capture
        // boundary so the failure gate can tell a failed outgoing attempt
        // (remote decline / no answer / unknown, never connected) from a
        // normal answered hangup carrying the same telecom code.
        val chain = buildCauseChain(cause).copy(
            isIncoming = captureIsIncoming(call, details),
            neverConnected = details.connectTimeMillis == 0L,
        )
        if (!isRealDisconnectChain(chain)) {
            // #833 svc-e R1 realness gate: ctor-default dummy / all-default cause is
            // not a failure chain - nothing latched, nothing published. Category-only
            // deferred line on the first observation, no label/description/reason text.
            if (scheduleFinalCaptureAttempt(call)) {
                Log.i(TAG, "cellular_call_capture deferred cause=not-real")
            }
            return false
        }
        callDisconnectCauses[call] = chain
        publishedCallIdentities.add(call)
        // Log codes only: category-style, no label/description/reason text,
        // no phone numbers, no call identities.
        Log.i(
            TAG,
            "cellular_call_capture state=DISCONNECTED telecomCode=${cause.code} " +
                "telephonyCause=${telephonyDisconnectCause(cause) ?: "null"} " +
                "preciseCause=${preciseDisconnectCause(cause) ?: "null"} " +
                "imsCode=${imsCodeOf(cause) ?: "null"}"
        )
        onCellularCallFailure(chain, failedCallTarget(call, details))
        return true
    }

    /** #833: the number and SIM that "Call again" repeats; null for a conference. */
    private fun failedCallTarget(call: Call, details: android.telecom.Call.Details): FailedCallTarget? {
        if (details.hasProperty(Call.Details.PROPERTY_CONFERENCE)) return null
        // No name here: Telecom looks the contact up again for the new call.
        return FailedCallTarget.of(
            number = extractNumber(call),
            lineId = details.accountHandle?.let(::simLineId),
            displayName = "",
            withVideo = false,
        )
    }

    /**
     * #833 svc-e: defensive capture at the retired loop, before releaseCall()
     * unregisters the callback. Only fills a call whose cause was never
     * captured (Telecom may retire without a DISCONNECTED callback first);
     * already-captured calls publish exactly once. Real-aware (R1): a dummy
     * or null observation latches nothing and schedules the bound window.
     */
    private fun captureRetiredDisconnectCause(call: Call, removed: Call?) {
        if (alreadyCaptured(call)) return
        val details = call.details ?: return
        if (call.stateCompat() != Call.STATE_DISCONNECTED && call !== removed) return
        captureDisconnectCause(call, details)
    }

    /** #833 svc-e R1: exactly-once latch - latched map entry or surviving published identity. */
    private fun alreadyCaptured(call: Call): Boolean =
        callDisconnectCauses.containsKey(call) || publishedCallIdentities.contains(call)

    /**
     * #833 svc-e R1 realness gate: real iff NOT all-default ctor-dummy shape
     * (UNKNOWN code 0, blank label/description/reason, telephony 36/65535
     * defaults, no IMS). A dummy/null observation is never latched or published.
     */
    private fun isRealDisconnectChain(chain: CauseChain): Boolean =
        !(chain.telecomCode == 0 &&
            chain.telecomLabel.isNullOrBlank() &&
            chain.telecomDescription.isNullOrBlank() &&
            chain.telecomReason.isNullOrBlank() &&
            (chain.telephonyCause == null || chain.telephonyCause == 36) &&
            (chain.preciseCause == null || chain.preciseCause == 65535) &&
            chain.imsCode == null &&
            chain.imsExtra == null &&
            chain.imsExtraText.isNullOrBlank())

    /**
     * #833 svc-e R4 bound: delayed final attempt scheduled on first
     * DISCONNECTED-not-real observation. At expiry re-attempt real capture,
     * then release tracking regardless (publish nothing extra when still dummy).
     */
    private fun scheduleFinalCaptureAttempt(call: Call): Boolean {
        if (finalCaptureTasks.containsKey(call)) return false // first observation only
        val task = Runnable {
            finalCaptureTasks.remove(call)
            call.details?.let { captureDisconnectCause(call, it) }
            releaseCall(call) // bound: release tracking regardless
            refreshState()
        }
        finalCaptureTasks[call] = task
        mainHandler.postDelayed(task, FINAL_CAPTURE_DELAY_MS)
        return true
    }

    private fun cancelFinalCaptureAttempt(call: Call) {
        finalCaptureTasks.remove(call)?.let { mainHandler.removeCallbacks(it) }
    }

    private fun cancelBoundTasks() {
        finalCaptureTasks.values.forEach { mainHandler.removeCallbacks(it) }
        finalCaptureTasks.clear()
    }

    /**
     * #833 svc-e R4 capture-linger: per tracked call a Call.Callback that ONLY
     * attempts real-aware capture on late callbacks (onStateChanged /
     * onDetailsChanged / onCallDestroyed) with the exactly-once latch. Never
     * refreshes UI/snapshot; survives releaseCall's unregister of the main
     * callback (releaseCall unregisters only its own callback object);
     * unregistered in onServiceDestroyed only (service destroyed = identity gone).
     */
    private fun registerCaptureLinger(call: Call) {
        if (captureLingerCallbacks.containsKey(call)) return
        val linger = object : Call.Callback() {
            override fun onStateChanged(c: Call, state: Int) {
                if (state == Call.STATE_DISCONNECTED) attemptLateCapture(c)
            }

            override fun onDetailsChanged(c: Call, details: Call.Details) {
                if (c.stateCompat() == Call.STATE_DISCONNECTED) attemptLateCapture(c, details)
            }

            override fun onCallDestroyed(c: Call) {
                attemptLateCapture(c)
            }
        }
        captureLingerCallbacks[call] = linger
        runCatching { call.registerCallback(linger) }
    }

    private fun attemptLateCapture(c: Call, details: Call.Details? = null) {
        val d = details ?: c.details ?: return
        captureDisconnectCause(c, d)
    }

    /**
     * #833 svc-e R5 binding-lifecycle capture: one real-aware capture attempt per
     * tracked call from its details before the unregister loop (publish only if
     * real; mid-ACTIVE destroy with null/dummy publishes nothing).
     */
    private fun captureTrackedCallsAtTeardown() {
        for (call in calls.toList()) {
            call.details?.let { captureDisconnectCause(call, it) }
        }
    }

    /**
     * #833 B2: direction of a disconnected call at capture time.
     * Call.Details.callDirection is authoritative when known; for
     * DIRECTION_UNKNOWN the flag tracked at add time (ringing at add =
     * incoming) is the fallback.
     */
    private fun captureIsIncoming(call: Call, details: android.telecom.Call.Details): Boolean {
        if (details.callDirection != android.telecom.Call.Details.DIRECTION_UNKNOWN) {
            return details.callDirection == android.telecom.Call.Details.DIRECTION_INCOMING
        }
        return incomingCallFlags[call] ?: (call.stateCompat() == Call.STATE_RINGING)
    }

    /**
     * Builds a primitive-only [CauseChain] from a platform DisconnectCause.
     * API 34+ hidden system getters (getTelephonyDisconnectCause,
     * getTelephonyPreciseDisconnectCause, getImsReasonInfo) are read ONLY via
     * reflection, guarded by Build.VERSION.SDK_INT >= 34; every reflective
     * call is runCatching -> null on failure. Below API 34 the telephony
     * fields stay null and the SDK getters (code/label/description/reason)
     * are the only inputs.
     */
    private fun buildCauseChain(cause: android.telecom.DisconnectCause): CauseChain {
        val telephonyCause = telephonyDisconnectCause(cause)
        val preciseCause = preciseDisconnectCause(cause)
        return CauseChain(
            telecomCode = cause.code,
            telecomLabel = cause.label?.toString(),
            telecomDescription = cause.description?.toString(),
            telecomReason = cause.reason,
            telephonyCause = telephonyCause,
            preciseCause = preciseCause,
            imsCode = imsCodeOf(cause),
            imsExtra = imsExtraOf(cause),
            imsExtraText = imsExtraTextOf(cause),
            sipStatus = null,
            sipReasonProtocol = null,
            sipReasonCause = null,
            sipReasonText = null,
            provisionalOnly = false,
            endedAtMs = System.currentTimeMillis(),
            imsAbsent = imsReasonInfo(cause) == null,
            // #833 svc-e R1: flag the ConnectionService ctor-default telephony
            // values (AOSP defaults 36 / 65535 when the four-arg ctor never set
            // them) so a terminal-fallback chain cannot misread them as real.
            telephonyCauseDefaulted = telephonyCause == null || telephonyCause == 36,
            preciseCauseDefaulted = preciseCause == null || preciseCause == 65535,
        )
    }

    /** API 34+: DisconnectCause.getTelephonyDisconnectCause() via reflection. */
    private fun telephonyDisconnectCause(cause: android.telecom.DisconnectCause): Int? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching {
                cause.javaClass.getMethod("getTelephonyDisconnectCause").invoke(cause) as Int
            }.getOrNull() ?: telephonyFromToString(cause).first
        } else null

    /** API 34+: DisconnectCause.getTelephonyPreciseDisconnectCause() via reflection. */
    private fun preciseDisconnectCause(cause: android.telecom.DisconnectCause): Int? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching {
                cause.javaClass.getMethod("getTelephonyPreciseDisconnectCause").invoke(cause) as Int
            }.getOrNull() ?: telephonyFromToString(cause).second
        } else null

    /** API 34+: DisconnectCause.getImsReasonInfo() -> ImsReasonInfo.getCode() via reflection. */
    private fun imsCodeOf(cause: android.telecom.DisconnectCause): Int? =
        imsReasonInfo(cause)?.let { info ->
            runCatching { info.javaClass.getMethod("getCode").invoke(info) as Int }.getOrNull()
        }

    /** API 34+: DisconnectCause.getImsReasonInfo() -> ImsReasonInfo.getExtraCode() via reflection. */
    private fun imsExtraOf(cause: android.telecom.DisconnectCause): Int? =
        imsReasonInfo(cause)?.let { info ->
            runCatching { info.javaClass.getMethod("getExtraCode").invoke(info) as Int }.getOrNull()
        }

    /** API 34+: DisconnectCause.getImsReasonInfo() -> ImsReasonInfo.getExtraMessage() via reflection. */
    private fun imsExtraTextOf(cause: android.telecom.DisconnectCause): String? =
        imsReasonInfo(cause)?.let { info ->
            runCatching { info.javaClass.getMethod("getExtraMessage").invoke(info) as String }.getOrNull()
        }?.let(SipCallTransitions::boundedSipText) // network text: one bounded line, it can reach the screen (#833)

    /** API 34+: DisconnectCause.getImsReasonInfo() via reflection (never logged raw). */
    private fun imsReasonInfo(cause: android.telecom.DisconnectCause): Any? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching { cause.javaClass.getMethod("getImsReasonInfo").invoke(cause) }.getOrNull()
        } else null

    /**
     * #833 svc-e fallback tier: when the hidden system getters are blocked
     * (non-SDK interface enforcement), read the public DisconnectCause.toString()
     * shape "TelephonyCause: <t>/<p> ImsReasonInfo: <ims>" (AOSP toString,
     * verified against s25-coord dumpsys evidence). Codes only; the ImsReasonInfo
     * object itself stays unreadable here so ims fields stay null in this tier.
     */
    private fun telephonyFromToString(cause: android.telecom.DisconnectCause): Pair<Int?, Int?> {
        val text = runCatching { cause.toString() }.getOrNull().orEmpty()
        val match = TOSTRING_CAUSES.find(text)
        if (match == null) {
            Log.w(TAG, "cellular_cause_tier=tostring-parse-unavailable")
            return null to null
        }
        Log.w(TAG, "cellular_cause_tier=tostring-parse")
        val tele = match.groupValues[1].toIntOrNull()
        val precise = match.groupValues[2].toIntOrNull()
        return tele to precise
    }

    fun onCallRemoved(call: Call) {
        // Strictly ignore removal callbacks for calls we filtered out (e.g. self-managed SIP)
        if (call in calls) captureRetiredDisconnectCause(call, call) // #833 svc-e before unregister.
        if (!releaseCall(call)) return

        if (calls.isEmpty()) {
            isMuted = false
            CustomRingbackManager.stop()
            stopGlyphUnlessSipRings()
            cancelCellularNotification()
        }

        refreshState()
        onCallLogDirty()
    }

    /**
     * #1178: Telecom's mute-state echo on the bound InCallService (API 34+
     * InCallService.onMuteStateChanged, which this manager's service now
     * overrides). Mirrors onAudioStateChanged: stale bindings are dropped
     * loudly. Telecom muted=true is the ack of our mute push (SIP ack
     * registry); Telecom muted=false while the service-wide state actually
     * transitioned true -> false is the genuine-unmute origin marker for the
     * SIP forward gate (#1178 artefact rule) — false re-deliveries without a
     * transition are artefacts. Cellular mute display keeps flowing through
     * onAudioStateChanged unchanged.
     */
    fun onMuteStateChanged(service: InCallService, muted: Boolean) {
        if (!binding.owns(service)) {
            droppedBindingCallbacks++
            Log.w(TAG, "onMuteStateChanged dropped: stale-binding (dropped=$droppedBindingCallbacks)")
            return
        }
        if (muted) EvenStevenApp.instance.callCoordinator.onInCallServiceMuteEcho()
        // #1178 genuine-unmute origin marker: InCallService.onMuteStateChanged
        // fires when the service-wide mute state changes, so this false echo is
        // Telecom flipping muted true -> false (headset/system unmute); plain
        // re-deliveries without a change do not arrive here.
        else EvenStevenApp.instance.callCoordinator.onInCallServiceUnmuteEcho()
    }

    @Suppress("DEPRECATION")
    fun onAudioStateChanged(service: InCallService, audioState: CallAudioState) {
        if (!binding.owns(service)) {
            droppedBindingCallbacks++
            Log.w(TAG, "onAudioStateChanged dropped: stale-binding (dropped=$droppedBindingCallbacks)")
            return
        }
        // #599 cellular parity: a Telecom-originated mute flip (headset/car
        // button) is a user toggle for the session latch, same as the UI
        // toggle in toggleMute(). Route-only callbacks don't flip, and
        // echoes of our own setMuted match the value toggleMute already set.
        val prevMuted = isMuted
        if (audioState.isMuted != isMuted) userMuteToggledInSession = true
        isMuted = audioState.isMuted
        // #1178 genuine-unmute origin marker off the deprecated snapshot too
        // (covers platforms/callbacks where InCallService.onMuteStateChanged
        // never fires): the service-wide muted state actually flipped true ->
        // false here. Route-only re-deliveries keep isMuted equal and set
        // nothing, so a Bluetooth route change can never bless an unmute.
        if (prevMuted && !audioState.isMuted) {
            EvenStevenApp.instance.callCoordinator.onInCallServiceUnmuteEcho()
        }
        currentAudioRoute = mapRoute(audioState.route)
        availableAudioRoutes = supportedRoutes(audioState.supportedRouteMask)
            // #1165 parity: never fabricate EARPIECE from an empty mask.
            .ifEmpty { setOf(AudioRoute.SPEAKER) }
        logAudioStateTransition(audioState)
        logAudioAssertCandidate(audioState)
        refreshState()
    }

    /**
     * Restores the local display snapshot only. These defaults are not framework
     * truth: Telecom's CallAudioState remains authoritative and the next
     * onAudioStateChanged callback overwrites them.
     */
    private fun resetAudioState() {
        isMuted = false
        currentAudioRoute = AudioRoute.EARPIECE
        availableAudioRoutes = setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER)
    }

    private fun registerContactsObserver() {
        if (contactsObserverRegistered || !canReadContacts()) return
        val registered = runCatching {
            context.contentResolver.registerContentObserver(
                ContactsContract.Contacts.CONTENT_URI,
                true,
                contactsObserver
            )
        }.isSuccess
        if (registered) contactsObserverRegistered = true
    }

    private fun unregisterContactsObserver() {
        if (!contactsObserverRegistered) return
        contactsObserverRegistered = false
        mainHandler.removeCallbacks(contactsRefreshTask)
        runCatching { context.contentResolver.unregisterContentObserver(contactsObserver) }
    }

    fun onServiceDestroyed() {
        dtmf.finish()
        resetAudioState()
        audioAssertedCalls.clear()
        // #1230 D3: per-call answer-detection maps die with teardown too, or a
        // rebind re-adding the same Call already-answered would suppress the
        // funnel via stale simCallAnswerFired entries.
        simCallPrevStates.clear()
        simCallRangSeen.clear()
        simCallAnswerFired.clear()
        userMuteToggledInSession = false
        lastLoggedAudioState = null
        droppedBindingCallbacks = 0
        unregisterContactsObserver()
        lookupGuard.invalidateAll()
        contacts.clear()
        cancelBoundTasks()
        if (callbacks.isEmpty() && calls.isEmpty()) return
        captureTrackedCallsAtTeardown()
        val registered = callbacks.toMap()
        callbacks.clear()
        registered.forEach { (call, callback) ->
            runCatching { call.unregisterCallback(callback) }
        }
        val lingerRegistered = captureLingerCallbacks.toMap()
        captureLingerCallbacks.clear()
        lingerRegistered.forEach { (call, cb) ->
            runCatching { call.unregisterCallback(cb) }
        }
        builtInNames.clear()
        calls.clear()
        callIds.values.forEach(EvenStevenApp.instance.callCoordinator::clearSelectPhoneAccountRequest) // #895
        callIds.clear()
        sccOwnership.clear() // ES-PEI23 RACE-FOLD: teardown clears the worker mirror too
        sccCaptureGenerations.clear()
        scamVerdicts.clear()
        scamCarries.clear()
        screened.clear()
        spamWarnings.clear()
        connectedElapsedStamps.clear()
        incomingCallFlags.clear()
        callDisconnectCauses.clear() // #833 svc-e R5: teardown clears capture entries.
        CustomRingbackManager.stop()
        // #844: no incoming call survives service teardown.
        incomingRing.sync()
        stopGlyphUnlessSipRings()
        cancelCellularNotification()
        syncQuietNotification(null)
        _snapshot.value = CellularCallsSnapshot()
    }

    private fun clearServiceState() = onServiceDestroyed()

    // ---------------------------------------------------------------- Actions

    fun answer(callId: String? = null) = dispatch(callId, CellularAction.ANSWER)

    fun decline(callId: String? = null) = dispatch(callId, CellularAction.DECLINE)

    fun hangup(callId: String? = null) = dispatch(callId, CellularAction.HANGUP)

    private fun dispatch(callId: String?, action: CellularAction) {
        // A quiet call has no glyph: what blinks now belongs to another call.
        var wasQuiet = false
        dispatchCellularAction(
            topLevelCalls(), callId, action, ::primaryCallObject, callIds::get,
            phaseOf = { mapPhase(it.stateCompat()) },
            stopGlyph = { if (!wasQuiet) glyphManager.stop() },
            stopRingback = { CustomRingbackManager.stop() },
        ) { target, operation ->
            wasQuiet = screened.isQuiet(target)
            // #844: answering/declining/hanging up a ringing call ends its ring now.
            val ringOwner = CELL_RING_OWNER_PREFIX + callIds[target]
            if (operation == CellularAction.ANSWER) incomingRing.answered(ringOwner) else incomingRing.declined(ringOwner)
            when (operation) {
                CellularAction.ANSWER -> target.answer(VideoProfile.STATE_AUDIO_ONLY)
                CellularAction.DECLINE -> {
                    if (wasQuiet) target.details?.let { onScreenedDeclined(it.creationTimeMillis) }
                    target.reject(false, null)
                }
                CellularAction.HANGUP -> target.disconnect()
            }
        }
    }

    fun toggleMute() {
        val next = !isMuted
        // Issue #29/#30: not optimistic. The displayed state (and the #177
        // session latch) move only when Telecom accepts the request; a
        // refused/unbound call keeps the last confirmed state, corrected
        // by the next CallAudioState callback. Failures are logged, never
        // swallowed into a false "muted" display.
        val result = runCatching {
            inCallService?.setMuted(next)
                ?: throw IllegalStateException("setMuted with no InCallService bound")
        }
        if (result.isSuccess) {
            isMuted = next
            // Latch any user toggle for the session (#177 residual D1/D2):
            // never cleared by unmuting, never dependent on the current
            // primary Call.
            userMuteToggledInSession = true
        } else {
            Log.w(TAG, "toggleMute refused: ${result.exceptionOrNull()?.message}")
        }
        refreshState()
    }

    fun toggleHold() {
        val target = primaryCallObject() ?: return
        // Issue #29/#30: capability is enforced here, not only by the UI
        // tile gate — a stale or direct caller can never hold a call whose
        // details do not offer hold. Refusals are logged, never swallowed.
        val canHold = target.details.can(Call.Details.CAPABILITY_HOLD) ||
            target.details.can(Call.Details.CAPABILITY_SUPPORT_HOLD)
        if (!canHold) {
            Log.w(TAG, "toggleHold refused: call does not offer hold capability")
            return
        }
        val result = runCatching {
            if (target.stateCompat() == Call.STATE_HOLDING) {
                target.unhold()
            } else {
                target.hold()
            }
        }
        if (result.isFailure) {
            Log.w(TAG, "toggleHold refused: ${result.exceptionOrNull()?.message}")
        }
    }

    fun swapCalls() {
        val topLevel = topLevelCalls()
        if (topLevel.size < 2) return
        val held = topLevel.firstOrNull { it.stateCompat() == Call.STATE_HOLDING }
        runCatching { held?.unhold() }
    }

    fun mergeConference() {
        val primary = primaryCallObject() ?: return
        var attempted = false
        val result = runCatching {
            val conf = primary.conferenceableCalls
            if (conf.isNotEmpty()) {
                attempted = true
                primary.conference(conf.first())
            } else if (primary.details.can(Call.Details.CAPABILITY_MERGE_CONFERENCE)) {
                attempted = true
                primary.mergeConference()
            }
        }
        if (result.isFailure || !attempted) onMergeRefused()
    }

    @Suppress("DEPRECATION")
    fun selectAudioRoute(route: AudioRoute) {
        val telecomRoute = routeCode(route)
        val result = runCatching { inCallService?.setAudioRoute(telecomRoute) }
        if (result.isFailure) {
            Log.w(TAG, "selectAudioRoute refused: ${result.exceptionOrNull()?.message}")
        }
    }

    /**
     * Issue #749: false at every refusal (logged digit-free below) and when
     * the tone player rejects the press — the coordinator propagates this
     * so the UI never presents a refused digit as entered.
     */
    fun sendDtmf(callId: String, digit: Char): Boolean {
        val target = primaryCallObject()
        if (target == null) {
            Log.w(TAG, "sendDtmf refused: no primary cellular call")
            return false
        }
        // Issue #29/#30: refusals are logged with their reason instead of
        // silently dropping the digit (the UI gates on ACTIVE/callId, so
        // this is defence in depth, and the log proves it when it fires).
        if (callIds[target] != callId) {
            Log.w(TAG, "sendDtmf refused: callId mismatch")
            return false
        }
        if (target.stateCompat() != Call.STATE_ACTIVE) {
            Log.w(TAG, "sendDtmf refused: call not active (state=${target.stateCompat()})")
            return false
        }
        return dtmf.send(target, digit)
    }

    // ---------------------------------------------------------------- Internal State

    private fun refreshState(removed: Call? = null) {
        // A quiet call answered on a watch or headset shows up now, and only now
        // must a SIP call make way for it (#827: at answer time, never at ring
        // time; ordinary answered calls are caught by the coordinator's
        // snapshot transition, the app's own answers by its answer dispatch).
        val answeredQuietly = calls.filter {
            it.stateCompat() in ANSWERED_STATES && screened.onAnswered(it)
        }
        if (answeredQuietly.isNotEmpty()) onCellularAnsweredWhileSipActive()

        // Telecom may report DISCONNECTED before onCallRemoved or skip that state.
        // Release callback and id first, or a later onCallRemoved would return
        // early and leak them (issue #66).
        val retired = calls.filter { it === removed || it.stateCompat() == Call.STATE_DISCONNECTED }
        for (call in retired) {
            val details = call.details
            if (details != null && screened.wasDeclined(call, details.disconnectCause?.code)) {
                onScreenedDeclined(details.creationTimeMillis)
            }
            contacts.forget(call)
            // #833 svc-e defensive capture: Telecom may retire a call without a
            // prior onStateChanged/onDetailsChanged DISCONNECTED callback (the
            // state can be skipped); snapshot before releaseCall unregisters.
            captureRetiredDisconnectCause(call, removed)
            // #833 svc-e R2 defer tracking-retire: release only when the cause
            // was really captured now or previously (latch entry), or terminal
            // removal. A DISCONNECTED call whose cause is still the ctor-default
            // dummy keeps tracking (calls/callbacks/callIds) so a later real
            // cause-fill callback still captures; seq13 becomes a no-op for
            // tracking and seq14 publishes with the deferred release below.
            if (callDisconnectCauses.containsKey(call) || call === removed) releaseCall(call)
        }
        if (retired.isNotEmpty() && calls.isEmpty()) resetAudioState()

        // #833 svc-e R2 display: exclude not-yet-captured DISCONNECTED calls so an
        // ENDED pending call (tracking deferred until real capture / bound) does
        // not appear as primary in snapshot/notification. topLevelCalls() itself
        // and action consumers stay untouched.
        val topLevel = topLevelCalls().filterNot {
            it.stateCompat() == Call.STATE_DISCONNECTED && !alreadyCaptured(it)
        }
        val primary = selectPrimaryCall(topLevel)
        val secondary = topLevel.firstOrNull { it !== primary }
        // A conference child can change identity while it has no displayed row.
        calls.forEach { if (it !== primary && it !== secondary) contacts.forget(it) }

        syncRingbackAndGlyph(primary)

        val primaryInfo = primary?.let { buildUnifiedInfo(it) }
        val secondaryInfo = secondary?.let { buildSecondaryInfo(it) }

        _snapshot.value = CellularCallsSnapshot(primary = primaryInfo, secondary = secondaryInfo)

        // #844: start/stop the per-account ring from the same state that drives
        // the incoming UI. Since EvenStevenInCallService declares
        // IN_CALL_SERVICE_RINGING every SIM policy is app-owned, so Telecom's
        // ringer is silenced here (as early as InCallService knows the call)
        // and the controller keeps retrying while the call rings.
        incomingRing.sync()

        if (primaryInfo != null) {
            postCellularNotification(primaryInfo)
        } else {
            cancelCellularNotification()
        }
        syncQuietNotification(
            screened.quietBeside(primary, topLevel) { it.stateCompat() == Call.STATE_RINGING }
        )
        // ES-PEI23 SIM-FOLD: arm the ringing SIM ScamCallCheck lookup only after
        // the snapshot publish above (and ring/notification ordering), so the
        // publish timestamp never waits on budget/identity work.
        // The optional lookup must never disturb the call.
        runCatching { armSimScamCheckLookup(primary) }
        if (retired.isNotEmpty()) onCallLogDirty()
    }

    // ES-PEI23 SIM-FOLD: fire-and-forget ScamCallCheck lookup for a ringing SIM
    // callId, armed ONLY after the incoming snapshot is published (refreshState
    // publishes _snapshot before this runs; the quiet-notification arm follows
    // its notification). Same class as the SIP RING-FOLD disposition, stated
    // explicitly for this SIM snapshot path: consent gate FIRST before any
    // LookupBudget build / identityOf; lookup OFF/unknown/unreadable builds no
    // budget, resolves no identityOf and waits zero; lookup ON captures the
    // caller identity on the capture executor off the Telecom callback thread
    // (the capture future is never joined on the callback/UI thread) with publish
    // already emitted, and the continuation gate discards when the call ended
    // or consent revoked during the async identity fetch (0 GET, no stale verdict).
    private fun armSimScamCheckLookup(call: Call?) {
        val call = call ?: return
        val id = callIds[call] ?: return
        val details = call.details ?: return
        if (mapPhase(call.stateCompat()) != CallPhase.INCOMING) return
        val sccNumber = details.handle?.schemeSpecificPart
        if (sccNumber.isNullOrBlank()) return
        val handle = details.accountHandle ?: return
        val simLine = handle.let(::simLineId)
        val simBinding = simRepository.inventory.value.bindings.firstOrNull { it.descriptor.id == simLine }
        // ES-PEI23 obs4 repair: consent keyed per line never physical slot
        // (subscription id, else the SIM handle id); a slot key would alias
        // whichever SIM sits in the slot across SIM swaps.
        val sccLineKey = RingAccountKeys.sim(
            subscriptionId = simBinding?.subscriptionId,
            slotIndex = null,
            handleId = simLine.handleId,
        )
        // consent-first gate BEFORE any budget build / identityOf
        val sccConsented = ScamCallCheckLineConsent.forLine(
            sccLineKey, settingsRepository.current.screeningConfig
        ) == LineLookupConsent.ENABLED
        val presentation = details.handlePresentation.toScreeningPresentation()
        val homeCountry = simBinding?.descriptor?.homeCountry
        val afterEmergencyCall = settingsRepository.isAfterEmergencyCall()
        val config = settingsRepository.current.screeningConfig
        // ES-PEI23 obs3: the subscribed spam lists that name this caller, so
        // the lookup skip class refuses spam-listed callers even under Warn
        // consent (block-list deny rides the config itself).
        val spamListRules = runCatching {
            spamListHits(sccNumber, homeCountry, homeCountry(context)).map { it.rule }
        }.getOrNull()
        // #958: require every SIM country to be readable for contact matching;
        // missing/unreadable SIM countries fail closed (no lookup).
        val simCountries = simLookupHomeCountries(context)
        val capturedHandleId = handle.id
        // ES-PEI23 RACE-FOLD PRIVACY RACE: the fetch-time stillRinging gate binds
        // the CURRENT identity line+digits live (any mismatch, e.g. a refine
        // handle A->B or changed digits while queued, means no GET) together
        // with still-incoming; consent/generation stay bound by the facade
        // recheck (live owner store) and the engine generation CAS.
        val stillRinging = {
            try {
                mapPhase(call.stateCompat()) == CallPhase.INCOMING
            } catch (t: Throwable) {
                false
            }
        }
        val memoKey = "$id|$sccNumber"
        scheduleSimScamCheckLookup(
            id = id,
            sccNumber = sccNumber,
            sccLineKey = sccLineKey,
            sccConsented = sccConsented && simBinding != null && homeCountry != null && spamListRules != null && simCountries != null,
            capturedHandleId = capturedHandleId,
            presentation = presentation,
            homeCountry = homeCountry,
            afterEmergencyCall = afterEmergencyCall,
            config = config,
            executor = sccCaptureExecutor,
            identityFutures = sccIdentityFutures,
            captureGenerations = sccCaptureGenerations,
            nextCaptureToken = { sccCaptureNextToken++ },
            memoKey = memoKey,
            resolveIdentity = { _ ->
                // #958: check contacts with every SIM country. Any match cancels
                // lookup; any unreadable/missing country fails closed (sends nothing).
                screeningIdentityAcrossSimCountries(context, sccNumber)
            },
            isStillRingingNow = {
                sccOwnership[call] == id && mapPhase(call.stateCompat()) == CallPhase.INCOMING
            },
            currentBinding = {
                currentSimLineBinding(call)?.let {
                    SimLineBindingSnapshot(it.handleId, it.digits, it.lineKey, it.presentation)
                }
            },
            consentStillForCurrentLine = { lineKey ->
                ScamCallCheckLineConsent.forLine(
                    lineKey, settingsRepository.current.screeningConfig
                ) == LineLookupConsent.ENABLED
            },
            stillRinging = stillRinging,
            currentSpamLists = {
                spamListHits(sccNumber, homeCountry, homeCountry(context)).map { it.rule }
            },
            spamLists = spamListRules.orEmpty(),
        )
    }

    // ES-PEI23 RACE-FOLD PRIVACY RACE helpers: the CURRENT line+number binding
    // of [call], re-resolved live at completion/fetch time (never the arm-time
    // capture). handleId/digits come from the call's current details; lineKey
    // resolves through the live SIM inventory exactly like the arm site, so a
    // refine handle A->B (or a digits change) while the capture was pending is
    // seen here. Any read failure fails closed (null => mismatch => discard).
    private data class SimLineBinding(
        val handleId: String?,
        val digits: String?,
        val lineKey: String?,
        val presentation: CallerPresentation,
    )

    private fun currentSimLineBinding(call: Call): SimLineBinding? = try {
        val details = call.details ?: return null
        val digits = details.handle?.schemeSpecificPart
        val accountHandle = details.accountHandle ?: return null
        val simLine = accountHandle.let(::simLineId)
        val simBinding = simRepository.inventory.value.bindings.firstOrNull { it.descriptor.id == simLine }
        // ES-PEI23 obs4 repair: consent line key per line never physical slot.
        val lineKey = RingAccountKeys.sim(
            subscriptionId = simBinding?.subscriptionId,
            slotIndex = null,
            handleId = simLine.handleId,
        )
        SimLineBinding(
            handleId = accountHandle.id,
            digits = digits,
            lineKey = lineKey,
            presentation = details.handlePresentation.toScreeningPresentation(),
        )
    } catch (t: Throwable) {
        null
    }

    /**
     * #844: the SIM calls as the ring decision needs them. Every ring policy,
     * the default one included, is app-owned (IN_CALL_SERVICE_RINGING is
     * declared), so the controller also keeps Telecom's own ringer quiet. That
     * goes for the calls screening hides too, so they are in this list.
     */
    private fun ringCalls(): List<RingCall> = calls.filter { it.parent == null }.mapNotNull { call ->
        val id = callIds[call] ?: return@mapNotNull null
        val state = call.stateCompat()
        RingCall(
            owner = CELL_RING_OWNER_PREFIX + id,
            transport = RingTransport.CELLULAR,
            accountKey = ringAccountKey(call.details?.accountHandle?.let(::simLineId)),
            lineLabel = simRepository.resolveLabelForHandle(call.details?.accountHandle),
            ringing = state == Call.STATE_RINGING,
            occupancy = when (state) {
                in ENGAGED_CALL_STATES -> LineOccupancy.ENGAGED
                Call.STATE_HOLDING -> LineOccupancy.PARKED
                else -> LineOccupancy.FREE
            },
            screenedSilent = silentRingingRequested(call) || screened.isQuiet(call),
            screeningTone = screened.note(call)?.action == CallAction.TONE.key,
            callerUri = call.details?.handle?.toString(),
            suppressedByDnd = suppressedByDnd(call),
        )
    }

    /**
     * Screening answered `setSilenceCall(true)`: Telecom shows the call but asks
     * whoever rings to stay quiet, and with IN_CALL_SERVICE_RINGING that is us.
     */
    private fun silentRingingRequested(call: Call): Boolean =
        call.details?.extras?.getBoolean(Call.EXTRA_SILENT_RINGING_REQUESTED) == true

    /** Telecom's Do Not Disturb verdict for [call], or null when it gave none. */
    private fun suppressedByDnd(call: Call): Boolean? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return null
        val extras = call.details?.extras ?: return null
        val key = Call.EXTRA_IS_SUPPRESSED_BY_DO_NOT_DISTURB
        return if (extras.containsKey(key)) extras.getBoolean(key) else null
    }

    /**
     * The key is the subscription id from the bound SIM line, falling back to
     * slot index / handle id when the subscription id is unavailable.
     *
     * Two guarantees against cross-line bleed (#844 audit):
     * 1. the binding is matched by descriptor id FIRST and by handle equality
     *    SECOND (a handle can be reassigned without changing its id, and the
     *    inventory may load after the call), so the ring-time key always
     *    equals the UI/persisted key when the line is identifiable;
     * 2. an unidentifiable call NEVER resolves to the shared `sim:unknown`
     *    key: [RingAccountKeys.sim] fallbacks collapse to it when every
     *    field is null, which would let one SIM's miss write settings under
     *    a key another SIM's miss reads. Here the fallback is the handle
     *    quadruple itself (distinct per line even unbindable); when even
     *    that is absent the caller must treat the decision as DEFAULT policy,
     *    never a repository lookup under `sim:unknown`.
     */
    private fun ringAccountKey(simId: CallLineId.Sim?): String =
        ringKeyForSimPure(
            simId = simId,
            bindings = simRepository.inventory.value.bindings.map { binding ->
                BindingProjection(
                    descriptorId = binding.descriptor.id,
                    handleId = binding.handle.id,
                    descriptorHandleId = binding.descriptor.id.handleId,
                    subscriptionId = binding.subscriptionId,
                    slotIndex = binding.descriptor.slotIndex,
                )
            },
        )

    /** #844: the platform asked to silence the ringer (volume-down/system UI). */
    fun onSilenceRingerRequested() =
        incomingRing.onPlatformSilenceRequested(RingSilenceEcho.Listener.IN_CALL_SERVICE)

    private fun syncRingbackAndGlyph(primary: Call?) {
        val state = primary?.stateCompat()
        if (state == Call.STATE_DIALING || state == Call.STATE_CONNECTING) {
            CustomRingbackManager.startIfEnabled(context, settingsRepository)
        } else {
            CustomRingbackManager.stop()
        }

        if (state == Call.STATE_ACTIVE) {
            glyphManager.onCallConnected(settingsRepository.isNothingGlyphEnabled())
        } else if (state != Call.STATE_RINGING || primary?.let(screened::isQuiet) == true) {
            // A quiet call can be what is left after a loud one gave up.
            stopGlyphUnlessSipRings()
        }
    }

    /** A hidden or ended SIM call must not stop the glyph of a ringing SIP call. */
    private fun stopGlyphUnlessSipRings() {
        if (!sipRings()) glyphManager.stop()
    }

    private fun topLevelCalls(): List<Call> = screened.visible(calls.filter { it.parent == null })

    private fun selectPrimaryCall(topLevel: List<Call>): Call? {
        // Priority: incoming ringing -> dialing/connecting -> active -> holding -> first
        val candidates = screened.foreground(topLevel)
        val index = selectPrimaryCallIndex(candidates.map { it.stateCompat() })
        return if (index < 0) null else candidates[index]
    }

    private fun primaryCallObject(): Call? = selectPrimaryCall(topLevelCalls())

    private fun simLineId(handle: PhoneAccountHandle) = CallLineId.Sim(
        packageName = handle.componentName.packageName,
        componentClassName = handle.componentName.className,
        handleId = handle.id,
        userId = userIdFromHandleString(handle.userHandle.toString())
    )

    private fun buildUnifiedInfo(call: Call): UnifiedCallInfo {
        val id = callIds[call] ?: "cell_unknown"
        val details = call.details
        val state = call.stateCompat()
        val isConf = details.hasProperty(Call.Details.PROPERTY_CONFERENCE)
        // Presentation gate (issue #29 D1): decide before any contact lookup.
        // No lookup runs without allowLookup, and any cached contact is
        // forgotten so an allowed->restricted transition cannot reuse it.
        // Gated inputs feed snapshot composition (#37 A1 / #25 A): the
        // composer re-enforces the gate and, when no shown identity value
        // remains, falls back to history_unknown instead of sim_badge.
        val presentation = presentationDecision(details)
        val number = if (presentation.showNumber) extractNumber(call) else ""
        val cached = if (presentation.allowLookup) {
            contactFor(call, number)
        } else {
            // Issue #29/#30: a no-lookup build forgets the cached contact
            // AND invalidates any in-flight generation for this call.
            lookupGuard.invalidate(id)
            contacts.forget(call)
            null
        }
        val callerDisplayName = if (presentation.showName) {
            details.callerDisplayName?.trim().orEmpty()
        } else {
            ""
        }
        val composed = CellularSnapshotComposer.compose(
            presentation = presentation,
            gatedNumber = number,
            contactName = if (presentation.showName) cached?.name else null,
            callerDisplayName = callerDisplayName,
            conferenceLabel = if (isConf) {
                context.resources.getQuantityString(R.plurals.conference_call, call.children.size.coerceAtLeast(2), call.children.size.coerceAtLeast(2))
            } else {
                null
            },
            simBadgeFallback = context.getString(R.string.sim_badge),
            historyUnknownFallback = noIdentityLabel(details),
            contactPhotoUri = cached?.photoUri,
            builtInName = if (CellularSnapshotComposer.shouldRunBuiltInLookup(presentation, cached?.name)) {
                builtInNameFor(call, number, details.accountHandle?.let(::simLineId))
            } else null,
        )

        val handle = details.accountHandle
        val lineId = handle?.let(::simLineId)
        val simLabel = simRepository.resolveLabelForHandle(handle)
        val isHd = details.hasProperty(Call.Details.PROPERTY_HIGH_DEF_AUDIO)
        val isWifi = details.hasProperty(Call.Details.PROPERTY_WIFI)
        val badge = when {
            isWifi && isHd -> "VoWiFi HD"
            isWifi -> "VoWiFi"
            isHd -> "HD"
            else -> ""
        }

        val phase = mapPhase(state)
        val canHold = details.can(Call.Details.CAPABILITY_HOLD) ||
            details.can(Call.Details.CAPABILITY_SUPPORT_HOLD)
        val canMerge = call.conferenceableCalls.isNotEmpty() ||
            details.can(Call.Details.CAPABILITY_MERGE_CONFERENCE)

        return UnifiedCallInfo(
            callId = id,
            transportType = CallTransportType.CELLULAR,
            lineId = lineId,
            lineLabel = simLabel,
            remoteNumber = composed.remoteNumber,
            remoteName = composed.displayName,
            nameSource = composed.nameSource,
            sentName = composed.sentName,
            // Photo is gated with the name (audit §8.3 assumption): the
            // composer keeps it only when the name may show and a lookup
            // was allowed to run; manager pre-gating above stays intact.
            contactPhotoUri = composed.contactPhotoUri,
            isIncoming = state == Call.STATE_RINGING ||
                details.callDirection == Call.Details.DIRECTION_INCOMING,
            phase = phase,
            connectedAtMs = details.connectTimeMillis,
            connectedElapsedMs = connectedElapsedStampFor(call),
            isMuted = isMuted,
            localHold = if (state == Call.STATE_HOLDING) LocalHoldState.HELD else LocalHoldState.IDLE,
            engineCanHold = canHold,
            canMerge = canMerge,
            isConference = isConf,
            conferenceCount = call.children.size,
            audioRoute = currentAudioRoute,
            availableRoutes = availableAudioRoutes,
            detailBadge = badge,
            spamListName = if (phase == CallPhase.INCOMING && presentation.allowLookup) {
                spamWarningFor(call, number)
            } else {
                spamWarnings.forget(call)
                null
            },
            callerNameAllowsName = presentation.showName,
            screening = screened.note(call),
            scamVerdict = scamVerdicts[id]?.takeIf { phase == CallPhase.INCOMING }
                ?.let { if (scamReapplyStill(call, id, presentation)) it else null }
        )
    }

    /**
     * #606 stamp-once: the monotonic connect stamp for [call]. Before connect
     * (ringing/dialing, connectTimeMillis == 0) there is no stamp, so a
     * ringing-time value can never lock in. Once connected the first build
     * mints the stamp and every rebuild carries it unchanged; a service rebind
     * after process death re-derives it from the surviving wall stamp so the
     * timer does not restart at ~0.
     */
    private fun connectedElapsedStampFor(call: Call): Long {
        val connectAtMs = call.details.connectTimeMillis
        if (connectAtMs <= 0L) return 0L
        val existing = connectedElapsedStamps[call]
        if (existing != null) return existing
        val wallSinceConnect = (System.currentTimeMillis() - connectAtMs).coerceAtLeast(0L)
        val stamp = SystemClock.elapsedRealtime() - wallSinceConnect
        connectedElapsedStamps[call] = stamp
        return stamp
    }

    private fun buildSecondaryInfo(call: Call): SecondaryCallInfo {
        val id = callIds[call] ?: "cell_secondary"
        // Same presentation gate as the primary info (issue #29 D1/D3):
        // decided before any contact lookup; cached contact forgotten when
        // lookup is not allowed.
        val presentation = presentationDecision(call.details)
        val number = if (presentation.showNumber) extractNumber(call) else ""
        val cached = if (presentation.allowLookup) {
            contactFor(call, number)
        } else {
            // Issue #29/#30: same as the primary build — forget the cached
            // contact and invalidate any in-flight generation for this call.
            lookupGuard.invalidate(id)
            contacts.forget(call)
            null
        }
        val isConf = call.details.hasProperty(Call.Details.PROPERTY_CONFERENCE)
        val callerDisplayName = if (presentation.showName) {
            call.details.callerDisplayName.orEmpty()
        } else {
            ""
        }
        val composed = CellularSnapshotComposer.compose(
            presentation = presentation,
            gatedNumber = number,
            contactName = if (presentation.showName) cached?.name else null,
            callerDisplayName = callerDisplayName,
            conferenceLabel = if (isConf) {
                context.resources.getQuantityString(R.plurals.conference_call, call.children.size.coerceAtLeast(2), call.children.size.coerceAtLeast(2))
            } else {
                null
            },
            simBadgeFallback = context.getString(R.string.sim_badge),
            historyUnknownFallback = noIdentityLabel(call.details),
            contactPhotoUri = cached?.photoUri,
            builtInName = if (CellularSnapshotComposer.shouldRunBuiltInLookup(presentation, cached?.name)) {
                builtInNameFor(call, number, call.details.accountHandle?.let(::simLineId))
            } else null,
        )
        return SecondaryCallInfo(
            callId = id,
            transportType = CallTransportType.CELLULAR,
            remoteName = composed.displayName,
            nameSource = composed.nameSource,
            sentName = composed.sentName,
            remoteNumber = composed.remoteNumber,
            phase = mapPhase(call.stateCompat()),
            lineLabel = simRepository.resolveLabelForHandle(call.details.accountHandle),
            callerNameAllowsName = presentation.showName
        )
    }

    private fun extractNumber(call: Call): String {
        val uri = call.details?.handle ?: return ""
        return Uri.decode(uri.schemeSpecificPart.orEmpty())
    }

    /**
     * Single presentation-decision site (issue #29/#30): every identity
     * build and lookup start/gate re-derives the decision from the call's
     * current Telecom details through [mapTelecomPresentation] here, so no
     * site can drift onto a stale or partial mapping.
     */
    private fun presentationDecision(details: Call.Details): CallerPresentationDecision =
        presentationDecision(details.handlePresentation, details.callerDisplayNamePresentation)

    /**
     * Localized no-identity label for this call's presentations (issue
     * #29 AC2): the number presentation's own label (private/payphone/
     * unavailable) when it hides identity, else the name presentation's,
     * else the generic unknown label. Distinct from the plain
     * history_unknown collapse the snapshot composer used before #483's
     * localized strings existed; the notification title flows from the
     * composed name, so it inherits the same label.
     */
    private fun noIdentityLabel(details: Call.Details): String {
        val winning =
            noIdentityLabelPresentation(details.handlePresentation, details.callerDisplayNamePresentation)
        val label = winning?.labelKey?.let { callerPresentationLabelRes(it) }
        return label?.let { context.getString(it) }
            ?: context.getString(R.string.history_unknown)
    }

    private fun isOutgoingEmergencyCall(call: Call): Boolean {
        val details = call.details ?: return false
        if (details.callDirection == Call.Details.DIRECTION_INCOMING) return false
        if (call.state == Call.STATE_RINGING) return false
        return details.handle?.schemeSpecificPart?.let(emergencyDetector::isEmergencyNumber) == true
    }

    private fun canReadContacts() = RoleConsentStore.canReadContacts(context)

    /**
     * Starts a lookup through the existing CallContacts/lookupContact path when
     * the presentation gate allows identity and a number is present. Reuses the
     * existing provider lookup entry point only; no new provider access.
     */
    private fun maybeStartIdentityLookup(call: Call) {
        val callKey = callIds[call] ?: return
        val presentation = presentationDecision(call.details)
        if (!presentation.allowLookup) {
            // Permission/presentation loss or restriction: forget cached
            // identity and invalidate any in-flight lookup for this call.
            lookupGuard.invalidate(callKey)
            contacts.forget(call)
            return
        }
        val number = extractNumber(call)
        if (number.isBlank()) {
            lookupGuard.invalidate(callKey)
            contacts.forget(call)
            return
        }
        contactFor(call, number)
    }

    private fun contactFor(call: Call, number: String): ResolvedContact? {
        val callKey = callIds[call]
        if (!canReadContacts()) {
            // Permission loss: discard in-flight results and cached numbers.
            lookupGuard.invalidateAll()
            contacts.clear()
            return null
        }
        return contacts.resolve(call, number) { complete ->
            // Capture the generation token at lookup start (main/callback thread).
            val token = if (callKey != null) lookupGuard.begin(callKey, number) else -1L
            lookupScope.launch {
                // Null completes the request as authoritative not-found; the
                // display merge then falls back to CNAP/number, and the
                // contacts observer invalidates the cache for recovery.
                val region = simRepository.inventory.value.bindings
                    .singleOrNull { it.handle == call.details.accountHandle }?.descriptor?.homeCountry
                val resolved = lookupContact(number, region)
                mainHandler.post {
                    // Single grep-auditable apply gate: only apply when the
                    // token is still current, permission still granted, the
                    // presentation policy still allows a lookup, and the call
                    // still carries the same number. The lookup allowance is
                    // re-decided from the call's current details BEFORE the
                    // number comparison, so a completion landing after an
                    // allowed->restricted transition is discarded even for
                    // the same number. This discards stale results after
                    // number replacement, restriction, disconnect/end,
                    // permission loss, or service teardown.
                    val allowsLookup = presentationDecision(call.details).allowLookup
                    val currentNumber = extractNumber(call)
                    if (callKey != null &&
                        shouldApplyLookupResult(
                            isCurrent = lookupGuard.isCurrent(callKey, number, token),
                            hasPermission = canReadContacts(),
                            allowsLookup = allowsLookup,
                            currentNumber = currentNumber,
                            queriedNumber = number,
                        ) &&
                        complete(resolved)
                    ) {
                        refreshState()
                    }
                }
            }
        }
    }

    /** Null until the background check has found a warning, which then refreshes the screen. */
    private fun spamWarningFor(call: Call, number: String): String? =
        spamWarnings.resolve(call, number) { complete ->
            lookupScope.launch {
                // The call may have started the app, before the saved lists were read.
                EvenStevenApp.instance.spamLists.awaitLoaded(SPAM_LIST_WAIT_MS)
                val list = runCatching {
                    val region = simRepository.inventory.value.bindings
                        .singleOrNull { it.handle == call.details.accountHandle }?.descriptor?.homeCountry
                    spamWarning(context, number, linesOf(call), region)
                }.getOrNull()
                mainHandler.post { if (complete(list) && list != null) refreshState() }
            }
        }

    private fun lookupContact(phoneNumber: String, homeCountry: String?): ResolvedContact? {
        if (!canReadContacts()) return null
        return findContact(context, phoneNumber, homeCountry).getOrNull()
            ?.takeIf { it.name.isNotBlank() || it.photoUri != null }
    }

    /** Built-in lookup runs on IO; completion follows the existing callback-thread cache pattern. */
    private fun builtInNameFor(call: Call, number: String, lineId: CallLineId?): String? =
        builtInNames.resolve(call, number, key = lineId) { complete ->
            lookupScope.launch {
                val name = BuiltInNumberNames(context).nameFor(number, lineId)
                mainHandler.post { if (complete(name)) refreshState() }
            }
        }

    private fun launchInCallScreenIfNeeded(isIncoming: Boolean) {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val isScreenOff = pm?.isInteractive == false
        val isLocked = km?.isDeviceLocked == true
        val canFsi = canUseFullScreenIntentCompat(context)

        // The predicate governs the incoming (FSI-equivalent) presentation
        // only. Non-incoming calls keep launching as before: this is the
        // sole path to the in-call UI for outgoing/active added calls.
        val shouldLaunch = !isIncoming ||
            shouldLaunchDirectActivity(isIncoming, canFsi, isLocked, isScreenOff)
        if (!shouldLaunch) {
            Log.i(
                TAG,
                "fgs_launch_suppressed reason=${fsiLaunchSuppressionReason(isLocked, isScreenOff)} canFsi=$canFsi"
            )
            return
        }
        runCatching {
            context.startActivity(
                Intent(context, InCallActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
            )
        }
    }

    internal fun ensureNotificationChannels() {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_CELL_INCOMING,
                context.getString(R.string.channel_incoming_calls),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                // Android Telecom plays the system SIM ringtone; silence channel sound to avoid double ring
                setSound(null, null)
                enableVibration(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_CELL_ONGOING,
                context.getString(R.string.channel_ongoing_calls),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                setSound(null, null)
                enableVibration(false)
            }
        )
    }

    private fun syncQuietNotification(call: Call?) {
        val info = call?.let { buildUnifiedInfo(it) }
        if (info != null) {
            postCellularNotification(info, QUIET_NOTIFICATION_ID)
        } else if (quietNotified != null) {
            (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .cancel(QUIET_NOTIFICATION_ID)
        }
        quietNotified = info
    }

    internal fun postCellularNotification(
        info: UnifiedCallInfo,
        notificationId: Int = CELLULAR_NOTIFICATION_ID,
        update: Boolean = false,
    ) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val canFsi = canUseFullScreenIntentCompat(context)
        val isKeyguardLocked =
            (context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isKeyguardLocked == true
        val fullScreen = !info.ringsQuietly &&
            incomingPresentation(canFsi, isKeyguardLocked) == IncomingPresentation.FULL_SCREEN

        val openIntent = PendingIntent.getActivity(
            context,
            20,
            Intent(context, InCallActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val isIncoming = info.phase == CallPhase.INCOMING
        // A banner raised again while the display is off or locked would fire the
        // full-screen intent and reopen the screen the user just left: stay quiet.
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val keepQuiet = quietIncoming && (isKeyguardLocked || pm?.isInteractive == false)
        val headsUp = !keepQuiet && !info.ringsQuietly &&
            useHeadsUpCallChannel(isIncoming, IncomingCallUiVisibility.visible.value)
        // A late lookup edits the existing notice in place. Only a visibility
        // change may cancel and move it between the shade and heads-up channels.
        val channelId = when {
            update -> postedChannelId ?: return
            headsUp -> CHANNEL_CELL_INCOMING
            else -> CHANNEL_CELL_ONGOING
        }
        if (!update && notificationId == CELLULAR_NOTIFICATION_ID) {
            // A silenced call must not keep the next, ordinary call quiet.
            quietIncoming = isIncoming && !headsUp && !info.ringsQuietly
            // #967: a banner already on screen only goes away when the notification
            // is removed, so cancel before moving it to another channel.
            if (postedChannelId != null && postedChannelId != channelId) nm.cancel(CELLULAR_NOTIFICATION_ID)
            postedChannelId = channelId
        }

        val declineOrHangupIntent = PendingIntent.getBroadcast(
            context,
            21,
            Intent(context, CallActionReceiver::class.java).apply {
                action = if (isIncoming) CallActionReceiver.ACTION_DECLINE else CallActionReceiver.ACTION_HANGUP
                data = Uri.parse(cellularActionUri(info.callId))
                putExtra(CallActionReceiver.EXTRA_CALL_ID, info.callId)
                putExtra(CallActionReceiver.EXTRA_TRANSPORT, CallTransportType.CELLULAR.name)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val answerIntent = PendingIntent.getActivity(
            context,
            22,
            Intent(context, InCallActivity::class.java).apply {
                action = CallActionReceiver.ACTION_ANSWER
                data = Uri.parse(cellularActionUri(info.callId))
                putExtra(CallActionReceiver.EXTRA_CALL_ID, info.callId)
                putExtra(CallActionReceiver.EXTRA_TRANSPORT, CallTransportType.CELLULAR.name)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // Issue #29/#30: one pure title/body seam for both builders, over
        // the already-gated snapshot values. No shown number -> no
        // bullet/number in the body; no identity at all -> Unknown title.
        val peer = CallPeers.cached(info, context)
        val identity = cellularNotificationIdentity(
            remoteName = peer.title.orEmpty(),
            remoteNumber = info.remoteNumber,
            lineLabel = info.lineLabel,
            unknownLabel = context.getString(R.string.history_unknown),
        )
        val body = withScreeningNotice(
            context.incomingSpamText(info),
            withScreeningNotice(
                context.screeningNotice(info),
                withScreeningNotice(context.callerDetails(peer), identity.body)
            )
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val caller = Person.Builder()
                .setName(identity.title)
                .setIcon(Icon.createWithResource(context, R.drawable.ic_launcher_foreground))
                .setImportant(true)
                .build()
            val builder = Notification.Builder(context, channelId)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(identity.title)
                .setContentText(body)
                .setOnlyAlertOnce(update)
                .setContentIntent(openIntent)
                .setCategory(Notification.CATEGORY_CALL)
                .setOngoing(true)
                .setOnlyAlertOnce(update)

            if (isIncoming) {
                builder.setStyle(
                    Notification.CallStyle.forIncomingCall(caller, declineOrHangupIntent, answerIntent)
                )
                if (fullScreen) builder.setFullScreenIntent(openIntent, true)
            } else {
                builder.setStyle(Notification.CallStyle.forOngoingCall(caller, declineOrHangupIntent))
                if (info.connectedAtMs > 0L) {
                    builder.setWhen(info.connectedAtMs)
                    builder.setUsesChronometer(true)
                }
            }
            // Lockscreen defense-in-depth (issue #29 D2): the public version
            // carries no number/name; actions/contentIntent stay on the
            // main notification only.
            val publicVersion = Notification.Builder(context, channelId)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(context.getString(R.string.history_unknown))
                .build()
            builder.setPublicVersion(publicVersion)
            val posted = runCatching { nm.notify(notificationId, builder.build()) }.isSuccess
            if (posted) return
        }

        // Fallback if API < 31 or Android 14+ rejects non-FGS CallStyle
        val fallbackBuilder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(identity.title)
            .setContentText(body)
            .setOnlyAlertOnce(update)
            .setContentIntent(openIntent)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setOngoing(true)
            .setOnlyAlertOnce(update)
        if (isIncoming) {
            fallbackBuilder.setPriority(NotificationCompat.PRIORITY_MAX)
            if (fullScreen) fallbackBuilder.setFullScreenIntent(openIntent, true)
            fallbackBuilder.addAction(0, context.getString(R.string.notif_answer), answerIntent)
            fallbackBuilder.addAction(0, context.getString(R.string.notif_decline), declineOrHangupIntent)
        } else {
            fallbackBuilder.addAction(0, context.getString(R.string.notif_hangup), declineOrHangupIntent)
            if (info.connectedAtMs > 0L) {
                fallbackBuilder.setWhen(info.connectedAtMs)
                fallbackBuilder.setUsesChronometer(true)
            }
        }
        // Lockscreen defense-in-depth (issue #29 D2): generic public version,
        // no number/name and no actions; main builder keeps its actions.
        val publicFallbackVersion = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(context.getString(R.string.history_unknown))
            .build()
        fallbackBuilder.setPublicVersion(publicFallbackVersion)
        runCatching { nm.notify(notificationId, fallbackBuilder.build()) }
    }

    /**
     * ES-PEI23: ScamCallCheck verdict for a ringing cellular callId. Stores the
     * call-scoped verdict and rebuilds the snapshot so the incoming screen
     * refreshes; discards when the callId is not the ringing primary (wrong
     * call, answered, ended or late).
     */
    internal fun applyScamVerdict(
        callId: String,
        verdict: ScamCallCheckVerdict,
        carry: ScamCallCheckCarry
    ): Boolean {
        val primary = _snapshot.value.primary
        if (primary?.callId != callId || primary.phase != CallPhase.INCOMING) return false
        if (primary.remoteNumber.isBlank() || liveScamPresentation(callId, carry)?.allowLookup != true) return false
        scamVerdicts[callId] = verdict
        scamCarries[callId] = carry
        // Publish only this call's verdict: no full refreshState (that would
        // re-arm ring/glyph and log paths); the next Telecom sync re-applies
        // the call-scoped verdict from the map while it still rings.
        val updated = primary.copy(scamVerdict = verdict)
        _snapshot.value = _snapshot.value.copy(primary = updated)
        postCellularNotification(updated, update = true)
        return true
    }

    /** A valid lookup token and unchanged digits do not imply permission to disclose the number. */
    private fun liveScamPresentation(id: String, carry: ScamCallCheckCarry): CallerPresentationDecision? {
        val call = primaryCallObject() ?: return null
        if (callIds[call] != id || mapPhase(call.stateCompat()) != CallPhase.INCOMING) return null
        if (!scamBindingStill(call, id, carry)) return null
        return presentationDecision(call.details)
    }

    internal fun spamPagePresentation(info: UnifiedCallInfo): CallerPresentationDecision? {
        val carry = scamCarries[info.callId] ?: return null
        if (scamVerdicts[info.callId] != info.scamVerdict) return null
        return liveScamPresentation(info.callId, carry)
    }

    private fun scamBindingStill(call: Call, id: String, carry: ScamCallCheckCarry): Boolean {
        val binding = currentSimLineBinding(call) ?: return false
        return ScamCallCheckLookups.reapplyVerdictStill(id, carry, binding.lineKey, binding.digits)
    }

    /**
     * ES-PEI23 REVOCATION-FOLD snapshot re-apply recheck: the stored verdict
     * resurfaces on this rebuild only while it still binds this call instance
     * live - consent ENABLED fail-closed, lifetime token current, resolved line
     * and consent line still the gate's, digits still this caller's canonical
     * digits. Revoked/unclear consent, a superseding re-arm or a refined
     * line/digits clears the verdict for this call instance: zero resurface,
     * display state cleared, a re-enabled line never re-shows it.
     */
    private fun scamReapplyStill(call: Call, id: String, presentation: CallerPresentationDecision): Boolean {
        val carry = scamCarries[id]
        val still = presentation.allowLookup && carry != null && scamBindingStill(call, id, carry)
        if (!still) {
            scamVerdicts.remove(id)
            scamCarries.remove(id)
        }
        return still
    }

    private fun cancelCellularNotification() {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(CELLULAR_NOTIFICATION_ID)
        postedChannelId = null
        quietIncoming = false
    }

    /**
     * #967: move a ringing call's notification between channels when the call
     * screen appears or goes away.
     */
    private fun onCallScreenVisibility(@Suppress("UNUSED_PARAMETER") visible: Boolean) {
        val info = _snapshot.value.primary ?: return
        if (info.phase != CallPhase.INCOMING) return
        postCellularNotification(info)
    }

    /**
     * Enum-only transition log, throttled to actual changes: route class, mute
     * flag and supported route classes. Never raw route/mask ints or call
     * identities.
     */
    @Suppress("DEPRECATION")
    private fun logAudioStateTransition(audioState: CallAudioState) {
        val state = audioStateOf(audioState.route, audioState.isMuted, audioState.supportedRouteMask)
        if (state == lastLoggedAudioState) return
        lastLoggedAudioState = state
        Log.w(
            TAG,
            "audioState: route=${state.route} muted=${state.muted} " +
                "supported=${state.supported.joinToString(",").ifEmpty { "none" }}"
        )
    }

    /**
     * Observation-only successor to the #166 assert-repair: the policy still
     * classifies a candidate transient-mute/unknown-route state on ACTIVE
     * calls, but nothing is repaired anymore. The diagnosis behind #166 was
     * not confirmed (the S25 silence was the system-wide silent setting,
     * which neither mic-unmute nor an earpiece assert can fix), and the fixed
     * build was never device-proven, so the app must not override call audio
     * state on speculation. User mute toggles and explicit routes were
     * already guarded by the policy; this keeps only the one-shot enum-only
     * log so a future reproduced case is observable. Future no-audio
     * diagnoses start with ringer/DND/stream volumes (see
     * goals/handset-lanes/no-audio-first-steps.md).
     */
    @Suppress("DEPRECATION")
    private fun logAudioAssertCandidate(audioState: CallAudioState) {
        val call = primaryCallObject() ?: return
        if (call.stateCompat() != Call.STATE_ACTIVE) return

        val route = routeClass(audioState.route)
        val decision = CellularAudioAssertPolicy.decide(
            route = route,
            isMuted = audioState.isMuted,
            bluetoothSupported =
                (audioState.supportedRouteMask and CallAudioState.ROUTE_BLUETOOTH) != 0,
            userMuteToggled = userMuteToggledInSession,
            alreadyRepaired = audioAssertedCalls.contains(call)
        )
        if (!decision.needsRepair) return

        // Consume the one-shot observation only for a real candidate.
        audioAssertedCalls.add(call)
        Log.w(
            TAG,
            "audio assert candidate: clearMute=${decision.clearMute} " +
                "resetRoute=${decision.resetRouteToEarpiece} route=$route muted=${audioState.isMuted}"
        )
    }



    private fun Call.stateCompat(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            details.state
        } else {
            @Suppress("DEPRECATION")
            state
        }
    }

    companion object {
    /**
     * Pure ring-key resolution (#844 audit Gap 1): descriptor-id match first,
     * handle-equality second pass (a handle can be reassigned without changing
     * its id; the inventory may load after the call), never the shared
     * `sim:unknown` collapse for an identifiable line.
     *
     * [bindings] is projected to (descriptorId, handleId, subscriptionId,
     * slotIndex) so the pure function carries no Android types.
     */
        fun ringKeyForSimPure(
            simId: CallLineId.Sim?,
            bindings: List<BindingProjection>,
        ): String {
            val binding = simId?.let { id ->
                bindings.firstOrNull { it.descriptorId == id }
                    ?: bindings.firstOrNull { it.handleId == id.handleId }
            }
            if (binding != null) {
                return RingAccountKeys.sim(
                    subscriptionId = binding.subscriptionId,
                    slotIndex = binding.slotIndex,
                    handleId = binding.descriptorHandleId,
                )
            }
            // Unbindable but identifiable line: keep it per-line distinct instead of
            // collapsing every unbindable SIM onto one shared key.
            simId?.handleId?.takeIf { it.isNotBlank() }?.let { handleId ->
                return RingAccountKeys.sim(
                    subscriptionId = null,
                    slotIndex = null,
                    handleId = handleId,
                )
            }
            // Truly unidentifiable: the caller must fail to DEFAULT policy.
            return RingAccountKeys.SIM_UNKNOWN_REFUSED
        }

        private val ANSWERED_STATES = setOf(Call.STATE_ACTIVE, Call.STATE_HOLDING)
        private const val TAG = "CellularCallManager"
        private const val CHANNEL_CELL_INCOMING = "cellular_incoming_call"
        private const val CHANNEL_CELL_ONGOING = "cellular_ongoing_call"
        private const val CELLULAR_NOTIFICATION_ID = 2001
        private const val QUIET_NOTIFICATION_ID = 2003
        private const val CONTACTS_CHANGE_COALESCE_MS = 180L
        private const val SPAM_LIST_WAIT_MS = 10_000L
        /** States of another call that turn an incoming ring into a call-waiting tone. */
        private val ENGAGED_CALL_STATES =
            setOf(Call.STATE_ACTIVE, Call.STATE_DIALING, Call.STATE_CONNECTING)

        /** #844: owner-token prefix for the SIM incoming ring. */
        private const val CELL_RING_OWNER_PREFIX = "cell:"

        // #833 svc-e R4 bound window: seconds-scale, comfortably above the observed
        // ~2ms Telecom cause-fill lag; cancelled on release/teardown before expiry.
        private const val FINAL_CAPTURE_DELAY_MS = 3000L
        // #833 svc-e toString fallback tier: public DisconnectCause.toString()
        // "TelephonyCause: <t>/<p> ImsReasonInfo: ..." (codes only).
        private val TOSTRING_CAUSES = Regex("""TelephonyCause:\s*(-?\d+)/([^\s]+)\s+ImsReasonInfo:""")
    }
}

/**
 * ES958-RING test seam: SIM scam-capture scheduling core.
 *
 * Mirrors the SIP [armSipScamCheckLookup] seam: production [CellularCallManager.armSimScamCheckLookup]
 * computes the live call/binding inputs and delegates here; deterministic JVM tests call this directly
 * with a latch-gated [executor] to prove the arm returns before the scam lookup budget/capture runs and
 * that a failed capture/lookup is fail-open (no suppression, no throw). Production behavior unchanged.
 *
 * The [resolveIdentity] closure runs on [executor] (same as production) and must perform only the
 * contacts/identity lookup (LookupBudget wrapping is applied here, matching the production arm).
 */
internal fun scheduleSimScamCheckLookup(
    id: String,
    sccNumber: String,
    sccLineKey: String?,
    sccConsented: Boolean,
    capturedHandleId: String?,
    presentation: org.evensteven.phone.screening.CallerPresentation,
    homeCountry: String?,
    afterEmergencyCall: Boolean,
    config: org.evensteven.phone.screening.ScreeningConfig,
    executor: java.util.concurrent.ExecutorService,
    identityFutures: java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<org.evensteven.phone.screening.CallerIdentity>>,
    captureGenerations: java.util.concurrent.ConcurrentHashMap<String, Pair<String, Long>>,
    nextCaptureToken: () -> Long,
    memoKey: String,
    resolveIdentity: (String?) -> org.evensteven.phone.screening.CallerIdentity,
    isStillRingingNow: () -> Boolean,
    currentBinding: () -> SimLineBindingSnapshot?,
    consentStillForCurrentLine: (String?) -> Boolean,
    stillRinging: () -> Boolean,
    /** ES-PEI23 obs3: subscribed spam-list rules naming this caller. */
    spamLists: List<org.evensteven.phone.screening.CallRule> = emptyList(),
    currentSpamLists: () -> List<org.evensteven.phone.screening.CallRule> = { spamLists },
) {
    if (sccConsented) {
        val future = identityFutures.computeIfAbsent(memoKey) { _ ->
            // A re-arm that starts a NEW capture bumps this callId's capture
            // generation: any older capture for the same callId is superseded
            // (old capture discarded, zero transmission).
            captureGenerations[id] = sccNumber to nextCaptureToken()
            java.util.concurrent.CompletableFuture.supplyAsync(
                {
                    org.evensteven.phone.screening.LookupBudget().within(
                        org.evensteven.phone.screening.CallerIdentity.LookupError
                    ) {
                        resolveIdentity(homeCountry)
                    }
                },
                executor,
            )
        }
        val captureToken = captureGenerations[id]?.second ?: -1L
        future.whenCompleteAsync(
            { identity: org.evensteven.phone.screening.CallerIdentity?, err: Throwable? ->
                if (err != null) {
                    identityFutures.remove(memoKey)
                    return@whenCompleteAsync
                }
                // ended/revoked during the async identity fetch: gate discards
                // (0 GET, no stale verdict) before any start.
                val stillRingingNow = try {
                    isStillRingingNow()
                } catch (t: Throwable) {
                    false
                }
                val current = runCatching { currentBinding() }.getOrNull()
                val bindingStill = current != null &&
                    current.handleId == capturedHandleId &&
                    current.digits == sccNumber &&
                    current.lineKey == sccLineKey
                val consentStill = current != null && consentStillForCurrentLine(current.lineKey)
                val generationStill = captureGenerations[id]?.let { pair ->
                    pair.first == sccNumber && pair.second == captureToken
                } ?: false
                if (!stillRingingNow || !bindingStill || !consentStill || !generationStill) {
                    // refinement / ended / revoked supersede the old capture:
                    // discard before any start (0 GET, no stale verdict, zero
                    // transmission). The memo entry dies with changed digits
                    // or the call; a same-digits shared capture stays memoized.
                    if (!stillRingingNow || current == null || current.digits != sccNumber ||
                        (bindingStill && !consentStill)
                    ) {
                        identityFutures.remove(memoKey)
                    }
                    return@whenCompleteAsync
                }
                val resolved = identity ?: org.evensteven.phone.screening.CallerIdentity.LookupError
                val sccCaller = ScamCallCheckCaller(
                    number = sccNumber,
                    presentation = presentation,
                    identity = resolved,
                    homeCountry = homeCountry,
                    afterEmergencyCall = afterEmergencyCall,
                    spamLists = spamLists,
                )
                runCatching {
                    ScamCallCheckLookups.start(
                        id,
                        sccCaller,
                        config,
                        lineKey = sccLineKey,
                        stillRinging = {
                            runCatching {
                                val current = currentBinding()
                                current != null &&
                                    current.handleId == capturedHandleId &&
                                    current.digits == sccNumber &&
                                    current.lineKey == sccLineKey &&
                                    current.presentation == CallerPresentation.ALLOWED &&
                                    currentSpamLists().isEmpty() && stillRinging()
                            }.getOrDefault(false)
                        },
                        token = captureToken,
                        resolveIdentity = { resolveIdentity(homeCountry) },
                    )
                }
            },
            executor,
        )
    } else {
        // lookup OFF/unknown/unreadable: fail-closed dummy caller, no budget
        // build, no identityOf, zero wait; start() re-gates consent and keeps
        // the refinement-cancel + endCall cleanup (single gate site inside start).
        val dummy = ScamCallCheckCaller(
            number = sccNumber,
            identity = org.evensteven.phone.screening.CallerIdentity.ContactsUnavailable,
        )
        runCatching {
            ScamCallCheckLookups.start(
                id,
                dummy,
                config,
                lineKey = sccLineKey,
                stillRinging = stillRinging,
            )
        }
    }
}

/** Snapshot of the current SIM line binding for the SIM scam-capture gate. */
internal data class SimLineBindingSnapshot(
    val handleId: String?,
    val digits: String?,
    val lineKey: String?,
    val presentation: CallerPresentation,
)

internal fun isPhoneAccountSelectionHandoffState(state: Int): Boolean =
    state == Call.STATE_CONNECTING ||
        state == Call.STATE_DIALING ||
        state == Call.STATE_ACTIVE ||
        state == Call.STATE_HOLDING
