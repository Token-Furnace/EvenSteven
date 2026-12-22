package org.evensteven.phone.ui

import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.DeviceContact
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.SipLineDescriptor
import org.evensteven.phone.model.UnifiedCallRecord
import org.evensteven.phone.ui.contacts.ContactActionMapping
import org.evensteven.phone.ui.contacts.ContactCardPresentation
import org.evensteven.phone.ui.contacts.ContactDirectoryState
import org.evensteven.phone.ui.contacts.ContactEditAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #20 acceptance exercises at the :ui boundary, driven ONLY through fake
 * providers (hand-written doubles; no mocking library, no Android types):
 * line selection, unavailable actions, contact changes and process
 * recreation. Pure seams only - Compose rendering stays app-side until the
 * screen slices move (docs/UI-SPLIT.md).
 */
class UiBoundaryFakeProviderExercisesTest {

    // ---------- fake providers ----------

    /** Fake lines provider: hand-written double building AvailableLinesSnapshot. */
    private class FakeLinesProvider {
        var sims: List<SimLineDescriptor> = emptyList()
        var sips: List<SipLineDescriptor> = emptyList()

        fun snapshot(): AvailableLinesSnapshot = AvailableLinesSnapshot(sims = sims, sips = sips)

        fun withSim(slot: Int = 0, label: String = "Carrier A", number: String = "+15550100") = apply {
            sims = sims + SimLineDescriptor(
                id = CallLineId.Sim("com.example", "com.example.Telephony", "sub-$slot", slot),
                slotIndex = slot,
                systemLabel = label,
                customName = "",
                phoneNumber = number,
            )
        }

        fun withSip(
            accountId: String = "sip-1",
            enabled: Boolean = true,
            state: RegistrationState = RegistrationState.REGISTERED,
        ) = apply {
            sips = sips + SipLineDescriptor(
                accountId = accountId,
                displayName = "PBX",
                username = "101",
                domain = "pbx.invalid",
                enabled = enabled,
                registrationState = state,
                registrationDetail = "OK",
            )
        }
    }

    /** Fake contact provider: hands out DeviceContact doubles. */
    private class FakeContactProvider {
        fun contact(name: String = "Alice", number: String = "+15550101", contactId: Long? = 7L): DeviceContact =
            DeviceContact(
                id = "contact-1",
                name = name,
                number = number,
                photoUri = null,
                contactId = contactId,
                digitsOnly = number.filter { it.isDigit() },
            )

        fun unsavedContact(): DeviceContact = contact(contactId = null)
    }

    /** Fake recent-history provider. */
    private class FakeHistoryProvider {
        fun record(number: String = "+15550101", durationSec: Long = 30L): UnifiedCallRecord = UnifiedCallRecord(
            uniqueKey = "rec-1",
            transportType = CallTransportType.CELLULAR,
            lineId = null,
            lineLabel = "SIM 1",
            remoteNumber = number,
            remoteName = "Remote",
            direction = CallDirection.INCOMING,
            timestampMs = 1_700_000_000_000L,
            durationSec = durationSec,
        )
    }

    /** Fake saved-state store for process recreation (Bundle-saveable map). */
    private class FakeSavedStateStore {
        private val map = mutableMapOf<String, Any?>()

        fun put(key: String, value: Any?) {
            map[key] = value
        }

        @Suppress("UNCHECKED_CAST")
        fun <T> get(key: String): T? = map[key] as? T
    }

    // ---------- 1. line selection ----------

    @Test
    fun lineSelection_fakeLinesProviderOffersSimThenSipInOrder() {
        val lines = FakeLinesProvider()
            .withSim(slot = 1, label = "Work SIM", number = "+15550999")
            .withSip(accountId = "sip-9", state = RegistrationState.REGISTERED)
            .snapshot()
        val options = ContactCardPresentation.lineOptionsFor(lines)
        assertEquals(2, options.size)
        assertEquals("Work SIM", options[0].title)
        assertEquals("sip-9", (options[1].lineId as CallLineId.Sip).accountId)
        assertEquals(
            CallLineId.Sim("com.example", "com.example.Telephony", "sub-1", 1),
            options[0].lineId,
        )
    }

