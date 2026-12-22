package org.evensteven.phone.ring

/**
 * #844: when and whether the incoming-call vibration may (re)start.
 *
 * The SIP stack can cancel the app's vibration while processing the very
 * INVITE that started it (S20 evidence: a vibration starts before our
 * `ring_decision`, then `Canceling vibration` / CANCELLED_BY_USER ~10 ms
 * later, while our controller only stops at call end). The fix is to start
 * after that window and re-assert while the same call still rings.
 *
 * Pure JVM so the token/latch/policy matrix is unit-testable.
 */
object VibrationReassert {

    /**
     * The first start waits out the library's own INVITE vibration handling.
     * The observed cancel lands ~10 ms after the decision; 150 ms is a safe
     * margin that is still imperceptible for a ring.
     */
    const val INITIAL_DELAY_MS = 150L

    /**
     * Re-assert points while the same call keeps ringing. Restarting the
     * waveform at this cadence is acceptable and is the only portable way
     * (no vibrator state API before Android 12).
     */
    val DELAYS_MS = longArrayOf(INITIAL_DELAY_MS, 1200L, 2500L)

    /**
     * Whether a scheduled vibration tick may run.
     *
     * Every condition is a hard gate: the tick was scheduled for
     * [scheduledOwner] and the call must still be that owner, not silenced by
     * the user/platform, not taken over by the lab WAV engine, and the policy
     * must still want vibration. A silenced call can therefore never
     * re-vibrate.
     */
    fun canVibrate(
        scheduledOwner: String,
        owner: String?,
        silencedOwner: String?,
        labWavRingEngineActive: Boolean,
        policyWantsVibration: Boolean,
    ): Boolean =
        policyWantsVibration &&
            owner == scheduledOwner &&
            silencedOwner != scheduledOwner &&
            !labWavRingEngineActive
}
