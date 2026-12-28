package org.evensteven.phone.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [DeviceContact.nationalDigits] — the trunk-zero normalization
 * used by contact matching (DialpadState.quickContactMatches,
 * ContactGrouping.matchesSearch).
 *
 * Only a leading domestic trunk zero is stripped, and only when a meaningful
 * multi-digit remainder stays (length >= 2). Otherwise "07" -> "7" would match
 * any number containing "7", and "0" -> "" would match everything.
 */
class NationalDigitsTest {

    @Test
    fun stripsOneLeadingTrunkZeroWhenRemainderHasTwoPlusDigits() {
        assertEquals("7400123456", DeviceContact.nationalDigits("07400123456"))
        assertEquals("400000000", DeviceContact.nationalDigits("0400000000"))
        assertEquals("9876543210", DeviceContact.nationalDigits("09876543210"))
    }

    @Test
    fun keepsSingleDigitAndTwoDigitQueries() {
        // Two-digit "07" must NOT become "7" (would match any number with a 7).
        assertEquals("07", DeviceContact.nationalDigits("07"))
        // Single digit "0" must NOT become "" (would match everything).
        assertEquals("0", DeviceContact.nationalDigits("0"))
        assertEquals("00", DeviceContact.nationalDigits("00"))
    }

    @Test
    fun leavesNonTrunkAndInternationalDigitsUntouched() {
        assertEquals("447400123456", DeviceContact.nationalDigits("447400123456"))
        assertEquals("2025550101", DeviceContact.nationalDigits("2025550101"))
        assertEquals("", DeviceContact.nationalDigits(""))
    }
}
