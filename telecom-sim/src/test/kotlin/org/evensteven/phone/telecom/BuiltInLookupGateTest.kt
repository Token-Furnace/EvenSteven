package org.evensteven.phone.telecom

import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.CallerPresentation
import org.evensteven.phone.model.presentationAllowsIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BuiltInLookupGateTest {
    private fun decision(number: CallerPresentation, name: CallerPresentation) =
        presentationAllowsIdentity(number, name)

    @Test
    fun runsOnlyWhenNameMayShowAndLookupIsAllowed() {
        val allowed = decision(CallerPresentation.ALLOWED, CallerPresentation.ALLOWED)
        assertTrue(CellularSnapshotComposer.shouldRunBuiltInLookup(allowed, null))
        // Blank cached names are treated as no cached name.
        assertTrue(CellularSnapshotComposer.shouldRunBuiltInLookup(allowed, ""))
        assertTrue(CellularSnapshotComposer.shouldRunBuiltInLookup(allowed, "   "))
        assertFalse(CellularSnapshotComposer.shouldRunBuiltInLookup(allowed, "Alice"))
    }

    @Test
    fun restrictedNameStopsLookupEvenWhenNumberAllowsIt() {
        // number ALLOWED / name RESTRICTED: showName false, allowLookup true.
        val restrictedName = decision(CallerPresentation.ALLOWED, CallerPresentation.RESTRICTED)
        assertFalse(restrictedName.showName)
        assertFalse(CellularSnapshotComposer.shouldRunBuiltInLookup(restrictedName, null))
    }

    @Test
    fun restrictedNumberStopsLookupEvenWhenNameMayShow() {
        // number RESTRICTED / name ALLOWED: showName true, allowLookup false.
        val restrictedNumber = decision(CallerPresentation.RESTRICTED, CallerPresentation.ALLOWED)
        assertTrue(restrictedNumber.showName)
        assertFalse(restrictedNumber.allowLookup)
        assertFalse(CellularSnapshotComposer.shouldRunBuiltInLookup(restrictedNumber, null))
    }

    @Test
    fun unknownAndUnavailableNeverRunLookup() {
        listOf(
            decision(CallerPresentation.UNKNOWN, CallerPresentation.UNKNOWN),
            decision(CallerPresentation.UNAVAILABLE, CallerPresentation.ALLOWED),
            decision(CallerPresentation.PAYPHONE, CallerPresentation.ALLOWED),
            decision(CallerPresentation.ALLOWED, CallerPresentation.UNAVAILABLE),
        ).forEach { presentation ->
            assertFalse(
                "showName=${presentation.showName} allowLookup=${presentation.allowLookup}",
                CellularSnapshotComposer.shouldRunBuiltInLookup(presentation, null),
            )
        }
    }

    @Test
    fun composerStillDropsBuiltInWhenNameNotShown() {
        // Second layer: even if a caller passed a built-in name, a restricted
        // name presentation must not show it.
        val restrictedName = decision(CallerPresentation.ALLOWED, CallerPresentation.RESTRICTED)
        val result = CellularSnapshotComposer.compose(
            presentation = restrictedName,
            gatedNumber = "+15550003333",
            contactName = null,
            callerDisplayName = "Carrier Name",
            conferenceLabel = null,
            simBadgeFallback = "SIM",
            historyUnknownFallback = "Unknown",
            builtInName = "Emergency service",
        )
        assertEquals("+15550003333", result.displayName)
        assertEquals(CallerNameSource.NUMBER, result.nameSource)
    }

    @Test
    fun composerShowsBuiltInWhenGateHolds() {
        val allowed = decision(CallerPresentation.ALLOWED, CallerPresentation.ALLOWED)
        val result = CellularSnapshotComposer.compose(
            presentation = allowed,
            gatedNumber = "+15550004444",
            contactName = null,
            callerDisplayName = "",
            conferenceLabel = null,
            simBadgeFallback = "SIM",
            historyUnknownFallback = "Unknown",
            builtInName = "Emergency service",
        )
        assertEquals("Emergency service", result.displayName)
        assertEquals(CallerNameSource.BUILT_IN, result.nameSource)
    }
}