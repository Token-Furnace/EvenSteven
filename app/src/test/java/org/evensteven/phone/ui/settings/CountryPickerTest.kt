package org.evensteven.phone.ui.settings

import androidx.compose.ui.state.ToggleableState
import org.evensteven.phone.screening.CallerCountry
import org.evensteven.phone.screening.CountryGroup
import org.junit.Assert.assertEquals
import org.junit.Test

class CountryPickerTest {
    @Test fun `everywhere is stored as no restriction`() {
        val everywhere = CountryChoice.fromStored(emptySet(), false, emptySet())
        assertEquals(CallerCountry.all, everywhere.countries)
        assertEquals(emptySet<String>(), everywhere.storedCountries)
        assertEquals(CANADA_AND_US, everywhere.copy(countries = CANADA_AND_US).storedCountries)
    }

    @Test fun `my country preset appears only outside Canada and the US`() {
        assertEquals(3, countryPresets("CA").size)
        assertEquals(setOf("DE"), countryPresets("DE")[1])
        assertEquals(3, countryPresets(null).size)
    }

    @Test fun `select all and clear all reach only what a search shows`() {
        val names = mapOf("JM" to "Jamaica", "CA" to "Canada", "CM" to "Cameroon")
        assertEquals(setOf("JM"), shownCountries(names, " jamai "))
        assertEquals(names.keys, shownCountries(names, ""))
        assertEquals(emptySet<String>(), shownCountries(names, "zzz"))
    }

    @Test fun `continent box has three states`() {
        assertEquals(ToggleableState.Off, groupState(CountryGroup.EUROPE, CANADA_AND_US))
        assertEquals(ToggleableState.Indeterminate, groupState(CountryGroup.NORTH_AMERICA, CANADA_AND_US))
        assertEquals(ToggleableState.On, groupState(CountryGroup.EUROPE, CallerCountry.all))
    }
}
