package org.evensteven.phone.sip

import org.junit.Assert.*
import org.junit.Test

class OutgoingInviteTest {
    private val invite = OutgoingInvite<String>()
    private val events = mutableListOf<String>()

    private fun start(create: () -> String?) = invite.start(
        create = create,
        bind = { events += "bound" },
        matches = { it == "mine" },
        terminal = { it == "dead" },
        publish = { events += "published" }
    )

    @Test fun publishesBeforeRingingAndConnection() {
        val key = start {
            invite.defer("mine") { events += "ringing" }
            invite.defer("other", terminal = true) { fail() }
            invite.defer("mine") { events += "connected" }
            "mine"
        }
        assertEquals("mine", key)
        assertEquals(listOf("bound", "published", "ringing", "connected"), events)
    }

    @Test fun synchronousEndSuppressesPublicationAndEarlierRinging() {
        assertNull(start {
            invite.defer("mine") { fail() }
            invite.defer("mine", terminal = true) { fail() }
            "mine"
        })
        assertEquals(listOf("bound"), events)
    }

    @Test fun terminalSnapshotSuppressesPublicationWithoutCallback() {
        assertNull(start { "dead" })
        assertEquals(listOf("bound"), events)
    }

    @Test fun nullAndThrownInvitesDoNotLeakEventsToNextDial() {
        assertNull(start { invite.defer("mine") { fail() }; null })
        assertThrows(IllegalStateException::class.java) {
            start { invite.defer("mine") { fail() }; error("SDK") }
        }
        assertFalse(invite.active)
        assertEquals("mine", start { "mine" })
        assertEquals(listOf("bound", "published"), events)
    }

    private fun releaseDuringInvite(next: String?): String? {
        val calls = mutableMapOf("old" to "ended")
        val endedKeys = mutableSetOf("old")
        fun storedKeyOf(call: String) = calls.entries.singleOrNull { it.value == call }?.key
        return start {
            invite.dispatchState("ended", true, ::storedKeyOf) {
                val key = checkNotNull(storedKeyOf("ended"))
                calls.remove(key)
                assertTrue(endedKeys.remove(key))
                events += "released"
            }
            assertTrue(calls.isEmpty())
            assertTrue(endedKeys.isEmpty())
            invite.dispatchState("mine", false, ::storedKeyOf) { events += "ringing" }
            next
        }
    }

    @Test fun previousLegReleasedBeforeNewInvitePublishes() {
        assertEquals("mine", releaseDuringInvite("mine"))
        assertEquals(listOf("released", "bound", "published", "ringing"), events)
    }

    @Test fun previousLegReleasedEvenWhenNewInviteFails() {
        assertNull(releaseDuringInvite(null))
        assertEquals(listOf("released"), events)
    }

    @Test fun nestedDialCannotReplaceOuterCallbacks() {
        start {
            invite.defer("mine") { events += "ringing" }
            assertNull(start { error("nested") })
            "mine"
        }
        assertEquals(listOf("bound", "published", "ringing"), events)
    }
}
