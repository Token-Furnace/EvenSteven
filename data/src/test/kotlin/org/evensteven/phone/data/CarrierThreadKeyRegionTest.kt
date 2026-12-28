package org.evensteven.phone.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** #1473 thread-key repair: one region-aware key space for list, send, open, notify and delete. */
class CarrierThreadKeyRegionTest {

    @Test fun usExitCodeTyped011EqualsPlus44SameThread() {
        assertEquals(
            CarrierSmsHistoryMapper.carrierThreadKey(1, "011442079460000", "US"),
            CarrierSmsHistoryMapper.carrierThreadKey(1, "+442079460000", "US"),
        )
        assertEquals(
            CarrierSmsHistoryMapper.carrierThreadKey(1, "+442079460000", "US"),
            CarrierSmsHistoryMapper.carrierThreadKey(1, "020 7946 0000", "GB"),
        )
    }

    @Test fun nationalEqualsInternationalPerCountry() {
        val pairs = mapOf(
            "GB" to ("07400 123456" to "+447400123456"),
            "DE" to ("030 123456" to "+4930123456"),
            "FR" to ("06 12 34 56 78" to "+33612345678"),
            "AU" to ("0412 345 678" to "+61412345678"),
            "NO" to ("41 23 45 67" to "+4741234567"),
            "SG" to ("8123 4567" to "+6581234567"),
        )
        pairs.forEach { (iso, pair) ->
            assertEquals(
                "$iso split thread",
                CarrierSmsHistoryMapper.carrierThreadKey(1, pair.first, iso),
                CarrierSmsHistoryMapper.carrierThreadKey(1, pair.second, iso),
            )
        }
    }

    @Test fun differentCountriesNeverShareThreadKey() {
        assertNotEquals(
            CarrierSmsHistoryMapper.carrierThreadKey(1, "+447400123456", "GB"),
            CarrierSmsHistoryMapper.carrierThreadKey(1, "+3312345678", "FR"),
        )
    }
}
