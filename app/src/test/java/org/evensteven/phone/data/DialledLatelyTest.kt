package org.evensteven.phone.data

import org.evensteven.phone.screening.LookupBudget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DialledLatelyTest {
    private val number = "+15550100123"
    private val nothing: () -> List<String> = { emptyList() }
    private val broken: () -> List<String> = { error("cannot read") }

    @Test
    fun `a number dialled on either transport counts`() {
        assertTrue(dialledLately(number, { listOf(number) }, nothing, simHistoryAllowed = true))
        assertTrue(dialledLately(number, nothing, { listOf(number) }, simHistoryAllowed = true))
        assertFalse(dialledLately(number, nothing, nothing, simHistoryAllowed = true))
    }

    @Test
    fun `a failed read of either history is an error, not an empty history`() {
        assertThrows(IllegalStateException::class.java) { dialledLately(number, broken, nothing, true) }
        assertThrows(IllegalStateException::class.java) { dialledLately(number, nothing, broken, true) }
    }

    @Test
    fun `after a failed read the call rings`() {
        assertEquals(true, LookupBudget(10_000).within(true) { dialledLately(number, nothing, broken, true) })
    }

    @Test
    fun `without call log permission the SIM history is not read and adds nothing`() {
        assertFalse(dialledLately(number, nothing, broken, simHistoryAllowed = false))
        assertTrue(dialledLately(number, { listOf(number) }, broken, simHistoryAllowed = false))
    }
}
