package org.evensteven.phone.ui.seam

/** One continent's countries in the drill-down grouping (unM49 pre-resolved app-side). */
data class SeamContinentPlacements(
    val groupName: String,
    val groupUnM49: String,
    val listCount: Int,
    val countries: List<SeamCountryPlacements>,
)
