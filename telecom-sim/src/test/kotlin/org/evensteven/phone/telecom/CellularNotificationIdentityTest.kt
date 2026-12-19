package org.evensteven.phone.telecom

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Issue #29/#30 residual: the pure cellular notification title/body seam
 * over already-gated snapshot values. Restricted identities must expose
 * neither a number nor the bullet separator in the body.
 */
class CellularNotificationIdentityTest {

    private val unknown = "Unknown"

    @Test
    fun restrictedIdentityExposesNothing() {
        // Both fields gated: composer collapsed the name to Unknown and
        // blanked the number. The notification shows only that, plus the
        // line label; no number and no bullet leak.
        val identity = cellularNotificationIdentity(
            remoteName = unknown,
            remoteNumber = "",
            lineLabel = "Personal SIM",
            unknownLabel = unknown,
        )

        assertEquals(unknown, identity.title)
        assertEquals("SIM (Personal SIM)", identity.body)
    }

    @Test
    fun restrictedNumberWithAllowedNameShowsNameWithoutNumberOrBullet() {
        val identity = cellularNotificationIdentity(
            remoteName = "Carrier Name",
            remoteNumber = "",
            lineLabel = "Personal SIM",
            unknownLabel = unknown,
        )

        assertEquals("Carrier Name", identity.title)
        assertEquals("SIM (Personal SIM)", identity.body)
    }

    @Test
    fun allowedIdentityIsUnchanged() {
        val identity = cellularNotificationIdentity(
            remoteName = "Alice",
            remoteNumber = "+15550001111",
            lineLabel = "Personal SIM",
            unknownLabel = unknown,
        )

        assertEquals("Alice", identity.title)
        assertEquals("SIM (Personal SIM) • +15550001111", identity.body)

        // Legacy title fallback: blank name shows the number.
        val numberTitle = cellularNotificationIdentity(
            remoteName = "",
            remoteNumber = "+15550001111",
            lineLabel = "Personal SIM",
            unknownLabel = unknown,
        )

        assertEquals("+15550001111", numberTitle.title)
        assertEquals("SIM (Personal SIM) • +15550001111", numberTitle.body)
    }

    @Test
    fun absentIdentityFallsBackToUnknownTitle() {
        val identity = cellularNotificationIdentity(
            remoteName = "",
            remoteNumber = "",
            lineLabel = "Personal SIM",
            unknownLabel = unknown,
        )

        assertEquals(unknown, identity.title)
        assertEquals("SIM (Personal SIM)", identity.body)
    }
}
