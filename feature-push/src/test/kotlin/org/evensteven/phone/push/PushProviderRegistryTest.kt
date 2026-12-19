package org.evensteven.phone.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Semantics of [PushProviderRegistry], exercised with a recording fake
 * provider: no Android, no real transport.
 *
 * The properties under test are the registry's whole contract: a duplicate
 * id is rejected and never replaces the original, and an unknown id is
 * always reported visibly (null / Unavailable / inactive state) instead of
 * silently falling back to another provider.
 */
class PushProviderRegistryTest {

    private class FakeProvider(
        override val id: PushProviderId,
        override val kind: PushProviderKind,
        var availabilityValue: PushProviderAvailability = PushProviderAvailability.Available,
        var stateValue: PushRuntimeState = PushRuntimeState(),
    ) : PushProvider {
        var starts = 0
        var stops = 0
        var testWakeCalls = 0
        var testWakeResult = true
        val delivered = mutableListOf<PushProviderEvent>()

        override fun availability(): PushProviderAvailability = availabilityValue

        override fun state(): PushRuntimeState = stateValue

        override fun start() {
            starts++
        }

        override fun stop() {
            stops++
        }

        override fun testWake(): Boolean {
            testWakeCalls++
            return testWakeResult
        }

        override fun deliver(event: PushProviderEvent) {
            delivered += event
        }
    }

    private fun fakeProvider(
        id: PushProviderId,
        kind: PushProviderKind,
        availability: PushProviderAvailability = PushProviderAvailability.Available,
        state: PushRuntimeState = PushRuntimeState(),
    ): FakeProvider = FakeProvider(id, kind, availability, state)

    // -- registration ---------------------------------------------------

    @Test
    fun register_newProvider_returnsTrueAndGetReturnsIt() {
        val registry = PushProviderRegistry()
        val provider = fakeProvider(PushProviderId.UNIFIED_PUSH, PushProviderKind.UNIFIED_PUSH)

        assertTrue(registry.register(provider))

        assertSame(provider, registry.get(PushProviderId.UNIFIED_PUSH))
        assertEquals(setOf(PushProviderId.UNIFIED_PUSH), registry.ids())
        assertEquals(listOf(provider), registry.registered())
    }

    @Test
    fun register_duplicateId_returnsFalseAndKeepsOriginal() {
        val registry = PushProviderRegistry()
        val original = fakeProvider(PushProviderId.UNIFIED_PUSH, PushProviderKind.UNIFIED_PUSH)
        val impostor = fakeProvider(
            PushProviderId.UNIFIED_PUSH,
            PushProviderKind.UNIFIED_PUSH,
            availability = PushProviderAvailability.Unavailable("original must win"),
        )
        assertTrue(registry.register(original))

        assertFalse(registry.register(impostor))

        // No replacement: the original is still the provider behind the id.
        assertSame(original, registry.get(PushProviderId.UNIFIED_PUSH))
        assertEquals(listOf(original), registry.registered())
        assertEquals(PushProviderAvailability.Available, registry.availabilityOf(PushProviderId.UNIFIED_PUSH))
    }

    @Test(expected = IllegalArgumentException::class)
    fun constructor_withDuplicateId_throws() {
        val first = fakeProvider(PushProviderId.DIRECT_NTFY, PushProviderKind.DIRECT_NTFY)
        val second = fakeProvider(PushProviderId.DIRECT_NTFY, PushProviderKind.DIRECT_NTFY)

        PushProviderRegistry(listOf(first, second))
    }

    @Test
    fun constructor_registersEveryGivenProvider() {
        val unified = fakeProvider(PushProviderId.UNIFIED_PUSH, PushProviderKind.UNIFIED_PUSH)
        val direct = fakeProvider(PushProviderId.DIRECT_NTFY, PushProviderKind.DIRECT_NTFY)

        val registry = PushProviderRegistry(listOf(unified, direct))

        assertEquals(listOf(unified, direct), registry.registered())
        assertEquals(
            setOf(PushProviderId.UNIFIED_PUSH, PushProviderId.DIRECT_NTFY),
            registry.ids(),
        )
    }

    @Test
    fun idsAndRegistered_preserveRegistrationOrder() {
        val registry = PushProviderRegistry()
        val google = fakeProvider(PushProviderId.GOOGLE, PushProviderKind.GOOGLE)
        val unified = fakeProvider(PushProviderId.UNIFIED_PUSH, PushProviderKind.UNIFIED_PUSH)
        registry.register(google)
        registry.register(unified)

        assertEquals(listOf(PushProviderId.GOOGLE, PushProviderId.UNIFIED_PUSH), registry.ids().toList())
        assertEquals(listOf(google, unified), registry.registered())
    }

    // -- unknown ids: visible, never a fallback -------------------------

    @Test
    fun get_unknownId_returnsNullAndDoesNotFallBackToRegisteredProvider() {
        val registry = PushProviderRegistry()
        registry.register(fakeProvider(PushProviderId.UNIFIED_PUSH, PushProviderKind.UNIFIED_PUSH))
        registry.register(fakeProvider(PushProviderId.DIRECT_NTFY, PushProviderKind.DIRECT_NTFY))

        assertNull(registry.get(PushProviderId.GOOGLE))
        assertNull(registry.get(PushProviderId("no-such-provider")))
    }

