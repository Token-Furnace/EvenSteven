package org.evensteven.phone.telecom

import android.net.Uri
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

private const val TAG = "VoipConnection"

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
                setCallerDisplayName(pending.displayName, TelecomManager.PRESENTATION_ALLOWED)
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
            setCallerDisplayName(displayName, TelecomManager.PRESENTATION_ALLOWED)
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

class VoipConnection(
    var sipCallId: String?,
    val accountId: String,
    val remoteNumber: String,
    val remoteName: String,
    val isIncoming: Boolean
) : Connection() {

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
        // #599: forward Telecom mute (headset/car/system) to engine + UI.
        // withOwner already scoped this to the owning connection's call id.
        onSipTelecomMuteUpdated(it, state.isMuted)
    }

    override fun onMuteStateChanged(muted: Boolean) = withOwner {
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

    override fun onDisconnect() = withOwner { hangupSipCall(it) }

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
     * the cellular toggle makes (CellularCallManager.toggleMute). Telecom
     * echoes an honored request through onCallAudioStateChanged /
     * onMuteStateChanged; the coordinator's equal-state no-op absorbs the
     * echo so the push cannot toggle-loop.
     */
    fun setMuted(muted: Boolean) {
        if (sipCallId.isNullOrBlank()) return
        runCatching {
            EvenStevenApp.instance.cellularCallManager.inCallService?.setMuted(muted)
        }.onFailure { Log.w(TAG, "setMuted push refused: ${it.message}") }
    }

    /**
     * Issue #532: fills Telecom's disconnect Label/Description/Reason for a
     * remote SIP rejection so the system call UI and call log show the SIP
     * code and phrase instead of an empty `(REMOTE)` cause. The four-argument
     * [DisconnectCause] constructor is API 23+, below this app's minSdk, so
     * no version guard is needed. Callers without text keep the old
     * single-argument behaviour.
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
            setDisconnected(disconnectCause)
            destroy()
        }
    }
}
