package org.evensteven.phone.ui.settings

import org.evensteven.phone.data.SimInventory
import org.evensteven.phone.data.SimStatus
import org.evensteven.phone.data.inventoryFor
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * #1517 More info exactness at the inventory mapping: the SecurityException that
 * Android's TelecomManager.getPhoneAccount throws when the app is not the default
 * dialer must survive as the exact discovery error and drive the approved role
 * banner (with [androidRefusedRead]); a genuine null or an unrelated metadata
 * exception must not be promoted to the role refusal.
 *
 * The real read() injection is exercised by the e2e refusal harness (the mockable
 * android.jar stub cannot supply a populated PhoneAccountHandle on the JVM); this
 * pins the production mapping the e2e observes; a null refusal message stays
 * exactly null (blank, More info absent) with no class-name substitution.
 */
class SimMoreInfoRefusalTest {
    private val refusal = "SecurityException: SIM read refused by TelecomManager"

    private fun banner(inventory: SimInventory, isDefaultDialer: Boolean) = simRoleReadFailure(
        hasLines = inventory.lines.isNotEmpty(),
        androidRefusedRead = inventory.androidRefusedRead,
        isDefaultDialer = isDefaultDialer,
    )

    @Test
    fun securityExceptionResult_mapsToExactRefusalError_notUnavailable() {
        val inventory = inventoryFor(emptyList(), refusal, androidRefusedRead = true, refusalError = refusal)
        assertEquals(refusal, inventory.discoveryError)
        assertEquals(true, inventory.androidRefusedRead)
        assertEquals(
            SimRoleReadFailure.DEFAULT_DIALER_REQUIRED,
            banner(inventory, isDefaultDialer = false),
        )
        assertEquals(
            SimRoleReadFailure.ANDROID_REFUSED,
            banner(inventory, isDefaultDialer = true),
        )
    }

    @Test
    fun mixedHandleUnrelatedAppTextNeverBecomesRefusalError() {
        val inventory = inventoryFor(emptyList(), "Phone account metadata unavailable", androidRefusedRead = true, refusalError = refusal)
        assertEquals(refusal, inventory.discoveryError)
        assertEquals(false, "Phone account metadata unavailable" == inventory.discoveryError)
        assertEquals(true, inventory.androidRefusedRead)
        assertEquals(
            SimRoleReadFailure.DEFAULT_DIALER_REQUIRED,
            banner(inventory, isDefaultDialer = false),
        )
    }

    @Test
    fun securityExceptionNullMessage_exactNullAbsentWhenBlank() {
        val inventory = inventoryFor(emptyList(), null, androidRefusedRead = true, refusalError = null)
        assertEquals(null, inventory.discoveryError)
        assertEquals(true, inventory.androidRefusedRead)
        assertEquals(
            SimRoleReadFailure.DEFAULT_DIALER_REQUIRED,
            banner(inventory, isDefaultDialer = false),
        )
    }

    @Test
    fun genuineNullAccount_isUnavailable_notRoleRefusal() {
        val inventory = inventoryFor(emptyList(), "Phone account metadata unavailable", androidRefusedRead = false)
        assertEquals("Phone account metadata unavailable", inventory.discoveryError)
        assertEquals(false, inventory.androidRefusedRead)
        assertEquals(SimRoleReadFailure.NONE, banner(inventory, isDefaultDialer = false))
    }

    @Test
    fun unrelatedMetadataException_isNotPromotedToRoleRefusal() {
        val inventory = inventoryFor(emptyList(), "metadata glitch", androidRefusedRead = false)
        assertEquals("metadata glitch", inventory.discoveryError)
        assertEquals(false, inventory.androidRefusedRead)
        assertEquals(SimRoleReadFailure.NONE, banner(inventory, isDefaultDialer = false))
    }

    @Test
    fun blankError_isNotMoreInfoAndNotRoleRefusal() {
        val inventory = inventoryFor(emptyList(), "   ", androidRefusedRead = false)
        assertEquals(false, inventory.androidRefusedRead)
        assertEquals(SimRoleReadFailure.NONE, banner(inventory, isDefaultDialer = false))
    }
}