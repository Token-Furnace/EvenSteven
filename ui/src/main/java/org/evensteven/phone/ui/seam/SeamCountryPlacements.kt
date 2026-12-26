package org.evensteven.phone.ui.seam

/** One country's offers in the drill-down grouping. */
data class SeamCountryPlacements(val iso: String, val offers: List<SeamOfferPlacement>)
