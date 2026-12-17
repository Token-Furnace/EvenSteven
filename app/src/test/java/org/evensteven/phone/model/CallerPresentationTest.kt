package org.evensteven.phone.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #29 D1: full 4x4 matrix for [presentationAllowsIdentity].
 *
 * Policy (single place: CallerPresentation.kt):
 * - showNumber = numberPres != RESTRICTED
 * - showName = namePres == ALLOWED || namePres == UNKNOWN
 *   (PAYPHONE/RESTRICTED name presentations never show a name)
 * - allowLookup = numberPres == ALLOWED only
 */
class CallerPresentationTest {

    private data class Case(
        val numberPres: CallerPresentation,
        val namePres: CallerPresentation,
        val expected: CallerPresentationDecision,
    )

    private fun decision(showNumber: Boolean, showName: Boolean, allowLookup: Boolean) =
        CallerPresentationDecision(
            showNumber = showNumber,
            showName = showName,
            allowLookup = allowLookup,
        )

    private val cases = listOf(
        // numberPres = ALLOWED: show number, lookup allowed.
        Case(CallerPresentation.ALLOWED, CallerPresentation.ALLOWED, decision(true, true, true)),
        Case(CallerPresentation.ALLOWED, CallerPresentation.RESTRICTED, decision(true, false, true)),
        Case(CallerPresentation.ALLOWED, CallerPresentation.UNKNOWN, decision(true, true, true)),
        Case(CallerPresentation.ALLOWED, CallerPresentation.PAYPHONE, decision(true, false, true)),
        // numberPres = RESTRICTED: hide number, never look up.
        Case(CallerPresentation.RESTRICTED, CallerPresentation.ALLOWED, decision(false, true, false)),
        Case(CallerPresentation.RESTRICTED, CallerPresentation.RESTRICTED, decision(false, false, false)),
        Case(CallerPresentation.RESTRICTED, CallerPresentation.UNKNOWN, decision(false, true, false)),
        Case(CallerPresentation.RESTRICTED, CallerPresentation.PAYPHONE, decision(false, false, false)),
        // numberPres = UNKNOWN: fail-open display, never look up.
        Case(CallerPresentation.UNKNOWN, CallerPresentation.ALLOWED, decision(true, true, false)),
        Case(CallerPresentation.UNKNOWN, CallerPresentation.RESTRICTED, decision(true, false, false)),
        Case(CallerPresentation.UNKNOWN, CallerPresentation.UNKNOWN, decision(true, true, false)),
        Case(CallerPresentation.UNKNOWN, CallerPresentation.PAYPHONE, decision(true, false, false)),
        // numberPres = PAYPHONE: show number, never look up.
        Case(CallerPresentation.PAYPHONE, CallerPresentation.ALLOWED, decision(true, true, false)),
        Case(CallerPresentation.PAYPHONE, CallerPresentation.RESTRICTED, decision(true, false, false)),
        Case(CallerPresentation.PAYPHONE, CallerPresentation.UNKNOWN, decision(true, true, false)),
        Case(CallerPresentation.PAYPHONE, CallerPresentation.PAYPHONE, decision(true, false, false)),
    )

    @Test
    fun fullMatrixMatchesPolicy() {
        assertEquals("matrix must cover all 4x4 combinations", 16, cases.size)
        assertEquals(
            "matrix must not duplicate a combination",
            16,
            cases.map { it.numberPres to it.namePres }.toSet().size,
        )
        for (case in cases) {
            assertEquals(
                "numberPres=${case.numberPres}, namePres=${case.namePres}",
                case.expected,
                presentationAllowsIdentity(case.numberPres, case.namePres),
            )
        }
    }

    @Test
    fun allowedPathShowsAndLooksUp() {
        val allowed = presentationAllowsIdentity(
            CallerPresentation.ALLOWED,
            CallerPresentation.ALLOWED,
        )
        assertTrue(allowed.showNumber)
        assertTrue(allowed.showName)
        assertTrue(allowed.allowLookup)
    }

    @Test
    fun restrictedNumberNeverLooksUpAndHidesNumber() {
        for (namePres in CallerPresentation.entries) {
            val decision = presentationAllowsIdentity(CallerPresentation.RESTRICTED, namePres)
            assertFalse("namePres=$namePres", decision.showNumber)
            assertFalse("namePres=$namePres", decision.allowLookup)
        }
    }

    @Test
    fun restrictedOrPayphoneNameNeverShowsName() {
        for (numberPres in CallerPresentation.entries) {
            assertFalse(
                "numberPres=$numberPres",
                presentationAllowsIdentity(numberPres, CallerPresentation.RESTRICTED).showName,
            )
            assertFalse(
                "numberPres=$numberPres",
                presentationAllowsIdentity(numberPres, CallerPresentation.PAYPHONE).showName,
            )
        }
    }

    @Test
    fun lookupIsAllowedOnlyForAllowedNumber() {
        for (numberPres in CallerPresentation.entries) {
            for (namePres in CallerPresentation.entries) {
                assertEquals(
                    "numberPres=$numberPres, namePres=$namePres",
                    numberPres == CallerPresentation.ALLOWED,
                    presentationAllowsIdentity(numberPres, namePres).allowLookup,
                )
            }
        }
    }
}
