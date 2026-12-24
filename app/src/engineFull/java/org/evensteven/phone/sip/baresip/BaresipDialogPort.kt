package org.evensteven.phone.sip.baresip

/**
 * Host-side dialog seam for the baresip engine (issue #44).
 *
 * [BaresipSipEngine] already drives makeCall/answer/decline/hangup through
 * the [BaresipNativePort] interface and maps dialog events
 * (progress/early-media, connected, terminal) onto [VoipEngineListener]
 * callbacks, exactly mirroring LinphoneEngine's event kinds. What was
 * missing is a production dialog operation behind that interface: the
 * guarded native adapter from PR #298 / issue #43
 * (`NativeBaresipPort`, not yet merged into main) implements only the
 * account/registration lifecycle and returns
 * [BaresipNativePort.Result.Unsupported] for every dialog op.
 *
 * This file adds the dialog half as a separate delegating port so it
 * compiles and merges cleanly on top of main, and after #43: it does not
 * touch `NativeBaresipPort.kt`. A production wiring composes
 * `NativeBaresipDialogPort(NativeBaresipPort(...), JniBaresipDialogBridge())`
 * (registration side from #43, dialog side from here); every other port
 * operation delegates unchanged.
 *
 * Fail-closed contract, mirroring the #43 adapter:
 * - a media mode the build cannot provide (no audio capability, or video
 *   requested without the video capability) returns an explicit
 *   [BaresipNativePort.Result.Unsupported] *before* the bridge is touched;
 * - a bridge with no native entry points (no pinned libbaresip build
 *   staged yet — see FINDINGS.md, the pinned-build blocker is unchanged)
 *   also returns explicit `Unsupported`, never a fabricated success and
 *   never a fallback to another engine or transport;
 * - a native refusal surfaces as [BaresipNativePort.Result.Error] with the
 *   native code only (never native message text);
 * - [makeCall] mints exactly one dialog epoch via
 *   [BaresipNativePort.mintCallEpoch] and hands it to the bridge before
 *   creating the dialog, so every callback the shim queues for that
 *   dialog carries the epoch captured at creation (the bridge must still
 *   not deliver callbacks until the initiating method returns, per the
 *   interface contract).
 *
 * Dialog event mapping (unchanged, owned by the engine): native
 * `CallRinging(earlyMedia=false)` is progress, `CallRinging(true)` is
 * early media, `CallConnected` is connected, and `CallEnded(reason)` is
 * the single terminal event — its reason string is forwarded verbatim
 * (e.g. a busy `486 ...`, a cancel `487 ...`, or a remote disconnect), with
 * the engine guaranteeing exactly one terminal callback per call.
 */
interface BaresipDialogBridge {

    /** Outcome of a native dialog creation; `code == 0` means success. */
    data class DialogStart(val code: Int, val callId: String?)

    /**
     * Start one outgoing audio (or video) dialog on [accountId] to the
     * already-resolved [target] URI. Returns null when this bridge has no
     * native dialog entry point (explicit unsupported at the port layer).
     */
    fun nativeMakeCall(accountId: String, target: String, video: Boolean, epoch: Long): DialogStart? = null

    /** Answer the dialog behind [callId]. Null = no native entry point. */
    fun nativeAnswer(callId: String, video: Boolean): Int? = null

    /**
     * Decline the dialog behind ([callId], [epoch]); [busy] selects the
     * busy response instead of a plain decline. A bridge must no-op a
     * stale [epoch] (recycled native id) rather than act on the new
     * incarnation. Null = no native entry point.
     */
    fun nativeDecline(callId: String, epoch: Long, busy: Boolean): Int? = null

    /**
     * Hang up only the ([callId], [epoch]) incarnation; null = no native
     * entry point.
     */
    fun nativeHangup(callId: String, epoch: Long): Int? = null

    /** 0 = alive, 1 = ended, anything else = unknown (fail-closed default). */
    fun nativeDialogState(callId: String, epoch: Long): Int = 2

    /**
     * Read the pinned shim's per-call media counters for [callId].
     *
     * Null = no native entry point, unknown/ended dialog, or the shim
     * cannot say. The caller must then report no evidence at all - never a
     * zero-filled snapshot pretending a measurement (#754: the media
     * watchdog treats zero counters as "nothing received").
     *
     * Call ids are minted unique per dialog incarnation by the shim
     * (`bc-<epoch>-<seq>`, monotonic seq), so no epoch is needed here;
     * lifecycle actions keep their epoch checks.
     */
    fun nativeCallStats(callId: String): NativeCallStats? = null

