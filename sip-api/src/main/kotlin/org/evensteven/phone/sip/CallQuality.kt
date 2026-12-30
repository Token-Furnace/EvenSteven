package org.evensteven.phone.sip

import java.util.Locale
import org.evensteven.phone.model.FAR_REPORT_STALE_MS
import org.evensteven.phone.model.SipCallStatsSnapshot
import org.evensteven.phone.model.VideoFlow

enum class QualityGrade { GOOD, FAIR, POOR, UNKNOWN }

/** What went wrong, worst first. Each has one sentence and one piece of advice in the app. */
enum class CallProblem {
    /** No sound packets arrive. */
    NO_SOUND_RECEIVED,
    /** Android gives the call silence instead of the microphone, although it is not muted. */
    MICROPHONE_SILENT,
    /** Their picture was expected and never came. */
    NO_PICTURE,
    PICTURE_FROZEN,
    PICTURE_BLACK,
    /** Sound is lost on the way to us. */
    LOSS_RECEIVING,
    /** Sound is lost on the way to them, by their own report. */
    LOSS_SENDING,
    DELAY,
}

/**
 * The quality of one call in plain figures. It holds no number, name, address
 * or Call-ID, so it can be shown, stored with the call and shared.
 */
data class CallQualitySummary(
    val seconds: Int,
    val youHear: QualityGrade,
    /**
     * Our sound as far as the next media endpoint reports it. A PBX in between answers for
     * itself, so this is no claim about what the other person hears.
     */
    val theyHear: QualityGrade,
    /** Null for a call without that picture. */
    val youSee: QualityGrade?,
    val theySee: QualityGrade?,
    val problems: List<CallProblem>,
    val audioCodec: String,
    val videoCodec: String,
    val encryption: String,
    /** Average share of sound that came too late or not at all. */
    val lossReceivedPercent: Float,
    val lossSentPercent: Float?,
    val roundTripMs: Int?,
    val silentSeconds: Int,
    val freezes: Int,
    val frozenMs: Long,
    val longestFreezeMs: Long,
    val blackSeconds: Int,
    /** Estimated listening score (1.0..4.5, E-model), or null when unknown. Received direction only. */
    val estimatedScore: Float? = null,
) {
    /** `key=value` pairs; [decode] ignores keys it does not know, so later versions can add some. */
    fun encode(): String = listOf(
        "s" to seconds, "hear" to youHear, "heard" to theyHear, "see" to youSee, "seen" to theySee,
        "problems" to problems.joinToString(","), "a" to audioCodec, "v" to videoCodec, "enc" to encryption,
        "lossrx" to lossReceivedPercent, "losstx" to lossSentPercent, "rtt" to roundTripMs,
        "silent" to silentSeconds, "freezes" to freezes, "frozen" to frozenMs, "longest" to longestFreezeMs,
        "black" to blackSeconds, "mos" to estimatedScore,
    ).filter { it.second != null }.joinToString(";") { (key, value) ->
        "$key=" + value.toString().filter { it != ';' && it != '=' }
    }

    /** English on purpose: it goes to whoever helps the user. */
    fun report(): String = buildString {
        fun one(value: Float) = String.format(Locale.ROOT, "%.1f", value)
        append("Length: $seconds s\n")
        append("You hear: ${word(youHear)}, your sound: ${word(theyHear)}\n")
        if (youSee != null || theySee != null) {
            append("You see: ${word(youSee)}, your picture: ${word(theySee)}\n")
        }
        append("Problems: ${problems.joinToString { it.name.lowercase().replace('_', ' ') }.ifEmpty { "none found" }}\n")
        append("Audio: $audioCodec, lost receiving ${one(lossReceivedPercent)} %, ")
        append("lost sending ${lossSentPercent?.let { one(it) + " %" } ?: "unknown"}\n")
        append("Round trip: ${roundTripMs?.let { "$it ms" } ?: "unknown"}, no sound arriving: $silentSeconds s\n")
        append("Estimated sound score: ${estimatedScore?.let { one(it) + " of 4.5 (E-model, ITU-T G.107.2, full-band scale)" } ?: "unknown"}\n")
        if (youSee != null || videoCodec.isNotBlank()) {
            append("Video: ${videoCodec.ifBlank { "unknown" }}, freezes: $freezes, frozen: $frozenMs ms, ")
            append("longest: $longestFreezeMs ms, black: $blackSeconds s\n")
        }
        append("Encryption: $encryption")
    }

    private fun word(grade: QualityGrade?) = grade?.name?.lowercase() ?: "no video"

    companion object {
        fun decode(raw: String?): CallQualitySummary? {
            val map = raw?.split(';')?.mapNotNull {
                val at = it.indexOf('=')
                if (at > 0) it.take(at) to it.substring(at + 1) else null
            }?.toMap() ?: return null
            fun grade(key: String) = QualityGrade.entries.firstOrNull { it.name == map[key] }
            return CallQualitySummary(
                seconds = map["s"]?.toIntOrNull() ?: return null,
                youHear = grade("hear") ?: QualityGrade.UNKNOWN,
                theyHear = grade("heard") ?: QualityGrade.UNKNOWN,
                youSee = grade("see"),
                theySee = grade("seen"),
                problems = map["problems"].orEmpty().split(',')
                    .mapNotNull { name -> CallProblem.entries.firstOrNull { it.name == name } },
                audioCodec = map["a"].orEmpty(),
                videoCodec = map["v"].orEmpty(),
                encryption = map["enc"].orEmpty(),
                lossReceivedPercent = map["lossrx"]?.toFloatOrNull() ?: 0f,
                lossSentPercent = map["losstx"]?.toFloatOrNull(),
                roundTripMs = map["rtt"]?.toIntOrNull(),
                silentSeconds = map["silent"]?.toIntOrNull() ?: 0,
                freezes = map["freezes"]?.toIntOrNull() ?: 0,
                frozenMs = map["frozen"]?.toLongOrNull() ?: 0L,
                longestFreezeMs = map["longest"]?.toLongOrNull() ?: 0L,
                blackSeconds = map["black"]?.toIntOrNull() ?: 0,
                estimatedScore = map["mos"]?.toFloatOrNull(),
            )
        }
    }
}

