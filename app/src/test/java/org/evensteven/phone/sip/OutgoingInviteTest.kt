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

    @Test fun nestedDialCannotReplaceOuterCallbacks() {
        start {
            invite.defer("mine") { events += "ringing" }
            assertNull(start { error("nested") })
            "mine"
        }
        assertEquals(listOf("bound", "published", "ringing"), events)
    }
}
