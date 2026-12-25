package org.evensteven.phone.service

import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.ui.ring.RingAccountKeys
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * #844 audit Gap 2: a SIP leg whose lineId cast fails or is blank must never
 * fall back to the shared `sip:` prefix key (`RingAccountKeys.sip("") == "sip:"`)
 * - stored settings under `sip:` would bleed across SIP accounts. The refused
 * marker must resolve to DEFAULT policy, never another account's settings.
 */
class SipRingKeyCollapseTest {

    @Test
    fun `cast-fail lineId yields the refused marker not the shared prefix`() {
        val key = UnifiedCallCoordinator.sipRingAccountKeyPure(CallLineId.Sim(
            packageName = "pkg",
            componentClassName = "cls",
            handleId = "h",
            userId = 0,
        ))
        assertEquals(RingAccountKeys.SIP_UNKNOWN_REFUSED, key)
        assertNotEquals(RingAccountKeys.sip(""), key)
        assertNotEquals("sip:", key)
    }

    @Test
    fun `blank accountId yields the refused marker`() {
        assertEquals(RingAccountKeys.SIP_UNKNOWN_REFUSED, UnifiedCallCoordinator.sipRingAccountKeyPure(CallLineId.Sip(accountId = "")))
    }

    @Test
    fun `null lineId yields the refused marker`() {
        assertEquals(RingAccountKeys.SIP_UNKNOWN_REFUSED, UnifiedCallCoordinator.sipRingAccountKeyPure(null))
    }

    @Test
    fun `resolved account yields its own key`() {
        assertEquals("sip:acc-7", UnifiedCallCoordinator.sipRingAccountKeyPure(CallLineId.Sip(accountId = "acc-7")))
    }

    @Test
    fun `two cast-fail calls never share a settings key`() {
        val a = UnifiedCallCoordinator.sipRingAccountKeyPure(CallLineId.Sim(packageName = "p", componentClassName = "c", handleId = "a", userId = 0))
        val b = UnifiedCallCoordinator.sipRingAccountKeyPure(CallLineId.Sim(packageName = "p", componentClassName = "c", handleId = "b", userId = 0))
        assertEquals(a, b) // same marker: both must resolve DEFAULT policy, no per-line settings read
    }
}
