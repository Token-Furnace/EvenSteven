package org.evensteven.phone.sip

import org.evensteven.phone.model.AudioRoute

/**
 * Pure Bluetooth-route retry policy for delayed route settlement: when a Bluetooth
 * playback request finds no device (pairing/SCO still settling), the engine refreshes
 * the sound-device list at most once per [REFRESH_INTERVAL_MS] and schedules exactly one
 * delayed retry.
 *
 * Kept free of Core/Call/SDK and Android types so it can be unit-tested without a
 * running SDK (same shape as [SipAudioDevicePolicy]).
 *
 * How the engine call sites decompose onto this policy:
 * - [shouldRefresh] answers "may the sound-device refresh run now?" for the refresh
 *   gate. The gate itself (route == BLUETOOTH && no playback device selected) and the
 *   reload/reselect stay engine-side.
 * - [retryDelayMs] is the exact delayed-retry delay the engine posted before
 *   extraction: the remainder of one refresh interval since the last refresh, floored
 *   at 0. There is deliberately NO upper clamp, so a backwards clock skew (nowMs <
 *   lastRefreshMs) keeps the old behaviour (full interval plus the skew).
 * - [shouldScheduleRetry] answers "schedule the delayed retry?" for route/mayRetry
 *   eligibility only. The engine computes [keyActive] at the call site as
 *   `key != null && call != null && key !in endedKeys && currentCallKey == key`
 *   (its core/Android reads stay engine-side) and passes it in; the executed retry,
 *   its re-guards and the cancel-on-new-request stay engine-side too.
 */
object BluetoothRetryPolicy {

    /** Minimum spacing between sound-device refreshes for a Bluetooth request. */
    const val REFRESH_INTERVAL_MS: Long = 1500L

    /**
     * True when a refresh may run now: never refreshed yet, or the interval has
     * elapsed since [lastRefreshMs]. A backwards clock skew (nowMs < lastRefreshMs)
     * never refreshes, exactly as before.
     */
    fun shouldRefresh(nowMs: Long, lastRefreshMs: Long?): Boolean =
        lastRefreshMs == null || nowMs - lastRefreshMs >= REFRESH_INTERVAL_MS

    /**
     * Delayed-retry delay in ms: the remainder of [REFRESH_INTERVAL_MS] since
     * [lastRefreshMs], floored at 0. A null last refresh counts as 0, and the delay is
     * NOT clamped above: [lastRefreshMs] after [nowMs] (backwards skew) yields the full
     * interval plus the skew, preserving the pre-extraction postDelayed value exactly.
     */
    fun retryDelayMs(nowMs: Long, lastRefreshMs: Long?): Long =
        (REFRESH_INTERVAL_MS - (nowMs - (lastRefreshMs ?: 0L))).coerceAtLeast(0L)

    /**
     * Whether the delayed Bluetooth retry should be scheduled: a retry is allowed,
     * the requested route is Bluetooth, and the call-side eligibility [keyActive]
     * holds (computed by the engine at the call site; see class KDoc).
     */
    fun shouldScheduleRetry(route: AudioRoute, mayRetry: Boolean, keyActive: Boolean): Boolean =
        mayRetry && route == AudioRoute.BLUETOOTH && keyActive
}
