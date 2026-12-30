package org.evensteven.phone.sip

import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.VideoFailure
import org.evensteven.phone.model.VoipMessageStatus
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pins issue #46 fix C: EngineBinding forwards every listener
 * callback only while its engine instance is current, and drops
 * every callback silently after invalidation. (fireAll exercises the
 * full surface as of #532, incl. onSipVideoUpgradeRejected.)
 */
class EngineBindingTest {

    private class RecordingListener : VoipEngineListener {
        val calls = mutableListOf<String>()

        override fun onRegistrationChanged(status: AccountStatus) {
            calls += "onRegistrationChanged:${status.accountId}:${status.state}"
        }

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
            calls += "onIncomingCall:$callKey:$accountId:$number:$name:$hasVideoOffer:$hasDisplayName:$accountSnapshot" +
                if (addressHidden) ":hidden" else ""
        }

        override fun onIncomingRejected(
            callKey: String,
            number: String,
            name: String,
            tier: String,
            candidates: Int,
        ) {
            calls += "onIncomingRejected:$callKey:$number:$tier:$candidates"
        }

        override fun onIncomingCallRefusedBeforeNotify(
            callId: String,
            accountId: String,
            number: String,
            name: String,
            hasDisplayName: Boolean,
            accountSnapshot: IncomingAccountSnapshot?,
        ) {
            calls += "onIncomingCallRefusedBeforeNotify:$callId:$accountId:$number:$name:$hasDisplayName:$accountSnapshot"
        }

        override fun onIncomingCallSuppressed(
            callKey: String,
            accountId: String,
            number: String,
            name: String,
            hasVideoOffer: Boolean,
            hasDisplayName: Boolean,
            accountSnapshot: IncomingAccountSnapshot?,
            reason: String,
        ) {
            calls += "onIncomingCallSuppressed:$callKey:$accountId:$number:$name:$hasVideoOffer:$hasDisplayName:$accountSnapshot:$reason"
        }

        override fun onCallRinging(callKey: String, earlyMedia: Boolean) {
            calls += "onCallRinging:$callKey:$earlyMedia"
        }

        override fun onCallConnected(callKey: String, codecName: String) {
            calls += "onCallConnected:$callKey:$codecName"
        }

        override fun onCallEnded(callKey: String, reason: String) {
            calls += "onCallEnded:$callKey:$reason"
        }

        override fun onRemoteHoldChanged(callKey: String, onHold: Boolean) {
            calls += "onRemoteHoldChanged:$callKey:$onHold"
        }

        override fun onSipLocalHoldChanged(callKey: String, onHold: Boolean) {
            calls += "onSipLocalHoldChanged:$callKey:$onHold"
        }

        override fun onSipHoldNotEnded(callKey: String) {
            calls += "onSipHoldNotEnded:$callKey"
        }

        override fun onCallEncryptionChanged(
            callKey: String,
            encryption: SipMediaEncryption,
            verified: Boolean,
            sasToken: String,
        ) {
            calls += "onCallEncryptionChanged:$callKey:$encryption:$verified:$sasToken"
        }

        override fun onCallVideoStateChanged(
            callKey: String,
            localVideoEnabled: Boolean,
            remoteVideoEnabled: Boolean,
            incomingVideoOffer: Boolean,
            canSwitchCamera: Boolean,
            codecName: String,
        ) {
            calls += "onCallVideoStateChanged:$callKey:$localVideoEnabled:$remoteVideoEnabled:" +
                "$incomingVideoOffer:$canSwitchCamera:$codecName"
        }

        override fun onSipVideoUpgradeRejected(callKey: String, reason: String) {
            calls += "onSipVideoUpgradeRejected:$callKey:$reason"
        }

        override fun onSipCameraNotWorking(callKey: String) {
            calls += "onSipCameraNotWorking:$callKey"
        }

        override fun onSipVideoDisplayError(callKey: String) {
            calls += "onSipVideoDisplayError:$callKey"
        }

        override fun onSipVideoUnavailable(callKey: String, failure: VideoFailure) {
            calls += "onSipVideoUnavailable:$callKey:$failure"
        }

        override fun onAudioDevicesChanged() {
            calls += "onAudioDevicesChanged"
        }

        override fun onAudioRouteReported(
            callKey: String,
            requested: AudioRoute,
            playback: AudioRoute?,
            capture: AudioRoute?,
        ) {
            calls += "onAudioRouteReported:$callKey:$requested:$playback:$capture"
        }

        override fun onSipLog(line: String) {
            calls += "onSipLog:$line"
        }

        override fun onSipMessageReceived(
            accountId: String,
            fromAddress: String,
            fromName: String,
            body: String,
            messageId: String,
        ) {
            calls += "onSipMessageReceived:$accountId:$fromAddress:$fromName:$body:$messageId"
        }

        override fun onSipMessageStateChanged(
            messageId: String,
            status: VoipMessageStatus,
            errorDetail: String,
        ) {
            calls += "onSipMessageStateChanged:$messageId:$status:$errorDetail"
        }
    }

    private fun fireAll(binding: VoipEngineListener) {
        binding.onRegistrationChanged(AccountStatus("acc-1", RegistrationState.REGISTERED, "OK"))
        binding.onIncomingCall("key-1", "acc-1", "+15551234", "Bob", hasVideoOffer = true, hasDisplayName = true)
        binding.onIncomingCallRefusedBeforeNotify("call-1371", "acc-1", "+15551234", "Bob", hasDisplayName = true)
        binding.onIncomingCallSuppressed("key-1371", "acc-1", "+15551234", "Bob", hasVideoOffer = true, hasDisplayName = false, accountSnapshot = null, reason = "same_endpoint_different_or_ambiguous_call")
        binding.onCallRinging("key-1", earlyMedia = true)
        binding.onCallConnected("key-1", "opus")
        binding.onCallEnded("key-1", "normal")
        binding.onRemoteHoldChanged("key-1", onHold = true)
        binding.onSipLocalHoldChanged("key-1", onHold = true)
        binding.onSipHoldNotEnded("key-1")
        binding.onCallEncryptionChanged("key-1", SipMediaEncryption.SRTP, verified = true, sasToken = "sas")
        binding.onCallVideoStateChanged("key-1", localVideoEnabled = true, remoteVideoEnabled = false, incomingVideoOffer = true, canSwitchCamera = true)
        binding.onSipVideoUpgradeRejected("key-1", "SIP 488 Not Acceptable Here")
        binding.onSipCameraNotWorking("key-1")
        binding.onSipVideoDisplayError("key-1")
        binding.onSipVideoUnavailable("key-1", VideoFailure.NO_HARDWARE_CODEC)
        binding.onAudioDevicesChanged()
        binding.onAudioRouteReported("key-1", AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH, null)
        binding.onSipLog("a log line")
        binding.onSipMessageReceived("acc-1", "sip:bob@example.com", "Bob", "hello", "msg-1")
        binding.onSipMessageStateChanged("msg-1", VoipMessageStatus.DELIVERED, "")
    }

    private val expectedForwarded = listOf(
        "onRegistrationChanged:acc-1:REGISTERED",
        "onIncomingCall:key-1:acc-1:+15551234:Bob:true:true:null",
        "onIncomingCallRefusedBeforeNotify:call-1371:acc-1:+15551234:Bob:true:null",
        "onIncomingCallSuppressed:key-1371:acc-1:+15551234:Bob:true:false:null:same_endpoint_different_or_ambiguous_call",
        "onCallRinging:key-1:true",
        "onCallConnected:key-1:opus",
        "onCallEnded:key-1:normal",
        "onRemoteHoldChanged:key-1:true",
        "onSipLocalHoldChanged:key-1:true",
        "onSipHoldNotEnded:key-1",
        "onCallEncryptionChanged:key-1:SRTP:true:sas",
        "onCallVideoStateChanged:key-1:true:false:true:true:",
        "onSipVideoUpgradeRejected:key-1:SIP 488 Not Acceptable Here",
        "onSipCameraNotWorking:key-1",
        "onSipVideoDisplayError:key-1",
        "onSipVideoUnavailable:key-1:NO_HARDWARE_CODEC",
        "onAudioDevicesChanged",
        "onAudioRouteReported:key-1:BLUETOOTH:BLUETOOTH:null",
        "onSipLog:a log line",
        "onSipMessageReceived:acc-1:sip:bob@example.com:Bob:hello:msg-1",
        "onSipMessageStateChanged:msg-1:DELIVERED:",
    )

    @Test
    fun forwardsEveryCallbackWhenCurrent() {
        val delegate = RecordingListener()
        val binding = EngineBinding(delegate) { true }
        fireAll(binding)
        assertEquals(expectedForwarded, delegate.calls)
    }

    @Test
    fun dropsEveryCallbackAfterInvalidationIncludingRegistrationIncomingMessageAndLog() {
        val delegate = RecordingListener()
        var current = true
        val binding = EngineBinding(delegate) { current }
        fireAll(binding)
        assertEquals(expectedForwarded, delegate.calls)

        current = false
        fireAll(binding)
        assertEquals(
            "no callback (registration/incoming/message/log included) may reach the delegate after invalidation",
            expectedForwarded,
            delegate.calls,
        )
    }

    @Test
    fun isCurrentIsEvaluatedPerCallbackNotCachedAtConstruction() {
        val delegate = RecordingListener()
        var current = false
        val binding = EngineBinding(delegate) { current }
        fireAll(binding)
        assertEquals(emptyList<String>(), delegate.calls)

        current = true
        fireAll(binding)
        assertEquals(expectedForwarded, delegate.calls)
    }

    // #49: pinned account snapshot must reach the delegate intact, and the
    // visible-refusal callback follows the same current-only rule.

    @Test
    fun hiddenAddressIsForwarded() {
        val delegate = RecordingListener()
        EngineBinding(delegate) { true }.onIncomingCall("key-9", "acc-1", "+15551234", "Bob", addressHidden = true)
        assertEquals(listOf("onIncomingCall:key-9:acc-1:+15551234:Bob:false:false:null:hidden"), delegate.calls)
    }

    @Test
    fun incomingAccountSnapshotIsForwardedIntactWhileCurrent() {
        val delegate = RecordingListener()
        val binding = EngineBinding(delegate) { true }
        val snapshot = IncomingAccountSnapshot(
            lineLabel = "Office", transportLabel = "TLS",
            mediaEncryption = SipMediaEncryption.SRTP, enabledAtPin = true,
        )
        binding.onIncomingCall(
            "key-9", "acc-1", "+15551234", "Bob",
            hasVideoOffer = false, hasDisplayName = false, accountSnapshot = snapshot,
        )
        assertEquals(
            listOf("onIncomingCall:key-9:acc-1:+15551234:Bob:false:false:$snapshot"),
            delegate.calls,
        )
    }

    @Test
    fun incomingRejectedForwardedWhileCurrentDroppedAfterInvalidation() {
        val delegate = RecordingListener()
        var current = true
        val binding = EngineBinding(delegate) { current }
        binding.onIncomingRejected("key-9", "+15551234", "Bob", tier = "ambiguous", candidates = 2)
        assertEquals(listOf("onIncomingRejected:key-9:+15551234:ambiguous:2"), delegate.calls)

        current = false
        binding.onIncomingRejected("key-9", "+15551234", "Bob", tier = "ambiguous", candidates = 2)
        assertEquals(
            "stale-engine refusal must not mutate replacement state",
            listOf("onIncomingRejected:key-9:+15551234:ambiguous:2"),
            delegate.calls,
        )
    }
}
