package org.evensteven.phone.sip.baresip

import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.sip.toMediaActivitySample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Issue #44 host-side dialog proof: [NativeBaresipDialogPort] over a
 * counting fake bridge, driven through the real [BaresipSipEngine].
 * Mirrors the LinphoneEngine event kinds (ringing/progress, early media,
 * connected, single terminal end). Native peer proof remains unmet
 * pending a pinned libbaresip build (see FINDINGS.md).
 */
class BaresipDialogPortTest {

    private class FakeDialogBridge : BaresipDialogBridge {
        private var listener: ((BaresipNativePort.Event) -> Unit)? = null
        val makeCalls = mutableListOf<Triple<String, String, Boolean>>()
        val answers = mutableListOf<Pair<String, Boolean>>()
        val declines = mutableListOf<Triple<String, Long, Boolean>>()
        val hangups = mutableListOf<Pair<String, Long>>()
        val reinvites = mutableListOf<String>()
        val dialogStateQueries = mutableListOf<Pair<String, Long>>()
        val epochs = mutableMapOf<String, Long>()

        var makeCallAvailable = true
        var nextCallId = "call-1"
        var makeCallCode = 0
        var answerCode = 0
        var declineCode = 0
        var hangupCode = 0
        var reinviteCode = 0
        var dialogStateCode = 2
        /** Emit CallEnded synchronously inside nativeHangup, like a fast native dialog. */
        var hangupEmitsEnd = false
        var stats: NativeCallStats? = null
        val statsQueries = mutableListOf<String>()

        override fun nativeMakeCall(
            accountId: String, target: String, video: Boolean, epoch: Long,
        ): BaresipDialogBridge.DialogStart? {
            makeCalls += Triple(accountId, target, video)
            if (!makeCallAvailable) return null
            if (makeCallCode == 0) epochs[nextCallId] = epoch
            return BaresipDialogBridge.DialogStart(makeCallCode, if (makeCallCode == 0) nextCallId else null)
        }

        override fun nativeAnswer(callId: String, video: Boolean): Int? {
            answers += callId to video
            return if (makeCallAvailable) answerCode else null
        }

        override fun nativeDecline(callId: String, epoch: Long, busy: Boolean): Int? {
            declines += Triple(callId, epoch, busy)
            return if (makeCallAvailable) declineCode else null
        }

        override fun nativeHangup(callId: String, epoch: Long): Int? {
            hangups += callId to epoch
            if (hangupEmitsEnd) emitEnded(callId, "normal", epoch)
            return if (makeCallAvailable) hangupCode else null
        }

        override fun nativeDialogState(callId: String, epoch: Long): Int {
            dialogStateQueries += callId to epoch
            return dialogStateCode
        }

        override fun nativeReinviteCall(callId: String): Int? {
            reinvites += callId
            return if (makeCallAvailable) reinviteCode else null
        }

        override fun nativeCallStats(callId: String): NativeCallStats? {
            statsQueries += callId
            return stats
        }

        override fun attachEventListener(listener: (BaresipNativePort.Event) -> Unit) {
            this.listener = listener
        }

        fun emitIncoming(callId: String, accountId: String = "acc-1", number: String = "101"): Long {
            val epoch = BaresipNativePort.mintCallEpoch()
            epochs[callId] = epoch
            listener?.invoke(
                BaresipNativePort.Event.IncomingCall(callId, epoch, accountId, number, "Bob"),
            )
            return epoch
        }

        fun emitRinging(callId: String, earlyMedia: Boolean) =
            listener?.invoke(BaresipNativePort.Event.CallRinging(callId, epochs.getValue(callId), earlyMedia))

        fun emitConnected(callId: String, codec: String = "opus") =
            listener?.invoke(BaresipNativePort.Event.CallConnected(callId, epochs.getValue(callId), codec))

        fun emitEnded(callId: String, reason: String, epoch: Long = epochs.getValue(callId)) =
            listener?.invoke(BaresipNativePort.Event.CallEnded(callId, epoch, reason))
    }

    private lateinit var delegate: FakeBaresipPort
    private lateinit var bridge: FakeDialogBridge
    private lateinit var dialogPort: NativeBaresipDialogPort
    private lateinit var listener: RecordingVoipListener
    private lateinit var engine: BaresipSipEngine
    private var nowMs = 0L

