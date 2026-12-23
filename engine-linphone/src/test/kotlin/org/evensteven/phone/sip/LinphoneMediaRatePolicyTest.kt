package org.evensteven.phone.sip

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression pin for the adaptive-rate audio-stop defect (claude-s20 device
 * evidence, 2026-12-19): Linphone ARC switched G.711 20 ms -> 40 ms packets
 * mid-call; the far end (voip.ms and the lab PBX) goes silent while the app
 * shows a healthy call. The engine setup must keep ARC off (fixed 20 ms
 * packetization, matching baresip's fixed account ptime) while video keeps
 * its separate adaptive jitter compensation.
 */
class LinphoneMediaRatePolicyTest {

    @Test
    fun adaptiveRateControlStaysOff_fixedPacketization() {
        assertFalse(LinphoneMediaRatePolicy.ENABLE_ADAPTIVE_RATE_CONTROL)
    }

    @Test
    fun videoAdaptiveJitterCompensationStaysOn() {
        assertTrue(LinphoneMediaRatePolicy.ENABLE_VIDEO_ADAPTIVE_JITTCOMP)
    }
}
