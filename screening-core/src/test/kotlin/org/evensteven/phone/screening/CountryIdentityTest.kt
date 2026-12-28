package org.evensteven.phone.screening

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Consumer-level checks for the country identity oracle; all numbers are synthetic. */
class CountryIdentityTest {
    private data class Row(val iso: String, val group: String, val national: String, val e164: String, val exit: String)

    private val rows: List<Row> by lazy {
        File("testdata/country-identities.tsv").readLines().drop(1).filter(String::isNotBlank).map { line ->
            val c = line.split('\t')
            require(c.size == 5) { "Expected five non-emergency columns: $line" }
            Row(c[0], c[1], c[2], c[3], c[4])
        }
    }

    private fun call(number: String, region: String) = IncomingCall(number, homeCountry = region)
    private val denyBase get() = ScreeningConfig(enabled = true)
    private val allowBase get() = ScreeningConfig(enabled = true, actions = rejecting(CallRule.NOT_CONTACT))
    private val smsBase get() = SmsScreeningConfig(enabled = true, rejectUnknown = true, keywordRules = setOf("offer|silent_reject"))

    @Test fun callDenyAndAllowMatchBothNationalInternationalDirectionsAcrossOracle() {
        assertEquals("oracle rows", 37, rows.size)
        assertEquals("one row per ISO", rows.size, rows.map { it.iso }.toSet().size)
        for (r in rows) {
            // AR mobile dialling adds 9 after the country code. Its national mobile
            // shape is ambiguous with fixed-line identity absent an explicit +549.
            if (r.iso == "AR") continue
            assertEquals("${r.iso} national deny -> intl caller", ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY),
                ScreeningRules.decide(call(r.e164, r.iso), denyBase.copy(explicitDeny = setOf(r.national))))
            assertEquals("${r.iso} intl deny -> national caller", ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY),
                ScreeningRules.decide(call(r.national, r.iso), denyBase.copy(explicitDeny = setOf(r.e164))))
            assertEquals("${r.iso} national allow -> intl caller", ScreeningDecision.AllowRing,
                ScreeningRules.decide(call(r.e164, r.iso), allowBase.copy(explicitAllow = setOf(r.national))))
            assertEquals("${r.iso} intl allow -> national caller", ScreeningDecision.AllowRing,
                ScreeningRules.decide(call(r.national, r.iso), allowBase.copy(explicitAllow = setOf(r.e164))))
            // Positive reject control proves allow's ring is due to the matching entry.
            assertEquals("${r.iso} allow control", ScreeningDecision.Reject(RejectReason.UNKNOWN),
                ScreeningRules.decide(call(r.e164, r.iso), allowBase))
        }
    }

    @Test fun smsDenyAndAllowMatchBothNationalInternationalDirectionsAcrossOracle() {
        for (r in rows) {
            if (r.iso == "AR") continue
            assertEquals("${r.iso} national SMS deny", ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY),
                ScreeningRules.decideSms(IncomingSms(r.e164, homeCountry = r.iso), smsBase.copy(explicitDeny = setOf(r.national))))
            assertEquals("${r.iso} international SMS deny", ScreeningDecision.Reject(RejectReason.EXPLICIT_DENY),
                ScreeningRules.decideSms(IncomingSms(r.national, homeCountry = r.iso), smsBase.copy(explicitDeny = setOf(r.e164))))
            assertEquals("${r.iso} national SMS allow", ScreeningDecision.AllowRing,
                ScreeningRules.decideSms(IncomingSms(r.e164, body = "offer", homeCountry = r.iso), smsBase.copy(explicitAllow = setOf(r.national))))
            assertEquals("${r.iso} international SMS allow", ScreeningDecision.AllowRing,
                ScreeningRules.decideSms(IncomingSms(r.national, body = "offer", homeCountry = r.iso), smsBase.copy(explicitAllow = setOf(r.e164))))
            assertEquals("${r.iso} SMS allow control", ScreeningDecision.SilentReject(RejectReason.UNKNOWN),
                ScreeningRules.decideSms(IncomingSms(r.e164, body = "offer", homeCountry = r.iso), smsBase))
        }
    }

    @Test fun spamListAndRecentDialUseCountryIdentity() {
        assertEquals("oracle rows", 37, rows.size)
        assertEquals("one row per ISO", rows.size, rows.map { it.iso }.toSet().size)
        for (r in rows) {
            val parsed = SpamListParser.parse(r.national, CallerCountry.callingCode(r.iso))
            assertTrue("${r.iso} spam list parses", parsed is SpamListParse.Ok)
            if (parsed is SpamListParse.Ok) {
                val digits = r.e164.removePrefix("+")
                assertEquals("${r.iso} real spam match", r.iso != "AR", parsed.list.contains(digits))
                assertFalse("${r.iso} adjacent number misses", parsed.list.contains(digits.dropLast(1) + if (digits.last() == '9') '8' else '9'))
            }
            assertEquals("${r.iso} recently dialled national -> intl", r.iso != "AR", RecentlyDialled.contains(listOf(r.national), r.e164, r.iso))
            assertEquals("${r.iso} recently dialled intl -> national", r.iso != "AR", RecentlyDialled.contains(listOf(r.e164), r.national, r.iso))
        }
        val br = rows.single { it.iso == "BR" }
        assertFalse("BR different area identity", RecentlyDialled.contains(listOf(br.national), "+5512900000001", "BR"))
        assertNotEquals("distinct country identities stay distinct", ScreeningRules.canonicalNumber(br.e164, "BR"),
            ScreeningRules.canonicalNumber("+5411900000001", "AR"))
    }

    @Test fun callerCountryAndExitPrefixesUseOracleRows() {
        for (r in rows) {
            assertEquals("${r.iso} caller country", r.iso, CallerCountry.of(r.e164, r.iso))
            assertEquals("${r.iso} national country", r.iso, CallerCountry.of(r.national, r.iso))
            val digits = r.e164.removePrefix("+")
            val exit = if (r.exit == "00xx") "0021" else r.exit.substringBefore(',')
            if (r.exit != "00xx" && exit.isNotBlank()) {
                assertEquals("${r.iso} exit $exit", digits, CallerCountry.internationalDigits(exit + digits, r.iso))
            }
        }
        // Carrier-select prefixes include a provider code before country code.
        assertEquals("5511900000001", CallerCountry.internationalDigits("0021551190000001", "BR"))
        // AR explicit mobile +549 is separable; national 11... alone is not.
        assertEquals("5491100000001", CallerCountry.internationalDigits("+5491100000001", "AR"))
        assertNotEquals("AR mobile and landline ambiguity remains separate", CallerCountry.internationalDigits("1100000001", "AR"),
            CallerCountry.internationalDigits("+5491100000001", "AR"))
        assertEquals("India can be typed without trunk zero", "919876543210", CallerCountry.internationalDigits("9876543210", "IN"))
        val inRow = rows.single { it.iso == "IN" }
        assertEquals("India oracle without trunk zero", ScreeningRules.canonicalNumber(inRow.e164, "IN"),
            ScreeningRules.canonicalNumber(inRow.national.removePrefix("0"), "IN"))
        assertEquals("AR mobile/fixed-line national forms remain separate", ScreeningDecision.AllowRing,
            ScreeningRules.decide(call("+5491100000001", "AR"), denyBase.copy(explicitDeny = setOf("1100000001"))))
    }

    @Test fun sharedSuffixDoesNotCreateCrossCountryMatchAndUnknownRegionStaysLegacy() {
        val gb = rows.single { it.iso == "GB" }
        val fr = rows.single { it.iso == "FR" }
        val rule = denyBase.copy(explicitDeny = setOf(gb.national))
        assertEquals(ScreeningDecision.AllowRing, ScreeningRules.decide(call(fr.e164, "GB"), rule))
        assertEquals(ScreeningDecision.AllowRing, ScreeningRules.decide(IncomingCall(gb.national), denyBase.copy(explicitDeny = setOf(gb.e164))))
        assertTrue(RecentlyDialled.contains(listOf(gb.national), gb.e164, "GB"))
        assertFalse(RecentlyDialled.contains(listOf(gb.national), fr.e164, "GB"))
    }
}
