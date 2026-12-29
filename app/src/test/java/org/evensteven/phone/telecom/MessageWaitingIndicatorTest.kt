package org.evensteven.phone.telecom

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1464 acceptance 1: fake listener, two SIMs, set and clear, permission missing. */
class MessageWaitingIndicatorTest {

    private class FakePlatform : MessageWaitingPlatform {
        var active: Set<Int> = emptySet()
        val registered = linkedMapOf<Int, ((Boolean) -> Unit)?>()
        val subListeners = mutableListOf<() -> Unit>()
        var refuseRegistrations = false
        var refuseSubscriptionsRead = false
        var vmNumbers = mutableMapOf<Int, String?>()
        var subscriptionsWatcher: AutoCloseable? = null

        override fun activeSubscriptionIds(): Set<Int> =
            if (refuseSubscriptionsRead) throw SecurityException("no permission") else active

        override fun registerMessageWaiting(subId: Int, onChange: (Boolean) -> Unit): AutoCloseable? {
            if (refuseRegistrations) throw SecurityException("register refused")
            registered[subId] = onChange
            // Platform contract: registration delivers the current value once.
            onChange(false)
            return AutoCloseable { registered.remove(subId) }
        }

        override fun onSubscriptionsChanged(callback: () -> Unit): AutoCloseable? {
            subscriptionsWatcher = AutoCloseable { subListeners.remove(callback) }
            subListeners.add(callback)
            return subscriptionsWatcher
        }

        override fun voiceMailNumber(subId: Int): String? = vmNumbers[subId]

        fun fire(subId: Int, waiting: Boolean) {
            registered[subId]?.invoke(waiting)
        }
    }

    private fun stateOf(indicator: MessageWaitingIndicator): Map<Int, Boolean> =
        runBlocking { indicator.waitingBySubId.first() }

    @Test fun twoSimsSetAndClearIndependently() {
        val platform = FakePlatform().apply { active = setOf(11, 22) }
        val indicator = MessageWaitingIndicator(platform)
        indicator.start()
        assertEquals(setOf(11, 22), platform.registered.keys)

        platform.fire(11, true)
        assertEquals(mapOf(11 to true, 22 to false), stateOf(indicator))

        platform.fire(22, true)
        assertEquals(mapOf(11 to true, 22 to true), stateOf(indicator))

        platform.fire(11, false)
        assertEquals(mapOf(11 to false, 22 to true), stateOf(indicator))

        platform.fire(22, false)
        assertEquals(mapOf(11 to false, 22 to false), stateOf(indicator))
        indicator.stop()
    }

    @Test fun badgeLinesOnlyWaitingSims() {
        val platform = FakePlatform().apply { active = setOf(11, 22) }
        val indicator = MessageWaitingIndicator(platform)
        indicator.start()
        platform.fire(22, true)
        val waiting = runBlocking { indicator.waitingBySubId.first() }.filterValues { it }.keys
        assertEquals(setOf(22), waiting)
        indicator.stop()
    }

    @Test fun removedSubscriptionStopsTracking() {
        val platform = FakePlatform().apply { active = setOf(11) }
        val indicator = MessageWaitingIndicator(platform)
        indicator.start()
        platform.fire(11, true)
        platform.active = setOf()
        platform.subListeners.forEach { it.invoke() }
        assertTrue(stateOf(indicator).isEmpty())
        assertTrue(platform.registered.isEmpty())
        indicator.stop()
    }

    @Test fun newSubscriptionRegistersOnChange() {
        val platform = FakePlatform().apply { active = setOf() }
        val indicator = MessageWaitingIndicator(platform)
        indicator.start()
        platform.active = setOf(33)
        platform.subListeners.forEach { it.invoke() }
        assertEquals(setOf(33), platform.registered.keys)
        platform.fire(33, true)
        assertEquals(mapOf(33 to true), stateOf(indicator))
        indicator.stop()
    }

    @Test fun permissionMissingHidesEverything() {
        val platform = FakePlatform().apply { active = setOf(11); refuseRegistrations = true }
        val indicator = MessageWaitingIndicator(platform)
        indicator.start()
        assertTrue(platform.registered.isEmpty())
        assertTrue(stateOf(indicator).isEmpty())
        indicator.stop()
    }

    @Test fun subscriptionReadPermissionLossClearsRegistrations() {
        val platform = FakePlatform().apply { active = setOf(11) }
        val indicator = MessageWaitingIndicator(platform)
        indicator.start()
        platform.fire(11, true)
        platform.refuseSubscriptionsRead = true
        platform.active = setOf()
        platform.subListeners.forEach { it.invoke() }
        assertTrue(platform.registered.isEmpty())
        assertTrue(stateOf(indicator).isEmpty())
        indicator.stop()
    }

    @Test fun voiceMailNumberPassesThrough() {
        val platform = FakePlatform().apply { vmNumbers[11] = "555-0100" }
        val indicator = MessageWaitingIndicator(platform)
        assertEquals("555-0100", indicator.voiceMailNumber(11))
        assertEquals(null, indicator.voiceMailNumber(22))
    }
}
