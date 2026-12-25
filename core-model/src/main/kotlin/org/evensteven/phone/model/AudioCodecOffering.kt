package org.evensteven.phone.model

/**
 * Build profile that decides which SIP audio codecs an APK may offer.
 *
 * Issue #1186: the vendored `libmsamr.so` is packaged for arm64-v8a and
 * armeabi-v7a, but the pinned Linphone SDK 5.4.129 does not register it
 * (there is no public plugin-load/register API; setting `mspluginsDir` is
 * not enough). AMR is therefore absent from `Core.audioPayloadTypes` and the
 * settings must not offer it. This profile is the build/ABI half of that
 * rule; the core payload list is the registration half.
 *
 * A codec in the input of [AudioCodecOffering.filterForBuild] is already
 * registered by liblinphone. The filter only removes codecs the APK cannot
 * provide for this ABI/variant (or that the variant deliberately omits).
 */
data class AudioCodecBuildProfile(
    /** Runtime ABI, e.g. "arm64-v8a"; null when it cannot be determined. */
    val abi: String?,
    /** `-PfdroidWithoutAmr=true`: the AMR plugin is omitted by contract. */
    val fdroidWithoutAmr: Boolean,
) {
    companion object {
        const val ARM64_V8A = "arm64-v8a"
        const val ARMEABI_V7A = "armeabi-v7a"

        /**
         * ABIs that carry the vendored plugin under `app/src/main/jniLibs/<abi>/libmsamr.so`.
         * x86_64 (Moonshine emulator ABI) never does: packaging excludes
         * x86_64 unless the moonshine emulator overlay is enabled, and that
         * overlay has no libmsamr.so.
         */
        val AMR_PLUGIN_ABIS: Set<String> = setOf(ARM64_V8A, ARMEABI_V7A)
    }
}

/**
 * Single place for "which speech codecs may the UI offer?" (issue #1186).
 *
 * Offering rule:
 * - a codec is offered only when liblinphone registers it (it is in
 *   `Core.audioPayloadTypes`);
 * - AMR-NB/AMR-WB must additionally be buildable in this ABI/variant (the
 *   vendored plugin exists only for arm64-v8a/armeabi-v7a, and
 *   fdroidWithoutAmr omits it by contract);
 * - G.722/GSM/iLBC are not packaged as plugins in any shipped variant, but
 *   they may be registered statically by a future SDK. They are therefore
 *   not hidden here; when present and disabled, [enableRegisteredButDisabled]
 *   turns them on through the normal preference path.
 */
object AudioCodecOffering {
    fun isAmr(mimeType: String): Boolean =
        mimeType.equals("AMR", ignoreCase = true) || mimeType.equals("AMR-WB", ignoreCase = true)

    fun isG722(mimeType: String): Boolean =
        mimeType.equals("G722", ignoreCase = true) || mimeType.equals("G.722", ignoreCase = true)

    fun isGsm(mimeType: String): Boolean = mimeType.equals("GSM", ignoreCase = true)

    fun isIlbc(mimeType: String): Boolean = mimeType.equals("ILBC", ignoreCase = true)

    /** Codecs that may be registered statically and need enablement, not a plugin .so. */
    fun isOptionalCodec(mimeType: String): Boolean =
        isG722(mimeType) || isGsm(mimeType) || isIlbc(mimeType)

    /**
     * True when the build profile must not offer AMR at all: fdroidWithoutAmr
     * omits the plugin, an unknown ABI cannot be shown to carry it, and every
     * ABI but arm64-v8a/armeabi-v7a lacks the vendored libmsamr.so.
     * Fail-closed for the optional codec; PCMU/PCMA are untouched.
     */
    fun hidesAmr(profile: AudioCodecBuildProfile): Boolean =
        profile.fdroidWithoutAmr ||
            profile.abi == null ||
            profile.abi !in AudioCodecBuildProfile.AMR_PLUGIN_ABIS

    /**
     * Remove codecs this APK cannot provide for [profile]. AMR-NB/AMR-WB are
     * hidden when [hidesAmr] is true. All other registered codecs (including
     * G.722/GSM/iLBC, if a future SDK registers them) pass through: hiding a
     * codec the core can run would be wrong, and
     * [enableRegisteredButDisabled] handles the registered-but-disabled case.
     */
    fun filterForBuild(
        codecs: List<AudioCodecInfo>,
        profile: AudioCodecBuildProfile,
    ): List<AudioCodecInfo> = codecs.filter { codec ->
        !isAmr(codec.mimeType) || !hidesAmr(profile)
    }

    /**
     * Enable G.722/GSM/iLBC payloads the core registered but left disabled.
     * This is the registered-but-disabled case (not an unloaded plugin): the
     * core has the payload, so the SDK can run it. No-op when the core has no
     * such payload — the normal case for SDK 5.4.129 + this jniLibs, where
     * they are not packaged and therefore not registered. The caller applies
     * the result through the existing preference path so that path performs
     * the enable; saved preferences still win when the coordinator applies
     * them after engine creation.
     */
    fun enableRegisteredButDisabled(codecs: List<AudioCodecInfo>): List<AudioCodecInfo> =
        codecs.map { codec ->
            if (isOptionalCodec(codec.mimeType) && !codec.enabled) codec.copy(enabled = true) else codec
        }
}