    @Before
    fun setUp() {
        delegate = FakeBaresipPort()
        bridge = FakeDialogBridge()
        dialogPort = NativeBaresipDialogPort(
            delegate, bridge, RtcpFreshnessTracker(nowMs = { nowMs }),
        )
        listener = RecordingVoipListener()
        engine = BaresipSipEngine(dialogPort, listener)
    }

    private fun account() = SipAccount(
        id = "acc-1", displayName = "Alice", username = "alice", password = "secret",
        domain = "example.com", port = 5061, transport = SipTransport.TLS,
        mediaEncryption = SipMediaEncryption.SRTP, mediaEncryptionMandatory = false,
        enabled = true,
    )

    @Test
    fun outgoingHappyPathProgressEarlyConnectedHangupAckOneTerminal() {
        engine.syncAccounts(listOf(account()))
        val key = engine.makeCall("acc-1", "sip:bob@example.com")
        assertNotNull(key)
        assertEquals(listOf(Triple("acc-1", "sip:bob@example.com", false)), bridge.makeCalls)

        bridge.emitRinging(key!!, earlyMedia = false)
        bridge.emitRinging(key, earlyMedia = true)
        bridge.emitConnected(key)
        assertEquals(listOf("$key:false", "$key:true"), listener.ringing)
        assertEquals(listOf("$key:opus"), listener.connected)
        assertTrue(listener.ended.isEmpty())

        assertTrue(engine.hangup(key))
        assertEquals(listOf(key to bridge.epochs.getValue(key)), bridge.hangups)
        assertEquals(listOf("$key:local hangup"), listener.ended)

        // A late native end for the same incarnation must not re-terminate.
        bridge.emitEnded(key, "normal")
        assertEquals(listOf("$key:local hangup"), listener.ended)
    }

    @Test
    fun outgoingRemoteBusyIsSingleTerminalWithReason() {
        engine.syncAccounts(listOf(account()))
        val key = engine.makeCall("acc-1", "sip:bob@example.com")!!
        bridge.emitRinging(key, earlyMedia = false)
        bridge.emitEnded(key, "SIP 486 Busy Here")
        bridge.emitEnded(key, "SIP 486 Busy Here")
        assertEquals(listOf("$key:SIP 486 Busy Here"), listener.ended)
        assertFalse(engine.hasCall(key))
    }

    @Test
    fun localCancelBeforeAnswerAcknowledgedByBridge() {
        engine.syncAccounts(listOf(account()))
        val key = engine.makeCall("acc-1", "sip:bob@example.com")!!
        assertTrue(engine.hangup(key))
        assertEquals(1, bridge.hangups.size)
        assertEquals(listOf("$key:local hangup"), listener.ended)
    }

    @Test
    fun hangupSynchronousNativeEndKeepsNativeReasonExactlyOnce() {
        engine.syncAccounts(listOf(account()))
        val key = engine.makeCall("acc-1", "sip:bob@example.com")!!
        bridge.hangupEmitsEnd = true
        assertTrue(engine.hangup(key))
        assertEquals(listOf("$key:normal"), listener.ended)
        bridge.emitEnded(key, "duplicate")
        assertEquals(1, listener.ended.size)
    }

    @Test
    fun incomingBoundToOriginatingAccountAnswerConnectsRemoteDisconnectEndsOnce() {
        engine.syncAccounts(listOf(account()))
        bridge.emitIncoming("in-1")
        assertEquals(listOf("in-1:acc-1:101:Bob:false"), listener.incoming)

        engine.answer("in-1")
        assertEquals(listOf("in-1" to false), bridge.answers)

        bridge.emitConnected("in-1")
        assertEquals(listOf("in-1:opus"), listener.connected)

        bridge.emitEnded("in-1", "remote disconnect")
        bridge.emitEnded("in-1", "remote disconnect")
        assertEquals(listOf("in-1:remote disconnect"), listener.ended)
    }

    @Test
    fun incomingForUnknownAccountIsHungUpAtBridgeNeverAnnounced() {
        engine.syncAccounts(listOf(account()))
        val epoch = bridge.emitIncoming("ghost-1", accountId = "no-such-account")
        assertTrue(listener.incoming.isEmpty())
        assertEquals(listOf("ghost-1" to epoch), bridge.hangups)
    }

