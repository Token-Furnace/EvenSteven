package org.evensteven.phone.telecom

import android.telecom.TelecomManager
import org.evensteven.phone.model.CallerPresentation
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Issue #29/#30 residual: the Telecom int -> model mapping at the cellular
 * boundary, including UNAVAILABLE (=5), which previously fell through to
 * UNKNOWN and so could show a populated handle/name.
 */
class TelecomPresentationMappingTest {

    @Test
    fun knownPresentationsMapExplicitly() {
        assertEquals(CallerPresentation.ALLOWED, mapTelecomPresentation(TelecomManager.PRESENTATION_ALLOWED))
        assertEquals(CallerPresentation.RESTRICTED, mapTelecomPresentation(TelecomManager.PRESENTATION_RESTRICTED))
        assertEquals(CallerPresentation.UNKNOWN, mapTelecomPresentation(TelecomManager.PRESENTATION_UNKNOWN))
        assertEquals(CallerPresentation.PAYPHONE, mapTelecomPresentation(TelecomManager.PRESENTATION_PAYPHONE))
        assertEquals(CallerPresentation.UNAVAILABLE, mapTelecomPresentation(TelecomManager.PRESENTATION_UNAVAILABLE))
    }

    @Test
    fun rawPlatformValuesMatchNamedConstants() {
        // android.telecom.TelecomManager: ALLOWED=1, RESTRICTED=2, UNKNOWN=3,
        // PAYPHONE=4, UNAVAILABLE=5 (verified against the platform constants).
        assertEquals(CallerPresentation.ALLOWED, mapTelecomPresentation(1))
        assertEquals(CallerPresentation.RESTRICTED, mapTelecomPresentation(2))
        assertEquals(CallerPresentation.UNKNOWN, mapTelecomPresentation(3))
        assertEquals(CallerPresentation.PAYPHONE, mapTelecomPresentation(4))
        assertEquals(CallerPresentation.UNAVAILABLE, mapTelecomPresentation(5))
    }

    @Test
    fun unknownFutureValuesMapToUnknown() {
        assertEquals(CallerPresentation.UNKNOWN, mapTelecomPresentation(0))
        assertEquals(CallerPresentation.UNKNOWN, mapTelecomPresentation(-1))
        assertEquals(CallerPresentation.UNKNOWN, mapTelecomPresentation(6))
        assertEquals(CallerPresentation.UNKNOWN, mapTelecomPresentation(Int.MAX_VALUE))
    }
}
