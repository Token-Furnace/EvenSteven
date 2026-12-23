package org.evensteven.phone.ui.contacts

import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.DeviceContact
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.model.SipLineDescriptor
import org.evensteven.phone.model.UnifiedCallRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behavioral regressions for the contact card, against the pure presentation/action
 * mapping extracted from ContactCardSheet. Legacy boundaries are preserved exactly:
 * history matching uses `contact.digitsOnly` as given, no trimming/normalizing of
 * displayed names or numbers, and edit-vs-add is a null check on contactId.
 */
class ContactCardSheetBehaviorTest {

    private var nextId = 0

    private fun contact(
        name: String = "Alice",
        number: String = "+1 202-555-0101",
        contactId: Long? = null,
        photoUri: String? = null,
        explicitDigitsOnly: String? = null
    ): DeviceContact = DeviceContact(
        id = "contact-${++nextId}",
        name = name,
        number = number,
        photoUri = photoUri,
        contactId = contactId,
        digitsOnly = explicitDigitsOnly ?: DeviceContact.searchDigits(number)
    )

    private fun record(
        remoteNumber: String = "+1 202-555-0101",
        durationSec: Long = 30L,
        direction: CallDirection = CallDirection.OUTGOING,
        lineLabel: String = "SIM 1",
        timestampMs: Long = 1_700_000_000_000L,
        remoteName: String = "Remote",
        lineId: CallLineId? = null
    ): UnifiedCallRecord = UnifiedCallRecord(
        uniqueKey = "rec-${++nextId}",
        transportType = CallTransportType.CELLULAR,
        lineId = lineId,
        lineLabel = lineLabel,
        remoteNumber = remoteNumber,
        remoteName = remoteName,
        direction = direction,
        timestampMs = timestampMs,
        durationSec = durationSec
    )

    private fun sim(
        suffix: String = "1",
        systemLabel: String = "Carrier A",
        customName: String = "",
        phoneNumber: String = "",
        slotIndex: Int = 0
    ): SimLineDescriptor = SimLineDescriptor(
        id = CallLineId.Sim("com.example", "com.example.TelephonyConnectionService", "sub-$suffix", 0),
        slotIndex = slotIndex,
        systemLabel = systemLabel,
        customName = customName,
        phoneNumber = phoneNumber
    )

    private fun sip(
        accountId: String = "sip-1",
        displayName: String = "PBX",
        username: String = "101",
        domain: String = "pbx.example.org",
        enabled: Boolean = true,
        registrationState: RegistrationState = RegistrationState.REGISTERED
    ): SipLineDescriptor = SipLineDescriptor(
        accountId = accountId,
        displayName = displayName,
        username = username,
        domain = domain,
        enabled = enabled,
        registrationState = registrationState
    )

    private fun snapshotOf(
        sims: List<SimLineDescriptor> = emptyList(),
        sips: List<SipLineDescriptor> = emptyList()
    ): AvailableLinesSnapshot = AvailableLinesSnapshot(sims = sims, sips = sips)

    private fun presentation(
        contact: DeviceContact,
        lines: AvailableLinesSnapshot = snapshotOf(),
        recentHistory: List<UnifiedCallRecord> = emptyList()
    ): ContactCardUiState = ContactCardPresentation.from(contact, lines, recentHistory)

    // =========================================================================
    // 1. EMPTY / SHORT DIGITS AND PRESENTATION BASICS
    // =========================================================================

    @Test
    fun presentation_blankNameAndNumber_preservedWithFallbackInitialCharAndNoPhoto() {
        val state = presentation(
            contact = contact(name = "", number = ""),
            recentHistory = listOf(record(remoteNumber = "1234"))
        )
        assertEquals("", state.displayName)
        assertEquals("", state.displayNumber)
        // DeviceContact.initialChar: first letter-or-digit of name, else "?".
        assertEquals("?", state.initialChar)
        assertFalse(state.hasPhotoUri)
        assertTrue(state.history.isEmpty())
        assertEquals(ContactEditMode.ADD_NEW, state.editMode)
    }

    @Test
    fun presentation_displayNameAndNumber_preservedExactlyWithoutTrimming() {
        val state = presentation(contact(name = "  Alice  ", number = " +1 202-555-0101 "))
        assertEquals("  Alice  ", state.displayName)
        assertEquals(" +1 202-555-0101 ", state.displayNumber)
    }

