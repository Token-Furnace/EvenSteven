package org.evensteven.phone.sip

import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.VideoFailure
import org.evensteven.phone.model.VoipMessageStatus

/**
 * Listener invalidation wrapper (issue #46, fix C).
 *
 * Forwards every [VoipEngineListener] callback to [delegate] only
 * while [isCurrent] is true; once the owning engine instance is no
 * longer current, every callback is dropped silently (no log: a
 * dropped callback must never mutate replacement state or spam the
 * replacement's log stream). [isCurrent] is evaluated per callback,
 * never cached at construction.
 *
 * Wiring (#46 fix D, landed): `UnifiedCallCoordinator.ensureEngine`
 * captures the constructed engine instance per construction and passes
 * `EngineBinding(this) { engine === createdInstance }` to the factory
 * instead of the coordinator itself, following the identity precedent
 * in `requestSipEnd`. `disposeEngine` nulls the coordinator-held engine
 * reference only after the old engine's shutdown returned true, which
 * is what invalidates this binding.
 *
 * Shutdown ordering requirement: a binding must be invalidated only
 * AFTER the old engine's [SipEngine.shutdown] has returned true, so
 * the legitimate final onCallEnded emitted while shutdown terminates
 * calls still flows to the delegate. Invalidating first would
 * swallow those final ends.
 */
class EngineBinding(
    private val delegate: VoipEngineListener,
    private val isCurrent: () -> Boolean,
) : VoipEngineListener {

    override fun onRegistrationChanged(status: AccountStatus) {
        if (isCurrent()) delegate.onRegistrationChanged(status)
    }

    override fun onIncomingCall(
        callKey: String,
        accountId: String,
        number: String,
        name: String,
        hasVideoOffer: Boolean,
        hasDisplayName: Boolean,
        accountSnapshot: IncomingAccountSnapshot?,
    ) {
        if (isCurrent()) {
            delegate.onIncomingCall(
                callKey, accountId, number, name, hasVideoOffer, hasDisplayName, accountSnapshot
            )
        }
    }

    override fun onIncomingRejected(
        callKey: String,
        number: String,
        name: String,
        tier: String,
        candidates: Int,
    ) {
        if (isCurrent()) {
            delegate.onIncomingRejected(callKey, number, name, tier, candidates)
        }
    }

    // #1371: forward the refused-before-notify report; without this override the
    // interface default no-op would swallow it and the coordinator hook would
    // never run in production (EngineBinding is what ensureEngine passes).
    override fun onIncomingCallRefusedBeforeNotify(
        callId: String,
        accountId: String,
        number: String,
        name: String,
        hasDisplayName: Boolean,
        accountSnapshot: IncomingAccountSnapshot?,
    ) {
        if (isCurrent()) {
            delegate.onIncomingCallRefusedBeforeNotify(
                callId, accountId, number, name, hasDisplayName, accountSnapshot
            )
        }
    }

    // #1371: forward the suppressed-incoming report; without this override the
    // interface default no-op would swallow it and the coordinator hook would
    // never run in production (EngineBinding is what ensureEngine passes).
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
        if (isCurrent()) {
            delegate.onIncomingCallSuppressed(
                callKey, accountId, number, name, hasVideoOffer, hasDisplayName,
                accountSnapshot, reason
            )
        }
    }

    override fun onCallRinging(callKey: String, earlyMedia: Boolean) {
        if (isCurrent()) delegate.onCallRinging(callKey, earlyMedia)
    }

    override fun onCallConnected(callKey: String, codecName: String) {
        if (isCurrent()) delegate.onCallConnected(callKey, codecName)
    }

    override fun onCallEnded(callKey: String, reason: String) {
        if (isCurrent()) delegate.onCallEnded(callKey, reason)
    }

    override fun onRemoteHoldChanged(callKey: String, onHold: Boolean) {
        if (isCurrent()) delegate.onRemoteHoldChanged(callKey, onHold)
    }

    override fun onSipLocalHoldChanged(callKey: String, onHold: Boolean) {
        if (isCurrent()) delegate.onSipLocalHoldChanged(callKey, onHold)
    }

    override fun onSipHoldNotEnded(callKey: String) {
        if (isCurrent()) delegate.onSipHoldNotEnded(callKey)
    }

    override fun onCallEncryptionChanged(
        callKey: String,
        encryption: SipMediaEncryption,
        verified: Boolean,
        sasToken: String,
    ) {
        if (isCurrent()) delegate.onCallEncryptionChanged(callKey, encryption, verified, sasToken)
    }

    override fun onCallVideoStateChanged(
        callKey: String,
        localVideoEnabled: Boolean,
        remoteVideoEnabled: Boolean,
        incomingVideoOffer: Boolean,
        canSwitchCamera: Boolean,
        codecName: String,
    ) {
        if (isCurrent()) {
            delegate.onCallVideoStateChanged(
                callKey, localVideoEnabled, remoteVideoEnabled, incomingVideoOffer, canSwitchCamera, codecName,
            )
        }
    }

    override fun onSipVideoUpgradeRejected(callKey: String, reason: String) {
        if (isCurrent()) delegate.onSipVideoUpgradeRejected(callKey, reason)
    }

    override fun onSipCameraNotWorking(callKey: String) {
        if (isCurrent()) delegate.onSipCameraNotWorking(callKey)
    }

    override fun onSipVideoDisplayError(callKey: String) {
        if (isCurrent()) delegate.onSipVideoDisplayError(callKey)
    }

    override fun onSipVideoUnavailable(callKey: String, failure: VideoFailure) {
        if (isCurrent()) delegate.onSipVideoUnavailable(callKey, failure)
    }

    override fun onAudioDevicesChanged() {
        if (isCurrent()) delegate.onAudioDevicesChanged()
    }

    override fun onAudioRouteReported(
        callKey: String,
        requested: AudioRoute,
        playback: AudioRoute?,
        capture: AudioRoute?,
    ) {
        if (isCurrent()) delegate.onAudioRouteReported(callKey, requested, playback, capture)
    }

    override fun onSipLog(line: String) {
        if (isCurrent()) delegate.onSipLog(line)
    }

    override fun onCallTransactionsIdle() {
        if (isCurrent()) delegate.onCallTransactionsIdle()
    }

    override fun onSipMessageReceived(
        accountId: String,
        fromAddress: String,
        fromName: String,
        body: String,
        messageId: String,
    ) {
        if (isCurrent()) delegate.onSipMessageReceived(accountId, fromAddress, fromName, body, messageId)
    }

    override fun onSipMessageStateChanged(
        messageId: String,
        status: VoipMessageStatus,
        errorDetail: String,
    ) {
        if (isCurrent()) delegate.onSipMessageStateChanged(messageId, status, errorDetail)
    }
}
