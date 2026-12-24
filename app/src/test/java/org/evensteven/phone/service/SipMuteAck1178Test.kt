package org.evensteven.phone.service

import java.io.File
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.UnifiedCallInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1178 Telecom-mute ack decision tests: a Telecom false must never
 * forward-unmute a muted SIP call while Telecom has not acked our mute=true
 * for that connection (privacy HIGH). Genuine Telecom mute=true always applies;
 * genuine external unmute while acked still works; while unacked it is
 * degraded (suppressed + re-push) by design.
 *
 * Behavioural pins live on the pure [SipCallTransitions.shouldApplyTelecomMute]
 * seam; the Telecom/Android wiring is pinned by deterministic source regressions
 * (same precedent as SipMuteSync599Test).
 */
class SipMuteAck1178Test {

    private val callId = "sip-1178"

    private fun sipCall(isMuted: Boolean = false): UnifiedCallInfo = UnifiedCallInfo(
        callId = callId,
        transportType = CallTransportType.SIP,
        lineId = CallLineId.Sip("acc-1178"),
        lineLabel = "Office SIP",
        remoteNumber = "+1555001178",
        remoteName = "Sip Remote",
        isIncoming = false,
        phase = CallPhase.ACTIVE,
        isMuted = isMuted
    )

    // ------------------------------------------------------- seam decision table

    @Test
    fun seam_nullInfo_neverApplies() {
        assertFalse(SipCallTransitions.shouldApplyTelecomMute(null, telecomMuted = true, telecomAckedMuted = true))
        assertFalse(SipCallTransitions.shouldApplyTelecomMute(null, telecomMuted = false, telecomAckedMuted = true))
        assertFalse(SipCallTransitions.shouldApplyTelecomMute(null, telecomMuted = false, telecomAckedMuted = false))
    }

    @Test
    fun seam_telecomTrue_alwaysAppliesRegardlessOfAck() {
        // #599 headset/car/system mute=true must always apply (#1178 principle),
        // whether or not our own mute push was acked.
        val muted = sipCall(isMuted = true)
        val unmuted = sipCall(isMuted = false)
        assertTrue(SipCallTransitions.shouldApplyTelecomMute(muted, telecomMuted = true, telecomAckedMuted = true))
        assertTrue(SipCallTransitions.shouldApplyTelecomMute(muted, telecomMuted = true, telecomAckedMuted = false))
        assertTrue(SipCallTransitions.shouldApplyTelecomMute(unmuted, telecomMuted = true, telecomAckedMuted = false))
    }

    @Test
    fun seam_telecomFalseWhileMutedUnacked_suppressesForwardUnmute() {
        // The privacy fix: Telecom false while our mute=true is unacked must
        // NOT forward-unmute the muted call.
        val muted = sipCall(isMuted = true)
        assertFalse(
            "unacked Telecom false must suppress forward-unmute",
            SipCallTransitions.shouldApplyTelecomMute(muted, telecomMuted = false, telecomAckedMuted = false)
        )
    }

    @Test
    fun seam_telecomFalseWhileMutedAcked_appliesGenuineExternalUnmute() {
        // Genuine external unmute while our mute was acked still works.
        val muted = sipCall(isMuted = true)
        assertTrue(
            "acked Telecom false must apply the genuine external unmute",
            SipCallTransitions.shouldApplyTelecomMute(muted, telecomMuted = false, telecomAckedMuted = true)
        )
    }

    @Test
    fun seam_telecomFalseWhileUnmuted_equalNoOpPathAppliesNothing() {
        // Equal no-op path: applySipMute/setMute's equal guard handles it; the
        // seam lets it through so the transition no-ops instead of re-applying.
        val unmuted = sipCall(isMuted = false)
        assertTrue(
            "equal Telecom false on an unmuted call is the equal no-op path",
            SipCallTransitions.shouldApplyTelecomMute(unmuted, telecomMuted = false, telecomAckedMuted = false)
        )
        assertTrue(
            SipCallTransitions.shouldApplyTelecomMute(unmuted, telecomMuted = false, telecomAckedMuted = true)
        )
    }

    @Test
    fun seam_setMuteEqualNoOpStillHoldsAfterSeam() {
        // Existing #599 equal no-op must keep passing beside the seam: an echo
        // of our own push no-ops instead of re-applying (no toggle loop).
        val muted = sipCall(isMuted = true)
        val updated = SipCallTransitions.setMute(muted, true)
        assertTrue(updated == null)
        val flipped = SipCallTransitions.setMute(muted, false)
        assertTrue(flipped != null && flipped!!.isMuted == false)
    }

    // ------------------------------------------------- coordinator source pins

    private val coordinatorSource: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    private val connectionSource: String = listOf(
        File("src/main/java/org/evensteven/phone/telecom/VoipConnectionService.kt"),
        File("app/src/main/java/org/evensteven/phone/telecom/VoipConnectionService.kt")
    ).first { it.exists() }.readText()