    @Test
    fun availabilityOf_unknownId_returnsVisibleUnavailableReason() {
        val registry = PushProviderRegistry()
        registry.register(fakeProvider(PushProviderId.UNIFIED_PUSH, PushProviderKind.UNIFIED_PUSH))

        val availability = registry.availabilityOf(PushProviderId.GOOGLE)

        // Exact category line from the registry contract: visible to the
        // settings UI, and never the registered provider's availability.
        assertEquals(
            PushProviderAvailability.Unavailable("Push provider not available: google"),
            availability,
        )
        assertFalse(availability == PushProviderAvailability.Available)
    }

    @Test
    fun stateOf_unknownId_isVisibleStateNotExceptionAndNotAnotherProvidersState() {
        val registeredState = PushRuntimeState(
            active = true,
            connected = true,
            endpointUrl = "https://dist.example/endpoint",
            statusDetail = "Ready",
            lastWakeAtMs = 42L,
        )
        val registry = PushProviderRegistry(
            listOf(
                fakeProvider(
                    PushProviderId.UNIFIED_PUSH,
                    PushProviderKind.UNIFIED_PUSH,
                    state = registeredState,
                )
            )
        )

        // Must not throw; the unknown provider reports why it is not there.
        val state = registry.stateOf(PushProviderId.GOOGLE)

        assertEquals("Push provider not available: google", state.statusDetail)
        assertFalse(state.active)
        assertFalse(state.connected)
        assertEquals("", state.endpointUrl)
        assertFalse(state == registeredState)
    }

    @Test
    fun testWake_unknownId_returnsFalseAndCallsNoProvider() {
        val registered = fakeProvider(PushProviderId.UNIFIED_PUSH, PushProviderKind.UNIFIED_PUSH)
        val registry = PushProviderRegistry(listOf(registered))

        assertFalse(registry.testWake(PushProviderId.GOOGLE))

        assertEquals(0, registered.testWakeCalls)
    }

    // -- registered providers -------------------------------------------

    @Test
    fun available_filtersToAvailableOnlyButKeepsUnavailableRegistered() {
        val available = fakeProvider(PushProviderId.UNIFIED_PUSH, PushProviderKind.UNIFIED_PUSH)
        val unavailable = fakeProvider(
            PushProviderId.DIRECT_NTFY,
            PushProviderKind.DIRECT_NTFY,
            availability = PushProviderAvailability.Unavailable(PushStatusText.NO_DISTRIBUTOR),
        )
        val needsConfiguration = fakeProvider(
            PushProviderId.GOOGLE,
            PushProviderKind.GOOGLE,
            availability = PushProviderAvailability.NeedsConfiguration(PushStatusText.NTFY_SERVER_NOT_CONFIGURED),
        )
        val registry = PushProviderRegistry(listOf(available, unavailable, needsConfiguration))

        assertEquals(listOf(available), registry.available())

        // Filtering is not hiding: every provider stays registered so the
        // settings can show why it cannot work yet.
        assertEquals(listOf(available, unavailable, needsConfiguration), registry.registered())
    }

    @Test
    fun availabilityOf_registered_returnsThatProvidersAvailability() {
        val provider = fakeProvider(
            PushProviderId.UNIFIED_PUSH,
            PushProviderKind.UNIFIED_PUSH,
            availability = PushProviderAvailability.Unavailable(PushStatusText.NO_DISTRIBUTOR),
        )
        val registry = PushProviderRegistry(listOf(provider))

        assertEquals(
            PushProviderAvailability.Unavailable(PushStatusText.NO_DISTRIBUTOR),
            registry.availabilityOf(PushProviderId.UNIFIED_PUSH),
        )
    }

    @Test
    fun stateOf_registered_returnsThatProvidersState() {
        val providerState = PushRuntimeState(
            active = true,
            connected = false,
            endpointUrl = "https://ntfy.example.com/topic",
            statusDetail = "Connecting",
            lastWakeAtMs = 7L,
        )
        val provider = fakeProvider(
            PushProviderId.DIRECT_NTFY,
            PushProviderKind.DIRECT_NTFY,
            state = providerState,
        )
        val registry = PushProviderRegistry(listOf(provider))

        assertEquals(providerState, registry.stateOf(PushProviderId.DIRECT_NTFY))
    }

    @Test
    fun testWake_registered_delegatesToThatProviderAndReturnsItsResult() {
        val provider = fakeProvider(PushProviderId.UNIFIED_PUSH, PushProviderKind.UNIFIED_PUSH)
        val registry = PushProviderRegistry(listOf(provider))

        provider.testWakeResult = true
        assertTrue(registry.testWake(PushProviderId.UNIFIED_PUSH))
        assertEquals(1, provider.testWakeCalls)

        provider.testWakeResult = false
        assertFalse(registry.testWake(PushProviderId.UNIFIED_PUSH))
        assertEquals(2, provider.testWakeCalls)
    }

    // -- persisted choice mapping ----------------------------------------

    @Test
    fun pushMode_pushProviderId_mapsEachModeToItsOwnProvider() {
        assertEquals(PushProviderId.UNIFIED_PUSH, PushMode.UNIFIED_PUSH.pushProviderId)
        assertEquals(PushProviderId.DIRECT_NTFY, PushMode.DIRECT_NTFY.pushProviderId)
    }
}
