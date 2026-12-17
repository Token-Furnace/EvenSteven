package org.evensteven.phone.data

import org.evensteven.phone.model.VoiceSubscription
import org.evensteven.phone.model.matchSubscriptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SimDiscoveryTest {
    private val physical = VoiceSubscription(42, 0, "Personal", 0)
    private val embedded = VoiceSubscription(17, 1, "Work", 0)
    private val both = listOf(physical, embedded)

    @Test fun matchesBySubscriptionAndSortsByLogicalSlot() {
        val accounts = listOf("work" to 17, "personal" to 42)
        val expected = listOf("personal" to physical, "work" to embedded)
        assertEquals(expected, matchSubscriptions(accounts, both))
        assertEquals(expected, matchSubscriptions(accounts.reversed(), both.reversed()))
    }

    @Test fun followsSubscriptionsWhenLogicalSlotsSwap() {
        val accounts = listOf("personal" to physical.id, "work" to embedded.id)
        assertEquals(listOf("personal" to physical, "work" to embedded), matchSubscriptions(accounts, both))

        val movedPhysical = physical.copy(slot = 1)
        val movedEmbedded = embedded.copy(slot = 0)
        assertEquals(
            listOf("work" to movedEmbedded, "personal" to movedPhysical),
            matchSubscriptions(accounts, listOf(movedPhysical, movedEmbedded))
        )
    }

    @Test fun retainsSecondSlotWhenFirstIsDisabled() {
        val lines = matchSubscriptions(listOf("work" to 17), listOf(embedded))
        assertEquals(1, lines.single().second.slot)
    }

    @Test fun neverSubstitutesAnotherSubscription() {
        assertTrue(matchSubscriptions(listOf("removed" to 17), listOf(physical)).isEmpty())
    }

    @Test fun ignoresUnmappedCallingProviders() {
        val accounts = listOf("voip" to -1, "work" to 17)
        assertEquals(listOf("work" to embedded), matchSubscriptions(accounts, both))
    }

    @Test fun rejectsSentinelsEvenWhenBothSourcesAgree() {
        for (id in listOf(-1, Int.MAX_VALUE)) {
            assertTrue(matchSubscriptions(listOf("a" to id), listOf(physical.copy(id = id))).isEmpty())
        }
    }

    @Test fun refusesAmbiguousMappings() {
        val account = "a" to 42
        assertTrue(matchSubscriptions(listOf(account, "b" to 42), both).isEmpty())
        assertTrue(matchSubscriptions(listOf(account), both + physical).isEmpty())
    }

    @Test fun rejectsMissingSlot() {
        assertTrue(matchSubscriptions(listOf("a" to 42), listOf(physical.copy(slot = -1))).isEmpty())
    }

    @Test fun conflictingHandleNeverRepresentsTwoActiveSubscriptions() {
        data class Handle(val id: String)
        val first = Handle("shared") to physical.id
        val second = Handle("shared") to embedded.id
        val other = VoiceSubscription(99, 2, "Other", 0)
        val control = Handle("unique") to other.id
        val active = both + other
        for (rows in listOf(listOf(first, second), listOf(first, first, second))) {
            val accounts = rows + control
            val expected = listOf(control.first to other)
            assertEquals(expected, matchSubscriptions(accounts, active))
            assertEquals(expected, matchSubscriptions(accounts.reversed(), active.reversed()))
        }
    }
}
