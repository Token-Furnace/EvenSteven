package org.evensteven.phone.service.npu

import java.security.MessageDigest
import org.evensteven.phone.service.filetranscription.WavAudio
import org.evensteven.phone.service.npucaption.NpuModelPack

/**
 * The timed test that decides the CPU route (#1543): the phone is measured, not
 * looked up by model name. Two people speaking at once is the hardest a call
 * gets, so the clip is decoded on two streams together. The figure is the
 * "load": processing time divided by the length of the clip, 0.5 meaning half
 * a second of work for each second of the call.
 *
 * The best of [ROUNDS] rounds counts, because anything else the phone does can
 * only make a round slower. No android types: the engine, the check harness
 * (CaptionCheckMain) and the JVM tests run the same code.
 */
internal object SpeechSpeedTest {

    /**
     * The minimum is a Galaxy S20, and an S20 must always pass (owner
     * decision, #1543). On 28 December 2026 a Galaxy S20 FE measured 0.33
     * twice, then 0.55 and 0.48 as it warmed up; a slower phone, the OnePlus
     * Nord N10, measured 0.63 and 0.67 when cool. The limit lies between the
     * slowest S20 test and the fastest OnePlus test. That gap is small, so a
     * narrow miss is not final, see [clearlyTooSlow]. Table:
     * docs/TRANSCRIPTION-ENGINE-MATRIX.md.
     */
    const val MAX_LOAD = 0.6

    /** Goes up when the clip, the rounds or the way of measuring change: old results no longer count. */
    const val VERSION = 1

    const val ROUNDS = 3

    /** A round this far over the limit is not bad luck: stop there, on a slow phone the rest takes minutes. */
    const val GIVE_UP_FACTOR = 1.3

    /** What a call sends at a time: one step of the model. */
    const val CHUNK_MS = 1_120

    /**
     * 9.7 s of computer speech, nobody's voice: made with flite (voice "slt") by
     * `ffmpeg -f lavfi -i flite=textfile=TEXT:voice=slt -ar 16000 -ac 1`.
     */
    const val CLIP_ASSET = "captions/speed-test-clip.wav"

    /** Words of the clip any working engine gets right; numbers are left out, they may come back as digits. */
    val CLIP_WORDS = listOf(
        "short", "test", "speech", "phone", "weather", "clear", "today", "train", "leaves", "station", "blue", "folder",
    )

    interface Stream {
        /** Takes one chunk and decodes all that is ready. */
        fun decode(samples: FloatArray, rateHz: Int)
        fun text(): String
        fun release()
    }

    data class Measured(val loads: List<Double>, val text: String) {
        val load: Double get() = loads.min()

        /** The engine really worked on the speech; a fast engine that hears nothing has not passed. */
        val understood: Boolean get() = understood(text)
        fun fastEnough(limit: Double = MAX_LOAD): Boolean = load <= limit
    }

    /** So far over the limit that a second test would not change it. */
    fun clearlyTooSlow(load: Double, limit: Double = MAX_LOAD): Boolean = load > GIVE_UP_FACTOR * limit

    fun understood(text: String): Boolean {
        val heard = text.lowercase().split(Regex("[^a-z]+")).toSet()
        return CLIP_WORDS.count { it in heard } * 3 >= CLIP_WORDS.size * 2
    }

    /** Null when [cancelled] became true: a call goes first. */
    fun measure(
        clip: WavAudio,
        newStream: () -> Stream,
        nowNs: () -> Long = System::nanoTime,
        limit: Double = MAX_LOAD,
        cancelled: () -> Boolean = { false },
    ): Measured? {
        val step = CHUNK_MS * clip.rateHz / 1000
        val chunks = clip.samples.indices.step(step).map { at ->
            FloatArray(minOf(step, clip.samples.size - at)) { clip.samples[at + it] / 32768.0f }
        }
        val clipNs = clip.samples.size * 1_000_000_000.0 / clip.rateHz
        val loads = mutableListOf<Double>()
        var text = ""

        /** One round; false when cancelled. */
        fun round(pieces: List<FloatArray>, timed: Boolean): Boolean {
            val sides = List(2) { newStream() }
            try {
                val startedNs = nowNs()
                for (piece in pieces) {
                    if (cancelled()) return false
                    sides.forEach { it.decode(piece, clip.rateHz) }
                    if (timed && clearlyTooSlow((nowNs() - startedNs) / clipNs, limit)) break
                }
                if (timed) {
                    loads += (nowNs() - startedNs) / clipNs
                    text = sides.first().text()
                }
                return true
            } finally {
                sides.forEach { it.release() }
            }
        }

        // The first steps fill caches and wake the fast cores; they are not timed.
        if (!round(chunks.take(2), timed = false)) return null
        repeat(ROUNDS) {
            if (!round(chunks, timed = true)) return null
            if (clearlyTooSlow(loads.last(), limit)) return Measured(loads, text)
        }
        return Measured(loads, text)
    }

    /**
     * What a stored result belongs to besides the phone's software and the app
     * version: this model, this test and this limit. A change of any of them
     * is a new question, so the phone is tested again.
     */
    fun subject(pack: NpuModelPack, limit: Double = MAX_LOAD): String {
        val files = pack.files.joinToString { it.sha256 }
        val digest = MessageDigest.getInstance("SHA-256").digest(files.toByteArray(Charsets.UTF_8))
        return "${pack.id}|${digest.joinToString("") { "%02x".format(it) }}|$VERSION|$limit"
    }

    /**
     * Android keeps processes nobody looks at on the small cores. A time taken
     * there says nothing about the phone. [cpuset] is /proc/self/cpuset.
     */
    fun onSmallCoresOnly(cpuset: String?): Boolean =
        cpuset?.trim().orEmpty().let { it.endsWith("background") || it.endsWith("restricted") }
}
