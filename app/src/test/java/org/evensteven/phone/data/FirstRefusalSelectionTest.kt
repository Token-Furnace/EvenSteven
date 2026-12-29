package org.evensteven.phone.data

import org.junit.Assert.assertEquals
import org.junit.Test

class FirstRefusalSelectionTest {
    @Test
    fun orderedNullRefusalThenNonNullLaterKeepsFirstNull() {
        val first = firstRefusalMessage(false, null, SecurityException())
        assertEquals(true, first.first)
        assertEquals(null, first.second)
        val later = firstRefusalMessage(first.first, first.second, SecurityException("later refusal"))
        assertEquals(true, later.first)
        assertEquals(null, later.second)
    }

    @Test
    fun orderedNonNullRefusalThenNullLaterKeepsFirstNonNull() {
        val first = firstRefusalMessage(false, null, SecurityException("first refusal"))
        assertEquals(true, first.first)
        assertEquals("first refusal", first.second)
        val later = firstRefusalMessage(first.first, first.second, SecurityException())
        assertEquals(true, later.first)
        assertEquals("first refusal", later.second)
    }

    @Test
    fun noRefusalKeepsSelectionUnchanged() {
        val untouched = firstRefusalMessage(false, null, null)
        assertEquals(false, untouched.first)
        assertEquals(null, untouched.second)
    }
}
