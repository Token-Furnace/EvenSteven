package org.evensteven.phone.ui.settings

import org.evensteven.phone.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
    fun `a number from either place is enough`() {
        assertNull(mailboxProblem(did = "2265550100", user = "123456_phone", sawOtherNumber = false))
        assertNull(mailboxProblem(did = "", user = "12265550100", sawOtherNumber = false))
    }
}
