package org.evensteven.phone.sip.baresip

import java.util.concurrent.CopyOnWriteArrayList
import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.sip.IncomingAccountSnapshot
import org.evensteven.phone.sip.VoipEngineListener

/** Recording implementation of the real VoipEngineListener. */
class RecordingVoipListener : VoipEngineListener {
    val registrations = CopyOnWriteArrayList<AccountStatus>()
    val incoming = CopyOnWriteArrayList<String>()
    val ringing = CopyOnWriteArrayList<String>()
    val connected = CopyOnWriteArrayList<String>()
    val ended = CopyOnWriteArrayList<String>()
    val remoteHold = CopyOnWriteArrayList<Pair<String, Boolean>>()
    val localHold = CopyOnWriteArrayList<Pair<String, Boolean>>()
    val encryptions = CopyOnWriteArrayList<Triple<String, SipMediaEncryption, Boolean>>()
    val videoStates = CopyOnWriteArrayList<String>()
    val audioDevices = CopyOnWriteArrayList<Unit>()
    val audioRouteReports = CopyOnWriteArrayList<String>()
    val logs = CopyOnWriteArrayList<String>()
    val messages = CopyOnWriteArrayList<String>()
    val messageStates = CopyOnWriteArrayList<String>()

    override fun onRegistrationChanged(status: AccountStatus) {
        registrations += status
    }

    val incomingSnapshots = CopyOnWriteArrayList<IncomingAccountSnapshot?>()
    val incomingHidden = mutableListOf<Boolean>()
    val rejected = CopyOnWriteArrayList<String>()

    override fun onIncomingCall(
        callKey: String,
        accountId: String,
        number: String,
        name: String,
        hasVideoOffer: Boolean,
        hasDisplayName: Boolean,
        accountSnapshot: IncomingAccountSnapshot?,
        addressHidden: Boolean,
    ) {
        incoming += "$callKey:$accountId:$number:$name:$hasVideoOffer"
        incomingSnapshots += accountSnapshot
        incomingHidden += addressHidden
    }

    override fun onIncomingRejected(
        callKey: String,
        number: String,
        name: String,
        tier: String,
        candidates: Int,
    ) {
        rejected += "$callKey:$number:$tier:$candidates"
    }

    override fun onCallRinging(callKey: String, earlyMedia: Boolean) {
        ringing += "$callKey:$earlyMedia"
    }

    override fun onCallConnected(callKey: String, codecName: String) {
        connected += "$callKey:$codecName"
    }

    override fun onCallEnded(callKey: String, reason: String) {
        ended += "$callKey:$reason"
    }

    override fun onRemoteHoldChanged(callKey: String, onHold: Boolean) {
        remoteHold += callKey to onHold
    }

    override fun onSipLocalHoldChanged(callKey: String, onHold: Boolean) {
        localHold += callKey to onHold
    }

    override fun onCallEncryptionChanged(
        callKey: String,
        encryption: SipMediaEncryption,
        verified: Boolean,
        sasToken: String,
    ) {
        encryptions += Triple(callKey, encryption, verified)
    }

    override fun onCallVideoStateChanged(
        callKey: String,
        localVideoEnabled: Boolean,
        remoteVideoEnabled: Boolean,
        incomingVideoOffer: Boolean,
        canSwitchCamera: Boolean,
        codecName: String,
    ) {
        videoStates += "$callKey:$localVideoEnabled:$remoteVideoEnabled:$incomingVideoOffer:$canSwitchCamera:$codecName"
    }

    override fun onAudioDevicesChanged() {
        audioDevices += Unit
    }

    override fun onAudioRouteReported(
        callKey: String,
        requested: AudioRoute,
        playback: AudioRoute?,
        capture: AudioRoute?,
    ) {
        audioRouteReports += "$callKey:$requested:$playback:$capture"
    }

    override fun onSipLog(line: String) {
        logs += line
    }

    override fun onSipMessageReceived(
        accountId: String,
        fromAddress: String,
        fromName: String,
        body: String,
        messageId: String,
    ) {
        messages += "$accountId:$fromAddress:$fromName:$body:$messageId"
    }

    override fun onSipMessageStateChanged(
        messageId: String,
        status: VoipMessageStatus,
        errorDetail: String,
    ) {
        messageStates += "$messageId:$status:$errorDetail"
    }

    val videoUpgradeRejections = CopyOnWriteArrayList<String>()

    override fun onSipVideoUpgradeRejected(callKey: String, reason: String) {
        videoUpgradeRejections += "$callKey:$reason"
    }
}
