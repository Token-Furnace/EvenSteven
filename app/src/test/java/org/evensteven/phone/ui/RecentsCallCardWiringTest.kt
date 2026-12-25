package org.evensteven.phone.ui

import java.io.File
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
    fun rowRendersPersonalLabelSubtitleText() {
        assertTrue(
            "row must render the computed subtitleText (#1293)",
            recentsSource.contains("text = subtitleText")
        )
        assertTrue(
            "subtitle render is gated on a personal label so unlabeled rows stay unchanged",
            recentsSource.contains("if (personalLabel != null && subtitleText.isNotBlank())")
        )
        val titleAt = recentsSource.indexOf("text = rowTitle")
        val subtitleAt = recentsSource.indexOf("text = subtitleText")
        assertTrue("subtitleText renders below the row title", titleAt >= 0 && subtitleAt > titleAt)
        assertTrue(
            "unlabeled rows keep existing reason/time/line rendering",
            recentsSource.contains("if (reasonMain != null)") &&
                recentsSource.contains("if (reasonCode != null)") &&
                recentsSource.contains("if (lineIndicator)")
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
            "recents_call_card_delete"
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
        assertTrue(
            "block uses the same list edit as the settings editor",
            hostSource.contains("withScreenedNumber(config.explicitDeny, config.explicitAllow, phoneNumber.orEmpty(), block)")
        )
        assertTrue(
            "no Block button for a caller that cannot be blocked",
            hostSource.contains("val phoneNumber = SipCaller.phoneNumber(rec.remoteNumber)") &&
                hostSource.contains("blocked = phoneNumber?.let {")
        )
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
