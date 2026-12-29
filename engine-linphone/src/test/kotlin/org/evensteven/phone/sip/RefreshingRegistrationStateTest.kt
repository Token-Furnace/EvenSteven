package org.evensteven.phone.sip

import org.evensteven.phone.model.RegistrationState
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Issue #492: `Refreshing` must never flip an unregistered or failed
 * account online. Pure function, no liblinphone Core needed.
 */
class RefreshingRegistrationStateTest {

    @Test
    fun failedRefreshStaysErrorEvenIfPreviouslyRegistered() {
        // Progress -> Failed(503) -> Refreshing(503): stays non-REGISTERED.
        assertEquals(
            RegistrationState.ERROR,
            refreshingRegistrationState(code = 503, previouslyRegistered = true),
        )
        assertEquals(
            RegistrationState.ERROR,
            refreshingRegistrationState(code = 503, previouslyRegistered = false),
        )
        assertEquals(
            RegistrationState.ERROR,
            refreshingRegistrationState(code = 404, previouslyRegistered = true),
        )
    }

    @Test
    fun cleanRefreshKeepsPreviouslyRegisteredOnline() {
        assertEquals(
            RegistrationState.REGISTERED,
            refreshingRegistrationState(code = 0, previouslyRegistered = true),
        )
    }

    @Test
    fun firstRefreshWithoutErrorIsStillRegistering() {
        assertEquals(
            RegistrationState.REGISTERING,
            refreshingRegistrationState(code = 0, previouslyRegistered = false),
        )
        assertEquals(
            RegistrationState.REGISTERING,
            refreshingRegistrationState(code = 100, previouslyRegistered = false),
        )
    }

    @Test
    fun nonErrorCodesBelow400StayOutOfError() {
        assertEquals(
            RegistrationState.REGISTERED,
            refreshingRegistrationState(code = 180, previouslyRegistered = true),
        )
        assertEquals(
            RegistrationState.ERROR,
            refreshingRegistrationState(code = 400, previouslyRegistered = true),
        )
    }

    @Test
    fun failedRegistrationBlocksRefreshEvenWhenRefreshCarriesNoError() {
        // Progress -> Failed(503) -> Refreshing with cleared errorInfo:
        // the sticky last error keeps the account offline.
        var evidence = RegistrationEvidence()
        evidence = evidence.after("Progress", 0)
        evidence = evidence.after("Failed", 503)
        assertEquals(RegistrationState.ERROR, refreshingRegistrationState(0, evidence.registered, evidence.lastErrorCode))

        // A real success is the only thing that clears the gate.
        evidence = evidence.after("Ok", 0)
        assertEquals(RegistrationState.REGISTERED, refreshingRegistrationState(0, evidence.registered, evidence.lastErrorCode))
    }

    @Test
    fun failedRefreshItselfSticksUntilSuccess() {
        var evidence = RegistrationEvidence().after("Ok", 0)
        evidence = evidence.after("Refreshing", 503)
        assertEquals(RegistrationState.ERROR, refreshingRegistrationState(0, evidence.registered, evidence.lastErrorCode))
        evidence = evidence.after("Ok", 0)
        assertEquals(RegistrationState.REGISTERED, refreshingRegistrationState(0, evidence.registered, evidence.lastErrorCode))
    }

    @Test
    fun progressDoesNotClearFailureGate() {
        val failed = RegistrationEvidence(registered = true).after("Failed", 503)
        assertEquals(failed, failed.after("Progress", 0))
        assertEquals(RegistrationState.ERROR, refreshingRegistrationState(503, failed.registered, failed.lastErrorCode))
    }

    @Test
    fun neverRegisteredRefreshStaysOffline() {
        val evidence = RegistrationEvidence().after("Refreshing", 503)
        assertEquals(RegistrationState.ERROR, refreshingRegistrationState(503, evidence.registered, evidence.lastErrorCode))
        assertEquals(RegistrationState.REGISTERING, refreshingRegistrationState(0, false, 0))
    }

    @Test
    fun teardownDropsHistoricalSuccess() {
        val evidence = RegistrationEvidence(registered = true, lastErrorCode = 503).after("Cleared", 0)
        assertEquals(RegistrationEvidence(), evidence)
        assertEquals(RegistrationState.REGISTERING, refreshingRegistrationState(0, evidence.registered, evidence.lastErrorCode))
    }

