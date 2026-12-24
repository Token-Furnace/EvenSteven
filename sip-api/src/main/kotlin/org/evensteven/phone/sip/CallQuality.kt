package org.evensteven.phone.sip

import java.util.Locale
import org.evensteven.phone.model.SipCallStatsSnapshot
import org.evensteven.phone.model.VideoFlow

enum class QualityGrade { GOOD, FAIR, POOR, UNKNOWN }

/** What went wrong, worst first. Each has one sentence and one piece of advice in the app. */
enum class CallProblem {
    /** No sound packets arrive. */
    NO_SOUND_RECEIVED,
    /** The microphone gives digital silence although the call is not muted. */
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
) {
    /** `key=value` pairs; [decode] ignores keys it does not know, so later versions can add some. */
    fun encode(): String = listOf(
        "s" to seconds, "hear" to youHear, "heard" to theyHear, "see" to youSee, "seen" to theySee,
        "problems" to problems.joinToString(","), "a" to audioCodec, "v" to videoCodec, "enc" to encryption,
        "lossrx" to lossReceivedPercent, "losstx" to lossSentPercent, "rtt" to roundTripMs,
        "silent" to silentSeconds, "freezes" to freezes, "frozen" to frozenMs, "longest" to longestFreezeMs,
        "black" to blackSeconds,
    ).filter { it.second != null }.joinToString(";") { (key, value) ->
        "$key=" + value.toString().filter { it != ';' && it != '=' }
    }

    /** English on purpose: it goes to whoever helps the user. */
    fun report(): String = buildString {
        fun one(value: Float) = String.format(Locale.ROOT, "%.1f", value)
        append("Length: $seconds s\n")
        append("You hear: ${word(youHear)}, they hear: ${word(theyHear)}\n")
        if (youSee != null || theySee != null) {
            append("You see: ${word(youSee)}, they see: ${word(theySee)}\n")
        }
        append("Problems: ${problems.joinToString { it.name.lowercase().replace('_', ' ') }.ifEmpty { "none found" }}\n")
        append("Audio: $audioCodec, lost receiving ${one(lossReceivedPercent)} %, ")
        append("lost sending ${lossSentPercent?.let { one(it) + " %" } ?: "unknown"}\n")
        append("Round trip: ${roundTripMs?.let { "$it ms" } ?: "unknown"}, no sound arriving: $silentSeconds s\n")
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
    private var pictureSeconds = 0
    private var badPictureSeconds = 0
    private var blackSeconds = 0
    private var noPictureSeen = false
    private var frozenSeen = false
    private var sentVideo = false
    private var videoLossOutSum = 0.0
    private var videoLossOutCount = 0
    private var videoCodec = ""
    private var lastFlow: VideoFlow? = null

    /** Call only while media is expected: time on hold is not part of the quality. */
    fun onSample(stats: SipCallStatsSnapshot, picture: VideoHealthState, muted: Boolean) {
        seconds++
        last = stats
        silentNow = if (stats.packetsRecv == lastPackets) silentNow + 1 else 0
        if (silentNow > 0) silentTotal++
        longestSilent = maxOf(longestSilent, silentNow)
        lastPackets = stats.packetsRecv
        val level = stats.micLevelDb
        micSilentNow = if (!muted && level != null && level <= MIC_SILENT_DB) micSilentNow + 1 else 0
        if (micSilentNow >= SILENT_AFTER_S) micSilentSeen = true

        val lossIn = (stats.lossRateRxPercent + stats.lateRatePercent).coerceAtMost(100f)
        lossInSum += lossIn
        // The other side's reports are the only source for what it hears (RFC 3550 section 6.4).
        // A round trip is known only once one of its receiver reports has arrived.
        val rtt = stats.roundTripMs.takeIf { it > 0f }
        val lossOut = stats.lossRateTxPercent.takeIf { rtt != null || it > 0f }
        if (lossOut != null) { lossOutSum += lossOut; lossOutCount++ }
        if (rtt != null) { rttSum += rtt; rttCount++ }

        if (picture != VideoHealthState.NOT_EXPECTED && picture != VideoHealthState.UNSUPPORTED) {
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
                if (rtt != null || it.lossTxPercent > 0f) {
                    videoLossOutSum += it.lossTxPercent
                    videoLossOutCount++
                }
            }
            it.flow?.let { flow -> lastFlow = flow }
        }
        recent.addLast(Sample(lossIn, lossOut, rtt, picture))
        if (recent.size > WINDOW) recent.removeFirst()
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
                CallProblem.LOSS_SENDING -> mostly { s -> (s.lossOut ?: 0f) >= LOSS_POOR }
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
        return CallQualitySummary(
            seconds = seconds,
            youHear = when {
                silent && silentTotal * 4 >= seconds -> QualityGrade.POOR
                silent -> worse(QualityGrade.FAIR, byLoss(lossIn))
                stats.packetsRecv == 0 -> QualityGrade.UNKNOWN
                else -> worse(byLoss(lossIn), byDelay(rtt))
            },
            theyHear = when {
                micSilentSeen -> QualityGrade.POOR
                lossOut == null -> QualityGrade.UNKNOWN
                else -> worse(byLoss(lossOut), byDelay(rtt))
            },
            youSee = if (pictureSeconds == 0) null else byLoss(badShare),
            theySee = when {
                !sentVideo -> null
                videoLossOutCount == 0 -> QualityGrade.UNKNOWN
                else -> byLoss((videoLossOutSum / videoLossOutCount).toFloat())
            },
            problems = CallProblem.entries.filter {
                when (it) {
                    CallProblem.NO_SOUND_RECEIVED -> silent
                    CallProblem.MICROPHONE_SILENT -> micSilentSeen
                    CallProblem.NO_PICTURE -> noPictureSeen
                    CallProblem.PICTURE_FROZEN -> frozenSeen || (flow?.freezeCount ?: 0) > 0
                    CallProblem.PICTURE_BLACK -> blackSeconds > 0
                    CallProblem.LOSS_RECEIVING -> lossIn >= LOSS_FAIR
                    CallProblem.LOSS_SENDING -> (lossOut ?: 0f) >= LOSS_FAIR
                    CallProblem.DELAY -> (rtt ?: 0f) > RTT_POOR
                }
            },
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
        )
    }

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
        const val LOSS_FAIR = 2f
        const val LOSS_POOR = 8f
        const val RTT_FAIR = 200f
        const val RTT_POOR = 300f
        /** The engine reports -120 dB for a signal of nothing but zeros. Real silence is noisier. */
        const val MIC_SILENT_DB = -100f
    }
}
