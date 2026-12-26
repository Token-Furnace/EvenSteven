package org.evensteven.phone.sip

import org.evensteven.phone.model.AudioCodecInfo
import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipCallStatsSnapshot
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * #1221 reopen failing-first pin: engines without a capture-reopen seam keep
 * the interface default — a mid-call grant must surface Refused(UNSUPPORTED),
 * never Invoked, so the host keeps the honest Option-B state instead of
 * clearing the notice on grant. RED on base (API absent) -> GREEN with the fix.
 */
class SipEngineReopenDefaultTest {

    private class MinimalEngine : SipEngine {
        override fun getAudioCodecs(): List<AudioCodecInfo> = error("unused: getAudioCodecs")
        override fun applyAudioCodecPreferences(preferences: List<AudioCodecPreference>) =
            error("unused: applyAudioCodecPreferences")
        override fun sendSipMessage(accountId: String, target: String, body: String): String? =
            error("unused: sendSipMessage")
        override fun syncAccounts(list: List<SipAccount>) = error("unused: syncAccounts")
        override fun refreshRegistrations() = error("unused: refreshRegistrations")
        override fun onAppForeground() = error("unused: onAppForeground")
        override fun onNetworkAvailable() = error("unused: onNetworkAvailable")
        override fun onPushWake() = error("unused: onPushWake")
        override fun removeAll() = error("unused: removeAll")
        override fun makeCall(
            accountId: String,
            target: String,
            withVideo: Boolean,
            onCreated: (String) -> Unit,
        ): String? = error("unused: makeCall")
        override fun answer(key: String, withVideo: Boolean) = error("unused: answer")
        override fun setVideoWindows(remoteView: Any?, previewView: Any?) = error("unused: setVideoWindows")
        override fun setVideoEnabled(key: String, enabled: Boolean) = error("unused: setVideoEnabled")
        override fun respondToRemoteVideoUpgrade(key: String, accept: Boolean) =
            error("unused: respondToRemoteVideoUpgrade")
        override fun switchCamera(): Boolean = error("unused: switchCamera")
        override fun canSwitchCamera(): Boolean = error("unused: canSwitchCamera")
        override fun verifyZrtpSas(key: String, verified: Boolean) = error("unused: verifyZrtpSas")
        override fun decline(key: String, busy: Boolean): Boolean = error("unused: decline")
        override fun hangup(key: String): Boolean = error("unused: hangup")
        override fun hasCall(key: String): Boolean = error("unused: hasCall")
        override fun getCallStats(key: String): SipCallStatsSnapshot? = error("unused: getCallStats")
        override fun setMute(muted: Boolean) = error("unused: setMute")
        override fun setHold(key: String, hold: Boolean): Boolean = error("unused: setHold")
        override fun sendDtmf(key: String, digit: Char): Boolean = error("unused: sendDtmf")
        override fun setAudioRoute(key: String?, route: AudioRoute) = error("unused: setAudioRoute")
        override fun availableRoutes(): Set<AudioRoute> = error("unused: availableRoutes")
        override fun currentRoute(key: String?): AudioRoute? = error("unused: currentRoute")
    }

    @Test
    fun defaultEngineRefusesReopenUnsupported() {
        val result = MinimalEngine().reopenMicCapture("k")
        assertEquals(
            "engines without the seam must refuse unsupported",
            MicReopenResult.Refused(MicReopenRefusal.UNSUPPORTED),
            result
        )
    }
}
