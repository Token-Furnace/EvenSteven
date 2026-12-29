package org.evensteven.phone.sip

import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Estimated listening quality from codec, loss and delay. Pure and small: it holds no
 * number, name, address or Call-ID. The result is an estimate on the ITU-T full-band
 * listening-quality scale (1.0 to 4.5), not a measured MOS.
 *
 * ITU-T G.107.2 (03/2023): R = 148 - Idd - Ie,eff  (full-band E-model).
 * (7-10), random packet loss (BurstR = 1): Ie,eff = Ie + (132 - Ie) * Ppl / (Ppl + Bpl).
 * (7-8a) Idd = 0 for Ta <= mT. (7-8b) otherwise, with sT = 1 and mT = 100 ms (default):
 *   Idd = 1.48 * 25 * { (1 + X^6)^(1/6) - 3 * (1 + (X/3)^6)^(1/6) + 2 }, X = log2(Ta / mT)  (7-9).
 * Annex A: Rx = R / 1.48; Rx <= 0 -> 1, Rx >= 100 -> 4.5, else
 *   1 + 0.035 * Rx + Rx * (Rx - 60) * (100 - Rx) * 7e-6.
 */
object EModel {
    /** Full-band base rating (G.107.2). */
    private const val R0 = 148f

    /** Default delay sensitivity class (G.107.2 Table 7-1): mT = 100 ms. */
    private const val MT_MS = 100f

    /** Ie and Bpl for one codec on the full-band scale. Bpl values are measured separately
     *  and will be replaced; the sources here are the published starting points. */
    private data class CodecParams(val ie: Float, val bpl: Float)

    // PCMU/PCMA (G.711): Ie = 0 (narrowband base) + 35.8 (G.113 Appendix IV, NB->WB)
    //   + 19 (G.113 Appendix V, WB->FB) = 54.8. Bpl 4.3 (G.107.2 default equipment class).
    private val G711 = CodecParams(ie = 54.8f, bpl = 4.3f)

    // G.722: Ie,wb 5 (G.113 Table IV.4) + 19 (WB->FB, G.113 Appendix V) = 24.
    // Bpl 5.1 (G.113 Table IV.4, low-complexity PLC).
    private val G722 = CodecParams(ie = 24f, bpl = 5.1f)

    // G.729: Ie,nb 11 (G.113 Table I.4) + 54.8 (NB->FB, as for G.711) = 65.8. Bpl 19.0.
    private val G729 = CodecParams(ie = 65.8f, bpl = 19.0f)

    // Opus Bpl 4.3 (G.107.2 default; no published Opus packet-loss robustness value).
    private const val OPUS_BPL = 4.3f

    // Opus Ie by payload bit rate, straight line between the DAGA 2021 (paper 363, Table 2)
    // full-band points: (13, 37.85), (16, 21.96), (24, 9.82), (32, 2.58), (48, 0.0) kbit/s.
    private val OPUS_IE_POINTS = floatArrayOf(13f, 16f, 24f, 32f, 48f)
    private val OPUS_IE_VALUES = floatArrayOf(37.85f, 21.96f, 9.82f, 2.58f, 0f)

    /**
     * Returns the estimated score 1.0..4.5, or null when the codec has no published value
     * (or, for Opus, the payload bit rate is unknown or under 13 kbit/s). [oneWayDelayMs]
     * null leaves the delay impairment out. Codec names compare without case.
     */
    fun estimate(
        codec: String,
        payloadKbps: Float?,
        lossPercent: Float,
        oneWayDelayMs: Float?,
    ): Float? {
        val params = paramsFor(codec, payloadKbps) ?: return null
        val ppl = lossPercent.coerceIn(0f, 100f)
        // (7-10) Ie,eff = Ie + (132 - Ie) * Ppl / (Ppl + Bpl), random loss (BurstR = 1).
        val ieEff = params.ie + (132f - params.ie) * ppl / (ppl + params.bpl)
        val idd = delayImpairment(oneWayDelayMs)
        val r = R0 - idd - ieEff
        return rToMos(r)
    }

    private fun paramsFor(codec: String, payloadKbps: Float?): CodecParams? {
        val name = codec.trim().lowercase()
        return when (name) {
            "pcmu", "pcma" -> G711
            "g722" -> G722
            "g729" -> G729
            "opus" -> opusParams(payloadKbps)
            else -> null
        }
    }

    private fun opusParams(payloadKbps: Float?): CodecParams? {
        val ie = opusIe(payloadKbps) ?: return null
        return CodecParams(ie = ie, bpl = OPUS_BPL)
    }

    /** Linear interpolation between the DAGA 2021 Table 2 points; null if unknown or < 13. */
    private fun opusIe(payloadKbps: Float?): Float? {
        val kbps = payloadKbps ?: return null
        if (kbps < OPUS_IE_POINTS.first()) return null
        if (kbps >= OPUS_IE_POINTS.last()) return OPUS_IE_VALUES.last()
        for (i in 0 until OPUS_IE_POINTS.size - 1) {
            val lo = OPUS_IE_POINTS[i]
            val hi = OPUS_IE_POINTS[i + 1]
            if (kbps <= hi) {
                val t = (kbps - lo) / (hi - lo)
                return OPUS_IE_VALUES[i] + t * (OPUS_IE_VALUES[i + 1] - OPUS_IE_VALUES[i])
            }
        }
        return OPUS_IE_VALUES.last()
    }

    /**
     * (7-8a)/(7-8b)/(7-9) one-way delay impairment. Null delay leaves Idd out (returns 0).
     * Ta <= mT (100 ms) costs nothing.
     */
    private fun delayImpairment(oneWayDelayMs: Float?): Float {
        val ta = oneWayDelayMs ?: return 0f
        if (ta <= MT_MS) return 0f
        val x = log2((ta / MT_MS).toDouble())
        val x6 = x.pow(6.0)
        val x3 = (x / 3.0).pow(6.0)
        val bracket = (1.0 + x6).pow(1.0 / 6.0) - 3.0 * (1.0 + x3).pow(1.0 / 6.0) + 2.0
        return (1.48 * 25.0 * bracket).toFloat()
    }

    /** Annex A: R to listening-quality MOS on the full-band scale, clamped to 1.0..4.5. */
    private fun rToMos(r: Float): Float {
        val rx = r / 1.48f
        if (rx <= 0f) return 1.0f
        if (rx >= 100f) return 4.5f
        val mos = 1f + 0.035f * rx + rx * (rx - 60f) * (100f - rx) * 7e-6f
        // The polynomial dips below 1 for small Rx: never return less than 1.
        return min(4.5f, max(1.0f, mos))
    }
}