    @Test
    fun presentation_initialChar_fallbackForSymbolOnlyName_andDigitForDigitStartName() {
        assertEquals("?", presentation(contact(name = "!!!")).initialChar)
        assertEquals("?", presentation(contact(name = "   ")).initialChar)
        assertEquals("2", presentation(contact(name = "2pac")).initialChar)
        assertEquals("A", presentation(contact(name = "alice")).initialChar)
    }

    @Test
    fun presentation_hasPhotoUri_falseForNullBlankAndWhitespace_trueForRealUri() {
        assertFalse(presentation(contact(photoUri = null)).hasPhotoUri)
        assertFalse(presentation(contact(photoUri = "")).hasPhotoUri)
        assertFalse(presentation(contact(photoUri = "   ")).hasPhotoUri)
        assertTrue(presentation(contact(photoUri = "content://media/external/images/123")).hasPhotoUri)
    }

    @Test
    fun historyFor_emptyDigits_returnsEmptyEvenIfRecordWouldMatchEmptySuffix() {
        // Guard is length < 4; an empty suffix would otherwise match every record.
        val result = ContactHistoryLookup.historyFor(
            contactDigitsOnly = "",
            recentHistory = listOf(record(remoteNumber = "1234"), record(remoteNumber = ""))
        )
        assertTrue(result.isEmpty())
    }

    @Test
    fun historyFor_oneDigit_returnsEmptyEvenIfRecordEndsWithIt() {
        val result = ContactHistoryLookup.historyFor(
            contactDigitsOnly = "7",
            recentHistory = listOf(record(remoteNumber = "+9997"))
        )
        assertTrue(result.isEmpty())
    }

    @Test
    fun historyFor_threeDigits_returnsEmptyEvenIfRecordEndsWithIt() {
        val result = ContactHistoryLookup.historyFor(
            contactDigitsOnly = "101",
            recentHistory = listOf(record(remoteNumber = "+1 202-555-0101"))
        )
        assertTrue(result.isEmpty())
    }

    // =========================================================================
    // 2. HISTORY MATCHING
    // =========================================================================

    @Test
    fun historyFor_twelveDigitContact_matchesRecordsWithSameLastNineSuffix() {
        // 12-digit contact: suffix is takeLast(9) = "456789012", prefix is ignored.
        val matchingPrefixDiffers = record(remoteNumber = "999-456-789-012")
        val matchingCountryCode = record(remoteNumber = "+44 123 456 789 012")
        val matchingExactSuffix = record(remoteNumber = "456789012")
        val result = ContactHistoryLookup.historyFor(
            contactDigitsOnly = "123456789012",
            recentHistory = listOf(matchingPrefixDiffers, matchingCountryCode, matchingExactSuffix)
        )
        assertEquals(listOf(matchingPrefixDiffers, matchingCountryCode, matchingExactSuffix), result)
    }

    @Test
    fun historyFor_nonMatchingRecords_excluded() {
        val matching = record(remoteNumber = "+1 202-555-0101")
        val other = record(remoteNumber = "+1 202-555-0199")
        val result = ContactHistoryLookup.historyFor(
            contactDigitsOnly = "12025550101",
            recentHistory = listOf(other, matching, record(remoteNumber = "999"))
        )
        assertEquals(listOf(matching), result)
    }

    @Test
    fun historyFor_defaultLimitThree_preservesInputOrder() {
        val records = (1..5).map { i ->
            record(remoteNumber = "+1 202-555-0101", timestampMs = 1_700_000_000_000L + i)
        }
        val result = ContactHistoryLookup.historyFor("12025550101", records)
        assertEquals(records.take(3), result)
        assertEquals(listOf(1_700_000_000_001L, 1_700_000_000_002L, 1_700_000_000_003L),
            result.map { it.timestampMs })
    }

    @Test
    fun historyFor_explicitLimit_respectedAndOrderPreserved() {
        val records = (1..4).map { i ->
            record(remoteNumber = "+1 202-555-0101", timestampMs = 1_700_000_000_000L + i)
        }
        assertEquals(records.take(1), ContactHistoryLookup.historyFor("12025550101", records, limit = 1))
        assertEquals(records.take(2), ContactHistoryLookup.historyFor("12025550101", records, limit = 2))
        assertEquals(records, ContactHistoryLookup.historyFor("12025550101", records, limit = 10))
        assertTrue(ContactHistoryLookup.historyFor("12025550101", records, limit = 0).isEmpty())
    }

    @Test
    fun historyFor_duplicateRecords_preserved() {
        val dup = record(remoteNumber = "+1 202-555-0101")
        val result = ContactHistoryLookup.historyFor("12025550101", listOf(dup, dup))
        assertEquals(2, result.size)
        assertEquals(listOf(dup, dup), result)
    }

