package org.evensteven.phone.data

import org.evensteven.phone.screening.RecentlyDialled

/**
 * True when [number] is among the numbers dialled over SIP or SIM. A read that
 * fails throws: an unknown history must not count as "never dialled" (#957).
 * Without permission for the SIM history ([simHistoryAllowed] false) only SIP
 * counts; ringing for that would switch the rules off for good for these users.
 */
internal fun dialledLately(
    number: String,
    sipNumbers: () -> List<String>,
    simNumbers: () -> List<String>,
    simHistoryAllowed: Boolean,
): Boolean =
    RecentlyDialled.contains(sipNumbers(), number) ||
        (simHistoryAllowed && RecentlyDialled.contains(simNumbers(), number))