    /** Trigger in-dialog SIP re-INVITE on [callId]. Null = no native entry point. */
    fun nativeReinviteCall(callId: String): Int? = null

    /**
     * Attach the dialog event source (incoming-call and call-state
     * callbacks). Default: no event source, which is the case until a
     * pinned build's callback shim is wired.
     */
    fun attachEventListener(listener: (BaresipNativePort.Event) -> Unit) {}
}

/**
 * One raw media-stats read from the pinned shim (`nativeCallStatsOp`).
 *
 * Slot order mirrors the `call_stats_slot` enum in
 * `engine-baresip/src/main/cpp/jni_baresip_shim.c`: eight RTP slots per
 * stream (rx packets, rx bytes, tx packets, tx bytes, rx bitrate, tx
 * bitrate, rx errors, tx errors), then the RTCP SR/RR snapshot (rx
 * sent/lost/jitter us, rtt us, tx sent/lost/jitter us), then the audio RX
 * sample rate. Every value is a real baresip/re counter; an absent stream
 * is 0, never a synthesized rate. The RTCP fields are a snapshot refreshed
 * only when RTCP is processed (see [RtcpFreshnessTracker]).
 */
data class NativeCallStats(
    val audioRxPackets: Long,
    val audioRxBytes: Long,
    val audioTxPackets: Long,
    val audioTxBytes: Long,
    val audioRxBitrate: Long,
    val audioTxBitrate: Long,
    val audioRxErrors: Long,
    val audioTxErrors: Long,
    val videoRxPackets: Long,
    val videoRxBytes: Long,
    val videoTxPackets: Long,
    val videoTxBytes: Long,
    val videoRxBitrate: Long,
    val videoTxBitrate: Long,
    val videoRxErrors: Long,
    val videoTxErrors: Long,
    val rtcpRxSent: Long,
    val rtcpRxLost: Long,
    val rtcpRxJitterUs: Long,
    val rtcpRttUs: Long,
    val rtcpTxSent: Long,
    val rtcpTxLost: Long,
    val rtcpTxJitterUs: Long,
    val audioSampleRateHz: Int,
)

/** Slot count of `nativeCallStatsOp` (`call_stats_slot` in the shim). */
internal const val NATIVE_CALL_STATS_SLOTS: Int = 24

/** Parse the shim's `jlongArray`; null on an absent or wrongly sized read. */
internal fun parseNativeCallStats(raw: LongArray?): NativeCallStats? {
    if (raw == null || raw.size != NATIVE_CALL_STATS_SLOTS) return null
    return NativeCallStats(
        audioRxPackets = raw[0],
        audioRxBytes = raw[1],
        audioTxPackets = raw[2],
        audioTxBytes = raw[3],
        audioRxBitrate = raw[4],
        audioTxBitrate = raw[5],
        audioRxErrors = raw[6],
        audioTxErrors = raw[7],
        videoRxPackets = raw[8],
        videoRxBytes = raw[9],
        videoTxPackets = raw[10],
        videoTxBytes = raw[11],
        videoRxBitrate = raw[12],
        videoTxBitrate = raw[13],
        videoRxErrors = raw[14],
        videoTxErrors = raw[15],
        rtcpRxSent = raw[16],
        rtcpRxLost = raw[17],
        rtcpRxJitterUs = raw[18],
        rtcpRttUs = raw[19],
        rtcpTxSent = raw[20],
        rtcpTxLost = raw[21],
        rtcpTxJitterUs = raw[22],
        audioSampleRateHz = raw[23].toInt(),
    )
}

/**
 * JNI bridge to a pinned libbaresip build's dialog operations (issue #44).
 *
 * The `external` functions below declare the exact symbols a future
 * VM132-built, attributed libbaresip shim must export (JNI mangling for
 * class `org.evensteven.phone.sip.baresip.JniBaresipDialogBridge`). No
 * pinned build is vendored and none is staged by this change: the library
 * is loaded lazily, and while it (or its entry points) is absent every
 * operation returns null, which [NativeBaresipDialogPort] surfaces as an
 * explicit `Unsupported`. Calling an unexported external raises
 * [UnsatisfiedLinkError], converted to the same null here. Historical
 * tutpro `.so` files export none of these symbols and cannot back this
 * bridge (see FINDINGS.md).
 */
