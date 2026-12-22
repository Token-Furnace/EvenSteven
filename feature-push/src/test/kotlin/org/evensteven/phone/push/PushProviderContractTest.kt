package org.evensteven.phone.push

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Provider-architecture contract for the #19 push stack (slice 7 part C).
 *
 * The architecture promise is "one provider interface for all": UnifiedPush,
 * direct ntfy and the optional Google module must present the same lifecycle
 * (start / stop / test-wake) and deliver a wake into [PushSession] unchanged.
 * The production interface is owned by slice 7 parts A/B; this suite pins the
 * behaviour any provider implementation must preserve, running against the
 * real [PushSession] as the [PushProviderHost] with the shared pure-JVM fakes.
 *
 * Each shape subclass supplies only what differs: the [PushMode] and how an
 * inbound provider event arrives ([inboundEvent]).
 */
abstract class PushProviderContractTest {

    /** One provider shape wired to a real PushSession plus the shared fakes. */
    class Harness(
        val settings: FakeSettings,
        val callbacks: FakeCallbacks,
        val unifiedPush: FakeUnifiedPush,
        val factory: FakeClientFactory,
        val scheduler: QueuedScheduler,
        val wakeLock: RecordingWakeLock,
        val session: PushSession,
        val provider: PushProvider,
    )

    /** The transport this shape selects in the settings. */
    abstract val mode: PushMode

    /** Inbound provider event exactly as this provider shape delivers it. */
    abstract val inboundEvent: PushProviderEvent

    fun newHarness(
        mode: PushMode = this.mode,
        distributor: String = "org.example.dist",
        serverUrl: String = "https://ntfy.example.com",
    ): Harness {
        val settings = FakeSettings().apply {
            this.mode = mode
            this.distributor = distributor
            this.serverUrl = serverUrl
        }
        val callbacks = FakeCallbacks()
        val unifiedPush = FakeUnifiedPush()
        val factory = FakeClientFactory()
        val scheduler = QueuedScheduler()
        val wakeLock = RecordingWakeLock()
        val session = PushSession(
            settings = settings,
            wakeCallbacks = callbacks,
            unifiedPush = unifiedPush,
            clientFactory = factory,
            scheduler = scheduler,
            wakeLock = wakeLock,
            clock = FixedClock(),
            webPushKeys = FakeKeys(),
            elapsed = FixedClock(),
            decrypt = { _, _ -> null },
        )
        val unifiedPushProvider = UnifiedPushProvider(session, settings, unifiedPush)
        val directNtfyProvider = DirectNtfyProvider(session, settings)
        val provider =
            if (mode == PushMode.DIRECT_NTFY) directNtfyProvider else unifiedPushProvider
        return Harness(settings, callbacks, unifiedPush, factory, scheduler, wakeLock, session, provider)
    }

    /** Transport starts: SSE clients created (direct) or distributor registrations sent (UnifiedPush). */
    private fun transportStarts(h: Harness): Int =
        if (h.settings.mode == PushMode.DIRECT_NTFY) h.factory.created.sumOf { it.starts }
        else h.unifiedPush.registers.size

    // -- lifecycle parity: start / stop / test-wake ----------------------

    @Test
    fun start_activatesTheSession() {
        val h = newHarness()
        h.provider.start()
        assertTrue(h.session.state.active)
    }

    @Test
    fun stop_deactivatesTheSession() {
        val h = newHarness()
        h.provider.start()
        h.provider.stop()
        assertFalse(h.session.state.active)
        assertFalse(h.session.state.connected)
    }

    @Test
    fun stop_isIdempotent() {
        val h = newHarness()
        h.provider.start()
        h.provider.stop()
        h.provider.stop()
        assertFalse(h.session.state.active)
        assertFalse(h.session.state.connected)
    }

    @Test
    fun restartAfterStop_startsExactlyOneFreshTransport() {
        val h = newHarness()
        h.provider.start()
        h.provider.stop()
        val before = transportStarts(h)
        h.provider.start()
        assertEquals(before + 1, transportStarts(h))
    }

