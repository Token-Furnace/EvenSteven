package org.evensteven.phone.service

import java.io.File
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.UnifiedCallInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #49 fix: INVITE pins must survive a #840 slot-loss rebuild.
 *
 * Before this fix `rebuildSipCallInfo` read the live SIP account repository for
 * `lineLabel` and `videoEnabled` and left `pinnedAudioOnlyProvider` /
 * `mediaEncryption` unset. After the account was renamed/edited mid-call, a
 * slot loss (connect or video callback with no current snapshot) rebuilt the
 * call from the edited account, so the end-of-call history row carried the
 * renamed label and the audio-only-provider verdict flipped.
 *
 * The pure pin seam `SipCallTransitions.rebuiltSipPins` is exercised here with
 * the real `answer` / `connected` / `classifyEnded` transitions (standalone
 * kotlinc + JUnit), and the coordinator wiring is pinned from the source
 * following the module's existing wiring-test precedent.
 */
class SipRebuildPinCarryTest {

    private val coordinatorSource: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    private fun section(source: String, start: String, end: String): String {
        val from = source.indexOf(start)
        assertTrue("missing section start: $start", from >= 0)
        val to = source.indexOf(end, from)
        assertTrue("missing section end: $end after $start", to > from)
        return source.substring(from, to)
    }

    private fun inviteInfo(
        callKey: String = "call-49",
        lineLabel: String = "Lab6013",
        videoEnabled: Boolean = false,
        pinnedAudioOnlyProvider: Boolean? = true,
        mediaEncryption: SipMediaEncryption = SipMediaEncryption.NONE,
        signalingEncrypted: Boolean = true,
    ) = UnifiedCallInfo(
        callId = callKey,
        transportType = CallTransportType.SIP,
        lineId = CallLineId.Sip("acc-1"),
        lineLabel = lineLabel,
        remoteNumber = "+15550001",
        remoteName = "Lab",
        isIncoming = true,
        phase = CallPhase.INCOMING,
        pinnedAudioOnlyProvider = pinnedAudioOnlyProvider,
        videoEnabled = videoEnabled,
        mediaEncryption = mediaEncryption,
        signalingEncrypted = signalingEncrypted
    )

    /** Mirrors the pin/lineId field set `rebuildSipCallInfo` builds around the seam. */
    private fun rebuilt(
        callKey: String,
        publishedPins: Map<String, UnifiedCallInfo>,
        fallbackLabel: String,
        source: UnifiedCallInfo
    ): UnifiedCallInfo {
        val pins = SipCallTransitions.rebuiltSipPins(publishedPins, callKey, fallbackLabel)
        return UnifiedCallInfo(
            callId = callKey,
            transportType = CallTransportType.SIP,
            lineId = CallLineId.Sip("acc-1"),
            lineLabel = pins.lineLabel,
            remoteNumber = source.remoteNumber,
            remoteName = source.remoteName,
            isIncoming = source.isIncoming,
            phase = CallPhase.INCOMING,
            mediaEncryption = pins.mediaEncryption,
            signalingEncrypted = pins.signalingEncrypted,
            pinnedAudioOnlyProvider = pins.pinnedAudioOnlyProvider,
            videoEnabled = pins.videoEnabled
        )
    }