    @Test
    fun historyFor_usesDigitsOnlyAsGiven_staleDigitsDriveMatching() {
        // digitsOnly is intentionally stale: it does not match the displayed number.
        val contact = contact(
            name = "Alice",
            number = "+1 202-555-0101",
            explicitDigitsOnly = "999888777"
        )
        val staleMatch = record(remoteNumber = "+44 999 888 777")
        val realNumberMatch = record(remoteNumber = "+1 202-555-0101")

        assertEquals("999888777", contact.digitsOnly)
        assertEquals(
            listOf(staleMatch),
            ContactHistoryLookup.historyFor(contact.digitsOnly, listOf(realNumberMatch, staleMatch))
        )
        // The direct legacy lookup above still uses as-given digits. The card
        // presentation itself follows main #113 and matches by contact.number
        // via CallIdentityMatcher, so it finds the real-number record instead.
        val state = presentation(contact, recentHistory = listOf(realNumberMatch, staleMatch))
        assertEquals(listOf(realNumberMatch), state.history.map { it.record })
    }

    @Test
    fun historyFor_formattedRemoteNumber_normalizedViaSearchDigits() {
        val parenthesized = record(remoteNumber = "+1 (202) 555-0101")
        val dashed = record(remoteNumber = "1-202-555-0101")
        val dotted = record(remoteNumber = "+1.202.555.0101")
        val spaced = record(remoteNumber = "  +1 202 555 0101 ")
        val result = ContactHistoryLookup.historyFor(
            contactDigitsOnly = "2025550101",
            recentHistory = listOf(parenthesized, dashed, dotted, spaced),
            limit = 4
        )
        assertEquals(listOf(parenthesized, dashed, dotted, spaced), result)
    }

    @Test
    fun historyFor_remoteDigitsShorterThanSuffix_doNotMatch() {
        val exactSuffix = record(remoteNumber = "025550101")
        val result = ContactHistoryLookup.historyFor(
            contactDigitsOnly = "12025550101",
            recentHistory = listOf(
                record(remoteNumber = "550101"),
                record(remoteNumber = "0101"),
                exactSuffix
            )
        )
        assertEquals(listOf(exactSuffix), result)
    }

    @Test
    fun historyFor_exactlyFourDigits_matchesOnFullSuffix() {
        val matchingCountry = record(remoteNumber = "+999 1234")
        val matchingBare = record(remoteNumber = "1234")
        val result = ContactHistoryLookup.historyFor(
            contactDigitsOnly = "1234",
            recentHistory = listOf(matchingCountry, record(remoteNumber = "+999 1235"), matchingBare)
        )
        assertEquals(listOf(matchingCountry, matchingBare), result)
    }

    @Test
    fun historyFor_emptyHistory_returnsEmpty() {
        assertTrue(ContactHistoryLookup.historyFor("12025550101", emptyList()).isEmpty())
        assertTrue(presentation(contact()).history.isEmpty())
    }

    @Test
    fun historyFor_unicodeDigitRemoteNumber_matchesViaSearchDigits() {
        val unicode = record(remoteNumber = "+١ 202-555-0101")
        val result = ContactHistoryLookup.historyFor("12025550101", listOf(unicode))
        assertEquals(listOf(unicode), result)
    }

    // =========================================================================
    // 3. EDIT / ADD (RENAMED CONTACTS)
    // =========================================================================

    @Test
    fun editAction_nonNullContactId_returnsEditExistingAndPresentationEditMode() {
        val contact = contact(contactId = 42L)
        assertEquals(ContactEditAction.EditExisting(42L), ContactActionMapping.editAction(contact))
        assertEquals(ContactEditMode.EDIT_EXISTING, presentation(contact).editMode)
    }

    @Test
    fun editAction_contactIdZero_returnsEditExistingZero() {
        // Null check, not > 0: 0L is still an existing contact.
        val contact = contact(contactId = 0L)
        val action = ContactActionMapping.editAction(contact)
        assertTrue(action is ContactEditAction.EditExisting)
        assertEquals(0L, (action as ContactEditAction.EditExisting).contactId)
        assertEquals(ContactEditMode.EDIT_EXISTING, presentation(contact).editMode)
    }

