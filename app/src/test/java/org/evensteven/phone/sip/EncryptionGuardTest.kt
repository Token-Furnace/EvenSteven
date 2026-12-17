package org.evensteven.phone.sip

import org.evensteven.phone.model.SipMediaEncryption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Issue #50 F1: the shared per-call encryption guard.
 *
 * Exact-mode semantics (the baresip precedent): a mandatory pin forwards only
 * the exact negotiated mode; encrypted-but-different is still a termination,
 * and a mandatory flag on NONE mode requires nothing (never an inverted
 * pin of NONE that would demand clear media).
 */
class EncryptionGuardTest {

    private fun required(mode: SipMediaEncryption, mandatory: Boolean) =
        EncryptionGuard.requiredEncryption(mode, mandatory)

    private fun decide(
        mode: SipMediaEncryption,
        mandatory: Boolean,
        negotiated: SipMediaEncryption,
    ) = EncryptionGuard.decide(required(mode, mandatory), negotiated)

    // ------------------------------------------------ requiredEncryption table

    @Test
    fun requiredEncryptionTruthTable() {
        assertNull(required(SipMediaEncryption.NONE, mandatory = true))
        assertNull(required(SipMediaEncryption.NONE, mandatory = false))
        assertEquals(SipMediaEncryption.SRTP, required(SipMediaEncryption.SRTP, mandatory = true))
        assertNull(required(SipMediaEncryption.SRTP, mandatory = false))
        assertEquals(SipMediaEncryption.DTLS, required(SipMediaEncryption.DTLS, mandatory = true))
        assertNull(required(SipMediaEncryption.DTLS, mandatory = false))
        assertEquals(SipMediaEncryption.ZRTP, required(SipMediaEncryption.ZRTP, mandatory = true))
        assertNull(required(SipMediaEncryption.ZRTP, mandatory = false))
    }

    @Test
    fun requiredEncryptionNeverReturnsNone() {
        for (mode in SipMediaEncryption.entries) {
            for (mandatory in listOf(true, false)) {
                assertNull(
                    "mode=$mode mandatory=$mandatory must not pin NONE",
                    required(mode, mandatory)?.takeIf { it == SipMediaEncryption.NONE },
                )
            }
        }
    }

    // ------------------------------------------------------------ mandatory SRTP

    @Test
    fun mandatorySrtpForwardsSrtp() {
        assertEquals(
            EncryptionGuard.Decision.Forward,
            decide(SipMediaEncryption.SRTP, mandatory = true, SipMediaEncryption.SRTP),
        )
    }

    @Test
    fun mandatorySrtpTerminatesNone() {
        assertEquals(
            EncryptionGuard.Decision.Terminate,
            decide(SipMediaEncryption.SRTP, mandatory = true, SipMediaEncryption.NONE),
        )
    }

    @Test
    fun mandatorySrtpTerminatesDtlsExactMode() {
        assertEquals(
            EncryptionGuard.Decision.Terminate,
            decide(SipMediaEncryption.SRTP, mandatory = true, SipMediaEncryption.DTLS),
        )
    }

    @Test
    fun mandatorySrtpTerminatesZrtpExactMode() {
        assertEquals(
            EncryptionGuard.Decision.Terminate,
            decide(SipMediaEncryption.SRTP, mandatory = true, SipMediaEncryption.ZRTP),
        )
    }

    // ------------------------------------------------------------ mandatory DTLS

    @Test
    fun mandatoryDtlsForwardsDtls() {
        assertEquals(
            EncryptionGuard.Decision.Forward,
            decide(SipMediaEncryption.DTLS, mandatory = true, SipMediaEncryption.DTLS),
        )
    }

    @Test
    fun mandatoryDtlsTerminatesSrtpExactMode() {
        assertEquals(
            EncryptionGuard.Decision.Terminate,
            decide(SipMediaEncryption.DTLS, mandatory = true, SipMediaEncryption.SRTP),
        )
    }

    @Test
    fun mandatoryDtlsTerminatesNone() {
        assertEquals(
            EncryptionGuard.Decision.Terminate,
            decide(SipMediaEncryption.DTLS, mandatory = true, SipMediaEncryption.NONE),
        )
    }

    // ------------------------------------------------------------ mandatory ZRTP

    @Test
    fun mandatoryZrtpForwardsOnlyZrtp() {
        assertEquals(
            EncryptionGuard.Decision.Forward,
            decide(SipMediaEncryption.ZRTP, mandatory = true, SipMediaEncryption.ZRTP),
        )
        assertEquals(
            EncryptionGuard.Decision.Terminate,
            decide(SipMediaEncryption.ZRTP, mandatory = true, SipMediaEncryption.SRTP),
        )
        assertEquals(
            EncryptionGuard.Decision.Terminate,
            decide(SipMediaEncryption.ZRTP, mandatory = true, SipMediaEncryption.NONE),
        )
    }

    // --------------------------------------------------------------- optional

    @Test
    fun optionalSrtpForwardsAnyNegotiatedMode() {
        for (negotiated in SipMediaEncryption.entries) {
            assertEquals(
                "negotiated=$negotiated",
                EncryptionGuard.Decision.Forward,
                decide(SipMediaEncryption.SRTP, mandatory = false, negotiated),
            )
        }
    }

    @Test
    fun optionalNoneForwardsAnyNegotiatedMode() {
        for (negotiated in SipMediaEncryption.entries) {
            assertEquals(
                "negotiated=$negotiated",
                EncryptionGuard.Decision.Forward,
                decide(SipMediaEncryption.NONE, mandatory = false, negotiated),
            )
        }
    }

    // ------------------------------------------- NONE-mode mandatory edge (D6)

    @Test
    fun noneModeMandatoryRequiresNothingAndForwardsAlways() {
        assertNull(required(SipMediaEncryption.NONE, mandatory = true))
        for (negotiated in SipMediaEncryption.entries) {
            assertEquals(
                "negotiated=$negotiated",
                EncryptionGuard.Decision.Forward,
                decide(SipMediaEncryption.NONE, mandatory = true, negotiated),
            )
        }
    }

    // ------------------------------------------------------------- decide(null)

    @Test
    fun nullRequiredForwardsEveryNegotiatedMode() {
        for (negotiated in SipMediaEncryption.entries) {
            assertEquals(
                "negotiated=$negotiated",
                EncryptionGuard.Decision.Forward,
                EncryptionGuard.decide(null, negotiated),
            )
        }
    }
}
