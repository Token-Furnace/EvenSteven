package org.evensteven.phone.sip

/**
 * Holes in captured audio: runs of exact digital zero with sound on both sides.
 *
 * A live microphone has a noise floor, so exact zeros in the middle of sound
 * mean something between the microphone and the app wrote silence. On a
 * Bluetooth headset one such writer is packet loss concealment of mSBC frames
 * (7.5 ms each): Android's software decoder writes zeros when too many are
 * lost (system/stack/btm/btm_sco_hci.cc). Phones that decode SCO in the
 * controller or DSP may conceal differently, and a headset noise gate or a
 * mute also makes zeros. So this is evidence to compare with a good link, not
 * a verdict.
 */
object CaptureGaps {

    /** Just under one mSBC/CVSD eSCO interval of 7.5 ms. */
    const val MIN_GAP_MS: Int = 7

    data class Summary(val gaps: Int, val gapMs: Int, val longestMs: Int)

    fun analyze(samples: ShortArray, count: Int, rateHz: Int): Summary {
        val minLength = rateHz * MIN_GAP_MS / 1000
        var gaps = 0
        var total = 0
        var longest = 0
        var run = 0
        var heardSound = false
        for (i in 0 until minOf(count, samples.size)) {
            if (samples[i].toInt() == 0) {
                run++
                continue
            }
            if (heardSound && run >= minLength) {
                gaps++
                total += run
                if (run > longest) longest = run
            }
            run = 0
            heardSound = true
        }
        fun ms(frames: Int) = (frames * 1000L / rateHz).toInt()
        return Summary(gaps, ms(total), ms(longest))
    }
}
