package org.evensteven.phone.sip.baresip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EndedNativeTombstonesTest {
    @Test fun capEvictsEldestFirst() {
        val t = EndedNativeTombstones<Pair<String, Long>>(4)
        val pairs = List(6) { "call-$it" to it.toLong() }
        pairs.forEach { t += it }
        assertEquals(4, t.size())
        assertFalse("call-0" to 0L in t)
        assertFalse("call-1" to 1L in t)
        assertTrue("call-4" to 4L in t)
        assertTrue("call-5" to 5L in t)
    }

    @Test fun duplicateAddKeepsOneSlot() {
        val t = EndedNativeTombstones<Pair<String, Long>>(2)
        val pair = "dup" to 1L
        t += pair
        t += pair
        assertEquals(1, t.size())
        assertTrue(pair in t)
        t += "other" to 2L
        t += "third" to 3L
        assertEquals(2, t.size())
        assertFalse(pair in t)
    }

    @Test fun minusAssignRemovesOnlyThatPair() {
        val t = EndedNativeTombstones<Pair<String, Long>>(8)
        val a = "a" to 1L
        val b = "b" to 2L
        t += a
        t += b
        t -= a
        assertFalse(a in t)
        assertTrue(b in t)
        assertEquals(1, t.size())
    }
}
