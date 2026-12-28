package org.evensteven.phone.messaging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MailboxPlaceTest {
    private val wrong = MailboxIdentity("box", "2265550100")
    private val right = MailboxIdentity("box", "2265550199")
    private val hour = 3_600_000L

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
    fun `a failed poll warns only after a silence past the retention`() {
        val ok = MailboxPlace("box").polledOk(10 * hour)
        assertEquals(10 * hour, ok.lastOkMs)
        assertEquals(0, ok.gapAtMs)
        val soon = ok.pollFailed(11 * hour)
        assertEquals(0, soon.gapAtMs)
        val late = ok.pollFailed(23 * hour)
        assertEquals(23 * hour, late.gapAtMs)
        // Exactly at the boundary is not yet a gap.
        assertEquals(0, ok.pollFailed(22 * hour).gapAtMs)
    }

    @Test
    fun `a successful poll after a long silence warns and the warning sticks`() {
        // Offline past retention while no poll ran at all: entries expired.
        val place = MailboxPlace("box").polledOk(0).polledOk(1 * hour)
        val back = place.polledOk(50 * hour)
        assertEquals(50 * hour, back.gapAtMs)
        assertEquals(50 * hour, back.lastOkMs)
        // Later polls keep the warning; a fresh mailbox starts clean.
        assertEquals(50 * hour, back.polledOk(51 * hour).gapAtMs)
        assertEquals(MailboxPlace("other"), back.openedAs(MailboxIdentity("other", null)))
    }

    @Test
    fun `a mailbox that never answered warns from its first poll`() {
        // Review D4: lastOkMs stays 0 forever on a dead topic; the first
        // recorded poll becomes the anchor so the warning still fires.
        val first = MailboxPlace("box").pollFailed(10 * hour)
        assertEquals(10 * hour, first.firstPollMs)
        assertEquals(0, first.gapAtMs)
        assertEquals(0, first.pollFailed(22 * hour).gapAtMs)
        assertEquals(23 * hour, first.pollFailed(23 * hour).gapAtMs)
    }

    @Test
    fun `a number change on the same mailbox keeps the gap warning`() {
        // Review D5: only a different mailbox (new key) starts clean.
        val warned = MailboxPlace("box", "c2").passedOver(wrong.number)
            .polledOk(1 * hour).polledOk(50 * hour)
        val reopened = warned.openedAs(right)
        assertEquals(50 * hour, reopened.gapAtMs)
        assertEquals(50 * hour, reopened.lastOkMs)
        assertEquals("c2", reopened.cursor)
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
