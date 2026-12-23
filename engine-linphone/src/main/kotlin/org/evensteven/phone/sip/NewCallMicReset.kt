package org.evensteven.phone.sip

/** True when call [key] is the only live call and a mute from an earlier call is still on (#845). */
internal fun needsMicReset(key: String, callKeys: Set<String>, micEnabled: Boolean): Boolean =
    !micEnabled && callKeys.all { it == key }

/**
 * True when a new call [key] should re-enable the mic. A deliberate mute
 * requested for [key] (e.g. pre-answer mute on an incoming call) wins over the
 * stale-mute reset; live ended keys must be excluded by the caller.
 */
internal fun shouldResetMicForNewCall(
    key: String,
    liveCallKeys: Set<String>,
    micEnabled: Boolean,
    muteRequestedForKeys: Set<String>,
): Boolean = key !in muteRequestedForKeys && needsMicReset(key, liveCallKeys, micEnabled)
