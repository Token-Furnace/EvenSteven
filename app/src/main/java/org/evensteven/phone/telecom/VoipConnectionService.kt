package org.evensteven.phone.telecom

import android.net.Uri
import android.os.Build
import android.telecom.CallAudioState
import android.telecom.Connection
import android.telecom.ConnectionRequest
import android.telecom.ConnectionService
import android.telecom.DisconnectCause
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.util.Log
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.service.UnifiedCallCoordinator
import org.evensteven.phone.sip.CauseChain

private const val TAG = "VoipConnection"

/**
 * #532/#595 R4 Telecom label shape: "SIP <3-digit>", optionally followed by
 * the Q.850 suffix the failure surface emits. Review B1 repair: the Q.850
 * cause is group 2 and is now carried into the chain instead of discarded,
 * so the dialog small line can show "SIP 503 · Q.850 34". Accepts the spec
 * shape ("SIP 503 · Q.850 34"), the older "SIP 603 Q.850 21" family shape,
 * and a legacy "cause=" spelling. RFC 3326 §2: a Reason header may carry
 * `Q.850;cause=<n>`; RFC 3398 §7.2.4.1 maps Q.850 causes to SIP codes, but
 * this only echoes the reported cause in the label - it never derives one.
 */
private val SIP_STATUS_PATTERN =
    Regex("^SIP[ ]([1-6]\\d{2})(?:[ ](?:·[ ])?Q\\.850[ ](?:cause=)?(\\d+))?(?:[ ].*)?$")

/** Values read from the hidden API 34+ getters of the built DisconnectCause. */
private data class HiddenCauseDetails(
    val telephonyCause: Int? = null,
    val preciseCause: Int? = null,
    val imsCode: Int? = null,
    val imsExtra: Int? = null,
    val imsExtraText: String? = null,
    val imsPresent: Boolean = false,
)

/**
 * Self-Managed ConnectionService exclusively for EvenSteven SIP calls.
 * Never handles cellular SIM calls.
 */
class VoipConnectionService : ConnectionService() {

    override fun onCreateOutgoingConnection(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest
    ): Connection {
        val id = request.extras?.getString(SipTelecomHelper.EXTRA_REQUEST_ID).orEmpty()
        return EvenStevenApp.instance.callCoordinator.onSipOutgoingConnectionCreated(id) { pending ->
            VoipConnection(
                sipCallId = null,
                accountId = pending.accountId,
                remoteNumber = pending.number,
                remoteName = pending.displayName,
                isIncoming = false
            ).apply {
                setAddress(SipTelecomHelper.sipAddressOf(pending.number), TelecomManager.PRESENTATION_ALLOWED)
                setCallerDisplayName(CallPeers.telecomName(pending.number, this@VoipConnectionService), TelecomManager.PRESENTATION_ALLOWED)
                setDialing()
            }
        } ?: Connection.createFailedConnection(DisconnectCause(DisconnectCause.ERROR))
    }

    override fun onCreateIncomingConnection(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest
    ): Connection {
        val extras = request.extras
        val callId = extras?.getString(SipTelecomHelper.EXTRA_SIP_CALL_ID).orEmpty()
        val number = extras?.getString(SipTelecomHelper.EXTRA_REMOTE_NUMBER)
            ?: request.address?.schemeSpecificPart.orEmpty()
        val displayName = extras?.getString(SipTelecomHelper.EXTRA_REMOTE_NAME) ?: number
        val accountId = extras?.getString(SipTelecomHelper.EXTRA_SIP_ACCOUNT_ID).orEmpty()

        val conn = VoipConnection(
            sipCallId = callId,
            accountId = accountId,
            remoteNumber = number,
            remoteName = displayName,
            isIncoming = true
        ).apply {
            setAddress(
                request.address ?: Uri.fromParts("sip", number, null),
                TelecomManager.PRESENTATION_ALLOWED
            )
            setCallerDisplayName(CallPeers.telecomName(number, this@VoipConnectionService), TelecomManager.PRESENTATION_ALLOWED)
        }

        if (!EvenStevenApp.instance.callCoordinator.acceptIncomingConnection(callId, conn)) {
            return Connection.createFailedConnection(DisconnectCause(DisconnectCause.ERROR))
        }
        conn.setRinging()
        return conn
    }

