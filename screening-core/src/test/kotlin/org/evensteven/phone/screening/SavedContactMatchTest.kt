package org.evensteven.phone.screening

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1458: saved contacts from another country are not this caller. */
class SavedContactMatchTest {

    // Proven on the phone (Android 11): wrong foreign contacts shown. Saved -> caller.
    private val different = listOf(
        "+919025550112" to "19025550112",
        "+12079460126" to "442079460126",
        "+494165550174" to "4165550174",
        "+614165550172" to "14165550172",
    )

    // Must keep their saved names. Saved -> caller.
    private val same = listOf(
        "+442079460123" to "442079460123",
        "+19025550113" to "19025550113",
        "(416) 555-0177" to "14165550177",
        "+14165550178" to "4165550178",
        "6010" to "6010",
    )

    @Test
    fun `foreign saved contacts are provably another number`() {
        for (region in listOf(null, "GB", "US", "CA", "IN", "DE")) {
            for ((saved, caller) in different) {
                assertEquals(
                    "$saved <- $caller ($region)",
                    NumberRelation.DIFFERENT,
                    PhoneNumberMatch.relation(caller, saved, region),
                )
                assertEquals("$saved <- $caller ($region)", null, PhoneNumberMatch.chooseAnswer(caller, region, listOf(saved)))
            }
        }
    }

    @Test
    fun `same saved contact keeps its name`() {
        for ((saved, caller) in same) {
            assertEquals("$saved <- $caller", NumberRelation.SAME, PhoneNumberMatch.relation(caller, saved, null))
            assertEquals("$saved <- $caller", 0, PhoneNumberMatch.chooseAnswer(caller, null, listOf(saved)))
        }
    }

    @Test
    fun `kept pairs stay kept on known home countries`() {
        // Home plans such as BR/MX can also read a bare NANP-shaped number as
        // a national number; it is ambiguous, never provably another number.
        for (region in listOf(null, "GB", "US", "CA", "IN", "DE", "BR", "CN", "CO", "IT", "MX", "SG")) {
            for ((saved, caller) in same) {
                assertEquals(
                    "$saved <- $caller ($region)",
                    false,
                    PhoneNumberMatch.relation(caller, saved, region) == NumberRelation.DIFFERENT,
                )
                assertEquals(
                    "$saved <- $caller ($region)",
                    true,
                    PhoneNumberMatch.chooseAnswer(caller, region, listOf(saved)) != null,
                )
            }
        }
    }

    @Test
    fun `two answers keep the first that is the same number`() {
        assertEquals(
            1,
            PhoneNumberMatch.chooseAnswer(
                "442079460123",
                null,
                listOf("+12079460126", "+442079460123"),
            ),
        )
        // A wrong foreign answer followed by the right one.
        assertEquals(
            1,
            PhoneNumberMatch.chooseAnswer(
                "19025550113",
                null,
                listOf("+919025550112", "+19025550113"),
            ),
        )
    }

    @Test
    fun `national saved form without a region is kept as unclear`() {
        // SIP has no home country: "020 7946 0125" cannot be read, so do not
        // silently drop the name; only provably different answers are dropped.
        assertEquals(
            NumberRelation.UNCLEAR,
            PhoneNumberMatch.relation("442079460125", "020 7946 0125", null),
        )
        assertEquals(
            0,
            PhoneNumberMatch.chooseAnswer("442079460125", null, listOf("020 7946 0125")),
        )
        // With the line's home country the same contact is provably the same.
        assertEquals(
            NumberRelation.SAME,
            PhoneNumberMatch.relation("+442079460125", "020 7946 0125", "GB"),
        )
    }

    @Test
    fun `every answer provably different means no contact`() {
        assertNull(PhoneNumberMatch.chooseAnswer("442079460126", null, different.map { it.first }))
    }

    @Test
    fun `SMS missing plus still matches a plus entry on a non-NANP home`() {
        val home = "GB"
        val deny = SmsScreeningConfig(enabled = true, explicitDeny = setOf("+442079460127"))
        assertEquals(
            ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY),
            ScreeningRules.decideSms(IncomingSms("442079460127", homeCountry = home), deny),
        )
        val allow = SmsScreeningConfig(enabled = true, explicitAllow = setOf("+442079460127"), rejectUnknown = true)
        assertEquals(
            ScreeningDecision.AllowRing,
            ScreeningRules.decideSms(IncomingSms("442079460127", homeCountry = home), allow),
        )
    }

    @Test
    fun `trunk 8 without region is ambiguous and a different subscriber is another number`() {
        val saved = "+79161234567"
        val sameSubscriber = "89161234567"
        assertTrue(
            PhoneNumberMatch.relation(sameSubscriber, saved, null) != NumberRelation.DIFFERENT,
        )
        assertEquals(0, PhoneNumberMatch.chooseAnswer(sameSubscriber, null, listOf(saved)))
        // Screening must refuse to equate the ambiguous identity.
        val deny = ScreeningConfig(enabled = true, explicitDeny = setOf(saved))
        assertEquals(
            ScreeningDecision.AllowRing,
            ScreeningRules.decide(IncomingCall(sameSubscriber, homeCountry = null), deny),
        )
        // A different contact/subscriber control is provably another number.
        assertEquals(
            NumberRelation.DIFFERENT,
            PhoneNumberMatch.relation("89161234568", saved, null),
        )
        assertEquals(
            NumberRelation.DIFFERENT,
            PhoneNumberMatch.relation(sameSubscriber, "+79161234568", null),
        )
        assertEquals(null, PhoneNumberMatch.chooseAnswer("89161234568", null, listOf(saved)))
    }

    @Test
    fun `SIP blocked number also blocks the caller without plus both directions`() {
        val blockPlus = ScreeningConfig(enabled = true, explicitDeny = setOf("+442079460127"))
        assertEquals(
            ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY),
            ScreeningRules.decide(IncomingCall("442079460127", homeCountry = null), blockPlus),
        )
        val blockBare = ScreeningConfig(enabled = true, explicitDeny = setOf("442079460127"))
        assertEquals(
            ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY),
            ScreeningRules.decide(IncomingCall("+442079460127", homeCountry = null), blockBare),
        )
    }

    @Test
    fun `blocked NANP number still blocks every spelling`() {
        val config = ScreeningConfig(enabled = true, explicitDeny = setOf("+19025550112"))
        for (caller in listOf("19025550112", "9025550112", "+19025550112")) {
            assertEquals(
                caller,
                ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY),
                ScreeningRules.decide(IncomingCall(caller, homeCountry = null), config),
            )
        }
        assertEquals(
            ScreeningDecision.AllowRing,
            ScreeningRules.decide(IncomingCall("19025550113", homeCountry = null), config),
        )
    }

    @Test
    fun `missing plus does not conflate a foreign number with a NANP caller`() {
        // Check before broadening equal digits: +47... (Norway) and a bare
        // ten-digit North American caller are different complete readings.
        val config = ScreeningConfig(enabled = true, explicitDeny = setOf("+4712345678", "+4165550177"))
        assertEquals(
            ScreeningDecision.AllowRing,
            ScreeningRules.decide(IncomingCall("4712345678", homeCountry = null), config),
        )
        assertEquals(
            ScreeningDecision.AllowRing,
            ScreeningRules.decide(IncomingCall("4165550177", homeCountry = null), config),
        )
    }
}