    @Test
    fun lineSelection_incomingLinePickerEventReachesShellPlan() {
        val event = IncomingIntentEvent(dialNumber = "+15550101", openLinePicker = true)
        val state = MainNavigationState().applyIncomingEvent(event)
        assertTrue(state.pendingLinePick != null)
        val plan = MainShellFeatureBoundaries.plan(
            state = state,
            showSettingsSheet = false,
            hasSelectedContact = false,
            hasConversationForActiveThread = false,
            showNewMessageDialog = false,
            showAddFavoriteDialog = false,
            hasEditingFavorite = false,
            strictErrorPresent = false,
        )
        assertTrue(plan.showLinePicker)
        assertEquals(MainFabAction.OPEN_DIALPAD, plan.fabAction)
    }

    // ---------- 2. unavailable actions ----------

    @Test
    fun unavailableActions_disabledSipAccountNeverOffered() {
        val lines = FakeLinesProvider()
            .withSip(accountId = "sip-off", enabled = false, state = RegistrationState.UNREGISTERED)
            .snapshot()
        val options = ContactCardPresentation.lineOptionsFor(lines)
        assertTrue(options.none { (it.lineId as? CallLineId.Sip)?.accountId == "sip-off" })
    }

    @Test
    fun unavailableActions_simWithoutPhoneNumberOffersActionWithoutSubtitle() {
        val lines = FakeLinesProvider().withSim(number = "").snapshot()
        val options = ContactCardPresentation.lineOptionsFor(lines)
        assertEquals(1, options.size)
        assertNull(options.single().subtitle)
    }

    @Test
    fun unavailableActions_errorRegistrationStillOfferedWhenEnabled() {
        val lines = FakeLinesProvider()
            .withSip(accountId = "sip-err", enabled = true, state = RegistrationState.ERROR)
            .snapshot()
        val options = ContactCardPresentation.lineOptionsFor(lines)
        assertEquals(1, options.size)
        assertEquals(RegistrationState.ERROR, options.single().registrationState)
    }

    // ---------- 3. contact changes ----------

    @Test
    fun contactChanges_fakeContactProviderEditVsAddBoundary() {
        val contacts = FakeContactProvider()
        assertEquals(
            ContactEditAction.EditExisting(7L),
            ContactActionMapping.editAction(contacts.contact(contactId = 7L)),
        )
        val add = ContactActionMapping.editAction(contacts.unsavedContact())
        assertTrue(add is ContactEditAction.AddNew)
        assertEquals("+15550101", (add as ContactEditAction.AddNew).phone)
    }

    @Test
    fun contactChanges_directoryStateDropsStateAfterRevocation() {
        val directory = ContactDirectoryState<DeviceContact>()
        val generation = directory.onPermissionGranted()
        directory.onContactsLoaded(generation, listOf(FakeContactProvider().contact()))
        assertEquals(1, directory.contacts.size)
        directory.onPermissionRevoked()
        assertTrue(directory.contacts.isEmpty())
        assertNull(directory.selectedContact)
        assertFalse(directory.isAuthorized)
    }

    @Test
    fun contactChanges_directoryStateIgnoresStaleGenerationWhileAuthorized() {
        val directory = ContactDirectoryState<DeviceContact>()
        val first = directory.onPermissionGranted()
        directory.onContactsLoaded(first, listOf(FakeContactProvider().contact()))
        assertEquals(1, directory.contacts.size)
        // permission revoked, then re-granted: the new generation must gate out
        // the stale in-flight load even though authorization is back.
        directory.onPermissionRevoked()
        val regranted = directory.onPermissionGranted()
        directory.onContactsLoaded(first, listOf(FakeContactProvider().contact(name = "Stale")))
        assertTrue(directory.contacts.isEmpty())
        directory.onContactsLoaded(regranted, listOf(FakeContactProvider().contact(name = "Fresh")))
        assertEquals("Fresh", directory.contacts.single().name)
    }

