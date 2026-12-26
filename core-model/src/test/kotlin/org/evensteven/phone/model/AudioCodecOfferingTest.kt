package org.evensteven.phone.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #1186: the codec list the settings dialog receives is the registered
 * core list minus AMR when the ABI/variant cannot provide the vendored
 * plugin. G.722/GSM/iLBC are not invented by the filter; when a future SDK
 * registers them but leaves them disabled, [AudioCodecOffering]
 * .enableRegisteredButDisabled turns them on.
 */
class AudioCodecOfferingTest {

    private fun codec(
        mime: String,
        enabled: Boolean = true,
        clockRate: Int = 8000,
        channels: Int = 1,
    ): AudioCodecInfo = AudioCodecInfo(
        key = AudioCodecInfo.keyOf(mime, clockRate, channels),
        mimeType = mime,
        clockRate = clockRate,
        channels = channels,
        enabled = enabled,
    )

    private fun mimes(codecs: List<AudioCodecInfo>): List<String> =
        codecs.map { it.mimeType.uppercase() }

    private val todayCore = listOf(
        codec("PCMU"),
        codec("PCMA"),
        codec("OPUS", clockRate = 48000, channels = 2),
        codec("SPEEX", clockRate = 8000, channels = 1),
    )

    @Test
    fun fdroidWithoutAmrHidesAmrOnArm64() {
        val input = todayCore + listOf(codec("AMR"), codec("AMR-WB", clockRate = 16000))
        val filtered = AudioCodecOffering.filterForBuild(
            input,
            AudioCodecBuildProfile(AudioCodecBuildProfile.ARM64_V8A, fdroidWithoutAmr = true),
        )
        assertEquals(mimes(todayCore), mimes(filtered))
        assertFalse(filtered.any { AudioCodecOffering.isAmr(it.mimeType) })
    }

    @Test
    fun abisWithoutTheVendoredPluginHideAmr() {
        listOf("x86_64", "armeabi", null).forEach { abi ->
            val filtered = AudioCodecOffering.filterForBuild(
                todayCore + listOf(codec("AMR")),
                AudioCodecBuildProfile(abi, fdroidWithoutAmr = false),
            )
            assertEquals(listOf("PCMU", "PCMA", "OPUS", "SPEEX"), mimes(filtered))
        }
    }

    @Test
    fun arm64AndArmeabiKeepAmrWhenCoreRegistersIt() {
        // The filter is a packaging guard, not a registration claim: a codec
        // in the input is already registered by liblinphone. Today the pinned
        // SDK registers none, so the real input is todayCore (see below).
        listOf(AudioCodecBuildProfile.ARM64_V8A, AudioCodecBuildProfile.ARMEABI_V7A).forEach { abi ->
            val filtered = AudioCodecOffering.filterForBuild(
                todayCore + listOf(codec("AMR"), codec("AMR-WB", clockRate = 16000)),
                AudioCodecBuildProfile(abi, fdroidWithoutAmr = false),
            )
            assertEquals(6, filtered.size)
            assertTrue(filtered.any { AudioCodecOffering.isAmr(it.mimeType) })
        }
    }

    @Test
    fun filterDoesNotInventCodecsTheCoreDidNotRegister() {
        val filtered = AudioCodecOffering.filterForBuild(
            todayCore,
            AudioCodecBuildProfile(AudioCodecBuildProfile.ARM64_V8A, fdroidWithoutAmr = false),
        )
        assertEquals(mimes(todayCore), mimes(filtered))
        assertFalse(filtered.any { AudioCodecOffering.isAmr(it.mimeType) })
        assertFalse(filtered.any { AudioCodecOffering.isOptionalCodec(it.mimeType) })
    }

    @Test
    fun registeredButDisabledOptionalCodecsAreEnabled() {
        val input = listOf(
            codec("G722", enabled = false),
            codec("GSM", enabled = false),
            codec("ILBC", enabled = false),
            codec("AMR", enabled = false),
            codec("OPUS", clockRate = 48000, channels = 2, enabled = false),
            codec("PCMU", enabled = false),
        )
        val withEnabled = AudioCodecOffering.enableRegisteredButDisabled(input)
        assertEquals(6, withEnabled.size)
        assertTrue(withEnabled.first { AudioCodecOffering.isG722(it.mimeType) }.enabled)
        assertTrue(withEnabled.first { AudioCodecOffering.isGsm(it.mimeType) }.enabled)
        assertTrue(withEnabled.first { AudioCodecOffering.isIlbc(it.mimeType) }.enabled)
        // AMR is not forced on by this function: it is a plugin/registration
        // question, not a default-on optional codec.
        assertFalse(withEnabled.first { AudioCodecOffering.isAmr(it.mimeType) }.enabled)
        assertFalse(withEnabled.first { it.mimeType.equals("OPUS", true) }.enabled)
        // PCMU/PCMA mandatory handling lives in applyAudioCodecPreferences, not here.
        assertFalse(withEnabled.first { it.mimeType.equals("PCMU", true) }.enabled)
    }

    @Test
    fun enableIsNoOpWhenTheCoreHasNoOptionalCodec() {
        val enabled = AudioCodecOffering.enableRegisteredButDisabled(todayCore)
        assertEquals(todayCore, enabled)
    }
}