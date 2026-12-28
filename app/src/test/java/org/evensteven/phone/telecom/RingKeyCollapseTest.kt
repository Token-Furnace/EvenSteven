package org.evensteven.phone.telecom

import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.ui.ring.RingAccountKeys
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * #844 audit Gap 1: ring-time SIM key never collapses to the shared
 * `sim:unknown` for an identifiable line, and never reads another line's
 * settings (the repository refuses the shared keys; ring decision treats
 * the refused marker as DEFAULT policy - pinned by IncomingRingController
 * consumption tests in the ring suite).
 */
class RingKeyCollapseTest {

    private fun sim(id: String, handle: String = "handle-$id", userId: Int = 0) = CallLineId.Sim(
        packageName = "pkg",
        componentClassName = "cls",
        handleId = handle,
        userId = userId,
    )

    private fun project(
        descriptorId: CallLineId.Sim,
        handleId: String,
        subscriptionId: Int? = 1,
        slotIndex: Int = 0,
    ) = BindingProjection(
        descriptorId = descriptorId,
        handleId = handleId,
        descriptorHandleId = descriptorId.handleId,
        subscriptionId = subscriptionId,
        slotIndex = slotIndex,
    )

    @Test
    fun `binding present by descriptor id gives the UI key`() {
        val id = sim("sim-1", handle = "h-1")
        val binding = project(id, handleId = "h-1", subscriptionId = 7, slotIndex = 2)
        assertEquals("sim:7", CellularCallManager.ringKeyForSimPure(id, listOf(binding)))
    }

    @Test
    fun `binding miss by descriptor id falls to handle equality second pass`() {
        val id = sim("sim-1", handle = "h-1")
        val other = sim("sim-other", handle = "h-other")
        val binding = project(other, handleId = "h-1", subscriptionId = 9, slotIndex = 1)
        assertEquals("sim:9", CellularCallManager.ringKeyForSimPure(id, listOf(binding)))
    }

    @Test
    fun `binding present keeps slot key when no subscription id`() {
        val id = sim("sim-1", handle = "h-1")
        val binding = project(id, handleId = "h-1", subscriptionId = null, slotIndex = 3)
        assertEquals("sim-slot:3", CellularCallManager.ringKeyForSimPure(id, listOf(binding)))
    }

    @Test
    fun `unbindable but identifiable line gets per-line handle key never sim-unknown`() {
        val id = sim("sim-1", handle = "h-unique-42")
        val key = CellularCallManager.ringKeyForSimPure(id, emptyList())
        assertEquals("sim-handle:h-unique-42", key)
        assertNotEquals(RingAccountKeys.SIM_UNKNOWN, key)
        assertNotEquals(RingAccountKeys.SIM_UNKNOWN_REFUSED, key)
    }

    @Test
    fun `two unbindable SIMs never share a key`() {
        val a = CellularCallManager.ringKeyForSimPure(sim("a", handle = "ha"), emptyList())
        val b = CellularCallManager.ringKeyForSimPure(sim("b", handle = "hb"), emptyList())
        assertNotEquals(a, b)
    }

    @Test
    fun `null accountHandle resolves to the refused marker not sim-unknown`() {
        val key = CellularCallManager.ringKeyForSimPure(null, emptyList())
        assertEquals(RingAccountKeys.SIM_UNKNOWN_REFUSED, key)
        assertNotEquals(RingAccountKeys.SIM_UNKNOWN, key)
    }

    @Test
    fun `refused marker is not a storage key`() {
        assertNotEquals(RingAccountKeys.SIM_UNKNOWN, RingAccountKeys.SIM_UNKNOWN_REFUSED)
    }
}
