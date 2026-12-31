package org.evensteven.phone.data

import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.SimServiceState
import org.evensteven.phone.model.VoiceSubscription
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SimDiscoveryBehaviorTest {
    private data class Subscription(val id: Int, val voice: Boolean)

    @Test
    fun firstNullMessageRefusalIsNotReplacedByLaterRefusal() {
        val first = firstRefusalMessage(false, null, SecurityException())
        assertEquals(true, first.first)
        assertEquals(null, first.second)

        val laterException = SecurityException("later refusal")
        val later = firstRefusalMessage(first.first, first.second, laterException)
        assertEquals(true, later.first)
        assertEquals(null, later.second)

        // Negative control: the old nullable-value check would replace the selected
        // first refusal with this later message.
        val oldNullableCheck = if (first.second == null) laterException.message else first.second
        assertEquals("later refusal", oldNullableCheck)
        assertNotEquals(later.second, oldNullableCheck)
    }

    @Test
    fun voiceSubscriptionDiscoveryKeepsOnlyVoiceAndAllowsNoActiveSubscriptions() {
        val voice = Subscription(id = 7, voice = true)
        val dataOnly = Subscription(id = 8, voice = false)

        assertEquals(listOf(voice), voiceSubscriptions(listOf(voice, dataOnly)) { it.voice })
        assertTrue(voiceSubscriptions(emptyList<Subscription>()) { it.voice }.isEmpty())
    }

    @Test(expected = IllegalStateException::class)
    fun nullActiveSubscriptionListKeepsTheExistingFailFastGuard() {
        voiceSubscriptions(null as List<Subscription>?) { it.voice }
    }

    @Test
    fun mappingDeniedForOneHandleKeepsUsableLineButMarksCoverageUncertain() {
        val ca = handle("ca")
        val india = handle("in")
        val active = listOf(
            VoiceSubscription(1, 0, "CA", 0),
            VoiceSubscription(2, 1, "IN", 0),
        )
        val voice = listOf(
            SubscriptionInfoLike(1, "CA"),
            SubscriptionInfoLike(2, "IN"),
        )
        val result = buildSimDiscoveryResult(
            active = active,
            voice = voice,
            mapped = listOf(ca to 1), // IN mapping denied/missing
            mappingDenied = true,
            accountResults = mapOf(
                ca to Result.success(PhoneAccountLike(4, selfManaged = false, enabled = true, supportsTel = true)),
            ),
            ownPackage = "com.other",
            serviceStates = mapOf(ca to SimServiceState.IN_SERVICE),
            lineId = { h -> CallLineId.Sim("pkg", "cls", h, 0) },
            componentPackage = { "com.carrier" },
        )

        assertEquals(1, result.lines.size)
        assertEquals("CA", result.lines.single().descriptor.homeCountry)
        assertTrue("coverage must fail closed when one active SIM mapping was denied", result.uncertainCoverage)
    }

    @Test
    fun metadataUnavailableForOneActiveSimKeepsUsableLineButMarksCoverageUncertain() {
        val ca = handle("ca")
        val india = handle("in")
        val active = listOf(
            VoiceSubscription(1, 0, "CA", 0),
            VoiceSubscription(2, 1, "IN", 0),
        )
        val voice = listOf(
            SubscriptionInfoLike(1, "CA"),
            SubscriptionInfoLike(2, "IN"),
        )
        val result = buildSimDiscoveryResult(
            active = active,
            voice = voice,
            mapped = listOf(ca to 1, india to 2),
            mappingDenied = false,
            accountResults = mapOf(
                ca to Result.success(PhoneAccountLike(4, selfManaged = false, enabled = true, supportsTel = true)),
                india to Result.failure(SecurityException("denied")),
            ),
            ownPackage = "com.other",
            serviceStates = mapOf(ca to SimServiceState.IN_SERVICE),
            lineId = { h -> CallLineId.Sim("pkg", "cls", h, 0) },
            componentPackage = { "com.carrier" },
        )

        assertEquals(1, result.lines.size)
        assertEquals("CA", result.lines.single().descriptor.homeCountry)
        assertTrue("metadata error should be surfaced", !result.metadataError.isNullOrBlank())
        assertTrue(result.androidRefusedRead)
        assertTrue("coverage must fail closed when one active SIM metadata is unavailable", result.uncertainCoverage)
    }

    @Test
    fun completeCoverageRemainsCertain() {
        val ca = handle("ca")
        val india = handle("in")
        val active = listOf(VoiceSubscription(1, 0, "CA", 0), VoiceSubscription(2, 1, "IN", 0))
        val voice = listOf(SubscriptionInfoLike(1, "CA"), SubscriptionInfoLike(2, "IN"))
        val result = buildSimDiscoveryResult(
            active = active,
            voice = voice,
            mapped = listOf(ca to 1, india to 2),
            mappingDenied = false,
            accountResults = mapOf(
                ca to Result.success(PhoneAccountLike(4, selfManaged = false, enabled = true, supportsTel = true)),
                india to Result.success(PhoneAccountLike(4, selfManaged = false, enabled = true, supportsTel = true)),
            ),
            ownPackage = "com.other",
            serviceStates = mapOf(ca to SimServiceState.IN_SERVICE, india to SimServiceState.IN_SERVICE),
            lineId = { h -> CallLineId.Sim("pkg", "cls", h, 0) },
            componentPackage = { "com.carrier" },
        )
        assertEquals(2, result.lines.size)
        assertEquals(false, result.uncertainCoverage)
    }

    private fun handle(id: String): String = id
}