/**
 * Collects one sample per second of one call. [live] says what is wrong now,
 * [summary] what went wrong in the whole call. Pure: the caller samples.
 *
 * Limits: loss from 2 % is fair and from 8 % poor (Jitsi, Microsoft Teams),
 * round trip over 300 ms is poor and over 200 ms fair (Microsoft Teams, Sinch).
 */
class CallQualityTracker {
    private class Sample(
        val lossIn: Float, val lossOut: Float?, val rttMs: Float?, val picture: VideoHealthState,
    )

    private val recent = ArrayDeque<Sample>()
    private var seconds = 0
    private var last: SipCallStatsSnapshot? = null
    private var lossInSum = 0.0
    private var lossOutSum = 0.0
    private var lossOutCount = 0
    private var rttSum = 0.0
    private var rttCount = 0
    private var lastPackets = -1
    private var silentNow = 0
    private var silentTotal = 0
    private var longestSilent = 0
    private var micSilentNow = 0
    private var micSilentSeen = false
    private var lastReportAgeMs: Long? = null
    private var reportsSeen = 0
    private var sinceReport = 0
    private var longestReportGap = 0
    private var ownSoundLostNow = false
    private var ownSoundLostSeen = false
    private var pictureSeconds = 0
    private var badPictureSeconds = 0
    private var blackSeconds = 0
    private var noPictureSeen = false
    private var frozenSeen = false
    private var sentVideo = false
    private var videoLossOutSum = 0.0
    private var videoLossOutCount = 0
    private var videoReportAgeMs: Long? = null
    private var videoCodec = ""
    private var lastFlow: VideoFlow? = null
    private var lastBytesRecv = -1L
    private var rateCodec = ""
    private var ratePackets = 0
    private val rateWindow = ArrayDeque<Long>()
    private var rateWindowSum = 0L
    private var maxAvgPayloadKbps: Float? = null

