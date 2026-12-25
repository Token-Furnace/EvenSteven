package org.evensteven.phone.service

import android.telephony.TelephonyManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConnectionTypeNowTest {
    @Test
    fun knownTypesHaveAName_unknownIsLeftOut() {
        assertEquals("5G", mobileNetworkTypeName(TelephonyManager.NETWORK_TYPE_NR))
        assertEquals("LTE", mobileNetworkTypeName(TelephonyManager.NETWORK_TYPE_LTE))
        assertEquals("Wi-Fi", mobileNetworkTypeName(TelephonyManager.NETWORK_TYPE_IWLAN))
        assertEquals("3G", mobileNetworkTypeName(TelephonyManager.NETWORK_TYPE_HSPAP))
        assertEquals("2G", mobileNetworkTypeName(TelephonyManager.NETWORK_TYPE_EDGE))
        assertNull(mobileNetworkTypeName(TelephonyManager.NETWORK_TYPE_UNKNOWN))
    }
}
