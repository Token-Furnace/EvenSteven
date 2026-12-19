package org.evensteven.phone.sip

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #57 step6 regression (device-proven defect): a 5-tap burst at
 * 50 ms produced exactly one hold reINVITE and one resume reINVITE on
 * the wire (correct), but the UI stayed "On hold" after resume.
 * Root cause: the #58 synchronous marker cleared on resume ACCEPTANCE,
 * so the StreamsRunning transition found nothing to remove and never
 * emitted the confirmation callback the coordinator waits on.
 *
 * This pins the marker contract at the level that can fail: hold-accept
 * marks immediately (DTMF guard), resume-accept does NOT unmark, and
 * StreamsRunning emits the owed confirmation exactly once.
 */
class LinphoneLocalPauseMarkerTest {

    @Test
    fun burstHoldResume_confirmsExactlyOnceAtStreamsRunning() {
        val marker = LinphoneLocalPauseMarker()
        val key = "call-1"

        // Tap 1: hold accepted -> marker set synchronously (DTMF guard on).
        marker.onHoldAccepted(key)
        assertTrue(marker.isLocallyPaused(key))

        // Core confirms Paused (idempotent).
        marker.onPausedConfirmed(key)
        assertTrue(marker.isLocallyPaused(key))

        // Tap 2 (resume): accepted by engine. Marker must STAY set —
        // clearing here was the defect (StreamsRunning would find
        // nothing and emit no confirmation).
        marker.onResumeAccepted(key)
        assertTrue(marker.isLocallyPaused(key))

        // StreamsRunning after resume: confirmation owed exactly once.
        assertTrue(marker.onStreamsRunning(key))
        assertFalse(marker.isLocallyPaused(key))

        // A later StreamsRunning (e.g. renegotiation) owes nothing.
        assertFalse(marker.onStreamsRunning(key))
    }

    @Test
    fun resumeWithoutPriorHold_emitsNoConfirmation() {
        val marker = LinphoneLocalPauseMarker()
        marker.onResumeAccepted("never-held")
        assertFalse(marker.onStreamsRunning("never-held"))
    }

    @Test
    fun holdAcceptedWithoutPausedCallback_stillConfirmsAtStreamsRunning() {
        // Fast resume: resume accepted before any Paused callback arrived.
        // The synchronous hold marker still makes StreamsRunning owe the
        // confirmation.
        val marker = LinphoneLocalPauseMarker()
        marker.onHoldAccepted("k")
        marker.onResumeAccepted("k")
        assertTrue(marker.onStreamsRunning("k"))
    }

    @Test
    fun callEndedClearsMarker() {
        val marker = LinphoneLocalPauseMarker()
        marker.onHoldAccepted("k")
        marker.onCallEnded("k")
        assertFalse(marker.isLocallyPaused("k"))
        assertFalse(marker.onStreamsRunning("k"))
    }

    @Test
    fun keysAreIndependent() {
        val marker = LinphoneLocalPauseMarker()
        marker.onHoldAccepted("a")
        assertTrue(marker.isLocallyPaused("a"))
        assertFalse(marker.isLocallyPaused("b"))
        assertFalse(marker.onStreamsRunning("b"))
        assertTrue(marker.onStreamsRunning("a"))
    }
}
