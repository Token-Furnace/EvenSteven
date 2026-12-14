package org.evensteven.phone.telecom

import android.net.Uri
import android.telecom.CallAudioState
import android.telecom.Connection
import android.telecom.ConnectionRequest
import android.telecom.ConnectionService
import android.telecom.DisconnectCause
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.service.UnifiedCallCoordinator

/**
 * Self-Managed ConnectionService exclusively for EvenSteven SIP calls.
 * Never handles cellular SIM calls.
 */
class VoipConnectionService : ConnectionService() {

    override fun onCreateOutgoingConnection(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest
    ): Connection {
        val extras = request.extras
        val requestId = extras?.getString(SipTelecomHelper.EXTRA_REQUEST_ID).orEmpty()
        val number = extras?.getString(SipTelecomHelper.EXTRA_REMOTE_NUMBER)
            ?: request.address?.schemeSpecificPart.orEmpty()
        val displayName = extras?.getString(SipTelecomHelper.EXTRA_REMOTE_NAME) ?: number
        val accountId = extras?.getString(SipTelecomHelper.EXTRA_SIP_ACCOUNT_ID).orEmpty()

        val conn = VoipConnection(
            sipCallId = null,
            accountId = accountId,
            remoteNumber = number,
            remoteName = displayName,
            isIncoming = false
        ).apply {
            setAddress(
                request.address ?: Uri.fromParts("sip", number, null),
                TelecomManager.PRESENTATION_ALLOWED
            )
            setCallerDisplayName(displayName, TelecomManager.PRESENTATION_ALLOWED)
            setDialing()
        }

        EvenStevenApp.instance.callCoordinator.onSipOutgoingConnectionCreated(
            requestId = requestId,
            conn = conn,
            number = number,
            accountId = accountId,
            displayName = displayName
        )
        return conn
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
            setRinging()
        }

        EvenStevenApp.instance.callCoordinator.onSipIncomingConnectionCreated(callId, conn)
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
    }

    override fun onAnswer() = withOwner { answerSipCall(it) }

    override fun onReject() = withOwner { declineSipCall(it) }

    override fun onDisconnect() = withOwner { hangupSipCall(it) }

    override fun onHold() = withOwner { setSipHold(it, true) }

    override fun onUnhold() = withOwner { setSipHold(it, false) }

    override fun onPlayDtmfTone(c: Char) = withOwner { sendSipDtmf(it, c) }

    @Suppress("DEPRECATION")
    fun switchAudioRoute(route: AudioRoute) {
        val telecomRoute = when (route) {
            AudioRoute.SPEAKER -> CallAudioState.ROUTE_SPEAKER
            AudioRoute.BLUETOOTH -> CallAudioState.ROUTE_BLUETOOTH
            AudioRoute.WIRED_HEADSET -> CallAudioState.ROUTE_WIRED_HEADSET
            AudioRoute.EARPIECE -> CallAudioState.ROUTE_EARPIECE
        }
        setAudioRoute(telecomRoute)
    }

    fun markDisconnected(cause: Int = DisconnectCause.REMOTE) {
        runCatching {
            setDisconnected(DisconnectCause(cause))
            destroy()
        }
    }
}
