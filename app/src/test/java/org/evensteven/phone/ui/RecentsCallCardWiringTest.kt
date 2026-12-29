package org.evensteven.phone.ui

import java.io.File
import org.evensteven.phone.data.homeCountryOn
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.UnifiedCallRecord
import org.evensteven.phone.ui.settings.isNumberBlocked
import org.evensteven.phone.ui.settings.withScreenedNumber
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #846 wiring source guards: the decluttered Recents row opens the call card
 * on one press, the card's actions hand off exactly as specified, and the
 * contacts sync-back observer is registered. Behavior needing a Compose or
 * Android runtime stays in androidTest / coordinator proof.
 */
class RecentsCallCardWiringTest {

    private fun source(path: String): String {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.first { it.exists() }.readText()
    }

    private val cardSource = source("src/main/java/org/evensteven/phone/ui/RecentsCallCardSheet.kt")
    private val recentsSource = source("src/main/java/org/evensteven/phone/ui/RecentsTab.kt")
    private val hostSource = source("src/main/java/org/evensteven/phone/ui/MainActivity.kt")

    @Test
    fun rowHasNoAlwaysVisibleCallStarInfoOrEditButtons() {
        assertFalse(
            "row must not keep the call button",
            recentsSource.contains("onCall(rec)")
        )
        assertFalse(
            "row must not keep the info/details button",
            recentsSource.contains("onOpenDetails(rec)")
        )
        assertFalse(
            "row must not keep the star button",
            recentsSource.contains("onAddFavorite(rec)")
        )
        assertFalse(
            "row must not keep the edit/label button",
            recentsSource.contains("showLabelDialog = true")
        )
        assertTrue(
            "one press opens the card unless selection mode toggles",
            recentsSource.contains("if (inSelectionMode) onToggleSelect() else onOpenCard()")
        )
    }

    @Test
    fun cardActionsCarryCataloguedTags() {
        for (tag in listOf(
            "recents_call_card_contact_action",
            "recents_call_card_call_back",
            "recents_call_card_message",
            "recents_call_card_copy",
            "recents_call_card_star",
            "recents_call_card_block",
            "recents_call_card_delete",
            "recents_call_card_label_action"
        )) {
            assertTrue("card must tag $tag", cardSource.contains(".testTag(\"$tag\")") ||
                cardSource.contains("testTag = \"$tag\""))
        }
    }

    @Test
    fun addEditContactHandsOffToSystemContactsVerbatimIntents() {
        assertTrue(
            "new contact uses ACTION_INSERT_OR_EDIT",
            cardSource.contains("Intent(Intent.ACTION_INSERT_OR_EDIT)")
        )
        assertTrue(
            "insert carries the phone extra",
            cardSource.contains("ContactsContract.Intents.Insert.PHONE")
        )
        assertTrue(
            "insert carries the caller-ID name extra when present",
            cardSource.contains("ContactsContract.Intents.Insert.NAME")
        )
        assertTrue(
            "existing contact opens ACTION_VIEW on the contact URI",
            cardSource.contains("Intent(Intent.ACTION_VIEW)")
        )
        assertTrue(
            "contact URI built from the matched contact id",
            cardSource.contains("ContactsContract.Contacts.CONTENT_URI")
        )
        assertTrue(
            "no handler falls back to the localized message",
            cardSource.contains("R.string.contact_handoff_no_app")
        )
    }

    @Test
    fun hostResolvesOpenCardRecordFromCurrentRecentsList() {
        // #1399: the open card must render the current record for its key,
        // not the snapshot it was opened with, so a personal label saved or
        // removed in the card's dialog shows on the open card at once.
        assertTrue(
            "open card record resolves from the current callLogs list",
            hostSource.contains("openCallCardRecord(selected, callLogs)")
        )
        assertFalse(
            "open card must not keep binding the opened snapshot",
            hostSource.contains("selectedCallForCard?.let { rec ->")
        )
    }

    @Test
    fun hostWiresCallBackThroughCoordinatorLineChoice() {
        assertTrue(
            "card call back reuses the list-tap policy (choose line)",
            hostSource.contains("TapSource.Recent(")
        )
        assertTrue(
            "card opens from the recents row state",
            hostSource.contains("selectedCallForCard")
        )
    }

    @Test
    fun contactsSyncBackObserverRegisteredReuseFirst() {
        assertTrue(
            "contacts change observer registered on ContactsContract",
            hostSource.contains("ContactsContract.Contacts.CONTENT_URI")
        )
        assertTrue(
            "observer reloads the existing contacts plumbing",
            hostSource.contains("contactsRefreshTick++")
        )
        assertTrue(
            "observer re-resolves recents names without restart",
            hostSource.contains("app.callLogRepository.refreshAll()")
        )
        assertTrue(
            "observer unregistered on dispose",
            hostSource.contains("unregisterContentObserver(observer)")
        )
    }

