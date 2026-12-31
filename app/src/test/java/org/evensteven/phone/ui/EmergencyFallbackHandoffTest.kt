package org.evensteven.phone.ui

import org.evensteven.phone.service.EmergencyFallbackUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EmergencyFallbackHandoffTest {
    private val fallback = EmergencyFallbackUi("fixture", "offline", null)
    private val attempts = mutableListOf<Triple<String, String, String?>>()

    private fun fakeLauncher(action: String, number: String, target: String?): Boolean {
        attempts += Triple(action, number, target)
        return target == "fake.system"
    }

    @Test
    fun explicitTapOpensOnlyTheSystemDialerWithTheFailedNumber() {
        assertTrue(fallback.openDialer("fake.system", ::fakeLauncher))
        assertEquals(listOf(Triple("android.intent.action.DIAL", "fixture", "fake.system")), attempts)
    }

    @Test
    fun noSystemPackageUsesOnlyThePlainDialerRequest() {
        val opened = fallback.openDialer(null) { action, number, target ->
            attempts += Triple(action, number, target)
            true
        }
        assertTrue(opened)
        assertEquals(listOf(Triple("android.intent.action.DIAL", "fixture", null)), attempts)
    }

    @Test
    fun unavailableDialerOffersOnlyDialAndReportsFailureSoTheDialogStaysOpen() {
        assertFalse(fallback.openDialer("missing", ::fakeLauncher))
        assertEquals(
            listOf(
                Triple("android.intent.action.DIAL", "fixture", "missing"),
                Triple("android.intent.action.DIAL", "fixture", null)
            ),
            attempts
        )
    }
}