    // ---------- 4. process recreation ----------

    @Test
    fun processRecreation_navStateRoundTripsThroughSaveableFields() {
        val state = MainNavigationState(
            tab = MainTab.MESSAGES,
            showDialpad = true,
            dialpadNumber = "+15550101",
            activeMessageThreadKey = "thread-9",
            pendingLinePick = PendingLinePick("+15550101", "Alice"),
            recentsFilter = RecentsFilter.SIP,
            selectedRecentKeys = setOf("rec-1"),
        )
        val store = FakeSavedStateStore()
        // Bundle-saveable projection exactly as EvenStevenMainScreen keeps it
        // (MainActivity.kt rememberSaveable vars): int tab index, booleans,
        // strings, enum name via Saver(name). Plain-remember fields
        // (selectedRecentKeys MainActivity.kt:362, pendingLinePick :387) are
        // deliberately lost on recreation and must restore empty/null.
        store.put("tab", state.tab.index)
        store.put("showDialpad", state.showDialpad)
        store.put("dialpadNumber", state.dialpadNumber)
        store.put("thread", state.activeMessageThreadKey)
        store.put("filter", state.recentsFilter.name)
        val restored = MainNavigationState(
            tab = MainTab.fromIndex(store.get<Int>("tab") ?: MainNavigationDefaults.DEFAULT_TAB.index),
            showDialpad = store.get<Boolean>("showDialpad")
                ?: MainNavigationDefaults.initialShowDialpad(openDialpadOnStart = true, hasIncomingEvent = false),
            dialpadNumber = store.get<String>("dialpadNumber") ?: "",
            activeMessageThreadKey = store.get<String>("thread"),
            recentsFilter = runCatching { RecentsFilter.valueOf(store.get<String>("filter") ?: "") }
                .getOrDefault(RecentsFilter.ALL),
        )
        assertEquals(MainTab.MESSAGES, restored.tab)
        assertTrue(restored.showDialpad)
        assertEquals("+15550101", restored.dialpadNumber)
        assertEquals("thread-9", restored.activeMessageThreadKey)
        assertEquals(RecentsFilter.SIP, restored.recentsFilter)
        // plain-remember fields are lost on recreation exactly like production
        assertTrue(restored.selectedRecentKeys.isEmpty())
        assertNull(restored.pendingLinePick)
        assertEquals(MainTab.RECENTS, MainTab.fromIndex(99))
    }

    @Test
    fun processRecreation_freshStartDefaultsDoNotReapplyDialpadForConsumedEvent() {
        assertFalse(MainNavigationDefaults.initialShowDialpad(openDialpadOnStart = true, hasIncomingEvent = true))
        assertTrue(MainNavigationDefaults.initialShowDialpad(openDialpadOnStart = true, hasIncomingEvent = false))
    }

    @Test
    fun processRecreation_historyProviderShowsDurationOnlyWhenPositive() {
        val contact = FakeContactProvider().contact(number = "+15550101")
        val zero = ContactCardPresentation.from(
            contact = contact,
            lines = FakeLinesProvider().snapshot(),
            recentHistory = listOf(FakeHistoryProvider().record(durationSec = 0L)),
        )
        assertTrue(zero.history.all { !it.showDuration })
        val positive = ContactCardPresentation.from(
            contact = contact,
            lines = FakeLinesProvider().snapshot(),
            recentHistory = listOf(FakeHistoryProvider().record(durationSec = 45L)),
        )
        assertTrue(positive.history.isNotEmpty() && positive.history.all { it.showDuration })
    }
}
