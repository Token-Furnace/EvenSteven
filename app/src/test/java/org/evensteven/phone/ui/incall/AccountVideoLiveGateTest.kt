package org.evensteven.phone.ui.incall

import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #1262 split-source-of-truth fix (#1312): the account's persisted
 * videoEnabled=false (saved after ONE media-rejected outgoing video invite,
 * SIP 488) hides every video surface even when the INVITE snapshot still says
 * video-enabled, and the line settings switch turning videoEnabled=true brings
 * the buttons back. The repository read is faked per gate call — no live SIP,
 * no engine; [accountVideoLive] stands in for
 * `sipAccountRepository.getAccount(id)?.videoEnabled ?: true` exactly as the
 * call sites wire it. Every gate call names its lambdas, so the assertions
 * bind the refusal read and the domain read regardless of parameter order.
 */
class AccountVideoLiveGateTest {

    /** Incoming video-offer call on line acc-488; the INVITE snapshot still claims video. */
    private fun incomingVideoOfferCall(
        videoEnabled: Boolean = true,
        pinnedAudioOnly: Boolean? = null
    ): UnifiedCallInfo = UnifiedCallInfo(
        callId = "call-488",
        transportType = CallTransportType.SIP,
        lineId = CallLineId.Sip("acc-488"),
        lineLabel = "Line",
        remoteNumber = "600",
        remoteName = "Echo",
        isIncoming = true,
        phase = CallPhase.INCOMING,
        incomingVideoOffer = true,
        videoEnabled = videoEnabled,
        pinnedAudioOnlyProvider = pinnedAudioOnly
    )

    private fun gate(
        call: UnifiedCallInfo,
        accountVideoLive: (() -> Boolean)?,
        audioOnlyDomain: (() -> Boolean)? = null
    ): Boolean = InCallLogic.videoOfferAllowed(
        call,
        accountVideoLive = accountVideoLive,
        audioOnlyDomain = audioOnlyDomain
    )

    @Test
    fun persistedRefusal_hidesVideoOffer_despiteStaleInviteSnapshot() {
        // INVITE pinned nothing and the live domain can do video, but the
        // account persisted videoEnabled=false after the 488 refusal.
        assertFalse(
            gate(incomingVideoOfferCall(), accountVideoLive = { false }, audioOnlyDomain = { false })
        )
    }

    @Test
    fun persistedRefusal_beatsInvitePinnedFalse() {
        // The INVITE snapshot pinned video-capable (pinned false), yet the
        // persisted refusal must still hide the offer: persisted truth wins
        // over the stale snapshot.
        assertFalse(
            gate(
                incomingVideoOfferCall(pinnedAudioOnly = false),
                accountVideoLive = { false },
                audioOnlyDomain = { true }
            )
        )
    }

    @Test
    fun persistedRefusal_stillHidesWhenAudioOnlyPinnedTrue() {
        assertFalse(
            gate(incomingVideoOfferCall(pinnedAudioOnly = true), accountVideoLive = { false })
        )
    }

    @Test
    fun persistedRefusal_hidesRegardlessOfLiveDomainRead() {
        assertFalse(
            gate(incomingVideoOfferCall(), accountVideoLive = { false }, audioOnlyDomain = { false })
        )
        assertFalse(
            gate(incomingVideoOfferCall(), accountVideoLive = { false }, audioOnlyDomain = { true })
        )
    }

    @Test
    fun snapshotVideoOff_stillFailClosed_evenWithAccountVideoOn() {
        assertFalse(
            gate(incomingVideoOfferCall(videoEnabled = false), accountVideoLive = { true })
        )
    }

    @Test
    fun settingsSwitchOn_accountVideoLiveTrue_buttonsReturn_nullPinCapableDomain() {
        assertTrue(
            gate(incomingVideoOfferCall(), accountVideoLive = { true }, audioOnlyDomain = { false })
        )
    }

    @Test
    fun settingsSwitchOn_pinnedFalseStillWinsOverAudioOnlyDomainEdit() {
        assertTrue(
            gate(
                incomingVideoOfferCall(pinnedAudioOnly = false),
                accountVideoLive = { true },
                audioOnlyDomain = { true }
            )
        )
    }

    @Test
    fun settingsSwitchOn_pinnedTrueStillHidesVideoOffer() {
        assertFalse(
            gate(incomingVideoOfferCall(pinnedAudioOnly = true), accountVideoLive = { true })
        )
    }

    @Test
    fun settingsSwitchOn_nullPin_audioOnlyLiveDomainStillHides() {
        assertFalse(
            gate(incomingVideoOfferCall(), accountVideoLive = { true }, audioOnlyDomain = { true })
        )
    }

    @Test
    fun settingsSwitch_flipsGateOnLiveRead_eachDirection() {
        var accountVideoEnabled = false
        val read: () -> Boolean = { accountVideoEnabled }
        // refused 488 earlier: hidden ...
        assertFalse(gate(incomingVideoOfferCall(), accountVideoLive = read, audioOnlyDomain = { false }))
        // ... settings switch turns video on: buttons return ...
        accountVideoEnabled = true
        assertTrue(gate(incomingVideoOfferCall(), accountVideoLive = read, audioOnlyDomain = { false }))
        // ... and turning it off again hides them without a restart.
        accountVideoEnabled = false
        assertFalse(gate(incomingVideoOfferCall(), accountVideoLive = read, audioOnlyDomain = { false }))
    }

    @Test
    fun accountVideoLiveTrue_explicitRead_keepsLegacyVerdicts() {
        assertTrue(gate(incomingVideoOfferCall(), accountVideoLive = { true }, audioOnlyDomain = { false }))
        assertFalse(gate(incomingVideoOfferCall(), accountVideoLive = { true }, audioOnlyDomain = { true }))
    }

    @Test
    fun omittedAccountLiveRead_legacyCallersUnchanged() {
        // videoOfferAllowed without the account read keeps the pre-fix verdicts:
        // the domain read alone decides the null pin.
        assertTrue(InCallLogic.videoOfferAllowed(incomingVideoOfferCall(), audioOnlyDomain = { false }))
        assertFalse(InCallLogic.videoOfferAllowed(incomingVideoOfferCall(), audioOnlyDomain = { true }))
        assertTrue(
            InCallLogic.videoOfferAllowed(
                incomingVideoOfferCall(pinnedAudioOnly = false),
                audioOnlyDomain = { true }
            )
        )
        assertFalse(
            InCallLogic.videoOfferAllowed(
                incomingVideoOfferCall(pinnedAudioOnly = true),
                audioOnlyDomain = { false }
            )
        )
        assertFalse(InCallLogic.videoOfferAllowed(null))
    }
}
