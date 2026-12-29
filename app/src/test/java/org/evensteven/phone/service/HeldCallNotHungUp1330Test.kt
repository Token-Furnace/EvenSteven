package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1325 / #1330: a healthy call on hold is never hung up because its line
 * failed to register for a while. A hang-up is owed only when the user or the
 * app ended the call (RFC 3261 section 15.1).
 *
 * The coordinator needs an Android runtime this host module does not ship, so
 * the debt sites are pinned in the source; the behaviour itself needs a device
 * or emulator run (hold, lose registration, register again, resume).
 */
class HeldCallNotHungUp1330Test {

    private val coord: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    private fun calls(name: String): List<Int> =
        Regex("(?<!fun )\\b" + Regex.escape(name)).findAll(coord).map { it.range.first }.toList()

    private fun enclosingFunction(at: Int): String =
        Regex("fun (\\w+)\\(").findAll(coord.substring(0, at)).last().groupValues[1]

    @Test
    fun onlyAnEndOwesAHangup() {
        assertEquals(
            listOf("offlineEndDeferred", "recordPendingBye"),
            calls("pendingByes.record(").map(::enclosingFunction).sorted()
        )
        // recordPendingBye: only the app's own connection-lost end.
        assertEquals(
            listOf("onSipMediaConnectionLost"),
            calls("recordPendingBye(").map(::enclosingFunction)
        )
    }

    @Test
    fun registrationChangeRecordsNoDebt() {
        val body = coord.substringAfter("override fun onRegistrationChanged(status: AccountStatus)")
            .substringBefore("private fun recordPendingBye(")
        assertFalse(body.contains("pendingByes.record("))
        assertFalse(body.contains("noteOwedHangup("))
    }

    @Test
    fun oldRegistrationStillCountsAliveForATappedEnd() {
        assertTrue(
            SipCallTransitions.transportCountsAlive(
                registeredNow = true,
                answered = true,
                lastRegisteredTransitionMs = 0L,
                nowMs = 3_600_000L,
                freshWindowMs = Long.MAX_VALUE,
            )
        )
        assertTrue(coord.contains("freshWindowMs = Long.MAX_VALUE"))
    }
}
