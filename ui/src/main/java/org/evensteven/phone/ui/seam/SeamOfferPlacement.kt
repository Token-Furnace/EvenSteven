package org.evensteven.phone.ui.seam

/** One suggested offer as placed under a country, with its coverage marker. */
data class SeamOfferPlacement(val offer: SeamSpamListOffer, val limitedCanada: Boolean = false)
