package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Issue #491: relay auth token rides in Contact URI params for relay
 * accounts only; the join with push params must be exact. Pure.
 */
class RelayContactUriParamsTest {

    @Test
    fun tokenAppendsToPushParams() {
        assertEquals(
            "pn-provider=unifiedpush;pn-prid=abc;xev=tok123",
            relayContactUriParams("pn-provider=unifiedpush;pn-prid=abc", "tok123"),
        )
    }

    @Test
    fun tokenStandsAloneWithoutPushParams() {
        assertEquals("xev=tok123", relayContactUriParams("", "tok123"))
    }

    @Test
    fun missingTokenLeavesParamsUnchanged() {
        assertEquals("pn-provider=unifiedpush", relayContactUriParams("pn-provider=unifiedpush", null))
        assertEquals("pn-provider=unifiedpush", relayContactUriParams("pn-provider=unifiedpush", "  "))
        assertEquals("", relayContactUriParams("", null))
    }

    @Test
    fun tokenIsTrimmed() {
        assertEquals("xev=tok123", relayContactUriParams("", " tok123 "))
    }
}
