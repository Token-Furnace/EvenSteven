package org.evensteven.phone.data

import org.junit.Assert.assertEquals
import org.junit.Test

class SimDiscoveryStatusTest {
    @Test
    fun `ui-error-preserved`() {
        val androidError = "Permission denied by TelecomManager"
        val result = SimDiscoveryResult(emptyList(), metadataError = androidError)
        assertEquals(androidError, result.metadataError)
        assertEquals(SimStatus.UNAVAILABLE, simDiscoveryStatus(lineCount = 0, metadataError = result.metadataError))
    }

    @Test
    fun `no lines with complete discovery is empty`() {
        assertEquals(SimStatus.EMPTY, simDiscoveryStatus(lineCount = 0, metadataError = null))
    }

    @Test
    fun `known lines remain ready even if another account metadata is unavailable`() {
        assertEquals(SimStatus.READY, simDiscoveryStatus(lineCount = 1, metadataError = "denied"))
    }
}