    @Test
    fun editAction_nullContactId_nameDiffers_returnsAddNewWithRawPhoneAndName() {
        val contact = contact(name = "Alice Smith", number = " +1 202-555-0101 ", contactId = null)
        assertEquals(
            ContactEditAction.AddNew(phone = " +1 202-555-0101 ", name = "Alice Smith"),
            ContactActionMapping.editAction(contact)
        )
        assertEquals(ContactEditMode.ADD_NEW, presentation(contact).editMode)
    }

    @Test
    fun editAction_nullContactId_blankName_returnsAddNewWithNullName() {
        assertEquals(
            ContactEditAction.AddNew(phone = "+1", name = null),
            ContactActionMapping.editAction(contact(name = "", number = "+1"))
        )
        assertEquals(
            ContactEditAction.AddNew(phone = "+1", name = null),
            ContactActionMapping.editAction(contact(name = "   ", number = "+1"))
        )
    }

    @Test
    fun editAction_nullContactId_nameEqualsNumber_returnsAddNewWithNullName() {
        // Renamed-to-number case: exact equality suppresses the name extra.
        val contact = contact(name = "+1 202-555-0101", number = "+1 202-555-0101")
        assertEquals(
            ContactEditAction.AddNew(phone = "+1 202-555-0101", name = null),
            ContactActionMapping.editAction(contact)
        )
    }

    @Test
    fun editAction_nullContactId_nameDiffersByWhitespaceOrCase_namePreservedExactly() {
        // Legacy comparison is exact equality: trailing space or case difference keeps the name.
        assertEquals(
            ContactEditAction.AddNew(phone = "Alice", name = "Alice "),
            ContactActionMapping.editAction(contact(name = "Alice ", number = "Alice"))
        )
        assertEquals(
            ContactEditAction.AddNew(phone = "alice", name = "ALICE"),
            ContactActionMapping.editAction(contact(name = "ALICE", number = "alice"))
        )
        assertEquals(
            ContactEditAction.AddNew(phone = "Alice", name = " Alice"),
            ContactActionMapping.editAction(contact(name = " Alice", number = "Alice"))
        )
    }

    // =========================================================================
    // 4. LINE OPTIONS
    // =========================================================================

    @Test
    fun lineOptions_emptyLines_noOptionsAndSectionHidden() {
        assertTrue(ContactCardPresentation.lineOptionsFor(snapshotOf()).isEmpty())
        val state = presentation(contact(), lines = snapshotOf())
        assertFalse(state.showLineSection)
        assertTrue(state.lineOptions.isEmpty())
    }

    @Test
    fun lineOptions_onlyDisabledSips_noOptionsAndSectionHidden() {
        val lines = snapshotOf(
            sips = listOf(
                sip(accountId = "sip-off-1", enabled = false),
                sip(accountId = "sip-off-2", enabled = false, registrationState = RegistrationState.ERROR)
            )
        )
        assertTrue(ContactCardPresentation.lineOptionsFor(lines).isEmpty())
        val state = presentation(contact(), lines = lines)
        assertFalse(state.showLineSection)
        assertTrue(state.lineOptions.isEmpty())
    }

    @Test
    fun lineOptions_simsOnly_sectionShownInOrder() {
        val sim1 = sim(suffix = "1", systemLabel = "Carrier A")
        val sim2 = sim(suffix = "2", systemLabel = "Carrier B", slotIndex = 1)
        val state = presentation(contact(), lines = snapshotOf(sims = listOf(sim1, sim2)))
        assertTrue(state.showLineSection)
        assertEquals(listOf(ContactLineKind.SIM, ContactLineKind.SIM), state.lineOptions.map { it.kind })
        assertEquals(listOf(sim1.id, sim2.id), state.lineOptions.map { it.lineId })
    }

    @Test
    fun lineOptions_enabledSipsOnly_sectionShown() {
        val enabled = sip(accountId = "sip-on-1", enabled = true)
        val state = presentation(contact(), lines = snapshotOf(sips = listOf(enabled)))
        assertTrue(state.showLineSection)
        assertEquals(listOf(ContactLineKind.SIP), state.lineOptions.map { it.kind })
        assertEquals(listOf(enabled.id), state.lineOptions.map { it.lineId })
    }

