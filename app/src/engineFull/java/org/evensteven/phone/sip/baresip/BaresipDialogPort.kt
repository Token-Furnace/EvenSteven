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

    // JNI entry points a pinned shim must export; absent until staged.
    private external fun nativeMakeCallOp(accountId: String, target: String, video: Boolean, epoch: Long): String?
    private external fun nativeAnswerOp(callId: String, video: Boolean): Int
    private external fun nativeDeclineOp(callId: String, epoch: Long, busy: Boolean): Int
    private external fun nativeHangupOp(callId: String, epoch: Long): Int
    private external fun nativeDialogStateOp(callId: String, epoch: Long): Int
    private external fun nativeReinviteCallOp(callId: String): Int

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
