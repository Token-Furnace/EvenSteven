package org.evensteven.phone.ring

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #844 vibration re-assert matrix: a scheduled tick may restart the waveform
 * only for the same still-ringing, not-silenced, not-lab-owned call whose
 * policy still wants vibration. Pure JVM.
 */
class VibrationReassertTest {

    private fun can(
        scheduledOwner: String = "sip:call-1",
        owner: String? = "sip:call-1",
        silencedOwner: String? = null,
        labWavRingEngineActive: Boolean = false,
        policyWantsVibration: Boolean = true,
    ) = VibrationReassert.canVibrate(
        scheduledOwner = scheduledOwner,
        owner = owner,
        silencedOwner = silencedOwner,
        labWavRingEngineActive = labWavRingEngineActive,
        policyWantsVibration = policyWantsVibration,
    )

    @Test
    fun `same ringing owner re-asserts`() {
        assertTrue(can())
    }

    @Test
    fun `a different owner never re-asserts`() {
        assertFalse(can(owner = "sip:call-2"))
        assertFalse(can(owner = null))
    }

    @Test
    fun `a silenced call never re-vibrates`() {
        assertFalse(can(silencedOwner = "sip:call-1"))
        // A stale silence for another owner does not block this one.
        assertTrue(can(silencedOwner = "sip:call-2"))
    }

    @Test
    fun `the lab WAV engine owning the ring blocks vibration`() {
        assertFalse(can(labWavRingEngineActive = true))
    }

    @Test
    fun `a policy that no longer wants vibration blocks it`() {
        assertFalse(can(policyWantsVibration = false))
    }

    @Test
    fun `the first start waits out the library INVITE window and re-asserts later`() {
        assertEquals(150L, VibrationReassert.DELAYS_MS.first())
        assertTrue(VibrationReassert.DELAYS_MS.toList().zipWithNext().all { (a, b) -> b > a })
        assertTrue(VibrationReassert.DELAYS_MS.size >= 3)
    }
}