    @Test
    fun invitePinsSurviveAnswerRenameSlotLossAndEnd() {
        val callKey = "call-49"
        val invite = inviteInfo(mediaEncryption = SipMediaEncryption.SRTP)
        val publishedSipCallPins = mutableMapOf<String, UnifiedCallInfo>()
        var liveSlot: UnifiedCallInfo? = invite
        // INVITE path (onIncomingCall): pins recorded once after publication.
        publishedSipCallPins[callKey] = invite

        // Answer, then a normal publish attempt: the recorded pins stay the INVITE ones.
        liveSlot = SipCallTransitions.answer(liveSlot, callKey, canVideo = false)
        assertNotNull(liveSlot)
        publishedSipCallPins.putIfAbsent(callKey, liveSlot!!)

        // The account is renamed, video-enabled and moved off the audio-only
        // provider between INVITE and the slot loss.
        val editedLabel = "EDITEDTEST"
        val editedVideoEnabled = true
        val editedDomain = "pbx.example.net"

        // Force slot loss, then onCallConnected with no current info: rebuild.
        liveSlot = null
        val rebuilt = rebuilt(callKey, publishedSipCallPins, "acc-1", invite)
        val connected = SipCallTransitions.connected(
            current = rebuilt,
            callKey = callKey,
            codecName = "opus",
            nowMs = 5_000L,
            audioRoute = AudioRoute.EARPIECE,
            availableRoutes = setOf(AudioRoute.EARPIECE)
        )
        assertNotNull(connected)
        liveSlot = connected

        // End: history reads the published snapshot only (info.lineLabel).
        val ended = SipCallTransitions.classifyEnded(liveSlot!!, nowMs = 10_000L)
        val historyAccountLabel = liveSlot!!.lineLabel
        assertEquals(CallDirection.INCOMING, ended.direction)
        assertEquals("Lab6013", historyAccountLabel)
        assertFalse(historyAccountLabel == editedLabel)

        val published = liveSlot!!
        assertEquals("Lab6013", published.lineLabel)
        assertFalse("edited videoEnabled=true must not win over the INVITE pin", published.videoEnabled)
        assertFalse(editedVideoEnabled == published.videoEnabled)
        assertEquals(true, published.pinnedAudioOnlyProvider)
        assertTrue(
            "pinned audio-only verdict must win over the edited live domain",
            SipCallTransitions.answerIsAudioOnlyProvider(published) {
                throw AssertionError("live repository domain read despite INVITE pin")
            }
        )
        assertTrue(
            "edited non-audio-only live domain must not flip the pinned verdict",
            SipCallTransitions.answerIsAudioOnlyProvider(published) { editedDomain }
        )
        assertEquals(SipMediaEncryption.SRTP, published.mediaEncryption)
        assertTrue(published.signalingEncrypted)

        // The per-call record is preserved through the end (history reads the
        // snapshot, not the map) and still holds the INVITE snapshot.
        assertTrue(publishedSipCallPins.containsKey(callKey))
        assertEquals(invite, publishedSipCallPins[callKey])
    }

    @Test
    fun withoutInviteRecord_rebuildFailsClosedToMostRestrictivePins() {
        val pins = SipCallTransitions.rebuiltSipPins(emptyMap(), "missing-call", "acc-42")
        assertEquals("acc-42", pins.lineLabel)
        assertFalse("video must fail closed", pins.videoEnabled)
        assertTrue("audio-only provider must fail closed (video denied)", pins.pinnedAudioOnlyProvider)
        assertEquals(SipMediaEncryption.NONE, pins.mediaEncryption)
        assertFalse(pins.signalingEncrypted)
    }

    @Test
    fun legacyRecordWithNullAudioOnlyPin_failsClosedInsteadOfRepositoryRead() {
        val legacy = inviteInfo(
            callKey = "legacy-1",
            lineLabel = "Legacy",
            videoEnabled = true,
            pinnedAudioOnlyProvider = null
        )
        val pins = SipCallTransitions.rebuiltSipPins(mapOf("legacy-1" to legacy), "legacy-1", "acc-1")
        assertEquals("Legacy", pins.lineLabel)
        assertTrue(pins.videoEnabled)
        assertTrue("null legacy pin must fail closed true, never re-read the domain", pins.pinnedAudioOnlyProvider)
        val rebuilt = legacy.copy(pinnedAudioOnlyProvider = pins.pinnedAudioOnlyProvider, videoEnabled = pins.videoEnabled)
        assertTrue(
            SipCallTransitions.answerIsAudioOnlyProvider(rebuilt) {
                throw AssertionError("legacy rebuild must not fall back to the live repository")
            }
        )
    }

