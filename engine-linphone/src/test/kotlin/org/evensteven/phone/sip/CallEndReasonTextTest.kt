package org.evensteven.phone.sip

import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Issue #532: table tests for the terminal reason text built from
 * liblinphone's final response pieces. Pure function, no Core needed.
 */
class CallEndReasonTextTest {

    @Test
    fun finalResponseKeepsCodeAndPhrase() {
        assertEquals(
            "SIP 488 Not Acceptable Here",
            callEndReasonText(488, "Not Acceptable Here", "Call ended")
        )
        assertEquals("SIP 486 Busy Here", callEndReasonText(486, "Busy Here", "Call ended"))
    }

    @Test
    fun missingTextFallsBackHonestly() {
        assertEquals("SIP 503 io error", callEndReasonText(503, "", "io error"))
        assertEquals("Call ended normally", callEndReasonText(0, "", "Call ended normally"))
        assertEquals("SIP 488", callEndReasonText(488, "", ""))
        assertEquals("", callEndReasonText(0, "", ""))
    }

    // #750 Part B, RFC 3264 section 6: a refused stream is answered with port 0.
    @Test
    fun answerWithoutVideoAndNoErrorIsAPortZeroRefusal() {
        assertEquals(VIDEO_ANSWER_PORT_ZERO_REASON, videoUpgradeFailureReason(0, false, "x"))
        assertEquals(VIDEO_ANSWER_PORT_ZERO_REASON, videoUpgradeFailureReason(200, false, "x"))
        assertEquals("x", videoUpgradeFailureReason(408, false, "x"))
        assertEquals("x", videoUpgradeFailureReason(0, null, "x"))
        assertEquals("x", videoUpgradeFailureReason(0, true, "x"))
    }

    // The Video switch is not a registration field, so syncAccounts must refresh it
    // on the unchanged-account path (source pin: no liblinphone Core on the JVM).
    @Test
    fun unchangedRegistrationStillRefreshesTheStoredAccount() {
        val source = java.io.File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt").readText()
        val unchanged = source.substringAfter("registrationFields[acc.id] == verdict.registrationFields")
            .substringBefore("removeAccount(acc.id)")
        assertTrue(unchanged.contains("accountMeta[acc.id] = verdict.effectiveAccount"))
    }
}
