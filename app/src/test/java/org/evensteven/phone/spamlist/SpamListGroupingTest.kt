package org.evensteven.phone.spamlist

import org.evensteven.phone.screening.CountryGroup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Drill-down grouping (#958): continent -> country, coverage-based CA duplication. */
class SpamListGroupingTest {

    private fun offer(name: String, code: String?, ca: Int? = null) =
        SpamListOffer(name, "https://example.org/$name.txt", "https://example.org/", countryCode = code, canadianNumbers = ca)

    private fun grouped(vararg offers: SpamListOffer) = groupOffers(offers.toList())

    @Test fun usListWithCountedCanadianAppearsInBoth() {
        val groups = grouped(offer("CallShieldLike", "1", ca = 157))
        val na = groups.single()
        assertEquals(CountryGroup.NORTH_AMERICA, na.group)
        assertEquals(listOf("CA", "US"), na.countries.map { it.iso })
        val us = na.countries.first { it.iso == "US" }.offers.single()
        val ca = na.countries.first { it.iso == "CA" }.offers.single()
        assertEquals(false, us.limitedCanada)
        assertEquals(true, ca.limitedCanada)
        assertEquals(us.offer.url, ca.offer.url)
    }

    @Test fun usListWithZeroCanadianIsUsOnly() {
        val groups = grouped(offer("Teleph0neLike", "1", ca = 0))
        val countries = groups.single().countries
        assertEquals(listOf("US"), countries.map { it.iso })
    }

    @Test fun nonNanpSingleCountry() {
        val groups = grouped(offer("OpenLike", "57"), offer("ChileLike", "56"), offer("ParaguayLike", "595"))
        assertEquals(listOf(CountryGroup.SOUTH_AMERICA), groups.map { it.group })
        val south = groups.single()
        assertEquals(listOf("CL", "CO", "PY"), south.countries.map { it.iso })
    }

    @Test fun unknownCallingCodeIsUngrouped() {
        assertTrue(grouped(offer("Mystery", "999")).isEmpty())
        assertTrue(grouped(offer("NoCode", null)).isEmpty())
    }

    @Test fun emptyInputAndEmptyGroupsOmitted() {
        assertTrue(groupOffers(emptyList()).isEmpty())
    }
}
