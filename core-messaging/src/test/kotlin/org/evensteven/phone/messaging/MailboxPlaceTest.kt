package org.evensteven.phone.messaging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MailboxPlaceTest {
    private val wrong = MailboxIdentity("box", "2265550100")
    private val right = MailboxIdentity("box", "2265550199")

    @Test
    fun `another mailbox is read from its start`() {
        val place = MailboxPlace("old", "c5", passedOverFor = "2265550100", resumeAt = "c2")
        assertEquals(MailboxPlace("box"), place.openedAs(wrong))
    }

    @Test
    fun `the same mailbox goes on where it was`() {
        val place = MailboxPlace("box", "c5")
        assertEquals(place, place.openedAs(wrong))
        assertEquals("a new number alone passed nothing over", place, place.openedAs(right))
    }

    @Test
    fun `a corrected number reads the passed-over texts again, not the ones before them`() {
        val place = MailboxPlace("box", "c2").passedOver(wrong.number).copy(cursor = "c5")
        assertEquals(MailboxPlace("box", "c2"), place.openedAs(right))
    }

    @Test
    fun `any other change reads nothing again and keeps the warning`() {
        val place = MailboxPlace("box", "c2").passedOver(wrong.number).copy(cursor = "c5")
        assertEquals(place, place.openedAs(wrong))
        assertEquals(place, place.openedAs(MailboxIdentity("box", null)))
    }

    @Test
    fun `later passed-over texts do not move the place of the first`() {
        val place = MailboxPlace("box", "c2").passedOver(wrong.number).copy(cursor = "c5").passedOver(wrong.number)
        assertEquals("c2", place.resumeAt)
    }

    @Test
    fun `a second wrong number still leads back to the first passed-over text`() {
        val other = MailboxIdentity("box", "2265550122")
        val place = MailboxPlace("box", "c2").passedOver(wrong.number).copy(cursor = "c5")
            .openedAs(other).passedOver(other.number).copy(cursor = "c6")
        assertEquals("c2", place.openedAs(right).cursor)
        assertNull(place.openedAs(right).passedOverFor)
    }
}
