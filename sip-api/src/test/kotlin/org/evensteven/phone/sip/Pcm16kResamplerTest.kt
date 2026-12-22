package org.evensteven.phone.sip

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pins the windowed-sinc resampler (#834 slice E): exact integer-ratio
 * lengths, dominant-frequency/amplitude preservation, anti-alias stopband
 * behaviour, generic-ratio counts and reset semantics.
 */
class Pcm16kResamplerTest {

    private fun sine(count: Int, sampleRateHz: Int, freqHz: Double, amplitude: Int = 10000): ShortArray =
        ShortArray(count) { i ->
            (sin(2.0 * PI * freqHz * i / sampleRateHz) * amplitude)
                .toInt().coerceIn(-32768, 32767).toShort()
        }

    /** Single-frequency magnitude; for a pure sine of amplitude A it is ~A*N/2 at the sine's frequency. */
    private fun goertzelMagnitude(samples: ShortArray, freqHz: Double, sampleRateHz: Int): Double {
        var re = 0.0
        var im = 0.0
        for (i in samples.indices) {
            val angle = 2.0 * PI * freqHz * i / sampleRateHz
            re += samples[i] * cos(angle)
            im -= samples[i] * sin(angle)
        }
        return sqrt(re * re + im * im)
    }

    private fun estimatedAmplitude(samples: ShortArray, freqHz: Double, sampleRateHz: Int): Double =
        2.0 * goertzelMagnitude(samples, freqHz, sampleRateHz) / samples.size

    /** Peak absolute value over the middle 80% (skips kernel-truncation edges). */
    private fun middlePeak(samples: ShortArray): Int {
        val from = samples.size / 10
        val to = samples.size - from
        var peak = 0
        for (i in from until to) {
            val v = kotlin.math.abs(samples[i].toInt())
            if (v > peak) peak = v
        }
        return peak
    }

    @Test
    fun passthrough16kIsIdenticalCopy() {
        val input = ShortArray(1600) { (it * 7 % 20000 - 10000).toShort() }
        val resampler = Pcm16kResampler(16000)
        assertTrue(resampler.isPassthrough)
        val out = resampler.process(input)
        assertArrayEquals(input, out)
        assertTrue("passthrough must copy, not alias the input", out !== input)
        // offset/count window is honoured
        assertArrayEquals(
            input.copyOfRange(100, 260),
            resampler.process(input, offset = 100, count = 160),
        )
    }

    @Test
    fun upsample8kDoublesLengthAndKeeps1kHzSine() {
        val input = sine(8000, 8000, 1000.0)
        val out = Pcm16kResampler(8000).process(input)
        assertEquals(16000, out.size)
        val candidates = listOf(250.0, 500.0, 1000.0, 2000.0, 4000.0)
        val dominant = candidates.maxByOrNull { goertzelMagnitude(out, it, 16000) }
        assertEquals(1000.0, dominant ?: 0.0, 0.0)
        val peak = middlePeak(out)
        assertTrue("peak $peak within 10% of 10000", peak in 9000..11000)
        val amp = estimatedAmplitude(out, 1000.0, 16000)
        assertTrue("goertzel amplitude $amp within 10% of 10000", amp in 9000.0..11000.0)
    }

    @Test
    fun downsample48kThirdsLengthKeeps1kHzAndStops15kHz() {
        // 1 kHz passband tone: length count/3, dominant frequency still 1 kHz.
        val oneKhz = sine(48000, 48000, 1000.0)
        val out = Pcm16kResampler(48000).process(oneKhz)
        assertEquals(16000, out.size)
        assertTrue("length within +-2 of count/3", kotlin.math.abs(out.size - 48000 / 3) <= 2)
        val candidates = listOf(250.0, 500.0, 1000.0, 2000.0, 4000.0)
        val dominant = candidates.maxByOrNull { goertzelMagnitude(out, it, 16000) }
        assertEquals(1000.0, dominant ?: 0.0, 0.0)
        val amp = estimatedAmplitude(out, 1000.0, 16000)
        assertTrue("1 kHz amplitude $amp within 10%", amp in 9000.0..11000.0)

        // Anti-alias check with a documented threshold: a pure 15 kHz input
        // tone sits above the 8 kHz output Nyquist and would alias to 1 kHz
        // without the low-pass. After resampling, the estimated amplitude at
        // both the alias frequency (1 kHz) and at 15 kHz must stay below 5%
        // of the input amplitude (500 of 10000); the Blackman-windowed sinc
        // stopband is far below that, the 5% bound leaves generous margin.
        val fifteenKhz = sine(48000, 48000, 15000.0)
        val filtered = Pcm16kResampler(48000).process(fifteenKhz)
        assertEquals(16000, filtered.size)
        val aliasAmp = estimatedAmplitude(filtered, 1000.0, 16000)
        val nearNyquistAmp = estimatedAmplitude(filtered, 15000.0, 16000)
        assertTrue("alias amplitude $aliasAmp < 500 (5% threshold)", aliasAmp < 500.0)
        assertTrue("15 kHz amplitude $nearNyquistAmp < 500 (5% threshold)", nearNyquistAmp < 500.0)
    }

    @Test
    fun genericRate44100To16kLengthWithinTwo() {
        val input = sine(44100, 44100, 1000.0)
        val out = Pcm16kResampler(44100).process(input)
        val expected = 44100 * 16000 / 44100
        assertTrue("size ${out.size} within +-2 of $expected", kotlin.math.abs(out.size - expected) <= 2)
        // Short values are finite by construction; assert no clipping blow-up
        // and that the 1 kHz tone survives at a sane amplitude.
        val amp = estimatedAmplitude(out, 1000.0, 16000)
        assertTrue("44.1k 1 kHz amplitude $amp within 20%", amp in 8000.0..12000.0)

        val oddCount = sine(10000, 44100, 1000.0)
        val oddOut = Pcm16kResampler(44100).process(oddCount)
        val oddExpected = 10000.0 * 16000.0 / 44100.0
        assertTrue(
            "odd size ${oddOut.size} within +-2 of $oddExpected",
            kotlin.math.abs(oddOut.size - oddExpected) <= 2.0,
        )
    }

    @Test
    fun streamingAcrossCallsKeepsPhaseAndResetClearsState() {
        val input = sine(48000, 48000, 1000.0)
        val streaming = Pcm16kResampler(48000)
        val firstHalf = streaming.process(input.copyOfRange(0, 24000))
        val secondHalf = streaming.process(input.copyOfRange(24000, 48000))
        // Stateful phase: two half calls emit the same total as one full call.
        assertEquals(16000, firstHalf.size + secondHalf.size)

        // reset() clears state: re-processing the same input (even after a
        // partial stream on the same instance) reproduces the fresh result.
        val reused = Pcm16kResampler(48000)
        reused.process(input.copyOfRange(0, 12345))
        reused.reset()
        val afterReset = reused.process(input)
        val fresh = Pcm16kResampler(48000).process(input)
        assertArrayEquals(fresh, afterReset)
    }

    @Test
    fun streamingInSmallChunksKeepsLengthAndAmplitude() {
        val input = sine(48000, 48000, 1000.0)
        val resampler = Pcm16kResampler(48000)
        val out = mutableListOf<Short>()
        var offset = 0
        while (offset < input.size) {
            val n = minOf(160, input.size - offset)
            out.addAll(resampler.process(input, offset = offset, count = n).toList())
            offset += n
        }
        assertTrue("chunked length ${out.size} within +-2 of 16000", kotlin.math.abs(out.size - 16000) <= 2)
        val amp = estimatedAmplitude(out.toShortArray(), 1000.0, 16000)
        assertTrue("chunked 1 kHz amplitude $amp within 15%", amp in 8500.0..11500.0)
    }

    @Test
    fun emptyAndZeroCountCallsReturnEmpty() {
        val resampler = Pcm16kResampler(48000)
        assertEquals(0, resampler.process(ShortArray(0)).size)
        assertEquals(0, resampler.process(sine(100, 48000, 1000.0), offset = 10, count = 0).size)
        // State untouched by the empty calls: a following full call is exact.
        assertEquals(16000, resampler.process(sine(48000, 48000, 1000.0)).size)
    }

    /**
     * The windowed-sinc definition, evaluated independently per output
     * position (no phase table, no streaming carry): the spec the optimized
     * kernel cache must still implement. Whole input in one call.
     */
    private fun referenceWindowedSinc(input: ShortArray, inputRateHz: Int, outputRateHz: Int = 16000): ShortArray {
        val scale = minOf(1.0, outputRateHz.toDouble() / inputRateHz.toDouble())
        val zero = 12.0
        val halfWidth = kotlin.math.ceil(zero / scale).toInt()
        fun sinc(x: Double) = if (x == 0.0) 1.0 else sin(PI * x) / (PI * x)
        fun blackman(u: Double) = 0.42 + 0.5 * cos(PI * u) + 0.08 * cos(2.0 * PI * u)
        val outCount = ((input.size.toLong() * outputRateHz + inputRateHz - 1) / inputRateHz).toInt()
        return ShortArray(outCount) { m ->
            val relX = m.toDouble() * inputRateHz / outputRateHz
            val iStart = maxOf(0, kotlin.math.ceil(relX - halfWidth).toInt())
            val iEnd = minOf(input.size - 1, kotlin.math.floor(relX + halfWidth).toInt())
            var sum = 0.0
            var coeffSum = 0.0
            for (i in iStart..iEnd) {
                val d = (relX - i) * scale
                if (kotlin.math.abs(d) >= zero) continue
                val coeff = sinc(d) * blackman(d / zero)
                sum += input[i] * coeff
                coeffSum += coeff
            }
            (if (coeffSum == 0.0) 0.0 else sum / coeffSum)
                .roundToInt().coerceIn(-32768, 32767).toShort()
        }
    }

    @Test
    fun phaseKernelCacheMatchesTheWindowedSincDefinition() {
        // Deterministic pseudo-speech: mixed tones plus a sawtooth envelope, so
        // every tap contributes.
        val n = 6000
        val input = ShortArray(n) { i ->
            val t = i.toDouble()
            ((sin(2.0 * PI * 440.0 * t / 8000.0) * 3000.0) +
                (sin(2.0 * PI * 1234.0 * t / 8000.0) * 1500.0) +
                ((i % 97) - 48) * 40.0).toInt().coerceIn(-32768, 32767).toShort()
        }
        for (rate in intArrayOf(8000, 11025, 44100, 48000)) {
            val optimized = Pcm16kResampler(rate).process(input)
            val reference = referenceWindowedSinc(input, rate)
            assertTrue(
                "rate $rate: size ${optimized.size} vs reference ${reference.size}",
                kotlin.math.abs(optimized.size - reference.size) <= 1,
            )
            var maxDiff = 0
            for (i in 0 until minOf(optimized.size, reference.size)) {
                maxDiff = maxOf(maxDiff, kotlin.math.abs(optimized[i] - reference[i]))
            }
            assertTrue("rate $rate: max sample difference $maxDiff > 1 LSB", maxDiff <= 1)
        }
    }
}
