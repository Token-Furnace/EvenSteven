package org.evensteven.phone.spamlist

import org.evensteven.phone.screening.CallerCountry
import org.evensteven.phone.screening.CountryGroup

/** One suggested offer as placed under a country, with its coverage marker. */
internal data class OfferPlacement(
    val offer: SpamListOffer,
    /** True only for the Canada copy of a US list with counted Canadian entries. */
    val limitedCanada: Boolean = false,
)

internal data class CountryPlacements(val iso: String, val offers: List<OfferPlacement>)

internal data class ContinentPlacements(val group: CountryGroup, val countries: List<CountryPlacements>) {
    /** A list shown under two countries is still one list. */
    val listCount: Int get() = countries.flatMap { it.offers }.distinctBy { it.offer.url }.size
}

/**
 * Primary ISO country for an offer, from its calling-code field. "+1" reads
 * as the United States (Canada is added separately by counted coverage);
 * a calling code shared by several countries, or unknown, groups nowhere.
 */
internal fun primaryIsoFor(offer: SpamListOffer): String? {
    val code = offer.countryCode ?: return null
    if (code == "1") return "US"
    return CallerCountry.all.filter { CallerCountry.callingCode(it) == code }.singleOrNull()
}

/**
 * Suggested offers grouped continent -> country for drill-down browsing
 * (#958). Classification follows ACTUAL COVERAGE: +1 offers with counted
 * Canadian entries appear under both the US (primary) and Canada (marked
 * limited). Empty continents/countries are omitted entirely.
 */
internal fun groupOffers(offers: List<SpamListOffer>): List<ContinentPlacements> {
    val byCountry = mutableMapOf<String, MutableList<OfferPlacement>>()
    for (offer in offers) {
        val primary = primaryIsoFor(offer) ?: continue
        byCountry.getOrPut(primary) { mutableListOf() } += OfferPlacement(offer)
        if (offer.countryCode == "1" && (offer.canadianNumbers ?: 0) > 0) {
            byCountry.getOrPut("CA") { mutableListOf() } += OfferPlacement(offer, limitedCanada = true)
        }
    }
    return CountryGroup.entries.mapNotNull { group ->
        val countries = group.countries.mapNotNull { iso ->
            byCountry[iso]?.takeIf { it.isNotEmpty() }?.let { CountryPlacements(iso, it) }
        }.sortedBy { it.iso }
        if (countries.isEmpty()) null else ContinentPlacements(group, countries)
    }
}