    override fun onCreateOutgoingConnectionFailed(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest
    ) {
        val requestId = request.extras?.getString(SipTelecomHelper.EXTRA_REQUEST_ID).orEmpty()
        EvenStevenApp.instance.callCoordinator.onSipTelecomOutgoingRejected(requestId)
    }

    override fun onCreateIncomingConnectionFailed(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest
    ) {
        val callId = request.extras?.getString(SipTelecomHelper.EXTRA_SIP_CALL_ID).orEmpty()
        if (callId.isNotBlank()) {
            EvenStevenApp.instance.callCoordinator.onSipLog("Telecom incoming rejected, using direct SIP UI")
            EvenStevenApp.instance.callCoordinator.showSipIncomingCallUi(callId)
        }
    }
}

private fun hiddenInt(instance: Any, getter: String): Int? =
    runCatching {
        val method = instance.javaClass.methods.firstOrNull {
            it.name == getter && it.parameterCount == 0
        }
        method?.invoke(instance)?.let { value -> (value as? Number)?.toInt() }
    }.getOrNull()

private fun hiddenString(instance: Any, getter: String): String? =
    runCatching {
        val method = instance.javaClass.methods.firstOrNull {
            it.name == getter && it.parameterCount == 0
        }
        method?.invoke(instance) as? String
    }.getOrNull()

/**
 * Reads the hidden API 34+ ImsReasonInfo off the built DisconnectCause.
 * The class itself is not part of the SDK-35 compile stub, so both the
 * container getter and the ImsReasonInfo accessors are reflected; every
 * failure yields nulls (and imsPresent=false) rather than throwing.
 */
private fun hiddenImsReasonInfo(disconnectCause: DisconnectCause): Triple<Int?, Int?, String?>? {
    val imsClass = runCatching { Class.forName("android.telecom.ImsReasonInfo") }.getOrNull()
        ?: return null
    val getter = runCatching {
        DisconnectCause::class.java.methods.firstOrNull {
            it.name == "getImsReasonInfo" && it.parameterCount == 0
        }
    }.getOrNull() ?: return null
    val ims = runCatching { getter.invoke(disconnectCause) }.getOrNull() ?: return null
    return Triple(
        hiddenInt(ims, "getCode"),
        hiddenInt(ims, "getExtraCode"),
        hiddenString(ims, "getExtraMessage"),
    )
}

private fun readHiddenCauseDetails(disconnectCause: DisconnectCause): HiddenCauseDetails {
    // API 34+ only: the hidden telephony/IMS getters do not exist below it.
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return HiddenCauseDetails()
    val ims = hiddenImsReasonInfo(disconnectCause)
    return HiddenCauseDetails(
        telephonyCause = hiddenInt(disconnectCause, "getTelephonyDisconnectCause"),
        preciseCause = hiddenInt(disconnectCause, "getTelephonyPreciseDisconnectCause"),
        imsCode = ims?.first,
        imsExtra = ims?.second,
        imsExtraText = ims?.third,
        imsPresent = ims != null,
    )
}

