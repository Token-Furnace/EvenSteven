package org.evensteven.phone.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PeerIdentityTest {
    private val number = "+19025550123"

    @Test fun `saved contact with another sent name keeps both`() {
        val p = PeerIdentity.of("Ann Example", "Bank Security", number)
        assertEquals("Ann Example", p.title)
        assertEquals("Bank Security", p.sentName)
        assertEquals(number, p.number)
    }

    @Test fun `formatting alone is no difference`() {
        assertNull(PeerIdentity.of("Ann Example", "  ANN   example. ", number).sentName)
    }

    @Test fun `accents are a difference`() {
        assertEquals("José", PeerIdentity.of("Jose", "José", number).sentName)
    }

    @Test fun `unsaved shows the number as title and the sent name apart`() {
        val p = PeerIdentity.of(null, "Ann Example", number)
        assertEquals(number, p.title)
        assertEquals("Ann Example", p.sentName)
        assertNull(p.number)
    }

    @Test fun `sent name that is only the number is dropped`() {
        assertNull(PeerIdentity.of(null, "(902) 555-0123", number).sentName)
        assertNull(PeerIdentity.of(null, "1001", "sip:1001@pbx.example").sentName)
    }

    @Test fun `sent name cannot forge a second line`() {
        assertEquals("Eve Saved contact: Ann", PeerIdentity.of(null, "Eve\n\u202ESaved contact: Ann", number).sentName)
    }

    @Test fun `nothing known`() {
        assertNull(PeerIdentity.of(null, " ", "").title)
    }
}
