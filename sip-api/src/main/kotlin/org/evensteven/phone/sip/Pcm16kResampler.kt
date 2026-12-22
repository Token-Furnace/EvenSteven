package org.evensteven.phone.sip

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Stateful streaming resampler to (by default) 16 kHz PCM16 mono (#834).
 *
 * Method: windowed-sinc FIR reconstruction evaluated at the exact rational
 * output positions. For a downsampling ratio the sinc kernel cutoff is scaled
 * to `min(inputNyquist, outputNyquist)`, so it doubles as the anti-alias
 * low-pass; for upsampling the kernel cutoff is the input Nyquist, so the
 * interpolation images above it are suppressed by the same windowed kernel.
 * The kernel is a Blackman-windowed sinc spanning
 * [ZERO_CROSSINGS] zero crossings on each side of the evaluation point. Each
 * output is renormalised by the sum of the coefficients actually used, which
 * keeps the passband gain at unity (including the first/last outputs of a
 * call, where the kernel is truncated to the samples available so far).
 *
 * Limits (honest): passband ripple and stopband attenuation are approximate -
 * the Blackman window gives roughly -58 dB sidelobes and a gentle transition
 * band, so energy close to the output Nyquist is attenuated gradually rather
 * than brick-wall. The kernel is truncated at the end of each [process] call:
 * the last outputs of a call cannot see future samples that have not arrived
 * yet (a streaming resampler with no lookahead/flush API cannot do otherwise),
 * so there is a small edge effect over the last kernel half-width of input
 * samples of every call. [reset] clears the phase and the retained history.
 * WER (word-error-rate) acceptance on real speech is the real gate for this
 * resampler, not a laboratory sine measurement.
 *
 * Stateful across calls: the fractional output phase and the last kernel
 * half-width of input history are carried over, so feeding one stream in
 * chunks yields (apart from the end-of-call kernel truncation noted above)
 * the same output sample count as feeding it in one call.
 */
class Pcm16kResampler(
    private val inputRateHz: Int,
    private val outputRateHz: Int = 16000,
) {
    init {
        require(inputRateHz > 0) { "inputRateHz must be positive, was $inputRateHz" }
        require(outputRateHz > 0) { "outputRateHz must be positive, was $outputRateHz" }
    }

    /** True when input and output rates are equal (identity copy per call). */
    val isPassthrough: Boolean = inputRateHz == outputRateHz

    /** Kernel scale: 1 for upsampling, output/input (< 1) for downsampling. */
    private val scale: Double = min(1.0, outputRateHz.toDouble() / inputRateHz.toDouble())

    /** Kernel half-width in input samples: [ZERO_CROSSINGS] sinc lobes per side. */
    private val halfWidth: Int = ceil(ZERO_CROSSINGS / scale).toInt()

    /**
     * Absolute position of the next output sample, scaled by [outputRateHz]:
     * `nextOutputIndex * inputRateHz`. Keeping the phase as an integer
     * numerator avoids cumulative floating-point drift over a long call.
     */
    private var nextOutputPosNumerator: Long = 0L

    /** Total input samples received since construction / last [reset]. */
    private var totalInputSamples: Long = 0L

    /** Tail of the previous call(s), retained for the kernel look-back. */
    private var carry: ShortArray = ShortArray(0)

    /**
     * Per-phase kernel coefficients (#834 emulator overflow fix). The kernel
     * value for tap `i` depends only on the fractional output position
     * `frac = relX - floor(relX)` and the integer tap offset `m = i - floor(relX)`:
     * `d = (frac - m) * scale`. `frac` is `(posNumerator mod outputRateHz) /
     * outputRateHz`, so there are at most `outputRateHz / gcd(in, out)` distinct
     * phases (2 for 8 kHz -> 16 kHz, 3 for 48 kHz -> 16 kHz, 160 for 44.1 kHz ->
     * 16 kHz) and each phase's coefficients are computed once instead of
     * evaluating sin/cos for every tap of every output sample. The inner loop
     * is then transcendental-free.
     *
     * Index of a phase table: `m + halfWidth + 1`, for `m` in
     * `[-halfWidth - 1, halfWidth + 1]` (the clamp at the stream edges can
     * reach one tap beyond the half-width).
     */
    private val phaseKernels = HashMap<Int, DoubleArray>()

    private fun kernelFor(phase: Int): DoubleArray {
        phaseKernels[phase]?.let { return it }
        val frac = phase.toDouble() / outputRateHz.toDouble()
        val table = DoubleArray(2 * halfWidth + 3)
        for (m in -halfWidth - 1..halfWidth + 1) {
            val d = (frac - m) * scale
            table[m + halfWidth + 1] =
                if (abs(d) >= ZERO_CROSSINGS) 0.0 else sinc(d) * blackman(d / ZERO_CROSSINGS)
        }
        phaseKernels[phase] = table
        return table
    }

    /**
     * Resamples [count] samples of [input] starting at [offset] and returns a
     * newly allocated output array (never a view of [input]).
     *
     * The number of outputs is exactly the number of rational output
     * positions `m * inputRateHz / outputRateHz` that fall inside the total
     * input consumed so far, which for a single call from a fresh/reset state
     * is `ceil(count * outputRateHz / inputRateHz)` when the ratio is not an
     * exact integer, and exactly that integer when it is (e.g. 8 kHz -> 16 kHz
     * doubles, 48 kHz -> 16 kHz divides by three).
     */
    fun process(input: ShortArray, offset: Int = 0, count: Int = input.size - offset): ShortArray {
        require(offset >= 0 && offset <= input.size) { "offset $offset out of bounds for size ${input.size}" }
        require(count >= 0 && offset + count <= input.size) {
            "count $count at offset $offset out of bounds for size ${input.size}"
        }
        if (count == 0) return ShortArray(0)
        if (isPassthrough) {
            return input.copyOfRange(offset, offset + count)
        }

        val totalBefore = totalInputSamples
        val carryStartAbs = totalBefore - carry.size
        val combined = ShortArray(carry.size + count)
        if (carry.isNotEmpty()) {
            System.arraycopy(carry, 0, combined, 0, carry.size)
        }
        System.arraycopy(input, offset, combined, carry.size, count)
        val totalAfter = totalBefore + count

        // Outputs whose positions fall in [nextOutputPos, totalAfter).
        val limitNumerator = totalAfter * outputRateHz.toLong() - nextOutputPosNumerator
        val outputCount = if (limitNumerator <= 0L) {
            0
        } else {
            ((limitNumerator - 1L) / inputRateHz.toLong() + 1L).toInt()
        }
        val out = ShortArray(outputCount)
        var lastPhase = -1
        var lastKernel: DoubleArray? = null
        for (j in 0 until outputCount) {
            val posNumerator = nextOutputPosNumerator + j.toLong() * inputRateHz.toLong()
            val relX = posNumerator.toDouble() / outputRateHz.toDouble() - carryStartAbs.toDouble()
            val phase = (posNumerator % outputRateHz.toLong()).toInt()
            val kernel = if (phase == lastPhase) {
                lastKernel!!
            } else {
                kernelFor(phase).also { lastPhase = phase; lastKernel = it }
            }
            val k = floor(relX).toInt()
            val iStart = maxOf(0, ceil(relX - halfWidth).toInt())
            val iEnd = minOf(combined.size - 1, floor(relX + halfWidth).toInt())
            var sum = 0.0
            var coeffSum = 0.0
            for (i in iStart..iEnd) {
                val coeff = kernel[i - k + halfWidth + 1]
                if (coeff == 0.0) continue
                sum += combined[i] * coeff
                coeffSum += coeff
            }
            val value = if (coeffSum == 0.0) 0.0 else sum / coeffSum
            out[j] = value.roundToInt().coerceIn(-32768, 32767).toShort()
        }

        nextOutputPosNumerator += outputCount.toLong() * inputRateHz.toLong()
        totalInputSamples = totalAfter
        val keep = minOf(combined.size, halfWidth + 4)
        carry = if (keep <= 0) ShortArray(0) else combined.copyOfRange(combined.size - keep, combined.size)
        return out
    }

    /** Clears the output phase and retained history; the next call starts fresh. */
    fun reset() {
        nextOutputPosNumerator = 0L
        totalInputSamples = 0L
        carry = ShortArray(0)
    }

    private fun sinc(x: Double): Double =
        if (x == 0.0) 1.0 else sin(PI * x) / (PI * x)

    /** Blackman window on (-1, 1): 1 at 0, 0 at |u| >= 1. */
    private fun blackman(u: Double): Double =
        0.42 + 0.5 * cos(PI * u) + 0.08 * cos(2.0 * PI * u)

    private companion object {
        /** Sinc zero crossings on each side of the kernel centre. */
        const val ZERO_CROSSINGS: Double = 12.0
    }
}
