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
        reportAgeMs: Long? = if (rttMs > 0f) 1_000 else null,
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
                farReportAgeMs = reportAgeMs,
            ),
            picture, muted,
        )
    }

    private fun video(flow: VideoFlow? = VideoFlow(10, 0, 0, 0, 0), lossOut: Float = 0f, reportAgeMs: Long? = 1_000) =
        VideoStreamStats(100, 100, 300f, 300f, 0f, lossOut, 5f, flow = flow, farReportAgeMs = reportAgeMs)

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
    fun `a silence blip plus chronic delay still grades the delay`() {
        // ccpump defect 2 on #1208: the silent branch dropped byDelay(rtt).
        // Warm start first (the cold-start sentinel eats one sample), then a
        // true 5 s silence blip so longestSilent reaches the threshold and
        // the silent branch is the one under test: pre-fix this read FAIR.
        second()
        repeat(5) { second(receiving = false) }
        repeat(55) { second(rttMs = 450f) }
        assertEquals(61, summary.seconds)
        assertEquals(QualityGrade.POOR, summary.youHear)
        assertTrue(CallProblem.DELAY in summary.problems)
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
    fun `when the reports stop our sound and picture are unknown, not good`() {
        // Measured with all outgoing sound blocked: the reported loss stayed at 0.0 %.
        repeat(30) { second(picture = VideoHealthState.MOVING, video = video()) }
        assertEquals(QualityGrade.GOOD, summary.theyHear)
        assertEquals(QualityGrade.GOOD, summary.theySee)
        second(reportAgeMs = 15_001, picture = VideoHealthState.MOVING, video = video(reportAgeMs = 15_001))
        assertEquals(QualityGrade.UNKNOWN, summary.theyHear)
        assertEquals(QualityGrade.UNKNOWN, summary.theySee)
        assertEquals(QualityGrade.GOOD, summary.youHear)
        second(picture = VideoHealthState.MOVING, video = video())
        assertEquals(QualityGrade.GOOD, summary.theyHear)
    }

    @Test
    fun `stopped reports do not hide a loss that was reported`() {
        repeat(10) { second(lossOut = 10f) }
        second(reportAgeMs = 16_000)
        assertEquals(QualityGrade.POOR, summary.theyHear)
    }

    /** Seconds of a call whose far end reports every [every] s. [reports] false = none arrives any more. */
    private var reportAge: Long? = null
    private fun talk(
        seconds: Int, every: Int = 5, reports: Boolean = true, muted: Boolean = false, receiving: Boolean = true,
        onEach: () -> Unit = {},
    ) = repeat(seconds) { i ->
        reportAge = if (reports && i % every == every - 1) 0L else reportAge?.plus(1_000)
        second(reportAgeMs = reportAge, muted = muted, receiving = receiving)
        onEach()
    }

    private fun assertNoWarning() = assertEquals(emptyList<CallProblem>(), tracker.live())

    @Test
    fun `all our sound lost is shown within 20 seconds and goes away when it is back`() {
        talk(60, onEach = ::assertNoWarning)
        // Measured on 30 December 2026: 41 s without one packet reaching the far end, and no warning.
        talk(14, reports = false, onEach = ::assertNoWarning)
        talk(5, reports = false)
        assertEquals(listOf(CallProblem.LOSS_SENDING), tracker.live())
        assertEquals(QualityGrade.POOR, summary.theyHear)
        assertEquals(QualityGrade.GOOD, summary.youHear)
        talk(5)
        assertNoWarning()
        assertEquals(listOf(CallProblem.LOSS_SENDING), summary.problems)
        talk(20, onEach = ::assertNoWarning)
        talk(16, reports = false)
        assertEquals("a second loss is found as fast", listOf(CallProblem.LOSS_SENDING), tracker.live())
    }

    @Test
    fun `a normal call never warns, also with reports every second or slow ones`() {
        for (every in listOf(1, 3, 5, 8)) talk(120, every, onEach = ::assertNoWarning)
        assertEquals(emptyList<CallProblem>(), summary.problems)
    }

    @Test
    fun `two lost reports in a row are no lost sound`() {
        talk(30)
        repeat(5) { talk(9, reports = false, onEach = ::assertNoWarning); talk(5, onEach = ::assertNoWarning) }
    }

    @Test
    fun `a long hold is no lost sound`() {
        talk(33)
        // Nothing is sampled on hold, so the first age afterwards is old.
        reportAge = 600_000
        talk(4, reports = false, onEach = ::assertNoWarning)
        talk(30, onEach = ::assertNoWarning)
    }

    @Test
    fun `muted is no lost sound, and unmuting starts a new wait`() {
        talk(30)
        talk(60, reports = false, muted = true, onEach = ::assertNoWarning)
        talk(14, reports = false, onEach = ::assertNoWarning)
        talk(1, reports = false)
        assertEquals(listOf(CallProblem.LOSS_SENDING), tracker.live())
    }

    @Test
    fun `a silent far end is only one-way sound`() {
        talk(30)
        talk(60, reports = false, receiving = false)
        assertEquals(listOf(CallProblem.NO_SOUND_RECEIVED), tracker.live())
        // Its sound is back before its next report.
        talk(5, onEach = ::assertNoWarning)
        assertEquals(listOf(CallProblem.NO_SOUND_RECEIVED), summary.problems)
    }

    @Test
    fun `a far end that never reports is not judged`() {
        talk(300, reports = false, onEach = ::assertNoWarning)
        assertEquals(QualityGrade.UNKNOWN, summary.theyHear)
    }

    @Test
    fun `identical repeated reports are no lost sound`() {
        // The engine sees a change once or twice at the start and never again.
        talk(10)
        talk(300, reports = false, onEach = ::assertNoWarning)
        assertEquals(emptyList<CallProblem>(), summary.problems)
    }

    @Test
    fun `reports that often repeat themselves lengthen the wait`() {
        talk(10)
        talk(60, every = 12, onEach = ::assertNoWarning)
        talk(20, reports = false, onEach = ::assertNoWarning)
        talk(6, reports = false)
        assertEquals(listOf(CallProblem.LOSS_SENDING), tracker.live())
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

    @Test
    fun `old stored text without mos decodes to null estimated score`() {
        val read = CallQualitySummary.decode("s=7;hear=GOOD;heard=FAIR;problems=;a=opus;enc=SRTP;lossrx=0.0")!!
        assertNull(read.estimatedScore)
    }

    @Test
    fun `estimated score is present for a clean g711 call and keeps grades unchanged`() {
        val t = CallQualityTracker()
        var packets = 0
        var bytes = 0
        repeat(10) {
            packets += 50
            bytes += 10000 // 80 kbit/s payload, plenty for G.711
            t.onSample(
                sample("PCMU", 8000, packets, bytes, 40f, 20f),
                VideoHealthState.NOT_EXPECTED, false,
            )
        }
        val s = t.summary()!!
        // Hand check (G.107.2): clean G.711 about 3.25
        assertTrue(s.estimatedScore != null && s.estimatedScore!! in 3.15f..3.35f)
        assertEquals(QualityGrade.GOOD, s.youHear)
        assertEquals(QualityGrade.GOOD, s.theyHear)
        assertTrue(s.report().contains("Estimated sound score:"))
        assertTrue(s.report().contains("of 4.5 (E-model, ITU-T G.107.2, full-band scale)"))
    }

    @Test
    fun `estimated score is null when nothing arrived or sound was missing`() {
        val t = CallQualityTracker()
        // no packets arrived at all
        t.onSample(
            SipCallStatsSnapshot("", "", "PCMU", 8000, "", "None", 0f, 0f, 0, 0, 0, 0, 0f, 0f, 0, 0f, 0f),
            VideoHealthState.NOT_EXPECTED, false,
        )
        assertNull(t.summary()!!.estimatedScore)

        // NO_SOUND_RECEIVED case
        val t2 = CallQualityTracker()
        var packets = 0
        var bytes = 0
        repeat(5) { packets += 50; bytes += 10000; t2.onSample(sample("PCMU", 8000, packets, bytes, 40f, 20f, packets), VideoHealthState.NOT_EXPECTED, false) }
        repeat(6) { t2.onSample(sample("PCMU", 8000, packets, bytes, 40f, 20f, packets), VideoHealthState.NOT_EXPECTED, false) }
        val s2 = t2.summary()!!
        assertTrue(CallProblem.NO_SOUND_RECEIVED in s2.problems)
        assertNull(s2.estimatedScore)
    }

    @Test
    fun `estimated score uses the highest 5 s payload rate`() {
        val t = CallQualityTracker()
        var packets = 0
        var bytes = 0
        // 16 kbit/s, then 32 kbit/s: 2000 and 4000 bytes of sound a second, plus 50 headers of 12 bytes
        repeat(5) { packets += 50; bytes += 2600; t.onSample(sample("opus", 48000, packets, bytes, 40f, 20f), VideoHealthState.NOT_EXPECTED, false) }
        repeat(5) { packets += 50; bytes += 4600; t.onSample(sample("opus", 48000, packets, bytes, 40f, 20f), VideoHealthState.NOT_EXPECTED, false) }
        val high = t.summary()!!.estimatedScore!! // should reflect 32 kbit/s, not 16
        val tLow = CallQualityTracker()
        var p2 = 0; var b2 = 0
        repeat(10) { p2 += 50; b2 += 2600; tLow.onSample(sample("opus", 48000, p2, b2, 40f, 20f), VideoHealthState.NOT_EXPECTED, false) }
        val low = tLow.summary()!!.estimatedScore!!
        assertTrue("high=$high low=$low", high > low)
    }

    @Test
    fun `a new stream forgets the bit rate of the old one`() {
        val restarted = CallQualityTracker()
        val low = CallQualityTracker()
        repeat(7) { restarted.onSample(sample("opus", 48000, 50 * (it + 1), 6600 * (it + 1), 40f, 20f), VideoHealthState.NOT_EXPECTED, false) }
        repeat(7) {
            val next = sample("opus", 48000, 1000 + 50 * it, 2600 * (it + 1), 40f, 20f)
            restarted.onSample(next, VideoHealthState.NOT_EXPECTED, false)
            low.onSample(next, VideoHealthState.NOT_EXPECTED, false)
        }
        assertEquals(low.summary()!!.estimatedScore!!, restarted.summary()!!.estimatedScore!!, 0.001f)
    }

    @Test
    fun `estimated score unknown codec is null`() {
        val t = CallQualityTracker()
        var packets = 0; var bytes = 0
        repeat(10) { packets += 50; bytes += 4600; t.onSample(sample("G726", 8000, packets, bytes, 40f, 20f), VideoHealthState.NOT_EXPECTED, false) }
        assertNull(t.summary()!!.estimatedScore)
        assertTrue(t.summary()!!.report().contains("Estimated sound score: unknown"))
    }

    private fun sample(
        codec: String, rate: Int, packetsRecv: Int, bytes: Int, rttMs: Float, jitterMs: Float, packetsSent: Int = packetsRecv,
    ) = SipCallStatsSnapshot(
        remotePeer = "", sipCallId = "", audioCodec = codec, audioSampleRateHz = rate,
        videoCodec = "", encryption = "SRTP", downloadKbps = 40f, uploadKbps = 40f,
        packetsRecv = packetsRecv, packetsSent = packetsSent,
        bytesRecv = bytes, bytesSent = bytes, lossRateRxPercent = 0f, lossRateTxPercent = 0f,
        discardedPackets = 0, jitterMs = jitterMs, roundTripMs = rttMs, farReportAgeMs = 1_000,
        lateRatePercent = 0f, micSilenced = false, videoStream = null,
    )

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
