package org.evensteven.phone.service

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.telecom.DisconnectCause
import android.telecom.TelecomManager
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.evensteven.phone.R
import org.evensteven.phone.data.SettingsRepository
import org.evensteven.phone.data.SimInventory
import org.evensteven.phone.data.SimRepository
import org.evensteven.phone.data.SipAccountRepository
import org.evensteven.phone.data.UnifiedCallLogRepository
import org.evensteven.phone.messaging.VoipMessageRepository
import org.evensteven.phone.messaging.VoipMessageSendResult
import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.AudioCodecInfo
import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport
import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipCallStatsSnapshot
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.model.UnifiedCallState
import org.evensteven.phone.model.resolveLegacy
import org.evensteven.phone.routing.AndroidEmergencyDetector
import org.evensteven.phone.routing.CallRouter
import org.evensteven.phone.routing.ListTapDecision
import org.evensteven.phone.routing.RouteDecision
import org.evensteven.phone.routing.RouteError
import org.evensteven.phone.routing.RouteResult
import org.evensteven.phone.routing.TapSource
import org.evensteven.phone.sip.EngineSelection
import org.evensteven.phone.sip.Selection
import org.evensteven.phone.sip.SipEngine
import org.evensteven.phone.sip.SipEngineKind
import org.evensteven.phone.sip.VoipEngineListener
import org.evensteven.phone.telecom.CellularCallManager
import org.evensteven.phone.telecom.SipTelecomHelper
import org.evensteven.phone.telecom.VoipConnection
import org.evensteven.phone.ui.incall.InCallActivity
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale

sealed class CallPlacementResult {
    data object Placed : CallPlacementResult()
    data class Blocked(val message: String) : CallPlacementResult()
}

/**
 * Central coordinator uniting Cellular (GSM/VoLTE/VoWiFi/CDMA via InCallService)
 * and SIP (SipEngine + Self-Managed ConnectionService) behind strict fail-closed routing.
 */