    /** Call only while media is expected: time on hold is not part of the quality. */
    fun onSample(stats: SipCallStatsSnapshot, picture: VideoHealthState, muted: Boolean) {
        seconds++
        last = stats
        silentNow = if (stats.packetsRecv == lastPackets) silentNow + 1 else 0
        if (silentNow > 0) silentTotal++
        longestSilent = maxOf(longestSilent, silentNow)
        lastPackets = stats.packetsRecv
        micSilentNow = if (!muted && stats.micSilenced == true) micSilentNow + 1 else 0
        if (micSilentNow >= SILENT_AFTER_S) micSilentSeen = true
        watchReports(stats.farReportAgeMs, muted)

        val lossIn = (stats.lossRateRxPercent + (stats.lateRatePercent ?: 0f)).coerceAtMost(100f)
        lossInSum += lossIn
        // The other side's reports are the only source for what it hears (RFC 3550 section 6.4).
        // Without a recent one the last figure says nothing: when all our sound is lost it stays at 0 %.
        val rtt = stats.roundTripMs.takeIf { it > 0f }
        val lossOut = stats.lossRateTxPercent.takeIf { fresh(stats.farReportAgeMs) }
        if (lossOut != null) { lossOutSum += lossOut; lossOutCount++ }
        if (rtt != null) { rttSum += rtt; rttCount++ }

        // Payload bit rate: highest average over any 5 s, because the encoder uses less in pauses.
        // A lower counter or another codec means a new stream.
        // oRTP counts the fixed 12-byte RTP header (RFC 3550 section 5.1) into the bytes.
        val bytes = stats.bytesRecv.toLong()
        if (lastBytesRecv < 0L || bytes < lastBytesRecv || stats.audioCodec != rateCodec) {
            rateCodec = stats.audioCodec
            maxAvgPayloadKbps = null
            lastBytesRecv = bytes
            rateWindow.clear()
            rateWindowSum = 0L
        } else {
            val delta = (bytes - lastBytesRecv - RTP_HEADER_BYTES * (stats.packetsRecv - ratePackets)).coerceAtLeast(0L)
            lastBytesRecv = bytes
            rateWindow.addLast(delta)
            rateWindowSum += delta
            if (rateWindow.size > RATE_WINDOW_S) rateWindowSum -= rateWindow.removeFirst()
            if (rateWindow.size == RATE_WINDOW_S) {
                val kbps = (rateWindowSum.toFloat() * 8f / 1000f) / RATE_WINDOW_S
                maxAvgPayloadKbps = maxOf(maxAvgPayloadKbps ?: 0f, kbps)
            }
        }
        ratePackets = stats.packetsRecv

        if (picture != VideoHealthState.NOT_EXPECTED) {
            pictureSeconds++
            if (stats.videoCodec.isNotBlank()) videoCodec = stats.videoCodec
        }
        when (picture) {
            VideoHealthState.BLACK -> { blackSeconds++; badPictureSeconds++ }
            VideoHealthState.FROZEN -> { frozenSeen = true; badPictureSeconds++ }
            VideoHealthState.NO_PICTURE -> { noPictureSeen = true; badPictureSeconds++ }
            else -> Unit
        }
        stats.videoStream?.let {
            if (it.packetsSent > 0) {
                sentVideo = true
                videoReportAgeMs = it.farReportAgeMs
                if (fresh(it.farReportAgeMs)) {
                    videoLossOutSum += it.lossTxPercent
                    videoLossOutCount++
                }
            }
            it.flow?.let { flow -> lastFlow = flow }
        }
        recent.addLast(Sample(lossIn, lossOut, rtt, picture))
        if (recent.size > WINDOW) recent.removeFirst()
    }

