package org.evensteven.phone.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Test

/** Tests for [simSubtitle] - SIM card subtitle composition under settings cards.
 *
 * The subtitle shows systemLabel (when different from effectiveLabel), phone number,
 * then SIM N slot label - joined by the display separator. The effectiveLabel itself
 * is NOT part of the subtitle (it's the card title above).
 */
class SimSubtitleTest {

    @Test
    fun customNameDifferentFromCarrierShowsBoth() {
        // Settings card: separate live subscription carrier subtitle under editable name
        assertEquals(
            "Rogers • SIM 1",
            simSubtitle(
                effectiveLabel = "Personal",
                systemLabel = "Rogers",
                phoneNumber = "",
                slotIndex = 0
            )
        )
    }

    @Test
    fun customNameSameAsCarrierShowsSlotOnly() {
        // Same carrier shown via SIM N only, not repeated
        assertEquals(
            "SIM 2",
            simSubtitle(
                effectiveLabel = "Bell",
                systemLabel = "Bell",
                phoneNumber = "",
                slotIndex = 1
            )
        )
    }

    @Test
    fun replacedSeededCarrierShowsSystemCarrierAndSlot() {
        // Bell seeded on slot 1, SIM replaced by Rogers: title stays Bell
        // (effectiveLabel), Settings card secondary exactly "Rogers • SIM 1"
        // (bullet U+2022, phoneNumber empty, slotIndex 0) - ES120-1440 E2.
        assertEquals(
            "Rogers • SIM 1",
            simSubtitle(
                effectiveLabel = "Bell",
                systemLabel = "Rogers",
                phoneNumber = "",
                slotIndex = 0
            )
        )
    }

    @Test
    fun phoneNumberIncludedWithCarrier() {
        assertEquals(
            "Rogers • +1 555 0100 • SIM 1",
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
            "SIM 1",
            simSubtitle(
                effectiveLabel = "Bell",
                systemLabel = "Bell",
                phoneNumber = "",
                slotIndex = 0
            )
        )
        assertEquals(
            "SIM 2",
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
        // systemLabel == effectiveLabel: subtitle is empty
        assertEquals(
            "",
            simSubtitle(
                effectiveLabel = "Rogers",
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
                effectiveLabel = "Personal",
                systemLabel = "Rogers",
                phoneNumber = "",
                slotIndex = 0,
                separator = " | "
            )
        )
    }
}
