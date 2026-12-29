package org.evensteven.phone.service.filetranscription

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** cutIntoPieces (#1471): long recordings are split at the quietest point in the last 5s. */
class WavCuttingTest {

    @Test
    fun shortRecordingStaysOnePiece() {
        val samples = ShortArray(1000) { 100 }
        val pieces = cutIntoPieces(samples, 16_000, 30.0)
        assertEquals(1, pieces.size)
        assertEquals(1000, pieces[0].size)
    }

    @Test
    fun longRecordingIsCutIntoAtMost30SecondPieces() {
        val rate = 16_000
        val samples = ShortArray(rate * 100) { 500 } // 100 s of audio
        val pieces = cutIntoPieces(samples, rate, 30.0)
        val maxSamples = rate * 30
        for (piece in pieces) {
            assertTrue("piece too long: ${piece.size}", piece.size <= maxSamples)
        }
        // Times add up: nothing lost, nothing duplicated.
        assertEquals(samples.size, pieces.sumOf { it.size })
    }

    @Test
    fun pieceDurationsAddUpToTheWhole() {
        val rate = 8_000
        val samples = ShortArray(rate * 50) { 300 } // 50 s, voicemail rate
        val pieces = cutIntoPieces(samples, rate, 30.0)
        var ms = 0L
        for (piece in pieces) ms += (piece.size.toLong() * 1000L / rate)
        val totalMs = samples.size.toLong() * 1000L / rate
        // integer rounding per piece can drift by at most 1ms per piece
        assertTrue("total ms $ms vs $totalMs", kotlin.math.abs(ms - totalMs) <= pieces.size.toLong())
        assertEquals(samples.size, pieces.sumOf { it.size })
    }

    @Test
    fun cutPicksQuietestInLastFiveSecondsNotGlobalQuietest() {
        val rate = 16_000
        val total = rate * 40 // 40s
        val samples = ShortArray(total) { 1000 } // loud everywhere
        // Very quiet spot early at 5s (should NOT be chosen).
        val early = rate * 5
        for (i in early until early + rate / 10) samples[i] = 0
        // Quieter spot at 27s, inside the last 5s before the 30s limit (25s..30s).
        val late = rate * 27
        for (i in late until late + rate / 10) samples[i] = 10
        val pieces = cutIntoPieces(samples, rate, 30.0)
        assertTrue("should split long recording", pieces.size >= 2)
        val cutSeconds = pieces[0].size.toDouble() / rate
        // Must pick near 27s (inside last 5s before limit), not near 5s.
        assertTrue("cut should be in last 5s before limit (>=25s) but was ${cutSeconds}s", cutSeconds >= 24.5)
        assertTrue("cut should be at or before limit (<=30s) but was ${cutSeconds}s", cutSeconds <= 30.0)
        for (p in pieces) assertTrue("piece too long ${p.size}", p.size <= rate * 30)
        assertEquals(total, pieces.sumOf { it.size })
    }
}
