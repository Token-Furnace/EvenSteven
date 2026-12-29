package org.evensteven.phone.data

import org.evensteven.phone.screening.RecentlyDialled

internal data class DialledNumber(val number: String, val region: String?)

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
    simNumbers: () -> List<DialledNumber>,
    simHistoryAllowed: Boolean,
    region: String? = null,
    appSimNumbers: () -> List<String> = { emptyList() },
): Boolean {
    // SIP history and old private records have no trusted country.
    fun withoutRegion(numbers: List<String>) =
        numbers.any { RecentlyDialled.sameNumber(it, number, region, dialledRegion = null) }
    if (withoutRegion(sipNumbers())) return true
    if (!simHistoryAllowed) return withoutRegion(appSimNumbers())
    return simNumbers().any { RecentlyDialled.sameNumber(it.number, number, region, it.region) }
}
