package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * #1282 (3) MID-CALL watchdog honesty — 18 s ordering check-only.
 *
 * The S25 trace flagged the 18 s mark (DEFAULT_CONFIRM_LOSS_AFTER_MS) as the
 * exact start of phone->PBX packet bursts "from 18 s after sound is back":
 * the watchdog clocks restart at resume, so a re-silence after recovery must
 * re-enter MEDIA_INTERRUPTED from the resume moment and confirm only 18 s
 * later — never on a global clock. This file pins that ordering honesty at the
 * pure seam (check-only: no production change; the S25 bursts were recounted
 * as a PBX counting artifact, PR #1282 comment 8078110825).
 */
class MediaHealth18sOrderingCheckOnlyTest {

    private fun monitor() = MediaHealthMonitor(
        interruptAfterMs = 12_000L,
        confirmLossAfterMs = 18_000L,
        startGraceMs = 5_000L,
    )

    private fun sample(packets: Long = 0L, rtcp: Boolean = false) = MediaActivitySample(
        rxPackets = packets,
        rxBytes = packets * 20L,
        rtcpActive = rtcp,
    )

    @Test
    fun confirmOnlyAt18sAbsenceAfterInterruptAt12s() {
        val m = monitor()
        m.start(0L)
        assertEquals(MediaHealthState.ESTABLISHED, m.onSample(0L, sample(packets = 10)))
        for (t in 1_000L..11_000L step 1_000L) {
            assertEquals("t=$t still established window", MediaHealthState.ESTABLISHED, m.onSample(t, sample(packets = 10)))
        }
        assertEquals(MediaHealthState.MEDIA_INTERRUPTED, m.onSample(12_000L, sample(packets = 10)))
        for (t in 13_000L..17_000L step 1_000L) {
            assertEquals("t=$t interrupted, recovery window open", MediaHealthState.MEDIA_INTERRUPTED, m.onSample(t, sample(packets = 10)))
        }
        assertEquals(
            "18 s absence confirms exactly at the mark",
            MediaHealthState.CONFIRMED_CONNECTION_LOSS,
            m.onSample(18_000L, sample(packets = 10)),
        )
    }

    @Test
    fun recoveryRestartsClocksConfirmLandsAtResumePlus18() {
        val m = monitor()
        m.start(0L)
        m.onSample(0L, sample(packets = 10))
        for (t in 1_000L..11_000L step 1_000L) m.onSample(t, sample(packets = 10))
        assertEquals(MediaHealthState.MEDIA_INTERRUPTED, m.onSample(12_000L, sample(packets = 10)))
        // Sound back at 13 s: recovery, then steady.
        assertEquals(MediaHealthState.RECOVERY_IN_PROGRESS, m.onSample(13_000L, sample(packets = 11)))
        assertEquals(MediaHealthState.ESTABLISHED, m.onSample(14_000L, sample(packets = 30)))
        // Silence again from 14 s (counters frozen, no RTCP): clocks restarted
        // at resume — interrupt at 14+12, confirm at 14+18, never on the
        // global 18 s mark.
        for (t in 15_000L..25_000L step 1_000L) {
            assertEquals("t=$t", MediaHealthState.ESTABLISHED, m.onSample(t, sample(packets = 30)))
        }
        assertEquals(
            MediaHealthState.MEDIA_INTERRUPTED,
            m.onSample(26_000L, sample(packets = 30)),
        )
        for (t in 27_000L..31_000L step 1_000L) {
            assertEquals("t=$t interrupted", MediaHealthState.MEDIA_INTERRUPTED, m.onSample(t, sample(packets = 30)))
        }
        assertEquals(
            "confirm at resume+18 s, not the global mark",
            MediaHealthState.CONFIRMED_CONNECTION_LOSS,
            m.onSample(32_000L, sample(packets = 30)),
        )
    }

    @Test
    fun recoveryInsideWindowNeverConfirmsEvenPast18sGlobal() {
        val m = monitor()
        m.start(0L)
        m.onSample(0L, sample(packets = 10))
        for (t in 1_000L..11_000L step 1_000L) m.onSample(t, sample(packets = 10))
        assertEquals(MediaHealthState.MEDIA_INTERRUPTED, m.onSample(12_000L, sample(packets = 10)))
        // One packet at 17 s (inside the recovery window) keeps the call.
        assertEquals(MediaHealthState.RECOVERY_IN_PROGRESS, m.onSample(17_000L, sample(packets = 11)))
        assertEquals(MediaHealthState.ESTABLISHED, m.onSample(18_000L, sample(packets = 20)))
        // Silence from 19 s with clocks restarted at 18 s: past the global
        // 18 s mark (30 s) but still only interrupted, never confirmed.
        for (t in 19_000L..29_000L step 1_000L) {
            assertEquals("t=$t", MediaHealthState.ESTABLISHED, m.onSample(t, sample(packets = 20)))
        }
        assertEquals(
            MediaHealthState.MEDIA_INTERRUPTED,
            m.onSample(30_000L, sample(packets = 20)),
        )
        assertEquals(
            "recovery inside the window must never confirm on the global clock",
            MediaHealthState.MEDIA_INTERRUPTED,
            m.onSample(31_000L, sample(packets = 20)),
        )
    }
}