    private val incallSource: String = listOf(
        File("src/main/java/org/evensteven/phone/telecom/EvenStevenInCallService.kt"),
        File("app/src/main/java/org/evensteven/phone/telecom/EvenStevenInCallService.kt")
    ).first { it.exists() }.readText()

    private val cellularSource: String = listOf(
        File("src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt"),
        File("app/src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt")
    ).first { it.exists() }.readText()

    private fun section(source: String, start: String, end: String): String =
        source.substringAfter(start).substringBefore(end)

    @Test
    fun setMuted_returnsBooleanPushResult() {
        assertTrue(connectionSource.contains("fun setMuted(muted: Boolean): Boolean"))
        val voip = section(connectionSource, "fun setMuted(muted: Boolean)", "fun markDisconnected")
        assertTrue("accepted push must return true", voip.contains("return true"))
        assertTrue("refused push must return false", voip.contains("return false"))
        assertTrue("blank callId must log loudly", voip.contains("Log.w(TAG, \"setMuted refused: no sipCallId\")"))
        assertTrue("unbound must log loudly", voip.contains("Log.w(TAG, \"setMuted refused: no InCallService bound\")"))
        assertTrue("platform refusal must log loudly", voip.contains("setMuted push refused"))
    }

    @Test
    fun voipConnection_acksTelecomMutedTrueOnBothCallbacks() {
        val audio = section(
            connectionSource,
            "override fun onCallAudioStateChanged",
            "override fun onMuteStateChanged"
        )
        assertTrue("onCallAudioStateChanged must ack muted=true", audio.contains("recordTelecomMutedAck()"))
        val muteCb = section(
            connectionSource,
            "override fun onMuteStateChanged(muted: Boolean)",
            "override fun onAnswer()"
        )
        assertTrue("onMuteStateChanged must ack muted=true", muteCb.contains("recordTelecomMutedAck()"))
        assertTrue("ack field lives on the connection", connectionSource.contains("var telecomAckedMuted: Boolean = false"))
    }

    @Test
    fun incallService_overridesOnMuteStateChanged_trueEchoWired() {
        assertTrue(
            "EvenStevenInCallService must override InCallService.onMuteStateChanged (#1178 ack)",
            incallSource.contains("override fun onMuteStateChanged(muted: Boolean)")
        )
        assertTrue(
            "true-echo must reach the manager binding guard",
            incallSource.contains("manager.onMuteStateChanged(this, muted)")
        )
        assertTrue(
            "manager must forward the true-echo into the coordinator ack registry",
            cellularSource.contains("onInCallServiceMuteEcho()")
        )
        assertTrue(
            "stale-binding guard mirrors onAudioStateChanged",
            cellularSource.contains("onMuteStateChanged dropped: stale-binding")
        )
    }

    @Test
    fun coordinator_echoMarksActiveSipConnectionAck() {
        val echo = section(
            coordinatorSource,
            "fun onInCallServiceMuteEcho()",
            "private fun toggleSipMute()"
        )
        assertTrue(echo.contains("recordTelecomMutedAck()"))
        assertTrue(echo.contains("_sipActiveCall.value?.callId"))
    }

    @Test
    fun telecomFalseForward_suppressBeforeApplyWithRepush() {
        val handler = section(
            coordinatorSource,
            "fun onSipTelecomMuteUpdated(callId: String, muted: Boolean)",
            "fun setSipHold"
        )
        val seamAt = handler.indexOf("shouldApplyTelecomMute(")
        val applyAt = handler.indexOf("applySipMute(muted)")
        assertTrue("seam decision present", seamAt >= 0)
        assertTrue("apply present", applyAt >= 0)
        assertTrue("seam decision must run BEFORE applySipMute", seamAt < applyAt)
        val repushAt = handler.indexOf("connection?.setMuted(true)")
        assertTrue("suppressed re-push site present", repushAt >= 0)
        assertTrue("re-push precedes the apply site (suppress returns first)", repushAt < applyAt)
        assertTrue("ack read at forward time", handler.contains("telecomAckedMuted == true"))
    }

    @Test
    fun toggleSipMute_recordsPushResultAcked() {
        val toggle = section(
            coordinatorSource,
            "private fun toggleSipMute()",
            "private fun applySipMute"
        )
        assertTrue(
            "push result recorded as pushAccepted && oracle",
            toggle.contains("telecomAckedMuted = pushAccepted && telecomOracleMuted()")
        )
        assertTrue(
            "ack oracle queries the bound InCallService live audio state",
            coordinatorSource.contains("callAudioState?.isMuted")
        )
    }

    @Test
    fun applySipMute_genuineUnmuteResetsAck() {
        val apply = section(
            coordinatorSource,
            "private fun applySipMute(muted: Boolean)",
            "fun onSipTelecomMuteUpdated"
        )
        assertTrue("genuine unmute resets the connection ack", apply.contains("telecomAckedMuted = false"))
        assertTrue("reset fires only off a muted call", apply.contains("!muted && info.isMuted"))
    }
}
