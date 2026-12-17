package org.evensteven.phone.telecom

import android.telecom.TelecomManager
import org.evensteven.phone.screening.CallerPresentation
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Issue #141 gating at the screening boundary: only a restricted handle may
 * become WITHHELD; every unattributable presentation fails open.
 */
class ScreeningPresentationTest {

    @Test
    fun knownPresentationsMapToTheirPolicyMeaning() {
        assertEquals(CallerPresentation.ALLOWED, TelecomManager.PRESENTATION_ALLOWED.toScreeningPresentation())
        assertEquals(CallerPresentation.WITHHELD, TelecomManager.PRESENTATION_RESTRICTED.toScreeningPresentation())
        assertEquals(CallerPresentation.UNKNOWN, TelecomManager.PRESENTATION_UNKNOWN.toScreeningPresentation())
        assertEquals(CallerPresentation.UNAVAILABLE, TelecomManager.PRESENTATION_UNAVAILABLE.toScreeningPresentation())
        assertEquals(CallerPresentation.UNKNOWN, TelecomManager.PRESENTATION_PAYPHONE.toScreeningPresentation())
    }

    @Test
    fun unknownFutureValuesFailOpenAsUnknown() {
        assertEquals(CallerPresentation.UNKNOWN, 0.toScreeningPresentation())
        assertEquals(CallerPresentation.UNKNOWN, (-1).toScreeningPresentation())
        assertEquals(CallerPresentation.UNKNOWN, Int.MAX_VALUE.toScreeningPresentation())
    }

    @Test
    fun onlyRestrictedCanBecomeWithheld() {
        val values = listOf(
            TelecomManager.PRESENTATION_ALLOWED,
            TelecomManager.PRESENTATION_RESTRICTED,
            TelecomManager.PRESENTATION_UNKNOWN,
            TelecomManager.PRESENTATION_UNAVAILABLE,
            TelecomManager.PRESENTATION_PAYPHONE,
            0,
            Int.MAX_VALUE,
        )
        for (value in values) {
            assertEquals(
                "presentation=$value",
                value == TelecomManager.PRESENTATION_RESTRICTED,
                value.toScreeningPresentation() == CallerPresentation.WITHHELD,
            )
        }
    }
}
