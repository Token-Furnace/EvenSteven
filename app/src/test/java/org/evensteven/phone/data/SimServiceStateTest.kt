package org.evensteven.phone.data

import android.telephony.ServiceState
import java.io.File
import org.evensteven.phone.model.SimServiceState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #750: service state is read per SIM and a refused read greys nothing. */
class SimServiceStateTest {

    @Test
    fun eachSimGetsItsOwnState() {
        val states = mapOf(1 to ServiceState.STATE_OUT_OF_SERVICE, 2 to ServiceState.STATE_IN_SERVICE)
        assertEquals(SimServiceState.OUT_OF_SERVICE, simServiceState(false, 1) { states[it] })
        assertEquals(SimServiceState.IN_SERVICE, simServiceState(false, 2) { states[it] })
    }

    @Test
    fun refusedOrEmptyRead_isUnknown() {
        assertEquals(
            SimServiceState.UNKNOWN,
            simServiceState(false, 1) { throw SecurityException("no location permission") }
        )
        assertEquals(SimServiceState.UNKNOWN, simServiceState(false, 1) { null })
    }

    @Test
    fun airplaneModeWinsWithoutARead() {
        assertEquals(SimServiceState.AIRPLANE_MODE, simServiceState(true, 1) { error("not read") })
    }

    @Test
    fun telephonyReadGoesThroughThePerSubscriptionManager() {
        // TelephonyManager cannot be faked on the JVM: pin the one Android line.
        val source = listOf("", "app/")
            .map { File(it + "src/main/java/org/evensteven/phone/data/SimDiscovery.kt") }
            .first { it.exists() }.readText()
        assertTrue(source.contains("phone.createForSubscriptionId(id)"))
        assertFalse(source.contains("phone.getServiceState("))
    }
}
