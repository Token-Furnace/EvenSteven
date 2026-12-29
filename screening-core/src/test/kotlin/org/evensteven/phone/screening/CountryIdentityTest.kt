package org.evensteven.phone.screening

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/** First five columns of #1492 at c6052e6f9. Each country gets its own XML results. */
@RunWith(Parameterized::class)
class CountryIdentityTest(
    private val iso: String,
    private val national: String,
    private val international: String,
    private val exits: String,
) {
    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{0} {1}")
        fun cases(): List<Array<String>> {
            val rows = File("testdata/country-identities.tsv").readLines().drop(1).map { line ->
                val c = line.split('\t')
                require(c.size == 5)
                arrayOf(c[0], c[2], c[3], c[4])
            }
            require(rows.size == 37 && rows.map { it[0] }.distinct().size == 37)
            return rows + listOf(arrayOf("IN", "98765 43210", "+919876543210", "00"))
        }
    }

    // The AR row supplies no domestic 15 mobile token. Never invent +549.
    private val equivalent = iso != "AR"
    private val digits = international.removePrefix("+")
    private val directions = listOf(national to international, international to national)

    @Test fun callDenyAndAllow() {
        for ((entry, caller) in directions) {
            val call = IncomingCall(caller, homeCountry = iso)
            val base = ScreeningConfig(enabled = true)
            val deny = base.copy(explicitDeny = setOf(entry))
            assertEquals(if (equivalent) ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY) else ScreeningDecision.AllowRing,
                ScreeningRules.decide(call, deny))
            val strict = base.copy(actions = rejecting(CallRule.NOT_CONTACT))
            val rejected = ScreeningDecision.Reject(RejectReason.UNKNOWN)
            assertEquals(rejected, ScreeningRules.decide(call, strict))
            assertEquals(if (equivalent) ScreeningDecision.AllowRing else rejected,
                ScreeningRules.decide(call, strict.copy(explicitAllow = setOf(entry))))
        }
    }

    @Test fun textDenyAndAllow() {
        for ((entry, sender) in directions) {
            val sms = IncomingSms(sender, body = "offer", homeCountry = iso)
            val base = SmsScreeningConfig(enabled = true)
            assertEquals(if (equivalent) ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY) else ScreeningDecision.AllowRing,
                ScreeningRules.decideSms(sms, base.copy(explicitDeny = setOf(entry))))
            // Even 8-digit national senders bypassing rejectUnknown must fail this control.
            val strict = base.copy(keywordRules = setOf("offer|silent_reject"))
            val rejected = ScreeningDecision.SilentReject(RejectReason.UNKNOWN)
            assertEquals(rejected, ScreeningRules.decideSms(sms, strict))
            assertEquals(if (equivalent) ScreeningDecision.AllowRing else rejected,
                ScreeningRules.decideSms(sms, strict.copy(explicitAllow = setOf(entry))))
        }
    }

    @Test fun spamListAndRecentlyDialled() {
        val code = CallerCountry.callingCode(iso)
        for ((entry, caller) in directions) {
            val parsed = SpamListParser.parse(entry, code) as SpamListParse.Ok
            val key = requireNotNull(SpamListParser.internationalDigits(caller, code))
            assertEquals(equivalent, parsed.list.contains(key))
            assertFalse(parsed.list.contains(key.dropLast(1) + if (key.last() == '9') '8' else '9'))
            assertEquals(equivalent, RecentlyDialled.contains(listOf(entry), caller, iso))
        }
    }

    @Test fun nationalPlanAndExplicitIdentities() {
        assertEquals(iso, CallerCountry.of(national, iso))
        assertEquals(iso, CallerCountry.of(international, iso))
        assertEquals(equivalent, CallerCountry.internationalDigits(national, iso) == digits)
        val key = requireNotNull(CountryPhoneReader.internationalDigits(national, iso))
        assertEquals(key, CountryPhoneReader.internationalDigits("+$key", null))
        assertEquals(digits, CountryPhoneReader.internationalDigits(international, "GB"))
    }

    @Test fun originExitCodesReachAnotherCountry() {
        val target = if (iso == "GB") "61491570006" else "447700900123"
        for (prefix in exits.split(',')) {
            // The xx in Brazil stands for a two-digit carrier selection code.
            val dialled = prefix.replace("xx", "21") + target
            assertEquals(dialled, target, CallerCountry.internationalDigits(dialled, iso))
            assertTrue(ScreeningRules.isAllowed(dialled, ScreeningConfig(explicitAllow = setOf("+$target")), iso))
        }
    }
}