    @Test
    fun pinnedVideoPermissionAudioOnlyFalseAndEncryptionCarry() {
        val pinned = inviteInfo(
            callKey = "k-video",
            lineLabel = "Lab Video",
            videoEnabled = true,
            pinnedAudioOnlyProvider = false,
            mediaEncryption = SipMediaEncryption.ZRTP,
            signalingEncrypted = true
        )
        val pins = SipCallTransitions.rebuiltSipPins(mapOf("k-video" to pinned), "k-video", "acc-1")
        assertEquals("Lab Video", pins.lineLabel)
        assertTrue(pins.videoEnabled)
        assertEquals(false, pins.pinnedAudioOnlyProvider)
        assertEquals(SipMediaEncryption.ZRTP, pins.mediaEncryption)
        assertTrue(pins.signalingEncrypted)
        assertFalse(SipCallTransitions.answerIsAudioOnlyProvider(pinned.copy(
            pinnedAudioOnlyProvider = pins.pinnedAudioOnlyProvider,
            videoEnabled = pins.videoEnabled
        )) { throw AssertionError("pinned false must not read legacy domain") })
    }

    @Test
    fun coordinatorStoresPinsOnceAtInviteAndEvictsOnlyWithTombstone() {
        val src = coordinatorSource
        assertTrue(
            "pin map must be declared alongside the SIP slot state",
            src.contains("private val publishedSipCallPins = mutableMapOf<String, UnifiedCallInfo>()")
        )
        val incoming = section(src, "override fun onIncomingCall(", "private fun recordBusyDeclinedCall(")
        assertTrue(
            "incoming INVITE must record pins right after the snapshot is published",
            incoming.contains(
                "_sipActiveCall.value = callInfo\n" +
                    "        // #49 fix: record the INVITE pins once, before any slot can be lost.\n" +
                    "        publishedSipCallPins[callKey] = callInfo"
            )
        )
        val outgoing = section(src, "val onCreated: (String) -> Unit = { id ->", "val key = if (emergency)")
        assertTrue(
            "outgoing INVITE must record its pins too",
            outgoing.contains("publishedSipCallPins[id] = outgoingInfo")
        )
        val publish = section(src, "private fun publishSipCall(", "private fun sipRingAccountKey(")
        assertTrue(
            "later publishes must not overwrite the INVITE pins",
            publish.contains("publishedSipCallPins.putIfAbsent(callId, info)")
        )
        val eviction = section(src, "private val endedSipCallKeys = object", "private val pendingSipOutgoing")
        assertTrue(
            "pin record must be removed together with its tombstone key",
            eviction.contains("publishedSipCallPins.remove(eldest)")
        )
        val ended = section(src, "override fun onCallEnded(", "override fun onSipVideoUpgradeRejected(")
        assertFalse(
            "onCallEnded must leave the per-call pin record intact (history reads the snapshot)",
            ended.contains("publishedSipCallPins")
        )
    }

    @Test
    fun rebuildReadsPinsFromRecordAndRepositoryOnlyForAccountId() {
        val rebuild = section(coordinatorSource, "private fun rebuildSipCallInfo(", "private fun publishSipCall(")
        assertTrue("ended-key guard stays first", rebuild.contains("if (callKey.isBlank() || callKey in endedSipCallKeys) return null"))
        assertTrue(
            "rebuild must resolve pins from the per-call map",
            rebuild.contains("val pins = SipCallTransitions.rebuiltSipPins(publishedSipCallPins, callKey, conn.accountId)")
        )
        assertTrue(rebuild.contains("lineLabel = pins.lineLabel"))
        assertTrue(rebuild.contains("videoEnabled = pins.videoEnabled"))
        assertTrue(rebuild.contains("pinnedAudioOnlyProvider = pins.pinnedAudioOnlyProvider"))
        assertTrue(rebuild.contains("mediaEncryption = pins.mediaEncryption"))
        assertFalse("rebuild must not read the live account label", rebuild.contains("effectiveLabel"))
        assertFalse("rebuild must not read live account video permission", rebuild.contains("account?.videoEnabled"))
        assertEquals(
            "exactly one repository read, only for account-id canonicalization",
            1,
            Regex("sipAccountRepository\\.getAccount").findAll(rebuild).count()
        )
        assertTrue(
            "repository account may only feed lineId",
            rebuild.contains("lineId = account?.let { CallLineId.Sip(account.id) } ?: CallLineId.Sip(conn.accountId)")
        )
    }
}
