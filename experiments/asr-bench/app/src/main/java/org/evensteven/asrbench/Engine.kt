package org.evensteven.asrbench

import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject

const val RATE = 16_000
const val CHUNK = 320 // 20 ms

fun now() = SystemClock.elapsedRealtimeNanos() / 1e6

/** What one engine produced for one file. Times are elapsedRealtime milliseconds. */
class Capture {
    val finals = ArrayList<String>()
    var partial = ""
    var firstTextAt = -1.0
    var lastChangeAt = -1.0
    var lastFinalAt = -1.0
    var busyMs = -1.0
    var maxLagMs = 0.0
    val errors = JSONArray()
    val notes = JSONObject()

    @Synchronized fun onPartial(t: String) {
        if (t.isBlank() || t == partial) return
        val at = now(); if (firstTextAt < 0) firstTextAt = at
        partial = t; lastChangeAt = at
    }

    @Synchronized fun onFinal(t: String) {
        if (t.isBlank()) return
        val at = now(); if (firstTextAt < 0) firstTextAt = at
        finals += t.trim(); partial = ""; lastChangeAt = at; lastFinalAt = at
    }

    @Synchronized fun error(e: String) { errors.put(e) }

    /** Unfinished partial text counts, and `unfinalized` in the notes says so. */
    @Synchronized fun text(): String {
        if (partial.isNotBlank()) notes.put("unfinalized", partial)
        return (finals + listOf(partial)).filter { it.isNotBlank() }.joinToString(" ")
    }
}

interface Engine {
    /** Where the work runs, as far as this app can prove it. */
    val hardware: String
    val finalMeans: String
    fun load(info: JSONObject)
    /** Feeds [clip]; must return after the last result. */
    fun run(clip: Clip, cap: Capture)
    fun close() {}
}

class Clip(val name: String, val pcm: ShortArray) {
    val seconds get() = pcm.size / RATE.toDouble()
    fun floats(from: Int = 0, n: Int = pcm.size) = FloatArray(n) { if (from + it < pcm.size) pcm[from + it] / 32768f else 0f }

    /** Sample index after the last 20 ms frame within 35 dB of the loudest frame; -1 = no speech. */
    val speechEnd: Int = run {
        val e = (0 until pcm.size / CHUNK).map { f ->
            var s = 0.0; for (i in 0 until CHUNK) { val v = pcm[f * CHUNK + i].toDouble(); s += v * v }; s / CHUNK
        }
        val max = e.maxOrNull() ?: 0.0
        if (max <= 0.0) -1 else (e.indexOfLast { it > max / 3162.0 } + 1) * CHUNK
    }

    /** Wall time when the speech ended, set while feeding. */
    @Volatile var speechEndAt = -1.0
    @Volatile var startedAt = -1.0

    /**
     * Real-time feed: 20 ms chunks, then [tailMs] of digital silence, as in a call where the
     * line stays open. Lag is how far a slow engine fell behind the clock.
     */
    fun feed(cap: Capture, tailMs: Int = 1500, sink: (from: Int, n: Int) -> Unit) {
        val t0 = now(); startedAt = t0
        val total = pcm.size + tailMs * RATE / 1000
        var i = 0
        while (i < total) {
            val due = t0 + (i + CHUNK) * 1000.0 / RATE // a chunk exists only once it was spoken
            val wait = due - now()
            if (wait > 0) SystemClock.sleep(wait.toLong()) else cap.maxLagMs = maxOf(cap.maxLagMs, -wait)
            if (speechEndAt < 0 && speechEnd >= 0 && i + CHUNK >= speechEnd) speechEndAt = t0 + speechEnd * 1000.0 / RATE
            sink(i, CHUNK)
            i += CHUNK
        }
    }

    fun bytes(from: Int, n: Int) = ByteArray(n * 2).also { b ->
        for (k in 0 until n) if (from + k < pcm.size) {
            val v = pcm[from + k].toInt(); b[2 * k] = v.toByte(); b[2 * k + 1] = (v shr 8).toByte()
        }
    }
}