    @Test
    fun blockActionReusesSettingsEditorEntryRule() {
        val cardStart = hostSource.indexOf("selectedCallForCard?.let { selected ->")
        val cardEnd = hostSource.indexOf("\n    // #895:", cardStart)
        if (cardStart < 0 || cardEnd <= cardStart) {
            throw AssertionError("call-card delimiters must both exist in order")
        }
        val callCardSource = hostSource.substring(cardStart, cardEnd)
        assertTrue(
            "block uses the selected call's own SIM country",
            callCardSource.contains("val region = rec.homeCountryOn(availableLines.sims)")
        )
        assertTrue(
            "block uses the same list edit as the settings editor",
            callCardSource.contains("withScreenedNumber(config.explicitDeny, config.explicitAllow, phoneNumber.orEmpty(), block, region)")
        )
        assertTrue(
            "no Block button for a caller that cannot be blocked",
            callCardSource.contains("val phoneNumber = SipCaller.phoneNumber(rec.remoteNumber)") &&
                callCardSource.contains("blocked = phoneNumber?.let { isNumberBlocked(settings.screeningExplicitDeny, it, region) }")
        )
        assertTrue(
            "call card gets the call's own SIM country from the host screen boundary",
            callCardSource.contains("homeCountry = region,")
        )
        assertTrue(
            "call card name lookup uses the passed country and relooks when it changes",
            cardSource.contains("ContactNames.nameFor(context, record.remoteNumber, homeCountry)") &&
                cardSource.contains("produceState<String?>(null, record.remoteNumber, homeCountry, contactsVersion)")
        )
        assertTrue(
            "migrated call card screen does not reach EvenStevenApp directly",
            !cardSource.contains("EvenStevenApp")
        )
    }

    @Test
    fun callCardBlockingUsesTheCallSimAndDoesNotGuessForMissingOrSipLines() {
        val gbId = CallLineId.Sim("test", "phone", "gb", 0)
        val nzId = CallLineId.Sim("test", "phone", "nz", 1)
        val sims = listOf(
            SimLineDescriptor(gbId, 0, "GB", homeCountry = "GB"),
            SimLineDescriptor(nzId, 1, "NZ", homeCountry = "NZ"),
        )
        fun call(id: String, lineId: CallLineId?, transport: CallTransportType = CallTransportType.CELLULAR) =
            UnifiedCallRecord(
                uniqueKey = id, transportType = transport, lineId = lineId, lineLabel = id,
                remoteNumber = "020 4001 2345", remoteName = "", direction = CallDirection.INCOMING,
                timestampMs = 1L, durationSec = 0L,
            )

        val gbRegion = call("gb", gbId).homeCountryOn(sims)
        val nzRegion = call("nz", nzId).homeCountryOn(sims)
        val missingRegion = call("missing", null).homeCountryOn(sims)
        val sipRegion = call("sip", CallLineId.Sip("account"), CallTransportType.SIP).homeCountryOn(sims)
        assertTrue("both distinct SIMs resolve their own country", gbRegion == "GB" && nzRegion == "NZ")
        assertTrue("missing and SIP lines do not borrow a SIM country", missingRegion == null && sipRegion == null)

        val national = "020 4001 2345"
        val (gbDeny, _) = requireNotNull(withScreenedNumber(emptySet(), emptySet(), national, true, gbRegion))
        assertTrue(isNumberBlocked(gbDeny, "+442040012345", gbRegion))
        assertFalse(isNumberBlocked(gbDeny, "+642040012345", gbRegion))

        val (nzDeny, _) = requireNotNull(withScreenedNumber(emptySet(), emptySet(), national, true, nzRegion))
        assertTrue(isNumberBlocked(nzDeny, "+642040012345", nzRegion))
        assertFalse(isNumberBlocked(nzDeny, "+442040012345", nzRegion))

        val (unknownDeny, _) = requireNotNull(withScreenedNumber(emptySet(), emptySet(), national, true, missingRegion))
        assertFalse(isNumberBlocked(unknownDeny, "+442040012345", sipRegion))
        assertFalse(isNumberBlocked(unknownDeny, "+642040012345", missingRegion))
    }

    /**
     * #837: the previous newest key must live next to the hoisted list state. Held
     * inside RecentsTab it is lost on a tab switch, and a call that arrived on
     * another tab stays hidden above the list. Behavior: RecentsListScrollTest.
     */
    @Test
    fun previousNewestKeyOutlivesTabSwitch() {
        assertFalse(
            "RecentsTab must not own the previous newest key",
            recentsSource.contains("val previousNewestKey = remember")
        )
        assertTrue(
            "host keeps the key next to recentsListState",
            hostSource.contains("val recentsPreviousNewestKey = remember")
        )
        assertTrue(
            "host passes its key to RecentsTab",
            hostSource.contains("previousNewestKey = recentsPreviousNewestKey")
        )
    }
}