internal class JniBaresipDialogBridge : BaresipDialogBridge {

    override fun attachEventListener(listener: (BaresipNativePort.Event) -> Unit) {
        BaresipNativeCallbackSink.dialogListener = listener
        // Issue #44 peer-proof defect A: attach routinely happens BEFORE
        // any load (engine construction), so loading must happen here —
        // otherwise the native prime call throws and is never retried,
        // leaving the shim's callback cache empty and all dialog events
        // dead even after a later successful load.
        if (!ensureLoaded()) return
        try {
            nativeAttachDialogListener()
        } catch (_: UnsatisfiedLinkError) {
            // Library loaded but entry point absent: sink-only (none).
        }
    }

    @Volatile private var loadOk = false

    private fun ensureLoaded(): Boolean {
        // Retry until success (loadTried must not latch a transient
        // failure forever: a later account-side load may succeed where
        // an early attach-time attempt raced staging). loadLibrary on
        // an already-loaded library is a cheap no-op.
        if (!loadOk) {
            loadOk = try {
                System.loadLibrary(LIBRARY_NAME)
                true
            } catch (_: UnsatisfiedLinkError) {
                false
            } catch (_: SecurityException) {
                false
            }
        }
        return loadOk
    }

    override fun nativeMakeCall(accountId: String, target: String, video: Boolean, epoch: Long): BaresipDialogBridge.DialogStart? {
        if (!ensureLoaded()) return null
        return try {
            val callId = nativeMakeCallOp(accountId, target, video, epoch)
            if (callId.isNullOrBlank()) {
                BaresipDialogBridge.DialogStart(ERROR_DIALOG_REFUSED, null)
            } else {
                BaresipDialogBridge.DialogStart(0, callId)
            }
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    override fun nativeAnswer(callId: String, video: Boolean): Int? {
        if (!ensureLoaded()) return null
        return try {
            nativeAnswerOp(callId, video)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    override fun nativeDecline(callId: String, epoch: Long, busy: Boolean): Int? {
        if (!ensureLoaded()) return null
        return try {
            nativeDeclineOp(callId, epoch, busy)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    override fun nativeHangup(callId: String, epoch: Long): Int? {
        if (!ensureLoaded()) return null
        return try {
            nativeHangupOp(callId, epoch)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    override fun nativeDialogState(callId: String, epoch: Long): Int {
        if (!ensureLoaded()) return 2
        return try {
            nativeDialogStateOp(callId, epoch)
        } catch (_: UnsatisfiedLinkError) {
            2
        }
    }

    override fun nativeReinviteCall(callId: String): Int? {
        if (!ensureLoaded()) return null
        return try {
            nativeReinviteCallOp(callId)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    override fun nativeCallStats(callId: String): NativeCallStats? {
        if (!ensureLoaded()) return null
        return try {
            parseNativeCallStats(nativeCallStatsOp(callId))
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    // JNI entry points a pinned shim must export; absent until staged.
    private external fun nativeMakeCallOp(accountId: String, target: String, video: Boolean, epoch: Long): String?
    private external fun nativeAnswerOp(callId: String, video: Boolean): Int
    private external fun nativeDeclineOp(callId: String, epoch: Long, busy: Boolean): Int
    private external fun nativeHangupOp(callId: String, epoch: Long): Int
    private external fun nativeDialogStateOp(callId: String, epoch: Long): Int
    private external fun nativeReinviteCallOp(callId: String): Int
    private external fun nativeCallStatsOp(callId: String): LongArray?

    // Extra symbol beyond the packet's 13 (listed separately per packet §5.2):
    // primes the shim's callback state (JavaVM + sink class cache).
    private external fun nativeAttachDialogListener()

    companion object {
        // Same library name and error-code numbering as the #43 adapter,
        // so the two seams compose without a second convention.
        const val LIBRARY_NAME = "baresip"
        const val ERROR_DIALOG_REFUSED = -4401
        const val ERROR_DIALOG_MISSING_CALL_ID = -4402
    }
}

/**
 * Dialog-capable [BaresipNativePort]: delegates every non-dialog operation
 * to [delegate] (in production, the #43 `NativeBaresipPort` registration
 * adapter) and implements makeCall/answer/decline/hangup/dialogState over
 * [bridge]. See the file KDoc for the fail-closed contract. This class
 * never switches engines or transports: an unsupported media mode is an
 * explicit [BaresipNativePort.Result.Unsupported] result, full stop.
 */
class NativeBaresipDialogPort(
    private val delegate: BaresipNativePort,
    private val bridge: BaresipDialogBridge = JniBaresipDialogBridge(),
    private val rtcpFreshness: RtcpFreshnessTracker = RtcpFreshnessTracker(),
) : BaresipNativePort by delegate {

    override fun makeCall(accountId: String, target: String, video: Boolean): BaresipNativePort.Result {
        val caps = delegate.capabilities()
        if (video && !caps.video) {
            return BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.VIDEO_CALL)
        }
        if (!caps.audio) {
            return BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.AUDIO_CALL)
        }
        // Mint before the bridge call: the shim captures this epoch for
        // every callback of the dialog it creates. A failed start wastes
        // one monotonic value, which is harmless (epochs are never reused).
        val epoch = BaresipNativePort.mintCallEpoch()
        val start = bridge.nativeMakeCall(accountId, target, video, epoch)
            ?: return BaresipNativePort.Result.Unsupported(
                if (video) BaresipNativePort.Feature.VIDEO_CALL else BaresipNativePort.Feature.AUDIO_CALL,
            )
        if (start.code != 0) {
            return BaresipNativePort.Result.Error(start.code, "baresip dialog makeCall failed")
        }
        val callId = start.callId?.takeIf { it.isNotBlank() }
            ?: return BaresipNativePort.Result.Error(
                JniBaresipDialogBridge.ERROR_DIALOG_MISSING_CALL_ID,
                "baresip dialog missing call id",
            )
        return BaresipNativePort.Result.Ok(callId, epoch)
    }

    override fun answer(callId: String, video: Boolean): BaresipNativePort.Result {
        val caps = delegate.capabilities()
        if (video && !caps.video) {
            return BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.VIDEO_CALL)
        }
        if (!caps.audio) {
            return BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.AUDIO_CALL)
        }
        val code = bridge.nativeAnswer(callId, video)
            ?: return BaresipNativePort.Result.Unsupported(
                if (video) BaresipNativePort.Feature.VIDEO_CALL else BaresipNativePort.Feature.AUDIO_CALL,
            )
        return if (code == 0) BaresipNativePort.Result.Ok() else
            BaresipNativePort.Result.Error(code, "baresip dialog answer failed")
    }

    override fun decline(callId: String, epoch: Long, busy: Boolean): BaresipNativePort.Result {
        if (!delegate.capabilities().audio) {
            return BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.AUDIO_CALL)
        }
        val code = bridge.nativeDecline(callId, epoch, busy)
            ?: return BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.AUDIO_CALL)
        return if (code == 0) BaresipNativePort.Result.Ok() else
            BaresipNativePort.Result.Error(code, "baresip dialog decline failed")
    }

    override fun hangup(callId: String, epoch: Long): BaresipNativePort.Result {
        if (!delegate.capabilities().audio) {
            return BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.AUDIO_CALL)
        }
        val code = bridge.nativeHangup(callId, epoch)
            ?: return BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.AUDIO_CALL)
        return if (code == 0) BaresipNativePort.Result.Ok() else
            BaresipNativePort.Result.Error(code, "baresip dialog hangup failed")
    }

    override fun dialogState(callId: String, epoch: Long): BaresipNativePort.DialogState =
        when (bridge.nativeDialogState(callId, epoch)) {
            0 -> BaresipNativePort.DialogState.Alive
            1 -> BaresipNativePort.DialogState.Ended
            else -> BaresipNativePort.DialogState.Unknown
        }

    override fun reinviteCall(callId: String): BaresipNativePort.Result {
        if (!delegate.capabilities().audio) {
            return BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.REINVITE)
        }
        val code = bridge.nativeReinviteCall(callId)
            ?: return BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.REINVITE)
        return if (code == 0) BaresipNativePort.Result.Ok() else
            BaresipNativePort.Result.Error(code, "baresip dialog reinvite failed")
    }

    /**
     * Real per-call media statistics (#754 Defect A on baresip).
     *
     * The capability bit comes from the same pinned library that exports
     * the stats getter, and the shim's revision pairing makes a stale .so
     * fail loudly at initialize (-4305), so a null here is a real "no
     * evidence now" (unknown/ended dialog or absent entry point), never a
     * capability lie. Zero-filled counters are NOT returned for an absent
     * read: the media watchdog would treat them as confirmed inactivity.
     */
    override fun callStats(callId: String): BaresipNativePort.CallStats? {
        if (!delegate.capabilities().callStats) return null
        val stats = bridge.nativeCallStats(callId) ?: return null
        // One observe per read: the same age feeds the freshness bit and the
        // far-end report age, never two observations of one poll.
        val age = rtcpFreshness.ageMs(callId, stats)
        return stats.toCallStats(
            rtcpRecent = age != null && age <= RtcpFreshnessTracker.DEFAULT_FRESH_WINDOW_MS,
            farReportAgeMs = age,
        )
    }

    /**
     * One listener, delivered from both sources: registration events from
     * [delegate], dialog events from [bridge]. The #43 delegate currently
     * attaches no event source of its own, so no event is delivered twice;
     * the engine additionally suppresses duplicate incoming/terminal
     * deliveries per call incarnation.
     */
    override fun setEventListener(listener: (BaresipNativePort.Event) -> Unit) {
        delegate.setEventListener(listener)
        bridge.attachEventListener(listener)
    }
}

/**
 * Map one native read onto the engine-neutral [BaresipNativePort.CallStats].
 *
 * Only fields with real evidence are filled; everything else keeps the
 * same honest-unknown fillers the Linphone path uses when its SDK exposes
 * nothing (empty text, 0 rate/loss, `"unknown"` ICE). [rtcpRecent] is the
 * one RTCP evidence bit: the shim has no RTCP RX bandwidth, only an RTCP
 * report snapshot, so freshness is decided by [RtcpFreshnessTracker].
 * [farReportAgeMs] is that tracker's age in ms since the last changed report;
 * null = none observed yet on this call, so the far-end sending-loss figure is
 * unknown, never a measured 0.
 * Never fabricate an `"None"` encryption claim or a codec name.
 */
private fun NativeCallStats.toCallStats(rtcpRecent: Boolean, farReportAgeMs: Long?): BaresipNativePort.CallStats =
    BaresipNativePort.CallStats(
        remotePeer = "",
        sipCallId = "",
        audioCodec = "",
        audioSampleRateHz = audioSampleRateHz,
        videoCodec = "",
        encryption = "",
        downloadKbps = audioRxBitrate / 1000f,
        uploadKbps = audioTxBitrate / 1000f,
        packetsRecv = saturatedInt(audioRxPackets + videoRxPackets),
        packetsSent = saturatedInt(audioTxPackets + videoTxPackets),
        bytesRecv = saturatedInt(audioRxBytes + videoRxBytes),
        bytesSent = saturatedInt(audioTxBytes + videoTxBytes),
        lossRateRxPercent = lossPercent(rtcpRxLost, rtcpRxSent),
        // TX denominator differs: rtcpTxSent is our own sent count (psent),
        // already the expected total, so loss = lost/sent (ccpump #773).
        // The RX pair uses lost/(received+lost) = lost/expected (see below).
        lossRateTxPercent = txLossPercent(rtcpTxLost, rtcpTxSent),
        // No honest baresip source for discarded packets in this shim.
        discardedPackets = 0,
        jitterMs = rtcpRxJitterUs / 1000f,
        roundTripMs = rtcpRttUs / 1000f,
        iceState = "unknown",
        rtcpRecent = rtcpRecent,
        farReportAgeMs = farReportAgeMs,
    )

/**
 * The snapshot model is Int-based and per call; counters restart every
 * call. Saturate instead of wrapping negative so a display can never show
 * a negative packet count (a wrap would still be read as activity by the
 * monitor, but only after >2 GiB in one call - unreachable in practice).
 */
private fun saturatedInt(value: Long): Int =
    value.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

/**
 * TX loss percentage: [sent] is our own RTP sent count (libre `txstat.psent`),
 * already the expected total, and [lost] is the peer's cumulative lost for
 * our stream — so the fraction is lost/sent, unlike RX where sent means
 * received and the denominator is received+lost (= expected). Clamped to
 * 0..100 (peer reports can transiently exceed our count across windows).
 */
private fun txLossPercent(lost: Long, sent: Long): Float {
    val sentNonNegative = sent.coerceAtLeast(0L)
    if (sentNonNegative == 0L) return 0f
    return (lost.coerceAtLeast(0L).toDouble() * 100.0 / sentNonNegative.toDouble())
        .toFloat()
        .coerceIn(0f, 100f)
}

/** Loss percentage from an RTCP report pair; 0 when no report exists. */
private fun lossPercent(lost: Long, received: Long): Float {
    val lostNonNegative = lost.coerceAtLeast(0L)
    val total = received.coerceAtLeast(0L) + lostNonNegative
    if (total == 0L) return 0f
    return (lostNonNegative.toDouble() * 100.0 / total.toDouble())
        .toFloat()
        .coerceIn(0f, 100f)
}

/**
 * RTCP freshness for baresip.
 *
 * `stream_rtcp_stats` is a snapshot refreshed only when an RTCP SR/RR is
 * processed, so a change of any block-carried report field between two reads
 * is real evidence that an RTCP report arrived (our sent count also advances
 * with every report while we transmit). RTT (`rtcpRttUs`) is excluded from
 * that set: it is SR-derived (LSR echo) and stays fresh while no reception
 * report block for our SSRC arrives, so it must not re-arm freshness by
 * itself. Unlike a one-shot delta - which the first
 * reader would consume, starving the watchdog when the in-call UI polls
 * too - the last change time is kept per call, so every reader gets the
 * same answer for [freshWindowMs] after the change.
 *
 * Residual limit, deliberately conservative: a peer whose reports are
 * byte-identical for the whole window reads as no RTCP evidence. RTP
 * counters still cover that case whenever media flows. Bounded LRU: a
 * port can outlive many calls.
 */
class RtcpFreshnessTracker(
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val freshWindowMs: Long = DEFAULT_FRESH_WINDOW_MS,
) {
    private class Seen(var tuple: List<Long>) {
        /** Long.MIN_VALUE = no report change observed yet. */
        var changedAtMs: Long = Long.MIN_VALUE
    }

    private val seen = object : LinkedHashMap<String, Seen>(16, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, Seen>?,
        ): Boolean = size > MAX_TRACKED_CALLS
    }

    @Synchronized
    private fun observeInternal(callId: String, stats: NativeCallStats): Long? {
        // rtcpRttUs is deliberately NOT in the tuple: RTT is SR-derived (LSR
        // echo) and stays fresh while no reception report block for our SSRC
        // arrives - the quality rig measured exactly that (uplink block: RTT
        // 4-76 ms fresh, far-end loss hidden behind a stale figure). Only the
        // block/snapshot-carried slots below prove a report arrived.
        val tuple = listOf(
            stats.rtcpRxSent, stats.rtcpRxLost, stats.rtcpRxJitterUs,
            stats.rtcpTxSent, stats.rtcpTxLost, stats.rtcpTxJitterUs,
        )
        val now = nowMs()
        val previous = seen[callId]
        if (previous == null) {
            // First read: the snapshot may be old, so it proves nothing yet.
            seen[callId] = Seen(tuple)
            return null
        }
        if (previous.tuple != tuple) {
            previous.tuple = tuple
            previous.changedAtMs = now
        }
        return if (previous.changedAtMs == Long.MIN_VALUE) null else now - previous.changedAtMs
    }

    /** Age in ms since the last changed far-end RTCP report; null = none observed yet. */
    @Synchronized
    fun ageMs(callId: String, stats: NativeCallStats): Long? = observeInternal(callId, stats)

    @Synchronized
    fun observe(callId: String, stats: NativeCallStats): Boolean {
        val age = observeInternal(callId, stats)
        return age != null && age <= freshWindowMs
    }

    companion object {
        /** Longer than the RFC 3550 report interval (2.5-7.5 s). */
        const val DEFAULT_FRESH_WINDOW_MS: Long = 10_000L
        const val MAX_TRACKED_CALLS: Int = 64
    }
}
