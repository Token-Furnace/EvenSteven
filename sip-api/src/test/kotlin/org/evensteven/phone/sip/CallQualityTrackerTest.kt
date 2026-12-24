package org.evensteven.phone.sip

import org.evensteven.phone.model.SipCallStatsSnapshot
import org.evensteven.phone.model.VideoFlow
import org.evensteven.phone.model.VideoStreamStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallQualityTrackerTest {
    private val tracker = CallQualityTracker()
    private var packets = 0

    private fun second(
        lossIn: Float = 0f,
        late: Float = 0f,
        lossOut: Float = 0f,
        rttMs: Float = 40f,
        micSilenced: Boolean? = false,
        muted: Boolean = false,
        receiving: Boolean = true,
        picture: VideoHealthState = VideoHealthState.NOT_EXPECTED,
        video: VideoStreamStats? = null,
    ) {
        if (receiving) packets += 50
        tracker.onSample(
            SipCallStatsSnapshot(
                remotePeer = "sip:5550100@pbx.example.net", sipCallId = "secret-id@10.0.0.7",
                audioCodec = "opus", audioSampleRateHz = 48000,
                videoCodec = if (video != null) "H264" else "", encryption = "SRTP (AES)",
                downloadKbps = 40f, uploadKbps = 40f, packetsRecv = packets, packetsSent = packets,
                bytesRecv = 0, bytesSent = 0, lossRateRxPercent = lossIn, lossRateTxPercent = lossOut,
                discardedPackets = 0, jitterMs = 0f, roundTripMs = rttMs,
                lateRatePercent = late, micSilenced = micSilenced, videoStream = video,
            ),
            picture, muted,
        )
    }

    private fun video(flow: VideoFlow? = VideoFlow(10, 0, 0, 0, 0), lossOut: Float = 0f) =
        VideoStreamStats(100, 100, 300f, 300f, 0f, lossOut, 5f, flow = flow)

    private val summary get() = tracker.summary()!!

    @Test
    fun `a good audio call`() {
        repeat(30) { second() }
        assertEquals(emptyList<CallProblem>(), tracker.live())
        assertEquals(emptyList<CallProblem>(), summary.problems)
        assertEquals(QualityGrade.GOOD, summary.youHear)
        assertEquals(QualityGrade.GOOD, summary.theyHear)
        assertNull(summary.youSee)
        assertNull(summary.theySee)
        assertEquals(30, summary.seconds)
    }

    @Test
    fun `nothing is claimed before the first sample`() {
        assertNull(tracker.summary())
        assertTrue(tracker.live().isEmpty())
    }

    @Test
    fun `without reports from the other side its hearing is unknown, not good`() {
        repeat(10) { second(rttMs = 0f) }
        assertEquals(QualityGrade.UNKNOWN, summary.theyHear)
        assertNull(summary.lossSentPercent)
        assertNull(summary.roundTripMs)
    }

    @Test
    fun `no packets for five seconds is one-way sound`() {
        repeat(5) { second() }
        repeat(4) { second(receiving = false) }
        assertTrue(tracker.live().isEmpty())
        second(receiving = false)
        assertEquals(listOf(CallProblem.NO_SOUND_RECEIVED), tracker.live())
        second()
        assertTrue(tracker.live().isEmpty())
        assertEquals(listOf(CallProblem.NO_SOUND_RECEIVED), summary.problems)
        assertEquals(QualityGrade.POOR, summary.youHear)
        assertEquals(5, summary.silentSeconds)
    }

    @Test
    fun `single quiet seconds never add up to one-way sound`() {
        repeat(20) { second(); second(receiving = false) }
        assertFalse(CallProblem.NO_SOUND_RECEIVED in summary.problems)
    }

    @Test
    fun `a dead microphone is found, a muted one is not`() {
        repeat(10) { second(micSilenced = true, muted = true) }
        assertTrue(tracker.live().isEmpty())
        repeat(5) { second(micSilenced = true) }
        assertEquals(listOf(CallProblem.MICROPHONE_SILENT), tracker.live())
        assertEquals(QualityGrade.POOR, summary.theyHear)
    }

    @Test
    fun `without word from Android there is no microphone claim`() {
        repeat(10) { second(micSilenced = null) }
        assertTrue(tracker.live().isEmpty())
    }

    @Test
    fun `heavy loss must last before it is shown, late counts as lost`() {
        repeat(4) { second() }
        repeat(2) { second(lossIn = 5f, late = 5f) }
        assertTrue(tracker.live().isEmpty())
        second(lossIn = 5f, late = 5f)
        assertEquals(listOf(CallProblem.LOSS_RECEIVING), tracker.live())
    }

    @Test
    fun `loss is named by its direction`() {
        repeat(10) { second(lossOut = 10f) }
        assertEquals(listOf(CallProblem.LOSS_SENDING), summary.problems)
        assertEquals(QualityGrade.GOOD, summary.youHear)
        assertEquals(QualityGrade.POOR, summary.theyHear)
    }

    @Test
    fun `long delay`() {
        repeat(10) { second(rttMs = 450f) }
        assertEquals(listOf(CallProblem.DELAY), tracker.live())
        assertEquals(450, summary.roundTripMs)
    }

    @Test
    fun `frozen picture now and later in the summary`() {
        repeat(8) { second(picture = VideoHealthState.MOVING, video = video()) }
        repeat(2) { second(picture = VideoHealthState.FROZEN, video = video(VideoFlow(10, 3_000, 1, 3_000, 3_000))) }
        assertEquals(listOf(CallProblem.PICTURE_FROZEN), tracker.live())
        assertEquals(QualityGrade.POOR, summary.youSee)
        assertEquals(3_000, summary.longestFreezeMs)
        // Video off: the rest of the call must not lose what was seen.
        repeat(5) { second() }
        assertTrue(tracker.live().isEmpty())
        assertEquals(1, summary.freezes)
        assertEquals("H264", summary.videoCodec)
    }

    @Test
    fun `black picture`() {
        repeat(5) { second(picture = VideoHealthState.MOVING, video = video()) }
        second(picture = VideoHealthState.BLACK, video = video())
        assertEquals(listOf(CallProblem.PICTURE_BLACK), tracker.live())
        assertEquals(1, summary.blackSeconds)
    }

    @Test
    fun `a full uplink is poor even while the far end still reports no loss`() {
        // Seen with a 64 kbit/s cap: 0.0 % reported, 1.2 s round trip, a quarter of the packets dropped.
        repeat(9) { second(lossOut = 0f, rttMs = 1200f) }
        assertEquals(QualityGrade.POOR, summary.theyHear)
        assertEquals(listOf(CallProblem.DELAY), tracker.live())
    }

    @Test
    fun `the stored form comes back equal`() {
        repeat(9) { second(lossIn = 3f, lossOut = 9f, picture = VideoHealthState.BLACK, video = video(lossOut = 4f)) }
        assertEquals(summary, CallQualitySummary.decode(summary.encode()))
        repeat(1) { second() }
        val audio = CallQualityTracker().also {
            it.onSample(lastAudio(), VideoHealthState.NOT_EXPECTED, false)
        }.summary()!!
        assertEquals(audio, CallQualitySummary.decode(audio.encode()))
    }

    private fun lastAudio() = SipCallStatsSnapshot(
        "", "", "PCMU", 8000, "", "None", 0f, 0f, 1, 1, 1, 1, 0f, 0f, 0, 0f, 0f,
    )

    @Test
    fun `broken stored text is no quality, unknown parts are ignored`() {
        assertNull(CallQualitySummary.decode(null))
        assertNull(CallQualitySummary.decode("rubbish"))
        val read = CallQualitySummary.decode("s=7;hear=GOOD;problems=DELAY,FUTURE;new=1")!!
        assertEquals(listOf(CallProblem.DELAY), read.problems)
        assertEquals(QualityGrade.UNKNOWN, read.theyHear)
    }

    @Test
    fun `neither the stored form nor the report names anybody`() {
        repeat(9) { second(video = video(), picture = VideoHealthState.MOVING) }
        for (text in listOf(summary.encode(), summary.report())) {
            listOf("5550100", "example", "secret-id", "10.0.0.7", "sip:").forEach {
                assertFalse("$it in $text", text.contains(it))
            }
        }
        assertTrue(summary.report().contains("Problems: none found"))
    }
}