    @Test
    fun unavailableProvider_startsNothingAndExplains() {
        // UnifiedPush: no distributor installed/configured. Direct ntfy: no
        // usable server URL. Both must leave the session active but
        // disconnected, with a non-empty human status, and must not start a
        // transport or throw. The provider itself reports not-Available.
        val h = if (mode == PushMode.UNIFIED_PUSH) {
            newHarness(distributor = "").also { it.unifiedPush.discovered = "" }
        } else {
            newHarness(serverUrl = "")
        }
        assertNotEquals(PushProviderAvailability.Available, h.provider.availability())
        h.provider.start()
        assertTrue(h.session.state.active)
        assertFalse(h.session.state.connected)
        assertTrue(h.session.state.statusDetail.isNotBlank())
        assertEquals(0, transportStarts(h))
        assertEquals(0, h.wakeLock.acquisitions)
    }

    @Test
    fun testWake_wakesSipExactlyOnce() {
        val h = newHarness()
        h.provider.start()
        assertTrue(h.provider.testWake())
        h.scheduler.runAll()
        assertEquals(1, h.wakeLock.acquisitions)
        assertEquals(1, h.callbacks.serviceStarts)
        assertEquals(1, h.callbacks.wakes)
        assertEquals(1_000L, h.session.state.lastWakeAtMs)
    }

    @Test
    fun testWake_doesNotTouchTheTransport() {
        val h = newHarness()
        h.provider.start()
        val before = transportStarts(h)
        assertTrue(h.provider.testWake())
        h.scheduler.runAll()
        assertEquals(before, transportStarts(h))
        assertEquals(0, h.unifiedPush.unregisters.size)
        assertTrue(h.factory.created.all { it.stops == 0 })
    }

    @Test
    fun testWake_worksBeforeStart() {
        // The TEST button may be pressed while the transport is stopped:
        // proving the wake path must not depend on transport state.
        val h = newHarness()
        assertTrue(h.provider.testWake())
        h.scheduler.runAll()
        assertEquals(1, h.callbacks.wakes)
        assertEquals(1, h.callbacks.serviceStarts)
    }

    @Test
    fun testWake_unavailableDeliversNothing() {
        // While unavailable the TEST button delivers nothing and returns
        // false (A's rule), whatever the transport state.
        val h = if (mode == PushMode.UNIFIED_PUSH) {
            newHarness(distributor = "").also { it.unifiedPush.discovered = "" }
        } else {
            newHarness(serverUrl = "")
        }
        assertFalse(h.provider.testWake())
        h.scheduler.runAll()
        assertEquals(0, h.wakeLock.acquisitions)
        assertEquals(0, h.callbacks.wakes)
        assertEquals(0, h.callbacks.serviceStarts)
    }

    // -- wake delivery into PushSession ---------------------------------

    @Test
    fun inboundProviderWake_wakesSipExactlyOnce() {
        val h = newHarness()
        h.provider.start()
        h.provider.deliver(inboundEvent)
        h.scheduler.runAll()
        assertEquals(1, h.wakeLock.acquisitions)
        assertEquals(1, h.callbacks.serviceStarts)
        assertEquals(1, h.callbacks.wakes)
        assertEquals(1_000L, h.session.state.lastWakeAtMs)
    }

    @Test
    fun inboundProviderWake_isNotDuplicatedByTestWakePath() {
        val h = newHarness()
        h.provider.start()
        h.provider.deliver(inboundEvent)
        h.scheduler.runAll()
        // A wake is one wake: no queued task may wake SIP a second time.
        h.scheduler.runAll()
        assertEquals(1, h.callbacks.wakes)
    }

    @Test
    fun disabledSession_publishesInactiveState() {
        val h = newHarness()
        h.settings.enabled = false
        h.provider.start()
        assertFalse(h.session.state.active)
        assertFalse(h.session.state.connected)
        assertEquals("", h.session.state.endpointUrl)
        assertEquals(0, transportStarts(h))
    }

