package org.evensteven.phone.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Test

/** Tests for [simSubtitle] - SIM card subtitle composition under settings cards. */
class SimSubtitleTest {

    @Test
    fun carrierNamePlusSlotNumber() {
        assertEquals(
            "Rogers • SIM 1",
            simSubtitle(
                effectiveLabel = "Rogers",
                systemLabel = "Rogers",
                phoneNumber = "",
                slotIndex = 0
            )
        )
    }

    @Test
    fun customNameDifferentFromCarrierShowsBoth() {
        assertEquals(
            "Personal • Rogers • SIM 1",
            simSubtitle(
                effectiveLabel = "Personal",
                systemLabel = "Rogers",
                phoneNumber = "",
                slotIndex = 0
            )
        )
    }

    @Test
    fun customNameSameAsCarrierShowsOnce() {
        assertEquals(
            "Bell • SIM 2",
            simSubtitle(
                effectiveLabel = "Bell",
                systemLabel = "Bell",
                phoneNumber = "",
                slotIndex = 1
            )
        )
    }

    @Test
    fun noCarrierNameShowsSlotNumberOnly() {
        assertEquals(
            "SIM 1",
            simSubtitle(
                effectiveLabel = "SIM 1",
                systemLabel = "",
                phoneNumber = "",
                slotIndex = 0
            )
        )
    }

    @Test
    fun phoneNumberIncludedWithCarrier() {
        assertEquals(
            "Personal • Rogers • +1 555 0100 • SIM 1",
            simSubtitle(
                effectiveLabel = "Personal",
                systemLabel = "Rogers",
                phoneNumber = "+1 555 0100",
                slotIndex = 0
            )
        )
    }

    @Test
    fun duplicateCarriersShowSlotNumberOnly() {
        // Two SIMs both "Bell": distinct via SIM N, not repeated carrier
        assertEquals(
            "Bell • SIM 1",
            simSubtitle(
                effectiveLabel = "Bell",
                systemLabel = "Bell",
                phoneNumber = "",
                slotIndex = 0
            )
        )
        assertEquals(
            "Bell • SIM 2",
            simSubtitle(
                effectiveLabel = "Bell",
                systemLabel = "Bell",
                phoneNumber = "",
                slotIndex = 1
            )
        )
    }

    @Test
    fun missingCarrierUsesLocalizedFallbackWithoutSeparator() {
        assertEquals(
            "SIM 1",
            simSubtitle(
                effectiveLabel = "SIM 1",
                systemLabel = "",
                phoneNumber = "",
                slotIndex = 0
            )
        )
    }

    @Test
    fun negativeSlotIndexNoSlotNumber() {
        assertEquals(
            "Personal • Rogers",
            simSubtitle(
                effectiveLabel = "Personal",
                systemLabel = "Rogers",
                phoneNumber = "",
                slotIndex = -1
            )
        )
    }

    @Test
    fun blankEverythingJustSlotNumber() {
        assertEquals(
            "SIM 1",
            simSubtitle(
                effectiveLabel = "SIM 1",
                systemLabel = "",
                phoneNumber = "",
                slotIndex = 0
            )
        )
    }

    @Test
    fun customSeparator() {
        assertEquals(
            "Rogers | SIM 1",
            simSubtitle(
                effectiveLabel = "Rogers",
                systemLabel = "Rogers",
                phoneNumber = "",
                slotIndex = 0,
                separator = " | "
            )
        )
    }
}
