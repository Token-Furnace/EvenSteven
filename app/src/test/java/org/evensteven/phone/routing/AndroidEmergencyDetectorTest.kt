package org.evensteven.phone.routing

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [AndroidEmergencyDetector] (#1362).
 *
 * Plain JUnit, no Robolectric, no Android framework, no dialing.
 * Uses the internal PlatformEmergencyLookup seam; no emergency numbers are dialed.
 */
class AndroidEmergencyDetectorTest {

    private fun detector(
        platformAnswer: (String) -> Boolean? = { null },
        list: Set<String>? = null
    ): AndroidEmergencyDetector = AndroidEmergencyDetector(
        object : AndroidEmergencyDetector.PlatformEmergencyLookup {
            override fun isEmergencyNumber(number: String): Boolean? = platformAnswer(number)
            override fun emergencyNumbersOrNull(): Set<String>? = list
        }
    )

    // --- Done-when case 1: country does NOT use 101-104 as emergencies ---
    // Platform list is available and non-empty but does NOT contain 101-104.
    // These must NOT be classified as emergency so they can dial via the chosen SIP line.

    @Test
    fun `101-104 are not emergency when platform list is available and does not contain them`() {
        val countryListWithout101to104 = setOf("112", "911", "999")
        val d = detector(
            platformAnswer = { false }, // platform answered "no"
            list = countryListWithout101to104
        )

        assertFalse("101 must not be emergency in a country whose list omits it", d.isEmergencyNumber("101"))
        assertFalse("102 must not be emergency in a country whose list omits it", d.isEmergencyNumber("102"))
        assertFalse("103 must not be emergency in a country whose list omits it", d.isEmergencyNumber("103"))
        assertFalse("104 must not be emergency in a country whose list omits it", d.isEmergencyNumber("104"))
    }

    @Test
    fun `101-104 not emergency when platform returns false and list omits them even if platform threw no error`() {
        // Explicitly models "platform can answer (no throw) + authoritative list excludes them".
        val d = detector(
            platformAnswer = { false },
            list = setOf("112", "999", "000", "110")
        )
        assertFalse(d.isEmergencyNumber("101"))
        assertFalse(d.isEmergencyNumber("102"))
        assertFalse(d.isEmergencyNumber("103"))
        assertFalse(d.isEmergencyNumber("104"))
    }

    // --- Done-when case 2: 101-104 ARE emergencies where the country/platform says so ---

    @Test
    fun `101-104 remain emergency when platform isEmergencyNumber returns true`() {
        val d = detector(
            platformAnswer = { num -> num in setOf("101", "102", "103", "104") },
            list = null // list irrelevant: platform true wins
        )
        assertTrue("101 must be emergency when platform says so", d.isEmergencyNumber("101"))
        assertTrue("102 must be emergency when platform says so", d.isEmergencyNumber("102"))
        assertTrue("103 must be emergency when platform says so", d.isEmergencyNumber("103"))
        assertTrue("104 must be emergency when platform says so", d.isEmergencyNumber("104"))
    }

    @Test
    fun `101-104 remain emergency when platform list contains them`() {
        // Platform isEmergencyNumber returns false (or unknown) but the authoritative list includes them.
        val d = detector(
            platformAnswer = { false },
            list = setOf("112", "911", "101", "102", "103", "104")
        )
        assertTrue("101 must be emergency when platform list contains it", d.isEmergencyNumber("101"))
        assertTrue("102 must be emergency when platform list contains it", d.isEmergencyNumber("102"))
        assertTrue("103 must be emergency when platform list contains it", d.isEmergencyNumber("103"))
        assertTrue("104 must be emergency when platform list contains it", d.isEmergencyNumber("104"))
    }

    @Test
    fun `101-104 remain emergency when platform list contains them even if isEmergencyNumber threw`() {
        val d = detector(
            platformAnswer = { null }, // threw / cannot answer
            list = setOf("112", "101", "102", "103", "104")
        )
        assertTrue(d.isEmergencyNumber("101"))
        assertTrue(d.isEmergencyNumber("102"))
        assertTrue(d.isEmergencyNumber("103"))
        assertTrue(d.isEmergencyNumber("104"))
    }

    // --- Safety: genuine emergencies preserved when platform cannot answer ---

    @Test
    fun `112 911 999 000 110 118 119 fallback when platform cannot answer at all`() {
        // isEmergencyNumber throws (null) AND list unavailable/empty => conservative safety net.
        val d = detector(platformAnswer = { null }, list = null)
        assertTrue(d.isEmergencyNumber("112"))
        assertTrue(d.isEmergencyNumber("911"))
        assertTrue(d.isEmergencyNumber("999"))
        assertTrue(d.isEmergencyNumber("000"))
        assertTrue(d.isEmergencyNumber("110"))
        assertTrue(d.isEmergencyNumber("118"))
        assertTrue(d.isEmergencyNumber("119"))
    }

    @Test
    fun `genuine emergency fallback when isEmergencyNumber returns false but list unavailable`() {
        // no-SIM/airplane style: isEmergencyNumber returns false, list unavailable/empty.
        // Must not weaken 112/911 fallback when platform cannot answer authoritatively.
        val d = detector(platformAnswer = { false }, list = null)
        assertTrue(d.isEmergencyNumber("112"))
        assertTrue(d.isEmergencyNumber("911"))
        assertTrue(d.isEmergencyNumber("999"))
        assertTrue(d.isEmergencyNumber("000"))
        assertTrue(d.isEmergencyNumber("110"))
        assertTrue(d.isEmergencyNumber("118"))
        assertTrue(d.isEmergencyNumber("119"))
    }

    @Test
    fun `101-104 fall back to safety net only when platform cannot answer at all`() {
        // List unavailable/empty + isEmergencyNumber cannot answer => conservative safety net keeps 101-104.
        val d = detector(platformAnswer = { null }, list = null)
        assertTrue(d.isEmergencyNumber("101"))
        assertTrue(d.isEmergencyNumber("102"))
        assertTrue(d.isEmergencyNumber("103"))
        assertTrue(d.isEmergencyNumber("104"))
    }

    // --- USSD / non-digit guard ---

    @Test
    fun `USSD star-codes are never classified as emergency`() {
        val d = detector(platformAnswer = { false }, list = null)
        assertFalse(d.isEmergencyNumber("*101#"))
        assertFalse(d.isEmergencyNumber("*102#"))
        assertFalse(d.isEmergencyNumber("*911#"))
        assertFalse(d.isEmergencyNumber("#112"))
    }

    @Test
    fun `empty and blank numbers are not emergency`() {
        val d = detector(platformAnswer = { true }, list = setOf("112"))
        assertFalse(d.isEmergencyNumber(""))
        assertFalse(d.isEmergencyNumber("   "))
    }

    // --- Platform true wins even if list would disagree ---

    @Test
    fun `platform true wins over list that omits the number`() {
        val d = detector(
            platformAnswer = { num -> num == "911" },
            list = setOf("112") // authoritative list omits 911, but platform said true
        )
        assertTrue(d.isEmergencyNumber("911"))
    }

    // --- List authoritative for positives only; universal numbers never de-classified ---

    @Test
    fun `list available and non-empty is authoritative for positives only universal numbers stay emergency`() {
        // Bounded rule (#1362 safety review): 110 is universal, so list absence must
        // NEVER un-emergency it. 101-104 (non-universal) still follow list authority.
        val d = detector(
            platformAnswer = { false },
            list = setOf("112", "999") // omits 110 and 101-104
        )
        assertTrue("110 absent from list must stay emergency (universal safety net)", d.isEmergencyNumber("110"))
        assertTrue("112 present in list is emergency", d.isEmergencyNumber("112"))
        assertFalse("101 omitted from list with platform false follows list -> not emergency", d.isEmergencyNumber("101"))
    }

    @Test
    fun `legacy window platform-false list 112 911 preserves universal emergency and 101-104 follow list`() {
        // AOSP legacy window: SIM present, no radio indication, empty country DB ->
        // platform list degrades to {"112","911"} and isEmergencyNumber is false for
        // 999/000/110/118/119. Those universal numbers must stay emergency (baseline
        // parity) while 101-104 follow the list. USSD stays non-emergency.
        val d = detector(
            platformAnswer = { false },
            list = setOf("112", "911")
        )
        assertTrue(d.isEmergencyNumber("112"))
        assertTrue(d.isEmergencyNumber("911"))
        assertTrue(d.isEmergencyNumber("999"))
        assertTrue(d.isEmergencyNumber("000"))
        assertTrue(d.isEmergencyNumber("110"))
        assertTrue(d.isEmergencyNumber("118"))
        assertTrue(d.isEmergencyNumber("119"))
        assertFalse(d.isEmergencyNumber("101"))
        assertFalse(d.isEmergencyNumber("102"))
        assertFalse(d.isEmergencyNumber("103"))
        assertFalse(d.isEmergencyNumber("104"))
        assertFalse(d.isEmergencyNumber("*101#"))
    }

    @Test
    fun `non-emergency number stays non-emergency`() {
        val d = detector(platformAnswer = { false }, list = setOf("112", "911"))
        assertFalse(d.isEmergencyNumber("10111"))
        assertFalse(d.isEmergencyNumber("+4930123456"))
        assertFalse(d.isEmergencyNumber("12345"))
    }

    // --- Issue #1484: tier-5 backup list additions (platform cannot answer at all) ---

    @Test
    fun `added backup numbers are emergency in tier 5 when the platform cannot answer`() {
        // platform null (cannot answer) AND no list => conservative safety net WELL_KNOWN_EMERGENCY_NUMBERS.
        val d = detector(platformAnswer = { null }, list = null)
        assertTrue("190 Brazil police is emergency in tier 5", d.isEmergencyNumber("190"))
        assertTrue("192 Brazil SAMU medical is emergency in tier 5", d.isEmergencyNumber("192"))
        assertTrue("193 Brazil fire is emergency in tier 5", d.isEmergencyNumber("193"))
        assertTrue("111 New Zealand emergency is emergency in tier 5", d.isEmergencyNumber("111"))
    }

    @Test
    fun `added backup numbers are NOT emergency when the platform answers`() {
        // Platform definitive false + available list that omits them => tier 4 #1362 core: not emergency here.
        val d = detector(platformAnswer = { false }, list = setOf("112", "911", "999"))
        assertFalse(d.isEmergencyNumber("190"))
        assertFalse(d.isEmergencyNumber("192"))
        assertFalse(d.isEmergencyNumber("193"))
        assertFalse(d.isEmergencyNumber("111"))
    }

    // --- #1362 behaviour preserved ---

    @Test
    fun `1362 101-104 follow the platform list when it can answer`() {
        val d = detector(platformAnswer = { false }, list = setOf("112", "999", "000", "110"))
        assertFalse(d.isEmergencyNumber("101"))
        assertFalse(d.isEmergencyNumber("102"))
        assertFalse(d.isEmergencyNumber("103"))
        assertFalse(d.isEmergencyNumber("104"))
    }

    @Test
    fun `1362 universal numbers stay emergency when the platform cannot answer`() {
        val d = detector(platformAnswer = { null }, list = null)
        assertTrue(d.isEmergencyNumber("112"))
        assertTrue(d.isEmergencyNumber("911"))
        assertTrue(d.isEmergencyNumber("999"))
        assertTrue(d.isEmergencyNumber("000"))
        assertTrue(d.isEmergencyNumber("110"))
        assertTrue(d.isEmergencyNumber("118"))
        assertTrue(d.isEmergencyNumber("119"))
    }
}
