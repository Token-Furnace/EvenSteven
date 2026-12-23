package org.evensteven.phone.sip

/**
 * #834: the real [PcmTapNative] over the engineFull-only native library
 * `libevensteven_tap.so` (app/src/main/cpp).
 *
 * The library is an optional native payload: when it is not part of the
 * build, [available] is false and the engine keeps the stock echo canceller.
 * Every call here is a plain JNI call into that library; [LinphoneTapBridge]
 * (in :engine-linphone) owns all threading and fail-closed logic.
 *
 * #813 boundary: the JNI class and the library loading stay in the app - the
 * engine module never sees native code. It discovers this implementation
 * through [PcmTapNativeFactory] (ServiceLoader).
 */
internal class LinphoneTapNative : PcmTapNative {

    companion object {
        /** True when the native tap library is packaged in this build. */
        val available: Boolean by lazy {
            runCatching { System.loadLibrary("evensteven_tap") }.isSuccess
        }
    }

    private external fun nativeRegister(corePtr: Long): Boolean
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
    private external fun nativeArmKeyFrameRequests(callPtr: Long): Int
    private external fun nativeUnarmKeyFrameRequests(callPtr: Long): Int
    private external fun nativeSendKeyFrame(callPtr: Long): Int

    override fun register(corePtr: Long): Boolean = nativeRegister(corePtr)
    override fun setEchoCancellerName(name: String) = nativeSetEchoCancellerFilterName(name)
    override fun echoCancellerName(): String? = nativeGetEchoCancellerFilterName()
    override fun bind(callPtr: Long, callKey: String): Int = nativeBind(callPtr, callKey)
    override fun unbind(callKey: String) = nativeUnbind(callKey)
    override fun drain(slot: Int, generation: Int, direction: Int, out: ShortArray): Int =
        nativeDrain(slot, generation, direction, out)
    override fun takeDropped(slot: Int, generation: Int, direction: Int): Long =
        nativeTakeDropped(slot, generation, direction)
    override fun rate(slot: Int, generation: Int): Int = nativeRate(slot, generation)
    override fun generation(slot: Int): Int = nativeGeneration(slot)
    override fun setPaused(slot: Int, generation: Int, paused: Boolean) =
        nativeSetPaused(slot, generation, paused)
    override fun setNearMuted(slot: Int, generation: Int, muted: Boolean) =
        nativeSetNearMuted(slot, generation, muted)
    override fun stats(slot: Int, out: LongArray) = nativeStats(slot, out)
    override fun forceSoftwareEc(callPtr: Long): Int = nativeForceSoftwareEc(callPtr)
    override fun reset() = nativeReset()
    override fun armKeyFrameRequests(callPtr: Long): Int = nativeArmKeyFrameRequests(callPtr)
    override fun unarmKeyFrameRequests(callPtr: Long) { nativeUnarmKeyFrameRequests(callPtr) }
    override fun sendKeyFrame(callPtr: Long): Int = nativeSendKeyFrame(callPtr)
}

/**
 * #834: ServiceLoader entry (public, no-arg constructor is the requirement).
 * Registered in `app/src/engineFull/resources/META-INF/services`; null when
 * the native tap library is not packaged, so the engine keeps the stock EC.
 */
class LinphoneTapNativeFactory : PcmTapNativeFactory {
    override fun create(): PcmTapNative? =
        if (LinphoneTapNative.available) LinphoneTapNative() else null
}
