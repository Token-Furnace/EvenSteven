package org.evensteven.phone.service

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.telecom.DisconnectCause
import android.telecom.TelecomManager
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
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SecondaryCallInfo
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipCallStatsSnapshot
import org.evensteven.phone.model.SipLineDescriptor
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.model.UnifiedCallState
import org.evensteven.phone.routing.AndroidEmergencyDetector
import org.evensteven.phone.routing.CallRouter
import org.evensteven.phone.routing.ListTapDecision
import org.evensteven.phone.routing.RouteDecision
import org.evensteven.phone.routing.RouteError
import org.evensteven.phone.routing.RouteResult
import org.evensteven.phone.routing.TapSource
import org.evensteven.phone.sip.SipEngine
import org.evensteven.phone.sip.VoipEngineListener
import org.evensteven.phone.telecom.CellularCallManager
import org.evensteven.phone.telecom.SipTelecomHelper
import org.evensteven.phone.telecom.VoipConnection
import org.evensteven.phone.ui.incall.InCallActivity
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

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
        onCellularIncomingWhileSipActive = { pauseActiveSipCallIfAny() }
    )

    private var engine: SipEngine? = null
    private var engineInitError: String? = null

    /** Thread key currently open in the foreground UI (suppresses redundant notifications for that thread). */
    @Volatile
    var activeMessageThreadKey: String? = null

    private val sipConnections = HashMap<String, VoipConnection>()
    private var incomingSipUiShownForCallId: String? = null

    private data class PendingSipOutgoing(
        val number: String,
        val accountId: String,
        val displayName: String,
        val withVideo: Boolean = false,
        val createdAtMs: Long = System.currentTimeMillis()
    )
    private val pendingSipOutgoing = HashMap<String, PendingSipOutgoing>()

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
        simRepository.sims,
        sipAccountRepository.accounts,
        _accountStatuses
    ) { sims, sipAccounts, statuses ->
        val sipDescriptors = sipAccounts.map { acc ->
            val st = statuses[acc.id]
            SipLineDescriptor(
                accountId = acc.id,
                displayName = acc.displayName,
                username = acc.username,
                domain = acc.domain,
                enabled = acc.enabled,
                registrationState = st?.state ?: RegistrationState.UNREGISTERED,
                registrationDetail = st?.detail.orEmpty()
            )
        }
        AvailableLinesSnapshot(sims = sims, sips = sipDescriptors)
    }.stateIn(
        scope = scope,
        started = SharingStarted.Eagerly,
        initialValue = AvailableLinesSnapshot(emptyList(), emptyList())
    )

    val callState: StateFlow<UnifiedCallState> = combine(
        cellularCallManager.snapshot,
        _sipActiveCall
    ) { cellSnap, sipCall ->
        val cellPrimary = cellSnap.primary
        val cellSecondary = cellSnap.secondary
        when {
            cellPrimary != null && sipCall != null -> {
                // Prioritize incoming call first, otherwise cellular primary with SIP shown as secondary
                if (sipCall.phase == CallPhase.INCOMING && cellPrimary.phase != CallPhase.INCOMING) {
                    UnifiedCallState(
                        primaryCall = sipCall,
                        secondaryCall = SecondaryCallInfo(
                            callId = cellPrimary.callId,
                            transportType = CallTransportType.CELLULAR,
                            remoteName = cellPrimary.remoteName,
                            remoteNumber = cellPrimary.remoteNumber,
                            phase = cellPrimary.phase,
                            lineLabel = cellPrimary.lineLabel
                        )
                    )
                } else {
                    UnifiedCallState(
                        primaryCall = cellPrimary,
                        secondaryCall = SecondaryCallInfo(
                            callId = sipCall.callId,
                            transportType = CallTransportType.SIP,
                            remoteName = sipCall.remoteName,
                            remoteNumber = sipCall.remoteNumber,
                            phase = sipCall.phase,
                            lineLabel = sipCall.lineLabel
                        )
                    )
                }
            }
            cellPrimary != null -> UnifiedCallState(primaryCall = cellPrimary, secondaryCall = cellSecondary)
            sipCall != null -> UnifiedCallState(primaryCall = sipCall, secondaryCall = null)
            else -> UnifiedCallState()
        }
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
                val validated = CallRouter.validateSelectedLine(
                    current = cfg.selectedLineId,
                    lines = lines,
                    hasEverSelectedLine = cfg.hasEverSelectedLine
                )
                if (validated != cfg.selectedLineId) {
                    settingsRepository.setSelectedLine(validated, markAsUserChosen = false)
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
    fun currentLinesSnapshot(): AvailableLinesSnapshot {
        val sims = simRepository.sims.value
        val sipAccounts = sipAccountRepository.accounts.value
        val statuses = _accountStatuses.value
        val sipDescriptors = sipAccounts.map { acc ->
            val st = statuses[acc.id]
            SipLineDescriptor(
                accountId = acc.id,
                displayName = acc.displayName,
                username = acc.username,
                domain = acc.domain,
                enabled = acc.enabled,
                registrationState = st?.state ?: RegistrationState.UNREGISTERED,
                registrationDetail = st?.detail.orEmpty()
            )
        }
        return AvailableLinesSnapshot(sims = sims, sips = sipDescriptors)
    }

    fun resolveListTap(source: TapSource): ListTapDecision {
        simRepository.refreshSims()
        val cfg = settingsRepository.current
        return CallRouter.resolveListTap(
            source = source,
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
        val dedupeKey = "${rawNumber.trim()}|${requestedLine?.storageKey.orEmpty()}|$withVideo"
        if (dedupeKey == lastPlacedKey && (now - lastPlacedAtMs) < 800L) {
            return CallPlacementResult.Placed
        }

        simRepository.refreshSims()
        val lines = currentLinesSnapshot()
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
                onSipLog("STRICT ROUTE BLOCKED: $msg")
                _lastStrictError.value = msg
                CallPlacementResult.Blocked(msg)
            }

            is RouteResult.Proceed -> {
                val placedResult = executeDecision(result.decision, displayName, withVideo)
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

                // Re-verify the exact PhoneAccountHandle right before dialing (zero fallback)
                val handle = simRepository.findHandle(decision.sim.id)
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
                val now = System.currentTimeMillis()
                pendingSipOutgoing.entries.removeAll { now - it.value.createdAtMs > 10_000L }

                if (_sipActiveCall.value != null || pendingSipOutgoing.isNotEmpty()) {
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
                    onSipLog("Local PBX mode: direct SIP INVITE (Telecom bypassed for ${decision.target})")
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

                val requestId = UUID.randomUUID().toString()
                pendingSipOutgoing[requestId] = PendingSipOutgoing(
                    number = decision.target,
                    accountId = decision.accountId,
                    displayName = effectiveDisplayName,
                    withVideo = withVideo,
                    createdAtMs = now
                )

                val placedInTelecom = sipTelecomHelper.placeOutgoingSipCall(
                    requestId = requestId,
                    number = decision.target,
                    accountId = decision.accountId,
                    displayName = effectiveDisplayName
                )
                if (!placedInTelecom) {
                    pendingSipOutgoing.remove(requestId)
                    val started = initiateSipOutgoing(
                        conn = null,
                        number = decision.target,
                        accountId = decision.accountId,
                        displayName = effectiveDisplayName,
                        withVideo = withVideo
                    )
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
        val targetTransport = transportHint ?: resolveTransport(callId) ?: return
        when (targetTransport) {
            CallTransportType.CELLULAR -> cellularCallManager.answer(callId)
            CallTransportType.SIP -> {
                val id = callId ?: _sipActiveCall.value?.callId ?: return
                answerSipCall(id, withVideo = withVideo)
            }
        }
    }

    fun declineCurrentOrById(callId: String? = null, transportHint: CallTransportType? = null) {
        val targetTransport = transportHint ?: resolveTransport(callId) ?: return
        when (targetTransport) {
            CallTransportType.CELLULAR -> cellularCallManager.decline(callId)
            CallTransportType.SIP -> {
                val id = callId ?: _sipActiveCall.value?.callId ?: return
                declineSipCall(id)
            }
        }
    }

    fun hangupCurrentOrById(callId: String? = null, transportHint: CallTransportType? = null) {
        val targetTransport = transportHint ?: resolveTransport(callId) ?: return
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
        if (primary.transportType == CallTransportType.CELLULAR &&
            secondary.transportType == CallTransportType.CELLULAR
        ) {
            cellularCallManager.swapCalls()
        } else if (primary.transportType == CallTransportType.CELLULAR &&
            secondary.transportType == CallTransportType.SIP
        ) {
            cellularCallManager.toggleHold()
            setSipHold(secondary.callId, false)
        } else if (primary.transportType == CallTransportType.SIP &&
            secondary.transportType == CallTransportType.CELLULAR
        ) {
            setSipHold(primary.callId, true)
            cellularCallManager.toggleHold()
        }
    }

    fun mergeConference() {
        val primary = callState.value.primaryCall ?: return
        if (primary.transportType == CallTransportType.CELLULAR) {
            cellularCallManager.mergeConference()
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
        val primary = callState.value.primaryCall ?: return
        when (primary.transportType) {
            CallTransportType.CELLULAR -> cellularCallManager.sendDtmf(digit)
            CallTransportType.SIP -> sendSipDtmf(primary.callId, digit)
        }
    }

    private fun resolveTransport(callId: String?): CallTransportType? {
        if (callId != null) {
            if (_sipActiveCall.value?.callId == callId) return CallTransportType.SIP
            if (cellularCallManager.snapshot.value.primary?.callId == callId ||
                cellularCallManager.snapshot.value.secondary?.callId == callId
            ) return CallTransportType.CELLULAR
        }
        return callState.value.primaryCall?.transportType
    }

    // ---------------------------------------------------------------- SIP Engine Management

    private fun ensureEngine(): SipEngine? {
        engine?.let { return it }
        return try {
            createSipEngine(this).also {
                engine = it
                engineInitError = null
                val savedCodecs = settingsRepository.current.audioCodecPreferences
                if (savedCodecs.isNotEmpty()) {
                    it.applyAudioCodecPreferences(savedCodecs)
                }
            }
        } catch (t: Throwable) {
            val err = "${t.javaClass.simpleName}: ${t.message}"
            engineInitError = err
            onSipLog("Engine init error: $err")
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
            ?: return VoipMessageSendResult.Failed(appContext.getString(R.string.route_err_sip_missing))
        if (!account.enabled) {
            return VoipMessageSendResult.Failed(
                appContext.getString(R.string.route_err_sip_disabled, account.effectiveLabel)
            )
        }
        val status = _accountStatuses.value[accountId]
        if (status?.state != RegistrationState.REGISTERED) {
            val stateLabel = appContext.getString((status?.state ?: RegistrationState.UNREGISTERED).labelRes)
            val detailSuffix = if (!status?.detail.isNullOrBlank()) " — ${status!!.detail}" else ""
            return VoipMessageSendResult.Failed(
                appContext.getString(R.string.route_err_sip_offline, account.effectiveLabel, "$stateLabel$detailSuffix")
            )
        }

        val eng = ensureEngine()
            ?: return VoipMessageSendResult.Failed(engineInitError ?: appContext.getString(R.string.route_err_sip_engine))
        val canonicalRemote = VoipMessageRepository.canonicalizeRemoteAddress(cleanTarget, account.domain)
        val canonicalThreadKey = VoipMessageRepository.threadKeyOf(accountId, canonicalRemote, account.domain)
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
            val stateLabel = appContext.getString((status.state).labelRes)
            val err = appContext.getString(R.string.route_err_sip_offline, account.effectiveLabel, stateLabel)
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

    fun onSipOutgoingConnectionCreated(
        requestId: String,
        conn: VoipConnection,
        number: String,
        accountId: String,
        displayName: String
    ) {
        val pending = pendingSipOutgoing.remove(requestId)
        val exactNumber = pending?.number ?: number
        val exactAccountId = pending?.accountId ?: accountId
        val exactName = pending?.displayName ?: displayName
        val withVideo = pending?.withVideo ?: false

        val started = initiateSipOutgoing(conn, exactNumber, exactAccountId, exactName, withVideo)
        if (!started) {
            conn.markDisconnected(DisconnectCause.ERROR)
            _lastStrictError.value = appContext.getString(R.string.route_err_sip_engine)
        }
    }

    fun onSipTelecomOutgoingRejected(requestId: String) {
        val pending = pendingSipOutgoing.remove(requestId) ?: return
        onSipLog("Telecom rejected self-managed SIP call, dialing strictly via the selected SIP engine")
        val started = initiateSipOutgoing(
            conn = null,
            number = pending.number,
            accountId = pending.accountId,
            displayName = pending.displayName,
            withVideo = pending.withVideo
        )
        if (!started) {
            _lastStrictError.value = appContext.getString(R.string.route_err_sip_engine)
        }
    }

    private fun initiateSipOutgoing(
        conn: VoipConnection?,
        number: String,
        accountId: String,
        displayName: String,
        withVideo: Boolean = false
    ): Boolean {
        if (_sipActiveCall.value != null) {
            conn?.markDisconnected(DisconnectCause.BUSY)
            return false
        }
        // STRICT: exact accountId lookup ONLY — zero fallback to any other account
        val account = sipAccountRepository.getAccount(accountId)?.takeIf { it.enabled }
        val eng = ensureEngine()
        if (account == null || eng == null) {
            conn?.markDisconnected(DisconnectCause.ERROR)
            return false
        }
        val canVideo = withVideo &&
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val key = eng.makeCall(account.id, number, withVideo = canVideo)
        if (key == null) {
            conn?.markDisconnected(DisconnectCause.ERROR)
            return false
        }
        if (conn != null) {
            conn.sipCallId = key
            sipConnections[key] = conn
        }

        _sipActiveCall.value = UnifiedCallInfo(
            callId = key,
            transportType = CallTransportType.SIP,
            lineId = CallLineId.Sip(account.id),
            lineLabel = account.effectiveLabel,
            remoteNumber = number,
            remoteName = displayName,
            isIncoming = false,
            phase = CallPhase.DIALING,
            audioRoute = eng.currentRoute(key) ?: AudioRoute.EARPIECE,
            availableRoutes = eng.availableRoutes(),
            detailBadge = account.transport.label,
            mediaEncryption = account.mediaEncryption,
            isVideoCall = canVideo,
            localVideoEnabled = canVideo,
            canSwitchCamera = eng.canSwitchCamera()
        )
        CustomRingbackManager.startIfEnabled(appContext, settingsRepository)
        launchInCallActivity()
        return true
    }

    fun onSipIncomingConnectionCreated(callId: String, conn: VoipConnection) {
        val current = _sipActiveCall.value
        if (callId.isBlank() || current?.callId != callId || current.phase != CallPhase.INCOMING ||
            conn.sipCallId != callId || !conn.isIncoming || current.lineId != CallLineId.Sip(conn.accountId)
        ) {
            conn.markDisconnected(DisconnectCause.ERROR)
            return
        }
        val existing = sipConnections.putIfAbsent(callId, conn)
        if (existing != null && existing !== conn) conn.markDisconnected(DisconnectCause.ERROR)
    }

    internal fun ownsSipConnection(conn: VoipConnection): Boolean =
        sipConnections.ownsSipConnection(_sipActiveCall.value?.callId, conn.sipCallId, conn)

    fun showSipIncomingCallUi(callId: String) {
        if (callId.isBlank() || incomingSipUiShownForCallId == callId) return
        val info = _sipActiveCall.value ?: return
        if (info.callId != callId || info.phase != CallPhase.INCOMING) return
        incomingSipUiShownForCallId = callId
        SipForegroundService.showIncomingCallNotification(appContext, info)
        launchInCallActivity()
    }

    // ---------------------------------------------------------------- SIP Call Control

    fun answerSipCall(callId: String, withVideo: Boolean = false) {
        val info = _sipActiveCall.value ?: return
        if (info.callId != callId || info.phase != CallPhase.INCOMING) return
        val canVideo = withVideo &&
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        glyphManager.stop()
        val updated = info.copy(
            phase = CallPhase.CONNECTING,
            isVideoCall = canVideo,
            localVideoEnabled = canVideo,
            incomingVideoOffer = false
        )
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
        val next = !info.localVideoEnabled
        if (next && ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        engine?.setVideoEnabled(info.callId, next)
        val updated = info.copy(
            localVideoEnabled = next,
            isVideoCall = next || info.remoteVideoEnabled,
            incomingVideoOffer = false
        )
        _sipActiveCall.value = updated
        if (next && info.audioRoute == AudioRoute.EARPIECE) {
            selectSipAudioRoute(AudioRoute.SPEAKER)
        }
        SipForegroundService.showOngoingCallNotification(appContext, updated)
    }

    fun respondToRemoteVideoUpgrade(accept: Boolean) {
        val info = _sipActiveCall.value ?: return
        val canAccept = accept &&
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        engine?.respondToRemoteVideoUpgrade(info.callId, canAccept)
        val updated = info.copy(
            incomingVideoOffer = false,
            localVideoEnabled = canAccept,
            isVideoCall = canAccept
        )
        _sipActiveCall.value = updated
        if (canAccept && info.audioRoute == AudioRoute.EARPIECE) {
            selectSipAudioRoute(AudioRoute.SPEAKER)
        }
        SipForegroundService.showOngoingCallNotification(appContext, updated)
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
        if (cellPhase != CallPhase.DIALING && cellPhase != CallPhase.CONNECTING) {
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
        val next = !info.isMuted
        engine?.setMute(next)
        _sipActiveCall.value = info.copy(isMuted = next)
    }

    fun setSipHold(callId: String, hold: Boolean) {
        val info = _sipActiveCall.value ?: return
        if (info.callId != callId) return
        engine?.setHold(callId, hold)
        if (hold) sipConnections[callId]?.setOnHold() else sipConnections[callId]?.setActive()
        _sipActiveCall.value = info.copy(
            isOnHold = hold,
            phase = if (hold) CallPhase.ON_HOLD else CallPhase.ACTIVE
        )
    }

    private fun pauseActiveSipCallIfAny() {
        val sip = _sipActiveCall.value ?: return
        if (sip.phase == CallPhase.ACTIVE && !sip.isOnHold) {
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
        engine?.sendDtmf(callId, digit)
    }

    fun onSipAudioRouteUpdated(current: AudioRoute, available: Set<AudioRoute>) {
        val info = _sipActiveCall.value ?: return
        engine?.setAudioRoute(info.callId, current)
        val engRoutes = engine?.availableRoutes().orEmpty()
        _sipActiveCall.value = info.copy(audioRoute = current, availableRoutes = available + engRoutes)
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
        hasVideoOffer: Boolean
    ) {
        if (_sipActiveCall.value != null) {
            engine?.decline(callKey, busy = true)
            return
        }
        val account = sipAccountRepository.getAccount(accountId)
        val callInfo = UnifiedCallInfo(
            callId = callKey,
            transportType = CallTransportType.SIP,
            lineId = if (accountId.isNotBlank()) CallLineId.Sip(accountId) else null,
            lineLabel = account?.effectiveLabel ?: "SIP",
            remoteNumber = number,
            remoteName = name.ifBlank { number },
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
        onSipLog("Incoming SIP $number (video=$hasVideoOffer, telecom=$reported)")
    }

    override fun onCallRinging(callKey: String, earlyMedia: Boolean) {
        val info = _sipActiveCall.value ?: return
        if (info.callId != callKey) return
        if (earlyMedia) {
            // Remote PBX is playing early media audio; stop local custom ringback to prevent clash
            CustomRingbackManager.stop()
        }
        if (info.phase == CallPhase.DIALING) {
            _sipActiveCall.value = info.copy(phase = CallPhase.RINGING)
        }
    }

    override fun onCallConnected(callKey: String, codecName: String) {
        val info = _sipActiveCall.value ?: return
        if (info.callId != callKey) return
        CustomRingbackManager.stop()
        glyphManager.onCallConnected(settingsRepository.isNothingGlyphEnabled())
        sipConnections[callKey]?.setActive()
        val updated = info.copy(
            phase = CallPhase.ACTIVE,
            connectedAtMs = System.currentTimeMillis(),
            detailBadge = codecName,
            audioRoute = engine?.currentRoute(callKey) ?: info.audioRoute,
            availableRoutes = engine?.availableRoutes() ?: info.availableRoutes
        )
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

        val durationSec = if (info.connectedAtMs > 0L) {
            ((System.currentTimeMillis() - info.connectedAtMs) / 1000L).coerceAtLeast(0L)
        } else 0L

        val direction = when {
            info.isIncoming && info.connectedAtMs == 0L -> CallDirection.MISSED
            info.isIncoming -> CallDirection.INCOMING
            else -> CallDirection.OUTGOING
        }

        if (direction == CallDirection.MISSED) {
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
            direction = direction,
            timestampMs = System.currentTimeMillis(),
            durationSec = durationSec
        )
        clearSipActiveCall(callKey)
    }

    override fun onRemoteHoldChanged(callKey: String, onHold: Boolean) {
        val info = _sipActiveCall.value ?: return
        if (info.callId == callKey) {
            _sipActiveCall.value = info.copy(
                isOnHold = onHold,
                phase = if (onHold) CallPhase.ON_HOLD else CallPhase.ACTIVE
            )
        }
    }

    override fun onCallEncryptionChanged(
        callKey: String,
        encryption: SipMediaEncryption,
        verified: Boolean,
        sasToken: String
    ) {
        val info = _sipActiveCall.value ?: return
        if (info.callId != callKey) return
        _sipActiveCall.value = info.copy(
            mediaEncryption = encryption,
            encryptionVerified = verified,
            zrtpSasToken = sasToken
        )
    }

    override fun onCallVideoStateChanged(
        callKey: String,
        localVideoEnabled: Boolean,
        remoteVideoEnabled: Boolean,
        incomingVideoOffer: Boolean,
        canSwitchCamera: Boolean
    ) {
        val info = _sipActiveCall.value ?: return
        if (info.callId != callKey) return
        val wasVideo = info.isVideoCall
        val nowVideo = localVideoEnabled || remoteVideoEnabled
        val updated = info.copy(
            isVideoCall = nowVideo,
            localVideoEnabled = localVideoEnabled,
            remoteVideoEnabled = remoteVideoEnabled,
            incomingVideoOffer = incomingVideoOffer,
            canSwitchCamera = canSwitchCamera
        )
        _sipActiveCall.value = updated
        if (nowVideo && !wasVideo && info.audioRoute == AudioRoute.EARPIECE) {
            selectSipAudioRoute(AudioRoute.SPEAKER)
        }
        if (nowVideo != wasVideo) {
            SipForegroundService.showOngoingCallNotification(appContext, updated)
        }
    }

    override fun onAudioDevicesChanged() {
        val info = _sipActiveCall.value ?: return
        _sipActiveCall.value = info.copy(
            audioRoute = engine?.currentRoute(info.callId) ?: info.audioRoute,
            availableRoutes = engine?.availableRoutes() ?: info.availableRoutes
        )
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
        if (incomingSipUiShownForCallId == callKey) {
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
        runCatching {
            val intent = Intent(appContext, InCallActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            appContext.startActivity(intent)
        }
    }
}