    @Test
    fun remoteCancelBeforeAnswerThenAnswerIsExplicitNoOp() {
        engine.syncAccounts(listOf(account()))
        bridge.emitIncoming("in-2")
        bridge.emitEnded("in-2", "SIP 487 Request Terminated")
        assertEquals(listOf("in-2:SIP 487 Request Terminated"), listener.ended)

        listener.logs.clear()
        engine.answer("in-2")
        assertTrue("answer after cancel must not reach the bridge", bridge.answers.isEmpty())
        assertTrue(listener.logs.any { it.contains("answer refused") && it.contains("unknown call") })
    }

    @Test
    fun declineBusyPassesBusyFlagWithEpoch() {
        engine.syncAccounts(listOf(account()))
        val epoch = bridge.emitIncoming("in-3")
        assertTrue(engine.decline("in-3", busy = true))
        assertEquals(listOf(Triple("in-3", epoch, true)), bridge.declines)
        assertFalse(engine.hasCall("in-3"))
    }

    @Test
    fun unsupportedMediaIsExplicitAndNeverReachesBridgeOrSwitchesEngine() {
        // No native dialog entry points staged: explicit Unsupported at the port.
        bridge.makeCallAvailable = false
        val refused = dialogPort.makeCall("acc-1", "sip:bob@example.com", video = false)
        assertEquals(
            BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.AUDIO_CALL), refused,
        )

        engine.syncAccounts(listOf(account()))
        listener.logs.clear()
        assertNull(engine.makeCall("acc-1", "sip:bob@example.com"))
        assertTrue(listener.logs.any { it.contains("unsupported") && it.contains("AUDIO_CALL") })
        assertFalse(engine.hasCall("call-1"))

