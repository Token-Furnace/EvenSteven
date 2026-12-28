package org.evensteven.phone.data

import org.evensteven.phone.screening.RecentlyDialled

/**
 * True when [number] is among the numbers dialled over SIP or SIM. A read that
 * fails throws: an unknown history must not count as "never dialled" (#957).
 * Without access to the SIM history ([simHistoryAllowed] false) the numbers the
 * app saw being dialled ([appSimNumbers]) count instead; ringing for everybody
 * would switch the rules off for good for these users.
 */
internal fun dialledLately(
    number: String,
    sipNumbers: () -> List<String>,
    simNumbers: () -> List<String>,
    simHistoryAllowed: Boolean,
    region: String? = null,
    appSimNumbers: () -> List<String> = { emptyList() },
): Boolean =
    RecentlyDialled.contains(sipNumbers(), number, region) ||
        RecentlyDialled.contains(if (simHistoryAllowed) simNumbers() else appSimNumbers(), number, region)