    @Test
    fun lineOptions_mixed_simsThenEnabledSipsDisabledExcluded() {
        val sim1 = sim(suffix = "1")
        val sim2 = sim(suffix = "2", slotIndex = 1)
        val disabled = sip(accountId = "sip-disabled", enabled = false)
        val enabled1 = sip(accountId = "sip-enabled-1", enabled = true)
        val enabled2 = sip(accountId = "sip-enabled-2", enabled = true)
        val lines = snapshotOf(
            sims = listOf(sim1, sim2),
            sips = listOf(disabled, enabled1, enabled2)
        )
        val options = ContactCardPresentation.lineOptionsFor(lines)
        assertEquals(
            listOf(ContactLineKind.SIM, ContactLineKind.SIM, ContactLineKind.SIP, ContactLineKind.SIP),
            options.map { it.kind }
        )
        assertEquals(listOf(sim1.id, sim2.id, enabled1.id, enabled2.id), options.map { it.lineId })
        assertTrue(presentation(contact(), lines = lines).showLineSection)
    }

    @Test
    fun lineOptions_simSubtitle_nullWhenPhoneNumberBlank_valueWhenPresent() {
        assertNull(ContactCardPresentation.lineOptionsFor(snapshotOf(sims = listOf(sim(phoneNumber = "")))).single().subtitle)
        assertNull(ContactCardPresentation.lineOptionsFor(snapshotOf(sims = listOf(sim(phoneNumber = "   ")))).single().subtitle)
        val withNumber = ContactCardPresentation.lineOptionsFor(
            snapshotOf(sims = listOf(sim(suffix = "9", phoneNumber = " +1 202-555-0199 ")))
        ).single()
        assertEquals(" +1 202-555-0199 ", withNumber.subtitle)
    }

    @Test
    fun lineOptions_simTitle_usesEffectiveLabelCustomNameOverSystemLabel() {
        val custom = ContactCardPresentation.lineOptionsFor(
            snapshotOf(sims = listOf(sim(systemLabel = "Carrier A", customName = "  Work SIM  ")))
        ).single()
        assertEquals("Work SIM", custom.title)

        val systemOnly = ContactCardPresentation.lineOptionsFor(
            snapshotOf(sims = listOf(sim(suffix = "2", systemLabel = "Carrier B", customName = "   ", slotIndex = 1)))
        ).single()
        assertEquals("Carrier B", systemOnly.title)

        val fallback = ContactCardPresentation.lineOptionsFor(
            snapshotOf(sims = listOf(sim(suffix = "3", systemLabel = "", customName = "", slotIndex = 1)))
        ).single()
        assertEquals("SIM 2", fallback.title)
    }

    @Test
    fun lineOptions_sip_sipAddressIsUsernameAtDomainAndTitleIsEffectiveLabel() {
        val option = ContactCardPresentation.lineOptionsFor(
            snapshotOf(sips = listOf(sip(displayName = "Office PBX", username = "101", domain = "pbx.example.org")))
        ).single()
        assertEquals("101@pbx.example.org", option.sipAddress)
        assertEquals("Office PBX", option.title)
        assertEquals(CallLineId.Sip("sip-1"), option.lineId)

        // Even a blank part is concatenated exactly, per the legacy rendering.
        val blankUser = ContactCardPresentation.lineOptionsFor(
            snapshotOf(sips = listOf(sip(accountId = "sip-blank", displayName = "PBX", username = "", domain = "pbx.example.org")))
        ).single()
        assertEquals("@pbx.example.org", blankUser.sipAddress)
    }

    @Test
    fun lineOptions_sipRegistrationState_carriedForAllFourStates() {
        val states = listOf(
            RegistrationState.UNREGISTERED,
            RegistrationState.REGISTERING,
            RegistrationState.REGISTERED,
            RegistrationState.ERROR
        )
        val sips = states.mapIndexed { i, state ->
            sip(accountId = "sip-state-$i", registrationState = state)
        }
        val options = ContactCardPresentation.lineOptionsFor(snapshotOf(sips = sips))
        assertEquals(states, options.map { it.registrationState })
    }

    @Test
    fun lineOptions_duplicateSim_preservedTwice() {
        // Legacy rendering iterates the snapshot as-is: duplicates are not de-duplicated.
        val dup = sim(suffix = "dup", systemLabel = "Carrier A")
        val options = ContactCardPresentation.lineOptionsFor(snapshotOf(sims = listOf(dup, dup)))
        assertEquals(2, options.size)
        assertEquals(listOf(dup.id, dup.id), options.map { it.lineId })
        assertEquals(options[0], options[1])
    }

