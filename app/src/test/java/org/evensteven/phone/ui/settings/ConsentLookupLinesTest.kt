package org.evensteven.phone.ui.settings

import org.evensteven.phone.data.BoundSimLine
import org.evensteven.phone.data.SimInventory
import org.evensteven.phone.data.SimStatus
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.SipAccount
import org.junit.Assert.assertEquals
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
    fun `SIM lines list by subscription slot handle fallback keys, unknown excluded`() {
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
        assertEquals("sim-slot:1", lines[1].key)
        assertEquals("SIM 2", lines[1].label)
    }

    @Test
    fun `slot fallback key when no subscription and no handle`() {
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
        val lines = consentLookupLines(inventory, emptyList())
        assertEquals(1, lines.size)
        assertEquals("sim-slot:2", lines[0].key)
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
