package org.evensteven.phone.sip

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Refs #866: false "transport known dead" verdict after CPU sleep.
 *
 * Evidence: S20 (battery-exempt, strong Wi-Fi) logged
 * `keepalive: transport known dead; honest state published` 65-75 s after the
 * last successful REGISTER, two of three times 24-41 s after screen-off, and
 * the probe issued in the same tick re-registered successfully 0.6-1.7 s later
 * (Registration Refreshing -> Ok). The verdict was false.
 *
 * Mechanism: the 30 s tick is Handler.postDelayed on the main looper
 * (LinphoneEngine.scheduleKeepaliveTick): uptimeMillis-based, so it does not
 * run while the CPU is in deep sleep. The age clock is
 * SystemClock.elapsedRealtime (LinphoneEngine.keepaliveTick), which DOES count
 * deep sleep. A tick that fires after a sleep sees an age grown by the whole
 * sleep, while no probe could have run in between.
 *
 * Desired property: a dead verdict needs a FAILED probe (RFC 5626 flow
 * failure), never age alone. Age alone may only (re)issue a probe.
 *
 * Standards:
 * - RFC 3261 section 10.2.4: "Each UA is responsible for refreshing the
 *   bindings that it has previously established" and "The UA then issues a
 *   REGISTER request for each of its bindings before the expiration interval
 *   has elapsed". Refresh timing is the UA's job; it is not a dead verdict.
 * - RFC 5626 section 4.4: "Keep-alives are used for refreshing NAT/firewall
 *   bindings and detecting flow failure" and "If a flow with a registration
 *   has failed, the UA follows the procedures in Section 4.2 to form a new
 *   flow to replace the failed one." Flow failure is a detected failure of
 *   the flow (failed keep-alive), not merely elapsed time; section 5 defines
 *   the double-CRLF keep-alive whose pong is that detection.
 *
 * FAILS on current main on purpose: test-first encoding of the measured
 * defect, pending the s20-coord measurement that will confirm the socket
 * never broke. No behavior fix in this commit.
 */
class LinphoneFalseDeadAfterSleepTest {

    private val t0 = 1_000_000L

    @Test
    fun wakeAfterSleepWithNoFailedProbeDoesNotDeclareTransportDead() {
        // Pre-sleep tick at 35 s: probe due, not dead. Its REGISTER may still
        // be in flight when the CPU sleeps.
        val beforeSleep = linphoneKeepaliveTickAction(
            lastSuccessfulTrafficMs = t0,
            nowMs = t0 + 35_000L,
            coreStateIsOk = true,
            deadAlreadyReported = false,
        )
        assertTrue(beforeSleep.probe)
        assertFalse(beforeSleep.reportDead)

        // CPU sleeps 30 s: the Handler cannot run (uptimeMillis stands still),
        // elapsedRealtime advances. The tick fires on wake: age = 65 s.
        // No failure signal exists: the probe never ran, so nothing failed.
        val afterSleep = linphoneKeepaliveTickAction(
            lastSuccessfulTrafficMs = t0,
            nowMs = t0 + 65_000L,
            coreStateIsOk = true,
            deadAlreadyReported = false,
        )
        assertTrue("a stale age must (re)issue a probe", afterSleep.probe)
        assertFalse(
            "no dead verdict without a failed probe: age grew during sleep, which is not proof of a broken flow",
            afterSleep.reportDead,
        )
    }
}
