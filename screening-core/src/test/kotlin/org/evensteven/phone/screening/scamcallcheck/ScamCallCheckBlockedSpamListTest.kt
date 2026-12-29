package org.evensteven.phone.screening.scamcallcheck

import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.CallerPresentation
import org.evensteven.phone.screening.ScreeningConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * ES-PEI23 obs3 (review #1180 gap4): the lookup skip matrix refuses locally
 * blocked and spam-listed callers - their digits never leave even under Warn
 * lookup consent, checked before any lookup start. Emergency / withheld /
 * unattributable / saved / allowed / unverified classes stay intact.
 * All numbers made-up (555 pattern / fictional); never real caller numbers.
 */
class ScamCallCheckBlockedSpamListTest {

    private fun caller(
        number: String? = "+12025550143",
        presentation: CallerPresentation = CallerPresentation.ALLOWED,
        identity: CallerIdentity = CallerIdentity.Unsaved,
        homeCountry: String? = "US",
        afterEmergencyCall: Boolean = false,
        spamLists: List<CallRule> = emptyList(),
    ) = ScamCallCheckCaller(
        number = number,
        presentation = presentation,
        identity = identity,
        homeCountry = homeCountry,
        afterEmergencyCall = afterEmergencyCall,
        spamLists = spamLists,
    )

    private fun warnConfig(deny: Set<String> = emptySet()): ScreeningConfig = ScreeningConfig(
        enabled = true,
        explicitDeny = deny,
    )

    @Test fun `blocked number skips even under warn consent config`() {
        val config = warnConfig(deny = setOf("+12025550143"))
        assertEquals(
            ScamCallCheckSkip.BLOCKED_SPAM_LIST,
            ScamCallCheckNumbers.skip(caller(), config)
        )
        // National form equates (NANP-canonical), exactly like the screening deny rule.
        assertEquals(
            ScamCallCheckSkip.BLOCKED_SPAM_LIST,
            ScamCallCheckNumbers.skip(caller(number = "2025550143"), config)
        )
    }

    @Test fun `deny wins over explicit allow and saved contact`() {
        val config = ScreeningConfig(
            enabled = true,
            explicitDeny = setOf("+12025550143"),
            explicitAllow = setOf("+12025550143"),
        )
        assertEquals(
            ScamCallCheckSkip.BLOCKED_SPAM_LIST,
            ScamCallCheckNumbers.skip(caller(), config)
        )
        assertEquals(
            ScamCallCheckSkip.BLOCKED_SPAM_LIST,
            ScamCallCheckNumbers.skip(caller(identity = CallerIdentity.Saved("Mom")), config)
        )
    }

    @Test fun `spam listed caller skips even under warn consent config`() {
        val listed = CallRule.spamList("list-madeup-1")
        assertEquals(
            ScamCallCheckSkip.BLOCKED_SPAM_LIST,
            ScamCallCheckNumbers.skip(caller(spamLists = listOf(listed)), warnConfig())
        )
        // Eligible made-up number alone stays eligible; the list fact is what skips.
        assertNull(ScamCallCheckNumbers.skip(caller(), warnConfig()))
    }

    @Test fun `saved allowed unverified classes stay intact ahead of spam lists`() {
        val listed = CallRule.spamList("list-madeup-1")
        assertEquals(
            ScamCallCheckSkip.SAVED_CONTACT,
            ScamCallCheckNumbers.skip(caller(identity = CallerIdentity.Saved("Mom"), spamLists = listOf(listed)))
        )
        val allow = ScreeningConfig(enabled = true, explicitAllow = setOf("+12025550143"))
        assertEquals(
            ScamCallCheckSkip.ALLOWED_NUMBER,
            ScamCallCheckNumbers.skip(caller(spamLists = listOf(listed)), allow)
        )
        assertEquals(
            ScamCallCheckSkip.UNVERIFIED_CONTACT,
            ScamCallCheckNumbers.skip(caller(identity = CallerIdentity.ContactsUnavailable, spamLists = listOf(listed)))
        )
    }

    @Test fun `emergency withheld unattributable classes stay intact ahead of block spam list`() {
        val config = warnConfig(deny = setOf("911", "+12025550143"))
        assertEquals(
            ScamCallCheckSkip.EMERGENCY,
            ScamCallCheckNumbers.skip(caller(number = "911"), config)
        )
        assertEquals(
            ScamCallCheckSkip.WITHHELD_OR_ANONYMOUS,
            ScamCallCheckNumbers.skip(caller(presentation = CallerPresentation.WITHHELD), config)
        )
        assertEquals(
            ScamCallCheckSkip.UNATTRIBUTABLE_PRESENTATION,
            ScamCallCheckNumbers.skip(caller(presentation = CallerPresentation.UNKNOWN), config)
        )
        assertEquals(
            ScamCallCheckSkip.AFTER_EMERGENCY_CALL,
            ScamCallCheckNumbers.skip(caller(afterEmergencyCall = true), warnConfig(deny = setOf("+12025550143")))
        )
    }

    @Test fun `unblocked eligible number still passes the matrix`() {
        val config = warnConfig(deny = setOf("+15550100100"))
        assertNull(ScamCallCheckNumbers.skip(caller(), config))
        assertNull(ScamCallCheckNumbers.skip(caller(number = "+442071234567", homeCountry = "GB"), config))
    }

    @Test fun `empty or unattributable number never matches deny`() {
        val config = warnConfig(deny = setOf(""))
        assertEquals(
            ScamCallCheckSkip.INELIGIBLE_NUMBER,
            ScamCallCheckNumbers.skip(caller(number = null), config)
        )
        assertEquals(
            ScamCallCheckSkip.INELIGIBLE_NUMBER,
            ScamCallCheckNumbers.skip(caller(number = ""), config)
        )
    }
}