        // Same engine, same account: once the bridge exists the call proceeds.
        bridge.makeCallAvailable = true
        assertNotNull(engine.makeCall("acc-1", "sip:bob@example.com"))
    }

    @Test
    fun videoRequestWithoutVideoCapabilityIsExplicitUnsupportedBridgeUntouched() {
        delegate.caps = delegate.caps.copy(video = false)
        val refused = dialogPort.makeCall("acc-1", "sip:bob@example.com", video = true)
        assertEquals(
            BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.VIDEO_CALL), refused,
        )
        assertTrue(bridge.makeCalls.isEmpty())

        engine.syncAccounts(listOf(account()))
        assertNull(engine.makeCall("acc-1", "sip:bob@example.com", withVideo = true))
        assertTrue(bridge.makeCalls.isEmpty())
        assertTrue(listener.logs.any { it.contains("video call unsupported") })
    }

    @Test
    fun audioCapabilityFalseIsExplicitUnsupportedBridgeUntouched() {
        delegate.caps = delegate.caps.copy(audio = false)
        val refused = dialogPort.makeCall("acc-1", "sip:bob@example.com", video = false)
        assertEquals(
            BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.AUDIO_CALL), refused,
        )
        assertTrue(bridge.makeCalls.isEmpty())
    }

    @Test
    fun noDialogOperationsAreExplicitErrorsWithoutBridgeCalls() {
        engine.syncAccounts(listOf(account()))
        listener.logs.clear()
        engine.answer("no-such-call")
        assertFalse(engine.hangup("no-such-call"))
        assertFalse(engine.decline("no-such-call", busy = true))
        assertTrue(bridge.answers.isEmpty() && bridge.hangups.isEmpty() && bridge.declines.isEmpty())
        assertTrue(listener.logs.any { it.contains("answer refused") && it.contains("unknown call") })
        assertTrue(listener.logs.any { it.contains("unknown call") })
    }

    @Test
    fun answerWhenNotAwaitingIsExplicitNoOp() {
        engine.syncAccounts(listOf(account()))
        val key = engine.makeCall("acc-1", "sip:bob@example.com")!!
        listener.logs.clear()
        engine.answer(key)
        assertTrue(bridge.answers.isEmpty())
        assertTrue(listener.logs.any { it.contains("answer refused") && it.contains("not awaiting answer") })
    }

    @Test
    fun nativeRefusalSurfacesAsErrorAndCallSurvives() {
        bridge.makeCallCode = 503
        val failed = dialogPort.makeCall("acc-1", "sip:bob@example.com", video = false)
        assertTrue(failed is BaresipNativePort.Result.Error && failed.code == 503)

        bridge.makeCallCode = 0
        engine.syncAccounts(listOf(account()))
        val key = engine.makeCall("acc-1", "sip:bob@example.com")!!
        bridge.hangupCode = 500
        assertFalse(engine.hangup(key))
        assertTrue(engine.hasCall(key))
        assertTrue(listener.ended.isEmpty())
    }

    @Test
    fun dialogStateMapsBridgeCodesFailClosed() {
        bridge.dialogStateCode = 0
        assertEquals(BaresipNativePort.DialogState.Alive, dialogPort.dialogState("c", 1L))
        bridge.dialogStateCode = 1
        assertEquals(BaresipNativePort.DialogState.Ended, dialogPort.dialogState("c", 1L))
        bridge.dialogStateCode = 99
        assertEquals(BaresipNativePort.DialogState.Unknown, dialogPort.dialogState("c", 1L))
    }

    @Test
    fun nonDialogOperationsDelegateUnchanged() {
        engine.syncAccounts(listOf(account()))
        assertEquals(listOf("acc-1"), delegate.added.map { it.id })
        assertEquals(listOf("acc-1" to false), delegate.registered)
        assertEquals(delegate.capabilities(), dialogPort.capabilities())
    }

    @Test
    fun reinviteCallDelegatesToBridgeAndFailsClosedWhenUnavailable() {
        assertEquals(BaresipNativePort.Result.Ok(), dialogPort.reinviteCall("call-1"))
        assertEquals(listOf("call-1"), bridge.reinvites)

        bridge.reinviteCode = 481
        val err = dialogPort.reinviteCall("call-1")
        assertTrue(err is BaresipNativePort.Result.Error && err.code == 481)

        bridge.makeCallAvailable = false
        assertEquals(
            BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.REINVITE),
            dialogPort.reinviteCall("call-1"),
        )

        bridge.makeCallAvailable = true
        delegate.caps = delegate.caps.copy(audio = false)
        assertEquals(
            BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.REINVITE),
            dialogPort.reinviteCall("call-1"),
        )
    }

    // ---- #754 Defect A: real media statistics on the baresip path ----

    private fun nativeStats(rtcpSent: Long = 0L) = NativeCallStats(
        audioRxPackets = 120, audioRxBytes = 19_200,
        audioTxPackets = 130, audioTxBytes = 20_800,
        audioRxBitrate = 64_000, audioTxBitrate = 66_000,
        audioRxErrors = 0, audioTxErrors = 0,
        videoRxPackets = 0, videoRxBytes = 0, videoTxPackets = 0, videoTxBytes = 0,
        videoRxBitrate = 0, videoTxBitrate = 0, videoRxErrors = 0, videoTxErrors = 0,
        rtcpRxSent = rtcpSent, rtcpRxLost = 6, rtcpRxJitterUs = 4_500,
        rtcpRttUs = 23_000, rtcpTxSent = 400, rtcpTxLost = 2, rtcpTxJitterUs = 1_000,
        audioSampleRateHz = 16_000,
    )

    @Test
    fun callStatsAreNullWithoutCapabilityOrNativeEvidence() {
        engine.syncAccounts(listOf(account()))
        val key = engine.makeCall("acc-1", "sip:bob@example.com")!!
        delegate.caps = delegate.caps.copy(callStats = false)
        assertNull(dialogPort.callStats(key))
        assertTrue("capability gate must precede the bridge", bridge.statsQueries.isEmpty())

        delegate.caps = delegate.caps.copy(callStats = true)
        bridge.stats = null
        assertNull(dialogPort.callStats(key))
        assertEquals(listOf(key), bridge.statsQueries)
    }

    @Test
    fun callStatsMapOnlyRealCountersAndStayHonestAboutTheRest() {
        engine.syncAccounts(listOf(account()))
        val key = engine.makeCall("acc-1", "sip:bob@example.com")!!
        bridge.stats = nativeStats(rtcpSent = 10)

        val stats = dialogPort.callStats(key)!!
        assertEquals(120, stats.packetsRecv)
        assertEquals(19_200, stats.bytesRecv)
        assertEquals(130, stats.packetsSent)
        assertEquals(20_800, stats.bytesSent)
        assertEquals(64.0f, stats.downloadKbps)
        assertEquals(66.0f, stats.uploadKbps)
        assertEquals(16_000, stats.audioSampleRateHz)
        assertEquals(4.5f, stats.jitterMs)
        assertEquals(23.0f, stats.roundTripMs)
        // 6 lost out of 10 received = 37.5 %.
        assertEquals(37.5f, stats.lossRateRxPercent)
        // TX: 2 lost out of 400 sent = 0.5 % (lost/sent; ccpump #773 defect —
        // sent is our own psent, already the expected total, unlike RX).
        assertEquals(0.5f, stats.lossRateTxPercent)
        // No invented codec/peer/encryption/ICE claims.
        assertEquals("", stats.remotePeer)
        assertEquals("", stats.sipCallId)
        assertEquals("", stats.audioCodec)
        assertEquals("", stats.videoCodec)
        assertEquals("", stats.encryption)
        assertEquals("unknown", stats.iceState)
    }

    @Test
    fun rtcpFreshnessNeedsAChangedReportAndExpiresWithTheWindow() {
        engine.syncAccounts(listOf(account()))
        val key = engine.makeCall("acc-1", "sip:bob@example.com")!!

        bridge.stats = nativeStats(rtcpSent = 10)
        val first = dialogPort.callStats(key)!!
        assertFalse("first read cannot prove freshness", first.rtcpRecent)
        assertNull("first read observed no far-end report yet", first.farReportAgeMs)

        nowMs += 1_000
        bridge.stats = nativeStats(rtcpSent = 20)
        val changed = dialogPort.callStats(key)!!
        assertTrue("changed report is fresh", changed.rtcpRecent)
        assertEquals(0L, changed.farReportAgeMs)

        // Same report: still inside the 10 s window, still fresh.
        nowMs += 5_000
        val same = dialogPort.callStats(key)!!
        assertTrue(same.rtcpRecent)
        assertEquals(5_000L, same.farReportAgeMs)

        // Nothing new for longer than the window: no RTCP evidence.
        nowMs += 15_000
        val stale = dialogPort.callStats(key)!!
        assertFalse(stale.rtcpRecent)
        assertEquals(20_000L, stale.farReportAgeMs)

        // A later report re-arms it.
        bridge.stats = nativeStats(rtcpSent = 30)
        val rearms = dialogPort.callStats(key)!!
        assertTrue(rearms.rtcpRecent)
        assertEquals(0L, rearms.farReportAgeMs)
    }

    @Test
    fun rttOnlyReportChangeDoesNotRearmFreshness() {
        engine.syncAccounts(listOf(account()))
        val key = engine.makeCall("acc-1", "sip:bob@example.com")!!

        bridge.stats = nativeStats(rtcpSent = 10)
        assertNull(dialogPort.callStats(key)!!.farReportAgeMs)
        nowMs += 1_000
        bridge.stats = nativeStats(rtcpSent = 20)
        assertTrue(dialogPort.callStats(key)!!.rtcpRecent)
        nowMs += RtcpFreshnessTracker.DEFAULT_FRESH_WINDOW_MS + 5_000
        val stale = dialogPort.callStats(key)!!
        assertFalse(stale.rtcpRecent)
        val staleAge = stale.farReportAgeMs!!

        nowMs += 1_000
        bridge.stats = nativeStats(rtcpSent = 20).copy(rtcpRttUs = 77_000)
        val rttOnly = dialogPort.callStats(key)!!
        assertFalse("RTT is SR-derived: not a block change", rttOnly.rtcpRecent)
        assertEquals(staleAge + 1_000, rttOnly.farReportAgeMs)

        bridge.stats = nativeStats(rtcpSent = 30)
        val rearms = dialogPort.callStats(key)!!
        assertTrue(rearms.rtcpRecent)
        assertEquals(0L, rearms.farReportAgeMs)
    }

    @Test
    fun engineSnapshotCarriesRtcpFreshnessIntoMediaEvidence() {
        engine.syncAccounts(listOf(account()))
        val key = engine.makeCall("acc-1", "sip:bob@example.com")!!
        bridge.stats = nativeStats(rtcpSent = 10)
        engine.getCallStats(key)
        nowMs += 1_000
        bridge.stats = nativeStats(rtcpSent = 20)
        val snapshot = engine.getCallStats(key)!!
        assertTrue(snapshot.toMediaActivitySample().rtcpActive)
    }
}
