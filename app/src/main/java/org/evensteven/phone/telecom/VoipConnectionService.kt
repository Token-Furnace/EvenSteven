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

    override fun onShowIncomingCallUi() {
        EvenStevenApp.instance.callCoordinator.showSipIncomingCallUi(sipCallId.orEmpty())
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onCallAudioStateChanged(state: CallAudioState) {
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

        EvenStevenApp.instance.callCoordinator.onSipAudioRouteUpdated(currentRoute, available)
    }

    override fun onAnswer() {
        setActive()
        sipCallId?.let { EvenStevenApp.instance.callCoordinator.answerSipCall(it) }
    }

    override fun onReject() {
        setDisconnected(DisconnectCause(DisconnectCause.REJECTED))
        destroy()
        sipCallId?.let { EvenStevenApp.instance.callCoordinator.declineSipCall(it) }
    }

    override fun onDisconnect() {
        setDisconnected(DisconnectCause(DisconnectCause.LOCAL))
        destroy()
        sipCallId?.let { EvenStevenApp.instance.callCoordinator.hangupSipCall(it) }
    }

    override fun onHold() {
        setOnHold()
        sipCallId?.let { EvenStevenApp.instance.callCoordinator.setSipHold(it, true) }
    }

    override fun onUnhold() {
        setActive()
        sipCallId?.let { EvenStevenApp.instance.callCoordinator.setSipHold(it, false) }
    }

    override fun onPlayDtmfTone(c: Char) {
        sipCallId?.let { EvenStevenApp.instance.callCoordinator.sendSipDtmf(it, c) }
    }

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
