package org.evensteven.phone.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/** Pure helper tests for issue #9 slice 2 (not run in the authoring pass: no Gradle). */
class BidiTextTest {

    @Test
    fun isolateLtr_wrapsValueInFirstStrongIsolateAndPdi() {
        assertEquals("\u2066+15550100\u2069", isolateLtr("+15550100"))
        assertEquals("\u2066user@example.org\u2069", isolateLtr("user@example.org"))
    }

    @Test
    fun isolateLtr_emptyValue_isJustTheIsolatePair() {
        assertEquals("\u2066\u2069", isolateLtr(""))
    }
}