    @Test
    fun transportFailureWithoutSipCodeBlocksRefresh() {
        // Ok -> Failed(0) -> Refreshing(0): a dead uplink or captive portal
        // reports Failed with no SIP code. The sticky flag must keep the
        // account offline instead of re-affirming REGISTERED.
        var evidence = RegistrationEvidence().after("Ok", 0)
        evidence = evidence.after("Failed", 0)
        assertEquals(true, evidence.failedSinceOk)
        assertEquals(0, evidence.lastErrorCode)
        assertEquals(
            RegistrationState.ERROR,
            refreshingRegistrationState(0, evidence.registered, evidence.lastErrorCode, evidence.failedSinceOk),
        )
    }

    @Test
    fun successAfterTransportFailureReopensRefresh() {
        var evidence = RegistrationEvidence().after("Ok", 0).after("Failed", 0)
        evidence = evidence.after("Ok", 0)
        assertEquals(false, evidence.failedSinceOk)
        assertEquals(
            RegistrationState.REGISTERED,
            refreshingRegistrationState(0, evidence.registered, evidence.lastErrorCode, evidence.failedSinceOk),
        )
    }

    @Test
    fun registeredStaysOfflineThroughStickySipFailure() {
        // Rechecker gap: registered=true must not survive Failed(503) -> Refreshing(0).
        val evidence = RegistrationEvidence().after("Ok", 0).after("Failed", 503)
        assertEquals(true, evidence.registered)
        assertEquals(
            RegistrationState.ERROR,
            refreshingRegistrationState(0, evidence.registered, evidence.lastErrorCode, evidence.failedSinceOk),
        )
    }

    @Test
    fun progressKeepsTransportFailureGate() {
        val failed = RegistrationEvidence().after("Ok", 0).after("Failed", 0)
        val progressed = failed.after("Progress", 0)
        assertEquals(failed, progressed)
        assertEquals(
            RegistrationState.ERROR,
            refreshingRegistrationState(0, progressed.registered, progressed.lastErrorCode, progressed.failedSinceOk),
        )
    }

    @Test
    fun teardownClearsTransportFailureGate() {
        val evidence = RegistrationEvidence().after("Ok", 0).after("Failed", 0).after("Cleared", 0)
        assertEquals(RegistrationEvidence(), evidence)
        assertEquals(
            RegistrationState.REGISTERING,
            refreshingRegistrationState(0, evidence.registered, evidence.lastErrorCode, evidence.failedSinceOk),
        )
    }

    @Test
    fun stickyFailureKeepsItsPhraseUntilOk() {
        val failed = RegistrationEvidence().after("Failed", 403, "Credentials refused")
        val withoutCode = failed.after("Failed", 0, "")
        assertEquals(403, withoutCode.lastErrorCode)
        assertEquals("Credentials refused", withoutCode.lastErrorPhrase)
        assertEquals(
            Triple(403, "Credentials refused", false),
            linphoneSignInFieldsOf(0, "", withoutCode.lastErrorCode, withoutCode.lastErrorPhrase),
        )

        val cleared = withoutCode.after("Ok", 0)
        assertEquals(0, cleared.lastErrorCode)
        assertEquals("", cleared.lastErrorPhrase)
        assertEquals(
            Triple(null, null, false),
            linphoneSignInFieldsOf(0, "", cleared.lastErrorCode, cleared.lastErrorPhrase),
        )
    }

    @Test
    fun newFailureCodeReplacesStickyPhraseAndAccountsStayIndependent() {
        val accountA = RegistrationEvidence().after("Failed", 403, "Account A refused")
        val accountB = RegistrationEvidence().after("Failed", 401, "Account B needs login")
        val accountAWithoutCode = accountA.after("Failed", 0)

        assertEquals("Account A refused", accountAWithoutCode.lastErrorPhrase)
        assertEquals(
            Triple(401, "Account B needs login", true),
            linphoneSignInFieldsOf(0, "", accountB.lastErrorCode, accountB.lastErrorPhrase),
        )
        assertEquals(
            Triple(486, "Busy Here", false),
            linphoneSignInFieldsOf(486, "Busy Here", accountA.lastErrorCode, accountA.lastErrorPhrase),
        )
        val replaced = accountA.after("Failed", 403, "New refusal")
        assertEquals("New refusal", replaced.lastErrorPhrase)
    }
}
