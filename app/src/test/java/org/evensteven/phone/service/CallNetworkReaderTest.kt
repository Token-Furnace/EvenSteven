package org.evensteven.phone.service

import org.evensteven.phone.sip.CellularType
import org.evensteven.phone.sip.NetworkTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallNetworkReaderTest {

    private fun raw(
        wifi: Boolean = false,
        cellular: Boolean = false,
        other: Boolean = false,
        vpn: Boolean = false,
        validated: Boolean? = null,
        blocked: Boolean = false,
        changes: Int = 0,
        wifiDbm: Int? = null,
        wifiFreq: Int? = null,
        tx: Int? = null,
        rx: Int? = null,
        level: Int? = null,
        cellDbm: Int? = null,
        cellType: CellularType? = null,
        frozen: Boolean = false,
    ) = CallNetworkReader.Raw(
        wifi, cellular, other, vpn, validated, blocked, changes,
        wifiDbm, wifiFreq, tx, rx, level, cellDbm, cellType, frozen,
    )

    @Test
    fun `wifi validated carries readings`() {
        val s = CallNetworkReader.assemble(
            raw(wifi = true, validated = true, wifiDbm = -58, wifiFreq = 5240, tx = 866, rx = 866)
        )
        assertEquals(NetworkTransport.WIFI, s.transport)
        assertEquals(true, s.validated)
        assertEquals(-58, s.wifiDbm)
    }

    @Test
    fun `vpn over cellular keeps cellular type and flags vpn`() {
        val s = CallNetworkReader.assemble(
            raw(cellular = true, vpn = true, validated = true, level = 3, cellDbm = -98,
                cellType = CellularType.LTE)
        )
        assertEquals(NetworkTransport.CELLULAR, s.transport)
        assertTrue(s.vpn)
        assertEquals(CellularType.LTE, s.cellularType)
    }

    @Test
    fun `blocked and no network stay distinct unknowns`() {
        val blocked = CallNetworkReader.assemble(raw(wifi = true, validated = false, blocked = true))
        assertTrue(blocked.blocked)
        assertEquals(false, blocked.validated)

        val none = CallNetworkReader.assemble(raw())
        assertEquals(NetworkTransport.NONE, none.transport)
        assertNull(none.validated)
        assertNull(none.wifiDbm)
        assertNull(none.cellularDbm)
        assertNull(none.cellularType)
    }

    @Test
    fun `frozen display off read passes through`() {
        val s = CallNetworkReader.assemble(raw(cellular = true, frozen = true, cellDbm = -110))
        assertTrue(s.frozen)
        assertEquals(-110, s.cellularDbm)
    }
}
