package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #755: table pins for [linphoneKeepaliveTickAction], the pure
 * per-account keepalive-tick verdict on top of [TransportLivenessPolicy]
 * (same pure-seam shape as [refreshingRegistrationState] pins).
 */
class LinphoneKeepaliveTickTest {

    private val t0 = 1_000_000L

    @Test
    fun neverEstablishedAccountIsNeverProbed() {
        // Zero/negative last-traffic: the initial registration and its
        // Failed-driven recovery own the account; the tick stays out.
        val action = linphoneKeepaliveTickAction(
            lastSuccessfulTrafficMs = 0L,
            nowMs = t0 + 10 * 60 * 1000L,
            coreStateIsOk = true,
            deadAlreadyReported = false,
        )
        assertFalse(action.probe)
        assertFalse(action.reportDead)
        val negative = linphoneKeepaliveTickAction(
            lastSuccessfulTrafficMs = -5L,
            nowMs = t0,
            coreStateIsOk = false,
            deadAlreadyReported = false,
        )
        assertFalse(negative.probe)
        assertFalse(negative.reportDead)
    }

    @Test
    fun freshTrafficNeitherProbesNorReports() {
        val action = linphoneKeepaliveTickAction(
            lastSuccessfulTrafficMs = t0,
            nowMs = t0 + 29_999L,
            coreStateIsOk = true,
            deadAlreadyReported = false,
        )
        assertFalse(action.probe)
        assertFalse(action.reportDead)
    }

    @Test
    fun probeAtIntervalBoundary() {
        val due = linphoneKeepaliveTickAction(
            lastSuccessfulTrafficMs = t0,
            nowMs = t0 + 30_000L,
            coreStateIsOk = true,
            deadAlreadyReported = false,
        )
        assertTrue("probe due exactly at the interval boundary", due.probe)
        assertFalse("not dead yet at one missed window", due.reportDead)
    }

    @Test
    fun staleTransportOnlyProbesWithoutFailureEvidence() {
        // #866: age alone is not proof of a broken flow (S20 false verdict
        // after CPU sleep: elapsed age 65-75 s, socket never broke).
        val stale = linphoneKeepaliveTickAction(
            lastSuccessfulTrafficMs = t0,
            nowMs = t0 + 60_000L,
            coreStateIsOk = true,
            deadAlreadyReported = false,
        )
        assertTrue("stale age must (re)issue a probe", stale.probe)
        assertFalse("no dead verdict from age alone", stale.reportDead)

        // Core already left Ok (Failed callback owned the transition):
        // the existing path publishes the failure; no duplicate.
        val coreFailed = linphoneKeepaliveTickAction(
            lastSuccessfulTrafficMs = t0,
            nowMs = t0 + 60_000L,
            nowUptimeMs = 100_000L,
            coreStateIsOk = false,
            deadAlreadyReported = false,
            probeInFlightUptimeMs = 50_000L,
        )
        assertTrue(coreFailed.probe)
        assertFalse(coreFailed.reportDead)
    }

    @Test
    fun deadEpisodeReportsOnceUntilFreshEvidence() {
        val again = linphoneKeepaliveTickAction(
            lastSuccessfulTrafficMs = t0,
            nowMs = t0 + 120_000L,
            coreStateIsOk = true,
            deadAlreadyReported = true,
        )
        assertTrue("keep probing within the episode", again.probe)
        assertFalse("no duplicate honest-state publish", again.reportDead)
    }

    @Test
    fun recoveryPendingSuppressesTheProbeButNotTheDeadVerdict() {
        // One retry owner: while a recovery rung is queued it sends the
        // REGISTER, so the tick must not double it...
        val pending = linphoneKeepaliveTickAction(
            lastSuccessfulTrafficMs = t0,
            nowMs = t0 + 60_000L,
            nowUptimeMs = 100_000L,
            coreStateIsOk = true,
            deadAlreadyReported = false,
            recoveryPending = true,
            probeInFlightUptimeMs = 50_000L, // unanswered probe: explicit failure
        )
        assertFalse("no second REGISTER while recovery is queued", pending.probe)
        // ...but the honest dead-transport publish still happens.
        assertTrue(pending.reportDead)

        // Once the rung fired (nothing queued), the tick probes again.
        val fired = linphoneKeepaliveTickAction(
            lastSuccessfulTrafficMs = t0,
            nowMs = t0 + 60_000L,
            nowUptimeMs = 100_000L,
            coreStateIsOk = true,
            deadAlreadyReported = true,
            recoveryPending = false,
            probeInFlightUptimeMs = 50_000L,
        )
        assertTrue(fired.probe)
        assertFalse("episode already reported", fired.reportDead)
    }

    @Test
    fun intervalAndDeadAfterAreUnderExpiry() {
        assertTrue(
            TransportLivenessPolicy.KEEPALIVE_INTERVAL_MS < TransportLivenessPolicy.REGISTRATION_EXPIRY_MS,
        )
        assertTrue(
            TransportLivenessPolicy.DEAD_AFTER_MS < TransportLivenessPolicy.REGISTRATION_EXPIRY_MS,
        )
    }

    // Issue #755 acceptance 2: an explicit transport failure (failed write /
    // transaction without a SIP answer, sticky until Ok) forces the dead
    // verdict at any traffic recency — never Online OK for a transport known
    // dead. RED on base: the failure input does not exist there.
    @Test
    fun explicitTransportFailureReportsDeadAtFreshRecency() {
        val fresh = linphoneKeepaliveTickAction(
            lastSuccessfulTrafficMs = t0,
            nowMs = t0 + 1_000L, // fresh: no stale window, no probe due
            coreStateIsOk = true,
            deadAlreadyReported = false,
            failure = TransportLivenessPolicy.TransportFailure.KEEPALIVE_FAILURE,
        )
        assertFalse("fresh traffic must not probe", fresh.probe)
        assertTrue("explicit failure forces the dead verdict at any recency", fresh.reportDead)
    }

    @Test
    fun explicitFailureStaysSuppressedOnceReportedUntilSuccess() {
        val reported = linphoneKeepaliveTickAction(
            lastSuccessfulTrafficMs = t0,
            nowMs = t0 + 1_000L,
            coreStateIsOk = true,
            deadAlreadyReported = true,
            failure = TransportLivenessPolicy.TransportFailure.REGISTER_TIMEOUT,
        )
        assertFalse(reported.probe)
        assertFalse("no duplicate honest-state publish", reported.reportDead)
    }

    @Test
    fun explicitFailureNeverReportsWhenCoreAlreadyFailed() {
        val coreFailed = linphoneKeepaliveTickAction(
            lastSuccessfulTrafficMs = t0,
            nowMs = t0 + 1_000L,
            coreStateIsOk = false,
            deadAlreadyReported = false,
            failure = TransportLivenessPolicy.TransportFailure.SOCKET_ERROR,
        )
        assertFalse(coreFailed.probe)
        assertFalse("Failed callback owns the transition; no duplicate", coreFailed.reportDead)
    }

    @Test
    fun noFailureWithFreshTrafficStaysOnline() {
        val healthy = linphoneKeepaliveTickAction(
            lastSuccessfulTrafficMs = t0,
            nowMs = t0 + 1_000L,
            coreStateIsOk = true,
            deadAlreadyReported = false,
        )
        assertFalse(healthy.probe)
        assertFalse("healthy fresh traffic must never report dead", healthy.reportDead)
    }
}
