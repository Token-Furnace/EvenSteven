package org.evensteven.phone.screening

import org.junit.Assert.assertEquals
import org.junit.Test

/** Per-country cells over testdata/intl-numbers.tsv; see testdata/README.md. */
class IntlNumberMatrixTest {
    private fun rows(): List<List<String>> = read("intl-numbers.tsv").drop(1).map { it.split('\t') }

    private fun read(name: String): List<String> =
        javaClass.classLoader!!.getResource(name)!!.readText().lines()
            .filter { it.isNotBlank() && !it.startsWith("#") }

    /** Fails on a new failing cell and on a listed cell that now passes. INTL_STRICT=1 fails on any. */
    private fun verdict(cells: Map<String, Boolean>) {
        val failing = cells.filterValues { !it }.keys.sorted()
        println("INTL screening: ${cells.size} cells, ${failing.size} failing")
        failing.forEach { println("INTL-FAIL screening $it") }
        val expected = if (System.getenv("INTL_STRICT") == "1") emptyList() else read("known-screening.txt").sorted()
        assertEquals(expected.joinToString("\n"), failing.joinToString("\n"))
    }

    private fun on(deny: Set<String> = emptySet(), allow: Set<String> = emptySet()) = ScreeningConfig(
        enabled = true, explicitDeny = deny, explicitAllow = allow,
        actions = rejecting(CallRule.NOT_CONTACT),
    )

    private fun blocks(entry: String, caller: String, iso: String) =
        ScreeningRules.match(IncomingCall(caller, homeCountry = iso), on(deny = setOf(entry))) is CallMatch.Blocked

    private fun allows(entry: String, caller: String, iso: String) =
        ScreeningRules.decide(IncomingCall(caller, homeCountry = iso), on(allow = setOf(entry))) is ScreeningDecision.AllowRing

    private fun textBlocked(entry: String, sender: String) =
        ScreeningRules.decideSms(IncomingSms(sender), SmsScreeningConfig(enabled = true, explicitDeny = setOf(entry))) is ScreeningDecision.Reject

    @Test fun countries() = verdict(buildMap {
        for (r in rows()) {
            val iso = r[0]; val national = r[2]; val e164 = r[3]
            put("$iso call-block-national-entry", blocks(national, e164, iso))
            put("$iso call-block-national-caller", blocks(e164, national, iso))
            put("$iso call-allow-national-entry", allows(national, e164, iso))
            put("$iso call-allow-national-caller", allows(e164, national, iso))
            put("$iso text-block-national-entry", textBlocked(national, e164))
            put("$iso text-block-national-sender", textBlocked(e164, national))
            put("$iso caller-country-of-national-form", CallerCountry.of(national, iso) == iso)
            put("$iso spam-list-key-of-national-form",
                CallerCountry.internationalDigits(national, iso) == e164.removePrefix("+"))
            // Dialling abroad with this country's own exit code.
            val exit = r[4].substringBefore(',').removeSuffix("xx")
            val (target, targetIso) = if (iso == "GB") "61491570006" to "AU" else "447700900123" to "GB"
            put("$iso exit-code", CallerCountry.of(exit + target, iso) == targetIso)
        }
    })
}
