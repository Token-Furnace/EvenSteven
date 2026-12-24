package org.evensteven.phone.ui.settings

import org.evensteven.phone.data.BoundSimLine
import org.evensteven.phone.data.SimInventory
import org.evensteven.phone.data.SimStatus
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.SipAccount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The consent line list: SIM lines then SIP accounts, well-formed keys only.
 * Unknown or malformed line keys get no control at all.
 */
class ConsentLookupLinesTest {

    private fun sim(subId: Int?, slot: Int, handle: String, label: String): BoundSimLine<android.telecom.PhoneAccountHandle> =
        BoundSimLine(
            descriptor = SimLineDescriptor(
                id = CallLineId.Sim("pkg", "cls", handle, 0),
                slotIndex = slot,
                systemLabel = label
            ),
            handle = android.telecom.PhoneAccountHandle(android.content.ComponentName("pkg", "cls"), "h"),
            subscriptionId = subId
        )

    @Test
    fun `SIM lines list by subscription handle fallback keys never slot, unknown excluded`() {
        val inventory = SimInventory(
            status = SimStatus.READY,
            bindings = listOf(
                sim(3, 0, "h1", "SIM 1"),
                sim(null, 1, "h2", "SIM 2"),
                sim(null, -1, "", "Ghost")
            )
        )
        val lines = consentLookupLines(inventory, emptyList())
        assertEquals(2, lines.size)
        assertEquals("sim:3", lines[0].key)
        assertEquals("SIM 1", lines[0].label)
        assertEquals("sim-handle:h2", lines[1].key)
        assertEquals("SIM 2", lines[1].label)
    }

    @Test
    fun `no subscription and no handle gets no consent control fail-closed`() {
        val inventory = SimInventory(
            status = SimStatus.READY,
            bindings = listOf(
                BoundSimLine(
                    descriptor = SimLineDescriptor(
                        id = CallLineId.Sim("pkg", "cls", "", 0),
                        slotIndex = 2,
                        systemLabel = "Slot three"
                    ),
                    handle = android.telecom.PhoneAccountHandle(android.content.ComponentName("pkg", "cls"), "h"),
                    subscriptionId = null
                )
            )
        )
        // The SIM cannot be named per line (no subscription, blank handle id):
        // the physical slot must never become its consent line, so there is no
        // control at all and consent fails closed (ES-PEI23 obs4 repair).
        assertTrue(consentLookupLines(inventory, emptyList()).isEmpty())
    }

    @Test
    fun `SIM swap keeps every SIM its own consent line never the slot`() {
        // Two SIMs, subscription ids unavailable: consent lines are the SIM
        // handle ids, so swapping the SIMs between slots leaves each consent
        // cell on its own SIM (ES-PEI23 obs4 repair).
        val before = SimInventory(
            status = SimStatus.READY,
            bindings = listOf(
                sim(null, 0, "hA", "SIM A"),
                sim(null, 1, "hB", "SIM B"),
            )
        )
        val afterSwap = SimInventory(
            status = SimStatus.READY,
            bindings = listOf(
                sim(null, 1, "hA", "SIM A"),
                sim(null, 0, "hB", "SIM B"),
            )
        )
        assertEquals(
            listOf("sim-handle:hA", "sim-handle:hB"),
            consentLookupLines(before, emptyList()).map { it.key }
        )
        assertEquals(
            listOf("sim-handle:hA", "sim-handle:hB"),
            consentLookupLines(afterSwap, emptyList()).map { it.key }
        )
        assertEquals(
            listOf("SIM A", "SIM B"),
            consentLookupLines(afterSwap, emptyList()).map { it.label }
        )
    }

    @Test
    fun `SIP accounts list behind their id, malformed ids excluded`() {
        val accounts = listOf(
            SipAccount(id = "office", displayName = "Office", username = "u", password = "p", domain = "d"),
            SipAccount(id = "bad id", displayName = "Bad", username = "u", password = "p", domain = "d"),
            SipAccount(id = "", displayName = "Empty", username = "u", password = "p", domain = "d")
        )
        val lines = consentLookupLines(SimInventory(SimStatus.READY), accounts)
        assertEquals(1, lines.size)
        assertEquals("sip:office", lines[0].key)
        assertEquals("Office", lines[0].label)
    }

    @Test
    fun `SIM lines come before SIP accounts`() {
        val inventory = SimInventory(
            status = SimStatus.READY,
            bindings = listOf(sim(1, 0, "h", "SIM"))
        )
        val accounts = listOf(
            SipAccount(id = "acc", displayName = "SIP", username = "u", password = "p", domain = "d")
        )
        val lines = consentLookupLines(inventory, accounts)
        assertEquals(2, lines.size)
        assertEquals("sim:1", lines[0].key)
        assertEquals("sip:acc", lines[1].key)
    }
}