    @Test
    fun modeSwitch_stopsTheOtherShape() {
        val h = newHarness()
        h.session.startOrUpdate()
        h.settings.mode = if (mode == PushMode.UNIFIED_PUSH) PushMode.DIRECT_NTFY else PushMode.UNIFIED_PUSH
        h.session.startOrUpdate()
        // Direct clients from the old shape are stopped when leaving direct.
        // Leaving UnifiedPush unregisters the current distributor once (fault
        // F3 fix); entering UnifiedPush from direct does not unregister.
        val expectedUnregisters = if (mode == PushMode.UNIFIED_PUSH) 1 else 0
        assertEquals(expectedUnregisters, h.unifiedPush.unregisters.size)
        if (h.settings.mode == PushMode.UNIFIED_PUSH) {
            assertTrue(h.factory.created.all { it.stops == 1 })
        } else {
            assertTrue(h.unifiedPush.registers.isNotEmpty())
        }
    }

    @Test
    fun modeSwitch_oldProviderStartStopLeaveHostUntouched() {
        // A's adapters guard on settings.pushMode, so after a mode switch the
        // old shape's provider must not drive the host anymore.
        val h = newHarness()
        h.session.startOrUpdate()
        h.settings.mode = if (mode == PushMode.UNIFIED_PUSH) PushMode.DIRECT_NTFY else PushMode.UNIFIED_PUSH
        h.session.startOrUpdate()
        val before = transportStarts(h)
        val registersBefore = h.unifiedPush.registers.size
        val unregistersBefore = h.unifiedPush.unregisters.size // switch-away unregister already counted (F3 fix)
        h.provider.start()
        h.provider.stop()
        assertEquals(before, transportStarts(h))
        assertEquals(registersBefore, h.unifiedPush.registers.size)
        assertEquals(unregistersBefore, h.unifiedPush.unregisters.size)
    }
}

/** UnifiedPush shape: the provider event arrives as a connector MESSAGE broadcast. */
class UnifiedPushShapeProviderContractTest : PushProviderContractTest() {

    override val mode = PushMode.UNIFIED_PUSH

    override val inboundEvent: PushProviderEvent = PushProviderEvent.Message(byteArrayOf(1, 2, 3))

    @Test
    fun encryptedWakeWithDeviceKeys_wakes() {
        val h = newHarness()
        h.settings.webPushEncrypted = true
        val session = PushSession(
            settings = h.settings,
            wakeCallbacks = h.callbacks,
            unifiedPush = h.unifiedPush,
            clientFactory = h.factory,
            scheduler = h.scheduler,
            wakeLock = h.wakeLock,
            clock = FixedClock(),
            webPushKeys = FakeKeys(),
            elapsed = FixedClock(),
            decrypt = { _, _ -> "{\"type\":\"call\"}".toByteArray() },
        )
        session.startOrUpdate()
        session.handleUnifiedPushMessage(byteArrayOf(9))
        h.scheduler.runAll()
        assertEquals(1, h.callbacks.wakes)
    }

    @Test
    fun encryptedWakeThatCannotDecrypt_isSuppressed() {
        val h = newHarness()
        h.settings.webPushEncrypted = true
        h.session.startOrUpdate()
        h.session.handleUnifiedPushMessage(byteArrayOf(9))
        h.scheduler.runAll()
        assertEquals(0, h.wakeLock.acquisitions)
        assertEquals(0, h.callbacks.wakes)
        assertTrue(h.callbacks.logs.any { it.contains("not encrypted") })
    }

    @Test
    fun cancelPayload_isSuppressed() {
        val h = newHarness()
        h.settings.webPushEncrypted = true
        val session = PushSession(
            settings = h.settings,
            wakeCallbacks = h.callbacks,
            unifiedPush = h.unifiedPush,
            clientFactory = h.factory,
            scheduler = h.scheduler,
            wakeLock = h.wakeLock,
            clock = FixedClock(),
            webPushKeys = FakeKeys(),
            elapsed = FixedClock(),
            decrypt = { _, _ -> "{\"type\":\"cancel\"}".toByteArray() },
        )
        session.startOrUpdate()
        session.handleUnifiedPushMessage(byteArrayOf(9))
        h.scheduler.runAll()
        assertEquals(0, h.callbacks.wakes)
        assertTrue(h.callbacks.logs.any { it.contains("cancelled") })
    }
}

/** Direct-ntfy shape: the provider event arrives as a bare wake. */
class DirectNtfyShapeProviderContractTest : PushProviderContractTest() {

