package org.evensteven.phone.screening

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the coordinator-outcome -> CallResponse flag table and its fail-open
 * default. Pure JVM: no Android type is involved.
 */
class ScreeningCallResponseTest {

    private fun map(outcome: ScreeningOutcome?): ScreeningCallResponse =
        ScreeningCallResponseMapper.map(outcome)

    // ---- exact flag table per coordinator outcome ----

    @Test
    fun allow_respondsWithNoFlags() {
        val response = map(ScreeningOutcome.Allow)
        assertEquals(ScreeningCallResponse.ALLOW, response)
        assertTrue(response.respond)
        assertFalse(response.disallowCall)
        assertFalse(response.rejectCall)
        assertFalse(response.silenceCall)
        assertFalse(response.skipCallLog)
        assertFalse(response.skipNotification)
    }

    @Test
    fun reject_blocksSilentlyButKeepsLog() {
        // Steve's S25 rule: complete silence AND a visible history entry.
        val response = map(ScreeningOutcome.Reject(RejectReason.EXPLICIT_DENY))
        assertEquals(ScreeningCallResponse.REJECT, response)
        assertTrue(response.respond)
        assertTrue(response.disallowCall)
        assertTrue(response.rejectCall)
        assertTrue(response.silenceCall)
        assertFalse(response.skipCallLog)
        assertTrue(response.skipNotification)
    }

    @Test
    fun silentReject_blocksSilentlyButKeepsLog() {
        val response = map(ScreeningOutcome.SilentReject(RejectReason.UNKNOWN))
        assertEquals(ScreeningCallResponse.SILENT_REJECT, response)
        assertTrue(response.respond)
        assertTrue(response.disallowCall)
        assertTrue(response.rejectCall)
        assertTrue(response.silenceCall)
        assertFalse(response.skipCallLog)
        assertTrue(response.skipNotification)
    }

    @Test
    fun everyBlockingResponseIsSilentAndLogged() {
        // P0 regression pin (#36): EVERY blocking outcome — explicit deny,
        // foreign prefix, contacts-only, withheld — must be silent, must
        // suppress notifications, and must NEVER skip the call log.
        val blocking = listOf(
            ScreeningCallResponse.REJECT,
            ScreeningCallResponse.SILENT_REJECT,
        )
        for (response in blocking) {
            assertTrue("action=$response", response.respond)
            assertTrue("action=$response", response.disallowCall)
            assertTrue("action=$response", response.rejectCall)
            assertTrue("action=$response", response.silenceCall)
            assertFalse("action=$response", response.skipCallLog)
            assertTrue("action=$response", response.skipNotification)
        }
        for (reason in RejectReason.entries) {
            for (response in listOf(
                map(ScreeningOutcome.Reject(reason)),
                map(ScreeningOutcome.SilentReject(reason)),
            )) {
                assertTrue("reason=$reason", response.silenceCall)
                assertFalse("reason=$reason", response.skipCallLog)
                assertTrue("reason=$reason", response.skipNotification)
            }
        }
    }

    @Test
    fun noOutcomeEverSkipsCallLog() {
        for (action in ScreeningCallResponse.entries) {
            assertFalse("action=$action", action.skipCallLog)
        }
        val outcomes = listOf<ScreeningOutcome?>(
            null,
            ScreeningOutcome.Allow,
            ScreeningOutcome.NoResponse,
            ScreeningOutcome.Reject(RejectReason.EXPLICIT_DENY),
            ScreeningOutcome.Reject(RejectReason.FOREIGN),
            ScreeningOutcome.Reject(RejectReason.UNKNOWN),
            ScreeningOutcome.Reject(RejectReason.WITHHELD),
        )
        for (outcome in outcomes) {
            assertFalse("outcome=$outcome", map(outcome).skipCallLog)
        }
    }

    @Test
    fun noResponse_sendsNothing() {
        val response = map(ScreeningOutcome.NoResponse)
        assertEquals(ScreeningCallResponse.NO_RESPONSE, response)
        assertFalse(response.respond)
        assertFalse(response.disallowCall)
        assertFalse(response.rejectCall)
        assertFalse(response.silenceCall)
        assertFalse(response.skipCallLog)
        assertFalse(response.skipNotification)
    }

    // ---- fail open ----

    @Test
    fun nullDecision_failsOpenToAllow() {
        assertEquals(ScreeningCallResponse.ALLOW, map(null))
    }

    @Test
    fun nullDecision_neverBlocksSilencesOrSkips() {
        val response = map(null)
        assertTrue(response.respond)
        assertFalse(response.disallowCall)
        assertFalse(response.rejectCall)
        assertFalse(response.silenceCall)
        assertFalse(response.skipCallLog)
        assertFalse(response.skipNotification)
    }

    // ---- the reject reason never changes the flags ----

    @Test
    fun everyRejectReason_mapsToTheSameRejectFlags() {
        for (reason in RejectReason.entries) {
            assertEquals(
                "reason=$reason",
                ScreeningCallResponse.REJECT,
                map(ScreeningOutcome.Reject(reason)),
            )
        }
    }

    @Test
    fun everySilentRejectReason_mapsToTheSameSilentRejectFlags() {
        for (reason in RejectReason.entries) {
            assertEquals(
                "reason=$reason",
                ScreeningCallResponse.SILENT_REJECT,
                map(ScreeningOutcome.SilentReject(reason)),
            )
        }
    }

    // ---- whole-table invariants ----

    @Test
    fun everyDecisionVariantIsPinned() {
        assertEquals(
            listOf(
                ScreeningCallResponse.ALLOW,
                ScreeningCallResponse.REJECT,
                ScreeningCallResponse.SILENT_REJECT,
                ScreeningCallResponse.NO_RESPONSE,
            ),
            listOf(
                map(ScreeningOutcome.Allow),
                map(ScreeningOutcome.Reject(RejectReason.FOREIGN)),
                map(ScreeningOutcome.SilentReject(RejectReason.WITHHELD)),
                map(ScreeningOutcome.NoResponse),
            ),
        )
    }

    @Test
    fun noResponseIsTheOnlyNonRespondingAction() {
        for (action in ScreeningCallResponse.entries) {
            assertEquals(
                "action=$action",
                action != ScreeningCallResponse.NO_RESPONSE,
                action.respond,
            )
        }
    }

    @Test
    fun blockingFlagsAreConsistent() {
        for (action in ScreeningCallResponse.entries) {
            if (action.rejectCall) assertTrue("action=$action", action.disallowCall)
            // SILENCE is the one answer that keeps the call and mutes the ringer.
            if (action.silenceCall && action != ScreeningCallResponse.SILENCE) {
                assertTrue("action=$action", action.rejectCall)
            }
            if (action.skipCallLog) assertTrue("action=$action", action.rejectCall)
            if (action.skipNotification) assertTrue("action=$action", action.rejectCall)
        }
    }

    @Test
    fun allowIsTheOnlyRespondingActionWithoutFlags() {
        for (action in ScreeningCallResponse.entries) {
            if (!action.respond) continue
            val anyFlag = action.disallowCall || action.rejectCall || action.silenceCall ||
                action.skipCallLog || action.skipNotification
            assertEquals(
                "action=$action",
                action == ScreeningCallResponse.ALLOW,
                !anyFlag,
            )
        }
    }
}
