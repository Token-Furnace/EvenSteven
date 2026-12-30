package org.evensteven.phone.sip

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HiddenCallerAddressTest {
    @Test
    fun `only the anonymous host counts as hidden`() {
        for (host in listOf("anonymous.invalid", "Anonymous.INVALID", "anonymous.invalid.")) {
            assertTrue(host, HiddenCallerAddress.isAnonymousHost(host))
        }
        for (host in listOf(null, "", "example.com", "anonymous", "invalid", "anonymous.invalid.example.com", "x.anonymous.invalid")) {
            assertFalse("$host", HiddenCallerAddress.isAnonymousHost(host))
        }
    }
}