class VoipConnection(
    var sipCallId: String?,
    val accountId: String,
    val remoteNumber: String,
    val remoteName: String,
    val isIncoming: Boolean
) : Connection() {

    /**
     * #1178 Telecom mute ack for this connection: true only while Telecom has
     * reported muted=true for it after our mute push (reverse sync). Telecom
     * false while this is false must never forward-unmute a muted call; see
     * [org.evensteven.phone.service.SipCallTransitions.shouldApplyTelecomMute].
     * Reset to false when a genuine unmute is applied.
     */
    var telecomAckedMuted: Boolean = false

    /** #833 capture: provisional response codes (180/183) observed app-side for this call, in order, deduped; null when none observed. Set by the coordinator while the call rings. */
    var appRingingCodes: List<Int>? = null

    /** #833 capture: true when 180 Ringing or 183 early media was observed app-side for this call. */
    var appFarSideRang: Boolean = false

    /** #833 90s no-answer capture: true when the app itself ended this unanswered internet call at its ringing limit (coordinator sets it right before the ringing-limit hangup). Stays false for user tap End, own decline and every network/platform end. */
    var appRangLimitEnded: Boolean = false

    /** #1178 Telecom reported muted=true for this connection (ack writer). */
    fun recordTelecomMutedAck() {
        telecomAckedMuted = true
    }

    init {
        connectionProperties = PROPERTY_SELF_MANAGED
        connectionCapabilities = CAPABILITY_HOLD or CAPABILITY_SUPPORT_HOLD or CAPABILITY_MUTE
        audioModeIsVoip = true
    }

    private inline fun withOwner(action: UnifiedCallCoordinator.(String) -> Unit) {
        val id = sipCallId ?: return
        val coordinator = EvenStevenApp.instance.callCoordinator
        if (coordinator.ownsSipConnection(this)) coordinator.action(id)
    }

    override fun onShowIncomingCallUi() = withOwner { showSipIncomingCallUi(it) }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onCallAudioStateChanged(state: CallAudioState) = withOwner {
        val currentRoute = when (state.route) {
            CallAudioState.ROUTE_SPEAKER -> AudioRoute.SPEAKER
            CallAudioState.ROUTE_BLUETOOTH -> AudioRoute.BLUETOOTH
            CallAudioState.ROUTE_WIRED_HEADSET -> AudioRoute.WIRED_HEADSET
            else -> AudioRoute.EARPIECE
        }
        val available = buildSet {
            val mask = state.supportedRouteMask
            if ((mask and CallAudioState.ROUTE_EARPIECE) != 0) add(AudioRoute.EARPIECE)
            if ((mask and CallAudioState.ROUTE_SPEAKER) != 0) add(AudioRoute.SPEAKER)
            if ((mask and CallAudioState.ROUTE_BLUETOOTH) != 0) add(AudioRoute.BLUETOOTH)
            if ((mask and CallAudioState.ROUTE_WIRED_HEADSET) != 0) add(AudioRoute.WIRED_HEADSET)
        }.ifEmpty { setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER) }

        onSipAudioRouteUpdated(currentRoute, available)
        repeatBluetoothAfterQuickReturn(currentRoute, headsetAvailable = AudioRoute.BLUETOOTH in available)
        // #599: forward Telecom mute (headset/car/system) to engine + UI.
        // withOwner already scoped this to the owning connection's call id.
        // #1178 ack writer first: this very callback's muted=true is Telecom's
        // ack, so the forward decision below reads fresh ack state.
        if (state.isMuted) this@VoipConnection.recordTelecomMutedAck()
        onSipTelecomMuteUpdated(it, state.isMuted)
    }

    override fun onMuteStateChanged(muted: Boolean) = withOwner {
        // #1178 ack writer first: muted=true here is Telecom's ack for this
        // connection; the forward below reads fresh ack state.
        if (muted) this@VoipConnection.recordTelecomMutedAck()
        onSipTelecomMuteUpdated(it, muted)
    }

    override fun onAnswer() = withOwner { answerSipCall(it) }

    override fun onReject() = withOwner { declineSipCall(it) }

    /**
     * #844: Telecom asks the self-managed connection to silence its ringer
     * (volume-down or the system call UI). Our ring is app-owned, so stop it.
     */
    override fun onSilence() {
        sipCallId?.let { EvenStevenApp.instance.callCoordinator.onSipRingSilenced(it) }
    }

    override fun onDisconnect() = withOwner {
        // #833 R2: a platform/Telecom-caused disconnect with no app-initiated
        // local end pending is platform-origin; tag it so the silent no-final
        // timeout class is not suppressed by the LOCAL locallyEnded/mediaLost
        // gates. An app hangup already has a LOCAL pending and stays silent.
        val platformEnd = !hasPendingEnd(it)
        hangupSipCall(it, platformEnd = platformEnd)
    }

    override fun onHold() = withOwner { setSipHold(it, true, this@VoipConnection) }

    override fun onUnhold() = withOwner { setSipHold(it, false, this@VoipConnection) }

    override fun onPlayDtmfTone(c: Char) = withOwner { sendSipDtmf(it, c) }

    @Suppress("DEPRECATION")
    fun switchAudioRoute(route: AudioRoute): Boolean {
        val telecomRoute = when (route) {
            AudioRoute.SPEAKER -> CallAudioState.ROUTE_SPEAKER
            AudioRoute.BLUETOOTH -> CallAudioState.ROUTE_BLUETOOTH
            AudioRoute.WIRED_HEADSET -> CallAudioState.ROUTE_WIRED_HEADSET
            AudioRoute.EARPIECE -> CallAudioState.ROUTE_EARPIECE
        }
        if (route == AudioRoute.BLUETOOTH) {
            // #56 slice 7 defense in depth, mirroring CellularCallManager.selectAudioRoute
            // (runCatching around the apply, category-only warning on failure) so a
            // platform SecurityException applying the Bluetooth route can never crash
            // the caller. false tells the coordinator the apply did not happen.
            val result = runCatching { setAudioRoute(telecomRoute) }
            if (result.isFailure) {
                val category = result.exceptionOrNull()?.javaClass?.simpleName ?: "unknown"
                Log.w(TAG, "switchAudioRoute refused category=$category")
                return false
            }
            return true
        }
        setAudioRoute(telecomRoute)
        return true
    }

    /**
     * #599 reverse sync: pushes this call's mute into Telecom so the
     * system/headset UI state agrees with the SIP engine + in-call UI.
     * [android.telecom.Connection] has no setMuted API (javap android-35/36:
     * CAPABILITY_MUTE plus the onMuteStateChanged callback only), so the
     * bound default-dialer InCallService mute request is used — the same push
     * the cellular toggle makes (CellularCallManager.toggleMute).
     *
     * #1178 returns the push result: true only when the bound InCallService
     * accepted the setMuted call; false when this connection has no call id,
     * no InCallService is bound, or the platform refused the request — every
     * refusal logs a loud W (mirroring CellularCallManager.toggleMute's
     * loud-fail philosophy) but never throws into the toggle path. Acceptance
     * is NOT an ack: Telecom honors the request asynchronously, so the caller
     * queries the ack oracle ([telecomAckedMuted] writers) separately. While
     * the push was refused/unbound, Telecom false re-deliveries must not
     * forward-unmute a muted call (#1178 privacy); re-push attempts re-arm the
     * ack path. Telecom echoes an honored request through
     * onCallAudioStateChanged / onMuteStateChanged, which mark
     * [telecomAckedMuted] true for muted=true.
     */
    fun setMuted(muted: Boolean): Boolean {
        if (sipCallId.isNullOrBlank()) {
            Log.w(TAG, "setMuted refused: no sipCallId")
            return false
        }
        val service = EvenStevenApp.instance.cellularCallManager.inCallService
        if (service == null) {
            Log.w(TAG, "setMuted refused: no InCallService bound")
            return false
        }
        val result = runCatching { service.setMuted(muted) }
        if (result.isFailure) {
            Log.w(TAG, "setMuted push refused: ${result.exceptionOrNull()?.message}")
            return false
        }
        return true
    }

    /**
     * Issue #532, layout per #833 (Steve+Shri): fills Telecom's disconnect
     * Label/Description/Reason for a remote SIP rejection instead of an empty
     * `(REMOTE)` cause: label = the code line (`SIP <code>`, + `Q.850 <n>`
     * only when the engine's Reason header carried it), description = the
     * reason phrase exactly as received (bounded; code-only fallback when the
     * phrase is blank), reason = the code line. The SIP `Server` value is
     * never copied, and a locally ended call suppresses the SIP text even
     * when the engine still reports the network's final response for it.
     * The four-argument [DisconnectCause] constructor
     * is API 23+, below this app's minSdk, so no version guard is needed.
     * Callers without text keep the old single-argument behaviour.
     */
    fun markDisconnected(
        cause: Int = DisconnectCause.REMOTE,
        label: CharSequence? = null,
        description: CharSequence? = null,
        reason: String? = null
    ) {
        runCatching {
            val disconnectCause = if (description.isNullOrBlank() && reason.isNullOrBlank()) {
                DisconnectCause(cause)
            } else {
                DisconnectCause(cause, label ?: "", description ?: "", reason.orEmpty())
            }
            // Read-only capture of the built cause BEFORE the platform call.
            // The four-argument constructor never sets telephony/precise/IMS,
            // so the hidden getters carry AOSP's defaults (36/65535/null);
            // the defaulted flags keep verdict mapping from reading 36 as a
            // real cause. The emission below stays the today-shipped #532
            // shape (label/description/reason untouched).
            val hidden = readHiddenCauseDetails(disconnectCause)
            val telecomLabel = disconnectCause.label?.toString()
            // #833 fast-refusal capture: only an outgoing never-connected end carries the
            // app-side ringing evidence (codes + flag) into the chain; answered/incoming
            // ends keep null/false so existing verdicts and pins are untouched.
            val outgoingNeverConnected = !isIncoming &&
                state != Connection.STATE_ACTIVE && state != Connection.STATE_HOLDING
            val chain = CauseChain(
                telecomCode = cause,
                telecomLabel = telecomLabel,
                telecomDescription = disconnectCause.description?.toString(),
                telecomReason = disconnectCause.reason,
                telephonyCause = hidden.telephonyCause,
                preciseCause = hidden.preciseCause,
                imsCode = hidden.imsCode,
                imsExtra = hidden.imsExtra,
                imsExtraText = hidden.imsExtraText,
                sipStatus = telecomLabel
                    ?.let { SIP_STATUS_PATTERN.matchEntire(it)?.groupValues?.getOrNull(1)?.toIntOrNull() },
                // B1: carry the Q.850 cause the label already carries
                // (RFC 3326 §2 echo; never derived from the SIP code).
                sipReasonProtocol = telecomLabel
                    ?.let { SIP_STATUS_PATTERN.matchEntire(it)?.groupValues?.getOrNull(2) }
                    ?.takeIf { it.isNotBlank() }
                    ?.let { "Q.850" },
                sipReasonCause = telecomLabel
                    ?.let { SIP_STATUS_PATTERN.matchEntire(it)?.groupValues?.getOrNull(2)?.toIntOrNull() },
                sipReasonText = null,
                provisionalOnly = false,
                endedAtMs = System.currentTimeMillis(),
                telephonyCauseDefaulted = true,
                preciseCauseDefaulted = true,
                imsAbsent = !hidden.imsPresent,
                // B2: this connection knows its direction, and its state at
                // disconnect says whether it ever connected (ACTIVE/HOLDING).
                isIncoming = isIncoming,
                neverConnected = state != Connection.STATE_ACTIVE && state != Connection.STATE_HOLDING,
                lastProvisionalCodes = appRingingCodes.takeIf { outgoingNeverConnected },
                farSideRang = appFarSideRang && outgoingNeverConnected,
                // #833 90s no-answer: the app's own ringing-limit end carries the
                // flag only for this unanswered internet call; answered, user-cancelled
                // and network ends keep false so the More info line stays scoped.
                appEndedRingingLimit = appRangLimitEnded && outgoingNeverConnected,
            )
            // Ownership gate: filtered connections (blank sipCallId) stay
            // silent, mirroring withOwner. The publish is isolated so a seam
            // failure can never skip setDisconnected/destroy below.
            if (!sipCallId.isNullOrBlank()) {
                runCatching {
                    val coordinator = EvenStevenApp.instance.callCoordinator
                    coordinator.reportCallFailure(chain, sipCallId?.let(coordinator::failedSipCallTarget))
                }.onFailure {
                    Log.w(TAG, "voip_disconnect_cause publish refused: ${it.javaClass.simpleName}")
                }
            }
            // Category-only: never raw label/description/reason text (it can
            // carry peer text and numbers) and never the capture fields.
            Log.i(TAG, "voip_disconnect_cause code=$cause")
            setDisconnected(disconnectCause)
            destroy()
        }
    }
}