class UnifiedCallCoordinator(
    private val context: Context,
    private val simRepository: SimRepository,
    private val sipAccountRepository: SipAccountRepository,
    private val settingsRepository: SettingsRepository,
    private val callLogRepository: UnifiedCallLogRepository,
    val glyphManager: NothingGlyphManager,
    private val voipMessageRepository: VoipMessageRepository? = null,
    private val createSipEngine: (VoipEngineListener) -> SipEngine
) : VoipEngineListener {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val telecomManager = appContext.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
    val emergencyDetector = AndroidEmergencyDetector(appContext)
    val sipTelecomHelper = SipTelecomHelper(appContext)

    val cellularCallManager = CellularCallManager(
        context = appContext,
        simRepository = simRepository,
        settingsRepository = settingsRepository,
        glyphManager = glyphManager,
        onCallLogDirty = { callLogRepository.refreshAll() },
        onCellularIncomingWhileSipActive = { pauseActiveSipCallIfAny() },
        onMergeRefused = {
            val transportName = CallTransportType.CELLULAR.name
            onSipLog("mergeConference refused: transport=" + transportName)
        }
    )

    private var engine: SipEngine? = null
    private var engineInitError: String? = null

    // Last unavailable selection key (rawPresent + raw + available) already
    // latched/logged in ensureEngine; internal only — the raw stored value
    // is never logged. Reset whenever a call resolves Selected.
    private var lastUnavailableSelectionKey: Triple<Boolean, String?, Set<SipEngineKind>>? = null

    /** Thread key currently open in the foreground UI (suppresses redundant notifications for that thread). */
    @Volatile
    var activeMessageThreadKey: String? = null

    private val sipConnections = HashMap<String, VoipConnection>()
    private var incomingSipUiShownForCallId: String? = null

    private val pendingSipOutgoing = PendingSipOutgoing(SystemClock::elapsedRealtime)

    private var lastPlacedKey: String? = null
    private var lastPlacedAtMs: Long = 0L

    private val _accountStatuses = MutableStateFlow<Map<String, AccountStatus>>(emptyMap())
    val accountStatuses: StateFlow<Map<String, AccountStatus>> = _accountStatuses.asStateFlow()

    private val _sipActiveCall = MutableStateFlow<UnifiedCallInfo?>(null)

    private val _sipLogs = MutableStateFlow<List<String>>(emptyList())
    val sipLogs: StateFlow<List<String>> = _sipLogs.asStateFlow()

    private val _sipLoggingEnabled = MutableStateFlow(true)
    val sipLoggingEnabled: StateFlow<Boolean> = _sipLoggingEnabled.asStateFlow()

    fun setSipLoggingEnabled(enabled: Boolean) {
        _sipLoggingEnabled.value = enabled
    }

    fun clearSipLogs() {
        _sipLogs.value = emptyList()
    }

    private val _lastStrictError = MutableStateFlow<String?>(null)
    val lastStrictError: StateFlow<String?> = _lastStrictError.asStateFlow()

    private val timeFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)

    val availableLines: StateFlow<AvailableLinesSnapshot> = combine(
        simRepository.inventory,
        sipAccountRepository.accounts,
        _accountStatuses
    ) { inventory, sipAccounts, statuses ->
        UnifiedCallComposer.buildAvailableLines(inventory.lines, sipAccounts, statuses)
    }.stateIn(
        scope = scope,
        started = SharingStarted.Eagerly,
        initialValue = AvailableLinesSnapshot(emptyList(), emptyList())
    )

    val callState: StateFlow<UnifiedCallState> = combine(
        cellularCallManager.snapshot,
        _sipActiveCall
    ) { cellSnap, sipCall ->
        UnifiedCallComposer.compose(cellSnap.primary, cellSnap.secondary, sipCall)
    }.stateIn(
        scope = scope,
        started = SharingStarted.Eagerly,
        initialValue = UnifiedCallState()
    )

    init {
        // Strictly validate persisted line whenever SIMs or SIP accounts change.
        // Never silently jumps to another line if the selected line vanishes.
        scope.launch {
            availableLines.collect { lines ->
                val cfg = settingsRepository.current
                val rawSelected = cfg.selectedLineId
                val legacy = rawSelected as? CallLineId.LegacySim
                val migrated = legacy?.let { resolveLegacy(it, lines.sims.map { sim -> sim.id }) }
                if (legacy != null && migrated == null) {
                    // Ambiguous/missing legacy selection: leave the stored
                    // value intact; it stays unavailable for ordinary routing
                    // (fail-closed downstream) until a unique match exists or
                    // the user re-selects a line.
                } else {
                    val effective = migrated ?: rawSelected
                    if (migrated != null) {
                        settingsRepository.setSelectedLine(migrated, markAsUserChosen = false)
                    }
                    val validated = CallRouter.validateSelectedLine(
                        current = effective,
                        lines = lines,
                        hasEverSelectedLine = cfg.hasEverSelectedLine
                    )
                    if (validated != effective) {
                        settingsRepository.setSelectedLine(validated, markAsUserChosen = false)
                    }
                }
            }
        }
    }

    fun consumeStrictError() {
        _lastStrictError.value = null
    }

    /**
     * Builds an immediate, synchronous snapshot of live SIMs, SIP accounts, and SIP statuses.
     * Prevents any coroutine dispatch lag from `combine(...).stateIn(...)` during strict routing.
     */
    fun currentLinesSnapshot(): AvailableLinesSnapshot = linesFor(simRepository.inventory.value)

    private fun linesFor(inventory: SimInventory): AvailableLinesSnapshot =
        UnifiedCallComposer.buildAvailableLines(
            sims = inventory.lines,
            accounts = sipAccountRepository.accounts.value,
            statuses = _accountStatuses.value
        )

    fun resolveListTap(source: TapSource): ListTapDecision {
        val inventory = simRepository.refreshSims()
        val cfg = settingsRepository.current
        // Parse-only legacy pins (favorites DB / recents) are substituted here,
        // at use, only on a unique full-identity match; the stored legacy key
        // is not rewritten. Unresolved legacy values flow through unchanged
        // and fail closed to AskUser in the router below.
        val legacyCandidates = inventory.lines.map { it.id }
        val resolvedSource: TapSource = when (source) {
            is TapSource.Recent -> (source.lastLineId as? CallLineId.LegacySim)
                ?.let { legacy -> resolveLegacy(legacy, legacyCandidates) }
                ?.let { resolved -> source.copy(lastLineId = resolved) } ?: source
            is TapSource.Favorite -> (source.pinnedLineId as? CallLineId.LegacySim)
                ?.let { legacy -> resolveLegacy(legacy, legacyCandidates) }
                ?.let { resolved -> source.copy(pinnedLineId = resolved) } ?: source
            is TapSource.Contact -> source
        }
        return CallRouter.resolveListTap(
            source = resolvedSource,
            currentSelectedLine = cfg.selectedLineId,
            lines = currentLinesSnapshot(),
            policy = cfg.routingPolicy,
            emergencyDetector = emergencyDetector
        )
    }

    /**
     * Strict fail-closed call placement entry point.
     * Routes exclusively via CallRouter and executes ONLY the exact approved RouteDecision.
     */
    fun placeCall(
        rawNumber: String,
        requestedLine: CallLineId?,
        displayName: String = rawNumber,
        withVideo: Boolean = false
    ): CallPlacementResult {
        // Prevent accidental rapid double-tap duplicate calls within 800ms
        val now = System.currentTimeMillis()
        val dedupeKey = CallPlacementGuard.dedupeKey(rawNumber, requestedLine?.storageKey, withVideo)
        if (CallPlacementGuard.isDuplicate(dedupeKey, lastPlacedKey, lastPlacedAtMs, now)) {
            return CallPlacementResult.Placed
        }

        val inventory = simRepository.refreshSims()
        val lines = linesFor(inventory)
        val policy = settingsRepository.current.routingPolicy

        return when (
            val result = CallRouter.route(
                rawNumber = rawNumber,
                requestedLine = requestedLine,
                lines = lines,
                policy = policy,
                emergencyDetector = emergencyDetector
            )
        ) {
            is RouteResult.Rejected -> {
                val msg = formatRouteError(result.error)
                onSipLog("STRICT ROUTE BLOCKED")
                _lastStrictError.value = msg
                CallPlacementResult.Blocked(msg)
            }

            is RouteResult.Proceed -> {
                val placedResult = executeDecision(result.decision, inventory, displayName, withVideo)
                if (placedResult is CallPlacementResult.Placed) {
                    lastPlacedKey = dedupeKey
                    lastPlacedAtMs = System.currentTimeMillis()
                }
                placedResult
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun executeDecision(
        decision: RouteDecision,
        inventory: SimInventory,
        displayName: String,
        withVideo: Boolean = false
    ): CallPlacementResult {
        return when (decision) {
            is RouteDecision.PlaceCellularCall -> {
                if (!decision.isEmergency &&
                    ContextCompat.checkSelfPermission(appContext, Manifest.permission.CALL_PHONE)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    val msg = appContext.getString(R.string.route_err_sim_permission)
                    _lastStrictError.value = msg
                    return CallPlacementResult.Blocked(msg)
                }

                val handle = if (decision.isEmergency) {
                    simRepository.findHandle(decision.sim.id)
                } else {
                    simRepository.revalidateHandle(inventory, decision.sim.id)
                }
                if (handle == null) {
                    val msg = appContext.getString(R.string.route_err_sim_unavailable, decision.sim.effectiveLabel)
                    _lastStrictError.value = msg
                    return CallPlacementResult.Blocked(msg)
                }

                val placed = runCatching {
                    val uri = Uri.fromParts("tel", decision.number, null)
                    val extras = Bundle().apply {
                        putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
                    }
                    telecomManager.placeCall(uri, extras)
                }.isSuccess

                if (placed) {
                    CallPlacementResult.Placed
                } else {
                    val msg = appContext.getString(R.string.route_err_cellular_failed)
                    _lastStrictError.value = msg
                    CallPlacementResult.Blocked(msg)
                }
            }

            is RouteDecision.PlaceEmergencyCellular -> {
                val placed = runCatching {
                    val uri = Uri.fromParts("tel", decision.number, null)
                    val extras = Bundle()
                    decision.preferredSim?.let { sim ->
                        simRepository.findHandle(sim.id)?.let { handle ->
                            extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
                        }
                    }
                    telecomManager.placeCall(uri, extras)
                }.isSuccess

                if (placed) {
                    CallPlacementResult.Placed
                } else {
                    val msg = appContext.getString(R.string.route_err_cellular_failed)
                    _lastStrictError.value = msg
                    CallPlacementResult.Blocked(msg)
                }
            }

            is RouteDecision.PlaceSipCall -> {
                if (_sipActiveCall.value != null || pendingSipOutgoing.isBusy()) {
                    val msg = appContext.getString(R.string.route_err_sip_busy)
                    _lastStrictError.value = msg
                    return CallPlacementResult.Blocked(msg)
                }

                SipForegroundService.start(appContext)
                val effectiveDisplayName = displayName.ifBlank { decision.target }

                // CRITICAL: When dialing an emergency-like PBX number (e.g. 112/911) with
                // forceEmergencyViaSim == false, bypass TelecomManager.placeCall() completely
                // so Android/OEM firmware can NEVER hijack it into real cellular emergency services.
                if (decision.bypassTelecomForEmergency) {
                    onSipLog("Local PBX mode: direct SIP INVITE (Telecom bypassed)")
                    val started = initiateSipOutgoing(
                        conn = null,
                        number = decision.target,
                        accountId = decision.accountId,
                        displayName = effectiveDisplayName,
                        withVideo = withVideo
                    )
                    return if (started) {
                        CallPlacementResult.Placed
                    } else {
                        val msg = appContext.getString(R.string.route_err_sip_engine)
                        _lastStrictError.value = msg
                        CallPlacementResult.Blocked(msg)
                    }
                }

                val requestId = pendingSipOutgoing.register(
                    SipDialRequest(decision.target, decision.accountId, effectiveDisplayName, withVideo)
                ) ?: return CallPlacementResult.Blocked(appContext.getString(R.string.route_err_sip_busy))

                if (!sipTelecomHelper.placeOutgoingSipCall(requestId, decision.target)) {
                    val pending = pendingSipOutgoing.take(requestId)
                    val started = pending != null && startPendingSipCall(pending, null)
                    if (!started) {
                        val msg = appContext.getString(R.string.route_err_sip_engine)
                        _lastStrictError.value = msg
                        return CallPlacementResult.Blocked(msg)
                    }
                }
                CallPlacementResult.Placed
            }
        }
    }

    fun formatRouteError(error: RouteError): String = when (error) {
        RouteError.EmptyNumber -> appContext.getString(R.string.route_err_empty_number)
        RouteError.NoLineSelected -> appContext.getString(R.string.route_err_no_line)
        is RouteError.InvalidNumberForSim ->
            appContext.getString(R.string.route_err_invalid_number_for_sim, error.number)
        is RouteError.SimUnavailable ->
            appContext.getString(R.string.route_err_sim_unavailable, error.requestedHandleId)
        is RouteError.SipAccountNotFound ->
            appContext.getString(R.string.route_err_sip_missing)
        is RouteError.SipAccountDisabled ->
            appContext.getString(R.string.route_err_sip_disabled, error.accountLabel)
        is RouteError.SipAccountNotOnline -> {
            val stateLabel = appContext.getString(error.state.labelRes)
            val detailSuffix = if (error.detail.isNotBlank()) " — ${error.detail}" else ""
            appContext.getString(R.string.route_err_sip_offline, error.accountLabel, "$stateLabel$detailSuffix")
        }
        is RouteError.InvalidSipTarget ->
            appContext.getString(R.string.route_err_invalid_sip_target, error.input)
    }

    // ---------------------------------------------------------------- Unified In-Call Actions

    fun answerCurrentOrById(
        callId: String? = null,
        transportHint: CallTransportType? = null,
        withVideo: Boolean = false
    ) {
        val targetTransport = resolveTransport(callId, transportHint) ?: return
        when (targetTransport) {
            CallTransportType.CELLULAR -> cellularCallManager.answer(callId)
            CallTransportType.SIP -> {
                val id = callId ?: _sipActiveCall.value?.callId ?: return
                answerSipCall(id, withVideo = withVideo)
            }
        }
    }

    fun declineCurrentOrById(callId: String? = null, transportHint: CallTransportType? = null) {
        val targetTransport = resolveTransport(callId, transportHint) ?: return
        when (targetTransport) {
            CallTransportType.CELLULAR -> cellularCallManager.decline(callId)
            CallTransportType.SIP -> {
                val id = callId ?: _sipActiveCall.value?.callId ?: return
                declineSipCall(id)
            }
        }
    }

    fun hangupCurrentOrById(callId: String? = null, transportHint: CallTransportType? = null) {
        val targetTransport = resolveTransport(callId, transportHint) ?: return
        when (targetTransport) {
            CallTransportType.CELLULAR -> cellularCallManager.hangup(callId)
            CallTransportType.SIP -> {
                val id = callId ?: _sipActiveCall.value?.callId ?: return
                hangupSipCall(id)
            }
        }
    }

    fun toggleMute() {
        val primary = callState.value.primaryCall ?: return
        when (primary.transportType) {
            CallTransportType.CELLULAR -> cellularCallManager.toggleMute()
            CallTransportType.SIP -> toggleSipMute()
        }
    }

    fun toggleHold() {
        val primary = callState.value.primaryCall ?: return
        when (primary.transportType) {
            CallTransportType.CELLULAR -> cellularCallManager.toggleHold()
            CallTransportType.SIP -> setSipHold(primary.callId, !primary.isOnHold)
        }
    }

    fun swapCalls() {
        val state = callState.value
        val primary = state.primaryCall ?: return
        val secondary = state.secondaryCall ?: return
        when (UnifiedCallActionPlanner.planSwap(primary.transportType, secondary.transportType)) {
            UnifiedCallActionPlanner.SwapAction.CELLULAR_SWAP -> cellularCallManager.swapCalls()
            UnifiedCallActionPlanner.SwapAction.CELLULAR_HOLD_SIP_UNHOLD -> {
                cellularCallManager.toggleHold()
                setSipHold(secondary.callId, false)
            }
            UnifiedCallActionPlanner.SwapAction.SIP_HOLD_CELLULAR_TOGGLE -> {
                if (setSipHold(primary.callId, true)) cellularCallManager.toggleHold()
            }
            UnifiedCallActionPlanner.SwapAction.NONE -> Unit
        }
    }

    fun mergeConference() {
        val primary = callState.value.primaryCall
        if (primary == null) {
            onSipLog("mergeConference refused: no primary call")
            return
        }
        if (primary.transportType == CallTransportType.CELLULAR) {
            cellularCallManager.mergeConference()
        } else {
            val transportName = primary.transportType.name
            onSipLog("mergeConference refused: transport=" + transportName)
        }
    }

    fun selectAudioRoute(route: AudioRoute) {
        val primary = callState.value.primaryCall ?: return
        when (primary.transportType) {
            CallTransportType.CELLULAR -> cellularCallManager.selectAudioRoute(route)
            CallTransportType.SIP -> selectSipAudioRoute(route)
        }
    }

    fun sendDtmf(digit: Char) {
        val primary = callState.value.primaryCall
        if (primary == null) {
            onSipLog("DTMF refused: no primary call")
            return
        }
        when (primary.transportType) {
            CallTransportType.CELLULAR -> cellularCallManager.sendDtmf(primary.callId, digit)
            CallTransportType.SIP -> sendSipDtmf(primary.callId, digit)
        }
    }

    private fun resolveTransport(callId: String?, hint: CallTransportType?): CallTransportType? {
        val cellular = cellularCallManager.snapshot.value
        return UnifiedCallActionPlanner.resolveTransport(
            callId = callId,
            sipCallId = _sipActiveCall.value?.callId,
            cellularPrimaryId = cellular.primary?.callId,
            cellularSecondaryId = cellular.secondary?.callId,
            primaryTransport = callState.value.primaryCall?.transportType,
            transportHint = hint,
        )
    }

    // ---------------------------------------------------------------- SIP Engine Management

    private fun ensureEngine(): SipEngine? {
        engine?.let { return it }
        // Resolve before invoking the factory: an unavailable selection
        // constructs nothing and never falls back to another engine.
        // Available is the single-entry set of today; BARESIP joins only
        // with a real port and factory.
        val availableEngines = setOf(EngineSelection.currentKind)
        val rawChoice = settingsRepository.current.sipEngineChoiceRaw
        val selectedKind = when (val selection = EngineSelection.resolve(
            rawPresent = rawChoice != null,
            raw = rawChoice,
            available = availableEngines,
            absentDefault = EngineSelection.currentKind,
        )) {
            is Selection.Selected -> {
                lastUnavailableSelectionKey = null
                selection.kind
            }
            is Selection.Unavailable -> {
                val key = Triple(rawChoice != null, rawChoice, availableEngines)
                if (key != lastUnavailableSelectionKey) {
                    lastUnavailableSelectionKey = key
                    val unavailableCategory = selection.reason.name
                    onSipLog("Engine unavailable: $unavailableCategory")
                }
                engineInitError = appContext.getString(R.string.route_err_sip_engine)
                return null
            }
        }
        return try {
            createSipEngine(this).also {
                engine = it
                engineInitError = null
                onSipLog("engine=${EngineSelection.logToken(selectedKind)}")
                val savedCodecs = settingsRepository.current.audioCodecPreferences
                if (savedCodecs.isNotEmpty()) {
                    it.applyAudioCodecPreferences(savedCodecs)
                }
            }
        } catch (t: Throwable) {
            val err = "${t.javaClass.simpleName}: ${t.message}"
            engineInitError = err
            onSipLog("Engine init error: ${t.javaClass.simpleName}")
            null
        }
    }

    fun getSipAudioCodecs(): List<AudioCodecInfo> {
        val eng = ensureEngine() ?: return emptyList()
        return eng.getAudioCodecs()
    }

    fun updateAudioCodecPreferences(preferences: List<AudioCodecPreference>) {
        settingsRepository.setAudioCodecPreferences(preferences)
        engine?.applyAudioCodecPreferences(preferences)
    }

    fun sendSipMessage(
        accountId: String,
        target: String,
        body: String,
        displayName: String = ""
    ): VoipMessageSendResult {
        val cleanTarget = target.trim()
        val cleanBody = body.trim()
        if (!VoipMessageRepository.isValidSipMessageTarget(cleanTarget)) {
            return VoipMessageSendResult.Failed(appContext.getString(R.string.msg_err_invalid_target))
        }
        if (cleanBody.isEmpty()) {
            return VoipMessageSendResult.Failed(appContext.getString(R.string.msg_err_empty_body))
        }

        // Fail-closed: strictly validate the exact requested SIP account is enabled & REGISTERED.
        val account = sipAccountRepository.getAccounts().firstOrNull { it.id == accountId }
        val status = _accountStatuses.value[accountId]
        when (val gate = SipCallGuards.gateForMessage(
            accountExists = account != null,
            accountEnabled = account?.enabled ?: false,
            status = status
        )) {
            SipCallGuards.MessageAccountGate.Ok -> Unit
            SipCallGuards.MessageAccountGate.Missing -> return VoipMessageSendResult.Failed(
                appContext.getString(R.string.route_err_sip_missing)
            )
            SipCallGuards.MessageAccountGate.Disabled -> return VoipMessageSendResult.Failed(
                appContext.getString(R.string.route_err_sip_disabled, account!!.effectiveLabel)
            )
            is SipCallGuards.MessageAccountGate.NotOnline -> {
                val stateLabel = appContext.getString(gate.state.labelRes)
                val detailSuffix = if (gate.detail.isNotBlank()) " — ${gate.detail}" else ""
                return VoipMessageSendResult.Failed(
                    appContext.getString(R.string.route_err_sip_offline, account!!.effectiveLabel, "$stateLabel$detailSuffix")
                )
            }
        }
        val usableAccount = account!!
        val registeredStatus = status!!

        val eng = ensureEngine()
            ?: return VoipMessageSendResult.Failed(engineInitError ?: appContext.getString(R.string.route_err_sip_engine))
        val canonicalRemote = VoipMessageRepository.canonicalizeRemoteAddress(cleanTarget, usableAccount.domain)
        val canonicalThreadKey = VoipMessageRepository.threadKeyOf(accountId, canonicalRemote, usableAccount.domain)
        val msgId = eng.sendSipMessage(accountId, cleanTarget, cleanBody)
        val label = displayName.trim().ifBlank { canonicalRemote.substringBefore('@').ifBlank { canonicalRemote } }
        return if (msgId != null) {
            voipMessageRepository?.recordOutgoing(
                accountId = accountId,
                remoteAddress = canonicalRemote,
                remoteDisplayName = label,
                body = cleanBody,
                status = VoipMessageStatus.SENDING,
                transport = VoipMessageTransport.SIP_SIMPLE,
                externalId = msgId
            )
            VoipMessageSendResult.Dispatched(msgId, canonicalThreadKey)
        } else {
            val stateLabel = appContext.getString((registeredStatus.state).labelRes)
            val err = appContext.getString(R.string.route_err_sip_offline, usableAccount.effectiveLabel, stateLabel)
            voipMessageRepository?.recordOutgoing(
                accountId = accountId,
                remoteAddress = canonicalRemote,
                remoteDisplayName = label,
                body = cleanBody,
                status = VoipMessageStatus.FAILED,
                transport = VoipMessageTransport.SIP_SIMPLE,
                errorDetail = err
            )
            VoipMessageSendResult.Failed(err)
        }
    }

    fun syncSipAccounts(accounts: List<SipAccount>) {
        if (accounts.none { it.enabled }) {
            engine?.removeAll()
            _accountStatuses.value = emptyMap()
            SipForegroundService.updateStatusNotification(appContext)
            return
        }
        val eng = ensureEngine()
        if (eng == null) {
            val err = engineInitError ?: "Engine init failed"
            _accountStatuses.value = accounts.filter { it.enabled }.associate {
                it.id to AccountStatus(it.id, RegistrationState.ERROR, err)
            }
            return
        }
        eng.syncAccounts(accounts)
        val ids = accounts.filter { it.enabled }.map { it.id }.toSet()
        _accountStatuses.value = _accountStatuses.value.filterKeys { it in ids }
    }

    fun refreshSipRegistrations() {
        val eng = ensureEngine() ?: return
        eng.syncAccounts(sipAccountRepository.getAccounts())
        eng.refreshRegistrations()
    }

    fun onAppForeground() {
        engine?.onAppForeground()
    }

    fun onNetworkAvailable() {
        val accounts = sipAccountRepository.getAccounts()
        if (accounts.none { it.enabled }) return
        val eng = ensureEngine() ?: return
        eng.syncAccounts(accounts)
        eng.onNetworkAvailable()
    }

    fun onPushWakeReceived() {
        val accounts = sipAccountRepository.getAccounts()
        if (accounts.none { it.enabled }) return
        val eng = ensureEngine() ?: return
        eng.syncAccounts(accounts)
        eng.onPushWake()
    }

    fun reconnectAllSip() {
        val eng = ensureEngine() ?: return
        eng.removeAll()
        eng.syncAccounts(sipAccountRepository.getAccounts())
    }

    fun stopAllSip() {
        engine?.removeAll()
        _accountStatuses.value = emptyMap()
    }

    // ---------------------------------------------------------------- SIP ConnectionService Callbacks

    internal fun onSipOutgoingConnectionCreated(
        requestId: String,
        createConnection: (SipDialRequest) -> VoipConnection
    ): VoipConnection? {
        val pending = pendingSipOutgoing.take(requestId) ?: return null
        val conn = createConnection(pending)
        startPendingSipCall(pending, conn)
        return conn
    }

    fun onSipTelecomOutgoingRejected(requestId: String) {
        val pending = pendingSipOutgoing.take(requestId) ?: return
        onSipLog("Telecom rejected self-managed SIP call, dialing strictly via the selected SIP engine")
        startPendingSipCall(pending, null)
    }

    private fun startPendingSipCall(request: SipDialRequest, conn: VoipConnection?): Boolean {
        val started = initiateSipOutgoing(conn, request.number, request.accountId, request.displayName, request.withVideo)
        if (!started) {
            _lastStrictError.value = appContext.getString(R.string.route_err_sip_engine)
        }
        return started
    }

    private fun initiateSipOutgoing(
        conn: VoipConnection?,
        number: String,
        accountId: String,
        displayName: String,
        withVideo: Boolean = false
    ): Boolean {
        if (SipCallGuards.isBusyForIncoming(sipActiveExists = _sipActiveCall.value != null)) {
            conn?.markDisconnected(DisconnectCause.BUSY)
            return false
        }
        // STRICT: exact accountId lookup ONLY — zero fallback to any other account
        val lookedUp = sipAccountRepository.getAccount(accountId)
        val eng = ensureEngine()
        if (!SipCallGuards.accountUsableForOutgoing(lookedUp?.enabled) || eng == null) {
            conn?.markDisconnected(DisconnectCause.ERROR)
            return false
        }
        val account = lookedUp!!
        val canVideo = withVideo &&
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val key = eng.makeCall(account.id, number, withVideo = canVideo) { id ->
            if (conn != null) {
                conn.sipCallId = id
                sipConnections[id] = conn
            }

            _sipActiveCall.value = UnifiedCallInfo(
                callId = id,
                transportType = CallTransportType.SIP,
                lineId = CallLineId.Sip(account.id),
                lineLabel = account.effectiveLabel,
                remoteNumber = number,
                remoteName = displayName,
                nameSource = CallerNameSource.UNKNOWN,
                isIncoming = false,
                phase = CallPhase.DIALING,
                audioRoute = eng.currentRoute(id) ?: AudioRoute.EARPIECE,
                availableRoutes = eng.availableRoutes(),
                detailBadge = account.transport.label,
                mediaEncryption = account.mediaEncryption,
                isVideoCall = canVideo,
                localVideoEnabled = canVideo,
                canSwitchCamera = eng.canSwitchCamera()
            )
            CustomRingbackManager.startIfEnabled(appContext, settingsRepository)
            launchInCallActivity()
        }
        if (key == null) {
            conn?.markDisconnected(DisconnectCause.ERROR)
            return false
        }
        return true
    }

    fun acceptIncomingConnection(callId: String, conn: VoipConnection): Boolean {
        val current = _sipActiveCall.value
        val alreadyBound = sipConnections[callId]?.let { it !== conn } ?: false
        if (!SipCallTransitions.canAttachIncoming(
                current = current,
                callId = callId,
                connectionCallId = conn.sipCallId,
                connectionAccountId = conn.accountId,
                connectionIsIncoming = conn.isIncoming,
                alreadyBound = alreadyBound
            )) {
            conn.markDisconnected(DisconnectCause.ERROR)
            return false
        }
        val existing = sipConnections.putIfAbsent(callId, conn)
        if (existing != null && existing !== conn) {
            conn.markDisconnected(DisconnectCause.ERROR)
            return false
        }
        return true
    }

    fun onSipIncomingConnectionCreated(callId: String, conn: VoipConnection) {
        acceptIncomingConnection(callId, conn)
    }

    internal fun ownsSipConnection(conn: VoipConnection): Boolean =
        sipConnections.ownsSipConnection(_sipActiveCall.value?.callId, conn.sipCallId, conn)

    fun showSipIncomingCallUi(callId: String) {
        val info = _sipActiveCall.value
        if (!SipCallTransitions.shouldShowIncomingUi(info, callId, incomingSipUiShownForCallId)) return
        incomingSipUiShownForCallId = callId
        SipForegroundService.showIncomingCallNotification(appContext, info!!)
        launchInCallActivity()
    }

    // ---------------------------------------------------------------- SIP Call Control

    fun answerSipCall(callId: String, withVideo: Boolean = false) {
        val info = _sipActiveCall.value ?: return
        val canVideo = withVideo &&
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val updated = SipCallTransitions.answer(info, callId, canVideo) ?: return
        glyphManager.stop()
        _sipActiveCall.value = updated
        SipForegroundService.showOngoingCallNotification(appContext, updated)
        sipConnections[callId]?.setActive()
        engine?.answer(callId, withVideo = canVideo)
        launchInCallActivity()
    }

    fun setSipVideoWindows(remoteView: Any?, previewView: Any?) {
        engine?.setVideoWindows(remoteView, previewView)
    }

    fun toggleSipVideo() {
        val info = _sipActiveCall.value ?: return
        val hasPermission =
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val result = SipCallTransitions.toggleVideo(info, hasPermission) ?: return
        engine?.setVideoEnabled(info.callId, result.nextEnabled)
        _sipActiveCall.value = result.info
        if (result.shouldUpgradeToSpeaker) {
            selectSipAudioRoute(AudioRoute.SPEAKER)
        }
        SipForegroundService.showOngoingCallNotification(appContext, result.info)
    }

    fun respondToRemoteVideoUpgrade(accept: Boolean) {
        val info = _sipActiveCall.value ?: return
        val hasPermission =
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val result = SipCallTransitions.respondToVideoUpgrade(info, accept, hasPermission) ?: return
        engine?.respondToRemoteVideoUpgrade(info.callId, result.canAccept)
        _sipActiveCall.value = result.info
        if (result.shouldUpgradeToSpeaker) {
            selectSipAudioRoute(AudioRoute.SPEAKER)
        }
        SipForegroundService.showOngoingCallNotification(appContext, result.info)
    }

    fun switchSipCamera() {
        engine?.switchCamera()
    }

    fun verifyZrtpSas(verified: Boolean) {
        val info = _sipActiveCall.value ?: return
        engine?.verifyZrtpSas(info.callId, verified)
    }

    fun getSipCallStats(callId: String): SipCallStatsSnapshot? = engine?.getCallStats(callId)

    private fun stopCustomRingbackIfCellularIdle() {
        val cellPhase = cellularCallManager.snapshot.value.primary?.phase
        if (UnifiedCallActionPlanner.shouldStopCustomRingback(cellPhase)) {
            CustomRingbackManager.stop()
        }
    }

    fun declineSipCall(callId: String) = requestSipEnd(callId, DisconnectCause.REJECTED)

    fun hangupSipCall(callId: String) = requestSipEnd(callId, DisconnectCause.LOCAL)

    private val sipEnds = SipEndRequests { check ->
        scope.launch {
            delay(5_000L)
            check()
        }
    }

    private fun requestSipEnd(callId: String, cause: Int) {
        val owner = engine ?: return
        val connection = sipConnections[callId]
        sipEnds.request(
            callId, cause,
            ownsCall = {
                engine === owner && _sipActiveCall.value?.callId == callId &&
                    sipConnections[callId] === connection
            },
            hasCall = { owner.hasCall(callId) },
            reconcile = { owner.reconcileEnd(callId) },
            send = {
                if (cause == DisconnectCause.REJECTED) owner.decline(callId) else owner.hangup(callId)
            },
            finish = {
                glyphManager.stop()
                stopCustomRingbackIfCellularIdle()
                sipConnections.remove(callId)?.markDisconnected(cause)
                clearSipActiveCall(callId)
            },
        )
    }

    private fun toggleSipMute() {
        val info = _sipActiveCall.value ?: return
        val updated = SipCallTransitions.toggleMute(info) ?: return
        engine?.setMute(updated.isMuted)
        _sipActiveCall.value = updated
    }

    fun setSipHold(callId: String, hold: Boolean, source: VoipConnection? = null): Boolean {
        val operation = if (hold) "hold" else "resume"
        val liveEngine = engine
        if (liveEngine == null) {
            onSipLog("SIP $operation failed: engine unavailable")
            return false
        }
        val connection = sipConnections[callId]
        if (source != null && source !== connection) {
            onSipLog("SIP $operation failed: stale connection")
            return false
        }
        val updated = acceptedSipHold(callId, hold, { _sipActiveCall.value }) {
            liveEngine.setHold(callId, hold)
        }
        if (updated == null) {
            onSipLog("SIP $operation failed: not accepted")
            return false
        }
        if (liveEngine !== engine || connection !== sipConnections[callId]) {
            onSipLog("SIP $operation failed: call changed")
            return false
        }
        _sipActiveCall.value = updated
        if (hold) connection?.setOnHold() else connection?.setActive()
        return true
    }

    private fun pauseActiveSipCallIfAny() {
        val sip = _sipActiveCall.value ?: return
        if (UnifiedCallActionPlanner.shouldPauseSipOnCellularIncoming(sip.phase, sip.isOnHold)) {
            setSipHold(sip.callId, true)
        }
    }

    private fun selectSipAudioRoute(route: AudioRoute) {
        val info = _sipActiveCall.value ?: return
        sipConnections[info.callId]?.switchAudioRoute(route)
        engine?.setAudioRoute(info.callId, route)
        _sipActiveCall.value = info.copy(audioRoute = route)
    }

    fun sendSipDtmf(callId: String, digit: Char) {
        val eng = engine
        if (eng == null) {
            onSipLog("DTMF refused: no SIP engine")
            return
        }
        eng.sendDtmf(callId, digit)
    }

    fun onSipAudioRouteUpdated(current: AudioRoute, available: Set<AudioRoute>) {
        val info = _sipActiveCall.value ?: return
        engine?.setAudioRoute(info.callId, current)
        val engRoutes = engine?.availableRoutes().orEmpty()
        SipCallTransitions.audioRouteUpdated(info, current, available + engRoutes)?.let {
            _sipActiveCall.value = it
        }
    }

    // ---------------------------------------------------------------- VoipEngineListener

    override fun onRegistrationChanged(status: AccountStatus) {
        _accountStatuses.value = _accountStatuses.value + (status.accountId to status)
        SipForegroundService.updateStatusNotification(appContext)
    }

    override fun onIncomingCall(
        callKey: String,
        accountId: String,
        number: String,
        name: String,
        hasVideoOffer: Boolean,
        hasDisplayName: Boolean
    ) {
        if (callKey.isBlank()) {
            engine?.decline(callKey)
            return
        }
        if (SipCallGuards.isBusyForIncoming(sipActiveExists = _sipActiveCall.value != null)) {
            engine?.decline(callKey, busy = true)
            return
        }
        val account = sipAccountRepository.getAccount(accountId)
        if (!SipCallGuards.canAcceptIncoming(accountId, account?.enabled ?: false)) {
            engine?.decline(callKey)
            onSipLog("Incoming SIP rejected: account not usable")
            return
        }
        val callInfo = UnifiedCallInfo(
            callId = callKey,
            transportType = CallTransportType.SIP,
            lineId = if (accountId.isNotBlank()) CallLineId.Sip(accountId) else null,
            lineLabel = account?.effectiveLabel ?: "SIP",
            remoteNumber = number,
            remoteName = name.ifBlank { number },
            nameSource = when {
                hasDisplayName && name.isNotBlank() -> CallerNameSource.SIP_FROM
                name.isNotBlank() || number.isNotBlank() -> CallerNameSource.NUMBER
                else -> CallerNameSource.UNKNOWN
            },
            isIncoming = true,
            phase = CallPhase.INCOMING,
            availableRoutes = engine?.availableRoutes() ?: setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER),
            detailBadge = account?.transport?.label ?: "SIP",
            mediaEncryption = account?.mediaEncryption ?: SipMediaEncryption.NONE,
            isVideoCall = hasVideoOffer,
            incomingVideoOffer = hasVideoOffer,
            canSwitchCamera = engine?.canSwitchCamera() ?: false
        )
        _sipActiveCall.value = callInfo
        SipForegroundService.start(appContext)
        glyphManager.startIncomingRing(settingsRepository.isNothingGlyphEnabled())

        showSipIncomingCallUi(callKey)
        val reported = sipTelecomHelper.reportIncomingSipCall(callKey, number, accountId, callInfo.remoteName)
        onSipLog("Incoming SIP (video=$hasVideoOffer, telecom=$reported)")
    }

    override fun onCallRinging(callKey: String, earlyMedia: Boolean) {
        val result = SipCallTransitions.ringing(_sipActiveCall.value, callKey, earlyMedia)
        if (result.stopRingback) {
            // Remote PBX is playing early media audio; stop local custom ringback to prevent clash
            CustomRingbackManager.stop()
        }
        result.info?.let { _sipActiveCall.value = it }
    }

    override fun onCallConnected(callKey: String, codecName: String) {
        val info = _sipActiveCall.value ?: return
        val updated = SipCallTransitions.connected(
            current = info,
            callKey = callKey,
            codecName = codecName,
            nowMs = System.currentTimeMillis(),
            audioRoute = engine?.currentRoute(callKey) ?: info.audioRoute,
            availableRoutes = engine?.availableRoutes() ?: info.availableRoutes
        ) ?: return
        CustomRingbackManager.stop()
        if (info.connectedAtMs <= 0L && !updated.isOnHold) {
            glyphManager.onCallConnected(settingsRepository.isNothingGlyphEnabled())
            sipConnections[callKey]?.setActive()
        }
        _sipActiveCall.value = updated
        SipForegroundService.showOngoingCallNotification(appContext, updated)
    }

    override fun onCallEnded(callKey: String, reason: String) {
        val cause = sipEnds.ended(callKey) ?: DisconnectCause.REMOTE
        sipConnections.remove(callKey)?.markDisconnected(cause)
        val info = _sipActiveCall.value
        if (info == null || info.callId != callKey) return
        stopCustomRingbackIfCellularIdle()
        glyphManager.stop()

        val nowMs = System.currentTimeMillis()
        val ended = SipCallTransitions.classifyEnded(info, nowMs)

        if (ended.isMissed) {
            SipForegroundService.showMissedCallNotification(
                appContext,
                info.lineLabel,
                info.remoteName.ifBlank { info.remoteNumber }
            )
        }

        val accountId = (info.lineId as? CallLineId.Sip)?.accountId.orEmpty()
        callLogRepository.addSipCallRecord(
            remoteNumber = info.remoteNumber,
            remoteName = info.remoteName,
            accountId = accountId,
            accountLabel = info.lineLabel,
            direction = ended.direction,
            timestampMs = nowMs,
            durationSec = ended.durationSec
        )
        clearSipActiveCall(callKey)
    }

    override fun onRemoteHoldChanged(callKey: String, onHold: Boolean) {
        val updated = SipCallTransitions.remoteHold(_sipActiveCall.value, callKey, onHold) ?: return
        _sipActiveCall.value = updated
    }

    override fun onCallEncryptionChanged(
        callKey: String,
        encryption: SipMediaEncryption,
        verified: Boolean,
        sasToken: String
    ) {
        val updated = SipCallTransitions.encryption(_sipActiveCall.value, callKey, encryption, verified, sasToken) ?: return
        _sipActiveCall.value = updated
    }

    override fun onCallVideoStateChanged(
        callKey: String,
        localVideoEnabled: Boolean,
        remoteVideoEnabled: Boolean,
        incomingVideoOffer: Boolean,
        canSwitchCamera: Boolean
    ) {
        val info = _sipActiveCall.value ?: return
        val result = SipCallTransitions.videoState(
            current = info,
            callKey = callKey,
            local = localVideoEnabled,
            remote = remoteVideoEnabled,
            incomingOffer = incomingVideoOffer,
            canSwitch = canSwitchCamera
        )
        val updated = result.info ?: return
        if (updated.callId != callKey) return
        _sipActiveCall.value = updated
        if (result.shouldUpgradeToSpeaker) {
            selectSipAudioRoute(AudioRoute.SPEAKER)
        }
        if (result.shouldNotify) {
            SipForegroundService.showOngoingCallNotification(appContext, updated)
        }
    }

    override fun onAudioDevicesChanged() {
        val info = _sipActiveCall.value ?: return
        val updated = SipCallTransitions.audioDevicesUpdated(
            current = info,
            audioRoute = engine?.currentRoute(info.callId) ?: info.audioRoute,
            availableRoutes = engine?.availableRoutes() ?: info.availableRoutes
        ) ?: return
        _sipActiveCall.value = updated
    }

    override fun onSipLog(line: String) {
        if (!_sipLoggingEnabled.value) return
        val stamped = "${LocalTime.now().format(timeFormatter)}  $line"
        _sipLogs.value = (_sipLogs.value + stamped).takeLast(60)
    }

    override fun onSipMessageReceived(
        accountId: String,
        fromAddress: String,
        fromName: String,
        body: String,
        messageId: String
    ) {
        val account = sipAccountRepository.getAccounts().firstOrNull { it.id == accountId }
        val canonicalRemote = VoipMessageRepository.canonicalizeRemoteAddress(
            fromAddress,
            account?.domain.orEmpty()
        )
        val saved = voipMessageRepository?.recordIncoming(
            accountId = accountId,
            remoteAddress = canonicalRemote,
            remoteDisplayName = fromName,
            body = body,
            transport = VoipMessageTransport.SIP_SIMPLE,
            externalId = messageId
        ) ?: return

        if (activeMessageThreadKey == saved.threadKey) {
            voipMessageRepository.markThreadRead(saved.threadKey)
        } else {
            val lineLabel = account?.effectiveLabel ?: "SIP"
            SipForegroundService.showIncomingMessageNotification(
                context = appContext,
                lineLabel = lineLabel,
                senderName = saved.remoteDisplayName,
                body = saved.body,
                threadKey = saved.threadKey
            )
        }
    }

    override fun onSipMessageStateChanged(
        messageId: String,
        status: VoipMessageStatus,
        errorDetail: String
    ) {
        voipMessageRepository?.updateStatus(messageId, status, errorDetail)
    }

    private fun clearSipActiveCall(callKey: String) {
        if (SipCallTransitions.shouldResetIncomingUiShown(incomingSipUiShownForCallId, callKey)) {
            incomingSipUiShownForCallId = null
        }
        val info = _sipActiveCall.value
        if (!SipCallNotificationOwnership.mayClearSharedCallNotification(info?.callId, callKey)) {
            // Stale or duplicate end for a call that is no longer current: the shared
            // ongoing-call notification and FGS ownership belong to the current call.
            return
        }
        if (info != null) {
            _sipActiveCall.value = null
        }
        SipForegroundService.clearCallNotification(appContext)
    }

    private fun launchInCallActivity() {
        val result = runCatching {
            val intent = Intent(appContext, InCallActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            appContext.startActivity(intent)
        }
        if (result.isFailure) {
            Log.w(TAG, "launchInCallActivity: startActivity failed", result.exceptionOrNull())
        }
    }

    private companion object {
        const val TAG = "UnifiedCallCoordinator"
    }
}
