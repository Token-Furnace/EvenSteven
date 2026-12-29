package org.evensteven.phone.sip

/**
 * #834: the real [PcmTapNative] over the engineFull-only native library
 * `libevensteven_tap.so` (app/src/main/cpp).
 *
 * The tap library is an optional native payload; video feedback functions
 * are in the always-built codecs library (libevensteven_codecs.so). ART resolves
 * JNI symbols across all loaded libraries, so video feedback works even when
 * tap is unavailable.
 *
 * [videoAvailable] is true when `evensteven_codecs` loads (always in engine builds).
 * [tapAvailable] is true when `evensteven_tap` is packaged (PCM tap features).
 *
 * #819: The video-feedback JNI exports (nativeArmKeyFrameRequests,
 * nativeSendKeyFrame, nativeUnarmKeyFrameRequests) live in evensteven_codecs.
 *
 * #813 boundary: the JNI classes and library loading stay in the app - the
 * engine module never sees native code. It discovers this implementation
 * through [PcmTapNativeFactory] (ServiceLoader).
 */
internal class LinphoneTapNative : PcmTapNative {

    companion object {
        /** True when the native codecs library (with video feedback) is loaded. */
        val videoAvailable: Boolean by lazy {
            runCatching { System.loadLibrary("evensteven_codecs") }.isSuccess
        }

        /** True when the native tap library (PCM audio tap) is packaged in this build. */
        val tapAvailable: Boolean by lazy {
            runCatching { System.loadLibrary("evensteven_tap") }.isSuccess
        }

        /** True when any native library (codecs or tap) is available. */
        val available: Boolean get() = videoAvailable || tapAvailable
    }

    private external fun nativeRegister(corePtr: Long): Boolean
    private external fun nativeInstallRouteAec(corePtr: Long): Boolean
    private external fun nativeSetEchoCancellerFilterName(name: String?)
    private external fun nativeGetEchoCancellerFilterName(): String?
    private external fun nativeBind(callPtr: Long, callKey: String): Int
    private external fun nativeUnbind(callKey: String)
    private external fun nativeDrain(slot: Int, generation: Int, direction: Int, out: ShortArray): Int
    private external fun nativeTakeDropped(slot: Int, generation: Int, direction: Int): Long
    private external fun nativeRate(slot: Int, generation: Int): Int
    private external fun nativeGeneration(slot: Int): Int
    private external fun nativeSetPaused(slot: Int, generation: Int, paused: Boolean)
    private external fun nativeSetNearMuted(slot: Int, generation: Int, muted: Boolean)
    private external fun nativeStats(slot: Int, out: LongArray)
    private external fun nativeForceSoftwareEc(callPtr: Long): Int
    private external fun nativeReset()

    // #819: video feedback JNI functions are in evensteven_codecs, not evensteven_tap.
    // They resolve across libraries via ART's JNI lookup.
    private external fun nativeArmKeyFrameRequests(callPtr: Long): Int
    private external fun nativeUnarmKeyFrameRequests(callPtr: Long): Int
    private external fun nativeSendKeyFrame(callPtr: Long): Int

    // The route filter lives in codecs. It neither installs nor binds the PCM tap.
    override fun installRouteAec(corePtr: Long): Boolean =
        videoAvailable && nativeInstallRouteAec(corePtr)

    // Tap-specific: fail closed when tap library is not available.
    override fun register(corePtr: Long): Boolean =
        if (tapAvailable) nativeRegister(corePtr) else false
    override fun setEchoCancellerName(name: String) {
        if (tapAvailable) nativeSetEchoCancellerFilterName(name)
    }
    override fun echoCancellerName(): String? =
        if (tapAvailable) nativeGetEchoCancellerFilterName() else null
    override fun bind(callPtr: Long, callKey: String): Int =
        if (tapAvailable) nativeBind(callPtr, callKey) else -1
    override fun unbind(callKey: String) {
        if (tapAvailable) nativeUnbind(callKey)
    }
    override fun drain(slot: Int, generation: Int, direction: Int, out: ShortArray): Int =
        if (tapAvailable) nativeDrain(slot, generation, direction, out) else 0
    override fun takeDropped(slot: Int, generation: Int, direction: Int): Long =
        if (tapAvailable) nativeTakeDropped(slot, generation, direction) else 0
    override fun rate(slot: Int, generation: Int): Int =
        if (tapAvailable) nativeRate(slot, generation) else 0
    override fun generation(slot: Int): Int =
        if (tapAvailable) nativeGeneration(slot) else 0
    override fun setPaused(slot: Int, generation: Int, paused: Boolean) {
        if (tapAvailable) nativeSetPaused(slot, generation, paused)
    }
    override fun setNearMuted(slot: Int, generation: Int, muted: Boolean) {
        if (tapAvailable) nativeSetNearMuted(slot, generation, muted)
    }
    override fun stats(slot: Int, out: LongArray) {
        if (tapAvailable) nativeStats(slot, out)
    }
    override fun forceSoftwareEc(callPtr: Long): Int =
        if (tapAvailable) nativeForceSoftwareEc(callPtr) else 0
    override fun reset() {
        if (tapAvailable) nativeReset()
    }

    // #819: video feedback works when codecs library loads (always in engine builds).
    // Returns KEY_FRAME_UNAVAILABLE when codecs lib failed to load.
    override fun armKeyFrameRequests(callPtr: Long): Int =
        if (videoAvailable) nativeArmKeyFrameRequests(callPtr) else PcmTapNative.KEY_FRAME_UNAVAILABLE
    override fun unarmKeyFrameRequests(callPtr: Long) {
        if (videoAvailable) nativeUnarmKeyFrameRequests(callPtr)
    }
    override fun sendKeyFrame(callPtr: Long): Int =
        if (videoAvailable) nativeSendKeyFrame(callPtr) else PcmTapNative.KEY_FRAME_UNAVAILABLE
}

/**
 * #834: ServiceLoader entry (public, no-arg constructor is the requirement).
 * Returns the impl when either codecs (video feedback) or tap (full PCM tap)
 * is available. Without any native library, returns null.
 */
class LinphoneTapNativeFactory : PcmTapNativeFactory {
    override fun create(): PcmTapNative? =
        if (LinphoneTapNative.available) LinphoneTapNative() else null
}
