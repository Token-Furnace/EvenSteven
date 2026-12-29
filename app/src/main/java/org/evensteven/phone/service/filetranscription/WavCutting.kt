package org.evensteven.phone.service.filetranscription

import kotlin.math.sqrt

/**
 * Cuts [samples] ([rateHz] Hz) into pieces of at most [maxSeconds], each cut at the quietest
 * place in the last [searchSeconds] before the limit (#1471, voicemail on the phone's own
 * processor). Pure: no Android, no model, easy to unit test. The returned pieces keep the
 * original sample rate; the caller adds up each piece's duration in ms from samples/rate so
 * word times stay right across the cut.
 */
fun cutIntoPieces(
    samples: ShortArray,
    rateHz: Int,
    maxSeconds: Double,
    searchSeconds: Double = 5.0,
): List<ShortArray> {
    val maxSamples = maxOf(1, (maxSeconds * rateHz).toInt())
    if (samples.size <= maxSamples) return listOf(samples)
    val searchSamples = maxOf(1, (searchSeconds * rateHz).toInt())
    val pieces = mutableListOf<ShortArray>()
    var start = 0
    while (start < samples.size) {
        val remaining = samples.size - start
        if (remaining <= maxSamples) {
            pieces.add(samples.copyOfRange(start, samples.size))
            break
        }
        val limit = start + maxSamples
        val searchFrom = maxOf(start + 1, limit - searchSamples)
        val cut = quietest(samples, searchFrom, limit, rateHz)
        val actualCut = if (cut <= start) limit else cut
        pieces.add(samples.copyOfRange(start, actualCut))
        start = actualCut
    }
    return pieces
}

/** The quietest roughly-100 ms window within [from, to), the place to cut. */
private fun quietest(samples: ShortArray, from: Int, to: Int, rateHz: Int): Int {
    val window = maxOf(1, rateHz / 10) // 100 ms
    if (to - from < window) return from
    var best = from
    var bestRms = Long.MAX_VALUE
    var at = from
    while (at + window <= to) {
        var sum = 0L
        for (i in at until at + window) {
            val v = samples[i].toInt()
            sum += v.toLong() * v.toLong()
        }
        val rms = sum / window
        if (rms < bestRms) {
            bestRms = rms
            best = at
        }
        at += maxOf(1, window / 2)
    }
    // Cut at the end of the quiet window so the silence belongs to the piece boundary.
    val cut = best + window / 2
    return cut.coerceIn(from + 1, to)
}