    @Test
    fun lineOptions_kindSpecificNullableFields() {
        val simOption = ContactCardPresentation.lineOptionsFor(
            snapshotOf(sims = listOf(sim(phoneNumber = "+1")))
        ).single()
        assertNull(simOption.registrationState)
        assertNull(simOption.sipAddress)

        val sipOption = ContactCardPresentation.lineOptionsFor(
            snapshotOf(sips = listOf(sip(registrationState = RegistrationState.REGISTERING)))
        ).single()
        assertNull(sipOption.subtitle)
        assertEquals(RegistrationState.REGISTERING, sipOption.registrationState)
        assertEquals("101@pbx.example.org", sipOption.sipAddress)
    }

    // =========================================================================
    // 5. HISTORY ENTRIES
    // =========================================================================

    @Test
    fun historyEntries_showDuration_trueOnlyForPositiveDuration() {
        val state = presentation(
            contact(),
            recentHistory = listOf(
                record(durationSec = 45L),
                record(durationSec = 0L),
                record(durationSec = -7L)
            )
        )
        assertEquals(listOf(true, false, false), state.history.map { it.showDuration })
    }

    @Test
    fun historyEntries_recordCarriedUnchanged_directionLineLabelTimestampPreserved() {
        val rec = record(
            remoteNumber = "+1 202-555-0101",
            durationSec = 12L,
            direction = CallDirection.MISSED,
            lineLabel = "Renamed Work Line",
            timestampMs = 1_700_000_000_123L
        )
        val state = presentation(contact(), recentHistory = listOf(rec))
        assertEquals(1, state.history.size)
        val entry = state.history.single()
        assertSame(rec, entry.record)
        assertEquals(rec, entry.record)
        assertEquals(CallDirection.MISSED, entry.record.direction)
        assertEquals("Renamed Work Line", entry.record.lineLabel)
        assertEquals(1_700_000_000_123L, entry.record.timestampMs)
        assertTrue(entry.showDuration)
    }

    // =========================================================================
    // 6. SMS / COPY / FAVORITE ACTIONS
    // =========================================================================

    @Test
    fun smsAction_preservesRawNumberExactly_spacesPlusUnicodeDigits() {
        val raw = " +١٢ 202-555-0101 "
        val action = ContactActionMapping.smsAction(contact(number = raw))
        assertEquals(raw, action.number)
        assertEquals(SmsAction(number = raw), action)
        assertEquals("", ContactActionMapping.smsAction(contact(name = "A", number = "")).number)
    }

    @Test
    fun copyAction_labelIsPhoneAndNumberPreservedExactly() {
        val raw = " +١٢ 202-555-0101 "
        val action = ContactActionMapping.copyAction(contact(number = raw))
        assertEquals("phone", action.label)
        assertEquals(raw, action.number)
        assertEquals(CopyNumberAction(label = "phone", number = raw), action)
    }

    @Test
    fun favoriteAction_preservesRawNameAndNumberExactly_evenWhenBlank() {
        val action = ContactActionMapping.favoriteAction(
            contact(name = "  Ålice\t", number = " +1 202-555-0101 ")
        )
        assertEquals("  Ålice\t", action.name)
        assertEquals(" +1 202-555-0101 ", action.number)
        assertEquals(
            FavoriteAction(name = "", number = ""),
            ContactActionMapping.favoriteAction(contact(name = "", number = ""))
        )
    }

    // =========================================================================
    // 7. COMPILE-TIME API SURFACE GUARD
    // =========================================================================

    @Test
    fun apiSurface_allEntryPointsUsableTogether() {
        val contact = contact(contactId = 7L)
        val lines = snapshotOf(
            sims = listOf(sim()),
            sips = listOf(sip())
        )
        val history = listOf(record())

        val state: ContactCardUiState = ContactCardPresentation.from(contact, lines, history)
        val options: List<ContactLineOption> = ContactCardPresentation.lineOptionsFor(lines)
        val records: List<UnifiedCallRecord> = ContactHistoryLookup.historyFor(contact.digitsOnly, history)
        val edit: ContactEditAction = ContactActionMapping.editAction(contact)
        val sms: SmsAction = ContactActionMapping.smsAction(contact)
        val copy: CopyNumberAction = ContactActionMapping.copyAction(contact)
        val favorite: FavoriteAction = ContactActionMapping.favoriteAction(contact)

        assertEquals(state.history.map { it.record }, records)
        assertEquals(state.lineOptions, options)
        assertEquals(ContactEditAction.EditExisting(7L), edit)
        assertEquals(contact.number, sms.number)
        assertEquals(contact.number, copy.number)
        assertEquals(contact.name, favorite.name)
        assertEquals(contact.number, favorite.number)
        assertEquals(ContactEditMode.EDIT_EXISTING, state.editMode)
        assertTrue(state.showLineSection)
    }
}
