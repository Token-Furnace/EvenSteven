package org.evensteven.phone.telecom

import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.CallerPresentation
import org.evensteven.phone.model.presentationAllowsIdentity
import org.junit.Assert.assertEquals
import org.junit.Test

class CellularSnapshotComposerTest {

    private val simBadge = "SIM"
    private val unknown = "Unknown"

    @Test
    fun conferenceWinsOverContact() {
        val presentation = presentationAllowsIdentity(
            CallerPresentation.ALLOWED,
            CallerPresentation.ALLOWED,
        )
        val result = CellularSnapshotComposer.compose(
            presentation = presentation,
            gatedNumber = "+15550001111",
            contactName = "Alice",
            callerDisplayName = "Carrier Name",
            conferenceLabel = "Conference (2)",
            simBadgeFallback = simBadge,
            historyUnknownFallback = unknown,
        )

        assertEquals("Conference (2)", result.displayName)
        // Conference label is resolved by resolveCallerName; source follows resolver.
        // We assert the composed remote number is preserved.
        assertEquals("+15550001111", result.remoteNumber)
        // Name source should not be forced to UNKNOWN when not both-gated.
        // Conference path uses resolver source; assert it is the resolver's conference source.
        assertEquals(CallerNameSource.CONFERENCE, result.nameSource)
    }

    @Test
    fun restrictedNameDropsContactAndNetwork() {
        // namePres RESTRICTED => showName false; manager passes null contact / "" network.
        val presentation = presentationAllowsIdentity(
            CallerPresentation.ALLOWED,
            CallerPresentation.RESTRICTED,
        )
        val result = CellularSnapshotComposer.compose(
            presentation = presentation,
            gatedNumber = "+15550002222",
            contactName = null, // gated by manager because showName is false
            callerDisplayName = "", // gated by manager because showName is false
            conferenceLabel = null,
            simBadgeFallback = simBadge,
            historyUnknownFallback = unknown,
        )

        // With no conference/contact/network and a visible number, resolver falls back to number.
        assertEquals("+15550002222", result.displayName)
        assertEquals(CallerNameSource.NUMBER, result.nameSource)
        assertEquals("+15550002222", result.remoteNumber)
    }

    @Test
    fun restrictedNumberAndNameFallsBackToUnknown() {
        val presentation = presentationAllowsIdentity(
            CallerPresentation.RESTRICTED,
            CallerPresentation.RESTRICTED,
        )
        val result = CellularSnapshotComposer.compose(
            presentation = presentation,
            gatedNumber = "", // gated by manager because showNumber is false
            contactName = null, // gated by manager because showName is false
            callerDisplayName = "", // gated by manager because showName is false
            conferenceLabel = null,
            simBadgeFallback = simBadge,
            historyUnknownFallback = unknown,
        )

        assertEquals(unknown, result.displayName)
        assertEquals(CallerNameSource.UNKNOWN, result.nameSource)
        assertEquals("", result.remoteNumber)
    }

    @Test
    fun payphoneNumberPassesThrough() {
        // PAYPHONE as number presentation: number shown, no lookup (per policy),
        // but the number value itself passes through.
        val presentation = presentationAllowsIdentity(
            CallerPresentation.PAYPHONE,
            CallerPresentation.ALLOWED,
        )
        val result = CellularSnapshotComposer.compose(
            presentation = presentation,
            gatedNumber = "+15550003333",
            contactName = null, // no lookup allowed; manager forgets cache / passes null
            callerDisplayName = "Payphone",
            conferenceLabel = null,
            simBadgeFallback = simBadge,
            historyUnknownFallback = unknown,
        )

        assertEquals("+15550003333", result.remoteNumber)
        // Name is allowed (ALLOWED) so network name is used when no contact.
        assertEquals("Payphone", result.displayName)
        assertEquals(CallerNameSource.NETWORK, result.nameSource)
    }

    @Test
    fun showNameCarriesPresentationDecisionThrough() {
        // #37 badge honesty: the composition must carry the #29 showName
        // decision verbatim so the in-call UI never re-derives (or defaults) it.
        fun showNameFor(numberPres: CallerPresentation, namePres: CallerPresentation): Boolean {
            val presentation = presentationAllowsIdentity(numberPres, namePres)
            return CellularSnapshotComposer.compose(
                presentation = presentation,
                gatedNumber = "+15550001111",
                contactName = null,
                callerDisplayName = "",
                conferenceLabel = null,
                simBadgeFallback = simBadge,
                historyUnknownFallback = unknown,
            ).showName
        }

        assertEquals(true, showNameFor(CallerPresentation.ALLOWED, CallerPresentation.ALLOWED))
        assertEquals(true, showNameFor(CallerPresentation.UNKNOWN, CallerPresentation.UNKNOWN))
        assertEquals(false, showNameFor(CallerPresentation.ALLOWED, CallerPresentation.RESTRICTED))
        assertEquals(false, showNameFor(CallerPresentation.ALLOWED, CallerPresentation.PAYPHONE))
        assertEquals(false, showNameFor(CallerPresentation.RESTRICTED, CallerPresentation.RESTRICTED))
    }

    @Test
    fun unknownPresentationsFollowFailOpenDisplaySemantics() {
        // UNKNOWN/UNKNOWN: display fails open for populated values (showNumber/showName true),
        // but allowLookup is false. Assert packet behavior: number passes through,
        // network name is shown when provided (name presentation UNKNOWN => showName true).
        val presentation = presentationAllowsIdentity(
            CallerPresentation.UNKNOWN,
            CallerPresentation.UNKNOWN,
        )
        // Sanity-check the packet's fail-open display semantics we rely on.
        assertEquals(true, presentation.showNumber)
        assertEquals(true, presentation.showName)
        assertEquals(false, presentation.allowLookup)

        val result = CellularSnapshotComposer.compose(
            presentation = presentation,
            gatedNumber = "+15550004444",
            contactName = null, // lookup not allowed
            callerDisplayName = "Carrier CNAP",
            conferenceLabel = null,
            simBadgeFallback = simBadge,
            historyUnknownFallback = unknown,
        )

        assertEquals("+15550004444", result.remoteNumber)
        assertEquals("Carrier CNAP", result.displayName)
        assertEquals(CallerNameSource.NETWORK, result.nameSource)
    }
}
