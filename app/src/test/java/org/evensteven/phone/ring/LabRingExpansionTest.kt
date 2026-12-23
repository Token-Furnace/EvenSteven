package org.evensteven.phone.ring

import org.evensteven.phone.ui.ring.RingAccountKeys
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #844 lab selector matrix: `all-lab` must never address a SIM line (it would
 * silence the owner's personal line), `all` is the explicit everything choice,
 * and explicit keys address exactly one account.
 */
class LabRingExpansionTest {

    private val sipA = "sip:aaaaaaaa-1111-4111-8111-aaaaaaaaaaaa"
    private val sipB = "sip:bbbbbbbb-2222-4222-8222-bbbbbbbbbbbb"
    private val sipStored = "sip:cccccccc-3333-4333-8333-cccccccccccc"
    private val sim5 = "sim:5"
    private val simSlot = "sim-slot:1"
    private val simHandle = "sim-handle:9"

    @Test
    fun allLabExpandsSipAccountsOnlyNeverSim() {
        val result = LabRingExpansion.expand(
            requested = LabRingExpansion.ALL_LAB,
            sipKeys = listOf(sipA, sipB),
            simKeys = listOf(sim5),
            storedKeys = listOf(simSlot, simHandle, sipStored),
        )
        assertEquals(listOf(sipA, sipB, sipStored).sorted(), result.sipKeys)
        assertTrue(result.simKeys.isEmpty())
        assertTrue(result.keys.none { RingAccountKeys.isSim(it) })
        assertTrue(result.sipOnlyWarning)
        assertEquals(LabRingExpansion.Scope.SIP_ONLY, result.scope)
    }

    @Test
    fun allLabNeverUsesStoredSimKeysEvenWhenNoSipExists() {
        val result = LabRingExpansion.expand(
            requested = LabRingExpansion.ALL_LAB,
            sipKeys = emptyList(),
            simKeys = emptyList(),
            storedKeys = listOf(sim5, simSlot),
        )
        assertTrue(result.sipKeys.isEmpty())
        assertTrue(result.simKeys.isEmpty())
        assertTrue(result.keys.isEmpty())
        assertTrue(result.sipOnlyWarning)
    }

    @Test
    fun allExpandsSipAndSimIncludingStoredKeys() {
        val result = LabRingExpansion.expand(
            requested = LabRingExpansion.ALL,
            sipKeys = listOf(sipA),
            simKeys = listOf(sim5),
            storedKeys = listOf(sipStored, simHandle),
        )
        assertEquals(listOf(sipA, sipStored).sorted(), result.sipKeys)
        assertEquals(listOf(sim5, simHandle).sorted(), result.simKeys)
        assertFalse(result.sipOnlyWarning)
        assertEquals(LabRingExpansion.Scope.EVERYTHING, result.scope)
    }

    @Test
    fun explicitSipKeyAddressesExactlyThatAccount() {
        val result = LabRingExpansion.expand(
            requested = sipA,
            sipKeys = listOf(sipB),
            simKeys = listOf(sim5),
        )
        assertEquals(listOf(sipA), result.sipKeys)
        assertTrue(result.simKeys.isEmpty())
        assertTrue(result.otherKeys.isEmpty())
        assertFalse(result.sipOnlyWarning)
        assertEquals(LabRingExpansion.Scope.EXPLICIT, result.scope)
    }

    @Test
    fun explicitSimKeyAddressesExactlyThatLine() {
        val result = LabRingExpansion.expand(
            requested = sim5,
            sipKeys = listOf(sipA),
            simKeys = listOf(simSlot),
        )
        assertTrue(result.sipKeys.isEmpty())
        assertEquals(listOf(sim5), result.simKeys)
        assertFalse(result.sipOnlyWarning)
    }

    @Test
    fun explicitSimSlotAndHandleKeysStaySim() {
        listOf(simSlot, simHandle).forEach { key ->
            val result = LabRingExpansion.expand(key, sipKeys = listOf(sipA), simKeys = emptyList())
            assertTrue(result.sipKeys.isEmpty())
            assertEquals(listOf(key), result.simKeys)
        }
    }

    @Test
    fun explicitUnknownKeyPassesThroughUnchanged() {
        val result = LabRingExpansion.expand("legacy:key", sipKeys = listOf(sipA), simKeys = listOf(sim5))
        assertTrue(result.sipKeys.isEmpty())
        assertTrue(result.simKeys.isEmpty())
        assertEquals(listOf("legacy:key"), result.otherKeys)
        assertEquals(listOf("legacy:key"), result.keys)
    }
}
