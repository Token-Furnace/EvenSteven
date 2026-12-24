package org.evensteven.phone.ui.settings

import org.evensteven.phone.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MailboxProblemTest {
    @Test
    fun `a line without a phone number says that no text can arrive`() {
        assertEquals(R.string.mailbox_no_number, mailboxProblem(did = "", user = "123456_phone", sawOtherNumber = false))
        assertEquals(R.string.mailbox_no_number, mailboxProblem(did = "12", user = "2265550100", sawOtherNumber = true))
    }

    @Test
    fun `texts for another number are reported`() {
        assertEquals(R.string.mailbox_other_number, mailboxProblem(did = "2265550100", user = "123456_phone", sawOtherNumber = true))
    }

    @Test
    fun `a mailbox gap is reported when the number is fine`() {
        // #1142: after a silence longer than the retention, texts may be
        // missing even though polling works again.
        assertEquals(
            R.string.mailbox_gap_warning,
            mailboxProblem(did = "2265550100", user = "123456_phone", sawOtherNumber = false, mailboxGap = true),
        )
    }

    @Test
    fun `the off warning shows only without mailbox and without relay`() {
        // #1125: long texts and pictures never arrive over plain SIP.
        assertTrue(mailboxOffWarning(topicUrl = null, hasRelay = false))
        assertFalse(mailboxOffWarning(topicUrl = "https://example.invalid/topic", hasRelay = false))
        assertFalse(mailboxOffWarning(topicUrl = null, hasRelay = true))
    }

    @Test
    fun `a number from either place is enough`() {
        assertNull(mailboxProblem(did = "2265550100", user = "123456_phone", sawOtherNumber = false))
        assertNull(mailboxProblem(did = "", user = "12265550100", sawOtherNumber = false))
    }
}
