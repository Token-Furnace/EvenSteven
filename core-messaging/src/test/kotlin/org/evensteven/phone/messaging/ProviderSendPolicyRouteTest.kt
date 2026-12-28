package org.evensteven.phone.messaging

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * #1457 read-only review: which routes reach `sendThroughProvider` (and its `NanpNumber.sameContact`
 * re-threading to "+1...") WITHOUT the `VoipMsRecipientGuard` that `sendSipMessage` only applies on
 * the SIP branch. `sendThroughProvider`/`sendPictures` never call the guard, so any recipient
 * routed `PROVIDER` reaches a +1 sink bypassing the guard.
 */
class ProviderSendPolicyRouteTest {

    private val nanpPeer = "5195550100"   // bare national NANP number (no '+')
    private val ready = true

    @Test
    fun mediaToNanp_routesProvider_bypassingTheGuard() {
        // A picture to a bare national NANP number goes PROVIDER -> sendThroughProvider,
        // which never calls VoipMsRecipientGuard. The "+1" re-threading happens inside
        // sendThroughProvider (NanpNumber.sameContact), after the guard would have run.
        val way = ProviderSendPolicy.choose(nanpPeer, "hi", listOf(50_000), ready)
        assertEquals(ProviderSendPolicy.Way.PROVIDER, way)
    }

    @Test
    fun mediaToNanp_withoutPlus_reachesSameContactThreading() {
        // Same assertion, different shape: a bare national number with no '+' still routes PROVIDER.
        assertEquals(ProviderSendPolicy.Way.PROVIDER,
            ProviderSendPolicy.choose("2265550100", "hi", listOf(50_000), ready))
    }

    @Test
    fun explicitPlusOne_routesProvider_too() {
        // Explicit +1 also routes PROVIDER for media (correct: it's a real NANP target).
        assertEquals(ProviderSendPolicy.Way.PROVIDER,
            ProviderSendPolicy.choose("+15195550100", "hi", listOf(50_000), ready))
    }
}
