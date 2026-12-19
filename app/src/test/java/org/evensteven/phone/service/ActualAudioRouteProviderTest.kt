package org.evensteven.phone.service

import android.media.AudioDeviceInfo
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.ui.incall.reportedRouteDisplay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #56: actual Android device state feeds the reported route.
 *
 * The mapping tests only reference AudioDeviceInfo compile-time int
 * constants, so they run on a plain JVM. The provider fallback test uses a
 * null AudioManager (no Android runtime); the fake-provider contract test
 * feeds a fake [ActualAudioSnapshot] through the pure resolver into the
 * existing [reportedRouteDisplay] path.
 */
class ActualAudioRouteProviderTest {

    // ------------------------------------------------------------- mapping

    @Test
    fun playbackMapsAndroidDeviceTypes() {
        assertEquals(AudioRoute.BLUETOOTH, ActualAudioRouteMapping.playback(AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        assertEquals(AudioRoute.EARPIECE, ActualAudioRouteMapping.playback(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE))
        assertEquals(AudioRoute.SPEAKER, ActualAudioRouteMapping.playback(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
        assertEquals(AudioRoute.WIRED_HEADSET, ActualAudioRouteMapping.playback(AudioDeviceInfo.TYPE_WIRED_HEADSET))
        assertEquals(AudioRoute.WIRED_HEADSET, ActualAudioRouteMapping.playback(AudioDeviceInfo.TYPE_WIRED_HEADPHONES))
        assertEquals(AudioRoute.WIRED_HEADSET, ActualAudioRouteMapping.playback(AudioDeviceInfo.TYPE_USB_DEVICE))
        assertEquals(AudioRoute.WIRED_HEADSET, ActualAudioRouteMapping.playback(AudioDeviceInfo.TYPE_USB_HEADSET))
        assertEquals(AudioRoute.WIRED_HEADSET, ActualAudioRouteMapping.playback(AudioDeviceInfo.TYPE_USB_ACCESSORY))
    }

    @Test
    fun playbackDefaultAndUnknownTypesFallBackToNull() {
        // AudioDeviceInfo has no TYPE_DEFAULT; TYPE_UNKNOWN is the default (0).
        assertEquals(0, AudioDeviceInfo.TYPE_UNKNOWN)
        assertNull(ActualAudioRouteMapping.playback(AudioDeviceInfo.TYPE_UNKNOWN))
        assertNull(ActualAudioRouteMapping.playback(AudioDeviceInfo.TYPE_TELEPHONY))
        assertNull(ActualAudioRouteMapping.playback(AudioDeviceInfo.TYPE_FM))
    }

    @Test
    fun captureMapsOnlyDistinctRoutableDeviceTypes() {
        assertEquals(AudioRoute.BLUETOOTH, ActualAudioRouteMapping.capture(AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        assertEquals(AudioRoute.WIRED_HEADSET, ActualAudioRouteMapping.capture(AudioDeviceInfo.TYPE_WIRED_HEADSET))
        assertEquals(AudioRoute.WIRED_HEADSET, ActualAudioRouteMapping.capture(AudioDeviceInfo.TYPE_USB_HEADSET))
        // No microphone AudioRoute exists: the built-in mic is not a
        // distinct routable class and must not fabricate one.
        assertNull(ActualAudioRouteMapping.capture(AudioDeviceInfo.TYPE_BUILTIN_MIC))
        assertNull(ActualAudioRouteMapping.capture(AudioDeviceInfo.TYPE_UNKNOWN))
    }

    // ------------------------------------------------- snapshot resolution

    @Test
    fun communicationDeviceWinsOverVoiceStreamDevices() {
        val routes = ActualAudioRouteMapping.routes(
            ActualAudioSnapshot(
                communicationType = AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                communicationIsSink = true,
                communicationIsSource = true,
                voiceOutputTypes = listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER),
                voiceInputTypes = listOf(AudioDeviceInfo.TYPE_BUILTIN_MIC)
            )
        )

        assertEquals(AudioRoute.BLUETOOTH, routes.playback)
        assertEquals(AudioRoute.BLUETOOTH, routes.capture)
    }

    @Test
    fun voiceStreamDevicesUsedWithoutCommunicationDevice() {
        val routes = ActualAudioRouteMapping.routes(
            ActualAudioSnapshot(
                voiceOutputTypes = listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER),
                voiceInputTypes = listOf(AudioDeviceInfo.TYPE_WIRED_HEADSET)
            )
        )

        assertEquals(AudioRoute.SPEAKER, routes.playback)
        assertEquals(AudioRoute.WIRED_HEADSET, routes.capture)
    }

    @Test
    fun sinkOnlyCommunicationDeviceKeepsSeparateCapture() {
        val routes = ActualAudioRouteMapping.routes(
            ActualAudioSnapshot(
                communicationType = AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
                communicationIsSink = true,
                communicationIsSource = false,
                voiceInputTypes = listOf(AudioDeviceInfo.TYPE_WIRED_HEADSET)
            )
        )

        assertEquals(AudioRoute.EARPIECE, routes.playback)
        assertEquals(AudioRoute.WIRED_HEADSET, routes.capture)
    }

    @Test
    fun unmappedDevicesReportUnknownSides() {
        val routes = ActualAudioRouteMapping.routes(
            ActualAudioSnapshot(
                communicationType = AudioDeviceInfo.TYPE_UNKNOWN,
                communicationIsSink = true,
                communicationIsSource = true,
                voiceOutputTypes = listOf(AudioDeviceInfo.TYPE_TELEPHONY),
                voiceInputTypes = listOf(AudioDeviceInfo.TYPE_BUILTIN_MIC)
            )
        )

        assertFalse(routes.hasData)
        assertNull(routes.playback)
        assertNull(routes.capture)
    }

    // ------------------------------------------- provider fallback contract

    @Test
    fun providerWithoutAudioManagerFallsBackWithoutThrowing() {
        var published: ActualAudioRoutes? = null
        val provider = ActualAudioRouteProvider(audioManager = null) { published = it }

        assertEquals(ActualAudioRoutes(), provider.sample())
        provider.start()
        // No actual data is invented: nothing is published, so the display
        // keeps the engine-confirmed fields.
        assertNull(published)
        provider.stop()
        assertNull(published)
    }

    @Test
    fun providerPublishesFakeActualRoutesOnceAndClearsOnStop() {
        var snapshot = ActualAudioSnapshot()
        val published = mutableListOf<ActualAudioRoutes>()
        val provider = ActualAudioRouteProvider(
            audioManager = null,
            snapshotSource = { snapshot },
            onRoutes = { published += it }
        )

        provider.start()
        assertTrue("unknown device state must not publish", published.isEmpty())

        snapshot = ActualAudioSnapshot(
            communicationType = AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            communicationIsSink = true,
            communicationIsSource = true
        )
        provider.sample()
        assertEquals(
            listOf(ActualAudioRoutes(AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH)),
            published
        )

        // Unchanged device state is not republished.
        provider.sample()
        assertEquals(1, published.size)

        // Call end clears the actual route so engine-confirmed values return.
        provider.stop()
        assertEquals(2, published.size)
        assertFalse(published.last().hasData)
    }

    // -------------------------------------------------- display contract

    @Test
    fun reportedFollowsActualOverRequestedAndEngineConfirmed() {
        // Fake provider output: speaker playback, headset microphone.
        val actual = ActualAudioRouteMapping.routes(
            ActualAudioSnapshot(
                communicationType = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
                communicationIsSink = true,
                voiceInputTypes = listOf(AudioDeviceInfo.TYPE_WIRED_HEADSET)
            )
        )
        assertEquals(AudioRoute.SPEAKER, actual.playback)
        assertEquals(AudioRoute.WIRED_HEADSET, actual.capture)

        val display = reportedRouteDisplay(
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = AudioRoute.BLUETOOTH,
            confirmedCapture = AudioRoute.BLUETOOTH,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = actual.playback,
            actualCapture = actual.capture
        )

        // Actual wins over both the request and the engine confirmation.
        assertEquals(AudioRoute.SPEAKER, display.primary)
        assertEquals(AudioRoute.WIRED_HEADSET, display.capture)
        // Mismatch semantics are retained: actual contradicts the request.
        assertTrue(display.mismatch)
    }

    @Test
    fun nullActualSidesKeepEngineConfirmedValues() {
        val display = reportedRouteDisplay(
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = AudioRoute.BLUETOOTH,
            confirmedCapture = AudioRoute.EARPIECE,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = null,
            actualCapture = null
        )

        assertEquals(AudioRoute.BLUETOOTH, display.primary)
        assertEquals(AudioRoute.EARPIECE, display.capture)
        assertTrue(display.mismatch)
    }

    @Test
    fun partialActualKeepsOtherEngineConfirmedSide() {
        val display = reportedRouteDisplay(
            requested = AudioRoute.BLUETOOTH,
            confirmedPlayback = AudioRoute.BLUETOOTH,
            confirmedCapture = AudioRoute.BLUETOOTH,
            legacyFallback = AudioRoute.EARPIECE,
            actualPlayback = AudioRoute.SPEAKER,
            actualCapture = null
        )

        assertEquals(AudioRoute.SPEAKER, display.primary)
        assertEquals(AudioRoute.BLUETOOTH, display.capture)
        assertTrue(display.mismatch)
    }
}