    /**
     * All our sound is lost: their sound still arrives, but their reports about ours have stopped.
     * RFC 3550 section 6.4.1: "there will be no reception report block issued for a source if all
     * packets from that source sent during the last reporting interval have been lost."
     *
     * The engines see a report only when its figures change, so a far end that repeats the same
     * figures looks as if it had stopped. It counts only after [REPORTS_TO_TRUST] changes, and must
     * then be quiet for twice its longest gap so far. A far end that never reports, or never changes
     * its figures, is never judged. Seconds while muted or without their sound do not count, and
     * nothing is sampled on hold.
     */
    private fun watchReports(ageMs: Long?, muted: Boolean) {
        val before = lastReportAgeMs
        lastReportAgeMs = ageMs
        val limit = maxOf(REPORTS_STOPPED_AFTER_S, 2 * longestReportGap)
        if (ageMs != null && (before == null || ageMs < before || ageMs < 1_000)) {
            // A longer gap may have been a real loss: it must not teach us to wait longer next time.
            if (reportsSeen > 0 && sinceReport < limit) longestReportGap = maxOf(longestReportGap, sinceReport)
            reportsSeen++
            sinceReport = 0
        } else if (muted) {
            sinceReport = 0
        } else if (silentNow == 0) {
            sinceReport++
        }
        ownSoundLostNow = reportsSeen >= REPORTS_TO_TRUST && silentNow < SILENT_AFTER_S && sinceReport >= limit
        if (ownSoundLostNow) ownSoundLostSeen = true
    }

    /** The problems of this moment, worst first. A loss must show in 3 of 4 samples, so it does not flicker. */
    fun live(): List<CallProblem> {
        val now = recent.lastOrNull() ?: return emptyList()
        fun mostly(test: (Sample) -> Boolean) = recent.count(test) >= WINDOW - 1
        return CallProblem.entries.filter {
            when (it) {
                CallProblem.NO_SOUND_RECEIVED -> silentNow >= SILENT_AFTER_S
                CallProblem.MICROPHONE_SILENT -> micSilentNow >= SILENT_AFTER_S
                CallProblem.NO_PICTURE -> now.picture == VideoHealthState.NO_PICTURE
                CallProblem.PICTURE_FROZEN -> now.picture == VideoHealthState.FROZEN
                CallProblem.PICTURE_BLACK -> now.picture == VideoHealthState.BLACK
                CallProblem.LOSS_RECEIVING -> silentNow < SILENT_AFTER_S && mostly { s -> s.lossIn >= LOSS_POOR }
                CallProblem.LOSS_SENDING -> ownSoundLostNow || mostly { s -> (s.lossOut ?: 0f) >= LOSS_POOR }
                CallProblem.DELAY -> mostly { s -> (s.rttMs ?: 0f) > RTT_POOR }
            }
        }
    }

