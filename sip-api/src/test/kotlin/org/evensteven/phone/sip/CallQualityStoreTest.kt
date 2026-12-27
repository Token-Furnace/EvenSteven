package org.evensteven.phone.sip

import org.evensteven.phone.model.SipCallStatsSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallQualityStoreTest {
    private fun sample(codec: String, packets: Int, bytes: Int): SipCallStatsSnapshot =
        SipCallStatsSnapshot(
            remotePeer = "", sipCallId = "", audioCodec = codec, audioSampleRateHz = 8000,
            videoCodec = "", encryption = "SRTP", downloadKbps = 40f, uploadKbps = 40f,
            packetsRecv = packets, packetsSent = packets,
            bytesRecv = bytes, bytesSent = bytes, lossRateRxPercent = 0f, lossRateTxPercent = 0f,
            discardedPackets = 0, jitterMs = 20f, roundTripMs = 40f,
            lateRatePercent = 0f, micSilenced = false, videoStream = null,
        )

    @Test
    fun `per-call trackers survive switching and both summaries complete`() {
        val store = CallQualityStore()
        // A starts
        val a = store.trackerFor("A")
        var pA = 0; var bA = 0
        repeat(3) { pA += 50; bA += 10000; a.onSample(sample("PCMU", pA, bA), VideoHealthState.NOT_EXPECTED, false) }

        // switch to B
        val b = store.trackerFor("B")
        var pB = 0; var bB = 0
        repeat(4) { pB += 50; bB += 4000; b.onSample(sample("opus", pB, bB), VideoHealthState.NOT_EXPECTED, false) }

        // back to A
        val aAgain = store.trackerFor("A")
        repeat(2) { pA += 50; bA += 10000; aAgain.onSample(sample("PCMU", pA, bA), VideoHealthState.NOT_EXPECTED, false) }

        // A ends -> row written
        val sumA = store.remove("A")
        assertNotNull(sumA)
        assertEquals(5, sumA!!.seconds)
        assertEquals("PCMU", sumA.audioCodec)
        assertFalse(store.has("A"))

        // B ends
        val sumB = store.remove("B")
        assertNotNull(sumB)
        assertEquals(4, sumB!!.seconds)
        assertEquals("opus", sumB.audioCodec)
        assertFalse(store.has("B"))
        assertEquals(0, store.size())
    }

    @Test
    fun `ending without a row does not leak`() {
        val store = CallQualityStore()
        store.trackerFor("X").onSample(sample("PCMU", 50, 1000), VideoHealthState.NOT_EXPECTED, false)
        assertTrue(store.has("X"))
        assertNotNull(store.remove("X"))
        assertFalse(store.has("X"))
        assertEquals(0, store.size())
        // removing again is harmless
        assertNull(store.remove("X"))
    }
}
