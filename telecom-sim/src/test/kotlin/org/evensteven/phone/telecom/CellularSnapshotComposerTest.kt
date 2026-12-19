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
        // namePres RESTRICTED => showName false. The manager pre-gates, and
        // the composer now enforces internally too: populated contact,
        // network and photo passed in must all be dropped here.
        val presentation = presentationAllowsIdentity(
            CallerPresentation.ALLOWED,
            CallerPresentation.RESTRICTED,
        )
        val result = CellularSnapshotComposer.compose(
            presentation = presentation,
            gatedNumber = "+15550002222",
            contactName = "Alice",
            callerDisplayName = "Carrier Name",
            conferenceLabel = null,
            simBadgeFallback = simBadge,
            historyUnknownFallback = unknown,
            contactPhotoUri = "content://photo/1",
        )

        // With no conference/contact/network and a visible number, resolver falls back to number.
        assertEquals("+15550002222", result.displayName)
        assertEquals(CallerNameSource.NUMBER, result.nameSource)
        assertEquals("+15550002222", result.remoteNumber)
        assertEquals(null, result.contactPhotoUri)
    }

    @Test
    fun restrictedNumberAndNameFallsBackToUnknown() {
        val presentation = presentationAllowsIdentity(
            CallerPresentation.RESTRICTED,
            CallerPresentation.RESTRICTED,
        )
        val result = CellularSnapshotComposer.compose(
            presentation = presentation,
            gatedNumber = "+15550002222", // populated, but showNumber is false
            contactName = "Alice", // populated, but showName is false
            callerDisplayName = "Carrier Name",
            conferenceLabel = null,
            simBadgeFallback = simBadge,
            historyUnknownFallback = unknown,
            contactPhotoUri = "content://photo/1",
        )

        assertEquals(unknown, result.displayName)
        assertEquals(CallerNameSource.UNKNOWN, result.nameSource)
        assertEquals("", result.remoteNumber)
        assertEquals(null, result.contactPhotoUri)
    }

    @Test
    fun unavailableHidesPopulatedNumberAndName() {
        val presentation = presentationAllowsIdentity(
            CallerPresentation.UNAVAILABLE,
            CallerPresentation.UNAVAILABLE,
        )
        val result = CellularSnapshotComposer.compose(
            presentation = presentation,
            gatedNumber = "+15550009999",
            contactName = "Alice",
            callerDisplayName = "Carrier Name",
            conferenceLabel = null,
            simBadgeFallback = simBadge,
            historyUnknownFallback = unknown,
            contactPhotoUri = "content://photo/9",
        )

        assertEquals(unknown, result.displayName)
        assertEquals(CallerNameSource.UNKNOWN, result.nameSource)
        assertEquals("", result.remoteNumber)
        assertEquals(null, result.contactPhotoUri)
    }

    @Test
    fun absentHandleWithAllowedPresentationFallsBackToUnknownNotSimBadge() {
        val presentation = presentationAllowsIdentity(
            CallerPresentation.ALLOWED,
            CallerPresentation.ALLOWED,
        )
        val result = CellularSnapshotComposer.compose(
            presentation = presentation,
            gatedNumber = "",
            contactName = null,
            callerDisplayName = "",
            conferenceLabel = null,
            simBadgeFallback = simBadge,
            historyUnknownFallback = unknown,
        )

        assertEquals(unknown, result.displayName)
        assertEquals(CallerNameSource.UNKNOWN, result.nameSource)
        assertEquals("", result.remoteNumber)
    }

    @Test
    fun restrictedNumberWithBlankAllowedNameFallsBackToUnknown() {
        val presentation = presentationAllowsIdentity(
            CallerPresentation.RESTRICTED,
            CallerPresentation.ALLOWED,
        )
        val result = CellularSnapshotComposer.compose(
            presentation = presentation,
            gatedNumber = "+15550006666",
            contactName = null,
            callerDisplayName = "",
            conferenceLabel = null,
            simBadgeFallback = simBadge,
            historyUnknownFallback = unknown,
        )

        assertEquals(unknown, result.displayName)
        assertEquals(CallerNameSource.UNKNOWN, result.nameSource)
        assertEquals("", result.remoteNumber)
    }

    @Test
    fun restrictedNumberDropsNumberButKeepsAllowedNetworkName() {
        val presentation = presentationAllowsIdentity(
            CallerPresentation.RESTRICTED,
            CallerPresentation.ALLOWED,
        )
        val result = CellularSnapshotComposer.compose(
            presentation = presentation,
            gatedNumber = "+15550006666",
            contactName = null,
            callerDisplayName = "Carrier Name",
            conferenceLabel = null,
            simBadgeFallback = simBadge,
            historyUnknownFallback = unknown,
            contactPhotoUri = "content://photo/6",
        )

        assertEquals("Carrier Name", result.displayName)
        assertEquals(CallerNameSource.NETWORK, result.nameSource)
        assertEquals("", result.remoteNumber)
        // Photo follows showName && allowLookup; lookup is disallowed here.
        assertEquals(null, result.contactPhotoUri)
    }

    @Test
    fun allowedKeepsContactPhoto() {
        val presentation = presentationAllowsIdentity(
            CallerPresentation.ALLOWED,
            CallerPresentation.ALLOWED,
        )
        val result = CellularSnapshotComposer.compose(
            presentation = presentation,
            gatedNumber = "+15550007777",
            contactName = "Alice",
            callerDisplayName = "Carrier Name",
            conferenceLabel = null,
            simBadgeFallback = simBadge,
            historyUnknownFallback = unknown,
            contactPhotoUri = "content://photo/7",
        )

        assertEquals("Alice", result.displayName)
        assertEquals(CallerNameSource.CONTACT, result.nameSource)
        assertEquals("content://photo/7", result.contactPhotoUri)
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

    @Test
    fun allowedToRestrictedTransitionDropsPopulatedIdentity() {
        // Issue #29 AC3: an allowed->restricted mid-call transition must not
        // retain the previously shown contact/network/photo. Composition is
        // stateless per snapshot; the manager re-derives per build (and
        // forgets the cached contact), so the second compose with the
        // restricted decision must collapse to the distinct no-identity
        // label even when populated inputs are passed in.
        val allowed = presentationAllowsIdentity(
            CallerPresentation.ALLOWED,
            CallerPresentation.ALLOWED,
        )
        val before = CellularSnapshotComposer.compose(
            presentation = allowed,
            gatedNumber = "+15550003333",
            contactName = "Alice",
            callerDisplayName = "Carrier CNAP",
            conferenceLabel = null,
            simBadgeFallback = simBadge,
            historyUnknownFallback = unknown,
            contactPhotoUri = "content://contacts/photo/7",
        )
        assertEquals("Alice", before.displayName)
        assertEquals(CallerNameSource.CONTACT, before.nameSource)
        assertEquals("content://contacts/photo/7", before.contactPhotoUri)

        val restricted = presentationAllowsIdentity(
            CallerPresentation.RESTRICTED,
            CallerPresentation.RESTRICTED,
        )
        val after = CellularSnapshotComposer.compose(
            presentation = restricted,
            gatedNumber = "+15550003333",
            contactName = "Alice",
            callerDisplayName = "Carrier CNAP",
            conferenceLabel = null,
            simBadgeFallback = simBadge,
            historyUnknownFallback = "Private number",
            contactPhotoUri = "content://contacts/photo/7",
        )
        assertEquals("Private number", after.displayName)
        assertEquals(CallerNameSource.UNKNOWN, after.nameSource)
        assertEquals("", after.remoteNumber)
        assertEquals(null, after.contactPhotoUri)
    }
}