    /** Null before the first sample. */
    fun summary(): CallQualitySummary? {
        val stats = last ?: return null
        val lossIn = (lossInSum / seconds).toFloat()
        val lossOut = if (lossOutCount > 0) (lossOutSum / lossOutCount).toFloat() else null
        val rtt = if (rttCount > 0) (rttSum / rttCount).toFloat() else null
        val flow = lastFlow
        val frozenShare = if (pictureSeconds > 0) (flow?.frozenMs ?: 0L) / 10f / pictureSeconds else 0f
        val badShare = if (pictureSeconds > 0) maxOf(frozenShare, badPictureSeconds * 100f / pictureSeconds) else 0f
        val silent = longestSilent >= SILENT_AFTER_S
        val problems = CallProblem.entries.filter {
            when (it) {
                CallProblem.NO_SOUND_RECEIVED -> silent
                CallProblem.MICROPHONE_SILENT -> micSilentSeen
                CallProblem.NO_PICTURE -> noPictureSeen
                CallProblem.PICTURE_FROZEN -> frozenSeen || (flow?.freezeCount ?: 0) > 0
                CallProblem.PICTURE_BLACK -> blackSeconds > 0
                CallProblem.LOSS_RECEIVING -> lossIn >= LOSS_FAIR
                CallProblem.LOSS_SENDING -> ownSoundLostSeen || (lossOut ?: 0f) >= LOSS_FAIR
                CallProblem.DELAY -> (rtt ?: 0f) > RTT_POOR
            }
        }
        val oneWayDelayMs = rtt?.let { it / 2f + stats.jitterMs + DEVICE_DELAY_MS }
        val estimatedScore = if (stats.packetsRecv == 0 || CallProblem.NO_SOUND_RECEIVED in problems) null
        else EModel.estimate(
            codec = stats.audioCodec,
            payloadKbps = maxAvgPayloadKbps,
            lossPercent = lossIn,
            oneWayDelayMs = oneWayDelayMs,
        )
        return CallQualitySummary(
            seconds = seconds,
            youHear = when {
                silent && silentTotal * 4 >= seconds -> QualityGrade.POOR
                silent -> worse(worse(QualityGrade.FAIR, byLoss(lossIn)), byDelay(rtt))
                stats.packetsRecv == 0 -> QualityGrade.UNKNOWN
                else -> worse(byLoss(lossIn), byDelay(rtt))
            },
            theyHear = when {
                micSilentSeen || ownSoundLostSeen -> QualityGrade.POOR
                lossOut == null -> QualityGrade.UNKNOWN
                else -> worse(byLoss(lossOut), byDelay(rtt)).ifReported(stats.farReportAgeMs)
            },
            youSee = if (pictureSeconds == 0) null else byLoss(badShare),
            theySee = when {
                !sentVideo -> null
                videoLossOutCount == 0 -> QualityGrade.UNKNOWN
                else -> byLoss((videoLossOutSum / videoLossOutCount).toFloat()).ifReported(videoReportAgeMs)
            },
            problems = problems,
            audioCodec = stats.audioCodec,
            videoCodec = videoCodec,
            encryption = stats.encryption,
            lossReceivedPercent = lossIn,
            lossSentPercent = lossOut,
            roundTripMs = rtt?.toInt(),
            silentSeconds = silentTotal,
            freezes = flow?.freezeCount ?: 0,
            frozenMs = flow?.frozenMs ?: 0L,
            longestFreezeMs = flow?.longestFreezeMs ?: 0L,
            blackSeconds = blackSeconds,
            estimatedScore = estimatedScore,
        )
    }

    private fun fresh(ageMs: Long?) = ageMs != null && ageMs <= FAR_REPORT_STALE_MS

    /** Nobody can vouch for "good" once the other side's reports have stopped. */
    private fun QualityGrade.ifReported(ageMs: Long?) =
        if (this == QualityGrade.GOOD && !fresh(ageMs)) QualityGrade.UNKNOWN else this

    private fun byLoss(percent: Float) = when {
        percent >= LOSS_POOR -> QualityGrade.POOR
        percent >= LOSS_FAIR -> QualityGrade.FAIR
        else -> QualityGrade.GOOD
    }

    private fun byDelay(rttMs: Float?) = when {
        rttMs == null || rttMs <= RTT_FAIR -> QualityGrade.GOOD
        rttMs <= RTT_POOR -> QualityGrade.FAIR
        else -> QualityGrade.POOR
    }

    private fun worse(a: QualityGrade, b: QualityGrade) = if (a > b) a else b

    private companion object {
        const val WINDOW = 4
        const val SILENT_AFTER_S = 5
        const val REPORTS_TO_TRUST = 3
        const val REPORTS_STOPPED_AFTER_S = 15
        const val LOSS_FAIR = 2f
        const val LOSS_POOR = 8f
        const val RTT_FAIR = 200f
        const val RTT_POOR = 300f
        const val RATE_WINDOW_S = 5
        const val RTP_HEADER_BYTES = 12L
        const val DEVICE_DELAY_MS = 30f
    }
}
