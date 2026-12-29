package org.evensteven.phone.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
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
}
