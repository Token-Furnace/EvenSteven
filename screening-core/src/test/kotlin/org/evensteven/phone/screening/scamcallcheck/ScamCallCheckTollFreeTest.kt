package org.evensteven.phone.screening.scamcallcheck

import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.CallerPresentation
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * ES-PEI23 toll-free eligibility through the real engine utils (board 06:38Z
 * LIVE PROOF DEFECT fix): shared toll-free NPAs 800/833/844/855/866/877/888
 * eligible without countryForInternationalDigits; scoped-list validation
 * preserved; NANP shape enforced (exchange 2-9); malformed/unassigned
 * negatives (invalid exchange incl 014 class, wrong length, non-NANP garbage)
 * never send. Made-up fictional numbers only (555); never real callers.
 */
class ScamCallCheckTollFreeTest {

    private fun eligible(number: String): Boolean {
        val caller = org.evensteven.phone.screening.scamcallcheck.ScamCallCheckCaller(
            number = number,
            presentation = CallerPresentation.ALLOWED,
            identity = CallerIdentity.Unsaved,
            homeCountry = "US",
        )
        return ScamCallCheckNumbers.skip(caller, null) == null &&
            ScamCallCheckNumbers.lookupDigits(number, "US") != null
    }

    @Test fun `every shared toll free NPA eligible without country resolution`() {
        listOf("800", "833", "844", "855", "866", "877", "888").forEach { npa ->
            val fictional = "1$npa" + "555" + "0143" // 1 NPA 555 exchange 0143 line fictional
            check(eligible(fictional)) { "NPA $npa eligible" }
        }
    }

    @Test fun `invalid exchange 014 class never sends`() {
        listOf("18005550143".replace("555", "014"), "18660141234").forEach { bad ->
            assertNull("invalid exchange $bad", ScamCallCheckNumbers.lookupDigits(bad, "US"))
        }
    }

    @Test fun `wrong length and garbage never send`() {
        listOf("1800555014", "1800555014312", "1800", "5550143", "abc", "12", "").forEach { bad ->
            assertNull("wrong length $bad", ScamCallCheckNumbers.lookupDigits(bad, "US"))
        }
    }

}