    override val mode = PushMode.DIRECT_NTFY

    override val inboundEvent: PushProviderEvent = PushProviderEvent.Wake

    @Test
    fun sseClientOnWakeCallback_wakesSipExactlyOnce() {
        // The SSE transport callback itself stays session-level: it pins the
        // factory wiring, not the provider seam.
        val h = newHarness()
        h.session.startOrUpdate()
        checkNotNull(h.factory.lastOnWake) { "direct client was created" }.invoke()
        h.scheduler.runAll()
        assertEquals(1, h.wakeLock.acquisitions)
        assertEquals(1, h.callbacks.serviceStarts)
        assertEquals(1, h.callbacks.wakes)
        assertEquals(1_000L, h.session.state.lastWakeAtMs)
    }
}

/**
 * Cross-shape parity: both shapes must produce the same observable wake.
 */
class PushProviderShapeParityTest {

    private fun wakeEffects(mode: PushMode): List<Any> {
        val suite = if (mode == PushMode.UNIFIED_PUSH) {
            UnifiedPushShapeProviderContractTest()
        } else {
            DirectNtfyShapeProviderContractTest()
        }
        val h = suite.newHarness()
        h.session.startOrUpdate()
        h.provider.deliver(suite.inboundEvent)
        h.scheduler.runAll()
        return listOf(
            h.wakeLock.acquisitions,
            h.callbacks.serviceStarts,
            h.callbacks.wakes,
            h.session.state.lastWakeAtMs,
            h.callbacks.logs.count { it.contains("waking SIP") },
        )
    }

    @Test
    fun inboundWakeEffects_areIdenticalForBothShapes() {
        assertEquals(wakeEffects(PushMode.UNIFIED_PUSH), wakeEffects(PushMode.DIRECT_NTFY))
    }

    @Test
    fun testWakeEffects_areIdenticalForBothShapes() {
        val effects = listOf(PushMode.UNIFIED_PUSH, PushMode.DIRECT_NTFY).map { mode ->
            val suite = if (mode == PushMode.UNIFIED_PUSH) {
                UnifiedPushShapeProviderContractTest()
            } else {
                DirectNtfyShapeProviderContractTest()
            }
            val h = suite.newHarness()
            h.session.startOrUpdate()
            assertTrue(h.provider.testWake())
            h.scheduler.runAll()
            listOf(
                h.wakeLock.acquisitions,
                h.callbacks.serviceStarts,
                h.callbacks.wakes,
                h.session.state.lastWakeAtMs,
            )
        }
        assertEquals(effects[0], effects[1])
    }
}

/** Provider contract pins against a recording host, no session involved. */
class PushProviderHostContractTest {

    @Test
    fun unifiedPushProvider_deliversMessageBytesVerbatim() {
        val host = RecordingProviderHost()
        val settings = FakeSettings().apply { mode = PushMode.UNIFIED_PUSH }
        val unifiedPush = FakeUnifiedPush()
        val provider = UnifiedPushProvider(host, settings, unifiedPush)
        provider.deliver(PushProviderEvent.Message(byteArrayOf(1, 2, 3)))
        assertEquals(1, host.messages.size)
        assertArrayEquals(byteArrayOf(1, 2, 3), host.messages[0])
        assertEquals(0, host.wakes)
    }

    @Test
    fun unifiedPushProvider_deliverWake_wakesHostOnce() {
        val host = RecordingProviderHost()
        val settings = FakeSettings().apply { mode = PushMode.UNIFIED_PUSH }
        val provider = UnifiedPushProvider(host, settings, FakeUnifiedPush())
        provider.deliver(PushProviderEvent.Wake)
        assertEquals(1, host.wakes)
        assertTrue(host.messages.isEmpty())
    }

    @Test
    fun unifiedPushProvider_testWakeFalseWhenUnavailableDeliversNothing() {
        val host = RecordingProviderHost()
        val settings = FakeSettings().apply {
            mode = PushMode.UNIFIED_PUSH
            distributor = ""
        }
        val unifiedPush = FakeUnifiedPush().also { it.discovered = "" }
        val provider = UnifiedPushProvider(host, settings, unifiedPush)
        assertEquals(PushProviderAvailability.Unavailable(PushStatusText.NO_DISTRIBUTOR), provider.availability())
        assertFalse(provider.testWake())
        assertEquals(0, host.wakes)
        assertTrue(host.messages.isEmpty())
    }

