package org.evensteven.phone.ui.seam

/**
 * Pure mirror of the catalog offer (name/url/terms/license/covers/counts),
 * carried across the seam and between the section's drill-down UI levels.
 */
data class SeamSpamListOffer(
    val name: String,
    val url: String,
    val termsUrl: String,
    val license: String? = null,
    val covers: Int? = null,
    val canadianNumbers: Int? = null,
    val countryCode: String? = null,
    val scopeCountries: Set<String> = emptySet(),
    val verifiedUpdateMs: Long? = null,
    val licenseSummary: Int? = null,
)
