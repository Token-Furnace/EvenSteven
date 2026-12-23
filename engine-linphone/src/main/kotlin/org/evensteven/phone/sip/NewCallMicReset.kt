package org.evensteven.phone.sip

/** True when call [key] is the only call and a mute from an earlier call is still on (#845). */
internal fun needsMicReset(key: String, callKeys: Set<String>, micEnabled: Boolean): Boolean =
    !micEnabled && callKeys.all { it == key }
