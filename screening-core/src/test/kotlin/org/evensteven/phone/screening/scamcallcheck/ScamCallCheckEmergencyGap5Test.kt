package org.evensteven.phone.screening.scamcallcheck

import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.CallerPresentation
import org.evensteven.phone.screening.ScreeningActions
import org.evensteven.phone.screening.ScreeningConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * ES-PEI23 review #1180 gap5 repair pins: protected emergency classes through
 * the lookup skip matrix. Choice stated per class (review text): saved,
 * allowed, emergency and local-core callers are NEVER looked up - with the
 * line's lookup consent ON and OFF alike - and emergency / local-core digits
 * are NEVER reported. Known local cores are classified (CL 133/131, CO 123,
 * dialing variants included); unknown locales' core-shaped digits are
 * fail-safe protected exactly like emergency. Made-up 555 numbers only;
 * emergency cores appear only as classification values.
 */
class ScamCallCheckEmergencyGap5Test {

    private val lookup = CallRule.lookup("scamcallcheck")

    private fun caller(
        number: String? = "+15550100100",
        homeCountry: String? = "US",
        identity: CallerIdentity = CallerIdentity.Unsaved,
    ) = ScamCallCheckCaller(
        number = number,
        presentation = CallerPresentation.ALLOWED,
        identity = identity,
        homeCountry = homeCountry,
    )

    /** Lookup consent ON for every line (all-lines WARN) - the lookup would send. */
    private val consentOn = ScreeningConfig(
        enabled = true,
        actions = ScreeningActions()
            .with(ScreeningActions.ALL_LINES, lookup, CallAction.WARN),
    )

    /** Lookup consent OFF / unset - the gate alone already refuses. */
    private val consentOff: ScreeningConfig? = null

    private fun assertNeverLookup(number: String, homeCountry: String?, config: ScreeningConfig?) {
        assertEquals(
            "n=$number home=$homeCountry must skip the lookup (never lookup)",
            ScamCallCheckSkip.EMERGENCY,
            ScamCallCheckNumbers.skip(caller(number = number, homeCountry = homeCountry), config),
        )
    }

    // ---------------------------------------------------------------- emergency (global cores, unchanged)

    @Test
    fun `global emergency cores never lookup with consent on and off`() {
        for (n in listOf("911", "+911", "1911", "112", "999", "000", "0911")) {
            assertNeverLookup(n, "US", consentOff)
            assertNeverLookup(n, "US", consentOn)
        }
    }

    // ------------------------------------------------------- known local cores classified (review gap5)

    @Test
    fun `known local cores CL 133 131 never lookup consent on and off`() {
        for (n in listOf("133", "131", "0133", "56133", "0056133")) {
            assertNeverLookup(n, "CL", consentOff)
            assertNeverLookup(n, "CL", consentOn)
        }
        // The number's own country protects wherever the device sits.
        assertNeverLookup("56133", "US", consentOff)
        assertNeverLookup("133", null, consentOff)
    }

    @Test
    fun `known local core CO 123 never lookup consent on and off`() {
        for (n in listOf("123", "57123", "0057123")) {
            assertNeverLookup(n, "CO", consentOff)
            assertNeverLookup(n, "CO", consentOn)
        }
        assertNeverLookup("57123", "US", consentOff)
    }

    @Test
    fun `known local core dialing variants fold but longer prefixes never match`() {
        // Nothing longer that merely starts with a local core matches.
        assertNotEquals(
            ScamCallCheckSkip.EMERGENCY,
            ScamCallCheckNumbers.skip(caller(number = "1335550143", homeCountry = "CL"), consentOff),
        )
        assertNotEquals(
            ScamCallCheckSkip.EMERGENCY,
            ScamCallCheckNumbers.skip(caller(number = "56133012345", homeCountry = "CL"), consentOff),
        )
    }

    // ------------------------------------------- unknown local cores fail-safe protected (review gap5)

    @Test
    fun `unknown locale core-shaped digits fail-safe protected never lookup consent on and off`() {
        // Brazil 190/192/193: locale whose local cores this tree does not know.
        for (n in listOf("190", "192", "193")) {
            assertNeverLookup(n, "BR", consentOff)
            assertNeverLookup(n, "BR", consentOn)
            assertNeverLookup(n, null, consentOff)
        }
        // A locale without any table entry at all.
        assertNeverLookup("111", "NZ", consentOff)
    }

    @Test
    fun `ordinary long numbers never become unknown local cores`() {
        assertNotEquals(
            ScamCallCheckSkip.EMERGENCY,
            ScamCallCheckNumbers.skip(caller(number = "+15550100100", homeCountry = "BR"), consentOff),
        )
        assertNotEquals(
            ScamCallCheckSkip.EMERGENCY,
            ScamCallCheckNumbers.skip(caller(number = "5550100", homeCountry = "BR"), consentOff),
        )
    }

    // ------------------------------------- precedence: emergency skips before saved contact and allow list

    @Test
    fun `emergency and local cores skip before saved contact`() {
        assertEquals(
            ScamCallCheckSkip.EMERGENCY,
            ScamCallCheckNumbers.skip(
                caller(number = "911", identity = CallerIdentity.Saved("Mom")), consentOn,
            ),
        )
        assertEquals(
            ScamCallCheckSkip.EMERGENCY,
            ScamCallCheckNumbers.skip(
                caller(number = "133", homeCountry = "CL", identity = CallerIdentity.Saved("Mom")), consentOn,
            ),
        )
        // A saved non-emergency caller still skips as saved contact: never lookup.
        assertEquals(
            ScamCallCheckSkip.SAVED_CONTACT,
            ScamCallCheckNumbers.skip(caller(identity = CallerIdentity.Saved("Mom")), consentOn),
        )
    }

    @Test
    fun `emergency and local cores skip before allow list`() {
        val allowEmergency = ScreeningConfig(
            enabled = true,
            explicitAllow = setOf("911", "133"),
            actions = ScreeningActions()
                .with(ScreeningActions.ALL_LINES, lookup, CallAction.WARN),
        )
        assertEquals(
            ScamCallCheckSkip.EMERGENCY,
            ScamCallCheckNumbers.skip(caller(number = "911"), allowEmergency),
        )
        assertEquals(
            ScamCallCheckSkip.EMERGENCY,
            ScamCallCheckNumbers.skip(caller(number = "133", homeCountry = "CL"), allowEmergency),
        )
        // An allowed non-emergency caller still skips as allowed number: never lookup.
        val allowOther = ScreeningConfig(enabled = true, explicitAllow = setOf("+15550100100"))
        assertEquals(
            ScamCallCheckSkip.ALLOWED_NUMBER,
            ScamCallCheckNumbers.skip(caller(), allowOther),
        )
    }
}
