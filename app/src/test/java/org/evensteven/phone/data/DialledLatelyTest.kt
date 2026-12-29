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
    private val broken: () -> Nothing = { error("cannot read") }
    private val noSimCalls: () -> List<DialledNumber> = { emptyList() }

    @Test
    fun `a number dialled on either transport counts`() {
        assertTrue(dialledLately(number, { listOf(number) }, noSimCalls, simHistoryAllowed = true))
        assertTrue(dialledLately(number, nothing, { listOf(DialledNumber(number, null)) }, simHistoryAllowed = true))
        assertFalse(dialledLately(number, nothing, noSimCalls, simHistoryAllowed = true))
    }

    @Test
    fun incomingSimDoesNotLendItsCountryToOtherLines() {
        val local = "020 4001 2345"
        val nz = "+642040012345"
        fun onLine(region: String?) = listOf(DialledNumber(local, region))
        assertTrue(dialledLately(nz, nothing, { onLine("NZ") }, true, "GB"))
        assertFalse(dialledLately(nz, nothing, { onLine("GB") }, true, "NZ"))
        assertFalse(dialledLately(nz, nothing, { onLine(null) }, true, "NZ"))
        assertFalse(dialledLately(nz, { listOf(local) }, noSimCalls, true, "NZ"))
        assertTrue(dialledLately(local, { listOf(nz) }, noSimCalls, true, "NZ"))
        assertFalse(dialledLately(nz, nothing, broken, false, "NZ") { listOf(local) })
    }

    @Test
    fun `a failed read of either history is an error, not an empty history`() {
        assertThrows(IllegalStateException::class.java) { dialledLately(number, broken, noSimCalls, true) }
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

    @Test
    fun `without access a SIM number dialled in the app may still call back`() {
        assertTrue(dialledLately(number, nothing, broken, simHistoryAllowed = false, appSimNumbers = { listOf(number) }))
        // With access the call history answers alone.
        assertFalse(dialledLately(number, nothing, noSimCalls, simHistoryAllowed = true, appSimNumbers = { listOf(number) }))
    }

    @Test
    fun `dialled numbers are kept for the window only, newest first`() {
        val now = 1_000_000_000_000L
        val week = org.evensteven.phone.screening.RecentlyDialled.WINDOW_MS
        val kept = keepDialled(mapOf("old" to now - week - 1, "edge" to now - week, "a" to now - 2, "b" to now - 1), now, max = 2)
        assertEquals(listOf("b", "a"), kept.keys.toList())
        assertEquals(setOf("edge"), keepDialled(mapOf("old" to now - week - 1, "edge" to now - week), now, max = 2).keys)
    }
}
