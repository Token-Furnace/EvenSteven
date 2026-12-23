package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Issue #365: table tests for the AccountStatus detail mapping. Pure function,
 * no liblinphone Core and no Android framework needed.
 */
class RegistrationFailureDetailTest {

    private fun detail(
        code: Int,
        phrase: String,
        message: String = "",
        relayActive: Boolean = false,
        relayRequested: Boolean = false,
        embeddedTailscaleRunning: Boolean = true,
        stickyCode: Int = 0
    ): String = registrationFailureDetail(
        code = code,
        phrase = phrase,
        message = message,
        relayActive = relayActive,
        relayRequested = relayRequested,
        embeddedTailscaleRunning = embeddedTailscaleRunning,
        stickyCode = stickyCode
    )

    @Test
    fun directIo503WhileTailscaleRunsNamesTheRemedy() {
        assertEquals(
            "SIP 503 io error (Enable Route via built-in Tailscale for this account)",
            detail(code = 503, phrase = "io error")
        )
    }

    @Test
    fun relayedAccountKeepsBareDetail() {
        assertEquals(
            "SIP 503 io error",
            detail(code = 503, phrase = "io error", relayActive = true)
        )
    }

    @Test
    fun accountAlreadyAskingForRelayKeepsBareDetail() {
        assertEquals(
            "SIP 503 io error",
            detail(code = 503, phrase = "io error", relayRequested = true)
        )
    }

    @Test
    fun directIo503WithoutRunningNodeKeepsBareDetail() {
        assertEquals(
            "SIP 503 io error",
            detail(code = 503, phrase = "io error", embeddedTailscaleRunning = false)
        )
    }

    @Test
    fun authFailureIsNotBlamedOnTailscale() {
        assertEquals(
            "SIP 401 Unauthorized",
            detail(code = 401, phrase = "Unauthorized")
        )
    }

    @Test
    fun timeoutIsRecoverableButNotATailscaleHint() {
        // 408 is retried by the engine, but the issue #365 remedy is only for io/503.
        assertEquals(
            "SIP 408 Request Timeout",
            detail(code = 408, phrase = "Request Timeout")
        )
    }

    @Test
    fun ioErrorTextWithoutCodeStillNamesTheRemedy() {
        assertEquals(
            "io error (Enable Route via built-in Tailscale for this account)",
            detail(code = 0, phrase = "", message = "io error")
        )
    }

    @Test
    fun blankPhraseFallsBackToMessageThenGenericText() {
        assertEquals("timeout", detail(code = 0, phrase = "", message = "timeout"))
        assertEquals(
            "Registration failed",
            detail(code = 0, phrase = "", message = "", embeddedTailscaleRunning = false)
        )
    }

    @Test
    fun stickyCodeSurfacesWhenRefreshCarriesNoSipCode() {
        // Issue #492 follow-up: a Refreshing callback with no errorInfo must
        // not hide the earlier SIP failure behind generic text.
        assertEquals(
            "SIP 503 (Enable Route via built-in Tailscale for this account)",
            detail(code = 0, phrase = "", message = "", stickyCode = 503)
        )
        assertEquals(
            "SIP 503",
            detail(
                code = 0,
                phrase = "",
                message = "",
                stickyCode = 503,
                embeddedTailscaleRunning = false
            )
        )
        // No sticky failure: the generic fallback is unchanged.
        assertEquals(
            "Registration failed",
            detail(code = 0, phrase = "", message = "", embeddedTailscaleRunning = false)
        )
    }
}
