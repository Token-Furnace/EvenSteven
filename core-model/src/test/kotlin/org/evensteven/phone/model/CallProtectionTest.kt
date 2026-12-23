package org.evensteven.phone.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CallProtectionTest {
    private fun sip(tls: Boolean, media: SipMediaEncryption) = UnifiedCallInfo(
        callId = "c", transportType = CallTransportType.SIP,
        signalingEncrypted = tls, mediaEncryption = media,
    )

    @Test fun onlyTlsWithNegotiatedMediaEncryptionIsProtected() {
        SipMediaEncryption.entries.forEach { media ->
            val expected = if (media == SipMediaEncryption.NONE) {
                CallProtection.CALL_UNENCRYPTED
            } else {
                CallProtection.PROTECTED
            }
            assertEquals(expected, sip(tls = true, media = media).protection)
        }
    }

    @Test fun srtpWithoutTlsIsNotProtected() {
        SipMediaEncryption.entries.forEach { media ->
            assertEquals(CallProtection.SIP_AND_CALL_UNENCRYPTED, sip(tls = false, media = media).protection)
        }
    }

    @Test fun unknownCountsAsUnencrypted() {
        val call = UnifiedCallInfo(callId = "c", transportType = CallTransportType.SIP)
        assertEquals(CallProtection.SIP_AND_CALL_UNENCRYPTED, call.protection)
    }

    @Test fun simCallHasNoBanner() {
        assertNull(UnifiedCallInfo(callId = "c", transportType = CallTransportType.CELLULAR).protection)
    }
}