    @Test
    fun unifiedPushProvider_testWakeAvailable_wakesHostOnce() {
        val host = RecordingProviderHost()
        val settings = FakeSettings().apply {
            mode = PushMode.UNIFIED_PUSH
            distributor = "org.example.dist"
        }
        val provider = UnifiedPushProvider(host, settings, FakeUnifiedPush())
        assertEquals(PushProviderAvailability.Available, provider.availability())
        assertTrue(provider.testWake())
        assertEquals(1, host.wakes)
    }

    @Test
    fun directNtfyProvider_availabilityMapping() {
        val blank = FakeSettings().apply {
            mode = PushMode.DIRECT_NTFY
            serverUrl = ""
        }
        assertEquals(
            PushProviderAvailability.NeedsConfiguration(PushStatusText.NTFY_SERVER_NOT_CONFIGURED),
            DirectNtfyProvider(RecordingProviderHost(), blank).availability(),
        )
        val invalid = FakeSettings().apply {
            mode = PushMode.DIRECT_NTFY
            serverUrl = "not a url"
        }
        assertEquals(
            PushProviderAvailability.Unavailable(PushStatusText.INVALID_NTFY_SERVER),
            DirectNtfyProvider(RecordingProviderHost(), invalid).availability(),
        )
        val ok = FakeSettings().apply {
            mode = PushMode.DIRECT_NTFY
            serverUrl = "https://ntfy.example.com"
        }
        assertEquals(
            PushProviderAvailability.Available,
            DirectNtfyProvider(RecordingProviderHost(), ok).availability(),
        )
    }

    @Test
    fun directNtfyProvider_testWakeFalseWhenUnavailableDeliversNothing() {
        val host = RecordingProviderHost()
        val settings = FakeSettings().apply {
            mode = PushMode.DIRECT_NTFY
            serverUrl = ""
        }
        val provider = DirectNtfyProvider(host, settings)
        assertFalse(provider.testWake())
        assertEquals(0, host.wakes)
        assertEquals(0, host.starts)
    }

    @Test
    fun directNtfyProvider_deliverWake_wakesHostOnce() {
        val host = RecordingProviderHost()
        val settings = FakeSettings().apply {
            mode = PushMode.DIRECT_NTFY
            serverUrl = "https://ntfy.example.com"
        }
        val provider = DirectNtfyProvider(host, settings)
        provider.deliver(PushProviderEvent.Wake)
        assertEquals(1, host.wakes)
        provider.deliver(PushProviderEvent.Message(byteArrayOf(9)))
        assertEquals(2, host.wakes)
        assertTrue(host.messages.isEmpty())
    }

    @Test
    fun registry_rejectsDuplicateIdAndReportsUnknown() {
        val host = RecordingProviderHost()
        val settings = FakeSettings().apply { mode = PushMode.UNIFIED_PUSH }
        val unified = UnifiedPushProvider(host, settings, FakeUnifiedPush())
        val direct = DirectNtfyProvider(host, settings)
        val registry = PushProviderRegistry(listOf(unified, direct))
        assertFalse(registry.register(UnifiedPushProvider(host, settings, FakeUnifiedPush())))
        assertEquals(
            setOf("unifiedpush", "direct-ntfy"),
            registry.ids().map { it.value }.toSet(),
        )
        assertTrue(registry.get(PushProviderId.UNIFIED_PUSH) === unified)
        assertEquals(
            PushProviderAvailability.Unavailable("Push provider not available: google"),
            registry.availabilityOf(PushProviderId.GOOGLE),
        )
        assertEquals(
            PushRuntimeState(active = false, statusDetail = "Push provider not available: google"),
            registry.stateOf(PushProviderId.GOOGLE),
        )
        assertFalse(registry.testWake(PushProviderId.GOOGLE))
        assertTrue(registry.registered().containsAll(listOf(unified, direct)))
    }
}
