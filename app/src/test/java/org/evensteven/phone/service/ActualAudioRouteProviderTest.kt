package org.evensteven.phone.service

import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.ui.incall.reportedRouteDisplay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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
    fun throwingSnapshotSourcePublishesEmptyRoutesAndDoesNotCrash() {
        var boom = false
        val good = ActualAudioSnapshot(
            communicationType = AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            communicationIsSink = true,
            communicationIsSource = true
        )
        val published = mutableListOf<ActualAudioRoutes>()
        val provider = ActualAudioRouteProvider(
            audioManager = null,
            snapshotSource = { if (boom) throw IllegalStateException("audio stack exploded") else good },
            onRoutes = { published += it }
        )

        provider.start()
        assertEquals(listOf(ActualAudioRoutes(AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH)), published)

        boom = true
        // A throwing snapshot resolves to empty routes: the actual override is
        // cleared so callers fall back to the engine-confirmed values upstream.
        val sampled = provider.sample()
        assertEquals(ActualAudioRoutes(), sampled)
        assertEquals(
            listOf(
                ActualAudioRoutes(AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH),
                ActualAudioRoutes()
            ),
            published
        )
        assertFalse(published.last().hasData)
    }

    @Test
    fun throwingSnapshotSourceAtStartDoesNotCrashAndPublishesNothing() {
        val published = mutableListOf<ActualAudioRoutes>()
        val provider = ActualAudioRouteProvider(
            audioManager = null,
            snapshotSource = { throw IllegalStateException("audio stack exploded") },
            onRoutes = { published += it }
        )

        provider.start()
        assertEquals(ActualAudioRoutes(), provider.sample())
        // The empty fallback dedupes against the initial empty last value, so
        // nothing is republished while the override was never set.
        assertTrue(published.isEmpty())
    }

    @Test
    fun sampleAfterStopDoesNotRepublishQueuedCallbackGuard() {
        var boom = false
        var snapshot = ActualAudioSnapshot(
            communicationType = AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            communicationIsSink = true,
            communicationIsSource = true
        )
        val published = mutableListOf<ActualAudioRoutes>()
        val provider = ActualAudioRouteProvider(
            audioManager = null,
            snapshotSource = {
                if (boom) throw IllegalStateException("audio stack exploded") else snapshot
            },
            onRoutes = { published += it }
        )

        provider.start()
        assertEquals(listOf(ActualAudioRoutes(AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH)), published)
        provider.stop()
        assertEquals(2, published.size)
        assertFalse(published.last().hasData)

        // A queued AudioDeviceCallback after stop() only calls sample(), which
        // must not republish routes for the dead call.
        snapshot = ActualAudioSnapshot(
            communicationType = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            communicationIsSink = true
        )
        provider.sample()
        assertEquals(2, published.size)

        provider.sample()
        assertEquals(2, published.size)

        // The stale-callback guard reads before the snapshot source: a throwing
        // source after stop() neither crashes nor republishes.
        boom = true
        assertEquals(ActualAudioRoutes(), provider.sample())
        assertEquals(2, published.size)

        // A second stop() force-publishes empty routes, which dedupes against
        // the already-empty last value: no duplicate publish.
        provider.stop()
        assertEquals(2, published.size)
    }

    @Test
    fun resamplePublishesFreshRoutesWhenPlatformChangedBetweenSamples() {
        var snapshot = ActualAudioSnapshot(
            communicationType = AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            communicationIsSink = true,
            communicationIsSource = true
        )
        val published = mutableListOf<ActualAudioRoutes>()
        val provider = ActualAudioRouteProvider(
            audioManager = null,
            snapshotSource = { snapshot },
            onRoutes = { published += it }
        )

        provider.start()
        assertEquals(listOf(ActualAudioRoutes(AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH)), published)

        // #56 slice 5: the platform moved to the speaker without any
        // AudioDeviceCallback (no device add/remove fired). The resample entry
        // must re-read the source instead of serving the cached routes, so the
        // stale actual cannot hard-override the just-requested route.
        snapshot = ActualAudioSnapshot(
            communicationType = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            communicationIsSink = true
        )
        provider.sample()
        assertEquals(
            listOf(
                ActualAudioRoutes(AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH),
                ActualAudioRoutes(AudioRoute.SPEAKER)
            ),
            published
        )
        assertEquals(AudioRoute.SPEAKER, published.last().playback)
        assertNull(published.last().capture)
    }

    @Test
    fun doubleStartPublishesRoutesOnceWithoutDuplicates() {
        val snapshot = ActualAudioSnapshot(
            communicationType = AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            communicationIsSink = true,
            communicationIsSource = true
        )
        val published = mutableListOf<ActualAudioRoutes>()
        val provider = ActualAudioRouteProvider(
            audioManager = null,
            snapshotSource = { snapshot },
            onRoutes = { published += it }
        )

        provider.start()
        assertEquals(listOf(ActualAudioRoutes(AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH)), published)

        // A second start() with unchanged device state republishes nothing.
        provider.start()
        assertEquals(1, published.size)
        assertEquals(listOf(ActualAudioRoutes(AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH)), published)
    }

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

    // ------------------------------------------- registrar seam contract (#56 slice 3)

    private class FakeAudioDeviceCallbackRegistrar : AudioDeviceCallbackRegistrar {
        val registered = mutableListOf<AudioDeviceCallback>()
        val unregistered = mutableListOf<AudioDeviceCallback>()
        var registerResult = true
        var registerFailure: Throwable? = null
        private var captured: AudioDeviceCallback? = null

        override fun register(callback: AudioDeviceCallback): Boolean {
            registered += callback
            captured = callback
            registerFailure?.let { throw it }
            return registerResult
        }

        override fun unregister(callback: AudioDeviceCallback) {
            unregistered += callback
        }

        /** Dispatch the provider's registered callback exactly like the platform would. */
        fun dispatchAdded() {
            captured?.onAudioDevicesAdded(emptyArray<AudioDeviceInfo>())
        }

        fun dispatchRemoved() {
            captured?.onAudioDevicesRemoved(emptyArray<AudioDeviceInfo>())
        }
    }

    @Test
    fun registerSuccessRegistersOncePublishesRoutesAndDeviceChangesRepublish() {
        val registrar = FakeAudioDeviceCallbackRegistrar()
        var snapshot = ActualAudioSnapshot(
            communicationType = AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            communicationIsSink = true,
            communicationIsSource = true
        )
        val published = mutableListOf<ActualAudioRoutes>()
        val provider = ActualAudioRouteProvider(
            registrar = registrar,
            snapshotSource = { snapshot },
            onRoutes = { published += it }
        )

        provider.start()
        assertEquals(1, registrar.registered.size)
        assertEquals(listOf(ActualAudioRoutes(AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH)), published)

        // A platform device change reaches the provider through the seam's
        // captured callback and republishes changed routes.
        snapshot = ActualAudioSnapshot(
            communicationType = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            communicationIsSink = true
        )
        registrar.dispatchAdded()
        assertEquals(
            listOf(
                ActualAudioRoutes(AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH),
                ActualAudioRoutes(AudioRoute.SPEAKER, null)
            ),
            published
        )
        assertEquals(0, registrar.unregistered.size)
    }

    @Test
    fun registerFailureStillPublishesImmediateSampleAndRetriesOnNextStart() {
        val registrar = FakeAudioDeviceCallbackRegistrar().apply { registerResult = false }
        val snapshot = ActualAudioSnapshot(
            communicationType = AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            communicationIsSink = true,
            communicationIsSource = true
        )
        val published = mutableListOf<ActualAudioRoutes>()
        val provider = ActualAudioRouteProvider(
            registrar = registrar,
            snapshotSource = { snapshot },
            onRoutes = { published += it }
        )

        provider.start()
        assertEquals(1, registrar.registered.size)
        // CURRENT behavior pinned: the immediate sample publishes even when
        // registration failed, and nothing crashes.
        assertEquals(listOf(ActualAudioRoutes(AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH)), published)

        provider.stop()
        // Never registered: unregister is not called, and stop force-publishes empty.
        assertEquals(0, registrar.unregistered.size)
        assertEquals(2, published.size)
        assertFalse(published.last().hasData)

        // The retry-on-next-start contract: a new start registers again.
        provider.start()
        assertEquals(2, registrar.registered.size)
        assertEquals(0, registrar.unregistered.size)
    }

    @Test
    fun throwingRegistrarNeverCrashesStartOrStop() {
        val registrar = FakeAudioDeviceCallbackRegistrar().apply { registerFailure = RuntimeException("audio stack exploded") }
        val snapshot = ActualAudioSnapshot(
            communicationType = AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            communicationIsSink = true,
            communicationIsSource = true
        )
        val published = mutableListOf<ActualAudioRoutes>()
        val provider = ActualAudioRouteProvider(
            registrar = registrar,
            snapshotSource = { snapshot },
            onRoutes = { published += it }
        )

        provider.start()
        assertEquals(1, registrar.registered.size)
        assertEquals(listOf(ActualAudioRoutes(AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH)), published)

        provider.stop()
        assertEquals(0, registrar.unregistered.size)
        assertEquals(2, published.size)
        assertFalse(published.last().hasData)
    }

    @Test
    fun stopUnregistersExactlyOnceEvenOnDoubleStop() {
        val registrar = FakeAudioDeviceCallbackRegistrar()
        val snapshot = ActualAudioSnapshot(
            communicationType = AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            communicationIsSink = true,
            communicationIsSource = true
        )
        val published = mutableListOf<ActualAudioRoutes>()
        val provider = ActualAudioRouteProvider(
            registrar = registrar,
            snapshotSource = { snapshot },
            onRoutes = { published += it }
        )

        provider.start()
        assertEquals(1, registrar.registered.size)

        provider.stop()
        assertEquals(1, registrar.unregistered.size)
        assertSame(registrar.registered.single(), registrar.unregistered.single())
        assertEquals(2, published.size)
        assertFalse(published.last().hasData)

        // Double-stop still unregisters exactly once.
        provider.stop()
        assertEquals(1, registrar.unregistered.size)
        assertEquals(2, published.size)

        // Restart after stop registers again with the same provider callback.
        provider.start()
        assertEquals(2, registrar.registered.size)
        assertEquals(1, registrar.unregistered.size)
    }

    @Test
    fun queuedCallbackAfterStopDoesNotRepublishViaFakeDispatch() {
        val registrar = FakeAudioDeviceCallbackRegistrar()
        var snapshot = ActualAudioSnapshot(
            communicationType = AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            communicationIsSink = true,
            communicationIsSource = true
        )
        val published = mutableListOf<ActualAudioRoutes>()
        val provider = ActualAudioRouteProvider(
            registrar = registrar,
            snapshotSource = { snapshot },
            onRoutes = { published += it }
        )

        provider.start()
        assertEquals(listOf(ActualAudioRoutes(AudioRoute.BLUETOOTH, AudioRoute.BLUETOOTH)), published)

        // Wiring proof: a dispatch while active republishes changed routes.
        snapshot = ActualAudioSnapshot(
            communicationType = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            communicationIsSink = true
        )
        registrar.dispatchAdded()
        assertEquals(2, published.size)
        assertEquals(AudioRoute.SPEAKER, published.last().playback)

        provider.stop()
        assertEquals(3, published.size)
        assertFalse(published.last().hasData)
        assertEquals(1, registrar.unregistered.size)

        // A queued callback dispatched after stop() must not republish routes
        // for the dead call: the stale-callback guard now runs through the seam.
        snapshot = ActualAudioSnapshot(
            communicationType = AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
            communicationIsSink = true
        )
        registrar.dispatchAdded()
        registrar.dispatchRemoved()
        assertEquals(3, published.size)

        // A second stop() force-publish dedupes against the already-empty last value.
        provider.stop()
        assertEquals(3, published.size)
        assertEquals(1, registrar.unregistered.size)
    }

    @Test
    fun doubleStartRegistersOnceWithoutDuplicateRegistration() {
        val registrar = FakeAudioDeviceCallbackRegistrar()
        val snapshot = ActualAudioSnapshot(
            communicationType = AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            communicationIsSink = true,
            communicationIsSource = true
        )
        val published = mutableListOf<ActualAudioRoutes>()
        val provider = ActualAudioRouteProvider(
            registrar = registrar,
            snapshotSource = { snapshot },
            onRoutes = { published += it }
        )

        provider.start()
        provider.start()
        assertEquals(1, registrar.registered.size)
        assertEquals(0, registrar.unregistered.size)
        assertEquals(1, published.size)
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
